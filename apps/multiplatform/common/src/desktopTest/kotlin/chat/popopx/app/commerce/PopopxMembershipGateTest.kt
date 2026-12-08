package chat.popopx.app.commerce

import chat.popopx.common.commerce.PopopxBadgePhase
import chat.popopx.common.commerce.PopopxBadgeSource
import chat.popopx.common.commerce.PopopxMembershipGate
import chat.popopx.common.commerce.PopopxMembershipPhase
import chat.popopx.common.commerce.popopxMembershipCopy
import chat.popopx.common.commerce.popopxMembershipPhase
import chat.popopx.common.model.ChatType
import chat.popopx.res.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Membership-gate contract (Android `PopopxMembershipPhase` parity plus the paid flavour).
//
// Phase mapping is pure; the gate is driven by an injected provider so the whole matrix runs
// without the Keychain-backed badge manager. History reads are never gated — only sends and
// chat creation — and Local notes stay writable on every phase. The validity priority the brief
// pins is `lit subscription || remaining > 0 || trial active`: any lit stamp is MEMBER/TRIAL_ACTIVE
// (1000+ days included) and only a dormant install is expired, split by whether it ever paid.

class PopopxMembershipGateTest {
  private fun gate(phase: PopopxMembershipPhase, enforced: Boolean = true) =
    PopopxMembershipGate(enforced = enforced) { phase }

  @Test
  fun activeSubscriptionIsMemberWhateverTheTrialGuardOrHistorySays() {
    val active = PopopxBadgePhase.Active(PopopxBadgeSource.APPLE_SUBSCRIPTION, 2_000_000)
    assertEquals(PopopxMembershipPhase.MEMBER, popopxMembershipPhase(active, trialClaimed = true, paidHistory = true))
    assertEquals(PopopxMembershipPhase.MEMBER, popopxMembershipPhase(active, trialClaimed = false, paidHistory = false))
  }

  @Test
  fun aTenThousandDayStampIsMemberNeverExpired() {
    // Redeemed or bought long stretches (1000+ days) are lit = valid; the phase mapping must not
    // look at the size of the remaining time, only at its sign.
    val nearlyForever = PopopxBadgePhase.Active(PopopxBadgeSource.GIFTED_VOUCHER, 10_000L * 86_400_000L)
    assertEquals(PopopxMembershipPhase.MEMBER, popopxMembershipPhase(nearlyForever, trialClaimed = true, paidHistory = true))
    assertEquals(PopopxMembershipPhase.MEMBER, popopxMembershipPhase(nearlyForever, trialClaimed = false, paidHistory = false))
  }

  @Test
  fun runningTrialIsActiveEvenForAPastPayer() {
    val trial = PopopxBadgePhase.Trial(2_000_000)
    assertEquals(PopopxMembershipPhase.TRIAL_ACTIVE, popopxMembershipPhase(trial, trialClaimed = true, paidHistory = false))
    assertEquals(PopopxMembershipPhase.TRIAL_ACTIVE, popopxMembershipPhase(trial, trialClaimed = true, paidHistory = true))
  }

  @Test
  fun dormantWithoutPaidHistorySplitsOnTheTrialClaim() {
    assertEquals(
      PopopxMembershipPhase.TRIAL_EXPIRED,
      popopxMembershipPhase(PopopxBadgePhase.Dormant, trialClaimed = true, paidHistory = false),
    )
    // Before the trial has ever been claimed there is nothing to expire: fail open, as the phone
    // anchor does when it cannot be read, so onboarding never starts behind a lock.
    assertEquals(
      PopopxMembershipPhase.TRIAL_ACTIVE,
      popopxMembershipPhase(PopopxBadgePhase.Dormant, trialClaimed = false, paidHistory = false),
    )
  }

  @Test
  fun dormantWithPaidHistoryIsSubscriptionExpired() {
    // A payer whose balance ran out reports the subscription flavour, whether or not the pioneer
    // trial was ever claimed — the trial sentence would be wrong for them.
    assertEquals(
      PopopxMembershipPhase.SUBSCRIPTION_EXPIRED,
      popopxMembershipPhase(PopopxBadgePhase.Dormant, trialClaimed = true, paidHistory = true),
    )
    assertEquals(
      PopopxMembershipPhase.SUBSCRIPTION_EXPIRED,
      popopxMembershipPhase(PopopxBadgePhase.Dormant, trialClaimed = false, paidHistory = true),
    )
  }

  @Test
  fun everyExpiredFlavourBlocksSendsExceptLocalNotes() {
    for (phase in listOf(PopopxMembershipPhase.TRIAL_EXPIRED, PopopxMembershipPhase.SUBSCRIPTION_EXPIRED)) {
      val g = gate(phase)
      assertTrue(g.blocksSend(ChatType.Direct), "phase $phase let Direct through")
      assertTrue(g.blocksSend(ChatType.Group), "phase $phase let Group through")
      assertTrue(g.blocksSend(ChatType.ContactRequest), "phase $phase let ContactRequest through")
      assertTrue(g.blocksSend(ChatType.ContactConnection), "phase $phase let ContactConnection through")
      // Local notes never leave the device; the gate has no business closing them.
      assertFalse(g.blocksSend(ChatType.Local), "phase $phase blocked Local notes")
      assertTrue(g.blocksCreateChat(), "phase $phase allowed chat creation")
    }
  }

  @Test
  fun activeTrialAndMemberMaySendAndCreate() {
    for (phase in listOf(PopopxMembershipPhase.MEMBER, PopopxMembershipPhase.TRIAL_ACTIVE)) {
      val g = gate(phase)
      for (type in ChatType.entries) assertFalse(g.blocksSend(type), "phase $phase blocked $type")
      assertFalse(g.blocksCreateChat(), "phase $phase blocked chat creation")
    }
  }

  @Test
  fun unenforcedGateNeverBlocks() {
    for (phase in PopopxMembershipPhase.entries) {
      val g = gate(phase, enforced = false)
      for (type in ChatType.entries) assertFalse(g.blocksSend(type), "phase $phase blocked $type")
      assertFalse(g.blocksCreateChat(), "phase $phase blocked chat creation")
    }
  }

  @Test
  fun expiredFlavoursAreTheOnlyOnesThatPauseWrites() {
    assertTrue(PopopxMembershipPhase.TRIAL_EXPIRED.isExpired)
    assertTrue(PopopxMembershipPhase.SUBSCRIPTION_EXPIRED.isExpired)
    assertFalse(PopopxMembershipPhase.MEMBER.isExpired)
    assertFalse(PopopxMembershipPhase.TRIAL_ACTIVE.isExpired)
  }

  @Test
  fun copyFollowsTheFlavourAndNeverBorrowsTheOtherSentence() {
    val subscription = popopxMembershipCopy(PopopxMembershipPhase.SUBSCRIPTION_EXPIRED)
    assertEquals(MR.strings.subscription_expired_banner_title, subscription.bannerTitle)
    assertEquals(MR.strings.subscription_expired_send_paused, subscription.sendPaused)
    assertEquals(MR.strings.subscription_expired_send_paused_desc, subscription.sendPausedDesc)
    assertEquals(MR.strings.subscription_expired_cta, subscription.cta)

    val trial = popopxMembershipCopy(PopopxMembershipPhase.TRIAL_EXPIRED)
    assertEquals(MR.strings.trial_expired_banner_title, trial.bannerTitle)
    assertEquals(MR.strings.trial_expired_send_paused, trial.sendPaused)
    assertEquals(MR.strings.trial_expired_send_paused_desc, trial.sendPausedDesc)
    assertEquals(MR.strings.trial_expired_cta, trial.cta)
  }
}
