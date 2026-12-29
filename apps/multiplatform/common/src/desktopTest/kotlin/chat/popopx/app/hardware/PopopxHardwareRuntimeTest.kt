package chat.popopx.app.hardware

import chat.popopx.common.hardware.PopopxHardwareActiveRelayConfig
import chat.popopx.common.hardware.PopopxHardwareActiveRelayProvider
import chat.popopx.common.hardware.PopopxHardwareBleException
import chat.popopx.common.hardware.PopopxHardwareBleHost
import chat.popopx.common.hardware.PopopxHardwareBleLink
import chat.popopx.common.hardware.PopopxHardwareCodec
import chat.popopx.common.hardware.PopopxHardwareFailureReason
import chat.popopx.common.hardware.PopopxHardwareFriendRecord
import chat.popopx.common.hardware.PopopxHardwareNearbyPeripheral
import chat.popopx.common.hardware.PopopxHardwarePairResult
import chat.popopx.common.hardware.PopopxHardwareProvisionMapping
import chat.popopx.common.hardware.PopopxHardwareProvisionResult
import chat.popopx.common.hardware.PopopxHardwareRuntime
import chat.popopx.common.hardware.PopopxHardwareStore
import chat.popopx.common.hardware.HARDWARE_MIN_INBOUND_TIMESTAMP_MS
import chat.popopx.common.hardware.resolveHardwareInboundTimestamp
import chat.popopx.common.views.hardware.PopopxHardwareProvisionEntryState
import chat.popopx.common.views.hardware.popopxHardwareProvisionDialogConfigured
import chat.popopx.common.views.hardware.popopxHardwareProvisionEntryState
import chat.popopx.common.mesh.PopopxBridgeIncomingChats
import chat.popopx.common.mesh.PopopxMeshEnvelope
import chat.popopx.common.mesh.PopopxMeshSecretStoring
import chat.popopx.common.mesh.PopopxOfflineMessaging
import chat.popopx.common.mesh.PopopxOfflinePhase
import chat.popopx.common.mesh.PopopxOfflineQueue
import chat.popopx.common.mesh.PopopxSyntheticInboxMessage
import chat.popopx.common.mesh.PopopxSyntheticInboxStore
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.ChatController
import chat.popopx.common.model.Contact
import chat.popopx.common.model.LocalProfile
import chat.popopx.common.model.MsgReceiptStatus
import chat.popopx.common.model.SndCIStatusProgress
import chat.popopx.common.platform.LogLevel
import chat.popopx.common.platform.chatModel
import chat.popopx.meshtastic.hardware.PopopxHardwareBridgeCrypto
import chat.popopx.meshtastic.hardware.PopopxHardwareBridgeJson
import chat.popopx.meshtastic.hardware.PopopxHardwareBleFraming
import chat.popopx.meshtastic.hardware.PopopxHardwareControl
import chat.popopx.meshtastic.hardware.PopopxHardwareMeshLimits
import chat.popopx.meshtastic.hardware.PopopxHardwareMeshPacket
import chat.popopx.meshtastic.hardware.PopopxHardwareMeshType
import chat.popopx.meshtastic.hardware.PopopxHardwarePairingFrames
import chat.popopx.meshtastic.hardware.PopopxPairIdentity
import chat.popopx.meshtastic.hardware.PopopxPairLimits
import chat.popopx.meshtastic.hardware.PopopxPairProtocol
import chat.popopx.meshtastic.hardware.PopopxPairProvision
import chat.popopx.meshtastic.hardware.PopopxPairQr
import chat.popopx.meshtastic.hardware.PopopxPairRandom
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.datetime.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private val NODE_ISSUED_MS: ULong = 1_700_000_000_000UL
private val NODE_TTL_MS: ULong = 600_000UL
private const val TEST_NOW_MS: Long = 1_700_000_050_000L
private const val MTU: Int = 517

private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
  if (needle.isEmpty()) return true
  outer@ for (index in 0..haystack.size - needle.size) {
    for (offset in needle.indices) {
      if (haystack[index + offset] != needle[offset]) continue@outer
    }
    return true
  }
  return false
}

private fun flattenFrames(frames: List<ByteArray>): ByteArray {
  var size = 0
  for (frame in frames) size += frame.size
  val out = ByteArray(size)
  var offset = 0
  for (frame in frames) {
    frame.copyInto(out, offset)
    offset += frame.size
  }
  return out
}

private class RuntimeSecrets : PopopxMeshSecretStoring {
  private val items = LinkedHashMap<Pair<String, String>, ByteArray>()

  override fun data(service: String, account: String): ByteArray? =
    items[service to account]?.copyOf()

  override fun set(data: ByteArray, service: String, account: String): Boolean {
    items[service to account] = data.copyOf()
    return true
  }

  override fun remove(service: String, account: String): Boolean {
    items.remove(service to account)
    return true
  }

  override fun removeAll(service: String): Boolean {
    items.keys.removeAll { it.first == service }
    return true
  }

  fun putRaw(service: String, account: String, payload: String) {
    items[service to account] = payload.encodeToByteArray()
  }
}

private class NodeProvisionRecord(
  val provision: PopopxPairProvision,
  val senderPublic: ByteArray,
  val plaintext: ByteArray,
  val blobSize: Int,
  val wireFrames: List<ByteArray>,
  val channelKind: Int,
)

private class NodeBridgeRecord(
  val messageId: String,
  val plaintext: String,
  val senderPublic: ByteArray,
  val ciphertextSize: Int,
  val payload: ByteArray,
  val wireFrames: List<ByteArray>,
)

private class FakeLink(
  override val address: String,
  private val node: FakeNode,
  override val negotiatedMtu: Int? = MTU,
) : PopopxHardwareBleLink {
  private val channel = Channel<ByteArray>(Channel.UNLIMITED)
  override val frames: Flow<ByteArray> = channel.receiveAsFlow()
  val writes = CopyOnWriteArrayList<PopopxHardwareMeshPacket>()
  val writeFrames = CopyOnWriteArrayList<List<ByteArray>>()

  @Volatile var failWrites: Boolean = false
  @Volatile var closed: Boolean = false
  @Volatile var closeCount: Int = 0

  override suspend fun writePacket(packet: PopopxHardwareMeshPacket) {
    if (closed) throw PopopxHardwareBleException("link closed")
    if (failWrites) throw PopopxHardwareBleException("write failed")
    val frames = PopopxHardwareBleFraming.framesForWrite(packet, negotiatedMtu ?: MTU)
      ?: throw PopopxHardwareBleException("frame too large")
    writes.add(packet)
    writeFrames.add(frames)
    node.onPhonePacket(this, packet)
  }

  override fun close() {
    if (!closed) {
      closed = true
      closeCount += 1
    }
    channel.close()
  }

  fun deliver(packet: PopopxHardwareMeshPacket) {
    if (closed) return
    channel.trySend(packet.encode(padded = false))
  }
}

private class FakeHost(private val node: FakeNode) : PopopxHardwareBleHost {
  val devices = CopyOnWriteArrayList<PopopxHardwareNearbyPeripheral>().apply {
    add(PopopxHardwareNearbyPeripheral("AA:BB:CC:DD:EE:01", "POPOPX-RELAY", -40))
  }
  val scanCalls = AtomicInteger(0)
  @Volatile var lastScanTimeoutMs: Long? = null
  @Volatile var scanError: Throwable? = null
  val connectCalls = CopyOnWriteArrayList<String>()
  val connectErrors = ConcurrentHashMap<String, Throwable>()
  @Volatile var connectError: Throwable? = null
  @Volatile var connectDelayMs: Long = 0L
  @Volatile var onLinkCreated: ((FakeLink) -> Unit)? = null
  val links = CopyOnWriteArrayList<FakeLink>()
  @Volatile var latestLink: FakeLink? = null

  override suspend fun scan(timeoutMs: Long): List<PopopxHardwareNearbyPeripheral> {
    scanCalls.incrementAndGet()
    lastScanTimeoutMs = timeoutMs
    scanError?.let { throw it }
    return devices.toList()
  }

  override suspend fun connect(address: String): PopopxHardwareBleLink {
    connectCalls.add(address)
    if (connectDelayMs > 0L) delay(connectDelayMs)
    connectErrors[address]?.let { throw it }
    connectError?.let { throw it }
    val link = FakeLink(address, node)
    links.add(link)
    latestLink = link
    onLinkCreated?.invoke(link)
    return link
  }
}

private class FakeNode(
  val nodeId: String = "node-esp32-01",
  val caps: Int = PopopxPairLimits.CAP_ALL,
  val code: Long = 123456L,
  val issuedMs: ULong = NODE_ISSUED_MS,
  val ttlMs: ULong = NODE_TTL_MS,
  val nodeNowMs: ULong = NODE_ISSUED_MS + 120_000UL,
) {
  private val random = PopopxPairRandom(SecureRandom())
  val identity: PopopxPairIdentity = PopopxPairProtocol.identityGenerate(nodeId, random)
  val qr: PopopxPairQr = PopopxPairProtocol.qrCreate(identity, caps, code, issuedMs, ttlMs, random)
  val uri: String = PopopxPairProtocol.qrUri(qr)
  private val wrongSignerIdentity = PopopxPairProtocol.identityGenerate("node-wrong-signer", random)

  @Volatile var rejectAckSignature: Boolean = false
  @Volatile var silentPair: Boolean = false
  @Volatile var provisionReply: String? = "PROVISION_OK"
  @Volatile var corruptProvisionReplyBlob: Boolean = false
  @Volatile var provisionReplySignerWrong: Boolean = false
  @Volatile var silentProvision: Boolean = false
  @Volatile var onProvisionReceived: (() -> Unit)? = null
  @Volatile var autoBridgeAck: Boolean = false

  val hellos = CopyOnWriteArrayList<chat.popopx.meshtastic.hardware.PopopxPairHello>()
  val helloVerifyFailures = CopyOnWriteArrayList<String>()
  val provisions = CopyOnWriteArrayList<NodeProvisionRecord>()
  val bridges = CopyOnWriteArrayList<NodeBridgeRecord>()
  val incomingAckIds = CopyOnWriteArrayList<String>()
  val errors = CopyOnWriteArrayList<String>()

  fun onPhonePacket(link: FakeLink, packet: PopopxHardwareMeshPacket) {
    try {
      handlePhonePacket(link, packet)
    } catch (t: Throwable) {
      errors.add("${t::class.simpleName}: ${t.message}")
      throw t
    }
  }

  private fun handlePhonePacket(link: FakeLink, packet: PopopxHardwareMeshPacket) {
    when (packet.type) {
      PopopxHardwareMeshType.PAIRING_REQUEST.wireValue -> handlePairingRequest(link, packet)
      PopopxHardwareMeshType.MESH_BRIDGE.wireValue -> handleMeshBridge(link, packet)
      PopopxHardwareMeshType.DELIVERY_ACK.wireValue,
      PopopxHardwareMeshType.BRIDGED_ACK.wireValue,
      -> {
        val argument = PopopxHardwareControl.parse(packet.payload)?.argument ?: packet.payload
        val id = PopopxHardwareBridgeCrypto.normalizeMessageId(argument)?.toString(Charsets.UTF_8) ?: return
        incomingAckIds.add(id)
      }
      else -> Unit
    }
  }

  private fun handlePairingRequest(link: FakeLink, packet: PopopxHardwareMeshPacket) {
    val channel = PopopxHardwarePairingFrames.parseChannelPayload(packet.payload)
    if (channel != null) {
      if (channel.kind == 2) handleProvision(link, packet, channel.blob)
      return
    }
    val hello = PopopxPairProtocol.helloParse(packet.payload)
    try {
      PopopxPairProtocol.helloVerify(hello, qr, nodeNowMs)
    } catch (t: Throwable) {
      helloVerifyFailures.add(t.message ?: t::class.simpleName.orEmpty())
      return
    }
    hellos.add(hello)
    if (silentPair) return
    val ack = PopopxPairProtocol.ackBuild(identity, caps, qr.nonce, hello.phoneNonce, issuedMs + 5_000UL)
    val payload = if (rejectAckSignature) {
      ack.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() }
    } else {
      ack
    }
    link.deliver(
      PopopxHardwarePairingFrames.pairingAckPacket(
        senderId = PopopxHardwarePairingFrames.NODE_SENDER_ID,
        recipientId = packet.senderId,
        payload = payload,
        timestampSeconds = (issuedMs + 5_000UL).toLong() / 1000L,
      )
    )
  }

  private fun handleProvision(link: FakeLink, packet: PopopxHardwareMeshPacket, blob: ByteArray) {
    val opened = PopopxPairProtocol.channelOpen(identity.x25519Private, 2, blob)
    val decoded = PopopxPairProtocol.provisionDecode(opened.plaintext)
    val frames = link.writeFrames.lastOrNull()?.map { it.copyOf() } ?: emptyList()
    provisions.add(
      NodeProvisionRecord(
        provision = decoded,
        senderPublic = opened.senderPublic.copyOf(),
        plaintext = opened.plaintext.copyOf(),
        blobSize = blob.size,
        wireFrames = frames,
        channelKind = 2,
      )
    )
    onProvisionReceived?.invoke()
    if (silentProvision || link.closed) return
    val reply = provisionReply ?: return
    val sealed = PopopxPairProtocol.channelSeal(
      senderPrivate = if (provisionReplySignerWrong) wrongSignerIdentity.x25519Private else identity.x25519Private,
      recipientPublic = opened.senderPublic,
      kind = 2,
      plaintext = reply.encodeToByteArray(),
      random = random,
    )
    val replyBlob = if (corruptProvisionReplyBlob) {
      sealed.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() }
    } else {
      sealed
    }
    link.deliver(
      PopopxHardwarePairingFrames.pairingAckPacket(
        senderId = PopopxHardwarePairingFrames.NODE_SENDER_ID,
        recipientId = packet.senderId,
        payload = PopopxHardwarePairingFrames.channelPayload(2, replyBlob),
        timestampSeconds = (issuedMs + 10_000UL).toLong() / 1000L,
      )
    )
  }

  private fun handleMeshBridge(link: FakeLink, packet: PopopxHardwareMeshPacket) {
    val parsed = PopopxHardwareBridgeJson.parse(packet.payload) ?: return
    val opened = PopopxHardwareBridgeCrypto.open(
      identity.x25519Private,
      parsed.ciphertext,
      parsed.rawMessageId,
    )
    val id = PopopxHardwareBridgeCrypto.normalizeMessageId(parsed.rawMessageId)
      ?.toString(Charsets.UTF_8) ?: return
    val frames = link.writeFrames.lastOrNull()?.map { it.copyOf() } ?: emptyList()
    bridges.add(
      NodeBridgeRecord(
        messageId = id,
        plaintext = opened.plaintext.toString(Charsets.UTF_8),
        senderPublic = opened.senderPublicKey.copyOf(),
        ciphertextSize = parsed.ciphertext.size,
        payload = packet.payload.copyOf(),
        wireFrames = frames,
      )
    )
    if (autoBridgeAck) sendBridgeAck(link, id)
  }

  fun sendBridgeText(
    link: FakeLink,
    recipientPublic: ByteArray,
    messageId: String,
    text: String,
    senderPrivate: ByteArray = identity.x25519Private,
    senderId: ByteArray = PopopxHardwarePairingFrames.NODE_SENDER_ID,
  ): Int {
    val sealed = PopopxHardwareBridgeCrypto.seal(
      senderPrivate = senderPrivate,
      recipientPublic = recipientPublic,
      messageId = messageId.encodeToByteArray(),
      plaintext = text.encodeToByteArray(),
    )
    val payload = PopopxHardwareBridgeJson.encode(messageId, sealed)
    link.deliver(
      PopopxHardwareMeshPacket(
        type = PopopxHardwareMeshType.MESH_BRIDGE.wireValue,
        ttl = PopopxHardwareMeshLimits.HOP_TTL_DEFAULT,
        timestamp = nodeNowMs.toLong() / 1000L,
        senderId = senderId.copyOf(),
        recipientId = null,
        payload = payload,
      )
    )
    return sealed.size
  }

  fun sendBridgeAck(link: FakeLink, messageId: String, withPrefix: Boolean = true) {
    val payload = if (withPrefix) "BRIDGED_ACK:$messageId" else messageId
    link.deliver(
      PopopxHardwareMeshPacket(
        type = PopopxHardwareMeshType.BRIDGED_ACK.wireValue,
        ttl = PopopxHardwareMeshLimits.HOP_TTL_DEFAULT,
        timestamp = nodeNowMs.toLong() / 1000L,
        senderId = PopopxHardwarePairingFrames.NODE_SENDER_ID,
        recipientId = null,
        payload = payload.encodeToByteArray(),
      )
    )
  }
}

private class Fixture(
  val node: FakeNode = FakeNode(),
  val secrets: RuntimeSecrets = RuntimeSecrets(),
  pairTimeoutMs: Long = 1_000L,
  provisionTimeoutMs: Long = 1_000L,
  connectTimeoutMs: Long = 300L,
  activeRelayProvider: PopopxHardwareActiveRelayProvider = PopopxHardwareActiveRelayProvider {
    PopopxHardwareActiveRelayConfig(smpServers = emptyList(), xftpServers = emptyList())
  },
  private val chatsContext: ChatModel.ChatsContext = ChatModel.chatsContext,
) {
  val host = FakeHost(node)
  val store = PopopxHardwareStore(secrets = secrets, random = PopopxPairRandom(SecureRandom()))
  val queue = PopopxOfflineQueue.inMemory()
  val syntheticStore = PopopxSyntheticInboxStore.inMemory()
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  @Volatile var now: Long = TEST_NOW_MS
  val registeredFriends = CopyOnWriteArrayList<PopopxHardwareFriendRecord>()
  val delivered = CopyOnWriteArrayList<Pair<Long, ChatItem>>()

  val runtime = PopopxHardwareRuntime(
    store = store,
    offlineQueue = queue,
    syntheticStore = syntheticStore,
    nowMs = { now },
    random = PopopxPairRandom(SecureRandom()),
    contactRegistrar = { friend ->
      registeredFriends.add(friend)
      val hex = friend.x25519PublicHex
      PopopxBridgeIncomingChats.register(hex)
      PopopxBridgeIncomingChats.contactIdFor(hex)
    },
    deliverInbound = { contactId, item ->
      delivered.add(contactId to item)
      true
    },
    scope = scope,
    pairTimeoutMs = pairTimeoutMs,
    provisionTimeoutMs = provisionTimeoutMs,
    scanTimeoutMs = 50L,
    connectTimeoutMs = connectTimeoutMs,
    activeRelayProvider = activeRelayProvider,
    chatsContext = chatsContext,
  ).also {
    it.attachHost(host)
    it.start()
  }

  val identity: PopopxPairIdentity get() = assertNotNull(store.identity())

  suspend fun pair(
    uri: String = node.uri,
    code: String = node.code.toString(),
  ): PopopxHardwarePairResult = runtime.pair(uri, code)

  suspend fun awaitUntil(
    timeoutMs: Long = 3_000L,
    message: String = "condition",
    predicate: () -> Boolean,
  ) {
    try {
      withTimeout(timeoutMs) {
        while (!predicate()) delay(5L)
      }
    } catch (_: TimeoutCancellationException) {
      throw AssertionError("Timed out waiting for $message")
    }
  }

  suspend fun activeStatus(messageId: String): CIStatus? = withContext(Dispatchers.Main) {
    chatModel.chatsContext.chatItems.value
      .firstOrNull { it.id == PopopxOfflineQueue.localItemIdFor(messageId) }
      ?.meta
      ?.itemStatus
  }

  fun close() {
    runtime.disconnect()
    scope.cancel()
  }
}

class PopopxHardwareRuntimeTest {
  private fun runFixture(
    node: FakeNode = FakeNode(),
    secrets: RuntimeSecrets = RuntimeSecrets(),
    pairTimeoutMs: Long = 1_000L,
    provisionTimeoutMs: Long = 1_000L,
    connectTimeoutMs: Long = 300L,
    activeRelayProvider: PopopxHardwareActiveRelayProvider = PopopxHardwareActiveRelayProvider {
      PopopxHardwareActiveRelayConfig(smpServers = emptyList(), xftpServers = emptyList())
    },
    chatsContext: ChatModel.ChatsContext = ChatModel.chatsContext,
    block: suspend Fixture.() -> Unit,
  ) {
    PopopxBridgeIncomingChats.reset()
    val fixture = Fixture(
      node = node,
      secrets = secrets,
      pairTimeoutMs = pairTimeoutMs,
      provisionTimeoutMs = provisionTimeoutMs,
      connectTimeoutMs = connectTimeoutMs,
      activeRelayProvider = activeRelayProvider,
      chatsContext = chatsContext,
    )
    try {
      runBlocking { fixture.block() }
    } finally {
      fixture.close()
      PopopxBridgeIncomingChats.reset()
    }
  }

  private fun fillerFriend(index: Int): PopopxHardwareFriendRecord {
    val random = PopopxPairRandom(SecureRandom())
    val identity = PopopxPairProtocol.identityGenerate("fill-node-$index", random)
    val qr = PopopxPairProtocol.qrCreate(identity, PopopxPairLimits.CAP_ALL, 111111L, NODE_ISSUED_MS, NODE_TTL_MS, random)
    return PopopxHardwareFriendRecord.fromQr(
      qr = qr,
      pairedAtMs = TEST_NOW_MS,
      peripheralAddress = "FF:EE:DD:CC:BB:${index.toString(16).padStart(2, '0').uppercase()}",
    )
  }

  private fun sampleProvision(): PopopxPairProvision {
    val recipientKey = ByteArray(32) { (it + 1).toByte() }
    val endpoint = assertNotNull(PopopxHardwareProvisionMapping.parseEndpoint("smp://relay.example:5223/queue"))
    return PopopxPairProvision(smp = PopopxHardwareProvisionMapping.smpConfig(endpoint, recipientKey))
  }

  @Test
  fun inboundTimestampResolverFallsBackToLocalReceiveTimeBelow2020() {
    assertEquals(1_577_836_800_000L, HARDWARE_MIN_INBOUND_TIMESTAMP_MS)
    val received = 1_700_000_000_000L
    assertEquals(received, resolveHardwareInboundTimestamp(5_000L, received))
    assertEquals(received, resolveHardwareInboundTimestamp(HARDWARE_MIN_INBOUND_TIMESTAMP_MS - 1L, received))
    assertEquals(HARDWARE_MIN_INBOUND_TIMESTAMP_MS, resolveHardwareInboundTimestamp(HARDWARE_MIN_INBOUND_TIMESTAMP_MS, received))
    assertEquals(1_700_000_000_123L, resolveHardwareInboundTimestamp(1_700_000_000_123L, 1_600_000_000_000L))
    assertEquals(1L, resolveHardwareInboundTimestamp(0L, 0L))
  }

  @Test
  fun validatesQrCodeHostAndStoreBeforeContactingBluetooth() = runFixture {
    assertNull(runtime.validatePairingQr(node.uri))
    assertEquals(PopopxHardwareFailureReason.INVALID_QR, runtime.validatePairingQr("not-a-pair-uri"))
    val malformedResult = pair("popopx://pair?v=1&p=@@@", node.code.toString())
    assertEquals(PopopxHardwareFailureReason.INVALID_QR, malformedResult.failure)
    assertNull(malformedResult.friend)
    assertNull(malformedResult.contactId)

    val tamperedQr = node.qr.copy(
      signature = node.qr.signature.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() },
    )
    val tamperedUri = PopopxPairProtocol.qrUri(tamperedQr)
    assertEquals(PopopxHardwareFailureReason.INVALID_QR, runtime.validatePairingQr(tamperedUri))
    assertEquals(PopopxHardwareFailureReason.INVALID_QR, pair(tamperedUri).failure)

    val savedNow = now
    now = TEST_NOW_MS + NODE_TTL_MS.toLong() + 1L
    assertEquals(PopopxHardwareFailureReason.QR_EXPIRED, runtime.validatePairingQr(node.uri))
    assertEquals(PopopxHardwareFailureReason.QR_EXPIRED, pair().failure)
    now = TEST_NOW_MS - 100_000L
    assertEquals(PopopxHardwareFailureReason.QR_EXPIRED, runtime.validatePairingQr(node.uri))
    now = savedNow

    for (badCode in listOf("12345", "abcdef", "654321", "1234567")) {
      val result = pair(node.uri, badCode)
      assertEquals(PopopxHardwareFailureReason.INVALID_CODE, result.failure, "code=$badCode")
    }
    assertEquals(0, host.scanCalls.get())
    assertTrue(store.friends().isEmpty())

    runtime.attachHost(null)
    assertNull(runtime.validatePairingQr(node.uri))
    val noHost = pair()
    assertEquals(PopopxHardwareFailureReason.UNSUPPORTED, noHost.failure)
    assertEquals(0, host.scanCalls.get())
    assertEquals(0, host.connectCalls.size)
    assertTrue(node.hellos.isEmpty())
    assertTrue(node.errors.isEmpty(), node.errors.joinToString("\n"))
  }

  @Test
  fun mapsBluetoothScanConnectTimeoutAndCandidateOrdering() {
    runFixture {
      host.scanError = PopopxHardwareBleException("bluetooth off")
      val scanFailed = pair()
      assertEquals(PopopxHardwareFailureReason.BLUETOOTH_UNAVAILABLE, scanFailed.failure)
      assertEquals(1, host.scanCalls.get())
      assertEquals(50L, host.lastScanTimeoutMs)
      assertTrue(store.friends().isEmpty())
    }
    runFixture {
      host.devices.clear()
      val empty = pair()
      assertEquals(PopopxHardwareFailureReason.DEVICE_NOT_FOUND, empty.failure)
      assertEquals(1, host.scanCalls.get())
      assertTrue(host.connectCalls.isEmpty())
      assertTrue(store.friends().isEmpty())
    }
    runFixture(connectTimeoutMs = 120L) {
      val mappings = listOf(
        "adapter unavailable" to PopopxHardwareFailureReason.BLUETOOTH_UNAVAILABLE,
        "permission denied" to PopopxHardwareFailureReason.BLUETOOTH_UNAVAILABLE,
        "connect timed out" to PopopxHardwareFailureReason.TIMEOUT,
        "gatt error 133" to PopopxHardwareFailureReason.DISCONNECTED,
      )
      for ((message, expected) in mappings) {
        host.connectError = PopopxHardwareBleException(message)
        val result = pair()
        assertEquals(expected, result.failure, "message=$message")
        assertTrue(store.friends().isEmpty(), "message=$message")
        assertTrue(runtime.connectedNodeIds.value.isEmpty(), "message=$message")
        assertTrue(host.links.isEmpty(), "message=$message")
      }
      host.connectError = null
      host.connectDelayMs = 500L
      val timedOut = pair()
      assertEquals(PopopxHardwareFailureReason.TIMEOUT, timedOut.failure)
      assertTrue(store.friends().isEmpty())
      assertTrue(host.links.isEmpty())
    }
    runFixture {
      host.devices.clear()
      host.devices.add(PopopxHardwareNearbyPeripheral("AA:BB:CC:DD:EE:01", "POPOPX-RELAY", -70))
      host.devices.add(PopopxHardwareNearbyPeripheral("AA:BB:CC:DD:EE:02", "POPOPX-RELAY", -30))
      host.connectErrors["AA:BB:CC:DD:EE:02"] = PopopxHardwareBleException("gatt error 133")
      val result = pair()
      assertTrue(result.isSuccess, "nodeErrors=${node.errors} result=$result")
      assertEquals(
        listOf("AA:BB:CC:DD:EE:02", "AA:BB:CC:DD:EE:01"),
        host.connectCalls.toList(),
      )
      assertEquals("AA:BB:CC:DD:EE:01", result.friend?.peripheralAddress)
      assertEquals("AA:BB:CC:DD:EE:01", host.latestLink?.address)
      assertTrue(node.errors.isEmpty(), node.errors.joinToString("\n"))
    }
  }

  @Test
  fun pairScanSkipsPhoneAdvertisersSharingServiceUuid() = runFixture {
    val phoneAddress = "AA:BB:CC:DD:EE:41"
    val unnamedPhoneAddress = "AA:BB:CC:DD:EE:42"
    val boardAddress = "AA:BB:CC:DD:EE:43"
    host.devices.clear()
    host.devices.add(
      PopopxHardwareNearbyPeripheral(
        address = phoneAddress,
        name = "Elliot",
        rssi = -10,
        serviceUuids = listOf(PopopxHardwareMeshLimits.GATT_SERVICE_UUID),
      )
    )
    host.devices.add(
      PopopxHardwareNearbyPeripheral(
        address = unnamedPhoneAddress,
        name = null,
        rssi = -15,
        serviceUuids = listOf(PopopxHardwareMeshLimits.GATT_SERVICE_UUID.lowercase()),
      )
    )
    host.devices.add(
      PopopxHardwareNearbyPeripheral(
        address = boardAddress,
        name = PopopxHardwareMeshLimits.ADVERTISED_NAME,
        rssi = -70,
        serviceUuids = listOf(PopopxHardwareMeshLimits.GATT_SERVICE_UUID),
      )
    )
    val result = pair()
    assertTrue(result.isSuccess, "nodeErrors=${node.errors} result=$result")
    assertEquals(listOf(boardAddress), host.connectCalls.toList())
    assertFalse(phoneAddress in host.connectCalls)
    assertFalse(unnamedPhoneAddress in host.connectCalls)
    assertEquals(boardAddress, result.friend?.peripheralAddress)
    assertTrue(node.errors.isEmpty(), node.errors.joinToString("\n"))
  }

  @Test
  fun pairScanFailsWithoutConnectingWhenOnlyPhoneAdvertisersShareServiceUuid() = runFixture {
    val phoneAddress = "AA:BB:CC:DD:EE:44"
    host.devices.clear()
    host.devices.add(
      PopopxHardwareNearbyPeripheral(
        address = phoneAddress,
        name = "Elliot",
        rssi = -10,
        serviceUuids = listOf(PopopxHardwareMeshLimits.GATT_SERVICE_UUID),
      )
    )
    val result = pair()
    assertEquals(PopopxHardwareFailureReason.DEVICE_NOT_FOUND, result.failure)
    assertTrue(host.connectCalls.isEmpty())
    assertTrue(store.friends().isEmpty())
  }

  @Test
  fun pairScanAcceptsCachedTargetAddressWhenHardwareNameIsAbsent() = runFixture {
    val cachedAddress = "AA:BB:CC:DD:EE:51"
    val phoneAddress = "AA:BB:CC:DD:EE:52"
    assertTrue(store.upsertFriend(PopopxHardwareFriendRecord.fromQr(node.qr, TEST_NOW_MS, cachedAddress, "Old")))
    runtime.refreshFriends()
    host.devices.clear()
    host.devices.add(
      PopopxHardwareNearbyPeripheral(
        address = phoneAddress,
        name = "Elliot",
        rssi = -10,
        serviceUuids = listOf(PopopxHardwareMeshLimits.GATT_SERVICE_UUID),
      )
    )
    host.devices.add(
      PopopxHardwareNearbyPeripheral(
        address = cachedAddress,
        name = null,
        rssi = -80,
        serviceUuids = listOf(PopopxHardwareMeshLimits.GATT_SERVICE_UUID),
      )
    )
    val result = pair()
    assertTrue(result.isSuccess, "nodeErrors=${node.errors} result=$result")
    assertEquals(listOf(cachedAddress), host.connectCalls.toList())
    assertFalse(phoneAddress in host.connectCalls)
    assertEquals(cachedAddress, result.friend?.peripheralAddress)
    assertTrue(node.errors.isEmpty(), node.errors.joinToString("\n"))
  }

  @Test
  fun friendLimitAndCorruptStorageGateBeforeBluetooth() {
    runFixture {
      assertTrue(store.upsertFriend(PopopxHardwareFriendRecord.fromQr(node.qr, TEST_NOW_MS, null, "Old")))
      for (index in 1..7) assertTrue(store.upsertFriend(fillerFriend(index)))
      runtime.refreshFriends()
      assertEquals(8, store.friends().size)
      assertNull(runtime.validatePairingQr(node.uri))
      val updated = pair()
      assertTrue(updated.isSuccess, "nodeErrors=${node.errors} result=$updated")
      assertEquals(8, store.friends().size)
      val stored = assertNotNull(store.friend(node.nodeId))
      assertEquals("AA:BB:CC:DD:EE:01", stored.peripheralAddress)
      assertEquals(node.nodeId, stored.displayName)

      val otherNode = FakeNode(nodeId = "node-esp32-02")
      val scansBefore = host.scanCalls.get()
      assertEquals(PopopxHardwareFailureReason.FRIEND_LIMIT, runtime.validatePairingQr(otherNode.uri))
      val blocked = pair(otherNode.uri, otherNode.code.toString())
      assertEquals(PopopxHardwareFailureReason.FRIEND_LIMIT, blocked.failure)
      assertEquals(scansBefore, host.scanCalls.get())
      assertTrue(host.connectCalls.size == 1)
    }
    val corruptSecrets = RuntimeSecrets().apply {
      putRaw(PopopxHardwareStore.SERVICE, PopopxHardwareStore.ACCOUNT, "{")
    }
    runFixture(secrets = corruptSecrets) {
      assertTrue(runtime.storeCorrupt.value)
      assertEquals(PopopxHardwareFailureReason.STORAGE, runtime.validatePairingQr(node.uri))
      val result = pair()
      assertEquals(PopopxHardwareFailureReason.STORAGE, result.failure)
      assertEquals(0, host.scanCalls.get())
      assertTrue(store.friends().isEmpty())
    }
  }

  @Test
  fun handshakeRejectTimeoutAndWriteFailureCleanUpSessions() {
    runFixture(pairTimeoutMs = 150L) {
      node.rejectAckSignature = true
      val rejected = pair()
      assertEquals(PopopxHardwareFailureReason.HANDSHAKE_REJECTED, rejected.failure)
      assertNull(rejected.friend)
      assertNull(rejected.contactId)
      assertTrue(store.friends().isEmpty())
      assertTrue(runtime.friends.value.isEmpty())
      assertTrue(runtime.connectedNodeIds.value.isEmpty())
      assertTrue(registeredFriends.isEmpty())
      assertEquals(1, node.hellos.size)
      assertTrue(node.helloVerifyFailures.isEmpty())
      val link = assertNotNull(host.latestLink)
      assertTrue(link.closed)
      assertTrue(link.closeCount >= 1)
    }
    runFixture(pairTimeoutMs = 120L) {
      node.silentPair = true
      val timedOut = pair()
      assertEquals(PopopxHardwareFailureReason.TIMEOUT, timedOut.failure)
      assertTrue(store.friends().isEmpty())
      assertTrue(runtime.connectedNodeIds.value.isEmpty())
      assertEquals(1, node.hellos.size)
      val link = assertNotNull(host.latestLink)
      assertTrue(link.closed)
    }
    runFixture {
      host.onLinkCreated = { it.failWrites = true }
      val failed = pair()
      assertEquals(PopopxHardwareFailureReason.DISCONNECTED, failed.failure)
      assertTrue(store.friends().isEmpty())
      assertTrue(runtime.connectedNodeIds.value.isEmpty())
      assertTrue(registeredFriends.isEmpty())
      assertTrue(node.hellos.isEmpty())
      val link = assertNotNull(host.latestLink)
      assertTrue(link.closed)
    }
  }

  @Test
  fun pairPersistsFriendAndRestoresSyntheticContactRegistration() {
    runFixture {
      val result = pair()
      assertTrue(result.isSuccess, "nodeErrors=${node.errors} result=$result")
      val friend = assertNotNull(result.friend)
      val contactId = assertNotNull(result.contactId)
      assertTrue(friend.isValid())
      assertEquals(node.nodeId, friend.nodeId)
      assertEquals(node.nodeId, friend.displayName)
      assertEquals(node.caps, friend.caps)
      assertEquals(TEST_NOW_MS, friend.pairedAtMs)
      assertEquals("AA:BB:CC:DD:EE:01", friend.peripheralAddress)
      assertContentEquals(node.identity.x25519Public, friend.x25519PublicBytes)
      assertContentEquals(node.identity.ed25519Public, friend.ed25519PublicBytes)
      assertEquals(listOf("BLE", "SMP", "LoRa"), friend.capsList)
      assertEquals(node.nodeId.take(12), friend.shortNodeId())
      assertEquals(contactId, PopopxBridgeIncomingChats.contactIdFor(friend.x25519PublicHex))
      assertEquals(1, registeredFriends.size)
      assertEquals(friend, registeredFriends.single())
      assertEquals(listOf(friend), runtime.friends.value)
      assertFalse(runtime.storeCorrupt.value)
      assertTrue(runtime.isConnected(node.nodeId))
      assertEquals(setOf(node.nodeId), runtime.connectedNodeIds.value)
      assertEquals(friend, runtime.friendForNode(node.nodeId))
      assertEquals(friend, runtime.friendForContact(contactId))
      assertTrue(runtime.isHardwareContact(contactId))
      assertFalse(runtime.isHardwareContact(contactId + 1))
      assertNull(runtime.friendForNode("node-unknown"))
      assertEquals(1, node.hellos.size)
      assertTrue(node.helloVerifyFailures.isEmpty())
      val link = assertNotNull(host.latestLink)
      assertFalse(link.closed)
      assertEquals(1, host.connectCalls.size)
      assertTrue(node.errors.isEmpty(), node.errors.joinToString("\n"))

      val reloaded = PopopxHardwareStore(secrets = secrets, random = PopopxPairRandom(SecureRandom()))
      assertFalse(reloaded.isCorrupt())
      assertEquals(friend, reloaded.friend(node.nodeId))
      val reloadedIdentity = assertNotNull(reloaded.identity())
      assertEquals(identity.id, reloadedIdentity.id)
      assertContentEquals(identity.x25519Public, reloadedIdentity.x25519Public)

      val secondScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      try {
        val restoredRegistrations = CopyOnWriteArrayList<PopopxHardwareFriendRecord>()
        val secondRuntime = PopopxHardwareRuntime(
          store = reloaded,
          offlineQueue = PopopxOfflineQueue.inMemory(),
          syntheticStore = PopopxSyntheticInboxStore.inMemory(),
          scope = secondScope,
          contactRegistrar = { stored ->
            restoredRegistrations.add(stored)
            PopopxBridgeIncomingChats.contactIdFor(stored.x25519PublicHex)
          },
        )
        secondRuntime.start()
        assertEquals(1, secondRuntime.restoreFriendContacts())
        assertEquals(1, restoredRegistrations.size)
        assertEquals(friend, restoredRegistrations.single())
        assertEquals(friend, secondRuntime.friendForContact(contactId))
        assertFalse(secondRuntime.isConnected(node.nodeId))
        secondRuntime.disconnect()
      } finally {
        secondScope.cancel()
      }

      runtime.disconnect()
      assertFalse(runtime.isConnected(node.nodeId))
      assertTrue(runtime.connectedNodeIds.value.isEmpty())
      assertTrue(link.closed)
    }
  }

  @Test
  fun provisionSealsPpv1ReconnectsAndNeverExposesPlaintextOnWire() = runFixture {
    val paired = pair()
    assertTrue(paired.isSuccess, "nodeErrors=${node.errors} result=$paired")
    val firstLink = assertNotNull(host.latestLink)
    runtime.disconnect()
    assertTrue(firstLink.closed)
    assertEquals(1, host.connectCalls.size)

    val smpHost = "smp-secret-node.example"
    val smpQueue = "queue-secret-42"
    val xftpHost = "xftp-secret-node.example"
    val xftpQueue = "box-secret-99"
    val recipientKey = ByteArray(32) { (it + 7).toByte() }
    val contactLink =
      "popopx://contact?smp=${URLEncoder.encode("smp://$smpHost:5223/queues/$smpQueue", "UTF-8")}" +
        "&xftp=${URLEncoder.encode("xftp://$xftpHost/storage/$xftpQueue", "UTF-8")}"
    val provision = assertNotNull(PopopxHardwareProvisionMapping.provision(contactLink, recipientKey))
    val result = runtime.provision(node.nodeId, provision)
    assertEquals(PopopxHardwareProvisionResult.Success, result)
    assertTrue(result.success)
    assertNull(result.failure)
    for (marker in listOf(smpHost, smpQueue, xftpHost, xftpQueue)) {
      assertFalse(result.toString().contains(marker), "result leaked $marker")
    }

    assertEquals(2, host.connectCalls.size)
    assertEquals("AA:BB:CC:DD:EE:01", host.connectCalls.last())
    val secondLink = assertNotNull(host.latestLink)
    assertTrue(firstLink !== secondLink)
    assertFalse(secondLink.closed)
    assertTrue(runtime.isConnected(node.nodeId))

    assertEquals(1, node.provisions.size)
    val record = node.provisions.single()
    assertEquals(2, record.channelKind)
    val decodedSmp = assertNotNull(record.provision.smp)
    assertEquals(smpHost, decodedSmp.host)
    assertEquals(5223, decodedSmp.port)
    assertEquals("smp://$smpHost:5223/queues/$smpQueue", decodedSmp.relayAddress)
    assertEquals(smpQueue, decodedSmp.queueId)
    assertEquals(smpQueue, decodedSmp.recipientFp)
    assertContentEquals(recipientKey, decodedSmp.recipientKey)
    val decodedXftp = assertNotNull(record.provision.xftp)
    assertEquals("xftp://$xftpHost/storage/$xftpQueue", decodedXftp.relayAddress)
    assertEquals(xftpQueue, decodedXftp.queueId)
    assertContentEquals(recipientKey, decodedXftp.recipientKey)
    assertContentEquals(identity.x25519Public, record.senderPublic)
    val encodedPpv1 = PopopxPairProtocol.provisionEncode(record.provision)
    assertTrue(encodedPpv1.decodeToString().startsWith("PPV1"))
    assertContentEquals(encodedPpv1, record.plaintext)
    assertEquals(PopopxPairLimits.CHANNEL_OVERHEAD, record.blobSize - record.plaintext.size)

    val wire = flattenFrames(record.wireFrames)
    assertTrue(wire.isNotEmpty())
    for (marker in listOf(smpHost, smpQueue, xftpHost, xftpQueue, "smp://", "xftp://")) {
      assertFalse(containsBytes(wire, marker.encodeToByteArray()), "provision wire leaked $marker")
    }
    assertFalse(containsBytes(wire, recipientKey), "provision wire leaked recipient key")
    assertTrue(node.errors.isEmpty(), node.errors.joinToString("\n"))
  }

  @Test
  fun pairHelloAndProvisionFramesUseDirectSingleHopTtlWithoutRelayFlood() = runFixture {
    val paired = pair()
    assertTrue(paired.isSuccess, "nodeErrors=${node.errors} result=$paired")
    val link = assertNotNull(host.latestLink)
    val helloPacket = link.writes.single { it.type == PopopxHardwareMeshType.PAIRING_REQUEST.wireValue }
    assertEquals(
      PopopxHardwareMeshLimits.HOP_TTL_MIN,
      helloPacket.ttl,
      "PAIR_HELLO must be direct single-hop",
    )
    val helloWire = assertNotNull(link.writeFrames.lastOrNull()?.singleOrNull())
    assertEquals(PopopxHardwareMeshLimits.HOP_TTL_MIN, assertNotNull(PopopxHardwareMeshPacket.decode(helloWire)).ttl)

    val writesBeforeProvision = link.writes.size
    val framesBeforeProvision = link.writeFrames.size
    val result = runtime.provision(node.nodeId, sampleProvision())
    assertEquals(PopopxHardwareProvisionResult.Success, result)
    val provisionWrites = link.writes.drop(writesBeforeProvision)
    assertEquals(1, provisionWrites.size)
    val provisionPacket = provisionWrites.single()
    assertEquals(PopopxHardwareMeshType.PAIRING_REQUEST.wireValue, provisionPacket.type)
    assertEquals(2, PopopxHardwarePairingFrames.parseChannelPayload(provisionPacket.payload)?.kind)
    assertEquals(
      PopopxHardwareMeshLimits.HOP_TTL_MIN,
      provisionPacket.ttl,
      "PAIR_PROV must be direct single-hop",
    )
    val provisionFrameLists = link.writeFrames.drop(framesBeforeProvision)
    assertEquals(1, provisionFrameLists.size)
    val provisionWire = assertNotNull(PopopxHardwareMeshPacket.decode(provisionFrameLists.single().single()))
    assertEquals(PopopxHardwareMeshType.PAIRING_REQUEST.wireValue, provisionWire.type)
    assertEquals(
      PopopxHardwareMeshLimits.HOP_TTL_MIN,
      provisionWire.ttl,
      "PAIR_PROV wire TTL must prevent mesh relay forwarding",
    )
    assertEquals(1, node.provisions.size, "relay must not deliver a duplicate PAIR_PROV to the node")
    assertTrue(node.errors.isEmpty(), node.errors.joinToString("\n"))
  }

  @Test
  fun scanLogsElapsedMsAndFilteredNonHardwarePeersWithoutAddresses() = runFixture {
    host.devices.clear()
    host.devices.add(PopopxHardwareNearbyPeripheral("AA:BB:CC:DD:EE:01", "POPOPX-RELAY", -40))
    host.devices.add(PopopxHardwareNearbyPeripheral("AA:BB:CC:DD:EE:10", "OTHER-SENSOR", -20))
    host.devices.add(PopopxHardwareNearbyPeripheral("AA:BB:CC:DD:EE:11", "Cabin Phone", -30))
    val originalOut = System.out
    val originalDev = ChatController.appPrefs.developerTools.get()
    val originalLevel = ChatController.appPrefs.logLevel.get()
    val captured = ByteArrayOutputStream()
    System.setOut(PrintStream(captured, true, Charsets.UTF_8.name()))
    ChatController.appPrefs.developerTools.set(true)
    ChatController.appPrefs.logLevel.set(LogLevel.INFO)
    val result: PopopxHardwarePairResult
    try {
      result = pair()
    } finally {
      ChatController.appPrefs.developerTools.set(originalDev)
      ChatController.appPrefs.logLevel.set(originalLevel)
      System.setOut(originalOut)
    }
    val logs = captured.toString(Charsets.UTF_8.name())
    assertTrue(result.isSuccess, "nodeErrors=${node.errors} result=$result")
    val line = assertNotNull(logs.lines().firstOrNull { it.contains("hardware_scan_done phase=pair") }, "logs=$logs")
    assertTrue(line.contains("scan_elapsed_ms="), line)
    assertTrue(line.contains("filtered_peers=2"), line)
    assertTrue(line.contains("candidates=3"), line)
    assertTrue(line.contains("eligible=1"), line)
    assertFalse(line.contains("AA:BB:CC"), line)
    assertTrue(node.errors.isEmpty(), node.errors.joinToString("\n"))
  }

  @Test
  fun reconnectScansAndPersistsRefreshedAddressWhenStoredPeripheralIsStale() = runFixture {
    val paired = pair()
    assertTrue(paired.isSuccess, "nodeErrors=${node.errors} result=$paired")
    val friend = assertNotNull(paired.friend)
    val staleAddress = "AA:BB:CC:DD:EE:99"
    assertTrue(store.upsertFriend(friend.copy(peripheralAddress = staleAddress)))
    runtime.refreshFriends()
    runtime.disconnect()
    val freshAddress = "AA:BB:CC:DD:EE:02"
    host.devices.clear()
    host.devices.add(PopopxHardwareNearbyPeripheral(freshAddress, "POPOPX-RELAY", -41))
    host.connectErrors[staleAddress] = PopopxHardwareBleException("connect timed out")
    host.connectCalls.clear()
    host.scanCalls.set(0)

    val result = runtime.provision(node.nodeId, sampleProvision())
    assertEquals(PopopxHardwareProvisionResult.Success, result)
    assertEquals(listOf(staleAddress, freshAddress), host.connectCalls.toList())
    assertEquals(1, host.scanCalls.get())
    assertEquals(freshAddress, assertNotNull(store.friend(node.nodeId)).peripheralAddress)
    assertEquals(freshAddress, runtime.friendForNode(node.nodeId)?.peripheralAddress)
    assertTrue(runtime.isConnected(node.nodeId))
    assertTrue(node.errors.isEmpty(), node.errors.joinToString("\n"))
  }

  @Test
  fun reconnectScanFiltersUnrelatedMetadataAndConnectsStrongestMatchingPeripheral() = runFixture {
    val paired = pair()
    assertTrue(paired.isSuccess, "nodeErrors=${node.errors} result=$paired")
    val friend = assertNotNull(paired.friend)
    val staleAddress = "AA:BB:CC:DD:EE:99"
    assertTrue(store.upsertFriend(friend.copy(peripheralAddress = staleAddress)))
    runtime.refreshFriends()
    runtime.disconnect()
    val unrelated = "AA:BB:CC:DD:EE:10"
    val phoneSharingUuid = "AA:BB:CC:DD:EE:11"
    val unnamedPhoneSharingUuid = "AA:BB:CC:DD:EE:14"
    val gapNameMatch = "AA:BB:CC:DD:EE:12"
    val advertisedNameMatch = "AA:BB:CC:DD:EE:13"
    host.devices.clear()
    host.devices.add(
      PopopxHardwareNearbyPeripheral(
        address = unrelated,
        name = "OTHER-SENSOR",
        rssi = -5,
        serviceUuids = listOf("0000FFF0-0000-1000-8000-00805F9B34FB"),
      )
    )
    host.devices.add(
      PopopxHardwareNearbyPeripheral(
        address = phoneSharingUuid,
        name = "Cabin Phone",
        rssi = -20,
        serviceUuids = listOf(PopopxHardwareMeshLimits.GATT_SERVICE_UUID),
      )
    )
    host.devices.add(
      PopopxHardwareNearbyPeripheral(
        address = unnamedPhoneSharingUuid,
        name = null,
        rssi = -50,
        serviceUuids = listOf(PopopxHardwareMeshLimits.GATT_SERVICE_UUID.lowercase()),
      )
    )
    host.devices.add(PopopxHardwareNearbyPeripheral(gapNameMatch, PopopxHardwareMeshLimits.GAP_NAME, -60))
    host.devices.add(PopopxHardwareNearbyPeripheral(advertisedNameMatch, PopopxHardwareMeshLimits.ADVERTISED_NAME, -70))
    host.connectErrors[staleAddress] = PopopxHardwareBleException("connect timed out")
    host.connectCalls.clear()
    host.scanCalls.set(0)

    val result = runtime.provision(node.nodeId, sampleProvision())
    assertEquals(PopopxHardwareProvisionResult.Success, result)
    assertEquals(listOf(staleAddress, gapNameMatch), host.connectCalls.toList())
    assertFalse(unrelated in host.connectCalls)
    assertFalse(phoneSharingUuid in host.connectCalls)
    assertFalse(unnamedPhoneSharingUuid in host.connectCalls)
    assertFalse(advertisedNameMatch in host.connectCalls)
    assertEquals(1, host.scanCalls.get())
    assertEquals(gapNameMatch, assertNotNull(store.friend(node.nodeId)).peripheralAddress)
    assertEquals(gapNameMatch, runtime.friendForNode(node.nodeId)?.peripheralAddress)
    assertTrue(runtime.isConnected(node.nodeId))
    assertTrue(node.errors.isEmpty(), node.errors.joinToString("\n"))
  }

  @Test
  fun reconnectScanPrefersExplicitNodeIdMatchOverStrongerRssiCandidates() = runFixture {
    val paired = pair()
    assertTrue(paired.isSuccess, "nodeErrors=${node.errors} result=$paired")
    val friend = assertNotNull(paired.friend)
    val staleAddress = "AA:BB:CC:DD:EE:99"
    assertTrue(store.upsertFriend(friend.copy(peripheralAddress = staleAddress)))
    runtime.refreshFriends()
    runtime.disconnect()
    val strongerOtherNodeId = "AA:BB:CC:DD:EE:21"
    val explicitNodeMatch = "AA:BB:CC:DD:EE:22"
    host.devices.clear()
    host.devices.add(
      PopopxHardwareNearbyPeripheral(
        address = strongerOtherNodeId,
        name = PopopxHardwareMeshLimits.GAP_NAME,
        rssi = -15,
        serviceUuids = listOf(PopopxHardwareMeshLimits.GATT_SERVICE_UUID),
        nodeId = "node-someone-else",
      )
    )
    host.devices.add(
      PopopxHardwareNearbyPeripheral(
        address = explicitNodeMatch,
        name = null,
        rssi = -85,
        serviceUuids = emptyList(),
        nodeId = node.nodeId,
      )
    )
    host.connectErrors[staleAddress] = PopopxHardwareBleException("connect timed out")
    host.connectCalls.clear()
    host.scanCalls.set(0)

    val result = runtime.provision(node.nodeId, sampleProvision())
    assertEquals(PopopxHardwareProvisionResult.Success, result)
    assertEquals(listOf(staleAddress, explicitNodeMatch), host.connectCalls.toList())
    assertFalse(strongerOtherNodeId in host.connectCalls)
    assertEquals(explicitNodeMatch, assertNotNull(store.friend(node.nodeId)).peripheralAddress)
    assertTrue(runtime.isConnected(node.nodeId))
    assertTrue(node.errors.isEmpty(), node.errors.joinToString("\n"))
  }

  @Test
  fun restoreFriendContactsRestoresFriendAndSyntheticHistoryOnColdStart() = runFixture {
    val paired = pair()
    assertTrue(paired.isSuccess, "nodeErrors=${node.errors} result=$paired")
    val friend = assertNotNull(paired.friend)
    val contactId = assertNotNull(paired.contactId)
    val restoredText = "hardware cold history"
    val inbound = PopopxSyntheticInboxMessage(
      localItemId = -1_900_000_000_001L,
      sharedMsgId = "hardware-restore-history-0001",
      text = restoredText,
      routedContactId = contactId,
      receivedAtMs = TEST_NOW_MS + 40_000L,
      senderMeshPublicKeyHex = friend.x25519PublicHex,
    )
    assertTrue(syntheticStore.append(inbound))

    PopopxBridgeIncomingChats.reset()
    val reloaded = PopopxHardwareStore(secrets = secrets, random = PopopxPairRandom(SecureRandom()))
    val coldChatsContext = ChatModel.ChatsContext(null, syntheticStore)
    val coldScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val coldRegistrations = CopyOnWriteArrayList<PopopxHardwareFriendRecord>()
    try {
      val coldRuntime = PopopxHardwareRuntime(
        store = reloaded,
        offlineQueue = PopopxOfflineQueue.inMemory(),
        syntheticStore = syntheticStore,
        scope = coldScope,
        contactRegistrar = { stored ->
          coldRegistrations.add(stored)
          val hex = stored.x25519PublicHex
          PopopxBridgeIncomingChats.register(hex)
          PopopxBridgeIncomingChats.contactIdFor(hex)
        },
        chatsContext = coldChatsContext,
      )
      coldRuntime.start()
      assertEquals(1, coldRuntime.restoreFriendContacts())
      assertEquals(listOf(friend), coldRegistrations)
      assertEquals(listOf(friend), coldRuntime.friends.value)
      assertEquals(friend, coldRuntime.friendForContact(contactId))
      val restoredChat = coldChatsContext.chats.value.singleOrNull { candidate ->
        (candidate.chatInfo as? ChatInfo.Direct)?.apiId == contactId
      }
      val direct = assertIs<ChatInfo.Direct>(assertNotNull(restoredChat).chatInfo)
      assertEquals(contactId, direct.contact.contactId)
      assertTrue(
        coldChatsContext.chats.value.single().chatItems.any { it.meta.itemText == restoredText },
        "restored preview must carry the synthetic ledger text",
      )
      val restoredItems = PopopxBridgeIncomingChats.items(contactId)
      assertEquals(1, restoredItems.size)
      assertEquals(restoredText, restoredItems.single().meta.itemText)
      coldRuntime.disconnect()
    } finally {
      coldScope.cancel()
    }
  }

  @Test
  fun concurrentIdenticalProvisionRequestsShareOnePairProvFlight() = runFixture(provisionTimeoutMs = 2_000L) {
    val paired = pair()
    assertTrue(paired.isSuccess, "nodeErrors=${node.errors} result=$paired")
    val provision = sampleProvision()
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    node.onProvisionReceived = {
      if (node.provisions.size == 1) {
        entered.countDown()
        release.await(3, TimeUnit.SECONDS)
      }
    }
    val connectsBefore = host.connectCalls.size
    val first = scope.async(Dispatchers.Default) { runtime.provision(node.nodeId, provision) }
    assertTrue(entered.await(3, TimeUnit.SECONDS), "first provision never reached the node")
    val second = scope.async(Dispatchers.Default) { runtime.provision(node.nodeId, provision) }
    delay(200L)
    assertEquals(1, node.provisions.size, "identical in-flight provisioning must not duplicate PAIR_PROV")
    release.countDown()
    val results = listOf(first.await(), second.await())
    node.onProvisionReceived = null
    assertTrue(results.all { it.success }, "results=$results")
    assertEquals(1, node.provisions.size)
    assertEquals(connectsBefore, host.connectCalls.size, "reused single active GATT link")
    assertEquals(1, host.links.size)
    assertTrue(node.errors.isEmpty(), node.errors.joinToString("\n"))
  }

  @Test
  fun concurrentOneTapProvisionSharesFlightAndResyncSendsFreshPpv1() {
    val active = PopopxHardwareActiveRelayConfig(
      smpServers = listOf("smp://one-tap-concurrent.example:5223"),
      xftpServers = listOf("xftp://one-tap-concurrent-files.example"),
    )
    runFixture(provisionTimeoutMs = 3_000L, activeRelayProvider = { active }) {
      val paired = pair()
      assertTrue(paired.isSuccess, "nodeErrors=${node.errors} result=$paired")
      val entered = CountDownLatch(1)
      val release = CountDownLatch(1)
      node.onProvisionReceived = {
        if (node.provisions.size == 1) {
          entered.countDown()
          release.await(3, TimeUnit.SECONDS)
        }
      }
      val connectsBefore = host.connectCalls.size
      val first = scope.async(Dispatchers.Default) { runtime.provisionOneTap(node.nodeId) }
      assertTrue(entered.await(3, TimeUnit.SECONDS), "first one-tap provision never reached the node")
      val second = scope.async(Dispatchers.Default) { runtime.provisionOneTap(node.nodeId) }
      delay(200L)
      assertEquals(1, node.provisions.size, "concurrent one-tap clicks must not duplicate PAIR_PROV")
      release.countDown()
      val results = listOf(first.await(), second.await())
      node.onProvisionReceived = null
      assertTrue(results.all { it.success }, "results=$results")
      assertEquals(1, node.provisions.size)
      assertEquals(connectsBefore, host.connectCalls.size, "reused single active GATT link")
      assertEquals(1, host.links.size)
      assertTrue(runtime.isProvisioned(node.nodeId))
      val firstRecord = node.provisions.single()
      assertEquals(2, firstRecord.channelKind)
      assertTrue(firstRecord.plaintext.decodeToString().startsWith("PPV1"))
      val firstQueue = assertNotNull(firstRecord.provision.smp).queueId

      val resync = runtime.provisionOneTap(node.nodeId)
      assertEquals(PopopxHardwareProvisionResult.Success, resync)
      assertEquals(2, node.provisions.size, "resync must send a fresh PAIR_PROV after the prior flight finished")
      assertEquals(connectsBefore, host.connectCalls.size)
      assertEquals(1, host.links.size)
      val resyncRecord = node.provisions.last()
      assertEquals(2, resyncRecord.channelKind)
      assertTrue(resyncRecord.plaintext.decodeToString().startsWith("PPV1"))
      val resyncQueue = assertNotNull(resyncRecord.provision.smp).queueId
      assertTrue(firstQueue != resyncQueue, "each one-tap provisioning must mint fresh node queues")
      assertTrue(node.errors.isEmpty(), node.errors.joinToString("\n"))
    }
  }

  @Test
  fun outerProvisionEntryStateUpdatesAfterOneTapSuccessDialogCloseAndColdStart() {
    val active = PopopxHardwareActiveRelayConfig(
      smpServers = listOf("smp://entry-state.example:5223"),
      xftpServers = listOf("xftp://entry-state-files.example"),
    )
    runFixture(activeRelayProvider = { active }) {
      val paired = pair()
      assertTrue(paired.isSuccess, "nodeErrors=${node.errors} result=$paired")
      val nodeId = node.nodeId
      fun outerState(
        provisionedIds: Set<String>,
        relayConfiguredAtMs: Long?,
        runtimeProvisioned: Boolean,
      ) = popopxHardwareProvisionEntryState(
        nodeId = nodeId,
        provisionedNodeIds = provisionedIds,
        relayConfiguredAtMs = relayConfiguredAtMs,
        runtimeProvisioned = runtimeProvisioned,
      )

      val before = outerState(
        runtime.provisionedNodeIds.value,
        store.friend(nodeId)?.relayConfiguredAtMs,
        runtime.isProvisioned(nodeId),
      )
      assertEquals(PopopxHardwareProvisionEntryState.NotConfigured, before)
      assertFalse(popopxHardwareProvisionDialogConfigured(before, succeeded = false))

      val result = runtime.provisionOneTap(nodeId)
      assertEquals(PopopxHardwareProvisionResult.Success, result)

      val afterDialogSuccess = outerState(
        runtime.provisionedNodeIds.value,
        store.friend(nodeId)?.relayConfiguredAtMs,
        runtime.isProvisioned(nodeId),
      )
      assertEquals(PopopxHardwareProvisionEntryState.Configured, afterDialogSuccess)
      assertTrue(popopxHardwareProvisionDialogConfigured(afterDialogSuccess, succeeded = true))

      val afterDialogClose = outerState(
        runtime.provisionedNodeIds.value,
        store.friend(nodeId)?.relayConfiguredAtMs,
        runtime.isProvisioned(nodeId),
      )
      assertEquals(PopopxHardwareProvisionEntryState.Configured, afterDialogClose)

      val secondScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      try {
        val secondRuntime = PopopxHardwareRuntime(
          store = store,
          offlineQueue = PopopxOfflineQueue.inMemory(),
          syntheticStore = syntheticStore,
          scope = secondScope,
          activeRelayProvider = PopopxHardwareActiveRelayProvider {
            PopopxHardwareActiveRelayConfig(smpServers = emptyList(), xftpServers = emptyList())
          },
        )
        secondRuntime.start()
        val coldStart = outerState(
          secondRuntime.provisionedNodeIds.value,
          store.friend(nodeId)?.relayConfiguredAtMs,
          secondRuntime.isProvisioned(nodeId),
        )
        assertEquals(PopopxHardwareProvisionEntryState.Configured, coldStart)
        secondRuntime.disconnect()
      } finally {
        secondScope.cancel()
      }
      assertTrue(node.errors.isEmpty(), node.errors.joinToString("\n"))
    }
  }

  @Test
  fun oneTapProvisioningGeneratesSealedPpv1PersistsStateAndLeaksNoPlaintext() {
    val smpHost = "smp-one-tap-secret.example"
    val xftpHost = "xftp-one-tap-secret.example"
    val active = PopopxHardwareActiveRelayConfig(
      smpServers = listOf("not-a-relay", "smp://$smpHost:5223"),
      xftpServers = listOf("xftp://$xftpHost"),
    )
    runFixture(activeRelayProvider = { active }) {
      val paired = pair()
      assertTrue(paired.isSuccess, "nodeErrors=${node.errors} result=$paired")
      val connectsBefore = host.connectCalls.size
      val originalOut = System.out
      val originalDev = ChatController.appPrefs.developerTools.get()
      val originalLevel = ChatController.appPrefs.logLevel.get()
      val captured = ByteArrayOutputStream()
      System.setOut(PrintStream(captured, true, Charsets.UTF_8.name()))
      ChatController.appPrefs.developerTools.set(true)
      ChatController.appPrefs.logLevel.set(LogLevel.INFO)
      val result: PopopxHardwareProvisionResult
      try {
        result = runtime.provisionOneTap(node.nodeId)
        awaitUntil(message = "one-tap provision logs") {
          val logs = captured.toString(Charsets.UTF_8.name())
          logs.contains("hardware_provision_result") && logs.contains("hardware_provision_channel")
        }
      } finally {
        ChatController.appPrefs.developerTools.set(originalDev)
        ChatController.appPrefs.logLevel.set(originalLevel)
        System.setOut(originalOut)
      }
      val logs = captured.toString(Charsets.UTF_8.name())
      assertEquals(PopopxHardwareProvisionResult.Success, result)
      assertTrue(result.success)
      assertNull(result.failure)
      assertEquals(1, node.provisions.size)
      assertEquals(connectsBefore, host.connectCalls.size)
      val record = node.provisions.single()
      assertEquals(2, record.channelKind)
      assertTrue(record.plaintext.decodeToString().startsWith("PPV1"))
      val smp = assertNotNull(record.provision.smp)
      assertEquals(smpHost, smp.host)
      assertEquals(5223, smp.port)
      assertTrue(smp.queueId.startsWith("hw-"), "per-node queue id must be generated: ${smp.queueId}")
      assertEquals(smp.queueId, smp.recipientFp)
      assertEquals("smp://$smpHost:5223/${smp.queueId}", smp.relayAddress)
      val xftp = assertNotNull(record.provision.xftp)
      assertTrue(xftp.relayAddress.startsWith("xftp://$xftpHost/"))
      assertTrue(xftp.queueId.startsWith("hw-"))
      assertTrue(xftp.queueId != smp.queueId, "SMP and XFTP queues must be distinct")
      assertEquals("xftp://$xftpHost/${xftp.queueId}", xftp.relayAddress)
      assertEquals(32, smp.recipientKey.size)
      assertFalse(smp.recipientKey.all { it == 0.toByte() })
      assertContentEquals(smp.recipientKey, xftp.recipientKey)
      assertTrue(runtime.isProvisioned(node.nodeId))
      assertEquals(setOf(node.nodeId), runtime.provisionedNodeIds.value)
      val persisted = assertNotNull(store.friend(node.nodeId))
      assertNotNull(persisted.relayConfiguredAtMs, "configured marker must persist")
      assertEquals(persisted, runtime.friends.value.single())

      val wire = flattenFrames(record.wireFrames)
      val markers = listOf(
        smpHost,
        xftpHost,
        smp.queueId,
        xftp.queueId,
        "smp://",
        "xftp://",
        PopopxHardwareCodec.hex(smp.recipientKey),
        PopopxHardwareCodec.base64(smp.recipientKey),
      )
      for (marker in markers) {
        assertFalse(containsBytes(wire, marker.encodeToByteArray()), "provision wire leaked $marker")
        assertFalse(result.toString().contains(marker), "result leaked $marker")
        assertFalse(logs.contains(marker), "logcat leaked $marker")
      }
      assertTrue(logs.contains("hardware_provision_result node=${node.nodeId.take(12)} ok=1"), logs)
      assertFalse(logs.contains("PROVISION_OK"), "confirmation plaintext must not be logged")
      assertEquals(1, host.links.size)
      assertTrue(node.errors.isEmpty(), node.errors.joinToString("\n"))
    }
  }

  @Test
  fun oneTapProvisioningRejectsMissingRelayConfigAndProviderFailures() = runFixture {
    val paired = pair()
    assertTrue(paired.isSuccess, "nodeErrors=${node.errors} result=$paired")
    val missing = runtime.provisionOneTap(node.nodeId)
    assertEquals(PopopxHardwareFailureReason.PROVISION_INVALID, missing.failure)
    assertTrue(node.provisions.isEmpty())

    val failingActive = PopopxHardwareActiveRelayProvider {
      throw IllegalStateException("relay config unavailable")
    }
    val secondScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
      val secondRuntime = PopopxHardwareRuntime(
        store = store,
        offlineQueue = PopopxOfflineQueue.inMemory(),
        syntheticStore = syntheticStore,
        scope = secondScope,
        activeRelayProvider = failingActive,
      )
      secondRuntime.attachHost(host)
      secondRuntime.start()
      val failed = secondRuntime.provisionOneTap(node.nodeId)
      assertEquals(PopopxHardwareFailureReason.PROVISION_INVALID, failed.failure)
      assertTrue(node.provisions.isEmpty())
      assertFalse(secondRuntime.isProvisioned(node.nodeId))
      secondRuntime.disconnect()
    } finally {
      secondScope.cancel()
    }
  }

  @Test
  fun provisionRejectsUnpairedInvalidStorageAndMissingConnection() {
    runFixture {
      val paired = pair()
      assertTrue(paired.isSuccess, "nodeErrors=${node.errors} result=$paired")
      val valid = sampleProvision()
      assertEquals(
        PopopxHardwareFailureReason.NOT_PAIRED,
        runtime.provision("node-missing", valid).failure,
      )
      assertEquals(
        PopopxHardwareFailureReason.PROVISION_INVALID,
        runtime.provision(node.nodeId, PopopxPairProvision()).failure,
      )
      assertTrue(node.provisions.isEmpty())

      runtime.disconnect()
      runtime.attachHost(null)
      assertEquals(
        PopopxHardwareFailureReason.BLUETOOTH_UNAVAILABLE,
        runtime.provision(node.nodeId, valid).failure,
      )

      val friend = assertNotNull(store.friend(node.nodeId))
      assertTrue(store.upsertFriend(friend.copy(peripheralAddress = null)))
      runtime.attachHost(host)
      runtime.disconnect()
      assertEquals(
        PopopxHardwareFailureReason.DISCONNECTED,
        runtime.provision(node.nodeId, valid).failure,
      )
      assertTrue(node.provisions.isEmpty())
    }
    val corruptSecrets = RuntimeSecrets().apply {
      putRaw(PopopxHardwareStore.SERVICE, PopopxHardwareStore.ACCOUNT, "not-json")
    }
    runFixture(secrets = corruptSecrets) {
      assertEquals(
        PopopxHardwareFailureReason.STORAGE,
        runtime.provision("node-any", sampleProvision()).failure,
      )
      assertEquals(0, host.scanCalls.get())
      assertEquals(0, host.connectCalls.size)
    }
  }

  @Test
  fun provisionRejectsBadNodeRepliesWriteFailureAndMidFlightDisconnect() {
    runFixture(provisionTimeoutMs = 150L) {
      val paired = pair()
      assertTrue(paired.isSuccess, "nodeErrors=${node.errors} result=$paired")
      val valid = sampleProvision()

      node.provisionReply = "PROVISION_DENIED"
      assertEquals(
        PopopxHardwareFailureReason.PROVISION_REJECTED,
        runtime.provision(node.nodeId, valid).failure,
      )

      node.provisionReply = "PROVISION_OK"
      node.corruptProvisionReplyBlob = true
      assertEquals(
        PopopxHardwareFailureReason.PROVISION_REJECTED,
        runtime.provision(node.nodeId, valid).failure,
      )
      node.corruptProvisionReplyBlob = false

      node.provisionReplySignerWrong = true
      assertEquals(
        PopopxHardwareFailureReason.PROVISION_REJECTED,
        runtime.provision(node.nodeId, valid).failure,
      )
      node.provisionReplySignerWrong = false

      node.silentProvision = true
      assertEquals(
        PopopxHardwareFailureReason.TIMEOUT,
        runtime.provision(node.nodeId, valid).failure,
      )
      node.silentProvision = false

      val link = assertNotNull(host.latestLink)
      link.failWrites = true
      val receivedBefore = node.provisions.size
      assertEquals(
        PopopxHardwareFailureReason.DISCONNECTED,
        runtime.provision(node.nodeId, valid).failure,
      )
      assertEquals(receivedBefore, node.provisions.size)
      link.failWrites = false

      node.onProvisionReceived = { runtime.disconnect(node.nodeId) }
      val interrupted = runtime.provision(node.nodeId, valid)
      node.onProvisionReceived = null
      assertEquals(PopopxHardwareFailureReason.DISCONNECTED, interrupted.failure)
      assertFalse(runtime.isConnected(node.nodeId))
      assertTrue(link.closed)
      assertTrue(node.errors.isEmpty(), node.errors.joinToString("\n"))
    }
  }

  @Test
  fun inboundBridgeDecryptsDeliversAcksAndDeduplicates() = runFixture {
    val paired = pair()
    assertTrue(paired.isSuccess, "nodeErrors=${node.errors} result=$paired")
    val friend = assertNotNull(paired.friend)
    val contactId = assertNotNull(paired.contactId)
    val link = assertNotNull(host.latestLink)
    val phonePublic = identity.x25519Public
    val firstId = "0123456789abcdef0123456789abcdef"
    val firstText = "hello from esp32"

    val ciphertextSize = node.sendBridgeText(link, phonePublic, firstId, firstText)
    assertEquals(firstText.encodeToByteArray().size + 61, ciphertextSize)
    assertEquals(PopopxHardwareMeshLimits.BRIDGE_OVERHEAD, 61)
    awaitUntil(message = "inbound delivery and ack") {
      delivered.size == 1 && firstId in node.incomingAckIds
    }
    val (routedContact, item) = delivered.single()
    assertEquals(contactId, routedContact)
    assertEquals(firstText, item.meta.itemText)
    val synthetic = assertNotNull(syntheticStore.message(firstId))
    assertTrue(synthetic.isInbound)
    assertEquals(firstText, synthetic.text)
    assertEquals(contactId, synthetic.routedContactId)
    assertEquals(friend.x25519PublicHex, synthetic.senderMeshPublicKeyHex)
    assertEquals(PopopxSyntheticInboxMessage.SOURCE_BRIDGE, synthetic.source)
    assertEquals(1, syntheticStore.messages().size)
    assertTrue(
      PopopxBridgeIncomingChats.items(contactId).any {
        it.meta.msgUuid == firstId || it.meta.itemSharedMsgId == firstId
      },
    )
    val ackPackets = link.writes.filter { it.type == PopopxHardwareMeshType.BRIDGED_ACK.wireValue }
    assertEquals(1, ackPackets.size)
    val ack = ackPackets.single()
    assertEquals("BRIDGED_ACK:$firstId", ack.payload.toString(Charsets.UTF_8))
    assertContentEquals(PopopxHardwarePairingFrames.NODE_SENDER_ID, ack.recipientId)
    assertFalse(PopopxHardwarePairingFrames.isNodeSender(ack.senderId))

    node.sendBridgeText(link, phonePublic, firstId, "duplicate should be ignored")
    awaitUntil(message = "duplicate ack") {
      node.incomingAckIds.count { it == firstId } >= 2
    }
    assertEquals(1, delivered.size)
    assertEquals(1, syntheticStore.messages().count { it.messageId == firstId })
    assertEquals(
      1,
      PopopxBridgeIncomingChats.items(contactId).count {
        it.meta.msgUuid == firstId || it.meta.itemSharedMsgId == firstId
      },
    )

    val foreignId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    val foreignIdentity = PopopxPairProtocol.identityGenerate("node-intruder", PopopxPairRandom(SecureRandom()))
    val foreignSealed = PopopxHardwareBridgeCrypto.seal(
      senderPrivate = foreignIdentity.x25519Private,
      recipientPublic = phonePublic,
      messageId = foreignId.encodeToByteArray(),
      plaintext = "foreign sender".encodeToByteArray(),
    )
    link.deliver(
      PopopxHardwareMeshPacket(
        type = PopopxHardwareMeshType.MESH_BRIDGE.wireValue,
        ttl = PopopxHardwareMeshLimits.HOP_TTL_DEFAULT,
        timestamp = node.nodeNowMs.toLong() / 1000L,
        senderId = PopopxHardwarePairingFrames.NODE_SENDER_ID.copyOf(),
        payload = PopopxHardwareBridgeJson.encode(foreignId, foreignSealed),
      )
    )

    val tamperedId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    val tamperedSealed = PopopxHardwareBridgeCrypto.seal(
      senderPrivate = node.identity.x25519Private,
      recipientPublic = phonePublic,
      messageId = tamperedId.encodeToByteArray(),
      plaintext = "tampered ciphertext".encodeToByteArray(),
    ).also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() }
    link.deliver(
      PopopxHardwareMeshPacket(
        type = PopopxHardwareMeshType.MESH_BRIDGE.wireValue,
        ttl = PopopxHardwareMeshLimits.HOP_TTL_DEFAULT,
        timestamp = node.nodeNowMs.toLong() / 1000L,
        senderId = PopopxHardwarePairingFrames.NODE_SENDER_ID.copyOf(),
        payload = PopopxHardwareBridgeJson.encode(tamperedId, tamperedSealed),
      )
    )

    val wrongSenderId = "cccccccccccccccccccccccccccccccc"
    val wrongSenderSealed = PopopxHardwareBridgeCrypto.seal(
      senderPrivate = node.identity.x25519Private,
      recipientPublic = phonePublic,
      messageId = wrongSenderId.encodeToByteArray(),
      plaintext = "wrong packet sender".encodeToByteArray(),
    )
    link.deliver(
      PopopxHardwareMeshPacket(
        type = PopopxHardwareMeshType.MESH_BRIDGE.wireValue,
        ttl = PopopxHardwareMeshLimits.HOP_TTL_DEFAULT,
        timestamp = node.nodeNowMs.toLong() / 1000L,
        senderId = "PHONE123".encodeToByteArray(),
        payload = PopopxHardwareBridgeJson.encode(wrongSenderId, wrongSenderSealed),
      )
    )

    val followUpId = "dddddddddddddddddddddddddddddddd"
    node.sendBridgeText(link, phonePublic, followUpId, "follow up")
    awaitUntil(message = "valid follow-up after ignored frames") {
      delivered.size == 2 && followUpId in node.incomingAckIds
    }
    assertEquals(listOf(firstId, followUpId), delivered.map { it.second.meta.msgUuid })
    for (ignoredId in listOf(foreignId, tamperedId, wrongSenderId)) {
      assertNull(syntheticStore.message(ignoredId), "ignored=$ignoredId")
      assertFalse(ignoredId in node.incomingAckIds, "ack sent for ignored=$ignoredId")
    }
    assertTrue(node.errors.isEmpty(), node.errors.joinToString("\n"))
  }

  @Test
  fun inboundEnvelopeAndBridgeUseLocalTimeWhenBootClockBelow2020() = runFixture {
    val paired = pair()
    assertTrue(paired.isSuccess, "nodeErrors=${node.errors} result=$paired")
    val friend = assertNotNull(paired.friend)
    val contactId = assertNotNull(paired.contactId)
    val link = assertNotNull(host.latestLink)
    val phonePublic = identity.x25519Public
    val oldId = "11111111111111111111111111111111"
    val bridgeId = "22222222222222222222222222222222"
    val syncedId = "33333333333333333333333333333333"
    val syncedSentAt = TEST_NOW_MS - 30_000L

    val oldEnvelope = PopopxMeshEnvelope(
      id = oldId,
      sentAt = 5_000L,
      kind = PopopxMeshEnvelope.Kind.TEXT,
      body = "plain offline clock",
    )
    link.deliver(
      PopopxHardwareMeshPacket(
        type = PopopxHardwareMeshType.MESSAGE.wireValue,
        ttl = PopopxHardwareMeshLimits.HOP_TTL_DEFAULT,
        timestamp = 5L,
        senderId = PopopxHardwarePairingFrames.NODE_SENDER_ID.copyOf(),
        recipientId = null,
        payload = PopopxMeshEnvelope.encode(oldEnvelope),
      )
    )

    val bridgeEnvelope = PopopxMeshEnvelope(
      id = bridgeId,
      sentAt = 123_456L,
      kind = PopopxMeshEnvelope.Kind.TEXT,
      body = "sealed offline clock",
    )
    val sealed = PopopxHardwareBridgeCrypto.seal(
      senderPrivate = node.identity.x25519Private,
      recipientPublic = phonePublic,
      messageId = bridgeId.encodeToByteArray(),
      plaintext = PopopxMeshEnvelope.encode(bridgeEnvelope),
    )
    link.deliver(
      PopopxHardwareMeshPacket(
        type = PopopxHardwareMeshType.MESH_BRIDGE.wireValue,
        ttl = PopopxHardwareMeshLimits.HOP_TTL_DEFAULT,
        timestamp = 123L,
        senderId = PopopxHardwarePairingFrames.NODE_SENDER_ID.copyOf(),
        recipientId = null,
        payload = PopopxHardwareBridgeJson.encode(bridgeId, sealed),
      )
    )

    val syncedEnvelope = PopopxMeshEnvelope(
      id = syncedId,
      sentAt = syncedSentAt,
      kind = PopopxMeshEnvelope.Kind.TEXT,
      body = "synced clock",
    )
    link.deliver(
      PopopxHardwareMeshPacket(
        type = PopopxHardwareMeshType.MESSAGE.wireValue,
        ttl = PopopxHardwareMeshLimits.HOP_TTL_DEFAULT,
        timestamp = syncedSentAt / 1000L,
        senderId = PopopxHardwarePairingFrames.NODE_SENDER_ID.copyOf(),
        recipientId = null,
        payload = PopopxMeshEnvelope.encode(syncedEnvelope),
      )
    )

    awaitUntil(message = "three inbound deliveries and acks") {
      delivered.size == 3 && listOf(oldId, bridgeId, syncedId).all { it in node.incomingAckIds }
    }
    for (id in listOf(oldId, bridgeId)) {
      val synthetic = assertNotNull(syntheticStore.message(id))
      assertEquals(contactId, synthetic.routedContactId)
      assertEquals(TEST_NOW_MS, synthetic.receivedAtMs)
      assertEquals(PopopxSyntheticInboxStore.itemIdFor(id), synthetic.localItemId)
      assertTrue(synthetic.localItemId < 0L)
      assertEquals(friend.x25519PublicHex, synthetic.senderMeshPublicKeyHex)
      val item = delivered.first { it.second.meta.msgUuid == id || it.second.meta.itemSharedMsgId == id }.second
      assertEquals(Instant.fromEpochMilliseconds(TEST_NOW_MS), item.meta.itemTs)
      assertEquals(synthetic.localItemId, item.meta.itemId)
    }
    val synced = assertNotNull(syntheticStore.message(syncedId))
    assertEquals(syncedSentAt, synced.receivedAtMs)
    val syncedItem = delivered.first { it.second.meta.msgUuid == syncedId }.second
    assertEquals(Instant.fromEpochMilliseconds(syncedSentAt), syncedItem.meta.itemTs)
    assertTrue(node.errors.isEmpty(), node.errors.joinToString("\n"))
  }

  @Test
  fun outboundBridgeEncryptsUpdatesQueueAndCompletesOnBridgedAck() = runFixture {
    val paired = pair()
    assertTrue(paired.isSuccess, "nodeErrors=${node.errors} result=$paired")
    val friend = assertNotNull(paired.friend)
    val contactId = assertNotNull(paired.contactId)
    val link = assertNotNull(host.latestLink)
    val previousChatId = chatModel.chatId.value
    val previousChats = chatModel.chatsContext.chats.value.toList()
    val previousItems = chatModel.chatsContext.chatItems.value.toList()
    val contact = Contact.sampleData.copy(
      contactId = contactId,
      localDisplayName = friend.displayName,
      profile = LocalProfile.sampleData.copy(
        profileId = contactId,
        displayName = friend.displayName,
        fullName = friend.displayName,
      ),
    )
    val chat = Chat(
      remoteHostId = null,
      chatInfo = ChatInfo.Direct(contact),
      chatItems = emptyList(),
    )
    val cInfo = chat.chatInfo as ChatInfo.Direct
    try {
      withContext(Dispatchers.Main) {
        chatModel.chatsContext.chats.value.clear()
        chatModel.chatsContext.chats.value.add(chat)
        chatModel.chatsContext.chatItems.value.clear()
        chatModel.chatId.value = chat.chatInfo.id
      }

      val messageId = "00112233445566778899aabbccddeeff"
      val text = "hello hardware friend"
      val sentItem = assertNotNull(runtime.sendDirectText(chat, cInfo, text, messageId))
      assertEquals(PopopxOfflineQueue.localItemIdFor(messageId), sentItem.id)
      assertEquals(text, sentItem.meta.itemText)
      val sentStatus = assertIs<CIStatus.SndSent>(sentItem.meta.itemStatus)
      assertEquals(SndCIStatusProgress.Complete, sentStatus.sndProgress)

      assertEquals(1, node.bridges.size)
      val bridge = node.bridges.single()
      assertEquals(messageId, bridge.messageId)
      assertEquals(text, bridge.plaintext)
      assertEquals(text.encodeToByteArray().size + PopopxHardwareMeshLimits.BRIDGE_OVERHEAD, bridge.ciphertextSize)
      assertContentEquals(identity.x25519Public, bridge.senderPublic)
      assertFalse(containsBytes(bridge.payload, text.encodeToByteArray()))
      val bridgeWire = flattenFrames(bridge.wireFrames)
      assertTrue(bridgeWire.isNotEmpty())
      assertFalse(containsBytes(bridgeWire, text.encodeToByteArray()))

      val sentEntry = assertNotNull(queue.entry(messageId))
      assertEquals(PopopxOfflinePhase.SENT, sentEntry.phase)
      assertTrue(sentEntry.bleDelivered)
      assertFalse(sentEntry.pendingSmp)
      assertEquals(contactId, sentEntry.contactId)
      assertEquals(text, sentEntry.text)

      val sentSynthetic = assertNotNull(syntheticStore.message(messageId))
      assertTrue(sentSynthetic.isOutbound)
      assertEquals(PopopxSyntheticInboxMessage.OUTBOUND_SENT, sentSynthetic.outboundStatus)
      assertEquals(text, sentSynthetic.text)
      assertEquals(contactId, sentSynthetic.routedContactId)
      assertEquals(friend.x25519PublicHex, sentSynthetic.senderMeshPublicKeyHex)

      val memoryItem = assertNotNull(
        PopopxBridgeIncomingChats.items(contactId).firstOrNull { it.id == sentItem.id },
      )
      val memoryStatus = assertIs<CIStatus.SndSent>(memoryItem.meta.itemStatus)
      assertEquals(SndCIStatusProgress.Complete, memoryStatus.sndProgress)
      val active = assertIs<CIStatus.SndSent>(activeStatus(messageId))
      assertEquals(SndCIStatusProgress.Complete, active.sndProgress)

      node.sendBridgeAck(link, messageId)
      awaitUntil(message = "bridged ack") {
        queue.entry(messageId)?.phase == PopopxOfflinePhase.DELIVERED &&
          syntheticStore.message(messageId)?.outboundStatus == PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED
      }
      val deliveredEntry = assertNotNull(queue.entry(messageId))
      assertEquals(PopopxOfflinePhase.DELIVERED, deliveredEntry.phase)
      assertTrue(deliveredEntry.bleDelivered)
      assertFalse(deliveredEntry.pendingSmp)
      val deliveredSynthetic = assertNotNull(syntheticStore.message(messageId))
      assertEquals(PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED, deliveredSynthetic.outboundStatus)
      val memoryDelivered = assertIs<CIStatus.SndRcvd>(
        PopopxBridgeIncomingChats.items(contactId)
          .firstOrNull { it.id == sentItem.id }
          ?.meta
          ?.itemStatus,
      )
      assertEquals(MsgReceiptStatus.Ok, memoryDelivered.msgRcptStatus)
      assertEquals(SndCIStatusProgress.Complete, memoryDelivered.sndProgress)
      val activeDelivered = assertIs<CIStatus.SndRcvd>(activeStatus(messageId))
      assertEquals(MsgReceiptStatus.Ok, activeDelivered.msgRcptStatus)
      assertEquals(SndCIStatusProgress.Complete, activeDelivered.sndProgress)
      node.sendBridgeAck(link, messageId)
      delay(50L)
      assertEquals(PopopxOfflinePhase.DELIVERED, queue.entry(messageId)?.phase)
      assertEquals(PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED, syntheticStore.message(messageId)?.outboundStatus)

      val bridgeCount = node.bridges.size
      val emptyId = "11111111111111111111111111111111"
      assertNull(runtime.sendDirectText(chat, cInfo, "", emptyId))
      assertNull(queue.entry(emptyId))
      assertEquals(bridgeCount, node.bridges.size)

      val oversizedId = "22222222222222222222222222222222"
      assertNull(
        runtime.sendDirectText(
          chat,
          cInfo,
          "x".repeat(PopopxHardwareMeshLimits.BRIDGE_MAX_PLAINTEXT + 1),
          oversizedId,
        ),
      )
      assertNull(queue.entry(oversizedId))
      assertEquals(bridgeCount, node.bridges.size)

      val maxId = "33333333333333333333333333333333"
      val maxText = "z".repeat(PopopxHardwareMeshLimits.BRIDGE_MAX_PLAINTEXT)
      val maxItem = assertNotNull(runtime.sendDirectText(chat, cInfo, maxText, maxId))
      assertEquals(PopopxOfflineQueue.localItemIdFor(maxId), maxItem.id)
      val maxBridge = node.bridges.last()
      assertEquals(maxId, maxBridge.messageId)
      assertEquals(maxText, maxBridge.plaintext)
      assertEquals(PopopxHardwareMeshLimits.BRIDGE_MAX_CIPHERTEXT, maxBridge.ciphertextSize)
      assertEquals(2048, maxBridge.ciphertextSize)
      assertTrue(maxBridge.wireFrames.size > 1)
      val limit = PopopxHardwareBleFraming.effectiveWriteFrameLimit(MTU)
      assertTrue(maxBridge.wireFrames.all { it.size <= limit })
      assertEquals(PopopxOfflinePhase.SENT, queue.entry(maxId)?.phase)

      val failId = "ffffffffffffffffffffffffffffffff"
      val bridgesBeforeFailure = node.bridges.size
      link.failWrites = true
      val queuedItem = assertNotNull(
        runtime.sendDirectText(chat, cInfo, "queued while local write fails", failId),
      )
      assertEquals(PopopxOfflineQueue.localItemIdFor(failId), queuedItem.id)
      assertIs<CIStatus.SndQueued>(queuedItem.meta.itemStatus)
      val queuedEntry = assertNotNull(queue.entry(failId))
      assertEquals(PopopxOfflinePhase.QUEUED, queuedEntry.phase)
      assertFalse(queuedEntry.bleDelivered)
      assertFalse(queuedEntry.pendingSmp)
      assertEquals(contactId, queuedEntry.contactId)
      assertNull(syntheticStore.message(failId))
      assertEquals(bridgesBeforeFailure, node.bridges.size)
      val memoryQueued = assertNotNull(
        PopopxBridgeIncomingChats.items(contactId).firstOrNull { it.id == queuedItem.id },
      )
      assertIs<CIStatus.SndQueued>(memoryQueued.meta.itemStatus)
      link.failWrites = false

      runtime.disconnect()
      runtime.attachHost(null)
      val offlineId = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"
      assertNull(runtime.sendDirectText(chat, cInfo, "offline without host", offlineId))
      assertNull(queue.entry(offlineId))
      assertTrue(node.errors.isEmpty(), node.errors.joinToString("\n"))
    } finally {
      withContext(Dispatchers.Main) {
        chatModel.chatsContext.chats.value.clear()
        chatModel.chatsContext.chats.value.addAll(previousChats)
        chatModel.chatsContext.chatItems.value.clear()
        chatModel.chatsContext.chatItems.value.addAll(previousItems)
        chatModel.chatId.value = previousChatId
      }
    }
  }
}
