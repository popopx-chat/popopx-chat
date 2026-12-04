package chat.popopx.common.commerce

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
  fun isMember(now: Long = nowMs()): Boolean = hasActiveSubscription || isTrialActive(now) || badge.phase(now).isLit

  /**
   * The single interception entry (`:629-639`): true = proceed; false = blocked, and the paywall has been requested.
   * Callers are the user-action choke points only — background receipt paths are not the user speaking.
   */
  @Synchronized
  fun allows(action: PopopxMembershipAction, now: Long = nowMs()): Boolean {
    if (!appPlatform.isAndroid) return true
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
