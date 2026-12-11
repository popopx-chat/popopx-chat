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
import chat.popopx.common.views.localai.formatPopopxHhMm
import chat.popopx.common.views.localai.parsePopopxHhMm
import com.russhwolf.settings.PropertiesSettings
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.DayOfWeek
import java.time.ZoneId
import java.time.ZonedDateTime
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

  @Test
  fun theModelSeamIsPreferredWhenItAnswers() = runBlocking {
    val drafter = PopopxAutoReplyDrafter { _, _ -> "  model says hi  " }
    assertEquals("model says hi", drafter.draft(incoming("你好"), PopopxAutoReplyConfig()))
  }

  @Test
  fun aThinkingOnlyDraftFallsBackInsteadOfLeakingReasoning() = runBlocking {
    // The 2026-12-10 leak shape: the completion is pure <think> reasoning. That is "no draft",
    // never a message — the deterministic persona template answers instead.
    val config = PopopxAutoReplyConfig(persona = PopopxAutoReplyPersona.PROFESSIONAL)
    val drafter = PopopxAutoReplyDrafter { _, _ -> "<think>Okay, let's see. The user wants a reply." }
    assertEquals(drafter.fallback("你好", config.persona), drafter.draft(incoming("你好"), config))
  }

  @Test
  fun taggedThinkingIsStrippedBeforeTheDraftIsReturned() = runBlocking {
    val drafter = PopopxAutoReplyDrafter { _, _ ->
      "<think>The user wants a greeting.</think>\n你好！很高兴收到你的消息。"
    }
    assertEquals("你好！很高兴收到你的消息。", drafter.draft(incoming("你好"), PopopxAutoReplyConfig()))
  }

  @Test
  fun theDraftPromptForbidsThinkingOutput() {
    val prompt = PopopxAutoReplyPrompt.build("你好", PopopxAutoReplyPersona.FRIENDLY, listOf("keep it short"), "")
    assertTrue("Do not reason out loud" in prompt, "the draft prompt lost its thinking guard")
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

  @Test
  fun thePromptAnchorsBothRolesAndForbidsParroting() {
    // The exact 2026-12-10 iOS role-reversal text: the model echoed it back as the owner's reply.
    val peerText = "在茶馆喝茶，要不要一起来"
    val prompt = PopopxAutoReplyPrompt.build(
      text = peerText,
      persona = PopopxAutoReplyPersona.FRIENDLY,
      guidelines = POPOPX_AUTO_REPLY_DEFAULT_GUIDELINES,
      customPrompt = "",
    )
    // The peer's turn rides under an explicit label, never as a bare transcript line.
    assertTrue(
      prompt.contains("${PopopxAutoReplyPrompt.PEER_LABEL}：$peerText"),
      "the peer turn lost its role label",
    )
    // The prompt ends mid-dialogue on the owner's turn, so the model continues as the owner.
    assertTrue(
      prompt.endsWith(PopopxAutoReplyPrompt.OWNER_ANCHOR),
      "the prompt must end on the owner-reply anchor",
    )
    // The role-anchoring instruction: whose assistant this is, whose turn it writes, what it must not do.
    assertTrue("代表我（机主）回复对方刚发来的最后一条消息" in prompt, "the prompt lost the owner-role anchor")
    assertTrue("严禁复述、改写或模仿对方刚说的内容" in prompt, "the prompt lost the anti-parroting constraint")
    assertTrue("必须针对对方的提问或邀请作出自然、贴合语境的直接回应" in prompt)
    // Must-be-0 control: the unlabeled pre-fix form must not come back.
    assertFalse("Received message" in prompt, "the bare unlabeled transcript form is back")
  }

  @Test
  fun theDraftSeamReceivesTheRoleAnchoredPrompt() = runBlocking {
    var captured: String? = null
    val drafter = PopopxAutoReplyDrafter { prompt, _ ->
      captured = prompt
      "好呀，什么时间？"
    }
    val draft = drafter.draft(incoming("在茶馆喝茶，要不要一起来"), PopopxAutoReplyConfig(persona = PopopxAutoReplyPersona.FRIENDLY))
    assertEquals("好呀，什么时间？", draft)
    // The real generation path (not just build()) must hand the engine the labeled frame.
    val prompt = assertNotNull(captured)
    assertTrue(prompt.contains("${PopopxAutoReplyPrompt.PEER_LABEL}：在茶馆喝茶，要不要一起来"))
    assertTrue(prompt.endsWith(PopopxAutoReplyPrompt.OWNER_ANCHOR))
    assertTrue("严禁复述、改写或模仿对方刚说的内容" in prompt)
  }

  @Test
  fun theTimeAnchorFormatsDateWeekdayClockAndPeriodDeterministically() {
    val zone = ZoneId.of("Asia/Shanghai")
    fun at(hour: Int, minute: Int) = ZonedDateTime.of(2026, 12, 10, hour, minute, 0, 0, zone)
    assertEquals("当前本机时间：2026-12-10（周四）17:39（下午）", PopopxAutoReplyPrompt.formatLocalTime(at(17, 39)))
    assertEquals("当前本机时间：2026-12-10（周四）03:05（凌晨）", PopopxAutoReplyPrompt.formatLocalTime(at(3, 5)))
    assertEquals("当前本机时间：2026-12-10（周四）09:00（上午）", PopopxAutoReplyPrompt.formatLocalTime(at(9, 0)))
    assertEquals("当前本机时间：2026-12-10（周四）20:15（晚上）", PopopxAutoReplyPrompt.formatLocalTime(at(20, 15)))
    // The pinned 「周四」 is not a coincidence — the instant really is a Thursday (independent oracle).
    assertEquals(DayOfWeek.THURSDAY, at(17, 39).dayOfWeek)
  }

  @Test
  fun thePromptInjectsTheDeviceClockAnchorAndTheTwoTemporalRules() = runBlocking<Unit> {
    var captured: String? = null
    val zone = ZoneId.of("Asia/Shanghai")
    val fixed = Clock.fixed(ZonedDateTime.of(2026, 12, 10, 17, 39, 0, 0, zone).toInstant(), zone)
    val drafter = PopopxAutoReplyDrafter(
      roleInstructionFor = { null },
      clock = fixed,
      generate = { prompt, _ ->
        captured = prompt
        "我先确认下日程，稍后回复你。"
      },
    )
    val draft = drafter.draft(
      incoming("今天下午三点要不要来喝茶？"),
      PopopxAutoReplyConfig(persona = PopopxAutoReplyPersona.FRIENDLY),
    )
    assertEquals("我先确认下日程，稍后回复你。", draft)
    val prompt = assertNotNull(captured)
    // The real generation path hands the engine the device-local anchor, not a caller guess.
    assertTrue("当前本机时间：2026-12-10（周四）17:39（下午）" in prompt)
    // Both anti-hallucination rules are present, verbatim on their load-bearing clauses.
    assertTrue("严格时间常识" in prompt)
    assertTrue("严禁提出或约定早于上方当前本机时间的过去时刻" in prompt)
    assertTrue("禁止擅自编造时间、地点与承诺" in prompt)
    assertTrue("严禁替机主凭空编造具体地点" in prompt)
    assertTrue("我确认下日程后回复你" in prompt)
    // The dialogue frame is unchanged around the new lines.
    assertTrue(prompt.endsWith(PopopxAutoReplyPrompt.OWNER_ANCHOR))
    // Must-be-0 control: no other day's anchor may leak in.
    assertFalse("2026-12-11" in prompt)
  }

  @Test
  fun theTimeAnchorSitsUnderTheRoleLineAndTheRulesAboveTheDialogueFrame() {
    val zone = ZoneId.of("Asia/Shanghai")
    val prompt = PopopxAutoReplyPrompt.build(
      text = "在吗",
      persona = PopopxAutoReplyPersona.PROFESSIONAL,
      guidelines = emptyList(),
      customPrompt = "",
      roleInstruction = "对方是领导。",
      now = ZonedDateTime.of(2026, 12, 10, 17, 39, 0, 0, zone),
    )
    val lines = prompt.split("\n")
    val roleIndex = lines.indexOfFirst { it.startsWith("当前会话的回复角色") }
    val timeIndex = lines.indexOfFirst { it.startsWith("当前本机时间") }
    val rulesIndex = lines.indexOfFirst { it == "Rules:" }
    val timeRuleIndex = lines.indexOfFirst { it.startsWith("严格时间常识") }
    val placeRuleIndex = lines.indexOfFirst { it.startsWith("禁止擅自编造时间、地点与承诺") }
    val dialogueIndex = lines.indexOfFirst { it.startsWith("Recent conversation") }
    // The anchor rides directly under the role line (the persona test pins the line above that).
    assertEquals(roleIndex + 1, timeIndex)
    // Both rules live inside the rules region, above the dialogue frame.
    assertTrue(rulesIndex in 0 until timeRuleIndex, "time rule escaped the rules region")
    assertTrue(timeRuleIndex < placeRuleIndex)
    assertTrue(placeRuleIndex < dialogueIndex, "rules must precede the dialogue frame")
  }

  @Test
  fun theReportedPocketParrotIsCaughtRetriedOnceAndDegraded() = runBlocking<Unit> {
    // The 2026-12-10 pocket report, verbatim: peer asks the time, the 0.3B model answers by
    // repeating the question with a fragment hanging off it.
    val peer = "明天上午你几点有时间？"
    val parrot = "明天上午你几点有时间？我来给你点。"
    val prompts = ArrayList<String>()
    val zone = ZoneId.of("Asia/Shanghai")
    val fixed = Clock.fixed(ZonedDateTime.of(2026, 12, 10, 17, 39, 0, 0, zone).toInstant(), zone)
    val drafter = PopopxAutoReplyDrafter(
      activeModelId = { "mnn-pocket-0.3b" },
      roleNameFor = { "朋友" },
      clock = fixed,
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
      "你是「我」，正在用「朋友」的口吻回复「对方」。直接回答对方的问题，绝对不要重复对方说的话，只输出1句简短自然人话，严禁「我来给你建议」「别怕」「我懂你」这类机械套话。\n" +
        "当前时间：2026-12-10 周四 17:39\n[最新消息]\n对方：明天上午你几点有时间？\n我：",
      prompts[0],
    )
    // The retry carries the rejection notice in front of the same compact frame.
    assertEquals(
      "上一次的回复复述了对方或带出了机械套话，已被拦截：不要再这样，直接给出一句自然的人话。\n" + prompts[0],
      prompts[1],
    )
  }

  @Test
  fun aParrotOnABiggerModelGetsTheCompactRetryAndANonTimePeerGetsThePersonaTemplate() = runBlocking<Unit> {
    val replies = ArrayDeque(listOf("在茶馆喝茶，要不要一起来？", "在茶馆喝茶，要不要一起来？"))
    val prompts = ArrayList<String>()
    val drafter = PopopxAutoReplyDrafter(
      activeModelId = { "qwen3-1.7b-4bit" },
      roleNameFor = { "朋友" },
      generate = { prompt, _ ->
        prompts.add(prompt)
        replies.removeFirstOrNull()
      },
    )
    val draft = drafter.draft(incoming("在茶馆喝茶，要不要一起来"), PopopxAutoReplyConfig(persona = PopopxAutoReplyPersona.FRIENDLY))
    assertEquals("好嘞，看到啦，晚点聊～", draft, "a non-time parrot degrades to the persona template")
    assertEquals(2, prompts.size)
    // A big model keeps the full rule template on the first turn...
    assertTrue("Rules:" in prompts[0])
    assertTrue(prompts[0].endsWith(PopopxAutoReplyPrompt.OWNER_ANCHOR))
    // ...and the retry is the compact frame with the rejection notice.
    assertTrue(prompts[1].startsWith("上一次的回复复述了对方或带出了机械套话"), prompts[1])
  }

  @Test
  fun theRetrySucceedsAndItsFreshReplyIsTheDraft() = runBlocking<Unit> {
    val replies = ArrayDeque(listOf("明天上午你几点有时间？我来给你点。", "明天上午十点我都有空。"))
    val drafter = PopopxAutoReplyDrafter(
      activeModelId = { "mnn-pocket-0.3b" },
      roleNameFor = { "朋友" },
      generate = { _, _ -> replies.removeFirstOrNull() },
    )
    val draft = drafter.draft(incoming("明天上午你几点有时间？"), PopopxAutoReplyConfig())
    assertEquals("明天上午十点我都有空。", draft)
    assertTrue(replies.isEmpty(), "the retry must have been consumed")
  }

  @Test
  fun theCompactTemplateIsTheFivePinnedHighContrastLines() {
    val zone = ZoneId.of("Asia/Shanghai")
    val prompt = PopopxAutoReplyPrompt.buildCompact(
      "明天上午你几点有时间？",
      "领导",
      ZonedDateTime.of(2026, 12, 10, 17, 39, 0, 0, zone),
    )
    assertEquals(
      "你是「我」，正在用「领导」的口吻回复「对方」。直接回答对方的问题，绝对不要重复对方说的话，只输出1句简短自然人话，严禁「我来给你建议」「别怕」「我懂你」这类机械套话。\n" +
        "当前时间：2026-12-10 周四 17:39\n" +
        "[最新消息]\n" +
        "对方：明天上午你几点有时间？\n" +
        "我：",
      prompt,
    )
    assertEquals(5, prompt.split("\n").size, "the compact frame stays five lines without history")
    assertTrue(prompt.endsWith("我："))
    // Must-be-0 controls: none of the long rule block may survive into the compact frame.
    assertFalse("Rules:" in prompt)
    assertFalse("当前本机时间" in prompt)
    assertFalse("你是机主本人的私密通信助理" in prompt)
    assertFalse("严禁复述、改写或模仿对方刚说的内容" in prompt)
    assertFalse("[近期对话]" in prompt, "an empty history must not leave an empty block")
  }

  // ---- Round 5 (2026-12-11): capacity-adaptive history & natural-speech guard ----

  private val cst = ZoneId.of("Asia/Shanghai")

  private fun atCst(hour: Int, minute: Int = 0) = ZonedDateTime.of(2026, 12, 10, hour, minute, 0, 0, cst)

  private fun nowMsCst() = atCst(17, 39).toInstant().toEpochMilli()

  @Test
  fun theHistoryWindowShrinksAndDecaysByModelCapacity() {
    val now = nowMsCst()
    val hourMs = 60L * 60 * 1000
    assertEquals(8, PopopxAutoReplyHistory.windowFor("mnn-pocket-0.3b"))
    assertEquals(16, PopopxAutoReplyHistory.windowFor("qwen3-1.7b-4bit"))
    assertEquals(16, PopopxAutoReplyHistory.windowFor("qwen3-4b-4bit"))
    assertEquals(16, PopopxAutoReplyHistory.windowFor(null))
    // 20 hourly turns ending ten minutes ago: the window keeps the newest 8 for pocket, 16 otherwise.
    val hourly = (1..20).map { i ->
      PopopxAutoReplyHistoryTurn("m$i", fromOwner = i % 2 == 0, timestampMs = now - 10 * 60_000 - (20 - i) * hourMs)
    }
    assertEquals(
      (13..20).map { "m$it" },
      PopopxAutoReplyHistory.forPrompt(hourly, "mnn-pocket-0.3b", now).map { it.text },
    )
    assertEquals(
      (5..20).map { "m$it" },
      PopopxAutoReplyHistory.forPrompt(hourly, "qwen3-1.7b-4bit", now).map { it.text },
    )
    // Pocket time decay: far beyond 12h only the newest two stale turns survive, fresher than 12h all stay.
    fun aged(hoursAgo: Long, text: String) =
      PopopxAutoReplyHistoryTurn(text, fromOwner = false, timestampMs = now - hoursAgo * 60 * 60 * 1000)
    val decayed = listOf(aged(30, "s30"), aged(20, "s20"), aged(13, "s13"), aged(5, "f5"), aged(2, "f2"), aged(0, "f0"))
    assertEquals(
      listOf("s20", "s13", "f5", "f2", "f0"),
      PopopxAutoReplyHistory.forPrompt(decayed, "mnn-pocket-0.3b", now).map { it.text },
    )
    // The big-model window applies no decay — the same turns all ride (time-ascending from the input sort).
    assertEquals(
      listOf("s30", "s20", "s13", "f5", "f2", "f0"),
      PopopxAutoReplyHistory.forPrompt(decayed.asReversed(), "qwen3-4b-4bit", now).map { it.text },
    )
  }

  @Test
  fun theHistoryStripsTheAssistantBadgeAndSkipsStoredBoilerplateReplies() {
    val now = nowMsCst()
    // Both the brief's badge and this app's own marker come off a stored auto-reply, repeatedly.
    assertEquals("好的，明天见。", PopopxAutoReplyHistory.sanitizeText("好的，明天见。\n——本机助理"))
    assertEquals("收到，我看一下。", PopopxAutoReplyHistory.sanitizeText("收到，我看一下。 [本机助理·自动应答]"))
    assertEquals("周末愉快！", PopopxAutoReplyHistory.sanitizeText("周末愉快！【本机助理·自动应答】"))
    assertEquals("好，就这样。", PopopxAutoReplyHistory.sanitizeText("好，就这样。 [本机助理·自动应答]\n——本机助理"))
    // An interior mention is the user's own words — never stripped.
    assertEquals("——本机助理是谁？", PopopxAutoReplyHistory.sanitizeText("——本机助理是谁？"))
    val raw = listOf(
      PopopxAutoReplyHistoryTurn("别怕，我在路上", fromOwner = false, timestampMs = now - 4 * 60_000),
      PopopxAutoReplyHistoryTurn("好呀，几点？", fromOwner = false, timestampMs = now - 3 * 60_000),
      // A stored auto-reply carrying the reported boilerplate is skipped entirely — a small model
      // imitates its own old errors more readily than it imitates the peer.
      PopopxAutoReplyHistoryTurn("10点怎么？我来给你个轻松的建议\n——本机助理", fromOwner = true, timestampMs = now - 2 * 60_000, autoReply = true),
      PopopxAutoReplyHistoryTurn("别怕，我懂你", fromOwner = true, timestampMs = now - 60_000, autoReply = true),
    )
    assertEquals(
      listOf("别怕，我在路上", "好呀，几点？"),
      PopopxAutoReplyHistory.forPrompt(raw, "mnn-pocket-0.3b", now).map { it.text },
    )
  }

  @Test
  fun theJustArrivedMessageIsNeverDuplicatedFromHistory() {
    val now = nowMsCst()
    val raw = listOf(
      PopopxAutoReplyHistoryTurn("一会喝茶？", false, now - 5 * 60_000),
      PopopxAutoReplyHistoryTurn("好呀，几点？", true, now - 4 * 60_000),
      PopopxAutoReplyHistoryTurn("10点如何", false, now - 60_000), // the message being answered
    )
    assertEquals(
      listOf("一会喝茶？", "好呀，几点？"),
      PopopxAutoReplyHistory.forPrompt(raw, "mnn-pocket-0.3b", now, newestPeerText = "10点如何").map { it.text },
    )
    // Only the trailing just-arrived copy is dropped; an identical older peer turn stays.
    val repeated = listOf(
      PopopxAutoReplyHistoryTurn("10点如何", false, now - 90 * 60_000),
      PopopxAutoReplyHistoryTurn("10点如何", false, now - 60_000),
    )
    assertEquals(
      listOf(now - 90 * 60_000),
      PopopxAutoReplyHistory.forPrompt(repeated, "mnn-pocket-0.3b", now, newestPeerText = "10点如何").map { it.timestampMs },
    )
  }

  @Test
  fun theHistoryBlockAlignsBothRolesAscendingOnBothTemplates() {
    val history = listOf(
      PopopxAutoReplyHistoryTurn("好呀，几点？", fromOwner = true, timestampMs = 1),
      PopopxAutoReplyHistoryTurn("在茶馆喝茶，要不要一起来？", fromOwner = false, timestampMs = 2),
    )
    val compact = PopopxAutoReplyPrompt.buildCompact("10点如何", "朋友", atCst(17, 39), history)
    assertEquals(
      "你是「我」，正在用「朋友」的口吻回复「对方」。直接回答对方的问题，绝对不要重复对方说的话，只输出1句简短自然人话，严禁「我来给你建议」「别怕」「我懂你」这类机械套话。\n" +
        "当前时间：2026-12-10 周四 17:39\n" +
        "[近期对话]\n" +
        "我：好呀，几点？\n" +
        "对方：在茶馆喝茶，要不要一起来？\n" +
        "[最新消息]\n" +
        "对方：10点如何\n" +
        "我：",
      compact,
    )
    // Multi-line stored texts fold to one line each — a message can never forge frame lines.
    val folded = PopopxAutoReplyPrompt.buildCompact(
      "x", "朋友", atCst(17, 39), listOf(PopopxAutoReplyHistoryTurn("第一行\n第二行", false, 1)),
    )
    assertTrue("对方：第一行 第二行" in folded, folded)
    // The full template carries the same block above its dialogue frame, plus the boilerplate ban.
    val full = PopopxAutoReplyPrompt.build(
      text = "10点如何",
      persona = PopopxAutoReplyPersona.FRIENDLY,
      guidelines = POPOPX_AUTO_REPLY_DEFAULT_GUIDELINES,
      customPrompt = "",
      now = atCst(17, 39),
      history = history,
    )
    assertTrue("[近期对话]" in full)
    assertTrue("我：好呀，几点？" in full)
    assertTrue("对方：在茶馆喝茶，要不要一起来？" in full)
    assertTrue("严禁「我来给你建议」「别怕」「我懂你」「作为你的助理」这类机械套话" in full)
    assertTrue(full.endsWith(PopopxAutoReplyPrompt.OWNER_ANCHOR))
    val lines = full.split("\n")
    assertTrue(lines.indexOf("[近期对话]") < lines.indexOfFirst { it.startsWith("Recent conversation") })
  }

  @Test
  fun theReportedMultiTurnMeetingRidesThePromptAndTheVariantBoilerplateIsCaught() = runBlocking<Unit> {
    // The 2026-12-11 report, replayed: the plan was agreed two turns earlier, and the pocket model
    // both lost it and answered with assistant boilerplate. Both halves are pinned here.
    val now = atCst(17, 39)
    val turns = listOf(
      PopopxAutoReplyHistoryTurn("在茶馆喝茶，要不要一起来？", fromOwner = false, timestampMs = now.minusMinutes(20).toInstant().toEpochMilli()),
      PopopxAutoReplyHistoryTurn("好呀，几点？", fromOwner = true, timestampMs = now.minusMinutes(19).toInstant().toEpochMilli()),
    )
    val badReplies = ArrayDeque(listOf("10点怎么？我来给你个轻松的建议", "10点怎么？我来给你个轻松的建议"))
    val prompts = ArrayList<String>()
    val drafter = PopopxAutoReplyDrafter(
      activeModelId = { "mnn-pocket-0.3b" },
      roleNameFor = { "朋友" },
      historyFor = { turns },
      clock = Clock.fixed(now.toInstant(), cst),
      generate = { prompt, _ ->
        prompts.add(prompt)
        badReplies.removeFirstOrNull()
      },
    )
    val draft = drafter.draft(incoming("10点如何"), PopopxAutoReplyConfig(persona = PopopxAutoReplyPersona.FRIENDLY))
    assertEquals("我确认下时间回复你。", draft, "variant parrot + boilerplate must degrade to the time template")
    assertEquals(2, prompts.size, "exactly one retry")
    // The agreed plan rides the prompt — the 2026-12-11 context loss is fixed.
    assertTrue("[近期对话]" in prompts[0])
    assertTrue("对方：在茶馆喝茶，要不要一起来？" in prompts[0], prompts[0])
    assertTrue("我：好呀，几点？" in prompts[0])
    assertTrue(prompts[0].endsWith("[最新消息]\n对方：10点如何\n我："), prompts[0])
    // The retry keeps both the context and the rejection notice.
    assertTrue(prompts[1].startsWith("上一次的回复复述了对方或带出了机械套话"))
    assertTrue("[近期对话]" in prompts[1])
    assertEquals("我确认下时间回复你。", PopopxAutoReplyDrafter { _, _ -> null }.parrotFallback("10点如何", PopopxAutoReplyPersona.FRIENDLY))
    // A first boilerplate-only completion (no variant echo) is rejected by the same gate and the
    // retry's fresh answer — different opening, no boilerplate — ships as the draft.
    val goodReplies = ArrayDeque(listOf("我来给你个轻松的建议，别怕，我懂你", "可以呀，地点你定？"))
    val recovering = PopopxAutoReplyDrafter(
      activeModelId = { "mnn-pocket-0.3b" },
      roleNameFor = { "朋友" },
      historyFor = { turns },
      clock = Clock.fixed(now.toInstant(), cst),
      generate = { _, _ -> goodReplies.removeFirstOrNull() },
    )
    assertEquals(
      "可以呀，地点你定？",
      recovering.draft(incoming("10点如何"), PopopxAutoReplyConfig(persona = PopopxAutoReplyPersona.FRIENDLY)),
    )
    assertTrue(goodReplies.isEmpty(), "the retry must have been consumed")
  }

  @Test
  fun theGuardFlagsVariantRepeatsAndInterceptsAssistantBoilerplate() {
    // The 2026-12-11 variant: short time/number proposal echoed back as a question.
    assertTrue(PopopxParrotGuard.isVariantEcho("10点怎么？", "10点如何"))
    assertTrue(PopopxParrotGuard.repeatsPeer("10点怎么？", "10点如何"))
    // A real answer to the same proposal passes — different opening, no echo question.
    assertFalse(PopopxParrotGuard.repeatsPeer("可以呀，地点你定？", "10点如何"))
    // Without the question mark the variant rule stays silent (it is an echo-question shape).
    assertFalse(PopopxParrotGuard.isVariantEcho("10点可以。", "10点如何"))
    // A non-time peer never enters the variant rule («一起喝茶？」→「一起？」 is an answer).
    assertFalse(PopopxParrotGuard.isVariantEcho("一起？", "一起喝茶？"))
    // Boilerplate interception: the reported line and its named family.
    assertTrue(PopopxParrotGuard.isBoilerplate("10点怎么？我来给你个轻松的建议"))
    assertTrue(PopopxParrotGuard.isBoilerplate("别怕，我懂你"))
    assertTrue(PopopxParrotGuard.isBoilerplate("作为你的助理，我建议先休息"))
    // Natural short replies and the deterministic templates stay clean.
    assertFalse(PopopxParrotGuard.isBoilerplate("收到，我看一下，稍后回复你。"))
    assertFalse(PopopxParrotGuard.isBoilerplate("好嘞，看到啦，晚点聊～"))
    assertFalse(PopopxParrotGuard.isBoilerplate("我确认下时间回复你。"))
    // The single admission gate: a parrot or boilerplate both reject; a natural answer passes.
    assertFalse(PopopxParrotGuard.accepts("10点怎么？", "10点如何"))
    assertFalse(PopopxParrotGuard.accepts("我来给你个轻松的建议", "10点如何"))
    assertTrue(PopopxParrotGuard.accepts("可以呀，地点你定？", "10点如何"))
  }

  @Test
  fun compactSelectionMatchesThePocketIdExactly() {
    assertTrue(PopopxAutoReplyPrompt.isCompactModel("mnn-pocket-0.3b"))
    for (id in listOf("qwen3-1.7b-4bit", "qwen3-4b-4bit", "mnn-pocket-0.3b-x", "MNN-POCKET-0.3B", null, "")) {
      assertFalse(PopopxAutoReplyPrompt.isCompactModel(id), "unexpected compact selection for: $id")
    }
  }

  @Test
  fun theDrafterSendsTheCompactFrameOnlyForTheLightTier() = runBlocking<Unit> {
    var captured: String? = null
    val pocket = PopopxAutoReplyDrafter(
      activeModelId = { "mnn-pocket-0.3b" },
      roleNameFor = { "领导" },
      generate = { prompt, _ ->
        captured = prompt
        "好的。"
      },
    )
    pocket.draft(incoming("在吗"), PopopxAutoReplyConfig())
    assertTrue(
      assertNotNull(captured).startsWith("你是「我」，正在用「领导」的口吻回复「对方」"),
      "the pocket turn must use the compact frame",
    )
    var fullCaptured: String? = null
    val qwen = PopopxAutoReplyDrafter(
      activeModelId = { "qwen3-1.7b-4bit" },
      generate = { prompt, _ ->
        fullCaptured = prompt
        "好的。"
      },
    )
    qwen.draft(incoming("在吗"), PopopxAutoReplyConfig())
    val full = assertNotNull(fullCaptured)
    assertTrue("Rules:" in full)
    assertTrue(full.endsWith(PopopxAutoReplyPrompt.OWNER_ANCHOR))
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
    // Accepting a short proposal naturally repeats it — an answer, never a parrot (the persona
    // suite's「明天三点见？」→「好的，明天三点见。」regression, pinned at the mechanism).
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
  fun theCompactTurnKeepsTheThinkingStripAndTheRoleFallbackHonest() = runBlocking<Unit> {
    // ThinkingStrip still runs inside a compact-model turn: the reasoning wrapper never ships.
    val thinking = PopopxAutoReplyDrafter(
      activeModelId = { "mnn-pocket-0.3b" },
      roleNameFor = { "朋友" },
      generate = { _, _ -> "<think>The user asked about tomorrow morning.</think>\n明天上午十点见。" },
    )
    assertEquals("明天上午十点见。", thinking.draft(incoming("明天上午你几点有时间？"), PopopxAutoReplyConfig()))
    // A reasoning-only completion on the compact path is still "no draft": persona template, not a parrot fallback.
    val reasoningOnly = PopopxAutoReplyDrafter(
      activeModelId = { "mnn-pocket-0.3b" },
      roleNameFor = { "朋友" },
      generate = { _, _ -> "<think>okay let me think it through" },
    )
    assertEquals(
      "收到，我看一下，稍后回复你。",
      reasoningOnly.draft(incoming("明天上午你几点有时间？"), PopopxAutoReplyConfig()),
    )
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
  fun roleNamesResolvePresetsTemplatesAndTheGeneralFallback() {
    val label: (PopopxReplyPreset) -> String = { "L:${it.storageValue}" }
    val template = PopopxReplyRoleTemplate("r1", "老同学", "随便点")
    assertEquals(
      "L:leader",
      PopopxReplyPersonaStore.resolveRoleName(PopopxReplyRoleBinding.Preset(PopopxReplyPreset.LEADER), emptyList(), label),
    )
    assertEquals(
      "老同学",
      PopopxReplyPersonaStore.resolveRoleName(PopopxReplyRoleBinding.Template("r1"), listOf(template), label),
    )
    // A dangling template id, an on-the-spot requirement and no binding all fall back to the general label.
    assertEquals(
      "L:general",
      PopopxReplyPersonaStore.resolveRoleName(PopopxReplyRoleBinding.Template("gone"), listOf(template), label),
    )
    assertEquals(
      "L:general",
      PopopxReplyPersonaStore.resolveRoleName(PopopxReplyRoleBinding.CustomText("客气一点"), listOf(template), label),
    )
    assertEquals("L:general", PopopxReplyPersonaStore.resolveRoleName(null, listOf(template), label))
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
      gate = PopopxMembershipGate(PropertiesSettings(Properties()) { }, enforced = false),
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
