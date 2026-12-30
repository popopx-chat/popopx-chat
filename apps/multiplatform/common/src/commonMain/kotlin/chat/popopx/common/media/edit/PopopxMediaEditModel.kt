package chat.popopx.common.media.edit

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

// Pure, platform-free model and geometry behind the pre-send image/video editor.
// Coordinates carried by the plan are normalized to the *oriented* (rotated, uncropped) image,
// so cropping reveals or hides annotations instead of moving them, and a 90-degree turn can
// rotate the stored strokes and crop together. The platform layer turns a resolved composition
// into pixels; desktopTest drives this file directly.

data class PopopxEditPoint(val x: Float, val y: Float)

data class PopopxDoodleStroke(
  val points: List<PopopxEditPoint>,
  val colorArgb: Int = 0xFFFF3B30.toInt(),
  /** Stroke width as a fraction of the output's shorter edge. */
  val width: Float = 0.012f,
)

enum class PopopxMosaicMode { PIXELATE, BLUR }

data class PopopxMosaicStroke(
  val points: List<PopopxEditPoint>,
  val mode: PopopxMosaicMode = PopopxMosaicMode.PIXELATE,
  /** Brush diameter as a fraction of the oriented image's shorter edge. */
  val size: Float = 0.10f,
)

data class PopopxEraseStroke(
  val points: List<PopopxEditPoint>,
  /** Brush diameter as a fraction of the oriented image's shorter edge. */
  val size: Float = 0.10f,
)

data class PopopxTextAnnotation(
  val id: String,
  val text: String,
  val x: Float,
  val y: Float,
  val scale: Float = 1f,
  val rotationDegrees: Float = 0f,
  val foregroundArgb: Int = 0xFFFFFFFF.toInt(),
  val backgroundArgb: Int? = 0x99000000.toInt(),
  /** Unscaled text height as a fraction of the output's shorter edge. */
  val textSize: Float = 0.08f,
)

enum class PopopxCropRatio(val aspect: Float?) {
  FREE(null),
  SQUARE(1f),
  FOUR_THREE(4f / 3f),
  SIXTEEN_NINE(16f / 9f),
}

data class PopopxCropRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
  val width: Float get() = right - left
  val height: Float get() = bottom - top
  val centerX: Float get() = (left + right) / 2f
  val centerY: Float get() = (top + bottom) / 2f

  fun normalized(): PopopxCropRect {
    var l = left.coerceIn(0f, 1f)
    var t = top.coerceIn(0f, 1f)
    var r = right.coerceIn(0f, 1f)
    var b = bottom.coerceIn(0f, 1f)
    if (r < l) { val v = l; l = r; r = v }
    if (b < t) { val v = t; t = b; b = v }
    if (r - l < MIN_EXTENT) {
      if (l > 1f - MIN_EXTENT) l = 1f - MIN_EXTENT else r = min(1f, l + MIN_EXTENT)
      if (r - l < MIN_EXTENT) { l = max(0f, r - MIN_EXTENT); r = min(1f, l + MIN_EXTENT) }
    }
    if (b - t < MIN_EXTENT) {
      if (t > 1f - MIN_EXTENT) t = 1f - MIN_EXTENT else b = min(1f, t + MIN_EXTENT)
      if (b - t < MIN_EXTENT) { t = max(0f, b - MIN_EXTENT); b = min(1f, t + MIN_EXTENT) }
    }
    return PopopxCropRect(l, t, r, b)
  }

  companion object {
    const val MIN_EXTENT = 0.05f
    val FULL = PopopxCropRect(0f, 0f, 1f, 1f)
  }
}

data class PopopxPixelPoint(val x: Float, val y: Float)

data class PopopxPixelRect(val x: Int, val y: Int, val width: Int, val height: Int) {
  val right: Int get() = x + width
  val bottom: Int get() = y + height
}

data class PopopxPixelSize(val width: Int, val height: Int)

data class PopopxImageEditPlan(
  val rotationQuarterTurns: Int = 0,
  val crop: PopopxCropRect = PopopxCropRect.FULL,
  val cropRatio: PopopxCropRatio = PopopxCropRatio.FREE,
  val doodles: List<PopopxDoodleStroke> = emptyList(),
  val mosaics: List<PopopxMosaicStroke> = emptyList(),
  val texts: List<PopopxTextAnnotation> = emptyList(),
  val erasures: List<PopopxEraseStroke> = emptyList(),
) {
  val isEmpty: Boolean
    get() = rotationQuarterTurns % 4 == 0 && crop == PopopxCropRect.FULL &&
      doodles.isEmpty() && mosaics.isEmpty() && texts.isEmpty() && erasures.isEmpty()

  /** Adds a 90-degree clockwise turn and carries every stored coordinate along with it. */
  fun rotatedClockwise(): PopopxImageEditPlan = PopopxImageEditPlan(
    rotationQuarterTurns = PopopxEditGeometry.normalizeQuarterTurns(rotationQuarterTurns + 1),
    crop = PopopxEditGeometry.rotateCrop(crop, 1),
    cropRatio = cropRatio,
    doodles = doodles.map { stroke ->
      stroke.copy(points = stroke.points.map { PopopxEditGeometry.rotatePoint(it, 1) })
    },
    mosaics = mosaics.map { stroke ->
      stroke.copy(points = stroke.points.map { PopopxEditGeometry.rotatePoint(it, 1) })
    },
    erasures = erasures.map { stroke ->
      stroke.copy(points = stroke.points.map { PopopxEditGeometry.rotatePoint(it, 1) })
    },
    texts = texts.map { text ->
      val rotated = PopopxEditGeometry.rotatePoint(PopopxEditPoint(text.x, text.y), 1)
      val degrees = ((text.rotationDegrees + 90f) % 360f).let { if (it < 0f) it + 360f else it }
      text.copy(x = rotated.x, y = rotated.y, rotationDegrees = degrees)
    },
  )
}

data class PopopxTrimRangeMs(val startMs: Long, val endMs: Long) {
  val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

data class PopopxVideoEditPlan(
  val trimStartFraction: Float = 0f,
  val trimEndFraction: Float = 1f,
  val rotationQuarterTurns: Int = 0,
  val muted: Boolean = false,
) {
  fun normalized(): PopopxVideoEditPlan = normalizedWithMinimum(MIN_TRIM_FRACTION)

  fun normalizedForDuration(durationMs: Long): PopopxVideoEditPlan =
    normalizedWithMinimum(minimumTrimFraction(durationMs))

  private fun normalizedWithMinimum(minimumFraction: Float): PopopxVideoEditPlan {
    var start = trimStartFraction.coerceIn(0f, 1f)
    var end = trimEndFraction.coerceIn(0f, 1f)
    if (end < start) { val v = start; start = end; end = v }
    if (end - start < minimumFraction) {
      end = min(1f, start + minimumFraction)
      if (end - start < minimumFraction) start = max(0f, end - minimumFraction)
    }
    return copy(
      trimStartFraction = start,
      trimEndFraction = end,
      rotationQuarterTurns = PopopxEditGeometry.normalizeQuarterTurns(rotationQuarterTurns),
    )
  }

  /**
   * Resolves a trim range in milliseconds from the same clamped fractions for both endpoints, so
   * `startMs` can never exceed `endMs` or leave `[0, durationMs]`, and rounding cannot collapse a
   * tiny selection to zero. Video shorter than [MIN_TRIM_DURATION_MS] is kept whole.
   */
  fun trimRangeMs(durationMs: Long): PopopxTrimRangeMs {
    val total = durationMs.coerceAtLeast(0L)
    if (total == 0L) return PopopxTrimRangeMs(0L, 0L)
    val bounded = normalizedForDuration(total)
    var start = (bounded.trimStartFraction * total).toLong().coerceIn(0L, total)
    var end = (bounded.trimEndFraction * total).toLong().coerceIn(0L, total)
    if (end < start) { val v = start; start = end; end = v }
    val minimumSpan = min(
      total,
      max((MIN_TRIM_FRACTION * total).toLong(), MIN_TRIM_DURATION_MS),
    )
    if (end - start < minimumSpan) {
      end = min(total, start + minimumSpan)
      if (end - start < minimumSpan) start = max(0L, end - minimumSpan)
    }
    return PopopxTrimRangeMs(start, end)
  }

  fun trimStartMs(durationMs: Long): Long = trimRangeMs(durationMs).startMs

  fun trimEndMs(durationMs: Long): Long = trimRangeMs(durationMs).endMs

  fun trimDurationMs(durationMs: Long): Long = trimRangeMs(durationMs).durationMs

  val isEmpty: Boolean
    get() = trimStartFraction <= 0f && trimEndFraction >= 1f && rotationQuarterTurns % 4 == 0 && !muted

  companion object {
    const val MIN_TRIM_FRACTION = 0.02f
    const val MIN_TRIM_DURATION_MS = 200L

    fun minimumTrimFraction(durationMs: Long): Float {
      val total = durationMs.coerceAtLeast(0L)
      if (total <= 0L) return 1f
      return max(MIN_TRIM_FRACTION, MIN_TRIM_DURATION_MS.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    }
  }
}

object PopopxEditGeometry {
  fun normalizeQuarterTurns(turns: Int): Int = ((turns % 4) + 4) % 4

  fun rotatedSize(width: Int, height: Int, quarterTurns: Int): PopopxPixelSize =
    if (normalizeQuarterTurns(quarterTurns) % 2 == 1) PopopxPixelSize(height, width) else PopopxPixelSize(width, height)

  /** Maps a point from the unrotated image to the clockwise-rotated image. */
  fun rotatePoint(point: PopopxEditPoint, quarterTurns: Int): PopopxEditPoint =
    when (normalizeQuarterTurns(quarterTurns)) {
      1 -> PopopxEditPoint(1f - point.y, point.x)
      2 -> PopopxEditPoint(1f - point.x, 1f - point.y)
      3 -> PopopxEditPoint(point.y, 1f - point.x)
      else -> point
    }

  /** Rotates a normalized rectangle clockwise, keeping it the bounding box of its four rotated corners. */
  fun rotateCrop(crop: PopopxCropRect, quarterTurns: Int): PopopxCropRect =
    when (normalizeQuarterTurns(quarterTurns)) {
      1 -> PopopxCropRect(1f - crop.bottom, crop.left, 1f - crop.top, crop.right)
      2 -> PopopxCropRect(1f - crop.right, 1f - crop.bottom, 1f - crop.left, 1f - crop.top)
      3 -> PopopxCropRect(crop.top, 1f - crop.right, crop.bottom, 1f - crop.left)
      else -> crop
    }

  /**
   * Largest centered crop with the requested pixel aspect ratio. The normalized coordinates differ by
   * image aspect: a 1:1 crop on a 4:3 image is wider than it is tall in normalized space.
   */
  fun cropForRatio(
    imageWidth: Int,
    imageHeight: Int,
    ratio: PopopxCropRatio,
    centerX: Float = 0.5f,
    centerY: Float = 0.5f,
    fillFraction: Float = 1f,
  ): PopopxCropRect {
    val aspect = ratio.aspect ?: return PopopxCropRect.FULL
    if (imageWidth <= 0 || imageHeight <= 0) return PopopxCropRect.FULL
    val fraction = fillFraction.coerceIn(0.05f, 1f)
    val maxW = imageWidth * fraction
    val maxH = imageHeight * fraction
    val pixelWidth: Float
    val pixelHeight: Float
    if (maxW / maxH > aspect) {
      pixelHeight = maxH
      pixelWidth = maxH * aspect
    } else {
      pixelWidth = maxW
      pixelHeight = maxW / aspect
    }
    val normW = pixelWidth / imageWidth
    val normH = pixelHeight / imageHeight
    val cx = centerX.coerceIn(normW / 2f, 1f - normW / 2f)
    val cy = centerY.coerceIn(normH / 2f, 1f - normH / 2f)
    return PopopxCropRect(cx - normW / 2f, cy - normH / 2f, cx + normW / 2f, cy + normH / 2f).normalized()
  }

  /** Pixel rectangle of a normalized crop, rounded to the nearest pixels but never past the image bounds. */
  fun cropToPixels(crop: PopopxCropRect, width: Int, height: Int): PopopxPixelRect {
    val safe = crop.normalized()
    val w = width.coerceAtLeast(1)
    val h = height.coerceAtLeast(1)
    val left = (safe.left * w).roundToInt().coerceIn(0, w - 1)
    val top = (safe.top * h).roundToInt().coerceIn(0, h - 1)
    val right = (safe.right * w).roundToInt().coerceIn(left + 1, w)
    val bottom = (safe.bottom * h).roundToInt().coerceIn(top + 1, h)
    return PopopxPixelRect(left, top, right - left, bottom - top)
  }

  fun outputSize(orientedWidth: Int, orientedHeight: Int, crop: PopopxCropRect, maxDimension: Int): PopopxPixelSize {
    val cropPixels = cropToPixels(crop, orientedWidth, orientedHeight)
    val longEdge = max(cropPixels.width, cropPixels.height).coerceAtLeast(1)
    val scale = min(1f, maxDimension.toFloat() / longEdge)
    return PopopxPixelSize(
      max(1, (cropPixels.width * scale).roundToInt()),
      max(1, (cropPixels.height * scale).roundToInt()),
    )
  }

  /** A point inside the visible crop (0..1 in the crop box) expressed in oriented-image coordinates. */
  fun fromCropNormalized(u: Float, v: Float, crop: PopopxCropRect): PopopxEditPoint {
    val safe = crop.normalized()
    return PopopxEditPoint(safe.left + u.coerceIn(0f, 1f) * safe.width, safe.top + v.coerceIn(0f, 1f) * safe.height)
  }

  /** An oriented-image point expressed inside the visible crop (0..1 in the crop box). */
  fun toCropNormalized(point: PopopxEditPoint, crop: PopopxCropRect): PopopxEditPoint {
    val safe = crop.normalized()
    return PopopxEditPoint(
      (point.x - safe.left) / safe.width.coerceAtLeast(1e-4f),
      (point.y - safe.top) / safe.height.coerceAtLeast(1e-4f),
    )
  }

  /** Quadratic Bezier traversal through the stroke's midpoints, matching what the Canvas path draws. */
  fun flattenStroke(points: List<PopopxEditPoint>, stepsPerSegment: Int = 8): List<PopopxEditPoint> {
    if (points.size < 2) return points
    if (points.size == 2) return listOf(points[0], points[1])
    val steps = stepsPerSegment.coerceAtLeast(1)
    val result = ArrayList<PopopxEditPoint>((points.size - 1) * steps + 1)
    result.add(points[0])
    var index = 1
    while (index < points.size - 1) {
      val control = points[index]
      val next = points[index + 1]
      val end = if (index == points.size - 2) next else PopopxEditPoint((control.x + next.x) / 2f, (control.y + next.y) / 2f)
      val start = result.last()
      for (step in 1..steps) {
        val t = step.toFloat() / steps
        val inv = 1f - t
        val x = inv * inv * start.x + 2f * inv * t * control.x + t * t * end.x
        val y = inv * inv * start.y + 2f * inv * t * control.y + t * t * end.y
        result.add(PopopxEditPoint(x, y))
      }
      index += 1
    }
    return result
  }

  /** Screen-space rotation of a point around a pivot, used by the text gesture layer. */
  fun rotateAround(point: PopopxEditPoint, pivot: PopopxEditPoint, degrees: Float): PopopxEditPoint {
    val rad = degrees * kotlin.math.PI.toFloat() / 180f
    val dx = point.x - pivot.x
    val dy = point.y - pivot.y
    return PopopxEditPoint(
      pivot.x + dx * cos(rad) - dy * sin(rad),
      pivot.y + dx * sin(rad) + dy * cos(rad),
    )
  }
}

sealed class PopopxResolvedLayer {
  data class Erase(val stroke: PopopxEraseStrokePixels) : PopopxResolvedLayer()
  data class Mosaic(val stroke: PopopxMosaicStrokePixels) : PopopxResolvedLayer()
  data class Doodle(
    val points: List<PopopxPixelPoint>,
    val strokeWidthPx: Float,
    val colorArgb: Int,
  ) : PopopxResolvedLayer()
  data class Text(
    val annotation: PopopxTextAnnotation,
    val center: PopopxPixelPoint,
    val textSizePx: Float,
  ) : PopopxResolvedLayer()
}

data class PopopxImageEditComposition(
  val rotationQuarterTurns: Int,
  val cropPixels: PopopxPixelRect,
  val outputWidth: Int,
  val outputHeight: Int,
  /** Ordered back-to-front: erasure (on base pixels), mosaic, doodle, text. */
  val layers: List<PopopxResolvedLayer>,
)

data class PopopxEraseStrokePixels(
  val points: List<PopopxPixelPoint>,
  val radiusPx: Float,
)

data class PopopxMosaicStrokePixels(
  val points: List<PopopxPixelPoint>,
  val radiusPx: Float,
  val mode: PopopxMosaicMode,
)

fun resolveImageComposition(
  plan: PopopxImageEditPlan,
  orientedWidth: Int,
  orientedHeight: Int,
  maxDimension: Int = 2048,
): PopopxImageEditComposition {
  val requested = plan.crop.normalized()
  val crop = if (plan.cropRatio.aspect == null) {
    requested
  } else {
    PopopxEditGeometry.cropForRatio(
      imageWidth = orientedWidth,
      imageHeight = orientedHeight,
      ratio = plan.cropRatio,
      centerX = requested.centerX,
      centerY = requested.centerY,
      fillFraction = max(requested.width, requested.height),
    )
  }
  val cropPixels = PopopxEditGeometry.cropToPixels(crop, orientedWidth, orientedHeight)
  val out = PopopxEditGeometry.outputSize(orientedWidth, orientedHeight, crop, maxDimension)
  val scaledX = out.width.toFloat() / cropPixels.width.coerceAtLeast(1).toFloat()
  val scaledY = out.height.toFloat() / cropPixels.height.coerceAtLeast(1).toFloat()
  fun mapPoint(point: PopopxEditPoint): PopopxPixelPoint = PopopxPixelPoint(
    (point.x * orientedWidth - cropPixels.x) * scaledX,
    (point.y * orientedHeight - cropPixels.y) * scaledY,
  )
  val shortEdge = min(out.width, out.height).toFloat()
  val layers = ArrayList<PopopxResolvedLayer>()
  plan.erasures.forEach { stroke ->
    layers.add(
      PopopxResolvedLayer.Erase(
        PopopxEraseStrokePixels(
          points = stroke.points.map(::mapPoint),
          radiusPx = max(1f, stroke.size * shortEdge / 2f),
        )
      )
    )
  }
  plan.mosaics.forEach { stroke ->
    layers.add(
      PopopxResolvedLayer.Mosaic(
        PopopxMosaicStrokePixels(
          points = stroke.points.map(::mapPoint),
          radiusPx = max(1f, stroke.size * shortEdge / 2f),
          mode = stroke.mode,
        )
      )
    )
  }
  plan.doodles.forEach { stroke ->
    layers.add(
      PopopxResolvedLayer.Doodle(
        points = stroke.points.map(::mapPoint),
        strokeWidthPx = max(1f, stroke.width * shortEdge),
        colorArgb = stroke.colorArgb,
      )
    )
  }
  plan.texts.forEach { text ->
    val center = mapPoint(PopopxEditPoint(text.x, text.y))
    layers.add(
      PopopxResolvedLayer.Text(
        annotation = text,
        center = PopopxPixelPoint(center.x, center.y),
        textSizePx = max(1f, text.textSize * text.scale.coerceAtLeast(0.05f) * shortEdge),
      )
    )
  }
  return PopopxImageEditComposition(
    rotationQuarterTurns = PopopxEditGeometry.normalizeQuarterTurns(plan.rotationQuarterTurns),
    cropPixels = cropPixels,
    outputWidth = out.width,
    outputHeight = out.height,
    layers = layers,
  )
}

/** Pure ARGB pixel operations for the privacy mosaic brush; no Android or Compose types. */
object PopopxMosaicRenderer {
  fun apply(source: IntArray, width: Int, height: Int, strokes: List<PopopxMosaicStrokePixels>): IntArray {
    require(source.size == width * height) { "pixel buffer does not match ${width}x$height" }
    var pixels = source.copyOf()
    for (stroke in strokes) {
      if (stroke.points.isEmpty() || stroke.radiusPx <= 0f) continue
      val mask = brushMask(stroke.points, stroke.radiusPx, width, height)
      val bounds = maskBounds(mask, width, height) ?: continue
      pixels = when (stroke.mode) {
        PopopxMosaicMode.PIXELATE -> {
          val block = max(2, (stroke.radiusPx * 1.4f).roundToInt())
          pixelate(pixels, width, height, bounds, block, mask)
        }
        PopopxMosaicMode.BLUR -> {
          val radius = max(1, (stroke.radiusPx * 0.45f).roundToInt())
          gaussianBlur(pixels, width, height, bounds, radius, mask)
        }
      }
    }
    return pixels
  }

  fun brushMask(points: List<PopopxPixelPoint>, radiusPx: Float, width: Int, height: Int): BooleanArray {
    val mask = BooleanArray(width * height)
    val radius = radiusPx.coerceAtLeast(0.5f)
    val radiusSq = radius * radius
    val minX = max(0, floor((points.minOf { it.x } - radius)).toInt())
    val maxX = min(width - 1, ceil((points.maxOf { it.x } + radius)).toInt())
    val minY = max(0, floor((points.minOf { it.y } - radius)).toInt())
    val maxY = min(height - 1, ceil((points.maxOf { it.y } + radius)).toInt())
    if (maxX < minX || maxY < minY) return mask
    if (points.size == 1) {
      val p = points[0]
      for (y in minY..maxY) for (x in minX..maxX) {
        val dx = x + 0.5f - p.x
        val dy = y + 0.5f - p.y
        if (dx * dx + dy * dy <= radiusSq) mask[y * width + x] = true
      }
      return mask
    }
    for (segment in 0 until points.size - 1) {
      val a = points[segment]
      val b = points[segment + 1]
      val segMinX = max(0, floor((min(a.x, b.x) - radius)).toInt())
      val segMaxX = min(width - 1, ceil((max(a.x, b.x) + radius)).toInt())
      val segMinY = max(0, floor((min(a.y, b.y) - radius)).toInt())
      val segMaxY = min(height - 1, ceil((max(a.y, b.y) + radius)).toInt())
      val dx = b.x - a.x
      val dy = b.y - a.y
      val lenSq = dx * dx + dy * dy
      for (y in segMinY..segMaxY) for (x in segMinX..segMaxX) {
        val px = x + 0.5f
        val py = y + 0.5f
        val t = if (lenSq <= 1e-6f) 0f else (((px - a.x) * dx + (py - a.y) * dy) / lenSq).coerceIn(0f, 1f)
        val cx = a.x + t * dx
        val cy = a.y + t * dy
        val ddx = px - cx
        val ddy = py - cy
        if (ddx * ddx + ddy * ddy <= radiusSq) mask[y * width + x] = true
      }
    }
    return mask
  }

  private fun maskBounds(mask: BooleanArray, width: Int, height: Int): PopopxPixelRect? {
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
    if (maxX < minX) return null
    return PopopxPixelRect(minX, minY, maxX - minX + 1, maxY - minY + 1)
  }

  fun pixelate(
    source: IntArray,
    width: Int,
    height: Int,
    rect: PopopxPixelRect,
    blockSize: Int,
    mask: BooleanArray? = null,
  ): IntArray {
    val output = source.copyOf()
    val block = blockSize.coerceAtLeast(1)
    val startX = (rect.x / block) * block
    val startY = (rect.y / block) * block
    var by = startY
    while (by < rect.bottom) {
      var bx = startX
      while (bx < rect.right) {
        val blockRight = min(width, bx + block)
        val blockBottom = min(height, by + block)
        if (bx < blockRight && by < blockBottom) {
          val intersects = mask == null || blockHasMask(mask, width, bx, by, blockRight, blockBottom)
          if (intersects) {
            val avg = averageColor(source, width, bx, by, blockRight, blockBottom)
            for (y in max(by, 0) until blockBottom) {
              val row = y * width
              for (x in max(bx, 0) until blockRight) {
                val index = row + x
                if (mask == null || mask[index]) output[index] = avg
              }
            }
          }
        }
        bx += block
      }
      by += block
    }
    return output
  }

  private fun blockHasMask(mask: BooleanArray, width: Int, left: Int, top: Int, right: Int, bottom: Int): Boolean {
    for (y in max(0, top) until bottom) {
      val row = y * width
      for (x in max(0, left) until right) {
        if (mask[row + x]) return true
      }
    }
    return false
  }

  private fun averageColor(pixels: IntArray, width: Int, left: Int, top: Int, right: Int, bottom: Int): Int {
    var a = 0L
    var r = 0L
    var g = 0L
    var b = 0L
    var count = 0L
    for (y in max(0, top) until bottom) {
      val row = y * width
      for (x in max(0, left) until right) {
        val color = pixels[row + x]
        a += (color ushr 24) and 0xFF
        r += (color ushr 16) and 0xFF
        g += (color ushr 8) and 0xFF
        b += color and 0xFF
        count += 1
      }
    }
    if (count == 0L) return 0
    return (((a / count).toInt() and 0xFF) shl 24) or
      (((r / count).toInt() and 0xFF) shl 16) or
      (((g / count).toInt() and 0xFF) shl 8) or
      ((b / count).toInt() and 0xFF)
  }

  fun gaussianBlur(
    source: IntArray,
    width: Int,
    height: Int,
    rect: PopopxPixelRect,
    radius: Int,
    mask: BooleanArray? = null,
  ): IntArray {
    val output = source.copyOf()
    val r = radius.coerceAtLeast(1)
    val sigma = max(1f, r / 2f)
    val kernel = FloatArray(2 * r + 1) { i ->
      val d = (i - r).toFloat()
      exp(-(d * d) / (2f * sigma * sigma))
    }
    val totalWeight = kernel.sum().let { it * it }
    for (y in max(0, rect.y) until min(height, rect.bottom)) {
      val row = y * width
      for (x in max(0, rect.x) until min(width, rect.right)) {
        val index = row + x
        if (mask != null && !mask[index]) continue
        var a = 0f
        var red = 0f
        var green = 0f
        var blue = 0f
        for (ky in -r..r) {
          val sy = (y + ky).coerceIn(0, height - 1)
          val weightY = kernel[ky + r]
          val srow = sy * width
          for (kx in -r..r) {
            val sx = (x + kx).coerceIn(0, width - 1)
            val weight = weightY * kernel[kx + r]
            val color = source[srow + sx]
            a += weight * ((color ushr 24) and 0xFF)
            red += weight * ((color ushr 16) and 0xFF)
            green += weight * ((color ushr 8) and 0xFF)
            blue += weight * (color and 0xFF)
          }
        }
        output[index] = (((a / totalWeight).roundToInt() and 0xFF) shl 24) or
          (((red / totalWeight).roundToInt() and 0xFF) shl 16) or
          (((green / totalWeight).roundToInt() and 0xFF) shl 8) or
          ((blue / totalWeight).roundToInt() and 0xFF)
      }
    }
    return output
  }
}
