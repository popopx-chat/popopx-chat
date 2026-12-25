package chat.popopx.common.mesh

import chat.popopx.common.model.CIContent
import chat.popopx.common.model.CIDirection
import chat.popopx.common.model.CIMeta
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.ComposedMessage
import chat.popopx.common.model.MsgContent
import chat.popopx.common.model.MsgReceiptStatus
import chat.popopx.common.commerce.PopopxMembershipAction
import chat.popopx.common.commerce.PopopxMembershipGate
import chat.popopx.common.model.PopopxSendOutcome
import chat.popopx.common.model.SndCIStatusProgress
import chat.popopx.common.model.removeAllAndNotify
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.filesDir
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.Instant
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable(with = PopopxOfflinePhaseSerializer::class)
enum class PopopxOfflinePhase(val wire: String, val rank: Int) {
  QUEUED("queued", 0),
  SENT("sent", 1),
  DELIVERED("delivered", 2),
}

object PopopxOfflinePhaseSerializer : KSerializer<PopopxOfflinePhase> {
  override val descriptor: SerialDescriptor =
    PrimitiveSerialDescriptor("PopopxOfflinePhase", PrimitiveKind.STRING)

  override fun serialize(encoder: Encoder, value: PopopxOfflinePhase) {
    encoder.encodeString(value.wire)
  }

  override fun deserialize(decoder: Decoder): PopopxOfflinePhase =
    when (decoder.decodeString().trim().lowercase()) {
      "queued" -> PopopxOfflinePhase.QUEUED
      "sent", "carried" -> PopopxOfflinePhase.SENT
      "delivered" -> PopopxOfflinePhase.DELIVERED
      else -> PopopxOfflinePhase.QUEUED
    }
}

@Serializable
data class PopopxOfflineQueueEntry(
  @SerialName("message_id") val messageId: String,
  @SerialName("contact_id") val contactId: Long,
  @SerialName("text") val text: String,
  @SerialName("local_item_id") val localItemId: Long,
  @SerialName("created_at_ms") val createdAtMs: Long,
  @SerialName("updated_at_ms") val updatedAtMs: Long = createdAtMs,
  @SerialName("phase") val phase: PopopxOfflinePhase = PopopxOfflinePhase.QUEUED,
  @SerialName("ble_delivered") val bleDelivered: Boolean = phase != PopopxOfflinePhase.QUEUED,
  @SerialName("pending_smp") val pendingSmp: Boolean = phase == PopopxOfflinePhase.QUEUED,
  @SerialName("bridged_uplift") val bridgedUplift: Boolean = false,
  @SerialName("bridged_acked") val bridgedAcked: Boolean = false,
) {
  val key: String get() = PopopxOfflineQueue.normalizeKey(messageId) ?: ""

  fun status(): CIStatus = when (phase) {
    PopopxOfflinePhase.QUEUED -> CIStatus.SndQueued()
    PopopxOfflinePhase.SENT -> CIStatus.SndSent(SndCIStatusProgress.Complete)
    PopopxOfflinePhase.DELIVERED -> CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete)
  }

  fun toChatItem(): ChatItem {
    val ts = Instant.fromEpochMilliseconds(createdAtMs)
    return ChatItem(
      chatDir = CIDirection.DirectSnd(),
      meta = CIMeta.getSample(
        id = localItemId,
        ts = ts,
        text = text,
        status = status(),
        deletable = false,
        editable = false,
        msgUuid = messageId,
        itemSharedMsgId = messageId,
      ),
      content = CIContent.SndMsgContent(msgContent = MsgContent.MCText(text)),
      quotedItem = null,
      reactions = emptyList(),
      file = null,
    )
  }

  internal fun normalized(nowMs: Long): PopopxOfflineQueueEntry {
    val advanced = phase != PopopxOfflinePhase.QUEUED
    return copy(
      messageId = messageId.trim(),
      updatedAtMs = if (updatedAtMs <= 0L) createdAtMs else updatedAtMs,
      bleDelivered = bleDelivered || advanced,
      pendingSmp = if (advanced) false else pendingSmp,
    )
  }
}

@Serializable
private data class StoredOfflineQueue(
  val schemaVersion: Int = PopopxOfflineQueue.SCHEMA_VERSION,
  val entries: List<PopopxOfflineQueueEntry> = emptyList(),
)

/**
 * App-private JSON ledger for offline direct messages. Entries preserve the optimistic local row
 * across chat reloads and cold starts, and record whether the message already left over Bluetooth
 * so a later network restore only flushes entries that never reached any transport.
 */
class PopopxOfflineQueue(
  private val fileURL: File? = null,
  private val persists: Boolean = true,
  maxCount: Int = DEFAULT_MAX_COUNT,
  private val maxAgeMillis: Long = DEFAULT_MAX_AGE_MILLIS,
  private val filesRoot: () -> File = { filesDir },
) {
  private val lock = Any()
  private val maxCount: Int = maxOf(1, maxCount)
  private val memory = ArrayList<PopopxOfflineQueueEntry>()
  private val revisions = MutableStateFlow(0L)

  val revision: StateFlow<Long> = revisions

  @Suppress("unused")
  val isPersistent: Boolean get() = persists

  private fun bumpRevision() {
    revisions.value = revisions.value + 1L
  }

  fun append(entry: PopopxOfflineQueueEntry, nowMs: Long = entry.createdAtMs): Boolean = synchronized(lock) {
    val key = normalizeKey(entry.messageId) ?: return false
    val normalized = entry.normalized(nowMs)
    if (!persists) {
      pruneMemoryLocked(nowMs)
      if (memory.any { normalizeKey(it.messageId) == key }) return false
      memory.add(normalized)
      while (memory.size > maxCount) memory.removeAt(0)
      bumpRevision()
      return true
    }
    val current = readAllLocked()
    if (current.any { normalizeKey(it.messageId) == key }) return false
    val updated = (current + normalized).filterNot { isExpired(it, nowMs) }.takeLast(maxCount)
    return writeLocked(updated).also { if (it) bumpRevision() }
  }

  fun enqueue(entry: PopopxOfflineQueueEntry, nowMs: Long = entry.createdAtMs): Boolean =
    append(entry, nowMs)

  fun messages(nowMs: Long = System.currentTimeMillis()): List<PopopxOfflineQueueEntry> =
    entries(nowMs)

  fun entries(nowMs: Long = System.currentTimeMillis()): List<PopopxOfflineQueueEntry> = synchronized(lock) {
    if (!persists) {
      pruneMemoryLocked(nowMs)
      return memory.toList()
    }
    readAllLocked().filterNot { isExpired(it, nowMs) }
  }

  fun entries(contactId: Long, nowMs: Long = System.currentTimeMillis()): List<PopopxOfflineQueueEntry> =
    entries(nowMs)
      .filter { it.contactId == contactId }
      .sortedWith(compareBy({ it.createdAtMs }, { it.localItemId }))

  fun entry(messageId: String): PopopxOfflineQueueEntry? {
    val key = normalizeKey(messageId) ?: return null
    val all = synchronized(lock) {
      if (!persists) memory.toList() else readAllLocked()
    }
    return all.firstOrNull { normalizeKey(it.messageId) == key }
  }

  fun contains(messageId: String): Boolean = entry(messageId) != null

  /** Pure local queue still waiting for SMP after network restore: not sent over BLE or relayed. */
  fun pendingSmpEntries(nowMs: Long = System.currentTimeMillis()): List<PopopxOfflineQueueEntry> =
    entries(nowMs)
      .filter { it.phase == PopopxOfflinePhase.QUEUED && it.pendingSmp && !it.bleDelivered }
      .sortedWith(compareBy({ it.createdAtMs }, { it.localItemId }))

  /**
   * Never-sent queue rows regardless of `pendingSmp`. Pre-connect rows are queued with `pending_smp=0`
   * because no SMP link was ready yet; once the contact connects they must still be flushed instead
   * of staying queued forever.
   */
  fun queuedEntries(nowMs: Long = System.currentTimeMillis()): List<PopopxOfflineQueueEntry> =
    entries(nowMs)
      .filter { it.phase == PopopxOfflinePhase.QUEUED && !it.bleDelivered }
      .sortedWith(compareBy({ it.createdAtMs }, { it.localItemId }))

  fun queuedEntries(contactId: Long, nowMs: Long = System.currentTimeMillis()): List<PopopxOfflineQueueEntry> {
    if (contactId <= 0L) return emptyList()
    return queuedEntries(nowMs).filter { it.contactId == contactId }
  }

  /** Forward-only phase advancement; returns true only when the stored rank moved forward. */
  fun note(
    phase: PopopxOfflinePhase,
    messageId: String,
    nowMs: Long = System.currentTimeMillis(),
  ): Boolean = updateEntry(messageId) { current ->
    if (phase.rank <= current.phase.rank) {
      null
    } else {
      val advanced = phase != PopopxOfflinePhase.QUEUED
      current.copy(
        phase = phase,
        updatedAtMs = nowMs,
        bleDelivered = current.bleDelivered || advanced,
        pendingSmp = if (advanced) false else current.pendingSmp,
      )
    }
  }

  /** Marks the message as handed off by Bluetooth (direct BLE frame or trusted relay bridged_ack). */
  fun markBleSent(
    messageId: String,
    nowMs: Long = System.currentTimeMillis(),
    bridgedAcked: Boolean = false,
  ): Boolean = updateEntry(messageId) { current ->
    val nextPhase = if (current.phase.rank < PopopxOfflinePhase.SENT.rank) {
      PopopxOfflinePhase.SENT
    } else {
      current.phase
    }
    val nextBridgedAcked = current.bridgedAcked || bridgedAcked
    val changed = nextPhase != current.phase ||
      !current.bleDelivered ||
      current.pendingSmp ||
      nextBridgedAcked != current.bridgedAcked
    if (!changed) {
      null
    } else {
      current.copy(
        phase = nextPhase,
        updatedAtMs = nowMs,
        bleDelivered = true,
        pendingSmp = false,
        bridgedAcked = nextBridgedAcked,
      )
    }
  }

  /**
   * Persists the trusted relay `bridged_ack` single-check metadata alongside the sent phase so a
   * process restart can restore the bubble label from the ledger.
   */
  fun markBridgedAcked(
    messageId: String,
    nowMs: Long = System.currentTimeMillis(),
  ): Boolean = markBleSent(messageId, nowMs = nowMs, bridgedAcked = true)

  /** Marks a message whose mesh carrier was sealed under the router id before its SMP wire id exists. */
  fun markBridgedUplift(
    messageId: String,
    nowMs: Long = System.currentTimeMillis(),
  ): Boolean = updateEntry(messageId) { current ->
    if (current.bridgedUplift) {
      null
    } else {
      current.copy(bridgedUplift = true, updatedAtMs = nowMs)
    }
  }

  /** Records the peer's end-to-end delivery confirmation for this message. */
  fun markDelivered(
    messageId: String,
    nowMs: Long = System.currentTimeMillis(),
  ): Boolean = updateEntry(messageId) { current ->
    val changed = current.phase != PopopxOfflinePhase.DELIVERED || !current.bleDelivered || current.pendingSmp
    if (!changed) {
      null
    } else {
      current.copy(
        phase = PopopxOfflinePhase.DELIVERED,
        updatedAtMs = nowMs,
        bleDelivered = true,
        pendingSmp = false,
      )
    }
  }

  /** Advances earlier single-check messages of the same contact to delivered after a live reply. */
  fun markPriorSentDelivered(
    contactId: Long,
    throughMs: Long,
    nowMs: Long = throughMs,
  ): List<PopopxOfflineQueueEntry> {
    if (contactId <= 0L) return emptyList()
    return synchronized(lock) {
      val all = if (!persists) memory.toList() else readAllLocked()
      val changed = ArrayList<PopopxOfflineQueueEntry>()
      val next = all.map { entry ->
        if (entry.contactId == contactId &&
          entry.phase == PopopxOfflinePhase.SENT &&
          entry.createdAtMs < throughMs
        ) {
          val updated = entry.copy(
            phase = PopopxOfflinePhase.DELIVERED,
            updatedAtMs = nowMs,
            bleDelivered = true,
            pendingSmp = false,
          )
          changed += updated
          updated
        } else {
          entry
        }
      }
      if (changed.isEmpty()) return@synchronized emptyList()
      if (!persists) {
        memory.clear()
        memory.addAll(next)
        bumpRevision()
        changed
      } else {
        if (!writeLocked(next)) emptyList() else {
          bumpRevision()
          changed
        }
      }
    }
  }

  fun remove(messageId: String): Boolean = synchronized(lock) {
    val key = normalizeKey(messageId) ?: return false
    if (!persists) {
      val before = memory.size
      memory.removeAll { normalizeKey(it.messageId) == key }
      if (memory.size == before) return false
      bumpRevision()
      return true
    }
    val current = readAllLocked()
    val filtered = current.filterNot { normalizeKey(it.messageId) == key }
    if (filtered.size == current.size) return false
    return writeLocked(filtered).also { if (it) bumpRevision() }
  }

  fun clear(): Boolean = synchronized(lock) {
    if (!persists) {
      if (memory.isEmpty()) return true
      memory.clear()
      bumpRevision()
      return true
    }
    if (!resolvedFileURL().exists()) return true
    return writeLocked(emptyList()).also { if (it) bumpRevision() }
  }

  private fun updateEntry(
    messageId: String,
    transform: (PopopxOfflineQueueEntry) -> PopopxOfflineQueueEntry?,
  ): Boolean {
    val key = normalizeKey(messageId) ?: return false
    synchronized(lock) {
      if (!persists) {
        val index = memory.indexOfFirst { normalizeKey(it.messageId) == key }
        if (index < 0) return false
        val updated = transform(memory[index]) ?: return false
        memory[index] = updated
        bumpRevision()
        return true
      }
      val current = readAllLocked()
      val index = current.indexOfFirst { normalizeKey(it.messageId) == key }
      if (index < 0) return false
      val updated = transform(current[index]) ?: return false
      val next = current.toMutableList()
      next[index] = updated
      return writeLocked(next).also { if (it) bumpRevision() }
    }
  }

  private fun pruneMemoryLocked(nowMs: Long) {
    memory.removeAll { isExpired(it, nowMs) }
  }

  private fun isExpired(entry: PopopxOfflineQueueEntry, nowMs: Long): Boolean {
    if (maxAgeMillis <= 0L) return false
    if (nowMs < entry.createdAtMs) return false
    return nowMs - entry.createdAtMs > maxAgeMillis
  }

  private fun resolvedFileURL(): File = fileURL ?: defaultFileURL(filesRoot())

  private fun readAllLocked(): List<PopopxOfflineQueueEntry> {
    val url = resolvedFileURL()
    if (!url.isFile) return emptyList()
    val raw = try {
      url.readText(Charsets.UTF_8)
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "offline_queue_read_failed reason=${e::class.simpleName}")
      return emptyList()
    }
    val stored = try {
      queueJson.decodeFromString<StoredOfflineQueue>(raw)
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "offline_queue_decode_failed reason=${e::class.simpleName}")
      return emptyList()
    }
    if (stored.schemaVersion != SCHEMA_VERSION) {
      Log.w("POPOPX_MESH", "offline_queue_schema_unsupported version=${stored.schemaVersion}")
      return emptyList()
    }
    val seen = HashSet<String>()
    val valid = ArrayList<PopopxOfflineQueueEntry>(stored.entries.size)
    for (entry in stored.entries) {
      val key = normalizeKey(entry.messageId) ?: continue
      if (!seen.add(key)) continue
      if (entry.contactId <= 0L) continue
      valid.add(entry.normalized(entry.createdAtMs))
    }
    return valid
  }

  private fun writeLocked(entries: List<PopopxOfflineQueueEntry>): Boolean {
    val url = resolvedFileURL()
    val payload = queueJson.encodeToString(StoredOfflineQueue(entries = entries))
    return try {
      val parent = url.absoluteFile.parentFile
      if (parent != null && !parent.exists()) parent.mkdirs()
      val tmp = File(parent, ".${url.name}.tmp-${System.nanoTime()}")
      try {
        FileOutputStream(tmp).use { out ->
          out.write(payload.toByteArray(Charsets.UTF_8))
          out.flush()
          out.fd.sync()
        }
        try {
          Files.move(tmp.toPath(), url.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
          Files.move(tmp.toPath(), url.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        if (parent != null) {
          runCatching {
            FileChannel.open(parent.toPath(), StandardOpenOption.READ).use { it.force(true) }
          }
        }
      } finally {
        if (tmp.exists()) tmp.delete()
      }
      true
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "offline_queue_write_failed reason=${e::class.simpleName}")
      false
    }
  }

  companion object {
    const val FILE_NAME: String = "offline_queue.json"
    const val SCHEMA_VERSION: Int = 1
    const val DEFAULT_MAX_COUNT: Int = 256
    const val DEFAULT_MAX_AGE_MILLIS: Long = 7L * 24 * 60 * 60 * 1000

    private val queueJson = Json {
      ignoreUnknownKeys = true
      encodeDefaults = true
    }

    fun normalizeKey(id: String?): String? {
      val trimmed = id?.trim() ?: return null
      if (trimmed.isEmpty()) return null
      return trimmed.lowercase()
    }

    /** Stable negative item id for the optimistic row; salted apart from inbound synthetic rows. */
    fun localItemIdFor(messageId: String?): Long {
      val key = normalizeKey(messageId) ?: (messageId?.trim() ?: "")
      var hash = -3750763034362895579L
      for (ch in "outbound:$key") {
        hash = hash xor ch.code.toLong()
        hash *= 0x100000001b3L
      }
      return -((hash and 0x3FFF_FFFF_FFFF_FFFFL) + 1L)
    }

    fun defaultFileURL(root: File = filesDir): File =
      File(PopopxMeshWipe.sandboxDirectory(root), FILE_NAME)

    fun inMemory(maxCount: Int = DEFAULT_MAX_COUNT): PopopxOfflineQueue =
      PopopxOfflineQueue(fileURL = null, persists = false, maxCount = maxCount)

    val shared: PopopxOfflineQueue by lazy { PopopxOfflineQueue() }
  }
}

object PopopxOfflineQueueReconciler {
  fun pendingRestore(
    entries: List<PopopxOfflineQueueEntry>,
    contactId: Long,
    existingMessageIds: Set<String>,
  ): List<PopopxOfflineQueueEntry> {
    val existing = existingMessageIds.mapNotNull { PopopxOfflineQueue.normalizeKey(it) }.toSet()
    val seen = HashSet<String>()
    val pending = ArrayList<PopopxOfflineQueueEntry>()
    for (entry in entries) {
      if (entry.contactId != contactId) continue
      val key = PopopxOfflineQueue.normalizeKey(entry.messageId) ?: continue
      if (key in existing || !seen.add(key)) continue
      pending.add(entry)
    }
    return pending.sortedWith(compareBy({ it.createdAtMs }, { it.localItemId }))
  }

  /** Rehydrates the in-memory bridged single-check state from persisted ledger entries. */
  fun restoreBridgeAckState(entries: List<PopopxOfflineQueueEntry>) {
    for (entry in entries) {
      if (entry.bridgedAcked) PopopxDirectMeshBridgeAck.mark(entry.messageId)
    }
  }

  /**
   * Restores optimistic rows for a direct chat reload. `pruneExisting` retires ledger entries whose
   * real database row is already loaded; memory-only bridge chats keep their entries while still
   * skipping already-rendered message ids.
   */
  fun restoreChatItems(
    store: PopopxOfflineQueue = PopopxOfflineQueue.shared,
    contactId: Long,
    existingItems: List<ChatItem>,
    pruneExisting: Boolean = true,
    nowMs: Long = System.currentTimeMillis(),
  ): List<ChatItem> {
    val existingKeys = HashSet<String>()
    val realKeys = HashSet<String>()
    for (item in existingItems) {
      val shared = PopopxOfflineQueue.normalizeKey(item.meta.itemSharedMsgId)
      val uuid = PopopxOfflineQueue.normalizeKey(item.meta.msgUuid)
      if (shared != null) existingKeys.add(shared)
      if (uuid != null) existingKeys.add(uuid)
      if (item.chatDir.sent && item.id >= 0L) {
        if (shared != null) realKeys.add(shared)
        if (uuid != null) realKeys.add(uuid)
      }
    }
    val entries = store.entries(contactId, nowMs)
    restoreBridgeAckState(entries)
    if (pruneExisting && realKeys.isNotEmpty()) {
      for (entry in entries) {
        val key = PopopxOfflineQueue.normalizeKey(entry.messageId) ?: continue
        if (key in realKeys) store.remove(key)
      }
    }
    return pendingRestore(entries, contactId, existingKeys)
      .map { it.toChatItem() }
  }

  fun mergeChronological(items: List<ChatItem>, restored: List<ChatItem>): List<ChatItem> =
    PopopxSyntheticInboxReconciler.mergeChronological(items, restored)

  fun isOptimisticRowFor(item: ChatItem, normalizedMessageId: String): Boolean {
    if (!item.chatDir.sent || item.id >= 0L) return false
    val shared = PopopxOfflineQueue.normalizeKey(item.meta.itemSharedMsgId)
    val uuid = PopopxOfflineQueue.normalizeKey(item.meta.msgUuid)
    return shared == normalizedMessageId || uuid == normalizedMessageId
  }

  fun removeOptimisticChatItems(chatsCtx: ChatModel.ChatsContext, messageId: String) {
    val key = PopopxOfflineQueue.normalizeKey(messageId) ?: return
    chatsCtx.chatItems.removeAllAndNotify { item -> isOptimisticRowFor(item, key) }
  }

  suspend fun removeOptimisticRows(messageId: String) {
    val key = PopopxOfflineQueue.normalizeKey(messageId) ?: return
    withContext(Dispatchers.Main) {
      removeOptimisticChatItems(chatModel.chatsContext, key)
      chatModel.secondaryChatsContext.value?.let { removeOptimisticChatItems(it, key) }
    }
  }

  /**
   * Retires a ledger entry and its optimistic row once the real SMP row lands. The database row is
   * authoritative for identity, so keeping both would duplicate the bubble.
   */
  suspend fun retireOnRealSentItem(
    contactId: Long,
    item: ChatItem,
    store: PopopxOfflineQueue = PopopxOfflineQueue.shared,
  ): Boolean {
    if (!item.chatDir.sent || item.id < 0L) return false
    val keys = listOfNotNull(
      PopopxOfflineQueue.normalizeKey(item.meta.itemSharedMsgId),
      PopopxOfflineQueue.normalizeKey(item.meta.msgUuid),
    ).distinct()
    if (keys.isEmpty()) return false
    var matched: PopopxOfflineQueueEntry? = null
    withContext(Dispatchers.IO) {
      for (key in keys) {
        val entry = store.entry(key) ?: continue
        if (contactId > 0L && entry.contactId != contactId) continue
        store.remove(key)
        matched = entry
        break
      }
    }
    val entry = matched ?: return false
    removeOptimisticRows(entry.messageId)
    Log.i(
      "POPOPX_MESH",
      "offline_queue_retired message=${entry.messageId.take(128)} contact=${entry.contactId} item=${item.id}",
    )
    return true
  }
}

object PopopxOfflineMessaging {
  /**
   * Inserts the 0 ms optimistic bubble (`.sndQueued`) and persists its ledger row. The same
   * deterministic item id is used after restore so updates replace the row in place.
   */
  suspend fun presentQueued(
    chat: Chat,
    chatInfo: ChatInfo,
    text: String,
    messageId: String = PopopxDirectMeshChat.newMessageId(),
    localItemId: Long = PopopxOfflineQueue.localItemIdFor(messageId),
    timestampMillis: Long = System.currentTimeMillis(),
    pendingSmp: Boolean = true,
    bridgedUplift: Boolean = false,
    store: PopopxOfflineQueue = PopopxOfflineQueue.shared,
    activeCtx: ChatModel.ChatsContext = chatModel.chatsContext,
  ): ChatItem {
    val entry = PopopxOfflineQueueEntry(
      messageId = messageId,
      contactId = (chatInfo as? ChatInfo.Direct)?.contact?.contactId ?: 0L,
      text = text,
      localItemId = localItemId,
      createdAtMs = timestampMillis,
      updatedAtMs = timestampMillis,
      phase = PopopxOfflinePhase.QUEUED,
      bleDelivered = false,
      pendingSmp = pendingSmp,
      bridgedUplift = bridgedUplift,
    )
    val created = withContext(Dispatchers.IO) { store.append(entry, timestampMillis) }
    val stored = withContext(Dispatchers.IO) { store.entry(messageId) } ?: entry
    val item = stored.toChatItem()
    withContext(Dispatchers.Main) {
      if (stored.contactId > 0L && PopopxBridgeIncomingChats.isBridgeIncoming(stored.contactId)) {
        PopopxBridgeIncomingChats.recordItem(stored.contactId, item)
      }
      val exists = activeCtx.chatItems.value.any {
        it.id == item.id || (item.meta.msgUuid != null && it.meta.msgUuid == item.meta.msgUuid)
      }
      if (exists) {
        chatModel.chatsContext.upsertChatItem(chat.remoteHostId, chatInfo, item)
      } else {
        chatModel.addSentChatItem(activeCtx, chat.remoteHostId, chatInfo, item)
      }
      Log.i(
        "POPOPX_MESH",
        "offline_send_queued message=${stored.messageId.take(128)} contact=${stored.contactId} " +
          "phase=${stored.phase.wire} pending_smp=${if (stored.pendingSmp) 1 else 0} " +
          "created=${if (created) 1 else 0} item=${item.id}",
      )
    }
    return item
  }

  suspend fun markBleSent(
    messageId: String,
    viaBridge: Boolean = false,
    nowMs: Long = System.currentTimeMillis(),
    store: PopopxOfflineQueue = PopopxOfflineQueue.shared,
    bridgedAcked: Boolean = false,
  ): Boolean {
    val existing = withContext(Dispatchers.IO) { store.entry(messageId) } ?: return false
    val changed = withContext(Dispatchers.IO) {
      store.markBleSent(existing.messageId, nowMs, bridgedAcked = bridgedAcked)
    }
    val entry = withContext(Dispatchers.IO) { store.entry(existing.messageId) } ?: return changed
    val refreshed = refreshStatus(entry, entry.status())
    Log.i(
      "POPOPX_MESH",
      "offline_send_status message=${entry.messageId.take(128)} contact=${entry.contactId} " +
        "phase=${entry.phase.wire} via=${if (viaBridge) "bridge" else "ble"} " +
        "changed=${if (changed) 1 else 0} ui=${if (refreshed) 1 else 0}",
    )
    return changed
  }

  suspend fun markBridgedAcked(
    messageId: String,
    nowMs: Long = System.currentTimeMillis(),
    store: PopopxOfflineQueue = PopopxOfflineQueue.shared,
  ): Boolean = markBleSent(
    messageId = messageId,
    viaBridge = true,
    nowMs = nowMs,
    store = store,
    bridgedAcked = true,
  )

  suspend fun markBridgedUplift(
    messageId: String,
    nowMs: Long = System.currentTimeMillis(),
    store: PopopxOfflineQueue = PopopxOfflineQueue.shared,
  ): Boolean {
    val existing = withContext(Dispatchers.IO) { store.entry(messageId) } ?: return false
    return withContext(Dispatchers.IO) { store.markBridgedUplift(existing.messageId, nowMs) }
  }

  suspend fun markDelivered(
    contactId: Long,
    messageId: String,
    nowMs: Long = System.currentTimeMillis(),
    store: PopopxOfflineQueue = PopopxOfflineQueue.shared,
  ): Boolean {
    val existing = withContext(Dispatchers.IO) { store.entry(messageId) } ?: return false
    if (contactId > 0L && existing.contactId > 0L && existing.contactId != contactId) {
      Log.i(
        "POPOPX_MESH",
        "offline_send_ack_ignored message=${existing.messageId.take(128)} " +
          "entry_contact=${existing.contactId} ack_contact=$contactId",
      )
      return false
    }
    val changed = withContext(Dispatchers.IO) { store.markDelivered(existing.messageId, nowMs) }
    val entry = withContext(Dispatchers.IO) { store.entry(existing.messageId) } ?: return changed
    val refreshed = refreshStatus(entry, entry.status())
    Log.i(
      "POPOPX_MESH",
      "offline_send_status message=${entry.messageId.take(128)} contact=${entry.contactId} " +
        "phase=${entry.phase.wire} via=peer_ack changed=${if (changed) 1 else 0} ui=${if (refreshed) 1 else 0}",
    )
    return changed
  }

  suspend fun markPriorSentDelivered(
    contactId: Long,
    replyAtMs: Long,
    nowMs: Long = replyAtMs,
    store: PopopxOfflineQueue = PopopxOfflineQueue.shared,
  ): Int {
    if (contactId <= 0L) return 0
    val changed = withContext(Dispatchers.IO) {
      store.markPriorSentDelivered(contactId, replyAtMs, nowMs)
    }
    if (changed.isEmpty()) return 0
    var refreshedCount = 0
    for (entry in changed) {
      val refreshed = refreshStatus(entry, entry.status())
      if (refreshed) refreshedCount += 1
      Log.i(
        "POPOPX_MESH",
        "offline_send_status message=${entry.messageId.take(128)} contact=${entry.contactId} " +
          "phase=${entry.phase.wire} via=reply_implicit changed=1 ui=${if (refreshed) 1 else 0}",
      )
    }
    Log.i(
      "POPOPX_MESH",
      "offline_send_reply_implicit contact=$contactId through_ms=$replyAtMs " +
        "count=${changed.size} ui=$refreshedCount",
    )
    return changed.size
  }

  suspend fun retire(
    messageId: String,
    store: PopopxOfflineQueue = PopopxOfflineQueue.shared,
  ) {
    withContext(Dispatchers.IO) { store.remove(messageId) }
    PopopxOfflineQueueReconciler.removeOptimisticRows(messageId)
  }

  private suspend fun refreshStatus(entry: PopopxOfflineQueueEntry, status: CIStatus): Boolean {
    val key = PopopxOfflineQueue.normalizeKey(entry.messageId) ?: return false
    val memoryUpdated = PopopxBridgeIncomingChats.updateSentMessageStatus(entry.contactId, key, status) != null
    val uiUpdated = withContext(Dispatchers.Main) {
      val chat = if (entry.contactId > 0L) ChatModel.getContactChat(entry.contactId) else null
      var refreshed = false
      if (chat != null) {
        val active = if (ChatModel.chatId.value == chat.id) {
          ChatModel.chatsContext.chatItems.value
        } else {
          emptyList()
        }
        val item = (active + chat.chatItems).firstOrNull {
          it.chatDir.sent && matchesMessage(it, key)
        } ?: ChatModel.chatsContext.chatItems.value.firstOrNull {
          it.chatDir.sent && matchesMessage(it, key)
        }
        if (item != null) {
          val updated = item.withStatus(status)
          ChatModel.chatsContext.upsertChatItem(chat.remoteHostId, chat.chatInfo, updated)
          ChatModel.secondaryChatsContext.value?.updateChatItem(chat.chatInfo, updated)
          refreshed = true
        }
      } else {
        val item = ChatModel.chatsContext.chatItems.value.firstOrNull {
          it.chatDir.sent && matchesMessage(it, key)
        }
        if (item != null) {
          val updated = item.withStatus(status)
          val idx = ChatModel.chatsContext.chatItems.value.indexOfFirst { it.id == updated.id }
          if (idx >= 0) {
            ChatModel.chatsContext.chatItems.value[idx] = updated
            refreshed = true
          }
        }
      }
      if (refreshed) {
        Log.i(
          "POPOPX_MESH",
          "offline_send_ui_refresh message=${entry.messageId.take(128)} contact=${entry.contactId} " +
            "phase=${entry.phase.wire} memory=${if (memoryUpdated) 1 else 0}",
        )
      }
      refreshed
    }
    return uiUpdated || memoryUpdated
  }

  private fun matchesMessage(item: ChatItem, normalizedMessageId: String): Boolean {
    val shared = PopopxOfflineQueue.normalizeKey(item.meta.itemSharedMsgId)
    val uuid = PopopxOfflineQueue.normalizeKey(item.meta.msgUuid)
    return shared == normalizedMessageId || uuid == normalizedMessageId
  }
}

class PopopxMessageRouter(
  private val queue: PopopxOfflineQueue = PopopxOfflineQueue.shared,
  private val online: () -> Boolean = {
    PopopxDirectMeshChat.networkOnline(chatModel.networkInfo.value)
  },
  private val nowMillis: () -> Long = { System.currentTimeMillis() },
  private val membershipAllows: () -> Boolean = {
    PopopxMembershipGate.shared.allows(PopopxMembershipAction.SEND_MESSAGE)
  },
  private val sendSmp: suspend (PopopxOfflineQueueEntry) -> Boolean = { defaultProductionSend(it) },
  private val onFlushed: suspend (PopopxOfflineQueueEntry) -> Unit = {
    PopopxOfflineQueueReconciler.removeOptimisticRows(it.messageId)
  },
  private val contactDeleted: suspend (Long) -> Boolean = { contactId ->
    withContext(Dispatchers.Main) { chatModel.chatsContext.isContactDeleted(contactId) }
  },
) {
  private val flushLock = Mutex()
  private val scope = CoroutineScope(
    SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
      Log.w("POPOPX_MESH", "offline_queue_contact_flush_failed reason=${error::class.simpleName}")
    },
  )

  fun pendingCount(nowMs: Long = nowMillis()): Int = queue.queuedEntries(nowMs).size

  /** Triggers a non-blocking per-contact flush after a contact becomes connected/ready. */
  fun requestFlushForContact(contactId: Long, reason: String) {
    if (contactId <= 0L) return
    scope.launch {
      try {
        flushQueuedForContact(contactId, reason)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w(
          "POPOPX_MESH",
          "offline_queue_contact_flush_failed contact=$contactId reason=$reason error=${e::class.simpleName}",
        )
      }
    }
  }

  /**
   * Flushes every never-sent row for one contact, including pre-connect rows queued with
   * `pending_smp=0`. `localMeshOnly` contacts stay out of SMP; membership and online checks apply.
   */
  suspend fun flushQueuedForContact(
    contactId: Long,
    reason: String = "contact_connected",
    nowMs: Long = nowMillis(),
  ): Int {
    if (contactId <= 0L) return 0
    if (!online()) {
      Log.i(
        "POPOPX_MESH",
        "offline_queue_contact_flush_skipped contact=$contactId reason=offline trigger=$reason",
      )
      return 0
    }
    if (!membershipAllows()) {
      Log.i(
        "POPOPX_MESH",
        "offline_queue_contact_flush_skipped contact=$contactId reason=membership trigger=$reason",
      )
      return 0
    }
    return flushLock.withLock {
      val entries = withContext(Dispatchers.IO) { queue.queuedEntries(contactId, nowMs) }
      if (entries.isEmpty()) return@withLock 0
      Log.i(
        "POPOPX_MESH",
        "offline_queue_contact_flush_start contact=$contactId trigger=$reason pending=${entries.size}",
      )
      var flushed = 0
      var skipped = 0
      var purged = 0
      for (snapshot in entries) {
        val current = withContext(Dispatchers.IO) { queue.entry(snapshot.messageId) }
        if (current == null ||
          current.contactId != contactId ||
          current.phase != PopopxOfflinePhase.QUEUED ||
          current.bleDelivered
        ) {
          skipped++
          Log.i(
            "POPOPX_MESH",
            "offline_queue_contact_flush_skip message=${snapshot.messageId.take(128)} contact=$contactId " +
              "phase=${current?.phase?.wire ?: "gone"}",
          )
          continue
        }
        if (contactDeleted(current.contactId)) {
          withContext(Dispatchers.IO) { queue.remove(current.messageId) }
          purged++
          Log.i(
            "POPOPX_MESH",
            "offline_queue_orphaned_purged message=${current.messageId.take(128)} contact=${current.contactId} " +
              "trigger=$reason",
          )
          continue
        }
        if (PopopxMeshAdvancedSettings().localMeshOnly(current.contactId)) {
          skipped++
          Log.i(
            "POPOPX_MESH",
            "offline_queue_contact_flush_skip message=${current.messageId.take(128)} contact=$contactId " +
              "reason=local_mesh_only",
          )
          continue
        }
        val sent = try {
          sendSmp(current)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          Log.w(
            "POPOPX_MESH",
            "offline_queue_send_failed message=${current.messageId.take(128)} reason=${e::class.simpleName}",
          )
          false
        }
        if (!sent) {
          Log.i(
            "POPOPX_MESH",
            "offline_queue_send_deferred message=${current.messageId.take(128)} contact=$contactId " +
              "trigger=$reason",
          )
          continue
        }
        withContext(Dispatchers.IO) { queue.remove(current.messageId) }
        flushed++
        Log.i(
          "POPOPX_MESH",
          "offline_queue_flushed message=${current.messageId.take(128)} contact=$contactId trigger=$reason",
        )
        try {
          onFlushed(current)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          Log.w(
            "POPOPX_MESH",
            "offline_queue_post_flush_failed message=${current.messageId.take(128)} reason=${e::class.simpleName}",
          )
        }
      }
      val remaining = withContext(Dispatchers.IO) { queue.queuedEntries(contactId, nowMs).size }
      Log.i(
        "POPOPX_MESH",
        "offline_queue_contact_flush_done contact=$contactId trigger=$reason flushed=$flushed " +
          "skipped=$skipped purged=$purged pending=$remaining",
      )
      flushed
    }
  }

  /**
   * Flushes only entries that were never handed off over Bluetooth or a relay. Direct BLE sends and
   * accepted `bridged_ack` acknowledgements already mark the ledger sent and are skipped here.
   */
  suspend fun flushPendingMessagesOnNetworkRestore(nowMs: Long = nowMillis()): Int {
    if (!online()) {
      Log.i("POPOPX_MESH", "offline_queue_flush_skipped reason=offline")
      return 0
    }
    if (!membershipAllows()) {
      Log.i("POPOPX_MESH", "offline_queue_flush_skipped reason=membership")
      return 0
    }
    return flushLock.withLock {
      val entries = withContext(Dispatchers.IO) { queue.queuedEntries(nowMs) }
      Log.i("POPOPX_MESH", "offline_queue_flush_start pending=${entries.size}")
      var flushed = 0
      var skipped = 0
      var purged = 0
      for (snapshot in entries) {
        val current = withContext(Dispatchers.IO) { queue.entry(snapshot.messageId) }
        if (current == null ||
          current.phase != PopopxOfflinePhase.QUEUED ||
          current.bleDelivered
        ) {
          skipped++
          Log.i(
            "POPOPX_MESH",
            "offline_queue_flush_skip message=${snapshot.messageId.take(128)} " +
              "phase=${current?.phase?.wire ?: "gone"}",
          )
          continue
        }
        if (contactDeleted(current.contactId)) {
          withContext(Dispatchers.IO) { queue.remove(current.messageId) }
          purged++
          Log.i(
            "POPOPX_MESH",
            "offline_queue_orphaned_purged message=${current.messageId.take(128)} " +
              "contact=${current.contactId} trigger=network_restore",
          )
          continue
        }
        if (PopopxMeshAdvancedSettings().localMeshOnly(current.contactId)) {
          skipped++
          Log.i(
            "POPOPX_MESH",
            "offline_queue_flush_skip message=${current.messageId.take(128)} " +
              "contact=${current.contactId} reason=local_mesh_only",
          )
          continue
        }
        val sent = try {
          sendSmp(current)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          Log.w(
            "POPOPX_MESH",
            "offline_queue_send_failed message=${current.messageId.take(128)} reason=${e::class.simpleName}",
          )
          false
        }
        if (!sent) {
          Log.i(
            "POPOPX_MESH",
            "offline_queue_send_deferred message=${current.messageId.take(128)} contact=${current.contactId}",
          )
          continue
        }
        withContext(Dispatchers.IO) { queue.remove(current.messageId) }
        flushed++
        Log.i(
          "POPOPX_MESH",
          "offline_queue_flushed message=${current.messageId.take(128)} contact=${current.contactId}",
        )
        try {
          onFlushed(current)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          Log.w(
            "POPOPX_MESH",
            "offline_queue_post_flush_failed message=${current.messageId.take(128)} reason=${e::class.simpleName}",
          )
        }
      }
      val remaining = withContext(Dispatchers.IO) { queue.queuedEntries(nowMs).size }
      Log.i(
        "POPOPX_MESH",
        "offline_queue_flush_done flushed=$flushed skipped=$skipped purged=$purged pending=$remaining",
      )
      flushed
    }
  }

  suspend fun onNetworkRestored(): Int = flushPendingMessagesOnNetworkRestore()

  companion object {
    private suspend fun defaultProductionSend(entry: PopopxOfflineQueueEntry): Boolean {
      val chat = withContext(Dispatchers.Main) { ChatModel.getContactChat(entry.contactId) }
      if (chat == null) {
        Log.i(
          "POPOPX_MESH",
          "offline_queue_smp_skip message=${entry.messageId.take(128)} contact=${entry.contactId} reason=no_chat",
        )
        return false
      }
      val cInfo = chat.chatInfo as? ChatInfo.Direct
      if (cInfo == null || !PopopxMeshBoundChatPolicy.smpSendable(cInfo)) {
        Log.i(
          "POPOPX_MESH",
          "offline_queue_smp_skip message=${entry.messageId.take(128)} contact=${entry.contactId} reason=not_ready",
        )
        return false
      }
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
          composedMessages = listOf(ComposedMessage(null, null, MsgContent.MCText(entry.text), mapOf())),
        )
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w(
          "POPOPX_MESH",
          "offline_queue_smp_failed message=${entry.messageId.take(128)} reason=${e::class.simpleName}",
        )
        return false
      }
      return when (outcome) {
        is PopopxSendOutcome.Sent -> {
          val items = outcome.chatItems
          if (items.isEmpty()) {
            Log.w(
              "POPOPX_MESH",
              "offline_queue_smp_empty message=${entry.messageId.take(128)} contact=${entry.contactId}",
            )
            false
          } else {
            withContext(Dispatchers.Main) {
              items.forEach { aChatItem ->
                chatModel.addSentChatItem(chatModel.chatsContext, chat.remoteHostId, aChatItem.chatInfo, aChatItem.chatItem)
              }
            }
            Log.i(
              "POPOPX_MESH",
              "offline_queue_smp_sent message=${entry.messageId.take(128)} contact=${entry.contactId} items=${items.size}",
            )
            val wireId = items.firstNotNullOfOrNull { item ->
              item.chatItem.meta.itemSharedMsgId?.trim()?.takeIf { it.isNotEmpty() }
            } ?: entry.messageId
            if (entry.bridgedUplift && wireId != entry.messageId) {
              val bound = try {
                PopopxMeshBridgeProductionDelivery.sendRouterWireBinding(
                  routerId = entry.messageId,
                  wireId = wireId,
                  contactId = entry.contactId,
                )
              } catch (e: CancellationException) {
                throw e
              } catch (e: Throwable) {
                Log.w(
                  "POPOPX_MESH",
                  "route=wire_binding router_id=${entry.messageId.take(128)} wire_id=${wireId.take(128)} " +
                    "contact=${entry.contactId} sent=0 reason=${e::class.simpleName}",
                )
                false
              }
              Log.i(
                "POPOPX_MESH",
                "route=wire_binding router_id=${entry.messageId.take(128)} wire_id=${wireId.take(128)} " +
                  "contact=${entry.contactId} sent=${if (bound) 1 else 0}",
              )
            }
            true
          }
        }
        is PopopxSendOutcome.Failed -> {
          Log.i(
            "POPOPX_MESH",
            "offline_queue_smp_deferred message=${entry.messageId.take(128)} contact=${entry.contactId} " +
              "membership=${if (outcome.membershipRefused) 1 else 0} not_ready=${if (outcome.contactNotReady) 1 else 0} " +
              "response=${outcome.responseType}",
          )
          false
        }
      }
    }

    val shared: PopopxMessageRouter by lazy { PopopxMessageRouter() }
  }
}
