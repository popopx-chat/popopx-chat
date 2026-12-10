package chat.popopx.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.views.helpers.AnimatedViewState
import chat.popopx.common.views.onboarding.OnboardingStage
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The two seams the macOS workbench needs in shared code. The :desktop module installs them in
 * Main.kt before showApp(), so every line of shell UI stays in desktop/jvmMain and the Android
 * lane keeps compiling the same shared tree.
 */
object PopopxDesktopHost {
  /** Replaces the legacy three-column DesktopScreen when non-null. */
  var workbench: (@Composable (MutableStateFlow<AnimatedViewState>) -> Unit)? = null

  /** Replaces the desktop onboarding wizard when non-null (DB passphrase setup stays on the legacy path). */
  var onboarding: (@Composable (OnboardingStage) -> Unit)? = null

  /** Menu bar / tray / shortcut entry points, installed by the workbench. */
  var intents: PopopxDesktopIntents? = null

  /**
   * Sidebar visibility, owned here because the View menu and the workbench must read the same
   * value; sidebars.md asks for Hide/Show Sidebar commands in the View menu, and the label of the
   * command follows this state.
   */
  var sidebarVisible by mutableStateOf(true)
}

interface PopopxDesktopIntents {
  fun openSearch()
  fun newConnection()
  fun openSettings()
  fun selectTab(index: Int)
  fun toggleSidebar()
  fun openLinkedDevices()
  fun openUserSwitcher()
}
