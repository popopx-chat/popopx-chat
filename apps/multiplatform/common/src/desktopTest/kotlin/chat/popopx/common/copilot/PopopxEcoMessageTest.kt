package chat.popopx.common.copilot

import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxCommerceKeys
import chat.popopx.common.commerce.PopopxCommerceStore
import chat.popopx.common.commerce.PopopxMembershipGate
import com.russhwolf.settings.PropertiesSettings
import com.russhwolf.settings.Settings
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 「发给联系人」 staging — the three sanctioned command shapes, the name matcher, and the send
 * decision chain (membership, send switch, bot sndReady, delivery). Everything runs over injected
 * seams, so the real gate/wire paths are pinned without a model, a network or a `ChatModel`.
 */
class PopopxEcoMessageIntentParseTest {

  private fun parse(text: String) = PopopxEcoMessageIntents.parse(text)

  @Test
  fun theSlashFormNeedsTheColon() {
    assertEquals(PopopxEcoMessageIntent("张三", "明天下午见"), parse("/发消息 张三：明天下午见"))
    assertEquals(PopopxEcoMessageIntent("张三", "明天下午见"), parse("/发消息 张三: 明天下午见"))
    assertNull(parse("/发消息 张三 明天下午见"), "without a colon this is not the command")
    assertNull(parse("/发消息 ：没有收件人"))
  }

  @Test
  fun theChineseFormDemandsAVerbOrSeparatorAfterFaXiaoXi() {
    assertEquals(PopopxEcoMessageIntent("张三", "明天见"), parse("给张三发消息说明天见"))
    assertEquals(PopopxEcoMessageIntent("张三", "明天见"), parse("帮我给张三发消息说：明天见"))
    assertEquals(PopopxEcoMessageIntent("张三", "明天见"), parse("给张三发消息：明天见"))
    assertEquals(PopopxEcoMessageIntent("张三", "明天见"), parse("请给张三发条消息，明天见"))
    // A sentence ABOUT messaging is not a message: nothing after the verb → no intent.
    assertNull(parse("给张三发消息吧"))
    assertNull(parse("给张三发消息"))
    // An ordinary chat line that happens to contain a name stays ordinary.
    assertNull(parse("张三明天来吗"))
  }

  @Test
  fun theEnglishFormNeedsAVerbOrColon() {
    assertEquals(PopopxEcoMessageIntent("Alice", "hello there"), parse("send a message to Alice saying hello there"))
    assertEquals(PopopxEcoMessageIntent("Alice", "hello"), parse("message Alice saying hello"))
    assertEquals(PopopxEcoMessageIntent("Alice", "hi"), parse("Message Alice: hi"))
    assertNull(parse("message Alice"), "no verb after the name, no command")
    assertNull(parse("I will message Alice later"))
  }

  @Test
  fun quotesBracketsAndWhitespaceAreTheUsersPunctuation() {
    assertEquals("张三", parse("/发消息 “张三”：嗨")?.recipient)
    assertEquals("张三", parse("给「张三」发消息说 嗨")?.recipient)
    assertEquals("Alice", parse("send a message to \"Alice\" saying hi")?.recipient)
  }

  @Test
  fun theBodyKeepsNewlinesAndIsCappedAtTheIntentLimit() {
    val multi = assertNotNull(parse("/发消息 张三：第一行\n第二行"))
    assertEquals("第一行\n第二行", multi.body)
    val long = assertNotNull(parse("给张三发消息说" + "啊".repeat(2_500)))
    assertEquals(2_000, long.body.length)
  }
}

/** Exact beats loose; a loose hit on several contacts refuses rather than guesses. */
class PopopxEcoRecipientMatchTest {
  private val alice = PopopxEcoRecipient(1, "Alice", active = true)
  private val aliceChen = PopopxEcoRecipient(3, "Alice Chen", active = true)
  private val bob = PopopxEcoRecipient(2, "Bob", localAlias = "小鲍", active = true)
  private val ghost = PopopxEcoRecipient(4, "Alice", active = false)
  private val all = listOf(alice, aliceChen, bob, ghost)

  @Test
  fun exactNameOrAliasIsUniqueAndCaseInsensitive() {
    assertEquals(alice, popopxEcoMatchRecipient("alice", all).recipient)
    assertEquals(bob, popopxEcoMatchRecipient("小鲍", all).recipient)
    assertEquals(PopopxEcoRecipientMatch.UNIQUE, popopxEcoMatchRecipient("ALICE", all).match)
  }

  @Test
  fun aLooseHitOnSeveralContactsIsAmbiguous() {
    assertEquals(PopopxEcoRecipientMatch.AMBIGUOUS, popopxEcoMatchRecipient("ali", all).match)
  }

  @Test
  fun aLooseHitOnOneContactResolves() {
    assertEquals(bob, popopxEcoMatchRecipient("bo", all).recipient)
  }

  @Test
  fun inactiveContactsAndEmptyQueriesNeverMatch() {
    assertEquals(PopopxEcoRecipientMatch.NONE, popopxEcoMatchRecipient("ghost", all).match)
    assertEquals(PopopxEcoRecipientMatch.NONE, popopxEcoMatchRecipient("  ", all).match)
    assertEquals(PopopxEcoRecipientMatch.NONE, popopxEcoMatchRecipient("nobody", all).match)
  }
}

class PopopxEcoMessageSenderTest {

  private val alice = PopopxEcoRecipient(1, "Alice", active = true)
  private val bot = PopopxEcoRecipient(5, "Helper", active = true, isBot = true, sndReady = false)
  private val botReady = bot.copy(sndReady = true)

  private class Recorder(val allowed: Boolean = true) {
    val delivered = AtomicInteger(0)
    var lastBody: String? = null
    var lastRecipient: PopopxEcoRecipient? = null
    fun deliver(recipient: PopopxEcoRecipient, body: String): Boolean {
      delivered.incrementAndGet()
      lastRecipient = recipient
      lastBody = body
      return allowed
    }
  }

  private fun passGate() = PopopxMembershipGate(PropertiesSettings(Properties()) { }, enforced = false)

  /** An enforced gate whose 72-hour trial ended 73 hours ago — the blocked-by-membership shape. */
  private fun expiredGate(): PopopxMembershipGate {
    val now = 1_750_000_000_000L
    val defaults: Settings = PropertiesSettings(Properties()) { }
    val store = PopopxCommerceStore(defaults)
    val badge = PopopxBadgeManager(defaults, PopopxCommerceStore(defaults)) { now }
    assertTrue(
      store.writeSecret((now - 73L * 60 * 60 * 1_000).toString().encodeToByteArray(), PopopxCommerceKeys.MEMBERSHIP_FIRST_ENABLED)
    )
    return PopopxMembershipGate(defaults, store, badge, { now }, enforced = true)
  }

  private fun sender(
    gate: PopopxMembershipGate = passGate(),
    candidates: List<PopopxEcoRecipient> = listOf(alice),
    chatStates: Map<Long, PopopxEcoDirectChatState> = mapOf(1L to PopopxEcoDirectChatState.SEND_ENABLED),
    recorder: Recorder = Recorder(),
  ) = PopopxEcoMessageSender(
    gate = gate,
    directory = { candidates },
    chatState = { id -> chatStates[id] ?: PopopxEcoDirectChatState.NO_CHAT },
    deliver = { recipient, body -> recorder.deliver(recipient, body) },
  )

  @Test
  fun aMatchedMessageOnAnOpenChatIsDelivered() = runBlocking {
    val recorder = Recorder()
    val outcome = sender(recorder = recorder).send(PopopxEcoMessageIntent("Alice", "明天见"))
    assertEquals(PopopxEcoMessageOutcome.Sent, outcome)
    assertEquals(1, recorder.delivered.get())
    assertEquals(alice, recorder.lastRecipient)
    assertEquals("明天见", recorder.lastBody)
  }

  @Test
  fun anUnknownOrAmbiguousNameSendsNothing() = runBlocking {
    val recorder = Recorder()
    val s = sender(candidates = listOf(alice, alice.copy(contactId = 3, displayName = "Alice Chen")), recorder = recorder)
    assertEquals(
      PopopxEcoMessageOutcome.Failed(PopopxEcoMessageFailure.RECIPIENT_NOT_FOUND),
      s.send(PopopxEcoMessageIntent("nobody", "hi")),
    )
    assertEquals(
      PopopxEcoMessageOutcome.Failed(PopopxEcoMessageFailure.AMBIGUOUS_RECIPIENT),
      s.send(PopopxEcoMessageIntent("ali", "hi")),
    )
    assertEquals(0, recorder.delivered.get())
  }

  @Test
  fun theChatsSendSwitchAndTheBotSndReadyRuleGateTheSend() = runBlocking {
    val recorder = Recorder()
    assertEquals(
      PopopxEcoMessageOutcome.Failed(PopopxEcoMessageFailure.NO_ACTIVE_CHAT),
      sender(chatStates = emptyMap(), recorder = recorder).send(PopopxEcoMessageIntent("Alice", "hi")),
    )
    assertEquals(
      PopopxEcoMessageOutcome.Failed(PopopxEcoMessageFailure.SEND_DISABLED),
      sender(chatStates = mapOf(1L to PopopxEcoDirectChatState.SEND_DISABLED), recorder = recorder)
        .send(PopopxEcoMessageIntent("Alice", "hi")),
    )
    // The 2026-12-07 bot finding: the chat-level switch is dead-channel-true for bots, so an
    // unready bot refuses even though its chat state says SEND_ENABLED.
    assertEquals(
      PopopxEcoMessageOutcome.Failed(PopopxEcoMessageFailure.SEND_DISABLED),
      sender(candidates = listOf(bot), chatStates = mapOf(5L to PopopxEcoDirectChatState.SEND_ENABLED), recorder = recorder)
        .send(PopopxEcoMessageIntent("Helper", "hi")),
    )
    assertEquals(0, recorder.delivered.get())

    val ready = Recorder()
    assertEquals(
      PopopxEcoMessageOutcome.Sent,
      sender(candidates = listOf(botReady), chatStates = mapOf(5L to PopopxEcoDirectChatState.SEND_ENABLED), recorder = ready)
        .send(PopopxEcoMessageIntent("Helper", "hi")),
    )
    assertEquals(1, ready.delivered.get())
  }

  @Test
  fun theMembershipGateRefusesBeforeAnythingIsDelivered() = runBlocking {
    val gate = expiredGate()
    val recorder = Recorder()
    val outcome = sender(gate = gate, recorder = recorder).send(PopopxEcoMessageIntent("Alice", "hi"))
    assertEquals(PopopxEcoMessageOutcome.Failed(PopopxEcoMessageFailure.MEMBER_REQUIRED), outcome)
    assertEquals(0, recorder.delivered.get(), "the wire is never touched once the gate refuses")
    assertTrue(gate.paywallRequested.value, "the refusal raises the paywall, exactly like the composer")
  }

  @Test
  fun arefusedDeliveryIsReportedNotSwallowed() = runBlocking {
    val recorder = Recorder(allowed = false)
    assertEquals(
      PopopxEcoMessageOutcome.Failed(PopopxEcoMessageFailure.SEND_REFUSED),
      sender(recorder = recorder).send(PopopxEcoMessageIntent("Alice", "hi")),
    )
    assertEquals(1, recorder.delivered.get())
  }
}

/**
 * The session half: a message command stages a confirm card instead of a model turn, and the only
 * path to the wire is the card's 发送 tap — locked while a send is in flight so a double tap cannot
 * deliver twice. The real [PopopxEcoSession] is driven through the public host install, with the
 * sender's seams and the calendar faked.
 */
class PopopxEcoSessionStagingTest {

  private class StubCalendar : PopopxEcoCalendarAccess {
    val windows = ArrayList<Pair<Long, Long>>()
    override suspend fun rawEvents(windowStartEpochMinutes: Long, windowEndEpochMinutes: Long): List<PopopxRawCalendarEvent> {
      windows.add(windowStartEpochMinutes to windowEndEpochMinutes)
      return emptyList()
    }
    override suspend fun resolveEventId(words: String, windowStartEpochMinutes: Long, windowEndEpochMinutes: Long): String? = null
    override suspend fun apply(write: PopopxCalendarWrite): Boolean = true
    override fun permissionsGranted(): Boolean = true
  }

  private val alice = PopopxEcoRecipient(1, "Alice", active = true)

  private fun install(deliver: suspend (PopopxEcoRecipient, String) -> Boolean): Pair<PopopxEcoSession, StubCalendar> {
    val calendar = StubCalendar()
    val sender = PopopxEcoMessageSender(
      gate = PopopxMembershipGate(PropertiesSettings(Properties()) { }, enforced = false),
      directory = { listOf(alice) },
      chatState = { PopopxEcoDirectChatState.SEND_ENABLED },
      deliver = deliver,
    )
    PopopxEcoAssistantHost.install(PopopxEcoGlue(calendar = calendar, sender = sender))
    return assertNotNull(PopopxEcoAssistantHost.session("staging-test")) to calendar
  }

  @Test
  fun aMessageCommandStagesACardWithoutTouchingTheModelOrCalendar() = runBlocking {
    val (session, calendar) = install { _, _ -> true }
    session.ask("/发消息 Alice：明天见")
    assertEquals(PopopxEcoMessageIntent("Alice", "明天见"), session.stagedMessage)
    assertNull(session.reply)
    assertTrue(calendar.windows.isEmpty(), "a delivery command must not run a model turn: ${calendar.windows}")
    assertTrue(!session.working)
  }

  @Test
  fun theConfirmedSendDeliversAndClearsTheCard() = runBlocking {
    val bodies = ArrayList<String>()
    val (session, _) = install { _, body -> bodies.add(body); true }
    session.ask("给Alice发消息说明天见")
    session.sendStagedMessage()
    assertEquals(listOf("明天见"), bodies)
    assertNull(session.stagedMessage)
    assertNull(session.messageFailure)
    assertEquals("Alice", session.messageSentTo)
  }

  @Test
  fun aFailedSendKeepsTheCardAndNamesItsReason() = runBlocking {
    val (session, _) = install { _, _ -> false }
    session.ask("send a message to Alice saying hello")
    session.sendStagedMessage()
    assertEquals(PopopxEcoMessageIntent("Alice", "hello"), session.stagedMessage)
    assertEquals(PopopxEcoMessageFailure.SEND_REFUSED, session.messageFailure)
    assertNull(session.messageSentTo)
    // 取消 drops the request; retrying after a failure is a new card, never a silent resend.
    session.dismissStagedMessage()
    assertNull(session.stagedMessage)
    assertNull(session.messageFailure)
  }

  @Test
  fun aSentenceAboutMessagingRunsTheNormalTurnInsteadOfStaging() = runBlocking {
    val (session, calendar) = install { _, _ -> true }
    session.ask("给Alice发消息吧")
    assertNull(session.stagedMessage)
    assertTrue(calendar.windows.isNotEmpty(), "a non-command line must fall through to the model turn")
  }

  @Test
  fun backgroundingDropsTheStagedCard() = runBlocking {
    val (session, _) = install { _, _ -> true }
    session.ask("/发消息 Alice：明天见")
    session.enteredBackground()
    assertNull(session.stagedMessage)
    assertNull(session.messageFailure)
  }

  @Test
  fun aSecondTapWhileSendingCannotDeliverTwice() = runBlocking {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val calls = AtomicInteger(0)
    val (session, _) = install { _, _ ->
      calls.incrementAndGet()
      entered.countDown()
      release.await(5, java.util.concurrent.TimeUnit.SECONDS)
      true
    }
    session.ask("/发消息 Alice：明天见")
    val first = launch(Dispatchers.Default) { session.sendStagedMessage() }
    assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS), "the first send must reach the wire")
    withTimeout(5_000) { session.sendStagedMessage() } // the double tap: must return while working
    assertEquals(1, calls.get(), "the working lock must refuse the second delivery")
    release.countDown()
    first.join()
    assertEquals(1, calls.get())
    assertNull(session.stagedMessage)
    assertEquals("Alice", session.messageSentTo)
  }
}
