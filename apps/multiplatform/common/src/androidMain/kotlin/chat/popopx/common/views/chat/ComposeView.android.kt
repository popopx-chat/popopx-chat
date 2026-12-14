package chat.popopx.common.views.chat

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import chat.popopx.common.helpers.toURI
import chat.popopx.common.location.PopopxLocationPayload
import chat.popopx.common.platform.*
import chat.popopx.common.profile.PopopxProfilePayload
import chat.popopx.common.profile.PopopxProfileSendSheet
import chat.popopx.common.views.helpers.*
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
  sendProfile: (PopopxProfilePayload) -> Unit,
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
  val galleryMediaLauncher = rememberLauncherForActivityResult(contract = PickMultipleMediaFromGallery()) { processPickedMedia(it.map { it.toURI() }, null) }
  val galleryMediaLauncherFallback = rememberGetMultipleContentsLauncher { processPickedMedia(it.map { it.toURI() }, null) }
  val filesLauncher = rememberGetContentLauncher { processPickedFile(it?.toURI(), null) }
  var showLocationPicker by remember { mutableStateOf(false) }
  var showProfileSheet by remember { mutableStateOf(false) }
  LaunchedEffect(attachmentOption.value) {
    when (attachmentOption.value) {
      // The three media cells share iOS's gate (ComposeView.swift `popopxPlusAction(.photo/.camera/.file)`):
      // a chat that prohibits files reports it, a draft mid-flight or a chat that cannot send is
      // silently ignored, and only the clear path opens a picker.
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
              galleryMediaLauncher.launch(0)
            } catch (e: ActivityNotFoundException) {
              galleryMediaLauncherFallback.launch("image/*")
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
      // The location sheet's gate, in iOS's order (`popopxStartLocationSend`, ComposeView.swift:1880-1898):
      // a draft mid-flight is refused first, then a chat that cannot send, and only then the map opens.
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
          else -> showLocationPicker = true
        }
        attachmentOption.value = null
      }
      // iOS `popopxPlusAction(.profile)`: a draft mid-flight is refused first, then a chat that
      // cannot send; the clear path opens the send sheet, which loads the draft saved on this
      // device and lets this send change mode and reading window without touching that draft.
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
          else -> showProfileSheet = true
        }
        attachmentOption.value = null
      }
      else -> {}
    }
  }
  if (showLocationPicker) {
    Dialog(
      onDismissRequest = { showLocationPicker = false },
      properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
      // The system window behind the dialog keeps its own dim; lay the sheet against the bottom edge
      // so it reads as a sheet, not a centred box.
      Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        PopopxLocationPickerSheet(
          onDismiss = { showLocationPicker = false },
          onSend = { payload ->
            showLocationPicker = false
            sendLocation(payload)
          },
        )
      }
    }
  }
  if (showProfileSheet) {
    Dialog(
      onDismissRequest = { showProfileSheet = false },
      properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
      Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        PopopxProfileSendSheet(
          onDismiss = { showProfileSheet = false },
          onSend = { payload ->
            showProfileSheet = false
            sendProfile(payload)
          },
        )
      }
    }
  }
}
