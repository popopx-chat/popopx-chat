package chat.popopx.common.views.commerce

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import boofcv.alg.fiducial.qrcode.QrCode
import chat.popopx.common.commerce.PopopxBotInvoice
import chat.popopx.common.commerce.PopopxBotInvoiceStatus
import chat.popopx.common.commerce.PopopxBotOrders
import chat.popopx.common.commerce.PopopxBotPayMethod
import chat.popopx.common.commerce.PopopxBotPaymentChannel
import chat.popopx.common.commerce.commerceNowMs
import chat.popopx.common.commerce.status
import chat.popopx.common.platform.showToast
import chat.popopx.common.ui.components.PopopxGhostButton
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.glass.CommerceSurface
import chat.popopx.common.ui.glass.GlisseActionButton
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxCanvas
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
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.ModalView
import chat.popopx.common.views.newchat.qrCodeBitmap
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource

// The native payment sheet behind the order card's "Pay now" (ruling D: the app's own modal stack, so the
// system back key closes it exactly like every other sheet).
//
// The sheet renders the invoice the bot sent — it never re-quotes and never re-encodes what a wallet reads:
// the QR and the clipboard carry the payment link's own bytes (bolt11 after `lightning:`, the BIP21 address
// before `?`) or, when the structured card carries SHKeeper `payment_channels`, each channel's own qr_uri and
// receiving address. Payment confirmation is not polled here; the inbound observer activates the ledger row and
// the [PopopxBotInvoiceStatus] read below flips this sheet — and the chat card behind it — in place.

fun showPopopxBotPaymentSheet(invoice: PopopxBotInvoice) {
  ModalManager.start.showCustomModal { close ->
    PopopxBotPaymentSheet(invoice, close)
  }
}

@Composable
private fun PopopxBotPaymentSheet(invoice: PopopxBotInvoice, close: () -> Unit) {
  val orders = PopopxBotOrders.shared
  val clipboard = LocalClipboardManager.current
  val uriHandler = LocalUriHandler.current

  var method by remember(invoice.invoiceId) { mutableStateOf(invoice.methods.firstOrNull()) }
  var selectedChannel by remember(invoice.invoiceId, invoice.paymentChannels) {
    mutableStateOf(invoice.paymentChannels.firstOrNull())
  }
  var walletMissing by remember { mutableStateOf(false) }
  var actionBusy by remember(invoice.invoiceId) { mutableStateOf(false) }

  val state = invoice.status(orders.orderForInvoice(invoice.invoiceId), commerceNowMs())
  val title = when {
    invoice.sku.isBadge -> stringResource(
      MR.strings.commerce_badge_days_product,
      (invoice.sku.period?.days ?: 0) * invoice.quantity,
      stringResource(MR.strings.commerce_badge_product_name),
    )
    else -> stringResource(MR.strings.commerce_credits_amount, (invoice.sku.creditsAmount ?: 0) * invoice.quantity)
  }
  val link = method?.let { invoice.linkFor(it) }
  val sats = invoice.sats
  val btcText = invoice.btcText
  val copiedText = stringResource(MR.strings.copied)
  val qrSide = PopopxSpace.xxl * 4 + PopopxSpace.m

  ModalView(close = close, cardScreen = true) {
    Column(
      Modifier
        .fillMaxWidth()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = PopopxSpace.m)
        .padding(bottom = PopopxSpace.l),
      verticalArrangement = Arrangement.spacedBy(PopopxSpace.m)
    ) {
      AppBarTitle(stringResource(MR.strings.commerce_bot_pay_title), withPadding = false, bottomPadding = PopopxSpace.xs)
      Text(title, style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground)
      Text(
        stringResource(MR.strings.commerce_bot_invoice_order, invoice.invoiceId),
        style = PopopxTypeScale.micro,
        color = PopopxLabelHint,
      )
      Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs), verticalAlignment = Alignment.CenterVertically) {
        Text(
          "${invoice.amountText} ${invoice.currency}",
          style = PopopxTypeScale.metric,
          color = MaterialTheme.colors.onBackground,
        )
        if (sats != null && btcText != null) {
          Text(
            "$btcText BTC · ${stringResource(MR.strings.commerce_bot_pay_sats, sats.toString())}",
            style = PopopxTypeScale.caption,
            color = PopopxLabelHint,
          )
        }
      }

      when {
        state is PopopxBotInvoiceStatus.Activated -> Row(
          Modifier
            .fillMaxWidth()
            .background(PopopxSuccessInk.copy(alpha = 0.12f), RoundedCornerShape(PopopxRadiusControl))
            .padding(PopopxSpace.s),
          horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Icon(painterResource(MR.images.ic_check_circle_filled), null, Modifier.size(PopopxSize.iconM), tint = PopopxSuccessInk)
          Text(
            stringResource(
              if (invoice.sku.isBadge) MR.strings.commerce_bot_invoice_paid else MR.strings.commerce_bot_invoice_paid_credits
            ),
            style = PopopxTypeScale.callout,
            fontWeight = FontWeight.SemiBold,
            color = PopopxSuccessInk,
          )
        }
        else -> {
          if (state is PopopxBotInvoiceStatus.Expired) {
            Text(
              stringResource(MR.strings.commerce_bot_invoice_expired),
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
            )
          }
          val channels = invoice.paymentChannels
          val activeChannel = selectedChannel?.takeIf { it in channels } ?: channels.firstOrNull()
          if (channels.isNotEmpty() && activeChannel != null) {
            if (channels.size > 1) {
              BotPaymentChannelTabs(channels, activeChannel) {
                selectedChannel = it
                walletMissing = false
              }
            }
            Text(
              "${activeChannel.cryptoAmount} ${activeChannel.asset}",
              style = PopopxTypeScale.headline,
              color = MaterialTheme.colors.onBackground,
            )
            Text(activeChannel.label, style = PopopxTypeScale.micro, color = PopopxLabelHint)
            PaymentQrPlate(activeChannel.qrUri, activeChannel.label, qrSide)
            Text(
              activeChannel.address,
              style = PopopxTypeScale.callout,
              color = MaterialTheme.colors.onBackground,
              textAlign = TextAlign.Center,
              modifier = Modifier
                .fillMaxWidth()
                .background(PopopxFieldSurface, RoundedCornerShape(PopopxRadiusControl))
                .border(PopopxSize.hairline, PopopxHairlineStrong, RoundedCornerShape(PopopxRadiusControl))
                .padding(PopopxSpace.s),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
              PopopxSecondaryButton(
                text = stringResource(MR.strings.commerce_bot_pay_copy_address),
                icon = MR.images.ic_content_copy,
                onClick = {
                  if (actionBusy) return@PopopxSecondaryButton
                  actionBusy = true
                  clipboard.setText(AnnotatedString(activeChannel.copyText()))
                  showToast(copiedText)
                  actionBusy = false
                },
                modifier = Modifier.weight(1f),
              )
              PopopxSecondaryButton(
                text = stringResource(MR.strings.commerce_bot_pay_open_wallet),
                icon = MR.images.ic_arrow_outward,
                onClick = {
                  if (actionBusy) return@PopopxSecondaryButton
                  actionBusy = true
                  runCatching { uriHandler.openUri(activeChannel.qrUri) }
                    .onFailure { walletMissing = true }
                    .also { actionBusy = false }
                },
                modifier = Modifier.weight(1f),
              )
            }
            if (walletMissing) {
              Text(
                stringResource(MR.strings.commerce_bot_pay_no_wallet),
                style = PopopxTypeScale.caption,
                color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
              )
            }
          } else {
            if (invoice.methods.size > 1) {
              BotPayMethodTabs(invoice.methods, method) { method = it; walletMissing = false }
            }
            if (link != null) {
              PaymentQrPlate(link.uri, link.label, qrSide)
              Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
                PopopxSecondaryButton(
                  text = stringResource(
                    if (method == PopopxBotPayMethod.LIGHTNING) MR.strings.commerce_bot_pay_copy_invoice
                    else MR.strings.commerce_bot_pay_copy_address
                  ),
                  icon = MR.images.ic_content_copy,
                  onClick = {
                    if (actionBusy) return@PopopxSecondaryButton
                    actionBusy = true
                    clipboard.setText(AnnotatedString(link.copyText()))
                    showToast(copiedText)
                    actionBusy = false
                  },
                  modifier = Modifier.weight(1f),
                )
                PopopxSecondaryButton(
                  text = stringResource(MR.strings.commerce_bot_pay_open_wallet),
                  icon = MR.images.ic_arrow_outward,
                  onClick = {
                    if (actionBusy) return@PopopxSecondaryButton
                    actionBusy = true
                    runCatching { uriHandler.openUri(link.uri) }
                      .onFailure { walletMissing = true }
                      .also { actionBusy = false }
                  },
                  modifier = Modifier.weight(1f),
                )
              }
              if (walletMissing) {
                Text(
                  stringResource(MR.strings.commerce_bot_pay_no_wallet),
                  style = PopopxTypeScale.caption,
                  color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
                )
              }
            }
          }
          GlisseActionButton(
            text = stringResource(MR.strings.commerce_bot_pay_checkout),
            icon = MR.images.ic_cart,
            onClick = {
              if (actionBusy) return@GlisseActionButton
              actionBusy = true
              close()
              showPopopxBotCheckoutSheet(invoice)
            },
            enabled = !actionBusy,
            modifier = Modifier.fillMaxWidth(),
          )
          if (state is PopopxBotInvoiceStatus.Open && (invoice.paymentChannels.isNotEmpty() || link != null)) {
            Text(
              stringResource(MR.strings.commerce_bot_pay_waiting),
              style = PopopxTypeScale.caption,
              color = PopopxLabelHint,
            )
          }
        }
      }

      PopopxGhostButton(text = stringResource(MR.strings.commerce_bot_pay_close), onClick = close)
    }
  }
}

/** Dynamic SHKeeper channel selector: every card channel is a tab, scrollable when the set is wide. */
@Composable
private fun BotPaymentChannelTabs(
  channels: List<PopopxBotPaymentChannel>,
  selected: PopopxBotPaymentChannel?,
  onSelect: (PopopxBotPaymentChannel) -> Unit,
) {
  val shape = RoundedCornerShape(PopopxRadiusControl)
  Row(
    Modifier
      .fillMaxWidth()
      .horizontalScroll(rememberScrollState()),
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
  ) {
    channels.forEach { candidate ->
      val isSelected = candidate == selected
      Box(
        Modifier
          .heightIn(min = 48.dp)
          .clip(shape)
          .background(if (isSelected) PopopxBrand else PopopxFieldSurface, shape)
          .border(PopopxSize.hairline, if (isSelected) PopopxBrand else PopopxHairlineStrong, shape)
          .clickable { onSelect(candidate) }
          .padding(horizontal = PopopxSpace.m),
        contentAlignment = Alignment.Center,
      ) {
        Text(
          candidate.label,
          style = PopopxTypeScale.callout,
          fontWeight = FontWeight.SemiBold,
          color = if (isSelected) PopopxOnBrand else MaterialTheme.colors.onSurface,
        )
      }
    }
  }
}

/** Lightning leftmost: [PopopxBotInvoice.methods] already orders it first, so the default tab settles in seconds. */
@Composable
private fun BotPayMethodTabs(
  methods: List<PopopxBotPayMethod>,
  selected: PopopxBotPayMethod?,
  onSelect: (PopopxBotPayMethod) -> Unit,
) {
  val shape = RoundedCornerShape(PopopxRadiusControl)
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = 48.dp)
      .background(PopopxFieldSurface, shape)
      .border(PopopxSize.hairline, PopopxHairlineStrong, shape)
      .padding(2.dp),
    horizontalArrangement = Arrangement.spacedBy(2.dp),
  ) {
    methods.forEach { candidate ->
      val isSelected = candidate == selected
      Box(
        Modifier
          .weight(1f)
          .heightIn(min = 48.dp)
          .clip(shape)
          .background(if (isSelected) PopopxBrand else Color.Transparent)
          .clickable { onSelect(candidate) },
        contentAlignment = Alignment.Center,
      ) {
        Text(
          stringResource(
            if (candidate == PopopxBotPayMethod.LIGHTNING) MR.strings.commerce_bot_pay_lightning
            else MR.strings.commerce_bot_pay_onchain
          ),
          style = PopopxTypeScale.callout,
          fontWeight = FontWeight.SemiBold,
          color = if (isSelected) PopopxOnBrand else MaterialTheme.colors.onSurface,
        )
      }
    }
  }
}

/** One bitmap from the link's own bytes, black on white; a failed encode shows the refusal sentence, not a fake. */
@Composable
private fun PaymentQrPlate(uri: String, label: String, side: androidx.compose.ui.unit.Dp) {
  val qr = remember(uri) {
    try {
      qrCodeBitmap(uri, 1024, QrCode.ErrorLevel.M)
    } catch (e: Exception) {
      null
    }
  }
  CommerceSurface(Modifier.fillMaxWidth()) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
      if (qr != null) {
        Image(
          bitmap = qr,
          contentDescription = "${stringResource(MR.strings.commerce_bot_pay_title)} — $label",
          modifier = Modifier.size(side).background(PopopxCanvas, RoundedCornerShape(PopopxRadiusControl)),
          contentScale = ContentScale.Fit,
          filterQuality = FilterQuality.None,
        )
      } else {
        Box(
          Modifier
            .size(side)
            .background(PopopxSeparator.copy(alpha = 0.5f), RoundedCornerShape(PopopxRadiusControl)),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            stringResource(MR.strings.commerce_bot_pay_no_wallet),
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(PopopxSpace.s),
          )
        }
      }
    }
  }
}
