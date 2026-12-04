package chat.popopx.common.ui.glass

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import chat.popopx.common.ui.theme.PopopxSurface

/*
 * The Compose Liquid Glass material layer: the Android reading of the iOS 26 visual language.
 * Four strata reuse the RenderEffect machinery `views/helpers/BlurModifier.kt` already proved
 * (a `graphicsLayer` with `BlurEffect` over a recorded backdrop), with two additions that file
 * does not provide: a 1dp specular rim, and a graceful fallback where RenderEffect blur does not
 * exist (API < 31) - a dense frost that keeps text contrast without sampling the backdrop at all.
 *
 * Rules of the system (from the parity plan, section 4):
 *  - at most four glass surfaces on screen, never on long list rows, never nested;
 *  - the backdrop is captured once by the shell (`Modifier.popopxGlassBackdrop`) and each surface
 *    draws it translated to its own origin, so N surfaces cost one full-screen snapshot.
 */

enum class PopopxGlassTier(
  val blurRadius: Dp,
  val tintAlpha: Float,
  val rimAlpha: Float,
) {
  Bar(blurRadius = 24.dp, tintAlpha = 0.06f, rimAlpha = 0.35f),
  Status(blurRadius = 16.dp, tintAlpha = 0.08f, rimAlpha = 0.28f),
  Sheet(blurRadius = 20.dp, tintAlpha = 0.10f, rimAlpha = 0.32f),
  Card(blurRadius = 14.dp, tintAlpha = 0.06f, rimAlpha = 0.30f),
}

/** True when the platform can run a realtime RenderEffect backdrop blur (Android 12+). */
expect fun popopxGlassRealtimeSupported(): Boolean

/** The fill opacity of the non-blur fallback, high enough for label contrast on any backdrop. */
const val PopopxGlassFallbackAlpha = 0.92f

/**
 * How much bottom room a tab page must leave at the end of its scroll content so the floating
 * glass tab bar cannot cover it. The provider adds the navigation-bar inset; the default of 0 is
 * what keeps the desktop tree byte-identical to its snapshot baselines.
 */
val LocalPopopxTabBarReserve = staticCompositionLocalOf { 0.dp }

/**
 * A Card-stratum glass card for the page-level surfaces (agent approvals, schedule negotiation,
 * eco service cards): the iOS card idiom `RoundedCornerShape(16)` in the Card material.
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
    tier = PopopxGlassTier.Card,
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
  content: @Composable BoxScope.() -> Unit,
) {
  val shape = RoundedCornerShape(cornerRadius)
  val realtime = backdrop != null && backdropOrigin.isSpecified && popopxGlassRealtimeSupported()
  var surfaceOrigin by remember { mutableStateOf(Offset.Unspecified) }
  Box(modifier.clip(shape).onGloballyPositioned { surfaceOrigin = it.positionInRoot() }) {
    if (realtime) {
      Box(
        Modifier
          .matchParentSize()
          .graphicsLayer {
            renderEffect = BlurEffect(tier.blurRadius.toPx(), tier.blurRadius.toPx())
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
      Box(Modifier.matchParentSize().background(PopopxSurface.copy(alpha = PopopxGlassFallbackAlpha)))
    }
    Box(Modifier.matchParentSize().background(Color.White.copy(alpha = tier.tintAlpha)))
    Box(Modifier.matchParentSize().popopxGlassRim(cornerRadius, tier.rimAlpha))
    content()
  }
}

/** The 1dp specular rim: a white gradient that is strongest at the top-leading edge and vanishes. */
fun Modifier.popopxGlassRim(cornerRadius: Dp, alpha: Float): Modifier = drawBehind {
  if (alpha <= 0f) return@drawBehind
  val brush = Brush.linearGradient(
    colors = listOf(
      Color.White.copy(alpha = alpha),
      Color.White.copy(alpha = alpha * 0.30f),
      Color.White.copy(alpha = 0f),
    ),
    start = Offset.Zero,
    end = Offset(size.width, size.height),
  )
  val corner = CornerRadius(cornerRadius.toPx(), cornerRadius.toPx())
  drawRoundRect(brush = brush, cornerRadius = corner, style = Stroke(width = 1.dp.toPx()))
}
