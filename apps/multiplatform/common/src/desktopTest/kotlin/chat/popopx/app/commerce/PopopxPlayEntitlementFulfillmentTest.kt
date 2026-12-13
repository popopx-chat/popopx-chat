package chat.popopx.app.commerce

import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxBillingRestoreResult
import chat.popopx.common.commerce.PopopxBillingResult
import chat.popopx.common.commerce.PopopxBillingSku
import chat.popopx.common.commerce.PopopxMembershipGate
import chat.popopx.common.commerce.PopopxStoreEntitlements
import chat.popopx.common.commerce.PopopxStoreSource
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The fulfillment half of the Play lane, asserted offline: a settled receipt must light its goods BEFORE the
// store transaction is finished (acknowledge/consume), the same purchase replayed through a sweep, a restore or
// a relaunch must never credit twice, and a receipt that cannot be delivered must stay unfinished so the next
// launch retries it. The store side is scripted; the badge table, the sealed credits ledger, the vault and the
// membership gate are the production objects over an isolated PropertiesSettings.
class PopopxPlayEntitlementFulfillmentTest {
  private val fixture = CommerceFixture()
  private val badge = PopopxBadgeManager(fixture.defaults, fixture.store) { fixture.nowMs() }
  private val gate = PopopxMembershipGate(fixture.defaults, fixture.store, badge, { fixture.nowMs() }, enforced = true)
  private val source = ScriptedStoreSource()
  private val entitlements = PopopxStoreEntitlements(badge, fixture.vault, fixture.manager, gate, source)

  private fun subscription(digest: String, expiresAtMs: Long? = fixture.nowMs() + 30 * CommerceFixture.DAY_MS) =
    PopopxBillingResult.Purchased(PopopxBillingSku.SUBSCRIPTION_MONTHLY, digest, receiptExpiresAtMs = expiresAtMs)

  private fun creditsPurchase(digest: String, sku: PopopxBillingSku = PopopxBillingSku.CREDITS_100) =
    PopopxBillingResult.Purchased(sku, digest)

  @Test
  fun aSubscriptionLightsTheBadgeBeforeTheStoreAcknowledges() = runBlocking<Unit> {
    val purchase = subscription("digest.sub.1")
    source.unfinished += purchase
    // Read the badge table from inside the finish call: the acknowledgement must only ever see a lit badge.
    val recordsAtFinish = mutableListOf<String?>()
    source.onFinish = { recordsAtFinish += badge.record()?.receiptDigest }
    entitlements.recoverUnfinished()
    assertEquals(listOf<String?>("digest.sub.1"), recordsAtFinish)
    assertEquals(listOf("digest.sub.1"), source.finished.map { it.receiptDigest })
    val record = assertNotNull(badge.record())
    assertEquals("digest.sub.1", record.receiptDigest)
    assertEquals(fixture.nowMs() + 30 * CommerceFixture.DAY_MS, record.expiresAtMs)
    assertTrue(badge.phase().isLit)
    assertTrue(gate.hasActiveSubscription)
  }

  @Test
  fun theCreditLandsBeforeTheStoreIsToldToConsume() = runBlocking<Unit> {
    val purchase = creditsPurchase("digest.cr.1", PopopxBillingSku.CREDITS_500)
    source.unfinished += purchase
    // The consume call is the point of no return: at that instant the balance must already be durable.
    val balancesAtFinish = mutableListOf<Int>()
    source.onFinish = { balancesAtFinish += fixture.manager.balance }
    entitlements.recoverUnfinished()
    assertEquals(listOf(500), balancesAtFinish)
    assertEquals(500, fixture.manager.balance)
    assertEquals(1, fixture.manager.recentEntries.size)
    assertEquals(1, source.finished.size)
  }

  @Test
  fun aReplayedPurchaseTokenIsNotCreditedTwice() = runBlocking<Unit> {
    val purchase = creditsPurchase("digest.cr.replay", PopopxBillingSku.CREDITS_2000)
    source.unfinished += purchase
    entitlements.recoverUnfinished()
    assertEquals(2_000, fixture.manager.balance)

    // A relaunch's restore sweep sees the same store-side purchase (the consume may not have been observed).
    // The ledger's replay guard is the idempotency boundary: the balance and the book do not move, while the
    // one-time row is still finished so it can finally leave the store. (The router re-answers a re-delivery
    // as a delivery — only gifts report AlreadyApplied — so the count still says one.)
    source.unfinished.clear()
    source.restored += purchase
    val outcome = entitlements.restore()
    assertEquals(PopopxStoreEntitlements.RestoreOutcome.Restored(1), outcome)
    assertEquals(2_000, fixture.manager.balance)
    assertEquals(1, fixture.manager.recentEntries.size)
    assertEquals(2, source.finished.size)

    // And a second restart sweep over the same scripted hold changes nothing at all.
    entitlements.recoverUnfinished()
    assertEquals(2_000, fixture.manager.balance)
    assertEquals(1, fixture.manager.recentEntries.size)
  }

  @Test
  fun anUndeliverableSubscriptionStaysUnfinishedForTheNextSweep() = runBlocking<Unit> {
    val purchase = subscription("digest.sub.expired", expiresAtMs = fixture.nowMs() - 1)
    source.unfinished += purchase
    entitlements.recoverUnfinished()
    // The store's own expiry says this receipt is dead: nothing is lit, and the transaction is NOT acknowledged,
    // so a real re-delivery can still be judged on its own facts.
    assertNull(badge.record())
    assertFalse(gate.hasActiveSubscription)
    assertTrue(source.finished.isEmpty())
  }

  @Test
  fun aRestoreLightsASubscriptionThatSurvivesARelaunch() = runBlocking<Unit> {
    source.restored += subscription("digest.sub.restore")
    assertEquals(PopopxStoreEntitlements.RestoreOutcome.Restored(1), entitlements.restore())
    // Subscriptions are never consumed or acknowledged by the restore sweep.
    assertTrue(source.finished.isEmpty())
    assertTrue(badge.phase().isLit)

    // A relaunch reads the same sealed tables back without the store's help.
    val reopenedBadge = PopopxBadgeManager(fixture.defaults, fixture.store) { fixture.nowMs() }
    assertTrue(reopenedBadge.phase().isLit)

    // The same purchase delivered again re-answers from the stored digest: the expiry does not shrink or move.
    val expiry = assertNotNull(badge.record()).expiresAtMs
    entitlements.restore()
    assertEquals(expiry, assertNotNull(badge.record()).expiresAtMs)
    assertTrue(source.finished.isEmpty())
  }

  @Test
  fun aRestoredGiftIsMintedExactlyOnce() = runBlocking<Unit> {
    val purchase = PopopxBillingResult.Purchased(PopopxBillingSku.GIFT_MONTHLY, "digest.gift.1")
    source.unfinished += purchase
    entitlements.recoverUnfinished()
    assertEquals(1, fixture.vault.vouchers().size)

    source.unfinished.clear()
    source.restored += purchase
    assertEquals(PopopxStoreEntitlements.RestoreOutcome.NothingToRestore, entitlements.restore())
    assertEquals(1, fixture.vault.vouchers().size)
  }
}

/**
 * The store script: what a sweep or restore would see, and the finish log with a hook that reads the local state
 * at the exact moment the production code calls `finishPurchase` (acknowledge/consume).
 */
private class ScriptedStoreSource : PopopxStoreSource {
  val unfinished = mutableListOf<PopopxBillingResult.Purchased>()
  val restored = mutableListOf<PopopxBillingResult.Purchased>()
  val finished = mutableListOf<PopopxBillingResult.Purchased>()
  var onFinish: () -> Unit = {}

  override suspend fun unfinishedPurchases(): List<PopopxBillingResult.Purchased> = unfinished.toList()

  override suspend fun finishPurchase(purchase: PopopxBillingResult.Purchased) {
    onFinish()
    finished += purchase
  }

  override suspend fun restorePurchases(): PopopxBillingRestoreResult =
    PopopxBillingRestoreResult.Purchases(restored.toList())
}
