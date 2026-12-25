package chat.popopx.common.secure

import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*

/**
 * The front-camera watch of the top-secret window, ported from
 * `apps/ios/Shared/Features/SecureEphemeral/PopopxCameraGuardEngine.swift`. The seam follows
 * `PopopxAntiTheftPlatform`: the pure contract lives here, the device half lives in `androidMain` and is
 * installed at app start. Nothing installs a source on desktop, so [PopopxCameraGuardPlatform.source] stays
 * null there and the viewer shows no note — which is the truthful state ("no camera watch on this platform"),
 * not a silent failure.
 *
 * What the iOS file promises and this port keeps:
 * - the camera lifecycle is strictly equal to the window lifecycle: start when reading begins, stop on
 *   interrupt/burn/dispose, deterministic teardown order;
 * - alerts are the engine's whole output — the window decides to mask and interrupt, the engine never
 *   destroys or locks anything by itself;
 * - the three judgements are exactly the iOS ones: a second face, no face for the primary-viewer grace,
 *   and a lens-glare hot spot. Face counting cannot separate "the owner walked away" from "someone else
 *   sits there", so the copy says "the device owner left the view" and never claims recognition.
 *
 * Android-side deviations, named instead of papered over (they are in the delivery report as well):
 * - **No object detection.** iOS runs a hand-imported CoreML model for phone/camera detection; importing
 *   an ML runtime would break the FOSS-flavor purity the build gates enforce, so that tier does not exist
 *   here and [PopopxCameraGuardSource.startupNote] says so instead of pretending it runs. The iOS file
 *   treats a missing model as this same degraded state.
 * - **Permission state**: Android cannot distinguish "never asked" from "denied with don't-ask-again"
 *   without an Activity-bound rationale probe, so both report [PopopxCameraGuardFailure.PERMISSION_DENIED]
 *   when the camera permission is not granted. The engine never raises the system permission prompt
 *   itself — the iOS reason ("do not interrupt the user at the moment they should least be interrupted")
 *   applies unchanged.
 */
enum class PopopxCameraGuardAlert {
  /** Two or more faces in one frame (`secondaryFaceCount = 2`, same as iOS). */
  SECONDARY_FACE,

  /** No face for `primaryViewerGrace` (0.5 s) after one had been visible; reported once per absence. */
  PRIMARY_VIEWER_LOST,

  /** A specular hot spot judged by [PopopxGlareDetector] — a lens pointed at this screen. */
  LENS_GLARE;

  /** The interrupt overlay's title; same sentences as `PopopxSecurityAlert.reasonText` on iOS. */
  fun reasonText(): String = generalGetString(
    when (this) {
      SECONDARY_FACE -> MR.strings.popopx_secure_alert_second_face
      PRIMARY_VIEWER_LOST -> MR.strings.popopx_secure_alert_viewer_left
      LENS_GLARE -> MR.strings.popopx_secure_alert_glare
    }
  )
}

/** Why the watch could not start; `reasonText` is shown verbatim — never "I tapped and nothing happened". */
enum class PopopxCameraGuardFailure {
  PERMISSION_NOT_DETERMINED,
  PERMISSION_DENIED,
  NO_FRONT_CAMERA,
  SESSION_UNAVAILABLE,
  NOT_REQUIRED;

  fun reasonText(): String = generalGetString(
    when (this) {
      PERMISSION_NOT_DETERMINED -> MR.strings.popopx_secure_guard_permission_not_determined
      PERMISSION_DENIED -> MR.strings.popopx_secure_guard_permission_denied
      NO_FRONT_CAMERA -> MR.strings.popopx_secure_guard_no_front_camera
      SESSION_UNAVAILABLE -> MR.strings.popopx_secure_guard_session_unavailable
      NOT_REQUIRED -> MR.strings.popopx_secure_guard_not_required
    }
  )
}

interface PopopxCameraGuardSource {
  /**
   * A one-sentence note on the guard state when something is degraded (`startupNote` on iOS), or null when
   * every path the platform has is running. Read after [start]; constant for the session's lifetime.
   */
  val startupNote: String?

  /**
   * Start the watch. Idempotent while running. Exactly one of the callbacks is used: a failure is delivered
   * once on the main thread instead of a session, and alerts arrive on the main thread only.
   */
  fun start(onAlert: (PopopxCameraGuardAlert) -> Unit, onFailure: (PopopxCameraGuardFailure) -> Unit)

  /** Stop and release deterministically; safe to call when not running. Main thread. */
  fun stop()
}

object PopopxCameraGuardPlatform {
  /** Installed by `PopopxCameraGuardAndroid.install(context)` in `PopopxApp.onCreate`. Null = not installed. */
  var source: PopopxCameraGuardSource? = null

  /**
   * The degraded-state note for a guard without the object-detection tier. Resolved here in commonMain — the
   * Android half also reads it, and one resolver keeps the sentence in the moko string table rather than
   * duplicating it as a Kotlin literal in a platform source set.
   */
  fun noObjectDetectionNote(): String =
    generalGetString(MR.strings.popopx_secure_guard_no_object_detection)
}
