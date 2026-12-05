package chat.popopx.common.antitheft

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The sensor watchdog for grab-and-drop and falls, module 1 of the anti-theft feature.
 *
 * A port of `PopopxAntiTheftMotionGuard` (`PopopxAntiTheftMotionGuard.swift:479-743`), with the same
 * division of labour: this class only ever **locks**; it points at wiping nowhere. The decision itself is
 * [PopopxMotionCriteria], which the drill and the unit tests share.
 *
 * Android-specific shape, stated rather than hidden: iOS registers `NotificationCenter` observers and owns a
 * `CMMotionManager`; here the sampling comes from [PopopxAntiTheftPlatform.motionSource] (installed in
 * `androidMain`), the 1 s inactivity timer is a coroutine on the main dispatcher, and the lifecycle
 * background/foreground events arrive from `MainActivity`'s `onPause`/`onResume` through
 * [handleDidEnterBackground] / [handleDidBecomeActive] — the same moments the iOS notifications name.
 *
 * The window discipline is verbatim iOS: samples older than the 2 s analysis window or past 40 frames are
 * pruned on every append, and the trigger cooldown (5 s) exists only to stop one event from raising the lock
 * over and over in an "unlock → hit again immediately" loop.
 */
class PopopxAntiTheftMotionGuard private constructor() {
  companion object {
    val shared: PopopxAntiTheftMotionGuard by lazy { PopopxAntiTheftMotionGuard() }

    /** Keeps one event from re-raising the lock; the real stop is `stopSampling()` on trigger. */
    const val TRIGGER_COOLDOWN_SECONDS: Double = 5.0
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

  // MARK: Public state (Compose-observable: the settings page renders these directly)

  var isRunning by mutableStateOf(false)
    private set
  var lastVerdict: PopopxMotionVerdict? by mutableStateOf(null)
    private set

  /** Diagnostic peaks inside the window: the settings page explains "why that last one did not trigger". */
  var peakG by mutableStateOf(0.0)
    private set
  var peakOmega by mutableStateOf(0.0)
    private set

  /** False on a device without the sensors (and on desktop): the settings page says so instead of pretending. */
  val motionAvailable: Boolean
    get() = PopopxAntiTheftPlatform.motionSource?.available == true

  private var enabledState by mutableStateOf(PopopxAntiTheftState.enabled())
  var enabled: Boolean
    get() = enabledState
    set(value) {
      if (enabledState == value) return
      enabledState = value
      PopopxAntiTheftState.setEnabled(value)
      sync()
    }

  private var sensitivityState by mutableStateOf(PopopxAntiTheftState.sensitivity())
  var sensitivity: PopopxMotionSensitivity
    get() = sensitivityState
    set(value) {
      if (sensitivityState == value) return
      sensitivityState = value
      PopopxAntiTheftState.setSensitivity(value)
    }

  private var inactivityTimeoutState by mutableStateOf(
    PopopxInactivityTimeout.fromStored(PopopxAntiTheftState.inactivitySeconds()),
  )
  var inactivityTimeout: PopopxInactivityTimeout
    get() = inactivityTimeoutState
    set(value) {
      if (inactivityTimeoutState == value) return
      inactivityTimeoutState = value
      PopopxAntiTheftState.setInactivitySeconds(value.seconds)
    }

  private var instantLockState by mutableStateOf(PopopxAntiTheftState.instantBackgroundLock())
  var instantLockOnBackground: Boolean
    get() = instantLockState
    set(value) {
      if (instantLockState == value) return
      instantLockState = value
      PopopxAntiTheftState.setInstantBackgroundLock(value)
    }

  // MARK: Internal

  /** Injectable so a test can step the window without sleeping; production is a monotonic clock. */
  var nowSeconds: () -> Double = { System.nanoTime() / 1_000_000_000.0 }

  private val window = ArrayDeque<PopopxMotionSample>()
  private var latestOmega: Double = 0.0
  private var lastTriggerAtSeconds: Double? = null
  private var inactivityJob: Job? = null

  /**
   * Background events only raise the lock after coming back to the foreground: once in the background the
   * user can no longer see the overlay, and changing state there only makes the first foreground frame flash
   * the content (iOS states the same reason).
   */
  private var lockPendingOnActive = false

  // MARK: Lifecycle

  /** Starts or stops according to the setting. Idempotent. */
  fun sync() {
    if (enabled) start() else stop()
  }

  fun start() {
    if (!enabled || isRunning) return
    if (!motionAvailable) return
    startSampling()
    startInactivityTimer()
    isRunning = true
  }

  /** Stops sampling + the timer. The lock state itself is untouched: the lock keeps locking. */
  fun stop() {
    if (!isRunning) return
    stopSampling()
    inactivityJob?.cancel()
    inactivityJob = null
    window.clear()
    latestOmega = 0.0
    isRunning = false
  }

  /** A lock-state change must tell the sensor: stop sampling immediately after locking, resume on unlock. */
  fun lockedDidChange() {
    if (!enabled || !isRunning) return
    if (PopopxAppLockState.isLocked) {
      stopSampling()
    } else {
      startSampling()
    }
  }

  private var samplingActive = false

  private fun startSampling() {
    if (samplingActive) return
    val source = PopopxAntiTheftPlatform.motionSource ?: return
    source.start(
      onAcceleration = { g -> receive(g) },
      onRotation = { omega -> latestOmega = omega },
    )
    samplingActive = true
  }

  private fun stopSampling() {
    if (!samplingActive) return
    PopopxAntiTheftPlatform.motionSource?.stop()
    samplingActive = false
  }

  // MARK: Criterion entry

  private fun receive(g: Double) {
    val now = nowSeconds()
    val sample = PopopxMotionSample(now, g, latestOmega)
    append(sample)
    if (g > peakG) peakG = g
    if (latestOmega > peakOmega) peakOmega = latestOmega
    val state = PopopxAppLockState
    if (state.isLocked) return
    val last = lastTriggerAtSeconds
    if (last != null && now - last < TRIGGER_COOLDOWN_SECONDS) return

    val verdict = PopopxMotionCriteria.evaluate(window.toList(), sensitivityState)
    lastVerdict = verdict
    if (!verdict.isHit) return
    lastTriggerAtSeconds = now
    trigger(verdict)
  }

  private fun append(sample: PopopxMotionSample) {
    window.addLast(sample)
    val cutoff = sample.atSeconds - PopopxMotionCriteria.ANALYSIS_WINDOW
    while (true) {
      val first = window.firstOrNull() ?: break
      if (first.atSeconds < cutoff || window.size > PopopxMotionCriteria.MAX_WINDOW_SAMPLES) {
        window.removeFirst()
      } else {
        break
      }
    }
  }

  private fun trigger(verdict: PopopxMotionVerdict) {
    val reason = when (verdict) {
      is PopopxMotionVerdict.Snatch -> PopopxLockReason.Snatch
      is PopopxMotionVerdict.FreeFall -> PopopxLockReason.FreeFall
      PopopxMotionVerdict.None -> return
    }
    PopopxAppLockState.lock(reason)
    PopopxAntiTheftPlatform.warningHaptic()
    stopSampling()
  }

  // MARK: Timeout and background

  private fun startInactivityTimer() {
    inactivityJob?.cancel()
    inactivityJob = scope.launch {
      while (isActive) {
        delay(1_000)
        checkInactivity()
      }
    }
  }

  private fun checkInactivity() {
    if (!enabled || inactivityTimeoutState == PopopxInactivityTimeout.Never) return
    val state = PopopxAppLockState
    if (state.isLocked || state.duressSilentFlow) return
    if (state.idleSeconds < inactivityTimeoutState.seconds) return
    state.lock(PopopxLockReason.Inactivity)
    stopSampling()
  }

  /** Called from `MainActivity.onPause`/`onStop`. Ignored while the guard is not running (no observers). */
  fun handleDidEnterBackground() {
    if (!isRunning) return
    // Zero background battery: whether or not instant locking is on, leaving the foreground stops sampling.
    stopSampling()
    if (!enabled || !instantLockState) return
    lockPendingOnActive = true
  }

  /** Called from `MainActivity.onResume`. Ignored while the guard is not running (no observers). */
  fun handleDidBecomeActive() {
    if (!isRunning) return
    if (lockPendingOnActive) {
      lockPendingOnActive = false
      val state = PopopxAppLockState
      if (!state.isLocked && !state.duressSilentFlow) {
        state.lock(PopopxLockReason.Background)
      }
    }
    if (!enabled || PopopxAppLockState.isLocked || !motionAvailable) return
    startSampling()
  }
}
