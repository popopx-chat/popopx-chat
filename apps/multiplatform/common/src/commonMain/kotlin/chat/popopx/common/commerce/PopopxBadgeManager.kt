package chat.popopx.common.commerce

import chat.popopx.common.platform.settings
import com.russhwolf.settings.Settings

/**
 * The single writer of the badge record — the Kotlin form of `PopopxBadgeManager`
 * (`apps/ios/Shared/Features/BadgeCredits/PopopxBadgeManager.swift`).
 *
 * ### There are only three states, and they do not live in the UI
 * `PopopxBadgePhase` is derived from the record + the current time, and [phase] is the only derivation entry.
 * Views read the phase, never the dates: a view that computes "how many days left" itself drifts the moment it
 * takes its own clock reading (`:8-12`).
 *
 * ### What the expiry downgrade does and does not do
 * Does: clear the badge record, grey out the capsule. Does not: touch connections, contacts or history — the
 * badge was never an "encryption switch" (`:14-21`). `trialGuard` is KEPT on demotion: deleting it would amount to
 * allowing a second claim (`:135-141`).
 *
 * ### The trial's anti-replay, Android-side
 * iOS writes the DeviceCheck token (or its local fallback digest) into `trialGuard` BEFORE the record
 * (`:159-176`): the other order gives "badge lit but the marker never written", and a crash right after that
 * yields a second 72 hours. Here the guard token is the install identity (a UUID minted once into its own secret
 * slot, [PopopxCommerceKeys.INSTALL_IDENTITY]); there is no DeviceCheck equivalent and no server to verify one,
 * so the local fingerprint IS the defence, stated once and not dressed up as hardware attestation.
 */
class PopopxBadgeManager(
  private val defaults: Settings = settings,
  private val store: PopopxCommerceStore = PopopxCommerceStore(defaults),
  /** The wall clock in milliseconds; injected so stacking and expiry are testable (`:163`). */
  private val nowMs: () -> Long = { commerceNowMs() },
) {

  /** Digests of store receipts already lit in this process (`:60-62`), the first of the two pass re-delivery guards. */
  private val settledReceiptDigests: MutableSet<String> = mutableSetOf()

  // MARK: reading

  /** The record currently in force, demoting an expired one first, so no caller sees a stale lit record. */
  @Synchronized
  fun record(): PopopxBadgeRecord? {
    val existing = store.readBadgeRecord() ?: return null
    if (existing.expiresAtMs <= nowMs()) {
      demoteExpired()
      return null
    }
    return existing
  }

  /**
   * The phase at [now], demoting on expiry — the ONLY derivation (`:105-116`). A record whose expiry has passed is
   * removed here rather than answered as "0 seconds left".
   */
  @Synchronized
  fun phase(now: Long = nowMs()): PopopxBadgePhase {
    val existing = store.readBadgeRecord() ?: return PopopxBadgePhase.Dormant
    val next = PopopxBadgePhase.phaseFor(existing, now)
    if (!next.isLit) {
      demoteExpired()
      return PopopxBadgePhase.Dormant
    }
    return next
  }

  private fun demoteExpired() {
    store.removeSecret(PopopxCommerceKeys.BADGE_RECORD)
  }

  /**
   * Claim eligibility, derived from the storage facts rather than a view's guess (`:147-149`): no record AND no
   * trial guard. The guard survives demotion, so an expired trial can never be re-claimed.
   */
  @Synchronized
  fun canClaimPioneerTrial(): Boolean =
    store.readBadgeRecord() == null && !store.containsSecret(PopopxCommerceKeys.TRIAL_GUARD)

  // MARK: claiming

  /**
   * Claim the 72-hour pioneer node trial badge (`:147-176`). Succeeds once per install.
   *
   * Guard first, record second — the ordering is the anti-abuse defence itself (see the class KDoc). If the
   * record write then fails, the marker stays: the user misses this one trial (which they had not received anyway)
   * rather than the app owning a "retry until it succeeds" hole.
   */
  @Synchronized
  fun issuePioneerTrialIfNeeded(now: Long = nowMs()): PopopxBadgeRecord? {
    if (!canClaimPioneerTrial()) return null
    val guardToken = installIdentity() ?: return null
    if (!store.writeSecret(guardToken.encodeToByteArray(), PopopxCommerceKeys.TRIAL_GUARD)) return null
    return try {
      activate(
        period = PopopxNodeBadgePeriod.MONTHLY,
        source = PopopxBadgeSource.PIONEER_TRIAL,
        expiresAtMs = now + PopopxCommerceLimits.TRIAL_SECONDS * 1_000,
        receiptDigest = null,
        trialGuard = PopopxCommerceSignature.shortDigest(guardToken),
        now = now,
      )
    } catch (e: PopopxBadgeCreditsError) {
      null
    }
  }

  /**
   * This device's install fingerprint, minted once and never re-minted (`:1427-1429` for the slot): a re-mint
   * would change "this device claimed it" into "a device claimed it", which is the same as no guard at all.
   */
  @Synchronized
  fun installIdentity(): String? {
    val stored = store.readSecret(PopopxCommerceKeys.INSTALL_IDENTITY)?.decodeToString()
    if (stored != null && stored.isNotEmpty()) return stored
    val minted = commerceNewUuid()
    if (!store.writeSecret(minted.encodeToByteArray(), PopopxCommerceKeys.INSTALL_IDENTITY)) return null
    return minted
  }

  // MARK: lighting

  /**
   * The stacking start shared by the three "buy another stretch" legs (`:182-187`):
   * `max(current expiry, now) + period.days`. Renewing early is always a gain, never a loss.
   */
  @Synchronized
  fun stackedExpiryMs(period: PopopxNodeBadgePeriod, now: Long = nowMs()): Long =
    maxOf(now, store.readBadgeRecord()?.expiresAtMs ?: 0L) + period.days * PopopxCommerceLimits.DAY_MILLIS

  /**
   * The only writer of the badge record (`:199-236`). Five sources converge here; the subscription family passes
   * the store's own expiry, the other three pass [stackedExpiryMs]. The `max(passed-in, existing)` below is not a
   * third answer — it only guarantees no leg can shorten already bought time.
   */
  @Synchronized
  fun activate(
    period: PopopxNodeBadgePeriod,
    source: PopopxBadgeSource,
    expiresAtMs: Long,
    receiptDigest: String?,
    trialGuard: String? = null,
    now: Long = nowMs(),
  ): PopopxBadgeRecord {
    if (expiresAtMs <= now) throw PopopxBadgeCreditsError.ExpiryInPast
    val existing = store.readBadgeRecord()
    val candidate = PopopxBadgeRecord(
      period = period,
      source = source,
      issuedAtMs = minOf(now, existing?.issuedAtMs ?: now),
      expiresAtMs = maxOf(expiresAtMs, existing?.expiresAtMs ?: 0L),
      rotationIndex = existing?.rotationIndex ?: 0,
      receiptDigest = receiptDigest,
      trialGuard = trialGuard ?: existing?.trialGuard,
    )
    if (!store.writeBadgeRecord(candidate)) throw PopopxBadgeCreditsError.KeychainUnavailable
    return candidate
  }

  /**
   * Subscription delivery (`:238-253`): the store's expiry when it has one, the period's days otherwise. Apple
   * decides how long a subscription is worth; the days are only the fallback.
   */
  @Synchronized
  fun activateStoreSubscription(
    period: PopopxNodeBadgePeriod,
    receiptDigest: String,
    receiptExpiresAtMs: Long? = null,
    now: Long = nowMs(),
  ): PopopxBadgeRecord? {
    val existing = store.readBadgeRecord()
    if (existing?.receiptDigest == receiptDigest && existing.expiresAtMs > now) {
      settledReceiptDigests.add(receiptDigest)
      return existing
    }
    val expiry = receiptExpiresAtMs
      ?: (maxOf(now, existing?.expiresAtMs ?: 0L) + period.days * PopopxCommerceLimits.DAY_MILLIS)
    return try {
      activate(period, PopopxBadgeSource.APPLE_SUBSCRIPTION, expiry, receiptDigest, now = now)
        .also { settledReceiptDigests.add(receiptDigest) }
    } catch (e: PopopxBadgeCreditsError) {
      null
    }
  }

  /**
   * One-time pass delivery (`:268-286`): stacked time, with BOTH re-delivery guards — the in-process digest set,
   * and the record's own digest (which covers "lit but never finished, so a cold start re-delivers"). Returns
   * false when the digest had already lit, so the caller knows the transaction may still be finished.
   */
  @Synchronized
  fun activateStorePass(
    period: PopopxNodeBadgePeriod,
    receiptDigest: String,
    now: Long = nowMs(),
  ): Boolean {
    if (settledReceiptDigests.contains(receiptDigest)) return false
    if (store.readBadgeRecord()?.receiptDigest == receiptDigest) {
      settledReceiptDigests.add(receiptDigest)
      return false
    }
    try {
      activate(period, PopopxBadgeSource.STORE_PASS, stackedExpiryMs(period, now), receiptDigest, now = now)
    } catch (e: PopopxBadgeCreditsError) {
      return false
    }
    settledReceiptDigests.add(receiptDigest)
    return true
  }

  /**
   * Gift-voucher lighting (`:303-311`). The grant's own `expiresAtMs` is deliberately not used — it was computed on
   * the giver's clock and is only a signed promise of "how many days"; the days land through [stackedExpiryMs] on
   * the recipient's side so a voucher lying in chat for three days loses nothing (`:295-302`).
   */
  @Synchronized
  fun activate(grant: PopopxBadgeGrant, now: Long = nowMs()): PopopxBadgeRecord =
    activate(
      period = grant.period,
      source = PopopxBadgeSource.GIFTED_VOUCHER,
      expiresAtMs = stackedExpiryMs(grant.period, now),
      receiptDigest = PopopxCommerceSignature.shortDigest(grant.voucherId),
      now = now,
    )

  /** Credit-redemption lighting (`:313-321`): adds N days, never resets the remaining time to N days. */
  @Synchronized
  fun activateWithCredits(period: PopopxNodeBadgePeriod, now: Long = nowMs()): PopopxBadgeRecord =
    activate(
      period = period,
      source = PopopxBadgeSource.CREDITS_EXCHANGE,
      expiresAtMs = stackedExpiryMs(period, now),
      receiptDigest = null,
      now = now,
    )

  /** Refund delivery (`:288-294`): only the record lit by THIS receipt is cleared; the guard is kept. */
  @Synchronized
  fun revokeReceipt(receiptDigest: String) {
    if (store.readBadgeRecord()?.receiptDigest != receiptDigest) return
    store.removeSecret(PopopxCommerceKeys.BADGE_RECORD)
    settledReceiptDigests.remove(receiptDigest)
  }

  companion object {
    val shared: PopopxBadgeManager = PopopxBadgeManager()
  }
}
