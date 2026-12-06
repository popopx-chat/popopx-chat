package chat.popopx.common.commerce

import chat.popopx.common.platform.platform

/**
 * The android actual: every answer comes from the flavor through the platform bridge ([platform]), so commonMain
 * never names Play Billing — the google flavor implements the bridge over Play, the foss flavor answers the
 * voucher channel without any billing SDK.
 */
actual object PopopxBillingGateway {
  actual val channel: PopopxBillingChannel
    get() = platform.androidPopopxBillingChannel

  actual fun isStoreReady(): Boolean = platform.androidPopopxBillingReady()

  actual suspend fun probeStoreReadiness(): Boolean = platform.androidPopopxProbeStoreReadiness()

  actual suspend fun loadCatalog(): List<PopopxBillingProduct> = platform.androidPopopxLoadCatalog()

  actual suspend fun purchase(sku: PopopxBillingSku): PopopxBillingResult = platform.androidPopopxPurchase(sku)

  actual suspend fun finishPurchase(purchase: PopopxBillingResult.Purchased) {
    platform.androidPopopxFinishPurchase(purchase)
  }

  actual suspend fun unfinishedPurchases(): List<PopopxBillingResult.Purchased> =
    platform.androidPopopxUnfinishedPurchases()

  actual suspend fun restorePurchases(): PopopxBillingRestoreResult = platform.androidPopopxRestorePurchases()
}
