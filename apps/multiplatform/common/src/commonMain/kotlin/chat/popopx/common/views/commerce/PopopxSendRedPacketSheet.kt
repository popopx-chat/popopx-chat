package chat.popopx.common.views.commerce

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Text
import androidx.compose.material.TextFieldDefaults
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import chat.popopx.common.commerce.PopopxBadgeCreditsError
import chat.popopx.common.commerce.PopopxCommerceLimits
import chat.popopx.common.commerce.PopopxCreditsCopy
import chat.popopx.common.commerce.PopopxCreditsManager
import chat.popopx.common.commerce.PopopxPendingRedPacket
import chat.popopx.common.commerce.PopopxRedPacketPayload
import chat.popopx.common.signal.PopopxSilentSendOutcome
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxDangerFill
import chat.popopx.common.ui.theme.PopopxFieldSurface
import chat.popopx.common.ui.theme.PopopxHairlineStrong
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxRadiusChip
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSuccessInk
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.AlertManager
import chat.popopx.common.views.helpers.AppBarHeight
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.ModalData
import chat.popopx.common.views.helpers.ModalView
import chat.popopx.common.views.helpers.fontSizeSqrtMultiplier
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Ported from `PopopxSendRedPacketSheet.swift` (apps/ios/Shared/Features/BadgeCredits, all 470 lines
// read). The structure is the iOS one: balance card, the four fixed tiers (there is deliberately no
// amount entry anywhere — Apple 3.1.1 treats random amounts as gambling), the optional greeting, the
// boundaries card, then the outcome card. The footer is Send → Confirm dialog → debit → sign →
// deliver as one ordinary message whose second line is the signed `popopx://redpacket` wire.
//
// One measured deviation, in the safe direction: iOS observes `PopopxCreditsManager` as a system
// object, so the claim count in the sent card re-renders as receipts arrive. The Android manager is
// not observable, so the number is re-read from its packet store on each recomposition and can lag
// behind until the next one; the sentence itself is unchanged.

/** The sheet's sentences; same one-table rule as the schedule composer copy. */
object PopopxRedPacketCopy {
  fun title(): String = generalGetString(MR.strings.commerce_rp_title)
  fun subtitle(name: String): String =
    String.format(generalGetString(MR.strings.commerce_rp_subtitle_format), name)
  fun balanceTitle(): String = generalGetString(MR.strings.discover_credits_balance)
  fun balanceNote(): String = generalGetString(MR.strings.commerce_rp_balance_note)
  fun amountTitle(): String = generalGetString(MR.strings.commerce_rp_amount_title)
  fun tierTitle(credits: Int): String =
    String.format(generalGetString(MR.strings.commerce_rp_tier_format), credits)
  fun noteTitle(): String = generalGetString(MR.strings.commerce_rp_note_title)
  fun noteLabel(): String = generalGetString(MR.strings.commerce_rp_note_label)
  fun notePrompt(): String = generalGetString(MR.strings.commerce_rp_note_prompt)
  fun noteFootnote(): String =
    String.format(generalGetString(MR.strings.commerce_rp_note_footnote), PopopxCommerceLimits.MAXIMUM_NOTE_CHARACTERS)
  fun boundariesTitle(): String = generalGetString(MR.strings.commerce_rp_boundaries_title)
  fun boundariesFootnote(): String =
    String.format(generalGetString(MR.strings.commerce_rp_refund_format), PopopxCommerceLimits.PACKET_CLAIM_GRACE_SECONDS / 86_400)
  fun fixedAmounts(): String = generalGetString(MR.strings.commerce_rp_fixed_amounts)
  fun undeliveredBoundary(): String = generalGetString(MR.strings.commerce_rp_undelivered_boundary)
  fun send(total: Int): String = String.format(generalGetString(MR.strings.commerce_rp_send_format), total)
  fun sending(): String = generalGetString(MR.strings.commerce_rp_sending)
  fun sentHeadline(value: Int, count: Int): String =
    String.format(generalGetString(MR.strings.commerce_rp_sent_headline_format), value, count)
  fun sentDetail(count: Int, claimed: Int): String =
    String.format(generalGetString(MR.strings.commerce_rp_sent_detail_format), claimed, count)
  fun undeliveredHeadline(): String = generalGetString(MR.strings.commerce_rp_undelivered_headline)
  fun undeliveredDetail(): String = generalGetString(MR.strings.commerce_rp_undelivered_detail)
  fun refusedHeadline(): String = generalGetString(MR.strings.commerce_rp_refused_headline)
  fun glossShortfall(required: Int, balance: Int): String =
    String.format(generalGetString(MR.strings.commerce_rp_gloss_shortfall_format), required - balance)
  fun glossKeychain(): String = generalGetString(MR.strings.commerce_rp_gloss_keychain)
  fun glossSigning(): String = generalGetString(MR.strings.commerce_rp_gloss_signing)
  fun glossGeneric(): String = generalGetString(MR.strings.commerce_rp_gloss_generic)
  fun confirmTitle(): String = generalGetString(MR.strings.commerce_rp_confirm_title)
  fun confirmAction(): String = generalGetString(MR.strings.commerce_rp_confirm)
  fun cancelAction(): String = generalGetString(MR.strings.cancel_verb)
  fun confirmBody(amount: Int, destination: String): String =
    String.format(generalGetString(MR.strings.commerce_rp_confirm_body_format), amount, destination)
  fun close(): String = generalGetString(MR.strings.commerce_rp_close)
  fun again(): String = generalGetString(MR.strings.commerce_rp_again)
  fun retry(): String = generalGetString(MR.strings.commerce_rp_retry)
}

/** The outgoing human line — the same numbers the signed line carries (`PopopxCommerceCardText`, router:1007-1015). */
private fun redPacketMessageText(payload: PopopxRedPacketPayload): String {
  val head = String.format(generalGetString(MR.strings.commerce_rp_line_format), payload.amount)
  val line = if (payload.note.isEmpty()) head else "$head · ${payload.note}"
  return line + "\n" + payload.wireString()
}

/** "sent" and "claimed" are two different things, so Sent carries the local order rather than a tick mark. */
private sealed interface PacketStage {
  data object Idle : PacketStage
  data object Busy : PacketStage
  data class Sent(val packet: PopopxPendingRedPacket) : PacketStage
  /** Points debited, message not delivered: the text is kept so the user can redeliver it unchanged. */
  data class Undelivered(val packet: PopopxPendingRedPacket, val text: String) : PacketStage
  data class Refused(val gloss: String) : PacketStage
}

@Composable
fun ModalData.PopopxSendRedPacketSheet(
  close: () -> Unit,
  destinationName: String,
  onSendText: suspend (String) -> PopopxSilentSendOutcome?,
  onSentItem: (Long?) -> Unit = {},
) {
  val credits = PopopxCreditsManager.shared
  val scope = rememberCoroutineScope()
  val haptics = LocalHapticFeedback.current
  var balance by remember { mutableStateOf(credits.balance) }
  var amount by remember { mutableStateOf(PopopxCommerceLimits.RED_PACKET_AMOUNTS[0]) }
  var note by remember { mutableStateOf("") }
  var stage: PacketStage by remember { mutableStateOf(PacketStage.Idle) }
  var confirming by remember { mutableStateOf(false) }

  fun gloss(error: PopopxBadgeCreditsError): String = when (error) {
    is PopopxBadgeCreditsError.InsufficientCredits ->
      PopopxRedPacketCopy.glossShortfall(error.required, error.balance)
    PopopxBadgeCreditsError.KeychainUnavailable -> PopopxRedPacketCopy.glossKeychain()
    else -> PopopxRedPacketCopy.glossGeneric()
  }

  fun deliver(packet: PopopxPendingRedPacket, text: String) {
    // Claimed synchronously at the tap, before the coroutine is dispatched: a same-frame second tap
    // (the Retry button, or a confirm flushed twice during the dialog's exit animation) must not
    // hand the same message to the transport twice.
    if (stage is PacketStage.Busy) return
    stage = PacketStage.Busy
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
      val outcome = try {
        // Points are already debited here: dismissing the sheet mid-flight must not cancel the delivery.
        withContext(NonCancellable) { onSendText(text) }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (error: Exception) {
        null
      }
      if (outcome != null) {
        stage = PacketStage.Sent(packet)
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        close()
        onSentItem(outcome.itemId)
      } else {
        stage = PacketStage.Undelivered(packet, text)
      }
    }
  }

  fun performSend(intentAmount: Int, intentNote: String) {
    if (stage is PacketStage.Busy) return
    if (balance < intentAmount) return
    val packet = try {
      credits.sendRedPacket(intentAmount, 1, intentNote, PopopxCreditsCopy.packetSent(intentAmount, 1))
    } catch (error: PopopxBadgeCreditsError) {
      stage = PacketStage.Refused(gloss(error))
      return
    } catch (error: Exception) {
      stage = PacketStage.Refused(PopopxRedPacketCopy.glossKeychain())
      return
    }
    balance = credits.balance
    // A payload that cannot be built = this device's signing key is unavailable right now. The
    // points are already debited, so the order stays in `pendingPackets` and the grace-period
    // refund returns them; nothing here may forget it.
    val payload = PopopxRedPacketPayload.make(packet.packetId, packet.amount, packet.recipientCount, packet.note)
    if (payload == null) {
      stage = PacketStage.Refused(PopopxRedPacketCopy.glossSigning())
      return
    }
    deliver(packet, redPacketMessageText(payload))
  }

  ModalView(close = close, cardScreen = true) {
    Column(
      Modifier
        .fillMaxWidth()
        .statusBarsPadding()
        .navigationBarsPadding()
        .imePadding()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = PopopxSpace.m)
        .padding(top = AppBarHeight * fontSizeSqrtMultiplier, bottom = PopopxSpace.l),
      verticalArrangement = Arrangement.spacedBy(PopopxSpace.m)
    ) {
      AppBarTitle(PopopxRedPacketCopy.title(), withPadding = false, bottomPadding = PopopxSpace.xs)
      Text(PopopxRedPacketCopy.subtitle(destinationName), style = PopopxTypeScale.subheadline, color = MaterialTheme.colors.secondary)

      // Balance on this device
      PopopxSection(title = PopopxRedPacketCopy.balanceTitle(), footnote = PopopxRedPacketCopy.balanceNote()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
          Text(PopopxRedPacketCopy.balanceTitle(), style = PopopxTypeScale.callout, color = MaterialTheme.colors.secondary)
          Spacer(Modifier.weight(1f))
          Text(
            String.format(generalGetString(MR.strings.commerce_credits_amount), balance),
            style = PopopxTypeScale.metric,
            color = MaterialTheme.colors.onBackground
          )
        }
        if (balance < amount) {
          Text(
            String.format(generalGetString(MR.strings.commerce_rp_insufficient_format), amount, balance),
            style = PopopxTypeScale.caption,
            color = PopopxDangerFill,
            modifier = Modifier.padding(top = PopopxSpace.xs)
          )
        }
      }

      // Amount (total) — the four fixed tiers, no free-form entry anywhere.
      PopopxSection(title = PopopxRedPacketCopy.amountTitle(), footnote = PopopxRedPacketCopy.fixedAmounts()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)) {
          PopopxCommerceLimits.RED_PACKET_AMOUNTS.forEach { tier ->
            val selected = tier == amount
            Box(
              Modifier
                .weight(1f)
                .heightIn(min = PopopxSize.hitTarget)
                .clip(RoundedCornerShape(PopopxRadiusControl))
                .clickable(role = Role.RadioButton) { amount = tier },
              contentAlignment = Alignment.Center
            ) {
              Box(
                Modifier
                  .fillMaxWidth()
                  .height(PopopxSpace.xl)
                  .clip(RoundedCornerShape(PopopxRadiusChip))
                  .background(if (selected) PopopxBrand else Color.Transparent),
                contentAlignment = Alignment.Center
              ) {
                Text(
                  PopopxRedPacketCopy.tierTitle(tier),
                  style = PopopxTypeScale.calloutSmall.copy(fontWeight = FontWeight.SemiBold),
                  color = if (selected) PopopxOnBrand else MaterialTheme.colors.secondary,
                  maxLines = 1
                )
              }
            }
          }
        }
      }

      // Note
      PopopxSection(title = PopopxRedPacketCopy.noteTitle(), footnote = PopopxRedPacketCopy.noteFootnote()) {
        OutlinedTextField(
          value = note,
          onValueChange = { value ->
            note = value.take(PopopxCommerceLimits.MAXIMUM_NOTE_CHARACTERS)
          },
          label = { Text(PopopxRedPacketCopy.noteLabel()) },
          placeholder = { Text(PopopxRedPacketCopy.notePrompt()) },
          singleLine = true,
          keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
          shape = RoundedCornerShape(PopopxRadiusControl),
          colors = TextFieldDefaults.outlinedTextFieldColors(
            backgroundColor = PopopxFieldSurface,
            focusedBorderColor = PopopxBrand,
            unfocusedBorderColor = PopopxHairlineStrong,
            cursorColor = PopopxBrand,
          ),
          modifier = Modifier.fillMaxWidth()
        )
      }

      when (val current = stage) {
        is PacketStage.Idle, is PacketStage.Busy -> BoundariesCard()
        is PacketStage.Sent -> {
          // The count follows the receipts and keeps updating; the store is the source, not this screen.
          val claimed = credits.pendingPacket(current.packet.packetId)?.claimedCount ?: current.packet.claimedCount
          ResultCard(
            icon = MR.images.ic_check_circle_filled,
            tint = PopopxSuccessInk,
            headline = PopopxRedPacketCopy.sentHeadline(current.packet.amount, current.packet.recipientCount),
            detail = PopopxRedPacketCopy.sentDetail(current.packet.recipientCount, claimed)
          )
        }
        is PacketStage.Undelivered -> ResultCard(
          icon = MR.images.ic_error_filled,
          tint = PopopxDangerFill,
          headline = PopopxRedPacketCopy.undeliveredHeadline(),
          detail = PopopxRedPacketCopy.undeliveredDetail()
        )
        is PacketStage.Refused -> ResultCard(
          icon = MR.images.ic_error_filled,
          tint = PopopxDangerFill,
          headline = PopopxRedPacketCopy.refusedHeadline(),
          detail = current.gloss
        )
      }

      // Footer, same order as iOS: one primary action, then Close.
      when (val current = stage) {
        is PacketStage.Undelivered -> PopopxPrimaryButton(
          text = PopopxRedPacketCopy.retry(),
          icon = MR.images.ic_replay,
          onClick = { deliver(current.packet, current.text) }
        )
        is PacketStage.Sent -> PopopxSecondaryButton(
          text = PopopxRedPacketCopy.again(),
          icon = MR.images.ic_add,
          onClick = {
            stage = PacketStage.Idle
            note = ""
          }
        )
        is PacketStage.Idle, is PacketStage.Busy, is PacketStage.Refused -> PopopxPrimaryButton(
          text = PopopxRedPacketCopy.send(amount),
          icon = MR.images.ic_redeem,
          enabled = balance >= amount,
          loading = stage is PacketStage.Busy,
          loadingText = PopopxRedPacketCopy.sending(),
          onClick = {
            // Synchronous dialog gate: the alert stack is append-only, so a same-frame double tap
            // would otherwise ask twice — and the second confirm would debit a second packet.
            if (!confirming && balance >= amount) {
              confirming = true
              // The dialog captures the order as it stands now; the debit follows the snapshot,
              // never a later re-read of the pickers behind the dialog.
              val intentAmount = amount
              val intentNote = note.trim()
              AlertManager.shared.showAlertDialog(
                title = PopopxRedPacketCopy.confirmTitle(),
                text = PopopxRedPacketCopy.confirmBody(intentAmount, destinationName),
                confirmText = PopopxRedPacketCopy.confirmAction(),
                onConfirm = {
                  // Read-and-clear in one step: the dialog's own Confirm can be flushed twice
                  // during its exit animation, and only the invocation that still sees the
                  // claim taken gets to debit.
                  if (confirming) {
                    confirming = false
                    performSend(intentAmount, intentNote)
                  }
                },
                dismissText = PopopxRedPacketCopy.cancelAction(),
                onDismiss = { confirming = false },
                onDismissRequest = { confirming = false },
                parseHtml = false,
              )
            }
          }
        )
      }
      TextButton(
        onClick = close,
        modifier = Modifier.fillMaxWidth()
      ) {
        Text(PopopxRedPacketCopy.close(), style = PopopxTypeScale.callout, color = PopopxBrand)
      }
    }
  }
}

@Composable
private fun BoundariesCard() {
  PopopxSection(title = PopopxRedPacketCopy.boundariesTitle(), footnote = PopopxRedPacketCopy.boundariesFootnote()) {
    Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
      Bullet(PopopxRedPacketCopy.fixedAmounts())
      Bullet(PopopxRedPacketCopy.undeliveredBoundary())
      Bullet(String.format(generalGetString(MR.strings.commerce_rp_refund_format), PopopxCommerceLimits.PACKET_CLAIM_GRACE_SECONDS / 86_400))
    }
  }
}

@Composable
private fun Bullet(text: String) {
  Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
    Box(
      Modifier
        .padding(top = 6.dp)
        .size(5.dp)
        .background(PopopxLabelHint, RoundedCornerShape(percent = 50))
    )
    Text(text, style = PopopxTypeScale.caption, color = MaterialTheme.colors.secondary)
  }
}

@Composable
private fun ResultCard(
  icon: ImageResource,
  tint: Color,
  headline: String,
  detail: String,
) {
  PopopxSection {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
      Icon(painterResource(icon), null, Modifier.size(PopopxSize.iconM), tint = tint)
      Text(headline, style = PopopxTypeScale.headline, color = tint)
    }
    Text(
      detail,
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.secondary,
      modifier = Modifier.padding(top = PopopxSpace.xs)
    )
  }
}
