package chat.popopx.common.meshtastic

import androidx.compose.runtime.Composable
import chat.popopx.common.mesh.PopopxRadioReadiness

/**
 * Pre-flight for scanning/connecting a Meshtastic radio. Android asks for `BLUETOOTH_SCAN` +
 * `BLUETOOTH_CONNECT` on API 31+ and `ACCESS_FINE_LOCATION` on API 30 and below, and checks the
 * Location-services and adapter switches; desktop has no radio and answers [PopopxRadioReadiness.READY].
 */
interface PopopxMeshtasticRadioGate {
  suspend fun ensureReady(): PopopxRadioReadiness
  fun openLocationServices()
  fun openBluetoothSwitch()
}

@Composable
expect fun rememberPopopxMeshtasticRadioGate(): PopopxMeshtasticRadioGate
