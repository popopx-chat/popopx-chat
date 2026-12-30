package chat.popopx.common.media.pipeline

import chat.popopx.common.channels.PopopxChannelShard
import chat.popopx.common.crypto.AEAD_NONCE_BYTES
import chat.popopx.common.crypto.aesGcmOpen
import chat.popopx.common.crypto.aesGcmSeal
import chat.popopx.common.crypto.base64Decode
import chat.popopx.common.crypto.base64Encode
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.crypto.sha256Hex
import chat.popopx.common.platform.appFilesDir
import chat.popopx.common.platform.databaseExportDir
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

data class PopopxVideoCacheStats(
  val hits: Int,
  val misses: Int,
  val entries: Int,
  val storedBytes: Long,
  val quotaBytes: Long,
  val evictions: Int,
)

@Serializable
private data class PopopxCacheEntry(
  val key: String,
  val fileName: String,
  val plainBytes: Long,
  val storedBytes: Long,
  val lastAccessMs: Long,
)

@Serializable
private data class PopopxCacheIndex(
  val version: Int = 1,
  val entries: List<PopopxCacheEntry> = emptyList(),
)

/**
 * App-private encrypted LRU cache for already-unlocked channel video shards. Bytes are sealed with
 * AES-GCM using a device-local cache key before touching disk; a cache hit serves the plaintext with
 * zero network traffic, which is what makes `REPEAT_MODE_ONE` seamless without re-fetching shards.
 */
class PopopxEncryptedVideoCache(
  private val rootDir: File = File(databaseExportDir, DEFAULT_DIR_NAME),
  private val keyFile: File = File(appFilesDir, DEFAULT_KEY_FILE),
  val quotaBytes: Long = DEFAULT_QUOTA_BYTES,
  private val nowMs: () -> Long = { System.currentTimeMillis() },
  keyOverride: ByteArray? = null,
) {
  private val json = Json { ignoreUnknownKeys = true }
  private val secretKey: ByteArray = keyOverride?.takeIf { it.size == 32 } ?: loadOrCreateKey()
  private val entries = LinkedHashMap<String, PopopxCacheEntry>()
  private var loaded = false
  private var hits = 0
  private var misses = 0
  private var evictions = 0
  private var totalStored = 0L

  init {
    if (quotaBytes <= 0) error("cache quota must be positive")
  }

  @Synchronized
  private fun ensureLoaded() {
    if (loaded) return
    loaded = true
    rootDir.mkdirs()
    val indexFile = File(rootDir, INDEX_FILE_NAME)
    val index = runCatching {
      if (!indexFile.exists()) null
      else json.decodeFromString(PopopxCacheIndex.serializer(), indexFile.readText())
    }.getOrNull()
    if (index == null) return
    for (entry in index.entries) {
      val file = File(rootDir, entry.fileName)
      if (!file.isFile) continue
      entries[entry.key] = entry.copy(storedBytes = file.length())
      totalStored += file.length()
    }
    while (totalStored > quotaBytes && entries.isNotEmpty()) {
      evictOldest()
    }
  }

  @Synchronized
  fun get(key: String): ByteArray? {
    ensureLoaded()
    val entry = entries[key]
    if (entry == null) {
      misses += 1
      return null
    }
    val file = File(rootDir, entry.fileName)
    val stored = runCatching { if (file.isFile) file.readBytes() else null }.getOrNull()
    if (stored == null || stored.size <= AEAD_NONCE_BYTES) {
      removeEntryLocked(key)
      misses += 1
      return null
    }
    val nonce = stored.copyOfRange(0, AEAD_NONCE_BYTES)
    val ciphertext = stored.copyOfRange(AEAD_NONCE_BYTES, stored.size)
    val plaintext = aesGcmOpen(secretKey, nonce, ciphertext, aad(key))
    if (plaintext == null) {
      removeEntryLocked(key)
      misses += 1
      return null
    }
    hits += 1
    entries[key] = entry.copy(lastAccessMs = nowMs())
    reorderByAccess()
    persistIndexLocked()
    return plaintext
  }

  @Synchronized
  fun put(key: String, plaintext: ByteArray): Boolean {
    ensureLoaded()
    val nonce = randomBytes(AEAD_NONCE_BYTES)
    val ciphertext = aesGcmSeal(secretKey, nonce, plaintext, aad(key)) ?: return false
    val stored = nonce + ciphertext
    if (stored.size.toLong() > quotaBytes) return false
    if (entries.containsKey(key)) removeEntryLocked(key)
    while (totalStored + stored.size > quotaBytes && entries.isNotEmpty()) {
      evictOldest()
    }
    val fileName = sha256Hex(key.encodeToByteArray()) + ".bin"
    val file = File(rootDir, fileName)
    return try {
      rootDir.mkdirs()
      val tmp = File(rootDir, "$fileName.tmp")
      tmp.writeBytes(stored)
      if (file.exists()) file.delete()
      if (!tmp.renameTo(file)) {
        file.writeBytes(stored)
        tmp.delete()
      }
      val entry = PopopxCacheEntry(
        key = key,
        fileName = fileName,
        plainBytes = plaintext.size.toLong(),
        storedBytes = stored.size.toLong(),
        lastAccessMs = nowMs(),
      )
      entries[key] = entry
      totalStored += stored.size
      reorderByAccess()
      persistIndexLocked()
      true
    } catch (_: Exception) {
      false
    }
  }

  @Synchronized
  fun contains(key: String): Boolean {
    ensureLoaded()
    val entry = entries[key] ?: return false
    return File(rootDir, entry.fileName).isFile
  }

  @Synchronized
  fun remove(key: String) {
    ensureLoaded()
    removeEntryLocked(key)
    persistIndexLocked()
  }

  @Synchronized
  fun clear() {
    loaded = true
    entries.clear()
    totalStored = 0L
    hits = 0
    misses = 0
    evictions = 0
    if (rootDir.exists()) {
      rootDir.listFiles()?.forEach { it.delete() }
    }
  }

  @Synchronized
  fun stats(): PopopxVideoCacheStats = PopopxVideoCacheStats(
    hits = hits,
    misses = misses,
    entries = entries.size,
    storedBytes = totalStored,
    quotaBytes = quotaBytes,
    evictions = evictions,
  )

  @Synchronized
  fun keysInLruOrder(): List<String> = entries.keys.toList()

  private fun evictOldest() {
    val oldest = entries.values.minByOrNull { it.lastAccessMs } ?: return
    removeEntryLocked(oldest.key)
    evictions += 1
  }

  private fun removeEntryLocked(key: String) {
    val entry = entries.remove(key) ?: return
    totalStored = (totalStored - entry.storedBytes).coerceAtLeast(0L)
    runCatching { File(rootDir, entry.fileName).delete() }
  }

  private fun reorderByAccess() {
    val sorted = entries.values.sortedBy { it.lastAccessMs }
    entries.clear()
    for (entry in sorted) entries[entry.key] = entry
  }

  private fun persistIndexLocked() {
    runCatching {
      rootDir.mkdirs()
      val index = PopopxCacheIndex(entries = entries.values.toList())
      val tmp = File(rootDir, "$INDEX_FILE_NAME.tmp")
      tmp.writeText(json.encodeToString(PopopxCacheIndex.serializer(), index))
      val target = File(rootDir, INDEX_FILE_NAME)
      if (target.exists()) target.delete()
      if (!tmp.renameTo(target)) {
        target.writeText(tmp.readText())
        tmp.delete()
      }
    }
  }

  private fun loadOrCreateKey(): ByteArray {
    runCatching {
      if (keyFile.isFile) {
        val decoded = base64Decode(keyFile.readText().trim())
        if (decoded != null && decoded.size == 32) return decoded
      }
      keyFile.parentFile?.mkdirs()
      val fresh = randomBytes(32)
      keyFile.writeText(base64Encode(fresh))
      return fresh
    }
    // A read-only key location still needs a usable in-memory key for this process.
    return randomBytes(32)
  }

  private fun aad(key: String): ByteArray = "popopx.encrypted-cache.v1|$key".encodeToByteArray()

  companion object {
    const val DEFAULT_DIR_NAME = "popopx_encrypted_media_cache"
    const val DEFAULT_KEY_FILE = "popopx_media_cache.key"
    const val INDEX_FILE_NAME = "index.json"
    const val DEFAULT_QUOTA_BYTES: Long = 64L * 1024L * 1024L

    fun shardKey(videoId: String, shard: PopopxChannelShard): String =
      "channel-video|$videoId|${shard.index}|${shard.sha256}"

    @Volatile
    private var sharedInstance: PopopxEncryptedVideoCache? = null

    fun shared(): PopopxEncryptedVideoCache =
      sharedInstance ?: synchronized(this) {
        sharedInstance ?: PopopxEncryptedVideoCache().also { sharedInstance = it }
      }
  }
}
