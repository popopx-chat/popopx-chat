package chat.popopx.desktop.shell

import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Shape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import chat.popopx.common.ui.theme.isInDarkTheme

/**
 * The desktop-scoped indigo palette. It is intentionally not added to the shared Color.kt: the
 * Android/iOS surfaces keep the brand navy, while this shell reads as a sibling of the phone app
 * with its own accent pair (ruling ②).
 */
val DesktopIndigo = Color(0xFF5856D6)
val DesktopIndigoLight = Color(0xFF7D7AFF)

@Composable
fun desktopIsDark(): Boolean = isInDarkTheme()

/** The window-wide wash drawn by the shell. Translucent so the native NSVisualEffectView shows through. */
@Composable
fun desktopCanvasBrush(): Brush =
  if (isInDarkTheme()) {
    Brush.linearGradient(
      listOf(Color(0xCC0B0B12), Color(0xC0141327), Color(0xB80A0A10)),
      start = Offset.Zero,
      end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY),
    )
  } else {
    Brush.linearGradient(
      listOf(Color(0xE6F4F4FA), Color(0xD9EEEDFB), Color(0xF2F7F5FF)),
      start = Offset.Zero,
      end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY),
    )
  }

@Composable
fun desktopGlassTint(): Color =
  if (isInDarkTheme()) Color(0xFF16151F).copy(alpha = 0.62f)
  else Color.White.copy(alpha = 0.60f)

@Composable
fun desktopRaisedTint(): Color =
  if (isInDarkTheme()) Color(0xFF201F2E).copy(alpha = 0.78f)
  else Color.White.copy(alpha = 0.82f)

@Composable
fun desktopHairline(): Color = DesktopIndigoLight.copy(alpha = if (isInDarkTheme()) 0.35f else 0.22f)

@Composable
fun desktopSecondaryInk(): Color = Color(if (isInDarkTheme()) 0xFFB9B7C9 else 0xFF6E6C80)

/** A 1 pt specular rim: bright at the top-left corner, fading through the diagonal. */
fun Modifier.specularRim(
  cornerRadius: Dp = 20.dp,
  tint: Color = DesktopIndigoLight,
  width: Dp = 1.dp,
): Modifier = drawWithContent {
  drawContent()
  val stroke = width.toPx()
  drawRoundRect(
    brush = Brush.linearGradient(
      listOf(tint.copy(alpha = 0.90f), Color.Transparent, tint.copy(alpha = 0.45f)),
      start = Offset.Zero,
      end = Offset(size.width, size.height),
    ),
    topLeft = Offset(stroke / 2f, stroke / 2f),
    size = Size(size.width - stroke, size.height - stroke),
    cornerRadius = CornerRadius(cornerRadius.toPx()),
    style = Stroke(width = stroke),
  )
}

fun Modifier.glassPanel(
  tint: Color,
  cornerRadius: Dp = 20.dp,
  shape: Shape = RoundedCornerShape(cornerRadius),
  rim: Color = DesktopIndigoLight,
): Modifier = this
  .clip(shape)
  .background(tint)
  .specularRim(cornerRadius, rim)

fun Modifier.indigoButton(shape: Shape = RoundedCornerShape(12.dp)): Modifier = this
  .clip(shape)
  .background(Brush.linearGradient(listOf(DesktopIndigo, DesktopIndigoLight)))
