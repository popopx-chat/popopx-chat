package chat.popopx.common

import androidx.compose.runtime.Composable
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
}

interface PopopxDesktopIntents {
  fun openSearch()
  fun newConnection()
  fun openSettings()
  fun selectTab(index: Int)
}
