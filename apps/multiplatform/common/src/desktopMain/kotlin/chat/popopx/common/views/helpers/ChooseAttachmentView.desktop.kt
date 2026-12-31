package chat.popopx.common.views.helpers

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import chat.popopx.common.views.chat.PopopxSecureRouteRefusal
import chat.popopx.common.views.newchat.ActionButton
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource

@Composable
actual fun ChooseAttachmentButtons(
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
) {
  // Fractions of the Row's remaining width, tuned to four equal slots (1/4, 1/3, 1/2, all).
  ActionButton(Modifier.fillMaxWidth(0.25f), null, stringResource(MR.strings.gallery_image_button), icon = painterResource(MR.images.ic_add_photo), disabled = popopxMeshtastic) {
    if (popopxMeshtastic) return@ActionButton
    attachmentOption.value = AttachmentOption.GalleryImage
    hide()
  }
  ActionButton(Modifier.fillMaxWidth(0.33f), null, stringResource(MR.strings.gallery_video_button), icon = painterResource(MR.images.ic_smart_display), disabled = popopxMeshtastic) {
    if (popopxMeshtastic) return@ActionButton
    attachmentOption.value = AttachmentOption.GalleryVideo
    hide()
  }
  ActionButton(Modifier.fillMaxWidth(0.5f), null, stringResource(MR.strings.choose_file), icon = painterResource(MR.images.ic_note_add), disabled = popopxMeshtastic) {
    if (popopxMeshtastic) return@ActionButton
    attachmentOption.value = AttachmentOption.File
    hide()
  }
  if (!popopxMeshtastic) {
    ActionButton(Modifier.fillMaxWidth(1f), null, stringResource(MR.strings.popopx_live_entry), icon = painterResource(MR.images.ic_videocam_filled)) {
      attachmentOption.value = AttachmentOption.LiveBroadcast
      hide()
    }
  }
  if (!popopxMeshtastic && groupChat) {
    ActionButton(Modifier.fillMaxWidth(1f), null, stringResource(MR.strings.popopx_stage_conference_entry), icon = painterResource(MR.images.ic_group_filled)) {
      attachmentOption.value = AttachmentOption.GroupConference
      hide()
    }
  }
  // Same filter as the iOS panel: the schedule receipt has one destination only.
  if (directChat && sendMsgEnabled && !popopxMeshtastic) {
    ActionButton(Modifier.fillMaxWidth(1f), null, stringResource(MR.strings.schedule_action), icon = painterResource(MR.images.ic_calendar)) {
      attachmentOption.value = AttachmentOption.Schedule
      hide()
    }
  }
}
