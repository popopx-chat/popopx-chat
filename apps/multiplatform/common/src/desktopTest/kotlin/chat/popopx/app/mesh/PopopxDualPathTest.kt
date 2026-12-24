package chat.popopx.app.mesh

import chat.popopx.common.mesh.PopopxDualPathPolicy
import chat.popopx.common.mesh.PopopxDirectMeshChat
import chat.popopx.common.mesh.PopopxDirectMeshIngress
import chat.popopx.common.mesh.PopopxMeshBody
import chat.popopx.common.mesh.PopopxMeshBridgeCarrier
import chat.popopx.common.mesh.PopopxMeshBridgeEnvelope
import chat.popopx.common.mesh.PopopxMeshBridgeProductionDelivery
import chat.popopx.common.mesh.PopopxMeshBridgeService
import chat.popopx.common.mesh.PopopxMeshConfig
import chat.popopx.common.mesh.PopopxMeshContactLinkStore
import chat.popopx.common.mesh.PopopxMeshEngine
import chat.popopx.common.mesh.PopopxMeshEventHub
import chat.popopx.common.mesh.PopopxMeshMessageType
import chat.popopx.common.mesh.PopopxMeshSMPDeliveryHeader
import chat.popopx.common.mesh.PopopxOfflinePhase
import chat.popopx.common.mesh.PopopxOfflineQueue
import chat.popopx.common.mesh.PopopxOfflineQueueReconciler
import chat.popopx.common.mesh.PopopxSendRoute
import chat.popopx.common.mesh.PopopxSharedMessageDeduplicator
import chat.popopx.common.mesh.PopopxSMPBridgeDelivering
import chat.popopx.common.mesh.PopopxSMPBridgeReceipt
import chat.popopx.common.mesh.PopopxMeshBridgeContact
import chat.popopx.common.mesh.PopopxMeshBridgePayloadKind
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.ChatItem
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PopopxDualPathTest {
  private val contactLink = "https://relay.example/contact#/?smp=smp%3A%2F%2Fpeer-b%40relay.example%2Fqueue"

  private class RecordingSmpDeliverer : PopopxSMPBridgeDelivering {
    val delivered = CopyOnWriteArrayList<Pair<Long, PopopxMeshBridgeEnvelope>>()
    override suspend fun deliverBridgeEnvelope(envelope: PopopxMeshBridgeEnvelope): Result<PopopxSMPBridgeReceipt> =
      Result.success(PopopxSMPBridgeReceipt("bridge-$envelope"))
  }

  private class MeshPair(
    val a: PopopxMeshEngine,
    val b: PopopxMeshEngine,
    val wireA: DuplexMeshWire,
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

  private fun pair(bridge: PopopxMeshBridgeService? = null): MeshPair {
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
      nowMillis = { System.currentTimeMillis() },
      relayDelay = { 0.0 },
      bridgeService = bridge,
    )
    val b = PopopxMeshEngine(
      config = config,
      transport = wireB,
      hub = hubB,
      secrets = FakeMeshSecrets(),
      nowMillis = { System.currentTimeMillis() },
      relayDelay = { 0.0 },
      bridgeService = bridge,
    )
    return MeshPair(a, b, wireA, EventLog(hubA.subscribe()), EventLog(hubB.subscribe()))
  }

  @Test
  fun routingDecisionRacesOnlyWhenSmpOnlineMeshBoundAndPeerHasLiveRoute() {
    assertEquals(
      PopopxSendRoute.DUAL_PATH,
      PopopxDualPathPolicy.choose(
        smpOnline = true,
        localMeshOnly = false,
        meshBound = true,
        activeMeshRoute = true,
      ),
    )
    assertEquals(
      PopopxSendRoute.SMP_ONLY,
      PopopxDualPathPolicy.choose(
        smpOnline = true,
        localMeshOnly = false,
        meshBound = true,
        activeMeshRoute = false,
      ),
      "online SMP without an active mesh route must stay SMP-only and never probe the radio",
    )
    assertEquals(
      PopopxSendRoute.MESH_ONLY,
      PopopxDualPathPolicy.choose(
        smpOnline = true,
        localMeshOnly = true,
        meshBound = true,
        activeMeshRoute = true,
      ),
      "localMeshOnly must never leak a companion copy onto SMP or the anonymous bridge",
    )
    assertEquals(
      PopopxSendRoute.MESH_ONLY,
      PopopxDualPathPolicy.choose(
        smpOnline = true,
        localMeshOnly = true,
        meshBound = true,
        activeMeshRoute = false,
      ),
    )
    assertEquals(
      PopopxSendRoute.MESH_ONLY,
      PopopxDualPathPolicy.choose(
        smpOnline = false,
        localMeshOnly = false,
        meshBound = true,
        activeMeshRoute = true,
      ),
    )
    assertEquals(
      PopopxSendRoute.MESH_ONLY,
      PopopxDualPathPolicy.choose(
        smpOnline = false,
        localMeshOnly = false,
        meshBound = true,
        activeMeshRoute = false,
      ),
      "offline bound chats keep the existing cross-bridge fallback",
    )
    assertEquals(
      PopopxSendRoute.SMP_ONLY,
      PopopxDualPathPolicy.choose(
        smpOnline = true,
        localMeshOnly = false,
        meshBound = false,
        activeMeshRoute = true,
      ),
    )
    assertEquals(
      PopopxSendRoute.SMP_ONLY,
      PopopxDualPathPolicy.choose(
        smpOnline = true,
        localMeshOnly = false,
        meshBound = false,
        activeMeshRoute = true,
        smpLinkAvailable = false,
      ),
      "an unbound contact must stay SMP-only even when no SMP link was stored",
    )
    assertEquals(
      PopopxSendRoute.MESH_ONLY,
      PopopxDualPathPolicy.choose(
        smpOnline = true,
        localMeshOnly = false,
        meshBound = true,
        activeMeshRoute = true,
        smpLinkAvailable = false,
      ),
      "a bound contact with smp_len=0 must take the offline BLE-only route instead of racing SMP",
    )
    assertEquals(
      PopopxSendRoute.MESH_ONLY,
      PopopxDualPathPolicy.choose(
        smpOnline = false,
        localMeshOnly = false,
        meshBound = true,
        activeMeshRoute = false,
        smpLinkAvailable = false,
      ),
    )
    assertEquals(
      PopopxSendRoute.MESH_ONLY,
      PopopxDualPathPolicy.choose(
        smpOnline = false,
        localMeshOnly = true,
        meshBound = true,
        activeMeshRoute = false,
        smpLinkAvailable = false,
      ),
    )
  }

  @Test
  fun offlineBridgeUplinkKeepsOutOfRangeBoundChatsOnMeshWhenBridgeOrNeighbourExists() {
    fun uplink(
      smpOnline: Boolean = false,
      localMeshOnly: Boolean = false,
      meshBound: Boolean = true,
      activeMeshRoute: Boolean = false,
      hasActiveReverseBridge: Boolean = false,
      hasMeshNeighbour: Boolean = false,
      allowAnonymousBridge: Boolean = true,
    ) = PopopxDualPathPolicy.offlineBridgeUplink(
      smpOnline = smpOnline,
      localMeshOnly = localMeshOnly,
      meshBound = meshBound,
      activeMeshRoute = activeMeshRoute,
      hasActiveReverseBridge = hasActiveReverseBridge,
      hasMeshNeighbour = hasMeshNeighbour,
      allowAnonymousBridge = allowAnonymousBridge,
    )
    assertTrue(uplink(hasActiveReverseBridge = true), "offline + active reverse bridge must uplink out of range")
    assertTrue(uplink(hasMeshNeighbour = true), "offline + BLE neighbour must uplink out of range")
    assertTrue(uplink(hasActiveReverseBridge = true, hasMeshNeighbour = true))
    assertFalse(uplink(), "no bridge and no neighbour leaves nothing to uplink through")
    assertFalse(
      uplink(allowAnonymousBridge = false, hasActiveReverseBridge = true, hasMeshNeighbour = true),
      "anonymous bridge refused by default-off privacy switch must never uplink",
    )
    assertFalse(uplink(smpOnline = true, hasActiveReverseBridge = true, hasMeshNeighbour = true), "online stays on SMP")
    assertFalse(
      uplink(localMeshOnly = true, hasActiveReverseBridge = true, hasMeshNeighbour = true),
      "localMeshOnly must never leak through a bridge uplink",
    )
    assertFalse(uplink(meshBound = false, hasActiveReverseBridge = true, hasMeshNeighbour = true))
    assertFalse(
      uplink(activeMeshRoute = true, hasActiveReverseBridge = true, hasMeshNeighbour = true),
      "a live direct route is not an out-of-range uplink",
    )
  }

  @Test
  fun dualPathSendsBleAndSmpWithSameMessageIdAndReceiverUsesSharedDedup() = runBlocking {
    val bridgeDeliverer = RecordingSmpDeliverer()
    val bridge = PopopxMeshBridgeService(
      enabledProvider = { true },
      onlineProvider = { true },
      deliverer = bridgeDeliverer,
    )
    val pair = pair(bridge)
    try {
      pair.start()
      val binding = assertNotNull(
        PopopxMeshContactLinkStore(FakeMeshSecrets()).bind(
          42L,
          pair.b.localMeshFingerprintHex,
          contactLink,
          nowMillis = 100L,
        )
      )
      val smpDelivered = CopyOnWriteArrayList<Pair<Long, PopopxMeshBridgeEnvelope>>()
      val smpScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
      val queue = PopopxOfflineQueue.inMemory()
      val sent = PopopxDirectMeshChat.sendDualPath(
        engine = pair.a,
        link = binding,
        text = "dual race hello",
        messageId = "dual-msg-1",
        itemId = -77L,
        timestampMillis = 1_700_000_000_000L,
        contactLink = contactLink,
        smpDeliver = { contactId, envelope ->
          smpDelivered.add(contactId to envelope)
          Result.success(PopopxSMPBridgeReceipt("direct-$contactId-${envelope.messageId}"))
        },
        smpScope = smpScope,
        offlineQueue = queue,
      )
      assertEquals("dual-msg-1", sent.meta.msgUuid)
      assertEquals("dual race hello", sent.meta.itemText)

      // SMP leg was launched with the exact same messageId and an openable carrier ciphertext.
      assertEquals(1, smpDelivered.size)
      val (smpContactId, smpEnvelope) = smpDelivered.single()
      assertEquals(42L, smpContactId)
      assertEquals("dual-msg-1", smpEnvelope.messageId)
      assertEquals("dual-msg-1", smpEnvelope.packetId)
      assertEquals("dual race hello", pair.b.openBridgeCiphertext(smpEnvelope.ciphertext, smpEnvelope.messageId))
      assertEquals(contactLink, smpEnvelope.smpHeader.recipientKey)
      assertEquals(PopopxMeshBridgePayloadKind.TEXT, smpEnvelope.payloadKind)
      assertFalse(smpEnvelope.localMeshOnly)

      // BLE leg left the radio as one direct Noise frame with the same id and no MESH_BRIDGE broadcast.
      val inbound = awaitMeshText(pair.eventsB, "dual race hello")
      assertEquals("dual-msg-1", inbound.inbound.messageId)
      assertTrue(
        pair.wireA.packets().any { it.type == PopopxMeshMessageType.NOISE_ENCRYPTED.wireValue },
        "the BLE companion must use the direct Noise session",
      )
      assertTrue(
        pair.wireA.packets().none { it.type == PopopxMeshMessageType.MESH_BRIDGE.wireValue },
        "the dual-path BLE companion is bridge-less and must not broadcast MESH_BRIDGE",
      )
      assertTrue(bridgeDeliverer.delivered.isEmpty())

      // Receiver side: BLE arrives first and claims the shared id, then the later SMP carrier copy is
      // opened, decoded to the same plaintext, and dropped by the same deduplicator.
      val receiverStore = PopopxMeshContactLinkStore(FakeMeshSecrets())
      assertNotNull(receiverStore.bind(7L, pair.a.localMeshFingerprintHex, contactLink, nowMillis = 10L))
      val dedup = PopopxSharedMessageDeduplicator.inMemory()
      val rows = CopyOnWriteArrayList<Pair<Long, ChatItem>>()
      val ingress = PopopxDirectMeshIngress(
        hub = PopopxMeshEventHub(),
        links = { receiverStore },
        dedup = dedup,
        deliver = { contactId, item ->
          rows.add(contactId to item)
          true
        },
      )
      assertTrue(ingress.ingest(inbound))
      assertEquals(1, rows.size)
      assertEquals("dual-msg-1", rows.single().second.meta.msgUuid)
      assertEquals("dual race hello", rows.single().second.meta.itemText)

      val carrier = assertNotNull(PopopxMeshBridgeCarrier.of(smpEnvelope))
      val carrierText = assertNotNull(carrier.encodedText())
      assertTrue(carrierText.startsWith(PopopxMeshBridgeCarrier.WIRE_PREFIX))
      assertFalse(carrierText.contains("dual race hello"), "carrier must stay ciphertext-only")
      val decodedCarrier = assertNotNull(PopopxMeshBridgeCarrier.decode(carrierText))
      assertEquals("dual-msg-1", decodedCarrier.messageId)
      assertEquals(
        "dual race hello",
        pair.b.openBridgeCiphertext(decodedCarrier.ciphertext, decodedCarrier.messageId),
      )
      assertFalse(dedup.claim(decodedCarrier.messageId), "late SMP carrier must be dropped after BLE won")
      assertFalse(ingress.ingest(inbound), "late BLE duplicate must also be dropped")
      assertEquals(1, rows.size, "both transports must still render exactly one chat row")
    } finally {
      pair.stop()
    }
  }

  @Test
  fun dualPathPersistsSentLedgerEntryAndRestoresAcrossChatReload() = runBlocking<Unit> {
    val pair = pair()
    val queue = PopopxOfflineQueue.inMemory()
    val smpScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val now = System.currentTimeMillis()
    val messageId = "dual-persist-1"
    try {
      pair.start()
      val binding = assertNotNull(
        PopopxMeshContactLinkStore(FakeMeshSecrets()).bind(
          49L,
          pair.b.localMeshFingerprintHex,
          contactLink,
          nowMillis = 100L,
        )
      )
      val sent = PopopxDirectMeshChat.sendDualPath(
        engine = pair.a,
        link = binding,
        text = "dual persisted hello",
        messageId = messageId,
        itemId = PopopxOfflineQueue.localItemIdFor(messageId),
        timestampMillis = now,
        contactLink = contactLink,
        smpDeliver = { contactId, envelope ->
          Result.success(PopopxSMPBridgeReceipt("direct-$contactId-${envelope.messageId}"))
        },
        smpScope = smpScope,
        offlineQueue = queue,
      )
      val entry = assertNotNull(queue.entry(messageId))
      assertEquals(49L, entry.contactId)
      assertEquals("dual persisted hello", entry.text)
      assertEquals(PopopxOfflineQueue.localItemIdFor(messageId), entry.localItemId)
      assertEquals(PopopxOfflinePhase.SENT, entry.phase)
      assertTrue(entry.bleDelivered)
      assertFalse(entry.pendingSmp)
      assertEquals(messageId, sent.meta.msgUuid)
      assertEquals(messageId, sent.meta.itemSharedMsgId)
      assertIs<CIStatus.SndSent>(sent.meta.itemStatus)
      assertTrue(queue.pendingSmpEntries(now + 1).isEmpty())

      val restored = PopopxOfflineQueueReconciler.restoreChatItems(
        store = queue,
        contactId = 49L,
        existingItems = emptyList(),
        nowMs = now + 1,
      )
      assertEquals(1, restored.size)
      assertEquals(messageId, restored.single().meta.msgUuid)
      assertEquals("dual persisted hello", restored.single().meta.itemText)
      assertEquals(PopopxOfflineQueue.localItemIdFor(messageId), restored.single().id)
      assertIs<CIStatus.SndSent>(restored.single().meta.itemStatus)
    } finally {
      smpScope.cancel()
      pair.stop()
      queue.clear()
    }
  }

  @Test
  fun dualPathWithEmptySmpIdentityAndNoContactLinkSendsOnlyOverBle() = runBlocking {
    val bridgeDeliverer = RecordingSmpDeliverer()
    val pair = pair()
    val smpScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    try {
      pair.start()
      val binding = assertNotNull(
        PopopxMeshContactLinkStore(FakeMeshSecrets()).bind(
          48L,
          pair.b.localMeshFingerprintHex,
          "",
          nowMillis = 100L,
        )
      )
      assertEquals("", binding.smpIdentity)
      val smpDelivered = CopyOnWriteArrayList<Pair<Long, PopopxMeshBridgeEnvelope>>()
      val queue = PopopxOfflineQueue.inMemory()
      val sent = PopopxDirectMeshChat.sendDualPath(
        engine = pair.a,
        link = binding,
        text = "offline smp_len0 hello",
        messageId = "dual-msg-empty-smp",
        itemId = -88L,
        timestampMillis = 1_700_000_000_000L,
        contactLink = null,
        smpDeliver = { contactId, envelope ->
          smpDelivered.add(contactId to envelope)
          Result.success(PopopxSMPBridgeReceipt("unexpected-$contactId-${envelope.messageId}"))
        },
        smpScope = smpScope,
        offlineQueue = queue,
        markSentOnTransportSuccess = false,
      )
      assertEquals("dual-msg-empty-smp", sent.meta.msgUuid)
      assertEquals("offline smp_len0 hello", sent.meta.itemText)
      assertTrue(smpDelivered.isEmpty(), "smp_len=0 must never start an SMP delivery leg")
      val inbound = awaitMeshText(pair.eventsB, "offline smp_len0 hello")
      assertEquals("dual-msg-empty-smp", inbound.inbound.messageId)
      assertTrue(
        pair.wireA.packets().any { it.type == PopopxMeshMessageType.NOISE_ENCRYPTED.wireValue },
        "the BLE-only fallback still uses the direct Noise session",
      )
      assertTrue(
        pair.wireA.packets().none { it.type == PopopxMeshMessageType.MESH_BRIDGE.wireValue },
        "smp_len=0 must not attach or broadcast an anonymous bridge copy",
      )
      assertTrue(bridgeDeliverer.delivered.isEmpty())

      val sentOverMesh = PopopxDirectMeshChat.sendOverMesh(
        engine = pair.a,
        link = binding,
        text = "offline smp_len0 over mesh",
        messageId = "mesh-msg-empty-smp",
        itemId = -89L,
        timestampMillis = 1_700_000_000_100L,
        localMeshOnly = false,
        allowAnonymousBridge = true,
        contactLink = null,
        offlineQueue = queue,
        markSentOnTransportSuccess = false,
      )
      assertEquals("mesh-msg-empty-smp", sentOverMesh.meta.msgUuid)
      assertEquals("offline smp_len0 over mesh", sentOverMesh.meta.itemText)
      val inbound2 = awaitMeshText(pair.eventsB, "offline smp_len0 over mesh")
      assertEquals("mesh-msg-empty-smp", inbound2.inbound.messageId)
      assertTrue(
        pair.wireA.packets().none { it.type == PopopxMeshMessageType.MESH_BRIDGE.wireValue },
        "sendOverMesh without a valid SMP header stays bridge-less",
      )
    } finally {
      smpScope.cancel()
      pair.stop()
    }
  }

  @Test
  fun directCarrierDeliveryBypassesAnonymousBridgeGateAndDeletesInternalRow() = runBlocking {
    val sentCarriers = CopyOnWriteArrayList<Pair<Long, String>>()
    val deleted = CopyOnWriteArrayList<Pair<Long, List<Long>>>()
    val delivery = PopopxMeshBridgeProductionDelivery(
      enabled = { false },
      online = { true },
      contacts = { emptyList() },
      sendCarrier = { contactId, carrierText ->
        sentCarriers.add(contactId to carrierText)
        listOf(501L, 502L)
      },
      deleteInternal = { contactId, itemIds ->
        deleted.add(contactId to itemIds)
        true
      },
    )
    val envelope = PopopxMeshBridgeEnvelope(
      messageId = "direct-1",
      packetId = "direct-1",
      smpHeader = PopopxMeshSMPDeliveryHeader(
        relayAddress = "smp://peer-b@relay.example/queue",
        recipientKey = "peer-b",
        queueID = "queue",
      ),
      ciphertext = ByteArray(64) { 1 },
      payloadKind = PopopxMeshBridgePayloadKind.TEXT,
      localMeshOnly = false,
      hopTTL = 5,
    )
    val result = delivery.deliverDirectCarrier(77L, envelope)
    val receipt = result.getOrNull()
    assertNotNull(receipt)
    assertEquals("smp-77-502", receipt.relayReference)
    assertEquals(1, sentCarriers.size)
    assertEquals(77L, sentCarriers.single().first)
    val carrier = assertNotNull(PopopxMeshBridgeCarrier.decode(sentCarriers.single().second))
    assertEquals("direct-1", carrier.messageId)
    assertEquals(listOf(77L to listOf(501L, 502L)), deleted.toList())

    val offline = PopopxMeshBridgeProductionDelivery(
      enabled = { true },
      online = { false },
      contacts = { listOf(PopopxMeshBridgeContact(77L, contactLink)) },
      sendCarrier = { _, _ -> listOf(1L) },
      deleteInternal = { _, _ -> true },
    )
    assertTrue(offline.deliverDirectCarrier(77L, envelope).isFailure)
  }
}
