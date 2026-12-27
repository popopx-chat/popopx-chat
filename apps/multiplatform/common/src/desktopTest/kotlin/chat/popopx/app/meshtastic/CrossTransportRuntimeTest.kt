package chat.popopx.app.meshtastic

import chat.popopx.common.mesh.PopopxMeshSecretStoring
import chat.popopx.common.mesh.PopopxMessageRouter
import chat.popopx.common.mesh.PopopxOfflinePhase
import chat.popopx.common.mesh.PopopxOfflineQueue
import chat.popopx.common.mesh.PopopxOfflineQueueEntry
import chat.popopx.common.mesh.PopopxSharedMessageDeduplicator
import chat.popopx.common.meshtastic.PopopxMeshtasticBindingStore
import chat.popopx.common.meshtastic.PopopxMeshtasticIdentityStore
import chat.popopx.common.meshtastic.PopopxMeshtasticRuntime
import chat.popopx.common.meshtastic.PopopxMeshtasticSecretKeys
import chat.popopx.common.meshtastic.PopopxMeshtasticSettings
import chat.popopx.common.meshtastic.PopopxMeshtasticWire
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.meshtastic.BleBridgeRouteTable
import chat.popopx.meshtastic.BridgeRelayEngine
import chat.popopx.meshtastic.CrossTransportAddressing
import chat.popopx.meshtastic.CrossTransportBridgeLimits
import chat.popopx.meshtastic.CrossTransportDirection
import chat.popopx.meshtastic.CrossTransportEnvelopeCodec
import chat.popopx.meshtastic.CrossTransportLimits
import chat.popopx.meshtastic.CrossTransportReceiptStage
import chat.popopx.meshtastic.CrossTransportReceiptTracker
import chat.popopx.meshtastic.CrossTransportRejectReason
import chat.popopx.meshtastic.CrossTransportSmpDownlinkItem
import chat.popopx.meshtastic.CrossTransportWhitelist
import chat.popopx.meshtastic.InMemoryCrossTransportRouteStorage
import chat.popopx.meshtastic.InMemoryCrossTransportSmpDownlinkSource
import chat.popopx.meshtastic.MeshtasticBytes
import chat.popopx.meshtastic.MeshtasticIncomingPacket
import chat.popopx.meshtastic.MeshtasticLimits
import chat.popopx.meshtastic.MeshtasticLocalIdentity
import chat.popopx.meshtastic.MeshtasticNearbyNode
import chat.popopx.meshtastic.MeshtasticPortNum
import chat.popopx.meshtastic.MeshtasticRadio
import chat.popopx.meshtastic.MeshtasticRadioListener
import chat.popopx.meshtastic.MeshtasticRadioState
import chat.popopx.meshtastic.MeshtasticRadioStatus
import chat.popopx.meshtastic.MeshtasticScanState
import chat.popopx.meshtastic.SmpGatewayRouteTable
import chat.popopx.meshtastic.TransportRouter
import com.russhwolf.settings.PropertiesSettings
import java.util.ArrayDeque
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val A_CONTACT_D = 1L
private const val C_CONTACT_D = 7L
private const val D_CONTACT_A = 9L
private const val B_NODE_ID = 2002L
private const val C_NODE_ID = 3003L

class CrossTransportRuntimeTest {
  private class MemorySecrets : PopopxMeshSecretStoring {
    val entries = LinkedHashMap<Pair<String, String>, ByteArray>()

    override fun data(service: String, account: String): ByteArray? = entries[service to account]?.copyOf()

    override fun set(data: ByteArray, service: String, account: String): Boolean {
      entries[service to account] = data.copyOf()
      return true
    }

    override fun remove(service: String, account: String): Boolean {
      entries.remove(service to account)
      return true
    }

    override fun removeAll(service: String): Boolean {
      entries.keys.removeAll { it.first == service }
      return true
    }
  }

  private class TestRadio : MeshtasticRadio {
    class SendCall(
      val targetNodeId: Long,
      val payload: ByteArray,
      val wantAck: Boolean,
      val channel: Int,
      val hopLimit: Int,
    )

    private val _status = MutableStateFlow(MeshtasticRadioStatus())
    private val _nodes = MutableStateFlow<List<MeshtasticNearbyNode>>(emptyList())
    private val _scanState = MutableStateFlow(MeshtasticScanState())
    override val status: StateFlow<MeshtasticRadioStatus> = _status
    override val nodes: StateFlow<List<MeshtasticNearbyNode>> = _nodes
    override val scanState: StateFlow<MeshtasticScanState> = _scanState

    val sends = CopyOnWriteArrayList<SendCall>()
    private val outbox = ArrayDeque<SendCall>()
    private var listener: MeshtasticRadioListener? = null
    private var nextPacketId = 100L
    var failSends = false

    override fun scan(timeoutMs: Long) {}
    override fun stopScan() {}
    override fun connect(deviceAddress: String) {}
    override fun disconnect() {}

    override fun sendRawDataPacket(
      targetNodeId: Long,
      payload: ByteArray,
      wantAck: Boolean,
      channel: Int,
      hopLimit: Int,
    ): Long? {
      val call = SendCall(targetNodeId, payload.copyOf(), wantAck, channel, hopLimit)
      sends.add(call)
      if (failSends) return null
      synchronized(outbox) { outbox.addLast(call) }
      return nextPacketId++
    }

    override fun setListener(listener: MeshtasticRadioListener?) {
      this.listener = listener
    }

    override fun close() {}

    fun setStatus(status: MeshtasticRadioStatus, notify: Boolean = true) {
      _status.value = status
      if (notify) listener?.onStatusChanged(status)
    }

    fun connectAs(myNodeId: Long, batteryPercent: Int = 80, notify: Boolean = false) {
      setStatus(
        MeshtasticRadioStatus(
          state = MeshtasticRadioState.CONNECTED,
          deviceAddress = "AA:BB:CC:DD:EE:FF",
          deviceName = "LoRa Node",
          myNodeId = myNodeId,
          batteryPercent = batteryPercent,
          snrDb = 6.5f,
          firmwareVersion = "2.5.0",
          configComplete = true,
        ),
        notify = notify,
      )
    }

    fun popOutgoing(): SendCall? = synchronized(outbox) { outbox.pollFirst() }

    fun outboxSize(): Int = synchronized(outbox) { outbox.size }
  }

  private class SmpSend(val contactId: Long, val raw: ByteArray)

  private class SmpQueued(val fromC: Boolean, val raw: ByteArray)

  private class TestNode(val identity: MeshtasticLocalIdentity) {
    val secrets = MemorySecrets()
    val radio = TestRadio()
    val router = TransportRouter()
    val bindings = PopopxMeshtasticBindingStore(secrets)
    val offlineQueue = PopopxOfflineQueue.inMemory()
    val dedup = PopopxSharedMessageDeduplicator.inMemory(maxAgeSeconds = 24L * 60L * 60L, maxCount = 1024)
    val storage = InMemoryCrossTransportRouteStorage()
    val settings = PopopxMeshtasticSettings(PropertiesSettings(Properties()) { })
    val receipts = CrossTransportReceiptTracker()
    val deliveries = CopyOnWriteArrayList<Pair<Long, ChatItem>>()
    val smpSends = CopyOnWriteArrayList<SmpSend>()
    val crossSends = CopyOnWriteArrayList<Pair<String, String>>()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var runtime: PopopxMeshtasticRuntime

    init {
      secrets.set(
        identity.privateKey,
        PopopxMeshtasticSecretKeys.IDENTITY_SERVICE,
        PopopxMeshtasticSecretKeys.IDENTITY_ACCOUNT,
      )
    }
  }

  private class Cluster {
    val clock = AtomicLong(System.currentTimeMillis())
    val cabinKeyA = "a1".repeat(32)
    val cabinKeyB = "b2".repeat(32)
    val bCabin = AtomicBoolean(true)
    @Volatile var nearbyBridgeKey: String? = cabinKeyB
    val smpQueue = ArrayDeque<SmpQueued>()
    val cDownlinkSource = InMemoryCrossTransportSmpDownlinkSource()
    val a = TestNode(MeshtasticLocalIdentity.generate())
    val b = TestNode(MeshtasticLocalIdentity.generate())
    val c = TestNode(MeshtasticLocalIdentity.generate())
    val d = TestNode(MeshtasticLocalIdentity.generate())
    private var nextInboundPacketId = 700L

    init {
      requireNotNull(
        a.bindings.bind(
          A_CONTACT_D,
          4004L,
          "D",
          d.identity.publicKeyHex,
          verifiedAtMs = clock.get(),
        )
      )
      requireNotNull(
        c.bindings.bind(
          C_CONTACT_D,
          4004L,
          "D",
          d.identity.publicKeyHex,
          verifiedAtMs = clock.get(),
        )
      )
      requireNotNull(
        d.bindings.bind(
          D_CONTACT_A,
          1001L,
          "A",
          a.identity.publicKeyHex,
          verifiedAtMs = clock.get(),
        )
      )

      b.radio.connectAs(B_NODE_ID, 80, notify = false)
      c.radio.connectAs(C_NODE_ID, 80, notify = false)
      c.router.forceOnlineForTest(true)
      d.router.forceOnlineForTest(true)

      a.runtime = createRuntime(
        node = a,
        whitelist = CrossTransportWhitelist(),
        networkOnline = { false },
        cabinBleAvailable = { true },
        nearbyBridgePeer = { nearbyBridgeKey },
        smpSender = { _, _ -> false },
        crossSender = { target, carrier ->
          a.crossSends.add(target to carrier)
          if (target.trim().lowercase() == cabinKeyB) {
            b.runtime.handleCrossCabinBleCarrier(cabinKeyA, carrier)
          } else {
            false
          }
        },
      )
      b.runtime = createRuntime(
        node = b,
        crossBoundGatewayNodeId = C_NODE_ID,
        whitelist = CrossTransportWhitelist(
          allowedCabinBleIdentities = setOf(cabinKeyA),
          allowedGatewayNodeIds = setOf(C_NODE_ID),
          allowedSmpContactIds = emptySet(),
        ),
        networkOnline = { false },
        cabinBleAvailable = { bCabin.get() },
        nearbyBridgePeer = { null },
        smpSender = { _, _ -> false },
        crossSender = { target, carrier ->
          b.crossSends.add(target to carrier)
          if (target.trim().lowercase() == cabinKeyA) {
            a.runtime.handleCrossCabinBleCarrier(cabinKeyB, carrier)
          } else {
            false
          }
        },
      )
      c.runtime = createRuntime(
        node = c,
        whitelist = CrossTransportWhitelist(
          allowedCabinBleIdentities = emptySet(),
          allowedGatewayNodeIds = setOf(B_NODE_ID),
          allowedSmpContactIds = setOf(C_CONTACT_D),
        ),
        networkOnline = { true },
        cabinBleAvailable = { false },
        nearbyBridgePeer = { null },
        smpSender = { contactId, raw ->
          c.smpSends.add(SmpSend(contactId, raw.copyOf()))
          synchronized(smpQueue) { smpQueue.addLast(SmpQueued(fromC = true, raw = raw.copyOf())) }
          true
        },
        crossSender = { target, carrier ->
          c.crossSends.add(target to carrier)
          false
        },
      )
      d.runtime = createRuntime(
        node = d,
        whitelist = CrossTransportWhitelist(),
        networkOnline = { true },
        cabinBleAvailable = { false },
        nearbyBridgePeer = { null },
        smpSender = { contactId, raw ->
          d.smpSends.add(SmpSend(contactId, raw.copyOf()))
          synchronized(smpQueue) { smpQueue.addLast(SmpQueued(fromC = false, raw = raw.copyOf())) }
          true
        },
        crossSender = { target, carrier ->
          d.crossSends.add(target to carrier)
          false
        },
      )

      check(b.runtime.setCrossBridgeEnabled(true))
      check(c.runtime.setGatewayEnabled(true))
    }

    private fun createRuntime(
      node: TestNode,
      crossBoundGatewayNodeId: Long? = null,
      whitelist: CrossTransportWhitelist,
      networkOnline: () -> Boolean,
      cabinBleAvailable: () -> Boolean,
      nearbyBridgePeer: suspend () -> String?,
      smpSender: suspend (Long, ByteArray) -> Boolean,
      crossSender: suspend (String, String) -> Boolean,
    ): PopopxMeshtasticRuntime = PopopxMeshtasticRuntime(
      radio = node.radio,
      router = node.router,
      bridge = BridgeRelayEngine(randomFraction = { 0.0 }),
      settings = node.settings,
      bindings = node.bindings,
      identityStore = PopopxMeshtasticIdentityStore(node.secrets),
      offlineQueue = node.offlineQueue,
      dedup = node.dedup,
      messageRouter = PopopxMessageRouter(
        queue = PopopxOfflineQueue.inMemory(),
        online = { false },
        membershipAllows = { false },
        contactDeleted = { false },
      ),
      nowMillis = { clock.get() },
      crossRouteStorage = node.storage,
      bleBridgeRouteTable = BleBridgeRouteTable(node.storage, { clock.get() }),
      smpGatewayRouteTable = SmpGatewayRouteTable(node.storage, { clock.get() }),
      crossBoundGatewayNodeId = crossBoundGatewayNodeId,
      crossSmpDownlinkSource = cDownlinkSource,
      smpCrossBridgeSender = smpSender,
      crossCarrierSender = crossSender,
      crossWhitelistProvider = { whitelist },
      nearbyBridgePeerProvider = nearbyBridgePeer,
      crossReceipts = node.receipts,
      deliverDirect = { contactId, item ->
        node.deliveries.add(contactId to item)
        true
      },
      networkOnlineProvider = networkOnline,
      cabinBleAvailableProvider = cabinBleAvailable,
      cabinBleFailedProvider = { false },
      recoveryFlush = {},
      scope = node.scope,
    )

    fun nextRadioPacketId(): Long = nextInboundPacketId++

    fun close() {
      for (node in listOf(a, b, c, d)) {
        node.runtime.stop()
        node.scope.cancel()
      }
    }
  }

  private fun clusterTest(block: suspend (Cluster) -> Unit) = runBlocking {
    val cluster = Cluster()
    try {
      block(cluster)
    } finally {
      cluster.close()
    }
  }

  private fun msgId(seed: Int): String =
    "00000000-0000-4000-8000-" + seed.toString().padStart(12, '0')

  private suspend fun deliverRadioCall(
    cluster: Cluster,
    sender: TestNode,
    destination: TestNode,
    call: TestRadio.SendCall,
  ): Boolean = destination.runtime.handleIncomingPacket(
    MeshtasticIncomingPacket(
      fromNodeId = sender.radio.status.value.myNodeId,
      toNodeId = call.targetNodeId,
      packetId = cluster.nextRadioPacketId(),
      channel = call.channel,
      portnum = MeshtasticPortNum.TEXT_MESSAGE_APP,
      payload = call.payload.copyOf(),
      rxSnrDb = 5.5f,
      rxTimeEpochSeconds = null,
      hopLimit = call.hopLimit,
    )
  )

  private suspend fun drainSmpOne(cluster: Cluster): Boolean {
    val queued = synchronized(cluster.smpQueue) { cluster.smpQueue.pollFirst() } ?: return false
    val carrier = PopopxMeshtasticWire.encodeCrossCarrier(queued.raw)
    return if (queued.fromC) {
      cluster.d.runtime.handleInboundSmpCarrier(D_CONTACT_A, carrier)
    } else {
      cluster.c.runtime.handleInboundSmpCarrier(C_CONTACT_D, carrier)
    }
  }

  @Test
  fun runtimeUplinkReachesRecipientWithHopAckDeliveredAckDedupAndPersistentRoutes() = clusterTest { cluster ->
    val messageId = msgId(101)
    val text = "runtime uplink 三跳 ✓"
    val entry = PopopxOfflineQueueEntry(
      messageId = messageId,
      contactId = A_CONTACT_D,
      text = text,
      localItemId = PopopxOfflineQueue.localItemIdFor(messageId),
      createdAtMs = cluster.clock.get(),
    )
    assertTrue(cluster.a.offlineQueue.enqueue(entry, cluster.clock.get()))
    val prepared = assertNotNull(cluster.a.runtime.originateCrossUplink(A_CONTACT_D, text, messageId))
    val tagAHex = MeshtasticBytes.bytesToHex(CrossTransportAddressing.aEphemeralTagForPublicKey(cluster.a.identity.publicKey))
    val routeAHex = CrossTransportAddressing.targetRouteHashHex(cluster.a.identity.publicKey)
    val routeDHex = CrossTransportAddressing.targetRouteHashHex(cluster.d.identity.publicKey)
    assertEquals(tagAHex, prepared.aEphemeralTagHex)
    assertEquals(routeDHex, prepared.targetRouteHashHex)
    assertEquals(CrossTransportReceiptStage.BLE_FORWARDED, cluster.a.receipts.stageFor(messageId))
    assertEquals(CrossTransportReceiptStage.BLE_FORWARDED, cluster.a.receipts.stageFor(prepared.msgUuidHex))

    val stateA = cluster.a.runtime.crossTransportState.value
    assertEquals(cluster.cabinKeyB, stateA.nearbyBridgeMeshKeyHex)
    assertTrue(stateA.nearbyBridgeAvailable)
    assertTrue(stateA.directOfflineBridgeActive)
    assertTrue(stateA.needsCrossHint)
    assertTrue(stateA.byteLimitIsCrossBridge)
    assertEquals(CrossTransportLimits.MAX_BRIDGE_TEXT_UTF8_BYTES, stateA.byteLimit)
    assertFalse(stateA.bridgeEnabled)
    assertTrue(cluster.a.radio.sends.isEmpty())
    assertEquals(listOf(cluster.cabinKeyB), cluster.a.crossSends.map { it.first })

    val bToC = assertNotNull(cluster.b.radio.popOutgoing())
    assertEquals(C_NODE_ID, bToC.targetNodeId)
    assertEquals(CrossTransportEnvelopeCodec.HEADER_BYTES + 16 + text.encodeToByteArray().size, bToC.payload.size)
    val forwardedUplink = assertNotNull(CrossTransportEnvelopeCodec.decode(bToC.payload))
    assertEquals(CrossTransportDirection.UPLINK, forwardedUplink.direction)
    assertEquals(2, forwardedUplink.hopTtl)
    assertEquals(tagAHex, forwardedUplink.aEphemeralTagHex)
    assertEquals(routeDHex, forwardedUplink.targetSmpRouteHashHex)
    assertEquals(prepared.msgUuidHex, forwardedUplink.msgUuidHex)
    assertNull(CrossTransportEnvelopeCodec.openText(cluster.b.identity, cluster.d.identity.publicKey, forwardedUplink))
    assertNull(CrossTransportEnvelopeCodec.openText(cluster.b.identity, cluster.a.identity.publicKey, forwardedUplink))
    assertEquals(cluster.cabinKeyA, cluster.b.runtime.bleBridgeRouteTable.lookupByTag(tagAHex, cluster.clock.get()))
    val stateB = cluster.b.runtime.crossBridge.snapshot()
    assertTrue(stateB.enabled)
    assertTrue(stateB.active)
    assertEquals(1, stateB.uplinkCount)
    assertNull(cluster.b.radio.popOutgoing())

    assertTrue(deliverRadioCall(cluster, cluster.b, cluster.c, bToC))
    val stateC = cluster.c.runtime.smpGateway.snapshot()
    assertTrue(stateC.active)
    assertEquals(1, stateC.uplinkCount)
    val cRoute = assertNotNull(cluster.c.runtime.smpGatewayRouteTable.lookup(tagAHex, cluster.clock.get()))
    assertEquals(B_NODE_ID, cRoute.gatewayNodeId)
    assertEquals(routeDHex, cRoute.returnRouteHashHex)
    val smpUplink = cluster.c.smpSends.single()
    assertEquals(C_CONTACT_D, smpUplink.contactId)
    val smpUplinkEnvelope = assertNotNull(CrossTransportEnvelopeCodec.decode(smpUplink.raw))
    assertEquals(CrossTransportDirection.UPLINK, smpUplinkEnvelope.direction)
    assertEquals(1, smpUplinkEnvelope.hopTtl)
    assertEquals(tagAHex, smpUplinkEnvelope.aEphemeralTagHex)
    assertEquals(routeDHex, smpUplinkEnvelope.targetSmpRouteHashHex)
    assertEquals(text, CrossTransportEnvelopeCodec.openText(cluster.d.identity, cluster.a.identity.publicKey, smpUplinkEnvelope))

    val cHopAckToB = assertNotNull(cluster.c.radio.popOutgoing())
    assertEquals(B_NODE_ID, cHopAckToB.targetNodeId)
    val hopAck = assertNotNull(CrossTransportEnvelopeCodec.decode(cHopAckToB.payload))
    assertEquals(CrossTransportDirection.HOP_ACK, hopAck.direction)
    assertEquals(3, hopAck.hopTtl)
    assertEquals(tagAHex, hopAck.aEphemeralTagHex)
    assertEquals(prepared.msgUuidHex, hopAck.msgUuidHex)
    assertTrue(deliverRadioCall(cluster, cluster.c, cluster.b, cHopAckToB))
    assertEquals(1, cluster.b.runtime.crossBridge.snapshot().relayedAckCount)
    assertEquals(cluster.cabinKeyA, cluster.b.crossSends.last().first)
    assertEquals(CrossTransportReceiptStage.LORA_RELAYED, cluster.a.receipts.stageFor(messageId))
    assertEquals(CrossTransportReceiptStage.LORA_RELAYED, cluster.a.receipts.stageFor(prepared.msgUuidHex))
    assertNull(cluster.b.radio.popOutgoing())

    assertTrue(drainSmpOne(cluster))
    val delivered = cluster.d.deliveries.single()
    assertEquals(D_CONTACT_A, delivered.first)
    assertEquals(text, delivered.second.text)
    assertEquals(messageId, delivered.second.meta.msgUuid)
    val dAck = cluster.d.smpSends.single()
    assertEquals(D_CONTACT_A, dAck.contactId)
    val dAckEnvelope = assertNotNull(CrossTransportEnvelopeCodec.decode(dAck.raw))
    assertEquals(CrossTransportDirection.DELIVERED_ACK, dAckEnvelope.direction)
    assertEquals(3, dAckEnvelope.hopTtl)
    assertEquals(tagAHex, dAckEnvelope.aEphemeralTagHex)
    assertEquals(routeAHex, dAckEnvelope.targetSmpRouteHashHex)

    assertTrue(drainSmpOne(cluster))
    assertEquals(1, cluster.c.runtime.smpGateway.snapshot().deliveredAckCount)
    val cDeliveredAckToB = assertNotNull(cluster.c.radio.popOutgoing())
    assertEquals(B_NODE_ID, cDeliveredAckToB.targetNodeId)
    val cDeliveredAck = assertNotNull(CrossTransportEnvelopeCodec.decode(cDeliveredAckToB.payload))
    assertEquals(CrossTransportDirection.DELIVERED_ACK, cDeliveredAck.direction)
    assertEquals(2, cDeliveredAck.hopTtl)
    assertEquals(tagAHex, cDeliveredAck.aEphemeralTagHex)
    assertEquals(routeAHex, cDeliveredAck.targetSmpRouteHashHex)
    assertTrue(deliverRadioCall(cluster, cluster.c, cluster.b, cDeliveredAckToB))
    assertEquals(2, cluster.b.runtime.crossBridge.snapshot().relayedAckCount)
    assertEquals(CrossTransportReceiptStage.PUBLIC_DELIVERED, cluster.a.receipts.stageFor(messageId))
    assertEquals(CrossTransportReceiptStage.PUBLIC_DELIVERED, cluster.a.receipts.stageFor(prepared.msgUuidHex))
    assertEquals(
      CrossTransportReceiptStage.PUBLIC_DELIVERED,
      cluster.a.receipts.stageFor(assertNotNull(MeshtasticBytes.uuidStringFromBytes16(prepared.msgUuid))),
    )
    val queueEntry = assertNotNull(cluster.a.offlineQueue.entry(messageId))
    assertEquals(PopopxOfflinePhase.DELIVERED, queueEntry.phase)
    assertTrue(queueEntry.bleDelivered)
    assertFalse(queueEntry.pendingSmp)
    assertNull(cluster.b.radio.popOutgoing())

    val bSendsBefore = cluster.b.radio.sends.size
    assertFalse(cluster.b.runtime.handleCrossCabinBleCarrier(cluster.cabinKeyA, prepared.carrierText))
    val stateAfterDuplicate = cluster.b.runtime.crossBridge.snapshot()
    assertEquals(1, stateAfterDuplicate.duplicateCount)
    assertEquals(CrossTransportRejectReason.DUPLICATE, stateAfterDuplicate.lastRejectReason)
    assertEquals(bSendsBefore, cluster.b.radio.sends.size)
    assertNull(cluster.b.radio.popOutgoing())

    val cDuplicatesBefore = cluster.c.runtime.smpGateway.snapshot().duplicateCount
    val cSmpBefore = cluster.c.smpSends.size
    assertFalse(deliverRadioCall(cluster, cluster.b, cluster.c, bToC))
    assertEquals(cDuplicatesBefore + 1, cluster.c.runtime.smpGateway.snapshot().duplicateCount)
    assertEquals(cSmpBefore, cluster.c.smpSends.size)
    assertEquals(1, cluster.d.deliveries.size)
    assertNull(cluster.c.radio.popOutgoing())
    assertTrue(cluster.smpQueue.isEmpty())

    assertTrue(BleBridgeRouteTable.STORAGE_NAME in cluster.b.storage.snapshot().keys)
    val reloadedBle = BleBridgeRouteTable(cluster.b.storage, { cluster.clock.get() })
    assertEquals(cluster.cabinKeyA, reloadedBle.lookupByTag(tagAHex, cluster.clock.get()))
    assertTrue(SmpGatewayRouteTable.STORAGE_NAME in cluster.c.storage.snapshot().keys)
    val reloadedSmp = SmpGatewayRouteTable(cluster.c.storage, { cluster.clock.get() })
    val reloadedSmpEntry = assertNotNull(reloadedSmp.lookup(tagAHex, cluster.clock.get()))
    assertEquals(B_NODE_ID, reloadedSmpEntry.gatewayNodeId)
    assertEquals(routeDHex, reloadedSmpEntry.returnRouteHashHex)
    val expiredAt = cluster.clock.get() + CrossTransportLimits.ROUTE_TTL_MS + 1L
    assertNull(reloadedBle.lookupByTag(tagAHex, expiredAt))
    assertNull(reloadedSmp.lookup(tagAHex, expiredAt))
  }

  @Test
  fun runtimeBeaconThrottlingRegistersGatewayAndProactiveDownlinkAcksBackToOrigin() = clusterTest { cluster ->
    val t0 = cluster.clock.get()
    val tagAHex = MeshtasticBytes.bytesToHex(CrossTransportAddressing.aEphemeralTagForPublicKey(cluster.a.identity.publicKey))
    val routeAHex = CrossTransportAddressing.targetRouteHashHex(cluster.a.identity.publicKey)
    val routeDHex = CrossTransportAddressing.targetRouteHashHex(cluster.d.identity.publicKey)
    cluster.a.runtime.tick()
    assertEquals(1, cluster.a.crossSends.size)
    val (beaconTarget, beaconCarrier) = cluster.a.crossSends.single()
    assertEquals(cluster.cabinKeyB, beaconTarget)
    val beaconRaw = assertNotNull(PopopxMeshtasticWire.decodeCrossCarrier(beaconCarrier))
    assertEquals(CrossTransportEnvelopeCodec.HEADER_BYTES, beaconRaw.size)
    val beaconEnvelope = assertNotNull(CrossTransportEnvelopeCodec.decode(beaconRaw))
    assertEquals(CrossTransportDirection.PRESENCE_BEACON, beaconEnvelope.direction)
    assertEquals(3, beaconEnvelope.hopTtl)
    assertEquals(tagAHex, beaconEnvelope.aEphemeralTagHex)
    assertEquals(routeAHex, beaconEnvelope.targetSmpRouteHashHex)
    assertTrue(beaconEnvelope.ciphertext.isEmpty())
    assertEquals(t0, cluster.a.runtime.crossTransportState.value.lastPresenceBeaconAtMs)
    assertTrue(cluster.a.radio.sends.isEmpty())

    val bBeaconToC = assertNotNull(cluster.b.radio.popOutgoing())
    assertEquals(C_NODE_ID, bBeaconToC.targetNodeId)
    assertEquals(CrossTransportEnvelopeCodec.HEADER_BYTES, bBeaconToC.payload.size)
    val forwardedBeacon = assertNotNull(CrossTransportEnvelopeCodec.decode(bBeaconToC.payload))
    assertEquals(CrossTransportDirection.PRESENCE_BEACON, forwardedBeacon.direction)
    assertEquals(2, forwardedBeacon.hopTtl)
    assertEquals(tagAHex, forwardedBeacon.aEphemeralTagHex)
    assertEquals(cluster.cabinKeyA, cluster.b.runtime.bleBridgeRouteTable.lookupByTag(tagAHex, cluster.clock.get()))
    assertEquals(1, cluster.b.runtime.crossBridge.snapshot().beaconCount)
    assertTrue(deliverRadioCall(cluster, cluster.b, cluster.c, bBeaconToC))
    assertEquals(1, cluster.c.runtime.smpGateway.snapshot().beaconCount)
    val cBeaconRoute = assertNotNull(cluster.c.runtime.smpGatewayRouteTable.lookup(tagAHex, cluster.clock.get()))
    assertEquals(B_NODE_ID, cBeaconRoute.gatewayNodeId)
    assertEquals(routeAHex, cBeaconRoute.returnRouteHashHex)
    assertNull(cluster.b.radio.popOutgoing())

    cluster.a.runtime.tick()
    assertEquals(1, cluster.a.crossSends.size)
    assertNull(cluster.b.radio.popOutgoing())
    assertEquals(1, cluster.b.runtime.crossBridge.snapshot().beaconCount)
    assertEquals(1, cluster.c.runtime.smpGateway.snapshot().beaconCount)

    cluster.clock.addAndGet(CrossTransportLimits.PRESENCE_BEACON_INTERVAL_MS)
    val t1 = cluster.clock.get()
    cluster.a.runtime.tick()
    assertEquals(2, cluster.a.crossSends.size)
    assertEquals(t1, cluster.a.runtime.crossTransportState.value.lastPresenceBeaconAtMs)
    val secondBeaconToC = assertNotNull(cluster.b.radio.popOutgoing())
    assertEquals(
      CrossTransportDirection.PRESENCE_BEACON,
      assertNotNull(CrossTransportEnvelopeCodec.decode(secondBeaconToC.payload)).direction,
    )
    assertTrue(deliverRadioCall(cluster, cluster.b, cluster.c, secondBeaconToC))
    assertEquals(2, cluster.b.runtime.crossBridge.snapshot().beaconCount)
    assertEquals(2, cluster.c.runtime.smpGateway.snapshot().beaconCount)

    assertEquals(0, cluster.b.runtime.crossBridge.snapshot().uplinkCount)
    assertEquals(0, cluster.c.runtime.smpGateway.snapshot().uplinkCount)
    assertTrue(cluster.c.smpSends.isEmpty())
    assertTrue(cluster.a.deliveries.isEmpty())
    assertTrue(cluster.d.deliveries.isEmpty())
    assertTrue(cluster.d.smpSends.isEmpty())

    val messageId = msgId(121)
    val text = "proactive runtime"
    val uuid = MeshtasticBytes.uuid16FromMessageId(messageId)
    val downlinkRaw = assertNotNull(
      CrossTransportEnvelopeCodec.sealText(
        direction = CrossTransportDirection.DOWNLINK,
        identity = cluster.d.identity,
        peerPublicKey = cluster.a.identity.publicKey,
        msgUuid = uuid,
        aEphemeralTag = CrossTransportAddressing.aEphemeralTagForPublicKey(cluster.a.identity.publicKey),
        targetSmpRouteHash = CrossTransportAddressing.targetRouteHash(cluster.a.identity.publicKey),
        text = text,
        hopTtl = CrossTransportLimits.HOP_TTL_DEFAULT,
      )
    )
    cluster.cDownlinkSource.enqueue(
      CrossTransportSmpDownlinkItem(
        targetRouteHashHex = routeAHex,
        rawEnvelope = downlinkRaw,
        senderContactId = C_CONTACT_D,
      )
    )
    assertEquals(1, cluster.cDownlinkSource.pendingCount())
    cluster.c.runtime.tick()
    assertEquals(0, cluster.cDownlinkSource.pendingCount())
    assertEquals(1, cluster.c.runtime.smpGateway.snapshot().downlinkCount)
    assertTrue(cluster.c.smpSends.isEmpty())
    val downlinkToB = assertNotNull(cluster.c.radio.popOutgoing())
    assertEquals(B_NODE_ID, downlinkToB.targetNodeId)
    val cDownlink = assertNotNull(CrossTransportEnvelopeCodec.decode(downlinkToB.payload))
    assertEquals(CrossTransportDirection.DOWNLINK, cDownlink.direction)
    assertEquals(2, cDownlink.hopTtl)
    assertEquals(tagAHex, cDownlink.aEphemeralTagHex)
    assertEquals(routeAHex, cDownlink.targetSmpRouteHashHex)

    assertTrue(deliverRadioCall(cluster, cluster.c, cluster.b, downlinkToB))
    assertEquals(1, cluster.b.runtime.crossBridge.snapshot().downlinkCount)
    val delivered = cluster.a.deliveries.single()
    assertEquals(A_CONTACT_D, delivered.first)
    assertEquals(text, delivered.second.text)
    assertEquals(messageId, delivered.second.meta.msgUuid)
    assertEquals(0, cluster.c.runtime.smpGateway.snapshot().deliveredAckCount)
    val ackToC = assertNotNull(cluster.b.radio.popOutgoing())
    assertEquals(C_NODE_ID, ackToC.targetNodeId)
    val bAck = assertNotNull(CrossTransportEnvelopeCodec.decode(ackToC.payload))
    assertEquals(CrossTransportDirection.DELIVERED_ACK, bAck.direction)
    assertEquals(2, bAck.hopTtl)
    assertEquals(tagAHex, bAck.aEphemeralTagHex)
    assertEquals(routeDHex, bAck.targetSmpRouteHashHex)

    assertTrue(deliverRadioCall(cluster, cluster.b, cluster.c, ackToC))
    assertEquals(1, cluster.c.runtime.smpGateway.snapshot().deliveredAckCount)
    val cSmpAck = cluster.c.smpSends.single()
    assertEquals(C_CONTACT_D, cSmpAck.contactId)
    val cAck = assertNotNull(CrossTransportEnvelopeCodec.decode(cSmpAck.raw))
    assertEquals(CrossTransportDirection.DELIVERED_ACK, cAck.direction)
    assertEquals(1, cAck.hopTtl)
    assertEquals(tagAHex, cAck.aEphemeralTagHex)
    assertEquals(routeDHex, cAck.targetSmpRouteHashHex)

    assertTrue(drainSmpOne(cluster))
    assertEquals(CrossTransportReceiptStage.PUBLIC_DELIVERED, cluster.d.receipts.stageFor(messageId))
    assertEquals(CrossTransportReceiptStage.PUBLIC_DELIVERED, cluster.d.receipts.stageFor(MeshtasticBytes.bytesToHex(uuid)))
    assertTrue(cluster.d.smpSends.isEmpty())
    assertTrue(cluster.d.deliveries.isEmpty())
    assertEquals(0, cluster.cDownlinkSource.pendingCount())
    assertTrue(cluster.smpQueue.isEmpty())
    assertNull(cluster.a.radio.popOutgoing())
    assertNull(cluster.b.radio.popOutgoing())
    assertNull(cluster.c.radio.popOutgoing())
    assertNull(cluster.d.radio.popOutgoing())
    assertEquals(1, cluster.a.deliveries.size)
    assertEquals(1, cluster.c.smpSends.size)
  }

  @Test
  fun runtimeEnforces140ByteBoundaryAndBridgeActivationCapabilityGates() = clusterTest { cluster ->
    val a = cluster.a
    val b = cluster.b
    val tagAHex = MeshtasticBytes.bytesToHex(CrossTransportAddressing.aEphemeralTagForPublicKey(a.identity.publicKey))
    val routeDHex = CrossTransportAddressing.targetRouteHashHex(cluster.d.identity.publicKey)
    val maxAscii = "a".repeat(CrossTransportLimits.MAX_BRIDGE_TEXT_UTF8_BYTES)
    val maxCjk = "中".repeat(46)
    val chat = Chat.sampleData
    val cInfo = ChatInfo.Direct.sampleData

    assertNull(a.runtime.prepareCrossUplink(A_CONTACT_D, "", msgId(301)))
    assertNull(a.runtime.prepareCrossUplink(A_CONTACT_D, "a".repeat(141), msgId(302)))
    assertNull(a.runtime.prepareCrossUplink(A_CONTACT_D, "中".repeat(47), msgId(303)))
    assertNull(a.runtime.sendCrossTransportText(chat, cInfo, ""))
    assertNull(a.runtime.sendCrossTransportText(chat, cInfo, "a".repeat(141)))
    assertNull(a.runtime.sendCrossTransportText(chat, cInfo, "中".repeat(47)))
    assertTrue(a.offlineQueue.entries(cluster.clock.get()).isEmpty())
    assertTrue(a.radio.sends.isEmpty())
    assertTrue(a.crossSends.isEmpty())

    val maxPrepared = assertNotNull(a.runtime.prepareCrossUplink(A_CONTACT_D, maxAscii, msgId(304)))
    assertEquals(
      CrossTransportLimits.HEADER_BYTES + CrossTransportLimits.AEAD_TAG_BYTES + CrossTransportLimits.MAX_BRIDGE_TEXT_UTF8_BYTES,
      maxPrepared.rawEnvelope.size,
    )
    val maxEnvelope = assertNotNull(CrossTransportEnvelopeCodec.decode(maxPrepared.rawEnvelope))
    assertEquals(CrossTransportDirection.UPLINK, maxEnvelope.direction)
    assertEquals(3, maxEnvelope.hopTtl)
    assertEquals(CrossTransportLimits.MAX_BRIDGE_TEXT_UTF8_BYTES + CrossTransportLimits.AEAD_TAG_BYTES, maxEnvelope.ciphertext.size)
    assertEquals(maxAscii, CrossTransportEnvelopeCodec.openText(a.identity, cluster.d.identity.publicKey, maxEnvelope))
    assertNull(CrossTransportEnvelopeCodec.openText(b.identity, cluster.d.identity.publicKey, maxEnvelope))

    val cjkPrepared = assertNotNull(a.runtime.prepareCrossUplink(A_CONTACT_D, maxCjk, msgId(305)))
    assertEquals(CrossTransportLimits.HEADER_BYTES + CrossTransportLimits.AEAD_TAG_BYTES + 138, cjkPrepared.rawEnvelope.size)
    val cjkEnvelope = assertNotNull(CrossTransportEnvelopeCodec.decode(cjkPrepared.rawEnvelope))
    assertEquals(maxCjk, CrossTransportEnvelopeCodec.openText(a.identity, cluster.d.identity.publicKey, cjkEnvelope))

    val hintState = a.runtime.crossTransportState.value
    assertEquals(cluster.cabinKeyB, hintState.nearbyBridgeMeshKeyHex)
    assertTrue(hintState.nearbyBridgeAvailable)
    assertTrue(hintState.directOfflineBridgeActive)
    assertTrue(hintState.needsCrossHint)
    assertTrue(hintState.byteLimitIsCrossBridge)
    assertEquals(CrossTransportLimits.MAX_BRIDGE_TEXT_UTF8_BYTES, hintState.byteLimit)

    a.runtime.router.forceOnlineForTest(true)
    assertNull(a.runtime.prepareCrossUplink(A_CONTACT_D, maxAscii, msgId(306)))
    assertNull(a.runtime.sendCrossTransportText(chat, cInfo, maxAscii))
    assertTrue(a.offlineQueue.entries(cluster.clock.get()).isEmpty())
    a.runtime.router.forceOnlineForTest(false)

    cluster.nearbyBridgeKey = null
    a.runtime.tick()
    val noBridgeState = a.runtime.crossTransportState.value
    assertFalse(noBridgeState.nearbyBridgeAvailable)
    assertFalse(noBridgeState.needsCrossHint)
    assertFalse(noBridgeState.directOfflineBridgeActive)
    assertFalse(noBridgeState.byteLimitIsCrossBridge)
    assertEquals(MeshtasticLimits.MAX_TEXT_UTF8_BYTES, noBridgeState.byteLimit)
    assertNull(a.runtime.prepareCrossUplink(A_CONTACT_D, maxAscii, msgId(307)))
    assertTrue(a.crossSends.isEmpty())
    cluster.nearbyBridgeKey = cluster.cabinKeyB
    assertNotNull(a.runtime.prepareCrossUplink(A_CONTACT_D, maxAscii, msgId(308)))
    assertTrue(a.runtime.crossTransportState.value.needsCrossHint)

    val bRuntime = b.runtime
    val expectedCapabilities = setOf(CrossTransportLimits.LORA_BRIDGE_AVAILABLE)
    assertTrue(bRuntime.crossBridgeEnabled())
    assertTrue(bRuntime.crossBridge.snapshot().active)
    assertEquals(expectedCapabilities, bRuntime.crossAnnounceCapabilities())

    cluster.bCabin.set(false)
    bRuntime.refreshBridgeState()
    assertFalse(bRuntime.crossBridge.snapshot().active)
    assertFalse(bRuntime.crossBridge.snapshot().cabinBleAvailable)
    assertTrue(bRuntime.crossAnnounceCapabilities().isEmpty())
    cluster.bCabin.set(true)
    bRuntime.refreshBridgeState()
    assertTrue(bRuntime.crossBridge.snapshot().active)
    assertEquals(expectedCapabilities, bRuntime.crossAnnounceCapabilities())

    b.radio.connectAs(B_NODE_ID, batteryPercent = 19, notify = false)
    bRuntime.refreshBridgeState()
    val lowBattery = bRuntime.crossBridge.snapshot()
    assertTrue(lowBattery.lowBatteryPaused)
    assertFalse(lowBattery.active)
    assertEquals(19, lowBattery.batteryPercent)
    assertTrue(bRuntime.crossAnnounceCapabilities().isEmpty())
    b.radio.connectAs(B_NODE_ID, batteryPercent = 20, notify = false)
    bRuntime.refreshBridgeState()
    assertFalse(bRuntime.crossBridge.snapshot().lowBatteryPaused)
    assertTrue(bRuntime.crossBridge.snapshot().active)
    assertEquals(expectedCapabilities, bRuntime.crossAnnounceCapabilities())

    bRuntime.router.forceOnlineForTest(true)
    bRuntime.refreshBridgeState()
    assertTrue(bRuntime.crossBridge.snapshot().internetOnline)
    assertFalse(bRuntime.crossBridge.snapshot().active)
    assertTrue(bRuntime.crossAnnounceCapabilities().isEmpty())
    bRuntime.router.forceOnlineForTest(false)
    bRuntime.refreshBridgeState()
    assertTrue(bRuntime.crossBridge.snapshot().active)
    assertEquals(expectedCapabilities, bRuntime.crossAnnounceCapabilities())

    b.radio.setStatus(MeshtasticRadioStatus(), notify = false)
    bRuntime.refreshBridgeState()
    assertFalse(bRuntime.crossBridge.snapshot().radioConnected)
    assertFalse(bRuntime.crossBridge.snapshot().active)
    assertTrue(bRuntime.crossAnnounceCapabilities().isEmpty())
    b.radio.connectAs(B_NODE_ID, batteryPercent = 80, notify = false)
    bRuntime.refreshBridgeState()
    assertTrue(bRuntime.crossBridge.snapshot().active)
    assertEquals(expectedCapabilities, bRuntime.crossAnnounceCapabilities())

    val sendsBefore = b.radio.sends.size
    assertTrue(bRuntime.setCrossBridgeEnabled(false))
    assertFalse(bRuntime.crossBridge.snapshot().enabled)
    assertFalse(bRuntime.crossBridge.snapshot().active)
    assertTrue(bRuntime.crossAnnounceCapabilities().isEmpty())
    assertFalse(bRuntime.handleCrossCabinBleCarrier(cluster.cabinKeyA, maxPrepared.carrierText))
    assertEquals(CrossTransportRejectReason.DISABLED, bRuntime.crossBridge.snapshot().lastRejectReason)
    assertEquals(sendsBefore, b.radio.sends.size)
    assertNull(b.radio.popOutgoing())

    assertTrue(bRuntime.setCrossBridgeEnabled(true))
    assertTrue(bRuntime.crossBridge.snapshot().active)
    b.radio.connectAs(B_NODE_ID, batteryPercent = 19, notify = false)
    bRuntime.refreshBridgeState()
    assertFalse(bRuntime.handleCrossCabinBleCarrier(cluster.cabinKeyA, maxPrepared.carrierText))
    assertEquals(CrossTransportRejectReason.LOW_BATTERY, bRuntime.crossBridge.snapshot().lastRejectReason)
    assertEquals(sendsBefore, b.radio.sends.size)
    b.radio.connectAs(B_NODE_ID, batteryPercent = 80, notify = false)
    bRuntime.refreshBridgeState()
    assertTrue(bRuntime.crossBridge.snapshot().active)

    val oversizedRaw = maxPrepared.rawEnvelope.copyOf() + byteArrayOf(0x01)
    assertEquals(CrossTransportBridgeLimits.MAX_BRIDGE_ENVELOPE_BYTES + 1, oversizedRaw.size)
    assertNotNull(CrossTransportEnvelopeCodec.decode(oversizedRaw))
    val oversizedCarrier = PopopxMeshtasticWire.encodeCrossCarrier(oversizedRaw)
    assertFalse(bRuntime.handleCrossCabinBleCarrier(cluster.cabinKeyA, oversizedCarrier))
    assertEquals(CrossTransportRejectReason.TEXT_TOO_LONG, bRuntime.crossBridge.snapshot().lastRejectReason)
    assertEquals(sendsBefore, b.radio.sends.size)
    assertNull(b.radio.popOutgoing())

    assertTrue(bRuntime.handleCrossCabinBleCarrier(cluster.cabinKeyA, maxPrepared.carrierText))
    val uplinkCall = assertNotNull(b.radio.popOutgoing())
    assertEquals(C_NODE_ID, uplinkCall.targetNodeId)
    assertEquals(CrossTransportBridgeLimits.MAX_BRIDGE_ENVELOPE_BYTES, uplinkCall.payload.size)
    val forwarded = assertNotNull(CrossTransportEnvelopeCodec.decode(uplinkCall.payload))
    assertEquals(CrossTransportDirection.UPLINK, forwarded.direction)
    assertEquals(2, forwarded.hopTtl)
    assertEquals(tagAHex, forwarded.aEphemeralTagHex)
    assertEquals(routeDHex, forwarded.targetSmpRouteHashHex)
    assertEquals(maxPrepared.msgUuidHex, forwarded.msgUuidHex)
    assertEquals(sendsBefore + 1, b.radio.sends.size)
    assertEquals(1, bRuntime.crossBridge.snapshot().uplinkCount)
    assertNull(b.radio.popOutgoing())
  }

  @Test
  fun receiptTrackerIsMonotonicAcrossUuidAndMessageIdAliases() {
    val tracker = CrossTransportReceiptTracker()
    val id = msgId(401)
    val uuid = MeshtasticBytes.uuid16FromMessageId(id)
    val uuidHex = MeshtasticBytes.bytesToHex(uuid)
    val uuidString = assertNotNull(MeshtasticBytes.uuidStringFromBytes16(uuid))
    assertEquals(id, uuidString)

    assertTrue(tracker.mark(id, CrossTransportReceiptStage.BLE_FORWARDED))
    assertEquals(CrossTransportReceiptStage.BLE_FORWARDED, tracker.stageFor(id))
    assertEquals(CrossTransportReceiptStage.BLE_FORWARDED, tracker.stageFor(uuidHex))
    assertTrue(tracker.mark(uuid, stage = CrossTransportReceiptStage.PUBLIC_DELIVERED))
    assertEquals(CrossTransportReceiptStage.PUBLIC_DELIVERED, tracker.stageFor(id))
    assertEquals(CrossTransportReceiptStage.PUBLIC_DELIVERED, tracker.stageFor(uuidHex))
    assertEquals(CrossTransportReceiptStage.PUBLIC_DELIVERED, tracker.stageFor(uuidString))
    assertFalse(tracker.mark(id, CrossTransportReceiptStage.LORA_RELAYED))
    assertFalse(tracker.mark(id, CrossTransportReceiptStage.PUBLIC_DELIVERED))
    assertEquals(CrossTransportReceiptStage.PUBLIC_DELIVERED, tracker.stageFor(id))

    val second = msgId(402)
    val secondUuid = MeshtasticBytes.uuid16FromMessageId(second)
    assertTrue(tracker.mark(secondUuid, messageId = second, stage = CrossTransportReceiptStage.BLE_FORWARDED))
    assertEquals(CrossTransportReceiptStage.BLE_FORWARDED, tracker.stageFor(second))
    assertEquals(CrossTransportReceiptStage.BLE_FORWARDED, tracker.stageFor(MeshtasticBytes.bytesToHex(secondUuid)))
    assertTrue(tracker.mark(second, CrossTransportReceiptStage.LORA_RELAYED))
    assertEquals(CrossTransportReceiptStage.LORA_RELAYED, tracker.stageFor(second))
    assertEquals(2, tracker.snapshot().size)

    assertEquals(
      "abcdef0123456789abcdef0123456789",
      CrossTransportReceiptTracker.normalizeKey("ABCDEF01-2345-6789-ABCD-EF0123456789"),
    )
    assertEquals("plain", CrossTransportReceiptTracker.normalizeKey(" Plain "))
    assertFalse(tracker.mark("", CrossTransportReceiptStage.BLE_FORWARDED))
  }
}
