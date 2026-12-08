package chat.popopx.common.model

import chat.popopx.common.cfgsec.PopopxServerConfigLimits
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*

// Official POPOPX relay clusters the app ships with. Their node hostnames are internal
// infrastructure: ordinary users must never see them in prompts, dialogs or status screens — the
// copy collapses them to "POPOPX encrypted relay network" instead. Third-party relays keep their
// hostnames, because approving an unknown relay is exactly the decision those prompts ask for.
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

/** A relay address for user-facing text: official nodes collapse to [officialLabel]. */
fun popopxDisplayServer(server: String, officialLabel: String): String =
  if (popopxIsOfficialRelay(server)) officialLabel else popopxRelayHosts(server).firstOrNull() ?: server.trim()

/** A bare hostname for user-facing text: official nodes collapse to [officialLabel]. */
fun popopxDisplayServerHost(host: String, officialLabel: String): String =
  if (popopxIsOfficialRelay(host)) officialLabel else host

/** A whole address for user-facing copy that previously showed it verbatim. */
fun popopxDisplayServerAddress(address: String, officialLabel: String): String =
  if (popopxIsOfficialRelay(address)) officialLabel else address

fun popopxOfficialRelayLabel(): String = generalGetString(MR.strings.popopx_relay_network_neutral)

fun popopxDisplayServer(server: String): String = popopxDisplayServer(server, popopxOfficialRelayLabel())

fun popopxDisplayServerHost(host: String): String = popopxDisplayServerHost(host, popopxOfficialRelayLabel())

fun popopxDisplayServerAddress(address: String): String =
  popopxDisplayServerAddress(address, popopxOfficialRelayLabel())
