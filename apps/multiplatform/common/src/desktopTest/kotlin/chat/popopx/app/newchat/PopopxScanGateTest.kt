package chat.popopx.app.newchat

import chat.popopx.common.ui.components.PopopxScanGate
import chat.popopx.common.ui.components.PopopxScanLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// The re-entry guards behind ScanCodeView, mirroring iOS `PopopxScanLatchTests` (:... in
// SnapshotTests.swift): a spent latch refuses forever, and the scan gate admits exactly one
// verification per code with one flight at a time, re-arming only for a *different* code after
// a failed verdict.

class PopopxScanLatchTest {
  @Test
  fun theFirstTakeWinsAndEveryLaterTakeIsRefused() {
    val latch = PopopxScanLatch()
    assertTrue(latch.take())
    assertTrue(latch.isSpent)
    assertFalse(latch.take())
    // There is deliberately no reset: a refused take must not re-arm the latch.
    assertTrue(latch.isSpent)
    assertFalse(latch.take())
    assertEquals(true, PopopxScanLatch().take())
  }
}

class PopopxScanGateTest {
  @Test
  fun aFrameIsRefusedWhileAVerificationIsInFlight() {
    val gate = PopopxScanGate()
    assertTrue(gate.begin("code-a"))
    assertTrue(gate.verifying)
    // A second frame — same code or another — must not start a second verify.
    assertFalse(gate.begin("code-a"))
    assertFalse(gate.begin("code-b"))
    gate.finish(false)
    assertFalse(gate.verifying)
  }

  @Test
  fun aFailedCodeIsNotRetriedByTheScannersFrameLoop() {
    val gate = PopopxScanGate()
    assertTrue(gate.begin("code-a"))
    gate.finish(false)
    // The Android scanner re-hands every frame it did not accept; the same wrong code must be
    // admitted zero more times, or the alert would reappear once a second behind the dialog.
    assertFalse(gate.begin("code-a"))
    assertFalse(gate.begin("code-a"))
    // A different code is a new attempt (iOS `.oncePerCode` semantics).
    assertTrue(gate.begin("code-b"))
    gate.finish(false)
    assertFalse(gate.begin("code-b"))
  }

  @Test
  fun aSuccessfulVerdictSpendsTheGateForGood() {
    val gate = PopopxScanGate()
    assertTrue(gate.begin("code-a"))
    gate.finish(true)
    // Success latches: frames arriving behind the closing sheet can never reopen the flow.
    assertFalse(gate.begin("code-a"))
    assertFalse(gate.begin("code-b"))
  }
}
