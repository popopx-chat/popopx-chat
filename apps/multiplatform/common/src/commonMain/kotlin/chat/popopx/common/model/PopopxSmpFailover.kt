package chat.popopx.common.model

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.random.Random

/** How a silent SMP failover run ended, in terms the caller acts on: an answer to handle exactly
 * as before (success, or a terminal non-network error), every attempt spent on retryable network
 * failures (one aggregated notice may be shown), or the operation going away mid-poll (nothing may
 * be shown, now or later). */
internal sealed class SmpFailoverOutcome<out R> {
  class Answered<R>(val result: R) : SmpFailoverOutcome<R>()
  data class Exhausted(val attempts: Int) : SmpFailoverOutcome<Nothing>()
  object Cancelled : SmpFailoverOutcome<Nothing>()
}

/**
 * Link/address creation and connect fail over between SMP servers without a per-attempt dialog.
 * Port of `PopopxCreationFailover` in apps/ios/Shared/Model/POPOPXAPI.swift, with the cancellation
 * gate this client needs.
 *
 * `sendCmdWithRetry` asks the user after *every* retryable network error, and its copy names the
 * server that failed - which is noise while the core is still rotating through relays, and the
 * source of the 2026-12-13 defect where the first relay's error was shown while a later attempt
 * succeeded (the ambiguous "error, then connected" experience). These flows re-issue the command
 * silently instead, and only the terminal outcome reaches the UI: an answer passes through
 * untouched, an exhausted run raises one aggregated notice via [onExhausted], and a run whose
 * operation was cancelled - the user closed the progress, navigated away, or the outer 15 s
 * ceiling fired - stops between attempts and never schedules a dialog afterwards.
 */
internal object PopopxSmpFailover {
  /** Matches the iOS twin's `maximumAttempts`: three attempts cover a transient single-server
   * failure without keeping the spinner up for long. The command keeps targeting the same
   * destination across attempts - relay rotation is the core's job, not the client's. */
  const val MAXIMUM_ATTEMPTS = 3

  /** The iOS `PopopxBackoff.creationFailover` rhythm: 500 ms before the second attempt, doubled
   * per further attempt, capped at 2 s, with ±15% jitter. */
  fun defaultDelayMillis(attempt: Int): Long {
    var base = 500L
    var remaining = attempt - 1
    while (remaining > 0 && base < 2000L) {
      base = (base * 2).coerceAtMost(2000L)
      remaining -= 1
    }
    return (base * (0.85 + Random.nextDouble() * 0.30)).toLong()
  }

  /**
   * Runs [attempt] up to [MAXIMUM_ATTEMPTS] times, again while the answer stays a retryable
   * network failure. The first attempt is immediate. A null answer from [attempt] reports a
   * cancellation that happened inside the attempt (e.g. the blocking core call noticed the
   * coroutine was cancelled).
   *
   * [isActive] is polled before every attempt and again before any terminal step, so a caller
   * whose operation was cancelled (progress dismissed, screen gone) gets [SmpFailoverOutcome.Cancelled]
   * with no dialog scheduled; coroutine cancellation aborts the same way through [delay].
   *
   * [onAttempt] reports each attempt the moment it starts (`index` of `total`), which is the
   * event the creation/connect surfaces turn into "trying relay node (i/N)". It fires only for
   * attempts that will actually run: a run cancelled before its first node reports nothing.
   */
  suspend fun <R> run(
    attempt: suspend (index: Int) -> R?,
    isRetryable: (R) -> Boolean,
    isActive: () -> Boolean = { true },
    onAttempt: ((index: Int, total: Int) -> Unit)? = null,
    onExhausted: ((attempts: Int) -> Unit)? = null,
    delayMillis: (attempt: Int) -> Long = ::defaultDelayMillis,
  ): SmpFailoverOutcome<R> {
    val budget = MAXIMUM_ATTEMPTS.coerceAtLeast(1)
    for (index in 1..budget) {
      if (!stillActive(isActive)) return SmpFailoverOutcome.Cancelled
      onAttempt?.invoke(index, budget)
      if (!stillActive(isActive)) return SmpFailoverOutcome.Cancelled
      val result = attempt(index) ?: return SmpFailoverOutcome.Cancelled
      if (!stillActive(isActive)) return SmpFailoverOutcome.Cancelled
      if (!isRetryable(result)) return SmpFailoverOutcome.Answered(result)
      if (index < budget) delay(delayMillis(index))
    }
    if (!stillActive(isActive)) return SmpFailoverOutcome.Cancelled
    onExhausted?.invoke(budget)
    return SmpFailoverOutcome.Exhausted(budget)
  }

  private suspend fun stillActive(isActive: () -> Boolean): Boolean =
    isActive() && currentCoroutineContext().isActive
}
