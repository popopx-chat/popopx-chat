package chat.popopx.app.ui

import chat.popopx.common.views.tabs.PopopxTab
import chat.popopx.common.views.tabs.popopxTabBarVisible
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// The bottom bar's composing predicate: visible on the four shell tabs while no conversation covers
// the shell, hidden under an open chat (iOS presents it full-screen over the shell) and on the
// Cabin plaza (iOS `meshHallTabBarHidden`). A desktop composition never renders the CABIN slot, but
// the predicate is shared, so it is pinned here.
class PopopxTabBarVisibilityTest {
  private val shellTabs = PopopxTab.entries.filter { it != PopopxTab.CABIN }

  @Test
  fun theBarShowsOnEveryShellTabWithoutAConversation() {
    assertEquals(4, shellTabs.size)
    shellTabs.forEach { tab ->
      assertTrue(popopxTabBarVisible(tab, chatOpen = false), "$tab")
    }
  }

  @Test
  fun anOpenConversationHidesTheBarOnEveryTab() {
    PopopxTab.entries.forEach { tab ->
      assertFalse(popopxTabBarVisible(tab, chatOpen = true), "$tab")
    }
  }

  @Test
  fun theCabinPlazaHidesTheBarWithNoConversationOpen() {
    assertFalse(popopxTabBarVisible(PopopxTab.CABIN, chatOpen = false))
    // Control: the neighbouring slot with the same inputs stays visible, so a predicate that always
    // returned false could not pass as this being green.
    assertTrue(popopxTabBarVisible(PopopxTab.CHATS, chatOpen = false))
  }
}
