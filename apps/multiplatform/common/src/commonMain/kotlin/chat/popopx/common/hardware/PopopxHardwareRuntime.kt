package chat.popopx.common.hardware

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.mesh.PopopxBridgeIncomingChats
import chat.popopx.common.mesh.PopopxDirectMeshIngress
import chat.popopx.common.mesh.PopopxMeshBindingStore
import chat.popopx.common.mesh.PopopxMeshBridgeProductionDelivery
import chat.popopx.common.mesh.PopopxMeshEnvelope
import chat.popopx.common.mesh.PopopxMeshSecretStore
import chat.popopx.common.mesh.PopopxOfflineMessaging
import chat.popopx.common.mesh.PopopxOfflineQueue
import chat.popopx.common.mesh.PopopxSyntheticInboxMessage
import chat.popopx.common.mesh.PopopxSyntheticInboxStore
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.MsgReceiptStatus
import chat.popopx.common.model.SndCIStatusProgress
import chat.popopx.common.platform.Log
import chat.popopx.meshtastic.hardware.PopopxHardwareAppendKind
import chat.popopx.meshtastic.hardware.PopopxHardwareBridgeCrypto
import chat.popopx.meshtastic.hardware.PopopxHardwareBridgeJson
import chat.popopx.meshtastic.hardware.PopopxHardwareControl
import chat.popopx.meshtastic.hardware.PopopxHardwareMeshAssembler
import chat.popopx.meshtastic.hardware.PopopxHardwareMeshLimits
import chat.popopx.meshtastic.hardware.PopopxHardwareMeshPacket
import chat.popopx.meshtastic.hardware.PopopxHardwareMeshType
import chat.popopx.meshtastic.hardware.PopopxHardwarePairingFrames
import chat.popopx.meshtastic.hardware.PopopxPairErrors
import chat.popopx.meshtastic.hardware.PopopxPairException
import chat.popopx.meshtastic.hardware.PopopxPairIdentity
import chat.popopx.meshtastic.hardware.PopopxPairLimits
import chat.popopx.meshtastic.hardware.PopopxPairProtocol
import chat.popopx.meshtastic.hardware.PopopxPairProvision
import chat.popopx.meshtastic.hardware.PopopxPairQr
import chat.popopx.meshtastic.hardware.PopopxPairRandom
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource

enum class PopopxHardwareFailureReason {
  INVALID_QR,
  QR_EXPIRED,
  INVALID_CODE,
  UNSUPPORTED,
  BLUETOOTH_UNAVAILABLE,
  DEVICE_NOT_FOUND,
  TIMEOUT,
  HANDSHAKE_REJECTED,
  FRIEND_LIMIT,
  STORAGE,
  CRYPTO,
  DISCONNECTED,
  NOT_PAIRED,
  PROVISION_INVALID,
  PROVISION_REJECTED,
  MESSAGE_INVALID,
}

data class PopopxHardwarePairResult(
  val friend: PopopxHardwareFriendRecord? = null,
  val contactId: Long? = null,
  val failure: PopopxHardwareFailureReason? = null,
) {
  val isSuccess: Boolean get() = friend != null && failure == null

  companion object {
    fun ok(friend: PopopxHardwareFriendRecord, contactId: Long?): PopopxHardwarePairResult =
      PopopxHardwarePairResult(friend = friend, contactId = contactId, failure = null)

    fun error(reason: PopopxHardwareFailureReason): PopopxHardwarePairResult =
      PopopxHardwarePairResult(friend = null, contactId = null, failure = reason)
  }
}

data class PopopxHardwareProvisionResult(
  val success: Boolean,
  val failure: PopopxHardwareFailureReason? = null,
) {
  companion object {
    val Success: PopopxHardwareProvisionResult = PopopxHardwareProvisionResult(success = true)

    fun error(reason: PopopxHardwareFailureReason): PopopxHardwareProvisionResult =
      PopopxHardwareProvisionResult(success = false, failure = reason)
  }
}

/** Cross-screen pairing request bus: a scanned PXQ1 URI opens the confirmation-code dialog. */
object PopopxHardwarePairRequests {
  var pending: String? by mutableStateOf(null)
}

private suspend fun defaultHardwareContactRegistrar(friend: PopopxHardwareFriendRecord): Long? {
  val hex = friend.x25519PublicHex
  if (hex.length != 64) return null
  PopopxBridgeIncomingChats.register(hex)
  val contactId = PopopxBridgeIncomingChats.contactIdFor(hex)
  runCatching {
    PopopxMeshBindingStore(PopopxMeshSecretStore()).bind(
      meshPublicKeyHex = hex,
      nickname = friend.displayName,
      now = System.currentTimeMillis(),
      contactId = contactId,
    )
  }
  try {
    PopopxMeshBridgeProductionDelivery.ensureBridgeIncomingChat(hex, friend.displayName, null)
  } catch (e: CancellationException) {
    throw e
  } catch (_: Throwable) {
  }
  return contactId
}

/** 2020-01-01 00:00:00 UTC. Firmware without SNTP reports uptime milliseconds as sentAt. */
internal const val HARDWARE_MIN_INBOUND_TIMESTAMP_MS: Long = 1_577_836_800_000L

internal fun resolveHardwareInboundTimestamp(sentAt: Long, receivedAtMs: Long): Long =
  if (sentAt >= HARDWARE_MIN_INBOUND_TIMESTAMP_MS) sentAt else maxOf(receivedAtMs, 1L)

/**
 * ESP32 hardware friend runtime: PXQ1/PXH1/PXA1 pairing over the relay GATT service, 61-byte
 * native bridge messages with `0x33 BRIDGED_ACK` receipts, and sealed PPV1 provisioning.
 * Provisioning payloads are only ever sealed in memory and sent encrypted; nothing about the
 * configured SMP/XFTP endpoint is logged, stored, or returned.
 */
class PopopxHardwareRuntime(
  val store: PopopxHardwareStore = PopopxHardwareStore(),
  private val offlineQueue: PopopxOfflineQueue = PopopxOfflineQueue.shared,
  private val syntheticStore: PopopxSyntheticInboxStore = PopopxSyntheticInboxStore.shared,
  private val nowMs: () -> Long = { System.currentTimeMillis() },
  private val random: PopopxPairRandom = PopopxPairRandom(),
  private val contactRegistrar: suspend (PopopxHardwareFriendRecord) -> Long? = ::defaultHardwareContactRegistrar,
  private val deliverInbound: suspend (Long, ChatItem) -> Boolean = { contactId, item ->
    PopopxDirectMeshIngress.deliverToChatModel(contactId, item)
  },
  private val scope: CoroutineScope = CoroutineScope(
    SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
      Log.w("POPOPX_HARDWARE", "hardware_scope_failed reason=${error::class.simpleName}")
    },
  ),
  private val pairTimeoutMs: Long = 12_000L,
  private val provisionTimeoutMs: Long = 15_000L,
  private val scanTimeoutMs: Long = 8_000L,
  private val connectTimeoutMs: Long = 12_000L,
  private val activeRelayProvider: PopopxHardwareActiveRelayProvider = PopopxHardwareProductionRelayProvider,
  private val chatsContext: ChatModel.ChatsContext = ChatModel.chatsContext,
) {
  companion object {
    private const val LOG_TAG: String = "POPOPX_HARDWARE"
    private const val ASSEMBLER_MAX_BYTES: Int = 8192
    private const val PROVISION_CHANNEL_KIND: Int = 2
    private const val ACK_PAYLOAD_PREFIX: String = "BRIDGED_ACK:"
    private const val EXPECTED_CHANNEL_ACK: String = "ACK"
    private const val EXPECTED_PROVISION_OK: String = "PROVISION_OK"
    private val NORMALIZED_GATT_SERVICE_UUID: String =
      PopopxHardwareMeshLimits.GATT_SERVICE_UUID.trim().lowercase()

    val shared: PopopxHardwareRuntime by lazy { PopopxHardwareRuntime() }

    fun newMessageId(): String = UUID.randomUUID().toString().replace("-", "")
  }

  private class HardwareSession(val link: PopopxHardwareBleLink) {
    val writeMutex = Mutex()
    val assembler = PopopxHardwareMeshAssembler(
      lifetimeMs = PopopxHardwareMeshLimits.DEFAULT_FRAGMENT_LIFETIME_MS,
      maxInFlight = PopopxHardwareMeshLimits.DEFAULT_MAX_IN_FLIGHT,
      maxReassembledBytes = ASSEMBLER_MAX_BYTES,
    )

    @Volatile var nodeId: String? = null
    @Volatile var friendRecord: PopopxHardwareFriendRecord? = null
    @Volatile var contactId: Long? = null
    @Volatile var pairDeferred: CompletableDeferred<ByteArray>? = null
    @Volatile var closed: Boolean = false
    var pumpJob: Job? = null
    private val waiterLock = Any()
    private var provisionDeferred: CompletableDeferred<Boolean>? = null

    suspend fun send(packet: PopopxHardwareMeshPacket) {
      writeMutex.withLock {
        if (closed) throw PopopxHardwareBleException("link closed")
        link.writePacket(packet)
      }
    }

    fun installProvisionWaiter(deferred: CompletableDeferred<Boolean>): Boolean =
      synchronized(waiterLock) {
        if (closed || provisionDeferred != null) {
          false
        } else {
          provisionDeferred = deferred
          true
        }
      }

    fun takeProvisionWaiter(): CompletableDeferred<Boolean>? = synchronized(waiterLock) {
      val waiter = provisionDeferred
      provisionDeferred = null
      waiter
    }

    fun clearProvisionWaiter(deferred: CompletableDeferred<Boolean>) = synchronized(waiterLock) {
      if (provisionDeferred === deferred) provisionDeferred = null
    }
  }

  private data class SessionConnectResult(
    val session: HardwareSession?,
    val failure: PopopxHardwareFailureReason?,
  )

  private data class ProvisionFlightKey(
    val nodeId: String,
    val digest: String,
  )

  private val lock = Any()
  private val sessions = LinkedHashMap<String, HardwareSession>()
  private val contactIds = HashMap<String, Long>()
  private val pairMutex = Mutex()
  private val provisionMutex = Mutex()
  private val connectMutex = Mutex()
  private val provisionFlightLock = Any()
  private val provisionFlights =
    HashMap<ProvisionFlightKey, CompletableDeferred<PopopxHardwareProvisionResult>>()
  private val oneTapLock = Any()
  private val oneTapFlights = HashMap<String, CompletableDeferred<PopopxHardwareProvisionResult>>()

  @Volatile private var attachedHost: PopopxHardwareBleHost? = null

  private val _friends = MutableStateFlow<List<PopopxHardwareFriendRecord>>(emptyList())
  val friends: StateFlow<List<PopopxHardwareFriendRecord>> = _friends.asStateFlow()

  private val _connectedNodeIds = MutableStateFlow<Set<String>>(emptySet())
  val connectedNodeIds: StateFlow<Set<String>> = _connectedNodeIds.asStateFlow()

  private val _provisionedNodeIds = MutableStateFlow<Set<String>>(emptySet())
  val provisionedNodeIds: StateFlow<Set<String>> = _provisionedNodeIds.asStateFlow()

  private val _storeCorrupt = MutableStateFlow(false)
  val storeCorrupt: StateFlow<Boolean> = _storeCorrupt.asStateFlow()

  fun attachHost(host: PopopxHardwareBleHost?) {
    attachedHost = host
  }

  fun start() {
    refreshFriends()
  }

  fun refreshFriends() {
    val loaded = store.friends()
    for (friend in loaded) {
      val hex = friend.x25519PublicHex
      if (hex.length != 64) continue
      PopopxBridgeIncomingChats.register(hex)
      val deterministic = PopopxBridgeIncomingChats.contactIdFor(hex)
      synchronized(lock) {
        if (!contactIds.containsKey(friend.nodeId)) contactIds[friend.nodeId] = deterministic
      }
    }
    _friends.value = loaded
    _provisionedNodeIds.value = _provisionedNodeIds.value +
      loaded.filter { it.relayConfiguredAtMs != null }.map { it.nodeId }
    _storeCorrupt.value = store.isCorrupt()
  }

  /** Re-materializes synthetic friend chats and bindings for every stored friend at app startup. */
  suspend fun restoreFriendContacts(): Int {
    refreshFriends()
    var restored = 0
    for (friend in store.friends()) {
      try {
        val id = registerFriendContact(friend)
        if (id > 0L) restored += 1
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w(LOG_TAG, "hardware_restore_friend_failed node=${friend.shortNodeId()} reason=${e::class.simpleName}")
      }
    }
    var restoredChats = 0
    try {
      restoredChats = PopopxMeshBridgeProductionDelivery.restoreBridgeIncomingChatRows(syntheticStore, chatsContext)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(LOG_TAG, "hardware_restore_chats_failed reason=${e::class.simpleName}")
    }
    if (restored > 0 || restoredChats > 0) {
      Log.i(LOG_TAG, "hardware_restore_done friends=$restored chats=$restoredChats")
    }
    return restored
  }

  fun isProvisioned(nodeId: String): Boolean {
    val normalized = nodeId.trim()
    if (normalized in _provisionedNodeIds.value) return true
    return store.friend(normalized)?.relayConfiguredAtMs != null
  }

  fun friendForNode(nodeId: String): PopopxHardwareFriendRecord? = store.friend(nodeId)

  fun friendForContact(contactId: Long): PopopxHardwareFriendRecord? {
    if (contactId <= 0L) return null
    val loaded = store.friends()
    if (loaded.isEmpty()) return null
    synchronized(lock) {
      contactIds.entries.firstOrNull { it.value == contactId }?.key
    }?.let { nodeId ->
      loaded.firstOrNull { it.nodeId == nodeId }?.let { return it }
    }
    PopopxBridgeIncomingChats.senderHex(contactId)?.let { hex ->
      loaded.firstOrNull { it.x25519PublicHex.equals(hex, ignoreCase = true) }?.let { return it }
    }
    return loaded.firstOrNull { friend ->
      val hex = friend.x25519PublicHex
      hex.length == 64 && PopopxBridgeIncomingChats.contactIdFor(hex) == contactId
    }
  }

  fun isHardwareContact(contactId: Long): Boolean = friendForContact(contactId) != null

  fun isConnected(nodeId: String): Boolean =
    synchronized(lock) { sessions[nodeId]?.let { !it.closed } == true }

  fun disconnect(nodeId: String? = null) {
    val closing = synchronized(lock) {
      if (nodeId == null) {
        sessions.values.toList().also { sessions.clear() }
      } else {
        listOfNotNull(sessions.remove(nodeId))
      }
    }
    for (session in closing) closeSession(session)
  }

  /** Returns null when [uri] parses and verifies; otherwise the localized-able failure reason. */
  fun validatePairingQr(uri: String): PopopxHardwareFailureReason? {
    val now = nowMs()
    val qr = parseVerifiedQr(uri, now) ?: return lastQrFailure
    if (store.isCorrupt()) return PopopxHardwareFailureReason.STORAGE
    val existing = store.friend(qr.nodeId)
    if (existing == null && store.friends().size >= PopopxHardwareStore.MAX_FRIENDS) {
      return PopopxHardwareFailureReason.FRIEND_LIMIT
    }
    return null
  }

  private var lastQrFailure: PopopxHardwareFailureReason = PopopxHardwareFailureReason.INVALID_QR

  private fun parseVerifiedQr(uri: String, now: Long): PopopxPairQr? {
    lastQrFailure = PopopxHardwareFailureReason.INVALID_QR
    return try {
      val qr = PopopxPairProtocol.qrParse(uri)
      PopopxPairProtocol.qrVerify(qr, now.toULong())
      qr
    } catch (e: CancellationException) {
      throw e
    } catch (e: PopopxPairException) {
      lastQrFailure = if (e.code == PopopxPairErrors.EXPIRED) {
        PopopxHardwareFailureReason.QR_EXPIRED
      } else {
        PopopxHardwareFailureReason.INVALID_QR
      }
      null
    } catch (_: Throwable) {
      lastQrFailure = PopopxHardwareFailureReason.INVALID_QR
      null
    }
  }

  suspend fun pair(uri: String, codeInput: String): PopopxHardwarePairResult =
    pairMutex.withLock { pairLocked(uri, codeInput) }

  private suspend fun pairLocked(uri: String, codeInput: String): PopopxHardwarePairResult {
    val now = nowMs()
    val qr = parseVerifiedQr(uri, now) ?: return PopopxHardwarePairResult.error(lastQrFailure)
    val code = parsePairCode(codeInput) ?: return PopopxHardwarePairResult.error(PopopxHardwareFailureReason.INVALID_CODE)
    if (code != qr.code) return PopopxHardwarePairResult.error(PopopxHardwareFailureReason.INVALID_CODE)
    if (store.isCorrupt()) return PopopxHardwarePairResult.error(PopopxHardwareFailureReason.STORAGE)
    val existing = store.friend(qr.nodeId)
    if (existing == null && store.friends().size >= PopopxHardwareStore.MAX_FRIENDS) {
      return PopopxHardwarePairResult.error(PopopxHardwareFailureReason.FRIEND_LIMIT)
    }
    val identity = store.identity() ?: return PopopxHardwarePairResult.error(PopopxHardwareFailureReason.STORAGE)
    val host = attachedHost ?: return PopopxHardwarePairResult.error(PopopxHardwareFailureReason.UNSUPPORTED)
    val scanStarted = TimeSource.Monotonic.markNow()
    val candidates = try {
      host.scan(scanTimeoutMs)
    } catch (e: CancellationException) {
      throw e
    } catch (_: Throwable) {
      return PopopxHardwarePairResult.error(PopopxHardwareFailureReason.BLUETOOTH_UNAVAILABLE)
    }
    val scanElapsedMs = scanStarted.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L)
    val eligible = selectHardwareScanCandidates(candidates, qr.nodeId, existing?.peripheralAddress)
    logHardwareScan(
      phase = "pair",
      elapsedMs = scanElapsedMs,
      filteredPeers = countFilteredNonHardwarePeers(candidates, existing?.peripheralAddress),
      candidateCount = candidates.size,
      eligibleCount = eligible.size,
    )
    if (eligible.isEmpty()) {
      return PopopxHardwarePairResult.error(PopopxHardwareFailureReason.DEVICE_NOT_FOUND)
    }
    var connectedLink: PopopxHardwareBleLink? = null
    var lastConnectFailure: PopopxHardwareFailureReason? = null
    for (candidate in eligible) {
      try {
        val link = withTimeoutOrNull(connectTimeoutMs) { host.connect(candidate.address) }
        if (link != null) {
          connectedLink = link
          break
        }
        lastConnectFailure = PopopxHardwareFailureReason.TIMEOUT
      } catch (e: CancellationException) {
        throw e
      } catch (t: Throwable) {
        lastConnectFailure = mapConnectFailure(t)
      }
    }
    val link = connectedLink
      ?: return PopopxHardwarePairResult.error(lastConnectFailure ?: PopopxHardwareFailureReason.DEVICE_NOT_FOUND)
    val session = HardwareSession(link)
    startPump(session)
    val deferred = CompletableDeferred<ByteArray>()
    session.pairDeferred = deferred
    var paired = false
    try {
      val hello = try {
        PopopxPairProtocol.helloCreate(identity, qr, code, now.toULong(), random)
      } catch (e: CancellationException) {
        throw e
      } catch (e: PopopxPairException) {
        return PopopxHardwarePairResult.error(helloFailure(e))
      } catch (_: Throwable) {
        return PopopxHardwarePairResult.error(PopopxHardwareFailureReason.INVALID_QR)
      }
      val helloParsed = try {
        PopopxPairProtocol.helloParse(hello)
      } catch (e: CancellationException) {
        throw e
      } catch (_: Throwable) {
        return PopopxHardwarePairResult.error(PopopxHardwareFailureReason.HANDSHAKE_REJECTED)
      }
      try {
        session.send(
          PopopxHardwarePairingFrames.pairingRequest(
            senderId = phoneSenderId(identity),
            payload = hello,
            timestampSeconds = now / 1000L,
          )
        )
      } catch (e: CancellationException) {
        throw e
      } catch (_: Throwable) {
        return PopopxHardwarePairResult.error(PopopxHardwareFailureReason.DISCONNECTED)
      }
      val ack = try {
        withTimeoutOrNull(pairTimeoutMs) { deferred.await() }
      } catch (e: CancellationException) {
        throw e
      } catch (_: Throwable) {
        return PopopxHardwarePairResult.error(PopopxHardwareFailureReason.DISCONNECTED)
      } ?: return PopopxHardwarePairResult.error(PopopxHardwareFailureReason.TIMEOUT)
      try {
        PopopxPairProtocol.ackVerify(ack, qr, helloParsed, nowMs().toULong())
      } catch (e: CancellationException) {
        throw e
      } catch (e: PopopxPairException) {
        return PopopxHardwarePairResult.error(
          when (e.code) {
            PopopxPairErrors.CODE -> PopopxHardwareFailureReason.INVALID_CODE
            PopopxPairErrors.EXPIRED -> PopopxHardwareFailureReason.QR_EXPIRED
            else -> PopopxHardwareFailureReason.HANDSHAKE_REJECTED
          }
        )
      } catch (_: Throwable) {
        return PopopxHardwarePairResult.error(PopopxHardwareFailureReason.HANDSHAKE_REJECTED)
      }
      val friend = PopopxHardwareFriendRecord.fromQr(
        qr = qr,
        pairedAtMs = now.coerceAtLeast(1L),
        peripheralAddress = link.address,
      )
      if (!store.upsertFriend(friend)) {
        return PopopxHardwarePairResult.error(PopopxHardwareFailureReason.STORAGE)
      }
      val contactId = registerFriendContact(friend)
      bindSession(session, friend, contactId)
      val replaced = synchronized(lock) {
        val previous = sessions.put(friend.nodeId, session)
        publishConnectedLocked()
        previous
      }
      if (replaced != null && replaced !== session) closeSession(replaced)
      _provisionedNodeIds.value = _provisionedNodeIds.value - friend.nodeId
      refreshFriends()
      paired = true
      Log.i(
        LOG_TAG,
        "hardware_pair_result node=${friend.shortNodeId()} ok=1 caps=${friend.caps}",
      )
      return PopopxHardwarePairResult.ok(friend, contactId)
    } finally {
      session.pairDeferred = null
      if (!paired) closeSession(session)
    }
  }

  private fun parsePairCode(input: String): Long? {
    val clean = input.trim()
    if (clean.length != PopopxPairLimits.CODE_LEN) return null
    if (clean.any { it !in '0'..'9' }) return null
    val value = clean.toLongOrNull() ?: return null
    if (value < 0L || value >= PopopxPairLimits.CODE_MOD) return null
    return value
  }

  private fun helloFailure(error: PopopxPairException): PopopxHardwareFailureReason = when (error.code) {
    PopopxPairErrors.CODE -> PopopxHardwareFailureReason.INVALID_CODE
    PopopxPairErrors.EXPIRED -> PopopxHardwareFailureReason.QR_EXPIRED
    else -> PopopxHardwareFailureReason.INVALID_QR
  }

  private suspend fun registerFriendContact(friend: PopopxHardwareFriendRecord): Long {
    val hex = friend.x25519PublicHex
    PopopxBridgeIncomingChats.register(hex)
    val fallback = PopopxBridgeIncomingChats.contactIdFor(hex)
    val registered = try {
      contactRegistrar(friend)
    } catch (e: CancellationException) {
      throw e
    } catch (_: Throwable) {
      null
    }
    val contactId = registered?.takeIf { it > 0L } ?: fallback
    synchronized(lock) { contactIds[friend.nodeId] = contactId }
    return contactId
  }

  private fun bindSession(session: HardwareSession, friend: PopopxHardwareFriendRecord, contactId: Long) {
    session.nodeId = friend.nodeId
    session.friendRecord = friend
    session.contactId = contactId
  }

  private fun contactIdForFriend(friend: PopopxHardwareFriendRecord): Long {
    synchronized(lock) { contactIds[friend.nodeId] }?.let { return it }
    val hex = friend.x25519PublicHex
    PopopxBridgeIncomingChats.register(hex)
    val id = PopopxBridgeIncomingChats.contactIdFor(hex)
    synchronized(lock) { contactIds[friend.nodeId] = id }
    return id
  }

  private fun phoneSenderId(identity: PopopxPairIdentity): ByteArray {
    val direct = identity.x25519Public.copyOfRange(0, PopopxHardwareMeshLimits.SENDER_BYTES)
    if (!direct.all { it == 0.toByte() } &&
      !direct.contentEquals(PopopxHardwarePairingFrames.NODE_SENDER_ID)
    ) {
      return direct
    }
    val material = identity.x25519Public + identity.ed25519Public
    val derived = MessageDigest.getInstance("SHA-256").digest(material)
      .copyOfRange(0, PopopxHardwareMeshLimits.SENDER_BYTES)
    if (derived.all { it == 0.toByte() }) derived[0] = 1
    return derived
  }

  private fun mapConnectFailure(error: Throwable): PopopxHardwareFailureReason {
    val message = (error.message ?: "").lowercase()
    return when {
      "timed out" in message || "timeout" in message -> PopopxHardwareFailureReason.TIMEOUT
      "unavailable" in message || "off" in message || "denied" in message || "permission" in message ->
        PopopxHardwareFailureReason.BLUETOOTH_UNAVAILABLE
      else -> PopopxHardwareFailureReason.DISCONNECTED
    }
  }

  private fun startPump(session: HardwareSession) {
    session.pumpJob = scope.launch(Dispatchers.Default) {
      try {
        session.link.frames.collect { frame ->
          try {
            handleFrame(session, frame)
          } catch (e: CancellationException) {
            throw e
          } catch (error: Throwable) {
            Log.w(
              LOG_TAG,
              "hardware_frame_failed node=${session.nodeId?.take(12) ?: "-"} reason=${error::class.simpleName}",
            )
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (error: Throwable) {
        Log.w(
          LOG_TAG,
          "hardware_link_failed node=${session.nodeId?.take(12) ?: "-"} reason=${error::class.simpleName}",
        )
      } finally {
        markClosed(session, cancelPump = false)
      }
    }
  }

  private fun closeSession(session: HardwareSession) {
    markClosed(session, cancelPump = true)
  }

  private fun markClosed(session: HardwareSession, cancelPump: Boolean) {
    val wasOpen = synchronized(lock) {
      if (session.closed) {
        false
      } else {
        session.closed = true
        session.nodeId?.let { nodeId ->
          if (sessions[nodeId] === session) sessions.remove(nodeId)
        }
        publishConnectedLocked()
        true
      }
    }
    if (!wasOpen) return
    val error = PopopxHardwareBleException("link closed")
    session.pairDeferred?.let { if (!it.isCompleted) it.completeExceptionally(error) }
    session.takeProvisionWaiter()?.let { if (!it.isCompleted) it.completeExceptionally(error) }
    if (cancelPump) session.pumpJob?.cancel()
    try {
      session.link.close()
    } catch (_: Throwable) {
    }
  }

  private fun publishConnectedLocked() {
    val connected = sessions.values
      .filter { !it.closed && it.nodeId != null }
      .mapNotNull { it.nodeId }
      .toSet()
    _connectedNodeIds.value = connected
  }

  private suspend fun handleFrame(session: HardwareSession, frame: ByteArray) {
    val packet = PopopxHardwareMeshPacket.decode(frame) ?: return
    if (!PopopxHardwarePairingFrames.isNodeSender(packet.senderId)) return
    if (packet.type == PopopxHardwareMeshType.FRAGMENT.wireValue) {
      val outcome = session.assembler.append(packet, nowMs())
      if (outcome.kind != PopopxHardwareAppendKind.COMPLETE) return
      val data = outcome.data ?: return
      handleNodePayload(session, outcome.originalType, data)
      return
    }
    handleNodePayload(session, packet.type, packet.payload)
  }

  private suspend fun handleNodePayload(session: HardwareSession, type: Int, payload: ByteArray) {
    when (type) {
      PopopxHardwareMeshType.PAIRING_ACK.wireValue -> {
        val channel = PopopxHardwarePairingFrames.parseChannelPayload(payload)
        if (channel != null) {
          handleChannelPacket(session, channel.kind, channel.blob)
          return
        }
        val waiter = session.pairDeferred
        if (waiter != null && !waiter.isCompleted) waiter.complete(payload.copyOf())
      }
      PopopxHardwareMeshType.DELIVERY_ACK.wireValue,
      PopopxHardwareMeshType.BRIDGED_ACK.wireValue,
      -> {
        val argument = PopopxHardwareControl.parse(payload)?.argument ?: payload
        val id = PopopxHardwareBridgeCrypto.normalizeMessageId(argument)?.toString(Charsets.UTF_8) ?: return
        handleBridgeAck(session, id, nowMs())
      }
      PopopxHardwareMeshType.MESSAGE.wireValue -> handleNodeEnvelope(session, payload)
      PopopxHardwareMeshType.MESH_BRIDGE.wireValue -> handleNodeBridge(session, payload)
      else -> Unit
    }
  }

  private fun handleChannelPacket(session: HardwareSession, kind: Int, blob: ByteArray) {
    val provisionWaiter = if (kind == PROVISION_CHANNEL_KIND) session.takeProvisionWaiter() else null
    if (kind == PROVISION_CHANNEL_KIND && provisionWaiter == null) return
    val friend = session.friendRecord
    val identity = store.identity()
    if (friend == null || identity == null) {
      if (provisionWaiter != null && !provisionWaiter.isCompleted) provisionWaiter.complete(false)
      return
    }
    val opened = try {
      PopopxPairProtocol.channelOpen(identity.x25519Private, kind, blob)
    } catch (e: CancellationException) {
      throw e
    } catch (_: Throwable) {
      if (provisionWaiter != null && !provisionWaiter.isCompleted) provisionWaiter.complete(false)
      return
    }
    if (!opened.senderPublic.contentEquals(friend.x25519PublicBytes)) {
      opened.plaintext.fill(0)
      if (provisionWaiter != null && !provisionWaiter.isCompleted) provisionWaiter.complete(false)
      return
    }
    val plaintext = opened.plaintext
    try {
      when (kind) {
        1 -> {
          // The node seals "ACK" on its pair channel; nothing else is expected on kind 1.
          if (!plaintext.contentEquals(EXPECTED_CHANNEL_ACK.encodeToByteArray())) {
            Log.w(LOG_TAG, "hardware_channel_ack_ignored node=${friend.shortNodeId()}")
          }
        }
        PROVISION_CHANNEL_KIND -> {
          val ok = plaintext.contentEquals(EXPECTED_PROVISION_OK.encodeToByteArray())
          if (provisionWaiter != null && !provisionWaiter.isCompleted) provisionWaiter.complete(ok)
          Log.i(
            LOG_TAG,
            "hardware_provision_channel node=${friend.shortNodeId()} ok=${if (ok) 1 else 0}",
          )
        }
      }
    } finally {
      plaintext.fill(0)
      opened.senderPublic.fill(0)
    }
  }

  private suspend fun handleNodeEnvelope(session: HardwareSession, payload: ByteArray) {
    val friend = session.friendRecord ?: return
    val envelope = PopopxMeshEnvelope.decode(payload) ?: return
    if (envelope.kind != PopopxMeshEnvelope.Kind.TEXT) return
    val id = PopopxSyntheticInboxStore.normalizeKey(envelope.id) ?: return
    val text = envelope.body
    if (text.isEmpty()) return
    val receivedAtMs = nowMs()
    val timestampMs = resolveHardwareInboundTimestamp(envelope.sentAt, receivedAtMs)
    deliverFriendText(friend, id, text, timestampMs)
    if (isAckableBridgeId(id)) sendAck(session, id, receivedAtMs)
  }

  private suspend fun handleNodeBridge(session: HardwareSession, payload: ByteArray) {
    val parsed = PopopxHardwareBridgeJson.parse(payload) ?: return
    val identity = store.identity() ?: return
    val opened = try {
      PopopxHardwareBridgeCrypto.open(identity.x25519Private, parsed.ciphertext, parsed.rawMessageId)
    } catch (e: CancellationException) {
      throw e
    } catch (_: Throwable) {
      return
    }
    val senderHex = PopopxHardwareCodec.hex(opened.senderPublicKey)
    val friend = session.friendRecord?.takeIf { it.x25519PublicHex.equals(senderHex, ignoreCase = true) }
      ?: store.friendByX25519Public(senderHex)
      ?: return
    val rawId = PopopxHardwareBridgeCrypto.normalizeMessageId(parsed.rawMessageId)?.toString(Charsets.UTF_8) ?: return
    val id = PopopxSyntheticInboxStore.normalizeKey(rawId) ?: return
    val decodedEnvelope = PopopxMeshEnvelope.decode(opened.plaintext)
    val text = when {
      decodedEnvelope == null -> opened.plaintext.toString(Charsets.UTF_8)
      decodedEnvelope.kind == PopopxMeshEnvelope.Kind.TEXT -> decodedEnvelope.body
      else -> ""
    }
    if (text.isEmpty() || text.encodeToByteArray().size > ASSEMBLER_MAX_BYTES) return
    val receivedAtMs = nowMs()
    val timestampMs = resolveHardwareInboundTimestamp(decodedEnvelope?.sentAt ?: 0L, receivedAtMs)
    deliverFriendText(friend, id, text, timestampMs)
    if (isAckableBridgeId(id)) sendAck(session, id, receivedAtMs)
  }

  private suspend fun deliverFriendText(
    friend: PopopxHardwareFriendRecord,
    normalizedMessageId: String,
    text: String,
    timestampMs: Long,
  ): Boolean {
    val contactId = contactIdForFriend(friend)
    if (syntheticStore.containsMatching(normalizedMessageId)) return false
    val alreadyInMemory = PopopxBridgeIncomingChats.items(contactId).any { item ->
      item.meta.msgUuid?.trim()?.lowercase() == normalizedMessageId ||
        item.meta.itemSharedMsgId?.trim()?.lowercase() == normalizedMessageId
    }
    if (alreadyInMemory) return false
    val entry = PopopxSyntheticInboxMessage(
      localItemId = PopopxSyntheticInboxStore.itemIdFor(normalizedMessageId),
      sharedMsgId = normalizedMessageId,
      text = text,
      routedContactId = contactId,
      receivedAtMs = timestampMs,
      senderMeshPublicKeyHex = friend.x25519PublicHex,
      source = PopopxSyntheticInboxMessage.SOURCE_BRIDGE,
      direction = PopopxSyntheticInboxMessage.DIRECTION_INBOUND,
      messageId = normalizedMessageId,
      read = false,
    )
    if (!syntheticStore.append(entry)) return false
    val item = entry.toChatItem()
    PopopxBridgeIncomingChats.recordItem(contactId, item)
    try {
      deliverInbound(contactId, item)
    } catch (e: CancellationException) {
      throw e
    } catch (error: Throwable) {
      Log.w(LOG_TAG, "hardware_inbound_deliver_failed node=${friend.shortNodeId()} reason=${error::class.simpleName}")
    }
    Log.i(
      LOG_TAG,
      "hardware_rx_text node=${friend.shortNodeId()} message=${normalizedMessageId.take(16)} bytes=${text.encodeToByteArray().size}",
    )
    return true
  }

  private suspend fun handleBridgeAck(session: HardwareSession, messageId: String, now: Long) {
    val friend = session.friendRecord ?: return
    val contactId = session.contactId ?: contactIdForFriend(friend)
    val entry = offlineQueue.entry(messageId)
    if (entry != null && (entry.contactId <= 0L || entry.contactId == contactId)) {
      try {
        PopopxOfflineMessaging.markDelivered(
          contactId = contactId,
          messageId = entry.messageId,
          nowMs = now,
          store = offlineQueue,
        )
      } catch (e: CancellationException) {
        throw e
      } catch (error: Throwable) {
        Log.w(LOG_TAG, "hardware_ack_ledger_failed reason=${error::class.simpleName}")
      }
    }
    try {
      syntheticStore.setOutboundStatus(messageId, PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED)
    } catch (e: CancellationException) {
      throw e
    } catch (_: Throwable) {
    }
    PopopxBridgeIncomingChats.updateSentMessageStatus(
      contactId,
      messageId,
      CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete),
    )
    Log.i(
      LOG_TAG,
      "hardware_ack node=${friend.shortNodeId()} message=${messageId.take(16)}",
    )
  }

  private fun isAckableBridgeId(messageId: String): Boolean =
    messageId.length == 32 && messageId.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

  private suspend fun sendAck(session: HardwareSession, messageId: String, now: Long) {
    val identity = store.identity() ?: return
    val payload = (ACK_PAYLOAD_PREFIX + messageId).encodeToByteArray()
    val packet = PopopxHardwareMeshPacket(
      type = PopopxHardwareMeshType.BRIDGED_ACK.wireValue,
      ttl = PopopxHardwareMeshLimits.HOP_TTL_DEFAULT,
      timestamp = now / 1000L,
      senderId = phoneSenderId(identity),
      recipientId = PopopxHardwarePairingFrames.NODE_SENDER_ID,
      payload = payload,
    )
    try {
      session.send(packet)
    } catch (e: CancellationException) {
      throw e
    } catch (_: Throwable) {
    }
  }

  private suspend fun ensureSessionForFriend(friend: PopopxHardwareFriendRecord): SessionConnectResult {
    synchronized(lock) { sessions[friend.nodeId]?.takeIf { !it.closed } }?.let { existing ->
      if (existing.friendRecord == null) {
        bindSession(existing, friend, contactIdForFriend(friend))
      }
      return SessionConnectResult(existing, null)
    }
    return connectMutex.withLock {
      synchronized(lock) { sessions[friend.nodeId]?.takeIf { !it.closed } }?.let { existing ->
        if (existing.friendRecord == null) {
          bindSession(existing, friend, contactIdForFriend(friend))
        }
        return@withLock SessionConnectResult(existing, null)
      }
      val host = attachedHost
        ?: return@withLock SessionConnectResult(null, PopopxHardwareFailureReason.BLUETOOTH_UNAVAILABLE)
      val address = friend.peripheralAddress?.trim()?.takeIf { it.isNotEmpty() }
        ?: return@withLock SessionConnectResult(null, PopopxHardwareFailureReason.DISCONNECTED)
      val (link, failure) = reconnectLinkForFriend(host, friend, address)
      val connectedLink = link
        ?: return@withLock SessionConnectResult(null, failure ?: PopopxHardwareFailureReason.DISCONNECTED)
      val refreshed = if (connectedLink.address != friend.peripheralAddress) {
        val updated = friend.copy(peripheralAddress = connectedLink.address)
        if (store.upsertFriend(updated)) {
          refreshFriends()
          updated
        } else {
          friend
        }
      } else {
        friend
      }
      val session = HardwareSession(connectedLink)
      bindSession(session, refreshed, contactIdForFriend(refreshed))
      val raced = synchronized(lock) {
        val current = sessions[friend.nodeId]
        if (current != null && !current.closed) {
          current
        } else {
          sessions[friend.nodeId] = session
          publishConnectedLocked()
          null
        }
      }
      if (raced != null) {
        try {
          connectedLink.close()
        } catch (_: Throwable) {
        }
        return@withLock SessionConnectResult(raced, null)
      }
      startPump(session)
      SessionConnectResult(session, null)
    }
  }

  private fun countFilteredNonHardwarePeers(
    candidates: List<PopopxHardwareNearbyPeripheral>,
    cachedAddress: String?,
  ): Int {
    val normalizedCached = cachedAddress?.trim()?.takeIf { it.isNotEmpty() }
    return candidates.count { candidate ->
      candidate.nodeId.isNullOrBlank() &&
        !isPopopxHardwareName(candidate.name) &&
        (normalizedCached == null || !candidate.address.trim().equals(normalizedCached, ignoreCase = true))
    }
  }

  private fun logHardwareScan(
    phase: String,
    elapsedMs: Long,
    filteredPeers: Int,
    candidateCount: Int,
    eligibleCount: Int,
  ) {
    Log.i(
      LOG_TAG,
      "hardware_scan_done phase=$phase scan_elapsed_ms=$elapsedMs filtered_peers=$filteredPeers " +
        "candidates=$candidateCount eligible=$eligibleCount",
    )
  }

  private fun isHardwareScanCandidate(
    candidate: PopopxHardwareNearbyPeripheral,
    targetNodeId: String,
    cachedAddress: String?,
  ): Boolean {
    val candidateNodeId = candidate.nodeId?.trim().orEmpty()
    if (candidateNodeId.isNotEmpty()) return candidateNodeId == targetNodeId
    val hardwareName = isPopopxHardwareName(candidate.name)
    val cachedMatch = cachedAddress != null &&
      candidate.address.trim().equals(cachedAddress, ignoreCase = true)
    if (!hardwareName && !cachedMatch) return false
    val services = candidate.serviceUuids.map { it.trim() }.filter { it.isNotEmpty() }
    return services.isEmpty() ||
      services.any { it.equals(NORMALIZED_GATT_SERVICE_UUID, ignoreCase = true) }
  }

  private fun selectHardwareScanCandidates(
    candidates: List<PopopxHardwareNearbyPeripheral>,
    targetNodeId: String,
    cachedAddress: String?,
  ): List<PopopxHardwareNearbyPeripheral> {
    val normalizedCached = cachedAddress?.trim()?.takeIf { it.isNotEmpty() }
    return candidates
      .filter { isHardwareScanCandidate(it, targetNodeId, normalizedCached) }
      .sortedWith(
        compareBy<PopopxHardwareNearbyPeripheral> {
          when {
            it.nodeId?.trim() == targetNodeId -> 0
            normalizedCached != null &&
              it.address.trim().equals(normalizedCached, ignoreCase = true) -> 1
            else -> 2
          }
        }
          .thenByDescending { it.rssi }
          .thenBy { it.address.lowercase() }
      )
  }

  private suspend fun reconnectLinkForFriend(
    host: PopopxHardwareBleHost,
    friend: PopopxHardwareFriendRecord,
    storedAddress: String,
  ): Pair<PopopxHardwareBleLink?, PopopxHardwareFailureReason?> {
    var failure: PopopxHardwareFailureReason? = null
    val direct = try {
      withTimeoutOrNull(connectTimeoutMs) { host.connect(storedAddress) }
    } catch (e: CancellationException) {
      throw e
    } catch (t: Throwable) {
      failure = mapConnectFailure(t)
      null
    }
    if (direct != null) return direct to null
    if (failure == null) failure = PopopxHardwareFailureReason.TIMEOUT
    val scanStarted = TimeSource.Monotonic.markNow()
    val candidates = try {
      host.scan(scanTimeoutMs)
    } catch (e: CancellationException) {
      throw e
    } catch (_: Throwable) {
      emptyList()
    }
    val scanElapsedMs = scanStarted.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L)
    val ordered = selectHardwareScanCandidates(candidates, friend.nodeId, storedAddress)
    logHardwareScan(
      phase = "reconnect",
      elapsedMs = scanElapsedMs,
      filteredPeers = countFilteredNonHardwarePeers(candidates, storedAddress),
      candidateCount = candidates.size,
      eligibleCount = ordered.size,
    )
    if (ordered.isEmpty()) return null to PopopxHardwareFailureReason.DEVICE_NOT_FOUND
    for (candidate in ordered) {
      try {
        val link = withTimeoutOrNull(connectTimeoutMs) { host.connect(candidate.address) }
        if (link != null) {
          Log.i(
            LOG_TAG,
            "hardware_connect_rediscovered node=${friend.shortNodeId()} candidates=${ordered.size} " +
              "changed=${if (link.address == friend.peripheralAddress) 0 else 1}",
          )
          return link to null
        }
        failure = PopopxHardwareFailureReason.TIMEOUT
      } catch (e: CancellationException) {
        throw e
      } catch (t: Throwable) {
        failure = mapConnectFailure(t)
      }
    }
    return null to (failure ?: PopopxHardwareFailureReason.DEVICE_NOT_FOUND)
  }

  private fun markProvisioned(nodeId: String) {
    val trimmed = nodeId.trim()
    if (trimmed.isEmpty()) return
    _provisionedNodeIds.value = _provisionedNodeIds.value + trimmed
    val existing = store.friend(trimmed) ?: return
    val updated = existing.copy(relayConfiguredAtMs = nowMs().coerceAtLeast(1L))
    if (store.upsertFriend(updated)) refreshFriends()
  }

  suspend fun provisionOneTap(nodeId: String): PopopxHardwareProvisionResult {
    val normalized = nodeId.trim()
    if (normalized.isEmpty()) return PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.NOT_PAIRED)
    val flight: CompletableDeferred<PopopxHardwareProvisionResult>
    val owner: Boolean
    synchronized(oneTapLock) {
      val existing = oneTapFlights[normalized]
      if (existing != null) {
        flight = existing
        owner = false
      } else {
        flight = CompletableDeferred()
        oneTapFlights[normalized] = flight
        owner = true
      }
    }
    if (!owner) return flight.await()
    var cancelled: CancellationException? = null
    val result = try {
      provisionOneTapLocked(normalized)
    } catch (e: CancellationException) {
      cancelled = e
      null
    } catch (_: Throwable) {
      PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.CRYPTO)
    }
    synchronized(oneTapLock) {
      if (oneTapFlights[normalized] === flight) oneTapFlights.remove(normalized)
    }
    if (cancelled != null) {
      flight.completeExceptionally(cancelled)
      throw cancelled
    }
    val completed = result ?: PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.CRYPTO)
    flight.complete(completed)
    return completed
  }

  suspend fun oneTapProvision(nodeId: String): PopopxHardwareProvisionResult = provisionOneTap(nodeId)

  private suspend fun provisionOneTapLocked(nodeId: String): PopopxHardwareProvisionResult {
    if (store.isCorrupt()) return PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.STORAGE)
    val friend = store.friend(nodeId)
      ?: return PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.NOT_PAIRED)
    store.identity() ?: return PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.STORAGE)
    val active = try {
      activeRelayProvider.load()
    } catch (e: CancellationException) {
      throw e
    } catch (_: Throwable) {
      return PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.PROVISION_INVALID)
    }
    val provision = PopopxHardwareOneTapProvisioning.generate(friend.nodeId, active, random)
      ?: return PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.PROVISION_INVALID)
    val encoded = try {
      PopopxPairProtocol.provisionEncode(provision)
    } catch (e: CancellationException) {
      throw e
    } catch (_: Throwable) {
      return PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.PROVISION_INVALID)
    } finally {
      PopopxHardwareOneTapProvisioning.wipe(provision)
    }
    return submitEncodedProvision(friend.nodeId, encoded)
  }

  private fun provisionDigest(encoded: ByteArray): String =
    PopopxHardwareCodec.hex(MessageDigest.getInstance("SHA-256").digest(encoded))

  suspend fun provision(nodeId: String, provision: PopopxPairProvision): PopopxHardwareProvisionResult {
    val normalized = nodeId.trim()
    if (store.isCorrupt()) return PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.STORAGE)
    store.friend(normalized) ?: return PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.NOT_PAIRED)
    store.identity() ?: return PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.STORAGE)
    val encoded = try {
      PopopxPairProtocol.provisionEncode(provision)
    } catch (e: CancellationException) {
      throw e
    } catch (_: Throwable) {
      return PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.PROVISION_INVALID)
    }
    return submitEncodedProvision(normalized, encoded)
  }

  private suspend fun submitEncodedProvision(
    nodeId: String,
    encoded: ByteArray,
  ): PopopxHardwareProvisionResult {
    val key = ProvisionFlightKey(nodeId, provisionDigest(encoded))
    val flight: CompletableDeferred<PopopxHardwareProvisionResult>
    val owner: Boolean
    synchronized(provisionFlightLock) {
      val existing = provisionFlights[key]
      if (existing != null) {
        flight = existing
        owner = false
      } else {
        flight = CompletableDeferred()
        provisionFlights[key] = flight
        owner = true
      }
    }
    if (!owner) {
      encoded.fill(0)
      return flight.await()
    }
    var cancelled: CancellationException? = null
    val result = try {
      provisionMutex.withLock { provisionEncodedLocked(nodeId, encoded) }
    } catch (e: CancellationException) {
      cancelled = e
      null
    } catch (_: Throwable) {
      PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.DISCONNECTED)
    } finally {
      encoded.fill(0)
      synchronized(provisionFlightLock) {
        if (provisionFlights[key] === flight) provisionFlights.remove(key)
      }
    }
    if (cancelled != null) {
      flight.completeExceptionally(cancelled)
      throw cancelled
    }
    val completed = result ?: PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.DISCONNECTED)
    flight.complete(completed)
    return completed
  }

  private suspend fun provisionEncodedLocked(
    nodeId: String,
    encoded: ByteArray,
  ): PopopxHardwareProvisionResult {
    if (store.isCorrupt()) return PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.STORAGE)
    val friend = store.friend(nodeId) ?: return PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.NOT_PAIRED)
    val identity = store.identity() ?: return PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.STORAGE)
    var sealedBlob: ByteArray? = null
    try {
      val connected = ensureSessionForFriend(friend)
      val session = connected.session
        ?: return PopopxHardwareProvisionResult.error(connected.failure ?: PopopxHardwareFailureReason.DISCONNECTED)
      val blob = try {
        PopopxPairProtocol.channelSeal(
          senderPrivate = identity.x25519Private,
          recipientPublic = friend.x25519PublicBytes,
          kind = PROVISION_CHANNEL_KIND,
          plaintext = encoded,
          random = random,
        )
      } catch (e: CancellationException) {
        throw e
      } catch (_: Throwable) {
        return PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.CRYPTO)
      } finally {
        encoded.fill(0)
      }
      sealedBlob = blob
      val payload = try {
        PopopxHardwarePairingFrames.channelPayload(PROVISION_CHANNEL_KIND, blob)
      } catch (e: CancellationException) {
        throw e
      } catch (_: Throwable) {
        return PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.PROVISION_INVALID)
      } finally {
        blob.fill(0)
        sealedBlob = null
      }
      val deferred = CompletableDeferred<Boolean>()
      if (!session.installProvisionWaiter(deferred)) {
        return PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.DISCONNECTED)
      }
      val packet = try {
        PopopxHardwarePairingFrames.pairingRequest(
          senderId = phoneSenderId(identity),
          payload = payload,
          timestampSeconds = nowMs() / 1000L,
        )
      } catch (e: CancellationException) {
        session.clearProvisionWaiter(deferred)
        throw e
      } catch (_: Throwable) {
        session.clearProvisionWaiter(deferred)
        return PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.PROVISION_INVALID)
      }
      try {
        session.send(packet)
      } catch (e: CancellationException) {
        session.clearProvisionWaiter(deferred)
        throw e
      } catch (t: Throwable) {
        session.clearProvisionWaiter(deferred)
        return PopopxHardwareProvisionResult.error(mapConnectFailure(t))
      }
      val answer = try {
        withTimeoutOrNull(provisionTimeoutMs) { deferred.await() }
      } catch (e: CancellationException) {
        session.clearProvisionWaiter(deferred)
        throw e
      } catch (_: Throwable) {
        session.clearProvisionWaiter(deferred)
        return PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.DISCONNECTED)
      } finally {
        session.clearProvisionWaiter(deferred)
      }
      if (answer == null) {
        Log.i(LOG_TAG, "hardware_provision_result node=${friend.shortNodeId()} ok=0 timeout=1")
        return PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.TIMEOUT)
      }
      Log.i(LOG_TAG, "hardware_provision_result node=${friend.shortNodeId()} ok=${if (answer) 1 else 0}")
      return if (answer) {
        markProvisioned(friend.nodeId)
        PopopxHardwareProvisionResult.Success
      } else {
        PopopxHardwareProvisionResult.error(PopopxHardwareFailureReason.PROVISION_REJECTED)
      }
    } finally {
      encoded.fill(0)
      sealedBlob?.fill(0)
    }
  }

  suspend fun sendDirectText(
    chat: Chat,
    cInfo: ChatInfo.Direct,
    text: String,
    messageId: String = newMessageId(),
  ): ChatItem? {
    val plain = text.encodeToByteArray()
    if (plain.isEmpty() || plain.size > PopopxHardwareMeshLimits.BRIDGE_MAX_PLAINTEXT) return null
    if (store.isCorrupt()) return null
    val contactId = cInfo.contact.contactId
    val friend = friendForContact(contactId) ?: return null
    val identity = store.identity() ?: return null
    val friendKey = friend.x25519PublicBytes
    if (friendKey.size != PopopxHardwareCodec.KEY_BYTES) return null
    val normalizedId = try {
      PopopxHardwareBridgeCrypto.normalizeMessageId(messageId)?.toString(Charsets.UTF_8)
    } catch (e: CancellationException) {
      throw e
    } catch (_: Throwable) {
      null
    } ?: return null
    val sealed = try {
      PopopxHardwareBridgeCrypto.seal(
        senderPrivate = identity.x25519Private,
        recipientPublic = friendKey,
        messageId = normalizedId.encodeToByteArray(),
        plaintext = plain,
      )
    } catch (e: CancellationException) {
      throw e
    } catch (_: Throwable) {
      return null
    }
    val payload = try {
      PopopxHardwareBridgeJson.encode(normalizedId, sealed)
    } catch (e: CancellationException) {
      throw e
    } catch (_: Throwable) {
      return null
    }
    val connected = ensureSessionForFriend(friend)
    val session = connected.session ?: return null
    val timestamp = nowMs()
    val queued = PopopxOfflineMessaging.presentQueued(
      chat = chat,
      chatInfo = cInfo,
      text = text,
      messageId = normalizedId,
      timestampMillis = timestamp,
      pendingSmp = false,
      store = offlineQueue,
    )
    val packet = PopopxHardwareMeshPacket(
      type = PopopxHardwareMeshType.MESH_BRIDGE.wireValue,
      ttl = PopopxHardwareMeshLimits.HOP_TTL_DEFAULT,
      timestamp = timestamp / 1000L,
      senderId = phoneSenderId(identity),
      recipientId = PopopxHardwarePairingFrames.NODE_SENDER_ID,
      payload = payload,
    )
    val sent = try {
      session.send(packet)
      true
    } catch (e: CancellationException) {
      throw e
    } catch (_: Throwable) {
      false
    }
    if (!sent) {
      Log.i(
        LOG_TAG,
        "hardware_send_queued message=${normalizedId.take(16)} node=${friend.shortNodeId()} bytes=${payload.size}",
      )
      return offlineQueue.entry(normalizedId)?.toChatItem() ?: queued
    }
    PopopxOfflineMessaging.markBleSent(
      messageId = normalizedId,
      viaBridge = false,
      nowMs = timestamp,
      store = offlineQueue,
    )
    val sentItem = offlineQueue.entry(normalizedId)?.toChatItem() ?: queued
    PopopxBridgeIncomingChats.journalOutbound(contactId, sentItem, store = syntheticStore)
    Log.i(
      LOG_TAG,
      "hardware_send_sent message=${normalizedId.take(16)} node=${friend.shortNodeId()} bytes=${payload.size}",
    )
    return sentItem
  }
}
