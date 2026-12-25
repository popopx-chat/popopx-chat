package chat.popopx.common.business

import java.net.URI

/**
 * Resolves the signed `/h5/video/<video_id>?ticket=…` player URL against the session gateway — the
 * Android counterpart of iOS `PopopxTicketURLResolver`. The ticket is minted by the gateway on
 * `watch_video`; this object never invents one and only accepts a URL on the session gateway's own
 * origin whose path stays under `/h5/`. A card that ships an off-origin URL, a custom scheme or a
 * traversal is refused before the WebView sees it.
 */
internal object PopopxTicketUrlResolver {
  const val MAXIMUM_URL_CHARACTERS = 2_048
  private const val H5_PREFIX = "/h5/"
  private const val HEX = "0123456789ABCDEF"

  /**
   * Resolves a gateway-relative or absolute player URL against the session gateway. Returns null
   * unless the final URL is on the same scheme/host/port, carries no userinfo or fragment, stays
   * inside `/h5/`, names the expected video when one is supplied, and carries a ticket parameter.
   */
  fun resolve(playerUrl: String, gateway: String, videoId: String? = null): String? {
    val trimmed = playerUrl.trim()
    if (trimmed.isEmpty() || trimmed.length > MAXIMUM_URL_CHARACTERS) return null
    if (trimmed.contains('\\')) return null
    if (trimmed.any { it.code < 0x21 || it.code == 0x7F }) return null

    val baseText = PopopxBusinessClient.normalizeOrigin(gateway) ?: return null
    val base = try {
      URI(baseText)
    } catch (e: Exception) {
      return null
    }
    val baseScheme = base.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: return null
    val baseHost = base.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    if (base.rawUserInfo != null) return null
    val baseExplicitPort = if (base.port >= 0) base.port else null
    val basePort = baseExplicitPort ?: defaultPort(baseScheme)

    val candidateText = if (trimmed.startsWith("/")) {
      if (trimmed.startsWith("//")) return null
      val hostPart = if (baseHost.contains(':')) "[$baseHost]" else baseHost
      val origin = "$baseScheme://$hostPart" + (baseExplicitPort?.let { ":$it" } ?: "")
      origin + trimmed
    } else {
      trimmed
    }
    val candidate = try {
      URI(candidateText)
    } catch (e: Exception) {
      return null
    }
    val scheme = candidate.scheme?.lowercase() ?: return null
    val host = candidate.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    if (candidate.rawUserInfo != null) return null
    if (candidate.rawFragment != null) return null
    if (scheme != baseScheme || host != baseHost) return null
    val port = if (candidate.port >= 0) candidate.port else defaultPort(scheme)
    if (port != basePort) return null

    val path = candidate.rawPath ?: return null
    if (!path.startsWith(H5_PREFIX) || path.contains("..")) return null
    if (path.split('/').any { it == ".." }) return null
    if (!videoId.isNullOrEmpty()) {
      val encoded = encodePathSegment(videoId)
      if (path != "/h5/video/$encoded" && path != "/h5/video/$videoId") return null
    }
    val ticket = queryParameters(candidate.rawQuery).firstOrNull { it.first == "ticket" }?.second
    if (ticket.isNullOrEmpty() || ticket.length > MAXIMUM_URL_CHARACTERS) return null
    return candidateText
  }

  private fun defaultPort(scheme: String): Int = if (scheme == "https") 443 else 80

  private fun queryParameters(rawQuery: String?): List<Pair<String, String>> {
    if (rawQuery.isNullOrEmpty()) return emptyList()
    return rawQuery.split('&').filter { it.isNotEmpty() }.mapNotNull { part ->
      val index = part.indexOf('=')
      val rawName = if (index >= 0) part.substring(0, index) else part
      val rawValue = if (index >= 0) part.substring(index + 1) else ""
      val name = percentDecode(rawName) ?: return@mapNotNull null
      val value = percentDecode(rawValue) ?: ""
      name to value
    }
  }

  private fun percentDecode(raw: String): String? {
    if (!raw.contains('%')) return raw
    val out = java.io.ByteArrayOutputStream()
    var plainStart = 0
    var index = 0
    while (index < raw.length) {
      if (raw[index] == '%') {
        if (index > plainStart) out.write(raw.substring(plainStart, index).encodeToByteArray())
        if (index + 2 >= raw.length) return null
        val high = raw[index + 1].digitToIntOrNull(16) ?: return null
        val low = raw[index + 2].digitToIntOrNull(16) ?: return null
        out.write((high shl 4) or low)
        index += 3
        plainStart = index
      } else {
        index++
      }
    }
    if (plainStart < raw.length) out.write(raw.substring(plainStart).encodeToByteArray())
    return out.toByteArray().decodeToString()
  }

  private fun encodePathSegment(raw: String): String {
    val builder = StringBuilder()
    for (byte in raw.encodeToByteArray()) {
      val value = byte.toInt() and 0xFF
      val char = value.toChar()
      if (char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' || char == '-' || char == '.' || char == '_' || char == '~') {
        builder.append(char)
      } else {
        builder.append('%').append(HEX[value shr 4]).append(HEX[value and 0x0F])
      }
    }
    return builder.toString()
  }
}
