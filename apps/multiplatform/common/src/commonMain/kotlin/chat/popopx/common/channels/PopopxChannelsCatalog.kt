package chat.popopx.common.channels

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.platform.settings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class PopopxPhoneChannelEntry(
  val video: PopopxChannelVideo,
  val publisherPublicKey: String,
)

/**
 * What the Channels page draws and what the shard source trusts. Node-published videos come from the verified
 * `channels.json` snapshot; phone-published videos arrive over the signed SMP carrier and are kept in a separate
 * list so a later node snapshot can never erase them. The feed is Compose state so both sources appear immediately.
 */
object PopopxChannelsCatalog {
  private const val PHONE_SETTINGS_KEY = "popopx.channels.phone.items.v1"
  private val persistJson = Json { ignoreUnknownKeys = true }

  var snapshot by mutableStateOf<PopopxChannelsSnapshot?>(null)
    private set

  var phoneEntries by mutableStateOf<List<PopopxPhoneChannelEntry>>(emptyList())
    private set

  private var phoneLoaded = false

  fun publish(snapshot: PopopxChannelsSnapshot?) {
    this.snapshot = snapshot
  }

  /** Loads persisted phone-published entries once; safe to call from the discover engine's load path. */
  fun loadPhoneEntriesIfNeeded() {
    if (phoneLoaded) return
    phoneLoaded = true
    val raw = runCatching { settings.getStringOrNull(PHONE_SETTINGS_KEY) }.getOrNull() ?: return
    val obj = runCatching { persistJson.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return
    val array = obj["entries"] as? JsonArray ?: return
    val restored = ArrayList<PopopxPhoneChannelEntry>()
    for (element in array) {
      val row = element as? JsonObject ?: continue
      val key = (row["publisherPublicKey"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
      val videoObj = row["video"] as? JsonObject ?: continue
      val video = PopopxChannelsWire.decodeVideo(videoObj) ?: continue
      if (PopopxChannelPhoneWire.verifyVideo(video, key)) {
        restored.add(PopopxPhoneChannelEntry(video, key))
      }
    }
    if (restored.isNotEmpty() && phoneEntries.isEmpty()) {
      phoneEntries = restored.distinctBy { it.video.id }
    }
  }

  fun addPhoneVideo(video: PopopxChannelVideo, publisherPublicKey: String): Boolean {
    loadPhoneEntriesIfNeeded()
    if (!PopopxChannelPhoneWire.verifyVideo(video, publisherPublicKey)) return false
    val entry = PopopxPhoneChannelEntry(video, publisherPublicKey)
    val next = (listOf(entry) + phoneEntries.filterNot { it.video.id == video.id }).take(MaxPhoneVideos)
    phoneEntries = next
    persistPhoneEntries(next)
    return true
  }

  private fun persistPhoneEntries(entries: List<PopopxPhoneChannelEntry>) {
    runCatching {
      val rows = JsonArray(entries.map { entry ->
        JsonObject(
          linkedMapOf(
            "publisherPublicKey" to JsonPrimitive(entry.publisherPublicKey),
            "video" to PopopxChannelsWire.encodeVideo(entry.video),
          ),
        )
      })
      settings.putString(PHONE_SETTINGS_KEY, JsonObject(mapOf("entries" to rows)).toString())
    }
  }

  val videos: List<PopopxChannelVideo>
    get() = (phoneEntries.map { it.video } + snapshot?.videos.orEmpty()).distinctBy { it.id }

  fun video(id: String): PopopxChannelVideo? = videos.firstOrNull { it.id == id }

  fun phoneEntry(videoId: String): PopopxPhoneChannelEntry? = phoneEntries.firstOrNull { it.video.id == videoId }

  /** The pinned node key — 32 raw bytes, or null while nothing verified this session. */
  fun nodeKey(): ByteArray? {
    val key = snapshot?.publicKey ?: return null
    val raw = base64UrlDecode(key) ?: return null
    return if (raw.size == 32) raw else null
  }

  /** Per-video signer: the phone publisher key when this video arrived over SMP, else the pinned node key. */
  fun signerKey(videoId: String): ByteArray? {
    phoneEntry(videoId)?.let { entry ->
      val raw = base64UrlDecode(entry.publisherPublicKey)
      if (raw != null && raw.size == 32) return raw
    }
    return nodeKey()
  }

  fun clearPhoneEntriesForTest() {
    phoneLoaded = true
    phoneEntries = emptyList()
    runCatching { settings.remove(PHONE_SETTINGS_KEY) }
  }

  private const val MaxPhoneVideos = 30
}
