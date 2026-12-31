package chat.popopx.common.live

import chat.popopx.common.crypto.AEAD_NONCE_BYTES
import chat.popopx.common.crypto.aesGcmOpen
import chat.popopx.common.crypto.aesGcmSeal
import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.crypto.ed25519Verify
import chat.popopx.common.crypto.hmacSha256
import chat.popopx.common.crypto.hexEncode
import chat.popopx.common.media.pipeline.PopopxQualityPreset
import chat.popopx.common.tips.PopopxComputeTipDeviceStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

/**
 * Optional transport capability for addressing an uploaded encrypted segment by a deterministic key instead of a
 * server-assigned opaque locator. The current server-side standalone-file API does not offer a caller-chosen
 * address, so only transports that explicitly implement this contract take the index-free path; the room hub keeps
 * the legacy signed-index path as an honest fallback for transports without it.
 */
interface PopopxDeterministicSegmentTransport {
  suspend fun uploadSegmentAt(address: String, ciphertext: ByteArray): String?
  suspend fun downloadSegmentAt(address: String): ByteArray?

  /** True when the address->locator binding is already known and the ciphertext can be fetched immediately. */
  fun hasSegmentAt(address: String): Boolean = false
}

/** Data-plane seam for fetching one encrypted segment from another viewer (or a desktop supernode). */
interface PopopxLivePeerTransport {
  suspend fun fetchSegment(peerId: String, sessionId: String, seq: Int, address: String): ByteArray?

  /** Multi-speaker stage track fetch: same ciphertext tube, scoped by [speakerId]'s own deterministic track. */
  suspend fun fetchStageSegment(
    peerId: String,
    sessionId: String,
    speakerId: String,
    seq: Int,
    address: String,
  ): ByteArray? = fetchSegment(peerId, sessionId, seq, address)
}

/** Transport seam that accepts address->opaque-XFTP-locator hints carried inside sealed room state sync. */
interface PopopxDeterministicLocatorSink {
  fun registerDeterministicLocator(address: String, locator: String)
}

/**
 * Deterministic segment addressing and sealing. Address = hex(HMAC-SHA256(segmentRootKey, liveId UTF-8 || seq[8-byte
 * big-endian])). Every other secret is domain-separated HMAC of the same root, so viewers holding the session root can
 * fetch, verify and decrypt any sequence number from the clock alone with zero per-segment SMP signaling.
 */
object PopopxLiveSegmentCrypto {
  const val SEGMENT_DURATION_MS = 2_000L
  const val INTEGRITY_MAC_BYTES = 32
  private const val AAD_PREFIX = "popopx.live.segment.v2"
  private const val KEY_DOMAIN = "popopx.live.segment.key.v2|"
  private const val NONCE_DOMAIN = "popopx.live.segment.nonce.v2|"
  private const val MAC_DOMAIN = "popopx.live.segment.mac.v2|"

  fun seqMessage(liveId: String, seq: Int): ByteArray {
    val id = liveId.encodeToByteArray()
    val out = ByteArray(id.size + 8)
    id.copyInto(out, 0)
    val value = seq.toLong()
    for (i in 0 until 8) {
      out[id.size + i] = (value ushr (56 - i * 8)).toByte()
    }
    return out
  }

  fun deriveSegmentAddress(segmentRootKey: ByteArray, liveId: String, seq: Int): String? {
    if (segmentRootKey.size != 32 || liveId.isBlank() || seq < 0) return null
    val mac = hmacSha256(segmentRootKey, seqMessage(liveId, seq)) ?: return null
    return hexEncode(mac)
  }

  fun deriveSegmentKey(segmentRootKey: ByteArray, liveId: String, seq: Int): ByteArray? {
    if (segmentRootKey.size != 32 || liveId.isBlank() || seq < 0) return null
    val message = KEY_DOMAIN.encodeToByteArray() + seqMessage(liveId, seq)
    return hmacSha256(segmentRootKey, message)
  }

  fun deriveSegmentNonce(segmentRootKey: ByteArray, liveId: String, seq: Int): ByteArray? {
    if (segmentRootKey.size != 32 || liveId.isBlank() || seq < 0) return null
    val message = NONCE_DOMAIN.encodeToByteArray() + seqMessage(liveId, seq)
    val mac = hmacSha256(segmentRootKey, message) ?: return null
    return mac.copyOfRange(0, AEAD_NONCE_BYTES)
  }

  private fun deriveMacKey(segmentRootKey: ByteArray, liveId: String, seq: Int): ByteArray? {
    if (segmentRootKey.size != 32 || liveId.isBlank() || seq < 0) return null
    val message = MAC_DOMAIN.encodeToByteArray() + seqMessage(liveId, seq)
    return hmacSha256(segmentRootKey, message)
  }

  private fun aad(liveId: String, seq: Int): ByteArray =
    "$AAD_PREFIX|$liveId|$seq".encodeToByteArray()

  fun seal(segmentRootKey: ByteArray, liveId: String, seq: Int, plaintext: ByteArray): ByteArray? {
    if (segmentRootKey.size != 32 || liveId.isBlank() || seq < 0) return null
    val key = deriveSegmentKey(segmentRootKey, liveId, seq) ?: return null
    val nonce = deriveSegmentNonce(segmentRootKey, liveId, seq) ?: return null
    val macKey = deriveMacKey(segmentRootKey, liveId, seq) ?: return null
    val sealed = aesGcmSeal(key, nonce, plaintext, aad(liveId, seq)) ?: return null
    val mac = hmacSha256(macKey, sealed) ?: return null
    return mac + sealed
  }

  fun splitEnvelope(envelope: ByteArray): Pair<ByteArray, ByteArray>? {
    if (envelope.size <= INTEGRITY_MAC_BYTES + 16) return null
    val mac = envelope.copyOfRange(0, INTEGRITY_MAC_BYTES)
    val sealed = envelope.copyOfRange(INTEGRITY_MAC_BYTES, envelope.size)
    return mac to sealed
  }

  private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
    if (a.size != b.size) return false
    var diff = 0
    for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
    return diff == 0
  }

  /** Verifies the envelope MAC before any AES-GCM work; safe to run on peer-supplied bytes. */
  fun verifyIntegrity(segmentRootKey: ByteArray, liveId: String, seq: Int, envelope: ByteArray): Boolean {
    val macKey = deriveMacKey(segmentRootKey, liveId, seq) ?: return false
    val parts = splitEnvelope(envelope) ?: return false
    val expected = hmacSha256(macKey, parts.second) ?: return false
    return constantTimeEquals(parts.first, expected)
  }

  fun open(segmentRootKey: ByteArray, liveId: String, seq: Int, envelope: ByteArray): ByteArray? {
    if (!verifyIntegrity(segmentRootKey, liveId, seq, envelope)) return null
    val parts = splitEnvelope(envelope) ?: return null
    val key = deriveSegmentKey(segmentRootKey, liveId, seq) ?: return null
    val nonce = deriveSegmentNonce(segmentRootKey, liveId, seq) ?: return null
    return aesGcmOpen(key, nonce, parts.second, aad(liveId, seq))
  }
}

/** Clock-driven sequence selection for viewer pull / reconnect fast-forward. */
object PopopxLiveSegmentClock {
  const val RETRY_BACKOFF_MS = 300L
  const val RECONNECT_JUMP_THRESHOLD = 3

  fun latestSeq(epochStartMs: Long, nowMs: Long): Int {
    if (epochStartMs <= 0L || nowMs <= epochStartMs) return 0
    return ((nowMs - epochStartMs) / PopopxLiveSegmentCrypto.SEGMENT_DURATION_MS).toInt().coerceAtLeast(0)
  }

  fun timestampMs(epochStartMs: Long, seq: Int): Long =
    epochStartMs.coerceAtLeast(0L) + seq.coerceAtLeast(0) * PopopxLiveSegmentCrypto.SEGMENT_DURATION_MS

  /**
   * Sequential target while keeping up; if the stream advanced far beyond the next unpulled sequence (reconnect or
   * long stall), jump straight to [latestSeq] to catch up instead of walking every missed segment.
   */
  fun nextTargetSeq(nextSequentialSeq: Int, latestSeq: Int): Int {
    if (latestSeq < 0) return -1
    if (nextSequentialSeq < 0) return latestSeq
    if (latestSeq - nextSequentialSeq > RECONNECT_JUMP_THRESHOLD) return latestSeq
    return nextSequentialSeq.coerceAtMost(latestSeq)
  }

  fun reconnectTargetSeq(epochStartMs: Long, nowMs: Long): Int = latestSeq(epochStartMs, nowMs)
}

/** Viewer-side ring pool of the most recent raw encrypted segments (~3-4 MB cap). */
class PopopxLiveSegmentPool(
  val maxEntries: Int = 10,
  val maxBytes: Long = 4L * 1024L * 1024L,
) {
  private val entries = LinkedHashMap<Int, ByteArray>()

  @Synchronized
  fun put(seq: Int, ciphertext: ByteArray): Boolean {
    if (seq < 0 || ciphertext.isEmpty() || ciphertext.size.toLong() > maxBytes) return false
    entries.remove(seq)
    entries[seq] = ciphertext.copyOf()
    while (entries.size > maxEntries || totalBytes() > maxBytes) {
      val oldest = entries.keys.firstOrNull() ?: break
      entries.remove(oldest)
    }
    return entries.containsKey(seq)
  }

  @Synchronized
  fun get(seq: Int): ByteArray? = entries[seq]?.copyOf()

  @Synchronized
  fun contains(seq: Int): Boolean = entries.containsKey(seq)

  @Synchronized
  fun size(): Int = entries.size

  @Synchronized
  fun totalBytes(): Long = entries.values.sumOf { it.size.toLong() }

  @Synchronized
  fun sequences(): List<Int> = entries.keys.toList()

  @Synchronized
  fun clear() = entries.clear()
}

enum class PopopxPeerNodeKind(val wireValue: String) {
  MAC_NODE("mac_node"),
  WIFI_CHARGING("wifi_charging"),
  WIFI("wifi"),
  CELLULAR("cellular");

  companion object {
    fun fromWire(raw: String?): PopopxPeerNodeKind? = entries.firstOrNull { it.wireValue == raw }
  }
}

@Serializable
data class PopopxLivePeerAdvert(
  val peerId: String,
  val viewerId: String = "",
  val nodeKind: String = PopopxPeerNodeKind.WIFI.wireValue,
  val sameGroupFriend: Boolean = false,
  val canServe: Boolean = true,
  val updatedAtMs: Long = 0L,
)

data class PopopxPeerCandidate(
  val peerId: String,
  val nodeKind: PopopxPeerNodeKind = PopopxPeerNodeKind.WIFI,
  val sameGroupFriend: Boolean = false,
  val canServe: Boolean = true,
  val lastSeenMs: Long = 0L,
) {
  val eligibleForSeed: Boolean get() = canServe && nodeKind != PopopxPeerNodeKind.CELLULAR

  val seedPriority: Int
    get() = when (nodeKind) {
      PopopxPeerNodeKind.MAC_NODE -> 0
      PopopxPeerNodeKind.WIFI_CHARGING -> 1
      PopopxPeerNodeKind.WIFI -> 2
      PopopxPeerNodeKind.CELLULAR -> 99
    }
}

/** Pure priority ordering shared by peer fetch selection and seed election. Cellular is never selected. */
object PopopxPeerRanking {
  fun seedOrder(candidates: Collection<PopopxPeerCandidate>): List<PopopxPeerCandidate> =
    candidates
      .filter { it.eligibleForSeed && it.peerId.isNotBlank() }
      .sortedWith(
        compareBy<PopopxPeerCandidate> { it.seedPriority }
          .thenBy { if (it.sameGroupFriend) 0 else 1 }
          .thenByDescending { it.lastSeenMs }
          .thenBy { it.peerId },
      )
}

enum class PopopxSeedQuotaAction { UNCHANGED, CONVERGED, REBOUNDED }

/**
 * Dynamic seed-viewer quota (100 / 50 / 20). Sustained P2P hit-rate >= 92% with zero fallback stalls converges one
 * tier at a time; a rising fallback ratio (> 8%) or a stall rebounds to at least 50, and severe fallback (>= 20%)
 * rebounds straight to 100 so playback stays smooth.
 */
class PopopxSeedQuotaController(
  initialQuota: Int = 100,
  var autoAdjust: Boolean = true,
) {
  companion object {
    val TIERS = listOf(100, 50, 20)
    const val HEALTHY_HIT_RATE = 0.92
    const val REBOUND_FALLBACK_RATE = 0.08
    const val SEVERE_FALLBACK_RATE = 0.20

    fun nearestTier(value: Int): Int = TIERS.minBy { kotlin.math.abs(it - value) }
  }

  var quota: Int = nearestTier(initialQuota)
    private set

  var lastHitRate: Double = 0.0
    private set
  var lastFallbackRate: Double = 0.0
    private set
  var lastAction: PopopxSeedQuotaAction = PopopxSeedQuotaAction.UNCHANGED
    private set
  var healthyWindows: Int = 0
    private set

  fun observe(hitRate: Double, fallbackRate: Double, stalls: Int = 0): Int {
    val hit = hitRate.coerceIn(0.0, 1.0)
    val fallback = fallbackRate.coerceIn(0.0, 1.0)
    lastHitRate = hit
    lastFallbackRate = fallback
    if (!autoAdjust) {
      lastAction = PopopxSeedQuotaAction.UNCHANGED
      return quota
    }
    if (fallback >= SEVERE_FALLBACK_RATE) {
      healthyWindows = 0
      if (quota != TIERS.first()) {
        quota = TIERS.first()
        lastAction = PopopxSeedQuotaAction.REBOUNDED
      } else {
        lastAction = PopopxSeedQuotaAction.UNCHANGED
      }
      return quota
    }
    if (fallback > REBOUND_FALLBACK_RATE || stalls > 0) {
      healthyWindows = 0
      val floor = if (stalls > 0 && fallback < REBOUND_FALLBACK_RATE) {
        when (quota) {
          TIERS.last() -> TIERS[1]
          else -> quota
        }
      } else {
        maxOf(quota, TIERS[1])
      }
      if (floor > quota) {
        quota = floor
        lastAction = PopopxSeedQuotaAction.REBOUNDED
      } else {
        lastAction = PopopxSeedQuotaAction.UNCHANGED
      }
      return quota
    }
    if (hit >= HEALTHY_HIT_RATE && stalls == 0) {
      healthyWindows += 1
      val next = when (quota) {
        TIERS[0] -> TIERS[1]
        TIERS[1] -> TIERS[2]
        else -> TIERS[2]
      }
      if (next < quota) {
        quota = next
        lastAction = PopopxSeedQuotaAction.CONVERGED
      } else {
        lastAction = PopopxSeedQuotaAction.UNCHANGED
      }
    } else {
      healthyWindows = 0
      lastAction = PopopxSeedQuotaAction.UNCHANGED
    }
    return quota
  }

  fun selectSeeds(candidates: Collection<PopopxPeerCandidate>): List<PopopxPeerCandidate> =
    PopopxPeerRanking.seedOrder(candidates).take(quota)
}

enum class PopopxP2PPauseReason { DISABLED, CELLULAR, LOW_BATTERY }

/** Mobile bandwidth-safety guard: outbound sharing only on Wi-Fi with enabled switch and battery >= 20%. */
data class PopopxLiveP2PGuard(
  val enabled: Boolean,
  val status: PopopxComputeTipDeviceStatus,
) {
  val cellular: Boolean get() = !status.onWifi
  val lowBattery: Boolean get() = status.batteryPercent != null && status.batteryPercent < MIN_BATTERY_PERCENT

  val serveAllowed: Boolean get() = enabled && !cellular && !lowBattery

  val pauseReason: PopopxP2PPauseReason?
    get() = when {
      !enabled -> PopopxP2PPauseReason.DISABLED
      cellular -> PopopxP2PPauseReason.CELLULAR
      lowBattery -> PopopxP2PPauseReason.LOW_BATTERY
      else -> null
    }

  companion object {
    const val MIN_BATTERY_PERCENT = 20
  }
}

/** Validated data plane for openViewerSegmentSuspend -> P2P peers first, then XFTP fallback. */
object PopopxLiveP2PFetch {
  const val PEER_TIMEOUT_MS = 65_000L
  const val MAX_PARALLEL_PEERS = 3
  const val MAX_SMP_RESPONSE_BYTES = 96_000L
  private const val SMP_CARRIER_OVERHEAD_PERCENT = 135L

  fun estimatedSegmentBytes(
    videoBitrateBps: Int,
    audioBitrateBps: Int,
    segmentMs: Long = PopopxLiveSegmentCrypto.SEGMENT_DURATION_MS,
  ): Long {
    val totalBps = videoBitrateBps.coerceAtLeast(0).toLong() + audioBitrateBps.coerceAtLeast(0).toLong()
    return (totalBps * segmentMs + 7_999L) / 8_000L
  }

  /**
   * SMP group carrier delivers one message every couple of seconds, so only small lanes (240p stage PiP, 24 kbps
   * voice) can complete within the P2P fetch window; larger lanes skip P2P and pull deterministic XFTP directly.
   */
  fun fitsSmpCarrier(videoBitrateBps: Int, audioBitrateBps: Int): Boolean =
    fitsSmpCarrier(videoBitrateBps, audioBitrateBps, PopopxLiveSegmentCrypto.SEGMENT_DURATION_MS)

  fun fitsSmpCarrier(
    videoBitrateBps: Int,
    audioBitrateBps: Int,
    segmentMs: Long,
  ): Boolean {
    val estimate = estimatedSegmentBytes(videoBitrateBps, audioBitrateBps, segmentMs)
    return estimate * SMP_CARRIER_OVERHEAD_PERCENT / 100L <= MAX_SMP_RESPONSE_BYTES
  }

  suspend fun fetchFirstValid(
    peerTransport: PopopxLivePeerTransport,
    peers: List<PopopxPeerCandidate>,
    sessionId: String,
    seq: Int,
    address: String,
    timeoutMs: Long = PEER_TIMEOUT_MS,
    validate: (ByteArray) -> Boolean,
  ): ByteArray? = fetchFirstValidWith(peers, validate, timeoutMs) { peerId ->
    peerTransport.fetchSegment(peerId, sessionId, seq, address)
  }

  /** Multi-speaker stage variant: requests the speaker's own deterministic track from parallel peers. */
  suspend fun fetchFirstValidStage(
    peerTransport: PopopxLivePeerTransport,
    peers: List<PopopxPeerCandidate>,
    sessionId: String,
    speakerId: String,
    seq: Int,
    address: String,
    timeoutMs: Long = PEER_TIMEOUT_MS,
    validate: (ByteArray) -> Boolean,
  ): ByteArray? = fetchFirstValidWith(peers, validate, timeoutMs) { peerId ->
    peerTransport.fetchStageSegment(peerId, sessionId, speakerId, seq, address)
  }

  private suspend fun fetchFirstValidWith(
    peers: List<PopopxPeerCandidate>,
    validate: (ByteArray) -> Boolean,
    timeoutMs: Long,
    fetch: suspend (peerId: String) -> ByteArray?,
  ): ByteArray? {
    if (peers.isEmpty()) return null
    val candidates = peers.take(MAX_PARALLEL_PEERS)
    return try {
      withTimeoutOrNull(timeoutMs) {
        coroutineScope {
          val results = Channel<ByteArray?>(Channel.UNLIMITED)
          val jobs = candidates.map { peer ->
            launch {
              val bytes = try {
                fetch(peer.peerId)
              } catch (e: CancellationException) {
                throw e
              } catch (_: Throwable) {
                null
              }
              results.send(bytes?.takeIf { runCatching { validate(it) }.getOrDefault(false) })
            }
          }
          var received = 0
          var first: ByteArray? = null
          while (received < candidates.size) {
            val candidate = results.receive()
            received += 1
            if (candidate != null) {
              first = candidate
              break
            }
          }
          if (first != null) jobs.forEach { it.cancel() }
          first
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Throwable) {
      null
    }
  }
}

@Serializable
data class PopopxPeerServeReceipt(
  val receiptId: String,
  val sessionId: String,
  val seq: Int,
  val bytes: Long,
  val senderPeerId: String,
  val receiverPeerId: String,
  val createdAtMs: Long,
  val receiverPublicKey: String = "",
  val signature: String = "",
) {
  fun canonical(): ByteArray = buildString {
    append("popopx.live.p2p_receipt.v1|")
    append(receiptId).append('|')
    append(sessionId).append('|')
    append(seq).append('|')
    append(bytes).append('|')
    append(senderPeerId).append('|')
    append(receiverPeerId).append('|')
    append(createdAtMs).append('|')
    append(receiverPublicKey)
  }.encodeToByteArray()

  fun verify(): Boolean {
    if (receiptId.isBlank() || sessionId.isBlank() || bytes <= 0L || receiverPublicKey.isBlank()) return false
    val publicKey = base64UrlDecode(receiverPublicKey) ?: return false
    val sig = base64UrlDecode(signature) ?: return false
    return ed25519Verify(publicKey, canonical(), sig)
  }

  companion object {
    fun sign(
      receiptId: String,
      sessionId: String,
      seq: Int,
      bytes: Long,
      senderPeerId: String,
      receiverPeerId: String,
      createdAtMs: Long,
      receiverPrivateKey: ByteArray,
      receiverPublicKey: ByteArray,
    ): PopopxPeerServeReceipt? {
      val unsigned = PopopxPeerServeReceipt(
        receiptId = receiptId,
        sessionId = sessionId,
        seq = seq,
        bytes = bytes,
        senderPeerId = senderPeerId,
        receiverPeerId = receiverPeerId,
        createdAtMs = createdAtMs,
        receiverPublicKey = base64UrlEncode(receiverPublicKey),
      )
      val sig = ed25519Sign(receiverPrivateKey, unsigned.canonical()) ?: return null
      return unsigned.copy(signature = base64UrlEncode(sig))
    }
  }
}

/** Adaptive 480p/720p/1080p selector: pressure downgrades to 480p, relief restores the preferred preset. */
class PopopxLiveQualityController(
  val preferred: PopopxQualityPreset = PopopxQualityPreset.default,
  private val recoveryHoldMs: Long = RECOVERY_HOLD_MS,
) {
  companion object {
    const val HIGH_CONCURRENCY_VIEWER_THRESHOLD = 100
    const val CONGESTION_QUEUE_DELAY_MS = 600L
    const val CONGESTION_LOSS_RATE = 0.05
    const val HIGH_FALLBACK_RATE = 0.20
    const val RECOVERY_HOLD_MS = 10_000L
  }

  var effective: PopopxQualityPreset = preferred
    private set
  var lastPressureAtMs: Long? = null
    private set

  fun observe(
    viewerCount: Int,
    queueDelayMs: Long,
    packetLossRate: Double,
    fallbackRate: Double = 0.0,
    atMs: Long = 0L,
  ): PopopxQualityPreset {
    val pressure =
      viewerCount > HIGH_CONCURRENCY_VIEWER_THRESHOLD ||
        queueDelayMs >= CONGESTION_QUEUE_DELAY_MS ||
        packetLossRate >= CONGESTION_LOSS_RATE ||
        fallbackRate >= HIGH_FALLBACK_RATE
    if (pressure) {
      lastPressureAtMs = atMs
      if (effective != PopopxQualityPreset.SMOOTH_480P) effective = PopopxQualityPreset.SMOOTH_480P
      return effective
    }
    if (effective != preferred) {
      val since = lastPressureAtMs
      if (since == null || atMs - since >= recoveryHoldMs) {
        effective = preferred
      }
    }
    return effective
  }
}
