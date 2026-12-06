package chat.popopx.common.views.chat

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import chat.popopx.common.helpers.toURI
import chat.popopx.common.location.PopopxLocationPayload
import chat.popopx.common.platform.*
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.me.showPopopxProfileQRCodeSheet
import chat.popopx.res.*
import java.net.URI

@Composable
actual fun AttachmentSelection(
  composeState: MutableState<ComposeState>,
  attachmentOption: MutableState<AttachmentOption?>,
  processPickedFile: (URI?, String?) -> Unit,
  processPickedMedia: (List<URI>, String?) -> Unit,
  sendMsgEnabled: Boolean,
  filesProhibited: Boolean,
  filesProhibitedMessage: String?,
  sendLocation: (PopopxLocationPayload) -> Unit,
) {
  val cameraLauncher = rememberCameraLauncher { uri: Uri? ->
    if (uri != null) {
      val imagePreview = resizeImageFileToStrSize(uri.toURI(), maxDataSize = 14000)
        ?: getBitmapFromUri(uri.toURI())?.let { resizeImageToStrSize(it, maxDataSize = 14000) }
      if (imagePreview != null) {
        composeState.value = composeState.value.copy(preview = ComposePreview.MediaPreview(listOf(imagePreview), listOf(UploadContent.SimpleImage(uri.toURI()))))
      }
    }
  }
  val cameraPermissionLauncher = rememberPermissionLauncher { isGranted: Boolean ->
    if (isGranted) {
      cameraLauncher.launchWithFallback()
    } else {
      showToast(generalGetString(MR.strings.toast_permission_denied))
    }
  }
  val galleryImageLauncher = rememberLauncherForActivityResult(contract = PickMultipleImagesFromGallery()) { processPickedMedia(it.map { it.toURI() }, null) }
  val galleryImageLauncherFallback = rememberGetMultipleContentsLauncher { processPickedMedia(it.map { it.toURI() }, null) }
  val galleryVideoLauncher = rememberLauncherForActivityResult(contract = PickMultipleVideosFromGallery()) { processPickedMedia(it.map { it.toURI() }, null) }
  val galleryVideoLauncherFallback = rememberGetMultipleContentsLauncher { processPickedMedia(it.map { it.toURI() }, null) }
  val filesLauncher = rememberGetContentLauncher { processPickedFile(it?.toURI(), null) }
  var showLocationSheet by remember { mutableStateOf(false) }
  LaunchedEffect(attachmentOption.value) {
    when (attachmentOption.value) {
      // The media cells share iOS's gate (`popopxPlusAction(.photo/.camera/.file)`): a chat that
      // prohibits files says so, a draft mid-flight or a chat that cannot send is refused silently,
      // and only the clear path opens a picker.
      AttachmentOption.CameraPhoto -> {
        when {
          filesProhibited -> AlertManager.shared.showAlertMsg(
            title = generalGetString(MR.strings.files_and_media_prohibited),
            text = filesProhibitedMessage,
          )
          !composeState.value.attachmentDisabled && sendMsgEnabled -> {
            when (PackageManager.PERMISSION_GRANTED) {
              ContextCompat.checkSelfPermission(androidAppContext, Manifest.permission.CAMERA) -> {
                cameraLauncher.launchWithFallback()
              }
              else -> {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
              }
            }
          }
        }
        attachmentOption.value = null
      }
      AttachmentOption.GalleryImage -> {
        when {
          filesProhibited -> AlertManager.shared.showAlertMsg(
            title = generalGetString(MR.strings.files_and_media_prohibited),
            text = filesProhibitedMessage,
          )
          !composeState.value.attachmentDisabled && sendMsgEnabled -> {
            try {
              galleryImageLauncher.launch(0)
            } catch (e: ActivityNotFoundException) {
              galleryImageLauncherFallback.launch("image/*")
            }
          }
        }
        attachmentOption.value = null
      }
      AttachmentOption.GalleryVideo -> {
        when {
          filesProhibited -> AlertManager.shared.showAlertMsg(
            title = generalGetString(MR.strings.files_and_media_prohibited),
            text = filesProhibitedMessage,
          )
          !composeState.value.attachmentDisabled && sendMsgEnabled -> {
            try {
              galleryVideoLauncher.launch(0)
            } catch (e: ActivityNotFoundException) {
              galleryVideoLauncherFallback.launch("video/*")
            }
          }
        }
        attachmentOption.value = null
      }
      AttachmentOption.File -> {
        when {
          filesProhibited -> AlertManager.shared.showAlertMsg(
            title = generalGetString(MR.strings.files_and_media_prohibited),
            text = filesProhibitedMessage,
          )
          !composeState.value.attachmentDisabled && sendMsgEnabled -> filesLauncher.launch("*/*")
        }
        attachmentOption.value = null
      }
      // iOS's order (`popopxStartLocationSend`): a draft mid-flight is refused first, then a chat
      // that cannot send, and only then the sheet opens. The sheet takes typed coordinates (this
      // tree carries no osmdroid canvas) and sends the same `popopx://loc` payload.
      AttachmentOption.Location -> {
        when {
          composeState.value.attachmentDisabled -> AlertManager.shared.showAlertMsg(
            title = generalGetString(MR.strings.location_send_blocked_title),
            text = generalGetString(MR.strings.location_send_blocked_message),
          )
          !sendMsgEnabled -> AlertManager.shared.showAlertMsg(
            title = generalGetString(MR.strings.chat_not_ready_title),
            text = generalGetString(MR.strings.chat_not_ready_send_msg),
          )
          else -> showLocationSheet = true
        }
        attachmentOption.value = null
      }
      // iOS `popopxPlusAction(.profile)`: the same two gates, then the profile card. The card this
      // tree ships is the mint-on-open invite sheet; the saved-profile auto-sender behind iOS's
      // cell has no twin here.
      AttachmentOption.PersonalProfile -> {
        when {
          composeState.value.attachmentDisabled -> AlertManager.shared.showAlertMsg(
            title = generalGetString(MR.strings.profile_send_blocked_title),
            text = generalGetString(MR.strings.profile_send_blocked_message),
          )
          !sendMsgEnabled -> AlertManager.shared.showAlertMsg(
            title = generalGetString(MR.strings.chat_not_ready_title),
            text = generalGetString(MR.strings.chat_not_ready_send_msg),
          )
          else -> showPopopxProfileQRCodeSheet()
        }
        attachmentOption.value = null
      }
      // Consumed by the shared chat view: the schedule composer, the red-packet sheet, the gift-card
      // sheets and the secure arm switch clear their own selection.
      AttachmentOption.Schedule,
      AttachmentOption.RedPacket,
      AttachmentOption.Secure,
      AttachmentOption.GiftCard,
      AttachmentOption.CreditsGiftCard -> return@LaunchedEffect
      else -> {}
    }
    attachmentOption.value = null
  }
  if (showLocationSheet) {
    PopopxManualLocationSheet(
      onDismiss = { showLocationSheet = false },
      onSend = { payload ->
        showLocationSheet = false
        sendLocation(payload)
      },
    )
  }
}
