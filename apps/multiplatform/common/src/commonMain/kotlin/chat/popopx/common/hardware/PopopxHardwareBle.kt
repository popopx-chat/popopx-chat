package chat.popopx.common.hardware

import androidx.compose.runtime.Composable
import chat.popopx.meshtastic.hardware.PopopxHardwareMeshLimits
import chat.popopx.meshtastic.hardware.PopopxHardwareMeshPacket
import kotlinx.coroutines.flow.Flow

class PopopxHardwareBleException(message: String) : Exception(message)

/** One ESP32 relay advertisement as the scan surfaced it. */
class PopopxHardwareNearbyPeripheral(
  val address: String,
  val name: String?,
  val rssi: Int,
  val serviceUuids: List<String> = emptyList(),
  val nodeId: String? = null,
)

internal fun isPopopxHardwareName(name: String?): Boolean {
  val trimmed = name?.trim().orEmpty()
  return trimmed.equals(PopopxHardwareMeshLimits.GAP_NAME, ignoreCase = true) ||
    trimmed.equals(PopopxHardwareMeshLimits.ADVERTISED_NAME, ignoreCase = true)
}

/**
 * One open GATT link to an ESP32 relay node (service D3A6F5A1…, duplex characteristic B7C1D4E2…).
 * One write carries one complete raw mesh frame; notifications deliver complete raw frames.
 */
interface PopopxHardwareBleLink {
  val address: String

  /** Latest negotiated ATT MTU, or null when the stack never reported one. */
  val negotiatedMtu: Int?

  /** Complete raw mesh frames pushed by the node; completes when the link drops. */
  val frames: Flow<ByteArray>

  /** Splits [packet] into fragments that fit the current MTU and writes each as one GATT value. */
  suspend fun writePacket(packet: PopopxHardwareMeshPacket)

  fun close()
}

interface PopopxHardwareBleHost {
  suspend fun scan(timeoutMs: Long = 8_000): List<PopopxHardwareNearbyPeripheral>
  suspend fun connect(address: String): PopopxHardwareBleLink
}

@Composable
expect fun rememberPopopxHardwareBle(): PopopxHardwareBleHost?
