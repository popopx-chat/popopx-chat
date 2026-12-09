package chat.popopx.desktop.pairing

import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.chatModel
import chat.popopx.common.views.database.stopChatAsync
import chat.popopx.common.views.helpers.AlertManager
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.onboarding.OnboardingStage
import chat.popopx.desktop.shell.DesktopShellState
import chat.popopx.res.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Signs the current user out of this Mac and hands the window back to the scan-authorization gate.
 *
 * The phone stays the primary profile. Sign-out ends the messaging session and revokes this Mac's
 * authorization — the persisted link record, the sync token and the phone roster — but keeps the
 * local profile and its data, so the same phone can authorize this Mac again without losing its
 * mirror. The device key survives too ([DesktopPairingStore.clear] with `locked = false`), so the
 * phone recognizes this Mac on the next scan.
 */
object DesktopSignOut {
  // Detached from composition: sign-out closes the Settings modal it was invoked from, and a
  // coroutine remembered by that composable would be cancelled at the next suspension.
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

  fun requestSignOut() {
    scope.launch { signOut() }
  }

  suspend fun signOut(): Boolean = withContext(Dispatchers.IO) {
    val stopFailure = runCatching { stopChatAsync(chatModel) }.exceptionOrNull()
    // Revoke the link before the UI flip, so the gate can never render the previous phone's card.
    DesktopPairingStore.clear(locked = false)
    DesktopLinkSync.reset()
    withContext(Dispatchers.Main) {
      ModalManager.closeAllModalsEverywhere()
      // One-shot counters are process-wide: an intent from before the gate (e.g. a Settings click
      // while the scan screen was up) would otherwise fire on the next entry and cover the
      // phase-two QR with a stale modal.
      DesktopShellState.resetOneShots()
      // The session belongs to the user who is leaving; keeping a stale host would make the next
      // link's phase-two prompt believe a live session already exists.
      chatModel.currentRemoteHost.value = null
      chatModel.remoteHostPairing.value = null
      chatModel.controller.appPrefs.onboardingStage.set(OnboardingStage.LinkAMobile)
      // The gate is still the goal even when the core refuses to stop; say so instead of leaving
      // a session running silently behind the scan screen.
      if (stopFailure != null) {
        Log.e(TAG, "sign out: stopping chat failed: ${stopFailure.message}")
        AlertManager.shared.showAlertMsg(
          generalGetString(MR.strings.error_stopping_chat),
          stopFailure.message ?: stopFailure.toString(),
        )
      }
    }
    stopFailure == null
  }
}
