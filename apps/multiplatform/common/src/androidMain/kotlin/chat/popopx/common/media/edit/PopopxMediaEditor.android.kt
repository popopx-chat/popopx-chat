package chat.popopx.common.media.edit

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.media.ExifInterface
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import chat.popopx.common.helpers.toUri
import chat.popopx.common.media.PopopxMetadataSanitizer
import chat.popopx.common.media.PopopxMp4MetadataSanitizer
import chat.popopx.common.media.PopopxVideoProfile
import chat.popopx.common.media.PopopxVideoSourceInfo
import chat.popopx.common.media.popopxProbeVideoInfo
import chat.popopx.common.media.popopxTranscodeVideo
import chat.popopx.common.media.popopxVideoProfile
import chat.popopx.common.media.pipeline.PopopxAudioCodec
import chat.popopx.common.media.pipeline.PopopxQualityPreset
import chat.popopx.common.media.pipeline.PopopxVideoCodec
import chat.popopx.common.platform.androidAppContext
import chat.popopx.common.platform.Log
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import kotlin.math.max
import kotlin.math.roundToInt

// Android implementations for the pre-send editor and the metadata gate.
//
// Images are decoded through ImageDecoder (API 28+, EXIF orientation applied by the decoder) or
// BitmapFactory + ExifInterface below it, rendered into a brand-new bitmap, then encoded into a
// fresh file. JPEG/PNG/WebP/GIF Full Image copies go through the structural sanitizer so they keep
// their original bytes except for dropped metadata segments; formats the sanitizer cannot walk
// (HEIC, for example) are re-encoded from pixels. The closed loop is therefore: every file that
// leaves this layer is either re-encoded or container-scrubbed.
//
// Video remuxes with a fresh MediaMuxer (no source metadata box is ever copied), trims by sync
// keyframe alignment for video and sample timestamp for audio, then scrubs the muxer-written
// creation times and device metadata box in place. If remuxing is unavailable, an untrimmed/unmuted
// clip falls back to the existing transcode engine; a trimmed mute cannot be expressed through that
// path and reports failure instead of silently sending the original.

actual fun popopxSanitizeImageFile(sourceUri: URI): File? {
  val bytes = readUriBytes(sourceUri)
  if (bytes != null) {
    if (PopopxMetadataSanitizer.isJpeg(bytes)) {
      val orientation = runCatching {
        ExifInterface(ByteArrayInputStream(bytes))
          .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
      }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
      if (orientation != ExifInterface.ORIENTATION_NORMAL && orientation != ExifInterface.ORIENTATION_UNDEFINED) {
        // Dropping EXIF without baking its orientation would turn the picture sideways.
        val bitmap = decodeOrientedBitmap(sourceUri, maxDimension = 4096) ?: return null
        return try {
          encodeBitmapToFile(bitmap, preferPng = false, prefix = "clean")
        } finally {
          bitmap.recycle()
        }
      }
      return writeSanitizedCopy(bytes, "jpg")
    }
    if (PopopxMetadataSanitizer.isPng(bytes)) return writeSanitizedCopy(bytes, "png")
    if (PopopxMetadataSanitizer.isWebp(bytes)) return writeSanitizedCopy(bytes, "webp")
    if (PopopxMetadataSanitizer.isGif(bytes)) return writeSanitizedCopy(bytes, "gif")
  }
  val bitmap = decodeOrientedBitmap(sourceUri, maxDimension = 4096) ?: return null
  return try {
    encodeBitmapToFile(bitmap, preferPng = false, prefix = "clean")
  } finally {
    bitmap.recycle()
  }
}

private fun writeSanitizedCopy(source: ByteArray, extension: String): File? {
  val clean = PopopxMetadataSanitizer.sanitize(source)
  val file = popopxNewMediaEditTempFile("clean", extension)
  return try {
    file.writeBytes(clean)
    if (file.length() > 0L) file else { file.delete(); null }
  } catch (e: Exception) {
    file.delete()
    null
  }
}

actual fun popopxSanitizeVideoFile(sourceUri: URI, durationMs: Long): File? {
  val destination = popopxNewMediaEditTempFile("clean", "mp4")
  if (remuxVideo(sourceUri, destination, PopopxVideoEditPlan(), durationMs)) {
    if (PopopxMp4MetadataSanitizer.sanitizeFile(destination)) return destination
    destination.delete()
    return null
  }
  destination.delete()
  // Fallback: transcode through the existing engine (also writes a fresh muxer with no source
  // container metadata). Only feasible when the source can be staged as a file.
  val staged = stageSourceFile(sourceUri, "stage", "mp4") ?: return null
  return try {
    val info = popopxProbeVideoInfo(staged) ?: return null
    val profile = popopxVideoProfile(info) ?: return null
    val out = popopxNewMediaEditTempFile("clean", "mp4")
    val failure = popopxTranscodeVideo(staged, out, profile)
    if (failure == null && out.length() > 0L && PopopxMp4MetadataSanitizer.sanitizeFile(out)) {
      out
    } else {
      out.delete()
      null
    }
  } catch (e: Exception) {
    null
  } finally {
    staged.delete()
  }
}

actual fun popopxPrepareChannelVideoForPublish(
  sourceUri: URI,
  preset: PopopxQualityPreset,
  preferHevc: Boolean,
): File? {
  val staged = stageSourceFile(sourceUri, "publish_stage", "mp4") ?: run {
    Log.w("POPOPX_LIVE", "channel_publish_stage_failed")
    return null
  }
  return try {
    val info = popopxProbeVideoInfo(staged) ?: run {
      Log.w("POPOPX_LIVE", "channel_publish_probe_failed")
      return null
    }
    val baseProfile = preset.profileFor(info) ?: run {
      Log.w("POPOPX_LIVE", "channel_publish_profile_failed size=${info.width}x${info.height}")
      return null
    }
    val videoMime = if (preferHevc) PopopxVideoCodec.HEVC.mimeType else PopopxVideoCodec.H264.mimeType
    val profile = PopopxVideoProfile(
      width = baseProfile.width,
      height = baseProfile.height,
      bitrateBps = baseProfile.bitrateBps,
      keyframeInterval = baseProfile.keyframeInterval,
      rotationDegrees = baseProfile.rotationDegrees,
      maximumDurationMs = baseProfile.maximumDurationMs,
      frameRate = baseProfile.frameRate,
      gopSeconds = baseProfile.gopSeconds,
      videoCodecMime = videoMime,
    )
    val out = popopxNewMediaEditTempFile("publish", "mp4")
    val failure = popopxTranscodeVideo(staged, out, profile)
    if (failure == null && out.length() > 0L && PopopxMp4MetadataSanitizer.sanitizeFile(out)) {
      Log.w("POPOPX_LIVE", "channel_publish_transcoded bytes=${out.length()} preset=${preset.wireValue}")
      out
    } else {
      Log.w("POPOPX_LIVE", "channel_publish_transcode_failed reason=${failure?.name ?: "sanitize"} fallback=remux")
      out.delete()
      runCatching { popopxSanitizeVideoFile(sourceUri, 0L) }.getOrNull().also {
        Log.w("POPOPX_LIVE", "channel_publish_fallback result=${if (it != null) "ok" else "failed"}")
      }
    }
  } catch (e: Exception) {
    Log.w("POPOPX_LIVE", "channel_publish_error reason=${e::class.simpleName}")
    runCatching { popopxSanitizeVideoFile(sourceUri, 0L) }.getOrNull()
  } finally {
    staged.delete()
  }
}

actual fun popopxExportEditedImage(
  sourceUri: URI,
  plan: PopopxImageEditPlan,
  maxDimension: Int,
): URI? {
  val sourceBytes = readUriBytes(sourceUri)
  val preferPng = sourceBytes?.let {
    PopopxMetadataSanitizer.isPng(it) || PopopxMetadataSanitizer.isWebp(it) || PopopxMetadataSanitizer.isGif(it)
  } ?: false
  val base = decodeOrientedBitmap(sourceUri, maxDimension = max(maxDimension * 2, 2048)) ?: return null
  var rotated: Bitmap? = null
  var output: Bitmap? = null
  return try {
    rotated = rotateBitmap(base, PopopxEditGeometry.normalizeQuarterTurns(plan.rotationQuarterTurns))
    val composition = resolveImageComposition(plan, rotated.width, rotated.height, maxDimension)
    val outWidth = composition.outputWidth
    val outHeight = composition.outputHeight
    if (outWidth <= 0 || outHeight <= 0) return null
    val canvasBitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
    output = canvasBitmap
    val canvas = Canvas(canvasBitmap)
    canvas.drawColor(if (preferPng) Color.TRANSPARENT else Color.WHITE)
    val sourceRect = Rect(
      composition.cropPixels.x,
      composition.cropPixels.y,
      composition.cropPixels.right,
      composition.cropPixels.bottom,
    )
    canvas.drawBitmap(
      rotated,
      sourceRect,
      RectF(0f, 0f, outWidth.toFloat(), outHeight.toFloat()),
      Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG),
    )

    val eraseLayers = composition.layers.filterIsInstance<PopopxResolvedLayer.Erase>()
    val mosaicLayers = composition.layers.filterIsInstance<PopopxResolvedLayer.Mosaic>()
    if (eraseLayers.isNotEmpty() || mosaicLayers.isNotEmpty()) {
      val pixels = IntArray(outWidth * outHeight)
      canvasBitmap.getPixels(pixels, 0, outWidth, 0, 0, outWidth, outHeight)
      var updated = pixels
      if (eraseLayers.isNotEmpty()) {
        updated = PopopxEraseRenderer.apply(updated, outWidth, outHeight, eraseLayers.map { it.stroke })
      }
      if (mosaicLayers.isNotEmpty()) {
        updated = PopopxMosaicRenderer.apply(updated, outWidth, outHeight, mosaicLayers.map { it.stroke })
      }
      canvasBitmap.setPixels(updated, 0, outWidth, 0, 0, outWidth, outHeight)
    }

    composition.layers.forEach { layer ->
      when (layer) {
        is PopopxResolvedLayer.Erase -> Unit
        is PopopxResolvedLayer.Mosaic -> Unit
        is PopopxResolvedLayer.Doodle -> drawDoodle(canvas, layer)
        is PopopxResolvedLayer.Text -> drawTextAnnotation(canvas, layer)
      }
    }

    val file = popopxNewMediaEditTempFile("edit", if (preferPng) "png" else "jpg")
    val format = if (preferPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
    val quality = if (preferPng) 100 else 92
    var written = false
    try {
      FileOutputStream(file).use { stream ->
        written = canvasBitmap.compress(format, quality, stream)
        stream.flush()
      }
    } catch (e: Exception) {
      written = false
    }
    if (!written || file.length() <= 0L) {
      file.delete()
      return null
    }
    // Belt-and-braces: even a fresh encoder stream is walked once more in case a device writes
    // an auxiliary identity segment.
    PopopxMetadataSanitizer.sanitizeFile(file)
    return if (file.length() > 0L) file.toURI() else { file.delete(); null }
  } catch (e: Exception) {
    null
  } finally {
    runCatching { output?.recycle() }
    if (rotated != null && rotated !== base) runCatching { rotated.recycle() }
    runCatching { base.recycle() }
  }
}

actual fun popopxExportEditedVideo(
  sourceUri: URI,
  plan: PopopxVideoEditPlan,
  durationMs: Long,
): URI? {
  val normalized = plan.normalized()
  val destination = popopxNewMediaEditTempFile("edit", "mp4")
  if (remuxVideo(sourceUri, destination, normalized, durationMs)) {
    if (PopopxMp4MetadataSanitizer.sanitizeFile(destination)) return destination.toURI()
    destination.delete()
    return null
  }
  destination.delete()

  // Transcode fallback: expressible only when there is no start-trim and no muting, because the
  // engine trims only from the tail and copies an audio track whenever one exists.
  if (normalized.muted) return null
  val staged = stageSourceFile(sourceUri, "stage", "mp4") ?: return null
  return try {
    val info = popopxProbeVideoInfo(staged) ?: return null
    val sourceDurationMs = info.durationMs?.takeIf { it > 0L } ?: durationMs.coerceAtLeast(0L)
    val trimRange = normalized.trimRangeMs(sourceDurationMs)
    val startMs = trimRange.startMs
    if (startMs > 0L) return null
    if (sourceDurationMs <= 0L && (normalized.trimStartFraction > 0f || normalized.trimEndFraction < 1f)) return null
    val endMs = trimRange.endMs
    val combinedRotation = combineRotation(info.rotationDegrees, normalized.rotationQuarterTurns)
    val profile = popopxVideoProfile(info)?.let {
      PopopxVideoProfile(
        width = it.width,
        height = it.height,
        bitrateBps = it.bitrateBps,
        keyframeInterval = it.keyframeInterval,
        rotationDegrees = combinedRotation,
        maximumDurationMs = if (endMs > 0L) endMs else it.maximumDurationMs,
      )
    } ?: return null
    val out = popopxNewMediaEditTempFile("edit", "mp4")
    val failure = popopxTranscodeVideo(staged, out, profile)
    if (failure == null && out.length() > 0L && PopopxMp4MetadataSanitizer.sanitizeFile(out)) {
      out.toURI()
    } else {
      out.delete()
      null
    }
  } catch (e: Exception) {
    null
  } finally {
    staged.delete()
  }
}

private fun combineRotation(sourceDegrees: Int, quarterTurns: Int): Int =
  (((sourceDegrees % 360) + 360) % 360 + PopopxEditGeometry.normalizeQuarterTurns(quarterTurns) * 90) % 360

private fun readUriBytes(uri: URI): ByteArray? {
  return runCatching {
    if (uri.scheme == "file") File(uri).readBytes()
    else androidAppContext.contentResolver.openInputStream(uri.toUri())?.use { it.readBytes() }
  }.getOrNull()
}

private fun stageSourceFile(uri: URI, prefix: String, extension: String): File? {
  val file = popopxNewMediaEditTempFile(prefix, extension)
  return try {
    if (uri.scheme == "file") {
      File(uri).copyTo(file, overwrite = true)
    } else {
      val input = androidAppContext.contentResolver.openInputStream(uri.toUri()) ?: run {
        file.delete()
        return null
      }
      input.use { source -> file.outputStream().use { source.copyTo(it) } }
    }
    if (file.length() > 0L) file else { file.delete(); null }
  } catch (e: Exception) {
    file.delete()
    null
  }
}

private fun decodeOrientedBitmap(uri: URI, maxDimension: Int): Bitmap? {
  val safeMax = maxDimension.coerceAtLeast(64)
  if (Build.VERSION.SDK_INT >= 28) {
    return runCatching {
      val source = ImageDecoder.createSource(androidAppContext.contentResolver, uri.toUri())
      ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val width = info.size.width
        val height = info.size.height
        val longEdge = max(width, height)
        if (longEdge > safeMax && longEdge > 0) {
          val scale = safeMax.toFloat() / longEdge
          decoder.setTargetSize(
            max(1, (width * scale).roundToInt()),
            max(1, (height * scale).roundToInt()),
          )
        }
      }
    }.getOrNull()
  }
  val bytes = readUriBytes(uri) ?: return null
  val decoded = runCatching {
    BitmapFactory.decodeByteArray(
      bytes,
      0,
      bytes.size,
      BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 },
    )
  }.getOrNull() ?: return null
  val orientation = runCatching {
    ExifInterface(ByteArrayInputStream(bytes))
      .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
  }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
  val oriented = applyLegacyOrientation(decoded, orientation)
  val longEdge = max(oriented.width, oriented.height)
  if (longEdge > safeMax && longEdge > 0) {
    val scale = safeMax.toFloat() / longEdge
    val scaled = Bitmap.createScaledBitmap(
      oriented,
      max(1, (oriented.width * scale).roundToInt()),
      max(1, (oriented.height * scale).roundToInt()),
      true,
    )
    if (scaled !== oriented) oriented.recycle()
    return scaled
  }
  return oriented
}

private fun applyLegacyOrientation(source: Bitmap, orientation: Int): Bitmap {
  val matrix = Matrix()
  when (orientation) {
    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
    ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
    ExifInterface.ORIENTATION_FLIP_VERTICAL -> { matrix.postScale(-1f, 1f); matrix.postRotate(180f) }
    ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postScale(-1f, 1f); matrix.postRotate(270f) }
    ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
    ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postScale(-1f, 1f); matrix.postRotate(90f) }
    ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
    else -> return source
  }
  return try {
    val transformed = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    if (transformed !== source) source.recycle()
    transformed
  } catch (e: Exception) {
    source
  }
}

private fun rotateBitmap(source: Bitmap, quarterTurns: Int): Bitmap {
  val turns = PopopxEditGeometry.normalizeQuarterTurns(quarterTurns)
  if (turns == 0) return source
  val matrix = Matrix().apply { postRotate(90f * turns) }
  return try {
    Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
  } catch (e: Exception) {
    source
  }
}

private fun encodeBitmapToFile(bitmap: Bitmap, preferPng: Boolean, prefix: String): File? {
  val file = popopxNewMediaEditTempFile(prefix, if (preferPng) "png" else "jpg")
  var written = false
  try {
    FileOutputStream(file).use { stream ->
      written = bitmap.compress(
        if (preferPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG,
        if (preferPng) 100 else 92,
        stream,
      )
      stream.flush()
    }
  } catch (e: Exception) {
    written = false
  }
  if (!written || file.length() <= 0L) {
    file.delete()
    return null
  }
  PopopxMetadataSanitizer.sanitizeFile(file)
  return if (file.length() > 0L) file else { file.delete(); null }
}

private fun drawDoodle(canvas: Canvas, layer: PopopxResolvedLayer.Doodle) {
  val points = layer.points
  if (points.isEmpty()) return
  val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    color = layer.colorArgb
    style = Paint.Style.STROKE
    strokeWidth = layer.strokeWidthPx
    strokeCap = Paint.Cap.ROUND
    strokeJoin = Paint.Join.ROUND
  }
  if (points.size == 1) {
    paint.style = Paint.Style.FILL
    canvas.drawCircle(points[0].x, points[0].y, layer.strokeWidthPx / 2f, paint)
    return
  }
  val path = Path()
  path.moveTo(points[0].x, points[0].y)
  if (points.size == 2) {
    path.lineTo(points[1].x, points[1].y)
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
      path.quadTo(control.x, control.y, end.x, end.y)
      index += 1
    }
  }
  canvas.drawPath(path, paint)
}

private fun drawTextAnnotation(canvas: Canvas, layer: PopopxResolvedLayer.Text) {
  val annotation = layer.annotation
  if (annotation.text.isEmpty()) return
  val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    textSize = layer.textSizePx
    color = annotation.foregroundArgb
    textAlign = Paint.Align.CENTER
    typeface = Typeface.DEFAULT_BOLD
  }
  val metrics = paint.fontMetrics
  val textHeight = metrics.descent - metrics.ascent
  val baseline = -(metrics.ascent + metrics.descent) / 2f
  val padding = layer.textSizePx * 0.25f
  val textWidth = paint.measureText(annotation.text)
  canvas.save()
  canvas.translate(layer.center.x, layer.center.y)
  canvas.rotate(annotation.rotationDegrees)
  annotation.backgroundArgb?.let { background ->
    val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = background
      style = Paint.Style.FILL
    }
    val halfWidth = textWidth / 2f + padding
    val halfHeight = textHeight / 2f + padding
    canvas.drawRoundRect(
      RectF(-halfWidth, -halfHeight, halfWidth, halfHeight),
      padding,
      padding,
      backgroundPaint,
    )
  }
  canvas.drawText(annotation.text, 0f, baseline, paint)
  canvas.restore()
}

private fun setExtractorSource(extractor: MediaExtractor, uri: URI) {
  if (uri.scheme == "file") {
    extractor.setDataSource(File(uri).absolutePath)
  } else {
    extractor.setDataSource(androidAppContext, uri.toUri(), null)
  }
}

private fun remuxVideo(
  sourceUri: URI,
  destination: File,
  plan: PopopxVideoEditPlan,
  durationMs: Long,
): Boolean {
  val videoExtractor = MediaExtractor()
  val audioExtractor = MediaExtractor()
  var muxer: MediaMuxer? = null
  var started = false
  var success = false
  return try {
    setExtractorSource(videoExtractor, sourceUri)
    val videoIndex = (0 until videoExtractor.trackCount).firstOrNull { index ->
      runCatching { videoExtractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) }
        .getOrNull()?.startsWith("video/") == true
    } ?: return false
    val videoFormat = videoExtractor.getTrackFormat(videoIndex)
    val normalized = plan.normalized()
    var audioIndex = -1
    var audioFormat: MediaFormat? = null
    if (!normalized.muted) {
      setExtractorSource(audioExtractor, sourceUri)
      audioIndex = (0 until audioExtractor.trackCount).firstOrNull { index ->
        runCatching { audioExtractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) }
          .getOrNull()?.startsWith("audio/") == true
      } ?: -1
      if (audioIndex >= 0) audioFormat = runCatching { audioExtractor.getTrackFormat(audioIndex) }.getOrNull()
    }
    val sourceRotation = if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
      runCatching { videoFormat.getInteger(MediaFormat.KEY_ROTATION) }.getOrDefault(0)
    } else 0
    val combinedRotation = combineRotation(sourceRotation, plan.rotationQuarterTurns)
    // The container's own track duration is exact; the caller's seconds-rounded hint is only a fallback.
    val formatDurationMs = runCatching { videoFormat.getLong(MediaFormat.KEY_DURATION) / 1_000L }.getOrNull() ?: 0L
    val knownDurationMs = formatDurationMs.takeIf { it > 0L } ?: durationMs.takeIf { it > 0L } ?: 0L
    if (knownDurationMs <= 0L) return false
    val trimRange = normalized.trimRangeMs(knownDurationMs)
    val trimStartUs = trimRange.startMs * 1_000L
    val trimEndUs = trimRange.endMs * 1_000L
    if (trimStartUs < 0L || trimEndUs <= trimStartUs || trimEndUs > knownDurationMs * 1_000L) return false

    muxer = MediaMuxer(destination.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    if (combinedRotation % 90 == 0) muxer.setOrientationHint(combinedRotation)
    val outVideoTrack = muxer.addTrack(videoFormat)
    var outAudioTrack = -1
    if (audioFormat != null) {
      val added = runCatching { muxer!!.addTrack(audioFormat) }.getOrNull()
      if (added != null) outAudioTrack = added
    }
    muxer.start()
    started = true

    videoExtractor.selectTrack(videoIndex)
    videoExtractor.seekTo(trimStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
    if (videoExtractor.sampleTime < 0L) {
      videoExtractor.seekTo(trimStartUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
    }
    val firstVideoTime = videoExtractor.sampleTime
    if (firstVideoTime < 0L) return false
    // The previous sync sample may sit before the requested start; every emitted timestamp is
    // rebased on this keyframe so the output never starts negative or runs backwards.
    val cutStartUs = firstVideoTime.coerceAtLeast(0L)
    if (cutStartUs >= trimEndUs) return false

    var nextVideoTimeUs = videoExtractor.sampleTime.takeIf { it >= 0L } ?: Long.MAX_VALUE
    var nextAudioTimeUs = Long.MAX_VALUE
    val audioEnabled = audioIndex >= 0 && audioFormat != null && outAudioTrack >= 0
    if (audioEnabled) {
      audioExtractor.selectTrack(audioIndex)
      audioExtractor.seekTo(cutStartUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
      while (true) {
        val time = audioExtractor.sampleTime
        if (time < 0L) break
        if (time >= cutStartUs) {
          nextAudioTimeUs = time
          break
        }
        if (!audioExtractor.advance()) break
      }
    }

    val videoBuffer = java.nio.ByteBuffer.allocateDirect(8 * 1024 * 1024)
    val audioBuffer = java.nio.ByteBuffer.allocateDirect(4 * 1024 * 1024)
    val info = MediaCodec.BufferInfo()
    var videoSamples = 0
    while (true) {
      val videoReady = nextVideoTimeUs != Long.MAX_VALUE && nextVideoTimeUs < trimEndUs
      val audioReady = audioEnabled && nextAudioTimeUs != Long.MAX_VALUE && nextAudioTimeUs < trimEndUs
      if (!videoReady && !audioReady) break
      if (videoReady && (!audioReady || nextVideoTimeUs <= nextAudioTimeUs)) {
        val size = videoExtractor.readSampleData(videoBuffer, 0)
        if (size < 0) {
          nextVideoTimeUs = Long.MAX_VALUE
        } else {
          videoBuffer.position(0)
          videoBuffer.limit(size)
          info.set(0, size, (nextVideoTimeUs - cutStartUs).coerceAtLeast(0L), videoExtractor.sampleFlags)
          muxer.writeSampleData(outVideoTrack, videoBuffer, info)
          videoSamples += 1
          nextVideoTimeUs = if (videoExtractor.advance()) {
            videoExtractor.sampleTime.takeIf { it >= 0L } ?: Long.MAX_VALUE
          } else Long.MAX_VALUE
        }
      } else {
        val sampleTime = nextAudioTimeUs
        val size = audioExtractor.readSampleData(audioBuffer, 0)
        if (size < 0) {
          nextAudioTimeUs = Long.MAX_VALUE
        } else {
          audioBuffer.position(0)
          audioBuffer.limit(size)
          info.set(0, size, (sampleTime - cutStartUs).coerceAtLeast(0L), audioExtractor.sampleFlags)
          muxer.writeSampleData(outAudioTrack, audioBuffer, info)
          nextAudioTimeUs = if (audioExtractor.advance()) {
            audioExtractor.sampleTime.takeIf { it >= 0L } ?: Long.MAX_VALUE
          } else Long.MAX_VALUE
        }
      }
    }
    if (videoSamples == 0) return false
    muxer.stop()
    started = false
    success = destination.length() > 0L
    success
  } catch (e: Exception) {
    false
  } finally {
    runCatching { if (started) muxer?.stop() }
    runCatching { muxer?.release() }
    runCatching { videoExtractor.release() }
    runCatching { audioExtractor.release() }
    if (!success) runCatching { destination.delete() }
  }
}
