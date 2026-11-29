package chat.popopx.common.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import kotlin.math.max
import kotlin.math.min

/**
 * FNV-1a over the seed, then one LCG step per bar. Mirrors the Swift implementation so a
 * message drawn on either platform has the same silhouette, and `hashCode` (salted per
 * process on iOS) is deliberately not used.
 */
fun popopxVoiceBars(seed: String, count: Int): List<Float> {
  var hash: Long = 0xcbf29ce484222325UL.toLong()
  for (byte in seed.encodeToByteArray()) {
    hash = hash xor byte.toLong()
    hash *= 0x100000001b3L
  }
  var state = hash or 1L
  val bars = ArrayList<Float>(count)
  repeat(count) {
    state = state * 6364136223846793005L + 1442695040888963407L
    val unit = ((state ushr 33) and 0xFFFF).toFloat() / 65535f
    bars.add(0.22f + 0.78f * unit)
  }
  return bars
}

/**
 * Voice silhouette. [levels] are live 0..1 microphone samples; when empty the seeded bars
 * stand in. [progress] (0..1) dims the not-yet-played part; null means "all lit".
 */
@Composable
fun PopopxWaveform(
  seed: String,
  modifier: Modifier = Modifier,
  levels: List<Float> = emptyList(),
  progress: Float? = null,
  tint: Color,
  barCount: Int = 36,
) {
  val seeded = popopxVoiceBars(seed, barCount)
  Canvas(modifier.clearAndSetSemantics {}) {
    val values = if (levels.isEmpty()) seeded else levels
    val count = if (levels.isEmpty()) barCount else levels.size
    val slot = size.width / count
    val barWidth = max(slot * 0.55f, 1.5f)
    val filled = progress?.let { (it * count).toInt() } ?: count
    for (index in 0 until count) {
      val value = min(max(values[min(index, values.size - 1)], 0f), 1f)
      val height = max(size.height * value, 2f)
      val rect = Offset(
        x = index * slot + (slot - barWidth) / 2f,
        y = (size.height - height) / 2f
      )
      val dimmed = progress != null && index >= filled
      drawRoundRect(
        color = if (dimmed) tint.copy(alpha = 0.25f) else tint,
        topLeft = rect,
        size = Size(barWidth, height),
        cornerRadius = CornerRadius(barWidth / 2f)
      )
    }
  }
}
