package chat.popopx.common.net

/**
 * Transport policy for business/service URLs: public hosts stay HTTPS-only, while cleartext `http://`
 * is reserved for loopback and RFC1918 LAN hosts so a phone on Wi-Fi can reach a local
 * `popopx-mac-node` gateway (`gateway=http://<Mac_IP>:18920`).
 *
 * Android's network-security-config cannot express CIDR ranges — its `<domain>` entries match DNS names
 * or exact IP literals — so the manifest config permits cleartext sockets while this app-layer predicate
 * is the public-HTTPS enforcement used by every gateway, cover-image and WebView URL gate.
 */
object PopopxHttpPolicy {
  /** True for `localhost`, `127.0.0.1` and IPv4 addresses in 10/8, 172.16/12 or 192.168/16. */
  fun isPrivateLanHost(host: String?): Boolean {
    val normalized = host?.trim()?.lowercase()?.removePrefix("[")?.removeSuffix("]") ?: return false
    if (normalized == "localhost" || normalized == "127.0.0.1" || normalized == "::1") return true
    val octets = parseIpv4(normalized) ?: return false
    return when (octets[0]) {
      10 -> true
      172 -> octets[1] in 16..31
      192 -> octets[1] == 168
      else -> false
    }
  }

  /** Public HTTPS (with a host) or private-LAN HTTP; everything else is refused. */
  fun urlAllowed(scheme: String?, host: String?): Boolean {
    val normalizedHost = host?.trim()
    if (normalizedHost.isNullOrEmpty()) return false
    return when (scheme?.lowercase()) {
      "https" -> true
      "http" -> isPrivateLanHost(normalizedHost)
      else -> false
    }
  }

  /** The signed video player page: an allowed web origin under `/h5/video/`. */
  fun isSignedVideoPlayerUrl(scheme: String?, host: String?, path: String?): Boolean =
    urlAllowed(scheme, host) &&
      path != null &&
      path.startsWith("/h5/video/") &&
      path.length > "/h5/video/".length &&
      !path.contains("..")

  private fun parseIpv4(host: String): IntArray? {
    val parts = host.split('.')
    if (parts.size != 4) return null
    val octets = IntArray(4)
    for (index in 0 until 4) {
      val part = parts[index]
      if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' }) return null
      if (part.length > 1 && part[0] == '0') return null
      val value = part.toIntOrNull() ?: return null
      if (value !in 0..255) return null
      octets[index] = value
    }
    return octets
  }
}
