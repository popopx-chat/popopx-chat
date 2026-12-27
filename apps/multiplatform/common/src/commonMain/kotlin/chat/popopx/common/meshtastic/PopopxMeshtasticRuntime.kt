package chat.popopx.common.meshtastic

import chat.popopx.common.mesh.PopopxCrossCarrierEngineListener
import chat.popopx.common.mesh.PopopxCrossCarrierWire
import chat.popopx.common.mesh.PopopxDirectMeshChat
import chat.popopx.common.mesh.PopopxDirectMeshIngress
import chat.popopx.common.mesh.PopopxMeshContactLinkStore
import chat.popopx.common.mesh.PopopxMeshEngine
import chat.popopx.common.mesh.PopopxMeshFusePhase
import chat.popopx.common.mesh.PopopxMeshKillSwitch
import chat.popopx.common.mesh.PopopxMeshSecretStore
import chat.popopx.common.mesh.PopopxMeshSecretStoring
import chat.popopx.common.mesh.PopopxMessageRouter
import chat.popopx.common.mesh.PopopxOfflineMessaging
import chat.popopx.common.mesh.PopopxOfflineQueue
import chat.popopx.common.mesh.PopopxSharedMessageDeduplicator
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.ComposedMessage
import chat.popopx.common.model.MsgContent
import chat.popopx.common.model.PopopxSendOutcome
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.settings
import chat.popopx.meshtastic.BleBridgeRouteTable
import chat.popopx.meshtastic.BleToLoRaBridge
import chat.popopx.meshtastic.BleToLoRaDecision
import chat.popopx.meshtastic.BridgeAckSchedule
import chat.popopx.meshtastic.BridgeDecision
import chat.popopx.meshtastic.BridgeDirection
import chat.popopx.meshtastic.BridgeEnvelope
import chat.popopx.meshtastic.BridgeEnvelopeCodec
import chat.popopx.meshtastic.BridgeRejectReason
import chat.popopx.meshtastic.BridgeRelayEngine
import chat.popopx.meshtastic.BridgeRelayState
import chat.popopx.meshtastic.BridgeTargetRoute
import chat.popopx.meshtastic.BridgeWhitelist
import chat.popopx.meshtastic.CrossTransportAddressing
import chat.popopx.meshtastic.CrossTransportBridgeLimits
import chat.popopx.meshtastic.CrossTransportDedupStore
import chat.popopx.meshtastic.CrossTransportDirection
import chat.popopx.meshtastic.CrossTransportEnvelope
import chat.popopx.meshtastic.CrossTransportEnvelopeCodec
import chat.popopx.meshtastic.CrossTransportLimits
import chat.popopx.meshtastic.CrossTransportReceiptStage
import chat.popopx.meshtastic.CrossTransportReceiptTracker
import chat.popopx.meshtastic.CrossTransportRejectReason
import chat.popopx.meshtastic.CrossTransportRouteStorage
import chat.popopx.meshtastic.CrossTransportSmpDownlinkSource
import chat.popopx.meshtastic.CrossTransportWhitelist
import chat.popopx.meshtastic.MeshtasticBridgeAckCodec
import chat.popopx.meshtastic.MeshtasticBytes
import chat.popopx.meshtastic.MeshtasticDirectMessageCodec
import chat.popopx.meshtastic.MeshtasticIncomingPacket
import chat.popopx.meshtastic.MeshtasticLimits
import chat.popopx.meshtastic.MeshtasticLocalIdentity
import chat.popopx.meshtastic.MeshtasticNearbyNode
import chat.popopx.meshtastic.MeshtasticNoopRadio
import chat.popopx.meshtastic.MeshtasticRadio
import chat.popopx.meshtastic.MeshtasticRadioListener
import chat.popopx.meshtastic.MeshtasticRadioState
import chat.popopx.meshtastic.MeshtasticRadioStatus
import chat.popopx.meshtastic.MeshtasticScanState
import chat.popopx.meshtastic.PresenceBeaconScheduler
import chat.popopx.meshtastic.SmpGatewayBridge
import chat.popopx.meshtastic.SmpGatewayDecision
import chat.popopx.meshtastic.SmpGatewayRouteTable
import chat.popopx.meshtastic.TransportChannel
import chat.popopx.meshtastic.TransportRecovery
import chat.popopx.meshtastic.TransportRouter
import chat.popopx.meshtastic.TransportRouterState
import chat.popopx.meshtastic.platformMeshtasticRadio
import com.russhwolf.settings.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Base64

object PopopxMeshtasticSecretKeys {
  const val IDENTITY_SERVICE: String = "chat.popopx.meshtastic.identity"
  const val IDENTITY_ACCOUNT: String = "x25519-v1"
  const val BINDING_SERVICE: String = "chat.popopx.meshtastic.bindings"
  const val BINDING_ACCOUNT: String = "bindings.v1"
}

object PopopxMeshtasticWire {
  const val BRIDGE_PREFIX: String = "PPXMTRG1:"
  const val CROSS_PREFIX: String = PopopxCrossCarrierWire.PREFIX

  fun isBridgeCarrier(text: String): Boolean =
    text.trim().startsWith(BRIDGE_PREFIX)

  fun encodeBridgeCarrier(rawEnvelope: ByteArray): String =
    BRIDGE_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(rawEnvelope)

  fun decodeBridgeCarrier(text: String): ByteArray? =
    decodeWithPrefix(text, BRIDGE_PREFIX)

  fun isCrossCarrier(text: String): Boolean =
    text.trim().startsWith(CROSS_PREFIX)

  fun encodeCrossCarrier(rawEnvelope: ByteArray): String =
    CROSS_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(rawEnvelope)

  fun decodeCrossCarrier(text: String): ByteArray? =
    decodeWithPrefix(text, CROSS_PREFIX)

  private fun decodeWithPrefix(text: String, prefix: String): ByteArray? {
    val trimmed = text.trim()
    if (!trimmed.startsWith(prefix)) return null
    val body = trimmed.substring(prefix.length)
    if (body.isEmpty()) return null
    return try {
      Base64.getUrlDecoder().decode(body).takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
      null
    }
  }
}

@Serializable
data class PopopxMeshtasticBinding(
  val contactId: Long,
  val nodeId: Long,
  val nodeAlias: String = "",
  val publicKeyHex: String,
  val verifiedAtMs: Long = 0L,
)

@Serializable
private data class PopopxMeshtasticBindingsFile(
  val schemaVersion: Int = 1,
  val bindings: List<PopopxMeshtasticBinding> = emptyList(),
)

/**
 * Durable user-verified mapping between a local contact and a Meshtastic node. A node id is never
 * treated as POPOPX identity on its own: only a binding created through this store lets the runtime
 * encrypt to the node's X25519 key or accept its direct messages.
 */
class PopopxMeshtasticBindingStore(
  private val secrets: PopopxMeshSecretStoring = PopopxMeshSecretStore(),
  private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true },
) {
  private val lock = Any()
  private var loaded = false
  private var corrupt = false
  private val _bindings = MutableStateFlow<Map<Long, PopopxMeshtasticBinding>>(emptyMap())
  val bindings: StateFlow<Map<Long, PopopxMeshtasticBinding>> = _bindings.asStateFlow()

  fun isCorrupt(): Boolean = synchronized(lock) {
    ensureLoadedLocked()
    corrupt
  }

  fun all(): List<PopopxMeshtasticBinding> = synchronized(lock) {
    ensureLoadedLocked()
    _bindings.value.values.sortedBy { it.contactId }
  }

  fun forContact(contactId: Long): PopopxMeshtasticBinding? = synchronized(lock) {
    ensureLoadedLocked()
    _bindings.value[contactId]
  }

  fun byNodeId(nodeId: Long): PopopxMeshtasticBinding? = synchronized(lock) {
    ensureLoadedLocked()
    _bindings.value.values.firstOrNull { it.nodeId == nodeId }
  }

  fun bind(
    contactId: Long,
    nodeId: Long,
    nodeAlias: String,
    publicKeyHex: String,
    verifiedAtMs: Long = System.currentTimeMillis(),
  ): PopopxMeshtasticBinding? = synchronized(lock) {
    ensureLoadedLocked()
    if (contactId <= 0L || nodeId <= 0L) return@synchronized null
    val key = normalizePublicKeyHex(publicKeyHex) ?: return@synchronized null
    val binding = PopopxMeshtasticBinding(
      contactId = contactId,
      nodeId = nodeId,
      nodeAlias = nodeAlias.trim(),
      publicKeyHex = key,
      verifiedAtMs = verifiedAtMs,
    )
    val updated = LinkedHashMap(_bindings.value)
    updated.entries.removeAll { it.value.nodeId == nodeId || it.key == contactId }
    updated[contactId] = binding
    if (!persistLocked(updated.values.toList())) return@synchronized null
    _bindings.value = updated
    binding
  }

  fun remove(contactId: Long): Boolean = synchronized(lock) {
    ensureLoadedLocked()
    val updated = LinkedHashMap(_bindings.value)
    if (updated.remove(contactId) == null) return@synchronized true
    if (!persistLocked(updated.values.toList())) return@synchronized false
    _bindings.value = updated
    true
  }

  fun clear() = synchronized(lock) {
    ensureLoadedLocked()
    secrets.remove(PopopxMeshtasticSecretKeys.BINDING_SERVICE, PopopxMeshtasticSecretKeys.BINDING_ACCOUNT)
    _bindings.value = emptyMap()
    corrupt = false
  }

  fun reload() = synchronized(lock) {
    loaded = false
    corrupt = false
    _bindings.value = emptyMap()
    ensureLoadedLocked()
  }

  private fun ensureLoadedLocked() {
    if (loaded) return
    loaded = true
    val raw = secrets.data(PopopxMeshtasticSecretKeys.BINDING_SERVICE, PopopxMeshtasticSecretKeys.BINDING_ACCOUNT)
    if (raw == null || raw.isEmpty()) return
    val parsed = try {
      json.decodeFromString<PopopxMeshtasticBindingsFile>(raw.decodeToString())
    } catch (_: Exception) {
      corrupt = true
      Log.w("POPOPX_MESH", "meshtastic_bindings_corrupt")
      return
    }
    val map = LinkedHashMap<Long, PopopxMeshtasticBinding>()
    for (binding in parsed.bindings) {
      val key = normalizePublicKeyHex(binding.publicKeyHex) ?: continue
      if (binding.contactId <= 0L || binding.nodeId <= 0L) continue
      if (map.containsKey(binding.contactId) || map.values.any { it.nodeId == binding.nodeId }) continue
      map[binding.contactId] = binding.copy(publicKeyHex = key)
    }
    _bindings.value = map
  }

  private fun persistLocked(values: List<PopopxMeshtasticBinding>): Boolean {
    val payload = json.encodeToString(PopopxMeshtasticBindingsFile(bindings = values))
    val ok = secrets.set(
      payload.encodeToByteArray(),
      PopopxMeshtasticSecretKeys.BINDING_SERVICE,
      PopopxMeshtasticSecretKeys.BINDING_ACCOUNT,
    )
    if (!ok) Log.w("POPOPX_MESH", "meshtastic_bindings_persist_failed count=${values.size}")
    return ok
  }

  companion object {
    fun normalizePublicKeyHex(hex: String?): String? {
      val clean = hex?.trim()?.lowercase() ?: return null
      if (clean.length != 64) return null
      if (!clean.all { it in '0'..'9' || it in 'a'..'f' }) return null
      return clean
    }
  }
}

class PopopxMeshtasticIdentityStore(
  private val secrets: PopopxMeshSecretStoring = PopopxMeshSecretStore(),
) {
  private val lock = Any()

  fun load(): MeshtasticLocalIdentity? = synchronized(lock) {
    val raw = secrets.data(PopopxMeshtasticSecretKeys.IDENTITY_SERVICE, PopopxMeshtasticSecretKeys.IDENTITY_ACCOUNT)
      ?: return@synchronized null
    if (raw.size != 32) return@synchronized null
    MeshtasticLocalIdentity.fromPrivateKeyHex(MeshtasticBytes.bytesToHex(raw))
  }

  fun loadOrCreate(): MeshtasticLocalIdentity? = synchronized(lock) {
    load()?.let { return@synchronized it }
    val generated = MeshtasticLocalIdentity.generate()
    val stored = secrets.set(
      generated.privateKey,
      PopopxMeshtasticSecretKeys.IDENTITY_SERVICE,
      PopopxMeshtasticSecretKeys.IDENTITY_ACCOUNT,
    )
    if (!stored) Log.w("POPOPX_MESH", "meshtastic_identity_persist_failed")
    generated
  }
}

class PopopxMeshtasticSettings(
  private val defaults: Settings = settings,
) {
  fun gatewayEnabled(): Boolean =
    runCatching { defaults.getBooleanOrNull(GATEWAY_ENABLED_KEY) }.getOrNull() ?: false

  fun setGatewayEnabled(enabled: Boolean): Boolean = runCatching {
    defaults.putBoolean(GATEWAY_ENABLED_KEY, enabled)
    gatewayEnabled() == enabled
  }.getOrDefault(false)

  fun crossBridgeEnabled(): Boolean =
    runCatching { defaults.getBooleanOrNull(CROSS_BRIDGE_ENABLED_KEY) }.getOrNull() ?: false

  fun setCrossBridgeEnabled(enabled: Boolean): Boolean = runCatching {
    defaults.putBoolean(CROSS_BRIDGE_ENABLED_KEY, enabled)
    crossBridgeEnabled() == enabled
  }.getOrDefault(false)

  companion object {
    const val GATEWAY_ENABLED_KEY: String = "chat.popopx.meshtastic.bridgeGatewayEnabled"
    const val CROSS_BRIDGE_ENABLED_KEY: String = "chat.popopx.meshtastic.bleLoRaBridgeEnabled"
  }
}

/**
 * Binds the platform Meshtastic radio to POPOPX: encrypted 1:1 text, the three-channel
 * [TransportRouter], offline queue recovery, and the optional default-off bridge relay.
 */
class PopopxMeshtasticRuntime(
  val radio: MeshtasticRadio = platformMeshtasticRadio(),
  val router: TransportRouter = TransportRouter(),
  val bridge: BridgeRelayEngine = BridgeRelayEngine(),
  val settings: PopopxMeshtasticSettings = PopopxMeshtasticSettings(),
  val bindings: PopopxMeshtasticBindingStore = PopopxMeshtasticBindingStore(),
  private val identityStore: PopopxMeshtasticIdentityStore = PopopxMeshtasticIdentityStore(),
  private val offlineQueue: PopopxOfflineQueue = PopopxOfflineQueue.shared,
  private val dedup: PopopxSharedMessageDeduplicator = PopopxSharedMessageDeduplicator.shared,
  private val messageRouter: PopopxMessageRouter = PopopxMessageRouter.shared,
  private val nowMillis: () -> Long = { System.currentTimeMillis() },
  private val crossRouteStorage: CrossTransportRouteStorage =
    PopopxSecretCrossTransportRouteStorage(PopopxMeshSecretStore()),
  val bleBridgeRouteTable: BleBridgeRouteTable = BleBridgeRouteTable(crossRouteStorage, nowMillis),
  val smpGatewayRouteTable: SmpGatewayRouteTable = SmpGatewayRouteTable(crossRouteStorage, nowMillis),
  private val crossBoundGatewayNodeId: Long? = null,
  val crossBridge: BleToLoRaBridge = BleToLoRaBridge(
    routeTable = bleBridgeRouteTable,
    dedup = CrossTransportDedupStore(),
    boundGatewayNodeId = crossBoundGatewayNodeId,
  ),
  val smpGateway: SmpGatewayBridge = SmpGatewayBridge(
    routeTable = smpGatewayRouteTable,
    dedup = CrossTransportDedupStore(),
  ),
  private val crossSmpDownlinkSource: CrossTransportSmpDownlinkSource = EmptyCrossTransportSmpDownlinkSource,
  private val smpCrossBridgeSender: suspend (Long, ByteArray) -> Boolean = ::defaultSmpCrossBridgeSender,
  private val crossCarrierSender: suspend (String, String) -> Boolean = ::defaultCrossCarrierSender,
  private val crossWhitelistProvider: (() -> CrossTransportWhitelist)? = null,
  private val nearbyBridgePeerProvider: suspend () -> String? = ::defaultNearbyBridgePeer,
  val crossReceipts: CrossTransportReceiptTracker = PopopxCrossTransportReceipts.tracker,
  val presenceBeaconScheduler: PresenceBeaconScheduler = PresenceBeaconScheduler(),
  private val deliverDirect: suspend (Long, ChatItem) -> Boolean = { contactId, item ->
    PopopxDirectMeshIngress.deliverToChatModel(contactId, item)
  },
  private val smpBridgeSender: suspend (Long, ByteArray) -> Boolean = ::defaultSmpBridgeSender,
  private val smpGroupBridgeSender: suspend (Long, ByteArray) -> Boolean = { _, _ -> false },
  private val trustedGroupIdsProvider: () -> Set<Long> = { emptySet() },
  private val networkOnlineProvider: () -> Boolean = {
    PopopxDirectMeshChat.networkOnline(chatModel.networkInfo.value)
  },
  private val cabinBleAvailableProvider: () -> Boolean = ::defaultCabinBleAvailable,
  private val cabinBleFailedProvider: () -> Boolean = ::defaultCabinBleFailed,
  private val recoveryFlush: suspend (TransportRecovery) -> Unit = {
    messageRouter.flushPendingMessagesOnNetworkRestore()
  },
  private val scope: CoroutineScope = CoroutineScope(
    SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
      Log.w("POPOPX_MESH", "meshtastic_runtime_scope_failed reason=${error::class.simpleName}")
    },
  ),
) {
  val routerState: StateFlow<TransportRouterState> get() = router.state
  val radioStatus: StateFlow<MeshtasticRadioStatus> get() = radio.status
  val radioNodes: StateFlow<List<MeshtasticNearbyNode>> get() = radio.nodes
  val scanState: StateFlow<MeshtasticScanState> get() = radio.scanState
  val bridgeState: StateFlow<BridgeRelayState> get() = bridge.state
  val bindingState: StateFlow<Map<Long, PopopxMeshtasticBinding>> get() = bindings.bindings
  private val _crossTransportState = MutableStateFlow(PopopxCrossTransportState())
  val crossTransportState: StateFlow<PopopxCrossTransportState> = _crossTransportState.asStateFlow()

  private data class PendingOutbound(
    val messageId: String,
    val contactId: Long,
    val targetNodeId: Long,
  )

  private val lifecycleLock = Any()
  private var started = false
  private var tickerJob: Job? = null
  private val pendingOutboundLock = Any()
  private val pendingOutbound = LinkedHashMap<Long, PendingOutbound>()
  private val identityLock = Any()
  private var identityLoaded = false
  private var cachedIdentity: MeshtasticLocalIdentity? = null
  @Volatile private var nearbyBridgeMeshKeyHex: String? = null
  private var attachedCrossEngine: PopopxMeshEngine? = null

  private val listener = object : MeshtasticRadioListener {
    override fun onPacket(packet: MeshtasticIncomingPacket) {
      scope.launch {
        try {
          handleIncomingPacket(packet)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          Log.w("POPOPX_MESH", "meshtastic_packet_failed from=${packet.fromNodeId} reason=${e::class.simpleName}")
        }
      }
    }

    override fun onAck(packetId: Long) {
      scope.launch {
        try {
          handleAck(packetId)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          Log.w("POPOPX_MESH", "meshtastic_ack_failed packet=$packetId reason=${e::class.simpleName}")
        }
      }
    }

    override fun onNak(packetId: Long, errorCode: Int) {
      scope.launch {
        try {
          handleNak(packetId, errorCode)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          Log.w("POPOPX_MESH", "meshtastic_nak_failed packet=$packetId reason=${e::class.simpleName}")
        }
      }
    }

    override fun onStatusChanged(status: MeshtasticRadioStatus) {
      onRadioStatus(status)
    }
  }

  fun start() {
    synchronized(lifecycleLock) {
      if (started) return
      started = true
      radio.setListener(listener)
      onRadioStatus(radio.status.value)
      router.onNetworkSample(networkOnlineProvider(), nowMillis())
      refreshBridgeState()
      attachCrossTransportEngineIfNeeded()
      tickerJob = scope.launch {
        while (isActive) {
          delay(TICK_MS)
          tick()
        }
      }
    }
  }

  fun stop() {
    synchronized(lifecycleLock) {
      started = false
      tickerJob?.cancel()
      tickerJob = null
      radio.setListener(null)
    }
  }

  internal suspend fun tick() {
    val now = nowMillis()
    router.onNetworkSample(networkOnlineProvider(), now)
    router.onCabinBleAvailability(cabinBleAvailableProvider(), now)
    router.onCabinBleFailed(cabinBleFailedProvider(), now)
    router.tick(now)
    attachCrossTransportEngineIfNeeded()
    refreshCrossTransportState(now)
    tickCrossTransport(now)
    refreshCrossTransportState(now)
    val recovery = router.takeRecovery()
    if (recovery != null) {
      try {
        recoveryFlush(recovery)
        for (id in recovery.messageIds) router.acknowledgeMessage(id)
        Log.i(
          "POPOPX_MESH",
          "meshtastic_recovery target=${recovery.targetChannel} count=${recovery.messageIds.size} " +
            "keep_meshtastic=${if (recovery.keepMeshtasticConnectionOpen) 1 else 0}",
        )
      } catch (e: CancellationException) {
        router.requeueRecovery(recovery.messageIds)
        throw e
      } catch (e: Throwable) {
        router.requeueRecovery(recovery.messageIds)
        Log.w("POPOPX_MESH", "meshtastic_recovery_flush_failed reason=${e::class.simpleName}")
      }
    }
  }

  fun onNetworkSample(online: Boolean) {
    val now = nowMillis()
    router.onNetworkSample(online, now)
    router.tick(now)
    refreshBridgeState()
  }

  fun selectChannel(channel: TransportChannel) {
    val now = nowMillis()
    router.selectManualChannel(channel, now)
    refreshBridgeState()
  }

  fun resetChannelToAuto() {
    val now = nowMillis()
    router.clearManualChannel(now)
    refreshBridgeState()
  }

  fun dismissMeshtasticGuide() {
    router.dismissMeshtasticGuide(nowMillis())
  }

  fun scanNearbyRadio(timeoutMs: Long = MeshtasticLimits.SCAN_TIMEOUT_MS) {
    radio.scan(timeoutMs)
  }

  fun stopScan() {
    radio.stopScan()
  }

  fun connectRadio(deviceAddress: String) {
    if (deviceAddress.isBlank()) return
    radio.connect(deviceAddress)
  }

  fun disconnectRadio() {
    radio.disconnect()
    refreshBridgeState()
  }

  fun gatewayEnabled(): Boolean = settings.gatewayEnabled()

  fun setGatewayEnabled(enabled: Boolean): Boolean {
    val persisted = settings.setGatewayEnabled(enabled)
    refreshBridgeState()
    return persisted
  }

  fun crossBridgeEnabled(): Boolean = settings.crossBridgeEnabled()

  fun setCrossBridgeEnabled(enabled: Boolean): Boolean {
    val persisted = settings.setCrossBridgeEnabled(enabled)
    refreshBridgeState()
    return persisted
  }

  fun refreshBridgeState() {
    val status = radio.status.value
    val connected = status.state == MeshtasticRadioState.CONNECTED
    val online = router.state.value.onlineStable
    bridge.updateState(
      enabled = settings.gatewayEnabled(),
      radioConnected = connected,
      internetOnline = online,
      batteryPercent = status.batteryPercent,
    )
    crossBridge.updateState(
      enabled = settings.crossBridgeEnabled(),
      radioConnected = connected,
      internetOnline = online,
      cabinBleAvailable = runCatching { cabinBleAvailableProvider() }.getOrDefault(false),
      batteryPercent = status.batteryPercent,
    )
    smpGateway.updateState(
      enabled = settings.gatewayEnabled(),
      radioConnected = connected,
      internetOnline = online,
      batteryPercent = status.batteryPercent,
    )
    publishCrossTransportState()
  }

  fun bindingForContact(contactId: Long): PopopxMeshtasticBinding? = bindings.forContact(contactId)

  suspend fun bindContact(contactId: Long, node: MeshtasticNearbyNode): PopopxMeshtasticBinding? {
    val publicKey = node.publicKeyHex ?: return null
    return bindContact(contactId, node.nodeId, node.displayName, publicKey)
  }

  suspend fun bindContact(
    contactId: Long,
    nodeId: Long,
    nodeAlias: String,
    publicKeyHex: String,
  ): PopopxMeshtasticBinding? {
    val binding = bindings.bind(
      contactId = contactId,
      nodeId = nodeId,
      nodeAlias = nodeAlias,
      publicKeyHex = publicKeyHex,
      verifiedAtMs = nowMillis(),
    ) ?: return null
    mirrorContactBinding(binding)
    Log.i(
      "POPOPX_MESH",
      "meshtastic_bind contact=$contactId node=${binding.nodeId} alias=${binding.nodeAlias.take(32)}",
    )
    return binding
  }

  suspend fun unbindContact(contactId: Long): Boolean {
    val ok = bindings.remove(contactId)
    if (ok) mirrorContactBinding(null, contactId)
    return ok
  }

  fun attachToEngine(engine: PopopxMeshEngine) {
    engine.setCrossCarrierListener(object : PopopxCrossCarrierEngineListener {
      override suspend fun onCrossCarrier(
        senderMeshPublicKeyHex: String,
        envelopeId: String,
        carrierText: String,
        hopCount: Int,
      ): Boolean = handleCrossCabinBleCarrier(senderMeshPublicKeyHex, carrierText)
    })
    engine.setAnnounceCapabilitiesProvider { crossAnnounceCapabilities() }
    attachedCrossEngine = engine
  }

  internal fun crossAnnounceCapabilities(): Set<String> {
    if (!settings.crossBridgeEnabled()) return emptySet()
    val status = radio.status.value
    if (status.state != MeshtasticRadioState.CONNECTED) return emptySet()
    if (router.state.value.onlineStable) return emptySet()
    val battery = status.batteryPercent
    if (battery != null && battery < CrossTransportLimits.BATTERY_PAUSE_PERCENT) return emptySet()
    if (!runCatching { cabinBleAvailableProvider() }.getOrDefault(false)) return emptySet()
    return setOf(CrossTransportLimits.LORA_BRIDGE_AVAILABLE)
  }

  private fun attachCrossTransportEngineIfNeeded() {
    val engine = try {
      PopopxMeshKillSwitch.shared.engine()
    } catch (_: Throwable) {
      null
    } ?: return
    if (attachedCrossEngine === engine) return
    attachToEngine(engine)
  }

  internal suspend fun prepareCrossUplink(
    contactId: Long,
    text: String,
    messageId: String = PopopxDirectMeshChat.newMessageId(),
  ): PopopxCrossUplink? {
    val plainBytes = text.encodeToByteArray()
    if (plainBytes.isEmpty() || plainBytes.size > CrossTransportLimits.MAX_BRIDGE_TEXT_UTF8_BYTES) return null
    if (router.state.value.onlineStable) return null
    val binding = bindings.forContact(contactId) ?: return null
    val peerKey = MeshtasticBytes.hexToBytesOrNull(binding.publicKeyHex) ?: return null
    val identity = identity() ?: return null
    val bridgeKey = normalizeMeshPublicKeyHex(nearbyBridgeMeshKeyHex) ?: resolveNearbyBridgeKey() ?: return null
    val uuid = MeshtasticBytes.uuid16FromMessageId(messageId)
    val tag = CrossTransportAddressing.aEphemeralTagForPublicKey(identity.publicKey)
    val route = CrossTransportAddressing.targetRouteHash(peerKey)
    val raw = CrossTransportEnvelopeCodec.sealText(
      direction = CrossTransportDirection.UPLINK,
      identity = identity,
      peerPublicKey = peerKey,
      msgUuid = uuid,
      aEphemeralTag = tag,
      targetSmpRouteHash = route,
      text = text,
      hopTtl = CrossTransportLimits.HOP_TTL_DEFAULT,
    ) ?: return null
    val carrier = PopopxMeshtasticWire.encodeCrossCarrier(raw)
    return PopopxCrossUplink(
      messageId = messageId,
      msgUuid = uuid,
      aEphemeralTag = tag,
      targetRouteHash = route,
      rawEnvelope = raw,
      carrierText = carrier,
      targetBridgeMeshKeyHex = bridgeKey,
    )
  }

  internal suspend fun originateCrossUplink(
    contactId: Long,
    text: String,
    messageId: String = PopopxDirectMeshChat.newMessageId(),
  ): PopopxCrossUplink? {
    val prepared = prepareCrossUplink(contactId, text, messageId) ?: return null
    return if (transmitCrossUplink(prepared)) prepared else null
  }

  private suspend fun transmitCrossUplink(prepared: PopopxCrossUplink): Boolean {
    val sent = try {
      crossCarrierSender(prepared.targetBridgeMeshKeyHex, prepared.carrierText)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "meshtastic_cross_send_failed reason=${e::class.simpleName}")
      false
    }
    if (sent) {
      crossReceipts.mark(
        msgUuid = prepared.msgUuid,
        messageId = prepared.messageId,
        stage = CrossTransportReceiptStage.BLE_FORWARDED,
      )
      Log.i(
        "POPOPX_MESH",
        "meshtastic_cross_send_sent message=${prepared.messageId} bridge=${prepared.targetBridgeMeshKeyHex.take(8)} " +
          "tag=${prepared.aEphemeralTagHex} bytes=${prepared.rawEnvelope.size}",
      )
    } else {
      Log.i(
        "POPOPX_MESH",
        "meshtastic_cross_send_queued message=${prepared.messageId} bridge=${prepared.targetBridgeMeshKeyHex.take(8)}",
      )
    }
    publishCrossTransportState()
    return sent
  }

  suspend fun sendCrossTransportText(
    chat: Chat,
    cInfo: ChatInfo.Direct,
    text: String,
  ): ChatItem? {
    val contactId = cInfo.contact.contactId
    val messageId = PopopxDirectMeshChat.newMessageId()
    val prepared = prepareCrossUplink(contactId, text, messageId) ?: return null
    val timestamp = nowMillis()
    val item = PopopxOfflineMessaging.presentQueued(
      chat = chat,
      chatInfo = cInfo,
      text = text,
      messageId = messageId,
      timestampMillis = timestamp,
      pendingSmp = true,
      store = offlineQueue,
    )
    if (!transmitCrossUplink(prepared)) {
      router.recordPendingMessage(messageId, TransportChannel.CABIN_BLE, timestamp)
      return item
    }
    PopopxOfflineMessaging.markBleSent(
      messageId = messageId,
      viaBridge = true,
      nowMs = timestamp,
      store = offlineQueue,
    )
    return item
  }

  internal suspend fun handleCrossCabinBleCarrier(
    senderMeshPublicKeyHex: String,
    carrierText: String,
  ): Boolean {
    val raw = PopopxMeshtasticWire.decodeCrossCarrier(carrierText) ?: return false
    val envelope = CrossTransportEnvelopeCodec.decode(raw) ?: return false
    val now = nowMillis()
    refreshCrossTransportState(now)
    val identity = identity()
    val localRoute = identity?.let { CrossTransportAddressing.targetRouteHashHex(it.publicKey) }
    return when (envelope.direction) {
      CrossTransportDirection.DOWNLINK,
      CrossTransportDirection.HOP_ACK,
      -> handleCrossReceiverCarrier(envelope, senderMeshPublicKeyHex, now)
      CrossTransportDirection.DELIVERED_ACK -> {
        if (localRoute != null && envelope.targetSmpRouteHashHex == localRoute) {
          handleCrossReceiverDeliveredAck(envelope, now)
        } else {
          handleCrossBridgeCabinUplink(envelope, raw, senderMeshPublicKeyHex, now)
        }
      }
      else -> handleCrossBridgeCabinUplink(envelope, raw, senderMeshPublicKeyHex, now)
    }
  }

  private suspend fun handleCrossReceiverCarrier(
    envelope: CrossTransportEnvelope,
    senderMeshPublicKeyHex: String,
    now: Long,
  ): Boolean {
    if (envelope.direction == CrossTransportDirection.HOP_ACK) {
      val changed = crossReceipts.mark(envelope.msgUuid, messageId = null, stage = CrossTransportReceiptStage.LORA_RELAYED)
      Log.i(
        "POPOPX_MESH",
        "meshtastic_cross_receipt path=hop_ack stage=lora_relayed uuid=${envelope.msgUuidHex.take(16)} " +
          "changed=${if (changed) 1 else 0}",
      )
      publishCrossTransportState()
      return true
    }
    if (envelope.direction != CrossTransportDirection.DOWNLINK) return false
    val identity = identity() ?: return false
    val localRoute = CrossTransportAddressing.targetRouteHashHex(identity.publicKey)
    val localTag = MeshtasticBytes.bytesToHex(CrossTransportAddressing.aEphemeralTagForPublicKey(identity.publicKey))
    if (envelope.targetSmpRouteHashHex != localRoute || envelope.aEphemeralTagHex != localTag) {
      Log.i(
        "POPOPX_MESH",
        "meshtastic_cross_rx_ignore reason=route_mismatch direction=downlink uuid=${envelope.msgUuidHex.take(16)}",
      )
      return false
    }
    val matched = findBindingForEnvelope(identity, envelope) ?: return false
    val (binding, text) = matched
    val delivered = deliverCrossText(binding, envelope, text, "downlink")
    if (!delivered) return false
    val peerKey = MeshtasticBytes.hexToBytesOrNull(binding.publicKeyHex)
    val ackRaw = peerKey?.let { buildCrossDeliveredAck(envelope, it) }
    if (ackRaw != null) {
      val targetBridge = normalizeMeshPublicKeyHex(senderMeshPublicKeyHex) ?: nearbyBridgeMeshKeyHex
      if (targetBridge != null) {
        val sent = sendCrossBleCarrier(targetBridge, ackRaw, "downlink_ack", envelope.msgUuidHex)
        Log.i(
          "POPOPX_MESH",
          "meshtastic_cross_rx_ack path=downlink message=${MeshtasticBytes.uuidStringFromBytes16(envelope.msgUuid) ?: envelope.msgUuidHex} " +
            "sent=${if (sent) 1 else 0}",
        )
      }
    }
    return true
  }

  private suspend fun handleCrossReceiverDeliveredAck(
    envelope: CrossTransportEnvelope,
    now: Long,
  ): Boolean {
    val messageId = MeshtasticBytes.uuidStringFromBytes16(envelope.msgUuid) ?: envelope.msgUuidHex
    val changed = crossReceipts.mark(
      msgUuid = envelope.msgUuid,
      messageId = messageId,
      stage = CrossTransportReceiptStage.PUBLIC_DELIVERED,
    )
    val entry = offlineQueue.entry(messageId)
    if (entry != null) {
      try {
        PopopxOfflineMessaging.markDelivered(
          contactId = entry.contactId,
          messageId = entry.messageId,
          nowMs = now,
          store = offlineQueue,
        )
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "meshtastic_cross_ack_offline_failed reason=${e::class.simpleName}")
      }
    }
    Log.i(
      "POPOPX_MESH",
      "meshtastic_cross_receipt path=delivered_ack stage=public_delivered message=$messageId " +
        "changed=${if (changed) 1 else 0}",
    )
    publishCrossTransportState()
    return true
  }

  private suspend fun handleCrossBridgeCabinUplink(
    envelope: CrossTransportEnvelope,
    raw: ByteArray,
    senderMeshPublicKeyHex: String,
    now: Long,
  ): Boolean {
    val decision = crossBridge.processCabinBleUplink(
      rawEnvelope = raw,
      fromCabinBleIdentity = senderMeshPublicKeyHex,
      whitelist = currentCrossWhitelist(),
      nowMs = now,
    )
    val result = when (decision) {
      is BleToLoRaDecision.ForwardedUplink -> sendCrossRadioPacket(
        decision.targetGatewayNodeId,
        decision.rawEnvelope,
        "cabin_uplink",
        envelope.msgUuidHex,
      )
      is BleToLoRaDecision.ForwardedBeacon -> sendCrossRadioPacket(
        decision.targetGatewayNodeId,
        decision.rawEnvelope,
        "cabin_beacon",
        envelope.msgUuidHex,
      )
      is BleToLoRaDecision.ForwardedDeliveredAck -> sendCrossRadioPacket(
        decision.targetGatewayNodeId,
        decision.rawEnvelope,
        "cabin_delivered_ack",
        envelope.msgUuidHex,
      )
      is BleToLoRaDecision.Rejected -> {
        logCrossBridgeReject("cabin_uplink", decision.reason)
        false
      }
      else -> false
    }
    publishCrossTransportState()
    return result
  }

  private suspend fun handleCrossBridgeLoraPacket(
    packet: MeshtasticIncomingPacket,
    envelope: CrossTransportEnvelope,
    raw: ByteArray,
    now: Long,
  ): Boolean {
    val decision = crossBridge.processLoraDownlink(
      rawEnvelope = raw,
      fromNodeId = packet.fromNodeId,
      whitelist = currentCrossWhitelist(),
      nowMs = now,
    )
    val result = when (decision) {
      is BleToLoRaDecision.DeliveredDownlink -> sendCrossBleCarrier(
        decision.aCabinBleIdentity,
        decision.rawEnvelope,
        "lora_downlink",
        envelope.msgUuidHex,
      )
      is BleToLoRaDecision.ReturnedRelayAck -> sendCrossBleCarrier(
        decision.aCabinBleIdentity,
        decision.rawEnvelope,
        "lora_relay_ack",
        envelope.msgUuidHex,
      )
      is BleToLoRaDecision.Rejected -> {
        logCrossBridgeReject("lora_downlink", decision.reason)
        false
      }
      else -> false
    }
    publishCrossTransportState()
    return result
  }

  private suspend fun handleCrossGatewayLoraPacket(
    packet: MeshtasticIncomingPacket,
    envelope: CrossTransportEnvelope,
    raw: ByteArray,
    now: Long,
  ): Boolean {
    val decision = smpGateway.processLoraUplink(
      rawEnvelope = raw,
      fromNodeId = packet.fromNodeId,
      whitelist = currentCrossWhitelist(),
      nowMs = now,
    )
    val result = when (decision) {
      is SmpGatewayDecision.ForwardUplinkToSmp -> {
        val contactId = contactIdForCrossRouteHash(decision.targetRouteHashHex)
        if (contactId == null) {
          logCrossGatewayReject("lora_uplink", CrossTransportRejectReason.UNAUTHORIZED_TARGET)
          false
        } else {
          val sent = sendCrossSmpEnvelope(contactId, decision.rawEnvelope, "lora_uplink", envelope.msgUuidHex)
          if (sent) {
            val hopAck = decision.hopAckRawEnvelope
            if (hopAck != null) {
              sendCrossRadioPacket(
                decision.sourceGatewayNodeId,
                hopAck,
                "hop_ack",
                envelope.msgUuidHex,
              )
            }
          }
          Log.i(
            "POPOPX_MESH",
            "meshtastic_cross_gateway path=lora_uplink contact=$contactId sent=${if (sent) 1 else 0} " +
              "tag=${decision.aEphemeralTagHex} uuid=${envelope.msgUuidHex.take(16)}",
          )
          sent
        }
      }
      is SmpGatewayDecision.RegisteredBeacon -> {
        Log.i(
          "POPOPX_MESH",
          "meshtastic_cross_gateway path=beacon node=${packet.fromNodeId} tag=${decision.aEphemeralTagHex} " +
            "route=${decision.returnRouteHashHex.take(16)} uuid=${envelope.msgUuidHex.take(16)}",
        )
        true
      }
      is SmpGatewayDecision.ForwardDeliveredAckToSmp -> {
        val contactId = contactIdForCrossRouteHash(decision.targetRouteHashHex)
        if (contactId == null) {
          logCrossGatewayReject("lora_delivered_ack", CrossTransportRejectReason.UNAUTHORIZED_TARGET)
          false
        } else {
          val sent = sendCrossSmpEnvelope(contactId, decision.rawEnvelope, "lora_delivered_ack", envelope.msgUuidHex)
          Log.i(
            "POPOPX_MESH",
            "meshtastic_cross_gateway path=lora_delivered_ack contact=$contactId sent=${if (sent) 1 else 0} " +
              "uuid=${envelope.msgUuidHex.take(16)}",
          )
          sent
        }
      }
      is SmpGatewayDecision.Rejected -> {
        logCrossGatewayReject("lora_uplink", decision.reason)
        false
      }
      is SmpGatewayDecision.ForwardDownlinkToLora -> false
    }
    publishCrossTransportState()
    return result
  }

  private suspend fun handleCrossGatewaySmpDownlink(
    contactId: Long,
    envelope: CrossTransportEnvelope,
    raw: ByteArray,
    now: Long,
  ): Boolean {
    val decision = smpGateway.processSmpDownlink(
      rawEnvelope = raw,
      whitelist = currentCrossWhitelist(),
      nowMs = now,
      packetContactId = contactId,
    )
    val result = when (decision) {
      is SmpGatewayDecision.ForwardDownlinkToLora -> {
        val sent = sendCrossRadioPacket(
          decision.targetGatewayNodeId,
          decision.rawEnvelope,
          if (envelope.direction == CrossTransportDirection.DOWNLINK) "smp_downlink" else "smp_delivered_ack",
          envelope.msgUuidHex,
        )
        Log.i(
          "POPOPX_MESH",
          "meshtastic_cross_gateway path=smp_downlink target=${decision.targetGatewayNodeId} " +
            "sent=${if (sent) 1 else 0} uuid=${envelope.msgUuidHex.take(16)}",
        )
        sent
      }
      is SmpGatewayDecision.Rejected -> {
        logCrossGatewayReject("smp_downlink", decision.reason)
        false
      }
      else -> false
    }
    publishCrossTransportState()
    return result
  }

  private suspend fun handleCrossSmpRecipientUplink(
    senderContactId: Long,
    envelope: CrossTransportEnvelope,
    now: Long,
  ): Boolean {
    val identity = identity() ?: return false
    val localRoute = CrossTransportAddressing.targetRouteHashHex(identity.publicKey)
    if (envelope.targetSmpRouteHashHex != localRoute) {
      Log.i(
        "POPOPX_MESH",
        "meshtastic_cross_rx_ignore reason=route_mismatch direction=uplink uuid=${envelope.msgUuidHex.take(16)}",
      )
      return false
    }
    val matched = findBindingForEnvelope(identity, envelope) ?: return false
    val (binding, text) = matched
    val delivered = deliverCrossText(binding, envelope, text, "smp_uplink")
    if (!delivered) return false
    val peerKey = MeshtasticBytes.hexToBytesOrNull(binding.publicKeyHex) ?: return true
    val ackRaw = buildCrossDeliveredAck(envelope, peerKey) ?: return true
    val sent = sendCrossSmpEnvelope(senderContactId, ackRaw, "smp_uplink_ack", envelope.msgUuidHex)
    Log.i(
      "POPOPX_MESH",
      "meshtastic_cross_smp_ack path=uplink sender=$senderContactId sent=${if (sent) 1 else 0} " +
        "uuid=${envelope.msgUuidHex.take(16)}",
    )
    return true
  }

  private fun findBindingForEnvelope(
    identity: MeshtasticLocalIdentity,
    envelope: CrossTransportEnvelope,
  ): Pair<PopopxMeshtasticBinding, String>? {
    if (!envelope.direction.isData) return null
    for (binding in bindings.all()) {
      val peerKey = MeshtasticBytes.hexToBytesOrNull(binding.publicKeyHex) ?: continue
      val text = CrossTransportEnvelopeCodec.openText(identity, peerKey, envelope) ?: continue
      return binding to text
    }
    Log.i(
      "POPOPX_MESH",
      "meshtastic_cross_rx_reject reason=decrypt_failed direction=${envelope.direction} " +
        "uuid=${envelope.msgUuidHex.take(16)}",
    )
    return null
  }

  private suspend fun deliverCrossText(
    binding: PopopxMeshtasticBinding,
    envelope: CrossTransportEnvelope,
    text: String,
    path: String,
  ): Boolean {
    val messageId = MeshtasticBytes.uuidStringFromBytes16(envelope.msgUuid) ?: return false
    if (!dedup.claim(messageId)) {
      Log.i(
        "POPOPX_MESH",
        "meshtastic_cross_rx_dedup path=$path message=$messageId contact=${binding.contactId}",
      )
      return false
    }
    val item = PopopxDirectMeshChat.receivedItem(
      text = text,
      messageId = messageId,
      timestampMillis = nowMillis(),
    )
    val delivered = try {
      deliverDirect(binding.contactId, item)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "meshtastic_cross_rx_deliver_error contact=${binding.contactId} reason=${e::class.simpleName}",
      )
      false
    }
    if (!delivered) {
      dedup.release(messageId)
      Log.i("POPOPX_MESH", "meshtastic_cross_rx_deliver_failed path=$path message=$messageId")
      return false
    }
    Log.i(
      "POPOPX_MESH",
      "meshtastic_cross_rx path=$path message=$messageId contact=${binding.contactId} " +
        "bytes=${text.encodeToByteArray().size}",
    )
    return true
  }

  private fun buildCrossDeliveredAck(
    original: CrossTransportEnvelope,
    peerPublicKey: ByteArray,
  ): ByteArray? = CrossTransportEnvelopeCodec.encodeControl(
    direction = CrossTransportDirection.DELIVERED_ACK,
    msgUuid = original.msgUuid,
    aEphemeralTag = original.aEphemeralTag,
    targetSmpRouteHash = CrossTransportAddressing.targetRouteHash(peerPublicKey),
    hopTtl = CrossTransportLimits.HOP_TTL_DEFAULT,
  )

  private suspend fun sendCrossBleCarrier(
    targetMeshPublicKeyHex: String,
    rawEnvelope: ByteArray,
    path: String,
    uuidHex: String,
  ): Boolean {
    val target = normalizeMeshPublicKeyHex(targetMeshPublicKeyHex) ?: return false
    val carrier = PopopxMeshtasticWire.encodeCrossCarrier(rawEnvelope)
    val sent = try {
      crossCarrierSender(target, carrier)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "meshtastic_cross_ble_failed path=$path reason=${e::class.simpleName}")
      false
    }
    Log.i(
      "POPOPX_MESH",
      "meshtastic_cross_ble_tx path=$path target=${target.take(8)} uuid=${uuidHex.take(16)} " +
        "bytes=${rawEnvelope.size} sent=${if (sent) 1 else 0}",
    )
    return sent
  }

  private suspend fun sendCrossRadioPacket(
    targetNodeId: Long,
    rawEnvelope: ByteArray,
    path: String,
    uuidHex: String,
  ): Boolean {
    val packetId = try {
      radio.sendRawDataPacket(
        targetNodeId = targetNodeId,
        payload = rawEnvelope,
        wantAck = true,
        channel = 0,
        hopLimit = CrossTransportLimits.HOP_TTL_DEFAULT,
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "meshtastic_cross_radio_failed path=$path reason=${e::class.simpleName}")
      null
    }
    if (packetId == null) {
      Log.w(
        "POPOPX_MESH",
        "meshtastic_cross_radio_tx path=$path target=$targetNodeId uuid=${uuidHex.take(16)} sent=0",
      )
      return false
    }
    Log.i(
      "POPOPX_MESH",
      "meshtastic_cross_radio_tx path=$path target=$targetNodeId uuid=${uuidHex.take(16)} " +
        "bytes=${rawEnvelope.size} packet=$packetId",
    )
    return true
  }

  private suspend fun sendCrossSmpEnvelope(
    contactId: Long,
    rawEnvelope: ByteArray,
    path: String,
    uuidHex: String,
  ): Boolean {
    val sent = try {
      smpCrossBridgeSender(contactId, rawEnvelope)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "meshtastic_cross_smp_failed path=$path reason=${e::class.simpleName}")
      false
    }
    Log.i(
      "POPOPX_MESH",
      "meshtastic_cross_smp_tx path=$path contact=$contactId uuid=${uuidHex.take(16)} " +
        "bytes=${rawEnvelope.size} sent=${if (sent) 1 else 0}",
    )
    return sent
  }

  private suspend fun handleCrossSmpCarrier(contactId: Long, raw: ByteArray): Boolean {
    val envelope = CrossTransportEnvelopeCodec.decode(raw) ?: return false
    val now = nowMillis()
    refreshCrossTransportState(now)
    val identity = identity()
    val localRoute = identity?.let { CrossTransportAddressing.targetRouteHashHex(it.publicKey) }
    return when (envelope.direction) {
      CrossTransportDirection.UPLINK -> handleCrossSmpRecipientUplink(contactId, envelope, now)
      CrossTransportDirection.DOWNLINK -> handleCrossGatewaySmpDownlink(contactId, envelope, raw, now)
      CrossTransportDirection.DELIVERED_ACK -> {
        if (localRoute != null && envelope.targetSmpRouteHashHex == localRoute) {
          handleCrossReceiverDeliveredAck(envelope, now)
        } else {
          handleCrossGatewaySmpDownlink(contactId, envelope, raw, now)
        }
      }
      else -> false
    }
  }

  private suspend fun handleCrossLoraPacket(packet: MeshtasticIncomingPacket): Boolean {
    val raw = packet.payload
    val envelope = CrossTransportEnvelopeCodec.decode(raw) ?: return false
    val now = nowMillis()
    refreshCrossTransportState(now)
    return when (envelope.direction) {
      CrossTransportDirection.UPLINK,
      CrossTransportDirection.PRESENCE_BEACON,
      -> handleCrossGatewayLoraPacket(packet, envelope, raw, now)
      CrossTransportDirection.DOWNLINK,
      CrossTransportDirection.HOP_ACK,
      -> handleCrossBridgeLoraPacket(packet, envelope, raw, now)
      CrossTransportDirection.DELIVERED_ACK -> {
        val gateway = smpGateway.snapshot().enabled
        val bridge = crossBridge.snapshot().enabled
        when {
          gateway && !bridge -> handleCrossGatewayLoraPacket(packet, envelope, raw, now)
          bridge && !gateway -> handleCrossBridgeLoraPacket(packet, envelope, raw, now)
          gateway && bridge -> {
            val hasRoute = crossBridge.routeTable.lookupByTag(envelope.aEphemeralTagHex, now) != null
            if (hasRoute) {
              handleCrossBridgeLoraPacket(packet, envelope, raw, now)
            } else {
              handleCrossGatewayLoraPacket(packet, envelope, raw, now)
            }
          }
          else -> false
        }
      }
    }
  }

  private fun currentCrossWhitelist(): CrossTransportWhitelist {
    crossWhitelistProvider?.let { return it() }
    val all = bindings.all()
    val cabinKeys = try {
      PopopxMeshContactLinkStore(PopopxMeshSecretStore()).all()
        .mapNotNull { normalizeMeshPublicKeyHex(it.meshPublicKeyHex) }
        .toSet()
    } catch (_: Throwable) {
      emptySet()
    }
    val gatewayIds = LinkedHashSet<Long>()
    all.forEach { gatewayIds.add(it.nodeId) }
    crossBoundGatewayNodeId?.let { gatewayIds.add(it) }
    return CrossTransportWhitelist(
      allowedCabinBleIdentities = cabinKeys,
      allowedGatewayNodeIds = gatewayIds,
      allowedSmpContactIds = all.map { it.contactId }.toSet(),
    )
  }

  private fun contactIdForCrossRouteHash(routeHashHex: String): Long? {
    val target = routeHashHex.trim().lowercase()
    val whitelist = currentCrossWhitelist()
    for (binding in bindings.all()) {
      val key = MeshtasticBytes.hexToBytesOrNull(binding.publicKeyHex) ?: continue
      if (CrossTransportAddressing.targetRouteHashHex(key) != target) continue
      if (!whitelist.allowsSmpContact(binding.contactId)) continue
      return binding.contactId
    }
    return null
  }

  private fun normalizeMeshPublicKeyHex(raw: String?): String? {
    val clean = raw?.trim()?.lowercase() ?: return null
    if (clean.length != 64) return null
    if (!clean.all { it in '0'..'9' || it in 'a'..'f' }) return null
    return clean
  }

  private suspend fun resolveNearbyBridgeKey(): String? {
    val raw = try {
      nearbyBridgePeerProvider()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "meshtastic_cross_nearby_failed reason=${e::class.simpleName}")
      null
    }
    val key = normalizeMeshPublicKeyHex(raw)
    nearbyBridgeMeshKeyHex = key
    publishCrossTransportState()
    return key
  }

  private fun publishCrossTransportState() {
    val nearby = normalizeMeshPublicKeyHex(nearbyBridgeMeshKeyHex)
    val offlineBridge = !router.state.value.onlineStable && nearby != null
    _crossTransportState.value = PopopxCrossTransportState(
      bridgeEnabled = settings.crossBridgeEnabled(),
      bleBridge = crossBridge.snapshot(),
      smpGateway = smpGateway.snapshot(),
      nearbyBridgeAvailable = offlineBridge,
      nearbyBridgeMeshKeyHex = nearby,
      directOfflineBridgeActive = offlineBridge,
      byteLimit = if (offlineBridge) {
        CrossTransportLimits.MAX_BRIDGE_TEXT_UTF8_BYTES
      } else {
        MeshtasticLimits.MAX_TEXT_UTF8_BYTES
      },
      lastPresenceBeaconAtMs = presenceBeaconScheduler.lastSentAtMs() ?: 0L,
    )
  }

  private suspend fun refreshCrossTransportState(now: Long) {
    if (!router.state.value.onlineStable) {
      val raw = try {
        nearbyBridgePeerProvider()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "meshtastic_cross_nearby_failed reason=${e::class.simpleName}")
        null
      }
      nearbyBridgeMeshKeyHex = normalizeMeshPublicKeyHex(raw)
    } else {
      nearbyBridgeMeshKeyHex = null
    }
    refreshBridgeState()
  }

  private suspend fun tickCrossTransport(now: Long) {
    pollCrossSmpDownlink(now)
    maybeSendCrossPresenceBeacon(now)
  }

  private suspend fun pollCrossSmpDownlink(now: Long) {
    if (!smpGateway.snapshot().active) return
    val decisions = try {
      smpGateway.pollSmpDownlink(crossSmpDownlinkSource, currentCrossWhitelist(), now)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "meshtastic_cross_smp_poll_failed reason=${e::class.simpleName}")
      emptyList()
    }
    for (decision in decisions) {
      when (decision) {
        is SmpGatewayDecision.ForwardDownlinkToLora -> {
          val sent = sendCrossRadioPacket(
            decision.targetGatewayNodeId,
            decision.rawEnvelope,
            if (decision.envelope.direction == CrossTransportDirection.DOWNLINK) "smp_poll_downlink" else "smp_poll_ack",
            decision.envelope.msgUuidHex,
          )
          Log.i(
            "POPOPX_MESH",
            "meshtastic_cross_smp_poll target=${decision.targetGatewayNodeId} " +
              "uuid=${decision.envelope.msgUuidHex.take(16)} sent=${if (sent) 1 else 0}",
          )
        }
        is SmpGatewayDecision.Rejected -> logCrossGatewayReject("smp_poll", decision.reason)
        else -> Unit
      }
    }
  }

  private suspend fun maybeSendCrossPresenceBeacon(now: Long) {
    if (router.state.value.onlineStable) return
    val nearby = normalizeMeshPublicKeyHex(nearbyBridgeMeshKeyHex) ?: resolveNearbyBridgeKey() ?: return
    if (!presenceBeaconScheduler.canSend(now)) return
    val identity = identity() ?: return
    if (bindings.all().isEmpty()) return
    val messageId = PopopxDirectMeshChat.newMessageId()
    val uuid = MeshtasticBytes.uuid16FromMessageId(messageId)
    val tag = CrossTransportAddressing.aEphemeralTagForPublicKey(identity.publicKey)
    val route = CrossTransportAddressing.targetRouteHash(identity.publicKey)
    val raw = CrossTransportEnvelopeCodec.encodePresenceBeacon(
      msgUuid = uuid,
      aEphemeralTag = tag,
      targetSmpRouteHash = route,
      hopTtl = CrossTransportLimits.HOP_TTL_DEFAULT,
    ) ?: return
    val sent = try {
      crossCarrierSender(nearby, PopopxMeshtasticWire.encodeCrossCarrier(raw))
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "meshtastic_cross_beacon_failed reason=${e::class.simpleName}")
      false
    }
    if (!sent) return
    presenceBeaconScheduler.markSent(now)
    publishCrossTransportState()
    Log.i(
      "POPOPX_MESH",
      "meshtastic_cross_beacon message=$messageId bridge=${nearby.take(8)} " +
        "tag=${MeshtasticBytes.bytesToHex(tag)} route=${MeshtasticBytes.bytesToHex(route).take(16)} bytes=${raw.size}",
    )
  }

  private fun logCrossBridgeReject(direction: String, reason: CrossTransportRejectReason) {
    Log.i(
      "POPOPX_MESH",
      "meshtastic_cross_bridge_reject direction=$direction reason=$reason " +
        "rejected=${crossBridge.snapshot().rejectedCount}",
    )
  }

  private fun logCrossGatewayReject(direction: String, reason: CrossTransportRejectReason) {
    Log.i(
      "POPOPX_MESH",
      "meshtastic_cross_gateway_reject direction=$direction reason=$reason " +
        "rejected=${smpGateway.snapshot().rejectedCount}",
    )
  }

  suspend fun sendDirectText(
    chat: Chat,
    cInfo: ChatInfo.Direct,
    text: String,
  ): ChatItem? {
    val plainBytes = text.encodeToByteArray()
    if (plainBytes.isEmpty() || plainBytes.size > MeshtasticLimits.MAX_TEXT_UTF8_BYTES) return null
    val contactId = cInfo.contact.contactId
    val binding = bindings.forContact(contactId) ?: return null
    val peerKey = MeshtasticBytes.hexToBytesOrNull(binding.publicKeyHex) ?: return null
    val status = radio.status.value
    if (status.state != MeshtasticRadioState.CONNECTED || status.myNodeId <= 0L) return null
    val identity = identity() ?: return null
    val messageId = PopopxDirectMeshChat.newMessageId()
    val uuid16 = MeshtasticBytes.uuid16FromMessageId(messageId)
    val envelope = MeshtasticDirectMessageCodec.encode(
      identity = identity,
      peerPublicKey = peerKey,
      msgUuid = uuid16,
      sourceNodeId = status.myNodeId,
      targetNodeId = binding.nodeId,
      text = text,
    ) ?: return null
    val timestamp = nowMillis()
    val item = PopopxOfflineMessaging.presentQueued(
      chat = chat,
      chatInfo = cInfo,
      text = text,
      messageId = messageId,
      timestampMillis = timestamp,
      pendingSmp = true,
      store = offlineQueue,
    )
    val packetId = radio.sendRawDataPacket(
      targetNodeId = binding.nodeId,
      payload = envelope,
      wantAck = true,
      channel = 0,
      hopLimit = 3,
    )
    if (packetId == null) {
      router.recordPendingMessage(messageId, TransportChannel.MESHTASTIC, timestamp)
      if (router.state.value.onlineStable) {
        launchMessagingFlush(contactId, "meshtastic_send_queue_full")
      }
      Log.i(
        "POPOPX_MESH",
        "meshtastic_send_queued message=$messageId contact=$contactId node=${binding.nodeId} bytes=${envelope.size}",
      )
      return item
    }
    synchronized(pendingOutboundLock) {
      pendingOutbound[packetId] = PendingOutbound(messageId, contactId, binding.nodeId)
    }
    PopopxOfflineMessaging.markBleSent(
      messageId = messageId,
      viaBridge = false,
      nowMs = timestamp,
      store = offlineQueue,
    )
    Log.i(
      "POPOPX_MESH",
      "meshtastic_send_sent message=$messageId contact=$contactId node=${binding.nodeId} " +
        "packet=$packetId bytes=${envelope.size}",
    )
    return item
  }

  internal suspend fun handleIncomingPacket(packet: MeshtasticIncomingPacket): Boolean {
    val payload = packet.payload
    if (payload.isEmpty()) return false
    val myNodeId = radio.status.value.myNodeId
    if (myNodeId != 0L && packet.toNodeId != 0L && packet.toNodeId != myNodeId &&
      packet.toNodeId != CrossTransportBridgeLimits.BROADCAST_NODE_ID
    ) {
      Log.i("POPOPX_MESH", "meshtastic_rx_ignore reason=not_for_me from=${packet.fromNodeId} to=${packet.toNodeId}")
      return false
    }
    if (CrossTransportEnvelopeCodec.isCrossTransportPayload(payload)) {
      return handleCrossLoraPacket(packet)
    }
    val first = payload[0].toInt() and 0xFF
    return when {
      first == MeshtasticDirectMessageCodec.MAGIC -> handleDirectPacket(packet)
      (first and 0xFE) == BridgeEnvelopeCodec.BRIDGE_MAGIC_BASE -> {
        val envelope = BridgeEnvelopeCodec.decode(payload)
        if (envelope == null) {
          Log.i("POPOPX_MESH", "meshtastic_rx_ignore reason=invalid_bridge_envelope from=${packet.fromNodeId}")
          false
        } else {
          when (envelope.direction) {
            BridgeDirection.UPLINK_TO_SMP -> handleBridgeUplinkPacket(packet)
            BridgeDirection.DOWNLINK_TO_LORA -> handleBridgeDownlinkDelivery(packet, envelope)
          }
        }
      }
      first == 0x70 -> handleBridgeAckPacket(payload)
      else -> {
        Log.i("POPOPX_MESH", "meshtastic_rx_ignore reason=unencrypted_or_unknown from=${packet.fromNodeId}")
        false
      }
    }
  }

  suspend fun handleInboundSmpCarrier(contactId: Long, carrierText: String): Boolean {
    if (PopopxMeshtasticWire.isCrossCarrier(carrierText)) {
      val crossRaw = PopopxMeshtasticWire.decodeCrossCarrier(carrierText) ?: return false
      return handleCrossSmpCarrier(contactId, crossRaw)
    }
    val raw = PopopxMeshtasticWire.decodeBridgeCarrier(carrierText) ?: return false
    val envelope = BridgeEnvelopeCodec.decode(raw) ?: return false
    return when (envelope.direction) {
      BridgeDirection.DOWNLINK_TO_LORA -> handleInboundSmpDownlink(contactId, raw)
      BridgeDirection.UPLINK_TO_SMP -> handleInboundSmpUplinkDelivery(envelope)
    }
  }

  private suspend fun handleInboundSmpDownlink(contactId: Long, raw: ByteArray): Boolean {
    refreshBridgeState()
    return when (val decision = bridge.processSmpDownlink(
      rawEnvelope = raw,
      whitelist = currentWhitelist(),
      nowMs = nowMillis(),
      packetContactId = contactId,
    )) {
      is BridgeDecision.AcceptedDownlink -> {
        val targetNodeId = (decision.envelope.target as? BridgeTargetRoute.LoraNode)?.nodeId ?: return false
        val packetId = radio.sendRawDataPacket(
          targetNodeId = targetNodeId,
          payload = raw,
          wantAck = true,
          channel = 0,
          hopLimit = 3,
        )
        Log.i(
          "POPOPX_MESH",
          "meshtastic_bridge_downlink contact=$contactId target=$targetNodeId " +
            "uuid=${decision.envelope.msgUuidHex.take(16)} sent=${if (packetId != null) 1 else 0}",
        )
        packetId != null
      }
      is BridgeDecision.Rejected -> {
        logBridgeReject("downlink", decision.reason)
        false
      }
      else -> false
    }
  }

  private suspend fun handleInboundSmpUplinkDelivery(envelope: BridgeEnvelope): Boolean {
    val route = envelope.target
    if (route !is BridgeTargetRoute.SmpContact && route !is BridgeTargetRoute.SmpGroup) {
      Log.i("POPOPX_MESH", "meshtastic_bridge_rx_ignore reason=target_route uuid=${envelope.msgUuidHex.take(16)}")
      return false
    }
    val binding = bindings.byNodeId(envelope.sourceNodeId) ?: run {
      Log.i("POPOPX_MESH", "meshtastic_bridge_rx_skip reason=unbound_source from=${envelope.sourceNodeId}")
      return false
    }
    val identity = identity() ?: return false
    val peerKey = MeshtasticBytes.hexToBytesOrNull(binding.publicKeyHex) ?: return false
    val text = BridgeEnvelopeCodec.openEnvelope(identity, peerKey, envelope) ?: run {
      Log.i("POPOPX_MESH", "meshtastic_bridge_rx_reject reason=decrypt_failed from=${envelope.sourceNodeId}")
      return false
    }
    return deliverBridgeText(binding, envelope, text, "smp_uplink")
  }

  private suspend fun handleBridgeDownlinkDelivery(
    packet: MeshtasticIncomingPacket,
    envelope: BridgeEnvelope,
  ): Boolean {
    val target = envelope.target as? BridgeTargetRoute.LoraNode ?: return false
    val myNodeId = radio.status.value.myNodeId
    if (myNodeId != 0L && target.nodeId != myNodeId) {
      Log.i("POPOPX_MESH", "meshtastic_bridge_rx_ignore reason=target_mismatch target=${target.nodeId}")
      return false
    }
    if (myNodeId != 0L && packet.toNodeId != 0L && packet.toNodeId != myNodeId) {
      Log.i("POPOPX_MESH", "meshtastic_bridge_rx_ignore reason=packet_not_for_me to=${packet.toNodeId}")
      return false
    }
    val binding = bindings.byNodeId(envelope.sourceNodeId) ?: run {
      Log.i("POPOPX_MESH", "meshtastic_bridge_rx_skip reason=unbound_source from=${envelope.sourceNodeId}")
      return false
    }
    val identity = identity() ?: return false
    val peerKey = MeshtasticBytes.hexToBytesOrNull(binding.publicKeyHex) ?: return false
    val text = BridgeEnvelopeCodec.openEnvelope(identity, peerKey, envelope) ?: run {
      Log.i("POPOPX_MESH", "meshtastic_bridge_rx_reject reason=decrypt_failed from=${envelope.sourceNodeId}")
      return false
    }
    return deliverBridgeText(binding, envelope, text, "lora_downlink")
  }

  private suspend fun deliverBridgeText(
    binding: PopopxMeshtasticBinding,
    envelope: BridgeEnvelope,
    text: String,
    path: String,
  ): Boolean {
    val messageId = MeshtasticBytes.uuidStringFromBytes16(envelope.msgUuid) ?: return false
    if (!dedup.claim(messageId)) {
      Log.i(
        "POPOPX_MESH",
        "meshtastic_bridge_rx_dedup path=$path message=$messageId contact=${binding.contactId}",
      )
      return false
    }
    val item = PopopxDirectMeshChat.receivedItem(
      text = text,
      messageId = messageId,
      timestampMillis = nowMillis(),
    )
    val delivered = try {
      deliverDirect(binding.contactId, item)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "meshtastic_bridge_rx_deliver_error contact=${binding.contactId} reason=${e::class.simpleName}",
      )
      false
    }
    if (!delivered) {
      dedup.release(messageId)
      Log.i("POPOPX_MESH", "meshtastic_bridge_rx_deliver_failed path=$path message=$messageId")
      return false
    }
    Log.i(
      "POPOPX_MESH",
      "meshtastic_bridge_rx path=$path message=$messageId contact=${binding.contactId} " +
        "from=${envelope.sourceNodeId} bytes=${text.encodeToByteArray().size}",
    )
    return true
  }

  private suspend fun handleDirectPacket(packet: MeshtasticIncomingPacket): Boolean {
    val binding = bindings.byNodeId(packet.fromNodeId)
    if (binding == null) {
      Log.i("POPOPX_MESH", "meshtastic_rx_direct_skip reason=unbound_node from=${packet.fromNodeId}")
      return false
    }
    val identity = identity() ?: return false
    val peerKey = MeshtasticBytes.hexToBytesOrNull(binding.publicKeyHex) ?: return false
    val decoded = MeshtasticDirectMessageCodec.decode(identity, peerKey, packet.payload)
    if (decoded == null) {
      Log.i("POPOPX_MESH", "meshtastic_rx_direct_reject reason=decrypt_failed from=${packet.fromNodeId}")
      return false
    }
    val myNodeId = radio.status.value.myNodeId
    if (myNodeId != 0L && decoded.targetNodeId != myNodeId) {
      Log.i("POPOPX_MESH", "meshtastic_rx_direct_skip reason=target_mismatch")
      return false
    }
    if (decoded.sourceNodeId != packet.fromNodeId) {
      Log.i("POPOPX_MESH", "meshtastic_rx_direct_reject reason=source_mismatch")
      return false
    }
    val messageId = MeshtasticBytes.uuidStringFromBytes16(decoded.msgUuid) ?: return false
    if (!dedup.claim(messageId)) {
      Log.i("POPOPX_MESH", "meshtastic_rx_direct_dedup message=$messageId contact=${binding.contactId}")
      return false
    }
    val timestamp = packet.rxTimeEpochSeconds?.takeIf { it > 0L }?.times(1000L) ?: nowMillis()
    val item = PopopxDirectMeshChat.receivedItem(
      text = decoded.plaintext,
      messageId = messageId,
      timestampMillis = timestamp,
    )
    val delivered = try {
      deliverDirect(binding.contactId, item)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "meshtastic_rx_deliver_error contact=${binding.contactId} reason=${e::class.simpleName}",
      )
      false
    }
    if (!delivered) {
      dedup.release(messageId)
      Log.i("POPOPX_MESH", "meshtastic_rx_deliver_failed contact=${binding.contactId} message=$messageId")
      return false
    }
    Log.i(
      "POPOPX_MESH",
      "meshtastic_rx_direct message=$messageId contact=${binding.contactId} " +
        "from=${packet.fromNodeId} bytes=${decoded.plaintext.encodeToByteArray().size}",
    )
    return true
  }

  private suspend fun handleBridgeUplinkPacket(packet: MeshtasticIncomingPacket): Boolean {
    refreshBridgeState()
    return when (val decision = bridge.processLoRaUplink(
      rawEnvelope = packet.payload,
      packetSourceNodeId = packet.fromNodeId,
      whitelist = currentWhitelist(),
      nowMs = nowMillis(),
    )) {
      is BridgeDecision.AcceptedUplink -> {
        val envelope = decision.envelope
        val route = envelope.target
        val targetId = when (route) {
          is BridgeTargetRoute.SmpContact -> route.contactId
          is BridgeTargetRoute.SmpGroup -> route.groupId
          is BridgeTargetRoute.LoraNode -> {
            bridge.onSmpNak(envelope.msgUuid, nowMillis())?.let { scheduleBridgeAck(it) }
            Log.i("POPOPX_MESH", "meshtastic_bridge_uplink_reject reason=target_route")
            return false
          }
        }
        val sent = try {
          if (route is BridgeTargetRoute.SmpGroup) {
            smpGroupBridgeSender(targetId, packet.payload)
          } else {
            smpBridgeSender(targetId, packet.payload)
          }
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          Log.w(
            "POPOPX_MESH",
            "meshtastic_bridge_uplink_smp_failed target=$targetId reason=${e::class.simpleName}",
          )
          false
        }
        val schedule = if (sent) {
          bridge.onSmpAck(envelope.msgUuid, nowMillis())
        } else {
          bridge.onSmpNak(envelope.msgUuid, nowMillis())
        }
        schedule?.let { scheduleBridgeAck(it) }
        Log.i(
          "POPOPX_MESH",
          "meshtastic_bridge_uplink source=${envelope.sourceNodeId} target=$targetId " +
            "route=${if (route is BridgeTargetRoute.SmpGroup) "group" else "contact"} " +
            "uuid=${envelope.msgUuidHex.take(16)} smp=${if (sent) 1 else 0} ack=${if (schedule != null) 1 else 0}",
        )
        sent
      }
      is BridgeDecision.Rejected -> {
        logBridgeReject("uplink", decision.reason)
        false
      }
      else -> false
    }
  }

  private fun handleBridgeAckPacket(payload: ByteArray): Boolean {
    val ack = MeshtasticBridgeAckCodec.decode(payload) ?: return false
    Log.i(
      "POPOPX_MESH",
      "meshtastic_bridge_ack uuid=${MeshtasticBytes.bytesToHex(ack.msgUuid).take(16)} status=${ack.status}",
    )
    return true
  }

  private fun scheduleBridgeAck(schedule: BridgeAckSchedule) {
    scope.launch {
      try {
        delay(schedule.delayMs)
        val packetId = radio.sendRawDataPacket(
          targetNodeId = schedule.targetNodeId,
          payload = schedule.ackBytes,
          wantAck = false,
          channel = 0,
          hopLimit = 3,
        )
        Log.i(
          "POPOPX_MESH",
          "meshtastic_bridge_ack_radio target=${schedule.targetNodeId} " +
            "uuid=${schedule.msgUuidHex.take(16)} delay=${schedule.delayMs} " +
            "status=${schedule.status} packet=${packetId ?: 0L}",
        )
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "meshtastic_bridge_ack_failed reason=${e::class.simpleName}")
      }
    }
  }

  private suspend fun handleAck(packetId: Long) {
    val pending = synchronized(pendingOutboundLock) { pendingOutbound.remove(packetId) } ?: return
    PopopxOfflineMessaging.markDelivered(
      contactId = pending.contactId,
      messageId = pending.messageId,
      nowMs = nowMillis(),
      store = offlineQueue,
    )
    Log.i(
      "POPOPX_MESH",
      "meshtastic_ack packet=$packetId contact=${pending.contactId} message=${pending.messageId}",
    )
  }

  private suspend fun handleNak(packetId: Long, errorCode: Int) {
    val pending = synchronized(pendingOutboundLock) { pendingOutbound.remove(packetId) } ?: return
    Log.i(
      "POPOPX_MESH",
      "meshtastic_nak packet=$packetId contact=${pending.contactId} " +
        "message=${pending.messageId} error=$errorCode",
    )
  }

  private fun onRadioStatus(status: MeshtasticRadioStatus) {
    val now = nowMillis()
    val connected = status.state == MeshtasticRadioState.CONNECTED
    val wasWaitingForGuide = router.state.value.meshtasticGuideRequired
    router.onMeshtasticConnection(connected, now)
    if (connected && wasWaitingForGuide) {
      router.selectManualChannel(TransportChannel.MESHTASTIC, now)
    }
    refreshBridgeState()
    Log.i(
      "POPOPX_MESH",
      "meshtastic_radio state=${status.state} address=${status.deviceAddress ?: ""} " +
        "my_node=${status.myNodeId} battery=${status.batteryPercent ?: -1} snr=${status.snrDb ?: 0f}",
    )
  }

  private fun currentWhitelist(): BridgeWhitelist {
    val all = bindings.all()
    return BridgeWhitelist(
      allowedSourceNodes = all.map { it.nodeId }.toSet(),
      allowedContactIds = all.map { it.contactId }.toSet(),
      allowedGroupIds = trustedGroupIdsProvider(),
      allowedLoraNodeIds = all.map { it.nodeId }.toSet(),
    )
  }

  private fun identity(): MeshtasticLocalIdentity? {
    cachedIdentity?.let { return it }
    synchronized(identityLock) {
      if (!identityLoaded) {
        cachedIdentity = identityStore.loadOrCreate()
        identityLoaded = true
      }
      return cachedIdentity
    }
  }

  private suspend fun mirrorContactBinding(binding: PopopxMeshtasticBinding?, contactId: Long? = binding?.contactId) {
    val id = contactId ?: return
    withContext(Dispatchers.Main) {
      val chat = chatModel.getContactChat(id) ?: return@withContext
      val cInfo = chat.chatInfo as? ChatInfo.Direct ?: return@withContext
      val updated = cInfo.contact.copy(
        meshtasticNodeId = binding?.nodeId?.toString(),
        meshtasticNodeAlias = binding?.nodeAlias,
        meshtasticPublicKey = binding?.publicKeyHex,
      )
      chatModel.chatsContext.updateContact(chat.remoteHostId, updated)
    }
  }

  private fun launchMessagingFlush(contactId: Long, reason: String) {
    scope.launch {
      try {
        messageRouter.flushQueuedForContact(contactId, reason)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "meshtastic_flush_failed contact=$contactId reason=${e::class.simpleName}")
      }
    }
  }

  private fun logBridgeReject(direction: String, reason: BridgeRejectReason) {
    Log.i(
      "POPOPX_MESH",
      "meshtastic_bridge_reject direction=$direction reason=$reason " +
        "rejected=${bridge.state.value.rejectedCount}",
    )
  }

  companion object {
    private const val TICK_MS: Long = 250L

    val shared: PopopxMeshtasticRuntime by lazy { PopopxMeshtasticRuntime() }

    private fun defaultCabinBleAvailable(): Boolean {
      val fuse = runCatching { PopopxMeshKillSwitch.shared }.getOrNull() ?: return false
      if (!fuse.isEnabled.value) return false
      if (fuse.phase.value != PopopxMeshFusePhase.ON) return false
      return fuse.engine()?.isRunning == true
    }

    private fun defaultCabinBleFailed(): Boolean {
      val fuse = runCatching { PopopxMeshKillSwitch.shared }.getOrNull() ?: return false
      if (!fuse.isEnabled.value) return false
      val engine = fuse.engine() ?: return false
      return fuse.phase.value == PopopxMeshFusePhase.ON && !engine.isRunning
    }

    private suspend fun defaultSmpBridgeSender(contactId: Long, envelopeBytes: ByteArray): Boolean =
      defaultSmpCarrierSender(contactId, PopopxMeshtasticWire.encodeBridgeCarrier(envelopeBytes))

    private suspend fun defaultSmpCrossBridgeSender(contactId: Long, envelopeBytes: ByteArray): Boolean =
      defaultSmpCarrierSender(contactId, PopopxMeshtasticWire.encodeCrossCarrier(envelopeBytes))

    private suspend fun defaultSmpCarrierSender(contactId: Long, carrier: String): Boolean {
      val chat = withContext(Dispatchers.Main) { chatModel.getContactChat(contactId) } ?: return false
      val cInfo = chat.chatInfo as? ChatInfo.Direct ?: return false
      val outcome = try {
        chatModel.controller.apiSendMessagesQuiet(
          rh = chat.remoteHostId,
          type = cInfo.chatType,
          id = cInfo.apiId,
          scope = cInfo.groupChatScope(),
          sendAsGroup = cInfo.sendAsGroup,
          live = false,
          ttl = null,
          sign = false,
          composedMessages = listOf(ComposedMessage(null, null, MsgContent.MCText(carrier), mapOf())),
        )
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w(
          "POPOPX_MESH",
          "meshtastic_bridge_smp_failed contact=$contactId reason=${e::class.simpleName}",
        )
        false
      }
      return when (outcome) {
        is PopopxSendOutcome.Sent -> {
          if (outcome.chatItems.isEmpty()) {
            false
          } else {
            withContext(Dispatchers.Main) {
              outcome.chatItems.forEach { item ->
                chatModel.addSentChatItem(chatModel.chatsContext, chat.remoteHostId, item.chatInfo, item.chatItem)
              }
            }
            true
          }
        }
        is PopopxSendOutcome.Failed -> false
        else -> false
      }
    }

    private suspend fun defaultCrossCarrierSender(
      toMeshPublicKeyHex: String,
      carrierText: String,
    ): Boolean {
      val fuse = runCatching { PopopxMeshKillSwitch.shared }.getOrNull() ?: return false
      val engine = fuse.engine() ?: return false
      return try {
        engine.sendCrossCarrier(carrierText, toMeshPublicKeyHex)
        true
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "meshtastic_cross_ble_send_failed reason=${e::class.simpleName}")
        false
      }
    }

    private suspend fun defaultNearbyBridgePeer(): String? {
      val fuse = runCatching { PopopxMeshKillSwitch.shared }.getOrNull() ?: return null
      val engine = fuse.engine() ?: return null
      val peers = try {
        engine.peers()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "meshtastic_cross_peer_scan_failed reason=${e::class.simpleName}")
        return null
      }
      for (peer in peers) {
        if (!peer.isDirect) continue
        if (!peer.capabilities.contains(CrossTransportLimits.LORA_BRIDGE_AVAILABLE)) continue
        val key = peer.meshPublicKey ?: continue
        return MeshtasticBytes.bytesToHex(key)
      }
      return null
    }
  }
}
