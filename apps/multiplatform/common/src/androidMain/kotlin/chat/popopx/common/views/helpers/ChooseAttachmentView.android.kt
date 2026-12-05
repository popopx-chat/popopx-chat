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
  // Ruling ②: strictly the iOS items in the iOS order — Take picture / Choose from library /
  // Choose file. The legacy Video and Schedule entries are gone from the Android menu; the library
  // entry now opens the mixed picker (images and videos), exactly like the iOS
  // `PHPickerFilter.any(of: [.images, .videos])`. Fractions split what the Row has left into
  // equal thirds: 1/3, then 1/2 of the rest, then all of the rest.
  ActionButton(Modifier.fillMaxWidth(0.34f), null, stringResource(MR.strings.attach_take_picture), icon = painterResource(MR.images.ic_camera_enhance)) {
    attachmentOption.value = AttachmentOption.CameraPhoto
    hide()
  }
  ActionButton(Modifier.fillMaxWidth(0.5f), null, stringResource(MR.strings.attach_choose_from_library), icon = painterResource(MR.images.ic_add_photo)) {
    attachmentOption.value = AttachmentOption.GalleryImage
    hide()
  }
  ActionButton(Modifier.fillMaxWidth(1f), null, stringResource(MR.strings.attach_choose_file), icon = painterResource(MR.images.ic_note_add)) {
    attachmentOption.value = AttachmentOption.File
    hide()
  }
}
