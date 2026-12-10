package chat.popopx.desktop.shell

import chat.popopx.common.PopopxDesktopHost
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.tabs.PopopxTab
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class DesktopShellStateTest {
  @AfterTest
  fun restoreSidebar() {
    PopopxDesktopHost.sidebarVisible = true
    ModalManager.start.closeModals()
    DesktopShellState.resetOneShots()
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

  @Test
  fun selectTabDismissesStartDrawer() {
    // The "Authorization for this Mac" drawer lives in ModalManager.start; a rail click must close
    // it and switch the module, or the middle column stays blocked by the dead half panel.
    ModalManager.start.showCustomModal { }
    assertEquals(1, ModalManager.start.openModalCount())
    DesktopShellState.searchVisible = true
    DesktopShellState.selectTab(PopopxTab.CONTACTS.ordinal)
    assertEquals(0, ModalManager.start.openModalCount())
    assertEquals(PopopxTab.CONTACTS.ordinal, DesktopShellState.selectedTabOrdinal)
    assertFalse(DesktopShellState.searchVisible)
    DesktopShellState.selectTab(PopopxTab.CHATS.ordinal)
  }

  @Test
  fun resetOneShotsZeroesEveryPendingIntent() {
    // Sign-out runs this so an intent clicked during the scan gate cannot fire on re-entry.
    DesktopShellState.openSettings()
    DesktopShellState.newConnection()
    DesktopShellState.openLinkedDevices()
    DesktopShellState.openEmbeddedDevices()
    DesktopShellState.openUserSwitcher()
    DesktopShellState.resetOneShots()
    assertEquals(0, DesktopShellState.settingsRequest)
    assertEquals(0, DesktopShellState.newConnectionRequest)
    assertEquals(0, DesktopShellState.voucherRequest)
    assertEquals(0, DesktopShellState.linkedDevicesRequest)
    assertEquals(0, DesktopShellState.embeddedDevicesRequest)
    assertEquals(0, DesktopShellState.userSwitcherRequest)
  }

  @Test
  fun openUserSwitcherBumpsItsOneShotCounter() {
    DesktopShellState.resetOneShots()
    DesktopShellState.openUserSwitcher()
    assertEquals(1, DesktopShellState.userSwitcherRequest)
    DesktopShellState.openUserSwitcher()
    assertEquals(2, DesktopShellState.userSwitcherRequest)
  }
}
