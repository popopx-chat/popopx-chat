package chat.popopx.app.commerce

import chat.popopx.common.commerce.PopopxBotChannelReceiptToken
import chat.popopx.common.commerce.PopopxBotOrderToken
import chat.popopx.common.commerce.PopopxBotReceiptToken
import chat.popopx.common.commerce.PopopxBotSku
import chat.popopx.common.commerce.PopopxChannelOrderFields
import chat.popopx.common.commerce.PopopxChannelOrderTarget
import chat.popopx.common.commerce.PopopxChannelSku
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The POPOPX Channels v2 receipt, locked byte-for-byte to the BTCPay bot's finalized spec
// (popopx-chat-BTCPay PR #4 head `2b7181a8`: receipt.ts / channel.ts / sku.ts / orders.ts).
//
// The canonical strings and wire layouts below are written out BY HAND from that spec — computing
// them here would only prove this module agrees with itself. Signatures are real: the fixture's own
// P-256 key signs the canonical bytes and verification runs through the same
// PopopxCommerceSignature path iOS mirrors, so a tampered field is a failed signature, not a mock.

private const val NONCE = "0123456789abcdef"
private const val ISSUED = 1_765_000_000_000L
private const val CHANNEL = "chan_alpha1"
private const val MONTHLY_EXPIRES = 1_767_592_000_000L

private fun monthlyToken(
  quantity: Int = 1,
  txId: String = "invoice-1",
): PopopxBotChannelReceiptToken = PopopxBotChannelReceiptToken(
  nonce = NONCE,
  sku = PopopxChannelSku.SUB_MONTHLY,
  quantity = quantity,
  txId = txId,
  issuedAtMs = ISSUED,
  channelId = CHANNEL,
  videoId = null,
  expiresAtMs = PopopxChannelSku.subscriptionExpiryMs(30, quantity, ISSUED),
  issuerPublicKeyBase64URL = "",
  signature = "",
)

private fun CommerceFixture.sign(token: PopopxBotChannelReceiptToken): PopopxBotChannelReceiptToken =
  token.copy(
    issuerPublicKeyBase64URL = signature.localPublicKeyBase64URL(),
    signature = signature.signatureBase64URL(token.canonicalBytes()) ?: error("fixture cannot sign"),
  )

class PopopxBotChannelReceiptTest {
  private val fixture = CommerceFixture()

  // MARK: canonical bytes — the cross-end contract

  @Test
  fun theSubscriptionCanonicalStringIsTheSpecifiedPipeForm() {
    // popopx|btcpay_channel_receipt|<nonce>|<sku>|<quantity>|<txId>|<issuedAtMs>|<channelId>|<videoId or empty>|<expiresAtMs>
    assertEquals(
      "popopx|btcpay_channel_receipt|0123456789abcdef|com.popopx.channel.sub.monthly|1|invoice-1|1765000000000|chan_alpha1||1767592000000",
      monthlyToken().canonicalBytes().decodeToString(),
    )
  }

  @Test
  fun theVideoTipCanonicalCarriesTheVideoAndAZeroExpiry() {
    val tip = PopopxBotChannelReceiptToken(
      NONCE, PopopxChannelSku.TIP, 1, "invoice-2", ISSUED, CHANNEL, "vid_42", 0L, "", "",
    )
    assertEquals(
      "popopx|btcpay_channel_receipt|0123456789abcdef|com.popopx.channel.tip|1|invoice-2|1765000000000|chan_alpha1|vid_42|0",
      tip.canonicalBytes().decodeToString(),
    )
    // A channel-level tip writes the empty string where a video id would sit.
    val channelTip = tip.copy(videoId = null)
    assertEquals(
      "popopx|btcpay_channel_receipt|0123456789abcdef|com.popopx.channel.tip|1|invoice-2|1765000000000|chan_alpha1||0",
      channelTip.canonicalBytes().decodeToString(),
    )
  }

  // MARK: wire token

  @Test
  fun theWireFieldOrderAndVidOmissionArePinned() {
    val signed = fixture.sign(monthlyToken())
    val wire = signed.wireString()
    assertTrue(
      wire.startsWith(
        "popopx://btcpay?kind=receipt&v=2&n=0123456789abcdef&sku=com.popopx.channel.sub.monthly&q=1&tx=invoice-1&t=1765000000000&ch=chan_alpha1&x=1767592000000&e="
      ),
      wire,
    )
    assertFalse(wire.contains("&vid="), "a subscription receipt must omit vid: $wire")
    val keys = wire.split("&").map { it.substringBefore('=') }
    assertEquals(listOf("popopx://btcpay?kind", "v", "n", "sku", "q", "tx", "t", "ch", "x", "e", "s"), keys)

    val videoTip = PopopxBotChannelReceiptToken(NONCE, PopopxChannelSku.TIP, 1, "invoice-2", ISSUED, CHANNEL, "vid_42", 0L, "", "")
    val tipWire = fixture.sign(videoTip).wireString()
    assertTrue(tipWire.contains("&ch=chan_alpha1&vid=vid_42&x=0&"), tipWire)
    assertEquals(
      listOf("popopx://btcpay?kind", "v", "n", "sku", "q", "tx", "t", "ch", "vid", "x", "e", "s"),
      tipWire.split("&").map { it.substringBefore('=') },
    )
  }

  @Test
  fun aSignedReceiptRoundTripsThroughParse() {
    val signed = fixture.sign(monthlyToken(quantity = 3))
    assertTrue(signed.isIssuerSignatureValid)
    val parsed = assertNotNull(PopopxBotChannelReceiptToken.parseToken(signed.wireString()))
    assertEquals(signed, parsed)
    assertTrue(parsed.isIssuerSignatureValid)
  }

  @Test
  fun everyTamperedFieldFailsTheSignature() {
    val signed = fixture.sign(monthlyToken())
    assertFalse(signed.copy(channelId = "chan_alpha2").isIssuerSignatureValid)
    assertFalse(signed.copy(expiresAtMs = MONTHLY_EXPIRES + 1).isIssuerSignatureValid)
    assertFalse(signed.copy(quantity = 2).isIssuerSignatureValid)
    assertFalse(signed.copy(txId = "invoice-9").isIssuerSignatureValid)
    // A different machine's key does not verify this one's signature.
    val other = CommerceFixture().sign(monthlyToken())
    assertFalse(signed.copy(issuerPublicKeyBase64URL = other.issuerPublicKeyBase64URL).isIssuerSignatureValid)
  }

  // MARK: refusals — every validator and wire invariant

  @Test
  fun theVersionAndKindLanesDoNotCross() {
    val v2Wire = fixture.sign(monthlyToken()).wireString()
    // The v1 lane refuses v2, and the channel SKU is not in the v1 catalog at all.
    assertNull(PopopxBotReceiptToken.parseToken(v2Wire))
    assertNull(PopopxBotSku.fromProductId("com.popopx.channel.sub.monthly"))
    // And the v2 lane refuses v1.
    val v1Wire = "popopx://btcpay?kind=receipt&v=1&n=0123456789abcdef&sku=com.popopx.badge.node.monthly&q=1&tx=tx-0001&t=1700000000000&e=AA&s=AA"
    assertNull(PopopxBotChannelReceiptToken.parseToken(v1Wire))
  }

  private fun wireOf(
    channelId: String = CHANNEL,
    videoId: String? = null,
    sku: String = "com.popopx.channel.sub.monthly",
    quantity: String = "1",
    txId: String = "invoice-1",
    issued: String = ISSUED.toString(),
    expires: String = MONTHLY_EXPIRES.toString(),
    publicKey: String = "AA",
    signature: String = "AA",
  ): String = buildString {
    append("popopx://btcpay?kind=receipt&v=2&n=").append(NONCE)
    append("&sku=").append(sku).append("&q=").append(quantity).append("&tx=").append(txId).append("&t=").append(issued)
    append("&ch=").append(channelId)
    videoId?.let { append("&vid=").append(it) }
    append("&x=").append(expires).append("&e=").append(publicKey).append("&s=").append(signature)
  }

  @Test
  fun channelAndVideoTargetsFollowTheAlphanumericCaps() {
    assertEquals(64, "a".repeat(64).length)
    assertNotNull(PopopxBotChannelReceiptToken.parseToken(wireOf()))
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(channelId = "")), "empty channel id")
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(channelId = "a".repeat(65))), "65-character channel id")
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(channelId = "chan|alpha")), "pipe in channel id")
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(channelId = "chan alpha")), "space in channel id")
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(videoId = "")), "present-but-empty vid is not a shape the bot writes")
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(videoId = "a".repeat(65))), "65-character video id")
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(videoId = "vid/slash")), "slash in video id")
    assertNotNull(PopopxBotChannelReceiptToken.parseToken(wireOf(videoId = "v".repeat(64))))
  }

  @Test
  fun theExpiryInvariantsSplitTipsFromSubscriptions() {
    // Subscription: a term strictly after issuance; 0 means the bot never signed it.
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(expires = "0")), "subscription with x=0")
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(expires = ISSUED.toString())), "x == issue time")
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(expires = (ISSUED - 1).toString())), "x before issue time")
    // Tip: one unit, no term.
    val tipSku = "com.popopx.channel.tip"
    assertNotNull(PopopxBotChannelReceiptToken.parseToken(wireOf(sku = tipSku, expires = "0")))
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(sku = tipSku, expires = MONTHLY_EXPIRES.toString())), "tip with a term")
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(sku = tipSku, quantity = "2", expires = "0")), "tip with quantity 2")
  }

  @Test
  fun quantityTxAndTimeCapsRefuseRatherThanTruncate() {
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(quantity = "0")))
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(quantity = "10")))
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(txId = "")))
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(txId = "a".repeat(81))))
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(txId = "tx|1")))
    assertNotNull(PopopxBotChannelReceiptToken.parseToken(wireOf(txId = "a".repeat(80))))
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(issued = "1".repeat(16))), "16 digits for t")
    // The unknown-SKU gate: the badge SKUs belong to the v1 lane only.
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(sku = "com.popopx.badge.node.monthly")))
  }

  @Test
  fun keyAndSignatureShapesAreCapped() {
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(publicKey = "")))
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(publicKey = "A".repeat(121))))
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(signature = "")))
    assertNull(PopopxBotChannelReceiptToken.parseToken(wireOf(signature = "A".repeat(181))))
  }

  // MARK: SKU catalog and expiry arithmetic

  @Test
  fun theChannelCatalogMatchesTheBotSkuTable() {
    assertEquals(
      listOf(
        "com.popopx.channel.sub.monthly",
        "com.popopx.channel.sub.quarterly",
        "com.popopx.channel.sub.annual",
        "com.popopx.channel.tip",
      ),
      PopopxChannelSku.entries.map { it.productId },
    )
    assertEquals(listOf(30, 90, 365, null), PopopxChannelSku.entries.map { it.days })
    assertEquals(listOf("$9.99", "$24.99", "$79.99", null), PopopxChannelSku.entries.map { it.fallbackPriceText })
    assertEquals(
      listOf(1_767_592_000_000L, 1_772_776_000_000L, 1_796_536_000_000L, null),
      PopopxChannelSku.entries.map { it.days?.let { days -> PopopxChannelSku.subscriptionExpiryMs(days, 1, ISSUED) } },
    )
    // The bot scales the signed term by quantity (orders.ts channelReceiptExpiry): 3 × 30 days = 90 days.
    assertEquals(ISSUED + 90L * 86_400_000L, PopopxChannelSku.subscriptionExpiryMs(30, 3, ISSUED))
    assertEquals(ISSUED + 270L * 86_400_000L, PopopxChannelSku.subscriptionExpiryMs(90, 3, ISSUED))
  }

  // MARK: order-token channel fields

  @Test
  fun theOrderTargetFragmentFollowsTheBotFieldOrderAndOmitsAbsentFields() {
    assertEquals(
      "&channel_id=chan_alpha1&video_id=vid_42&amount_usd=9.99",
      assertNotNull(PopopxChannelOrderTarget("chan_alpha1", "vid_42", "9.99").queryFragment()),
    )
    assertEquals("&channel_id=chan_alpha1", assertNotNull(PopopxChannelOrderTarget("chan_alpha1").queryFragment()))
    assertEquals(
      "&channel_id=chan_alpha1&amount_usd=0.00000001",
      assertNotNull(PopopxChannelOrderTarget("chan_alpha1", amountUsd = "0.00000001").queryFragment()),
    )
  }

  @Test
  fun channelOrderIdsFollowTheTargetRegex() {
    assertTrue(PopopxChannelOrderFields.isValidChannelId("a".repeat(64)))
    assertFalse(PopopxChannelOrderFields.isValidChannelId(""))
    assertFalse(PopopxChannelOrderFields.isValidChannelId("a".repeat(65)))
    assertFalse(PopopxChannelOrderFields.isValidChannelId("chan|alpha"))
    assertFalse(PopopxChannelOrderFields.isValidChannelId("chan alpha"))
    assertFalse(PopopxChannelOrderFields.isValidChannelId("chan.alpha"))
    assertTrue(PopopxChannelOrderFields.isValidChannelId("Chan_Alpha-1"))
    assertTrue(PopopxChannelOrderFields.isValidVideoId("vid_42"))
    assertFalse(PopopxChannelOrderFields.isValidVideoId("vid#42"))
    assertNull(PopopxChannelOrderTarget("chan|alpha").queryFragment())
    assertNull(PopopxChannelOrderTarget(CHANNEL, videoId = "vid|42").queryFragment())
  }

  @Test
  fun usdAmountsArePositiveDecimalsWithAtMostEightFractionDigits() {
    // amounts.ts validateDecimalAmount: ^\d+(\.\d+)?$, ≤8 decimals, at least one non-zero digit.
    for (valid in listOf("9.99", "10", "0.1", "0.00000001", "123456789.12345678", "1.00000000")) {
      assertTrue(PopopxChannelOrderFields.isValidUsdAmount(valid), valid)
    }
    for (invalid in listOf("", "0", "0.00", ".5", "5.", "1.123456789", "-1", "1e3", "1,5", " 1", "1 ", "1..2", "١٢")) {
      assertFalse(PopopxChannelOrderFields.isValidUsdAmount(invalid), invalid)
    }
    assertNull(PopopxChannelOrderTarget(CHANNEL, amountUsd = "0").queryFragment())
    assertNull(PopopxChannelOrderTarget(CHANNEL, amountUsd = "1.123456789").queryFragment())
  }

  @Test
  fun theChannelFieldsRideAnOrderTokenWithoutDisturbingTheV1Parse() {
    val order = assertNotNull(PopopxBotOrderToken.make(PopopxBotSku.BADGE_MONTHLY, 1, ISSUED, nonce = "0011223344556677"))
    val target = PopopxChannelOrderTarget(CHANNEL, "vid_42", "9.99")
    val full = order.wireString() + assertNotNull(target.queryFragment())
    // The v1 order parser ignores unknown field names: the order still parses, identically.
    assertEquals(order, PopopxBotOrderToken.parse(full))
    // And the channel fields re-read from the same names the bot's parser consults.
    val fields = mapOf("channel_id" to CHANNEL, "video_id" to "vid_42", "amount_usd" to "9.99")
    assertEquals(target, PopopxChannelOrderTarget.fromFields(fields))
    assertNull(PopopxChannelOrderTarget.fromFields(mapOf("video_id" to "vid_42")), "channel_id is the required key")
    assertNull(PopopxChannelOrderTarget.fromFields(mapOf("channel_id" to CHANNEL, "amount_usd" to "x")))
  }
}
