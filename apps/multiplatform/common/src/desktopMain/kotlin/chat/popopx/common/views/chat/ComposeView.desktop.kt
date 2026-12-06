package chat.popopx.common.views.chat

import androidx.compose.runtime.*
import chat.popopx.common.location.PopopxLocationPayload
import chat.popopx.common.platform.*
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.me.showPopopxProfileQRCodeSheet
import chat.popopx.res.*
import java.io.File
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
  val imageLauncher = rememberFileChooserMultipleLauncher {
    processPickedMedia(it, null)
  }
  val videoLauncher = rememberFileChooserMultipleLauncher {
    processPickedMedia(it, null)
  }
  val filesLauncher = rememberFileChooserLauncher(true) {
    if (it != null) processPickedFile(it, null)
  }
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
            // The camera lives behind the MediaHelper process (AVFoundation is not callable from the
            // JVM); a successful capture joins the same picked-file pipeline as the gallery.
            val dir = File(System.getProperty("java.io.tmpdir"), "popopx-camera")
            val target = File(dir, "photo-${System.currentTimeMillis()}.jpg")
            val failure = PopopxDesktopMedia.capturePhoto(target)
            if (failure == null) {
              processPickedFile(target.toURI(), null)
            } else {
              AlertManager.shared.showAlertMsg(
                title = generalGetString(MR.strings.camera_not_available),
                text = failure,
              )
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
          !composeState.value.attachmentDisabled && sendMsgEnabled -> imageLauncher.launch("image/*")
        }
        attachmentOption.value = null
      }
      AttachmentOption.GalleryVideo -> {
        when {
          filesProhibited -> AlertManager.shared.showAlertMsg(
            title = generalGetString(MR.strings.files_and_media_prohibited),
            text = filesProhibitedMessage,
          )
          !composeState.value.attachmentDisabled && sendMsgEnabled -> videoLauncher.launch("video/*")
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
      // that cannot send, and only then the sheet opens. The desktop sheet takes typed coordinates
      // (no map canvas in this build) and sends the same `popopx://loc` payload the map would.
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
      // build ships is the mint-on-open invite sheet (the one-time address QR); the saved-profile
      // auto-sender behind iOS's cell has no JVM twin.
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
      // No platform picker exists for these: the shared chat view opens the schedule composer, the
      // red-packet sheet, the gift-card sheets and the secure arm switch itself, and is the only
      // place allowed to clear the selection, so both effects cannot race.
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
