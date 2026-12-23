package chat.popopx.app.mesh

import chat.popopx.common.memory.*
import chat.popopx.common.mesh.*
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PopopxBackgroundPolicyTest {
  @Test
  fun memoryPolicyReleasesViewCachesOnBackgroundAndAddsAiUnderTrim() {
    val background = popopxMemoryReleases(previousInBackground = false, nextInBackground = true, trimLevel = 0)
    assertTrue(PopopxMemoryRelease.IMAGE_CACHE in background)
    assertTrue(PopopxMemoryRelease.INACTIVE_UI in background)
    assertFalse(PopopxMemoryRelease.HEAVY_AI in background)

    assertTrue(popopxMemoryReleases(true, false, 0).isEmpty())

    val low = popopxMemoryReleases(true, true, POPOPX_TRIM_RUNNING_LOW)
    assertTrue(PopopxMemoryRelease.IMAGE_CACHE in low)
    assertTrue(PopopxMemoryRelease.INACTIVE_UI in low)
    assertTrue(PopopxMemoryRelease.HEAVY_AI in low)
  }

  @Test
  fun backgroundMemoryManagerClearsRegisteredImageAndUiCaches() {
    var imageClears = 0
    var uiClears = 0
    PopopxImageMemoryCacheRegistry.register { imageClears++ }
    PopopxInactiveUiCacheRegistry.register { uiClears++ }
    PopopxBackgroundMemoryManager.onEnterForeground()
    PopopxBackgroundMemoryManager.onEnterBackground()
    assertTrue(PopopxBackgroundMemoryManager.inBackground)
    assertTrue(imageClears >= 1)
    assertTrue(uiClears >= 1)
    val imageBefore = imageClears
    val uiBefore = uiClears
    PopopxBackgroundMemoryManager.onTrimMemory(POPOPX_TRIM_RUNNING_LOW)
    assertTrue(imageClears > imageBefore)
    assertTrue(uiClears > uiBefore)
    PopopxBackgroundMemoryManager.onEnterForeground()
    assertFalse(PopopxBackgroundMemoryManager.inBackground)
  }

  @Test
  fun bleDutyCycleSlowsDownInBackgroundAndWakesForNeighbours() {
    val config = PopopxMeshConfig.default
    val foreground = popopxBleDutyCyclePolicy(config, inBackground = false, screenOff = false, nowMillis = 1_000, highSpeedUntilMillis = 0)
    assertEquals(5_000L, foreground.scanOnMillis)
    assertEquals(10_000L, foreground.scanOffMillis)
    assertEquals(PopopxBleScanMode.LOW_LATENCY, foreground.scanMode)
    assertFalse(foreground.lowPowerAdvertising)
    assertFalse(foreground.highSpeedWake)

    val backgroundScreenOn = popopxBleDutyCyclePolicy(config, inBackground = true, screenOff = false, nowMillis = 1_000, highSpeedUntilMillis = 0)
    assertEquals(POPOPX_BLE_BACKGROUND_SCREEN_ON_ON_MS, backgroundScreenOn.scanOnMillis)
    assertEquals(POPOPX_BLE_BACKGROUND_SCREEN_ON_OFF_MS, backgroundScreenOn.scanOffMillis)
    assertEquals(PopopxBleScanMode.BALANCED, backgroundScreenOn.scanMode)

    val backgroundScreenOff = popopxBleDutyCyclePolicy(config, inBackground = true, screenOff = true, nowMillis = 1_000, highSpeedUntilMillis = 0)
    assertEquals(POPOPX_BLE_BACKGROUND_SCREEN_OFF_ON_MS, backgroundScreenOff.scanOnMillis)
    assertEquals(POPOPX_BLE_BACKGROUND_SCREEN_OFF_OFF_MS, backgroundScreenOff.scanOffMillis)
    assertTrue(backgroundScreenOff.scanOffMillis > backgroundScreenOn.scanOffMillis)
    assertTrue(backgroundScreenOff.scanOnMillis < foreground.scanOnMillis)
    assertEquals(PopopxBleScanMode.LOW_POWER, backgroundScreenOff.scanMode)
    assertTrue(backgroundScreenOff.lowPowerAdvertising)

    val wake = popopxBleDutyCyclePolicy(config, true, true, nowMillis = 1_000, highSpeedUntilMillis = 1_000 + POPOPX_BLE_NEIGHBOR_WAKE_MS)
    assertEquals(5_000L, wake.scanOnMillis)
    assertEquals(10_000L, wake.scanOffMillis)
    assertEquals(PopopxBleScanMode.LOW_LATENCY, wake.scanMode)
    assertTrue(wake.highSpeedWake)
    assertFalse(wake.lowPowerAdvertising)

    val expired = popopxBleDutyCyclePolicy(config, true, true, nowMillis = 1_000 + POPOPX_BLE_NEIGHBOR_WAKE_MS, highSpeedUntilMillis = 1_000 + POPOPX_BLE_NEIGHBOR_WAKE_MS)
    assertEquals(PopopxBleScanMode.LOW_POWER, expired.scanMode)
    assertFalse(expired.highSpeedWake)
  }

  @Test
  fun neighborDiscoveryArmsWakeWindowOnce() {
    PopopxBlePowerMode.resetForTest()
    PopopxBlePowerMode.setBackgroundMode(true)
    PopopxBlePowerMode.setScreenOffMode(true)
    assertFalse(PopopxBlePowerMode.noteNeighborDiscovered(1_000))
    val policy = PopopxBlePowerMode.policy(PopopxMeshConfig.default, 1_500)
    assertTrue(policy.highSpeedWake)
    assertTrue(PopopxBlePowerMode.noteNeighborDiscovered(2_000))
    assertFalse(PopopxBlePowerMode.policy(PopopxMeshConfig.default, 2_000 + POPOPX_BLE_NEIGHBOR_WAKE_MS + 1).highSpeedWake)
    PopopxBlePowerMode.resetForTest()
  }

  @Test
  fun androidWiringUsesKeepAliveServiceUpdateChannelAndBleWake() {
    fun source(relative: String): String = repoFile(relative).readText()
    fun stripped(relative: String): String = source(relative)
      .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
      .replace(Regex("//[^\n]*"), " ")

    val manifest = source("android/src/main/AndroidManifest.xml")
    assertTrue("android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" in manifest)
    assertTrue("android.permission.FOREGROUND_SERVICE_DATA_SYNC" in manifest)
    assertTrue("PopopxMeshKeepAliveService" in manifest)
    assertTrue("android:foregroundServiceType=\"connectedDevice|dataSync\"" in manifest)

    val filePaths = source("android/src/main/res/xml/file_paths.xml")
    assertTrue("<cache-path name=\"updates\" path=\"updates/\"/>" in filePaths)

    val ble = stripped("common/src/androidMain/kotlin/chat/popopx/common/mesh/PopopxBLETransport.android.kt")
    assertTrue("PopopxBlePowerMode.policy(config, nowMillis())" in ble)
    assertTrue("PopopxBlePowerMode.noteNeighborDiscovered(nowMillis())" in ble)
    assertTrue("wakeHighSpeedRadio()" in ble)
    assertTrue("SCAN_MODE_LOW_POWER" in ble)

    val app = stripped("android/src/main/java/chat/popopx/app/PopopxApp.kt")
    assertTrue("PopopxBackgroundMemoryManager.onEnterBackground()" in app)
    assertTrue("PopopxBackgroundMemoryManager.onTrimMemory(level)" in app)
    assertTrue("PopopxInactiveUiCacheRegistry.register" in app)
    assertTrue("PopopxBlePowerMode.setScreenOff" in app)
    assertTrue("PopopxMeshKeepAliveService.onAppStart(this)" in app)
    assertTrue("PopopxAppUpdater.startupCheck()" in app)
    assertTrue("PopopxMeshKeepAliveService.onNetworkRestored(androidAppContext)" in app)
    assertTrue("PopopxMeshKeepAliveService.isIgnoringBatteryOptimizations(androidAppContext)" in app)
    assertTrue("PopopxMeshKeepAliveService.requestIgnoreBatteryOptimizations(androidAppContext)" in app)

    val updater = stripped("android/src/main/java/chat/popopx/app/PopopxAppUpdater.kt")
    assertTrue("BuildConfig.PLAY_STORE" in updater)
    assertTrue("popopxUpdaterAllowed(BuildConfig.PLAY_STORE)" in updater)
    assertTrue("popopxCheckForUpdateHttp(" in updater)
    assertTrue("PopopxUpdateRateLimitCooldown" in updater)
    assertTrue("androidUpdateRateLimitUntil" in updater)
    assertTrue("X-RateLimit-Reset" in updater)
    assertTrue("Retry-After" in updater)
    assertTrue("PopopxUpdateCheckResult.RateLimited" in updater)
    assertTrue("popopx_update_rate_limited_body" in updater)
    assertTrue("popopxVerifyUpdateFile(candidate, target, deleteOnMismatch = true)" in updater)
    assertTrue("canRequestPackageInstalls()" in updater)
    assertTrue("FileProvider.getUriForFile" in updater)
    assertTrue("ACTION_MANAGE_UNKNOWN_APP_SOURCES" in updater)
    assertTrue("File(androidAppContext.cacheDir, \"updates\")" in updater)

    val keepAlive = stripped("android/src/main/java/chat/popopx/app/PopopxMeshKeepAliveService.kt")
    assertTrue("PeriodicWorkRequest.Builder(KeepAliveGuardWorker::class.java, GUARD_INTERVAL_MINUTES, TimeUnit.MINUTES)" in keepAlive)
    assertTrue("GUARD_INTERVAL_MINUTES = 15L" in keepAlive)
    assertTrue("FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC" in keepAlive)
    assertTrue("isIgnoringBatteryOptimizations" in keepAlive)
    assertTrue("ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" in keepAlive)
    assertTrue("PopopxMeshKeepAliveService::class.java" in keepAlive)

    val coil = stripped("common/src/androidMain/kotlin/chat/popopx/common/views/chat/item/CIImageView.android.kt")
    assertTrue("PopopxImageMemoryCacheRegistry.register" in coil)
    val coilFull = stripped("common/src/androidMain/kotlin/chat/popopx/common/views/chat/item/ImageFullScreenView.android.kt")
    assertTrue("PopopxImageMemoryCacheRegistry.register" in coilFull)

    val networkObserver = stripped("common/src/androidMain/kotlin/chat/popopx/common/helpers/NetworkObserver.kt")
    assertTrue("platform.androidNetworkRestored()" in networkObserver)

    val script = source("scripts/android/publish-foss-release.sh")
    assertTrue(script.startsWith("#!/usr/bin/env bash"))
    for (token in listOf("--dry-run", "--force-update", "--changelog-zh", "--changelog-en", "--apk", "BatchMode=yes", "sha256sum", "version.json", ".tmp")) {
      assertTrue(token in script, "publish script missing $token")
    }
    assertTrue(script.indexOf("mv -f -- \"\$tmp\" \"\$dir/\$final_name\"") < script.indexOf("mv -f -- \"\$tmp\" \"\$dir/version.json\""))
  }

  private fun repoFile(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(File(dir, "apps/multiplatform/$relative"), File(dir, "apps/multiplatform/android/$relative"), File(dir, "apps/multiplatform/common/$relative"), File(dir, relative))) {
        if (candidate.isFile) return candidate
      }
      dir = dir.parentFile
    }
    error("$relative not found walking up from ${System.getProperty("user.dir")}")
  }
}
