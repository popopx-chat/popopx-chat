package chat.popopx.common.views.helpers

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.popopx.common.model.ChatController
import chat.popopx.common.ui.components.PopopxChip
import chat.popopx.common.ui.glass.PopopxGlassTier
import chat.popopx.common.ui.glass.popopxGlassRim
import chat.popopx.common.ui.glass.popopxSpringPress
import chat.popopx.common.ui.glass.style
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
import chat.popopx.common.views.chat.PopopxSecureRoute
import chat.popopx.common.views.chat.PopopxSecureRouteRefusal
import chat.popopx.common.views.chat.popopxSecureRefusalSentence
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource

// The Android half of the "+" panel, ported from `PopopxInputBar.plusPanel`
// (apps/ios/Shared/Features/ChatRoom/PopopxInputBar.swift:1120-1230): a divider, a grid of cells
// (48dp icon box on the card colour, radius 12, a 12sp caption under it), the burn-after-reading
// block, the top-secret block and one footnote.
//
// All ten of iOS's cells exist here. Four of them are one-shot platform actions (Album / Camera /
// Files and — through the sheet host — Location), one is the top-secret arm switch, and the rest
// open a sheet the chat view owns. The four direct-only cells follow iOS's `plusActions` filter:
// red packet, both gift cards and schedule exist only where their receipts have a single
// destination (ComposeView.swift:1730-1743; the 2026-11-19 ruling rules out group red packets).
private data class PlusCell(
  val title: String,
  val icon: ImageResource,
  val option: AttachmentOption,
)

private val SECURE_TTL_OPTIONS = listOf(
  15 to MR.strings.plus_panel_secure_15_seconds,
  30 to MR.strings.plus_panel_secure_30_seconds,
  60 to MR.strings.plus_panel_secure_1_minute,
  300 to MR.strings.plus_panel_secure_5_minutes,
)

/**
 * iOS `PopopxSecureCopy.defaultTTLSeconds`: the tier opens at one minute. The value itself lives in
 * `PopopxSecureRoute` so the arming cell and the send-time alert cannot disagree about it.
 */
private val SECURE_DEFAULT_TTL_SECONDS = PopopxSecureRoute.DEFAULT_TTL_SECONDS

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
  // iOS `popopxPlusActions` (ComposeView.swift:1730-1743): the receipts of the red packet, both gift
  // cards and the schedule have exactly one destination, so their cells exist only in a direct chat
  // that can still send (`contact != nil && sendMsgEnabled`; the red packet additionally checks its
  // destination, which the direct contact is).
  val commerceCells = directChat && sendMsgEnabled
  val cells = listOfNotNull(
    PlusCell(stringResource(MR.strings.plus_panel_album), MR.images.ic_add_photo, AttachmentOption.GalleryImage),
    PlusCell(stringResource(MR.strings.plus_panel_camera), MR.images.ic_camera_enhance, AttachmentOption.CameraPhoto),
    PlusCell(stringResource(MR.strings.plus_panel_files), MR.images.ic_folder_filled, AttachmentOption.File),
    PlusCell(stringResource(MR.strings.plus_panel_location), MR.images.ic_location_on, AttachmentOption.Location),
    // The arm switch: an ordinary one-shot cell would leave the user unable to tell whether this
    // draft is in fact a top-secret message — and that is the only visible clue before sending.
    PlusCell(stringResource(MR.strings.plus_panel_secure), MR.images.ic_secure_shield_lock, AttachmentOption.Secure),
    PlusCell(stringResource(MR.strings.plus_panel_profile), MR.images.ic_id_card, AttachmentOption.PersonalProfile),
    if (!popopxMeshtastic) PlusCell(stringResource(MR.strings.popopx_live_entry), MR.images.ic_videocam_filled, AttachmentOption.LiveBroadcast) else null,
    if (!popopxMeshtastic && groupChat) PlusCell(stringResource(MR.strings.popopx_stage_conference_entry), MR.images.ic_group_filled, AttachmentOption.GroupConference) else null,
    if (commerceCells) PlusCell(stringResource(MR.strings.plus_panel_red_packet), MR.images.ic_redeem, AttachmentOption.RedPacket) else null,
    if (commerceCells) PlusCell(stringResource(MR.strings.plus_panel_gift_card), MR.images.ic_card_giftcard, AttachmentOption.GiftCard) else null,
    if (commerceCells) PlusCell(stringResource(MR.strings.plus_panel_credits_gift_card), MR.images.ic_card_giftcard_outline, AttachmentOption.CreditsGiftCard) else null,
    if (commerceCells) PlusCell(stringResource(MR.strings.plus_panel_schedule), MR.images.ic_calendar, AttachmentOption.Schedule) else null,
  )
  val burn = burnSeconds
  val secure = secureSeconds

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
          val armed = cell.option == AttachmentOption.Secure && secure?.value != null
          PlusCellView(
            Modifier.weight(1f),
            cell = cell,
            armed = armed,
            enabled = !popopxMeshtastic,
            onClick = {
              if (popopxMeshtastic) return@PlusCellView
              when (cell.option) {
                // The top-secret cell does not close the panel: it is an arm switch, and once
                // closed the panel would vanish with only the chips left unseen. The refusal gate
                // is the tier's own table, not `attachmentDisabled` — that one forbids every
                // attachment, while this tier carries photos (iOS `popopxPlusAction(.secure)`).
                AttachmentOption.Secure -> when {
                  secureRefusal != null -> AlertManager.shared.showAlertMsg(
                    title = generalGetString(MR.strings.secure_send_refused_title),
                    text = popopxSecureRefusalSentence(secureRefusal),
                  )
                  !sendMsgEnabled -> AlertManager.shared.showAlertMsg(
                    title = generalGetString(MR.strings.chat_not_ready_title),
                    text = generalGetString(MR.strings.chat_not_ready_send_msg),
                  )
                  secure != null -> secure.value = if (secure.value != null) null else SECURE_DEFAULT_TTL_SECONDS
                }
                else -> {
                  attachmentOption.value = cell.option
                  hide()
                }
              }
            }
          )
        }
        // Equal columns even on the last, partially filled row, as an adaptive grid stretches the
        // cells it has and leaves no phantom column visible.
        repeat(5 - row.size) { Spacer(Modifier.weight(1f)) }
      }
    }

    if (burn != null && !popopxMeshtastic) {
      SafetyToggleRow(
        title = stringResource(MR.strings.burn_after_reading),
        note = stringResource(MR.strings.plus_panel_burn_note),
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

    // The top-secret tier. It sits adjacent to the tier above, so the two pieces of copy state the
    // difference: one governs how long the server keeps it, the other how long the screen keeps it,
    // and this one may travel over Bluetooth (what goes out is ciphertext).
    if (secure != null && !popopxMeshtastic) {
      SafetyToggleRow(
        title = stringResource(MR.strings.plus_panel_secure_burn),
        note = stringResource(if (carriesImage) MR.strings.plus_panel_secure_image_note else MR.strings.plus_panel_secure_note),
        checked = secure.value != null,
        onCheckedChange = { on ->
          secure.value = if (on) SECURE_DEFAULT_TTL_SECONDS else null
        }
      )
      if (secure.value != null) {
        Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
          SECURE_TTL_OPTIONS.forEach { (seconds, label) ->
            PopopxChip(
              text = stringResource(label),
              selected = secure.value == seconds,
              onClick = { secure.value = seconds },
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
  armed: Boolean,
  enabled: Boolean = true,
  onClick: () -> Unit,
) {
  // Glisse Regular tone over the field fill keeps the light-gray chip affordance and adds the glass
  // read (wash + lit rim + outer hairline); the cell itself answers press with Glisse's grow spring.
  val chipGlass = PopopxGlassTier.Regular.style()
  val pressSource = remember { MutableInteractionSource() }
  val chipShape = RoundedCornerShape(PopopxRadiusControl)
  Column(
    modifier
      .clip(RoundedCornerShape(PopopxRadiusControl))
      .popopxSpringPress(pressSource)
      .clickable(
        interactionSource = pressSource,
        indication = LocalIndication.current,
        role = Role.Button,
        enabled = enabled,
        onClick = onClick,
      )
      .padding(vertical = PopopxSpace.xxs),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)
  ) {
    Box(
      Modifier
        .size(PopopxSize.hitTarget)
        .then(
          if (armed) {
            Modifier.background(PopopxBrand, chipShape)
          } else {
            Modifier
              .background(PopopxFieldSurface, chipShape)
              .background(chipGlass.fill, chipShape)
              .popopxGlassRim(
                cornerRadius = PopopxRadiusControl,
                shine = chipGlass.rimShine,
                edge = chipGlass.edge,
                topLit = chipGlass.topLitRim,
              )
          }
        ),
      contentAlignment = Alignment.Center
    ) {
      Icon(
        painterResource(cell.icon),
        null,
        Modifier.size(22.dp),
        tint = when {
          !enabled -> PopopxLabelHint
          armed -> PopopxOnBrand
          else -> MaterialTheme.colors.onBackground
        }
      )
    }
    Text(
      cell.title,
      style = PopopxTypeScale.caption,
      color = when {
        !enabled -> PopopxLabelHint
        armed -> PopopxBrand
        else -> MaterialTheme.colors.secondary
      },
      maxLines = 1,
      overflow = TextOverflow.Ellipsis
    )
  }
}

/** iOS `PopopxCheckbox`: title and note on the left, a 16dp check box on the right; the row toggles. */
@Composable
private fun SafetyToggleRow(
  title: String,
  note: String,
  checked: Boolean,
  onCheckedChange: (Boolean) -> Unit,
) {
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
      Text(title, style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground)
      Text(note, style = PopopxTypeScale.subheadline, color = MaterialTheme.colors.secondary)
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
