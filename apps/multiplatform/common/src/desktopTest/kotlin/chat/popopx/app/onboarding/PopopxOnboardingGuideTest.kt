package chat.popopx.app.onboarding

import chat.popopx.common.views.onboarding.OnboardingHandGuideMode
import chat.popopx.common.views.onboarding.popopxOnboardingCommitmentsAutoScrollTarget
import chat.popopx.common.views.onboarding.popopxOnboardingNetworkGuide
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PopopxOnboardingGuideTest {
  @Test
  fun networkGuideSwipesWhileContentRemainsBelowAndTapsAtTheBottom() {
    assertEquals(OnboardingHandGuideMode.SWIPE_DOWN, popopxOnboardingNetworkGuide(0, 640))
    assertEquals(OnboardingHandGuideMode.SWIPE_DOWN, popopxOnboardingNetworkGuide(639, 640))
    assertEquals(OnboardingHandGuideMode.TAP, popopxOnboardingNetworkGuide(640, 640))
    assertEquals(OnboardingHandGuideMode.TAP, popopxOnboardingNetworkGuide(0, 0))
    assertEquals(OnboardingHandGuideMode.SWIPE_DOWN, popopxOnboardingNetworkGuide(0, Int.MAX_VALUE))
  }

  @Test
  fun commitmentsAutoScrollTriggersOnlyWhenAllThreeAreCheckedAndMoreContentRemains() {
    assertEquals(800, popopxOnboardingCommitmentsAutoScrollTarget(true, 800, 120))
    assertNull(popopxOnboardingCommitmentsAutoScrollTarget(false, 800, 120))
    assertNull(popopxOnboardingCommitmentsAutoScrollTarget(true, 800, 800))
    assertNull(popopxOnboardingCommitmentsAutoScrollTarget(true, 0, 0))
    assertNull(popopxOnboardingCommitmentsAutoScrollTarget(true, Int.MAX_VALUE, 0))
  }
}
