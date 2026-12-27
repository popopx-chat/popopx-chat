package chat.popopx.meshtastic

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.locks.ReentrantLock

object CrossTransportLimits {
  const val MAX_BRIDGE_TEXT_UTF8_BYTES: Int = 140
  const val HOP_TTL_DEFAULT: Int = 3
  const val HOP_TTL_MAX: Int = 3
  const val MSG_UUID_BYTES: Int = 16
  const val A_EPHEMERAL_TAG_BYTES: Int = 8
  const val TARGET_ROUTE_HASH_BYTES: Int = 16
  const val HEADER_BYTES: Int = 42
  const val AEAD_TAG_BYTES: Int = 16
  const val UPLINK_PER_MINUTE: Int = 6
  const val RATE_WINDOW_MS: Long = 60_000L
  const val BATTERY_PAUSE_PERCENT: Int = 20
  const val ROUTE_TTL_MS: Long = 24L * 60L * 60L * 1000L
  const val PRESENCE_BEACON_INTERVAL_MS: Long = 15L * 60L * 1000L
  const val DEDUP_MAX_ENTRIES: Int = 512
  const val DEDUP_TTL_MS: Long = 24L * 60L * 60L * 1000L
  const val LORA_BRIDGE_AVAILABLE: String = "LORA_BRIDGE_AVAILABLE"
}

enum class CrossTransportDirection(val wireValue: Int) {
  UPLINK(0),
  DOWNLINK(1),
  HOP_ACK(2),
  PRESENCE_BEACON(3),
  DELIVERED_ACK(4);

  val isData: Boolean get() = this == UPLINK || this == DOWNLINK

  companion object {
    fun fromWire(value: Int): CrossTransportDirection? = values().firstOrNull { it.wireValue == value }
  }
}

data class CrossTransportEnvelope(
  val direction: CrossTransportDirection,
  val msgUuid: ByteArray,
  val aEphemeralTag: ByteArray,
  val targetSmpRouteHash: ByteArray,
  val hopTtl: Int = CrossTransportLimits.HOP_TTL_DEFAULT,
  val ciphertext: ByteArray = ByteArray(0),
) {
  val msgUuidHex: String get() = MeshtasticBytes.bytesToHex(msgUuid)
  val aEphemeralTagHex: String get() = MeshtasticBytes.bytesToHex(aEphemeralTag)
  val targetSmpRouteHashHex: String get() = MeshtasticBytes.bytesToHex(targetSmpRouteHash)

  override fun equals(other: Any?): Boolean =
    other is CrossTransportEnvelope && direction == other.direction &&
      msgUuid.contentEquals(other.msgUuid) &&
      aEphemeralTag.contentEquals(other.aEphemeralTag) &&
      targetSmpRouteHash.contentEquals(other.targetSmpRouteHash) &&
      hopTtl == other.hopTtl &&
      ciphertext.contentEquals(other.ciphertext)

  override fun hashCode(): Int {
    var result = direction.hashCode()
    result = 31 * result + msgUuid.contentHashCode()
    result = 31 * result + aEphemeralTag.contentHashCode()
    result = 31 * result + targetSmpRouteHash.contentHashCode()
    result = 31 * result + hopTtl
    result = 31 * result + ciphertext.contentHashCode()
    return result
  }
}

object CrossTransportEnvelopeCodec {
  const val MAGIC_BASE: Int = 0x80
  private const val MAGIC_MASK = 0xF8
  const val HEADER_BYTES: Int = CrossTransportLimits.HEADER_BYTES

  fun isCrossTransportPayload(raw: ByteArray): Boolean {
    if (raw.isEmpty()) return false
    val first = raw[0].toInt() and 0xFF
    if ((first and MAGIC_MASK) != MAGIC_BASE) return false
    return CrossTransportDirection.fromWire(first and 0x07) != null
  }

  fun encode(envelope: CrossTransportEnvelope): ByteArray? {
    if (envelope.msgUuid.size != CrossTransportLimits.MSG_UUID_BYTES) return null
    if (envelope.aEphemeralTag.size != CrossTransportLimits.A_EPHEMERAL_TAG_BYTES) return null
    if (envelope.targetSmpRouteHash.size != CrossTransportLimits.TARGET_ROUTE_HASH_BYTES) return null
    if (envelope.hopTtl !in 0..CrossTransportLimits.HOP_TTL_MAX) return null
    if (envelope.direction.isData) {
      if (envelope.ciphertext.size < CrossTransportLimits.AEAD_TAG_BYTES) return null
    } else if (envelope.ciphertext.isNotEmpty()) {
      return null
    }
    val total = HEADER_BYTES + envelope.ciphertext.size
    if (total > MeshtasticLimits.MAX_LORA_SINGLE_PACKET_BYTES) return null
    val out = ByteArray(total)
    out[0] = (MAGIC_BASE or (envelope.direction.wireValue and 0x07)).toByte()
    out[1] = envelope.hopTtl.toByte()
    envelope.msgUuid.copyInto(out, 2, 0, 16)
    envelope.aEphemeralTag.copyInto(out, 18, 0, 8)
    envelope.targetSmpRouteHash.copyInto(out, 26, 0, 16)
    envelope.ciphertext.copyInto(out, HEADER_BYTES, 0, envelope.ciphertext.size)
    return out
  }

  fun decode(raw: ByteArray): CrossTransportEnvelope? {
    if (raw.size < HEADER_BYTES) return null
    if (raw.size > MeshtasticLimits.MAX_LORA_SINGLE_PACKET_BYTES) return null
    val first = raw[0].toInt() and 0xFF
    if ((first and MAGIC_MASK) != MAGIC_BASE) return null
    val direction = CrossTransportDirection.fromWire(first and 0x07) ?: return null
    val hopTtl = raw[1].toInt() and 0xFF
    if (hopTtl !in 0..CrossTransportLimits.HOP_TTL_MAX) return null
    val msgUuid = raw.copyOfRange(2, 18)
    val tag = raw.copyOfRange(18, 26)
    val routeHash = raw.copyOfRange(26, 42)
    val ciphertext = raw.copyOfRange(HEADER_BYTES, raw.size)
    if (direction.isData) {
      if (ciphertext.size < CrossTransportLimits.AEAD_TAG_BYTES) return null
    } else if (ciphertext.isNotEmpty()) {
      return null
    }
    return CrossTransportEnvelope(
      direction = direction,
      msgUuid = msgUuid,
      aEphemeralTag = tag,
      targetSmpRouteHash = routeHash,
      hopTtl = hopTtl,
      ciphertext = ciphertext,
    )
  }

  fun aadFor(envelope: CrossTransportEnvelope): ByteArray =
    aadFor(envelope.direction, envelope.msgUuid, envelope.aEphemeralTag, envelope.targetSmpRouteHash)

  fun aadFor(
    direction: CrossTransportDirection,
    msgUuid: ByteArray,
    aEphemeralTag: ByteArray,
    targetSmpRouteHash: ByteArray,
  ): ByteArray {
    val out = ByteArray(1 + 16 + 8 + 16)
    out[0] = (MAGIC_BASE or (direction.wireValue and 0x07)).toByte()
    msgUuid.copyInto(out, 1, 0, 16)
    aEphemeralTag.copyInto(out, 17, 0, 8)
    targetSmpRouteHash.copyInto(out, 25, 0, 16)
    return out
  }

  fun sealData(
    direction: CrossTransportDirection,
    identity: MeshtasticLocalIdentity,
    peerPublicKey: ByteArray,
    msgUuid: ByteArray,
    aEphemeralTag: ByteArray,
    targetSmpRouteHash: ByteArray,
    plaintext: ByteArray,
    hopTtl: Int = CrossTransportLimits.HOP_TTL_DEFAULT,
  ): ByteArray? {
    if (!direction.isData) return null
    if (msgUuid.size != 16 || aEphemeralTag.size != 8 || targetSmpRouteHash.size != 16) return null
    if (hopTtl !in 0..CrossTransportLimits.HOP_TTL_MAX) return null
    if (plaintext.isEmpty() || plaintext.size > CrossTransportLimits.MAX_BRIDGE_TEXT_UTF8_BYTES) return null
    val aad = aadFor(direction, msgUuid, aEphemeralTag, targetSmpRouteHash)
    val sealed = MeshtasticCrypto.sealCrossTransport(identity, peerPublicKey, msgUuid, aad, plaintext) ?: return null
    return encode(
      CrossTransportEnvelope(
        direction = direction,
        msgUuid = msgUuid,
        aEphemeralTag = aEphemeralTag,
        targetSmpRouteHash = targetSmpRouteHash,
        hopTtl = hopTtl,
        ciphertext = sealed,
      )
    )
  }

  fun sealText(
    direction: CrossTransportDirection,
    identity: MeshtasticLocalIdentity,
    peerPublicKey: ByteArray,
    msgUuid: ByteArray,
    aEphemeralTag: ByteArray,
    targetSmpRouteHash: ByteArray,
    text: String,
    hopTtl: Int = CrossTransportLimits.HOP_TTL_DEFAULT,
  ): ByteArray? = sealData(
    direction,
    identity,
    peerPublicKey,
    msgUuid,
    aEphemeralTag,
    targetSmpRouteHash,
    text.encodeToByteArray(),
    hopTtl,
  )

  fun openData(
    identity: MeshtasticLocalIdentity,
    peerPublicKey: ByteArray,
    envelope: CrossTransportEnvelope,
  ): ByteArray? {
    if (!envelope.direction.isData) return null
    if (envelope.msgUuid.size != 16 || envelope.aEphemeralTag.size != 8 || envelope.targetSmpRouteHash.size != 16) return null
    if (envelope.ciphertext.size < CrossTransportLimits.AEAD_TAG_BYTES) return null
    val aad = aadFor(envelope)
    val plaintext = MeshtasticCrypto.openCrossTransport(
      identity,
      peerPublicKey,
      envelope.msgUuid,
      aad,
      envelope.ciphertext,
    ) ?: return null
    if (plaintext.isEmpty() || plaintext.size > CrossTransportLimits.MAX_BRIDGE_TEXT_UTF8_BYTES) return null
    return plaintext
  }

  fun openText(
    identity: MeshtasticLocalIdentity,
    peerPublicKey: ByteArray,
    envelope: CrossTransportEnvelope,
  ): String? {
    val plaintext = openData(identity, peerPublicKey, envelope) ?: return null
    return try {
      plaintext.decodeToString(throwOnInvalidSequence = true)
    } catch (_: Exception) {
      null
    }
  }

  fun encodeControl(
    direction: CrossTransportDirection,
    msgUuid: ByteArray,
    aEphemeralTag: ByteArray,
    targetSmpRouteHash: ByteArray,
    hopTtl: Int = CrossTransportLimits.HOP_TTL_DEFAULT,
  ): ByteArray? {
    if (direction.isData) return null
    return encode(
      CrossTransportEnvelope(
        direction = direction,
        msgUuid = msgUuid,
        aEphemeralTag = aEphemeralTag,
        targetSmpRouteHash = targetSmpRouteHash,
        hopTtl = hopTtl,
        ciphertext = ByteArray(0),
      )
    )
  }

  fun encodePresenceBeacon(
    msgUuid: ByteArray,
    aEphemeralTag: ByteArray,
    targetSmpRouteHash: ByteArray,
    hopTtl: Int = CrossTransportLimits.HOP_TTL_DEFAULT,
  ): ByteArray? = encodeControl(
    CrossTransportDirection.PRESENCE_BEACON,
    msgUuid,
    aEphemeralTag,
    targetSmpRouteHash,
    hopTtl,
  )

  fun forward(envelope: CrossTransportEnvelope): CrossTransportEnvelope? {
    if (envelope.hopTtl <= 1) return null
    return envelope.copy(hopTtl = envelope.hopTtl - 1)
  }

  fun forwardEncoded(envelope: CrossTransportEnvelope): ByteArray? {
    val next = forward(envelope) ?: return null
    return encode(next)
  }
}

object CrossTransportAddressing {
  private val tagPrefix = "popopx-cross-transport-tag:".encodeToByteArray()
  private val routePrefix = "popopx-cross-transport-route:".encodeToByteArray()

  fun aEphemeralTag(localBleIdentity: String): ByteArray {
    val digest = MeshtasticCrypto.sha256(tagPrefix + localBleIdentity.trim().lowercase().encodeToByteArray())
    return digest.copyOf(CrossTransportLimits.A_EPHEMERAL_TAG_BYTES)
  }

  fun aEphemeralTagForPublicKey(publicKey: ByteArray): ByteArray {
    val digest = MeshtasticCrypto.sha256(tagPrefix + publicKey)
    return digest.copyOf(CrossTransportLimits.A_EPHEMERAL_TAG_BYTES)
  }

  fun targetRouteHash(peerPublicKey: ByteArray): ByteArray {
    val digest = MeshtasticCrypto.sha256(routePrefix + peerPublicKey)
    return digest.copyOf(CrossTransportLimits.TARGET_ROUTE_HASH_BYTES)
  }

  fun targetRouteHashHex(peerPublicKey: ByteArray): String =
    MeshtasticBytes.bytesToHex(targetRouteHash(peerPublicKey))
}

class CrossTransportDedupStore(
  private val maxEntries: Int = CrossTransportLimits.DEDUP_MAX_ENTRIES,
  private val ttlMs: Long = CrossTransportLimits.DEDUP_TTL_MS,
) {
  enum class Result {
    NEW,
    DUPLICATE,
    LOOP,
  }

  private data class Entry(val key: String, val uuidHex: String, val direction: CrossTransportDirection, val seenAtMs: Long)

  private val lock = ReentrantLock()
  private val entries = LinkedHashMap<String, Entry>()

  fun checkAndRecord(
    uuidHex: String,
    direction: CrossTransportDirection,
    nowMs: Long,
  ): Result = locked {
    prune(nowMs)
    val normalized = uuidHex.trim().lowercase()
    val exactKey = "$normalized|${direction.name}"
    if (entries.containsKey(exactKey)) return@locked Result.DUPLICATE
    if (direction.isData) {
      val opposite = when (direction) {
        CrossTransportDirection.UPLINK -> CrossTransportDirection.DOWNLINK
        else -> CrossTransportDirection.UPLINK
      }
      if (entries.containsKey("$normalized|${opposite.name}")) return@locked Result.LOOP
    }
    if (maxEntries > 0 && entries.size >= maxEntries) {
      val iterator = entries.entries.iterator()
      if (iterator.hasNext()) {
        iterator.next()
        iterator.remove()
      }
    }
    entries[exactKey] = Entry(exactKey, normalized, direction, nowMs)
    Result.NEW
  }

  fun contains(uuidHex: String, direction: CrossTransportDirection, nowMs: Long): Boolean = locked {
    prune(nowMs)
    entries.containsKey("${uuidHex.trim().lowercase()}|${direction.name}")
  }

  fun size(nowMs: Long): Int = locked {
    prune(nowMs)
    entries.size
  }

  fun clear() = locked {
    entries.clear()
  }

  private fun prune(nowMs: Long) {
    val iterator = entries.entries.iterator()
    while (iterator.hasNext()) {
      val entry = iterator.next().value
      if (nowMs - entry.seenAtMs >= ttlMs) iterator.remove()
    }
  }

  private inline fun <T> locked(block: () -> T): T {
    lock.lock()
    try {
      return block()
    } finally {
      lock.unlock()
    }
  }
}

enum class CrossTransportReceiptStage(val progress: Int) {
  BLE_FORWARDED(1),
  LORA_RELAYED(2),
  PUBLIC_DELIVERED(3),
}

class CrossTransportReceiptTracker {
  private val lock = ReentrantLock()
  private val stages = LinkedHashMap<String, CrossTransportReceiptStage>()
  private val _state = MutableStateFlow<Map<String, CrossTransportReceiptStage>>(emptyMap())
  val state: StateFlow<Map<String, CrossTransportReceiptStage>> = _state.asStateFlow()

  fun mark(
    msgUuidOrMessageId: String,
    stage: CrossTransportReceiptStage,
    extraAliases: List<String> = emptyList(),
  ): Boolean = locked {
    val keys = LinkedHashSet<String>()
    val primary = normalizeKey(msgUuidOrMessageId)
    if (primary.isNotEmpty()) keys.add(primary)
    for (alias in extraAliases) {
      val normalized = normalizeKey(alias)
      if (normalized.isNotEmpty()) keys.add(normalized)
    }
    var changed = false
    for (key in keys) {
      val previous = stages[key]
      if (previous == null || stage.progress > previous.progress) {
        stages[key] = stage
        changed = true
      }
    }
    if (changed) _state.value = stages.toMap()
    changed
  }

  fun mark(
    msgUuid: ByteArray,
    messageId: String? = null,
    stage: CrossTransportReceiptStage,
  ): Boolean = mark(
    MeshtasticBytes.bytesToHex(msgUuid),
    stage,
    buildList {
      if (messageId != null) add(messageId)
      MeshtasticBytes.uuidStringFromBytes16(msgUuid)?.let { add(it) }
    },
  )

  fun stageFor(key: String): CrossTransportReceiptStage? = locked {
    val normalized = normalizeKey(key)
    stages[normalized] ?: stages[key.trim().lowercase()]
  }

  fun snapshot(): Map<String, CrossTransportReceiptStage> = locked { stages.toMap() }

  fun clear() = locked {
    stages.clear()
    _state.value = emptyMap()
  }

  companion object {
    fun normalizeKey(raw: String): String {
      val lower = raw.trim().lowercase()
      if (lower.isEmpty()) return lower
      val compact = lower.replace("-", "")
      if (compact.length == 32 && compact.all { it in '0'..'9' || it in 'a'..'f' }) return compact
      return lower
    }
  }

  private inline fun <T> locked(block: () -> T): T {
    lock.lock()
    try {
      return block()
    } finally {
      lock.unlock()
    }
  }
}
