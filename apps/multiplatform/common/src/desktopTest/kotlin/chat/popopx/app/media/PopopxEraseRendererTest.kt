package chat.popopx.app.media

import chat.popopx.common.media.edit.PopopxEditPoint
import chat.popopx.common.media.edit.PopopxEraseRenderer
import chat.popopx.common.media.edit.PopopxEraseStroke
import chat.popopx.common.media.edit.PopopxEraseStrokePixels
import chat.popopx.common.media.edit.PopopxImageEditPlan
import chat.popopx.common.media.edit.PopopxMosaicStroke
import chat.popopx.common.media.edit.PopopxPixelPoint
import chat.popopx.common.media.edit.PopopxResolvedLayer
import chat.popopx.common.media.edit.PopopxTextAnnotation
import chat.popopx.common.media.edit.PopopxCropRect
import chat.popopx.common.media.edit.resolveImageComposition
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PopopxEraseRendererTest {
  private fun argb(a: Int, r: Int, g: Int, b: Int): Int =
    (a shl 24) or (r shl 16) or (g shl 8) or b

  private fun red(c: Int) = (c ushr 16) and 0xFF
  private fun green(c: Int) = (c ushr 8) and 0xFF
  private fun blue(c: Int) = c and 0xFF

  @Test
  fun eraseBrushFillsBrushedBadgeWithSurroundingBackground() {
    val width = 80
    val height = 60
    val background = argb(255, 48, 96, 160)
    val white = argb(255, 255, 255, 255)
    val source = IntArray(width * height) { index ->
      val x = index % width
      val y = index / width
      if (x in 52 until 74 && y in 42 until 54) white else background
    }
    val stroke = PopopxEraseStrokePixels(
      points = listOf(PopopxPixelPoint(50f, 48f), PopopxPixelPoint(76f, 48f)),
      radiusPx = 10f,
    )
    val result = PopopxEraseRenderer.apply(source, width, height, listOf(stroke))

    for (y in 0 until height) {
      for (x in 0 until width) {
        val insideBadge = x in 52 until 74 && y in 42 until 54
        if (insideBadge) {
          assertEquals(background, result[y * width + x], "badged pixel $x,$y should become the surrounding background")
        }
      }
    }
    assertEquals(background, result[10 * width + 10], "pixels far from the brush stay untouched")
  }

  @Test
  fun eraseBrushReconstructsGradientBehindCornerBadge() {
    val width = 120
    val height = 80
    fun expected(x: Int, y: Int): Int = argb(255, x * 2, y * 3, 80)
    val source = IntArray(width * height) { index ->
      val x = index % width
      val y = index / width
      if (x in 92 until 114 && y in 58 until 72) argb(255, 255, 255, 255) else expected(x, y)
    }
    val stroke = PopopxEraseStrokePixels(
      points = listOf(PopopxPixelPoint(88f, 65f), PopopxPixelPoint(116f, 65f)),
      radiusPx = 12f,
    )
    val result = PopopxEraseRenderer.apply(source, width, height, listOf(stroke))

    var sum = 0
    var count = 0
    var maxDiff = 0
    for (y in 58 until 72) {
      for (x in 92 until 114) {
        val pixel = result[y * width + x]
        val want = expected(x, y)
        val diff = max(abs(red(pixel) - red(want)), max(abs(green(pixel) - green(want)), abs(blue(pixel) - blue(want))))
        sum += diff
        count++
        if (diff > maxDiff) maxDiff = diff
        assertTrue(red(pixel) + green(pixel) + blue(pixel) < 600, "no white badge pixel may survive at $x,$y: ${red(pixel)},${green(pixel)},${blue(pixel)}")
      }
    }
    assertTrue(sum.toFloat() / count <= 12f, "average channel error behind badge too high: ${sum.toFloat() / count}")
    assertTrue(maxDiff <= 48, "max channel error behind badge too high: $maxDiff")
    assertEquals(expected(4, 4), result[4 * width + 4], "untouched gradient pixels stay byte-identical")
    assertEquals(expected(60, 12), result[12 * width + 60], "untouched gradient pixels stay byte-identical")
  }

  @Test
  fun eraseStrokeRotatesWithPlanAndResolvesBeforeMosaicAndText() {
    val plan = PopopxImageEditPlan(
      crop = PopopxCropRect(0.1f, 0.2f, 0.9f, 0.8f),
      mosaics = listOf(PopopxMosaicStroke(points = listOf(PopopxEditPoint(0.5f, 0.5f)), size = 0.1f)),
      texts = listOf(PopopxTextAnnotation("t", "label", 0.5f, 0.5f)),
      erasures = listOf(PopopxEraseStroke(points = listOf(PopopxEditPoint(0.25f, 0.4f)), size = 0.2f)),
    )
    assertFalse(plan.isEmpty, "an erase stroke makes the plan non-empty")
    assertFalse(PopopxImageEditPlan(erasures = plan.erasures).isEmpty, "erase strokes alone are an edit")

    val rotated = plan.rotatedClockwise()
    val moved = rotated.erasures.single().points.single()
    assertEquals(0.6f, moved.x, 1e-4f)
    assertEquals(0.25f, moved.y, 1e-4f)
    assertEquals(0.2f, rotated.erasures.single().size, 1e-4f)

    val composition = resolveImageComposition(plan, orientedWidth = 1000, orientedHeight = 500, maxDimension = 500)
    assertTrue(composition.layers.first() is PopopxResolvedLayer.Erase, "erasure must run on base pixels first")
    val erase = composition.layers.first() as PopopxResolvedLayer.Erase
    val crop = composition.cropPixels
    val scaledX = composition.outputWidth.toFloat() / crop.width
    val scaledY = composition.outputHeight.toFloat() / crop.height
    assertEquals((0.25f * 1000 - crop.x) * scaledX, erase.stroke.points.single().x, 1e-3f)
    assertEquals((0.4f * 500 - crop.y) * scaledY, erase.stroke.points.single().y, 1e-3f)
    val expectedRadius = max(1f, 0.2f * min(composition.outputWidth, composition.outputHeight) / 2f)
    assertEquals(expectedRadius, erase.stroke.radiusPx, 1e-3f)

    val mosaicIndex = composition.layers.indexOfFirst { it is PopopxResolvedLayer.Mosaic }
    val textIndex = composition.layers.indexOfFirst { it is PopopxResolvedLayer.Text }
    assertTrue(composition.layers.indexOf(erase) < mosaicIndex && mosaicIndex < textIndex)
  }
}
