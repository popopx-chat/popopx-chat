package chat.popopx.common.secure

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * The two capture-side facts the security viewer reacts to, published by the host activity and consumed by
 * [PopopxSecureViewer]. iOS receives both from `UIApplication`/`UIScreen` notifications inside
 * `PopopxSecureWindowManager`; Android has no in-app broadcast for "a screenshot was taken", so:
 *
 * - [CAPTURE] comes from `Activity.registerScreenCaptureCallback` (API 34+). It fires for screenshots **and**
 *   for the moment screen recording starts; the system does not say which. iOS distinguishes
 *   `screenshotTaken` from `screenCaptured`, and both destroy, so one signal is enough here — the alert text
 *   uses the screenshot sentence because the system label names screenshots first.
 * - [LEFT_FOREGROUND] is published from `Activity.onStop` when the activity is not merely being recreated
 *   (`isChangingConfigurations`). On iOS this same fact arrives via `.didEnterBackgroundNotification`.
 *
 * A shared flow without replay on purpose: a signal published while no viewer is composed has no bounded
 * meaning (there is no plaintext to destroy), and the viewer's lifetime is exactly the window in which the
 * signal is actionable. `tryEmit` never suspends, so the activity callback stays synchronous; the buffer only
 * exists to survive a frame where the collector is momentarily busy.
 */
enum class PopopxSecureSignal {
  CAPTURE,
  LEFT_FOREGROUND,
}

object PopopxSecureSignals {
  private val mutable = MutableSharedFlow<PopopxSecureSignal>(extraBufferCapacity = 16)
  val events: SharedFlow<PopopxSecureSignal> = mutable.asSharedFlow()

  fun publish(signal: PopopxSecureSignal) {
    mutable.tryEmit(signal)
  }
}
