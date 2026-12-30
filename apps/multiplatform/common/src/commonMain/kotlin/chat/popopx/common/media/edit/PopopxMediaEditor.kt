package chat.popopx.common.media.edit

import chat.popopx.common.media.pipeline.PopopxQualityPreset
import chat.popopx.common.platform.tmpDir
import java.io.File
import java.net.URI
import kotlin.random.Random

// Private scratch directory for editor exports and pre-send metadata sanitization.
// Everything in it is disposable: the preview flow deletes an item's edited copy when it is
// replaced, removed, cancelled, or once the send has queued its bytes.

private const val EDIT_TEMP_DIRECTORY = "popopx_edits"

fun popopxMediaEditTempDir(): File {
  val dir = File(File(tmpDir, "popopx"), EDIT_TEMP_DIRECTORY)
  if (!dir.isDirectory) dir.mkdirs()
  return dir
}

fun popopxNewMediaEditTempFile(prefix: String, extension: String): File {
  val dir = popopxMediaEditTempDir()
  val cleanExt = extension.trim('.').lowercase().ifEmpty { "bin" }
  val name = "${prefix}_${System.currentTimeMillis()}_${Random.nextInt(0, 0x1000000).toString(16)}.$cleanExt"
  return File(dir, name)
}

fun popopxIsMediaEditTemp(uri: URI): Boolean {
  if (uri.scheme != "file") return false
  val tempDir = runCatching { popopxMediaEditTempDir().canonicalPath }.getOrNull() ?: return false
  val parent = runCatching { File(uri).parentFile?.canonicalPath }.getOrNull() ?: return false
  return parent == tempDir
}

fun popopxDeleteMediaEditTemp(uri: URI?) {
  if (uri == null || !popopxIsMediaEditTemp(uri)) return
  runCatching { File(uri).delete() }
}

fun popopxDeleteMediaEditTemps(uris: Iterable<URI>) {
  uris.forEach { popopxDeleteMediaEditTemp(it) }
}

/**
 * Renders [plan] onto [sourceUri] into a private temp file. The result is a fresh encode (or a
 * fresh container remux for video), never the source bytes, so no EXIF/XMP/GPS/device/time block
 * survives either the pixels or the container.
 */
expect fun popopxExportEditedImage(
  sourceUri: URI,
  plan: PopopxImageEditPlan,
  maxDimension: Int = 2048,
): URI?

/**
 * Trim/rotate/mute export for a picked clip, remuxed or transcoded into a private temp file
 * with a fresh muxer (no source metadata box is carried over).
 */
expect fun popopxExportEditedVideo(
  sourceUri: URI,
  plan: PopopxVideoEditPlan,
  durationMs: Long,
): URI?

/**
 * Builds a metadata-free copy of an image while preserving the received bytes when the container
 * can be scrubbed losslessly (JPEG marker strip, PNG/WebP/GIF chunk strip), or re-encoding pixels
 * for a format the container walker does not know (for example HEIC). Used by the Full Image path.
 */
expect fun popopxSanitizeImageFile(sourceUri: URI): File?

/**
 * Builds a metadata-free copy of a video in a private temp file (new MediaMuxer / transcode; the
 * source container metadata is never copied). Used by the Full Image and ordinary fallback paths.
 */
expect fun popopxSanitizeVideoFile(sourceUri: URI, durationMs: Long): File?

/**
 * Channel-video pre-publish gate: hardware-transcodes into the chosen bitrate/resolution preset
 * (30 fps, fixed 2-second GOP) with a fresh muxer and scrubs any residual EXIF/GPS/identity boxes.
 */
expect fun popopxPrepareChannelVideoForPublish(
  sourceUri: URI,
  preset: PopopxQualityPreset,
  preferHevc: Boolean = false,
): File?
