package chat.popopx.common.embedded

import chat.popopx.common.crypto.ED25519_PUBLIC_BYTES
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.hexEncode
import chat.popopx.common.crypto.sha256

/**
 * PECS v1.2.1 binary pairing wire, the phone-side mirror of `core/pairing.c`:
 *
 * - the 121-byte offer is `0xB8 | peer_pub[32] | nonce[16] | i64le(not_after) | Ed25519 sig[64]`;
 * - the self-signature covers an 89-byte message: a zero-padded 32-byte
 *   `"POPOPX-PECS-PAIR-v1"` label followed by the 57-byte signed payload
 *   (`0xB8 | peer_pub | nonce | i64le(not_after)`);
 * - `pairing_id = SHA-256` of that 89-byte message, `offer_nonce_hash =
 *   SHA-256(label32("POPOPX-PECS-PAIR-NONCE-v1") || nonce)`; both ride the signed grant so a
 *   captured offer cannot be replayed across a device reboot.
 *
 * The offer carries no version byte: the URI (`popopx://pair?v=1&d=…`) fixes the version, exactly
 * like `PECS_PAIR_URI_PREFIX` in the embedded SDK.
 */

const val POPOPX_PECS_PAIR_MAGIC = 0xB8
const val POPOPX_PECS_PAIR_OFFER_BYTES = 121
const val POPOPX_PECS_PAIR_SIGNED_BYTES = 57
const val POPOPX_PECS_PAIR_NONCE_BYTES = 16
const val POPOPX_PECS_PAIR_LABEL = "POPOPX-PECS-PAIR-v1"
const val POPOPX_PECS_PAIR_NONCE_LABEL = "POPOPX-PECS-PAIR-NONCE-v1"

/** The C SDK zero-pads a label into a 32-byte field (`memset(msg, 0, 32)` then memcpy). */
internal fun popopxPecsLabel32(label: String): ByteArray {
  val out = ByteArray(32)
  val bytes = label.encodeToByteArray()
  bytes.copyInto(out, endIndex = minOf(bytes.size, 32))
  return out
}

private fun popopxPecsI64Le(value: Long): ByteArray {
  val out = ByteArray(8)
  for (i in 0 until 8) out[i] = (value ushr (8 * i)).toByte()
  return out
}

/** `0xB8 | peer_pub | nonce | i64le(not_after)`, the 57 bytes the device signs. */
internal fun popopxPecsPairSignedPayload(publicKey: ByteArray, nonce: ByteArray, notAfterSeconds: Long): ByteArray {
  val out = ByteArray(POPOPX_PECS_PAIR_SIGNED_BYTES)
  out[0] = POPOPX_PECS_PAIR_MAGIC.toByte()
  publicKey.copyInto(out, destinationOffset = 1)
  nonce.copyInto(out, destinationOffset = 33)
  popopxPecsI64Le(notAfterSeconds).copyInto(out, destinationOffset = 49)
  return out
}

/** The 89-byte self-signature preimage: `label32("POPOPX-PECS-PAIR-v1") || signed payload`. */
internal fun popopxPecsPairSignedMessage(publicKey: ByteArray, nonce: ByteArray, notAfterSeconds: Long): ByteArray =
  popopxPecsLabel32(POPOPX_PECS_PAIR_LABEL) + popopxPecsPairSignedPayload(publicKey, nonce, notAfterSeconds)

/**
 * The two digests a v1.2.1 grant binds. Hex forms are stored/sent; the pairing id is what the C
 * SDK compares against its live offer, the nonce hash is the second OR-match slot of the replay
 * ring (`pair_used_contains()`).
 */
class PopopxPecsChallengeBinding private constructor(
  val pairingIdHex: String,
  val offerNonceHashHex: String,
) {
  override fun equals(other: Any?): Boolean =
    other is PopopxPecsChallengeBinding &&
      pairingIdHex == other.pairingIdHex &&
      offerNonceHashHex == other.offerNonceHashHex

  override fun hashCode(): Int = 31 * pairingIdHex.hashCode() + offerNonceHashHex.hashCode()

  override fun toString(): String = "PopopxPecsChallengeBinding($pairingIdHex, $offerNonceHashHex)"

  companion object {
    /** Null unless [publicKey] is 32 bytes and [nonce] is the 16-byte one-time challenge. */
    fun create(publicKey: ByteArray, nonce: ByteArray, notAfterSeconds: Long = 0L): PopopxPecsChallengeBinding? {
      if (publicKey.size != ED25519_PUBLIC_BYTES) return null
      if (nonce.size != POPOPX_PECS_PAIR_NONCE_BYTES) return null
      val pairingId = sha256(popopxPecsPairSignedMessage(publicKey, nonce, notAfterSeconds))
      val nonceHash = sha256(popopxPecsLabel32(POPOPX_PECS_PAIR_NONCE_LABEL) + nonce)
      return PopopxPecsChallengeBinding(hexEncode(pairingId), hexEncode(nonceHash))
    }
  }
}

/**
 * A verified 121-byte device offer. Decoding never trusts the bytes it carries: the self-signature
 * is checked with the embedded `peer_pub` before any field is exposed, and expiry is a separate
 * caller decision ([isLive]) — a stale QR is still a well-formed signed statement.
 */
class PopopxPecsPairOffer private constructor(
  val devicePublicKey: ByteArray,
  val nonce: ByteArray,
  /** Seconds since the Unix epoch; `0` means "no expiry", the schema's null. */
  val notAfterSeconds: Long,
) {
  val nonceHex: String get() = hexEncode(nonce)

  val deviceId: String get() = popopxPecsDeviceId(devicePublicKey)

  val binding: PopopxPecsChallengeBinding
    get() = PopopxPecsChallengeBinding.create(devicePublicKey, nonce, notAfterSeconds)
      ?: error("offer fields are validated on decode")

  /** The C expiry rule at second precision: stale only once `now_s` has passed `not_after`. */
  fun isLive(nowMs: Long): Boolean =
    notAfterSeconds == 0L || nowMs / 1000L <= notAfterSeconds

  /** Re-encodes the signed statement; the signature bytes are carried by [signature]. */
  fun signedMessage(): ByteArray = popopxPecsPairSignedMessage(devicePublicKey, nonce, notAfterSeconds)

  var signature: ByteArray = EMPTY_SIGNATURE
    private set

  /** The full 121-byte wire form (payload + signature), as `popopx_pair_offer_uri()` encodes it. */
  fun encoded(): ByteArray =
    popopxPecsPairSignedPayload(devicePublicKey, nonce, notAfterSeconds) + signature

  companion object {
    private val EMPTY_SIGNATURE = ByteArray(64)

    /**
     * Decode + verify. Null on a wrong length, a non-`0xB8` magic or a bad Ed25519 self-signature
     * — the same three refusals `popopx_pair_offer_decode()` makes (`POPOPX_ERR_CREDENTIAL`).
     */
    fun decode(bytes: ByteArray): PopopxPecsPairOffer? {
      if (bytes.size != POPOPX_PECS_PAIR_OFFER_BYTES) return null
      if (bytes[0] != POPOPX_PECS_PAIR_MAGIC.toByte()) return null
      val publicKey = bytes.copyOfRange(1, 33)
      if (popopxPecsIdentityEligible(publicKey) !is PopopxPecsIdentityVerdict.Eligible) return null
      val nonce = bytes.copyOfRange(33, 49)
      var notAfter = 0L
      for (i in 0 until 8) notAfter = notAfter or ((bytes[49 + i].toLong() and 0xFF) shl (8 * i))
      val signature = bytes.copyOfRange(POPOPX_PECS_PAIR_SIGNED_BYTES, POPOPX_PECS_PAIR_OFFER_BYTES)
      val message = popopxPecsPairSignedMessage(publicKey, nonce, notAfter)
      // Shared-core verifier; an unreachable core fails closed exactly like a bad signature.
      if (popopxPecsEd25519Verify(publicKey, message, signature) != PopopxPecsVerifyVerdict.Valid) {
        return null
      }
      return PopopxPecsPairOffer(publicKey, nonce, notAfter).also { it.signature = signature }
    }

    /**
     * Rebuild the offer shell a stored record needs for a session (device key + nonce only; the
     * session reads nothing else). The record was persisted from a verified offer, so there is no
     * signature to re-check here — decoding arbitrary bytes must still go through [decode].
     */
    fun fromRecord(publicKey: ByteArray, nonce: ByteArray, notAfterSeconds: Long): PopopxPecsPairOffer? {
      if (publicKey.size != ED25519_PUBLIC_BYTES) return null
      if (nonce.size != POPOPX_PECS_PAIR_NONCE_BYTES) return null
      return PopopxPecsPairOffer(publicKey, nonce, notAfterSeconds)
    }

    /**
     * Parse the canonical `popopx://pair?v=1&d=<base64url(121)>` URI through the strict contract
     * pipeline ([popopxPecsOfferValidate]): literal case-sensitive prefix, C-ordered base64url,
     * exactly 121 decoded bytes, magic, signature. Clockless — an expired-but-well-signed URI is
     * still a well-formed offer here; expiry is the caller's [isLive] decision or the clocked
     * GATT pipeline's. Host aliases, trimming, parameter reordering and padding are all rejected,
     * exactly like `popopx_pair_offer_from_uri()`.
     */
    fun fromUri(text: String): PopopxPecsPairOffer? =
      when (val result = popopxPecsOfferValidate(text.encodeToByteArray(), PopopxPecsOfferInputLayer.URI_BYTES, 0)) {
        is PopopxPecsOfferResult.Valid -> result.offer
        is PopopxPecsOfferResult.Rejected -> null
      }

    /** The pipeline already verified this record; construct without a second signature check. */
    internal fun verified(
      publicKey: ByteArray,
      nonce: ByteArray,
      notAfterSeconds: Long,
      signature: ByteArray,
    ): PopopxPecsPairOffer = PopopxPecsPairOffer(publicKey, nonce, notAfterSeconds).also { it.signature = signature }
  }
}

// MARK: - identifiers

/** `POPX-XXXX-XXXX-XXXX-XXXX`: Crockford base32 over the first 16 characters of SHA-256(key). */
fun popopxPecsDeviceId(publicKey: ByteArray): String {
  val alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
  val digest = sha256(publicKey)
  val out = StringBuilder(16)
  var buffer = 0
  var bitCount = 0
  for (byte in digest) {
    buffer = (buffer shl 8) or (byte.toInt() and 0xFF)
    bitCount += 8
    while (bitCount >= 5) {
      bitCount -= 5
      out.append(alphabet[(buffer ushr bitCount) and 31])
      buffer = buffer and ((1 shl bitCount) - 1)
    }
    if (out.length >= 16) break
  }
  return "POPX-" + out.chunked(4).joinToString("-")
}

/**
 * `popopx_node_id(ed_pub)` from `identity.c`: the first 8 bytes of SHA-256(pub) read as a
 * little-endian u64 — the D2D source/destination id of the device.
 */
fun popopxPecsNodeId(publicKey: ByteArray): Long {
  val digest = sha256(publicKey)
  var node = 0L
  for (i in 0 until 8) node = node or ((digest[i].toLong() and 0xFF) shl (8 * i))
  return node
}

/** `popopx://pair?v=1&d=<base64url(offer)>`, the exact URI shape the firmware prints. */
fun popopxPecsPairUri(offer: PopopxPecsPairOffer): String =
  "popopx://pair?v=1&d=" + base64UrlEncode(offer.encoded())
