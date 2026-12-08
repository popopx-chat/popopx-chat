package chat.popopx.common.copilot

/**
 * One staged request to send a plain text to a named contact: 「先弹出暂存确认卡，确认后才走发送通道」.
 *
 * It carries the words the user used — the recipient as a NAME, never an id: resolving a name to a
 * contact is [PopopxEcoMessageSender]'s job, where the match can be one, none or ambiguous, and the
 * bar can say which.
 */
data class PopopxEcoMessageIntent(val recipient: String, val body: String)

/**
 * The three sanctioned shapes of 「发消息给联系人」:
 *
 *  - `/发消息 张三：内容` (the slash form requires the colon — without one it is not a command),
 *  - `给张三发消息说…` / `给张三发消息：…` (a recipient plus an explicit verb or separator),
 *  - `send a message to Alice saying …` / `message Alice saying …`.
 *
 * Everything else returns null, deliberately: an ordinary chat line that happens to contain a name
 * must never become a staged send. That is why 「给张三发消息」 with nothing after it refuses, and why
 * the Chinese form demands 说/讲/告诉 or a separator after 发消息 — 「给张三发消息吧」 is a sentence
 * ABOUT messaging, not a message.
 */
object PopopxEcoMessageIntents {
  private const val MAX_RECIPIENT = 40
  private const val MAX_BODY = 2000

  private val SLASH = Regex("""^/发消息\s+([^：:]{1,40})\s*[：:]\s*([\s\S]+)$""")

  private val CHINESE = Regex(
    """^(?:帮我|请你|请|麻烦)?\s*给\s*(.{1,40}?)\s*发(?:个|一条|条)?消息\s*""" +
      """(?:说(?:一声|一下)?|讲(?:一声|一下)?|告诉(?:他|她)?(?:说|一下)?|[：:，,])\s*[：:，,]?\s*([\s\S]+)$""",
  )

  private val ENGLISH = Regex(
    """^(?:please\s+)?(?:send\s+(?:a\s+)?message\s+to\s+|message\s+)(.{1,60}?)\s*""" +
      """(?:\s+(?:saying|say|that\s+says?)|[:：])\s*([\s\S]+)$""",
    RegexOption.IGNORE_CASE,
  )

  fun parse(text: String): PopopxEcoMessageIntent? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return null
    for (pattern in listOf(SLASH, CHINESE, ENGLISH)) {
      val match = pattern.matchEntire(trimmed) ?: continue
      val recipient = cleanRecipient(match.groupValues[1]) ?: continue
      val body = match.groupValues[2].trim().take(MAX_BODY)
      if (body.isEmpty()) continue
      return PopopxEcoMessageIntent(recipient, body)
    }
    return null
  }

  /** Quotes, brackets and a trailing colon are the user's punctuation, not part of the name. */
  private fun cleanRecipient(raw: String): String? {
    val cleaned = raw.trim().trim('"', '\'', '“', '”', '「', '」', '『', '』', '《', '》', '‘', '’').trim()
    return cleaned.takeIf { it.isNotEmpty() && it.length <= MAX_RECIPIENT && !it.contains('：') && !it.contains(':') }
  }
}
