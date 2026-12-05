package chat.popopx.common.antitheft

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import kotlin.math.sqrt

/**
 * The device half of the anti-theft guards: the two sensor sources and the warning haptic, installed into
 * [PopopxAntiTheftPlatform] once at app start (`PopopxApp.onCreate`, beside the copilot and calendar seams).
 *
 * iOS gives each guard its own `CMMotionManager` and reads both quantities from one device-motion frame;
 * Android splits them over separate hardware sensors with separate availability, which is why the seam has
 * two optional sources (`PopopxAntiTheftPlatform`'s header derives the rest). The two magnitude functions
 * are deliberately the opposite way round and must never be swapped: the motion source wants gravity
 * **included** (a phone in free fall reads ≈0 g) while the behavior source wants gravity **subtracted**
 * (a still phone reads ≈0, not 1 g).
 *
 * Every listener is registered against the main looper. The guards' state is Compose state read from the
 * main thread; delivering frames on any other looper would be a data race the compiler cannot see.
 */
object PopopxAntiTheftEngines {
  /**
   * Wires the sources and the haptic into [PopopxAntiTheftPlatform], then re-applies the persisted switches.
   *
   * The re-apply matters: both guards' `enabled` flags live in the preference file, so a feature switched on
   * before this process started must resume listening here — otherwise it silently stays off until the
   * settings page happens to be opened. `sync()` is idempotent and a no-op when the switch is off.
   *
   * Safe to call once from `PopopxApp.onCreate` (main thread); a second call replaces the sources while the
   * guards are stopped (no listeners registered at that point, because a running guard is stopped by
   * clearing the switch — there is no path that reinstalls under a running listener).
   */
  fun install(context: Context) {
    val app = context.applicationContext
    PopopxAntiTheftPlatform.motionSource = AndroidMotionSource(app)
    PopopxAntiTheftPlatform.behaviorSource = AndroidBehaviorSource(app)
    installWarningHaptic(app)
    PopopxAntiTheftMotionGuard.shared.sync()
    PopopxBehaviorGuard.shared.sync()
  }

  /**
   * `PopopxHaptics.notice(.warning)`'s Android spelling: the notification-feedback warning is a two-pulse
   * buzz, so a one-shot beep would be a different signal. Best effort — a phone without a vibrator simply
   * has no warning leg, and nothing else in the lock path may depend on it having fired.
   */
  private fun installWarningHaptic(context: Context) {
    val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    } else {
      @Suppress("DEPRECATION")
      context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }
    PopopxAntiTheftPlatform.warningHaptic = {
      try {
        if (vibrator != null && vibrator.hasVibrator()) {
          vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 70, 90, 70), -1))
        }
      } catch (e: Throwable) {
        Log.w(TAG, "anti-theft warning haptic: ${e.javaClass.simpleName}")
      }
    }
  }
}

/**
 * `TYPE_ACCELEROMETER` (gravity included, in g) + `TYPE_GYROSCOPE` (rad/s), each frame paired with the most
 * recent rotation exactly as iOS pairs `rotationRate` with `userAcceleration`.
 */
private class AndroidMotionSource(context: Context) : PopopxAntiTheftMotionSource {
  private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
  private val accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
  private val gyroscope = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
  private val handler = Handler(Looper.getMainLooper())

  override val available: Boolean get() = accelerometer != null && gyroscope != null

  private var onAcceleration: ((Double) -> Unit)? = null
  private var onRotation: ((Double) -> Unit)? = null
  private var lastAccelerationAtNanos = 0L
  private var latestOmega = 0.0

  private val listener = object : SensorEventListener {
    override fun onSensorChanged(event: SensorEvent) {
      when (event.sensor.type) {
        Sensor.TYPE_GYROSCOPE -> {
          latestOmega = magnitude(event.values)
        }
        Sensor.TYPE_ACCELEROMETER -> {
          if (event.timestamp - lastAccelerationAtNanos < MIN_DELIVERY_NANOS) return
          lastAccelerationAtNanos = event.timestamp
          // m/s² → g: the criteria's thresholds (2.5–3.8 g spikes, 0.25 g weightlessness) are spelled in g.
          onAcceleration?.invoke(magnitude(event.values) / SensorManager.GRAVITY_EARTH)
          onRotation?.invoke(latestOmega)
        }
      }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
  }

  override fun start(onAcceleration: (g: Double) -> Unit, onRotation: (omega: Double) -> Unit) {
    val manager = sensorManager ?: return
    val accelerationSensor = accelerometer ?: return
    val rotationSensor = gyroscope ?: return
    this.onAcceleration = onAcceleration
    this.onRotation = onRotation
    latestOmega = 0.0
    lastAccelerationAtNanos = 0L
    manager.registerListener(listener, accelerationSensor, SAMPLE_PERIOD_US, 0, handler)
    manager.registerListener(listener, rotationSensor, SAMPLE_PERIOD_US, 0, handler)
  }

  override fun stop() {
    onAcceleration = null
    onRotation = null
    sensorManager?.unregisterListener(listener)
  }
}

/**
 * `TYPE_LINEAR_ACCELERATION` (gravity subtracted, in g — the shake/weight component) + the latest
 * `TYPE_GRAVITY` vector (m/s², consumed only through `atan2`, which is scale-invariant).
 */
private class AndroidBehaviorSource(context: Context) : PopopxAntiTheftBehaviorSource {
  private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
  private val linear = sensorManager?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
  private val gravity = sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
  private val handler = Handler(Looper.getMainLooper())

  override val available: Boolean get() = linear != null && gravity != null

  private var onSample: ((Double, Double, Double, Double) -> Unit)? = null
  private var lastSampleAtNanos = 0L
  private var gravityX = 0.0
  private var gravityY = 0.0
  private var gravityZ = 0.0
  private var hasGravity = false

  private val listener = object : SensorEventListener {
    override fun onSensorChanged(event: SensorEvent) {
      when (event.sensor.type) {
        Sensor.TYPE_GRAVITY -> {
          gravityX = event.values[0].toDouble()
          gravityY = event.values[1].toDouble()
          gravityZ = event.values[2].toDouble()
          hasGravity = true
        }
        Sensor.TYPE_LINEAR_ACCELERATION -> {
          if (!hasGravity) return
          if (event.timestamp - lastSampleAtNanos < MIN_DELIVERY_NANOS) return
          lastSampleAtNanos = event.timestamp
          onSample?.invoke(
            magnitude(event.values) / SensorManager.GRAVITY_EARTH,
            gravityX,
            gravityY,
            gravityZ,
          )
        }
      }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
  }

  override fun start(onSample: (wobbleG: Double, gravityX: Double, gravityY: Double, gravityZ: Double) -> Unit) {
    val manager = sensorManager ?: return
    val linearSensor = linear ?: return
    val gravitySensor = gravity ?: return
    this.onSample = onSample
    hasGravity = false
    lastSampleAtNanos = 0L
    manager.registerListener(listener, linearSensor, SAMPLE_PERIOD_US, 0, handler)
    manager.registerListener(listener, gravitySensor, SAMPLE_PERIOD_US, 0, handler)
  }

  override fun stop() {
    onSample = null
    sensorManager?.unregisterListener(listener)
  }
}

/**
 * 20 Hz, matching `PopopxMotionCriteria.SAMPLE_RATE_HZ`: fast enough to catch a 120 ms weightless stretch,
 * slow enough that the battery cost is the same order as the step counter's.
 */
private const val SAMPLE_PERIOD_US = 50_000

/**
 * The sensors were requested at 20 Hz but hardware may deliver faster (batching or a coarser rate table).
 * Frames closer than this gap are dropped so the guards' duration counters, which assume uniform spacing,
 * do not weight one instant twice.
 */
private const val MIN_DELIVERY_NANOS = 45_000_000L

private fun magnitude(values: FloatArray): Double {
  val x = values.getOrNull(0)?.toDouble() ?: 0.0
  val y = values.getOrNull(1)?.toDouble() ?: 0.0
  val z = values.getOrNull(2)?.toDouble() ?: 0.0
  return sqrt(x * x + y * y + z * z)
}
