package com.popopxchat.popopx

import chat.popopx.common.commerce.PopopxBillingChannel
import chat.popopx.common.commerce.PopopxBillingProduct
import chat.popopx.common.commerce.PopopxBillingRestoreResult
import chat.popopx.common.commerce.PopopxBillingResult
import chat.popopx.common.commerce.PopopxBillingSku
import chat.popopx.common.platform.Log
import chat.popopx.common.views.badges.BadgeProduct
import chat.popopx.common.views.badges.BadgePurchaseOutcome
import chat.popopx.common.views.badges.BadgeStoreError
import chat.popopx.common.views.badges.BadgeStoreProductId
import chat.popopx.common.views.badges.BadgeStoreReceipt

// Play Billing is only in the google flavor, so the Play country stays unknown here
fun loadPlayStoreCountry() {}

const val hasPlatformStore = false

// No store in this flavor: no product is offered, so the purchase screen shows nothing to buy
// TODO [badges] this build pays via Stripe/crypto - the badge service catalog replaces these
@Suppress("UNUSED_PARAMETER")
suspend fun loadBadgeProducts(oneTimeIds: List<BadgeStoreProductId>, subscriptionIds: List<BadgeStoreProductId>): List<BadgeProduct> {
  Log.w(TAG, "loadBadgeProducts: no store in the foss build, use the google variant to buy from Play")
  return emptyList()
}

@Suppress("UNUSED_PARAMETER")
suspend fun purchaseBadge(id: BadgeStoreProductId, invoiceId: String): BadgePurchaseOutcome =
  throw BadgeStoreError.StoreUnavailable

@Suppress("UNUSED_PARAMETER")
suspend fun acknowledgeBadgePurchase(receipt: BadgeStoreReceipt) {}

@Suppress("UNUSED_PARAMETER")
suspend fun finishBadgePurchase(receipt: BadgeStoreReceipt) {}

suspend fun unfinishedBadgePurchases(): List<BadgePurchaseOutcome> = emptyList()

@Suppress("UNUSED_PARAMETER")
fun manageBadgeSubscription(productId: String) {}


// MARK: - The POPOPX seven-SKU lane (D-C), foss channel
//
// This build is distributed outside Play, so the purchase channel is voucher redemption: the paywall lists the
// seven tiers at their published prices, the buy action leaves for the standalone checkout (or the seal-framed bill
// bot), and the entitlement lands when the returned PPX1-/PPXC1- code is redeemed inside the app. No billing SDK,
// no Play services call anywhere in this file.

fun popopxBillingChannel(): PopopxBillingChannel = PopopxBillingChannel.VOUCHER

fun popopxBillingReady(): Boolean = false

// No store exists in this flavor, so there is nothing to handshake: the probe answers false without
// touching any Play services class (the F-Droid build must not carry GMS dependencies).
suspend fun popopxProbeBillingReadiness(): Boolean = false

// The catalog still answers, priced with the published fallback strings: the tiers exist on this channel, they are
// just not sold by a store inside the app.
suspend fun loadPopopxBillingCatalog(): List<PopopxBillingProduct> =
  PopopxBillingSku.entries.map { PopopxBillingProduct(it, it.fallbackPriceText) }

@Suppress("UNUSED_PARAMETER")
suspend fun purchasePopopxBillingSku(sku: PopopxBillingSku): PopopxBillingResult = PopopxBillingResult.StoreUnavailable

@Suppress("UNUSED_PARAMETER")
suspend fun finishPopopxBillingPurchase(purchase: PopopxBillingResult.Purchased) {}

suspend fun unfinishedPopopxBillingPurchases(): List<PopopxBillingResult.Purchased> = emptyList()

// Nothing to restore by definition: this channel keeps no store-side purchase history, and its entitlements are
// already in the voucher wallet when the redemption succeeded.
suspend fun restorePopopxBillingPurchases(): PopopxBillingRestoreResult =
  PopopxBillingRestoreResult.Purchases(emptyList())
