package chat.popopx.common.media.edit

import chat.popopx.common.media.PopopxMetadataSanitizer
import chat.popopx.common.media.pipeline.PopopxQualityPreset
import chat.popopx.common.platform.toFile
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.io.File
import java.net.URI
import javax.imageio.ImageIO
import kotlin.math.max
import kotlin.math.roundToInt

// Desktop actuals: image editing works through Java2D so the shared Compose flow can be used in
// the desktop harness too. Video work has no desktop engine in this codebase, so those entry
// points return null and the preview reports an export failure instead of sending raw bytes.

actual fun popopxExportEditedImage(
  sourceUri: URI,
  plan: PopopxImageEditPlan,
  maxDimension: Int,
): URI? {
  return try {
    val sourceFile = sourceUri.toLocalFileOrNull() ?: return null
    val bytes = sourceFile.takeIf { it.isFile }?.readBytes()
    val preferPng = bytes?.let {
      PopopxMetadataSanitizer.isPng(it) || PopopxMetadataSanitizer.isWebp(it) || PopopxMetadataSanitizer.isGif(it)
    } ?: false
    val decoded = bytes?.let { javax.imageio.ImageIO.read(it.inputStream()) }
      ?: ImageIO.read(sourceFile)
      ?: return null
    val rotated = rotateImage(decoded, PopopxEditGeometry.normalizeQuarterTurns(plan.rotationQuarterTurns))
    val composition = resolveImageComposition(plan, rotated.width, rotated.height, maxDimension)
    val outWidth = composition.outputWidth
    val outHeight = composition.outputHeight
    if (outWidth <= 0 || outHeight <= 0) return null
    val output = BufferedImage(
      outWidth,
      outHeight,
      if (preferPng) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB,
    )
    val graphics = output.createGraphics()
    graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
    graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    graphics.color = if (preferPng) Color(0, 0, 0, 0) else Color.WHITE
    graphics.fillRect(0, 0, outWidth, outHeight)
    graphics.drawImage(
      rotated,
      0,
      0,
      outWidth,
      outHeight,
      composition.cropPixels.x,
      composition.cropPixels.y,
      composition.cropPixels.right,
      composition.cropPixels.bottom,
      null,
    )

    val eraseLayers = composition.layers.filterIsInstance<PopopxResolvedLayer.Erase>()
    val mosaicLayers = composition.layers.filterIsInstance<PopopxResolvedLayer.Mosaic>()
    if (eraseLayers.isNotEmpty() || mosaicLayers.isNotEmpty()) {
      val pixels = output.getRGB(0, 0, outWidth, outHeight, null, 0, outWidth)
      var updated = pixels
      if (eraseLayers.isNotEmpty()) {
        updated = PopopxEraseRenderer.apply(updated, outWidth, outHeight, eraseLayers.map { it.stroke })
      }
      if (mosaicLayers.isNotEmpty()) {
        updated = PopopxMosaicRenderer.apply(updated, outWidth, outHeight, mosaicLayers.map { it.stroke })
      }
      output.setRGB(0, 0, outWidth, outHeight, updated, 0, outWidth)
    }
    composition.layers.forEach { layer ->
      when (layer) {
        is PopopxResolvedLayer.Erase -> Unit
        is PopopxResolvedLayer.Mosaic -> Unit
        is PopopxResolvedLayer.Doodle -> drawDoodle(graphics, layer)
        is PopopxResolvedLayer.Text -> drawText(graphics, layer)
      }
    }
    graphics.dispose()

    val file = popopxNewMediaEditTempFile("edit", if (preferPng) "png" else "jpg")
    val written = ImageIO.write(output, if (preferPng) "png" else "jpg", file)
    if (!written || file.length() <= 0L) {
      file.delete()
      return null
    }
    PopopxMetadataSanitizer.sanitizeFile(file)
    if (file.length() > 0L) file.toURI() else { file.delete(); null }
  } catch (e: Exception) {
    null
  }
}

actual fun popopxExportEditedVideo(
  sourceUri: URI,
  plan: PopopxVideoEditPlan,
  durationMs: Long,
): URI? = null

actual fun popopxSanitizeImageFile(sourceUri: URI): File? {
  return try {
    val sourceFile = sourceUri.toLocalFileOrNull() ?: return null
    val bytes = sourceFile.takeIf { it.isFile }?.readBytes() ?: return null
    if (PopopxMetadataSanitizer.isJpeg(bytes)) return writeDesktopSanitized(bytes, "jpg")
    if (PopopxMetadataSanitizer.isPng(bytes)) return writeDesktopSanitized(bytes, "png")
    if (PopopxMetadataSanitizer.isWebp(bytes)) return writeDesktopSanitized(bytes, "webp")
    if (PopopxMetadataSanitizer.isGif(bytes)) return writeDesktopSanitized(bytes, "gif")
    val decoded = ImageIO.read(bytes.inputStream()) ?: return null
    val file = popopxNewMediaEditTempFile("clean", "jpg")
    val rgb = BufferedImage(decoded.width, decoded.height, BufferedImage.TYPE_INT_RGB)
    val graphics = rgb.createGraphics()
    graphics.color = Color.WHITE
    graphics.fillRect(0, 0, decoded.width, decoded.height)
    graphics.drawImage(decoded, 0, 0, null)
    graphics.dispose()
    val written = ImageIO.write(rgb, "jpg", file)
    if (!written || file.length() <= 0L) {
      file.delete()
      null
    } else {
      PopopxMetadataSanitizer.sanitizeFile(file)
      file
    }
  } catch (e: Exception) {
    null
  }
}

actual fun popopxSanitizeVideoFile(sourceUri: URI, durationMs: Long): File? = null

actual fun popopxPrepareChannelVideoForPublish(
  sourceUri: URI,
  preset: PopopxQualityPreset,
  preferHevc: Boolean,
): File? = null

private fun writeDesktopSanitized(source: ByteArray, extension: String): File? {
  val file = popopxNewMediaEditTempFile("clean", extension)
  return try {
    file.writeBytes(PopopxMetadataSanitizer.sanitize(source))
    if (file.length() > 0L) file else { file.delete(); null }
  } catch (e: Exception) {
    file.delete()
    null
  }
}

private fun URI.toLocalFileOrNull(): File? =
  if (scheme == "file") File(this) else runCatching { toFile() }.getOrNull()

private fun rotateImage(source: BufferedImage, quarterTurns: Int): BufferedImage {
  if (quarterTurns == 0) return source
  val width = source.width
  val height = source.height
  val swap = quarterTurns % 2 == 1
  val outWidth = if (swap) height else width
  val outHeight = if (swap) width else height
  val rotated = BufferedImage(outWidth, outHeight, BufferedImage.TYPE_INT_ARGB)
  val graphics = rotated.createGraphics()
  graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
  when (quarterTurns) {
    1 -> {
      graphics.translate(outWidth.toDouble(), 0.0)
      graphics.rotate(Math.PI / 2.0)
    }
    2 -> {
      graphics.translate(outWidth.toDouble(), outHeight.toDouble())
      graphics.rotate(Math.PI)
    }
    3 -> {
      graphics.translate(0.0, outHeight.toDouble())
      graphics.rotate(Math.PI * 3.0 / 2.0)
    }
  }
  graphics.drawImage(source, 0, 0, null)
  graphics.dispose()
  return rotated
}

private fun drawDoodle(graphics: Graphics2D, layer: PopopxResolvedLayer.Doodle) {
  val points = layer.points
  if (points.isEmpty()) return
  val color = java.awt.Color(layer.colorArgb, true)
  if (points.size == 1) {
    graphics.color = color
    val radius = layer.strokeWidthPx / 2f
    graphics.fillOval(
      (points[0].x - radius).roundToInt(),
      (points[0].y - radius).roundToInt(),
      layer.strokeWidthPx.roundToInt().coerceAtLeast(1),
      layer.strokeWidthPx.roundToInt().coerceAtLeast(1),
    )
    return
  }
  graphics.color = color
  graphics.stroke = BasicStroke(
    layer.strokeWidthPx,
    BasicStroke.CAP_ROUND,
    BasicStroke.JOIN_ROUND,
  )
  val path = Path2D.Float()
  path.moveTo(points[0].x.toDouble(), points[0].y.toDouble())
  if (points.size == 2) {
    path.lineTo(points[1].x.toDouble(), points[1].y.toDouble())
  } else {
    var index = 1
    while (index < points.size - 1) {
      val control = points[index]
      val next = points[index + 1]
      val end = if (index == points.size - 2) {
        next
      } else {
        PopopxPixelPoint((control.x + next.x) / 2f, (control.y + next.y) / 2f)
      }
      path.quadTo(control.x.toDouble(), control.y.toDouble(), end.x.toDouble(), end.y.toDouble())
      index += 1
    }
  }
  graphics.draw(path)
}

private fun drawText(graphics: Graphics2D, layer: PopopxResolvedLayer.Text) {
  val annotation = layer.annotation
  if (annotation.text.isEmpty()) return
  val font = Font(Font.SANS_SERIF, Font.BOLD, max(1, layer.textSizePx.roundToInt()))
  graphics.font = font
  val metrics = graphics.fontMetrics
  val textWidth = metrics.stringWidth(annotation.text).toFloat()
  val textHeight = metrics.height.toFloat()
  val baseline = (metrics.ascent - metrics.descent) / 2f
  val padding = layer.textSizePx * 0.25f
  val oldTransform = graphics.transform
  graphics.translate(layer.center.x.toDouble(), layer.center.y.toDouble())
  graphics.rotate((annotation.rotationDegrees * Math.PI / 180.0))
  annotation.backgroundArgb?.let { background ->
    graphics.color = java.awt.Color(background, true)
    graphics.fill(
      RoundRectangle2D.Float(
        -textWidth / 2f - padding,
        -textHeight / 2f - padding,
        textWidth + padding * 2f,
        textHeight + padding * 2f,
        padding,
        padding,
      ),
    )
  }
  graphics.color = java.awt.Color(annotation.foregroundArgb, true)
  graphics.drawString(annotation.text, -textWidth / 2f, baseline)
  graphics.transform = oldTransform
}
