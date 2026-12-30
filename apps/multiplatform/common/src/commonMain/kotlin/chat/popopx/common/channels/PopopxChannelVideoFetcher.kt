package chat.popopx.common.channels

import chat.popopx.common.commerce.ComputePointLedger
import chat.popopx.common.media.pipeline.PopopxEncryptedVideoCache
import chat.popopx.common.transport.PopopxXftpTransferRuntime

/** Downloads XFTP-addressed channel shards, verifies/decrypts them and warms the private encrypted LRU cache. */
object PopopxChannelVideoFetcher {
  fun needsPrefetch(video: PopopxChannelVideo): Boolean =
    video.shards.any { it.url.startsWith(PopopxXftpTransferRuntime.LINK_PREFIX) }

  suspend fun prefetch(
    video: PopopxChannelVideo,
    ledger: ComputePointLedger? = null,
    cache: PopopxEncryptedVideoCache? = null,
    signerKeyOverride: ByteArray? = null,
    downloader: suspend (String) -> ByteArray? = { PopopxXftpTransferRuntime.downloadBytes(it) },
  ): Boolean {
    val contentKey = PopopxChannelVideoAccess.resolveContentKey(video, ledger) ?: return false
    val signerKey = signerKeyOverride ?: PopopxChannelsCatalog.signerKey(video.id) ?: return false
    val resolvedCache = cache ?: PopopxEncryptedVideoCache.shared()
    for (shard in video.shards) {
      val cacheKey = PopopxEncryptedVideoCache.shardKey(video.id, shard)
      if (resolvedCache.contains(cacheKey)) continue
      val ciphertext = when {
        shard.url.startsWith(PopopxXftpTransferRuntime.LINK_PREFIX) ->
          downloader(shard.url) ?: return false
        else -> PopopxShardPipeline.fetch(shard.url, shard.bytes) ?: return false
      }
      val verdict = PopopxShardPipeline.open(video, shard, ciphertext, signerKey, contentKey)
      if (verdict !is PopopxShardVerdict.Opened) return false
      if (!resolvedCache.put(cacheKey, verdict.plaintext)) return false
    }
    return true
  }
}
