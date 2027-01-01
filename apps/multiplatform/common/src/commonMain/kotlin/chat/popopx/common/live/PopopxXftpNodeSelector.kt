package chat.popopx.common.live

import chat.popopx.common.model.ChatController
import chat.popopx.common.model.UserOperatorServers
import chat.popopx.common.model.UserServer
import java.net.InetSocketAddress
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One configured XFTP relay candidate. [address] is the server URI from user servers; it stays sealed in announches. */
data class PopopxXftpNode(
  val id: String,
  val label: String,
  val host: String,
  val port: Int = DEFAULT_XFTP_PORT,
  val address: String = "",
  val local: Boolean = false,
) {
  companion object {
    const val DEFAULT_XFTP_PORT = 443
    const val LOCAL_NODE_NAME = "popopx-mac-node"
  }
}

data class PopopxXftpNodeProbe(
  val nodeId: String,
  val rttMs: Long?,
  val completedAtMs: Long,
  val reason: String? = null,
) {
  val healthy: Boolean get() = rttMs != null
}

data class PopopxXftpNodeProbeRound(
  val nodes: List<PopopxXftpNode>,
  val probes: Map<String, PopopxXftpNodeProbe>,
  val ranked: List<PopopxXftpNode>,
  val selected: PopopxXftpNode?,
  val elapsedMs: Long,
)

/** Injectable TCP+TLS round-trip probe; returns null when no handshake completed inside [timeoutMs]. */
fun interface PopopxXftpProbeTransport {
  suspend fun handshakeMillis(host: String, port: Int, timeoutMs: Long): Long?
}

/**
 * Low-latency XFTP relay probe and lock. A probe is a connect + TLS handshake writing zero bytes, concurrent across
 * all configured nodes inside a sub-600 ms budget. The local LAN node `popopx-mac-node` is promoted first when healthy,
 * then healthy nodes ordered by ascending RTT; timed out/unreachable nodes are excluded from selection.
 */
object PopopxXftpNodeSelector {
  const val PROBE_BUDGET_MS = 600L
  const val PER_NODE_TIMEOUT_MS = 450L
  const val CACHE_TTL_MS = 5L * 60L * 1_000L
  const val FAILOVER_CONSECUTIVE_TIMEOUTS = 2
  const val UNREACHABLE_REASON = "unreachable"

  fun monotonicMillis(): Long = System.nanoTime() / 1_000_000L

  /** Default transport: TCP connect + TLS handshake, no HTTP or application bytes written. */
  val directTransport: PopopxXftpProbeTransport = PopopxXftpProbeTransport { host, port, timeoutMs ->
    withContext(Dispatchers.IO) {
      try {
        val socket = SSLSocketFactory.getDefault().createSocket() as SSLSocket
        socket.soTimeout = timeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
        val elapsed = runCatching {
          val started = monotonicMillis()
          socket.connect(InetSocketAddress(host, port), socket.soTimeout)
          socket.startHandshake()
          monotonicMillis() - started
        }
        runCatching { socket.close() }
        elapsed.getOrNull()?.takeIf { it >= 0L && it <= timeoutMs }
      } catch (_: Exception) {
        null
      }
    }
  }

  /**
   * Pure parser for an XFTP server URI (`xftp://<key>@host[:port][,...]`). Keeps the raw URI as the non-display
   * address for lock/announcement while exposing only a human label and hostname to callers.
   */
  fun parseServer(server: String): PopopxXftpNode? {
    val raw = server.trim()
    val schemeEnd = raw.indexOf("://")
    if (schemeEnd <= 0) return null
    if (!raw.substring(0, schemeEnd).equals("xftp", ignoreCase = true)) return null
    var authority = raw.substring(schemeEnd + 3).substringBefore('/').substringBefore('?').substringBefore('#')
    if (authority.contains('@')) authority = authority.substringAfterLast('@')
    if (authority.isBlank()) return null
    val hostPort = authority.split(',').firstOrNull()?.trim().orEmpty()
    if (hostPort.isBlank() || hostPort.any { it.isWhitespace() || it == '|' }) return null
    val host: String
    val port: Int
    if (hostPort.startsWith("[")) {
      val end = hostPort.indexOf(']')
      if (end <= 1) return null
      host = hostPort.substring(1, end)
      port = hostPort.substring(end + 1).removePrefix(":").toIntOrNull() ?: PopopxXftpNode.DEFAULT_XFTP_PORT
    } else {
      val parts = hostPort.split(':')
      if (parts.size > 2) return null
      host = parts[0]
      port = parts.getOrNull(1)?.toIntOrNull() ?: PopopxXftpNode.DEFAULT_XFTP_PORT
    }
    if (host.isBlank() || port !in 1..65535) return null
    val local = host.contains(PopopxXftpNode.LOCAL_NODE_NAME, ignoreCase = true)
    val label = if (local) PopopxXftpNode.LOCAL_NODE_NAME else host
    val id = "xftp:" + host.lowercase() + ":" + port
    return PopopxXftpNode(id = id, label = label, host = host, port = port, address = raw, local = local)
  }

  /** Flattens configured user server rows into deduplicated XFTP nodes. Enabled rows win; disabled rows are fallback. */
  fun nodesFromServers(groups: List<UserOperatorServers>): List<PopopxXftpNode> {
    val rows = groups.flatMap { it.xftpServers }.filter { !it.deleted && !it.isBlank }
    val enabledRows = rows.filter { it.enabled }
    val chosen = if (enabledRows.isNotEmpty()) enabledRows else rows
    val seen = LinkedHashSet<String>()
    val out = ArrayList<PopopxXftpNode>()
    for (row in chosen) {
      val node = parseServer(row.server) ?: continue
      if (seen.add(node.id)) out.add(node)
    }
    return out
  }

  fun fresh(probes: Map<String, PopopxXftpNodeProbe>, nowMs: Long, ttlMs: Long = CACHE_TTL_MS): Map<String, PopopxXftpNodeProbe> =
    probes.filterValues { it.completedAtMs + ttlMs > nowMs }

  /** Healthy nodes only, local LAN node first, then ascending RTT. Unreachable/timed out nodes are removed. */
  fun rankHealthy(nodes: List<PopopxXftpNode>, probes: Map<String, PopopxXftpNodeProbe>): List<PopopxXftpNode> {
    val byId = nodes.associateBy { it.id }
    return probes.values
      .asSequence()
      .filter { it.healthy }
      .mapNotNull { probe -> probe.rttMs?.let { rtt -> byId[probe.nodeId]?.let { it to rtt } } }
      .distinctBy { it.first.id }
      .sortedWith(compareBy<Pair<PopopxXftpNode, Long>> { if (it.first.local) 0 else 1 }.thenBy { it.second }.thenBy { it.first.id })
      .map { it.first }
      .toList()
  }

  fun selectBest(nodes: List<PopopxXftpNode>, probes: Map<String, PopopxXftpNodeProbe>): PopopxXftpNode? =
    rankHealthy(nodes, probes).firstOrNull()

  /**
   * Probes all [nodes] concurrently and returns within [budgetMs] (default 600 ms). Each node's own timeout is
   * bounded below the total budget so one dead relay cannot stall the round.
   */
  suspend fun probe(
    nodes: List<PopopxXftpNode>,
    transport: PopopxXftpProbeTransport = directTransport,
    budgetMs: Long = PROBE_BUDGET_MS,
    perNodeTimeoutMs: Long = PER_NODE_TIMEOUT_MS,
  ): PopopxXftpNodeProbeRound {
    val unique = nodes.distinctBy { it.id }
    if (unique.isEmpty()) return PopopxXftpNodeProbeRound(unique, emptyMap(), emptyList(), null, 0L)
    val effectiveBudget = budgetMs.coerceAtLeast(1L)
    val effectivePerNode = perNodeTimeoutMs.coerceIn(1L, effectiveBudget)
    val started = monotonicMillis()
    val probes = withTimeoutOrNull(effectiveBudget) {
      coroutineScope {
        unique.map { node ->
          async {
            val rtt = try {
              withTimeoutOrNull(effectivePerNode) {
                transport.handshakeMillis(node.host, node.port, effectivePerNode)
              }
            } catch (e: CancellationException) {
              throw e
            } catch (_: Throwable) {
              null
            }
            PopopxXftpNodeProbe(
              nodeId = node.id,
              rttMs = rtt?.takeIf { it >= 0L && it <= effectivePerNode },
              completedAtMs = monotonicMillis(),
              reason = if (rtt == null) UNREACHABLE_REASON else null,
            )
          }
        }.awaitAll().associateBy { it.nodeId }
      }
    } ?: unique.associate { node ->
      node.id to PopopxXftpNodeProbe(node.id, null, monotonicMillis(), UNREACHABLE_REASON)
    }
    val elapsed = (monotonicMillis() - started).coerceAtLeast(0L)
    val ranked = rankHealthy(unique, probes)
    return PopopxXftpNodeProbeRound(
      nodes = unique,
      probes = probes,
      ranked = ranked,
      selected = ranked.firstOrNull(),
      elapsedMs = elapsed,
    )
  }

  /** Loads the user's configured XFTP servers without logging any address or host. */
  suspend fun loadConfiguredNodes(rh: Long? = null): List<PopopxXftpNode> {
    if (!ChatController.hasChatCtrl()) return emptyList()
    val servers = try {
      ChatController.getUserServers(rh)
    } catch (e: CancellationException) {
      throw e
    } catch (_: Throwable) {
      null
    } ?: return emptyList()
    return nodesFromServers(servers)
  }
}

/** Smooth automatic failover state: two consecutive failures move from the current node to the next ranked candidate. */
class PopopxXftpNodeLock(
  private val candidates: List<PopopxXftpNode>,
  initial: PopopxXftpNode? = candidates.firstOrNull(),
  private val failureThreshold: Int = PopopxXftpNodeSelector.FAILOVER_CONSECUTIVE_TIMEOUTS,
) {
  private var index: Int = initial?.let { selected -> candidates.indexOfFirst { it.id == selected.id } }?.takeIf { it >= 0 } ?: 0
  private var failures: Int = 0

  fun current(): PopopxXftpNode? = candidates.getOrNull(index)
  fun candidates(): List<PopopxXftpNode> = candidates
  fun consecutiveFailures(): Int = failures

  fun onSuccess() {
    failures = 0
  }

  fun onFailure(): PopopxXftpNode? {
    if (candidates.isEmpty()) return null
    failures += 1
    if (failures < failureThreshold.coerceAtLeast(1)) return null
    failures = 0
    if (candidates.size <= 1) return null
    index = (index + 1) % candidates.size
    return current()
  }

  fun switchTo(node: PopopxXftpNode): Boolean {
    val found = candidates.indexOfFirst { it.id == node.id }
    if (found < 0) return false
    index = found
    failures = 0
    return true
  }

}

/**
 * Applies a room's selected XFTP node to the core's enabled XFTP servers so uploads target the same relay as the host
 * announcement. The original full server list is snapshotted and restored when no live room lock remains.
 */
object PopopxXftpNodeLocker {
  private val mutex = Mutex()
  private var originalServers: List<UserOperatorServers>? = null
  private var originalNodeId: String? = null
  private val holders = LinkedHashMap<String, String>()

  suspend fun lockForSession(sessionId: String, node: PopopxXftpNode): Boolean = mutex.withLock {
    if (sessionId.isBlank() || node.address.isBlank()) return@withLock false
    holders[sessionId] = node.id
    if (!ChatController.hasChatCtrl()) return@withLock false
    applyNodeLocked(node, force = originalNodeId != node.id)
  }

  suspend fun releaseSession(sessionId: String) {
    mutex.withLock {
      holders.remove(sessionId)
      if (holders.isNotEmpty()) return@withLock
      val snapshot = originalServers ?: return@withLock
      originalServers = null
      originalNodeId = null
      if (ChatController.hasChatCtrl()) {
        try {
          ChatController.setUserServers(null, snapshot)
        } catch (e: CancellationException) {
          throw e
        } catch (_: Throwable) {
          // Restore is best-effort; never crash the live sheet teardown.
        }
      }
    }
  }

  suspend fun lockedNodeId(): String? = mutex.withLock { originalNodeId }

  private suspend fun applyNodeLocked(node: PopopxXftpNode, force: Boolean): Boolean {
    val current = try {
      ChatController.getUserServers(null)
    } catch (e: CancellationException) {
      throw e
    } catch (_: Throwable) {
      null
    } ?: return false
    if (originalServers == null) originalServers = current
    if (!force && originalNodeId == node.id) return true
    var matched = false
    val updated = current.map { group ->
      val changedXftp = group.xftpServers.map { server ->
        val parsed = PopopxXftpNodeSelector.parseServer(server.server)
        val isTarget = !server.deleted && (
          server.server.trim() == node.address.trim() ||
            (parsed != null && parsed.id == node.id)
          )
        if (isTarget) matched = true
        server.copy(enabled = isTarget)
      }
      group.copy(xftpServers = changedXftp)
    }
    if (!matched) return false
    val ok = try {
      ChatController.setUserServers(null, updated)
    } catch (e: CancellationException) {
      throw e
    } catch (_: Throwable) {
      false
    }
    if (ok) {
      originalNodeId = node.id
    } else if (originalNodeId == null) {
      originalServers = null
    }
    return ok
  }
}
