package chat.popopx.common.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.SystemClock
import chat.popopx.common.platform.Log
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

// The video half of the Android media layer: decode, re-encode at the profile the pure function decided, mux.
//
// Why a re-encode rather than a metadata edit of the existing file: the GPS, the maker note and the shoot time of a
// clip live in the container's metadata box, which `MediaMuxer` does not carry over at all — so a remux would strip
// them too. What it would not do is shrink the file, and the engine's fuse rejects an output that is not smaller
// than its input, so a remux is thrown away and the original goes out with its metadata intact. Re-encoding is the
// only path here that satisfies both halves of the iOS rule.
//
// Video uses the best advertised hardware MediaCodec encoder (H.264/HEVC), and audio is decoded and re-encoded to
// AAC-LC through MediaCodec before being remuxed, so the output always carries AAC-LC and never copies opaque
// source metadata. The buffer loop itself is in `PopopxVideoCodecLoop.android.kt`.
//
// This path is compile-verified only: no emulator run was part of this phase, and every failure path deletes its
// output so the core sends the original clip instead of a truncated one.

internal const val POPOPX_CODEC_TIMEOUT_US = 10_000L

internal actual fun popopxTranscodeVideo(
  source: File,
  destination: File,
  profile: PopopxVideoProfile,
): PopopxMediaEngineError? {
  val extractor = MediaExtractor()
  var decoder: MediaCodec? = null
  var encoder: MediaCodec? = null
  var muxer: MediaMuxer? = null
  val capUs = profile.maximumDurationMs?.takeIf { it > 0 }?.let { it * 1_000L }
  val failure = try {
    extractor.setDataSource(source.absolutePath)
    val videoIndex = videoTrackIndex(extractor) ?: return PopopxMediaEngineError.VIDEO_NO_VIDEO_TRACK
    val videoFormat = extractor.formatOf(videoIndex) ?: return PopopxMediaEngineError.VIDEO_NO_VIDEO_TRACK
    val decoderMime = videoFormat.getString(MediaFormat.KEY_MIME) ?: return PopopxMediaEngineError.VIDEO_EXPORT_FAILED
    val encodedAudio = when (val outcome = popopxEncodeAudioTrack(source, capUs)) {
      PopopxAudioEncodeResult.Absent -> null
      PopopxAudioEncodeResult.Failed -> {
        Log.w("POPOPX_LIVE", "transcode_audio_failed")
        return PopopxMediaEngineError.VIDEO_EXPORT_FAILED
      }
      is PopopxAudioEncodeResult.Encoded -> outcome.audio
    }
    Log.w("POPOPX_LIVE", "transcode_audio_ok samples=${encodedAudio?.samples?.size ?: 0}")
    val encoderMime = popopxSelectEncoderMime(profile.videoCodecMime)
    val frameRate = (if (profile.frameRate > 0) profile.frameRate else popopxAverageFrameRate(extractor, videoIndex, videoFormat).toInt())
      .coerceIn(1, 30)
    val gopSeconds = profile.gopSeconds.coerceAtLeast(1)
    val encoderColorFormat = popopxSelectEncoderColorFormat(encoderMime)
    val encoderFormat = MediaFormat.createVideoFormat(
      encoderMime,
      profile.width,
      profile.height,
    ).apply {
      setInteger(MediaFormat.KEY_COLOR_FORMAT, encoderColorFormat)
      setInteger(MediaFormat.KEY_BIT_RATE, profile.bitrateBps)
      setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
      setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, gopSeconds)
    }
    Log.w("POPOPX_LIVE", "transcode_encoder mime=$encoderMime color=$encoderColorFormat size=${profile.width}x${profile.height}")
    decoder = popopxCreateCodec(decoderMime, encoder = false)
    encoder = popopxCreateCodec(encoderMime, encoder = true)
    muxer = MediaMuxer(destination.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    val outcome = popopxRunTranscode(extractor, decoder, encoder, muxer, videoFormat, encoderFormat, videoIndex, encodedAudio, profile, encoderColorFormat)
    Log.w("POPOPX_LIVE", "transcode_loop_result=${outcome?.name ?: "ok"} mime=$encoderMime")
    outcome
  } catch (e: Exception) {
    Log.w("POPOPX_LIVE", "transcode_exception=${e::class.simpleName}:${e.message?.take(120)}")
    PopopxMediaEngineError.VIDEO_EXPORT_FAILED
  } finally {
    runCatching { decoder?.stop() }
    runCatching { decoder?.release() }
    runCatching { encoder?.stop() }
    runCatching { encoder?.release() }
    runCatching { muxer?.stop() }
    runCatching { muxer?.release() }
    runCatching { extractor.release() }
  }
  if (failure != null) destination.delete()
  return failure
}

/** How long the encoder is given to flush the frames it still holds after the last input. */
private const val POPOPX_TRANSCODE_TAIL_MS = 5_000L

private fun popopxIsSoftwareCodecName(name: String): Boolean {
  val lower = name.lowercase()
  return lower.startsWith("omx.google.") || lower.startsWith("c2.android.") || lower.startsWith("omx.android.")
}

private fun popopxCodecIsHardware(info: MediaCodecInfo): Boolean =
  if (Build.VERSION.SDK_INT >= 29) runCatching { info.isHardwareAccelerated }.getOrDefault(false)
  else !popopxIsSoftwareCodecName(info.name)

private fun popopxFindCodecName(mime: String, encoder: Boolean): String? {
  val infos = runCatching {
    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList()
  }.getOrDefault(emptyList())
  val matching = infos.filter { info ->
    info.isEncoder == encoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
  }
  val hardware = matching.filter { popopxCodecIsHardware(it) }
  return (hardware.firstOrNull() ?: matching.firstOrNull())?.name
}

private fun popopxCreateCodec(mime: String, encoder: Boolean): MediaCodec {
  val name = popopxFindCodecName(mime, encoder)
  if (name != null) {
    runCatching { MediaCodec.createByCodecName(name) }.getOrNull()?.let { return it }
  }
  return if (encoder) MediaCodec.createEncoderByType(mime) else MediaCodec.createDecoderByType(mime)
}

/** Prefers a hardware encoder in the requested codec family (HEVC when requested, H.264 fallback). */
private fun popopxSelectEncoderMime(preferred: String): String {
  val candidates = listOf(preferred, MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC).distinct()
  return candidates.firstOrNull { popopxFindCodecName(it, encoder = true) != null }
    ?: preferred.ifBlank { MediaFormat.MIMETYPE_VIDEO_AVC }
}

private fun popopxSelectEncoderColorFormat(mime: String): Int {
  val name = popopxFindCodecName(mime, encoder = true)
  val caps = runCatching {
    val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList()
    infos.firstOrNull { it.name == name }?.getCapabilitiesForType(mime)
  }.getOrNull()
  val formats = caps?.colorFormats?.toSet() ?: emptySet()
  val preferred = listOf(
    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar,
    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar,
    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
  )
  return preferred.firstOrNull { it in formats } ?: MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
}

private data class PopopxAudioSample(
  val bytes: ByteArray,
  val ptsUs: Long,
  val flags: Int,
)

private data class PopopxEncodedAudio(
  val format: MediaFormat,
  val samples: List<PopopxAudioSample>,
)

private sealed class PopopxAudioEncodeResult {
  object Absent : PopopxAudioEncodeResult()
  object Failed : PopopxAudioEncodeResult()
  data class Encoded(val audio: PopopxEncodedAudio) : PopopxAudioEncodeResult()
}

/**
 * The synchronous buffer loop: pull a decoded frame, push it at the encoder, drain whatever the encoder has
 * produced, and stop at the first sign of trouble. Null means the muxer was started and reached end of stream;
 * anything else deletes the partial file upstream so the original clip is sent instead.
 */
private fun popopxRunTranscode(
  extractor: MediaExtractor,
  decoder: MediaCodec,
  encoder: MediaCodec,
  muxer: MediaMuxer,
  videoFormat: MediaFormat,
  encoderFormat: MediaFormat,
  videoIndex: Int,
  audio: PopopxEncodedAudio?,
  profile: PopopxVideoProfile,
  encoderColorFormat: Int,
): PopopxMediaEngineError? {
  // `MediaMuxer` carries the rotation as a hint on the track, and it only accepts quarter turns; an
  // odd angle has no container representation, so it is left out rather than guessed at.
  if (profile.rotationDegrees % 90 == 0) muxer.setOrientationHint(profile.rotationDegrees)
  decoder.configure(videoFormat, null, null, 0)
  encoder.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
  extractor.selectTrack(videoIndex)
  decoder.start()
  encoder.start()

  val sink = PopopxEncoderSink(encoder, muxer, audio?.format, encoderColorFormat, profile.width, profile.height)
  val info = MediaCodec.BufferInfo()
  var inputDone = false
  var outputDone = false
  // The encrypted-profile cap: input past this instant is dropped and end-of-stream is queued in its place, so
  // the tail flush re-encodes the frames held so far and both tracks end together at the cut.
  val capUs = profile.maximumDurationMs?.takeIf { it > 0 }?.let { it * 1_000L }

  while (!outputDone) {
    if (!inputDone) {
      val inputIndex = decoder.dequeueInputBuffer(POPOPX_CODEC_TIMEOUT_US)
      if (inputIndex >= 0) {
        val input = decoder.getInputBuffer(inputIndex)
        val pastCap = capUs != null && extractor.sampleTime >= capUs
        val size = if (input == null || pastCap) -1 else extractor.readSampleData(input, 0)
        if (size < 0) {
          decoder.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
          inputDone = true
        } else {
          decoder.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
          extractor.advance()
        }
      }
    }
    val index = decoder.dequeueOutputBuffer(info, POPOPX_CODEC_TIMEOUT_US)
    when {
      index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
      index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
      index < 0 -> {
        Log.w("POPOPX_LIVE", "transcode_decoder_error index=$index")
        return PopopxMediaEngineError.VIDEO_EXPORT_FAILED
      }
      else -> {
        val endOfStream = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        val accepted = sink.accept(decoder, index, info, endOfStream)
        decoder.releaseOutputBuffer(index, false)
        if (!accepted) {
          Log.w("POPOPX_LIVE", "transcode_encoder_accept_failed size=${info.size}")
          return PopopxMediaEngineError.VIDEO_EXPORT_FAILED
        }
        if (endOfStream) outputDone = true
      }
    }
    sink.drain()?.let {
      Log.w("POPOPX_LIVE", "transcode_encoder_drain_failed=${it.name}")
      return it
    }
  }
  // A hardware encoder holds the last few frames until it is emptied, so the tail is bounded by time, not by
  // iteration count: it stops as soon as the end-of-stream buffer arrives.
  val deadline = SystemClock.elapsedRealtime() + POPOPX_TRANSCODE_TAIL_MS
  while (!sink.finished) {
    sink.drain()?.let { return it }
    if (!sink.finished && SystemClock.elapsedRealtime() >= deadline) {
      Log.w("POPOPX_LIVE", "transcode_tail_timeout")
      return PopopxMediaEngineError.VIDEO_EXPORT_FAILED
    }
  }
  if (audio != null) {
    for (sample in audio.samples) {
      val sampleInfo = MediaCodec.BufferInfo().apply {
        set(0, sample.bytes.size, sample.ptsUs, sample.flags)
      }
      if (!sink.writeAudio(ByteBuffer.wrap(sample.bytes), sampleInfo)) {
        return PopopxMediaEngineError.VIDEO_EXPORT_FAILED
      }
    }
  }
  return null
}

/**
 * Decodes the source audio track and re-encodes it to AAC-LC through MediaCodec, returning the muxer-ready format
 * plus every encoded sample. The source clip might not even be AAC, so a copy would either fail or carry codec
 * parameters of unknown provenance; a fresh AAC-LC encode guarantees the published clip has exactly AAC-LC audio.
 */
private fun popopxEncodeAudioTrack(source: File, capUs: Long?): PopopxAudioEncodeResult {
  val extractor = MediaExtractor()
  var decoder: MediaCodec? = null
  var encoder: MediaCodec? = null
  try {
    extractor.setDataSource(source.absolutePath)
    val audioIndex = audioTrackIndex(extractor) ?: return PopopxAudioEncodeResult.Absent
    val audioFormat = extractor.formatOf(audioIndex) ?: return PopopxAudioEncodeResult.Failed
    val sourceMime = audioFormat.getString(MediaFormat.KEY_MIME) ?: return PopopxAudioEncodeResult.Failed
    val sourceChannels = runCatching { audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }.getOrNull() ?: 1
    if (sourceChannels !in 1..2) return PopopxAudioEncodeResult.Failed
    val sourceRate = runCatching { audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrNull() ?: 44_100
    val sampleRate = sourceRate.coerceIn(8_000, 96_000)
    val outChannels = sourceChannels
    val outBitrate = if (outChannels == 1) 64_000 else 128_000

    val dec = popopxCreateCodec(sourceMime, encoder = false).also { decoder = it }
    val enc = popopxCreateCodec(MediaFormat.MIMETYPE_AUDIO_AAC, encoder = true).also { encoder = it }
    val aacFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, outChannels).apply {
      setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
      setInteger(MediaFormat.KEY_BIT_RATE, outBitrate)
      setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
    }
    dec.configure(audioFormat, null, null, 0)
    enc.configure(aacFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    extractor.selectTrack(audioIndex)
    dec.start()
    enc.start()

    var encoderFormat: MediaFormat? = null
    var codecConfig: ByteArray? = null
    val samples = ArrayList<PopopxAudioSample>()
    var encoderEos = false
    val encoderInfo = MediaCodec.BufferInfo()

    fun drainEncoder() {
      while (true) {
        val index = runCatching {
          enc.dequeueOutputBuffer(encoderInfo, 0L)
        }.getOrDefault(MediaCodec.INFO_TRY_AGAIN_LATER)
        when {
          index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
          index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
            encoderFormat = runCatching { enc.outputFormat }.getOrNull()
          }
          index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
          index >= 0 -> {
            val flags = encoderInfo.flags
            val isConfig = flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            if (encoderInfo.size > 0) {
              val buffer = enc.getOutputBuffer(index)
              if (buffer != null) {
                val bytes = runCatching {
                  val copy = ByteArray(encoderInfo.size)
                  buffer.position(encoderInfo.offset)
                  buffer.limit(encoderInfo.offset + encoderInfo.size)
                  buffer.get(copy)
                  copy
                }.getOrNull()
                if (bytes != null) {
                  if (isConfig) {
                    codecConfig = bytes
                  } else {
                    samples.add(
                      PopopxAudioSample(
                        bytes = bytes,
                        ptsUs = encoderInfo.presentationTimeUs.coerceAtLeast(0L),
                        flags = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv(),
                      ),
                    )
                  }
                }
              }
            }
            runCatching { enc.releaseOutputBuffer(index, false) }
            if (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
              encoderEos = true
              return
            }
          }
          else -> return
        }
      }
    }

    fun dequeueEncoderInput(): Int {
      repeat(64) {
        val index = runCatching {
          enc.dequeueInputBuffer(0L)
        }.getOrDefault(MediaCodec.INFO_TRY_AGAIN_LATER)
        if (index >= 0) return index
        drainEncoder()
        if (encoderEos) return -1
        val waited = runCatching {
          enc.dequeueInputBuffer(2_000L)
        }.getOrDefault(MediaCodec.INFO_TRY_AGAIN_LATER)
        if (waited >= 0) return waited
      }
      return -1
    }

    val decInfo = MediaCodec.BufferInfo()
    val startedAt = SystemClock.elapsedRealtime()
    var decoderInputDone = false
    var decoderOutputDone = false
    var encoderInputDone = false
    var lastPtsUs = 0L
    val bytesPerSecond = sampleRate.toLong() * outChannels * 2L

    while (!encoderEos) {
      if (SystemClock.elapsedRealtime() - startedAt > 60_000L) return PopopxAudioEncodeResult.Failed
      if (!decoderInputDone) {
        val index = runCatching {
          dec.dequeueInputBuffer(0L)
        }.getOrDefault(MediaCodec.INFO_TRY_AGAIN_LATER)
        if (index >= 0) {
          val input = dec.getInputBuffer(index)
          val pastCap = capUs != null && extractor.sampleTime >= capUs
          val size = if (input == null || pastCap) -1 else runCatching {
            extractor.readSampleData(input, 0)
          }.getOrDefault(-1)
          if (size < 0) {
            runCatching {
              dec.queueInputBuffer(index, 0, 0, lastPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            decoderInputDone = true
          } else {
            runCatching {
              dec.queueInputBuffer(index, 0, size, extractor.sampleTime.coerceAtLeast(0L), 0)
            }
            extractor.advance()
          }
        }
      }
      var decoderProgress = false
      while (true) {
        val outIndex = runCatching {
          dec.dequeueOutputBuffer(decInfo, 0L)
        }.getOrDefault(MediaCodec.INFO_TRY_AGAIN_LATER)
        when {
          outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> break
          outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ||
            outIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {
            decoderProgress = true
          }
          outIndex < 0 -> break
          else -> {
            decoderProgress = true
            val eos = decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            if (decInfo.size > 0) {
              val output = dec.getOutputBuffer(outIndex)
              if (output != null) {
                var remaining = decInfo.size
                var offset = decInfo.offset
                var ptsUs = decInfo.presentationTimeUs.coerceAtLeast(0L)
                while (remaining > 0) {
                  val inputIndex = dequeueEncoderInput()
                  if (inputIndex < 0) return PopopxAudioEncodeResult.Failed
                  val input = enc.getInputBuffer(inputIndex) ?: return PopopxAudioEncodeResult.Failed
                  input.clear()
                  val chunk = min(remaining, input.capacity())
                  output.position(offset)
                  output.limit(offset + chunk)
                  input.put(output)
                  runCatching { enc.queueInputBuffer(inputIndex, 0, chunk, ptsUs, 0) }
                  offset += chunk
                  remaining -= chunk
                  ptsUs += chunk * 1_000_000L / bytesPerSecond
                  lastPtsUs = max(lastPtsUs, ptsUs)
                }
              }
            }
            runCatching { dec.releaseOutputBuffer(outIndex, false) }
            if (eos) decoderOutputDone = true
          }
        }
      }
      if (decoderOutputDone && !encoderInputDone) {
        val inputIndex = dequeueEncoderInput()
        if (inputIndex >= 0) {
          runCatching {
            enc.queueInputBuffer(inputIndex, 0, 0, lastPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
          }
          encoderInputDone = true
        }
      }
      drainEncoder()
      if (!decoderProgress && !encoderEos) runCatching { Thread.sleep(1L) }
    }

    val rawFormat = encoderFormat ?: run {
      Log.w("POPOPX_LIVE", "transcode_audio_no_format")
      return PopopxAudioEncodeResult.Failed
    }
    val muxerFormat = popopxSanitizeAudioFormat(rawFormat, codecConfig) ?: run {
      Log.w("POPOPX_LIVE", "transcode_audio_sanitize_failed")
      return PopopxAudioEncodeResult.Failed
    }
    return PopopxAudioEncodeResult.Encoded(PopopxEncodedAudio(muxerFormat, samples))
  } catch (e: Exception) {
    Log.w("POPOPX_LIVE", "transcode_audio_exception=${e::class.simpleName}:${e.message?.take(80)}")
    return PopopxAudioEncodeResult.Failed
  } finally {
    runCatching { decoder?.stop() }
    runCatching { decoder?.release() }
    runCatching { encoder?.stop() }
    runCatching { encoder?.release() }
    runCatching { extractor.release() }
  }
}

private fun popopxReadBufferBytes(buffer: ByteBuffer): ByteArray {
  val copy = buffer.duplicate()
  copy.rewind()
  val bytes = ByteArray(copy.remaining())
  copy.get(bytes)
  return bytes
}

private fun popopxSanitizeAudioFormat(source: MediaFormat, fallbackCsd: ByteArray?): MediaFormat? {
  val sampleRate = runCatching { source.getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrNull() ?: return null
  val channels = runCatching { source.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }.getOrNull() ?: return null
  val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels)
  runCatching { source.getInteger(MediaFormat.KEY_AAC_PROFILE) }.getOrNull()
    ?.let { format.setInteger(MediaFormat.KEY_AAC_PROFILE, it) }
  runCatching { source.getInteger(MediaFormat.KEY_BIT_RATE) }.getOrNull()
    ?.let { format.setInteger(MediaFormat.KEY_BIT_RATE, it) }
  val csd0 = runCatching { source.getByteBuffer("csd-0") }.getOrNull()
    ?.let { runCatching { popopxReadBufferBytes(it) }.getOrNull() }
    ?: fallbackCsd
  if (csd0 != null) format.setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
  return format
}
