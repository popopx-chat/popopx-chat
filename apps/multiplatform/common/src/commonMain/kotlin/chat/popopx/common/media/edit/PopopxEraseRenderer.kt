package chat.popopx.common.media.edit

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Content-fill eraser behind the AI-label removal brush: masked pixels are interpolated from the
 * nearest untouched pixels in the four axis directions, then relaxed inside the mask so a
 * brushed-over corner badge blends into the surrounding background. Pure ARGB pixel math.
 */
object PopopxEraseRenderer {
  private const val RELAX_ITERATIONS = 16

  fun apply(source: IntArray, width: Int, height: Int, strokes: List<PopopxEraseStrokePixels>): IntArray {
    require(source.size == width * height) { "pixel buffer does not match ${width}x$height" }
    var pixels = source.copyOf()
    for (stroke in strokes) {
      if (stroke.points.isEmpty() || stroke.radiusPx <= 0f) continue
      val mask = PopopxMosaicRenderer.brushMask(stroke.points, stroke.radiusPx, width, height)
      pixels = inpaint(pixels, width, height, mask)
    }
    return pixels
  }

  private fun inpaint(pixels: IntArray, width: Int, height: Int, mask: BooleanArray): IntArray {
    var minX = width
    var minY = height
    var maxX = -1
    var maxY = -1
    for (y in 0 until height) {
      val row = y * width
      for (x in 0 until width) {
        if (mask[row + x]) {
          if (x < minX) minX = x
          if (x > maxX) maxX = x
          if (y < minY) minY = y
          if (y > maxY) maxY = y
        }
      }
    }
    if (maxX < minX || maxY < minY) return pixels
    val filled = pixels.copyOf()
    for (y in minY..maxY) {
      val row = y * width
      for (x in minX..maxX) {
        if (!mask[row + x]) continue
        var weight = 0f
        var a = 0f
        var r = 0f
        var g = 0f
        var b = 0f
        var sx = x - 1
        while (sx >= 0 && mask[row + sx]) sx--
        if (sx >= 0) {
          val w = 1f / (x - sx)
          val c = pixels[row + sx]
          weight += w; a += w * alpha(c); r += w * red(c); g += w * green(c); b += w * blue(c)
        }
        sx = x + 1
        while (sx < width && mask[row + sx]) sx++
        if (sx < width) {
          val w = 1f / (sx - x)
          val c = pixels[row + sx]
          weight += w; a += w * alpha(c); r += w * red(c); g += w * green(c); b += w * blue(c)
        }
        var sy = y - 1
        while (sy >= 0 && mask[sy * width + x]) sy--
        if (sy >= 0) {
          val w = 1f / (y - sy)
          val c = pixels[sy * width + x]
          weight += w; a += w * alpha(c); r += w * red(c); g += w * green(c); b += w * blue(c)
        }
        sy = y + 1
        while (sy < height && mask[sy * width + x]) sy++
        if (sy < height) {
          val w = 1f / (sy - y)
          val c = pixels[sy * width + x]
          weight += w; a += w * alpha(c); r += w * red(c); g += w * green(c); b += w * blue(c)
        }
        filled[row + x] = if (weight > 0f) {
          pack(a / weight, r / weight, g / weight, b / weight)
        } else {
          pixels[row + x]
        }
      }
    }

    var current = filled
    var next = filled.copyOf()
    repeat(RELAX_ITERATIONS) {
      for (y in minY..maxY) {
        val row = y * width
        val upRow = max(0, y - 1) * width
        val downRow = minOf(height - 1, y + 1) * width
        for (x in minX..maxX) {
          if (!mask[row + x]) continue
          val leftX = if (x > 0) x - 1 else x
          val rightX = if (x < width - 1) x + 1 else x
          next[row + x] = average4(
            current[upRow + x],
            current[downRow + x],
            current[row + leftX],
            current[row + rightX],
          )
        }
      }
      val swap = current
      current = next
      next = swap
    }
    return current
  }

  private fun alpha(color: Int): Int = (color ushr 24) and 0xFF
  private fun red(color: Int): Int = (color ushr 16) and 0xFF
  private fun green(color: Int): Int = (color ushr 8) and 0xFF
  private fun blue(color: Int): Int = color and 0xFF

  private fun pack(a: Float, r: Float, g: Float, b: Float): Int =
    (a.roundToInt().coerceIn(0, 255) shl 24) or
      (r.roundToInt().coerceIn(0, 255) shl 16) or
      (g.roundToInt().coerceIn(0, 255) shl 8) or
      b.roundToInt().coerceIn(0, 255)

  private fun average4(c1: Int, c2: Int, c3: Int, c4: Int): Int {
    val a = (alpha(c1) + alpha(c2) + alpha(c3) + alpha(c4) + 2) / 4
    val r = (red(c1) + red(c2) + red(c3) + red(c4) + 2) / 4
    val g = (green(c1) + green(c2) + green(c3) + green(c4) + 2) / 4
    val b = (blue(c1) + blue(c2) + blue(c3) + blue(c4) + 2) / 4
    return (a shl 24) or (r shl 16) or (g shl 8) or b
  }
}
