package chat.popopx.common.autoreply

import chat.popopx.common.localai.PopopxAIRuntime
import chat.popopx.common.localai.PopopxMnnCatalog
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
    history: List<PopopxAutoReplyHistoryTurn> = emptyList(),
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
    lines.add("严禁「我来给你建议」「别怕」「我懂你」「作为你的助理」这类机械套话：不要像客服或 AI 助手，只说一句自然简短的人话。")
    lines.add("Plain prose only, no markdown. Reply in the language of the received message.")
    lines.add("- Do not reason out loud. No analysis, no drafts, no thinking steps — output only the final message.")
    lines.add("")
    historyBlock(history)?.let { lines.addAll(it) }
    lines.add("Recent conversation — the peer's newest message is last; the owner has not answered it yet:")
    lines.add("$PEER_LABEL：$text")
    lines.add(OWNER_ANCHOR)
    return lines.joinToString("\n")
  }

  private val WEEKDAY_NAMES = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

  /**
   * The compact light-tier template — the whole rule block folded into one sentence, high contrast:
   * the last thing a 0.3B model reads is the turn it must write, not a wall of instructions. The
   * 2026-12-10 iOS on-device report on MNN-Pocket-0.3B: with the long template the model answered
   * a question by repeating it (「明天上午你几点有时间？」 → 「明天上午你几点有时间？我来给你点。」),
   * because the rules drowned the final dialogue turn. Same turn-label discipline as [build]
   * (labeled peer line, owner anchor last).
   *
   * [history] is the capacity-windowed [近期对话] block (see [PopopxAutoReplyHistory]) spliced
   * between the clock and the newest message — the 2026-12-11 report: without it the model lost a
   * plan agreed two turns earlier. The ban sentence bans the 2026-12-11 boilerplate shape
   * (「我来给你个轻松的建议，别怕，我懂你」) in the same high-contrast line, adding no line count.
   */
  fun buildCompact(
    text: String,
    roleName: String,
    now: ZonedDateTime,
    history: List<PopopxAutoReplyHistoryTurn> = emptyList(),
  ): String {
    // A user template name may contain newlines; one line each keeps the frame unforgeable.
    val safeRole = roleName.replace('\n', ' ').replace('\r', ' ').trim()
    val lines = mutableListOf(
      "你是「我」，正在用「$safeRole」的口吻回复「对方」。直接回答对方的问题，绝对不要重复对方说的话，只输出1句简短自然人话，严禁「我来给你建议」「别怕」「我懂你」这类机械套话。",
      formatCompactTime(now),
    )
    historyBlock(history)?.let { lines.addAll(it) }
    lines.add("[最新消息]")
    lines.add("对方：$text")
    lines.add("我：")
    return lines.joinToString("\n")
  }

  /** The [近期对话] block: `我：`/`对方：` strictly time-ascending, one line per turn (stored
   *  multi-line texts fold to spaces so a message cannot forge frame lines), or null when empty. */
  private fun historyBlock(history: List<PopopxAutoReplyHistoryTurn>): List<String>? {
    if (history.isEmpty()) return null
    val lines = mutableListOf("[近期对话]")
    for (turn in history) {
      val speaker = if (turn.fromOwner) "我" else "对方"
      lines.add("$speaker：${turn.text.replace('\n', ' ').replace('\r', ' ')}")
    }
    return lines
  }

  /** The one retry after [PopopxParrotGuard] rejected a completion: the compact template plus a
   *  single leading warning line, so the retry instruction stays as short as the template. The
   *  notice names both rejection classes — a parrot and assistant boilerplate take the same path. */
  fun buildCompactRetry(
    text: String,
    roleName: String,
    now: ZonedDateTime,
    history: List<PopopxAutoReplyHistoryTurn> = emptyList(),
  ): String =
    "上一次的回复复述了对方或带出了机械套话，已被拦截：不要再这样，直接给出一句自然的人话。\n" +
      buildCompact(text, roleName, now, history)

  /** The compact template serves the light tier only; ids match exactly, never by prefix. */
  fun isCompactModel(activeModelId: String?): Boolean = activeModelId == PopopxMnnCatalog.POCKET_MODEL_ID

  /** The compact time line: `当前时间：2026-12-10 周四 17:39` — mapped weekday, 24h clock, no period. */
  fun formatCompactTime(now: ZonedDateTime): String =
    "当前时间：${now.year}-${pad2(now.monthValue)}-${pad2(now.dayOfMonth)} ${WEEKDAY_NAMES[now.dayOfWeek.value - 1]} ${pad2(now.hour)}:${pad2(now.minute)}"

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

/**
 * The output-side half of the anti-parroting defence ("ParrotGuard") — a deterministic repeat and
 * boilerplate check that every cleaned completion passes before it can become a draft. The prompt
 * already forbids both behaviours; a small model (MNN-Pocket-0.3B among them) can still degrade
 * into them, and a parrot or an assistant-voiced line must never reach the whisper bar, let alone
 * the wire.
 *
 * Repeats: both sides are normalized by stripping leading/trailing whitespace and punctuation
 * (interior punctuation still compares) and lowercasing. A reply repeats when, after that:
 *  1. it equals the peer's sentence outright (any length — answering 「好」 with 「好」 is a parrot);
 *  2. it is a [variantEcho] of a short time/number peer (the 2026-12-11 shape: peer 「10点如何」,
 *     reply 「10点怎么？」 — opening 2–4 characters copied and a question mark thrown back);
 *  3. it starts with the peer's sentence ([MIN_PEER_CHARS] or longer);
 *  4. one contiguous run of it covers ≥ [OVERLAP_PERCENT]% of the peer's sentence — containment
 *     (100%) included, a lightly re-punctuated copy caught by its surviving run.
 *
 * Boilerplate: [isBoilerplate] flags the assistant-voiced markers from the 2026-12-11 report
 * (「我来给你个轻松的建议，别怕，我懂你」, 「作为你的助理…」). The same predicate filters stored
 * historic auto-replies in [PopopxAutoReplyHistory] so a small model never imitates itself.
 */
object PopopxParrotGuard {
  /** The substance floor for the prefix/overlap rules: below this many characters only exact
   *  equality flags a reply, because agreeing with a short proposal naturally repeats most of it
   *  («明天三点见？」→「好的，明天三点见。」 is an answer, not a parrot — the persona suite pins it).
   *  The failure mode this guard exists for — a small model restating a full question — lives well
   *  above this length. */
  const val MIN_PEER_CHARS = 8
  /** The overlap bar from the 2026-12-10 brief: a contiguous run covering ≥70% of the peer's sentence. */
  const val OVERLAP_PERCENT = 70
  /** "Short sentence" ceiling for the variant-echo rule: a longer peer is judged by the classic rules. */
  const val VARIANT_PEER_MAX_CHARS = 12

  /** The minimal assistant-voiced marker set named by the 2026-12-11 brief. Matched as substrings
   *  on the lowercased text; 「我来给你」 covers 「我来给你个轻松的建议」 and the whole family. */
  private val BOILERPLATE_MARKERS = listOf(
    "我来给你",
    "别怕",
    "我懂你",
    "作为你的助理",
    "作为您的助理",
    "作为助理",
  )

  /** The single admission gate a completion must pass to become a draft. */
  fun accepts(reply: String, peer: String): Boolean = !repeatsPeer(reply, peer) && !isBoilerplate(reply)

  /** Assistant boilerplate — never a person's short reply, whatever the model intended. */
  fun isBoilerplate(text: String): Boolean {
    val t = text.lowercase()
    return BOILERPLATE_MARKERS.any { it in t }
  }

  fun repeatsPeer(reply: String, peer: String): Boolean {
    val r = normalize(reply)
    val p = normalize(peer)
    if (r.isEmpty() || p.isEmpty()) return false
    if (r == p) return true
    if (isVariantEcho(reply, peer)) return true
    if (p.length < MIN_PEER_CHARS) return false
    if (r.startsWith(p)) return true
    return longestCommonSubstring(r, p) * 100 >= p.length * OVERLAP_PERCENT
  }

  /**
   * The 2026-12-11 variant: a short time/number proposal echoed back as a question — peer
   * 「10点如何」, reply 「10点怎么？」. The opening 2–4 characters match the peer's (normalized) and
   * the raw reply asks a question; [repeatsPeer]'s prefix and overlap rules both miss it because
   * the tails diverge within the first characters. The question-mark test runs on the raw reply —
   * [normalize] would have stripped the trailing 「？」.
   */
  fun isVariantEcho(reply: String, peer: String): Boolean {
    val p = normalize(peer)
    val r = normalize(reply)
    if (p.isEmpty() || r.isEmpty()) return false
    if (p.length > VARIANT_PEER_MAX_CHARS) return false
    if (!hasTimeOrNumber(p)) return false
    if ('？' !in reply && '?' !in reply) return false
    return (2..4).any { k -> p.length >= k && r.length >= k && p.take(k) == r.take(k) }
  }

  /** A number token (ASCII digit or CJK numeral) next to a time unit — "10点", "十二号", "3天". */
  internal fun hasTimeOrNumber(text: String): Boolean {
    val number = text.any { it in '0'..'9' } || text.any { it in "零一二三四五六七八九十百千万两" }
    if (!number) return false
    return text.any { it in "点号日月份周天时秒" } || "星期" in text || "小时" in text || "分钟" in text
  }

  /** Leading/trailing whitespace and punctuation stripped, case folded; interior kept verbatim. */
  fun normalize(text: String): String {
    var start = 0
    var end = text.length
    while (start < end && isFiller(text[start])) start++
    while (end > start && isFiller(text[end - 1])) end--
    return text.substring(start, end).lowercase()
  }

  private fun isFiller(c: Char): Boolean = c.isWhitespace() || isPunctuation(c)

  private fun isPunctuation(c: Char): Boolean =
    c in '\u3000'..'\u303F' || // CJK symbols and punctuation: 、。「」【】
    c in '\uFF00'..'\uFF65' || // halfwidth/fullwidth forms: ，。？！：；（）～
    c in '\u2010'..'\u2027' || // general punctuation: —–‘’“”…
    c in "!\"#\$%&'()*+,-./:;<=>?@[\\]^_`{|}~"

  /** Longest common substring length — containment of the whole peer sentence counts as 100%. */
  private fun longestCommonSubstring(a: String, b: String): Int {
    var best = 0
    var previous = IntArray(b.length + 1)
    var current = IntArray(b.length + 1)
    for (i in 1..a.length) {
      for (j in 1..b.length) {
        current[j] = if (a[i - 1] == b[j - 1]) previous[j - 1] + 1 else 0
        if (current[j] > best) best = current[j]
      }
      val swap = previous
      previous = current
      current = swap
      current.fill(0)
    }
    return best
  }
}

class PopopxAutoReplyDrafter(
  /** The chat's bound reply-role instruction; resolved here (not at the mount) so DRAFT calls made
   *  without a host — the whisper bar's tests, a future share-sheet draft — get the same role. The
   *  parameter precedes [generate] because call sites use it as a trailing lambda. */
  private val roleInstructionFor: (Long) -> String? = { contactId -> PopopxReplyPersonaSettings.instructionFor(contactId) },
  /** The short role name the compact template addresses; read only on a compact-model turn. */
  private val roleNameFor: (Long) -> String = { contactId -> PopopxReplyPersonaSettings.roleNameFor(contactId) },
  /** The model [generate] would run on this turn. The production host wires the engine's own
   *  choice here; null (the hermetic default) keeps the full rule template, so tests and callers
   *  without an engine never depend on what is installed on the host. */
  private val activeModelId: () -> String? = { null },
  /** The controlled history seam: the chat's recent real text turns, read from the local DB in
   *  production ([popopxAutoReplyLoadHistory]). The hermetic default is empty — every caller
   *  without a database still drafts, just without conversational memory. */
  private val historyFor: suspend (PopopxAutoReplyIncoming) -> List<PopopxAutoReplyHistoryTurn> = { emptyList() },
  /** The device-local clock behind the prompt's time anchor; fixed clocks in tests pin the line. */
  private val clock: Clock = Clock.systemDefaultZone(),
  /** The MNN completion seam; null = no model available, fall back to the templates. */
  private val generate: (String, Int) -> String? = { prompt, tokens -> PopopxAIRuntime.router.complete(prompt, tokens) },
) {
  suspend fun draft(input: PopopxAutoReplyIncoming, config: PopopxAutoReplyConfig): String {
    val now = ZonedDateTime.now(clock)
    val modelId = activeModelId()
    // The window is sized by the model that would actually generate: a 0.3B model drowns in turns
    // it cannot attend to, while a 1.7B/4B model keeps a longer multi-turn memory (2026-12-11).
    val history = PopopxAutoReplyHistory.forPrompt(
      raw = historyFor(input),
      activeModelId = modelId,
      nowMs = now.toInstant().toEpochMilli(),
      newestPeerText = input.text,
    )
    // The light tier gets the compact template, the history block always rides the frame.
    val prompt = if (PopopxAutoReplyPrompt.isCompactModel(modelId)) {
      PopopxAutoReplyPrompt.buildCompact(input.text, roleNameFor(input.contactId), now, history)
    } else {
      PopopxAutoReplyPrompt.build(
        input.text,
        config.persona,
        config.guidelines,
        config.customPrompt,
        roleInstructionFor(input.contactId),
        now,
        history,
      )
    }
    val first = cleanCompletion(generate(prompt, MAX_TOKENS))
    // No completion at all (the model only reasoned / bridge dormant) keeps the persona template.
    if (first == null) return fallback(input.text, config.persona)
    if (PopopxParrotGuard.accepts(first, input.text)) return first.take(MAX_DRAFT_CHARS)
    // The completion parroted the peer or surfaced assistant boilerplate. One short retry with the
    // rejection notice in front of the compact frame, then — still rejected — the deterministic
    // role template. Neither branch lets the bad completion reach the draft card.
    val retry = cleanCompletion(
      generate(PopopxAutoReplyPrompt.buildCompactRetry(input.text, roleNameFor(input.contactId), now, history), MAX_TOKENS),
    )
    if (retry != null && PopopxParrotGuard.accepts(retry, input.text)) return retry.take(MAX_DRAFT_CHARS)
    return parrotFallback(input.text, config.persona)
  }

  // Defense in depth behind the router's own clean: a raw completion must never carry a
  // <think> block or a meta-analysis draft into a message. Empty after cleaning means the
  // model only reasoned — that is "no draft", never a message.
  private fun cleanCompletion(raw: String?): String? =
    raw?.let { PopopxThinkingStrip.clean(it) }?.takeIf { it.isNotEmpty() }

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

  /** The parrot-guard fallback: a time question — explicit time words or a short time/number
   *  proposal like 「10点如何」 — gets the honest "check my schedule" line (the same answer the
   *  temporal rules name); anything else reuses the persona template. */
  fun parrotFallback(text: String, persona: PopopxAutoReplyPersona): String {
    val chinese = text.any { it.code in 0x4E00..0x9FFF }
    if (PopopxParrotGuard.hasTimeOrNumber(text) || TIME_ASK_TOKENS.any { it in text }) {
      return if (chinese) "我确认下时间回复你。" else "Let me check my schedule and get back to you."
    }
    return fallback(text, persona)
  }

  companion object {
    const val MAX_TOKENS = 120
    const val MAX_DRAFT_CHARS = 500
    private val TIME_ASK_TOKENS = listOf("几点", "什么时候", "啥时候", "时间", "几号", "哪天", "日期", "有空")
  }
}
