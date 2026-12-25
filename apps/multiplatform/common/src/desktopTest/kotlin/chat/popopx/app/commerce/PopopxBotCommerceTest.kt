package chat.popopx.app.commerce

import chat.popopx.common.commerce.PopopxBadgeCreditsError
import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxBadgePhase
import chat.popopx.common.commerce.PopopxBillingKind
import chat.popopx.common.commerce.PopopxBillingSku
import chat.popopx.common.commerce.PopopxBotActivation
import chat.popopx.common.commerce.PopopxBotIssuerTrust
import chat.popopx.common.commerce.PopopxBotOrderToken
import chat.popopx.common.commerce.PopopxBotOrders
import chat.popopx.common.commerce.PopopxBotReceiptState
import chat.popopx.common.commerce.PopopxBotReceiptToken
import chat.popopx.common.commerce.PopopxBotSku
import chat.popopx.common.commerce.PopopxNodeBadgePeriod
import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.views.commerce.PopopxCommerceContent
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The payment-bot purchase loop, end to end on the ledger: the catalog's overlap with the store, the two wire
// tokens, and the one activation path. The receipt is signed with the fixture's own P-256 key and verified
// against the key the token carries, so tampering below is a real failed signature, not a mocked boolean.
//
// The anti-replay claim tested here is the one the module states: a nonce is bound to the chat it was ordered
// in and to a terminal activated state. What is NOT tested (and cannot be, offline) is the same nonce being
// replayed on a second install — that is the bot's accounting, per the file's own KDoc.

private const val DAY_MS = 86_400_000L

private fun CommerceFixture.signedReceipt(
  nonce: String,
  sku: PopopxBotSku = PopopxBotSku.BADGE_MONTHLY,
  quantity: Int = 1,
  txId: String = "tx-0001",
  issuedAtMs: Long = CommerceFixture.START_MS,
): PopopxBotReceiptToken {
  val unsigned = PopopxBotReceiptToken(
    nonce = nonce,
    sku = sku,
    quantity = quantity,
    txId = txId,
    issuedAtMs = issuedAtMs,
    issuerPublicKeyBase64URL = signature.localPublicKeyBase64URL(),
    signature = "",
  )
  val signed = signature.signatureBase64URL(unsigned.canonicalBytes()) ?: error("fixture cannot sign")
  return unsigned.copy(signature = signed)
}

class PopopxBotCommerceTest {
  private val fixture = CommerceFixture()
  private val badge = PopopxBadgeManager(fixture.defaults, fixture.store) { fixture.nowMs() }
  private val credits = fixture.manager()
  private val orders = PopopxBotOrders(
    store = fixture.store,
    badge = badge,
    credits = credits,
    nowMs = { fixture.nowMs() },
  )
  private val start = CommerceFixture.START_MS

  // MARK: catalog

  @Test
  fun theBotCatalogSharesTheStoreIdsItOverlaps() {
    val storeIds = PopopxBillingSku.entries.map { it.productId }.toSet()
    val overlap = PopopxBotSku.entries.map { it.productId }.filter { it in storeIds }.toSet()
    // One entitlement, one id: the five products Play also sells keep their ids; the retired 90-day and
    // permanent tiers remain parseable bot-only entries (Play carries no SKU for them).
    assertEquals(
      setOf(
        "com.popopx.badge.node.monthly",
        "com.popopx.badge.node.annual",
        "com.popopx.credits.100",
        "com.popopx.credits.500",
        "com.popopx.credits.2000",
      ),
      overlap,
    )
    PopopxBotSku.entries.forEach { bot ->
      val storeSku = PopopxBillingSku.fromProductId(bot.productId) ?: return@forEach
      if (bot.isBadge) assertEquals(storeSku.period, bot.period) else assertEquals(storeSku.creditAmount, bot.creditsAmount)
    }
    assertEquals(PopopxBotSku.BADGE_QUARTERLY, PopopxBotSku.fromProductId("com.popopx.badge.node.quarterly"))
    assertEquals(PopopxBotSku.BADGE_LIFETIME, PopopxBotSku.fromProductId("com.popopx.badge.node.lifetime"))
  }

  @Test
  fun theBotCatalogPinsThePublishedFallbackPrices() {
    // Badge plans follow the bot defaults (1m $6.99, 12m $49.99); credit packs mirror iOS's
    // PopopxNodeBadgeSku.fallbackPriceText/Play catalog ($1.99, $8.99, $29.99). Retired tiers keep null
    // so no stale price is ever printed if some legacy path still asks for their copy.
    assertEquals(
      mapOf<PopopxBotSku, String?>(
        PopopxBotSku.BADGE_MONTHLY to "$6.99",
        PopopxBotSku.BADGE_QUARTERLY to null,
        PopopxBotSku.BADGE_ANNUAL to "$49.99",
        PopopxBotSku.BADGE_LIFETIME to null,
        PopopxBotSku.CREDITS_100 to "$1.99",
        PopopxBotSku.CREDITS_500 to "$8.99",
        PopopxBotSku.CREDITS_2000 to "$29.99",
      ),
      PopopxBotSku.entries.associateWith { it.fallbackPriceText },
    )
  }

  @Test
  fun theCreditPacksPinTheOfficialUsdPricesAcrossBothChannels() {
    assertEquals(
      listOf(PopopxBotSku.CREDITS_100, PopopxBotSku.CREDITS_500, PopopxBotSku.CREDITS_2000),
      PopopxBotSku.creditPacks,
    )
    assertEquals(listOf(100, 500, 2_000), PopopxBotSku.creditPacks.map { it.creditsAmount })
    assertEquals(listOf("$1.99", "$8.99", "$29.99"), PopopxBotSku.creditPacks.map { it.fallbackPriceText })
    val playCredits = PopopxBillingSku.entries.filter { it.kind == PopopxBillingKind.CREDITS }
    assertEquals(
      playCredits.map { it.productId to it.fallbackPriceText },
      PopopxBotSku.creditPacks.map { it.productId to it.fallbackPriceText },
      "the voucher bot packs and the Play catalog must print the same official USD prices",
    )
  }

  @Test
  fun everyCreditPackOrderCarriesItsTierInTheBotRequest() {
    for (sku in PopopxBotSku.creditPacks) {
      val order = assertNotNull(PopopxBotOrderToken.make(sku, 1, start))
      assertEquals(sku, order.sku)
      assertEquals(1, order.quantity)
      assertTrue("sku=${sku.productId}&q=1" in order.wireString(), "${sku.productId} must travel in the order request")
      assertEquals(order, PopopxBotOrderToken.parse(order.wireString()))
    }
  }

  @Test
  fun thePaywallOffersExactlyTheTwoBadgePlans() {
    // The BTCPay bot sells exactly two plans: 1 month (`1m`) at $6.99 and 12 months (`12m`) at $49.99.
    assertEquals(
      listOf(PopopxBotSku.BADGE_MONTHLY, PopopxBotSku.BADGE_ANNUAL),
      PopopxBotSku.badgeTiers,
    )
    assertEquals(listOf(30, 365), PopopxBotSku.badgeTiers.map { it.period?.days })
    assertEquals(listOf("$6.99", "$49.99"), PopopxBotSku.badgeTiers.map { it.fallbackPriceText })
    assertEquals(listOf("1m", "12m"), PopopxBotSku.badgeTiers.map { it.planCode })
    assertFalse(PopopxBotSku.BADGE_QUARTERLY in PopopxBotSku.badgeTiers, "the 3-month tier left the offered list")
    assertFalse(PopopxBotSku.BADGE_LIFETIME in PopopxBotSku.badgeTiers, "the permanent tier left the offered list")
    assertEquals(PopopxBotSku.BADGE_QUARTERLY, PopopxBotSku.fromProductId("com.popopx.badge.node.quarterly"), "old orders still parse")
    assertEquals(PopopxBotSku.BADGE_LIFETIME, PopopxBotSku.fromProductId("com.popopx.badge.node.lifetime"), "old orders still parse")
  }

  // MARK: order token

  @Test
  fun anOrderTokenRoundTripsAndRefusesBadInput() {
    val order = PopopxBotOrderToken.make(PopopxBotSku.CREDITS_500, 3, start)
    assertNotNull(order)
    val parsed = PopopxBotOrderToken.parse("Order: ${order.wireString()} — sent")
    assertEquals(order, parsed)

    assertNull(PopopxBotOrderToken.make(PopopxBotSku.CREDITS_500, 0, start), "quantity below 1")
    assertNull(PopopxBotOrderToken.make(PopopxBotSku.CREDITS_500, PopopxBotSku.MAXIMUM_ORDER_QUANTITY + 1, start), "quantity above the cap")
    assertNull(PopopxBotOrderToken.parseToken(order.wireString().replace("&q=3&", "&q=10&")), "quantity 10 must be refused, not truncated")
    assertNull(PopopxBotOrderToken.parseToken(order.wireString().replace("kind=order", "kind=receipt")), "wrong kind")
    assertNull(PopopxBotOrderToken.parseToken(order.wireString().replace(order.nonce, "not-a-nonce")), "nonce must be lowercase hex")
    assertNull(PopopxBotOrderToken.parse(order.wireString().replace("btcpay", "example")), "host-only match")
  }

  // MARK: order request card

  @Test
  fun theOutboundOrderLineIsRecognisedAsAnOrderRequestCard() {
    val order = assertNotNull(PopopxBotOrderToken.make(PopopxBotSku.BADGE_QUARTERLY, 2, start))
    // Detection is the render gate: a line that detects as content is drawn as the card, never as raw text
    // (FramedItemView's commerceFirst). This is the sender's own copy; the bot never echoes the line.
    val detected = assertIs<PopopxCommerceContent.BotOrderRequest>(PopopxCommerceContent.detect(order.wireString()))
    // The card's display data: period name, quantity and the reference short code support can match.
    assertEquals(PopopxBotSku.BADGE_QUARTERLY, detected.order.sku)
    assertEquals(90, detected.order.sku.period?.days)
    assertEquals(2, detected.order.quantity)
    assertEquals(order.nonce.take(8).uppercase(), detected.order.shortReference)
    assertEquals(8, detected.order.shortReference.length)
    assertTrue(detected.order.shortReference.all { it in '0'..'9' || it in 'A'..'F' })

    // A credits order carries its pack size instead of a period.
    val credits = assertNotNull(PopopxBotOrderToken.make(PopopxBotSku.CREDITS_100, 3, start))
    val creditsDetected = assertIs<PopopxCommerceContent.BotOrderRequest>(PopopxCommerceContent.detect(credits.wireString()))
    assertEquals(PopopxBotSku.CREDITS_100, creditsDetected.order.sku)
    assertEquals(100, creditsDetected.order.sku.creditsAmount)

    // The same host carries the receipt; the kind decides which card, and neither branch is ever the raw text.
    val receipt = fixture.signedReceipt(PopopxBotOrderToken.mintNonce())
    assertIs<PopopxCommerceContent.BotReceipt>(PopopxCommerceContent.detect(receipt.wireString()))

    // A drifted order line is not a card: it stays plain text, and nothing pretends to know what it means.
    assertNull(PopopxCommerceContent.detect(order.wireString().replace("&q=2&", "&q=0&")), "quantity 0")
    assertNull(PopopxCommerceContent.detect(order.wireString().replace("kind=order", "kind=receipt")), "kind flip")
    assertNull(PopopxCommerceContent.detect("just chatting, no token here"))
  }

  // MARK: receipt token

  @Test
  fun aReceiptVerifiesOnlyAgainstItsOwnContent() {
    val receipt = fixture.signedReceipt(PopopxBotOrderToken.mintNonce())
    assertTrue(receipt.isIssuerSignatureValid)
    assertFalse(receipt.copy(quantity = 2).isIssuerSignatureValid)
    assertFalse(receipt.copy(txId = "tx-0002").isIssuerSignatureValid)
    assertFalse(receipt.copy(sku = PopopxBotSku.BADGE_ANNUAL).isIssuerSignatureValid)
    assertFalse(receipt.copy(issuedAtMs = start + 1).isIssuerSignatureValid)

    val tampered = PopopxBotReceiptToken.parse(receipt.wireString().replace("&q=1&", "&q=2&"))
    assertNotNull(tampered)
    assertNotEquals(receipt.quantity, tampered.quantity)
    assertFalse(tampered.isIssuerSignatureValid, "a field edited after signing must fail verification")
  }

  // MARK: official issuer trust

  @Test
  fun theOfficialIssuerKeyIsWhitelistedAndPassesTheVerifyContract() {
    val key = PopopxBotIssuerTrust.OFFICIAL_ISSUER_PUBLIC_KEY_BASE64URL
    // The shipped text must be the key the bot's keygen printed: a 65-byte x9.63 point, on the P-256 curve,
    // whose fingerprint is the quoted `5bd044af12db9ce1`. verify() cannot say these facts out loud — a
    // malformed key and a wrong signature both answer false — so the shape is asserted directly.
    val point = assertNotNull(base64UrlDecode(key), "the whitelist entry must be base64url")
    assertEquals(65, point.size, "x9.63 uncompressed point")
    assertEquals(0x04, point[0].toInt(), "uncompressed marker")
    assertTrue(isOnP256Curve(point), "the key must be a point on P-256")
    assertEquals("5bd044af12db9ce1", PopopxBotIssuerTrust.fingerprint(key), "the fingerprint keygen prints")
    assertEquals(PopopxBotIssuerTrust.OFFICIAL_ISSUER_FINGERPRINT, PopopxBotIssuerTrust.fingerprint(key))
    assertNull(PopopxBotIssuerTrust.fingerprint("not*base64"), "undecodable text has no fingerprint")

    // Whitelisted, and the token surfaces that as an identity signal — while the fixture's key is not listed.
    assertTrue(PopopxBotIssuerTrust.isTrustedIssuer(key))
    assertFalse(PopopxBotIssuerTrust.isTrustedIssuer(fixture.signature.localPublicKeyBase64URL()))
    val receipt = fixture.signedReceipt(PopopxBotOrderToken.mintNonce())
    assertFalse(receipt.isTrustedIssuer, "the fixture signer is not the official issuer")
    assertEquals(key, PopopxBotIssuerTrust.trustedIssuerPublicKeysBase64URL.first(), "official first")

    // Identity is never a validity shortcut: the official key carried over a foreign signature still fails the
    // gate, and that run is also the proof the verifier ACCEPTS the key material — the exact point goes through
    // the EC maths and answers false instead of being refused as malformed or throwing. A literal positive
    // needs one signature from the bot's private key, which never leaves the deployment; the positive control
    // of the same verify() call is the fixture roundtrip beside it.
    val forged = receipt.copy(issuerPublicKeyBase64URL = key)
    assertTrue(forged.isTrustedIssuer)
    assertFalse(forged.isIssuerSignatureValid, "carrying the official key does not make a foreign signature pass")
    assertTrue(receipt.isIssuerSignatureValid, "positive control: same verify() call, signature under its own key")
    assertFalse(fixture.signature.verify(receipt.signature, receipt.canonicalBytes(), key))
  }

  // MARK: activation

  @Test
  fun anOrderActivatesExactlyOnce() {
    val order = assertNotNull(orders.beginOrder(PopopxBotSku.BADGE_MONTHLY, 1, contactId = 7L))
    val receipt = fixture.signedReceipt(order.nonce)
    assertIs<PopopxBotReceiptState.Ready>(orders.receiptState(receipt, 7L))

    val first = assertIs<PopopxBotActivation.BadgeActivated>(orders.activate(receipt, 7L))
    assertEquals(start + 30 * DAY_MS, first.record.expiresAtMs)
    assertEquals(first.record.expiresAtMs, badge.record()?.expiresAtMs)

    assertIs<PopopxBotActivation.AlreadyActivated>(orders.activate(receipt, 7L))
    assertIs<PopopxBotReceiptState.AlreadyActivated>(orders.receiptState(receipt, 7L))
    // The badge did not move on the second attempt.
    assertEquals(start + 30 * DAY_MS, badge.record()?.expiresAtMs)
  }

  @Test
  fun aReceiptCannotActivateInAnotherChat() {
    val order = assertNotNull(orders.beginOrder(PopopxBotSku.BADGE_MONTHLY, 1, contactId = 7L))
    val receipt = fixture.signedReceipt(order.nonce)
    assertIs<PopopxBotReceiptState.WrongChat>(orders.receiptState(receipt, 8L))
    assertIs<PopopxBotActivation.WrongChat>(orders.activate(receipt, 8L))
    assertEquals(PopopxBadgePhase.Dormant, badge.phase())
  }

  @Test
  fun aReceiptForNoLocalOrderIsRefused() {
    val receipt = fixture.signedReceipt(PopopxBotOrderToken.mintNonce())
    assertIs<PopopxBotReceiptState.UnknownOrder>(orders.receiptState(receipt, 7L))
    assertIs<PopopxBotActivation.UnknownOrder>(orders.activate(receipt, 7L))
  }

  @Test
  fun aReceiptThatDisagreesWithTheOrderIsRefused() {
    val order = assertNotNull(orders.beginOrder(PopopxBotSku.CREDITS_100, 2, contactId = 7L))
    val receipt = fixture.signedReceipt(order.nonce, sku = PopopxBotSku.CREDITS_100, quantity = 1)
    assertIs<PopopxBotReceiptState.OrderMismatch>(orders.receiptState(receipt, 7L))
    assertIs<PopopxBotActivation.OrderMismatch>(orders.activate(receipt, 7L))
    assertEquals(0, credits.balance)
  }

  @Test
  fun aTamperedReceiptNeverReachesTheActivateButton() {
    val order = assertNotNull(orders.beginOrder(PopopxBotSku.BADGE_MONTHLY, 1, contactId = 7L))
    val wire = fixture.signedReceipt(order.nonce).wireString()
    val tampered = assertNotNull(PopopxBotReceiptToken.parse(wire.replace("&q=1&", "&q=2&")))
    assertIs<PopopxBotReceiptState.InvalidSignature>(orders.receiptState(tampered, 7L))
    assertIs<PopopxBotActivation.InvalidSignature>(orders.activate(tampered, 7L))
    assertEquals(PopopxBadgePhase.Dormant, badge.phase())
  }

  @Test
  fun aCreditsReceiptCreditsTheWalletExactlyOnce() {
    val order = assertNotNull(orders.beginOrder(PopopxBotSku.CREDITS_500, 2, contactId = 7L))
    val receipt = fixture.signedReceipt(order.nonce, sku = PopopxBotSku.CREDITS_500, quantity = 2)
    val credited = assertIs<PopopxBotActivation.CreditsCredited>(orders.activate(receipt, 7L))
    assertEquals(1_000, credited.creditedAmount)
    assertEquals(1_000, credited.balance)
    assertEquals(1_000, credits.balance)

    assertIs<PopopxBotActivation.AlreadyActivated>(orders.activate(receipt, 7L))
    assertEquals(1_000, credits.balance)
  }

  @Test
  fun buyingTimeStacksOnTheLaterOfNowAndTheRecord() {
    assertNotNull(badge.activateStoreSubscription(PopopxNodeBadgePeriod.ANNUAL, "receipt-store", start + 100 * DAY_MS))
    // A 90-day order placed while 100 days remain adds 90 days to the record, not 90 from today.
    val order = assertNotNull(orders.beginOrder(PopopxBotSku.BADGE_QUARTERLY, 1, contactId = 7L))
    val lit = assertIs<PopopxBotActivation.BadgeActivated>(
      orders.activate(fixture.signedReceipt(order.nonce, sku = PopopxBotSku.BADGE_QUARTERLY), 7L)
    )
    assertEquals(start + 190 * DAY_MS, lit.record.expiresAtMs)

    // Quantity multiplies the days: two annual passes add 730 days on top.
    val bulk = assertNotNull(orders.beginOrder(PopopxBotSku.BADGE_ANNUAL, 2, contactId = 7L))
    val litBulk = assertIs<PopopxBotActivation.BadgeActivated>(
      orders.activate(fixture.signedReceipt(bulk.nonce, sku = PopopxBotSku.BADGE_ANNUAL, quantity = 2), 7L)
    )
    assertEquals(start + 190 * DAY_MS + 730 * DAY_MS, litBulk.record.expiresAtMs)
  }

  @Test
  fun thePermanentTierLightsForItsDeclaredRunway() {
    val order = assertNotNull(orders.beginOrder(PopopxBotSku.BADGE_LIFETIME, 1, contactId = 7L))
    val lit = assertIs<PopopxBotActivation.BadgeActivated>(
      orders.activate(fixture.signedReceipt(order.nonce, sku = PopopxBotSku.BADGE_LIFETIME), 7L)
    )
    assertEquals(PopopxNodeBadgePeriod.LIFETIME, lit.record.period)
    assertEquals(start + PopopxNodeBadgePeriod.LIFETIME.days * DAY_MS, lit.record.expiresAtMs)
  }

  @Test
  fun thePermanentTierHasNoCreditPriceAndTheExchangeRefusesIt() {
    assertEquals(0, PopopxNodeBadgePeriod.LIFETIME.creditsCost)
    fixture.seed(10_000)
    assertFailsWith<PopopxBadgeCreditsError> {
      credits.exchangeCreditsForVoucher(PopopxNodeBadgePeriod.LIFETIME, 1, "lifetime exchange")
    }
    assertEquals(10_000, credits.balance)
  }

  @Test
  fun theLedgerRowKeepsTheOutcomeAcrossAFreshReader() {
    val order = assertNotNull(orders.beginOrder(PopopxBotSku.BADGE_MONTHLY, 1, contactId = 7L))
    val receipt = fixture.signedReceipt(order.nonce, txId = "tx-abc_123")
    assertIs<PopopxBotActivation.BadgeActivated>(orders.activate(receipt, 7L))
    // A fresh management instance over the same store is what "relaunch" means here.
    val reopened = PopopxBotOrders(
      store = fixture.store,
      badge = PopopxBadgeManager(fixture.defaults, fixture.store) { fixture.nowMs() },
      credits = fixture.reopened(),
      nowMs = { fixture.nowMs() },
    )
    val row = assertNotNull(reopened.order(order.nonce))
    assertNotNull(row.activatedAtMs)
    assertEquals(start, row.activatedAtMs)
    assertIs<PopopxBotReceiptState.AlreadyActivated>(reopened.receiptState(receipt, 7L))
  }
}

/**
 * Curve membership for a decoded x9.63 point — `verify()` collapses "key not on the curve" and "signature
 * wrong" into the same false, so the one fact that must be pinned about the shipped key is checked here.
 */
private fun isOnP256Curve(point: ByteArray): Boolean {
  if (point.size != 65 || point[0] != 0x04.toByte()) return false
  val p = BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16)
  val a = p.subtract(BigInteger.valueOf(3))
  val b = BigInteger("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16)
  val x = BigInteger(1, point.copyOfRange(1, 33))
  val y = BigInteger(1, point.copyOfRange(33, 65))
  if (x >= p || y >= p) return false
  return y.multiply(y).mod(p) == x.multiply(x).multiply(x).add(a.multiply(x)).add(b).mod(p)
}
