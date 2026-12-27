package chat.popopx.app.meshtastic

import chat.popopx.common.meshtastic.PopopxMeshtasticBindingStore
import chat.popopx.common.meshtastic.PopopxMeshtasticIdentityStore
import chat.popopx.common.meshtastic.PopopxMeshtasticRuntime
import chat.popopx.common.meshtastic.PopopxMeshtasticSecretKeys
import chat.popopx.common.meshtastic.PopopxMeshtasticSettings
import chat.popopx.common.meshtastic.PopopxMeshtasticWire
import chat.popopx.common.mesh.PopopxMeshSecretStoring
import chat.popopx.common.mesh.PopopxMessageRouter
import chat.popopx.common.mesh.PopopxOfflineQueue
import chat.popopx.common.mesh.PopopxSharedMessageDeduplicator
import chat.popopx.common.model.CIDirection
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.meshtastic.BridgeDirection
import chat.popopx.meshtastic.BridgeEnvelopeCodec
import chat.popopx.meshtastic.BridgeRejectReason
import chat.popopx.meshtastic.BridgeRelayEngine
import chat.popopx.meshtastic.BridgeTargetRoute
import chat.popopx.meshtastic.MeshtasticBridgeAckCodec
import chat.popopx.meshtastic.MeshtasticBytes
import chat.popopx.meshtastic.MeshtasticDirectMessageCodec
import chat.popopx.meshtastic.MeshtasticIncomingPacket
import chat.popopx.meshtastic.MeshtasticLocalIdentity
import chat.popopx.meshtastic.MeshtasticNearbyNode
import chat.popopx.meshtastic.MeshtasticPortNum
import chat.popopx.meshtastic.MeshtasticRadio
import chat.popopx.meshtastic.MeshtasticRadioListener
import chat.popopx.meshtastic.MeshtasticRadioState
import chat.popopx.meshtastic.MeshtasticRadioStatus
import chat.popopx.meshtastic.MeshtasticScanState
import chat.popopx.meshtastic.TransportChannel
import chat.popopx.meshtastic.TransportRecovery
import chat.popopx.meshtastic.TransportRouter
import chat.popopx.meshtastic.TransportSelectionMode
import com.russhwolf.settings.PropertiesSettings
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxMeshtasticRuntimeTest {
  private class MemorySecrets : PopopxMeshSecretStoring {
    val entries = LinkedHashMap<Pair<String, String>, ByteArray>()
    var failWrites = false

    override fun data(service: String, account: String): ByteArray? = entries[service to account]?.copyOf()

    override fun set(data: ByteArray, service: String, account: String): Boolean {
      if (failWrites) return false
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

  private class FakeMeshtasticRadio : MeshtasticRadio {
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

    val scanTimeouts = ArrayList<Long>()
    var stopScanCount = 0
    val connectCalls = ArrayList<String>()
    var disconnectCount = 0
    val sends = CopyOnWriteArrayList<SendCall>()
    var failSends = false
    private var listener: MeshtasticRadioListener? = null
    private var nextPacketId = 100L

    override fun scan(timeoutMs: Long) {
      scanTimeouts.add(timeoutMs)
    }

    override fun stopScan() {
      stopScanCount++
    }

    override fun connect(deviceAddress: String) {
      connectCalls.add(deviceAddress)
    }

    override fun disconnect() {
      disconnectCount++
    }

    override fun sendRawDataPacket(
      targetNodeId: Long,
      payload: ByteArray,
      wantAck: Boolean,
      channel: Int,
      hopLimit: Int,
    ): Long? {
      sends.add(SendCall(targetNodeId, payload.copyOf(), wantAck, channel, hopLimit))
      if (failSends) return null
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

    fun connectAs(
      myNodeId: Long = 9000L,
      batteryPercent: Int? = 80,
      notify: Boolean = true,
    ) {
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
  }

  private class Fixture(
    val radio: FakeMeshtasticRadio,
    val runtime: PopopxMeshtasticRuntime,
    val local: MeshtasticLocalIdentity,
    val bindings: PopopxMeshtasticBindingStore,
    val secrets: MemorySecrets,
    val dedup: PopopxSharedMessageDeduplicator,
    val settingsProperties: Properties,
    val clock: AtomicLong,
    val scope: CoroutineScope,
    val deliveryAttempts: MutableList<Pair<Long, ChatItem>>,
    val smpSends: MutableList<Pair<Long, ByteArray>>,
    val groupSends: MutableList<Pair<Long, ByteArray>>,
  )

  private fun newFixture(
    local: MeshtasticLocalIdentity = MeshtasticLocalIdentity.generate(),
    smpSender: suspend (Long, ByteArray) -> Boolean = { _, _ -> true },
    groupSender: suspend (Long, ByteArray) -> Boolean = { _, _ -> false },
    deliver: suspend (Long, ChatItem) -> Boolean = { _, _ -> true },
    trustedGroups: () -> Set<Long> = { setOf(555L) },
    networkOnline: () -> Boolean = { false },
    recoveryFlush: suspend (TransportRecovery) -> Unit = {},
    clockStart: Long = 1_700_000_000_000L,
  ): Fixture {
    val radio = FakeMeshtasticRadio()
    val secrets = MemorySecrets()
    secrets.set(
      local.privateKey,
      PopopxMeshtasticSecretKeys.IDENTITY_SERVICE,
      PopopxMeshtasticSecretKeys.IDENTITY_ACCOUNT,
    )
    val bindings = PopopxMeshtasticBindingStore(secrets)
    val settingsProperties = Properties()
    val settings = PopopxMeshtasticSettings(PropertiesSettings(settingsProperties) { })
    val dedup = PopopxSharedMessageDeduplicator.inMemory(maxAgeSeconds = 24L * 60L * 60L, maxCount = 1024)
    val deliveryAttempts = CopyOnWriteArrayList<Pair<Long, ChatItem>>()
    val smpSends = CopyOnWriteArrayList<Pair<Long, ByteArray>>()
    val groupSends = CopyOnWriteArrayList<Pair<Long, ByteArray>>()
    val clock = AtomicLong(clockStart)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val runtime = PopopxMeshtasticRuntime(
      radio = radio,
      router = TransportRouter(),
      bridge = BridgeRelayEngine(randomFraction = { 0.0 }),
      settings = settings,
      bindings = bindings,
      identityStore = PopopxMeshtasticIdentityStore(secrets),
      offlineQueue = PopopxOfflineQueue.inMemory(),
      dedup = dedup,
      messageRouter = PopopxMessageRouter(
        queue = PopopxOfflineQueue.inMemory(),
        online = { false },
        membershipAllows = { false },
        contactDeleted = { false },
      ),
      nowMillis = { clock.get() },
      deliverDirect = { contactId, item ->
        deliveryAttempts.add(contactId to item)
        deliver(contactId, item)
      },
      smpBridgeSender = { contactId, bytes ->
        smpSends.add(contactId to bytes.copyOf())
        smpSender(contactId, bytes)
      },
      smpGroupBridgeSender = { groupId, bytes ->
        groupSends.add(groupId to bytes.copyOf())
        groupSender(groupId, bytes)
      },
      trustedGroupIdsProvider = trustedGroups,
      networkOnlineProvider = networkOnline,
      cabinBleAvailableProvider = { false },
      cabinBleFailedProvider = { false },
      recoveryFlush = recoveryFlush,
      scope = scope,
    )
    return Fixture(
      radio = radio,
      runtime = runtime,
      local = local,
      bindings = bindings,
      secrets = secrets,
      dedup = dedup,
      settingsProperties = settingsProperties,
      clock = clock,
      scope = scope,
      deliveryAttempts = deliveryAttempts,
      smpSends = smpSends,
      groupSends = groupSends,
    )
  }

  private fun msgId(seed: Int): String = "00000000-0000-4000-8000-" + seed.toString().padStart(12, '0')

  private fun uuidFor(messageId: String): ByteArray = MeshtasticBytes.uuid16FromMessageId(messageId)

  private fun incoming(
    fromNodeId: Long,
    toNodeId: Long,
    payload: ByteArray,
    rxTimeEpochSeconds: Long? = null,
    packetId: Long = 1L,
  ): MeshtasticIncomingPacket = MeshtasticIncomingPacket(
    fromNodeId = fromNodeId,
    toNodeId = toNodeId,
    packetId = packetId,
    channel = 0,
    portnum = MeshtasticPortNum.TEXT_MESSAGE_APP,
    payload = payload,
    rxSnrDb = 5.5f,
    rxTimeEpochSeconds = rxTimeEpochSeconds,
    hopLimit = 3,
  )

  private suspend fun awaitAckCall(
    radio: FakeMeshtasticRadio,
    targetNodeId: Long,
    status: Int,
    msgUuid: ByteArray,
  ): FakeMeshtasticRadio.SendCall {
    var found: FakeMeshtasticRadio.SendCall? = null
    withTimeout(3_000L) {
      while (found == null) {
        found = radio.sends.firstOrNull { call ->
          call.targetNodeId == targetNodeId &&
            call.payload.size == MeshtasticBridgeAckCodec.PACKET_BYTES &&
            (call.payload[1].toInt() and 0xFF) == status &&
            call.payload.copyOfRange(2, 18).contentEquals(msgUuid)
        }
        if (found == null) delay(15L)
      }
    }
    return assertNotNull(found)
  }

  private fun tamperLast(bytes: ByteArray): ByteArray = bytes.copyOf().also {
    it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte()
  }

  @Test
  fun bindingStoreNormalizesPersistsReplacesAndReloads() {
    val secrets = MemorySecrets()
    val store = PopopxMeshtasticBindingStore(secrets)
    val alice = MeshtasticLocalIdentity.generate()
    val bob = MeshtasticLocalIdentity.generate()
    val carol = MeshtasticLocalIdentity.generate()

    val first = assertNotNull(store.bind(1L, 1001L, "  Node A  ", alice.publicKeyHex.uppercase(), verifiedAtMs = 123L))
    assertEquals(1L, first.contactId)
    assertEquals(1001L, first.nodeId)
    assertEquals("Node A", first.nodeAlias)
    assertEquals(alice.publicKeyHex, first.publicKeyHex)
    assertEquals(123L, first.verifiedAtMs)
    assertNotNull(store.bind(2L, 2002L, "Node B", bob.publicKeyHex, verifiedAtMs = 124L))
    assertEquals(listOf(1L, 2L), store.all().map { it.contactId })
    assertEquals(2002L, assertNotNull(store.byNodeId(2002L)).nodeId)
    assertNull(store.byNodeId(9999L))
    assertTrue(store.forContact(1L)!!.publicKeyHex == alice.publicKeyHex)

    val replacedContact = assertNotNull(store.bind(1L, 3003L, "A2", carol.publicKeyHex, verifiedAtMs = 125L))
    assertEquals(3003L, replacedContact.nodeId)
    assertNull(store.byNodeId(1001L))
    assertEquals(1L, assertNotNull(store.byNodeId(3003L)).contactId)

    val replacedNode = assertNotNull(store.bind(4L, 2002L, "B2", bob.publicKeyHex, verifiedAtMs = 126L))
    assertEquals(4L, replacedNode.contactId)
    assertNull(store.forContact(2L))
    assertEquals(4L, assertNotNull(store.byNodeId(2002L)).contactId)
    assertEquals(listOf(1L, 4L), store.all().map { it.contactId })

    val stored = assertNotNull(secrets.data(PopopxMeshtasticSecretKeys.BINDING_SERVICE, PopopxMeshtasticSecretKeys.BINDING_ACCOUNT))
    assertTrue(stored.isNotEmpty())
    val reloaded = PopopxMeshtasticBindingStore(secrets)
    assertEquals(listOf(1L, 4L), reloaded.all().map { it.contactId })
    assertEquals(3003L, reloaded.forContact(1L)?.nodeId)
    assertEquals(2002L, reloaded.forContact(4L)?.nodeId)
    assertFalse(reloaded.isCorrupt())

    assertNull(store.bind(0L, 5005L, "zero contact", alice.publicKeyHex))
    assertNull(store.bind(5L, 0L, "zero node", alice.publicKeyHex))
    assertNull(store.bind(5L, 5005L, "short", "abcd"))
    assertNull(store.bind(5L, 5005L, "bad hex", "g".repeat(64)))
    assertNull(store.bind(5L, 5005L, "odd", "a".repeat(63)))
    assertEquals(listOf(1L, 4L), store.all().map { it.contactId })

    assertTrue(store.remove(1L))
    assertTrue(store.remove(1L), "removing an absent contact is idempotent")
    assertNull(store.forContact(1L))
    assertEquals(listOf(4L), store.all().map { it.contactId })

    secrets.failWrites = true
    assertNull(store.bind(9L, 9009L, "fail", alice.publicKeyHex))
    assertNull(store.forContact(9L))
    assertFalse(store.remove(4L), "persist failure must keep the in-memory binding")
    assertEquals(4L, store.forContact(4L)?.contactId)
    secrets.failWrites = false
    assertTrue(store.remove(4L))
    assertTrue(store.all().isEmpty())
  }

  @Test
  fun bindingStoreHandlesCorruptAndInvalidStoredPayloads() {
    val secrets = MemorySecrets()
    val alice = MeshtasticLocalIdentity.generate()
    val bob = MeshtasticLocalIdentity.generate()
    secrets.set(
      "not-json".encodeToByteArray(),
      PopopxMeshtasticSecretKeys.BINDING_SERVICE,
      PopopxMeshtasticSecretKeys.BINDING_ACCOUNT,
    )
    val corruptStore = PopopxMeshtasticBindingStore(secrets)
    assertTrue(corruptStore.isCorrupt())
    assertTrue(corruptStore.all().isEmpty())
    assertNull(corruptStore.forContact(1L))
    assertNull(corruptStore.byNodeId(1001L))
    assertNotNull(corruptStore.bind(1L, 1001L, "recovered", alice.publicKeyHex, verifiedAtMs = 1L))
    corruptStore.reload()
    assertFalse(corruptStore.isCorrupt())
    assertEquals(1001L, corruptStore.forContact(1L)?.nodeId)
    corruptStore.clear()
    assertFalse(corruptStore.isCorrupt())
    assertTrue(corruptStore.all().isEmpty())
    assertNull(secrets.data(PopopxMeshtasticSecretKeys.BINDING_SERVICE, PopopxMeshtasticSecretKeys.BINDING_ACCOUNT))

    val payload = """
      {"schemaVersion":1,"extra":"ignored","bindings":[
        {"contactId":1,"nodeId":1001,"nodeAlias":"A","publicKeyHex":"${alice.publicKeyHex.uppercase()}","verifiedAtMs":5,"junk":1},
        {"contactId":1,"nodeId":2002,"nodeAlias":"dup contact","publicKeyHex":"${bob.publicKeyHex}"},
        {"contactId":2,"nodeId":1001,"nodeAlias":"dup node","publicKeyHex":"${bob.publicKeyHex}"},
        {"contactId":0,"nodeId":3003,"nodeAlias":"zero contact","publicKeyHex":"${bob.publicKeyHex}"},
        {"contactId":3,"nodeId":0,"nodeAlias":"zero node","publicKeyHex":"${bob.publicKeyHex}"},
        {"contactId":4,"nodeId":4004,"nodeAlias":"bad key","publicKeyHex":"zz"},
        {"contactId":5,"nodeId":5005,"nodeAlias":"valid","publicKeyHex":"  ${bob.publicKeyHex}  "}
      ]}
    """.trimIndent()
    secrets.set(
      payload.encodeToByteArray(),
      PopopxMeshtasticSecretKeys.BINDING_SERVICE,
      PopopxMeshtasticSecretKeys.BINDING_ACCOUNT,
    )
    val store = PopopxMeshtasticBindingStore(secrets)
    assertFalse(store.isCorrupt())
    assertEquals(listOf(1L, 5L), store.all().map { it.contactId })
    assertEquals(alice.publicKeyHex, store.forContact(1L)?.publicKeyHex)
    assertEquals(bob.publicKeyHex, store.forContact(5L)?.publicKeyHex)
    assertNull(store.byNodeId(2002L))

    assertNull(PopopxMeshtasticBindingStore.normalizePublicKeyHex(null))
    assertNull(PopopxMeshtasticBindingStore.normalizePublicKeyHex("  "))
    assertEquals("ab".repeat(32), PopopxMeshtasticBindingStore.normalizePublicKeyHex("AB".repeat(32)))
    assertNull(PopopxMeshtasticBindingStore.normalizePublicKeyHex("a".repeat(63)))
    assertNull(PopopxMeshtasticBindingStore.normalizePublicKeyHex("a".repeat(65)))
  }

  @Test
  fun identityStoreLoadsCreatesPersistsAndHandlesInvalidBlob() {
    val secrets = MemorySecrets()
    val store = PopopxMeshtasticIdentityStore(secrets)
    assertNull(store.load())
    val created = assertNotNull(store.loadOrCreate())
    assertEquals(32, created.privateKey.size)
    assertEquals(32, created.publicKey.size)
    val stored = assertNotNull(
      secrets.data(PopopxMeshtasticSecretKeys.IDENTITY_SERVICE, PopopxMeshtasticSecretKeys.IDENTITY_ACCOUNT)
    )
    assertTrue(stored.contentEquals(created.privateKey))
    val again = assertNotNull(store.loadOrCreate())
    assertEquals(created.privateKeyHex, again.privateKeyHex)
    assertEquals(created.publicKeyHex, again.publicKeyHex)
    val reloaded = PopopxMeshtasticIdentityStore(secrets).load()
    assertEquals(created.privateKeyHex, assertNotNull(reloaded).privateKeyHex)
    assertEquals(created.publicKeyHex, reloaded.publicKeyHex)

    secrets.set(
      ByteArray(31),
      PopopxMeshtasticSecretKeys.IDENTITY_SERVICE,
      PopopxMeshtasticSecretKeys.IDENTITY_ACCOUNT,
    )
    val invalidStore = PopopxMeshtasticIdentityStore(secrets)
    assertNull(invalidStore.load())
    val regenerated = assertNotNull(invalidStore.loadOrCreate())
    assertFalse(regenerated.privateKey.contentEquals(ByteArray(31)))
    assertEquals(32, assertNotNull(secrets.data(
      PopopxMeshtasticSecretKeys.IDENTITY_SERVICE,
      PopopxMeshtasticSecretKeys.IDENTITY_ACCOUNT,
    )).size)

    val failingSecrets = MemorySecrets().also { it.failWrites = true }
    val failingStore = PopopxMeshtasticIdentityStore(failingSecrets)
    val ephemeral = assertNotNull(failingStore.loadOrCreate())
    assertEquals(32, ephemeral.privateKey.size)
    assertNull(failingStore.load())
  }

  @Test
  fun settingsDefaultOffPersistAndWireCarrierRoundTrips() {
    val properties = Properties()
    val settings = PopopxMeshtasticSettings(PropertiesSettings(properties) { })
    assertEquals("chat.popopx.meshtastic.bridgeGatewayEnabled", PopopxMeshtasticSettings.GATEWAY_ENABLED_KEY)
    assertFalse(settings.gatewayEnabled())
    assertTrue(settings.setGatewayEnabled(true))
    assertTrue(settings.gatewayEnabled())
    assertTrue(PopopxMeshtasticSettings(PropertiesSettings(properties) { }).gatewayEnabled())
    assertTrue(settings.setGatewayEnabled(false))
    assertFalse(settings.gatewayEnabled())
    assertFalse(PopopxMeshtasticSettings(PropertiesSettings(properties) { }).gatewayEnabled())

    assertEquals("PPXMTRG1:", PopopxMeshtasticWire.BRIDGE_PREFIX)
    assertTrue(PopopxMeshtasticWire.isBridgeCarrier("  PPXMTRG1:abc  "))
    assertFalse(PopopxMeshtasticWire.isBridgeCarrier("hello PPXMTRG1:abc"))
    assertFalse(PopopxMeshtasticWire.isBridgeCarrier(""))
    val raw = byteArrayOf(0x00, 0x60, 0x61, 0xFF.toByte(), 0x01, 0x70)
    val carrier = PopopxMeshtasticWire.encodeBridgeCarrier(raw)
    assertTrue(carrier.startsWith("PPXMTRG1:"))
    assertTrue(assertNotNull(PopopxMeshtasticWire.decodeBridgeCarrier("  $carrier  ")).contentEquals(raw))
    assertNull(PopopxMeshtasticWire.decodeBridgeCarrier("PPXMTRG1:"))
    assertNull(PopopxMeshtasticWire.decodeBridgeCarrier("PPXMTRG1:!!!"))
    assertNull(PopopxMeshtasticWire.decodeBridgeCarrier("not-a-carrier"))
    assertNull(PopopxMeshtasticWire.decodeBridgeCarrier(""))
  }

  @Test
  fun runtimeReceivesDirectEncryptedTextWithMetadataAndRejectsInvalidPackets() = runBlocking {
    val fixture = newFixture()
    try {
      val sender = MeshtasticLocalIdentity.generate()
      assertNotNull(fixture.bindings.bind(1L, 1001L, "Alice Node", sender.publicKeyHex, verifiedAtMs = 10L))
      fixture.radio.connectAs(myNodeId = 9000L, notify = false)

      val messageId = msgId(1)
      val envelope = assertNotNull(
        MeshtasticDirectMessageCodec.encode(
          sender,
          fixture.local.publicKey,
          uuidFor(messageId),
          1001L,
          9000L,
          "hello from LoRa",
        )
      )
      val packet = incoming(1001L, 9000L, envelope, rxTimeEpochSeconds = 1_700_000_123L)
      assertTrue(fixture.runtime.handleIncomingPacket(packet))
      assertEquals(1, fixture.deliveryAttempts.size)
      val (contactId, item) = fixture.deliveryAttempts.single()
      assertEquals(1L, contactId)
      assertTrue(item.chatDir is CIDirection.DirectRcv)
      assertEquals("hello from LoRa", item.meta.itemText)
      assertEquals(messageId, item.meta.msgUuid)
      assertEquals(1_700_000_123_000L, item.meta.itemTs.toEpochMilliseconds())

      assertFalse(fixture.runtime.handleIncomingPacket(packet), "duplicate message uuid must be dropped")
      assertEquals(1, fixture.deliveryAttempts.size)

      fixture.clock.set(1_800_000_000_000L)
      val nowMessageId = msgId(2)
      val nowEnvelope = assertNotNull(
        MeshtasticDirectMessageCodec.encode(
          sender,
          fixture.local.publicKey,
          uuidFor(nowMessageId),
          1001L,
          9000L,
          "no rx time",
        )
      )
      assertTrue(fixture.runtime.handleIncomingPacket(incoming(1001L, 9000L, nowEnvelope, rxTimeEpochSeconds = 0L)))
      assertEquals(1_800_000_000_000L, fixture.deliveryAttempts.last().second.meta.itemTs.toEpochMilliseconds())
      assertEquals(nowMessageId, fixture.deliveryAttempts.last().second.meta.msgUuid)

      assertFalse(fixture.runtime.handleIncomingPacket(incoming(1001L, 1234L, envelope)), "packet for another node")
      assertFalse(fixture.runtime.handleIncomingPacket(incoming(1001L, 9000L, ByteArray(0))), "empty payload")
      assertFalse(
        fixture.runtime.handleIncomingPacket(incoming(1001L, 9000L, byteArrayOf(0x01, 0x02))),
        "unknown payload magic",
      )

      val stranger = MeshtasticLocalIdentity.generate()
      val strangerEnvelope = assertNotNull(
        MeshtasticDirectMessageCodec.encode(
          stranger,
          fixture.local.publicKey,
          uuidFor(msgId(3)),
          7777L,
          9000L,
          "unbound",
        )
      )
      assertFalse(fixture.runtime.handleIncomingPacket(incoming(7777L, 9000L, strangerEnvelope)))

      val tamperedEnvelope = tamperLast(
        assertNotNull(
          MeshtasticDirectMessageCodec.encode(
            sender,
            fixture.local.publicKey,
            uuidFor(msgId(4)),
            1001L,
            9000L,
            "tampered",
          )
        )
      )
      assertFalse(fixture.runtime.handleIncomingPacket(incoming(1001L, 9000L, tamperedEnvelope)))

      val wrongTargetEnvelope = assertNotNull(
        MeshtasticDirectMessageCodec.encode(
          sender,
          fixture.local.publicKey,
          uuidFor(msgId(5)),
          1001L,
          9999L,
          "wrong target",
        )
      )
      assertFalse(fixture.runtime.handleIncomingPacket(incoming(1001L, 9000L, wrongTargetEnvelope)))

      val wrongSourceEnvelope = assertNotNull(
        MeshtasticDirectMessageCodec.encode(
          sender,
          fixture.local.publicKey,
          uuidFor(msgId(6)),
          2002L,
          9000L,
          "wrong source",
        )
      )
      assertFalse(fixture.runtime.handleIncomingPacket(incoming(1001L, 9000L, wrongSourceEnvelope)))
      assertEquals(2, fixture.deliveryAttempts.size)
    } finally {
      fixture.scope.cancel()
    }
  }

  @Test
  fun runtimeReleasesDedupWhenDirectDeliveryFailsOrThrows() = runBlocking {
    val calls = AtomicInteger(0)
    val fixture = newFixture(
      deliver = { _, _ ->
        when (calls.incrementAndGet()) {
          1 -> false
          2 -> throw IllegalStateException("delivery boom")
          else -> true
        }
      }
    )
    try {
      val sender = MeshtasticLocalIdentity.generate()
      assertNotNull(fixture.bindings.bind(1L, 1001L, "Alice", sender.publicKeyHex))
      fixture.radio.connectAs(myNodeId = 9000L, notify = false)
      val messageId = msgId(11)
      val envelope = assertNotNull(
        MeshtasticDirectMessageCodec.encode(
          sender,
          fixture.local.publicKey,
          uuidFor(messageId),
          1001L,
          9000L,
          "retry direct",
        )
      )
      val packet = incoming(1001L, 9000L, envelope)

      assertFalse(fixture.runtime.handleIncomingPacket(packet))
      assertEquals(1, fixture.deliveryAttempts.size)
      assertFalse(fixture.dedup.contains(messageId), "failed delivery must release the dedup claim")

      assertFalse(fixture.runtime.handleIncomingPacket(packet), "throwing delivery is contained as false")
      assertEquals(2, fixture.deliveryAttempts.size)
      assertFalse(fixture.dedup.contains(messageId), "throwing delivery must release the dedup claim")

      assertTrue(fixture.runtime.handleIncomingPacket(packet))
      assertEquals(3, fixture.deliveryAttempts.size)
      assertTrue(fixture.dedup.contains(messageId))

      assertFalse(fixture.runtime.handleIncomingPacket(packet))
      assertEquals(3, fixture.deliveryAttempts.size)
    } finally {
      fixture.scope.cancel()
    }
  }

  @Test
  fun runtimeReceivesSmpBridgeCarrierUplinkDecryptsDedupsAndRejectsInvalid() = runBlocking {
    val fixture = newFixture()
    try {
      val sender = MeshtasticLocalIdentity.generate()
      val sender2 = MeshtasticLocalIdentity.generate()
      assertNotNull(fixture.bindings.bind(7L, 1001L, "A", sender.publicKeyHex))
      assertNotNull(fixture.bindings.bind(8L, 2002L, "B", sender2.publicKeyHex))

      val messageId = msgId(21)
      val envelope = assertNotNull(
        BridgeEnvelopeCodec.sealEnvelope(
          direction = BridgeDirection.UPLINK_TO_SMP,
          identity = sender,
          peerPublicKey = fixture.local.publicKey,
          msgUuid = uuidFor(messageId),
          sourceNodeId = 1001L,
          target = BridgeTargetRoute.SmpContact(7L),
          plaintext = "bridge uplink",
        )
      )
      val carrier = PopopxMeshtasticWire.encodeBridgeCarrier(assertNotNull(BridgeEnvelopeCodec.encode(envelope)))
      assertTrue(fixture.runtime.handleInboundSmpCarrier(99L, carrier))
      assertEquals(1, fixture.deliveryAttempts.size)
      val first = fixture.deliveryAttempts[0]
      assertEquals(7L, first.first)
      assertEquals("bridge uplink", first.second.meta.itemText)
      assertEquals(messageId, first.second.meta.msgUuid)
      assertEquals(fixture.clock.get(), first.second.meta.itemTs.toEpochMilliseconds())

      assertFalse(fixture.runtime.handleInboundSmpCarrier(12L, carrier))
      assertEquals(1, fixture.deliveryAttempts.size)

      val groupId = msgId(22)
      val groupEnvelope = assertNotNull(
        BridgeEnvelopeCodec.sealEnvelope(
          direction = BridgeDirection.UPLINK_TO_SMP,
          identity = sender2,
          peerPublicKey = fixture.local.publicKey,
          msgUuid = uuidFor(groupId),
          sourceNodeId = 2002L,
          target = BridgeTargetRoute.SmpGroup(555L),
          plaintext = "group uplink",
        )
      )
      val groupCarrier = PopopxMeshtasticWire.encodeBridgeCarrier(assertNotNull(BridgeEnvelopeCodec.encode(groupEnvelope)))
      assertTrue(fixture.runtime.handleInboundSmpCarrier(1L, groupCarrier))
      assertEquals(2, fixture.deliveryAttempts.size)
      assertEquals(8L, fixture.deliveryAttempts[1].first)
      assertEquals("group uplink", fixture.deliveryAttempts[1].second.meta.itemText)
      assertEquals(groupId, fixture.deliveryAttempts[1].second.meta.msgUuid)

      val loraTargetEnvelope = assertNotNull(
        BridgeEnvelopeCodec.sealEnvelope(
          direction = BridgeDirection.UPLINK_TO_SMP,
          identity = sender,
          peerPublicKey = fixture.local.publicKey,
          msgUuid = uuidFor(msgId(23)),
          sourceNodeId = 1001L,
          target = BridgeTargetRoute.LoraNode(9000L),
          plaintext = "wrong route",
        )
      )
      assertFalse(
        fixture.runtime.handleInboundSmpCarrier(
          7L,
          PopopxMeshtasticWire.encodeBridgeCarrier(assertNotNull(BridgeEnvelopeCodec.encode(loraTargetEnvelope))),
        )
      )

      val unboundEnvelope = assertNotNull(
        BridgeEnvelopeCodec.sealEnvelope(
          direction = BridgeDirection.UPLINK_TO_SMP,
          identity = sender,
          peerPublicKey = fixture.local.publicKey,
          msgUuid = uuidFor(msgId(24)),
          sourceNodeId = 3000L,
          target = BridgeTargetRoute.SmpContact(7L),
          plaintext = "unbound source",
        )
      )
      assertFalse(
        fixture.runtime.handleInboundSmpCarrier(
          7L,
          PopopxMeshtasticWire.encodeBridgeCarrier(assertNotNull(BridgeEnvelopeCodec.encode(unboundEnvelope))),
        )
      )

      val tamperedEnvelope = assertNotNull(
        BridgeEnvelopeCodec.sealEnvelope(
          direction = BridgeDirection.UPLINK_TO_SMP,
          identity = sender,
          peerPublicKey = fixture.local.publicKey,
          msgUuid = uuidFor(msgId(25)),
          sourceNodeId = 1001L,
          target = BridgeTargetRoute.SmpContact(7L),
          plaintext = "tampered cipher",
        )
      ).let { envelope -> envelope.copy(ciphertext = tamperLast(envelope.ciphertext)) }
      assertFalse(
        fixture.runtime.handleInboundSmpCarrier(
          7L,
          PopopxMeshtasticWire.encodeBridgeCarrier(assertNotNull(BridgeEnvelopeCodec.encode(tamperedEnvelope))),
        )
      )

      assertFalse(fixture.runtime.handleInboundSmpCarrier(7L, "PPXMTRG1:"))
      assertFalse(fixture.runtime.handleInboundSmpCarrier(7L, "not a carrier"))
      assertFalse(fixture.runtime.handleInboundSmpCarrier(7L, PopopxMeshtasticWire.encodeBridgeCarrier(ByteArray(10))))
      assertEquals(2, fixture.deliveryAttempts.size)
    } finally {
      fixture.scope.cancel()
    }
  }

  @Test
  fun runtimeReleasesBridgeDedupWhenUplinkDeliveryFails() = runBlocking {
    val calls = AtomicInteger(0)
    val fixture = newFixture(deliver = { _, _ -> calls.incrementAndGet() >= 2 })
    try {
      val sender = MeshtasticLocalIdentity.generate()
      assertNotNull(fixture.bindings.bind(7L, 1001L, "A", sender.publicKeyHex))
      val messageId = msgId(26)
      val envelope = assertNotNull(
        BridgeEnvelopeCodec.sealEnvelope(
          BridgeDirection.UPLINK_TO_SMP,
          sender,
          fixture.local.publicKey,
          uuidFor(messageId),
          1001L,
          BridgeTargetRoute.SmpContact(7L),
          "retry bridge",
        )
      )
      val carrier = PopopxMeshtasticWire.encodeBridgeCarrier(assertNotNull(BridgeEnvelopeCodec.encode(envelope)))
      assertFalse(fixture.runtime.handleInboundSmpCarrier(7L, carrier))
      assertEquals(1, fixture.deliveryAttempts.size)
      assertTrue(fixture.runtime.handleInboundSmpCarrier(7L, carrier))
      assertEquals(2, fixture.deliveryAttempts.size)
      assertFalse(fixture.runtime.handleInboundSmpCarrier(7L, carrier))
      assertEquals(2, fixture.deliveryAttempts.size)
    } finally {
      fixture.scope.cancel()
    }
  }

  @Test
  fun runtimeReceivesRelayedDownlinkEnvelopeOnLoraWithDedupAndTargetChecks() = runBlocking {
    val fixture = newFixture()
    try {
      val source = MeshtasticLocalIdentity.generate()
      assertNotNull(fixture.bindings.bind(5L, 1001L, "Source", source.publicKeyHex))
      fixture.radio.connectAs(myNodeId = 9000L, notify = false)

      val messageId = msgId(31)
      val envelope = assertNotNull(
        BridgeEnvelopeCodec.sealEnvelope(
          BridgeDirection.DOWNLINK_TO_LORA,
          source,
          fixture.local.publicKey,
          uuidFor(messageId),
          1001L,
          BridgeTargetRoute.LoraNode(9000L),
          "downlink lora",
        )
      )
      val raw = assertNotNull(BridgeEnvelopeCodec.encode(envelope))
      val packet = incoming(7000L, 9000L, raw)
      assertTrue(fixture.runtime.handleIncomingPacket(packet))
      assertEquals(1, fixture.deliveryAttempts.size)
      assertEquals(5L, fixture.deliveryAttempts[0].first)
      assertEquals("downlink lora", fixture.deliveryAttempts[0].second.meta.itemText)
      assertEquals(messageId, fixture.deliveryAttempts[0].second.meta.msgUuid)
      assertEquals(fixture.clock.get(), fixture.deliveryAttempts[0].second.meta.itemTs.toEpochMilliseconds())

      assertFalse(fixture.runtime.handleIncomingPacket(packet))
      assertEquals(1, fixture.deliveryAttempts.size)

      assertFalse(fixture.runtime.handleIncomingPacket(incoming(7000L, 1234L, raw)))
      val wrongTargetRaw = assertNotNull(
        BridgeEnvelopeCodec.encode(
          assertNotNull(
            BridgeEnvelopeCodec.sealEnvelope(
              BridgeDirection.DOWNLINK_TO_LORA,
              source,
              fixture.local.publicKey,
              uuidFor(msgId(32)),
              1001L,
              BridgeTargetRoute.LoraNode(9999L),
              "wrong target",
            )
          )
        )
      )
      assertFalse(fixture.runtime.handleIncomingPacket(incoming(7000L, 9000L, wrongTargetRaw)))

      val unboundRaw = assertNotNull(
        BridgeEnvelopeCodec.encode(
          assertNotNull(
            BridgeEnvelopeCodec.sealEnvelope(
              BridgeDirection.DOWNLINK_TO_LORA,
              source,
              fixture.local.publicKey,
              uuidFor(msgId(33)),
              3000L,
              BridgeTargetRoute.LoraNode(9000L),
              "unbound",
            )
          )
        )
      )
      assertFalse(fixture.runtime.handleIncomingPacket(incoming(3000L, 9000L, unboundRaw)))

      val tamperedRaw = tamperLast(
        assertNotNull(
          BridgeEnvelopeCodec.encode(
            assertNotNull(
              BridgeEnvelopeCodec.sealEnvelope(
                BridgeDirection.DOWNLINK_TO_LORA,
                source,
                fixture.local.publicKey,
                uuidFor(msgId(34)),
                1001L,
                BridgeTargetRoute.LoraNode(9000L),
                "tampered",
              )
            )
          )
        )
      )
      assertFalse(fixture.runtime.handleIncomingPacket(incoming(7000L, 9000L, tamperedRaw)))

      val ackBytes = assertNotNull(
        MeshtasticBridgeAckCodec.encode(uuidFor(msgId(35)), MeshtasticBridgeAckCodec.STATUS_ACK)
      )
      assertTrue(fixture.runtime.handleIncomingPacket(incoming(7000L, 9000L, ackBytes)))
      val malformedAck = ackBytes.copyOf().also { it[1] = 2 }
      assertFalse(fixture.runtime.handleIncomingPacket(incoming(7000L, 9000L, malformedAck)))
      assertEquals(1, fixture.deliveryAttempts.size)
    } finally {
      fixture.scope.cancel()
    }
  }

  @Test
  fun runtimeGatewayRelaysWhitelistedUplinkAcksWithJitterAndHonorsGates() = runBlocking {
    val smpOk = AtomicBoolean(true)
    val fixture = newFixture(
      smpSender = { _, _ -> smpOk.get() },
      groupSender = { _, _ -> smpOk.get() },
      trustedGroups = { setOf(555L) },
    )
    try {
      val senderA = MeshtasticLocalIdentity.generate()
      val senderB = MeshtasticLocalIdentity.generate()
      assertNotNull(fixture.bindings.bind(7L, 1001L, "A", senderA.publicKeyHex))
      assertNotNull(fixture.bindings.bind(8L, 2002L, "B", senderB.publicKeyHex))
      fixture.radio.connectAs(myNodeId = 9000L, batteryPercent = 80, notify = false)
      assertFalse(fixture.runtime.gatewayEnabled())
      fixture.runtime.refreshBridgeState()
      assertFalse(fixture.runtime.bridgeState.value.active)
      fixture.runtime.router.forceOnlineForTest(true)
      assertTrue(fixture.runtime.setGatewayEnabled(true))
      fixture.runtime.refreshBridgeState()
      var bridge = fixture.runtime.bridgeState.value
      assertTrue(bridge.enabled)
      assertTrue(bridge.radioConnected)
      assertTrue(bridge.internetOnline)
      assertFalse(bridge.lowBatteryPaused)
      assertTrue(bridge.active)

      val msgUuid = uuidFor(msgId(41))
      val raw = assertNotNull(
        BridgeEnvelopeCodec.encode(
          assertNotNull(
            BridgeEnvelopeCodec.sealEnvelope(
              BridgeDirection.UPLINK_TO_SMP,
              senderA,
              senderB.publicKey,
              msgUuid,
              1001L,
              BridgeTargetRoute.SmpContact(7L),
              "relay contact",
            )
          )
        )
      )
      val packet = incoming(1001L, 9000L, raw)
      assertTrue(fixture.runtime.handleIncomingPacket(packet))
      assertEquals(1, fixture.smpSends.size)
      assertEquals(7L, fixture.smpSends[0].first)
      assertTrue(fixture.smpSends[0].second.contentEquals(raw))
      assertTrue(fixture.groupSends.isEmpty())
      bridge = fixture.runtime.bridgeState.value
      assertEquals(1, bridge.uplinkCount)
      assertEquals(1, bridge.ackSentCount)
      assertEquals(0, bridge.pendingAckCount)
      val ackCall = awaitAckCall(fixture.radio, 1001L, MeshtasticBridgeAckCodec.STATUS_ACK, msgUuid)
      assertFalse(ackCall.wantAck)
      assertEquals(0, ackCall.channel)
      assertEquals(3, ackCall.hopLimit)

      assertFalse(fixture.runtime.handleIncomingPacket(packet))
      assertEquals(1, fixture.smpSends.size)

      val groupUuid = uuidFor(msgId(42))
      val groupRaw = assertNotNull(
        BridgeEnvelopeCodec.encode(
          assertNotNull(
            BridgeEnvelopeCodec.sealEnvelope(
              BridgeDirection.UPLINK_TO_SMP,
              senderB,
              senderA.publicKey,
              groupUuid,
              2002L,
              BridgeTargetRoute.SmpGroup(555L),
              "relay group",
            )
          )
        )
      )
      assertTrue(fixture.runtime.handleIncomingPacket(incoming(2002L, 9000L, groupRaw)))
      assertEquals(1, fixture.groupSends.size)
      assertEquals(555L, fixture.groupSends[0].first)
      assertTrue(fixture.groupSends[0].second.contentEquals(groupRaw))
      awaitAckCall(fixture.radio, 2002L, MeshtasticBridgeAckCodec.STATUS_ACK, groupUuid)

      val untrustedGroupRaw = assertNotNull(
        BridgeEnvelopeCodec.encode(
          assertNotNull(
            BridgeEnvelopeCodec.sealEnvelope(
              BridgeDirection.UPLINK_TO_SMP,
              senderB,
              senderA.publicKey,
              uuidFor(msgId(43)),
              2002L,
              BridgeTargetRoute.SmpGroup(556L),
              "untrusted group",
            )
          )
        )
      )
      assertFalse(fixture.runtime.handleIncomingPacket(incoming(2002L, 9000L, untrustedGroupRaw)))
      assertEquals(1, fixture.groupSends.size)

      val mismatchRaw = assertNotNull(
        BridgeEnvelopeCodec.encode(
          assertNotNull(
            BridgeEnvelopeCodec.sealEnvelope(
              BridgeDirection.UPLINK_TO_SMP,
              senderA,
              senderB.publicKey,
              uuidFor(msgId(44)),
              1001L,
              BridgeTargetRoute.SmpContact(7L),
              "source mismatch",
            )
          )
        )
      )
      assertFalse(fixture.runtime.handleIncomingPacket(incoming(2002L, 9000L, mismatchRaw)))
      assertEquals(1, fixture.smpSends.size)

      val unboundRaw = assertNotNull(
        BridgeEnvelopeCodec.encode(
          assertNotNull(
            BridgeEnvelopeCodec.sealEnvelope(
              BridgeDirection.UPLINK_TO_SMP,
              senderA,
              senderB.publicKey,
              uuidFor(msgId(45)),
              3000L,
              BridgeTargetRoute.SmpContact(7L),
              "unbound source",
            )
          )
        )
      )
      assertFalse(fixture.runtime.handleIncomingPacket(incoming(3000L, 9000L, unboundRaw)))
      assertEquals(1, fixture.smpSends.size)

      smpOk.set(false)
      val nakUuid = uuidFor(msgId(46))
      val nakRaw = assertNotNull(
        BridgeEnvelopeCodec.encode(
          assertNotNull(
            BridgeEnvelopeCodec.sealEnvelope(
              BridgeDirection.UPLINK_TO_SMP,
              senderA,
              senderB.publicKey,
              nakUuid,
              1001L,
              BridgeTargetRoute.SmpContact(7L),
              "smp failure",
            )
          )
        )
      )
      assertFalse(fixture.runtime.handleIncomingPacket(incoming(1001L, 9000L, nakRaw)))
      assertEquals(2, fixture.smpSends.size)
      val nakCall = awaitAckCall(fixture.radio, 1001L, MeshtasticBridgeAckCodec.STATUS_NAK, nakUuid)
      assertFalse(nakCall.wantAck)
      smpOk.set(true)

      fixture.radio.setStatus(fixture.radio.status.value.copy(batteryPercent = 19), notify = false)
      fixture.runtime.refreshBridgeState()
      assertTrue(fixture.runtime.bridgeState.value.lowBatteryPaused)
      assertFalse(fixture.runtime.bridgeState.value.active)
      val batteryUuid = uuidFor(msgId(47))
      val batteryRaw = assertNotNull(
        BridgeEnvelopeCodec.encode(
          assertNotNull(
            BridgeEnvelopeCodec.sealEnvelope(
              BridgeDirection.UPLINK_TO_SMP,
              senderA,
              senderB.publicKey,
              batteryUuid,
              1001L,
              BridgeTargetRoute.SmpContact(7L),
              "low battery",
            )
          )
        )
      )
      assertFalse(fixture.runtime.handleIncomingPacket(incoming(1001L, 9000L, batteryRaw)))
      assertEquals(BridgeRejectReason.LOW_BATTERY, fixture.runtime.bridgeState.value.lastRejectReason)
      assertEquals(2, fixture.smpSends.size)

      fixture.radio.setStatus(fixture.radio.status.value.copy(batteryPercent = 20), notify = false)
      fixture.runtime.refreshBridgeState()
      assertTrue(fixture.runtime.bridgeState.value.active)
      assertTrue(fixture.runtime.handleIncomingPacket(incoming(1001L, 9000L, batteryRaw)))
      assertEquals(3, fixture.smpSends.size)
      awaitAckCall(fixture.radio, 1001L, MeshtasticBridgeAckCodec.STATUS_ACK, batteryUuid)

      assertTrue(fixture.runtime.setGatewayEnabled(false))
      assertFalse(fixture.runtime.bridgeState.value.active)
      val disabledRaw = assertNotNull(
        BridgeEnvelopeCodec.encode(
          assertNotNull(
            BridgeEnvelopeCodec.sealEnvelope(
              BridgeDirection.UPLINK_TO_SMP,
              senderA,
              senderB.publicKey,
              uuidFor(msgId(48)),
              1001L,
              BridgeTargetRoute.SmpContact(7L),
              "disabled",
            )
          )
        )
      )
      assertFalse(fixture.runtime.handleIncomingPacket(incoming(1001L, 9000L, disabledRaw)))
      assertEquals(BridgeRejectReason.DISABLED, fixture.runtime.bridgeState.value.lastRejectReason)
      assertTrue(fixture.runtime.setGatewayEnabled(true))

      fixture.runtime.router.forceOnlineForTest(false)
      fixture.runtime.refreshBridgeState()
      assertFalse(fixture.runtime.bridgeState.value.active)
      val offlineRaw = assertNotNull(
        BridgeEnvelopeCodec.encode(
          assertNotNull(
            BridgeEnvelopeCodec.sealEnvelope(
              BridgeDirection.UPLINK_TO_SMP,
              senderA,
              senderB.publicKey,
              uuidFor(msgId(49)),
              1001L,
              BridgeTargetRoute.SmpContact(7L),
              "offline",
            )
          )
        )
      )
      assertFalse(fixture.runtime.handleIncomingPacket(incoming(1001L, 9000L, offlineRaw)))
      assertEquals(BridgeRejectReason.NOT_ACTIVE, fixture.runtime.bridgeState.value.lastRejectReason)
      assertEquals(3, fixture.smpSends.size)
    } finally {
      fixture.scope.cancel()
    }
  }

  @Test
  fun runtimeGatewayForwardsWhitelistedSmpDownlinkToLoraAndRejectsInvalidCarriers() = runBlocking {
    val fixture = newFixture(trustedGroups = { emptySet() })
    try {
      val source = MeshtasticLocalIdentity.generate()
      val target = MeshtasticLocalIdentity.generate()
      assertNotNull(fixture.bindings.bind(7L, 1001L, "A", source.publicKeyHex))
      assertNotNull(fixture.bindings.bind(8L, 2002L, "B", target.publicKeyHex))
      fixture.radio.connectAs(myNodeId = 9000L, batteryPercent = 80, notify = false)
      fixture.runtime.router.forceOnlineForTest(true)
      assertTrue(fixture.runtime.setGatewayEnabled(true))
      fixture.runtime.refreshBridgeState()
      assertTrue(fixture.runtime.bridgeState.value.active)

      val msgUuid = uuidFor(msgId(51))
      val envelope = assertNotNull(
        BridgeEnvelopeCodec.sealEnvelope(
          BridgeDirection.DOWNLINK_TO_LORA,
          source,
          target.publicKey,
          msgUuid,
          1001L,
          BridgeTargetRoute.LoraNode(2002L),
          "downlink to node",
        )
      )
      val raw = assertNotNull(BridgeEnvelopeCodec.encode(envelope))
      val carrier = PopopxMeshtasticWire.encodeBridgeCarrier(raw)
      assertTrue(fixture.runtime.handleInboundSmpCarrier(7L, carrier))
      assertEquals(1, fixture.radio.sends.size)
      val call = fixture.radio.sends.single()
      assertEquals(2002L, call.targetNodeId)
      assertTrue(call.payload.contentEquals(raw))
      assertTrue(call.wantAck)
      assertEquals(0, call.channel)
      assertEquals(3, call.hopLimit)
      assertEquals(1, fixture.runtime.bridgeState.value.downlinkCount)

      assertFalse(fixture.runtime.handleInboundSmpCarrier(7L, carrier))
      assertEquals(1, fixture.radio.sends.size)

      val otherContactRaw = assertNotNull(
        BridgeEnvelopeCodec.encode(
          assertNotNull(
            BridgeEnvelopeCodec.sealEnvelope(
              BridgeDirection.DOWNLINK_TO_LORA,
              source,
              target.publicKey,
              uuidFor(msgId(52)),
              1001L,
              BridgeTargetRoute.LoraNode(2002L),
              "other contact",
            )
          )
        )
      )
      assertFalse(fixture.runtime.handleInboundSmpCarrier(99L, PopopxMeshtasticWire.encodeBridgeCarrier(otherContactRaw)))
      assertEquals(1, fixture.radio.sends.size)

      val badTargetRaw = assertNotNull(
        BridgeEnvelopeCodec.encode(
          assertNotNull(
            BridgeEnvelopeCodec.sealEnvelope(
              BridgeDirection.DOWNLINK_TO_LORA,
              source,
              target.publicKey,
              uuidFor(msgId(53)),
              1001L,
              BridgeTargetRoute.LoraNode(9999L),
              "bad target",
            )
          )
        )
      )
      assertFalse(fixture.runtime.handleInboundSmpCarrier(7L, PopopxMeshtasticWire.encodeBridgeCarrier(badTargetRaw)))
      assertEquals(1, fixture.radio.sends.size)

      assertTrue(fixture.runtime.setGatewayEnabled(false))
      val disabledRaw = assertNotNull(
        BridgeEnvelopeCodec.encode(
          assertNotNull(
            BridgeEnvelopeCodec.sealEnvelope(
              BridgeDirection.DOWNLINK_TO_LORA,
              source,
              target.publicKey,
              uuidFor(msgId(54)),
              1001L,
              BridgeTargetRoute.LoraNode(2002L),
              "disabled",
            )
          )
        )
      )
      assertFalse(fixture.runtime.handleInboundSmpCarrier(7L, PopopxMeshtasticWire.encodeBridgeCarrier(disabledRaw)))
      assertEquals(1, fixture.radio.sends.size)
      assertEquals(BridgeRejectReason.DISABLED, fixture.runtime.bridgeState.value.lastRejectReason)

      assertFalse(fixture.runtime.handleInboundSmpCarrier(7L, "garbage"))

      assertTrue(fixture.runtime.setGatewayEnabled(true))
      fixture.radio.failSends = true
      val failRaw = assertNotNull(
        BridgeEnvelopeCodec.encode(
          assertNotNull(
            BridgeEnvelopeCodec.sealEnvelope(
              BridgeDirection.DOWNLINK_TO_LORA,
              source,
              target.publicKey,
              uuidFor(msgId(55)),
              1001L,
              BridgeTargetRoute.LoraNode(2002L),
              "send fails",
            )
          )
        )
      )
      assertFalse(fixture.runtime.handleInboundSmpCarrier(7L, PopopxMeshtasticWire.encodeBridgeCarrier(failRaw)))
      assertEquals(2, fixture.radio.sends.size)
      assertEquals(2002L, fixture.radio.sends.last().targetNodeId)
    } finally {
      fixture.scope.cancel()
    }
  }

  @Test
  fun runtimeWiresGuideScanConnectAndGatewayToggle() {
    val online = AtomicBoolean(false)
    val fixture = newFixture(networkOnline = { online.get() })
    try {
      fixture.radio.setStatus(MeshtasticRadioStatus(state = MeshtasticRadioState.IDLE), notify = false)
      fixture.runtime.start()
      assertFalse(fixture.runtime.routerState.value.meshtasticConnected)

      fixture.runtime.selectChannel(TransportChannel.MESHTASTIC)
      var state = fixture.runtime.routerState.value
      assertTrue(state.meshtasticGuideRequired)
      assertNotEquals(TransportChannel.MESHTASTIC, state.activeChannel)
      fixture.runtime.dismissMeshtasticGuide()
      assertFalse(fixture.runtime.routerState.value.meshtasticGuideRequired)
      fixture.runtime.selectChannel(TransportChannel.MESHTASTIC)
      assertTrue(fixture.runtime.routerState.value.meshtasticGuideRequired)

      fixture.runtime.scanNearbyRadio()
      assertEquals(listOf(10_000L), fixture.radio.scanTimeouts)
      fixture.runtime.scanNearbyRadio(2_500L)
      assertEquals(listOf(10_000L, 2_500L), fixture.radio.scanTimeouts)
      fixture.runtime.stopScan()
      assertEquals(1, fixture.radio.stopScanCount)
      fixture.runtime.connectRadio("   ")
      assertTrue(fixture.radio.connectCalls.isEmpty())
      fixture.runtime.connectRadio("AA:BB:CC:DD:EE:FF")
      assertEquals(listOf("AA:BB:CC:DD:EE:FF"), fixture.radio.connectCalls)

      fixture.radio.connectAs(myNodeId = 9000L, batteryPercent = 75, notify = true)
      state = fixture.runtime.routerState.value
      assertFalse(state.meshtasticGuideRequired)
      assertTrue(state.meshtasticConnected)
      assertEquals(TransportChannel.MESHTASTIC, state.activeChannel)
      assertEquals(TransportSelectionMode.MANUAL, state.mode)
      assertTrue(state.keepMeshtasticConnectionOpen)
      assertFalse(state.pending)
      assertFalse(state.showMeshtasticPrompt)

      assertFalse(fixture.runtime.gatewayEnabled())
      fixture.runtime.refreshBridgeState()
      var bridge = fixture.runtime.bridgeState.value
      assertFalse(bridge.enabled)
      assertTrue(bridge.radioConnected)
      assertFalse(bridge.active)
      assertTrue(fixture.runtime.setGatewayEnabled(true))
      assertTrue(fixture.runtime.gatewayEnabled())
      bridge = fixture.runtime.bridgeState.value
      assertTrue(bridge.enabled)
      assertFalse(bridge.active, "gateway requires internet online as well as a connected radio")
      assertTrue(fixture.runtime.setGatewayEnabled(false))
      assertFalse(fixture.runtime.gatewayEnabled())

      fixture.radio.setStatus(MeshtasticRadioStatus(state = MeshtasticRadioState.IDLE), notify = true)
      val afterDisconnect = fixture.runtime.routerState.value
      assertFalse(afterDisconnect.meshtasticConnected)
      assertFalse(afterDisconnect.keepMeshtasticConnectionOpen)
      assertEquals(TransportSelectionMode.AUTO, afterDisconnect.mode)
      assertNotEquals(TransportChannel.MESHTASTIC, afterDisconnect.activeChannel)
      assertTrue(afterDisconnect.pending)
      fixture.runtime.disconnectRadio()
      assertEquals(1, fixture.radio.disconnectCount)

      fixture.runtime.stop()
      fixture.radio.connectAs(myNodeId = 9000L, notify = true)
      assertFalse(fixture.runtime.routerState.value.meshtasticConnected)
    } finally {
      fixture.runtime.stop()
      fixture.scope.cancel()
    }
  }

  @Test
  fun runtimeSendDirectTextRejectsInvalidBoundariesBeforeQueueing() = runBlocking {
    val fixture = newFixture()
    try {
      val chat = Chat.sampleData
      val cInfo = ChatInfo.Direct.sampleData
      assertEquals(1L, cInfo.contact.contactId)
      val peer = MeshtasticLocalIdentity.generate()
      assertNotNull(fixture.bindings.bind(1L, 1001L, "Alice", peer.publicKeyHex))

      assertNull(fixture.runtime.sendDirectText(chat, cInfo, "hello"), "disconnected radio rejects")
      assertTrue(fixture.radio.sends.isEmpty())

      fixture.radio.connectAs(myNodeId = 9000L, batteryPercent = 80, notify = false)
      assertNull(fixture.runtime.sendDirectText(chat, cInfo, ""))
      assertNull(fixture.runtime.sendDirectText(chat, cInfo, "a".repeat(181)))
      assertNull(fixture.runtime.sendDirectText(chat, cInfo, "中".repeat(61)))
      assertTrue(fixture.radio.sends.isEmpty())

      assertTrue(fixture.bindings.remove(1L))
      assertNull(fixture.runtime.sendDirectText(chat, cInfo, "hello"), "missing binding rejects")
      assertTrue(fixture.radio.sends.isEmpty())
      assertNull(fixture.runtime.sendDirectText(chat, cInfo, "中".repeat(61)))
    } finally {
      fixture.scope.cancel()
    }
  }
}
