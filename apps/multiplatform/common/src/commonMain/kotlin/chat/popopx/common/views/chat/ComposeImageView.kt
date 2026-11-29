package chat.popopx.common.views.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import androidx.compose.ui.unit.dp
import chat.popopx.common.platform.base64ToBitmap
import chat.popopx.res.*
import chat.popopx.common.ui.theme.*
import chat.popopx.common.views.helpers.UploadContent

@Composable
fun ComposeImageView(media: ComposePreview.MediaPreview, removeImage: (Int) -> Unit, cancelEnabled: Boolean) {
  val sentColor = MaterialTheme.appColors.sentMessage
  Row(
    Modifier
      .padding(top = 8.dp)
      .background(sentColor),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    LazyRow(
      Modifier.weight(1f).padding(start = DEFAULT_PADDING_HALF, end = DEFAULT_PADDING_HALF),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(DEFAULT_PADDING_HALF),
    ) {
      itemsIndexed(media.images) { index, item ->
        val content = media.content[index]
        Box {
          if (content is UploadContent.Video) {
            Box(contentAlignment = Alignment.Center) {
              val imageBitmap = base64ToBitmap(item)
              Image(
                imageBitmap,
                "preview video",
                modifier = Modifier.widthIn(max = 80.dp).height(60.dp)
              )
              Icon(
                painterResource(MR.images.ic_videocam_filled),
                "preview video",
                Modifier
                  .size(20.dp),
                tint = Color.White
              )
            }
          } else {
            val imageBitmap = base64ToBitmap(item)
            Image(
              imageBitmap,
              "preview image",
              modifier = Modifier.widthIn(max = 80.dp).height(60.dp)
            )
          }
          // One key per thumbnail: removing the third of five must not cost the other four.
          if (cancelEnabled) {
            Box(
              Modifier
                .align(Alignment.TopEnd)
                .padding(2.dp)
                .size(20.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.55f))
                .clickable { removeImage(index) },
              contentAlignment = Alignment.Center
            ) {
              Icon(
                painterResource(MR.images.ic_close),
                stringResource(MR.strings.remove_attachment_format, index + 1),
                Modifier.size(13.dp),
                tint = Color.White
              )
            }
          }
        }
      }
    }
  }
}
