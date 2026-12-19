package chat.popopx.common.mesh

import androidx.compose.runtime.Composable

/** Desktop has no mesh radio; the switch's pre-flight is trivially satisfied and the pages do nothing. */
private object PopopxMeshRadioGateDesktop : PopopxMeshRadioGate {
  override suspend fun ensureReady(): PopopxRadioReadiness = PopopxRadioReadiness.READY

  override fun openLocationServices() {}

  override fun openBluetoothSwitch() {}
}

@Composable
actual fun rememberPopopxMeshRadioGate(): PopopxMeshRadioGate = PopopxMeshRadioGateDesktop
