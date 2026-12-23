package chat.popopx.common.mesh

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import chat.popopx.common.views.helpers.PopopxGuidanceKind
import chat.popopx.common.views.helpers.showGuidance
import kotlinx.coroutines.launch

/**
 * Why the mesh radio cannot serve yet. [READY] is the only value that lets the fuse be switched on; every
 * other value is a device setup step the user can perform, not an error, and each has one system page
 * that fixes it.
 */
enum class PopopxRadioReadiness {
  READY,

  /** A runtime permission the radio needs was not granted (and the system dialog has now been asked). */
  PERMISSIONS_MISSING,

  /**
   * The system Location-services switch is off. Scanning is only trusted with it on at every supported API
   * level: the manifest does not claim `neverForLocation`, so Android 12+ keeps the location coupling.
   */
  LOCATION_SERVICES_OFF,

  /** The adapter itself is off; the app cannot flip it, only ask. */
  BLUETOOTH_OFF,
}

/**
 * The pre-flight checks in front of the master switch.
 *
 * The transport only reads permissions when it starts (`PopopxBLETransport.android.kt`), on purpose: a
 * permission prompt on a duty-cycle timer would be asking on its own schedule. That makes requesting the
 * grants the UI's job, and this is that job in one place, so the three ways the fuse can be turned on
 * (room button, panel switch, nearby card) cannot disagree about what "turn on" means.
 *
 * Android asks with the system dialog and checks the Location-services switch; the desktop build has no
 * radio and answers [PopopxRadioReadiness.READY] so the shared UI stays compilable.
 */
interface PopopxMeshRadioGate {
  /** Requests whatever is missing and suspends until the system dialogs are answered. */
  suspend fun ensureReady(): PopopxRadioReadiness

  /** The system's Location-services page (the switch a scan needs on every supported level). */
  fun openLocationServices()

  /** The system's Bluetooth page — on Android this is the "turn Bluetooth on?" request. */
  fun openBluetoothSwitch()
}

@Composable
expect fun rememberPopopxMeshRadioGate(): PopopxMeshRadioGate

/**
 * "Turn the mesh on", as every switch in the app means it: the radio pre-flight first, then the fuse.
 * Screens call the returned lambda instead of `PopopxMeshKillSwitch.setEnabled(true)` so that a denial,
 * an off Location switch or an off adapter always ends in the one guidance dialog that can fix it, and
 * a granted permission always reaches a freshly started transport. Turning *off* never needs this.
 */
@Composable
fun rememberPopopxMeshTurnOn(fuse: PopopxMeshKillSwitch = PopopxMeshKillSwitch.shared): () -> Unit {
  val gate = rememberPopopxMeshRadioGate()
  val scope = rememberCoroutineScope()
  return remember(gate, fuse) {
    {
      scope.launch {
        when (gate.ensureReady()) {
          PopopxRadioReadiness.READY -> fuse.enableRequested()
          PopopxRadioReadiness.PERMISSIONS_MISSING -> showGuidance(PopopxGuidanceKind.BLUETOOTH_UNAUTHORIZED)
          PopopxRadioReadiness.LOCATION_SERVICES_OFF ->
            showGuidance(PopopxGuidanceKind.LOCATION_SERVICES_OFF, onConfirm = { gate.openLocationServices() })
          PopopxRadioReadiness.BLUETOOTH_OFF ->
            showGuidance(PopopxGuidanceKind.BLUETOOTH_OFF, onConfirm = { gate.openBluetoothSwitch() })
        }
      }
    }
  }
}

/**
 * Brings the default-on mesh up once onboarding is finished. An absent switch key means the fuse is on,
 * but the transport reads permissions only in `start`, so an engine that mounted while a grant was
 * missing stays blind with no adapter receiver. Ask for the missing grants once, then re-mount the
 * engine so the receiver is registered and the radio follows the system Bluetooth switch. An explicit
 * user-off is left alone.
 */
@Composable
fun PopopxMeshAutoEnableEffect(
  enabled: Boolean,
  fuse: PopopxMeshKillSwitch = PopopxMeshKillSwitch.shared,
) {
  val gate = rememberPopopxMeshRadioGate()
  LaunchedEffect(enabled, gate, fuse) {
    if (!enabled || !fuse.isEnabled.value) return@LaunchedEffect
    if (gate.ensureReady() == PopopxRadioReadiness.PERMISSIONS_MISSING) return@LaunchedEffect
    if (!fuse.isEnabled.value) return@LaunchedEffect
    val engine = fuse.engine()
    if (engine != null &&
      engine.bluetoothState != PopopxBluetoothState.UNAUTHORIZED &&
      engine.bluetoothState != PopopxBluetoothState.UNKNOWN
    ) {
      return@LaunchedEffect
    }
    fuse.enableRequested()
  }
}
