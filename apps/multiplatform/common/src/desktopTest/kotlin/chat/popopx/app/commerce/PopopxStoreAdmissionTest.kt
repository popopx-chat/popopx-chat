package chat.popopx.app.commerce

import chat.popopx.common.commerce.PopopxBillingChannel
import chat.popopx.common.commerce.PopopxBillingResult
import chat.popopx.common.commerce.PopopxStoreAdmission
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// The paywall's lane admission, pinned on the field report it exists for (Huawei ELE-AL00, 2026-12-06):
// the ROM keeps a `com.android.vending` entry, so the cheap package probe says "store present", but
// `BillingClient.startConnection` answers BILLING_UNAVAILABLE and the page must end up on the external
// checkout/voucher lane — not stuck on a "store unavailable" CTA. These tests drive the class the same
// way the sheet does: initial package verdict, then the async handshake, then purchase outcomes.

class PopopxStoreAdmissionTest {
  @Test
  fun vendingPackageWithoutWorkingBillingFallsBackToTheExternalLane() {
    // The Huawei case: package present, handshake false.
    val admission = PopopxStoreAdmission(PopopxBillingChannel.GOOGLE_PLAY, packagePresent = true)
    assertTrue(admission.storeReady)

    admission.applyProbe(ready = false)

    assertFalse(admission.storeReady)
    assertTrue(admission.externalLane)
  }

  @Test
  fun anUnavailablePurchaseVerdictDemotesForTheRestOfTheSession() {
    val admission = PopopxStoreAdmission(PopopxBillingChannel.GOOGLE_PLAY, packagePresent = true)
    admission.applyProbe(ready = true)
    assertTrue(admission.storeReady)

    admission.applyOutcome(PopopxBillingResult.StoreUnavailable)

    assertFalse(admission.storeReady)
    // Final: a later probe (e.g. a re-entered sheet panel) must not re-open the dead lane.
    admission.applyProbe(ready = true)
    assertFalse(admission.storeReady)
    assertTrue(admission.externalLane)
  }

  @Test
  fun settledPurchasesThatAreNotUnavailableKeepTheStoreLane() {
    val outcomes = listOf<PopopxBillingResult>(
      PopopxBillingResult.Pending,
      PopopxBillingResult.Cancelled,
      PopopxBillingResult.Failed("declined"),
      PopopxBillingResult.Purchased(
        sku = chat.popopx.common.commerce.PopopxBillingSku.CREDITS_100,
        receiptDigest = "digest",
      ),
    )
    for (outcome in outcomes) {
      val admission = PopopxStoreAdmission(PopopxBillingChannel.GOOGLE_PLAY, packagePresent = true)
      admission.applyProbe(ready = true)
      admission.applyOutcome(outcome)
      assertTrue(admission.storeReady, "outcome $outcome must not demote the lane")
    }
  }

  @Test
  fun theVoucherChannelNeverOpensTheStoreLane() {
    val admission = PopopxStoreAdmission(PopopxBillingChannel.VOUCHER, packagePresent = true)
    assertFalse(admission.storeReady)
    assertTrue(admission.externalLane)

    admission.applyProbe(ready = true)

    assertFalse(admission.storeReady)
    assertTrue(admission.externalLane)
  }

  @Test
  fun aVerifiedHandshakeOpensTheStoreLaneWhenThePackageProbeCouldNot() {
    // e.g. a scoped package query missing while BillingClient itself would work.
    val admission = PopopxStoreAdmission(PopopxBillingChannel.GOOGLE_PLAY, packagePresent = false)
    assertTrue(admission.externalLane)

    admission.applyProbe(ready = true)

    assertTrue(admission.storeReady)
    assertFalse(admission.externalLane)
  }
}
