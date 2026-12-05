package chat.popopx.common.antitheft

/**
 * The seam between the pure decision classes and the device's sensors.
 *
 * iOS's guards own a `CMMotionManager` directly. Android splits motion into separate sensors with separate
 * availability, so the sampling side lives in `androidMain` and is installed here at app start
 * (`PopopxAntiTheftEngines`). The hub stays a mutable object rather than a compile-time `expect` so that the
 * desktop build needs no second actual: nothing installs a source there, [PopopxAntiTheftMotionSource] stays
 * null, and both guards report `motionAvailable = false` — which is exactly the "unavailable on this device"
 * state the settings pages are required to show instead of pretending to run.
 */
object PopopxAntiTheftPlatform {
  /** Raw accelerometer (g, gravity **included**) + gyroscope (ω rad/s) at ~20 Hz. Null = not installed. */
  var motionSource: PopopxAntiTheftMotionSource? = null

  /** `userAcceleration` + `gravity` equivalents at ~20 Hz. Null = not installed. */
  var behaviorSource: PopopxAntiTheftBehaviorSource? = null

  /** The "notice" haptic raised when a sensor lock fires (`PopopxHaptics.notice(.warning)` on iOS). */
  var warningHaptic: () -> Unit = {}
}

/**
 * The grab-and-drop / fall sensor pair.
 *
 * Two callbacks rather than one, deliberately: iOS pairs the most recent gyroscope reading with each
 * accelerometer frame (`PopopxAntiTheftMotionGuard.swift:534-536`), which costs at most 50 ms of skew —
 * negligible against a 6.5 rad/s threshold — and in exchange no resampling has to be maintained by hand.
 * The implementation must deliver both callbacks on the main thread; the guard's state is read by Compose.
 */
interface PopopxAntiTheftMotionSource {
  val available: Boolean

  /** Starts both listeners; the timestamps are the implementation's monotonic clock in seconds. */
  fun start(onAcceleration: (g: Double) -> Unit, onRotation: (omega: Double) -> Unit)

  fun stop()
}

/**
 * The grip-posture / touch-feel feed.
 *
 * One callback per `userAcceleration` frame, carrying the latest gravity vector: the posture angles are
 * computed from `gravity` (no centrifugal force, unaffected by heading drift — `PopopxBehaviorGuard.swift:57`)
 * and the shaking magnitude from `userAcceleration` (gravity **subtracted**, the exact opposite of the motion
 * source above, which is why the two fields must never be swapped between sources).
 */
interface PopopxAntiTheftBehaviorSource {
  val available: Boolean

  fun start(onSample: (wobbleG: Double, gravityX: Double, gravityY: Double, gravityZ: Double) -> Unit)

  fun stop()
}
