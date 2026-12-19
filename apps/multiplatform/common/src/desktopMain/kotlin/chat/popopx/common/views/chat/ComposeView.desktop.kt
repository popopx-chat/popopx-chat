package chat.popopx.common.views.chat

import androidx.compose.runtime.*
import chat.popopx.common.location.PopopxLocationPayload
import chat.popopx.common.platform.*
import chat.popopx.common.profile.PopopxProfilePayload
import chat.popopx.common.views.helpers.*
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
      AttachmentOption.CameraPhoto -> {}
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
      // The map sheet is an Android/iOS presentation; on desktop the cell is inert (iOS `#if os(iOS)`
      // around the picker sheet has no desktop twin in this port).
      AttachmentOption.Location -> {}
      else -> {}
    }
    attachmentOption.value = null
  }
}
