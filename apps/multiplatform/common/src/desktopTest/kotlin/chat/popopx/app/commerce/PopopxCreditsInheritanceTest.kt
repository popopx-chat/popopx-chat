package chat.popopx.app.commerce

import chat.popopx.common.commerce.PopopxBadgeCreditsError
import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxBadgePhase
import chat.popopx.common.commerce.PopopxBadgeRecord
import chat.popopx.common.commerce.PopopxBadgeSource
import chat.popopx.common.commerce.PopopxCommerceLimits
import chat.popopx.common.commerce.PopopxCommerceStore
import chat.popopx.common.commerce.PopopxCreditsEntryKind
import chat.popopx.common.commerce.PopopxCreditsManager
import chat.popopx.common.commerce.PopopxNodeBadgePeriod
import chat.popopx.common.commerce.PopopxP2PVoucherVault
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// The desktop-only money seams that came with `ENTITLEMENT_SNAPSHOT` (`reconcileInheritedBalance`,
// `clearInheritanceWatermark`) and the desktop checkout (`purchaseBadge`).
//
// The properties under test are the ones where a wrong answer is silent:
//  - a phone snapshot lands as the DELTA against this wallet, never as a replacement of the ledger, and its
//    phone-clock watermark survives a relaunch;
//  - `PPX-REVOKE` (`clearInheritanceWatermark`) re-opens inheritance without touching a single balance row;
//  - a failed lighting is refunded through the same `reverse.<id>` leg the other exchanges use.

class PopopxCreditsInheritanceTest {
  private val dayMs = PopopxCommerceLimits.DAY_MILLIS

  private fun purchasing(fixture: CommerceFixture, activate: (PopopxNodeBadgePeriod) -> PopopxBadgeRecord): PopopxCreditsManager {
    var purchase = 0
    return PopopxCreditsManager(
      defaults = fixture.defaults,
      store = PopopxCommerceStore(fixture.defaults),
      vault = PopopxP2PVoucherVault(fixture.defaults, fixture.store, fixture.signature, { fixture.nowMs() }),
      nowMs = { fixture.nowMs() },
      newId = { "purchase.${++purchase}" },
      activateBadge = activate,
    )
  }

  @Test
  fun anInheritedBalanceIsBookedAsASignedDeltaBehindAMonotonicWatermark() {
    val fixture = CommerceFixture()
    val manager = fixture.seed(100)

    assertTrue(manager.reconcileInheritedBalance(500, 2_000, "inherited from phone"))
    assertEquals(500, manager.balance)
    val income = manager.entries.last()
    assertEquals(PopopxCreditsEntryKind.ADJUSTMENT, income.kind)
    assertEquals(400, income.amount, "the row is the delta (+400), not the absolute balance")

    assertTrue(manager.reconcileInheritedBalance(300, 3_000, "inherited from phone"))
    assertEquals(300, manager.balance)
    assertEquals(-200, manager.entries.last().amount, "a phone that spent points lowers this ledger by the delta")

    // An older frame is refused in either direction and leaves the wallet alone.
    assertFalse(manager.reconcileInheritedBalance(900, 2_500, "inherited from phone"))
    assertEquals(300, manager.balance)

    // The watermark is persisted, not in-memory: a relaunch refuses the same stale frames.
    val reopened = fixture.reopened()
    assertFalse(reopened.reconcileInheritedBalance(900, 3_000, "inherited from phone"))
    assertEquals(300, reopened.balance)

    // PPX-REVOKE forgets the watermark only; the balance and its history stay.
    reopened.clearInheritanceWatermark()
    assertEquals(300, reopened.balance)
    assertTrue(reopened.reconcileInheritedBalance(900, 2_500, "inherited from phone"))
    assertEquals(900, reopened.balance)
  }

  @Test
  fun inheritedBalancesOutsideTheWalletRangeAreRefused() {
    val fixture = CommerceFixture()
    val manager = fixture.manager
    assertFalse(manager.reconcileInheritedBalance(100, 0, "zero stamp, no watermark to order"))
    assertFalse(manager.reconcileInheritedBalance(-1, 2_000, "negative"))
    assertFalse(manager.reconcileInheritedBalance(PopopxCommerceLimits.MAXIMUM_CREDIT_BALANCE + 1, 2_000, "over the ceiling"))
    assertEquals(0, manager.balance)
    assertTrue(manager.entries.isEmpty())
  }

  @Test
  fun onlyAFrameThatMovesTheBalanceBumpsTheObservableRevision() {
    val fixture = CommerceFixture()
    val manager = fixture.seed(100)
    val before = manager.revision

    assertTrue(manager.reconcileInheritedBalance(500, 2_000, "inherited from phone"))
    val afterMove = manager.revision
    assertTrue(afterMove > before, "an accepted snapshot that moves the balance must repaint observable readers")

    // A newer frame landing on the SAME balance changes nothing: no row, no bump, no repaint.
    assertTrue(manager.reconcileInheritedBalance(500, 2_500, "inherited from phone"))
    assertEquals(afterMove, manager.revision, "a no-op snapshot must not wake anyone")

    // A stale frame is refused: watermark and revision both stay put.
    assertFalse(manager.reconcileInheritedBalance(900, 1_500, "stale"))
    assertEquals(afterMove, manager.revision, "a refused frame must not repaint")
    assertEquals(500, manager.balance)
  }

  @Test
  fun desktopCheckoutDebitsSignsAndLightsInOneStep() {
    val fixture = CommerceFixture()
    fixture.seed(1_000)
    var lit: PopopxNodeBadgePeriod? = null
    val manager = purchasing(fixture) { period ->
      lit = period
      PopopxBadgeRecord(period, PopopxBadgeSource.CREDITS_EXCHANGE, fixture.nowMs(), fixture.nowMs() + period.days * dayMs, 0)
    }

    val record = manager.purchaseBadge(PopopxNodeBadgePeriod.MONTHLY, "desktop checkout")
    assertEquals(PopopxNodeBadgePeriod.MONTHLY, lit)
    assertEquals(fixture.nowMs() + 30 * dayMs, record.expiresAtMs)
    assertEquals(1_000 - PopopxNodeBadgePeriod.MONTHLY.creditsCost, manager.balance)

    // The receipt is a signed local grant filed in the vault under the debit's own id.
    val debit = manager.entries.last()
    assertEquals(PopopxCreditsEntryKind.BADGE_EXCHANGE, debit.kind)
    val grant = fixture.vault.grant(debit.id)
    assertNotNull(grant, "the checkout files its signed receipt where gift grants live")
    assertEquals(PopopxNodeBadgePeriod.MONTHLY, grant.period)
    assertTrue(grant.isSignatureValid)
  }

  @Test
  fun checkoutWithoutEnoughCreditsDebitsNothing() {
    val fixture = CommerceFixture()
    fixture.seed(100)
    val manager = purchasing(fixture) { error("must not light") }
    assertFailsWith<PopopxBadgeCreditsError.InsufficientCredits> {
      manager.purchaseBadge(PopopxNodeBadgePeriod.ANNUAL, "desktop checkout")
    }
    assertEquals(100, manager.balance)
    assertEquals(1, manager.entries.size, "only the seed income row exists; the failed debit was never booked")
    assertTrue(fixture.vault.receivedGrants().isEmpty())
  }

  @Test
  fun aFailedLightingIsRefundedByTheSharedReversalLeg() {
    val fixture = CommerceFixture()
    fixture.seed(1_000)
    val manager = purchasing(fixture) { throw PopopxBadgeCreditsError.KeychainUnavailable }
    assertFailsWith<PopopxBadgeCreditsError.KeychainUnavailable> {
      manager.purchaseBadge(PopopxNodeBadgePeriod.MONTHLY, "desktop checkout")
    }
    assertEquals(1_000, manager.balance, "points spent with nothing lit is the state the reversal exists to prevent")
    val reversal = manager.entries.last()
    assertEquals(PopopxCreditsEntryKind.ADJUSTMENT, reversal.kind)
    assertEquals(PopopxNodeBadgePeriod.MONTHLY.creditsCost, reversal.amount)
    assertTrue(reversal.id.startsWith("reverse."))
  }

  @Test
  fun checkoutOverTheRealBadgeManagerLightsThePhaseInTheSameFrame() {
    val fixture = CommerceFixture()
    fixture.seed(1_300)
    val badge = PopopxBadgeManager(fixture.defaults, PopopxCommerceStore(fixture.defaults), { fixture.nowMs() })
    val manager = purchasing(fixture) { badge.activateWithCredits(it) }

    manager.purchaseBadge(PopopxNodeBadgePeriod.MONTHLY, "desktop checkout")
    val phase = badge.effectivePhase()
    assertIs<PopopxBadgePhase.Active>(phase)
    assertEquals(PopopxBadgeSource.CREDITS_EXCHANGE, phase.source)
    assertEquals(badge.record?.expiresAtMs, phase.expiresAtMs)
    assertEquals(1_300 - PopopxNodeBadgePeriod.MONTHLY.creditsCost, manager.balance)

    // A second purchase extends the live expiry instead of resetting it.
    fixture.advanceMs(dayMs)
    manager.purchaseBadge(PopopxNodeBadgePeriod.MONTHLY, "desktop checkout")
    val extended = badge.effectivePhase()
    assertIs<PopopxBadgePhase.Active>(extended)
    assertEquals(fixture.nowMs() - dayMs + 60 * dayMs, extended.expiresAtMs)
    assertEquals(1_300 - 2 * PopopxNodeBadgePeriod.MONTHLY.creditsCost, manager.balance)
  }
}
