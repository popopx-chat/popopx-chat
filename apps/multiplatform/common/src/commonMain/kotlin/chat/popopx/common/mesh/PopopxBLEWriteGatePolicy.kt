package chat.popopx.common.mesh

/**
 * Per-link write gate state for the BLE transport. API < 33 accepts a legacy write before the vendor
 * stack has actually transmitted it, so an accepted write holds the gate closed until
 * `onCharacteristicWrite` settles it. A refused write (or a callback that never arrives) backs off
 * exponentially instead of re-entering a fixed-delay retry loop; after [maxAttempts] consecutive
 * failures the caller tears the link down and re-dials to clear the stack's busy flag.
 */
class PopopxBLEWriteGatePolicy(
  private val initialBackoffMillis: Long = DEFAULT_INITIAL_BACKOFF_MILLIS,
  private val maxBackoffMillis: Long = DEFAULT_MAX_BACKOFF_MILLIS,
  private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
) {
  enum class State { IDLE, AWAITING_CALLBACK, BACKOFF, RECONNECT }

  sealed class FailureOutcome {
    data class Retry(val attempt: Int, val delayMillis: Long) : FailureOutcome()
    data class Reconnect(val attempts: Int) : FailureOutcome()
  }

  private class Entry {
    var awaitingCallback: Boolean = false
    var failures: Int = 0
    var state: State = State.IDLE
  }

  private val entries = HashMap<String, Entry>()

  init {
    require(initialBackoffMillis > 0L) { "initialBackoffMillis must be positive" }
    require(maxBackoffMillis >= initialBackoffMillis) { "maxBackoffMillis must cover initialBackoffMillis" }
    require(maxAttempts >= 1) { "maxAttempts must be positive" }
  }

  fun state(linkID: String): State = entries[linkID]?.state ?: State.IDLE

  fun isGateOpen(linkID: String): Boolean = state(linkID) == State.IDLE

  fun isAwaitingCallback(linkID: String): Boolean = entries[linkID]?.awaitingCallback == true

  fun failureCount(linkID: String): Int = entries[linkID]?.failures ?: 0

  fun onWriteAccepted(linkID: String, awaitsCallback: Boolean): State {
    val entry = entry(linkID)
    entry.awaitingCallback = awaitsCallback
    if (awaitsCallback) {
      entry.state = State.AWAITING_CALLBACK
    } else {
      entry.failures = 0
      entry.state = State.IDLE
    }
    return entry.state
  }

  fun onWriteRefused(linkID: String): FailureOutcome {
    entry(linkID).awaitingCallback = false
    return fail(linkID)
  }

  fun onCallback(linkID: String, success: Boolean): FailureOutcome? {
    val entry = entries[linkID] ?: return if (success) null else fail(linkID)
    entry.awaitingCallback = false
    if (success) {
      entry.failures = 0
      entry.state = State.IDLE
      return null
    }
    return fail(linkID)
  }

  fun onCallbackTimeout(linkID: String): FailureOutcome {
    entry(linkID).awaitingCallback = false
    return fail(linkID)
  }

  fun onNotificationSent(linkID: String) {
    val entry = entries[linkID] ?: return
    entry.awaitingCallback = false
    entry.failures = 0
    entry.state = State.IDLE
  }

  fun onRetryDue(linkID: String) {
    val entry = entries[linkID] ?: return
    if (entry.state == State.BACKOFF) {
      entry.awaitingCallback = false
      entry.state = State.IDLE
    }
  }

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

  private fun fail(linkID: String): FailureOutcome {
    val entry = entry(linkID)
    entry.awaitingCallback = false
    val attempts = entry.failures + 1
    entry.failures = attempts
    if (attempts >= maxAttempts) {
      entry.state = State.RECONNECT
      return FailureOutcome.Reconnect(attempts)
    }
    entry.state = State.BACKOFF
    return FailureOutcome.Retry(attempts, backoffDelayMillis(attempts))
  }

  companion object {
    const val DEFAULT_INITIAL_BACKOFF_MILLIS: Long = 250L
    const val DEFAULT_MAX_BACKOFF_MILLIS: Long = 4_000L
    const val DEFAULT_MAX_ATTEMPTS: Int = 4
  }
}
