package chat.popopx.app.commerce

import chat.popopx.common.commerce.PopopxBadgeCreditsError
import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxBadgePhase
import chat.popopx.common.commerce.PopopxBadgeSource
import chat.popopx.common.commerce.PopopxCommerceGrants
import chat.popopx.common.commerce.PopopxCommerceKeys
import chat.popopx.common.commerce.PopopxCommerceSignalGate
import chat.popopx.common.commerce.PopopxCreditsEntry
import chat.popopx.common.commerce.PopopxCreditsEntryKind
import chat.popopx.common.commerce.PopopxCreditsGrant
import chat.popopx.common.commerce.PopopxCreditsWallet
import chat.popopx.common.commerce.PopopxNodeBadgePeriod
import chat.popopx.common.commerce.PopopxBadgeGrant
import chat.popopx.common.commerce.PopopxVoucherState
import chat.popopx.common.discover.PopopxSubscriptionEngine
import chat.popopx.common.signal.PopopxRedemptionOutcome
import chat.popopx.common.signal.PopopxSignal
import chat.popopx.common.signal.PopopxSignalChatKind
import chat.popopx.common.signal.PopopxSignalDisposition
import chat.popopx.common.signal.PopopxSignalInbound
import chat.popopx.common.signal.PopopxSignalKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// The receiving half of the commerce signal lane and the credits book behind it:
//
//  * a verified ACK lights the badge (`PopopxBadgeManager.activate(grant)`), which before this
//    round decoded, checked and then dropped the grant — the voucher was spent and nothing lit;
//  * a replayed credit ACK answers Completed without moving the number a second time;
//  * the ledger is sealed at rest (`{"v":2",…}`), migrates a plaintext array once, and an
//    unreadable book never zeroes the wallet;
//  * a credit gift card is minted at 1:1 face value and any other amount is refused.

private const val DAY_MS = 86_400_000L

class PopopxCommerceSettlementTest {
  private val fixture = CommerceFixture()
  private val badge = PopopxBadgeManager(fixture.defaults, fixture.store) { fixture.nowMs() }
  private var awaiting: String? = null
  private val gate = PopopxCommerceSignalGate(
    vault = fixture.vault,
    credits = fixture.manager,
    badge = badge,
    engine = PopopxSubscriptionEngine(fixture.defaults, nowMs = { fixture.nowMs() }),
    awaitingVoucherId = { awaiting },
  )
  private val start = CommerceFixture.START_MS

  private fun inbound(kind: PopopxSignalKind, payload: String) =
    PopopxSignalInbound(PopopxSignal(kind, payload), 7L, 1L, null, PopopxSignalChatKind.DIRECT, fixture.nowMs())

  private fun signedBadgeGrant(voucherId: String, expiresAtMs: Long): PopopxBadgeGrant {
    val canonical = PopopxCommerceSignatureBytes.badge(voucherId, PopopxNodeBadgePeriod.MONTHLY, start, expiresAtMs)
    val signature = fixture.signature.signatureBase64URL(canonical)
    assertNotNull(signature)
    return PopopxBadgeGrant(voucherId, PopopxNodeBadgePeriod.MONTHLY, start, expiresAtMs, fixture.signature.localPublicKeyBase64URL(), signature)
  }

  private fun signedCreditGrant(voucherId: String, amount: Int): PopopxCreditsGrant {
    val canonical = PopopxCommerceSignatureBytes.credit(voucherId, amount, start)
    val signature = fixture.signature.signatureBase64URL(canonical)
    assertNotNull(signature)
    return PopopxCreditsGrant(voucherId, amount, start, fixture.signature.localPublicKeyBase64URL(), signature)
  }

  @Test
  fun aVerifiedBadgeAckLightsTheBadgeAndSettlesCompleted() {
    val grant = signedBadgeGrant("voucher.1", start + 30 * DAY_MS)
    awaiting = "voucher.1"
    val disposition = gate.consume(inbound(PopopxSignalKind.EXTERNAL_REDEEM_ACK, PopopxCommerceGrants.encodeBadge(grant)!!))
    val settle = assertIs<PopopxSignalDisposition.SettleAck>(disposition)
    assertEquals(PopopxRedemptionOutcome.Completed("voucher.1"), settle.outcome)
    val phase = assertIs<PopopxBadgePhase.Active>(badge.phase())
    assertEquals(PopopxBadgeSource.GIFTED_VOUCHER, phase.source)
    assertEquals(start + 30 * DAY_MS, phase.expiresAtMs)
    assertTrue(fixture.manager.hasRedeemed("voucher.1"))
  }

  @Test
  fun anAckForAnotherVoucherChangesNothing() {
    val grant = signedBadgeGrant("voucher.1", start + 30 * DAY_MS)
    awaiting = "somebody-elses-voucher"
    val disposition = gate.consume(inbound(PopopxSignalKind.EXTERNAL_REDEEM_ACK, PopopxCommerceGrants.encodeBadge(grant)!!))
    assertEquals(PopopxSignalDisposition.DropWithoutDeleting, disposition)
    assertEquals(PopopxBadgePhase.Dormant, badge.phase())
    assertFalse(fixture.manager.hasRedeemed("voucher.1"))
  }

  @Test
  fun anUndecodableAckIsDroppedBeforeAnyStateChanges() {
    awaiting = "voucher.1"
    val disposition = gate.consume(inbound(PopopxSignalKind.EXTERNAL_REDEEM_ACK, "AAAA"))
    assertEquals(PopopxSignalDisposition.DropWithoutDeleting, disposition)
    assertEquals(PopopxBadgePhase.Dormant, badge.phase())
  }

  @Test
  fun aCreditAckCreditsExactlyOnceEvenWhenItArrivesTwice() {
    val grant = signedCreditGrant("credit.1", 500)
    awaiting = "credit.1"
    val payload = PopopxCommerceGrants.encodeCredit(grant)!!
    val first = assertIs<PopopxSignalDisposition.SettleAck>(
      gate.consume(inbound(PopopxSignalKind.CREDIT_EXT_REDEEM_ACK, payload))
    )
    assertEquals(PopopxRedemptionOutcome.Completed("credit.1"), first.outcome)
    assertEquals(500, fixture.manager.balance)
    // The replay guard answers "already done" as Completed; the number must not move again.
    val second = assertIs<PopopxSignalDisposition.SettleAck>(
      gate.consume(inbound(PopopxSignalKind.CREDIT_EXT_REDEEM_ACK, payload))
    )
    assertEquals(PopopxRedemptionOutcome.Completed("credit.1"), second.outcome)
    assertEquals(500, fixture.manager.balance)
    assertEquals(1, fixture.manager.recentEntries.size)
    assertNotNull(fixture.vault.creditGrant("credit.1"))
  }

  @Test
  fun theLedgerIsSealedAtRestAndReadsBack() {
    val manager = fixture.seed(700)
    val raw = fixture.defaults.getStringOrNull(PopopxCommerceKeys.LEDGER)
    assertNotNull(raw)
    assertTrue(raw.trimStart().startsWith("{\"v\":2"))
    // The kind's wire literal is the plaintext that used to sit in this row; the seal must hide it.
    assertFalse(raw.contains(PopopxCreditsEntryKind.RED_PACKET_RECEIVED.wireValue))
    val reopened = fixture.reopened()
    assertEquals(manager.entries.map { it.id }, reopened.entries.map { it.id })
    assertEquals(700, reopened.balance)
  }

  @Test
  fun aLegacyPlaintextLedgerIsMigratedOnRead() {
    fixture.seed(120)
    val entries = fixture.manager.entries
    fixture.store.writeList(PopopxCreditsEntry.serializer(), PopopxCommerceKeys.LEDGER, entries)
    assertTrue(fixture.defaults.getStringOrNull(PopopxCommerceKeys.LEDGER)!!.trimStart().startsWith("["))
    val reopened = fixture.reopened()
    assertEquals(entries.map { it.id }, reopened.entries.map { it.id })
    assertEquals(120, reopened.balance)
    assertTrue(fixture.defaults.getStringOrNull(PopopxCommerceKeys.LEDGER)!!.trimStart().startsWith("{\"v\":2"))
  }

  @Test
  fun anUnreadableBookKeepsTheBalanceAndRaisesTheMarker() {
    fixture.store.writeWallet(
      PopopxCreditsWallet(PopopxCreditsWallet.CURRENT_VERSION, 500, fixture.nowMs(), false)
    )
    fixture.defaults.putString(PopopxCommerceKeys.LEDGER, "{\"v\":2,\"iv\":\"AAAA\",\"data\":\"AAAA\"}")
    val reopened = fixture.reopened()
    // A failed unseal is not a complete history: the wallet stays as persisted, marked for a check.
    assertEquals(500, reopened.balance)
    assertTrue(reopened.needsReconcile)
    assertTrue(reopened.entries.isEmpty())
  }

  @Test
  fun aVoucherMintedByTheCreditsManagerIsAuthorisedByTheGate() {
    // The giver side of an inbound CREDIT_CHAT_REDEEM_REQ: the mint sheet goes through the credits
    // manager, the signal gate reads the vault. With two vault instances over one prefs slot the
    // minted voucher sits in the manager's private cache and the gate answers the peer's valid
    // request with silence (`DeleteRow`) — no ACK, card stuck on "redeem".
    fixture.seed(500)
    val voucher = fixture.manager.exchangeCreditsForCreditVoucher(100, 1, "for a friend").single()
    val answer = assertIs<PopopxSignalDisposition.AnswerRequest>(
      gate.consume(inbound(PopopxSignalKind.CREDIT_CHAT_REDEEM_REQ, voucher.voucherId))
    )
    assertEquals(PopopxSignalKind.CREDIT_EXT_REDEEM_ACK, answer.ackSignal.kind)
    val grant = assertNotNull(PopopxCommerceGrants.decodeCredit(answer.ackSignal.payload))
    assertEquals(voucher.voucherId, grant.voucherId)
    assertEquals(100, grant.creditsAmount)
    assertEquals(PopopxVoucherState.REDEEMED, fixture.vault.voucher(voucher.voucherId)?.state)
    // Second REQ for the same voucher is refused (double-spend guard) and deletes the row.
    assertEquals(
      PopopxSignalDisposition.DeleteRow,
      gate.consume(inbound(PopopxSignalKind.CREDIT_CHAT_REDEEM_REQ, voucher.voucherId)),
    )
  }

  @Test
  fun aCreditGiftCardCostsItsFaceValueAndRefusesOtherAmounts() {
    fixture.seed(600)
    val vouchers = fixture.manager.exchangeCreditsForCreditVoucher(500, 1, "test mint")
    assertEquals(1, vouchers.size)
    assertTrue(vouchers.first().isCreditVoucher)
    assertEquals(500, vouchers.first().creditsAmount)
    assertEquals(100, fixture.manager.balance)
    val entry = fixture.manager.recentEntries.first()
    assertEquals(PopopxCreditsEntryKind.CREDIT_GIFT_SENT, entry.kind)
    assertEquals(-500, entry.amount)
    assertEquals(100, entry.balanceAfter)
    // A free-typed amount would be a money-transfer instrument, so it is refused before any debit.
    assertFailsWith<PopopxBadgeCreditsError.SignalRejected> {
      fixture.manager.exchangeCreditsForCreditVoucher(250, 1, "test mint")
    }
    assertEquals(100, fixture.manager.balance)
  }
}

/** Canonical preimages, written through the production builders so the test signs the pinned bytes. */
private object PopopxCommerceSignatureBytes {
  fun badge(voucherId: String, period: PopopxNodeBadgePeriod, grantedAtMs: Long, expiresAtMs: Long): ByteArray =
    chat.popopx.common.commerce.PopopxCommerceSignature.canonicalGrant(voucherId, period, grantedAtMs, expiresAtMs)

  fun credit(voucherId: String, amount: Int, grantedAtMs: Long): ByteArray =
    chat.popopx.common.commerce.PopopxCommerceSignature.canonicalCreditGrant(voucherId, amount, grantedAtMs)
}
