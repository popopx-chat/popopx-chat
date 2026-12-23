package chat.popopx.common.mesh

enum class PopopxBleScanMode {
  LOW_LATENCY,
  BALANCED,
  LOW_POWER,
}

data class PopopxBleDutyCyclePolicy(
  val scanOnMillis: Long,
  val scanOffMillis: Long,
  val scanMode: PopopxBleScanMode,
  val lowPowerAdvertising: Boolean,
  val highSpeedWake: Boolean,
)

const val POPOPX_BLE_BACKGROUND_SCREEN_ON_ON_MS = 3_000L
const val POPOPX_BLE_BACKGROUND_SCREEN_ON_OFF_MS = 15_000L
const val POPOPX_BLE_BACKGROUND_SCREEN_OFF_ON_MS = 1_500L
const val POPOPX_BLE_BACKGROUND_SCREEN_OFF_OFF_MS = 30_000L
const val POPOPX_BLE_NEIGHBOR_WAKE_MS = 30_000L

fun popopxBleDutyCyclePolicy(
  config: PopopxMeshConfig,
  inBackground: Boolean,
  screenOff: Boolean,
  nowMillis: Long,
  highSpeedUntilMillis: Long,
): PopopxBleDutyCyclePolicy {
  val foregroundOn = maxOf(1L, (config.scanOnDuration * 1000).toLong())
  val foregroundOff = maxOf(1L, (config.scanOffDuration * 1000).toLong())
  if (nowMillis < highSpeedUntilMillis) {
    return PopopxBleDutyCyclePolicy(
      scanOnMillis = foregroundOn,
      scanOffMillis = foregroundOff,
      scanMode = PopopxBleScanMode.LOW_LATENCY,
      lowPowerAdvertising = false,
      highSpeedWake = true,
    )
  }
  if (!inBackground) {
    return PopopxBleDutyCyclePolicy(
      scanOnMillis = foregroundOn,
      scanOffMillis = foregroundOff,
      scanMode = PopopxBleScanMode.LOW_LATENCY,
      lowPowerAdvertising = false,
      highSpeedWake = false,
    )
  }
  return if (screenOff) {
    PopopxBleDutyCyclePolicy(
      scanOnMillis = POPOPX_BLE_BACKGROUND_SCREEN_OFF_ON_MS,
      scanOffMillis = POPOPX_BLE_BACKGROUND_SCREEN_OFF_OFF_MS,
      scanMode = PopopxBleScanMode.LOW_POWER,
      lowPowerAdvertising = true,
      highSpeedWake = false,
    )
  } else {
    PopopxBleDutyCyclePolicy(
      scanOnMillis = POPOPX_BLE_BACKGROUND_SCREEN_ON_ON_MS,
      scanOffMillis = POPOPX_BLE_BACKGROUND_SCREEN_ON_OFF_MS,
      scanMode = PopopxBleScanMode.BALANCED,
      lowPowerAdvertising = false,
      highSpeedWake = false,
    )
  }
}

object PopopxBlePowerMode {
  @Volatile var inBackground: Boolean = false
  @Volatile var screenOff: Boolean = false
  @Volatile var highSpeedUntilMillis: Long = 0L

  fun setBackgroundMode(value: Boolean) {
    inBackground = value
  }

  fun setScreenOffMode(value: Boolean) {
    screenOff = value
  }

  /** Activates the neighbor wake window and returns whether high-speed scanning was already active. */
  fun noteNeighborDiscovered(nowMillis: Long): Boolean {
    val wasActive = nowMillis < highSpeedUntilMillis
    highSpeedUntilMillis = maxOf(highSpeedUntilMillis, nowMillis + POPOPX_BLE_NEIGHBOR_WAKE_MS)
    return wasActive
  }

  fun policy(config: PopopxMeshConfig, nowMillis: Long): PopopxBleDutyCyclePolicy =
    popopxBleDutyCyclePolicy(config, inBackground, screenOff, nowMillis, highSpeedUntilMillis)

  fun resetForTest() {
    inBackground = false
    screenOff = false
    highSpeedUntilMillis = 0L
  }
}
