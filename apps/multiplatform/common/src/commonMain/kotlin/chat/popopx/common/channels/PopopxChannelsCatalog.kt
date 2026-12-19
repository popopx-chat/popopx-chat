package chat.popopx.common.channels

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.crypto.base64UrlDecode

/**
 * What the Channels page draws and what the shard source trusts. One in-memory copy of the snapshot the
 * Discover engine last verified; [PopopxSubscriptionEngine.ingestNodeChannels] and the engine's load path
 * are the only writers, and this object never parses anything itself.
 *
 * Compose state, because the feed must appear the moment a `channels.json` lands while the page is open —
 * a plain field would keep the empty state until the next open.
 */
object PopopxChannelsCatalog {
  var snapshot by mutableStateOf<PopopxChannelsSnapshot?>(null)
    private set

  fun publish(snapshot: PopopxChannelsSnapshot?) {
    this.snapshot = snapshot
  }

  val videos: List<PopopxChannelVideo> get() = snapshot?.videos.orEmpty()

  fun video(id: String): PopopxChannelVideo? = snapshot?.videos?.firstOrNull { it.id == id }

  /** The pinned node key — 32 raw bytes, or null while nothing verified this session. */
  fun nodeKey(): ByteArray? {
    val key = snapshot?.publicKey ?: return null
    val raw = base64UrlDecode(key) ?: return null
    return if (raw.size == 32) raw else null
  }
}
