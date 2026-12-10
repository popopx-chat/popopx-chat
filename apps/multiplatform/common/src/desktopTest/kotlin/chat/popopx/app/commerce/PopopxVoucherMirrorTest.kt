package chat.popopx.app.commerce

import chat.popopx.common.commerce.PopopxCommerceKeys
import chat.popopx.common.commerce.PopopxCommerceSignature
import chat.popopx.common.commerce.PopopxCommerceStore
import chat.popopx.common.commerce.PopopxNodeBadgePeriod
import chat.popopx.common.commerce.PopopxP2PVoucherVault
import chat.popopx.common.commerce.PopopxSyncedVoucher
import chat.popopx.common.commerce.PopopxVoucherSource
import chat.popopx.common.commerce.PopopxVoucherState
import com.russhwolf.settings.PropertiesSettings
import com.russhwolf.settings.Settings
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The phone's `GIFT_CARDS_SNAPSHOT` mirror in `PopopxP2PVoucherVault.importInherited`.
//
// The properties that would fail silently if wrong:
//  - the snapshot is a MIRROR: imported rows are inserted/updated/dropped, locally minted rows are
//    never touched, and a stale frame cannot regress a redeemed card;
//  - an imported row refuses every local redemption entry point — signing here would carry this
//    Mac's key over the phone's voucher id;
//  - a failed persist rolls the table back and never advances the watermark;
//  - sign-out's `clearInherited()` drops the phone's rows and the watermark but keeps local cards.

class PopopxVoucherMirrorTest {
  private fun badgeCard(
    id: String,
    state: PopopxVoucherState = PopopxVoucherState.UNUSED,
    periodDays: Int? = PopopxNodeBadgePeriod.MONTHLY.days,
    mintedAtMs: Long = 500,
    redeemedAtMs: Long? = null,
    transactionId: String? = "tx.fabricated",
  ) = PopopxSyncedVoucher(id, periodDays, null, state, mintedAtMs, transactionId, redeemedAtMs)

  private fun creditCard(
    id: String,
    credits: Int = 100,
    state: PopopxVoucherState = PopopxVoucherState.UNUSED,
    redeemedAtMs: Long? = null,
  ) = PopopxSyncedVoucher(id, null, credits, state, 600, null, redeemedAtMs)

  @Test
  fun aPhoneSnapshotMirrorsRowsBehindAMonotonicWatermark() {
    val fixture = CommerceFixture()
    val vault = fixture.vault

    assertEquals(2, vault.importInherited(listOf(badgeCard("card.badge"), creditCard("card.credit")), 2_000))
    val badge = assertNotNull(vault.voucher("card.badge"))
    assertTrue(badge.imported)
    assertEquals(PopopxNodeBadgePeriod.MONTHLY, badge.period)
    assertEquals(PopopxVoucherState.UNUSED, badge.state)
    assertEquals(500L, badge.mintedAtMs)
    assertEquals("tx.fabricated", badge.transactionId)
    assertEquals("", badge.jwsDigest, "an imported row carries no signing material")
    val credit = assertNotNull(vault.voucher("card.credit"))
    assertEquals(100, credit.creditsAmount)
    assertEquals(null, credit.period)
    assertEquals("inherited:card.credit", credit.transactionId, "a row without a receipt id gets a native one")

    // The watermark is persisted, not in-memory: an equal or older frame is refused wholesale.
    assertEquals(2_000L, fixture.defaults.getLongOrNull(PopopxCommerceKeys.INHERITED_VOUCHERS_WATERMARK))
    assertNull(vault.importInherited(listOf(badgeCard("card.badge", state = PopopxVoucherState.UNUSED)), 2_000), "an equal stamp is stale")
    assertNull(vault.importInherited(emptyList(), 1_999), "an older frame must not delete rows")
    assertEquals(PopopxVoucherState.UNUSED, vault.voucher("card.badge")?.state)

    // A newer frame follows the phone: state changes, dropped ids vanish, unchanged rows stay.
    assertEquals(
      1,
      vault.importInherited(
        listOf(badgeCard("card.badge", state = PopopxVoucherState.REDEEMED, redeemedAtMs = 3_000), creditCard("card.credit")),
        3_000,
      ),
      "only the badge row changed",
    )
    assertEquals(PopopxVoucherState.REDEEMED, vault.voucher("card.badge")?.state)
    assertEquals(3_000L, vault.voucher("card.badge")?.redeemedAtMs)
    assertEquals(
      1,
      vault.importInherited(listOf(badgeCard("card.badge", state = PopopxVoucherState.REDEEMED, redeemedAtMs = 3_000)), 4_000),
    )
    assertNull(vault.voucher("card.credit"), "a card the phone no longer lists vanishes here too")
  }

  @Test
  fun locallyMintedRowsAreNeverTouchedByTheSnapshot() {
    val fixture = CommerceFixture()
    val local = fixture.vault.mint(PopopxNodeBadgePeriod.MONTHLY, 1, PopopxVoucherSource.CreditEntry("ledger.1")).single()
    assertFalse(local.imported)

    // The phone lists the same id with a different state and no locally minted row may change.
    val changed = fixture.vault.importInherited(
      listOf(PopopxSyncedVoucher(local.voucherId, 365, null, PopopxVoucherState.REDEEMED, 9_000, "tx.phone", 9_500)),
      5_000,
    )
    assertEquals(0, changed)
    val kept = assertNotNull(fixture.vault.voucher(local.voucherId))
    assertFalse(kept.imported)
    assertEquals(PopopxVoucherState.UNUSED, kept.state)
    assertEquals(PopopxNodeBadgePeriod.MONTHLY, kept.period)
  }

  @Test
  fun snapshotRowsWithoutADisplayableValueAreSkipped() {
    val fixture = CommerceFixture()
    val oddPeriod = PopopxSyncedVoucher("card.odd", 7, null, PopopxVoucherState.UNUSED, 0)
    val zeroCredits = PopopxSyncedVoucher("card.zero", null, 0, PopopxVoucherState.UNUSED, 0)
    val blankId = PopopxSyncedVoucher("   ", 30, null, PopopxVoucherState.UNUSED, 0)
    assertEquals(0, fixture.vault.importInherited(listOf(oddPeriod, zeroCredits, blankId), 1_000))
    assertTrue(fixture.vault.vouchers().isEmpty())
    assertEquals(1_000L, fixture.defaults.getLongOrNull(PopopxCommerceKeys.INHERITED_VOUCHERS_WATERMARK), "the frame still counts as applied")

    // The annual period maps too, and a numeric periodDays is the fallback when no name arrives.
    assertEquals(1, fixture.vault.importInherited(listOf(PopopxSyncedVoucher("card.annual", 365, null, PopopxVoucherState.UNUSED, 0)), 2_000))
    assertEquals(PopopxNodeBadgePeriod.ANNUAL, fixture.vault.voucher("card.annual")?.period)
  }

  @Test
  fun importedRowsRefuseEveryLocalRedemptionEntryPoint() {
    val fixture = CommerceFixture()
    fixture.vault.importInherited(listOf(badgeCard("card.badge"), creditCard("card.credit")), 2_000)

    assertNull(fixture.vault.authorizeRedemption("card.badge", "PPX1-fabricated"), "a phone-minted badge would otherwise sign here")
    assertNull(fixture.vault.authorizeCreditRedemption("card.credit", "PPXC1-fabricated"))
    assertFalse(fixture.vault.discard("card.badge"))
    fixture.vault.recordCodeDigest("digest.fabricated", "card.badge")

    val badge = assertNotNull(fixture.vault.voucher("card.badge"))
    assertEquals(PopopxVoucherState.UNUSED, badge.state, "a refused authorisation must not flip the row")
    assertNull(badge.codeDigest)
    assertEquals(PopopxVoucherState.UNUSED, fixture.vault.voucher("card.credit")?.state)

    // The control: a locally minted card still authorises, so the refusals above are the imported flag.
    val local = fixture.vault.mint(PopopxNodeBadgePeriod.MONTHLY, 1, PopopxVoucherSource.CreditEntry("ledger.2")).single()
    assertNotNull(fixture.vault.authorizeRedemption(local.voucherId, "PPX1-fabricated"))
  }

  @Test
  fun clearInheritedKeepsLocalCardsAndForgetsTheWatermark() {
    val fixture = CommerceFixture()
    val local = fixture.vault.mint(PopopxNodeBadgePeriod.MONTHLY, 1, PopopxVoucherSource.CreditEntry("ledger.3")).single()
    fixture.vault.importInherited(listOf(badgeCard("card.a"), badgeCard("card.b")), 2_000)

    fixture.vault.clearInherited()
    assertEquals(listOf(local.voucherId), fixture.vault.vouchers().map { it.voucherId })
    assertNull(fixture.defaults.getLongOrNull(PopopxCommerceKeys.INHERITED_VOUCHERS_WATERMARK))

    // PPX-REVOKE's forget-the-watermark half: the same phone frame lands again after a fresh pair.
    assertEquals(1, fixture.vault.importInherited(listOf(badgeCard("card.a")), 1_500))
    assertEquals(2, fixture.vault.vouchers().size)
  }

  @Test
  fun aFailedPersistRollsBackAndNeverAdvancesTheWatermark() {
    val props = PropertiesSettings(Properties()) { }
    val flaky = FlakyWrites(props)
    val vault = PopopxP2PVoucherVault(
      defaults = flaky,
      store = PopopxCommerceStore(flaky),
      signature = PopopxCommerceSignature(flaky),
      nowMs = { 1_700_000_000_000L },
    )

    assertEquals(1, vault.importInherited(listOf(badgeCard("card.a")), 2_000))
    flaky.failing = true
    assertEquals(-1, vault.importInherited(listOf(badgeCard("card.a", state = PopopxVoucherState.REDEEMED, redeemedAtMs = 3_000)), 3_000))
    assertEquals(PopopxVoucherState.UNUSED, vault.voucher("card.a")?.state, "the in-memory row must roll back")
    assertEquals(2_000L, props.getLongOrNull(PopopxCommerceKeys.INHERITED_VOUCHERS_WATERMARK), "a failed frame must not burn the watermark")

    flaky.failing = false
    assertEquals(1, vault.importInherited(listOf(badgeCard("card.a", state = PopopxVoucherState.REDEEMED, redeemedAtMs = 3_000)), 3_000))
    assertEquals(PopopxVoucherState.REDEEMED, vault.voucher("card.a")?.state)
  }

  @Test
  fun onlyAFrameThatChangesRowsBumpsTheObservableRevision() {
    val fixture = CommerceFixture()
    val vault = fixture.vault
    val before = vault.revision

    assertEquals(2, vault.importInherited(listOf(badgeCard("card.badge"), creditCard("card.credit")), 2_000))
    val afterImport = vault.revision
    assertTrue(afterImport > before, "an import that changes rows must repaint observable readers")

    // A newer frame that restates the same rows changes nothing: no bump, no repaint.
    assertEquals(0, vault.importInherited(listOf(badgeCard("card.badge"), creditCard("card.credit")), 3_000))
    assertEquals(afterImport, vault.revision, "a no-op frame must not wake anyone")

    // A stale frame is refused: the revision stays put too.
    assertNull(vault.importInherited(listOf(badgeCard("card.badge", state = PopopxVoucherState.REDEEMED, redeemedAtMs = 9_000)), 2_500))
    assertEquals(afterImport, vault.revision, "a refused frame must not repaint")

    // Sign-out's clear drops the phone rows and repaints; a second clear with nothing to drop is silent.
    vault.clearInherited()
    val afterClear = vault.revision
    assertTrue(afterClear > afterImport, "dropping the phone's rows must repaint an open mirror")
    vault.clearInherited()
    assertEquals(afterClear, vault.revision, "a clear with no imported rows left must not wake anyone")
  }

  @Test
  fun theWatermarkSurvivesARelaunch() {
    val fixture = CommerceFixture()
    assertEquals(1, fixture.vault.importInherited(listOf(badgeCard("card.a")), 2_000))
    val reopened = PopopxP2PVoucherVault(fixture.defaults, fixture.store, fixture.signature, { fixture.nowMs() })
    assertNull(reopened.importInherited(emptyList(), 2_000), "the refusal is persisted, not per-instance")
    assertEquals(1, reopened.vouchers().size)
  }

  /** A Settings whose string writes can fail on demand; reads always reach the delegate. */
  private class FlakyWrites(private val delegate: Settings) : Settings by delegate {
    var failing = false

    override fun putString(key: String, value: String) {
      if (failing) throw IllegalStateException("fabricated write failure")
      delegate.putString(key, value)
    }
  }
}
