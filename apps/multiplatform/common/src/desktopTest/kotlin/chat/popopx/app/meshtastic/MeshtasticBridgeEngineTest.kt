package chat.popopx.app.meshtastic

import chat.popopx.meshtastic.BridgeDecision
import chat.popopx.meshtastic.BridgeDedupStore
import chat.popopx.meshtastic.BridgeDirection
import chat.popopx.meshtastic.BridgeEnvelope
import chat.popopx.meshtastic.BridgeEnvelopeCodec
import chat.popopx.meshtastic.BridgeRejectReason
import chat.popopx.meshtastic.BridgeRelayEngine
import chat.popopx.meshtastic.BridgeRelayState
import chat.popopx.meshtastic.BridgeTargetRoute
import chat.popopx.meshtastic.BridgeWhitelist
import chat.popopx.meshtastic.MeshtasticBridgeAckCodec
import chat.popopx.meshtastic.MeshtasticBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MeshtasticBridgeEngineTest {
  private val whitelist = BridgeWhitelist(
    allowedSourceNodes = setOf(1001L, 1002L),
    allowedContactIds = setOf(7L),
    allowedGroupIds = setOf(555L),
    allowedLoraNodeIds = setOf(2002L),
  )

  private fun uuid(seed: Int): ByteArray =
    ByteArray(16) { index -> ((seed * 31 + index * 7 + 3) and 0xFF).toByte() }

  private fun rawEnvelope(
    direction: BridgeDirection,
    msgUuid: ByteArray,
    sourceNodeId: Long = 1001L,
    target: BridgeTargetRoute = BridgeTargetRoute.SmpContact(7L),
    ciphertextSize: Int = 17,
  ): ByteArray {
    val ciphertext = ByteArray(ciphertextSize) { index -> ((index * 5 + 1) and 0xFF).toByte() }
    return assertNotNull(
      BridgeEnvelopeCodec.encode(BridgeEnvelope(direction, msgUuid, sourceNodeId, target, ciphertext))
    )
  }

  private fun uplinkRaw(
    msgUuid: ByteArray,
    sourceNodeId: Long = 1001L,
    target: BridgeTargetRoute = BridgeTargetRoute.SmpContact(7L),
  ): ByteArray = rawEnvelope(BridgeDirection.UPLINK_TO_SMP, msgUuid, sourceNodeId, target)

  private fun downlinkRaw(
    msgUuid: ByteArray,
    target: BridgeTargetRoute = BridgeTargetRoute.LoraNode(2002L),
    sourceNodeId: Long = 1001L,
  ): ByteArray = rawEnvelope(BridgeDirection.DOWNLINK_TO_LORA, msgUuid, sourceNodeId, target)

  private fun activeEngine(
    fraction: Double = 0.0,
    batteryPercent: Int? = 80,
  ): BridgeRelayEngine {
    val engine = BridgeRelayEngine(randomFraction = { fraction })
    engine.updateState(
      enabled = true,
      radioConnected = true,
      internetOnline = true,
      batteryPercent = batteryPercent,
    )
    return engine
  }

  private fun assertRejected(reason: BridgeRejectReason, decision: BridgeDecision) {
    val rejected = assertIs<BridgeDecision.Rejected>(decision)
    assertEquals(reason, rejected.reason)
  }

  @Test
  fun defaultStateIsDisabledAndGatesCheckEveryActivationPrerequisite() {
    val engine = BridgeRelayEngine()
    var state = engine.snapshot()
    assertEquals(BridgeRelayState(), state)
    assertFalse(state.enabled)
    assertFalse(state.active)
    assertFalse(state.lowBatteryPaused)
    assertRejected(BridgeRejectReason.DISABLED, engine.processLoRaUplink(uplinkRaw(uuid(1)), whitelist = whitelist, nowMs = 1_000L))
    assertEquals(1, engine.snapshot().rejectedCount)
    assertEquals(BridgeRejectReason.DISABLED, engine.snapshot().lastRejectReason)
    assertRejected(BridgeRejectReason.DISABLED, engine.processSmpDownlink(downlinkRaw(uuid(2)), whitelist, nowMs = 1_001L))
    assertEquals(2, engine.snapshot().rejectedCount)

    engine.updateState(enabled = true, radioConnected = false, internetOnline = true, batteryPercent = 80)
    assertFalse(engine.snapshot().active)
    assertRejected(BridgeRejectReason.NOT_ACTIVE, engine.processLoRaUplink(uplinkRaw(uuid(3)), whitelist = whitelist, nowMs = 2_000L))

    engine.updateState(radioConnected = true, internetOnline = false)
    assertFalse(engine.snapshot().active)
    assertRejected(BridgeRejectReason.NOT_ACTIVE, engine.processSmpDownlink(downlinkRaw(uuid(4)), whitelist, nowMs = 2_001L))

    engine.updateState(internetOnline = true, batteryPercent = 19)
    state = engine.snapshot()
    assertTrue(state.lowBatteryPaused)
    assertFalse(state.active)
    assertRejected(BridgeRejectReason.LOW_BATTERY, engine.processLoRaUplink(uplinkRaw(uuid(5)), whitelist = whitelist, nowMs = 2_002L))
    assertRejected(BridgeRejectReason.LOW_BATTERY, engine.processSmpDownlink(downlinkRaw(uuid(6)), whitelist, nowMs = 2_003L))

    engine.updateState(batteryPercent = 20)
    state = engine.snapshot()
    assertFalse(state.lowBatteryPaused)
    assertTrue(state.active)
    assertIs<BridgeDecision.AcceptedUplink>(
      engine.processLoRaUplink(uplinkRaw(uuid(7)), whitelist = whitelist, nowMs = 2_004L)
    )
    assertIs<BridgeDecision.AcceptedDownlink>(
      engine.processSmpDownlink(downlinkRaw(uuid(8)), whitelist, nowMs = 2_005L, packetContactId = 7L)
    )

    engine.updateState(batteryPercent = null)
    assertFalse(engine.snapshot().lowBatteryPaused)
    assertTrue(engine.snapshot().active)

    engine.updateState(enabled = false)
    assertFalse(engine.snapshot().active)
    assertRejected(BridgeRejectReason.DISABLED, engine.processLoRaUplink(uplinkRaw(uuid(9)), whitelist = whitelist, nowMs = 2_006L))
  }

  @Test
  fun uplinkValidatesEnvelopeDirectionSourceAndTargetsBeforeTouchingDedup() {
    val engine = activeEngine()
    val firstUuid = uuid(20)

    assertRejected(BridgeRejectReason.INVALID_ENVELOPE, engine.processLoRaUplink(ByteArray(12), whitelist = whitelist, nowMs = 1_000L))
    assertRejected(BridgeRejectReason.WRONG_DIRECTION, engine.processLoRaUplink(downlinkRaw(firstUuid), whitelist = whitelist, nowMs = 1_001L))
    assertRejected(
      BridgeRejectReason.INVALID_ENVELOPE,
      engine.processLoRaUplink(uplinkRaw(firstUuid), packetSourceNodeId = 9999L, whitelist = whitelist, nowMs = 1_002L),
    )
    assertRejected(
      BridgeRejectReason.UNAUTHORIZED_SOURCE,
      engine.processLoRaUplink(uplinkRaw(firstUuid, sourceNodeId = 3000L), packetSourceNodeId = 3000L, whitelist = whitelist, nowMs = 1_003L),
    )
    assertRejected(
      BridgeRejectReason.UNAUTHORIZED_TARGET,
      engine.processLoRaUplink(uplinkRaw(firstUuid, target = BridgeTargetRoute.SmpContact(8L)), whitelist = whitelist, nowMs = 1_004L),
    )
    assertRejected(
      BridgeRejectReason.UNAUTHORIZED_TARGET,
      engine.processLoRaUplink(uplinkRaw(firstUuid, target = BridgeTargetRoute.SmpGroup(556L)), whitelist = whitelist, nowMs = 1_005L),
    )
    assertRejected(
      BridgeRejectReason.WRONG_DIRECTION,
      engine.processLoRaUplink(uplinkRaw(firstUuid, target = BridgeTargetRoute.LoraNode(2002L)), whitelist = whitelist, nowMs = 1_006L),
    )
    assertEquals(7, engine.snapshot().rejectedCount)
    assertEquals(0, engine.snapshot().uplinkCount)
    assertEquals(0, engine.snapshot().pendingAckCount)

    val accepted = assertIs<BridgeDecision.AcceptedUplink>(
      engine.processLoRaUplink(uplinkRaw(firstUuid), whitelist = whitelist, nowMs = 1_007L)
    )
    assertEquals(1001L, accepted.envelope.sourceNodeId)
    assertEquals(BridgeTargetRoute.SmpContact(7L), accepted.envelope.target)
    assertEquals(1, engine.snapshot().uplinkCount)
    assertEquals(1, engine.snapshot().pendingAckCount)

    assertRejected(BridgeRejectReason.DUPLICATE, engine.processLoRaUplink(uplinkRaw(firstUuid), whitelist = whitelist, nowMs = 1_008L))
    assertEquals(1, engine.snapshot().duplicateCount)
    assertEquals(1, engine.snapshot().uplinkCount)

    val groupAccepted = assertIs<BridgeDecision.AcceptedUplink>(
      engine.processLoRaUplink(
        uplinkRaw(uuid(21), sourceNodeId = 1002L, target = BridgeTargetRoute.SmpGroup(555L)),
        packetSourceNodeId = 1002L,
        whitelist = whitelist,
        nowMs = 1_009L,
      )
    )
    assertEquals(BridgeTargetRoute.SmpGroup(555L), groupAccepted.envelope.target)
  }

  @Test
  fun uplinkRateLimitAllowsTenPerMinuteAndDoesNotPoisonTheRejectedUuid() {
    val engine = activeEngine()
    for (i in 1..10) {
      assertIs<BridgeDecision.AcceptedUplink>(
        engine.processLoRaUplink(uplinkRaw(uuid(100 + i)), whitelist = whitelist, nowMs = 1_000L + i)
      )
    }
    assertEquals(10, engine.snapshot().uplinkCount)
    assertEquals(10, engine.snapshot().pendingAckCount)

    val limitedUuid = uuid(111)
    assertRejected(
      BridgeRejectReason.RATE_LIMITED,
      engine.processLoRaUplink(uplinkRaw(limitedUuid), whitelist = whitelist, nowMs = 2_000L),
    )
    assertEquals(10, engine.snapshot().uplinkCount)
    assertEquals(10, engine.snapshot().pendingAckCount)

    assertRejected(
      BridgeRejectReason.RATE_LIMITED,
      engine.processLoRaUplink(uplinkRaw(limitedUuid), whitelist = whitelist, nowMs = 60_999L),
    )
    assertIs<BridgeDecision.AcceptedUplink>(
      engine.processLoRaUplink(uplinkRaw(limitedUuid), whitelist = whitelist, nowMs = 61_001L)
    )
    assertEquals(11, engine.snapshot().uplinkCount)
    assertEquals(11, engine.snapshot().pendingAckCount)
    assertRejected(
      BridgeRejectReason.DUPLICATE,
      engine.processLoRaUplink(uplinkRaw(limitedUuid), whitelist = whitelist, nowMs = 61_002L),
    )
  }

  @Test
  fun smpAckAndNakProduceJitteredAckPacketsAndConsumePendingUplinks() {
    val fast = activeEngine(fraction = 0.0)
    val fastUuid = uuid(201)
    assertIs<BridgeDecision.AcceptedUplink>(fast.processLoRaUplink(uplinkRaw(fastUuid), whitelist = whitelist, nowMs = 1_000L))
    val ack = assertNotNull(fast.onSmpAck(fastUuid, nowMs = 1_100L))
    assertEquals(1001L, ack.targetNodeId)
    assertEquals(MeshtasticBytes.bytesToHex(fastUuid), ack.msgUuidHex)
    assertEquals(200L, ack.delayMs)
    assertEquals(MeshtasticBridgeAckCodec.STATUS_ACK, ack.status)
    val decodedAck = assertNotNull(MeshtasticBridgeAckCodec.decode(ack.ackBytes))
    assertEquals(MeshtasticBridgeAckCodec.STATUS_ACK, decodedAck.status)
    assertTrue(fastUuid.contentEquals(decodedAck.msgUuid))
    assertEquals(1, fast.snapshot().ackSentCount)
    assertEquals(0, fast.snapshot().pendingAckCount)
    assertNull(fast.onSmpAck(fastUuid, nowMs = 1_200L))
    assertNull(fast.onSmpNak(fastUuid, nowMs = 1_201L))
    assertNull(fast.onSmpAck(ByteArray(15), nowMs = 1_202L))
    assertNull(fast.onSmpNak(uuid(202), nowMs = 1_203L))
    assertEquals(1, fast.snapshot().ackSentCount)

    val slow = activeEngine(fraction = 1.0)
    val slowUuid = uuid(203)
    assertIs<BridgeDecision.AcceptedUplink>(slow.processLoRaUplink(uplinkRaw(slowUuid), whitelist = whitelist, nowMs = 2_000L))
    val nak = assertNotNull(slow.onSmpNak(slowUuid, nowMs = 2_100L))
    assertEquals(1_500L, nak.delayMs)
    assertEquals(MeshtasticBridgeAckCodec.STATUS_NAK, nak.status)
    val decodedNak = assertNotNull(MeshtasticBridgeAckCodec.decode(nak.ackBytes))
    assertEquals(MeshtasticBridgeAckCodec.STATUS_NAK, decodedNak.status)
    assertEquals(0, slow.snapshot().pendingAckCount)

    val middle = activeEngine(fraction = 0.5)
    val middleUuid = uuid(204)
    assertIs<BridgeDecision.AcceptedUplink>(middle.processLoRaUplink(uplinkRaw(middleUuid), whitelist = whitelist, nowMs = 3_000L))
    assertEquals(850L, assertNotNull(middle.onSmpAck(middleUuid, nowMs = 3_100L)).delayMs)

    val clamped = activeEngine(fraction = 2.0)
    val lowUuid = uuid(205)
    val highUuid = uuid(206)
    assertIs<BridgeDecision.AcceptedUplink>(clamped.processLoRaUplink(uplinkRaw(lowUuid), whitelist = whitelist, nowMs = 4_000L))
    assertIs<BridgeDecision.AcceptedUplink>(clamped.processLoRaUplink(uplinkRaw(highUuid), whitelist = whitelist, nowMs = 4_001L))
    assertEquals(2, clamped.snapshot().pendingAckCount)
    assertEquals(1_500L, assertNotNull(clamped.onSmpAck(lowUuid, nowMs = 4_100L)).delayMs)
    assertEquals(1, clamped.snapshot().pendingAckCount)
    assertEquals(1_500L, assertNotNull(clamped.onSmpNak(highUuid, nowMs = 4_200L)).delayMs)
    assertEquals(0, clamped.snapshot().pendingAckCount)
    assertEquals(2, clamped.snapshot().ackSentCount)

    val negative = activeEngine(fraction = -3.0)
    val negativeUuid = uuid(207)
    assertIs<BridgeDecision.AcceptedUplink>(negative.processLoRaUplink(uplinkRaw(negativeUuid), whitelist = whitelist, nowMs = 5_000L))
    assertEquals(200L, assertNotNull(negative.onSmpAck(negativeUuid, nowMs = 5_100L)).delayMs)
  }

  @Test
  fun downlinkRequiresWhitelistedSourceContactAndLoraTarget() {
    val engine = activeEngine()
    val msgUuid = uuid(301)

    assertRejected(
      BridgeRejectReason.INVALID_ENVELOPE,
      engine.processSmpDownlink(ByteArray(9), whitelist, nowMs = 1_000L, packetContactId = 7L),
    )
    assertRejected(
      BridgeRejectReason.WRONG_DIRECTION,
      engine.processSmpDownlink(uplinkRaw(msgUuid), whitelist, nowMs = 1_001L, packetContactId = 7L),
    )
    assertRejected(
      BridgeRejectReason.WRONG_DIRECTION,
      engine.processSmpDownlink(
        downlinkRaw(msgUuid, target = BridgeTargetRoute.SmpContact(7L)),
        whitelist,
        nowMs = 1_002L,
        packetContactId = 7L,
      ),
    )
    assertRejected(
      BridgeRejectReason.UNAUTHORIZED_SOURCE,
      engine.processSmpDownlink(downlinkRaw(msgUuid), whitelist, nowMs = 1_003L, packetContactId = 99L),
    )
    assertRejected(
      BridgeRejectReason.UNAUTHORIZED_TARGET,
      engine.processSmpDownlink(
        downlinkRaw(msgUuid, target = BridgeTargetRoute.LoraNode(9999L)),
        whitelist,
        nowMs = 1_004L,
        packetContactId = 7L,
      ),
    )
    assertEquals(0, engine.snapshot().downlinkCount)

    val accepted = assertIs<BridgeDecision.AcceptedDownlink>(
      engine.processSmpDownlink(downlinkRaw(msgUuid), whitelist, nowMs = 1_005L, packetContactId = 7L)
    )
    assertEquals(BridgeTargetRoute.LoraNode(2002L), accepted.envelope.target)
    assertEquals(1, engine.snapshot().downlinkCount)

    assertRejected(
      BridgeRejectReason.DUPLICATE,
      engine.processSmpDownlink(downlinkRaw(msgUuid), whitelist, nowMs = 1_006L, packetContactId = 7L),
    )
    assertEquals(1, engine.snapshot().duplicateCount)
    assertEquals(1, engine.snapshot().downlinkCount)

    val withoutPacketContact = assertIs<BridgeDecision.AcceptedDownlink>(
      engine.processSmpDownlink(downlinkRaw(uuid(302)), whitelist, nowMs = 1_007L, packetContactId = null)
    )
    assertEquals(2002L, (withoutPacketContact.envelope.target as BridgeTargetRoute.LoraNode).nodeId)
    assertEquals(2, engine.snapshot().downlinkCount)
  }

  @Test
  fun antiLoopBlocksBouncedEnvelopesAndDedupBlocksOtherReplays() {
    val engine = activeEngine()
    val downUpUuid = uuid(401)
    assertIs<BridgeDecision.AcceptedDownlink>(
      engine.processSmpDownlink(downlinkRaw(downUpUuid), whitelist, nowMs = 1_000L, packetContactId = 7L)
    )
    assertRejected(
      BridgeRejectReason.LOOP_DETECTED,
      engine.processLoRaUplink(uplinkRaw(downUpUuid), whitelist = whitelist, nowMs = 1_001L),
    )
    assertEquals(1, engine.snapshot().loopRejectedCount)
    assertEquals(0, engine.snapshot().uplinkCount)
    assertRejected(
      BridgeRejectReason.LOOP_DETECTED,
      engine.processLoRaUplink(uplinkRaw(downUpUuid), whitelist = whitelist, nowMs = 1_002L),
    )
    assertEquals(2, engine.snapshot().loopRejectedCount)
    assertEquals(0, engine.snapshot().uplinkCount)

    val upDownUuid = uuid(402)
    assertIs<BridgeDecision.AcceptedUplink>(
      engine.processLoRaUplink(uplinkRaw(upDownUuid), whitelist = whitelist, nowMs = 2_000L)
    )
    assertRejected(
      BridgeRejectReason.LOOP_DETECTED,
      engine.processSmpDownlink(downlinkRaw(upDownUuid), whitelist, nowMs = 2_001L, packetContactId = 7L),
    )
    assertEquals(3, engine.snapshot().loopRejectedCount)
    assertRejected(
      BridgeRejectReason.DUPLICATE,
      engine.processLoRaUplink(uplinkRaw(upDownUuid), whitelist = whitelist, nowMs = 2_002L),
    )
    assertEquals(1, engine.snapshot().duplicateCount)

    assertIs<BridgeDecision.AcceptedDownlink>(
      engine.processSmpDownlink(downlinkRaw(uuid(403)), whitelist, nowMs = 2_003L, packetContactId = 7L)
    )
    assertRejected(
      BridgeRejectReason.LOOP_DETECTED,
      engine.processLoRaUplink(uplinkRaw(uuid(403)), whitelist = whitelist, nowMs = 2_004L),
    )
    assertEquals(4, engine.snapshot().loopRejectedCount)
    assertIs<BridgeDecision.AcceptedUplink>(
      engine.processLoRaUplink(uplinkRaw(uuid(404)), whitelist = whitelist, nowMs = 2_005L)
    )
  }

  @Test
  fun dedupStoreTracksDirectionTtlAndCapacityInFifoOrder() {
    val store = BridgeDedupStore(maxEntries = 3, ttlMs = 1_000L)
    assertEquals(BridgeDedupStore.Result.NEW, store.checkAndRecord("a", BridgeDirection.UPLINK_TO_SMP, 0L))
    assertEquals(BridgeDedupStore.Result.DUPLICATE, store.checkAndRecord("a", BridgeDirection.UPLINK_TO_SMP, 0L))
    assertEquals(BridgeDedupStore.Result.LOOP, store.checkAndRecord("a", BridgeDirection.DOWNLINK_TO_LORA, 0L))
    assertTrue(store.contains("a", 0L))
    assertFalse(store.contains("b", 0L))
    assertEquals(1, store.size(0L))

    assertEquals(BridgeDedupStore.Result.NEW, store.checkAndRecord("b", BridgeDirection.DOWNLINK_TO_LORA, 10L))
    assertEquals(BridgeDedupStore.Result.NEW, store.checkAndRecord("c", BridgeDirection.UPLINK_TO_SMP, 20L))
    assertEquals(3, store.size(30L))
    assertEquals(BridgeDedupStore.Result.NEW, store.checkAndRecord("d", BridgeDirection.UPLINK_TO_SMP, 40L))
    assertEquals(3, store.size(50L))
    assertFalse(store.contains("a", 50L))
    assertTrue(store.contains("b", 50L))
    assertTrue(store.contains("c", 50L))
    assertTrue(store.contains("d", 50L))

    assertTrue(store.contains("d", 1_040L))
    assertFalse(store.contains("d", 1_041L))
    assertEquals(0, store.size(1_041L))

    assertEquals(BridgeDedupStore.Result.NEW, store.checkAndRecord("e", BridgeDirection.UPLINK_TO_SMP, 2_000L))
    store.clear()
    assertEquals(0, store.size(2_001L))
    assertEquals(BridgeDedupStore.Result.NEW, store.checkAndRecord("e", BridgeDirection.UPLINK_TO_SMP, 2_002L))
  }

  @Test
  fun resetForTestClearsQuotaPendingDedupAntiLoopAndState() {
    val engine = activeEngine()
    val firstUuid = uuid(501)
    for (i in 1..10) {
      assertIs<BridgeDecision.AcceptedUplink>(
        engine.processLoRaUplink(
          uplinkRaw(if (i == 1) firstUuid else uuid(500 + i)),
          whitelist = whitelist,
          nowMs = 1_000L + i,
        )
      )
    }
    val downUuid = uuid(520)
    assertIs<BridgeDecision.AcceptedDownlink>(
      engine.processSmpDownlink(downlinkRaw(downUuid), whitelist, nowMs = 1_020L, packetContactId = 7L)
    )
    assertNotNull(engine.onSmpAck(firstUuid, nowMs = 1_030L))
    assertTrue(engine.snapshot().uplinkCount > 0)
    assertTrue(engine.snapshot().downlinkCount > 0)
    assertTrue(engine.snapshot().ackSentCount > 0)

    engine.resetForTest()
    assertEquals(BridgeRelayState(), engine.snapshot())
    assertNull(engine.onSmpAck(firstUuid, nowMs = 2_000L))
    assertRejected(
      BridgeRejectReason.DISABLED,
      engine.processLoRaUplink(uplinkRaw(firstUuid), whitelist = whitelist, nowMs = 2_001L),
    )

    engine.updateState(enabled = true, radioConnected = true, internetOnline = true, batteryPercent = 80)
    assertIs<BridgeDecision.AcceptedUplink>(
      engine.processLoRaUplink(uplinkRaw(firstUuid), whitelist = whitelist, nowMs = 2_002L)
    )
    assertIs<BridgeDecision.AcceptedUplink>(
      engine.processLoRaUplink(uplinkRaw(downUuid), whitelist = whitelist, nowMs = 2_003L)
    )
    assertIs<BridgeDecision.AcceptedDownlink>(
      engine.processSmpDownlink(downlinkRaw(uuid(521)), whitelist, nowMs = 2_004L, packetContactId = 7L)
    )
  }
}
