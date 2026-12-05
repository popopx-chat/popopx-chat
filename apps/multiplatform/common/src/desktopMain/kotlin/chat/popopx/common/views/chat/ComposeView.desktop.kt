package chat.popopx.common.views.chat

import androidx.compose.runtime.*
import chat.popopx.common.platform.*
import chat.popopx.common.views.helpers.*
import chat.popopx.res.*
import java.io.File
import java.net.URI

@Composable
actual fun AttachmentSelection(
  composeState: MutableState<ComposeState>,
  attachmentOption: MutableState<AttachmentOption?>,
  processPickedFile: (URI?, String?) -> Unit,
  processPickedMedia: (List<URI>, String?) -> Unit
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
  LaunchedEffect(attachmentOption.value) {
    when (attachmentOption.value) {
      AttachmentOption.CameraPhoto -> {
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
      AttachmentOption.GalleryImage -> {
        imageLauncher.launch("image/*")
      }
      AttachmentOption.GalleryVideo -> {
        videoLauncher.launch("video/*")
      }
      AttachmentOption.File -> {
        filesLauncher.launch("*/*")
      }
      // No platform picker exists for this one: the shared chat view opens the schedule composer
      // itself and is the only place allowed to clear the selection, so both effects cannot race.
      AttachmentOption.Schedule -> return@LaunchedEffect
      else -> {}
    }
    attachmentOption.value = null
  }
}
