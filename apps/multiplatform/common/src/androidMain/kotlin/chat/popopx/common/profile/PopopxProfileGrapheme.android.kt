package chat.popopx.common.profile

import android.icu.text.BreakIterator

// ICU's extended grapheme clusters (UAX #29), the same segmentation Swift's `String.count` uses. The JDK's own
// BreakIterator was measured to split ZWJ emoji (`👨‍👩‍👧‍👦` = 7), so the two platforms get different engines and
// both are pinned by the desktop test vectors.

internal actual fun popopxProfileGraphemeCount(text: String): Int {
  if (text.isEmpty()) return 0
  val iterator = BreakIterator.getCharacterInstance()
  iterator.setText(text)
  var count = 0
  var end = iterator.next()
  while (end != BreakIterator.DONE) {
    count++
    end = iterator.next()
  }
  return count
}
