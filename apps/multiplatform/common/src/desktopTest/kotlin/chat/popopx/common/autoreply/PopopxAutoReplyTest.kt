package chat.popopx.common.autoreply

import chat.popopx.common.commerce.PopopxMembershipGate
import chat.popopx.common.copilot.PopopxCalendarWrite
import chat.popopx.common.copilot.PopopxEcoAssistantHost
import chat.popopx.common.copilot.PopopxEcoCalendarAccess
import chat.popopx.common.copilot.PopopxEcoDirectChatState
import chat.popopx.common.copilot.PopopxEcoGlue
import chat.popopx.common.copilot.PopopxEcoMessageFailure
import chat.popopx.common.copilot.PopopxEcoMessageSender
import chat.popopx.common.copilot.PopopxEcoRecipient
import chat.popopx.common.copilot.PopopxEcoSession
import chat.popopx.common.copilot.PopopxRawCalendarEvent
import chat.popopx.common.localai.PopopxLocalModelCatalog
import chat.popopx.common.views.localai.formatPopopxHhMm
import chat.popopx.common.views.localai.parsePopopxHhMm
import com.russhwolf.settings.PropertiesSettings
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The three trust tiers, pinned as one pure decision each.
 *
 * The brief's six acceptance behaviours live here at the layer that decides them: whole-day
 * calendar windows are pinned in the copilot suite, and drafting / whitelist auto-send / risk
 * downgrade / loop breaker / quiet hours are decided by [PopopxAutoReplyDecider] — so each one can
 * be proven without a model, a network or a `ChatModel`.
 */
class PopopxAutoReplyDeciderTest {

  private val ledger = PopopxAutoReplyLedger()

  private fun incoming(
    text: String = "你好",
    chatKey: String = "1:1",
    contactId: Long = 1L,
    isDirect: Boolean = true,
    active: Boolean = true,
    isBot: Boolean = false,
  ) = PopopxAutoReplyIncoming(chatKey, contactId, isDirect, active, isBot, text)

  private fun decide(
    input: PopopxAutoReplyIncoming = incoming(),
    config: PopopxAutoReplyConfig = PopopxAutoReplyConfig(mode = PopopxAutoReplyMode.WHITELIST, whitelist = setOf(1L)),
    nowMs: Long = 1_000L,
    minuteOfDay: Int = 12 * 60,
    sentToday: Int = 0,
    memberAllowed: Boolean = true,
  ) = PopopxAutoReplyDecider.decide(input, config, ledger, nowMs, minuteOfDay, sentToday, memberAllowed)

  @Test
  fun theFloorShapesNeverReply() {
    assertEquals(
      PopopxAutoReplyDecision(PopopxAutoReplyAction.IGNORE, PopopxAutoReplyReason.GROUP_CHAT),
      decide(incoming(isDirect = false, text = "大家好")),
    )
    assertEquals(
      PopopxAutoReplyDecision(PopopxAutoReplyAction.IGNORE, PopopxAutoReplyReason.BOT_CHAT),
      decide(incoming(isBot = true)),
    )
    assertEquals(
      PopopxAutoReplyDecision(PopopxAutoReplyAction.IGNORE, PopopxAutoReplyReason.STRANGER_OR_NO_CHAT),
      decide(incoming(active = false)),
    )
    // Machine speech never gets a machine answer — even when the peer edits the marker a little.
    assertEquals(
      PopopxAutoReplyDecision(PopopxAutoReplyAction.IGNORE, PopopxAutoReplyReason.MACHINE_MESSAGE),
      decide(incoming(text = "收到\n——本机助理")),
    )
    assertEquals(
      PopopxAutoReplyDecision(PopopxAutoReplyAction.IGNORE, PopopxAutoReplyReason.MACHINE_MESSAGE),
      decide(incoming(text = "sent by an on-device assistant")),
    )
  }

  @Test
  fun offAndDraftTiersDoWhatTheySay() {
    assertEquals(
      PopopxAutoReplyDecision(PopopxAutoReplyAction.IGNORE, PopopxAutoReplyReason.MODE_OFF),
      decide(config = PopopxAutoReplyConfig(mode = PopopxAutoReplyMode.OFF)),
    )
    assertEquals(
      PopopxAutoReplyDecision(PopopxAutoReplyAction.DRAFT, PopopxAutoReplyReason.DRAFT_MODE),
      decide(config = PopopxAutoReplyConfig(mode = PopopxAutoReplyMode.DRAFT)),
    )
  }

  @Test
  fun theWhitelistTierSendsForListedContactsOnly() {
    assertEquals(
      PopopxAutoReplyDecision(PopopxAutoReplyAction.DRAFT, PopopxAutoReplyReason.NOT_WHITELISTED),
      decide(config = PopopxAutoReplyConfig(mode = PopopxAutoReplyMode.WHITELIST, whitelist = setOf(2L))),
    )
    assertEquals(
      PopopxAutoReplyDecision(PopopxAutoReplyAction.AUTO_SEND, PopopxAutoReplyReason.WHITELIST_AUTO),
      decide(),
    )
  }

  @Test
  fun highRiskMessagesDowngradeToDrafts() {
    val whitelisted = PopopxAutoReplyConfig(mode = PopopxAutoReplyMode.WHITELIST, whitelist = setOf(1L))
    for (text in listOf(
      "帮我转 500 块",
      "把验证码发我一下",
      "明天有什么日程安排？",
      "Could you transfer the deposit today?",
      "What's my password again?",
      "Can we schedule a meeting?",
    )) {
      val decision = decide(incoming(text = text), whitelisted)
      assertEquals(PopopxAutoReplyAction.DRAFT, decision.action, "downgraded for: $text")
      assertEquals(PopopxAutoReplyReason.HIGH_RISK_DOWNGRADE, decision.reason, "reason for: $text")
      assertTrue(decision.downgraded, "marked as a hold-back for: $text")
    }
    // The word-boundary rule: benign words that merely contain a risky fragment stay auto-sendable.
    assertFalse(PopopxAutoReplyRisk.isHighRisk("the display is fine"))
    assertFalse(PopopxAutoReplyRisk.isHighRisk("we went bankrupt"))
    assertTrue(PopopxAutoReplyRisk.isHighRisk("the bank called"))
    assertTrue(PopopxAutoReplyRisk.isHighRisk("please pay me now"))
    assertFalse(PopopxAutoReplyRisk.isHighRisk("今天天气不错"))
    // Amounts and transfer intent fire even without the 转账 term itself.
    assertTrue(PopopxAutoReplyRisk.isHighRisk("借我 200 元"))
    assertTrue(PopopxAutoReplyRisk.isHighRisk("先转给我吧"))
    assertFalse(PopopxAutoReplyRisk.isHighRisk("转速有点快"))
    assertFalse(PopopxAutoReplyRisk.isHighRisk("这块蛋糕真好吃"))
  }

  @Test
  fun theLoopBreakerDowngradesAfterThreeInAWindow() {
    val whitelisted = PopopxAutoReplyConfig(mode = PopopxAutoReplyMode.WHITELIST, whitelist = setOf(1L))
    repeat(3) { index -> ledger.record("1:1", index * 1_000L) }
    val fourth = decide(nowMs = 3_000L, config = whitelisted)
    assertEquals(PopopxAutoReplyAction.DRAFT, fourth.action)
    assertEquals(PopopxAutoReplyReason.LOOP_BREAK, fourth.reason)
    assertTrue(fourth.downgraded)
    // The window forgets: one full window later the same chat may auto-send again.
    assertEquals(
      PopopxAutoReplyAction.AUTO_SEND,
      decide(nowMs = 3_000L + 10 * 60 * 1_000L + 1, config = whitelisted).action,
    )
  }

  @Test
  fun quietHoursInterceptTheWhitelistTier() {
    val quiet = PopopxAutoReplyConfig(
      mode = PopopxAutoReplyMode.WHITELIST,
      whitelist = setOf(1L),
      quietEnabled = true,
      quietStartMinute = 22 * 60,
      quietEndMinute = 8 * 60,
    )
    val lateNight = decide(minuteOfDay = 23 * 60, config = quiet)
    assertEquals(PopopxAutoReplyAction.DRAFT, lateNight.action)
    assertEquals(PopopxAutoReplyReason.QUIET_HOURS, lateNight.reason)
    assertEquals(PopopxAutoReplyReason.QUIET_HOURS, decide(minuteOfDay = 7 * 60, config = quiet).reason)
    assertEquals(PopopxAutoReplyAction.AUTO_SEND, decide(minuteOfDay = 12 * 60, config = quiet).action)
  }

  @Test
  fun theDailyCapAndMembershipHoldBackToDrafts() {
    val whitelisted = PopopxAutoReplyConfig(mode = PopopxAutoReplyMode.WHITELIST, whitelist = setOf(1L), dailyCap = 5)
    val capped = decide(config = whitelisted, sentToday = 5)
    assertEquals(PopopxAutoReplyReason.DAILY_CAP, capped.reason)
    assertTrue(capped.downgraded)
    val memberless = decide(config = whitelisted, memberAllowed = false)
    assertEquals(PopopxAutoReplyReason.MEMBER_REQUIRED, memberless.reason)
    assertTrue(memberless.downgraded)
  }

  @Test
  fun quietWindowMathWrapsMidnight() {
    // Wrap: 22:00–08:00.
    assertTrue(PopopxAutoReplyDecider.inQuietHours(22 * 60, 22 * 60, 8 * 60))
    assertTrue(PopopxAutoReplyDecider.inQuietHours(23 * 60, 22 * 60, 8 * 60))
    assertTrue(PopopxAutoReplyDecider.inQuietHours(7 * 60 + 59, 22 * 60, 8 * 60))
    assertFalse(PopopxAutoReplyDecider.inQuietHours(8 * 60, 22 * 60, 8 * 60))
    assertFalse(PopopxAutoReplyDecider.inQuietHours(21 * 60 + 59, 22 * 60, 8 * 60))
    // Normal window: 08:00–22:00, end exclusive.
    assertTrue(PopopxAutoReplyDecider.inQuietHours(8 * 60, 8 * 60, 22 * 60))
    assertFalse(PopopxAutoReplyDecider.inQuietHours(22 * 60, 8 * 60, 22 * 60))
    // start == end means there is no quiet window at all.
    assertFalse(PopopxAutoReplyDecider.inQuietHours(12 * 60, 0, 0))
  }

  @Test
  fun aPerChatOverrideBeatsTheGlobalMode() {
    val global = PopopxAutoReplyConfig(mode = PopopxAutoReplyMode.WHITELIST, whitelist = setOf(1L))
    assertEquals(PopopxAutoReplyMode.WHITELIST, global.modeFor(1L))
    val offHere = global.withChatOverride(1L, PopopxAutoReplyMode.OFF)
    assertEquals(PopopxAutoReplyMode.OFF, offHere.modeFor(1L))
    assertEquals(PopopxAutoReplyMode.WHITELIST, offHere.modeFor(2L), "one chat's override must not leak")
    assertEquals(
      PopopxAutoReplyReason.MODE_OFF,
      decide(config = offHere).reason,
    )
    val draftHere = global.withChatOverride(1L, PopopxAutoReplyMode.DRAFT)
    assertEquals(PopopxAutoReplyReason.DRAFT_MODE, decide(config = draftHere).reason)
    // Clearing the override falls back to the global mode.
    assertEquals(PopopxAutoReplyMode.WHITELIST, draftHere.withChatOverride(1L, null).modeFor(1L))
  }
}

class PopopxAutoReplyLedgerAndTextTest {

  @Test
  fun theLedgerCountsOnlyInsideTheWindow() {
    val ledger = PopopxAutoReplyLedger(windowMs = 60_000L, maxConsecutive = 3)
    ledger.record("c", 0L)
    ledger.record("c", 10_000L)
    assertEquals(2, ledger.countInWindow("c", 20_000L))
    assertFalse(ledger.isCircuitBroken("c", 20_000L))
    ledger.record("c", 30_000L)
    assertTrue(ledger.isCircuitBroken("c", 30_000L))
    assertFalse(ledger.isCircuitBroken("c", 60_001L), "entries older than the window must not count")
    assertFalse(ledger.isCircuitBroken("other", 30_000L))
  }

  @Test
  fun theMarkerIsAppendedOnceAndRespectsTheToggle() {
    assertEquals("hi\n——本机助理", PopopxAutoReplyText.withMarker("hi", enabled = true))
    assertEquals("hi\n——本机助理", PopopxAutoReplyText.withMarker("hi\n——本机助理", enabled = true))
    assertEquals("hi", PopopxAutoReplyText.withMarker("hi", enabled = false))
    assertTrue(PopopxAutoReplyText.hasMarker("由本機助理代回"))
    assertTrue(PopopxAutoReplyText.hasMarker("This answer comes from an on-device assistant."))
    assertFalse(PopopxAutoReplyText.hasMarker("晚上一起吃饭吗"))
  }
}

class PopopxAutoReplyDrafterTest {

  private fun incoming(text: String) = PopopxAutoReplyIncoming("1:1", 1L, isDirect = true, contactActive = true, text = text)

  private val shanghai = TimeZone.of("Asia/Shanghai")
  private val fixedClock = object : Clock {
    override fun now(): Instant = Instant.parse("2026-12-10T09:39:00Z")
  }
  private val fixedEpochMs = Instant.parse("2026-12-10T09:39:00Z").toEpochMilliseconds()
  private val HOUR_MS = 3_600_000L

  private fun line(text: String, fromOwner: Boolean = false, ageMs: Long = 0) =
    PopopxAutoReplyHistoryLine(text, fromOwner, fixedEpochMs - ageMs)

  @Test
  fun theModelSeamIsPreferredWhenItAnswers() = runBlocking {
    val drafter = PopopxAutoReplyDrafter { _, _ -> "  model says hi  " }
    assertEquals("model says hi", drafter.draft(incoming("你好"), PopopxAutoReplyConfig()))
  }

  @Test
  fun aDormantBridgeFallsBackPerPersonaAndLanguage() = runBlocking {
    val drafter = PopopxAutoReplyDrafter { _, _ -> null }
    val zh = drafter.draft(incoming("你好"), PopopxAutoReplyConfig(persona = PopopxAutoReplyPersona.PROFESSIONAL))
    assertEquals("收到，我看一下，稍后回复你。", zh)
    val en = drafter.draft(incoming("hello"), PopopxAutoReplyConfig(persona = PopopxAutoReplyPersona.PROFESSIONAL))
    assertTrue(en.startsWith("Got it"), en)
    val friendly = drafter.draft(incoming("你好"), PopopxAutoReplyConfig(persona = PopopxAutoReplyPersona.FRIENDLY))
    assertTrue(friendly.contains("好嘞"), friendly)
    val support = drafter.draft(incoming("hello"), PopopxAutoReplyConfig(persona = PopopxAutoReplyPersona.SUPPORT))
    assertTrue(support.contains("received your message"), support)
  }

  @Test
  fun blankAndOverlongModelOutputIsContained() = runBlocking {
    val blank = PopopxAutoReplyDrafter { _, _ -> "   " }
    assertEquals(
      "收到，我看一下，稍后回复你。",
      blank.draft(incoming("你好"), PopopxAutoReplyConfig()),
    )
    val overlong = PopopxAutoReplyDrafter { _, _ -> "x".repeat(900) }
    assertEquals(
      PopopxAutoReplyDrafter.MAX_DRAFT_CHARS,
      overlong.draft(incoming("hi"), PopopxAutoReplyConfig()).length,
    )
  }

  @Test
  fun thePromptCarriesTheMessageAndTheOwnersRules() {
    val prompt = PopopxAutoReplyPrompt.build(
      text = "在吗",
      persona = PopopxAutoReplyPersona.PROFESSIONAL,
      guidelines = listOf("Rule A"),
      customPrompt = "be extra brief",
    )
    assertTrue(prompt.contains("在吗"))
    assertTrue(prompt.contains("- Rule A"))
    assertTrue(prompt.contains("be extra brief"))
    assertTrue(prompt.contains("professional"))
  }

  /**
   * The iOS device test that caught Qwen3 1.7B parroting 「在茶馆喝茶，要不要一起来」 back as the
   * owner's own utterance: the template must label both sides, forbid echoing the received message,
   * and end on the owner's reply cue so the model continues as the owner, not as the other person.
   */
  @Test
  fun thePromptAnchorsBothRolesAndForbidsParroting() {
    val received = "在茶馆喝茶，要不要一起来"
    val prompt = PopopxAutoReplyPrompt.build(
      text = received,
      persona = PopopxAutoReplyPersona.FRIENDLY,
      guidelines = listOf("Rule A"),
      customPrompt = "",
    )
    assertTrue(
      prompt.contains("你是机主本人的私密通信助理，正在代表我（机主）回复对方刚发来的最后一条消息。"),
      "the role anchor names who is speaking and who is answering",
    )
    assertTrue(
      prompt.contains("严禁复述、改写或模仿对方刚说的内容"),
      "the anti-parroting rule must be explicit",
    )
    assertTrue(
      prompt.contains("不推理，直接输出1~2句简短自然的最终回复"),
      "the no-reasoning, one-to-two-sentence constraint must be explicit",
    )
    assertTrue(prompt.contains("对方：$received"), "the received message is labelled as the other person's line")
    assertTrue(
      prompt.trimEnd().endsWith("我（机主）的回复："),
      "the prompt must end on the owner's reply cue so generation continues as the owner",
    )
    assertTrue(
      prompt.indexOf("对方：$received") < prompt.indexOf("我（机主）的回复："),
      "the other person's line comes before the reply cue",
    )
  }

  @Test
  fun theReportedPocketParrotIsCaughtRetriedOnceAndDegraded() = runBlocking {
    // The pocket report, verbatim: peer asks the time, the 0.3B model answers by repeating the
    // question with a fragment hanging off it.
    val peer = "明天上午你几点有时间？"
    val parrot = "明天上午你几点有时间？我来给你点。"
    val prompts = ArrayList<String>()
    val drafter = PopopxAutoReplyDrafter(
      activeModelId = { PopopxLocalModelCatalog.POCKET03_ID },
      clock = fixedClock,
      timeZone = shanghai,
      generate = { prompt, _ ->
        prompts.add(prompt)
        parrot
      },
    )
    val draft = drafter.draft(incoming(peer), PopopxAutoReplyConfig(persona = PopopxAutoReplyPersona.FRIENDLY))
    assertEquals("我确认下时间回复你。", draft, "the parrot must degrade to the deterministic time template")
    assertEquals(2, prompts.size, "exactly one retry after a parrot")
    // The first turn ran the compact template — exact, with the fixed clock.
    assertEquals(
      "你是「我」，正在用「热心的朋友」的口吻回复「对方」。直接回答对方的问题，绝对不要重复对方说的话，只输出1句简短回复。\n" +
        "当前时间：2026-12-10 周四 17:39\n[最新消息]\n对方：明天上午你几点有时间？\n我：",
      prompts[0],
    )
    // The retry carries the rejection notice in front of the same five-line frame.
    assertEquals(
      "上一次的回复复述了对方的话，已被拦截：不要再复述对方的话。\n" + prompts[0],
      prompts[1],
    )
  }

  @Test
  fun theRetrySucceedsAndItsFreshReplyIsTheDraft() = runBlocking {
    val replies = ArrayDeque(listOf("明天上午你几点有时间？我来给你点。", "明天上午十点我都有空。"))
    val drafter = PopopxAutoReplyDrafter(
      activeModelId = { PopopxLocalModelCatalog.POCKET03_ID },
      clock = fixedClock,
      timeZone = shanghai,
      generate = { _, _ -> replies.removeFirstOrNull() },
    )
    val draft = drafter.draft(incoming("明天上午你几点有时间？"), PopopxAutoReplyConfig())
    assertEquals("明天上午十点我都有空。", draft)
    assertTrue(replies.isEmpty(), "the retry must have been consumed")
  }

  @Test
  fun aParrotOnABiggerModelGetsTheCompactRetryAndANonTimePeerGetsThePersonaTemplate() = runBlocking {
    val peer = "在茶馆喝茶，要不要一起来"
    val replies = ArrayDeque(listOf("在茶馆喝茶，要不要一起来？", "在茶馆喝茶，要不要一起来？"))
    val prompts = ArrayList<String>()
    val drafter = PopopxAutoReplyDrafter(
      activeModelId = { PopopxLocalModelCatalog.QWEN17_ID },
      clock = fixedClock,
      timeZone = shanghai,
      generate = { prompt, _ ->
        prompts.add(prompt)
        replies.removeFirstOrNull()
      },
    )
    val draft = drafter.draft(incoming(peer), PopopxAutoReplyConfig(persona = PopopxAutoReplyPersona.FRIENDLY))
    assertEquals("好嘞，看到啦，晚点聊～", draft, "a non-time parrot degrades to the persona template")
    assertEquals(2, prompts.size)
    // A big model keeps the full rule template on the first turn...
    assertTrue("Rules:" in prompts[0])
    assertTrue(prompts[0].trimEnd().endsWith("我（机主）的回复："))
    // ...and the retry is the compact frame with the rejection notice.
    assertTrue(prompts[1].startsWith("上一次的回复复述了对方的话"), prompts[1])
  }

  @Test
  fun theCompactTemplateIsTheFivePinnedHighContrastLines() {
    val prompt = PopopxAutoReplyPrompt.buildCompact(
      "明天上午你几点有时间？",
      "领导",
      LocalDateTime(2026, 12, 10, 17, 39),
    )
    assertEquals(
      "你是「我」，正在用「领导」的口吻回复「对方」。直接回答对方的问题，绝对不要重复对方说的话，只输出1句简短回复。\n" +
        "当前时间：2026-12-10 周四 17:39\n" +
        "[最新消息]\n" +
        "对方：明天上午你几点有时间？\n" +
        "我：",
      prompt,
    )
    assertEquals(5, prompt.split("\n").size, "the compact frame is five lines, nothing else")
    assertTrue(prompt.endsWith("我："))
    // Must-be-0 controls: none of the long rule block may survive into the compact frame.
    assertFalse("Rules:" in prompt)
    assertFalse("当前本机时间" in prompt)
    assertFalse("你是机主本人的私密通信助理" in prompt)
    assertFalse("严禁复述、改写或模仿对方刚说的内容" in prompt)
    // A role name with line breaks cannot forge extra frame lines.
    val forged = PopopxAutoReplyPrompt.buildCompact("在吗", "领\n导", LocalDateTime(2026, 12, 10, 17, 39))
    assertEquals(5, forged.split("\n").size, "a newline in the role name must fold to a space")
    assertTrue(forged.contains("「领 导」"))
  }

  @Test
  fun compactSelectionMatchesThePocketIdExactly() {
    assertEquals("mnn-pocket-0.3b", PopopxLocalModelCatalog.POCKET03_ID)
    assertTrue(PopopxAutoReplyPrompt.isCompactModel(PopopxLocalModelCatalog.POCKET03_ID))
    for (id in listOf(
      PopopxLocalModelCatalog.QWEN17_ID,
      PopopxLocalModelCatalog.QWEN4B_ID,
      "mnn-pocket-0.3b-x",
      "MNN-POCKET-0.3B",
      null,
      "",
    )) {
      assertFalse(PopopxAutoReplyPrompt.isCompactModel(id), "unexpected compact selection for: $id")
    }
  }

  @Test
  fun theDrafterSendsTheCompactFrameOnlyForTheLightTier() = runBlocking {
    var captured: String? = null
    val pocket = PopopxAutoReplyDrafter(
      activeModelId = { PopopxLocalModelCatalog.POCKET03_ID },
      clock = fixedClock,
      timeZone = shanghai,
      generate = { prompt, _ ->
        captured = prompt
        "好的。"
      },
    )
    pocket.draft(incoming("在吗"), PopopxAutoReplyConfig())
    assertTrue(
      assertNotNull(captured).startsWith("你是「我」，正在用「专业助理」的口吻回复「对方」"),
      "the pocket turn must use the compact frame",
    )
    var fullCaptured: String? = null
    val qwen = PopopxAutoReplyDrafter(
      activeModelId = { PopopxLocalModelCatalog.QWEN17_ID },
      clock = fixedClock,
      timeZone = shanghai,
      generate = { prompt, _ ->
        fullCaptured = prompt
        "好的。"
      },
    )
    qwen.draft(incoming("在吗"), PopopxAutoReplyConfig())
    val full = assertNotNull(fullCaptured)
    assertTrue("Rules:" in full)
    assertTrue(full.trimEnd().endsWith("我（机主）的回复："))
  }

  @Test
  fun theParrotGuardFlagsTheReportedShapesAndSparesRealAnswers() {
    val peer = "明天上午你几点有时间？"
    // The report: question plus a hanging fragment — starts-with and 100% overlap both fire.
    assertTrue(PopopxParrotGuard.repeatsPeer("明天上午你几点有时间？我来给你点。", peer))
    // Punctuation-stripped exact echo (ends are stripped before comparing).
    assertTrue(PopopxParrotGuard.repeatsPeer("「明天上午你几点有时间？」", peer))
    // A real answer, a persona line and an unrelated reply all pass.
    assertFalse(PopopxParrotGuard.repeatsPeer("明天上午十点我都有空。", peer))
    assertFalse(PopopxParrotGuard.repeatsPeer("好嘞，看到啦，晚点聊～", peer))
    assertFalse(PopopxParrotGuard.repeatsPeer("收到，我看一下，稍后回复你。", peer))
    // Short turns carry no measurable overlap signal: only exact equality flags them.
    assertTrue(PopopxParrotGuard.repeatsPeer("好", "好"))
    assertFalse(PopopxParrotGuard.repeatsPeer("好的，明天见。", "好"))
    // Accepting a short proposal naturally repeats it — an answer, never a parrot.
    assertFalse(PopopxParrotGuard.repeatsPeer("好的，明天三点见。", "明天三点见？"))
    assertFalse(PopopxParrotGuard.repeatsPeer("明天上午十点见。", "明天上午见？"))
    // The 70% bar: on a 10-char peer, 7 shared contiguous chars fire, 6 do not.
    val ten = "一二三四五六七八九十"
    assertTrue(PopopxParrotGuard.repeatsPeer("先问下一二三四五六七再说", ten))
    assertFalse(PopopxParrotGuard.repeatsPeer("先问下一二三四五六再说", ten))
    // ASCII repeats compare case-insensitively.
    assertTrue(PopopxParrotGuard.repeatsPeer("Hangzhou 3pm? sounds good", "hangzhou 3pm?"))
    // Empties never flag.
    assertFalse(PopopxParrotGuard.repeatsPeer("", peer))
    assertFalse(PopopxParrotGuard.repeatsPeer("好的", ""))
  }

  @Test
  fun aBlankCompletionOnTheCompactTurnIsADraftlessTurn() = runBlocking {
    // A blank completion is "no model spoke": persona template, one call, no retry, no parrot path.
    val calls = ArrayList<String>()
    val blank = PopopxAutoReplyDrafter(
      activeModelId = { PopopxLocalModelCatalog.POCKET03_ID },
      clock = fixedClock,
      timeZone = shanghai,
      generate = { prompt, _ ->
        calls.add(prompt)
        "   "
      },
    )
    assertEquals(
      "收到，我看一下，稍后回复你。",
      blank.draft(incoming("明天上午你几点有时间？"), PopopxAutoReplyConfig()),
    )
    assertEquals(1, calls.size, "a draftless turn must not trigger the parrot retry")
    // The parrot fallback itself: time questions get the schedule line, everything else the persona line.
    val quiet = PopopxAutoReplyDrafter { _, _ -> null }
    assertEquals("我确认下时间回复你。", quiet.parrotFallback("明天上午你几点有时间？", PopopxAutoReplyPersona.PROFESSIONAL))
    assertEquals("我确认下时间回复你。", quiet.parrotFallback("这周六有空吗", PopopxAutoReplyPersona.FRIENDLY))
    assertEquals("好嘞，看到啦，晚点聊～", quiet.parrotFallback("在茶馆喝茶，要不要一起来", PopopxAutoReplyPersona.FRIENDLY))
    assertEquals(
      "Got it — I'll take a look and get back to you shortly.",
      quiet.parrotFallback("when are you free?", PopopxAutoReplyPersona.PROFESSIONAL),
    )
  }

  @Test
  fun theHistoryWindowTrimsByModelTierAndDecaysStaleTurns() {
    // Twenty hourly turns, newest at the fixed clock: the light tier reads 6–8, the big tier 12–16.
    val hourly = (1..20).map { i -> line("m$i", ageMs = i * HOUR_MS) }
    val pocket = PopopxAutoReplyHistory.prepare(hourly, light = true, nowMs = fixedEpochMs)
    assertEquals(8, pocket.size, "the light tier reads at most eight turns")
    assertEquals(listOf("m8", "m7", "m6", "m5", "m4", "m3", "m2", "m1"), pocket.map { it.text })
    assertEquals(pocket.sortedBy { it.atMs }, pocket, "the window stays chronological")
    val large = PopopxAutoReplyHistory.prepare(hourly, light = false, nowMs = fixedEpochMs)
    assertEquals(16, large.size, "a bigger model reads up to sixteen turns")
    assertEquals("m16", large.first().text)
    assertEquals("m1", large.last().text)

    // Five-hour spacing: everything past 12h is stale; only the two freshest stale turns survive light.
    val sparse = (1..10).map { i -> line("s$i", ageMs = i * 5 * HOUR_MS) }
    val decayed = PopopxAutoReplyHistory.prepare(sparse, light = true, nowMs = fixedEpochMs)
    assertEquals(
      listOf("s4", "s3", "s2", "s1"),
      decayed.map { it.text },
      "at most two cross-day turns survive the light window",
    )
    assertEquals(
      10,
      PopopxAutoReplyHistory.prepare(sparse, light = false, nowMs = fixedEpochMs).size,
      "the big model has no decay and keeps all ten",
    )

    // The「6～8」floor: a six-turn fresh conversation is delivered whole.
    val six = (1..6).map { i -> line("f$i", ageMs = i * 60_000L) }
    assertEquals(6, PopopxAutoReplyHistory.prepare(six, light = true, nowMs = fixedEpochMs).size)
  }

  @Test
  fun historyBadgesAreStrippedAndBoilerplateAutoRepliesAreDropped() {
    assertEquals(
      "好嘞，看到啦，晚点聊～",
      PopopxAutoReplyHistory.clean("好嘞，看到啦，晚点聊～\n——本机助理"),
    )
    assertEquals("收到，我看一下。", PopopxAutoReplyHistory.clean("收到，我看一下。[本机助理·自动应答]"))
    assertEquals("好的，明天见。", PopopxAutoReplyHistory.clean("好的，明天见。[本机助理]"))
    assertEquals(
      "嗯，等你。",
      PopopxAutoReplyHistory.clean("嗯，等你。\n[本机助理·自动应答]\n——本机助理"),
      "stacked badges strip in one pass",
    )

    val lines = listOf(
      line("一会喝茶？", ageMs = 3 * HOUR_MS),
      line("好，先去占座。——本机助理", fromOwner = true, ageMs = 2 * HOUR_MS),
      line("别怕，我懂你，一切都会好的。[本机助理·自动应答]", fromOwner = true, ageMs = HOUR_MS),
      line("[本机助理]", fromOwner = true, ageMs = 30 * 60_000L),
    )
    val prepared = PopopxAutoReplyHistory.prepare(lines, light = true, nowMs = fixedEpochMs)
    assertEquals(
      listOf("一会喝茶？", "好，先去占座。"),
      prepared.map { it.text },
      "badges are stripped and a boilerplate auto line never becomes context",
    )
    assertEquals(
      listOf("对方：一会喝茶？", "我：好，先去占座。"),
      PopopxAutoReplyHistory.render(prepared),
      "the recent block aligns both sides with strict 我：/对方： labels",
    )
  }

  @Test
  fun theReportedRevoiceBoilerplateReplyIsInterceptedAndTheRetryKeepsTheWindow() = runBlocking {
    val history = listOf(line("一会喝茶？", ageMs = HOUR_MS))
    val peer = "10点如何"
    val bad = "10点怎么？我来给你个轻松的建议"
    val good = "十点我都方便，在茶馆等你。"
    val prompts = ArrayList<String>()
    val replies = ArrayDeque(listOf(bad, good))
    val drafter = PopopxAutoReplyDrafter(
      activeModelId = { PopopxLocalModelCatalog.POCKET03_ID },
      clock = fixedClock,
      timeZone = shanghai,
      generate = { prompt, _ ->
        prompts.add(prompt)
        replies.removeFirstOrNull()
      },
    )
    val draft = drafter.draft(incoming(peer), PopopxAutoReplyConfig(persona = PopopxAutoReplyPersona.FRIENDLY), history)
    assertEquals(good, draft, "the retry's natural reply is the draft")
    assertEquals(2, prompts.size, "a revoice takes exactly one retry")
    // The first turn injects the recent window between the time line and the latest turn.
    assertTrue(
      prompts[0].startsWith(
        "你是「我」，正在用「热心的朋友」的口吻回复「对方」。直接回答对方的问题，绝对不要重复对方说的话，只输出1句简短回复。\n" +
          "当前时间：2026-12-10 周四 17:39\n" +
          "严禁套话：「我来给你建议」「别怕」「我懂你」「作为你的助理」这类话一律不要出现，像真人一样自然聊天。\n" +
          "[近期对话]\n对方：一会喝茶？\n[最新消息]\n对方：10点如何\n我：",
      ),
      prompts[0],
    )
    // A revoice rejection gets its own notice in front of the same windowed frame.
    assertTrue(prompts[1].startsWith("上一次的回复在跟着对方的话头复述，已被拦截"), prompts[1])
    assertTrue("[近期对话]\n对方：一会喝茶？" in prompts[1], "the retry frame keeps the window")
  }

  @Test
  fun cannedAssistantSpeakIsInterceptedWithItsOwnNotice() = runBlocking {
    val peer = "最近压力好大"
    val bad = "别怕，我懂你，一切都会好的。"
    val good = "嗯，最近辛苦你了，要不要一起走走？"
    val replies = ArrayDeque(listOf(bad, good))
    val prompts = ArrayList<String>()
    val drafter = PopopxAutoReplyDrafter(
      activeModelId = { PopopxLocalModelCatalog.QWEN17_ID },
      clock = fixedClock,
      timeZone = shanghai,
      generate = { prompt, _ ->
        prompts.add(prompt)
        replies.removeFirstOrNull()
      },
    )
    assertEquals(good, drafter.draft(incoming(peer), PopopxAutoReplyConfig(persona = PopopxAutoReplyPersona.FRIENDLY)))
    assertTrue(prompts[1].startsWith("上一次的回复说了套话，已被拦截"), prompts[1])
    // Still boilerplate on the retry: the deterministic persona line lands instead.
    val calls = ArrayList<String>()
    val stuck = PopopxAutoReplyDrafter(
      activeModelId = { PopopxLocalModelCatalog.QWEN17_ID },
      clock = fixedClock,
      timeZone = shanghai,
      generate = { prompt, _ ->
        calls.add(prompt)
        "作为你的助理，我建议你早点休息。"
      },
    )
    assertEquals(
      "好嘞，看到啦，晚点聊～",
      stuck.draft(incoming(peer), PopopxAutoReplyConfig(persona = PopopxAutoReplyPersona.FRIENDLY)),
    )
    assertEquals(2, calls.size, "first turn + one retry, then the persona template")
  }

  @Test
  fun revoiceDetectionTargetsShortTimeAsksAndSparesRealAnswers() {
    // The reported variant: 「10点如何」 bounced back as 「10点怎么？」
    assertTrue(PopopxParrotGuard.revoicesShortAsk("10点怎么？我来给你个轻松的建议", "10点如何"))
    // Whole-peer prefix with a trailing question is still a re-ask.
    assertTrue(PopopxParrotGuard.revoicesShortAsk("10点如何呀？", "10点如何"))
    // No question mark: an answer, not a re-ask.
    assertFalse(PopopxParrotGuard.revoicesShortAsk("10点可以的", "10点如何"))
    // Different opening: a real answer passes.
    assertFalse(PopopxParrotGuard.revoicesShortAsk("十点可以吗？", "10点如何"))
    assertFalse(PopopxParrotGuard.revoicesShortAsk("好的，明天三点见。", "明天三点见？"))
    // A peer without a time/number word never triggers the rule.
    assertFalse(PopopxParrotGuard.revoicesShortAsk("三点可以吗？", "怎么样都好"))
    // Long peers belong to repeatsPeer, not this rule.
    assertFalse(PopopxParrotGuard.revoicesShortAsk("明天上午你几点到？", "明天上午你几点有时间？"))
  }

  @Test
  fun boilerplateDetectionCoversTheBriefsThreeShapesAndSparesNaturalLines() {
    assertTrue(PopopxParrotGuard.isBoilerplate("10点怎么？我来给你个轻松的建议"))
    assertTrue(PopopxParrotGuard.isBoilerplate("作为你的助理，我可以帮你安排"))
    assertTrue(PopopxParrotGuard.isBoilerplate("作为您的AI助理，已为您记录"))
    assertTrue(PopopxParrotGuard.isBoilerplate("别怕，我懂你，一切都会好的。"))
    assertTrue(PopopxParrotGuard.isBoilerplate("我懂你，别怕。"))
    // Natural lines pass.
    assertFalse(PopopxParrotGuard.isBoilerplate("这份建议书明天给你。"))
    assertFalse(PopopxParrotGuard.isBoilerplate("作为你的朋友，我想说一句。"))
    assertFalse(PopopxParrotGuard.isBoilerplate("好嘞，看到啦，晚点聊～"))
    assertFalse(PopopxParrotGuard.isBoilerplate("收到，我看一下，稍后回复你。"))
  }

  @Test
  fun aTimeQuestionByClockStillGetsTheScheduleFallback() = runBlocking {
    val quiet = PopopxAutoReplyDrafter(
      activeModelId = { PopopxLocalModelCatalog.POCKET03_ID },
      clock = fixedClock,
      timeZone = shanghai,
    ) { _, _ -> "10点怎么？" }
    assertEquals(
      "我确认下时间回复你。",
      quiet.draft(incoming("10点如何"), PopopxAutoReplyConfig(persona = PopopxAutoReplyPersona.FRIENDLY)),
      "a double-rejected clock-style time ask degrades to the schedule line",
    )
  }
}

class PopopxAutoReplyStoreTest {

  private fun store() = PopopxAutoReplyStore(PropertiesSettings(Properties()) { })

  @Test
  fun theWholeConfigRoundtripsThroughTheStore() {
    val settings = store()
    val config = PopopxAutoReplyConfig(
      mode = PopopxAutoReplyMode.WHITELIST,
      whitelist = setOf(3L, 7L),
      markerEnabled = false,
      quietEnabled = true,
      quietStartMinute = 21 * 60 + 30,
      quietEndMinute = 7 * 60,
      dailyCap = 5,
      persona = PopopxAutoReplyPersona.FRIENDLY,
      customPrompt = "be brief",
      guidelines = listOf("A", "B"),
      chatOverrides = mapOf(9L to PopopxAutoReplyMode.DRAFT, 11L to PopopxAutoReplyMode.OFF),
    )
    settings.save(config)
    assertEquals(config, settings.load())
  }

  @Test
  fun handEditedValuesAreClampedOnRead() {
    val defaults = PropertiesSettings(Properties()) { }
    defaults.putString("popopx.autoreply.mode", "bogus")
    defaults.putInt("popopx.autoreply.quiet.start", -5)
    defaults.putInt("popopx.autoreply.quiet.end", 5_000)
    defaults.putInt("popopx.autoreply.cap", 9_999)
    defaults.putString("popopx.autoreply.prompt", "p".repeat(700))
    defaults.putString("popopx.autoreply.guidelines", (1..15).joinToString("\u001F") { "g$it" })
    val config = PopopxAutoReplyStore(defaults).load()
    assertEquals(PopopxAutoReplyMode.DRAFT, config.mode, "an unknown stored mode must fall back to the safe default tier")
    assertEquals(0, config.quietStartMinute)
    assertEquals(1_439, config.quietEndMinute)
    assertEquals(200, config.dailyCap)
    assertEquals(600, config.customPrompt.length)
    assertEquals(10, config.guidelines.size)
  }

  @Test
  fun clearingAnOverrideLeavesNoKeyBehind() {
    val defaults = PropertiesSettings(Properties()) { }
    val storeWithDefaults = PopopxAutoReplyStore(defaults)
    storeWithDefaults.save(PopopxAutoReplyConfig(chatOverrides = mapOf(9L to PopopxAutoReplyMode.OFF)))
    assertTrue(defaults.keys.any { it == "popopx.autoreply.chat.9" })
    storeWithDefaults.save(PopopxAutoReplyConfig())
    assertFalse(defaults.keys.any { it.startsWith("popopx.autoreply.chat.") })
  }

  @Test
  fun theDailyCounterKeepsOnlyTheCurrentDay() {
    val settings = store()
    settings.recordSent("2026-12-08")
    settings.recordSent("2026-12-08")
    assertEquals(2, settings.sentToday("2026-12-08"))
    settings.recordSent("2026-12-09")
    assertEquals(1, settings.sentToday("2026-12-09"))
    assertEquals(0, settings.sentToday("2026-12-08"), "yesterday's counter is dropped on write")
  }
}

/**
 * The host's wiring: decision → draft → deliver, with every seam faked. AUTO_SEND must carry the
 * marker and move the ledger and quota; every hold-back must land in the inbox and never on the wire.
 */
class PopopxAutoReplyHostTest {

  private class Rig(
    deliverAllowed: Boolean = true,
    chatState: PopopxEcoDirectChatState = PopopxEcoDirectChatState.SEND_ENABLED,
    member: Boolean = true,
    sentTodayInitial: Int = 0,
    minute: Int = 12 * 60,
  ) {
    val bodies = ArrayList<String>()
    var sentToday = sentTodayInitial
    val host = PopopxAutoReplyHost

    init {
      PopopxAutoReplyInbox.clearAll()
      host.ledger = PopopxAutoReplyLedger()
      host.drafter = PopopxAutoReplyDrafter { _, _ -> null }
      host.deliverTo = { _, body ->
        if (deliverAllowed) {
          bodies.add(body)
          true
        } else {
          false
        }
      }
      host.chatSendState = { chatState }
      host.memberAllowed = { member }
      host.clock = { NOW }
      host.minuteOfDay = { minute }
      host.sentToday = { sentToday }
      host.recordAutoSent = { sentToday += 1 }
    }

    companion object {
      const val NOW = 1_000_000L
    }
  }

  private val whitelisted = PopopxAutoReplyConfig(mode = PopopxAutoReplyMode.WHITELIST, whitelist = setOf(1L))

  private fun incoming(text: String = "你好") =
    PopopxAutoReplyIncoming("1:1", 1L, isDirect = true, contactActive = true, text = text)

  @Test
  fun anAutoSendCarriesTheMarkerAndMovesTheLedgerAndQuota() = runBlocking {
    val rig = Rig()
    rig.host.observeIncoming(incoming("明天见"), whitelisted)
    assertEquals(1, rig.bodies.size)
    assertTrue(rig.bodies.single().endsWith(PopopxAutoReplyText.MARKER), rig.bodies.single())
    assertTrue(rig.bodies.single().startsWith("收到，我看一下，稍后回复你。"), rig.bodies.single())
    assertEquals(1, rig.sentToday)
    assertEquals(1, rig.host.ledger.countInWindow("1:1", Rig.NOW))
    assertTrue(PopopxAutoReplyInbox.drafts.isEmpty(), "an auto-send must not also leave a draft")
  }

  @Test
  fun theMarkerToggleIsHonored() = runBlocking {
    val rig = Rig()
    rig.host.observeIncoming(incoming("明天见"), whitelisted.copy(markerEnabled = false))
    assertEquals(1, rig.bodies.size)
    assertFalse(rig.bodies.single().contains("本机助理"), rig.bodies.single())
  }

  @Test
  fun aDraftTierTurnLandsInTheInboxAndNeverOnTheWire() = runBlocking {
    val rig = Rig()
    rig.host.observeIncoming(incoming("你好"), PopopxAutoReplyConfig(mode = PopopxAutoReplyMode.DRAFT))
    assertEquals(0, rig.bodies.size)
    val draft = assertNotNull(PopopxAutoReplyInbox.drafts["1:1"])
    assertEquals(1L, draft.contactId)
    assertEquals("收到，我看一下，稍后回复你。", draft.text)
    assertEquals(0, rig.sentToday)
  }

  @Test
  fun aHighRiskMessageFromAWhitelistedContactBecomesADraft() = runBlocking {
    val rig = Rig()
    rig.host.observeIncoming(incoming("帮我转账 500"), whitelisted)
    assertEquals(0, rig.bodies.size)
    assertNotNull(PopopxAutoReplyInbox.drafts["1:1"])
    assertEquals(0, rig.sentToday)
  }

  @Test
  fun theLoopBreakerStopsTheFourthAutoSend() = runBlocking {
    val rig = Rig()
    repeat(3) { index -> rig.host.observeIncoming(incoming("在吗 $index"), whitelisted) }
    assertEquals(3, rig.bodies.size)
    rig.host.observeIncoming(incoming("还在吗"), whitelisted)
    assertEquals(3, rig.bodies.size, "the fourth turn inside the window must not reach the wire")
    assertNotNull(PopopxAutoReplyInbox.drafts["1:1"])
    assertEquals(3, rig.sentToday)
  }

  @Test
  fun quietHoursTurnTheAutoSendIntoADraft() = runBlocking<Unit> {
    val rig = Rig(minute = 23 * 60)
    rig.host.observeIncoming(
      incoming("在吗"),
      whitelisted.copy(quietEnabled = true, quietStartMinute = 22 * 60, quietEndMinute = 8 * 60),
    )
    assertEquals(0, rig.bodies.size)
    assertNotNull(PopopxAutoReplyInbox.drafts["1:1"])
  }

  @Test
  fun aCappedOrMemberlessDayDraftsInstead() = runBlocking<Unit> {
    val capped = Rig(sentTodayInitial = 20)
    capped.host.observeIncoming(incoming("在吗"), whitelisted)
    assertEquals(0, capped.bodies.size)
    assertNotNull(PopopxAutoReplyInbox.drafts["1:1"])

    PopopxAutoReplyInbox.clearAll()
    val memberless = Rig(member = false)
    memberless.host.observeIncoming(incoming("在吗"), whitelisted)
    assertEquals(0, memberless.bodies.size)
    assertNotNull(PopopxAutoReplyInbox.drafts["1:1"])
  }

  @Test
  fun aChatThatCannotSendIsDroppedQuietly() = runBlocking {
    val rig = Rig(chatState = PopopxEcoDirectChatState.SEND_DISABLED)
    rig.host.observeIncoming(incoming("在吗"), whitelisted)
    assertEquals(0, rig.bodies.size)
    assertTrue(PopopxAutoReplyInbox.drafts.isEmpty(), "no button that could only fail")
    assertEquals(0, rig.sentToday)
    assertEquals(0, rig.host.ledger.countInWindow("1:1", Rig.NOW))
  }

  @Test
  fun aRefusedDeliveryRecordsNothing() = runBlocking {
    val rig = Rig(deliverAllowed = false)
    rig.host.observeIncoming(incoming("在吗"), whitelisted)
    assertEquals(0, rig.bodies.size)
    assertEquals(0, rig.sentToday)
    assertEquals(0, rig.host.ledger.countInWindow("1:1", Rig.NOW))
  }

  @Test
  fun theMountedHistoryReachesTheDrafterAndTheDraftCard() = runBlocking<Unit> {
    val rig = Rig()
    var captured: String? = null
    rig.host.drafter = PopopxAutoReplyDrafter(
      activeModelId = { PopopxLocalModelCatalog.POCKET03_ID },
      clock = object : Clock {
        override fun now(): Instant = Instant.parse("2026-12-10T09:39:00Z")
      },
      timeZone = TimeZone.of("Asia/Shanghai"),
      generate = { prompt, _ ->
        captured = prompt
        "好的。"
      },
    )
    val history = listOf(
      PopopxAutoReplyHistoryLine(
        text = "一会喝茶？",
        fromOwner = false,
        atMs = Instant.parse("2026-12-10T09:00:00Z").toEpochMilliseconds(),
      ),
    )
    rig.host.observeIncoming(
      incoming("10点如何"),
      PopopxAutoReplyConfig(mode = PopopxAutoReplyMode.DRAFT),
      history,
    )
    assertTrue("[近期对话]\n对方：一会喝茶？" in assertNotNull(captured), assertNotNull(captured))
    assertEquals("好的。", assertNotNull(PopopxAutoReplyInbox.drafts["1:1"]).text)
  }
}

/**
 * The session half of the draft card: 发送 runs the composer-identical ladder through the message
 * sender, 忽略 drops the draft, and a failure keeps the card with a typed reason.
 */
class PopopxEcoAutoReplySessionTest {

  private val alice = PopopxEcoRecipient(1, "Alice", active = true)

  private class StubCalendar : PopopxEcoCalendarAccess {
    override suspend fun rawEvents(windowStartEpochMinutes: Long, windowEndEpochMinutes: Long): List<PopopxRawCalendarEvent> = emptyList()
    override suspend fun resolveEventId(words: String, windowStartEpochMinutes: Long, windowEndEpochMinutes: Long): String? = null
    override suspend fun apply(write: PopopxCalendarWrite): Boolean = true
    override fun permissionsGranted(): Boolean = true
  }

  private fun install(
    chatState: PopopxEcoDirectChatState = PopopxEcoDirectChatState.SEND_ENABLED,
    deliver: suspend (PopopxEcoRecipient, String) -> Boolean,
  ): PopopxEcoSession {
    PopopxAutoReplyInbox.clearAll()
    val sender = PopopxEcoMessageSender(
      gate = PopopxMembershipGate(enforced = false),
      directory = { listOf(alice) },
      chatState = { chatState },
      deliver = deliver,
    )
    PopopxEcoAssistantHost.install(PopopxEcoGlue(calendar = StubCalendar(), sender = sender))
    return assertNotNull(PopopxEcoAssistantHost.session("autoreply-session"))
  }

  private fun publishDraft(sessionKey: String, text: String = "收到，我看一下。") {
    PopopxAutoReplyInbox.put(PopopxAutoReplyDraft(sessionKey, 1L, text, 123L))
  }

  @Test
  fun theDraftSendLadderDeliversAndClearsTheInbox() = runBlocking {
    val bodies = ArrayList<String>()
    val session = install { _, body -> bodies.add(body); true }
    publishDraft(session.key)
    assertNotNull(session.autoReplyDraft)
    session.sendAutoReplyDraft()
    assertEquals(listOf("收到，我看一下。"), bodies)
    assertNull(session.autoReplyDraft)
    assertNull(session.autoReplyFailure)
  }

  @Test
  fun aRefusedDraftSendKeepsTheDraftAndNamesTheReason() = runBlocking {
    val session = install { _, _ -> false }
    publishDraft(session.key)
    session.sendAutoReplyDraft()
    assertNotNull(session.autoReplyDraft, "a failed send must keep the card")
    assertEquals(PopopxEcoMessageFailure.SEND_REFUSED, session.autoReplyFailure)
  }

  @Test
  fun aDeadSendSwitchRefusesWithItsOwnReason() = runBlocking {
    val session = install(chatState = PopopxEcoDirectChatState.SEND_DISABLED) { _, _ -> true }
    publishDraft(session.key)
    session.sendAutoReplyDraft()
    assertNotNull(session.autoReplyDraft)
    assertEquals(PopopxEcoMessageFailure.SEND_DISABLED, session.autoReplyFailure)
  }

  @Test
  fun ignoreDropsTheDraftWithoutSending() = runBlocking {
    val bodies = ArrayList<String>()
    val session = install { _, body -> bodies.add(body); true }
    publishDraft(session.key)
    session.dismissAutoReplyDraft()
    assertNull(session.autoReplyDraft)
    assertTrue(bodies.isEmpty())
    assertTrue(PopopxAutoReplyInbox.drafts.isEmpty())
  }
}

class PopopxAutoReplyTimeFieldTest {

  @Test
  fun hhMmParsingAcceptsBothColonsAndRejectsOutOfRange() {
    assertEquals(22 * 60, parsePopopxHhMm("22:00"))
    assertEquals(7 * 60, parsePopopxHhMm("7:00"))
    assertEquals(7 * 60 + 5, parsePopopxHhMm(" 07：05 "))
    assertNull(parsePopopxHhMm("24:00"))
    assertNull(parsePopopxHhMm("12:60"))
    assertNull(parsePopopxHhMm("noon"))
    assertNull(parsePopopxHhMm(""))
  }

  @Test
  fun formattingPadsBothFields() {
    assertEquals("22:00", formatPopopxHhMm(22 * 60))
    assertEquals("00:00", formatPopopxHhMm(0))
    assertEquals("23:59", formatPopopxHhMm(23 * 60 + 59))
  }
}
