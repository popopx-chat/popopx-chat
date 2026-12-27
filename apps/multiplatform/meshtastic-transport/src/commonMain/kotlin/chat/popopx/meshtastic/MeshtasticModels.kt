package chat.popopx.meshtastic

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object MeshtasticUuids {
  const val SERVICE = "6ba1b218-15a8-461f-9fa8-5dcae273eafd"
  const val TO_RADIO = "f75c76d2-129e-4dad-a1dd-7866124401e7"
  const val FROM_RADIO = "2c55e69e-4993-11ed-b878-0242ac120002"
  const val FROM_NUM = "ed9da18c-a800-4f66-a670-aa7547e34453"
  const val CCCD = "00002902-0000-1000-8000-00805f9b34fb"
}

object MeshtasticLimits {
  const val MAX_TEXT_UTF8_BYTES = 180
  const val MAX_LORA_SINGLE_PACKET_BYTES = 233
  const val SCAN_TIMEOUT_MS = 10_000L
  const val BRIDGE_UPLINK_PER_MINUTE = 10
  const val BRIDGE_BATTERY_PAUSE_PERCENT = 20
  const val BRIDGE_ACK_MIN_DELAY_MS = 200L
  const val BRIDGE_ACK_MAX_DELAY_MS = 1_500L
  const val ONLINE_STABILITY_MS = 3_000L
}

enum class MeshtasticPortNum(val value: Int) {
  TEXT_MESSAGE_APP(1),
  NODEINFO_APP(4),
  ROUTING_APP(5),
  TELEMETRY_APP(67),
  UNKNOWN(-1);

  companion object {
    fun fromValue(value: Int): MeshtasticPortNum = values().firstOrNull { it.value == value } ?: UNKNOWN
  }
}

enum class MeshtasticRadioState {
  UNSUPPORTED,
  BLUETOOTH_OFF,
  PERMISSION_DENIED,
  IDLE,
  SCANNING,
  CONNECTING,
  CONNECTED,
  RECONNECTING,
  ERROR,
}

data class MeshtasticRadioStatus(
  val state: MeshtasticRadioState = MeshtasticRadioState.IDLE,
  val deviceAddress: String? = null,
  val deviceName: String? = null,
  val myNodeId: Long = 0L,
  val batteryPercent: Int? = null,
  val snrDb: Float? = null,
  val firmwareVersion: String? = null,
  val configComplete: Boolean = false,
  val error: String? = null,
)

data class MeshtasticNearbyNode(
  val nodeId: Long,
  val deviceAddress: String? = null,
  val longName: String = "",
  val shortName: String = "",
  val alias: String = "",
  val publicKeyHex: String? = null,
  val rssi: Int? = null,
  val snrDb: Float? = null,
  val lastHeardEpochSeconds: Long? = null,
  val batteryPercent: Int? = null,
  val hwModel: Int? = null,
) {
  val displayName: String
    get() = alias.ifBlank { longName }.ifBlank { shortName }.ifBlank { deviceAddress ?: "Meshtastic ${nodeId.toString(16)}" }
}

data class MeshtasticScanState(
  val scanning: Boolean = false,
  val completed: Boolean = false,
  val timedOut: Boolean = false,
  val permissionDenied: Boolean = false,
  val bluetoothOff: Boolean = false,
  val error: String? = null,
  val nodes: List<MeshtasticNearbyNode> = emptyList(),
)

data class MeshtasticIncomingPacket(
  val fromNodeId: Long,
  val toNodeId: Long,
  val packetId: Long,
  val channel: Int,
  val portnum: MeshtasticPortNum,
  val payload: ByteArray,
  val rxSnrDb: Float?,
  val rxTimeEpochSeconds: Long?,
  val hopLimit: Int?,
)

interface MeshtasticRadioListener {
  fun onPacket(packet: MeshtasticIncomingPacket) {}
  fun onAck(packetId: Long) {}
  fun onNak(packetId: Long, errorCode: Int) {}
  fun onNodeUpdated(node: MeshtasticNearbyNode) {}
  fun onStatusChanged(status: MeshtasticRadioStatus) {}
}

interface MeshtasticRadio {
  val status: StateFlow<MeshtasticRadioStatus>
  val nodes: StateFlow<List<MeshtasticNearbyNode>>
  val scanState: StateFlow<MeshtasticScanState>

  fun scan(timeoutMs: Long = MeshtasticLimits.SCAN_TIMEOUT_MS)
  fun stopScan()
  fun connect(deviceAddress: String)
  fun disconnect()
  fun sendRawDataPacket(
    targetNodeId: Long,
    payload: ByteArray,
    wantAck: Boolean = true,
    channel: Int = 0,
    hopLimit: Int = 3,
  ): Long?
  fun sendText(targetNodeId: Long, text: String, wantAck: Boolean = true): Long? {
    val bytes = text.encodeToByteArray()
    if (bytes.isEmpty() || bytes.size > MeshtasticLimits.MAX_TEXT_UTF8_BYTES) return null
    return sendRawDataPacket(targetNodeId, bytes, wantAck)
  }
  fun setListener(listener: MeshtasticRadioListener?)
  fun close()
}

class MeshtasticNoopRadio : MeshtasticRadio {
  private val _status = MutableStateFlow(MeshtasticRadioStatus(state = MeshtasticRadioState.UNSUPPORTED))
  private val _nodes = MutableStateFlow<List<MeshtasticNearbyNode>>(emptyList())
  private val _scanState = MutableStateFlow(MeshtasticScanState())

  override val status: StateFlow<MeshtasticRadioStatus> = _status.asStateFlow()
  override val nodes: StateFlow<List<MeshtasticNearbyNode>> = _nodes.asStateFlow()
  override val scanState: StateFlow<MeshtasticScanState> = _scanState.asStateFlow()

  override fun scan(timeoutMs: Long) {
    _scanState.value = MeshtasticScanState(scanning = false, completed = true, timedOut = true, error = "unsupported")
  }

  override fun stopScan() {}
  override fun connect(deviceAddress: String) {}
  override fun disconnect() {}
  override fun sendRawDataPacket(
    targetNodeId: Long,
    payload: ByteArray,
    wantAck: Boolean,
    channel: Int,
    hopLimit: Int,
  ): Long? = null
  override fun setListener(listener: MeshtasticRadioListener?) {}
  override fun close() {}
}

expect fun platformMeshtasticRadio(): MeshtasticRadio
