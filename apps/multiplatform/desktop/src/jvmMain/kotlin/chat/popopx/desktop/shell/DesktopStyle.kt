package chat.popopx.desktop.shell

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import chat.popopx.common.ui.theme.isInDarkTheme
import chat.popopx.desktop.native.MacVibrancy

/**
 * The desktop-scoped indigo palette. It is intentionally not added to the shared Color.kt: the
 * Android/iOS surfaces keep the brand navy, while this shell reads as a sibling of the phone app
 * with its own accent pair (ruling ②).
 */
val DesktopIndigo = Color(0xFF5856D6)
val DesktopIndigoLight = Color(0xFF7D7AFF)

@Composable
fun desktopIsDark(): Boolean = isInDarkTheme()

/** True once MacVibrancy installed the native effect view behind the transparent window. */
@Composable
fun desktopGlassLive(): Boolean = MacVibrancy.active

/**
 * The window-wide glass layer behind the three columns. With the native backdrop live this is a
 * translucent deep-indigo wash (alpha 0.55–0.62): the desktop wallpaper reads through as a blur and
 * the column tints stack on top. When the native backdrop is unavailable (non-macOS, or the effect
 * view could not be installed) the brush returns fully opaque colors, which is the proven
 * white-screen-free fallback.
 */
@Composable
fun desktopCanvasBrush(): Brush =
  if (isInDarkTheme()) {
    if (desktopGlassLive()) {
      Brush.linearGradient(
        0f to Color(0xFF14112B).copy(alpha = 0.62f),
        0.42f to Color(0xFF1C1740).copy(alpha = 0.56f),
        0.78f to Color(0xFF100E20).copy(alpha = 0.60f),
        1f to Color(0xFF0C0A16).copy(alpha = 0.62f),
        start = Offset.Zero,
        end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY),
      )
    } else {
      Brush.linearGradient(
        0f to Color(0xFF12111E),
        0.42f to Color(0xFF1B1938),
        0.78f to Color(0xFF0E0D18),
        1f to Color(0xFF0B0B12),
        start = Offset.Zero,
        end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY),
      )
    }
  } else {
    if (desktopGlassLive()) {
      Brush.linearGradient(
        0f to Color(0xFFF2F0FF).copy(alpha = 0.60f),
        0.42f to Color(0xFFEAE7FB).copy(alpha = 0.55f),
        0.78f to Color(0xFFF2F7FF).copy(alpha = 0.57f),
        1f to Color(0xFFF4F3FB).copy(alpha = 0.60f),
        start = Offset.Zero,
        end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY),
      )
    } else {
      Brush.linearGradient(
        0f to Color(0xFFF7F7FC),
        0.42f to Color(0xFFECEBFA),
        0.78f to Color(0xFFF3F7FF),
        1f to Color(0xFFF4F4FA),
        start = Offset.Zero,
        end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY),
      )
    }
  }

/**
 * The four translucency levels ported from the glisse (Liquid Glass) material: clear lets the
 * backdrop through and is only for imagery with bold content on it; thin and regular frost
 * progressively more; thick is the functional-layer bar material. The alphas ride on the values
 * the white-screen fix already proved, so the levels redistribute depth without adding opacity
 * where a drift could reappear.
 */
enum class DesktopGlassLevel(val darkAlpha: Float, val lightAlpha: Float) {
  CLEAR(0.40f, 0.36f),
  THIN(0.56f, 0.52f),
  REGULAR(0.66f, 0.62f),
  THICK(0.72f, 0.68f),
}

@Composable
fun desktopGlassTint(level: DesktopGlassLevel): Color =
  if (isInDarkTheme()) Color(0xFF171431).copy(alpha = level.darkAlpha)
  else Color(0xFFF8F7FE).copy(alpha = level.lightAlpha)

/** The rail's material: the thickest level, the one the glyphs read against. */
@Composable
fun desktopGlassTint(): Color =
  if (isInDarkTheme()) Color(0xFF14112A).copy(alpha = 0.72f)
  else Color(0xFFF6F5FD).copy(alpha = 0.68f)

/** The middle list column: one step lighter than the rail so the two layers read as depth. */
@Composable
fun desktopPaneTint(): Color =
  if (isInDarkTheme()) Color(0xFF171431).copy(alpha = 0.66f)
  else Color(0xFFFBFBFF).copy(alpha = 0.62f)

/** Floating panels (status cards, the empty-state hero): raised, and opaque enough for body text. */
@Composable
fun desktopRaisedTint(): Color =
  if (isInDarkTheme()) Color(0xFF221E3E).copy(alpha = 0.82f)
  else Color.White.copy(alpha = 0.80f)

@Composable
fun desktopHairline(): Color = DesktopIndigoLight.copy(alpha = if (isInDarkTheme()) 0.35f else 0.22f)

@Composable
fun desktopSecondaryInk(): Color = Color(if (isInDarkTheme()) 0xFFC0BED2 else 0xFF5E5C70)

/** RGB blend toward white, keeping the source alpha (glass highlights must not gain opacity). */
private fun lift(c: Color, f: Float): Color = Color(
  red = c.red + (1f - c.red) * f,
  green = c.green + (1f - c.green) * f,
  blue = c.blue + (1f - c.blue) * f,
  alpha = c.alpha,
)

/** RGB blend toward black, keeping the source alpha. */
private fun sink(c: Color, f: Float): Color = Color(
  red = c.red * (1f - f),
  green = c.green * (1f - f),
  blue = c.blue * (1f - f),
  alpha = c.alpha,
)

/**
 * The 1 pt glass edge: a full-perimeter tinted hairline plus a brighter specular run across the
 * top edge — the line that reads as light catching a polished rim — and an inner hairline half a
 * point in, the refraction depth glisse draws so a thick pane does not read as a flat sticker.
 * Width and corner radius match the shape it is drawn over.
 */
fun Modifier.specularRim(
  cornerRadius: Dp = 20.dp,
  tint: Color = DesktopIndigoLight,
  width: Dp = 1.dp,
): Modifier = drawWithContent {
  drawContent()
  val stroke = width.toPx()
  drawRoundRect(
    brush = Brush.linearGradient(
      listOf(tint.copy(alpha = 0.55f), Color.Transparent, tint.copy(alpha = 0.35f)),
      start = Offset.Zero,
      end = Offset(size.width, size.height),
    ),
    topLeft = Offset(stroke / 2f, stroke / 2f),
    size = Size(size.width - stroke, size.height - stroke),
    cornerRadius = CornerRadius(cornerRadius.toPx()),
    style = Stroke(width = stroke),
  )
  val inset = cornerRadius.toPx().coerceAtMost(size.width / 2f)
  drawLine(
    brush = Brush.horizontalGradient(
      listOf(Color.Transparent, Color.White.copy(alpha = 0.85f), Color.Transparent),
      startX = inset,
      endX = size.width - inset,
    ),
    start = Offset(inset, stroke / 2f),
    end = Offset(size.width - inset, stroke / 2f),
    strokeWidth = stroke,
  )
  if (size.width > stroke * 6f && size.height > stroke * 6f) {
    drawRoundRect(
      color = Color.White.copy(alpha = 0.07f),
      topLeft = Offset(stroke * 1.75f, stroke * 1.75f),
      size = Size(size.width - stroke * 3.5f, size.height - stroke * 3.5f),
      cornerRadius = CornerRadius((cornerRadius.toPx() - stroke).coerceAtLeast(0f)),
      style = Stroke(width = stroke * 0.75f),
    )
  }
}

/**
 * A translucent glass panel: a vertical gradient fill (light at the top edge, settling through the
 * mid tone, a touch darker at the base), the specular rim, and an optional soft indigo glow that
 * lifts the panel off the blurred desktop behind it.
 */
fun Modifier.glassPanel(
  tint: Color,
  cornerRadius: Dp = 20.dp,
  shape: Shape = RoundedCornerShape(cornerRadius),
  rim: Color = DesktopIndigoLight,
  glow: Dp = 0.dp,
): Modifier {
  val base = if (glow > 0.dp) {
    this.shadow(
      elevation = glow,
      shape = shape,
      ambientColor = DesktopIndigoLight.copy(alpha = 0.30f),
      spotColor = DesktopIndigo.copy(alpha = 0.45f),
    )
  } else this
  return base
    .clip(shape)
    .background(Brush.verticalGradient(listOf(lift(tint, 0.12f), tint, sink(tint, 0.08f))))
    .specularRim(cornerRadius, rim)
}

fun Modifier.indigoButton(shape: Shape = RoundedCornerShape(12.dp)): Modifier = this
  .clip(shape)
  .background(Brush.linearGradient(listOf(DesktopIndigo, DesktopIndigoLight)))

/** A panel on a named glass level, so surfaces speak in levels instead of hand-picked alphas. */
@Composable
fun Modifier.glassSurface(
  level: DesktopGlassLevel = DesktopGlassLevel.REGULAR,
  cornerRadius: Dp = 20.dp,
  shape: Shape = RoundedCornerShape(cornerRadius),
  rim: Color = DesktopIndigoLight,
  glow: Dp = 0.dp,
): Modifier = glassPanel(desktopGlassTint(level), cornerRadius, shape, rim, glow)

/**
 * glisse `interactive` glass in Compose terms: while the source is pressed the surface dips and
 * springs back through a medium-bouncy curve — the press answer Apple's controls give. Reduced
 * motion is respected by the caller keeping scales near 1; the curve stays cheap either way.
 */
@Composable
fun Modifier.pressSpring(interactionSource: MutableInteractionSource, pressedScale: Float = 0.96f): Modifier {
  val pressed by interactionSource.collectIsPressedAsState()
  val scale by animateFloatAsState(
    targetValue = if (pressed) pressedScale else 1f,
    animationSpec = spring(dampingRatio = 0.55f, stiffness = 650f),
    label = "popopx-press-spring",
  )
  return graphicsLayer {
    scaleX = scale
    scaleY = scale
  }
}
