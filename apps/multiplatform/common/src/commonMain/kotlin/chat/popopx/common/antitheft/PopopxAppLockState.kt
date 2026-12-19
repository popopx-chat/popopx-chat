package chat.popopx.common.antitheft

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Why the app locked, one case per detector plus the two manual roads.
 *
 * Mirrors the iOS enum (`PopopxAntiTheftMotionGuard.swift:99-107`). The copy attached to each case there is
 * localized there; here the UI maps cases to moko strings, so the enum stays pure. The distinction that
 * matters when reading the state machine: only [Behavior] and [Manual] are ever raised by the presence
 * guard ("forced re-authentication"), the other four come straight from sensors or lifecycle.
 */
enum class PopopxLockReason {
  /** Grab-and-drop: a spike over the spike threshold while the phone was previously in a calm hold. */
  Snatch,

  /** A sustained weightless stretch followed by an impact. */
  FreeFall,

  /** Grip posture + touch feel both broken (module 2). */
  Behavior,

  /** No touch for longer than the configured inactivity window. */
  Inactivity,

  /** The app went to the background with the instant-lock switch on. */
  Background,

  /** Locked manually (also: the presence guard's `denyAndLock`). */
  Manual,
}

/**
 * The app-wide lock state machine (`PopopxAntiTheftMotionGuard.swift:110-200`).
 *
 * The two derived properties carry the two different questions the UI asks, and they must stay separate:
 * - [coversContent] is what the overlay's host mounts on; it includes the silent duress flow, because the
 *   wipe screen must stay covered while the erasure runs;
 * - [showsLockUI] is what the panel renders; it **excludes** the silent flow, whose whole point is that the
 *   screen keeps breathing instead of showing a lock panel or any verdict.
 *
 * Every lock/unlock calls [PopopxAntiTheftMotionGuard.lockedDidChange] directly rather than letting the
 * sensors poll this object: iOS chose the same explicit call over cross-object observation
 * (`PopopxBehaviorGuard.swift:63-70` derives the reason), and the behavior guard keeps its own 1 Hz
 * heartbeat for the unlock edge because it must not be wired into this class.
 */
object PopopxAppLockState {
  var isLocked: Boolean by mutableStateOf(false)
    private set
  var reason: PopopxLockReason? by mutableStateOf(null)
    private set
  var lockedAtMillis: Long? by mutableStateOf(null)
    private set

  /** True from [beginDuressFlow] until [endDuressFlow]; never touches [coversContent]'s definition. */
  var duressSilentFlow: Boolean by mutableStateOf(false)
    private set

  var lastInteractionAtMillis: Long = System.currentTimeMillis()
    private set

  /** The overlay host's mount condition: covered whenever locked, silent flow included. */
  val coversContent: Boolean get() = isLocked

  /** The panel's own condition: locked but not silently self-destructing. */
  val showsLockUI: Boolean get() = isLocked && !duressSilentFlow

  /**
   * Idempotent when already locked: a second detector firing during the same lock must not overwrite the
   * reason the overlay will show (iOS guards the same way).
   */
  fun lock(reason: PopopxLockReason) {
    if (isLocked) return
    isLocked = true
    this.reason = reason
    lockedAtMillis = System.currentTimeMillis()
    PopopxAntiTheftMotionGuard.shared.lockedDidChange()
  }

  fun unlock() {
    isLocked = false
    reason = null
    lockedAtMillis = null
    duressSilentFlow = false
    noteInteraction()
    PopopxAntiTheftMotionGuard.shared.lockedDidChange()
  }

  /** Fed from every touch-down (the `PopopxTouchBeat` role on iOS). */
  fun noteInteraction() {
    lastInteractionAtMillis = System.currentTimeMillis()
  }

  /**
   * Non-reentrant, per iOS: a second duress submission while one flow is running must not start a second
   * erasure. False means "already running" and the caller keeps the verdict `.duress` silently.
   */
  fun beginDuressFlow(): Boolean {
    if (duressSilentFlow) return false
    duressSilentFlow = true
    return true
  }

  fun endDuressFlow() {
    duressSilentFlow = false
  }

  val idleSeconds: Double
    get() = ((System.currentTimeMillis() - lastInteractionAtMillis).coerceAtLeast(0L)) / 1000.0
}
