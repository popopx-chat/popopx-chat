package chat.popopx.common.views.hardware

import chat.popopx.res.*
import dev.icerock.moko.resources.StringResource

enum class PopopxHardwareProvisionEntryState {
  NotConfigured,
  Configured,
}

fun popopxHardwareProvisionEntryState(
  nodeId: String,
  provisionedNodeIds: Set<String>,
  relayConfiguredAtMs: Long?,
  runtimeProvisioned: Boolean = false,
): PopopxHardwareProvisionEntryState {
  val normalized = nodeId.trim()
  if (normalized.isEmpty()) return PopopxHardwareProvisionEntryState.NotConfigured
  val provisioned = runtimeProvisioned ||
    relayConfiguredAtMs != null ||
    provisionedNodeIds.any { it.trim() == normalized }
  return if (provisioned) {
    PopopxHardwareProvisionEntryState.Configured
  } else {
    PopopxHardwareProvisionEntryState.NotConfigured
  }
}

fun popopxHardwareProvisionDialogConfigured(
  entryState: PopopxHardwareProvisionEntryState,
  succeeded: Boolean,
): Boolean = succeeded || entryState == PopopxHardwareProvisionEntryState.Configured

fun popopxHardwareProvisionEntryLabel(state: PopopxHardwareProvisionEntryState): StringResource =
  when (state) {
    PopopxHardwareProvisionEntryState.Configured -> MR.strings.popopx_hardware_provision_success
    PopopxHardwareProvisionEntryState.NotConfigured -> MR.strings.popopx_hardware_provision_entry
  }
