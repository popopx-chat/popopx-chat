package chat.popopx.common.cfgsec

import chat.popopx.common.model.UserOperatorServers
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Completes a bare-host short link with the server's identity fingerprint before it reaches the core,
 * the same completion the core's `restoreShortLink` performs from the compiled-in preset roster on
 * desktop builds (popopxmq Agent/Protocol: findPresetServer by first host).
 *
 * The transport validates a relay's private-CA chain only when the link pins the identity certificate
 * (`validateCertificateChain`: pinned fingerprint → internal chain check, no CA store). A bare
 * `https://host/a#…` short link falls back to the system CA store and dies as UnknownCAError on
 * devices whose compiled-in preset roster does not carry the relay — Android core libraries are
 * built with placeholder presets by design. This roster is the one the signed configuration channel
 * delivered into the core's server table, so the trust anchor is the same one that configured them.
 */
object PopopxShortLinkPin {

  /** The wire shape of a short link the core parses (popopxmq `ConnShortLink.strP`): `https://` + host,
   * one type character (`a`/`c`/`g`/`r` contact kinds, `i` invitation), an optional `/` after the type,
   * `#`, one or two base64url runs (invitations carry link id `/` key), then an optional query that
   * lives inside the fragment. Anything else is left untouched. */
  private val shortLink =
    Regex("^https://([A-Za-z0-9.-]+)/([acgriACGR])/?#([A-Za-z0-9_-]+)(/[A-Za-z0-9_-]+)?(\\?[A-Za-z0-9_=.&%-]*)?$")

  /** base64url of 32 bytes, unpadded — the shape of a pinned key hash. */
  private val pinKey = Regex("^[A-Za-z0-9_-]{43}$")

  /** Extract host → identity fingerprint from the core's user server rows (`smp://key@host[,onion][:port]`).
   * Rows that do not carry a well-formed key are skipped rather than guessed at; the first row for a
   * host wins so the result is deterministic. */
  fun rosterFromServerTable(groups: List<UserOperatorServers>): Map<String, String> {
    val roster = LinkedHashMap<String, String>()
    for (group in groups) for (row in group.smpServers) {
      val (hosts, key) = parseSmpAddress(row.server) ?: continue
      for (host in hosts) roster.putIfAbsent(host, key)
    }
    return roster
  }

  /** [uri] with `?c=<key>` appended when it is a bare-host short link for a host in [roster] and it
   * carries no pin yet; identical otherwise. Never throws: a link that cannot be read is passed as is. */
  fun pinned(uri: String, roster: Map<String, String>): String {
    val match = shortLink.matchEntire(uri) ?: return uri
    val key = roster[match.groupValues[1].lowercase()] ?: return uri
    if (!pinKey.matches(key)) return uri
    val query = match.groupValues[5]
    if (query.contains("?c=") || query.contains("&c=")) return uri
    return uri + (if (query.isEmpty()) "?" else "&") + "c=" + key
  }

  private fun parseSmpAddress(uri: String): Pair<List<String>, String>? {
    if (!uri.startsWith("smp://")) return null
    val at = uri.indexOf('@')
    if (at <= "smp://".length) return null
    val key = uri.substring("smp://".length, at).removeSuffix("=")
    if (!pinKey.matches(key)) return null
    val hosts = uri.substring(at + 1)
      .split(',')
      .map { it.substringBefore(':').lowercase() }
      .filter { it.isNotEmpty() }
    if (hosts.isEmpty()) return null
    return hosts to key
  }
}

/**
 * A short-lived memo of [PopopxShortLinkPin.rosterFromServerTable] so a plan call reads the core's
 * server table at most once a minute. An empty roster is never cached: a fresh install answers empty
 * until the first signed frame lands, and the very next link should see the rows when they arrive.
 * A failed read keeps the previous roster — the pin only ever adds a value the same core already
 * stores, so staleness costs at worst a no-op.
 */
internal class PopopxShortLinkRosterCache(private val ttlMillis: Long = 60_000L) {
  private val mutex = Mutex()
  private val fetchedAt = AtomicLong(0L)
  @Volatile private var roster: Map<String, String> = emptyMap()

  suspend fun get(fetch: suspend () -> List<UserOperatorServers>?): Map<String, String> {
    val current = roster
    if (current.isNotEmpty() && System.currentTimeMillis() - fetchedAt.get() < ttlMillis) return current
    return mutex.withLock {
      val fresh = roster
      if (fresh.isNotEmpty() && System.currentTimeMillis() - fetchedAt.get() < ttlMillis) return fresh
      val rows = runCatching { fetch() }.getOrNull() ?: return fresh
      val next = PopopxShortLinkPin.rosterFromServerTable(rows)
      if (next.isNotEmpty()) {
        roster = next
        fetchedAt.set(System.currentTimeMillis())
      }
      next.ifEmpty { fresh }
    }
  }
}
