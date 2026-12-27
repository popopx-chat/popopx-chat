package chat.popopx.common.meshtastic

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
import chat.popopx.common.mesh.PopopxRadioReadiness
import chat.popopx.meshtastic.MeshtasticPermissionPolicy
import kotlinx.coroutines.CompletableDeferred

private class PopopxMeshtasticRadioGateAndroid(private val context: Context) : PopopxMeshtasticRadioGate {
  private var launchPermissions: ((Array<String>) -> Unit)? = null
  private var pending: CompletableDeferred<Boolean>? = null

  fun attach(launcher: (Array<String>) -> Unit) {
    launchPermissions = launcher
  }

  fun onResult(results: Map<String, Boolean>) {
    pending?.complete(results.values.all { it })
    pending = null
  }

  private fun missingPermissions(): List<String> =
    MeshtasticPermissionPolicy.scanPermissions(Build.VERSION.SDK_INT).filter {
      ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
    }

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
    val answer = pending ?: CompletableDeferred<Boolean>().also { pending = it }
    if (answer.isActive) launch(missing.toTypedArray())
    return answer.await()
  }

  private fun locationServicesOn(): Boolean {
    if (!MeshtasticPermissionPolicy.needsLocationServicesForScan(Build.VERSION.SDK_INT)) return true
    val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return true
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      manager.isLocationEnabled
    } else {
      manager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
        manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }
  }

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
actual fun rememberPopopxMeshtasticRadioGate(): PopopxMeshtasticRadioGate {
  val context = LocalContext.current
  val gate = remember(context) { PopopxMeshtasticRadioGateAndroid(context) }
  val launcher =
    rememberLauncherForActivityResult(contract = ActivityResultContracts.RequestMultiplePermissions()) { results ->
      gate.onResult(results)
    }
  remember(gate, launcher) { gate.attach { permissions -> launcher.launch(permissions) } }
  return gate
}
