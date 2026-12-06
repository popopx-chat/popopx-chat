package chat.popopx.common.linking

import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Phone side of the v1 device-link wire. The Mac side is the contract and lives on
 * `feat/macos-client` (`apps/multiplatform/desktop/src/jvmMain/.../pairing/PopopxLinkDevice.kt`);
 * every byte below was measured there, not guessed:
 *
 * ```text
 * offer:           popopx://link-device?v=1&device=<ed25519-pub-b64url>&did=<short-id>
 *                              &token=<one-time-b64url>&name=<mac-name>&lan=<ipv4>&port=<udp>
 *                              &sync=<sync-udp>&iat=<ms>&exp=<ms>&sig=<ed25519(token)>
 * phone -> mac:    PPX-LINK 1 <token> <phone-name-b64url>        (UDP, plain text)
 * mac -> phone:    PPX-LINK-ACK 1 <desktop-device-id>            (UDP, to the sender socket)
 * phone <-> mac:   PPXSYNC1 envelopes and PPX-REVOKE on <lan>:<sync>
 * ```
 *
 * Three facts the card UI depends on:
 *
 * 1. `token` is 24 random bytes in unpadded base64url (32 chars) and is single-use; the Mac
 *    accepts nothing after [expiresAtMs] (offer lifetime 5 minutes).
 * 2. The v1 Mac answers `PPX-LINK-ACK` and its roster to the socket the phone sent from, so the
 *    authorize path keeps that socket open in [PopopxPhoneSync] and never sends the handshake from
 *    a throwaway socket. UDP guarantees no delivery, so the card still says "sent", not "verified".
 * 3. `sig` is ed25519 over the token, but the phone has the Mac's public key only from the
 *    same QR code; there is no pinned key to compare against, so the QR itself is the
 *    out-of-band channel and the confirmation card is the security gate (device, address and
 *    expiry are shown before a single datagram leaves). The field is kept, never claimed as
 *    checked.
 *
 * The token never touches disk or the log in this file: it lives in this object, one datagram,
 * and is gone.
 */
class PopopxLinkOffer(
  /** Unpadded base64url token; validated to decode. */
  val token: String,
  /** LAN IPv4 address the Mac is listening on, as printed in the QR. */
  val lanAddress: String,
  /** UDP port the Mac is listening on. */
  val port: Int,
  /** Wall-clock expiry in epoch milliseconds (`exp`). */
  val expiresAtMs: Long,
  /** Human Mac name (`name`), form-decoded; null when absent or blank. */
  val macName: String?,
  /** Short desktop id (`did`), shown as the device row; null when absent. */
  val deviceId: String?,
  /** The exact scanned URI, kept for diagnostics/tests. */
  val rawUri: String,
  /** `sync=` UDP port that carries PPXSYNC1 envelopes after linking; null on a v1 offer without it. */
  val syncPort: Int? = null,
) {
  fun isLive(nowMs: Long): Boolean = nowMs < expiresAtMs

  /** `lan:port`, the exact destination the datagram goes to. */
  val endpoint: String get() = "$lanAddress:$port"

  override fun equals(other: Any?): Boolean =
    other is PopopxLinkOffer && token == other.token && lanAddress == other.lanAddress &&
      port == other.port && expiresAtMs == other.expiresAtMs && syncPort == other.syncPort

  override fun hashCode(): Int {
    var result = token.hashCode()
    result = 31 * result + lanAddress.hashCode()
    result = 31 * result + port
    result = 31 * result + expiresAtMs.hashCode()
    result = 31 * result + (syncPort ?: 0)
    return result
  }

  companion object {
    private val FIELD_NAMES = setOf("v", "device", "did", "token", "name", "lan", "port", "sync", "iat", "exp", "sig")

    // Unpadded base64url alphabet, exact: the Mac emits `Base64.getUrlEncoder().withoutPadding()`.
    private val TOKEN_PATTERN = Regex("[A-Za-z0-9_-]+")

    /**
     * Read one link-device offer out of a scanned/pasted string; null means "not a link-device
     * QR" and the caller keeps its normal link handling. Deliberately strict on every field
     * that decides where the datagram goes (scheme, host, v, lan, port) — an offer that half
     * parses must not put a phone name on the wire.
     */
    fun parse(from: String): PopopxLinkOffer? {
      // Scanners and clipboards can prepend a BOM or a zero-width space (sometimes interleaved
      // with real spaces); plain trim() strips none of them, and one stray prefix would otherwise
      // swallow an otherwise valid offer.
      val text = from.trim { it.isWhitespace() || it == '\uFEFF' || it == '\u200B' || it == '\u200C' || it == '\u200D' }
      if (!text.startsWith("popopx://link-device")) return null
      val uri = try {
        URI(text)
      } catch (e: Exception) {
        return null
      }
      if (uri.scheme != "popopx" || uri.host != "link-device") return null
      val query = uri.rawQuery ?: return null
      val fields = HashMap<String, String>()
      for (pair in query.split('&')) {
        val separator = pair.indexOf('=')
        if (separator < 0) continue
        val key = pair.substring(0, separator)
        if (key !in FIELD_NAMES) continue
        fields[key] = pair.substring(separator + 1)
      }
      if (fields["v"] != "1") return null

      val token = fields["token"] ?: return null
      if (token.length < 16 || !TOKEN_PATTERN.matches(token)) return null
      val tokenBytes = try {
        Base64.getUrlDecoder().decode(token)
      } catch (e: IllegalArgumentException) {
        return null
      }
      if (tokenBytes.size < 16) return null

      val lan = fields["lan"]?.let { decodeComponent(it) } ?: return null
      if (!isIPv4(lan)) return null
      val port = fields["port"]?.toIntOrNull() ?: return null
      if (port !in 1..65535) return null
      val expires = fields["exp"]?.toLongOrNull() ?: return null
      if (expires <= 0) return null

      // `sync` is the PPXSYNC1 port. Strict when present: a half-parsed port must not silently
      // fall back to the handshake port, which carries no sync listener.
      val syncPort = if (fields.containsKey("sync")) {
        fields["sync"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
      } else {
        null
      }

      // The Mac builds the query with `URLEncoder.encode` (application/x-www-form-urlencoded),
      // so a space in the Mac's name arrives as `+`, not `%20`.
      val name = fields["name"]?.let { decodeComponent(it) }
        ?.split(WHITESPACE)?.filter { it.isNotEmpty() }?.joinToString(" ")
        ?.takeIf { it.isNotEmpty() }
        ?.take(MAX_MAC_NAME_CHARS)
      val did = fields["did"]?.let { decodeComponent(it) }?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_DEVICE_ID_CHARS)

      return PopopxLinkOffer(
        token = token,
        lanAddress = lan,
        port = port,
        expiresAtMs = expires,
        macName = name,
        deviceId = did,
        rawUri = text,
        syncPort = syncPort,
      )
    }

    private val WHITESPACE = Regex("[\\s\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]+")
    private const val MAX_MAC_NAME_CHARS = 60
    private const val MAX_DEVICE_ID_CHARS = 64

    /** Strict dotted quad. The Mac always sends an IPv4 literal ([PopopxLinkDeviceSession.bestLanAddress]). */
    private fun isIPv4(text: String): Boolean {
      val parts = text.split('.')
      if (parts.size != 4) return false
      return parts.all { part ->
        part.isNotEmpty() && part.length <= 3 && part.all { it in '0'..'9' } && part.toInt() in 0..255
      }
    }

    private fun decodeComponent(raw: String): String? {
      if (raw.isEmpty()) return null
      return try {
        URLDecoder.decode(raw, "UTF-8")
      } catch (e: IllegalArgumentException) {
        null
      }
    }
  }
}

/** The `PPX-LINK 1 <token> <phone-name-b64url>` datagram, exactly as the Mac's parser splits it. */
fun popopxLinkDatagram(offer: PopopxLinkOffer, phoneName: String?): String {
  val name = phoneName
    ?.split(POPOPX_LINK_NAME_WHITESPACE)?.filter { it.isNotEmpty() }?.joinToString(" ")
    ?.takeIf { it.isNotEmpty() }
    ?.take(POPOPX_LINK_PHONE_NAME_CHARS)
    ?: POPOPX_LINK_PHONE_FALLBACK_NAME
  val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(name.toByteArray(StandardCharsets.UTF_8))
  return "PPX-LINK 1 ${offer.token} $encoded"
}

private val POPOPX_LINK_NAME_WHITESPACE = Regex("[\\s\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]+")

// The Mac decodes the name with a plain base64url decode and caps nothing; 64 chars keeps the
// datagram far below any MTU while leaving room for long display names.
private const val POPOPX_LINK_PHONE_NAME_CHARS = 64
private const val POPOPX_LINK_PHONE_FALLBACK_NAME = "POPOPX Android"

/**
 * Send the authorization datagram. True means the bytes left the device — nothing more.
 *
 * UDP on a LAN drops silently, so the same tiny datagram is sent [attempts] times. The live card
 * path does not use this helper — it sends from the persistent [PopopxPhoneSync] socket so the
 * Mac's ACK and roster land somewhere listened-to; this remains as the plain one-shot sender for
 * callers that only need the handshake bytes on the wire.
 */
suspend fun popopxLinkDeviceSend(
  offer: PopopxLinkOffer,
  phoneName: String?,
  attempts: Int = 3,
): Boolean = withContext(Dispatchers.IO) {
  val payload = popopxLinkDatagram(offer, phoneName).toByteArray(StandardCharsets.UTF_8)
  try {
    val target = InetAddress.getByName(offer.lanAddress)
    DatagramSocket().use { socket ->
      repeat(attempts) { index ->
        socket.send(DatagramPacket(payload, payload.size, target, offer.port))
        if (index < attempts - 1) delay(POPOPX_LINK_ATTEMPT_GAP_MS)
      }
    }
    true
  } catch (e: Exception) {
    // No address in the log: the token and endpoint belong to one 5-minute pairing window.
    Log.e(TAG, "link-device: datagram could not be sent (${e.javaClass.simpleName})")
    false
  }
}

/**
 * Gap between handshake attempts. 300 ms rides out a single lost Wi-Fi beacon interval without
 * dragging the authorize card out of its 8-second budget; shared with the live authorize path.
 */
const val POPOPX_LINK_ATTEMPT_GAP_MS = 300L

/**
 * A bounded probe used by tests and by the card's "expired" check: read the wall clock, no I/O.
 * Kept as a function so a fixed epoch can drive both the UI and the gate.
 */
fun popopxLinkOfferIsLive(offer: PopopxLinkOffer, nowMs: Long = System.currentTimeMillis()): Boolean =
  offer.isLive(nowMs)

/** Guarded send for the card: same as [popopxLinkDeviceSend] but bounded, so the button can recover. */
suspend fun popopxLinkDeviceSendBounded(offer: PopopxLinkOffer, phoneName: String?): Boolean =
  try {
    withTimeout(4_000) { popopxLinkDeviceSend(offer, phoneName) }
  } catch (e: TimeoutCancellationException) {
    false
  }
