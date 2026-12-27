package chat.popopx.common.meshtastic

import androidx.compose.runtime.Composable
import chat.popopx.common.mesh.PopopxRadioReadiness

private object PopopxMeshtasticRadioGateDesktop : PopopxMeshtasticRadioGate {
  override suspend fun ensureReady(): PopopxRadioReadiness = PopopxRadioReadiness.READY
  override fun openLocationServices() {}
  override fun openBluetoothSwitch() {}
}

@Composable
actual fun rememberPopopxMeshtasticRadioGate(): PopopxMeshtasticRadioGate = PopopxMeshtasticRadioGateDesktop
