package chat.popopx.common.mesh

/**
 * Which runtime permissions and system switches the BLE mesh radio needs, as pure data so desktop tests can
 * pin every supported API level.
 *
 * The manifest deliberately does not claim `neverForLocation` on `BLUETOOTH_SCAN` (learning nearby devices is
 * the mesh's purpose, and that flag declares the opposite), so from Android 12 the platform still withholds
 * scan results until `ACCESS_FINE_LOCATION` is granted. Android 12 also refuses to show the dialog for fine
 * location alone: fine and coarse are requested as a pair.
 */
object PopopxMeshPermissionPolicy {
  const val BLUETOOTH_SCAN = "android.permission.BLUETOOTH_SCAN"
  const val BLUETOOTH_ADVERTISE = "android.permission.BLUETOOTH_ADVERTISE"
  const val BLUETOOTH_CONNECT = "android.permission.BLUETOOTH_CONNECT"
  const val ACCESS_FINE_LOCATION = "android.permission.ACCESS_FINE_LOCATION"
  const val ACCESS_COARSE_LOCATION = "android.permission.ACCESS_COARSE_LOCATION"

  /** The lowest API level the app ships to; every level from here on needs the Location-services gate. */
  const val MIN_SUPPORTED_API = 26

  /**
   * What the system dialog should ask for. Fine and coarse location travel together because Android 12+
   * system dialogs pair them; asking for fine alone is answered with no dialog at all on some builds.
   */
  fun runtimeGrantRequests(apiLevel: Int): List<String> =
    if (apiLevel >= 31) {
      listOf(BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE, BLUETOOTH_CONNECT, ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION)
    } else {
      listOf(ACCESS_FINE_LOCATION)
    }

  /**
   * What the transport checks before it may scan or advertise. Coarse location is requested but never checked:
   * the platform keys scan-result delivery to fine, and requiring the pair would report "unauthorized" after a
   * user granted fine but declined the approximate tier.
   */
  fun radioRequirements(apiLevel: Int): List<String> =
    if (apiLevel >= 31) {
      listOf(BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE, BLUETOOTH_CONNECT, ACCESS_FINE_LOCATION)
    } else {
      listOf(ACCESS_FINE_LOCATION)
    }

  /**
   * Whether the Location-services switch gates scanning at this level. It does at or below 30 by platform
   * rule; from 31 the manifest's no-`neverForLocation` stance keeps the coupling, and whether a given OEM
   * build filters results silently with the switch off is invisible from here — so the gate answers the same
   * way on every supported level instead of guessing per build.
   */
  fun scanNeedsLocationServices(apiLevel: Int): Boolean = apiLevel >= MIN_SUPPORTED_API
}
