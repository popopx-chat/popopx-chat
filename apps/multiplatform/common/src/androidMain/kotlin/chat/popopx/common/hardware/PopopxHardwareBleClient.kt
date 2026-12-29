package chat.popopx.common.hardware

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import chat.popopx.meshtastic.hardware.PopopxHardwareBleFraming
import chat.popopx.meshtastic.hardware.PopopxHardwareMeshLimits
import chat.popopx.meshtastic.hardware.PopopxHardwareMeshPacket
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull


/**
 * Android GATT client for the ESP32 dual-mode relay firmware:
 *
 * ```
 * Service D3A6F5A1-2C4E-4B9A-8F7D-1E2C3B4A5960
 *   D3A6F5A1…  One duplex characteristic (Write, Write Without Response, Notify)
 * ```
 *
 * Every write is one complete raw mesh frame (fragments are explicit mesh packets); the device
 * rejects READ and notifies raw frames only. All calls are expected behind the radio permission
 * gate; stack permission failures surface as [PopopxHardwareBleException].
 */
@SuppressLint("MissingPermission")
class PopopxHardwareBleClient(private val context: Context) {
  companion object {
    val SERVICE_UUID: UUID = UUID.fromString(PopopxHardwareMeshLimits.GATT_SERVICE_UUID)
    val CHARACTERISTIC_UUID: UUID = UUID.fromString(PopopxHardwareMeshLimits.GATT_CHARACTERISTIC_UUID)
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    const val REQUESTED_MTU = PopopxHardwareMeshLimits.BLE_MAX_ATT_MTU
    private const val LOG_TAG = "POPOPX_HARDWARE"
    private const val HARDWARE_NAME_SETTLE_MS = 300L
    private val HARDWARE_SEEN = Any()
    private val connectionGeneration = AtomicInteger(0)
  }

  private fun adapter() =
    (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

  suspend fun scan(timeoutMs: Long = 8_000): List<PopopxHardwareNearbyPeripheral> = withContext(Dispatchers.IO) {
    val adapter = adapter() ?: throw PopopxHardwareBleException("bluetooth unavailable")
    if (!adapter.isEnabled) throw PopopxHardwareBleException("bluetooth off")
    val scanner = adapter.bluetoothLeScanner ?: throw PopopxHardwareBleException("scanner unavailable")
    val found = LinkedHashMap<String, PopopxHardwareNearbyPeripheral>()
    val lock = Any()
    val failure = CompletableDeferred<Int>()
    val hardwareSeen = CompletableDeferred<Unit>()
    val callback = object : ScanCallback() {
      override fun onScanResult(callbackType: Int, result: ScanResult) = accept(result)
      override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach(::accept)
      override fun onScanFailed(errorCode: Int) {
        failure.complete(errorCode)
      }

      private fun accept(result: ScanResult) {
        val device = result.device ?: return
        val name = try {
          result.scanRecord?.deviceName ?: device.name
        } catch (_: SecurityException) {
          null
        }
        val serviceUuids = try {
          result.scanRecord?.serviceUuids?.mapNotNull { parcel -> parcel?.uuid?.toString() }.orEmpty()
        } catch (_: SecurityException) {
          emptyList()
        }
        var matchedHardwareName = false
        synchronized(lock) {
          val previous = found[device.address]
          val mergedName = name ?: previous?.name
          found[device.address] = PopopxHardwareNearbyPeripheral(
            address = device.address,
            name = mergedName,
            rssi = if (previous == null || result.rssi >= previous.rssi) result.rssi else previous.rssi,
            serviceUuids = serviceUuids.ifEmpty { previous?.serviceUuids.orEmpty() },
            nodeId = previous?.nodeId,
          )
          matchedHardwareName = isPopopxHardwareName(mergedName)
        }
        if (matchedHardwareName) hardwareSeen.complete(Unit)
      }
    }
    val settings = ScanSettings.Builder()
      .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
      .build()
    val filters = listOf(
      ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build(),
      ScanFilter.Builder().setDeviceName(PopopxHardwareMeshLimits.GAP_NAME).build(),
      ScanFilter.Builder().setDeviceName(PopopxHardwareMeshLimits.ADVERTISED_NAME).build(),
    )
    val startedAtMs = SystemClock.elapsedRealtime()
    try {
      scanner.startScan(filters, settings, callback)
    } catch (_: SecurityException) {
      throw PopopxHardwareBleException("scan permission denied")
    }
    try {
      val outcome = withTimeoutOrNull(timeoutMs) {
        select<Any> {
          failure.onAwait { it }
          hardwareSeen.onAwait { HARDWARE_SEEN }
        }
      }
      when (outcome) {
        null -> Unit
        HARDWARE_SEEN -> {
          val lateFailure = withTimeoutOrNull(HARDWARE_NAME_SETTLE_MS) { failure.await() }
          if (lateFailure != null) throw PopopxHardwareBleException("scan failed ($lateFailure)")
        }
        is Int -> throw PopopxHardwareBleException("scan failed ($outcome)")
        else -> Unit
      }
    } finally {
      try {
        scanner.stopScan(callback)
      } catch (_: SecurityException) {
      }
    }
    val result = synchronized(lock) { found.values.sortedByDescending { it.rssi } }
    val filteredPeers = result.count { !isHardwarePeer(it) }
    Log.i(
      LOG_TAG,
      "hardware_ble_scan_done scan_elapsed_ms=${(SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(0L)} " +
        "filtered_peers=$filteredPeers candidates=${result.size}",
    )
    result
  }

  private fun isHardwarePeer(peripheral: PopopxHardwareNearbyPeripheral): Boolean {
    if (isPopopxHardwareName(peripheral.name)) return true
    val service = SERVICE_UUID.toString()
    return peripheral.serviceUuids.any { it.trim().equals(service, ignoreCase = true) }
  }

  suspend fun connect(address: String): PopopxHardwareBleLink = withContext(Dispatchers.IO) {
    val adapter = adapter() ?: throw PopopxHardwareBleException("bluetooth unavailable")
    if (!adapter.isEnabled) throw PopopxHardwareBleException("bluetooth off")
    val device = try {
      adapter.getRemoteDevice(address)
    } catch (_: IllegalArgumentException) {
      throw PopopxHardwareBleException("invalid address")
    }
    val generation = connectionGeneration.incrementAndGet()
    val bridge = PopopxHardwareGattBridge(generation)
    val gatt = try {
      device.connectGatt(context, false, bridge, BluetoothDevice.TRANSPORT_LE)
    } catch (_: SecurityException) {
      throw PopopxHardwareBleException("connect permission denied")
    } ?: throw PopopxHardwareBleException("connect failed")
    try {
      val status = withTimeoutOrNull(12_000) { bridge.connected.await() }
        ?: throw PopopxHardwareBleException("connect timed out")
      if (status != BluetoothGatt.GATT_SUCCESS) throw PopopxHardwareBleException("connect refused ($status)")
      if (!gatt.discoverServices()) throw PopopxHardwareBleException("service discovery refused")
      val servicesOk = withTimeoutOrNull(12_000) { bridge.servicesDiscovered.await() }
        ?: throw PopopxHardwareBleException("service discovery timed out")
      if (!servicesOk) throw PopopxHardwareBleException("service discovery failed")
      if (gatt.requestMtu(REQUESTED_MTU)) {
        withTimeoutOrNull(3_000) { bridge.mtuChanged.await() }
      }
      val service = gatt.getService(SERVICE_UUID)
        ?: throw PopopxHardwareBleException("relay service missing")
      val characteristic = service.getCharacteristic(CHARACTERISTIC_UUID)
        ?: throw PopopxHardwareBleException("relay characteristic missing")
      if (!gatt.setCharacteristicNotification(characteristic, true)) {
        throw PopopxHardwareBleException("notification subscription refused")
      }
      val cccd = characteristic.getDescriptor(CCCD_UUID)
        ?: throw PopopxHardwareBleException("relay CCCD missing")
      if (!writeDescriptorValue(gatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)) {
        throw PopopxHardwareBleException("notification subscription refused")
      }
      val cccdStatus = withTimeoutOrNull(5_000) { bridge.cccdWritten.await() }
        ?: throw PopopxHardwareBleException("notification subscription timed out")
      if (cccdStatus != BluetoothGatt.GATT_SUCCESS) {
        throw PopopxHardwareBleException("notification subscription failed ($cccdStatus)")
      }
      PopopxHardwareBleConnection(gatt, bridge, characteristic)
    } catch (t: Throwable) {
      bridge.retire()
      try {
        gatt.disconnect()
      } catch (_: SecurityException) {
      }
      gatt.close()
      throw t
    }
  }

  private fun writeDescriptorValue(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, value: ByteArray): Boolean =
    if (Build.VERSION.SDK_INT >= 33) {
      gatt.writeDescriptor(descriptor, value) == android.bluetooth.BluetoothStatusCodes.SUCCESS
    } else {
      @Suppress("DEPRECATION")
      descriptor.value = value
      @Suppress("DEPRECATION")
      gatt.writeDescriptor(descriptor)
    }
}

internal class PopopxHardwareGattBridge(val generation: Int) : BluetoothGattCallback() {
  val connected = CompletableDeferred<Int>()
  val servicesDiscovered = CompletableDeferred<Boolean>()
  val mtuChanged = CompletableDeferred<Int>()
  val cccdWritten = CompletableDeferred<Int>()
  val writes = Channel<Int>(Channel.UNLIMITED)
  val disconnected = CompletableDeferred<Int>()
  val frames = Channel<ByteArray>(Channel.UNLIMITED)

  @Volatile
  var latestMtu: Int? = null
    private set

  @Volatile
  private var retired = false

  fun retire() {
    retired = true
  }

  private fun live(): Boolean = !retired

  override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
    if (!live()) return
    if (newState == android.bluetooth.BluetoothProfile.STATE_CONNECTED) {
      connected.complete(status)
    } else {
      retire()
      disconnected.complete(status)
      frames.close()
    }
  }

  override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
    if (!live()) return
    servicesDiscovered.complete(status == BluetoothGatt.GATT_SUCCESS)
  }

  override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
    if (!live()) return
    latestMtu = mtu
    mtuChanged.complete(mtu)
  }

  override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
    if (!live()) return
    writes.trySend(status)
  }

  override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
    if (!live()) return
    cccdWritten.complete(status)
  }

  override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
    if (!live()) return
    @Suppress("DEPRECATION")
    val value = characteristic.value ?: return
    frames.trySend(value.copyOf())
  }

  override fun onCharacteristicChanged(
    gatt: BluetoothGatt,
    characteristic: BluetoothGattCharacteristic,
    value: ByteArray,
  ) {
    if (!live()) return
    frames.trySend(value.copyOf())
  }
}

@SuppressLint("MissingPermission")
class PopopxHardwareBleConnection internal constructor(
  private val gatt: BluetoothGatt,
  private val bridge: PopopxHardwareGattBridge,
  private val characteristic: BluetoothGattCharacteristic,
) : PopopxHardwareBleLink {
  override val address: String get() = gatt.device.address
  override val negotiatedMtu: Int? get() = bridge.latestMtu
  override val frames: Flow<ByteArray> = bridge.frames.receiveAsFlow()

  private val writeQueue = Mutex()
  private var unusable: String? = null
  private var closed = false

  override suspend fun writePacket(packet: PopopxHardwareMeshPacket) {
    val mtu = bridge.latestMtu ?: 23
    val encoded = PopopxHardwareBleFraming.framesForWrite(packet, mtu)
      ?: throw PopopxHardwareBleException("packet of ${packet.payload.size} payload bytes cannot be framed at MTU $mtu")
    for (frame in encoded) writeValue(frame)
  }

  private suspend fun writeValue(value: ByteArray) {
    writeQueue.withLock {
      if (closed) throw PopopxHardwareBleException("link closed")
      unusable?.let { throw PopopxHardwareBleException("link unusable: $it") }
      val immediate = if (Build.VERSION.SDK_INT >= 33) {
        gatt.writeCharacteristic(characteristic, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
      } else {
        @Suppress("DEPRECATION")
        characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        @Suppress("DEPRECATION")
        characteristic.value = value
        @Suppress("DEPRECATION")
        if (gatt.writeCharacteristic(characteristic)) 0 else -1
      }
      if (immediate != 0) throw PopopxHardwareBleException("write refused ($immediate)")
      val status = withTimeoutOrNull(5_000) { bridge.writes.receive() }
      if (status == null) {
        unusable = "write timed out"
        throw PopopxHardwareBleException("write timed out")
      }
      if (status != BluetoothGatt.GATT_SUCCESS) {
        throw PopopxHardwareBleException("write failed ($status)")
      }
    }
  }

  override fun close() {
    if (closed) return
    closed = true
    bridge.retire()
    try {
      gatt.disconnect()
    } catch (_: SecurityException) {
    }
    gatt.close()
    bridge.frames.close()
    bridge.connected.cancel()
    bridge.servicesDiscovered.cancel()
    bridge.mtuChanged.cancel()
    bridge.cccdWritten.cancel()
    bridge.disconnected.cancel()
  }
}
