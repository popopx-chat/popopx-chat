package chat.popopx.common.hardware

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

@Composable
actual fun rememberPopopxHardwareBle(): PopopxHardwareBleHost? {
  val context = LocalContext.current.applicationContext
  return remember(context) {
    object : PopopxHardwareBleHost {
      private val client = PopopxHardwareBleClient(context)
      override suspend fun scan(timeoutMs: Long): List<PopopxHardwareNearbyPeripheral> = client.scan(timeoutMs)
      override suspend fun connect(address: String): PopopxHardwareBleLink = client.connect(address)
    }
  }
}
