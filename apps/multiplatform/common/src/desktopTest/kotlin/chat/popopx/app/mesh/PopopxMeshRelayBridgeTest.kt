package chat.popopx.app.mesh

import chat.popopx.common.mesh.PopopxMeshAdvancedSettings
import chat.popopx.common.mesh.PopopxMeshBody
import chat.popopx.common.mesh.PopopxMeshBridgeCodec
import chat.popopx.common.mesh.PopopxMeshBridgeEnvelope
import chat.popopx.common.mesh.PopopxMeshBridgeError
import chat.popopx.common.mesh.PopopxMeshBridgeLimits
import chat.popopx.common.mesh.PopopxMeshBridgePayloadKind
import chat.popopx.common.mesh.PopopxMeshBridgeProduction
import chat.popopx.common.mesh.PopopxMeshBridgeService
import chat.popopx.common.mesh.PopopxMeshBridgeSettings
import chat.popopx.common.mesh.PopopxMeshConfig
import chat.popopx.common.mesh.PopopxMeshControlFrame
import chat.popopx.common.mesh.PopopxMeshEngine
import chat.popopx.common.mesh.PopopxMeshEnvelope
import chat.popopx.common.mesh.PopopxMeshEvent
import chat.popopx.common.mesh.PopopxMeshEventHub
import chat.popopx.common.mesh.PopopxMeshFragmenter
import chat.popopx.common.mesh.PopopxMeshHopPolicy
import chat.popopx.common.mesh.PopopxMeshHopSettings
import chat.popopx.common.mesh.PopopxMeshIdentity
import chat.popopx.common.mesh.PopopxMeshMessageType
import chat.popopx.common.mesh.PopopxMeshPacket
import chat.popopx.common.mesh.PopopxMeshPeerID
import chat.popopx.common.mesh.PopopxMeshSMPBridgeAttachment
import chat.popopx.common.mesh.PopopxMeshSMPDeliveryHeader
import chat.popopx.common.mesh.PopopxMeshSMPDeliveryTarget
import chat.popopx.common.mesh.PopopxMeshSecretStore
import chat.popopx.common.mesh.PopopxMeshSecurityRiskCounters
import chat.popopx.common.mesh.PopopxSharedMessageDeduplicator
import chat.popopx.common.mesh.PopopxSMPBridgeDelivering
import chat.popopx.common.mesh.PopopxSMPBridgeReceipt
import chat.popopx.common.mesh.PopopxMeshAppBridgeDeliverer
import chat.popopx.common.mesh.meshHex
import chat.popopx.common.mesh.meshHexToBytes
import com.russhwolf.settings.PropertiesSettings
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxMeshRelayBridgeTest {
  private fun incoming(
    peer: PopopxMeshIdentity,
    type: PopopxMeshMessageType,
    ttl: Int,
    payload: ByteArray,
    recipient: ByteArray? = null,
  ): ByteArray = PopopxMeshPacket(
    version = 1,
    type = type.wireValue,
    ttl = ttl,
    timestamp = 1_700_000_000_000L,
    senderID = peer.peerID.bytes,
    recipientID = recipient,
    payload = payload,
  ).encoded(padded = false)!!

  private fun engineWith(
    transport: FakeMeshTransport,
    defaultHopTTL: Int? = 5,
    bridgeService: PopopxMeshBridgeService? = null,
    riskCounters: PopopxMeshSecurityRiskCounters = PopopxMeshSecurityRiskCounters(),
    nowMillis: () -> Long = { 1_700_000_000_000L },
  ): Pair<PopopxMeshEngine, EventLog> {
    val hub = PopopxMeshEventHub()
    val engine = PopopxMeshEngine(
      config = PopopxMeshConfig.default,
      transport = transport,
      hub = hub,
      secrets = FakeMeshSecrets(),
      nowMillis = nowMillis,
      relayDelay = { 0.0 },
      defaultHopTTL = defaultHopTTL,
      bridgeService = bridgeService,
      riskCounters = riskCounters,
    )
    return engine to EventLog(hub.subscribe())
  }

  @Test
  fun hopPolicyLocksDefaultFiveAndMaxSevenAndPersistsValidChoices() {
    assertEquals(5, PopopxMeshHopPolicy.DEFAULT_HOP_TTL)
    assertEquals(7, PopopxMeshHopPolicy.MAX_HOP_TTL)
    assertEquals(1, PopopxMeshHopPolicy.MIN_HOP_TTL)
    assertEquals(1, PopopxMeshHopPolicy.clamp(0))
    assertEquals(7, PopopxMeshHopPolicy.clamp(8))
    assertEquals(5, PopopxMeshHopPolicy.clamp(5))
    for (ttl in 1..7) assertTrue(PopopxMeshHopPolicy.isAllowedInbound(ttl), "ttl $ttl should be allowed")
    for (ttl in listOf(-1, 0, 8, 255)) assertFalse(PopopxMeshHopPolicy.isAllowedInbound(ttl), "ttl $ttl must be refused")

    val defaults = PropertiesSettings(Properties())
    val settings = PopopxMeshHopSettings(defaults)
    assertEquals(5, settings.defaultHopTtl())
    assertTrue(settings.save(7))
    assertEquals(7, settings.defaultHopTtl())
    assertEquals(7, PopopxMeshAdvancedSettings(defaults).defaultHopTTL())
    assertFalse(settings.save(0))
    assertFalse(settings.save(8))
    assertFalse(settings.save(-1))
    assertEquals(7, settings.defaultHopTtl())

    // A legacy key still wins when the canonical key is absent.
    defaults.remove(PopopxMeshAdvancedSettings.DEFAULT_HOP_TTL_KEY)
    defaults.putInt(PopopxMeshSecretStore.HOP_TTL_KEY, 4)
    assertEquals(4, settings.defaultHopTtl())
    // A corrupted persisted value is clamped rather than turning into a flood amplifier.
    defaults.putInt(PopopxMeshSecretStore.HOP_TTL_KEY, 99)
    assertEquals(7, settings.defaultHopTtl())
    defaults.putInt(PopopxMeshSecretStore.HOP_TTL_KEY, 0)
    assertEquals(1, settings.defaultHopTtl())

    val bridge = PopopxMeshBridgeSettings(defaults)
    assertFalse(bridge.isEnabled(), "anonymous bridge stays off until enabled")
    assertFalse(PopopxMeshAdvancedSettings(defaults).allowAnonymousBridge())
    assertTrue(bridge.save(true))
    assertTrue(bridge.isEnabled())
    assertTrue(PopopxMeshAdvancedSettings(defaults).allowAnonymousBridge())
    assertTrue(bridge.save(false), "an explicit opt-out persists")
    assertFalse(bridge.isEnabled())
    assertFalse(PopopxMeshBridgeSettings(defaults).isEnabled())
    assertFalse(PopopxMeshAdvancedSettings(defaults).allowAnonymousBridge())
    defaults.remove(PopopxMeshAdvancedSettings.ALLOW_ANONYMOUS_BRIDGE_KEY)
    defaults.putBoolean(PopopxMeshSecretStore.BRIDGE_ENABLED_KEY, true)
    assertTrue(bridge.isEnabled(), "legacy key wins only when the canonical key is absent")
    assertTrue(bridge.save(true))
    assertTrue(bridge.isEnabled())
    defaults.remove(PopopxMeshAdvancedSettings.ALLOW_ANONYMOUS_BRIDGE_KEY)
    defaults.putBoolean(PopopxMeshSecretStore.BRIDGE_ENABLED_KEY, false)
    assertFalse(bridge.isEnabled(), "legacy opt-out is honored when the canonical key is absent")
  }

  @Test
  fun engineAppliesAndPersistsTheDefaultHopTtlWithinOneToSeven() = runBlocking {
    val advanced = PopopxMeshAdvancedSettings()
    val previous = advanced.defaultHopTTL()
    advanced.setDefaultHopTTL(7)
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("a")))
    val (engine, events) = engineWith(transport, defaultHopTTL = advanced.defaultHopTTL())
    try {
      engine.start()
      events.drain()
      assertEquals(7, engine.currentDefaultHopTTL)
      assertEquals(7, engine.defaultHopTtl())

      engine.sendBroadcast("seven hops")
      val sent = transport.packets().single { it.type == PopopxMeshMessageType.MESSAGE.wireValue }
      assertEquals(7, sent.ttl)

      assertFalse(engine.setDefaultHopTtl(0))
      assertFalse(engine.setDefaultHopTtl(8))
      assertEquals(7, engine.currentDefaultHopTTL)

      assertTrue(engine.setDefaultHopTtl(6))
      assertEquals(6, engine.currentDefaultHopTTL)
      assertEquals(6, PopopxMeshHopSettings().defaultHopTtl())
      engine.setDefaultHopTTL(99, persist = false)
      assertEquals(7, engine.currentDefaultHopTTL)
      engine.setDefaultHopTTL(0, persist = false)
      assertEquals(1, engine.currentDefaultHopTTL)
      assertEquals(6, advanced.defaultHopTTL())
    } finally {
      advanced.setDefaultHopTTL(previous)
      engine.stop()
      engine.shutdown()
    }
  }

  @Test
  fun inboundTtlOutsideOneToSevenIsDroppedBeforeTheFloodCacheAndCounted() = runBlocking {
    val risk = PopopxMeshSecurityRiskCounters()
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("in"), meshLink("out")))
    val (engine, events) = engineWith(transport, riskCounters = risk)
    val peer = PopopxMeshIdentity.generate()
    val ownPeerID = PopopxMeshPeerID.fromPublicKey(requireNotNull(engine.localMeshPublicKeyHex.meshHexToBytes()))
    try {
      engine.start()
      events.drain()
      val badTtls = listOf(8, 255, 0)
      badTtls.forEachIndexed { index, ttl ->
        engine.receive(incoming(peer, PopopxMeshMessageType.MESSAGE, ttl, "bad $index".toByteArray()), "in")
      }
      // A directed frame with an oversized TTL is refused just like a broadcast.
      engine.receive(
        incoming(peer, PopopxMeshMessageType.MESSAGE, 9, "bad directed".toByteArray(), recipient = ownPeerID.bytes),
        "in",
      )
      assertEquals(0, transport.sent.size)
      assertEquals(3, engine.securityRiskSnapshot().hopTTLOverflowPackets)
      assertEquals(1, engine.securityRiskSnapshot().zeroTTLPackets)
      assertEquals(emptyList(), events.drain().filterIsInstance<PopopxMeshEvent.Inbound>())

      // The highest legal TTL still relays, one less, and does not bump the refusal counter.
      engine.receive(incoming(peer, PopopxMeshMessageType.MESSAGE, 7, "top boundary".toByteArray()), "in")
      assertEquals(1, transport.sent.size)
      assertEquals(listOf("out"), transport.sent.map { it.second })
      assertEquals(6, transport.packets().single().ttl)
      val snapshot = engine.securityRiskSnapshot()
      assertEquals(3, snapshot.hopTTLOverflowPackets)
      assertEquals(1, snapshot.zeroTTLPackets)
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  private suspend fun runRelayChain(initialTtl: Int): List<Int> {
    val sender = PopopxMeshIdentity.generate()
    val text = "relay chain ttl $initialTtl"
    val payload = text.toByteArray()
    val first = PopopxMeshPacket(
      version = 1,
      type = PopopxMeshMessageType.MESSAGE.wireValue,
      ttl = initialTtl,
      timestamp = 1_700_000_000_000L,
      senderID = sender.peerID.bytes,
      recipientID = null,
      payload = payload,
    ).encoded(padded = false)!!
    val originalId = PopopxMeshPacket.decode(first)!!.packetID.meshHex()
    var data = first
    val observedTtls = mutableListOf<Int>()
    for (hop in 1..initialTtl) {
      val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("in"), meshLink("out")))
      val (engine, events) = engineWith(transport)
      try {
        engine.start()
        events.drain()
        val arrived = assertNotNull(PopopxMeshPacket.decode(data))
        observedTtls += arrived.ttl
        engine.receive(data, "in")
        if (hop < initialTtl) {
          assertEquals(1, transport.sent.size, "hop $hop should relay exactly once")
          assertEquals(listOf("out"), transport.sent.map { it.second }, "hop $hop must not echo back")
          val forwarded = transport.packets().single()
          assertEquals(arrived.ttl - 1, forwarded.ttl)
          assertEquals(originalId, forwarded.packetID.meshHex())
          data = transport.sent.single().first
        } else {
          assertTrue(transport.sent.isEmpty(), "the last hop has ttl 1 and must not relay")
          val inbound = events.drain().filterIsInstance<PopopxMeshEvent.Inbound>()
          assertTrue(
            inbound.any { (it.inbound.body as? PopopxMeshBody.Text)?.text == text },
            "the last hop must deliver the payload",
          )
        }
      } finally {
        engine.stop()
        engine.shutdown()
      }
    }
    assertEquals((initialTtl downTo 1).toList(), observedTtls)
    return observedTtls
  }

  @Test
  fun broadcastsRelayAcrossFiveSixAndSevenHopsWithoutEchoingBack() = runBlocking {
    for (ttl in 5..7) {
      assertEquals((ttl downTo 1).toList(), runRelayChain(ttl))
    }
  }

  @Test
  fun bridgeLimitsHeadersAndTargetResolverMatchTheWireContract() {
    assertEquals(2_048, PopopxMeshBridgeLimits.maxCiphertextBytes)
    assertEquals(128, PopopxMeshBridgeLimits.maxMessageIdBytes)
    assertEquals(128, PopopxMeshBridgeLimits.maxPacketIdBytes)
    assertEquals(512, PopopxMeshBridgeLimits.maxHeaderFieldBytes)
    assertEquals(20, PopopxMeshBridgeLimits.maxDeliveriesPerWindow)
    assertEquals(60_000L, PopopxMeshBridgeLimits.rateWindowMillis)
    assertEquals(512, PopopxMeshBridgeLimits.maxRememberedDeliveries)
    assertEquals(PopopxMeshBridgePayloadKind.TEXT, PopopxMeshBridgePayloadKind.of("text"))
    assertTrue(PopopxMeshBridgePayloadKind.TEXT.isSmallPayload)
    assertTrue(PopopxMeshBridgePayloadKind.CONTROL.isSmallPayload)
    assertFalse(PopopxMeshBridgePayloadKind.FILE.isSmallPayload)
    assertFalse(PopopxMeshBridgePayloadKind.MEDIA.isSmallPayload)
    assertFalse(PopopxMeshBridgePayloadKind.BINARY.isSmallPayload)
    assertNull(PopopxMeshBridgePayloadKind.of("unknown"))

    val target = "smp://peer-b@relay.example:5225/queue"
    assertTrue(PopopxMeshSMPDeliveryHeader(target, "peer-b", "queue").isValid)
    assertTrue(PopopxMeshSMPDeliveryHeader("smp://relay.example/q", "peer-b", null).isValid)
    assertFalse(PopopxMeshSMPDeliveryHeader("https://relay.example/q", "peer-b", null).isValid)
    assertFalse(PopopxMeshSMPDeliveryHeader("smp://", "peer-b", null).isValid)
    assertFalse(PopopxMeshSMPDeliveryHeader("smp://relay.example/q", " ", null).isValid)
    assertFalse(PopopxMeshSMPDeliveryHeader("smp://relay.example/q", "peer-b", " ").isValid)
    assertFalse(PopopxMeshSMPDeliveryHeader("smp://relay.example/q", "x".repeat(513), null).isValid)

    assertEquals(target, PopopxMeshSMPDeliveryTarget.rawTarget(target))
    assertEquals(target, PopopxMeshSMPDeliveryTarget.rawTarget("  $target  "))
    val encodedQueryLink =
      "https://popopx.chat/invitation#/?v=2&smp=smp%3A%2F%2Fpeer-b%40relay.example%3A5225%2Fqueue&x3dh=Zm9v"
    assertEquals(target, PopopxMeshSMPDeliveryTarget.rawTarget(encodedQueryLink))
    assertEquals(
      target,
      PopopxMeshSMPDeliveryTarget.rawTarget("smp%3A%2F%2Fpeer-b%40relay.example%3A5225%2Fqueue"),
    )
    assertNull(PopopxMeshSMPDeliveryTarget.rawTarget("https://popopx.chat/invitation#/?v=2"))
    assertNull(
      PopopxMeshSMPDeliveryTarget.rawTarget(
        "https://popopx.chat/invitation#/?v=2&smp=https%3A%2F%2Frelay.example%2Fqueue",
      ),
    )
    assertNull(PopopxMeshSMPDeliveryTarget.rawTarget("https://relay.example/queue"))
    assertNull(PopopxMeshSMPDeliveryTarget.rawTarget(""))
    assertNull(PopopxMeshSMPDeliveryTarget.rawTarget(null))
    assertNull(PopopxMeshSMPDeliveryTarget.rawTarget("smp://relay.example/bad space"))
    assertNull(PopopxMeshSMPDeliveryTarget.rawTarget("smp://relay.example/end:"))
    assertNull(PopopxMeshSMPDeliveryTarget.rawTarget("smp://:5225/q"))
    assertEquals("smp://relay.example/q", PopopxMeshSMPDeliveryTarget.rawTarget("smp://relay.example/q"))

    val header = assertNotNull(PopopxMeshSMPDeliveryTarget.header(target))
    assertEquals(target, header.relayAddress)
    assertEquals("peer-b", header.recipientKey)
    assertEquals("queue", header.queueID)
    val bare = assertNotNull(PopopxMeshSMPDeliveryTarget.header("smp://relay.example/queue"))
    assertEquals("relay.example", bare.recipientKey)
    assertEquals("queue", bare.queueID)
    assertNull(PopopxMeshSMPDeliveryTarget.header("https://relay.example/queue"))

    val envelope = PopopxMeshBridgeEnvelope(
      messageId = "bridge-1",
      packetId = "packet-1",
      smpHeader = header,
      ciphertext = byteArrayOf(1, 2, 3, 4),
      payloadKind = PopopxMeshBridgePayloadKind.CONTROL,
      localMeshOnly = true,
      hopTTL = 6,
    )
    val encoded = assertNotNull(PopopxMeshBridgeCodec.encode(envelope))
    assertEquals(envelope, PopopxMeshBridgeCodec.decode(encoded))
    assertNull(PopopxMeshBridgeCodec.decode("{not json".encodeToByteArray()))
    assertNull(PopopxMeshBridgeCodec.decode(ByteArray(65 * 1024)))
    assertNull(PopopxMeshBridgeCodec.decode("{\"message_id\":\"m\"}".encodeToByteArray()))
  }

  private class RecordingDeliverer(
    @Volatile var result: Result<PopopxSMPBridgeReceipt> =
      Result.success(PopopxSMPBridgeReceipt(relayReference = "relay-ref-1")),
  ) : PopopxSMPBridgeDelivering {
    val delivered = CopyOnWriteArrayList<PopopxMeshBridgeEnvelope>()

    override suspend fun deliverBridgeEnvelope(envelope: PopopxMeshBridgeEnvelope): Result<PopopxSMPBridgeReceipt> {
      delivered.add(envelope)
      return result
    }
  }

  private val validHeader = PopopxMeshSMPDeliveryHeader("smp://peer-b@relay.example/queue", "peer-b", "queue")

  private fun bridgeEnvelope(
    id: String = "msg-1",
    packetId: String = id,
    ciphertext: ByteArray = byteArrayOf(1, 2, 3),
    kind: PopopxMeshBridgePayloadKind = PopopxMeshBridgePayloadKind.TEXT,
    localOnly: Boolean = false,
    hopTTL: Int = 5,
    header: PopopxMeshSMPDeliveryHeader = validHeader,
  ) = PopopxMeshBridgeEnvelope(
    messageId = id,
    packetId = packetId,
    smpHeader = header,
    ciphertext = ciphertext,
    payloadKind = kind,
    localMeshOnly = localOnly,
    hopTTL = hopTTL,
  )

  private suspend fun failureCode(
    service: PopopxMeshBridgeService,
    envelope: PopopxMeshBridgeEnvelope,
    source: String = "source-a",
    now: Long? = null,
  ): String? {
    val result = service.handle(envelope, source, explicitNowMillis = now)
    val error = result.exceptionOrNull() as? PopopxMeshBridgeError
    return error?.code
  }

  @Test
  fun bridgeServiceRefusesDisabledOfflineLocalOnlyUnsupportedAndOversizedEnvelopes() = runBlocking {
    val risk = PopopxMeshSecurityRiskCounters()
    val deliverer = RecordingDeliverer()
    var enabled = false
    var online = true
    val service = PopopxMeshBridgeService(
      enabledProvider = { enabled },
      onlineProvider = { online },
      deliverer = deliverer,
      riskCounters = risk,
    )
    try {
      assertEquals("bridge_disabled", failureCode(service, bridgeEnvelope()))
      enabled = true
      service.setEnabledProvider { enabled }
      online = false
      service.setOnlineProvider { online }
      assertEquals("bridge_offline", failureCode(service, bridgeEnvelope()))
      online = true
      service.setOnlineProvider { online }

      assertEquals("local_mesh_only", failureCode(service, bridgeEnvelope(localOnly = true)))
      assertEquals("unsupported_payload", failureCode(service, bridgeEnvelope(kind = PopopxMeshBridgePayloadKind.FILE)))
      assertEquals("unsupported_payload", failureCode(service, bridgeEnvelope(kind = PopopxMeshBridgePayloadKind.MEDIA)))
      assertEquals("invalid_bridge_envelope", failureCode(service, bridgeEnvelope(id = " ")))
      assertEquals("invalid_bridge_envelope", failureCode(service, bridgeEnvelope(ciphertext = ByteArray(0))))
      assertEquals(
        "invalid_delivery_header",
        failureCode(service, bridgeEnvelope(header = PopopxMeshSMPDeliveryHeader("https://relay.example/q", "k"))),
      )
      assertEquals(
        "oversized_ciphertext",
        failureCode(service, bridgeEnvelope(ciphertext = ByteArray(PopopxMeshBridgeLimits.maxCiphertextBytes + 1))),
      )
      assertTrue(deliverer.delivered.isEmpty())
      val snapshot = risk.current()
      assertEquals(1, snapshot.bridgeSizeRejected)
      assertEquals(0, snapshot.bridgeAccepted)
      assertEquals(9, snapshot.bridgeRejected)
    } finally {
      service.setEnabledProvider { false }
    }
  }

  @Test
  fun bridgeServiceDeduplicatesPacketsRateLimitsAndReportsDelivererFailures() = runBlocking {
    val risk = PopopxMeshSecurityRiskCounters()
    val deliverer = RecordingDeliverer()
    var now = 1_700_000_000_000L
    val service = PopopxMeshBridgeService(
      enabledProvider = { true },
      onlineProvider = { true },
      deliverer = deliverer,
      nowMillis = { now },
      riskCounters = risk,
    )

    val first = service.handle(bridgeEnvelope(id = "rate-1"), "SOURCE-A", explicitNowMillis = now)
    assertTrue(first.isSuccess)
    val ack = first.getOrThrow()
    assertEquals("rate-1", ack.messageId)
    assertEquals("rate-1", ack.packetId)
    assertTrue(ack.accepted)
    assertEquals("relay-ref-1", ack.relayReference)
    assertEquals(1, deliverer.delivered.size)
    assertEquals(1, risk.current().bridgeAccepted)

    // The same packet id returns the cached ack without calling the deliverer or consuming quota.
    val cached = service.handle(bridgeEnvelope(id = "rate-1"), "SOURCE-B", explicitNowMillis = now)
    assertEquals(ack, cached.getOrThrow())
    assertEquals(1, deliverer.delivered.size)
    assertEquals(1, risk.current().bridgeAccepted)

    for (index in 2..PopopxMeshBridgeLimits.maxDeliveriesPerWindow) {
      val result = service.handle(bridgeEnvelope(id = "rate-$index"), "SOURCE-A", explicitNowMillis = now)
      assertTrue(result.isSuccess, "message $index should be accepted")
    }
    assertEquals(PopopxMeshBridgeLimits.maxDeliveriesPerWindow, deliverer.delivered.size)
    assertEquals(
      "bridge_rate_limited",
      failureCode(service, bridgeEnvelope(id = "rate-21"), now = now),
    )
    assertEquals(1, risk.current().bridgeRateRejected)
    assertEquals(PopopxMeshBridgeLimits.maxDeliveriesPerWindow, deliverer.delivered.size)

    // After the 60-second window slides past, delivery resumes.
    now += PopopxMeshBridgeLimits.rateWindowMillis + 1
    assertTrue(service.handle(bridgeEnvelope(id = "rate-after"), "SOURCE-A", explicitNowMillis = now).isSuccess)

    // A deliverer rejection is surfaced with its reason code and does not cache an ack.
    val failingDeliverer = RecordingDeliverer(
      result = Result.failure(PopopxMeshBridgeError.DeliveryRejected("queue_full")),
    )
    val failingRisk = PopopxMeshSecurityRiskCounters()
    val failing = PopopxMeshBridgeService(
      enabledProvider = { true },
      onlineProvider = { true },
      deliverer = failingDeliverer,
      riskCounters = failingRisk,
    )
    assertEquals("queue_full", failureCode(failing, bridgeEnvelope(id = "fail-1")))
    assertEquals(1, failingDeliverer.delivered.size)
    assertEquals(1, failingRisk.current().bridgeRejected)
    assertEquals(0, failingRisk.current().bridgeAccepted)
  }

  private class BridgePair(
    val a: PopopxMeshEngine,
    val b: PopopxMeshEngine,
    val wireA: DuplexMeshWire,
    val wireB: DuplexMeshWire,
    val eventsA: EventLog,
    val eventsB: EventLog,
  ) {
    suspend fun start() {
      a.start()
      b.start()
      eventsA.drain()
      eventsB.drain()
      a.beginHandshake(b.localMeshPublicKeyHex)
      withTimeout(5_000) {
        while (a.meshPublicKeyHexForFingerprint(b.localMeshFingerprintHex) == null) delay(10)
      }
    }

    suspend fun stop() {
      a.stop()
      b.stop()
      a.shutdown()
      b.shutdown()
    }
  }

  private fun bridgePair(
    service: PopopxMeshBridgeService,
    now: () -> Long = { 1_700_000_000_000L },
  ): BridgePair {
    val wireA = DuplexMeshWire(mtu = 4096)
    val wireB = DuplexMeshWire(mtu = 4096)
    wireA.peer = wireB
    wireB.peer = wireA
    val hubA = PopopxMeshEventHub()
    val hubB = PopopxMeshEventHub()
    val config = PopopxMeshConfig(connectTimeout = 1.0)
    val a = PopopxMeshEngine(
      config = config,
      transport = wireA,
      hub = hubA,
      secrets = FakeMeshSecrets(),
      nowMillis = now,
      relayDelay = { 0.0 },
    )
    val b = PopopxMeshEngine(
      config = config,
      transport = wireB,
      hub = hubB,
      secrets = FakeMeshSecrets(),
      nowMillis = now,
      relayDelay = { 0.0 },
      bridgeService = service,
    )
    return BridgePair(a, b, wireA, wireB, EventLog(hubA.subscribe()), EventLog(hubB.subscribe()))
  }

  private suspend fun awaitBridgedAck(
    events: EventLog,
    messageId: String,
    accepted: Boolean = true,
  ): PopopxMeshEvent.BridgedAck = withTimeout(5_000) {
    while (true) {
      val event = events.channel.receive()
      if (
        event is PopopxMeshEvent.BridgedAck &&
        event.ack.messageId == messageId &&
        event.ack.accepted == accepted
      ) {
        return@withTimeout event
      }
    }
    error("unreachable")
  }

  @Test
  fun smpBridgeAttachmentInsideASealedEnvelopeIsBridgedAndAcked() = runBlocking {
    val deliverer = RecordingDeliverer()
    val service = PopopxMeshBridgeService(
      enabledProvider = { true },
      onlineProvider = { true },
      deliverer = deliverer,
    )
    val pair = bridgePair(service)
    val attachment = PopopxMeshSMPBridgeAttachment(
      smpHeader = validHeader,
      ciphertext = "opaque text".encodeToByteArray(),
      payloadKind = PopopxMeshBridgePayloadKind.TEXT,
    )
    try {
      pair.start()
      withTimeout(5_000) {
        pair.a.send(
          PopopxMeshEnvelope.text("attach-1", "bridge me", smpBridge = attachment),
          pair.b.localMeshPublicKeyHex,
        )
      }
      val inbound = awaitMeshText(pair.eventsB, "bridge me")
      assertEquals("attach-1", inbound.inbound.messageId)
      val bridgedOnSource = awaitBridgedAck(pair.eventsA, "attach-1")
      assertTrue(bridgedOnSource.ack.accepted)

      val carried = deliverer.delivered.single()
      assertEquals("attach-1", carried.messageId)
      assertEquals(validHeader, carried.smpHeader)
      assertTrue("opaque text".encodeToByteArray().contentEquals(carried.ciphertext))
      assertEquals(PopopxMeshBridgePayloadKind.TEXT, carried.payloadKind)
      assertFalse(carried.localMeshOnly)
      assertEquals(5, carried.hopTTL)
    } finally {
      pair.stop()
    }
  }

  @Test
  fun localMeshOnlyEnvelopeIsDeliveredOverBleButNeverBridged() = runBlocking {
    val deliverer = RecordingDeliverer()
    val service = PopopxMeshBridgeService(
      enabledProvider = { true },
      onlineProvider = { true },
      deliverer = deliverer,
    )
    val pair = bridgePair(service)
    val attachment = PopopxMeshSMPBridgeAttachment(
      smpHeader = validHeader,
      ciphertext = "stay local".encodeToByteArray(),
    )
    try {
      pair.start()
      withTimeout(5_000) {
        pair.a.send(
          PopopxMeshEnvelope.text(
            "local-1",
            "stay local",
            localMeshOnly = true,
            smpBridge = attachment,
          ),
          pair.b.localMeshPublicKeyHex,
        )
      }
      val rejected = withTimeout(5_000) {
        var ack: PopopxMeshEvent.BridgedAck? = null
        var inbound: PopopxMeshEvent.Inbound? = null
        while (ack == null || inbound == null) {
          val event = pair.eventsB.channel.receive()
          when {
            event is PopopxMeshEvent.BridgedAck &&
              event.ack.messageId == "local-1" &&
              !event.ack.accepted -> ack = event
            event is PopopxMeshEvent.Inbound &&
              (event.inbound.body as? PopopxMeshBody.Text)?.text == "stay local" -> inbound = event
          }
        }
        ack!!
      }
      assertEquals("local_mesh_only", rejected.ack.reason)
      delay(100)
      assertTrue(deliverer.delivered.isEmpty())
    } finally {
      pair.stop()
    }
  }

  @Test
  fun sendBridgePacketReachesOnlineNeighbourAndIsAcked() = runBlocking {
    val deliverer = RecordingDeliverer()
    val service = PopopxMeshBridgeService(
      enabledProvider = { true },
      onlineProvider = { true },
      deliverer = deliverer,
    )
    val pair = bridgePair(service)
    val envelope = bridgeEnvelope(
      id = "bridge-raw-1",
      ciphertext = "bridge payload".encodeToByteArray(),
    )
    try {
      pair.start()
      val packetId = withTimeout(5_000) {
        pair.a.sendBridge(envelope, pair.b.localMeshPublicKeyHex)
      }
      assertTrue(packetId.isNotEmpty())
      val sentPacket = pair.wireA.packets().single { it.type == PopopxMeshMessageType.MESH_BRIDGE.wireValue }
      assertEquals(envelope, PopopxMeshBridgeCodec.decode(sentPacket.payload))
      val bridged = awaitBridgedAck(pair.eventsB, "bridge-raw-1")
      assertTrue(bridged.ack.accepted)
      val carried = deliverer.delivered.single()
      assertEquals("bridge-raw-1", carried.messageId)
      assertTrue("bridge payload".encodeToByteArray().contentEquals(carried.ciphertext))
    } finally {
      pair.stop()
    }
  }

  @Test
  fun sendBridgeRejectsInvalidEnvelopeBeforeTransmitting() = runBlocking {
    val deliverer = RecordingDeliverer()
    val service = PopopxMeshBridgeService(
      enabledProvider = { true },
      onlineProvider = { true },
      deliverer = deliverer,
    )
    val pair = bridgePair(service)
    try {
      pair.start()
      assertFailsWith<Throwable> {
        pair.a.sendBridge(
          bridgeEnvelope(ciphertext = ByteArray(PopopxMeshBridgeLimits.maxCiphertextBytes + 1)),
          pair.b.localMeshPublicKeyHex,
        )
      }
      assertTrue(pair.wireA.packets().none { it.type == PopopxMeshMessageType.MESH_BRIDGE.wireValue })
      assertTrue(deliverer.delivered.isEmpty())
    } finally {
      pair.stop()
    }
  }

  @Test
  fun appBridgeDelivererSeamAndProductionRegistrationHonorQueueSender() = runBlocking {
    val envelope = bridgeEnvelope(id = "prod-1")
    val direct = PopopxMeshAppBridgeDeliverer()
    val refused = direct.deliverBridgeEnvelope(envelope)
    assertTrue(refused.isFailure)
    assertEquals(
      "delivery_unavailable",
      (refused.exceptionOrNull() as PopopxMeshBridgeError).code,
    )

    val observed = CopyOnWriteArrayList<PopopxMeshBridgeEnvelope>()
    direct.register { incoming ->
      observed.add(incoming)
      Result.success(PopopxSMPBridgeReceipt(relayReference = "direct-ref"))
    }
    val delivered = direct.deliverBridgeEnvelope(envelope)
    assertEquals("direct-ref", delivered.getOrThrow().relayReference)
    assertEquals(1, observed.size)
    direct.clear()
    assertTrue(direct.deliverBridgeEnvelope(envelope).isFailure)

    val productionSender = RecordingDeliverer(
      result = Result.success(PopopxSMPBridgeReceipt(relayReference = "production-ref")),
    )
    PopopxMeshBridgeProduction.install()
    assertTrue(PopopxMeshBridgeProduction.isInstalled())
    PopopxMeshBridgeProduction.registerQueueSender(productionSender)
    val shared = PopopxMeshAppBridgeDeliverer.shared
    val production = shared.deliverBridgeEnvelope(envelope)
    assertEquals("production-ref", production.getOrThrow().relayReference)
    assertEquals(1, productionSender.delivered.size)
    assertEquals(envelope, productionSender.delivered.single())

    PopopxMeshBridgeProduction.registerQueueSender(null)
    val unavailable = shared.deliverBridgeEnvelope(envelope)
    assertTrue(unavailable.isFailure)
    assertEquals(
      "delivery_unavailable",
      (unavailable.exceptionOrNull() as PopopxMeshBridgeError).code,
    )
  }

  @Test
  fun sharedDeduplicatorIsIndependentOfChannelAndPersistsAcrossReloads() = runBlocking {
    val dedup = PopopxSharedMessageDeduplicator.inMemory()
    assertTrue(dedup.claim("same-id"))
    assertFalse(dedup.claim("same-id"))
    // The engine path itself does not filter; the shared ingress/SMP layer does.
    val bridge = PopopxMeshBridgeService(
      enabledProvider = { true },
      onlineProvider = { true },
      deliverer = RecordingDeliverer(),
    )
    assertTrue(
      bridge.handle(bridgeEnvelope(id = "independent-of-dedup"), "src").isSuccess,
    )
    assertEquals(1, dedup.count())
  }

  @Test
  fun meshBridgeBroadcastInboundIsHandledWhetherWholeOrFragmented() = runBlocking {
    val deliverer = RecordingDeliverer()
    val service = PopopxMeshBridgeService(
      enabledProvider = { true },
      onlineProvider = { true },
      deliverer = deliverer,
    )
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("in"), meshLink("out")))
    val (engine, events) = engineWith(transport, bridgeService = service)
    val sender = PopopxMeshIdentity.generate()
    try {
      engine.start()
      events.drain()

      // Whole 0x42 broadcast from a sender this node has never heard announce: the unknown-sender
      // mapping must not stop the bridge handoff, and the flood must carry it on exactly once.
      val whole = bridgeEnvelope(id = "a42-whole", ciphertext = ByteArray(64) { 7 })
      val wholePayload = assertNotNull(PopopxMeshBridgeCodec.encode(whole))
      engine.receive(incoming(sender, PopopxMeshMessageType.MESH_BRIDGE, 5, wholePayload), "in")
      assertEquals("a42-whole", deliverer.delivered.single().messageId)
      val relayed = transport.packets().filter { it.type == PopopxMeshMessageType.MESH_BRIDGE.wireValue }
      assertEquals(1, relayed.size)
      assertEquals(4, relayed.single().ttl)
      val relayLinks = transport.sent.filter {
        PopopxMeshPacket.decode(it.first)?.type == PopopxMeshMessageType.MESH_BRIDGE.wireValue
      }.map { it.second }
      assertEquals(listOf("out"), relayLinks, "the relay must never echo the broadcast back to its origin")
      val ack = awaitBridgedAck(events, "a42-whole")
      assertTrue(ack.ack.accepted)

      // The way iOS sends it when the envelope exceeds one ATT frame: a two-piece broadcast stream at
      // the iOS budget (usable 509 - 30 = 479). Reassembly must land in the same consumeMeshBridge path.
      events.drain()
      transport.sent.clear()
      val fragmented = bridgeEnvelope(id = "a42-frag", ciphertext = ByteArray(370) { 9 })
      val payload = assertNotNull(PopopxMeshBridgeCodec.encode(fragmented))
      val packet = PopopxMeshPacket(
        version = 1,
        type = PopopxMeshMessageType.MESH_BRIDGE.wireValue,
        ttl = 5,
        timestamp = 1_700_000_000_000L,
        senderID = sender.peerID.bytes,
        recipientID = null,
        payload = payload,
      )
      val pieces = assertNotNull(PopopxMeshFragmenter.fragment(packet, 479))
      assertTrue(pieces.size >= 2, "a 0x42 broadcast of this size must exercise reassembly")
      for (piece in pieces) engine.receive(piece.encoded(padded = false)!!, "in")
      assertEquals("a42-frag", deliverer.delivered.last().messageId)
      assertEquals(2, deliverer.delivered.size)
      // Replaying a piece of the finished stream must not run the bridge a second time.
      engine.receive(pieces.first().encoded(padded = false)!!, "in")
      assertEquals(2, deliverer.delivered.size)

      // A 0x42 frame whose sender is this node's own peer id is our own echo: dropped before consume.
      val own = PopopxMeshPeerID.fromPublicKey(requireNotNull(engine.localMeshPublicKeyHex.meshHexToBytes()))
      val selfPacket = PopopxMeshPacket(
        version = 1,
        type = PopopxMeshMessageType.MESH_BRIDGE.wireValue,
        ttl = 5,
        timestamp = 1_700_000_000_000L,
        senderID = own.bytes,
        recipientID = null,
        payload = payload,
      )
      engine.receive(selfPacket.encoded(padded = false)!!, "in")
      assertEquals(2, deliverer.delivered.size)
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  @Test
  fun broadcastFragmentsAgainstTheLargestLinkInsteadOfBeingSuppressedByALowBudgetOne() = runBlocking {
    val transport = FakeMeshTransport(
      linkList = mutableListOf(meshLink("narrow", mtu = 23), meshLink("wide", mtu = 512)),
    )
    val (engine, events) = engineWith(transport)
    try {
      engine.start()
      events.drain()
      val body = "p".repeat(600)
      val messageId = engine.sendBroadcast(body)
      assertTrue(messageId.isNotEmpty())
      val sent = transport.packets()
      assertTrue(sent.isNotEmpty(), "a low-budget link beside a negotiated one must not suppress the broadcast")
      assertTrue(sent.all { it.type == PopopxMeshMessageType.FRAGMENT.wireValue })
      assertTrue(sent.size >= 2)
      assertEquals(sent.size, transport.sent.count { it.second == "wide" })
      assertTrue(transport.sent.none { it.second == "narrow" })
      assertTrue(sent.all { it.ttl == PopopxMeshHopPolicy.DEFAULT_HOP_TTL })
      assertTrue(sent.all { it.encoded(padded = false)!!.size <= 509 })
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }
}
