package chat.popopx.common.embedded

/**
 * The strict Offer pipeline of the POPOPX Mobile Profile v0.3, a byte-level mirror of
 * `popopx_pair_offer_from_uri()` in the audited Embedded core (`core/pairing.c`):
 *
 * 1. framing — the characteristic value is used exactly as read (empty = "not ready",
 *    an embedded NUL is not a terminator the client may honour, > 288 bytes is out of bounds);
 * 2. URI parse — case-sensitive literal prefix `popopx://pair?v=1&d=`, then the C
 *    `b64url_decode()` order: `len % 4 == 1` first, the decoded-size bound before the alphabet,
 *    the alphabet last, no padding, no percent decoding, `+` is not space;
 * 3. decode — exactly 121 bytes, magic `0xB8` before any signature work;
 * 4. identity eligibility — `peer_pub` must pass the shared C core's Strategy 2 predicate
 *    (canonical, on-curve, non-identity, prime-order) before any signature work;
 * 5. signature — Ed25519 over `label32 || 57-byte body`, verified with the embedded `peer_pub`;
 * 6. expiry — strict `now_s > not_after`, with `0` on either side disabling the check;
 * 7. identity — client pinning of `peer_pub` against the selected device's known key.
 *
 * A [PopopxPecsParsedOffer] is only bytes that reached step 3; it is never presented as an
 * authorization. [PopopxPecsOfferResult.Valid] exists only after steps 4–6 ran. Errors carry the
 * exact core return code the Embedded core would produce, so client behaviour stays traceable to
 * the C taxonomy.
 */

/** The wire taxonomy of contract §J; [coreRc] is the `POPOPX_ERR_*` value it maps to. */
enum class PopopxPecsOfferError(val coreRc: Int?) {
  OFFER_OK(0),
  OFFER_URI_INVALID(-1),
  OFFER_INPUT_TOO_LONG(-5),
  OFFER_PAYLOAD_INVALID(-12),
  OFFER_SIGNATURE_INVALID(-12),
  OFFER_EXPIRED(-7),
  OFFER_IDENTITY_MISMATCH(0),
  OFFER_IDENTITY_INELIGIBLE(-12),
  OFFER_IDENTITY_CORE_UNAVAILABLE(null),
  OFFER_SIGNATURE_CORE_UNAVAILABLE(null),
  OFFER_VALUE_INVALID(null),
  OFFER_GATT_READ_FAILED(null),
  OFFER_GATT_DISCONNECTED(null),
}

/** Where a rejection happened; mirrors the corpus's parse/decode/signature/expiry columns. */
enum class PopopxPecsOfferStage { FRAMING, PARSE, DECODE, SIGNATURE, EXPIRY, IDENTITY }

/** The sub-category inside a stage — what the contract's client errors distinguish. */
enum class PopopxPecsOfferDetail {
  OK,
  NOT_READY,
  VALUE_INVALID,
  INPUT_TOO_LONG,
  INVALID_PREFIX,
  UNSUPPORTED_VERSION,
  INVALID_PARAMETER,
  INVALID_BASE64URL,
  INVALID_LENGTH,
  INVALID_MAGIC,
  INVALID_SIGNATURE,
  EXPIRED,
  IDENTITY_MISMATCH,
  IDENTITY_INELIGIBLE,
  IDENTITY_CORE_UNAVAILABLE,
  SIGNATURE_CORE_UNAVAILABLE,
}

/** The three input layers the interop corpus executes; the names are the corpus literals. */
enum class PopopxPecsOfferInputLayer { URI_BYTES, GATT_CHARACTERISTIC_BYTES, SIGNED_OFFER_BYTES }

const val POPOPX_PECS_PAIR_URI_PREFIX = "popopx://pair?v=1&d="
const val POPOPX_PECS_PAIR_URI_MAX = 288

private val popopxPecsOfferPrefixBytes = POPOPX_PECS_PAIR_URI_PREFIX.encodeToByteArray()

internal fun popopxPecsIsB64UrlByte(byte: Byte): Boolean {
  val value = byte.toInt() and 0xFF
  return value in 'A'.code..'Z'.code ||
    value in 'a'.code..'z'.code ||
    value in '0'.code..'9'.code ||
    value == '-'.code ||
    value == '_'.code
}

/** The C `need` arithmetic, before the alphabet is ever consulted. */
internal fun popopxPecsB64UrlNeedPayload(length: Int): Int {
  if (length % 4 == 1) return -1
  var need = (length / 4) * 3
  if (length % 4 == 2) need += 1
  if (length % 4 == 3) need += 2
  return need
}

internal fun popopxPecsB64UrlDecode(payload: ByteArray, from: Int): ByteArray {
  val out = ByteArray(popopxPecsB64UrlNeedPayload(payload.size - from))
  var o = 0
  var i = from
  fun value(byte: Byte): Int {
    val c = byte.toInt() and 0xFF
    return when (c) {
      in 'A'.code..'Z'.code -> c - 'A'.code
      in 'a'.code..'z'.code -> c - 'a'.code + 26
      in '0'.code..'9'.code -> c - '0'.code + 52
      '-'.code -> 62
      else -> 63
    }
  }
  while (i + 4 <= payload.size) {
    val a = value(payload[i])
    val b = value(payload[i + 1])
    val c = value(payload[i + 2])
    val d = value(payload[i + 3])
    out[o++] = ((a shl 2) or (b shr 4)).toByte()
    out[o++] = ((b shl 4) or (c shr 2)).toByte()
    out[o++] = ((c shl 6) or d).toByte()
    i += 4
  }
  when (payload.size - i) {
    2 -> out[o++] = ((value(payload[i]) shl 2) or (value(payload[i + 1]) shr 4)).toByte()
    3 -> {
      out[o++] = ((value(payload[i]) shl 2) or (value(payload[i + 1]) shr 4)).toByte()
      out[o++] = ((value(payload[i + 1]) shl 4) or (value(payload[i + 2]) shr 2)).toByte()
    }
  }
  return out
}

/**
 * Bytes that reached the decode stage: the exact characteristic value, the exact URI text and the
 * base64url payload are kept distinct, exactly as they arrived. Not an authorization.
 */
class PopopxPecsParsedOffer internal constructor(
  /** The exact bytes handed to [popopxPecsOfferValidate] — never trimmed or normalized. */
  val rawInput: ByteArray,
  /** The URI text as bytes-on-the-wire (ISO-8859-1 view); null for a binary offer record. */
  val uriText: String?,
  /** The `d=` payload characters; null for a binary offer record. */
  val encodedPayload: String?,
  /** The 121-byte record the URI decoded to, or the binary record itself. */
  val decodedRecord: ByteArray,
) {
  val publicKey: ByteArray get() = decodedRecord.copyOfRange(1, 33)
  val nonce: ByteArray get() = decodedRecord.copyOfRange(33, 49)
  val signature: ByteArray get() = decodedRecord.copyOfRange(57, 121)

  val notAfterSeconds: Long
    get() {
      var value = 0L
      for (i in 0 until 8) value = value or ((decodedRecord[49 + i].toLong() and 0xFF) shl (8 * i))
      return value
    }
}

sealed class PopopxPecsOfferResult {
  /** Signature, expiry and identity all passed; this is the only pairing-eligible state. */
  class Valid(val offer: PopopxPecsPairOffer, val parsed: PopopxPecsParsedOffer) : PopopxPecsOfferResult()

  class Rejected(
    val error: PopopxPecsOfferError,
    val stage: PopopxPecsOfferStage,
    val detail: PopopxPecsOfferDetail,
  ) : PopopxPecsOfferResult()
}

private fun popopxPecsOfferReject(
  error: PopopxPecsOfferError,
  stage: PopopxPecsOfferStage,
  detail: PopopxPecsOfferDetail,
): PopopxPecsOfferResult.Rejected = PopopxPecsOfferResult.Rejected(error, stage, detail)

private fun popopxPecsOfferPrefixDetail(value: ByteArray): PopopxPecsOfferDetail {
  val preview = String(value, 0, minOf(value.size, 64), Charsets.ISO_8859_1)
  if (!preview.startsWith("popopx://pair?v=")) return PopopxPecsOfferDetail.INVALID_PREFIX
  val version = preview.removePrefix("popopx://pair?v=").substringBefore('&')
  return if (version != "1") PopopxPecsOfferDetail.UNSUPPORTED_VERSION else PopopxPecsOfferDetail.INVALID_PARAMETER
}

/** Internal split so the URI half either yields bytes or a finished rejection — never `Any`. */
private sealed class PopopxPecsOfferParseOutcome {
  class Parsed(val parsed: PopopxPecsParsedOffer) : PopopxPecsOfferParseOutcome()
  class Failure(val rejected: PopopxPecsOfferResult.Rejected) : PopopxPecsOfferParseOutcome()
}

/**
 * Run the full pipeline over one input value. [layer] selects what the bytes are: a raw GATT
 * characteristic value (framing rules first), a URI text, or the 121-byte binary record. The
 * caller's clock enters as whole seconds; `0` is the corpus's "clockless" convention and disables
 * the expiry check, exactly like `now_s == 0` in the C core.
 */
fun popopxPecsOfferValidate(
  value: ByteArray,
  layer: PopopxPecsOfferInputLayer,
  nowSeconds: Long,
  expectedDeviceKey: ByteArray? = null,
): PopopxPecsOfferResult {
  val parsed = when (layer) {
    PopopxPecsOfferInputLayer.GATT_CHARACTERISTIC_BYTES -> {
      if (value.isEmpty()) {
        // The bridge serves an empty value before the signer exists: "not ready", not "defaults".
        return popopxPecsOfferReject(
          PopopxPecsOfferError.OFFER_URI_INVALID,
          PopopxPecsOfferStage.FRAMING,
          PopopxPecsOfferDetail.NOT_READY,
        )
      }
      if (value.any { it == 0.toByte() }) {
        return popopxPecsOfferReject(
          PopopxPecsOfferError.OFFER_VALUE_INVALID,
          PopopxPecsOfferStage.FRAMING,
          PopopxPecsOfferDetail.VALUE_INVALID,
        )
      }
      if (value.size > POPOPX_PECS_PAIR_URI_MAX) {
        return popopxPecsOfferReject(
          PopopxPecsOfferError.OFFER_INPUT_TOO_LONG,
          PopopxPecsOfferStage.FRAMING,
          PopopxPecsOfferDetail.INPUT_TOO_LONG,
        )
      }
      parseUri(value)
    }

    PopopxPecsOfferInputLayer.URI_BYTES -> parseUri(value)

    PopopxPecsOfferInputLayer.SIGNED_OFFER_BYTES -> {
      if (value.size != POPOPX_PECS_PAIR_OFFER_BYTES) {
        return popopxPecsOfferReject(
          PopopxPecsOfferError.OFFER_PAYLOAD_INVALID,
          PopopxPecsOfferStage.PARSE,
          PopopxPecsOfferDetail.INVALID_LENGTH,
        )
      }
      PopopxPecsOfferParseOutcome.Parsed(
        PopopxPecsParsedOffer(value.copyOf(), null, null, value.copyOf()),
      )
    }
  }

  val offer = when (parsed) {
    is PopopxPecsOfferParseOutcome.Failure -> return parsed.rejected
    is PopopxPecsOfferParseOutcome.Parsed -> parsed.parsed
  }

  if (offer.decodedRecord[0] != POPOPX_PECS_PAIR_MAGIC.toByte()) {
    return popopxPecsOfferReject(
      PopopxPecsOfferError.OFFER_PAYLOAD_INVALID,
      PopopxPecsOfferStage.DECODE,
      PopopxPecsOfferDetail.INVALID_MAGIC,
    )
  }

  // Strategy 2: the shared PECS C core decides whether `peer_pub` may act as a device
  // identity, before any signature work - the same order as `popopx_pair_offer_decode()`.
  when (val verdict = popopxPecsIdentityEligible(offer.publicKey)) {
    is PopopxPecsIdentityVerdict.Eligible -> {}
    is PopopxPecsIdentityVerdict.Ineligible ->
      return popopxPecsOfferReject(
        PopopxPecsOfferError.OFFER_IDENTITY_INELIGIBLE,
        PopopxPecsOfferStage.IDENTITY,
        PopopxPecsOfferDetail.IDENTITY_INELIGIBLE,
      )
    is PopopxPecsIdentityVerdict.Unavailable ->
      return popopxPecsOfferReject(
        PopopxPecsOfferError.OFFER_IDENTITY_CORE_UNAVAILABLE,
        PopopxPecsOfferStage.IDENTITY,
        PopopxPecsOfferDetail.IDENTITY_CORE_UNAVAILABLE,
      )
  }

  val message = popopxPecsPairSignedMessage(offer.publicKey, offer.nonce, offer.notAfterSeconds)
  when (popopxPecsEd25519Verify(offer.publicKey, message, offer.signature)) {
    PopopxPecsVerifyVerdict.Valid -> {}
    PopopxPecsVerifyVerdict.Invalid ->
      return popopxPecsOfferReject(
        PopopxPecsOfferError.OFFER_SIGNATURE_INVALID,
        PopopxPecsOfferStage.SIGNATURE,
        PopopxPecsOfferDetail.INVALID_SIGNATURE,
      )
    is PopopxPecsVerifyVerdict.Unavailable ->
      return popopxPecsOfferReject(
        PopopxPecsOfferError.OFFER_SIGNATURE_CORE_UNAVAILABLE,
        PopopxPecsOfferStage.SIGNATURE,
        PopopxPecsOfferDetail.SIGNATURE_CORE_UNAVAILABLE,
      )
  }

  if (nowSeconds != 0L && offer.notAfterSeconds != 0L && nowSeconds > offer.notAfterSeconds) {
    return popopxPecsOfferReject(
      PopopxPecsOfferError.OFFER_EXPIRED,
      PopopxPecsOfferStage.EXPIRY,
      PopopxPecsOfferDetail.EXPIRED,
    )
  }

  if (expectedDeviceKey != null && !expectedDeviceKey.contentEquals(offer.publicKey)) {
    return popopxPecsOfferReject(
      PopopxPecsOfferError.OFFER_IDENTITY_MISMATCH,
      PopopxPecsOfferStage.IDENTITY,
      PopopxPecsOfferDetail.IDENTITY_MISMATCH,
    )
  }

  val verified = PopopxPecsPairOffer.verified(
    offer.publicKey,
    offer.nonce,
    offer.notAfterSeconds,
    offer.signature,
  )
  return PopopxPecsOfferResult.Valid(verified, offer)
}

/**
 * The URI half of the pipeline (framing already done). Returns a [PopopxPecsParsedOffer] whose
 * decoded record still has to pass magic/signature/expiry in [popopxPecsOfferValidate]; the
 * decoded-length check lives here because that is where the C core makes it.
 */
private fun parseUri(value: ByteArray): PopopxPecsOfferParseOutcome {
  fun failure(rejected: PopopxPecsOfferResult.Rejected): PopopxPecsOfferParseOutcome =
    PopopxPecsOfferParseOutcome.Failure(rejected)

  if (value.size < popopxPecsOfferPrefixBytes.size) {
    return failure(
      popopxPecsOfferReject(
        PopopxPecsOfferError.OFFER_URI_INVALID,
        PopopxPecsOfferStage.PARSE,
        popopxPecsOfferPrefixDetail(value),
      ),
    )
  }
  for (i in popopxPecsOfferPrefixBytes.indices) {
    if (value[i] != popopxPecsOfferPrefixBytes[i]) {
      return failure(
        popopxPecsOfferReject(
          PopopxPecsOfferError.OFFER_URI_INVALID,
          PopopxPecsOfferStage.PARSE,
          popopxPecsOfferPrefixDetail(value),
        ),
      )
    }
  }
  val payloadLength = value.size - popopxPecsOfferPrefixBytes.size
  val need = popopxPecsB64UrlNeedPayload(payloadLength)
  if (need < 0) {
    return failure(
      popopxPecsOfferReject(
        PopopxPecsOfferError.OFFER_URI_INVALID,
        PopopxPecsOfferStage.PARSE,
        PopopxPecsOfferDetail.INVALID_BASE64URL,
      ),
    )
  }
  if (need > POPOPX_PECS_PAIR_OFFER_BYTES) {
    return failure(
      popopxPecsOfferReject(
        PopopxPecsOfferError.OFFER_INPUT_TOO_LONG,
        PopopxPecsOfferStage.PARSE,
        PopopxPecsOfferDetail.INPUT_TOO_LONG,
      ),
    )
  }
  for (i in popopxPecsOfferPrefixBytes.size until value.size) {
    if (!popopxPecsIsB64UrlByte(value[i])) {
      return failure(
        popopxPecsOfferReject(
          PopopxPecsOfferError.OFFER_URI_INVALID,
          PopopxPecsOfferStage.PARSE,
          PopopxPecsOfferDetail.INVALID_BASE64URL,
        ),
      )
    }
  }
  val decoded = popopxPecsB64UrlDecode(value, popopxPecsOfferPrefixBytes.size)
  if (decoded.size != POPOPX_PECS_PAIR_OFFER_BYTES) {
    return failure(
      popopxPecsOfferReject(
        PopopxPecsOfferError.OFFER_PAYLOAD_INVALID,
        PopopxPecsOfferStage.DECODE,
        PopopxPecsOfferDetail.INVALID_LENGTH,
      ),
    )
  }
  return PopopxPecsOfferParseOutcome.Parsed(
    PopopxPecsParsedOffer(
      rawInput = value.copyOf(),
      uriText = String(value, Charsets.ISO_8859_1),
      encodedPayload = String(
        value,
        popopxPecsOfferPrefixBytes.size,
        value.size - popopxPecsOfferPrefixBytes.size,
        Charsets.ISO_8859_1,
      ),
      decodedRecord = decoded,
    ),
  )
}
