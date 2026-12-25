package chat.popopx.common.commerce

// The POPOPX Channels v2 receipt — the creator's Mac Node verifies it offline to hand out channel
// decryption keys, so its bytes are a cross-end contract, not a local format.
//
// Locked to the BTCPay bot's finalized spec (popopx-chat-BTCPay PR #4 head `2b7181a8`,
// `bot/src/commerce/receipt.ts` / `channel.ts` / `sku.ts` / `orders.ts`):
//
//   canonical (UTF-8): popopx|btcpay_channel_receipt|<nonce>|<sku>|<quantity>|<txId>|<issuedAtMs>|<channelId>|<videoId or empty>|<expiresAtMs>
//   wire:              popopx://btcpay?kind=receipt&v=2&n=…&sku=…&q=…&tx=…&t=…&ch=…[&vid=…]&x=…&e=…&s=…
//
// The signature is ECDSA P-256 / SHA-256, DER, unpadded base64url, and `e` is the x9.63 uncompressed
// point — the SAME key shape the v1 badge receipts use, never Ed25519 (the bot's signer refuses any
// non-P-256 key outright; the ruling of 2026-12-14 adopted the measured spec).
//
// `x` (expiresAtMs) is the membership expiry `issuedAtMs + days × quantity × 86_400_000`, or 0 for a
// tip, which grants no term. `vid` is omitted from the wire for a channel-level tip and is the empty
// string in the canonical bytes. The v1 contract (`PopopxBotReceiptToken`) stays byte-identical and
// does not learn the channel SKUs, so a v2 token can never verify through the v1 lane.

/**
 * The four POPOPX Channels SKUs a v2 receipt may name (`sku.ts`, kind `channel` | `tip`). This list is
 * deliberately separate from [PopopxBotSku]: the badge/credit catalog is the v1 lane, and mixing the
 * two would let a v1 receipt name a channel SKU it can never activate.
 */
enum class PopopxChannelSku(
  val productId: String,
  /** Calendar days one unit adds; null for the custom-amount tip, which grants no term. */
  val days: Int?,
  /** The bot's published fallback price text; null means the bot quotes on order (the tip). */
  val fallbackPriceText: String?,
) {
  SUB_MONTHLY("com.popopx.channel.sub.monthly", 30, "$9.99"),
  SUB_QUARTERLY("com.popopx.channel.sub.quarterly", 90, "$24.99"),
  SUB_ANNUAL("com.popopx.channel.sub.annual", 365, "$79.99"),
  TIP("com.popopx.channel.tip", null, null),
  ;

  val isTip: Boolean get() = days == null

  companion object {
    fun fromProductId(productId: String): PopopxChannelSku? = entries.firstOrNull { it.productId == productId }

    /**
     * The signed expiry the bot writes for a subscription (`orders.ts` `channelReceiptExpiry`):
     * issue time + days × quantity × one day. Quantity scales the term, so a 3× monthly receipt is 90
     * days — the receipt covers what was paid for, and this helper is the same arithmetic the tests pin.
     */
    fun subscriptionExpiryMs(days: Int, quantity: Int, issuedAtMs: Long): Long =
      issuedAtMs + days.toLong() * quantity * PopopxCommerceLimits.DAY_MILLIS
  }
}

/**
 * The channel-target fields a POPOPX Channels order token adds to the v1 `kind=order` shape
 * (`order-token.ts`): `channel_id` (required for channel SKUs and tips), optional `video_id`, and
 * `amount_usd` for the custom tip amount — a positive decimal string with at most 8 fractional digits,
 * quoted by the order, never by the catalog.
 */
data class PopopxChannelOrderTarget(
  val channelId: String,
  val videoId: String? = null,
  val amountUsd: String? = null,
) {
  val isValid: Boolean
    get() = PopopxChannelOrderFields.isValidChannelId(channelId) &&
      (videoId == null || PopopxChannelOrderFields.isValidVideoId(videoId)) &&
      (amountUsd == null || PopopxChannelOrderFields.isValidUsdAmount(amountUsd))

  /**
   * The query fragment an order token appends after its `t` field, in the bot's field order;
   * null when any present field is not something the bot would accept (refuse, never truncate).
   */
  fun queryFragment(): String? {
    if (!isValid) return null
    return buildString {
      append("&channel_id=").append(channelId)
      videoId?.let { append("&video_id=").append(it) }
      amountUsd?.let { append("&amount_usd=").append(it) }
    }
  }

  companion object {
    /** Reads the three fields out of an order token's field map; null when absent OR invalid — the same answer a refusal gets. */
    fun fromFields(fields: Map<String, String>): PopopxChannelOrderTarget? {
      val channelId = fields["channel_id"] ?: return null
      val target = PopopxChannelOrderTarget(channelId, fields["video_id"], fields["amount_usd"])
      return if (target.isValid) target else null
    }
  }
}

/** The validators `channel.ts` and `amounts.ts` publish for the channel-order fields. */
object PopopxChannelOrderFields {
  const val MAXIMUM_TARGET_ID_CHARACTERS = 64
  const val MAXIMUM_USD_DECIMALS = 8

  fun isValidChannelId(id: String): Boolean = isValidTargetId(id)

  fun isValidVideoId(id: String): Boolean = isValidTargetId(id)

  /** `[A-Za-z0-9_-]{1,64}`: an id that cannot inject a `|` into the signed string or an `&` into the wire. */
  private fun isValidTargetId(id: String): Boolean =
    id.length in 1..MAXIMUM_TARGET_ID_CHARACTERS && id.all(::isTargetCharacter)

  private fun isTargetCharacter(character: Char): Boolean =
    character in 'A'..'Z' || character in 'a'..'z' || character in '0'..'9' || character == '-' || character == '_'

  /** `amounts.ts` `validateDecimalAmount`: `^\d+(\.\d+)?$`, ≤8 fractional digits, at least one non-zero digit. */
  fun isValidUsdAmount(raw: String): Boolean {
    if (raw.isEmpty()) return false
    val dot = raw.indexOf('.')
    val whole = if (dot < 0) raw else raw.substring(0, dot)
    val fraction = if (dot < 0) "" else raw.substring(dot + 1)
    if (whole.isEmpty() || !whole.all { it in '0'..'9' }) return false
    if (dot >= 0 && (fraction.isEmpty() || fraction.length > MAXIMUM_USD_DECIMALS || !fraction.all { it in '0'..'9' })) return false
    return (whole + fraction).any { it in '1'..'9' }
  }
}

/**
 * The bot's signed v2 channel receipt (`kind=receipt&v=2`), the artifact the Mac Node verifies before
 * issuing channel keys. Built and checked with the same criteria as the rest of the commerce wire:
 * last token first, host-only match, first occurrence of a field wins, every cap refuses.
 */
data class PopopxBotChannelReceiptToken(
  val nonce: String,
  val sku: PopopxChannelSku,
  val quantity: Int,
  val txId: String,
  val issuedAtMs: Long,
  val channelId: String,
  /** The tipped video; null for subscriptions and channel-level tips (wire omits `vid`, canonical writes ""). */
  val videoId: String?,
  /** Membership expiry, or 0 for a tip. */
  val expiresAtMs: Long,
  val issuerPublicKeyBase64URL: String,
  val signature: String,
) {
  fun canonicalBytes(): ByteArray = PopopxCommerceSignature.canonical(
    CANONICAL_KIND,
    listOf(nonce, sku.productId, quantity.toString(), txId, issuedAtMs.toString(), channelId, videoId ?: "", expiresAtMs.toString()),
  )

  /** The tamper trail: verified against the carried key — the same "origin, not an identity chain" model as v1. */
  val isIssuerSignatureValid: Boolean
    get() = PopopxCommerceSignature.shared.verify(signature, canonicalBytes(), issuerPublicKeyBase64URL)

  /** Whether the carried key is the official online signer's — identity annotation, never a validity shortcut. */
  val isTrustedIssuer: Boolean
    get() = PopopxBotIssuerTrust.isTrustedIssuer(issuerPublicKeyBase64URL)

  val issuerFingerprint: String?
    get() = PopopxBotIssuerTrust.fingerprint(issuerPublicKeyBase64URL)

  fun wireString(): String = buildString {
    append("$SCHEME://$HOST?kind=$KIND&v=$VERSION&n=$nonce&sku=${sku.productId}&q=$quantity&tx=$txId&t=$issuedAtMs&ch=$channelId")
    videoId?.let { append("&vid=").append(it) }
    append("&x=$expiresAtMs&e=$issuerPublicKeyBase64URL&s=$signature")
  }

  companion object {
    const val SCHEME = PopopxBotOrderToken.SCHEME
    const val HOST = PopopxBotOrderToken.HOST
    const val KIND = "receipt"
    const val VERSION = "2"
    const val CANONICAL_KIND = "btcpay_channel_receipt"

    /** The bot's cap on a tx reference (`receipt.ts` `MAXIMUM_TX_ID_CHARACTERS`). */
    const val MAXIMUM_TX_ID_CHARACTERS = 80

    fun parse(text: String): PopopxBotChannelReceiptToken? {
      val tokens = text.commerceTokens()
      for (index in tokens.indices.reversed()) {
        parseToken(tokens[index])?.let { return it }
      }
      return null
    }

    fun parseToken(token: String): PopopxBotChannelReceiptToken? {
      val fields = commerceTokenFields(token, SCHEME, HOST) ?: return null
      if (fields["kind"] != KIND) return null
      if (fields["v"] != VERSION) return null
      val nonce = fields["n"] ?: return null
      if (!PopopxBotOrderToken.isValidNonce(nonce)) return null
      val sku = fields["sku"]?.let(PopopxChannelSku::fromProductId) ?: return null
      val rawQuantity = commerceDigits(fields["q"] ?: return null, 1) ?: return null
      if (rawQuantity < 1 || rawQuantity > PopopxBotSku.MAXIMUM_ORDER_QUANTITY) return null
      val txId = fields["tx"] ?: return null
      if (txId.isEmpty() || txId.length > MAXIMUM_TX_ID_CHARACTERS) return null
      if (!txId.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }) return null
      val issuedAtMs = commerceDigits(fields["t"] ?: return null, PopopxCommerceLimits.MAXIMUM_TIME_DIGITS) ?: return null
      val channelId = fields["ch"] ?: return null
      if (!PopopxChannelOrderFields.isValidChannelId(channelId)) return null
      // The bot omits `vid` when there is none; a present-but-empty parameter is not a shape it writes.
      val videoId = fields["vid"]
      if (videoId != null && !PopopxChannelOrderFields.isValidVideoId(videoId)) return null
      val expiresAtMs = commerceDigits(fields["x"] ?: return null, PopopxCommerceLimits.MAXIMUM_TIME_DIGITS) ?: return null
      // The bot's verifier: an expiry is either "no term" (0) or strictly after the issue time.
      if (expiresAtMs != 0L && expiresAtMs <= issuedAtMs) return null
      // The order service's invariants: a tip is one unit with no term; a subscription always carries one.
      if (sku.isTip) {
        if (rawQuantity != 1L || expiresAtMs != 0L) return null
      } else if (expiresAtMs == 0L) {
        return null
      }
      val publicKey = fields["e"] ?: return null
      if (publicKey.isEmpty() || publicKey.commerceLength() > PopopxCommerceLimits.MAXIMUM_PUBLIC_KEY_CHARACTERS) return null
      val signature = fields["s"] ?: return null
      if (signature.isEmpty() || signature.commerceLength() > PopopxCommerceLimits.MAXIMUM_SIGNATURE_CHARACTERS) return null
      return PopopxBotChannelReceiptToken(
        nonce,
        sku,
        rawQuantity.toInt(),
        txId,
        issuedAtMs,
        channelId,
        videoId,
        expiresAtMs,
        publicKey,
        signature,
      )
    }
  }
}
