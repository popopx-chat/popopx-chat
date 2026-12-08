package chat.popopx.app.commerce

import chat.popopx.common.commerce.PopopxBadgePhase
import chat.popopx.common.commerce.PopopxBadgeSource
import chat.popopx.common.commerce.PopopxMembershipGate
import chat.popopx.common.commerce.PopopxMembershipPhase
import chat.popopx.common.commerce.popopxMembershipPhase
import chat.popopx.common.model.ChatType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Trial-expiry gate contract (Android `PopopxMembershipPhase` parity).
//
// Phase mapping is pure; the gate is driven by an injected provider so the whole matrix runs
// without the Keychain-backed badge manager. History reads are never gated — only sends and
// chat creation — and Local notes stay writable on every phase.

class PopopxMembershipGateTest {
  private fun gate(phase: PopopxMembershipPhase, enforced: Boolean = true) =
    PopopxMembershipGate(enforced = enforced) { phase }

  @Test
  fun activeSubscriptionIsMemberWhateverTheTrialGuardSays() {
    val active = PopopxBadgePhase.Active(PopopxBadgeSource.APPLE_SUBSCRIPTION, 2_000_000)
    assertEquals(PopopxMembershipPhase.MEMBER, popopxMembershipPhase(active, trialClaimed = true))
    assertEquals(PopopxMembershipPhase.MEMBER, popopxMembershipPhase(active, trialClaimed = false))
  }

  @Test
  fun runningTrialIsActive() {
    val trial = PopopxBadgePhase.Trial(2_000_000)
    assertEquals(PopopxMembershipPhase.TRIAL_ACTIVE, popopxMembershipPhase(trial, trialClaimed = true))
  }

  @Test
  fun dormantAfterClaimIsExpiredAndDormantBeforeClaimIsOpen() {
    assertEquals(PopopxMembershipPhase.TRIAL_EXPIRED, popopxMembershipPhase(PopopxBadgePhase.Dormant, trialClaimed = true))
    // Before the trial has ever been claimed there is nothing to expire: fail open, as the phone
    // anchor does when it cannot be read, so onboarding never starts behind a lock.
    assertEquals(PopopxMembershipPhase.TRIAL_ACTIVE, popopxMembershipPhase(PopopxBadgePhase.Dormant, trialClaimed = false))
  }

  @Test
  fun expiredTrialBlocksSendsExceptLocalNotes() {
    val g = gate(PopopxMembershipPhase.TRIAL_EXPIRED)
    assertTrue(g.blocksSend(ChatType.Direct))
    assertTrue(g.blocksSend(ChatType.Group))
    assertTrue(g.blocksSend(ChatType.ContactRequest))
    assertTrue(g.blocksSend(ChatType.ContactConnection))
    // Local notes never leave the device; the trial gate has no business closing them.
    assertFalse(g.blocksSend(ChatType.Local))
    assertTrue(g.blocksCreateChat())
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
    val g = gate(PopopxMembershipPhase.TRIAL_EXPIRED, enforced = false)
    for (type in ChatType.entries) assertFalse(g.blocksSend(type))
    assertFalse(g.blocksCreateChat())
  }
}
