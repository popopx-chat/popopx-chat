package chat.popopx.common.localai

/**
 * Prompt construction for the two business features wired to the runtime, plus the chat digest's
 * deterministic fallback.
 *
 * Prompts are built here, in Kotlin, and never shipped in the signed catalog: the catalog pins
 * weights, not behaviour. The instruction skeleton stays English because small instruct models
 * follow English structure most reliably across languages, while the OUTPUT language is pinned to
 * the caller's locale tag — Qwen3 handles zh/en/ar/ko/pt well enough that a translated skeleton
 * would only add drift between locales.
 */
object PopopxLocalAIPrompts {

  /** The chat lane truncates to this many transcript characters, newest kept, line-aligned. */
  const val DIGEST_MAX_INPUT_CHARS = 6_000

  fun healthTrends(facts: PopopxHealthTrendFacts, localeTag: String): String {
    val lines = buildString {
      appendLine("Personal health averages on this device, window: last ${facts.windowDays} days (${facts.sampledDays} days sampled).")
      facts.avgSteps?.let { appendLine("Average daily steps: $it") }
      facts.stepsDeltaPct?.let { appendLine("Steps vs the previous week: ${signed(it)}%") }
      facts.avgSleepMinutes?.let { appendLine("Average sleep: $it minutes per night") }
      facts.sleepDeltaPct?.let { appendLine("Sleep vs the previous week: ${signed(it)}%") }
      facts.avgRestingHrBpm?.let { appendLine("Average resting heart rate: $it bpm") }
      facts.hrDeltaPct?.let { appendLine("Resting heart rate vs the previous week: ${signed(it)}%") }
    }
    return """
      You are the on-device health coach of a privacy-first phone. All data below stays on this device.
      $lines
      Write a warm, specific analysis in at most 3 sentences: one thing that improved or is healthy, one thing worth watching, and one concrete suggestion for tomorrow.
      Rules: plain prose only, no markdown, no lists, do not invent numbers that are not above, do not give medical diagnoses.
      Do not reason out loud: output only the final answer, with no analysis or thinking steps.
      Respond in the language identified by the locale "${spokenLanguage(localeTag)}".
    """.trimIndent()
  }

  fun chatDigest(transcript: String, localeTag: String): String {
    val trimmed = transcript.takeLast(DIGEST_MAX_INPUT_CHARS)
    return """
      You are an offline conversation summarizer running entirely on this device. Nothing below leaves the phone.
      Summarize the chat excerpt into at most 4 short bullet points: the topics discussed, any decision or agreement, and any open question.
      Rules: never invent facts, keep names as written, plain bullets separated by newlines (each starting with "• "), no markdown headings.
      Do not reason out loud: output only the final answer, with no analysis or thinking steps.
      Respond in the language identified by the locale "${spokenLanguage(localeTag)}".
      --- CHAT EXCERPT ---
      $trimmed
    """.trimIndent()
  }

  /**
   * The rules tier for the digest: no model, no network — pick up to [maxPoints] evenly spaced
   * lines from the transcript, each truncated. Deterministic on purpose: the same conversation
   * yields the same "summary", so the fallback is honest about being an excerpt, not a synthesis.
   */
  fun extractiveDigest(lines: List<String>, maxPoints: Int = 5): List<String> {
    val cleaned = lines.map { it.trim().replace("\n", " ") }.filter { it.isNotEmpty() }
    if (cleaned.isEmpty()) return emptyList()
    val count = minOf(maxPoints, cleaned.size)
    if (count == cleaned.size) return cleaned.map { truncate(it, DIGEST_LINE_MAX_CHARS) }
    return (0 until count).map { index ->
      val position = ((index + 0.5) / count * cleaned.size).toInt().coerceIn(0, cleaned.size - 1)
      truncate(cleaned[position], DIGEST_LINE_MAX_CHARS)
    }
  }

  private const val DIGEST_LINE_MAX_CHARS = 120

  private fun truncate(line: String, max: Int): String =
    if (line.length <= max) line else line.substring(0, max - 1).trimEnd() + "…"

  private fun signed(value: Int): String = if (value > 0) "+$value" else "$value"

  /** BCP-47 tag → the bare language name a small model recognizes best in an instruction. */
  private fun spokenLanguage(localeTag: String): String = when {
    localeTag.startsWith("zh") -> "Chinese (Simplified)"
    localeTag.startsWith("ar") -> "Arabic"
    localeTag.startsWith("ko") -> "Korean"
    localeTag.startsWith("pt") -> "Portuguese (Brazil)"
    else -> "English"
  }
}
