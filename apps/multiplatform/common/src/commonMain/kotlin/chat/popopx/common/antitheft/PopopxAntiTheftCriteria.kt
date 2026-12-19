package chat.popopx.common.antitheft

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The pure decision layer of the anti-theft feature: every threshold and every verdict, with no sensor, no
 * clock and no side effect.
 *
 * Mirrors, line for line, `PopopxAntiTheftMotionGuard.swift:296-477` (grab-and-drop / fall) and
 * `PopopxBehaviorGuard.swift:91-336` (grip posture / touch feel). The live streams in `androidMain`, the
 * settings-page drills and the unit tests all call this one copy, which is the iOS file's stated reason for
 * keeping the criteria outside the `@MainActor` classes: a drill must never be able to disagree with a real
 * detection.
 *
 * Timestamps are seconds, not `Date`: the decision functions only ever look at differences between adjacent
 * samples (`PopopxAntiTheftMotionGuard.swift:631-633` makes the same point for `CMMotionManager`'s clock).
 */

// MARK: - Sensitivity and timeouts

/**
 * How much evidence a grab needs, one tier per spike threshold.
 *
 * The three `spikeG` values are iOS's (`PopopxAntiTheftMotionGuard.swift` sensitivity enum): lifting a phone
 * off a table already reaches ~2.5 g, so even the most sensitive tier stays above it.
 */
enum class PopopxMotionSensitivity(val wireValue: String, val spikeG: Double) {
  Low("low", 3.8),
  Medium("medium", 3.0),
  High("high", 2.5);

  /** One value for every tier: a phone being yanked rotates even when the lift is gentle. */
  val spinOmega: Double get() = SPIN_OMEGA

  companion object {
    const val SPIN_OMEGA: Double = 6.5

    /** Anything unreadable lands on the middle tier, never on "most sensitive" (a fail-safer default). */
    fun fromStored(raw: String?): PopopxMotionSensitivity =
      entries.firstOrNull { it.wireValue == raw } ?: Medium
  }
}

/** The inactivity tiers, stored as seconds so the persisted number and the option share one spelling. */
enum class PopopxInactivityTimeout(val seconds: Int) {
  OneMinute(60),
  ThreeMinutes(180),
  FiveMinutes(300),
  FifteenMinutes(900),
  Never(0);

  companion object {
    val defaultValue: PopopxInactivityTimeout = ThreeMinutes

    /**
     * Nil means the key is absent (first launch) and takes the default; any *unreadable* number that was
     * actually present also falls back here — iOS distinguishes the two cases only in how it reads the key,
     * not in the outcome.
     */
    fun fromStored(seconds: Int?): PopopxInactivityTimeout =
      if (seconds == null) defaultValue else entries.firstOrNull { it.seconds == seconds } ?: defaultValue
  }
}

// MARK: - Grab-and-drop / fall

/** One frame of observations. [atSeconds] is any monotonic clock; only differences are read. */
data class PopopxMotionSample(val atSeconds: Double, val g: Double, val omega: Double)

/** The conclusion for a stretch of samples (`PopopxAntiTheftMotionGuard.swift:306-323`). */
sealed class PopopxMotionVerdict {
  data object None : PopopxMotionVerdict()
  data class Snatch(val g: Double, val omega: Double) : PopopxMotionVerdict()
  data class FreeFall(val peakG: Double, val weightlessMs: Double) : PopopxMotionVerdict()

  val isHit: Boolean get() = this !is None
}

/**
 * The grab-and-drop / fall criteria (`PopopxAntiTheftMotionGuard.swift:327-477`).
 *
 * A fall takes priority over a pull-away: while the phone is landing it is handled as a landing first,
 * because that landing impact also satisfies the pull-away spike, so the two criteria are not mutually
 * exclusive within one event.
 */
object PopopxMotionCriteria {
  /** 20 Hz = one frame per 50 ms: enough to catch a 120 ms weightless stretch without the 100 Hz battery cost. */
  const val SAMPLE_RATE_HZ: Double = 20.0

  /** At rest the magnitude is ≈1 g, in free fall ≈0 g; 0.25 g keeps sensor zero-bias from reading as weightlessness. */
  const val WEIGHTLESS_G: Double = 0.25

  /** Shorter than three frames never counts as weightlessness. */
  const val WEIGHTLESS_MINIMUM: Double = 0.120

  /** After the weightless stretch ends, the impact must appear within this window to count as the same fall. */
  const val IMPACT_WINDOW: Double = 0.600

  const val IMPACT_G: Double = 2.2

  /** A pull-away needs a rise between two adjacent frames, not an absolute value (lifting off a table already reaches 2.5 g). */
  const val SPIKE_RISE_G: Double = 1.2

  /** The hit frame's preceding half second must average 0.85–1.20 g: a speed bump or a running arm already fails this. */
  const val CALM_LOOKBACK: Double = 0.5
  const val CALM_LOWER_G: Double = 0.85
  const val CALM_UPPER_G: Double = 1.20

  /** 2 s covers 120 ms of weightlessness + the 600 ms impact window + the 0.5 s calm look-back. */
  const val ANALYSIS_WINDOW: Double = 2.0
  const val MAX_WINDOW_SAMPLES: Int = 40

  fun evaluate(samples: List<PopopxMotionSample>, sensitivity: PopopxMotionSensitivity): PopopxMotionVerdict {
    if (samples.size < 3) return PopopxMotionVerdict.None
    freeFallVerdict(samples)?.let { return it }
    return snatchVerdict(samples, sensitivity)
  }

  private fun snatchVerdict(samples: List<PopopxMotionSample>, sensitivity: PopopxMotionSensitivity): PopopxMotionVerdict {
    var index = samples.size - 1
    while (index > 0) {
      val hit = samples[index]
      val previous = samples[index - 1]
      if (hit.g > sensitivity.spikeG &&
        hit.g - previous.g >= SPIKE_RISE_G &&
        hit.omega > sensitivity.spinOmega &&
        calmBefore(samples, index)
      ) {
        return PopopxMotionVerdict.Snatch(hit.g, hit.omega)
      }
      index -= 1
    }
    return PopopxMotionVerdict.None
  }

  private fun freeFallVerdict(samples: List<PopopxMotionSample>): PopopxMotionVerdict? {
    var index = 0
    while (index < samples.size) {
      if (samples[index].g >= WEIGHTLESS_G) {
        index += 1
        continue
      }
      var end = index
      while (end + 1 < samples.size && samples[end + 1].g < WEIGHTLESS_G) end += 1
      val weightless = samples[end].atSeconds - samples[index].atSeconds
      if (weightless < WEIGHTLESS_MINIMUM) {
        index = end + 1
        continue
      }
      val limit = samples[end].atSeconds + IMPACT_WINDOW
      var cursor = end + 1
      while (cursor < samples.size && samples[cursor].atSeconds <= limit) {
        if (samples[cursor].g > IMPACT_G) {
          return PopopxMotionVerdict.FreeFall(samples[cursor].g, weightless * 1_000)
        }
        cursor += 1
      }
      index = end + 1
    }
    return null
  }

  /** Whether the frames before the hit frame sit inside the normal-hold range. */
  private fun calmBefore(samples: List<PopopxMotionSample>, index: Int): Boolean {
    if (index <= 0) return false
    val from = samples[index].atSeconds - CALM_LOOKBACK
    var total = 0.0
    var count = 0
    var cursor = index - 1
    while (cursor >= 0 && samples[cursor].atSeconds >= from) {
      total += samples[cursor].g
      count += 1
      cursor -= 1
    }
    if (count < 2) return false
    val mean = total / count.toDouble()
    return mean >= CALM_LOWER_G && mean <= CALM_UPPER_G
  }

  /** For the drill: a synthetic pull-away sample stretch. */
  fun syntheticSnatch(startSeconds: Double = 0.0): List<PopopxMotionSample> {
    val samples = ArrayList<PopopxMotionSample>(11)
    for (step in 0 until 10) {
      samples.add(PopopxMotionSample(startSeconds + step * 0.05, 1.0, 0.4))
    }
    samples.add(PopopxMotionSample(startSeconds + 0.50, 3.6, 8.2))
    return samples
  }

  /** For the drill: a synthetic fall — 200 ms of weightlessness first, then a 3.1 g impact. */
  fun syntheticFreeFall(startSeconds: Double = 0.0): List<PopopxMotionSample> {
    val samples = ArrayList<PopopxMotionSample>(9)
    for (step in 0 until 4) {
      samples.add(PopopxMotionSample(startSeconds + step * 0.05, 0.98, 0.2))
    }
    for (step in 0 until 4) {
      samples.add(PopopxMotionSample(startSeconds + 0.20 + step * 0.05, 0.06, 1.1))
    }
    samples.add(PopopxMotionSample(startSeconds + 0.42, 3.1, 5.4))
    return samples
  }
}

// MARK: - Grip posture / touch feel

/**
 * The three-tier conclusion about "is the person holding the phone right now the owner"
 * (`PopopxBehaviorGuard.swift:99-133`). A wording, not a score: the settings page and the gate both want
 * something that can be read at a glance.
 */
enum class PopopxSuspicion {
  Calm,
  Watching,
  Suspicious;

  /** Used only to "take the more severe one" when events escalate the pure verdict. */
  internal fun escalatedWith(other: PopopxSuspicion): PopopxSuspicion =
    if (rankOf(other) > rankOf(this)) other else this

  private fun rankOf(value: PopopxSuspicion): Int = when (value) {
    Calm -> 0
    Watching -> 1
    Suspicious -> 2
  }
}

/** The two components of the grip posture, in degrees; only ever compared against its own baseline. */
data class PopopxAttitude(val pitchDegrees: Double, val rollDegrees: Double) {
  companion object {
    val zero = PopopxAttitude(0.0, 0.0)

    fun fromRadians(pitch: Double, roll: Double): PopopxAttitude =
      PopopxAttitude(pitch * 180.0 / Math.PI, roll * 180.0 / Math.PI)

    /**
     * Fold an angle difference into (-180, 180]. Without this step, going from +179° to -179° computes
     * as a "huge change" of 358° while it actually rotated only 2°.
     */
    fun wrappedDegrees(degrees: Double): Double {
      if (!degrees.isFinite()) return 0.0
      var value = degrees % 360.0
      if (value > 180) value -= 360
      if (value < -180) value += 360
      return value
    }
  }

  /**
   * Each component is wrapped and then the Euclidean length is taken: 32° front-back + 32° left-right
   * together make 45°, which fits what a human means by "the angle" better than any single component.
   */
  fun deviationDegrees(from: PopopxAttitude): Double {
    val pitch = wrappedDegrees(pitchDegrees - from.pitchDegrees)
    val roll = wrappedDegrees(rollDegrees - from.rollDegrees)
    return sqrt(pitch * pitch + roll * roll)
  }
}

/**
 * The behaviour criteria (`PopopxBehaviorGuard.swift:193-336`). All constants carry iOS's exact values and
 * meanings; the header note there derives each one, and those derivations are the reason none of them are
 * tunable "to taste" here.
 */
object PopopxBehaviorCriteria {
  const val DEFAULT_ANGLE_LIMIT_DEGREES: Double = 45.0
  const val MINIMUM_ANGLE_LIMIT_DEGREES: Double = 15.0
  const val MAXIMUM_ANGLE_LIMIT_DEGREES: Double = 75.0

  /** The deviation must persist this long to count as "suspected"; an instantaneous 45° is just a posture change. */
  const val MINIMUM_SUSTAINED_SECONDS: Double = 6.0

  /** Hysteresis: one tremble of the hand must not reset the persistence timer to zero. */
  const val RELEASE_FACTOR: Double = 0.85

  /** The baseline stops learning once the deviation exceeds `threshold × this`; a thief must not be learned as the owner. */
  const val BASELINE_FREEZE_FACTOR: Double = 0.6

  /** Below the threshold, evidence is still banked and shown as "watching". */
  const val APPROACHING_FACTOR: Double = 0.6

  /** Half-life = ln2 / α frames ≈ 173 frames ≈ 8.7 s: slower than one posture change, faster than a day's drift. */
  const val BASELINE_ALPHA: Double = 0.004

  /** Touch-radius EMA: "the feel from about four events ago still carries half the weight". */
  const val RADIUS_ALPHA: Double = 0.25

  /** Self-heal: steady large deviation + zero abnormal touches for this long moves the baseline to the current posture. */
  const val RELEARN_HOLD_SECONDS: Double = 45.0
  const val RELEARN_DRIFT_DEGREES: Double = 2.0

  /** Irregular touching: 4 times in 2 seconds is 2 Hz of erratic tapping, which a human browsing chats does not do. */
  const val IRREGULAR_TOUCH_WINDOW: Double = 2.0
  const val MINIMUM_IRREGULAR_TOUCHES: Int = 4

  /** Relative criterion (gloves and wet hands enlarge everything, hence the baseline). */
  const val RADIUS_ANOMALY_FACTOR: Double = 1.6

  /** Hard fallback that does not look at the baseline at all (palm heel, thigh, pocket lining). */
  const val MINIMUM_RADIUS_ANOMALY_POINTS: Double = 9.5

  /** Above this a thing is not treated as a finger and takes no part in learning. */
  const val MAXIMUM_PLAUSIBLE_RADIUS_POINTS: Double = 20.0

  /** Shaking / hands-off thresholds: they only escalate to "watching", never raise a lock on their own. */
  const val SHAKE_G: Double = 1.6
  const val STILL_G: Double = 0.08
  const val RESUME_G: Double = 0.35
  const val HAND_OFF_STILL_SECONDS: Double = 4.0
  const val ARM_HOLD_SECONDS: Double = 25.0

  /** The window the sustained duration is counted backwards through (20 Hz × 13 s, memory-capped). */
  const val TREND_SECONDS: Double = 13.0
  const val MAX_TREND_SAMPLES: Int = 260

  /**
   * NaN / negative / a corrupted archive all become usable thresholds through this one path, rather than
   * letting a 0 threshold turn the feature into "locking all the time".
   */
  fun sanitize(degrees: Double): Double {
    if (!degrees.isFinite()) return DEFAULT_ANGLE_LIMIT_DEGREES
    return min(max(degrees, MINIMUM_ANGLE_LIMIT_DEGREES), MAXIMUM_ANGLE_LIMIT_DEGREES)
  }

  /** The three-axis combined magnitude, for a `userAcceleration`-style reading (gravity subtracted). */
  fun magnitude(x: Double, y: Double, z: Double): Double = sqrt(x * x + y * y + z * z)

  /**
   * Counts the seconds of "the tilt stayed continuously above the threshold" backwards from the newest frame.
   *
   * This is the **only** algorithm for the sustained duration: the live stream, the 1 Hz heartbeat and the
   * drill share it, so there is no "it triggers in the drill but not on a real device". It assumes uniform
   * sampling (20 Hz) and a buffer of consecutive frames; counting backwards through the array (rather than
   * accumulating on its own) means a frame gap only leaves the duration unchanged or lowers it.
   */
  fun trailingSustainedSeconds(deviations: List<Double>, sampleInterval: Double, limit: Double): Double {
    if (deviations.isEmpty() || sampleInterval <= 0 || limit <= 0) return 0.0
    val release = limit * RELEASE_FACTOR
    var cursor = deviations.size - 1
    var overLimitSamples = 0
    while (cursor >= 0) {
      val value = deviations[cursor]
      if (value > limit) {
        overLimitSamples += 1
        cursor -= 1
        continue
      }
      // The hysteresis band: not a break, and not added to the duration either.
      if (value > release) {
        cursor -= 1
        continue
      }
      // A real fall-back (NaN takes this road too; a bad sample only makes the criterion more conservative).
      break
    }
    return overLimitSamples * sampleInterval
  }

  /**
   * The decision itself: scalars in, one tier out, zero side effects.
   *
   * Monotonicity: raising `angleLimit` only makes the conclusion lighter; lengthening `sustainedSeconds` or
   * `irregularTouches` only makes it heavier.
   */
  fun evaluate(
    deviationDegrees: Double,
    sustainedSeconds: Double,
    irregularTouches: Int,
    angleLimit: Double,
  ): PopopxSuspicion {
    if (!deviationDegrees.isFinite() || deviationDegrees <= 0) {
      // No angle evidence: erratic touching alone yields at most "watching".
      return if (irregularTouches >= MINIMUM_IRREGULAR_TOUCHES) PopopxSuspicion.Watching else PopopxSuspicion.Calm
    }
    val limit = sanitize(angleLimit)
    val noisy = irregularTouches >= MINIMUM_IRREGULAR_TOUCHES
    val over = deviationDegrees > limit
    val sustained = over && sustainedSeconds >= MINIMUM_SUSTAINED_SECONDS
    if (sustained && noisy) return PopopxSuspicion.Suspicious
    // Long enough but touching normally: most likely the owner changed posture, so only observe.
    if (sustained) return PopopxSuspicion.Watching
    if (over || noisy || deviationDegrees >= limit * APPROACHING_FACTOR) return PopopxSuspicion.Watching
    return PopopxSuspicion.Calm
  }
}
