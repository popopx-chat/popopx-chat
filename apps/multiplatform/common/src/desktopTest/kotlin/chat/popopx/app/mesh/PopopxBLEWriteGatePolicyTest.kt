package chat.popopx.app.mesh

import chat.popopx.common.mesh.PopopxBLEWriteGatePolicy
import chat.popopx.common.mesh.PopopxBLEWriteGatePolicy.FailureOutcome
import chat.popopx.common.mesh.PopopxBLEWriteGatePolicy.State
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Android API < 33 accepts a legacy write before the stack sent it. This policy is the write gate that
 * keeps the link shut until `onCharacteristicWrite`, and the exponential backoff that replaces the old
 * fixed 250ms refusal loop. It lives in commonMain so desktopTest can pin every state transition.
 */
class PopopxBLEWriteGatePolicyTest {
  @Test
  fun legacyAcceptedWriteHoldsGateUntilCallbackSuccess() {
    val gate = PopopxBLEWriteGatePolicy()
    assertTrue(gate.isGateOpen("c:A"))
    assertEquals(State.IDLE, gate.state("c:A"))

    assertEquals(State.AWAITING_CALLBACK, gate.onWriteAccepted("c:A", awaitsCallback = true))
    assertFalse(gate.isGateOpen("c:A"), "pre-33 accepted write must keep the gate shut until the callback")
    assertTrue(gate.isAwaitingCallback("c:A"))

    assertNull(gate.onCallback("c:A", success = true))
    assertTrue(gate.isGateOpen("c:A"), "onCharacteristicWrite success releases the write gate")
    assertFalse(gate.isAwaitingCallback("c:A"))
    assertEquals(0, gate.failureCount("c:A"))
  }

  @Test
  fun refusedWritesBackOffExponentiallyThenReconnect() {
    val gate =
      PopopxBLEWriteGatePolicy(initialBackoffMillis = 250, maxBackoffMillis = 4_000, maxAttempts = 4)

    val first = gate.onWriteRefused("c:A") as FailureOutcome.Retry
    assertEquals(1, first.attempt)
    assertEquals(250L, first.delayMillis)
    assertEquals(State.BACKOFF, gate.state("c:A"))
    assertFalse(gate.isGateOpen("c:A"))

    val second = gate.onWriteRefused("c:A") as FailureOutcome.Retry
    assertEquals(2, second.attempt)
    assertEquals(500L, second.delayMillis)

    val third = gate.onWriteRefused("c:A") as FailureOutcome.Retry
    assertEquals(3, third.attempt)
    assertEquals(1_000L, third.delayMillis)

    val fourth = gate.onWriteRefused("c:A") as FailureOutcome.Reconnect
    assertEquals(4, fourth.attempts)
    assertEquals(State.RECONNECT, gate.state("c:A"))
    assertFalse(gate.isGateOpen("c:A"), "reconnect tears the link down instead of retrying forever")
    assertTrue(gate.onWriteRefused("c:A") is FailureOutcome.Reconnect)
  }

  @Test
  fun retryDueReleasesGateWithoutResettingBackoffAndSuccessResetsIt() {
    val gate = PopopxBLEWriteGatePolicy()
    gate.onWriteRefused("c:A")
    assertEquals(1, gate.failureCount("c:A"))
    assertFalse(gate.isGateOpen("c:A"))

    gate.onRetryDue("c:A")
    assertTrue(gate.isGateOpen("c:A"), "the backoff deadline reopens the write gate")
    assertEquals(1, gate.failureCount("c:A"), "reopening the gate does not erase the failure streak")

    assertEquals(State.AWAITING_CALLBACK, gate.onWriteAccepted("c:A", awaitsCallback = true))
    assertFalse(gate.isGateOpen("c:A"))
    assertNull(gate.onCallback("c:A", success = true))
    assertTrue(gate.isGateOpen("c:A"))
    assertEquals(0, gate.failureCount("c:A"), "a settled write breaks the backoff streak")

    val retry = gate.onWriteRefused("c:A") as FailureOutcome.Retry
    assertEquals(250L, retry.delayMillis)
  }

  @Test
  fun callbackFailureAndTimeoutShareTheBackoffLadderAndReachReconnect() {
    val gate = PopopxBLEWriteGatePolicy(maxAttempts = 3)

    gate.onWriteAccepted("c:A", awaitsCallback = true)
    val timeout = gate.onCallbackTimeout("c:A") as FailureOutcome.Retry
    assertEquals(1, timeout.attempt)
    assertEquals(250L, timeout.delayMillis)
    assertFalse(gate.isAwaitingCallback("c:A"))
    assertFalse(gate.isGateOpen("c:A"))

    gate.onRetryDue("c:A")
    gate.onWriteAccepted("c:A", awaitsCallback = true)
    val failed = gate.onCallback("c:A", success = false) as FailureOutcome.Retry
    assertEquals(2, failed.attempt)
    assertEquals(500L, failed.delayMillis)

    gate.onRetryDue("c:A")
    gate.onWriteAccepted("c:A", awaitsCallback = true)
    val reconnect = gate.onCallbackTimeout("c:A") as FailureOutcome.Reconnect
    assertEquals(3, reconnect.attempts)
    assertEquals(State.RECONNECT, gate.state("c:A"))
    assertFalse(gate.isGateOpen("c:A"))
  }

  @Test
  fun api33AcceptedWriteKeepsGateOpenAndResetsFailures() {
    val gate = PopopxBLEWriteGatePolicy()
    gate.onWriteRefused("c:A")
    assertEquals(1, gate.failureCount("c:A"))

    assertEquals(State.IDLE, gate.onWriteAccepted("c:A", awaitsCallback = false))
    assertTrue(gate.isGateOpen("c:A"))
    assertEquals(0, gate.failureCount("c:A"))
  }

  @Test
  fun linksAreIsolatedAndClosingOneClearsItsGate() {
    val gate = PopopxBLEWriteGatePolicy()
    gate.onWriteAccepted("c:A", awaitsCallback = true)
    gate.onWriteRefused("c:B")
    gate.onWriteRefused("c:B")

    assertFalse(gate.isGateOpen("c:A"))
    assertEquals(State.BACKOFF, gate.state("c:B"))
    assertEquals(2, gate.failureCount("c:B"))
    assertEquals(0, gate.failureCount("c:A"))

    gate.onLinkClosed("c:B")
    assertEquals(State.IDLE, gate.state("c:B"))
    assertEquals(0, gate.failureCount("c:B"))
    assertFalse(gate.isGateOpen("c:A"), "closing one link must not release another's pending callback")
  }

  @Test
  fun backoffDelayIsCappedAtMaxBackoff() {
    val gate = PopopxBLEWriteGatePolicy(initialBackoffMillis = 250, maxBackoffMillis = 4_000, maxAttempts = 10)
    assertEquals(250L, gate.backoffDelayMillis(1))
    assertEquals(500L, gate.backoffDelayMillis(2))
    assertEquals(1_000L, gate.backoffDelayMillis(3))
    assertEquals(2_000L, gate.backoffDelayMillis(4))
    assertEquals(4_000L, gate.backoffDelayMillis(5))
    assertEquals(4_000L, gate.backoffDelayMillis(40))
  }
}
