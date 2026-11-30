package chat.popopx.common.views.helpers

import chat.popopx.common.helpers.openAppSettingsInSystem
import chat.popopx.common.platform.androidAppContext

actual fun openSystemAppSettings() = androidAppContext.openAppSettingsInSystem()
