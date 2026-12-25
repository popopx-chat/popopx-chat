package chat.popopx.common.commerce

import androidx.compose.runtime.mutableStateOf
import chat.popopx.common.crypto.hexEncode
import chat.popopx.common.crypto.randomBytes
import kotlinx.serialization.Serializable

// The payment-bot channel: the SKUs the official `popopx-chat-BTCPay` bot sells, the two tokens of the purchase
// loop (the order request the app sends and the signed receipt the bot answers with), and the local order ledger
// that makes "one order, one activation" answerable without a server.
//
// ### Why the catalog is its own list, and what it still parses
// The bot sells two badge plans — 1 month (`1m`, $6.99) and 12 months (`12m`, $49.99) — and three compute-credit
// packs — 100 ($1.99), 500 ($8.99), and 2000 ($29.99). Their product ids are shared with the Play lane
// (`PopopxBilling.kt`) so one entitlement has one id across channels, and the credit fallbacks match iOS's
// `PopopxNodeBadgeSku.fallbackPriceText`. The retired quarterly and lifetime badge tiers keep their enum entries so
// orders and receipts placed before the trim still parse and activate, but they carry no fallback price and are not
// offered.
//
// ### The two tokens
// Both are `popopx://btcpay?…` queries and differ in `kind`:
//  - the ORDER request is minted by this app and carries `sku`, `q` (1..9) and `n`, the anonymous `order_nonce`
//    the brief calls "本地接收回执的匿名交易参考号". It is NOT signed: the bot has never seen this device's key,
//    and the order is a request, not money. What it must be is unguessable-per-order — the nonce is 16 random
//    bytes — and single-use on this device, which the order ledger enforces on the other side of the loop.
//  - the RECEIPT is minted by the bot and IS signed. Its public key travels in the token (`e`) and its signature
//    (`s`) covers `popopx|btcpay_receipt|n|sku|q|tx|t`, so altering the sku, the quantity, the tx reference or
//    the time is one failed verification. There is no trusted root to check the key against — the trust is the
//    tamper trail plus "the receipt only becomes actionable through the order it names", the same model the rest
//    of this module states in `PopopxCommerceSignature` ("do not add one"). The official online signer's key is
//    additionally listed in [PopopxBotIssuerTrust] so a card can mark it — an identity annotation, never a
//    validity shortcut: unlisted keys keep verifying the old way, which is what backward compatibility means here.
//
// ### What the anti-replay claim honestly covers
// The ledger binds a nonce to the chat it was ordered in and to a terminal "activated" state. Re-sending the same
// receipt in that chat finds `activatedAtMs != null` and is refused; forwarding it to another chat finds a
// nonce/chat mismatch and is refused; a receipt naming no order here is refused. What it cannot cover is the same
// receipt pasted into a second INSTALL that placed its own order with the same nonce — that is the bot's signed
// receipt and the bot's own accounting, not this device's book. Stated once here so no screen promises more.

/**
 * One sellable row of the bot channel. `fallbackPriceText` is the published USD price a screen prints before the
 * bot has quoted anything; null means the row is retired and has no local price, so any caller that still offers it
 * must show "the bot quotes on order" instead of a number nobody verified.
 */
enum class PopopxBotSku(
  val productId: String,
  val period: PopopxNodeBadgePeriod?,
  val creditsAmount: Int?,
  val fallbackPriceText: String?,
) {
  BADGE_MONTHLY("com.popopx.badge.node.monthly", PopopxNodeBadgePeriod.MONTHLY, null, "$6.99"),
  BADGE_QUARTERLY("com.popopx.badge.node.quarterly", PopopxNodeBadgePeriod.QUARTERLY, null, null),
  BADGE_ANNUAL("com.popopx.badge.node.annual", PopopxNodeBadgePeriod.ANNUAL, null, "$49.99"),
  BADGE_LIFETIME("com.popopx.badge.node.lifetime", PopopxNodeBadgePeriod.LIFETIME, null, null),
  CREDITS_100("com.popopx.credits.100", null, 100, "$1.99"),
  CREDITS_500("com.popopx.credits.500", null, 500, "$8.99"),
  CREDITS_2000("com.popopx.credits.2000", null, 2_000, "$29.99"),
  ;

  val isBadge: Boolean get() = period != null
  val isCredits: Boolean get() = creditsAmount != null

  /** The plan code the bot writes into `POPOPX_ORDER_CARD`: offered tiers use `1m`/`12m`, legacy ids stay raw. */
  val planCode: String
    get() = when (this) {
      BADGE_MONTHLY -> "1m"
      BADGE_ANNUAL -> "12m"
      else -> productId
    }

  companion object {
    /** One order buys at most this many units; the wire form refuses more rather than capping it. */
    const val MAXIMUM_ORDER_QUANTITY = 9

    fun fromProductId(productId: String): PopopxBotSku? = entries.firstOrNull { it.productId == productId }

    /**
     * The paywall offers exactly the two plans the BTCPay bot sells: 1 month (`1m`, 30 days) and 12 months
     * (`12m`, 365 days). Retired tiers keep their enum entries and invoice names so old orders still parse and
     * activate, but they are no longer offered.
     */
    val badgeTiers: List<PopopxBotSku> = listOf(BADGE_MONTHLY, BADGE_ANNUAL)

    /**
     * The three credit packs the bot sells. Offer order, face values, and published USD fallback prices match iOS's
     * `PopopxCreditPack.packs` (`$1.99`, `$8.99`, `$29.99`); an offered row never falls through to the quote-only copy.
     */
    val creditPacks: List<PopopxBotSku> = entries.filter { it.isCredits }
  }
}

/**
 * One order this device placed, keyed by its nonce. `activatedAtMs == null` is the only "open" state; everything
 * after activation is evidence (when, which tx digest), not a second status machine.
 */
@Serializable
data class PopopxBotOrder(
  val nonce: String,
  val skuId: String,
  val quantity: Int,
  val contactId: Long,
  val createdAtMs: Long,
  val activatedAtMs: Long? = null,
  val txDigest: String? = null,
  /** The BTCPay invoice number the bot answered this order with; null until that prose reply is matched. */
  val invoiceId: String? = null,
) {
  val sku: PopopxBotSku? get() = PopopxBotSku.fromProductId(skuId)
}

/**
 * The order request (`kind=order`). Fields: `v` the wire version, `sku` the product id, `q` the quantity, `n` the
 * order nonce, `t` when it was minted. Parsed with the module's usual criteria: last token first, host-only match,
 * first occurrence of a field wins, every cap refuses rather than truncates.
 */
data class PopopxBotOrderToken(
  val nonce: String,
  val sku: PopopxBotSku,
  val quantity: Int,
  val createdAtMs: Long,
) {
  fun wireString(): String =
    "$SCHEME://$HOST?kind=$KIND&v=$VERSION&sku=${sku.productId}&q=$quantity&n=$nonce&t=$createdAtMs"

  /** The short code the order-request card prints: the nonce's leading 8 hex digits, uppercased for display. */
  val shortReference: String get() = nonce.take(8).uppercase()

  companion object {
    const val SCHEME = "popopx"
    const val HOST = "btcpay"
    const val KIND = "order"
    const val VERSION = "1"

    /** 16 random bytes printed as 32 lowercase hex characters. */
    fun mintNonce(): String = hexEncode(randomBytes(16))

    fun make(sku: PopopxBotSku, quantity: Int, createdAtMs: Long, nonce: String = mintNonce()): PopopxBotOrderToken? {
      if (quantity < 1 || quantity > PopopxBotSku.MAXIMUM_ORDER_QUANTITY) return null
      if (!isValidNonce(nonce)) return null
      return PopopxBotOrderToken(nonce, sku, quantity, createdAtMs)
    }

    fun parse(text: String): PopopxBotOrderToken? {
      val tokens = text.commerceTokens()
      for (index in tokens.indices.reversed()) {
        parseToken(tokens[index])?.let { return it }
      }
      return null
    }

    fun parseToken(token: String): PopopxBotOrderToken? {
      val fields = commerceTokenFields(token, SCHEME, HOST) ?: return null
      if (fields["kind"] != KIND) return null
      if (fields["v"] != VERSION) return null
      val nonce = fields["n"] ?: return null
      if (!isValidNonce(nonce)) return null
      val sku = fields["sku"]?.let(PopopxBotSku::fromProductId) ?: return null
      val rawQuantity = commerceDigits(fields["q"] ?: return null, 1) ?: return null
      if (rawQuantity < 1 || rawQuantity > PopopxBotSku.MAXIMUM_ORDER_QUANTITY) return null
      val createdAtMs = commerceDigits(fields["t"] ?: return null, PopopxCommerceLimits.MAXIMUM_TIME_DIGITS) ?: return null
      return PopopxBotOrderToken(nonce, sku, rawQuantity.toInt(), createdAtMs)
    }

    internal fun isValidNonce(nonce: String): Boolean =
      nonce.length in 16..PopopxCommerceLimits.MAXIMUM_VOUCHER_ID_CHARACTERS &&
        nonce.all { it in '0'..'9' || it in 'a'..'f' }
  }
}

/**
 * The bot's signed payment receipt (`kind=receipt`), the one artifact in this flow that carries money.
 *
 * The canonical bytes are stated once, in [canonicalBytes]; [isIssuerSignatureValid] verifies against the key the
 * token carries, and that is the ONLY gate that matters before the activation button may appear.
 */
data class PopopxBotReceiptToken(
  val nonce: String,
  val sku: PopopxBotSku,
  val quantity: Int,
  val txId: String,
  val issuedAtMs: Long,
  val issuerPublicKeyBase64URL: String,
  val signature: String,
) {
  fun canonicalBytes(): ByteArray =
    PopopxCommerceSignature.canonical(
      CANONICAL_KIND,
      listOf(nonce, sku.productId, quantity.toString(), txId, issuedAtMs.toString()),
    )

  /** The tamper trail: verified against the carried key, exactly the "origin, not an identity chain" model of the module. */
  val isIssuerSignatureValid: Boolean
    get() = PopopxCommerceSignature.shared.verify(signature, canonicalBytes(), issuerPublicKeyBase64URL)

  /**
   * Whether the carried key is the official online signer's, per [PopopxBotIssuerTrust]. Identity, not validity:
   * the gate stays [isIssuerSignatureValid], so a receipt carrying this key with a foreign signature still fails
   * and receipts carrying unlisted keys still verify.
   */
  val isTrustedIssuer: Boolean
    get() = PopopxBotIssuerTrust.isTrustedIssuer(issuerPublicKeyBase64URL)

  /** The 16-hex fingerprint of the carried key (what the bot's `keygen` prints), or null when it is not base64url. */
  val issuerFingerprint: String?
    get() = PopopxBotIssuerTrust.fingerprint(issuerPublicKeyBase64URL)

  fun wireString(): String =
    "$SCHEME://$HOST?kind=$KIND&v=$VERSION&n=$nonce&sku=${sku.productId}&q=$quantity&tx=$txId&t=$issuedAtMs&e=$issuerPublicKeyBase64URL&s=$signature"

  companion object {
    const val SCHEME = PopopxBotOrderToken.SCHEME
    const val HOST = PopopxBotOrderToken.HOST
    const val KIND = "receipt"
    const val VERSION = "1"
    const val CANONICAL_KIND = "btcpay_receipt"

    /** A tx reference is a chain/bot id, never free text; the character set keeps it splittable on `&`. */
    const val MAXIMUM_TX_ID_CHARACTERS = 80

    fun parse(text: String): PopopxBotReceiptToken? {
      val tokens = text.commerceTokens()
      for (index in tokens.indices.reversed()) {
        parseToken(tokens[index])?.let { return it }
      }
      return null
    }

    fun parseToken(token: String): PopopxBotReceiptToken? {
      val fields = commerceTokenFields(token, SCHEME, HOST) ?: return null
      if (fields["kind"] != KIND) return null
      if (fields["v"] != VERSION) return null
      val nonce = fields["n"] ?: return null
      if (!PopopxBotOrderToken.isValidNonce(nonce)) return null
      val sku = fields["sku"]?.let(PopopxBotSku::fromProductId) ?: return null
      val rawQuantity = commerceDigits(fields["q"] ?: return null, 1) ?: return null
      if (rawQuantity < 1 || rawQuantity > PopopxBotSku.MAXIMUM_ORDER_QUANTITY) return null
      val txId = fields["tx"] ?: return null
      if (txId.isEmpty() || txId.length > MAXIMUM_TX_ID_CHARACTERS) return null
      if (!txId.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return null
      val issuedAtMs = commerceDigits(fields["t"] ?: return null, PopopxCommerceLimits.MAXIMUM_TIME_DIGITS) ?: return null
      val publicKey = fields["e"] ?: return null
      if (publicKey.isEmpty() || publicKey.commerceLength() > PopopxCommerceLimits.MAXIMUM_PUBLIC_KEY_CHARACTERS) return null
      val signature = fields["s"] ?: return null
      if (signature.isEmpty() || signature.commerceLength() > PopopxCommerceLimits.MAXIMUM_SIGNATURE_CHARACTERS) return null
      return PopopxBotReceiptToken(nonce, sku, rawQuantity.toInt(), txId, issuedAtMs, publicKey, signature)
    }
  }
}

/** The settled answer of one activation attempt. */
sealed class PopopxBotActivation {
  data class BadgeActivated(val record: PopopxBadgeRecord) : PopopxBotActivation()
  data class CreditsCredited(val balance: Int, val creditedAmount: Int) : PopopxBotActivation()
  data object AlreadyActivated : PopopxBotActivation()
  data object InvalidSignature : PopopxBotActivation()
  data object UnknownOrder : PopopxBotActivation()
  data object WrongChat : PopopxBotActivation()
  data object OrderMismatch : PopopxBotActivation()
  data class Failed(val error: PopopxBadgeCreditsError) : PopopxBotActivation()
}

/** What one inbound direct-chat message did to the order ledger. */
sealed class PopopxBotInboxOutcome {
  data object Ignored : PopopxBotInboxOutcome()

  /** Carried the invoice or receipt marker but failed parsing/verification; surfaces nothing, activates nothing. */
  data object Malformed : PopopxBotInboxOutcome()
  data class InvoiceBound(val order: PopopxBotOrder) : PopopxBotInboxOutcome()
  data object InvoiceUnmatched : PopopxBotInboxOutcome()
  data class ReceiptSettled(val result: PopopxBotActivation) : PopopxBotInboxOutcome()
}

/** What the receipt bubble may offer right now; the button exists only for [Ready]. */
sealed class PopopxBotReceiptState {
  data object InvalidSignature : PopopxBotReceiptState()
  data object UnknownOrder : PopopxBotReceiptState()
  data object WrongChat : PopopxBotReceiptState()
  data object OrderMismatch : PopopxBotReceiptState()
  data class AlreadyActivated(val activatedAtMs: Long) : PopopxBotReceiptState()
  data class Ready(val order: PopopxBotOrder) : PopopxBotReceiptState()
}

/**
 * The order ledger and the one activation path. Everything money-moving lives here and nowhere in a view: the
 * bubble asks [receiptState] what it may show, and the tap calls [activate]; both read the persisted rows, so a
 * restart cannot turn "activated" back into "open".
 */
class PopopxBotOrders(
  private val store: PopopxCommerceStore = PopopxCommerceStore(),
  private val badge: PopopxBadgeManager = PopopxBadgeManager.shared,
  private val credits: PopopxCreditsManager = PopopxCreditsManager.shared,
  private val nowMs: () -> Long = { commerceNowMs() },
) {
  // Compose observability: the receipt bubble re-reads receiptState whenever a row is written, so a second card
  // of the same order flips to "activated" the moment the first one lands.
  private val revision = mutableStateOf(0)

  @Synchronized
  fun orders(): List<PopopxBotOrder> {
    revision.value
    return store.readList(PopopxBotOrder.serializer(), PopopxCommerceKeys.BTCPAY_ORDERS)
  }

  @Synchronized
  fun order(nonce: String): PopopxBotOrder? {
    revision.value
    return readOrder(nonce)
  }

  private fun readOrder(nonce: String): PopopxBotOrder? =
    store.readList(PopopxBotOrder.serializer(), PopopxCommerceKeys.BTCPAY_ORDERS).firstOrNull { it.nonce == nonce }

  /**
   * Records a new open order for the given chat. Null means the row could not be written, and the caller must not
   * send an order the device cannot later activate.
   */
  @Synchronized
  fun beginOrder(sku: PopopxBotSku, quantity: Int, contactId: Long, now: Long = nowMs()): PopopxBotOrder? {
    if (quantity < 1 || quantity > PopopxBotSku.MAXIMUM_ORDER_QUANTITY) return null
    val order = PopopxBotOrder(PopopxBotOrderToken.mintNonce(), sku.productId, quantity, contactId, now)
    val rows = store.readList(PopopxBotOrder.serializer(), PopopxCommerceKeys.BTCPAY_ORDERS).toMutableList()
    rows.add(order)
    while (rows.size > MAXIMUM_ORDERS) rows.removeAt(0)
    if (!store.writeList(PopopxBotOrder.serializer(), PopopxCommerceKeys.BTCPAY_ORDERS, rows)) return null
    revision.value++
    return order
  }

  /** What the bubble may offer, after verification and the ledger cross-check. Reads the revision cell so it recomposes. */
  @Synchronized
  fun receiptState(receipt: PopopxBotReceiptToken, chatId: Long?): PopopxBotReceiptState {
    revision.value
    if (!receipt.isIssuerSignatureValid) return PopopxBotReceiptState.InvalidSignature
    val order = readOrder(receipt.nonce) ?: return PopopxBotReceiptState.UnknownOrder
    if (chatId == null || order.contactId != chatId) return PopopxBotReceiptState.WrongChat
    if (order.skuId != receipt.sku.productId || order.quantity != receipt.quantity) return PopopxBotReceiptState.OrderMismatch
    if (order.activatedAtMs != null) return PopopxBotReceiptState.AlreadyActivated(order.activatedAtMs)
    return PopopxBotReceiptState.Ready(order)
  }

  /**
   * The one activation path. Gate order: signature → order exists → right chat → same sku and quantity → still open
   * → entitlement → mark. The mark is written AFTER the entitlement, the same money-first ordering the credits
   * ledger states; a crash in between leaves the order open, and the retry is harmless because the badge digest
   * and the credits replay key are both derived from the nonce.
   */
  @Synchronized
  fun activate(
    receipt: PopopxBotReceiptToken,
    contactId: Long,
    creditsNote: String = PopopxCreditsCopy.storePurchaseReceived,
    now: Long = nowMs(),
  ): PopopxBotActivation {
    if (!receipt.isIssuerSignatureValid) return PopopxBotActivation.InvalidSignature
    val order = readOrder(receipt.nonce) ?: return PopopxBotActivation.UnknownOrder
    if (order.contactId != contactId) return PopopxBotActivation.WrongChat
    if (order.skuId != receipt.sku.productId || order.quantity != receipt.quantity) return PopopxBotActivation.OrderMismatch
    if (order.activatedAtMs != null) return PopopxBotActivation.AlreadyActivated

    val digest = PopopxCommerceSignature.shortDigest("btcpay.${order.nonce}")
    val result = try {
      when {
        receipt.sku.isBadge -> {
          val period = receipt.sku.period ?: return PopopxBotActivation.OrderMismatch
          val expiry = maxOf(now, badge.record()?.expiresAtMs ?: 0L) +
            period.days * receipt.quantity * PopopxCommerceLimits.DAY_MILLIS
          PopopxBotActivation.BadgeActivated(
            badge.activate(period, PopopxBadgeSource.STORE_PASS, expiry, digest, now = now)
          )
        }
        receipt.sku.isCredits -> {
          val amount = (receipt.sku.creditsAmount ?: return PopopxBotActivation.OrderMismatch) * receipt.quantity
          PopopxBotActivation.CreditsCredited(
            credits.creditStorePurchase(amount, "btcpay.${order.nonce}", creditsNote), amount
          )
        }
        else -> return PopopxBotActivation.OrderMismatch
      }
    } catch (e: PopopxBadgeCreditsError) {
      return PopopxBotActivation.Failed(e)
    }

    markActivated(order, PopopxCommerceSignature.shortDigest(receipt.txId), now)
    return result
  }

  private fun markActivated(order: PopopxBotOrder, txDigest: String, now: Long) {
    val rows = store.readList(PopopxBotOrder.serializer(), PopopxCommerceKeys.BTCPAY_ORDERS).toMutableList()
    val index = rows.indexOfFirst { it.nonce == order.nonce }
    if (index < 0) return
    rows[index] = rows[index].copy(activatedAtMs = now, txDigest = txDigest)
    store.writeList(PopopxBotOrder.serializer(), PopopxCommerceKeys.BTCPAY_ORDERS, rows)
    revision.value++
  }

  @Synchronized
  fun orderForInvoice(invoiceId: String): PopopxBotOrder? {
    revision.value
    return store.readList(PopopxBotOrder.serializer(), PopopxCommerceKeys.BTCPAY_ORDERS)
      .firstOrNull { it.invoiceId == invoiceId }
  }

  /**
   * Binds the bot's prose invoice to the ledger row that asked for it. The prose is unsigned, so the binding is
   * conservative: same chat, same sku and quantity, still unbound, created inside the window, oldest first (the
   * bot answers orders in order). Re-binding the same invoice is a no-op — the first binding wins, so replaying
   * the message can never move an invoice to another row.
   */
  @Synchronized
  fun bindInvoice(invoice: PopopxBotInvoice, contactId: Long, now: Long = nowMs()): PopopxBotOrder? {
    val rows = store.readList(PopopxBotOrder.serializer(), PopopxCommerceKeys.BTCPAY_ORDERS)
    val existing = rows.firstOrNull { it.invoiceId == invoice.invoiceId }
    if (existing != null) return existing.takeIf { it.contactId == contactId }
    val index = rows.indexOfFirst {
      it.contactId == contactId &&
        it.invoiceId == null &&
        it.skuId == invoice.sku.productId &&
        it.quantity == invoice.quantity &&
        it.createdAtMs <= now &&
        now - it.createdAtMs <= INVOICE_BINDING_WINDOW_MS
    }
    if (index < 0) return null
    val updated = rows.toMutableList()
    updated[index] = updated[index].copy(invoiceId = invoice.invoiceId)
    if (!store.writeList(PopopxBotOrder.serializer(), PopopxCommerceKeys.BTCPAY_ORDERS, updated)) return null
    revision.value++
    return updated[index]
  }

  /**
   * The inbound seam (ruling C): a cheap marker pre-check on every direct-chat message, then either the invoice
   * parser + binding or the signed-receipt gate + activation. Runs from the message loop, so an invoice card
   * exists before it is rendered and a receipt activates while the chat — or the payment sheet — is open.
   */
  @Synchronized
  fun observeIncoming(text: String, contactId: Long): PopopxBotInboxOutcome {
    if (text.startsWith(PopopxBotInvoice.PREFIX)) {
      val invoice = PopopxBotInvoice.parse(text) ?: return PopopxBotInboxOutcome.Malformed
      val order = bindInvoice(invoice, contactId) ?: return PopopxBotInboxOutcome.InvoiceUnmatched
      return PopopxBotInboxOutcome.InvoiceBound(order)
    }
    if (text.contains(RECEIPT_MARKER)) {
      val receipt = PopopxBotReceiptToken.parse(text) ?: return PopopxBotInboxOutcome.Malformed
      return PopopxBotInboxOutcome.ReceiptSettled(activate(receipt, contactId))
    }
    return PopopxBotInboxOutcome.Ignored
  }

  companion object {
    /** Bound on the ledger rows; the oldest go first, and an open order aged out simply stops activating. */
    const val MAXIMUM_ORDERS = 200

    /** An invoice answers an order the bot just received; anything older than this is not that answer. */
    const val INVOICE_BINDING_WINDOW_MS: Long = 7L * 24 * 60 * 60 * 1000

    private const val RECEIPT_MARKER = "popopx://btcpay?kind=receipt"

    val shared: PopopxBotOrders = PopopxBotOrders()
  }
}
