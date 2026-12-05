package chat.popopx.common.views.helpers

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import chat.popopx.common.views.newchat.ActionButton
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource

@Composable
actual fun ChooseAttachmentButtons(attachmentOption: MutableState<AttachmentOption?>, hide: () -> Unit) {
  // Each `fillMaxWidth(f)` takes a fraction of what the Row has left, so the set splits the row
  // into five equal slots: 1/5, then 1/4, 1/3, 1/2 and all of the last fifth. The camera cell is
  // backed by the same desktop capture the avatars use (PopopxDesktopMedia.capturePhoto).
  ActionButton(Modifier.fillMaxWidth(0.20f), null, stringResource(MR.strings.use_camera_button), icon = painterResource(MR.images.ic_camera_enhance)) {
    attachmentOption.value = AttachmentOption.CameraPhoto
    hide()
  }
  ActionButton(Modifier.fillMaxWidth(0.25f), null, stringResource(MR.strings.gallery_image_button), icon = painterResource(MR.images.ic_add_photo)) {
    attachmentOption.value = AttachmentOption.GalleryImage
    hide()
  }
  ActionButton(Modifier.fillMaxWidth(0.33f), null, stringResource(MR.strings.gallery_video_button), icon = painterResource(MR.images.ic_smart_display)) {
    attachmentOption.value = AttachmentOption.GalleryVideo
    hide()
  }
  ActionButton(Modifier.fillMaxWidth(0.5f), null, stringResource(MR.strings.choose_file), icon = painterResource(MR.images.ic_note_add)) {
    attachmentOption.value = AttachmentOption.File
    hide()
  }
  ActionButton(Modifier.fillMaxWidth(1f), null, stringResource(MR.strings.schedule_action), icon = painterResource(MR.images.ic_calendar)) {
    attachmentOption.value = AttachmentOption.Schedule
    hide()
  }
}
