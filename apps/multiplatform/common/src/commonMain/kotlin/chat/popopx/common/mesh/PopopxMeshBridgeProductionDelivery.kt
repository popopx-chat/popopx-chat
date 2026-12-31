package chat.popopx.common.mesh

import chat.popopx.common.model.CIDeleteMode
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.ChatPreferences
import chat.popopx.common.model.ChatSettings
import chat.popopx.common.model.ChatType
import chat.popopx.common.model.ComposedMessage
import chat.popopx.common.model.Contact
import chat.popopx.common.model.ContactStatus
import chat.popopx.common.model.ContactUserPreferences
import chat.popopx.common.model.LocalProfile
import chat.popopx.common.model.MsgContent
import chat.popopx.common.model.MsgReceiptStatus
import chat.popopx.common.model.PopopxSendOutcome
import chat.popopx.common.model.SndCIStatusProgress
import chat.popopx.common.platform.Log
import chat.popopx.common.signal.PopopxSilentChatMask
import chat.popopx.common.signal.popopxHidesSilentChat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import androidx.compose.runtime.snapshots.SnapshotStateList
import kotlinx.datetime.Clock

data class PopopxMeshBridgeContact(
  val contactId: Long,
  val contactLink: String?,
)

enum class PopopxBridgeIncomingStatus {
  AwaitingBeacon,
  RelayReachable,
  BeaconExpired,
}

sealed class PopopxMeshBridgeInboundTarget(val contactId: Long) {
  class OriginalSender(contactId: Long) : PopopxMeshBridgeInboundTarget(contactId)
  class RelayChat(contactId: Long) : PopopxMeshBridgeInboundTarget(contactId)
  class BridgeIncoming(contactId: Long) : PopopxMeshBridgeInboundTarget(contactId)

  val isOriginalSender: Boolean get() = this is OriginalSender
  val isBridgeIncoming: Boolean get() = this is BridgeIncoming
}

object PopopxMeshBridgeInboundRouting {
  const val firstBridgeIncomingContactId: Long = 9_000_000_000L
  const val bridgeIncomingContactIdSpan: Long = 1_000_000_000L

  fun bridgeIncomingContactId(senderMeshPublicKeyHex: String): Long? {
    val hex = PopopxReverseMeshBridgeCodec.canonicalMeshPublicKeyHex(senderMeshPublicKeyHex) ?: return null
    val digest = sha256(hex.encodeToByteArray())
    var value = 0L
    for (index in 0 until 8) {
      value = (value shl 8) or (digest[index].toLong() and 0xFF)
    }
    val unsigned = value.toULong()
    return firstBridgeIncomingContactId + (unsigned % bridgeIncomingContactIdSpan.toULong()).toLong()
  }

  fun isBridgeIncomingContactId(contactId: Long): Boolean =
    contactId >= firstBridgeIncomingContactId &&
      contactId < firstBridgeIncomingContactId + bridgeIncomingContactIdSpan

  fun target(
    opened: PopopxMeshBridgeOpenedPayload,
    relayContactId: Long,
    resolveSenderContactId: (String) -> Long?,
  ): PopopxMeshBridgeInboundTarget {
    val senderHex = opened.senderMeshPublicKeyHex
      ?: return PopopxMeshBridgeInboundTarget.RelayChat(relayContactId)
    val senderContactId = resolveSenderContactId(senderHex)
    if (senderContactId != null && senderContactId > 0L) {
      return if (senderContactId == relayContactId) {
        PopopxMeshBridgeInboundTarget.RelayChat(relayContactId)
      } else {
        PopopxMeshBridgeInboundTarget.OriginalSender(senderContactId)
      }
    }
    val syntheticId = PopopxMeshBridgeInboundRouting.bridgeIncomingContactId(senderHex)
      ?: return PopopxMeshBridgeInboundTarget.RelayChat(relayContactId)
    return PopopxMeshBridgeInboundTarget.BridgeIncoming(syntheticId)
  }
}

/** Process-lifetime synthetic contact ids for original senders without a local direct friend chat. */
object PopopxBridgeIncomingChats {
  private const val FIRST_SYNTHETIC_CONTACT_ID: Long = PopopxMeshBridgeInboundRouting.firstBridgeIncomingContactId
  private val lock = Any()
  private val bySender = LinkedHashMap<String, Long>()
  private val senderByContact = HashMap<Long, String>()
  private val itemsByContact = LinkedHashMap<Long, MutableList<ChatItem>>()
  private val replyBeaconExpiryByContact = LinkedHashMap<Long, Long>()
  private val relayContactByContact = HashMap<Long, Long>()
  private val contactByBeaconId = HashMap<String, Long>()
  private val relayedOrder = ArrayList<String>()
  private val relayedSet = HashSet<String>()
  private var nextId: Long = FIRST_SYNTHETIC_CONTACT_ID
  const val maxRelayedIds: Int = 1024

  fun contactIdFor(senderMeshPubKeyHex: String): Long {
    val key = senderMeshPubKeyHex.trim().lowercase()
    val deterministic = PopopxMeshBridgeInboundRouting.bridgeIncomingContactId(key)
    return synchronized(lock) {
      bySender[key] ?: (deterministic ?: (nextId++)).also {
        bySender[key] = it
        senderByContact[it] = key
      }
    }
  }

  @Suppress("unused")
  fun register(senderMeshPublicKeyHex: String): Long? {
    val key = PopopxReverseMeshBridgeCodec.canonicalMeshPublicKeyHex(senderMeshPublicKeyHex) ?: return null
    val id = PopopxMeshBridgeInboundRouting.bridgeIncomingContactId(key) ?: return null
    synchronized(lock) {
      bySender[key] = id
      senderByContact[id] = key
    }
    return id
  }

  fun senderHex(contactId: Long): String? = synchronized(lock) { senderByContact[contactId] }

  fun recordRelayContact(contactId: Long, relayContactId: Long, beaconId: String? = null) {
    if (relayContactId <= 0L) return
    synchronized(lock) {
      relayContactByContact[contactId] = relayContactId
      if (!beaconId.isNullOrEmpty()) contactByBeaconId[beaconId] = contactId
    }
  }

  fun relayContact(contactId: Long): Long? = synchronized(lock) { relayContactByContact[contactId] }

  fun relayContactForBeacon(beaconId: String): Long? = synchronized(lock) {
    val contactId = contactByBeaconId[beaconId] ?: return null
    relayContactByContact[contactId]
  }

  fun isBridgeIncoming(contactId: Long): Boolean =
    contactId > 0L && synchronized(lock) { isBridgeIncomingLocked(contactId) }

  /** Keeps the in-memory history of a synthetic bridge chat, since the core store has no such contact. */
  fun recordItem(contactId: Long, item: ChatItem) {
    if (contactId <= 0L) return
    synchronized(lock) {
      val items = itemsByContact.getOrPut(contactId) { ArrayList() }
      val existing = items.indexOfFirst { it.id == item.id }
      if (existing >= 0) items[existing] = item else items.add(item)
    }
  }

  fun items(contactId: Long): List<ChatItem> =
    synchronized(lock) { itemsByContact[contactId]?.toList() ?: emptyList() }

  /** Journals an outbound reply from a standalone synthetic chat so a cold launch rebuilds it. */
  fun journalOutbound(
    contactId: Long,
    item: ChatItem,
    store: PopopxSyntheticInboxStore = PopopxSyntheticInboxStore.shared,
  ): Boolean {
    if (contactId <= 0L || !item.chatDir.sent) return false
    val hex = senderHex(contactId) ?: return false
    val routerId = item.meta.msgUuid?.trim()?.takeIf { it.isNotEmpty() }
      ?: item.meta.itemSharedMsgId?.trim()?.takeIf { it.isNotEmpty() }
      ?: return false
    val wireId = item.meta.itemSharedMsgId?.trim()?.takeIf { it.isNotEmpty() } ?: routerId
    val delivered = item.meta.itemStatus is CIStatus.SndRcvd
    val entry = PopopxSyntheticInboxMessage.outbound(
      contactId = contactId,
      senderMeshPublicKeyHex = hex,
      localItemId = item.id,
      messageId = routerId,
      text = item.meta.itemText,
      sentAtMs = item.meta.itemTs.toEpochMilliseconds(),
      status = if (delivered) {
        PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED
      } else {
        PopopxSyntheticInboxMessage.OUTBOUND_SENT
      },
      sharedMsgId = wireId,
    ) ?: return false
    val entryKey = entry.primaryKey ?: routerId
    val appended = runCatching { store.append(entry) }.getOrDefault(false)
    if (appended) {
      Log.i(
        "POPOPX_MESH",
        "bridge_incoming_reply persisted contact=$contactId msg_uuid=${entryKey.take(8)} direction=outbound",
      )
    }
    return appended || runCatching {
      store.contains(entryKey) || store.containsMatching(wireId)
    }.getOrDefault(false)
  }

  fun updateSentMessageStatus(contactId: Long, messageId: String, status: CIStatus): ChatItem? {
    val key = PopopxSyntheticInboxStore.normalizeKey(messageId) ?: return null
    if (contactId <= 0L) return null
    return synchronized(lock) {
      val items = itemsByContact[contactId] ?: return null
      val index = items.indexOfFirst { it.matchesReverseAckMessage(key) }
      if (index < 0) return null
      val updated = items[index].withStatus(status)
      items[index] = updated
      updated
    }
  }

  /** Remembers the latest reply-beacon expiry seen for a synthetic chat; stale copies never shorten it. */
  fun recordReplyBeacon(contactId: Long, expiresAt: Long) {
    if (contactId <= 0L || expiresAt <= 0L) return
    synchronized(lock) {
      val existing = replyBeaconExpiryByContact[contactId]
      if (existing == null || expiresAt > existing) replyBeaconExpiryByContact[contactId] = expiresAt
    }
  }

  fun replyBeaconExpiresAt(contactId: Long): Long? =
    if (contactId <= 0L) null else synchronized(lock) { replyBeaconExpiryByContact[contactId] }

  fun replyBeaconExpiresAtMs(contactId: Long): Long? = replyBeaconExpiresAt(contactId)

  fun markRelayed(messageId: String) {
    val key = PopopxSyntheticInboxStore.normalizeKey(messageId) ?: return
    synchronized(lock) {
      if (key in relayedSet) return
      if (relayedOrder.size >= maxRelayedIds) {
        val evicted = relayedOrder.removeAt(0)
        relayedSet.remove(evicted)
      }
      relayedOrder.add(key)
      relayedSet.add(key)
    }
  }

  fun isRelayed(messageId: String?): Boolean {
    val key = PopopxSyntheticInboxStore.normalizeKey(messageId) ?: return false
    return synchronized(lock) { key in relayedSet }
  }

  fun relayedMessageIds(): Set<String> = synchronized(lock) { relayedSet.toSet() }

  fun reset() = synchronized(lock) {
    bySender.clear()
    senderByContact.clear()
    itemsByContact.clear()
    replyBeaconExpiryByContact.clear()
    relayContactByContact.clear()
    contactByBeaconId.clear()
    relayedOrder.clear()
    relayedSet.clear()
  }

  /** Returns null for ordinary contacts; synthetic bridge chats distinguish active, expired and absent beacons. */
  fun status(contactId: Long, now: Long): PopopxBridgeIncomingStatus? {
    if (contactId <= 0L) return null
    return synchronized(lock) {
      if (!isBridgeIncomingLocked(contactId)) return null
      val expiresAt = replyBeaconExpiryByContact[contactId]
        ?: return PopopxBridgeIncomingStatus.AwaitingBeacon
      if (expiresAt > now) PopopxBridgeIncomingStatus.RelayReachable else PopopxBridgeIncomingStatus.BeaconExpired
    }
  }

  private fun isBridgeIncomingLocked(contactId: Long): Boolean =
    contactId > 0L && (
      bySender.containsValue(contactId) ||
        senderByContact.containsKey(contactId) ||
        itemsByContact.containsKey(contactId)
      )
}

private fun ChatItem.matchesReverseAckMessage(normalizedId: String): Boolean {
  if (!chatDir.sent) return false
  val shared = PopopxSyntheticInboxStore.normalizeKey(meta.itemSharedMsgId)
  val uuid = PopopxSyntheticInboxStore.normalizeKey(meta.msgUuid)
  return shared == normalizedId || uuid == normalizedId
}

/**
 * The production SMP deliverer iOS registers from `PopopxMeshRuntime.bootstrap`: resolves the bridge
 * header to a local direct contact, serializes the envelope as an opaque `PPXBRG1:` carrier, sends it
 * as a normal direct message and immediately deletes the local transport row with `.cidmInternal`
 * so the carrier never shows up in the bridge node's chat list.
 */
class PopopxMeshBridgeProductionDelivery(
  private val enabled: () -> Boolean,
  private val online: () -> Boolean,
  private val contacts: () -> List<PopopxMeshBridgeContact>,
  private val sendCarrier: suspend (contactId: Long, carrierText: String) -> List<Long>,
  private val deleteInternal: suspend (contactId: Long, itemIds: List<Long>) -> Boolean,
  private val nowMillis: () -> Long = { System.currentTimeMillis() },
  private val anonymousTransport: PopopxAnonymousSMPTransport = PopopxAnonymousSMPTransport.shared,
) : PopopxSMPBridgeDelivering {
  private val lock = Any()
  private val deliveries = ArrayDeque<Long>()

  override suspend fun deliverBridgeEnvelope(envelope: PopopxMeshBridgeEnvelope): Result<PopopxSMPBridgeReceipt> {
    if (!enabled()) return Result.failure(PopopxMeshBridgeError.Disabled)
    if (!online()) return Result.failure(PopopxMeshBridgeError.Offline)
    validateEnvelope(envelope)?.let { return Result.failure(it) }
    if (!allowDelivery(nowMillis())) return Result.failure(PopopxMeshBridgeError.RateLimited)
    val contactId = resolveContactId(envelope.smpHeader)
    if (contactId == null) return deliverAnonymous(envelope)
    return sendCarrierEnvelope(contactId, envelope, "bridge_smp_delivery")
  }

  /** Stranger recipient: no local friend owns the route, so write through the anonymous SMP seam. */
  private suspend fun deliverAnonymous(
    envelope: PopopxMeshBridgeEnvelope,
  ): Result<PopopxSMPBridgeReceipt> {
    val carrier = PopopxMeshBridgeCarrier.of(envelope)
      ?: return Result.failure(PopopxMeshBridgeError.InvalidEnvelope)
    val carrierText = carrier.encodedText()
      ?: return Result.failure(PopopxMeshBridgeError.InvalidEnvelope)
    return anonymousTransport.deliver(carrierText, envelope.smpHeader).fold(
      onFailure = { error ->
        Log.w(
          "POPOPX_MESH",
          "bridge_smp_delivery anonymous rejected msg=${envelope.messageId.take(8)} " +
            "reason=${(error as? PopopxMeshBridgeError)?.code ?: error::class.simpleName}",
        )
        Result.failure(error)
      },
      onSuccess = { relayReference ->
        val senderKey = PopopxMeshBridgeCrypto.senderPublicKeyHex(envelope.ciphertext)
        if (senderKey != null) {
          try {
            PopopxReverseMeshRuntime.shared.onBridgeForwarded(
              envelope.messageId,
              envelope.packetId,
              senderKey,
            )
          } catch (e: CancellationException) {
            throw e
          } catch (e: Throwable) {
            Log.w("POPOPX_MESH", "bridge_forward_register_failed reason=${e::class.simpleName}")
          }
        }
        Log.i(
          "POPOPX_MESH",
          "bridge_smp_delivery delivered msg=${envelope.messageId.take(8)} anonymous=1 " +
            "bridged_ack=true relay_ref=$relayReference",
        )
        Result.success(PopopxSMPBridgeReceipt(relayReference = relayReference, acceptedAtMillis = nowMillis()))
      },
    )
  }

  /** Direct SMP leg of the dual-path race for a known contact; the anonymous-bridge gate does not apply. */
  suspend fun deliverDirectCarrier(contactId: Long, envelope: PopopxMeshBridgeEnvelope): Result<PopopxSMPBridgeReceipt> {
    if (!online()) return Result.failure(PopopxMeshBridgeError.Offline)
    validateEnvelope(envelope)?.let { return Result.failure(it) }
    if (contactId <= 0L) return Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
    return sendCarrierEnvelope(contactId, envelope, "dual_path_smp_delivery")
  }

  private fun validateEnvelope(envelope: PopopxMeshBridgeEnvelope): PopopxMeshBridgeError? {
    if (envelope.localMeshOnly) return PopopxMeshBridgeError.LocalMeshOnly
    if (!envelope.payloadKind.isSmallPayload) return PopopxMeshBridgeError.UnsupportedPayload
    if (!validId(envelope.messageId, PopopxMeshBridgeLimits.maxMessageIdBytes) ||
      !validId(envelope.packetId, PopopxMeshBridgeLimits.maxPacketIdBytes) ||
      !PopopxMeshHopPolicy.isValid(envelope.hopTTL)
    ) {
      return PopopxMeshBridgeError.InvalidEnvelope
    }
    val sharedMsgId = envelope.sharedMsgId
    if (sharedMsgId != null &&
      (!validId(sharedMsgId, PopopxMeshBridgeLimits.maxMessageIdBytes) || sharedMsgId != sharedMsgId.trim())
    ) {
      return PopopxMeshBridgeError.InvalidEnvelope
    }
    if (!envelope.smpHeader.isValid) return PopopxMeshBridgeError.InvalidDeliveryHeader
    if (envelope.ciphertext.isEmpty()) return PopopxMeshBridgeError.InvalidEnvelope
    if (envelope.ciphertext.size > PopopxMeshBridgeLimits.maxCiphertextBytes) {
      return PopopxMeshBridgeError.OversizedCiphertext(PopopxMeshBridgeLimits.maxCiphertextBytes)
    }
    return null
  }

  private suspend fun sendCarrierEnvelope(
    contactId: Long,
    envelope: PopopxMeshBridgeEnvelope,
    logKey: String,
  ): Result<PopopxSMPBridgeReceipt> {
    val carrier = PopopxMeshBridgeCarrier.of(envelope)
      ?: return Result.failure(PopopxMeshBridgeError.InvalidEnvelope)
    val carrierText = carrier.encodedText()
      ?: return Result.failure(PopopxMeshBridgeError.InvalidEnvelope)
    val itemIds = sendCarrier(contactId, carrierText)
    if (itemIds.isEmpty()) {
      return Result.failure(PopopxMeshBridgeError.DeliveryRejected("smp_send_failed"))
    }
    val cleaned = try {
      deleteInternal(contactId, itemIds)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "carrier_cleanup_failed contact=$contactId reason=${e::class.simpleName}")
      false
    }
    val senderKey = PopopxMeshBridgeCrypto.senderPublicKeyHex(envelope.ciphertext)
    if (senderKey != null) {
      try {
        PopopxReverseMeshRuntime.shared.onBridgeForwarded(
          envelope.messageId,
          envelope.packetId,
          senderKey,
        )
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "bridge_forward_register_failed reason=${e::class.simpleName}")
      }
    }
    Log.i(
      "POPOPX_MESH",
      "$logKey message=${envelope.messageId} contact=$contactId items=${itemIds.size} " +
        "carrier_bytes=${carrierText.encodeToByteArray().size} cleaned=$cleaned",
    )
    return Result.success(
      PopopxSMPBridgeReceipt(relayReference = "smp-$contactId-${itemIds.last()}")
    )
  }

  /**
   * Tells the receiver which SMP wire id the core minted for a bridge-uplifted message whose carrier
   * was sealed under the router id. Sent as a small internal control row and deleted immediately;
   * bypasses the bridge delivery gates so it can never be mistaken for a user message.
   */
  suspend fun sendRouterWireBinding(routerId: String, wireId: String, contactId: Long): Boolean {
    if (contactId <= 0L) return false
    val binding = PopopxMeshWireBinding.of(routerId, wireId) ?: return false
    val text = binding.encodedText() ?: return false
    val itemIds = try {
      sendCarrier(contactId, text)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "PPXBRG1_BIND: send failed router_id=${binding.messageId.take(8)} contact=$contactId")
      return false
    }
    if (itemIds.isEmpty()) {
      Log.w("POPOPX_MESH", "PPXBRG1_BIND: send failed router_id=${binding.messageId.take(8)} contact=$contactId")
      return false
    }
    val cleaned = try {
      deleteInternal(contactId, itemIds)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "carrier_cleanup_failed contact=$contactId reason=${e::class.simpleName}")
      false
    }
    Log.i(
      "POPOPX_MESH",
      "PPXBRG1_BIND: sent router_id=${binding.messageId.take(8)} wire_id=${binding.sharedMsgId.take(8)} " +
        "contact=$contactId cleaned=${if (cleaned) 1 else 0}",
    )
    return true
  }

  private fun allowDelivery(now: Long): Boolean {
    val windowStart = now - PopopxMeshBridgeLimits.rateWindowMillis
    synchronized(lock) {
      while (deliveries.isNotEmpty() && deliveries.first() < windowStart) deliveries.removeFirst()
      if (deliveries.size >= PopopxMeshBridgeLimits.maxDeliveriesPerWindow) return false
      deliveries.addLast(now)
      return true
    }
  }

  private fun validId(id: String, limit: Int): Boolean {
    val trimmed = id.trim()
    return trimmed.isNotEmpty() && trimmed.encodeToByteArray().size <= limit
  }

  private fun resolveContactId(header: PopopxMeshSMPDeliveryHeader): Long? {
    val targetKey = header.recipientKey.trim()
    val targetRelay = header.relayAddress.trim()
    if (targetKey.isEmpty() || targetRelay.isEmpty()) return null
    val list = contacts()
    list.firstOrNull { it.contactLink?.trim() == targetKey }?.let { return it.contactId }
    if (header.queueID == null) return null
    for (contact in list) {
      val link = contact.contactLink?.trim().orEmpty()
      if (link.isEmpty()) continue
      val candidate = PopopxMeshBridgeHeaderBuilder.header(link) ?: continue
      if (candidate.relayAddress == targetRelay && candidate.queueID == header.queueID) {
        return contact.contactId
      }
    }
    return null
  }

  companion object {
    private const val CARRIER_READY_WAIT_MILLIS: Long = 15_000L
    private const val CARRIER_READY_POLL_MILLIS: Long = 100L

    val shared: PopopxMeshBridgeProductionDelivery by lazy {
      PopopxMeshBridgeProductionDelivery(
        enabled = {
          PopopxMeshKillSwitch.shared.isEnabled.value &&
            PopopxMeshAdvancedSettings().allowAnonymousBridge()
        },
        online = { PopopxDirectMeshChat.networkOnline(ChatModel.networkInfo.value) },
        contacts = ::productionContacts,
        sendCarrier = ::sendTextToContact,
        deleteInternal = ::deleteInternalItems,
      )
    }

    suspend fun sendDirectCarrier(contactId: Long, envelope: PopopxMeshBridgeEnvelope): Result<PopopxSMPBridgeReceipt> =
      shared.deliverDirectCarrier(contactId, envelope)

    suspend fun sendRouterWireBinding(routerId: String, wireId: String, contactId: Long): Boolean =
      shared.sendRouterWireBinding(routerId, wireId, contactId)

    /**
     * Opens a decoded `PPXBRG1:` payload with the mounted mesh identity, falling back to the stored
     * identity without generating a fresh key or starting the radio (needed for cold-start SQL scrub).
     */
    fun openCarrier(carrier: PopopxMeshBridgeCarrier): String? =
      openCarrierEnvelope(carrier)?.text

    /** Same open as [openCarrier], plus the AEAD-authenticated original sender key. */
    fun openCarrierEnvelope(carrier: PopopxMeshBridgeCarrier): PopopxMeshBridgeOpened? {
      val mounted = runCatching {
        PopopxMeshKillSwitch.shared.engine()?.openBridgeEnvelope(carrier.ciphertext, carrier.messageId)
      }.getOrNull()
      if (mounted != null) return mounted
      val stored = runCatching {
        PopopxMeshSecretStore().data(
          PopopxMeshSecretStore.IDENTITY_SERVICE,
          PopopxMeshSecretStore.IDENTITY_ACCOUNT,
        )
      }.getOrNull() ?: return null
      val identity = PopopxMeshIdentity.of(stored) ?: return null
      return runCatching {
        PopopxMeshBridgeCrypto.openEnvelope(carrier.ciphertext, carrier.messageId, identity)
      }.getOrNull()
    }

    fun openCarrierPayload(carrier: PopopxMeshBridgeCarrier): PopopxMeshBridgeOpenedPayload? {
      val mounted = runCatching {
        PopopxMeshKillSwitch.shared.engine()?.openBridgeEnvelope(carrier.ciphertext, carrier.messageId)
      }.getOrNull()
      val identity = if (mounted != null) {
        null
      } else {
        runCatching {
          PopopxMeshSecretStore().data(
            PopopxMeshSecretStore.IDENTITY_SERVICE,
            PopopxMeshSecretStore.IDENTITY_ACCOUNT,
          )
        }.getOrNull()?.let { PopopxMeshIdentity.of(it) }
      }
      val opened = if (mounted != null) mounted else {
        val loaded = identity ?: return null
        runCatching {
          PopopxMeshBridgeCrypto.openEnvelope(carrier.ciphertext, carrier.messageId, loaded)
        }.getOrNull()
      } ?: return null
      val payload = PopopxMeshBridgeCrypto.parseInnerPayload(opened.text) ?: return null
      return PopopxMeshBridgeOpenedPayload(
        text = payload.text,
        replyBeacon = payload.replyBeacon,
        senderPublicKey = opened.senderPublicKey,
      )
    }

    fun openCarrierText(rawText: String): String? {
      if (!rawText.startsWith(PopopxMeshBridgeCarrier.WIRE_PREFIX)) return null
      val carrier = PopopxMeshBridgeCarrier.decode(rawText) ?: return null
      val opened = openCarrier(carrier) ?: return null
      val payload = PopopxReverseMeshBridgeCodec.decodeBridgePayload(opened) ?: return null
      return payload.text.takeIf { !it.contains(PopopxMeshBridgeCarrier.WIRE_PREFIX) }
    }

    /**
     * Deletes a duplicate main-SMP row directly from the database without touching UI state: the
     * caller suppresses it before it is ever inserted into ChatModel.
     */
    suspend fun discardInternalItem(rhId: Long?, chatInfo: ChatInfo, itemId: Long): Boolean {
      if (itemId <= 0L) return false
      val deletions = try {
        ChatModel.controller.apiDeleteChatItemsQuiet(
          rh = rhId,
          type = chatInfo.chatType,
          id = chatInfo.apiId,
          scope = chatInfo.groupChatScope(),
          itemIds = listOf(itemId),
          mode = CIDeleteMode.cidmInternal,
        )
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "internal_item_delete_error item=$itemId reason=${e::class.simpleName}")
        return false
      }
      return deletions != null
    }

    suspend fun discardInternalItems(rhId: Long?, chatInfo: ChatInfo, itemIds: List<Long>): Int {
      val valid = itemIds.filter { it > 0L }.distinct()
      if (valid.isEmpty()) return 0
      val deletions = try {
        ChatModel.controller.apiDeleteChatItemsQuiet(
          rh = rhId,
          type = chatInfo.chatType,
          id = chatInfo.apiId,
          scope = chatInfo.groupChatScope(),
          itemIds = valid,
          mode = CIDeleteMode.cidmInternal,
        )
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "internal_items_delete_error count=${valid.size} reason=${e::class.simpleName}")
        return 0
      }
      return if (deletions != null) valid.size else 0
    }

    /** Verified `.cidmInternal` removal of a carrier row that must never remain or show in history. */
    suspend fun discardInboundCarrier(rhId: Long?, chatInfo: ChatInfo, itemId: Long): Boolean {
      val verified = PopopxMeshCarrierStore.production.deleteCarrierItem(rhId, itemId)
      if (verified) {
        Log.i("POPOPX_MESH", "bridge_carrier_discarded item=$itemId verified=1")
        return true
      }
      try {
        ChatModel.controller.apiDeleteChatItemsQuiet(
          rh = rhId,
          type = chatInfo.chatType,
          id = chatInfo.apiId,
          scope = chatInfo.groupChatScope(),
          itemIds = listOf(itemId),
          mode = CIDeleteMode.cidmInternal,
        )
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "bridge_carrier_discard_failed item=$itemId reason=${e::class.simpleName}")
      }
      Log.w("POPOPX_MESH", "bridge_carrier_discard_unverified item=$itemId")
      return false
    }

    fun productionContacts(): List<PopopxMeshBridgeContact> =
    ChatModel.chats.value.mapNotNull { chat ->
        if (popopxHidesSilentChat(chat.chatInfo)) return@mapNotNull null
        val direct = chat.chatInfo as? ChatInfo.Direct ?: return@mapNotNull null
        val link = direct.contact.contactLink?.trim()
        if (link.isNullOrEmpty()) null else PopopxMeshBridgeContact(direct.contact.contactId, link)
      }

    /** Every contact with a live direct chat, whether or not it still carries a contactLink. */
    fun productionDirectContactIds(): Set<Long> =
      ChatModel.chats.value.mapNotNull { chat ->
        if (popopxHidesSilentChat(chat.chatInfo)) return@mapNotNull null
        val direct = chat.chatInfo as? ChatInfo.Direct ?: return@mapNotNull null
        direct.contact.contactId.takeIf { it > 0L }
      }.toSet()

    /**
     * Resolves the original sender's mesh key to an existing direct friend chat. Only explicit
     * binding/link records count; matching on the relay contact would misfile the message.
     */
    fun productionBridgeSenderContact(senderMeshPublicKeyHex: String): Long? {
      val key = senderMeshPublicKeyHex.trim().lowercase()
      if (!key.isMeshPublicKey()) return null
      val publicKey = key.meshHexToBytes() ?: return null
      if (!PopopxReverseMeshBridgeCodec.isValidPublicKeyBytes(publicKey)) return null
      val live = runCatching { productionDirectContactIds() }.getOrDefault(emptySet())
      if (live.isEmpty()) return null
      val boundId = runCatching {
        PopopxMeshBindingStore(PopopxMeshSecretStore()).get(key)?.contactId
      }.getOrNull()
      if (boundId != null && boundId in live && ChatModel.getContactChat(boundId) != null) return boundId
      val fingerprint = PopopxMeshIdentity.fingerprintHex(publicKey)
      val links = runCatching {
        PopopxMeshContactLinkStore(PopopxMeshSecretStore()).forFingerprint(fingerprint)
      }.getOrDefault(emptyList()).sortedByDescending { it.updatedAtMillis }
      for (link in links) {
        if (link.contactId in live && ChatModel.getContactChat(link.contactId) != null) return link.contactId
      }
      return null
    }

    fun productionBridgeSenderNickname(senderMeshPublicKeyHex: String): String? {
      val key = senderMeshPublicKeyHex.trim().lowercase()
      if (!key.isMeshPublicKey()) return null
      return runCatching {
        PopopxMeshBindingStore(PopopxMeshSecretStore()).get(key)?.nickname?.trim()?.takeIf { it.isNotEmpty() }
      }.getOrNull()
    }

    /**
     * Creates (or reuses) a standalone bridge-incoming chat named after the sender nickname or the
     * short public key, so the message never lands in the relay node's conversation.
     */
    suspend fun ensureBridgeIncomingChat(
      senderMeshPublicKeyHex: String,
      displayName: String,
      remoteHostId: Long?,
    ): Long? {
      val key = senderMeshPublicKeyHex.trim().lowercase()
      if (!key.isMeshPublicKey()) return null
      return withContext(Dispatchers.Main) {
        val contactId = PopopxBridgeIncomingChats.contactIdFor(key)
        if (ChatModel.getContactChat(contactId) != null) return@withContext contactId
        val name = displayName.trim().take(60).ifEmpty { key.take(8) }
        val now = Clock.System.now()
        val contact = Contact(
          contactId = contactId,
          localDisplayName = name,
          profile = LocalProfile(
            profileId = contactId,
            displayName = name,
            fullName = name,
            shortDescr = null,
            localAlias = "",
          ),
          activeConn = null,
          contactUsed = true,
          contactStatus = ContactStatus.Active,
          chatSettings = ChatSettings.defaults,
          userPreferences = ChatPreferences.sampleData,
          mergedPreferences = ContactUserPreferences.sampleData,
          createdAt = now,
          updatedAt = now,
          chatTs = null,
          preparedContact = null,
          contactRequestId = null,
          contactGrpInvSent = false,
          chatTags = emptyList(),
          chatItemTTL = null,
          chatDeleted = false,
        )
        ChatModel.chatsContext.addChat(
          Chat(
            remoteHostId = remoteHostId,
            chatInfo = ChatInfo.Direct(contact),
            chatItems = emptyList(),
          )
        )
        Log.i("POPOPX_MESH", "bridge_incoming_chat_created contact=$contactId sender=${key.take(8)}")
        contactId
      }
    }

    /**
     * Rebuilds the list rows and in-memory history of active standalone bridge chats from the
     * durable synthetic ledger. Runs after the chat list is replaced at startup/reload so a cold
     * launch keeps both the list preview and the bubbles inside the synthetic conversation.
     */
    suspend fun restoreBridgeIncomingChatRows(
      store: PopopxSyntheticInboxStore = PopopxSyntheticInboxStore.shared,
      chatsCtx: ChatModel.ChatsContext = ChatModel.chatsContext,
    ): Int {
      val messages = withContext(Dispatchers.IO) {
        try {
          store.messages()
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          Log.w("POPOPX_MESH", "bridge_incoming_restore_read_failed reason=${e::class.simpleName}")
          emptyList()
        }
      }
      val plan = withContext(Dispatchers.IO) { PopopxMeshBridgeIncomingChatRestore.plan(messages) }
      if (plan.contacts.isEmpty()) return 0
      return withContext(Dispatchers.Main) {
        var restored = 0
        val ordered = plan.contacts.sortedBy { it.timeline.lastOrNull()?.receivedAtMs ?: 0L }
        for (contact in ordered) {
          PopopxBridgeIncomingChats.register(contact.senderMeshPublicKeyHex)
          val items = contact.timeline.map { entry ->
            if (entry.isOutbound) entry.toChatItem() else entry.toChatItem(status = CIStatus.RcvRead())
          }
          for (item in items) {
            PopopxBridgeIncomingChats.recordItem(contact.contactId, item)
          }
          val existing = chatsCtx.chats.value.firstOrNull { chat ->
            val direct = chat.chatInfo as? ChatInfo.Direct
            direct != null && direct.apiId == contact.contactId
          }
          if (existing != null) {
            val latest = items.lastOrNull()
            val currentPreview = existing.chatItems.lastOrNull()
            val preview = when {
              latest == null -> currentPreview
              currentPreview == null -> latest
              latest.meta.itemTs >= currentPreview.meta.itemTs -> latest
              else -> currentPreview
            }
            if (preview != null) {
              val previewTs = preview.meta.itemTs
              val direct = existing.chatInfo as? ChatInfo.Direct
              val updatedInfo = if (direct != null) {
                val current = direct.contact
                val chatTs = current.chatTs?.let { if (it >= previewTs) it else previewTs } ?: previewTs
                val updatedAt = if (current.updatedAt >= previewTs) current.updatedAt else previewTs
                ChatInfo.Direct(
                  current.copy(
                    chatTs = chatTs,
                    updatedAt = updatedAt,
                  )
                )
              } else {
                existing.chatInfo
              }
              val updatedChat = existing.copy(
                chatInfo = updatedInfo,
                chatItems = arrayListOf(preview),
              )
              if (updatedChat != existing) {
                chatsCtx.replaceChat(existing.remoteHostId, existing.id, updatedChat)
              }
            }
            if (ChatModel.chatId.value == existing.id) {
              val active = chatsCtx.chatItems.value
              val merged = PopopxSyntheticInboxReconciler.mergeChronological(active, items)
              if (merged.size > active.size) {
                chatsCtx.chatItems.value = SnapshotStateList<ChatItem>().apply { addAll(merged) }
              }
            }
            Log.i(
              "POPOPX_MESH",
              "bridge_incoming_chat_refreshed contact=${contact.contactId} " +
                "sender=${contact.senderMeshPublicKeyHex.take(8)} items=${items.size}",
            )
            continue
          }
          val name = productionBridgeSenderNickname(contact.senderMeshPublicKeyHex)
            ?.take(60)?.ifEmpty { null }
            ?: contact.senderMeshPublicKeyHex.take(8)
          val now = Clock.System.now()
          val latestTs = items.lastOrNull()?.meta?.itemTs ?: now
          val restoredContact = Contact(
            contactId = contact.contactId,
            localDisplayName = name,
            profile = LocalProfile(
              profileId = contact.contactId,
              displayName = name,
              fullName = name,
              shortDescr = null,
              localAlias = "",
            ),
            activeConn = null,
            contactUsed = true,
            contactStatus = ContactStatus.Active,
            chatSettings = ChatSettings.defaults,
            userPreferences = ChatPreferences.sampleData,
            mergedPreferences = ContactUserPreferences.sampleData,
            createdAt = latestTs,
            updatedAt = latestTs,
            chatTs = latestTs,
            preparedContact = null,
            contactRequestId = null,
            contactGrpInvSent = false,
            chatTags = emptyList(),
            chatItemTTL = null,
            chatDeleted = false,
          )
          val preview = items.lastOrNull()?.let { arrayListOf(it) } ?: emptyList()
          chatsCtx.addChat(
            Chat(
              remoteHostId = null,
              chatInfo = ChatInfo.Direct(restoredContact),
              chatItems = preview,
            )
          )
          restored++
          Log.i(
            "POPOPX_MESH",
            "bridge_incoming_chat_restored contact=${contact.contactId} " +
              "sender=${contact.senderMeshPublicKeyHex.take(8)} items=${items.size}",
          )
        }
        restored
      }
    }

    /**
     * Confirms a reverse reply in the chat that sent it, even when the ACK arrived on the relay
     * transport chat. Updates the open ChatModel item in place and any bridge memory copy.
     */
    suspend fun applyReverseAckDelivered(targetContactId: Long, messageId: String): Boolean {
      if (targetContactId <= 0L) return false
      val key = PopopxSyntheticInboxStore.normalizeKey(messageId) ?: return false
      val status = CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete)
      val memoryUpdated = PopopxBridgeIncomingChats.updateSentMessageStatus(targetContactId, key, status) != null
      val syntheticUpdated = try {
        PopopxSyntheticInboxStore.shared.setOutboundStatus(key, PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "synthetic_inbox_status_failed reason=${e::class.simpleName}")
        false
      }
      val ledgerUpdated = try {
        PopopxOfflineMessaging.markDelivered(targetContactId, key)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "reverse_ack_ledger_failed reason=${e::class.simpleName}")
        false
      }
      return withContext(Dispatchers.Main) {
        val chat = ChatModel.getContactChat(targetContactId)
        if (chat == null) {
          Log.i(
            "POPOPX_MESH",
            "reverse_ack_ui_refresh target=$targetContactId message=${messageId.take(128)} " +
              "memory=$memoryUpdated ledger=$ledgerUpdated chat=0",
          )
          return@withContext memoryUpdated || ledgerUpdated || syntheticUpdated
        }
        val active = if (ChatModel.chatId.value == chat.id) {
          ChatModel.chatsContext.chatItems.value
        } else {
          emptyList()
        }
        val item = (active + chat.chatItems).firstOrNull { it.matchesReverseAckMessage(key) }
        if (item == null) {
          Log.i(
            "POPOPX_MESH",
            "reverse_ack_ui_refresh target=$targetContactId message=${messageId.take(128)} " +
              "memory=$memoryUpdated ledger=$ledgerUpdated item=0",
          )
          return@withContext memoryUpdated || ledgerUpdated || syntheticUpdated
        }
        val updated = item.withStatus(status)
        ChatModel.chatsContext.upsertChatItem(chat.remoteHostId, chat.chatInfo, updated)
        ChatModel.secondaryChatsContext.value?.updateChatItem(chat.chatInfo, updated)
        Log.i(
          "POPOPX_MESH",
          "reverse_ack_ui_refresh target=$targetContactId message=${messageId.take(128)} " +
            "item=${updated.id} memory=$memoryUpdated ledger=$ledgerUpdated status=delivered",
        )
        true
      }
    }

    internal suspend fun awaitCarrierReady(
      contactId: Long,
      timeoutMillis: Long = CARRIER_READY_WAIT_MILLIS,
      pollMillis: Long = CARRIER_READY_POLL_MILLIS,
    ): Boolean {
      val deadline = Clock.System.now().toEpochMilliseconds() + timeoutMillis.coerceAtLeast(0L)
      val poll = pollMillis.coerceAtLeast(1L)
      var waiting = false
      while (true) {
        val ready = PopopxSilentChatMask.isContactReady(contactId) ||
          ChatModel.getContactChat(contactId)?.let { chat ->
            (chat.chatInfo as? ChatInfo.Direct)?.contact?.sndReady == true
          } == true
        if (ready) return true
        if (Clock.System.now().toEpochMilliseconds() >= deadline) {
          if (waiting) {
            Log.w("POPOPX_MESH", "carrier_send_ready_timeout contact=$contactId not_ready=1")
          }
          return false
        }
        if (!waiting) {
          waiting = true
          Log.i("POPOPX_MESH", "carrier_send_waiting_ready contact=$contactId")
        }
        delay(poll)
      }
    }

    suspend fun sendTextToContact(
      contactId: Long,
      carrierText: String,
      readyTimeoutMillis: Long = CARRIER_READY_WAIT_MILLIS,
    ): List<Long> {
      if (contactId <= 0L) return emptyList()
      val chat = ChatModel.getContactChat(contactId)
      if (!awaitCarrierReady(contactId, readyTimeoutMillis)) {
        Log.w("POPOPX_MESH", "carrier_send_skipped contact=$contactId reason=not_ready")
        return emptyList()
      }
      val rhId = chat?.remoteHostId
        ?: ChatModel.currentUser.value?.remoteHostId
        ?: ChatModel.currentRemoteHost.value?.remoteHostId
      val outcome = try {
        ChatModel.controller.apiSendMessagesQuiet(
          rh = rhId,
          type = ChatType.Direct,
          id = contactId,
          scope = null,
          sendAsGroup = false,
          live = false,
          ttl = null,
          sign = false,
          composedMessages = listOf(ComposedMessage(null, null, MsgContent.MCText(carrierText), mapOf())),
        )
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "carrier_send_failed contact=$contactId reason=${e::class.simpleName}")
        return emptyList()
      }
      return when (outcome) {
        is PopopxSendOutcome.Sent -> outcome.chatItems.map { it.chatItem.id }
        is PopopxSendOutcome.Failed -> {
          Log.w(
            "POPOPX_MESH",
            "carrier_send_failed contact=$contactId not_ready=${if (outcome.contactNotReady) 1 else 0} " +
              "response=${outcome.responseType}",
          )
          emptyList()
        }
      }
    }

    /** A relay contact needs a live writable direct connection; stale mask readiness alone is not enough. */
    fun isCarrierContactUsable(contactId: Long): Boolean {
      if (contactId <= 0L) return false
      val chat = runCatching { ChatModel.getContactChat(contactId) }.getOrNull() ?: return false
      val contact = (chat.chatInfo as? ChatInfo.Direct)?.contact ?: return false
      return contact.sndReady
    }

    suspend fun deleteInternalItems(contactId: Long, itemIds: List<Long>): Boolean {
      if (contactId <= 0L) return true
      val chat = ChatModel.getContactChat(contactId)
      val rhId = chat?.remoteHostId
        ?: ChatModel.currentUser.value?.remoteHostId
        ?: ChatModel.currentRemoteHost.value?.remoteHostId
      val deletions = try {
        ChatModel.controller.apiDeleteChatItemsQuiet(
          rh = rhId,
          type = chat?.chatInfo?.chatType ?: ChatType.Direct,
          id = chat?.chatInfo?.apiId ?: contactId,
          scope = chat?.chatInfo?.groupChatScope(),
          itemIds = itemIds,
          mode = CIDeleteMode.cidmInternal,
        )
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "carrier_cleanup_failed contact=$contactId reason=${e::class.simpleName}")
        null
      } ?: return false
      if (chat == null) return true
      withContext(Dispatchers.Main) {
        for (deletion in deletions) {
          val toChatItem = deletion.toChatItem
          if (toChatItem != null) {
            ChatModel.chatsContext.upsertChatItem(rhId, toChatItem.chatInfo, toChatItem.chatItem)
          } else {
            ChatModel.chatsContext.removeChatItem(
              rhId,
              deletion.deletedChatItem.chatInfo,
              deletion.deletedChatItem.chatItem,
            )
          }
          ChatModel.chatsContext.updateChatInfo(rhId, deletion.deletedChatItem.chatInfo)
        }
      }
      return true
    }
  }
}
