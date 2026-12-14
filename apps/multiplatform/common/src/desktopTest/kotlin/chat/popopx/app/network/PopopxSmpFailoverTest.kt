package chat.popopx.app.network

import chat.popopx.common.model.PopopxSmpFailover
import chat.popopx.common.model.SmpFailoverOutcome
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The silent SMP failover that runs link creation, address creation and connect: the policy that
 * decides when a failed relay attempt is retried silently and when the single terminal notice fires.
 *
 * The three scenarios are the acceptance list from the ambiguous-popup defect (2026-12-13): a
 * failure followed by success must leave zero popups, an all-failed poll exactly one, and a
 * cancelled poll none - with the remaining attempts stopped, not merely muted.
 */
internal class PopopxSmpFailoverTest {
  private class Failures {
    var popups = 0
    fun popup() {
      popups += 1
    }
  }

  @Test
  fun aFailedNodeFollowedByASuccessfulOneLeavesZeroPopupEvents() = runBlocking<Unit> {
    val failures = Failures()
    var attempts = 0
    val outcome = PopopxSmpFailover.run<Result<String>>(
      attempt = { index ->
        attempts += 1
        if (index == 1) Result.failure(IllegalStateException("relay 1 timed out")) else Result.success("linked")
      },
      isRetryable = { it.isFailure },
      onExhausted = { failures.popup() },
      delayMillis = { 0 },
    )
    assertEquals(2, attempts, "the second node is tried once the first failed")
    val answered = assertIs<SmpFailoverOutcome.Answered<Result<String>>>(outcome)
    assertTrue(answered.result.isSuccess, "the success of the second node is the final answer")
    assertEquals("linked", answered.result.getOrNull())
    assertEquals(0, failures.popups, "no popup may fire while a later node succeeds")
  }

  @Test
  fun everyNodeFailingRaisesExactlyOnePopup() = runBlocking<Unit> {
    val failures = Failures()
    var attempts = 0
    val outcome = PopopxSmpFailover.run<Result<String>>(
      attempt = {
        attempts += 1
        Result.failure(IllegalStateException("relay $attempts timed out"))
      },
      isRetryable = { it.isFailure },
      onExhausted = { failures.popup() },
      delayMillis = { 0 },
    )
    assertEquals(PopopxSmpFailover.MAXIMUM_ATTEMPTS, attempts, "every candidate is tried")
    val exhausted = assertIs<SmpFailoverOutcome.Exhausted>(outcome)
    assertEquals(PopopxSmpFailover.MAXIMUM_ATTEMPTS, exhausted.attempts)
    assertEquals(1, failures.popups, "one aggregated notice after all nodes failed")
  }

  @Test
  fun aCancelledPollStopsFurtherNodesAndLeavesNoPopup() = runBlocking<Unit> {
    val failures = Failures()
    var attempts = 0
    val outcome = PopopxSmpFailover.run<Result<String>>(
      attempt = {
        attempts += 1
        Result.failure(IllegalStateException("relay timed out"))
      },
      isRetryable = { it.isFailure },
      isActive = { attempts == 0 },
      onExhausted = { failures.popup() },
      delayMillis = { 0 },
    )
    assertEquals(1, attempts, "cancellation between attempts stops the remaining nodes")
    assertIs<SmpFailoverOutcome.Cancelled>(outcome)
    assertEquals(0, failures.popups, "a cancelled poll must not leave a delayed popup")
  }

  @Test
  fun cancellingDuringTheBackoffAlsoStopsTheNextNodeSilently() = runBlocking<Unit> {
    val failures = Failures()
    var attempts = 0
    var cancelled = false
    val outcome = PopopxSmpFailover.run<Result<String>>(
      attempt = {
        attempts += 1
        Result.failure(IllegalStateException("relay timed out"))
      },
      isRetryable = { it.isFailure },
      isActive = { !cancelled },
      onExhausted = { failures.popup() },
      delayMillis = {
        // The user dismisses the progress exactly while the failover waits before the next node.
        cancelled = true
        0
      },
    )
    assertEquals(1, attempts, "the next node is never attempted after the cancel")
    assertIs<SmpFailoverOutcome.Cancelled>(outcome)
    assertEquals(0, failures.popups)
  }

  @Test
  fun aCancelledBeforeTheFirstAttemptTouchesNothing() = runBlocking<Unit> {
    val failures = Failures()
    var attempts = 0
    val outcome = PopopxSmpFailover.run<Result<String>>(
      attempt = {
        attempts += 1
        Result.success("unreachable")
      },
      isRetryable = { it.isFailure },
      isActive = { false },
      onExhausted = { failures.popup() },
      delayMillis = { 0 },
    )
    assertEquals(0, attempts)
    assertIs<SmpFailoverOutcome.Cancelled>(outcome)
    assertEquals(0, failures.popups)
  }

  @Test
  fun anAttemptThatReportsItsOwnCancellationEndsThePoll() = runBlocking<Unit> {
    val failures = Failures()
    var attempts = 0
    val outcome = PopopxSmpFailover.run<Result<String>>(
      attempt = {
        attempts += 1
        null
      },
      isRetryable = { it.isFailure },
      onExhausted = { failures.popup() },
      delayMillis = { 0 },
    )
    assertEquals(1, attempts)
    assertIs<SmpFailoverOutcome.Cancelled>(outcome)
    assertEquals(0, failures.popups)
  }

  @Test
  fun aNonRetryableAnswerIsTheFinalAnswerImmediately() = runBlocking<Unit> {
    val failures = Failures()
    var attempts = 0
    val outcome = PopopxSmpFailover.run<Result<String>>(
      attempt = {
        attempts += 1
        Result.failure(IllegalArgumentException("invalid link"))
      },
      isRetryable = { false },
      onExhausted = { failures.popup() },
      delayMillis = { 0 },
    )
    assertEquals(1, attempts, "an error that is not a network failure is not retried")
    val answered = assertIs<SmpFailoverOutcome.Answered<Result<String>>>(outcome)
    assertTrue(answered.result.isFailure, "the caller's own error handling receives it untouched")
    assertEquals(0, failures.popups)
  }

  @Test
  fun aFirstAttemptSuccessNeverRetriesAndNeverAlerts() = runBlocking<Unit> {
    val failures = Failures()
    var attempts = 0
    val outcome = PopopxSmpFailover.run<Result<String>>(
      attempt = {
        attempts += 1
        Result.success("linked")
      },
      isRetryable = { it.isFailure },
      onExhausted = { failures.popup() },
      delayMillis = { 0 },
    )
    assertEquals(1, attempts)
    assertIs<SmpFailoverOutcome.Answered<Result<String>>>(outcome)
    assertEquals(0, failures.popups)
  }

  @Test
  fun theReplyRhythmDoublesFromHalfASecondAndCapsAtTwoSeconds() {
    for (sample in 1..50) {
      assertTrue(PopopxSmpFailover.defaultDelayMillis(1) in 425..575, "attempt 2 waits ~500 ms")
      assertTrue(PopopxSmpFailover.defaultDelayMillis(2) in 850..1150, "attempt 3 waits ~1 s")
      assertTrue(PopopxSmpFailover.defaultDelayMillis(3) in 1700..2300, "further attempts cap at ~2 s")
    }
    assertEquals(3, PopopxSmpFailover.MAXIMUM_ATTEMPTS, "the attempt budget matches the iOS twin")
  }

  @Test
  fun theProgressStreamWalksEachAttemptAndStopsAtTheAnswer() = runBlocking<Unit> {
    val failures = Failures()
    val events = mutableListOf<String>()
    val outcome = PopopxSmpFailover.run<Result<String>>(
      attempt = { index ->
        if (index == 1) Result.failure(IllegalStateException("relay 1 timed out")) else Result.success("linked")
      },
      isRetryable = { it.isFailure },
      onAttempt = { index, total -> events.add("Connecting($index/$total)") },
      onExhausted = { events.add("Exhausted"); failures.popup() },
      delayMillis = { 0 },
    )
    assertEquals(
      listOf("Connecting(1/3)", "Connecting(2/3)"),
      events,
      "the surface sees one live event per attempt and no terminal event on success"
    )
    assertIs<SmpFailoverOutcome.Answered<Result<String>>>(outcome)
    assertEquals(0, failures.popups, "progress events must not carry error dialogs with them")
  }

  @Test
  fun exhaustionReportsEveryAttemptBeforeTheSinglePopup() = runBlocking<Unit> {
    val failures = Failures()
    val events = mutableListOf<String>()
    var attempts = 0
    val outcome = PopopxSmpFailover.run<Result<String>>(
      attempt = {
        attempts += 1
        Result.failure(IllegalStateException("relay $attempts timed out"))
      },
      isRetryable = { it.isFailure },
      onAttempt = { index, total -> events.add("Connecting($index/$total)") },
      onExhausted = { events.add("Exhausted"); failures.popup() },
      delayMillis = { 0 },
    )
    assertEquals(
      listOf("Connecting(1/3)", "Connecting(2/3)", "Connecting(3/3)", "Exhausted"),
      events,
      "the counter reaches the last node before the one aggregated notice"
    )
    assertIs<SmpFailoverOutcome.Exhausted>(outcome)
    assertEquals(1, failures.popups)
  }

  @Test
  fun aCancellationMidPollStopsTheProgressStreamWhereItStands() = runBlocking<Unit> {
    val failures = Failures()
    val events = mutableListOf<String>()
    var cancelled = false
    val outcome = PopopxSmpFailover.run<Result<String>>(
      attempt = { Result.failure(IllegalStateException("relay timed out")) },
      isRetryable = { it.isFailure },
      isActive = { !cancelled },
      onAttempt = { index, total -> events.add("Connecting($index/$total)") },
      onExhausted = { events.add("Exhausted"); failures.popup() },
      delayMillis = {
        cancelled = true
        0
      },
    )
    assertEquals(listOf("Connecting(1/3)"), events, "no attempt is announced after the cancel")
    assertIs<SmpFailoverOutcome.Cancelled>(outcome)
    assertEquals(0, failures.popups)
  }

  @Test
  fun aCancelledBeforeTheFirstAttemptAnnouncesNothing() = runBlocking<Unit> {
    val events = mutableListOf<String>()
    val outcome = PopopxSmpFailover.run<Result<String>>(
      attempt = { Result.success("unreachable") },
      isRetryable = { it.isFailure },
      isActive = { false },
      onAttempt = { index, total -> events.add("Connecting($index/$total)") },
      delayMillis = { 0 },
    )
    assertEquals(emptyList(), events)
    assertIs<SmpFailoverOutcome.Cancelled>(outcome)
  }

  @Test
  fun aNonRetryableFailureAnnouncesOnlyTheAttemptItAnswered() = runBlocking<Unit> {
    val events = mutableListOf<String>()
    val outcome = PopopxSmpFailover.run<Result<String>>(
      attempt = { Result.failure(IllegalArgumentException("invalid link")) },
      isRetryable = { false },
      onAttempt = { index, total -> events.add("Connecting($index/$total)") },
      delayMillis = { 0 },
    )
    assertEquals(listOf("Connecting(1/3)"), events)
    val answered = assertIs<SmpFailoverOutcome.Answered<Result<String>>>(outcome)
    assertTrue(answered.result.isFailure)
  }
}
