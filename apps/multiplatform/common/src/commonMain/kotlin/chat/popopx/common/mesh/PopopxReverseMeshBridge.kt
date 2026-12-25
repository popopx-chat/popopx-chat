package chat.popopx.common.mesh

import chat.popopx.common.crypto.chacha20Poly1305Open
import chat.popopx.common.crypto.chacha20Poly1305Seal
import chat.popopx.common.crypto.randomBytes
import java.math.BigDecimal
import java.util.Base64
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters

object PopopxReverseMeshBridgeLimits {
  const val SCHEMA_VERSION: Int = 1
  const val DEFAULT_TTL_SEC: Int = 1800
  const val MAX_TTL_SEC: Int = 7200
  const val MIN_TTL_SEC: Int = 1
  const val CLOCK_SKEW_MS: Long = 300_000L
  const val MAX_BEACONS: Int = 128
  const val MAX_REPLAY_ENTRIES: Int = 512
  const val MAX_REGISTRATIONS_PER_WINDOW: Int = 10
  const val MAX_CARRIERS_PER_BEACON_WINDOW: Int = 20
  const val RATE_WINDOW_MS: Long = 60_000L
  const val MAX_CARRIER_TEXT_BYTES: Int = 8192
  const val MAX_ACK_TEXT_BYTES: Int = 1024
  const val MAX_REGISTRATION_TEXT_BYTES: Int = 8192
  const val MAX_GRANT_TEXT_BYTES: Int = 4096
  const val MAX_NACK_TEXT_BYTES: Int = 1024
  const val REFRESH_LEAD_SECONDS: Int = 300
  const val MAX_CIPHERTEXT_BYTES: Int = 4096
  const val MAX_PLAINTEXT_BYTES: Int = 4035
  const val MAX_MESSAGE_ID_BYTES: Int = 128
  const val MAX_PACKET_ID_BYTES: Int = 128
  const val MAX_RELAY_ADDRESS_BYTES: Int = 512
  const val MAX_QUEUE_ID_BYTES: Int = 512
  const val MAX_FULL_LINK_BYTES: Int = 2_400
  const val MESH_HOP_TTL: Int = 5
  const val BEACON_NONCE_BYTES: Int = 16
  const val PUBLIC_KEY_BYTES: Int = 32
}

enum class PopopxMeshReverseError(val code: String) {
  UNAUTHORIZED_SENDER("reverse_unauthorized_sender"),
  INVALID_REGISTRATION("reverse_invalid_registration"),
  INVALID_VERSION("reverse_invalid_version"),
  INVALID_BEACON_ID("reverse_invalid_beacon_id"),
  INVALID_PUBLIC_KEY("reverse_invalid_public_key"),
  INVALID_NONCE("reverse_invalid_nonce"),
  INVALID_TTL("reverse_invalid_ttl"),
  STALE_REGISTRATION("reverse_stale_registration"),
  REPLAYED_NONCE("reverse_replayed_nonce"),
  RATE_LIMITED("reverse_rate_limited"),
  UNKNOWN_BEACON("reverse_unknown_beacon"),
  EXPIRED_BEACON("reverse_expired_beacon"),
  BEACON_OWNED_BY_OTHER_PEER("reverse_beacon_owned_by_other_peer"),
  INVALID_CARRIER("reverse_invalid_carrier"),
  INVALID_CARRIER_CIPHERTEXT("reverse_invalid_ciphertext"),
  REPLAYED_CARRIER("reverse_replayed_carrier"),
  INVALID_ACK("reverse_invalid_ack"),
  INVALID_REPLY_BEACON("reverse_invalid_reply_beacon"),
  INVALID_PAYLOAD("reverse_invalid_payload"),
  OVERSIZED("reverse_oversized"),
  CRYPTO_FAILED("reverse_crypto_failed"),
  CLEANUP_FAILED("reverse_cleanup_failed"),
  DELIVERY_FAILED("reverse_delivery_failed"),
}

class PopopxMeshReverseException(val error: PopopxMeshReverseError) : Exception(error.code) {
  fun asFailure(): Result<Nothing> = Result.failure(this)

  override fun equals(other: Any?): Boolean = other is PopopxMeshReverseException && other.error == error

  override fun hashCode(): Int = error.hashCode()
}

internal fun PopopxMeshReverseError.fail(): Result<Nothing> = Result.failure(PopopxMeshReverseException(this))

interface PopopxReverseMeshEngineListener {
  suspend fun onReverseRegistration(senderMeshPublicKeyHex: String, frameText: String, hopCount: Int): Boolean

  suspend fun onReverseCarrier(
    senderMeshPublicKeyHex: String,
    envelopeId: String,
    carrierText: String,
    hopCount: Int,
  ): Boolean

  suspend fun onReverseDeliveryAck(senderMeshPublicKeyHex: String, messageId: String)

  suspend fun onReverseBridgeAck(
    senderMeshPublicKeyHex: String,
    envelopeId: String,
    carrierText: String,
    hopCount: Int,
  ): Boolean = false

  suspend fun onReverseAck(
    senderMeshPublicKeyHex: String,
    envelopeId: String,
    carrierText: String,
    hopCount: Int,
  ): Boolean = false

  suspend fun onBridgeForwarded(
    messageId: String,
    packetId: String,
    sourceMeshPublicKeyHex: String?,
  ): Boolean = false

  suspend fun onReverseBeaconGrant(
    senderMeshPublicKeyHex: String,
    frameText: String,
    hopCount: Int,
  ): Boolean = false

  suspend fun onReverseBeaconNack(
    senderMeshPublicKeyHex: String,
    frameText: String,
    hopCount: Int,
  ): Boolean = false
}

object PopopxReverseMeshBridgeWire {
  const val REGISTRATION_PREFIX: String = "PPXREV1_REG:"
  const val CARRIER_PREFIX: String = "PPXREV1:"
  const val ACK_PREFIX: String = "PPXREV1_ACK:"
  const val GRANT_PREFIX: String = "PPXREV1_REG_ACK:"
  const val NACK_PREFIX: String = "PPXREV1_REG_NACK:"
  const val REGISTRATION_KEY: String = PopopxMeshAdvancedSettings.TRUSTED_REVERSE_BRIDGE_KEY_PREFIX
  const val ALLOW_PEER_KEY: String = PopopxMeshAdvancedSettings.ALLOW_REVERSE_BRIDGE_PEER_KEY_PREFIX
}

data class PopopxNormalizedBoundaryAck(
  val canonicalText: String,
  val fallback: Boolean,
)

/**
 * Runtime/SMP boundary tolerance for control ACKs carrying a trailing `fallback=0|1` marker or
 * surrounding whitespace. The strict codecs remain untouched; only the wire boundary normalizes
 * and re-encodes the canonical payload.
 */
object PopopxAckBoundaryNormalizer {
  private val FALLBACK_SUFFIX = Regex("""(?:[\s;|,]+)fallback=(0|1)\s*$""")

  private fun stripFallback(raw: String): Pair<String, Boolean> {
    var text = raw.trim()
    var fallback = false
    while (true) {
      val match = FALLBACK_SUFFIX.find(text) ?: break
      if (match.groupValues[1] == "1") fallback = true
      text = text.substring(0, match.range.first).trimEnd()
    }
    return text to fallback
  }

  fun normalizeBridgeAck(raw: String): PopopxNormalizedBoundaryAck? {
    val (text, fallback) = stripFallback(raw)
    val ack = PopopxMeshBridgeAck.decode(text) ?: return null
    val canonical = ack.encodedText() ?: return null
    return PopopxNormalizedBoundaryAck(canonical, fallback)
  }

  fun normalizeReverseAck(raw: String): PopopxNormalizedBoundaryAck? {
    val (text, fallback) = stripFallback(raw)
    val ack = PopopxReverseMeshBridgeCodec.decodeAck(text) ?: return null
    val canonical = PopopxReverseMeshBridgeCodec.encodeAck(ack) ?: return null
    return PopopxNormalizedBoundaryAck(canonical, fallback)
  }
}

data class PopopxReverseRegistration(
  val v: Int = PopopxReverseMeshBridgeLimits.SCHEMA_VERSION,
  val beaconId: String,
  val islandPub: ByteArray,
  val issuedAt: Long,
  val nonce: ByteArray,
  val ttlSec: Int = PopopxReverseMeshBridgeLimits.DEFAULT_TTL_SEC,
) {
  override fun equals(other: Any?): Boolean =
    other is PopopxReverseRegistration &&
      other.v == v &&
      other.beaconId == beaconId &&
      other.islandPub.contentEquals(islandPub) &&
      other.issuedAt == issuedAt &&
      other.nonce.contentEquals(nonce) &&
      other.ttlSec == ttlSec

  override fun hashCode(): Int {
    var result = v
    result = 31 * result + beaconId.hashCode()
    result = 31 * result + islandPub.contentHashCode()
    result = 31 * result + issuedAt.hashCode()
    result = 31 * result + nonce.contentHashCode()
    result = 31 * result + ttlSec
    return result
  }
}

data class PopopxReverseReplyBeacon(
  val v: Int = PopopxReverseMeshBridgeLimits.SCHEMA_VERSION,
  val beaconId: String,
  val islandPub: ByteArray,
  val expiresAt: Long,
  val relayAddress: String,
  val queueId: String,
  val fullInvitationLink: String? = null,
) {
  fun isUnexpired(nowMillis: Long): Boolean = expiresAt > nowMillis

  fun isExpired(nowMillis: Long): Boolean = expiresAt <= nowMillis

  val isStructurallyValid: Boolean
    get() = v == PopopxReverseMeshBridgeLimits.SCHEMA_VERSION &&
      PopopxReverseMeshBridgeCodec.isValidBeaconId(beaconId) &&
      PopopxReverseMeshBridgeCodec.isValidRelayAddress(relayAddress.trim()) &&
      PopopxReverseMeshBridgeCodec.isValidQueueId(queueId.trim()) &&
      PopopxReverseMeshBridgeCodec.isValidCurvePublicKeyBytes(islandPub) &&
      PopopxReverseMeshBridgeCodec.isValidFullInvitationLink(
        fullInvitationLink,
        relayAddress.trim(),
        queueId.trim(),
      )

  fun isValid(nowMillis: Long): Boolean = isStructurallyValid && expiresAt > nowMillis

  val deliveryHeader: PopopxMeshSMPDeliveryHeader?
    get() {
      if (!isStructurallyValid) return null
      val relay = relayAddress.trim()
      val queue = queueId.trim()
      val fullLink = fullInvitationLink?.trim()
      if (fullLink != null) return PopopxMeshBridgeHeaderBuilder.header(fullLink)
      return PopopxMeshSMPDeliveryHeader(
        relayAddress = relay,
        recipientKey = queue,
        queueID = queue,
      ).takeIf { it.isValid }
    }

  override fun equals(other: Any?): Boolean =
    other is PopopxReverseReplyBeacon &&
      other.v == v &&
      other.beaconId == beaconId &&
      other.islandPub.contentEquals(islandPub) &&
      other.expiresAt == expiresAt &&
      other.relayAddress == relayAddress &&
      other.queueId == queueId &&
      other.fullInvitationLink == fullInvitationLink

  override fun hashCode(): Int {
    var result = v
    result = 31 * result + beaconId.hashCode()
    result = 31 * result + islandPub.contentHashCode()
    result = 31 * result + expiresAt.hashCode()
    result = 31 * result + relayAddress.hashCode()
    result = 31 * result + queueId.hashCode()
    result = 31 * result + (fullInvitationLink?.hashCode() ?: 0)
    return result
  }
}

data class PopopxReverseBridgePayload(
  val text: String,
  val replyBeacon: PopopxReverseReplyBeacon? = null,
  val senderMeshPubKey: String? = null,
  val islandMeshPubKey: String? = null,
)

data class PopopxReverseCarrier(
  val v: Int = PopopxReverseMeshBridgeLimits.SCHEMA_VERSION,
  val beaconId: String,
  val messageId: String,
  val packetId: String,
  val ciphertext: ByteArray,
  val sharedMsgId: String? = null,
) {
  override fun equals(other: Any?): Boolean =
    other is PopopxReverseCarrier &&
      other.v == v &&
      other.beaconId == beaconId &&
      other.messageId == messageId &&
      other.packetId == packetId &&
      other.ciphertext.contentEquals(ciphertext) &&
      other.sharedMsgId == sharedMsgId

  override fun hashCode(): Int {
    var result = v
    result = 31 * result + beaconId.hashCode()
    result = 31 * result + messageId.hashCode()
    result = 31 * result + packetId.hashCode()
    result = 31 * result + ciphertext.contentHashCode()
    result = 31 * result + (sharedMsgId?.hashCode() ?: 0)
    return result
  }
}

data class PopopxReverseAck(
  val v: Int = PopopxReverseMeshBridgeLimits.SCHEMA_VERSION,
  val beaconId: String,
  val messageId: String,
  val delivered: Boolean,
)

data class PopopxReverseOpened(
  val text: String,
  val senderPublicKey: ByteArray,
) {
  override fun equals(other: Any?): Boolean =
    other is PopopxReverseOpened &&
      other.text == text &&
      other.senderPublicKey.contentEquals(senderPublicKey)

  override fun hashCode(): Int = 31 * text.hashCode() + senderPublicKey.contentHashCode()
}

object PopopxReverseMeshBridgeCrypto {
  const val VERSION: Int = 1
  const val SENDER_KEY_BYTES: Int = PopopxReverseMeshBridgeLimits.PUBLIC_KEY_BYTES
  const val NONCE_BYTES: Int = 12
  const val TAG_BYTES: Int = 16
  const val HEADER_BYTES: Int = 1 + SENDER_KEY_BYTES
  const val OVERHEAD_BYTES: Int = HEADER_BYTES + NONCE_BYTES + TAG_BYTES
  private const val DOMAIN: String = "popopx.mesh.reverse.v1"

  fun associatedData(
    messageId: String,
    beaconId: String,
    senderPublicKey: ByteArray,
    islandPublicKey: ByteArray,
  ): ByteArray? {
    if (!PopopxReverseMeshBridgeCodec.isValidMessageId(messageId)) return null
    if (!PopopxReverseMeshBridgeCodec.isValidBeaconId(beaconId)) return null
    if (senderPublicKey.size != SENDER_KEY_BYTES || islandPublicKey.size != SENDER_KEY_BYTES) return null
    val domain = DOMAIN.encodeToByteArray()
    val messageBytes = messageId.encodeToByteArray()
    val beaconBytes = beaconId.encodeToByteArray()
    val out = ByteArray(
      domain.size + 1 + messageBytes.size + 1 + beaconBytes.size + 1 +
        senderPublicKey.size + 1 + islandPublicKey.size,
    )
    var cursor = 0
    domain.copyInto(out, cursor)
    cursor += domain.size
    out[cursor++] = 0
    messageBytes.copyInto(out, cursor)
    cursor += messageBytes.size
    out[cursor++] = 0
    beaconBytes.copyInto(out, cursor)
    cursor += beaconBytes.size
    out[cursor++] = 0
    senderPublicKey.copyInto(out, cursor)
    cursor += senderPublicKey.size
    out[cursor++] = 0
    islandPublicKey.copyInto(out, cursor)
    return out
  }

  fun seal(
    messageId: String,
    beaconId: String,
    text: String,
    sender: PopopxMeshIdentity,
    islandPub: ByteArray,
  ): ByteArray? = sealWithNonce(messageId, beaconId, text, sender, islandPub, randomBytes(NONCE_BYTES))

  fun sealWithNonce(
    messageId: String,
    beaconId: String,
    text: String,
    sender: PopopxMeshIdentity,
    islandPub: ByteArray,
    nonce: ByteArray,
  ): ByteArray? {
    if (nonce.size != NONCE_BYTES) return null
    if (!PopopxReverseMeshBridgeCodec.isValidMessageId(messageId)) return null
    if (!PopopxReverseMeshBridgeCodec.isValidBeaconId(beaconId)) return null
    val senderPublic = sender.publicKey
    if (senderPublic.size != SENDER_KEY_BYTES) return null
    val plaintext = text.encodeToByteArray()
    if (plaintext.size > PopopxReverseMeshBridgeLimits.MAX_PLAINTEXT_BYTES) return null
    val senderPrivate = sender.keyAgreementPrivateKey() ?: return null
    val islandKey = validatedPublicKey(islandPub) ?: return null
    val shared = sharedSecret(senderPrivate, islandKey) ?: return null
    val aad = associatedData(messageId, beaconId, senderPublic, islandPub) ?: return null
    val key = PopopxMeshBridgeCrypto.deriveKey(shared, aad) ?: return null
    val sealed = chacha20Poly1305Seal(key, nonce, plaintext, aad) ?: return null
    val output = ByteArray(HEADER_BYTES + NONCE_BYTES + sealed.size)
    output[0] = VERSION.toByte()
    senderPublic.copyInto(output, 1)
    nonce.copyInto(output, HEADER_BYTES)
    sealed.copyInto(output, HEADER_BYTES + NONCE_BYTES)
    return if (output.size <= PopopxReverseMeshBridgeLimits.MAX_CIPHERTEXT_BYTES) output else null
  }

  fun open(
    ciphertext: ByteArray,
    messageId: String,
    beaconId: String,
    island: PopopxMeshIdentity,
  ): String? = openWithIslandPublic(ciphertext, messageId, beaconId, island, island.publicKey)

  fun openWithIslandPublic(
    ciphertext: ByteArray,
    messageId: String,
    beaconId: String,
    island: PopopxMeshIdentity,
    islandPub: ByteArray,
  ): String? = openEnvelopeWithIslandPublic(ciphertext, messageId, beaconId, island, islandPub)?.text

  fun openEnvelope(
    ciphertext: ByteArray,
    messageId: String,
    beaconId: String,
    island: PopopxMeshIdentity,
  ): PopopxReverseOpened? = openEnvelopeWithIslandPublic(ciphertext, messageId, beaconId, island, island.publicKey)

  private fun openEnvelopeWithIslandPublic(
    ciphertext: ByteArray,
    messageId: String,
    beaconId: String,
    island: PopopxMeshIdentity,
    islandPub: ByteArray,
  ): PopopxReverseOpened? {
    if (!PopopxReverseMeshBridgeCodec.isValidMessageId(messageId)) return null
    if (!PopopxReverseMeshBridgeCodec.isValidBeaconId(beaconId)) return null
    if (ciphertext.size < OVERHEAD_BYTES ||
      ciphertext.size > PopopxReverseMeshBridgeLimits.MAX_CIPHERTEXT_BYTES
    ) return null
    if ((ciphertext[0].toInt() and 0xFF) != VERSION) return null
    val islandPublic = island.publicKey
    if (islandPublic.size != SENDER_KEY_BYTES || islandPub.size != SENDER_KEY_BYTES) return null
    if (!islandPublic.contentEquals(islandPub)) return null
    val senderRaw = ciphertext.copyOfRange(1, 1 + SENDER_KEY_BYTES)
    val senderKey = validatedPublicKey(senderRaw) ?: return null
    val nonce = ciphertext.copyOfRange(HEADER_BYTES, HEADER_BYTES + NONCE_BYTES)
    val sealed = ciphertext.copyOfRange(HEADER_BYTES + NONCE_BYTES, ciphertext.size)
    val islandPrivate = island.keyAgreementPrivateKey() ?: return null
    val shared = sharedSecret(islandPrivate, senderKey) ?: return null
    val aad = associatedData(messageId, beaconId, senderRaw, islandPub) ?: return null
    val key = PopopxMeshBridgeCrypto.deriveKey(shared, aad) ?: return null
    val plaintext = chacha20Poly1305Open(key, nonce, sealed, aad) ?: return null
    val text = decodeBridgeUtf8Strict(plaintext) ?: return null
    return PopopxReverseOpened(text, senderRaw)
  }

  private fun validatedPublicKey(bytes: ByteArray): X25519PublicKeyParameters? {
    if (bytes.size != SENDER_KEY_BYTES) return null
    var accumulator = 0
    for (byte in bytes) accumulator = accumulator or (byte.toInt() and 0xFF)
    if (accumulator == 0) return null
    return runCatching { X25519PublicKeyParameters(bytes, 0) }.getOrNull()
  }

  private fun sharedSecret(
    privateKey: X25519PrivateKeyParameters,
    remote: X25519PublicKeyParameters,
  ): ByteArray? {
    val secret = ByteArray(SENDER_KEY_BYTES)
    runCatching { privateKey.generateSecret(remote, secret, 0) }.getOrElse { return null }
    var accumulator = 0
    for (byte in secret) accumulator = accumulator or (byte.toInt() and 0xFF)
    if (accumulator == 0) return null
    return secret
  }
}

object PopopxReverseMeshBridgeCodec {
  private val BEACON_ID_REGEX = Regex("^[A-Za-z0-9_-]{8,64}$")
  private val JSON_NUMBER = Regex("^-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?$")
  private val RELAY_REGEX = Regex("^smp://[^\\s]+$")

  fun isValidBeaconId(value: String?): Boolean = value != null && BEACON_ID_REGEX.matches(value)

  fun isValidMessageId(value: String?): Boolean {
    if (value.isNullOrEmpty()) return false
    val bytes = value.encodeToByteArray().size
    return bytes in 1..PopopxReverseMeshBridgeLimits.MAX_MESSAGE_ID_BYTES
  }

  fun isValidPacketId(value: String?): Boolean {
    if (value.isNullOrEmpty()) return false
    val bytes = value.encodeToByteArray().size
    return bytes in 1..PopopxReverseMeshBridgeLimits.MAX_PACKET_ID_BYTES
  }

  fun isValidRelayAddress(value: String?): Boolean {
    if (value.isNullOrEmpty()) return false
    if (!value.startsWith("smp://")) return false
    if (value.encodeToByteArray().size > PopopxReverseMeshBridgeLimits.MAX_RELAY_ADDRESS_BYTES) return false
    return RELAY_REGEX.matches(value)
  }

  fun isValidQueueId(value: String?): Boolean {
    if (value.isNullOrEmpty()) return false
    return value.encodeToByteArray().size <= PopopxReverseMeshBridgeLimits.MAX_QUEUE_ID_BYTES
  }

  fun isValidTtlSeconds(value: Int): Boolean =
    value in PopopxReverseMeshBridgeLimits.MIN_TTL_SEC..PopopxReverseMeshBridgeLimits.MAX_TTL_SEC

  fun isValidPublicKeyBytes(value: ByteArray?): Boolean =
    value != null && value.size == PopopxReverseMeshBridgeLimits.PUBLIC_KEY_BYTES

  fun isValidCurvePublicKeyBytes(value: ByteArray?): Boolean {
    if (!isValidPublicKeyBytes(value)) return false
    val bytes = value!!
    if (bytes.all { it == 0.toByte() }) return false
    return runCatching { X25519PublicKeyParameters(bytes, 0) }.isSuccess
  }

  fun canonicalMeshPublicKeyHex(raw: String?): String? {
    val trimmed = raw?.trim()?.lowercase() ?: return null
    if (trimmed.length != PopopxReverseMeshBridgeLimits.PUBLIC_KEY_BYTES * 2) return null
    if (!trimmed.all { it in '0'..'9' || it in 'a'..'f' }) return null
    return trimmed
  }

  fun isValidMessageIdValue(raw: String?): String? {
    val trimmed = raw?.trim() ?: return null
    return trimmed.takeIf { isValidMessageId(it) }
  }

  fun encodeBase64Url(bytes: ByteArray): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

  fun encodeRegistration(registration: PopopxReverseRegistration): String? {
    if (registration.v != PopopxReverseMeshBridgeLimits.SCHEMA_VERSION) return null
    if (!isValidBeaconId(registration.beaconId)) return null
    if (!isValidPublicKeyBytes(registration.islandPub)) return null
    if (registration.nonce.size != PopopxReverseMeshBridgeLimits.BEACON_NONCE_BYTES) return null
    if (!isValidTtlSeconds(registration.ttlSec)) return null
    val json = buildString {
      append("{\"beacon_id\":")
      append(PopopxMeshEnvelope.jsonString(registration.beaconId))
      append(",\"island_pub\":")
      append(PopopxMeshEnvelope.jsonString(Base64.getUrlEncoder().withoutPadding().encodeToString(registration.islandPub)))
      append(",\"issued_at\":")
      append(registration.issuedAt)
      append(",\"nonce\":")
      append(PopopxMeshEnvelope.jsonString(Base64.getUrlEncoder().withoutPadding().encodeToString(registration.nonce)))
      append(",\"ttl_sec\":")
      append(registration.ttlSec)
      append(",\"v\":")
      append(registration.v)
      append('}')
    }.encodeToByteArray()
    val text = PopopxReverseMeshBridgeWire.REGISTRATION_PREFIX +
      Base64.getUrlEncoder().withoutPadding().encodeToString(json)
    return if (text.encodeToByteArray().size <= PopopxReverseMeshBridgeLimits.MAX_REGISTRATION_TEXT_BYTES) text else null
  }

  fun decodeRegistration(text: String): PopopxReverseRegistration? {
    if (text.encodeToByteArray().size > PopopxReverseMeshBridgeLimits.MAX_REGISTRATION_TEXT_BYTES) return null
    if (!text.startsWith(PopopxReverseMeshBridgeWire.REGISTRATION_PREFIX)) return null
    val jsonBytes = decodeBase64UrlStrict(text.removePrefix(PopopxReverseMeshBridgeWire.REGISTRATION_PREFIX)) ?: return null
    val json = decodeBridgeUtf8Strict(jsonBytes) ?: return null
    val fields = JsonFlatReader(json, rejectDuplicateKeys = true).readObject() ?: return null
    val v = (fields["v"] as? JsonValue.Num)?.let { signedInt(it.literal) } ?: return null
    if (v != PopopxReverseMeshBridgeLimits.SCHEMA_VERSION) return null
    val beaconId = (fields["beacon_id"] as? JsonValue.Str)?.text ?: return null
    if (!isValidBeaconId(beaconId)) return null
    val islandRaw = (fields["island_pub"] as? JsonValue.Str)?.text ?: return null
    val islandPub = decodeBase64UrlStrict(islandRaw) ?: return null
    if (!isValidPublicKeyBytes(islandPub)) return null
    val issuedAt = (fields["issued_at"] as? JsonValue.Num)?.let { signedLong(it.literal) } ?: return null
    val nonceRaw = (fields["nonce"] as? JsonValue.Str)?.text ?: return null
    val nonce = decodeBase64UrlStrict(nonceRaw) ?: return null
    if (nonce.size != PopopxReverseMeshBridgeLimits.BEACON_NONCE_BYTES) return null
    val ttlSec = when (val ttl = fields["ttl_sec"]) {
      null, is JsonValue.Null -> PopopxReverseMeshBridgeLimits.DEFAULT_TTL_SEC
      is JsonValue.Num -> signedInt(ttl.literal) ?: return null
      else -> return null
    }
    if (!isValidTtlSeconds(ttlSec)) return null
    return PopopxReverseRegistration(v, beaconId, islandPub, issuedAt, nonce, ttlSec)
  }

  fun encodeReplyBeacon(beacon: PopopxReverseReplyBeacon): String? {
    if (!beacon.isStructurallyValid) return null
    val relay = beacon.relayAddress.trim()
    val queue = beacon.queueId.trim()
    val fullLink = beacon.fullInvitationLink?.trim()
    return buildString {
      append("{\"beacon_id\":")
      append(PopopxMeshEnvelope.jsonString(beacon.beaconId))
      append(",\"expires_at\":")
      append(beacon.expiresAt)
      if (fullLink != null) {
        append(",\"full_link\":")
        append(PopopxMeshEnvelope.jsonString(fullLink))
      }
      append(",\"island_pub\":")
      append(PopopxMeshEnvelope.jsonString(Base64.getUrlEncoder().withoutPadding().encodeToString(beacon.islandPub)))
      append(",\"queue_id\":")
      append(PopopxMeshEnvelope.jsonString(queue))
      append(",\"relay_address\":")
      append(PopopxMeshEnvelope.jsonString(relay))
      append(",\"v\":")
      append(beacon.v)
      append('}')
    }
  }

  internal fun decodeReplyBeacon(value: JsonValue?): PopopxReverseReplyBeacon? {
    val fields = (value as? JsonValue.Obj)?.fields ?: return null
    val v = (fields["v"] as? JsonValue.Num)?.let { signedInt(it.literal) } ?: return null
    if (v != PopopxReverseMeshBridgeLimits.SCHEMA_VERSION) return null
    val beaconId = (fields["beacon_id"] as? JsonValue.Str)?.text ?: return null
    if (!isValidBeaconId(beaconId)) return null
    val expiresAt = (fields["expires_at"] as? JsonValue.Num)?.let { signedLong(it.literal) } ?: return null
    val fullLink = when (val field = fields["full_link"]) {
      null, is JsonValue.Null -> null
      is JsonValue.Str -> field.text.trim().takeIf { it.isNotEmpty() } ?: return null
      else -> return null
    }
    val islandRaw = (fields["island_pub"] as? JsonValue.Str)?.text ?: return null
    val islandPub = decodeBase64UrlStrict(islandRaw) ?: return null
    if (!isValidCurvePublicKeyBytes(islandPub)) return null
    val queueRaw = (fields["queue_id"] as? JsonValue.Str)?.text ?: return null
    val queueId = queueRaw.trim()
    if (!isValidQueueId(queueId)) return null
    val relayRaw = (fields["relay_address"] as? JsonValue.Str)?.text ?: return null
    val relayAddress = relayRaw.trim()
    if (!isValidRelayAddress(relayAddress)) return null
    val beacon = PopopxReverseReplyBeacon(v, beaconId, islandPub, expiresAt, relayAddress, queueId, fullLink)
    if (!beacon.isStructurallyValid) return null
    return beacon
  }

  fun isValidFullInvitationLink(
    fullLink: String?,
    relayAddress: String,
    queueId: String,
  ): Boolean {
    val link = fullLink?.trim() ?: return true
    if (link.isEmpty() || link.encodeToByteArray().size > PopopxReverseMeshBridgeLimits.MAX_FULL_LINK_BYTES) {
      return false
    }
    val header = PopopxMeshBridgeHeaderBuilder.header(link) ?: return false
    if (!header.isValid) return false
    if (header.relayAddress.trim() != relayAddress.trim()) return false
    val headerQueue = header.queueID?.trim() ?: header.recipientKey.trim()
    return headerQueue == queueId.trim()
  }

  fun encodeBridgePayload(payload: PopopxReverseBridgePayload): String? {
    val senderKey = payload.senderMeshPubKey?.trim()?.lowercase()
    if (senderKey != null && !senderKey.isMeshPublicKey()) return null
    val islandKey = payload.islandMeshPubKey?.trim()?.lowercase()
    if (islandKey != null && !islandKey.isMeshPublicKey()) return null
    val beacon = payload.replyBeacon
    if (beacon == null && senderKey == null && islandKey == null) return payload.text
    val plaintext = buildString {
      append('{')
      if (islandKey != null) {
        append("\"island_mesh_pub_key\":")
        append(PopopxMeshEnvelope.jsonString(islandKey))
        append(',')
      }
      if (beacon != null) {
        val beaconJson = encodeReplyBeacon(beacon) ?: return null
        append("\"reply_beacon\":")
        append(beaconJson)
        append(',')
      }
      if (senderKey != null) {
        append("\"sender_mesh_pub_key\":")
        append(PopopxMeshEnvelope.jsonString(senderKey))
        append(',')
      }
      append("\"text\":")
      append(PopopxMeshEnvelope.jsonString(payload.text))
      append('}')
    }.encodeToByteArray()
    if (plaintext.size > PopopxReverseMeshBridgeLimits.MAX_PLAINTEXT_BYTES) return null
    return plaintext.decodeToString()
  }

  private fun decodeMeshPubKeyField(fields: Map<String, JsonValue>, key: String): String? {
    if (!fields.containsKey(key)) return null
    val raw = (fields[key] as? JsonValue.Str)?.text?.trim()?.lowercase() ?: return null
    return raw.takeIf { it.isMeshPublicKey() }
  }

  /**
   * Returns null only when the payload is a malformed beacon- or identity-bearing JSON document.
   * Plain text that merely happens to contain a brace is still legacy text.
   */
  fun decodeBridgePayload(plaintext: String): PopopxReverseBridgePayload? {
    val trimmed = plaintext.trimStart()
    if (!trimmed.startsWith("{")) return PopopxReverseBridgePayload(plaintext, null)
    val fields = JsonFlatReader(plaintext, rejectDuplicateKeys = true).readObject()
    if (fields == null) {
      val failed = plaintext.contains("\"reply_beacon\"") ||
        plaintext.contains("\"sender_mesh_pub_key\"") ||
        plaintext.contains("\"island_mesh_pub_key\"")
      return if (failed) null else PopopxReverseBridgePayload(plaintext, null)
    }
    val hasBeacon = fields.containsKey("reply_beacon")
    val hasSender = fields.containsKey("sender_mesh_pub_key")
    val hasIsland = fields.containsKey("island_mesh_pub_key")
    if (!hasBeacon && !hasSender && !hasIsland) {
      return PopopxReverseBridgePayload(plaintext, null)
    }
    val text = (fields["text"] as? JsonValue.Str)?.text ?: return null
    val beacon = if (hasBeacon) decodeReplyBeacon(fields["reply_beacon"]) ?: return null else null
    val senderKey = if (hasSender) decodeMeshPubKeyField(fields, "sender_mesh_pub_key") ?: return null else null
    val islandKey = if (hasIsland) decodeMeshPubKeyField(fields, "island_mesh_pub_key") ?: return null else null
    return PopopxReverseBridgePayload(text, beacon, senderKey, islandKey)
  }

  fun encodeCarrier(carrier: PopopxReverseCarrier): String? {
    if (carrier.v != PopopxReverseMeshBridgeLimits.SCHEMA_VERSION) return null
    if (!isValidBeaconId(carrier.beaconId)) return null
    if (!isValidMessageId(carrier.messageId)) return null
    if (!isValidPacketId(carrier.packetId)) return null
    val sharedMsgId = carrier.sharedMsgId?.let { raw ->
      isValidMessageIdValue(raw) ?: return null
    }
    if (carrier.ciphertext.isEmpty() ||
      carrier.ciphertext.size > PopopxReverseMeshBridgeLimits.MAX_CIPHERTEXT_BYTES
    ) return null
    val json = buildString {
      append("{\"beacon_id\":")
      append(PopopxMeshEnvelope.jsonString(carrier.beaconId))
      append(",\"ciphertext\":")
      append(PopopxMeshEnvelope.jsonString(Base64.getEncoder().encodeToString(carrier.ciphertext)))
      append(",\"message_id\":")
      append(PopopxMeshEnvelope.jsonString(carrier.messageId))
      append(",\"packet_id\":")
      append(PopopxMeshEnvelope.jsonString(carrier.packetId))
      sharedMsgId?.let {
        append(",\"shared_msg_id\":")
        append(PopopxMeshEnvelope.jsonString(it))
      }
      append(",\"v\":")
      append(carrier.v)
      append('}')
    }.encodeToByteArray()
    val text = PopopxReverseMeshBridgeWire.CARRIER_PREFIX +
      Base64.getUrlEncoder().withoutPadding().encodeToString(json)
    return if (text.encodeToByteArray().size <= PopopxReverseMeshBridgeLimits.MAX_CARRIER_TEXT_BYTES) text else null
  }

  fun decodeCarrier(text: String): PopopxReverseCarrier? {
    if (text.encodeToByteArray().size > PopopxReverseMeshBridgeLimits.MAX_CARRIER_TEXT_BYTES) return null
    if (!text.startsWith(PopopxReverseMeshBridgeWire.CARRIER_PREFIX)) return null
    val jsonBytes = decodeBase64UrlStrict(text.removePrefix(PopopxReverseMeshBridgeWire.CARRIER_PREFIX)) ?: return null
    val json = decodeBridgeUtf8Strict(jsonBytes) ?: return null
    val fields = JsonFlatReader(json, rejectDuplicateKeys = true).readObject() ?: return null
    val v = (fields["v"] as? JsonValue.Num)?.let { signedInt(it.literal) } ?: return null
    if (v != PopopxReverseMeshBridgeLimits.SCHEMA_VERSION) return null
    val beaconId = (fields["beacon_id"] as? JsonValue.Str)?.text ?: return null
    if (!isValidBeaconId(beaconId)) return null
    val ciphertextRaw = (fields["ciphertext"] as? JsonValue.Str)?.text ?: return null
    val ciphertext = decodeBase64Strict(ciphertextRaw) ?: return null
    if (ciphertext.isEmpty() || ciphertext.size > PopopxReverseMeshBridgeLimits.MAX_CIPHERTEXT_BYTES) return null
    val messageId = (fields["message_id"] as? JsonValue.Str)?.text ?: return null
    if (!isValidMessageId(messageId)) return null
    val packetId = when (val packet = fields["packet_id"]) {
      null, is JsonValue.Null -> messageId
      is JsonValue.Str -> packet.text
      else -> return null
    }
    if (!isValidPacketId(packetId)) return null
    val sharedMsgId = when (val shared = fields["shared_msg_id"]) {
      null, is JsonValue.Null -> null
      is JsonValue.Str -> isValidMessageIdValue(shared.text) ?: return null
      else -> return null
    }
    return PopopxReverseCarrier(v, beaconId, messageId, packetId, ciphertext, sharedMsgId)
  }

  fun encodeAck(ack: PopopxReverseAck): String? {
    if (ack.v != PopopxReverseMeshBridgeLimits.SCHEMA_VERSION) return null
    if (!isValidBeaconId(ack.beaconId)) return null
    if (!isValidMessageId(ack.messageId)) return null
    val json = buildString {
      append("{\"beacon_id\":")
      append(PopopxMeshEnvelope.jsonString(ack.beaconId))
      append(",\"delivered\":")
      append(if (ack.delivered) "true" else "false")
      append(",\"message_id\":")
      append(PopopxMeshEnvelope.jsonString(ack.messageId))
      append(",\"v\":")
      append(ack.v)
      append('}')
    }.encodeToByteArray()
    val text = PopopxReverseMeshBridgeWire.ACK_PREFIX +
      Base64.getUrlEncoder().withoutPadding().encodeToString(json)
    return if (text.encodeToByteArray().size <= PopopxReverseMeshBridgeLimits.MAX_ACK_TEXT_BYTES) text else null
  }

  fun decodeAck(text: String): PopopxReverseAck? {
    if (text.encodeToByteArray().size > PopopxReverseMeshBridgeLimits.MAX_ACK_TEXT_BYTES) return null
    if (!text.startsWith(PopopxReverseMeshBridgeWire.ACK_PREFIX)) return null
    val jsonBytes = decodeBase64UrlStrict(text.removePrefix(PopopxReverseMeshBridgeWire.ACK_PREFIX)) ?: return null
    val json = decodeBridgeUtf8Strict(jsonBytes) ?: return null
    val fields = JsonFlatReader(json, rejectDuplicateKeys = true).readObject() ?: return null
    val v = (fields["v"] as? JsonValue.Num)?.let { signedInt(it.literal) } ?: return null
    if (v != PopopxReverseMeshBridgeLimits.SCHEMA_VERSION) return null
    val beaconId = (fields["beacon_id"] as? JsonValue.Str)?.text ?: return null
    if (!isValidBeaconId(beaconId)) return null
    val messageId = (fields["message_id"] as? JsonValue.Str)?.text ?: return null
    if (!isValidMessageId(messageId)) return null
    val delivered = (fields["delivered"] as? JsonValue.Bool)?.value ?: return null
    return PopopxReverseAck(v, beaconId, messageId, delivered)
  }

  fun encodeIslandPub(islandPub: ByteArray): String? =
    if (isValidPublicKeyBytes(islandPub)) Base64.getUrlEncoder().withoutPadding().encodeToString(islandPub) else null

  fun decodeIslandPub(text: String): ByteArray? {
    val bytes = decodeBase64UrlStrict(text) ?: return null
    return bytes.takeIf { isValidPublicKeyBytes(it) }
  }

  internal fun decodeBase64UrlStrict(text: String): ByteArray? {
    if (text.isEmpty()) return null
    for (char in text) {
      val valid = char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' || char == '-' || char == '_'
      if (!valid) return null
    }
    var base64 = text.replace('-', '+').replace('_', '/')
    val remainder = base64.length % 4
    if (remainder == 1) return null
    if (remainder > 0) base64 += "=".repeat(4 - remainder)
    return runCatching { Base64.getDecoder().decode(base64) }.getOrNull()
  }

  internal fun decodeBase64Strict(text: String): ByteArray? {
    if (text.isEmpty() || text.length % 4 != 0) return null
    var padding = 0
    for (char in text) {
      val isBase64 = char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' || char == '+' || char == '/'
      if (char == '=') {
        padding += 1
        if (padding > 2) return null
      } else if (!isBase64) {
        return null
      } else if (padding > 0) {
        return null
      }
    }
    return runCatching { Base64.getDecoder().decode(text) }.getOrNull()
  }

  private fun signedInt(literal: String): Int? {
    val value = integerValue(literal) ?: return null
    if (value.bitLength() > 31) return null
    return value.toInt()
  }

  private fun signedLong(literal: String): Long? {
    val value = integerValue(literal) ?: return null
    if (value.bitLength() > 63) return null
    return value.toLong()
  }

  private fun integerValue(literal: String): java.math.BigInteger? {
    if (!JSON_NUMBER.matches(literal)) return null
    return runCatching { BigDecimal(literal).toBigIntegerExact() }.getOrNull()
  }
}

sealed class PopopxReverseRegistrationOutcome {
  data class Accepted(val beaconId: String, val islandMeshPubHex: String, val expiresAt: Long) :
    PopopxReverseRegistrationOutcome()

  data class Rejected(val reason: String) : PopopxReverseRegistrationOutcome()
}

sealed class PopopxReverseCarrierOutcome {
  data class Accepted(
    val islandMeshPubHex: String,
    val islandPub: ByteArray,
    val expiresAt: Long,
  ) : PopopxReverseCarrierOutcome()

  data class Rejected(val reason: String) : PopopxReverseCarrierOutcome()
}

class PopopxReverseBridgeRegistry(
  private val allowPeer: (String) -> Boolean = {
    PopopxMeshAdvancedSettings().admitsReverseBeaconRegistrant(it)
  },
  private val nowMillis: () -> Long = { System.currentTimeMillis() },
  private val maxBeacons: Int = PopopxReverseMeshBridgeLimits.MAX_BEACONS,
  private val maxReplayEntries: Int = PopopxReverseMeshBridgeLimits.MAX_REPLAY_ENTRIES,
) {
  data class BeaconEntry(
    val beaconId: String,
    val islandMeshPubHex: String,
    val islandPub: ByteArray,
    val expiresAt: Long,
    var lastUsedAt: Long,
  )

  private val lock = Any()
  private val beacons = LinkedHashMap<String, BeaconEntry>()
  private val replayNonces = LinkedHashSet<String>()
  private val replayCarriers = LinkedHashSet<String>()
  private val registrationTimes = LinkedHashMap<String, ArrayDeque<Long>>()
  private val carrierTimes = LinkedHashMap<String, ArrayDeque<Long>>()

  fun register(
    senderMeshPubHex: String?,
    frameText: String,
    now: Long? = null,
  ): PopopxReverseRegistrationOutcome = synchronized(lock) {
    val at = now ?: nowMillis()
    val sender = normalizePeer(senderMeshPubHex)
      ?: return blocked("unauthorized_sender")
    if (!allowPeer(sender)) return blocked("unauthorized_sender")
    if (!allowRate(registrationTimes, sender, at, PopopxReverseMeshBridgeLimits.MAX_REGISTRATIONS_PER_WINDOW)) {
      return blocked("rate_limited")
    }
    val registration = PopopxReverseMeshBridgeCodec.decodeRegistration(frameText)
      ?: return blocked("invalid_registration")
    if (registration.issuedAt > Long.MAX_VALUE - PopopxReverseMeshBridgeLimits.CLOCK_SKEW_MS ||
      registration.issuedAt < Long.MIN_VALUE + PopopxReverseMeshBridgeLimits.CLOCK_SKEW_MS
    ) return blocked("invalid_issued_at")
    if (kotlin.math.abs(at - registration.issuedAt) > PopopxReverseMeshBridgeLimits.CLOCK_SKEW_MS) {
      return blocked("stale_issued_at")
    }
    val nonceKey = "$sender\u0000${registration.beaconId}\u0000${nonceHex(registration.nonce)}"
    if (!rememberReplay(replayNonces, nonceKey)) return blocked("replay_nonce")
    pruneBeaconsLocked(at)
    val existing = beacons[registration.beaconId]
    if (existing != null && existing.islandMeshPubHex != sender) return blocked("beacon_owned")
    val expiresAt = saturatingAdd(at, registration.ttlSec.toLong() * 1000L)
    val entry = BeaconEntry(
      beaconId = registration.beaconId,
      islandMeshPubHex = sender,
      islandPub = registration.islandPub.copyOf(),
      expiresAt = expiresAt,
      lastUsedAt = at,
    )
    beacons[registration.beaconId] = entry
    trimBeaconsLocked()
    PopopxReverseRegistrationOutcome.Accepted(entry.beaconId, entry.islandMeshPubHex, entry.expiresAt)
  }

  fun admitCarrier(carrierText: String, now: Long = nowMillis()): PopopxReverseCarrierOutcome = synchronized(lock) {
    val carrier = PopopxReverseMeshBridgeCodec.decodeCarrier(carrierText)
      ?: return carrierBlocked("invalid_carrier")
    pruneBeaconsLocked(now)
    val beacon = beacons[carrier.beaconId] ?: return carrierBlocked("unknown_beacon")
    if (beacon.expiresAt <= now) {
      beacons.remove(carrier.beaconId)
      return carrierBlocked("expired_beacon")
    }
    if (!allowPeer(beacon.islandMeshPubHex)) return carrierBlocked("unauthorized_sender")
    if (!allowRate(carrierTimes, carrier.beaconId, now, PopopxReverseMeshBridgeLimits.MAX_CARRIERS_PER_BEACON_WINDOW)) {
      return carrierBlocked("rate_limited")
    }
    val replayKey = "${carrier.beaconId}\u0000${carrier.messageId}"
    if (!rememberReplay(replayCarriers, replayKey)) return carrierBlocked("replay_carrier")
    beacon.lastUsedAt = now
    PopopxReverseCarrierOutcome.Accepted(beacon.islandMeshPubHex, beacon.islandPub.copyOf(), beacon.expiresAt)
  }

  fun activeBeacon(beaconId: String, now: Long? = null): BeaconEntry? = synchronized(lock) {
    val at = now ?: nowMillis()
    pruneBeaconsLocked(at)
    val entry = beacons[beaconId] ?: return null
    if (entry.expiresAt <= at) return null
    entry.lastUsedAt = at
    entry.copy(islandPub = entry.islandPub.copyOf())
  }

  fun activeBeaconForIsland(islandMeshPubHex: String, now: Long? = null): BeaconEntry? = synchronized(lock) {
    val at = now ?: nowMillis()
    pruneBeaconsLocked(at)
    val key = normalizePeer(islandMeshPubHex) ?: return null
    val record = beacons.values
      .filter { it.islandMeshPubHex == key }
      .maxByOrNull { it.lastUsedAt }
      ?: return null
    record.lastUsedAt = at
    record.copy(islandPub = record.islandPub.copyOf())
  }

  /** Live registrations, one per island key, most recently used first. */
  fun activeIslands(): List<BeaconEntry> = synchronized(lock) {
    val now = nowMillis()
    pruneBeaconsLocked(now)
    beacons.values
      .groupBy { it.islandMeshPubHex }
      .map { (_, entries) ->
        val latest = entries.maxByOrNull { it.lastUsedAt } ?: entries.first()
        latest.copy(islandPub = latest.islandPub.copyOf())
      }
      .sortedByDescending { it.lastUsedAt }
  }

  fun hasActiveIsland(islandMeshPubHex: String): Boolean = synchronized(lock) {
    pruneBeaconsLocked(nowMillis())
    val key = islandMeshPubHex.trim().lowercase()
    beacons.values.any { it.islandMeshPubHex == key }
  }

  fun beaconCount(): Int = synchronized(lock) {
    pruneBeaconsLocked(nowMillis())
    beacons.size
  }

  fun replayCount(): Int = synchronized(lock) { replayNonces.size + replayCarriers.size }

  fun prune() = synchronized(lock) { pruneBeaconsLocked(nowMillis()) }

  fun clear() = synchronized(lock) {
    beacons.clear()
    replayNonces.clear()
    replayCarriers.clear()
    registrationTimes.clear()
    carrierTimes.clear()
  }

  private fun blocked(reason: String): PopopxReverseRegistrationOutcome =
    PopopxReverseRegistrationOutcome.Rejected(reason)

  private fun carrierBlocked(reason: String): PopopxReverseCarrierOutcome =
    PopopxReverseCarrierOutcome.Rejected(reason)

  private fun normalizePeer(value: String?): String? {
    val raw = value?.trim()?.lowercase() ?: return null
    if (raw.length != 64) return null
    if (!raw.all { it in '0'..'9' || it in 'a'..'f' }) return null
    return raw
  }

  private fun allowRate(
    table: LinkedHashMap<String, ArrayDeque<Long>>,
    key: String,
    now: Long,
    limit: Int,
  ): Boolean {
    val cutoff = now - PopopxReverseMeshBridgeLimits.RATE_WINDOW_MS
    val queue = table.getOrPut(key) { ArrayDeque() }
    while (queue.isNotEmpty() && queue.first() <= cutoff) queue.removeFirst()
    if (queue.size >= limit) return false
    queue.addLast(now)
    if (table.size > maxBeacons * 4) {
      val iterator = table.entries.iterator()
      while (iterator.hasNext()) {
        val entry = iterator.next()
        while (entry.value.isNotEmpty() && entry.value.first() <= cutoff) entry.value.removeFirst()
        if (entry.value.isEmpty()) iterator.remove()
      }
    }
    return true
  }

  private fun rememberReplay(set: LinkedHashSet<String>, key: String): Boolean {
    if (key in set) return false
    set.add(key)
    while (set.size > maxReplayEntries) {
      val iterator = set.iterator()
      if (!iterator.hasNext()) break
      iterator.next()
      iterator.remove()
    }
    return true
  }

  private fun pruneBeaconsLocked(now: Long) {
    val iterator = beacons.entries.iterator()
    while (iterator.hasNext()) {
      if (iterator.next().value.expiresAt <= now) iterator.remove()
    }
  }

  private fun trimBeaconsLocked() {
    while (beacons.size > maxBeacons) {
      var oldestKey: String? = null
      var oldestValue = Long.MAX_VALUE
      for ((key, value) in beacons) {
        if (value.lastUsedAt < oldestValue) {
          oldestValue = value.lastUsedAt
          oldestKey = key
        }
      }
      if (oldestKey == null) break
      beacons.remove(oldestKey)
    }
  }

  private fun nonceHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

  private fun saturatingAdd(a: Long, b: Long): Long {
    val result = a + b
    return if (((a xor result) and (b xor result)) < 0) Long.MAX_VALUE else result
  }
}

data class PopopxReverseLocalBeacon(
  val beaconId: String,
  val bridgeMeshPubHex: String,
  val islandPub: ByteArray,
  val relayAddress: String,
  val queueId: String,
  val issuedAt: Long,
  val expiresAt: Long,
  val ttlSec: Int,
  val nonce: ByteArray,
) {
  fun toReplyBeacon(): PopopxReverseReplyBeacon =
    PopopxReverseReplyBeacon(
      beaconId = beaconId,
      islandPub = islandPub.copyOf(),
      expiresAt = expiresAt,
      relayAddress = relayAddress,
      queueId = queueId,
    )

  fun toRegistration(): PopopxReverseRegistration =
    PopopxReverseRegistration(
      beaconId = beaconId,
      islandPub = islandPub.copyOf(),
      issuedAt = issuedAt,
      nonce = nonce.copyOf(),
      ttlSec = ttlSec,
    )
}

/** Island-side state: self-issued beacons and their registrations, bounded in memory. */
class PopopxReverseIslandBeacons(
  private val nowMillis: () -> Long = { System.currentTimeMillis() },
  private val beaconIdGenerator: () -> String = { java.util.UUID.randomUUID().toString().lowercase() },
  private val nonceGenerator: () -> ByteArray = { randomBytes(PopopxReverseMeshBridgeLimits.BEACON_NONCE_BYTES) },
  private val ttlSec: Int = PopopxReverseMeshBridgeLimits.DEFAULT_TTL_SEC,
) {
  private val lock = Any()
  private val registrations = LinkedHashMap<String, PopopxReverseLocalBeacon>()

  fun ensureBeacon(
    bridgeMeshPubHex: String,
    relayAddress: String,
    queueId: String,
    now: Long = nowMillis(),
    forceRefresh: Boolean = false,
  ): PopopxReverseLocalBeacon? = synchronized(lock) {
    val bridge = normalizePeer(bridgeMeshPubHex) ?: return null
    if (!PopopxReverseMeshBridgeCodec.isValidRelayAddress(relayAddress)) return null
    if (!PopopxReverseMeshBridgeCodec.isValidQueueId(queueId)) return null
    if (!PopopxReverseMeshBridgeCodec.isValidTtlSeconds(ttlSec)) return null
    pruneLocked(now)
    val existing = registrations[bridge]
    val refreshMargin = minOf(600_000L, (ttlSec.toLong() * 1000L) / 4L)
    if (!forceRefresh && existing != null && existing.expiresAt - now > refreshMargin &&
      existing.relayAddress == relayAddress && existing.queueId == queueId
    ) {
      return existing
    }
    val beaconId = existing?.beaconId?.takeIf { PopopxReverseMeshBridgeCodec.isValidBeaconId(it) }
      ?: beaconIdGenerator().takeIf { PopopxReverseMeshBridgeCodec.isValidBeaconId(it) }
      ?: return null
    val nonce = nonceGenerator().takeIf { it.size == PopopxReverseMeshBridgeLimits.BEACON_NONCE_BYTES }
      ?: return null
    val beacon = PopopxReverseLocalBeacon(
      beaconId = beaconId,
      bridgeMeshPubHex = bridge,
      islandPub = existing?.islandPub?.copyOf() ?: ByteArray(0),
      relayAddress = relayAddress,
      queueId = queueId,
      issuedAt = now,
      expiresAt = now + ttlSec.toLong() * 1000L,
      ttlSec = ttlSec,
      nonce = nonce,
    )
    registrations[bridge] = beacon
    while (registrations.size > PopopxReverseMeshBridgeLimits.MAX_BEACONS) {
      val oldest = registrations.entries.minByOrNull { it.value.expiresAt }?.key ?: break
      registrations.remove(oldest)
    }
    beacon
  }

  fun withIslandIdentity(beacon: PopopxReverseLocalBeacon, islandPub: ByteArray): PopopxReverseLocalBeacon {
    val updated = beacon.copy(islandPub = islandPub.copyOf())
    synchronized(lock) {
      if (registrations[beacon.bridgeMeshPubHex]?.beaconId == beacon.beaconId) {
        registrations[beacon.bridgeMeshPubHex] = updated
      }
    }
    return updated
  }

  fun active(beaconId: String, now: Long = nowMillis()): PopopxReverseLocalBeacon? = synchronized(lock) {
    pruneLocked(now)
    registrations.values.firstOrNull { it.beaconId == beaconId && it.expiresAt > now }
      ?.let { it.copy(islandPub = it.islandPub.copyOf(), nonce = it.nonce.copyOf()) }
  }

  fun activeForBridge(bridgeMeshPubHex: String, now: Long = nowMillis()): PopopxReverseLocalBeacon? =
    synchronized(lock) {
      val bridge = normalizePeer(bridgeMeshPubHex) ?: return null
      pruneLocked(now)
      registrations[bridge]?.takeIf { it.expiresAt > now && it.islandPub.isNotEmpty() }
        ?.let { it.copy(islandPub = it.islandPub.copyOf(), nonce = it.nonce.copyOf()) }
    }

  fun latestActive(now: Long = nowMillis()): PopopxReverseLocalBeacon? = synchronized(lock) {
    pruneLocked(now)
    registrations.values
      .filter { it.expiresAt > now && it.islandPub.isNotEmpty() }
      .maxByOrNull { it.issuedAt }
      ?.let { it.copy(islandPub = it.islandPub.copyOf(), nonce = it.nonce.copyOf()) }
  }

  fun remove(bridgeMeshPubHex: String) = synchronized(lock) {
    normalizePeer(bridgeMeshPubHex)?.let { registrations.remove(it) }
  }

  fun clear() = synchronized(lock) { registrations.clear() }

  fun count(now: Long = nowMillis()): Int = synchronized(lock) {
    pruneLocked(now)
    registrations.size
  }

  private fun pruneLocked(now: Long) {
    val iterator = registrations.entries.iterator()
    while (iterator.hasNext()) {
      if (iterator.next().value.expiresAt <= now) iterator.remove()
    }
  }

  private fun normalizePeer(value: String): String? {
    val raw = value.trim().lowercase()
    if (raw.length != 64 || !raw.all { it in '0'..'9' || it in 'a'..'f' }) return null
    return raw
  }
}
