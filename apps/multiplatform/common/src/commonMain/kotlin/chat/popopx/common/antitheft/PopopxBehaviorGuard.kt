package chat.popopx.common.antitheft

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.duress.PopopxDuressAttempt
import chat.popopx.common.duress.PopopxDuressAuthManager
import kotlin.math.abs
import kotlin.math.atan2
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The grip-posture + touch-feel watchdog, module 2 of the anti-theft feature.
 *
 * A port of `PopopxBehaviorGuard` (`PopopxBehaviorGuard.swift:338-948`). Two memories of the owner must be
 * broken **at the same time** before the lock is raised: the tilt has deviated persistently past the
 * threshold, and irregular touching has appeared in the same period. The consequence is exactly one: a
 * `.behavior` lock. This class never wipes — a false snatch costs two seconds, a false wipe costs a person's
 * chat history, and the iOS header note argues the two are not in the same order of magnitude.
 *
 * The misjudgement boundaries are iOS's own and are kept verbatim:
 * - 6 seconds of sustained deviation, with an 0.85 hysteresis so one hand tremble does not reset the run;
 * - the baseline EMA (α = 0.004, half-life ≈ 8.7 s) freezes above `0.6 × threshold`, so a thief is never
 *   learned as the owner;
 * - the 45-second "steady new posture + no abnormal touch" self-heal, so lying down with the phone does not
 *   lock the owner out;
 * - shaking / hands-off events only escalate to `.watching`, never raise a lock on their own.
 */
class PopopxBehaviorGuard private constructor() {
  companion object {
    val shared: PopopxBehaviorGuard by lazy { PopopxBehaviorGuard() }

    /** The same 5 s as module 1, so "no new lock within 5 seconds after unlocking" has one reading. */
    const val TRIGGER_COOLDOWN_SECONDS: Double = 5.0
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

  // MARK: Outward state (Compose-observable)

  private var enabledState by mutableStateOf(PopopxAntiTheftState.behaviorEnabled())
  var enabled: Boolean
    get() = enabledState
    set(value) {
      if (enabledState == value) return
      enabledState = value
      PopopxAntiTheftState.setBehaviorEnabled(value)
      sync()
    }

  private var angleLimitState by mutableStateOf(
    PopopxBehaviorCriteria.sanitize(PopopxAntiTheftState.angleLimitDegrees()),
  )
  var angleLimitDegrees: Double
    get() = angleLimitState
    set(value) {
      val clamped = PopopxBehaviorCriteria.sanitize(value)
      if (clamped != value) {
        angleLimitDegrees = clamped
        return
      }
      if (angleLimitState == clamped) return
      angleLimitState = clamped
      PopopxAntiTheftState.setAngleLimitDegrees(clamped)
      // The threshold changed, so the earlier stretch of "persistence" was measured with the old ruler.
      resetDeviationRun()
    }

  var suspicion: PopopxSuspicion by mutableStateOf(PopopxSuspicion.Calm)
    private set
  var isBaselineCaptured by mutableStateOf(false)
    private set
  var currentAngle: PopopxAttitude by mutableStateOf(PopopxAttitude.zero)
    private set
  var baselineAngle: PopopxAttitude by mutableStateOf(PopopxAttitude.zero)
    private set
  var deviationDegrees: Double by mutableStateOf(0.0)
    private set
  var sustainedDeviationSeconds: Double by mutableStateOf(0.0)
    private set
  var irregularTouchCount: Int by mutableStateOf(0)
    private set
  var isRunning by mutableStateOf(false)
    private set

  /** False without the sensors (and on desktop); the settings page shows "unavailable" accordingly. */
  val motionAvailable: Boolean
    get() = PopopxAntiTheftPlatform.behaviorSource?.available == true

  var peakWobbleG by mutableStateOf(0.0)
    private set
  var lastViolentShakeAtSeconds: Double? by mutableStateOf(null)
    private set
  var lastHandOffAtSeconds: Double? by mutableStateOf(null)
    private set
  var lastTriggerAtSeconds: Double? by mutableStateOf(null)
    private set

  // MARK: Internal

  /** Injectable monotonic clock, same convention as the motion guard. */
  var nowSeconds: () -> Double = { System.nanoTime() / 1_000_000_000.0 }

  private data class AngleSample(val atSeconds: Double, val deviationDegrees: Double)

  private val trend = ArrayList<AngleSample>()
  private val irregularTouchMoments = ArrayList<Double>()

  /** The owner's own fingertip-pulp radius EMA. 0 = not learned yet. */
  private var typicalRadius: Double = 0.0
  private var previousDeviation: Double = 0.0
  private var settledSeconds: Double = 0.0
  private var stillRunSeconds: Double = 0.0

  /** Already at rest long enough, waiting for the "picked up again" motion to confirm the hands-off event. */
  private var setDownPending = false
  private var lastTouchAtSeconds: Double = nowSeconds()
  private var lastSampleAtSeconds: Double? = null
  private var samplingActive = false

  /** The previous tick's lock state, used to catch the unlock edge — the only moment to rebuild the baseline. */
  private var wasLocked = false
  private var appIsActive = true
  private var heartbeatJob: Job? = null

  /** Only one authentication sheet at a time; stacking two prompts yields two contradictory callbacks. */
  private var awaitingAuthorization = false

  private val sampleInterval: Double get() = 1.0 / PopopxMotionCriteria.SAMPLE_RATE_HZ

  // MARK: Lifecycle

  fun sync() {
    if (enabled) start() else stop()
  }

  fun start() {
    if (!enabled || isRunning) return
    if (!motionAvailable) return
    startHeartbeat()
    isRunning = true
    appIsActive = true
    updateSampling()
  }

  /**
   * Stops sampling + the timer. The baseline is **not** cleared: one trip to the background must not cost
   * tens of seconds of relearning after every app switch.
   */
  fun stop() {
    // Once switched off, no "invisible" gate may be left behind: the host's sensitive-action check must
    // return to the releasing state.
    suspicion = PopopxSuspicion.Calm
    awaitingAuthorization = false
    if (!isRunning) return
    stopSampling()
    heartbeatJob?.cancel()
    heartbeatJob = null
    resetDeviationRun()
    irregularTouchMoments.clear()
    irregularTouchCount = 0
    peakWobbleG = 0.0
    lastViolentShakeAtSeconds = null
    lastHandOffAtSeconds = null
    setDownPending = false
    stillRunSeconds = 0.0
    lastSampleAtSeconds = null
    wasLocked = false
    isRunning = false
  }

  /**
   * Forget every memory about the owner (grip baseline + fingertip feel) and relearn from the next frame.
   * Only callable at moments when the person has just proved their presence: the settings button, the
   * unlock edge, a successful [authorized].
   */
  fun resetBaseline() {
    isBaselineCaptured = false
    baselineAngle = PopopxAttitude.zero
    currentAngle = PopopxAttitude.zero
    typicalRadius = 0.0
    lastTouchAtSeconds = nowSeconds()
    resetDeviationRun()
    irregularTouchMoments.clear()
    irregularTouchCount = 0
    peakWobbleG = 0.0
    lastViolentShakeAtSeconds = null
    lastHandOffAtSeconds = null
    suspicion = PopopxSuspicion.Calm
  }

  // MARK: Touch-dynamics entry point

  /**
   * The feed-in point for the touch contact radius, fed from `MainActivity.dispatchTouchEvent` (the
   * `PopopxTouchBeat` role on iOS).
   *
   * [majorRadius] is in density-independent points; 0 means the host could not obtain the value, in which
   * case only the edge criterion is used — missing data may loosen the criteria, never tighten them.
   * [edge] is decided by the host (this class does not know the view size): the normalised distance from
   * the screen centre, in any direction, at or beyond 0.90.
   */
  fun noteTouch(majorRadius: Double, edge: Boolean) {
    if (!enabled || !isRunning || PopopxAppLockState.isLocked) return
    val now = nowSeconds()
    lastTouchAtSeconds = now
    val radius = if (majorRadius.isFinite()) maxOf(0.0, majorRadius) else 0.0
    // Learn "how big this finger is": only readings inside the reasonable range are learned.
    if (radius > 0 && radius <= PopopxBehaviorCriteria.MAXIMUM_PLAUSIBLE_RADIUS_POINTS) {
      if (typicalRadius > 0) {
        typicalRadius += PopopxBehaviorCriteria.RADIUS_ALPHA * (radius - typicalRadius)
      } else {
        typicalRadius = radius
      }
    }
    val oversized = radius > 0 &&
      radius > maxOf(
        typicalRadius * PopopxBehaviorCriteria.RADIUS_ANOMALY_FACTOR,
        PopopxBehaviorCriteria.MINIMUM_RADIUS_ANOMALY_POINTS,
      )
    if (edge || oversized) {
      irregularTouchMoments.add(now)
    }
    pruneTouchMoments(now)
    refreshSuspicion(now)
  }

  // MARK: Presence-check gate for high-risk actions

  /**
   * Called by the host before "enter the anti-theft settings / any high-risk screen". Only `.suspicious` is
   * stopped; `.calm` and `.watching` release immediately. When false is returned the host must do **nothing
   * at all**: the person has already landed on the overlay and will go through the keypad.
   *
   * The `.unavailable` direction is "do not release", the opposite of the upstream fingerprint convenience
   * path (`PopopxBehaviorGuard.swift:72-79` derives why): when biometrics cannot prove presence, the
   * fallback can only be the stronger proof — the typed code.
   */
  suspend fun authorized(reason: String): Boolean {
    if (!enabled || suspicion != PopopxSuspicion.Suspicious) return true
    val state = PopopxAppLockState
    if (state.isLocked || state.duressSilentFlow) return false
    if (awaitingAuthorization) return false
    val auth = PopopxDuressAuthManager.shared
    if (!auth.prefersBiometricUnlock || !auth.biometricsAvailable) {
      denyAndLock()
      return false
    }
    awaitingAuthorization = true
    return try {
      val granted = auth.requestBiometricUnlock() == PopopxDuressAttempt.Unlocked
      if (granted) {
        // Presence proved face to face: suspicion zeroed, learning restarts from this moment's posture.
        resetBaseline()
      } else {
        denyAndLock()
      }
      granted
    } finally {
      awaitingAuthorization = false
    }
  }

  /** `.manual` rather than `.behavior`: the forced-re-authentication case is what `.manual` is for. */
  private fun denyAndLock() {
    val state = PopopxAppLockState
    if (state.duressSilentFlow) return
    if (state.isLocked) return
    state.lock(PopopxLockReason.Manual)
  }

  // MARK: Sampling switch

  /**
   * The single sampling gate: switch on, running, sensor available, foreground, not locked, not in the
   * silent duress flow — only when all six hold is anything really sampled.
   */
  private fun updateSampling() {
    val state = PopopxAppLockState
    val shouldSample = enabled &&
      isRunning &&
      motionAvailable &&
      appIsActive &&
      !state.isLocked &&
      !state.duressSilentFlow
    if (shouldSample) startSampling() else stopSampling()
    if (wasLocked && !state.isLocked) {
      // Just unlocked = presence was proved once: rebuild the baseline, otherwise "unlock lying down →
      // locked again 6 s later" would drive people to switch the feature off.
      resetBaseline()
    }
    wasLocked = state.isLocked
  }

  private fun startSampling() {
    if (samplingActive) return
    val source = PopopxAntiTheftPlatform.behaviorSource ?: return
    source.start { wobble, gx, gy, gz -> receive(wobble, gx, gy, gz) }
    samplingActive = true
  }

  private fun stopSampling() {
    if (!samplingActive) return
    PopopxAntiTheftPlatform.behaviorSource?.stop()
    samplingActive = false
    trend.clear()
    lastSampleAtSeconds = null
    // Time spent with sampling stopped must not count toward "sustained deviation".
    resetDeviationRun()
    settledSeconds = 0.0
    setDownPending = false
    stillRunSeconds = 0.0
  }

  // MARK: Per frame

  private fun receive(wobble: Double, gx: Double, gy: Double, gz: Double) {
    val now = nowSeconds()
    val interval = minOf(maxOf(lastSampleAtSeconds?.let { now - it } ?: sampleInterval, 0.0), 0.5)
    lastSampleAtSeconds = now

    // 1) Touch evidence ages out first, then takes part in this round of deciding.
    pruneTouchMoments(now)

    // 2) Violent shaking and the brief hands-off: escalation only, never a lock on their own.
    if (wobble.isFinite()) {
      if (wobble > peakWobbleG) peakWobbleG = wobble
      if (wobble >= PopopxBehaviorCriteria.SHAKE_G) {
        lastViolentShakeAtSeconds = now
        setDownPending = false
        stillRunSeconds = 0.0
      } else if (wobble <= PopopxBehaviorCriteria.STILL_G) {
        stillRunSeconds += interval
        if (stillRunSeconds >= PopopxBehaviorCriteria.HAND_OFF_STILL_SECONDS &&
          now - lastTouchAtSeconds >= PopopxBehaviorCriteria.HAND_OFF_STILL_SECONDS
        ) {
          setDownPending = true
        }
      } else {
        if (setDownPending && wobble >= PopopxBehaviorCriteria.RESUME_G) {
          // It moved again after resting: whoever holds it now needs a closer look.
          lastHandOffAtSeconds = now
          setDownPending = false
        }
        stillRunSeconds = 0.0
      }
    }

    // 3) Grip posture, from gravity (not attitude: no heading drift, no centrifugal force).
    if (!gx.isFinite() || !gy.isFinite() || !gz.isFinite()) return
    // atan2 is bounded and continuous across all quadrants — no NaN at posture singularities.
    val angle = PopopxAttitude.fromRadians(
      pitch = atan2(-gy, gz),
      roll = atan2(gx, gz),
    )
    currentAngle = angle
    if (!isBaselineCaptured) {
      // The first frame only seeds. At this moment we are foreground and unlocked, so it is the owner.
      baselineAngle = angle
      isBaselineCaptured = true
      previousDeviation = 0.0
      return
    }

    val limit = angleLimitState
    val deviation = angle.deviationDegrees(baselineAngle)
    deviationDegrees = deviation

    // 4) Baseline learning follows slowly, and only inside the small-deviation zone.
    if (deviation < limit * PopopxBehaviorCriteria.BASELINE_FREEZE_FACTOR) {
      baselineAngle = blended(baselineAngle, angle, PopopxBehaviorCriteria.BASELINE_ALPHA)
    }

    // 5) Sustained duration: the one algorithm, counted backwards through the ring buffer.
    trend.add(AngleSample(now, deviation))
    pruneTrend(now)
    sustainedDeviationSeconds = PopopxBehaviorCriteria.trailingSustainedSeconds(
      deviations = trend.map { it.deviationDegrees },
      sampleInterval = sampleInterval,
      limit = limit,
    )

    // 6) The 45-second "steady new posture" self-heal.
    val steady = abs(deviation - previousDeviation) <= PopopxBehaviorCriteria.RELEARN_DRIFT_DEGREES
    if (deviation >= limit * PopopxBehaviorCriteria.BASELINE_FREEZE_FACTOR &&
      steady &&
      irregularTouchCount == 0
    ) {
      settledSeconds += interval
      if (settledSeconds >= PopopxBehaviorCriteria.RELEARN_HOLD_SECONDS) {
        baselineAngle = angle
        settledSeconds = 0.0
        sustainedDeviationSeconds = 0.0
      }
    } else {
      settledSeconds = 0.0
    }
    previousDeviation = deviation

    // 7) The conclusion, and the only permitted side effect.
    refreshSuspicion(now)
    if (suspicion != PopopxSuspicion.Suspicious) return
    val state = PopopxAppLockState
    if (state.isLocked || state.duressSilentFlow) return
    val last = lastTriggerAtSeconds
    if (last != null && now - last < TRIGGER_COOLDOWN_SECONDS) return
    lastTriggerAtSeconds = now
    state.lock(PopopxLockReason.Behavior)
    PopopxAntiTheftPlatform.warningHaptic()
    stopSampling()
  }

  /** Per-component EMA, with each difference wrapped into (-180, 180] before weighting. */
  private fun blended(from: PopopxAttitude, toward: PopopxAttitude, alpha: Double): PopopxAttitude {
    val pitch = PopopxAttitude.wrappedDegrees(toward.pitchDegrees - from.pitchDegrees)
    val roll = PopopxAttitude.wrappedDegrees(toward.rollDegrees - from.rollDegrees)
    return PopopxAttitude(
      pitchDegrees = from.pitchDegrees + alpha * pitch,
      rollDegrees = from.rollDegrees + alpha * roll,
    )
  }

  private fun pruneTrend(now: Double) {
    val cutoff = now - PopopxBehaviorCriteria.TREND_SECONDS
    while (true) {
      val first = trend.firstOrNull() ?: break
      if (first.atSeconds < cutoff || trend.size > PopopxBehaviorCriteria.MAX_TREND_SAMPLES) {
        trend.removeAt(0)
      } else {
        break
      }
    }
  }

  private fun pruneTouchMoments(now: Double) {
    val cutoff = now - PopopxBehaviorCriteria.IRREGULAR_TOUCH_WINDOW
    while (true) {
      val first = irregularTouchMoments.firstOrNull() ?: break
      if (first < cutoff) {
        irregularTouchMoments.removeAt(0)
      } else {
        break
      }
    }
    irregularTouchCount = irregularTouchMoments.size
  }

  private fun resetDeviationRun() {
    deviationDegrees = 0.0
    sustainedDeviationSeconds = 0.0
    previousDeviation = 0.0
    trend.clear()
  }

  /** The pure function's verdict + the event escalation, which can only lift, never push down. */
  private fun refreshSuspicion(now: Double) {
    var result = PopopxBehaviorCriteria.evaluate(
      deviationDegrees = deviationDegrees,
      sustainedSeconds = sustainedDeviationSeconds,
      irregularTouches = irregularTouchCount,
      angleLimit = angleLimitState,
    )
    if (armedByEvent(now)) {
      result = result.escalatedWith(PopopxSuspicion.Watching)
    }
    if (result != suspicion) suspicion = result
  }

  private fun armedByEvent(now: Double): Boolean {
    for (at in listOfNotNull(lastViolentShakeAtSeconds, lastHandOffAtSeconds)) {
      if (now - at <= PopopxBehaviorCriteria.ARM_HOLD_SECONDS) return true
    }
    return false
  }

  // MARK: Heartbeat

  private fun startHeartbeat() {
    heartbeatJob?.cancel()
    heartbeatJob = scope.launch {
      while (isActive) {
        delay(1_000)
        beat()
      }
    }
  }

  /** When the sensor stalls, the 1 Hz beat guarantees that evidence ages out and state resets. */
  private fun beat() {
    updateSampling()
    if (!enabled || !isRunning || !samplingActive) return
    val now = nowSeconds()
    pruneTouchMoments(now)
    pruneTrend(now)
    sustainedDeviationSeconds = PopopxBehaviorCriteria.trailingSustainedSeconds(
      deviations = trend.map { it.deviationDegrees },
      sampleInterval = sampleInterval,
      limit = angleLimitState,
    )
    refreshSuspicion(now)
  }

  // MARK: Lifecycle (from MainActivity, the moments iOS's notifications name)

  fun handleDidEnterBackground() {
    if (!isRunning) return
    // Zero background drain: locked or not, sampling stops the moment the foreground is left.
    appIsActive = false
    awaitingAuthorization = false
    updateSampling()
  }

  fun handleDidBecomeActive() {
    if (!isRunning) return
    appIsActive = true
    updateSampling()
  }
}
