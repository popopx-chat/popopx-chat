package chat.popopx.common.cfgsec

import chat.popopx.common.model.UserOperatorServers
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.PopopxPresetNodes

/**
 * Before a gift card is minted the app opens a one-time SMP queue, and the queue's TLS handshake
 * must trust the pin the core holds for that host. The core takes that pin from the user's server
 * table, where a row can still carry the pin of an older build (the operator rotates certificates;
 * rows written before the pin-carrying presets were shipped hold the pre-rotation pin, and every
 * new queue then fails certificate verification while open sockets keep working — the "nothing
 * completed, nothing was charged" mint rollback with no stated cause).
 *
 * This repairs by aligning the runtime table's SMP rows with the compiled pins of the current
 * build: only rows whose host this build carries a pin for are touched, only the key section of
 * the URI is rewritten (auth, port and host order stay), and the write goes through the same
 * silent transport the signed config channel uses — validate first, refuse on real errors, never
 * speak. The pins come from the obfuscated native tables and are never logged or rendered.
 */
internal object PopopxSmpTablePinRepair {
  data class Outcome(
    val compiledPins: Int = 0,
    val rows: Int = 0,
    val matched: Int = 0,
    val repaired: Int = 0,
    val unknown: Int = 0,
    val tableUnavailable: Boolean = false,
    val refusedByValidation: Boolean = false,
    val writeFailed: Boolean = false,
  ) {
    override fun toString(): String =
      "pins=$compiledPins rows=$rows matched=$matched repaired=$repaired unknown=$unknown" +
        (if (tableUnavailable) " table-unavailable" else "") +
        (if (refusedByValidation) " refused-by-validation" else "") +
        (if (writeFailed) " write-failed" else "")
  }

  suspend fun align(): Outcome {
    val pins = runCatching { PopopxPresetNodes.smpPins() }.getOrDefault(emptyMap())
    if (pins.isEmpty()) return Outcome()
    val table = PopopxServerConfigHostTransport.serverTable()
      ?: return Outcome(compiledPins = pins.size, tableUnavailable = true)
    val aligned = alignTable(table, pins)
    val outcome = Outcome(
      compiledPins = pins.size,
      rows = aligned.rows,
      matched = aligned.matched,
      repaired = aligned.repaired,
      unknown = aligned.unknown,
    )
    if (aligned.repaired == 0) return outcome
    // Same rule as the signed config channel: real validation errors refuse the write, while -1
    // ("the core could not be asked") is not a refusal.
    if (PopopxServerConfigHostTransport.validationErrorCount(aligned.table) > 0) {
      return outcome.copy(refusedByValidation = true)
    }
    if (!PopopxServerConfigHostTransport.replaceTable(aligned.table)) {
      return outcome.copy(writeFailed = true)
    }
    // Re-read so the core's ids for the rewritten rows are known to this process.
    PopopxServerConfigHostTransport.serverTable()
    Log.d(TAG, "smp pins realigned: $outcome")
    return outcome
  }

  internal data class Alignment(
    val table: List<UserOperatorServers>,
    val rows: Int,
    val matched: Int,
    val repaired: Int,
    val unknown: Int,
  )

  /** Pure: rewrites stale pins, keeps every other byte of every row, counts what it saw. */
  internal fun alignTable(table: List<UserOperatorServers>, pins: Map<String, String>): Alignment {
    var rows = 0
    var matched = 0
    var repaired = 0
    var unknown = 0
    val rewritten = table.map { group ->
      group.copy(smpServers = group.smpServers.map { row ->
        rows += 1
        if (row.deleted) return@map row
        val repin = popopxRepinSmpRow(row.server, pins)
        when {
          repin.uri != null -> { repaired += 1; row.copy(server = repin.uri) }
          repin.hostPinned -> { matched += 1; row }
          else -> { unknown += 1; row }
        }
      })
    }
    return Alignment(rewritten, rows, matched, repaired, unknown)
  }

  private const val TAG = "popopx-smp-pins"
}

/**
 * What one SMP row needs: [uri] is the repaired address when the row holds a stale pin for a host
 * the build ships a pin for; [hostPinned] says whether the row's host is known to the build at
 * all (so the caller can tell "already current" from "not ours"). Pure on purpose: the decision
 * must be testable without a core, and it must not consult the URI parser (JNI).
 */
internal data class PopopxSmpRowRepin(val uri: String?, val hostPinned: Boolean)

internal fun popopxRepinSmpRow(server: String, pins: Map<String, String>): PopopxSmpRowRepin {
  if (pins.isEmpty()) return PopopxSmpRowRepin(null, false)
  val schemeEnd = server.indexOf("://")
  if (schemeEnd < 0) return PopopxSmpRowRepin(null, false)
  val keyStart = schemeEnd + 3
  val at = server.indexOf('@', keyStart)
  if (at < 0) return PopopxSmpRowRepin(null, false)
  val hosts = server.substring(at + 1)
    .split(',')
    .map { it.substringBefore(':').trim() }
    .filter { it.isNotEmpty() }
  val compiled = hosts.firstNotNullOfOrNull { pins[it] } ?: return PopopxSmpRowRepin(null, false)
  val colon = server.indexOf(':', keyStart)
  val keyEnd = if (colon in keyStart until at) colon else at
  if (keyEnd <= keyStart) return PopopxSmpRowRepin(null, true)
  val currentKey = server.substring(keyStart, keyEnd)
  if (currentKey.trimEnd('=') == compiled.trimEnd('=')) return PopopxSmpRowRepin(null, true)
  // Keep the padding shape the row already used; unpadded base64 of a 32-byte key is 43 chars.
  val pinned =
    if (currentKey.endsWith("=") && !compiled.endsWith("=") && compiled.length % 4 == 3) "$compiled=" else compiled
  return PopopxSmpRowRepin(server.substring(0, keyStart) + pinned + server.substring(keyEnd), true)
}
