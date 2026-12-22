package chat.popopx.common.mesh

import chat.popopx.common.model.CIContent
import chat.popopx.common.model.CIDirection
import chat.popopx.common.model.CIMeta
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.MsgContent
import chat.popopx.common.model.MsgReceiptStatus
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.datetime.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class PopopxSyntheticInboxMessage(
    @SerialName("local_item_id") val localItemId: Long,
    @SerialName("shared_msg_id") val sharedMsgId: String? = null,
    @SerialName("text") val text: String,
    @SerialName("routed_contact") val routedContactId: Long,
    @SerialName("received_at_ms") val receivedAtMs: Long,
    @SerialName("sender_mesh_pub_key") val senderMeshPublicKeyHex: String,
    @SerialName("source") val source: String = SOURCE_BRIDGE,
    @SerialName("direction") val direction: String = DIRECTION_INBOUND,
    @SerialName("outbound_status") val outboundStatus: String? = null,
    @SerialName("message_id") val messageId: String = "",
    @SerialName("read") val read: Boolean = false,
) {
    val isOutbound: Boolean
        get() = direction.trim().equals(DIRECTION_OUTBOUND, ignoreCase = true)

    val isInbound: Boolean get() = !isOutbound

    /** Router UUID primary key; legacy rows reused shared_msg_id as their primary id. */
    val primaryKey: String?
        get() = PopopxSyntheticInboxStore.normalizeKey(messageId)
            ?: PopopxSyntheticInboxStore.normalizeKey(sharedMsgId)

    /** Wire id minted by the sender's SMP copy, when known. */
    val wireKey: String? get() = PopopxSyntheticInboxStore.normalizeKey(sharedMsgId)

    fun matchesKey(normalizedKey: String): Boolean =
        primaryKey == normalizedKey || wireKey == normalizedKey

    internal fun canonicalized(): PopopxSyntheticInboxMessage {
        if (PopopxSyntheticInboxStore.normalizeKey(messageId) != null) return this
        val legacy = PopopxSyntheticInboxStore.normalizeKey(sharedMsgId) ?: return this
        return copy(
            messageId = legacy,
            sharedMsgId = sharedMsgId?.trim()?.takeIf { it.isNotEmpty() } ?: legacy,
        )
    }

    fun toChatItem(status: CIStatus? = null): ChatItem {
        val ts = Instant.fromEpochMilliseconds(receivedAtMs)
        val outbound = isOutbound
        val rowKey = primaryKey ?: (sharedMsgId?.trim() ?: "")
        val sharedKey = wireKey ?: rowKey
        val itemStatus = status ?: if (outbound) {
            if (outboundStatus?.trim()?.equals(OUTBOUND_DELIVERED, ignoreCase = true) == true) {
                CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete)
            } else {
                CIStatus.SndSent(SndCIStatusProgress.Complete)
            }
        } else {
            CIStatus.RcvNew()
        }
        return ChatItem(
            chatDir = if (outbound) CIDirection.DirectSnd() else CIDirection.DirectRcv(),
            meta = CIMeta.getSample(
                id = PopopxSyntheticInboxStore.itemIdFor(rowKey),
                ts = ts,
                text = text,
                status = itemStatus,
                deletable = false,
                editable = false,
                msgUuid = rowKey,
                itemSharedMsgId = sharedKey,
            ),
            content = if (outbound) {
                CIContent.SndMsgContent(msgContent = MsgContent.MCText(text))
            } else {
                CIContent.RcvMsgContent(msgContent = MsgContent.MCText(text))
            },
            quotedItem = null,
            reactions = emptyList(),
            file = null,
        )
    }

    fun withOutboundStatus(status: String): PopopxSyntheticInboxMessage =
        copy(outboundStatus = status)

    fun withSharedMsgId(sharedMsgId: String): PopopxSyntheticInboxMessage =
        copy(sharedMsgId = sharedMsgId)

    fun withRead(): PopopxSyntheticInboxMessage = copy(read = true)

    companion object {
        const val SOURCE_BRIDGE: String = "bridge"
        const val DIRECTION_INBOUND: String = "inbound"
        const val DIRECTION_OUTBOUND: String = "outbound"
        const val OUTBOUND_SENT: String = "sent"
        const val OUTBOUND_DELIVERED: String = "delivered"

        fun outbound(
            contactId: Long,
            senderMeshPublicKeyHex: String,
            localItemId: Long,
            messageId: String,
            text: String,
            sentAtMs: Long,
            status: String = OUTBOUND_SENT,
            sharedMsgId: String? = null,
        ): PopopxSyntheticInboxMessage? {
            val hex = PopopxReverseMeshBridgeCodec.canonicalMeshPublicKeyHex(senderMeshPublicKeyHex)
                ?: return null
            val sharedId = PopopxSyntheticInboxStore.normalizeKey(messageId) ?: return null
            return PopopxSyntheticInboxMessage(
                localItemId = localItemId,
                sharedMsgId = sharedMsgId?.trim()?.takeIf { it.isNotEmpty() } ?: sharedId,
                text = text,
                routedContactId = contactId,
                receivedAtMs = sentAtMs,
                senderMeshPublicKeyHex = hex,
                source = SOURCE_BRIDGE,
                direction = DIRECTION_OUTBOUND,
                outboundStatus = status,
                messageId = sharedId,
            )
        }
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
    private val revisions = MutableStateFlow(0L)

    val revision: StateFlow<Long> = revisions

    @Suppress("unused")
    val isPersistent: Boolean get() = persists

    private fun bumpRevision() {
        revisions.value = revisions.value + 1L
    }

    fun append(message: PopopxSyntheticInboxMessage): Boolean = synchronized(lock) {
        val normalized = message.canonicalized()
        val keys = keysOf(normalized)
        if (keys.isEmpty()) return false
        if (!persists) {
            if (memory.any { existing -> keysOf(existing).any { it in keys } }) return false
            memory.add(normalized)
            while (memory.size > maxCount) memory.removeAt(0)
            bumpRevision()
            return true
        }
        val current = readAllLocked()
        if (current.any { existing -> keysOf(existing).any { it in keys } }) return false
        val updated = (current + normalized).takeLast(maxCount)
        return writeLocked(updated).also { if (it) bumpRevision() }
    }

    fun messages(): List<PopopxSyntheticInboxMessage> = synchronized(lock) {
        if (!persists) return memory.toList()
        readAllLocked()
    }

    /**
     * Strict primary lookup by router message id. Pass [matchingId] (or call [messageMatching])
     * to resolve the wire id a stamped main SMP copy arrived under.
     */
    fun message(
        messageId: String? = null,
        matchingId: String? = null,
    ): PopopxSyntheticInboxMessage? {
        val strict = matchingId == null
        val key = normalizeKey(if (strict) messageId else matchingId) ?: return null
        return messages().firstOrNull { entry ->
            if (strict) entry.primaryKey == key else entry.matchesKey(key)
        }
    }

    /** Dual-key lookup across router UUID and wire id. */
    fun messageMatching(id: String): PopopxSyntheticInboxMessage? =
        message(matchingId = id)

    fun contains(messageId: String): Boolean = message(messageId = messageId) != null

    fun containsMatching(id: String): Boolean = message(matchingId = id) != null

    /** Stamps the wire id minted for the sender's main SMP copy onto the router-keyed synthetic row. */
    fun setSharedMsgId(messageId: String, sharedMsgId: String): Boolean = synchronized(lock) {
        val key = normalizeKey(messageId) ?: return false
        val shared = sharedMsgId.trim()
        if (shared.isEmpty()) return false
        if (!persists) {
            val index = memory.indexOfFirst { it.matchesKey(key) }
            if (index < 0) return false
            if (memory[index].sharedMsgId == shared) return false
            memory[index] = memory[index].copy(sharedMsgId = shared)
            bumpRevision()
            return true
        }
        val current = readAllLocked()
        val index = current.indexOfFirst { it.matchesKey(key) }
        if (index < 0) return false
        if (current[index].sharedMsgId == shared) return false
        val updated = current.toMutableList()
        updated[index] = updated[index].copy(sharedMsgId = shared)
        return writeLocked(updated).also { if (it) bumpRevision() }
    }

    /** Marks a persisted inbound row as read; false when missing, outbound, or already read. */
    fun markRead(messageId: String): Boolean = synchronized(lock) {
        val key = normalizeKey(messageId) ?: return false
        if (!persists) {
            val index = memory.indexOfFirst { it.matchesKey(key) }
            if (index < 0 || !memory[index].isInbound || memory[index].read) return false
            memory[index] = memory[index].withRead()
            bumpRevision()
            return true
        }
        val current = readAllLocked()
        val index = current.indexOfFirst { it.matchesKey(key) }
        if (index < 0 || !current[index].isInbound || current[index].read) return false
        val updated = current.toMutableList()
        updated[index] = updated[index].withRead()
        return writeLocked(updated).also { if (it) bumpRevision() }
    }

    /**
     * Marks inbound rows for one contact as read. With [itemIds], only rows whose synthetic negative
     * row id is listed are marked (partial visible-row reads).
     */
    fun markReadForContact(contactId: Long, itemIds: Set<Long>? = null): Int = synchronized(lock) {
        if (contactId <= 0L) return 0
        fun matches(entry: PopopxSyntheticInboxMessage): Boolean {
            if (!entry.isInbound || entry.routedContactId != contactId || entry.read) return false
            if (itemIds == null) return true
            val key = entry.primaryKey ?: entry.wireKey ?: return false
            return itemIdFor(key) in itemIds
        }
        if (!persists) {
            var changed = 0
            for (i in memory.indices) {
                val entry = memory[i]
                if (!matches(entry)) continue
                memory[i] = entry.withRead()
                changed++
            }
            if (changed > 0) bumpRevision()
            return changed
        }
        val current = readAllLocked()
        val updated = current.toMutableList()
        var changed = 0
        for (i in updated.indices) {
            val entry = updated[i]
            if (!matches(entry)) continue
            updated[i] = entry.withRead()
            changed++
        }
        if (changed == 0) return 0
        if (!writeLocked(updated)) return 0
        bumpRevision()
        changed
    }

    fun remove(messageId: String): Boolean = synchronized(lock) {
        val key = normalizeKey(messageId) ?: return false
        if (!persists) {
            val before = memory.size
            memory.removeAll { it.matchesKey(key) }
            if (memory.size == before) return false
            bumpRevision()
            return true
        }
        val current = readAllLocked()
        val filtered = current.filterNot { it.matchesKey(key) }
        if (filtered.size == current.size) return false
        return writeLocked(filtered).also { if (it) bumpRevision() }
    }

    /** Removes every row matching either the router UUID or the stamped wire id. */
    fun removeMatching(id: String): Boolean = synchronized(lock) {
        val key = normalizeKey(id) ?: return false
        if (!persists) {
            val before = memory.size
            memory.removeAll { it.matchesKey(key) }
            if (memory.size == before) return false
            bumpRevision()
            return true
        }
        val current = readAllLocked()
        val filtered = current.filterNot { it.matchesKey(key) }
        if (filtered.size == current.size) return false
        return writeLocked(filtered).also { if (it) bumpRevision() }
    }

    /** Advances the delivery state of a persisted outbound reply; false when not a journalled outbound row. */
    fun setOutboundStatus(messageId: String, status: String): Boolean = synchronized(lock) {
        val key = normalizeKey(messageId) ?: return false
        if (!persists) {
            val index = memory.indexOfFirst { it.matchesKey(key) }
            if (index < 0 || !memory[index].isOutbound) return false
            if (memory[index].outboundStatus == status) return false
            memory[index] = memory[index].withOutboundStatus(status)
            bumpRevision()
            return true
        }
        val current = readAllLocked()
        val index = current.indexOfFirst { it.matchesKey(key) }
        if (index < 0 || !current[index].isOutbound) return false
        if (current[index].outboundStatus == status) return false
        val updated = current.toMutableList()
        updated[index] = updated[index].withOutboundStatus(status)
        return writeLocked(updated).also { if (it) bumpRevision() }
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
        for (rawEntry in stored.messages) {
            val entry = rawEntry.canonicalized()
            val keys = keysOf(entry)
            if (keys.isEmpty()) continue
            if (keys.any { it in seen }) continue
            seen.addAll(keys)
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

        internal fun keysOf(message: PopopxSyntheticInboxMessage): Set<String> {
            val primary = message.primaryKey ?: return emptySet()
            val wire = message.wireKey
            return if (wire == null || wire == primary) setOf(primary) else setOf(primary, wire)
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
    val suppressDuplicateInbound: Boolean = false,
    val matchedMessageId: String? = null,
    val inheritedRead: Boolean = false,
)

data class PopopxSyntheticInboxSmpResult(
    val claimed: Boolean,
    val merge: PopopxSyntheticInboxMergeOutcome,
) {
    val synthetic: Boolean get() = merge.matched
    val shouldRemoveSyntheticRows: Boolean get() = merge.shouldRemoveSyntheticRows
    val crossContactRetained: Boolean get() = merge.crossContactRetained
    val matchedMessageId: String? get() = merge.matchedMessageId
    val inheritedRead: Boolean get() = merge.inheritedRead

    /** A main-SMP copy that landed in a duplicate contact chat must not split the routed bubble. */
    val suppressDuplicateInbound: Boolean
        get() = merge.suppressDuplicateInbound || (merge.matched && merge.crossContactRetained)

    /** Only the routed contact (or an unrelated new message) may enter the chat timeline. */
    val accept: Boolean get() = !suppressDuplicateInbound && (claimed || merge.matched)
}

data class PopopxSyntheticInboxWireBindingResult(
    val valid: Boolean,
    val stamped: Boolean,
    val mainSeen: Boolean,
    val entryId: String?,
    val dropped: Boolean,
)

object PopopxSyntheticInboxReconciler {
    /**
     * Consumes a `PPXBRG1_BIND:` control row: stamps the wire id onto the router-keyed synthetic
     * entry, ties both ids together in the dedup ledger, and retires the synthetic row when the
     * main SMP copy already landed. Returns the log-ready flags for the caller.
     */
    fun applyWireBinding(
        routerId: String,
        sharedMsgId: String,
        dedup: PopopxSharedMessageDeduplicator = PopopxSharedMessageDeduplicator.shared,
        store: PopopxSyntheticInboxStore = PopopxSyntheticInboxStore.shared,
    ): PopopxSyntheticInboxWireBindingResult {
        val routerKey = PopopxSyntheticInboxStore.normalizeKey(routerId)
        val wireKey = PopopxSyntheticInboxStore.normalizeKey(sharedMsgId)
        if (routerKey == null || wireKey == null) {
            return PopopxSyntheticInboxWireBindingResult(false, false, false, null, false)
        }
        val stamped = store.setSharedMsgId(routerId, sharedMsgId)
        val entry = store.message(matchingId = routerId)
        val mainSeen = dedup.containsIndependent(sharedMsgId, routerKey)
        if (entry == null) {
            return PopopxSyntheticInboxWireBindingResult(true, stamped, mainSeen, null, false)
        }
        val entryId = entry.messageId.ifBlank { entry.primaryKey ?: routerKey }
        dedup.bindAlias(entry.primaryKey ?: routerKey, wireKey)
        if (!mainSeen) {
            return PopopxSyntheticInboxWireBindingResult(true, stamped, false, entryId, false)
        }
        store.remove(entryId)
        store.removeMatching(routerKey)
        store.removeMatching(wireKey)
        return PopopxSyntheticInboxWireBindingResult(true, stamped, true, entryId, true)
    }

    /** Entries owned by `contactId` whose router or wire id is not yet present in loaded items. */
    fun pendingRestore(
        messages: List<PopopxSyntheticInboxMessage>,
        contactId: Long,
        existingSharedMessageIds: Set<String>,
        resolveSenderContactId: ((String) -> Long?)? = null,
    ): List<PopopxSyntheticInboxMessage> {
        val existing = existingSharedMessageIds.mapNotNull { PopopxSyntheticInboxStore.normalizeKey(it) }.toSet()
        val seen = HashSet<String>()
        val pending = ArrayList<PopopxSyntheticInboxMessage>()
        for (message in messages) {
            if (!message.isInbound) continue
            val owner = resolveSenderContactId
                ?.let { resolve ->
                    message.senderMeshPublicKeyHex.takeIf { it.isNotBlank() }?.let(resolve)
                }
                ?: message.routedContactId
            if (owner != contactId) continue
            val key = message.primaryKey ?: continue
            val wireKey = message.wireKey
            if (key in existing || (wireKey != null && wireKey in existing)) continue
            if (key in seen || (wireKey != null && wireKey in seen)) continue
            seen.add(key)
            if (wireKey != null) seen.add(wireKey)
            pending.add(message)
        }
        return pending.sortedWith(compareBy({ it.receivedAtMs }, { it.localItemId }))
    }

    /**
     * Shared ids already loaded in `contactId`'s chat that the ledger assigns to some other chat.
     * The caller hides these rows from the timeline/preview/unread while keeping the ledger entry
     * that renders the original chat's bubble.
     */
    fun crossContactCopies(
        messages: List<PopopxSyntheticInboxMessage>,
        contactId: Long,
        resolveOwner: (PopopxSyntheticInboxMessage) -> Long? = { it.routedContactId },
        loadedSharedMessageIds: Set<String>,
    ): Set<String> {
        val loaded = loadedSharedMessageIds.mapNotNull { PopopxSyntheticInboxStore.normalizeKey(it) }.toSet()
        if (loaded.isEmpty()) return emptySet()
        val copies = HashSet<String>()
        for (message in messages) {
            if (!message.isInbound) continue
            val keys = listOfNotNull(message.primaryKey, message.wireKey)
                .filter { it.isNotEmpty() && it in loaded }
            if (keys.isEmpty()) continue
            val owner = resolveOwner(message) ?: continue
            if (owner == contactId) continue
            copies.addAll(keys)
        }
        return copies
    }

    /**
     * Resolves a main-SMP copy against the synthetic ledger. Same-contact copies promote the entry
     * by removing it from the ledger so the database row takes over; cross-contact copies (the same
     * identity stored under a duplicate SimpleX contact) retain the original chat's ledger entry
     * and the caller must suppress the duplicate copy instead of splitting the timeline.
     */
    fun mergeMainCopy(
        messageId: String,
        inboundContactId: Long,
        store: PopopxSyntheticInboxStore = PopopxSyntheticInboxStore.shared,
        resolveOwner: ((PopopxSyntheticInboxMessage) -> Long?)? = null,
    ): PopopxSyntheticInboxMergeOutcome {
        val key = PopopxSyntheticInboxStore.normalizeKey(messageId)
            ?: return PopopxSyntheticInboxMergeOutcome(false, false, false, null)
        val entry = store.message(matchingId = key)
            ?: return PopopxSyntheticInboxMergeOutcome(false, false, false, null)
        if (!entry.isInbound) return PopopxSyntheticInboxMergeOutcome(false, false, false, null)
        val matchedMessageId = entry.messageId.ifBlank { entry.primaryKey }
        val inheritedRead = entry.read
        val owner = resolveOwner?.invoke(entry) ?: entry.routedContactId
        if (owner != inboundContactId) {
            return PopopxSyntheticInboxMergeOutcome(
                matched = true,
                shouldRemoveSyntheticRows = false,
                crossContactRetained = true,
                targetContactId = owner,
                suppressDuplicateInbound = true,
                matchedMessageId = matchedMessageId,
                inheritedRead = inheritedRead,
            )
        }
        entry.primaryKey?.let { store.remove(it) }
        store.removeMatching(key)
        return PopopxSyntheticInboxMergeOutcome(
            matched = true,
            shouldRemoveSyntheticRows = true,
            crossContactRetained = false,
            targetContactId = owner,
            suppressDuplicateInbound = false,
            matchedMessageId = matchedMessageId,
            inheritedRead = inheritedRead,
        )
    }

    fun reconcileInboundSmpSharedId(
        sharedMsgId: String,
        inboundContactId: Long,
        dedup: PopopxSharedMessageDeduplicator = PopopxSharedMessageDeduplicator.shared,
        store: PopopxSyntheticInboxStore = PopopxSyntheticInboxStore.shared,
        resolveOwner: ((PopopxSyntheticInboxMessage) -> Long?)? = null,
    ): PopopxSyntheticInboxSmpResult {
        val existing = store.message(matchingId = sharedMsgId)
        val queryKey = PopopxSyntheticInboxStore.normalizeKey(sharedMsgId)
        if (existing != null && queryKey != null) {
            existing.primaryKey?.let { dedup.bindAlias(it, queryKey) }
            existing.wireKey?.let { dedup.bindAlias(existing.primaryKey ?: queryKey, it) }
        }
        val claimed = PopopxSmpInboundDedup.claimSharedMsgId(
            sharedMsgId,
            dedup,
            alsoMessageId = existing?.primaryKey,
        )
        val merge = mergeMainCopy(sharedMsgId, inboundContactId, store, resolveOwner)
        return PopopxSyntheticInboxSmpResult(claimed = claimed, merge = merge)
    }

    /**
     * Restores persisted synthetic rows for a direct chat reload. When `pruneExisting` is true the
     * loaded database rows are authoritative: a ledger entry for the same contact whose router or
     * wire id is already loaded is removed. Memory-only standalone chats pass false so their ledger
     * stays intact while already-rendered shared ids are still skipped.
     */
    fun restoreChatItems(
        store: PopopxSyntheticInboxStore,
        contactId: Long,
        existingItems: List<ChatItem>,
        pruneExisting: Boolean = true,
    ): List<ChatItem> {
        val existing = existingItems.flatMapTo(HashSet()) { item ->
            listOfNotNull(
                PopopxSyntheticInboxStore.normalizeKey(item.meta.itemSharedMsgId),
                PopopxSyntheticInboxStore.normalizeKey(item.meta.msgUuid),
            )
        }
        if (pruneExisting && existing.isNotEmpty()) {
            for (entry in store.messages()) {
                if (!entry.isInbound) continue
                if (entry.routedContactId != contactId) continue
                if (entry.primaryKey in existing || entry.wireKey in existing) {
                    entry.primaryKey?.let { store.remove(it) }
                    store.removeMatching(entry.primaryKey ?: entry.wireKey ?: "")
                }
            }
        }
        val messages = store.messages()
        val inbound = pendingRestore(messages, contactId, existing)
        val crossCopies = crossContactCopies(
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
        return (inbound + outbound)
            .filterNot { entry ->
                entry.primaryKey in crossCopies || entry.wireKey in crossCopies
            }
            .sortedWith(compareBy({ it.receivedAtMs }, { it.localItemId }))
            .map { entry ->
                if (entry.isOutbound) entry.toChatItem() else entry.toChatItem(status = CIStatus.RcvRead())
            }
    }

    /** Inserts restored synthetic rows into the oldest-first timeline at their timestamp position. */
    fun mergeChronological(items: List<ChatItem>, restored: List<ChatItem>): List<ChatItem> {
        if (restored.isEmpty()) return items
        val merged = ArrayList<ChatItem>(items)
        val ids = items.mapTo(HashSet()) { it.id }
        val sharedKeys = items.flatMapTo(HashSet()) { item ->
            listOfNotNull(
                PopopxSyntheticInboxStore.normalizeKey(item.meta.itemSharedMsgId),
                PopopxSyntheticInboxStore.normalizeKey(item.meta.msgUuid),
            )
        }
        val sorted = restored.sortedWith(
            compareBy({ it.meta.itemTs.toEpochMilliseconds() }, { it.id })
        )
        for (item in sorted) {
            if (item.id in ids) continue
            val keys = listOfNotNull(
                PopopxSyntheticInboxStore.normalizeKey(item.meta.itemSharedMsgId),
                PopopxSyntheticInboxStore.normalizeKey(item.meta.msgUuid),
            )
            if (keys.any { it in sharedKeys }) continue
            var index = merged.indexOfFirst { it.meta.itemTs > item.meta.itemTs }
            if (index < 0) index = merged.size
            merged.add(index, item)
            ids.add(item.id)
            sharedKeys.addAll(keys)
        }
        return merged
    }

    fun isSyntheticRowFor(item: ChatItem, normalizedSharedMsgId: String): Boolean =
        isSyntheticRowFor(item, setOf(normalizedSharedMsgId))

    private fun isSyntheticRowFor(item: ChatItem, normalizedKeys: Set<String>): Boolean =
        item.id < 0L &&
            (
                PopopxSyntheticInboxStore.normalizeKey(item.meta.itemSharedMsgId) in normalizedKeys ||
                    PopopxSyntheticInboxStore.normalizeKey(item.meta.msgUuid) in normalizedKeys
            )

    fun removeSyntheticChatItems(
        chatsCtx: ChatModel.ChatsContext,
        sharedMsgId: String,
        alternateId: String? = null,
    ) {
        val keys = HashSet<String>()
        PopopxSyntheticInboxStore.normalizeKey(sharedMsgId)?.let { keys.add(it) }
        PopopxSyntheticInboxStore.normalizeKey(alternateId)?.let { keys.add(it) }
        if (keys.isEmpty()) return
        chatsCtx.chatItems.removeAllAndNotify { item ->
            isSyntheticRowFor(item, keys)
        }
        chatsCtx.removeSyntheticUnreadKeys(keys)
    }

    fun removeSyntheticInboxRows(sharedMsgId: String, alternateId: String? = null) {
        val keys = HashSet<String>()
        PopopxSyntheticInboxStore.normalizeKey(sharedMsgId)?.let { keys.add(it) }
        PopopxSyntheticInboxStore.normalizeKey(alternateId)?.let { keys.add(it) }
        if (keys.isEmpty()) return
        removeSyntheticChatItems(chatModel.chatsContext, sharedMsgId, alternateId)
        chatModel.secondaryChatsContext.value?.let { removeSyntheticChatItems(it, sharedMsgId, alternateId) }
    }

    /** Keeps a promoted main copy read when the synthetic row it supersedes was already read. */
    fun promotedMainCopyItem(cItem: ChatItem, inheritedRead: Boolean): ChatItem =
        if (inheritedRead && cItem.isRcvNew) cItem.withStatus(CIStatus.RcvRead()) else cItem

    /** Runs the main-copy notification callback unless the superseded synthetic row was already read. */
    fun dispatchMainCopyNotification(inheritedRead: Boolean, notify: () -> Unit): Boolean {
        if (inheritedRead) return false
        notify()
        return true
    }
}


/** Cold-launch plan for standalone bridge-incoming chats rebuilt from the synthetic ledger. */
class PopopxMeshBridgeIncomingChatRestore(
  val contacts: List<Contact>,
) {
  class Contact(
    val contactId: Long,
    val senderMeshPublicKeyHex: String,
    val inbound: List<PopopxSyntheticInboxMessage>,
    val outbound: List<PopopxSyntheticInboxMessage>,
    val timeline: List<PopopxSyntheticInboxMessage>,
  ) {
    override fun equals(other: Any?): Boolean =
      other is Contact &&
        other.contactId == contactId &&
        other.senderMeshPublicKeyHex == senderMeshPublicKeyHex &&
        other.inbound == inbound &&
        other.outbound == outbound &&
        other.timeline == timeline

    override fun hashCode(): Int {
      var result = contactId.hashCode()
      result = 31 * result + senderMeshPublicKeyHex.hashCode()
      result = 31 * result + inbound.hashCode()
      result = 31 * result + outbound.hashCode()
      result = 31 * result + timeline.hashCode()
      return result
    }
  }

  override fun equals(other: Any?): Boolean =
    other is PopopxMeshBridgeIncomingChatRestore && other.contacts == contacts

  override fun hashCode(): Int = contacts.hashCode()

  companion object {
    fun plan(messages: List<PopopxSyntheticInboxMessage>): PopopxMeshBridgeIncomingChatRestore {
      val first = PopopxMeshBridgeInboundRouting.firstBridgeIncomingContactId
      val upper = first + PopopxMeshBridgeInboundRouting.bridgeIncomingContactIdSpan
      class Group(val senderHex: String)
      val groups = LinkedHashMap<Long, Pair<Group, MutableList<PopopxSyntheticInboxMessage>>>()
      val seen = HashSet<String>()
      for (entry in messages) {
        val target = entry.routedContactId
        if (target < first || target >= upper) continue
        val hex = PopopxReverseMeshBridgeCodec.canonicalMeshPublicKeyHex(entry.senderMeshPublicKeyHex) ?: continue
        if (PopopxMeshBridgeInboundRouting.bridgeIncomingContactId(hex) != target) continue
        val key = entry.primaryKey ?: continue
        if (!seen.add(key)) continue
        val pair = groups.getOrPut(target) { Group(hex) to ArrayList() }
        pair.second.add(entry)
      }
      val contacts = groups.keys.sorted().mapNotNull { contactId ->
        val (group, entries) = groups[contactId] ?: return@mapNotNull null
        val ordered = entries.sortedWith(compareBy({ it.receivedAtMs }, { it.localItemId }))
        Contact(
          contactId = contactId,
          senderMeshPublicKeyHex = group.senderHex,
          inbound = ordered.filter { it.isInbound },
          outbound = ordered.filter { it.isOutbound },
          timeline = ordered,
        )
      }
      return PopopxMeshBridgeIncomingChatRestore(contacts)
    }
  }
}
