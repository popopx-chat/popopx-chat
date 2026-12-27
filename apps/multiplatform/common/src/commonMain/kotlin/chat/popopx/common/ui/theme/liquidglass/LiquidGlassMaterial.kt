package chat.popopx.common.ui.theme.liquidglass

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.isInDarkTheme

/** The two Liquid Glass materials: a clearer veil and a denser frosted pane. */
enum class LiquidGlassMaterial {
  Clear,
  Frosted,
}

/** Resolved paint values for one material in the current light/dark theme. */
@Immutable
data class LiquidGlassSpec(
  val material: LiquidGlassMaterial,
  val dark: Boolean,
  val fill: Color,
  val fallback: Color,
  val blur: Dp,
  val rimShine: Float,
  val edge: Color,
  val shadow: Color,
  val sheenTop: Float,
  val sheenBottom: Float,
  val dispersion: Float,
) {
  /** Dense base for surfaces that cannot blur what is behind them (dialogs, sheets). */
  val opaqueFill: Color get() = fill.compositeOver(fallback)
}

@Composable
fun LiquidGlassMaterial.spec(tint: Color? = null, darkOverride: Boolean? = null): LiquidGlassSpec {
  val themeDark = isInDarkTheme()
  val dark = darkOverride ?: themeDark
  val surface = when {
    dark == themeDark -> PopopxSurface
    dark -> Color(0xFF1C1C1E)
    else -> Color.White
  }
  val brand = tint ?: PopopxBrand
  return remember(this, dark, surface, brand) {
    if (!dark) {
      when (this) {
        LiquidGlassMaterial.Clear -> LiquidGlassSpec(
          material = this,
          dark = false,
          fill = Color.White.copy(alpha = 0.18f),
          fallback = surface.copy(alpha = 0.74f),
          blur = 20.dp,
          rimShine = 0.46f,
          edge = Color.White.copy(alpha = 0.44f),
          shadow = Color(red = 25f / 255f, green = 25f / 255f, blue = 35f / 255f, alpha = 0.11f),
          sheenTop = 0.34f,
          sheenBottom = 0.03f,
          dispersion = 0.22f,
        )
        LiquidGlassMaterial.Frosted -> LiquidGlassSpec(
          material = this,
          dark = false,
          fill = Color.White.copy(alpha = 0.64f),
          fallback = surface.copy(alpha = 0.90f),
          blur = 24.dp,
          rimShine = 0.36f,
          edge = Color.Black.copy(alpha = 0.08f),
          shadow = Color(red = 25f / 255f, green = 25f / 255f, blue = 35f / 255f, alpha = 0.14f),
          sheenTop = 0.26f,
          sheenBottom = 0.04f,
          dispersion = 0.0f,
        )
      }
    } else {
      when (this) {
        LiquidGlassMaterial.Clear -> LiquidGlassSpec(
          material = this,
          dark = true,
          fill = Color.White.copy(alpha = 0.09f),
          fallback = surface.copy(alpha = 0.72f),
          blur = 20.dp,
          rimShine = 0.24f,
          edge = Color.White.copy(alpha = 0.16f),
          shadow = Color.Black.copy(alpha = 0.34f),
          sheenTop = 0.20f,
          sheenBottom = 0.02f,
          dispersion = 0.26f,
        )
        LiquidGlassMaterial.Frosted -> LiquidGlassSpec(
          material = this,
          dark = true,
          fill = Color(0xFF28282C).copy(alpha = 0.66f).compositeOver(brand.copy(alpha = 0.02f)),
          fallback = surface.copy(alpha = 0.94f),
          blur = 24.dp,
          rimShine = 0.26f,
          edge = Color.White.copy(alpha = 0.10f),
          shadow = Color.Black.copy(alpha = 0.38f),
          sheenTop = 0.16f,
          sheenBottom = 0.02f,
          dispersion = 0.0f,
        )
      }
    }
  }
}

/** Backdrop blur (RenderEffect) is available from Android 12 / API 31. */
expect fun liquidGlassRealtimeSupported(): Boolean

/** AGSL RuntimeShader edge refraction is available from Android 13 / API 33. */
expect fun liquidGlassShaderSupported(): Boolean

/**
 * Builds the AGSL specular/refraction rim brush for a pane of [width] x [height] px. Returns null
 * below API 33, where the caller falls back to the gradient-rim path.
 */
expect fun liquidGlassEdgeBrush(
  width: Float,
  height: Float,
  cornerRadius: Float,
  shine: Float,
  dispersion: Float,
  dark: Boolean,
): ShaderBrush?
