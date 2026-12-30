package chat.popopx.common.channels

import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.crypto.ed25519Verify
import chat.popopx.common.crypto.sha256Hex
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

@Serializable
data class PopopxChannelPublishCarrier(
  val version: Int = 1,
  val publisherPublicKey: String,
  val publisherId: String,
  val videoId: String,
  val videoPayload: String,
  val createdAtMs: Long = 0L,
  val signature: String = "",
) {
  fun canonical(): ByteArray = buildString {
    append("popopx.channel.phone.v1|")
    append(version).append('|')
    append(publisherPublicKey).append('|')
    append(publisherId).append('|')
    append(videoId).append('|')
    append(videoPayload)
  }.encodeToByteArray()
}

/** Phone-to-phone channel catalog item carried over SMP; all shard locators are XFTP pointers. */
object PopopxChannelPhoneWire {
  const val PREFIX = "PPXCH1:"
  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  fun isCarrier(text: String): Boolean = text.trim().startsWith(PREFIX)

  fun encodeFrame(
    version: Int = 1,
    publisherPrivateKey: ByteArray,
    publisherPublicKey: ByteArray,
    publisherId: String,
    video: PopopxChannelVideo,
    createdAtMs: Long,
  ): String? {
    val videoPayload = base64UrlEncode(PopopxChannelsWire.encodeVideo(video).toString().encodeToByteArray())
    val unsigned = PopopxChannelPublishCarrier(
      version = version,
      publisherPublicKey = base64UrlEncode(publisherPublicKey),
      publisherId = publisherId,
      videoId = video.id,
      videoPayload = videoPayload,
      createdAtMs = createdAtMs,
    )
    val signature = ed25519Sign(publisherPrivateKey, unsigned.canonical()) ?: return null
    val signed = unsigned.copy(signature = base64UrlEncode(signature))
    return PREFIX + base64UrlEncode(json.encodeToString(signed).encodeToByteArray())
  }

  fun decodeCarrier(text: String): Pair<PopopxChannelVideo, PopopxChannelPublishCarrier>? {
    val trimmed = text.trim()
    if (!trimmed.startsWith(PREFIX)) return null
    val raw = base64UrlDecode(trimmed.removePrefix(PREFIX)) ?: return null
    val carrier = runCatching {
      json.decodeFromString(PopopxChannelPublishCarrier.serializer(), raw.decodeToString())
    }.getOrNull() ?: return null
    if (carrier.version != 1 || carrier.videoId.isBlank() || carrier.signature.isBlank()) return null
    val publicKey = base64UrlDecode(carrier.publisherPublicKey) ?: return null
    if (publicKey.size != 32) return null
    val signature = base64UrlDecode(carrier.signature) ?: return null
    if (!ed25519Verify(publicKey, carrier.canonical(), signature)) return null
    val videoRaw = base64UrlDecode(carrier.videoPayload) ?: return null
    val videoObj = runCatching {
      json.parseToJsonElement(videoRaw.decodeToString()) as? JsonObject
    }.getOrNull() ?: return null
    val video = PopopxChannelsWire.decodeVideo(videoObj) ?: return null
    if (video.id != carrier.videoId) return null
    if (!verifyVideo(video, carrier.publisherPublicKey)) return null
    return video to carrier
  }

  fun verifyVideo(video: PopopxChannelVideo, publisherPublicKey: String): Boolean {
    val key = base64UrlDecode(publisherPublicKey) ?: return false
    if (key.size != 32) return false
    if (video.shards.isEmpty() || video.contentKey.isBlank()) return false
    for (shard in video.shards) {
      val sig = base64UrlDecode(shard.signature) ?: return false
      if (!ed25519Verify(key, PopopxChannelsWire.canonicalShardBody(shard), sig)) return false
    }
    val body = PopopxChannelsWire.canonicalVideoBody(video)
    if (sha256Hex(body) != video.sha256.lowercase()) return false
    val sig = base64UrlDecode(video.signature) ?: return false
    return ed25519Verify(key, body, sig)
  }
}
