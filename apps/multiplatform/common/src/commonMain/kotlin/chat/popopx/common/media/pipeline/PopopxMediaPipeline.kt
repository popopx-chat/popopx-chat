package chat.popopx.common.media.pipeline

import chat.popopx.common.crypto.AEAD_NONCE_BYTES
import chat.popopx.common.crypto.aesGcmOpen
import chat.popopx.common.crypto.aesGcmSeal
import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.crypto.ed25519Verify
import chat.popopx.common.crypto.randomBytes
import chat.popopx.common.crypto.sha256
import chat.popopx.common.crypto.sha256Hex
import chat.popopx.common.media.PopopxVideoProfile
import chat.popopx.common.media.PopopxVideoSourceInfo
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.roundToInt

/**
 * The three quality presets offered by live pre-start settings and the channel-video publish editor.
 * Values are fixed here so the UI, the hardware encoder spec and the tests cannot drift apart.
 */
enum class PopopxQualityPreset(
  val wireValue: String,
  val shortEdge: Int,
  val targetBitrateBps: Int,
  val frameRate: Int,
) {
  SMOOTH_480P("480p", 480, 600_000, 30),
  HD_720P("720p", 720, 1_500_000, 30),
  ULTRA_1080P("1080p", 1080, 3_000_000, 30);

  val isRecommended: Boolean get() = this == SMOOTH_480P

  /** Fixed 2-second GOP, expressed both in seconds and in frames at this preset's frame rate. */
  val gopSeconds: Int get() = 2
  val gopFrames: Int get() = frameRate * gopSeconds

  fun profileFor(
    source: PopopxVideoSourceInfo,
    rotationDegrees: Int = source.rotationDegrees,
    maximumDurationMs: Long? = null,
  ): PopopxVideoProfile? {
    if (source.width <= 0 || source.height <= 0) return null
    val swapped = rotationDegrees % 180 != 0
    val displayedWidth = if (swapped) source.height else source.width
    val displayedHeight = if (swapped) source.width else source.height
    val shortSide = minOf(displayedWidth, displayedHeight).coerceAtLeast(1)
    val scale = minOf(1.0, shortEdge.toDouble() / shortSide.toDouble())
    val width = evenEdge((source.width * scale).roundToInt())
    val height = evenEdge((source.height * scale).roundToInt())
    if (width < 16 || height < 16) return null
    return PopopxVideoProfile(
      width = width,
      height = height,
      bitrateBps = targetBitrateBps,
      keyframeInterval = gopFrames,
      rotationDegrees = ((rotationDegrees % 360) + 360) % 360,
      maximumDurationMs = maximumDurationMs,
      frameRate = frameRate,
      gopSeconds = gopSeconds,
    )
  }

  fun hardwareSpec(source: PopopxVideoSourceInfo): PopopxHardwareEncodeSpec? {
    val profile = profileFor(source) ?: return null
    return PopopxHardwareEncodeSpec.fromProfile(profile, this)
  }

  companion object {
    val default: PopopxQualityPreset = SMOOTH_480P

    fun fromWire(raw: String?): PopopxQualityPreset? =
      entries.firstOrNull { it.wireValue == raw || it.name == raw }

    fun allValid(): Boolean = entries.all { it.validate().isEmpty() }
  }

  fun validate(): List<String> {
    val errors = ArrayList<String>()
    if (shortEdge !in 144..2160) errors.add("shortEdge out of range")
    if (targetBitrateBps !in 200_000..8_000_000) errors.add("bitrate out of range")
    if (frameRate !in 1..30) errors.add("frameRate out of range")
    if (gopSeconds != 2) errors.add("GOP must be fixed at 2 seconds")
    if (gopFrames != frameRate * 2) errors.add("GOP frames do not match frameRate")
    if (wireValue.isBlank()) errors.add("wireValue blank")
    return errors
  }

  private fun evenEdge(value: Int): Int {
    val clamped = maxOf(16, value)
    return clamped - clamped % 2
  }
}

enum class PopopxVideoCodec(val mimeType: String, val wireValue: String) {
  H264("video/avc", "h264"),
  HEVC("video/hevc", "hevc");

  companion object {
    fun fromWire(raw: String?): PopopxVideoCodec? =
      entries.firstOrNull { it.wireValue == raw || it.mimeType == raw || it.name == raw }
  }
}

enum class PopopxAudioCodec(val mimeType: String, val wireValue: String, val aacProfile: Int) {
  AAC_LC("audio/mp4a-latm", "aac_lc", 2);

  companion object {
    fun fromWire(raw: String?): PopopxAudioCodec? = entries.firstOrNull { it.wireValue == raw || it.mimeType == raw }
  }
}

/** The exact parameters handed to Android MediaCodec for hardware encoding. */
data class PopopxHardwareEncodeSpec(
  val videoCodec: PopopxVideoCodec = PopopxVideoCodec.H264,
  val audioCodec: PopopxAudioCodec = PopopxAudioCodec.AAC_LC,
  val width: Int,
  val height: Int,
  val bitrateBps: Int,
  val frameRate: Int,
  val gopSeconds: Int = 2,
  val audioBitrateBps: Int = 64_000,
  val audioSampleRateHz: Int = 48_000,
  val audioChannelCount: Int = 1,
) {
  val gopFrames: Int get() = frameRate * gopSeconds

  fun validate(): List<String> {
    val errors = ArrayList<String>()
    if (width < 16 || width > 4096 || width % 2 != 0) errors.add("width must be even and within 16..4096")
    if (height < 16 || height > 4096 || height % 2 != 0) errors.add("height must be even and within 16..4096")
    if (bitrateBps !in 200_000..12_000_000) errors.add("video bitrate out of range")
    if (frameRate !in 1..30) errors.add("frame rate out of range")
    if (gopSeconds != 2) errors.add("GOP must be fixed at 2 seconds")
    if (audioBitrateBps !in 32_000..192_000) errors.add("audio bitrate out of range")
    if (audioSampleRateHz !in 8_000..96_000) errors.add("audio sample rate out of range")
    if (audioChannelCount !in 1..2) errors.add("audio channels out of range")
    if (audioCodec != PopopxAudioCodec.AAC_LC) errors.add("audio must be AAC-LC")
    return errors
  }

  fun isValid(): Boolean = validate().isEmpty()

  companion object {
    fun fromProfile(profile: PopopxVideoProfile, preset: PopopxQualityPreset): PopopxHardwareEncodeSpec =
      PopopxHardwareEncodeSpec(
        width = profile.width,
        height = profile.height,
        bitrateBps = preset.targetBitrateBps,
        frameRate = preset.frameRate,
        gopSeconds = preset.gopSeconds,
      )

    /** Picks the preferred hardware codec when advertised, otherwise falls back along H.264/HEVC. */
    fun selectVideoCodec(preferred: PopopxVideoCodec, advertisedMimes: Set<String>): PopopxVideoCodec? {
      val order = if (preferred == PopopxVideoCodec.HEVC) listOf(PopopxVideoCodec.HEVC, PopopxVideoCodec.H264)
      else listOf(PopopxVideoCodec.H264, PopopxVideoCodec.HEVC)
      return order.firstOrNull { it.mimeType in advertisedMimes }
    }
  }
}

enum class PopopxAbrReason { INITIAL, HEALTHY, CONGESTED, SEVERE, RECOVERING, FLOOR }

data class PopopxAbrSample(
  val nowMs: Long,
  val queueDelayMs: Long,
  val packetLossRate: Double,
)

data class PopopxAbrState(
  val targetVideoBitrateBps: Int,
  val minVideoBitrateBps: Int,
  val maxVideoBitrateBps: Int,
  val audioBitrateBps: Int,
  val audioProtected: Boolean = true,
  val targetFrameRate: Int,
  val reason: PopopxAbrReason,
)

/**
 * Dynamic bitrate controller for the uplink encrypted fragment queue. Downgrades are smoothed across a
 * cooldown, audio is never reduced, and recovery only starts after a quiet window and climbs in steps.
 */
class PopopxAbrController(
  initialVideoBitrateBps: Int,
  val minVideoBitrateBps: Int = 200_000,
  maxVideoBitrateBps: Int = initialVideoBitrateBps,
  val audioBitrateBps: Int = 64_000,
  val frameRate: Int = 30,
  private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
  private val maxBitrate = maxOf(maxVideoBitrateBps, minVideoBitrateBps)
  private val minBitrate = minOf(minVideoBitrateBps, maxBitrate)
  private var current = initialVideoBitrateBps.coerceIn(minBitrate, maxBitrate)
  private var lastChangeAtMs = Long.MIN_VALUE
  private var lastHealthyAtMs: Long? = null
  private var reason = PopopxAbrReason.INITIAL
  private var initialized = false

  var state: PopopxAbrState = buildState(PopopxAbrReason.INITIAL)
    private set

  @Synchronized
  fun observe(sample: PopopxAbrSample): PopopxAbrState {
    val now = sample.nowMs
    if (!initialized) {
      initialized = true
      lastChangeAtMs = now - DOWNGRADE_COOLDOWN_MS
    }
    val loss = sample.packetLossRate.coerceIn(0.0, 1.0)
    val severe = sample.queueDelayMs >= SEVERE_QUEUE_DELAY_MS || loss >= SEVERE_LOSS_RATE
    val congested = severe || sample.queueDelayMs >= CONGESTION_QUEUE_DELAY_MS || loss >= CONGESTION_LOSS_RATE
    if (congested) {
      lastHealthyAtMs = null
      if (now - lastChangeAtMs >= DOWNGRADE_COOLDOWN_MS) {
        val factor = if (severe) SEVERE_FACTOR else CONGESTION_FACTOR
        val next = ((current * factor).toInt() / 10_000 * 10_000).coerceAtLeast(minBitrate)
        if (next < current) {
          current = next
          lastChangeAtMs = now
        }
        reason = when {
          current <= minBitrate -> PopopxAbrReason.FLOOR
          severe -> PopopxAbrReason.SEVERE
          else -> PopopxAbrReason.CONGESTED
        }
      } else {
        reason = if (severe) PopopxAbrReason.SEVERE else PopopxAbrReason.CONGESTED
      }
    } else if (sample.queueDelayMs <= HEALTHY_QUEUE_DELAY_MS && loss <= HEALTHY_LOSS_RATE) {
      val healthySince = lastHealthyAtMs ?: now.also { lastHealthyAtMs = it }
      if (current < maxBitrate && now - healthySince >= RECOVERY_HOLD_MS && now - lastChangeAtMs >= RECOVERY_STEP_MS) {
        val next = ((current * RECOVERY_FACTOR).toInt() / 10_000 * 10_000).coerceAtMost(maxBitrate)
        if (next > current) {
          current = next
          lastChangeAtMs = now
        }
        reason = PopopxAbrReason.RECOVERING
      } else {
        reason = if (current < maxBitrate) PopopxAbrReason.RECOVERING else PopopxAbrReason.HEALTHY
      }
    } else {
      reason = if (current < maxBitrate) PopopxAbrReason.RECOVERING else PopopxAbrReason.HEALTHY
    }
    state = buildState(reason)
    return state
  }

  fun observe(queueDelayMs: Long, packetLossRate: Double): PopopxAbrState =
    observe(PopopxAbrSample(nowMs(), queueDelayMs, packetLossRate))

  private fun buildState(nextReason: PopopxAbrReason): PopopxAbrState =
    PopopxAbrState(
      targetVideoBitrateBps = current,
      minVideoBitrateBps = minBitrate,
      maxVideoBitrateBps = maxBitrate,
      audioBitrateBps = audioBitrateBps,
      audioProtected = true,
      targetFrameRate = frameRate,
      reason = nextReason,
    )

  companion object {
    const val CONGESTION_QUEUE_DELAY_MS = 800L
    const val SEVERE_QUEUE_DELAY_MS = 1_600L
    const val CONGESTION_LOSS_RATE = 0.05
    const val SEVERE_LOSS_RATE = 0.15
    const val HEALTHY_QUEUE_DELAY_MS = 300L
    const val HEALTHY_LOSS_RATE = 0.01
    const val DOWNGRADE_COOLDOWN_MS = 1_000L
    const val RECOVERY_HOLD_MS = 2_000L
    const val RECOVERY_STEP_MS = 1_000L
    const val CONGESTION_FACTOR = 0.75
    const val SEVERE_FACTOR = 0.60
    const val RECOVERY_FACTOR = 1.12
  }
}

// MARK: - 2-second encrypted media segments, uploaded once

interface PopopxEncryptedSegmentStorage {
  /** Stores ciphertext once and returns an opaque locator (never a production hostname). */
  fun upload(segmentId: String, ciphertext: ByteArray): String
  fun download(locator: String): ByteArray?
}

/** Offline-only in-memory object store used by tests and the local live demo. */
class PopopxMemorySegmentStorage : PopopxEncryptedSegmentStorage {
  private val objects = LinkedHashMap<String, ByteArray>()
  private val uploadCounts = LinkedHashMap<String, Int>()

  @Synchronized
  override fun upload(segmentId: String, ciphertext: ByteArray): String {
    uploadCounts[segmentId] = (uploadCounts[segmentId] ?: 0) + 1
    objects[segmentId] = ciphertext.copyOf()
    return "$LOCATOR_PREFIX$segmentId"
  }

  @Synchronized
  override fun download(locator: String): ByteArray? {
    val segmentId = locator.removePrefix(LOCATOR_PREFIX)
    return objects[segmentId]?.copyOf()
  }

  @Synchronized
  fun uploadCount(segmentId: String): Int = uploadCounts[segmentId] ?: 0

  @Synchronized
  fun totalUploads(): Int = uploadCounts.values.sum()

  @Synchronized
  fun storedObjects(): Int = objects.size

  companion object {
    const val LOCATOR_PREFIX = "offline-segment://"
  }
}

@Serializable
data class PopopxSegmentIndex(
  val sessionId: String,
  val segmentIndex: Int,
  val timestampMs: Long,
  val durationMs: Long = 2_000L,
  val locator: String,
  val iv: String,
  val sha256: String,
  val bytes: Long,
  val signature: String = "",
  val signingPublicKey: String = "",
) {
  fun canonical(): ByteArray = buildString {
    append("popopx.live.segment.v1|")
    append(sessionId).append('|')
    append(segmentIndex).append('|')
    append(timestampMs).append('|')
    append(durationMs).append('|')
    append(locator).append('|')
    append(iv).append('|')
    append(sha256).append('|')
    append(bytes).append('|')
    append(signingPublicKey)
  }.encodeToByteArray()
}

@Serializable
data class PopopxEncryptedSegment(
  val sessionId: String,
  val segmentIndex: Int,
  val timestampMs: Long,
  val durationMs: Long,
  val iv: String,
  val ciphertext: String,
)

data class PopopxSegmentPublication(
  val index: PopopxSegmentIndex,
  val encrypted: PopopxEncryptedSegment,
)

sealed class PopopxSegmentOpenResult {
  data class Opened(val sessionId: String, val segmentIndex: Int, val plaintext: ByteArray) : PopopxSegmentOpenResult()
  data class Refused(val reason: String) : PopopxSegmentOpenResult()
}

/**
 * Host-side packager: seals one media segment with AES-GCM, uploads its ciphertext exactly once and
 * returns the tiny signed index entry that the SMP control channel broadcasts to every viewer. The
 * host never fans out data per viewer.
 */
data class PopopxSealedSegmentPayload(
  val sessionId: String,
  val segmentIndex: Int,
  val timestampMs: Long,
  val durationMs: Long,
  val nonce: ByteArray,
  val ciphertext: ByteArray,
  val segmentId: String,
)

class PopopxEncryptedSegmentPublisher(
  private val sessionId: String,
  private val contentKey: ByteArray,
  private val storage: PopopxEncryptedSegmentStorage,
  private val signingPrivateKey: ByteArray,
  signingPublicKey: ByteArray,
  private val durationMs: Long = 2_000L,
  private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
  private val publicKeyB64 = base64UrlEncode(signingPublicKey)
  private var nextIndex = 0

  @Synchronized
  fun seal(plaintext: ByteArray, timestampMs: Long = nowMs()): PopopxSealedSegmentPayload {
    require(contentKey.size == 32) { "segment key must be 32 bytes" }
    require(signingPrivateKey.isNotEmpty()) { "signing key required" }
    val segmentIndex = nextIndex++
    val nonce = randomBytes(AEAD_NONCE_BYTES)
    val aad = "$sessionId|$segmentIndex|$timestampMs".encodeToByteArray()
    val sealed = aesGcmSeal(contentKey, nonce, plaintext, aad)
      ?: error("AES-GCM seal failed")
    return PopopxSealedSegmentPayload(
      sessionId = sessionId,
      segmentIndex = segmentIndex,
      timestampMs = timestampMs,
      durationMs = durationMs,
      nonce = nonce,
      ciphertext = sealed,
      segmentId = "$sessionId-$segmentIndex-$timestampMs",
    )
  }

  fun complete(sealed: PopopxSealedSegmentPayload, locator: String): PopopxSegmentPublication {
    val unsigned = PopopxSegmentIndex(
      sessionId = sessionId,
      segmentIndex = sealed.segmentIndex,
      timestampMs = sealed.timestampMs,
      durationMs = sealed.durationMs,
      locator = locator,
      iv = base64UrlEncode(sealed.nonce),
      sha256 = sha256Hex(sealed.ciphertext),
      bytes = sealed.ciphertext.size.toLong(),
      signingPublicKey = publicKeyB64,
    )
    val signature = ed25519Sign(signingPrivateKey, unsigned.canonical())
      ?: error("segment index signing failed")
    val index = unsigned.copy(signature = base64UrlEncode(signature))
    return PopopxSegmentPublication(
      index = index,
      encrypted = PopopxEncryptedSegment(
        sessionId = sessionId,
        segmentIndex = sealed.segmentIndex,
        timestampMs = sealed.timestampMs,
        durationMs = sealed.durationMs,
        iv = unsigned.iv,
        ciphertext = base64UrlEncode(sealed.ciphertext),
      ),
    )
  }

  @Synchronized
  fun publish(plaintext: ByteArray, timestampMs: Long = nowMs()): PopopxSegmentPublication {
    val sealed = seal(plaintext, timestampMs)
    val locator = storage.upload(sealed.segmentId, sealed.ciphertext)
    return complete(sealed, locator)
  }
}

/** Viewer-side opener: verifies the signed index, downloads the object once and decrypts locally. */
class PopopxEncryptedSegmentSubscriber(
  private val sessionId: String,
  private val contentKey: ByteArray,
  private val storage: PopopxEncryptedSegmentStorage,
  private val signingPublicKey: ByteArray,
) {
  fun open(index: PopopxSegmentIndex): PopopxSegmentOpenResult {
    if (index.sessionId != sessionId) return PopopxSegmentOpenResult.Refused("session mismatch")
    if (index.signingPublicKey != base64UrlEncode(signingPublicKey)) {
      return PopopxSegmentOpenResult.Refused("signing key mismatch")
    }
    val sig = base64UrlDecode(index.signature) ?: return PopopxSegmentOpenResult.Refused("missing signature")
    if (!ed25519Verify(signingPublicKey, index.canonical(), sig)) {
      return PopopxSegmentOpenResult.Refused("bad signature")
    }
    val ciphertext = storage.download(index.locator) ?: return PopopxSegmentOpenResult.Refused("missing object")
    if (ciphertext.size.toLong() != index.bytes) return PopopxSegmentOpenResult.Refused("size mismatch")
    if (sha256Hex(ciphertext) != index.sha256) return PopopxSegmentOpenResult.Refused("digest mismatch")
    val nonce = base64UrlDecode(index.iv)
    if (nonce == null || nonce.size != AEAD_NONCE_BYTES) return PopopxSegmentOpenResult.Refused("bad nonce")
    val aad = "$sessionId|${index.segmentIndex}|${index.timestampMs}".encodeToByteArray()
    val plaintext = aesGcmOpen(contentKey, nonce, ciphertext, aad)
      ?: return PopopxSegmentOpenResult.Refused("decrypt failed")
    return PopopxSegmentOpenResult.Opened(sessionId, index.segmentIndex, plaintext)
  }
}

// MARK: - 1.5-second sliding window for likes and presence

enum class PopopxInteractionKind { LIKE, PRESENCE }

data class PopopxInteractionEvent(
  val kind: PopopxInteractionKind,
  val viewerId: String,
  val count: Int = 1,
  val atMs: Long,
)

data class PopopxInteractionAggregate(
  val windowStartMs: Long,
  val windowEndMs: Long,
  val totalLikes: Int,
  val likesByViewer: Map<String, Int>,
  val onlineViewerIds: Set<String>,
  val eventCount: Int,
)

/**
 * Collects individual like taps and presence frames over a sliding 1.5-second window so the control
 * channel carries one small aggregate instead of one packet per tap or per viewer heartbeat.
 */
class PopopxInteractionAggregator(
  initialWindowMs: Long = DEFAULT_WINDOW_MS,
) {
  private val events = ArrayDeque<PopopxInteractionEvent>()

  var windowMs: Long = initialWindowMs
    private set

  @Synchronized
  fun updateWindowMs(nextWindowMs: Long) {
    if (nextWindowMs >= MIN_WINDOW_MS) windowMs = nextWindowMs
  }

  @Synchronized
  fun record(event: PopopxInteractionEvent): PopopxInteractionAggregate {
    events.addLast(event)
    prune(event.atMs)
    return aggregate(event.atMs)
  }

  @Synchronized
  fun recordLike(viewerId: String, count: Int, nowMs: Long): PopopxInteractionAggregate =
    record(PopopxInteractionEvent(PopopxInteractionKind.LIKE, viewerId, count.coerceAtLeast(1), nowMs))

  @Synchronized
  fun recordPresence(viewerId: String, nowMs: Long): PopopxInteractionAggregate =
    record(PopopxInteractionEvent(PopopxInteractionKind.PRESENCE, viewerId, 1, nowMs))

  @Synchronized
  fun snapshot(nowMs: Long): PopopxInteractionAggregate {
    prune(nowMs)
    return aggregate(nowMs)
  }

  @Synchronized
  fun drain(nowMs: Long): PopopxInteractionAggregate {
    prune(nowMs)
    val result = aggregate(nowMs)
    events.clear()
    return result
  }

  @Synchronized
  fun pendingEvents(): Int = events.size

  private fun prune(nowMs: Long) {
    val cutoff = nowMs - windowMs
    while (events.isNotEmpty() && events.first().atMs < cutoff) events.removeFirst()
  }

  private fun aggregate(nowMs: Long): PopopxInteractionAggregate {
    val likesByViewer = LinkedHashMap<String, Int>()
    val online = LinkedHashSet<String>()
    var totalLikes = 0
    for (event in events) {
      when (event.kind) {
        PopopxInteractionKind.LIKE -> {
          val amount = event.count.coerceAtLeast(1)
          totalLikes += amount
          likesByViewer[event.viewerId] = (likesByViewer[event.viewerId] ?: 0) + amount
        }
        PopopxInteractionKind.PRESENCE -> online.add(event.viewerId)
      }
    }
    return PopopxInteractionAggregate(
      windowStartMs = (nowMs - windowMs).coerceAtLeast(0L),
      windowEndMs = nowMs,
      totalLikes = totalLikes,
      likesByViewer = likesByViewer.toMap(),
      onlineViewerIds = online.toSet(),
      eventCount = events.size,
    )
  }

  companion object {
    const val DEFAULT_WINDOW_MS = 1_500L
    const val LARGE_ROOM_WINDOW_MS = 3_000L
    const val LARGE_ROOM_VIEWER_THRESHOLD = 100
    const val MIN_WINDOW_MS = 500L
  }
}

/** Stable hash used for cache entries and receipt/channel derivations. */
internal fun popopxPipelineDigest(text: String): ByteArray = sha256(text.encodeToByteArray())
