package chat.popopx.common.mesh

import chat.popopx.common.platform.filesDir
import chat.popopx.common.platform.tmpDir
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * One persistent ledger shared by the Bluetooth mesh path and the Internet SMP path. Both channels
 * preserve the sender's message id verbatim, so whichever copy arrives first claims it and the other
 * is dropped before it can produce a second row, bubble, unread increment or side effect.
 */
class PopopxSharedMessageDeduplicator(
  private val fileURL: File? = null,
  private val persists: Boolean = true,
  maxAgeSeconds: Long = DEFAULT_MAX_AGE_SECONDS,
  maxCount: Int = DEFAULT_MAX_COUNT,
  private val nowMillis: () -> Long = { System.currentTimeMillis() },
  private val filesRoot: () -> File = { filesDir },
  private val tmpRoot: () -> File = { tmpDir },
) {
  private data class Entry(
    val id: String,
    val seenAtMs: Long,
    val aliases: List<String> = emptyList(),
  ) {
    fun keys(): List<String> = if (aliases.isEmpty()) listOf(id) else listOf(id) + aliases

    fun hasKey(key: String): Boolean = id == key || aliases.any { it == key }
  }

  private val lock = Any()
  private val maxAgeMillis: Long = maxOf(0L, maxAgeSeconds) * 1_000L
  private val maxCount: Int = maxOf(1, maxCount)
  private val entries = ArrayList<Entry>()
  private val index = HashSet<String>()
  private var loaded = false
  private var hits = 0

  /**
   * true the first time an id is seen (recorded immediately), false if any earlier delivery
   * claimed it under either the router UUID or the stamped wire id.
   */
  fun claim(
    id: String,
    nowMillis: Long = nowMillis(),
    alsoId: String? = null,
  ): Boolean = synchronized(lock) {
    ensureLoaded()
    val key = normalize(id) ?: return true
    val alias = alsoId?.let { normalize(it) }?.takeIf { it != key }
    prune(nowMillis)
    val matched = entries.firstOrNull { entry -> entry.hasKey(key) || (alias != null && entry.hasKey(alias)) }
    if (matched != null || key in index || (alias != null && alias in index)) {
      if (matched != null) {
        val missing = listOfNotNull(key, alias).filter { candidate -> !matched.hasKey(candidate) }
        if (missing.isNotEmpty()) {
          replaceEntryLocked(matched, matched.copy(aliases = matched.aliases + missing))
          persist()
        }
      }
      hits += 1
      return false
    }
    val aliases = listOfNotNull(alias).distinct()
    entries.add(Entry(key, maxOf(0L, nowMillis), aliases))
    index.add(key)
    aliases.forEach { index.add(it) }
    trimToCount()
    persist()
    return true
  }

  /** Same as [claim] but without recording. */
  fun contains(id: String, nowMillis: Long = nowMillis()): Boolean = synchronized(lock) {
    ensureLoaded()
    val key = normalize(id) ?: return false
    prune(nowMillis)
    return index.contains(key)
  }

  /**
   * True only when [id] was seen under an entry that does not also carry [otherKey]. A carrier claim
   * that aliases router and wire ids together must not look like a separate main-copy arrival.
   */
  fun containsIndependent(
    id: String,
    otherKey: String?,
    nowMillis: Long = nowMillis(),
  ): Boolean = synchronized(lock) {
    ensureLoaded()
    val key = normalize(id) ?: return false
    val other = otherKey?.let { normalize(it) }
    prune(nowMillis)
    return entries.any { entry -> entry.hasKey(key) && (other == null || !entry.hasKey(other)) }
  }

  /**
   * Ties the carrier's router UUID to the wire id a late `PPXBRG1_BIND:` announced, so a main SMP
   * copy arriving under either key is rejected as a duplicate.
   */
  fun bindAlias(
    existingKey: String,
    newKey: String,
    nowMillis: Long = nowMillis(),
  ): Boolean = synchronized(lock) {
    ensureLoaded()
    val first = normalize(existingKey) ?: return false
    val second = normalize(newKey) ?: return false
    if (first == second) return false
    prune(nowMillis)
    val firstEntry = entries.firstOrNull { it.hasKey(first) }
    val secondEntry = entries.firstOrNull { it.hasKey(second) }
    when {
      firstEntry != null && secondEntry != null && firstEntry !== secondEntry -> {
        val mergedAliases = (firstEntry.keys() + secondEntry.keys())
          .filter { it != firstEntry.id }
          .distinct()
        val merged = firstEntry.copy(
          seenAtMs = minOf(firstEntry.seenAtMs, secondEntry.seenAtMs),
          aliases = mergedAliases,
        )
        entries.remove(secondEntry)
        secondEntry.keys().forEach { index.remove(it) }
        replaceEntryLocked(firstEntry, merged)
        persist()
        true
      }
      firstEntry != null -> {
        if (firstEntry.hasKey(second)) return false
        replaceEntryLocked(firstEntry, firstEntry.copy(aliases = firstEntry.aliases + second))
        index.add(second)
        persist()
        true
      }
      secondEntry != null -> {
        if (secondEntry.hasKey(first)) return false
        replaceEntryLocked(secondEntry, secondEntry.copy(aliases = secondEntry.aliases + first))
        index.add(first)
        persist()
        true
      }
      else -> {
        val created = Entry(first, maxOf(0L, nowMillis), aliases = listOf(second))
        entries.add(created)
        index.add(first)
        index.add(second)
        trimToCount()
        persist()
        true
      }
    }
  }

  /** Gives back a claim whose local delivery failed, so a retry or the other channel can still take it. */
  fun release(id: String) = synchronized(lock) {
    ensureLoaded()
    val key = normalize(id) ?: return
    if (key !in index) return
    val matched = entries.firstOrNull { it.hasKey(key) } ?: return
    entries.remove(matched)
    matched.keys().forEach { index.remove(it) }
    persist()
  }

  /** Records an id that was already shown by an older path, so a later mesh/SMP copy is dropped. */
  fun record(
    id: String,
    nowMillis: Long = nowMillis(),
    alsoId: String? = null,
  ) {
    claim(id, nowMillis, alsoId)
  }

  fun count(nowMillis: Long = nowMillis()): Int = synchronized(lock) {
    ensureLoaded()
    prune(nowMillis)
    entries.size
  }

  fun duplicateHits(): Int = synchronized(lock) { hits }

  /** Loads the persisted ledger (and prunes expired rows) before any receive pipeline starts. */
  fun preload(): Int = synchronized(lock) {
    ensureLoaded()
    prune(nowMillis())
    entries.size
  }

  fun reset() = synchronized(lock) {
    entries.clear()
    index.clear()
    loaded = true
    resolvedFileURL()?.let { runCatching { it.delete() } }
    if (persists && fileURL == null) runCatching { legacyFileURL().delete() }
  }

  fun reload() = synchronized(lock) {
    entries.clear()
    index.clear()
    loaded = false
    ensureLoaded()
  }

  private fun resolvedFileURL(): File? {
    if (!persists) return null
    return fileURL ?: defaultFileURL(filesRoot())
  }

  private fun legacyFileURL(): File = defaultLegacyFileURL(tmpRoot())

  private fun ensureLoaded() {
    if (loaded) return
    loaded = true
    val url = resolvedFileURL() ?: return
    val legacyURL = if (fileURL == null) legacyFileURL() else null
    val legacy = legacyURL != null && !url.exists()
    val source = if (legacy) {
      legacyURL?.takeIf { it.exists() } ?: return
    } else {
      url.takeIf { it.exists() } ?: return
    }
    val raw = runCatching { source.readText(Charsets.UTF_8) }.getOrNull() ?: return
    val root = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return
    val array = root["entries"] as? JsonArray ?: return
    for (element in array) {
      val obj = element as? JsonObject ?: continue
      val id = (obj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
      val seenAt = (obj["seenAtMs"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: continue
      if (id in index) continue
      val aliases = ArrayList<String>()
      val rawAliases = obj["aliases"] as? JsonArray
      if (rawAliases != null) {
        for (aliasElement in rawAliases) {
          val alias = (aliasElement as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
          if (alias == id || alias in index || alias in aliases) continue
          aliases.add(alias)
        }
      }
      entries.add(Entry(id, seenAt, aliases))
      index.add(id)
      aliases.forEach { index.add(it) }
    }
    entries.sortBy { it.seenAtMs }
    trimToCount()
    if (legacy) {
      persist()
      if (url.exists()) runCatching { source.delete() }
    }
  }

  private fun replaceEntryLocked(old: Entry, updated: Entry) {
    val position = entries.indexOf(old)
    if (position < 0) return
    old.keys().forEach { index.remove(it) }
    entries[position] = updated
    updated.keys().forEach { index.add(it) }
  }

  private fun prune(nowMillis: Long) {
    if (maxAgeMillis <= 0L) return
    val cutoff = maxOf(0L, nowMillis - maxAgeMillis)
    val kept = entries.filter { it.seenAtMs >= cutoff }
    if (kept.size == entries.size) return
    entries.clear()
    entries.addAll(kept)
    index.clear()
    for (entry in entries) entry.keys().forEach { index.add(it) }
    persist()
  }

  private fun trimToCount() {
    if (entries.size <= maxCount) return
    val drop = entries.size - maxCount
    for (i in 0 until drop) entries[i].keys().forEach { index.remove(it) }
    while (entries.size > maxCount) entries.removeAt(0)
  }

  private fun persist() {
    val url = resolvedFileURL() ?: return
    val json = buildString {
      append("{\"entries\":[")
      entries.forEachIndexed { i, entry ->
        if (i > 0) append(',')
        append("{\"id\":")
        append(PopopxMeshEnvelope.jsonString(entry.id))
        append(",\"seenAtMs\":")
        append(entry.seenAtMs)
        if (entry.aliases.isNotEmpty()) {
          append(",\"aliases\":[")
          entry.aliases.forEachIndexed { aliasIndex, alias ->
            if (aliasIndex > 0) append(',')
            append(PopopxMeshEnvelope.jsonString(alias))
          }
          append(']')
        }
        append('}')
      }
      append("],\"schemaVersion\":1}")
    }
    runCatching {
      val parent = url.absoluteFile.parentFile
      if (parent != null && !parent.exists()) parent.mkdirs()
      val tmp = File(parent, ".${url.name}.tmp-${System.nanoTime()}")
      try {
        FileOutputStream(tmp).use { out ->
          out.write(json.toByteArray(Charsets.UTF_8))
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
  }

  companion object {
    const val FILE_NAME: String = "received_message_ids.json"
    const val DEFAULT_MAX_AGE_SECONDS: Long = 7L * 24L * 60L * 60L
    const val defaultMaxAge: Long = DEFAULT_MAX_AGE_SECONDS
    const val DEFAULT_MAX_COUNT: Int = 4_096
    const val defaultMaxCount: Int = DEFAULT_MAX_COUNT

    /** Normalizes ids uniformly so an uppercase UUID and a lowercase copy collide; invalid ids are never remembered. */
    fun normalize(id: String): String? {
      val trimmed = id.trim()
      if (trimmed.isEmpty() || trimmed.encodeToByteArray().size > 128) return null
      return trimmed.lowercase()
    }

    fun inMemory(
      maxAgeSeconds: Long = DEFAULT_MAX_AGE_SECONDS,
      maxCount: Int = DEFAULT_MAX_COUNT,
    ): PopopxSharedMessageDeduplicator =
      PopopxSharedMessageDeduplicator(fileURL = null, persists = false, maxAgeSeconds = maxAgeSeconds, maxCount = maxCount)

    fun defaultFileURL(root: File = filesDir): File = File(PopopxMeshWipe.sandboxDirectory(root), FILE_NAME)

    fun defaultLegacyFileURL(root: File = tmpDir): File = File(PopopxMeshWipe.sandboxDirectory(root), FILE_NAME)

    val shared: PopopxSharedMessageDeduplicator = PopopxSharedMessageDeduplicator()
  }
}

/** Shared-message-id claim for ordinary SMP inbound rows (sender's `itemSharedMsgId`). */
object PopopxSmpInboundDedup {
  fun claimSharedMsgId(
    itemSharedMsgId: String?,
    dedup: PopopxSharedMessageDeduplicator = PopopxSharedMessageDeduplicator.shared,
    alsoMessageId: String? = null,
  ): Boolean {
    val id = itemSharedMsgId?.trim()
    if (id.isNullOrEmpty()) return true
    val also = alsoMessageId?.trim()?.takeIf { it.isNotEmpty() }
    return dedup.claim(id, alsoId = also)
  }
}
