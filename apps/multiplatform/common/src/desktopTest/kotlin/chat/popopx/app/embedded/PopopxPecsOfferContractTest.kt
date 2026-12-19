package chat.popopx.app.embedded

import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519PublicKey
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.embedded.POPOPX_PECS_PAIR_OFFER_BYTES
import chat.popopx.common.embedded.PopopxPecsOfferDetail
import chat.popopx.common.embedded.PopopxPecsOfferError
import chat.popopx.common.embedded.PopopxPecsOfferInputLayer
import chat.popopx.common.embedded.PopopxPecsOfferResult
import chat.popopx.common.embedded.PopopxPecsOfferStage
import chat.popopx.common.embedded.PopopxPecsIdentityVerdict
import chat.popopx.common.embedded.PopopxPecsPairOffer
import chat.popopx.common.embedded.popopxPecsIdentityEligible
import chat.popopx.common.embedded.popopxPecsOfferValidate
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The strict Offer contract (Mobile Profile v0.3 §I–§J) pinned at the seam the production path
// uses: framing → literal prefix → C-ordered base64url → 121-byte decode → magic-before-signature
// → strict expiry → identity pinning. Every rejection carries the core rc the Embedded C core
// would return, so client behaviour stays traceable to `core/pairing.c`.

private const val LABEL = "POPOPX-PECS-PAIR-v1"
private val DEVICE_SEED = ByteArray(32) { (0x40 + it).toByte() }
private val DEVICE_KEY = requireNotNull(ed25519PublicKey(DEVICE_SEED))
private val OTHER_SEED = ByteArray(32) { (0x60 + it).toByte() }
private val OTHER_KEY = requireNotNull(ed25519PublicKey(OTHER_SEED))
private val NONCE = ByteArray(16) { it.toByte() }
private const val NOT_AFTER = 1_767_225_600L

private fun label32(label: String): ByteArray {
  val out = ByteArray(32)
  label.encodeToByteArray().copyInto(out, endIndex = minOf(label.encodeToByteArray().size, 32))
  return out
}

private fun i64le(value: Long): ByteArray = ByteArray(8) { (value ushr (8 * it)).toByte() }

private fun signedBody(publicKey: ByteArray, nonce: ByteArray, notAfter: Long): ByteArray =
  byteArrayOf(0xB8.toByte()) + publicKey + nonce + i64le(notAfter)

private fun signedRecord(
  seed: ByteArray = DEVICE_SEED,
  publicKey: ByteArray = DEVICE_KEY,
  nonce: ByteArray = NONCE,
  notAfter: Long = NOT_AFTER,
): ByteArray {
  val body = signedBody(publicKey, nonce, notAfter)
  val signature = requireNotNull(ed25519Sign(seed, label32(LABEL) + body))
  return body + signature
}

private fun recordUri(record: ByteArray): String = "popopx://pair?v=1&d=" + base64UrlEncode(record)

private fun rejected(result: PopopxPecsOfferResult): PopopxPecsOfferResult.Rejected {
  assertIs<PopopxPecsOfferResult.Rejected>(result)
  return result
}

private fun validateUri(uri: String, now: Long = 0L, expectedKey: ByteArray? = null) =
  popopxPecsOfferValidate(uri.encodeToByteArray(), PopopxPecsOfferInputLayer.URI_BYTES, now, expectedKey)

private fun validateValue(value: ByteArray, now: Long = 0L, expectedKey: ByteArray? = null) =
  popopxPecsOfferValidate(value, PopopxPecsOfferInputLayer.GATT_CHARACTERISTIC_BYTES, now, expectedKey)

private fun validateRecord(record: ByteArray, now: Long = 0L, expectedKey: ByteArray? = null) =
  popopxPecsOfferValidate(record, PopopxPecsOfferInputLayer.SIGNED_OFFER_BYTES, now, expectedKey)

class PopopxPecsOfferContractTest {
  @Test
  fun theCanonicalUriValidatesAndKeepsItsThreeRepresentationsDistinct() {
    val uri = recordUri(signedRecord())
    val result = validateUri(uri)
    assertIs<PopopxPecsOfferResult.Valid>(result)
    val parsed = result.parsed
    assertContentEquals(uri.encodeToByteArray(), parsed.rawInput)
    assertEquals(uri, parsed.uriText)
    assertEquals(uri.substringAfter("&d="), parsed.encodedPayload)
    assertEquals(POPOPX_PECS_PAIR_OFFER_BYTES, parsed.decodedRecord.size)
    assertContentEquals(DEVICE_KEY, parsed.publicKey)
    assertContentEquals(NONCE, parsed.nonce)
    assertEquals(NOT_AFTER, parsed.notAfterSeconds)
    // The verified offer and the parse-only bytes are different states with the same content.
    assertContentEquals(DEVICE_KEY, result.offer.devicePublicKey)
    assertContentEquals(parsed.decodedRecord, result.offer.encoded())
    assertEquals(result.offer.binding.pairingIdHex, parsed.publicKey.let { result.offer.binding.pairingIdHex })
  }

  @Test
  fun expiryIsStrictAtSecondPrecision() {
    val uri = recordUri(signedRecord(notAfter = NOT_AFTER))
    assertIs<PopopxPecsOfferResult.Valid>(validateUri(uri, now = NOT_AFTER))
    val expired = rejected(validateUri(uri, now = NOT_AFTER + 1))
    assertEquals(PopopxPecsOfferError.OFFER_EXPIRED, expired.error)
    assertEquals(PopopxPecsOfferStage.EXPIRY, expired.stage)
    assertEquals(-7, expired.error.coreRc)
    // A zero clock disables the expiry check, exactly like `now_s == 0` in the C core.
    assertIs<PopopxPecsOfferResult.Valid>(validateUri(uri, now = 0))
    // not_after == 0 means "no expiry" at any clock.
    assertIs<PopopxPecsOfferResult.Valid>(validateUri(recordUri(signedRecord(notAfter = 0)), now = Long.MAX_VALUE))
  }

  @Test
  fun theLiveWindowAgreesWithThePipelineBoundary() {
    val offer = requireNotNull(PopopxPecsPairOffer.decode(signedRecord()))
    assertTrue(offer.isLive(NOT_AFTER * 1000L), "now == not_after is still live")
    assertTrue(offer.isLive(NOT_AFTER * 1000L + 999L), "same integer second")
    assertTrue(!offer.isLive((NOT_AFTER + 1) * 1000L), "one whole second past is stale")
    val never = requireNotNull(PopopxPecsPairOffer.decode(signedRecord(notAfter = 0)))
    assertTrue(never.isLive(Long.MAX_VALUE))
    // not_after = INT64_MAX must not overflow the millisecond conversion.
    val max = requireNotNull(PopopxPecsPairOffer.decode(signedRecord(notAfter = Long.MAX_VALUE)))
    assertTrue(max.isLive(System.currentTimeMillis()))
  }

  @Test
  fun theLiteralPrefixRejectsAliasesCaseAndInjectedParameters() {
    val canonical = recordUri(signedRecord())
    val payload = canonical.substringAfter("&d=")
    fun mustReject(uri: String, detail: PopopxPecsOfferDetail) {
      val result = rejected(validateUri(uri))
      assertEquals(PopopxPecsOfferError.OFFER_URI_INVALID, result.error, uri.take(48))
      assertEquals(PopopxPecsOfferStage.PARSE, result.stage)
      assertEquals(-1, result.error.coreRc)
      assertEquals(detail, result.detail, uri.take(48))
    }
    mustReject("popopx://device-pair?v=1&d=$payload", PopopxPecsOfferDetail.INVALID_PREFIX)
    mustReject("https://pair?v=1&d=$payload", PopopxPecsOfferDetail.INVALID_PREFIX)
    mustReject("POPOPX://pair?v=1&d=$payload", PopopxPecsOfferDetail.INVALID_PREFIX)
    mustReject(" popopx://pair?v=1&d=$payload", PopopxPecsOfferDetail.INVALID_PREFIX)
    mustReject("\uFEFF" + canonical, PopopxPecsOfferDetail.INVALID_PREFIX)
    mustReject("\u200B" + canonical, PopopxPecsOfferDetail.INVALID_PREFIX)
    mustReject("popopx://pair?d=$payload&v=1", PopopxPecsOfferDetail.INVALID_PREFIX)
    mustReject("popopx://pair?v=1&v=1&d=$payload", PopopxPecsOfferDetail.INVALID_PARAMETER)
    mustReject("popopx://pair?v=2&d=$payload", PopopxPecsOfferDetail.UNSUPPORTED_VERSION)
    mustReject("popopx://pair?v=0&d=$payload", PopopxPecsOfferDetail.UNSUPPORTED_VERSION)
  }

  @Test
  fun theBase64urlStageReproducesTheCoreOrder() {
    val canonical = recordUri(signedRecord())
    val payload = canonical.substringAfter("&d=")
    val prefix = "popopx://pair?v=1&d="

    // `len % 4 == 1` fires before the bound: three appended chars make 165, still ARG (-1).
    val modOne = rejected(validateUri(prefix + payload + "AAA"))
    assertEquals(PopopxPecsOfferError.OFFER_URI_INVALID, modOne.error)
    assertEquals(-1, modOne.error.coreRc)

    // The bound fires before the alphabet: `&x=1` is outside the alphabet, yet the answer is -5.
    val unknownParam = rejected(validateUri(prefix + payload + "&x=1"))
    assertEquals(PopopxPecsOfferError.OFFER_INPUT_TOO_LONG, unknownParam.error)
    assertEquals(-5, unknownParam.error.coreRc)
    val duplicateD = rejected(validateUri(prefix + payload + "&d=" + payload))
    assertEquals(PopopxPecsOfferError.OFFER_INPUT_TOO_LONG, duplicateD.error)
    val newline = rejected(validateUri(prefix + payload + "\n"))
    assertEquals(PopopxPecsOfferError.OFFER_INPUT_TOO_LONG, newline.error, "a trailing newline overruns the bound first")
    val padding = rejected(validateUri(prefix + payload + "=="))
    assertEquals(PopopxPecsOfferError.OFFER_INPUT_TOO_LONG, padding.error)

    // Same length, bad byte: the alphabet rejects with -1.
    val plus = payload.toCharArray().also { it[10] = '+' }.concatToString()
    assertEquals(PopopxPecsOfferError.OFFER_URI_INVALID, rejected(validateUri(prefix + plus)).error)
    val slash = payload.toCharArray().also { it[10] = '/' }.concatToString()
    assertEquals(PopopxPecsOfferError.OFFER_URI_INVALID, rejected(validateUri(prefix + slash)).error)
    val percent = payload.toCharArray().also { it[10] = '%' }.concatToString()
    assertEquals(PopopxPecsOfferError.OFFER_URI_INVALID, rejected(validateUri(prefix + percent)).error)
    val bang = payload.toCharArray().also { it[10] = '!' }.concatToString()
    assertEquals(PopopxPecsOfferError.OFFER_URI_INVALID, rejected(validateUri(prefix + bang)).error)
  }

  @Test
  fun theDecodeStageSplitsLengthFromMagic() {
    val short = rejected(validateRecord(signedRecord().copyOfRange(0, 120)))
    assertEquals(PopopxPecsOfferError.OFFER_PAYLOAD_INVALID, short.error)
    assertEquals(PopopxPecsOfferStage.PARSE, short.stage)
    assertEquals(-12, short.error.coreRc)

    val wrongMagic = signedRecord().copyOf().also { it[0] = 0xB9.toByte() }
    val magic = rejected(validateRecord(wrongMagic))
    assertEquals(PopopxPecsOfferError.OFFER_PAYLOAD_INVALID, magic.error)
    assertEquals(PopopxPecsOfferStage.DECODE, magic.stage)

    // A wrong magic never reaches the signature stage even though the signature is broken too.
    val both = rejected(validateUri(recordUri(wrongMagic)))
    assertEquals(PopopxPecsOfferStage.DECODE, both.stage)
    assertEquals(PopopxPecsOfferDetail.INVALID_MAGIC, both.detail)
  }

  @Test
  fun everySignedFieldIsLoadBearing() {
    val record = signedRecord()
    fun tampered(index: Int) = record.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
    fun flipped(index: Int) = rejected(validateRecord(tampered(index)))
    for (index in intArrayOf(1, 33, 49, 120)) {
      val result = flipped(index)
      assertEquals(-12, result.error.coreRc, "byte $index")
      val keyStaysEligible =
        index != 1 ||
          popopxPecsIdentityEligible(tampered(index).copyOfRange(1, 33)) is
            PopopxPecsIdentityVerdict.Eligible
      if (keyStaysEligible) {
        assertEquals(PopopxPecsOfferError.OFFER_SIGNATURE_INVALID, result.error, "byte $index")
        assertEquals(PopopxPecsOfferStage.SIGNATURE, result.stage, "byte $index")
      } else {
        // Byte 1 is both signed material and an identity intake: Round I-B1's Strategy 2 gate
        // refuses a flipped encoding that is no longer an eligible Ed25519 identity before the
        // signature is even checked.
        assertEquals(PopopxPecsOfferError.OFFER_IDENTITY_INELIGIBLE, result.error, "byte $index")
        assertEquals(PopopxPecsOfferStage.IDENTITY, result.stage, "byte $index")
        assertEquals(PopopxPecsOfferDetail.IDENTITY_INELIGIBLE, result.detail, "byte $index")
      }
    }
  }

  @Test
  fun identityPinningRejectsAKnownDeviceMismatchOnly() {
    val uri = recordUri(signedRecord())
    assertIs<PopopxPecsOfferResult.Valid>(validateUri(uri, expectedKey = DEVICE_KEY))
    val mismatch = rejected(validateUri(uri, expectedKey = OTHER_KEY))
    assertEquals(PopopxPecsOfferError.OFFER_IDENTITY_MISMATCH, mismatch.error)
    assertEquals(PopopxPecsOfferStage.IDENTITY, mismatch.stage)
    assertEquals(0, mismatch.error.coreRc, "the core accepts; the client pinning stage rejects")
    // No known key means no pinning (first pairing).
    assertIs<PopopxPecsOfferResult.Valid>(validateUri(uri, expectedKey = null))
  }

  @Test
  fun theCharacteristicFramingDistinguishesNotReadyFromValueInvalid() {
    val empty = rejected(validateValue(ByteArray(0)))
    assertEquals(PopopxPecsOfferError.OFFER_URI_INVALID, empty.error)
    assertEquals(PopopxPecsOfferStage.FRAMING, empty.stage)
    assertEquals(PopopxPecsOfferDetail.NOT_READY, empty.detail)
    assertEquals(-1, empty.error.coreRc)

    val nul = rejected(validateValue(recordUri(signedRecord()).encodeToByteArray() + byteArrayOf(0)))
    assertEquals(PopopxPecsOfferError.OFFER_VALUE_INVALID, nul.error)
    assertEquals(null, nul.error.coreRc)

    val nulInside = rejected(validateValue(recordUri(signedRecord()).encodeToByteArray().copyOf().also { it[30] = 0 }))
    assertEquals(PopopxPecsOfferError.OFFER_VALUE_INVALID, nulInside.error)

    val tooLong = rejected(validateValue(("popopx://pair?v=1&d=" + "A".repeat(280)).encodeToByteArray()))
    assertEquals(PopopxPecsOfferError.OFFER_INPUT_TOO_LONG, tooLong.error)
    assertEquals(-5, tooLong.error.coreRc)

    // The exact same bytes are framing-clean at the URI layer only when they carry no NUL.
    assertIs<PopopxPecsOfferResult.Valid>(validateValue(recordUri(signedRecord()).encodeToByteArray()))
  }

  @Test
  fun rawValueBytesAreNeverTrimmedNormalizedOrDecoded() {
    val uri = recordUri(signedRecord())
    val bytes = uri.encodeToByteArray()
    assertIs<PopopxPecsOfferResult.Valid>(validateValue(bytes))
    // A raw byte flipped in the payload must fail, not be repaired by re-encoding heuristics.
    val damaged = bytes.copyOf().also { it[30] = (it[30].toInt() xor 1).toByte() }
    assertIs<PopopxPecsOfferResult.Rejected>(validateValue(damaged))
    // The parsed view echoes the exact bytes it was handed.
    val valid = validateValue(bytes) as PopopxPecsOfferResult.Valid
    assertContentEquals(bytes, valid.parsed.rawInput)
  }

  @Test
  fun theLegacyFromUriHelperIsTheStrictParserNow() {
    val canonical = recordUri(signedRecord())
    assertNotNull(PopopxPecsPairOffer.fromUri(canonical))
    assertNull(PopopxPecsPairOffer.fromUri(canonical.replace("popopx://pair?", "popopx://device-pair?")))
    assertNull(PopopxPecsPairOffer.fromUri(" $canonical"))
    assertNull(PopopxPecsPairOffer.fromUri("\uFEFF$canonical"))
    assertNull(PopopxPecsPairOffer.fromUri("popopx://pair?d=" + canonical.substringAfter("&d=") + "&v=1"))
    assertNull(PopopxPecsPairOffer.fromUri("popopx://pair?v=2&d=" + canonical.substringAfter("&d=")))
  }
}
