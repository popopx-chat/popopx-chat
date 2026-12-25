package chat.popopx.app.ui

import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import chat.popopx.common.ui.theme.popopxBubbleMaxWidthPx
import chat.popopx.common.ui.theme.popopxSafeHorizontalInsets
import kotlin.test.Test
import kotlin.test.assertEquals

// The arithmetic behind the curved-edge safe padding and the bubble width cap. What must hold:
// the floor keeps every page off the physical edge even when insets report zero; a waterfall
// band or a system gesture edge lifts its own side only; the legacy cutout landscape rule is
// preserved; and the bubble cap truncates (never rounds up) and never turns a degenerate lane
// into a non-lane.

class PopopxAdaptiveInsetsTest {
  @Test
  fun floorLiftsZeroInsetsOnBothSides() {
    val insets = popopxSafeHorizontalInsets(
      safeStart = 0.dp, safeEnd = 0.dp,
      cutoutStart = 0.dp, cutoutEnd = 0.dp,
      waterfallStart = 0.dp, waterfallEnd = 0.dp,
      gestureStart = 0.dp, gestureEnd = 0.dp,
    )
    assertEquals(12.dp, insets.start)
    assertEquals(12.dp, insets.end)
  }

  @Test
  fun floorOfZeroReproducesTheDesktopBehaviour() {
    val insets = popopxSafeHorizontalInsets(
      safeStart = 0.dp, safeEnd = 0.dp,
      cutoutStart = 0.dp, cutoutEnd = 0.dp,
      waterfallStart = 0.dp, waterfallEnd = 0.dp,
      gestureStart = 0.dp, gestureEnd = 0.dp,
      floor = 0.dp,
    )
    assertEquals(0.dp, insets.start)
    assertEquals(0.dp, insets.end)
  }

  @Test
  fun waterfallLiftsOnlyItsOwnSide() {
    val insets = popopxSafeHorizontalInsets(
      safeStart = 0.dp, safeEnd = 0.dp,
      cutoutStart = 0.dp, cutoutEnd = 0.dp,
      waterfallStart = 24.dp, waterfallEnd = 0.dp,
      gestureStart = 0.dp, gestureEnd = 0.dp,
    )
    assertEquals(24.dp, insets.start)
    assertEquals(12.dp, insets.end, "the untouched side keeps the floor, not the other side's band")
  }

  @Test
  fun gestureEdgeWiderThanFloorWins() {
    val insets = popopxSafeHorizontalInsets(
      safeStart = 0.dp, safeEnd = 0.dp,
      cutoutStart = 0.dp, cutoutEnd = 0.dp,
      waterfallStart = 0.dp, waterfallEnd = 0.dp,
      gestureStart = 0.dp, gestureEnd = 24.dp,
    )
    assertEquals(12.dp, insets.start)
    assertEquals(24.dp, insets.end, "a 24 dp mandatory gesture edge outranks the 12 dp floor")
  }

  @Test
  fun legacyLandscapeCutoutMathIsPreserved() {
    // The pre-existing rule: each side loses its own safe inset up to the cutout and gains the
    // larger cutout, so a portrait hole does not clip the opposite side in landscape. With the
    // floor at zero this must return exactly the old values.
    val insets = popopxSafeHorizontalInsets(
      safeStart = 44.dp, safeEnd = 0.dp,
      cutoutStart = 44.dp, cutoutEnd = 0.dp,
      waterfallStart = 0.dp, waterfallEnd = 0.dp,
      gestureStart = 0.dp, gestureEnd = 0.dp,
      floor = 0.dp,
    )
    assertEquals(44.dp, insets.start)
    assertEquals(44.dp, insets.end)
  }

  @Test
  fun bubbleCapTruncatesTheLane() {
    assertEquals(820, popopxBubbleMaxWidthPx(1000))
    assertEquals(82, popopxBubbleMaxWidthPx(101), "truncation, never rounding up")
    assertEquals(1, popopxBubbleMaxWidthPx(1), "a one-pixel lane still yields a drawable cap")
  }

  @Test
  fun bubbleCapLeavesDegenerateLanesAlone() {
    assertEquals(0, popopxBubbleMaxWidthPx(0))
    assertEquals(-7, popopxBubbleMaxWidthPx(-7))
    assertEquals(Constraints.Infinity, popopxBubbleMaxWidthPx(Constraints.Infinity))
  }

  @Test
  fun bubbleCapFollowsAnExplicitFraction() {
    assertEquals(600, popopxBubbleMaxWidthPx(1000, fraction = 0.6f))
  }
}
