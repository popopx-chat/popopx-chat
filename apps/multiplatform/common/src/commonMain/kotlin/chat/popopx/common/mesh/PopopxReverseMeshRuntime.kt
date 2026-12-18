package chat.popopx.common.mesh

import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.ChatModel
import chat.popopx.common.platform.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

data class PopopxReverseSmpSendResult(
  val contactId: Long,
  val itemIds: List<Long>,
)

data class PopopxBridgeInboundOutcome(
  val delivered: Boolean,
  val duplicate: Boolean,
  val targetContactId: Long,
  val relayContactId: Long,
  val senderMeshPubKeyHex: String,
  val standalone: Boolean,
)

/** Per-contact cache of an unexpired `reply_beacon` received inside a `PPXBRG1:` payload. */
class PopopxReverseResponderBeacons(
  private val nowMillis: () -> Long = { System.currentTimeMillis() },
  private val maxEntries: Int = PopopxReverseMeshBridgeLimits.MAX_BEACONS,
) {
  private val lock = Any()
  private val byContact = LinkedHashMap<Long, PopopxReverseReplyBeacon>()

  fun observe(contactId: Long, beacon: PopopxReverseReplyBeacon?, now: Long = nowMillis()): Boolean {
    if (contactId <= 0L || beacon == null) return false
    if (beacon.v != PopopxReverseMeshBridgeLimits.SCHEMA_VERSION) return false
    if (!PopopxReverseMeshBridgeCodec.isValidBeaconId(beacon.beaconId)) return false
    if (!PopopxReverseMeshBridgeCodec.isValidPublicKeyBytes(beacon.islandPub)) return false
    if (!PopopxReverseMeshBridgeCodec.isValidRelayAddress(beacon.relayAddress)) return false
    if (!PopopxReverseMeshBridgeCodec.isValidQueueId(beacon.queueId)) return false
    if (beacon.expiresAt <= now) return false
    return synchronized(lock) {
      pruneLocked(now)
      val existing = byContact[contactId]
      if (existing != null && existing.expiresAt > now) {
        if (existing.beaconId == beacon.beaconId &&
          existing.islandPub.contentEquals(beacon.islandPub) &&
          existing.expiresAt >= beacon.expiresAt &&
          existing.relayAddress == beacon.relayAddress &&
          existing.queueId == beacon.queueId
        ) return@synchronized true
        if (existing.expiresAt > beacon.expiresAt) return@synchronized true
      }
      byContact[contactId] = beacon.copy(islandPub = beacon.islandPub.copyOf())
      while (byContact.size > maxEntries) {
        val oldest = byContact.entries.minByOrNull { it.value.expiresAt }?.key ?: break
        byContact.remove(oldest)
      }
      true
    }
  }

  fun active(contactId: Long, now: Long = nowMillis()): PopopxReverseReplyBeacon? = synchronized(lock) {
    pruneLocked(now)
    byContact[contactId]?.let { it.copy(islandPub = it.islandPub.copyOf()) }
  }

  /** Contact ids whose cached beacon still validates as [beaconId] at [now], in insertion order. */
  fun contactIdsForBeacon(beaconId: String, now: Long = nowMillis()): List<Long> = synchronized(lock) {
    pruneLocked(now)
    byContact.entries.filter { it.value.beaconId == beaconId }.map { it.key }
  }

  fun remove(contactId: Long) = synchronized(lock) {
    byContact.remove(contactId)
    Unit
  }

  fun prune(now: Long = nowMillis()) = synchronized(lock) { pruneLocked(now) }

  fun count(now: Long = nowMillis()): Int = synchronized(lock) {
    pruneLocked(now)
    byContact.size
  }

  fun clear() = synchronized(lock) { byContact.clear() }

  private fun pruneLocked(now: Long) {
    val iterator = byContact.entries.iterator()
    while (iterator.hasNext()) {
      if (iterator.next().value.expiresAt <= now) iterator.remove()
    }
  }
}

/**
 * Runtime wiring for the reverse mesh bridge: bridge-side in-memory beacon registrations, island
 * registration and reply-beacon attachment, responder reply caching and `PPXREV1:` fan-out, and
 * end-to-end delivery / ACK bookkeeping. All network-facing work is injected so tests can pin
 * every side effect without a chat database.
 */
class PopopxReverseMeshRuntime(
  val registry: PopopxReverseBridgeRegistry = PopopxReverseBridgeRegistry(),
  val islandBeacons: PopopxReverseIslandBeacons = PopopxReverseIslandBeacons(),
  val responderBeacons: PopopxReverseResponderBeacons = PopopxReverseResponderBeacons(),
  private val advanced: PopopxMeshAdvancedSettings = PopopxMeshAdvancedSettings(),
  private val nowMillis: () -> Long = { System.currentTimeMillis() },
  private val networkOnline: () -> Boolean = { false },
  private val contacts: () -> List<PopopxMeshBridgeContact> = { emptyList() },
  private val directContactIds: () -> Set<Long> = { emptySet() },
  private val trustedBridgeHeader: (String) -> PopopxMeshSMPDeliveryHeader? = { null },
  private val contactForSenderKey: (ByteArray) -> Long? = { null },
  private val sendSmpText: suspend (Long, String) -> List<Long> = { _, _ -> emptyList() },
  private val deleteInternal: suspend (Long, List<Long>) -> Boolean = { _, _ -> false },
  private val deliverInbound: suspend (Long, ChatItem) -> Boolean = { _, _ -> false },
  private val dedup: PopopxSharedMessageDeduplicator = PopopxSharedMessageDeduplicator.shared,
  private val engineProvider: () -> PopopxMeshEngine? = { null },
  private val scope: CoroutineScope = CoroutineScope(
    SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
      Log.w("POPOPX_MESH", "reverse_scope_failed reason=${error::class.simpleName}")
    },
  ),
  private val sendReverseCarrier: (suspend (PopopxReverseReplyBeacon, String) -> PopopxReverseSmpSendResult?)? = null,
  private val resolveBridgeSender: (String) -> Long? = { null },
  private val bridgeSenderNickname: (String) -> String? = { null },
  private val ensureBridgeIncomingChat: suspend (String, String, Long?) -> Long? = { _, _, _ -> null },
  private val syntheticInbox: PopopxSyntheticInboxStore? = null,
  private val onAckDelivered: suspend (targetContactId: Long, messageId: String) -> Boolean = { _, _ -> false },
  private val reverseAckRetryDelayMillis: Long = REVERSE_ACK_RETRY_DELAY_MILLIS,
  private val reverseAckMaxRetries: Int = REVERSE_ACK_MAX_RETRIES,
  private val offlineQueue: PopopxOfflineQueue = PopopxOfflineQueue.shared,
) : PopopxReverseMeshEngineListener {
  private data class PendingBridge(
    val messageId: String,
    val beaconId: String,
    val islandMeshPubHex: String,
    val responderContactId: Long,
    val carrierText: String,
    val recordedAtMillis: Long,
  )

  private data class PendingResponder(
    val contactId: Long,
    val targetContactId: Long,
    val beaconId: String,
    val messageId: String,
    val itemIds: List<Long>,
  )

  private data class RegistrationStamp(
    val beaconId: String,
    val nonce: ByteArray,
    val expiresAt: Long,
    val sentAtMillis: Long,
  )

  private val stateLock = Any()
  private val pendingBridge = LinkedHashMap<String, PendingBridge>()
  private val pendingResponder = LinkedHashMap<String, PendingResponder>()
  private val deliveredAckIds = LinkedHashSet<String>()
  private val deliveredAckState = MutableStateFlow<Set<String>>(emptySet())
  private val lastRegistration = LinkedHashMap<String, RegistrationStamp>()
  private val bridgeRelayContacts = LinkedHashMap<String, Long>()
  private val forwardedBridgeIslands = LinkedHashMap<String, String>()
  private val tickerLock = Any()
  private var tickerJob: Job? = null

  val delivered: StateFlow<Set<String>> get() = deliveredAckState

  fun currentTimeMillis(): Long = nowMillis()

  fun attach(engine: PopopxMeshEngine) {
    engine.setReverseBridgeListener(this)
  }

  fun startTicker(intervalMillis: Long = TICK_INTERVAL_MILLIS) {
    synchronized(tickerLock) {
      if (tickerJob?.isActive == true) return
      tickerJob = scope.launch {
        while (isActive) {
          try {
            tickIsland()
          } catch (e: CancellationException) {
            throw e
          } catch (e: Throwable) {
            Log.w("POPOPX_MESH", "reverse_ticker_failed reason=${e::class.simpleName}")
          }
          delay(intervalMillis)
        }
      }
    }
  }

  fun stopTicker() {
    synchronized(tickerLock) {
      tickerJob?.cancel()
      tickerJob = null
    }
  }

  /** Drops every transient table; persists nothing because beacons and pending carriers are memory-only. */
  fun clearTransient() {
    runCatching { registry.clear() }
    runCatching { islandBeacons.clear() }
    runCatching { responderBeacons.clear() }
    synchronized(stateLock) {
      pendingBridge.clear()
      pendingResponder.clear()
      deliveredAckIds.clear()
      lastRegistration.clear()
      bridgeRelayContacts.clear()
      forwardedBridgeIslands.clear()
    }
    deliveredAckState.value = emptySet()
  }

  fun pendingBridgeCount(): Int = synchronized(stateLock) { pendingBridge.size }

  fun pendingResponderCount(): Int = synchronized(stateLock) { pendingResponder.size }

  fun isAckDelivered(messageId: String): Boolean = synchronized(stateLock) {
    messageId.trim() in deliveredAckIds
  }

  fun observeReplyBeacon(
    contactId: Long,
    beacon: PopopxReverseReplyBeacon,
    now: Long = nowMillis(),
  ): Boolean {
    val accepted = responderBeacons.observe(contactId, beacon, now)
    if (accepted) {
      Log.i(
        "POPOPX_MESH",
        "reverse_beacon_cached contact=$contactId beacon=${beacon.beaconId} expires_at=${beacon.expiresAt}",
      )
    }
    return accepted
  }

  fun hasActiveReplyBeacon(contactId: Long, now: Long = nowMillis()): Boolean =
    contactId > 0L && responderBeacons.active(contactId, now) != null

  private fun recordBridgeRelayContact(beaconId: String, relayContactId: Long) {
    if (beaconId.isEmpty() || relayContactId <= 0L) return
    synchronized(stateLock) {
      bridgeRelayContacts.remove(beaconId)
      bridgeRelayContacts[beaconId] = relayContactId
      while (bridgeRelayContacts.size > PopopxReverseMeshBridgeLimits.MAX_REPLAY_ENTRIES) {
        val oldest = bridgeRelayContacts.keys.firstOrNull() ?: break
        bridgeRelayContacts.remove(oldest)
      }
    }
  }

  /**
   * Routes a decoded `PPXBRG1:` message to the chat of its original sender, never to the relay
   * contact that delivered the carrier. The sealed header's sender key is AEAD-authenticated, so it
   * is authoritative; declared payload identities only serve as a cross-check.
   */
  suspend fun receiveBridgeMessage(
    relayContactId: Long,
    messageId: String,
    opened: PopopxMeshBridgeOpened,
    payload: PopopxReverseBridgePayload,
    remoteHostId: Long? = null,
    now: Long = nowMillis(),
  ): PopopxBridgeInboundOutcome? {
    val id = messageId.trim()
    if (id.isEmpty()) return null
    if (!PopopxReverseMeshBridgeCodec.isValidPublicKeyBytes(opened.senderPublicKey)) {
      Log.w("POPOPX_MESH", "bridge_carrier_rejected reason=invalid_sender_key channel=bridge")
      return null
    }
    val senderHex = opened.senderPublicKey.meshHex()
    val declaredNames = listOf(
      "sender_mesh_pub_key" to payload.senderMeshPubKey,
      "island_mesh_pub_key" to payload.islandMeshPubKey,
    )
    for ((field, declaredRaw) in declaredNames) {
      val declared = declaredRaw?.trim()?.lowercase() ?: continue
      if (declared != senderHex) {
        Log.w(
          "POPOPX_MESH",
          "bridge_sender_mismatch field=$field sender=${senderHex.take(8)} declared=${declared.take(8)}",
        )
      }
    }
    if (!dedup.claim(id)) {
      Log.i(
        "POPOPX_MESH",
        "dedup_drop channel=bridge message=${id.take(128)} relay=$relayContactId",
      )
      return PopopxBridgeInboundOutcome(
        delivered = true,
        duplicate = true,
        targetContactId = 0L,
        relayContactId = relayContactId,
        senderMeshPubKeyHex = senderHex,
        standalone = false,
      )
    }
    var deliveredFlag = false
    try {
      var targetContactId = runCatching { resolveBridgeSender(senderHex) }.getOrNull()?.takeIf { it > 0L }
      var standalone = false
      if (targetContactId == null) {
        val nickname = runCatching { bridgeSenderNickname(senderHex) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val label = nickname ?: senderHex.take(8)
        targetContactId = try {
          ensureBridgeIncomingChat(senderHex, label, remoteHostId)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          Log.w("POPOPX_MESH", "bridge_incoming_chat_failed reason=${e::class.simpleName}")
          null
        }?.takeIf { it > 0L }
        standalone = targetContactId != null
      }
      val target = targetContactId
      if (target == null) {
        Log.w(
          "POPOPX_MESH",
          "bridge_carrier_route_failed relay=$relayContactId sender=${senderHex.take(8)} reason=no_target",
        )
        return null
      }
      val beacon = payload.replyBeacon
      var observedBeacon: PopopxReverseReplyBeacon? = null
      if (beacon != null) {
        if (beacon.isUnexpired(now)) {
          val observed = observeReplyBeacon(target, beacon, now)
          if (observed && relayContactId > 0L) {
            recordBridgeRelayContact(beacon.beaconId, relayContactId)
          }
          if (observed && standalone) {
            PopopxBridgeIncomingChats.recordReplyBeacon(target, beacon.expiresAt)
          }
          if (observed) observedBeacon = beacon
        } else {
          Log.i("POPOPX_MESH", "reverse_beacon_expired chat=$target beacon=${beacon.beaconId}")
          if (standalone) {
            PopopxBridgeIncomingChats.recordReplyBeacon(target, beacon.expiresAt)
          }
        }
      }
      fun outcome(delivered: Boolean, duplicate: Boolean): PopopxBridgeInboundOutcome =
        PopopxBridgeInboundOutcome(
          delivered = delivered,
          duplicate = duplicate,
          targetContactId = target,
          relayContactId = relayContactId,
          senderMeshPubKeyHex = senderHex,
          standalone = standalone,
        )
      Log.i(
        "POPOPX_MESH",
        "dedup_claim channel=bridge message=${id.take(128)} contact=$target relay=$relayContactId",
      )
      val entry = PopopxSyntheticInboxMessage(
        localItemId = PopopxSyntheticInboxStore.itemIdFor(id),
        sharedMsgId = id,
        text = payload.text,
        routedContactId = target,
        receivedAtMs = now,
        senderMeshPublicKeyHex = senderHex,
      )
      val item = entry.toChatItem()
      val delivered = try {
        deliverInbound(target, item)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "bridge_carrier_deliver_error reason=${e::class.simpleName}")
        false
      }
      if (!delivered) {
        Log.w("POPOPX_MESH", "bridge_carrier_deliver_failed contact=$target message=${id.take(128)}")
        return outcome(delivered = false, duplicate = false)
      }
      deliveredFlag = true
      var persisted = false
      syntheticInbox?.let { inbox ->
        val appended = runCatching { inbox.append(entry) }.getOrElse { error ->
          Log.w("POPOPX_MESH", "synthetic_inbox_persist_error reason=${error::class.simpleName}")
          false
        }
        if (appended) {
          persisted = true
          Log.i(
            "POPOPX_MESH",
            "synthetic_inbox_persisted message=${id.take(128)} contact=$target source=${entry.source}",
          )
        } else {
          persisted = runCatching { inbox.contains(id) }.getOrDefault(false)
          if (persisted) {
            Log.i(
              "POPOPX_MESH",
              "synthetic_inbox_persisted message=${id.take(128)} contact=$target source=${entry.source} existing=1",
            )
          } else {
            Log.w("POPOPX_MESH", "synthetic_inbox_persist_failed message=${id.take(128)} contact=$target")
          }
        }
      }
      val ackBeacon = observedBeacon
      if (persisted && ackBeacon != null) {
        sendBridgeAck(ackBeacon, id, relayContactId, target)
      }
      Log.i(
        "POPOPX_MESH",
        "bridge_carrier_routed relay=$relayContactId contact=$target sender=${senderHex.take(8)} " +
          "message=${id.take(128)} standalone=${if (standalone) 1 else 0}",
      )
      return outcome(delivered = true, duplicate = false)
    } finally {
      if (!deliveredFlag) dedup.release(id)
    }
  }

  /**
   * Sends the lightweight `PPXBRG1_ACK:` back to the relay that delivered the bridge carrier so the
   * offline island can advance its optimistic bubble from single check to double check.
   */
  private suspend fun sendBridgeAck(
    beacon: PopopxReverseReplyBeacon,
    messageId: String,
    relayContactId: Long,
    targetContactId: Long,
  ) {
    val ack = PopopxMeshBridgeAck.of(messageId)
    val ackText = ack?.encodedText()
    if (ackText == null) {
      Log.w("POPOPX_MESH", "bridge_ack_encode_failed message=${messageId.take(128)} beacon=${beacon.beaconId}")
      return
    }
    val result = try {
      if (sendReverseCarrier != null) {
        sendReverseCarrier.invoke(beacon, ackText)
      } else {
        resolveAndSendReverseCarrier(beacon, ackText, relayContactId.takeIf { it > 0L })
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "bridge_ack_send_error reason=${e::class.simpleName} message=${messageId.take(128)}",
      )
      null
    }
    if (result == null || result.itemIds.isEmpty()) {
      Log.i(
        "POPOPX_MESH",
        "bridge_ack_delivery_unavailable relay=$relayContactId target=$targetContactId " +
          "beacon=${beacon.beaconId} message=${messageId.take(128)}",
      )
      return
    }
    val cleaned = try {
      deleteInternal(result.contactId, result.itemIds)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "bridge_ack_cleanup_failed reason=${e::class.simpleName}")
      false
    }
    Log.i(
      "POPOPX_MESH",
      "bridge_ack_sent target=$targetContactId relay=${result.contactId} beacon=${beacon.beaconId} " +
        "message=${messageId.take(128)} items=${result.itemIds.size} cleaned=$cleaned",
    )
  }

  /** Returns the currently registered beacon of a trusted bridge while this node is offline. */
  fun outboundReplyBeacon(now: Long = nowMillis()): PopopxReverseReplyBeacon? {
    if (networkOnline()) return null
    val stamps = synchronized(stateLock) { lastRegistration.entries.map { it.key to it.value } }
    val candidates = ArrayList<PopopxReverseLocalBeacon>()
    for ((bridgeMeshHex, stamp) in stamps) {
      if (!advanced.isTrustedReverseBridge(bridgeMeshHex)) continue
      val beacon = islandBeacons.active(stamp.beaconId, now) ?: continue
      if (beacon.bridgeMeshPubHex != bridgeMeshHex) continue
      if (!beacon.nonce.contentEquals(stamp.nonce) || beacon.expiresAt != stamp.expiresAt) continue
      if (!PopopxReverseMeshBridgeCodec.isValidPublicKeyBytes(beacon.islandPub)) continue
      candidates += beacon
    }
    return candidates.maxByOrNull { it.issuedAt }?.toReplyBeacon()
  }

  /**
   * True while this node is offline with a live beacon registered to a trusted bridge, i.e. an
   * outbound bridge envelope can carry `reply_beacon` so the remote side can answer back.
   */
  fun hasActiveReverseBridge(now: Long = nowMillis()): Boolean = outboundReplyBeacon(now) != null

  /**
   * One island registration pass: no public network path, a trusted peer observed within 1..5 hops and
   * a delivery header that names a queue (or a validated short link, whose raw link becomes the queue
   * id exactly like iOS' `PopopxMeshReverseIslandRegistry.resolveQueueId`), then a `PPXREV1_REG:`
   * control frame. Refreshed beacons carry a fresh nonce; an already-sent live beacon is not replayed.
   */
  suspend fun tickIsland(engine: PopopxMeshEngine? = engineProvider()): Int {
    val mounted = engine ?: return 0
    if (!mounted.isRunning) return 0
    if (networkOnline()) return 0
    val now = nowMillis()
    val peers = try {
      mounted.peers()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "reverse_tick_peers_failed reason=${e::class.simpleName}")
      return 0
    }
    val islandPub = runCatching { mounted.reverseIslandPublicKey() }.getOrNull() ?: return 0
    if (!PopopxReverseMeshBridgeCodec.isValidPublicKeyBytes(islandPub)) return 0
    var sent = 0
    for (peer in peers) {
      val publicKey = peer.meshPublicKey ?: continue
      if (!PopopxReverseMeshBridgeCodec.isValidPublicKeyBytes(publicKey)) continue
      val meshHex = publicKey.meshHex()
      if (!advanced.isTrustedReverseBridge(meshHex)) continue
      if (effectiveHopCount(peer) !in 1..PopopxReverseMeshBridgeLimits.MESH_HOP_TTL) continue
      val header = runCatching { trustedBridgeHeader(meshHex) }.getOrNull() ?: continue
      if (!header.isValid) continue
      val queueId = trustedBridgeQueueId(header) ?: continue
      val currentStamp = synchronized(stateLock) { lastRegistration[meshHex] }
      val retryDue = currentStamp != null &&
        now - currentStamp.sentAtMillis >= REGISTRATION_RESEND_MILLIS
      val beacon = islandBeacons.ensureBeacon(
        meshHex,
        header.relayAddress,
        queueId,
        now,
        forceRefresh = retryDue,
      ) ?: continue
      val bound = islandBeacons.withIslandIdentity(beacon, islandPub)
      if (!PopopxReverseMeshBridgeCodec.isValidPublicKeyBytes(bound.islandPub)) continue
      if (currentStamp != null &&
        currentStamp.beaconId == bound.beaconId &&
        currentStamp.nonce.contentEquals(bound.nonce) &&
        currentStamp.expiresAt == bound.expiresAt &&
        now - currentStamp.sentAtMillis < REGISTRATION_RESEND_MILLIS
      ) {
        continue
      }
      val frame = PopopxReverseMeshBridgeCodec.encodeRegistration(bound.toRegistration()) ?: continue
      val outcome = try {
        mounted.sendControlText(frame, meshHex, PopopxReverseMeshBridgeLimits.MESH_HOP_TTL)
        true
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "reverse_registration_send_failed peer=${meshHex.take(8)} reason=${e::class.simpleName}")
        false
      }
      if (outcome) {
        synchronized(stateLock) {
          lastRegistration[meshHex] = RegistrationStamp(
            beaconId = bound.beaconId,
            nonce = bound.nonce.copyOf(),
            expiresAt = bound.expiresAt,
            sentAtMillis = now,
          )
        }
        sent += 1
        Log.i(
          "POPOPX_MESH",
          "reverse_registration_sent peer=${meshHex.take(8)} beacon=${bound.beaconId} ttl=${bound.ttlSec}",
        )
      }
    }
    runCatching { registry.prune() }
    runCatching { responderBeacons.prune(now) }
    return sent
  }

  override suspend fun onReverseRegistration(
    senderMeshPublicKeyHex: String,
    frameText: String,
    hopCount: Int,
  ): Boolean {
    val outcome = registry.register(senderMeshPublicKeyHex, frameText)
    return when (outcome) {
      is PopopxReverseRegistrationOutcome.Accepted -> {
        Log.i(
          "POPOPX_MESH",
          "reverse_registration_accepted sender=${outcome.islandMeshPubHex.take(8)} " +
            "beacon=${outcome.beaconId} expires_at=${outcome.expiresAt} hops=$hopCount",
        )
        true
      }
      is PopopxReverseRegistrationOutcome.Rejected -> {
        Log.w(
          "POPOPX_MESH",
          "reverse_registration_rejected sender=${senderMeshPublicKeyHex.take(8)} reason=${outcome.reason}",
        )
        false
      }
    }
  }

  override suspend fun onReverseCarrier(
    senderMeshPublicKeyHex: String,
    envelopeId: String,
    carrierText: String,
    hopCount: Int,
  ): Boolean {
    val carrier = PopopxReverseMeshBridgeCodec.decodeCarrier(carrierText)
    if (carrier == null) {
      Log.w("POPOPX_MESH", "reverse_carrier_rejected reason=invalid_carrier hops=$hopCount")
      return false
    }
    if (envelopeId != carrier.messageId) {
      Log.w("POPOPX_MESH", "reverse_carrier_rejected reason=envelope_id_mismatch message=${carrier.messageId.take(32)}")
      return false
    }
    val now = nowMillis()
    val beacon = islandBeacons.active(carrier.beaconId, now)
    if (beacon == null) {
      Log.w("POPOPX_MESH", "reverse_carrier_rejected reason=unknown_beacon beacon=${carrier.beaconId}")
      return false
    }
    if (beacon.bridgeMeshPubHex != senderMeshPublicKeyHex.trim().lowercase()) {
      Log.w(
        "POPOPX_MESH",
        "reverse_carrier_rejected reason=sender_mismatch beacon=${carrier.beaconId} " +
          "sender=${senderMeshPublicKeyHex.take(8)}",
      )
      return false
    }
    if (!PopopxReverseMeshBridgeCodec.isValidPublicKeyBytes(beacon.islandPub)) {
      Log.w("POPOPX_MESH", "reverse_carrier_rejected reason=unbound_island_key beacon=${carrier.beaconId}")
      return false
    }
    val engine = engineProvider()
    val opened = engine?.openReverseCarrier(carrier.ciphertext, carrier.messageId, carrier.beaconId)
    if (opened == null) {
      Log.w("POPOPX_MESH", "reverse_carrier_rejected reason=auth_failed beacon=${carrier.beaconId}")
      return false
    }
    val contactId = runCatching { contactForSenderKey(opened.senderPublicKey) }.getOrNull()
    if (contactId == null || contactId <= 0L) {
      Log.w("POPOPX_MESH", "reverse_carrier_rejected reason=no_contact sender_key=${opened.senderPublicKey.size}B")
      return false
    }
    if (!dedup.claim(carrier.messageId)) {
      Log.i(
        "POPOPX_MESH",
        "dedup_drop channel=reverse_ble message=${carrier.messageId.take(128)} contact=$contactId",
      )
      return true
    }
    Log.i(
      "POPOPX_MESH",
      "dedup_claim channel=reverse_ble message=${carrier.messageId.take(128)} contact=$contactId",
    )
    val item = PopopxDirectMeshChat.receivedItem(
      text = opened.text,
      messageId = carrier.messageId,
      timestampMillis = now,
    )
    val delivered = try {
      deliverInbound(contactId, item)
    } catch (e: CancellationException) {
      dedup.release(carrier.messageId)
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "reverse_carrier_deliver_error reason=${e::class.simpleName}")
      false
    }
    if (!delivered) {
      dedup.release(carrier.messageId)
      Log.w(
        "POPOPX_MESH",
        "reverse_carrier_deliver_failed contact=$contactId message=${carrier.messageId.take(128)}",
      )
      return false
    }
    Log.i(
      "POPOPX_MESH",
      "reverse_carrier_delivered contact=$contactId message=${carrier.messageId.take(128)} hops=$hopCount",
    )
    try {
      PopopxOfflineMessaging.markPriorSentDelivered(
        contactId = contactId,
        replyAtMs = now,
        nowMs = now,
        store = offlineQueue,
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "reverse_reply_ledger_failed reason=${e::class.simpleName}")
    }
    return true
  }

  override suspend fun onBridgeForwarded(
    messageId: String,
    packetId: String,
    sourceMeshPublicKeyHex: String?,
  ): Boolean {
    val id = messageId.trim()
    if (id.isEmpty()) return false
    val source = sourceMeshPublicKeyHex?.trim()?.lowercase()
    val active = registry.activeIslands()
    val target = active.firstOrNull { it.islandMeshPubHex == source } ?: active.singleOrNull()
    if (target == null) {
      Log.i(
        "POPOPX_MESH",
        "bridge_forward_island_unknown message=${id.take(128)} source=${source?.take(8) ?: "none"} " +
          "active=${active.size}",
      )
      return false
    }
    synchronized(stateLock) {
      forwardedBridgeIslands[id] = target.islandMeshPubHex
      while (forwardedBridgeIslands.size > PopopxReverseMeshBridgeLimits.MAX_REPLAY_ENTRIES) {
        val oldest = forwardedBridgeIslands.keys.firstOrNull() ?: break
        forwardedBridgeIslands.remove(oldest)
      }
    }
    Log.i(
      "POPOPX_MESH",
      "bridge_forward_registered message=${id.take(128)} island=${target.islandMeshPubHex.take(8)} " +
        "source=${source?.take(8) ?: "none"} active=${active.size}",
    )
    return true
  }

  private fun resolveBridgeAckIsland(messageId: String): String? {
    val mapped = synchronized(stateLock) { forwardedBridgeIslands[messageId] }
    if (mapped != null && registry.hasActiveIsland(mapped)) return mapped
    val active = registry.activeIslands()
    return if (active.size == 1) active.single().islandMeshPubHex else null
  }

  /** Advances the local offline ledger and chat bubble from single check to double check. */
  private suspend fun advanceIslandBridgeAck(
    ack: PopopxMeshBridgeAck,
    senderLabel: String,
    hops: Int,
  ): Boolean {
    val now = nowMillis()
    val messageId = ack.ackedMessageId.trim()
    val entry = try {
      withContext(Dispatchers.IO) { offlineQueue.entry(messageId) }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "bridge_ack_ledger_read_failed reason=${e::class.simpleName}")
      null
    }
    if (entry == null || entry.contactId <= 0L) {
      Log.w(
        "POPOPX_MESH",
        "bridge_ack_rejected reason=unknown_message sender=$senderLabel message=${messageId.take(128)}",
      )
      return false
    }
    val ledgerUpdated = try {
      PopopxOfflineMessaging.markDelivered(
        contactId = entry.contactId,
        messageId = entry.messageId,
        nowMs = now,
        store = offlineQueue,
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "bridge_ack_ledger_failed reason=${e::class.simpleName}")
      false
    }
    val statusRefreshed = try {
      onAckDelivered(entry.contactId, entry.messageId) || ledgerUpdated
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "bridge_ack_status_refresh_failed reason=${e::class.simpleName}")
      ledgerUpdated
    }
    synchronized(stateLock) {
      deliveredAckIds.add(messageId)
      while (deliveredAckIds.size > PopopxReverseMeshBridgeLimits.MAX_REPLAY_ENTRIES) {
        val oldest = deliveredAckIds.firstOrNull() ?: break
        deliveredAckIds.remove(oldest)
      }
      deliveredAckState.value = deliveredAckIds.toSet()
    }
    Log.i(
      "POPOPX_MESH",
      "bridge_ack_received sender=$senderLabel message=${messageId.take(128)} " +
        "contact=${entry.contactId} ledger=$ledgerUpdated status_refreshed=$statusRefreshed hops=$hops",
    )
    return true
  }

  override suspend fun onReverseBridgeAck(
    senderMeshPublicKeyHex: String,
    envelopeId: String,
    carrierText: String,
    hopCount: Int,
  ): Boolean {
    val ack = PopopxMeshBridgeAck.decode(carrierText)
    if (ack == null) {
      Log.w("POPOPX_MESH", "bridge_ack_rejected reason=invalid_ack hops=$hopCount")
      return false
    }
    return advanceIslandBridgeAck(ack, senderMeshPublicKeyHex.trim().lowercase().take(8), hopCount)
  }

  override suspend fun onReverseDeliveryAck(senderMeshPublicKeyHex: String, messageId: String) {
    val sender = senderMeshPublicKeyHex.trim().lowercase()
    val key = "$sender\u0000$messageId"
    val pending = synchronized(stateLock) { pendingBridge.remove(key) } ?: return
    val ackText = PopopxReverseMeshBridgeCodec.encodeAck(
      PopopxReverseAck(
        beaconId = pending.beaconId,
        messageId = pending.messageId,
        delivered = true,
      ),
    )
    if (ackText == null) {
      Log.w("POPOPX_MESH", "reverse_ack_encode_failed message=${pending.messageId.take(128)}")
      return
    }
    scope.launch {
      val itemIds = try {
        sendSmpText(pending.responderContactId, ackText)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "reverse_ack_send_failed reason=${e::class.simpleName}")
        emptyList()
      }
      if (itemIds.isNotEmpty()) {
        runCatching { deleteInternal(pending.responderContactId, itemIds) }
      }
      Log.i(
        "POPOPX_MESH",
        "reverse_ack_sent contact=${pending.responderContactId} " +
          "message=${pending.messageId.take(128)} cleaned=${itemIds.isNotEmpty()}",
      )
    }
  }

  /** Bridge side: validates an inbound SMP `PPXBRG1_ACK:` and forwards it over BLE to its island. */
  suspend fun handleInboundSmpBridgeAck(responderContactId: Long, rawText: String): Boolean {
    val ack = PopopxMeshBridgeAck.decode(rawText)
    if (ack == null) {
      Log.w(
        "POPOPX_MESH",
        "bridge_ack_rejected reason=invalid_ack channel=smp contact=$responderContactId",
      )
      return false
    }
    val localAdvanced = advanceIslandBridgeAck(ack, "smp", 0)
    val messageId = ack.ackedMessageId.trim()
    val islandHex = resolveBridgeAckIsland(messageId)
    if (islandHex == null) {
      Log.i(
        "POPOPX_MESH",
        "bridge_ack_forward_skipped reason=no_active_island contact=$responderContactId " +
          "message=${messageId.take(128)} local=$localAdvanced",
      )
      return localAdvanced
    }
    val engine = engineProvider()
    if (engine == null) {
      Log.w("POPOPX_MESH", "bridge_ack_rejected reason=engine_unavailable channel=smp")
      return localAdvanced
    }
    val sent = try {
      engine.sendReverseBridgeAck(rawText, islandHex)
      true
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "bridge_ack_forward_failed reason=${e::class.simpleName} message=${messageId.take(128)}",
      )
      false
    }
    if (!sent) return localAdvanced
    Log.i(
      "POPOPX_MESH",
      "bridge_ack_forwarded contact=$responderContactId island=${islandHex.take(8)} " +
        "message=${messageId.take(128)} local=$localAdvanced " +
        "hop_ttl=${PopopxReverseMeshBridgeLimits.MESH_HOP_TTL}",
    )
    return true
  }

  /** Bridge side: validates an inbound SMP `PPXREV1:` carrier and injects it into the mesh for the island. */
  suspend fun handleInboundSmpCarrier(responderContactId: Long, rawText: String): Boolean {
    val carrier = PopopxReverseMeshBridgeCodec.decodeCarrier(rawText)
    if (carrier == null) {
      Log.w("POPOPX_MESH", "reverse_carrier_rejected reason=invalid_carrier channel=smp")
      return false
    }
    val now = nowMillis()
    val outcome = registry.admitCarrier(rawText, now)
    if (outcome !is PopopxReverseCarrierOutcome.Accepted) {
      val reason = (outcome as? PopopxReverseCarrierOutcome.Rejected)?.reason ?: "rejected"
      Log.w(
        "POPOPX_MESH",
        "reverse_carrier_rejected reason=$reason channel=smp beacon=${carrier.beaconId}",
      )
      return false
    }
    val engine = engineProvider()
    if (engine == null) {
      Log.w("POPOPX_MESH", "reverse_carrier_rejected reason=engine_unavailable channel=smp")
      return false
    }
    val sent = try {
      engine.sendReverseCarrier(rawText, carrier.messageId, outcome.islandMeshPubHex)
      true
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "reverse_carrier_forward_failed reason=${e::class.simpleName} message=${carrier.messageId.take(128)}",
      )
      false
    }
    if (!sent) return false
    val key = "${outcome.islandMeshPubHex}\u0000${carrier.messageId}"
    synchronized(stateLock) {
      pendingBridge[key] = PendingBridge(
        messageId = carrier.messageId,
        beaconId = carrier.beaconId,
        islandMeshPubHex = outcome.islandMeshPubHex,
        responderContactId = responderContactId,
        carrierText = rawText,
        recordedAtMillis = now,
      )
      while (pendingBridge.size > PopopxReverseMeshBridgeLimits.MAX_REPLAY_ENTRIES) {
        val oldest = pendingBridge.keys.firstOrNull() ?: break
        pendingBridge.remove(oldest)
      }
    }
    Log.i(
      "POPOPX_MESH",
      "reverse_carrier_forwarded contact=$responderContactId island=${outcome.islandMeshPubHex.take(8)} " +
        "message=${carrier.messageId.take(128)} hop_ttl=${PopopxReverseMeshBridgeLimits.MESH_HOP_TTL}",
    )
    scheduleBridgeAckRetry(key)
    return true
  }

  /**
   * Re-forwards a reverse carrier that has not been acknowledged yet. The BLE leg is single-shot and
   * one-way silent while a peer's GATT database is being rebuilt: the island may authenticate the
   * carrier while its acknowledgement notification never lands here. The island answers a replayed
   * carrier with another ack, so a bounded retry is the bridge-side recovery for that loss.
   */
  private fun scheduleBridgeAckRetry(key: String) {
    if (reverseAckRetryDelayMillis <= 0L || reverseAckMaxRetries <= 0) return
    scope.launch {
      repeat(reverseAckMaxRetries) { index ->
        delay(reverseAckRetryDelayMillis)
        val pending = synchronized(stateLock) { pendingBridge[key] } ?: return@launch
        val engine = engineProvider()
        if (engine != null) {
          try {
            engine.sendReverseCarrier(pending.carrierText, pending.messageId, pending.islandMeshPubHex)
            Log.i(
              "POPOPX_MESH",
              "reverse_carrier_retry contact=${pending.responderContactId} " +
                "island=${pending.islandMeshPubHex.take(8)} message=${pending.messageId.take(128)} " +
                "attempt=${index + 1} sent=true",
            )
          } catch (e: CancellationException) {
            throw e
          } catch (e: Throwable) {
            Log.w(
              "POPOPX_MESH",
              "reverse_carrier_retry contact=${pending.responderContactId} " +
                "message=${pending.messageId.take(128)} attempt=${index + 1} sent=false " +
                "reason=${e::class.simpleName}",
            )
          }
        }
      }
      delay(reverseAckRetryDelayMillis)
      val exhausted = synchronized(stateLock) { pendingBridge.remove(key) }
      if (exhausted != null) {
        Log.w(
          "POPOPX_MESH",
          "reverse_carrier_retry_exhausted contact=${exhausted.responderContactId} " +
            "message=${exhausted.messageId.take(128)} attempts=$reverseAckMaxRetries",
        )
      }
    }
  }

  /** Responder side: marks a pending reverse carrier delivered and cleans its transport rows again. */
  suspend fun handleInboundSmpAck(contactId: Long, rawText: String): Boolean {
    val ack = PopopxReverseMeshBridgeCodec.decodeAck(rawText)
    if (ack == null || !ack.delivered) {
      Log.w("POPOPX_MESH", "reverse_ack_rejected reason=invalid_ack contact=$contactId")
      return false
    }
    val key = "${ack.beaconId}\u0000${ack.messageId}"
    val pending = synchronized(stateLock) { pendingResponder[key] }
    if (pending == null) {
      Log.i("POPOPX_MESH", "reverse_ack_unknown message=${ack.messageId.take(128)} contact=$contactId")
      return false
    }
    if (contactId > 0L && contactId != pending.contactId && contactId != pending.targetContactId) {
      Log.w(
        "POPOPX_MESH",
        "reverse_ack_rejected reason=contact_mismatch message=${ack.messageId.take(128)} " +
          "contact=$contactId expected_transport=${pending.contactId} expected_target=${pending.targetContactId}",
      )
      return false
    }
    val deliveredId = ack.messageId.trim()
    synchronized(stateLock) {
      pendingResponder.remove(key)
      deliveredAckIds.add(deliveredId)
      while (deliveredAckIds.size > PopopxReverseMeshBridgeLimits.MAX_REPLAY_ENTRIES) {
        val oldest = deliveredAckIds.firstOrNull() ?: break
        deliveredAckIds.remove(oldest)
      }
      deliveredAckState.value = deliveredAckIds.toSet()
    }
    val cleaned = if (pending.itemIds.isEmpty()) {
      true
    } else {
      try {
        deleteInternal(pending.contactId, pending.itemIds)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "reverse_ack_cleanup_failed reason=${e::class.simpleName}")
        false
      }
    }
    val targetContactId = pending.targetContactId.takeIf { it > 0L } ?: pending.contactId
    val ledgerUpdated = try {
      PopopxOfflineMessaging.markDelivered(targetContactId, deliveredId, store = offlineQueue)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "reverse_ack_ledger_failed reason=${e::class.simpleName}")
      false
    }
    val statusRefreshed = try {
      onAckDelivered(targetContactId, deliveredId) || ledgerUpdated
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "reverse_ack_status_refresh_failed reason=${e::class.simpleName}")
      ledgerUpdated
    }
    Log.i(
      "POPOPX_MESH",
      "reverse_ack_received target=$targetContactId contact=${pending.contactId} " +
        "message=${ack.messageId.take(128)} beacon=${ack.beaconId} cleaned=$cleaned " +
        "status_refreshed=$statusRefreshed",
    )
    return true
  }

  /**
   * Sends the reverse carrier with the core-generated reply shared id. Returns false without touching
   * the normal send path whenever there is no unexpired beacon or no contact for the beacon queue.
   */
  suspend fun sendReverseReply(
    engine: PopopxMeshEngine,
    contactId: Long,
    messageId: String,
    text: String,
  ): Boolean {
    if (contactId <= 0L) return false
    val id = messageId.trim()
    if (!PopopxReverseMeshBridgeCodec.isValidMessageId(id)) {
      Log.w("POPOPX_MESH", "reverse_reply_skipped reason=invalid_message_id")
      return false
    }
    if (!networkOnline()) {
      Log.i("POPOPX_MESH", "reverse_reply_skipped reason=offline message=${id.take(128)}")
      return false
    }
    val now = nowMillis()
    val beacon = responderBeacons.active(contactId, now) ?: return false
    if (!PopopxReverseMeshBridgeCodec.isValidPublicKeyBytes(beacon.islandPub)) return false
    val ciphertext = engine.sealReverseCarrier(id, beacon.beaconId, text, beacon.islandPub)
    if (ciphertext == null || ciphertext.isEmpty() ||
      ciphertext.size > PopopxReverseMeshBridgeLimits.MAX_CIPHERTEXT_BYTES
    ) {
      Log.w("POPOPX_MESH", "reverse_reply_skipped reason=seal_failed message=${id.take(128)}")
      return false
    }
    val carrierText = PopopxReverseMeshBridgeCodec.encodeCarrier(
      PopopxReverseCarrier(
        beaconId = beacon.beaconId,
        messageId = id,
        packetId = id,
        ciphertext = ciphertext,
      ),
    )
    if (carrierText == null) {
      Log.w("POPOPX_MESH", "reverse_reply_skipped reason=carrier_encode_failed message=${id.take(128)}")
      return false
    }
    val result = try {
      if (sendReverseCarrier != null) {
        sendReverseCarrier.invoke(beacon, carrierText)
      } else {
        resolveAndSendReverseCarrier(beacon, carrierText, contactId)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "reverse_reply_send_failed reason=${e::class.simpleName}")
      null
    }
    if (result == null || result.itemIds.isEmpty()) {
      Log.i(
        "POPOPX_MESH",
        "reverse_carrier_delivery_unavailable beacon=${beacon.beaconId} message=${id.take(128)}",
      )
      return false
    }
    val key = "${beacon.beaconId}\u0000$id"
    synchronized(stateLock) {
      pendingResponder[key] = PendingResponder(
        contactId = result.contactId,
        targetContactId = contactId,
        beaconId = beacon.beaconId,
        messageId = id,
        itemIds = result.itemIds.toList(),
      )
      while (pendingResponder.size > PopopxReverseMeshBridgeLimits.MAX_REPLAY_ENTRIES) {
        val oldest = pendingResponder.keys.firstOrNull() ?: break
        pendingResponder.remove(oldest)
      }
    }
    val cleaned = try {
      deleteInternal(result.contactId, result.itemIds)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "reverse_reply_cleanup_failed reason=${e::class.simpleName}")
      false
    }
    Log.i(
      "POPOPX_MESH",
      "reverse_carrier_sent target=$contactId contact=${result.contactId} beacon=${beacon.beaconId} " +
        "message=${id.take(128)} items=${result.itemIds.size} cleaned=$cleaned",
    )
    try {
      PopopxOfflineMessaging.markBleSent(id, viaBridge = true, store = offlineQueue)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "reverse_reply_ledger_failed reason=${e::class.simpleName}")
    }
    return true
  }

  /** Launch point for a normal reply that must never wait on or fail because of the reverse leg. */
  fun onNormalReplySent(contactId: Long, messageId: String, text: String): Boolean {
    val id = messageId.trim()
    if (id.isEmpty()) return false
    val beacon = responderBeacons.active(contactId, nowMillis()) ?: return false
    val engine = engineProvider() ?: return false
    scope.launch {
      try {
        sendReverseReply(engine, contactId, id, text)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "reverse_reply_failed reason=${e::class.simpleName}")
      }
    }
    return beacon.isUnexpired(nowMillis())
  }

  /**
   * Decoupled reply path: used when the primary SMP send failed (e.g. `contactNotReady`) while an
   * unexpired reply beacon is cached. The carrier goes out through the trusted-bridge queue on its
   * own, with a fresh message id, so the remote island can still receive and ACK the reply.
   */
  suspend fun deliverReverseReply(contactId: Long, messageId: String, text: String): Boolean {
    if (contactId <= 0L) return false
    val engine = engineProvider() ?: run {
      Log.i("POPOPX_MESH", "reverse_reply_skipped reason=engine_unavailable contact=$contactId")
      return false
    }
    return try {
      sendReverseReply(engine, contactId, messageId, text)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "reverse_reply_failed reason=${e::class.simpleName}")
      false
    }
  }

  private suspend fun resolveAndSendReverseCarrier(
    beacon: PopopxReverseReplyBeacon,
    carrierText: String,
    fallbackContactId: Long? = null,
  ): PopopxReverseSmpSendResult? {
    val now = nowMillis()
    val candidates = ArrayList<Long>()
    fun offer(contactId: Long?) {
      if (contactId != null && contactId > 0L && contactId !in candidates) candidates += contactId
    }
    // Priority: the chat being replied to and every contact that cached this beacon — a linkless
    // direct chat is still a live SMP channel and must never be dropped for lacking a contactLink —
    // then the link-resolved candidates; the first one that accepts the carrier wins.
    // A relay contact that delivered this beacon's carrier goes first so a reply from the original
    // sender's chat travels back through the bridge instead of addressing the offline island.
    val relayContactId = synchronized(stateLock) { bridgeRelayContacts[beacon.beaconId] }
    relayContactId?.takeIf { knownContactId(it, now) }?.let { offer(it) }
    offer(fallbackContactId?.takeIf { knownContactId(it, now) })
    for (contactId in responderBeacons.contactIdsForBeacon(beacon.beaconId, now)) {
      if (knownContactId(contactId, now)) offer(contactId)
    }
    for (candidate in contactIdsForBeacon(beacon)) offer(candidate)
    if (candidates.isEmpty()) return null
    Log.i(
      "POPOPX_MESH",
      "reverse_carrier_resolve beacon=${beacon.beaconId} candidates=${candidates.joinToString(",")}",
    )
    for (contactId in candidates) {
      val itemIds = try {
        sendSmpText(contactId, carrierText)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "reverse_carrier_send_error contact=$contactId reason=${e::class.simpleName}")
        emptyList()
      }
      if (itemIds.isNotEmpty()) return PopopxReverseSmpSendResult(contactId, itemIds)
      Log.i(
        "POPOPX_MESH",
        "reverse_carrier_candidate_unavailable contact=$contactId beacon=${beacon.beaconId}",
      )
    }
    return null
  }

  private fun contactIdsForBeacon(beacon: PopopxReverseReplyBeacon): List<Long> {
    val targetRelay = beacon.relayAddress.trim()
    val targetQueue = beacon.queueId.trim()
    if (targetRelay.isEmpty() || targetQueue.isEmpty()) return emptyList()
    val list = contacts()
    val matches = ArrayList<Long>()
    for (contact in list) {
      if (contact.contactLink?.trim() == targetQueue && contact.contactId !in matches) {
        matches += contact.contactId
      }
    }
    for (contact in list) {
      if (contact.contactId in matches) continue
      val link = contact.contactLink?.trim().orEmpty()
      if (link.isEmpty()) continue
      val header = PopopxMeshBridgeHeaderBuilder.header(link) ?: continue
      if (header.relayAddress.trim() != targetRelay) continue
      val queue = header.queueID?.trim()
      if (queue == targetQueue || queue == null && isEquivalentContactLink(link, targetQueue)) {
        matches += contact.contactId
      }
    }
    return matches
  }

  private fun knownContactId(contactId: Long, now: Long = nowMillis()): Boolean {
    if (contactId <= 0L) return false
    if (contacts().any { it.contactId == contactId }) return true
    if (contactId in directContactIds()) return true
    return responderBeacons.active(contactId, now) != null
  }

  private fun isEquivalentContactLink(left: String, right: String): Boolean {
    val normalizedLeft = normalizeShortContactLink(left) ?: return false
    val normalizedRight = normalizeShortContactLink(right) ?: return false
    return normalizedLeft == normalizedRight
  }

  private fun normalizeShortContactLink(value: String): String? {
    val relay = PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(value) ?: return null
    val hash = value.indexOf('#')
    if (hash < 0) return null
    val afterHash = value.substring(hash + 1)
    val query = afterHash.indexOf('?')
    val key = if (query < 0) afterHash else afterHash.substring(0, query)
    if (key.isEmpty()) return null
    return "$relay#$key"
  }

  companion object {
    private const val TICK_INTERVAL_MILLIS: Long = 15_000L
    private const val REGISTRATION_RESEND_MILLIS: Long = 60_000L
    private const val REVERSE_ACK_RETRY_DELAY_MILLIS: Long = 4_000L
    private const val REVERSE_ACK_MAX_RETRIES: Int = 6

    fun effectiveHopCount(peer: PopopxMeshPeer): Int = when {
      peer.hopCount > 0 -> peer.hopCount
      peer.isDirect -> 1
      else -> 0
    }

    private fun productionTrustedBridgeHeader(meshHex: String): PopopxMeshSMPDeliveryHeader? {
      val key = meshHex.trim().lowercase()
      if (key.length != 64 || key.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
      val publicKey = key.meshHexToBytes() ?: return null
      if (!PopopxReverseMeshBridgeCodec.isValidPublicKeyBytes(publicKey)) return null
      val fingerprint = PopopxMeshIdentity.fingerprintHex(publicKey)
      val links = runCatching {
        PopopxMeshContactLinkStore(PopopxMeshSecretStore()).forFingerprint(fingerprint)
      }.getOrDefault(emptyList()).sortedByDescending { it.updatedAtMillis }
      if (links.isEmpty()) return null
      val contactsById = runCatching {
        PopopxMeshBridgeProductionDelivery.productionContacts().associateBy { it.contactId }
      }.getOrDefault(emptyMap())
      for (link in links) {
        val contactLink = contactsById[link.contactId]?.contactLink
        val headers = listOfNotNull(
          PopopxMeshBridgeHeaderBuilder.header(contactLink),
          PopopxMeshBridgeHeaderBuilder.header(link.smpIdentity),
        )
        headers.firstOrNull { it.isValid && trustedBridgeQueueId(it) != null }?.let { return it }
      }
      return null
    }

    /**
     * Resolves the registration queue id the same way iOS' `PopopxMeshReverseIslandRegistry.resolveQueueId`
     * does: an explicit queue id, then the relay path, then the raw short link stored as `recipient_key`.
     */
    internal fun trustedBridgeQueueId(header: PopopxMeshSMPDeliveryHeader): String? {
      val derived = header.queueID
        ?: PopopxMeshBridgeHeaderBuilder.queueID(header.relayAddress)
        ?: header.recipientKey.trim().takeIf {
          PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(it) != null
        }
      val queueId = derived?.trim() ?: return null
      if (queueId.isEmpty() ||
        queueId.encodeToByteArray().size > PopopxReverseMeshBridgeLimits.MAX_QUEUE_ID_BYTES
      ) return null
      return queueId
    }

    private fun productionContactForSenderKey(publicKey: ByteArray): Long? {
      if (!PopopxReverseMeshBridgeCodec.isValidPublicKeyBytes(publicKey)) return null
      val fingerprint = PopopxMeshIdentity.fingerprintHex(publicKey)
      val links = runCatching {
        PopopxMeshContactLinkStore(PopopxMeshSecretStore()).forFingerprint(fingerprint)
      }.getOrDefault(emptyList()).sortedByDescending { it.updatedAtMillis }
      if (links.isEmpty()) return null
      val contactIds = runCatching {
        PopopxMeshBridgeProductionDelivery.productionContacts().map { it.contactId }.toSet()
      }.getOrDefault(emptySet())
      return links.firstOrNull { it.contactId in contactIds }?.contactId
        ?: links.firstOrNull()?.contactId
    }

    val shared: PopopxReverseMeshRuntime by lazy {
      PopopxReverseMeshRuntime(
        networkOnline = { PopopxDirectMeshChat.networkOnline(ChatModel.networkInfo.value) },
        contacts = { PopopxMeshBridgeProductionDelivery.productionContacts() },
        directContactIds = { PopopxMeshBridgeProductionDelivery.productionDirectContactIds() },
        trustedBridgeHeader = ::productionTrustedBridgeHeader,
        contactForSenderKey = ::productionContactForSenderKey,
        sendSmpText = { contactId, text ->
          PopopxMeshBridgeProductionDelivery.sendTextToContact(contactId, text)
        },
        deleteInternal = { contactId, itemIds ->
          PopopxMeshBridgeProductionDelivery.deleteInternalItems(contactId, itemIds)
        },
        deliverInbound = { contactId, item ->
          PopopxDirectMeshIngress.deliverToChatModel(contactId, item)
        },
        engineProvider = { PopopxMeshKillSwitch.shared.engine() },
        resolveBridgeSender = { key ->
          PopopxMeshBridgeProductionDelivery.productionBridgeSenderContact(key)
        },
        bridgeSenderNickname = { key ->
          PopopxMeshBridgeProductionDelivery.productionBridgeSenderNickname(key)
        },
        ensureBridgeIncomingChat = { senderHex, label, remoteHostId ->
          PopopxMeshBridgeProductionDelivery.ensureBridgeIncomingChat(senderHex, label, remoteHostId)
        },
        syntheticInbox = PopopxSyntheticInboxStore.shared,
        onAckDelivered = { targetContactId, messageId ->
          PopopxMeshBridgeProductionDelivery.applyReverseAckDelivered(targetContactId, messageId)
        },
      )
    }
  }
}
