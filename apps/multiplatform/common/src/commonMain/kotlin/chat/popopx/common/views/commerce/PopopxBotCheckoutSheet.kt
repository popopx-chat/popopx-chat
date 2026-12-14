package chat.popopx.common.views.commerce

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.Divider
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import chat.popopx.common.commerce.PopopxBotInvoice
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxSeparator
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.eco.PopopxEcoWebView
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource

// The in-app checkout behind 「打开结账页」. The invoice names one https page; that page is the
// checkout, and it opens here rather than being handed to a browser — the same reason the signed
// service page stays in-process, plus one of our own: the payer is mid-flow inside the app and a
// browser switch loses the chat it is paying from.
//
// Nothing is re-quoted: the header renders the invoice's own fields (the ones the chat card shows),
// and the page below is loaded verbatim. Status still arrives the way it always did — the inbound
// receipt activates the ledger row and the card behind this sheet flips in place.
//
// The webview is the eco surface's Android actual with one difference: DOM storage is on, because
// BTCPay's checkout keeps its per-page state there. Everything else stays as narrow as the signed
// page: web origins only, no file/content URIs, no mixed content, no cache.

fun showPopopxBotCheckoutSheet(invoice: PopopxBotInvoice) {
  ModalManager.start.showModalCloseable(cardScreen = true) { _ ->
    PopopxBotCheckoutSheet(invoice)
  }
}

@Composable
private fun PopopxBotCheckoutSheet(invoice: PopopxBotInvoice) {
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
  Column(Modifier.fillMaxSize().background(MaterialTheme.colors.background)) {
    Column(
      Modifier
        .fillMaxWidth()
        .padding(horizontal = PopopxSpace.m)
        .padding(top = PopopxSpace.s, bottom = PopopxSpace.s),
      verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      Text(title, style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground)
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
      Text(
        stringResource(MR.strings.commerce_bot_invoice_order, invoice.invoiceId),
        style = PopopxTypeScale.micro,
        color = PopopxLabelHint,
      )
      Text(
        stringResource(MR.strings.commerce_bot_pay_waiting),
        style = PopopxTypeScale.caption,
        color = PopopxLabelHint,
      )
    }
    Divider(thickness = 0.5.dp, color = PopopxSeparator)
    PopopxEcoWebView(invoice.checkoutUrl, Modifier.fillMaxWidth().weight(1f), allowDomStorage = true)
  }
}
