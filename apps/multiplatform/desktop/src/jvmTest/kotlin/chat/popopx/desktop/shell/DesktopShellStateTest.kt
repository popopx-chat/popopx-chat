package chat.popopx.desktop.shell

import chat.popopx.common.PopopxDesktopHost
import chat.popopx.common.views.tabs.PopopxTab
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopShellStateTest {
  @AfterTest
  fun restoreSidebar() {
    PopopxDesktopHost.sidebarVisible = true
  }

  @Test
  fun toggleSidebarFlipsSharedVisibility() {
    val before = PopopxDesktopHost.sidebarVisible
    DesktopShellState.toggleSidebar()
    assertEquals(!before, PopopxDesktopHost.sidebarVisible)
    DesktopShellState.toggleSidebar()
    assertEquals(before, PopopxDesktopHost.sidebarVisible)
  }

  @Test
  fun selectTabClampsToValidRange() {
    DesktopShellState.selectTab(-5)
    assertEquals(0, DesktopShellState.selectedTabOrdinal)
    DesktopShellState.selectTab(99)
    assertEquals(PopopxTab.entries.lastIndex, DesktopShellState.selectedTabOrdinal)
    assertEquals(PopopxTab.entries.last(), DesktopShellState.selectedTab)
    DesktopShellState.selectTab(PopopxTab.CHATS.ordinal)
  }

  @Test
  fun newConnectionSwitchesToChatsAndBumpsCounter() {
    DesktopShellState.selectTab(PopopxTab.ME.ordinal)
    val before = DesktopShellState.newConnectionRequest
    DesktopShellState.newConnection()
    assertEquals(PopopxTab.CHATS.ordinal, DesktopShellState.selectedTabOrdinal)
    assertEquals(before + 1, DesktopShellState.newConnectionRequest)
  }
}
