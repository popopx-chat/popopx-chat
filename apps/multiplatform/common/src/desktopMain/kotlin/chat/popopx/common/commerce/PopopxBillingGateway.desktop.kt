package chat.popopx.common.commerce

/**
 * The desktop actual: no store, no voucher channel — the desktop build sells nothing, which is the state its
 * 376 snapshot baselines were taken against.
 */
actual object PopopxBillingGateway {
  actual val channel: PopopxBillingChannel = PopopxBillingChannel.VOUCHER

  actual fun isStoreReady(): Boolean = false

  actual suspend fun probeStoreReadiness(): Boolean = false

  actual suspend fun loadCatalog(): List<PopopxBillingProduct> =
    PopopxBillingSku.entries.map { PopopxBillingProduct(it, it.fallbackPriceText) }

  actual suspend fun purchase(sku: PopopxBillingSku): PopopxBillingResult = PopopxBillingResult.StoreUnavailable

  actual suspend fun finishPurchase(purchase: PopopxBillingResult.Purchased) {}

  actual suspend fun unfinishedPurchases(): List<PopopxBillingResult.Purchased> = emptyList()

  actual suspend fun restorePurchases(): PopopxBillingRestoreResult =
    PopopxBillingRestoreResult.Purchases(emptyList())
}
