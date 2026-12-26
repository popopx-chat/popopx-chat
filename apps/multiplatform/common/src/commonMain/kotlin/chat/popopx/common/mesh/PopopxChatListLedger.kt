package chat.popopx.common.mesh

import chat.popopx.common.eco.popopxHiddenPreviewItem
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.common.platform.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Snapshot of the app-private inbound/optimistic ledgers used by the chat list preview. Loading is
 * done off the composition thread; the stores bump their [PopopxSyntheticInboxStore.revision] /
 * [PopopxOfflineQueue.revision] flows on every successful mutation so callers only reload when needed.
 */
data class PopopxChatListLedgerSnapshot(
  val syntheticMessages: List<PopopxSyntheticInboxMessage> = emptyList(),
  val offlineEntries: List<PopopxOfflineQueueEntry> = emptyList(),
) {
  val isEmpty: Boolean
    get() = syntheticMessages.isEmpty() && offlineEntries.isEmpty()

  companion object {
    val Empty: PopopxChatListLedgerSnapshot = PopopxChatListLedgerSnapshot()

    fun load(
      synthetic: PopopxSyntheticInboxStore = PopopxSyntheticInboxStore.shared,
      queue: PopopxOfflineQueue = PopopxOfflineQueue.shared,
      nowMs: Long = System.currentTimeMillis(),
    ): PopopxChatListLedgerSnapshot = try {
      val offlineEntries = queue.entries(nowMs)
      PopopxOfflineQueueReconciler.restoreBridgeAckState(offlineEntries)
      PopopxChatListLedgerSnapshot(
        syntheticMessages = synthetic.messages(),
        offlineEntries = offlineEntries,
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "chat_list_ledger_load_failed reason=${e::class.simpleName}")
      Empty
    }

    suspend fun loadAsync(
      synthetic: PopopxSyntheticInboxStore = PopopxSyntheticInboxStore.shared,
      queue: PopopxOfflineQueue = PopopxOfflineQueue.shared,
      nowMs: Long = System.currentTimeMillis(),
    ): PopopxChatListLedgerSnapshot = withContext(Dispatchers.IO) {
      load(synthetic, queue, nowMs)
    }
  }
}

data class PopopxChatListPreview(
  val item: ChatItem?,
  val timestampMs: Long,
  val fromLocalLedger: Boolean,
)

object PopopxChatListLedger {
  /**
   * The newest item that the chat's detail timeline would show after restoring the local ledgers.
   * Mirrors [PopopxSyntheticInboxReconciler.restoreChatItems] and
   * [PopopxOfflineQueueReconciler.restoreChatItems]. A local row wins only when strictly newer than
   * the core last item (or core `chatTs` when no items are loaded); ties keep the core row.
   */
  fun effectivePreview(
    chat: Chat,
    snapshot: PopopxChatListLedgerSnapshot,
    hiddenPreview: (ChatItem) -> Boolean = ::popopxHiddenPreviewItem,
  ): PopopxChatListPreview {
    val coreItem = chat.chatItems.lastOrNull { !hiddenPreview(it) }
    val coreTsMs = coreItem?.meta?.itemTs?.toEpochMilliseconds()
      ?: chat.chatInfo.chatTs.toEpochMilliseconds()
    val fallback = PopopxChatListPreview(coreItem, coreTsMs, fromLocalLedger = false)
    val direct = chat.chatInfo as? ChatInfo.Direct ?: return fallback
    val contactId = direct.contact.contactId
    if (contactId <= 0L || snapshot.isEmpty) return fallback

    val existing = coreSharedKeys(chat.chatItems)
    val messages = snapshot.syntheticMessages
    val inbound = PopopxSyntheticInboxReconciler.pendingRestore(messages, contactId, existing)
    val crossCopies = PopopxSyntheticInboxReconciler.crossContactCopies(
      messages = messages,
      contactId = contactId,
      loadedSharedMessageIds = existing,
    )
    val outbound = if (PopopxMeshBridgeInboundRouting.isBridgeIncomingContactId(contactId)) {
      messages.filter { entry ->
        entry.routedContactId == contactId && entry.isOutbound &&
          entry.primaryKey !in existing &&
          (entry.wireKey == null || entry.wireKey !in existing)
      }
    } else {
      emptyList()
    }
    val syntheticItems = (inbound + outbound)
      .filterNot { entry ->
        entry.primaryKey in crossCopies || entry.wireKey in crossCopies
      }
      .sortedWith(compareBy({ it.receivedAtMs }, { it.localItemId }))
      .map { entry ->
        if (entry.isOutbound) entry.toChatItem() else entry.toChatItem(status = CIStatus.RcvRead())
      }
    val offlineItems = PopopxOfflineQueueReconciler
      .pendingRestore(snapshot.offlineEntries, contactId, existing)
      .map { it.toChatItem() }

    val latest = latestMergedLocal(syntheticItems + offlineItems, existing)
    if (latest != null) {
      val localTsMs = latest.meta.itemTs.toEpochMilliseconds()
      if (localTsMs > coreTsMs) {
        return PopopxChatListPreview(latest, localTsMs, fromLocalLedger = true)
      }
    }
    return fallback
  }

  /** Android home list ordering by `max(coreLastTs, localLedgerLastTs)`; ties keep the original order. */
  fun sortByEffectiveTimestamp(
    chats: List<Chat>,
    snapshot: PopopxChatListLedgerSnapshot,
    hiddenPreview: (ChatItem) -> Boolean = ::popopxHiddenPreviewItem,
  ): List<Chat> {
    if (snapshot.isEmpty || chats.size < 2) return chats
    return chats.withIndex().sortedWith(
      compareByDescending<IndexedValue<Chat>> {
        effectivePreview(it.value, snapshot, hiddenPreview).timestampMs
      }.thenBy { it.index }
    ).map { it.value }
  }

  private fun coreSharedKeys(items: List<ChatItem>): Set<String> {
    val keys = HashSet<String>()
    for (item in items) {
      PopopxSyntheticInboxStore.normalizeKey(item.meta.itemSharedMsgId)?.let { keys.add(it) }
      PopopxSyntheticInboxStore.normalizeKey(item.meta.msgUuid)?.let { keys.add(it) }
    }
    return keys
  }

  private fun latestMergedLocal(items: List<ChatItem>, existing: Set<String>): ChatItem? {
    if (items.isEmpty()) return null
    val sorted = items.sortedWith(compareBy({ it.meta.itemTs.toEpochMilliseconds() }, { it.id }))
    val ids = HashSet<Long>()
    val sharedKeys = HashSet<String>()
    var latest: ChatItem? = null
    for (item in sorted) {
      if (!ids.add(item.id)) continue
      val keys = listOfNotNull(
        PopopxSyntheticInboxStore.normalizeKey(item.meta.itemSharedMsgId),
        PopopxSyntheticInboxStore.normalizeKey(item.meta.msgUuid),
      )
      if (keys.any { it in existing || it in sharedKeys }) continue
      sharedKeys.addAll(keys)
      latest = item
    }
    return latest
  }
}
