package chat.popopx.common.views.helpers

import chat.popopx.res.*
import dev.icerock.moko.resources.StringResource

/**
 * The prerequisite that a feature needs before it can work, and the words that lead the user to
 * the switch that turns it on.
 *
 * This is not an error: the feature and the data are fine, the device is just not set up yet.
 * Every kind therefore ends with one action - "open settings" - and never with a bare OK, which
 * would only tell the user that something is wrong.
 */
enum class PopopxGuidanceKind(
  val title: StringResource,
  val body: StringResource,
  val action: StringResource,
) {
  BIOMETRICS_UNAVAILABLE(
    MR.strings.auth_unavailable,
    MR.strings.auth_device_authentication_is_not_enabled_you_can_turn_on_in_settings_once_enabled,
    MR.strings.permissions_open_settings,
  ),
  PASSCODE_NOT_SET(
    MR.strings.lock_not_enabled,
    MR.strings.you_can_turn_on_lock,
    MR.strings.permissions_open_settings,
  ),
  BLUETOOTH_UNAUTHORIZED(
    MR.strings.status_bluetooth_not_allowed,
    MR.strings.cabin_settings_radio_unauthorized,
    MR.strings.permissions_open_settings,
  ),
  BLUETOOTH_OFF(
    MR.strings.status_bluetooth_off,
    MR.strings.cabin_settings_radio_off,
    MR.strings.permissions_open_settings,
  ),
  LOCATION_SERVICES_OFF(
    MR.strings.cabin_radio_location_off_title,
    MR.strings.cabin_radio_location_off_body,
    MR.strings.permissions_open_settings,
  ),
}

/** Shows the guidance dialog for [kind]; its only button lands on the system page that fixes it. */
fun showGuidance(kind: PopopxGuidanceKind, onConfirm: () -> Unit = { openSystemAppSettings() }) {
  AlertManager.shared.showAlertMsg(
    title = generalGetString(kind.title),
    text = generalGetString(kind.body),
    confirmText = generalGetString(kind.action),
    onConfirm = onConfirm,
  )
}

/** The platform half: the app's own page in the system settings. A no-op where there is no such page. */
expect fun openSystemAppSettings()
