package chat.popopx.common.embedded

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

/** The Android radio behind [PopopxPecsBleHost]: one client bound to the application context. */
@Composable
actual fun rememberPopopxPecsBle(): PopopxPecsBleHost? {
  val context = LocalContext.current.applicationContext
  return remember(context) {
    object : PopopxPecsBleHost {
      private val client = PopopxPecsBleClient(context)

      override suspend fun scan(timeoutMs: Long): List<PopopxPecsNearbyPeripheral> = client.scan(timeoutMs)

      override suspend fun connect(address: String): PopopxPecsBleLink = client.connect(address)
    }
  }
}
