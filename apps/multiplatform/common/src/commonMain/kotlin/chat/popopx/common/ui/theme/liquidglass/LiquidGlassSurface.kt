package chat.popopx.common.ui.theme.liquidglass

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.ui.glass.PopopxSpringPress
import chat.popopx.common.ui.theme.popopxReducedMotion

/** Scopes which recorded backdrop floating chrome samples inside a screen. */
val LocalLiquidGlassBackdrop = compositionLocalOf<LiquidGlassBackdrop?> { null }

/**
 * One full-screen snapshot of what sits behind the floating glass chrome. The shell records its
 * page subtree into [layer] once per frame; glass surfaces outside that subtree draw the layer
 * translated to their own window origin, so every pane samples the same single snapshot.
 */
class LiquidGlassBackdrop internal constructor(internal val layer: GraphicsLayer) {
  internal var origin by mutableStateOf(Offset.Unspecified)

  internal fun updateOrigin(offset: Offset) {
    if (origin != offset) origin = offset
  }
}

@Composable
fun rememberLiquidGlassBackdrop(): LiquidGlassBackdrop {
  val layer = rememberGraphicsLayer()
  return remember(layer) { LiquidGlassBackdrop(layer) }
}

/** Records the composable's content into [backdrop] and paints the same pixels back. */
fun Modifier.liquidGlassBackdrop(backdrop: LiquidGlassBackdrop, enabled: Boolean): Modifier =
  if (!enabled) this
  else this
    .onGloballyPositioned { backdrop.updateOrigin(it.positionInRoot()) }
    .drawWithContent {
      backdrop.layer.record { this@drawWithContent.drawContent() }
      drawLayer(backdrop.layer)
    }

private fun liquidGlassHighlightBrush(rimShine: Float): Brush = Brush.verticalGradient(
  0f to Color.White.copy(alpha = rimShine),
  0.45f to Color.White.copy(alpha = rimShine * 0.26f),
  1f to Color.White.copy(alpha = 0f),
)

private fun DrawScope.drawLiquidGlassRim(
  spec: LiquidGlassSpec,
  corner: CornerRadius,
  shaderBrush: Brush?,
  highlight: Brush,
  shaderStroke: Stroke,
  highlightStroke: Stroke,
  hairlineStroke: Stroke,
) {
  if (shaderBrush != null) {
    drawRoundRect(brush = shaderBrush, cornerRadius = corner, style = shaderStroke)
  }
  drawRoundRect(brush = highlight, cornerRadius = corner, style = highlightStroke)
  if (spec.edge.alpha > 0f) {
    drawRoundRect(color = spec.edge, cornerRadius = corner, style = hairlineStroke)
  }
}

/** Specular edge: AGSL refraction/dispersion on API 33+, gradient highlight border below. */
fun Modifier.liquidGlassRimOverlay(cornerRadius: Dp, spec: LiquidGlassSpec): Modifier = drawWithCache {
  val radiusPx = cornerRadius.toPx()
  val corner = CornerRadius(radiusPx, radiusPx)
  val shaderBrush = liquidGlassEdgeBrush(
    width = size.width,
    height = size.height,
    cornerRadius = radiusPx,
    shine = spec.rimShine,
    dispersion = spec.dispersion,
    dark = spec.dark,
  )
  val highlight = liquidGlassHighlightBrush(spec.rimShine)
  val shaderStroke = Stroke(width = 1.22.dp.toPx() * 1.4f)
  val highlightStroke = Stroke(width = 1.22.dp.toPx())
  val hairlineStroke = Stroke(width = 1.dp.toPx())
  onDrawWithContent {
    drawContent()
    drawLiquidGlassRim(spec, corner, shaderBrush, highlight, shaderStroke, highlightStroke, hairlineStroke)
  }
}

/**
 * The Liquid Glass pane. On API 31+ with a shell [backdrop] it samples the recorded backdrop
 * through a RenderEffect blur; on API 33+ the rim also runs an AGSL refraction/dispersion shader.
 * Without a backdrop (cards, rows) or below API 31 it paints layered translucent frost with the
 * same specular rim, which remains cheap to scroll and works on every supported Android version.
 */
@Composable
fun LiquidGlassSurface(
  modifier: Modifier = Modifier,
  material: LiquidGlassMaterial = LiquidGlassMaterial.Frosted,
  cornerRadius: Dp = 24.dp,
  backdrop: LiquidGlassBackdrop? = null,
  tint: Color? = null,
  darkOverride: Boolean? = null,
  contentPadding: PaddingValues = PaddingValues(0.dp),
  content: @Composable BoxScope.() -> Unit,
) {
  val spec = material.spec(tint, darkOverride)
  val shape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }
  val samplingBackdrop = backdrop?.takeIf { it.origin.isSpecified && liquidGlassRealtimeSupported() }
  var surfaceOrigin by remember { mutableStateOf(Offset.Unspecified) }
  val shadowModifier = if (appPlatform.isAndroid && spec.shadow.alpha > 0f) {
    Modifier
      .shadow(4.dp, shape, clip = false, ambientColor = spec.shadow, spotColor = spec.shadow)
      .shadow(18.dp, shape, clip = false, ambientColor = spec.shadow, spotColor = spec.shadow)
  } else Modifier
  val frostSheen = remember(spec) {
    Brush.verticalGradient(
      0f to Color.White.copy(alpha = spec.sheenTop),
      0.42f to Color.White.copy(alpha = spec.sheenTop * 0.18f),
      1f to Color.White.copy(alpha = spec.sheenBottom),
    )
  }
  val frostGlow = remember(spec) {
    Brush.radialGradient(
      0f to Color.White.copy(alpha = spec.sheenTop * 0.42f),
      1f to Color.White.copy(alpha = 0f),
    )
  }
  // Below API 31 (or without a shell backdrop) the whole pane is one cached draw pass: brushes,
  // corner radius and stroke styles are built once per size/spec change instead of per frame, so
  // scrolling never allocates paint objects in the draw phase.
  val fallbackModifier = remember(spec, frostSheen, frostGlow, cornerRadius) {
    Modifier.drawWithCache {
      val radiusPx = cornerRadius.toPx()
      val corner = CornerRadius(radiusPx, radiusPx)
      val shaderBrush = liquidGlassEdgeBrush(
        width = size.width,
        height = size.height,
        cornerRadius = radiusPx,
        shine = spec.rimShine,
        dispersion = spec.dispersion,
        dark = spec.dark,
      )
      val highlight = liquidGlassHighlightBrush(spec.rimShine)
      val shaderStroke = Stroke(width = 1.22.dp.toPx() * 1.4f)
      val highlightStroke = Stroke(width = 1.22.dp.toPx())
      val hairlineStroke = Stroke(width = 1.dp.toPx())
      onDrawWithContent {
        // Layered translucent frost: dense base, a cool top-lit sheen and a soft central glow. No
        // layer snapshot and no blur pass, so rows and cards stay cheap while scrolling.
        drawRect(spec.fallback)
        drawRect(frostSheen)
        drawRect(frostGlow)
        drawRect(spec.fill)
        drawLiquidGlassRim(spec, corner, shaderBrush, highlight, shaderStroke, highlightStroke, hairlineStroke)
        drawContent()
      }
    }
  }
  val blurPx = with(LocalDensity.current) { spec.blur.toPx() }
  val blurEffect = remember(blurPx) { BlurEffect(blurPx, blurPx) }
  Box(
    modifier
      .then(shadowModifier)
      .clip(shape)
      .then(
        if (samplingBackdrop == null) fallbackModifier
        else Modifier.onGloballyPositioned { surfaceOrigin = it.positionInRoot() }
      )
  ) {
    if (samplingBackdrop != null) {
      Box(
        Modifier
          .matchParentSize()
          .graphicsLayer {
            renderEffect = blurEffect
            clip = true
          }
          .drawBehind {
            if (surfaceOrigin.isSpecified) {
              translate(surfaceOrigin.x - samplingBackdrop.origin.x, surfaceOrigin.y - samplingBackdrop.origin.y) {
                drawLayer(samplingBackdrop.layer)
              }
            }
          }
      )
      Box(Modifier.matchParentSize().background(spec.fill))
      Box(Modifier.matchParentSize().liquidGlassRimOverlay(cornerRadius, spec))
    }
    Box(Modifier.padding(contentPadding), content = content)
  }
}

/** Floating edge-to-edge top bar with a Liquid Glass pane behind its row of controls. */
@Composable
fun LiquidGlassTopBar(
  modifier: Modifier = Modifier,
  material: LiquidGlassMaterial = LiquidGlassMaterial.Clear,
  cornerRadius: Dp = 24.dp,
  backdrop: LiquidGlassBackdrop? = null,
  tint: Color? = null,
  darkOverride: Boolean? = null,
  contentPadding: PaddingValues = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
  horizontalArrangement: Arrangement.Horizontal = Arrangement.spacedBy(8.dp),
  content: @Composable RowScope.() -> Unit,
) {
  LiquidGlassSurface(
    modifier = modifier,
    material = material,
    cornerRadius = cornerRadius,
    backdrop = backdrop,
    tint = tint,
    darkOverride = darkOverride,
    contentPadding = contentPadding,
  ) {
    Row(
      Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = horizontalArrangement,
      content = content,
    )
  }
}

/** Floating bottom input capsule; the composer sits inside this pane above the IME inset. */
@Composable
fun LiquidGlassInput(
  modifier: Modifier = Modifier,
  material: LiquidGlassMaterial = LiquidGlassMaterial.Frosted,
  cornerRadius: Dp = 28.dp,
  backdrop: LiquidGlassBackdrop? = null,
  tint: Color? = null,
  contentPadding: PaddingValues = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
  content: @Composable BoxScope.() -> Unit,
) {
  LiquidGlassSurface(
    modifier = modifier,
    material = material,
    cornerRadius = cornerRadius,
    backdrop = backdrop,
    tint = tint,
    contentPadding = contentPadding,
    content = content,
  )
}

/** Frosted glass card for page content, commerce cards and sheet rows. */
@Composable
fun LiquidGlassCard(
  modifier: Modifier = Modifier,
  material: LiquidGlassMaterial = LiquidGlassMaterial.Frosted,
  cornerRadius: Dp = 20.dp,
  tint: Color? = null,
  contentPadding: PaddingValues = PaddingValues(16.dp),
  content: @Composable ColumnScope.() -> Unit,
) {
  LiquidGlassSurface(
    modifier = modifier,
    material = material,
    cornerRadius = cornerRadius,
    backdrop = null,
    tint = tint,
    contentPadding = contentPadding,
  ) {
    Column(
      Modifier.fillMaxWidth(),
      verticalArrangement = Arrangement.spacedBy(10.dp),
      content = content,
    )
  }
}

/** Spring-rising glass dialog. */
@Composable
fun LiquidGlassDialog(
  onDismissRequest: () -> Unit,
  modifier: Modifier = Modifier,
  material: LiquidGlassMaterial = LiquidGlassMaterial.Frosted,
  cornerRadius: Dp = 28.dp,
  contentPadding: PaddingValues = PaddingValues(20.dp),
  content: @Composable ColumnScope.() -> Unit,
) {
  Dialog(onDismissRequest = onDismissRequest) {
    val reduced = popopxReducedMotion()
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    val target = if (shown || reduced) 1f else 0f
    val spec = if (reduced) snap() else PopopxSpringPress.Release
    val scale by animateFloatAsState(0.94f + 0.06f * target, spec, label = "liquid-glass-dialog-scale")
    val alpha by animateFloatAsState(target, spec, label = "liquid-glass-dialog-alpha")
    LiquidGlassSurface(
      modifier = modifier
        .graphicsLayer {
          scaleX = scale
          scaleY = scale
          this.alpha = alpha
        },
      material = material,
      cornerRadius = cornerRadius,
      contentPadding = contentPadding,
    ) {
      Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
      )
    }
  }
}
