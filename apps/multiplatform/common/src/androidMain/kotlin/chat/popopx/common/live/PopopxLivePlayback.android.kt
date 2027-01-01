package chat.popopx.common.live

import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaCodecList
import android.media.PlaybackParams
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import chat.popopx.common.platform.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

private const val PXL_KIND_VIDEO = 1
private const val PXL_KIND_AUDIO = 2
private const val PXL_KIND_VIDEO_CONFIG = 3
private const val PXL_KIND_AUDIO_CONFIG = 4

private data class PxlPacket(val kind: Int, val flags: Int, val ptsUs: Long, val data: ByteArray)

private object Pxl1Parser {
  fun parse(bytes: ByteArray): List<PxlPacket> {
    if (bytes.size < 4 || bytes[0] != 0x50.toByte() || bytes[1] != 0x58.toByte() ||
      bytes[2] != 0x4C.toByte() || bytes[3] != 0x31.toByte()
    ) return emptyList()
    val out = ArrayList<PxlPacket>()
    var offset = 4
    while (offset + 14 <= bytes.size) {
      val kind = bytes[offset].toInt() and 0xFF
      val flags = bytes[offset + 1].toInt() and 0xFF
      val length = ((bytes[offset + 2].toInt() and 0xFF) shl 24) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 4].toInt() and 0xFF) shl 8) or
        (bytes[offset + 5].toInt() and 0xFF)
      var pts = 0L
      for (i in 0 until 8) {
        pts = (pts shl 8) or (bytes[offset + 6 + i].toLong() and 0xFF)
      }
      val start = offset + 14
      if (length < 0 || start + length > bytes.size) break
      if (length > 0) out.add(PxlPacket(kind, flags, pts, bytes.copyOfRange(start, start + length)))
      offset = start + length
    }
    return out
  }
}

/** Minimal H.264 SPS width/height reader; MediaCodec needs dimensions before CSD is attached on some devices. */
private object SpsSize {
  fun fromConfig(config: ByteArray): Pair<Int, Int>? {
    val sps = findNal(config, 7) ?: return null
    return runCatching { parse(sps) }.getOrNull()
  }

  private fun findNal(bytes: ByteArray, nalType: Int): ByteArray? {
    var i = 0
    while (i + 3 < bytes.size) {
      val startLen = when {
        bytes[i].toInt() == 0 && bytes[i + 1].toInt() == 0 && bytes[i + 2].toInt() == 1 -> 3
        i + 4 < bytes.size && bytes[i].toInt() == 0 && bytes[i + 1].toInt() == 0 && bytes[i + 2].toInt() == 0 && bytes[i + 3].toInt() == 1 -> 4
        else -> 0
      }
      if (startLen == 0) {
        i += 1
        continue
      }
      val header = i + startLen
      if (header >= bytes.size) return null
      val type = bytes[header].toInt() and 0x1F
      var end = header + 1
      while (end + 2 < bytes.size) {
        if (bytes[end].toInt() == 0 && bytes[end + 1].toInt() == 0 &&
          (bytes[end + 2].toInt() == 1 || (end + 3 < bytes.size && bytes[end + 2].toInt() == 0 && bytes[end + 3].toInt() == 1))
        ) break
        end += 1
      }
      if (end + 2 >= bytes.size) end = bytes.size
      if (type == nalType) {
        val raw = bytes.copyOfRange(header + 1, end)
        val rbsp = ArrayList<Byte>(raw.size)
        var zeros = 0
        for (b in raw) {
          if (zeros >= 2 && b.toInt() == 3) {
            zeros = 0
            continue
          }
          rbsp.add(b)
          zeros = if (b.toInt() == 0) zeros + 1 else 0
        }
        return rbsp.toByteArray()
      }
      i = end
    }
    return null
  }

  private class BitReader(val data: ByteArray) {
    var pos = 0
    fun bit(): Int {
      val byteIndex = pos / 8
      if (byteIndex >= data.size) return 0
      val bit = (data[byteIndex].toInt() shr (7 - (pos % 8))) and 1
      pos += 1
      return bit
    }
    fun bits(n: Int): Int {
      var value = 0
      repeat(n) { value = (value shl 1) or bit() }
      return value
    }
    fun ue(): Int {
      var zeros = 0
      while (bit() == 0 && zeros < 32) zeros += 1
      if (zeros == 0) return 0
      val suffix = bits(zeros)
      return ((1 shl zeros) - 1) + suffix
    }
    fun se(): Int {
      val v = ue()
      return if (v % 2 == 0) -(v / 2) else (v + 1) / 2
    }
  }

  private fun parse(rbsp: ByteArray): Pair<Int, Int>? {
    val r = BitReader(rbsp)
    val profile = r.bits(8)
    r.bits(8)
    r.bits(8)
    r.ue()
    val high = profile in setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)
    if (high) {
      val chroma = r.ue()
      if (chroma == 3) r.bit()
      r.ue()
      r.ue()
      r.bit()
      if (r.bit() == 1) {
        val count = if (chroma != 3) 8 else 12
        for (i in 0 until count) {
          if (r.bit() == 1) {
            val size = if (i < 6) 16 else 64
            var last = 8
            var next = 8
            for (j in 0 until size) {
              if (next != 0) next = (last + r.se() + 256) % 256
              last = if (next == 0) last else next
            }
          }
        }
      }
    }
    r.ue()
    val pocType = r.ue()
    if (pocType == 0) {
      r.ue()
    } else if (pocType == 1) {
      r.bit()
      r.se()
      r.se()
      val cycle = r.ue()
      repeat(cycle) { r.se() }
    }
    r.ue()
    r.bit()
    val widthMbs = r.ue() + 1
    val heightMapUnits = r.ue() + 1
    val frameMbsOnly = r.bit()
    if (frameMbsOnly == 0) r.bit()
    r.bit()
    var cropLeft = 0
    var cropRight = 0
    var cropTop = 0
    var cropBottom = 0
    if (r.bit() == 1) {
      cropLeft = r.ue()
      cropRight = r.ue()
      cropTop = r.ue()
      cropBottom = r.ue()
    }
    val width = widthMbs * 16 - (cropLeft + cropRight) * 2
    val height = (2 - frameMbsOnly) * heightMapUnits * 16 - (cropTop + cropBottom) * 2
    return if (width > 0 && height > 0) width to height else null
  }
}

private const val PXL_FLAG_KEY_FRAME = 1
private const val AUDIO_RATE = 48_000
private const val AUDIO_CHANNELS = 1
private const val MAX_VIDEO_PACKETS = 420
private const val MAX_AUDIO_PACKETS = 900
private const val VIDEO_FRAME_DROP_LATE_US = 240_000L
private const val AUDIO_MASTER_WAIT_NS = 500_000_000L
private const val STARVATION_GRACE_MS = 130L
private const val LOG_TAG = "POPOPX_LIVE"

private class Pxl1Player {
  private data class AudioAnchor(val startFrame: Long, val ptsUs: Long)

  private val lock = Object()
  private val stopped = AtomicBoolean(false)
  private val videoConfigs = ArrayList<ByteArray>()
  private var videoConfigGeneration = 0
  private val videoQueue = ArrayDeque<PxlPacket>()
  private val audioQueue = ArrayDeque<PxlPacket>()
  private var audioConfig: ByteArray? = null
  private var audioConfigGeneration = 0
  private var surface: Surface? = null
  private var videoDecoder: MediaCodec? = null
  private var videoDecoderName: String = ""
  private var audioDecoder: MediaCodec? = null
  private var audioTrack: AudioTrack? = null
  private var audioConfigured = false

  private val jitter = PopopxAdaptiveJitterBuffer()
  private val fedSegmentEnds = ArrayDeque<Long>()
  private var lastFedEndUs = -1L
  private var lastFedStartUs = -1L
  private var latestLivePtsUs = -1L
  private var lastKeyFramePtsUs = -1L
  private var dropVideoBeforePtsUs = -1L
  private var dropAudioBeforePtsUs = -1L
  private var videoSkipFlushRequested = false
  private var audioSkipFlushRequested = false
  private var handledSkipCutoffPtsUs = -1L
  private var audioStreamPresent = false
  private var videoPacketsSeen = false

  private var playbackPtsUs = 0L
  private var hasPlaybackPts = false
  private var lastRenderedPtsUs = -1L
  private var lastDisplayedPtsUs = -1L
  private var renderEnabled = true
  private var needsPrefill = true
  private var prefillReachedAtMs = 0L
  private var zeroBufferSinceMs = 0L
  private var catchingUp = false
  private var speedRequested = 1.0f
  private var lastControlAtMs = 0L
  private var lastStatsAtMs = 0L

  private var audioHeadBase = 0L
  private var audioFramesWritten = 0L
  private val audioAnchors = ArrayDeque<AudioAnchor>()
  private var audioPendingPcm: ByteArray? = null
  private var audioPendingOffset = 0
  private var audioPendingPtsUs = 0L
  private var appliedAudioSpeed = 1.0f
  private var audioSpeedInitialized = false

  // Video-only pacing state, owned by the video thread.
  private var wallBaseNs = 0L
  private var wallBasePtsUs = 0L
  private var hasWallBase = false
  private var waitingAudioSinceNs = 0L

  // Stats.
  private var segmentsFed = 0
  private var framesRendered = 0
  private var framesDropped = 0
  private var audioChunks = 0
  private var skipCount = 0
  private var lastLoggedLagMs = 0L
  @Volatile private var softwareDecode = false
  private var decodeLatencyEmaMs = -1L
  private var awaitSoftwareIdr = false
  private var awaitSoftwareIdrAfterPtsUs = 0L
  private var lastSoftwareIdrSkipAtMs = 0L

  private val videoThread = Thread({ videoLoop() }, "popopx-live-video").apply { isDaemon = true; start() }
  private val audioThread = Thread({ audioLoop() }, "popopx-live-audio").apply { isDaemon = true; start() }

  fun setSurface(value: Surface?) {
    synchronized(lock) {
      surface = value
      lock.notifyAll()
    }
  }

  fun feed(segment: ByteArray) {
    val packets = Pxl1Parser.parse(segment)
    if (packets.isEmpty()) return
    val arrivalMs = SystemClock.elapsedRealtime()
    synchronized(lock) {
      if (stopped.get()) return
      // Config packets carry PTS 0; only media PTS participate in clock/discontinuity calculations.
      val media = packets.filter { it.kind == PXL_KIND_VIDEO || it.kind == PXL_KIND_AUDIO }
      val firstPts = media.minOfOrNull { it.ptsUs } ?: -1L
      val maxPts = media.maxOfOrNull { it.ptsUs } ?: -1L
      var hasMedia = false
      var keyPts = -1L
      // A large forward PTS jump means the viewer skipped missing segments: align to the new IDR instead of replaying
      // stale queued media from the abandoned timeline.
      val discontinuity = lastFedEndUs > 0L && firstPts > lastFedEndUs + 250_000L
      if (discontinuity) {
        awaitSoftwareIdr = false
        awaitSoftwareIdrAfterPtsUs = 0L
        requestSkipLocked(firstPts, arrivalMs, reason = "discontinuity")
      }
      val oldTarget = jitter.targetSegments
      val newTarget = jitter.observeArrival(arrivalMs, PopopxLiveSegmentCrypto.SEGMENT_DURATION_MS, lostSegments = 0)
      if (newTarget > oldTarget) {
        Log.i(LOG_TAG, "jitter_buffer target=$newTarget")
      }
      for (p in packets) {
        when (p.kind) {
          PXL_KIND_VIDEO_CONFIG -> {
            if (videoConfigs.none { it.contentEquals(p.data) }) {
              if (videoConfigs.size >= 4) videoConfigs.removeAt(0)
              videoConfigs.add(p.data)
              videoConfigGeneration += 1
            }
          }
          PXL_KIND_AUDIO_CONFIG -> {
            if (audioConfig == null) {
              audioConfig = p.data
              audioConfigGeneration += 1
            }
            audioStreamPresent = true
          }
          PXL_KIND_VIDEO -> {
            hasMedia = true
            videoPacketsSeen = true
            if (p.ptsUs > latestLivePtsUs) latestLivePtsUs = p.ptsUs
            val isKeyFrame = (p.flags and PXL_FLAG_KEY_FRAME) != 0
            if (isKeyFrame && p.ptsUs > keyPts) keyPts = p.ptsUs
            if (awaitSoftwareIdr) {
              if (isKeyFrame && p.ptsUs >= awaitSoftwareIdrAfterPtsUs) {
                awaitSoftwareIdr = false
                awaitSoftwareIdrAfterPtsUs = 0L
                requestSkipLocked(p.ptsUs, arrivalMs, reason = "software_idr")
                Log.i(LOG_TAG, "software_idr_resume pts_us=${p.ptsUs} mode=single")
                videoQueue.addLast(p)
                while (videoQueue.size > MAX_VIDEO_PACKETS) {
                  videoQueue.removeFirst()
                  framesDropped += 1
                }
              } else {
                framesDropped += 1
              }
            } else if (dropVideoBeforePtsUs > 0L && p.ptsUs < dropVideoBeforePtsUs) {
              framesDropped += 1
            } else {
              videoQueue.addLast(p)
              while (videoQueue.size > MAX_VIDEO_PACKETS) {
                videoQueue.removeFirst()
                framesDropped += 1
              }
            }
          }
          PXL_KIND_AUDIO -> {
            hasMedia = true
            audioStreamPresent = true
            if (p.ptsUs > latestLivePtsUs) latestLivePtsUs = p.ptsUs
            if (dropAudioBeforePtsUs > 0L && p.ptsUs < dropAudioBeforePtsUs) {
              // stale audio skipped with the video timeline
            } else {
              audioQueue.addLast(p)
              while (audioQueue.size > MAX_AUDIO_PACKETS) audioQueue.removeFirst()
            }
          }
        }
      }
      if (keyPts > 0L) lastKeyFramePtsUs = maxOf(lastKeyFramePtsUs, keyPts)
      if (firstPts > 0L) lastFedStartUs = firstPts
      if (maxPts > lastFedEndUs) lastFedEndUs = maxPts
      if (hasMedia) {
        fedSegmentEnds.addLast(maxPts)
        while (fedSegmentEnds.size > 32) fedSegmentEnds.removeFirst()
        segmentsFed += 1
        if (newTarget > oldTarget && !needsPrefill) {
          // Network fluctuation detected: pause briefly and build a two-segment cushion before resuming.
          needsPrefill = true
          renderEnabled = false
          prefillReachedAtMs = 0L
          Log.i(LOG_TAG, "jitter_buffer expand target=$newTarget")
        }
      }
      lock.notifyAll()
    }
  }

  fun release() {
    if (!stopped.compareAndSet(false, true)) return
    synchronized(lock) {
      lock.notifyAll()
    }
    runCatching { videoThread.interrupt() }
    runCatching { audioThread.interrupt() }
    runCatching { videoThread.join(800L) }
    runCatching { audioThread.join(800L) }
    synchronized(lock) {
      releaseVideoDecoderLocked()
      runCatching { audioDecoder?.stop() }
      runCatching { audioDecoder?.release() }
      audioDecoder = null
      audioConfigured = false
      audioPendingPcm = null
      audioAnchors.clear()
      runCatching { audioTrack?.pause() }
      runCatching { audioTrack?.flush() }
      runCatching { audioTrack?.release() }
      audioTrack = null
      lock.notifyAll()
    }
  }

  private fun releaseVideoDecoderLocked() {
    runCatching { videoDecoder?.stop() }
    runCatching { videoDecoder?.release() }
    videoDecoder = null
  }

  private fun buildVideoFormat(configs: List<ByteArray>): MediaFormat {
    val mime = MediaFormat.MIMETYPE_VIDEO_AVC
    val size = configs.firstNotNullOfOrNull { SpsSize.fromConfig(it) } ?: (1280 to 720)
    val format = MediaFormat.createVideoFormat(mime, size.first, size.second)
    configs.take(3).forEachIndexed { index, config ->
      format.setByteBuffer("csd-$index", ByteBuffer.wrap(config))
    }
    return format
  }

  private fun selectHardwareVideoDecoder(mime: String): String {
    val infos = runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos }.getOrNull() ?: return ""
    for (info in infos) {
      if (info.isEncoder) continue
      val supports = runCatching { info.supportedTypes.any { it.equals(mime, ignoreCase = true) } }.getOrDefault(false)
      if (!supports) continue
      val name = info.name
      if (name.isNullOrBlank()) continue
      val lower = name.lowercase()
      if (lower.contains("google") || lower.contains("software") || lower.startsWith("c2.android") || lower.contains(".sw.")) {
        continue
      }
      return name
    }
    return ""
  }

  private fun detectQemuTraits(): Pair<Boolean, Boolean> {
    val hardware = (Build.HARDWARE ?: "").lowercase()
    val product = (Build.PRODUCT ?: "").lowercase()
    val model = (Build.MODEL ?: "").lowercase()
    val sysQemu = runCatching {
      val properties = Class.forName("android.os.SystemProperties")
      val get = properties.getMethod("get", String::class.java)
      val kernelQemu = get.invoke(null, "ro.kernel.qemu") as? String
      val bootQemu = get.invoke(null, "ro.boot.qemu") as? String
      kernelQemu == "1" || bootQemu == "1"
    }.getOrDefault(false)
    val goldfish = hardware.contains("goldfish") ||
      hardware.contains("ranchu") ||
      product.contains("sdk_gphone") ||
      model.contains("sdk_gphone") ||
      model.contains("emulator")
    return sysQemu to goldfish
  }

  private fun isCodecHardwareAccelerated(name: String): Boolean {
    val infos = runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos }.getOrNull()
    val info = infos?.firstOrNull { it.name == name }
    if (info != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      return runCatching { info.isHardwareAccelerated }.getOrDefault(false)
    }
    val lower = name.lowercase()
    return !(lower.contains("software") || lower.startsWith("c2.android") || lower.contains(".sw.") ||
      lower.contains("goldfish") || lower.contains("ranchu") || lower.contains("google"))
  }

  private fun createAndConfigureVideoDecoder(configs: List<ByteArray>, theSurface: Surface): MediaCodec? {
    val mime = MediaFormat.MIMETYPE_VIDEO_AVC
    val format = buildVideoFormat(configs)
    val preferred = selectHardwareVideoDecoder(mime)
    val candidates = ArrayList<String?>()
    if (preferred.isNotBlank()) candidates.add(preferred)
    candidates.add(null)
    val (qemu, goldfish) = detectQemuTraits()
    for (candidate in candidates) {
      val codec = runCatching {
        if (candidate != null) MediaCodec.createByCodecName(candidate) else MediaCodec.createDecoderByType(mime)
      }.getOrNull() ?: continue
      val configured = runCatching {
        codec.configure(format, theSurface, null, 0)
        codec.start()
        true
      }.getOrDefault(false)
      if (configured) {
        val name = runCatching { codec.name }.getOrDefault(candidate ?: "unknown")
        val width = runCatching { format.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(0)
        val height = runCatching { format.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(0)
        val hardwareAccelerated = isCodecHardwareAccelerated(name)
        val software = PopopxLiveSoftwareDecodePolicy.isSoftwareDecodeEnvironment(
          hardwareAccelerated = hardwareAccelerated,
          qemu = qemu,
          goldfish = goldfish,
        )
        synchronized(lock) {
          softwareDecode = software
          decodeLatencyEmaMs = -1L
          awaitSoftwareIdr = false
          awaitSoftwareIdrAfterPtsUs = 0L
        }
        Log.i(
          LOG_TAG,
          "video_decoder_created name=$name size=${width}x$height " +
            "hardware=${if (hardwareAccelerated) 1 else 0} qemu=${if (qemu) 1 else 0} " +
            "goldfish=${if (goldfish) 1 else 0} software_decode=${if (software) 1 else 0}",
        )
        return codec
      }
      runCatching { codec.release() }
    }
    Log.w(LOG_TAG, "video_decoder_create_failed")
    return null
  }

  private fun videoLoop() {
    val info = MediaCodec.BufferInfo()
    var attachedSurface: Surface? = null
    var attachedCodec: MediaCodec? = null
    var appliedGeneration = -1
    val pendingOutputs = ArrayDeque<Pair<Int, Long>>()
    var pendingInput: PxlPacket? = null
    val decodeSubmittedAt = ArrayDeque<Pair<Long, Long>>()
    fun releasePendingOutputs(target: MediaCodec?) {
      while (pendingOutputs.isNotEmpty()) {
        val index = pendingOutputs.removeFirst().first
        if (target != null) runCatching { target.releaseOutputBuffer(index, false) }
      }
    }
    while (!stopped.get()) {
      val nowMs = SystemClock.elapsedRealtime()
      updatePlaybackControl(nowMs)
      var didWork = false

      var currentSurface: Surface? = null
      var codec: MediaCodec? = null
      var gateOpen = false
      var flushRequested = false
      var configGeneration = 0
      var configSnapshot: List<ByteArray> = emptyList()
      var dropBefore = -1L
      var audioStream = false
      synchronized(lock) {
        currentSurface = surface
        codec = videoDecoder
        gateOpen = renderEnabled
        if (videoSkipFlushRequested) {
          videoSkipFlushRequested = false
          flushRequested = true
        }
        configGeneration = videoConfigGeneration
        configSnapshot = videoConfigs.toList()
        dropBefore = dropVideoBeforePtsUs
        audioStream = audioStreamPresent
      }

      if (currentSurface == null) {
        if (codec != null) {
          releasePendingOutputs(codec)
          synchronized(lock) { releaseVideoDecoderLocked() }
          attachedCodec = null
          attachedSurface = null
          appliedGeneration = -1
          decodeSubmittedAt.clear()
        }
        if (pendingInput != null && dropBefore > 0L && pendingInput!!.ptsUs < dropBefore) pendingInput = null
        hasWallBase = false
        waitingAudioSinceNs = 0L
        waitLock(5L)
        continue
      }

      if (codec == null) {
        if (configSnapshot.isEmpty()) {
          waitLock(5L)
          continue
        }
        val created = createAndConfigureVideoDecoder(configSnapshot, currentSurface)
        if (created == null) {
          waitLock(20L)
          continue
        }
        var assigned = false
        synchronized(lock) {
          if (stopped.get()) {
            // release outside below
          } else {
            videoDecoder = created
            videoDecoderName = runCatching { created.name }.getOrDefault("unknown")
            assigned = true
          }
        }
        if (!assigned) {
          runCatching { created.release() }
          continue
        }
        codec = created
        attachedCodec = created
        attachedSurface = currentSurface
        appliedGeneration = configGeneration
        releasePendingOutputs(codec)
        pendingInput = null
        hasWallBase = false
        waitingAudioSinceNs = 0L
      } else {
        if (attachedCodec !== codec || attachedSurface !== currentSurface) {
          releasePendingOutputs(codec)
          synchronized(lock) { releaseVideoDecoderLocked() }
          attachedCodec = null
          attachedSurface = null
          appliedGeneration = -1
          hasWallBase = false
          waitingAudioSinceNs = 0L
          decodeSubmittedAt.clear()
          waitLock(5L)
          continue
        }
        if (configGeneration != appliedGeneration && configSnapshot.isNotEmpty()) {
          releasePendingOutputs(codec)
          val ok = runCatching {
            codec.stop()
            codec.configure(buildVideoFormat(configSnapshot), currentSurface, null, 0)
            codec.start()
            true
          }.getOrDefault(false)
          if (ok) {
            appliedGeneration = configGeneration
            attachedSurface = currentSurface
            attachedCodec = codec
            pendingInput = null
            hasWallBase = false
            decodeSubmittedAt.clear()
            Log.i(LOG_TAG, "video_decoder_reconfigured generation=$configGeneration")
          } else {
            synchronized(lock) { releaseVideoDecoderLocked() }
            attachedCodec = null
            attachedSurface = null
            appliedGeneration = -1
            hasWallBase = false
            waitLock(10L)
            continue
          }
        }
      }

      val activeCodec = codec ?: continue
      if (flushRequested) {
        releasePendingOutputs(activeCodec)
        val flushed = runCatching {
          activeCodec.flush()
          activeCodec.start()
          true
        }.getOrDefault(false)
        if (flushed) {
          hasWallBase = false
          waitingAudioSinceNs = 0L
          decodeSubmittedAt.clear()
          Log.i(LOG_TAG, "video_decoder_flushed")
        } else {
          synchronized(lock) { releaseVideoDecoderLocked() }
          attachedCodec = null
          attachedSurface = null
          appliedGeneration = -1
          hasWallBase = false
          waitLock(10L)
          continue
        }
      }

      if (!gateOpen) {
        hasWallBase = false
        waitingAudioSinceNs = 0L
        waitLock(5L)
        continue
      }

      if (pendingInput != null && dropBefore > 0L && pendingInput!!.ptsUs < dropBefore) {
        pendingInput = null
        synchronized(lock) { framesDropped += 1 }
      }

      // Render or hold the oldest decoded output; decoder outputs are drained immediately so timing samples
      // measure codec latency rather than render-clock pacing.
      var firstRenderedPts = -1L
      pendingOutputs.firstOrNull()?.let { head ->
        val pendingIndex = head.first
        val pendingPtsUs = head.second
        if (dropBefore > 0L && pendingPtsUs < dropBefore) {
          runCatching { activeCodec.releaseOutputBuffer(pendingIndex, false) }
          synchronized(lock) { framesDropped += 1 }
          pendingOutputs.removeFirst()
          didWork = true
        } else {
          when (decideVideoRender(pendingPtsUs, audioStream)) {
            RENDER_NOW -> {
              val released = runCatching { activeCodec.releaseOutputBuffer(pendingIndex, true); true }.getOrDefault(false)
              if (released) {
                synchronized(lock) {
                  if (framesRendered == 0) firstRenderedPts = pendingPtsUs
                  framesRendered += 1
                  lastRenderedPtsUs = pendingPtsUs
                  lastDisplayedPtsUs = pendingPtsUs
                  playbackPtsUs = maxOf(playbackPtsUs, pendingPtsUs)
                  hasPlaybackPts = true
                }
              }
              pendingOutputs.removeFirst()
              didWork = true
            }
            RENDER_DROP_LATE -> {
              runCatching { activeCodec.releaseOutputBuffer(pendingIndex, false) }
              synchronized(lock) { framesDropped += 1 }
              pendingOutputs.removeFirst()
              didWork = true
            }
            else -> Unit
          }
        }
      }
      if (firstRenderedPts > 0L) {
        val e2eMs = (System.currentTimeMillis() - firstRenderedPts / 1_000L).coerceAtLeast(0L)
        Log.i(LOG_TAG, "playback_first_frame pts_us=$firstRenderedPts e2e_ms=$e2eMs audio_stream=${if (audioStream) 1 else 0}")
      }

      // Feed one video packet (unless gated or waiting for output space).
      if (pendingInput == null) {
        pendingInput = synchronized(lock) { takeVideoPacketLocked() }
      }
      val packetForInput = pendingInput
      if (packetForInput != null) {
        val inputIndex = runCatching { activeCodec.dequeueInputBuffer(0L) }.getOrDefault(-1)
        if (inputIndex >= 0) {
          val input = runCatching { activeCodec.getInputBuffer(inputIndex) }.getOrNull()
          if (input != null && input.capacity() >= packetForInput.data.size) {
            input.clear()
            input.put(packetForInput.data)
            val queued = runCatching {
              activeCodec.queueInputBuffer(inputIndex, 0, packetForInput.data.size, packetForInput.ptsUs, 0)
              true
            }.getOrDefault(false)
            if (queued) {
              pendingInput = null
              decodeSubmittedAt.addLast(packetForInput.ptsUs to SystemClock.elapsedRealtime())
              while (decodeSubmittedAt.size > 64) decodeSubmittedAt.removeFirst()
            } else {
              runCatching { activeCodec.queueInputBuffer(inputIndex, 0, 0, packetForInput.ptsUs, 0) }
              pendingInput = null
              synchronized(lock) { framesDropped += 1 }
            }
          } else {
            runCatching { activeCodec.queueInputBuffer(inputIndex, 0, 0, packetForInput.ptsUs, 0) }
            pendingInput = null
            synchronized(lock) { framesDropped += 1 }
          }
          didWork = true
        }
      }

      var drained = 0
      while (drained < 8) {
        var outIndex = runCatching { activeCodec.dequeueOutputBuffer(info, 0L) }
          .getOrDefault(MediaCodec.INFO_TRY_AGAIN_LATER)
        if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
          outIndex = runCatching { activeCodec.dequeueOutputBuffer(info, 0L) }
            .getOrDefault(MediaCodec.INFO_TRY_AGAIN_LATER)
        }
        if (outIndex < 0) break
        drained += 1
        val pts = info.presentationTimeUs
        val sampleAtMs = SystemClock.elapsedRealtime()
        while (decodeSubmittedAt.isNotEmpty() && decodeSubmittedAt.first().first < pts) {
          decodeSubmittedAt.removeFirst()
        }
        if (decodeSubmittedAt.isNotEmpty() && decodeSubmittedAt.first().first == pts) {
          val submitAtMs = decodeSubmittedAt.removeFirst().second
          val sampleMs = (sampleAtMs - submitAtMs).coerceAtLeast(0L)
          decodeLatencyEmaMs = PopopxLiveSoftwareDecodePolicy.nextLatencyEmaMs(
            previousMs = decodeLatencyEmaMs.coerceAtLeast(0L),
            sampleMs = sampleMs,
            hasPrevious = decodeLatencyEmaMs >= 0L,
          )
        }
        if (dropBefore > 0L && pts < dropBefore) {
          runCatching { activeCodec.releaseOutputBuffer(outIndex, false) }
          synchronized(lock) { framesDropped += 1 }
        } else if (info.size <= 0 && (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
          runCatching { activeCodec.releaseOutputBuffer(outIndex, false) }
        } else {
          pendingOutputs.addLast(outIndex to pts)
        }
        didWork = true
      }

      if (!didWork) waitLock(3L)
    }
    if (pendingOutputs.isNotEmpty()) {
      val tailCodec = synchronized(lock) { videoDecoder }
      releasePendingOutputs(tailCodec)
    }
  }

  private fun takeVideoPacketLocked(): PxlPacket? {
    while (videoQueue.isNotEmpty()) {
      val p = videoQueue.first()
      if (dropVideoBeforePtsUs > 0L && p.ptsUs < dropVideoBeforePtsUs) {
        videoQueue.removeFirst()
        framesDropped += 1
        continue
      }
      return videoQueue.removeFirst()
    }
    return null
  }

  private fun decideVideoRender(ptsUs: Long, audioStream: Boolean): Int {
    val nowNs = System.nanoTime()
    var master = -1L
    var firstFrame = false
    synchronized(lock) {
      master = audioMasterPtsUsLocked()
      firstFrame = lastRenderedPtsUs < 0L
    }
    if (master >= 0L) {
      waitingAudioSinceNs = 0L
      if (firstFrame) return RENDER_NOW
      if (master - ptsUs > VIDEO_FRAME_DROP_LATE_US) return RENDER_DROP_LATE
      return if (ptsUs <= master + 1_000L) RENDER_NOW else RENDER_WAIT
    }
    if (audioStream) {
      if (waitingAudioSinceNs == 0L) waitingAudioSinceNs = nowNs
      if (nowNs - waitingAudioSinceNs < AUDIO_MASTER_WAIT_NS) return RENDER_WAIT
    }
    if (!hasWallBase) {
      hasWallBase = true
      wallBaseNs = nowNs
      wallBasePtsUs = ptsUs
      return RENDER_NOW
    }
    val desiredNs = wallBaseNs + (ptsUs - wallBasePtsUs) * 1_000L
    return if (nowNs >= desiredNs - 1_000_000L) RENDER_NOW else RENDER_WAIT
  }

  private fun audioMasterPtsUsLocked(): Long {
    val track = audioTrack ?: return -1L
    if (audioAnchors.isEmpty()) return -1L
    val state = runCatching { track.state }.getOrDefault(AudioTrack.STATE_UNINITIALIZED)
    if (state != AudioTrack.STATE_INITIALIZED) return -1L
    val rawHead = runCatching { track.playbackHeadPosition }.getOrDefault(0).toLong() and 0xFFFFFFFFL
    val head = (rawHead - audioHeadBase) and 0xFFFFFFFFL
    var anchor = audioAnchors.first()
    for (candidate in audioAnchors) {
      if (candidate.startFrame <= head) anchor = candidate else break
    }
    if (head < anchor.startFrame) return anchor.ptsUs
    return anchor.ptsUs + ((head - anchor.startFrame) * 1_000_000L / AUDIO_RATE)
  }

  private fun currentPlaybackPtsLocked(): Long {
    val master = audioMasterPtsUsLocked()
    if (master >= 0L) {
      playbackPtsUs = master
      hasPlaybackPts = true
      return master
    }
    if (lastRenderedPtsUs > 0L) {
      playbackPtsUs = lastRenderedPtsUs
      hasPlaybackPts = true
      return lastRenderedPtsUs
    }
    val firstVideo = videoQueue.firstOrNull()?.ptsUs ?: -1L
    val firstAudio = audioQueue.firstOrNull()?.ptsUs ?: -1L
    val first = when {
      firstVideo > 0L && firstAudio > 0L -> minOf(firstVideo, firstAudio)
      firstVideo > 0L -> firstVideo
      firstAudio > 0L -> firstAudio
      else -> lastFedStartUs
    }
    if (first > 0L) {
      playbackPtsUs = first
      hasPlaybackPts = true
      return first
    }
    return if (hasPlaybackPts) playbackPtsUs else 0L
  }

  private fun bufferedSegmentCountLocked(playbackPtsUs: Long): Int {
    var count = 0
    for (end in fedSegmentEnds) {
      if (end > playbackPtsUs + 20_000L) count += 1
    }
    return count
  }

  private fun updatePlaybackControl(nowMs: Long) {
    if (nowMs - lastControlAtMs < 15L) return
    lastControlAtMs = nowMs
    var lagForLog = 0L
    synchronized(lock) {
      if (stopped.get()) return
      val playback = currentPlaybackPtsLocked()
      // Lag is measured against the newest received live PTS, avoiding cross-device wall-clock skew.
      val liveEdgeUs = if (latestLivePtsUs > 0L) latestLivePtsUs else 0L
      val lagMs = if (liveEdgeUs > 0L) PopopxLivePlaybackPolicy.lagMs(liveEdgeUs, playback) else 0L
      lagForLog = lagMs
      lastLoggedLagMs = lagMs
      val wasCatching = catchingUp
      val nowCatching = PopopxLivePlaybackPolicy.shouldCatchUp(lagMs, catchingUp)
      if (nowCatching != wasCatching) {
        catchingUp = nowCatching
        speedRequested = if (catchingUp) PopopxLivePlaybackPolicy.CATCH_UP_SPEED else 1.0f
        Log.i(LOG_TAG, "catchup_state on=${if (catchingUp) 1 else 0} lag_ms=$lagMs speed=$speedRequested")
      } else if (catchingUp) {
        speedRequested = PopopxLivePlaybackPolicy.CATCH_UP_SPEED
      } else {
        speedRequested = 1.0f
      }
      var backlog = 0
      for (end in fedSegmentEnds) if (end > playback + 20_000L) backlog += 1
      if (latestLivePtsUs > 0L && lastKeyFramePtsUs > playback + 100_000L &&
        PopopxLivePlaybackPolicy.shouldSkipStale(lagMs, backlog) &&
        lastKeyFramePtsUs > handledSkipCutoffPtsUs
      ) {
        requestSkipLocked(lastKeyFramePtsUs, nowMs, reason = "stale")
      }
      val nowWallMs = System.currentTimeMillis()
      val wallEdgeUs = if (lastDisplayedPtsUs > 0L) lastDisplayedPtsUs else playback
      val e2eLagMs = if (wallEdgeUs > 0L) {
        (nowWallMs - wallEdgeUs / 1_000L).coerceAtLeast(0L)
      } else {
        0L
      }
      if (!awaitSoftwareIdr && nowMs - lastSoftwareIdrSkipAtMs >= 500L &&
        PopopxLiveSoftwareDecodePolicy.shouldFastForwardToIdr(
          softwareDecode = softwareDecode,
          decodeLatencyMs = decodeLatencyEmaMs,
          lagMs = lagMs,
          queuedVideoPackets = videoQueue.size,
          e2eLagMs = e2eLagMs,
        )
      ) {
        val queuedKey = videoQueue.lastOrNull { packet ->
          (packet.flags and PXL_FLAG_KEY_FRAME) != 0 && packet.ptsUs > playback + 50_000L
        }
        if (queuedKey != null && queuedKey.ptsUs > handledSkipCutoffPtsUs) {
          lastSoftwareIdrSkipAtMs = nowMs
          requestSkipLocked(queuedKey.ptsUs, nowMs, reason = "software_idr")
          Log.i(
            LOG_TAG,
            "software_idr_skip mode=queued target_pts_us=${queuedKey.ptsUs} latency_ms=$decodeLatencyEmaMs " +
              "queue=${videoQueue.size} lag_ms=$lagMs e2e_lag_ms=$e2eLagMs",
          )
        } else if (lagMs >= PopopxLiveSoftwareDecodePolicy.IDR_LAG_THRESHOLD_MS ||
          videoQueue.size >= PopopxLiveSoftwareDecodePolicy.IDR_BACKLOG_PACKETS
        ) {
          lastSoftwareIdrSkipAtMs = nowMs
          val cutoff = maxOf(latestLivePtsUs, lastFedEndUs, playbackPtsUs) + 1_000L
          awaitSoftwareIdr = true
          awaitSoftwareIdrAfterPtsUs = cutoff
          requestSkipLocked(cutoff, nowMs, reason = "software_idr")
          Log.i(
            LOG_TAG,
            "software_idr_skip mode=await target_pts_us=$cutoff latency_ms=$decodeLatencyEmaMs " +
              "queue=${videoQueue.size} lag_ms=$lagMs e2e_lag_ms=$e2eLagMs",
          )
        }
      }
      val buffered = bufferedSegmentCountLocked(playback)
      val constrainedDecode = PopopxLiveSoftwareDecodePolicy.isConstrained(softwareDecode, decodeLatencyEmaMs)
      val target = if (constrainedDecode) 1 else jitter.targetSegments
      if (needsPrefill) {
        if (buffered >= target && !stopped.get()) {
          if (prefillReachedAtMs == 0L) prefillReachedAtMs = nowMs
          if (nowMs - prefillReachedAtMs >= PLAYOUT_LEAD_MS) {
            needsPrefill = false
            renderEnabled = true
            zeroBufferSinceMs = 0L
            prefillReachedAtMs = 0L
            Log.i(LOG_TAG, "playback_gate open target=$target buffered=$buffered lag_ms=$lagMs")
          } else {
            renderEnabled = false
          }
        } else {
          prefillReachedAtMs = 0L
          renderEnabled = false
        }
      } else {
        renderEnabled = true
        if (latestLivePtsUs > 0L && buffered == 0) {
          if (zeroBufferSinceMs == 0L) {
            zeroBufferSinceMs = nowMs
          } else if (nowMs - zeroBufferSinceMs >= STARVATION_GRACE_MS) {
            val newTarget = jitter.observeLoss(nowMs)
            needsPrefill = true
            renderEnabled = false
            zeroBufferSinceMs = 0L
            Log.i(LOG_TAG, "playback_rebuffer target=$newTarget lag_ms=$lagMs")
          }
        } else {
          zeroBufferSinceMs = 0L
        }
      }
      if (nowMs - lastStatsAtMs >= 5_000L) {
        lastStatsAtMs = nowMs
        val e2eMs = if (lastDisplayedPtsUs > 0L) {
          (System.currentTimeMillis() - lastDisplayedPtsUs / 1_000L).coerceAtLeast(0L)
        } else {
          -1L
        }
        Log.i(
          LOG_TAG,
          "playback_stats decoder=$videoDecoderName frames=$framesRendered dropped=$framesDropped " +
            "audio_chunks=$audioChunks skip=$skipCount lag_ms=$lastLoggedLagMs stale_frame_lag_ms=$lastLoggedLagMs " +
            "e2e_ms=$e2eMs speed=$speedRequested jitter_segments=${jitter.targetSegments} " +
            "gate=${if (renderEnabled) 1 else 0} " +
            "video_q=${videoQueue.size} audio_q=${audioQueue.size} segments=$segmentsFed " +
            "latency_ms=$decodeLatencyEmaMs software_decode=${if (softwareDecode) 1 else 0} " +
            "await_idr=${if (awaitSoftwareIdr) 1 else 0}",
        )
      }
    }
  }

  private fun requestSkipLocked(cutoffPtsUs: Long, nowMs: Long, reason: String) {
    if (cutoffPtsUs <= 0L) return
    if (cutoffPtsUs <= handledSkipCutoffPtsUs) return
    handledSkipCutoffPtsUs = maxOf(handledSkipCutoffPtsUs, cutoffPtsUs)
    dropVideoBeforePtsUs = maxOf(dropVideoBeforePtsUs, cutoffPtsUs)
    dropAudioBeforePtsUs = maxOf(dropAudioBeforePtsUs, cutoffPtsUs)
    while (videoQueue.isNotEmpty() && videoQueue.first().ptsUs < cutoffPtsUs) {
      videoQueue.removeFirst()
      framesDropped += 1
    }
    while (audioQueue.isNotEmpty() && audioQueue.first().ptsUs < cutoffPtsUs) audioQueue.removeFirst()
    while (fedSegmentEnds.isNotEmpty() && fedSegmentEnds.first() < cutoffPtsUs) fedSegmentEnds.removeFirst()
    playbackPtsUs = maxOf(playbackPtsUs, cutoffPtsUs)
    lastRenderedPtsUs = maxOf(lastRenderedPtsUs, cutoffPtsUs)
    hasPlaybackPts = true
    videoSkipFlushRequested = true
    audioSkipFlushRequested = true
    catchingUp = false
    speedRequested = 1.0f
    zeroBufferSinceMs = 0L
    prefillReachedAtMs = 0L
    skipCount += 1
    Log.i(
      LOG_TAG,
      "playback_skip reason=$reason cutoff_pts_us=$cutoffPtsUs lag_ms=$lastLoggedLagMs " +
        "stale_frame_lag_ms=$lastLoggedLagMs video_q=${videoQueue.size} audio_q=${audioQueue.size} now_ms=$nowMs " +
        "latency_ms=$decodeLatencyEmaMs software_decode=${if (softwareDecode) 1 else 0}",
    )
  }

  private fun audioLoop() {
    val info = MediaCodec.BufferInfo()
    var pendingInput: PxlPacket? = null
    var lastConfigAttemptMs = 0L
    var loggedWriteError = false
    while (!stopped.get()) {
      val nowMs = SystemClock.elapsedRealtime()
      var flush = false
      var gate = false
      var speed = 1.0f
      var codec: MediaCodec? = null
      var track: AudioTrack? = null
      var configToApply: ByteArray? = null
      var configGeneration = 0
      var dropBefore = -1L
      synchronized(lock) {
        if (audioSkipFlushRequested) {
          audioSkipFlushRequested = false
          flush = true
        }
        gate = renderEnabled
        speed = speedRequested
        codec = audioDecoder
        track = audioTrack
        if (!audioConfigured && audioConfig != null) {
          configToApply = audioConfig
          configGeneration = audioConfigGeneration
        }
        dropBefore = dropAudioBeforePtsUs
      }
      if (flush) {
        flushAudioPipeline()
        if (pendingInput != null && dropBefore > 0L && pendingInput!!.ptsUs < dropBefore) pendingInput = null
        synchronized(lock) {
          codec = audioDecoder
          track = audioTrack
        }
      }
      if (configToApply != null && nowMs - lastConfigAttemptMs >= 500L) {
        lastConfigAttemptMs = nowMs
        if (configureAudio(configToApply, configGeneration)) {
          synchronized(lock) {
            codec = audioDecoder
            track = audioTrack
          }
        }
      }
      if (track != null) syncAudioPlayback(track, gate, speed)
      if (codec == null || track == null || !gate) {
        waitLock(5L)
        continue
      }
      var didWork = false
      if (synchronized(lock) { audioPendingPcm != null }) {
        val drained = writeAudioPending(track)
        didWork = true
        if (!drained) {
          waitLock(3L)
          continue
        }
      }
      if (pendingInput == null) pendingInput = synchronized(lock) { takeAudioPacketLocked() }
      val packetForInput = pendingInput
      if (packetForInput != null) {
        val inputIndex = runCatching { codec.dequeueInputBuffer(0L) }.getOrDefault(-1)
        if (inputIndex >= 0) {
          val input = runCatching { codec.getInputBuffer(inputIndex) }.getOrNull()
          if (input != null && input.capacity() >= packetForInput.data.size) {
            input.clear()
            input.put(packetForInput.data)
            val queued = runCatching {
              codec.queueInputBuffer(inputIndex, 0, packetForInput.data.size, packetForInput.ptsUs, 0)
              true
            }.getOrDefault(false)
            if (queued) pendingInput = null
          } else {
            runCatching { codec.queueInputBuffer(inputIndex, 0, 0, packetForInput.ptsUs, 0) }
            pendingInput = null
          }
          didWork = true
        }
      }
      var processed = 0
      while (processed < 8) {
        val outIndex = runCatching { codec.dequeueOutputBuffer(info, 0L) }
          .getOrDefault(MediaCodec.INFO_TRY_AGAIN_LATER)
        if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
        if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
        if (outIndex < 0) continue
        processed += 1
        didWork = true
        val buffer = runCatching { codec.getOutputBuffer(outIndex) }.getOrNull()
        if (buffer != null && info.size > 0) {
          buffer.position(info.offset)
          buffer.limit(info.offset + info.size)
          val pcm = ByteArray(info.size)
          buffer.get(pcm)
          synchronized(lock) { queueAudioChunkLocked(pcm, info.presentationTimeUs) }
        }
        runCatching { codec.releaseOutputBuffer(outIndex, false) }
        if (synchronized(lock) { audioPendingPcm != null }) break
      }
      if (synchronized(lock) { audioPendingPcm != null }) {
        val drained = writeAudioPending(track)
        if (!drained) waitLock(3L)
        didWork = true
      }
      if (!didWork) waitLock(3L)
    }
  }

  private fun takeAudioPacketLocked(): PxlPacket? {
    while (audioQueue.isNotEmpty()) {
      val p = audioQueue.first()
      if (dropAudioBeforePtsUs > 0L && p.ptsUs < dropAudioBeforePtsUs) {
        audioQueue.removeFirst()
        continue
      }
      return audioQueue.removeFirst()
    }
    return null
  }

  private fun queueAudioChunkLocked(pcm: ByteArray, rawPtsUs: Long) {
    if (pcm.size < 2) return
    val chunkPts = if (rawPtsUs > 0L) {
      rawPtsUs
    } else {
      val last = audioAnchors.lastOrNull()
      if (last != null) {
        last.ptsUs + ((audioFramesWritten - last.startFrame) * 1_000_000L / AUDIO_RATE)
      } else {
        0L
      }
    }
    if (dropAudioBeforePtsUs > 0L && chunkPts < dropAudioBeforePtsUs) return
    if (audioPendingPcm != null) return
    audioPendingPcm = pcm
    audioPendingOffset = 0
    audioPendingPtsUs = chunkPts
    audioAnchors.addLast(AudioAnchor(audioFramesWritten, chunkPts))
    while (audioAnchors.size > 128) audioAnchors.removeFirst()
  }

  private fun writeAudioPending(track: AudioTrack): Boolean {
    var pcm: ByteArray? = null
    var offset = 0
    synchronized(lock) {
      pcm = audioPendingPcm
      offset = audioPendingOffset
    }
    val chunk = pcm ?: return true
    val remaining = chunk.size - offset
    if (remaining <= 0) {
      synchronized(lock) {
        audioPendingPcm = null
        audioPendingOffset = 0
      }
      return true
    }
    val written = runCatching {
      track.write(chunk, offset, remaining, AudioTrack.WRITE_NON_BLOCKING)
    }.getOrDefault(-1)
    if (written < 0) {
      synchronized(lock) {
        audioPendingPcm = null
        audioPendingOffset = 0
      }
      Log.w(LOG_TAG, "audio_track_write_error code=$written")
      return true
    }
    if (written == 0) return false
    synchronized(lock) {
      audioFramesWritten += written / 2
      val newOffset = offset + written
      if (newOffset >= chunk.size) {
        audioPendingPcm = null
        audioPendingOffset = 0
        audioChunks += 1
      } else {
        audioPendingOffset = newOffset
      }
    }
    return synchronized(lock) { audioPendingPcm == null }
  }

  private fun configureAudio(config: ByteArray, generation: Int): Boolean {
    var existingTrack: AudioTrack? = null
    var existingDecoder: MediaCodec? = null
    synchronized(lock) {
      existingTrack = audioTrack
      existingDecoder = audioDecoder
    }
    var codec = existingDecoder
    if (codec == null) {
      val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_RATE, AUDIO_CHANNELS).apply {
        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        setByteBuffer("csd-0", ByteBuffer.wrap(config))
      }
      val created = runCatching { MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC) }.getOrNull() ?: return false
      val configured = runCatching {
        created.configure(format, null, null, 0)
        created.start()
        true
      }.getOrDefault(false)
      if (!configured) {
        runCatching { created.release() }
        return false
      }
      codec = created
    }
    var track = existingTrack
    if (track == null) {
      val minBuffer = AudioTrack.getMinBufferSize(
        AUDIO_RATE,
        AudioFormat.CHANNEL_OUT_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
      )
      val requestedBuffer = maxOf(minBuffer * 2, 8_192)
      val builder = AudioTrack.Builder()
        .setAudioAttributes(
          AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build(),
        )
        .setAudioFormat(
          AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(AUDIO_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build(),
        )
        .setBufferSizeInBytes(requestedBuffer)
        .setTransferMode(AudioTrack.MODE_STREAM)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
      }
      track = runCatching { builder.build() }.getOrNull()
      if (track == null) {
        if (existingDecoder == null) {
          codec?.let { runCatching { it.stop() }; runCatching { it.release() } }
        }
        return false
      }
      Log.i(LOG_TAG, "audio_track_created buffer=$requestedBuffer low_latency=1")
    }
    synchronized(lock) {
      audioDecoder = codec
      audioTrack = track
      audioConfigured = true
      audioFramesWritten = 0L
      audioHeadBase = 0L
      audioAnchors.clear()
      audioPendingPcm = null
      audioPendingOffset = 0
      audioSpeedInitialized = false
      appliedAudioSpeed = 1.0f
      Log.i(LOG_TAG, "audio_decoder_created generation=$generation")
    }
    return true
  }

  private fun syncAudioPlayback(track: AudioTrack, gate: Boolean, desiredSpeed: Float) {
    val videoHasStarted = synchronized(lock) { !videoPacketsSeen || lastRenderedPtsUs > 0L }
    if (!gate || !videoHasStarted) {
      if (runCatching { track.playState }.getOrDefault(AudioTrack.PLAYSTATE_STOPPED) == AudioTrack.PLAYSTATE_PLAYING) {
        runCatching { track.pause() }
      }
      return
    }
    if (!audioSpeedInitialized || desiredSpeed != appliedAudioSpeed) {
      val applied = runCatching {
        track.setPlaybackParams(PlaybackParams().setSpeed(desiredSpeed).setPitch(1.0f))
        true
      }.getOrDefault(false)
      audioSpeedInitialized = true
      appliedAudioSpeed = desiredSpeed
      if (applied) {
        Log.i(LOG_TAG, "audio_speed speed=$desiredSpeed pitch=1.0")
      } else {
        Log.w(LOG_TAG, "audio_speed_failed speed=$desiredSpeed")
      }
    }
    if (runCatching { track.playState }.getOrDefault(AudioTrack.PLAYSTATE_STOPPED) != AudioTrack.PLAYSTATE_PLAYING) {
      runCatching { track.play() }
    }
  }

  private fun flushAudioPipeline() {
    var track: AudioTrack? = null
    var codec: MediaCodec? = null
    synchronized(lock) {
      audioPendingPcm = null
      audioPendingOffset = 0
      audioFramesWritten = 0L
      audioAnchors.clear()
      audioHeadBase = 0L
      track = audioTrack
      codec = audioDecoder
    }
    if (track != null) {
      val activeTrack = track!!
      runCatching { activeTrack.pause() }
      runCatching { activeTrack.flush() }
      // Some devices reset playbackHeadPosition on flush while others keep advancing; sample after flush so the
      // baseline is valid either way.
      val head = runCatching { activeTrack.playbackHeadPosition }.getOrDefault(0).toLong() and 0xFFFFFFFFL
      synchronized(lock) {
        audioHeadBase = head
        if (renderEnabled && !stopped.get()) runCatching { activeTrack.play() }
      }
    }
    if (codec != null) {
      val activeCodec = codec!!
      val ok = runCatching {
        activeCodec.flush()
        activeCodec.start()
        true
      }.getOrDefault(false)
      if (!ok) {
        synchronized(lock) {
          runCatching { audioDecoder?.stop() }
          runCatching { audioDecoder?.release() }
          audioDecoder = null
          audioConfigured = false
        }
      }
    }
  }

  private fun waitLock(ms: Long) {
    synchronized(lock) {
      if (!stopped.get()) runCatching { lock.wait(ms.coerceAtLeast(1L)) }
    }
  }

  private companion object {
    // Small playout margin so the next segment arrives before the current one finishes, absorbing normal upload jitter
    // without waiting for a full extra segment.
    const val PLAYOUT_LEAD_MS = 150L
    const val RENDER_NOW = 1
    const val RENDER_WAIT = 0
    const val RENDER_DROP_LATE = 2
  }
}

@Composable
actual fun PopopxLivePlaybackSurface(
  segment: ByteArray?,
  segmentKey: Int,
  modifier: Modifier,
) {
  val player = remember { Pxl1Player() }
  DisposableEffect(player) {
    onDispose { player.release() }
  }
  LaunchedEffect(segmentKey, segment) {
    val frame = segment
    if (frame != null && frame.isNotEmpty()) {
      withContext(Dispatchers.Default) { player.feed(frame) }
    }
  }
  AndroidView(
    factory = { context ->
      TextureView(context).apply {
        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
          private var surface: Surface? = null
          override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
            surface = Surface(surfaceTexture)
            player.setSurface(surface)
          }
          override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) = Unit
          override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
            player.setSurface(null)
            runCatching { surface?.release() }
            surface = null
            return true
          }
          override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
        }
      }
    },
    modifier = modifier,
  )
}
