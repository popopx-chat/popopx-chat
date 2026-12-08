package chat.popopx.common.commerce

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.popopx.common.model.ChatType
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.views.commerce.PopopxEntitlementView
import chat.popopx.common.views.helpers.AlertManager
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.ModalViewId
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import kotlinx.coroutines.delay

/**
 * The membership phases the trial gate distinguishes, mirroring Android `PopopxMembershipPhase`:
 * a lit subscription (MEMBER) always wins over the 72-hour pioneer trial; the trial itself is
 * TRIAL_ACTIVE until it runs out, and TRIAL_EXPIRED only after a trial was actually claimed —
 * before the first claim the gate stays open (the trial is issued during onboarding).
 */
enum class PopopxMembershipPhase { MEMBER, TRIAL_ACTIVE, TRIAL_EXPIRED }

/** The pure phase mapping; [badgePhase] is never an expired Trial — `phaseFor` demotes those to Dormant. */
fun popopxMembershipPhase(badgePhase: PopopxBadgePhase, trialClaimed: Boolean): PopopxMembershipPhase =
  when (badgePhase) {
    is PopopxBadgePhase.Active -> PopopxMembershipPhase.MEMBER
    is PopopxBadgePhase.Trial -> PopopxMembershipPhase.TRIAL_ACTIVE
    PopopxBadgePhase.Dormant -> if (trialClaimed) PopopxMembershipPhase.TRIAL_EXPIRED else PopopxMembershipPhase.TRIAL_ACTIVE
  }

private fun popopxMembershipPhaseFromBadge(): PopopxMembershipPhase {
  val badge = PopopxBadgeManager.shared
  return popopxMembershipPhase(badge.effectivePhase(), badge.hasClaimedTrial())
}

/**
 * Fail-closed trial gate shared by the composer and the send/create business calls, the macOS
 * counterpart of Android's phase guards. Expiry never hides history or settings — it only stops
 * writes into the network.
 */
class PopopxMembershipGate(
  val enforced: Boolean = appPlatform.isDesktop,
  private val phaseProvider: () -> PopopxMembershipPhase = ::popopxMembershipPhaseFromBadge,
) {
  fun phase(): PopopxMembershipPhase = phaseProvider()

  fun blocksSend(chatType: ChatType?): Boolean =
    enforced && chatType != ChatType.Local && phase() == PopopxMembershipPhase.TRIAL_EXPIRED

  fun blocksCreateChat(): Boolean = enforced && phase() == PopopxMembershipPhase.TRIAL_EXPIRED

  companion object {
    val shared: PopopxMembershipGate by lazy { PopopxMembershipGate() }
  }
}

/** The one "trial expired" dialog: explains the pause and leads to the entitlement page. */
fun showPopopxMembershipBlockedAlert() {
  AlertManager.shared.showAlertDialogStacked(
    title = generalGetString(MR.strings.trial_expired_banner_title),
    text = generalGetString(MR.strings.trial_expired_send_paused_desc),
    confirmText = generalGetString(MR.strings.trial_expired_cta),
    onConfirm = { ModalManager.start.showCustomModal(id = ModalViewId.ENTITLEMENT) { close -> PopopxEntitlementView(close) } },
    dismissText = generalGetString(MR.strings.cancel_verb),
  )
}

/**
 * Composition mirror of the gate with a 30-second heartbeat, so a trial that runs out while the
 * screen is open closes the composer and raises the banner without a restart.
 */
@Composable
fun rememberPopopxMembershipExpired(gate: PopopxMembershipGate = PopopxMembershipGate.shared): Boolean {
  var tick by remember { mutableStateOf(0) }
  LaunchedEffect(Unit) {
    while (true) {
      delay(30_000)
      tick += 1
    }
  }
  return remember(tick) { gate.enforced && gate.phase() == PopopxMembershipPhase.TRIAL_EXPIRED }
}

@Composable
fun rememberPopopxMembershipSendBlocked(chatType: ChatType?, gate: PopopxMembershipGate = PopopxMembershipGate.shared): Boolean {
  var tick by remember { mutableStateOf(0) }
  LaunchedEffect(Unit) {
    while (true) {
      delay(30_000)
      tick += 1
    }
  }
  return remember(tick, chatType) { gate.blocksSend(chatType) }
}
