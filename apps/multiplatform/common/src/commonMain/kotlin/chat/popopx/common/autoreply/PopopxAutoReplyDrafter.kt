package chat.popopx.common.autoreply

import chat.popopx.common.localai.PopopxLocalModelCatalog
import kotlinx.datetime.Clock
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/**
 * Reply drafting: one on-device generation attempt, a ParrotGuard repeat check, one short retry,
 * then a deterministic fallback.
 *
 * The prompt carries ONLY the received message — no calendar, no files, no history — which is
 * structural here, not a rule to remember: this function cannot see anything else. The fallback
 * exists because the MNN bridge can be dormant (no weights installed); it must still read as a
 * sane reply so the draft tier works on a fresh install.
 */
object PopopxAutoReplyPrompt {
  fun build(text: String, persona: PopopxAutoReplyPersona, guidelines: List<String>, customPrompt: String): String = """
    你是机主本人的私密通信助理，正在代表我（机主）回复对方刚发来的最后一条消息。所有内容都留在这台设备上。
    严禁复述、改写或模仿对方刚说的内容，必须针对对方的提问或邀请作出自然、贴合语境的直接回应；不推理，直接输出1~2句简短自然的最终回复。
    Role: ${persona.promptRole}.
    Rules:
    ${guidelines.joinToString("\n") { "- $it" }}
    ${if (customPrompt.isNotBlank()) "Owner's extra instructions: $customPrompt" else ""}
    Never promise money, never share codes or passwords, never disclose schedules or private data.
    Plain prose only, no markdown. Reply in the language of the received message.
    The conversation — the last message was sent by the other person, never by the owner:
    对方：$text
    我（机主）的回复：
  """.trimIndent()

  /**
   * The compact light-tier template — the whole rule block folded into one sentence, five lines,
   * high contrast: the last thing a 0.3B model reads is the turn it must write, not a wall of
   * instructions. With the long template MNN-Pocket-0.3B answered a time question by repeating it
   * (「明天上午你几点有时间？」→「明天上午你几点有时间？我来给你点。」), because the rules drowned
   * the final dialogue turn. Same turn-label discipline as [build]: labeled peer line, owner cue
   * last, nothing else.
   */
  fun buildCompact(text: String, roleName: String, now: LocalDateTime): String {
    // A role name may contain newlines; one line per part keeps the frame unforgeable.
    val safeRole = roleName.replace('\n', ' ').replace('\r', ' ').trim()
    return listOf(
      "你是「我」，正在用「$safeRole」的口吻回复「对方」。直接回答对方的问题，绝对不要重复对方说的话，只输出1句简短回复。",
      formatCompactTime(now),
      "[最新消息]",
      "对方：$text",
      "我：",
    ).joinToString("\n")
  }

  /** The one retry after [PopopxParrotGuard] rejected a completion: the compact frame plus a
   *  single leading warning line, so the retry instruction stays as short as the template. */
  fun buildCompactRetry(text: String, roleName: String, now: LocalDateTime): String =
    "上一次的回复复述了对方的话，已被拦截：不要再复述对方的话。\n" + buildCompact(text, roleName, now)

  /** The compact template serves the light tier only; ids match exactly, never by prefix. */
  fun isCompactModel(activeModelId: String?): Boolean = activeModelId == PopopxLocalModelCatalog.POCKET03_ID

  /** The short role name the compact template addresses, derived from the persona preset. */
  fun compactRoleName(persona: PopopxAutoReplyPersona): String = when (persona) {
    PopopxAutoReplyPersona.PROFESSIONAL -> "专业助理"
    PopopxAutoReplyPersona.FRIENDLY -> "热心的朋友"
    PopopxAutoReplyPersona.SUPPORT -> "耐心的客服"
  }

  private val WEEKDAY_NAMES = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

  /** The compact time line: `当前时间：2026-12-10 周四 17:39` — mapped weekday, 24h clock, no period. */
  fun formatCompactTime(now: LocalDateTime): String =
    "当前时间：${now.year}-${pad2(now.monthNumber)}-${pad2(now.dayOfMonth)} ${WEEKDAY_NAMES[now.dayOfWeek.ordinal]} ${pad2(now.hour)}:${pad2(now.minute)}"

  private fun pad2(value: Int): String = if (value < 10) "0$value" else "$value"
}

/**
 * The output-side half of the anti-parroting defence ("ParrotGuard") — a deterministic repeat
 * check that every cleaned completion passes before it can become a draft. The prompt already
 * forbids echoing the peer; a small model (MNN-Pocket-0.3B among them) can still degrade into it,
 * and a parrot must never reach the whisper bar, let alone the wire.
 *
 * Both sides are normalized by stripping leading/trailing whitespace and punctuation (interior
 * punctuation still compares) and lowercasing. A reply parrots when, after that:
 *  1. it equals the peer's sentence outright (any length — answering 「好」 with 「好」 is a parrot);
 *  2. it starts with the peer's sentence ([MIN_PEER_CHARS] or longer);
 *  3. one contiguous run of it covers ≥ [OVERLAP_PERCENT]% of the peer's sentence — containment
 *     (100%) included, a lightly re-punctuated copy caught by its surviving run.
 */
object PopopxParrotGuard {
  /** The substance floor for the prefix/overlap rules: below this many characters only exact
   *  equality flags a reply, because agreeing with a short proposal naturally repeats most of it
   *  («明天三点见？」→「好的，明天三点见。」 is an answer, not a parrot). The failure mode this
   *  guard exists for — a small model restating a full question — lives well above this length. */
  const val MIN_PEER_CHARS = 8
  /** The overlap bar from the 2026-12-10 brief: a contiguous run covering ≥70% of the peer's sentence. */
  const val OVERLAP_PERCENT = 70

  fun repeatsPeer(reply: String, peer: String): Boolean {
    val r = normalize(reply)
    val p = normalize(peer)
    if (r.isEmpty() || p.isEmpty()) return false
    if (r == p) return true
    if (p.length < MIN_PEER_CHARS) return false
    if (r.startsWith(p)) return true
    return longestCommonSubstring(r, p) * 100 >= p.length * OVERLAP_PERCENT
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
  /** The model [generate] would run on this turn. The production host wires the engine's own
   *  choice here; null (the hermetic default with no engine installed) keeps the full rule
   *  template, so tests and callers without an engine never depend on the host's inventory. */
  private val activeModelId: () -> String? = { PopopxAutoReplyInference.activeModelId?.invoke() },
  /** The device-local clock behind the compact template's time line; fixed clocks in tests pin it. */
  private val clock: Clock = Clock.System,
  private val timeZone: TimeZone = TimeZone.currentSystemDefault(),
  /** The completion seam; null = no model available, fall back to the templates. */
  private val generate: (String, Int) -> String? = { prompt, tokens -> PopopxAutoReplyInference.complete?.invoke(prompt, tokens) },
) {
  suspend fun draft(input: PopopxAutoReplyIncoming, config: PopopxAutoReplyConfig): String {
    val now = clock.now().toLocalDateTime(timeZone)
    val roleName = PopopxAutoReplyPrompt.compactRoleName(config.persona)
    // The light tier gets the compact template: a 0.3B model drowns in the long rule block and
    // answers its own prompt's last instruction by echoing the peer's question back.
    val prompt = if (PopopxAutoReplyPrompt.isCompactModel(activeModelId())) {
      PopopxAutoReplyPrompt.buildCompact(input.text, roleName, now)
    } else {
      PopopxAutoReplyPrompt.build(input.text, config.persona, config.guidelines, config.customPrompt)
    }
    val first = cleanCompletion(generate(prompt, MAX_TOKENS))
    if (first != null && !PopopxParrotGuard.repeatsPeer(first, input.text)) return first.take(MAX_DRAFT_CHARS)
    // No completion at all (the bridge is dormant, or the answer was blank) keeps the persona template.
    if (first == null) return fallback(input.text, config.persona)
    // The completion parroted the peer. One short retry with the rejection notice in front of the
    // compact frame, then — still a parrot — the deterministic template. Neither branch lets the
    // echoed sentence reach the draft card.
    val retry = cleanCompletion(
      generate(PopopxAutoReplyPrompt.buildCompactRetry(input.text, roleName, now), MAX_TOKENS),
    )
    if (retry != null && !PopopxParrotGuard.repeatsPeer(retry, input.text)) return retry.take(MAX_DRAFT_CHARS)
    return parrotFallback(input.text, config.persona)
  }

  /** A raw completion must never carry blank space into a draft; empty means "no draft". */
  private fun cleanCompletion(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }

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

  /** The parrot-guard fallback: a time question gets the honest "check my schedule" line; anything
   *  else reuses the persona template. */
  fun parrotFallback(text: String, persona: PopopxAutoReplyPersona): String {
    val chinese = text.any { it.code in 0x4E00..0x9FFF }
    if (TIME_ASK_TOKENS.any { it in text }) {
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
