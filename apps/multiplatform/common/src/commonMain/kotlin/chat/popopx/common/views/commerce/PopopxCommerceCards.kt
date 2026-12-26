package chat.popopx.common.views.commerce

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.AlertDialog
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.Divider
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.commerce.PopopxBotActivation
import chat.popopx.common.commerce.PopopxBotInvoice
import chat.popopx.common.commerce.PopopxBotInvoiceStatus
import chat.popopx.common.commerce.PopopxBotOrderToken
import chat.popopx.common.commerce.PopopxBotOrders
import chat.popopx.common.commerce.PopopxBotReceiptState
import chat.popopx.common.commerce.PopopxBotReceiptToken
import chat.popopx.common.commerce.PopopxChannelAccessPayload
import chat.popopx.common.commerce.PopopxCreditGiftPayload
import chat.popopx.common.commerce.PopopxCreditsManager
import chat.popopx.common.commerce.PopopxGiftCardPayload
import chat.popopx.common.commerce.PopopxRedPacketPayload
import chat.popopx.common.commerce.PopopxCommerceLimits
import chat.popopx.common.commerce.PopopxBadgeCreditsError
import chat.popopx.common.commerce.commerceNowMs
import chat.popopx.common.commerce.status
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.signal.PopopxRedemptionOutcome
import chat.popopx.common.signal.PopopxSignalFailure
import chat.popopx.common.signal.PopopxSignalTarget
import chat.popopx.common.signal.PopopxSilentSignalingRouter
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.glass.CommerceSurface as PopopxGlisseCommerceSurface
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassButton
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassMaterial
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassSurface
import chat.popopx.common.ui.theme.PopopxMeshInk
import chat.popopx.common.ui.theme.PopopxSeparator
import chat.popopx.common.ui.theme.PopopxSuccessInk
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.launch
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

// Ported from apps/ios/Shared/Features/BadgeCredits/PopopxCommerceCards.swift (all 680 lines read).
//
// The four cards keep iOS's one structural rule, the one this file exists for: **the first branch is the
// gate**. A card whose signature does not verify never builds a button at all — not a disabled button, not a
// button that refuses when tapped. Anything less would leave "tappable" meaning something other than "the
// thing the issuer signed".
//
// Three measured deviations, all in the same direction (Android shows less than iOS rather than more):
//
//  * iOS's terminal line comes from the ACK payload (`redeemed(period:)` / `redeemedCredits(amount:)`).
//    [PopopxRedemptionOutcome.Completed] carries only a voucher id, because this port's signaling layer refuses
//    to know what a voucher is worth. The number printed here therefore comes from the card's OWN payload —
//    which is the same number, since the signed grant was minted from it, and the vault row is what the ledger
//    spent. A voucher id belongs to exactly one family, so a badge card can never be told a credit number.
//  * iOS's `.failed(error)` glosses `PopopxBadgeCreditsError.errorDescription`. [PopopxSignalFailure] has three
//    named cases and no message text, so KEYCHAIN_UNAVAILABLE falls to the generic sentence; inventing a
//    fourth sentence here would be a second, untranslatable copy of the ledger's own wording.
//  * The subscribe confirmation is a plain two-button dialog, not iOS's `PopopxChannelSubscriptionSheet`:
//    the sheet explains the boundary items (one-way broadcast, local admission gate) and those sentences were
//    not ported with it. What it DOES reproduce is that nothing is deducted until the user confirms, and that
//    the receipt goes back to the publisher.
//
// One deliberate absence: the badge a redemption lights is written by `PopopxBadgeManager.activate(grant:)` on
// iOS, which has no Android counterpart (the badge display tier was not part of this port). The grant IS filed
// in the vault and the voucher IS marked redeemed, so a second tap cannot spend it twice; what is missing is
// the profile mark. Recorded in the commit body, not papered over here.

/** The conversation the card sits in, handed over complete by the mount (router:35-58). */
class PopopxCommerceCardContext(
  /** Null makes the gift card, the credit card and the packet read-only: their reply goes back into this chat. */
  val target: PopopxSignalTarget?,
  val incoming: Boolean,
  /** The threshold card signs its local credential against the conversation's own id (iOS: `chat.chatId`). */
  val chatId: String = "",
  val chatTitle: String = "",
  val isChannel: Boolean = false,
)

/** Which card a text line renders as. Order is iOS's `detect` order: packet, gift, credit gift, channel. */
sealed class PopopxCommerceContent {
  data class Gift(val payload: PopopxGiftCardPayload) : PopopxCommerceContent()
  data class CreditGift(val payload: PopopxCreditGiftPayload) : PopopxCommerceContent()
  data class Packet(val payload: PopopxRedPacketPayload) : PopopxCommerceContent()
  data class Channel(val payload: PopopxChannelAccessPayload) : PopopxCommerceContent()

  /**
   * The payment bot's signed receipt. Appended after Channel: `btcpay` is a host of its own, so no existing
   * branch can claim this line first, and the parser still refuses anything whose signature does not verify.
   */
  data class BotReceipt(val payload: PopopxBotReceiptToken) : PopopxCommerceContent()

  /**
   * The order line this device sent. `popopx://btcpay?kind=order&…` is protocol text, not a sentence, so the
   * sender's own copy renders as the request it is; nothing here is money — the ledger and the bot's signed
   * receipt are.
   */
  data class BotOrderRequest(val order: PopopxBotOrderToken) : PopopxCommerceContent()

  /**
   * The bot's prose order confirmation, parsed by the strict template walker. Unsigned by design (ruling A), so
   * the ledger binding — not the text — is what makes it a money card: [PopopxBotOrders] re-derives the chat,
   * sku and quantity match on every render.
   */
  data class BotInvoice(val invoice: PopopxBotInvoice) : PopopxCommerceContent()

  companion object {
    /**
     * At most one parse can succeed, because the hosts are disjoint, so the order is not a correctness
     * claim (Swift:68-69) — it is kept identical anyway so that a future host that DOES overlap behaves the
     * same on both platforms.
     */
    fun detect(text: String?): PopopxCommerceContent? {
      if (text == null) return null
      PopopxRedPacketPayload.parse(text)?.let { return Packet(it) }
      PopopxGiftCardPayload.parse(text)?.let { return Gift(it) }
      PopopxCreditGiftPayload.parse(text)?.let { return CreditGift(it) }
      PopopxChannelAccessPayload.parse(text)?.let { return Channel(it) }
      PopopxBotReceiptToken.parse(text)?.let { return BotReceipt(it) }
      // The sender's own order line: intercepted before it can draw as raw protocol text (see the card).
      PopopxBotOrderToken.parse(text)?.let { return BotOrderRequest(it) }
      // Preference order as above; the prefix check also keeps the template walker off ordinary messages.
      if (text.startsWith(PopopxBotInvoice.PREFIX)) {
        PopopxBotInvoice.parse(text)?.let { return BotInvoice(it) }
      }
      return null
    }
  }
}

@Composable
fun PopopxCommerceCard(content: PopopxCommerceContent, context: PopopxCommerceCardContext) {
  when (content) {
    is PopopxCommerceContent.Gift -> PopopxGiftCardCard(content.payload, context)
    is PopopxCommerceContent.CreditGift -> PopopxCreditGiftCard(content.payload, context)
    is PopopxCommerceContent.Packet -> PopopxRedPacketCard(content.payload, context)
    is PopopxCommerceContent.Channel -> PopopxChannelAccessCard(content.payload, context)
    is PopopxCommerceContent.BotReceipt -> PopopxBotReceiptCard(content.payload, context)
    is PopopxCommerceContent.BotOrderRequest -> PopopxBotOrderRequestCard(content.order, context)
    is PopopxCommerceContent.BotInvoice -> PopopxBotInvoiceCard(content.invoice, context)
  }
}

// MARK: - Gift card

@Composable
private fun PopopxGiftCardCard(payload: PopopxGiftCardPayload, context: PopopxCommerceCardContext) {
  val credits = PopopxCreditsManager.shared
  val router = PopopxSilentSignalingRouter.shared
  var opening by remember(payload.voucherId) { mutableStateOf(false) }
  // Only the "fails on the spot" kinds live here. Once the request is out, the terminal state comes from
  // `outcomesByVoucher`, and the two sources never cover each other up (Swift:179-181).
  // Seed from the persisted replay guard so a process restart keeps the redeemed state even before
  // any router outcome is observed again.
  var immediate by remember(payload.voucherId) {
    mutableStateOf<PopopxRedemptionOutcome?>(
      if (credits.hasRedeemed(payload.voucherId)) PopopxRedemptionOutcome.Completed(payload.voucherId) else null
    )
  }
  LaunchedEffect(Unit) { credits.loadIfNeeded() }

  CommerceSurface {
    CommerceHeader(
      MR.images.ic_id_card,
      stringResource(MR.strings.commerce_badge_days_product, payload.period.days, stringResource(MR.strings.commerce_badge_product_name)),
      if (payload.note.isEmpty()) stringResource(if (context.incoming) MR.strings.commerce_gift_caption else MR.strings.commerce_gift_caption_sent) else stringResource(MR.strings.commerce_note_format, payload.note),
      PopopxMeshInk,
    )
    Divider(Modifier.fillMaxWidth(), thickness = 0.5.dp, color = PopopxSeparator)
    val contactId = (context.target as? PopopxSignalTarget.Contact)?.chatId
    val outcome = immediate ?: router.outcomesByVoucher[payload.voucherId]
    when {
      // Only a card this device minted can be signature-checked here: `verifySelfIssued` verifies against the
      // local key, so every card from another device would fail it. An incoming card's authenticity is the
      // encrypted channel it arrived on and the giver-signed ACK, never this branch.
      !context.incoming && !payload.isSignatureValid ->
        CommerceNote(MR.images.ic_error, stringResource(MR.strings.commerce_rejected), MaterialTheme.colors.error)
      credits.hasRedeemed(payload.voucherId) ->
        CommerceNote(MR.images.ic_check_circle_filled, stringResource(MR.strings.commerce_redeemed_here), MaterialTheme.colors.primary)
      !context.incoming ->
        CommerceNote(MR.images.ic_arrow_outward, stringResource(MR.strings.commerce_sent_by_you), MaterialTheme.colors.onSurface.copy(alpha = 0.6f))
      context.target == null ->
        CommerceNote(MR.images.ic_visibility, stringResource(MR.strings.commerce_read_only), MaterialTheme.colors.onSurface.copy(alpha = 0.6f))
      contactId == null ->
        // Gift-card ACKs are accounted by chatId, so a second person in the group would settle somebody
        // else's entry; the router refuses the leg at its own entry too (Swift:208-210).
        CommerceNote(MR.images.ic_group, stringResource(MR.strings.commerce_group_unsupported), MaterialTheme.colors.onSurface.copy(alpha = 0.6f))
      outcome is PopopxRedemptionOutcome.Completed ->
        CommerceNote(
          MR.images.ic_check_circle_filled,
          stringResource(MR.strings.commerce_badge_redeemed_days, payload.period.days),
          PopopxSuccessInk,
        )
      outcome is PopopxRedemptionOutcome.Failed ->
        CommerceNote(MR.images.ic_error, commerceGloss(outcome.reason, false), MaterialTheme.colors.error)
      else -> CommerceActionButton(
        label = if (opening) stringResource(MR.strings.commerce_sending) else stringResource(MR.strings.commerce_redeem),
        loading = opening,
      ) {
        opening = true
        immediate = null
        val result = router.redeemInChat(payload.voucherId, contactId)
        // `Initiated` is not a redemption: it only means the REQ went out, so the line stays a button.
        if (result !is PopopxRedemptionOutcome.Initiated) immediate = result
        opening = false
      }
    }
  }
}

// MARK: - Compute-credit gift card

@Composable
private fun PopopxCreditGiftCard(payload: PopopxCreditGiftPayload, context: PopopxCommerceCardContext) {
  val credits = PopopxCreditsManager.shared
  val router = PopopxSilentSignalingRouter.shared
  var opening by remember(payload.voucherId) { mutableStateOf(false) }
  var immediate by remember(payload.voucherId) {
    mutableStateOf<PopopxRedemptionOutcome?>(
      if (credits.hasRedeemed(payload.voucherId)) PopopxRedemptionOutcome.Completed(payload.voucherId) else null
    )
  }
  LaunchedEffect(Unit) { credits.loadIfNeeded() }

  CommerceSurface {
    CommerceHeader(
      MR.images.ic_bolt_filled,
      stringResource(MR.strings.commerce_credit_title),
      if (payload.note.isEmpty()) stringResource(if (context.incoming) MR.strings.commerce_credit_caption else MR.strings.commerce_credit_caption_sent) else stringResource(MR.strings.commerce_note_format, payload.note),
      PopopxMeshInk,
    )
    CommerceAmount(payload.creditsAmount)
    Divider(Modifier.fillMaxWidth(), thickness = 0.5.dp, color = PopopxSeparator)
    val contactId = (context.target as? PopopxSignalTarget.Contact)?.chatId
    val outcome = immediate ?: router.outcomesByVoucher[payload.voucherId]
    when {
      // Only a card this device minted can be signature-checked here: `verifySelfIssued` verifies against the
      // local key, so every card from another device would fail it. An incoming card's authenticity is the
      // encrypted channel it arrived on and the giver-signed ACK, never this branch.
      !context.incoming && !payload.isSignatureValid ->
        CommerceNote(MR.images.ic_error, stringResource(MR.strings.commerce_rejected), MaterialTheme.colors.error)
      credits.hasRedeemed(payload.voucherId) ->
        CommerceNote(MR.images.ic_check_circle_filled, stringResource(MR.strings.commerce_redeemed_here), MaterialTheme.colors.primary)
      !context.incoming ->
        CommerceNote(MR.images.ic_arrow_outward, stringResource(MR.strings.commerce_sent_by_you), MaterialTheme.colors.onSurface.copy(alpha = 0.6f))
      context.target == null ->
        CommerceNote(MR.images.ic_visibility, stringResource(MR.strings.commerce_read_only), MaterialTheme.colors.onSurface.copy(alpha = 0.6f))
      contactId == null ->
        CommerceNote(MR.images.ic_group, stringResource(MR.strings.commerce_credit_group_unsupported), MaterialTheme.colors.onSurface.copy(alpha = 0.6f))
      outcome is PopopxRedemptionOutcome.Completed ->
        CommerceNote(
          MR.images.ic_check_circle_filled,
          stringResource(MR.strings.commerce_credit_redeemed_amount, payload.creditsAmount),
          PopopxSuccessInk,
        )
      outcome is PopopxRedemptionOutcome.Failed ->
        CommerceNote(MR.images.ic_error, commerceGloss(outcome.reason, true), MaterialTheme.colors.error)
      else -> CommerceActionButton(
        label = if (opening) stringResource(MR.strings.commerce_sending) else stringResource(MR.strings.commerce_redeem),
        loading = opening,
      ) {
        opening = true
        immediate = null
        val result = router.redeemCreditInChat(payload.voucherId, contactId)
        if (result !is PopopxRedemptionOutcome.Initiated) immediate = result
        opening = false
      }
    }
  }
}

// MARK: - Red packet

@Composable
private fun PopopxRedPacketCard(payload: PopopxRedPacketPayload, context: PopopxCommerceCardContext) {
  val credits = PopopxCreditsManager.shared
  val router = PopopxSilentSignalingRouter.shared
  var opening by remember(payload.packetId) { mutableStateOf(false) }
  var opened by remember(payload.packetId) { mutableStateOf(credits.hasClaimed(payload.packetId)) }
  // Lives for the life of the process only, exactly as iOS says: "was the receipt delivered" has no locally
  // persistable criterion, so a restart stops prompting rather than pretending to know (Swift:23-26).
  var receiptStuck by remember(payload.packetId) { mutableStateOf(false) }
  var resending by remember(payload.packetId) { mutableStateOf(false) }
  LaunchedEffect(Unit) { credits.loadIfNeeded() }
  val scope = rememberCoroutineScope()

  CommerceSurface {
    CommerceHeader(
      MR.images.ic_bolt_filled,
      stringResource(MR.strings.commerce_packet_title),
      if (payload.note.isEmpty()) stringResource(if (context.incoming) MR.strings.commerce_packet_caption else MR.strings.commerce_packet_caption_sent) else stringResource(MR.strings.commerce_note_format, payload.note),
      MaterialTheme.colors.error,
    )
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
      Text(
        stringResource(MR.strings.commerce_credits_amount, payload.amount),
        fontSize = 13.sp,
        color = MaterialTheme.colors.onSurface,
      )
      Text(
        if (payload.recipients > 1) stringResource(MR.strings.commerce_packet_split, payload.recipients)
        else stringResource(MR.strings.commerce_packet_single),
        fontSize = 13.sp,
        color = MaterialTheme.colors.onSurface.copy(alpha = 0.6f),
      )
    }
    Divider(Modifier.fillMaxWidth(), thickness = 0.5.dp, color = PopopxSeparator)
    val share = payload.amountPerRecipient
    val pending = credits.pendingPacket(payload.packetId)
    when {
      // The self-signature only exists on the minting device (`verifySelfIssued`); the tier and even-split
      // gates below still apply to every packet, because they bound what this device would credit itself.
      (!context.incoming && !payload.isSelfSignatureValid) || !payload.isAmountAuthorized || share == null ->
        // An even split that is not even is a forgery, not a rounding case (Swift:412).
        CommerceNote(MR.images.ic_error, stringResource(MR.strings.commerce_rejected), MaterialTheme.colors.error)
      credits.hasClaimed(payload.packetId) || opened -> {
        CommerceNote(
          MR.images.ic_check_circle_filled,
          stringResource(MR.strings.commerce_packet_claimed, share),
          PopopxSuccessInk,
        )
        if (receiptStuck) {
          TextButton(
            enabled = !resending,
            onClick = {
              // Claimed synchronously: a double tap would send the receipt twice before the
              // first coroutine even starts (iOS round, bubble re-entry class).
              if (resending) return@TextButton
              resending = true
              scope.launch {
                try {
                  val delivered = context.target?.let {
                    router.sendRedPacketReceipt(payload.packetId, it)
                  } == true
                  receiptStuck = !delivered
                } finally {
                  resending = false
                }
              }
            },
          ) {
            if (resending) {
              CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = MaterialTheme.colors.primary)
              Spacer(Modifier.width(6.dp))
            }
            Text(stringResource(MR.strings.commerce_packet_resend_receipt), fontSize = 13.sp)
          }
        }
      }
      // The one you sent cannot be opened by you: sending already deducted the credits, so a tappable
      // "open" on this device's own timeline would charge once and pay a share to the same person.
      !context.incoming -> {
        val sent = pending
        if (sent != null) {
          CommerceNote(
            if (sent.isFullyClaimed) MR.images.ic_check_circle_filled else MR.images.ic_schedule,
            stringResource(MR.strings.commerce_packet_sent, sent.claimedCount, sent.recipientCount),
            MaterialTheme.colors.onSurface.copy(alpha = 0.6f),
          )
        } else {
          // Somebody else's packet id means nothing on this device: no share count is invented for it.
          CommerceNote(MR.images.ic_arrow_outward, stringResource(MR.strings.commerce_sent_by_you), MaterialTheme.colors.onSurface.copy(alpha = 0.6f))
        }
      }
      context.target == null ->
        CommerceNote(MR.images.ic_visibility, stringResource(MR.strings.commerce_read_only), MaterialTheme.colors.onSurface.copy(alpha = 0.6f))
      else -> CommerceActionButton(
        label = if (opening) stringResource(MR.strings.commerce_sending) else stringResource(MR.strings.commerce_packet_open),
        loading = opening,
      ) {
        opening = true
        // Credit first, then the receipt: the share belongs to the opener, and the receipt only decides how
        // much the sender is refunded — it must never decide whether this credit lands (Swift:467).
        val credited = try {
          credits.claimRedPacket(payload.packetId, share, payload.note)
        } catch (e: PopopxBadgeCreditsError) {
          false
        }
        if (credited) {
          opened = true
          val delivered = context.target?.let { router.sendRedPacketReceipt(payload.packetId, it) } == true
          receiptStuck = !delivered
        } else {
          // Blocked by the replay guard: show it as opened and do not send a second receipt.
          opened = true
        }
        opening = false
      }
    }
  }
}

// MARK: - Channel subscription threshold

@Composable
private fun PopopxChannelAccessCard(payload: PopopxChannelAccessPayload, context: PopopxCommerceCardContext) {
  val credits = PopopxCreditsManager.shared
  val router = PopopxSilentSignalingRouter.shared
  val scope = rememberCoroutineScope()
  var confirming by remember(context.chatId) { mutableStateOf(false) }
  var subscribing by remember(context.chatId) { mutableStateOf(false) }
  var failed by remember(context.chatId) { mutableStateOf(false) }
  var refresh by remember(context.chatId) { mutableStateOf(0) }
  LaunchedEffect(Unit) { credits.loadIfNeeded() }

  CommerceSurface {
    CommerceHeader(
      if (context.incoming) MR.images.ic_lock_filled else MR.images.ic_lock_open_right,
      stringResource(MR.strings.commerce_channel_headline),
      stringResource(MR.strings.commerce_channel_caption, commerceDay(payload.publishedAtMs)),
      MaterialTheme.colors.primary,
    )
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
      Text(
        stringResource(MR.strings.commerce_credits_amount, payload.price),
        fontSize = 13.sp,
        color = MaterialTheme.colors.onSurface,
      )
      Text(
        stringResource(MR.strings.commerce_channel_per_period, (PopopxCommerceLimits.CHANNEL_TICKET_SECONDS / 86_400).toInt()),
        fontSize = 13.sp,
        color = MaterialTheme.colors.onSurface.copy(alpha = 0.6f),
      )
    }
    Divider(Modifier.fillMaxWidth(), thickness = 0.5.dp, color = PopopxSeparator)
    // `refresh` is read so a settle that wrote a ticket repaints this row without any polling.
    val ticket = if (refresh >= 0) credits.validTicket(context.chatId) else null
    when {
      !payload.isPriceAuthorized ->
        CommerceNote(MR.images.ic_error, stringResource(MR.strings.commerce_channel_price_rejected), MaterialTheme.colors.error)
      !payload.isIssuerSignatureValid ->
        CommerceNote(MR.images.ic_error, stringResource(MR.strings.commerce_channel_rejected), MaterialTheme.colors.error)
      // The publisher's own copy: this branch neither deducts nor has a ticket to look at.
      !context.incoming ->
        CommerceNote(MR.images.ic_arrow_outward, stringResource(MR.strings.commerce_channel_published), MaterialTheme.colors.onSurface.copy(alpha = 0.6f))
      // An empty conversation id would sign a credential keyed on "": one deduction would then read as
      // subscribed in every channel. Read-only is the honest answer (Swift:568-571).
      context.chatId.isEmpty() ->
        CommerceNote(MR.images.ic_visibility, stringResource(MR.strings.commerce_channel_read_only), MaterialTheme.colors.onSurface.copy(alpha = 0.6f))
      // This guard MUST stay above the deduction: a forged `popopx://channel` pasted into a direct chat
      // would otherwise spend credits right there (Swift:572-575).
      !context.isChannel ->
        CommerceNote(MR.images.ic_error, stringResource(MR.strings.commerce_channel_not_a_channel), MaterialTheme.colors.error)
      credits.channelIssuerConflict(context.chatId, payload.issuerPublicKeyBase64URL) ->
        CommerceNote(MR.images.ic_error, stringResource(MR.strings.commerce_channel_issuer_mismatch), MaterialTheme.colors.error)
      failed ->
        CommerceNote(MR.images.ic_error, stringResource(MR.strings.commerce_gloss_generic), MaterialTheme.colors.error)
      ticket != null -> {
        CommerceNote(
          MR.images.ic_check_circle_filled,
          stringResource(MR.strings.commerce_channel_active_until, commerceDay(ticket.expiresAtMs)),
          PopopxSuccessInk,
        )
        CommerceActionButton(stringResource(MR.strings.commerce_channel_renew), loading = false) { confirming = true }
      }
      else -> CommerceActionButton(stringResource(MR.strings.commerce_channel_subscribe), loading = false, primary = true) { confirming = true }
    }
  }

  if (confirming) {
    AlertDialog(
      onDismissRequest = { confirming = false },
      title = { Text(stringResource(MR.strings.commerce_channel_subscribe)) },
      text = {
        Text(
          stringResource(MR.strings.commerce_credits_amount, payload.price) +
            " " + stringResource(MR.strings.commerce_channel_per_period, (PopopxCommerceLimits.CHANNEL_TICKET_SECONDS / 86_400).toInt())
        )
      },
      confirmButton = {
        // Read in composition, used in the coroutine: `stringResource` is a composable call, and the ledger's
        // note is written once into the entry and never re-read, so capturing it here is what iOS's sheet does.
        val subscribeNote = stringResource(MR.strings.commerce_channel_headline)
        TextButton(onClick = {
          // Claimed synchronously: the dialog closes on this tap, and a second tap landing
          // during the dismissal must not deduct the subscription price twice.
          if (subscribing) return@TextButton
          subscribing = true
          confirming = false
          scope.launch {
            try {
              val settled = try {
                val ticket = credits.subscribeToChannel(
                  channelId = context.chatId,
                  channelTitle = context.chatTitle,
                  price = payload.price,
                  issuerPublicKeyBase64URL = payload.issuerPublicKeyBase64URL,
                  note = subscribeNote,
                )
                // The publisher gets the paid receipt; a missing target means nobody to tell, which is not a
                // reason to hold back the local ticket.
                val groupId = (context.target as? PopopxSignalTarget.Group)?.chatId
                if (groupId != null) {
                  router.sendChannelPaymentReceipt(
                    channelId = groupId,
                    credits = payload.price,
                    txHash = ticket.transactionId,
                    target = context.target,
                  )
                }
                true
              } catch (e: PopopxBadgeCreditsError) {
                false
              }
              failed = !settled
              refresh += 1
            } finally {
              subscribing = false
            }
          }
        }) { Text(stringResource(MR.strings.confirm_verb)) }
      },
      dismissButton = {
        TextButton(onClick = { confirming = false }) { Text(stringResource(MR.strings.cancel_verb)) }
      },
    )
  }
}

// MARK: - Payment-bot receipt

/**
 * The bot's signed receipt with the one money-moving button in this file that has no counterpart on iOS yet.
 *
 * The gate order is the ledger's own (`PopopxBotOrders.activate`): signature against the carried key first, then
 * "did THIS device place an order with this nonce", then "is that order attached to THIS chat", then sku and
 * quantity agreement, then still-open. The card merely renders [PopopxBotOrders.receiptState], so a forwarding
 * or a second card of the same order can never build a live button in the wrong place.
 *
 * After activation the ledger row is the durable truth, and the card says exactly that on a later launch. What
 * a launch cannot know is *which* entitlement the tap produced; [activation] remembers it for this sitting so the
 * first tap can say "badge active until …" or "points credited, balance …" instead of only "already consumed".
 */
@Composable
private fun PopopxBotReceiptCard(payload: PopopxBotReceiptToken, context: PopopxCommerceCardContext) {
  val orders = PopopxBotOrders.shared
  val creditsNote = stringResource(MR.strings.commerce_bot_ledger_note)
  var activation by remember(payload.signature) { mutableStateOf<PopopxBotActivation?>(null) }
  val contactId = (context.target as? PopopxSignalTarget.Contact)?.chatId
  val state = orders.receiptState(payload, contactId)
  val sku = payload.sku
  val amountLine = when {
    sku.isBadge -> stringResource(
      MR.strings.commerce_badge_days_product,
      (sku.period?.days ?: 0) * payload.quantity,
      stringResource(MR.strings.commerce_badge_product_name),
    )
    else -> stringResource(MR.strings.commerce_credits_amount, (sku.creditsAmount ?: 0) * payload.quantity)
  }

  CommerceSurface {
    CommerceHeader(MR.images.ic_redeem, stringResource(MR.strings.commerce_bot_receipt_title), amountLine, PopopxMeshInk)
    // The reference the bot keeps: the one id a support conversation about this payment can be held against.
    Text(
      stringResource(MR.strings.commerce_bot_receipt_tx, payload.txId),
      fontSize = 13.sp,
      color = MaterialTheme.colors.onSurface.copy(alpha = 0.6f),
    )
    // Identity, not validity: this marks the official online signer's key. An unlisted key still verifies the old
    // way (backward compatibility) and simply carries no marker; the note never appears over a failed signature.
    if (payload.isTrustedIssuer && payload.isIssuerSignatureValid) {
      CommerceNote(
        MR.images.ic_check_circle_filled,
        stringResource(MR.strings.commerce_bot_receipt_official, payload.issuerFingerprint ?: ""),
        PopopxSuccessInk,
      )
    }
    Divider(Modifier.fillMaxWidth(), thickness = 0.5.dp, color = PopopxSeparator)
    when {
      !context.incoming ->
        CommerceNote(MR.images.ic_arrow_outward, stringResource(MR.strings.commerce_sent_by_you), MaterialTheme.colors.onSurface.copy(alpha = 0.6f))
      state is PopopxBotReceiptState.InvalidSignature ->
        CommerceNote(MR.images.ic_error, stringResource(MR.strings.commerce_bot_receipt_invalid), MaterialTheme.colors.error)
      state is PopopxBotReceiptState.UnknownOrder ->
        CommerceNote(MR.images.ic_error, stringResource(MR.strings.commerce_bot_receipt_unknown), MaterialTheme.colors.error)
      context.target == null ->
        CommerceNote(MR.images.ic_visibility, stringResource(MR.strings.commerce_read_only), MaterialTheme.colors.onSurface.copy(alpha = 0.6f))
      state is PopopxBotReceiptState.WrongChat ->
        CommerceNote(MR.images.ic_error, stringResource(MR.strings.commerce_bot_receipt_wrong_chat), MaterialTheme.colors.error)
      state is PopopxBotReceiptState.OrderMismatch ->
        CommerceNote(MR.images.ic_error, stringResource(MR.strings.commerce_rejected), MaterialTheme.colors.error)
      state is PopopxBotReceiptState.AlreadyActivated -> when (val done = activation) {
        is PopopxBotActivation.BadgeActivated -> CommerceNote(
          MR.images.ic_check_circle_filled,
          stringResource(MR.strings.commerce_bot_badge_activated_until, commerceDay(done.record.expiresAtMs)),
          PopopxSuccessInk,
        )
        is PopopxBotActivation.CreditsCredited -> CommerceNote(
          MR.images.ic_check_circle_filled,
          stringResource(MR.strings.commerce_bot_credits_credited, done.creditedAmount, done.balance),
          PopopxSuccessInk,
        )
        else -> CommerceNote(
          MR.images.ic_check_circle_filled,
          stringResource(MR.strings.commerce_bot_receipt_activated_at, commerceDay(state.activatedAtMs)),
          PopopxSuccessInk,
        )
      }
      else -> {
        val id = contactId
        if (id == null) {
          // The order row is keyed by the direct chat it was placed in; a group or channel is never that chat.
          CommerceNote(MR.images.ic_group, stringResource(MR.strings.commerce_group_unsupported), MaterialTheme.colors.onSurface.copy(alpha = 0.6f))
        } else {
          Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (activation is PopopxBotActivation.Failed) {
              CommerceNote(MR.images.ic_error, stringResource(MR.strings.commerce_gloss_generic), MaterialTheme.colors.error)
            }
            CommerceActionButton(stringResource(MR.strings.commerce_bot_activate), loading = false) {
              activation = orders.activate(payload, id, creditsNote = creditsNote)
            }
          }
        }
      }
    }
  }
}

// MARK: - Payment-bot order request

/**
 * The order line this device sent, as the request it is: period name, quantity and the nonce short code,
 * followed by the status the next bot message will complete. The wire string exists for the bot to parse,
 * not for a person to read, so the chat draws this card in its place; the card itself can move nothing —
 * the ledger and the signed receipt do that.
 */
@Composable
private fun PopopxBotOrderRequestCard(order: PopopxBotOrderToken, context: PopopxCommerceCardContext) {
  val title = when {
    order.sku.isBadge -> stringResource(
      MR.strings.commerce_badge_days_product,
      order.sku.period?.days ?: 0,
      stringResource(MR.strings.commerce_badge_product_name),
    )
    else -> stringResource(MR.strings.commerce_credits_amount, order.sku.creditsAmount ?: 0)
  }
  CommerceSurface {
    CommerceHeader(MR.images.ic_send, title, stringResource(MR.strings.commerce_bot_order_request_title), PopopxMeshInk)
    Text(
      stringResource(MR.strings.commerce_bot_order_quantity, order.quantity),
      fontSize = 13.sp,
      color = MaterialTheme.colors.onSurface.copy(alpha = 0.6f),
    )
    Text(
      stringResource(MR.strings.commerce_bot_order_ref, order.shortReference),
      fontSize = 13.sp,
      color = MaterialTheme.colors.onSurface.copy(alpha = 0.6f),
    )
    Divider(Modifier.fillMaxWidth(), thickness = 0.5.dp, color = PopopxSeparator)
    if (context.incoming) {
      // Never reached on the live path (the bot does not echo order lines); a pasted token is readable only.
      CommerceNote(MR.images.ic_visibility, stringResource(MR.strings.commerce_read_only), MaterialTheme.colors.onSurface.copy(alpha = 0.6f))
    } else {
      CommerceNote(
        MR.images.ic_arrow_outward,
        stringResource(MR.strings.commerce_bot_order_sent),
        MaterialTheme.colors.onSurface.copy(alpha = 0.6f),
      )
    }
  }
}

// MARK: - Payment-bot order invoice

/**
 * The bot's prose order confirmation as a native card. The text carries no signature, so the card's authority is
 * the ledger row matched to it ([PopopxBotOrders.bindInvoice]: same chat, same sku and quantity, oldest unmatched,
 * seven-day window); without a row it still shows the amount (that is BTCPay's quote, just unsigned) but offers
 * only the checkout link, never the native pay sheet.
 *
 * Binding happens in the inbound observer before this composable first renders on the live path; the
 * [LaunchedEffect] covers history cards that were never seen by the observer (app restart, chat re-open).
 */
@Composable
private fun PopopxBotInvoiceCard(invoice: PopopxBotInvoice, context: PopopxCommerceCardContext) {
  val orders = PopopxBotOrders.shared
  val contactId = (context.target as? PopopxSignalTarget.Contact)?.chatId
  if (context.incoming && contactId != null) {
    LaunchedEffect(invoice.invoiceId, contactId) { orders.bindInvoice(invoice, contactId) }
  }
  val status = invoice.status(orders.orderForInvoice(invoice.invoiceId), commerceNowMs())
  val title = when {
    invoice.sku.isBadge -> stringResource(
      MR.strings.commerce_badge_days_product,
      (invoice.sku.period?.days ?: 0) * invoice.quantity,
      stringResource(MR.strings.commerce_badge_product_name),
    )
    else -> stringResource(MR.strings.commerce_credits_amount, (invoice.sku.creditsAmount ?: 0) * invoice.quantity)
  }
  val sats = invoice.sats
  val btcText = invoice.btcText

  CommerceSurface {
    CommerceHeader(MR.images.ic_redeem, title, stringResource(MR.strings.commerce_bot_invoice_order, invoice.invoiceId), PopopxMeshInk)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
      Text(
        "${invoice.amountText} ${invoice.currency}",
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colors.onSurface,
      )
      if (sats != null && btcText != null) {
        Text(
          "$btcText BTC · ${stringResource(MR.strings.commerce_bot_pay_sats, sats.toString())}",
          fontSize = 13.sp,
          color = MaterialTheme.colors.onSurface.copy(alpha = 0.6f),
        )
      }
    }
    invoice.expiresAtMs?.let {
      Text(
        stringResource(MR.strings.commerce_bot_invoice_pay_before, commerceDay(it)),
        fontSize = 13.sp,
        color = MaterialTheme.colors.onSurface.copy(alpha = 0.6f),
      )
    }
    Divider(Modifier.fillMaxWidth(), thickness = 0.5.dp, color = PopopxSeparator)
    when {
      !context.incoming ->
        CommerceNote(MR.images.ic_arrow_outward, stringResource(MR.strings.commerce_sent_by_you), MaterialTheme.colors.onSurface.copy(alpha = 0.6f))
      status is PopopxBotInvoiceStatus.Activated -> CommerceNote(
        MR.images.ic_check_circle_filled,
        stringResource(
          if (invoice.sku.isBadge) MR.strings.commerce_bot_invoice_paid else MR.strings.commerce_bot_invoice_paid_credits
        ),
        PopopxSuccessInk,
      )
      context.target == null ->
        CommerceNote(MR.images.ic_visibility, stringResource(MR.strings.commerce_read_only), MaterialTheme.colors.onSurface.copy(alpha = 0.6f))
      contactId == null ->
        CommerceNote(MR.images.ic_group, stringResource(MR.strings.commerce_group_unsupported), MaterialTheme.colors.onSurface.copy(alpha = 0.6f))
      status is PopopxBotInvoiceStatus.Expired ->
        CommerceNote(MR.images.ic_error, stringResource(MR.strings.commerce_bot_invoice_expired), MaterialTheme.colors.onSurface.copy(alpha = 0.6f))
      status is PopopxBotInvoiceStatus.Unbound -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        CommerceNote(
          MR.images.ic_error,
          stringResource(MR.strings.commerce_bot_invoice_unbound),
          MaterialTheme.colors.onSurface.copy(alpha = 0.6f),
        )
        CommerceActionButton(stringResource(MR.strings.commerce_bot_pay_checkout), loading = false) {
          showPopopxBotCheckoutSheet(invoice)
        }
      }
      else -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (invoice.methods.isEmpty() && invoice.paymentChannels.isEmpty()) {
          // No usable payment link or SHKeeper channel means the native sheet would hold only the checkout fallback.
          CommerceActionButton(stringResource(MR.strings.commerce_bot_pay_checkout), loading = false, primary = true) {
            showPopopxBotCheckoutSheet(invoice)
          }
        } else {
          CommerceActionButton(stringResource(MR.strings.commerce_bot_invoice_pay), loading = false, primary = true) {
            showPopopxBotPaymentSheet(invoice)
          }
        }
      }
    }
  }
}

// MARK: - Shared surface

/**
 * The cards bring their own surface and do not take the bubble's ink (Swift:102-120): "something you can tap"
 * has to read differently from the plain text around it, which is why it carries its own fill and a hairline
 * stroke instead of swapping text colour with the sent/received side.
 */
@Composable
internal fun CommerceSurface(content: @Composable ColumnScope.() -> Unit) {
  if (appPlatform.isAndroid) {
    LiquidGlassSurface(
      modifier = Modifier.fillMaxWidth(),
      material = LiquidGlassMaterial.Frosted,
      cornerRadius = 16.dp,
      contentPadding = PaddingValues(15.dp),
    ) {
      Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(PopopxSpace.s),
        content = content,
      )
    }
    return
  }
  // Desktop keeps the legacy surface constants so its snapshot baselines stay byte-identical.
  PopopxGlisseCommerceSurface(modifier = Modifier.fillMaxWidth(), content = content)
}

@Composable
internal fun CommerceHeader(icon: ImageResource, title: String, caption: String, ink: Color) {
  // iOS's header (PopopxCommerceCards.swift:122-146): a bare tinted glyph beside an emphasis title over a
  // footnote caption — no chip, because these cards are already a surface of their own.
  Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    Icon(painterResource(icon), null, Modifier.size(18.dp), tint = ink)
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(title, style = MaterialTheme.typography.body1, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colors.onSurface)
      Text(caption, fontSize = 13.sp, color = MaterialTheme.colors.onSurface.copy(alpha = 0.6f))
    }
  }
}

/** The refused/settled line: one icon and one sentence, never a red block — "expired" is an ordinary state. */
@Composable
internal fun CommerceNote(icon: ImageResource, text: String, ink: Color) {
  Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
    Icon(painterResource(icon), null, Modifier.size(14.dp), tint = ink)
    Text(text, fontSize = 13.sp, color = ink, modifier = Modifier.weight(1f))
  }
}

@Composable
private fun CommerceAmount(amount: Int) {
  // iOS prints the face value in `PopopxType.metric` (footnote, tabular digits, :296-300): the number is a
  // figure in a sentence, not a headline.
  Text(
    stringResource(MR.strings.commerce_credits_amount, amount),
    fontSize = 13.sp,
    color = MaterialTheme.colors.onSurface,
  )
}

/**
 * The card's only action row. [onTap] is suspend because the router call it makes is: the host FFI hop must not
 * run on the composition thread, and the button must not report "sent" from a thread that never waited for it.
 * [loading] disables the button rather than hiding it, so the row cannot jump while the REQ is in flight.
 */
@Composable
internal fun CommerceActionButton(label: String, loading: Boolean, primary: Boolean = false, onTap: suspend () -> Unit) {
  val scope = rememberCoroutineScope()
  // The claim is taken synchronously at the tap: `loading` is the caller's state and only flips
  // once the coroutine runs, so without this a same-frame second tap would spend or send twice.
  var firing by remember { mutableStateOf(false) }
  val busy = loading || firing
  if (appPlatform.isAndroid) {
    LiquidGlassButton(
      text = label,
      onClick = {
        if (firing) return@LiquidGlassButton
        firing = true
        scope.launch {
          try {
            onTap()
          } finally {
            firing = false
          }
        }
      },
      modifier = Modifier.fillMaxWidth(),
      enabled = !busy,
      loading = busy,
      loadingText = stringResource(MR.strings.loading_signing_sending),
      material = LiquidGlassMaterial.Frosted,
      tint = if (primary) MaterialTheme.colors.primary else null,
      contentColor = if (primary) MaterialTheme.colors.onPrimary else MaterialTheme.colors.onSurface,
    )
    return
  }
  val shape = RoundedCornerShape(12.dp)
  val fill = if (primary) MaterialTheme.colors.primary else MaterialTheme.colors.surface
  val ink = if (primary) MaterialTheme.colors.onPrimary else MaterialTheme.colors.onSurface
  // iOS's `PopopxButton` secondary/primary roles (:100-117 of PopopxControls.swift): 12dp round,
  // 48dp minimum touch target on Android, emphasis label, secondary outlined rather than a second bar.
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = PopopxSize.hitTarget)
      .clip(shape)
      .background(fill)
      .then(if (primary) Modifier else Modifier.border(1.dp, PopopxLabelHint, shape))
      .then(if (busy) Modifier else Modifier.clickable {
        // Entry guard on the latch itself: two taps within one frame both see the clickable that
        // the previous composition attached (`busy` is stale), and without this read the second
        // tap would launch a second redeem that iOS's `guard !opening` refuses.
        if (firing) return@clickable
        firing = true
        scope.launch {
          try {
            onTap()
          } finally {
            firing = false
          }
        }
      })
      .alpha(if (busy) 0.45f else 1f)
      .padding(horizontal = 16.dp, vertical = 12.dp),
    horizontalArrangement = Arrangement.Center,
    verticalAlignment = Alignment.CenterVertically
  ) {
    if (busy) {
      CircularProgressIndicator(
        modifier = Modifier.size(14.dp),
        strokeWidth = 2.dp,
        color = ink
      )
      Spacer(Modifier.width(6.dp))
    }
    Text(
      if (busy) stringResource(MR.strings.loading_signing_sending) else label,
      fontSize = 16.sp,
      fontWeight = FontWeight.SemiBold,
      color = ink,
      maxLines = 1
    )
  }
}

/** The ACK glosses, from iOS's `gloss(_:)` tables; credit cards get their own unavailable sentence. */
@Composable
private fun commerceGloss(reason: PopopxSignalFailure, credit: Boolean): String = when (reason) {
  PopopxSignalFailure.CONNECTION_UNAVAILABLE -> stringResource(MR.strings.commerce_gloss_unreachable)
  PopopxSignalFailure.SIGNAL_REJECTED -> stringResource(MR.strings.commerce_rejected)
  PopopxSignalFailure.KEYCHAIN_UNAVAILABLE ->
    if (credit) stringResource(MR.strings.commerce_credit_voucher_unavailable) else stringResource(MR.strings.commerce_gloss_generic)
}

/**
 * iOS prints these dates through `PopopxCommerceFormat.date`, a locale-aware formatter. The common source set
 * has no locale formatter that both targets compile, so the card prints an unambiguous ISO day instead — the
 * same string on every device, which is the property that matters for "when did this expire".
 */
internal fun commerceDay(epochMs: Long): String {
  val local = Instant.fromEpochMilliseconds(epochMs).toLocalDateTime(TimeZone.currentSystemDefault()).date
  return "%04d-%02d-%02d".format(local.year, local.monthNumber, local.dayOfMonth)
}
