package chat.popopx.meshtastic

import java.util.concurrent.locks.ReentrantLock

object MeshtasticPermissionPolicy {
  const val BLUETOOTH_SCAN = "android.permission.BLUETOOTH_SCAN"
  const val BLUETOOTH_CONNECT = "android.permission.BLUETOOTH_CONNECT"
  const val ACCESS_FINE_LOCATION = "android.permission.ACCESS_FINE_LOCATION"

  fun scanPermissions(apiLevel: Int): List<String> =
    if (apiLevel >= 31) listOf(BLUETOOTH_SCAN, BLUETOOTH_CONNECT) else listOf(ACCESS_FINE_LOCATION)

  fun connectPermissions(apiLevel: Int): List<String> =
    if (apiLevel >= 31) listOf(BLUETOOTH_CONNECT) else emptyList()

  fun runtimeGrantRequests(apiLevel: Int): List<String> =
    if (apiLevel >= 31) listOf(BLUETOOTH_SCAN, BLUETOOTH_CONNECT)
    else listOf(ACCESS_FINE_LOCATION)

  fun needsLocationServicesForScan(apiLevel: Int): Boolean = apiLevel >= 26

  fun permissionDeniedHint(): String = "需要蓝牙与附近设备/位置权限才能扫描 Meshtastic 电台"
}

enum class MeshtasticBleOwner {
  CABIN_BLE,
  MESHTASTIC_SCAN,
  MESHTASTIC_GATT,
}

class MeshtasticBleCoexistence {
  private val lock = ReentrantLock()
  private var holder: MeshtasticBleOwner? = null
  private var cabinBusy = false

  fun setCabinBleBusy(busy: Boolean) {
    lock.lock()
    try {
      cabinBusy = busy
    } finally {
      lock.unlock()
    }
  }

  fun isCabinBleBusy(): Boolean {
    lock.lock()
    try {
      return cabinBusy
    } finally {
      lock.unlock()
    }
  }

  fun tryAcquire(owner: MeshtasticBleOwner): Boolean {
    lock.lock()
    try {
      if (owner == MeshtasticBleOwner.CABIN_BLE) {
        if (holder != null && holder != MeshtasticBleOwner.CABIN_BLE) return false
        holder = MeshtasticBleOwner.CABIN_BLE
        cabinBusy = true
        return true
      }
      if (cabinBusy) return false
      if (holder == owner) return true
      if (holder != null) return false
      holder = owner
      return true
    } finally {
      lock.unlock()
    }
  }

  fun release(owner: MeshtasticBleOwner) {
    lock.lock()
    try {
      if (holder == owner) {
        holder = null
        if (owner == MeshtasticBleOwner.CABIN_BLE) cabinBusy = false
      }
    } finally {
      lock.unlock()
    }
  }

  fun currentOwner(): MeshtasticBleOwner? {
    lock.lock()
    try {
      return holder
    } finally {
      lock.unlock()
    }
  }

  fun resetForTest() {
    lock.lock()
    try {
      holder = null
      cabinBusy = false
    } finally {
      lock.unlock()
    }
  }

  companion object {
    val shared = MeshtasticBleCoexistence()
  }
}
