package chat.popopx.common.mesh

import chat.popopx.common.platform.Log
import chat.popopx.common.platform.tmpDir
import java.io.File
import java.util.concurrent.Executors
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One entry of the held-send queue, shaped for the settings UI. */
class PopopxPendingForwardInfo(
  val messageId: String,
  val packetType: PopopxMeshMessageType?,
  val peerMeshPublicKeyHex: String?,
  val recipientPeerIDHex: String?,
  val queuedAtMillis: Long,
  val attempts: Int,
  val payloadBytes: Int,
  val groupIDHex: String?,
  val groupName: String?,
) {
  val kind: String
    get() = when (packetType) {
      PopopxMeshMessageType.GROUP_MESSAGE -> "group"
      PopopxMeshMessageType.GROUP_STATE -> "groupState"
      PopopxMeshMessageType.NOISE_ENCRYPTED -> "direct"
      PopopxMeshMessageType.MESSAGE -> "broadcast"
      else -> packetType?.name?.lowercase() ?: "unknown"
    }
}

/**
 * The mesh's only façade — a port of
 * `apps/ios/PopopxMeshKit/Sources/PopopxMeshKit/Engine/PopopxMeshEngine.swift`. It owns the radio, the
 * per-peer Noise sessions, the fragment path, the flood decisions and the identity key, and everything
 * above it talks to this type or to the event hub and never to the transport.
 *
 * Two invariants hold it together, and they are iOS' verbatim: a peer is only ever addressed by a public
 * key that a handshake or an announce proved, never by the 8-byte wire id alone; and every packet that is
 * neither for us nor seen before is re-flooded once, with one hop less, never back out of the link it came
 * in on.
 *
 * iOS is an `actor`. Here the same confinement is one thread — [dispatcher] — and every field below is
 * touched only from it, so a transport callback and a UI call cannot interleave inside one decision. The
 * difference that matters is *suspension*: iOS blocks an actor hop on `Task.sleep`, and a single thread
 * would be lost for the duration, so every wait in this file is a suspension (`delay`, a
 * [CompletableDeferred]) rather than a park. The relay jitter, the connect timeout and the maintenance
 * tick all yield the thread.
 *
 * The private-group layer, pairings and pending-forward queue live beside the Noise session table:
 * `groupState` / `groupMessage` frames route to the group coordinator, announces carry `signpub`, and
 * handshake admission consults the persisted pairing policy and binding store.
 */
class PopopxMeshEngine(
  private val config: PopopxMeshConfig = PopopxMeshConfig.default,
  private val transport: PopopxBLETransporting = popopxBLETransport(config),
  private val hub: PopopxMeshEventHub = PopopxMeshEventHub.shared,
  private val secrets: PopopxMeshSecretStoring = PopopxMeshSecretStore(),
  /** Epoch milliseconds. Injectable so the TTL, ageing and handshake-timeout paths are testable. */
  private val nowMillis: () -> Long = { System.currentTimeMillis() },
  /** Seconds, drawn from `relayMinDelay...relayMaxDelay`. A test pins it to 0 to keep the flood synchronous. */
  private val relayDelay: () -> Double = { Random.nextDouble(config.relayMinDelay, config.relayMaxDelay) },
  /** Where durable group metadata lives; tests inject a temp directory so cases cannot collide. */
  private val groupDirectory: File = File(File(tmpDir, "popopx"), PopopxMeshSecretStore.DIRECTORY_NAME),
  private val pairingPolicyStore: PopopxMeshPairingPolicyStore = PopopxMeshPairingPolicyStore(),
  private val groupHub: PopopxMeshGroupEventHub = PopopxMeshGroupEventHub.shared,
  private val pairingHub: PopopxMeshPairingEventHub = PopopxMeshPairingEventHub.shared,
  /** Outbound default hop TTL override; null reads the persisted advanced choice (protocol default 5). */
  private val defaultHopTTL: Int? = null,
  /** Mesh-to-Internet bridge gate; null means this node is never online for bridging. */
  private val bridgeService: PopopxMeshBridgeService? = null,
  private val riskCounters: PopopxMeshSecurityRiskCounters = PopopxMeshSecurityRiskCounters.shared,
) : PopopxBLETransportDelegate {
  private var configuredDefaultHopTtl: Int = PopopxMeshHopPolicy.clamped(
    defaultHopTTL ?: PopopxMeshAdvancedSettings().defaultHopTTL(),
  )
  private val effectiveBridgeService: PopopxMeshBridgeService =
    // No injected service means this node never bridges, regardless of the privacy switch.
    bridgeService ?: PopopxMeshBridgeService(enabledProvider = { false }, onlineProvider = { false })

  /**
   * Everything about one peer that is not the public key. iOS keeps this in a struct and writes the whole
   * value back after mutating a copy; here it is a reference held by the table, so a field assignment is
   * the write-back.
   */
  private class PeerRecord(
    val meshPublicKeyHex: String,
    var peerID: PopopxMeshPeerID,
    var nickname: String?,
    var hopCount: Int,
    var lastSeenAtMillis: Long,
    var isDirect: Boolean,
    val linkIDs: MutableSet<String> = LinkedHashSet(),
    var session: PopopxNoiseSession? = null,
    var handshake: PopopxNoiseXXHandshake? = null,
    /** When our msg1 went out, so a stalled initiator is retried instead of hanging forever. */
    var handshakeStartedAtMillis: Long? = null,
    var capabilities: Set<String> = emptySet(),
  ) {
    /** Engine convention, and iOS': `rssi` is always null here even though the link table records it. */
    val peer: PopopxMeshPeer
      get() = PopopxMeshPeer(
        peerID = peerID,
        meshPublicKey = meshPublicKeyHex.meshHexToBytes(),
        nickname = nickname,
        hopCount = hopCount,
        lastSeenAtMillis = lastSeenAtMillis,
        rssi = null,
        isDirect = isDirect,
        capabilities = capabilities,
      )
  }

  private val executor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "popopx-mesh-engine").apply { isDaemon = true }
  }
  private val dispatcher: CoroutineDispatcher = executor.asCoroutineDispatcher()
  private val scope = CoroutineScope(SupervisorJob() + dispatcher)

  @Volatile private var identityValue: PopopxMeshIdentity = loadOrMakeIdentity(secrets)

  @Volatile private var reverseBridgeListener: PopopxReverseMeshEngineListener? = null
  @Volatile private var crossCarrierListener: PopopxCrossCarrierEngineListener? = null
  @Volatile private var announceCapabilitiesProvider: (() -> Set<String>)? = null

  fun setReverseBridgeListener(listener: PopopxReverseMeshEngineListener?) {
    reverseBridgeListener = listener
  }

  fun setCrossCarrierListener(listener: PopopxCrossCarrierEngineListener?) {
    crossCarrierListener = listener
  }

  fun setAnnounceCapabilitiesProvider(provider: (() -> Set<String>)?) {
    announceCapabilitiesProvider = provider
  }

  /** Engine-local view of the identity: reads are confined to [dispatcher] like everything else. */
  private val identity: PopopxMeshIdentity get() = identityValue

  private val peersByHex = HashMap<String, PeerRecord>()
  private val meshHexByPeerID = HashMap<String, String>()
  private val meshHexByLink = HashMap<String, String>()

  /**
   * Responder handshakes, keyed by the initiator's 8-byte wire id. Until msg3 decrypts we do not know the
   * initiator's public key, so nothing else can index them.
   */
  private val responders = HashMap<String, Pair<PopopxNoiseXXHandshake, Long>>()
  private val handshakeWaiters = HashMap<String, MutableList<CompletableDeferred<Unit>>>()

  @Volatile private var radioState: PopopxBluetoothState = PopopxBluetoothState.UNKNOWN
  @Volatile private var runningFlag = false
  private var maintenanceJob: Job? = null
  private var nickname: String? = null
  private var lastAnnounceAtMillis: Long? = null

  private val groupCoordinator = PopopxMeshGroupCoordinator(
    secrets = secrets,
    directory = File(groupDirectory, "groups"),
    hub = groupHub,
    nowMillis = nowMillis,
    localMeshPublicKeyHex = { identityValue.meshPublicKeyHex },
    localNickname = { nickname },
    sendState = { payload, target, messageId -> sendGroupStateInternal(payload, target, messageId) },
  )
  private val bindingStore = PopopxMeshBindingStore(secrets)
  private val contactLinks = PopopxMeshContactLinkStore(secrets)
  private val pairingCoordinator = PopopxMeshPairingCoordinator(
    bindings = bindingStore,
    policyStore = pairingPolicyStore,
    hub = pairingHub,
    nowMillis = nowMillis,
    localMeshPublicKeyHex = { identityValue.meshPublicKeyHex },
  )

  private var recentPackets = PopopxMeshDeduplicator(config, nowMillis)
  private val recentIdentityBeacons = HashMap<String, Long>()
  private var fragments = PopopxMeshFragmentAssembler(
    lifetime = config.fragmentLifetime,
    maxInFlight = config.maxInFlightAssemblies,
    maxReassembledBytes = config.maxReassembledBytes,
  )

  /**
   * Retransmit counts for frames the stack refused outright, keyed by packet id. Only a refusal is
   * retried: a frame that was handed over may have landed, and nothing on Android waits for the
   * acknowledgement that would tell us otherwise (module 4 is held in this port).
   */
  private val retransmits = HashMap<String, Int>()

  /**
   * Sends held while no link could take them — the port of iOS' `PopopxMeshPendingForwardQueue`
   * (capacity 256, one entry per message id, oldest first, dropped with the radio). Nothing is
   * published for a held send: a queued flood is not a failed one.
   */
  private val pendingForward = ArrayList<PendingForward>()
  private val pendingForwardIDs = HashSet<String>()

  private class PendingForward(
    val packet: PopopxMeshPacket,
    val messageId: String,
    val peerMeshPublicKeyHex: String?,
    val queuedAtMillis: Long,
    var attempts: Int = 0,
  )

  private sealed class DeliveryOutcome {
    object HandedOff : DeliveryOutcome()
    object Queued : DeliveryOutcome()
    class Refused(val failure: PopopxMeshSendFailure) : DeliveryOutcome()
  }

  // MARK: - Identity

  /**
   * A node that cannot keep its static key loses its identity at the next launch, which silently
   * invalidates every pairing bound to it. iOS logs that and runs the fresh key anyway; this port runs the
   * same way, because refusing to start a mesh is a worse outcome for a user than a node that re-pairs.
   */
  private fun loadOrMakeIdentity(store: PopopxMeshSecretStoring): PopopxMeshIdentity {
    val stored = store.data(PopopxMeshSecretStore.IDENTITY_SERVICE, PopopxMeshSecretStore.IDENTITY_ACCOUNT)
    if (stored != null) {
      val restored = PopopxMeshIdentity.of(stored)
      if (restored != null) return restored
    }
    val fresh = PopopxMeshIdentity.generate()
    store.set(fresh.privateSeed, PopopxMeshSecretStore.IDENTITY_SERVICE, PopopxMeshSecretStore.IDENTITY_ACCOUNT)
    return fresh
  }

  val localMeshPublicKeyHex: String get() = identityValue.meshPublicKeyHex

  val localMeshFingerprintHex: String get() = identityValue.meshFingerprintHex

  /** Seals a bridge payload for [peerMeshPublicKeyHex] with this node's mesh identity. */
  fun bridgeCiphertext(messageId: String, text: String, peerMeshPublicKeyHex: String): ByteArray? =
    PopopxMeshBridgeCrypto.seal(messageId, text, identityValue, peerMeshPublicKeyHex)

  /** Opens a `PPXBRG1:` payload addressed to this node's mesh identity. */
  fun openBridgeCiphertext(ciphertext: ByteArray, messageId: String): String? =
    PopopxMeshBridgeCrypto.open(ciphertext, messageId, identityValue)

  /** Opens a `PPXBRG1:` payload and also returns the sealed header's original sender key. */
  fun openBridgeEnvelope(ciphertext: ByteArray, messageId: String): PopopxMeshBridgeOpened? =
    PopopxMeshBridgeCrypto.openEnvelope(ciphertext, messageId, identityValue)

  fun reverseIslandPublicKey(): ByteArray = identityValue.publicKey.copyOf()

  fun reverseIslandIdentity(): PopopxMeshIdentity = identityValue

  fun sealReverseCarrier(messageId: String, beaconId: String, text: String, islandPub: ByteArray): ByteArray? =
    PopopxReverseMeshBridgeCrypto.seal(messageId, beaconId, text, identityValue, islandPub)

  fun openReverseCarrier(ciphertext: ByteArray, messageId: String, beaconId: String): PopopxReverseOpened? =
    PopopxReverseMeshBridgeCrypto.openEnvelope(ciphertext, messageId, beaconId, identityValue)

  /**
   * Panic wipe (module 7), step 2's mesh half — iOS' `destroyIdentity()` (`Engine:157-164`): the static key
   * leaves the keystore and memory and every session dies with it. A fresh key is generated rather than a
   * null one, because the node keeps working as a node.
   *
   * Returns whether the persisted key is actually gone, which is what the wipe journal reports; the
   * in-memory half has no failure mode worth naming because it is this process's own memory.
   */
  suspend fun destroyIdentity(): Boolean = withContext(dispatcher) {
    identityValue = PopopxMeshIdentity.generate()
    peersByHex.clear()
    meshHexByPeerID.clear()
    meshHexByLink.clear()
    recentIdentityBeacons.clear()
    responders.clear()
    settleAllHandshakeWaiters()
    groupCoordinator.destroyAll()
    pairingCoordinator.wipe()
    secrets.remove(PopopxMeshSecretStore.IDENTITY_SERVICE, PopopxMeshSecretStore.IDENTITY_ACCOUNT)
  }

  // MARK: - Lifecycle

  /**
   * Opens the radio. The global switch (`chat.popopx.mesh.enabled`) is read by the host, so a mesh that is
   * off never leaves a manager scanning.
   */
  suspend fun start(engineNickname: String? = null) {
    withContext(dispatcher) {
      if (runningFlag) return@withContext
      runningFlag = true
      nickname = engineNickname
      current = this@PopopxMeshEngine
      transport.setDelegate(this@PopopxMeshEngine)
      radioState = transport.state()
      transport.start()
      val interval = config.maintenanceInterval
      maintenanceJob = scope.launch {
        while (true) {
          delay((interval * 1000).toLong())
          maintain()
        }
      }
      publish(PopopxMeshEvent.BluetoothState(radioState))
    }
  }

  /**
   * Stops everything and forgets every session: with the fuse off the app must behave exactly as the stock
   * build, with no mesh state left in memory.
   */
  suspend fun stop() {
    withContext(dispatcher) {
      if (!runningFlag) return@withContext
      runningFlag = false
      maintenanceJob?.cancel()
      maintenanceJob = null
      if (current === this@PopopxMeshEngine) current = null
      transport.stop()
      transport.setDelegate(null)
      peersByHex.clear()
      meshHexByPeerID.clear()
      meshHexByLink.clear()
      recentIdentityBeacons.clear()
      responders.clear()
      clearPendingForwards()
      settleAllHandshakeWaiters()
      recentPackets = PopopxMeshDeduplicator(config, nowMillis)
      fragments = PopopxMeshFragmentAssembler(
        lifetime = config.fragmentLifetime,
        maxInFlight = config.maxInFlightAssemblies,
        maxReassembledBytes = config.maxReassembledBytes,
      )
      retransmits.clear()
      groupCoordinator.clearTransient()
      radioState = PopopxBluetoothState.UNKNOWN
    }
  }

  /**
   * Releases the engine's thread. iOS' actor has no such step because the app keeps one alive for the
   * process; a test that builds an engine per case needs the thread to go with it.
   */
  internal fun shutdown() {
    runningFlag = false
    if (current === this) current = null
    scope.coroutineContext.cancel()
    executor.shutdownNow()
  }

  val isRunning: Boolean get() = runningFlag

  /** What the radio is doing, for the UI's "Bluetooth unavailable" copy. */
  val bluetoothState: PopopxBluetoothState get() = radioState

  /** Current outbound default hop TTL (1..7). Reads the runtime override, never a stale config vector. */
  val currentDefaultHopTTL: Int get() = configuredDefaultHopTtl

  fun setDefaultHopTTL(value: Int, persist: Boolean = true) {
    val clamped = PopopxMeshHopPolicy.clamped(value)
    configuredDefaultHopTtl = clamped
    if (persist) PopopxMeshAdvancedSettings().setDefaultHopTTL(clamped)
  }

  /** Compatibility alias used by the older settings view/test surface. */
  fun defaultHopTtl(): Int = configuredDefaultHopTtl

  /** Rejects out-of-range values instead of clamping, for callers validating a picker. */
  fun setDefaultHopTtl(value: Int): Boolean {
    if (!PopopxMeshHopPolicy.isValid(value)) return false
    setDefaultHopTTL(value, persist = true)
    return true
  }

  fun setBridgeEnabledProvider(provider: () -> Boolean) {
    effectiveBridgeService.setEnabledProvider(provider)
  }

  fun setBridgeOnline(online: Boolean) {
    effectiveBridgeService.setOnlineProvider { online }
  }

  fun setBridgeOnlineProvider(provider: suspend () -> Boolean) {
    effectiveBridgeService.setOnlineProvider(provider)
  }

  fun setBridgeDeliverer(deliverer: PopopxSMPBridgeDelivering?) {
    effectiveBridgeService.setDeliverer(deliverer)
  }

  fun bridgeServiceHandle(): PopopxMeshBridgeService = effectiveBridgeService

  fun securityRiskSnapshot(): PopopxMeshSecurityRiskSnapshot = riskCounters.current()

  /** True when [meshPublicKeyHex] has been heard on a live link or holds a session (BLE coverage). */
  suspend fun isPeerInRange(meshPublicKeyHex: String): Boolean = withContext(dispatcher) {
    val record = peersByHex[meshPublicKeyHex.trim().lowercase()] ?: return@withContext false
    record.linkIDs.isNotEmpty() || record.session != null || record.isDirect
  }

  /** Resolves a SHA-256 `mesh_fp` fingerprint to the peer's observed static public key, if any. */
  suspend fun meshPublicKeyHexForFingerprint(fingerprintHex: String): String? = withContext(dispatcher) {
    val fingerprint = fingerprintHex.trim().lowercase()
    if (!PopopxMeshIdentity.isValidMeshFingerprint(fingerprint)) return@withContext null
    peersByHex.values.firstOrNull { record ->
      val bytes = record.meshPublicKeyHex.meshHexToBytes() ?: return@firstOrNull false
      bytes.size == PopopxMeshIdentity.KEY_BYTE_COUNT &&
        PopopxMeshIdentity.fingerprintHex(bytes) == fingerprint
    }?.meshPublicKeyHex
      ?: bindingStore.all().firstOrNull { binding ->
        val bytes = binding.meshPublicKeyHex.meshHexToBytes() ?: return@firstOrNull false
        bytes.size == PopopxMeshIdentity.KEY_BYTE_COUNT &&
          PopopxMeshIdentity.fingerprintHex(bytes) == fingerprint
      }?.meshPublicKeyHex
  }

  /** Fingerprint-domain counterpart of [isPeerInRange], for contacts bound from a QR `mesh_fp`. */
  suspend fun isFingerprintInRange(fingerprintHex: String): Boolean = withContext(dispatcher) {
    val fingerprint = fingerprintHex.trim().lowercase()
    if (!PopopxMeshIdentity.isValidMeshFingerprint(fingerprint)) return@withContext false
    val record = peersByHex.values.firstOrNull { candidate ->
      val bytes = candidate.meshPublicKeyHex.meshHexToBytes() ?: return@firstOrNull false
      bytes.size == PopopxMeshIdentity.KEY_BYTE_COUNT &&
        PopopxMeshIdentity.fingerprintHex(bytes) == fingerprint
    } ?: return@withContext false
    record.linkIDs.isNotEmpty() || record.session != null || record.isDirect
  }

  /**
   * True while any peer holds a live link or session (or was sighted directly), so an outbound
   * bridge envelope has a neighbour to leave through even when the addressed peer is out of range.
   */
  suspend fun hasMeshNeighbour(): Boolean = withContext(dispatcher) {
    peersByHex.values.any { it.linkIDs.isNotEmpty() || it.session != null || it.isDirect }
  }

  // MARK: - Outbound

  /** One envelope, sealed in the Noise session with `meshPublicKeyHex` and put on the radio. */
  suspend fun send(envelope: PopopxMeshEnvelope, to: String, hopTTL: Int? = null) {
    withContext(dispatcher) {
      val normalized = envelope.withTransport(
        hopTTL = hopTTL?.let { PopopxMeshHopPolicy.clamped(it) } ?: configuredDefaultHopTtl,
      )
      Log.i(
        "POPOPX_MESH",
        "send id=${normalized.id} kind=${normalized.kind.wire} hop_ttl=${normalized.hopTTL} " +
          "bridge=${normalized.smpBridge != null} local_mesh_only=${normalized.localMeshOnly}",
      )
      val bridge = normalized.smpBridge
      var bridgeHandedOff = false
      if (bridge != null && !normalized.localMeshOnly) {
        if (!effectiveBridgeService.isEnabled()) {
          Log.i("POPOPX_MESH", "mesh_bridge_skipped id=${normalized.id} allow_anonymous_bridge=0")
        } else {
          val bridgeEnvelope = PopopxMeshBridgeEnvelope(
            messageId = normalized.id,
            packetId = normalized.packetID,
            smpHeader = bridge.smpHeader,
            ciphertext = bridge.ciphertext,
            payloadKind = bridge.payloadKind,
            localMeshOnly = normalized.localMeshOnly,
            hopTTL = normalized.hopTTL,
            recipientMeshFingerprint = bridge.recipientMeshFingerprint,
            sharedMsgId = bridge.sharedMsgId,
          )
          try {
            val packet = sendBridge(bridgeEnvelope)
            bridgeHandedOff = true
            Log.i(
              "POPOPX_MESH",
              "mesh_bridge_enqueue id=${normalized.id} packet=$packet hop_ttl=${normalized.hopTTL} bytes=${bridge.ciphertext.size}",
            )
          } catch (e: CancellationException) {
            throw e
          } catch (e: Throwable) {
            Log.w("POPOPX_MESH", "mesh_bridge_enqueue_failed id=${normalized.id} reason=${e::class.simpleName}")
          }
        }
      } else if (bridge != null && normalized.localMeshOnly) {
        Log.i("POPOPX_MESH", "mesh_bridge_skipped id=${normalized.id} local_mesh_only=1")
      }
      val targetKey = to.trim().lowercase()
      val targetLinkActive = peersByHex[targetKey]?.let { record ->
        record.session != null || record.linkIDs.isNotEmpty() || record.isDirect
      } == true
      if (bridgeHandedOff && !targetLinkActive) {
        Log.i("POPOPX_MESH", "send_bridge_only id=${normalized.id} reason=no_peer_link")
        return@withContext
      }
      try {
        sendSealed(PopopxMeshEnvelope.encode(normalized), PopopxMeshMessageType.NOISE_ENCRYPTED, to.trim().lowercase(), envelope.id)
      } catch (e: PopopxMeshSendError) {
        if (bridgeHandedOff && e.failure is PopopxMeshSendFailure.NoSessionWithPeer) {
          Log.i("POPOPX_MESH", "send_bridge_only id=${normalized.id} reason=no_session")
        } else {
          throw e
        }
      }
    }
  }

  /**
   * Sends a bridgeable opaque envelope over the mesh. Broadcast when no target mesh key is given so
   * any online neighbour may bridge; hop_ttl is bounded by the protocol ceiling.
   */
  suspend fun sendBridge(
    envelope: PopopxMeshBridgeEnvelope,
    toMeshPublicKeyHex: String? = null,
  ): String = withContext(dispatcher) {
    if (!runningFlag) {
      throw PopopxMeshSendError(envelope.messageId, PopopxMeshSendFailure.RadioUnavailable(radioState))
    }
    val valid = PopopxMeshHopPolicy.isValid(envelope.hopTTL) &&
      envelope.messageId.isNotEmpty() &&
      envelope.messageId.encodeToByteArray().size <= PopopxMeshBridgeLimits.maxMessageIdBytes &&
      envelope.ciphertext.size <= PopopxMeshBridgeLimits.maxCiphertextBytes &&
      envelope.payloadKind.isSmallPayload &&
      envelope.smpHeader.isValid
    if (!valid) {
      val failure: PopopxMeshSendFailure =
        if (envelope.ciphertext.size > PopopxMeshBridgeLimits.maxCiphertextBytes) {
          PopopxMeshSendFailure.Oversized(envelope.ciphertext.size, PopopxMeshBridgeLimits.maxCiphertextBytes)
        } else {
          PopopxMeshSendFailure.TtlExhausted
        }
      throw PopopxMeshSendError(envelope.messageId, failure)
    }
    val payload = PopopxMeshBridgeCodec.encode(envelope)
      ?: throw PopopxMeshSendError(envelope.messageId, PopopxMeshSendFailure.NoLinkToPeer)
    val peer = toMeshPublicKeyHex?.trim()?.lowercase()?.let { peersByHex[it] }
    val packet = packet(
      PopopxMeshMessageType.MESH_BRIDGE,
      PopopxMeshHopPolicy.clamped(envelope.hopTTL),
      peer?.peerID?.bytes,
      payload,
    )
    when (val outcome = deliver(packet, envelope.messageId, peer, null, queueWhenBlocked = true)) {
      DeliveryOutcome.HandedOff -> packet.packetID.meshHex()
      DeliveryOutcome.Queued ->
        throw PopopxMeshSendError(envelope.messageId, PopopxMeshSendFailure.PendingForward(pendingForward.size))
      is DeliveryOutcome.Refused -> throw PopopxMeshSendError(envelope.messageId, outcome.failure)
    }
  }

  /** A control frame as an envelope, with an id we mint: iOS' `send(control:to:)` is exactly this. */
  suspend fun sendControl(frame: PopopxMeshControlFrame, to: String): String {
    val id = UUID.randomUUID().toString().lowercase()
    send(PopopxMeshEnvelope.control(id, frame), to)
    return id
  }

  suspend fun sendControlText(text: String, to: String, hopTTL: Int? = null): String {
    val id = UUID.randomUUID().toString().lowercase()
    send(PopopxMeshEnvelope.controlText(id, text), to, hopTTL)
    return id
  }

  suspend fun sendReverseCarrier(carrierText: String, messageId: String, toMeshPublicKeyHex: String) {
    send(
      PopopxMeshEnvelope.text(
        id = messageId,
        body = carrierText,
        hopTTL = PopopxReverseMeshBridgeLimits.MESH_HOP_TTL,
      ),
      toMeshPublicKeyHex,
      PopopxReverseMeshBridgeLimits.MESH_HOP_TTL,
    )
  }

  suspend fun sendReverseBridgeAck(carrierText: String, toMeshPublicKeyHex: String) {
    val id = UUID.randomUUID().toString().lowercase()
    send(
      PopopxMeshEnvelope.text(
        id = id,
        body = carrierText,
        hopTTL = PopopxReverseMeshBridgeLimits.MESH_HOP_TTL,
      ),
      toMeshPublicKeyHex,
      PopopxReverseMeshBridgeLimits.MESH_HOP_TTL,
    )
  }

  suspend fun sendCrossCarrier(carrierText: String, toMeshPublicKeyHex: String) {
    val id = UUID.randomUUID().toString().lowercase()
    send(
      PopopxMeshEnvelope.text(
        id = id,
        body = carrierText,
        hopTTL = PopopxReverseMeshBridgeLimits.MESH_HOP_TTL,
      ),
      toMeshPublicKeyHex,
      PopopxReverseMeshBridgeLimits.MESH_HOP_TTL,
    )
  }

  /**
   * The local `#mesh` plaza: unencrypted, flooded, never acknowledged.
   *
   * A flood with no link is held for the next one rather than lost, and says so: the plaza has no
   * queue of its own, so this is the only place that can tell the user their post went nowhere *yet*.
   * A held send throws [PopopxMeshSendFailure.PendingForward] and publishes no `sendFailed` — the same
   * refusal contract as iOS' `sendBroadcast` (`PopopxMeshEngine.swift:288-308`) — but the queue does
   * state its depth (`PendingForwardHeld`), which the flush later drains (`PendingForwardDrained`).
   */
  suspend fun sendBroadcast(text: String): String = withContext(dispatcher) {
    if (!runningFlag) {
      throw PopopxMeshSendError(identityValue.peerID.hex, PopopxMeshSendFailure.RadioUnavailable(radioState))
    }
    val packet = packet(PopopxMeshMessageType.MESSAGE, outboundTTL(broadcast = true), null, text.toByteArray(Charsets.UTF_8))
    val messageId = packet.packetID.meshHex()
    when (val outcome = deliver(packet, messageId, null, null, queueWhenBlocked = true)) {
      DeliveryOutcome.HandedOff -> messageId
      DeliveryOutcome.Queued ->
        throw PopopxMeshSendError(messageId, PopopxMeshSendFailure.PendingForward(pendingForward.size))
      is DeliveryOutcome.Refused -> throw PopopxMeshSendError(messageId, outcome.failure)
    }
  }

  /**
   * Asks a peer to identify itself again. The reply refreshes its reachability, so a ping is how a
   * 15-second silence gets evidence rather than a verdict.
   */
  suspend fun ping(meshPublicKeyHex: String) {
    withContext(dispatcher) {
      if (!runningFlag) return@withContext
      val peer = peersByHex[meshPublicKeyHex.trim().lowercase()] ?: return@withContext
      val nonce = ByteArray(8).also { SECURE_RANDOM.nextBytes(it) }
      val packet = packet(PopopxMeshMessageType.PING, outboundTTL(broadcast = false), peer.peerID.bytes, nonce)
      deliver(packet, packet.packetID.meshHex(), peer, null)
    }
  }

  private suspend fun sendSealed(
    plaintext: ByteArray,
    type: PopopxMeshMessageType,
    to: String,
    messageId: String,
    queueWhenBlocked: Boolean = false,
  ) {
    if (!runningFlag) throw PopopxMeshSendError(messageId, PopopxMeshSendFailure.RadioUnavailable(radioState))
    val key = to.trim().lowercase()
    val session = openSession(key, messageId)
    val ciphertext = try {
      session.encrypt(plaintext)
    } catch (e: Throwable) {
      // The nonce space is spent, or the session was never keyed: drop it so the next send re-handshakes
      // rather than emitting frames this peer cannot read.
      peersByHex[key]?.session = null
      throw PopopxMeshSendError(messageId, PopopxMeshSendFailure.NoSessionWithPeer)
    }
    val peer = peersByHex[key] ?: throw PopopxMeshSendError(messageId, PopopxMeshSendFailure.NoSessionWithPeer)
    val packet = packet(type, outboundTTL(broadcast = false), peer.peerID.bytes, ciphertext)
    deliver(packet, messageId, peer, null, queueWhenBlocked = queueWhenBlocked)
    // module 4's ACK watchdog would record the outbound envelope here; the health monitor is not mounted
    // in this phase, so nothing waits on the reply and nothing is claimed about it.
  }

  /** The roster, ordered by wire id as iOS orders it, so two peers' lists compare equal. */
  suspend fun peers(): List<PopopxMeshPeer> = withContext(dispatcher) {
    peersByHex.values.map { it.peer }.sortedBy { it.peerID.hex }
  }

  suspend fun meshPublicKeyHexForPeerID(peerIDHex: String): String? = withContext(dispatcher) {
    meshHexByPeerID[peerIDHex.lowercase()]
  }

  /**
   * The peers this device holds an established Noise session with — the local fact behind the Cabin's
   * "local encrypted channels" count. iOS counts binding-table rows plus module 3's paired state; this
   * build keeps no binding table and no pairing layer, so a session that actually exists is the one
   * honest criterion, and the engine's own table is the only place that knows it.
   */
  suspend fun channelMeshPublicKeyHexes(): Set<String> = withContext(dispatcher) {
    val keys = peersByHex.values.filter { it.session != null }.map { it.meshPublicKeyHex }.toMutableSet()
    keys.addAll(bindingStore.all().map { it.meshPublicKeyHex })
    keys
  }

  /** Direct neighbours, which is what decides a broadcast's TTL. */
  internal suspend fun directNeighbourCount(): Int = withContext(dispatcher) {
    peersByHex.values.count { it.isDirect }
  }

  /** The name `start` was given — what this node announces. Read by the tests that pin the follow rules. */
  internal val advertisedName: String? get() = nickname

  private suspend fun sendControlOnThread(frame: PopopxMeshControlFrame, to: String) {
    val id = UUID.randomUUID().toString().lowercase()
    sendSealed(PopopxMeshEnvelope.encode(PopopxMeshEnvelope.control(id, frame)), PopopxMeshMessageType.NOISE_ENCRYPTED, to, id)
  }

  // MARK: - Offline groups

  suspend fun localGroupSigningPublicKeyHex(): String = withContext(dispatcher) {
    groupCoordinator.localSigningPublicKeyHex
  }

  suspend fun meshGroups(): List<PopopxMeshGroup> = withContext(dispatcher) { groupCoordinator.groups() }

  suspend fun createMeshGroup(name: String): PopopxMeshGroup = withContext(dispatcher) {
    groupCoordinator.createGroup(name)
  }

  suspend fun inviteMeshGroupMember(groupIDHex: String, peerMeshPublicKeyHex: String): PopopxMeshGroup =
    withContext(dispatcher) { groupCoordinator.invite(groupIDHex, peerMeshPublicKeyHex) }

  suspend fun removeMeshGroupMember(groupIDHex: String, memberMeshPublicKeyHex: String): PopopxMeshGroup =
    withContext(dispatcher) { groupCoordinator.removeMember(groupIDHex, memberMeshPublicKeyHex) }

  suspend fun invitableMeshGroupPeers(groupIDHex: String): List<PopopxMeshGroupMember> =
    withContext(dispatcher) { groupCoordinator.invitablePeers(groupIDHex) }

  suspend fun sendMeshGroupMessage(groupIDHex: String, text: String): PopopxMeshGroupMessage =
    withContext(dispatcher) {
      val (message, payload) = groupCoordinator.sealMessage(text, groupIDHex)
      val packet = packet(PopopxMeshMessageType.GROUP_MESSAGE, outboundTTL(broadcast = true), null, payload)
      when (val outcome = deliver(packet, message.id, null, null, queueWhenBlocked = true)) {
        DeliveryOutcome.HandedOff, DeliveryOutcome.Queued -> message
        is DeliveryOutcome.Refused -> throw PopopxMeshSendError(message.id, outcome.failure)
      }
    }

  suspend fun meshGroupCredential(groupIDHex: String): String? = withContext(dispatcher) {
    groupCoordinator.credential(groupIDHex)
  }

  suspend fun importMeshGroupCredential(text: String): Boolean = withContext(dispatcher) {
    groupCoordinator.importCredential(text)
  }

  private suspend fun sendGroupStateInternal(payload: ByteArray, targetMeshPublicKeyHex: String, messageId: String) {
    if (!runningFlag) return
    sendSealed(
      payload,
      PopopxMeshMessageType.GROUP_STATE,
      targetMeshPublicKeyHex,
      messageId,
      queueWhenBlocked = true,
    )
  }

  private suspend fun consumeGroupState(packet: PopopxMeshPacket, hopCount: Int, linkID: String): Boolean {
    val sender = packet.senderPeerID
    val meshHex = sender?.let { meshHexByPeerID[it.hex] }
    val session = meshHex?.let { peersByHex[it]?.session }
    if (sender == null || meshHex == null || session == null) {
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_retry reason=group_state_no_session packet=${packet.packetID.meshHex()} " +
          "sender=${sender?.hex?.take(16) ?: "none"} link=$linkID",
      )
      return false
    }
    if (packet.recipientPeerID != identityValue.peerID) {
      Log.i("POPOPX_MESH", "mesh_recv_drop reason=group_state_not_addressed packet=${packet.packetID.meshHex()}")
      return true
    }
    val plaintext = try {
      session.decrypt(packet.payload)
    } catch (e: Throwable) {
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_drop reason=group_state_decrypt_failed packet=${packet.packetID.meshHex()} " +
          "error=${e::class.simpleName}",
      )
      return true
    }
    touch(meshHex, hopCount, linkID)
    groupCoordinator.applyState(plaintext, meshHex)
    return true
  }

  private fun consumeGroupMessage(packet: PopopxMeshPacket, hopCount: Int) {
    if (!packet.isBroadcast && packet.recipientPeerID != identityValue.peerID) {
      Log.i("POPOPX_MESH", "mesh_recv_drop reason=group_message_not_addressed packet=${packet.packetID.meshHex()}")
      return
    }
    groupCoordinator.receiveMessage(packet.payload, hopCount)
  }

  // MARK: - Pairing policy and durable offline bindings

  suspend fun pairingPolicy(): PopopxMeshPairingPolicy = withContext(dispatcher) { pairingCoordinator.policy }

  suspend fun setPairingPolicy(policy: PopopxMeshPairingPolicy): Boolean =
    withContext(dispatcher) { pairingCoordinator.setPolicy(policy) }

  suspend fun pairingPolicyValue(): PopopxMeshPairingPolicy = pairingPolicy()

  suspend fun pendingPairingRequests(): List<PopopxMeshPendingPairing> =
    withContext(dispatcher) { pairingCoordinator.pendingRequests() }

  suspend fun boundOfflineContacts(): List<PopopxMeshContactBinding> =
    withContext(dispatcher) { bindingStore.all() }

  suspend fun approvePairingRequest(meshPublicKeyHex: String): PopopxMeshContactBinding? =
    withContext(dispatcher) {
      val key = meshPublicKeyHex.lowercase()
      val bound = pairingCoordinator.approve(key, peersByHex[key]?.nickname) ?: return@withContext null
      if (peersByHex[key]?.session != null && runningFlag) {
        runCatching { sendControlOnThread(PopopxMeshControlFrame.PairingAck(identityValue.meshPublicKeyHex), key) }
      }
      bound
    }

  suspend fun declinePairingRequest(meshPublicKeyHex: String): Boolean = withContext(dispatcher) {
    val key = meshPublicKeyHex.lowercase()
    val declined = pairingCoordinator.decline(key)
    peersByHex[key]?.let {
      it.session = null
      it.handshake = null
      it.handshakeStartedAtMillis = null
    }
    declined
  }

  suspend fun wipeOfflineGroupsAndBindings(): Boolean = withContext(dispatcher) {
    groupCoordinator.wipe()
    pairingCoordinator.wipe()
    clearPendingForwards()
    true
  }

  suspend fun renameBoundContact(meshPublicKeyHex: String, nickname: String): Boolean =
    withContext(dispatcher) { pairingCoordinator.rename(meshPublicKeyHex, nickname) }

  suspend fun unbindOfflineContact(meshPublicKeyHex: String): Boolean = withContext(dispatcher) {
    val key = meshPublicKeyHex.lowercase()
    val ok = pairingCoordinator.unbind(key)
    val record = peersByHex[key]
    if (record != null) {
      record.session = null
      record.handshake = null
      record.handshakeStartedAtMillis = null
      val peerID = record.peerID
      for (linkID in record.linkIDs) transport.disconnect(linkID)
      forget(key)
      publish(PopopxMeshEvent.PeerDisappeared(peerID))
    }
    ok
  }

  // MARK: - Pending link queue operations

  suspend fun pendingForwardEntries(): List<PopopxPendingForwardInfo> = withContext(dispatcher) {
    pendingForward.map { entry ->
      val groupID = if (entry.packet.decodedType == PopopxMeshMessageType.GROUP_MESSAGE) {
        groupIDFromGroupPayload(entry.packet.payload)
      } else null
      PopopxPendingForwardInfo(
        messageId = entry.messageId,
        packetType = entry.packet.decodedType,
        peerMeshPublicKeyHex = entry.peerMeshPublicKeyHex,
        recipientPeerIDHex = entry.packet.recipientPeerID?.hex,
        queuedAtMillis = entry.queuedAtMillis,
        attempts = entry.attempts,
        payloadBytes = entry.packet.payload.size,
        groupIDHex = groupID,
        groupName = groupID?.let { groupCoordinator.group(it)?.name },
      )
    }
  }

  private fun groupIDFromGroupPayload(payload: ByteArray): String? {
    if (payload.size < 19) return null
    if ((payload[0].toInt() and 0xFF) != 1) return null
    val length = ((payload[1].toInt() and 0xFF) shl 8) or (payload[2].toInt() and 0xFF)
    if (length != PopopxMeshGroupProtocol.GROUP_ID_BYTES || payload.size < 3 + length) return null
    return payload.copyOfRange(3, 3 + length).meshHex()
  }

  suspend fun flushPendingForwardsNow() = withContext(dispatcher) { flushPendingForwards() }

  suspend fun discardPendingForward(messageId: String): Boolean = withContext(dispatcher) {
    val index = pendingForward.indexOfFirst { it.messageId == messageId }
    if (index < 0) return@withContext false
    pendingForward.removeAt(index)
    pendingForwardIDs.remove(messageId)
    if (pendingForward.isEmpty()) publish(PopopxMeshEvent.PendingForwardDrained)
    else publish(PopopxMeshEvent.PendingForwardHeld(pendingForward.size))
    true
  }

  suspend fun discardAllPendingForwards(): Int = withContext(dispatcher) {
    val count = pendingForward.size
    clearPendingForwards()
    count
  }

  // MARK: - Sessions

  /**
   * The Noise session with a peer, handshaking on demand: a peer whose link just came up is reachable the
   * first time something tries to send, without anyone calling [beginHandshake].
   */
  private suspend fun openSession(meshPublicKeyHex: String, messageId: String): PopopxNoiseSession {
    val key = meshPublicKeyHex.trim().lowercase()
    peersByHex[key]?.session?.let { return it }
    startHandshake(key, messageId)
    waitForHandshake(meshPublicKeyHex, (config.connectTimeout * 1000).toLong())
    return peersByHex[meshPublicKeyHex]?.session
      ?: throw PopopxMeshSendError(messageId, PopopxMeshSendFailure.NoSessionWithPeer)
  }

  /**
   * Opens a Noise_XX session with a peer whose public key we know — from a `SYS_POPOPX_*` exchange, an
   * announce, or a previous contact. Safe to call while a handshake is in flight.
   */
  suspend fun beginHandshake(meshPublicKeyHex: String) {
    withContext(dispatcher) {
      runCatching { startHandshake(meshPublicKeyHex, meshPublicKeyHex) }
    }
  }

  private suspend fun startHandshake(meshPublicKeyHex: String, messageId: String) {
    if (!runningFlag) throw PopopxMeshSendError(messageId, PopopxMeshSendFailure.RadioUnavailable(radioState))
    val peer = peerRecord(meshPublicKeyHex, messageId)
    if (peer.session != null || peer.handshake != null) return
    val handshake = PopopxNoiseXXHandshake.initiator(identityValue)
    val message = try {
      handshake.nextMessage(ByteArray(0))
    } catch (e: Throwable) {
      throw PopopxMeshSendError(messageId, PopopxMeshSendFailure.NoSessionWithPeer)
    }
    peer.handshake = handshake
    peer.handshakeStartedAtMillis = nowMillis()
    val packet = packet(PopopxMeshMessageType.NOISE_HANDSHAKE, outboundTTL(broadcast = false), peer.peerID.bytes, message)
    deliver(packet, packet.packetID.meshHex(), peer, null)
  }

  /**
   * The record for a peer named by public key, created from that key if we have never seen it. A malformed
   * key is refused here, which is the one place a caller-supplied hex becomes mesh state, so it is also the
   * one place it has to be checked.
   */
  private fun peerRecord(meshPublicKeyHex: String, messageId: String): PeerRecord {
    peersByHex[meshPublicKeyHex]?.let { return it }
    if (meshPublicKeyHex.length != PopopxMeshIdentity.KEY_BYTE_COUNT * 2) {
      throw PopopxMeshSendError(messageId, PopopxMeshSendFailure.NoSessionWithPeer)
    }
    val peerPublicKey = meshPublicKeyHex.meshHexToBytes()
      ?: throw PopopxMeshSendError(messageId, PopopxMeshSendFailure.NoSessionWithPeer)
    val created = PeerRecord(
      meshPublicKeyHex = meshPublicKeyHex,
      peerID = PopopxMeshPeerID.fromPublicKey(peerPublicKey),
      nickname = null,
      hopCount = 0,
      lastSeenAtMillis = nowMillis(),
      isDirect = false,
    )
    peersByHex[meshPublicKeyHex] = created
    meshHexByPeerID[created.peerID.hex] = meshPublicKeyHex
    return created
  }

  private suspend fun waitForHandshake(meshPublicKeyHex: String, timeoutMillis: Long) {
    if (peersByHex[meshPublicKeyHex]?.session != null) return
    val waiter = CompletableDeferred<Unit>()
    handshakeWaiters.getOrPut(meshPublicKeyHex) { mutableListOf() }.add(waiter)
    val timer = scope.launch {
      delay(timeoutMillis)
      settleHandshakeWaiters(meshPublicKeyHex)
    }
    try {
      waiter.await()
    } finally {
      timer.cancel()
      handshakeWaiters[meshPublicKeyHex]?.remove(waiter)
    }
  }

  /**
   * Resumes everyone waiting on this peer. Idempotent, so a completion and its timeout racing is harmless:
   * only the first caller finds the waiters.
   */
  private fun settleHandshakeWaiters(meshPublicKeyHex: String) {
    val waiters = handshakeWaiters.remove(meshPublicKeyHex) ?: return
    for (waiter in waiters) waiter.complete(Unit)
  }

  private fun settleAllHandshakeWaiters() {
    for (meshPublicKeyHex in handshakeWaiters.keys.toList()) settleHandshakeWaiters(meshPublicKeyHex)
  }

  // MARK: - Delivery

  /**
   * Puts one packet on the radio, fragmented if a link cannot take it whole. [origin] is the link the packet
   * arrived on, for a relay: a frame is never sent back the way it came. A peer with a live link of ours
   * gets it there and only there; anything else is flooded and dedup keeps the loops out of it.
   *
   * The answer is "was any frame of this packet handed to the radio".
   */
  private suspend fun deliver(
    packet: PopopxMeshPacket,
    messageId: String,
    peer: PeerRecord?,
    origin: String?,
    queueWhenBlocked: Boolean = false,
  ): DeliveryOutcome {
    if (!runningFlag) {
      val failure = PopopxMeshSendFailure.RadioUnavailable(radioState)
      publish(PopopxMeshEvent.SendFailed(messageId, peer?.peerID, failure))
      Log.i("POPOPX_MESH", "packet_send_refused reason=not_running type=${packet.type} message=$messageId")
      return DeliveryOutcome.Refused(failure)
    }
    var writable = transport.links().filter { it.canSend && it.linkID != origin }
    if (peer != null && peer.linkIDs.isNotEmpty()) {
      val direct = writable.filter { peer.linkIDs.contains(it.linkID) }
      if (direct.isNotEmpty()) writable = direct
    }
    if (writable.isEmpty()) {
      // No link could take it, so it waits for the next one that can. The queue states its depth
      // (`PendingForwardHeld`) instead of publishing `sendFailed`: the clock iOS' merged timeline
      // draws for a failure would then have no flush that knows to clear it, while a depth is
      // emptied by the very flush that carries the queue out (`PendingForwardDrained`).
      if (queueWhenBlocked && radioState.isUsable &&
        enqueuePendingForward(PendingForward(packet, messageId, peer?.meshPublicKeyHex, nowMillis()))
      ) {
        return DeliveryOutcome.Queued
      }
      // A radio that is off is not "nothing in range": nothing is queued for it either, because an
      // off radio has no next link to wait for.
      val failure: PopopxMeshSendFailure =
        if (radioState.isUsable) PopopxMeshSendFailure.NoLinkToPeer
        else PopopxMeshSendFailure.RadioUnavailable(radioState)
      publish(PopopxMeshEvent.SendFailed(messageId, peer?.peerID, failure))
      Log.i(
        "POPOPX_MESH",
        "packet_send_refused reason=no_writable_link type=${packet.type} message=$messageId " +
          "origin=${origin ?: "none"} links=${transport.links().size}",
      )
      return DeliveryOutcome.Refused(failure)
    }
    val encoded = packet.encoded(padded = false)
      ?: run {
        val failure = PopopxMeshSendFailure.Oversized(packet.payload.size, U_SHORT_MAX)
        publish(PopopxMeshEvent.SendFailed(messageId, peer?.peerID, failure))
        Log.i(
          "POPOPX_MESH",
          "packet_send_refused reason=encode_failed type=${packet.type} message=$messageId " +
            "bytes=${packet.payload.size}",
        )
        return DeliveryOutcome.Refused(failure)
      }
    // A payload past the ceiling a receiving node is allowed to hold for one stream is deleted at the far
    // end without a word: the fragment table refuses it and the sender hears nothing, so the only place
    // this node can still say so is on the way out. A relayed copy is not ours to judge — we are not the
    // node that has to reassemble it.
    if (origin == null && packet.payload.size > config.maxReassembledBytes) {
      val failure = PopopxMeshSendFailure.Oversized(packet.payload.size, config.maxReassembledBytes)
      publish(PopopxMeshEvent.SendFailed(messageId, peer?.peerID, failure))
      Log.i(
        "POPOPX_MESH",
        "packet_send_refused reason=payload_oversized type=${packet.type} message=$messageId " +
          "bytes=${packet.payload.size} limit=${config.maxReassembledBytes}",
      )
      return DeliveryOutcome.Refused(failure)
    }
    val frames = framesOf(packet, encoded, writable)
    var handedOff = false
    for (frame in frames) {
      for (link in writable) {
        if (frame.size > link.usablePayloadBytes) {
          Log.i(
            "POPOPX_MESH",
            "frame_skip reason=oversized type=${packet.type} message=$messageId frame=${frame.size} " +
              "budget=${link.usablePayloadBytes} link=${link.linkID}",
          )
          publish(
            PopopxMeshEvent.SendFailed(
              messageId,
              peer?.peerID,
              PopopxMeshSendFailure.Oversized(frame.size, link.usablePayloadBytes),
            )
          )
          continue
        }
        if (transport.send(frame, link.linkID)) handedOff = true
      }
    }
    if (!handedOff) {
      val failure = PopopxMeshSendFailure.NoLinkToPeer
      publish(PopopxMeshEvent.SendFailed(messageId, peer?.peerID, failure))
      Log.i(
        "POPOPX_MESH",
        "packet_send_refused reason=no_link_handed_off type=${packet.type} message=$messageId " +
          "frames=${frames.size} links=${writable.size} origin=${origin ?: "none"}",
      )
      return DeliveryOutcome.Refused(failure)
    }
    // Remember it as soon as we transmit, so our own flood coming back is dropped, and only after the
    // fragments exist, so a failed send stays retryable.
    recentPackets.note(packet.packetID)
    return DeliveryOutcome.HandedOff
  }

  /** One held send per message id, oldest first; an id that is already held is not added twice. */
  private fun enqueuePendingForward(entry: PendingForward): Boolean {
    if (!pendingForwardIDs.add(entry.messageId)) return false
    pendingForward.add(entry)
    while (pendingForward.size > PENDING_FORWARD_CAPACITY) {
      val removed = pendingForward.removeAt(0)
      pendingForwardIDs.remove(removed.messageId)
    }
    // The live depth is what a composer's 「待转发」 line states; publishing it here keeps the number
    // on screen equal to what the queue actually holds, evictions included.
    publish(PopopxMeshEvent.PendingForwardHeld(pendingForward.size))
    return true
  }

  /** Takes the whole queue out at once, oldest first, so a flush that finds nothing writable again
   * re-enqueues into an empty structure instead of racing the list it is walking. */
  private fun drainPendingForwards(): List<PendingForward> {
    val held = pendingForward.toList()
    pendingForward.clear()
    pendingForwardIDs.clear()
    return held
  }

  private fun clearPendingForwards() {
    if (pendingForward.isEmpty()) return
    pendingForward.clear()
    pendingForwardIDs.clear()
    publish(PopopxMeshEvent.PendingForwardDrained)
  }

  /** Re-offers this device's held sends to the links that exist now. */
  private suspend fun flushPendingForwards() {
    if (pendingForward.isEmpty()) return
    val held = drainPendingForwards()
    for (entry in held) {
      entry.attempts += 1
      val peer = entry.peerMeshPublicKeyHex?.let { peersByHex[it] }
      deliver(entry.packet, entry.messageId, peer, null, queueWhenBlocked = true)
    }
    // An entry that found nothing writable went back into the empty queue and re-published its depth;
    // an empty queue now means every held send left (or was refused by a link), so the 「待转发」
    // line each composer drew from the depth is no longer true.
    if (pendingForward.isEmpty()) publish(PopopxMeshEvent.PendingForwardDrained)
  }

  /**
   * One frame when the largest link can take it, otherwise a fragment stream. Sized on the largest
   * usable payload, as iOS does: a low-budget link beside a negotiated one must not suppress
   * fragmentation for every link — the per-link gate in [deliver] skips only the links that cannot
   * carry a piece. The budget is the link's payload minus what every fragment packet itself carries:
   * the fixed header plus the sender and recipient fields, which the fragmenter keeps so a relay
   * still dedups the run.
   */
  private fun framesOf(
    packet: PopopxMeshPacket,
    encoded: ByteArray,
    links: List<PopopxBLELink>,
  ): List<ByteArray> {
    val largest = if (links.isEmpty()) 0 else links.maxOf { it.usablePayloadBytes }
    if (encoded.size <= largest) return listOf(encoded)
    val frameOverhead = PopopxMeshPacket.HEADER_SIZE + PopopxMeshPeerID.BYTE_COUNT * 2
    val budget = largest - frameOverhead
    if (budget <= PopopxMeshFragmentHeader.BYTE_COUNT) return listOf(encoded)
    val fragments = PopopxMeshFragmenter.fragment(packet, budget) ?: return listOf(encoded)
    return fragments.mapNotNull { it.encoded(padded = false) }
  }

  /**
   * A dense neighbourhood makes a full-TTL broadcast the most expensive frame in the mesh, so broadcasts
   * are clamped. Directed traffic keeps its TTL: losing hops there means losing the message.
   */
  private fun outboundTTL(broadcast: Boolean): Int {
    val base = PopopxMeshHopPolicy.clamped(configuredDefaultHopTtl)
    if (!broadcast) return base
    val neighbours = peersByHex.values.count { it.isDirect }
    if (neighbours <= config.highDegreeThreshold) return base
    return minOf(base, config.denseBroadcastTtlCap)
  }

  private fun packet(
    type: PopopxMeshMessageType,
    ttl: Int,
    recipientID: ByteArray?,
    payload: ByteArray,
  ): PopopxMeshPacket = PopopxMeshPacket(
    version = PROTOCOL_VERSION,
    type = type.wireValue,
    ttl = ttl,
    timestamp = nowMillis(),
    senderID = identityValue.peerID.bytes,
    recipientID = recipientID,
    payload = payload,
  )

  // MARK: - Inbound

  internal suspend fun receive(data: ByteArray, linkID: String) {
    withContext(dispatcher) { receiveOnThread(data, linkID) }
  }

  private suspend fun receiveOnThread(data: ByteArray, linkID: String) {
    if (!runningFlag) {
      Log.i("POPOPX_MESH", "mesh_recv_drop reason=not_running bytes=${data.size} link=$linkID")
      return
    }
    val packet = PopopxMeshPacket.decode(data)
    if (packet == null) {
      val head = if (data.isEmpty()) "none" else (data[0].toInt() and 0xFF).toString()
      Log.i("POPOPX_MESH", "mesh_recv_drop reason=decode_failed bytes=${data.size} head=$head link=$linkID")
      return
    }
    if (packet.senderID.size != PopopxMeshPeerID.BYTE_COUNT) {
      Log.i("POPOPX_MESH", "mesh_recv_drop reason=bad_sender_id type=${packet.type} bytes=${data.size} link=$linkID")
      return
    }
    if (packet.senderPeerID == identityValue.peerID) {
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_drop reason=self_sender type=${packet.type} packet=${packet.packetID.meshHex()} " +
          "bytes=${data.size} link=$linkID",
      )
      return
    }
    if (packet.ttl <= 0) {
      riskCounters.recordZeroTTLPacket()
      Log.i("POPOPX_MESH", "mesh_recv_drop reason=ttl_zero type=${packet.type} ttl=${packet.ttl} link=$linkID")
      return
    }
    if (packet.ttl > PopopxMeshHopPolicy.maxHopTTL) {
      riskCounters.recordHopTTLOverflowPacket()
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_drop reason=ttl_overflow type=${packet.type} ttl=${packet.ttl} link=$linkID",
      )
      return
    }
    // The id is claimed, not remembered: taking it up-front put the packet in the flood window before
    // this node knew whether it could do anything with it, and the retransmission that would have
    // finished the job — the sibling fragment of a stream with a hole in it, the copy that arrives after
    // the handshake it was waiting on — carries the same bytes, so it was eaten for the rest of the
    // window. A claim holds for the short window instead, and only a packet this node actually used or
    // forwarded is promoted to the flood memory.
    if (!recentPackets.claim(packet.packetID)) {
      riskCounters.recordDuplicatePacket()
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_drop reason=duplicate_claim type=${packet.type} packet=${packet.packetID.meshHex()} link=$linkID",
      )
      return
    }

    val hopCount = maxOf(0, maxOf(configuredDefaultHopTtl, packet.ttl.toInt()) - packet.ttl.toInt())
    val sender = packet.senderPeerID
    if (sender != null) {
      val meshHex = meshHexByPeerID[sender.hex]
      if (meshHex != null) touch(meshHex, hopCount, linkID)
    }
    var used = false
    val addressedToUs = !packet.isBroadcast && packet.recipientPeerID == identityValue.peerID
    if (packet.isBroadcast || addressedToUs) {
      used = consume(packet, hopCount, linkID)
    } else {
      // Not ours to open: relay() alone decides whether it goes any further.
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_skip reason=not_addressed type=${packet.type} packet=${packet.packetID.meshHex()} link=$linkID",
      )
    }
    val forwarded = relay(packet, linkID)
    if (used || forwarded) recentPackets.confirm(packet.packetID)
  }

  /**
   * true when this node did something with the packet: showed it, applied it, or answered it. false means
   * the same bytes are worth another look, which is what the claim's short window buys. A branch that has
   * nothing to retry — an unknown frame type, an announce that will parse the same way every time —
   * reports true, because repeating the work is not a second chance at delivery, it is a second copy of
   * the same failure.
   */
  private suspend fun consume(packet: PopopxMeshPacket, hopCount: Int, linkID: String): Boolean {
    return when (packet.decodedType) {
      // A handshake that was refused is refused on its bytes, not on this node's timing: we either have
      // the state it continues from or we tore it down and the peer must start a fresh exchange, which
      // arrives as different bytes under a different id.
      PopopxMeshMessageType.NOISE_HANDSHAKE -> {
        consumeHandshake(packet, hopCount, linkID)
        true
      }
      PopopxMeshMessageType.NOISE_ENCRYPTED -> consumeEncrypted(packet, hopCount, linkID)
      PopopxMeshMessageType.FRAGMENT -> consumeFragment(packet, hopCount, linkID)
      PopopxMeshMessageType.ANNOUNCE -> {
        consumeAnnounce(packet, hopCount, linkID)
        true
      }
      PopopxMeshMessageType.MESSAGE -> {
        consumeBroadcastMessage(packet, hopCount)
        true
      }
      PopopxMeshMessageType.PING -> {
        consumePing(packet)
        true
      }
      PopopxMeshMessageType.PONG -> true
      PopopxMeshMessageType.LEAVE -> {
        consumeLeave(packet)
        true
      }
      PopopxMeshMessageType.GROUP_STATE -> consumeGroupState(packet, hopCount, linkID)
      PopopxMeshMessageType.GROUP_MESSAGE -> {
        consumeGroupMessage(packet, hopCount)
        true
      }
      PopopxMeshMessageType.BRIDGED_ACK -> consumeBridgedAck(packet)
      PopopxMeshMessageType.MESH_BRIDGE -> consumeMeshBridge(packet, hopCount, linkID)
      // These ride `.noiseEncrypted`; a bare one on the wire is not ours to trust.
      PopopxMeshMessageType.PAIRING_REQUEST,
      PopopxMeshMessageType.PAIRING_ACK,
      PopopxMeshMessageType.DELIVERY_ACK,
      PopopxMeshMessageType.REVERSE_BEACON_REGISTRATION,
      PopopxMeshMessageType.REVERSE_BEACON_GRANT,
      PopopxMeshMessageType.REVERSE_BEACON_NACK,
      PopopxMeshMessageType.MESH_IDENTITY,
      -> {
        Log.i(
          "POPOPX_MESH",
          "mesh_recv_drop reason=unencrypted_control type=${packet.type} packet=${packet.packetID.meshHex()} link=$linkID",
        )
        true
      }
      null -> {
        Log.i(
          "POPOPX_MESH",
          "mesh_recv_drop reason=unknown_type type=${packet.type} packet=${packet.packetID.meshHex()} link=$linkID",
        )
        true
      }
    }
  }

  private suspend fun consumeHandshake(packet: PopopxMeshPacket, hopCount: Int, linkID: String) {
    if (packet.recipientPeerID != identityValue.peerID) {
      Log.i("POPOPX_MESH", "mesh_recv_drop reason=handshake_not_addressed packet=${packet.packetID.meshHex()}")
      return
    }
    val sender = packet.senderPeerID
    if (sender == null) {
      Log.i("POPOPX_MESH", "mesh_recv_drop reason=handshake_no_sender packet=${packet.packetID.meshHex()}")
      return
    }
    val knownMeshPublicKeyHex = meshHexByPeerID[sender.hex]
    val recordHandshake = knownMeshPublicKeyHex?.let { peersByHex[it]?.handshake }
    // The record is the normal home; the responder map is the fallback for an exchange that started
    // before the peer announced itself, which is the window in which a later continuation would find
    // nothing to continue otherwise.
    val pending = recordHandshake ?: responders[sender.hex]?.first
    if (pending != null) {
      val consumed = try {
        pending.consume(packet.payload)
        true
      } catch (e: Throwable) {
        false
      }
      if (consumed) {
        // The handshake advanced. A side that consumed the peer's message owes the next one until the
        // three-message pattern ends: reading msg1 makes the responder write msg2, and reading msg2 makes
        // the initiator write msg3. `consume()` only returns the peer's decrypted payload, never a reply.
        advanceHandshake(pending, sender, knownMeshPublicKeyHex, hopCount, linkID)
        return
      }
      // The bytes continue no exchange of ours. Clear the parked state — a dead handshake must not
      // keep `startHandshake` refusing to open a live one — and fall through: a peer that restarted
      // sends a fresh msg1, and the responder path below is what takes it.
      clearPendingHandshake(sender, knownMeshPublicKeyHex)
    }
    // Only msg1 (a lone 32-byte ephemeral, empty payload) may start an exchange. A msg2 (96 B) or msg3
    // (64 B) left over from an expired exchange would otherwise parse its tail as a plaintext msg1
    // payload and earn a bogus msg2 back; two such replies would ping-pong forever.
    if (packet.payload.size != PopopxNoiseXXHandshake.PUBLIC_KEY_SIZE) {
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_drop reason=handshake_bad_size packet=${packet.packetID.meshHex()} " +
          "bytes=${packet.payload.size} link=$linkID",
      )
      return
    }
    // msg1, from a peer we have never named — or a fresh exchange from one whose previous session
    // belongs to an incarnation it no longer has. The initiator's public key is not knowable yet,
    // because msg1 carries no identity at all.
    val responder = PopopxNoiseXXHandshake.responder(identityValue)
    try {
      responder.consume(packet.payload)
    } catch (e: Throwable) {
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_drop reason=handshake_msg1_failed packet=${packet.packetID.meshHex()} " +
          "error=${e::class.simpleName} link=$linkID",
      )
      return
    }
    if (knownMeshPublicKeyHex != null) {
      // A payload a fresh responder can consume is msg1 by definition, and the session we still hold
      // was sealed by the peer's previous incarnation: every frame under it would fail. Dropping it is
      // what lets the replacement exchange (and the direct traffic behind it) start cleanly.
      peersByHex[knownMeshPublicKeyHex]?.session = null
    }
    advanceHandshake(responder, sender, knownMeshPublicKeyHex, hopCount, linkID)
  }

  private fun clearPendingHandshake(sender: PopopxMeshPeerID, knownMeshPublicKeyHex: String?) {
    responders.remove(sender.hex)
    if (knownMeshPublicKeyHex != null) {
      val record = peersByHex[knownMeshPublicKeyHex] ?: return
      record.handshake = null
      record.handshakeStartedAtMillis = null
    }
  }

  private fun parkHandshake(
    handshake: PopopxNoiseXXHandshake,
    sender: PopopxMeshPeerID,
    knownMeshPublicKeyHex: String?,
  ) {
    val now = nowMillis()
    responders[sender.hex] = handshake to now
    if (knownMeshPublicKeyHex != null) {
      val record = peersByHex[knownMeshPublicKeyHex] ?: return
      record.handshake = handshake
      record.handshakeStartedAtMillis = now
    }
  }

  /**
   * Applies one handshake step: writes the next message its role owes, parks the in-flight state while
   * more messages remain, and installs the session once the peer's static key is proven.
   */
  private suspend fun advanceHandshake(
    handshake: PopopxNoiseXXHandshake,
    sender: PopopxMeshPeerID,
    knownMeshPublicKeyHex: String?,
    hopCount: Int,
    linkID: String,
  ) {
    if (!handshake.isComplete) {
      val outgoing = try {
        handshake.nextMessage(ByteArray(0))
      } catch (e: Throwable) {
        clearPendingHandshake(sender, knownMeshPublicKeyHex)
        if (knownMeshPublicKeyHex != null) settleHandshakeWaiters(knownMeshPublicKeyHex)
        return
      }
      if (!handshake.isComplete) parkHandshake(handshake, sender, knownMeshPublicKeyHex)
      val packet = packet(
        PopopxMeshMessageType.NOISE_HANDSHAKE,
        outboundTTL(broadcast = false),
        sender.bytes,
        outgoing,
      )
      deliverKnownPeer(packet, packet.packetID.meshHex(), sender.hex, linkID)
    }
    if (!handshake.isComplete) return
    finishHandshake(handshake, sender, knownMeshPublicKeyHex, hopCount, linkID)
  }

  private suspend fun finishHandshake(
    handshake: PopopxNoiseXXHandshake,
    sender: PopopxMeshPeerID,
    knownMeshPublicKeyHex: String?,
    hopCount: Int,
    linkID: String,
  ) {
    clearPendingHandshake(sender, knownMeshPublicKeyHex)
    val result = try {
      handshake.finalize()
    } catch (e: Throwable) {
      // Handshake completed but the keys are unusable: forget the in-flight state and let a waiter go.
      if (knownMeshPublicKeyHex != null) settleHandshakeWaiters(knownMeshPublicKeyHex)
      return
    }
    val session = PopopxNoiseSession.of(
      peerPublicKey = result.peerStaticPublicKey,
      keys = result.transportKeys,
      replayWindow = NOISE_REPLAY_WINDOW,
    ) ?: run {
      if (knownMeshPublicKeyHex != null) settleHandshakeWaiters(knownMeshPublicKeyHex)
      return
    }
    val meshHex = result.peerStaticPublicKey.meshHex()
    val derived = PopopxMeshPeerID.fromPublicKey(result.peerStaticPublicKey)
    if (derived != sender) {
      // The key that came out of the handshake does not hash to the id on the wire, so this is not the peer
      // it claims to be. No session is stored under either name.
      settleHandshakeWaiters(knownMeshPublicKeyHex ?: meshHex)
      return
    }
    val record = peersByHex[meshHex] ?: PeerRecord(
      meshPublicKeyHex = meshHex,
      peerID = derived,
      nickname = null,
      hopCount = hopCount,
      lastSeenAtMillis = nowMillis(),
      isDirect = false,
    ).also { peersByHex[meshHex] = it }
    if (pairingCoordinator.onHandshakeCompleted(meshHex, record.nickname) ==
      PopopxMeshPairingCoordinator.HandshakeAdmission.Denied
    ) {
      record.session = null
      record.handshake = null
      record.handshakeStartedAtMillis = null
      settleHandshakeWaiters(meshHex)
      if (knownMeshPublicKeyHex != null && knownMeshPublicKeyHex != meshHex) settleHandshakeWaiters(knownMeshPublicKeyHex)
      return
    }
    record.session = session
    record.handshake = null
    record.handshakeStartedAtMillis = null
    touch(hopCount, linkID, record)
    meshHexByPeerID[derived.hex] = meshHex
    publish(PopopxMeshEvent.PeerAppeared(record.peer))
    settleHandshakeWaiters(meshHex)
    if (knownMeshPublicKeyHex != null && knownMeshPublicKeyHex != meshHex) settleHandshakeWaiters(knownMeshPublicKeyHex)
    try {
      sendControlOnThread(PopopxMeshControlFrame.MeshIdentity(identityValue.meshPublicKeyHex), meshHex)
      Log.i("POPOPX_MESH", "mesh_identity_sent channel=ble peer=${meshHex.take(8)}")
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "mesh_identity_send_failed channel=ble peer=${meshHex.take(8)} reason=${e::class.simpleName}")
    }
  }

  /**
   * Sends to a peer named only by its 8-byte wire id: by the hex we already bound it to if we know it, and
   * otherwise out of every writable link that can take the frame, because a handshake reply has to leave on
   * the link it came in from before any peer-to-key binding exists.
   */
  private suspend fun deliverKnownPeer(
    packet: PopopxMeshPacket,
    messageId: String,
    peerIDHex: String,
    on: String?,
  ) {
    val meshHex = meshHexByPeerID[peerIDHex]
    if (meshHex != null) {
      deliver(packet, messageId, peersByHex[meshHex], null)
      return
    }
    val data = packet.encoded(padded = false)
    val targets = transport.links().filter { it.canSend && (on == null || it.linkID == on) }
    if (data == null || targets.none { data.size <= it.usablePayloadBytes }) {
      publish(
        PopopxMeshEvent.SendFailed(
          messageId,
          PopopxMeshPeerID.of(packet.senderID),
          PopopxMeshSendFailure.NoLinkToPeer,
        )
      )
      return
    }
    for (link in targets.filter { data.size <= it.usablePayloadBytes }) transport.send(data, link.linkID)
    recentPackets.note(packet.packetID)
  }

  private suspend fun consumeEncrypted(packet: PopopxMeshPacket, hopCount: Int, linkID: String): Boolean {
    val sender = packet.senderPeerID
    val meshHex = sender?.let { meshHexByPeerID[it.hex] }
    val session = meshHex?.let { peersByHex[it]?.session }
    if (sender == null || meshHex == null || session == null) {
      val reason =
        when {
          sender == null -> "encrypted_no_sender"
          meshHex == null -> "encrypted_unknown_sender"
          else -> "encrypted_no_session"
        }
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_retry reason=$reason packet=${packet.packetID.meshHex()} " +
          "sender=${sender?.hex?.take(16) ?: "none"} bytes=${packet.payload.size} link=$linkID",
      )
      if (sender != null && meshHex != null && packet.recipientPeerID == identityValue.peerID) {
        val record = peersByHex[meshHex]
        if (record != null && record.session == null && record.handshake == null) {
          // The peer is still encrypting under a session from an incarnation we lost (typically our
          // process restarted) and will never re-handshake while its copy stays valid. Open a fresh
          // exchange so both sides replace it; an in-flight handshake is left alone.
          try {
            startHandshake(meshHex, packet.packetID.meshHex())
            Log.i(
              "POPOPX_MESH",
              "mesh_recv_retry rehandshake=started peer=${meshHex.take(8)} sender=${sender.hex.take(16)}",
            )
          } catch (e: CancellationException) {
            throw e
          } catch (e: Throwable) {
            Log.i(
              "POPOPX_MESH",
              "mesh_recv_retry rehandshake=failed peer=${meshHex.take(8)} error=${e::class.simpleName}",
            )
          }
        }
      }
      return false
    }
    if (packet.recipientPeerID != identityValue.peerID) {
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_drop reason=encrypted_not_addressed packet=${packet.packetID.meshHex()} link=$linkID",
      )
      return true
    }
    val plaintext = try {
      session.decrypt(packet.payload)
    } catch (e: Throwable) {
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_drop reason=encrypted_decrypt_failed packet=${packet.packetID.meshHex()} " +
          "error=${e::class.simpleName} bytes=${packet.payload.size} link=$linkID",
      )
      return true
    }
    peersByHex[meshHex]?.session = session
    touch(meshHex, hopCount, linkID)
    val envelope = PopopxMeshEnvelope.decode(plaintext)
    if (envelope == null) {
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_drop reason=envelope_decode_failed packet=${packet.packetID.meshHex()} " +
          "plaintext_bytes=${plaintext.size} link=$linkID",
      )
      return true
    }
    Log.i(
      "POPOPX_MESH",
      "envelope_recv id=${envelope.id} kind=${envelope.kind.wire} hop_ttl=${envelope.hopTTL} hops=$hopCount " +
        "bridge=${envelope.smpBridge != null} local_mesh_only=${envelope.localMeshOnly}",
    )
    if (!PopopxMeshHopPolicy.isValid(envelope.hopTTL)) {
      if (envelope.hopTTL > PopopxMeshHopPolicy.maxHopTTL) {
        riskCounters.recordHopTTLOverflowEnvelope()
      } else {
        riskCounters.recordZeroTTLPacket()
      }
      Log.w("POPOPX_MESH", "envelope_hop_ttl_rejected id=${envelope.id} hop_ttl=${envelope.hopTTL}")
      return true
    }
    val controlText = envelope.body.trim()
    if (envelope.kind == PopopxMeshEnvelope.Kind.TEXT &&
      PopopxCrossCarrierWire.isCarrier(controlText)
    ) {
      if (envelope.smpBridge != null) return true
      val listener = crossCarrierListener
      val delivered = if (listener == null) {
        false
      } else {
        try {
          listener.onCrossCarrier(meshHex, envelope.id, controlText, hopCount)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          Log.w("POPOPX_MESH", "cross_listener_failed reason=${e::class.simpleName}")
          false
        }
      }
      Log.i("POPOPX_MESH", "cross_carrier_recv sender=${meshHex.take(8)} delivered=$delivered")
      if (delivered) acknowledge(envelope.id, meshHex)
      return true
    }
    if (envelope.kind == PopopxMeshEnvelope.Kind.CONTROL &&
      controlText.startsWith(PopopxReverseMeshBridgeWire.REGISTRATION_PREFIX)
    ) {
      val accepted = notifyReverseListener("registration") {
        it.onReverseRegistration(meshHex, controlText, hopCount)
      }
      Log.i("POPOPX_MESH", "reverse_registration_recv sender=${meshHex.take(8)} accepted=$accepted")
      acknowledge(envelope.id, meshHex)
      return true
    }
    if (envelope.kind == PopopxMeshEnvelope.Kind.CONTROL &&
      controlText.startsWith(PopopxReverseMeshBridgeWire.GRANT_PREFIX)
    ) {
      val accepted = notifyReverseListener("registration_grant") {
        it.onReverseBeaconGrant(meshHex, controlText, hopCount)
      }
      Log.i("POPOPX_MESH", "reverse_registration_grant_recv sender=${meshHex.take(8)} accepted=$accepted")
      acknowledge(envelope.id, meshHex)
      return true
    }
    if (envelope.kind == PopopxMeshEnvelope.Kind.CONTROL &&
      controlText.startsWith(PopopxReverseMeshBridgeWire.NACK_PREFIX)
    ) {
      val accepted = notifyReverseListener("registration_nack") {
        it.onReverseBeaconNack(meshHex, controlText, hopCount)
      }
      Log.i("POPOPX_MESH", "reverse_registration_nack_recv sender=${meshHex.take(8)} accepted=$accepted")
      acknowledge(envelope.id, meshHex)
      return true
    }
    if (envelope.kind == PopopxMeshEnvelope.Kind.TEXT &&
      controlText.startsWith(PopopxReverseMeshBridgeWire.CARRIER_PREFIX)
    ) {
      if (envelope.smpBridge != null) return true
      val delivered = notifyReverseListener("carrier") {
        it.onReverseCarrier(meshHex, envelope.id, controlText, hopCount)
      }
      Log.i("POPOPX_MESH", "reverse_carrier_recv sender=${meshHex.take(8)} delivered=$delivered")
      if (delivered) acknowledge(envelope.id, meshHex)
      return true
    }
    if (envelope.kind == PopopxMeshEnvelope.Kind.TEXT &&
      controlText.startsWith(PopopxReverseMeshBridgeWire.ACK_PREFIX)
    ) {
      val delivered = notifyReverseListener("ack") {
        it.onReverseAck(meshHex, envelope.id, controlText, hopCount)
      }
      Log.i("POPOPX_MESH", "reverse_ack_recv sender=${meshHex.take(8)} delivered=$delivered")
      if (delivered) acknowledge(envelope.id, meshHex)
      return true
    }
    if (envelope.kind == PopopxMeshEnvelope.Kind.TEXT &&
      controlText.startsWith(PopopxMeshBridgeAck.WIRE_PREFIX)
    ) {
      if (envelope.smpBridge != null) return true
      val delivered = notifyReverseListener("bridge_ack") {
        it.onReverseBridgeAck(meshHex, envelope.id, controlText, hopCount)
      }
      Log.i("POPOPX_MESH", "bridge_ack_recv sender=${meshHex.take(8)} delivered=$delivered")
      if (delivered) acknowledge(envelope.id, meshHex)
      return true
    }
    envelope.smpBridge?.let { attachment ->
      handleBridgeAttachment(attachment, envelope, meshHex, sender)
    }
    val body = when (envelope.kind) {
      PopopxMeshEnvelope.Kind.TEXT -> PopopxMeshBody.Text(envelope.body)
      PopopxMeshEnvelope.Kind.CONTROL -> {
        val frame = PopopxMeshControlFrame.of(envelope.body) ?: return true
        PopopxMeshBody.Control(frame)
      }
    }
    if (body is PopopxMeshBody.Control && body.frame is PopopxMeshControlFrame.BridgedAck) {
      Log.i("POPOPX_MESH", "bridged_ack_recv message=${(body.frame as PopopxMeshControlFrame.BridgedAck).messageId}")
      publish(
        PopopxMeshEvent.BridgedAck(
          PopopxMeshBridgedAck(messageId = (body.frame as PopopxMeshControlFrame.BridgedAck).messageId, accepted = true)
        )
      )
      return true
    }
    if (body is PopopxMeshBody.Control) {
      when (val frame = body.frame) {
        is PopopxMeshControlFrame.PairingRequest -> {
          val autoAck = pairingCoordinator.onPairingRequest(
            meshHex, peersByHex[meshHex]?.nickname, frame.text.removePrefix(PopopxMeshControlFrame.PAIRING_REQUEST_PREFIX),
          )
          if (autoAck) sendControlOnThread(PopopxMeshControlFrame.PairingAck(identityValue.meshPublicKeyHex), meshHex)
        }
        is PopopxMeshControlFrame.PairingAck -> {
          val ackKey = frame.text.removePrefix(PopopxMeshControlFrame.PAIRING_ACK_PREFIX)
          pairingCoordinator.onPairingAck(meshHex, ackKey, peersByHex[meshHex]?.nickname)
        }
        is PopopxMeshControlFrame.DeliveryAck -> {
          notifyReverseListener("delivery_ack") {
            it.onReverseDeliveryAck(meshHex, frame.messageId)
            true
          }
        }
        is PopopxMeshControlFrame.BridgedAck -> {}
        is PopopxMeshControlFrame.ReverseBeaconRegistration -> {}
        is PopopxMeshControlFrame.ReverseBeaconGrant -> {}
        is PopopxMeshControlFrame.ReverseBeaconNack -> {}
        is PopopxMeshControlFrame.MeshIdentity -> {
          val authenticated = meshHex
          val carried = frame.meshPublicKey
          val expected = PopopxMeshIdentity.fingerprintHex(authenticated.meshHexToBytes() ?: ByteArray(0))
          if (carried != authenticated) {
            Log.w(
              "POPOPX_MESH",
              "mesh_identity_reject channel=ble sender=${authenticated.take(8)} reason=key_mismatch",
            )
          } else {
            val now = nowMillis()
            val duplicate = !recordIdentityBeacon(authenticated, now)
            if (duplicate) {
              Log.i(
                "POPOPX_MESH",
                "mesh_identity_dup channel=ble sender=${authenticated.take(8)}",
              )
            } else {
              val adopted = contactLinks.adoptPublicKey(
                meshPublicKeyHex = carried,
                expectedFingerprint = expected,
                authenticatedPublicKeyHex = authenticated,
                nowMillis = now,
              )
              Log.i(
                "POPOPX_MESH",
                "mesh_identity_recv channel=ble sender=${authenticated.take(8)} " +
                  "adopted=${if (adopted != null) 1 else 0} contact=${adopted?.contactId ?: 0L}",
              )
              if (adopted != null) {
                PopopxMessageRouter.shared.requestFlushForContact(adopted.contactId, "mesh_identity_ble")
              }
            }
            val acked = acknowledge(envelope.id, meshHex)
            if (acked) {
              Log.i(
                "POPOPX_MESH",
                "ble_peer_ack channel=ble sender=${authenticated.take(8)} " +
                  "id=${envelope.id.take(8)} frame=PPXID1 duplicate=${if (duplicate) 1 else 0}",
              )
            }
          }
          return true
        }
      }
    }
    publish(
      PopopxMeshEvent.Inbound(
        PopopxMeshInbound(
          messageId = envelope.id,
          sender = sender,
          senderMeshPublicKey = meshHex.meshHexToBytes(),
          recipient = packet.recipientPeerID,
          hopCount = hopCount,
          isBroadcast = false,
          receivedAtMillis = nowMillis(),
          body = body,
        )
      )
    )
    if (body is PopopxMeshBody.Control && body.frame is PopopxMeshControlFrame.DeliveryAck) return true
    acknowledge(envelope.id, meshHex)
    return true
  }

  private suspend fun notifyReverseListener(
    kind: String,
    call: suspend (PopopxReverseMeshEngineListener) -> Boolean,
  ): Boolean {
    val listener = reverseBridgeListener ?: return false
    return try {
      call(listener)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "reverse_listener_failed kind=$kind reason=${e::class.simpleName}")
      false
    }
  }

  private suspend fun handleBridgeAttachment(
    attachment: PopopxMeshSMPBridgeAttachment,
    envelope: PopopxMeshEnvelope,
    sourceMeshHex: String?,
    sourcePeerID: PopopxMeshPeerID?,
  ) {
    val bridgeEnvelope = PopopxMeshBridgeEnvelope(
      messageId = envelope.id,
      packetId = envelope.packetID,
      smpHeader = attachment.smpHeader,
      ciphertext = attachment.ciphertext,
      payloadKind = attachment.payloadKind,
      localMeshOnly = envelope.localMeshOnly,
      hopTTL = envelope.hopTTL,
      recipientMeshFingerprint = attachment.recipientMeshFingerprint,
      sharedMsgId = attachment.sharedMsgId,
    )
    forwardBridge(bridgeEnvelope, sourceMeshHex, sourcePeerID)
  }

  private suspend fun forwardBridge(
    envelope: PopopxMeshBridgeEnvelope,
    sourceMeshHex: String?,
    sourcePeerID: PopopxMeshPeerID? = null,
  ) {
    Log.i(
      "POPOPX_MESH",
      "bridge_handle message=${envelope.messageId} hop_ttl=${envelope.hopTTL} " +
        "local_mesh_only=${envelope.localMeshOnly} bytes=${envelope.ciphertext.size}",
    )
    val result = effectiveBridgeService.handle(envelope, sourceMeshHex)
    result.fold(
      onSuccess = { ack ->
        Log.i("POPOPX_MESH", "bridge_accepted message=${envelope.messageId} packet=${envelope.packetId}")
        publish(PopopxMeshEvent.BridgedAck(ack))
        if (sourcePeerID != null) sendBridgedAck(envelope.messageId, sourcePeerID)
      },
      onFailure = { error ->
        val code = (error as? PopopxMeshBridgeError)?.code ?: "delivery_rejected"
        Log.w("POPOPX_MESH", "bridge_rejected message=${envelope.messageId} code=$code")
        publish(
          PopopxMeshEvent.BridgedAck(
            PopopxMeshBridgedAck(
              messageId = envelope.messageId,
              packetId = envelope.packetId,
              accepted = false,
              reason = code,
            )
          )
        )
      },
    )
    if (result.isSuccess) {
      notifyReverseListener("bridge_forward") {
        it.onBridgeForwarded(envelope.messageId, envelope.packetId, sourceMeshHex)
      }
    }
  }

  private suspend fun consumeBridgedAck(packet: PopopxMeshPacket): Boolean {
    if (!packet.isBroadcast && packet.recipientPeerID != identityValue.peerID) {
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_drop reason=bridged_ack_not_addressed packet=${packet.packetID.meshHex()}",
      )
      return true
    }
    val text = packet.payload.decodeToString()
    val frame = PopopxMeshControlFrame.of(text) as? PopopxMeshControlFrame.BridgedAck
    if (frame == null) {
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_drop reason=bridged_ack_parse_failed packet=${packet.packetID.meshHex()} bytes=${packet.payload.size}",
      )
      return true
    }
    Log.i("POPOPX_MESH", "bridged_ack_recv message=${frame.messageId}")
    publish(PopopxMeshEvent.BridgedAck(PopopxMeshBridgedAck(messageId = frame.messageId, accepted = true)))
    return true
  }

  private suspend fun consumeMeshBridge(packet: PopopxMeshPacket, hopCount: Int, linkID: String): Boolean {
    if (!packet.isBroadcast && packet.recipientPeerID != identityValue.peerID) {
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_drop reason=bridge_not_addressed packet=${packet.packetID.meshHex()} link=$linkID",
      )
      return true
    }
    val sender = packet.senderPeerID
    val senderMeshHex = sender?.let { meshHexByPeerID[it.hex] }
    Log.i(
      "POPOPX_MESH",
      "bridge_recv packet=${packet.packetID.meshHex()} broadcast=${packet.isBroadcast} " +
        "sender=${sender?.hex?.take(16) ?: "none"} sender_known=${senderMeshHex != null} " +
        "bytes=${packet.payload.size} link=$linkID",
    )
    val envelope = PopopxMeshBridgeCodec.decode(packet.payload)
    if (envelope == null) {
      riskCounters.recordBridgeRejected()
      Log.w(
        "POPOPX_MESH",
        "bridge_decode_failed packet=${packet.packetID.meshHex()} bytes=${packet.payload.size} link=$linkID",
      )
      return true
    }
    if (!PopopxMeshHopPolicy.isValid(envelope.hopTTL)) {
      if (envelope.hopTTL > PopopxMeshHopPolicy.maxHopTTL) {
        riskCounters.recordHopTTLOverflowEnvelope()
      }
      riskCounters.recordBridgeRejected()
      Log.w(
        "POPOPX_MESH",
        "bridge_hop_ttl_rejected message=${envelope.messageId} hop_ttl=${envelope.hopTTL}",
      )
      return true
    }
    if (senderMeshHex != null) touch(senderMeshHex, hopCount, linkID)
    forwardBridge(envelope, senderMeshHex, sender)
    return true
  }

  private suspend fun sendBridgedAck(messageId: String, to: PopopxMeshPeerID) {
    if (!runningFlag || messageId.isEmpty() ||
      messageId.encodeToByteArray().size > PopopxMeshControlFrame.MAX_ARGUMENT_LENGTH
    ) {
      Log.i(
        "POPOPX_MESH",
        "mesh_send_skip reason=bridged_ack_guard running=$runningFlag message=$messageId " +
          "bytes=${messageId.encodeToByteArray().size}",
      )
      return
    }
    Log.i("POPOPX_MESH", "bridged_ack_send message=$messageId")
    val frame = PopopxMeshControlFrame.BridgedAck(messageId)
    val packet = packet(
      PopopxMeshMessageType.BRIDGED_ACK,
      outboundTTL(broadcast = false),
      to.bytes,
      frame.payload,
    )
    val meshHex = meshHexByPeerID[to.hex]
    if (meshHex != null && peersByHex[meshHex] != null) {
      deliver(packet, packet.packetID.meshHex(), peersByHex[meshHex], null)
    } else {
      deliverKnownPeer(packet, packet.packetID.meshHex(), to.hex, null)
    }
  }

  /** `BLE_ACK:<messageId>`, back over the same session the message came in on. */
  private suspend fun acknowledge(messageId: String, meshPublicKeyHex: String): Boolean {
    if (!runningFlag || messageId.length > PopopxMeshControlFrame.MAX_ARGUMENT_LENGTH) return false
    val record = peersByHex[meshPublicKeyHex] ?: return false
    val session = record.session ?: return false
    val frame = PopopxMeshControlFrame.DeliveryAck(messageId)
    val envelope = PopopxMeshEnvelope(
      id = UUID.randomUUID().toString().lowercase(),
      kind = PopopxMeshEnvelope.Kind.CONTROL,
      body = frame.text,
      hopTTL = configuredDefaultHopTtl,
    )
    val ciphertext = try {
      session.encrypt(PopopxMeshEnvelope.encode(envelope))
    } catch (e: Throwable) {
      return false
    }
    peersByHex[meshPublicKeyHex]?.session = session
    record.session = session
    val packet = packet(PopopxMeshMessageType.NOISE_ENCRYPTED, outboundTTL(broadcast = false), record.peerID.bytes, ciphertext)
    // A DeliveryAck must survive a link whose write gate is briefly shut (backoff or handshake settle).
    // Queue it through the same pending-forward path that `didBecomeWritable` flushes, instead of
    // dropping it as SendFailed(NoLinkToPeer).
    deliver(packet, packet.packetID.meshHex(), record, null, queueWhenBlocked = true)
    return true
  }

  /**
   * Returns false for a repeated `PPXID1` beacon from the same authenticated key inside the
   * short dedup window. Retries still receive their BLE ACK; only adoption/flush side effects are
   * suppressed so a peer's peer-appeared beacon storm stays idempotent.
   */
  private fun recordIdentityBeacon(meshPublicKeyHex: String, now: Long): Boolean {
    pruneIdentityBeacons(now)
    val previous = recentIdentityBeacons[meshPublicKeyHex]
    if (previous != null && now >= previous && now - previous < IDENTITY_BEACON_DEDUP_WINDOW_MILLIS) {
      return false
    }
    if (recentIdentityBeacons.size >= MAX_RECENT_IDENTITY_BEACONS) {
      val oldest = recentIdentityBeacons.entries.minByOrNull { it.value }?.key
      if (oldest != null) recentIdentityBeacons.remove(oldest)
    }
    recentIdentityBeacons[meshPublicKeyHex] = now
    return true
  }

  private fun pruneIdentityBeacons(now: Long) {
    if (recentIdentityBeacons.isEmpty()) return
    val iterator = recentIdentityBeacons.entries.iterator()
    while (iterator.hasNext()) {
      val entry = iterator.next()
      if (now >= entry.value && now - entry.value >= IDENTITY_BEACON_DEDUP_WINDOW_MILLIS) {
        iterator.remove()
      }
    }
  }

  private suspend fun consumeFragment(packet: PopopxMeshPacket, hopCount: Int, linkID: String): Boolean {
    if (!packet.isBroadcast && packet.recipientPeerID != identityValue.peerID) {
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_drop reason=fragment_not_addressed packet=${packet.packetID.meshHex()} link=$linkID",
      )
      return true
    }
    val appended = fragments.append(packet, nowMillis())
    if (appended == null) {
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_drop reason=fragment_malformed packet=${packet.packetID.meshHex()} " +
          "bytes=${packet.payload.size} link=$linkID",
      )
      return true
    }
    if (appended is PopopxMeshAssemblerOutcome.Stored) {
      // Not a hole a retransmission could fill: the pieces still missing are separate packets with
      // separate ids.
      return true
    }
    if (appended is PopopxMeshAssemblerOutcome.Rejected) {
      return when (appended.reason) {
        is PopopxMeshFragmentRejection.TooManyInFlight,
        is PopopxMeshFragmentRejection.Expired,
        -> {
          // Both are about when the piece arrived rather than what it holds: the table may have room by
          // the next copy, and a piece that opened a stream past its lifetime starts a clean one.
          // Refusing to look at them again is how a long message disappears.
          Log.i(
            "POPOPX_MESH",
            "mesh_recv_retry reason=fragment_${appended.reason::class.simpleName} " +
              "packet=${packet.packetID.meshHex()} link=$linkID",
          )
          false
        }
        else -> {
          Log.i(
            "POPOPX_MESH",
            "mesh_recv_drop reason=fragment_rejected detail=${appended.reason::class.simpleName} " +
              "packet=${packet.packetID.meshHex()} link=$linkID",
          )
          true
        }
      }
    }
    val outcome = appended as PopopxMeshAssemblerOutcome.Complete
    if (outcome.originalType == PopopxMeshMessageType.FRAGMENT.wireValue ||
      outcome.originalType == PopopxMeshMessageType.NOISE_HANDSHAKE.wireValue
    ) {
      // A stream that reassembles into another fragment, or into a handshake we would feed to the cipher,
      // is a wrapper loop. A node cannot name our handshake messages for us.
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_drop reason=fragment_wrapper_loop original_type=${outcome.originalType} " +
          "packet=${packet.packetID.meshHex()} link=$linkID",
      )
      return true
    }
    // The fragmenter repeats the sender, recipient, timestamp, TTL and signature on every piece, so the
    // finished payload needs no second frame to become a packet.
    val inner = PopopxMeshPacket(
      version = packet.version,
      type = outcome.originalType,
      ttl = packet.ttl,
      timestamp = packet.timestamp,
      senderID = packet.senderID,
      recipientID = packet.recipientID,
      payload = outcome.data,
      signature = packet.signature,
    )
    if (inner.senderPeerID == identityValue.peerID) {
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_drop reason=fragment_self_sender original_type=${outcome.originalType} " +
          "bytes=${outcome.data.size} link=$linkID",
      )
      return true
    }
    // The finished packet is a different id from every piece that carried it, and this one is remembered
    // the moment it exists: the stream is complete, so a second copy of any piece can only duplicate a
    // message this node has already run.
    if (!recentPackets.note(inner.packetID)) {
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_drop reason=fragment_duplicate original_type=${outcome.originalType} " +
          "packet=${inner.packetID.meshHex()} link=$linkID",
      )
      return true
    }
    return consume(inner, hopCount, linkID)
  }

  private suspend fun consumeAnnounce(packet: PopopxMeshPacket, hopCount: Int, linkID: String) {
    val sender = packet.senderPeerID
    if (sender == null) {
      Log.i("POPOPX_MESH", "mesh_recv_drop reason=announce_no_sender bytes=${packet.payload.size}")
      return
    }
    val fields = decodeAnnounce(packet.payload)
    if (fields == null) {
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_drop reason=announce_decode_failed packet=${packet.packetID.meshHex()} " +
          "bytes=${packet.payload.size} link=$linkID",
      )
      return
    }
    val keyHex = fields[ANNOUNCE_PUBLIC_KEY_FIELD]
    if (keyHex == null) {
      Log.i("POPOPX_MESH", "mesh_recv_drop reason=announce_no_key packet=${packet.packetID.meshHex()} link=$linkID")
      return
    }
    if (keyHex.length != PopopxMeshIdentity.KEY_BYTE_COUNT * 2) {
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_drop reason=announce_bad_key_length packet=${packet.packetID.meshHex()} len=${keyHex.length}",
      )
      return
    }
    val peerPublicKey = keyHex.meshHexToBytes()
    if (peerPublicKey == null) {
      Log.i("POPOPX_MESH", "mesh_recv_drop reason=announce_bad_key_hex packet=${packet.packetID.meshHex()}")
      return
    }
    if (PopopxMeshPeerID.fromPublicKey(peerPublicKey) != sender) {
      Log.i(
        "POPOPX_MESH",
        "mesh_recv_drop reason=announce_peer_id_mismatch packet=${packet.packetID.meshHex()} " +
          "sender=${sender.hex.take(16)}",
      )
      return
    }
    val meshHex = peerPublicKey.meshHex()
    val record = peersByHex[meshHex] ?: PeerRecord(
      meshPublicKeyHex = meshHex,
      peerID = sender,
      nickname = null,
      hopCount = hopCount,
      lastSeenAtMillis = nowMillis(),
      isDirect = false,
    ).also { peersByHex[meshHex] = it }
    record.nickname = fields[ANNOUNCE_NICKNAME_FIELD] ?: record.nickname
    record.capabilities = parseAnnounceCapabilities(fields[ANNOUNCE_CAPABILITIES_FIELD])
    val signing = fields[ANNOUNCE_SIGNING_KEY_FIELD]?.takeIf { it.isMeshPublicKey() }
    groupCoordinator.recordPeer(meshHex, signing, record.nickname)
    if (bindingStore.noteSeen(meshHex, record.nickname, nowMillis())) pairingCoordinator.refreshBindings()
    touch(hopCount, linkID, record)
    meshHexByPeerID[sender.hex] = meshHex
    publish(PopopxMeshEvent.PeerAppeared(record.peer))
  }

  /**
   * iOS decodes the announce payload as `[String: String]`, so a member whose value is a number, a bool,
   * null or an object fails the whole payload rather than that field. [JsonFlatReader] is the same
   * strictness applied to a document with no fixed shape.
   */
  private fun decodeAnnounce(data: ByteArray): Map<String, String>? {
    val members = JsonFlatReader(data.toString(Charsets.UTF_8)).readObject() ?: return null
    val out = HashMap<String, String>(members.size)
    for ((key, value) in members) {
      val text = (value as? JsonValue.Str)?.text ?: return null
      if (!out.containsKey(key)) out[key] = text
    }
    return out
  }

  private fun parseAnnounceCapabilities(raw: String?): Set<String> {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return emptySet()
    return text.split(',').map { it.trim() }.filter { it.isNotEmpty() && it.length <= 64 }.toSet()
  }

  private fun announcePayload(): ByteArray {
    val fields = LinkedHashMap<String, String>()
    val chosen = nickname
    if (chosen != null && chosen.isNotEmpty()) fields[ANNOUNCE_NICKNAME_FIELD] = chosen
    fields[ANNOUNCE_PUBLIC_KEY_FIELD] = identityValue.meshPublicKeyHex
    fields[ANNOUNCE_SIGNING_KEY_FIELD] = groupCoordinator.localSigningPublicKeyHex
    val capabilities = announceCapabilitiesProvider?.invoke()
      ?.map { it.trim() }
      ?.filter { it.isNotEmpty() && it.length <= 64 && !it.contains(',') }
      ?.distinct()
      ?.sorted()
      .orEmpty()
    if (capabilities.isNotEmpty()) fields[ANNOUNCE_CAPABILITIES_FIELD] = capabilities.joinToString(",")
    // Key order is sorted, deliberately not a copy of iOS': the announce goes through a plain JSONEncoder
    // there, so its order comes from a per-process seed and varies between runs (measured as
    // `announce.distinctOrderings` in the vector file). A reader cannot depend on it, and every reader here
    // keys by name.
    val ordered = LinkedHashMap<String, String>()
    for (key in fields.keys.toList().sorted()) ordered[key] = fields[key]!!
    // No `signpub`: the Ed25519 signing key belongs to the group layer, which is held this phase. A node
    // that has no module 8 simply does not learn our signing key, exactly as for an older iOS build.
    val out = StringBuilder("{")
    for ((index, entry) in ordered.entries.withIndex()) {
      if (index > 0) out.append(',')
      out.append(PopopxMeshEnvelope.jsonString(entry.key)).append(':').append(PopopxMeshEnvelope.jsonString(entry.value))
    }
    out.append('}')
    return out.toString().toByteArray(Charsets.UTF_8)
  }

  private suspend fun consumeBroadcastMessage(packet: PopopxMeshPacket, hopCount: Int) {
    val sender = packet.senderPeerID
    if (sender == null) {
      Log.i("POPOPX_MESH", "mesh_recv_drop reason=message_no_sender packet=${packet.packetID.meshHex()}")
      return
    }
    if (!packet.isBroadcast) {
      Log.i("POPOPX_MESH", "mesh_recv_drop reason=direct_message_unsupported packet=${packet.packetID.meshHex()}")
      return
    }
    publish(
      PopopxMeshEvent.Inbound(
        PopopxMeshInbound(
          messageId = packet.packetID.meshHex(),
          sender = sender,
          senderMeshPublicKey = meshHexByPeerID[sender.hex]?.meshHexToBytes(),
          recipient = null,
          hopCount = hopCount,
          isBroadcast = true,
          receivedAtMillis = nowMillis(),
          body = PopopxMeshBody.Text(String(packet.payload, Charsets.UTF_8)),
        )
      )
    )
  }

  private suspend fun consumePing(packet: PopopxMeshPacket) {
    val sender = packet.senderPeerID
    if (sender == null) {
      Log.i("POPOPX_MESH", "mesh_recv_drop reason=ping_no_sender packet=${packet.packetID.meshHex()}")
      return
    }
    if (packet.recipientPeerID != identityValue.peerID) {
      Log.i("POPOPX_MESH", "mesh_recv_drop reason=ping_not_addressed packet=${packet.packetID.meshHex()}")
      return
    }
    val reply = packet(PopopxMeshMessageType.PONG, outboundTTL(broadcast = false), sender.bytes, packet.payload)
    deliverKnownPeer(reply, reply.packetID.meshHex(), sender.hex, null)
  }

  private suspend fun consumeLeave(packet: PopopxMeshPacket) {
    val sender = packet.senderPeerID
    if (sender == null) {
      Log.i("POPOPX_MESH", "mesh_recv_drop reason=leave_no_sender packet=${packet.packetID.meshHex()}")
      return
    }
    val meshHex = meshHexByPeerID[sender.hex]
    if (meshHex == null) {
      Log.i("POPOPX_MESH", "mesh_recv_drop reason=leave_unknown_sender sender=${sender.hex.take(16)}")
      return
    }
    forget(meshHex)
    publish(PopopxMeshEvent.PeerDisappeared(sender))
  }

  // MARK: - Relay

  /**
   * The flood: TTL hops, never back out of the ingress link, never twice the same packet, and jittered so
   * that two neighbours that heard the frame at once do not collide on the link.
   */
  private suspend fun relay(packet: PopopxMeshPacket, incoming: String): Boolean {
    if (packet.ttl <= 1) {
      // A frame that dies at our door is not a delivery failure of ours: the health layer owns that verdict
      // for traffic we sent, and this traffic belongs to someone else.
      Log.i("POPOPX_MESH", "packet_drop_ttl type=${packet.type} packet=${packet.packetID.meshHex()} ttl=${packet.ttl}")
      return false
    }
    val forwarded = PopopxMeshPacket(
      version = packet.version,
      type = packet.type,
      ttl = packet.ttl - 1,
      timestamp = packet.timestamp,
      senderID = packet.senderID,
      recipientID = packet.recipientID,
      payload = packet.payload,
      signature = packet.signature,
    )
    Log.i(
      "POPOPX_MESH",
      "packet_relay type=${packet.type} packet=${packet.packetID.meshHex()} ttl=${packet.ttl}->${forwarded.ttl}",
    )
    val delaySeconds = relayDelay()
    if (delaySeconds > 0.0) delay((delaySeconds * 1000).toLong())
    if (!runningFlag) return false
    val peer = packet.recipientPeerID?.let { meshHexByPeerID[it.hex] }?.let { peersByHex[it] }
    val outcome = deliver(forwarded, packet.packetID.meshHex(), peer, incoming)
    return outcome !is DeliveryOutcome.Refused
  }

  // MARK: - Peers

  /**
   * Records that this peer was heard at this many hops, on this link. The `linkID` a frame arrived on proves
   * the peer is one hop away *if the link is ours*; a relayed frame carries no link at all, so a null link
   * keeps the peer indirect.
   */
  private fun touch(hopCount: Int, linkID: String?, record: PeerRecord) {
    record.hopCount = hopCount
    record.lastSeenAtMillis = nowMillis()
    if (linkID != null) {
      record.linkIDs.add(linkID)
      meshHexByLink[linkID] = record.meshPublicKeyHex
      record.isDirect = true
    }
  }

  private fun touch(meshPublicKeyHex: String, hopCount: Int, linkID: String?) {
    val record = peersByHex[meshPublicKeyHex] ?: return
    touch(hopCount, linkID, record)
  }

  private fun forget(meshPublicKeyHex: String) {
    val record = peersByHex.remove(meshPublicKeyHex) ?: return
    meshHexByPeerID.remove(record.peerID.hex)
    for ((linkID, bound) in meshHexByLink.filterValues { it == meshPublicKeyHex }) meshHexByLink.remove(linkID)
    settleHandshakeWaiters(meshPublicKeyHex)
  }

  // MARK: - Maintenance

  /** Public so a test can drive one tick of ageing and announcing without waiting five seconds. */
  suspend fun maintain() {
    withContext(dispatcher) { maintainOnThread() }
  }

  private suspend fun maintainOnThread() {
    val now = nowMillis()
    for ((meshHex, record) in peersByHex.entries.toList()) {
      val started = record.handshakeStartedAtMillis
      // Expired on the start time alone. The parked state must never outlive the exchange it belongs
      // to: `startHandshake` refuses to open a second handshake while one is parked, so a stale one —
      // and a handshake parked beside a session the peer has since abandoned is stale by definition —
      // would block every future attempt with nothing that could ever finish it.
      if (started != null && now - started > millisOf(config.connectTimeout)) {
        record.handshake = null
        record.handshakeStartedAtMillis = null
        settleHandshakeWaiters(meshHex)
      }
      // A peer we could not reach for four of the reachability windows, on no link of ours, is dropped; its
      // record is not the evidence a delivery failure is drawn from.
      if (record.linkIDs.isEmpty() && record.session == null &&
        now - record.lastSeenAtMillis > millisOf(config.peerReachabilityTimeout * 4)
      ) {
        forget(meshHex)
      }
    }
    for ((senderHex, entry) in responders.entries.toList()) {
      if (now - entry.second > millisOf(config.connectTimeout)) responders.remove(senderHex)
    }
    recentPackets.prune(now)
    pruneIdentityBeacons(now)
    fragments.prune(now)
    if (!runningFlag || !radioState.isUsable) return
    announceIfNeeded(now)
  }

  private suspend fun announceIfNeeded(now: Long) {
    val last = lastAnnounceAtMillis
    if (last != null && now - last < millisOf(config.announceInterval)) return
    lastAnnounceAtMillis = now
    val packet = packet(PopopxMeshMessageType.ANNOUNCE, outboundTTL(broadcast = true), null, announcePayload())
    deliver(packet, packet.packetID.meshHex(), null, null)
  }

  // MARK: - Transport delegate

  /**
   * Every callback hops onto [dispatcher] rather than running on the radio thread: iOS' delegate methods are
   * `nonisolated` and each starts a `Task` on the actor, which is the same confinement from the other side.
   */
  override fun didReceive(data: ByteArray, fromLinkID: String) {
    scope.launch { receiveOnThread(data, fromLinkID) }
  }

  override fun didUpdateState(state: PopopxBluetoothState) {
    scope.launch { radioChanged(state) }
  }

  override fun didOpen(link: PopopxBLELink) {
    // Nothing is bound yet: a link becomes a peer's link when a packet names it.
  }

  override fun didBecomeWritable(link: PopopxBLELink) {
    scope.launch {
      // First, because everything below needs a peer already bound to this link and a link that has
      // just opened has bound nobody: a send held for want of a link is what names it
      // (`PopopxMeshEngine.swift:1420-1458`).
      flushPendingForwards()
      val meshHex = meshHexByLink[link.linkID] ?: return@launch
      touch(meshHex, 0, link.linkID)
      val peer = peersByHex[meshHex] ?: return@launch
      publish(PopopxMeshEvent.PeerAppeared(peer.peer))
    }
  }

  override fun didClose(linkID: String, error: Exception?) {
    scope.launch {
      val meshHex = meshHexByLink.remove(linkID) ?: return@launch
      val peer = peersByHex[meshHex] ?: return@launch
      peer.linkIDs.remove(linkID)
      if (peer.linkIDs.isEmpty()) {
        peer.isDirect = false
        // module 4 turns this into a delivery failure for everything still in flight; that layer is held,
        // so the event is the whole report.
        publish(PopopxMeshEvent.PeerDisappeared(peer.peerID))
      }
    }
  }

  override fun didFailToSend(data: ByteArray, toLinkID: String, error: Exception?) {
    scope.launch {
      val packet = PopopxMeshPacket.decode(data) ?: return@launch
      // No recipient means a broadcast, and a broadcast the stack refused is just as much a lost frame.
      // The guard that returned here is why the plaza showed a message as sent that never left.
      val peer = packet.recipientPeerID
      val reason: PopopxMeshSendFailure = when {
        !radioState.isUsable -> PopopxMeshSendFailure.RadioUnavailable(radioState)
        error is PopopxBLETransportError -> PopopxMeshSendFailure.LinkDropped
        else -> PopopxMeshSendFailure.NoLinkToPeer
      }
      publish(PopopxMeshEvent.SendFailed(packet.packetID.meshHex(), peer, reason))
      if (reason is PopopxMeshSendFailure.LinkDropped && peer != null) {
        meshHexByPeerID[peer.hex]?.let { peersByHex[it]?.session = null }
      }
      retransmit(packet, peer)
    }
  }

  /**
   * One more attempt at a frame the radio refused outright. This is not an acknowledgement watchdog —
   * module 4 is not mounted in this port, and a frame that was handed over may have landed, so nothing
   * here is re-sent on a silence. A refusal is different evidence: the bytes never left this node, which
   * is the only condition under which trying again cannot show the peer the message twice.
   *
   * The backoff is one connection interval rather than a round trip: what refuses a write is a full
   * GATT queue, and that drains as soon as the stack takes the pending one.
   */
  private suspend fun retransmit(packet: PopopxMeshPacket, peerID: PopopxMeshPeerID?) {
    if (!runningFlag || config.meshDeliveryRetries <= 0) return
    val key = packet.packetID.meshHex()
    val spent = retransmits[key] ?: 0
    if (spent >= config.meshDeliveryRetries) return
    retransmits[key] = spent + 1
    delay(RETRANSMIT_BACKOFF_MILLIS)
    if (!runningFlag) return
    val peer = peerID?.let { meshHexByPeerID[it.hex] }?.let { peersByHex[it] }
    deliver(packet, key, peer, null)
  }

  private suspend fun radioChanged(state: PopopxBluetoothState) {
    radioState = state
    publish(PopopxMeshEvent.BluetoothState(state))
    if (state.isUsable) return
    // A radio that died takes its sessions with it: the next start re-handshakes rather than writing into a
    // session the stack has already forgotten.
    peersByHex.clear()
    meshHexByPeerID.clear()
    meshHexByLink.clear()
    recentIdentityBeacons.clear()
    responders.clear()
    // Held sends go with the sessions: a radio that has gone off cannot be blamed later for a
    // message the user was told was waiting, and a queue that outlives the switch is mesh state
    // the fuse rule says must not exist (`PopopxMeshEngine.swift:1394-1418`).
    clearPendingForwards()
    settleAllHandshakeWaiters()
  }

  // MARK: - Publishing

  private fun publish(event: PopopxMeshEvent) = hub.publish(event)

  companion object {
    /**
     * The engine the app mounted, or null while no mesh is running. iOS has `PopopxMeshEngine.shared`,
     * created on first touch; that shape is unsafe here because the panic-wipe path would then mint a
     * static key while it is trying to destroy one. Mounting is explicit: [start] claims it, [stop]
     * releases it, and a wipe reads whatever is actually running.
     */
    @Volatile
    var current: PopopxMeshEngine? = null
      private set

    /** Announce payload keys, verbatim from `Engine:85-92`. */
    const val ANNOUNCE_PUBLIC_KEY_FIELD: String = "pubkey"
    const val ANNOUNCE_NICKNAME_FIELD: String = "nickname"
    const val ANNOUNCE_SIGNING_KEY_FIELD: String = "signpub"
    const val ANNOUNCE_CAPABILITIES_FIELD: String = "capabilities"

    /** Static identity fingerprint usable from a QR/share path that must not open the radio. */
    fun localMeshFingerprintHex(secrets: PopopxMeshSecretStoring = PopopxMeshSecretStore()): String {
      val stored = secrets.data(PopopxMeshSecretStore.IDENTITY_SERVICE, PopopxMeshSecretStore.IDENTITY_ACCOUNT)
      val restored = stored?.let { PopopxMeshIdentity.of(it) }
      val identity = restored ?: run {
        val fresh = PopopxMeshIdentity.generate()
        secrets.set(fresh.privateSeed, PopopxMeshSecretStore.IDENTITY_SERVICE, PopopxMeshSecretStore.IDENTITY_ACCOUNT)
        fresh
      }
      return identity.meshFingerprintHex
    }

    /** How far back a peer's nonce may move before a frame is called a replay. */
    private val NOISE_REPLAY_WINDOW = PopopxNoiseSession.DEFAULT_REPLAY_WINDOW

    /** One connection interval, not one round trip: see [retransmit]. */
    private const val RETRANSMIT_BACKOFF_MILLIS = 250L

    private const val PROTOCOL_VERSION = 1
    private const val U_SHORT_MAX = 65_535

    /** `PopopxMeshPendingForwardQueue.defaultCapacity`. */
    private const val PENDING_FORWARD_CAPACITY = 256

    private const val IDENTITY_BEACON_DEDUP_WINDOW_MILLIS = 30_000L
    private const val MAX_RECENT_IDENTITY_BEACONS = 256

    private val SECURE_RANDOM = java.security.SecureRandom()

    private fun millisOf(seconds: Double): Long = (seconds * 1000).toLong()
  }
}
