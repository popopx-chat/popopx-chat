package chat.popopx.common.views.helpers

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.popopx.common.model.ChatController
import chat.popopx.common.ui.components.PopopxChip
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxFieldSurface
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxRadiusChip
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSeparator
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource

// The Android half of the "+" panel, ported from `PopopxInputBar.plusPanel`
// (apps/ios/Shared/Features/ChatRoom/PopopxInputBar.swift:1145-1225): a divider, a grid of cells
// (48dp icon box on the card colour, radius 12, a 12sp caption under it), the burn-after-reading
// checkbox with its duration chips, and one footnote.
//
// Five of iOS's ten cells exist here, the five whose tap has a real destination on this platform:
// Album / Camera / Files (existing pickers), Red packet and Schedule (one-to-one chats only, same
// `directChat` gate as iOS's `plusActions` filter). The other five are omitted rather than faked —
// a cell whose tap buys nothing is tricking the user, which is iOS's own rule for this panel:
//   * Location — no location picker exists in this tree.
//   * Top secret — no sealed/biometric-gated tier engine on Android.
//   * Profile page — no profile-card sheet.
//   * Gift card / Credits gift card — the giver-side voucher share screen has no Android counterpart.
private data class PlusCell(
  val title: String,
  val icon: ImageResource,
  val option: AttachmentOption,
)

@Composable
actual fun ChooseAttachmentButtons(
  attachmentOption: MutableState<AttachmentOption?>,
  hide: () -> Unit,
  burnSeconds: MutableState<Int?>?,
  directChat: Boolean,
) {
  val cells = listOfNotNull(
    PlusCell(stringResource(MR.strings.plus_panel_album), MR.images.ic_add_photo, AttachmentOption.GalleryImage),
    PlusCell(stringResource(MR.strings.plus_panel_camera), MR.images.ic_camera_enhance, AttachmentOption.CameraPhoto),
    PlusCell(stringResource(MR.strings.plus_panel_files), MR.images.ic_folder_filled, AttachmentOption.File),
    // The red packet and the schedule cells exist only where their receipts have a single
    // destination (see `ChooseAttachmentView`'s `directChat`).
    if (directChat) PlusCell(stringResource(MR.strings.plus_panel_red_packet), MR.images.ic_redeem, AttachmentOption.RedPacket) else null,
    if (directChat) PlusCell(stringResource(MR.strings.plus_panel_schedule), MR.images.ic_calendar, AttachmentOption.Schedule) else null,
  )
  val burn = burnSeconds

  Column(
    Modifier
      .fillMaxWidth()
      .padding(horizontal = PopopxSpace.m)
      .padding(top = PopopxSpace.xs, bottom = PopopxSpace.m),
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
  ) {
    Box(Modifier.fillMaxWidth().height(1.dp).background(PopopxSeparator))

    cells.chunked(5).forEach { row ->
      Row(
        Modifier.fillMaxWidth().padding(top = PopopxSpace.xxs),
        horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)
      ) {
        row.forEach { cell ->
          PlusCellView(
            Modifier.weight(1f),
            cell = cell,
            onClick = {
              attachmentOption.value = cell.option
              hide()
            }
          )
        }
        // Equal columns even on the last, partially filled row, as an adaptive grid stretches the
        // cells it has and leaves no phantom column visible.
        repeat(5 - row.size) { Spacer(Modifier.weight(1f)) }
      }
    }

    if (burn != null) {
      BurnCheckboxRow(
        checked = burn.value != null,
        onCheckedChange = { on ->
          burn.value = if (on) {
            ChatController.appPrefs.customDisappearingMessageTime.get()
          } else {
            null
          }
        }
      )
      if (burn.value != null) {
        // The three tiers of the old send-key menu (`SendMessageView:199-201`); no fourth duration
        // is set up here, and the chips write the same one value the toolbar key reads.
        Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
          listOf(
            30 to MR.strings.send_disappearing_message_30_seconds,
            60 to MR.strings.send_disappearing_message_1_minute,
            300 to MR.strings.send_disappearing_message_5_minutes,
          ).forEach { (seconds, label) ->
            PopopxChip(
              text = stringResource(label),
              selected = burn.value == seconds,
              onClick = { burn.value = seconds },
            )
          }
        }
      }
    }

    Text(
      stringResource(MR.strings.plus_panel_bt_footnote),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.secondary,
      modifier = Modifier.padding(top = PopopxSpace.xxs)
    )
  }
}

@Composable
private fun PlusCellView(
  modifier: Modifier,
  cell: PlusCell,
  onClick: () -> Unit,
) {
  Column(
    modifier
      .clip(RoundedCornerShape(PopopxRadiusControl))
      .clickable(role = Role.Button, onClick = onClick)
      .padding(vertical = PopopxSpace.xxs),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)
  ) {
    Box(
      Modifier
        .size(PopopxSize.hitTarget)
        .background(PopopxFieldSurface, RoundedCornerShape(PopopxRadiusControl)),
      contentAlignment = Alignment.Center
    ) {
      Icon(painterResource(cell.icon), null, Modifier.size(22.dp), tint = MaterialTheme.colors.onBackground)
    }
    Text(
      cell.title,
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.secondary,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis
    )
  }
}

/** iOS `PopopxCheckbox`: title and note on the left, a 16dp check box on the right; the row toggles. */
@Composable
private fun BurnCheckboxRow(checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = PopopxSize.control)
      .clip(RoundedCornerShape(PopopxRadiusChip))
      .toggleable(value = checked, role = Role.Checkbox, onValueChange = onCheckedChange)
      .padding(vertical = PopopxSpace.xs),
    verticalAlignment = Alignment.Top
  ) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)) {
      Text(stringResource(MR.strings.burn_after_reading), style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground)
      Text(stringResource(MR.strings.plus_panel_burn_note), style = PopopxTypeScale.subheadline, color = MaterialTheme.colors.secondary)
    }
    Spacer(Modifier.size(PopopxSpace.s))
    Box(
      Modifier
        .padding(top = 3.dp)
        .size(PopopxSpace.m)
        .then(
          if (checked) {
            Modifier.background(PopopxBrand, RoundedCornerShape(PopopxRadiusChip))
          } else {
            Modifier.border(PopopxSize.stroke, PopopxLabelHint, RoundedCornerShape(PopopxRadiusChip))
          }
        ),
      contentAlignment = Alignment.Center
    ) {
      if (checked) {
        Icon(
          painterResource(MR.images.ic_check),
          null,
          Modifier.size(PopopxSize.iconS),
          tint = PopopxOnBrand
        )
      }
    }
  }
}
