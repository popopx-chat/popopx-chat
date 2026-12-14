package chat.popopx.common.tips

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import chat.popopx.common.platform.androidAppContext

/**
 * Android's three facts: Wi-Fi means a Wi-Fi transport with working internet (captive portals and dead
 * networks do not count), charging includes BATTERY_STATUS_FULL, and the battery percentage comes from the
 * sticky ACTION_BATTERY_CHANGED broadcast — no permission needed for any of it.
 */
actual fun popopxComputeTipDeviceStatus(): PopopxComputeTipDeviceStatus {
  val context = androidAppContext
  val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
  val capabilities = connectivity?.activeNetwork?.let { connectivity.getNetworkCapabilities(it) }
  val onWifi = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
  val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
  val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
  val charging =
    status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
  val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
  val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
  val percent = if (level >= 0 && scale > 0) level * 100 / scale else null
  return PopopxComputeTipDeviceStatus(onWifi, charging, percent)
}
