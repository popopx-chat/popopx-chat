package chat.popopx.common.localai

import android.app.ActivityManager
import android.content.Context
import chat.popopx.common.platform.AppContextProvider

actual fun popopxMemorySnapshot(): PopopxMemorySnapshot {
  val context = AppContextProvider.getApplicationContext() ?: return PopopxMemorySnapshot.unknown
  val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    ?: return PopopxMemorySnapshot.unknown
  val info = ActivityManager.MemoryInfo()
  activityManager.getMemoryInfo(info)
  return PopopxMemorySnapshot(
    totalRamBytes = info.totalMem,
    availableRamBytes = info.availMem,
    isLowRamDevice = activityManager.isLowRamDevice,
  )
}
