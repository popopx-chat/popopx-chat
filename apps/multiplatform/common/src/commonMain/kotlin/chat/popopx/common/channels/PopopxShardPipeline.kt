package chat.popopx.common.channels

import chat.popopx.common.crypto.AEAD_NONCE_BYTES
import chat.popopx.common.crypto.aesGcmOpen
import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.ed25519Verify
import chat.popopx.common.crypto.sha256Hex
import chat.popopx.common.media.pipeline.PopopxEncryptedVideoCache
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * The verification half of the encrypted shard stream, kept apart from the player so it runs (and is
 * tested) on the desktop JVM with no Android in the loop: fetch a shard's ciphertext, check it against the
 * descriptor exactly as signed, then open it under the video's content key.
 *
 * Order matters and is cheapest-first: size, digest, descriptor signature, key presence, AES-GCM. The
 * digest check makes a tampered byte fail before any Ed25519 work, and the signature check means the IV
 * and the URL were the node's before the nonce is ever used — a swapped IV would otherwise decrypt to
 * garbage that only the tag rejects.
 *
 * This layer performs NETWORK I/O in [fetchShards]; callers keep it off the main thread (the Android
 * data source runs it on ExoPlayer's loading thread).
 */

enum class PopopxShardRefusal {
  /** The fetched bytes are not the length the descriptor promised. */
  SIZE,
  /** Ciphertext does not hash to the descriptor's `sha256`. */
  DIGEST,
  /** The descriptor signature does not verify under the pinned node key. */
  SIGNATURE,
  /** The video carries no content key (locked/paid), so nothing may be opened. */
  KEY,
  /** AES-GCM refused: wrong key, wrong nonce, or a tampered tag. */
  DECRYPT,
}

sealed class PopopxShardVerdict {
  data class Opened(val plaintext: ByteArray) : PopopxShardVerdict()
  data class Refused(val reason: PopopxShardRefusal) : PopopxShardVerdict()
}

object PopopxShardPipeline {
  fun open(
    video: PopopxChannelVideo,
    shard: PopopxChannelShard,
    ciphertext: ByteArray,
    nodeKey: ByteArray,
    contentKeyOverride: ByteArray? = null,
  ): PopopxShardVerdict {
    if (ciphertext.isEmpty() || ciphertext.size.toLong() != shard.bytes) {
      return PopopxShardVerdict.Refused(PopopxShardRefusal.SIZE)
    }
    if (sha256Hex(ciphertext) != shard.sha256.lowercase()) {
      return PopopxShardVerdict.Refused(PopopxShardRefusal.DIGEST)
    }
    val signature = base64UrlDecode(shard.signature)
      ?: return PopopxShardVerdict.Refused(PopopxShardRefusal.SIGNATURE)
    if (!ed25519Verify(nodeKey, PopopxChannelsWire.canonicalShardBody(shard), signature)) {
      return PopopxShardVerdict.Refused(PopopxShardRefusal.SIGNATURE)
    }
    val key = when {
      contentKeyOverride != null -> contentKeyOverride.takeIf { it.size == 32 }
      else -> PopopxChannelsWire.contentKeyBytes(video)
    } ?: return PopopxShardVerdict.Refused(PopopxShardRefusal.KEY)
    val nonce = base64UrlDecode(shard.iv)
    if (nonce == null || nonce.size != AEAD_NONCE_BYTES) {
      return PopopxShardVerdict.Refused(PopopxShardRefusal.DECRYPT)
    }
    val plaintext = aesGcmOpen(key, nonce, ciphertext, ByteArray(0))
      ?: return PopopxShardVerdict.Refused(PopopxShardRefusal.DECRYPT)
    return PopopxShardVerdict.Opened(plaintext)
  }

  /**
   * Synchronous GET with a hard ceiling. Only `http` and `https` are ever dialed — the descriptor URL comes
   * from a signed envelope, but the scheme check keeps a producer mistake (or a compromised node) from
   * turning this into a file:/ftp: fetcher on the phone. Reads one byte past `maximumBytes` before giving
   * up, so an oversized body is detected without buffering it.
   */
  fun fetch(url: String, maximumBytes: Long): ByteArray? {
    val parsed = try {
      URL(url)
    } catch (_: Exception) {
      return null
    }
    if (parsed.protocol != "https" && parsed.protocol != "http") return null
    val connection = try {
      parsed.openConnection()
    } catch (_: Exception) {
      return null
    } as? HttpURLConnection ?: return null
    return try {
      connection.connectTimeout = 15_000
      connection.readTimeout = 15_000
      connection.instanceFollowRedirects = true
      val stream = connection.inputStream
      stream.use {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
          val read = it.read(buffer)
          if (read < 0) break
          total += read
          if (total > maximumBytes) return null
          out.write(buffer, 0, read)
        }
        out.toByteArray()
      }
    } catch (_: Exception) {
      null
    } finally {
      try {
        connection.disconnect()
      } catch (_: Exception) {
      }
    }
  }

  /** Fetch + verify + decrypt one shard, the whole per-shard path a player needs. */
  fun fetchAndOpen(
    video: PopopxChannelVideo,
    shard: PopopxChannelShard,
    nodeKey: ByteArray,
    contentKeyOverride: ByteArray? = null,
    cache: PopopxEncryptedVideoCache? = null,
  ): PopopxShardVerdict {
    val cacheKey = cache?.let { PopopxEncryptedVideoCache.shardKey(video.id, shard) }
    if (cache != null && cacheKey != null) {
      cache.get(cacheKey)?.let { return PopopxShardVerdict.Opened(it) }
    }
    val ciphertext = fetch(shard.url, shard.bytes) ?: return PopopxShardVerdict.Refused(PopopxShardRefusal.SIZE)
    val verdict = open(video, shard, ciphertext, nodeKey, contentKeyOverride)
    if (verdict is PopopxShardVerdict.Opened && cache != null && cacheKey != null) {
      cache.put(cacheKey, verdict.plaintext)
    }
    return verdict
  }
}
