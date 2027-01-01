package chat.popopx.common.live

import chat.popopx.common.crypto.AEAD_NONCE_BYTES
import chat.popopx.common.crypto.aesGcmOpen
import chat.popopx.common.crypto.aesGcmSeal
import chat.popopx.common.crypto.hmacSha256
import chat.popopx.common.crypto.hexEncode
import kotlinx.serialization.Serializable
import kotlin.math.sqrt

enum class PopopxStageMode(val wireValue: String) {
  MEETING("meeting"),
  MULTI_SPEAKER_LIVE("multi_live");

  companion object {
    fun fromWire(raw: String?): PopopxStageMode? = entries.firstOrNull { it.wireValue == raw }
  }
}

/**
 * Bandwidth ladder for one stage seat. Active speaker takes the main lane; non-active speakers drop to the ultra-saver
 * PiP lane; a camera-off seat keeps only the low-bitrate voice lane. AEC/NS run on the capture side for every lane.
 */
data class PopopxStageMediaProfile(
  val id: String,
  val width: Int,
  val height: Int,
  val videoBitrateBps: Int,
  val audioBitrateBps: Int,
  val cameraEnabled: Boolean,
  val ultraSaver: Boolean = false,
) {
  companion object {
    val MAIN_480P = PopopxStageMediaProfile(
      id = "480p",
      width = 480,
      height = 854,
      videoBitrateBps = 500_000,
      audioBitrateBps = 32_000,
      cameraEnabled = true,
    )
    val MAIN_720P = PopopxStageMediaProfile(
      id = "720p",
      width = 720,
      height = 1280,
      videoBitrateBps = 1_500_000,
      audioBitrateBps = 32_000,
      cameraEnabled = true,
    )
    val MINI_240P = PopopxStageMediaProfile(
      id = "240p",
      width = 240,
      height = 426,
      videoBitrateBps = 220_000,
      audioBitrateBps = 24_000,
      cameraEnabled = true,
      ultraSaver = true,
    )
    val AUDIO_ONLY_24K = PopopxStageMediaProfile(
      id = "audio24k",
      width = 0,
      height = 0,
      videoBitrateBps = 0,
      audioBitrateBps = 24_000,
      cameraEnabled = false,
      ultraSaver = true,
    )
  }
}

/**
 * On-device measurements showed 800 ms 480p/600 kbps keyframe segments of 65-116 KB, which split into two XFTP
 * chunks and repeatedly timed out; capping live egress at 480p/500 kbps keeps keyframe segments inside one 64 KiB chunk.
 */
object PopopxLiveEgressPolicy {
  const val MIN_VIDEO_BITRATE_BPS = 200_000
  const val MAX_VIDEO_BITRATE_BPS = 500_000

  fun capVideoBitrate(requestedBps: Int): Int =
    requestedBps.coerceAtLeast(MIN_VIDEO_BITRATE_BPS).coerceAtMost(MAX_VIDEO_BITRATE_BPS)
}

object PopopxStageQualityPolicy {
  const val MAX_SPEAKERS = 6
  const val MIN_SPEAKERS = 4
  const val SPEECH_THRESHOLD_DBFS = -45.0
  const val ACTIVE_HOLD_MS = 600L
  const val MIN_SPEECH_FRAME_MS = 60L

  fun profileFor(
    cameraEnabled: Boolean,
    isActiveSpeaker: Boolean,
    prefer720p: Boolean = false,
  ): PopopxStageMediaProfile = when {
    !cameraEnabled -> PopopxStageMediaProfile.AUDIO_ONLY_24K
    isActiveSpeaker -> if (prefer720p) PopopxStageMediaProfile.MAIN_720P else PopopxStageMediaProfile.MAIN_480P
    else -> PopopxStageMediaProfile.MINI_240P
  }
}

/** RMS voice-activity detector over 16-bit PCM frames (dBFS output, silence clamped to -100 dB). */
class PopopxVadSpeechDetector(
  val thresholdDbfs: Double = PopopxStageQualityPolicy.SPEECH_THRESHOLD_DBFS,
) {
  fun energyDbfs(samples: ShortArray): Double {
    if (samples.isEmpty()) return MIN_DBFS
    var sum = 0.0
    for (sample in samples) {
      val normalized = sample.toDouble() / 32768.0
      sum += normalized * normalized
    }
    val rms = sqrt(sum / samples.size.toDouble())
    if (rms <= 0.0) return MIN_DBFS
    return (20.0 * kotlin.math.log10(rms)).coerceAtLeast(MIN_DBFS)
  }

  fun isSpeech(samples: ShortArray): Boolean = energyDbfs(samples) >= thresholdDbfs

  fun isSpeechEnergy(energyDbfs: Double): Boolean = energyDbfs >= thresholdDbfs

  companion object {
    const val MIN_DBFS = -100.0
  }
}

@Serializable
data class PopopxStageSeat(
  val speakerId: String,
  val displayName: String = "",
  val isHost: Boolean = false,
  val micMuted: Boolean = false,
  val cameraEnabled: Boolean = true,
  val joinedAtMs: Long = 0L,
  val energyDbfs: Double = -100.0,
  val speaking: Boolean = false,
  val preferredMainWire: String = "480p",
) {
  val effectiveProfile: PopopxStageMediaProfile
    get() = PopopxStageQualityPolicy.profileFor(
      cameraEnabled = cameraEnabled,
      isActiveSpeaker = speaking,
      prefer720p = preferredMainWire == "720p",
    )
}

@Serializable
data class PopopxStageRaisedHand(
  val viewerId: String,
  val displayName: String = "",
  val requestedAtMs: Long = 0L,
)

@Serializable
data class PopopxStageSnapshot(
  val mode: String = PopopxStageMode.MEETING.wireValue,
  val maxSpeakers: Int = PopopxStageQualityPolicy.MAX_SPEAKERS,
  val seats: List<PopopxStageSeat> = emptyList(),
  val raisedHands: List<PopopxStageRaisedHand> = emptyList(),
  val activeSpeakerId: String = "",
  val focusedSpeakerId: String = "",
  val prefer720p: Boolean = false,
  val updatedAtMs: Long = 0L,
) {
  val resolvedMode: PopopxStageMode get() = PopopxStageMode.fromWire(mode) ?: PopopxStageMode.MEETING
}

/** Sealed stage control sent over the SMP carrier; host mutates authoritative seats and replies via state sync. */
@Serializable
data class PopopxStageAction(
  val action: String,
  val actorId: String,
  val actorName: String = "",
  val targetId: String = "",
  val mode: String = "",
  val atMs: Long = 0L,
  val address: String = "",
  val locator: String = "",
  val energyDbfs: Double = -100.0,
)

enum class PopopxStageGridMode { FULL, SPLIT, QUAD, MAIN_STRIP }

/** Pure adaptive grid layout: 1 full, 2 split, 3-4 quad, 5-6 main tile with bottom thumbnail strip. */
object PopopxStageGridLayout {
  fun modeFor(seatCount: Int): PopopxStageGridMode = when {
    seatCount <= 1 -> PopopxStageGridMode.FULL
    seatCount == 2 -> PopopxStageGridMode.SPLIT
    seatCount <= 4 -> PopopxStageGridMode.QUAD
    else -> PopopxStageGridMode.MAIN_STRIP
  }

  fun orderedSeats(snapshot: PopopxStageSnapshot): List<PopopxStageSeat> {
    val preferred = snapshot.focusedSpeakerId.ifBlank { snapshot.activeSpeakerId }
    val main = snapshot.seats.firstOrNull { it.speakerId == preferred }
      ?: snapshot.seats.firstOrNull { it.speakerId == snapshot.activeSpeakerId }
      ?: snapshot.seats.firstOrNull()
    val rest = snapshot.seats.filter { it.speakerId != main?.speakerId }
      .sortedWith(compareBy<PopopxStageSeat> { if (it.speakerId == snapshot.activeSpeakerId) 0 else 1 }.thenBy { it.joinedAtMs })
    return listOfNotNull(main) + rest
  }
}

sealed class PopopxStageResult {
  data class Admitted(val seat: PopopxStageSeat) : PopopxStageResult()
  data class Raised(val hand: PopopxStageRaisedHand) : PopopxStageResult()
  data class Updated(val seat: PopopxStageSeat) : PopopxStageResult()
  data class Removed(val speakerId: String) : PopopxStageResult()
  data class Rejected(val reason: String) : PopopxStageResult()
}

/** Per-speaker deterministic track crypto: HMAC-SHA256(root, roomId || speakerId || seq). */
object PopopxStageTrackCrypto {
  const val INTEGRITY_MAC_BYTES = 32
  private const val KEY_DOMAIN = "popopx.stage.track.key.v1|"
  private const val NONCE_DOMAIN = "popopx.stage.track.nonce.v1|"
  private const val MAC_DOMAIN = "popopx.stage.track.mac.v1|"
  private const val AAD_PREFIX = "popopx.stage.track.v1"

  fun seqMessage(roomId: String, speakerId: String, seq: Int): ByteArray {
    val room = roomId.encodeToByteArray()
    val speaker = speakerId.encodeToByteArray()
    val out = ByteArray(room.size + speaker.size + 8)
    room.copyInto(out, 0)
    speaker.copyInto(out, room.size)
    val value = seq.toLong()
    for (i in 0 until 8) out[room.size + speaker.size + i] = (value ushr (56 - i * 8)).toByte()
    return out
  }

  fun deriveTrackAddress(roomRootKey: ByteArray, roomId: String, speakerId: String, seq: Int): String? {
    if (roomRootKey.size != 32 || roomId.isBlank() || speakerId.isBlank() || seq < 0) return null
    val mac = hmacSha256(roomRootKey, seqMessage(roomId, speakerId, seq)) ?: return null
    return hexEncode(mac)
  }

  private fun domainMessage(domain: String, roomId: String, speakerId: String, seq: Int): ByteArray =
    domain.encodeToByteArray() + seqMessage(roomId, speakerId, seq)

  private fun deriveKey(root: ByteArray, roomId: String, speakerId: String, seq: Int): ByteArray? =
    hmacSha256(root, domainMessage(KEY_DOMAIN, roomId, speakerId, seq))

  private fun deriveNonce(root: ByteArray, roomId: String, speakerId: String, seq: Int): ByteArray? =
    hmacSha256(root, domainMessage(NONCE_DOMAIN, roomId, speakerId, seq))?.copyOfRange(0, AEAD_NONCE_BYTES)

  private fun deriveMacKey(root: ByteArray, roomId: String, speakerId: String, seq: Int): ByteArray? =
    hmacSha256(root, domainMessage(MAC_DOMAIN, roomId, speakerId, seq))

  private fun aad(roomId: String, speakerId: String, seq: Int): ByteArray =
    "$AAD_PREFIX|$roomId|$speakerId|$seq".encodeToByteArray()

  fun seal(roomRootKey: ByteArray, roomId: String, speakerId: String, seq: Int, plaintext: ByteArray): ByteArray? {
    if (roomRootKey.size != 32 || roomId.isBlank() || speakerId.isBlank() || seq < 0) return null
    val key = deriveKey(roomRootKey, roomId, speakerId, seq) ?: return null
    val nonce = deriveNonce(roomRootKey, roomId, speakerId, seq) ?: return null
    val macKey = deriveMacKey(roomRootKey, roomId, speakerId, seq) ?: return null
    val sealed = aesGcmSeal(key, nonce, plaintext, aad(roomId, speakerId, seq)) ?: return null
    val mac = hmacSha256(macKey, sealed) ?: return null
    return mac + sealed
  }

  private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
    if (a.size != b.size) return false
    var diff = 0
    for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
    return diff == 0
  }

  fun verifyIntegrity(
    roomRootKey: ByteArray,
    roomId: String,
    speakerId: String,
    seq: Int,
    envelope: ByteArray,
  ): Boolean {
    if (envelope.size <= INTEGRITY_MAC_BYTES + 16) return false
    val macKey = deriveMacKey(roomRootKey, roomId, speakerId, seq) ?: return false
    val mac = envelope.copyOfRange(0, INTEGRITY_MAC_BYTES)
    val sealed = envelope.copyOfRange(INTEGRITY_MAC_BYTES, envelope.size)
    val expected = hmacSha256(macKey, sealed) ?: return false
    return constantTimeEquals(mac, expected)
  }

  fun open(
    roomRootKey: ByteArray,
    roomId: String,
    speakerId: String,
    seq: Int,
    envelope: ByteArray,
  ): ByteArray? {
    if (!verifyIntegrity(roomRootKey, roomId, speakerId, seq, envelope)) return null
    val sealed = envelope.copyOfRange(INTEGRITY_MAC_BYTES, envelope.size)
    val key = deriveKey(roomRootKey, roomId, speakerId, seq) ?: return null
    val nonce = deriveNonce(roomRootKey, roomId, speakerId, seq) ?: return null
    return aesGcmOpen(key, nonce, sealed, aad(roomId, speakerId, seq))
  }
}

/**
 * Multi-speaker stage scheduler shared by group meetings (default, free, up to 6 seats) and multi-speaker live rooms
 * (compute-point gated with targeted tips). Pure in-memory state plus per-seat deterministic track pools/seed quotas so
 * the hub can sync a snapshot over the encrypted carrier and viewers only need derived addresses to pull medias.
 */
class MultiStageController(
  val roomId: String,
  val roomRootKey: ByteArray,
  val hostId: String,
  initialMode: PopopxStageMode = PopopxStageMode.MEETING,
  val maxSpeakers: Int = PopopxStageQualityPolicy.MAX_SPEAKERS,
  initialFocusSpeakerId: String = "",
  initialPrefer720p: Boolean = false,
) {
  private class SeatTrackState {
    // Capture bursts publish several segments at once; retain enough history for peers fetching older seqs over P2P.
    val pool = PopopxLiveSegmentPool(maxEntries = STAGE_TRACK_POOL_ENTRIES, maxBytes = STAGE_TRACK_POOL_MAX_BYTES)
    val quota = PopopxSeedQuotaController()
    val outcomes = ArrayDeque<Boolean>()
    var lastHitRate: Double = 0.0
    var lastFallbackRate: Double = 0.0
  }

  private val seats = LinkedHashMap<String, PopopxStageSeat>()
  private val raised = LinkedHashMap<String, PopopxStageRaisedHand>()
  private val tracks = LinkedHashMap<String, SeatTrackState>()
  private val vad = PopopxVadSpeechDetector()

  var mode: PopopxStageMode = initialMode
    private set
  var activeSpeakerId: String = ""
    private set
  var focusedSpeakerId: String = initialFocusSpeakerId
    private set
  var prefer720p: Boolean = initialPrefer720p
    private set
  var updatedAtMs: Long = 0L
    private set

  private val seatCap: Int get() = maxSpeakers.coerceIn(PopopxStageQualityPolicy.MIN_SPEAKERS, PopopxStageQualityPolicy.MAX_SPEAKERS)

  val isFull: Boolean get() = seats.size >= seatCap
  val seatCount: Int get() = seats.size
  val activeSpeaker: PopopxStageSeat? get() = seats[activeSpeakerId]
  val focusedSeat: PopopxStageSeat?
    get() = seats[focusedSpeakerId] ?: seats[activeSpeakerId] ?: seats.values.firstOrNull()
  val seatList: List<PopopxStageSeat> get() = seats.values.toList()
  val raisedHands: List<PopopxStageRaisedHand> get() = raised.values.toList()

  fun seat(speakerId: String): PopopxStageSeat? = seats[speakerId]

  @Synchronized
  fun switchMode(next: PopopxStageMode, atMs: Long = 0L): Boolean {
    if (mode == next) return false
    mode = next
    updatedAtMs = atMs
    return true
  }

  @Synchronized
  fun focus(speakerId: String): Boolean {
    if (speakerId.isNotBlank() && !seats.containsKey(speakerId)) return false
    focusedSpeakerId = speakerId
    return true
  }

  @Synchronized
  fun setPrefer720p(enabled: Boolean) {
    prefer720p = enabled
    recomputeSpeechProfiles()
  }

  @Synchronized
  fun joinStage(
    speakerId: String,
    displayName: String = "",
    isHost: Boolean = false,
    atMs: Long = 0L,
    cameraEnabled: Boolean = true,
  ): PopopxStageResult {
    val id = speakerId.trim()
    if (id.isEmpty()) return PopopxStageResult.Rejected("speaker blank")
    seats[id]?.let { return PopopxStageResult.Updated(it) }
    if (isFull) return PopopxStageResult.Rejected("stage full")
    val seat = PopopxStageSeat(
      speakerId = id,
      displayName = displayName.trim().take(32).ifEmpty { if (isHost) "Host" else "Guest" },
      isHost = isHost,
      cameraEnabled = cameraEnabled,
      joinedAtMs = atMs,
      speaking = seats.isEmpty(),
      preferredMainWire = if (prefer720p) "720p" else "480p",
    )
    seats[id] = seat
    tracks[id] = SeatTrackState()
    raised.remove(id)
    if (seats.size == 1) {
      activeSpeakerId = id
      if (focusedSpeakerId.isBlank()) focusedSpeakerId = id
      seats[id] = seat.copy(speaking = true)
    }
    updatedAtMs = atMs
    return PopopxStageResult.Admitted(seats.getValue(id))
  }

  @Synchronized
  fun raiseHand(viewerId: String, displayName: String = "", atMs: Long = 0L): PopopxStageResult {
    val id = viewerId.trim()
    if (id.isEmpty()) return PopopxStageResult.Rejected("viewer blank")
    seats[id]?.let { return PopopxStageResult.Updated(it) }
    val hand = PopopxStageRaisedHand(id, displayName.trim().take(32).ifEmpty { "Guest" }, atMs)
    raised[id] = hand
    return PopopxStageResult.Raised(hand)
  }

  /** Free meeting path: request raises a hand; in meeting mode [autoAdmit] lets the member take a seat while space permits. */
  @Synchronized
  fun requestStage(
    viewerId: String,
    displayName: String = "",
    atMs: Long = 0L,
    autoAdmit: Boolean = false,
  ): PopopxStageResult {
    val hand = raiseHand(viewerId, displayName, atMs)
    if (hand !is PopopxStageResult.Raised) return hand
    if (!autoAdmit || mode != PopopxStageMode.MEETING) return hand
    return joinStage(viewerId, displayName, isHost = false, atMs = atMs)
  }

  @Synchronized
  fun approveRaisedHand(viewerId: String, atMs: Long = 0L): PopopxStageResult {
    val hand = raised[viewerId] ?: return PopopxStageResult.Rejected("no raised hand")
    val result = joinStage(hand.viewerId, hand.displayName, isHost = false, atMs = atMs)
    if (result is PopopxStageResult.Admitted || result is PopopxStageResult.Updated) raised.remove(viewerId)
    return result
  }

  @Synchronized
  fun declineRaisedHand(viewerId: String): Boolean = raised.remove(viewerId) != null

  @Synchronized
  fun inviteSpeaker(
    speakerId: String,
    displayName: String = "",
    atMs: Long = 0L,
  ): PopopxStageResult {
    val result = joinStage(speakerId, displayName, isHost = false, atMs = atMs)
    if (result is PopopxStageResult.Admitted || result is PopopxStageResult.Updated) raised.remove(speakerId)
    return result
  }

  @Synchronized
  fun leaveStage(speakerId: String, atMs: Long = 0L): PopopxStageResult {
    val removed = seats.remove(speakerId) ?: return PopopxStageResult.Rejected("not on stage")
    tracks.remove(speakerId)
    if (activeSpeakerId == speakerId) {
      activeSpeakerId = seats.keys.firstOrNull { seats[it]?.cameraEnabled == true && seats[it]?.micMuted != true }
        ?: seats.keys.firstOrNull().orEmpty()
      recomputeSpeechProfiles()
    }
    if (focusedSpeakerId == speakerId) focusedSpeakerId = activeSpeakerId.ifBlank { seats.keys.firstOrNull().orEmpty() }
    seats[activeSpeakerId]?.let { if (!it.speaking) seats[activeSpeakerId!!] = it.copy(speaking = true) }
    updatedAtMs = atMs
    return PopopxStageResult.Removed(removed.speakerId)
  }

  @Synchronized
  fun removeSpeaker(speakerId: String, atMs: Long = 0L): PopopxStageResult = leaveStage(speakerId, atMs)

  @Synchronized
  fun setMicMuted(speakerId: String, muted: Boolean, atMs: Long = 0L): PopopxStageResult {
    val current = seats[speakerId] ?: return PopopxStageResult.Rejected("not on stage")
    val updated = current.copy(micMuted = muted, speaking = if (muted) false else current.speaking, energyDbfs = if (muted) PopopxVadSpeechDetector.MIN_DBFS else current.energyDbfs)
    seats[speakerId] = updated
    if (muted && activeSpeakerId == speakerId) recomputeSpeechProfiles()
    updatedAtMs = atMs
    return PopopxStageResult.Updated(updated)
  }

  @Synchronized
  fun toggleMic(speakerId: String, atMs: Long = 0L): PopopxStageResult {
    val current = seats[speakerId] ?: return PopopxStageResult.Rejected("not on stage")
    return setMicMuted(speakerId, !current.micMuted, atMs)
  }

  @Synchronized
  fun setCameraEnabled(speakerId: String, enabled: Boolean, atMs: Long = 0L): PopopxStageResult {
    val current = seats[speakerId] ?: return PopopxStageResult.Rejected("not on stage")
    val updated = current.copy(cameraEnabled = enabled)
    seats[speakerId] = updated
    if (!enabled && activeSpeakerId == speakerId) recomputeSpeechProfiles()
    updatedAtMs = atMs
    return PopopxStageResult.Updated(updated)
  }

  @Synchronized
  fun toggleCamera(speakerId: String, atMs: Long = 0L): PopopxStageResult {
    val current = seats[speakerId] ?: return PopopxStageResult.Rejected("not on stage")
    return setCameraEnabled(speakerId, !current.cameraEnabled, atMs)
  }

  /** VAD frame update from PCM16 samples. Returns the active speaker after debounce. */
  @Synchronized
  fun observeAudioFrame(
    speakerId: String,
    samples: ShortArray,
    atMs: Long,
  ): String = observeSpeechEnergy(speakerId, vad.energyDbfs(samples), atMs)

  /** VAD energy update (dBFS) with hold debounce; muted seats never become the active speaker. */
  @Synchronized
  fun observeSpeechEnergy(speakerId: String, energyDbfs: Double, atMs: Long): String {
    val current = seats[speakerId] ?: return activeSpeakerId
    val clamped = energyDbfs.coerceIn(PopopxVadSpeechDetector.MIN_DBFS, 0.0)
    val speaking = !current.micMuted && vad.isSpeechEnergy(clamped)
    seats[speakerId] = current.copy(energyDbfs = clamped)
    if (speaking) {
      val previous = activeSpeaker
      val anotherHolding = activeSpeakerId != speakerId &&
        previous != null &&
        previous.speaking &&
        !previous.micMuted &&
        atMs - updatedAtMs < PopopxStageQualityPolicy.ACTIVE_HOLD_MS &&
        previous.energyDbfs >= PopopxStageQualityPolicy.SPEECH_THRESHOLD_DBFS
      if (!anotherHolding) {
        if (activeSpeakerId != speakerId) activeSpeakerId = speakerId
        updatedAtMs = atMs
        recomputeSpeechProfiles(exceptEnergySpeaker = speakerId)
      }
    } else if (activeSpeakerId == speakerId) {
      val fallback = seats.values
        .filter { it.speakerId != speakerId && it.speaking && !it.micMuted && it.energyDbfs >= PopopxStageQualityPolicy.SPEECH_THRESHOLD_DBFS }
        .maxByOrNull { it.energyDbfs }
      if (fallback != null && atMs - updatedAtMs >= PopopxStageQualityPolicy.ACTIVE_HOLD_MS) {
        activeSpeakerId = fallback.speakerId
        updatedAtMs = atMs
        recomputeSpeechProfiles()
      } else {
        recomputeSpeechProfiles(exceptEnergySpeaker = speakerId)
      }
    }
    return activeSpeakerId
  }

  /** Convenience adapter: runs VAD on PCM and returns the seat's current effective media profile. */
  @Synchronized
  fun profileAfterAudioFrame(speakerId: String, samples: ShortArray, atMs: Long): PopopxStageMediaProfile? {
    observeAudioFrame(speakerId, samples, atMs)
    return seats[speakerId]?.effectiveProfile
  }

  private fun recomputeSpeechProfiles(exceptEnergySpeaker: String = "") {
    val speaker = activeSpeakerId.takeIf { seats.containsKey(it) }
    val updated = LinkedHashMap<String, PopopxStageSeat>()
    for ((id, seat) in seats) {
      val speaking = id == speaker && !seat.micMuted && (exceptEnergySpeaker == id || seat.energyDbfs >= PopopxStageQualityPolicy.SPEECH_THRESHOLD_DBFS || seats.size == 1)
      val energy = if (exceptEnergySpeaker == id) seat.energyDbfs else seat.energyDbfs
      updated[id] = seat.copy(
        speaking = speaking,
        energyDbfs = energy,
        preferredMainWire = if (prefer720p) "720p" else "480p",
      )
    }
    seats.clear()
    seats.putAll(updated)
  }

  @Synchronized
  fun profileFor(speakerId: String): PopopxStageMediaProfile? {
    val seat = seats[speakerId] ?: return null
    return PopopxStageQualityPolicy.profileFor(
      cameraEnabled = seat.cameraEnabled,
      isActiveSpeaker = speakerId == effectiveActiveSpeakerId(),
      prefer720p = prefer720p,
    )
  }

  private fun effectiveActiveSpeakerId(): String =
    activeSpeakerId.takeIf { seats.containsKey(it) } ?: seats.keys.firstOrNull().orEmpty()

  @Synchronized
  fun snapshot(atMs: Long = updatedAtMs): PopopxStageSnapshot {
    val active = effectiveActiveSpeakerId()
    val activeSeats = seats.values.map { seat ->
      seat.copy(
        speaking = seat.speakerId == active && !seat.micMuted,
        preferredMainWire = if (prefer720p) "720p" else "480p",
      )
    }
    return PopopxStageSnapshot(
      mode = mode.wireValue,
      maxSpeakers = seatCap,
      seats = activeSeats,
      raisedHands = raised.values.toList(),
      activeSpeakerId = active,
      focusedSpeakerId = focusedSpeakerId.ifBlank { active },
      prefer720p = prefer720p,
      updatedAtMs = if (atMs > 0L) atMs else updatedAtMs,
    )
  }

  /** Replaces local state from a host snapshot (remote viewers are read-only mirrors). */
  @Synchronized
  fun applyRemoteSnapshot(snapshot: PopopxStageSnapshot) {
    PopopxStageMode.fromWire(snapshot.mode)?.let { mode = it }
    activeSpeakerId = snapshot.activeSpeakerId
    focusedSpeakerId = snapshot.focusedSpeakerId
    prefer720p = snapshot.prefer720p
    updatedAtMs = snapshot.updatedAtMs
    seats.clear()
    for (seat in snapshot.seats.take(seatCap)) {
      if (seat.speakerId.isBlank()) continue
      seats[seat.speakerId] = seat
    }
    raised.clear()
    for (hand in snapshot.raisedHands) {
      if (hand.viewerId.isNotBlank()) raised[hand.viewerId] = hand
    }
  }

  // MARK: - Per-seat deterministic tracks & P2P seed quota

  fun trackAddress(speakerId: String, seq: Int): String? =
    PopopxStageTrackCrypto.deriveTrackAddress(roomRootKey, roomId, speakerId, seq)

  fun sealTrackSegment(speakerId: String, seq: Int, plaintext: ByteArray): ByteArray? =
    PopopxStageTrackCrypto.seal(roomRootKey, roomId, speakerId, seq, plaintext)

  fun openTrackSegment(speakerId: String, seq: Int, envelope: ByteArray): ByteArray? =
    PopopxStageTrackCrypto.open(roomRootKey, roomId, speakerId, seq, envelope)

  fun verifyTrackIntegrity(speakerId: String, seq: Int, envelope: ByteArray): Boolean =
    PopopxStageTrackCrypto.verifyIntegrity(roomRootKey, roomId, speakerId, seq, envelope)

  @Synchronized
  fun putTrackSegment(speakerId: String, seq: Int, envelope: ByteArray): Boolean =
    trackState(speakerId).pool.put(seq, envelope)

  @Synchronized
  fun getTrackSegment(speakerId: String, seq: Int): ByteArray? =
    tracks[speakerId]?.pool?.get(seq)

  @Synchronized
  fun seatSegmentForPeer(speakerId: String, seq: Int): ByteArray? =
    tracks[speakerId]?.pool?.get(seq)

  @Synchronized
  fun recordSeatP2POutcome(speakerId: String, hit: Boolean): Int {
    val state = trackState(speakerId)
    state.outcomes.addLast(hit)
    while (state.outcomes.size > P2P_WINDOW_SAMPLES) state.outcomes.removeFirst()
    val total = state.outcomes.size
    val hitRate = if (total == 0) 0.0 else state.outcomes.count { it }.toDouble() / total.toDouble()
    val fallbackRate = 1.0 - hitRate
    state.lastHitRate = hitRate
    state.lastFallbackRate = fallbackRate
    state.quota.observe(hitRate = hitRate, fallbackRate = fallbackRate)
    return state.quota.quota
  }

  @Synchronized
  fun seatSeedQuota(speakerId: String): Int = tracks[speakerId]?.quota?.quota ?: PopopxSeedQuotaController.TIERS.first()

  @Synchronized
  fun selectSeatSeeds(speakerId: String, candidates: Collection<PopopxPeerCandidate>): List<PopopxPeerCandidate> =
    trackState(speakerId).quota.selectSeeds(candidates)

  private fun trackState(speakerId: String): SeatTrackState = tracks.getOrPut(speakerId) { SeatTrackState() }

  companion object {
    private const val P2P_WINDOW_SAMPLES = 20
    const val STAGE_TRACK_POOL_ENTRIES = 64
    const val STAGE_TRACK_POOL_MAX_BYTES = 8L * 1024L * 1024L
  }
}
