package chat.popopx.common.autoreply

import chat.popopx.common.localai.PopopxAIRuntime
import chat.popopx.common.localai.PopopxThinkingStrip
import java.time.Clock
import java.time.ZonedDateTime

/**
 * Reply drafting: one on-device generation attempt, then a deterministic fallback.
 *
 * The prompt carries ONLY the received message — no calendar, no files, no history — which is
 * structural here, not a rule to remember: this function cannot see anything else. The fallback
 * exists because the MNN bridge can be dormant (no weights installed); it must still read as a
 * sane reply so the draft tier works on a fresh install.
 */
object PopopxAutoReplyPrompt {
  /** The peer's turn in the dialogue frame is always labeled, never a bare transcript line. */
  const val PEER_LABEL = "对方（联系人）"
  /** The owner's turn anchor: the prompt ends here so the model writes the owner's reply, not the peer's. */
  const val OWNER_ANCHOR = "我（机主）的回复："

  /**
   * The dialogue frame is load-bearing, not decoration: with a bare `Received message: "…"` a small
   * model continues the transcript in the speaker's voice and echoes the peer's words back as the
   * owner's reply (the 2026-12-10 iOS report: 「在茶馆喝茶，要不要一起来」 shipped as our own
   * message). The role-anchoring instruction plus the labeled peer turn and the trailing
   * [OWNER_ANCHOR] pin whose turn the completion is answering. [roleInstruction] carries the
   * chat's bound relationship preset (or a custom template / on-the-spot requirement) and rides
   * directly under the role-anchoring line so tone and boundaries arrive before any content.
   * [now] is the device's own wall clock, rendered as a Chinese time anchor with the two
   * temporal-hallucination rules: a small model cannot resolve "明天下午三点" against anything,
   * so without the anchor it happily agrees to a moment that has already passed and invents
   * places and hours the owner never proposed (the iOS on-device test report).
   */
  fun build(
    text: String,
    persona: PopopxAutoReplyPersona,
    guidelines: List<String>,
    customPrompt: String,
    roleInstruction: String? = null,
    now: ZonedDateTime = ZonedDateTime.now(),
  ): String {
    val lines = mutableListOf(
      "You are the on-device auto-reply assistant of a privacy-first phone. Everything below stays on this device.",
      "你是机主本人的私密通信助理，正在代表我（机主）回复对方刚发来的最后一条消息。严禁复述、改写或模仿对方刚说的内容，必须针对对方的提问或邀请作出自然、贴合语境的直接回应；不推理，直接输出1~2句简短自然的最终回复。",
    )
    roleInstruction?.takeIf { it.isNotBlank() }?.let {
      lines.add("当前会话的回复角色（语气与边界必须遵守）：$it")
    }
    lines.add(formatLocalTime(now))
    lines.add("Role: ${persona.promptRole}.")
    lines.add("Write ONE short reply the owner could send back to the received message.")
    lines.add("Rules:")
    guidelines.forEach { lines.add("- $it") }
    if (customPrompt.isNotBlank()) lines.add("Owner's extra instructions: $customPrompt")
    lines.add("Never promise money, never share codes or passwords, never disclose schedules or private data.")
    lines.add("严格时间常识：严禁提出或约定早于上方当前本机时间的过去时刻（例如当前已是下午5点，绝不能约“今天下午三点”）；涉及日期时同样以当前本机日期为基准，不约已经过去的日子。")
    lines.add("禁止擅自编造时间、地点与承诺：除非对话上下文中已有明确约定，严禁替机主凭空编造具体地点（如某茶馆、某餐厅）或具体钟点；对方询问时间或地点时，应礼貌反问对方方便的时间/地点，或回复“我确认下日程后回复你”。")
    lines.add("Plain prose only, no markdown. Reply in the language of the received message.")
    lines.add("- Do not reason out loud. No analysis, no drafts, no thinking steps — output only the final message.")
    lines.add("")
    lines.add("Recent conversation — the peer's newest message is last; the owner has not answered it yet:")
    lines.add("$PEER_LABEL：$text")
    lines.add(OWNER_ANCHOR)
    return lines.joinToString("\n")
  }

  private val WEEKDAY_NAMES = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

  /** The device-local time anchor, deterministic across hosts: `当前本机时间：2026-12-10（周四）17:39（下午）`.
   *  Weekday and period labels are mapped (not locale-formatted) so the same instant renders the
   *  same line everywhere — the tests pin exactly these literals. */
  fun formatLocalTime(now: ZonedDateTime): String {
    val weekday = WEEKDAY_NAMES[now.dayOfWeek.value - 1]
    val period = when (now.hour) {
      in 0..5 -> "凌晨"
      in 6..11 -> "上午"
      in 12..17 -> "下午"
      else -> "晚上"
    }
    return "当前本机时间：${now.year}-${pad2(now.monthValue)}-${pad2(now.dayOfMonth)}（$weekday）${pad2(now.hour)}:${pad2(now.minute)}（$period）"
  }

  private fun pad2(value: Int): String = if (value < 10) "0$value" else "$value"
}

class PopopxAutoReplyDrafter(
  /** The chat's bound reply-role instruction; resolved here (not at the mount) so DRAFT calls made
   *  without a host — the whisper bar's tests, a future share-sheet draft — get the same role. The
   *  parameter precedes [generate] because call sites use it as a trailing lambda. */
  private val roleInstructionFor: (Long) -> String? = { contactId -> PopopxReplyPersonaSettings.instructionFor(contactId) },
  /** The device-local clock behind the prompt's time anchor; fixed clocks in tests pin the line. */
  private val clock: Clock = Clock.systemDefaultZone(),
  /** The MNN completion seam; null = no model available, fall back to the templates. */
  private val generate: (String, Int) -> String? = { prompt, tokens -> PopopxAIRuntime.router.complete(prompt, tokens) },
) {
  suspend fun draft(input: PopopxAutoReplyIncoming, config: PopopxAutoReplyConfig): String {
    val generated = generate(
      PopopxAutoReplyPrompt.build(
        input.text,
        config.persona,
        config.guidelines,
        config.customPrompt,
        roleInstructionFor(input.contactId),
        ZonedDateTime.now(clock),
      ),
      MAX_TOKENS,
    )
    // Defense in depth behind the router's own clean: a raw completion must never carry a
    // <think> block or a meta-analysis draft into a message. Empty after cleaning means the
    // model only reasoned — fall back to the deterministic template instead of sending it.
    val cleaned = generated?.let { PopopxThinkingStrip.clean(it) }
    if (!cleaned.isNullOrEmpty()) return cleaned.take(MAX_DRAFT_CHARS)
    return fallback(input.text, config.persona)
  }

  /** Deterministic, persona-shaped, and honest — it reacts to the message without reading anything. */
  fun fallback(text: String, persona: PopopxAutoReplyPersona): String {
    val chinese = text.any { it.code in 0x4E00..0x9FFF }
    return when (persona) {
      PopopxAutoReplyPersona.PROFESSIONAL ->
        if (chinese) "收到，我看一下，稍后回复你。" else "Got it — I'll take a look and get back to you shortly."
      PopopxAutoReplyPersona.FRIENDLY ->
        if (chinese) "好嘞，看到啦，晚点聊～" else "Hey, got it! Talk soon~"
      PopopxAutoReplyPersona.SUPPORT ->
        if (chinese) "您好，消息已收到，我们会尽快处理并回复您。" else "Hello, we've received your message and will follow up shortly."
    }
  }

  companion object {
    const val MAX_TOKENS = 120
    const val MAX_DRAFT_CHARS = 500
  }
}
