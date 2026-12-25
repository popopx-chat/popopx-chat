package chat.popopx.app.commerce

import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxBadgePhase
import chat.popopx.common.commerce.PopopxBadgeSource
import chat.popopx.common.commerce.PopopxCommerceLimits
import chat.popopx.common.commerce.PopopxNodeBadgePeriod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Subscription priority (iOS fix `f8f1a2530`): a live store subscription is the top entitlement no
// matter what else lit the badge, and the displayed expiry is the later of the subscription and a
// still-live record. Everything runs on the injected clock, so "90 days later" is arithmetic.
//
// The entitlement row exists separately from the record because the record is rewritten by every
// other source (voucher, gift, credits). If priority lived in the record's `source`, one voucher
// redemption during a paid subscription would silently demote it.

private const val DAY_MS = 86_400_000L

class PopopxBadgePriorityTest {
  private val fixture = CommerceFixture()
  private val badge = PopopxBadgeManager(fixture.defaults, fixture.store) { fixture.nowMs() }
  private val start = CommerceFixture.START_MS

  @Test
  fun aLiveSubscriptionOutranksARunningTrial() {
    assertNotNull(badge.issuePioneerTrialIfNeeded())
    val trial = assertIs<PopopxBadgePhase.Trial>(badge.phase())
    assertEquals(start + PopopxCommerceLimits.TRIAL_SECONDS * 1_000, trial.expiresAtMs)
    val expiry = start + 90 * DAY_MS
    assertNotNull(badge.activateStoreSubscription(PopopxNodeBadgePeriod.MONTHLY, "receipt-1", expiry))
    val phase = assertIs<PopopxBadgePhase.Active>(badge.phase())
    assertEquals(PopopxBadgeSource.APPLE_SUBSCRIPTION, phase.source)
    assertEquals(expiry, phase.expiresAtMs)
  }

  @Test
  fun aLaterVoucherCannotShadowTheSubscriptionSource() {
    assertNotNull(badge.activateStoreSubscription(PopopxNodeBadgePeriod.MONTHLY, "receipt-1", start + 90 * DAY_MS))
    // An annual voucher redemption through the credits exchange extends the record past the subscription.
    badge.activateWithCredits(PopopxNodeBadgePeriod.ANNUAL)
    val phase = assertIs<PopopxBadgePhase.Active>(badge.phase())
    // The source still names the subscription; the displayed time is the record's longer run.
    assertEquals(PopopxBadgeSource.APPLE_SUBSCRIPTION, phase.source)
    assertEquals(badge.record()!!.expiresAtMs, phase.expiresAtMs)
    assertTrue(phase.expiresAtMs > start + 90 * DAY_MS)
  }

  @Test
  fun anExpiredSubscriptionLeavesTheTrialClaimBlocked() {
    assertNotNull(badge.issuePioneerTrialIfNeeded())
    assertNotNull(badge.activateStoreSubscription(PopopxNodeBadgePeriod.MONTHLY, "receipt-1", start + 90 * DAY_MS))
    fixture.advanceMs(91 * DAY_MS)
    assertEquals(PopopxBadgePhase.Dormant, badge.phase())
    assertNull(badge.activeSubscription())
    // The guard survives demotion: the expired trial can never be claimed again.
    assertFalse(badge.canClaimPioneerTrial())
  }

  @Test
  fun aRenewalStacksFromTheLaterOfNowAndTheSubscription() {
    assertNotNull(badge.activateStoreSubscription(PopopxNodeBadgePeriod.MONTHLY, "receipt-1"))
    fixture.advanceMs(10 * DAY_MS)
    assertNotNull(badge.activateStoreSubscription(PopopxNodeBadgePeriod.ANNUAL, "receipt-2"))
    // 20 remaining days in the month plus one year, never "a year from today".
    val phase = assertIs<PopopxBadgePhase.Active>(badge.phase())
    assertEquals(start + 30 * DAY_MS + 365 * DAY_MS, phase.expiresAtMs)
  }

  @Test
  fun theDuplicateReceiptPathBackfillsTheLegacyRecordIntoTheEntitlement() {
    // A record lit before the entitlement slot existed: the store's digest is on the record, no row is.
    badge.activate(
      PopopxNodeBadgePeriod.ANNUAL,
      PopopxBadgeSource.APPLE_SUBSCRIPTION,
      start + 100 * DAY_MS,
      "receipt-9",
    )
    assertNull(fixture.store.readSubscriptionEntitlement())
    assertNotNull(badge.activateStoreSubscription(PopopxNodeBadgePeriod.ANNUAL, "receipt-9"))
    assertNotNull(fixture.store.readSubscriptionEntitlement())
  }

  @Test
  fun aReceiptThatExpiredBeforeDeliveryIsRefusedAndNothingLights() {
    assertNull(
      badge.activateStoreSubscription(
        PopopxNodeBadgePeriod.MONTHLY,
        "receipt-late",
        receiptExpiresAtMs = start - 1,
      )
    )
    assertEquals(PopopxBadgePhase.Dormant, badge.phase())
    assertNull(fixture.store.readSubscriptionEntitlement())
  }

  @Test
  fun revokingTheReceiptRemovesTheEntitlement() {
    assertNotNull(badge.activateStoreSubscription(PopopxNodeBadgePeriod.MONTHLY, "receipt-1", start + 30 * DAY_MS))
    badge.revokeReceipt("receipt-1")
    assertNull(badge.activeSubscription())
    assertEquals(PopopxBadgePhase.Dormant, badge.phase())
  }
}
