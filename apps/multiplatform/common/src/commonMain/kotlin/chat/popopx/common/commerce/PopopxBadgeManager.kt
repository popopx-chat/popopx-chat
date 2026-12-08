package chat.popopx.common.commerce

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.settings
import com.russhwolf.settings.Settings
import kotlinx.serialization.Serializable

/**
 * The entitlement the phone handed this Mac over `PPXSYNC1|ENTITLEMENT_SNAPSHOT`, in the shape it was decrypted in.
 *
 * Kept apart from [PopopxBadgeRecord] on purpose: a record is this device's own purchase (`PopopxBadgeManager`
 * owns the write), while this row is a *cached statement of another device's account*. Clearing it on PPX-REVOKE
 * must not touch a locally bought badge, and expiring it must not delete the phone's truth — which is why the two
 * never share a slot.
 */
@Serializable
data class PopopxInheritedEntitlement(
  /** `trial` / `active` / `dormant`, as the phone spelled it. */
  val phaseWire: String,
  /** `m` / `y` / `lifetime` (the phone's tier spelling; null when dormant). */
  val tierWire: String? = null,
  val expiresAtMs: Long = 0L,
  val creditsBalance: Int = 0,
  /** The phone's own clock reading of the snapshot; it is both the staleness key and the watermark for credits. */
  val updatedAtMs: Long = 0L,
) {
  val isActive: Boolean get() = phaseWire.lowercase() == "active"
  val isTrial: Boolean get() = phaseWire.lowercase() == "trial"
  val isLit: Boolean get() = isActive || isTrial

  /** A lifetime tier never renders a countdown; the phone may still send a far-future expiry for arithmetic. */
  val isPermanent: Boolean
    get() = tierWire?.lowercase() == "lifetime" || tierWire?.lowercase() == "permanent"

  val period: PopopxNodeBadgePeriod
    get() = if (tierWire?.lowercase() == "y" || tierWire?.lowercase() == "annual" || tierWire?.lowercase() == "yearly") {
      PopopxNodeBadgePeriod.ANNUAL
    } else {
      PopopxNodeBadgePeriod.MONTHLY
    }
}

/**
 * The badge state machine of `PopopxBadgeManager.swift` (all 494 lines read), plus the desktop-only inherited
 * entitlement.
 *
 * ### One derivation, two witnesses
 * The local record and the inherited snapshot are both read here, and [effectivePhase] is the only place they are
 * combined: an **active** subscription always outranks a trial countdown, however long that trial has left — that
 * precedence is the user's rule, and it is implemented once so the header pill, the Me page and the detail sheet
 * cannot disagree. Within the same class the later expiry wins.
 *
 * ### Downgrade is lossless (`PopopxBadgeManager.swift:11-17`)
 * Expiry clears the badge record and greys the pill. It does not touch SMP connections, contacts, history or any
 * database row: the badge was never an encryption switch.
 *
 * ### Trial (72 h) anti-replay
 * The guard token is written BEFORE the badge, and the guard is never deleted on expiry (`:151-156`, `:136-137`):
 * deleting it with the badge would allow a second claim after every downgrade. On desktop the "DeviceCheck"
 * fallback (`:408-455`) collapses to the local install fingerprint, because there is no attested device identity
 * to ask for — the Keychain-surviving slot is the whole defence.
 */
class PopopxBadgeManager(
  private val defaults: Settings = settings,
  private val store: PopopxCommerceStore = PopopxCommerceStore(defaults),
  private val nowMs: () -> Long = { commerceNowMs() },
) {
  /** The only thing a view reads; it is updated in the same assignment frame as [record]/[inherited]. */
  var phase by mutableStateOf<PopopxBadgePhase>(PopopxBadgePhase.Dormant)
    private set

  /** This device's own record; nil = never claimed, or demoted after expiry. */
  var record by mutableStateOf<PopopxBadgeRecord?>(null)
    private set

  /** The phone's cached entitlement, or nil when never inherited / cleared by PPX-REVOKE. */
  var inherited by mutableStateOf<PopopxInheritedEntitlement?>(null)
    private set

  /**
   * Ever bought or redeemed badge time, loaded once from its own slot and kept after demotion —
   * the demotion deletes [record], so this flag is what still separates a lapsed subscription from
   * an ended trial when the next launch asks the membership gate.
   */
  var paidHistory by mutableStateOf(false)
    private set

  private var loaded = false

  @Synchronized
  fun loadIfNeeded() {
    if (loaded) return
    loaded = true
    record = store.readBadgeRecord()
    inherited = store.readInheritedEntitlement()
    paidHistory = store.containsSecret(PopopxCommerceKeys.PAID_HISTORY)
    val now = nowMs()
    demoteExpiredLocked(now)
    recomputeStateLocked(now)
  }

  /** The 30-second heartbeat's entry (`:119-130`). Also called after every purchase and inheritance. */
  @Synchronized
  fun recompute(now: Long = nowMs()) {
    loadIfNeeded()
    demoteExpiredLocked(now)
    recomputeStateLocked(now)
  }

  /** The combined phase of this device and the phone, with subscription-over-trial precedence. */
  @Synchronized
  fun effectivePhase(now: Long = nowMs()): PopopxBadgePhase {
    loadIfNeeded()
    return effectivePhaseLocked(now)
  }

  /**
   * True once the 72-hour trial was claimed on this install — the guard token survives every
   * downgrade (`:136-137`), so Dormant + guard = the trial ran out, which is what the send gate
   * treats as TRIAL_EXPIRED.
   */
  @Synchronized
  fun hasClaimedTrial(): Boolean {
    loadIfNeeded()
    return record != null || store.containsSecret(PopopxCommerceKeys.TRIAL_GUARD)
  }

  /** True once any non-trial badge was ever lit here or inherited from the phone; survives demotion. */
  @Synchronized
  fun hasPaidHistory(): Boolean {
    loadIfNeeded()
    return paidHistory
  }

  /**
   * The record that describes the effective phase, synthesised for an inherited entitlement so the detail sheet can
   * print a source and a period without knowing where the truth came from. Nil for dormant.
   */
  @Synchronized
  fun effectiveRecord(now: Long = nowMs()): PopopxBadgeRecord? {
    loadIfNeeded()
    val local = record?.takeIf { it.expiresAtMs > now }
    val remote = inherited?.takeIf { it.isLit && it.expiresAtMs > now }
    val localActive = local != null && local.source != PopopxBadgeSource.PIONEER_TRIAL
    return when {
      localActive && remote != null && remote.isActive ->
        if (local!!.expiresAtMs >= remote.expiresAtMs) local else synthesise(remote)
      localActive -> local
      remote != null && remote.isActive -> synthesise(remote)
      local != null && remote != null -> if (local.expiresAtMs >= remote.expiresAtMs) local else synthesise(remote)
      else -> local ?: remote?.let(::synthesise)
    }
  }

  // MARK: Claiming and lighting (`:147-222`, `:313-334`)

  /**
   * Claim the 72-hour pioneer trial. Succeeds once per install: the guard token is written first, then the badge.
   * A failed badge write leaves the guard behind on purpose (`:167-172`): missing the trial once is better than a
   * remediation loop that can be retried until it succeeds.
   */
  @Synchronized
  fun issuePioneerTrialIfNeeded(now: Long = nowMs()): PopopxBadgeRecord? {
    loadIfNeeded()
    if (record != null) return null
    if (store.containsSecret(PopopxCommerceKeys.TRIAL_GUARD)) return null
    val guardToken = localInstallFingerprint()
    if (!store.writeSecret(guardToken.encodeToByteArray(), PopopxCommerceKeys.TRIAL_GUARD)) {
      Log.e(TAG, "badge: pioneer trial refused - replay guard could not be written")
      return null
    }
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
      Log.e(TAG, "badge: pioneer trial guard written but activation failed")
      null
    }
  }

  /**
   * `max(this device's current expiry, now) + period.days` (`:181-184`). The three "buy another stretch" legs share
   * it so "redeeming adds N days" has one formula, never three approximations.
   */
  @Synchronized
  fun stackedExpiryMs(period: PopopxNodeBadgePeriod, now: Long = nowMs()): Long {
    loadIfNeeded()
    return maxOf(now, record?.expiresAtMs ?: 0L) + period.days * PopopxCommerceLimits.DAY_MILLIS
  }

  /**
   * The only writer of the local record (`:194-222`). `expiresAtMs` must be strictly after now; the stored expiry
   * takes the later of the passed and the existing one, so no leg can shorten already bought time.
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
    loadIfNeeded()
    if (expiresAtMs <= now) throw PopopxBadgeCreditsError.ExpiryInPast
    val candidate = PopopxBadgeRecord(
      period = period,
      source = source,
      issuedAtMs = minOf(now, record?.issuedAtMs ?: now),
      expiresAtMs = maxOf(expiresAtMs, record?.expiresAtMs ?: 0L),
      rotationIndex = record?.rotationIndex ?: 0,
      receiptDigest = receiptDigest,
      trialGuard = trialGuard ?: record?.trialGuard,
    )
    if (!store.writeBadgeRecord(candidate)) throw PopopxBadgeCreditsError.KeychainUnavailable
    if (source != PopopxBadgeSource.PIONEER_TRIAL) markPaidHistoryLocked()
    record = candidate
    recomputeStateLocked(now)
    Log.i(TAG, "badge: lit, source ${source.name} period ${period.wireValue}")
    return candidate
  }

  /**
   * Lighting from a verified gift grant (`:313-320`). The grant's own `expiresAtMs` is deliberately NOT used: it was
   * computed on the giver's clock and is only a promise of how many days the voucher carries; the recipient lands
   * those days on their own timeline through [stackedExpiryMs].
   *
   * Idempotent per voucher: a card composable re-enters composition freely (scrolling the chat, reopening the panel),
   * and the same grant must never stack its days twice. A voucher is single-use, so a record whose receipt digest is
   * this voucher's means its days are already inside the expiry.
   */
  @Synchronized
  fun activate(grant: PopopxBadgeGrant, now: Long = nowMs()): PopopxBadgeRecord {
    if (!grant.isSignatureValid) throw PopopxBadgeCreditsError.VerificationFailed
    loadIfNeeded()
    val digest = PopopxCommerceSignature.shortDigest(grant.voucherId)
    record?.let { if (it.receiptDigest == digest) return it }
    return activate(
      period = grant.period,
      source = PopopxBadgeSource.GIFTED_VOUCHER,
      expiresAtMs = stackedExpiryMs(grant.period, now),
      receiptDigest = digest,
      now = now,
    )
  }

  /** Lighting from a credit redemption (`:325-334`); the debit itself belongs to [PopopxCreditsManager]. */
  @Synchronized
  fun activateWithCredits(period: PopopxNodeBadgePeriod, now: Long = nowMs()): PopopxBadgeRecord =
    activate(
      period = period,
      source = PopopxBadgeSource.CREDITS_EXCHANGE,
      expiresAtMs = stackedExpiryMs(period, now),
      receiptDigest = null,
      now = now,
    )

  /** The local route counter (`:371-379`): at most one increment per [PopopxCommerceLimits.NODE_ROTATION_SECONDS]. */
  @Synchronized
  fun rotateNodeIfNeeded(now: Long = nowMs()) {
    loadIfNeeded()
    val existing = record ?: return
    if (existing.expiresAtMs <= now) return
    val due = existing.rotationIndex.toLong() * PopopxCommerceLimits.NODE_ROTATION_SECONDS
    val elapsedSeconds = (now - existing.issuedAtMs) / 1_000
    if (elapsedSeconds < due) return
    val rotated = existing.copy(rotationIndex = existing.rotationIndex + 1)
    if (!store.writeBadgeRecord(rotated)) return
    record = rotated
  }

  // MARK: Inherited entitlement (desktop-only)

  /**
   * Persist and apply the phone's `ENTITLEMENT_SNAPSHOT`. Refuses anything not strictly newer than the last
   * accepted snapshot, so a re-ordered datagram can never resurrect an older entitlement. A dormant snapshot is
   * stored too — it is the phone saying "nothing is lit", and the watermark it carries must keep older frames out.
   */
  @Synchronized
  fun inheritEntitlement(incoming: PopopxInheritedEntitlement, now: Long = nowMs()): Boolean {
    loadIfNeeded()
    if (incoming.updatedAtMs <= 0) return false
    val current = inherited
    if (current != null && incoming.updatedAtMs <= current.updatedAtMs) return false
    if (!store.writeInheritedEntitlement(incoming)) return false
    inherited = incoming
    if (incoming.isActive) markPaidHistoryLocked()
    recomputeStateLocked(now)
    Log.i(TAG, "badge: inherited ${incoming.phaseWire} entitlement, expires ${incoming.expiresAtMs}")
    return true
  }

  /**
   * A lifetime tier inherited from the phone renders "permanently lit" instead of a countdown. Only the inherited
   * row can be permanent — this device's own checkout sells fixed periods — and only while that row is the one
   * actually lighting the badge (an expired lifetime frame is dormant, not permanent).
   */
  @Synchronized
  fun effectivePermanent(now: Long = nowMs()): Boolean {
    loadIfNeeded()
    val e = inherited ?: return false
    if (!e.isPermanent || !e.isActive) return false
    return effectivePhaseLocked(now) is PopopxBadgePhase.Active
  }

  /** PPX-REVOKE: drop the phone's entitlement, keep this device's own record untouched. */
  @Synchronized
  fun clearInherited(now: Long = nowMs()) {
    loadIfNeeded()
    clearInheritedLocked(now)
  }

  private fun clearInheritedLocked(now: Long): Boolean {
    inherited = null
    store.removeSecret(PopopxCommerceKeys.INHERITED_ENTITLEMENT)
    recomputeStateLocked(now)
    return true
  }

  /** Forget every trace of this feature; the "clear my data" path calls the store wipe and resets the live state. */
  @Synchronized
  fun wipe() {
    store.wipeAll()
    record = null
    inherited = null
    paidHistory = false
    phase = PopopxBadgePhase.Dormant
    loaded = true
  }

  // MARK: Derivation

  private fun demoteExpiredLocked(now: Long) {
    val existing = record ?: return
    if (existing.expiresAtMs > now) return
    // The record still names its source here, which is the one chance to remember a paid badge lit
    // by an install that predates the marker: after the deletion below the evidence is gone.
    if (existing.source != PopopxBadgeSource.PIONEER_TRIAL) markPaidHistoryLocked()
    record = null
    store.removeSecret(PopopxCommerceKeys.BADGE_RECORD)
    Log.i(TAG, "badge: demoted to free public relays; expired source was ${existing.source.name}")
  }

  /**
   * Persist "this account has paid or redeemed before". Best effort: while the badge is lit the
   * record is the truth, and a failed write is retried by [demoteExpiredLocked]; only [wipe] forgets it.
   */
  private fun markPaidHistoryLocked() {
    if (paidHistory) return
    if (!store.writeSecret(byteArrayOf(1), PopopxCommerceKeys.PAID_HISTORY)) {
      Log.e(TAG, "badge: paid history marker could not be written")
      return
    }
    paidHistory = true
  }

  private fun recomputeStateLocked(now: Long) {
    phase = effectivePhaseLocked(now)
  }

  private fun effectivePhaseLocked(now: Long): PopopxBadgePhase {
    val local = PopopxBadgePhase.phaseFor(record, now)
    val remote = inheritedPhaseLocked(now)
    val actives = listOfNotNull(local as? PopopxBadgePhase.Active, remote as? PopopxBadgePhase.Active)
    if (actives.isNotEmpty()) return actives.maxBy { it.expiresAtMs }
    val trials = listOfNotNull(local as? PopopxBadgePhase.Trial, remote as? PopopxBadgePhase.Trial)
    if (trials.isNotEmpty()) return trials.maxBy { it.expiresAtMs }
    return PopopxBadgePhase.Dormant
  }

  private fun inheritedPhaseLocked(now: Long): PopopxBadgePhase {
    val e = inherited ?: return PopopxBadgePhase.Dormant
    if (!e.isLit || e.expiresAtMs <= now) return PopopxBadgePhase.Dormant
    return if (e.isActive) {
      PopopxBadgePhase.Active(PopopxBadgeSource.APPLE_SUBSCRIPTION, e.expiresAtMs)
    } else {
      PopopxBadgePhase.Trial(e.expiresAtMs)
    }
  }

  private fun synthesise(e: PopopxInheritedEntitlement): PopopxBadgeRecord = PopopxBadgeRecord(
    period = e.period,
    source = if (e.isActive) PopopxBadgeSource.APPLE_SUBSCRIPTION else PopopxBadgeSource.PIONEER_TRIAL,
    issuedAtMs = e.updatedAtMs,
    expiresAtMs = e.expiresAtMs,
    rotationIndex = 0,
  )

  private fun localInstallFingerprint(): String {
    val stored = store.readSecret(PopopxCommerceKeys.INSTALL_IDENTITY)?.decodeToString()
    if (stored != null && stored.startsWith("popopx.install.")) return stored
    val minted = "popopx.install.${commerceNewUuid()}"
    store.writeSecret(minted.encodeToByteArray(), PopopxCommerceKeys.INSTALL_IDENTITY)
    return minted
  }

  companion object {
    val shared: PopopxBadgeManager by lazy { PopopxBadgeManager() }
  }
}
