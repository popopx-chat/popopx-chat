package chat.popopx.common.mesh

import chat.popopx.common.model.API
import chat.popopx.common.model.CC
import chat.popopx.common.model.CR
import chat.popopx.common.model.CIDeleteMode
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatError
import chat.popopx.common.model.ChatErrorType
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.ChatPreferences
import chat.popopx.common.model.ChatSettings
import chat.popopx.common.model.ComposedMessage
import chat.popopx.common.model.Contact
import chat.popopx.common.model.ContactStatus
import chat.popopx.common.model.ContactUserPreferences
import chat.popopx.common.model.LocalProfile
import chat.popopx.common.model.MsgContent
import chat.popopx.common.model.MsgReceiptStatus
import chat.popopx.common.model.SndCIStatusProgress
import chat.popopx.common.platform.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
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

/** Process-lifetime synthetic contact ids for original senders without a local direct friend chat. */
object PopopxBridgeIncomingChats {
  private const val FIRST_SYNTHETIC_CONTACT_ID: Long = 9_000_000_000L
  private val lock = Any()
  private val bySender = LinkedHashMap<String, Long>()
  private val itemsByContact = LinkedHashMap<Long, MutableList<ChatItem>>()
  private val replyBeaconExpiryByContact = LinkedHashMap<Long, Long>()
  private var nextId: Long = FIRST_SYNTHETIC_CONTACT_ID

  fun contactIdFor(senderMeshPubKeyHex: String): Long {
    val key = senderMeshPubKeyHex.trim().lowercase()
    return synchronized(lock) {
      bySender[key] ?: (nextId++).also { bySender[key] = it }
    }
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
    contactId > 0L && (bySender.containsValue(contactId) || itemsByContact.containsKey(contactId))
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
) : PopopxSMPBridgeDelivering {
  private val lock = Any()
  private val deliveries = ArrayDeque<Long>()

  override suspend fun deliverBridgeEnvelope(envelope: PopopxMeshBridgeEnvelope): Result<PopopxSMPBridgeReceipt> {
    if (!enabled()) return Result.failure(PopopxMeshBridgeError.Disabled)
    if (!online()) return Result.failure(PopopxMeshBridgeError.Offline)
    validateEnvelope(envelope)?.let { return Result.failure(it) }
    if (!allowDelivery(nowMillis())) return Result.failure(PopopxMeshBridgeError.RateLimited)
    val contactId = resolveContactId(envelope.smpHeader)
      ?: return Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
    return sendCarrierEnvelope(contactId, envelope, "bridge_smp_delivery")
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
    val cleaned = runCatching { deleteInternal(contactId, itemIds) }.getOrDefault(false)
    Log.i(
      "POPOPX_MESH",
      "$logKey message=${envelope.messageId} contact=$contactId items=${itemIds.size} " +
        "carrier_bytes=${carrierText.encodeToByteArray().size} cleaned=$cleaned",
    )
    return Result.success(
      PopopxSMPBridgeReceipt(relayReference = "smp-$contactId-${itemIds.last()}")
    )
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
    private const val CARRIER_SEND_ATTEMPTS: Int = 6
    private const val CARRIER_SEND_RETRY_DELAY_MILLIS: Long = 700L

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

    fun openCarrierText(rawText: String): String? {
      if (!rawText.startsWith(PopopxMeshBridgeCarrier.WIRE_PREFIX)) return null
      val carrier = PopopxMeshBridgeCarrier.decode(rawText) ?: return null
      val opened = openCarrier(carrier) ?: return null
      val payload = PopopxReverseMeshBridgeCodec.decodeBridgePayload(opened) ?: return null
      return payload.text.takeIf { !it.contains(PopopxMeshBridgeCarrier.WIRE_PREFIX) }
    }

    /** Verified `.cidmInternal` removal of a carrier row that must never remain or show in history. */
    suspend fun discardInboundCarrier(rhId: Long?, chatInfo: ChatInfo, itemId: Long): Boolean {
      val verified = PopopxMeshCarrierStore.production.deleteCarrierItem(rhId, itemId)
      if (verified) {
        Log.i("POPOPX_MESH", "bridge_carrier_discarded item=$itemId verified=1")
        return true
      }
      runCatching {
        ChatModel.controller.apiDeleteChatItems(
          rh = rhId,
          type = chatInfo.chatType,
          id = chatInfo.apiId,
          scope = chatInfo.groupChatScope(),
          itemIds = listOf(itemId),
          mode = CIDeleteMode.cidmInternal,
        )
      }.onFailure {
        Log.w("POPOPX_MESH", "bridge_carrier_discard_failed item=$itemId reason=${it::class.simpleName}")
      }
      Log.w("POPOPX_MESH", "bridge_carrier_discard_unverified item=$itemId")
      return false
    }

    fun productionContacts(): List<PopopxMeshBridgeContact> =
    ChatModel.chats.value.mapNotNull { chat ->
        val direct = chat.chatInfo as? ChatInfo.Direct ?: return@mapNotNull null
        val link = direct.contact.contactLink?.trim()
        if (link.isNullOrEmpty()) null else PopopxMeshBridgeContact(direct.contact.contactId, link)
      }

    /** Every contact with a live direct chat, whether or not it still carries a contactLink. */
    fun productionDirectContactIds(): Set<Long> =
      ChatModel.chats.value.mapNotNull { chat ->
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
     * Confirms a reverse reply in the chat that sent it, even when the ACK arrived on the relay
     * transport chat. Updates the open ChatModel item in place and any bridge memory copy.
     */
    suspend fun applyReverseAckDelivered(targetContactId: Long, messageId: String): Boolean {
      if (targetContactId <= 0L) return false
      val key = PopopxSyntheticInboxStore.normalizeKey(messageId) ?: return false
      val status = CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete)
      val memoryUpdated = PopopxBridgeIncomingChats.updateSentMessageStatus(targetContactId, key, status) != null
      val ledgerUpdated = try {
        PopopxOfflineMessaging.markDelivered(targetContactId, key)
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
          return@withContext memoryUpdated || ledgerUpdated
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
          return@withContext memoryUpdated || ledgerUpdated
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

    suspend fun sendTextToContact(contactId: Long, carrierText: String): List<Long> {
      val chat = ChatModel.getContactChat(contactId) ?: return emptyList()
      val cInfo = chat.chatInfo
      val cmd = CC.ApiSendMessages(
        type = cInfo.chatType,
        id = cInfo.apiId,
        scope = cInfo.groupChatScope(),
        sendAsGroup = cInfo.sendAsGroup,
        live = false,
        ttl = null,
        sign = false,
        composedMessages = listOf(ComposedMessage(null, null, MsgContent.MCText(carrierText), mapOf())),
      )
      for (attempt in 1..CARRIER_SEND_ATTEMPTS) {
        val r = ChatModel.controller.sendCmd(chat.remoteHostId, cmd, log = false)
        if (r is API.Result && r.res is CR.NewChatItems) return r.res.chatItems.map { it.chatItem.id }
        val notReady = ((r as? API.Error)?.err as? ChatError.ChatErrorChat)?.errorType is ChatErrorType.ContactNotReady
        Log.w(
          "POPOPX_MESH",
          "carrier_send_failed contact=$contactId attempt=$attempt " +
            "not_ready=${if (notReady) 1 else 0} response=${r.responseType}",
        )
        if (!notReady || attempt == CARRIER_SEND_ATTEMPTS) return emptyList()
        Log.i("POPOPX_MESH", "carrier_send_retry contact=$contactId attempt=$attempt")
        delay(CARRIER_SEND_RETRY_DELAY_MILLIS)
      }
      return emptyList()
    }

    suspend fun deleteInternalItems(contactId: Long, itemIds: List<Long>): Boolean {
      val chat = ChatModel.getContactChat(contactId) ?: return false
      val cInfo = chat.chatInfo
      val rhId = chat.remoteHostId
      val deletions = ChatModel.controller.apiDeleteChatItems(
        rh = rhId,
        type = cInfo.chatType,
        id = cInfo.apiId,
        scope = cInfo.groupChatScope(),
        itemIds = itemIds,
        mode = CIDeleteMode.cidmInternal,
      ) ?: return false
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
