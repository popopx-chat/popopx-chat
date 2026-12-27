package chat.popopx.meshtastic

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.UUID

class MeshtasticBleScanner(private val context: Context) {
  data class Device(
    val address: String,
    val name: String,
    val rssi: Int,
  )

  data class Outcome(
    val devices: List<Device>,
    val timedOut: Boolean,
    val permissionDenied: Boolean = false,
    val bluetoothOff: Boolean = false,
    val error: String? = null,
  )

  interface Listener {
    fun onDevice(device: Device)
    fun onFinished(outcome: Outcome)
  }

  private val handler = Handler(Looper.getMainLooper())
  private val found = LinkedHashMap<String, Device>()
  private var active = false
  private var currentListener: Listener? = null
  private var bluetoothLeScanner: android.bluetooth.le.BluetoothLeScanner? = null
  private var timeoutRunnable: Runnable? = null

  private val scanCallback = object : ScanCallback() {
    override fun onScanResult(callbackType: Int, result: ScanResult) {
      handler.post { handleResult(result) }
    }

    override fun onBatchScanResults(results: MutableList<ScanResult>) {
      handler.post { results.forEach { handleResult(it) } }
    }

    override fun onScanFailed(errorCode: Int) {
      handler.post {
        finish(timedOut = false, error = "scan_failed_$errorCode")
      }
    }
  }

  fun hasScanPermission(): Boolean {
    val api = Build.VERSION.SDK_INT
    return if (api >= 31) {
      hasPermission(MeshtasticPermissionPolicy.BLUETOOTH_SCAN, api) &&
        hasPermission(MeshtasticPermissionPolicy.BLUETOOTH_CONNECT, api)
    } else {
      hasPermission(MeshtasticPermissionPolicy.ACCESS_FINE_LOCATION, api)
    }
  }

  fun start(timeoutMs: Long, listener: Listener): Boolean {
    stopInternal(notify = false)
    currentListener = listener
    found.clear()
    val api = Build.VERSION.SDK_INT
    if (!hasScanPermission()) {
      finish(timedOut = false, permissionDenied = true, error = "permission_denied")
      return false
    }
    val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    val adapter: BluetoothAdapter? = manager?.adapter
    if (adapter == null) {
      finish(timedOut = false, error = "bluetooth_unsupported")
      return false
    }
    if (!adapter.isEnabled) {
      finish(timedOut = false, bluetoothOff = true, error = "bluetooth_off")
      return false
    }
    val scanner = try {
      adapter.bluetoothLeScanner
    } catch (_: SecurityException) {
      null
    }
    if (scanner == null) {
      finish(timedOut = false, error = "scanner_unavailable")
      return false
    }
    val filter = ScanFilter.Builder()
      .setServiceUuid(ParcelUuid(UUID.fromString(MeshtasticUuids.SERVICE)))
      .build()
    val settings = ScanSettings.Builder()
      .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
      .build()
    return try {
      scanner.startScan(listOf(filter), settings, scanCallback)
      bluetoothLeScanner = scanner
      active = true
      val timeout = Runnable { finish(timedOut = true) }
      timeoutRunnable = timeout
      handler.postDelayed(timeout, timeoutMs.coerceAtLeast(1L))
      true
    } catch (_: SecurityException) {
      finish(timedOut = false, permissionDenied = true, error = "permission_denied")
      false
    } catch (e: Exception) {
      finish(timedOut = false, error = e.message ?: "scan_start_failed")
      false
    }
  }

  fun stop() {
    if (active) finish(timedOut = false)
  }

  private fun handleResult(result: ScanResult) {
    if (!active) return
    val device = result.device ?: return
    val address = try {
      device.address
    } catch (_: SecurityException) {
      return
    } ?: return
    val name = try {
      result.scanRecord?.deviceName ?: device.name
    } catch (_: SecurityException) {
      result.scanRecord?.deviceName
    } ?: ""
    val entry = Device(address, name, result.rssi)
    found[address] = entry
    currentListener?.onDevice(entry)
  }

  private fun finish(
    timedOut: Boolean,
    permissionDenied: Boolean = false,
    bluetoothOff: Boolean = false,
    error: String? = null,
  ) {
    val listener = currentListener ?: return
    stopInternal(notify = true)
    currentListener = null
    listener.onFinished(
      Outcome(
        devices = found.values.toList(),
        timedOut = timedOut,
        permissionDenied = permissionDenied,
        bluetoothOff = bluetoothOff,
        error = error,
      ),
    )
  }

  private fun stopInternal(notify: Boolean) {
    val scanner = bluetoothLeScanner
    if (active || !notify) {
      try {
        if (scanner != null && active) scanner.stopScan(scanCallback)
      } catch (_: Exception) {
      }
    }
    timeoutRunnable?.let { handler.removeCallbacks(it) }
    timeoutRunnable = null
    active = false
    bluetoothLeScanner = null
    if (!notify) currentListener = null
  }

  private fun hasPermission(permission: String, api: Int): Boolean {
    val check = when {
      api >= 31 && permission == MeshtasticPermissionPolicy.BLUETOOTH_SCAN -> "android.permission.BLUETOOTH_SCAN"
      api >= 31 && permission == MeshtasticPermissionPolicy.BLUETOOTH_CONNECT -> "android.permission.BLUETOOTH_CONNECT"
      else -> permission
    }
    return context.checkSelfPermission(check) == PackageManager.PERMISSION_GRANTED
  }
}
