package chat.popopx.common.mesh

import chat.popopx.common.invite.PopopxMeshFingerprint
import chat.popopx.common.model.CIContent
import chat.popopx.common.model.CIDirection
import chat.popopx.common.model.CIMeta
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.MsgContent
import chat.popopx.common.model.UserNetworkInfo
import chat.popopx.common.model.UserNetworkType
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.chatModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

enum class PopopxSendRoute {
  DUAL_PATH,
  MESH_ONLY,
  SMP_ONLY,
}

/**
 * Chooses between SMP only, mesh only, and the near-field BLE companion race. The race is armed only
 * when SMP is healthy, the contact has not opted into `localMeshOnly`, and the engine confirms a live
 * peer route; an online chat with no active mesh route stays on SMP so no extra BLE traffic is made.
 */
object PopopxDualPathPolicy {
  fun choose(
    smpOnline: Boolean,
    localMeshOnly: Boolean,
    meshBound: Boolean,
    activeMeshRoute: Boolean,
    smpLinkAvailable: Boolean = true,
  ): PopopxSendRoute {
    if (!meshBound) return PopopxSendRoute.SMP_ONLY
    if (localMeshOnly) return PopopxSendRoute.MESH_ONLY
    if (!smpLinkAvailable) return PopopxSendRoute.MESH_ONLY
    if (activeMeshRoute && smpOnline) return PopopxSendRoute.DUAL_PATH
    if (activeMeshRoute) return PopopxSendRoute.MESH_ONLY
    return if (smpOnline) PopopxSendRoute.SMP_ONLY else PopopxSendRoute.MESH_ONLY
  }

  /**
   * Offline bridge uplink for a mesh-bound direct chat whose target is out of direct BLE range
   * (`peerOutOfRange`): while offline, not pinned to `localMeshOnly`, with a live reverse bridge
   * or another mesh neighbour at hand and the anonymous-bridge privacy switch explicitly enabled,
   * the envelope still leaves over the mesh as a bridge handoff carrying `smpBridge` and
   * `reply_beacon` instead of being parked.
   */
  fun offlineBridgeUplink(
    smpOnline: Boolean,
    localMeshOnly: Boolean,
    meshBound: Boolean,
    activeMeshRoute: Boolean,
    hasActiveReverseBridge: Boolean,
    hasMeshNeighbour: Boolean,
    allowAnonymousBridge: Boolean,
  ): Boolean {
    if (!allowAnonymousBridge) return false
    if (!meshBound || smpOnline || localMeshOnly || activeMeshRoute) return false
    return hasActiveReverseBridge || hasMeshNeighbour
  }
}

/**
 * Direct-chat glue for the online-to-mesh fallback: route resolution, the local sent/received ChatItem
 * shape the existing chat list already renders, and the durable identity fields the cross-channel
 * dedup table keys on.
 */
object PopopxDirectMeshChat {
  private val nextItemId = AtomicLong(-8_000_000_000L)
  private val dualPathScope = CoroutineScope(
    SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
      Log.w("POPOPX_MESH", "dual_path_scope_failed reason=${error::class.simpleName}")
    },
  )

  fun nextLocalItemId(): Long = nextItemId.getAndDecrement()

  fun newMessageId(): String = UUID.randomUUID().toString().lowercase()

  fun networkOnline(info: UserNetworkInfo): Boolean =
    info.online && info.networkType != UserNetworkType.NONE

  fun newestLink(links: List<PopopxMeshContactLink>): PopopxMeshContactLink? =
    links
      .filter { PopopxMeshFingerprint.normalize(it.meshFingerprint) != null }
      .maxByOrNull { it.updatedAtMillis }

  suspend fun routeForContact(
    networkOnline: Boolean,
    relayReachable: Boolean,
    links: List<PopopxMeshContactLink>,
    bridgeUplinkAvailable: Boolean = false,
    peerInRange: suspend (String) -> Boolean,
  ): PopopxChatTransport {
    val fingerprint = newestLink(links)?.meshFingerprint
    val online = networkOnline && relayReachable
    val inRange = if (!online && fingerprint != null) peerInRange(fingerprint) else false
    return PopopxChannelRoutingPolicy.route(
      PopopxChannelRouteInput(
        networkOnline = networkOnline,
        relayReachable = relayReachable,
        boundMeshFingerprint = fingerprint,
        meshPeerInRange = inRange,
        meshBridgeUplink = !online && bridgeUplinkAvailable,
      )
    )
  }

  fun directFallbackText(
    chatInfo: ChatInfo,
    mc: MsgContent,
    quoted: Long?,
    file: Any?,
    live: Boolean,
    ttl: Int?,
    mentions: Map<String, Long>,
    sign: Boolean,
  ): String? {
    if (chatInfo !is ChatInfo.Direct) return null
    if (quoted != null || file != null || live || ttl != null || sign || mentions.isNotEmpty()) return null
    if (mc !is MsgContent.MCText && mc !is MsgContent.MCLink) return null
    return mc.text.takeIf { it.isNotBlank() }
  }

  fun sentItem(
    text: String,
    messageId: String,
    itemId: Long = nextLocalItemId(),
    timestampMillis: Long = System.currentTimeMillis(),
    status: CIStatus = CIStatus.SndNew(),
  ): ChatItem {
    val ts = Instant.fromEpochMilliseconds(timestampMillis)
    return ChatItem(
      chatDir = CIDirection.DirectSnd(),
      meta = CIMeta.getSample(
        id = itemId,
        ts = ts,
        text = text,
        status = status,
        msgUuid = messageId,
      ),
      content = CIContent.SndMsgContent(msgContent = MsgContent.MCText(text)),
      quotedItem = null,
      reactions = emptyList(),
      file = null,
    )
  }

  fun receivedItem(
    text: String,
    messageId: String,
    itemId: Long = nextLocalItemId(),
    timestampMillis: Long = System.currentTimeMillis(),
    status: CIStatus = CIStatus.RcvNew(),
  ): ChatItem {
    val ts = Instant.fromEpochMilliseconds(timestampMillis)
    return ChatItem(
      chatDir = CIDirection.DirectRcv(),
      meta = CIMeta.getSample(
        id = itemId,
        ts = ts,
        text = text,
        status = status,
        msgUuid = messageId,
      ),
      content = CIContent.RcvMsgContent(msgContent = MsgContent.MCText(text)),
      quotedItem = null,
      reactions = emptyList(),
      file = null,
    )
  }

  fun senderFingerprintHex(inbound: PopopxMeshInbound): String? {
    val publicKey = inbound.senderMeshPublicKey ?: return null
    if (publicKey.size != PopopxMeshIdentity.KEY_BYTE_COUNT) return null
    return PopopxMeshIdentity.fingerprintHex(publicKey)
  }

  private suspend fun resolveMeshPublicKey(
    engine: PopopxMeshEngine,
    link: PopopxMeshContactLink,
    fingerprint: String,
  ): String? =
    engine.meshPublicKeyHexForFingerprint(fingerprint)
      ?: PopopxMeshContactLinkStore.validPublicKeyForFingerprint(link.meshPublicKeyHex, fingerprint)

  private suspend fun deferMissingPeerKey(
    link: PopopxMeshContactLink,
    text: String,
    messageId: String,
    itemId: Long,
    timestampMillis: Long,
    localMeshOnly: Boolean,
    offlineQueue: PopopxOfflineQueue,
    route: String,
  ): ChatItem {
    Log.i(
      "POPOPX_MESH",
      "mesh_send_deferred reason=missing_peer_pubkey route=$route message=${messageId.take(128)} " +
        "contact=${link.contactId} fp=${link.meshFingerprint.take(8)}",
    )
    val entry = withContext(Dispatchers.IO) {
      offlineQueue.append(
        PopopxOfflineQueueEntry(
          messageId = messageId,
          contactId = link.contactId,
          text = text,
          localItemId = itemId,
          createdAtMs = timestampMillis,
          updatedAtMs = timestampMillis,
          phase = PopopxOfflinePhase.QUEUED,
          bleDelivered = false,
          pendingSmp = !localMeshOnly,
        )
      )
      offlineQueue.entry(messageId)
    }
    return entry?.toChatItem()
      ?: sentItem(text, messageId, itemId, timestampMillis, status = CIStatus.SndQueued())
  }

  private suspend fun ensureSentLedgerEntry(
    offlineQueue: PopopxOfflineQueue,
    contactId: Long,
    text: String,
    messageId: String,
    itemId: Long,
    timestampMillis: Long,
  ): ChatItem? = withContext(Dispatchers.IO) {
    if (contactId > 0L && offlineQueue.entry(messageId) == null) {
      val appended = offlineQueue.append(
        PopopxOfflineQueueEntry(
          messageId = messageId,
          contactId = contactId,
          text = text,
          localItemId = itemId,
          createdAtMs = timestampMillis,
          updatedAtMs = timestampMillis,
          phase = PopopxOfflinePhase.SENT,
          bleDelivered = true,
          pendingSmp = false,
        ),
        timestampMillis,
      )
      if (!appended) {
        Log.w("POPOPX_MESH", "mesh_sent_ledger_append_failed id=${messageId.take(128)}")
      }
    }
    offlineQueue.entry(messageId)?.toChatItem()
  }

  /**
   * Seals one direct text envelope over the mounted mesh engine. The envelope id is also the message
   * uuid the local row carries, so a copy delivered later over SMP can be deduplicated by the same
   * value. A valid SMP target is attached whenever the contact link carries one and the privacy lock
   * is off; offline nodes still send the same envelope and a later online node may bridge it.
   */
  suspend fun sendOverMesh(
    engine: PopopxMeshEngine,
    link: PopopxMeshContactLink,
    text: String,
    messageId: String = newMessageId(),
    itemId: Long = nextLocalItemId(),
    timestampMillis: Long = System.currentTimeMillis(),
    localMeshOnly: Boolean = false,
    allowAnonymousBridge: Boolean = PopopxMeshAdvancedSettings().allowAnonymousBridge(),
    contactLink: String? = null,
    replyBeacon: PopopxReverseReplyBeacon? = null,
    offlineQueue: PopopxOfflineQueue = PopopxOfflineQueue.shared,
    markSentOnTransportSuccess: Boolean = true,
  ): ChatItem {
    val fingerprint = PopopxMeshFingerprint.normalize(link.meshFingerprint)
      ?: throw IllegalArgumentException("invalid mesh fingerprint")
    val publicKeyHex = resolveMeshPublicKey(engine, link, fingerprint)
      ?: return deferMissingPeerKey(
        link, text, messageId, itemId, timestampMillis, localMeshOnly, offlineQueue, "MESH_ONLY",
      )
    // The binding snapshot can predate a peer address update; the live contactLink wins when parseable.
    val header =
      PopopxMeshBridgeHeaderBuilder.header(contactLink) ?:
        PopopxMeshBridgeHeaderBuilder.header(link.smpIdentity)
    val attachment = if (!localMeshOnly && allowAnonymousBridge && header != null) {
      val bridgePlaintext = if (replyBeacon == null) {
        text
      } else {
        val senderKey = engine.localMeshPublicKeyHex
        PopopxReverseMeshBridgeCodec.encodeBridgePayload(
          PopopxReverseBridgePayload(
            text = text,
            replyBeacon = replyBeacon,
            senderMeshPubKey = senderKey,
            islandMeshPubKey = senderKey,
          ),
        ) ?: run {
          Log.w("POPOPX_MESH", "reverse_reply_beacon_encode_failed id=$messageId")
          text
        }
      }
      val ciphertext = engine.bridgeCiphertext(messageId, bridgePlaintext, publicKeyHex)
      if (ciphertext != null &&
        ciphertext.isNotEmpty() &&
        ciphertext.size <= PopopxMeshBridgeLimits.maxCiphertextBytes
      ) {
        PopopxMeshSMPBridgeAttachment(
          smpHeader = header,
          ciphertext = ciphertext,
          payloadKind = PopopxMeshBridgePayloadKind.TEXT,
          recipientMeshFingerprint = publicKeyHex,
          sharedMsgId = messageId,
        )
      } else null
    } else {
      if (!localMeshOnly && !allowAnonymousBridge && header != null) {
        Log.i("POPOPX_MESH", "mesh_bridge_attachment_skipped id=$messageId allow_anonymous_bridge=0")
      }
      null
    }
    val envelope = PopopxMeshEnvelope.text(
      id = messageId,
      body = text,
      hopTTL = engine.currentDefaultHopTTL,
      localMeshOnly = localMeshOnly,
      smpBridge = attachment,
    )
    engine.send(envelope, publicKeyHex)
    if (markSentOnTransportSuccess) {
      PopopxOfflineMessaging.markBleSent(messageId, viaBridge = false, store = offlineQueue)
    }
    val ledgerItem = if (markSentOnTransportSuccess) {
      ensureSentLedgerEntry(offlineQueue, link.contactId, text, messageId, itemId, timestampMillis)
    } else {
      withContext(Dispatchers.IO) { offlineQueue.entry(messageId)?.toChatItem() }
    }
    return ledgerItem ?: sentItem(text, messageId, itemId, timestampMillis)
  }

  /**
   * Sends the same [messageId] over the near-field BLE link and SMP at the same time. The BLE copy is
   * bridge-less (no MESH_BRIDGE broadcast) and the SMP copy is a `PPXBRG1:` carrier, so whichever
   * arrives second is dropped by the receiver's shared deduplicator.
   */
  suspend fun sendDualPath(
    engine: PopopxMeshEngine,
    link: PopopxMeshContactLink,
    text: String,
    messageId: String = newMessageId(),
    itemId: Long = nextLocalItemId(),
    timestampMillis: Long = System.currentTimeMillis(),
    contactLink: String? = null,
    smpDeliver: suspend (Long, PopopxMeshBridgeEnvelope) -> Result<PopopxSMPBridgeReceipt> = { contactId, envelope ->
      PopopxMeshBridgeProductionDelivery.sendDirectCarrier(contactId, envelope)
    },
    smpScope: CoroutineScope = dualPathScope,
    offlineQueue: PopopxOfflineQueue = PopopxOfflineQueue.shared,
    markSentOnTransportSuccess: Boolean = true,
  ): ChatItem {
    val fingerprint = PopopxMeshFingerprint.normalize(link.meshFingerprint)
      ?: throw IllegalArgumentException("invalid mesh fingerprint")
    val publicKeyHex = resolveMeshPublicKey(engine, link, fingerprint)
      ?: return deferMissingPeerKey(
        link, text, messageId, itemId, timestampMillis, localMeshOnly = false, offlineQueue, "DUAL_PATH",
      )
    // Without an SMP link or bridge ciphertext the race collapses to a direct BLE send rather than
    // failing the whole send with an IllegalArgumentException.
    val header =
      PopopxMeshBridgeHeaderBuilder.header(contactLink) ?:
        PopopxMeshBridgeHeaderBuilder.header(link.smpIdentity)
    val ciphertext = if (header?.isValid == true) {
      engine.bridgeCiphertext(messageId, text, publicKeyHex)
        ?.takeIf { it.isNotEmpty() && it.size <= PopopxMeshBridgeLimits.maxCiphertextBytes }
    } else {
      null
    }
    if (header == null || !header.isValid || ciphertext == null) {
      Log.i(
        "POPOPX_MESH",
        "dual_path_ble_only id=$messageId contact=${link.contactId} " +
          "header=${if (header?.isValid == true) 1 else 0} ciphertext=${if (ciphertext != null) 1 else 0}",
      )
      return sendOverMesh(
        engine = engine,
        link = link,
        text = text,
        messageId = messageId,
        itemId = itemId,
        timestampMillis = timestampMillis,
        localMeshOnly = false,
        allowAnonymousBridge = false,
        contactLink = contactLink,
        offlineQueue = offlineQueue,
        markSentOnTransportSuccess = markSentOnTransportSuccess,
      )
    }
    val hopTTL = engine.currentDefaultHopTTL
    val smpEnvelope = PopopxMeshBridgeEnvelope(
      messageId = messageId,
      packetId = messageId,
      smpHeader = header,
      ciphertext = ciphertext,
      payloadKind = PopopxMeshBridgePayloadKind.TEXT,
      localMeshOnly = false,
      hopTTL = hopTTL,
      recipientMeshFingerprint = publicKeyHex,
      sharedMsgId = messageId,
    )
    smpScope.launch {
      try {
        smpDeliver(link.contactId, smpEnvelope).fold(
          onSuccess = { receipt ->
            Log.i("POPOPX_MESH", "dual_path_smp_delivery id=$messageId ok=1 receipt=${receipt.relayReference}")
          },
          onFailure = { error ->
            val reason = (error as? PopopxMeshBridgeError)?.code ?: error::class.simpleName
            Log.w("POPOPX_MESH", "dual_path_smp_delivery id=$messageId ok=0 reason=$reason")
          },
        )
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        val reason = (e as? PopopxMeshBridgeError)?.code ?: e::class.simpleName
        Log.w("POPOPX_MESH", "dual_path_smp_delivery id=$messageId ok=0 reason=$reason")
      }
    }
    val envelope = PopopxMeshEnvelope.text(
      id = messageId,
      body = text,
      hopTTL = hopTTL,
      localMeshOnly = false,
      smpBridge = null,
    )
    val bleOk = try {
      engine.send(envelope, publicKeyHex)
      true
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "dual_path_ble_failed id=$messageId peer=${publicKeyHex.take(8)} reason=${e::class.simpleName}")
      false
    }
    if (bleOk) {
      Log.i("POPOPX_MESH", "dual_path_ble_sent id=$messageId peer=${publicKeyHex.take(8)} smp_bridge=0")
    }
    Log.i("POPOPX_MESH", "dual_path_send id=$messageId contact=${link.contactId} ble=$bleOk smp=launched")
    if (bleOk && markSentOnTransportSuccess) {
      PopopxOfflineMessaging.markBleSent(messageId, viaBridge = false, store = offlineQueue)
    }
    val ledgerItem = if (bleOk && markSentOnTransportSuccess) {
      ensureSentLedgerEntry(offlineQueue, link.contactId, text, messageId, itemId, timestampMillis)
    } else {
      withContext(Dispatchers.IO) { offlineQueue.entry(messageId)?.toChatItem() }
    }
    return ledgerItem ?: sentItem(text, messageId, itemId, timestampMillis)
  }

  suspend fun sendText(
    engine: PopopxMeshEngine,
    link: PopopxMeshContactLink,
    text: String,
    messageId: String = newMessageId(),
    itemId: Long = nextLocalItemId(),
    timestampMillis: Long = System.currentTimeMillis(),
    localMeshOnly: Boolean = false,
    allowAnonymousBridge: Boolean = PopopxMeshAdvancedSettings().allowAnonymousBridge(),
    contactLink: String? = null,
    replyBeacon: PopopxReverseReplyBeacon? = null,
    offlineQueue: PopopxOfflineQueue = PopopxOfflineQueue.shared,
    markSentOnTransportSuccess: Boolean = true,
  ): ChatItem = sendOverMesh(
    engine = engine,
    link = link,
    text = text,
    messageId = messageId,
    itemId = itemId,
    timestampMillis = timestampMillis,
    localMeshOnly = localMeshOnly,
    allowAnonymousBridge = allowAnonymousBridge,
    contactLink = contactLink,
    replyBeacon = replyBeacon,
    offlineQueue = offlineQueue,
    markSentOnTransportSuccess = markSentOnTransportSuccess,
  )
}

/** Process-wide receipt state for direct chat messages acknowledged as bridged by an online mesh node. */
object PopopxDirectMeshBridgeAck {
  private const val MAX_IDS = 1024
  private val ids = MutableStateFlow<Set<String>>(emptySet())

  val state: StateFlow<Set<String>> get() = ids

  fun mark(messageId: String) {
    val id = messageId.trim()
    if (id.isEmpty()) return
    ids.update { current ->
      when {
        id in current -> current
        current.size >= MAX_IDS -> (current.drop(1) + id).toSet()
        else -> current + id
      }
    }
  }

  fun isBridged(messageId: String?): Boolean {
    val id = messageId?.trim().orEmpty()
    return id.isNotEmpty() && id in ids.value
  }

  fun clear() {
    ids.value = emptySet()
  }
}

/** Message ids delivered through a standalone bridge-incoming chat, shown as relayed on the bubble. */
object PopopxBridgeRelaySource {
  private const val MAX_IDS = 1024
  private val ids = MutableStateFlow<Set<String>>(emptySet())

  val state: StateFlow<Set<String>> get() = ids

  fun mark(messageId: String) {
    val id = messageId.trim()
    if (id.isEmpty()) return
    ids.update { current ->
      when {
        id in current -> current
        current.size >= MAX_IDS -> (current.drop(1) + id).toSet()
        else -> current + id
      }
    }
  }

  fun isRelayed(messageId: String?): Boolean {
    val id = messageId?.trim().orEmpty()
    return id.isNotEmpty() && id in ids.value
  }

  fun clear() {
    ids.value = emptySet()
  }
}

/**
 * Subscribes to the mesh event hub and turns sealed direct-chat frames into chat items for the
 * contact bound to the sender's `mesh_fp`. Events that are not 1:1 text/ack for a bound contact are
 * ignored here — the Cabin store consumes the same fan-out independently.
 */
class PopopxDirectMeshIngress(
  private val hub: PopopxMeshEventHub = PopopxMeshEventHub.shared,
  private val links: () -> PopopxMeshContactLinkStore = {
    PopopxMeshContactLinkStore(PopopxMeshSecretStore())
  },
  private val dedup: PopopxSharedMessageDeduplicator = PopopxSharedMessageDeduplicator.shared,
  private val deliver: suspend (contactId: Long, item: ChatItem) -> Boolean,
  private val offlineQueue: PopopxOfflineQueue = PopopxOfflineQueue.shared,
) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private var pump: Job? = null
  private var stream: Channel<PopopxMeshEvent>? = null

  val isPumping: Boolean get() = pump?.isActive == true

  fun start() {
    if (isPumping) return
    PopopxOfflineQueueReconciler.restoreBridgeAckState(offlineQueue.entries())
    dedup.preload()
    val channel = hub.subscribe()
    stream = channel
    Log.i("POPOPX_MESH", "ingress_start subscribers=${hub.subscriberCount}")
    pump = scope.launch {
      for (event in channel) {
        try {
          ingest(event)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          Log.w("POPOPX_MESH", "ingress_error kind=${e::class.simpleName}")
        }
      }
    }
  }

  fun stop() {
    pump?.cancel()
    pump = null
    stream?.close()
    stream = null
  }

  private fun alreadySeen(messageId: String): Boolean = dedup.contains(messageId)

  private fun claim(messageId: String): Boolean = dedup.claim(messageId)

  private fun releaseClaim(messageId: String) {
    dedup.release(messageId)
  }

  suspend fun ingest(event: PopopxMeshEvent): Boolean {
    if (event is PopopxMeshEvent.BridgedAck) {
      if (!event.ack.accepted) return false
      PopopxDirectMeshBridgeAck.mark(event.ack.messageId)
      PopopxOfflineMessaging.markBridgedAcked(event.ack.messageId, store = offlineQueue)
      return true
    }
    val inbound = (event as? PopopxMeshEvent.Inbound)?.inbound ?: return false
    if (inbound.isBroadcast) return false
    val fingerprint = PopopxDirectMeshChat.senderFingerprintHex(inbound)
    if (fingerprint == null) {
      Log.i("POPOPX_MESH", "ingress_skip reason=no_sender_key message=${inbound.messageId.trim().take(128)}")
      return false
    }
    val store = links()
    val link = PopopxDirectMeshChat.newestLink(store.forFingerprint(fingerprint))
    if (link == null) {
      Log.i(
        "POPOPX_MESH",
        "ingress_skip reason=no_link fp=${fingerprint.take(8)} bound=${store.all().size} " +
          "corrupt=${store.isCorrupt()} message=${inbound.messageId.trim().take(128)}",
      )
      return false
    }
    store.bindPublicKey(link.contactId, inbound.senderMeshPublicKey?.meshHex())
    return when (val body = inbound.body) {
      is PopopxMeshBody.Control -> {
        when (val frame = body.frame) {
          is PopopxMeshControlFrame.BridgedAck -> {
            PopopxDirectMeshBridgeAck.mark(frame.messageId)
            PopopxOfflineMessaging.markBridgedAcked(frame.messageId, store = offlineQueue)
            true
          }
          is PopopxMeshControlFrame.DeliveryAck -> {
            val entry = withContext(Dispatchers.IO) { offlineQueue.entry(frame.messageId) } ?: return false
            if (entry.contactId != link.contactId) return false
            PopopxOfflineMessaging.markDelivered(link.contactId, frame.messageId, store = offlineQueue)
            true
          }
          is PopopxMeshControlFrame.MeshIdentity -> {
            val authenticated = inbound.senderMeshPublicKey?.meshHex()
            val adopted = store.adoptPublicKey(
              meshPublicKeyHex = frame.meshPublicKey,
              expectedFingerprint = fingerprint,
              authenticatedPublicKeyHex = authenticated,
              preferredContactId = link.contactId,
            )
            Log.i(
              "POPOPX_MESH",
              "mesh_identity_recv channel=ingress sender=${fingerprint.take(8)} " +
                "verified=${if (authenticated == frame.meshPublicKey) 1 else 0} " +
                "adopted=${if (adopted != null) 1 else 0} contact=${adopted?.contactId ?: 0L}",
            )
            if (adopted != null) {
              PopopxMessageRouter.shared.requestFlushForContact(adopted.contactId, "mesh_identity_ingress")
            }
            true
          }
          else -> false
        }
      }
      is PopopxMeshBody.Text -> {
        // Claim the sender's envelope id before publishing, exactly like iOS consumeEnvelope and the
        // SMP PPXBRG1: branch, so a concurrent copy on the other channel cannot add a second row.
        if (!claim(inbound.messageId)) {
          Log.i("POPOPX_MESH", "dedup_drop channel=mesh message=${inbound.messageId.trim().take(128)}")
          return false
        }
        Log.i(
          "POPOPX_MESH",
          "dedup_claim channel=mesh message=${inbound.messageId.trim().take(128)} contact=${link.contactId}",
        )
        val item = PopopxDirectMeshChat.receivedItem(
          text = body.text,
          messageId = inbound.messageId,
          timestampMillis = inbound.receivedAtMillis,
        )
        val delivered = try {
          deliver(link.contactId, item)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          Log.w("POPOPX_MESH", "ingress_deliver_error contact=${link.contactId} reason=${e::class.simpleName}")
          false
        }
        if (!delivered) {
          releaseClaim(inbound.messageId)
          Log.i(
            "POPOPX_MESH",
            "ingress_deliver_failed contact=${link.contactId} message=${inbound.messageId.trim().take(128)}",
          )
        }
        delivered
      }
      is PopopxMeshBody.Binary -> false
    }
  }

  companion object {
    const val MAX_SEEN: Int = 512

    val shared: PopopxDirectMeshIngress by lazy {
      PopopxDirectMeshIngress(deliver = ::deliverToChatModel)
    }

    suspend fun deliverToChatModel(contactId: Long, item: ChatItem): Boolean =
      withContext(Dispatchers.Main) {
        val cm = chatModel
        val ctx = cm.chatsContext
        val chat = cm.getContactChat(contactId) ?: return@withContext false
        val keys = listOfNotNull(item.meta.msgUuid, item.meta.itemSharedMsgId)
          .mapNotNull { it.trim().lowercase().takeIf { value -> value.isNotEmpty() } }
          .toSet()
        val duplicate = keys.isNotEmpty() && (
          ctx.chatItems.value.any { existing ->
            listOfNotNull(existing.meta.msgUuid, existing.meta.itemSharedMsgId)
              .any { it.trim().lowercase() in keys }
          } ||
            chat.chatItems.any { existing ->
              listOfNotNull(existing.meta.msgUuid, existing.meta.itemSharedMsgId)
                .any { it.trim().lowercase() in keys }
            }
          )
        // A copy already rendered by SMP/bridge means this BLE delivery succeeded idempotently;
        // keep the shared claim so a later duplicate cannot flip the row back to a local id.
        if (duplicate) return@withContext true
        if (PopopxBridgeIncomingChats.isBridgeIncoming(contactId)) {
          PopopxBridgeIncomingChats.recordItem(contactId, item)
        }
        ctx.addChatItem(chat.remoteHostId, chat.chatInfo, item)
        true
      }
  }
}
