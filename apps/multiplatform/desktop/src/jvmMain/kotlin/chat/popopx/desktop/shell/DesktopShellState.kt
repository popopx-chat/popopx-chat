package chat.popopx.desktop.shell

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.PopopxDesktopHost
import chat.popopx.common.PopopxDesktopIntents
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.tabs.PopopxTab

/**
 * Single-window shell state. The menu bar, tray and the workbench all address the same object, which
 * is why it is a process-wide singleton rather than a remember{}: intents must be installable before
 * showApp() composes anything.
 */
object DesktopShellState : PopopxDesktopIntents {
  var selectedTabOrdinal by mutableStateOf(PopopxTab.CHATS.ordinal)
  var searchVisible by mutableStateOf(false)

  /** One-shot counters: the workbench observes them in LaunchedEffect and opens the matching modal. */
  var settingsRequest by mutableStateOf(0)
  var newConnectionRequest by mutableStateOf(0)
  var voucherRequest by mutableStateOf(0)
  var linkedDevicesRequest by mutableStateOf(0)
  var embeddedDevicesRequest by mutableStateOf(0)
  var userSwitcherRequest by mutableStateOf(0)

  val selectedTab: PopopxTab get() = PopopxTab.fromOrdinal(selectedTabOrdinal)

  override fun openSearch() {
    searchVisible = true
  }

  override fun newConnection() {
    selectedTabOrdinal = PopopxTab.CHATS.ordinal
    newConnectionRequest++
  }

  override fun openSettings() {
    settingsRequest++
  }

  override fun selectTab(index: Int) {
    selectedTabOrdinal = index.coerceIn(0, PopopxTab.entries.lastIndex)
    searchVisible = false
    // A module switch must dismiss the middle-column drawer (e.g. "Authorization for this Mac"):
    // otherwise the panel keeps covering the new module and the rail reads as dead.
    ModalManager.start.closeModals()
  }

  override fun toggleSidebar() {
    PopopxDesktopHost.sidebarVisible = !PopopxDesktopHost.sidebarVisible
  }

  override fun openLinkedDevices() {
    linkedDevicesRequest++
  }

  override fun openUserSwitcher() {
    userSwitcherRequest++
  }

  fun openEmbeddedDevices() {
    embeddedDevicesRequest++
  }

  /** Drop pending one-shot requests; sign-out must not leak an intent into the next link. */
  fun resetOneShots() {
    settingsRequest = 0
    newConnectionRequest = 0
    voucherRequest = 0
    linkedDevicesRequest = 0
    embeddedDevicesRequest = 0
    userSwitcherRequest = 0
  }

  fun openVoucher() {
    voucherRequest++
  }
}
