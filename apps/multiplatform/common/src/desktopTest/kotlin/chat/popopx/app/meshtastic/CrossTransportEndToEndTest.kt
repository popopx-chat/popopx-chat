package chat.popopx.app.meshtastic

import chat.popopx.meshtastic.BleToLoRaBridge
import chat.popopx.meshtastic.BleToLoRaDecision
import chat.popopx.meshtastic.BleBridgeRouteTable
import chat.popopx.meshtastic.CrossTransportAddressing
import chat.popopx.meshtastic.CrossTransportBridgeLimits
import chat.popopx.meshtastic.CrossTransportDedupStore
import chat.popopx.meshtastic.CrossTransportDirection
import chat.popopx.meshtastic.CrossTransportEnvelope
import chat.popopx.meshtastic.CrossTransportEnvelopeCodec
import chat.popopx.meshtastic.CrossTransportLimits
import chat.popopx.meshtastic.CrossTransportReceiptStage
import chat.popopx.meshtastic.CrossTransportRejectReason
import chat.popopx.meshtastic.CrossTransportSmpDownlinkItem
import chat.popopx.meshtastic.CrossTransportWhitelist
import chat.popopx.meshtastic.InMemoryCrossTransportRouteStorage
import chat.popopx.meshtastic.InMemoryCrossTransportSmpDownlinkSource
import chat.popopx.meshtastic.MeshtasticBytes
import chat.popopx.meshtastic.MeshtasticCrypto
import chat.popopx.meshtastic.MeshtasticLimits
import chat.popopx.meshtastic.MeshtasticLocalIdentity
import chat.popopx.meshtastic.PresenceBeaconScheduler
import chat.popopx.meshtastic.SmpGatewayBridge
import chat.popopx.meshtastic.SmpGatewayDecision
import chat.popopx.meshtastic.SmpGatewayRouteTable
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CrossTransportEndToEndTest {
  private val whitelist = CrossTransportWhitelist(
    allowedCabinBleIdentities = setOf("a-ble"),
    allowedGatewayNodeIds = setOf(2002L),
    allowedSmpContactIds = setOf(7001L),
  )

  private fun uuid(seed: Int): ByteArray =
    ByteArray(16) { index -> ((seed * 37 + index * 11 + 5) and 0xFF).toByte() }

  private fun activeBridge(
    bridge: BleToLoRaBridge,
    batteryPercent: Int? = 80,
  ): BleToLoRaBridge {
    bridge.updateState(
      enabled = true,
      radioConnected = true,
      internetOnline = false,
      cabinBleAvailable = true,
      batteryPercent = batteryPercent,
    )
    return bridge
  }

  private fun activeGateway(
    gateway: SmpGatewayBridge,
    batteryPercent: Int? = 80,
  ): SmpGatewayBridge {
    gateway.updateState(
      enabled = true,
      radioConnected = true,
      internetOnline = true,
      batteryPercent = batteryPercent,
    )
    return gateway
  }

  private fun assertBleRejected(reason: CrossTransportRejectReason, decision: BleToLoRaDecision) {
    val rejected = assertIs<BleToLoRaDecision.Rejected>(decision)
    assertEquals(reason, rejected.reason)
  }

  private fun assertGatewayRejected(reason: CrossTransportRejectReason, decision: SmpGatewayDecision) {
    val rejected = assertIs<SmpGatewayDecision.Rejected>(decision)
    assertEquals(reason, rejected.reason)
  }

  private fun uplinkRaw(
    identityA: MeshtasticLocalIdentity,
    identityD: MeshtasticLocalIdentity,
    msgUuid: ByteArray,
    tagA: ByteArray,
    routeD: ByteArray,
    text: String,
    ttl: Int = CrossTransportLimits.HOP_TTL_DEFAULT,
  ): ByteArray = assertNotNull(
    CrossTransportEnvelopeCodec.sealText(
      CrossTransportDirection.UPLINK,
      identityA,
      identityD.publicKey,
      msgUuid,
      tagA,
      routeD,
      text,
      ttl,
    )
  )

  private fun downlinkRaw(
    identityD: MeshtasticLocalIdentity,
    identityA: MeshtasticLocalIdentity,
    msgUuid: ByteArray,
    tagA: ByteArray,
    routeA: ByteArray,
    text: String,
    ttl: Int = CrossTransportLimits.HOP_TTL_DEFAULT,
  ): ByteArray = assertNotNull(
    CrossTransportEnvelopeCodec.sealText(
      CrossTransportDirection.DOWNLINK,
      identityD,
      identityA.publicKey,
      msgUuid,
      tagA,
      routeA,
      text,
      ttl,
    )
  )

  @Test
  fun envelopeRoundTripKeepsBodyOpaqueToRelaysAndFitsOneLoraPacket() {
    val identityA = MeshtasticLocalIdentity.generate()
    val identityD = MeshtasticLocalIdentity.generate()
    val relayB = MeshtasticLocalIdentity.generate()
    val relayC = MeshtasticLocalIdentity.generate()
    val tagA = CrossTransportAddressing.aEphemeralTagForPublicKey(identityA.publicKey)
    val routeD = CrossTransportAddressing.targetRouteHash(identityD.publicKey)
    val msgUuid = uuid(1)

    val raw = uplinkRaw(identityA, identityD, msgUuid, tagA, routeD, "hello through three hops")
    assertTrue(raw.size <= CrossTransportLimits.HEADER_BYTES + CrossTransportLimits.AEAD_TAG_BYTES + 140)
    assertTrue(raw.size <= MeshtasticLimits.MAX_LORA_SINGLE_PACKET_BYTES)

    val decoded = assertNotNull(CrossTransportEnvelopeCodec.decode(raw))
    assertEquals(CrossTransportDirection.UPLINK, decoded.direction)
    assertEquals(CrossTransportLimits.HOP_TTL_DEFAULT, decoded.hopTtl)
    assertTrue(msgUuid.contentEquals(decoded.msgUuid))
    assertTrue(tagA.contentEquals(decoded.aEphemeralTag))
    assertTrue(routeD.contentEquals(decoded.targetSmpRouteHash))
    assertEquals("hello through three hops", CrossTransportEnvelopeCodec.openText(identityD, identityA.publicKey, decoded))
    assertNull(CrossTransportEnvelopeCodec.openData(relayB, identityA.publicKey, decoded))
    assertNull(CrossTransportEnvelopeCodec.openData(relayC, identityA.publicKey, decoded))
    assertNull(CrossTransportEnvelopeCodec.openData(identityD, relayB.publicKey, decoded))

    val tampered = raw.copyOf()
    tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 1).toByte()
    val tamperedEnvelope = assertNotNull(CrossTransportEnvelopeCodec.decode(tampered))
    assertNull(CrossTransportEnvelopeCodec.openData(identityD, identityA.publicKey, tamperedEnvelope))

    val directOnly = assertNotNull(
      MeshtasticCrypto.seal(identityA, identityD.publicKey, msgUuid, CrossTransportEnvelopeCodec.aadFor(decoded), "x".encodeToByteArray())
    )
    assertNull(
      MeshtasticCrypto.openCrossTransport(identityD, identityA.publicKey, msgUuid, CrossTransportEnvelopeCodec.aadFor(decoded), directOnly)
    )
  }

  @Test
  fun hopTtlCountsThreeHopsAndDropsWhenExhausted() {
    val identityA = MeshtasticLocalIdentity.generate()
    val identityD = MeshtasticLocalIdentity.generate()
    val tagA = CrossTransportAddressing.aEphemeralTagForPublicKey(identityA.publicKey)
    val routeD = CrossTransportAddressing.targetRouteHash(identityD.publicKey)
    val raw = uplinkRaw(identityA, identityD, uuid(2), tagA, routeD, "ttl", ttl = 3)
    val envelope = assertNotNull(CrossTransportEnvelopeCodec.decode(raw))
    val first = assertNotNull(CrossTransportEnvelopeCodec.forward(envelope))
    assertEquals(2, first.hopTtl)
    val second = assertNotNull(CrossTransportEnvelopeCodec.forward(first))
    assertEquals(1, second.hopTtl)
    assertNull(CrossTransportEnvelopeCodec.forward(second))

    val zeroTtl = assertNotNull(
      CrossTransportEnvelope(
        CrossTransportDirection.UPLINK,
        uuid(3),
        tagA,
        routeD,
        hopTtl = 0,
        ciphertext = ByteArray(17),
      ).let { CrossTransportEnvelopeCodec.encode(it) }
    )
    assertEquals(0, assertNotNull(CrossTransportEnvelopeCodec.decode(zeroTtl)).hopTtl)
    val overflow = raw.copyOf()
    overflow[1] = 4
    assertNull(CrossTransportEnvelopeCodec.decode(overflow))
  }

  @Test
  fun bridgeBoundaryAccepts140Utf8BytesAndRejects141Bytes() {
    val identityA = MeshtasticLocalIdentity.generate()
    val identityD = MeshtasticLocalIdentity.generate()
    val tagA = CrossTransportAddressing.aEphemeralTagForPublicKey(identityA.publicKey)
    val routeD = CrossTransportAddressing.targetRouteHash(identityD.publicKey)

    for (size in listOf(139, 140)) {
      val text = "a".repeat(size)
      val raw = uplinkRaw(identityA, identityD, uuid(10 + size), tagA, routeD, text)
      assertEquals(CrossTransportLimits.HEADER_BYTES + CrossTransportLimits.AEAD_TAG_BYTES + size, raw.size)
      val decoded = assertNotNull(CrossTransportEnvelopeCodec.decode(raw))
      assertEquals(text, CrossTransportEnvelopeCodec.openText(identityD, identityA.publicKey, decoded))
    }

    assertNull(
      CrossTransportEnvelopeCodec.sealText(
        CrossTransportDirection.UPLINK,
        identityA,
        identityD.publicKey,
        uuid(11),
        tagA,
        routeD,
        "a".repeat(141),
      )
    )
    assertNull(
      CrossTransportEnvelopeCodec.sealData(
        CrossTransportDirection.UPLINK,
        identityA,
        identityD.publicKey,
        uuid(12),
        tagA,
        routeD,
        ByteArray(141) { 'z'.code.toByte() },
      )
    )

    val bridge = activeBridge(BleToLoRaBridge(boundGatewayNodeId = 2002L))
    val crafted = assertNotNull(
      CrossTransportEnvelopeCodec.encode(
        CrossTransportEnvelope(
          CrossTransportDirection.UPLINK,
          uuid(13),
          tagA,
          routeD,
          hopTtl = 3,
          ciphertext = ByteArray(141 + CrossTransportLimits.AEAD_TAG_BYTES) { 7 },
        )
      )
    )
    assertEquals(CrossTransportBridgeLimits.MAX_BRIDGE_ENVELOPE_BYTES + 1, crafted.size)
    assertBleRejected(
      CrossTransportRejectReason.TEXT_TOO_LONG,
      bridge.processCabinBleUplink(crafted, "A-BLE", whitelist, 1_000L),
    )

    val maxEnvelope = assertNotNull(
      CrossTransportEnvelopeCodec.encode(
        CrossTransportEnvelope(
          CrossTransportDirection.UPLINK,
          uuid(14),
          tagA,
          routeD,
          hopTtl = 3,
          ciphertext = ByteArray(175 + CrossTransportLimits.AEAD_TAG_BYTES) { 7 },
        )
      )
    )
    assertEquals(MeshtasticLimits.MAX_LORA_SINGLE_PACKET_BYTES, maxEnvelope.size)
  }

  @Test
  fun mediaDirectionGatesAndDedupPreventBleLoraLoops() {
    val identityA = MeshtasticLocalIdentity.generate()
    val identityD = MeshtasticLocalIdentity.generate()
    val tagA = CrossTransportAddressing.aEphemeralTagForPublicKey(identityA.publicKey)
    val routeA = CrossTransportAddressing.targetRouteHash(identityA.publicKey)
    val routeD = CrossTransportAddressing.targetRouteHash(identityD.publicKey)

    val bridge = activeBridge(BleToLoRaBridge(boundGatewayNodeId = 2002L))
    val gateway = activeGateway(SmpGatewayBridge())

    assertBleRejected(
      CrossTransportRejectReason.WRONG_DIRECTION,
      bridge.processCabinBleUplink(
        downlinkRaw(identityD, identityA, uuid(20), tagA, routeA, "wrong way from ble"),
        "A-BLE",
        whitelist,
        1_000L,
      ),
    )
    assertBleRejected(
      CrossTransportRejectReason.WRONG_DIRECTION,
      bridge.processCabinBleUplink(
        assertNotNull(CrossTransportEnvelopeCodec.encodeControl(CrossTransportDirection.HOP_ACK, uuid(21), tagA, routeD)),
        "A-BLE",
        whitelist,
        1_001L,
      ),
    )
    assertBleRejected(
      CrossTransportRejectReason.WRONG_DIRECTION,
      bridge.processLoraDownlink(
        uplinkRaw(identityA, identityD, uuid(22), tagA, routeD, "wrong way from lora"),
        2002L,
        whitelist,
        1_002L,
      ),
    )
    assertBleRejected(
      CrossTransportRejectReason.WRONG_DIRECTION,
      bridge.processLoraDownlink(
        assertNotNull(CrossTransportEnvelopeCodec.encodePresenceBeacon(uuid(23), tagA, routeA)),
        2002L,
        whitelist,
        1_003L,
      ),
    )

    assertGatewayRejected(
      CrossTransportRejectReason.WRONG_DIRECTION,
      gateway.processLoraUplink(
        downlinkRaw(identityD, identityA, uuid(24), tagA, routeA, "wrong way from lora"),
        2002L,
        whitelist,
        1_004L,
      ),
    )
    assertGatewayRejected(
      CrossTransportRejectReason.WRONG_DIRECTION,
      gateway.processLoraUplink(
        assertNotNull(CrossTransportEnvelopeCodec.encodeControl(CrossTransportDirection.HOP_ACK, uuid(25), tagA, routeD)),
        2002L,
        whitelist,
        1_005L,
      ),
    )
    assertGatewayRejected(
      CrossTransportRejectReason.WRONG_DIRECTION,
      gateway.processSmpDownlink(
        uplinkRaw(identityA, identityD, uuid(26), tagA, routeD, "wrong way from smp"),
        whitelist,
        1_006L,
        7001L,
      ),
    )

    val dedup = CrossTransportDedupStore(maxEntries = 4, ttlMs = 1_000L)
    assertEquals(
      CrossTransportDedupStore.Result.NEW,
      dedup.checkAndRecord("aa", CrossTransportDirection.UPLINK, 0L),
    )
    assertEquals(
      CrossTransportDedupStore.Result.DUPLICATE,
      dedup.checkAndRecord("aa", CrossTransportDirection.UPLINK, 1L),
    )
    assertEquals(
      CrossTransportDedupStore.Result.LOOP,
      dedup.checkAndRecord("aa", CrossTransportDirection.DOWNLINK, 2L),
    )
    assertEquals(
      CrossTransportDedupStore.Result.NEW,
      dedup.checkAndRecord("aa", CrossTransportDirection.HOP_ACK, 3L),
    )
    assertEquals(
      CrossTransportDedupStore.Result.NEW,
      dedup.checkAndRecord("aa", CrossTransportDirection.DELIVERED_ACK, 4L),
    )
    assertEquals(
      CrossTransportDedupStore.Result.NEW,
      dedup.checkAndRecord("bb", CrossTransportDirection.DOWNLINK, 5L),
    )
    assertEquals(
      CrossTransportDedupStore.Result.NEW,
      dedup.checkAndRecord("cc", CrossTransportDirection.UPLINK, 6L),
    )
    assertEquals(
      CrossTransportDedupStore.Result.NEW,
      dedup.checkAndRecord("dd", CrossTransportDirection.UPLINK, 7L),
    )
    assertEquals(4, dedup.size(8L))
    assertFalse(dedup.contains("aa", CrossTransportDirection.UPLINK, 8L))
    assertEquals(
      CrossTransportDedupStore.Result.NEW,
      dedup.checkAndRecord("ee", CrossTransportDirection.UPLINK, 1_006L),
    )
    assertTrue(dedup.contains("ee", CrossTransportDirection.UPLINK, 1_007L))
    assertFalse(dedup.contains("ee", CrossTransportDirection.UPLINK, 2_006L))
  }

  @Test
  fun routeTablesPersistAcrossRestartAndExpireAfter24Hours() {
    val storage = InMemoryCrossTransportRouteStorage()
    val t0 = 5_000_000L
    val tagA = CrossTransportAddressing.aEphemeralTagForPublicKey(MeshtasticLocalIdentity.generate().publicKey)
    val tagHex = MeshtasticBytes.bytesToHex(tagA)
    val routeA = ByteArray(16) { (0x20 + it).toByte() }
    val routeAHex = MeshtasticBytes.bytesToHex(routeA)

    val ble1 = BleBridgeRouteTable(storage, nowMillis = { t0 })
    assertTrue(ble1.record(tagA, "A-BLE-IDENTITY", "msg-uuid-1", t0))
    val bleReloaded = BleBridgeRouteTable(storage, nowMillis = { t0 + 10_000L })
    assertEquals("A-BLE-IDENTITY", bleReloaded.lookupByTag(tagHex, t0 + 10_000L))
    assertEquals("A-BLE-IDENTITY", bleReloaded.lookup(tagA, "msg-uuid-1", t0 + 10_000L))
    assertEquals("A-BLE-IDENTITY", bleReloaded.lookupByTag(tagHex, t0 + CrossTransportLimits.ROUTE_TTL_MS - 1))
    assertNull(bleReloaded.lookupByTag(tagHex, t0 + CrossTransportLimits.ROUTE_TTL_MS))
    assertEquals(0, bleReloaded.size(t0 + CrossTransportLimits.ROUTE_TTL_MS))

    val smp1 = SmpGatewayRouteTable(storage, nowMillis = { t0 })
    assertTrue(smp1.record(tagA, 2002L, routeAHex, "beacon-1", t0, replaceReturnRoute = true))
    val smpReloaded = SmpGatewayRouteTable(storage, nowMillis = { t0 + 20_000L })
    val loaded = assertNotNull(smpReloaded.lookup(tagHex, t0 + 20_000L))
    assertEquals(2002L, loaded.gatewayNodeId)
    assertEquals(routeAHex, loaded.returnRouteHashHex)
    assertEquals(routeAHex, assertNotNull(smpReloaded.entryForRouteHash(routeAHex, t0 + 20_000L)).returnRouteHashHex)

    assertTrue(smpReloaded.record(tagA, 2002L, "ffffffffffffffffffffffffffffffff", "uplink-1", t0 + 30_000L, replaceReturnRoute = false))
    val refreshed = assertNotNull(smpReloaded.lookup(tagHex, t0 + 30_000L))
    assertEquals(routeAHex, refreshed.returnRouteHashHex)
    assertEquals(t0 + 30_000L, refreshed.refreshedAtMs)
    assertEquals("uplink-1", refreshed.lastMsgUuidHex)
    assertNull(smpReloaded.lookup(tagHex, t0 + 30_000L + CrossTransportLimits.ROUTE_TTL_MS))
  }

  @Test
  fun bleBridgeRequiresAllActivationGatesWhitelistAndRateLimit() {
    val bridge = BleToLoRaBridge(boundGatewayNodeId = 2002L)
    val identityA = MeshtasticLocalIdentity.generate()
    val identityD = MeshtasticLocalIdentity.generate()
    val tagA = CrossTransportAddressing.aEphemeralTagForPublicKey(identityA.publicKey)
    val routeD = CrossTransportAddressing.targetRouteHash(identityD.publicKey)
    val raw = uplinkRaw(identityA, identityD, uuid(40), tagA, routeD, "gates")

    assertBleRejected(CrossTransportRejectReason.DISABLED, bridge.processCabinBleUplink(raw, "A-BLE", whitelist, 1_000L))

    bridge.updateState(enabled = true, radioConnected = true, internetOnline = false, cabinBleAvailable = true, batteryPercent = 19)
    assertTrue(bridge.snapshot().lowBatteryPaused)
    assertFalse(bridge.snapshot().active)
    assertBleRejected(CrossTransportRejectReason.LOW_BATTERY, bridge.processCabinBleUplink(raw, "A-BLE", whitelist, 1_001L))

    bridge.updateState(enabled = true, radioConnected = true, internetOnline = true, cabinBleAvailable = true, batteryPercent = 80)
    assertFalse(bridge.snapshot().active)
    assertBleRejected(CrossTransportRejectReason.NOT_ACTIVE, bridge.processCabinBleUplink(raw, "A-BLE", whitelist, 1_002L))

    bridge.updateState(enabled = true, radioConnected = true, internetOnline = false, cabinBleAvailable = false, batteryPercent = 80)
    assertBleRejected(CrossTransportRejectReason.NOT_ACTIVE, bridge.processCabinBleUplink(raw, "A-BLE", whitelist, 1_003L))

    bridge.updateState(enabled = true, radioConnected = false, internetOnline = false, cabinBleAvailable = true, batteryPercent = 80)
    assertBleRejected(CrossTransportRejectReason.NOT_ACTIVE, bridge.processCabinBleUplink(raw, "A-BLE", whitelist, 1_004L))

    bridge.updateState(enabled = true, radioConnected = true, internetOnline = false, cabinBleAvailable = true, batteryPercent = 20)
    assertFalse(bridge.snapshot().lowBatteryPaused)
    assertTrue(bridge.snapshot().active)
    assertBleRejected(
      CrossTransportRejectReason.UNAUTHORIZED_SOURCE,
      bridge.processCabinBleUplink(raw, "stranger-ble", whitelist, 1_005L),
    )
    assertBleRejected(
      CrossTransportRejectReason.UNAUTHORIZED_SOURCE,
      bridge.processCabinBleUplink(raw, "stranger-ble", CrossTransportWhitelist(), 1_006L),
    )

    for (i in 1..6) {
      val decision = bridge.processCabinBleUplink(
        uplinkRaw(identityA, identityD, uuid(50 + i), tagA, routeD, "rate $i"),
        "A-BLE",
        whitelist,
        10_000L + i,
      )
      assertIs<BleToLoRaDecision.ForwardedUplink>(decision)
    }
    assertEquals(6, bridge.snapshot().uplinkCount)
    assertBleRejected(
      CrossTransportRejectReason.RATE_LIMITED,
      bridge.processCabinBleUplink(
        uplinkRaw(identityA, identityD, uuid(57), tagA, routeD, "rate 7"),
        "A-BLE",
        whitelist,
        10_100L,
      ),
    )
    assertEquals(6, bridge.snapshot().uplinkCount)
    assertEquals(1, bridge.snapshot().rateLimitedCount)
    val acceptedAfterWindow = assertIs<BleToLoRaDecision.ForwardedUplink>(
      bridge.processCabinBleUplink(
        uplinkRaw(identityA, identityD, uuid(57), tagA, routeD, "rate 7"),
        "A-BLE",
        whitelist,
        70_100L,
      )
    )
    assertEquals(2, acceptedAfterWindow.envelope.hopTtl)
    assertEquals(2002L, acceptedAfterWindow.targetGatewayNodeId)
    assertBleRejected(
      CrossTransportRejectReason.DUPLICATE,
      bridge.processCabinBleUplink(
        uplinkRaw(identityA, identityD, uuid(57), tagA, routeD, "rate 7"),
        "A-BLE",
        whitelist,
        70_101L,
      ),
    )
    assertEquals(7, bridge.snapshot().uplinkCount)

    bridge.updateState(enabled = true, radioConnected = true, internetOnline = false, cabinBleAvailable = true, batteryPercent = null)
    assertTrue(bridge.snapshot().active)
    bridge.updateState(enabled = false, radioConnected = true, internetOnline = false, cabinBleAvailable = true, batteryPercent = 80)
    assertBleRejected(CrossTransportRejectReason.DISABLED, bridge.processCabinBleUplink(raw, "A-BLE", whitelist, 80_000L))
  }

  @Test
  fun bleBridgeDirectsToBoundGatewayOrBroadcastsGatewayGroup() {
    val identityA = MeshtasticLocalIdentity.generate()
    val identityD = MeshtasticLocalIdentity.generate()
    val tagA = CrossTransportAddressing.aEphemeralTagForPublicKey(identityA.publicKey)
    val routeD = CrossTransportAddressing.targetRouteHash(identityD.publicKey)

    val bound = activeBridge(BleToLoRaBridge(boundGatewayNodeId = 2002L))
    val directed = assertIs<BleToLoRaDecision.ForwardedUplink>(
      bound.processCabinBleUplink(uplinkRaw(identityA, identityD, uuid(60), tagA, routeD, "direct"), "A-BLE", whitelist, 1_000L)
    )
    assertEquals(2002L, directed.targetGatewayNodeId)

    val groupBroadcast = activeBridge(BleToLoRaBridge())
    val broadcast = assertIs<BleToLoRaDecision.ForwardedUplink>(
      groupBroadcast.processCabinBleUplink(
        uplinkRaw(identityA, identityD, uuid(61), tagA, routeD, "broadcast"),
        "A-BLE",
        whitelist.copy(allowedGatewayNodeIds = setOf(2002L, 2003L)),
        1_000L,
      )
    )
    assertEquals(CrossTransportBridgeLimits.BROADCAST_NODE_ID, broadcast.targetGatewayNodeId)

    val single = assertIs<BleToLoRaDecision.ForwardedUplink>(
      groupBroadcast.processCabinBleUplink(
        uplinkRaw(identityA, identityD, uuid(62), tagA, routeD, "single"),
        "A-BLE",
        whitelist,
        1_000L,
      )
    )
    assertEquals(2002L, single.targetGatewayNodeId)
  }

  @Test
  fun smpGatewayGatesWhitelistRoutesAndBeaconRegistration() {
    val identityA = MeshtasticLocalIdentity.generate()
    val identityD = MeshtasticLocalIdentity.generate()
    val tagA = CrossTransportAddressing.aEphemeralTagForPublicKey(identityA.publicKey)
    val routeA = CrossTransportAddressing.targetRouteHash(identityA.publicKey)
    val routeD = CrossTransportAddressing.targetRouteHash(identityD.publicKey)

    val gateway = SmpGatewayBridge()
    val beaconRaw = assertNotNull(CrossTransportEnvelopeCodec.encodePresenceBeacon(uuid(70), tagA, routeA))
    val uplink = uplinkRaw(identityA, identityD, uuid(71), tagA, routeD, "gateway")
    assertGatewayRejected(CrossTransportRejectReason.DISABLED, gateway.processLoraUplink(uplink, 2002L, whitelist, 1_000L))

    gateway.updateState(enabled = true, radioConnected = true, internetOnline = true, batteryPercent = 19)
    assertTrue(gateway.snapshot().lowBatteryPaused)
    assertGatewayRejected(CrossTransportRejectReason.LOW_BATTERY, gateway.processLoraUplink(beaconRaw, 2002L, whitelist, 1_001L))

    gateway.updateState(enabled = true, radioConnected = true, internetOnline = false, batteryPercent = 80)
    assertGatewayRejected(CrossTransportRejectReason.NOT_ACTIVE, gateway.processLoraUplink(beaconRaw, 2002L, whitelist, 1_002L))

    gateway.updateState(enabled = true, radioConnected = false, internetOnline = true, batteryPercent = 80)
    assertGatewayRejected(CrossTransportRejectReason.NOT_ACTIVE, gateway.processLoraUplink(beaconRaw, 2002L, whitelist, 1_003L))

    gateway.updateState(enabled = true, radioConnected = true, internetOnline = true, batteryPercent = 80)
    assertGatewayRejected(
      CrossTransportRejectReason.UNAUTHORIZED_SOURCE,
      gateway.processLoraUplink(beaconRaw, 9999L, whitelist, 1_004L),
    )
    val registered = assertIs<SmpGatewayDecision.RegisteredBeacon>(
      gateway.processLoraUplink(beaconRaw, 2002L, whitelist, 1_005L)
    )
    assertEquals(2002L, registered.gatewayNodeId)
    assertEquals(MeshtasticBytes.bytesToHex(routeA), registered.returnRouteHashHex)
    assertNotNull(gateway.routeTable.lookup(MeshtasticBytes.bytesToHex(tagA), 1_005L))
    assertGatewayRejected(
      CrossTransportRejectReason.DUPLICATE,
      gateway.processLoraUplink(beaconRaw, 2002L, whitelist, 1_006L),
    )

    val accepted = assertIs<SmpGatewayDecision.ForwardUplinkToSmp>(
      gateway.processLoraUplink(uplink, 2002L, whitelist, 1_007L)
    )
    assertEquals(2, accepted.envelope.hopTtl)
    assertEquals(MeshtasticBytes.bytesToHex(routeD), accepted.targetRouteHashHex)
    assertEquals(2002L, accepted.sourceGatewayNodeId)
    val hopAck = assertNotNull(accepted.hopAckEnvelope)
    assertEquals(CrossTransportDirection.HOP_ACK, hopAck.direction)
    assertEquals(CrossTransportLimits.HOP_TTL_DEFAULT, hopAck.hopTtl)
    assertTrue(hopAck.msgUuid.contentEquals(uuid(71)))
    assertNotNull(accepted.hopAckRawEnvelope)
    assertGatewayRejected(
      CrossTransportRejectReason.DUPLICATE,
      gateway.processLoraUplink(uplink, 2002L, whitelist, 1_008L),
    )

    assertGatewayRejected(
      CrossTransportRejectReason.UNAUTHORIZED_SOURCE,
      gateway.processSmpDownlink(
        downlinkRaw(identityD, identityA, uuid(72), tagA, routeA, "no whitelist"),
        whitelist,
        1_009L,
        null,
      ),
    )
    assertGatewayRejected(
      CrossTransportRejectReason.ROUTE_NOT_FOUND,
      gateway.processSmpDownlink(
        downlinkRaw(identityD, identityA, uuid(73), ByteArray(8) { 9 }, routeA, "unknown tag"),
        whitelist,
        1_010L,
        7001L,
      ),
    )
  }

  @Test
  fun fourNodeUplinkReachesRemotePeerAndAckReturns() {
    val identityA = MeshtasticLocalIdentity.generate()
    val identityD = MeshtasticLocalIdentity.generate()
    val relayBIdentity = MeshtasticLocalIdentity.generate()
    val relayCIdentity = MeshtasticLocalIdentity.generate()
    val tagA = CrossTransportAddressing.aEphemeralTagForPublicKey(identityA.publicKey)
    val routeA = CrossTransportAddressing.targetRouteHash(identityA.publicKey)
    val routeD = CrossTransportAddressing.targetRouteHash(identityD.publicKey)
    val tagAHex = MeshtasticBytes.bytesToHex(tagA)
    val routeAHex = MeshtasticBytes.bytesToHex(routeA)
    val routeDHex = MeshtasticBytes.bytesToHex(routeD)

    val bridge = activeBridge(BleToLoRaBridge(BleBridgeRouteTable(), boundGatewayNodeId = 2002L))
    val gateway = activeGateway(SmpGatewayBridge())

    val msgUuid = uuid(80)
    val raw = uplinkRaw(identityA, identityD, msgUuid, tagA, routeD, "four node uplink")
    val fromBridge = assertIs<BleToLoRaDecision.ForwardedUplink>(
      bridge.processCabinBleUplink(raw, "a-ble", whitelist, 1_000L)
    )
    assertEquals(2, fromBridge.envelope.hopTtl)
    assertEquals(2002L, fromBridge.targetGatewayNodeId)
    assertEquals("a-ble", bridge.routeTable.lookupByTag(tagAHex, 1_000L))

    val toSmp = assertIs<SmpGatewayDecision.ForwardUplinkToSmp>(
      gateway.processLoraUplink(fromBridge.rawEnvelope, 2002L, whitelist, 1_001L)
    )
    assertEquals(1, toSmp.envelope.hopTtl)
    assertEquals(routeDHex, toSmp.targetRouteHashHex)
    val routeEntry = assertNotNull(gateway.routeTable.lookup(tagAHex, 1_001L))
    assertEquals(2002L, routeEntry.gatewayNodeId)
    assertFalse(routeEntry.returnRouteHashHex.isBlank())

    val receivedByD = assertNotNull(CrossTransportEnvelopeCodec.decode(toSmp.rawEnvelope))
    assertEquals(1, receivedByD.hopTtl)
    assertEquals("four node uplink", CrossTransportEnvelopeCodec.openText(identityD, identityA.publicKey, receivedByD))
    assertNull(CrossTransportEnvelopeCodec.openData(relayBIdentity, identityA.publicKey, receivedByD))
    assertNull(CrossTransportEnvelopeCodec.openData(relayCIdentity, identityA.publicKey, receivedByD))

    val hopAckRaw = assertNotNull(toSmp.hopAckRawEnvelope)
    val hopAckAtBridge = assertIs<BleToLoRaDecision.ReturnedRelayAck>(
      bridge.processLoraDownlink(hopAckRaw, 2002L, whitelist, 1_002L)
    )
    assertEquals(CrossTransportReceiptStage.LORA_RELAYED, hopAckAtBridge.stage)
    assertEquals("a-ble", hopAckAtBridge.aCabinBleIdentity)
    assertEquals(2, hopAckAtBridge.envelope.hopTtl)
    assertEquals(CrossTransportDirection.HOP_ACK, hopAckAtBridge.envelope.direction)
    assertTrue(hopAckAtBridge.envelope.msgUuid.contentEquals(msgUuid))
    assertBleRejected(
      CrossTransportRejectReason.DUPLICATE,
      bridge.processLoraDownlink(hopAckRaw, 2002L, whitelist, 1_003L),
    )

    val deliveredAckRaw = assertNotNull(
      CrossTransportEnvelopeCodec.encodeControl(CrossTransportDirection.DELIVERED_ACK, msgUuid, tagA, routeD)
    )
    val deliveredAckAtBridge = assertIs<BleToLoRaDecision.ForwardedDeliveredAck>(
      bridge.processCabinBleUplink(deliveredAckRaw, "a-ble", whitelist, 1_004L)
    )
    assertEquals(2002L, deliveredAckAtBridge.targetGatewayNodeId)
    val deliveredAckAtSmp = assertIs<SmpGatewayDecision.ForwardDeliveredAckToSmp>(
      gateway.processLoraUplink(deliveredAckAtBridge.rawEnvelope, 2002L, whitelist, 1_005L)
    )
    assertEquals(routeDHex, deliveredAckAtSmp.targetRouteHashHex)
    assertEquals(1, deliveredAckAtSmp.envelope.hopTtl)
    assertTrue(deliveredAckAtSmp.envelope.msgUuid.contentEquals(msgUuid))
    assertEquals(CrossTransportDirection.DELIVERED_ACK, deliveredAckAtSmp.envelope.direction)
    assertTrue(routeAHex.isNotEmpty())
  }

  @Test
  fun fourNodeDownlinkReplyReturnsToAOverCabinBle() {
    val identityA = MeshtasticLocalIdentity.generate()
    val identityD = MeshtasticLocalIdentity.generate()
    val tagA = CrossTransportAddressing.aEphemeralTagForPublicKey(identityA.publicKey)
    val routeA = CrossTransportAddressing.targetRouteHash(identityA.publicKey)
    val routeD = CrossTransportAddressing.targetRouteHash(identityD.publicKey)
    val routeDHex = MeshtasticBytes.bytesToHex(routeD)

    val bridge = activeBridge(BleToLoRaBridge(boundGatewayNodeId = 2002L))
    val gateway = activeGateway(SmpGatewayBridge())
    val uplink = assertIs<BleToLoRaDecision.ForwardedUplink>(
      bridge.processCabinBleUplink(uplinkRaw(identityA, identityD, uuid(90), tagA, routeD, "question"), "a-ble", whitelist, 1_000L)
    )
    assertIs<SmpGatewayDecision.ForwardUplinkToSmp>(gateway.processLoraUplink(uplink.rawEnvelope, 2002L, whitelist, 1_001L))

    val replyUuid = uuid(91)
    val rawReply = downlinkRaw(identityD, identityA, replyUuid, tagA, routeA, "reply via downlink")
    val fromSmp = assertIs<SmpGatewayDecision.ForwardDownlinkToLora>(
      gateway.processSmpDownlink(rawReply, whitelist, 1_100L, 7001L)
    )
    assertEquals(2002L, fromSmp.targetGatewayNodeId)
    assertEquals(2, fromSmp.envelope.hopTtl)
    assertNull(fromSmp.stage)

    val toA = assertIs<BleToLoRaDecision.DeliveredDownlink>(
      bridge.processLoraDownlink(fromSmp.rawEnvelope, 2002L, whitelist, 1_101L)
    )
    assertEquals("a-ble", toA.aCabinBleIdentity)
    assertEquals(1, toA.envelope.hopTtl)
    val decodedAtA = assertNotNull(CrossTransportEnvelopeCodec.decode(toA.rawEnvelope))
    assertEquals("reply via downlink", CrossTransportEnvelopeCodec.openText(identityA, identityD.publicKey, decodedAtA))

    val ackRaw = assertNotNull(
      CrossTransportEnvelopeCodec.encodeControl(CrossTransportDirection.DELIVERED_ACK, replyUuid, tagA, routeD)
    )
    val ackAtBridge = assertIs<BleToLoRaDecision.ForwardedDeliveredAck>(
      bridge.processCabinBleUplink(ackRaw, "a-ble", whitelist, 1_200L)
    )
    val ackAtGateway = assertIs<SmpGatewayDecision.ForwardDeliveredAckToSmp>(
      gateway.processLoraUplink(ackAtBridge.rawEnvelope, 2002L, whitelist, 1_201L)
    )
    assertEquals(routeDHex, ackAtGateway.targetRouteHashHex)
    assertTrue(ackAtGateway.envelope.msgUuid.contentEquals(replyUuid))
  }

  @Test
  fun fourNodeTtlExhaustionAndBounceLoopAreRejected() {
    val identityA = MeshtasticLocalIdentity.generate()
    val identityD = MeshtasticLocalIdentity.generate()
    val tagA = CrossTransportAddressing.aEphemeralTagForPublicKey(identityA.publicKey)
    val routeA = CrossTransportAddressing.targetRouteHash(identityA.publicKey)
    val routeD = CrossTransportAddressing.targetRouteHash(identityD.publicKey)

    val bridge = activeBridge(BleToLoRaBridge(boundGatewayNodeId = 2002L))
    val gateway = activeGateway(SmpGatewayBridge())

    assertBleRejected(
      CrossTransportRejectReason.TTL_EXPIRED,
      bridge.processCabinBleUplink(uplinkRaw(identityA, identityD, uuid(100), tagA, routeD, "ttl1", ttl = 1), "a-ble", whitelist, 1_000L),
    )
    val ttl2 = assertIs<BleToLoRaDecision.ForwardedUplink>(
      bridge.processCabinBleUplink(uplinkRaw(identityA, identityD, uuid(101), tagA, routeD, "ttl2", ttl = 2), "a-ble", whitelist, 1_001L)
    )
    assertEquals(1, ttl2.envelope.hopTtl)
    assertGatewayRejected(
      CrossTransportRejectReason.TTL_EXPIRED,
      gateway.processLoraUplink(ttl2.rawEnvelope, 2002L, whitelist, 1_002L),
    )

    val bounceUuid = uuid(102)
    val accepted = assertIs<BleToLoRaDecision.ForwardedUplink>(
      bridge.processCabinBleUplink(uplinkRaw(identityA, identityD, bounceUuid, tagA, routeD, "bounce"), "a-ble", whitelist, 2_000L)
    )
    assertIs<SmpGatewayDecision.ForwardUplinkToSmp>(gateway.processLoraUplink(accepted.rawEnvelope, 2002L, whitelist, 2_001L))

    val bouncedDownlink = downlinkRaw(identityD, identityA, bounceUuid, tagA, routeA, "bounced")
    val gatewayBounce = gateway.processSmpDownlink(bouncedDownlink, whitelist, 2_002L, 7001L)
    assertGatewayRejected(CrossTransportRejectReason.LOOP_DETECTED, gatewayBounce)
    val bridgeBounce = assertIs<SmpGatewayDecision.ForwardDownlinkToLora>(
      gateway.processSmpDownlink(downlinkRaw(identityD, identityA, uuid(103), tagA, routeA, "fresh"), whitelist, 2_003L, 7001L)
    ).let { bridge.processLoraDownlink(it.rawEnvelope, 2002L, whitelist, 2_004L) }
    assertIs<BleToLoRaDecision.DeliveredDownlink>(bridgeBounce)

    bridge.processCabinBleUplink(uplinkRaw(identityA, identityD, bounceUuid, tagA, routeD, "bounce"), "a-ble", whitelist, 2_100L)
    val bouncedFromLora = bridge.processLoraDownlink(bouncedDownlink, 2002L, whitelist, 2_101L)
    assertBleRejected(CrossTransportRejectReason.LOOP_DETECTED, bouncedFromLora)
  }

  @Test
  fun multiNodeDuplicateForwardingIsDeduplicatedByMsgUuid() {
    val identityA = MeshtasticLocalIdentity.generate()
    val identityD = MeshtasticLocalIdentity.generate()
    val tagA = CrossTransportAddressing.aEphemeralTagForPublicKey(identityA.publicKey)
    val routeD = CrossTransportAddressing.targetRouteHash(identityD.publicKey)

    val bridgeOne = activeBridge(BleToLoRaBridge(boundGatewayNodeId = 2002L))
    val bridgeTwo = activeBridge(BleToLoRaBridge(boundGatewayNodeId = 2002L))
    val gateway = activeGateway(SmpGatewayBridge())

    val msgUuid = uuid(110)
    val raw = uplinkRaw(identityA, identityD, msgUuid, tagA, routeD, "dedup me")
    val first = assertIs<BleToLoRaDecision.ForwardedUplink>(
      bridgeOne.processCabinBleUplink(raw, "a-ble", whitelist, 1_000L)
    )
    assertBleRejected(
      CrossTransportRejectReason.DUPLICATE,
      bridgeOne.processCabinBleUplink(raw, "a-ble", whitelist, 1_001L),
    )
    assertEquals(1, bridgeOne.snapshot().uplinkCount)
    assertEquals(1, bridgeOne.snapshot().duplicateCount)

    val secondBridgeForward = assertIs<BleToLoRaDecision.ForwardedUplink>(
      bridgeTwo.processCabinBleUplink(raw, "a-ble", whitelist, 1_002L)
    )
    val firstAtGateway = assertIs<SmpGatewayDecision.ForwardUplinkToSmp>(
      gateway.processLoraUplink(first.rawEnvelope, 2002L, whitelist, 1_003L)
    )
    assertEquals(1, firstAtGateway.envelope.hopTtl)
    assertGatewayRejected(
      CrossTransportRejectReason.DUPLICATE,
      gateway.processLoraUplink(secondBridgeForward.rawEnvelope, 2002L, whitelist, 1_004L),
    )
    assertEquals(1, gateway.snapshot().uplinkCount)
    assertEquals(1, gateway.snapshot().duplicateCount)

    val headerRaw = assertNotNull(
      CrossTransportEnvelopeCodec.encodeControl(CrossTransportDirection.PRESENCE_BEACON, uuid(111), tagA, routeD)
    )
    assertIs<BleToLoRaDecision.ForwardedBeacon>(bridgeOne.processCabinBleUplink(headerRaw, "a-ble", whitelist, 1_100L))
    assertBleRejected(
      CrossTransportRejectReason.DUPLICATE,
      bridgeOne.processCabinBleUplink(headerRaw, "a-ble", whitelist, 1_101L),
    )
  }

  @Test
  fun proactiveDownlinkWithNoPriorUplinkRegistersRoutesAndAcksBackToD() = runBlocking {
    val identityA = MeshtasticLocalIdentity.generate()
    val identityD = MeshtasticLocalIdentity.generate()
    val tagA = CrossTransportAddressing.aEphemeralTagForPublicKey(identityA.publicKey)
    val routeA = CrossTransportAddressing.targetRouteHash(identityA.publicKey)
    val routeD = CrossTransportAddressing.targetRouteHash(identityD.publicKey)
    val tagAHex = MeshtasticBytes.bytesToHex(tagA)
    val routeAHex = MeshtasticBytes.bytesToHex(routeA)
    val routeDHex = MeshtasticBytes.bytesToHex(routeD)

    val bridge = activeBridge(BleToLoRaBridge(BleBridgeRouteTable(), boundGatewayNodeId = 2002L))
    val gateway = activeGateway(SmpGatewayBridge())
    val source = InMemoryCrossTransportSmpDownlinkSource()

    val scheduler = PresenceBeaconScheduler()
    val beaconUuid = uuid(120)
    assertTrue(scheduler.canSend(10_000L))
    val beaconRaw = assertNotNull(CrossTransportEnvelopeCodec.encodePresenceBeacon(beaconUuid, tagA, routeA))
    assertTrue(beaconRaw.size <= CrossTransportLimits.HEADER_BYTES)
    val beaconEnvelope = assertNotNull(CrossTransportEnvelopeCodec.decode(beaconRaw))
    assertEquals(CrossTransportDirection.PRESENCE_BEACON, beaconEnvelope.direction)
    assertTrue(beaconEnvelope.ciphertext.isEmpty())
    assertTrue(beaconUuid.contentEquals(beaconEnvelope.msgUuid))
    assertTrue(tagA.contentEquals(beaconEnvelope.aEphemeralTag))

    val fromBridge = assertIs<BleToLoRaDecision.ForwardedBeacon>(
      bridge.processCabinBleUplink(beaconRaw, "a-ble", whitelist, 10_000L)
    )
    assertEquals(2002L, fromBridge.targetGatewayNodeId)
    assertEquals(2, fromBridge.envelope.hopTtl)
    assertEquals("a-ble", bridge.routeTable.lookupByTag(tagAHex, 10_000L))
    val registered = assertIs<SmpGatewayDecision.RegisteredBeacon>(
      gateway.processLoraUplink(fromBridge.rawEnvelope, 2002L, whitelist, 10_001L)
    )
    assertEquals(2002L, registered.gatewayNodeId)
    assertEquals(routeAHex, registered.returnRouteHashHex)
    val routeEntry = assertNotNull(gateway.routeTable.lookup(tagAHex, 10_001L))
    assertEquals(2002L, routeEntry.gatewayNodeId)
    assertEquals(routeAHex, routeEntry.returnRouteHashHex)
    scheduler.markSent(10_000L)
    assertFalse(scheduler.canSend(10_000L + CrossTransportLimits.PRESENCE_BEACON_INTERVAL_MS - 1))
    assertTrue(scheduler.canSend(10_000L + CrossTransportLimits.PRESENCE_BEACON_INTERVAL_MS))

    val downlinkUuid = uuid(121)
    val rawDownlink = downlinkRaw(identityD, identityA, downlinkUuid, tagA, routeA, "proactive hello")
    source.enqueue(
      CrossTransportSmpDownlinkItem(
        targetRouteHashHex = routeAHex,
        rawEnvelope = rawDownlink,
        senderContactId = 7001L,
      )
    )
    assertEquals(1, source.pendingCount())
    val polled = gateway.pollSmpDownlink(source, whitelist, 20_000L)
    assertEquals(1, polled.size)
    val toBridge = assertIs<SmpGatewayDecision.ForwardDownlinkToLora>(polled.single())
    assertEquals(2002L, toBridge.targetGatewayNodeId)
    assertEquals(2, toBridge.envelope.hopTtl)
    assertEquals(0, source.pendingCount())

    val deliveredToA = assertIs<BleToLoRaDecision.DeliveredDownlink>(
      bridge.processLoraDownlink(toBridge.rawEnvelope, 2002L, whitelist, 20_001L)
    )
    assertEquals("a-ble", deliveredToA.aCabinBleIdentity)
    assertEquals(1, deliveredToA.envelope.hopTtl)
    val openedAtA = assertNotNull(CrossTransportEnvelopeCodec.decode(deliveredToA.rawEnvelope))
    assertEquals(
      "proactive hello",
      CrossTransportEnvelopeCodec.openText(identityA, identityD.publicKey, openedAtA),
    )

    val ackRaw = assertNotNull(
      CrossTransportEnvelopeCodec.encodeControl(CrossTransportDirection.DELIVERED_ACK, downlinkUuid, tagA, routeD)
    )
    val ackFromA = assertIs<BleToLoRaDecision.ForwardedDeliveredAck>(
      bridge.processCabinBleUplink(ackRaw, "a-ble", whitelist, 20_100L)
    )
    assertEquals(2002L, ackFromA.targetGatewayNodeId)
    val ackToD = assertIs<SmpGatewayDecision.ForwardDeliveredAckToSmp>(
      gateway.processLoraUplink(ackFromA.rawEnvelope, 2002L, whitelist, 20_101L)
    )
    assertEquals(routeDHex, ackToD.targetRouteHashHex)
    assertEquals(1, ackToD.envelope.hopTtl)
    assertEquals(CrossTransportDirection.DELIVERED_ACK, ackToD.envelope.direction)
    assertTrue(ackToD.envelope.msgUuid.contentEquals(downlinkUuid))

    val publicAckUuid = uuid(122)
    val publicAckRaw = assertNotNull(
      CrossTransportEnvelopeCodec.encodeControl(CrossTransportDirection.DELIVERED_ACK, publicAckUuid, tagA, routeA)
    )
    source.enqueue(
      CrossTransportSmpDownlinkItem(
        targetRouteHashHex = routeAHex,
        rawEnvelope = publicAckRaw,
        senderContactId = 7001L,
      )
    )
    val publicAckToBridge = assertIs<SmpGatewayDecision.ForwardDownlinkToLora>(
      gateway.pollSmpDownlink(source, whitelist, 20_200L).single()
    )
    assertEquals(CrossTransportReceiptStage.PUBLIC_DELIVERED, publicAckToBridge.stage)
    val publicAckAtA = assertIs<BleToLoRaDecision.ReturnedRelayAck>(
      bridge.processLoraDownlink(publicAckToBridge.rawEnvelope, 2002L, whitelist, 20_201L)
    )
    assertEquals(CrossTransportReceiptStage.PUBLIC_DELIVERED, publicAckAtA.stage)
    assertEquals("a-ble", publicAckAtA.aCabinBleIdentity)
    assertTrue(publicAckAtA.envelope.msgUuid.contentEquals(publicAckUuid))
  }
}
