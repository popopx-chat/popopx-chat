package chat.popopx.common.channels

import chat.popopx.common.crypto.AEAD_NONCE_BYTES
import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.ed25519Verify
import chat.popopx.common.crypto.sha256Hex
import kotlinx.datetime.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Decoder for `popopx.channels.v1` — the signed video catalog a bonded Mac Node delivers as the
 * `channels.json` artifact of one result message. This side is the FIRST implementation of the wire
 * (there is no iOS producer to copy, by the ruling that Android drafts the protocol), so the shape below
 * is the specification: iOS and the Mac Node align to it later.
 *
 * Provenance of the patterns (all copied from the Discover feed, which iOS and this repo already share):
 * canonical bodies are rebuilt from DECODED values with Foundation's
 * `[.sortedKeys, .withoutEscapingSlashes]` semantics ([PopopxNodeFeedWire]), Ed25519 keys and signatures
 * travel as unpadded base64url of the raw 32/64 bytes, and `sha256` fields are lowercase hex.
 *
 * One deliberate difference from the feed: `index`, `bytes` and `durationSeconds` are JSON *numbers*, not
 * strings. The canonical form writes them as their plain decimal text (no exponent, no sign, no leading
 * zero), which is what Foundation emits for non-negative integers.
 *
 * Signature layout, three tiers, all under the node's one Ed25519 key:
 *   1. each shard descriptor signs its own five-key body (`bytes, index, iv, sha256, url`), so the IV and
 *      the fetch URL are bound before a byte is downloaded;
 *   2. each video signs a seven-key body that carries the full six-key shard descriptors — the video
 *      signature is what makes the shard LIST (order, count, indices) authentic;
 *   3. the envelope signs its five-key body with every video present as its full nine-key object.
 *
 * The shard `sha256` is the digest of the CIPHERTEXT bytes, checked by the pipeline right before
 * decryption; the descriptor itself is bound by its Ed25519 signature, not by that digest. `iv` is the
 * unpadded base64url of the 12-byte AES-GCM nonce for that shard. `contentKey` is the unpadded base64url
 * of the 32-byte AES-GCM key; an EMPTY string means a paid video this device has not unlocked — the
 * decoder keeps it (the feed shows it as locked), and `PopopxShardPipeline` refuses to open anything
 * without a key. Entitlement delivery for paid channels is out of this round's scope.
 */

/** One encrypted shard. [bytes] is the ciphertext length (tag included) the fetch must produce exactly. */
data class PopopxChannelShard(
  val index: Int,
  val url: String,
  val bytes: Long,
  /** Unpadded base64url of the 12-byte AES-GCM nonce. */
  val iv: String,
  /** Lowercase hex of the ciphertext. */
  val sha256: String,
  /** Unpadded base64url Ed25519 signature over the five-key shard body. */
  val signature: String,
) {
  internal fun stringField(key: String): String? = when (key) {
    "iv" -> iv
    "sha256" -> sha256
    "signature" -> signature
    "url" -> url
    else -> null
  }
}

/** One video of the aggregate feed. [contentKey] empty = locked (paid, phase two). */
data class PopopxChannelVideo(
  val id: String,
  val title: String,
  val creator: String,
  val timestamp: String,
  val durationSeconds: Int,
  val contentKey: String,
  val shards: List<PopopxChannelShard>,
  /** Lowercase hex of this video's own seven-key canonical body. */
  val sha256: String,
  /** Unpadded base64url Ed25519 signature over that same body. */
  val signature: String,
  /** Publisher loop policy; true means the channel player repeats by default. */
  val isLooping: Boolean = true,
  /** Compute points required before encrypted playback; 0 is free. */
  val requiredPoints: Int = 0,
  /** "public" or "paid" content access policy. */
  val accessPolicy: String = if (requiredPoints > 0) "paid" else "public",
) {
  val locked: Boolean get() = contentKey.isEmpty()

  val isPaid: Boolean get() = requiredPoints > 0 || accessPolicy == PopopxChannelVideoAccess.ACCESS_PAID

  internal fun stringField(key: String): String? = when (key) {
    "contentKey" -> contentKey
    "creator" -> creator
    "id" -> id
    "sha256" -> sha256
    "signature" -> signature
    "timestamp" -> timestamp
    "title" -> title
    else -> null
  }
}

/** The signed envelope. `publicKey` is self-declared; pinning it is the engine's decision. */
data class PopopxChannelsFeed(
  val schema: String,
  val generatedAt: String,
  val nodeId: String,
  val publicKey: String,
  val videos: List<PopopxChannelVideo>,
  val signature: String,
) {
  val generatedAtMs: Long? get() = PopopxChannelsWire.instantMillis(generatedAt)

  internal fun stringField(key: String): String? = when (key) {
    "generatedAt" -> generatedAt
    "nodeId" -> nodeId
    "publicKey" -> publicKey
    "schema" -> schema
    else -> null
  }
}

/** What this device keeps between launches — the verified videos plus the key that signed them. */
data class PopopxChannelsSnapshot(
  val videos: List<PopopxChannelVideo>,
  val generatedAt: String,
  val nodeId: String,
  val publicKey: String,
  /** Milliseconds since 1970 of the last envelope whose key was NOT the pinned one (see the feed twin). */
  val keyChangedAtMs: Long? = null,
) {
  val generatedAtMs: Long? get() = PopopxChannelsWire.instantMillis(generatedAt)

  companion object {
    fun of(feed: PopopxChannelsFeed): PopopxChannelsSnapshot =
      PopopxChannelsSnapshot(feed.videos, feed.generatedAt, feed.nodeId, feed.publicKey)

    fun fromJson(json: JsonElement?): PopopxChannelsSnapshot? {
      val obj = json as? JsonObject ?: return null
      val generatedAt = obj.strictText("generatedAt") ?: return null
      val nodeId = obj.strictText("nodeId") ?: return null
      val publicKey = obj.strictText("publicKey") ?: return null
      val array = obj["videos"] as? JsonArray ?: return null
      val videos = ArrayList<PopopxChannelVideo>(array.size)
      for (element in array) {
        videos.add(PopopxChannelsWire.decodeVideo(element as? JsonObject ?: return null) ?: return null)
      }
      val keyChangedAtMs = obj["keyChangedAtMs"]?.let { (it as? JsonPrimitive)?.let { p -> if (p.isString) null else p.content.toLongOrNull() } }
      return PopopxChannelsSnapshot(videos, generatedAt, nodeId, publicKey, keyChangedAtMs)
    }

    fun toJson(snapshot: PopopxChannelsSnapshot): JsonObject {
      val members = LinkedHashMap<String, JsonElement>()
      members["generatedAt"] = JsonPrimitive(snapshot.generatedAt)
      members["nodeId"] = JsonPrimitive(snapshot.nodeId)
      members["publicKey"] = JsonPrimitive(snapshot.publicKey)
      snapshot.keyChangedAtMs?.let { members["keyChangedAtMs"] = JsonPrimitive(it) }
      members["videos"] = JsonArray(snapshot.videos.map { PopopxChannelsWire.encodeVideo(it) })
      return JsonObject(members)
    }
  }
}

/** Every reason this layer can refuse, mirroring [chat.popopx.common.discover.PopopxNodeFeedRefusal]. */
enum class PopopxChannelsRefusal {
  MALFORMED_JSON,
  SCHEMA,
  EMPTY_KEY,
  EMPTY_SIG,
  /** A video or shard is not the shape the producer always writes (missing field, wrong type, bad IV). */
  VIDEO_SHAPE,
  /** `sha256Hex(canonical video body)` is not the digest on the video. */
  VIDEO_DIGEST,
  /** A shard descriptor signature does not verify under the envelope key. */
  SHARD_SIGNATURE,
  /** A video signature does not verify under the envelope key. */
  VIDEO_SIGNATURE,
  ENVELOPE_SIGNATURE,
  KEY_MISMATCH,
  STALE,
}

sealed class PopopxChannelsVerdict {
  data class Accepted(val feed: PopopxChannelsFeed) : PopopxChannelsVerdict()
  data class Refused(val reason: PopopxChannelsRefusal) : PopopxChannelsVerdict()
}

sealed class PopopxChannelsApply {
  data class Stored(val snapshot: PopopxChannelsSnapshot) : PopopxChannelsApply()
  data class Refused(val reason: PopopxChannelsRefusal, val state: PopopxChannelsSnapshot?) : PopopxChannelsApply()
}

object PopopxChannelsWire {
  const val SCHEMA_IDENTIFIER = "popopx.channels.v1"

  /** The aggregate feed above this many videos is not a catalog the producer can make. */
  const val MAXIMUM_VIDEOS = 30

  /** Per video. A ten-minute shard-per-half-minute video is ~20; the ceiling is for sanity, not sizing. */
  const val MAXIMUM_SHARDS_PER_VIDEO = 512

  /** One shard's ciphertext above this is refused at parse time, before any fetch can start. */
  const val MAXIMUM_SHARD_BYTES: Long = 67_108_864L

  const val MAXIMUM_FEED_BYTES: Long = 2_097_152L

  const val ARTIFACT_FILE_NAME = "channels.json"

  private const val ED25519_PUBLIC_BYTES = 32
  private const val BASE64URL_ALPHABET =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

  /** `[.sortedKeys]` order, measured the same way the feed's lists were. */
  internal val SHARD_BODY_KEYS = listOf("bytes", "index", "iv", "sha256", "url")
  internal val SHARD_KEYS = listOf("bytes", "index", "iv", "sha256", "signature", "url")
  internal val VIDEO_BODY_KEYS = listOf("contentKey", "creator", "durationSeconds", "id", "shards", "timestamp", "title")
  internal val VIDEO_KEYS = listOf("contentKey", "creator", "durationSeconds", "id", "sha256", "shards", "signature", "timestamp", "title")
  internal val ENVELOPE_BODY_KEYS = listOf("generatedAt", "items", "nodeId", "publicKey", "schema")

  fun isArtifact(fileName: String, byteCount: Long): Boolean =
    fileName == ARTIFACT_FILE_NAME && byteCount > 0L && byteCount <= MAXIMUM_FEED_BYTES

  // MARK: Canonical bodies

  fun canonicalShardBody(shard: PopopxChannelShard): ByteArray =
    toUtf8(renderShard(shard, SHARD_BODY_KEYS))

  fun canonicalVideoBody(video: PopopxChannelVideo): ByteArray =
    toUtf8(renderVideo(video, VIDEO_BODY_KEYS))

  fun canonicalEnvelopeBody(feed: PopopxChannelsFeed): ByteArray {
    val builder = StringBuilder()
    builder.append('{')
    ENVELOPE_BODY_KEYS.forEachIndexed { index, key ->
      if (index > 0) builder.append(',')
      appendQuoted(builder, key)
      builder.append(':')
      if (key == "items") {
        builder.append('[')
        feed.videos.forEachIndexed { videoIndex, video ->
          if (videoIndex > 0) builder.append(',')
          builder.append(renderVideo(video, VIDEO_KEYS))
        }
        builder.append(']')
      } else {
        appendQuoted(builder, feed.stringField(key) ?: "")
      }
    }
    builder.append('}')
    return toUtf8(builder.toString())
  }

  private fun renderVideo(video: PopopxChannelVideo, keys: List<String>): String {
    val builder = StringBuilder()
    builder.append('{')
    keys.forEachIndexed { index, key ->
      if (index > 0) builder.append(',')
      appendQuoted(builder, key)
      builder.append(':')
      when (key) {
        "durationSeconds" -> builder.append(video.durationSeconds.toString())
        "shards" -> {
          builder.append('[')
          video.shards.forEachIndexed { shardIndex, shard ->
            if (shardIndex > 0) builder.append(',')
            builder.append(renderShard(shard, SHARD_KEYS))
          }
          builder.append(']')
        }
        else -> appendQuoted(builder, video.stringField(key) ?: "")
      }
    }
    builder.append('}')
    return builder.toString()
  }

  private fun renderShard(shard: PopopxChannelShard, keys: List<String>): String {
    val builder = StringBuilder()
    builder.append('{')
    keys.forEachIndexed { index, key ->
      if (index > 0) builder.append(',')
      appendQuoted(builder, key)
      builder.append(':')
      when (key) {
        "bytes" -> builder.append(shard.bytes.toString())
        "index" -> builder.append(shard.index.toString())
        else -> appendQuoted(builder, shard.stringField(key) ?: "")
      }
    }
    builder.append('}')
    return builder.toString()
  }

  private fun appendQuoted(builder: StringBuilder, text: String) {
    builder.append('"')
    escapeInto(builder, text)
    builder.append('"')
  }

  private fun toUtf8(text: String): ByteArray = text.encodeToByteArray()

  /** The feed's measured escape table, copied so both decoders cannot drift. */
  private fun escapeInto(builder: StringBuilder, text: String) {
    var index = 0
    while (index < text.length) {
      val character = text[index]
      val pair = character.isHighSurrogate() &&
        index + 1 < text.length &&
        text[index + 1].isLowSurrogate()
      when {
        pair -> {
          builder.append(character).append(text[index + 1])
          index += 1
        }
        character == '"' -> builder.append("\\\"")
        character == '\\' -> builder.append("\\\\")
        character.code == 0x08 -> builder.append("\\b")
        character.code == 0x0C -> builder.append("\\f")
        character.code == 0x09 -> builder.append("\\t")
        character.code == 0x0A -> builder.append("\\n")
        character.code == 0x0D -> builder.append("\\r")
        character.code < 0x20 -> builder.append("\\u00").append(hexDigit(character.code shr 4)).append(hexDigit(character.code and 0x0F))
        else -> builder.append(character)
      }
      index += 1
    }
  }

  private fun hexDigit(nibble: Int): Char =
    if (nibble < 10) ('0' + nibble) else ('a' + (nibble - 10))

  // MARK: Parsing

  fun parse(bytes: ByteArray): PopopxChannelsVerdict {
    if (bytes.size > MAXIMUM_FEED_BYTES) return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.MALFORMED_JSON)
    val obj = popopxChannelsJsonDecode(bytes.decodeToString()) as? JsonObject
      ?: return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.MALFORMED_JSON)

    val schema = obj.strictText("schema") ?: return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.SCHEMA)
    if (schema != SCHEMA_IDENTIFIER) return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.SCHEMA)

    val generatedAt = obj.strictText("generatedAt") ?: return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.MALFORMED_JSON)
    val nodeId = obj.strictText("nodeId") ?: return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.MALFORMED_JSON)
    val publicKey = obj.strictText("publicKey") ?: return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.MALFORMED_JSON)
    if (publicKey.isEmpty() || keyBytes(publicKey) == null) {
      return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.EMPTY_KEY)
    }
    val signature = obj.strictText("signature")
    if (signature.isNullOrEmpty()) return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.EMPTY_SIG)

    val rawVideos = obj["items"] as? JsonArray ?: return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.VIDEO_SHAPE)
    if (rawVideos.isEmpty() || rawVideos.size > MAXIMUM_VIDEOS) {
      return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.VIDEO_SHAPE)
    }
    val videos = ArrayList<PopopxChannelVideo>(rawVideos.size)
    for (element in rawVideos) {
      val video = decodeVideo(element as? JsonObject ?: return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.VIDEO_SHAPE))
        ?: return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.VIDEO_SHAPE)
      videos.add(video)
    }
    return PopopxChannelsVerdict.Accepted(PopopxChannelsFeed(schema, generatedAt, nodeId, publicKey, videos, signature))
  }

  /** Structural decode of one nine-key video object; null on any deviation. Shared with the snapshot reader. */
  internal fun decodeVideo(video: JsonObject): PopopxChannelVideo? {
    val id = video.strictText("id") ?: return null
    val title = video.strictText("title") ?: return null
    val creator = video.strictText("creator") ?: return null
    val timestamp = video.strictText("timestamp") ?: return null
    val durationSeconds = video.strictInt("durationSeconds") ?: return null
    val contentKey = video.strictText("contentKey") ?: return null
    if (id.isEmpty() || durationSeconds < 0) return null
    if (contentKey.isNotEmpty()) {
      if (!isUnpaddedBase64URL(contentKey)) return null
      if (base64UrlDecode(contentKey)?.size != 32) return null
    }
    val sha256 = video.strictText("sha256") ?: return null
    val signature = video.strictText("signature") ?: return null
    if (sha256.length != 64 || signature.isEmpty()) return null
    val isLooping = when (val value = video["isLooping"]) {
      null -> true
      is JsonPrimitive -> if (value.isString) return null else value.content.toBooleanStrictOrNull() ?: return null
      else -> return null
    }
    val requiredPoints = when (val value = video["requiredPoints"]) {
      null -> 0
      is JsonPrimitive -> if (value.isString) return null else value.content.toIntOrNull()?.takeIf { it >= 0 } ?: return null
      else -> return null
    }
    val accessPolicy = when (val value = video["accessPolicy"]) {
      null -> if (requiredPoints > 0) PopopxChannelVideoAccess.ACCESS_PAID else PopopxChannelVideoAccess.ACCESS_PUBLIC
      is JsonPrimitive -> if (!value.isString) return null else value.content.also {
        if (it != PopopxChannelVideoAccess.ACCESS_PUBLIC && it != PopopxChannelVideoAccess.ACCESS_PAID) return null
      }
      else -> return null
    }

    val rawShards = video["shards"] as? JsonArray ?: return null
    if (rawShards.isEmpty() || rawShards.size > MAXIMUM_SHARDS_PER_VIDEO) return null
    val shards = ArrayList<PopopxChannelShard>(rawShards.size)
    for ((position, element) in rawShards.withIndex()) {
      val shard = element as? JsonObject ?: return null
      val index = shard.strictInt("index") ?: return null
      val url = shard.strictText("url") ?: return null
      val bytes = shard.strictLong("bytes") ?: return null
      val iv = shard.strictText("iv") ?: return null
      val shardSha = shard.strictText("sha256") ?: return null
      val shardSig = shard.strictText("signature") ?: return null
      // Shard order is playback order: the producer writes index == position, zero-based, and a list that
      // says otherwise is refused rather than sorted — silently re-ordering would rewrite the signed body.
      if (index != position) return null
      if (url.isEmpty() || bytes <= 0L || bytes > MAXIMUM_SHARD_BYTES) return null
      if (shardSha.length != 64 || shardSig.isEmpty()) return null
      if (!isUnpaddedBase64URL(iv) || base64UrlDecode(iv)?.size != AEAD_NONCE_BYTES) return null
      shards.add(PopopxChannelShard(index, url, bytes, iv, shardSha, shardSig))
    }
    return PopopxChannelVideo(id, title, creator, timestamp, durationSeconds, contentKey, shards, sha256, signature, isLooping, requiredPoints, accessPolicy)
  }

  internal fun encodeVideo(video: PopopxChannelVideo): JsonObject {
    val row = LinkedHashMap<String, JsonElement>()
    row["id"] = JsonPrimitive(video.id)
    row["title"] = JsonPrimitive(video.title)
    row["creator"] = JsonPrimitive(video.creator)
    row["timestamp"] = JsonPrimitive(video.timestamp)
    row["durationSeconds"] = JsonPrimitive(video.durationSeconds)
    row["contentKey"] = JsonPrimitive(video.contentKey)
    row["sha256"] = JsonPrimitive(video.sha256)
    row["signature"] = JsonPrimitive(video.signature)
    row["isLooping"] = JsonPrimitive(video.isLooping)
    row["requiredPoints"] = JsonPrimitive(video.requiredPoints)
    row["accessPolicy"] = JsonPrimitive(
      if (video.accessPolicy.isBlank()) {
        if (video.requiredPoints > 0) PopopxChannelVideoAccess.ACCESS_PAID else PopopxChannelVideoAccess.ACCESS_PUBLIC
      } else video.accessPolicy,
    )
    row["shards"] = JsonArray(video.shards.map { shard ->
      val shardRow = LinkedHashMap<String, JsonElement>()
      shardRow["index"] = JsonPrimitive(shard.index)
      shardRow["url"] = JsonPrimitive(shard.url)
      shardRow["bytes"] = JsonPrimitive(shard.bytes)
      shardRow["iv"] = JsonPrimitive(shard.iv)
      shardRow["sha256"] = JsonPrimitive(shard.sha256)
      shardRow["signature"] = JsonPrimitive(shard.signature)
      JsonObject(shardRow)
    })
    return JsonObject(row)
  }

  // MARK: Verification

  fun verify(
    feed: PopopxChannelsFeed,
    trustedPublicKey: String?,
    newerThanMs: Long?,
  ): PopopxChannelsVerdict {
    if (trustedPublicKey != null && trustedPublicKey != feed.publicKey) {
      return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.KEY_MISMATCH)
    }
    val key = keyBytes(feed.publicKey) ?: return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.EMPTY_KEY)
    for (video in feed.videos) {
      for (shard in video.shards) {
        if (!verifySignature(shard.signature, canonicalShardBody(shard), key)) {
          return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.SHARD_SIGNATURE)
        }
      }
      val body = canonicalVideoBody(video)
      if (sha256Hex(body) != video.sha256.lowercase()) {
        return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.VIDEO_DIGEST)
      }
      if (!verifySignature(video.signature, body, key)) {
        return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.VIDEO_SIGNATURE)
      }
    }
    if (!verifySignature(feed.signature, canonicalEnvelopeBody(feed), key)) {
      return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.ENVELOPE_SIGNATURE)
    }
    val generatedAtMs = feed.generatedAtMs ?: return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.STALE)
    if (newerThanMs != null && generatedAtMs <= newerThanMs) {
      return PopopxChannelsVerdict.Refused(PopopxChannelsRefusal.STALE)
    }
    return PopopxChannelsVerdict.Accepted(feed)
  }

  fun verify(bytes: ByteArray, trustedPublicKey: String?, newerThanMs: Long?): PopopxChannelsVerdict =
    when (val parsed = parse(bytes)) {
      is PopopxChannelsVerdict.Refused -> parsed
      is PopopxChannelsVerdict.Accepted -> verify(parsed.feed, trustedPublicKey, newerThanMs)
    }

  /** TOFU pin + rotation refusal + strict recency; the same store-side chain as the feed's [ingest]. */
  fun ingest(data: ByteArray, current: PopopxChannelsSnapshot?, nowMs: Long): PopopxChannelsApply {
    return when (val verdict = verify(data, current?.publicKey, current?.generatedAtMs)) {
      is PopopxChannelsVerdict.Accepted -> {
        PopopxChannelsApply.Stored(PopopxChannelsSnapshot.of(verdict.feed).copy(keyChangedAtMs = current?.keyChangedAtMs))
      }
      is PopopxChannelsVerdict.Refused -> {
        val state = current
        if (verdict.reason != PopopxChannelsRefusal.KEY_MISMATCH || state == null || state.keyChangedAtMs != null) {
          PopopxChannelsApply.Refused(verdict.reason, state)
        } else {
          PopopxChannelsApply.Refused(verdict.reason, state.copy(keyChangedAtMs = nowMs))
        }
      }
    }
  }

  // MARK: Primitives

  /** The video's AES-GCM key, or null for a locked video / malformed key. */
  fun contentKeyBytes(video: PopopxChannelVideo): ByteArray? {
    if (video.contentKey.isEmpty()) return null
    val raw = base64UrlDecode(video.contentKey) ?: return null
    return if (raw.size == 32) raw else null
  }

  internal fun keyBytes(text: String): ByteArray? {
    if (!isUnpaddedBase64URL(text)) return null
    val raw = base64UrlDecode(text) ?: return null
    return if (raw.size == ED25519_PUBLIC_BYTES) raw else null
  }

  internal fun verifySignature(signature: String, body: ByteArray, key: ByteArray): Boolean {
    if (!isUnpaddedBase64URL(signature)) return false
    val raw = base64UrlDecode(signature) ?: return false
    return ed25519Verify(key, body, raw)
  }

  internal fun isUnpaddedBase64URL(text: String): Boolean =
    text.isNotEmpty() && text.all { BASE64URL_ALPHABET.contains(it) } && text.length % 4 != 1

  internal fun instantMillis(text: String): Long? = try {
    Instant.parse(text).toEpochMilliseconds()
  } catch (_: Exception) {
    null
  }
}

private fun JsonObject.strictText(key: String): String? {
  val primitive = this[key] as? JsonPrimitive ?: return null
  return if (primitive.isString) primitive.content else null
}

private fun JsonObject.strictLong(key: String): Long? {
  val primitive = this[key] as? JsonPrimitive ?: return null
  if (primitive.isString) return null
  return primitive.content.toLongOrNull()
}

private fun JsonObject.strictInt(key: String): Int? {
  val value = strictLong(key) ?: return null
  if (value < Int.MIN_VALUE || value > Int.MAX_VALUE) return null
  return value.toInt()
}

/** `popopxJsonDecode` lives in the discover package as internal; this alias keeps the import list honest. */
private fun popopxChannelsJsonDecode(text: String): JsonElement? =
  chat.popopx.common.discover.popopxJsonDecode(text)
