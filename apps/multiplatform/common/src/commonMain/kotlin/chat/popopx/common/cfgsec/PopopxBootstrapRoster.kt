package chat.popopx.common.cfgsec

import chat.popopx.common.model.UserOperatorServers
import chat.popopx.common.model.UserServer

/**
 * Turns the operator's own short links into dialable SMP rows, and retires this build's sanitized presets.
 *
 * A sanitized build compiles a placeholder roster into the core (`src/Popopx/Chat/Operators/Presets.hs`), and
 * the core picks the queue server for every new invitation uniformly at random from the enabled SMP rows — so
 * on such a build every invitation, the official conversations included, is drawn onto a hostname that can
 * never resolve, and no signed roster frame can ever arrive to replace the table because the channel that
 * would deliver it cannot join. The setup is a closed loop.
 *
 * The way out is already on the device: the injected operator links (`PopopxPresetUris`) carry
 * `https://<host>/<type>#<link-key>?c=<server-key-hash>`, and that pair is exactly what a dialable
 * `smp://<key>@<host>:<port>` row is made of (the core's own short-link grammar reads `c=` as the server
 * identity key, and presets keep it equal to the key before `@`). Deriving rows from those links needs no new
 * wire contract and keeps every production literal out of this file: on a build without the injected table
 * the links decode to the tracked placeholders, the derivation answers nothing, and nothing changes.
 *
 * Placeholder rows are retired with `enabled = false` rather than deleted: the same table rows stay visible in
 * the settings list (a user can re-enable them), and the signed roster later merges in without a deletion
 * bookkeeping question. RFC 6761 reserves `.example.invalid`, so a disabled placeholder row costs nothing a
 * user could ever have used.
 */
object PopopxBootstrapRoster {
  /** `https://<host>/<type>#<link key or link id/key>[?query]` — port comes from `?p=` when present. */
  private val linkShape =
    Regex("^https://([A-Za-z0-9.-]+)/[A-Za-z]/?#([A-Za-z0-9_-]+)(?:/[A-Za-z0-9_-]+)?(?:\\?([A-Za-z0-9_=.&%-]*))?$")
  private val shortKey = Regex("^[A-Za-z0-9_-]{43}$")
  private val paddedKey = Regex("^[A-Za-z0-9_-]{43}=$")

  /**
   * The dialable rows the given links name, in link order, deduplicated.
   *
   * A link that does not parse, carries no `?c=` key, or opens onto a `.example.invalid` / `.onion` host
   * contributes nothing: an undialable row would poison the very pool this exists to clean.
   */
  fun serverRows(links: List<String>): List<String> =
    links.mapNotNull { dialableRow(it) }.distinct()

  /**
   * The table with placeholder rows retired and [rows] offered, or null when the table already holds this.
   *
   * Passing [rows] empty is always null: with nothing to offer there is no cleanup worth a table write — a
   * placeholder-only table simply keeps the direct-dial override it already had.
   */
  fun tableWithBootstrap(table: List<UserOperatorServers>, rows: List<String>): List<UserOperatorServers>? {
    if (rows.isEmpty()) return null
    var changed = false
    val retired = table.map { group ->
      val smp = group.smpServers.map { row ->
        if (row.enabled && isPlaceholderHost(row.server)) {
          changed = true
          row.copy(enabled = false)
        } else row
      }
      if (smp == group.smpServers) group else group.copy(smpServers = smp)
    }
    val present = retired.flatMap { it.smpServers }.map { it.server }.toSet()
    val missing = rows.filter { it !in present }
    if (missing.isEmpty() && !changed) return null
    if (missing.isEmpty()) return retired
    val added = missing.map { bootstrapRow(it) }
    val target = retired.indexOfFirst { it.smpServers.isNotEmpty() }
      .takeIf { it >= 0 } ?: retired.indices.firstOrNull { retired[it].operator != null }
    return if (target == null) {
      listOf(UserOperatorServers(operator = null, smpServers = added, xftpServers = emptyList()))
    } else {
      retired.toMutableList().also { list ->
        list[target] = list[target].copy(smpServers = list[target].smpServers + added)
      }
    }
  }

  /** The first hostname of an `smp://key@host,onion:port` address, lowercased and without the port. */
  fun hostOf(uri: String): String =
    uri.substringAfter('@', uri).substringBefore(',').substringBefore(':').lowercase()

  private fun isPlaceholderHost(uri: String): Boolean =
    uri.isBlank() || hostOf(uri).endsWith(".example.invalid")

  private fun dialableRow(link: String): String? {
    val match = linkShape.matchEntire(link.trim()) ?: return null
    val host = match.groupValues[1].lowercase()
    if (host.endsWith(".example.invalid") || host.endsWith(".onion") || host == "localhost") return null
    val query = match.groupValues[3]
    val params = query.split('&').filter { it.isNotEmpty() }.map {
      it.substringBefore('=') to it.substringAfter('=', "")
    }
    val key = params.firstOrNull { it.first == "c" }?.second ?: return null
    val identity = when {
      shortKey.matches(key) -> "$key="
      paddedKey.matches(key) -> key
      else -> return null
    }
    val port = params.firstOrNull { it.first == "p" }?.second
      ?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 443
    return "smp://$identity@$host:$port"
  }

  /** The same row shape the manual add flow writes: unpreset, untested, enabled, not deleted. */
  private fun bootstrapRow(uri: String): UserServer =
    UserServer(
      remoteHostId = null,
      serverId = null,
      server = uri,
      preset = false,
      tested = null,
      enabled = true,
      deleted = false,
    )
}
