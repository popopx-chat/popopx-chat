package chat.popopx.common.transport

import chat.popopx.common.channels.PopopxChannelPhoneWire
import chat.popopx.common.channels.PopopxChannelShard
import chat.popopx.common.channels.PopopxChannelVideo
import chat.popopx.common.channels.PopopxChannelVideoAccess
import chat.popopx.common.channels.PopopxChannelsCatalog
import chat.popopx.common.channels.PopopxChannelsWire
import chat.popopx.common.crypto.aesGcmSeal
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519KeyPair
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.crypto.sha256Hex
import chat.popopx.common.model.AChatItem
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.CryptoFile
import chat.popopx.common.model.MsgContent
import chat.popopx.common.model.readCryptoFile
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.getAppFilePath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Phone channel-video publisher: encrypts the prepared (hardware-transcoded, metadata-scrubbed) clip into XFTP shards,
 * signs the catalog item with a per-publish Ed25519 key, stores it in the local catalog and pushes it over SMP.
 */
object PopopxChannelPhonePublisher {
  private const val TAG = "POPOPX_LIVE"
  private const val SHARD_BYTES = 512 * 1024

  suspend fun publishChannelVideo(
    chat: Chat,
    file: CryptoFile,
    mc: MsgContent.MCVideo,
  ): AChatItem? = withContext(Dispatchers.IO) {
    val bytes = readFileBytes(file)
    if (bytes == null || bytes.isEmpty()) {
      Log.w(TAG, "phone_channel_publish_failed reason=empty_file")
      return@withContext null
    }
    try {
      val now = System.currentTimeMillis()
      val contentKey = randomBytes(32)
      val (privateKey, publicKey) = ed25519KeyPair()
      val publisherPublicKey = base64UrlEncode(publicKey)
      val user = ChatModel.currentUser.value
      val publisherId = "user.${user?.userId ?: 0L}"
      val creator = user?.profile?.displayName?.takeIf { it.isNotBlank() } ?: "Phone"
      val videoId = "phone_${now}_${sha256Hex((publisherId + bytes.size + now).encodeToByteArray()).take(10)}"
      val shards = ArrayList<PopopxChannelShard>()
      var offset = 0
      var index = 0
      while (offset < bytes.size) {
        val end = minOf(bytes.size, offset + SHARD_BYTES)
        val plaintext = bytes.copyOfRange(offset, end)
        val nonce = randomBytes(12)
        val ciphertext = aesGcmSeal(contentKey, nonce, plaintext, ByteArray(0))
          ?: return@withContext null
        val (locator, error) = PopopxXftpTransferRuntime.uploadBytes(ciphertext, "ch_${index}")
        if (locator == null) {
          Log.w(TAG, "phone_channel_publish_failed reason=shard_upload index=$index error=${error?.take(60) ?: "none"}")
          return@withContext null
        }
        val unsignedShard = PopopxChannelShard(
          index = index,
          url = locator,
          bytes = ciphertext.size.toLong(),
          iv = base64UrlEncode(nonce),
          sha256 = sha256Hex(ciphertext),
          signature = "",
        )
        val shardSig = ed25519Sign(privateKey, PopopxChannelsWire.canonicalShardBody(unsignedShard))
          ?: return@withContext null
        shards.add(unsignedShard.copy(signature = base64UrlEncode(shardSig)))
        offset = end
        index += 1
      }
      val requiredPoints = mc.requiredPoints.coerceAtLeast(0)
      val accessPolicy = when {
        requiredPoints > 0 -> PopopxChannelVideoAccess.ACCESS_PAID
        mc.accessPolicy == PopopxChannelVideoAccess.ACCESS_PAID -> PopopxChannelVideoAccess.ACCESS_PAID
        else -> PopopxChannelVideoAccess.ACCESS_PUBLIC
      }
      val title = mc.text.trim().take(80).ifEmpty { "Channel video" }
      val unsignedVideo = PopopxChannelVideo(
        id = videoId,
        title = title,
        creator = creator,
        timestamp = kotlinx.datetime.Instant.fromEpochMilliseconds(now).toString(),
        durationSeconds = mc.duration.coerceAtLeast(0),
        contentKey = base64UrlEncode(contentKey),
        shards = shards,
        sha256 = "",
        signature = "",
        isLooping = mc.isLooping,
        requiredPoints = requiredPoints,
        accessPolicy = accessPolicy,
      )
      val videoBody = PopopxChannelsWire.canonicalVideoBody(unsignedVideo)
      val video = unsignedVideo.copy(
        sha256 = sha256Hex(videoBody),
        signature = base64UrlEncode(ed25519Sign(privateKey, videoBody) ?: return@withContext null),
      )
      val carrier = PopopxChannelPhoneWire.encodeFrame(
        publisherPrivateKey = privateKey,
        publisherPublicKey = publicKey,
        publisherId = publisherId,
        video = video,
        createdAtMs = now,
      ) ?: return@withContext null
      val added = PopopxChannelsCatalog.addPhoneVideo(video, publisherPublicKey)
      if (!added) {
        Log.w(TAG, "phone_channel_publish_failed reason=catalog_refused video=$videoId")
        return@withContext null
      }
      val sent = PopopxLivePlatformTransport.sendChannelCarrier(carrier, chat)
      Log.i(
        TAG,
        "phone_channel_published video=$videoId shards=${shards.size} paid=${if (video.isPaid) 1 else 0} " +
          "points=$requiredPoints loop=${if (video.isLooping) 1 else 0} pushed=${if (sent != null) 1 else 0}",
      )
      sent
    } catch (e: Throwable) {
      Log.w(TAG, "phone_channel_publish_error reason=${e::class.simpleName}")
      null
    }
  }

  private fun readFileBytes(file: CryptoFile): ByteArray? {
    val path = if (file.isAbsolutePath) file.filePath else getAppFilePath(file.filePath)
    return runCatching {
      val args = file.cryptoArgs
      if (args != null) readCryptoFile(path, args) else File(path).readBytes()
    }.getOrNull()
  }
}
