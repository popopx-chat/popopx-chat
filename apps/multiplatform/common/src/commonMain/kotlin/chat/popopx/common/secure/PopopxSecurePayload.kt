package chat.popopx.common.secure

import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The payload of one top-secret view-once message, ported from
 * `apps/ios/Shared/Features/SecureEphemeral/PopopxSecurePayload.swift`. That file is the only contract of the
 * feature on iOS and this one keeps the same shape: the wire is two lines of text, what is sent is the second:
 *
 * ```text
 * 🔒 [Top-secret view-once] Open after biometrics · 1 minute
 * popopx://sec?ttl=60&data=<base64url nonce||ciphertext||tag>&k=<base64url 32-byte session key>
 * ```
 *
 * The key travels in `k=` for the same reason the iOS header records: SMP's double ratchet lives on the Haskell
 * side and exposes no app-layer message key, so the ciphertext can only be opened with a key that travels beside
 * it. What that buys is exact and narrow: the local database, notification previews, list rows and relay queue
 * hold ciphertext only. It is not a secret from the recipient; the controls are "authenticate first, delete after".
 *
 * The host is `sec` and nothing else, and the token is judged alive only after ttl/data/k are all measured — a
 * top-secret line misread as an invite link would add a contact, so any single failure falls back to plain text.
 */
class PopopxSecurePayload(
  val ttlSeconds: Int,
  val sealed: ByteArray,
  val key: ByteArray,
) {
  companion object {
    const val MINIMUM_TTL_SECONDS = 5
    const val MAXIMUM_TTL_SECONDS = 3600
    const val MINIMUM_SEALED_BYTES = 28
    const val MAXIMUM_SEALED_BYTES = 32 * 1024
    const val MAXIMUM_PLAIN_BYTES = 32 * 1024

    private const val NONCE_BYTES = 12
    private const val KEY_BYTES = 32
    private val FIELD_NAMES = setOf("ttl", "data", "k")
    private val random = SecureRandom()

    /** Mint: fresh 256-bit key, fresh 12-byte nonce, AES-256-GCM sealed as `nonce || ciphertext || tag`. */
    fun make(plaintext: String, ttlSeconds: Int): PopopxSecurePayload? {
      val utf8 = plaintext.encodeToByteArray()
      if (utf8.isEmpty() || utf8.size > MAXIMUM_PLAIN_BYTES) return null
      val clamped = ttlSeconds.coerceIn(MINIMUM_TTL_SECONDS, MAXIMUM_TTL_SECONDS)
      val key = ByteArray(KEY_BYTES).also { random.nextBytes(it) }
      val nonce = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
      val sealed = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        nonce + cipher.doFinal(utf8)
      } catch (e: Exception) {
        return null
      }
      return PopopxSecurePayload(clamped, sealed, key)
    }

    /**
     * Read one payload out of arbitrary text. Whitespace-split tokens are tried from the **last** backwards,
     * because the producer appends the machine line after the human line — taking the first would leave the
     * payload unable to find itself again. Every step treats the token as hostile input.
     */
    fun parse(from: String): PopopxSecurePayload? {
      for (token in from.split(WHITESPACE).asReversed()) {
        if (token.isEmpty()) continue
        parseToken(token)?.let { return it }
      }
      return null
    }

    private val WHITESPACE = Regex("\\s+")

    private fun parseToken(token: String): PopopxSecurePayload? {
      val uri = try {
        URI(token)
      } catch (e: Exception) {
        return null
      }
      if (uri.scheme != "popopx" || uri.host != "sec") return null
      // `rawQuery`, not `query`: a decoded query turns `data=a%26b` into `data=a&b` and splitting on `&`
      // then truncates the ciphertext. The whitelist compares the raw bytes, so `d%61ta` does not get in.
      val query = uri.rawQuery ?: return null
      val fields = HashMap<String, String>()
      for (pair in query.split('&')) {
        val separator = pair.indexOf('=')
        if (separator < 0) continue
        val name = pair.substring(0, separator)
        if (name !in FIELD_NAMES) continue
        val value = percentDecode(pair.substring(separator + 1)) ?: return null
        fields[name] = value
      }
      val rawTtl = fields["ttl"] ?: return null
      val encodedSealed = fields["data"] ?: return null
      val encodedKey = fields["k"] ?: return null
      // `"+60".toIntOrNull()` also decodes, so the ceiling is "digits only", not the value range.
      if (rawTtl.isEmpty() || rawTtl.length > 4 || rawTtl.any { it !in '0'..'9' }) return null
      val ttl = rawTtl.toIntOrNull() ?: return null
      if (ttl !in MINIMUM_TTL_SECONDS..MAXIMUM_TTL_SECONDS) return null
      val sealed = base64UrlStrictDecode(encodedSealed) ?: return null
      val key = base64UrlStrictDecode(encodedKey) ?: return null
      if (sealed.size !in MINIMUM_SEALED_BYTES..MAXIMUM_SEALED_BYTES) return null
      if (key.size != KEY_BYTES) return null
      return PopopxSecurePayload(ttl, sealed, key)
    }

    private fun percentDecode(text: String): String? {
      if (!text.contains('%')) return text
      val raw = text.encodeToByteArray()
      val out = ByteArray(raw.size)
      var size = 0
      var index = 0
      while (index < raw.size) {
        val byte = raw[index].toInt() and 0xff
        if (byte == '%'.code) {
          if (index + 2 >= raw.size) return null
          val high = Character.digit(raw[index + 1].toInt().toChar(), 16)
          val low = Character.digit(raw[index + 2].toInt().toChar(), 16)
          if (high < 0 || low < 0) return null
          out[size++] = ((high shl 4) or low).toByte()
          index += 3
        } else {
          out[size++] = raw[index]
          index += 1
        }
      }
      return try {
        Charsets.UTF_8.newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(out, 0, size))
          .toString()
      } catch (e: CharacterCodingException) {
        null
      }
    }
  }

  /** Unseal into plaintext bytes; the caller owns erasure by dropping references (Kotlin has no memset for arrays). */
  fun open(): ByteArray? {
    if (key.size != 32) return null
    if (sealed.size !in MINIMUM_SEALED_BYTES..MAXIMUM_SEALED_BYTES) return null
    return try {
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, sealed, 0, 12))
      cipher.doFinal(sealed, 12, sealed.size - 12)
    } catch (e: Exception) {
      null
    }
  }

  /**
   * The plaintext as text, or nil. A GCM failure (altered ciphertext / wrong key) and a valid box whose bytes
   * are not readable UTF-8 both land on nil here: the UI treats both as destroyed, and neither draws half a line.
   */
  fun openText(): String? {
    val bytes = open() ?: return null
    if (bytes.isEmpty()) return null
    return try {
      Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
    } catch (e: CharacterCodingException) {
      null
    }
  }

  /** The line the machine reads; every character is base64url / digits, so no escaping is ever needed. */
  val wireString: String
    get() = "popopx://sec?ttl=$ttlSeconds&data=${base64UrlEncode(sealed)}&k=${base64UrlEncode(key)}"

  /** The degraded line lists, notifications and quote previews read; it never carries a body character. */
  val degradeLine: String
    get() = "🔒 " + generalGetString(MR.strings.popopx_secure_payload_line) + " · " + popopxSecureDuration(ttlSeconds)

  val messageContent: String
    get() = degradeLine + "\n" + wireString

  val summaryText: String
    get() = popopxSecureDuration(ttlSeconds)

  override fun equals(other: Any?): Boolean =
    other is PopopxSecurePayload && ttlSeconds == other.ttlSeconds && sealed.contentEquals(other.sealed) && key.contentEquals(other.key)

  override fun hashCode(): Int {
    var result = ttlSeconds
    result = 31 * result + sealed.contentHashCode()
    result = 31 * result + key.contentHashCode()
    return result
  }
}

/**
 * Strict base64url decode, mirroring the iOS `Data(popopxBase64URL:)` exactly: padding is tolerated (so a peer
 * built by another implementation stays readable) but only after every character passes the `A-Za-z0-9-_=`
 * alphabet check, and a length that is invalid once padding is restored yields nil. `ignoreUnknownCharacters`
 * is never used — that is the leniency that decodes a human sentence into a run of bytes.
 */
private const val BASE64URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

internal fun base64UrlStrictDecode(text: String): ByteArray? {
  if (text.isEmpty()) return null
  if (text.any { it !in BASE64URL_ALPHABET && it != '=' }) return null
  var canonical = text.replace('-', '+').replace('_', '/')
  when (canonical.length % 4) {
    0 -> {}
    2 -> canonical += "=="
    3 -> canonical += "="
    else -> return null
  }
  return try {
    java.util.Base64.getDecoder().decode(canonical)
  } catch (e: IllegalArgumentException) {
    null
  }
}

/**
 * The one sentence names a duration (`PopopxSecureCopy.duration` on iOS). Days keep the plural entry on
 * purpose — "1 day" exists only as a date-context phrase, which would mistranslate; hours and minutes
 * have a dedicated singular because "1 hours" was the English bug the iOS port fixed.
 */
fun popopxSecureDuration(seconds: Int): String = when {
  seconds % 86_400 == 0 -> String.format(generalGetString(MR.strings.popopx_secure_duration_days), seconds / 86_400)
  seconds % 3_600 == 0 ->
    if (seconds == 3_600) generalGetString(MR.strings.popopx_secure_duration_hour)
    else String.format(generalGetString(MR.strings.popopx_secure_duration_hours), seconds / 3_600)
  seconds % 60 == 0 ->
    if (seconds == 60) generalGetString(MR.strings.popopx_secure_duration_minute)
    else String.format(generalGetString(MR.strings.popopx_secure_duration_minutes), seconds / 60)
  else -> String.format(generalGetString(MR.strings.popopx_secure_duration_seconds), seconds)
}
