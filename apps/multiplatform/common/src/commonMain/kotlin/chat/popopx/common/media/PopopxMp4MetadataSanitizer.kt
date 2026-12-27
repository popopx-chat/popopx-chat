package chat.popopx.common.media

import java.io.File
import java.io.RandomAccessFile

// MediaMuxer always writes fresh creation times and a com.android.version metadata box, so muxed
// output is scrubbed in place: box sizes stay unchanged and sample offsets remain valid.
object PopopxMp4MetadataSanitizer {
  private val containerTypes = setOf("moov", "trak", "mdia", "minf", "stbl", "edts", "dinf")
  private val timeBoxTypes = setOf("mvhd", "tkhd", "mdhd")
  private val metadataBoxTypes = setOf("meta", "udta")

  fun sanitizeFile(file: File): Boolean {
    if (!file.isFile || file.length() < 8L) return false
    return try {
      RandomAccessFile(file, "rw").use { raf ->
        sanitizeRange(raf, 0L, raf.length())
      }
      true
    } catch (_: Exception) {
      false
    }
  }

  private fun sanitizeRange(raf: RandomAccessFile, start: Long, end: Long) {
    var offset = start
    while (offset < end) {
      if (end - offset < 8L) throw IllegalArgumentException("truncated MP4 box")
      raf.seek(offset)
      val size32 = raf.readInt().toLong() and 0xFFFFFFFFL
      val type = String(ByteArray(4).also { raf.readFully(it) }, Charsets.ISO_8859_1)
      var header = 8L
      val size = when (size32) {
        0L -> end - offset
        1L -> {
          if (end - offset < 16L) throw IllegalArgumentException("truncated MP4 box")
          header = 16L
          raf.readLong()
        }
        else -> size32
      }
      if (size < header || offset + size > end) throw IllegalArgumentException("invalid MP4 box")
      val payloadStart = offset + header
      val boxEnd = offset + size
      when {
        type in containerTypes -> sanitizeRange(raf, payloadStart, boxEnd)
        type in metadataBoxTypes -> {
          raf.seek(offset + 4L)
          raf.write(ascii("free"))
          zeroRange(raf, payloadStart, boxEnd - payloadStart)
        }
        type in timeBoxTypes -> {
          raf.seek(payloadStart)
          val version = raf.readUnsignedByte()
          val fieldSize = if (version == 1) 8L else 4L
          if (payloadStart + 4L + fieldSize * 2L > boxEnd) throw IllegalArgumentException("truncated time box")
          zeroRange(raf, payloadStart + 4L, fieldSize * 2L)
        }
      }
      offset = boxEnd
    }
  }

  private fun zeroRange(raf: RandomAccessFile, start: Long, length: Long) {
    if (length <= 0L) return
    val zeros = ByteArray(minOf(length, 8192L).toInt())
    var position = start
    var remaining = length
    while (remaining > 0L) {
      val count = minOf(remaining, zeros.size.toLong()).toInt()
      raf.seek(position)
      raf.write(zeros, 0, count)
      position += count
      remaining -= count
    }
  }

  private fun ascii(value: String): ByteArray = value.toByteArray(Charsets.ISO_8859_1)
}
