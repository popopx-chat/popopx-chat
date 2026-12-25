package chat.popopx.app.commerce

import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxBadgePhase
import chat.popopx.common.commerce.PopopxBotActivation
import chat.popopx.common.commerce.PopopxBotInboxOutcome
import chat.popopx.common.commerce.PopopxBotInvoice
import chat.popopx.common.commerce.PopopxBotInvoiceStatus
import chat.popopx.common.commerce.PopopxBotOrders
import chat.popopx.common.commerce.PopopxBotPayMethod
import chat.popopx.common.commerce.PopopxBotReceiptToken
import chat.popopx.common.commerce.PopopxBotSku
import chat.popopx.common.commerce.status
import chat.popopx.common.views.commerce.PopopxCommerceContent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The prose order card of the payment bot (`buildPaymentInstructions` in popopx-chat-BTCPay), end to end on the
// ledger: the strict template walk, the sats derivations, the invoice→order binding, and the inbound observer
// that binds an invoice and auto-activates a signed receipt (rulings A–C).
//
// [botInvoiceText] is a byte-for-byte replica of the deployed template lines, including the U+00D7 item sign,
// the U+2014 display names and the two fixed trailer sentences. The drift tests mutate that replica, so a
// "refuses the whole card" claim is exercised on the same shape the bot actually sends.

private const val DAY_MS = 86_400_000L

/** `buildPaymentInstructions` (bot/src/commerce/orders.ts:91-126), line for line. */
private fun botInvoiceText(
  invoiceId: String = "inv_0001",
  itemName: String = "POPOPX Badge — 30 days",
  quantity: Int = 1,
  entitlement: String = "Badge: 30 days",
  amount: String = "6.99",
  currency: String = "USD",
  payBefore: String? = "2026-12-20T10:00:00Z",
  checkout: String = "https://btcpay.popopx.chat/i/inv_0001",
  links: List<String> = listOf(
    "Lightning: lightning:lnbc100u1p3abcdef",
    "Bitcoin on-chain: bitcoin:bc1qexample0000000000000000000000?amount=0.00010000",
  ),
  notice: String? = null,
  orderCard: String? = null,
): String = buildString {
  append("POPOPX order created\n\n")
  append("Order number: $invoiceId\n")
  append("Item: $itemName × $quantity\n")
  append("Entitlement: $entitlement\n")
  append("Amount: $amount $currency\n")
  if (payBefore != null) append("Pay before: $payBefore\n")
  append("\n")
  append("Checkout: $checkout\n")
  if (links.isNotEmpty()) {
    append("\nPayment links:\n")
    links.forEach { append(it).append('\n') }
  }
  append("\n")
  append("Pay the exact amount through the checkout link or one of the payment links above.\n")
  append("Your signed activation receipt will be delivered to this chat automatically once the payment is confirmed.\n")
  if (notice != null) append("\n").append(notice).append('\n')
  if (orderCard != null) append("\n").append("POPOPX_ORDER_CARD ").append(orderCard).append('\n')
}

private const val ORDER_URI_MONTHLY_FULL =
  "popopx://btcpay?kind=order&v=1&sku=com.popopx.badge.node.monthly&q=1&n=0123456789abcdef0123456789abcdef&t=1765000000000"

private fun shkChannelJson(
  asset: String,
  network: String,
  address: String,
  cryptoAmount: String,
  qrUri: String,
): String =
  """{"asset":"$asset","network":"$network","address":"$address","crypto_amount":"$cryptoAmount","qr_uri":"$qrUri"}"""

private val shkChannelsJson: List<String> = listOf(
  shkChannelJson("USDT", "TRC20", "TTestAddress123", "6.99", "tron:TTestAddress123?amount=6.99"),
  shkChannelJson("USDT", "POLYGON", "0xTestPolygon", "6.99", "ethereum:0xTestPolygon?amount=6.99"),
  shkChannelJson("BTC", "BTC", "bc1qtestaddress", "0.0001", "bitcoin:bc1qtestaddress?amount=0.0001"),
  shkChannelJson("LTC", "LTC", "ltc1qtestaddress", "0.1", "litecoin:ltc1qtestaddress?amount=0.1"),
)

private val shkLinks: List<String> = listOf(
  "USDT-TRC20: tron:TTestAddress123?amount=6.99",
  "USDT-POLYGON: ethereum:0xTestPolygon?amount=6.99",
  "BTC: bitcoin:bc1qtestaddress?amount=0.0001",
  "LTC: litecoin:ltc1qtestaddress?amount=0.1",
)

private fun orderCardJson(
  orderId: String = "inv_0001",
  plan: String = "1m",
  amount: String = "6.99",
  currency: String = "USD",
  expiresAt: String = "2026-12-20T10:00:00Z",
  orderUri: String = ORDER_URI_MONTHLY_FULL,
  channels: List<String> = shkChannelsJson,
): String =
  """{"order_id":"$orderId","plan":"$plan","amount_usd":"$amount","currency":"$currency","expires_at":"$expiresAt","order_uri":"$orderUri","payment_channels":[${channels.joinToString(",")}]}"""

private fun signedReceipt(
  fixture: CommerceFixture,
  nonce: String,
  sku: PopopxBotSku = PopopxBotSku.BADGE_MONTHLY,
  quantity: Int = 1,
  txId: String = "tx-0001",
): PopopxBotReceiptToken {
  val unsigned = PopopxBotReceiptToken(
    nonce = nonce,
    sku = sku,
    quantity = quantity,
    txId = txId,
    issuedAtMs = CommerceFixture.START_MS,
    issuerPublicKeyBase64URL = fixture.signature.localPublicKeyBase64URL(),
    signature = "",
  )
  val signed = fixture.signature.signatureBase64URL(unsigned.canonicalBytes()) ?: error("fixture cannot sign")
  return unsigned.copy(signature = signed)
}

class PopopxBotInvoiceTest {
  private val fixture = CommerceFixture()
  private val badge = PopopxBadgeManager(fixture.defaults, fixture.store) { fixture.nowMs() }
  private val orders = PopopxBotOrders(
    store = fixture.store,
    badge = badge,
    credits = fixture.manager(),
    nowMs = { fixture.nowMs() },
  )
  private val start = CommerceFixture.START_MS

  // MARK: parser

  @Test
  fun theDeployedTemplateParsesEveryField() {
    val invoice = assertNotNull(PopopxBotInvoice.parse(botInvoiceText()))
    assertEquals("inv_0001", invoice.invoiceId)
    assertEquals(PopopxBotSku.BADGE_MONTHLY, invoice.sku)
    assertEquals(1, invoice.quantity)
    assertEquals("6.99", invoice.amountText)
    assertEquals("USD", invoice.currency)
    // 2026-12-20T10:00:00Z, the formatIso output with the `.000` stripped.
    assertEquals(1_797_760_800_000L, invoice.expiresAtMs)
    assertEquals("https://btcpay.popopx.chat/i/inv_0001", invoice.checkoutUrl)
    assertEquals(listOf(PopopxBotInvoice.SCHEME_LIGHTNING, PopopxBotInvoice.SCHEME_BITCOIN), invoice.links.map { it.scheme })
    // Lightning first: the sheet opens on the method that settles in seconds.
    assertEquals(listOf(PopopxBotPayMethod.LIGHTNING, PopopxBotPayMethod.ONCHAIN), invoice.methods)
    assertEquals("Lightning", invoice.lightningLink?.label)
    assertEquals(10_000L, invoice.sats, "BIP21 amount 0.00010000 is 10,000 sats")
    assertEquals("0.00010000", invoice.btcText)
    // Copy payloads carry the wallet-readable text only: bare bolt11, address without the query.
    assertEquals("lnbc100u1p3abcdef", invoice.lightningLink?.copyText())
    assertEquals("bc1qexample0000000000000000000000", invoice.onChainLink?.copyText())
    assertTrue(invoice.paymentChannels.isEmpty(), "legacy cards carry no structured channels")
  }

  @Test
  fun theMinimalTemplateWithoutExpiryOrLinksStillParses() {
    val text = botInvoiceText(payBefore = null, links = emptyList())
    val invoice = assertNotNull(PopopxBotInvoice.parse(text))
    assertNull(invoice.expiresAtMs)
    assertTrue(invoice.links.isEmpty())
    assertTrue(invoice.methods.isEmpty())
    assertNull(invoice.sats)
    assertNull(invoice.btcText)
  }

  @Test
  fun templateDriftRefusesTheWholeCard() {
    val good = botInvoiceText()
    assertNotNull(PopopxBotInvoice.parse(good), "positive control")
    // Every one of these is a half-understood money card; the parser must answer null, never a partial card.
    assertNull(PopopxBotInvoice.parse(good.replaceFirst("POPOPX order created", "Popopx order created")), "header case")
    assertNull(PopopxBotInvoice.parse(good.replace("Order number: ", "Order: ")), "order line prefix")
    assertNull(PopopxBotInvoice.parse(good.replace(" — 30 days", " - 30 days")), "hyphen instead of the em dash")
    assertNull(PopopxBotInvoice.parse(good.replace(" × 1", " x 1")), "ascii x instead of U+00D7")
    assertNull(PopopxBotInvoice.parse(good.replace("Item: POPOPX Badge — 30 days × 1", "Item: POPOPX Badge — 30 days × 0")), "quantity 0")
    assertNull(PopopxBotInvoice.parse(good.replace("Amount: 6.99 USD", "Amount: 6.99 ")), "currency missing")
    assertNull(PopopxBotInvoice.parse(good.replace("Amount: 6.99 USD", "Amount: 6.999999999 USD")), "9-decimal amount")
    assertNull(PopopxBotInvoice.parse(good.replace("Pay before: 2026-12-20T10:00:00Z", "Pay before: soon")), "garbage expiry")
    assertNull(PopopxBotInvoice.parse(good.replace("https://btcpay", "http://btcpay")), "plain http checkout")
    assertNull(PopopxBotInvoice.parse(good.replace("https://btcpay", "https:// btcpay")), "checkout with a space")
    // The trailer pair is the anti-spoof tail; each sentence alone is incomplete.
    assertNull(PopopxBotInvoice.parse(good.replace("\nPay the exact amount through the checkout link or one of the payment links above.", "")))
    assertNull(PopopxBotInvoice.parse(good.replace(" once the payment is confirmed.", " once paid.")), "trailer reworded")
    // Line order drift: entitlement and amount swapped.
    assertNull(
      PopopxBotInvoice.parse(
        good.replace("Entitlement: Badge: 30 days\nAmount: 6.99 USD", "Amount: 6.99 USD\nEntitlement: Badge: 30 days")
      )
    )
    // Everything after the receipt trailer must be a notice block that starts after a blank line.
    assertNull(PopopxBotInvoice.parse(good + "Extra line welded on.\n"), "notice without the blank separator")
  }

  @Test
  fun unknownWellFormedLinkSchemesAreSkippedButMalformedLinesRefuseTheCard() {
    val skipped = assertNotNull(
      PopopxBotInvoice.parse(
        botInvoiceText(
          links = listOf(
            "Lightning: lightning:lnbc100u1p3abcdef",
            "Web checkout: https://btcpay.popopx.chat/i/inv_0001",
            "Monero: monero:4abcdef",
          )
        )
      )
    )
    assertEquals(listOf(PopopxBotInvoice.SCHEME_LIGHTNING), skipped.links.map { it.scheme })
    assertEquals(10_000L, skipped.sats, "falls back to the bolt11 amount when no BIP21 link survives")

    assertNull(PopopxBotInvoice.parse(botInvoiceText(links = listOf("no separator line"))), "malformed line")
    // Schemes are case-insensitive per RFC 3986; the dispatch key is the lowercased scheme, the URI keeps its bytes.
    val mixedCase = assertNotNull(
      PopopxBotInvoice.parse(botInvoiceText(links = listOf("Bitcoin on-chain: bitcoin:BC1Q?amount=1")))
    )
    assertEquals(100_000_000L, mixedCase.sats)
    assertEquals("bitcoin:BC1Q?amount=1", mixedCase.onChainLink?.uri)
    val nine = (1..9).map { "Link $it: lightning:lnbc100u1p3abcdef$it" }
    assertNull(PopopxBotInvoice.parse(botInvoiceText(links = nine)), "more links than the cap")
    val eight = (1..8).map { "Link $it: lightning:lnbc100u1p3abcdef$it" }
    assertNotNull(PopopxBotInvoice.parse(botInvoiceText(links = eight)), "positive control at the cap")
  }

  @Test
  fun theOperatorNoticeIsAllowedAndTheWholeTextCapRefuses() {
    val withNotice = assertNotNull(PopopxBotInvoice.parse(botInvoiceText(notice = "Operator notice: maintenance tonight.")))
    assertEquals("inv_0001", withNotice.invoiceId)
    assertEquals(emptyList(), withNotice.paymentChannels)
    val oversized = botInvoiceText(notice = "x".repeat(PopopxBotInvoice.MAXIMUM_TEXT_CHARACTERS))
    assertNull(PopopxBotInvoice.parse(oversized), "past the whole-text cap the card is drift")
  }

  // MARK: structured order-card payload (SHKeeper payment_channels)

  @Test
  fun theStructuredOrderCardCarriesShkeeperPaymentChannels() {
    val text = botInvoiceText(
      entitlement = "30 badge days (POPOPX Badge — 30 days × 1)",
      links = shkLinks,
      orderCard = orderCardJson(),
    )
    assertTrue(text.length < PopopxBotInvoice.MAXIMUM_TEXT_CHARACTERS)
    val invoice = assertNotNull(PopopxBotInvoice.parse(text))
    assertEquals(PopopxBotSku.BADGE_MONTHLY, invoice.sku)
    assertEquals(4, invoice.paymentChannels.size)
    assertEquals(listOf("USDT-TRC20", "USDT-POLYGON", "BTC", "LTC"), invoice.paymentChannels.map { it.label })
    val trc20 = invoice.paymentChannels[0]
    assertEquals("USDT", trc20.asset)
    assertEquals("TRC20", trc20.network)
    assertEquals("TTestAddress123", trc20.address)
    assertEquals("6.99", trc20.cryptoAmount)
    assertEquals("tron:TTestAddress123?amount=6.99", trc20.qrUri)
    assertEquals("TTestAddress123", trc20.copyText(), "the clipboard gets the receiving address, not the URI")
    val btc = invoice.paymentChannels[2]
    assertEquals("BTC", btc.label, "network equal to asset prints bare BTC")
    assertEquals("0.0001", btc.cryptoAmount)
    assertEquals("bitcoin:bc1qtestaddress?amount=0.0001", btc.qrUri)
    val ltc = invoice.paymentChannels[3]
    assertEquals("LTC", ltc.label)
    assertEquals("0.1", ltc.cryptoAmount)
    assertEquals("litecoin:ltc1qtestaddress?amount=0.1", ltc.qrUri)
    // Legacy link block keeps only the schemes it always drove; SHKeeper channels come from the JSON block.
    assertEquals(listOf(PopopxBotInvoice.SCHEME_BITCOIN), invoice.links.map { it.scheme })
    assertEquals(10_000L, invoice.sats)
    val detected = assertIs<PopopxCommerceContent.BotInvoice>(PopopxCommerceContent.detect(text))
    assertEquals(4, detected.invoice.paymentChannels.size)
  }

  @Test
  fun customNoticeAndStructuredBlockCompose() {
    val text = botInvoiceText(
      links = shkLinks,
      notice = "Operator notice: maintenance tonight.\nSecond notice line.",
      orderCard = orderCardJson(),
    )
    val invoice = assertNotNull(PopopxBotInvoice.parse(text))
    assertEquals(4, invoice.paymentChannels.size)
    assertEquals("inv_0001", invoice.invoiceId)
  }

  @Test
  fun emptyPaymentChannelsArrayIsValidAndLeavesLegacyMethods() {
    val invoice = assertNotNull(
      PopopxBotInvoice.parse(
        botInvoiceText(links = emptyList(), orderCard = orderCardJson(channels = emptyList()))
      )
    )
    assertTrue(invoice.paymentChannels.isEmpty())
    assertTrue(invoice.methods.isEmpty())
  }

  @Test
  fun twelveChannelsSurviveTheCardWhoseLegacyLinkBlockIsCappedAtEight() {
    val channels = (0 until 12).map {
      shkChannelJson("USDT", "TRC20", "TAddress$it", "1", "tron:TAddress$it")
    }
    val links = (0 until 8).map { "USDT-TRC20: tron:TAddress$it" }
    val text = botInvoiceText(
      invoiceId = "shk_many",
      itemName = "POPOPX Badge — 365 days",
      entitlement = "365 badge days (POPOPX Badge — 365 days × 1)",
      amount = "49.99",
      links = links,
      orderCard = orderCardJson(
        orderId = "shk_many",
        plan = "12m",
        amount = "49.99",
        orderUri = "popopx://btcpay?kind=order&v=1",
        channels = channels,
      ),
    )
    assertTrue(text.length < PopopxBotInvoice.MAXIMUM_TEXT_CHARACTERS)
    val invoice = assertNotNull(PopopxBotInvoice.parse(text))
    assertEquals(PopopxBotSku.BADGE_ANNUAL, invoice.sku)
    assertEquals(12, invoice.paymentChannels.size)
    assertEquals("TAddress0", invoice.paymentChannels.first().address)
    assertEquals("TAddress11", invoice.paymentChannels.last().address)
  }

  @Test
  fun malformedOrMismatchedStructuredBlocksRefuseTheWholeCard() {
    val good = botInvoiceText(links = shkLinks, orderCard = orderCardJson())
    assertNotNull(PopopxBotInvoice.parse(good), "positive control")
    fun withCard(card: String, notice: String? = null) =
      PopopxBotInvoice.parse(botInvoiceText(links = shkLinks, notice = notice, orderCard = card))

    assertNull(withCard(""), "marker without JSON")
    assertNull(withCard("""{"bad":true}"""))
    assertNull(withCard(orderCardJson().dropLast(1)), "truncated JSON")
    assertNull(withCard(orderCardJson(orderId = "inv_other")), "order id drift")
    assertNull(withCard(orderCardJson(plan = "12m")), "plan drift")
    assertNull(withCard(orderCardJson(amount = "7.00")), "amount drift")
    assertNull(withCard(orderCardJson(currency = "EUR")), "currency drift")
    assertNull(withCard(orderCardJson(expiresAt = "2026-12-20T10:00:01Z")), "expiry drift")
    assertNull(withCard(orderCardJson(expiresAt = "soon")), "garbage expiry")
    assertNull(withCard(orderCardJson(orderUri = ORDER_URI_MONTHLY_FULL.replace("&q=1&", "&q=2&"))), "order uri quantity drift")
    assertNull(withCard(orderCardJson(orderUri = ORDER_URI_MONTHLY_FULL.replace("monthly", "annual"))), "order uri sku drift")
    assertNull(withCard(orderCardJson(orderUri = "popopx://btcpay?kind=order&v=1&sku=x&q=1")), "partial order uri")
    assertNull(withCard(orderCardJson(orderUri = "https://btcpay.example/order")), "non-token order uri")
    assertNull(withCard(orderCardJson().replace("\"plan\":\"1m\",", "")), "missing required key")
    assertNull(
      withCard(orderCardJson().replace("\"plan\":\"1m\",", "\"plan\":\"1m\",\"extra\":\"x\",")),
      "extra key",
    )
    assertNull(withCard(orderCardJson().replace("\"payment_channels\":[", "\"payment_channels\":{")), "channels wrong type")

    // A marker must be the last line, separated from the trailer/notice by a blank line and unique.
    val trimmed = good.trimEnd()
    assertNull(PopopxBotInvoice.parse(trimmed + "\nTrailing after marker.\n"), "marker not last")
    assertNull(
      PopopxBotInvoice.parse(good.replace("\n\nPOPOPX_ORDER_CARD", "\nPOPOPX_ORDER_CARD")),
      "marker welded to trailer without blank separator",
    )
    assertNull(
      PopopxBotInvoice.parse(trimmed + "\n\nPOPOPX_ORDER_CARD ${orderCardJson()}\n"),
      "duplicate marker blocks",
    )
  }

  @Test
  fun malformedOrDriftingChannelsRefuseTheWholeCard() {
    fun parseWith(channels: List<String>) =
      PopopxBotInvoice.parse(botInvoiceText(links = shkLinks, orderCard = orderCardJson(channels = channels)))
    fun single(channel: String) = parseWith(listOf(channel))

    assertNotNull(parseWith(shkChannelsJson), "positive control")
    assertEquals(0, assertNotNull(parseWith(emptyList())).paymentChannels.size)
    assertNull(
      single("""{"asset":"USDT","network":"TRC20","address":"TTestAddress123","crypto_amount":"6.99"}"""),
      "missing qr_uri",
    )
    assertNull(
      single("""{"asset":"USDT","network":"TRC20","address":"TTestAddress123","crypto_amount":"6.99","qr_uri":"tron:T?amount=1","extra":"x"}"""),
      "extra channel key",
    )
    assertNull(single(shkChannelJson("USDT/USD", "TRC20", "TAddr", "1", "tron:TAddr")), "bad asset")
    assertNull(single(shkChannelJson("USDT", "", "TAddr", "1", "tron:TAddr")), "empty network")
    assertNull(single(shkChannelJson("USDT", "TRC20", "", "1", "tron:TAddr")), "empty address")
    assertNull(single(shkChannelJson("USDT", "TRC20", "TAddr with space", "1", "tron:TAddr")), "address whitespace")
    assertNull(single(shkChannelJson("USDT", "TRC20", "T".repeat(513), "1", "tron:TAddr")), "address too long")
    assertNull(single(shkChannelJson("USDT", "TRC20", "TAddr", "0", "tron:TAddr")), "zero crypto amount")
    assertNull(single(shkChannelJson("USDT", "TRC20", "TAddr", "0.0", "tron:TAddr")), "zero decimal crypto amount")
    assertNull(single(shkChannelJson("USDT", "TRC20", "TAddr", "-1", "tron:TAddr")), "negative crypto amount")
    assertNull(single(shkChannelJson("USDT", "TRC20", "TAddr", "1.0000000000000000001", "tron:TAddr")), "19 decimals")
    assertNull(single(shkChannelJson("USDT", "TRC20", "TAddr", " 1 ", "tron:TAddr")), "amount whitespace")
    assertNull(single(shkChannelJson("USDT", "TRC20", "TAddr", "1", "")), "empty qr_uri")
    assertNull(single(shkChannelJson("USDT", "TRC20", "TAddr", "1", "tron:TAddr with space")), "qr_uri whitespace")
    assertNull(single(shkChannelJson("USDT", "TRC20", "TAddr", "1", "TAddrNoScheme")), "qr_uri without scheme")
    assertNull(single(shkChannelJson("USDT", "TRC20", "TAddr", "1", "1tron:TAddr")), "bad qr_uri scheme")
    assertNull(parseWith(listOf("not-an-object")), "channel not object")
    assertNull(parseWith(shkChannelsJson.dropLast(1) + listOf("\"string\"")), "channel primitive")
  }

  // MARK: sats

  @Test
  fun bip21AmountsBecomeIntegerSats() {
    fun satsOf(link: String): Long? =
      PopopxBotInvoice.parse(botInvoiceText(links = listOf("Bitcoin on-chain: $link")))?.sats
    assertEquals(10_000L, satsOf("bitcoin:bc1qaddr?amount=0.00010000"))
    assertEquals(150_000_000L, satsOf("bitcoin:bc1qaddr?amount=1.5"))
    assertEquals(1L, satsOf("bitcoin:bc1qaddr?amount=0.00000001"))
    assertNull(satsOf("bitcoin:bc1qaddr?amount=0.000000001"), "9 decimals is not a bitcoin amount")
    assertNull(satsOf("bitcoin:bc1qaddr?amount=0"), "zero amount")
    assertNull(satsOf("bitcoin:bc1qaddr?amount=.5"), "missing whole part")
    assertNull(satsOf("bitcoin:bc1qaddr"), "no amount at all")
    assertEquals(50_000_000L, satsOf("bitcoin:bc1qaddr?label=x&amount=0.5&amount=9"), "the amount key wins wherever it sits")
  }

  @Test
  fun bolt11AmountsUseTheHrpUnits() {
    fun satsOf(payload: String): Long? =
      PopopxBotInvoice.parse(botInvoiceText(links = listOf("Lightning: lightning:$payload")))?.sats
    assertEquals(1_000L, satsOf("lnbc10u1p3abc"), "10 µBTC")
    assertEquals(100_000L, satsOf("lnbc1m1qq"), "1 mBTC")
    assertEquals(1L, satsOf("lnbc10n1abc"), "10 nBTC = 1 sat")
    assertEquals(1L, satsOf("lnbc10000p1abc"), "10000 pBTC = 1 sat")
    assertEquals(100_000_000L, satsOf("lnbc11abc"), "no unit = whole BTC (digits before the bech32 separator)")
    assertEquals(100_000_000L, satsOf("lnbc11pp5qqqq"), "the separator is the LAST 1; the data part never carries one")
    assertEquals(1_000L, satsOf("lntb10u1abc"), "testnet network prefix")
    assertEquals(1_000L, satsOf("lnsb10u1abc"), "signet network prefix")
    assertEquals(1_000L, satsOf("lnbcrt10u1abc"), "regtest network prefix")
    assertNull(satsOf("lnbc15p1abc"), "15 pBTC is not whole msat")
    assertNull(satsOf("lnbc1p1abc"), "0.1 msat floors to 0 sats, refused rather than printed as zero")
    assertNull(satsOf("lnbc10x1abc"), "unknown unit")
    assertNull(satsOf("lnxx10u1abc"), "unknown network")
    assertNull(satsOf("lnbc1"), "amountless invoice")
    assertNull(satsOf("lnbc1abc"), "amountless invoice with a data part")
    assertNull(satsOf("lnbc10uabc"), "no bech32 separator at all")
  }

  // MARK: ledger binding

  @Test
  fun anInvoiceBindsToTheOldestMatchingUnboundOrder() {
    val first = assertNotNull(orders.beginOrder(PopopxBotSku.BADGE_MONTHLY, 1, contactId = 7L))
    fixture.advanceMs(1_000)
    val second = assertNotNull(orders.beginOrder(PopopxBotSku.BADGE_MONTHLY, 1, contactId = 7L))
    val invoiceA = assertNotNull(PopopxBotInvoice.parse(botInvoiceText(invoiceId = "inv_A")))
    val invoiceB = assertNotNull(PopopxBotInvoice.parse(botInvoiceText(invoiceId = "inv_B")))
    assertEquals(first.nonce, orders.bindInvoice(invoiceA, 7L)?.nonce, "the bot answers orders in order")
    assertEquals(second.nonce, orders.bindInvoice(invoiceB, 7L)?.nonce)
    assertEquals("inv_A", orders.orderForInvoice("inv_A")?.invoiceId)
    assertEquals(second.nonce, orders.orderForInvoice("inv_B")?.nonce)
  }

  @Test
  fun bindingRefusalsKeepTheOrphanCardOffTheLedger() {
    assertNotNull(orders.beginOrder(PopopxBotSku.BADGE_MONTHLY, 1, contactId = 7L))
    val invoice = assertNotNull(PopopxBotInvoice.parse(botInvoiceText()))
    assertNull(orders.bindInvoice(invoice, 8L), "another chat cannot claim the order")
    val creditsInvoice = assertNotNull(PopopxBotInvoice.parse(botInvoiceText(itemName = "POPOPX Compute Credits — 100")))
    assertNull(orders.bindInvoice(creditsInvoice, 7L), "sku mismatch")
    val quantityInvoice = assertNotNull(PopopxBotInvoice.parse(botInvoiceText(quantity = 2)))
    assertNull(orders.bindInvoice(quantityInvoice, 7L), "quantity mismatch")

    fixture.advanceMs(PopopxBotOrders.INVOICE_BINDING_WINDOW_MS + 1)
    assertNull(orders.bindInvoice(invoice, 7L), "outside the seven-day answer window")
    assertNull(orders.orderForInvoice("inv_0001"))
  }

  @Test
  fun rebindingTheSameInvoiceIsIdempotentAndFirstBindingWins() {
    val order = assertNotNull(orders.beginOrder(PopopxBotSku.BADGE_MONTHLY, 1, contactId = 7L))
    val invoice = assertNotNull(PopopxBotInvoice.parse(botInvoiceText()))
    assertEquals(order.nonce, orders.bindInvoice(invoice, 7L)?.nonce)
    assertEquals(order.nonce, orders.bindInvoice(invoice, 7L)?.nonce, "replay of the same message is a no-op")
    assertEquals(1, orders.orders().count { it.invoiceId == "inv_0001" })
    assertNull(orders.bindInvoice(invoice, 8L), "a bound invoice never moves to another chat")
  }

  // MARK: inbound observer

  @Test
  fun theObserverBindsTheInvoiceAndIgnoresChatter() {
    val order = assertNotNull(orders.beginOrder(PopopxBotSku.BADGE_MONTHLY, 1, contactId = 7L))
    assertIs<PopopxBotInboxOutcome.Ignored>(orders.observeIncoming("hello there", 7L))
    assertIs<PopopxBotInboxOutcome.Malformed>(
      orders.observeIncoming(botInvoiceText().replace(" once the payment is confirmed.", " once paid."), 7L)
    )
    val bound = assertIs<PopopxBotInboxOutcome.InvoiceBound>(orders.observeIncoming(botInvoiceText(), 7L))
    assertEquals(order.nonce, bound.order.nonce)
    assertEquals("inv_0001", bound.order.invoiceId)
    // A second identical delivery finds the row already bound and reports the same binding, not a new one.
    val again = assertIs<PopopxBotInboxOutcome.InvoiceBound>(orders.observeIncoming(botInvoiceText(), 7L))
    assertEquals(order.nonce, again.order.nonce)
  }

  @Test
  fun anUnmatchableInvoiceIsReportedAndStaysOffTheLedger() {
    assertIs<PopopxBotInboxOutcome.InvoiceUnmatched>(orders.observeIncoming(botInvoiceText(), 7L))
    assertNull(orders.orderForInvoice("inv_0001"))
  }

  @Test
  fun theReceiptObserverActivatesOnceAndReportsTheOutcome() {
    val order = assertNotNull(orders.beginOrder(PopopxBotSku.BADGE_MONTHLY, 1, contactId = 7L))
    val receipt = signedReceipt(fixture, order.nonce)
    val settled = assertIs<PopopxBotInboxOutcome.ReceiptSettled>(
      orders.observeIncoming("Payment confirmed. Your receipt:\n${receipt.wireString()}", 7L)
    )
    assertIs<PopopxBotActivation.BadgeActivated>(settled.result)
    assertEquals(start + 30 * DAY_MS, badge.record()?.expiresAtMs)
    // The replay finds the terminal state: no second entitlement, ever.
    val replay = assertIs<PopopxBotInboxOutcome.ReceiptSettled>(
      orders.observeIncoming(receipt.wireString(), 7L)
    )
    assertIs<PopopxBotActivation.AlreadyActivated>(replay.result)
    assertEquals(start + 30 * DAY_MS, badge.record()?.expiresAtMs)
  }

  @Test
  fun aTamperedReceiptOnTheWireIsRefusedWithoutEntitlement() {
    val order = assertNotNull(orders.beginOrder(PopopxBotSku.BADGE_MONTHLY, 1, contactId = 7L))
    val wire = signedReceipt(fixture, order.nonce).wireString().replace("&q=1&", "&q=2&")
    val settled = assertIs<PopopxBotInboxOutcome.ReceiptSettled>(orders.observeIncoming(wire, 7L))
    assertIs<PopopxBotActivation.InvalidSignature>(settled.result)
    assertEquals(PopopxBadgePhase.Dormant, badge.phase())

    assertIs<PopopxBotInboxOutcome.Malformed>(orders.observeIncoming("popopx://btcpay?kind=receipt&broken", 7L))
  }

  @Test
  fun theFullBotConversationComposesInvoiceBindingAndReceiptActivation() {
    val order = assertNotNull(orders.beginOrder(PopopxBotSku.CREDITS_500, 2, contactId = 42L))
    val text = botInvoiceText(
      itemName = "POPOPX Compute Credits — 500",
      quantity = 2,
      entitlement = "Compute Credits: 1000",
      amount = "17.98",
    )
    // The render-side entry point picks the invoice card out of the raw message text.
    val detected = assertIs<PopopxCommerceContent.BotInvoice>(PopopxCommerceContent.detect(text))
    val invoice = detected.invoice
    assertIs<PopopxBotInboxOutcome.InvoiceBound>(orders.observeIncoming(text, 42L))
    val bound = assertNotNull(orders.orderForInvoice(invoice.invoiceId))
    assertEquals(order.nonce, bound.nonce)
    assertIs<PopopxBotInvoiceStatus.Open>(invoice.status(bound, fixture.nowMs()))

    val receipt = signedReceipt(fixture, order.nonce, sku = PopopxBotSku.CREDITS_500, quantity = 2)
    val settled = assertIs<PopopxBotInboxOutcome.ReceiptSettled>(orders.observeIncoming(receipt.wireString(), 42L))
    val credited = assertIs<PopopxBotActivation.CreditsCredited>(settled.result)
    assertEquals(1_000, credited.balance)
    // The card flips to Activated from the same ledger read, even after the invoice expiry.
    val row = assertNotNull(orders.orderForInvoice("inv_0001"))
    assertIs<PopopxBotInvoiceStatus.Activated>(invoice.status(row, fixture.nowMs() + 365 * DAY_MS))
  }

  @Test
  fun structuredCardBindsAndSignedReceiptFlipsStatusToActivated() {
    val order = assertNotNull(orders.beginOrder(PopopxBotSku.BADGE_MONTHLY, 1, contactId = 7L))
    val text = botInvoiceText(
      entitlement = "30 badge days (POPOPX Badge — 30 days × 1)",
      links = shkLinks,
      orderCard = orderCardJson(),
    )
    val invoice = assertIs<PopopxCommerceContent.BotInvoice>(PopopxCommerceContent.detect(text)).invoice
    assertEquals(4, invoice.paymentChannels.size)
    assertIs<PopopxBotInboxOutcome.InvoiceBound>(orders.observeIncoming(text, 7L))
    val bound = assertNotNull(orders.orderForInvoice("inv_0001"))
    assertEquals(order.nonce, bound.nonce)
    assertIs<PopopxBotInvoiceStatus.Open>(invoice.status(bound, fixture.nowMs()))

    val receipt = signedReceipt(fixture, order.nonce)
    val settled = assertIs<PopopxBotInboxOutcome.ReceiptSettled>(orders.observeIncoming(receipt.wireString(), 7L))
    assertIs<PopopxBotActivation.BadgeActivated>(settled.result)
    val activatedRow = assertNotNull(orders.orderForInvoice("inv_0001"))
    assertIs<PopopxBotInvoiceStatus.Activated>(invoice.status(activatedRow, fixture.nowMs()))
    assertEquals(start + 30 * DAY_MS, badge.record()?.expiresAtMs)
  }

  // MARK: status

  @Test
  fun theCardStatusPrefersActivationThenExpiry() {
    val order = assertNotNull(orders.beginOrder(PopopxBotSku.BADGE_MONTHLY, 1, contactId = 7L))
    val invoice = assertNotNull(PopopxBotInvoice.parse(botInvoiceText()))
    val expiry = assertNotNull(invoice.expiresAtMs)

    assertIs<PopopxBotInvoiceStatus.Unbound>(invoice.status(null, start))
    assertIs<PopopxBotInvoiceStatus.Open>(invoice.status(order, expiry))
    assertIs<PopopxBotInvoiceStatus.Expired>(invoice.status(order, expiry + 1))
    // Activation outranks expiry: the receipt arrived after the deadline, the badge still lights.
    assertIs<PopopxBotActivation.BadgeActivated>(
      orders.activate(signedReceipt(fixture, order.nonce), 7L, now = expiry + DAY_MS)
    )
    val activatedRow = assertNotNull(orders.order(order.nonce))
    assertIs<PopopxBotInvoiceStatus.Activated>(invoice.status(activatedRow, expiry + 2 * DAY_MS))
    // The invoice without an expiry is open forever when unactivated.
    val openEnded = assertNotNull(PopopxBotInvoice.parse(botInvoiceText(payBefore = null)))
    assertIs<PopopxBotInvoiceStatus.Open>(openEnded.status(order, start + 10_000 * DAY_MS))
  }
}
