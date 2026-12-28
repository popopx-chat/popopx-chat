package chat.popopx.common.hardware

import java.util.Base64

/** Hex/base64 helpers shared by the ESP32 hardware friend store, runtime and provisioning UI. */
object PopopxHardwareCodec {
  const val KEY_BYTES: Int = 32

  fun hex(bytes: ByteArray): String {
    val out = CharArray(bytes.size * 2)
    val alphabet = "0123456789abcdef"
    for (i in bytes.indices) {
      val value = bytes[i].toInt() and 0xff
      out[i * 2] = alphabet[value ushr 4]
      out[i * 2 + 1] = alphabet[value and 0x0f]
    }
    return out.concatToString()
  }

  fun hexToBytesOrNull(hex: String, expectedBytes: Int = -1): ByteArray? {
    val clean = hex.trim()
    if (clean.isEmpty() || clean.length % 2 != 0) return null
    if (expectedBytes >= 0 && clean.length != expectedBytes * 2) return null
    val out = ByteArray(clean.length / 2)
    for (i in out.indices) {
      val hi = hexDigit(clean[i * 2])
      val lo = hexDigit(clean[i * 2 + 1])
      if (hi < 0 || lo < 0) return null
      out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
  }

  fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

  fun base64DecodeOrNull(text: String, expectedBytes: Int = -1): ByteArray? {
    val clean = text.trim()
    if (clean.isEmpty()) return null
    val decoded = try {
      Base64.getDecoder().decode(clean)
    } catch (_: Exception) {
      try {
        Base64.getUrlDecoder().decode(clean)
      } catch (_: Exception) {
        return null
      }
    }
    if (expectedBytes >= 0 && decoded.size != expectedBytes) return null
    return decoded
  }

  fun isZero(bytes: ByteArray): Boolean = bytes.all { it == 0.toByte() }

  fun parseKey(raw: String): ByteArray? {
    val clean = raw.trim()
    if (clean.isEmpty()) return null
    val fromHex = if (clean.length == KEY_BYTES * 2) hexToBytesOrNull(clean, KEY_BYTES) else null
    val key = fromHex ?: base64DecodeOrNull(clean, KEY_BYTES) ?: return null
    if (isZero(key)) return null
    return key
  }

  private fun hexDigit(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> -1
  }
}
