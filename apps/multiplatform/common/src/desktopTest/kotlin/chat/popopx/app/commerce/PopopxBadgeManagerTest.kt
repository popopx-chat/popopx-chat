package chat.popopx.app.commerce

import chat.popopx.common.commerce.PopopxBadgeCreditsError
import chat.popopx.common.commerce.PopopxBadgeGrant
import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxBadgePhase
import chat.popopx.common.commerce.PopopxBadgeSource
import chat.popopx.common.commerce.PopopxCommerceKeys
import chat.popopx.common.commerce.PopopxCommerceLimits
import chat.popopx.common.commerce.PopopxCommerceSignature
import chat.popopx.common.commerce.PopopxCommerceStore
import chat.popopx.common.commerce.PopopxInheritedEntitlement
import chat.popopx.common.commerce.PopopxNodeBadgePeriod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The badge state machine (`PopopxBadgeManager.swift`, read end to end) plus the desktop-only inherited entitlement.
//
// The rules these tests pin, because a "simplification" of any of them spends or prints time that was not bought:
//  - the trial guard is written BEFORE the badge and survives expiry, so a demoted install cannot claim twice;
//  - expiry demotes the record but never deletes the guard, and never touches the phone's inherited row;
//  - an ACTIVE subscription outranks a trial countdown even when the trial has more time left, and inheritance
//    refuses any frame that is not strictly newer than the last accepted one (dormant frames included);
//  - PPX-REVOKE clears the inherited row without touching this device's own record.

class PopopxBadgeManagerTest {
  private fun badge(fixture: CommerceFixture) = PopopxBadgeManager(
    defaults = fixture.defaults,
    store = PopopxCommerceStore(fixture.defaults),
    nowMs = { fixture.nowMs() },
  )

  private val trialMs = PopopxCommerceLimits.TRIAL_SECONDS * 1_000
  private val dayMs = PopopxCommerceLimits.DAY_MILLIS

  @Test
  fun trialLightsForSeventyTwoHoursAndTheGuardBlocksASecondClaim() {
    val fixture = CommerceFixture()
    val manager = badge(fixture)
    val first = manager.issuePioneerTrialIfNeeded()
    assertNotNull(first)
    assertEquals(fixture.nowMs() + trialMs, first.expiresAtMs)
    assertEquals(PopopxBadgeSource.PIONEER_TRIAL, first.source)
    assertEquals(PopopxBadgePhase.Trial(first.expiresAtMs), manager.effectivePhase())
    assertEquals(first, manager.record)

    // A live record refuses a second lighting outright.
    assertNull(manager.issuePioneerTrialIfNeeded())

    // Past expiry the record demotes, but the guard stays behind on purpose: a demoted install must not be able
    // to claim the trial a second time (`:151-156`).
    fixture.advanceMs(trialMs + 1)
    manager.recompute()
    assertEquals(PopopxBadgePhase.Dormant, manager.effectivePhase())
    assertNull(manager.record)
    assertTrue(fixture.store.containsSecret(PopopxCommerceKeys.TRIAL_GUARD))
    assertNull(manager.issuePioneerTrialIfNeeded())

    // The guard also survives a relaunch over the same store.
    assertNull(badge(fixture).issuePioneerTrialIfNeeded())
  }

  @Test
  fun activationStacksOnTheLaterOfNowAndTheExistingExpiry() {
    val fixture = CommerceFixture()
    val manager = badge(fixture)
    val trial = manager.issuePioneerTrialIfNeeded()!!
    val stacked = manager.activate(
      period = PopopxNodeBadgePeriod.MONTHLY,
      source = PopopxBadgeSource.CREDITS_EXCHANGE,
      expiresAtMs = manager.stackedExpiryMs(PopopxNodeBadgePeriod.MONTHLY),
      receiptDigest = null,
    )
    // max(now, trial expiry) + 30 days, never "now + 30" on top of a live trial.
    assertEquals(trial.expiresAtMs + 30 * dayMs, stacked.expiresAtMs)
    assertEquals(trial.issuedAtMs, stacked.issuedAtMs, "issuedAt is the earliest start, not the latest purchase")
    assertEquals(PopopxBadgePhase.Active(PopopxBadgeSource.CREDITS_EXCHANGE, stacked.expiresAtMs), manager.effectivePhase())
  }

  @Test
  fun activationRejectsAnExpiryThatIsNotStrictlyInTheFuture() {
    val fixture = CommerceFixture()
    val manager = badge(fixture)
    assertFailsWith<PopopxBadgeCreditsError.ExpiryInPast> {
      manager.activate(PopopxNodeBadgePeriod.MONTHLY, PopopxBadgeSource.CREDITS_EXCHANGE, fixture.nowMs(), null)
    }
    assertNull(manager.record)
  }

  @Test
  fun inheritedActiveOutranksALongerLocalTrial() {
    val fixture = CommerceFixture()
    val manager = badge(fixture)
    manager.issuePioneerTrialIfNeeded()
    assertTrue(
      manager.inheritEntitlement(
        PopopxInheritedEntitlement(
          phaseWire = "active",
          tierWire = "m",
          expiresAtMs = fixture.nowMs() + dayMs,
          creditsBalance = 120,
          updatedAtMs = fixture.nowMs() + 1_000,
        )
      )
    )
    val phase = manager.effectivePhase()
    assertIs<PopopxBadgePhase.Active>(phase)
    assertEquals(PopopxBadgeSource.APPLE_SUBSCRIPTION, phase.source)
    assertEquals(fixture.nowMs() + dayMs, phase.expiresAtMs)
  }

  @Test
  fun aLocalActiveOutranksALongerInheritedTrial() {
    val fixture = CommerceFixture()
    val manager = badge(fixture)
    assertTrue(
      manager.inheritEntitlement(
        PopopxInheritedEntitlement(
          phaseWire = "trial",
          tierWire = "m",
          expiresAtMs = fixture.nowMs() + 500 * dayMs,
          creditsBalance = 0,
          updatedAtMs = fixture.nowMs() + 1_000,
        )
      )
    )
    val local = manager.activate(
      period = PopopxNodeBadgePeriod.MONTHLY,
      source = PopopxBadgeSource.CREDITS_EXCHANGE,
      expiresAtMs = fixture.nowMs() + 3_600_000,
      receiptDigest = null,
    )
    assertEquals(PopopxBadgePhase.Active(PopopxBadgeSource.CREDITS_EXCHANGE, local.expiresAtMs), manager.effectivePhase())
  }

  @Test
  fun inheritedTrialsOfOneClassKeepTheLaterExpiry() {
    val fixture = CommerceFixture()
    val manager = badge(fixture)
    manager.issuePioneerTrialIfNeeded()
    val remoteExpiry = fixture.nowMs() + 500 * dayMs
    assertTrue(
      manager.inheritEntitlement(
        PopopxInheritedEntitlement("trial", "m", remoteExpiry, 0, fixture.nowMs() + 1_000)
      )
    )
    assertEquals(PopopxBadgePhase.Trial(remoteExpiry), manager.effectivePhase())
  }

  @Test
  fun inheritanceRefusesStaleFramesIncludingPastADormantWatermark() {
    val fixture = CommerceFixture()
    val manager = badge(fixture)
    val watermark = fixture.nowMs() + 2_000
    assertTrue(manager.inheritEntitlement(PopopxInheritedEntitlement("active", "m", fixture.nowMs() + 30 * dayMs, 500, watermark)))
    // Equal or older: refused, so a re-ordered datagram can never resurrect or duplicate a frame.
    assertFalse(manager.inheritEntitlement(PopopxInheritedEntitlement("active", "y", fixture.nowMs() + 400 * dayMs, 900, watermark)))
    assertFalse(manager.inheritEntitlement(PopopxInheritedEntitlement("active", "y", fixture.nowMs() + 400 * dayMs, 900, watermark - 1)))

    // A dormant frame is a real statement: stored, it clears the phone's contribution but its timestamp must
    // keep every older ACTIVE frame out.
    assertTrue(manager.inheritEntitlement(PopopxInheritedEntitlement("dormant", null, 0, 0, watermark + 1_000)))
    assertEquals(PopopxBadgePhase.Dormant, manager.effectivePhase())
    assertEquals("dormant", fixture.store.readInheritedEntitlement()?.phaseWire)
    assertFalse(manager.inheritEntitlement(PopopxInheritedEntitlement("active", "m", fixture.nowMs() + 30 * dayMs, 500, watermark)))
    assertEquals(PopopxBadgePhase.Dormant, manager.effectivePhase())
  }

  @Test
  fun revokeClearsTheInheritedRowAndKeepsThisDevicesOwnRecord() {
    val fixture = CommerceFixture()
    val manager = badge(fixture)
    val local = manager.issuePioneerTrialIfNeeded()!!
    assertTrue(manager.inheritEntitlement(PopopxInheritedEntitlement("active", "m", fixture.nowMs() + 30 * dayMs, 500, fixture.nowMs() + 1_000)))
    assertIs<PopopxBadgePhase.Active>(manager.effectivePhase())

    manager.clearInherited()
    assertNull(manager.inherited)
    assertNull(fixture.store.readInheritedEntitlement())
    assertEquals(local, manager.record, "PPX-REVOKE must not touch a badge this device bought or was granted")
    assertEquals(PopopxBadgePhase.Trial(local.expiresAtMs), manager.effectivePhase())
  }

  @Test
  fun aGiftGrantLightsOnlyWithAValidSignature() {
    val fixture = CommerceFixture()
    val manager = badge(fixture)
    val now = fixture.nowMs()
    val publicKey = fixture.signature.localPublicKeyBase64URL()
    val signature = fixture.signature.signatureBase64URL(
      PopopxCommerceSignature.canonicalGrant("voucher.1", PopopxNodeBadgePeriod.MONTHLY, now, now + 30 * dayMs)
    )!!
    val grant = PopopxBadgeGrant(
      voucherId = "voucher.1",
      period = PopopxNodeBadgePeriod.MONTHLY,
      grantedAtMs = now,
      expiresAtMs = now + 30 * dayMs,
      giverPublicKey = publicKey,
      signature = signature,
    )
    // The grant's own expiry is only a promise of days; the recipient lands 30 days on their own clock.
    val record = manager.activate(grant)
    assertEquals(PopopxBadgeSource.GIFTED_VOUCHER, record.source)
    assertEquals(now + 30 * dayMs, record.expiresAtMs)

    val tampered = grant.copy(expiresAtMs = now + 400 * dayMs, voucherId = "voucher.2")
    assertFailsWith<PopopxBadgeCreditsError.VerificationFailed> { manager.activate(tampered) }
    assertFailsWith<PopopxBadgeCreditsError.VerificationFailed> { manager.activate(grant.copy(signature = "AAAA")) }
    assertEquals(record, manager.record, "a refused grant writes nothing")
  }

  @Test
  fun rotationAdvancesAtMostOncePerWindow() {
    val fixture = CommerceFixture()
    val manager = badge(fixture)
    manager.activate(
      period = PopopxNodeBadgePeriod.MONTHLY,
      source = PopopxBadgeSource.CREDITS_EXCHANGE,
      expiresAtMs = fixture.nowMs() + 30 * dayMs,
      receiptDigest = null,
    )
    manager.rotateNodeIfNeeded()
    assertEquals(1, manager.record?.rotationIndex)
    manager.rotateNodeIfNeeded()
    assertEquals(1, manager.record?.rotationIndex, "a second call inside the window is not a second move")
    fixture.advanceMs(PopopxCommerceLimits.NODE_ROTATION_SECONDS * 1_000)
    manager.rotateNodeIfNeeded()
    assertEquals(2, manager.record?.rotationIndex)
  }

  @Test
  fun wipeForgetsEveryTrace() {
    val fixture = CommerceFixture()
    val manager = badge(fixture)
    manager.issuePioneerTrialIfNeeded()
    manager.inheritEntitlement(PopopxInheritedEntitlement("active", "y", fixture.nowMs() + 400 * dayMs, 800, fixture.nowMs() + 1_000))
    manager.wipe()
    assertEquals(PopopxBadgePhase.Dormant, manager.phase)
    assertNull(manager.record)
    assertNull(manager.inherited)
    assertFalse(fixture.store.containsSecret(PopopxCommerceKeys.TRIAL_GUARD))
    assertNull(fixture.store.readInheritedEntitlement())
  }

  @Test
  fun aCodeMintedFromThisLedgerLightsOneBadgeThatNeverStacksTwiceOnRemount() {
    val fixture = CommerceFixture()
    val credits = fixture.seed(3_000)
    val voucher = credits.exchangeCreditsForVoucher(PopopxNodeBadgePeriod.MONTHLY, 1, "gift").first()
    val grant = assertNotNull(fixture.vault.authorizeRedemption(voucher.voucherId, "PPX1-the-code-text"))
    val manager = badge(fixture)
    val lit = manager.activate(grant)
    assertEquals(PopopxBadgeSource.GIFTED_VOUCHER, lit.source)
    assertEquals(fixture.nowMs() + 30 * dayMs, lit.expiresAtMs, "the recipient lands the 30 days on their own clock")
    val again = manager.activate(grant)
    assertEquals(lit.expiresAtMs, again.expiresAtMs, "a remounting card must not stack the same voucher twice")
    // The voucher is spent now, so a second authorization is honestly refused instead of re-signed.
    assertNull(fixture.vault.authorizeRedemption(voucher.voucherId, "PPX1-the-code-text"))
  }

  @Test
  fun synthesisedRecordNamesTheInheritedSourceAndPeriod() {
    val fixture = CommerceFixture()
    val manager = badge(fixture)
    manager.inheritEntitlement(PopopxInheritedEntitlement("active", "y", fixture.nowMs() + 400 * dayMs, 800, fixture.nowMs() + 1_000))
    val record = manager.effectiveRecord()
    assertNotNull(record)
    assertEquals(PopopxBadgeSource.APPLE_SUBSCRIPTION, record.source)
    assertEquals(PopopxNodeBadgePeriod.ANNUAL, record.period)
    assertTrue(PopopxInheritedEntitlement("active", "lifetime", 0, 0, 1).isPermanent)
  }
}
