package chat.popopx.app.mesh

import chat.popopx.common.mesh.PopopxBLEServiceDiscoveryPolicy
import chat.popopx.common.mesh.PopopxBLEServiceDiscoveryPolicy.State
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pins the delayed service-discovery watchdog and its exponential redial ladder. The Android transport
 * invokes `discoverServices()` only after the delay, closes the stale GATT handle on timeout, and re-dials
 * after the delay returned by [PopopxBLEServiceDiscoveryPolicy.TimeoutOutcome].
 */
class PopopxBLEServiceDiscoveryPolicyTest {
  @Test
  fun connectedWaits350MillisThenArmsA4000MillisWatchdog() {
    val policy = PopopxBLEServiceDiscoveryPolicy()
    assertEquals(State.IDLE, policy.state("c:A"))

    assertEquals(350L, policy.onConnected("c:A"))
    assertEquals(State.DISCOVERY_DELAY, policy.state("c:A"))
    assertFalse(policy.isAwaitingDiscovery("c:A"), "no discovery watchdog is armed during the settle delay")

    assertEquals(4_000L, policy.onDiscovering("c:A"))
    assertEquals(State.AWAITING_DISCOVERY, policy.state("c:A"))
    assertTrue(policy.isAwaitingDiscovery("c:A"))
  }

  @Test
  fun timeoutClosesStaleGattAndReconnectsWithExponentialBackoff() {
    val policy = PopopxBLEServiceDiscoveryPolicy()
    val expectedDelays = listOf(250L, 500L, 1_000L, 2_000L, 4_000L, 4_000L)
    for ((index, expected) in expectedDelays.withIndex()) {
      assertEquals(350L, policy.onConnected("c:A"))
      assertEquals(4_000L, policy.onDiscovering("c:A"))
      val outcome = policy.onDiscoveryTimeout("c:A")
      assertEquals(index + 1, outcome.timeouts)
      assertEquals(expected, outcome.delayMillis)
      assertTrue(outcome.closeStaleHandle, "the watchdog must disconnect and close the stale BluetoothGatt")
      assertTrue(outcome.reconnect, "the watchdog must schedule a redial")
      assertEquals(State.RECONNECT_BACKOFF, policy.state("c:A"))
      assertFalse(policy.isAwaitingDiscovery("c:A"))
    }
  }

  @Test
  fun servicesDiscoveredResetsTimeoutStreakAndBackoff() {
    val policy = PopopxBLEServiceDiscoveryPolicy()
    policy.onConnected("c:A")
    policy.onDiscovering("c:A")
    assertEquals(250L, policy.onDiscoveryTimeout("c:A").delayMillis)
    policy.onConnected("c:A")
    policy.onDiscovering("c:A")
    assertEquals(500L, policy.onDiscoveryTimeout("c:A").delayMillis)

    policy.onConnected("c:A")
    policy.onDiscovering("c:A")
    policy.onServicesDiscovered("c:A")
    assertEquals(State.IDLE, policy.state("c:A"))
    assertEquals(0, policy.timeoutCount("c:A"))

    policy.onConnected("c:A")
    policy.onDiscovering("c:A")
    val outcome = policy.onDiscoveryTimeout("c:A")
    assertEquals(1, outcome.timeouts)
    assertEquals(250L, outcome.delayMillis, "a successful discovery restarts the ladder at the first rung")
  }

  @Test
  fun ordinaryCloseDropsOnlyThatLinksDiscoveryHistory() {
    val policy = PopopxBLEServiceDiscoveryPolicy()
    policy.onConnected("c:A")
    policy.onDiscovering("c:A")
    policy.onDiscoveryTimeout("c:A")
    policy.onConnected("c:B")
    policy.onDiscovering("c:B")

    policy.onLinkClosed("c:A")
    assertEquals(State.IDLE, policy.state("c:A"))
    assertEquals(0, policy.timeoutCount("c:A"))
    assertEquals(State.AWAITING_DISCOVERY, policy.state("c:B"))
    assertEquals(350L, policy.onConnected("c:A"), "a fresh connection starts at the settle delay again")

    policy.clear()
    assertEquals(State.IDLE, policy.state("c:B"))
  }

  @Test
  fun backoffDelayIsCappedAtFourSeconds() {
    val policy = PopopxBLEServiceDiscoveryPolicy()
    assertEquals(250L, policy.backoffDelayMillis(1))
    assertEquals(500L, policy.backoffDelayMillis(2))
    assertEquals(1_000L, policy.backoffDelayMillis(3))
    assertEquals(2_000L, policy.backoffDelayMillis(4))
    assertEquals(4_000L, policy.backoffDelayMillis(5))
    assertEquals(4_000L, policy.backoffDelayMillis(40))
  }
}
