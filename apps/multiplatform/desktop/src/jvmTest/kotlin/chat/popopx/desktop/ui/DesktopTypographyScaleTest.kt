package chat.popopx.desktop.ui

import androidx.compose.ui.unit.sp
import chat.popopx.common.ui.theme.DesktopTypography
import chat.popopx.common.ui.theme.Typography
import kotlin.test.Test
import kotlin.test.assertEquals

// Desktop runs a tighter ladder than mobile: the shared caption (18sp) is a mobile outlier, the
// desktop variant drops it to 13sp, and the uniform 0.85 density multiplier tightens the rest.
// These assertions fail the moment a literal drifts; the mobile styles must stay untouched.

class DesktopTypographyScaleTest {
  @Test
  fun mobileCaptionStaysUntouched() {
    assertEquals(18.sp, Typography.caption.fontSize, "the shared (mobile) typography must not change")
  }

  @Test
  fun desktopCaptionSitsOnTheMacLadder() {
    assertEquals(13.sp, DesktopTypography.caption.fontSize)
  }

  @Test
  fun onlyTheCaptionRoleDiffers() {
    assertEquals(Typography.h1, DesktopTypography.h1)
    assertEquals(Typography.h2, DesktopTypography.h2)
    assertEquals(Typography.h3, DesktopTypography.h3)
    assertEquals(Typography.h4, DesktopTypography.h4)
    assertEquals(Typography.body1, DesktopTypography.body1)
    assertEquals(Typography.body2, DesktopTypography.body2)
    assertEquals(Typography.button, DesktopTypography.button)
  }
}
