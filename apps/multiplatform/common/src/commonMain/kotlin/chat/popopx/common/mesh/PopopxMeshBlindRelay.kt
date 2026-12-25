package chat.popopx.common.mesh

import chat.popopx.common.crypto.randomBytes
import java.util.UUID

class PopopxMeshReverseBeaconGrant private constructor(
  val v: Int,
  val beaconId: String,
  val islandPub: String,
  val replyBeacon: PopopxReverseReplyBeacon,
  val issuedAt: Long,
) {
  val islandPublicKey: ByteArray?
    get() {
      val raw = PopopxReverseMeshBridgeCodec.decodeBase64UrlStrict(islandPub) ?: return null
      return raw.takeIf { it.size == PopopxMeshIdentity.KEY_BYTE_COUNT }
    }

  val isStructurallyValid: Boolean
    get() {
      val key = islandPublicKey ?: return false
      return v == SCHEMA_VERSION &&
        PopopxReverseMeshBridgeCodec.isValidBeaconId(beaconId) &&
        PopopxReverseMeshBridgeCodec.isValidCurvePublicKeyBytes(key) &&
        replyBeacon.isStructurallyValid &&
        replyBeacon.beaconId == beaconId &&
        replyBeacon.islandPub.contentEquals(key) &&
        issuedAt > 0
    }

  fun isValid(nowMs: Long): Boolean =
    kotlin.math.abs(issuedAt - nowMs) <= PopopxReverseMeshBridgeLimits.CLOCK_SKEW_MS &&
      replyBeacon.isValid(nowMs)

  fun encodedPayload(): String? {
    if (!isStructurallyValid) return null
    val beaconJson = PopopxReverseMeshBridgeCodec.encodeReplyBeacon(replyBeacon) ?: return null
    val json = buildString {
      append("{\"beacon_id\":")
      append(PopopxMeshEnvelope.jsonString(beaconId))
      append(",\"island_pub\":")
      append(PopopxMeshEnvelope.jsonString(islandPub))
      append(",\"issued_at\":")
      append(issuedAt)
      append(",\"reply_beacon\":")
      append(beaconJson)
      append(",\"v\":")
      append(SCHEMA_VERSION)
      append('}')
    }.encodeToByteArray()
    return PopopxReverseMeshBridgeCodec.encodeBase64Url(json)
  }

  fun encodedText(): String? {
    val payload = encodedPayload() ?: return null
    val text = WIRE_PREFIX + payload
    return text.takeIf { it.encodeToByteArray().size <= PopopxReverseMeshBridgeLimits.MAX_GRANT_TEXT_BYTES }
  }

  override fun equals(other: Any?): Boolean =
    other is PopopxMeshReverseBeaconGrant &&
      other.v == v &&
      other.beaconId == beaconId &&
      other.islandPub == islandPub &&
      other.replyBeacon == replyBeacon &&
      other.issuedAt == issuedAt

  override fun hashCode(): Int {
    var result = v
    result = 31 * result + beaconId.hashCode()
    result = 31 * result + islandPub.hashCode()
    result = 31 * result + replyBeacon.hashCode()
    result = 31 * result + issuedAt.hashCode()
    return result
  }

  override fun toString(): String =
    "PopopxMeshReverseBeaconGrant(v=$v, beaconId=$beaconId, islandPub=${islandPub.take(8)}, issuedAt=$issuedAt)"

  companion object {
    const val WIRE_PREFIX: String = PopopxReverseMeshBridgeWire.GRANT_PREFIX
    const val SCHEMA_VERSION: Int = 1

    fun of(
      beaconId: String,
      islandPublicKey: ByteArray,
      replyBeacon: PopopxReverseReplyBeacon,
      issuedAt: Long,
    ): PopopxMeshReverseBeaconGrant? {
      if (!PopopxReverseMeshBridgeCodec.isValidBeaconId(beaconId)) return null
      if (!PopopxReverseMeshBridgeCodec.isValidCurvePublicKeyBytes(islandPublicKey)) return null
      if (!replyBeacon.isStructurallyValid) return null
      if (replyBeacon.beaconId != beaconId) return null
      if (!replyBeacon.islandPub.contentEquals(islandPublicKey)) return null
      if (issuedAt <= 0L) return null
      return PopopxMeshReverseBeaconGrant(
        v = SCHEMA_VERSION,
        beaconId = beaconId,
        islandPub = PopopxReverseMeshBridgeCodec.encodeBase64Url(islandPublicKey),
        replyBeacon = replyBeacon,
        issuedAt = issuedAt,
      )
    }

    fun create(
      beaconId: String,
      islandPublicKey: ByteArray,
      replyBeacon: PopopxReverseReplyBeacon,
      issuedAt: Long,
    ): PopopxMeshReverseBeaconGrant? = of(beaconId, islandPublicKey, replyBeacon, issuedAt)

    operator fun invoke(
      beaconId: String,
      islandPublicKey: ByteArray,
      replyBeacon: PopopxReverseReplyBeacon,
      issuedAt: Long,
    ): PopopxMeshReverseBeaconGrant? = of(beaconId, islandPublicKey, replyBeacon, issuedAt)

    fun parse(text: String): Result<PopopxMeshReverseBeaconGrant> {
      if (text.encodeToByteArray().size > PopopxReverseMeshBridgeLimits.MAX_GRANT_TEXT_BYTES ||
        !text.startsWith(WIRE_PREFIX)
      ) return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      val encoded = text.substring(WIRE_PREFIX.length)
      val data = PopopxReverseMeshBridgeCodec.decodeBase64UrlStrict(encoded)
        ?: return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      if (PopopxReverseMeshBridgeCodec.encodeBase64Url(data) != encoded) {
        return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      }
      val json = decodeBridgeUtf8Strict(data) ?: return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      val fields = JsonFlatReader(json, rejectDuplicateKeys = true).readObject()
        ?: return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      val version = when (val value = fields["v"]) {
        null, is JsonValue.Null -> return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
        is JsonValue.Num -> PopopxMeshEnvelope.signedInt(value.literal)
          ?: return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
        else -> return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      }
      if (version != SCHEMA_VERSION) return PopopxMeshReverseError.INVALID_VERSION.fail()

      val rawBeaconId = when (val value = fields["beacon_id"]) {
        null, is JsonValue.Null -> return PopopxMeshReverseError.INVALID_BEACON_ID.fail()
        is JsonValue.Str -> value.text
        else -> return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      }
      if (!PopopxReverseMeshBridgeCodec.isValidBeaconId(rawBeaconId)) {
        return PopopxMeshReverseError.INVALID_BEACON_ID.fail()
      }
      val beaconId = rawBeaconId

      val rawIslandPub = when (val value = fields["island_pub"]) {
        null, is JsonValue.Null -> return PopopxMeshReverseError.INVALID_PUBLIC_KEY.fail()
        is JsonValue.Str -> value.text
        else -> return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      }
      val islandKey = PopopxReverseMeshBridgeCodec.decodeBase64UrlStrict(rawIslandPub)
        ?.takeIf { it.size == PopopxMeshIdentity.KEY_BYTE_COUNT }
        ?: return PopopxMeshReverseError.INVALID_PUBLIC_KEY.fail()
      if (PopopxReverseMeshBridgeCodec.encodeBase64Url(islandKey) != rawIslandPub ||
        !PopopxReverseMeshBridgeCodec.isValidCurvePublicKeyBytes(islandKey)
      ) return PopopxMeshReverseError.INVALID_PUBLIC_KEY.fail()

      val rawBeaconObj = when (val value = fields["reply_beacon"]) {
        null, is JsonValue.Null -> return PopopxMeshReverseError.INVALID_REPLY_BEACON.fail()
        is JsonValue.Obj -> value.fields
        else -> return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      }
      val nestedVersion = when (val value = rawBeaconObj["v"]) {
        null, is JsonValue.Null -> return PopopxMeshReverseError.INVALID_REPLY_BEACON.fail()
        is JsonValue.Num -> PopopxMeshEnvelope.signedInt(value.literal)
          ?: return PopopxMeshReverseError.INVALID_REPLY_BEACON.fail()
        else -> return PopopxMeshReverseError.INVALID_REPLY_BEACON.fail()
      }
      if (nestedVersion != PopopxReverseMeshBridgeLimits.SCHEMA_VERSION) {
        return PopopxMeshReverseError.INVALID_REPLY_BEACON.fail()
      }
      val beaconIdInReply = (rawBeaconObj["beacon_id"] as? JsonValue.Str)?.text
        ?: return PopopxMeshReverseError.INVALID_REPLY_BEACON.fail()
      val relayRaw = (rawBeaconObj["relay_address"] as? JsonValue.Str)?.text
        ?: return PopopxMeshReverseError.INVALID_REPLY_BEACON.fail()
      val queueRaw = (rawBeaconObj["queue_id"] as? JsonValue.Str)?.text
        ?: return PopopxMeshReverseError.INVALID_REPLY_BEACON.fail()
      val beaconIslandRaw = (rawBeaconObj["island_pub"] as? JsonValue.Str)?.text
        ?: return PopopxMeshReverseError.INVALID_REPLY_BEACON.fail()
      val fullLink = when (val value = rawBeaconObj["full_link"]) {
        null, is JsonValue.Null -> null
        is JsonValue.Str -> value.text.trim().takeIf { it.isNotEmpty() }
          ?: return PopopxMeshReverseError.INVALID_REPLY_BEACON.fail()
        else -> return PopopxMeshReverseError.INVALID_REPLY_BEACON.fail()
      }
      val expiresAt = (rawBeaconObj["expires_at"] as? JsonValue.Num)
        ?.let { signedLongValue(it.literal) }
        ?: return PopopxMeshReverseError.INVALID_REPLY_BEACON.fail()
      if (beaconIdInReply != beaconId || beaconIslandRaw != rawIslandPub) {
        return PopopxMeshReverseError.INVALID_REPLY_BEACON.fail()
      }
      val replyBeacon = PopopxReverseReplyBeacon(
        beaconId = beaconIdInReply,
        islandPub = islandKey.copyOf(),
        expiresAt = expiresAt,
        relayAddress = relayRaw.trim(),
        queueId = queueRaw.trim(),
        fullInvitationLink = fullLink,
      )
      if (!replyBeacon.isStructurallyValid) {
        return PopopxMeshReverseError.INVALID_REPLY_BEACON.fail()
      }

      val issuedAt = when (val value = fields["issued_at"]) {
        null, is JsonValue.Null -> return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
        is JsonValue.Num -> signedLongValue(value.literal)
          ?: return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
        else -> return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      }
      if (issuedAt <= 0L) return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      val grant = of(beaconId, islandKey, replyBeacon, issuedAt)
        ?: return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      return Result.success(grant)
    }

    fun decode(text: String): PopopxMeshReverseBeaconGrant? = parse(text).getOrNull()

    private fun signedLongValue(literal: String): Long? {
      if (!JSON_NUMBER_GRAMMAR.matches(literal)) return null
      val value = runCatching {
        java.math.BigDecimal(literal).toBigIntegerExact()
      }.getOrNull() ?: return null
      if (value.bitLength() > 63) return null
      return value.toLong()
    }
  }
}

class PopopxReverseMeshBeaconNack private constructor(
  val v: Int,
  val beaconId: String,
  val reason: String,
) {
  val isStructurallyValid: Boolean
    get() = v == SCHEMA_VERSION &&
      PopopxReverseMeshBridgeCodec.isValidBeaconId(beaconId) &&
      REASON_REGEX.matches(reason)

  fun encodedPayload(): String? {
    if (!isStructurallyValid) return null
    val json = buildString {
      append("{\"beacon_id\":")
      append(PopopxMeshEnvelope.jsonString(beaconId))
      append(",\"reason\":")
      append(PopopxMeshEnvelope.jsonString(reason))
      append(",\"v\":")
      append(SCHEMA_VERSION)
      append('}')
    }.encodeToByteArray()
    return PopopxReverseMeshBridgeCodec.encodeBase64Url(json)
  }

  fun encodedText(): String? {
    val payload = encodedPayload() ?: return null
    val text = WIRE_PREFIX + payload
    return text.takeIf { it.encodeToByteArray().size <= PopopxReverseMeshBridgeLimits.MAX_NACK_TEXT_BYTES }
  }

  override fun equals(other: Any?): Boolean =
    other is PopopxReverseMeshBeaconNack &&
      other.v == v &&
      other.beaconId == beaconId &&
      other.reason == reason

  override fun hashCode(): Int {
    var result = v
    result = 31 * result + beaconId.hashCode()
    result = 31 * result + reason.hashCode()
    return result
  }

  override fun toString(): String =
    "PopopxReverseMeshBeaconNack(v=$v, beaconId=$beaconId, reason=$reason)"

  companion object {
    const val WIRE_PREFIX: String = PopopxReverseMeshBridgeWire.NACK_PREFIX
    const val SCHEMA_VERSION: Int = 1
    private val REASON_REGEX = Regex("^[a-z0-9_]{1,64}$")
    private val KNOWN_KEYS: Set<String> = setOf("beacon_id", "reason", "v")

    fun of(beaconId: String, reason: String): PopopxReverseMeshBeaconNack? {
      if (!PopopxReverseMeshBridgeCodec.isValidBeaconId(beaconId)) return null
      if (!REASON_REGEX.matches(reason)) return null
      return PopopxReverseMeshBeaconNack(SCHEMA_VERSION, beaconId, reason)
    }

    fun parse(text: String): Result<PopopxReverseMeshBeaconNack> {
      if (text.encodeToByteArray().size > PopopxReverseMeshBridgeLimits.MAX_NACK_TEXT_BYTES ||
        !text.startsWith(WIRE_PREFIX)
      ) return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      val encoded = text.substring(WIRE_PREFIX.length)
      val data = PopopxReverseMeshBridgeCodec.decodeBase64UrlStrict(encoded)
        ?: return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      if (PopopxReverseMeshBridgeCodec.encodeBase64Url(data) != encoded) {
        return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      }
      val json = decodeBridgeUtf8Strict(data) ?: return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      val fields = JsonFlatReader(json, rejectDuplicateKeys = true).readObject()
        ?: return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      if (fields.keys.any { it !in KNOWN_KEYS }) return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      val version = when (val value = fields["v"]) {
        null, is JsonValue.Null -> return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
        is JsonValue.Num -> PopopxMeshEnvelope.signedInt(value.literal)
          ?: return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
        else -> return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      }
      if (version != SCHEMA_VERSION) return PopopxMeshReverseError.INVALID_VERSION.fail()
      val beaconId = when (val value = fields["beacon_id"]) {
        null, is JsonValue.Null -> return PopopxMeshReverseError.INVALID_BEACON_ID.fail()
        is JsonValue.Str -> value.text
        else -> return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      }
      if (!PopopxReverseMeshBridgeCodec.isValidBeaconId(beaconId)) {
        return PopopxMeshReverseError.INVALID_BEACON_ID.fail()
      }
      val reason = when (val value = fields["reason"]) {
        null, is JsonValue.Null -> return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
        is JsonValue.Str -> value.text
        else -> return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      }
      val nack = of(beaconId, reason) ?: return PopopxMeshReverseError.INVALID_PAYLOAD.fail()
      return Result.success(nack)
    }

    fun decode(text: String): PopopxReverseMeshBeaconNack? = parse(text).getOrNull()
  }
}

data class PopopxMeshBlindRelayRegistration(
  val registration: PopopxReverseRegistration,
  val registrationPayload: String,
  val registrationText: String,
  val beaconId: String,
  val bridgeMeshPublicKeyHex: String,
  val issuedAtMs: Long,
  val expiresAtMs: Long,
)

class PopopxMeshBlindRelayDownlinkEntry(
  val beaconId: String,
  val bridgeMeshPublicKeyHex: String,
  val islandPublicKey: ByteArray,
  val expiresAtMs: Long,
  val replyBeacon: PopopxReverseReplyBeacon?,
) {
  override fun equals(other: Any?): Boolean =
    other is PopopxMeshBlindRelayDownlinkEntry &&
      other.beaconId == beaconId &&
      other.bridgeMeshPublicKeyHex == bridgeMeshPublicKeyHex &&
      other.islandPublicKey.contentEquals(islandPublicKey) &&
      other.expiresAtMs == expiresAtMs &&
      other.replyBeacon == replyBeacon

  override fun hashCode(): Int {
    var result = beaconId.hashCode()
    result = 31 * result + bridgeMeshPublicKeyHex.hashCode()
    result = 31 * result + islandPublicKey.contentHashCode()
    result = 31 * result + expiresAtMs.hashCode()
    result = 31 * result + (replyBeacon?.hashCode() ?: 0)
    return result
  }
}

class PopopxMeshBlindRelayGrantRecord(
  val beaconId: String,
  val islandMeshPublicKeyHex: String,
  val replyBeacon: PopopxReverseReplyBeacon,
  val issuedAtMs: Long,
  val expiresAtMs: Long,
) {
  override fun equals(other: Any?): Boolean =
    other is PopopxMeshBlindRelayGrantRecord &&
      other.beaconId == beaconId &&
      other.islandMeshPublicKeyHex == islandMeshPublicKeyHex &&
      other.replyBeacon == replyBeacon &&
      other.issuedAtMs == issuedAtMs &&
      other.expiresAtMs == expiresAtMs

  override fun hashCode(): Int {
    var result = beaconId.hashCode()
    result = 31 * result + islandMeshPublicKeyHex.hashCode()
    result = 31 * result + replyBeacon.hashCode()
    result = 31 * result + issuedAtMs.hashCode()
    result = 31 * result + expiresAtMs.hashCode()
    return result
  }
}

/** Island-side anonymous blind-relay ledger: in-memory only, never touches contacts or chats. */
class PopopxMeshBlindRelayIsland(
  private val admissionProvider: (String) -> Boolean = {
    PopopxMeshAdvancedSettings().admitsReverseBeaconRegistrant(it)
  },
  private val nowMillis: () -> Long = { System.currentTimeMillis() },
  private val beaconIDProvider: () -> String = { UUID.randomUUID().toString().lowercase() },
  private val nonceProvider: () -> ByteArray = {
    randomBytes(PopopxReverseMeshBridgeLimits.BEACON_NONCE_BYTES)
  },
  private val ttlSeconds: Int = PopopxReverseMeshBridgeLimits.DEFAULT_TTL_SEC,
  maxEntries: Int = PopopxReverseMeshBridgeLimits.MAX_BEACONS,
) {
  private class Entry(
    val beaconId: String,
    val bridgeMeshPublicKeyHex: String,
    val islandPublicKey: ByteArray,
    val nonce: ByteArray,
    val issuedAtMs: Long,
    var expiresAtMs: Long,
    var replyBeacon: PopopxReverseReplyBeacon?,
    var grantOrder: Long = 0L,
  )

  private val lock = Any()
  private val maxEntries: Int = maxOf(1, maxEntries)
  private val entries = LinkedHashMap<String, Entry>()
  private val latestByBridge = HashMap<String, String>()
  private var grantSequence: Long = 0L

  fun prepareAnonymousRegistration(
    bridgeMeshPublicKeyHex: String,
    islandIdentity: PopopxMeshIdentity,
    ttlSec: Int? = null,
    now: Long? = null,
  ): Result<PopopxMeshBlindRelayRegistration> {
    val bridgeKey = PopopxReverseMeshBridgeCodec.canonicalMeshPublicKeyHex(bridgeMeshPublicKeyHex)
      ?: return PopopxMeshReverseError.UNAUTHORIZED_SENDER.fail()
    val ttl = ttlSec ?: ttlSeconds
    if (!PopopxReverseMeshBridgeCodec.isValidTtlSeconds(ttl)) {
      return PopopxMeshReverseError.INVALID_TTL.fail()
    }
    synchronized(lock) {
      if (!admissionProvider(bridgeKey)) {
        return PopopxMeshReverseError.UNAUTHORIZED_SENDER.fail()
      }
      val nowMs = now ?: nowMillis()
      val beaconId = beaconIDProvider().trim()
      if (!PopopxReverseMeshBridgeCodec.isValidBeaconId(beaconId)) {
        return PopopxMeshReverseError.INVALID_BEACON_ID.fail()
      }
      val nonce = nonceProvider().copyOf()
      if (nonce.size != PopopxReverseMeshBridgeLimits.BEACON_NONCE_BYTES) {
        return PopopxMeshReverseError.INVALID_NONCE.fail()
      }
      val expiresAtMs = nowMs + ttl.toLong() * 1_000L
      val registration = PopopxReverseRegistration(
        beaconId = beaconId,
        islandPub = islandIdentity.publicKey.copyOf(),
        issuedAt = nowMs,
        nonce = nonce,
        ttlSec = ttl,
      )
      val registrationText = PopopxReverseMeshBridgeCodec.encodeRegistration(registration)
        ?: return PopopxMeshReverseError.INVALID_REGISTRATION.fail()
      if (!registrationText.startsWith(PopopxReverseMeshBridgeWire.REGISTRATION_PREFIX)) {
        return PopopxMeshReverseError.INVALID_REGISTRATION.fail()
      }
      val payload = registrationText.removePrefix(PopopxReverseMeshBridgeWire.REGISTRATION_PREFIX)
      if (payload.isEmpty() ||
        registrationText.encodeToByteArray().size > PopopxReverseMeshBridgeLimits.MAX_REGISTRATION_TEXT_BYTES
      ) {
        return PopopxMeshReverseError.INVALID_REGISTRATION.fail()
      }
      pruneLocked(nowMs)
      if (entries.size >= maxEntries) {
        val oldest = entries.values.minByOrNull { it.expiresAtMs }
        if (oldest != null) {
          entries.remove(oldest.beaconId)
          if (latestByBridge[oldest.bridgeMeshPublicKeyHex] == oldest.beaconId) {
            latestByBridge.remove(oldest.bridgeMeshPublicKeyHex)
            entries.values
              .filter { it.bridgeMeshPublicKeyHex == oldest.bridgeMeshPublicKeyHex }
              .maxWithOrNull(
                compareBy<Entry>({ it.issuedAtMs }, { it.expiresAtMs }),
              )
              ?.let { latestByBridge[oldest.bridgeMeshPublicKeyHex] = it.beaconId }
          }
        }
      }
      entries[beaconId] = Entry(
        beaconId = beaconId,
        bridgeMeshPublicKeyHex = bridgeKey,
        islandPublicKey = islandIdentity.publicKey.copyOf(),
        nonce = nonce,
        issuedAtMs = nowMs,
        expiresAtMs = expiresAtMs,
        replyBeacon = null,
      )
      latestByBridge[bridgeKey] = beaconId
      return Result.success(
        PopopxMeshBlindRelayRegistration(
          registration = registration,
          registrationPayload = payload,
          registrationText = registrationText,
          beaconId = beaconId,
          bridgeMeshPublicKeyHex = bridgeKey,
          issuedAtMs = nowMs,
          expiresAtMs = expiresAtMs,
        ),
      )
    }
  }

  fun acceptGrant(
    text: String,
    fromBridgeMeshPublicKeyHex: String,
    now: Long? = null,
  ): Result<PopopxReverseReplyBeacon> {
    val bridgeKey = PopopxReverseMeshBridgeCodec.canonicalMeshPublicKeyHex(fromBridgeMeshPublicKeyHex)
      ?: return PopopxMeshReverseError.UNAUTHORIZED_SENDER.fail()
    synchronized(lock) {
      if (!admissionProvider(bridgeKey)) {
        return PopopxMeshReverseError.UNAUTHORIZED_SENDER.fail()
      }
      val grant = PopopxMeshReverseBeaconGrant.parse(text).getOrElse {
        val error = (it as? PopopxMeshReverseException)?.error
          ?: PopopxMeshReverseError.INVALID_PAYLOAD
        return error.fail()
      }
      val nowMs = now ?: nowMillis()
      if (kotlin.math.abs(grant.issuedAt - nowMs) > PopopxReverseMeshBridgeLimits.CLOCK_SKEW_MS) {
        return PopopxMeshReverseError.STALE_REGISTRATION.fail()
      }
      val islandPublicKey = grant.islandPublicKey
      if (islandPublicKey == null || grant.replyBeacon.deliveryHeader == null) {
        return PopopxMeshReverseError.INVALID_REPLY_BEACON.fail()
      }
      if (grant.replyBeacon.expiresAt <= nowMs) {
        return PopopxMeshReverseError.EXPIRED_BEACON.fail()
      }
      val entry = entries[grant.beaconId]
        ?: return PopopxMeshReverseError.UNKNOWN_BEACON.fail()
      if (entry.bridgeMeshPublicKeyHex != bridgeKey ||
        !entry.islandPublicKey.contentEquals(islandPublicKey)
      ) {
        return PopopxMeshReverseError.UNKNOWN_BEACON.fail()
      }
      if (entry.expiresAtMs <= nowMs) {
        entries.remove(grant.beaconId)
        if (latestByBridge[entry.bridgeMeshPublicKeyHex] == grant.beaconId) {
          latestByBridge.remove(entry.bridgeMeshPublicKeyHex)
        }
        return PopopxMeshReverseError.EXPIRED_BEACON.fail()
      }
      val maxExpiry = nowMs + PopopxReverseMeshBridgeLimits.MAX_TTL_SEC.toLong() * 1_000L
      entry.expiresAtMs = minOf(maxOf(entry.expiresAtMs, grant.replyBeacon.expiresAt), maxExpiry)
      entry.replyBeacon = grant.replyBeacon.copy(islandPub = grant.replyBeacon.islandPub.copyOf())
      entry.grantOrder = ++grantSequence
      pruneLocked(nowMs)
      return Result.success(grant.replyBeacon)
    }
  }

  fun acceptNack(
    text: String,
    fromBridgeMeshPublicKeyHex: String,
    now: Long? = null,
  ): Result<PopopxReverseMeshBeaconNack> {
    val bridgeKey = PopopxReverseMeshBridgeCodec.canonicalMeshPublicKeyHex(fromBridgeMeshPublicKeyHex)
      ?: return PopopxMeshReverseError.UNAUTHORIZED_SENDER.fail()
    synchronized(lock) {
      if (!admissionProvider(bridgeKey)) {
        return PopopxMeshReverseError.UNAUTHORIZED_SENDER.fail()
      }
      val nack = PopopxReverseMeshBeaconNack.parse(text).getOrElse {
        val error = (it as? PopopxMeshReverseException)?.error
          ?: PopopxMeshReverseError.INVALID_PAYLOAD
        return error.fail()
      }
      pruneLocked(now ?: nowMillis())
      val entry = entries[nack.beaconId]
        ?: return PopopxMeshReverseError.UNKNOWN_BEACON.fail()
      if (entry.bridgeMeshPublicKeyHex != bridgeKey) {
        return PopopxMeshReverseError.BEACON_OWNED_BY_OTHER_PEER.fail()
      }
      entries.remove(nack.beaconId)
      if (latestByBridge[bridgeKey] == nack.beaconId) {
        latestByBridge.remove(bridgeKey)
        entries.values
          .filter { it.bridgeMeshPublicKeyHex == bridgeKey }
          .maxWithOrNull(compareBy<Entry>({ it.issuedAtMs }, { it.expiresAtMs }))
          ?.let { latestByBridge[bridgeKey] = it.beaconId }
      }
      return Result.success(nack)
    }
  }

  fun shouldRegisterOrRefresh(
    bridgeMeshPublicKeyHex: String,
    now: Long? = null,
  ): Boolean {
    val bridgeKey = PopopxReverseMeshBridgeCodec.canonicalMeshPublicKeyHex(bridgeMeshPublicKeyHex)
      ?: return false
    synchronized(lock) {
      if (!admissionProvider(bridgeKey)) return false
      val nowMs = now ?: nowMillis()
      pruneLocked(nowMs)
      val beaconId = latestByBridge[bridgeKey]
      val entry = beaconId?.let { entries[it] }
      if (entry == null || entry.expiresAtMs <= nowMs) return true
      val remainingMs = entry.expiresAtMs - nowMs
      return remainingMs <= PopopxReverseMeshBridgeLimits.REFRESH_LEAD_SECONDS.toLong() * 1_000L
    }
  }

  fun replyBeacon(
    forBridgeMeshPublicKeyHex: String? = null,
    now: Long? = null,
  ): PopopxReverseReplyBeacon? {
    val nowMs = now ?: nowMillis()
    synchronized(lock) {
      pruneLocked(nowMs)
      val bridgeKey = PopopxReverseMeshBridgeCodec.canonicalMeshPublicKeyHex(forBridgeMeshPublicKeyHex)
      if (bridgeKey != null && admissionProvider(bridgeKey)) {
        val beaconId = latestByBridge[bridgeKey]
        val entry = beaconId?.let { entries[it] }
        val beacon = entry?.replyBeacon
        if (entry != null && entry.expiresAtMs > nowMs &&
          beacon != null && beacon.expiresAt > nowMs
        ) {
          return beacon.copy(islandPub = beacon.islandPub.copyOf())
        }
      }
      return entries.values
        .mapNotNull { entry ->
          val beacon = entry.replyBeacon
          if (entry.expiresAtMs <= nowMs || !admissionProvider(entry.bridgeMeshPublicKeyHex) ||
            beacon == null || beacon.expiresAt <= nowMs
          ) {
            null
          } else {
            entry to beacon
          }
        }
        .maxWithOrNull(
          compareBy<Pair<Entry, PopopxReverseReplyBeacon>>(
            { it.first.grantOrder },
            { it.second.expiresAt },
            { it.second.beaconId },
          ),
        )
        ?.second
        ?.let { it.copy(islandPub = it.islandPub.copyOf()) }
    }
  }

  fun latestReplyBeacon(now: Long? = null): PopopxReverseReplyBeacon? =
    replyBeacon(forBridgeMeshPublicKeyHex = null, now = now)

  fun validateDownlink(
    beaconId: String,
    islandPublicKey: ByteArray,
    bridgeMeshPublicKeyHex: String,
    now: Long? = null,
  ): Result<PopopxMeshBlindRelayDownlinkEntry> {
    val nowMs = now ?: nowMillis()
    synchronized(lock) {
      val entry = entries[beaconId]
      if (entry == null) {
        pruneLocked(nowMs)
        return PopopxMeshReverseError.UNKNOWN_BEACON.fail()
      }
      if (entry.expiresAtMs <= nowMs) {
        entries.remove(beaconId)
        if (latestByBridge[entry.bridgeMeshPublicKeyHex] == beaconId) {
          latestByBridge.remove(entry.bridgeMeshPublicKeyHex)
        }
        pruneLocked(nowMs)
        return PopopxMeshReverseError.EXPIRED_BEACON.fail()
      }
      pruneLocked(nowMs)
      if (!entry.islandPublicKey.contentEquals(islandPublicKey)) {
        return PopopxMeshReverseError.UNKNOWN_BEACON.fail()
      }
      val bridgeKey = PopopxReverseMeshBridgeCodec.canonicalMeshPublicKeyHex(bridgeMeshPublicKeyHex)
      if (bridgeKey == null || bridgeKey != entry.bridgeMeshPublicKeyHex) {
        return PopopxMeshReverseError.UNAUTHORIZED_SENDER.fail()
      }
      if (!admissionProvider(bridgeKey)) {
        return PopopxMeshReverseError.UNAUTHORIZED_SENDER.fail()
      }
      return Result.success(
        PopopxMeshBlindRelayDownlinkEntry(
          beaconId = entry.beaconId,
          bridgeMeshPublicKeyHex = entry.bridgeMeshPublicKeyHex,
          islandPublicKey = entry.islandPublicKey.copyOf(),
          expiresAtMs = entry.expiresAtMs,
          replyBeacon = entry.replyBeacon?.let { it.copy(islandPub = it.islandPub.copyOf()) },
        ),
      )
    }
  }

  fun discardBeacon(beaconId: String) {
    synchronized(lock) {
      val removed = entries.remove(beaconId) ?: return
      if (latestByBridge[removed.bridgeMeshPublicKeyHex] != beaconId) return
      latestByBridge.remove(removed.bridgeMeshPublicKeyHex)
      entries.values
        .filter { it.bridgeMeshPublicKeyHex == removed.bridgeMeshPublicKeyHex }
        .maxWithOrNull(compareBy<Entry>({ it.issuedAtMs }, { it.expiresAtMs }))
        ?.let { latestByBridge[removed.bridgeMeshPublicKeyHex] = it.beaconId }
    }
  }

  fun count(now: Long? = null): Int {
    val nowMs = now ?: nowMillis()
    synchronized(lock) {
      pruneLocked(nowMs)
      return entries.size
    }
  }

  fun reset() {
    synchronized(lock) {
      entries.clear()
      latestByBridge.clear()
      grantSequence = 0L
    }
  }

  private fun pruneLocked(nowMs: Long) {
    val expired = entries.values.filter { it.expiresAtMs <= nowMs }.map { it.beaconId }
    for (beaconId in expired) {
      val entry = entries.remove(beaconId) ?: continue
      if (latestByBridge[entry.bridgeMeshPublicKeyHex] == beaconId) {
        latestByBridge.remove(entry.bridgeMeshPublicKeyHex)
      }
    }
  }
}

class PopopxReverseReceivedMessage(
  val localItemId: Long,
  val messageId: String,
  val packetId: String,
  val beaconId: String,
  val text: String,
  val senderPublicKey: ByteArray,
  val receivedAtMs: Long,
) {
  val senderMeshPublicKeyHex: String get() = senderPublicKey.meshHex()

  override fun equals(other: Any?): Boolean =
    other is PopopxReverseReceivedMessage &&
      other.localItemId == localItemId &&
      other.messageId == messageId &&
      other.packetId == packetId &&
      other.beaconId == beaconId &&
      other.text == text &&
      other.senderPublicKey.contentEquals(senderPublicKey) &&
      other.receivedAtMs == receivedAtMs

  override fun hashCode(): Int {
    var result = localItemId.hashCode()
    result = 31 * result + messageId.hashCode()
    result = 31 * result + packetId.hashCode()
    result = 31 * result + beaconId.hashCode()
    result = 31 * result + text.hashCode()
    result = 31 * result + senderPublicKey.contentHashCode()
    result = 31 * result + receivedAtMs.hashCode()
    return result
  }
}

sealed class PopopxReverseReceiveOutcome {
  data class Delivered(val message: PopopxReverseReceivedMessage) : PopopxReverseReceiveOutcome()
  data class Duplicate(val messageId: String, val beaconId: String) : PopopxReverseReceiveOutcome()
}

class PopopxMeshBlindRelayIslandReceiver(
  private val island: PopopxMeshBlindRelayIsland,
  private val deduplicator: PopopxSharedMessageDeduplicator,
  private val identityProvider: suspend () -> PopopxMeshIdentity?,
  private val deliver: suspend (PopopxReverseReceivedMessage) -> Boolean,
  private val nowMillis: () -> Long = { System.currentTimeMillis() },
  private val localIDProvider: () -> Long = {
    val nanos = System.currentTimeMillis() * -1_000L
    nanos - (0..999).random()
  },
) {
  suspend fun receive(
    carrierText: String,
    senderMeshPublicKeyHex: String,
    now: Long? = null,
  ): Result<PopopxReverseReceiveOutcome> {
    val carrier = PopopxReverseMeshBridgeCodec.decodeCarrier(carrierText)
      ?: return PopopxMeshReverseError.INVALID_CARRIER.fail()
    val nowMs = now ?: nowMillis()
    val identity = identityProvider() ?: return PopopxMeshReverseError.CRYPTO_FAILED.fail()
    island.validateDownlink(
      beaconId = carrier.beaconId,
      islandPublicKey = identity.publicKey,
      bridgeMeshPublicKeyHex = senderMeshPublicKeyHex,
      now = nowMs,
    ).getOrElse {
      val error = (it as? PopopxMeshReverseException)?.error
        ?: PopopxMeshReverseError.UNKNOWN_BEACON
      return error.fail()
    }
    val opened = PopopxReverseMeshBridgeCrypto.openEnvelope(
      ciphertext = carrier.ciphertext,
      messageId = carrier.messageId,
      beaconId = carrier.beaconId,
      island = identity,
    ) ?: return PopopxMeshReverseError.CRYPTO_FAILED.fail()
    if (!deduplicator.claim(carrier.messageId, nowMs)) {
      return Result.success(
        PopopxReverseReceiveOutcome.Duplicate(carrier.messageId, carrier.beaconId),
      )
    }
    val message = PopopxReverseReceivedMessage(
      localItemId = localIDProvider(),
      messageId = carrier.messageId,
      packetId = carrier.packetId,
      beaconId = carrier.beaconId,
      text = opened.text,
      senderPublicKey = opened.senderPublicKey.copyOf(),
      receivedAtMs = nowMs,
    )
    val delivered = try {
      deliver(message)
    } catch (e: Throwable) {
      if (e is kotlinx.coroutines.CancellationException) throw e
      false
    }
    if (!delivered) {
      deduplicator.release(carrier.messageId)
      return PopopxMeshReverseError.DELIVERY_FAILED.fail()
    }
    return Result.success(PopopxReverseReceiveOutcome.Delivered(message))
  }
}

class PopopxMeshBlindRelayBridge(
  private val table: PopopxReverseBridgeRegistry,
  private val nowMillis: () -> Long = { System.currentTimeMillis() },
  maxEntries: Int = PopopxReverseMeshBridgeLimits.MAX_BEACONS,
) {
  private val lock = Any()
  private val maxEntries: Int = maxOf(1, maxEntries)
  private val grants = LinkedHashMap<String, PopopxMeshBlindRelayGrantRecord>()

  fun registerIsland(
    frameText: String,
    sourceMeshPublicKeyHex: String?,
    returnHeader: PopopxMeshSMPDeliveryHeader,
    now: Long? = null,
    fullInvitationLink: String? = null,
  ): Result<PopopxMeshReverseBeaconGrant> {
    val source = PopopxReverseMeshBridgeCodec.canonicalMeshPublicKeyHex(sourceMeshPublicKeyHex)
      ?: return PopopxMeshReverseError.UNAUTHORIZED_SENDER.fail()
    if (!returnHeader.isValid) return PopopxMeshReverseError.INVALID_REPLY_BEACON.fail()
    val queueId = resolveQueueId(returnHeader)
      ?: return PopopxMeshReverseError.INVALID_REPLY_BEACON.fail()
    val fullLink = fullInvitationLink?.trim()
    if (fullLink != null &&
      !PopopxReverseMeshBridgeCodec.isValidFullInvitationLink(
        fullLink,
        returnHeader.relayAddress.trim(),
        queueId,
      )
    ) return PopopxMeshReverseError.INVALID_REPLY_BEACON.fail()
    val outcome = table.register(source, frameText, now)
    val registered = when (outcome) {
      is PopopxReverseRegistrationOutcome.Accepted -> outcome
      is PopopxReverseRegistrationOutcome.Rejected ->
        return errorForRejection(outcome.reason).fail()
    }
    val beacon = table.activeBeacon(registered.beaconId, now)
      ?: return PopopxMeshReverseError.INVALID_REPLY_BEACON.fail()
    val replyBeacon = PopopxReverseReplyBeacon(
      beaconId = registered.beaconId,
      islandPub = beacon.islandPub.copyOf(),
      expiresAt = registered.expiresAt,
      relayAddress = returnHeader.relayAddress.trim(),
      queueId = queueId,
      fullInvitationLink = fullLink,
    )
    if (!replyBeacon.isStructurallyValid) {
      return PopopxMeshReverseError.INVALID_REPLY_BEACON.fail()
    }
    val nowMs = now ?: nowMillis()
    val grant = PopopxMeshReverseBeaconGrant.of(
      beaconId = registered.beaconId,
      islandPublicKey = beacon.islandPub,
      replyBeacon = replyBeacon,
      issuedAt = nowMs,
    ) ?: return PopopxMeshReverseError.INVALID_REGISTRATION.fail()
    remember(
      PopopxMeshBlindRelayGrantRecord(
        beaconId = registered.beaconId,
        islandMeshPublicKeyHex = registered.islandMeshPubHex,
        replyBeacon = replyBeacon,
        issuedAtMs = nowMs,
        expiresAtMs = registered.expiresAt,
      ),
      nowMs,
    )
    return Result.success(grant)
  }

  fun issuedGrant(beaconId: String, now: Long? = null): PopopxMeshBlindRelayGrantRecord? {
    val nowMs = now ?: nowMillis()
    synchronized(lock) {
      pruneLocked(nowMs)
      val record = grants[beaconId] ?: return null
      if (record.expiresAtMs <= nowMs) return null
      return record
    }
  }

  fun count(now: Long? = null): Int {
    val nowMs = now ?: nowMillis()
    synchronized(lock) {
      pruneLocked(nowMs)
      return grants.size
    }
  }

  fun purge(now: Long? = null): Int {
    val nowMs = now ?: nowMillis()
    synchronized(lock) {
      val before = grants.size
      pruneLocked(nowMs)
      return before - grants.size
    }
  }

  fun reset() {
    synchronized(lock) { grants.clear() }
  }

  private fun remember(record: PopopxMeshBlindRelayGrantRecord, nowMs: Long) {
    synchronized(lock) {
      pruneLocked(nowMs)
      if (!grants.containsKey(record.beaconId) && grants.size >= maxEntries) {
        val oldest = grants.values.minByOrNull { it.expiresAtMs }
        if (oldest != null) grants.remove(oldest.beaconId)
      }
      grants[record.beaconId] = record
    }
  }

  private fun pruneLocked(nowMs: Long) {
    val expired = grants.values.filter { it.expiresAtMs <= nowMs }.map { it.beaconId }
    for (id in expired) grants.remove(id)
  }

  private fun errorForRejection(reason: String): PopopxMeshReverseError = when (reason) {
    "unauthorized_sender" -> PopopxMeshReverseError.UNAUTHORIZED_SENDER
    "invalid_registration" -> PopopxMeshReverseError.INVALID_REGISTRATION
    "invalid_issued_at", "stale_issued_at" -> PopopxMeshReverseError.STALE_REGISTRATION
    "replay_nonce" -> PopopxMeshReverseError.REPLAYED_NONCE
    "rate_limited" -> PopopxMeshReverseError.RATE_LIMITED
    "beacon_owned" -> PopopxMeshReverseError.BEACON_OWNED_BY_OTHER_PEER
    else -> PopopxMeshReverseError.INVALID_REGISTRATION
  }

  companion object {
    fun resolveQueueId(header: PopopxMeshSMPDeliveryHeader): String? {
      if (!header.isValid) return null
      val derived = header.queueID
        ?: PopopxMeshBridgeHeaderBuilder.queueID(header.relayAddress)
        ?: header.recipientKey.trim().takeIf {
          PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(it) != null
        }
      val queueId = derived?.trim() ?: return null
      if (queueId.isEmpty() ||
        queueId.encodeToByteArray().size > PopopxReverseMeshBridgeLimits.MAX_QUEUE_ID_BYTES
      ) return null
      return queueId
    }
  }
}

interface PopopxAnonymousSMPDelivering {
  suspend fun deliverAnonymousText(
    text: String,
    to: PopopxMeshSMPDeliveryHeader,
  ): Result<String>
}

class PopopxAnonymousSMPHandler(
  private val deliver: suspend (String, PopopxMeshSMPDeliveryHeader) -> Result<String>,
) : PopopxAnonymousSMPDelivering {
  override suspend fun deliverAnonymousText(
    text: String,
    to: PopopxMeshSMPDeliveryHeader,
  ): Result<String> = deliver(text, to)
}

/** Host seam mirroring the iOS anonymous queue writer; absent handler means fail-closed. */
class PopopxAnonymousSMPTransport {
  private val lock = Any()
  private var handler: PopopxAnonymousSMPDelivering? = null

  fun register(handler: PopopxAnonymousSMPDelivering?) {
    synchronized(lock) { this.handler = handler }
  }

  fun currentHandler(): PopopxAnonymousSMPDelivering? = synchronized(lock) { handler }

  suspend fun deliver(
    text: String,
    to: PopopxMeshSMPDeliveryHeader,
  ): Result<String> {
    if (!to.isValid) return Result.failure(PopopxMeshBridgeError.InvalidDeliveryHeader)
    val trimmed = text.trim()
    if (trimmed.isEmpty() ||
      trimmed.encodeToByteArray().size > PopopxReverseMeshBridgeLimits.MAX_CARRIER_TEXT_BYTES
    ) return Result.failure(PopopxMeshBridgeError.InvalidEnvelope)
    val current = currentHandler() ?: return Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
    return current.deliverAnonymousText(text, to)
  }

  companion object {
    val shared: PopopxAnonymousSMPTransport by lazy { PopopxAnonymousSMPTransport() }
  }
}


class PopopxMeshBridgeDeliveryReceipt private constructor(
  val ack: PopopxMeshBridgeAck,
  val ackText: String,
  val beacon: PopopxReverseReplyBeacon,
  val deliveryHeader: PopopxMeshSMPDeliveryHeader,
) {
  override fun equals(other: Any?): Boolean =
    other is PopopxMeshBridgeDeliveryReceipt &&
      other.ack == ack &&
      other.ackText == ackText &&
      other.beacon == beacon &&
      other.deliveryHeader == deliveryHeader

  override fun hashCode(): Int {
    var result = ack.hashCode()
    result = 31 * result + ackText.hashCode()
    result = 31 * result + beacon.hashCode()
    result = 31 * result + deliveryHeader.hashCode()
    return result
  }

  companion object {
    fun of(
      carrier: PopopxMeshBridgeCarrier,
      replyBeacon: PopopxReverseReplyBeacon?,
      now: Long = System.currentTimeMillis(),
    ): PopopxMeshBridgeDeliveryReceipt? {
      val beacon = replyBeacon ?: return null
      if (!beacon.isValid(now)) return null
      val header = beacon.deliveryHeader ?: return null
      val ack = PopopxMeshBridgeAck.of(carrier.messageId) ?: return null
      val ackText = ack.encodedText() ?: return null
      return PopopxMeshBridgeDeliveryReceipt(ack, ackText, beacon, header)
    }

    operator fun invoke(
      carrier: PopopxMeshBridgeCarrier,
      replyBeacon: PopopxReverseReplyBeacon?,
      now: Long = System.currentTimeMillis(),
    ): PopopxMeshBridgeDeliveryReceipt? = of(carrier, replyBeacon, now)
  }
}

sealed class PopopxMeshBridgeReceiptOutcome {
  object SkippedNoLiveBeacon : PopopxMeshBridgeReceiptOutcome()
  object NoRelayContact : PopopxMeshBridgeReceiptOutcome()
  data class SendFailed(val relayContactId: Long) : PopopxMeshBridgeReceiptOutcome()
  data class Sent(
    val relayContactId: Long,
    val viaFallback: Boolean,
    val textBytes: Int,
  ) : PopopxMeshBridgeReceiptOutcome()
}

object PopopxMeshBridgeReceiptSender {
  suspend fun send(
    carrier: PopopxMeshBridgeCarrier,
    replyBeacon: PopopxReverseReplyBeacon?,
    fallbackRelayContactId: Long? = null,
    now: Long? = null,
    resolveContactId: suspend (PopopxMeshSMPDeliveryHeader) -> Long?,
    send: suspend (String, Long) -> List<Long>?,
    cleanup: suspend (Long, List<Long>) -> Unit,
  ): PopopxMeshBridgeReceiptOutcome {
    val receipt = PopopxMeshBridgeDeliveryReceipt.of(
      carrier = carrier,
      replyBeacon = replyBeacon,
      now = now ?: System.currentTimeMillis(),
    ) ?: return PopopxMeshBridgeReceiptOutcome.SkippedNoLiveBeacon
    val resolved = resolveContactId(receipt.deliveryHeader)
    val fallback = fallbackRelayContactId?.takeIf { it > 0L }
    val relayContactId = resolved ?: fallback
      ?: return PopopxMeshBridgeReceiptOutcome.NoRelayContact
    val viaFallback = resolved == null
    val sentIds = send(receipt.ackText, relayContactId)
      ?: return PopopxMeshBridgeReceiptOutcome.SendFailed(relayContactId)
    cleanup(relayContactId, sentIds)
    return PopopxMeshBridgeReceiptOutcome.Sent(
      relayContactId = relayContactId,
      viaFallback = viaFallback,
      textBytes = receipt.ackText.encodeToByteArray().size,
    )
  }
}
