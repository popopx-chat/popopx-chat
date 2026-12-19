package chat.popopx.common.antitheft

import chat.popopx.common.platform.settings
import com.russhwolf.settings.Settings

/**
 * The eleven preference keys the anti-theft feature owns, and the one sweep that removes them.
 *
 * Mirrors `POPOPX_ANTI_THEFT_DEFAULT_KEYS` and `PopopxAntiTheftSwitches.eraseAllTraces()`
 * (`PopopxDuressAuthManager.swift:976-990`). The key strings are iOS's own spellings because they are the
 * audit surface this parity round is measured against — a renamed key would make the two platforms
 * incomparable in exactly the place where "no trace left" is the promise.
 *
 * The defaults are deliberately asymmetric, and that asymmetry is the whole reason this object exists
 * rather than `getBoolean(KEY, false)` calls scattered through the readers:
 * - `antiTheftEnabled`, `antiTheftBehaviorEnabled`, `antiTheftTenStrikeWipe`, `antiTheftDecoyEnabled` are
 *   **off when absent**: each of them carries a misjudgement cost, and a wiped or fresh device must not
 *   arm a feature its owner never switched on;
 * - `antiTheftInstantBackgroundLock`, `antiTheftDuressEnabled`, `antiTheftBiometricsEnabled` are **on when
 *   absent**: they carry no misjudgement cost, and the duress/biometrics defaults only say "the feature is
 *   available", not "a code exists";
 * - `antiTheftSensitivity` defaults to `medium`, `antiTheftInactivitySeconds` to 180 and
 *   `antiTheftAngleLimitDegrees` to 45 — the middle of each range, matching the iOS initialisers.
 */
object PopopxAntiTheftState {
  const val KEY_ENABLED: String = "antiTheftEnabled"
  const val KEY_SENSITIVITY: String = "antiTheftSensitivity"
  const val KEY_INACTIVITY_SECONDS: String = "antiTheftInactivitySeconds"
  const val KEY_INSTANT_BACKGROUND_LOCK: String = "antiTheftInstantBackgroundLock"
  const val KEY_BEHAVIOR_ENABLED: String = "antiTheftBehaviorEnabled"
  const val KEY_ANGLE_LIMIT_DEGREES: String = "antiTheftAngleLimitDegrees"
  const val KEY_DURESS_ENABLED: String = "antiTheftDuressEnabled"
  const val KEY_BIOMETRICS_ENABLED: String = "antiTheftBiometricsEnabled"
  const val KEY_TEN_STRIKE_WIPE: String = "antiTheftTenStrikeWipe"
  const val KEY_RETENTION_STRATEGY: String = "antiTheftRetentionStrategy"
  const val KEY_DECOY_ENABLED: String = "antiTheftDecoyEnabled"

  /** The order iOS lists them in (`POPOPX_ANTI_THEFT_DEFAULT_KEYS`); the sweep iterates exactly this list. */
  val DEFAULT_KEYS: List<String> = listOf(
    KEY_ENABLED,
    KEY_SENSITIVITY,
    KEY_INACTIVITY_SECONDS,
    KEY_INSTANT_BACKGROUND_LOCK,
    KEY_BEHAVIOR_ENABLED,
    KEY_ANGLE_LIMIT_DEGREES,
    KEY_DURESS_ENABLED,
    KEY_BIOMETRICS_ENABLED,
    KEY_TEN_STRIKE_WIPE,
    KEY_RETENTION_STRATEGY,
    KEY_DECOY_ENABLED,
  )

  const val DEFAULT_SENSITIVITY: String = "medium"
  const val DEFAULT_INACTIVITY_SECONDS: Int = 180
  const val DEFAULT_ANGLE_LIMIT_DEGREES: Double = PopopxBehaviorCriteria.DEFAULT_ANGLE_LIMIT_DEGREES

  // Plain readers/writers with the Settings handle injectable, the same convention as the manager's own
  // `defaults` parameter: a unit test asserts a default without initialising the production preference file.

  fun enabled(defaults: Settings = settings): Boolean = defaults.getBoolean(KEY_ENABLED, false)
  fun setEnabled(value: Boolean, defaults: Settings = settings) = defaults.putBoolean(KEY_ENABLED, value)

  fun sensitivity(defaults: Settings = settings): PopopxMotionSensitivity =
    PopopxMotionSensitivity.fromStored(defaults.getStringOrNull(KEY_SENSITIVITY))
  fun setSensitivity(value: PopopxMotionSensitivity, defaults: Settings = settings) =
    defaults.putString(KEY_SENSITIVITY, value.wireValue)

  fun inactivitySeconds(defaults: Settings = settings): Int =
    defaults.getIntOrNull(KEY_INACTIVITY_SECONDS) ?: DEFAULT_INACTIVITY_SECONDS
  fun setInactivitySeconds(value: Int, defaults: Settings = settings) =
    defaults.putInt(KEY_INACTIVITY_SECONDS, value)

  fun instantBackgroundLock(defaults: Settings = settings): Boolean =
    defaults.getBooleanOrNull(KEY_INSTANT_BACKGROUND_LOCK) ?: true
  fun setInstantBackgroundLock(value: Boolean, defaults: Settings = settings) =
    defaults.putBoolean(KEY_INSTANT_BACKGROUND_LOCK, value)

  fun behaviorEnabled(defaults: Settings = settings): Boolean = defaults.getBoolean(KEY_BEHAVIOR_ENABLED, false)
  fun setBehaviorEnabled(value: Boolean, defaults: Settings = settings) =
    defaults.putBoolean(KEY_BEHAVIOR_ENABLED, value)

  fun angleLimitDegrees(defaults: Settings = settings): Double =
    defaults.getDoubleOrNull(KEY_ANGLE_LIMIT_DEGREES) ?: DEFAULT_ANGLE_LIMIT_DEGREES
  fun setAngleLimitDegrees(value: Double, defaults: Settings = settings) =
    defaults.putDouble(KEY_ANGLE_LIMIT_DEGREES, value)

  /**
   * The duress switch is read with the same "absent means true" rule the manager has always used. The
   * manager keeps its own cached property (its setters delete the duress record when switched off), so this
   * reader exists for the state sweep's audit list rather than as a second source of truth.
   */
  fun duressEnabled(defaults: Settings = settings): Boolean =
    defaults.getBooleanOrNull(KEY_DURESS_ENABLED) ?: true

  fun biometricsEnabled(defaults: Settings = settings): Boolean =
    defaults.getBooleanOrNull(KEY_BIOMETRICS_ENABLED) ?: true

  fun wipeOnTenthFailure(defaults: Settings = settings): Boolean =
    defaults.getBoolean(KEY_TEN_STRIKE_WIPE, false)

  /** The retention strategy travels as a JSON string; its decode lives in [PopopxDuressRetentionStrategy]. */
  fun retentionStrategyRaw(defaults: Settings = settings): String? =
    defaults.getStringOrNull(KEY_RETENTION_STRATEGY)

  fun setRetentionStrategyRaw(value: String, defaults: Settings = settings) =
    defaults.putString(KEY_RETENTION_STRATEGY, value)

  fun decoyEnabled(defaults: Settings = settings): Boolean = defaults.getBoolean(KEY_DECOY_ENABLED, false)

  /**
   * The one sweep, in the one order that works: flip the two runtime switches off **first**, then remove
   * the keys.
   *
   * The order is load-bearing exactly as iOS spells it out (`PopopxDuressAuthManager.swift:980-984`): the
   * guards' `enabled` setters write their value back to the preference file, so deleting first and flipping
   * second would write the just-deleted key back by hand and leave behind precisely the trace this sweep
   * exists to remove.
   */
  fun eraseAllTraces(defaults: Settings = settings) {
    PopopxAntiTheftMotionGuard.shared.enabled = false
    PopopxBehaviorGuard.shared.enabled = false
    for (key in DEFAULT_KEYS) defaults.remove(key)
  }
}
