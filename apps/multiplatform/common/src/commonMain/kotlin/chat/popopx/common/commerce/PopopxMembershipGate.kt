package chat.popopx.common.commerce

import chat.popopx.common.model.ChatType
import chat.popopx.common.model.ComposedMessage
import chat.popopx.common.model.MsgContent
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.platform.settings
import com.russhwolf.settings.Settings
import kotlinx.coroutines.flow.MutableStateFlow

/** The server-communication operation a blocked user attempted (`PopopxStoreKitManager.swift:528-534`). */
enum class PopopxMembershipAction(val rawValue: String) {
  SEND_MESSAGE("sendMessage"),
  CONNECT("connect"),
  CREATE_GROUP("createGroup"),
  CREATE_CHANNEL("createChannel"),
  CALL("call"),
}

/**
 * The four states the UI renders for the entitlement: a member (subscription, pass or any lit badge
 * record), inside the 72-hour trial window, past it having never paid (the pioneer-trial state), or
 * past a once-live entitlement — the 2026-12-08 three-platform split: a user whose subscription,
 * pass or redeemed days have run out must be told THAT, not told their never-tried trial expired.
 */
enum class PopopxMembershipPhase {
  MEMBER,
  TRIAL_ACTIVE,
  TRIAL_EXPIRED,
  SUBSCRIPTION_EXPIRED,
  ;

  /** Both post-entitlement states lock sending; they differ only in the words shown. */
  val isExpired: Boolean get() = this == TRIAL_EXPIRED || this == SUBSCRIPTION_EXPIRED
}

/**
 * The membership entitlement — the Kotlin form of `PopopxMembershipGate` (`PopopxStoreKitManager.swift:537-664`).
 *
 * ### The rule (product ruling 2026-12-03)
 * A lit badge — an active store subscription, a one-time pass, a redeemed gift voucher or a credit exchange — **or**
 * the first 72 hours after this installation first opened the app. On iOS the "subscription" half is a StoreKit
 * entitlement query; Android has no such query, so the badge record itself is the entitlement receipt (the foss
 * channel stops at voucher redemption, D-C), and [refreshSubscription] exists only for the Play channel to cache
 * its own answer.
 *
 * ### The trial anchor is written once, and is ThisDeviceOnly
 * [PopopxCommerceKeys.MEMBERSHIP_FIRST_ENABLED] holds the first-enabled instant as decimal milliseconds. Writing it
 * once is what keeps a reinstall from restarting the trial (Android's backup-excluded preferences store plays the
 * Keychain's `ThisDeviceOnly` role). When the slot can neither be read nor written the trial is treated as
 * RUNNING — a storage hiccup must never lock a paying user out of chat (`:545-551`).
 *
 * ### What is gated and what is not
 * Only server communication: send, connect, create group/channel, call. Opening the app, local history, settings and
 * backup export are never touched — a paywall in front of data the user already has is the ugliest form of
 * App Store 3.1.1 (`:553-557`).
 *
 * ### Desktop
 * [allows] answers true everywhere except Android, so the desktop tree and its snapshot baselines never see a gate.
 */
class PopopxMembershipGate(
  private val defaults: Settings = settings,
  private val store: PopopxCommerceStore = PopopxCommerceStore(defaults),
  private val badge: PopopxBadgeManager = PopopxBadgeManager.shared,
  /** The wall clock in milliseconds; injected so the expiry path is testable (`:618`). */
  private val nowMs: () -> Long = { commerceNowMs() },
  /**
   * Whether [allows] enforces the gate. Production reads the platform (Android only); tests inject
   * `true` so the blocked paths are assertable on the desktop JVM.
   */
  private val enforced: Boolean = appPlatform.isAndroid,
) {

  /**
   * The root asks for the membership paywall while this is true (`:562-564`). Set only by a blocked action — the
   * capsule's and the Me page's own entries open the paywall directly, never through here.
   */
  val paywallRequested = MutableStateFlow(false)

  /** The Play channel's cached store answer (`:566-568`); a stale `false` only ever means "show the paywall once more". */
  @Volatile
  var hasActiveSubscription: Boolean = false
    private set

  // MARK: the decision

  /** The trial window end, or null exactly on the fail-open path (`:610-613`). */
  fun trialEndsAtMs(now: Long = nowMs()): Long? {
    val anchor = loadOrRecordFirstEnabledAt(now) ?: return null
    return anchor + PopopxCommerceLimits.TRIAL_SECONDS * 1_000
  }

  fun isTrialActive(now: Long = nowMs()): Boolean {
    val endsAt = trialEndsAtMs(now) ?: return true
    return now < endsAt
  }

  /** The one entitlement predicate every view and interceptor reads (`:622`). */
  fun isMember(now: Long = nowMs()): Boolean = !phase(now).isExpired

  /**
   * The UI-facing state, derived from the same predicate [isMember] uses: a lit subscription/badge is
   * MEMBER, a running trial window is TRIAL_ACTIVE, and everything else is expired — TRIAL_EXPIRED
   * when this install never held a paid or redeemed entitlement, SUBSCRIPTION_EXPIRED when it did
   * (the 2026-12-08 split: "your subscription ran out" and "your free trial ran out" are different
   * sentences, and the send lock, home capsule, banner and composer copy all name the right one).
   */
  fun phase(now: Long = nowMs()): PopopxMembershipPhase = when {
    hasActiveSubscription || badge.phase(now).isLit -> PopopxMembershipPhase.MEMBER
    isTrialActive(now) -> PopopxMembershipPhase.TRIAL_ACTIVE
    hasEverBeenEntitled() -> PopopxMembershipPhase.SUBSCRIPTION_EXPIRED
    else -> PopopxMembershipPhase.TRIAL_EXPIRED
  }

  /**
   * "Was this install ever a customer": the write-once marker every non-trial activation writes
   * ([PopopxBadgeManager.activate]), or an expired store-subscription row (kept after expiry on
   * purpose, `PopopxBadgeManager.subscriptionEntitlement`). Both survive the record demotion that
   * erases the badge itself. A storage hiccup answers false, which only degrades the copy to the
   * trial wording — it never changes whether sending is allowed ([isMember] is the same for both).
   */
  @Synchronized
  fun hasEverBeenEntitled(): Boolean =
    store.containsSecret(PopopxCommerceKeys.MEMBERSHIP_EVER_ENTITLED) ||
      store.readSubscriptionEntitlement() != null

  /**
   * The single interception entry (`:629-639`): true = proceed; false = blocked, and the paywall has been requested.
   * Callers are the user-action choke points only — background receipt paths are not the user speaking.
   */
  @Synchronized
  fun allows(action: PopopxMembershipAction, now: Long = nowMs()): Boolean {
    if (!enforced) return true
    if (isMember(now)) return true
    Log.i(TAG, "membership: blocked ${action.rawValue}")
    paywallRequested.value = true
    return false
  }

  /** Called by the Play channel after a purchase/restore settles; the badge record stays the durable answer. */
  fun refreshSubscription(active: Boolean) {
    hasActiveSubscription = active
  }

  /** Dismissal from the paywall host; a stale request would re-open the sheet on the next recomposition. */
  fun acknowledgePaywall() {
    paywallRequested.value = false
  }

  // MARK: the anchor

  /**
   * Load-or-record the anchor (`:642-664`). Unreadable-but-present is returned as null WITHOUT overwriting
   * (write-once) and lands on the fail-open path, which is the same answer iOS gives.
   */
  @Synchronized
  fun loadOrRecordFirstEnabledAt(now: Long = nowMs()): Long? {
    val stored = store.readSecret(PopopxCommerceKeys.MEMBERSHIP_FIRST_ENABLED)?.decodeToString()
    if (stored != null) return stored.trim().toLongOrNull()
    if (store.containsSecret(PopopxCommerceKeys.MEMBERSHIP_FIRST_ENABLED)) return null
    if (!store.writeSecret(now.toString().encodeToByteArray(), PopopxCommerceKeys.MEMBERSHIP_FIRST_ENABLED)) return null
    return now
  }

  companion object {
    val shared: PopopxMembershipGate = PopopxMembershipGate()
  }
}

/**
 * The one predicate every outbound message path passes through — compose send, forward, edit, share
 * and the internal senders. Private notes ([ChatType.Local]) never touch the gate: writing into the
 * local folder is not server communication, and a paywall in front of data the user already has is
 * exactly what the product ruling forbids. A refused send never reaches SMP.
 *
 * Protocol machine lines are exempt: when every [composedMessages] entry is a text the shared
 * suppression criterion ([PopopxSysMarker.isSignalText] — commerce frames, eco control frames,
 * eco uplinks) recognises, the send is background signalling (redemption REQ/ACK receipts, badge
 * grants), not the user speaking. iOS never blocks these because its gate sits on user-action
 * choke points only; Android's gate sits at the send dispatch every path funnels through, so the
 * machine-line exemption is what keeps the trial lock from strangling redemption itself
 * (2026-12-08: a locked trial could neither paste-redeem nor tap the in-chat badge card).
 */
fun popopxMembershipAllowsSend(
  chatType: ChatType,
  gate: PopopxMembershipGate = PopopxMembershipGate.shared,
  composedMessages: List<ComposedMessage>? = null,
): Boolean = chatType == ChatType.Local || popopxIsMachineLineSend(composedMessages) ||
  gate.allows(PopopxMembershipAction.SEND_MESSAGE)

/** True when the whole send is protocol signalling: non-empty, all plain texts, all machine lines. */
fun popopxIsMachineLineSend(composedMessages: List<ComposedMessage>?): Boolean {
  val messages = composedMessages ?: return false
  if (messages.isEmpty()) return false
  return messages.all { composed ->
    val content = composed.msgContent
    content is MsgContent.MCText && PopopxSysMarker.isSignalText(content.text)
  }
}

/** True when the chat composer must replace its input surface with the expired notice (either kind). */
fun popopxComposeSendLocked(
  chatType: ChatType,
  phase: PopopxMembershipPhase,
  android: Boolean = appPlatform.isAndroid,
): Boolean = android && chatType != ChatType.Local && phase.isExpired

/** True when the home surface shows the expired capsule and the warning banner (either kind). */
fun popopxExpiredHomeBadgeVisible(
  phase: PopopxMembershipPhase,
  android: Boolean = appPlatform.isAndroid,
): Boolean = android && phase.isExpired
