package chat.popopx.common.views.helpers

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged

sealed class AttachmentOption {
  object CameraPhoto: AttachmentOption()
  object GalleryImage: AttachmentOption()
  object GalleryVideo: AttachmentOption()
  object File: AttachmentOption()
  // Consumed by the chat view itself, not by the platform pickers: it opens the schedule composer
  // (iOS `PopopxPlusAction.schedule`).
  object Schedule: AttachmentOption()
  // Consumed by the chat view itself: it opens the red-packet sheet, which mints and sends the card
  // (iOS `PopopxPlusAction.redPacket` → `PopopxSendRedPacketSheet`).
  object RedPacket: AttachmentOption()
}

/**
 * The "+" panel. iOS draws it as a WeChat-style function panel under the composer
 * (`PopopxInputBar.plusPanel`): a grid of cells, the burn-after-reading switch with its duration
 * chips, and one footnote. Android mounts the same content in its bottom sheet.
 *
 * [burnSeconds] is the composer's one burn value (the toolbar key reads it too); null means the
 * host does not own one (desktop). [directChat] is the iOS `plusActions` filter: the red packet and
 * the schedule cells exist only where their receipts have a single destination.
 */
@Composable
fun ChooseAttachmentView(
  attachmentOption: MutableState<AttachmentOption?>,
  hide: () -> Unit,
  burnSeconds: MutableState<Int?>? = null,
  directChat: Boolean = false,
) {
  Box(
    modifier = Modifier
      .fillMaxWidth()
      .navigationBarsPadding()
      .imePadding()
      .wrapContentHeight()
      .onFocusChanged { focusState ->
        if (!focusState.hasFocus) hide()
      }
  ) {
    ChooseAttachmentButtons(attachmentOption, hide, burnSeconds, directChat)
  }
}

@Composable
expect fun ChooseAttachmentButtons(
  attachmentOption: MutableState<AttachmentOption?>,
  hide: () -> Unit,
  burnSeconds: MutableState<Int?>?,
  directChat: Boolean,
)
