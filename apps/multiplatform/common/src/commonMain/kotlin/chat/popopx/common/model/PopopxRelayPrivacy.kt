package chat.popopx.common.model

import chat.popopx.common.cfgsec.PopopxServerConfigLimits
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*

// Official POPOPX relay clusters the app ships with. Their node hostnames are internal
// infrastructure: ordinary users must never see them in prompts, dialogs or status screens — the
// copy collapses them to "POPOPX encrypted relay network" instead. Third-party relays are masked
// as well: no server address is shown unless the user explicitly reveals it on a server settings
// screen.
//
// The domain list is derived from the app's own admission seam
// (`PopopxServerConfigLimits.ADMITTED_HOSTNAME_SUFFIXES`): every build carries the factory preset
// domains, and a local production build additionally bakes the operator's real preset domains in
// through `-Ppopopx.admitted.hostname.suffixes` — so this tracked file names no production
// topology, while a production build still recognizes its own relays as official.

val POPOPX_OFFICIAL_RELAY_DOMAINS: List<String> =
  PopopxServerConfigLimits.ADMITTED_HOSTNAME_SUFFIXES
    .map { it.trim().trimStart('.').lowercase() }
    .filter { it.isNotEmpty() }
    .distinct()

private fun popopxRelayHosts(server: String): List<String> {
  var hostSection = server.trim()
  if ("://" in hostSection) hostSection = hostSection.substringAfterLast('@')
  hostSection = hostSection.substringBefore('/').substringBefore('?').substringBefore('#')
  return hostSection.split(',').mapNotNull { part ->
    val host = part.trim()
    // An IPv6 literal is never an official cluster name; leave it to the untrusted path.
    if (host.startsWith("[")) null
    else host.substringBefore(':').trimEnd('.').lowercase().ifEmpty { null }
  }
}

private fun popopxIsOfficialHost(host: String): Boolean =
  POPOPX_OFFICIAL_RELAY_DOMAINS.any { domain -> host == domain || host.endsWith(".$domain") }

/** True when any hostname of [server] belongs to the official POPOPX relay clusters. */
fun popopxIsOfficialRelay(server: String): Boolean =
  popopxRelayHosts(server).any(::popopxIsOfficialHost)

/**
 * True when the relay list of a file comes ONLY from official POPOPX servers — every hostname of
 * every address. Only then may the receive be approved without asking: there is no third-party
 * relay the user would be deciding about, and the prompt would exist only to spell out our own
 * internal node names.
 */
fun popopxOfficialFileRelaysOnly(unknownServers: List<String>): Boolean =
  unknownServers.isNotEmpty() && unknownServers.all { server ->
    val hosts = popopxRelayHosts(server)
    hosts.isNotEmpty() && hosts.all(::popopxIsOfficialHost)
  }

/** The placeholder shown for any server address that is not explicitly revealed. */
const val POPOPX_MASKED_SERVER = "••••••••"

/** A relay address for user-facing text: official nodes collapse to [officialLabel], all others are masked. */
fun popopxDisplayServer(server: String, officialLabel: String): String =
  if (popopxIsOfficialRelay(server)) officialLabel else popopxMaskedServer(server)

/** A bare hostname for user-facing text: official nodes collapse to [officialLabel], all others are masked. */
fun popopxDisplayServerHost(host: String, officialLabel: String): String =
  if (popopxIsOfficialRelay(host)) officialLabel else POPOPX_MASKED_SERVER

/** A whole address for user-facing copy that previously showed it verbatim. */
fun popopxDisplayServerAddress(address: String, officialLabel: String): String =
  if (popopxIsOfficialRelay(address)) officialLabel else popopxMaskedServer(address)

private fun popopxMaskedServer(server: String): String {
  val trimmed = server.trim()
  val scheme = trimmed.substringBefore("://", missingDelimiterValue = "")
  return if (scheme.isNotEmpty()) "$scheme://$POPOPX_MASKED_SERVER" else POPOPX_MASKED_SERVER
}

private val popopxUrlPattern = Regex("""(?i)\b[a-z][a-z0-9+.-]*:(?:\\?/){2}[^\s"'<>]+""")
private val popopxIpv6Pattern = Regex("""\[[0-9a-fA-F:]{2,}\](?::\d{1,5})?""")
private val popopxIpv4Pattern = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}(?::\d{1,5})?\b""")
private val popopxHostPattern = Regex("""(?i)\b(?:localhost|(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63})(?::\d{1,5})?\b""")

/** Masks URLs, hostnames, IP literals and ports in text that is about to reach the user. */
fun popopxSanitizeUserFacingText(text: String): String {
  if (text.isEmpty()) return text
  var safe = popopxUrlPattern.replace(text) { match ->
    val value = match.value
    val scheme = value.substringBefore(":")
    "$scheme://$POPOPX_MASKED_SERVER"
  }
  safe = popopxIpv6Pattern.replace(safe, POPOPX_MASKED_SERVER)
  safe = popopxIpv4Pattern.replace(safe, POPOPX_MASKED_SERVER)
  safe = popopxHostPattern.replace(safe, POPOPX_MASKED_SERVER)
  return safe
}

fun popopxOfficialRelayLabel(): String = generalGetString(MR.strings.popopx_relay_network_neutral)

fun popopxDisplayServer(server: String): String = popopxDisplayServer(server, popopxOfficialRelayLabel())

fun popopxDisplayServerHost(host: String): String = popopxDisplayServerHost(host, popopxOfficialRelayLabel())

fun popopxDisplayServerAddress(address: String): String =
  popopxDisplayServerAddress(address, popopxOfficialRelayLabel())

/** Server settings screens reveal the raw value only after an explicit toggle. */
fun popopxSettingsServerDisplay(server: String, revealed: Boolean, officialLabel: String = popopxOfficialRelayLabel()): String =
  if (revealed) server.trim() else popopxDisplayServer(server, officialLabel)

fun popopxSettingsServerHost(host: String, revealed: Boolean, officialLabel: String = popopxOfficialRelayLabel()): String =
  if (revealed) host.trim() else popopxDisplayServerHost(host, officialLabel)

fun popopxSettingsServerAddress(address: String, revealed: Boolean, officialLabel: String = popopxOfficialRelayLabel()): String =
  if (revealed) address.trim() else popopxDisplayServerAddress(address, officialLabel)
