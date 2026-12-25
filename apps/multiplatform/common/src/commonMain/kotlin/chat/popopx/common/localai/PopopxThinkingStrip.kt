package chat.popopx.common.localai

/**
 * The model must never hand its reasoning to a contact. The MNN config disables Qwen3 thinking at
 * the template level ([PopopxMnnLlmConfig]) and every prompt asks for the final reply only, but
 * this is the enforcement layer for both misses — ported 1:1 from iOS `PopopxThinkingStrip`, whose
 * contract was measured on device 2026-12-10 where "Okay, let's see. The user wants…" reached the
 * contact ahead of the Chinese answer. Two shapes are cleaned:
 *
 *  1. a `<think>` block — closed, cut off mid-stream, or a lone closer left by the disabled
 *     template's opening tag;
 *  2. bare English meta-analysis lines ahead of the real reply (the screenshot case), dropped by
 *     phrase and drafting-vocabulary evidence; CJK-dominant lines are never treated as reasoning.
 *
 * A body that is empty after cleaning returns null so the caller degrades (the router walks to the
 * next engine, auto-reply falls back to its deterministic template) instead of shipping a draft.
 */
object PopopxThinkingStrip {

  fun clean(raw: String): String? {
    var text = removingTaggedBlocks(raw)
    text = truncatingUnclosedThinking(text)
    text = droppingOrphanCloserPrefix(text)
    text = text.trim()
    if (text.isEmpty()) return null
    return removingUntaggedReasoning(text)
  }

  // MARK: Tagged blocks

  private val pairedThinkRegex =
    Regex("<think(?:\\s[^>]*)?>.*?</think\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

  private fun removingTaggedBlocks(text: String): String = pairedThinkRegex.replace(text, "\n")

  /**
   * An open tag with no closer is a stream cut off inside its reasoning: nothing after it can be
   * trusted as an answer. `thinker`-style words are not tags (the boundary must not be a letter).
   */
  private fun truncatingUnclosedThinking(text: String): String {
    var searchStart = 0
    while (searchStart < text.length) {
      val hit = text.indexOf("<think", searchStart, ignoreCase = true)
      if (hit < 0) break
      val boundary = hit + "<think".length
      if (boundary >= text.length || !text[boundary].isLetter()) return text.substring(0, hit)
      searchStart = boundary
    }
    return text
  }

  /** The disabled-thinking template can leave a lone closer at the head of the completion. */
  private fun droppingOrphanCloserPrefix(text: String): String {
    val hit = text.lastIndexOf("</think>", ignoreCase = true)
    return if (hit >= 0) text.substring(hit + "</think>".length) else text
  }

  // MARK: Untagged reasoning

  /** Phrases that are task meta-analysis, not something a drafted chat reply would say. */
  private val strictPhrases = listOf(
    "the user", "user wants", "user said", "user asks", "user is asking", "user's message",
    "checks the rules", "check the rules", "according to the rules", "the rules say",
    "draft a reply", "draft the reply", "let me draft", "i'm drafting", "i am drafting",
    "thinking process", "chain of thought", "analysis:", "reasoning:",
    "final answer", "final reply",
    "let's see", "let me think",
    "i should", "i need to", "we need to",
    "reply in chinese", "reply in english", "respond in chinese", "respond in english",
    "keep it short", "keep it friendly", "keep it professional", "keep it polite",
  )

  /** Filler vocabulary of drafting meta-talk; a leading answer line saturated with it is the
   *  reasoning paragraph's tail, not the reply (e.g. "The tone should be warm and casual."). */
  private val metaVocabulary: Set<String> = setOf(
    "user", "users", "reply", "replies", "respond", "responds", "draft", "drafts",
    "message", "messages", "language", "rules", "tone", "owner", "checks", "analysis",
    "reasoning", "thinking", "think", "chinese", "english", "answer", "words", "mention",
    "friendly", "polite", "casual", "formal", "concise", "brief", "warm", "short",
    "should", "must", "need", "needs", "keep", "avoid",
  )

  private val answerLabels = listOf(
    "final reply", "final answer", "so i'll say", "so the reply", "my reply", "my response",
    "reply:", "answer:", "response:", "draft:",
    "最终回复", "最终答复", "回复：", "答复：", "思考过程",
  )

  private fun removingUntaggedReasoning(text: String): String? {
    val lines = text.lines()
    var lastReasoning = -1
    for ((index, line) in lines.withIndex()) {
      if (isReasoningLine(line)) lastReasoning = index
    }
    if (lastReasoning < 0) return text
    val answer = lines.drop(lastReasoning + 1).toMutableList()
    while (answer.isNotEmpty() && isSkippableLead(answer.first())) answer.removeAt(0)
    val body = answer.joinToString("\n").trim()
    val unwrapped = unwrappingQuotes(body)
    return unwrapped.ifEmpty { null }
  }

  private fun isReasoningLine(line: String): Boolean {
    val trimmed = line.trim()
    if (trimmed.isEmpty() || isCjkDominant(trimmed)) return false
    val lowered = trimmed.lowercase()
    if (strictPhrases.any { lowered.contains(it) }) return true
    return metaTokens(lowered).count { it in metaVocabulary } >= 3
  }

  private fun isSkippableLead(line: String): Boolean {
    val trimmed = line.trim()
    if (trimmed.isEmpty()) return true
    val lowered = trimmed.lowercase()
    if (answerLabels.any { lowered.startsWith(it) }) return true
    if (isCjkDominant(trimmed)) return false
    return metaTokens(lowered).count { it in metaVocabulary } >= 2
  }

  private fun metaTokens(lowered: String): Set<String> {
    val tokens = HashSet<String>()
    val current = StringBuilder()
    for (ch in lowered) {
      if (ch.isLetter()) {
        current.append(ch)
      } else if (current.isNotEmpty()) {
        tokens += current.toString()
        current.setLength(0)
      }
    }
    if (current.isNotEmpty()) tokens += current.toString()
    return tokens
  }

  private fun isCjkDominant(line: String): Boolean {
    var letters = 0
    var cjk = 0
    for (ch in line) {
      if (!ch.isLetter()) continue
      letters++
      if (isCjk(ch)) cjk++
    }
    return letters > 0 && cjk * 2 > letters
  }

  private fun isCjk(ch: Char): Boolean {
    val code = ch.code
    return code in 0x3400..0x4DBF || code in 0x4E00..0x9FFF || code in 0xF900..0xFAFF
  }

  private fun unwrappingQuotes(text: String): String {
    for ((open, close) in listOf('"' to '"', '“' to '”', '「' to '」', '『' to '』')) {
      if (text.length >= 2 && text.first() == open && text.last() == close) {
        return text.substring(1, text.length - 1).trim()
      }
    }
    return text
  }
}
