package chat.popopx.common.mesh

import chat.popopx.common.model.API
import chat.popopx.common.model.CC
import chat.popopx.common.model.CR
import chat.popopx.common.model.CIDeleteMode
import chat.popopx.common.model.ChatError
import chat.popopx.common.model.ChatErrorType
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.ComposedMessage
import chat.popopx.common.model.MsgContent
import chat.popopx.common.platform.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

data class PopopxMeshBridgeContact(
  val contactId: Long,
  val contactLink: String?,
)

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
    fun openCarrier(carrier: PopopxMeshBridgeCarrier): String? {
      val mounted = runCatching {
        PopopxMeshKillSwitch.shared.engine()?.openBridgeCiphertext(carrier.ciphertext, carrier.messageId)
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
        PopopxMeshBridgeCrypto.open(carrier.ciphertext, carrier.messageId, identity)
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
