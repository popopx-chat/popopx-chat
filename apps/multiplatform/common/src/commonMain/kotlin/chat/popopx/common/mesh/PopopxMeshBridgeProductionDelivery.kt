package chat.popopx.common.mesh

import chat.popopx.common.model.CIDeleteMode
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.ComposedMessage
import chat.popopx.common.model.MsgContent
import chat.popopx.common.platform.Log
import kotlinx.coroutines.Dispatchers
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
    if (envelope.localMeshOnly) return Result.failure(PopopxMeshBridgeError.LocalMeshOnly)
    if (!envelope.payloadKind.isSmallPayload) return Result.failure(PopopxMeshBridgeError.UnsupportedPayload)
    if (!validId(envelope.messageId, PopopxMeshBridgeLimits.maxMessageIdBytes) ||
      !validId(envelope.packetId, PopopxMeshBridgeLimits.maxPacketIdBytes) ||
      !PopopxMeshHopPolicy.isValid(envelope.hopTTL)
    ) {
      return Result.failure(PopopxMeshBridgeError.InvalidEnvelope)
    }
    if (!envelope.smpHeader.isValid) return Result.failure(PopopxMeshBridgeError.InvalidDeliveryHeader)
    if (envelope.ciphertext.isEmpty()) return Result.failure(PopopxMeshBridgeError.InvalidEnvelope)
    if (envelope.ciphertext.size > PopopxMeshBridgeLimits.maxCiphertextBytes) {
      return Result.failure(PopopxMeshBridgeError.OversizedCiphertext(PopopxMeshBridgeLimits.maxCiphertextBytes))
    }
    if (!allowDelivery(nowMillis())) return Result.failure(PopopxMeshBridgeError.RateLimited)
    val carrier = PopopxMeshBridgeCarrier.of(envelope)
      ?: return Result.failure(PopopxMeshBridgeError.InvalidEnvelope)
    val carrierText = carrier.encodedText()
      ?: return Result.failure(PopopxMeshBridgeError.InvalidEnvelope)
    val contactId = resolveContactId(envelope.smpHeader)
      ?: return Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
    val itemIds = sendCarrier(contactId, carrierText)
    if (itemIds.isEmpty()) {
      return Result.failure(PopopxMeshBridgeError.DeliveryRejected("smp_send_failed"))
    }
    val cleaned = runCatching { deleteInternal(contactId, itemIds) }.getOrDefault(false)
    Log.i(
      "POPOPX_MESH",
      "bridge_smp_delivery message=${envelope.messageId} contact=$contactId items=${itemIds.size} " +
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
    val shared: PopopxMeshBridgeProductionDelivery by lazy {
      PopopxMeshBridgeProductionDelivery(
        enabled = {
          PopopxMeshKillSwitch.shared.isEnabled.value &&
            PopopxMeshAdvancedSettings().allowAnonymousBridge()
        },
        online = { PopopxDirectMeshChat.networkOnline(ChatModel.networkInfo.value) },
        contacts = ::productionContacts,
        sendCarrier = ::sendCarrierToContact,
        deleteInternal = ::deleteInternalItems,
      )
    }

    /** Opens a decoded `PPXBRG1:` payload with the mounted mesh engine's identity. */
    fun openCarrier(carrier: PopopxMeshBridgeCarrier): String? =
      PopopxMeshKillSwitch.shared.engine()?.openBridgeCiphertext(carrier.ciphertext, carrier.messageId)

    /** Best-effort `.cidmInternal` removal of a carrier row that must never remain visible. */
    suspend fun discardInboundCarrier(rhId: Long?, chatInfo: ChatInfo, itemId: Long) {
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
    }

    private fun productionContacts(): List<PopopxMeshBridgeContact> =
    ChatModel.chats.value.mapNotNull { chat ->
        val direct = chat.chatInfo as? ChatInfo.Direct ?: return@mapNotNull null
        val link = direct.contact.contactLink?.trim()
        if (link.isNullOrEmpty()) null else PopopxMeshBridgeContact(direct.contact.contactId, link)
      }

    private suspend fun sendCarrierToContact(contactId: Long, carrierText: String): List<Long> {
      val chat = ChatModel.getContactChat(contactId) ?: return emptyList()
      val cInfo = chat.chatInfo
      val items = ChatModel.controller.apiSendMessages(
        rh = chat.remoteHostId,
        type = cInfo.chatType,
        id = cInfo.apiId,
        scope = cInfo.groupChatScope(),
        sendAsGroup = cInfo.sendAsGroup,
        live = false,
        ttl = null,
        sign = false,
        composedMessages = listOf(ComposedMessage(null, null, MsgContent.MCText(carrierText), mapOf())),
      ) ?: return emptyList()
      return items.map { it.chatItem.id }
    }

    private suspend fun deleteInternalItems(contactId: Long, itemIds: List<Long>): Boolean {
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
