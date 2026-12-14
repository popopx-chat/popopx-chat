package chat.popopx.common.profile

import chat.popopx.common.commerce.commerceNewUuid
import chat.popopx.common.media.PopopxMediaEngineError
import chat.popopx.common.media.popopxEncodeImage
import chat.popopx.common.media.popopxProbeVideoInfo
import chat.popopx.common.media.popopxProfileVideoProfile
import chat.popopx.common.media.popopxTranscodeVideo
import chat.popopx.common.platform.tmpDir
import java.io.File
import kotlin.math.roundToInt

// Importing a picked image or clip into the profile archive, ported from ProfileStorageManager.swift's
// importImage/importVideo. The budgets are the iOS ones (2 MiB / 15 MiB / 30 s) and the image ladder is walked
// coarsest-first so the first result under budget wins; the video is transcoded once at the 640-px box and cut
// at 30 seconds rather than re-tried at lower settings.

internal val POPOPX_PROFILE_IMAGE_PIXEL_LADDER = intArrayOf(2560, 1920, 1440, 1080, 800, 600)
internal val POPOPX_PROFILE_IMAGE_QUALITY_LADDER = intArrayOf(85, 70, 55, 40)

fun popopxProfileImportImage(
  store: PopopxProfileStore,
  source: File,
  profileId: String,
): PopopxProfileMedia {
  if (!store.isSafeIdentifier(profileId)) {
    throw PopopxProfileMediaException(PopopxProfileMediaError.RejectedIdentifier)
  }
  if (!source.isFile || !source.canRead() || source.length() <= 0L) {
    throw PopopxProfileMediaException(PopopxProfileMediaError.UndecodableImage)
  }
  var lastBytes = 0
  var encodedAnything = false
  for (side in POPOPX_PROFILE_IMAGE_PIXEL_LADDER) {
    for (quality in POPOPX_PROFILE_IMAGE_QUALITY_LADDER) {
      val scratch = File(tmpDir, "popopx-profile-${commerceNewUuid()}.jpg")
      val failure = try {
        popopxEncodeImage(source, scratch, side, quality)
      } catch (e: Exception) {
        PopopxMediaEngineError.IMAGE_ENCODE_FAILED
      }
      if (failure != null) {
        scratch.delete()
        continue
      }
      encodedAnything = true
      lastBytes = scratch.length().toInt()
      if (lastBytes in 1..PopopxProfileLimits.MAXIMUM_IMAGE_BYTES) {
        val mediaId = commerceNewUuid()
        return store.adoptMedia(profileId, mediaId, PopopxProfileMediaKind.IMAGE, scratch, lastBytes, null)
      }
      scratch.delete()
    }
  }
  throw PopopxProfileMediaException(
    if (encodedAnything) PopopxProfileMediaError.OversizedImage(lastBytes)
    else PopopxProfileMediaError.UndecodableImage
  )
}

fun popopxProfileImportVideo(
  store: PopopxProfileStore,
  source: File,
  profileId: String,
): PopopxProfileMedia {
  if (!store.isSafeIdentifier(profileId)) {
    throw PopopxProfileMediaException(PopopxProfileMediaError.RejectedIdentifier)
  }
  val info = popopxProbeVideoInfo(source)
    ?: throw PopopxProfileMediaException(PopopxProfileMediaError.UndecodableVideo)
  val maximumDurationMs = PopopxProfileLimits.MAXIMUM_VIDEO_SECONDS * 1_000L
  val profile = popopxProfileVideoProfile(info, maximumDurationMs)
    ?: throw PopopxProfileMediaException(PopopxProfileMediaError.ExportFailed("size"))
  val scratch = File(tmpDir, "popopx-profile-${commerceNewUuid()}.mp4")
  val failure = try {
    popopxTranscodeVideo(source, scratch, profile)
  } catch (e: Exception) {
    PopopxMediaEngineError.VIDEO_EXPORT_FAILED
  }
  if (failure != null) {
    scratch.delete()
    throw PopopxProfileMediaException(PopopxProfileMediaError.ExportFailed(failure.name))
  }
  val bytes = scratch.length().toInt()
  if (bytes <= 0) {
    scratch.delete()
    throw PopopxProfileMediaException(PopopxProfileMediaError.ExportFailed("empty"))
  }
  if (bytes > PopopxProfileLimits.MAXIMUM_VIDEO_BYTES) {
    scratch.delete()
    throw PopopxProfileMediaException(PopopxProfileMediaError.OversizedVideo(bytes))
  }
  // The source duration decides the reported length; when its container withheld it, the cut output is probed.
  val durationMs = info.durationMs?.takeIf { it > 0L } ?: popopxProbeVideoInfo(scratch)?.durationMs
  if (durationMs == null || durationMs <= 0L) {
    scratch.delete()
    throw PopopxProfileMediaException(PopopxProfileMediaError.UndecodableVideo)
  }
  val durationSeconds = (minOf(durationMs, maximumDurationMs) / 1_000.0).roundToInt().coerceAtLeast(1)
  val mediaId = commerceNewUuid()
  return store.adoptMedia(profileId, mediaId, PopopxProfileMediaKind.VIDEO, scratch, bytes, durationSeconds)
}
