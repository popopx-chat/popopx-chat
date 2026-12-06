package chat.popopx.common.media

import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlin.math.roundToInt

// Desktop actuals for the media platform seam.
//
// Images are real work on the JVM: every attach path here re-encodes through ImageIO, which decodes pixels
// and writes a fresh JPEG — identity metadata (EXIF/GPS/time/device) is not carried over, so the engine's
// "metadata removed" claim is as true on desktop as it is on Android. Video and container work stay declined
// (VIDEO_EXPORT_FAILED / no track): the desktop has no transcode backing, so `perform` degrades to
// `SENT_UNCHANGED`, which is what the existing send path does with those files anyway.

internal actual fun popopxEncodeImage(
  source: File,
  destination: File,
  maxDimensionInPixels: Int,
  qualityPercent: Int,
): PopopxMediaEngineError? {
  val decoded = try {
    ImageIO.read(source)
  } catch (e: Exception) {
    return PopopxMediaEngineError.IMAGE_DECODE_FAILED
  } ?: return PopopxMediaEngineError.IMAGE_DECODE_FAILED
  val rgb = flattenAlpha(decoded)
  val scaled = scaleDown(rgb, maxDimensionInPixels)
  return try {
    val writer = ImageIO.getImageWritersByFormatName("jpg").next()
    val params = writer.defaultWriteParam
    params.compressionMode = ImageWriteParam.MODE_EXPLICIT
    params.compressionQuality = (qualityPercent.coerceIn(1, 100)) / 100f
    MemoryCacheImageOutputStream(destination.outputStream()).use { stream ->
      writer.output = stream
      writer.write(null, IIOImage(scaled, null, null), params)
    }
    writer.dispose()
    null
  } catch (e: Exception) {
    destination.delete()
    PopopxMediaEngineError.IMAGE_ENCODE_FAILED
  }
}

/** JPEG has no alpha channel; flattening is the same matte the composer's other encode path paints. */
private fun flattenAlpha(image: BufferedImage): BufferedImage {
  if (!image.colorModel.hasAlpha()) return image
  val target = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
  val g = target.createGraphics()
  g.fillRect(0, 0, image.width, image.height)
  g.drawImage(image, 0, 0, null)
  g.dispose()
  return target
}

private fun scaleDown(image: BufferedImage, maxDimensionInPixels: Int): BufferedImage {
  val longest = maxOf(image.width, image.height)
  if (maxDimensionInPixels <= 0 || longest <= maxDimensionInPixels) return image
  val factor = maxDimensionInPixels.toDouble() / longest
  val width = (image.width * factor).roundToInt().coerceAtLeast(1)
  val height = (image.height * factor).roundToInt().coerceAtLeast(1)
  val target = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
  val g = target.createGraphics()
  g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
  g.drawImage(image, 0, 0, width, height, null)
  g.dispose()
  return target
}

internal actual fun popopxTranscodeVideo(
  source: File,
  destination: File,
  profile: PopopxVideoProfile,
): PopopxMediaEngineError? = PopopxMediaEngineError.VIDEO_EXPORT_FAILED

/** The classifier treats this as "the magic said nothing", which is the same answer a file with no video gives. */
internal actual fun popopxHasVideoTrack(file: File): Boolean = false

internal actual fun popopxProbeVideoInfo(file: File): PopopxVideoSourceInfo? = null
