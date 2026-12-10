package chat.popopx.common.commerce

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import chat.popopx.common.model.ChatType
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.views.commerce.PopopxEntitlementView
import chat.popopx.common.views.commerce.entPlanPurchaseAllowed
import chat.popopx.common.views.helpers.AlertManager
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.ModalViewId
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.StringResource
import kotlinx.coroutines.delay

/** The server-communication operation a blocked user attempted; mirrors the Android line. */
enum class PopopxMembershipAction(val rawValue: String) {
  SEND_MESSAGE("sendMessage"),
  CONNECT("connect"),
  CREATE_GROUP("createGroup"),
  CREATE_CHANNEL("createChannel"),
  CALL("call"),
  ;
}

/**
 * The membership phases the trial gate distinguishes, mirroring Android `PopopxMembershipPhase` and
 * adding the paid flavour of expiry: a lit subscription (MEMBER) always wins over the 72-hour pioneer
 * trial, the trial itself is TRIAL_ACTIVE until it runs out, a dormant install that has ever bought or
 * redeemed badge time is SUBSCRIPTION_EXPIRED, and one that never spent anything is TRIAL_EXPIRED —
 * only after a trial was actually claimed; before the first claim the gate stays open.
 */
enum class PopopxMembershipPhase {
  MEMBER,
  TRIAL_ACTIVE,
  TRIAL_EXPIRED,
  SUBSCRIPTION_EXPIRED;

  /** Both dormant flavours pause writes; they differ only in the copy that explains why. */
  val isExpired: Boolean get() = this == TRIAL_EXPIRED || this == SUBSCRIPTION_EXPIRED
}

/**
 * The pure phase mapping. [badgePhase] is never an expired Active — `phaseFor` demotes those to
 * Dormant — so any lit stamp (trial days, bought or redeemed 1000+ days) stays MEMBER/TRIAL_ACTIVE,
 * and the dormant flavour is decided by history: paid before means the subscription ran out.
 */
fun popopxMembershipPhase(
  badgePhase: PopopxBadgePhase,
  trialClaimed: Boolean,
  paidHistory: Boolean,
): PopopxMembershipPhase =
  when (badgePhase) {
    is PopopxBadgePhase.Active -> PopopxMembershipPhase.MEMBER
    is PopopxBadgePhase.Trial -> PopopxMembershipPhase.TRIAL_ACTIVE
    PopopxBadgePhase.Dormant -> when {
      paidHistory -> PopopxMembershipPhase.SUBSCRIPTION_EXPIRED
      trialClaimed -> PopopxMembershipPhase.TRIAL_EXPIRED
      else -> PopopxMembershipPhase.TRIAL_ACTIVE
    }
  }

private fun popopxMembershipPhaseFromBadge(): PopopxMembershipPhase {
  val badge = PopopxBadgeManager.shared
  return popopxMembershipPhase(badge.effectivePhase(), badge.hasClaimedTrial(), badge.hasPaidHistory())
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

  /** The one entitlement predicate the assistant's send paths read; mirrors the Android line. */
  fun isMember(): Boolean = !phase().isExpired

  /** Action-shaped gate for the confirmed-send paths; same rule as [blocksSend], named per action. */
  fun allows(action: PopopxMembershipAction): Boolean {
    if (!enforced || !phase().isExpired) return true
    Log.i(TAG, "membership: blocked ${action.rawValue}")
    return false
  }

  fun blocksSend(chatType: ChatType?): Boolean =
    enforced && chatType != ChatType.Local && phase().isExpired

  fun blocksCreateChat(): Boolean = enforced && phase().isExpired

  companion object {
    val shared: PopopxMembershipGate by lazy { PopopxMembershipGate() }
  }
}

/**
 * The copy each dormant flavour prints. Banner, blocked alert and composer lock all read from here,
 * so a subscription expiry can never borrow the trial's wording or the other way round.
 */
class PopopxMembershipCopy(
  val bannerTitle: StringResource,
  val bannerDesc: StringResource,
  val sendPaused: StringResource,
  val sendPausedDesc: StringResource,
  val cta: StringResource,
)

fun popopxMembershipCopy(phase: PopopxMembershipPhase): PopopxMembershipCopy =
  if (phase == PopopxMembershipPhase.SUBSCRIPTION_EXPIRED) {
    PopopxMembershipCopy(
      bannerTitle = MR.strings.subscription_expired_banner_title,
      bannerDesc = MR.strings.subscription_expired_banner_desc,
      sendPaused = MR.strings.subscription_expired_send_paused,
      sendPausedDesc = MR.strings.subscription_expired_send_paused_desc,
      cta = MR.strings.subscription_expired_cta,
    )
  } else {
    PopopxMembershipCopy(
      bannerTitle = MR.strings.trial_expired_banner_title,
      bannerDesc = MR.strings.trial_expired_banner_desc,
      sendPaused = MR.strings.trial_expired_send_paused,
      sendPausedDesc = MR.strings.trial_expired_send_paused_desc,
      cta = MR.strings.trial_expired_cta,
    )
  }

/** The one "expired" dialog: explains the pause in the right flavour and leads to the entitlement page. */
fun showPopopxMembershipBlockedAlert() {
  val copy = popopxMembershipCopy(PopopxMembershipGate.shared.phase())
  AlertManager.shared.showAlertDialogStacked(
    title = generalGetString(copy.bannerTitle),
    text = generalGetString(copy.sendPausedDesc),
    confirmText = generalGetString(if (entPlanPurchaseAllowed()) copy.cta else MR.strings.ent_title),
    onConfirm = { ModalManager.start.showCustomModal(id = ModalViewId.ENTITLEMENT) { close -> PopopxEntitlementView(close) } },
    dismissText = generalGetString(MR.strings.cancel_verb),
  )
}

/**
 * The live phase, recomposed two ways: a 30-second heartbeat catches time running out while the
 * screen is open, and because the badge manager's phase/record/inherited are Compose state, reading
 * them here also subscribes this call to activation — a redeemed gift card opens the composer in the
 * same frame instead of waiting for the next tick.
 */
@Composable
fun rememberPopopxMembershipPhase(gate: PopopxMembershipGate = PopopxMembershipGate.shared): PopopxMembershipPhase {
  var tick by remember { mutableStateOf(0) }
  LaunchedEffect(Unit) {
    PopopxBadgeManager.shared.loadIfNeeded()
    while (true) {
      delay(30_000)
      tick += 1
    }
  }
  val live = Triple(
    PopopxBadgeManager.shared.phase,
    PopopxBadgeManager.shared.record,
    PopopxBadgeManager.shared.inherited,
  )
  return remember(tick, live) { gate.phase() }
}

@Composable
fun rememberPopopxMembershipExpired(gate: PopopxMembershipGate = PopopxMembershipGate.shared): Boolean =
  gate.enforced && rememberPopopxMembershipPhase(gate).isExpired
