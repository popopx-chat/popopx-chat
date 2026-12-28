package chat.popopx.common.hardware

import androidx.compose.runtime.Composable

/** Desktop builds have no BLE radio; hardware pairing stays hidden. */
@Composable
actual fun rememberPopopxHardwareBle(): PopopxHardwareBleHost? = null
