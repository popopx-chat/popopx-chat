package chat.popopx.common.mesh

import chat.popopx.common.platform.filesDir
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Durable ids whose reverse reply was sent anonymously over SMP and is therefore already sent. */
class PopopxMeshRelaySentLedger(
  private val fileURL: File? = null,
  private val persists: Boolean = true,
  maxCount: Int = DEFAULT_MAX_COUNT,
  private val filesRoot: () -> File = { filesDir },
) {
  private val lock = Any()
  private val maxCount: Int = maxOf(1, maxCount)
  private val ids = ArrayList<String>()
  private val index = HashSet<String>()
  private var loaded = false

  fun mark(messageId: String): Boolean = synchronized(lock) {
    ensureLoaded()
    val key = normalize(messageId) ?: return false
    if (!index.add(key)) return false
    ids.add(key)
    while (ids.size > maxCount) index.remove(ids.removeAt(0))
    persist()
    true
  }

  fun contains(messageId: String): Boolean = synchronized(lock) {
    ensureLoaded()
    val key = normalize(messageId) ?: return false
    key in index
  }

  fun remove(messageId: String): Boolean = synchronized(lock) {
    ensureLoaded()
    val key = normalize(messageId) ?: return false
    if (!index.remove(key)) return false
    ids.removeAll { it == key }
    persist()
    true
  }

  fun all(): List<String> = synchronized(lock) {
    ensureLoaded()
    ids.toList()
  }

  fun count(): Int = synchronized(lock) {
    ensureLoaded()
    ids.size
  }

  fun reset(): Boolean = synchronized(lock) {
    ids.clear()
    index.clear()
    loaded = true
    resolvedFileURL()?.let { url ->
      runCatching { if (url.exists()) url.delete() }
    }
    true
  }

  fun clear(): Boolean = synchronized(lock) {
    ids.clear()
    index.clear()
    loaded = true
    persist()
    true
  }

  private fun resolvedFileURL(): File? {
    if (!persists) return null
    return fileURL ?: defaultFileURL(filesRoot())
  }

  private fun ensureLoaded() {
    if (loaded) return
    loaded = true
    val url = resolvedFileURL() ?: return
    if (!url.isFile) return
    val raw = runCatching { url.readText(Charsets.UTF_8) }.getOrNull() ?: return
    val stored = runCatching { ledgerJson.decodeFromString<StoredRelaySent>(raw) }.getOrNull() ?: return
    if (stored.schemaVersion != SCHEMA_VERSION) return
    for (rawId in stored.messageIds) {
      val key = normalize(rawId) ?: continue
      if (index.add(key)) ids.add(key)
    }
    while (ids.size > maxCount) index.remove(ids.removeAt(0))
  }

  private fun persist() {
    val url = resolvedFileURL() ?: return
    val payload = ledgerJson.encodeToString(
      StoredRelaySent(schemaVersion = SCHEMA_VERSION, messageIds = ids)
    )
    runCatching { writeAtomically(url, payload) }
  }

  @Serializable
  private data class StoredRelaySent(
    val schemaVersion: Int = SCHEMA_VERSION,
    val messageIds: List<String> = emptyList(),
  )

  companion object {
    const val FILE_NAME: String = "relay_sent_ids.json"
    const val SCHEMA_VERSION: Int = 1
    const val DEFAULT_MAX_COUNT: Int = 512

    private val ledgerJson = Json {
      ignoreUnknownKeys = true
      encodeDefaults = true
    }

    fun normalize(id: String?): String? {
      val trimmed = id?.trim() ?: return null
      if (trimmed.isEmpty()) return null
      return trimmed.lowercase()
    }

    fun defaultFileURL(root: File = filesDir): File =
      File(PopopxMeshWipe.sandboxDirectory(root), FILE_NAME)

    fun inMemory(maxCount: Int = DEFAULT_MAX_COUNT): PopopxMeshRelaySentLedger =
      PopopxMeshRelaySentLedger(fileURL = null, persists = false, maxCount = maxCount)

    val shared: PopopxMeshRelaySentLedger by lazy { PopopxMeshRelaySentLedger() }
  }
}

/** Contacts that exist only as anonymous relay transport legs and must never receive identity beacons. */
class PopopxMeshRelayContactsStore(
  private val fileURL: File? = null,
  private val persists: Boolean = true,
  maxCount: Int = DEFAULT_MAX_COUNT,
  private val filesRoot: () -> File = { filesDir },
) {
  private val lock = Any()
  private val maxCount: Int = maxOf(1, maxCount)
  private val ids = ArrayList<Long>()
  private val index = HashSet<Long>()
  private var loaded = false

  fun mark(contactId: Long): Boolean = synchronized(lock) {
    if (contactId <= 0L) return false
    ensureLoaded()
    if (!index.add(contactId)) return false
    ids.add(contactId)
    while (ids.size > maxCount) index.remove(ids.removeAt(0))
    persist()
    true
  }

  fun isRelayContact(contactId: Long): Boolean = synchronized(lock) {
    if (contactId <= 0L) return false
    ensureLoaded()
    contactId in index
  }

  fun remove(contactId: Long): Boolean = synchronized(lock) {
    if (contactId <= 0L) return false
    ensureLoaded()
    if (!index.remove(contactId)) return false
    ids.removeAll { it == contactId }
    persist()
    true
  }

  fun all(): List<Long> = synchronized(lock) {
    ensureLoaded()
    ids.toList()
  }

  fun count(): Int = synchronized(lock) {
    ensureLoaded()
    ids.size
  }

  fun reset(): Boolean = synchronized(lock) {
    ids.clear()
    index.clear()
    loaded = true
    resolvedFileURL()?.let { url ->
      runCatching { if (url.exists()) url.delete() }
    }
    true
  }

  fun clear(): Boolean = synchronized(lock) {
    ids.clear()
    index.clear()
    loaded = true
    persist()
    true
  }

  private fun resolvedFileURL(): File? {
    if (!persists) return null
    return fileURL ?: defaultFileURL(filesRoot())
  }

  private fun ensureLoaded() {
    if (loaded) return
    loaded = true
    val url = resolvedFileURL() ?: return
    if (!url.isFile) return
    val raw = runCatching { url.readText(Charsets.UTF_8) }.getOrNull() ?: return
    val stored = runCatching { contactsJson.decodeFromString<StoredRelayContacts>(raw) }.getOrNull() ?: return
    if (stored.schemaVersion != SCHEMA_VERSION) return
    for (rawId in stored.contactIds) {
      if (rawId <= 0L) continue
      if (index.add(rawId)) ids.add(rawId)
    }
    while (ids.size > maxCount) index.remove(ids.removeAt(0))
  }

  private fun persist() {
    val url = resolvedFileURL() ?: return
    val payload = contactsJson.encodeToString(
      StoredRelayContacts(schemaVersion = SCHEMA_VERSION, contactIds = ids)
    )
    runCatching { writeAtomically(url, payload) }
  }

  @Serializable
  private data class StoredRelayContacts(
    val schemaVersion: Int = SCHEMA_VERSION,
    val contactIds: List<Long> = emptyList(),
  )

  companion object {
    const val FILE_NAME: String = "relay_contacts.json"
    const val SCHEMA_VERSION: Int = 1
    const val DEFAULT_MAX_COUNT: Int = 128

    private val contactsJson = Json {
      ignoreUnknownKeys = true
      encodeDefaults = true
    }

    fun defaultFileURL(root: File = filesDir): File =
      File(PopopxMeshWipe.sandboxDirectory(root), FILE_NAME)

    fun inMemory(maxCount: Int = DEFAULT_MAX_COUNT): PopopxMeshRelayContactsStore =
      PopopxMeshRelayContactsStore(fileURL = null, persists = false, maxCount = maxCount)

    val shared: PopopxMeshRelayContactsStore by lazy { PopopxMeshRelayContactsStore() }
  }
}

private fun writeAtomically(url: File, payload: String) {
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
}
