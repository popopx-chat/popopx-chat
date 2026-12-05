package chat.popopx.common.mesh

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred

/**
 * The runtime half of [PopopxMeshRadioGate]: the `RequestMultiplePermissions` dialog, the Location-services
 * switch (only relevant at or below API 30, where a BLE scan requires it), and the adapter state.
 */
private class PopopxMeshRadioGateAndroid(private val context: Context) : PopopxMeshRadioGate {
  private var launchPermissions: ((Array<String>) -> Unit)? = null
  private var pending: CompletableDeferred<Boolean>? = null

  fun attach(launcher: (Array<String>) -> Unit) {
    launchPermissions = launcher
  }

  fun onResult(results: Map<String, Boolean>) {
    pending?.complete(results.values.all { it })
    pending = null
  }

  private fun requiredPermissions(): List<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
      // Below S the scan is gated on location instead; BLUETOOTH/BLUETOOTH_ADMIN are install-time grants.
      listOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

  private fun missingPermissions(): List<String> =
    requiredPermissions().filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }

  override suspend fun ensureReady(): PopopxRadioReadiness {
    if (missingPermissions().isNotEmpty()) {
      val granted = awaitPermissions()
      if (!granted) return PopopxRadioReadiness.PERMISSIONS_MISSING
    }
    if (!locationServicesOn()) return PopopxRadioReadiness.LOCATION_SERVICES_OFF
    if (!bluetoothOn()) return PopopxRadioReadiness.BLUETOOTH_OFF
    return PopopxRadioReadiness.READY
  }

  private suspend fun awaitPermissions(): Boolean {
    val missing = missingPermissions()
    if (missing.isEmpty()) return true
    val launch = launchPermissions ?: return false
    // A second call while the dialog is up waits on the same answer instead of stacking dialogs.
    val answer = pending ?: CompletableDeferred<Boolean>().also { pending = it }
    if (answer.isActive) launch(missing.toTypedArray())
    return answer.await()
  }

  /**
   * Location-scan coupling stops at API 31: from S on, `BLUETOOTH_SCAN` replaced the location requirement,
   * so the check runs only where the platform still has it.
   */
  private fun locationServicesOn(): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return true
    val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return true
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      manager.isLocationEnabled
    } else {
      manager.isProviderEnabled(LocationManager.GPS_PROVIDER) || manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }
  }

  /** `isEnabled` needs `BLUETOOTH_CONNECT` from S on; that grant was just requested, and a throw means off. */
  private fun bluetoothOn(): Boolean {
    val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return false
    val adapter = manager.adapter ?: return false
    return try {
      adapter.isEnabled
    } catch (_: SecurityException) {
      false
    }
  }

  override fun openLocationServices() {
    context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
  }

  override fun openBluetoothSwitch() {
    context.startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
  }
}

@Composable
actual fun rememberPopopxMeshRadioGate(): PopopxMeshRadioGate {
  val context = LocalContext.current
  val gate = remember(context) { PopopxMeshRadioGateAndroid(context) }
  val launcher =
    rememberLauncherForActivityResult(contract = ActivityResultContracts.RequestMultiplePermissions()) { results ->
      gate.onResult(results)
    }
  remember(gate, launcher) { gate.attach { permissions -> launcher.launch(permissions) } }
  return gate
}
