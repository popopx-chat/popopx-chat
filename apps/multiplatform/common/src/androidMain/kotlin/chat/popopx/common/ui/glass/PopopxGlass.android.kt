package chat.popopx.common.ui.glass

import android.os.Build

/** RenderEffect backdrop blur exists from Android 12 (API 31); below it glass uses the frost. */
actual fun popopxGlassRealtimeSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
