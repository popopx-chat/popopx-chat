package chat.popopx.app.commerce

import chat.popopx.common.commerce.PopopxBillingKind
import chat.popopx.common.commerce.PopopxBillingSku
import chat.popopx.common.commerce.PopopxNodeBadgePeriod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The seven product ids are the contract with Play Console and with `scripts/parity/sku-map.json`
// (the iOS `PopopxNodeBadgeSku` values). Renaming one compiles everywhere and silently breaks
// purchases on the store side, so the literals are pinned here, char for char.
//
// The other half is the mapping tables: which ids are subscriptions (base plan ids), which are
// one-time (no base plan), and which carry a credit face value — the settle path reads all three.

class PopopxBillingSkuTest {
  @Test
  fun theSevenProductIdsAreTheParityLiterals() {
    assertEquals(
      listOf(
        "com.popopx.badge.node.monthly",
        "com.popopx.badge.node.annual",
        "com.popopx.gift.node.monthly",
        "com.popopx.gift.node.annual",
        "com.popopx.credits.100",
        "com.popopx.credits.500",
        "com.popopx.credits.2000",
      ),
      PopopxBillingSku.entries.map { it.productId },
    )
  }

  @Test
  fun subscriptionsAreTheTwoBadgeTiersWithTheirBasePlans() {
    val subscriptions = PopopxBillingSku.entries.filter { it.isSubscription }
    assertEquals(listOf(PopopxBillingSku.SUBSCRIPTION_MONTHLY, PopopxBillingSku.SUBSCRIPTION_ANNUAL), subscriptions)
    assertEquals("monthly", PopopxBillingSku.SUBSCRIPTION_MONTHLY.basePlanId)
    assertEquals("annual", PopopxBillingSku.SUBSCRIPTION_ANNUAL.basePlanId)
    assertEquals(PopopxNodeBadgePeriod.MONTHLY, PopopxBillingSku.SUBSCRIPTION_MONTHLY.period)
    assertEquals(PopopxNodeBadgePeriod.ANNUAL, PopopxBillingSku.SUBSCRIPTION_ANNUAL.period)
    assertNull(PopopxBillingSku.SUBSCRIPTION_MONTHLY.creditAmount)
  }

  @Test
  fun theGiftCardsAreOneTimeAndCarryTheirPeriod() {
    for (sku in listOf(PopopxBillingSku.GIFT_MONTHLY, PopopxBillingSku.GIFT_ANNUAL)) {
      assertEquals(PopopxBillingKind.GIFT_CARD, sku.kind)
      assertTrue(sku.isOneTime)
      assertNull(sku.basePlanId)
      assertNull(sku.creditAmount)
    }
    assertEquals(PopopxNodeBadgePeriod.MONTHLY, PopopxBillingSku.GIFT_MONTHLY.period)
    assertEquals(PopopxNodeBadgePeriod.ANNUAL, PopopxBillingSku.GIFT_ANNUAL.period)
  }

  @Test
  fun theCreditTiersCarryTheParityFaceValues() {
    val credits = PopopxBillingSku.entries.filter { it.kind == PopopxBillingKind.CREDITS }
    assertEquals(listOf(100, 500, 2_000), credits.map { it.creditAmount })
    assertEquals(listOf("$1.99", "$8.99", "$29.99"), credits.map { it.fallbackPriceText })
    for (sku in credits) {
      assertNull(sku.period)
      assertNull(sku.basePlanId)
      assertTrue(sku.isOneTime)
    }
  }

  @Test
  fun fromProductIdAnswersExactlyOrNotAtAll() {
    for (sku in PopopxBillingSku.entries) {
      assertEquals(sku, PopopxBillingSku.fromProductId(sku.productId))
    }
    assertNull(PopopxBillingSku.fromProductId("com.popopx.badge.node.weekly"))
    assertNull(PopopxBillingSku.fromProductId(""))
  }
}
