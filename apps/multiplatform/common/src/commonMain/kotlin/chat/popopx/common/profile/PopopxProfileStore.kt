package chat.popopx.common.profile

import chat.popopx.common.platform.dataDir
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import java.io.File
import kotlin.math.ceil
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

// The local archive for encrypted profiles, ported from `ProfileStorageManager.swift`.
//
// Two files and a media tree under one private root:
//   manifest.json     the draft the Me-page builder edits (never a sent card's source of truth)
//   read-state.json   per chat item: the bound ttl and the first-open instant
//   media/<profileId>/<mediaId>.<ext>
//
// The read clock is the security-relevant half and follows the iOS states exactly: the ttl is bound on the first
// state read while the card is still unopened, a clock that jumps backwards past the tolerance is surfaced rather
// than trusted, and an unreadable state file degrades to memory instead of being overwritten — losing the state
// would silently grant another full viewing window.

sealed class PopopxProfileReadState {
  /** Not opened yet; the ttl shown is the one this read just bound (or corroborated). */
  data object Unread : PopopxProfileReadState()
  data class Counting(val firstOpenedAt: Double, val remainingSeconds: Int) : PopopxProfileReadState()
  data class Expired(val firstOpenedAt: Double) : PopopxProfileReadState()
  data class ClockRewound(val firstOpenedAt: Double) : PopopxProfileReadState()
}

class PopopxProfileReadKey(val chatId: Long, val itemId: Long) {
  val storageKey: String get() = "$chatId:$itemId"
}

sealed class PopopxProfileMediaLoad {
  class Loaded(val file: File) : PopopxProfileMediaLoad()
  class Missing(val mediaId: String) : PopopxProfileMediaLoad()
  class Unreadable(val mediaId: String, val reason: String) : PopopxProfileMediaLoad()
}

sealed class PopopxProfileMediaError {
  data object UndecodableImage : PopopxProfileMediaError()
  data class OversizedImage(val bytes: Int) : PopopxProfileMediaError()
  data object UndecodableVideo : PopopxProfileMediaError()
  data class ExportFailed(val reason: String) : PopopxProfileMediaError()
  data class OversizedVideo(val bytes: Int) : PopopxProfileMediaError()
  data object RejectedIdentifier : PopopxProfileMediaError()

  fun reasonText(): String = when (this) {
    UndecodableImage -> generalGetString(MR.strings.profile_media_err_undecodable_image)
    is OversizedImage -> String.format(
      generalGetString(MR.strings.profile_media_err_oversized_image),
      bytes / 1024,
      PopopxProfileLimits.MAXIMUM_IMAGE_BYTES / (1024 * 1024),
    )
    UndecodableVideo -> generalGetString(MR.strings.profile_media_err_undecodable_video)
    is ExportFailed -> String.format(generalGetString(MR.strings.profile_media_err_export_failed), reason)
    is OversizedVideo -> String.format(
      generalGetString(MR.strings.profile_media_err_oversized_video),
      PopopxProfileLimits.MAXIMUM_VIDEO_SECONDS,
      bytes / 1024,
      PopopxProfileLimits.MAXIMUM_VIDEO_BYTES / (1024 * 1024),
    )
    RejectedIdentifier -> generalGetString(MR.strings.profile_media_err_rejected_identifier)
  }
}

class PopopxProfileMediaException(val error: PopopxProfileMediaError) : Exception(error.toString())

@Serializable
internal data class PopopxProfileReadRecord(
  val ttlSeconds: Int? = null,
  val firstOpenedAt: Double? = null,
)

class PopopxProfileStore(private val root: File = defaultRoot()) {
  companion object {
    const val SAFE_IDENTIFIER_MAXIMUM_CHARACTERS = 64

    /** A wall clock that moves backwards by more than this between reads is not trusted. */
    const val CLOCK_REWIND_TOLERANCE_SECONDS = 2.0

    fun defaultRoot(): File = File(dataDir, "popopx_profile")

    val shared: PopopxProfileStore by lazy { PopopxProfileStore() }
  }

  private val lock = Any()
  private var records: MutableMap<String, PopopxProfileReadRecord>? = null
  private var stateFileIsUnreadable = false

  val manifestFile: File get() = File(root, "manifest.json")

  val readStateFile: File get() = File(root, "read-state.json")

  fun safeComponent(raw: String): String {
    if (raw.isEmpty() || raw.length > SAFE_IDENTIFIER_MAXIMUM_CHARACTERS) return "invalid"
    val safe = raw.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }
    return if (safe) raw else "invalid"
  }

  fun isSafeIdentifier(raw: String): Boolean = safeComponent(raw) == raw

  fun mediaDirectory(profileId: String): File = File(File(root, "media"), safeComponent(profileId))

  fun mediaFile(profileId: String, mediaId: String, kind: PopopxProfileMediaKind): File =
    File(mediaDirectory(profileId), "${safeComponent(mediaId)}.${kind.fileExtension}")

  // MARK: - Builder draft

  /** Null when nothing was saved yet or the draft cannot be decoded; the file is kept either way. */
  fun loadEditable(): PopopxProfileManifest? {
    val file = manifestFile
    if (!file.isFile) return null
    val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
    return popopxProfileDecodeJson(bytes)
  }

  /** Refuses what the wire would refuse: the draft that cannot be sent is never archived as if it could. */
  fun saveEditable(manifest: PopopxProfileManifest) {
    val payload = PopopxProfilePayload.make(manifest)
    val bytes = popopxProfileEncodedJsonOrThrow(payload.manifest)
    synchronized(lock) { writeAtomically(manifestFile, bytes) }
  }

  // MARK: - Read clock

  fun readState(key: PopopxProfileReadKey, ttlSeconds: Int, nowMs: Long): PopopxProfileReadState {
    synchronized(lock) {
      val table = readStateTable()
      val stored = table[key.storageKey] ?: PopopxProfileReadRecord()
      val openedAt = stored.firstOpenedAt
      if (openedAt == null) {
        // Bound once, on the first state read; a later read or open must not move it.
        if (stored.ttlSeconds == null) setRecord(PopopxProfileReadRecord(ttlSeconds, null), key)
        return PopopxProfileReadState.Unread
      }
      return derive(openedAt, ttlSeconds, nowMs / 1_000.0)
    }
  }

  /** Starts the countdown; a second call keeps the first instant. Returns the state right after the call. */
  fun markFirstOpened(key: PopopxProfileReadKey, nowMs: Long): PopopxProfileReadState {
    synchronized(lock) {
      val table = readStateTable()
      val stored = table[key.storageKey] ?: PopopxProfileReadRecord()
      val nowSeconds = nowMs / 1_000.0
      val openedAt = stored.firstOpenedAt ?: nowSeconds
      if (stored.firstOpenedAt == null) {
        setRecord(PopopxProfileReadRecord(stored.ttlSeconds, openedAt), key)
      }
      return derive(openedAt, stored.ttlSeconds, nowSeconds)
    }
  }

  /** Called when the card is burned: the window must not survive into a re-render or a re-import. */
  fun forgetRead(key: PopopxProfileReadKey) {
    synchronized(lock) {
      val table = readStateTable()
      if (table.containsKey(key.storageKey)) setRecord(null, key)
    }
  }

  private fun derive(firstOpenedAt: Double, ttlSeconds: Int?, nowSeconds: Double): PopopxProfileReadState {
    if (!firstOpenedAt.isFinite() || firstOpenedAt <= 0.0) {
      return PopopxProfileReadState.Expired(0.0)
    }
    val elapsed = nowSeconds - firstOpenedAt
    if (!elapsed.isFinite()) return PopopxProfileReadState.Expired(firstOpenedAt)
    if (elapsed < -CLOCK_REWIND_TOLERANCE_SECONDS) return PopopxProfileReadState.ClockRewound(firstOpenedAt)
    val ttl = ttlSeconds ?: return PopopxProfileReadState.Counting(firstOpenedAt, 0)
    val passed = maxOf(0.0, elapsed)
    if (!(passed < ttl + 1.0)) return PopopxProfileReadState.Expired(firstOpenedAt)
    val remaining = ttl - ceil(passed).toInt()
    return if (remaining > 0) PopopxProfileReadState.Counting(firstOpenedAt, remaining)
    else PopopxProfileReadState.Expired(firstOpenedAt)
  }

  private fun readStateTable(): MutableMap<String, PopopxProfileReadRecord> {
    records?.let { return it }
    val loaded = mutableMapOf<String, PopopxProfileReadRecord>()
    val file = readStateFile
    if (file.isFile) {
      val decoded = runCatching {
        popopxProfileJson.decodeFromString(
          MapSerializer(String.serializer(), PopopxProfileReadRecord.serializer()),
          file.readText(),
        )
      }.getOrNull()
      if (decoded != null) loaded.putAll(decoded) else stateFileIsUnreadable = true
    }
    records = loaded
    return loaded
  }

  private fun setRecord(record: PopopxProfileReadRecord?, key: PopopxProfileReadKey) {
    val table = readStateTable()
    if (record == null) table.remove(key.storageKey) else table[key.storageKey] = record
    if (stateFileIsUnreadable) return
    val bytes = try {
      popopxProfileJson.encodeToString(
        MapSerializer(String.serializer(), PopopxProfileReadRecord.serializer()),
        table.toMap(),
      ).encodeToByteArray()
    } catch (e: Exception) {
      return
    }
    writeAtomically(readStateFile, bytes)
  }

  // MARK: - Media

  fun loadMedia(profileId: String, media: PopopxProfileMedia): PopopxProfileMediaLoad {
    val file = mediaFile(profileId, media.mediaId, media.kind)
    if (!file.exists()) return PopopxProfileMediaLoad.Missing(media.mediaId)
    val reason = when {
      !file.isFile -> generalGetString(MR.strings.profile_media_unreadable)
      !file.canRead() -> generalGetString(MR.strings.profile_media_attrs_unreadable)
      file.length() <= 0L -> generalGetString(MR.strings.profile_media_empty)
      else -> null
    }
    return if (reason == null) PopopxProfileMediaLoad.Loaded(file)
    else PopopxProfileMediaLoad.Unreadable(media.mediaId, reason)
  }

  fun removeMedia(profileId: String, mediaIds: Collection<String>) {
    val directory = mediaDirectory(profileId)
    if (!directory.isDirectory) return
    val wanted = mediaIds.map { safeComponent(it) }.toSet()
    directory.listFiles()?.forEach { file ->
      if (file.name.substringBefore('.') in wanted) file.delete()
    }
  }

  fun removeAllMedia(profileId: String) {
    val directory = mediaDirectory(profileId)
    if (directory.exists()) directory.deleteRecursively()
  }

  /** Moves a freshly encoded file into the archive; on success the scratch file is gone. */
  internal fun adoptMedia(
    profileId: String,
    mediaId: String,
    kind: PopopxProfileMediaKind,
    source: File,
    bytes: Int,
    durationSeconds: Int?,
  ): PopopxProfileMedia {
    val target = mediaFile(profileId, mediaId, kind)
    val parent = target.parentFile
    val placed = try {
      if (parent != null && (parent.isDirectory || parent.mkdirs() || parent.isDirectory)) {
        java.nio.file.Files.move(
          source.toPath(),
          target.toPath(),
          java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        )
        true
      } else {
        false
      }
    } catch (e: Exception) {
      false
    }
    if (!placed) {
      source.delete()
      throw PopopxProfileMediaException(PopopxProfileMediaError.ExportFailed("storage"))
    }
    return PopopxProfileMedia(mediaId, kind, bytes, durationSeconds, null)
  }

  private fun writeAtomically(file: File, bytes: ByteArray): Boolean {
    val parent = file.parentFile ?: return false
    if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) return false
    val temporary = File(parent, "${file.name}.tmp")
    return try {
      temporary.writeBytes(bytes)
      java.nio.file.Files.move(
        temporary.toPath(),
        file.toPath(),
        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
      )
      true
    } catch (e: Exception) {
      runCatching { temporary.delete() }
      false
    }
  }
}
