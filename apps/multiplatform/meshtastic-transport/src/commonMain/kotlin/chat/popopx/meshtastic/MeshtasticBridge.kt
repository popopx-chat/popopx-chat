package chat.popopx.meshtastic

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.locks.ReentrantLock
import kotlin.random.Random

enum class BridgeDirection(val wire: Int) {
  UPLINK_TO_SMP(0),
  DOWNLINK_TO_LORA(1),
}

sealed class BridgeTargetRoute {
  data class SmpContact(val contactId: Long) : BridgeTargetRoute()
  data class SmpGroup(val groupId: Long) : BridgeTargetRoute()
  data class LoraNode(val nodeId: Long) : BridgeTargetRoute()
}

data class BridgeEnvelope(
  val direction: BridgeDirection,
  val msgUuid: ByteArray,
  val sourceNodeId: Long,
  val target: BridgeTargetRoute,
  val ciphertext: ByteArray,
) {
  val msgUuidHex: String get() = MeshtasticBytes.bytesToHex(msgUuid)

  override fun equals(other: Any?): Boolean =
    other is BridgeEnvelope && direction == other.direction && msgUuid.contentEquals(other.msgUuid) &&
      sourceNodeId == other.sourceNodeId && target == other.target &&
      ciphertext.contentEquals(other.ciphertext)

  override fun hashCode(): Int {
    var result = direction.hashCode()
    result = 31 * result + msgUuid.contentHashCode()
    result = 31 * result + sourceNodeId.hashCode()
    result = 31 * result + target.hashCode()
    result = 31 * result + ciphertext.contentHashCode()
    return result
  }
}

object BridgeEnvelopeCodec {
  const val BRIDGE_MAGIC_BASE: Int = 0x60
  const val ROUTE_SMP_CONTACT: Int = 0
  const val ROUTE_LORA_NODE: Int = 1
  const val ROUTE_SMP_GROUP: Int = 2
  private const val MIN_CIPHERTEXT_BYTES = 17

  fun encode(envelope: BridgeEnvelope): ByteArray? {
    if (envelope.msgUuid.size != 16) return null
    if (envelope.sourceNodeId <= 0L) return null
    if (envelope.ciphertext.size < MIN_CIPHERTEXT_BYTES) return null
    val routeBytes = when (envelope.target) {
      is BridgeTargetRoute.SmpContact -> {
        if (envelope.target.contactId <= 0L) return null
        8
      }
      is BridgeTargetRoute.SmpGroup -> {
        if (envelope.target.groupId <= 0L) return null
        8
      }
      is BridgeTargetRoute.LoraNode -> {
        if (envelope.target.nodeId <= 0L) return null
        4
      }
    }
    val total = 1 + 16 + 4 + 1 + routeBytes + envelope.ciphertext.size
    if (total > MeshtasticLimits.MAX_LORA_SINGLE_PACKET_BYTES) return null
    val out = ByteArray(total)
    out[0] = (BRIDGE_MAGIC_BASE or envelope.direction.wire).toByte()
    envelope.msgUuid.copyInto(out, 1, 0, 16)
    MeshtasticBytes.putUInt32BE(out, 17, envelope.sourceNodeId)
    var offset = 21
    when (val target = envelope.target) {
      is BridgeTargetRoute.SmpContact -> {
        out[offset++] = ROUTE_SMP_CONTACT.toByte()
        MeshtasticBytes.putUInt64BE(out, offset, target.contactId)
        offset += 8
      }
      is BridgeTargetRoute.SmpGroup -> {
        out[offset++] = ROUTE_SMP_GROUP.toByte()
        MeshtasticBytes.putUInt64BE(out, offset, target.groupId)
        offset += 8
      }
      is BridgeTargetRoute.LoraNode -> {
        out[offset++] = ROUTE_LORA_NODE.toByte()
        MeshtasticBytes.putUInt32BE(out, offset, target.nodeId)
        offset += 4
      }
    }
    envelope.ciphertext.copyInto(out, offset)
    return out
  }

  fun decode(bytes: ByteArray): BridgeEnvelope? {
    if (bytes.size < 1 + 16 + 4 + 1 + 4 + MIN_CIPHERTEXT_BYTES) return null
    if (bytes.size > MeshtasticLimits.MAX_LORA_SINGLE_PACKET_BYTES) return null
    val magic = bytes[0].toInt() and 0xFF
    val base = magic and 0xFE
    if (base != BRIDGE_MAGIC_BASE) return null
    val direction = when (magic and 0x01) {
      BridgeDirection.UPLINK_TO_SMP.wire -> BridgeDirection.UPLINK_TO_SMP
      else -> BridgeDirection.DOWNLINK_TO_LORA
    }
    val uuid = bytes.copyOfRange(1, 17)
    val source = MeshtasticBytes.readUInt32BE(bytes, 17)
    if (source <= 0L) return null
    val kind = bytes[21].toInt() and 0xFF
    val routeBytes: Int
    val target: BridgeTargetRoute
    when (kind) {
      ROUTE_SMP_CONTACT -> {
        if (bytes.size < 22 + 8 + MIN_CIPHERTEXT_BYTES) return null
        routeBytes = 8
        val id = MeshtasticBytes.readUInt64BE(bytes, 22)
        if (id <= 0L) return null
        target = BridgeTargetRoute.SmpContact(id)
      }
      ROUTE_SMP_GROUP -> {
        if (bytes.size < 22 + 8 + MIN_CIPHERTEXT_BYTES) return null
        routeBytes = 8
        val id = MeshtasticBytes.readUInt64BE(bytes, 22)
        if (id <= 0L) return null
        target = BridgeTargetRoute.SmpGroup(id)
      }
      ROUTE_LORA_NODE -> {
        if (bytes.size < 22 + 4 + MIN_CIPHERTEXT_BYTES) return null
        routeBytes = 4
        val id = MeshtasticBytes.readUInt32BE(bytes, 22)
        if (id <= 0L) return null
        target = BridgeTargetRoute.LoraNode(id)
      }
      else -> return null
    }
    val cipherOffset = 22 + routeBytes
    val ciphertext = bytes.copyOfRange(cipherOffset, bytes.size)
    if (ciphertext.size < MIN_CIPHERTEXT_BYTES) return null
    return BridgeEnvelope(direction, uuid, source, target, ciphertext)
  }

  fun header(envelope: BridgeEnvelope): ByteArray? {
    val full = encode(envelope) ?: return null
    val routeBytes = when (envelope.target) {
      is BridgeTargetRoute.SmpContact, is BridgeTargetRoute.SmpGroup -> 8
      is BridgeTargetRoute.LoraNode -> 4
    }
    return full.copyOfRange(0, 22 + routeBytes)
  }

  fun sealEnvelope(
    direction: BridgeDirection,
    identity: MeshtasticLocalIdentity,
    peerPublicKey: ByteArray,
    msgUuid: ByteArray,
    sourceNodeId: Long,
    target: BridgeTargetRoute,
    plaintext: String,
  ): BridgeEnvelope? {
    if (msgUuid.size != 16) return null
    val plainBytes = plaintext.encodeToByteArray()
    if (plainBytes.isEmpty() || plainBytes.size > MeshtasticLimits.MAX_TEXT_UTF8_BYTES) return null
    val headerEnvelope = BridgeEnvelope(direction, msgUuid, sourceNodeId, target, ByteArray(MIN_CIPHERTEXT_BYTES))
    val header = header(headerEnvelope) ?: return null
    val sealed = MeshtasticCrypto.seal(identity, peerPublicKey, msgUuid, header, plainBytes) ?: return null
    val envelope = BridgeEnvelope(direction, msgUuid, sourceNodeId, target, sealed)
    return if (encode(envelope) != null) envelope else null
  }

  fun openEnvelope(
    local: MeshtasticLocalIdentity,
    peerPublicKey: ByteArray,
    envelope: BridgeEnvelope,
  ): String? {
    val header = header(envelope) ?: return null
    val plain = MeshtasticCrypto.open(local, peerPublicKey, envelope.msgUuid, header, envelope.ciphertext) ?: return null
    if (plain.isEmpty() || plain.size > MeshtasticLimits.MAX_TEXT_UTF8_BYTES) return null
    return try {
      plain.decodeToString(throwOnInvalidSequence = true)
    } catch (_: Exception) {
      null
    }
  }
}

data class BridgeAckPacket(
  val msgUuid: ByteArray,
  val status: Int,
) {
  override fun equals(other: Any?): Boolean =
    other is BridgeAckPacket && msgUuid.contentEquals(other.msgUuid) && status == other.status

  override fun hashCode(): Int = 31 * msgUuid.contentHashCode() + status
}

object MeshtasticBridgeAckCodec {
  const val MAGIC: Int = 0x70
  const val STATUS_ACK: Int = 0
  const val STATUS_NAK: Int = 1
  const val PACKET_BYTES: Int = 18

  fun encode(msgUuid: ByteArray, status: Int = STATUS_ACK): ByteArray? {
    if (msgUuid.size != 16) return null
    val out = ByteArray(PACKET_BYTES)
    out[0] = MAGIC.toByte()
    out[1] = (status and 0xFF).toByte()
    msgUuid.copyInto(out, 2, 0, 16)
    return out
  }

  fun decode(bytes: ByteArray): BridgeAckPacket? {
    if (bytes.size != PACKET_BYTES) return null
    if ((bytes[0].toInt() and 0xFF) != MAGIC) return null
    val status = bytes[1].toInt() and 0xFF
    if (status != STATUS_ACK && status != STATUS_NAK) return null
    return BridgeAckPacket(bytes.copyOfRange(2, 18), status)
  }

  fun isAckPacket(bytes: ByteArray): Boolean =
    bytes.size == PACKET_BYTES && (bytes[0].toInt() and 0xFF) == MAGIC
}

class BridgeDedupStore(
  private val maxEntries: Int = 512,
  private val ttlMs: Long = 24L * 60 * 60 * 1000,
) {
  enum class Result { NEW, DUPLICATE, LOOP }

  private data class Record(val direction: BridgeDirection, val seenAtMs: Long)

  private val lock = ReentrantLock()
  private val records = LinkedHashMap<String, Record>()

  fun checkAndRecord(uuidHex: String, direction: BridgeDirection, nowMs: Long): Result {
    lock.lock()
    try {
      prune(nowMs)
      val existing = records[uuidHex]
      if (existing != null) {
        return if (existing.direction == direction) Result.DUPLICATE else Result.LOOP
      }
      records[uuidHex] = Record(direction, nowMs)
      while (records.size > maxEntries) {
        val first = records.keys.firstOrNull() ?: break
        records.remove(first)
      }
      return Result.NEW
    } finally {
      lock.unlock()
    }
  }

  fun contains(uuidHex: String, nowMs: Long): Boolean {
    lock.lock()
    try {
      prune(nowMs)
      return records.containsKey(uuidHex)
    } finally {
      lock.unlock()
    }
  }

  fun size(nowMs: Long): Int {
    lock.lock()
    try {
      prune(nowMs)
      return records.size
    } finally {
      lock.unlock()
    }
  }

  fun clear() {
    lock.lock()
    try {
      records.clear()
    } finally {
      lock.unlock()
    }
  }

  private fun prune(nowMs: Long) {
    val iterator = records.entries.iterator()
    while (iterator.hasNext()) {
      val entry = iterator.next()
      if (nowMs - entry.value.seenAtMs > ttlMs) iterator.remove()
    }
  }
}

data class BridgeWhitelist(
  val allowedSourceNodes: Set<Long> = emptySet(),
  val allowedContactIds: Set<Long> = emptySet(),
  val allowedGroupIds: Set<Long> = emptySet(),
  val allowedLoraNodeIds: Set<Long> = emptySet(),
)

enum class BridgeRejectReason {
  DISABLED,
  NOT_ACTIVE,
  LOW_BATTERY,
  INVALID_ENVELOPE,
  WRONG_DIRECTION,
  UNAUTHORIZED_SOURCE,
  UNAUTHORIZED_TARGET,
  DUPLICATE,
  LOOP_DETECTED,
  RATE_LIMITED,
}

sealed class BridgeDecision {
  data class AcceptedUplink(val envelope: BridgeEnvelope) : BridgeDecision()
  data class AcceptedDownlink(val envelope: BridgeEnvelope) : BridgeDecision()
  data class Rejected(val reason: BridgeRejectReason) : BridgeDecision()
}

data class BridgeAckSchedule(
  val targetNodeId: Long,
  val msgUuidHex: String,
  val ackBytes: ByteArray,
  val delayMs: Long,
  val status: Int,
) {
  override fun equals(other: Any?): Boolean =
    other is BridgeAckSchedule && targetNodeId == other.targetNodeId && msgUuidHex == other.msgUuidHex &&
      ackBytes.contentEquals(other.ackBytes) && delayMs == other.delayMs && status == other.status

  override fun hashCode(): Int {
    var result = targetNodeId.hashCode()
    result = 31 * result + msgUuidHex.hashCode()
    result = 31 * result + ackBytes.contentHashCode()
    result = 31 * result + delayMs.hashCode()
    result = 31 * result + status
    return result
  }
}

data class BridgeRelayState(
  val enabled: Boolean = false,
  val radioConnected: Boolean = false,
  val internetOnline: Boolean = false,
  val batteryPercent: Int? = null,
  val uplinkCount: Int = 0,
  val downlinkCount: Int = 0,
  val ackSentCount: Int = 0,
  val rejectedCount: Int = 0,
  val duplicateCount: Int = 0,
  val loopRejectedCount: Int = 0,
  val pendingAckCount: Int = 0,
  val lastRejectReason: BridgeRejectReason? = null,
) {
  val lowBatteryPaused: Boolean
    get() = batteryPercent != null && batteryPercent < MeshtasticLimits.BRIDGE_BATTERY_PAUSE_PERCENT

  val active: Boolean
    get() = enabled && radioConnected && internetOnline && !lowBatteryPaused
}

class BridgeRelayEngine(
  private val dedupStore: BridgeDedupStore = BridgeDedupStore(),
  private val nowMillis: () -> Long = { System.currentTimeMillis() },
  private val randomFraction: () -> Double = { Random.nextDouble() },
) {
  private val lock = ReentrantLock()
  private val _state = MutableStateFlow(BridgeRelayState())
  val state: StateFlow<BridgeRelayState> = _state.asStateFlow()

  private val uplinkTimestampsMs = ArrayDeque<Long>()
  private val pendingUplinkSources = LinkedHashMap<String, Long>()
  private val antiLoopUuids = LinkedHashMap<String, Long>()

  fun snapshot(): BridgeRelayState = _state.value

  fun updateState(
    enabled: Boolean = _state.value.enabled,
    radioConnected: Boolean = _state.value.radioConnected,
    internetOnline: Boolean = _state.value.internetOnline,
    batteryPercent: Int? = _state.value.batteryPercent,
  ) {
    lock.lock()
    try {
      _state.value = _state.value.copy(
        enabled = enabled,
        radioConnected = radioConnected,
        internetOnline = internetOnline,
        batteryPercent = batteryPercent,
      )
    } finally {
      lock.unlock()
    }
  }

  fun processLoRaUplink(
    rawEnvelope: ByteArray,
    packetSourceNodeId: Long? = null,
    whitelist: BridgeWhitelist,
    nowMs: Long = nowMillis(),
  ): BridgeDecision {
    lock.lock()
    try {
      val gate = checkGate()
      if (gate != null) return reject(gate, nowMs)
      val envelope = BridgeEnvelopeCodec.decode(rawEnvelope) ?: return reject(BridgeRejectReason.INVALID_ENVELOPE, nowMs)
      if (envelope.direction != BridgeDirection.UPLINK_TO_SMP) {
        return reject(BridgeRejectReason.WRONG_DIRECTION, nowMs)
      }
      if (packetSourceNodeId != null && packetSourceNodeId != envelope.sourceNodeId) {
        return reject(BridgeRejectReason.INVALID_ENVELOPE, nowMs)
      }
      if (!whitelist.allowedSourceNodes.contains(envelope.sourceNodeId)) {
        return reject(BridgeRejectReason.UNAUTHORIZED_SOURCE, nowMs)
      }
      when (val target = envelope.target) {
        is BridgeTargetRoute.SmpContact -> if (!whitelist.allowedContactIds.contains(target.contactId)) {
          return reject(BridgeRejectReason.UNAUTHORIZED_TARGET, nowMs)
        }
        is BridgeTargetRoute.SmpGroup -> if (!whitelist.allowedGroupIds.contains(target.groupId)) {
          return reject(BridgeRejectReason.UNAUTHORIZED_TARGET, nowMs)
        }
        is BridgeTargetRoute.LoraNode -> return reject(BridgeRejectReason.WRONG_DIRECTION, nowMs)
      }
      val uuidHex = envelope.msgUuidHex
      if (antiLoopUuids.containsKey(uuidHex)) {
        return rejectLoop(uuidHex, nowMs)
      }
      pruneQuota(nowMs)
      if (uplinkTimestampsMs.size >= MeshtasticLimits.BRIDGE_UPLINK_PER_MINUTE) {
        return reject(BridgeRejectReason.RATE_LIMITED, nowMs)
      }
      when (dedupStore.checkAndRecord(uuidHex, BridgeDirection.UPLINK_TO_SMP, nowMs)) {
        BridgeDedupStore.Result.DUPLICATE -> return rejectDuplicate(nowMs)
        BridgeDedupStore.Result.LOOP -> return rejectLoop(uuidHex, nowMs)
        BridgeDedupStore.Result.NEW -> Unit
      }
      uplinkTimestampsMs.addLast(nowMs)
      pendingUplinkSources[uuidHex] = envelope.sourceNodeId
      _state.value = _state.value.copy(
        uplinkCount = _state.value.uplinkCount + 1,
        pendingAckCount = pendingUplinkSources.size,
      )
      return BridgeDecision.AcceptedUplink(envelope)
    } finally {
      lock.unlock()
    }
  }

  fun processSmpDownlink(
    rawEnvelope: ByteArray,
    whitelist: BridgeWhitelist,
    nowMs: Long = nowMillis(),
    packetContactId: Long? = null,
  ): BridgeDecision {
    lock.lock()
    try {
      val gate = checkGate()
      if (gate != null) return reject(gate, nowMs)
      val envelope = BridgeEnvelopeCodec.decode(rawEnvelope) ?: return reject(BridgeRejectReason.INVALID_ENVELOPE, nowMs)
      if (envelope.direction != BridgeDirection.DOWNLINK_TO_LORA) {
        return reject(BridgeRejectReason.WRONG_DIRECTION, nowMs)
      }
      if (packetContactId != null && !whitelist.allowedContactIds.contains(packetContactId)) {
        return reject(BridgeRejectReason.UNAUTHORIZED_SOURCE, nowMs)
      }
      val target = envelope.target as? BridgeTargetRoute.LoraNode
        ?: return reject(BridgeRejectReason.WRONG_DIRECTION, nowMs)
      if (!whitelist.allowedLoraNodeIds.contains(target.nodeId)) {
        return reject(BridgeRejectReason.UNAUTHORIZED_TARGET, nowMs)
      }
      val uuidHex = envelope.msgUuidHex
      when (dedupStore.checkAndRecord(uuidHex, BridgeDirection.DOWNLINK_TO_LORA, nowMs)) {
        BridgeDedupStore.Result.DUPLICATE -> return rejectDuplicate(nowMs)
        BridgeDedupStore.Result.LOOP -> return rejectLoop(uuidHex, nowMs)
        BridgeDedupStore.Result.NEW -> Unit
      }
      antiLoopUuids[uuidHex] = nowMs
      while (antiLoopUuids.size > 512) {
        val first = antiLoopUuids.keys.firstOrNull() ?: break
        antiLoopUuids.remove(first)
      }
      _state.value = _state.value.copy(downlinkCount = _state.value.downlinkCount + 1)
      return BridgeDecision.AcceptedDownlink(envelope)
    } finally {
      lock.unlock()
    }
  }

  fun onSmpAck(msgUuid: ByteArray, nowMs: Long = nowMillis()): BridgeAckSchedule? =
    scheduleAck(msgUuid, success = true)

  fun onSmpNak(msgUuid: ByteArray, nowMs: Long = nowMillis()): BridgeAckSchedule? =
    scheduleAck(msgUuid, success = false)

  private fun scheduleAck(msgUuid: ByteArray, success: Boolean): BridgeAckSchedule? {
    if (msgUuid.size != 16) return null
    val uuidHex = MeshtasticBytes.bytesToHex(msgUuid)
    lock.lock()
    try {
      val targetNodeId = pendingUplinkSources.remove(uuidHex) ?: return null
      val status = if (success) MeshtasticBridgeAckCodec.STATUS_ACK else MeshtasticBridgeAckCodec.STATUS_NAK
      val ackBytes = MeshtasticBridgeAckCodec.encode(msgUuid, status) ?: return null
      val fraction = randomFraction().coerceIn(0.0, 1.0)
      val min = MeshtasticLimits.BRIDGE_ACK_MIN_DELAY_MS
      val max = MeshtasticLimits.BRIDGE_ACK_MAX_DELAY_MS
      val delay = (min + (fraction * (max - min)).toLong()).coerceIn(min, max)
      _state.value = _state.value.copy(
        ackSentCount = _state.value.ackSentCount + 1,
        pendingAckCount = pendingUplinkSources.size,
      )
      return BridgeAckSchedule(targetNodeId, uuidHex, ackBytes, delay, status)
    } finally {
      lock.unlock()
    }
  }

  private fun checkGate(): BridgeRejectReason? {
    val current = _state.value
    if (!current.enabled) return BridgeRejectReason.DISABLED
    if (!current.radioConnected || !current.internetOnline) return BridgeRejectReason.NOT_ACTIVE
    if (current.batteryPercent != null && current.batteryPercent < MeshtasticLimits.BRIDGE_BATTERY_PAUSE_PERCENT) {
      return BridgeRejectReason.LOW_BATTERY
    }
    return null
  }

  private fun pruneQuota(nowMs: Long) {
    while (uplinkTimestampsMs.isNotEmpty() && nowMs - uplinkTimestampsMs.first() >= 60_000L) {
      uplinkTimestampsMs.removeFirst()
    }
  }

  private fun reject(reason: BridgeRejectReason, nowMs: Long): BridgeDecision.Rejected {
    pruneQuota(nowMs)
    _state.value = _state.value.copy(
      rejectedCount = _state.value.rejectedCount + 1,
      lastRejectReason = reason,
    )
    return BridgeDecision.Rejected(reason)
  }

  private fun rejectDuplicate(nowMs: Long): BridgeDecision.Rejected {
    _state.value = _state.value.copy(duplicateCount = _state.value.duplicateCount + 1)
    return reject(BridgeRejectReason.DUPLICATE, nowMs)
  }

  private fun rejectLoop(uuidHex: String, nowMs: Long): BridgeDecision.Rejected {
    antiLoopUuids.remove(uuidHex)
    _state.value = _state.value.copy(loopRejectedCount = _state.value.loopRejectedCount + 1)
    return reject(BridgeRejectReason.LOOP_DETECTED, nowMs)
  }

  fun resetForTest() {
    lock.lock()
    try {
      dedupStore.clear()
      uplinkTimestampsMs.clear()
      pendingUplinkSources.clear()
      antiLoopUuids.clear()
      _state.value = BridgeRelayState()
    } finally {
      lock.unlock()
    }
  }
}
