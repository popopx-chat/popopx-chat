package chat.popopx.common.channels

import android.net.Uri
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.upstream.BaseDataSource
import com.google.android.exoplayer2.upstream.DataSource
import chat.popopx.common.commerce.ComputePointLedger
import chat.popopx.common.media.pipeline.PopopxEncryptedVideoCache
import com.google.android.exoplayer2.upstream.DataSpec
import java.io.IOException

/**
 * ExoPlayer's door to the encrypted shard stream. A page of a channel video is a playlist of
 * `popopx-shard://shard/<videoId>/<shardIndex>` items; each item, on `open`, fetches the ciphertext,
 * runs the common verification/decryption pipeline against the catalog this device already pinned, and
 * serves the PLAINTEXT from memory.
 *
 * Everything network- and crypto-shaped happens inside [open], which ExoPlayer calls on its loader thread —
 * never the main thread. A refusal is an [IOException] carrying the verdict's name, which surfaces through
 * the player's error listener; the feed then shows one video's failure, not a silent black page.
 */
class PopopxShardDataSource : BaseDataSource(/* isNetwork = */ true) {
  companion object {
    const val SCHEME = "popopx-shard"

    fun uriFor(videoId: String, shardIndex: Int): Uri =
      Uri.Builder()
        .scheme(SCHEME)
        .authority("shard")
        .appendPath(videoId)
        .appendPath(shardIndex.toString())
        .build()
  }

  private var uri: Uri? = null
  private var plaintext: ByteArray? = null
  private var readPosition = 0

  override fun open(dataSpec: DataSpec): Long {
    transferInitializing(dataSpec)
    uri = dataSpec.uri
    if (dataSpec.uri.scheme != SCHEME) throw IOException("not a shard uri: ${dataSpec.uri}")
    val segments = dataSpec.uri.pathSegments
    val videoId = segments.getOrNull(0) ?: throw IOException("shard uri without a video id")
    val index = segments.getOrNull(1)?.toIntOrNull() ?: throw IOException("shard uri without an index")
    val video = PopopxChannelsCatalog.video(videoId) ?: throw IOException("video not in the verified catalog")
    val shard = video.shards.getOrNull(index) ?: throw IOException("shard index out of range")
    val key = PopopxChannelsCatalog.signerKey(videoId) ?: throw IOException("no channel signer key")
    val contentKey = PopopxChannelVideoAccess.resolveContentKey(video, ComputePointLedger.shared)
      ?: throw IOException("shard refused: ${PopopxShardRefusal.KEY}")
    val cache = PopopxEncryptedVideoCache.shared()
    when (
      val verdict = PopopxShardPipeline.fetchAndOpen(
        video,
        shard,
        key,
        contentKeyOverride = contentKey,
        cache = cache,
      )
    ) {
      is PopopxShardVerdict.Refused -> throw IOException("shard refused: ${verdict.reason}")
      is PopopxShardVerdict.Opened -> {
        if (dataSpec.position > verdict.plaintext.size) throw IOException("shard position out of range")
        plaintext = verdict.plaintext
        readPosition = dataSpec.position.toInt()
      }
    }
    transferStarted(dataSpec)
    return (plaintext!!.size - readPosition).toLong()
  }

  override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
    val bytes = plaintext ?: throw IOException("read before open")
    if (readPosition >= bytes.size) return C.RESULT_END_OF_INPUT
    val count = minOf(length, bytes.size - readPosition)
    System.arraycopy(bytes, readPosition, buffer, offset, count)
    readPosition += count
    bytesTransferred(count)
    return count
  }

  override fun getUri(): Uri? = uri

  override fun close() {
    transferEnded()
    uri = null
    plaintext = null
    readPosition = 0
  }
}

class PopopxChannelsDataSourceFactory : DataSource.Factory {
  override fun createDataSource(): DataSource = PopopxShardDataSource()
}
