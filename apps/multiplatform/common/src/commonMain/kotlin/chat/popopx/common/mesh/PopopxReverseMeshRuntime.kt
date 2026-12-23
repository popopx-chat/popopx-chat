package chat.popopx.common.mesh

import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.ChatModel
import chat.popopx.common.platform.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.util.UUID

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
    if (!beacon.isStructurallyValid) return false
    return synchronized(lock) {
      pruneLocked(now)
      val existing = byContact[contactId]
      if (existing != null && existing.expiresAt > now) {
        if (existing.beaconId == beacon.beaconId &&
          existing.islandPub.contentEquals(beacon.islandPub) &&
          existing.expiresAt >= beacon.expiresAt &&
          existing.relayAddress == beacon.relayAddress &&
          existing.queueId == beacon.queueId &&
          existing.fullInvitationLink == beacon.fullInvitationLink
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
  private val sendCarrierSmpText: suspend (Long, String) -> List<Long> = { contactId, text ->
    sendSmpText(contactId, text)
  },
  private val isCarrierContactUsable: (Long) -> Boolean = { true },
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
  val blindIsland: PopopxMeshBlindRelayIsland = PopopxMeshBlindRelayIsland(
    admissionProvider = { advanced.admitsReverseBeaconRegistrant(it) },
    nowMillis = nowMillis,
  ),
  val blindBridge: PopopxMeshBlindRelayBridge = PopopxMeshBlindRelayBridge(registry, nowMillis = nowMillis),
  private val ownReturnHeader: suspend () -> PopopxMeshSMPDeliveryHeader? = { null },
  private val anonymousTransport: PopopxAnonymousSMPTransport = PopopxAnonymousSMPTransport.shared,
  private val mintReplyQueue: (suspend (String, Long) -> PopopxBlindRelayMintedQueue?)? = null,
  private val releaseReplyQueue: suspend (String) -> Boolean = { false },
  private val pruneBlindReplyQueues: suspend (Long) -> Unit = {},
  private val clearBlindReplyQueues: () -> Unit = {},
  private val bindBlindReplyContact: (Long, String) -> Unit = { _, _ -> },
  private val bindBridgeSenderKey: (Long, String) -> Unit = { _, _ -> },
  private val cleanupBridgeTempContact: suspend (Long, String) -> Boolean = { _, _ -> false },
  private val relaySentLedger: PopopxMeshRelaySentLedger = PopopxMeshRelaySentLedger.shared,
  private val relayContactsStore: PopopxMeshRelayContactsStore = PopopxMeshRelayContactsStore.shared,
  private val isAnonymousRelayContact: (Long) -> Boolean = { _ -> true },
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

  private data class PendingBridgeAck(
    val beacon: PopopxReverseReplyBeacon,
    val relayContactId: Long,
    val targetContactId: Long,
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
  private val pendingBridgeAcks = LinkedHashMap<String, PendingBridgeAck>()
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
    runCatching { blindIsland.reset() }
    runCatching { blindBridge.reset() }
    try {
      clearBlindReplyQueues()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "reverse_clear_blind_reply_queues_failed reason=${e::class.simpleName}")
    }
    synchronized(stateLock) {
      pendingBridge.clear()
      pendingResponder.clear()
      pendingBridgeAcks.clear()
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
    syncRelayContactMark(relayContactId, "beacon=$beaconId")
  }

  /**
   * Only anonymous relay legs are hidden through the persisted relay store. An established friend
   * chat that relays a carrier for someone else must stay visible; if an older build marked it as a
   * relay contact, the mark is cleared on the next carrier.
   */
  private fun syncRelayContactMark(relayContactId: Long, detail: String) {
    if (relayContactId <= 0L) return
    if (isAnonymousRelayContact(relayContactId)) {
      if (relayContactsStore.mark(relayContactId)) {
        Log.i("POPOPX_MESH", "relay_contact_marked contact=$relayContactId $detail")
      }
      return
    }
    if (relayContactsStore.remove(relayContactId)) {
      Log.i("POPOPX_MESH", "relay_contact_unmarked contact=$relayContactId $detail")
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
    sharedMsgId: String? = null,
  ): PopopxBridgeInboundOutcome? {
    val id = messageId.trim()
    if (id.isEmpty()) return null
    val wireId = PopopxReverseMeshBridgeCodec.isValidMessageIdValue(sharedMsgId)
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
    if (!dedup.claim(id, alsoId = wireId)) {
      Log.i(
        "POPOPX_MESH",
        "dedup_drop channel=bridge message=${id.take(128)} relay=$relayContactId",
      )
      retryPendingBridgeAck(id, relayContactId, payload.replyBeacon, now)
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
      if (!standalone) {
        try {
          bindBridgeSenderKey(target, senderHex)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          Log.w("POPOPX_MESH", "bridge_sender_key_bind_failed reason=${e::class.simpleName}")
        }
      }
      if (relayContactId > 0L && relayContactId != target) {
        syncRelayContactMark(relayContactId, "source=bridge_inbound")
      }
      val beacon = payload.replyBeacon
      var observedBeacon: PopopxReverseReplyBeacon? = null
      if (beacon != null) {
        if (beacon.isUnexpired(now)) {
          val observed = observeReplyBeacon(target, beacon, now)
          if (observed) {
            if (relayContactId > 0L) {
              recordBridgeRelayContact(beacon.beaconId, relayContactId)
            }
            PopopxBridgeIncomingChats.recordReplyBeacon(target, beacon.expiresAt)
            if (relayContactId > 0L) {
              PopopxBridgeIncomingChats.recordRelayContact(target, relayContactId, beacon.beaconId)
            }
            if (relayContactId > 0L) {
              Log.i(
                "POPOPX_MESH",
                "reverse_reply_route_mapped contact=$target relay=$relayContactId " +
                  "beacon=${beacon.beaconId} standalone=${if (standalone) 1 else 0}",
              )
            }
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
        sharedMsgId = wireId ?: id,
        text = payload.text,
        routedContactId = target,
        receivedAtMs = now,
        senderMeshPublicKeyHex = senderHex,
        messageId = id,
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
          persisted = runCatching {
            inbox.containsMatching(id) || (wireId != null && inbox.containsMatching(wireId))
          }.getOrDefault(false)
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
        if (sendBridgeAck(ackBeacon, id, relayContactId, target)) {
          forgetPendingBridgeAck(id)
        } else {
          rememberPendingBridgeAck(id, PendingBridgeAck(ackBeacon, relayContactId, target))
        }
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

  private fun rememberPendingBridgeAck(messageId: String, entry: PendingBridgeAck) {
    synchronized(stateLock) {
      pendingBridgeAcks.remove(messageId)
      pendingBridgeAcks[messageId] = entry
      while (pendingBridgeAcks.size > PopopxReverseMeshBridgeLimits.MAX_REPLAY_ENTRIES) {
        val oldest = pendingBridgeAcks.keys.firstOrNull() ?: break
        pendingBridgeAcks.remove(oldest)
      }
    }
  }

  private fun forgetPendingBridgeAck(messageId: String) {
    synchronized(stateLock) { pendingBridgeAcks.remove(messageId) }
  }

  /**
   * A duplicate carrier is the only proof that the relay connection is now writable: the first
   * copy can arrive before the anonymous inbound contact is send-ready, and its ACK attempt then
   * fails. Retrying here lets the offline island advance from single to double check.
   */
  private suspend fun retryPendingBridgeAck(
    messageId: String,
    relayContactId: Long,
    freshBeacon: PopopxReverseReplyBeacon?,
    now: Long,
  ) {
    val pending = synchronized(stateLock) { pendingBridgeAcks[messageId] } ?: return
    val relay = relayContactId.takeIf { it > 0L } ?: pending.relayContactId
    val beacon = freshBeacon?.takeIf { it.isUnexpired(now) } ?: pending.beacon
    val updated = pending.copy(beacon = beacon, relayContactId = relay)
    if (relay <= 0L || !isCarrierContactUsable(relay)) {
      rememberPendingBridgeAck(messageId, updated)
      Log.i(
        "POPOPX_MESH",
        "bridge_ack_retry_deferred message=${messageId.take(128)} relay=$relay " +
          "target=${pending.targetContactId}",
      )
      return
    }
    Log.i(
      "POPOPX_MESH",
      "bridge_ack_retry message=${messageId.take(128)} relay=$relay target=${pending.targetContactId}",
    )
    if (sendBridgeAck(beacon, messageId, relay, pending.targetContactId)) {
      forgetPendingBridgeAck(messageId)
      if (freshBeacon != null && freshBeacon.beaconId == beacon.beaconId) {
        recordBridgeRelayContact(beacon.beaconId, relay)
        PopopxBridgeIncomingChats.recordRelayContact(pending.targetContactId, relay, beacon.beaconId)
      }
      return
    }
    rememberPendingBridgeAck(messageId, updated)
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
  ): Boolean {
    val ack = PopopxMeshBridgeAck.of(messageId)
    val ackText = ack?.encodedText()
    if (ackText == null) {
      Log.w("POPOPX_MESH", "bridge_ack_encode_failed message=${messageId.take(128)} beacon=${beacon.beaconId}")
      return false
    }
    val result = try {
      if (sendReverseCarrier != null) {
        sendReverseCarrier.invoke(beacon, ackText)
      } else {
        resolveAndSendReverseCarrier(beacon, ackText, incomingRelayContactId = relayContactId.takeIf { it > 0L })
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
      val header = beacon.deliveryHeader
      if (header != null) {
        val anonymous = try {
          anonymousTransport.deliver(ackText, header)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          Log.w("POPOPX_MESH", "bridge_ack_anonymous_error reason=${e::class.simpleName}")
          Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
        }
        anonymous.fold(
          onSuccess = { relayReference ->
            Log.i(
              "POPOPX_MESH",
              "bridge_ack_sent target=$targetContactId relay=0 beacon=${beacon.beaconId} " +
                "message=${messageId.take(128)} items=1 cleaned=true anonymous=1 relay_ref=$relayReference",
            )
          },
          onFailure = { error ->
            Log.i(
              "POPOPX_MESH",
              "bridge_ack_delivery_unavailable relay=$relayContactId target=$targetContactId " +
                "beacon=${beacon.beaconId} message=${messageId.take(128)} " +
                "anonymous_error=${(error as? PopopxMeshBridgeError)?.code ?: error::class.simpleName}",
            )
          },
        )
        return anonymous.isSuccess
      }
      Log.i(
        "POPOPX_MESH",
        "bridge_ack_delivery_unavailable relay=$relayContactId target=$targetContactId " +
          "beacon=${beacon.beaconId} message=${messageId.take(128)}",
      )
      return false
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
    return true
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
    val trusted = candidates.maxByOrNull { it.issuedAt }?.toReplyBeacon()
    if (trusted != null) return trusted
    return runCatching { blindIsland.replyBeacon(forBridgeMeshPublicKeyHex = null, now = now) }.getOrNull()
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
    try {
      pruneBlindReplyQueues(nowMillis())
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "reverse_prune_blind_reply_queues_failed reason=${e::class.simpleName}")
    }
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
      if (!advanced.isTrustedReverseBridge(meshHex)) {
        if (registerAnonymousIsland(mounted, meshHex, peer, now)) sent += 1
        continue
      }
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

  private suspend fun registerAnonymousIsland(
    engine: PopopxMeshEngine,
    bridgeHex: String,
    peer: PopopxMeshPeer,
    now: Long,
  ): Boolean {
    if (!advanced.allowAnonymousBlindRelay()) return false
    if (!advanced.admitsReverseBeaconRegistrant(bridgeHex)) return false
    val hops = effectiveHopCount(peer)
    if (hops !in 1..PopopxReverseMeshBridgeLimits.MESH_HOP_TTL) return false
    if (!blindIsland.shouldRegisterOrRefresh(bridgeHex, now)) return false
    val identity = runCatching { engine.reverseIslandIdentity() }.getOrNull()
    if (identity == null) {
      Log.w("POPOPX_MESH", "PPXREV1_REG: anonymous beacon issue failed bridge=${bridgeHex.take(8)} reason=no_identity")
      return false
    }
    val bundle = blindIsland.prepareAnonymousRegistration(
      bridgeMeshPublicKeyHex = bridgeHex,
      islandIdentity = identity,
      now = now,
    ).getOrElse { error ->
      val reason = (error as? PopopxMeshReverseException)?.error?.code ?: error::class.simpleName ?: "internal_error"
      Log.w(
        "POPOPX_MESH",
        "PPXREV1_REG: anonymous beacon issue failed bridge=${bridgeHex.take(8)} reason=$reason",
      )
      return false
    }
    val frame = PopopxMeshControlFrame.ReverseBeaconRegistration(bundle.registrationPayload)
    val sent = try {
      engine.sendControl(frame, bridgeHex)
      true
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      blindIsland.discardBeacon(bundle.beaconId)
      Log.w(
        "POPOPX_MESH",
        "PPXREV1_REG: anonymous send failed bridge=${bridgeHex.take(8)} reason=${e::class.simpleName}",
      )
      false
    }
    if (sent) {
      Log.i(
        "POPOPX_MESH",
        "PPXREV1_REG: sent anonymous beacon=${bundle.beaconId} bridge=${bridgeHex.take(8)} " +
          "hops=$hops expires_at=${bundle.expiresAtMs}",
      )
    }
    return sent
  }

  override suspend fun onReverseRegistration(
    senderMeshPublicKeyHex: String,
    frameText: String,
    hopCount: Int,
  ): Boolean {
    val mint = mintReplyQueue
    if (mint != null) {
      return registerIslandWithMintedReplyQueue(senderMeshPublicKeyHex, frameText, hopCount, mint)
    }
    val returnHeader = try {
      ownReturnHeader()?.takeIf { it.isValid }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "reverse_own_header_failed reason=${e::class.simpleName}")
      null
    }
    if (returnHeader != null) {
      val now = nowMillis()
      val result = blindBridge.registerIsland(frameText, senderMeshPublicKeyHex, returnHeader, now)
      return result.fold(
        onSuccess = { grant ->
          val payload = grant.encodedPayload()
          val senderKey = PopopxReverseMeshBridgeCodec.canonicalMeshPublicKeyHex(senderMeshPublicKeyHex)
          val engine = engineProvider()
          if (payload != null && senderKey != null && engine != null) {
            try {
              engine.sendControl(PopopxMeshControlFrame.ReverseBeaconGrant(payload), senderKey)
              Log.i(
                "POPOPX_MESH",
                "PPXREV1_REG: anonymous grant beacon=${grant.beaconId} island=${senderKey.take(8)} " +
                  "expires_at=${grant.replyBeacon.expiresAt}",
              )
            } catch (e: CancellationException) {
              throw e
            } catch (e: Throwable) {
              Log.w(
                "POPOPX_MESH",
                "PPXREV1_REG: grant send failed beacon=${grant.beaconId} island=${senderKey.take(8)} " +
                  "reason=${e::class.simpleName}",
              )
              sendRegistrationNack(senderKey, grant.beaconId, "grant_send_failed")
            }
          } else {
            Log.w("POPOPX_MESH", "PPXREV1_REG: grant skipped beacon=${grant.beaconId} reason=no_return_header")
            sendRegistrationNack(senderMeshPublicKeyHex, grant.beaconId, "grant_unavailable")
          }
          Log.i(
            "POPOPX_MESH",
            "reverse_registration_accepted sender=${senderKey?.take(8) ?: senderMeshPublicKeyHex.take(8)} " +
              "beacon=${grant.beaconId} expires_at=${grant.replyBeacon.expiresAt} hops=$hopCount anonymous=1",
          )
          true
        },
        onFailure = { error ->
          val reason = (error as? PopopxMeshReverseException)?.error?.code ?: error::class.simpleName ?: "internal_error"
          Log.w(
            "POPOPX_MESH",
            "reverse_registration_rejected sender=${senderMeshPublicKeyHex.take(8)} reason=$reason",
          )
          sendRegistrationNack(senderMeshPublicKeyHex, registrationBeaconIdForNack(frameText), reason)
          false
        },
      )
    }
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
        sendRegistrationNack(senderMeshPublicKeyHex, registrationBeaconIdForNack(frameText), outcome.reason)
        false
      }
    }
  }

  private suspend fun registerIslandWithMintedReplyQueue(
    senderMeshPublicKeyHex: String,
    frameText: String,
    hopCount: Int,
    mint: suspend (String, Long) -> PopopxBlindRelayMintedQueue?,
  ): Boolean {
    val senderKey = PopopxReverseMeshBridgeCodec.canonicalMeshPublicKeyHex(senderMeshPublicKeyHex)
    if (senderKey == null) {
      Log.w(
        "POPOPX_MESH",
        "reverse_registration_rejected sender=${senderMeshPublicKeyHex.take(8)} reason=unauthorized_sender",
      )
      return false
    }
    val registration = PopopxReverseMeshBridgeCodec.decodeRegistration(frameText)
    if (registration == null) {
      Log.w("POPOPX_MESH", "reverse_registration_rejected sender=${senderKey.take(8)} reason=invalid_registration")
      sendRegistrationNack(senderKey, registrationBeaconIdForNack(frameText), "invalid_registration")
      return false
    }
    val now = nowMillis()
    val skew = PopopxReverseMeshBridgeLimits.CLOCK_SKEW_MS
    if (registration.issuedAt > Long.MAX_VALUE - skew ||
      registration.issuedAt < Long.MIN_VALUE + skew ||
      kotlin.math.abs(now - registration.issuedAt) > skew
    ) {
      Log.w(
        "POPOPX_MESH",
        "reverse_registration_rejected sender=${senderKey.take(8)} beacon=${registration.beaconId} " +
          "reason=stale_issued_at",
      )
      sendRegistrationNack(senderKey, registration.beaconId, "stale_issued_at")
      return false
    }
    val expiresAt = saturatingExpiresAt(now, registration.ttlSec.toLong() * 1000L)
    var mintThrew = false
    val minted = try {
      mint(registration.beaconId, expiresAt)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      mintThrew = true
      Log.w(
        "POPOPX_MESH",
        "reverse_registration_rejected sender=${senderKey.take(8)} beacon=${registration.beaconId} " +
          "reason=mint_failed error=${e::class.simpleName}",
      )
      null
    }
    if (minted == null) {
      Log.w(
        "POPOPX_MESH",
        "reverse_registration_rejected sender=${senderKey.take(8)} beacon=${registration.beaconId} " +
          "reason=mint_unavailable",
      )
      sendRegistrationNack(
        senderKey,
        registration.beaconId,
        if (mintThrew) "mint_failed" else "mint_unavailable",
      )
      return false
    }
    try {
      val fullLink = minted.fullInvitationLink.trim()
      val shortLink = minted.shortInvitationLink?.trim()?.takeIf { it.isNotEmpty() }
      val header: PopopxMeshSMPDeliveryHeader?
      val fullInvitationLink: String?
      val mintedValid: Boolean
      if (shortLink != null) {
        val shortHeader = PopopxMeshBridgeHeaderBuilder.header(shortLink)
        val shortRelay = PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(shortLink)
        val shortQueueId = shortHeader?.let { PopopxMeshBlindRelayBridge.resolveQueueId(it) }
        header = shortHeader
        fullInvitationLink = null
        mintedValid = if (shortHeader != null && shortRelay != null && shortQueueId != null) {
          minted.beaconId == registration.beaconId &&
            minted.expiresAtMillis >= expiresAt &&
            shortHeader.isValid &&
            shortHeader.queueID == null &&
            shortHeader.relayAddress.trim() == shortRelay &&
            shortQueueId == shortLink &&
            PopopxReverseMeshBridgeCodec.isValidFullInvitationLink(
              shortLink,
              shortHeader.relayAddress.trim(),
              shortQueueId,
            )
        } else {
          false
        }
      } else {
        val fullHeader = minted.deliveryHeader
        val fullQueueId = if (fullHeader.isValid) {
          PopopxMeshBlindRelayBridge.resolveQueueId(fullHeader)
        } else {
          null
        }
        header = fullHeader
        fullInvitationLink = fullLink
        mintedValid = minted.beaconId == registration.beaconId &&
          fullHeader.isValid &&
          fullQueueId != null &&
          PopopxReverseMeshBridgeCodec.isValidFullInvitationLink(
            fullLink,
            fullHeader.relayAddress.trim(),
            fullQueueId,
          ) &&
          minted.expiresAtMillis >= expiresAt
      }
      if (!mintedValid || header == null) {
        releaseMintedQueueIfOwned(minted.reused, registration.beaconId)
        Log.w(
          "POPOPX_MESH",
          "reverse_registration_rejected sender=${senderKey.take(8)} beacon=${registration.beaconId} " +
            "reason=invalid_minted_queue",
        )
        sendRegistrationNack(senderKey, registration.beaconId, "invalid_minted_queue")
        return false
      }
      val result = blindBridge.registerIsland(
        frameText,
        senderMeshPublicKeyHex,
        header,
        now,
        fullInvitationLink = fullInvitationLink,
      )
      val grant = result.getOrElse { error ->
        releaseMintedQueueIfOwned(minted.reused, registration.beaconId)
        val reason = (error as? PopopxMeshReverseException)?.error?.code ?: error::class.simpleName ?: "internal_error"
        Log.w(
          "POPOPX_MESH",
          "reverse_registration_rejected sender=${senderKey.take(8)} beacon=${registration.beaconId} " +
            "reason=$reason",
        )
        sendRegistrationNack(senderKey, registration.beaconId, reason)
        return false
      }
      val payload = grant.encodedPayload()
      val engine = engineProvider()
      if (payload == null || grant.encodedText() == null || engine == null) {
        releaseMintedQueueIfOwned(minted.reused, registration.beaconId)
        Log.w(
          "POPOPX_MESH",
          "reverse_registration_rejected sender=${senderKey.take(8)} beacon=${grant.beaconId} " +
            "reason=grant_unavailable",
        )
        sendRegistrationNack(senderKey, grant.beaconId, "grant_unavailable")
        return false
      }
      try {
        engine.sendControl(PopopxMeshControlFrame.ReverseBeaconGrant(payload), senderKey)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        releaseMintedQueueIfOwned(minted.reused, registration.beaconId)
        Log.w(
          "POPOPX_MESH",
          "PPXREV1_REG: grant send failed beacon=${grant.beaconId} island=${senderKey.take(8)} " +
            "reason=${e::class.simpleName}",
        )
        sendRegistrationNack(senderKey, grant.beaconId, "grant_send_failed")
        return false
      }
      Log.i(
        "POPOPX_MESH",
        "PPXREV1_REG: anonymous grant beacon=${grant.beaconId} island=${senderKey.take(8)} " +
          "expires_at=${grant.replyBeacon.expiresAt}",
      )
      Log.i(
        "POPOPX_MESH",
        "reverse_registration_accepted sender=${senderKey.take(8)} beacon=${grant.beaconId} " +
          "expires_at=${grant.replyBeacon.expiresAt} hops=$hopCount anonymous=1 minted=1",
      )
      return true
    } catch (e: CancellationException) {
      releaseMintedQueueIfOwned(minted.reused, registration.beaconId)
      throw e
    } catch (e: Throwable) {
      releaseMintedQueueIfOwned(minted.reused, registration.beaconId)
      Log.w(
        "POPOPX_MESH",
        "reverse_registration_rejected sender=${senderKey.take(8)} beacon=${registration.beaconId} " +
          "reason=${e::class.simpleName}",
      )
      sendRegistrationNack(senderKey, registration.beaconId, e::class.simpleName ?: "internal_error")
      return false
    }
  }

  private fun registrationBeaconIdForNack(frameText: String): String? {
    PopopxReverseMeshBridgeCodec.decodeRegistration(frameText)?.beaconId?.let { return it }
    if (frameText.encodeToByteArray().size > PopopxReverseMeshBridgeLimits.MAX_REGISTRATION_TEXT_BYTES) return null
    if (!frameText.startsWith(PopopxReverseMeshBridgeWire.REGISTRATION_PREFIX)) return null
    val payload = frameText.removePrefix(PopopxReverseMeshBridgeWire.REGISTRATION_PREFIX)
    val jsonBytes = PopopxReverseMeshBridgeCodec.decodeBase64UrlStrict(payload) ?: return null
    val json = decodeBridgeUtf8Strict(jsonBytes) ?: return null
    val fields = JsonFlatReader(json, rejectDuplicateKeys = true).readObject() ?: return null
    val beaconId = (fields["beacon_id"] as? JsonValue.Str)?.text ?: return null
    return beaconId.takeIf { PopopxReverseMeshBridgeCodec.isValidBeaconId(it) }
  }

  private fun sanitizeNackReason(raw: String?): String? {
    val lowered = raw?.trim()?.lowercase().orEmpty()
    if (lowered.isEmpty()) return null
    val out = buildString {
      for (char in lowered) {
        if (length >= 64) break
        append(if (char in 'a'..'z' || char in '0'..'9' || char == '_') char else '_')
      }
    }
    return out.takeIf { value -> value.any { it in 'a'..'z' || it in '0'..'9' } }
  }

  private suspend fun sendRegistrationNack(
    senderMeshPublicKeyHex: String,
    beaconId: String?,
    reason: String,
  ) {
    val senderKey = PopopxReverseMeshBridgeCodec.canonicalMeshPublicKeyHex(senderMeshPublicKeyHex) ?: return
    val beacon = beaconId?.trim()?.takeIf { PopopxReverseMeshBridgeCodec.isValidBeaconId(it) } ?: return
    val cleanReason = sanitizeNackReason(reason) ?: return
    val nack = PopopxReverseMeshBeaconNack.of(beacon, cleanReason) ?: return
    val payload = nack.encodedPayload() ?: return
    val engine = engineProvider() ?: return
    try {
      engine.sendControl(PopopxMeshControlFrame.ReverseBeaconNack(payload), senderKey)
      Log.i(
        "POPOPX_MESH",
        "PPXREV1_REG: anonymous nack sent beacon=$beacon island=${senderKey.take(8)} reason=$cleanReason",
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "PPXREV1_REG: anonymous nack send failed beacon=$beacon island=${senderKey.take(8)} " +
          "reason=${e::class.simpleName}",
      )
    }
  }

  private suspend fun releaseMintedQueueIfOwned(reused: Boolean, beaconId: String) {
    if (reused) return
    withContext(NonCancellable) {
      try {
        releaseReplyQueue(beaconId)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w(
          "POPOPX_MESH",
          "reverse_minted_queue_release_failed beacon=$beaconId reason=${e::class.simpleName}",
        )
      }
    }
  }

  private fun saturatingExpiresAt(now: Long, ttlMillis: Long): Long {
    val result = now + ttlMillis
    return if (((now xor result) and (ttlMillis xor result)) < 0) Long.MAX_VALUE else result
  }

  override suspend fun onReverseBeaconGrant(
    senderMeshPublicKeyHex: String,
    frameText: String,
    hopCount: Int,
  ): Boolean {
    val result = blindIsland.acceptGrant(frameText, senderMeshPublicKeyHex, nowMillis())
    return result.fold(
      onSuccess = { beacon ->
        Log.i(
          "POPOPX_MESH",
          "PPXREV1_REG: anonymous grant accepted beacon=${beacon.beaconId} " +
            "bridge=${senderMeshPublicKeyHex.trim().lowercase().take(8)} expires_at=${beacon.expiresAt} hops=$hopCount",
        )
        true
      },
      onFailure = { error ->
        val reason = (error as? PopopxMeshReverseException)?.error?.code ?: error::class.simpleName ?: "internal_error"
        Log.w(
          "POPOPX_MESH",
          "PPXREV1_REG: anonymous grant rejected bridge=${senderMeshPublicKeyHex.trim().lowercase().take(8)} " +
            "reason=$reason",
        )
        false
      },
    )
  }

  override suspend fun onReverseBeaconNack(
    senderMeshPublicKeyHex: String,
    frameText: String,
    hopCount: Int,
  ): Boolean {
    val result = blindIsland.acceptNack(frameText, senderMeshPublicKeyHex, nowMillis())
    return result.fold(
      onSuccess = { nack ->
        Log.i(
          "POPOPX_MESH",
          "PPXREV1_REG: anonymous nack accepted beacon=${nack.beaconId} " +
            "bridge=${senderMeshPublicKeyHex.trim().lowercase().take(8)} reason=${nack.reason} hops=$hopCount",
        )
        true
      },
      onFailure = { error ->
        val reason = (error as? PopopxMeshReverseException)?.error?.code ?: error::class.simpleName ?: "internal_error"
        Log.w(
          "POPOPX_MESH",
          "PPXREV1_REG: anonymous nack rejected bridge=${senderMeshPublicKeyHex.trim().lowercase().take(8)} " +
            "reason=$reason",
        )
        false
      },
    )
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
    val bridgeKey = senderMeshPublicKeyHex.trim().lowercase()
    val beacon = islandBeacons.active(carrier.beaconId, now)
    val islandPub: ByteArray
    if (beacon != null) {
      if (beacon.bridgeMeshPubHex != bridgeKey) {
        Log.w(
          "POPOPX_MESH",
          "reverse_carrier_rejected reason=sender_mismatch beacon=${carrier.beaconId} " +
            "sender=${senderMeshPublicKeyHex.take(8)}",
        )
        return false
      }
      islandPub = beacon.islandPub
    } else {
      val engineForKey = engineProvider()
      val identityPub = runCatching { engineForKey?.reverseIslandPublicKey() }.getOrNull()
      if (identityPub == null || !PopopxReverseMeshBridgeCodec.isValidPublicKeyBytes(identityPub)) {
        Log.w("POPOPX_MESH", "reverse_carrier_rejected reason=unknown_beacon beacon=${carrier.beaconId}")
        return false
      }
      val downlink = blindIsland.validateDownlink(
        beaconId = carrier.beaconId,
        islandPublicKey = identityPub,
        bridgeMeshPublicKeyHex = bridgeKey,
        now = now,
      ).getOrElse { error ->
        val reason = (error as? PopopxMeshReverseException)?.error?.code ?: "unknown_beacon"
        Log.w(
          "POPOPX_MESH",
          "reverse_carrier_rejected reason=$reason beacon=${carrier.beaconId}",
        )
        return false
      }
      islandPub = downlink.islandPublicKey
    }
    if (!PopopxReverseMeshBridgeCodec.isValidPublicKeyBytes(islandPub)) {
      Log.w("POPOPX_MESH", "reverse_carrier_rejected reason=unbound_island_key beacon=${carrier.beaconId}")
      return false
    }
    val engine = engineProvider()
    val opened = engine?.openReverseCarrier(carrier.ciphertext, carrier.messageId, carrier.beaconId)
    if (opened == null) {
      Log.w("POPOPX_MESH", "reverse_carrier_rejected reason=auth_failed beacon=${carrier.beaconId}")
      return false
    }
    val senderLabel = senderMeshPublicKeyHex.trim().lowercase().take(8)
    if (opened.text.trimStart().startsWith(PopopxMeshBridgeAck.WIRE_PREFIX)) {
      val normalized = PopopxAckBoundaryNormalizer.normalizeBridgeAck(opened.text)
      val ack = normalized?.let { PopopxMeshBridgeAck.decode(it.canonicalText) }
      if (normalized == null || ack == null) {
        Log.w(
          "POPOPX_MESH",
          "bridge_ack_rejected reason=invalid_inner_ack sender=$senderLabel beacon=${carrier.beaconId}",
        )
        return false
      }
      if (normalized.fallback) {
        Log.i(
          "POPOPX_MESH",
          "bridge_ack_boundary_normalized source=ble_inner fallback=1 sender=$senderLabel " +
            "message=${ack.ackedMessageId.trim().take(128)}",
        )
      }
      Log.i(
        "POPOPX_MESH",
        "bridge_ack_inner_receipt sender=$senderLabel beacon=${carrier.beaconId} " +
          "message=${carrier.messageId.take(128)}",
      )
      return advanceIslandBridgeAck(ack, senderLabel, hopCount)
    }
    val contactId = runCatching { contactForSenderKey(opened.senderPublicKey) }.getOrNull()
    if (contactId == null || contactId <= 0L) {
      Log.w("POPOPX_MESH", "reverse_carrier_rejected reason=no_contact sender_key=${opened.senderPublicKey.size}B")
      return false
    }
    val wireId = PopopxReverseMeshBridgeCodec.isValidMessageIdValue(carrier.sharedMsgId)
    if (!dedup.claim(carrier.messageId, alsoId = wireId)) {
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
    // The bubble id must equal the synthetic ledger row id: the visible-row read passes item ids
    // back to markReadForContact, which matches on itemIdFor(messageId). A fresh local row id here
    // leaves the ledger row unread and breaks read inheritance when the main SMP copy arrives.
    val entry = PopopxSyntheticInboxMessage(
      localItemId = PopopxSyntheticInboxStore.itemIdFor(carrier.messageId),
      sharedMsgId = wireId ?: carrier.messageId,
      text = opened.text,
      routedContactId = contactId,
      receivedAtMs = now,
      senderMeshPublicKeyHex = opened.senderPublicKey.meshHex(),
      direction = PopopxSyntheticInboxMessage.DIRECTION_INBOUND,
      messageId = carrier.messageId,
    )
    val item = entry.toChatItem()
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
    syntheticInbox?.let { inbox ->
      val appended = runCatching { inbox.append(entry) }.getOrElse { error ->
        Log.w("POPOPX_MESH", "synthetic_inbox_persist_error reason=${error::class.simpleName}")
        false
      }
      if (appended) {
        Log.i(
          "POPOPX_MESH",
          "synthetic_inbox_persisted message=${carrier.messageId.take(128)} contact=$contactId " +
            "direction=${entry.direction} source=${entry.source}",
        )
      } else if (runCatching {
          inbox.containsMatching(carrier.messageId) ||
            (wireId != null && inbox.containsMatching(wireId))
        }.getOrDefault(false)
      ) {
        Log.i(
          "POPOPX_MESH",
          "synthetic_inbox_persisted message=${carrier.messageId.take(128)} contact=$contactId " +
            "direction=${entry.direction} source=${entry.source} existing=1",
        )
      } else {
        Log.w(
          "POPOPX_MESH",
          "synthetic_inbox_persist_failed message=${carrier.messageId.take(128)} contact=$contactId",
        )
      }
    }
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
    if (synchronized(stateLock) { messageId in deliveredAckIds }) {
      Log.i("POPOPX_MESH", "bridge_ack_duplicate sender=$senderLabel message=${messageId.take(128)}")
      return true
    }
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
        "contact=${entry.contactId} ledger=$ledgerUpdated status_refreshed=$statusRefreshed hops=$hops phase=delivered",
    )
    return true
  }

  override suspend fun onReverseBridgeAck(
    senderMeshPublicKeyHex: String,
    envelopeId: String,
    carrierText: String,
    hopCount: Int,
  ): Boolean {
    val normalized = PopopxAckBoundaryNormalizer.normalizeBridgeAck(carrierText)
    val ack = normalized?.let { PopopxMeshBridgeAck.decode(it.canonicalText) }
    if (normalized == null || ack == null) {
      Log.w("POPOPX_MESH", "bridge_ack_rejected reason=invalid_ack hops=$hopCount")
      return false
    }
    val senderLabel = senderMeshPublicKeyHex.trim().lowercase().take(8)
    if (normalized.fallback) {
      Log.i(
        "POPOPX_MESH",
        "bridge_ack_boundary_normalized source=ble fallback=1 sender=$senderLabel " +
          "message=${ack.ackedMessageId.trim().take(128)} hops=$hopCount",
      )
    }
    return advanceIslandBridgeAck(ack, senderLabel, hopCount)
  }

  override suspend fun onReverseAck(
    senderMeshPublicKeyHex: String,
    envelopeId: String,
    carrierText: String,
    hopCount: Int,
  ): Boolean {
    val normalized = PopopxAckBoundaryNormalizer.normalizeReverseAck(carrierText)
    val ack = normalized?.let { PopopxReverseMeshBridgeCodec.decodeAck(it.canonicalText) }
    if (normalized == null || ack == null || !ack.delivered) {
      Log.w("POPOPX_MESH", "reverse_ack_rejected source=ble reason=invalid_ack hops=$hopCount")
      return false
    }
    val senderLabel = senderMeshPublicKeyHex.trim().lowercase().take(8)
    if (normalized.fallback) {
      Log.i(
        "POPOPX_MESH",
        "reverse_ack_boundary_normalized source=ble fallback=1 sender=$senderLabel " +
          "message=${ack.messageId.trim().take(128)} beacon=${ack.beaconId}",
      )
    }
    val messageId = ack.messageId.trim()
    val key = "${ack.beaconId}\u0000$messageId"
    val pending = synchronized(stateLock) { pendingResponder[key] }
    if (pending == null) {
      Log.i(
        "POPOPX_MESH",
        "reverse_ack_unknown source=ble sender=$senderLabel message=${messageId.take(128)}",
      )
      return false
    }
    finalizePendingReverseAck(
      pending = pending,
      ack = ack,
      source = "ble",
      senderLabel = senderLabel,
      hops = hopCount,
      fallback = normalized.fallback,
    )
    cleanupBridgeTempContactSafely(pending.contactId, "reverse_ack_ble")
    return true
  }

  private suspend fun cleanupBridgeTempContactSafely(contactId: Long, reason: String): Boolean {
    if (contactId <= 0L) return false
    return try {
      cleanupBridgeTempContact(contactId, reason)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "bridge_anonymous_temp_cleanup_failed contact=$contactId reason=$reason error=${e::class.simpleName}",
      )
      false
    }
  }

  override suspend fun onReverseDeliveryAck(senderMeshPublicKeyHex: String, messageId: String) {
    val sender = senderMeshPublicKeyHex.trim().lowercase()
    val key = "$sender\u0000$messageId"
    val pending = synchronized(stateLock) { pendingBridge.remove(key) } ?: return
    if (pending.responderContactId <= 0L) {
      Log.i(
        "POPOPX_MESH",
        "reverse_ack_forward_skipped reason=anonymous_remote message=${pending.messageId.take(128)}",
      )
      scope.launch {
        withContext(NonCancellable) { releaseBlindReplyQueue(pending.beaconId) }
      }
      return
    }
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
      val cleaned = if (itemIds.isEmpty()) {
        true
      } else {
        try {
          deleteInternal(pending.responderContactId, itemIds)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          Log.w("POPOPX_MESH", "reverse_ack_cleanup_failed reason=${e::class.simpleName}")
          false
        }
      }
      Log.i(
        "POPOPX_MESH",
        "reverse_ack_sent contact=${pending.responderContactId} " +
          "message=${pending.messageId.take(128)} items=${itemIds.size} cleaned=$cleaned",
      )
      withContext(NonCancellable) { releaseBlindReplyQueue(pending.beaconId) }
      cleanupBridgeTempContactSafely(pending.responderContactId, "reverse_delivery_ack")
    }
  }

  private suspend fun releaseBlindReplyQueue(beaconId: String) {
    if (beaconId.isBlank()) return
    try {
      releaseReplyQueue(beaconId)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "reverse_release_blind_reply_failed reason=${e::class.simpleName}")
    }
  }

  /** Bridge side: validates an inbound SMP `PPXBRG1_ACK:` and forwards it over BLE to its island. */
  suspend fun handleInboundSmpBridgeAck(responderContactId: Long, rawText: String): Boolean {
    val normalized = PopopxAckBoundaryNormalizer.normalizeBridgeAck(rawText)
    val ack = normalized?.let { PopopxMeshBridgeAck.decode(it.canonicalText) }
    if (normalized == null || ack == null) {
      Log.w(
        "POPOPX_MESH",
        "bridge_ack_rejected reason=invalid_ack channel=smp contact=$responderContactId",
      )
      return false
    }
    val messageId = ack.ackedMessageId.trim()
    if (normalized.fallback) {
      Log.i(
        "POPOPX_MESH",
        "bridge_ack_boundary_normalized source=smp fallback=1 contact=$responderContactId " +
          "message=${messageId.take(128)}",
      )
    }
    val localAdvanced = advanceIslandBridgeAck(ack, "smp", 0)
    val islandHex = resolveBridgeAckIsland(messageId)
    if (islandHex == null) {
      Log.i(
        "POPOPX_MESH",
        "bridge_ack_forward_skipped reason=no_active_island contact=$responderContactId " +
          "message=${messageId.take(128)} local=$localAdvanced " +
          "fallback=${if (normalized.fallback) 1 else 0}",
      )
      return localAdvanced
    }
    val engine = engineProvider()
    if (engine == null) {
      Log.w("POPOPX_MESH", "bridge_ack_rejected reason=engine_unavailable channel=smp")
      return localAdvanced
    }
    val beacon = registry.activeBeaconForIsland(islandHex, nowMillis())
    val carrierMessageId = "ack-" + UUID.randomUUID().toString().lowercase()
    var wrappedText: String? = null
    if (beacon != null) {
      val sealed = try {
        engine.sealReverseCarrier(carrierMessageId, beacon.beaconId, normalized.canonicalText, beacon.islandPub)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "bridge_ack_seal_failed reason=${e::class.simpleName}")
        null
      }
      if (sealed != null && sealed.isNotEmpty()) {
        wrappedText = PopopxReverseMeshBridgeCodec.encodeCarrier(
          PopopxReverseCarrier(
            beaconId = beacon.beaconId,
            messageId = carrierMessageId,
            packetId = carrierMessageId,
            ciphertext = sealed,
          ),
        )
      }
    }
    val sent = try {
      if (wrappedText != null) {
        engine.sendReverseCarrier(wrappedText, carrierMessageId, islandHex)
      } else {
        Log.i(
          "POPOPX_MESH",
          "bridge_ack_forward_unsealed reason=seal_unavailable island=${islandHex.take(8)} " +
            "message=${messageId.take(128)}",
        )
        engine.sendReverseBridgeAck(normalized.canonicalText, islandHex)
      }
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
    val cleaned = cleanupBridgeTempContactSafely(responderContactId, "bridge_ack_forwarded")
    Log.i(
      "POPOPX_MESH",
      "bridge_ack_forwarded contact=$responderContactId island=${islandHex.take(8)} " +
        "message=${messageId.take(128)} local=$localAdvanced wrapped=${if (wrappedText != null) 1 else 0} " +
        "fallback=${if (normalized.fallback) 1 else 0} cleaned=$cleaned " +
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
    try {
      bindBlindReplyContact(responderContactId, carrier.beaconId)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "reverse_bind_blind_reply_failed reason=${e::class.simpleName}")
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
        cleanupBridgeTempContactSafely(exhausted.responderContactId, "reverse_carrier_retry_exhausted")
      }
    }
  }

  /** Responder side: marks a pending reverse carrier delivered and cleans its transport rows again. */
  suspend fun handleInboundSmpAck(contactId: Long, rawText: String): Boolean {
    val normalized = PopopxAckBoundaryNormalizer.normalizeReverseAck(rawText)
    val ack = normalized?.let { PopopxReverseMeshBridgeCodec.decodeAck(it.canonicalText) }
    if (normalized == null || ack == null || !ack.delivered) {
      Log.w("POPOPX_MESH", "reverse_ack_rejected reason=invalid_ack contact=$contactId")
      return false
    }
    val deliveredId = ack.messageId.trim()
    if (normalized.fallback) {
      Log.i(
        "POPOPX_MESH",
        "reverse_ack_boundary_normalized source=smp fallback=1 contact=$contactId " +
          "message=${deliveredId.take(128)} beacon=${ack.beaconId}",
      )
    }
    val key = "${ack.beaconId}\u0000$deliveredId"
    val pending = synchronized(stateLock) { pendingResponder[key] }
    if (pending == null) {
      val forwarded = forwardReverseAckOverBle(
        contactId = contactId,
        canonicalText = normalized.canonicalText,
        ack = ack,
        fallback = normalized.fallback,
      )
      if (!forwarded) {
        Log.i("POPOPX_MESH", "reverse_ack_unknown message=${deliveredId.take(128)} contact=$contactId")
      }
      return forwarded
    }
    if (contactId > 0L && contactId != pending.contactId && contactId != pending.targetContactId) {
      Log.w(
        "POPOPX_MESH",
        "reverse_ack_rejected reason=contact_mismatch message=${deliveredId.take(128)} " +
          "contact=$contactId expected_transport=${pending.contactId} expected_target=${pending.targetContactId}",
      )
      return false
    }
    finalizePendingReverseAck(
      pending = pending,
      ack = ack,
      source = "smp",
      senderLabel = "smp",
      hops = 0,
      fallback = normalized.fallback,
    )
    cleanupBridgeTempContactSafely(pending.contactId, "reverse_ack_received")
    return true
  }

  private suspend fun finalizePendingReverseAck(
    pending: PendingResponder,
    ack: PopopxReverseAck,
    source: String,
    senderLabel: String,
    hops: Int,
    fallback: Boolean,
  ) {
    val deliveredId = ack.messageId.trim()
    val key = "${ack.beaconId}\u0000$deliveredId"
    synchronized(stateLock) {
      if (pendingResponder[key] === pending) pendingResponder.remove(key)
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
        "message=${ack.messageId.take(128)} beacon=${ack.beaconId} source=$source sender=$senderLabel " +
        "hops=$hops fallback=${if (fallback) 1 else 0} cleaned=$cleaned " +
        "status_refreshed=$statusRefreshed",
    )
  }

  private suspend fun forwardReverseAckOverBle(
    contactId: Long,
    canonicalText: String,
    ack: PopopxReverseAck,
    fallback: Boolean,
  ): Boolean {
    val messageId = ack.messageId.trim()
    val now = nowMillis()
    val beacon = registry.activeBeacon(ack.beaconId, now)
    val mappedIsland = synchronized(stateLock) {
      pendingBridge.values.lastOrNull {
        it.messageId == messageId || it.beaconId == ack.beaconId
      }?.islandMeshPubHex ?: forwardedBridgeIslands[messageId]
    }
    val islandHex = beacon?.islandMeshPubHex ?: mappedIsland ?: run {
      val active = registry.activeIslands()
      if (active.size == 1) active.single().islandMeshPubHex else null
    }
    if (islandHex == null) {
      Log.i(
        "POPOPX_MESH",
        "reverse_ack_forward_skipped reason=no_active_island contact=$contactId " +
          "message=${messageId.take(128)} beacon=${ack.beaconId}",
      )
      return false
    }
    val engine = engineProvider()
    if (engine == null) {
      Log.w("POPOPX_MESH", "reverse_ack_forward_skipped reason=engine_unavailable message=${messageId.take(128)}")
      return false
    }
    val sent = try {
      engine.sendReverseBridgeAck(canonicalText, islandHex)
      true
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w(
        "POPOPX_MESH",
        "reverse_ack_forward_failed reason=${e::class.simpleName} message=${messageId.take(128)}",
      )
      false
    }
    if (!sent) return false
    val cleaned = cleanupBridgeTempContactSafely(contactId, "reverse_ack_forwarded")
    Log.i(
      "POPOPX_MESH",
      "reverse_ack_forwarded contact=$contactId island=${islandHex.take(8)} " +
        "message=${messageId.take(128)} beacon=${ack.beaconId} " +
        "fallback=${if (fallback) 1 else 0} cleaned=$cleaned " +
        "hop_ttl=${PopopxReverseMeshBridgeLimits.MESH_HOP_TTL}",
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
    sharedMsgId: String? = null,
  ): Boolean {
    if (contactId <= 0L) return false
    val id = messageId.trim()
    if (!PopopxReverseMeshBridgeCodec.isValidMessageId(id)) {
      Log.w("POPOPX_MESH", "reverse_reply_skipped reason=invalid_message_id")
      return false
    }
    val wireId = if (sharedMsgId.isNullOrBlank()) {
      id
    } else {
      val parsed = PopopxReverseMeshBridgeCodec.isValidMessageIdValue(sharedMsgId)
      if (parsed == null) {
        Log.w("POPOPX_MESH", "reverse_reply_skipped reason=invalid_shared_msg_id")
        return false
      }
      parsed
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
        sharedMsgId = wireId,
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
        resolveAndSendReverseCarrier(beacon, carrierText, includeDeliveringRelay = false)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "reverse_reply_send_failed reason=${e::class.simpleName}")
      null
    }
    if (result == null || result.itemIds.isEmpty()) {
      val header = beacon.deliveryHeader
      if (header != null) {
        val anonymous = try {
          anonymousTransport.deliver(carrierText, header)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          Log.w("POPOPX_MESH", "reverse_reply_anonymous_error reason=${e::class.simpleName}")
          Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
        }
        return anonymous.fold(
          onSuccess = { relayReference ->
            val relaySentMarked = markRelaySent(id, wireId)
            try {
              PopopxOfflineMessaging.markBleSent(id, viaBridge = true, store = offlineQueue)
            } catch (e: CancellationException) {
              throw e
            } catch (e: Throwable) {
              Log.w("POPOPX_MESH", "reverse_reply_ledger_failed reason=${e::class.simpleName}")
            }
            Log.i(
              "POPOPX_MESH",
              "reverse_carrier_sent target=$contactId contact=0 beacon=${beacon.beaconId} " +
                "message=${id.take(128)} shared=${wireId.take(128)} items=1 cleaned=true anonymous=1 " +
                "relay_sent_marked=${if (relaySentMarked) 1 else 0} relay_ref=$relayReference",
            )
            true
          },
          onFailure = { error ->
            Log.i(
              "POPOPX_MESH",
              "reverse_carrier_delivery_unavailable beacon=${beacon.beaconId} message=${id.take(128)} " +
                "anonymous_error=${(error as? PopopxMeshBridgeError)?.code ?: error::class.simpleName}",
            )
            false
          },
        )
      }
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
    val relaySentMarked = markRelaySent(id, wireId)
    Log.i(
      "POPOPX_MESH",
      "reverse_carrier_sent target=$contactId contact=${result.contactId} beacon=${beacon.beaconId} " +
        "message=${id.take(128)} shared=${wireId.take(128)} items=${result.itemIds.size} cleaned=$cleaned " +
        "relay_sent_marked=${if (relaySentMarked) 1 else 0}",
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

  private fun markRelaySent(messageId: String, sharedMsgId: String?): Boolean {
    val primary = relaySentLedger.mark(messageId)
    val shared = sharedMsgId?.takeIf { it != messageId }?.let { relaySentLedger.mark(it) } ?: false
    PopopxBridgeRelaySource.mark(messageId)
    sharedMsgId?.takeIf { it != messageId }?.let { PopopxBridgeRelaySource.mark(it) }
    return primary || shared
  }

  /** Launch point for a normal reply that must never wait on or fail because of the reverse leg. */
  fun onNormalReplySent(
    contactId: Long,
    messageId: String,
    text: String,
    sharedMsgId: String? = null,
  ): Boolean {
    val id = messageId.trim()
    if (id.isEmpty()) return false
    val beacon = responderBeacons.active(contactId, nowMillis()) ?: return false
    val engine = engineProvider() ?: return false
    scope.launch {
      try {
        sendReverseReply(engine, contactId, id, text, sharedMsgId)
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
  suspend fun deliverReverseReply(
    contactId: Long,
    messageId: String,
    text: String,
    sharedMsgId: String? = null,
  ): Boolean {
    if (contactId <= 0L) return false
    val engine = engineProvider() ?: run {
      Log.i("POPOPX_MESH", "reverse_reply_skipped reason=engine_unavailable contact=$contactId")
      return false
    }
    return try {
      sendReverseReply(engine, contactId, messageId, text, sharedMsgId)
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
    incomingRelayContactId: Long? = null,
    includeDeliveringRelay: Boolean = true,
  ): PopopxReverseSmpSendResult? {
    val now = nowMillis()
    val candidates = ArrayList<Long>()
    fun offer(contactId: Long?) {
      if (contactId != null && contactId > 0L && contactId !in candidates) candidates += contactId
    }
    fun offerRelay(contactId: Long?) {
      if (contactId == null || contactId <= 0L) return
      if (knownContactId(contactId, now) || relayContactsStore.isRelayContact(contactId)) {
        offer(contactId)
      }
    }
    if (includeDeliveringRelay) {
      // Plain bridge ACKs are re-sealed by whichever bridge receives them, so any relay that
      // delivered the envelope can forward them. A sealed carrier is only accepted by the bridge
      // owning the beacon, and only contacts whose link matches the beacon's return header may
      // carry it over SMP; everything else must fall through to the anonymous return header.
      offerRelay(incomingRelayContactId)
      offerRelay(synchronized(stateLock) { bridgeRelayContacts[beacon.beaconId] })
      offerRelay(PopopxBridgeIncomingChats.relayContactForBeacon(beacon.beaconId))
    }
    for (candidate in contactIdsForBeacon(beacon)) offer(candidate)
    if (candidates.isEmpty()) {
      if (!includeDeliveringRelay) {
        Log.i(
          "POPOPX_MESH",
          "reverse_carrier_owner_unmatched beacon=${beacon.beaconId} " +
            "anonymous_fallback=${if (beacon.deliveryHeader != null) 1 else 0}",
        )
      }
      return null
    }
    Log.i(
      "POPOPX_MESH",
      "reverse_carrier_resolve beacon=${beacon.beaconId} candidates=${candidates.joinToString(",")}",
    )
    for (contactId in candidates) {
      if (!isCarrierContactUsable(contactId)) {
        Log.i(
          "POPOPX_MESH",
          "reverse_carrier_candidate_unavailable contact=$contactId beacon=${beacon.beaconId} reason=not_writable",
        )
        continue
      }
      val itemIds = try {
        sendCarrierSmpText(contactId, carrierText)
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

    private suspend fun productionOwnReturnHeader(): PopopxMeshSMPDeliveryHeader? {
      val cached = runCatching {
        ChatModel.userAddress.value?.connLinkContact?.connFullLink
      }.getOrNull()
      PopopxMeshBridgeHeaderBuilder.header(cached)?.let { return it }
      val fresh = runCatching {
        ChatModel.controller.apiGetUserAddressForMesh(null)
      }.getOrNull()
      return PopopxMeshBridgeHeaderBuilder.header(fresh?.connLinkContact?.connFullLink)
    }

    private fun productionContactForSenderKey(publicKey: ByteArray): Long? {
      if (!PopopxReverseMeshBridgeCodec.isValidPublicKeyBytes(publicKey)) return null
      val fingerprint = PopopxMeshIdentity.fingerprintHex(publicKey)
      val links = runCatching {
        PopopxMeshContactLinkStore(PopopxMeshSecretStore()).forFingerprint(fingerprint)
      }.getOrDefault(emptyList()).sortedByDescending { it.updatedAtMillis }
      if (links.isEmpty()) return null
      val contactIds = runCatching {
        PopopxMeshBridgeProductionDelivery.productionDirectContactIds()
      }.getOrDefault(emptySet())
      return links.firstOrNull { it.contactId in contactIds }?.contactId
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
        sendCarrierSmpText = { contactId, text ->
          // Match iOS: never block a reverse carrier waiting for a relay contact to become ready.
          PopopxMeshBridgeProductionDelivery.sendTextToContact(
            contactId,
            text,
            readyTimeoutMillis = 0L,
          )
        },
        isCarrierContactUsable = { contactId ->
          PopopxMeshBridgeProductionDelivery.isCarrierContactUsable(contactId)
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
        ownReturnHeader = ::productionOwnReturnHeader,
        mintReplyQueue = { beaconId, expiresAt ->
          PopopxBlindRelayProductionHost.shared.mintReplyQueue(beaconId, expiresAt)
        },
        releaseReplyQueue = { beaconId ->
          PopopxBlindRelayProductionHost.shared.releaseReplyQueue(beaconId)
        },
        pruneBlindReplyQueues = { now ->
          PopopxBlindRelayProductionHost.shared.prune(now)
          Unit
        },
        clearBlindReplyQueues = {
          PopopxBlindRelayProductionHost.shared.clear()
        },
        bindBlindReplyContact = { contactId, beaconId ->
          PopopxBlindRelayProductionHost.shared.bindInboundReply(contactId, beaconId)
        },
        bindBridgeSenderKey = { contactId, key ->
          PopopxMeshContactLinkStore(PopopxMeshSecretStore()).bindPublicKey(contactId, key)
          Unit
        },
        cleanupBridgeTempContact = { contactId, reason ->
          PopopxBlindRelayProductionHost.shared.cleanupBridgeControlContact(contactId, reason)
        },
        isAnonymousRelayContact = { contactId ->
          PopopxBlindRelayProductionHost.shared.isAnonymousRelayLeg(contactId)
        },
      )
    }
  }
}
