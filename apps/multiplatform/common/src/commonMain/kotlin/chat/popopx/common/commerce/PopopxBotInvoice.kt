package chat.popopx.common.commerce

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// The structured order card the payment bot sends right after it receives an order request.
//
// The bot (popopx-chat-BTCPay, `bot/src/commerce/orders.ts buildPaymentInstructions`) emits a deterministic prose
// template rather than a signed token: the invoice number and the payment links live in BTCPay, and the only
// cryptographic artifact in the loop is the receipt. So this parser is the client half of ruling A: anchor on the
// exact header, walk the exact line order, refuse the whole card on any drift (a half-understood money card is
// worse than none), and treat the text as display plus deep-link material only — nothing here can activate anything.
//
// The bot prints the `×` multiplication sign (U+00D7) in the item line and an em dash (U+2014) in every display
// name; both are matched exactly, which is what makes template drift a refusal instead of a misread.

/**
 * One `label: uri` line of the bot's `Payment links:` block, kept only for the two schemes the payment sheet can
 * actually drive. [scheme] is lowercased for dispatch; [uri] keeps the original spelling.
 */
data class PopopxBotInvoiceLink(
  val label: String,
  val scheme: String,
  val uri: String,
) {
  /** What a one-tap copy should put on the clipboard: the bare bolt11 invoice, or the address without its BIP21 query. */
  fun copyText(): String {
    val separator = uri.indexOf(':')
    val body = if (separator in 0 until uri.lastIndex) uri.substring(separator + 1) else uri
    return if (scheme == PopopxBotInvoice.SCHEME_BITCOIN) body.substringBefore('?') else body
  }
}

/**
 * One SHKeeper channel carried by the structured `POPOPX_ORDER_CARD` block. Every field was validated by
 * [PopopxBotInvoice.parse]; the sheet renders these bytes verbatim and never re-quotes anything.
 */
data class PopopxBotPaymentChannel(
  val asset: String,
  val network: String,
  val address: String,
  val cryptoAmount: String,
  val qrUri: String,
) {
  /** Matches the bot's `channelLinkLabel`: `USDT-TRC20`, or the bare asset when network equals the asset. */
  val label: String
    get() = if (network.isEmpty() || network == asset) asset else "$asset-$network"

  /** The clipboard round-trip is the receiving address only; the URI stays for the QR plate and wallet jump. */
  fun copyText(): String = address
}

enum class PopopxBotPayMethod { LIGHTNING, ONCHAIN }

/**
 * A fully validated order card. Constructible only through [PopopxBotInvoice.parse], so holding one means every
 * field already passed its check.
 */
data class PopopxBotInvoice(
  val invoiceId: String,
  val sku: PopopxBotSku,
  val quantity: Int,
  val amountText: String,
  val currency: String,
  val expiresAtMs: Long?,
  val checkoutUrl: String,
  val links: List<PopopxBotInvoiceLink>,
  val paymentChannels: List<PopopxBotPaymentChannel> = emptyList(),
) {
  val lightningLink: PopopxBotInvoiceLink? get() = links.firstOrNull { it.scheme == SCHEME_LIGHTNING }
  val onChainLink: PopopxBotInvoiceLink? get() = links.firstOrNull { it.scheme == SCHEME_BITCOIN }

  /** Lightning first: it settles in seconds, and a sheet that opens on it needs no manual tab switch. */
  val methods: List<PopopxBotPayMethod>
    get() = buildList {
      if (lightningLink != null) add(PopopxBotPayMethod.LIGHTNING)
      if (onChainLink != null) add(PopopxBotPayMethod.ONCHAIN)
    }

  fun linkFor(method: PopopxBotPayMethod): PopopxBotInvoiceLink? = when (method) {
    PopopxBotPayMethod.LIGHTNING -> lightningLink
    PopopxBotPayMethod.ONCHAIN -> onChainLink
  }

  /**
   * Integer sats derived from the exact amount the payment links carry (BIP21 `amount=` or the bolt11 HRP amount),
   * display-only: nothing is ever re-encoded from this number. Null when the links state no amount at all.
   */
  val sats: Long?
    get() = onChainLink?.let { bip21Sats(it.uri) } ?: lightningLink?.let { bolt11Sats(it.uri) }

  /** The sats as a fixed 8-decimal BTC string, the shape wallets print; null when [sats] is. */
  val btcText: String?
    get() {
      val sats = sats ?: return null
      val whole = sats / 100_000_000
      val fraction = (sats % 100_000_000).toString().padStart(8, '0')
      return "$whole.$fraction"
    }

  companion object {
    const val PREFIX = "POPOPX order created"
    const val SCHEME_LIGHTNING = "lightning"
    const val SCHEME_BITCOIN = "bitcoin"

    const val ORDER_CARD_MARKER = "POPOPX_ORDER_CARD"

    /** Whole-template cap; a card longer than this is drift, not a card. */
    const val MAXIMUM_TEXT_CHARACTERS = 4096
    const val MAXIMUM_INVOICE_ID_CHARACTERS = 64
    const val MAXIMUM_LINK_CHARACTERS = 1500
    const val MAXIMUM_LINKS = 8
    const val MAXIMUM_PAYMENT_CHANNELS = 64
    const val MAXIMUM_CHANNEL_ADDRESS_CHARACTERS = 512
    const val MAXIMUM_CRYPTO_AMOUNT_CHARACTERS = 100
    const val MAXIMUM_ORDER_URI_CHARACTERS = 1024

    private const val TRAILER_AMOUNT =
      "Pay the exact amount through the checkout link or one of the payment links above."
    private const val TRAILER_RECEIPT =
      "Your signed activation receipt will be delivered to this chat automatically once the payment is confirmed."
    private const val HEADER_LINKS = "Payment links:"

    // Display names exactly as `bot/src/commerce/sku.ts` prints them; the em dash is part of the contract.
    private val BOT_ITEM_NAMES: Map<String, PopopxBotSku> = mapOf(
      "POPOPX Badge — 30 days" to PopopxBotSku.BADGE_MONTHLY,
      "POPOPX Badge — 90 days" to PopopxBotSku.BADGE_QUARTERLY,
      "POPOPX Badge — 365 days" to PopopxBotSku.BADGE_ANNUAL,
      "POPOPX Badge — Lifetime" to PopopxBotSku.BADGE_LIFETIME,
      "POPOPX Compute Credits — 100" to PopopxBotSku.CREDITS_100,
      "POPOPX Compute Credits — 500" to PopopxBotSku.CREDITS_500,
      "POPOPX Compute Credits — 2000" to PopopxBotSku.CREDITS_2000,
    )

    private const val ORDER_URI_BASE = "popopx://btcpay?kind=order&v=1"

    private val AMOUNT_REGEX = Regex("^[0-9]{1,9}(\\.[0-9]{1,8})?$")
    private val CURRENCY_REGEX = Regex("^[A-Za-z]{2,10}$")
    private val SCHEME_REGEX = Regex("^[a-z][a-z0-9+.-]{0,31}$")
    private val ASSET_REGEX = Regex("^[A-Za-z0-9_.-]{1,32}$")
    private val CRYPTO_AMOUNT_REGEX = Regex("^[0-9]+(\\.[0-9]{1,18})?$")
    private val ORDER_CARD_KEYS = setOf(
      "order_id", "plan", "amount_usd", "currency", "expires_at", "order_uri", "payment_channels",
    )
    private val CHANNEL_KEYS = setOf("asset", "network", "address", "crypto_amount", "qr_uri")
    private val ISO_REGEX = Regex(
      "^([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2}):([0-9]{2})(?:\\.[0-9]{1,3})?Z$"
    )
    private val BTC_DECIMAL_REGEX = Regex("^[0-9]{1,10}(\\.[0-9]{1,8})?$")

    fun parse(text: String): PopopxBotInvoice? {
      if (!text.startsWith(PREFIX)) return null
      if (text.commerceLength() > MAXIMUM_TEXT_CHARACTERS) return null
      val lines = text.trimEnd().split('\n').map { it.trimEnd('\r') }
      if (lines.size < 11) return null
      if (lines[0] != PREFIX || lines[1].isNotEmpty()) return null
      var i = 2

      val orderLine = lines.getOrNull(i++) ?: return null
      if (!orderLine.startsWith("Order number: ")) return null
      val invoiceId = orderLine.removePrefix("Order number: ")
      if (invoiceId.isEmpty() || invoiceId.length > MAXIMUM_INVOICE_ID_CHARACTERS) return null
      if (!invoiceId.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return null

      val itemLine = lines.getOrNull(i++) ?: return null
      if (!itemLine.startsWith("Item: ")) return null
      val itemBody = itemLine.removePrefix("Item: ")
      val itemSeparator = itemBody.lastIndexOf(" × ")
      if (itemSeparator <= 0) return null
      val sku = BOT_ITEM_NAMES[itemBody.substring(0, itemSeparator)] ?: return null
      val quantity = commerceDigits(itemBody.substring(itemSeparator + 3), 1)?.toInt() ?: return null
      if (quantity < 1 || quantity > PopopxBotSku.MAXIMUM_ORDER_QUANTITY) return null

      val entitlementLine = lines.getOrNull(i++) ?: return null
      if (!entitlementLine.startsWith("Entitlement: ")) return null
      if (entitlementLine.commerceLength() > 300) return null

      val amountLine = lines.getOrNull(i++) ?: return null
      if (!amountLine.startsWith("Amount: ")) return null
      val amountBody = amountLine.removePrefix("Amount: ")
      val amountSeparator = amountBody.lastIndexOf(' ')
      if (amountSeparator <= 0) return null
      val amountText = amountBody.substring(0, amountSeparator)
      val currency = amountBody.substring(amountSeparator + 1)
      if (!AMOUNT_REGEX.matches(amountText) || !CURRENCY_REGEX.matches(currency)) return null

      var expiresAtMs: Long? = null
      val maybeExpiry = lines.getOrNull(i)
      if (maybeExpiry != null && maybeExpiry.startsWith("Pay before: ")) {
        expiresAtMs = parseIsoEpochMs(maybeExpiry.removePrefix("Pay before: ")) ?: return null
        i++
      }

      if (lines.getOrNull(i++)?.isEmpty() != true) return null

      val checkoutLine = lines.getOrNull(i++) ?: return null
      if (!checkoutLine.startsWith("Checkout: ")) return null
      val checkoutUrl = checkoutLine.removePrefix("Checkout: ")
      if (!isPlainHttpsUrl(checkoutUrl)) return null

      if (lines.getOrNull(i++)?.isEmpty() != true) return null

      val links = mutableListOf<PopopxBotInvoiceLink>()
      if (lines.getOrNull(i) == HEADER_LINKS) {
        i++
        var seen = 0
        while (true) {
          val line = lines.getOrNull(i) ?: return null
          if (line.isEmpty()) break
          if (++seen > MAXIMUM_LINKS) return null
          val parsed = parseLinkLine(line) ?: return null
          if (parsed.scheme != SCHEME_LIGHTNING && parsed.scheme != SCHEME_BITCOIN) {
            i++
            continue
          }
          if (links.none { it.uri == parsed.uri }) links.add(parsed)
          i++
        }
        if (seen == 0) return null
        i++
      }

      if (lines.getOrNull(i++) != TRAILER_AMOUNT) return null
      if (lines.getOrNull(i++) != TRAILER_RECEIPT) return null
      // Whatever follows is the operator's custom notice (free within the whole-text cap), optionally ending
      // with the bot's structured order-card block. Like the old template, a welded line refuses the card.
      if (i < lines.size && lines[i].isNotEmpty()) return null

      var paymentChannels: List<PopopxBotPaymentChannel> = emptyList()
      if (i < lines.size) {
        val tailStart = i + 1
        val markerLines = (tailStart..lines.lastIndex).filter {
          val line = lines[it]
          line == ORDER_CARD_MARKER || line.startsWith("$ORDER_CARD_MARKER ")
        }
        if (markerLines.isNotEmpty()) {
          if (markerLines.size != 1) return null
          val markerIndex = markerLines.single()
          if (markerIndex != lines.lastIndex) return null
          if (markerIndex > tailStart && lines[markerIndex - 1].isNotEmpty()) return null
          val markerLine = lines[markerIndex]
          if (!markerLine.startsWith("$ORDER_CARD_MARKER ")) return null
          val json = markerLine.removePrefix("$ORDER_CARD_MARKER ")
          if (json.isEmpty() || json.commerceLength() > MAXIMUM_TEXT_CHARACTERS) return null
          paymentChannels = parseOrderCard(
            json = json,
            invoiceId = invoiceId,
            sku = sku,
            quantity = quantity,
            amountText = amountText,
            currency = currency,
            expiresAtMs = expiresAtMs,
          ) ?: return null
        }
      }

      return PopopxBotInvoice(
        invoiceId, sku, quantity, amountText, currency, expiresAtMs, checkoutUrl, links, paymentChannels,
      )
    }

    /** Validates the bot's final `POPOPX_ORDER_CARD` JSON block and cross-checks it against the prose lines. */
    private fun parseOrderCard(
      json: String,
      invoiceId: String,
      sku: PopopxBotSku,
      quantity: Int,
      amountText: String,
      currency: String,
      expiresAtMs: Long?,
    ): List<PopopxBotPaymentChannel>? {
      val root = try {
        Json.parseToJsonElement(json) as? JsonObject
      } catch (e: Throwable) {
        null
      } ?: return null
      if (root.keys != ORDER_CARD_KEYS) return null
      val orderId = root.stringField("order_id") ?: return null
      val plan = root.stringField("plan") ?: return null
      val amountUsd = root.stringField("amount_usd") ?: return null
      val cardCurrency = root.stringField("currency") ?: return null
      val expiresAt = root.stringField("expires_at") ?: return null
      val orderUri = root.stringField("order_uri") ?: return null
      if (orderId != invoiceId || plan != sku.planCode || amountUsd != amountText || cardCurrency != currency) {
        return null
      }
      val cardExpiry = parseIsoEpochMs(expiresAt) ?: return null
      if (expiresAtMs == null || cardExpiry != expiresAtMs) return null
      if (!isValidOrderUri(orderUri, sku, quantity)) return null

      val array = root["payment_channels"] as? JsonArray ?: return null
      if (array.size > MAXIMUM_PAYMENT_CHANNELS) return null
      val channels = ArrayList<PopopxBotPaymentChannel>(array.size)
      for (element in array) {
        val obj = element as? JsonObject ?: return null
        val channel = parsePaymentChannel(obj) ?: return null
        channels.add(channel)
      }
      return channels
    }

    private fun parsePaymentChannel(obj: JsonObject): PopopxBotPaymentChannel? {
      if (obj.keys != CHANNEL_KEYS) return null
      val asset = obj.stringField("asset") ?: return null
      val network = obj.stringField("network") ?: return null
      val address = obj.stringField("address") ?: return null
      val cryptoAmount = obj.stringField("crypto_amount") ?: return null
      val qrUri = obj.stringField("qr_uri") ?: return null
      if (!ASSET_REGEX.matches(asset) || !ASSET_REGEX.matches(network)) return null
      if (address.isEmpty() || address.commerceLength() > MAXIMUM_CHANNEL_ADDRESS_CHARACTERS) return null
      if (address.any { it.code < 0x21 || it.code == 0x7f || it.isWhitespace() }) return null
      if (cryptoAmount.isEmpty() || cryptoAmount.length > MAXIMUM_CRYPTO_AMOUNT_CHARACTERS) return null
      if (!CRYPTO_AMOUNT_REGEX.matches(cryptoAmount) || cryptoAmount.none { it in '1'..'9' }) return null
      if (qrUri.isEmpty() || qrUri.length > MAXIMUM_LINK_CHARACTERS) return null
      if (!qrUri.all { it.code in 33..126 }) return null
      val schemeEnd = qrUri.indexOf(':')
      if (schemeEnd <= 0) return null
      val scheme = qrUri.substring(0, schemeEnd).lowercase()
      if (!SCHEME_REGEX.matches(scheme)) return null
      return PopopxBotPaymentChannel(asset, network, address, cryptoAmount, qrUri)
    }

    private fun isValidOrderUri(orderUri: String, sku: PopopxBotSku, quantity: Int): Boolean {
      if (orderUri.isEmpty() || orderUri.length > MAXIMUM_ORDER_URI_CHARACTERS) return false
      if (orderUri.any { it.code !in 33..126 }) return false
      if (!orderUri.startsWith(ORDER_URI_BASE)) return false
      val parsed = PopopxBotOrderToken.parseToken(orderUri)
      if (parsed != null) return parsed.sku == sku && parsed.quantity == quantity
      // The bot's synthetic many-channel fixture omits sku/q/n/t; the base order URI is the only short form.
      return orderUri == ORDER_URI_BASE
    }

    private fun JsonObject.stringField(key: String): String? {
      val value = this[key] as? JsonPrimitive ?: return null
      return if (value.isString) value.content else null
    }

    /** `label: uri` with a bounded label and an ASCII, lowercase-scheme uri; anything else is template drift. */
    private fun parseLinkLine(line: String): PopopxBotInvoiceLink? {
      val separator = line.indexOf(": ")
      if (separator <= 0) return null
      val label = line.substring(0, separator)
      val uri = line.substring(separator + 2)
      if (label.isEmpty() || label.commerceLength() > 64) return null
      if (uri.isEmpty() || uri.length > MAXIMUM_LINK_CHARACTERS) return null
      if (!uri.all { it.code in 33..126 }) return null
      val schemeEnd = uri.indexOf(':')
      if (schemeEnd <= 0) return null
      val scheme = uri.substring(0, schemeEnd).lowercase()
      if (!SCHEME_REGEX.matches(scheme)) return null
      return PopopxBotInvoiceLink(label, scheme, uri)
    }

    private fun isPlainHttpsUrl(url: String): Boolean =
      url.length in 9..500 && url.startsWith("https://") && url.all { it.code in 33..126 }

    /** The bot prints `formatIso(...)`: UTC with `Z` and the `.000` fraction stripped; a fraction is tolerated. */
    private fun parseIsoEpochMs(iso: String): Long? {
      val match = ISO_REGEX.matchEntire(iso) ?: return null
      val g = match.groupValues
      return runCatching {
        LocalDateTime(
          g[1].toInt(), g[2].toInt(), g[3].toInt(),
          g[4].toInt(), g[5].toInt(), g[6].toInt(),
        ).toInstant(TimeZone.UTC).toEpochMilliseconds()
      }.getOrNull()
    }

    /** BIP21 `?amount=<BTC decimal>` → sats. Anything unparseable is null, never a guess. */
    internal fun bip21Sats(uri: String): Long? {
      val schemeEnd = uri.indexOf(':')
      if (schemeEnd <= 0 || !uri.substring(0, schemeEnd).equals(SCHEME_BITCOIN, ignoreCase = true)) return null
      val rest = uri.substring(schemeEnd + 1)
      val queryStart = rest.indexOf('?')
      if (queryStart < 0) return null
      val query = rest.substring(queryStart + 1).substringBefore('#')
      for (pair in query.split('&')) {
        val eq = pair.indexOf('=')
        if (eq <= 0) continue
        if (pair.substring(0, eq) != "amount") continue
        return btcToSats(pair.substring(eq + 1))
      }
      return null
    }

    internal fun btcToSats(decimal: String): Long? {
      if (!BTC_DECIMAL_REGEX.matches(decimal)) return null
      val whole = decimal.substringBefore('.').toLongOrNull() ?: return null
      if (whole > Long.MAX_VALUE / 100_000_000) return null
      val fraction = decimal.substringAfter('.', "").ifEmpty { "0" }.padEnd(8, '0').toLongOrNull() ?: return null
      val sats = whole * 100_000_000 + fraction
      return if (sats > 0) sats else null
    }

    /**
     * The bolt11 HRP amount → sats, floored from msat. The bech32 data part never contains `1`, so the LAST `1`
     * of the payload is the HRP separator; everything before it is `ln<network><digits><unit?>`. Units: m/u/n/p;
     * no unit means the digits are the whole BTC amount. Pico-BTC values that are not whole msat are refused
     * (a real invoice never needs sub-msat precision), and an amountless invoice yields null.
     */
    internal fun bolt11Sats(uri: String): Long? {
      val schemeEnd = uri.indexOf(':')
      if (schemeEnd <= 0 || !uri.substring(0, schemeEnd).equals(SCHEME_LIGHTNING, ignoreCase = true)) return null
      var payload = uri.substring(schemeEnd + 1).lowercase()
      if (payload.startsWith("//")) payload = payload.substring(2)
      val separator = payload.lastIndexOf('1')
      if (separator < 0) return null
      val hrp = payload.substring(0, separator)
      if (!hrp.startsWith("ln")) return null
      val networkLength = listOf("bcrt", "tbs", "bc", "tb", "sb")
        .firstOrNull { hrp.startsWith(it, 2) }?.length?.plus(2) ?: return null
      val amountPart = hrp.substring(networkLength)
      val digits = amountPart.takeWhile { it in '0'..'9' }
      if (digits.isEmpty()) return null
      val unit = amountPart.getOrNull(digits.length)
      if (unit != null && unit != 'm' && unit != 'u' && unit != 'n' && unit != 'p') return null
      if (amountPart.length != digits.length + (if (unit != null) 1 else 0)) return null
      val amount = digits.toLongOrNull() ?: return null
      val millisatoshi = when (unit) {
        'm' -> amount.safeMultiply(100_000_000) ?: return null
        'u' -> amount.safeMultiply(100_000) ?: return null
        'n' -> amount.safeMultiply(100) ?: return null
        'p' -> {
          if (amount % 10 != 0L) return null
          amount / 10
        }
        else -> amount.safeMultiply(100_000_000_000) ?: return null
      }
      val sats = millisatoshi / 1000
      return if (sats > 0) sats else null
    }

    private fun Long.safeMultiply(factor: Long): Long? =
      if (this > Long.MAX_VALUE / factor) null else this * factor
  }
}

/** What the order card may show right now; the ledger row is the single source of truth for all of it. */
sealed class PopopxBotInvoiceStatus {
  data object Unbound : PopopxBotInvoiceStatus()
  data class Open(val order: PopopxBotOrder) : PopopxBotInvoiceStatus()
  data class Expired(val order: PopopxBotOrder) : PopopxBotInvoiceStatus()
  data class Activated(val order: PopopxBotOrder, val activatedAtMs: Long) : PopopxBotInvoiceStatus()
}

/** Activation outranks expiry: a late receipt for an expired card still flips it to paid. */
fun PopopxBotInvoice.status(order: PopopxBotOrder?, now: Long): PopopxBotInvoiceStatus {
  if (order == null) return PopopxBotInvoiceStatus.Unbound
  val activatedAt = order.activatedAtMs
  if (activatedAt != null) return PopopxBotInvoiceStatus.Activated(order, activatedAt)
  val expiry = expiresAtMs
  if (expiry != null && now > expiry) return PopopxBotInvoiceStatus.Expired(order)
  return PopopxBotInvoiceStatus.Open(order)
}
