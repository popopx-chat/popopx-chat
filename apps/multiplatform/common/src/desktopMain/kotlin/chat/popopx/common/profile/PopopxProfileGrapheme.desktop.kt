package chat.popopx.common.profile

// Java 9+ regex `\X` implements extended grapheme clusters on the desktop JVM and was measured against Swift's
// `String.count` on ZWJ sequences, flags and skin-tone modifiers. The JDK's BreakIterator fails those vectors.

private val popopxProfileGraphemeRegex = Regex("\\X")

internal actual fun popopxProfileGraphemeCount(text: String): Int =
  if (text.isEmpty()) 0 else popopxProfileGraphemeRegex.findAll(text).count()
