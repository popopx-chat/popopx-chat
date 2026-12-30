package chat.popopx.common.live

import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

private const val PXL_KIND_VIDEO = 1
private const val PXL_KIND_AUDIO = 2
private const val PXL_KIND_VIDEO_CONFIG = 3
private const val PXL_KIND_AUDIO_CONFIG = 4
private const val AUDIO_RATE = 48_000
private const val AUDIO_CHANNELS = 1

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

private class Pxl1Player {
  private val lock = Object()
  private val stopped = AtomicBoolean(false)
  private val videoConfigs = ArrayList<ByteArray>()
  private val videoQueue = ArrayDeque<PxlPacket>()
  private val audioQueue = ArrayDeque<PxlPacket>()
  private var audioConfig: ByteArray? = null
  private var surface: Surface? = null
  private var videoDecoder: MediaCodec? = null
  private var audioDecoder: MediaCodec? = null
  private var audioTrack: AudioTrack? = null
  private var audioConfigured = false
  private var videoConfigured = false

  private val videoThread = Thread({ videoLoop() }, "popopx-live-video").apply { isDaemon = true; start() }
  private val audioThread = Thread({ audioLoop() }, "popopx-live-audio").apply { isDaemon = true; start() }

  fun setSurface(value: Surface?) {
    synchronized(lock) {
      surface = value
      if (value == null) {
        releaseVideoDecoderLocked()
      }
      lock.notifyAll()
    }
  }

  fun feed(segment: ByteArray) {
    val packets = Pxl1Parser.parse(segment)
    if (packets.isEmpty()) return
    synchronized(lock) {
      if (stopped.get()) return
      for (p in packets) {
        when (p.kind) {
          PXL_KIND_VIDEO_CONFIG -> if (videoConfigs.none { it.contentEquals(p.data) }) videoConfigs.add(p.data)
          PXL_KIND_AUDIO_CONFIG -> if (audioConfig == null) audioConfig = p.data
          PXL_KIND_VIDEO -> {
            videoQueue.addLast(p)
            while (videoQueue.size > 600) videoQueue.removeFirst()
          }
          PXL_KIND_AUDIO -> {
            audioQueue.addLast(p)
            while (audioQueue.size > 1200) audioQueue.removeFirst()
          }
        }
      }
      lock.notifyAll()
    }
  }

  fun release() {
    if (!stopped.compareAndSet(false, true)) return
    synchronized(lock) {
      releaseVideoDecoderLocked()
      runCatching { audioDecoder?.stop() }
      runCatching { audioDecoder?.release() }
      audioDecoder = null
      audioConfigured = false
      runCatching { audioTrack?.stop() }
      runCatching { audioTrack?.release() }
      audioTrack = null
      lock.notifyAll()
    }
    runCatching { videoThread.interrupt() }
    runCatching { audioThread.interrupt() }
  }

  private fun releaseVideoDecoderLocked() {
    runCatching { videoDecoder?.stop() }
    runCatching { videoDecoder?.release() }
    videoDecoder = null
    videoConfigured = false
  }

  private fun configureVideoLocked(theSurface: Surface): Boolean {
    if (videoDecoder != null) return true
    if (videoConfigs.isEmpty()) return false
    val mime = MediaFormat.MIMETYPE_VIDEO_AVC
    val size = videoConfigs.firstNotNullOfOrNull { SpsSize.fromConfig(it) } ?: (1280 to 720)
    val format = MediaFormat.createVideoFormat(mime, size.first, size.second)
    for ((index, config) in videoConfigs.take(3).withIndex()) {
      format.setByteBuffer("csd-$index", ByteBuffer.wrap(config))
    }
    val codec = runCatching { MediaCodec.createDecoderByType(mime) }.getOrNull() ?: return false
    val configured = runCatching {
      codec.configure(format, theSurface, null, 0)
      codec.start()
      true
    }.getOrDefault(false)
    if (!configured) {
      runCatching { codec.release() }
      return false
    }
    videoDecoder = codec
    videoConfigured = true
    return true
  }

  private fun videoLoop() {
    val info = MediaCodec.BufferInfo()
    var baseWallNs = 0L
    var basePtsUs = 0L
    var hasBase = false
    while (!stopped.get()) {
      var decoder: MediaCodec? = null
      var packet: PxlPacket? = null
      var exited = false
      synchronized(lock) {
        var waiting = true
        while (waiting && !stopped.get()) {
          val currentSurface = surface
          if (currentSurface == null) {
            if (videoDecoder != null) {
              releaseVideoDecoderLocked()
              hasBase = false
            }
            runCatching { lock.wait(20L) }
          } else if (videoDecoder != null) {
            waiting = false
          } else if (configureVideoLocked(currentSurface)) {
            waiting = false
          } else {
            runCatching { lock.wait(20L) }
          }
        }
        if (stopped.get()) {
          exited = true
        } else {
          decoder = videoDecoder
          packet = if (videoQueue.isNotEmpty()) videoQueue.removeFirst() else null
        }
      }
      if (exited) break
      val codec = decoder ?: continue
      if (packet != null) {
        val inputIndex = runCatching { codec.dequeueInputBuffer(5_000L) }.getOrDefault(-1)
        if (inputIndex >= 0) {
          val input = runCatching { codec.getInputBuffer(inputIndex) }.getOrNull()
          if (input != null) {
            input.clear()
            input.put(packet!!.data)
            runCatching { codec.queueInputBuffer(inputIndex, 0, packet!!.data.size, packet!!.ptsUs, 0) }
          } else {
            runCatching { codec.queueInputBuffer(inputIndex, 0, 0, packet!!.ptsUs, 0) }
          }
        }
      }
      while (!stopped.get()) {
        val outIndex = runCatching { codec.dequeueOutputBuffer(info, 0L) }.getOrDefault(MediaCodec.INFO_TRY_AGAIN_LATER)
        if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
        if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || outIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) continue
        if (outIndex < 0) continue
        val pts = info.presentationTimeUs
        if (!hasBase) {
          hasBase = true
          baseWallNs = System.nanoTime()
          basePtsUs = pts
        }
        val desiredNs = baseWallNs + (pts - basePtsUs) * 1_000L
        var waitNs = desiredNs - System.nanoTime()
        while (waitNs > 0 && !stopped.get()) {
          val ms = minOf(20L, (waitNs / 1_000_000L).coerceAtLeast(1L))
          runCatching { Thread.sleep(ms) }
          waitNs = desiredNs - System.nanoTime()
        }
        runCatching { codec.releaseOutputBuffer(outIndex, true) }
      }
      if (packet == null) {
        synchronized(lock) {
          if (videoQueue.isEmpty() && !stopped.get()) {
            runCatching { lock.wait(5L) }
          }
        }
      }
    }
  }

  private fun configureAudioLocked(): Boolean {
    if (audioDecoder != null) return true
    val config = audioConfig ?: return false
    val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_RATE, AUDIO_CHANNELS).apply {
      setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
      setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
      setByteBuffer("csd-0", ByteBuffer.wrap(config))
    }
    val codec = runCatching { MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC) }.getOrNull() ?: return false
    val configured = runCatching {
      codec.configure(format, null, null, 0)
      codec.start()
      true
    }.getOrDefault(false)
    if (!configured) {
      runCatching { codec.release() }
      return false
    }
    val minBuffer = AudioTrack.getMinBufferSize(
      AUDIO_RATE,
      AudioFormat.CHANNEL_OUT_MONO,
      AudioFormat.ENCODING_PCM_16BIT,
    )
    val track = runCatching {
      AudioTrack.Builder()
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
        .setBufferSizeInBytes(maxOf(minBuffer * 2, 16_384))
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build()
    }.getOrNull()
    if (track != null) runCatching { track.play() }
    audioDecoder = codec
    audioTrack = track
    audioConfigured = true
    return true
  }

  private fun audioLoop() {
    val info = MediaCodec.BufferInfo()
    while (!stopped.get()) {
      var decoder: MediaCodec? = null
      var packet: PxlPacket? = null
      synchronized(lock) {
        if (!audioConfigured) {
          if (!configureAudioLocked()) {
            runCatching { lock.wait(10L) }
            return@synchronized
          }
        }
        decoder = audioDecoder
        packet = if (audioQueue.isNotEmpty()) audioQueue.removeFirst() else null
      }
      val codec = decoder ?: continue
      if (packet != null) {
        val inputIndex = runCatching { codec.dequeueInputBuffer(5_000L) }.getOrDefault(-1)
        if (inputIndex >= 0) {
          val input = runCatching { codec.getInputBuffer(inputIndex) }.getOrNull()
          if (input != null) {
            input.clear()
            input.put(packet!!.data)
            runCatching { codec.queueInputBuffer(inputIndex, 0, packet!!.data.size, packet!!.ptsUs, 0) }
          } else {
            runCatching { codec.queueInputBuffer(inputIndex, 0, 0, packet!!.ptsUs, 0) }
          }
        }
      }
      while (!stopped.get()) {
        val outIndex = runCatching { codec.dequeueOutputBuffer(info, 0L) }.getOrDefault(MediaCodec.INFO_TRY_AGAIN_LATER)
        if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
        if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || outIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) continue
        if (outIndex < 0) continue
        val buffer = runCatching { codec.getOutputBuffer(outIndex) }.getOrNull()
        val track = audioTrack
        if (buffer != null && track != null && info.size > 0) {
          buffer.position(info.offset)
          buffer.limit(info.offset + info.size)
          val pcm = ByteArray(info.size)
          buffer.get(pcm)
          runCatching { track.write(pcm, 0, pcm.size) }
        }
        runCatching { codec.releaseOutputBuffer(outIndex, false) }
      }
      if (packet == null) {
        synchronized(lock) {
          if (audioQueue.isEmpty() && !stopped.get()) {
            runCatching { lock.wait(5L) }
          }
        }
      }
    }
  }
}

@Composable
actual fun PopopxLivePlaybackSurface(
  segment: ByteArray,
  segmentKey: Int,
  modifier: Modifier,
) {
  val player = remember { Pxl1Player() }
  DisposableEffect(player) {
    onDispose { player.release() }
  }
  LaunchedEffect(segmentKey, segment) {
    player.feed(segment)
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
