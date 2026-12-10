package chat.popopx.common.localai

/**
 * The response half of the Qwen3 guard: every local-model answer passes through
 * [stripThinkingContent] before it reaches a UI surface or a summary write, and every request
 * carries the Qwen3 `/no_think` soft switch ([noThinkPrompt]).
 *
 * Why the guard exists: a Qwen3 turn can put its chain of thought into the very text the user
 * sees — wrapped in a `<think>…</think>` block, as an unclosed block when the token budget runs
 * out mid-reasoning, or (when the tag never appears) as an untagged "Okay, let's see…"
 * preamble. All three shapes were reaching the reader as if the model had answered with them.
 * [usableAnswer] is the single acceptance gate: an answer that cleans down to nothing counts as
 * "no model spoke", and every caller falls back (extraction, the deterministic templates, or
 * the next engine) instead of showing the monologue.
 */
object PopopxLocalAiSanitizer {
  const val NO_THINK_MARKER = "/no_think"

  /** Appends the marker; idempotent, so the router and the engine may both call it. */
  fun noThinkPrompt(prompt: String): String =
    if (prompt.contains(NO_THINK_MARKER)) prompt else prompt.trimEnd() + "\n" + NO_THINK_MARKER

  /** The single cleaner: tagged blocks first, then an untagged reasoning preamble, then trim. */
  fun stripThinkingContent(raw: String): String {
    var text = raw.replace(CLOSED_THINK_BLOCK, "")
    // Anything after a surviving opening tag is reasoning the model never finished turning into
    // an answer; the answer text (if any) precedes the tag, so cutting the tail keeps it.
    text = text.replace(UNCLOSED_THINK_TAIL, "")
    text = text.replace(STRAY_CLOSING_TAG, "")
    text = text.replace("<|im_end|>", "").replace("<|endoftext|>", "").replace("<|im_start|>", "")
    return stripUntaggedPreamble(text).trim()
  }

  /** Null when the model only reasoned — the callers' contract for "no model spoke". */
  fun usableAnswer(raw: String?): String? =
    raw?.let { stripThinkingContent(it) }?.takeIf { it.isNotBlank() }

  /**
   * An untagged monologue has no delimiters, so this is deliberately conservative — it only
   * treats a leading paragraph as reasoning when BOTH an introspection opener starts it AND a
   * task word appears inside it, or an answer pivot ("Here are…", "Let me summarize:") gives a
   * real cut point. A reply that merely starts with a courtesy ("Okay, I'll be there",
   * "Let me know…", "Let me check…") matches neither and is returned untouched.
   */
  private fun stripUntaggedPreamble(text: String): String {
    val paragraphs = text.split(PARAGRAPH_BREAK)
    val firstContent = paragraphs.indexOfFirst { it.isNotBlank() }
    if (firstContent < 0) return text
    val first = paragraphs[firstContent]
    if (!looksLikeReasoning(first)) return text

    val rest = paragraphs.drop(firstContent + 1).filter { it.isNotBlank() }
    val pivot = firstAnswerPivot(first)
    if (pivot >= 0) {
      // The monologue recovers into an answer inside its own paragraph; keep from the pivot on.
      return (listOf(first.substring(pivot).trim()) + rest).joinToString("\n\n")
    }
    if (rest.isNotEmpty()) {
      // Drop the leading reasoning paragraphs; keep the first that reads as an answer.
      val kept = rest.dropWhile { looksLikeReasoning(it.trim()) }
      return kept.joinToString("\n\n")
    }
    // One paragraph, reasoning-shaped, no pivot: if it is clearly about the task itself the
    // whole answer was reasoning and the caller must fall back; otherwise it is too ambiguous
    // to cut and is shown unchanged.
    return if (taskReferences(first) >= 2) "" else text
  }

  private fun looksLikeReasoning(paragraph: String): Boolean {
    val p = paragraph.trim()
    if (SELF_EVIDENT_REASONING.containsMatchIn(p)) return true
    if (!INTROSPECTIVE_OPENER.containsMatchIn(p)) return false
    return TASK_REFERENCE.containsMatchIn(p)
  }

  private fun taskReferences(paragraph: String): Int = TASK_REFERENCE.findAll(paragraph).count()

  /** Index where the answer starts inside a reasoning paragraph, or -1 when there is no pivot. */
  private fun firstAnswerPivot(paragraph: String): Int {
    val match = ANSWER_PIVOT.find(paragraph) ?: return -1
    val start = paragraph.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
    return if (match.range.first <= start) -1 else match.range.first
  }

  private val CLOSED_THINK_BLOCK = Regex("(?is)<think\\b[^>]*>.*?</think\\s*>")
  private val UNCLOSED_THINK_TAIL = Regex("(?is)<think\\b[^>]*>.*$")
  private val STRAY_CLOSING_TAG = Regex("(?i)</think\\s*>")
  private val PARAGRAPH_BREAK = Regex("\\n\\s*\\n")

  private val SELF_EVIDENT_REASONING = Regex("^(?:thinking process|analysis\\s*:)", RegexOption.IGNORE_CASE)

  // Must sit at the paragraph's very start; the courtesy word is optional and never sufficient
  // by itself, so "Okay, I'll be there at eight." is not a match.
  private val INTROSPECTIVE_OPENER = Regex(
    "^(?:okay|ok|alright|hmm)?[,.!\\s]*(?:let me|let's)\\s+" +
      "(?:see|think|look at|analy[sz]e|walk through|go through|figure(?: out)?)\\b" +
      "|^the user\\s+(?:asks|wants|said|is asking|requested|provided)\\b" +
      "|^(?:okay|ok|alright|hmm)[,.]?\\s*(?:i need to|we need to|i should|we should)\\s+" +
      "(?:summari[sz]e|analy[sz]e|answer|respond)\\b",
    RegexOption.IGNORE_CASE,
  )

  // Task words that mark a paragraph as being about the request itself. "reply" and "answer"
  // are deliberately absent: they are ordinary words in a legitimate reply.
  private val TASK_REFERENCE = Regex(
    "\\b(?:the user|users?|conversation|messages?|brief|request|question|summar\\w*|analy[sz]\\w*|assistant|prompt|readings|metrics)\\b",
    RegexOption.IGNORE_CASE,
  )

  private val ANSWER_PIVOT = Regex(
    "(?i)(?:^|(?<=[.!?;:])\\s+|\\n)\\s*(?:here (?:are|is)\\b|summary\\s*:|in summary|to summari[sz]e|" +
      "let me (?:briefly )?summari[sz]e|key (?:points|takeaways)|suggestions?\\s*:|recommendations?\\s*:|" +
      "以下是|建议\\s*[:：]|总结\\s*[:：]|综上)",
  )
}
