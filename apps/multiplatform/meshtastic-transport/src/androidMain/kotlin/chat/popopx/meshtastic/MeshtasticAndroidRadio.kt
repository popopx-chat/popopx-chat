package chat.popopx.meshtastic

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference

object MeshtasticAndroidContext {
  @Volatile
  var appContext: Context? = null

  fun install(context: Context) {
    appContext = context.applicationContext
  }
}

fun installMeshtasticAndroidContext(context: Context) {
  MeshtasticAndroidContext.install(context)
}

class MeshtasticAndroidRadio(context: Context) : MeshtasticRadio {
  private val appContext = context.applicationContext
  private val handler = Handler(Looper.getMainLooper())
  private val random = SecureRandom()
  private val scanner = MeshtasticBleScanner(appContext)

  private val _status = MutableStateFlow(MeshtasticRadioStatus())
  private val _nodes = MutableStateFlow<List<MeshtasticNearbyNode>>(emptyList())
  private val _scanState = MutableStateFlow(MeshtasticScanState())

  override val status: StateFlow<MeshtasticRadioStatus> = _status.asStateFlow()
  override val nodes: StateFlow<List<MeshtasticNearbyNode>> = _nodes.asStateFlow()
  override val scanState: StateFlow<MeshtasticScanState> = _scanState.asStateFlow()

  private val listenerRef = AtomicReference<MeshtasticRadioListener?>(null)
  private var gattClient: MeshtasticGattClient? = null
  private var desiredAddress: String? = null
  private var pendingConnect = false
  private var scanDeadlineMs = 0L
  private var scanOwned = false
  private var scanCallbackActive = false
  private val scannedByAddress = LinkedHashMap<String, MeshtasticNearbyNode>()
  private val nodesById = LinkedHashMap<Long, MeshtasticNearbyNode>()
  private var deviceConfig: MeshtasticDeviceConfig? = null
  private var closed = false

  private val connectRetry: Runnable = Runnable {
    if (!pendingConnect || closed) return@Runnable
    val address = desiredAddress ?: return@Runnable
    if (MeshtasticBleCoexistence.shared.tryAcquire(MeshtasticBleOwner.MESHTASTIC_GATT)) {
      beginGattConnect(address)
    } else {
      updateStatus {
        it.copy(
          state = MeshtasticRadioState.RECONNECTING,
          deviceAddress = address,
          error = "cabin_ble_busy",
        )
      }
      handler.postDelayed(connectRetry, 400L)
    }
  }

  private val scanRetry: Runnable = Runnable {
    if (!_scanState.value.scanning || closed) return@Runnable
    val remaining = scanDeadlineMs - SystemClock.elapsedRealtime()
    if (remaining <= 0L) {
      finishDeferredScan()
      return@Runnable
    }
    if (MeshtasticBleCoexistence.shared.tryAcquire(MeshtasticBleOwner.MESHTASTIC_SCAN)) {
      scanOwned = true
      startScannerNow(remaining)
    } else {
      handler.postDelayed(scanRetry, 200L)
    }
  }

  override fun scan(timeoutMs: Long) {
    if (closed) return
    if (_scanState.value.scanning) return
    scanCallbackActive = false
    scanDeadlineMs = SystemClock.elapsedRealtime() + timeoutMs.coerceAtLeast(1L)
    _scanState.value = MeshtasticScanState(
      scanning = true,
      nodes = currentScanDisplayNodes(),
    )
    updateStatus {
      if (it.state == MeshtasticRadioState.CONNECTED) it else it.copy(state = MeshtasticRadioState.SCANNING, error = null)
    }
    if (MeshtasticBleCoexistence.shared.tryAcquire(MeshtasticBleOwner.MESHTASTIC_SCAN)) {
      scanOwned = true
      startScannerNow(timeoutMs.coerceAtLeast(1L))
    } else {
      handler.postDelayed(scanRetry, 200L)
    }
  }

  private fun startScannerNow(timeoutMs: Long) {
    scanCallbackActive = true
    val listener = object : MeshtasticBleScanner.Listener {
      override fun onDevice(device: MeshtasticBleScanner.Device) {
        scanCallbackActive = true
        val node = scannedByAddress[device.address]?.copy(rssi = device.rssi, alias = device.name.ifBlank { scannedByAddress[device.address]?.alias ?: "" })
          ?: MeshtasticNearbyNode(
            nodeId = 0L,
            deviceAddress = device.address,
            alias = device.name,
            rssi = device.rssi,
          )
        scannedByAddress[device.address] = node
        publishNodes()
        _scanState.value = _scanState.value.copy(scanning = true, nodes = currentScanDisplayNodes())
      }

      override fun onFinished(outcome: MeshtasticBleScanner.Outcome) {
        finishScan(outcome)
      }
    }
    val started = scanner.start(timeoutMs, listener)
    if (!started) {
      // Scanner reports failure through the listener synchronously; make sure ownership is released even if not.
      if (!scanCallbackActive) releaseScanOwnership()
    }
  }

  private fun finishScan(outcome: MeshtasticBleScanner.Outcome) {
    releaseScanOwnership()
    scanCallbackActive = false
    for (device in outcome.devices) {
      val previous = scannedByAddress[device.address]
      scannedByAddress[device.address] = (previous ?: MeshtasticNearbyNode(
        nodeId = 0L,
        deviceAddress = device.address,
        alias = device.name,
        rssi = device.rssi,
      )).copy(rssi = device.rssi, alias = device.name.ifBlank { previous?.alias ?: "" })
    }
    publishNodes()
    val resultNodes = currentScanDisplayNodes()
    _scanState.value = MeshtasticScanState(
      scanning = false,
      completed = true,
      timedOut = outcome.timedOut,
      permissionDenied = outcome.permissionDenied,
      bluetoothOff = outcome.bluetoothOff,
      error = outcome.error,
      nodes = resultNodes,
    )
    updateStatus { status ->
      if (status.state != MeshtasticRadioState.SCANNING) {
        status
      } else when {
        outcome.permissionDenied -> status.copy(state = MeshtasticRadioState.PERMISSION_DENIED, error = "permission_denied")
        outcome.bluetoothOff -> status.copy(state = MeshtasticRadioState.BLUETOOTH_OFF, error = "bluetooth_off")
        else -> status.copy(state = MeshtasticRadioState.IDLE, error = null)
      }
    }
  }

  private fun finishDeferredScan() {
    releaseScanOwnership()
    val resultNodes = currentScanDisplayNodes()
    _scanState.value = MeshtasticScanState(
      scanning = false,
      completed = true,
      timedOut = true,
      error = "cabin_ble_busy",
      nodes = resultNodes,
    )
    updateStatus { status ->
      if (status.state == MeshtasticRadioState.SCANNING) {
        status.copy(state = MeshtasticRadioState.IDLE, error = null)
      } else {
        status
      }
    }
  }

  private fun releaseScanOwnership() {
    if (scanOwned || MeshtasticBleCoexistence.shared.currentOwner() == MeshtasticBleOwner.MESHTASTIC_SCAN) {
      MeshtasticBleCoexistence.shared.release(MeshtasticBleOwner.MESHTASTIC_SCAN)
    }
    scanOwned = false
  }

  override fun stopScan() {
    handler.removeCallbacks(scanRetry)
    if (!_scanState.value.scanning) return
    if (scanCallbackActive) {
      scanner.stop()
    } else {
      finishDeferredScan()
    }
  }

  override fun connect(deviceAddress: String) {
    if (closed) return
    handler.removeCallbacks(connectRetry)
    stopScan()
    desiredAddress = deviceAddress
    pendingConnect = true
    scannedByAddress[deviceAddress]?.let { node ->
      updateStatus {
        it.copy(
          state = MeshtasticRadioState.CONNECTING,
          deviceAddress = deviceAddress,
          deviceName = node.alias.ifBlank { node.displayName },
          error = null,
          configComplete = false,
        )
      }
    } ?: updateStatus {
      it.copy(
        state = MeshtasticRadioState.CONNECTING,
        deviceAddress = deviceAddress,
        error = null,
        configComplete = false,
      )
    }
    if (MeshtasticBleCoexistence.shared.tryAcquire(MeshtasticBleOwner.MESHTASTIC_GATT)) {
      beginGattConnect(deviceAddress)
    } else {
      updateStatus {
        it.copy(
          state = MeshtasticRadioState.RECONNECTING,
          deviceAddress = deviceAddress,
          error = "cabin_ble_busy",
        )
      }
      handler.postDelayed(connectRetry, 400L)
    }
  }

  private fun beginGattConnect(address: String) {
    val existing = gattClient
    if (existing != null) {
      existing.connect(address)
      return
    }
    val client = MeshtasticGattClient(appContext, gattCallbackListener)
    gattClient = client
    client.connect(address)
  }

  private val gattCallbackListener = object : MeshtasticGattClient.Listener {
    override fun onStateChanged(state: MeshtasticGattClient.GattState) {
      handler.post { handleGattState(state) }
    }

    override fun onReady() {
      handler.post {
        val client = gattClient ?: return@post
        updateStatus {
          it.copy(
            state = MeshtasticRadioState.CONNECTED,
            deviceAddress = desiredAddress ?: it.deviceAddress,
            configComplete = false,
            error = null,
          )
        }
        client.requestConfig()
      }
    }

    override fun onFromRadio(bytes: ByteArray) {
      handler.post { handleFromRadioBytes(bytes) }
    }

    override fun onError(message: String) {
      handler.post {
        updateStatus { it.copy(error = message) }
      }
    }
  }

  private fun handleGattState(state: MeshtasticGattClient.GattState) {
    when (state) {
      MeshtasticGattClient.GattState.CONNECTING,
      MeshtasticGattClient.GattState.CONNECTED,
      MeshtasticGattClient.GattState.DISCOVERING -> {
        updateStatus {
          it.copy(
            state = MeshtasticRadioState.CONNECTING,
            deviceAddress = desiredAddress ?: it.deviceAddress,
            error = null,
          )
        }
      }
      MeshtasticGattClient.GattState.READY -> {
        updateStatus {
          it.copy(
            state = MeshtasticRadioState.CONNECTED,
            deviceAddress = desiredAddress ?: it.deviceAddress,
            error = null,
          )
        }
      }
      MeshtasticGattClient.GattState.RECONNECTING -> {
        updateStatus {
          it.copy(
            state = MeshtasticRadioState.RECONNECTING,
            deviceAddress = desiredAddress ?: it.deviceAddress,
            error = "reconnecting",
          )
        }
      }
      MeshtasticGattClient.GattState.BLUETOOTH_OFF -> {
        updateStatus { it.copy(state = MeshtasticRadioState.BLUETOOTH_OFF, error = "bluetooth_off") }
      }
      MeshtasticGattClient.GattState.PERMISSION_DENIED -> {
        pendingConnect = false
        releaseGattOwnershipIfDone()
        updateStatus { it.copy(state = MeshtasticRadioState.PERMISSION_DENIED, error = "permission_denied") }
      }
      MeshtasticGattClient.GattState.DISCONNECTED -> {
        releaseGattOwnershipIfDone()
        pendingConnect = false
        updateStatus {
          it.copy(
            state = MeshtasticRadioState.IDLE,
            deviceAddress = null,
            deviceName = null,
            myNodeId = 0L,
            batteryPercent = null,
            snrDb = null,
            firmwareVersion = null,
            configComplete = false,
            error = null,
          )
        }
      }
      MeshtasticGattClient.GattState.ERROR -> {
        updateStatus { it.copy(state = MeshtasticRadioState.ERROR) }
      }
      MeshtasticGattClient.GattState.IDLE -> Unit
    }
  }

  private fun releaseGattOwnershipIfDone() {
    if (MeshtasticBleCoexistence.shared.currentOwner() == MeshtasticBleOwner.MESHTASTIC_GATT) {
      MeshtasticBleCoexistence.shared.release(MeshtasticBleOwner.MESHTASTIC_GATT)
    }
  }

  override fun disconnect() {
    pendingConnect = false
    handler.removeCallbacks(connectRetry)
    gattClient?.disconnect()
    gattClient = null
    releaseGattOwnershipIfDone()
    desiredAddress = null
    deviceConfig = null
    updateStatus {
      MeshtasticRadioStatus(state = MeshtasticRadioState.IDLE)
    }
  }

  override fun sendRawDataPacket(
    targetNodeId: Long,
    payload: ByteArray,
    wantAck: Boolean,
    channel: Int,
    hopLimit: Int,
  ): Long? {
    val client = gattClient ?: return null
    if (payload.isEmpty() || payload.size > MeshtasticLimits.MAX_LORA_SINGLE_PACKET_BYTES) return null
    val current = _status.value
    if (current.state != MeshtasticRadioState.CONNECTED) return null
    if (targetNodeId <= 0L) return null
    val packetId = nextPacketId()
    val from = current.myNodeId
    val packet = MeshtasticMeshPacket(
      from = from,
      to = targetNodeId,
      channel = channel,
      decoded = MeshtasticData(
        portnum = MeshtasticPortNum.TEXT_MESSAGE_APP.value,
        payload = payload,
        dest = targetNodeId,
        source = from,
      ),
      id = packetId,
      hopLimit = hopLimit,
      wantAck = wantAck,
    )
    val bytes = MeshtasticWireCodec.encodeToRadioPacket(packet)
    if (!client.sendToRadio(bytes)) return null
    return packetId
  }

  private fun nextPacketId(): Long {
    while (true) {
      val id = random.nextInt().toLong() and 0xFFFFFFFFL
      if (id != 0L) return id
    }
  }

  private fun handleFromRadioBytes(bytes: ByteArray) {
    val fromRadio = MeshtasticWireCodec.decodeFromRadio(bytes) ?: return
    fromRadio.myInfo?.let { info ->
      if (info.myNodeNum != 0L) {
        updateStatus { it.copy(myNodeId = info.myNodeNum) }
        nodesById[info.myNodeNum]?.let { node ->
          updateStatus { status ->
            status.copy(
              batteryPercent = node.batteryPercent ?: status.batteryPercent,
              snrDb = node.snrDb ?: status.snrDb,
            )
          }
        }
      }
    }
    fromRadio.nodeInfo?.let { nodeInfo ->
      val node = mergeNodeInfo(nodeInfo, sourceNodeId = nodeInfo.num, address = null)
      val current = _status.value
      if (node.nodeId != 0L && node.nodeId == current.myNodeId) {
        updateStatus { status ->
          status.copy(
            batteryPercent = node.batteryPercent ?: status.batteryPercent,
            snrDb = node.snrDb ?: status.snrDb,
          )
        }
      }
      listenerRef.get()?.onNodeUpdated(node)
    }
    fromRadio.config?.let { deviceConfig = it }
    fromRadio.configCompleteId?.let {
      updateStatus { it.copy(configComplete = true) }
    }
    fromRadio.metadata?.let { meta ->
      updateStatus {
        it.copy(
          firmwareVersion = meta.firmwareVersion.ifBlank { it.firmwareVersion },
        )
      }
    }
    fromRadio.packet?.let { handleIncomingPacket(it) }
  }

  private fun handleIncomingPacket(packet: MeshtasticMeshPacket) {
    val snr = packet.rxSnr
    if (snr != null) {
      updateStatus { it.copy(snrDb = snr) }
    }
    val data = packet.decoded ?: return
    val port = MeshtasticPortNum.fromValue(data.portnum)
    val from = if (packet.from != 0L) packet.from else data.source
    val to = if (packet.to != 0L) packet.to else data.dest
    when (port) {
      MeshtasticPortNum.ROUTING_APP -> {
        val routing = MeshtasticWireCodec.decodeRouting(data.payload)
        val requestId = if (data.requestId != 0L) data.requestId else packet.id
        if (requestId != 0L) {
          if (routing.errorReason == 0) {
            listenerRef.get()?.onAck(requestId)
          } else {
            listenerRef.get()?.onNak(requestId, routing.errorReason)
          }
        }
      }
      MeshtasticPortNum.NODEINFO_APP -> {
        val nodeInfo = MeshtasticWireCodec.decodeNodeInfo(data.payload)
        val node = mergeNodeInfo(
          nodeInfo.copy(num = if (nodeInfo.num != 0L) nodeInfo.num else from),
          sourceNodeId = from,
          address = null,
        )
        if (from != 0L && from == _status.value.myNodeId) {
          updateStatus { status ->
            status.copy(
              batteryPercent = node.batteryPercent ?: status.batteryPercent,
              snrDb = node.snrDb ?: status.snrDb,
            )
          }
        }
        listenerRef.get()?.onNodeUpdated(node)
      }
      MeshtasticPortNum.TELEMETRY_APP -> {
        val telemetry = MeshtasticWireCodec.decodeTelemetry(data.payload)
        val battery = telemetry.deviceMetrics?.batteryLevel
        if (battery != null && (from == 0L || from == _status.value.myNodeId)) {
          updateStatus { it.copy(batteryPercent = battery) }
        }
        nodesById[from]?.let { node ->
          val updated = node.copy(batteryPercent = battery ?: node.batteryPercent)
          nodesById[from] = updated
          publishNodes()
          listenerRef.get()?.onNodeUpdated(updated)
        }
      }
      MeshtasticPortNum.TEXT_MESSAGE_APP -> {
        listenerRef.get()?.onPacket(
          MeshtasticIncomingPacket(
            fromNodeId = from,
            toNodeId = to,
            packetId = packet.id,
            channel = packet.channel,
            portnum = port,
            payload = data.payload,
            rxSnrDb = packet.rxSnr,
            rxTimeEpochSeconds = packet.rxTime,
            hopLimit = packet.hopLimit,
          ),
        )
      }
      MeshtasticPortNum.UNKNOWN -> Unit
    }
  }

  private fun mergeNodeInfo(
    info: MeshtasticNodeInfo,
    sourceNodeId: Long,
    address: String?,
  ): MeshtasticNearbyNode {
    val id = when {
      info.num != 0L -> info.num
      sourceNodeId != 0L -> sourceNodeId
      else -> 0L
    }
    val previous = if (id != 0L) nodesById[id] else null
    val user = info.user
    val alias = user?.longName?.ifBlank { user.shortName } ?: previous?.alias.orEmpty()
    val node = MeshtasticNearbyNode(
      nodeId = id,
      deviceAddress = address ?: previous?.deviceAddress,
      longName = user?.longName ?: previous?.longName.orEmpty(),
      shortName = user?.shortName ?: previous?.shortName.orEmpty(),
      alias = alias,
      publicKeyHex = user?.publicKey?.let { MeshtasticBytes.bytesToHex(it) } ?: previous?.publicKeyHex,
      rssi = previous?.rssi,
      snrDb = info.snr ?: previous?.snrDb,
      lastHeardEpochSeconds = info.lastHeard?.takeIf { it > 0L } ?: previous?.lastHeardEpochSeconds,
      batteryPercent = info.deviceMetrics?.batteryLevel ?: previous?.batteryPercent,
      hwModel = user?.hwModel ?: previous?.hwModel,
    )
    if (id != 0L) nodesById[id] = node
    publishNodes()
    return node
  }

  private fun publishNodes() {
    val byAddress = LinkedHashMap<String, MeshtasticNearbyNode>()
    val nodesWithoutAddress = ArrayList<MeshtasticNearbyNode>()
    for (node in nodesById.values) {
      val address = node.deviceAddress
      if (address != null) {
        byAddress[address] = node
      } else {
        nodesWithoutAddress.add(node)
      }
    }
    for ((address, placeholder) in scannedByAddress) {
      if (!byAddress.containsKey(address)) byAddress[address] = placeholder
    }
    _nodes.value = byAddress.values.toList() + nodesWithoutAddress
    if (_scanState.value.scanning || _scanState.value.completed) {
      _scanState.value = _scanState.value.copy(nodes = currentScanDisplayNodes())
    }
  }

  private fun currentScanDisplayNodes(): List<MeshtasticNearbyNode> {
    val byAddress = LinkedHashMap<String, MeshtasticNearbyNode>()
    for (node in nodesById.values) {
      node.deviceAddress?.let { byAddress[it] = node }
    }
    for ((address, placeholder) in scannedByAddress) {
      byAddress.putIfAbsent(address, placeholder)
    }
    val result = byAddress.values.toMutableList()
    for (node in nodesById.values) {
      if (node.deviceAddress == null) result.add(node)
    }
    return result
  }

  override fun setListener(listener: MeshtasticRadioListener?) {
    listenerRef.set(listener)
  }

  override fun close() {
    closed = true
    stopScan()
    disconnect()
    gattClient?.close()
    gattClient = null
    handler.removeCallbacksAndMessages(null)
  }

  private fun updateStatus(transform: (MeshtasticRadioStatus) -> MeshtasticRadioStatus) {
    val next = transform(_status.value)
    if (next != _status.value) {
      _status.value = next
      listenerRef.get()?.onStatusChanged(next)
    }
  }
}

@Suppress("unused")
private var sharedAndroidRadio: MeshtasticAndroidRadio? = null
private val sharedRadioLock = Any()

actual fun platformMeshtasticRadio(): MeshtasticRadio {
  val context = MeshtasticAndroidContext.appContext ?: return MeshtasticNoopRadio()
  synchronized(sharedRadioLock) {
    val existing = sharedAndroidRadio
    if (existing != null) return existing
    return MeshtasticAndroidRadio(context).also { sharedAndroidRadio = it }
  }
}
