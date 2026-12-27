package chat.popopx.common.media

import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Container-level identity scrub for the image formats this app can send.
 *
 * JPEG goes through [PopopxJpegMetadata] (lossless marker strip). PNG/WebP/GIF are walked
 * structurally so metadata chunks disappear without decoding pixels, which keeps the original
 * quality and any animation intact. Anything unrecognised is returned untouched by [sanitize];
 * the Android send gate falls back to a pixel re-encode for formats it cannot parse.
 */
object PopopxMetadataSanitizer {
  private val PNG_SIGNATURE = byteArrayOf(
    0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
  )

  fun sanitize(bytes: ByteArray): ByteArray {
    PopopxJpegMetadata.strip(bytes)?.let { return it }
    if (isJpeg(bytes)) return bytes
    if (startsWith(bytes, PNG_SIGNATURE)) return stripPng(bytes) ?: bytes
    if (asciiStarts(bytes, 0, "RIFF") && asciiStarts(bytes, 8, "WEBP")) return stripWebp(bytes) ?: bytes
    if (asciiStarts(bytes, 0, "GIF87a") || asciiStarts(bytes, 0, "GIF89a")) return stripGif(bytes) ?: bytes
    return bytes
  }

  fun sanitizeFile(file: File): Boolean {
    if (!file.isFile) return false
    val original = runCatching { file.readBytes() }.getOrNull() ?: return false
    val clean = sanitize(original)
    if (clean.contentEquals(original)) return false
    return runCatching { file.writeBytes(clean) }.isSuccess
  }

  fun hasPrivateMetadata(bytes: ByteArray): Boolean = !sanitize(bytes).contentEquals(bytes)

  fun isJpeg(bytes: ByteArray): Boolean =
    bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()

  fun isPng(bytes: ByteArray): Boolean = startsWith(bytes, PNG_SIGNATURE)

  fun isWebp(bytes: ByteArray): Boolean = asciiStarts(bytes, 0, "RIFF") && asciiStarts(bytes, 8, "WEBP")

  fun isGif(bytes: ByteArray): Boolean = asciiStarts(bytes, 0, "GIF87a") || asciiStarts(bytes, 0, "GIF89a")

  /** PNG: drop every ancillary text/time/EXIF chunk; keep pixel, palette and animation chunks. */
  private fun stripPng(bytes: ByteArray): ByteArray? {
    if (bytes.size < 12) return null
    val out = ByteArrayOutputStream(bytes.size)
    out.write(PNG_SIGNATURE)
    var offset = 8
    var changed = false
    while (offset + 12 <= bytes.size) {
      val length = beInt(bytes, offset)
      if (length < 0 || offset + 12 + length > bytes.size) return null
      val type = String(bytes, offset + 4, 4, Charsets.US_ASCII)
      val total = 12 + length
      if (!isPngMetadataChunk(type)) {
        out.write(bytes, offset, total)
      } else {
        changed = true
      }
      offset += total
      if (type == "IEND") break
    }
    if (!changed) return null
    return out.toByteArray()
  }

  private fun isPngMetadataChunk(type: String): Boolean = when (type) {
    "eXIf", "tEXt", "zTXt", "iTXt", "tIME" -> true
    else -> false
  }

  /** WebP: drop EXIF/XMP chunks and clear the corresponding VP8X feature bits. */
  private fun stripWebp(bytes: ByteArray): ByteArray? {
    if (bytes.size < 12) return null
    val riffSize = leInt(bytes, 4)
    val end = minOf(bytes.size, 8 + riffSize)
    if (end < 12) return null
    val chunks = ArrayList<ByteArray>()
    var offset = 12
    var changed = false
    while (offset + 8 <= end) {
      val fourcc = String(bytes, offset, 4, Charsets.US_ASCII)
      val size = leInt(bytes, offset + 4)
      if (size < 0 || offset + 8 + size > end) return null
      val padded = size + (size and 1)
      if (offset + 8 + padded > end + 1) return null
      val data = bytes.copyOfRange(offset, minOf(bytes.size, offset + 8 + padded))
      if (fourcc == "EXIF" || fourcc == "XMP ") {
        changed = true
      } else if (fourcc == "VP8X" && size >= 1) {
        val copy = data.copyOf()
        // VP8X payload starts at chunk offset 8: flags is the first payload byte.
        copy[8] = (copy[8].toInt() and 0xF3).toByte() // clear EXIF (0x08) and XMP (0x04)
        chunks.add(copy)
      } else {
        chunks.add(data)
      }
      offset += 8 + padded
    }
    if (!changed) return null
    val payloadSize = chunks.sumOf { it.size }
    val out = ByteArrayOutputStream(12 + payloadSize)
    out.write(bytes, 0, 4)
    out.write(leBytes(4 + payloadSize))
    out.write(bytes, 8, 4)
    chunks.forEach { out.write(it) }
    return out.toByteArray()
  }

  /** GIF: drop Comment and XMP Application extensions; every other extension stays byte-identical. */
  private fun stripGif(bytes: ByteArray): ByteArray? {
    if (bytes.size < 13) return null
    val out = ByteArrayOutputStream(bytes.size)
    out.write(bytes, 0, 6)
    out.write(bytes, 6, 7)
    var offset = 13
    val packed = bytes[10].toInt() and 0xFF
    if (packed and 0x80 != 0) {
      val tableSize = 3 * (1 shl ((packed and 0x07) + 1))
      if (offset + tableSize > bytes.size) return null
      out.write(bytes, offset, tableSize)
      offset += tableSize
    }
    var changed = false
    while (offset < bytes.size) {
      when (bytes[offset].toInt() and 0xFF) {
        0x21 -> {
          if (offset + 2 > bytes.size) return null
          val label = bytes[offset + 1].toInt() and 0xFF
          if (label == 0xFE) {
            val next = skipGifSubBlocks(bytes, offset + 2) ?: return null
            changed = true
            offset = next
          } else if (label == 0xFF && isGifXmpExtension(bytes, offset)) {
            val next = skipGifSubBlocks(bytes, offset + 2) ?: return null
            changed = true
            offset = next
          } else {
            val next = skipGifSubBlocks(bytes, offset + 2) ?: return null
            out.write(bytes, offset, next - offset)
            offset = next
          }
        }
        0x2C -> {
          if (offset + 10 > bytes.size) return null
          var end = offset + 10
          val imagePacked = bytes[offset + 9].toInt() and 0xFF
          if (imagePacked and 0x80 != 0) {
            val localTable = 3 * (1 shl ((imagePacked and 0x07) + 1))
            end += localTable
            if (end > bytes.size) return null
          }
          if (end >= bytes.size) return null
          end += 1 // LZW minimum code size
          val next = skipGifSubBlocks(bytes, end) ?: return null
          out.write(bytes, offset, next - offset)
          offset = next
        }
        0x3B -> {
          out.write(bytes, offset, bytes.size - offset)
          offset = bytes.size
        }
        else -> return null
      }
    }
    return if (changed) out.toByteArray() else null
  }

  private fun isGifXmpExtension(bytes: ByteArray, offset: Int): Boolean {
    // 0x21 0xFF 0x0B + 11-byte application identifier "XMP DataXMP"
    if (offset + 14 > bytes.size) return false
    if ((bytes[offset + 2].toInt() and 0xFF) != 11) return false
    return asciiStarts(bytes, offset + 3, "XMP DataXMP")
  }

  private fun skipGifSubBlocks(bytes: ByteArray, start: Int): Int? {
    var offset = start
    while (offset < bytes.size) {
      val size = bytes[offset].toInt() and 0xFF
      offset += 1
      if (size == 0) return offset
      if (offset + size > bytes.size) return null
      offset += size
    }
    return null
  }

  private fun beInt(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 24) or
      ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
      ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
      (bytes[offset + 3].toInt() and 0xFF)

  private fun leInt(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or
      ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
      ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
      ((bytes[offset + 3].toInt() and 0xFF) shl 24)

  private fun leBytes(value: Int): ByteArray = byteArrayOf(
    (value and 0xFF).toByte(),
    ((value shr 8) and 0xFF).toByte(),
    ((value shr 16) and 0xFF).toByte(),
    ((value shr 24) and 0xFF).toByte(),
  )

  private fun startsWith(bytes: ByteArray, prefix: ByteArray): Boolean {
    if (bytes.size < prefix.size) return false
    for (i in prefix.indices) if (bytes[i] != prefix[i]) return false
    return true
  }

  private fun asciiStarts(bytes: ByteArray, offset: Int, text: String): Boolean {
    if (offset < 0 || offset + text.length > bytes.size) return false
    for (i in text.indices) if (bytes[offset + i] != text[i].code.toByte()) return false
    return true
  }
}
