package chat.popopx.common.ui.theme

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import chat.popopx.common.platform.appPlatform

// The Android shell's curved-edge / wide-window measurements, kept pure so the arithmetic can be
// tested without a device: the horizontal bands a curved (waterfall) display, the system back-gesture
// edge and the safe drawing area each carve out, with a floor no page may draw inside; and the
// maximum widths a chat bubble and a centered page column take on big screens.

/** The narrowest horizontal margin the shell keeps on each side, whatever the insets report. */
val PopopxHorizontalSafetyFloor = 12.dp

/** The widest a settings list / commerce page column grows before it centers itself. */
val PopopxContentMaxWidth = 600.dp

/** A chat bubble — text, media or a structured commercial card — never spans more of its lane than this. */
const val PopopxChatBubbleMaxWidthFraction = 0.82f

class PopopxHorizontalInsets(val start: Dp, val end: Dp)

/**
 * The shell's per-side horizontal padding: the pre-existing safe-area arithmetic (safe drawing minus
 * the cutout on that side, plus the larger cutout so landscape holes stay covered on both sides) is
 * kept verbatim, then raised by the waterfall band, the mandatory system-gesture edge and the floor.
 * Passing zeroes for the last three reproduces the desktop behaviour exactly.
 */
fun popopxSafeHorizontalInsets(
  safeStart: Dp,
  safeEnd: Dp,
  cutoutStart: Dp,
  cutoutEnd: Dp,
  waterfallStart: Dp,
  waterfallEnd: Dp,
  gestureStart: Dp,
  gestureEnd: Dp,
  floor: Dp = PopopxHorizontalSafetyFloor,
): PopopxHorizontalInsets {
  val cutoutMax = maxOf(cutoutStart, cutoutEnd)
  val landscapeStart = safeStart - cutoutStart + cutoutMax
  val landscapeEnd = safeEnd - cutoutEnd + cutoutMax
  return PopopxHorizontalInsets(
    start = maxOf(landscapeStart, waterfallStart, gestureStart, floor),
    end = maxOf(landscapeEnd, waterfallEnd, gestureEnd, floor),
  )
}

/**
 * The bubble lane's cap in pixels. An unbounded lane (previews compose bubbles outside a list) or a
 * degenerate one is returned unchanged; otherwise the fraction is taken with integer truncation, the
 * same width every device rounds down to.
 */
fun popopxBubbleMaxWidthPx(
  availablePx: Int,
  fraction: Float = PopopxChatBubbleMaxWidthFraction,
): Int {
  if (availablePx <= 0 || availablePx == Constraints.Infinity) return availablePx
  return (availablePx * fraction).toInt().coerceAtLeast(1)
}

/** Caps a message bubble's content at [PopopxChatBubbleMaxWidthFraction] of the lane it was given. */
fun Modifier.popopxChatBubbleWidthCap(
  fraction: Float = PopopxChatBubbleMaxWidthFraction,
): Modifier = layout { measurable, constraints ->
  val cap = popopxBubbleMaxWidthPx(constraints.maxWidth, fraction).coerceAtLeast(constraints.minWidth)
  val placeable = measurable.measure(constraints.copy(maxWidth = cap))
  layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

/**
 * A scroll page's content column. On Android it is capped at [PopopxContentMaxWidth] and centered in
 * the page, so settings lists and commerce cards keep a readable measure on foldables and tablets
 * instead of stretching; below the cap (every phone) this is the same column it always was. The
 * desktop tree keeps the plain column so its layout and snapshot baselines are untouched.
 */
@Composable
fun PopopxPageContent(
  modifier: Modifier = Modifier,
  verticalArrangement: Arrangement.Vertical = Arrangement.Top,
  content: @Composable ColumnScope.() -> Unit,
) {
  if (appPlatform.isAndroid) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
      Column(
        Modifier.widthIn(max = PopopxContentMaxWidth).then(modifier),
        verticalArrangement = verticalArrangement,
        content = content,
      )
    }
  } else {
    Column(modifier, verticalArrangement = verticalArrangement, content = content)
  }
}

/** A full-bleed page (contacts, commerce roots): on Android its whole body is capped and centered. */
@Composable
fun PopopxWidePage(content: @Composable () -> Unit) {
  if (appPlatform.isAndroid) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
      Box(Modifier.widthIn(max = PopopxContentMaxWidth).fillMaxSize()) { content() }
    }
  } else {
    content()
  }
}
