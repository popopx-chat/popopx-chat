package chat.popopx.app.hardware

import chat.popopx.common.views.hardware.PopopxHardwareProvisionEntryState
import chat.popopx.common.views.hardware.popopxHardwareProvisionDialogConfigured
import chat.popopx.common.views.hardware.popopxHardwareProvisionEntryLabel
import chat.popopx.common.views.hardware.popopxHardwareProvisionEntryState
import chat.popopx.res.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PopopxHardwareProvisionEntryStateTest {
  @Test
  fun entryLabelResourcesSwitchFromSetupToConfiguredCopy() {
    val setup = PopopxHardwareProvisionEntryState.NotConfigured
    val configured = PopopxHardwareProvisionEntryState.Configured
    assertEquals(MR.strings.popopx_hardware_provision_entry.key, popopxHardwareProvisionEntryLabel(setup).key)
    assertEquals(MR.strings.popopx_hardware_provision_success.key, popopxHardwareProvisionEntryLabel(configured).key)
  }

  @Test
  fun provisionSuccessAndDialogCloseUpdatesOuterEntryRow() {
    val nodeId = "popopx-esp-entry"
    var provisionedIds = emptySet<String>()
    var relayConfiguredAtMs: Long? = null
    var dialogOpen = false
    var dialogSucceeded = false

    fun outerState() = popopxHardwareProvisionEntryState(
      nodeId = nodeId,
      provisionedNodeIds = provisionedIds,
      relayConfiguredAtMs = relayConfiguredAtMs,
      runtimeProvisioned = false,
    )

    assertEquals(PopopxHardwareProvisionEntryState.NotConfigured, outerState())
    assertEquals(MR.strings.popopx_hardware_provision_entry.key, popopxHardwareProvisionEntryLabel(outerState()).key)

    dialogOpen = true
    assertFalse(popopxHardwareProvisionDialogConfigured(outerState(), dialogSucceeded))

    provisionedIds = setOf(nodeId)
    relayConfiguredAtMs = 1_700_000_000_000L
    dialogSucceeded = true
    assertTrue(popopxHardwareProvisionDialogConfigured(outerState(), dialogSucceeded))
    assertEquals(PopopxHardwareProvisionEntryState.Configured, outerState())

    dialogOpen = false
    dialogSucceeded = false
    assertEquals(PopopxHardwareProvisionEntryState.Configured, outerState())
    assertEquals(MR.strings.popopx_hardware_provision_success.key, popopxHardwareProvisionEntryLabel(outerState()).key)
    assertFalse(dialogOpen)
  }

  @Test
  fun coldStartRestoresConfiguredEntryFromPersistedMarker() {
    val nodeId = "popopx-esp-cold"
    val cold = popopxHardwareProvisionEntryState(
      nodeId = nodeId,
      provisionedNodeIds = emptySet(),
      relayConfiguredAtMs = 1_700_000_000_000L,
    )
    assertEquals(PopopxHardwareProvisionEntryState.Configured, cold)
    assertEquals(MR.strings.popopx_hardware_provision_success.key, popopxHardwareProvisionEntryLabel(cold).key)
    assertEquals(PopopxHardwareProvisionEntryState.NotConfigured, popopxHardwareProvisionEntryState(nodeId, emptySet(), null))
    assertEquals(
      PopopxHardwareProvisionEntryState.NotConfigured,
      popopxHardwareProvisionEntryState("other-node", setOf(nodeId), null),
    )
    assertEquals(
      PopopxHardwareProvisionEntryState.Configured,
      popopxHardwareProvisionEntryState(" $nodeId ", emptySet(), null, runtimeProvisioned = true),
    )
    assertEquals(
      PopopxHardwareProvisionEntryState.NotConfigured,
      popopxHardwareProvisionEntryState("   ", setOf(nodeId), 1L, runtimeProvisioned = true),
    )
  }
}
