package chat.popopx.common.location

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.LocalContentColor
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.platform.showToast
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import chat.popopx.res.*

/**
 * Rendering of one location message, ported from the iOS `PopopxLocationCardBubble`
 * (Shared/Features/ChatRoom/PopopxMessageBubble.swift:1330-1470). The contract points that were
 * kept verbatim:
 *
 * 1. A bubble in a list never embeds an interactive map — the thumbnail is a static bitmap
 *    (Android: an OSM tile mosaic computed once per coordinate/theme, LRU 24) and a failed or
 *    pending fetch falls back to a faint placeholder block, never to an error row.
 * 2. The card is one borderless tap target that opens a three-row menu: open navigation, copy
 *    coordinates, cancel. `Cancel` is iOS's third row; the dialog title is the coordinate string,
 *    because "home" can be sent twice in one chat and the menu must say which one it is.
 * 3. Opening the card sends nothing back into the chat — the actions are a `geo:` jump and one
 *    pasteboard write, so it is safe in groups and channels too (iOS's `groupBody` ruling).
 *
 * One platform fact kept honest: iOS draws a channel-coloured pin (indigo SMP / teal mesh). Android
 * chat rows only ever render the SMP path (mesh rows have their own Cabin surface), so the pin is
 * always [PopopxBrand] here; the mesh branch is not faked.
 */
@Composable
fun PopopxLocationCardBubble(payload: PopopxLocationPayload, modifier: Modifier = Modifier) {
  var showMenu by remember { mutableStateOf(false) }
  val ink = LocalContentColor.current
  Column(
    modifier
      .width(POPOPX_LOCATION_CARD_WIDTH)
      .clickable { showMenu = true },
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
  ) {
    PopopxLocationThumbnail(payload)
    Text(
      payload.displayName,
      color = ink,
      style = MaterialTheme.typography.body2,
      maxLines = 2,
      overflow = TextOverflow.Ellipsis,
    )
    payload.address?.let { address ->
      Text(
        address,
        color = ink.copy(alpha = 0.6f),
        style = MaterialTheme.typography.caption,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
  if (showMenu) {
    PopopxLocationMenuDialog(payload, onDismiss = { showMenu = false })
  }
}

/** iOS: `.frame(maxWidth: PopopxLocationSnapshotCache.size.width)` — 244x140 pt, same number drives both rows. */
val POPOPX_LOCATION_CARD_WIDTH = 244.dp
val POPOPX_LOCATION_CARD_THUMB_HEIGHT = 140.dp

/**
 * The 244x140 static thumbnail. Android renders the same "viewport = 800 m wide" idea against OSM
 * tiles; desktop keeps the placeholder (this card mounts on Android only, same gate as the other
 * wire cards).
 */
@Composable
expect fun PopopxLocationThumbnail(payload: PopopxLocationPayload)

/**
 * iOS confirmationDialog: title = `payload.coordinateString`, three actions. Material AlertDialog
 * only carries two buttons, so this is a plain Dialog with the same three rows, bottom-to-top order
 * preserved (navigate, copy, cancel).
 */
@Composable
private fun PopopxLocationMenuDialog(payload: PopopxLocationPayload, onDismiss: () -> Unit) {
  val clipboard = LocalClipboardManager.current
  // Read once during composition: `stringResource` cannot be called from the click lambda.
  val copiedText = stringResource(MR.strings.location_copied)
  Dialog(onDismissRequest = onDismiss) {
    androidx.compose.material.Surface(
      shape = RoundedCornerShape(16.dp),
      color = MaterialTheme.colors.surface,
    ) {
      Column(Modifier.fillMaxWidth().padding(vertical = PopopxSpace.s)) {
        Text(
          payload.coordinateString,
          modifier = Modifier.padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.xs),
          style = MaterialTheme.typography.subtitle1,
          fontWeight = FontWeight.Medium,
        )
        TextButton(
          modifier = Modifier.fillMaxWidth(),
          onClick = {
            onDismiss()
            popopxOpenLocationNavigation(payload.latitude, payload.longitude, payload.displayName)
          },
          contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = PopopxSpace.m),
        ) {
          Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(
              painterResource(MR.images.ic_location_on),
              contentDescription = null,
              modifier = Modifier.size(PopopxSize.iconM),
              tint = PopopxBrand,
            )
            Text(
              stringResource(MR.strings.location_open_navigation),
              modifier = Modifier.padding(start = PopopxSpace.s),
              color = MaterialTheme.colors.onSurface,
            )
          }
        }
        TextButton(
          modifier = Modifier.fillMaxWidth(),
          onClick = {
            onDismiss()
            clipboard.setText(AnnotatedString(payload.coordinateString))
            showToast(copiedText)
          },
          contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = PopopxSpace.m),
        ) {
          Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(
              painterResource(MR.images.ic_content_copy),
              contentDescription = null,
              modifier = Modifier.size(PopopxSize.iconM),
              tint = MaterialTheme.colors.onSurface.copy(alpha = 0.6f),
            )
            Text(
              stringResource(MR.strings.location_copy_coordinates),
              modifier = Modifier.padding(start = PopopxSpace.s),
              color = MaterialTheme.colors.onSurface,
            )
          }
        }
        TextButton(
          modifier = Modifier.fillMaxWidth(),
          onClick = onDismiss,
          contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = PopopxSpace.m),
        ) {
          Text(
            stringResource(MR.strings.cancel_verb),
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colors.onSurface.copy(alpha = 0.6f),
          )
        }
      }
    }
  }
}

/**
 * Hand the coordinate to a navigation app. iOS uses `MKMapItem.openInMaps` with walking directions;
 * Android's twin is the `geo:` intent with the place name as the query label. Desktop (where this
 * card never mounts) is a no-op, mirroring the Android-only gates of the other wire cards.
 */
expect fun popopxOpenLocationNavigation(latitude: Double, longitude: Double, label: String)
