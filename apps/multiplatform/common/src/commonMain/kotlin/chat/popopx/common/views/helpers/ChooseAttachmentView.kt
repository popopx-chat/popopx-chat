package chat.popopx.common.views.helpers

import androidx.compose.foundation.layout.*
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.unit.dp
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.chat.PopopxSecureRouteRefusal
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource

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
  // The top-secret tier is an arm switch, not a one-shot action: tapping the cell toggles the tier and
  // leaves the panel open so the duration chips can light up (iOS `PopopxPlusAction.secure`).
  object Secure: AttachmentOption()
  // Consumed by the chat view itself: it opens the location picker sheet (iOS `PopopxPlusAction.location`).
  object Location: AttachmentOption()
  // Consumed by the chat view itself: it sends the saved personal profile card (iOS `PopopxPlusAction.personalProfile`).
  object PersonalProfile: AttachmentOption()
  // Consumed by the chat view itself: it opens the gift-card sheet (iOS `PopopxPlusAction.giftCard`).
  object GiftCard: AttachmentOption()
  // Consumed by the chat view itself: it opens the credits gift-card sheet (iOS `PopopxPlusAction.creditsGiftCard`).
  object CreditsGiftCard: AttachmentOption()
  // Consumed by the chat view itself: opens the encrypted live broadcast pre-start settings.
  object LiveBroadcast: AttachmentOption()
  // Consumed by the chat view itself: opens a group-scoped multi-speaker meeting/live stage.
  object GroupConference: AttachmentOption()
}

/**
 * The "+" panel. iOS draws it as a WeChat-style function panel under the composer
 * (`PopopxInputBar.plusPanel`): a grid of cells, the burn-after-reading switch with its duration
 * chips, the top-secret switch with its own chips, and one footnote. Android mounts the same content
 * in its bottom sheet.
 *
 * [burnSeconds] is the composer's one burn value (the toolbar key reads it too); null means the
 * host does not own one (desktop). [directChat] and [sendMsgEnabled] are the iOS `plusActions`
 * filter: the red packet, the two gift cards and the schedule cells exist only where their
 * receipts have a single destination that can still receive messages. [secureSeconds] is the
 * top-secret tier (null = unarmed); the secure cell toggles it without closing the panel, and
 * [secureRefusal] is the arming cell's read of the tier's route table (iOS `popopxSecureRefusal`) —
 * a non-null refusal is shown instead of arming. [carriesImage] chooses which note the secure block
 * prints: the photo story when the draft is all photos, the sealed-text story otherwise
 * (iOS `context.carriesImage`).
 */
@Composable
fun ChooseAttachmentView(
  attachmentOption: MutableState<AttachmentOption?>,
  hide: () -> Unit,
  burnSeconds: MutableState<Int?>? = null,
  directChat: Boolean = false,
  sendMsgEnabled: Boolean = false,
  secureSeconds: MutableState<Int?>? = null,
  secureRefusal: PopopxSecureRouteRefusal? = null,
  carriesImage: Boolean = false,
  popopxMeshtastic: Boolean = false,
  groupChat: Boolean = false,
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
    Column(Modifier.fillMaxWidth()) {
      if (popopxMeshtastic) {
        Text(
          stringResource(MR.strings.popopx_meshtastic_mode_short_text_only),
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
      }
      ChooseAttachmentButtons(
        attachmentOption = attachmentOption,
        hide = hide,
        burnSeconds = burnSeconds,
        directChat = directChat,
        sendMsgEnabled = sendMsgEnabled,
        secureSeconds = secureSeconds,
        secureRefusal = secureRefusal,
        carriesImage = carriesImage,
        popopxMeshtastic = popopxMeshtastic,
        groupChat = groupChat,
      )
    }
  }
}

@Composable
expect fun ChooseAttachmentButtons(
  attachmentOption: MutableState<AttachmentOption?>,
  hide: () -> Unit,
  burnSeconds: MutableState<Int?>?,
  directChat: Boolean,
  sendMsgEnabled: Boolean,
  secureSeconds: MutableState<Int?>?,
  secureRefusal: PopopxSecureRouteRefusal?,
  carriesImage: Boolean,
  popopxMeshtastic: Boolean,
  groupChat: Boolean,
)
