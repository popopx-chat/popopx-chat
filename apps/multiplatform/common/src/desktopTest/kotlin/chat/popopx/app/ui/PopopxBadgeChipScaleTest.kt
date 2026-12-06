package chat.popopx.app.ui

import chat.popopx.common.views.chatlist.PopopxBadgeChipScale
import chat.popopx.common.views.chatlist.popopxBadgeChipScale
import kotlin.test.Test
import kotlin.test.assertEquals

// The header badge steps through dot → compact chip → full label. The chip's scale must switch at the
// boundaries the pill has always used — ceil-whole-days, so anything past 24h already prints "2d" —
// keeping a 2-day trial on "2d" and a 30-day subscription on "30d".

class PopopxBadgeChipScaleTest {
  @Test
  fun trialKeepsHoursUntilMoreThanOneDayRemains() {
    assertEquals(
      PopopxBadgeChipScale.Hours,
      popopxBadgeChipScale(isTrial = true, permanent = false, remainingSeconds = 24 * 3_600),
    )
    assertEquals(
      PopopxBadgeChipScale.Days,
      popopxBadgeChipScale(isTrial = true, permanent = false, remainingSeconds = 47 * 3_600 + 3_599),
    )
    assertEquals(
      PopopxBadgeChipScale.Days,
      popopxBadgeChipScale(isTrial = true, permanent = false, remainingSeconds = 24 * 3_600 + 1),
    )
    assertEquals(
      PopopxBadgeChipScale.Days,
      popopxBadgeChipScale(isTrial = true, permanent = false, remainingSeconds = 2L * 86_400),
    )
  }

  @Test
  fun activePrintsWholeDaysOrThePermanentMarker() {
    assertEquals(
      PopopxBadgeChipScale.Days,
      popopxBadgeChipScale(isTrial = false, permanent = false, remainingSeconds = 1),
    )
    assertEquals(
      PopopxBadgeChipScale.Days,
      popopxBadgeChipScale(isTrial = false, permanent = false, remainingSeconds = 30L * 86_400),
    )
    assertEquals(
      PopopxBadgeChipScale.Permanent,
      popopxBadgeChipScale(isTrial = false, permanent = true, remainingSeconds = 0),
    )
  }

  @Test
  fun trialOutranksPermanentTheSameWayThePillDoes() {
    assertEquals(
      PopopxBadgeChipScale.Hours,
      popopxBadgeChipScale(isTrial = true, permanent = true, remainingSeconds = 0),
    )
  }
}
