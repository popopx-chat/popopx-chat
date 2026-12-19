package chat.popopx.common.mesh

/**
 * Service-discovery watchdog policy for central BLE links. Older Android stacks (EMUI on API 29 in
 * particular) can drop `discoverServices()` when it is issued in the same frame as `STATE_CONNECTED`,
 * and never deliver `onServicesDiscovered`. The central therefore waits [discoveryDelayMillis], arms a
 * [timeoutMillis] watchdog, and on timeout tears down the stale `BluetoothGatt` and re-dials with the
 * same exponential backoff ladder the write gate uses (250/500/1000/2000 ms, capped at 4000 ms).
 *
 * Consecutive discovery timeouts hold their streak across the timeout-triggered redial so a stack that
 * stays wedged is not hammered at the first rung; `onServicesDiscovered` clears it.
 */
class PopopxBLEServiceDiscoveryPolicy(
  private val discoveryDelayMillis: Long = DEFAULT_DISCOVERY_DELAY_MILLIS,
  private val timeoutMillis: Long = DEFAULT_DISCOVERY_TIMEOUT_MILLIS,
  private val initialBackoffMillis: Long = DEFAULT_INITIAL_BACKOFF_MILLIS,
  private val maxBackoffMillis: Long = DEFAULT_MAX_BACKOFF_MILLIS,
) {
  enum class State { IDLE, DISCOVERY_DELAY, AWAITING_DISCOVERY, RECONNECT_BACKOFF }

  data class TimeoutOutcome(
    val timeouts: Int,
    val delayMillis: Long,
    val closeStaleHandle: Boolean = true,
    val reconnect: Boolean = true,
  )

  private class Entry {
    var state: State = State.IDLE
    var timeouts: Int = 0
  }

  private val entries = HashMap<String, Entry>()

  init {
    require(discoveryDelayMillis >= 0L) { "discoveryDelayMillis must not be negative" }
    require(timeoutMillis > 0L) { "timeoutMillis must be positive" }
    require(initialBackoffMillis > 0L) { "initialBackoffMillis must be positive" }
    require(maxBackoffMillis >= initialBackoffMillis) { "maxBackoffMillis must cover initialBackoffMillis" }
  }

  fun state(linkID: String): State = entries[linkID]?.state ?: State.IDLE

  fun isAwaitingDiscovery(linkID: String): Boolean = entries[linkID]?.state == State.AWAITING_DISCOVERY

  fun timeoutCount(linkID: String): Int = entries[linkID]?.timeouts ?: 0

  /** `STATE_CONNECTED` arrived: schedule `discoverServices()` after the stack-settle delay. */
  fun onConnected(linkID: String): Long {
    val entry = entry(linkID)
    entry.state = State.DISCOVERY_DELAY
    return discoveryDelayMillis
  }

  /** The delay elapsed and `discoverServices()` is being issued now; arm the watchdog for the returned window. */
  fun onDiscovering(linkID: String): Long {
    val entry = entry(linkID)
    entry.state = State.AWAITING_DISCOVERY
    return timeoutMillis
  }

  /**
   * No `onServicesDiscovered` arrived inside the watchdog window. The caller must disconnect and close
   * the stale handle, wait [TimeoutOutcome.delayMillis], and redial the same link.
   */
  fun onDiscoveryTimeout(linkID: String): TimeoutOutcome {
    val entry = entry(linkID)
    entry.timeouts += 1
    entry.state = State.RECONNECT_BACKOFF
    return TimeoutOutcome(
      timeouts = entry.timeouts,
      delayMillis = backoffDelayMillis(entry.timeouts),
      closeStaleHandle = true,
      reconnect = true,
    )
  }

  /** Discovery answered: the link is healthy, so the timeout streak and backoff ladder reset. */
  fun onServicesDiscovered(linkID: String) {
    entries.remove(linkID)
  }

  /** A close that is not a discovery-timeout teardown drops the link's history. */
  fun onLinkClosed(linkID: String) {
    entries.remove(linkID)
  }

  fun clear() {
    entries.clear()
  }

  fun backoffDelayMillis(attempt: Int): Long {
    require(attempt >= 1) { "attempt is one-based" }
    var delay = initialBackoffMillis
    var step = 1
    while (step < attempt && delay < maxBackoffMillis) {
      delay = if (delay > Long.MAX_VALUE / 2) maxBackoffMillis else delay * 2
      step++
    }
    return delay.coerceAtMost(maxBackoffMillis)
  }

  private fun entry(linkID: String): Entry = entries.getOrPut(linkID) { Entry() }

  companion object {
    const val DEFAULT_DISCOVERY_DELAY_MILLIS: Long = 350L
    const val DEFAULT_DISCOVERY_TIMEOUT_MILLIS: Long = 4_000L
    const val DEFAULT_INITIAL_BACKOFF_MILLIS: Long = 250L
    const val DEFAULT_MAX_BACKOFF_MILLIS: Long = 4_000L
  }
}
