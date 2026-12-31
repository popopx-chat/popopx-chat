@file:Suppress("DEPRECATION")

package chat.popopx.common.live

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import chat.popopx.common.media.pipeline.PopopxAudioCodec
import chat.popopx.common.media.pipeline.PopopxHardwareEncodeSpec
import chat.popopx.common.media.pipeline.PopopxQualityPreset
import chat.popopx.common.media.pipeline.PopopxVideoCodec
import chat.popopx.common.platform.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val LIVE_SEGMENT_DURATION_MS = PopopxLiveSegmentCrypto.SEGMENT_DURATION_MS
private const val LIVE_GOP_SECONDS = 1
private const val LIVE_VIDEO_FRAME_RATE = 30
private const val LIVE_AUDIO_SAMPLE_RATE = 48_000
private const val LIVE_AUDIO_CHANNELS = 1
private const val LIVE_AUDIO_BITRATE_BPS = 64_000
private const val LIVE_AUDIO_MIN_BITRATE_BPS = 24_000

private const val TAG_VIDEO = 1
private const val TAG_AUDIO = 2
private const val TAG_VIDEO_CONFIG = 3
private const val TAG_AUDIO_CONFIG = 4

private val SEGMENT_MAGIC = byteArrayOf(0x50, 0x58, 0x4C, 0x31) // "PXL1"

private fun granted(context: Context, permission: String): Boolean =
  ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

/**
 * Packs encoded H.264/HEVC + AAC-LC packets into 800 ms plaintext segments aligned to video IDR frames; each packet
 * carries a kind tag, flags, presentation timestamp and payload length so every encrypted segment starts at a
 * keyframe and stays independently decodable.
 */
internal class PopopxLiveSegmentAssembler(
  private val durationMs: Long = LIVE_SEGMENT_DURATION_MS,
  private val onSegment: (ByteArray) -> Unit,
  private val onUplinkSample: (queueDelayMs: Long, packetLossRate: Double) -> Unit,
) {
  private class Emitted(val bytes: ByteArray, val lateMs: Long, val lossRate: Double)

  private val lock = Any()
  private var buffer = ByteArrayOutputStream()
  private var segmentStarted = false
  private var segmentHasMedia = false
  private var segmentHasVideo = false
  private var lastVideoPacketAtMs = 0L
  private var deadlineMs = 0L
  private var videoConfig = emptyList<ByteArray>()
  private var audioConfig = emptyList<ByteArray>()
  private var videoConfigInSegment = false
  private var audioConfigInSegment = false
  private var receivedFrames = 0
  private var droppedFrames = 0
  private var closed = false

  fun setConfig(kind: Int, configs: List<ByteArray>) {
    if (configs.isEmpty()) return
    synchronized(lock) {
      if (closed) return
      val isVideo = kind == TAG_VIDEO_CONFIG
      if (isVideo) videoConfig = configs.map { it.copyOf() } else audioConfig = configs.map { it.copyOf() }
      if (segmentStarted && !segmentHasMedia) {
        val already = if (isVideo) videoConfigInSegment else audioConfigInSegment
        if (!already) {
          writeConfigsLocked(configs, kind)
          if (isVideo) videoConfigInSegment = true else audioConfigInSegment = true
        }
      }
    }
  }

  fun recordVideoFrame(encoded: Boolean) {
    synchronized(lock) {
      if (encoded) receivedFrames += 1 else droppedFrames += 1
    }
  }

  fun appendPacket(kind: Int, flags: Int, ptsUs: Long, data: ByteArray): Boolean {
    val emitted = synchronized(lock) {
      if (closed) return false
      val now = SystemClock.elapsedRealtime()
      val isVideo = kind == TAG_VIDEO
      val isKeyFrame = isVideo && (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
      var out: Emitted? = null
      if (!segmentStarted) {
        // Never start a video segment on a non-IDR frame; every segment must begin at a keyframe.
        if (isVideo && !isKeyFrame) return false
        startSegmentLocked(now)
      } else if (isVideo) {
        if (!segmentHasVideo) {
          if (!isKeyFrame) return false
          if (segmentHasMedia) {
            out = takeSegmentLocked(now)
            startSegmentLocked(now)
          }
        } else if (isKeyFrame) {
          out = takeSegmentLocked(now)
          startSegmentLocked(now)
        }
      } else if (!segmentHasVideo || now - lastVideoPacketAtMs >= durationMs) {
        // Audio-only lanes (or camera stopped mid-segment) still roll on the wall deadline; while video is flowing,
        // the next IDR keyframe defines the exact micro-segment boundary.
        if (now >= deadlineMs) {
          out = takeSegmentLocked(now)
          startSegmentLocked(now)
        }
      }
      writePendingConfigsLocked()
      writePacketLocked(kind, flags, ptsUs, data)
      segmentHasMedia = true
      if (isVideo) {
        segmentHasVideo = true
        lastVideoPacketAtMs = now
      }
      out
    }
    emitted?.let { emit(it) }
    return true
  }

  fun close() {
    val emitted = synchronized(lock) {
      if (closed) return
      closed = true
      if (!segmentHasMedia) null else takeSegmentLocked(SystemClock.elapsedRealtime())
    }
    emitted?.let { emit(it) }
  }

  private fun emit(emitted: Emitted) {
    if (emitted.bytes.isEmpty()) return
    runCatching { onSegment(emitted.bytes) }
    runCatching { onUplinkSample(emitted.lateMs, emitted.lossRate) }
  }

  private fun startSegmentLocked(nowMs: Long) {
    segmentStarted = true
    segmentHasMedia = false
    segmentHasVideo = false
    lastVideoPacketAtMs = 0L
    deadlineMs = nowMs + durationMs
    videoConfigInSegment = false
    audioConfigInSegment = false
    buffer = ByteArrayOutputStream()
    buffer.write(SEGMENT_MAGIC)
  }

  private fun takeSegmentLocked(nowMs: Long): Emitted? {
    if (!segmentHasMedia) return null
    val lateMs = if (deadlineMs > 0L) max(0L, nowMs - deadlineMs) else 0L
    val total = receivedFrames + droppedFrames
    val loss = if (total > 0) droppedFrames.toDouble() / total.toDouble() else 0.0
    val bytes = buffer.toByteArray()
    buffer = ByteArrayOutputStream()
    segmentStarted = false
    segmentHasMedia = false
    segmentHasVideo = false
    lastVideoPacketAtMs = 0L
    deadlineMs = 0L
    videoConfigInSegment = false
    audioConfigInSegment = false
    receivedFrames = 0
    droppedFrames = 0
    return Emitted(bytes, lateMs, loss.coerceIn(0.0, 1.0))
  }

  private fun writePendingConfigsLocked() {
    if (!videoConfigInSegment && videoConfig.isNotEmpty()) {
      writeConfigsLocked(videoConfig, TAG_VIDEO_CONFIG)
      videoConfigInSegment = true
    }
    if (!audioConfigInSegment && audioConfig.isNotEmpty()) {
      writeConfigsLocked(audioConfig, TAG_AUDIO_CONFIG)
      audioConfigInSegment = true
    }
  }

  private fun writeConfigsLocked(configs: List<ByteArray>, kind: Int) {
    configs.forEach { writePacketLocked(kind, 0, 0L, it) }
  }

  private fun writePacketLocked(kind: Int, flags: Int, ptsUs: Long, data: ByteArray) {
    buffer.write(kind and 0xFF)
    buffer.write(flags and 0xFF)
    writeInt(buffer, data.size)
    writeLong(buffer, ptsUs)
    buffer.write(data)
  }

  private fun writeInt(out: ByteArrayOutputStream, value: Int) {
    out.write((value ushr 24) and 0xFF)
    out.write((value ushr 16) and 0xFF)
    out.write((value ushr 8) and 0xFF)
    out.write(value and 0xFF)
  }

  private fun writeLong(out: ByteArrayOutputStream, value: Long) {
    writeInt(out, (value ushr 32).toInt())
    writeInt(out, value.toInt())
  }
}

private fun codecInfos(): List<MediaCodecInfo> =
  runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList() }.getOrDefault(emptyList())

private fun isSoftwareCodecName(name: String): Boolean {
  val lower = name.lowercase()
  return lower.startsWith("omx.google.") || lower.startsWith("c2.android.") || lower.startsWith("omx.android.")
}

private fun isHardwareCodec(info: MediaCodecInfo): Boolean =
  if (Build.VERSION.SDK_INT >= 29) runCatching { info.isHardwareAccelerated }.getOrDefault(false)
  else !isSoftwareCodecName(info.name)

private fun supportedYuvColorFormat(info: MediaCodecInfo, mime: String): Int? {
  val formats = runCatching { info.getCapabilitiesForType(mime).colorFormats }.getOrNull() ?: return null
  val preferred = listOf(
    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar,
    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar,
    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
  )
  return preferred.firstOrNull { candidate -> formats.any { it == candidate } }
}

private fun readCodecConfig(format: MediaFormat, key: String): ByteArray? {
  if (!format.containsKey(key)) return null
  val source = format.getByteBuffer(key)?.duplicate() ?: return null
  val bytes = ByteArray(source.remaining())
  source.get(bytes)
  return bytes
}

private fun configsFromFormat(format: MediaFormat): List<ByteArray> =
  listOfNotNull(
    readCodecConfig(format, "csd-0"),
    readCodecConfig(format, "csd-1"),
    readCodecConfig(format, "csd-2"),
  )

/** Drains all currently available output buffers; returns true when end-of-stream was seen. */
private fun drainCodecOutput(
  codec: MediaCodec,
  assembler: PopopxLiveSegmentAssembler,
  tag: Int,
  configTag: Int,
): Boolean {
  var endOfStream = false
  while (true) {
    val info = MediaCodec.BufferInfo()
    val index = runCatching { codec.dequeueOutputBuffer(info, 0L) }.getOrDefault(MediaCodec.INFO_TRY_AGAIN_LATER)
    when {
      index == MediaCodec.INFO_TRY_AGAIN_LATER -> return endOfStream
      index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
        val format = runCatching { codec.outputFormat }.getOrNull()
        if (format != null) {
          val configs = configsFromFormat(format)
          if (configs.isNotEmpty()) assembler.setConfig(configTag, configs)
        }
      }
      index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
      index >= 0 -> {
        val buffer = runCatching { codec.getOutputBuffer(index) }.getOrNull()
        if (buffer != null && info.size > 0) {
          val bytes = ByteArray(info.size)
          runCatching {
            buffer.position(info.offset)
            buffer.limit(info.offset + info.size)
            buffer.get(bytes)
          }
          if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            assembler.setConfig(configTag, listOf(bytes))
          } else {
            assembler.appendPacket(tag, info.flags, info.presentationTimeUs, bytes)
          }
        }
        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) endOfStream = true
        runCatching { codec.releaseOutputBuffer(index, false) }
        if (endOfStream) return true
      }
      else -> return endOfStream
    }
  }
}

private fun evenDimension(value: Int): Int {
  val clamped = max(16, value)
  return clamped - clamped % 2
}

private fun scaleToPreset(width: Int, height: Int, shortEdge: Int): Pair<Int, Int> {
  val shortSide = min(width, height).coerceAtLeast(1)
  val scale = min(1.0, shortEdge.toDouble() / shortSide.toDouble())
  val scaledWidth = evenDimension((width * scale).roundToInt())
  val scaledHeight = evenDimension((height * scale).roundToInt())
  return scaledWidth to scaledHeight
}

private fun targetResolutionFor(shortEdge: Int): Size {
  val edge = evenDimension(shortEdge)
  val longEdge = evenDimension((edge.toLong() * 16L / 9L).toInt())
  return Size(longEdge, edge)
}

private fun copyPlane(
  src: ByteBuffer,
  srcWidth: Int,
  srcHeight: Int,
  srcRowStride: Int,
  srcPixelStride: Int,
  dst: ByteBuffer,
  dstWidth: Int,
  dstHeight: Int,
  dstRowStride: Int,
  dstPixelStride: Int,
): Boolean {
  if (srcWidth <= 0 || srcHeight <= 0 || dstWidth <= 0 || dstHeight <= 0) return false
  return try {
    if (srcWidth == dstWidth && srcHeight == dstHeight && srcPixelStride == dstPixelStride) {
      val rowLength = (dstWidth - 1) * dstPixelStride + 1
      val srcDup = src.duplicate()
      val dstDup = dst.duplicate()
      val row = ByteArray(rowLength)
      for (y in 0 until dstHeight) {
        val srcPos = y * srcRowStride
        if (srcPos + rowLength > srcDup.limit() || y * dstRowStride + rowLength > dstDup.limit()) {
          return copyPlaneScaled(src, srcWidth, srcHeight, srcRowStride, srcPixelStride, dst, dstWidth, dstHeight, dstRowStride, dstPixelStride)
        }
        srcDup.position(srcPos)
        srcDup.get(row, 0, rowLength)
        dstDup.position(y * dstRowStride)
        dstDup.put(row, 0, rowLength)
      }
      true
    } else {
      copyPlaneScaled(src, srcWidth, srcHeight, srcRowStride, srcPixelStride, dst, dstWidth, dstHeight, dstRowStride, dstPixelStride)
    }
  } catch (_: Throwable) {
    false
  }
}

private fun copyPlaneScaled(
  src: ByteBuffer,
  srcWidth: Int,
  srcHeight: Int,
  srcRowStride: Int,
  srcPixelStride: Int,
  dst: ByteBuffer,
  dstWidth: Int,
  dstHeight: Int,
  dstRowStride: Int,
  dstPixelStride: Int,
): Boolean {
  return try {
    val srcDup = src.duplicate()
    val dstDup = dst.duplicate()
    val srcLimit = srcDup.limit()
    val dstLimit = dstDup.limit()
    val srcCols = IntArray(dstWidth) { x ->
      ((x * srcWidth) / dstWidth).coerceIn(0, srcWidth - 1) * srcPixelStride
    }
    val maxSrcOffset = srcCols.maxOrNull() ?: 0
    val dstRowLength = (dstWidth - 1) * dstPixelStride + 1
    val srcRow = ByteArray(maxOf(srcRowStride, maxSrcOffset + 1))
    val dstRow = ByteArray(dstRowLength)
    for (y in 0 until dstHeight) {
      val sy = ((y * srcHeight) / dstHeight).coerceIn(0, srcHeight - 1)
      val srcPos = sy * srcRowStride
      if (srcPos < 0 || srcPos >= srcLimit) return false
      val readLen = minOf(srcRow.size, srcLimit - srcPos)
      if (readLen <= maxSrcOffset) return false
      srcDup.position(srcPos)
      srcDup.get(srcRow, 0, readLen)
      var dstPos = 0
      for (x in 0 until dstWidth) {
        dstRow[dstPos] = srcRow[srcCols[x]]
        dstPos += dstPixelStride
      }
      val dstPos0 = y * dstRowStride
      if (dstPos0 < 0 || dstPos0 + dstRowLength > dstLimit) return false
      dstDup.position(dstPos0)
      dstDup.put(dstRow, 0, dstRowLength)
    }
    true
  } catch (_: Throwable) {
    false
  }
}

private fun copyProxyToEncoderImage(proxy: ImageProxy, image: Image): Boolean {
  if (proxy.planes.size < 3 || image.planes.size < 3) return false
  val srcWidth = proxy.width
  val srcHeight = proxy.height
  val dstWidth = image.width
  val dstHeight = image.height
  val yOk = copyPlane(
    proxy.planes[0].buffer, srcWidth, srcHeight, proxy.planes[0].rowStride, proxy.planes[0].pixelStride,
    image.planes[0].buffer, dstWidth, dstHeight, image.planes[0].rowStride, image.planes[0].pixelStride,
  )
  if (!yOk) return false
  val srcChromaWidth = (srcWidth + 1) / 2
  val srcChromaHeight = (srcHeight + 1) / 2
  val dstChromaWidth = (dstWidth + 1) / 2
  val dstChromaHeight = (dstHeight + 1) / 2
  val uOk = copyPlane(
    proxy.planes[1].buffer, srcChromaWidth, srcChromaHeight, proxy.planes[1].rowStride, proxy.planes[1].pixelStride,
    image.planes[1].buffer, dstChromaWidth, dstChromaHeight, image.planes[1].rowStride, image.planes[1].pixelStride,
  )
  if (!uOk) return false
  return copyPlane(
    proxy.planes[2].buffer, srcChromaWidth, srcChromaHeight, proxy.planes[2].rowStride, proxy.planes[2].pixelStride,
    image.planes[2].buffer, dstChromaWidth, dstChromaHeight, image.planes[2].rowStride, image.planes[2].pixelStride,
  )
}

private class YuvFillScratch {
  var dstW: Int = 0
  var dstH: Int = 0
  var srcW: Int = 0
  var srcH: Int = 0
  var yRowStride: Int = 0
  var yPixelStride: Int = 0
  var uRowStride: Int = 0
  var uPixelStride: Int = 0
  var vRowStride: Int = 0
  var vPixelStride: Int = 0

  var yRowOffsets: IntArray = IntArray(0)
  var yColOffsets: IntArray = IntArray(0)
  var uRowOffsets: IntArray = IntArray(0)
  var uColOffsets: IntArray = IntArray(0)
  var vRowOffsets: IntArray = IntArray(0)
  var vColOffsets: IntArray = IntArray(0)

  var yBytes: ByteArray = ByteArray(0)
  var uBytes: ByteArray = ByteArray(0)
  var vBytes: ByteArray = ByteArray(0)
  var uvBytes: ByteArray = ByteArray(0)
  var yRowBytes: ByteArray = ByteArray(0)
  var uRowBytes: ByteArray = ByteArray(0)
  var vRowBytes: ByteArray = ByteArray(0)
  var yMaxOffset: Int = 0
  var uMaxOffset: Int = 0
  var vMaxOffset: Int = 0

  fun prepare(
    srcW: Int,
    srcH: Int,
    dstW: Int,
    dstH: Int,
    yRowStride: Int,
    yPixelStride: Int,
    uRowStride: Int,
    uPixelStride: Int,
    vRowStride: Int,
    vPixelStride: Int,
  ) {
    val sameGeometry = this.dstW == dstW && this.dstH == dstH && this.srcW == srcW && this.srcH == srcH &&
      this.yRowStride == yRowStride && this.yPixelStride == yPixelStride &&
      this.uRowStride == uRowStride && this.uPixelStride == uPixelStride &&
      this.vRowStride == vRowStride && this.vPixelStride == vPixelStride
    if (sameGeometry) return
    this.dstW = dstW
    this.dstH = dstH
    this.srcW = srcW
    this.srcH = srcH
    this.yRowStride = yRowStride
    this.yPixelStride = yPixelStride
    this.uRowStride = uRowStride
    this.uPixelStride = uPixelStride
    this.vRowStride = vRowStride
    this.vPixelStride = vPixelStride
    val ySize = dstW * dstH
    val chromaW = dstW / 2
    val chromaH = dstH / 2
    val chromaSize = chromaW * chromaH
    if (yBytes.size != ySize) yBytes = ByteArray(ySize)
    if (uBytes.size != chromaSize) uBytes = ByteArray(chromaSize)
    if (vBytes.size != chromaSize) vBytes = ByteArray(chromaSize)
    if (uvBytes.size != chromaSize * 2) uvBytes = ByteArray(chromaSize * 2)
    if (yRowOffsets.size != dstH) yRowOffsets = IntArray(dstH)
    if (yColOffsets.size != dstW) yColOffsets = IntArray(dstW)
    for (y in 0 until dstH) {
      val sy = ((y * srcH) / dstH).coerceIn(0, srcH - 1)
      yRowOffsets[y] = sy * yRowStride
    }
    for (x in 0 until dstW) {
      val sx = ((x * srcW) / dstW).coerceIn(0, srcW - 1)
      yColOffsets[x] = sx * yPixelStride
    }
    yMaxOffset = yColOffsets.maxOrNull() ?: 0
    if (yRowBytes.size != yMaxOffset + 1) yRowBytes = ByteArray(yMaxOffset + 1)
    val srcChromaW = (srcW + 1) / 2
    val srcChromaH = (srcH + 1) / 2
    if (uRowOffsets.size != chromaH) uRowOffsets = IntArray(chromaH)
    if (uColOffsets.size != chromaW) uColOffsets = IntArray(chromaW)
    if (vRowOffsets.size != chromaH) vRowOffsets = IntArray(chromaH)
    if (vColOffsets.size != chromaW) vColOffsets = IntArray(chromaW)
    for (cy in 0 until chromaH) {
      val sy = ((cy * srcChromaH) / chromaH).coerceIn(0, srcChromaH - 1)
      uRowOffsets[cy] = sy * uRowStride
      vRowOffsets[cy] = sy * vRowStride
    }
    for (cx in 0 until chromaW) {
      val sx = ((cx * srcChromaW) / chromaW).coerceIn(0, srcChromaW - 1)
      uColOffsets[cx] = sx * uPixelStride
      vColOffsets[cx] = sx * vPixelStride
    }
    uMaxOffset = uColOffsets.maxOrNull() ?: 0
    vMaxOffset = vColOffsets.maxOrNull() ?: 0
    if (uRowBytes.size != uMaxOffset + 1) uRowBytes = ByteArray(uMaxOffset + 1)
    if (vRowBytes.size != vMaxOffset + 1) vRowBytes = ByteArray(vMaxOffset + 1)
  }
}

private fun fillYuvBuffer(
  proxy: ImageProxy,
  buffer: ByteBuffer,
  colorFormat: Int,
  dstWidth: Int,
  dstHeight: Int,
  scratch: YuvFillScratch,
): Int {
  if (proxy.planes.size < 3 || dstWidth <= 0 || dstHeight <= 0) return 0
  return try {
    val srcW = proxy.width
    val srcH = proxy.height
    if (srcW <= 0 || srcH <= 0) return 0
    val yPlane = proxy.planes[0]
    val uPlane = proxy.planes[1]
    val vPlane = proxy.planes[2]
    val dstW = dstWidth - dstWidth % 2
    val dstH = dstHeight - dstHeight % 2
    if (dstW <= 0 || dstH <= 0) return 0
    val ySize = dstW * dstH
    val chromaW = dstW / 2
    val chromaH = dstH / 2
    scratch.prepare(
      srcW = srcW,
      srcH = srcH,
      dstW = dstW,
      dstH = dstH,
      yRowStride = yPlane.rowStride,
      yPixelStride = yPlane.pixelStride,
      uRowStride = uPlane.rowStride,
      uPixelStride = uPlane.pixelStride,
      vRowStride = vPlane.rowStride,
      vPixelStride = vPlane.pixelStride,
    )
    val yBytes = scratch.yBytes
    val uBytes = scratch.uBytes
    val vBytes = scratch.vBytes
    val yRowBytes = scratch.yRowBytes
    val uRowBytes = scratch.uRowBytes
    val vRowBytes = scratch.vRowBytes
    val srcY = yPlane.buffer.duplicate()
    val srcU = uPlane.buffer.duplicate()
    val srcV = vPlane.buffer.duplicate()
    val yRowOffsets = scratch.yRowOffsets
    val yColOffsets = scratch.yColOffsets
    val planar = colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
    val yLimit = srcY.limit()
    val yMaxOffset = scratch.yMaxOffset
    val yColsIdentity = srcW == dstW && yPlane.pixelStride == 1
    for (y in 0 until dstH) {
      val base = yRowOffsets[y]
      if (base < 0 || base >= yLimit) return 0
      val readLen = minOf(yRowBytes.size, yLimit - base)
      if (readLen <= yMaxOffset) return 0
      srcY.position(base)
      srcY.get(yRowBytes, 0, readLen)
      val dstRow = y * dstW
      if (yColsIdentity) {
        System.arraycopy(yRowBytes, 0, yBytes, dstRow, dstW)
      } else {
        for (x in 0 until dstW) yBytes[dstRow + x] = yRowBytes[yColOffsets[x]]
      }
    }
    val uRowOffsets = scratch.uRowOffsets
    val uColOffsets = scratch.uColOffsets
    val vRowOffsets = scratch.vRowOffsets
    val vColOffsets = scratch.vColOffsets
    val uLimit = srcU.limit()
    val vLimit = srcV.limit()
    val uMaxOffset = scratch.uMaxOffset
    val vMaxOffset = scratch.vMaxOffset
    val srcChromaW = (srcW + 1) / 2
    val uColsIdentity = srcChromaW == chromaW && uPlane.pixelStride == 1
    val vColsIdentity = srcChromaW == chromaW && vPlane.pixelStride == 1
    for (cy in 0 until chromaH) {
      val uBase = uRowOffsets[cy]
      val vBase = vRowOffsets[cy]
      if (uBase < 0 || uBase >= uLimit || vBase < 0 || vBase >= vLimit) return 0
      val uReadLen = minOf(uRowBytes.size, uLimit - uBase)
      val vReadLen = minOf(vRowBytes.size, vLimit - vBase)
      if (uReadLen <= uMaxOffset || vReadLen <= vMaxOffset) return 0
      srcU.position(uBase)
      srcU.get(uRowBytes, 0, uReadLen)
      srcV.position(vBase)
      srcV.get(vRowBytes, 0, vReadLen)
      val dstRow = cy * chromaW
      if (uColsIdentity && vColsIdentity) {
        System.arraycopy(uRowBytes, 0, uBytes, dstRow, chromaW)
        System.arraycopy(vRowBytes, 0, vBytes, dstRow, chromaW)
      } else {
        for (cx in 0 until chromaW) {
          uBytes[dstRow + cx] = uRowBytes[uColOffsets[cx]]
          vBytes[dstRow + cx] = vRowBytes[vColOffsets[cx]]
        }
      }
    }
    buffer.clear()
    buffer.put(yBytes, 0, ySize)
    if (planar) {
      buffer.put(uBytes, 0, chromaW * chromaH)
      buffer.put(vBytes, 0, chromaW * chromaH)
    } else {
      // Semi-planar (NV12) and the Flexible fallback: Y plane followed by interleaved U/V.
      val uvBytes = scratch.uvBytes
      val n = chromaW * chromaH
      var src = 0
      var out = 0
      while (src < n) {
        uvBytes[out++] = uBytes[src]
        uvBytes[out++] = vBytes[src]
        src += 1
      }
      buffer.put(uvBytes, 0, n * 2)
    }
    val size = buffer.position()
    buffer.flip()
    size
  } catch (_: Throwable) {
    0
  }
}

private class PopopxLiveVideoEncoder(
  private val codec: MediaCodec,
  private val assembler: PopopxLiveSegmentAssembler,
  initialBitrateBps: Int,
  private val colorFormat: Int,
  private val frameWidth: Int,
  private val frameHeight: Int,
) {
  private var appliedBitrateBps = initialBitrateBps
  private var latestPtsUs = 0L
  private var nextSyncAtUs = Long.MIN_VALUE
  private var loggedFailure = false
  private var loggedSyncFailure = false
  private val yuvScratch = YuvFillScratch()
  private val segmentDurationUs = LIVE_SEGMENT_DURATION_MS * 1_000L

  @Synchronized
  fun feed(proxy: ImageProxy, ptsUs: Long): Boolean {
    if (nextSyncAtUs == Long.MIN_VALUE || ptsUs >= nextSyncAtUs) {
      val requested = runCatching {
        val params = Bundle()
        params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        codec.setParameters(params)
        true
      }.getOrDefault(false)
      if (!requested && !loggedSyncFailure) {
        loggedSyncFailure = true
        Log.w("POPOPX_LIVE", "video_sync_request_failed pts_us=$ptsUs")
      }
      nextSyncAtUs = ptsUs + segmentDurationUs
    }
    var queued = false
    val inputIndex = runCatching { codec.dequeueInputBuffer(4_000L) }.getOrDefault(-1)
    if (inputIndex >= 0) {
      val image = if (colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible) {
        runCatching { codec.getInputImage(inputIndex) }.getOrNull()
      } else null
      if (image != null && copyProxyToEncoderImage(proxy, image)) {
        queued = runCatching {
          codec.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0)
          true
        }.getOrDefault(false)
      } else {
        val input = runCatching { codec.getInputBuffer(inputIndex) }.getOrNull()
        val filled = if (input != null) fillYuvBuffer(proxy, input, colorFormat, frameWidth, frameHeight, yuvScratch) else 0
        if (filled > 0) {
          queued = runCatching {
            codec.queueInputBuffer(inputIndex, 0, filled, ptsUs, 0)
            true
          }.getOrDefault(false)
        } else {
          if (!loggedFailure) {
            loggedFailure = true
            Log.w("POPOPX_LIVE", "video_encoder_input_failed color=${colorFormat} proxy=${proxy.width}x${proxy.height}")
          }
          runCatching { codec.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0) }
        }
      }
      if (queued) latestPtsUs = max(latestPtsUs, ptsUs)
    }
    drainCodecOutput(codec, assembler, TAG_VIDEO, TAG_VIDEO_CONFIG)
    return queued
  }

  @Synchronized
  fun updateTargetBitrate(bitrateBps: Int) {
    val clean = bitrateBps.coerceIn(200_000, 12_000_000)
    if (clean == appliedBitrateBps) return
    appliedBitrateBps = clean
    runCatching {
      val params = Bundle()
      params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clean)
      codec.setParameters(params)
    }
  }

  @Synchronized
  fun finish() {
    runCatching {
      val inputIndex = codec.dequeueInputBuffer(10_000L)
      if (inputIndex >= 0) {
        codec.queueInputBuffer(inputIndex, 0, 0, latestPtsUs + 1_000L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
      }
    }
    val deadline = SystemClock.elapsedRealtime() + 800L
    while (SystemClock.elapsedRealtime() < deadline) {
      if (drainCodecOutput(codec, assembler, TAG_VIDEO, TAG_VIDEO_CONFIG)) break
      runCatching { Thread.sleep(2L) }
    }
    runCatching { codec.stop() }
    runCatching { codec.release() }
  }
}

private fun createLiveVideoEncoder(
  preferred: PopopxVideoCodec,
  width: Int,
  height: Int,
  bitrateBps: Int,
  frameRate: Int,
  assembler: PopopxLiveSegmentAssembler,
): PopopxLiveVideoEncoder? {
  val spec = PopopxHardwareEncodeSpec(
    videoCodec = preferred,
    audioCodec = PopopxAudioCodec.AAC_LC,
    width = width,
    height = height,
    bitrateBps = bitrateBps.coerceIn(200_000, 12_000_000),
    frameRate = frameRate.coerceIn(1, 30),
    gopSeconds = LIVE_GOP_SECONDS,
    audioBitrateBps = LIVE_AUDIO_BITRATE_BPS,
    audioSampleRateHz = LIVE_AUDIO_SAMPLE_RATE,
    audioChannelCount = LIVE_AUDIO_CHANNELS,
  )
  if (!spec.isValid()) {
    Log.w("POPOPX_LIVE", "video_encoder_spec_invalid size=${width}x$height bitrate=${bitrateBps} fps=$frameRate")
    return null
  }
  val codecOrder = if (preferred == PopopxVideoCodec.HEVC) {
    listOf(PopopxVideoCodec.HEVC, PopopxVideoCodec.H264)
  } else {
    listOf(PopopxVideoCodec.H264, PopopxVideoCodec.HEVC)
  }
  val infos = codecInfos()
  for (option in codecOrder) {
    val matching = infos.filter { info ->
      info.isEncoder && info.supportedTypes.any { it.equals(option.mimeType, ignoreCase = true) }
    }
    val ordered = matching.filter { isHardwareCodec(it) } + matching.filterNot { isHardwareCodec(it) }
    if (ordered.isEmpty()) {
      Log.w("POPOPX_LIVE", "video_encoder_none mime=${option.mimeType} codecs=${infos.size}")
    }
    for (info in ordered) {
      val caps = runCatching { info.getCapabilitiesForType(option.mimeType) }.getOrNull()
      val formats = caps?.colorFormats?.toList() ?: emptyList()
      val colorFormat = supportedYuvColorFormat(info, option.mimeType)
      if (colorFormat == null) {
        Log.w("POPOPX_LIVE", "video_encoder_no_yuv name=${info.name} mime=${option.mimeType} colorFormats=$formats")
        continue
      }
      val codec = runCatching { MediaCodec.createByCodecName(info.name) }.getOrNull() ?: continue
      val started = runCatching {
        val format = MediaFormat.createVideoFormat(option.mimeType, width, height).apply {
          setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
          setInteger(MediaFormat.KEY_BIT_RATE, spec.bitrateBps)
          setInteger(MediaFormat.KEY_FRAME_RATE, spec.frameRate)
          // Fallback IDR interval is 1 s; segment boundaries request sync frames every 800 ms explicitly.
          setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, spec.gopSeconds)
          setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        true
      }.getOrDefault(false)
      if (started) {
        Log.w("POPOPX_LIVE", "video_encoder_selected name=${info.name} mime=${option.mimeType} color=$colorFormat size=${width}x$height")
        return PopopxLiveVideoEncoder(codec, assembler, spec.bitrateBps, colorFormat, width, height)
      }
      Log.w("POPOPX_LIVE", "video_encoder_start_failed name=${info.name} color=$colorFormat")
      runCatching { codec.release() }
    }
  }
  // Last resort: let the platform choose an AVC encoder if the codec list probe was unavailable.
  val fallback = runCatching {
    val codec = MediaCodec.createEncoderByType(PopopxVideoCodec.H264.mimeType)
    val format = MediaFormat.createVideoFormat(PopopxVideoCodec.H264.mimeType, width, height).apply {
      setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
      setInteger(MediaFormat.KEY_BIT_RATE, spec.bitrateBps)
      setInteger(MediaFormat.KEY_FRAME_RATE, spec.frameRate)
      setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, spec.gopSeconds)
      setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
    }
    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    codec.start()
    PopopxLiveVideoEncoder(codec, assembler, spec.bitrateBps, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible, width, height)
  }.getOrNull().also { if (it != null) Log.w("POPOPX_LIVE", "video_encoder_fallback size=${width}x$height") else Log.w("POPOPX_LIVE", "video_encoder_fallback_failed") }
  return fallback
}

private fun createAacLcEncoder(audioBitrateBps: Int = LIVE_AUDIO_BITRATE_BPS): MediaCodec? {
  val format = MediaFormat.createAudioFormat(
    PopopxAudioCodec.AAC_LC.mimeType,
    LIVE_AUDIO_SAMPLE_RATE,
    LIVE_AUDIO_CHANNELS,
  ).apply {
    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
    setInteger(MediaFormat.KEY_BIT_RATE, audioBitrateBps.coerceIn(LIVE_AUDIO_MIN_BITRATE_BPS, LIVE_AUDIO_BITRATE_BPS))
    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
  }
  val infos = codecInfos().filter { info ->
    info.isEncoder && info.supportedTypes.any { it.equals(PopopxAudioCodec.AAC_LC.mimeType, ignoreCase = true) }
  }
  val ordered = infos.filter { isHardwareCodec(it) } + infos.filterNot { isHardwareCodec(it) }
  for (info in ordered) {
    val codec = runCatching { MediaCodec.createByCodecName(info.name) }.getOrNull() ?: continue
    val started = runCatching {
      codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
      codec.start()
      true
    }.getOrDefault(false)
    if (started) return codec
    runCatching { codec.release() }
  }
  return runCatching {
    val codec = MediaCodec.createEncoderByType(PopopxAudioCodec.AAC_LC.mimeType)
    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    codec.start()
    codec
  }.getOrNull()
}

private fun pcmEnergyDbfs(pcm: ByteArray, byteCount: Int): Double {
  val samples = byteCount / 2
  if (samples <= 0) return -100.0
  var sum = 0.0
  for (i in 0 until samples) {
    val lo = pcm[i * 2].toInt() and 0xFF
    val hi = pcm[i * 2 + 1].toInt()
    val sample = ((hi shl 8) or lo).toShort().toDouble() / 32768.0
    sum += sample * sample
  }
  val rms = kotlin.math.sqrt(sum / samples.toDouble())
  if (rms <= 0.0) return -100.0
  return (20.0 * kotlin.math.log10(rms)).coerceIn(-100.0, 0.0)
}

private fun runAacCapture(
  assembler: PopopxLiveSegmentAssembler,
  audioBitrateBps: Int,
  captureWallOffsetUs: Long,
  onEnergy: (Double) -> Unit,
  active: () -> Boolean,
) {
  val codec = createAacLcEncoder(audioBitrateBps) ?: run {
    Log.w("POPOPX_LIVE", "audio_encoder_none bitrate=$audioBitrateBps")
    return
  }
  var recorder: AudioRecord? = null
  var echoCanceler: AcousticEchoCanceler? = null
  var noiseSuppressor: NoiseSuppressor? = null
  try {
    val minBuffer = AudioRecord.getMinBufferSize(
      LIVE_AUDIO_SAMPLE_RATE,
      AudioFormat.CHANNEL_IN_MONO,
      AudioFormat.ENCODING_PCM_16BIT,
    )
    if (minBuffer <= 0) return
    val bufferSize = max(minBuffer * 2, 8_192)
    fun createRecorder(source: Int): AudioRecord? {
      val created = runCatching {
        AudioRecord(
          source,
          LIVE_AUDIO_SAMPLE_RATE,
          AudioFormat.CHANNEL_IN_MONO,
          AudioFormat.ENCODING_PCM_16BIT,
          bufferSize,
        )
      }.getOrNull() ?: return null
      if (created.state == AudioRecord.STATE_INITIALIZED) return created
      runCatching { created.release() }
      return null
    }
    var sourceUsed = MediaRecorder.AudioSource.VOICE_COMMUNICATION
    recorder = createRecorder(sourceUsed)
    if (recorder == null) {
      sourceUsed = MediaRecorder.AudioSource.MIC
      recorder = createRecorder(sourceUsed)
    }
    val activeRecorder = recorder ?: return
    val aecAvailable = AcousticEchoCanceler.isAvailable()
    val nsAvailable = NoiseSuppressor.isAvailable()
    if (aecAvailable) {
      echoCanceler = runCatching { AcousticEchoCanceler.create(activeRecorder.audioSessionId) }.getOrNull()
      runCatching { echoCanceler?.enabled = true }
    }
    if (nsAvailable) {
      noiseSuppressor = runCatching { NoiseSuppressor.create(activeRecorder.audioSessionId) }.getOrNull()
      runCatching { noiseSuppressor?.enabled = true }
    }
    Log.w(
      "POPOPX_LIVE",
      "audio_effects source=${if (sourceUsed == MediaRecorder.AudioSource.VOICE_COMMUNICATION) "voice_comm" else "mic"} " +
        "aec_avail=$aecAvailable ns_avail=$nsAvailable aec=${echoCanceler?.enabled == true} " +
        "ns=${noiseSuppressor?.enabled == true} bitrate=$audioBitrateBps",
    )
    activeRecorder.startRecording()
    // Audio and video emit absolute wall-clock PTS (µs) so the viewer can compare playback against the live clock.
    val audioStartOffsetUs = captureWallOffsetUs + SystemClock.elapsedRealtimeNanos() / 1_000L
    val pcm = ByteArray(4_096)
    var totalBytes = 0L
    var lastEnergyAtMs = 0L
    while (active()) {
      val read = activeRecorder.read(pcm, 0, pcm.size)
      if (read <= 0) {
        if (read < 0) break else continue
      }
      val energyAtMs = SystemClock.elapsedRealtime()
      if (energyAtMs - lastEnergyAtMs >= 200L) {
        lastEnergyAtMs = energyAtMs
        runCatching { onEnergy(pcmEnergyDbfs(pcm, read)) }
      }
      val ptsUs = audioStartOffsetUs + totalBytes * 1_000_000L / (LIVE_AUDIO_SAMPLE_RATE * 2L)
      totalBytes += read.toLong()
      var queued = false
      val inputIndex = runCatching { codec.dequeueInputBuffer(5_000L) }.getOrDefault(-1)
      if (inputIndex >= 0) {
        val input = runCatching { codec.getInputBuffer(inputIndex) }.getOrNull()
        queued = if (input != null && input.capacity() >= read) {
          runCatching {
            input.clear()
            input.put(pcm, 0, read)
            codec.queueInputBuffer(inputIndex, 0, read, ptsUs, 0)
            true
          }.getOrDefault(false)
        } else {
          runCatching { codec.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0) }
          false
        }
      }
      if (!queued) {
        // Drain output and retry once so a short input queue does not silently drop PCM chunks.
        drainCodecOutput(codec, assembler, TAG_AUDIO, TAG_AUDIO_CONFIG)
        val retry = runCatching { codec.dequeueInputBuffer(5_000L) }.getOrDefault(-1)
        if (retry >= 0) {
          val input = runCatching { codec.getInputBuffer(retry) }.getOrNull()
          if (input != null && input.capacity() >= read) {
            runCatching {
              input.clear()
              input.put(pcm, 0, read)
              codec.queueInputBuffer(retry, 0, read, ptsUs, 0)
            }
          } else {
            runCatching { codec.queueInputBuffer(retry, 0, 0, ptsUs, 0) }
          }
        }
      }
      drainCodecOutput(codec, assembler, TAG_AUDIO, TAG_AUDIO_CONFIG)
    }
    val eosPts = audioStartOffsetUs + totalBytes * 1_000_000L / (LIVE_AUDIO_SAMPLE_RATE * 2L)
    val eosIndex = runCatching { codec.dequeueInputBuffer(10_000L) }.getOrDefault(-1)
    if (eosIndex >= 0) {
      runCatching { codec.queueInputBuffer(eosIndex, 0, 0, eosPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM) }
    }
    val deadline = SystemClock.elapsedRealtime() + 800L
    while (SystemClock.elapsedRealtime() < deadline) {
      if (drainCodecOutput(codec, assembler, TAG_AUDIO, TAG_AUDIO_CONFIG)) break
      Thread.sleep(2L)
    }
  } catch (_: Throwable) {
  } finally {
    runCatching { echoCanceler?.release() }
    runCatching { noiseSuppressor?.release() }
    runCatching { recorder?.stop() }
    runCatching { recorder?.release() }
    runCatching { codec.stop() }
    runCatching { codec.release() }
  }
}

@Composable
actual fun PopopxLiveCaptureSurface(
  frontCamera: Boolean,
  microphoneEnabled: Boolean,
  cameraEnabled: Boolean,
  qualityPreset: PopopxQualityPreset,
  targetVideoBitrateBps: Int,
  audioBitrateBps: Int,
  shortEdgeOverride: Int?,
  modifier: Modifier,
  onSegment: (ByteArray) -> Unit,
  onUplinkSample: (queueDelayMs: Long, packetLossRate: Double) -> Unit,
  onAudioEnergyDbfs: (Double) -> Unit,
) {
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val latestOnSegment by rememberUpdatedState(onSegment)
  val latestOnUplink by rememberUpdatedState(onUplinkSample)
  val latestOnAudioEnergy by rememberUpdatedState(onAudioEnergyDbfs)
  val latestTargetBitrate by rememberUpdatedState(targetVideoBitrateBps)
  val activeShortEdge = (shortEdgeOverride ?: qualityPreset.shortEdge).coerceAtLeast(144)
  val captureWallOffsetUs = remember { System.currentTimeMillis() * 1_000L - SystemClock.elapsedRealtimeNanos() / 1_000L }
  val assembler = remember {
    PopopxLiveSegmentAssembler(
      onSegment = { bytes -> latestOnSegment(bytes) },
      onUplinkSample = { delayMs, loss -> latestOnUplink(delayMs, loss) },
    )
  }
  DisposableEffect(assembler) {
    onDispose { assembler.close() }
  }
  var permissionsTick by remember { mutableStateOf(0) }
  val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
    permissionsTick++
  }
  LaunchedEffect(frontCamera, microphoneEnabled, cameraEnabled) {
    val needed = buildList {
      if (cameraEnabled && !granted(context, Manifest.permission.CAMERA)) add(Manifest.permission.CAMERA)
      if (microphoneEnabled && !granted(context, Manifest.permission.RECORD_AUDIO)) add(Manifest.permission.RECORD_AUDIO)
    }
    if (needed.isNotEmpty()) runCatching { launcher.launch(needed.toTypedArray()) }
  }
  val hasCamera = granted(context, Manifest.permission.CAMERA)
  val hasMic = granted(context, Manifest.permission.RECORD_AUDIO)
  @Suppress("UNUSED_EXPRESSION") permissionsTick

  val previewView = remember { mutableStateOf<PreviewView?>(null) }
  val providerFuture by produceState<com.google.common.util.concurrent.ListenableFuture<ProcessCameraProvider>?>(initialValue = null) {
    value = runCatching { ProcessCameraProvider.getInstance(context) }.getOrNull()
  }
  val provider by produceState<ProcessCameraProvider?>(initialValue = null, providerFuture) {
    val future = providerFuture ?: return@produceState
    value = runCatching { future.get() }.getOrNull()
  }
  val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
  DisposableEffect(Unit) { onDispose { analysisExecutor.shutdown() } }
  val videoEncoderRef = remember { AtomicReference<PopopxLiveVideoEncoder?>(null) }
  LaunchedEffect(targetVideoBitrateBps) {
    videoEncoderRef.get()?.updateTargetBitrate(targetVideoBitrateBps)
  }

  val cameraActive = cameraEnabled && hasCamera
  Box(modifier.fillMaxSize().background(Color(0xFF101219))) {
    if (cameraEnabled && !hasCamera) {
      // Missing camera permission must never block the independent microphone pipeline.
      Text(
        "LIVE",
        color = Color.White.copy(alpha = 0.35f),
        modifier = Modifier.align(Alignment.Center),
      )
    }
    if (cameraActive) {
      AndroidView(
        factory = { ctx ->
          PreviewView(ctx).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
          }
        },
        modifier = Modifier.fillMaxSize(),
        update = { previewView.value = it },
      )
      val preview = previewView.value
      val cameraProvider = provider
      if (preview != null && cameraProvider != null) {
        LaunchedEffect(preview, cameraProvider, frontCamera, qualityPreset, activeShortEdge) {
        val preferredLens = if (frontCamera) CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
        val fallbackLens = if (frontCamera) CameraSelector.LENS_FACING_BACK else CameraSelector.LENS_FACING_FRONT
        val analysis = ImageAnalysis.Builder()
          .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
          .setImageQueueDepth(1)
          .setResolutionSelector(
            ResolutionSelector.Builder()
              .setResolutionStrategy(
                ResolutionStrategy(
                  targetResolutionFor(activeShortEdge),
                  ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                )
              )
              .build()
          )
          .build()
        val frameRate = qualityPreset.frameRate.coerceIn(1, 30)
        val minFrameIntervalUs = 1_000_000L / frameRate
        var lastEncodedAtUs = Long.MIN_VALUE
        var latestPtsUs = -1L
        var localEncoder: PopopxLiveVideoEncoder? = null
        var loggedFirstFrame = false
        var loggedFormat = false
        val sessionActive = java.util.concurrent.atomic.AtomicBoolean(true)
        val analyzerLock = Any()
        fun handleFrame(proxy: ImageProxy) {
          if (!loggedFirstFrame) {
            loggedFirstFrame = true
            Log.w("POPOPX_LIVE", "analyzer_first_frame format=${proxy.format} size=${proxy.width}x${proxy.height}")
          }
          if (proxy.format != ImageFormat.YUV_420_888) {
            if (!loggedFormat) {
              loggedFormat = true
              Log.w("POPOPX_LIVE", "analyzer_non_yuv format=${proxy.format}")
            }
            return
          }
          var encoder = localEncoder
          if (encoder == null) {
            val (width, height) = scaleToPreset(proxy.width, proxy.height, activeShortEdge)
            val bitrate = latestTargetBitrate.coerceIn(
              200_000,
              qualityPreset.targetBitrateBps.coerceAtLeast(200_000),
            )
            val created = createLiveVideoEncoder(
              PopopxVideoCodec.H264,
              width,
              height,
              bitrate,
              frameRate,
              assembler,
            )
            if (created != null) {
              localEncoder = created
              videoEncoderRef.set(created)
              encoder = created
            }
          }
          if (encoder != null) {
            val nowUs = captureWallOffsetUs + SystemClock.elapsedRealtimeNanos() / 1_000L
            if (lastEncodedAtUs == Long.MIN_VALUE || nowUs - lastEncodedAtUs >= minFrameIntervalUs - 3_000L) {
              val ptsUs = max(nowUs, latestPtsUs + 1L)
              val queued = encoder.feed(proxy, ptsUs)
              assembler.recordVideoFrame(queued)
              if (queued) {
                latestPtsUs = ptsUs
                lastEncodedAtUs = nowUs
              }
            }
          }
        }
        analysis.setAnalyzer(analysisExecutor) { proxy ->
          try {
            synchronized(analyzerLock) {
              if (sessionActive.get()) handleFrame(proxy)
            }
          } catch (_: Throwable) {
          } finally {
            runCatching { proxy.close() }
          }
        }
        val previewUseCase = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
        var boundLens: Int? = null
        var lastBindError: String? = null
        for (lens in listOf(preferredLens, fallbackLens)) {
          val selector = CameraSelector.Builder().requireLensFacing(lens).build()
          try {
            cameraProvider.bindToLifecycle(lifecycleOwner, selector, previewUseCase, analysis)
            boundLens = lens
            break
          } catch (e: Throwable) {
            lastBindError = e::class.simpleName
          }
        }
        if (boundLens == null) {
          Log.w("POPOPX_LIVE", "camera_bind_failed reason=${lastBindError ?: "unknown"}")
          runCatching { analysis.clearAnalyzer() }
          return@LaunchedEffect
        }
        Log.w(
          "POPOPX_LIVE",
          "camera_bind_ok lens=${if (boundLens == CameraSelector.LENS_FACING_FRONT) "front" else "back"} " +
            "requested=${if (frontCamera) "front" else "back"} size=$activeShortEdge",
        )
        try {
          awaitCancellation()
        } finally {
          sessionActive.set(false)
          synchronized(analyzerLock) {}
          runCatching { analysis.clearAnalyzer() }
          runCatching { cameraProvider.unbind(previewUseCase, analysis) }
          localEncoder?.let { encoder ->
            if (videoEncoderRef.compareAndSet(encoder, null)) {
              runCatching { encoder.finish() }
            }
          }
        }
        }
      }
    }
  }

  if (microphoneEnabled && hasMic) {
    LaunchedEffect(microphoneEnabled, hasMic, assembler, audioBitrateBps, captureWallOffsetUs) {
      val job = launch(Dispatchers.IO) {
        runCatching {
          runAacCapture(assembler, audioBitrateBps, captureWallOffsetUs, { dbfs -> latestOnAudioEnergy(dbfs) }) { isActive }
        }
      }
      try {
        awaitCancellation()
      } finally {
        job.cancel()
      }
    }
  }
}
