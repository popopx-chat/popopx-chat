package chat.popopx.common.profile

import chat.popopx.common.commerce.PopopxCommerceLimits
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.secure.base64UrlStrictDecode
import chat.popopx.common.secure.popopxSecureDuration
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The data shape of an encrypted personal profile and the codec for its two lines on the wire, ported from
 * `apps/ios/Shared/Features/PersonalProfile/PersonalProfileModel.swift`. That file is the only contract of the
 * feature on iOS and this one keeps the same bytes:
 *
 * ```text
 * 👤 [Encrypted profile] Zhang San (Burn after reading)
 * popopx://profile?mode=ephemeral&ttl=300&delivery=full&credits=20&data=<base64url(JSON)>
 * ```
 *
 * The JSON inside `data=` is Swift's synthesized Codable shape, proven against JSONEncoder rather than assumed:
 * a block is `{"text":{"_0":"…"}}` / `{"image":{"_0":{…}}}` / `{"video":{"_0":{…}}}` (enums with associated
 * values, SE-0295), optionals disappear when nil, and the body's `deliveryMode` uses the archive spellings
 * `fullMedia`/`meshTextOnly` while the envelope's `delivery=` uses the wire spellings `full`/`mesh`.
 *
 * Two directions, strict to different degrees, exactly as on iOS: `make` throws typed [PopopxProfileError]s
 * (this end assembled the manifest), while [PopopxProfilePayload.parse] never throws — anything unqualified
 * returns nil and the caller treats the message as plain text. The host accepts only `profile`, so a profile
 * line can never be misread as an invite link.
 */

// MARK: - limits

object PopopxProfileLimits {
  const val VERSION = "popopx_profile_v1"
  const val SCHEME = "popopx"
  const val HOST = "profile"

  /** The maker's three TTL choices; range validation uses [MINIMUM_TTL_SECONDS]/[MAXIMUM_TTL_SECONDS]. */
  val TTL_OPTIONS = listOf(60, 300, 3_600)

  const val MINIMUM_TTL_SECONDS = 1
  const val MAXIMUM_TTL_SECONDS = 3_600

  /** Byte budget of the manifest JSON (Mesh's fragmentation budget is counted in KB). */
  const val MAXIMUM_JSON_BYTES = 6_144

  /** Block cap, so a peer cannot feed the recipient 10⁵ blocks to parse. */
  const val MAXIMUM_BLOCKS = 24

  /** Title cap in grapheme clusters, matching Swift `String.count` (see [popopxProfileGraphemeCount]). */
  const val MAXIMUM_TITLE_CHARACTERS = 40

  /** Digit ceilings: four digits cover 3600, six mirror the commerce threshold field. */
  const val MAXIMUM_TTL_DIGITS = 4
  const val MAXIMUM_THRESHOLD_DIGITS = PopopxCommerceLimits.MAXIMUM_THRESHOLD_DIGITS

  /** `((bytes + 2) / 3) * 4` — the standard base64 length bound, checked before any decode. */
  const val MAXIMUM_ENCODED_JSON_CHARACTERS = ((MAXIMUM_JSON_BYTES + 2) / 3) * 4

  /** 2 MiB per compressed image; library originals are routinely above 8 MB. */
  const val MAXIMUM_IMAGE_BYTES = 2 * 1024 * 1024

  /** 15 MiB per exported video; Mesh carries text only, so this ceiling constrains the XFTP hop. */
  const val MAXIMUM_VIDEO_BYTES = 15 * 1024 * 1024

  /** Video duration ceiling: truncate rather than reject. */
  const val MAXIMUM_VIDEO_SECONDS = 30
}

// MARK: - send mode / delivery

enum class PopopxProfileSendMode(val wireValue: String) {
  EPHEMERAL("ephemeral"),
  STANDARD("standard");

  companion object {
    fun fromWire(raw: String): PopopxProfileSendMode? = entries.firstOrNull { it.wireValue == raw }
  }
}

/**
 * Public-network SMP (with images, text and video) or Bluetooth Mesh (text only), orthogonal to the send mode.
 * `wireValue` is the envelope spelling (`delivery=`); the JSON body carries the archive spelling instead.
 */
enum class PopopxProfileDelivery(val wireValue: String, val jsonValue: String) {
  FULL_MEDIA("full", "fullMedia"),
  MESH_TEXT_ONLY("mesh", "meshTextOnly");

  companion object {
    fun fromWire(raw: String): PopopxProfileDelivery? = entries.firstOrNull { it.wireValue == raw }
    fun fromJson(raw: String): PopopxProfileDelivery? = entries.firstOrNull { it.jsonValue == raw }
  }
}

enum class PopopxProfileMediaKind(val jsonValue: String, val fileExtension: String) {
  IMAGE("image", "jpg"),
  VIDEO("video", "mp4");

  companion object {
    fun fromJson(raw: String): PopopxProfileMediaKind? = entries.firstOrNull { it.jsonValue == raw }
  }
}

// MARK: - manifest

/** The description of one media block, without bytes: originals live in the store, only this travels. */
data class PopopxProfileMedia(
  val mediaId: String,
  val kind: PopopxProfileMediaKind,
  val bytes: Int,
  val durationSeconds: Int? = null,
  val caption: String? = null,
)

sealed class PopopxProfileBlock {
  data class Text(val text: String) : PopopxProfileBlock()
  data class Image(val media: PopopxProfileMedia) : PopopxProfileBlock()
  data class Video(val media: PopopxProfileMedia) : PopopxProfileBlock()
}

/** The media of an image/video block; text blocks have none. */
val PopopxProfileBlock.mediaItem: PopopxProfileMedia?
  get() = when (this) {
    is PopopxProfileBlock.Text -> null
    is PopopxProfileBlock.Image -> media
    is PopopxProfileBlock.Video -> media
  }

/** One media block counts as one for `omittedMediaCount`. */
val PopopxProfileBlock.mediaCount: Int
  get() = if (this is PopopxProfileBlock.Text) 0 else 1

/** Everything one profile contains; the Codable shape is both the JSON inside `data=` and `manifest.json`. */
data class PopopxProfileManifest(
  val profileVersion: String,
  val profileId: String,
  val title: String,
  val subtitle: String?,
  val sendMode: PopopxProfileSendMode,
  val ttlSeconds: Int,
  val deliveryMode: PopopxProfileDelivery,
  val omittedMediaCount: Int,
  val enableAntiSpyCamera: Boolean,
  val unlockCredits: Int? = null,
  val updatedAt: Double,
  val blocks: List<PopopxProfileBlock>,
) {
  val mediaCount: Int
    get() = blocks.sumOf { it.mediaCount }

  /**
   * The Mesh projection: drop media blocks, record the count, switch delivery. Idempotent — a manifest already
   * downgraded must not recompute (its `mediaCount` is 0 by then, which would wipe the real omitted count).
   */
  fun textOnly(): PopopxProfileManifest = copy(
    blocks = blocks.filterIsInstance<PopopxProfileBlock.Text>(),
    deliveryMode = PopopxProfileDelivery.MESH_TEXT_ONLY,
    omittedMediaCount = if (deliveryMode == PopopxProfileDelivery.MESH_TEXT_ONLY) omittedMediaCount else mediaCount,
  )

  /**
   * Back to the invariants. `.STANDARD` wipes only the TTL and keeps `omittedMediaCount`: a permanent card over
   * Mesh still dropped its media. The cross-mode invariant is `fullMedia => omitted == 0`.
   */
  fun normalized(): PopopxProfileManifest {
    val ttl = when (sendMode) {
      PopopxProfileSendMode.STANDARD -> 0
      PopopxProfileSendMode.EPHEMERAL ->
        ttlSeconds.coerceIn(PopopxProfileLimits.MINIMUM_TTL_SECONDS, PopopxProfileLimits.MAXIMUM_TTL_SECONDS)
    }
    return when (deliveryMode) {
      PopopxProfileDelivery.FULL_MEDIA -> copy(ttlSeconds = ttl, omittedMediaCount = 0)
      PopopxProfileDelivery.MESH_TEXT_ONLY -> copy(
        ttlSeconds = ttl,
        blocks = blocks.filterIsInstance<PopopxProfileBlock.Text>(),
        omittedMediaCount = omittedMediaCount.coerceIn(0, PopopxProfileLimits.MAXIMUM_BLOCKS),
      )
    }
  }

  companion object {
    /** The maker's starting point; `.STANDARD` so a skeleton cannot silently acquire a destruction timer. */
    fun blank(profileId: String, nowMs: Long): PopopxProfileManifest = PopopxProfileManifest(
      profileVersion = PopopxProfileLimits.VERSION,
      profileId = profileId,
      title = "",
      subtitle = null,
      sendMode = PopopxProfileSendMode.STANDARD,
      ttlSeconds = 0,
      deliveryMode = PopopxProfileDelivery.FULL_MEDIA,
      omittedMediaCount = 0,
      enableAntiSpyCamera = false,
      updatedAt = nowMs / 1_000.0,
      blocks = emptyList(),
    )
  }
}

// MARK: - errors

sealed class PopopxProfileError {
  data class UnknownVersion(val version: String) : PopopxProfileError()
  data class InvalidMode(val mode: String) : PopopxProfileError()
  data class InvalidDelivery(val delivery: String) : PopopxProfileError()
  data class InvalidTTL(val ttl: Int) : PopopxProfileError()
  object DamagedBase64 : PopopxProfileError()
  object DamagedJSON : PopopxProfileError()
  data class OversizedJSON(val bytes: Int) : PopopxProfileError()
  data class OversizedTitle(val characters: Int) : PopopxProfileError()
  data class TooManyBlocks(val count: Int) : PopopxProfileError()

  /** The user-facing line: says what is wrong and promises no remedial action. */
  fun reasonText(): String = when (this) {
    is UnknownVersion -> String.format(generalGetString(MR.strings.profile_error_unknown_version), version)
    is InvalidMode -> String.format(generalGetString(MR.strings.profile_error_invalid_mode), mode)
    is InvalidDelivery -> String.format(generalGetString(MR.strings.profile_error_invalid_delivery), delivery)
    is InvalidTTL -> String.format(generalGetString(MR.strings.profile_error_invalid_ttl), ttl)
    DamagedBase64 -> generalGetString(MR.strings.profile_error_damaged_base64)
    DamagedJSON -> generalGetString(MR.strings.profile_error_damaged_json)
    is OversizedJSON -> String.format(
      generalGetString(MR.strings.profile_error_oversized_json), bytes, PopopxProfileLimits.MAXIMUM_JSON_BYTES,
    )
    is OversizedTitle -> String.format(
      generalGetString(MR.strings.profile_error_oversized_title), characters, PopopxProfileLimits.MAXIMUM_TITLE_CHARACTERS,
    )
    is TooManyBlocks -> String.format(
      generalGetString(MR.strings.profile_error_too_many_blocks), count, PopopxProfileLimits.MAXIMUM_BLOCKS,
    )
  }
}

class PopopxProfileException(val error: PopopxProfileError) : Exception(error.toString())

// MARK: - JSON

internal val popopxProfileJson = Json { ignoreUnknownKeys = true }

/** Strict UTF-8; a manifest that is not readable UTF-8 is refused whole, as Foundation's decoder does. */
private fun popopxProfileStrictUtf8(bytes: ByteArray): String? = try {
  Charsets.UTF_8.newDecoder()
    .onMalformedInput(CodingErrorAction.REPORT)
    .onUnmappableCharacter(CodingErrorAction.REPORT)
    .decode(ByteBuffer.wrap(bytes))
    .toString()
} catch (e: CharacterCodingException) {
  null
}

/**
 * Encodes in Swift's sorted-key order so the same content yields the same bytes on both ends (logs and fixtures
 * compare strings directly). `/` is not escaped here where JSONEncoder writes `\/` — both forms decode the same.
 */
internal fun popopxProfileEncodeJson(manifest: PopopxProfileManifest): ByteArray {
  val root = buildJsonObject {
    putJsonArray("blocks") {
      for (block in manifest.blocks) add(popopxProfileEncodeBlock(block))
    }
    put("deliveryMode", manifest.deliveryMode.jsonValue)
    put("enableAntiSpyCamera", manifest.enableAntiSpyCamera)
    put("omittedMediaCount", manifest.omittedMediaCount)
    put("profileId", manifest.profileId)
    put("profileVersion", manifest.profileVersion)
    put("sendMode", manifest.sendMode.wireValue)
    manifest.subtitle?.let { put("subtitle", it) }
    put("title", manifest.title)
    put("ttlSeconds", manifest.ttlSeconds)
    manifest.unlockCredits?.let { put("unlockCredits", it) }
    put("updatedAt", JsonPrimitive(manifest.updatedAt))
  }
  return root.toString().encodeToByteArray()
}

private fun popopxProfileEncodeBlock(block: PopopxProfileBlock): JsonObject = buildJsonObject {
  when (block) {
    is PopopxProfileBlock.Text -> putJsonObject("text") { put("_0", block.text) }
    is PopopxProfileBlock.Image -> putJsonObject("image") { put("_0", popopxProfileEncodeMedia(block.media)) }
    is PopopxProfileBlock.Video -> putJsonObject("video") { put("_0", popopxProfileEncodeMedia(block.media)) }
  }
}

private fun popopxProfileEncodeMedia(media: PopopxProfileMedia): JsonObject = buildJsonObject {
  put("bytes", media.bytes)
  media.caption?.let { put("caption", it) }
  media.durationSeconds?.let { put("durationSeconds", it) }
  put("kind", media.kind.jsonValue)
  put("mediaId", media.mediaId)
}

/** Encode inside the byte budget; the throwing form used by `make` and the local archive. */
internal fun popopxProfileEncodedJsonOrThrow(manifest: PopopxProfileManifest): ByteArray {
  val bytes = try {
    popopxProfileEncodeJson(manifest)
  } catch (e: Exception) {
    throw PopopxProfileException(PopopxProfileError.DamagedJSON)
  }
  if (bytes.size > PopopxProfileLimits.MAXIMUM_JSON_BYTES) {
    throw PopopxProfileException(PopopxProfileError.OversizedJSON(bytes.size))
  }
  return bytes
}

private fun JsonObject.popopxProfileRequiredString(key: String): String? {
  val element = this[key] ?: return null
  val primitive = element as? JsonPrimitive ?: return null
  if (!primitive.isString) return null
  return primitive.content
}

/** An integer literal; `300.0`/`3e2` are refused, which only hand-crafted payloads could carry. */
private fun JsonObject.popopxProfileRequiredInt(key: String): Int? {
  val primitive = this[key] as? JsonPrimitive ?: return null
  if (primitive.isString) return null
  return primitive.intOrNull
}

private fun JsonObject.popopxProfileRequiredBoolean(key: String): Boolean? {
  val primitive = this[key] as? JsonPrimitive ?: return null
  if (primitive.isString) return null
  return primitive.booleanOrNull
}

private fun JsonObject.popopxProfileRequiredDouble(key: String): Double? {
  val primitive = this[key] as? JsonPrimitive ?: return null
  if (primitive.isString) return null
  return primitive.doubleOrNull
}

/** absent or null → null; a string → its value; anything else kills the whole decode (Swift `decodeIfPresent`). */
private fun JsonObject.popopxProfileOptionalString(key: String): String? {
  val element = this[key] ?: return null
  if (element is JsonNull) return null
  val primitive = element as? JsonPrimitive ?: throw IllegalArgumentException(key)
  if (!primitive.isString) throw IllegalArgumentException(key)
  return primitive.content
}

private fun JsonObject.popopxProfileOptionalInt(key: String): Int? {
  val element = this[key] ?: return null
  if (element is JsonNull) return null
  val primitive = element as? JsonPrimitive ?: throw IllegalArgumentException(key)
  if (primitive.isString) throw IllegalArgumentException(key)
  return primitive.intOrNull ?: throw IllegalArgumentException(key)
}

/**
 * Decodes manifest JSON from any source; every cap is judged before construction produces work, and anything
 * unqualified returns nil. Mirrors `PopopxProfileManifest.decoded(json:)` including the block shape: a block
 * object must carry exactly one of `text`/`image`/`video` (Swift's synthesized enum decoder rejects any other
 * key count), and the inner `_0` payload is required.
 */
internal fun popopxProfileDecodeJson(bytes: ByteArray): PopopxProfileManifest? {
  if (bytes.isEmpty() || bytes.size > PopopxProfileLimits.MAXIMUM_JSON_BYTES) return null
  val text = popopxProfileStrictUtf8(bytes) ?: return null
  val root = try {
    popopxProfileJson.parseToJsonElement(text)
  } catch (e: Exception) {
    return null
  }
  val obj = root as? JsonObject ?: return null

  val manifest = try {
    val version = obj.popopxProfileRequiredString("profileVersion") ?: return null
    val profileId = obj.popopxProfileRequiredString("profileId") ?: return null
    val title = obj.popopxProfileRequiredString("title") ?: return null
    val subtitle = obj.popopxProfileOptionalString("subtitle")
    val mode = obj.popopxProfileRequiredString("sendMode")?.let { PopopxProfileSendMode.fromWire(it) } ?: return null
    val ttl = obj.popopxProfileRequiredInt("ttlSeconds") ?: return null
    val delivery = obj.popopxProfileRequiredString("deliveryMode")?.let { PopopxProfileDelivery.fromJson(it) } ?: return null
    val omitted = obj.popopxProfileRequiredInt("omittedMediaCount") ?: return null
    val antiSpy = obj.popopxProfileRequiredBoolean("enableAntiSpyCamera") ?: return null
    val credits = obj.popopxProfileOptionalInt("unlockCredits")
    val updatedAt = obj.popopxProfileRequiredDouble("updatedAt") ?: return null
    val blockArray = obj["blocks"] as? JsonArray ?: return null
    if (blockArray.size > PopopxProfileLimits.MAXIMUM_BLOCKS) return null
    val blocks = blockArray.map { element -> popopxProfileDecodeBlock(element) ?: return null }
    PopopxProfileManifest(
      profileVersion = version,
      profileId = profileId,
      title = title,
      subtitle = subtitle,
      sendMode = mode,
      ttlSeconds = ttl,
      deliveryMode = delivery,
      omittedMediaCount = omitted,
      enableAntiSpyCamera = antiSpy,
      unlockCredits = credits,
      updatedAt = updatedAt,
      blocks = blocks,
    )
  } catch (e: IllegalArgumentException) {
    return null
  } catch (e: Exception) {
    return null
  }

  if (manifest.profileVersion != PopopxProfileLimits.VERSION) return null
  if (manifest.blocks.size > PopopxProfileLimits.MAXIMUM_BLOCKS) return null
  if (popopxProfileGraphemeCount(manifest.title) > PopopxProfileLimits.MAXIMUM_TITLE_CHARACTERS) return null
  if (manifest.ttlSeconds < 0) return null
  return manifest
}

private fun popopxProfileDecodeBlock(element: JsonElement): PopopxProfileBlock? {
  val outer = element as? JsonObject ?: return null
  // Exactly one key, as Swift's synthesized enum decoder requires; an unknown extra key is a different shape.
  if (outer.keys.size != 1) return null
  val entry = outer.entries.first()
  val inner = entry.value as? JsonObject ?: return null
  return when (entry.key) {
    "text" -> {
      val payload = inner["_0"] as? JsonPrimitive ?: return null
      if (!payload.isString) return null
      PopopxProfileBlock.Text(payload.content)
    }
    "image" -> popopxProfileDecodeMedia(inner)?.let { PopopxProfileBlock.Image(it) }
    "video" -> popopxProfileDecodeMedia(inner)?.let { PopopxProfileBlock.Video(it) }
    else -> null
  }
}

private fun popopxProfileDecodeMedia(inner: JsonObject): PopopxProfileMedia? {
  val mediaObject = inner["_0"] as? JsonObject ?: return null
  val mediaId = mediaObject.popopxProfileRequiredString("mediaId") ?: return null
  val kind = mediaObject.popopxProfileRequiredString("kind")?.let { PopopxProfileMediaKind.fromJson(it) } ?: return null
  val bytes = mediaObject.popopxProfileRequiredInt("bytes") ?: return null
  val duration = try {
    mediaObject.popopxProfileOptionalInt("durationSeconds")
  } catch (e: IllegalArgumentException) {
    return null
  }
  val caption = try {
    mediaObject.popopxProfileOptionalString("caption")
  } catch (e: IllegalArgumentException) {
    return null
  }
  return PopopxProfileMedia(mediaId = mediaId, kind = kind, bytes = bytes, durationSeconds = duration, caption = caption)
}

// MARK: - payload

/**
 * The payload of one profile message, a pure projection of [manifest] (no cached bytes, so "the manifest changed
 * but the wire bytes are stale" cannot exist).
 */
class PopopxProfilePayload private constructor(val manifest: PopopxProfileManifest) {

  /** The line left for humans; never contains a block body. Always one line (title whitespace collapses). */
  val degradeLine: String
    get() = "👤 " + generalGetString(MR.strings.profile_degrade_tag) + " " +
      popopxProfileOneLine(manifest.title) + " (" + popopxProfileSendModeLabel(manifest.sendMode) + ")"

  /**
   * The machine line. Every value is `[A-Za-z0-9-_]`: mode/delivery are whitelisted words, ttl and credits are
   * digits, data is unpadded base64url — so the parser may split on whitespace, then `&`, then the first `=`.
   * `credits=` exists only when the profile costs something; its absence means free.
   */
  val wireString: String
    get() {
      val encoded = runCatching { base64UrlEncode(popopxProfileEncodedJsonOrThrow(manifest)) }.getOrNull() ?: ""
      var wire = "popopx://profile?mode=${manifest.sendMode.wireValue}&ttl=${manifest.ttlSeconds}&delivery=${manifest.deliveryMode.wireValue}"
      val credits = manifest.unlockCredits
      if (credits != null && credits > 0) wire += "&credits=$credits"
      return "$wire&data=$encoded"
    }

  /** What is actually sent: the readable line, newline, the machine line. */
  val messageContent: String
    get() = degradeLine + "\n" + wireString

  val isEphemeral: Boolean
    get() = manifest.sendMode == PopopxProfileSendMode.EPHEMERAL

  /** The timing semantics in one plain sentence; the duration formatter stays [popopxSecureDuration]. */
  val ttlText: String
    get() = when (manifest.sendMode) {
      PopopxProfileSendMode.STANDARD -> generalGetString(MR.strings.profile_ttl_none)
      PopopxProfileSendMode.EPHEMERAL -> String.format(
        generalGetString(MR.strings.profile_ttl_counted), popopxSecureDuration(manifest.ttlSeconds),
      )
    }

  override fun equals(other: Any?): Boolean = other is PopopxProfilePayload && manifest == other.manifest

  override fun hashCode(): Int = manifest.hashCode()

  companion object {
    /**
     * The sending side's only construction entry point: validate first (throws), then normalise, then encode
     * against the byte budget. Validation before normalisation is deliberate — a silently clamped TTL would tell
     * the user 50 minutes and deliver 1 hour.
     */
    fun make(manifest: PopopxProfileManifest): PopopxProfilePayload {
      if (manifest.profileVersion != PopopxProfileLimits.VERSION) {
        throw PopopxProfileException(PopopxProfileError.UnknownVersion(manifest.profileVersion))
      }
      val titleCharacters = popopxProfileGraphemeCount(manifest.title)
      if (titleCharacters > PopopxProfileLimits.MAXIMUM_TITLE_CHARACTERS) {
        throw PopopxProfileException(PopopxProfileError.OversizedTitle(titleCharacters))
      }
      if (manifest.blocks.size > PopopxProfileLimits.MAXIMUM_BLOCKS) {
        throw PopopxProfileException(PopopxProfileError.TooManyBlocks(manifest.blocks.size))
      }
      when (manifest.sendMode) {
        PopopxProfileSendMode.STANDARD ->
          if (manifest.ttlSeconds != 0) throw PopopxProfileException(PopopxProfileError.InvalidTTL(manifest.ttlSeconds))
        PopopxProfileSendMode.EPHEMERAL ->
          if (manifest.ttlSeconds !in PopopxProfileLimits.MINIMUM_TTL_SECONDS..PopopxProfileLimits.MAXIMUM_TTL_SECONDS) {
            throw PopopxProfileException(PopopxProfileError.InvalidTTL(manifest.ttlSeconds))
          }
      }
      val normalized = manifest.normalized()
      popopxProfileEncodedJsonOrThrow(normalized)
      return PopopxProfilePayload(normalized)
    }

    /**
     * Reads one profile payload out of arbitrary text. Whitespace tokens are tried from the **last** backwards:
     * the producer appends the machine line after the human line, and a title that reads like a payload must not
     * walk the card away from the bytes sent right beside it.
     */
    fun parse(from: String): PopopxProfilePayload? {
      for (token in from.split(POPOPX_PROFILE_WHITESPACE).asReversed()) {
        if (token.isEmpty()) continue
        parseToken(token)?.let { return it }
      }
      return null
    }

    /** The verdict on one token, for callers that already cut out a candidate (the scan path). */
    fun parseToken(token: String): PopopxProfilePayload? {
      val uri = try {
        URI(token)
      } catch (e: Exception) {
        return null
      }
      // Exact comparison: Foundation's URLComponents hands scheme and host back exactly as written.
      if (uri.scheme != PopopxProfileLimits.SCHEME || uri.host != PopopxProfileLimits.HOST) return null
      // Raw query, never the decoded one: `data=a%26b` decoded first would truncate at the `&`.
      val query = uri.rawQuery ?: return null
      val fields = HashMap<String, String>()
      for (pair in query.split('&')) {
        val separator = pair.indexOf('=')
        if (separator < 0) continue
        val key = pair.substring(0, separator)
        if (key !in POPOPX_PROFILE_FIELD_NAMES) continue
        // A legal escape whose bytes are not UTF-8 kills the whole token; no half field is let in.
        val value = popopxProfilePercentDecode(pair.substring(separator + 1)) ?: return null
        fields[key] = value
      }
      val mode = fields["mode"]?.let { PopopxProfileSendMode.fromWire(it) } ?: return null
      val delivery = fields["delivery"]?.let { PopopxProfileDelivery.fromWire(it) } ?: return null
      val rawTtl = fields["ttl"] ?: return null
      // `Int("+300")` decodes too, so the ceiling is "every char is a number", not the value range.
      if (rawTtl.length > PopopxProfileLimits.MAXIMUM_TTL_DIGITS || !rawTtl.all { popopxProfileIsNumberChar(it) }) {
        return null
      }
      val ttl = popopxProfileSwiftInt(rawTtl) ?: return null
      val encodedJson = fields["data"] ?: return null
      if (encodedJson.length > PopopxProfileLimits.MAXIMUM_ENCODED_JSON_CHARACTERS) return null
      val jsonBytes = base64UrlStrictDecode(encodedJson) ?: return null
      val manifest = popopxProfileDecodeJson(jsonBytes) ?: return null

      // Envelope and body must tell the same story.
      if (manifest.sendMode != mode || manifest.deliveryMode != delivery || manifest.ttlSeconds != ttl) return null
      // `credits=` is the one optional slot; absent means free. Empty is the 0 spelling Int("") gives on iOS.
      val rawCredits = fields["credits"]
      if (rawCredits != null) {
        if (rawCredits.length > PopopxProfileLimits.MAXIMUM_THRESHOLD_DIGITS) return null
        if (!rawCredits.all { popopxProfileIsNumberChar(it) }) return null
      }
      if ((manifest.unlockCredits ?: 0) != (rawCredits?.let { popopxProfileSwiftInt(it) } ?: 0)) return null
      when (mode) {
        PopopxProfileSendMode.STANDARD -> if (ttl != 0) return null
        PopopxProfileSendMode.EPHEMERAL ->
          if (ttl !in PopopxProfileLimits.MINIMUM_TTL_SECONDS..PopopxProfileLimits.MAXIMUM_TTL_SECONDS) return null
      }
      return PopopxProfilePayload(manifest.normalized())
    }

    private val POPOPX_PROFILE_FIELD_NAMES = setOf("mode", "ttl", "delivery", "credits", "data")
  }
}

// MARK: - text helpers

/**
 * The characters Swift's `Character.isWhitespace` accepts (Unicode White_Space), spelled out because Java's `\s`
 * stops at ASCII and `Char.isWhitespace()` rejects the no-break forms — measured against `/usr/bin/swift`.
 */
internal val POPOPX_PROFILE_WHITESPACE =
  Regex("[\\t\\n\\u000B\\f\\r \\u0085\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]+")

/** Collapses a peer-supplied title onto one line; blank gets a placeholder so no row shows double spaces. */
internal fun popopxProfileOneLine(text: String): String {
  val collapsed = text.split(POPOPX_PROFILE_WHITESPACE).filter { it.isNotEmpty() }.joinToString(" ")
  return collapsed.ifEmpty { generalGetString(MR.strings.profile_unnamed) }
}

internal fun popopxProfileSendModeLabel(mode: PopopxProfileSendMode): String = generalGetString(
  if (mode == PopopxProfileSendMode.EPHEMERAL) MR.strings.profile_card_label_ephemeral
  else MR.strings.profile_card_label_standard,
)

/**
 * Swift `Character.isNumber` is Unicode Numeric (Nd/Nl/No); `Character.isDigit` would stop at Nd, and the
 * difference decides whether a token is refused at the digit gate or later at `Int(...)` — same verdict, but the
 * gate is written to match the iOS comment.
 */
internal fun popopxProfileIsNumberChar(ch: Char): Boolean = when (ch.category) {
  CharCategory.DECIMAL_DIGIT_NUMBER, CharCategory.LETTER_NUMBER, CharCategory.OTHER_NUMBER -> true
  else -> false
}

/**
 * Swift's `Int(_:)` reads ASCII digits and nothing else, while Kotlin's `toIntOrNull` digests every Unicode Nd
 * ("３００" becomes 300). The character gate above admits all numeric categories as Swift's `isNumber` does, so the
 * final step has to keep Swift's ASCII-only verdict or a full-width TTL would slip past where iOS refuses.
 */
internal fun popopxProfileSwiftInt(raw: String): Int? {
  if (raw.isEmpty()) return null
  var value = 0L
  for (ch in raw) {
    if (ch !in '0'..'9') return null
    value = value * 10 + (ch - '0')
    if (value > Int.MAX_VALUE) return null
  }
  return value.toInt()
}

private fun popopxProfilePercentDecode(text: String): String? {
  if (!text.contains('%')) return text
  val raw = text.encodeToByteArray()
  val out = ByteArray(raw.size)
  var size = 0
  var index = 0
  while (index < raw.size) {
    val byte = raw[index].toInt() and 0xff
    if (byte == '%'.code) {
      if (index + 2 >= raw.size) return null
      val high = Character.digit(raw[index + 1].toInt().toChar(), 16)
      val low = Character.digit(raw[index + 2].toInt().toChar(), 16)
      if (high < 0 || low < 0) return null
      out[size++] = ((high shl 4) or low).toByte()
      index += 3
    } else {
      out[size++] = raw[index]
      index += 1
    }
  }
  return try {
    Charsets.UTF_8.newDecoder()
      .onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT)
      .decode(ByteBuffer.wrap(out, 0, size))
      .toString()
  } catch (e: CharacterCodingException) {
    null
  }
}

/**
 * Grapheme clusters, matching Swift `String.count` for the title cap: the desktop JDK's BreakIterator counts a
 * four-person emoji as 7 (measured), so the platform seam picks ICU on Android and `\X` on the desktop JVM —
 * both were measured to report 1 for ZWJ sequences, flags and skin-tone modifiers.
 */
internal expect fun popopxProfileGraphemeCount(text: String): Int
