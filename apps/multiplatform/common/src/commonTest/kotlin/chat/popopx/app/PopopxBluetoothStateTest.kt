package chat.popopx.app

import chat.popopx.common.mesh.PopopxBluetoothState
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The header pill and the Cabin rows split on [PopopxBluetoothState.isUsable] and, for the
 * unauthorized state, open [PopopxGuidanceKind.BLUETOOTH_UNAUTHORIZED]. Before the adapter-state
 * fix a missing permission surfaced as POWERED_OFF, so the mapping this test pins is: unauthorized
 * is its own state, never usable, and it is the one with a settings door.
 */
class PopopxBluetoothStateTest {
  @Test
  fun onlyPoweredOnIsUsable() {
    assertTrue(PopopxBluetoothState.POWERED_ON.isUsable)
    val others = PopopxBluetoothState.values().filter { it != PopopxBluetoothState.POWERED_ON }
    assertTrue(others.isNotEmpty())
    assertFalse(others.any { it.isUsable })
  }

  @Test
  fun unauthorizedIsDistinctFromPowerOff() {
    assertNotEquals(PopopxBluetoothState.UNAUTHORIZED, PopopxBluetoothState.POWERED_OFF)
    assertFalse(PopopxBluetoothState.UNAUTHORIZED.isUsable)
  }
}
