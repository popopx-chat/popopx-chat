package chat.popopx.common.ui.theme

import androidx.compose.material.LocalContentColor
import androidx.compose.material.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import chat.popopx.common.platform.appPlatform
import kotlin.math.cos
import kotlin.math.sin

fun oklch(L: Float, C: Float, H: Float, alpha: Float = 1f): Color {
  val hRad = H * (Math.PI.toFloat() / 180f)
  return Color(L, C * cos(hRad), C * sin(hRad), alpha, ColorSpaces.Oklab)
}

val Indigo = Color(0xFF9966FF)
val PopopxBlue = Color(0, 136, 255, 255)  // If this value changes also need to update #0088ff in string resource files
val PopopxGreen = Color(77, 218, 103, 255)
val SecretColor = Color(0x40808080)
val LightGray = Color(241, 242, 246, 255)
val DarkGray = Color(43, 44, 46, 255)
val HighOrLowlight = Color(139, 135, 134, 255)
val MessagePreviewDark = Color(179, 175, 174, 255)
val MessagePreviewLight = Color(49, 45, 44, 255)
val ToolbarLight = Color(220, 220, 220, 12)
val ToolbarDark = Color(80, 80, 80, 12)
val SettingsSecondaryLight = Color(200, 196, 195, 90)
val GroupDark = Color(80, 80, 80, 60)
val IncomingCallLight = Color(239, 237, 236, 255)
val WarningOrange = Color(255, 127, 0, 255)
val WarningYellow = Color(255, 192, 0, 255)
val FileLight = Color(191, 194, 199, 255)
val FileDark = Color(94, 94, 98, 255)

val MenuTextColor: Color @Composable get () = if (isInDarkTheme()) LocalContentColor.current.copy(alpha = 0.8f) else Color.Black
val NoteFolderIconColor: Color @Composable get() = MaterialTheme.appColors.primaryVariant2

// Semantic colours the iOS surface spec defines and Material 1's ColorPalette does not carry, ported
// from PopopxPalette (apps/ios/Shared/Theme/PopopxTheme.swift:76-129): the row separator, the hairline
// hint an outlined control strokes itself with, and the mesh / success inks a card's state line uses.
// A card reads these instead of inventing a per-surface alpha. On Android the separator and the hint
// take the iOS explicit hexes (ruling 2026-12-05); the desktop tree keeps the alpha-derived values it
// was baselined with.
val PopopxSeparator: Color @Composable get() =
  if (appPlatform.isAndroid) {
    if (isInDarkTheme()) Color(0xFF38383B) else Color(0xFFE3E4EA)
  } else {
    MaterialTheme.colors.onSurface.copy(alpha = 0.12f)
  }
val PopopxLabelHint: Color @Composable get() =
  if (appPlatform.isAndroid) {
    if (isInDarkTheme()) Color(0xFF7C7C88) else Color(0xFF8A8A94)
  } else {
    MaterialTheme.colors.onSurface.copy(alpha = 0.40f)
  }
val PopopxMesh: Color @Composable get() = if (isInDarkTheme()) Color(0xFF00D2B8) else Color(0xFF00A896)
val PopopxOnMesh: Color @Composable get() = if (isInDarkTheme()) Color(0xFF00211C) else Color(0xFF00251F)
val PopopxMeshInk: Color @Composable get() = if (isInDarkTheme()) Color(0xFF00D2B8) else Color(0xFF00705F)
val PopopxSuccessInk: Color @Composable get() = if (isInDarkTheme()) Color(0xFF30D158) else Color(0xFF1E7A34)

// An agent task waiting on the user: amber ink on a warm parchment wash. The same two figures the iOS
// palette carries (PopopxTheme.swift warningInk/warningFill), so the approval pill reads identically.
val PopopxWarningInk: Color @Composable get() = if (isInDarkTheme()) Color(0xFFFFD60A) else Color(0xFFB25E09)
val PopopxWarningFill: Color @Composable get() = if (isInDarkTheme()) Color(0xFF3A2F14) else Color(0xFFFBEBD2)

// The brand fill and the two inks a filled badge needs. On Android this is the iOS indigo
// (PopopxTheme.swift `brand`: 0x5856D6 light / 0x7D7AFF dark); the desktop tree keeps the navy it
// was baselined with so its snapshots stay byte-identical.
val PopopxBrand: Color @Composable get() =
  if (appPlatform.isAndroid) {
    if (isInDarkTheme()) Color(0xFF7D7AFF) else Color(0xFF5856D6)
  } else {
    if (isInDarkTheme()) Color(0xFF7FB0E8) else Color(0xFF062D56)
  }
val PopopxOnBrand: Color @Composable get() = if (isInDarkTheme()) Color(0xFF0A0A1F) else Color(0xFFFFFFFF)
val PopopxDangerFill: Color @Composable get() = if (isInDarkTheme()) Color(0xFFFF453A) else Color(0xFFD70015)
val PopopxOnDanger: Color @Composable get() =
  if (appPlatform.isAndroid && isInDarkTheme()) Color(0xFF0A0A1F) else Color(0xFFFFFFFF)
val PopopxSuccess: Color @Composable get() = if (isInDarkTheme()) Color(0xFF30D158) else Color(0xFF34C759)
val PopopxOnSuccess: Color @Composable get() =
  if (appPlatform.isAndroid) {
    if (isInDarkTheme()) Color(0xFF071A0C) else Color(0xFF07240F)
  } else {
    Color(0xFFFFFFFF)
  }
val PopopxHairlineInner: Color @Composable get() = MaterialTheme.colors.onSurface.copy(alpha = 0.10f)

// The Android surface ladder. These are overlay tokens, not palette edits: the Material palettes and
// ThemeManager stay untouched, so the desktop tree keeps its baselines. LIGHT is the iOS system cold
// gray canvas with pure-white floating cards; DARK/BLACK is the OLED ladder (black canvas, #1C1C1E
// card, #2C2C2E raised, #38383B hairline); POPOPX keeps its existing navy surfaces.
val PopopxCanvas: Color @Composable get() = when (CurrentColors.value.base) {
  DefaultTheme.LIGHT -> Color(0xFFF2F2F7)
  DefaultTheme.POPOPX -> MaterialTheme.colors.background
  else -> Color(0xFF000000)
}

val PopopxSurface: Color @Composable get() = when (CurrentColors.value.base) {
  DefaultTheme.LIGHT -> Color.White
  DefaultTheme.POPOPX -> sectionCardColor()
  else -> Color(0xFF1C1C1E)
}

val PopopxSurfaceRaised: Color @Composable get() = when (CurrentColors.value.base) {
  DefaultTheme.LIGHT -> Color.White
  DefaultTheme.POPOPX -> MaterialTheme.appColors.primaryVariant2
  else -> Color(0xFF2C2C2E)
}

val PopopxFieldSurface: Color @Composable get() = when (CurrentColors.value.base) {
  DefaultTheme.LIGHT -> Color(0xFFF2F2F7)
  DefaultTheme.POPOPX -> MaterialTheme.colors.surface
  else -> Color(0xFF2C2C2E)
}

val PopopxHairlineStrong: Color @Composable get() =
  if (isInDarkTheme()) Color(0xFF38383B) else MaterialTheme.colors.onSurface.copy(alpha = 0.16f)

val PopopxScrim: Color @Composable get() = Color.Black.copy(alpha = if (isInDarkTheme()) 0.55f else 0.28f)
