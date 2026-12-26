package chat.popopx.common.views.commerce

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Text
import androidx.compose.material.TextFieldDefaults
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import boofcv.alg.fiducial.qrcode.QrCode
import chat.popopx.common.commerce.PopopxBadgeCreditsError
import chat.popopx.common.commerce.PopopxCommerceLimits
import chat.popopx.common.commerce.PopopxCreditGiftPayload
import chat.popopx.common.commerce.PopopxCreditsCopy
import chat.popopx.common.commerce.PopopxCreditsManager
import chat.popopx.common.commerce.PopopxGiftCardPayload
import chat.popopx.common.commerce.PopopxNodeBadgePeriod
import chat.popopx.common.commerce.PopopxNodeVoucher
import chat.popopx.common.commerce.PopopxP2PVoucherVault
import chat.popopx.common.commerce.PopopxRedeemCode
import chat.popopx.common.commerce.PopopxVoucherState
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.platform.shareText
import chat.popopx.common.platform.showToast
import chat.popopx.common.signal.PopopxSilentSendOutcome
import chat.popopx.common.signal.PopopxSilentSignalingRouter
import chat.popopx.common.ui.components.PopopxGhostButton
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxCanvas
import chat.popopx.common.ui.theme.PopopxDangerFill
import chat.popopx.common.ui.theme.PopopxFieldSurface
import chat.popopx.common.ui.theme.PopopxHairlineStrong
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxRadiusCard
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSeparator
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSuccessInk
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.AlertManager
import chat.popopx.common.views.helpers.AppBarHeight
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.ModalView
import chat.popopx.common.views.helpers.fontSizeSqrtMultiplier
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.newchat.qrCodeBitmap
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Ported from `PopopxGiftBadgeCardSheet.swift` (apps/ios/Shared/Features/BadgeCredits, all 756 lines read).
//
// Two surfaces, one file, exactly as on iOS:
//  * [PopopxGiftBadgeCardSheet] — the giver's page: consent, quantity, message, and the list of unused
//    badge vouchers of one tier, each with "Generate a redemption code";
//  * [PopopxGiftCardPresenter] — the card face for one minted code: QR, grouped code, copy / share /
//    send-in-this-chat.
//
// Deliberate omissions, all by this build's ruling rather than by accident:
//  * **The Apple gift lane is absent** — this build has no StoreKit, so the secondary "Buy a gift
//    voucher with Apple" button and its `appleDelivering`/`applePending` notices are not drawn. What
//    remains is the compute-credit exchange, which mints the voucher synchronously, plus the read-only
//    list of vouchers already in the vault.
//  * **iOS `.creditsGiftCard` opens `PopopxCreditsStoreView(contactId:)`** (the store page with the
//    gift segment), which has no Android port; the plus panel's credit cell therefore lands on this one
//    gift surface. The presenter below is already family-aware, so a credit voucher handed to it mints
//    and sends through the `PPXC1-`/`creditgift` legs unchanged.
//  * **Share is text-only on Android** — [ClipboardManager.shareText] is `Intent.ACTION_SEND`
//    text/plain, while iOS shares a local image plus the code. Desktop's actual of the same helper is
//    a clipboard copy, which the Copy button already does, so the Share button is drawn on Android
//    only instead of being a twin that repeats Copy.
//  * `PopopxExplicitConfirmation` has no commonMain port (it is Swift-only); [GiftBadgeConfirmation]
//    below reproduces its at-most-once contract — the pending intent is cleared BEFORE the work runs,
//    so a double confirm can never spend twice.
//  * The QR comes from the repository's own [qrCodeBitmap] (boofcv, error level M, black on white)
//    instead of `CIFilter.qrCodeGenerator`; the resolution is unchanged in kind — one bitmap, scaled
//    to the card face with no interpolation filter.

/** The exact batch the consent dialog shows, captured at request time: Confirm mints the tier (or the credit
 *  face value when [creditAmount] is set) and quantity on screen. */
private data class PopopxGiftBadgeIntent(
  val period: PopopxNodeBadgePeriod,
  val quantity: Int,
  val creditAmount: Int? = null,
)

/**
 * The at-most-once consent gate from `PopopxBadgeCreditsModels.swift:1870-1892`, reproduced file-locally
 * because commonMain has no twin of it. [confirm] clears the pending intent before invoking the work, so
 * a second Confirm tap (a double flush of the dialog) finds nothing to execute.
 */
private class GiftBadgeConfirmation {
  var pending by mutableStateOf<PopopxGiftBadgeIntent?>(null)
    private set
  var executedCount by mutableStateOf(0)
    private set

  fun request(intent: PopopxGiftBadgeIntent) {
    pending = intent
  }

  fun cancel() {
    pending = null
  }

  fun confirm(perform: (PopopxGiftBadgeIntent) -> Unit): Boolean {
    val intent = pending ?: return false
    pending = null
    executedCount += 1
    perform(intent)
    return true
  }
}

/**
 * One card whose code has already been minted (`PopopxMintedGiftCard`, :405-409). `note` is the message
 * the sheet hands over; the presenter settles it against the vault before scheduling the send.
 */
data class PopopxMintedGiftCard(val voucher: PopopxNodeVoucher, val note: String) {
  val id: String get() = voucher.voucherId
}

/** The sheet's working state (:397-402): one field, three values, so "busy with two things at once" cannot exist. */
private sealed interface GiftBadgeWork {
  data object Credits : GiftBadgeWork
  data class Code(val voucherId: String) : GiftBadgeWork
}

/**
 * At most 10 codes at a time (:668-670): the vault itself caps at 200, but "tapping for 200 at once" has
 * no use case and would push the list below off the screen.
 */
private const val GIFT_QUANTITY_CAP = 10

/** The sheet's copy, one table, straight from the Swift `Copy` enums (:671-737). */
private object PopopxGiftBadgeCopy {
  fun title(): String = generalGetString(MR.strings.gift_title)
  fun subtitle(days: Int): String =
    String.format(generalGetString(MR.strings.gift_subtitle_format), days)
  fun sourceTitle(): String = generalGetString(MR.strings.gift_source_title)
  fun sourceFootnote(): String = generalGetString(MR.strings.gift_source_footnote)
  fun quantityTitle(): String = generalGetString(MR.strings.gift_quantity_title)
  fun noteTitle(): String = generalGetString(MR.strings.gift_note_title)
  fun notePrompt(): String = generalGetString(MR.strings.gift_note_prompt)
  fun noteHint(): String = generalGetString(MR.strings.gift_note_hint)
  fun mintWithCredits(quantity: Int, days: Int, cost: Int): String =
    String.format(generalGetString(MR.strings.gift_mint_format), quantity, days, cost)
  fun confirmTitle(): String = generalGetString(MR.strings.gift_confirm_title)
  fun confirmAction(): String = generalGetString(MR.strings.commerce_rp_confirm)
  fun cancelAction(): String = generalGetString(MR.strings.cancel_verb)
  fun confirmBody(quantity: Int, days: Int, cost: Int): String =
    String.format(generalGetString(MR.strings.gift_confirm_body_format), cost, quantity, days)
  fun pendingTitle(quantity: Int): String =
    String.format(generalGetString(MR.strings.gift_pending_title_format), quantity)
  fun pendingFootnote(): String = generalGetString(MR.strings.gift_pending_footnote)
  fun voucherTitle(days: Int): String =
    String.format(generalGetString(MR.strings.gift_voucher_title_format), days)
  fun generate(): String = generalGetString(MR.strings.gift_generate)
  fun generateAccessibility(generate: String, days: Int): String =
    String.format(generalGetString(MR.strings.gift_generate_accessibility_format), generate, days)
  fun emptyTitle(): String = generalGetString(MR.strings.gift_empty_title)
  fun emptyFootnote(): String = generalGetString(MR.strings.gift_empty_footnote)
  fun howTitle(): String = generalGetString(MR.strings.gift_how_title)
  fun howOne(): String = generalGetString(MR.strings.gift_how_one)
  fun howTwo(): String = generalGetString(MR.strings.gift_how_two)
  fun howThree(): String = generalGetString(MR.strings.gift_how_three)
  fun howFour(): String = generalGetString(MR.strings.gift_how_four)
  fun close(): String = generalGetString(MR.strings.gift_sheet_close)
  fun genericFailure(): String = generalGetString(MR.strings.gift_generic_failure)
  fun creditsSubtitle(): String = generalGetString(MR.strings.gift_credits_subtitle)
  fun creditSourceFootnote(): String = generalGetString(MR.strings.gift_credit_source_footnote)
  fun creditAmountTitle(): String = generalGetString(MR.strings.gift_credit_amount_title)
  fun mintCredit(quantity: Int, amount: Int, cost: Int): String =
    String.format(generalGetString(MR.strings.gift_mint_credit_format), quantity, amount, cost)
  fun confirmCreditBody(quantity: Int, amount: Int, cost: Int): String =
    String.format(generalGetString(MR.strings.gift_confirm_credit_body_format), quantity, amount, cost)
  fun pendingCreditTitle(quantity: Int): String =
    String.format(generalGetString(MR.strings.gift_pending_credit_title_format), quantity)
  fun emptyCreditTitle(): String = generalGetString(MR.strings.gift_empty_credit_title)
  fun emptyCreditFootnote(): String = generalGetString(MR.strings.gift_empty_credit_footnote)
}

/** The presenter's copy (:715-737). */
private object PopopxGiftCardCopy {
  fun cardTitle(days: Int): String =
    String.format(generalGetString(MR.strings.gift_voucher_title_format), days)
  fun creditCardTitle(amount: Int): String =
    String.format(generalGetString(MR.strings.gift_credit_card_title_format), amount)
  fun subtitleReady(): String = generalGetString(MR.strings.gift_card_subtitle_ready)
  fun subtitleWaiting(): String = generalGetString(MR.strings.gift_card_subtitle_waiting)
  fun codeLabel(): String = generalGetString(MR.strings.gift_code_label)
  fun codeFootnote(): String = generalGetString(MR.strings.gift_code_footnote)
  fun creditCodeFootnote(): String = generalGetString(MR.strings.gift_credit_code_footnote)
  fun qrLabel(): String = generalGetString(MR.strings.gift_qr_label)
  fun qrUnreadable(): String = generalGetString(MR.strings.gift_qr_unreadable)
  fun qrWaiting(): String = generalGetString(MR.strings.gift_qr_waiting)
  fun copy(): String = generalGetString(MR.strings.copy_verb)
  fun share(): String = generalGetString(MR.strings.share_verb)
  fun sendToContact(): String = generalGetString(MR.strings.gift_send_in_chat)
  fun copied(): String = generalGetString(MR.strings.copied)
  fun sent(): String = generalGetString(MR.strings.gift_card_sent)
  fun close(): String = generalGetString(MR.strings.gift_card_done)
  fun mintFailed(): String = generalGetString(MR.strings.gift_mint_failed)
  fun signFailed(): String = generalGetString(MR.strings.gift_sign_failed)
  fun sendFailed(): String = generalGetString(MR.strings.gift_send_failed)
  fun noteLine(note: String): String =
    String.format(generalGetString(MR.strings.commerce_note_format), note)
}

/**
 * The human line of an outgoing badge card (`PopopxCommerceCardText.messageText(gift:)`,
 * router:993-998): the numbers a person reads must be the numbers the signed line carries, so both
 * come from the same payload — never from the caller's second copy.
 */
private fun giftCardMessageText(payload: PopopxGiftCardPayload): String {
  val head = if (payload.note.isEmpty()) {
    String.format(generalGetString(MR.strings.gift_line_format), payload.period.days)
  } else {
    String.format(generalGetString(MR.strings.gift_line_note_format), payload.period.days, payload.note)
  }
  return head + "\n" + payload.wireString()
}

/** The credit twin (router:1011-1016): the face value is the signed amount, three mouths, one figure. */
private fun creditGiftCardMessageText(payload: PopopxCreditGiftPayload): String {
  val head = if (payload.note.isEmpty()) {
    String.format(generalGetString(MR.strings.gift_credit_line_format), payload.creditsAmount)
  } else {
    String.format(generalGetString(MR.strings.gift_credit_line_note_format), payload.creditsAmount, payload.note)
  }
  return head + "\n" + payload.wireString()
}

/** iOS's `PopopxCommerceFormat.date` (abbreviated date, no time), the same reading the commerce cards use. */
private fun giftDate(atMs: Long): String =
  SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(Date(atMs))

/** One bitmap, error level M, black on white (file header:17-24); null means the caller prints [PopopxGiftCardCopy.qrUnreadable]. */
private fun giftQrBitmap(code: String): ImageBitmap? =
  try {
    qrCodeBitmap(code, 1024, QrCode.ErrorLevel.M)
  } catch (e: Exception) {
    null
  }

/**
 * `PopopxGiftBadgeCardSheet` (:45-393). `period` is the tier the page works on (the plus panel comes in
 * with the default monthly tier, exactly like iOS `ComposeView.swift:1832`); `contactId` adds the
 * "send in this chat" exit to every card the page mints.
 *
 * The sheet has two families behind one segment (`badgeDays` vouchers and compute-point gift cards). The
 * `Compute Credits gift card` cell of the plus panel opens it with [startWithCredits], which is this
 * build's stand-in for iOS `PopopxCreditsStoreView(contactId:)`; the presenter below is already
 * family-aware, so the mint leg is the only new wiring.
 */
@Composable
fun PopopxGiftBadgeCardSheet(
  close: () -> Unit,
  period: PopopxNodeBadgePeriod = PopopxNodeBadgePeriod.MONTHLY,
  contactId: Long? = null,
  startWithCredits: Boolean = false,
  onSentItem: (Long?) -> Unit = {},
) {
  val credits = PopopxCreditsManager.shared
  val vault = PopopxP2PVoucherVault.shared
  val router = PopopxSilentSignalingRouter.shared
  val scope = rememberCoroutineScope()
  val haptics = LocalHapticFeedback.current

  var balance by remember { mutableStateOf(credits.balance) }
  var pendingVouchers by remember { mutableStateOf(listOf<PopopxNodeVoucher>()) }
  // Face values come from the ledger's own cap list, so a minted card can only carry a denomination the
  // redemption side already understands (the same constant both mints check).
  var creditAmount by remember { mutableStateOf(PopopxCommerceLimits.CREDIT_GIFT_AMOUNTS.first()) }
  var creditsFamily by remember { mutableStateOf(startWithCredits) }
  var quantity by remember { mutableStateOf(1) }
  var note by remember { mutableStateOf("") }
  var busy by remember { mutableStateOf<GiftBadgeWork?>(null) }
  var failure by remember { mutableStateOf<String?>(null) }
  val confirmation = remember { GiftBadgeConfirmation() }

  val totalCost = if (creditsFamily) creditAmount * quantity else period.creditsCost * quantity
  val affordable = balance >= totalCost

  fun reloadVouchers() {
    pendingVouchers = if (creditsFamily) {
      vault.creditVouchers(PopopxVoucherState.UNUSED).filter { it.creditsAmount == creditAmount }
    } else {
      vault.badgeVouchers(PopopxVoucherState.UNUSED).filter { it.period == period }
    }
  }

  fun presentCard(card: PopopxMintedGiftCard) {
    ModalManager.center.showCustomModal { closeCard ->
      PopopxGiftCardPresenter(
        card = card,
        contactId = contactId,
        close = closeCard,
        onSent = { itemId ->
          // The presenter closes its own modal first; close the giver sheet behind it too so the
          // conversation is immediately visible again.
          close()
          onSentItem(itemId)
        },
      )
    }
  }

  fun successHaptic() {
    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
  }

  fun mint(intent: PopopxGiftBadgeIntent) {
    // Claimed synchronously: the confirmation gate is at-most-once, and this second lock keeps a
    // stray re-entry from starting a second debit while the first coroutine is still being dispatched.
    if (busy != null) return
    busy = GiftBadgeWork.Credits
    failure = null
    scope.launch {
      try {
        val face = intent.creditAmount
        val minted = if (face != null) {
          credits.exchangeCreditsForCreditVoucher(
            face,
            intent.quantity,
            PopopxCreditsCopy.creditVoucherExchange(face, intent.quantity),
          )
        } else {
          credits.exchangeCreditsForVoucher(
            intent.period,
            intent.quantity,
            PopopxCreditsCopy.voucherExchange(intent.period, intent.quantity),
          )
        }
        successHaptic()
        balance = credits.balance
        reloadVouchers()
        // The whole batch carries the one message typed above, stored for every id now: only the
        // first card opens the presenter, so waiting for the presenter's `resolveNote` would leave
        // the other rows with a message nobody ever wrote down (:331-335).
        if (note.isNotEmpty()) {
          vault.recordNote(note, minted.map { it.voucherId })
        }
        minted.firstOrNull()?.let { presentCard(PopopxMintedGiftCard(it, note)) }
      } catch (error: PopopxBadgeCreditsError) {
        failure = giftFailureText(error)
      } catch (error: Exception) {
        // iOS's catch-all shows `keychainUnavailable.errorDescription`, the one sentence that is true
        // of every unexpected refusal at this seam (:339-343).
        failure = generalGetString(MR.strings.popopx_paywall_secure_storage_unavailable)
      } finally {
        busy = null
      }
    }
  }

  /** What the mint button does: record the batch and open the dialog. No debit happens here (:193-197). */
  fun requestMint() {
    // A pending intent means the confirmation dialog is already up; a same-frame second tap must
    // not stack a second one (the confirmation gate would only let one execute, but the stale
    // dialog left on screen would then answer "Confirm" to nothing).
    if (!affordable || busy != null || confirmation.pending != null) return
    val intent = PopopxGiftBadgeIntent(period, quantity, creditAmount.takeIf { creditsFamily })
    confirmation.request(intent)
    val body = if (intent.creditAmount != null) {
      PopopxGiftBadgeCopy.confirmCreditBody(intent.quantity, intent.creditAmount, totalCost)
    } else {
      PopopxGiftBadgeCopy.confirmBody(intent.quantity, intent.period.days, intent.period.creditsCost * intent.quantity)
    }
    AlertManager.shared.showAlertDialog(
      title = PopopxGiftBadgeCopy.confirmTitle(),
      text = body,
      confirmText = PopopxGiftBadgeCopy.confirmAction(),
      onConfirm = { confirmation.confirm { confirmed -> mint(confirmed) } },
      dismissText = PopopxGiftBadgeCopy.cancelAction(),
      onDismiss = { confirmation.cancel() },
      onDismissRequest = { confirmation.cancel() },
      parseHtml = false,
    )
  }

  fun generateCode(voucher: PopopxNodeVoucher) {
    // Taken synchronously at the tap: `clickable(enabled = busy == null)` only re-attaches after
    // recomposition, so a same-frame second tap would otherwise open a second mint/presenter.
    if (busy != null) return
    busy = GiftBadgeWork.Code(voucher.voucherId)
    failure = null
    scope.launch {
      try {
        // Each family signs its own envelope; `mintCode` refuses a credit row on purpose ("the two
        // families never cross"), so the branch is the router's own rule, not a UI preference.
        val minted = if (voucher.isCreditVoucher) router.mintCreditCode(voucher) else router.mintCode(voucher)
        if (minted != null) {
          successHaptic()
          // A voucher that already went out with a message keeps it (:380-387): the text field above
          // belongs to whatever the user is doing now. With nothing stored the typed text becomes the
          // card's message and is written BEFORE the card face opens.
          val stored = vault.note(voucher.voucherId)
          if (stored.isEmpty()) {
            vault.recordNote(note, listOf(voucher.voucherId))
          }
          presentCard(PopopxMintedGiftCard(voucher, stored.ifEmpty { note }))
          reloadVouchers()
        } else {
          failure = generalGetString(MR.strings.popopx_redeem_failed)
        }
      } catch (error: Exception) {
        failure = generalGetString(MR.strings.popopx_redeem_failed)
      } finally {
        busy = null
      }
    }
  }

  LaunchedEffect(creditsFamily, creditAmount) {
    reloadVouchers()
  }

  LaunchedEffect(Unit) {
    credits.loadIfNeeded()
    balance = credits.balance
    reloadVouchers()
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
      AppBarTitle(PopopxGiftBadgeCopy.title(), withPadding = false, bottomPadding = PopopxSpace.xs)
      Text(
        if (creditsFamily) PopopxGiftBadgeCopy.creditsSubtitle() else PopopxGiftBadgeCopy.subtitle(period.days),
        style = PopopxTypeScale.subheadline,
        color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
      )
      GiftFamilySegmented(creditsFamily = creditsFamily) { creditsFamily = it }

      // The source card: quantity, message, balance — one card, in iOS's order (:101-108).
      PopopxSection(
        title = PopopxGiftBadgeCopy.sourceTitle(),
        footnote = if (creditsFamily) PopopxGiftBadgeCopy.creditSourceFootnote() else PopopxGiftBadgeCopy.sourceFootnote(),
      ) {
        Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
          if (creditsFamily) {
            CreditAmountChooser(selected = creditAmount) { creditAmount = it }
          }
          GiftStepper(quantity = quantity, onChange = { quantity = it })
          OutlinedTextField(
            value = note,
            onValueChange = { value -> note = value.take(PopopxCommerceLimits.MAXIMUM_NOTE_CHARACTERS) },
            label = { Text(PopopxGiftBadgeCopy.noteTitle()) },
            placeholder = { Text(PopopxGiftBadgeCopy.notePrompt()) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            shape = RoundedCornerShape(PopopxRadiusControl),
            colors = TextFieldDefaults.outlinedTextFieldColors(
              backgroundColor = PopopxFieldSurface,
              focusedBorderColor = PopopxBrand,
              unfocusedBorderColor = PopopxHairlineStrong,
              cursorColor = PopopxBrand,
            ),
            modifier = Modifier
              .fillMaxWidth()
              .semantics { contentDescription = PopopxGiftBadgeCopy.noteHint() },
          )
          Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
              generalGetString(MR.strings.discover_credits_balance),
              style = PopopxTypeScale.caption,
              color = PopopxLabelHint
            )
            Box(Modifier.weight(1f))
            Text(
              String.format(generalGetString(MR.strings.commerce_credits_amount), balance),
              style = PopopxTypeScale.metric,
              color = if (affordable) PopopxSuccessInk else PopopxDangerFill
            )
          }
        }
      }

      failure?.let { InlineNote(it) }

      // Footer: one primary action. The Apple lane's secondary button is absent in this build
      // (file header), so nothing sits below the credits exchange.
      PopopxPrimaryButton(
        text = if (creditsFamily) PopopxGiftBadgeCopy.mintCredit(quantity, creditAmount, totalCost)
        else PopopxGiftBadgeCopy.mintWithCredits(quantity, period.days, totalCost),
        icon = MR.images.ic_redeem,
        // Greyed for ANY work in flight, not only its own mint: while a code is being generated the
        // button must not look tappable either (requestMint would silently refuse).
        enabled = affordable && busy == null,
        loading = busy == GiftBadgeWork.Credits,
        onClick = { requestMint() },
      )

      // The voucher list: unused vouchers of THIS tier (or face value) only (:317-320).
      if (pendingVouchers.isEmpty()) {
        if (creditsFamily) {
          PopopxSection(title = PopopxGiftBadgeCopy.emptyCreditTitle(), footnote = PopopxGiftBadgeCopy.emptyCreditFootnote()) {}
        } else {
          PopopxSection(title = PopopxGiftBadgeCopy.emptyTitle(), footnote = PopopxGiftBadgeCopy.emptyFootnote()) {}
        }
      } else {
        PopopxSection(
          title = if (creditsFamily) PopopxGiftBadgeCopy.pendingCreditTitle(pendingVouchers.size)
          else PopopxGiftBadgeCopy.pendingTitle(pendingVouchers.size),
          footnote = PopopxGiftBadgeCopy.pendingFootnote(),
        ) {
          Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
            pendingVouchers.forEachIndexed { index, voucher ->
              VoucherRow(
                title = if (voucher.isCreditVoucher) {
                  PopopxGiftCardCopy.creditCardTitle(voucher.creditsAmount ?: 0)
                } else {
                  PopopxGiftBadgeCopy.voucherTitle(voucher.badgeDays)
                },
                voucher = voucher,
                busy = busy,
                onGenerate = { generateCode(voucher) },
              )
              if (index != pendingVouchers.lastIndex) {
                Box(
                  Modifier
                    .fillMaxWidth()
                    .padding(vertical = PopopxSpace.xxs)
                    .size(width = 0.dp, height = PopopxSize.hairline)
                    .background(PopopxSeparator)
                )
              }
            }
          }
        }
      }

      // How the recipient uses it: four numbered steps (:278-301).
      PopopxSection(title = PopopxGiftBadgeCopy.howTitle()) {
        Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
          HowStep("1", PopopxGiftBadgeCopy.howOne())
          HowStep("2", PopopxGiftBadgeCopy.howTwo())
          HowStep("3", PopopxGiftBadgeCopy.howThree())
          HowStep("4", PopopxGiftBadgeCopy.howFour())
        }
      }

      // iOS's footer is a Close button under the scroll view; the in-column position is this app's
      // convention (the red packet sheet closes the same way).
      TextButton(onClick = close, modifier = Modifier.fillMaxWidth()) {
        Text(PopopxGiftBadgeCopy.close(), style = PopopxTypeScale.callout, color = PopopxBrand)
      }
    }
  }
}

/** The failure sentences iOS renders from `PopopxBadgeCreditsError.errorDescription` (:339-343, :389-391). */
private fun giftFailureText(error: PopopxBadgeCreditsError): String = when (error) {
  is PopopxBadgeCreditsError.InsufficientCredits ->
    String.format(generalGetString(MR.strings.commerce_rp_insufficient_format), error.required, error.balance)
  PopopxBadgeCreditsError.KeychainUnavailable ->
    generalGetString(MR.strings.popopx_paywall_secure_storage_unavailable)
  PopopxBadgeCreditsError.VoucherUnavailable ->
    generalGetString(MR.strings.gift_error_voucher_unavailable)
  else -> PopopxGiftBadgeCopy.genericFailure()
}

@Composable
private fun InlineNote(text: String) {
  Row(
    Modifier
      .fillMaxWidth()
      .background(PopopxDangerFill.copy(alpha = 0.14f), RoundedCornerShape(PopopxRadiusControl))
      .padding(PopopxSpace.s),
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
    verticalAlignment = Alignment.Top,
  ) {
    Icon(painterResource(MR.images.ic_error), null, Modifier.size(PopopxSize.iconM), tint = PopopxDangerFill)
    Text(text, style = PopopxTypeScale.caption, color = MaterialTheme.colors.onBackground)
  }
}

/** The two families on one page: badge-day vouchers and compute-point gift cards. */
@Composable
private fun GiftFamilySegmented(creditsFamily: Boolean, onSelect: (Boolean) -> Unit) {
  val shape = RoundedCornerShape(PopopxRadiusControl)
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = 44.dp)
      .background(PopopxSurface, shape)
      .border(PopopxSize.hairline, PopopxHairlineStrong, shape)
      .padding(2.dp),
    horizontalArrangement = Arrangement.spacedBy(2.dp),
  ) {
    listOf(
      false to generalGetString(MR.strings.popopx_paywall_tab_badge),
      true to generalGetString(MR.strings.gift_credits_tab),
    ).forEach { (isCredits, label) ->
      val selected = creditsFamily == isCredits
      Box(
        Modifier
          .weight(1f)
          .heightIn(min = 40.dp)
          .clip(shape)
          .background(if (selected) PopopxBrand else Color.Transparent)
          .clickable { onSelect(isCredits) },
        contentAlignment = Alignment.Center,
      ) {
        Text(
          label,
          style = PopopxTypeScale.callout,
          fontWeight = FontWeight.SemiBold,
          color = if (selected) PopopxOnBrand else MaterialTheme.colors.onSurface,
        )
      }
    }
  }
}

/** Face-value picker; the three rungs come from the same cap list both mints check. */
@Composable
private fun CreditAmountChooser(selected: Int, onSelect: (Int) -> Unit) {
  Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)) {
    Text(
      PopopxGiftBadgeCopy.creditAmountTitle(),
      style = PopopxTypeScale.callout,
      color = MaterialTheme.colors.onBackground
    )
    Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
      PopopxCommerceLimits.CREDIT_GIFT_AMOUNTS.forEach { amount ->
        val isSelected = amount == selected
        val shape = RoundedCornerShape(PopopxRadiusControl)
        Box(
          Modifier
            .weight(1f)
            .clip(shape)
            .background(if (isSelected) PopopxBrand else PopopxFieldSurface)
            .border(PopopxSize.hairline, PopopxHairlineStrong, shape)
            .clickable { onSelect(amount) }
            .padding(horizontal = PopopxSpace.xs, vertical = PopopxSpace.xs)
            .heightIn(min = PopopxSize.hitTarget),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            String.format(generalGetString(MR.strings.commerce_credits_amount), amount),
            style = PopopxTypeScale.headline,
            color = if (isSelected) PopopxOnBrand else MaterialTheme.colors.onSurface,
            textAlign = TextAlign.Center,
          )
        }
      }
    }
  }
}

@Composable
private fun GiftStepper(quantity: Int, onChange: (Int) -> Unit) {
  Row(
    Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s),
  ) {
    Text(
      PopopxGiftBadgeCopy.quantityTitle(),
      Modifier.weight(1f),
      style = PopopxTypeScale.callout,
      color = MaterialTheme.colors.onBackground
    )
    StepperButton("\u2212", enabled = quantity > 1) { onChange(quantity - 1) }
    Text(
      quantity.toString(),
      Modifier.widthIn(min = PopopxSpace.l),
      style = PopopxTypeScale.metric,
      color = MaterialTheme.colors.onBackground,
      textAlign = TextAlign.End
    )
    StepperButton("+", enabled = quantity < GIFT_QUANTITY_CAP) { onChange(quantity + 1) }
  }
}

@Composable
private fun StepperButton(label: String, enabled: Boolean, onClick: () -> Unit) {
  Box(
    Modifier
      .size(PopopxSize.pill)
      .clip(CircleShape)
      .background(PopopxFieldSurface)
      .border(PopopxSize.hairline, PopopxHairlineStrong, CircleShape)
      .clickable(enabled = enabled, onClick = onClick),
    contentAlignment = Alignment.Center
  ) {
    Text(
      label,
      style = PopopxTypeScale.callout,
      color = MaterialTheme.colors.onBackground.copy(alpha = if (enabled) 1f else PopopxAlpha.disabled)
    )
  }
}

@Composable
private fun VoucherRow(
  title: String,
  voucher: PopopxNodeVoucher,
  busy: GiftBadgeWork?,
  onGenerate: () -> Unit,
) {
  val working = busy == GiftBadgeWork.Code(voucher.voucherId)
  Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(0.dp)) {
      Text(
        title,
        style = PopopxTypeScale.callout,
        color = MaterialTheme.colors.onBackground
      )
      Text(giftDate(voucher.mintedAtMs), style = PopopxTypeScale.micro, color = PopopxLabelHint)
    }
    Row(
      Modifier
        .clip(RoundedCornerShape(PopopxRadiusControl))
        .clickable(enabled = busy == null, onClick = onGenerate)
        .heightIn(min = PopopxSize.hitTarget)
        .padding(horizontal = PopopxSpace.xs)
        .semantics {
          // Name what will be minted, not just the verb: the rows differ only in their title.
          contentDescription = "${PopopxGiftBadgeCopy.generate()} — $title"
        },
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
    ) {
      if (working) {
        CircularProgressIndicator(
          Modifier.size(PopopxSize.iconM),
          strokeWidth = 2.dp,
          color = PopopxBrand,
        )
      } else {
        Text(PopopxGiftBadgeCopy.generate(), style = PopopxTypeScale.callout, color = PopopxBrand)
      }
      Icon(painterResource(MR.images.ic_chevron_right), null, Modifier.size(PopopxSize.iconM), tint = PopopxBrand)
    }
  }
}

@Composable
private fun HowStep(index: String, text: String) {
  Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s), verticalAlignment = Alignment.Top) {
    Box(
      Modifier
        .size(PopopxSpace.l)
        .background(PopopxBrand, CircleShape),
      contentAlignment = Alignment.Center
    ) {
      Text(index, style = PopopxTypeScale.micro, color = PopopxOnBrand)
    }
    Text(text, style = PopopxTypeScale.caption, color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary))
  }
}

/**
 * `PopopxGiftCardPresenter` (:420-643): QR + grouped code + copy / share / (optionally) send.
 *
 * One view serves both voucher families; the three places that genuinely differ branch on
 * [PopopxNodeVoucher.isCreditVoucher], the same flag the vault filters its two lists by.
 */
@Composable
fun PopopxGiftCardPresenter(
  card: PopopxMintedGiftCard,
  contactId: Long?,
  close: () -> Unit,
  onSent: (Long?) -> Unit = {},
) {
  val vault = PopopxP2PVoucherVault.shared
  val router = PopopxSilentSignalingRouter.shared
  val clipboard = LocalClipboardManager.current
  val haptics = LocalHapticFeedback.current
  val scope = rememberCoroutineScope()

  var code by remember { mutableStateOf<String?>(null) }
  var message by remember { mutableStateOf<String?>(null) }
  var busySending by remember { mutableStateOf(false) }
  // Settled once at the top of the effect below: the text handed over when there is one, otherwise the
  // text the vault kept the last time this very card was opened (:429-434, :566-583).
  var note by remember { mutableStateOf("") }

  val isCreditCard = card.voucher.isCreditVoucher
  val title = card.voucher.creditsAmount
    ?.let { PopopxGiftCardCopy.creditCardTitle(it) }
    ?: PopopxGiftCardCopy.cardTitle(card.voucher.badgeDays)
  val qrSide = PopopxSpace.xxl * 4

  fun sendToContact(target: Long) {
    // Synchronous: `loading = busySending` only disables the button after recomposition, so the
    // same-frame second tap must find the claim already taken or the card goes out twice.
    if (busySending) return
    busySending = true
    message = null
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
      try {
        val voucher = card.voucher
        val outcome: PopopxSilentSendOutcome? = if (isCreditCard) {
          // Each family signs its own value into its own payload; the unwrap IS the lock (:608-635).
          val amount = voucher.creditsAmount
          val payload = amount?.let { PopopxCreditGiftPayload.make(voucher.voucherId, it, note, voucher.mintedAtMs) }
          if (payload == null) {
            message = PopopxGiftCardCopy.signFailed()
            return@launch
          }
          // Dismissing the card mid-flight must not cancel a send that already passed its button.
          withContext(NonCancellable) {
            router.sendCreditGiftCardTracked(creditGiftCardMessageText(payload), target)
          }
        } else {
          val period = voucher.period
          val payload = period?.let { PopopxGiftCardPayload.make(voucher.voucherId, it, note, voucher.mintedAtMs) }
          if (payload == null) {
            message = PopopxGiftCardCopy.signFailed()
            return@launch
          }
          withContext(NonCancellable) {
            router.sendGiftCardTracked(giftCardMessageText(payload), target)
          }
        }
        if (outcome != null) {
          showToast(PopopxGiftCardCopy.sent())
          haptics.performHapticFeedback(HapticFeedbackType.LongPress)
          close()
          onSent(outcome.itemId)
        } else {
          message = PopopxGiftCardCopy.sendFailed()
        }
      } finally {
        busySending = false
      }
    }
  }

  LaunchedEffect(Unit) {
    // resolveNote first, then mint: the message line and the signed `n=` field must be the sentence
    // this card would carry if it were sent right now (:470-473, :574-583).
    if (note.isEmpty()) {
      if (card.note.isEmpty()) {
        note = vault.note(card.voucher.voucherId)
      } else {
        note = card.note
        vault.recordNote(card.note, listOf(card.voucher.voucherId))
      }
    }
    if (code == null) {
      // The family picks the mint, and each mint refuses a row of the other family on its own guard,
      // so a wrong branch yields "no code", never a code that redeems the wrong thing (:585-598).
      val minted = if (isCreditCard) router.mintCreditCode(card.voucher) else router.mintCode(card.voucher)
      if (minted != null) {
        code = minted
      } else {
        message = PopopxGiftCardCopy.mintFailed()
      }
    }
  }

  ModalView(close = close, cardScreen = true) {
    Column(
      Modifier
        .fillMaxWidth()
        .statusBarsPadding()
        .navigationBarsPadding()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = PopopxSpace.m)
        .padding(top = AppBarHeight * fontSizeSqrtMultiplier, bottom = PopopxSpace.l),
      verticalArrangement = Arrangement.spacedBy(PopopxSpace.m)
    ) {
      AppBarTitle(title, withPadding = false, bottomPadding = PopopxSpace.xs)
      Text(
        if (code != null) PopopxGiftCardCopy.subtitleReady() else PopopxGiftCardCopy.subtitleWaiting(),
        style = PopopxTypeScale.subheadline,
        color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
      )

      val currentCode = code
      if (currentCode != null) {
        GiftCardFace(currentCode, qrSide)
        GiftCodeBlock(currentCode, credit = isCreditCard)
      } else {
        GiftWaitingFace(qrSide)
      }

      message?.let {
        Text(
          it,
          style = PopopxTypeScale.caption,
          color = PopopxDangerFill,
          modifier = Modifier.fillMaxWidth()
        )
      }
      if (note.isNotEmpty()) {
        Text(
          PopopxGiftCardCopy.noteLine(note),
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
          modifier = Modifier.fillMaxWidth()
        )
      }

      if (currentCode != null) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
          PopopxSecondaryButton(
            text = PopopxGiftCardCopy.copy(),
            icon = MR.images.ic_content_copy,
            onClick = {
              clipboard.setText(AnnotatedString(PopopxRedeemCode.clipboardValue(currentCode)))
              showToast(PopopxGiftCardCopy.copied())
            },
            modifier = Modifier.weight(1f)
          )
          // iOS shares a local image plus the code (`showShareSheet`, :600-606). The Android helper is
          // ACTION_SEND text/plain, and on desktop the same helper only copies to the clipboard — which
          // Copy already does — so the button exists only where it does something the neighbouring
          // button does not.
          if (appPlatform.isAndroid) {
            PopopxSecondaryButton(
              text = PopopxGiftCardCopy.share(),
              icon = MR.images.ic_share_filled,
              onClick = { clipboard.shareText(PopopxRedeemCode.clipboardValue(currentCode)) },
              modifier = Modifier.weight(1f)
            )
          }
        }
        if (contactId != null) {
          PopopxPrimaryButton(
            text = PopopxGiftCardCopy.sendToContact(),
            icon = MR.images.ic_send,
            loading = busySending,
            onClick = { sendToContact(contactId) }
          )
        }
      }

      PopopxGhostButton(text = PopopxGiftCardCopy.close(), onClick = close)
    }
  }
}

/** The card face: the QR bitmap on the page-colored plate, black code on white, no fake image on failure (:486-517). */
@Composable
private fun GiftCardFace(code: String, side: androidx.compose.ui.unit.Dp) {
  val qr = remember(code) { giftQrBitmap(code) }
  Column(
    Modifier
      .fillMaxWidth()
      .background(PopopxCanvas, RoundedCornerShape(PopopxRadiusCard))
      .padding(PopopxSpace.m),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    if (qr != null) {
      Image(
        bitmap = qr,
        contentDescription = PopopxGiftCardCopy.qrLabel(),
        modifier = Modifier.size(side),
        contentScale = ContentScale.Fit,
        filterQuality = FilterQuality.None,
      )
    } else {
      Box(
        Modifier
          .size(side)
          .background(PopopxSeparator.copy(alpha = 0.5f), RoundedCornerShape(PopopxRadiusControl)),
        contentAlignment = Alignment.Center
      ) {
        Text(
          PopopxGiftCardCopy.qrUnreadable(),
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
          textAlign = TextAlign.Center,
          modifier = Modifier.padding(PopopxSpace.s)
        )
      }
    }
  }
}

@Composable
private fun GiftWaitingFace(side: androidx.compose.ui.unit.Dp) {
  val plate = side + PopopxSpace.m * 2
  Box(
    Modifier
      .size(plate)
      .background(PopopxSeparator.copy(alpha = 0.5f), RoundedCornerShape(PopopxRadiusCard))
      .semantics { contentDescription = PopopxGiftCardCopy.qrWaiting() },
    contentAlignment = Alignment.Center
  ) {
    CircularProgressIndicator(Modifier.size(PopopxSize.iconXl), strokeWidth = 2.dp, color = PopopxBrand)
  }
}

/** Label, grouped code, family footnote (:519-537); the grouping is display only, the copy hands over the raw text. */
@Composable
private fun GiftCodeBlock(code: String, credit: Boolean) {
  Column(
    Modifier.fillMaxWidth(),
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)
  ) {
    Text(
      PopopxGiftCardCopy.codeLabel(),
      style = PopopxTypeScale.micro,
      color = PopopxLabelHint
    )
    SelectionContainer {
      Text(
        PopopxRedeemCode.grouped(code),
        style = PopopxTypeScale.metric,
        color = MaterialTheme.colors.onBackground
      )
    }
    Text(
      if (credit) PopopxGiftCardCopy.creditCodeFootnote() else PopopxGiftCardCopy.codeFootnote(),
      style = PopopxTypeScale.micro,
      color = PopopxLabelHint
    )
  }
}
