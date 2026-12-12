package chat.popopx.common.business

/**
 * One parsed `popopx://service/<service_id>?fp=<sha256-hex>&channel=<token>` join link — the grammar the
 * merchant gateway mints in `business/merchants.py` (`connection_uri`).
 *
 * The grammar is disjoint from the ecosystem's `popopx://service?uri=…&ref=…` form by construction: that
 * one carries no path segment, this one requires exactly one, so the two parsers can never steal each
 * other's links and may run in either order.
 *
 * `fp` is the sha256 of the merchant's raw 32-byte Ed25519 public key, lower-case hex (what
 * `BusinessSigner.fingerprint` publishes). The public key itself arrives only inside the redeem response,
 * and trust is decided by hashing it back to this fingerprint — a key that hashes elsewhere never renders
 * as the merchant, whatever the card claims.
 *
 * `channel` is the opaque connection token, percent-decoded. This parser guarantees only that it is one
 * printable-ASCII token and that nothing was lost on the way; the gateway decides what it opens.
 */
data class PopopxBusinessLink(
  val serviceId: String,
  val fingerprint: String,
  val channel: String,
) {
  companion object {
    const val SCHEME_PREFIX = "popopx://service/"

    /** Whether a scanned string claims this grammar at all. A prefix hit that fails [parse] is still
     *  claimed: "invalid service code" is the honest answer, and it must never fall through to the
     *  generic chat-link classifier. */
    fun claims(text: String): Boolean = text.trim().startsWith(SCHEME_PREFIX)

    fun parse(text: String): PopopxBusinessLink? {
      val trimmed = text.trim()
      if (trimmed.isEmpty() || trimmed.length > PopopxBusinessLimits.MAXIMUM_LINK_CHARACTERS) return null
      if (!trimmed.startsWith(SCHEME_PREFIX)) return null
      // `URL` readers would silently cut at a fragment; refusing keeps every reader agreeing on the bytes.
      if (trimmed.contains('#')) return null

      val rest = trimmed.substring(SCHEME_PREFIX.length)
      val queryMark = rest.indexOf('?')
      if (queryMark < 0) return null
      val serviceId = rest.substring(0, queryMark)
      if (!isServiceId(serviceId)) return null

      var fingerprintRaw: String? = null
      var channelRaw: String? = null
      for (segment in rest.substring(queryMark + 1).split('&')) {
        val equals = segment.indexOf('=')
        if (equals < 0) return null
        val value = segment.substring(equals + 1)
        when (segment.substring(0, equals)) {
          "fp" -> {
            if (fingerprintRaw != null) return null
            fingerprintRaw = value
          }
          "channel" -> {
            if (channelRaw != null) return null
            channelRaw = value
          }
          else -> continue // a future field must not turn a valid join link into "invalid QR code"
        }
      }
      val fingerprint = fingerprintRaw?.lowercase() ?: return null
      if (!isFingerprint(fingerprint)) return null
      val channel = channelRaw?.let(::decodedChannel) ?: return null
      return PopopxBusinessLink(serviceId = serviceId, fingerprint = fingerprint, channel = channel)
    }

    fun isFingerprint(value: String): Boolean =
      value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

    private fun isServiceId(value: String): Boolean {
      if (value.isEmpty() || value.length > PopopxBusinessLimits.MAXIMUM_SERVICE_ID_CHARACTERS) return false
      return value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '_' || it == '-' }
    }

    /** Strict percent-decoding that only ever yields printable ASCII: the connect flow splits the token,
     *  so whitespace or a control character is a refusal, not something to hand downstream. */
    private fun decodedChannel(raw: String): String? {
      if (raw.isEmpty()) return null
      val out = StringBuilder(raw.length)
      var index = 0
      while (index < raw.length) {
        val ch = raw[index]
        if (ch == '%') {
          if (index + 2 >= raw.length) return null
          val high = Character.digit(raw[index + 1], 16)
          val low = Character.digit(raw[index + 2], 16)
          if (high < 0 || low < 0) return null
          val byte = (high shl 4) or low
          if (byte < 0x21 || byte > 0x7E) return null
          out.append(byte.toChar())
          index += 3
        } else {
          if (ch.code < 0x21 || ch.code > 0x7E) return null
          out.append(ch)
          index += 1
        }
      }
      val decoded = out.toString()
      if (decoded.isEmpty() || decoded.length > PopopxBusinessLimits.MAXIMUM_CHANNEL_CHARACTERS) return null
      return decoded
    }
  }
}

/** Caps for the whole business module. A value that exceeds one of these is a refusal, never a truncation. */
object PopopxBusinessLimits {
  const val MAXIMUM_LINK_CHARACTERS = 2_048
  const val MAXIMUM_SERVICE_ID_CHARACTERS = 64
  const val MAXIMUM_CHANNEL_CHARACTERS = 2_048
  const val MAXIMUM_CARD_CHARACTERS = 32_768
  const val MAXIMUM_CARD_ID_CHARACTERS = 64
  const val MAXIMUM_ACTIONS_PER_CARD = 8
  const val MAXIMUM_ACTION_ID_CHARACTERS = 64
  const val MAXIMUM_ACTION_LABEL_CHARACTERS = 80
  const val MAXIMUM_ENDPOINT_CHARACTERS = 512
  const val MAXIMUM_DISPLAY_NAME_CHARACTERS = 160
  const val MAXIMUM_MINE_ITEMS = 40
  const val MAXIMUM_SCOPE_ITEMS = 12
  const val MAXIMUM_RESPONSE_CHARACTERS = 262_144
}

/** The one schema tag every business card carries; anything else fails closed instead of half-rendering. */
object PopopxBusinessSchema {
  const val CARD = "popopx.business.card.v1"
  const val CARD_TYPES_SUPPORTED = 7
}
