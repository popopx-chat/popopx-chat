package chat.popopx.common.ui.glass

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.isInDarkTheme

/*
 * The Compose Liquid Glass material layer: the Android reading of the iOS 26 visual language, now
 * carrying the four Glisse tones (`0kzh/glisse` styles.css) as explicit tokens:
 *
 *   Clear     rgb(255 255 255 / 0.14)  (dark 0.12)   - a veil for busy content; no real blur
 *   Regular   rgb(255 255 255 / 0.60)  (dark rgb(40 40 40) / 0.62) - the workhorse glass
 *   Tinted    Regular stained with the caller's tint (Glisse mixes an 86% opaque accent because its
 *             tint is a chosen bar colour; a Popopx pill keeps its label legible by staining the
 *             wash instead - same material, lighter hand)
 *   Elevated  rgb(250 250 252 / 0.86)  (dark rgb(28 28 31) / 0.86) + the 12dp/40px drop shadow
 *
 * The rim is Glisse's specular recipe: a 1.22dp lit top edge (`--lg-rim-shine` 0.30 light /
 * 0.13 dark) over a 0.5px outer hairline (`--lg-edge` black 0.08 / white 0.08-0.13).
 *
 * Rules of the system (from the parity plan, section 4):
 *  - at most four blur-sampled surfaces on screen, never on long list rows, never nested;
 *  - the backdrop is captured once by the shell (`Modifier.popopxGlassBackdrop`) and each surface
 *    draws it translated to its own origin, so N surfaces cost one full-screen snapshot;
 *  - rows, bubbles and chips take the frost path (fill + rim, no backdrop sampling): translucent
 *    fills read as glass on every API level and cost nothing to scroll.
 *
 * The desktop tree keeps the stratum values it was baselined with (the surface-ladder rule in
 * ui/theme/Color.kt): `style()` answers the legacy numbers and the legacy diagonal rim whenever
 * the platform is not Android, so desktop snapshots stay byte-identical.
 */

enum class PopopxGlassTier {
  Clear,
  Regular,
  Tinted,
  Elevated,
}

/** The resolved numbers a surface draws with, one theme at a time. */
@Immutable
data class PopopxGlassStyle(
  val fill: Color,
  val fallback: Color,
  val blur: Dp,
  val rimShine: Float,
  val edge: Color,
  val shadow: Color,
  /** Legacy rim (desktop baselines) is a diagonal gradient with no outer hairline. */
  val topLitRim: Boolean,
) {
  /**
   * The glass wash settled on its own frost. For surfaces that cannot blur what is behind them
   * (bottom sheets, dialogs) the raw translucent fill would leave body text legible through the
   * glass; this keeps the tier's tone while restoring an opaque base.
   */
  val opaqueFill: Color get() = fill.compositeOver(fallback)
}

/**
 * Resolves a tier against the current theme. [tint] only colours the Tinted wash.
 */
@Composable
fun PopopxGlassTier.style(tint: Color = PopopxBrand): PopopxGlassStyle {
  val surface = PopopxSurface
  if (!appPlatform.isAndroid) {
    // The pre-Glisse strata, field for field: Bar/Status/Card/Sheet map onto the new names.
    return remember(this, surface) {
      when (this) {
        PopopxGlassTier.Regular -> PopopxGlassStyle(Color.White.copy(alpha = 0.06f), surface.copy(alpha = PopopxGlassFallbackAlpha), 24.dp, 0.35f, Color.Transparent, Color.Transparent, false)
        PopopxGlassTier.Clear -> PopopxGlassStyle(Color.White.copy(alpha = 0.08f), surface.copy(alpha = PopopxGlassFallbackAlpha), 16.dp, 0.28f, Color.Transparent, Color.Transparent, false)
        PopopxGlassTier.Tinted -> PopopxGlassStyle(Color.White.copy(alpha = 0.06f), surface.copy(alpha = PopopxGlassFallbackAlpha), 14.dp, 0.30f, Color.Transparent, Color.Transparent, false)
        PopopxGlassTier.Elevated -> PopopxGlassStyle(Color.White.copy(alpha = 0.10f), surface.copy(alpha = PopopxGlassFallbackAlpha), 20.dp, 0.32f, Color.Transparent, Color.Transparent, false)
      }
    }
  }
  val dark = isInDarkTheme()
  return remember(this, dark, tint, surface) {
    val shine = if (dark) 0.13f else 0.30f
    val edge = if (dark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.08f)
    val shadow = if (dark) Color.Black.copy(alpha = 0.38f) else Color(red = 25f / 255f, green = 25f / 255f, blue = 35f / 255f, alpha = 0.12f)
    when (this) {
      PopopxGlassTier.Clear -> PopopxGlassStyle(
        fill = Color.White.copy(alpha = if (dark) 0.12f else 0.14f),
        fallback = surface.copy(alpha = 0.86f),
        blur = 0.5.dp,
        rimShine = shine,
        edge = edge,
        shadow = Color.Transparent,
        topLitRim = true,
      )
      PopopxGlassTier.Regular -> PopopxGlassStyle(
        fill = if (dark) Color(0xFF282828).copy(alpha = 0.62f) else Color.White.copy(alpha = 0.60f),
        fallback = surface.copy(alpha = 0.90f),
        blur = 16.dp,
        rimShine = shine,
        edge = edge,
        shadow = Color.Transparent,
        topLitRim = true,
      )
      PopopxGlassTier.Tinted -> PopopxGlassStyle(
        fill = tint.copy(alpha = if (dark) 0.16f else 0.12f).compositeOver(
          if (dark) Color(0xFF282828).copy(alpha = 0.62f) else Color.White.copy(alpha = 0.60f)
        ),
        fallback = surface.copy(alpha = 0.90f),
        blur = 16.dp,
        rimShine = shine,
        edge = edge,
        shadow = Color.Transparent,
        topLitRim = true,
      )
      PopopxGlassTier.Elevated -> PopopxGlassStyle(
        fill = if (dark) Color(0xFF1C1C1F).copy(alpha = 0.86f) else Color(0xFFFAFAFC).copy(alpha = 0.86f),
        fallback = surface.copy(alpha = 0.94f),
        blur = 20.dp,
        rimShine = shine,
        edge = if (dark) Color.White.copy(alpha = 0.13f) else edge,
        shadow = shadow,
        topLitRim = true,
      )
    }
  }
}

/** True when the platform can run a realtime RenderEffect backdrop blur (Android 12+). */
expect fun popopxGlassRealtimeSupported(): Boolean

/** The fill opacity of the pre-Glisse non-blur fallback (desktop baselines). */
const val PopopxGlassFallbackAlpha = 0.92f

/**
 * How much bottom room a tab page must leave at the end of its scroll content so the floating
 * glass tab bar cannot cover it. The provider adds the navigation-bar inset; the default of 0 is
 * what keeps the desktop tree byte-identical to its snapshot baselines.
 */
val LocalPopopxTabBarReserve = staticCompositionLocalOf { 0.dp }

/**
 * A Card-stratum glass card for the page-level surfaces (agent approvals, schedule negotiation,
 * eco service cards): the iOS card idiom `RoundedCornerShape(16)` in the Tinted material.
 *
 * Frost path by design, not by omission: page cards are drawn *inside* the pages subtree that
 * records the shell backdrop (`PopopxMainTabView`), so sampling that layer from within its own
 * recording pass is reentrant and would ghost the card into itself. The tab bar takes the
 * realtime path because it is drawn outside the recorded box; cards keep the dense frost + rim.
 */
@Composable
fun PopopxGlassCard(
  modifier: Modifier = Modifier,
  cornerRadius: Dp = 16.dp,
  content: @Composable BoxScope.() -> Unit,
) {
  PopopxGlassSurface(
    tier = PopopxGlassTier.Tinted,
    cornerRadius = cornerRadius,
    backdrop = null,
    backdropOrigin = Offset.Unspecified,
    modifier = modifier,
    content = content,
  )
}

/**
 * Records the composable's content into [layer] once per frame and draws the same pixels back, so
 * glass surfaces can sample what is under them. Disabled on the fallback path - there the shell
 * never pays for the snapshot.
 */
fun Modifier.popopxGlassBackdrop(layer: GraphicsLayer, enabled: Boolean): Modifier =
  if (!enabled) this
  else drawWithContent {
    layer.record { this@drawWithContent.drawContent() }
    drawLayer(layer)
  }

/**
 * A floating translucent stratum. [backdrop] is the shell's recorded layer and [backdropOrigin]
 * its position in the window; the surface draws that layer offset by its own window position, so
 * the pixels behind the surface appear blurred through it. Without realtime blur (or before the
 * first layout pass) it falls back to a dense frost plus the same specular rim.
 */
@Composable
fun PopopxGlassSurface(
  tier: PopopxGlassTier,
  cornerRadius: Dp,
  backdrop: GraphicsLayer?,
  backdropOrigin: Offset,
  modifier: Modifier = Modifier,
  tint: Color = PopopxBrand,
  content: @Composable BoxScope.() -> Unit,
) {
  val style = tier.style(tint)
  val shape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }
  val realtime = backdrop != null && backdropOrigin.isSpecified && popopxGlassRealtimeSupported()
  var surfaceOrigin by remember { mutableStateOf(Offset.Unspecified) }
  // Soft diffuse layered shadow: two low-alpha shadows under the glass, Android only (desktop's
  // legacy style carries a transparent shadow, so its snapshots never see an extra draw).
  val shadowLayer = if (appPlatform.isAndroid && style.shadow.alpha > 0f) {
    Modifier
      .shadow(4.dp, shape, clip = false, ambientColor = style.shadow, spotColor = style.shadow)
      .shadow(16.dp, shape, clip = false, ambientColor = style.shadow, spotColor = style.shadow)
  } else Modifier
  Box(modifier.then(shadowLayer).clip(shape).onGloballyPositioned { surfaceOrigin = it.positionInRoot() }) {
    if (realtime) {
      Box(
        Modifier
          .matchParentSize()
          .graphicsLayer {
            renderEffect = BlurEffect(style.blur.toPx(), style.blur.toPx())
            clip = true
          }
          .drawBehind {
            if (surfaceOrigin.isSpecified) {
              // Layer coordinates are backdrop-local; this draw runs in surface-local space.
              translate(surfaceOrigin.x - backdropOrigin.x, surfaceOrigin.y - backdropOrigin.y) {
                drawLayer(backdrop!!)
              }
            }
          }
      )
    } else {
      Box(Modifier.matchParentSize().background(style.fallback))
    }
    Box(Modifier.matchParentSize().background(style.fill))
    Box(
      Modifier.matchParentSize().popopxGlassRim(
        cornerRadius = cornerRadius,
        shine = style.rimShine,
        edge = style.edge,
        topLit = style.topLitRim,
      )
    )
    content()
  }
}

/**
 * The specular rim: Glisse's lit top edge (`inset 0 1px 1px white`, RIM_WIDTH 1.22) over the outer
 * hairline. Drawn behind content; the fill stays under it.
 */
fun Modifier.popopxGlassRim(
  cornerRadius: Dp,
  shine: Float,
  edge: Color = Color.Transparent,
  topLit: Boolean = true,
): Modifier = drawBehind {
  popopxGlassRimRing(cornerRadius.toPx(), shine, edge, topLit)
}

/** The same ring drawn *over* content, for surfaces whose background is painted by someone else (dialogs). */
fun Modifier.popopxGlassRimOverlay(
  cornerRadius: Dp,
  shine: Float,
  edge: Color = Color.Transparent,
  topLit: Boolean = true,
): Modifier = drawWithContent {
  drawContent()
  popopxGlassRimRing(cornerRadius.toPx(), shine, edge, topLit)
}

private val PopopxGlassRimTopLitBrushStrong = Brush.verticalGradient(
  0f to Color.White.copy(alpha = 0.30f),
  0.45f to Color.White.copy(alpha = 0.30f * 0.28f),
  1f to Color.White.copy(alpha = 0f),
)
private val PopopxGlassRimTopLitBrushSoft = Brush.verticalGradient(
  0f to Color.White.copy(alpha = 0.13f),
  0.45f to Color.White.copy(alpha = 0.13f * 0.28f),
  1f to Color.White.copy(alpha = 0f),
)

private fun DrawScope.popopxGlassRimRing(cornerRadiusPx: Float, shine: Float, edge: Color, topLit: Boolean) {
  val corner = CornerRadius(cornerRadiusPx, cornerRadiusPx)
  if (shine > 0f) {
    val stroke = (if (topLit) 1.22.dp else 1.dp).toPx()
    val brush = if (topLit) {
      // Lit at the top edge, gone by the flanks: a vertical fall-off, not a full outline.
      when (shine) {
        0.30f -> PopopxGlassRimTopLitBrushStrong
        0.13f -> PopopxGlassRimTopLitBrushSoft
        else -> Brush.verticalGradient(
          0f to Color.White.copy(alpha = shine),
          0.45f to Color.White.copy(alpha = shine * 0.28f),
          1f to Color.White.copy(alpha = 0f),
        )
      }
    } else {
      Brush.linearGradient(
        colors = listOf(
          Color.White.copy(alpha = shine),
          Color.White.copy(alpha = shine * 0.30f),
          Color.White.copy(alpha = 0f),
        ),
        start = Offset.Zero,
        end = Offset(size.width, size.height),
      )
    }
    drawRoundRect(brush = brush, cornerRadius = corner, style = Stroke(width = stroke))
  }
  if (edge.alpha > 0f) {
    // Glisse's specular hairline is 1dp on Android; the legacy diagonal rim keeps 0.75dp.
    drawRoundRect(color = edge, cornerRadius = corner, style = Stroke(width = (if (topLit) 1.dp else 0.75.dp).toPx()))
  }
}

