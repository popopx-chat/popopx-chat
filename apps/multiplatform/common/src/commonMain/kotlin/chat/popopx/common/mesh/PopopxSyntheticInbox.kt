package chat.popopx.common.mesh

import chat.popopx.common.model.CIContent
import chat.popopx.common.model.CIDirection
import chat.popopx.common.model.CIMeta
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.MsgContent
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
import kotlinx.datetime.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class PopopxSyntheticInboxMessage(
    @SerialName("local_item_id") val localItemId: Long,
    @SerialName("shared_msg_id") val sharedMsgId: String,
    @SerialName("text") val text: String,
    @SerialName("routed_contact") val routedContactId: Long,
    @SerialName("received_at_ms") val receivedAtMs: Long,
    @SerialName("sender_mesh_pub_key") val senderMeshPublicKeyHex: String,
    @SerialName("source") val source: String = SOURCE_BRIDGE,
) {
    fun toChatItem(status: CIStatus = CIStatus.RcvNew()): ChatItem {
        val ts = Instant.fromEpochMilliseconds(receivedAtMs)
        return ChatItem(
            chatDir = CIDirection.DirectRcv(),
            meta = CIMeta.getSample(
                id = PopopxSyntheticInboxStore.itemIdFor(sharedMsgId),
                ts = ts,
                text = text,
                status = status,
                deletable = false,
                editable = false,
                msgUuid = sharedMsgId,
                itemSharedMsgId = sharedMsgId,
            ),
            content = CIContent.RcvMsgContent(msgContent = MsgContent.MCText(text)),
            quotedItem = null,
            reactions = emptyList(),
            file = null,
        )
    }

    companion object {
        const val SOURCE_BRIDGE: String = "bridge"
    }
}

@Serializable
private data class StoredSyntheticInbox(
    val schemaVersion: Int = PopopxSyntheticInboxStore.SCHEMA_VERSION,
    val messages: List<PopopxSyntheticInboxMessage> = emptyList(),
)

/**
 * App-private JSON ledger for bridge-routed inbound messages that have no row in the chat database.
 * Entries are keyed by the normalized shared message id and survive chat detail reloads until the
 * main SMP copy arrives in the same contact chat.
 */
class PopopxSyntheticInboxStore(
    private val fileURL: File? = null,
    private val persists: Boolean = true,
    maxCount: Int = DEFAULT_MAX_COUNT,
    private val filesRoot: () -> File = { filesDir },
) {
    private val lock = Any()
    private val maxCount: Int = maxOf(1, maxCount)
    private val memory = ArrayList<PopopxSyntheticInboxMessage>()

    @Suppress("unused")
    val isPersistent: Boolean get() = persists

    fun append(message: PopopxSyntheticInboxMessage): Boolean = synchronized(lock) {
        val key = normalizeKey(message.sharedMsgId) ?: return false
        if (!persists) {
            if (memory.any { normalizeKey(it.sharedMsgId) == key }) return false
            memory.add(message)
            while (memory.size > maxCount) memory.removeAt(0)
            return true
        }
        val current = readAllLocked()
        if (current.any { normalizeKey(it.sharedMsgId) == key }) return false
        val updated = (current + message).takeLast(maxCount)
        return writeLocked(updated)
    }

    fun messages(): List<PopopxSyntheticInboxMessage> = synchronized(lock) {
        if (!persists) return memory.toList()
        readAllLocked()
    }

    fun message(sharedMsgId: String): PopopxSyntheticInboxMessage? {
        val key = normalizeKey(sharedMsgId) ?: return null
        return messages().firstOrNull { normalizeKey(it.sharedMsgId) == key }
    }

    fun contains(sharedMsgId: String): Boolean = message(sharedMsgId) != null

    fun remove(sharedMsgId: String): Boolean = synchronized(lock) {
        val key = normalizeKey(sharedMsgId) ?: return false
        if (!persists) {
            val before = memory.size
            memory.removeAll { normalizeKey(it.sharedMsgId) == key }
            return memory.size != before
        }
        val current = readAllLocked()
        val filtered = current.filterNot { normalizeKey(it.sharedMsgId) == key }
        if (filtered.size == current.size) return false
        return writeLocked(filtered)
    }

    fun clear(): Boolean = synchronized(lock) {
        if (!persists) {
            memory.clear()
            return true
        }
        if (!resolvedFileURL().exists()) return true
        return writeLocked(emptyList())
    }

    private fun resolvedFileURL(): File = fileURL ?: defaultFileURL(filesRoot())

    private fun readAllLocked(): List<PopopxSyntheticInboxMessage> {
        val url = resolvedFileURL()
        if (!url.isFile) return emptyList()
        val raw = try {
            url.readText(Charsets.UTF_8)
        } catch (e: Throwable) {
            Log.w("POPOPX_MESH", "synthetic_inbox_read_failed reason=${e::class.simpleName}")
            return emptyList()
        }
        val stored = try {
            inboxJson.decodeFromString<StoredSyntheticInbox>(raw)
        } catch (e: Throwable) {
            Log.w("POPOPX_MESH", "synthetic_inbox_decode_failed reason=${e::class.simpleName}")
            return emptyList()
        }
        if (stored.schemaVersion != SCHEMA_VERSION) {
            Log.w("POPOPX_MESH", "synthetic_inbox_schema_unsupported version=${stored.schemaVersion}")
            return emptyList()
        }
        val seen = HashSet<String>()
        val valid = ArrayList<PopopxSyntheticInboxMessage>(stored.messages.size)
        for (entry in stored.messages) {
            val key = normalizeKey(entry.sharedMsgId) ?: continue
            if (!seen.add(key)) continue
            valid.add(entry)
        }
        return valid
    }

    private fun writeLocked(messages: List<PopopxSyntheticInboxMessage>): Boolean {
        val url = resolvedFileURL()
        val payload = inboxJson.encodeToString(StoredSyntheticInbox(messages = messages))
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
            Log.w("POPOPX_MESH", "synthetic_inbox_write_failed reason=${e::class.simpleName}")
            false
        }
    }

    companion object {
        const val FILE_NAME: String = "synthetic_inbox.json"
        const val SCHEMA_VERSION: Int = 1
        const val DEFAULT_MAX_COUNT: Int = 512

        private val inboxJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun normalizeKey(id: String?): String? {
            val trimmed = id?.trim() ?: return null
            if (trimmed.isEmpty()) return null
            return trimmed.lowercase()
        }

        /** Stable negative item id derived from the shared message id; safe across process restarts. */
        fun itemIdFor(sharedMsgId: String?): Long {
            val key = normalizeKey(sharedMsgId) ?: (sharedMsgId?.trim() ?: "")
            var hash = -3750763034362895579L
            for (ch in key) {
                hash = hash xor ch.code.toLong()
                hash *= 0x100000001b3L
            }
            return -((hash and 0x3FFF_FFFF_FFFF_FFFFL) + 1L)
        }

        fun defaultFileURL(root: File = filesDir): File =
            File(PopopxMeshWipe.sandboxDirectory(root), FILE_NAME)

        fun inMemory(maxCount: Int = DEFAULT_MAX_COUNT): PopopxSyntheticInboxStore =
            PopopxSyntheticInboxStore(fileURL = null, persists = false, maxCount = maxCount)

        val shared: PopopxSyntheticInboxStore by lazy { PopopxSyntheticInboxStore() }
    }
}

data class PopopxSyntheticInboxMergeOutcome(
    val matched: Boolean,
    val shouldRemoveSyntheticRows: Boolean,
    val crossContactRetained: Boolean,
    val targetContactId: Long?,
)

data class PopopxSyntheticInboxSmpResult(
    val claimed: Boolean,
    val merge: PopopxSyntheticInboxMergeOutcome,
) {
    val synthetic: Boolean get() = merge.matched
    val accept: Boolean get() = claimed || merge.matched
    val shouldRemoveSyntheticRows: Boolean get() = merge.shouldRemoveSyntheticRows
    val crossContactRetained: Boolean get() = merge.crossContactRetained
}

object PopopxSyntheticInboxReconciler {
    /** Entries owned by `contactId` whose shared id is not yet present in the loaded database items. */
    fun pendingRestore(
        messages: List<PopopxSyntheticInboxMessage>,
        contactId: Long,
        existingSharedMessageIds: Set<String>,
    ): List<PopopxSyntheticInboxMessage> {
        val existing = existingSharedMessageIds.mapNotNull { PopopxSyntheticInboxStore.normalizeKey(it) }.toSet()
        val seen = HashSet<String>()
        val pending = ArrayList<PopopxSyntheticInboxMessage>()
        for (message in messages) {
            if (message.routedContactId != contactId) continue
            val key = PopopxSyntheticInboxStore.normalizeKey(message.sharedMsgId) ?: continue
            if (key in existing || !seen.add(key)) continue
            pending.add(message)
        }
        return pending.sortedWith(compareBy({ it.receivedAtMs }, { it.localItemId }))
    }

    /**
     * Resolves a main-SMP copy against the synthetic ledger. Same-contact copies promote the entry
     * by removing it from the ledger so the database row takes over; cross-contact copies (the same
     * identity stored under a duplicate SimpleX contact) retain the original chat's ledger entry.
     */
    fun mergeMainCopy(
        messageId: String,
        inboundContactId: Long,
        store: PopopxSyntheticInboxStore = PopopxSyntheticInboxStore.shared,
    ): PopopxSyntheticInboxMergeOutcome {
        val key = PopopxSyntheticInboxStore.normalizeKey(messageId)
            ?: return PopopxSyntheticInboxMergeOutcome(false, false, false, null)
        val entry = store.message(key) ?: return PopopxSyntheticInboxMergeOutcome(false, false, false, null)
        if (entry.routedContactId != inboundContactId) {
            return PopopxSyntheticInboxMergeOutcome(
                matched = true,
                shouldRemoveSyntheticRows = false,
                crossContactRetained = true,
                targetContactId = entry.routedContactId,
            )
        }
        store.remove(key)
        return PopopxSyntheticInboxMergeOutcome(
            matched = true,
            shouldRemoveSyntheticRows = true,
            crossContactRetained = false,
            targetContactId = entry.routedContactId,
        )
    }

    fun reconcileInboundSmpSharedId(
        sharedMsgId: String,
        inboundContactId: Long,
        dedup: PopopxSharedMessageDeduplicator = PopopxSharedMessageDeduplicator.shared,
        store: PopopxSyntheticInboxStore = PopopxSyntheticInboxStore.shared,
    ): PopopxSyntheticInboxSmpResult {
        val claimed = PopopxSmpInboundDedup.claimSharedMsgId(sharedMsgId, dedup)
        val merge = mergeMainCopy(sharedMsgId, inboundContactId, store)
        return PopopxSyntheticInboxSmpResult(claimed = claimed, merge = merge)
    }

    /**
     * Restores persisted synthetic rows for a direct chat reload. When `pruneExisting` is true the
     * loaded database rows are authoritative: a ledger entry for the same contact whose shared id
     * is already loaded is removed. Memory-only standalone chats pass false so their ledger stays
     * intact while already-rendered shared ids are still skipped.
     */
    fun restoreChatItems(
        store: PopopxSyntheticInboxStore,
        contactId: Long,
        existingItems: List<ChatItem>,
        pruneExisting: Boolean = true,
    ): List<ChatItem> {
        val existing = existingItems.mapNotNullTo(HashSet()) {
            PopopxSyntheticInboxStore.normalizeKey(it.meta.itemSharedMsgId)
        }
        if (pruneExisting && existing.isNotEmpty()) {
            for (entry in store.messages()) {
                if (entry.routedContactId != contactId) continue
                val key = PopopxSyntheticInboxStore.normalizeKey(entry.sharedMsgId) ?: continue
                if (key in existing) store.remove(key)
            }
        }
        return pendingRestore(store.messages(), contactId, existing)
            .map { it.toChatItem(status = CIStatus.RcvRead()) }
    }

    /** Inserts restored synthetic rows into the oldest-first timeline at their timestamp position. */
    fun mergeChronological(items: List<ChatItem>, restored: List<ChatItem>): List<ChatItem> {
        if (restored.isEmpty()) return items
        val merged = ArrayList<ChatItem>(items)
        val ids = items.mapTo(HashSet()) { it.id }
        val sharedKeys = items.mapNotNullTo(HashSet()) {
            PopopxSyntheticInboxStore.normalizeKey(it.meta.itemSharedMsgId)
        }
        val sorted = restored.sortedWith(
            compareBy({ it.meta.itemTs.toEpochMilliseconds() }, { it.id })
        )
        for (item in sorted) {
            if (item.id in ids) continue
            val key = PopopxSyntheticInboxStore.normalizeKey(item.meta.itemSharedMsgId)
            if (key != null && key in sharedKeys) continue
            var index = merged.indexOfFirst { it.meta.itemTs > item.meta.itemTs }
            if (index < 0) index = merged.size
            merged.add(index, item)
            ids.add(item.id)
            if (key != null) sharedKeys.add(key)
        }
        return merged
    }

    fun isSyntheticRowFor(item: ChatItem, normalizedSharedMsgId: String): Boolean =
        item.id < 0L &&
            PopopxSyntheticInboxStore.normalizeKey(item.meta.itemSharedMsgId) == normalizedSharedMsgId

    fun removeSyntheticChatItems(
        chatsCtx: ChatModel.ChatsContext,
        sharedMsgId: String,
    ) {
        val key = PopopxSyntheticInboxStore.normalizeKey(sharedMsgId) ?: return
        chatsCtx.chatItems.removeAllAndNotify { item ->
            isSyntheticRowFor(item, key)
        }
    }

    fun removeSyntheticInboxRows(sharedMsgId: String) {
        val key = PopopxSyntheticInboxStore.normalizeKey(sharedMsgId) ?: return
        removeSyntheticChatItems(chatModel.chatsContext, key)
        chatModel.secondaryChatsContext.value?.let { removeSyntheticChatItems(it, key) }
    }
}
