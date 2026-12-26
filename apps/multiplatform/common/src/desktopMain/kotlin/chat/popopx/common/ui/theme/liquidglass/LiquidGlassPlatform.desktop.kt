package chat.popopx.common.ui.theme.liquidglass

import androidx.compose.ui.graphics.ShaderBrush

actual fun liquidGlassRealtimeSupported(): Boolean = false

actual fun liquidGlassShaderSupported(): Boolean = false

actual fun liquidGlassEdgeBrush(
  width: Float,
  height: Float,
  cornerRadius: Float,
  shine: Float,
  dispersion: Float,
  dark: Boolean,
): ShaderBrush? = null
