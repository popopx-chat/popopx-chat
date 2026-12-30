package chat.popopx.common.media

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.Image
import android.media.MediaCodecInfo
import chat.popopx.common.platform.Log
import java.nio.ByteBuffer

// Buffer plumbing for the transcode loop: one decoder frame into the encoder, one encoded frame into the muxer.
//
// The muxer cannot be started before the encoder reports its output format, because that is where the SPS/PPS live,
// and `MediaMuxer` refuses a track added after `start()`. So the pre-encoded AAC-LC audio track — if the clip has
// one — is registered in that same moment, which is the only reason this class knows about audio at all.
//
// A drain call that finds nothing queued returns "keep going" rather than "done": the encoder is free to hold a
// frame until the next one arrives, and only its end-of-stream flag closes the file.

internal class PopopxEncoderSink(
  private val encoder: MediaCodec,
  private val muxer: MediaMuxer,
  private val audioFormat: MediaFormat?,
  private val encoderColorFormat: Int = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
  private val targetWidth: Int = 0,
  private val targetHeight: Int = 0,
) {
  var videoTrack = -1
    private set
  var audioTrack = -1
    private set

  private var started = false
  private var sawEndOfStream = false

  /** True once the encoder has emitted its end-of-stream buffer, which is when the file may be closed. */
  val finished: Boolean get() = sawEndOfStream

  /** False when the encoder could not take the frame, which the caller treats as a failed transcode. */
  fun accept(
    decoder: MediaCodec,
    decoderIndex: Int,
    decoderInfo: MediaCodec.BufferInfo,
    endOfStream: Boolean,
  ): Boolean {
    val inputIndex = dequeueInput() ?: run {
      Log.w("POPOPX_LIVE", "encoder_sink_no_input_index")
      return false
    }
    val input = encoder.getInputBuffer(inputIndex) ?: run {
      Log.w("POPOPX_LIVE", "encoder_sink_no_input_buffer")
      return false
    }
    input.clear()
    if (endOfStream) {
      encoder.queueInputBuffer(inputIndex, 0, 0, decoderInfo.presentationTimeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
      return true
    }
    val image = runCatching { decoder.getOutputImage(decoderIndex) }.getOrNull()
    if (image != null && targetWidth > 0 && targetHeight > 0) {
      val written = fillEncoderFromImage(image, input, encoderColorFormat, targetWidth, targetHeight)
      if (written > 0) {
        encoder.queueInputBuffer(inputIndex, 0, written, decoderInfo.presentationTimeUs.coerceAtLeast(0L), 0)
        return true
      }
    }
    val output = decoder.getOutputBuffer(decoderIndex) ?: run {
      Log.w("POPOPX_LIVE", "encoder_sink_no_output_buffer")
      return false
    }
    output.position(decoderInfo.offset)
    output.limit(decoderInfo.offset + decoderInfo.size)
    if (decoderInfo.size > input.remaining()) {
      Log.w("POPOPX_LIVE", "encoder_sink_overflow size=${decoderInfo.size} capacity=${input.remaining()}")
      return false
    }
    input.put(output)
    encoder.queueInputBuffer(inputIndex, 0, decoderInfo.size, decoderInfo.presentationTimeUs.coerceAtLeast(0L), 0)
    return true
  }

  /** Writes every encoded frame currently available. Null means "keep going", an error means abandon the clip. */
  fun drain(): PopopxMediaEngineError? {
    while (true) {
      val info = MediaCodec.BufferInfo()
      when (val index = encoder.dequeueOutputBuffer(info, POPOPX_CODEC_TIMEOUT_US)) {
        MediaCodec.INFO_TRY_AGAIN_LATER -> return null
        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
          if (started) return PopopxMediaEngineError.VIDEO_EXPORT_FAILED
          videoTrack = muxer.addTrack(encoder.outputFormat)
          if (audioFormat != null) audioTrack = muxer.addTrack(audioFormat)
          muxer.start()
          started = true
        }
        MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
        else -> {
          if (index < 0) return PopopxMediaEngineError.VIDEO_EXPORT_FAILED
          val buffer = encoder.getOutputBuffer(index)
          // A partial frame is not a frame; muxing it produces a clip that stops short of its duration.
          if (buffer != null && started && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_PARTIAL_FRAME == 0) {
            muxer.writeSampleData(videoTrack, buffer, info)
          }
          encoder.releaseOutputBuffer(index, false)
          if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
            sawEndOfStream = true
            return null
          }
        }
      }
    }
  }

  /** Writes one pre-encoded AAC-LC sample straight into the new file. [started] is what makes this legal at all. */
  fun writeAudio(buffer: ByteBuffer, info: MediaCodec.BufferInfo): Boolean {
    if (!started || audioTrack < 0) return false
    muxer.writeSampleData(audioTrack, buffer, info)
    return true
  }

  private fun dequeueInput(): Int? {
    repeat(DEQUEUE_ATTEMPTS) {
      val index = encoder.dequeueInputBuffer(POPOPX_CODEC_TIMEOUT_US)
      if (index >= 0) return index
      drain()
    }
    return null
  }

  private companion object {
    /** The encoder input queue is small; emptying the output side is what frees it up again. */
    const val DEQUEUE_ATTEMPTS = 64
  }
}


private fun fillEncoderFromImage(
  image: Image,
  buffer: ByteBuffer,
  colorFormat: Int,
  dstWidth: Int,
  dstHeight: Int,
): Int {
  if (image.planes.size < 3) return 0
  return try {
    val srcW = image.width
    val srcH = image.height
    if (srcW <= 0 || srcH <= 0) return 0
    val dstW = dstWidth - dstWidth % 2
    val dstH = dstHeight - dstHeight % 2
    val yPlane = image.planes[0]
    val uPlane = image.planes[1]
    val vPlane = image.planes[2]
    val yBuf = yPlane.buffer.duplicate()
    val uBuf = uPlane.buffer.duplicate()
    val vBuf = vPlane.buffer.duplicate()
    val ySize = dstW * dstH
    val chromaW = dstW / 2
    val chromaH = dstH / 2
    val yBytes = ByteArray(ySize)
    val uBytes = ByteArray(chromaW * chromaH)
    val vBytes = ByteArray(chromaW * chromaH)
    for (y in 0 until dstH) {
      val sy = if (srcH == dstH) y else ((y.toLong() * srcH) / dstH).toInt().coerceIn(0, srcH - 1)
      val srcRow = sy * yPlane.rowStride
      val dstRow = y * dstW
      for (x in 0 until dstW) {
        val sx = if (srcW == dstW) x else ((x.toLong() * srcW) / dstW).toInt().coerceIn(0, srcW - 1)
        yBytes[dstRow + x] = yBuf.get(srcRow + sx * yPlane.pixelStride)
      }
    }
    val srcChromaW = (srcW + 1) / 2
    val srcChromaH = (srcH + 1) / 2
    for (cy in 0 until chromaH) {
      val sy = if (srcChromaH == chromaH) cy else ((cy.toLong() * srcChromaH) / chromaH).toInt().coerceIn(0, srcChromaH - 1)
      val uRow = sy * uPlane.rowStride
      val vRow = sy * vPlane.rowStride
      val dstRow = cy * chromaW
      for (cx in 0 until chromaW) {
        val sx = if (srcChromaW == chromaW) cx else ((cx.toLong() * srcChromaW) / chromaW).toInt().coerceIn(0, srcChromaW - 1)
        uBytes[dstRow + cx] = uBuf.get(uRow + sx * uPlane.pixelStride)
        vBytes[dstRow + cx] = vBuf.get(vRow + sx * vPlane.pixelStride)
      }
    }
    buffer.clear()
    when (colorFormat) {
      MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar -> {
        buffer.put(yBytes)
        buffer.put(uBytes)
        buffer.put(vBytes)
      }
      else -> {
        buffer.put(yBytes)
        for (i in 0 until uBytes.size) {
          buffer.put(uBytes[i])
          buffer.put(vBytes[i])
        }
      }
    }
    val size = buffer.position()
    buffer.flip()
    size
  } catch (_: Throwable) {
    0
  }
}
