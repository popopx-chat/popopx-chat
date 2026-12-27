package chat.popopx.meshtastic

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock

data class CrossTransportWhitelist(
  val allowedCabinBleIdentities: Set<String> = emptySet(),
  val allowedGatewayNodeIds: Set<Long> = emptySet(),
  val allowedSmpContactIds: Set<Long> = emptySet(),
) {
  private val normalizedCabinIdentities: Set<String> =
    allowedCabinBleIdentities.mapTo(HashSet()) { it.trim().lowercase() }

  fun allowsCabinBleIdentity(identity: String): Boolean =
    normalizedCabinIdentities.contains(identity.trim().lowercase())

  fun allowsGatewayNode(nodeId: Long): Boolean = allowedGatewayNodeIds.contains(nodeId)

  fun allowsSmpContact(contactId: Long?): Boolean = contactId != null && allowedSmpContactIds.contains(contactId)
}

enum class CrossTransportRejectReason {
  DISABLED,
  NOT_ACTIVE,
  INVALID_ENVELOPE,
  WRONG_DIRECTION,
  UNAUTHORIZED_SOURCE,
  UNAUTHORIZED_TARGET,
  DUPLICATE,
  LOOP_DETECTED,
  TTL_EXPIRED,
  RATE_LIMITED,
  LOW_BATTERY,
  ROUTE_NOT_FOUND,
  TEXT_TOO_LONG,
}

object CrossTransportBridgeLimits {
  const val BROADCAST_NODE_ID: Long = 0xFFFFFFFFL
  const val MAX_BRIDGE_ENVELOPE_BYTES: Int =
    CrossTransportLimits.HEADER_BYTES + CrossTransportLimits.AEAD_TAG_BYTES + CrossTransportLimits.MAX_BRIDGE_TEXT_UTF8_BYTES
}

data class BleToLoRaBridgeState(
  val enabled: Boolean = false,
  val internetOnline: Boolean = false,
  val cabinBleAvailable: Boolean = false,
  val radioConnected: Boolean = false,
  val batteryPercent: Int? = null,
  val lowBatteryPaused: Boolean = false,
  val active: Boolean = false,
  val boundGatewayNodeId: Long? = null,
  val uplinkCount: Int = 0,
  val beaconCount: Int = 0,
  val downlinkCount: Int = 0,
  val relayedAckCount: Int = 0,
  val rejectedCount: Int = 0,
  val duplicateCount: Int = 0,
  val loopRejectedCount: Int = 0,
  val rateLimitedCount: Int = 0,
  val lastRejectReason: CrossTransportRejectReason? = null,
)

sealed interface BleToLoRaDecision {
  data class ForwardedUplink(
    val envelope: CrossTransportEnvelope,
    val rawEnvelope: ByteArray,
    val targetGatewayNodeId: Long,
    val aCabinBleIdentity: String,
  ) : BleToLoRaDecision

  data class ForwardedBeacon(
    val envelope: CrossTransportEnvelope,
    val rawEnvelope: ByteArray,
    val targetGatewayNodeId: Long,
    val aCabinBleIdentity: String,
  ) : BleToLoRaDecision

  data class ForwardedDeliveredAck(
    val envelope: CrossTransportEnvelope,
    val rawEnvelope: ByteArray,
    val targetGatewayNodeId: Long,
    val aCabinBleIdentity: String,
  ) : BleToLoRaDecision

  data class DeliveredDownlink(
    val envelope: CrossTransportEnvelope,
    val rawEnvelope: ByteArray,
    val aCabinBleIdentity: String,
  ) : BleToLoRaDecision

  data class ReturnedRelayAck(
    val envelope: CrossTransportEnvelope,
    val rawEnvelope: ByteArray,
    val aCabinBleIdentity: String,
    val stage: CrossTransportReceiptStage,
  ) : BleToLoRaDecision

  data class Rejected(val reason: CrossTransportRejectReason) : BleToLoRaDecision
}

class BleToLoRaBridge(
  val routeTable: BleBridgeRouteTable = BleBridgeRouteTable(),
  private val dedup: CrossTransportDedupStore = CrossTransportDedupStore(),
  private val boundGatewayNodeId: Long? = null,
) {
  private val lock = ReentrantLock()
  private val uplinkTimestamps = ArrayList<Long>()
  private val _state = MutableStateFlow(BleToLoRaBridgeState(boundGatewayNodeId = boundGatewayNodeId))
  val state: StateFlow<BleToLoRaBridgeState> = _state.asStateFlow()

  fun snapshot(): BleToLoRaBridgeState = _state.value

  fun updateState(
    enabled: Boolean,
    radioConnected: Boolean,
    internetOnline: Boolean,
    cabinBleAvailable: Boolean,
    batteryPercent: Int?,
  ): BleToLoRaBridgeState = locked {
    val lowBatteryPaused = batteryPercent != null && batteryPercent < CrossTransportLimits.BATTERY_PAUSE_PERCENT
    val active = enabled && !internetOnline && cabinBleAvailable && radioConnected && !lowBatteryPaused
    _state.value = _state.value.copy(
      enabled = enabled,
      radioConnected = radioConnected,
      internetOnline = internetOnline,
      cabinBleAvailable = cabinBleAvailable,
      batteryPercent = batteryPercent,
      lowBatteryPaused = lowBatteryPaused,
      active = active,
      boundGatewayNodeId = boundGatewayNodeId,
    )
    _state.value
  }

  fun processCabinBleUplink(
    rawEnvelope: ByteArray,
    fromCabinBleIdentity: String,
    whitelist: CrossTransportWhitelist,
    nowMs: Long,
  ): BleToLoRaDecision = locked {
    val current = _state.value
    if (!current.enabled) return@locked rejectLocked(CrossTransportRejectReason.DISABLED)
    if (current.lowBatteryPaused) return@locked rejectLocked(CrossTransportRejectReason.LOW_BATTERY)
    if (!current.active) return@locked rejectLocked(CrossTransportRejectReason.NOT_ACTIVE)

    val envelope = CrossTransportEnvelopeCodec.decode(rawEnvelope)
      ?: return@locked rejectLocked(CrossTransportRejectReason.INVALID_ENVELOPE)
    when (envelope.direction) {
      CrossTransportDirection.UPLINK,
      CrossTransportDirection.PRESENCE_BEACON,
      CrossTransportDirection.DELIVERED_ACK,
      -> Unit
      else -> return@locked rejectLocked(CrossTransportRejectReason.WRONG_DIRECTION)
    }
    if (!whitelist.allowsCabinBleIdentity(fromCabinBleIdentity)) {
      return@locked rejectLocked(CrossTransportRejectReason.UNAUTHORIZED_SOURCE)
    }
    if (envelope.direction.isData && rawEnvelope.size > CrossTransportBridgeLimits.MAX_BRIDGE_ENVELOPE_BYTES) {
      return@locked rejectLocked(CrossTransportRejectReason.TEXT_TOO_LONG)
    }
    if (envelope.direction == CrossTransportDirection.UPLINK && envelope.hopTtl <= 0) {
      return@locked rejectLocked(CrossTransportRejectReason.TTL_EXPIRED)
    }
    val forwarded = CrossTransportEnvelopeCodec.forward(envelope)
      ?: return@locked rejectLocked(CrossTransportRejectReason.TTL_EXPIRED)
    val target = resolveGatewayTarget(whitelist)
    if (envelope.direction == CrossTransportDirection.UPLINK) {
      val rateResult = checkRateLimitLocked(nowMs)
      if (!rateResult) return@locked rejectLocked(CrossTransportRejectReason.RATE_LIMITED)
    }
    val dedupResult = dedup.checkAndRecord(envelope.msgUuidHex, envelope.direction, nowMs)
    when (dedupResult) {
      CrossTransportDedupStore.Result.DUPLICATE -> return@locked rejectDuplicateLocked()
      CrossTransportDedupStore.Result.LOOP -> {
        _state.value = _state.value.copy(
          rejectedCount = _state.value.rejectedCount + 1,
          loopRejectedCount = _state.value.loopRejectedCount + 1,
          lastRejectReason = CrossTransportRejectReason.LOOP_DETECTED,
        )
        return@locked BleToLoRaDecision.Rejected(CrossTransportRejectReason.LOOP_DETECTED)
      }
      CrossTransportDedupStore.Result.NEW -> Unit
    }
    val forwardedRaw = CrossTransportEnvelopeCodec.encode(forwarded)
      ?: return@locked rejectLocked(CrossTransportRejectReason.INVALID_ENVELOPE)
    if (envelope.direction == CrossTransportDirection.UPLINK) {
      uplinkTimestamps.add(nowMs)
    }
    if (envelope.direction == CrossTransportDirection.UPLINK || envelope.direction == CrossTransportDirection.PRESENCE_BEACON) {
      routeTable.record(envelope.aEphemeralTag, fromCabinBleIdentity, envelope.msgUuidHex, nowMs)
    }
    when (envelope.direction) {
      CrossTransportDirection.UPLINK -> {
        _state.value = _state.value.copy(uplinkCount = _state.value.uplinkCount + 1)
        BleToLoRaDecision.ForwardedUplink(forwarded, forwardedRaw, target, fromCabinBleIdentity)
      }
      CrossTransportDirection.PRESENCE_BEACON -> {
        _state.value = _state.value.copy(beaconCount = _state.value.beaconCount + 1)
        BleToLoRaDecision.ForwardedBeacon(forwarded, forwardedRaw, target, fromCabinBleIdentity)
      }
      else -> {
        BleToLoRaDecision.ForwardedDeliveredAck(forwarded, forwardedRaw, target, fromCabinBleIdentity)
      }
    }
  }

  fun processLoraDownlink(
    rawEnvelope: ByteArray,
    fromNodeId: Long,
    whitelist: CrossTransportWhitelist,
    nowMs: Long,
  ): BleToLoRaDecision = locked {
    val current = _state.value
    if (!current.enabled) return@locked rejectLocked(CrossTransportRejectReason.DISABLED)
    if (current.lowBatteryPaused) return@locked rejectLocked(CrossTransportRejectReason.LOW_BATTERY)
    if (!current.active) return@locked rejectLocked(CrossTransportRejectReason.NOT_ACTIVE)

    val bound = boundGatewayNodeId
    if (!(bound != null && fromNodeId == bound) && !whitelist.allowsGatewayNode(fromNodeId)) {
      return@locked rejectLocked(CrossTransportRejectReason.UNAUTHORIZED_SOURCE)
    }
    val envelope = CrossTransportEnvelopeCodec.decode(rawEnvelope)
      ?: return@locked rejectLocked(CrossTransportRejectReason.INVALID_ENVELOPE)
    when (envelope.direction) {
      CrossTransportDirection.DOWNLINK,
      CrossTransportDirection.HOP_ACK,
      CrossTransportDirection.DELIVERED_ACK,
      -> Unit
      else -> return@locked rejectLocked(CrossTransportRejectReason.WRONG_DIRECTION)
    }
    if (envelope.direction == CrossTransportDirection.DOWNLINK && rawEnvelope.size > CrossTransportBridgeLimits.MAX_BRIDGE_ENVELOPE_BYTES) {
      return@locked rejectLocked(CrossTransportRejectReason.TEXT_TOO_LONG)
    }
    val forwarded = CrossTransportEnvelopeCodec.forward(envelope)
      ?: return@locked rejectLocked(CrossTransportRejectReason.TTL_EXPIRED)
    val aIdentity = routeTable.lookup(envelope.aEphemeralTag, envelope.msgUuidHex, nowMs)
      ?: return@locked rejectLocked(CrossTransportRejectReason.ROUTE_NOT_FOUND)
    val dedupResult = dedup.checkAndRecord(envelope.msgUuidHex, envelope.direction, nowMs)
    when (dedupResult) {
      CrossTransportDedupStore.Result.DUPLICATE -> return@locked rejectDuplicateLocked()
      CrossTransportDedupStore.Result.LOOP -> {
        _state.value = _state.value.copy(
          rejectedCount = _state.value.rejectedCount + 1,
          loopRejectedCount = _state.value.loopRejectedCount + 1,
          lastRejectReason = CrossTransportRejectReason.LOOP_DETECTED,
        )
        return@locked BleToLoRaDecision.Rejected(CrossTransportRejectReason.LOOP_DETECTED)
      }
      CrossTransportDedupStore.Result.NEW -> Unit
    }
    val forwardedRaw = CrossTransportEnvelopeCodec.encode(forwarded)
      ?: return@locked rejectLocked(CrossTransportRejectReason.INVALID_ENVELOPE)
    when (envelope.direction) {
      CrossTransportDirection.DOWNLINK -> {
        _state.value = _state.value.copy(downlinkCount = _state.value.downlinkCount + 1)
        BleToLoRaDecision.DeliveredDownlink(forwarded, forwardedRaw, aIdentity)
      }
      CrossTransportDirection.HOP_ACK -> {
        _state.value = _state.value.copy(relayedAckCount = _state.value.relayedAckCount + 1)
        BleToLoRaDecision.ReturnedRelayAck(
          forwarded,
          forwardedRaw,
          aIdentity,
          CrossTransportReceiptStage.LORA_RELAYED,
        )
      }
      else -> {
        _state.value = _state.value.copy(relayedAckCount = _state.value.relayedAckCount + 1)
        BleToLoRaDecision.ReturnedRelayAck(
          forwarded,
          forwardedRaw,
          aIdentity,
          CrossTransportReceiptStage.PUBLIC_DELIVERED,
        )
      }
    }
  }

  fun resetForTest() = locked {
    dedup.clear()
    uplinkTimestamps.clear()
    _state.value = BleToLoRaBridgeState(boundGatewayNodeId = boundGatewayNodeId)
  }

  private fun resolveGatewayTarget(whitelist: CrossTransportWhitelist): Long {
    val bound = boundGatewayNodeId
    if (bound != null) return bound
    val allowed = whitelist.allowedGatewayNodeIds
    if (allowed.size == 1) return allowed.first()
    return CrossTransportBridgeLimits.BROADCAST_NODE_ID
  }

  private fun checkRateLimitLocked(nowMs: Long): Boolean {
    val iterator = uplinkTimestamps.iterator()
    while (iterator.hasNext()) {
      val stamp = iterator.next()
      if (nowMs - stamp >= CrossTransportLimits.RATE_WINDOW_MS) iterator.remove()
    }
    if (uplinkTimestamps.size >= CrossTransportLimits.UPLINK_PER_MINUTE) {
      _state.value = _state.value.copy(rateLimitedCount = _state.value.rateLimitedCount + 1)
      return false
    }
    return true
  }

  private fun rejectLocked(reason: CrossTransportRejectReason): BleToLoRaDecision.Rejected {
    _state.value = _state.value.copy(
      rejectedCount = _state.value.rejectedCount + 1,
      lastRejectReason = reason,
    )
    return BleToLoRaDecision.Rejected(reason)
  }

  private fun rejectDuplicateLocked(): BleToLoRaDecision.Rejected {
    _state.value = _state.value.copy(
      rejectedCount = _state.value.rejectedCount + 1,
      duplicateCount = _state.value.duplicateCount + 1,
      lastRejectReason = CrossTransportRejectReason.DUPLICATE,
    )
    return BleToLoRaDecision.Rejected(CrossTransportRejectReason.DUPLICATE)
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

data class SmpGatewayBridgeState(
  val enabled: Boolean = false,
  val internetOnline: Boolean = false,
  val radioConnected: Boolean = false,
  val batteryPercent: Int? = null,
  val lowBatteryPaused: Boolean = false,
  val active: Boolean = false,
  val uplinkCount: Int = 0,
  val beaconCount: Int = 0,
  val downlinkCount: Int = 0,
  val deliveredAckCount: Int = 0,
  val rejectedCount: Int = 0,
  val duplicateCount: Int = 0,
  val loopRejectedCount: Int = 0,
  val lastRejectReason: CrossTransportRejectReason? = null,
)

sealed interface SmpGatewayDecision {
  data class ForwardUplinkToSmp(
    val envelope: CrossTransportEnvelope,
    val rawEnvelope: ByteArray,
    val targetRouteHashHex: String,
    val aEphemeralTagHex: String,
    val sourceGatewayNodeId: Long,
    val hopAckEnvelope: CrossTransportEnvelope?,
    val hopAckRawEnvelope: ByteArray?,
  ) : SmpGatewayDecision

  data class RegisteredBeacon(
    val envelope: CrossTransportEnvelope,
    val aEphemeralTagHex: String,
    val gatewayNodeId: Long,
    val returnRouteHashHex: String,
  ) : SmpGatewayDecision

  data class ForwardDeliveredAckToSmp(
    val envelope: CrossTransportEnvelope,
    val rawEnvelope: ByteArray,
    val targetRouteHashHex: String,
    val aEphemeralTagHex: String,
    val sourceGatewayNodeId: Long,
  ) : SmpGatewayDecision

  data class ForwardDownlinkToLora(
    val envelope: CrossTransportEnvelope,
    val rawEnvelope: ByteArray,
    val targetGatewayNodeId: Long,
    val stage: CrossTransportReceiptStage?,
  ) : SmpGatewayDecision

  data class Rejected(val reason: CrossTransportRejectReason) : SmpGatewayDecision
}

class SmpGatewayBridge(
  val routeTable: SmpGatewayRouteTable = SmpGatewayRouteTable(),
  private val dedup: CrossTransportDedupStore = CrossTransportDedupStore(),
) {
  private val lock = ReentrantLock()
  private val _state = MutableStateFlow(SmpGatewayBridgeState())
  val state: StateFlow<SmpGatewayBridgeState> = _state.asStateFlow()

  fun snapshot(): SmpGatewayBridgeState = _state.value

  fun updateState(
    enabled: Boolean,
    radioConnected: Boolean,
    internetOnline: Boolean,
    batteryPercent: Int?,
  ): SmpGatewayBridgeState = locked {
    val lowBatteryPaused = batteryPercent != null && batteryPercent < CrossTransportLimits.BATTERY_PAUSE_PERCENT
    val active = enabled && radioConnected && internetOnline && !lowBatteryPaused
    _state.value = _state.value.copy(
      enabled = enabled,
      radioConnected = radioConnected,
      internetOnline = internetOnline,
      batteryPercent = batteryPercent,
      lowBatteryPaused = lowBatteryPaused,
      active = active,
    )
    _state.value
  }

  fun processLoraUplink(
    rawEnvelope: ByteArray,
    fromNodeId: Long,
    whitelist: CrossTransportWhitelist,
    nowMs: Long,
  ): SmpGatewayDecision = locked {
    val current = _state.value
    if (!current.enabled) return@locked rejectLocked(CrossTransportRejectReason.DISABLED)
    if (current.lowBatteryPaused) return@locked rejectLocked(CrossTransportRejectReason.LOW_BATTERY)
    if (!current.active) return@locked rejectLocked(CrossTransportRejectReason.NOT_ACTIVE)

    if (!whitelist.allowsGatewayNode(fromNodeId)) {
      return@locked rejectLocked(CrossTransportRejectReason.UNAUTHORIZED_SOURCE)
    }
    val envelope = CrossTransportEnvelopeCodec.decode(rawEnvelope)
      ?: return@locked rejectLocked(CrossTransportRejectReason.INVALID_ENVELOPE)
    when (envelope.direction) {
      CrossTransportDirection.UPLINK,
      CrossTransportDirection.PRESENCE_BEACON,
      CrossTransportDirection.DELIVERED_ACK,
      -> Unit
      else -> return@locked rejectLocked(CrossTransportRejectReason.WRONG_DIRECTION)
    }
    if (envelope.direction.isData && rawEnvelope.size > CrossTransportBridgeLimits.MAX_BRIDGE_ENVELOPE_BYTES) {
      return@locked rejectLocked(CrossTransportRejectReason.TEXT_TOO_LONG)
    }
    if (envelope.targetSmpRouteHash.all { it == 0.toByte() }) {
      return@locked rejectLocked(CrossTransportRejectReason.INVALID_ENVELOPE)
    }
    if (envelope.direction == CrossTransportDirection.PRESENCE_BEACON) {
      if (envelope.hopTtl <= 0) return@locked rejectLocked(CrossTransportRejectReason.TTL_EXPIRED)
    } else {
      if (envelope.hopTtl <= 1) return@locked rejectLocked(CrossTransportRejectReason.TTL_EXPIRED)
    }
    val forwarded = if (envelope.direction == CrossTransportDirection.PRESENCE_BEACON) {
      envelope
    } else {
      CrossTransportEnvelopeCodec.forward(envelope)
        ?: return@locked rejectLocked(CrossTransportRejectReason.TTL_EXPIRED)
    }
    val dedupResult = dedup.checkAndRecord(envelope.msgUuidHex, envelope.direction, nowMs)
    when (dedupResult) {
      CrossTransportDedupStore.Result.DUPLICATE -> return@locked rejectDuplicateLocked()
      CrossTransportDedupStore.Result.LOOP -> {
        _state.value = _state.value.copy(
          rejectedCount = _state.value.rejectedCount + 1,
          loopRejectedCount = _state.value.loopRejectedCount + 1,
          lastRejectReason = CrossTransportRejectReason.LOOP_DETECTED,
        )
        return@locked SmpGatewayDecision.Rejected(CrossTransportRejectReason.LOOP_DETECTED)
      }
      CrossTransportDedupStore.Result.NEW -> Unit
    }
    when (envelope.direction) {
      CrossTransportDirection.PRESENCE_BEACON -> {
        routeTable.record(
          aEphemeralTag = envelope.aEphemeralTag,
          gatewayNodeId = fromNodeId,
          returnRouteHashHex = envelope.targetSmpRouteHashHex,
          msgUuidHex = envelope.msgUuidHex,
          nowMs = nowMs,
          replaceReturnRoute = true,
        )
        _state.value = _state.value.copy(beaconCount = _state.value.beaconCount + 1)
        SmpGatewayDecision.RegisteredBeacon(
          envelope,
          envelope.aEphemeralTagHex,
          fromNodeId,
          envelope.targetSmpRouteHashHex,
        )
      }
      CrossTransportDirection.UPLINK -> {
        routeTable.record(
          aEphemeralTag = envelope.aEphemeralTag,
          gatewayNodeId = fromNodeId,
          returnRouteHashHex = envelope.targetSmpRouteHashHex,
          msgUuidHex = envelope.msgUuidHex,
          nowMs = nowMs,
          replaceReturnRoute = false,
        )
        val forwardedRaw = CrossTransportEnvelopeCodec.encode(forwarded)
          ?: return@locked rejectLocked(CrossTransportRejectReason.INVALID_ENVELOPE)
        val hopAckRaw = CrossTransportEnvelopeCodec.encodeControl(
          CrossTransportDirection.HOP_ACK,
          envelope.msgUuid,
          envelope.aEphemeralTag,
          envelope.targetSmpRouteHash,
        )
        val hopAckEnvelope = hopAckRaw?.let { CrossTransportEnvelopeCodec.decode(it) }
        _state.value = _state.value.copy(uplinkCount = _state.value.uplinkCount + 1)
        SmpGatewayDecision.ForwardUplinkToSmp(
          forwarded,
          forwardedRaw,
          envelope.targetSmpRouteHashHex,
          envelope.aEphemeralTagHex,
          fromNodeId,
          hopAckEnvelope,
          hopAckRaw,
        )
      }
      else -> {
        val forwardedRaw = CrossTransportEnvelopeCodec.encode(forwarded)
          ?: return@locked rejectLocked(CrossTransportRejectReason.INVALID_ENVELOPE)
        _state.value = _state.value.copy(deliveredAckCount = _state.value.deliveredAckCount + 1)
        SmpGatewayDecision.ForwardDeliveredAckToSmp(
          forwarded,
          forwardedRaw,
          envelope.targetSmpRouteHashHex,
          envelope.aEphemeralTagHex,
          fromNodeId,
        )
      }
    }
  }

  fun processSmpDownlink(
    rawEnvelope: ByteArray,
    whitelist: CrossTransportWhitelist,
    nowMs: Long,
    packetContactId: Long?,
  ): SmpGatewayDecision = locked {
    val current = _state.value
    if (!current.enabled) return@locked rejectLocked(CrossTransportRejectReason.DISABLED)
    if (current.lowBatteryPaused) return@locked rejectLocked(CrossTransportRejectReason.LOW_BATTERY)
    if (!current.active) return@locked rejectLocked(CrossTransportRejectReason.NOT_ACTIVE)

    if (!whitelist.allowsSmpContact(packetContactId)) {
      return@locked rejectLocked(CrossTransportRejectReason.UNAUTHORIZED_SOURCE)
    }
    val envelope = CrossTransportEnvelopeCodec.decode(rawEnvelope)
      ?: return@locked rejectLocked(CrossTransportRejectReason.INVALID_ENVELOPE)
    when (envelope.direction) {
      CrossTransportDirection.DOWNLINK,
      CrossTransportDirection.DELIVERED_ACK,
      -> Unit
      else -> return@locked rejectLocked(CrossTransportRejectReason.WRONG_DIRECTION)
    }
    if (envelope.direction == CrossTransportDirection.DOWNLINK && rawEnvelope.size > CrossTransportBridgeLimits.MAX_BRIDGE_ENVELOPE_BYTES) {
      return@locked rejectLocked(CrossTransportRejectReason.TEXT_TOO_LONG)
    }
    if (envelope.hopTtl <= 1) return@locked rejectLocked(CrossTransportRejectReason.TTL_EXPIRED)
    val forwarded = CrossTransportEnvelopeCodec.forward(envelope)
      ?: return@locked rejectLocked(CrossTransportRejectReason.TTL_EXPIRED)
    val entry = routeTable.entryForRouteHash(envelope.targetSmpRouteHashHex, nowMs)
      ?: routeTable.lookup(envelope.aEphemeralTagHex, nowMs)
      ?: return@locked rejectLocked(CrossTransportRejectReason.ROUTE_NOT_FOUND)
    if (entry.aEphemeralTagHex != envelope.aEphemeralTagHex) {
      return@locked rejectLocked(CrossTransportRejectReason.ROUTE_NOT_FOUND)
    }
    val dedupResult = dedup.checkAndRecord(envelope.msgUuidHex, envelope.direction, nowMs)
    when (dedupResult) {
      CrossTransportDedupStore.Result.DUPLICATE -> return@locked rejectDuplicateLocked()
      CrossTransportDedupStore.Result.LOOP -> {
        _state.value = _state.value.copy(
          rejectedCount = _state.value.rejectedCount + 1,
          loopRejectedCount = _state.value.loopRejectedCount + 1,
          lastRejectReason = CrossTransportRejectReason.LOOP_DETECTED,
        )
        return@locked SmpGatewayDecision.Rejected(CrossTransportRejectReason.LOOP_DETECTED)
      }
      CrossTransportDedupStore.Result.NEW -> Unit
    }
    val forwardedRaw = CrossTransportEnvelopeCodec.encode(forwarded)
      ?: return@locked rejectLocked(CrossTransportRejectReason.INVALID_ENVELOPE)
    when (envelope.direction) {
      CrossTransportDirection.DOWNLINK -> {
        _state.value = _state.value.copy(downlinkCount = _state.value.downlinkCount + 1)
        SmpGatewayDecision.ForwardDownlinkToLora(forwarded, forwardedRaw, entry.gatewayNodeId, null)
      }
      else -> {
        _state.value = _state.value.copy(deliveredAckCount = _state.value.deliveredAckCount + 1)
        SmpGatewayDecision.ForwardDownlinkToLora(
          forwarded,
          forwardedRaw,
          entry.gatewayNodeId,
          CrossTransportReceiptStage.PUBLIC_DELIVERED,
        )
      }
    }
  }

  suspend fun pollSmpDownlink(
    source: CrossTransportSmpDownlinkSource,
    whitelist: CrossTransportWhitelist,
    nowMs: Long,
  ): List<SmpGatewayDecision> {
    if (!snapshot().active) return emptyList()
    val routes = routeTable.snapshot(nowMs).values
      .map { it.returnRouteHashHex }
      .filter { it.isNotEmpty() }
      .toSet()
    if (routes.isEmpty()) return emptyList()
    val items = source.pollDownlink(routes, nowMs)
    if (items.isEmpty()) return emptyList()
    val results = ArrayList<SmpGatewayDecision>(items.size)
    for (item in items) {
      results.add(processSmpDownlink(item.rawEnvelope, whitelist, nowMs, item.senderContactId))
    }
    return results
  }

  fun resetForTest() = locked {
    dedup.clear()
    _state.value = SmpGatewayBridgeState()
  }

  private fun rejectLocked(reason: CrossTransportRejectReason): SmpGatewayDecision.Rejected {
    _state.value = _state.value.copy(
      rejectedCount = _state.value.rejectedCount + 1,
      lastRejectReason = reason,
    )
    return SmpGatewayDecision.Rejected(reason)
  }

  private fun rejectDuplicateLocked(): SmpGatewayDecision.Rejected {
    _state.value = _state.value.copy(
      rejectedCount = _state.value.rejectedCount + 1,
      duplicateCount = _state.value.duplicateCount + 1,
      lastRejectReason = CrossTransportRejectReason.DUPLICATE,
    )
    return SmpGatewayDecision.Rejected(CrossTransportRejectReason.DUPLICATE)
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

data class CrossTransportSmpDownlinkItem(
  val targetRouteHashHex: String,
  val rawEnvelope: ByteArray,
  val senderContactId: Long? = null,
)

interface CrossTransportSmpDownlinkSource {
  suspend fun pollDownlink(registeredRoutes: Set<String>, nowMs: Long): List<CrossTransportSmpDownlinkItem>
}

class InMemoryCrossTransportSmpDownlinkSource : CrossTransportSmpDownlinkSource {
  private val lock = ReentrantLock()
  private val queue = ArrayDeque<CrossTransportSmpDownlinkItem>()

  fun enqueue(item: CrossTransportSmpDownlinkItem) = locked {
    queue.addLast(item)
  }

  fun enqueue(item: CrossTransportSmpDownlinkItem, targetRouteHash: ByteArray) {
    enqueue(item.copy(targetRouteHashHex = MeshtasticBytes.bytesToHex(targetRouteHash)))
  }

  override suspend fun pollDownlink(
    registeredRoutes: Set<String>,
    nowMs: Long,
  ): List<CrossTransportSmpDownlinkItem> = locked {
    if (registeredRoutes.isEmpty()) return@locked emptyList()
    val delivered = ArrayList<CrossTransportSmpDownlinkItem>()
    val iterator = queue.iterator()
    while (iterator.hasNext()) {
      val item = iterator.next()
      if (registeredRoutes.contains(item.targetRouteHashHex.trim().lowercase())) {
        delivered.add(item)
        iterator.remove()
      }
    }
    delivered
  }

  fun pendingCount(): Int = locked { queue.size }

  fun clear() = locked { queue.clear() }

  private inline fun <T> locked(block: () -> T): T {
    lock.lock()
    try {
      return block()
    } finally {
      lock.unlock()
    }
  }
}

class PresenceBeaconScheduler(
  private val intervalMs: Long = CrossTransportLimits.PRESENCE_BEACON_INTERVAL_MS,
) {
  private val lock = ReentrantLock()
  private var lastSentAtMs: Long? = null

  fun canSend(nowMs: Long): Boolean = locked {
    val last = lastSentAtMs
    last == null || nowMs - last >= intervalMs || nowMs < last
  }

  fun markSent(nowMs: Long) = locked {
    lastSentAtMs = nowMs
  }

  fun lastSentAtMs(): Long? = locked { lastSentAtMs }

  fun reset() = locked { lastSentAtMs = null }

  private inline fun <T> locked(block: () -> T): T {
    lock.lock()
    try {
      return block()
    } finally {
      lock.unlock()
    }
  }
}
