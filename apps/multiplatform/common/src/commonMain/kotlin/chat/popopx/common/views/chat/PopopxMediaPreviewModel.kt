package chat.popopx.common.views.chat

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import chat.popopx.common.media.PopopxOutgoingMediaCache
import chat.popopx.common.media.edit.PopopxImageEditPlan
import chat.popopx.common.media.edit.PopopxVideoEditPlan
import chat.popopx.common.media.edit.popopxDeleteMediaEditTemp
import chat.popopx.common.platform.isAnimImage
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.isImage
import chat.popopx.common.platform.resizeImageFileToStrSize
import chat.popopx.common.platform.resizeImageToStrSize
import chat.popopx.common.model.LocalProfile
import chat.popopx.common.views.helpers.AlertManager
import chat.popopx.common.views.helpers.UploadContent
import chat.popopx.common.views.helpers.getBitmapFromUri
import chat.popopx.common.views.helpers.getBitmapFromVideo
import chat.popopx.common.views.helpers.getDrawableFromUri
import chat.popopx.common.views.helpers.getFileSize
import chat.popopx.common.views.helpers.showVideoDecodingException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI
import java.util.UUID

enum class PopopxStagedMediaKind { IMAGE, ANIMATED_IMAGE, VIDEO }

/** Media waiting in the full-screen preview dialog, shared by pickers, drag & drop and paste. */
internal val popopxPendingMediaPreview =
  mutableStateOf<Pair<List<PopopxStagedMedia>, String?>?>(null)

fun MutableState<ComposeState>.popopxOpenMediaPreview(uris: List<URI>, text: String?) {
  if (uris.isEmpty()) return
  val state = value
  val maxFileSize = state.maxFileSize
  val incognito = state.sendIncognito
  val senderProfile = chatModel.currentUser.value?.profile
  CoroutineScope(Dispatchers.IO).launch {
    val staged = popopxStagePickedMedia(uris, maxFileSize, incognito, senderProfile)
    if (staged.isNotEmpty()) {
      withContext(Dispatchers.Main) {
        val previous = popopxPendingMediaPreview.value
        popopxPendingMediaPreview.value = staged to text
        previous?.first?.let { old -> popopxCleanupStagedMedia(old) }
      }
    }
  }
}

/**
 * One picked attachment between the picker and the send queue. The original bytes stay untouched;
 * every edit lives in a disposable private temp file and [originalUri] is the only handle the
 * send pipeline needs when the user sends without editing.
 */
data class PopopxStagedMedia(
  val id: String,
  val originalUri: URI,
  val kind: PopopxStagedMediaKind,
  val originalPreview: String,
  val originalBytes: Long,
  val originalDurationMs: Long,
  val editedUri: URI? = null,
  val editedPreview: String? = null,
  val editedBytes: Long = 0L,
  val editedDurationMs: Long = 0L,
  val editedKind: PopopxStagedMediaKind? = null,
  val fullImage: Boolean = false,
  val isEdited: Boolean = false,
  val imagePlan: PopopxImageEditPlan? = null,
  val videoPlan: PopopxVideoEditPlan? = null,
  val videoLooping: Boolean = true,
  val videoRequiredPoints: Int = 0,
  val videoAccessPolicy: String = if (videoRequiredPoints > 0) "paid" else "public",
  val videoQualityPreset: String = "720p",
) {
  val currentKind: PopopxStagedMediaKind
    get() = if (isEdited) editedKind ?: kind else kind
  val currentUri: URI
    get() = if (isEdited && editedUri != null) editedUri else originalUri
  val currentPreview: String
    get() = if (isEdited && editedPreview != null) editedPreview else originalPreview
  val currentBytes: Long
    get() = if (isEdited) editedBytes else originalBytes
  val currentDurationMs: Long
    get() = if (isEdited) editedDurationMs else originalDurationMs

  fun currentUploadContent(): UploadContent = when (currentKind) {
    PopopxStagedMediaKind.IMAGE -> UploadContent.SimpleImage(currentUri, fullImage = fullImage, edited = isEdited)
    PopopxStagedMediaKind.ANIMATED_IMAGE -> UploadContent.AnimatedImage(currentUri, fullImage = fullImage, edited = isEdited)
    PopopxStagedMediaKind.VIDEO -> UploadContent.Video(currentUri, (currentDurationMs / 1000L).toInt(), fullImage = fullImage, edited = isEdited, isLooping = videoLooping, requiredPoints = videoRequiredPoints, accessPolicy = videoAccessPolicy, qualityPreset = videoQualityPreset)
  }

  fun withFullImage(value: Boolean): PopopxStagedMedia = copy(fullImage = value)

  fun withVideoPublishSettings(
    looping: Boolean,
    requiredPoints: Int,
    qualityPreset: String,
  ): PopopxStagedMedia {
    val points = requiredPoints.coerceAtLeast(0)
    return copy(
      videoLooping = looping,
      videoRequiredPoints = points,
      videoAccessPolicy = if (points > 0) "paid" else "public",
      videoQualityPreset = qualityPreset,
    )
  }

  fun withEditedImage(uri: URI, preview: String, bytes: Long, plan: PopopxImageEditPlan): PopopxStagedMedia {
    val previous = editedUri
    val kindOut = PopopxStagedMediaKind.IMAGE
    val updated = copy(
      editedUri = uri,
      editedPreview = preview,
      editedBytes = bytes,
      editedDurationMs = originalDurationMs,
      editedKind = kindOut,
      isEdited = true,
      imagePlan = plan,
    )
    if (previous != null && previous != uri) popopxDeleteMediaEditTemp(previous)
    return updated
  }

  fun withEditedVideo(uri: URI, preview: String, bytes: Long, durationMs: Long, plan: PopopxVideoEditPlan): PopopxStagedMedia {
    val previous = editedUri
    val updated = copy(
      editedUri = uri,
      editedPreview = preview,
      editedBytes = bytes,
      editedDurationMs = durationMs,
      editedKind = PopopxStagedMediaKind.VIDEO,
      isEdited = true,
      videoPlan = plan,
    )
    if (previous != null && previous != uri) popopxDeleteMediaEditTemp(previous)
    return updated
  }

  fun withRevertedEdit(): PopopxStagedMedia {
    popopxDeleteMediaEditTemp(editedUri)
    return copy(
      editedUri = null,
      editedPreview = null,
      editedBytes = 0L,
      editedDurationMs = 0L,
      editedKind = null,
      isEdited = false,
      imagePlan = null,
      videoPlan = null,
    )
  }
}

/** Releases private edit temp files owned by the preview flow. Never touches the picked original. */
fun popopxCleanupStagedMedia(items: Iterable<PopopxStagedMedia>, discardOriginalCache: Boolean = true) {
  items.forEach { item ->
    popopxDeleteMediaEditTemp(item.editedUri)
    if (discardOriginalCache) PopopxOutgoingMediaCache.discard(item.originalUri)
  }
}

private fun previewOfBitmap(bitmap: androidx.compose.ui.graphics.ImageBitmap?): String? =
  bitmap?.let { image -> runCatching { resizeImageToStrSize(image, maxDataSize = 14000) }.getOrNull() }

/**
 * Classifies picked media and builds lightweight previews without writing anything into the
 * composer. Accepted originals are warmed in [PopopxOutgoingMediaCache] exactly like the old
 * direct-to-queue path, so a send without edits still reuses the prepared engine result.
 */
suspend fun popopxStagePickedMedia(
  uris: List<URI>,
  maxFileSize: Long,
  incognito: Boolean,
  senderProfile: LocalProfile?,
): List<PopopxStagedMedia> {
  val staged = ArrayList<PopopxStagedMedia>()
  uris.forEach { uri ->
    var preview: String? = null
    var kind: PopopxStagedMediaKind? = null
    var durationMs = 0L
    when {
      isImage(uri) -> {
        val drawable = getDrawableFromUri(uri)
        fun bitmapPreview() = previewOfBitmap(getBitmapFromUri(uri, withAlertOnException = !AlertManager.shared.hasAlertsShown()))
        if (isAnimImage(uri, drawable)) {
          val fileSize = getFileSize(uri)
          if (fileSize != null && fileSize <= maxFileSize) {
            preview = bitmapPreview()
            kind = PopopxStagedMediaKind.ANIMATED_IMAGE
          } else {
            showLargeFileAlert(fileSize ?: 0, incognito, senderProfile)
          }
        } else {
          preview = runCatching { resizeImageFileToStrSize(uri, maxDataSize = 14000) }.getOrNull() ?: bitmapPreview()
          kind = PopopxStagedMediaKind.IMAGE
        }
      }
      else -> {
        val res = getBitmapFromVideo(uri, withAlertOnException = true)
        preview = previewOfBitmap(res.preview)
        durationMs = res.duration ?: 0L
        kind = PopopxStagedMediaKind.VIDEO
        if (preview == null && !AlertManager.shared.hasAlertsShown()) {
          showVideoDecodingException()
        }
      }
    }
    val acceptedKind = kind
    if (preview != null && acceptedKind != null) {
      val bytes = runCatching { getFileSize(uri) }.getOrNull() ?: 0L
      staged.add(
        PopopxStagedMedia(
          id = UUID.randomUUID().toString(),
          originalUri = uri,
          kind = acceptedKind,
          originalPreview = preview,
          originalBytes = bytes,
          originalDurationMs = durationMs,
        )
      )
    }
  }
  for (item in staged) {
    when (item.kind) {
      PopopxStagedMediaKind.IMAGE, PopopxStagedMediaKind.VIDEO ->
        PopopxOutgoingMediaCache.prepare(item.originalUri, maxFileSize)
      PopopxStagedMediaKind.ANIMATED_IMAGE -> {}
    }
  }
  return staged
}
