package chat.popopx.common.commerce

/**
 * The seven POPOPX entitlements, character-for-character the ids in `scripts/parity/sku-map.json` (whose source of
 * truth is `PopopxNodeBadgeSku`, `PopopxBadgeCreditsModels.swift`). The map is the one place both stores are pinned
 * against; this enum is the Kotlin reading of it, and `PopopxBillingSkuTest` compares the two lists by value.
 *
 * `fallbackPriceText` is iOS's `fallbackPriceText` (`:149-235`): what the paywall prints when the store cannot be
 * queried. It is display-only — a real store price always wins.
 */
enum class PopopxBillingSku(
  val productId: String,
  val basePlanId: String?,
  val kind: PopopxBillingKind,
  val period: PopopxNodeBadgePeriod?,
  val creditAmount: Int?,
  val fallbackPriceText: String,
) {
  SUBSCRIPTION_MONTHLY(
    "com.popopx.badge.node.monthly", "monthly", PopopxBillingKind.SUBSCRIPTION,
    PopopxNodeBadgePeriod.MONTHLY, null, "$6.99",
  ),
  SUBSCRIPTION_ANNUAL(
    "com.popopx.badge.node.annual", "annual", PopopxBillingKind.SUBSCRIPTION,
    PopopxNodeBadgePeriod.ANNUAL, null, "$49.99",
  ),
  GIFT_MONTHLY(
    "com.popopx.gift.node.monthly", null, PopopxBillingKind.GIFT_CARD,
    PopopxNodeBadgePeriod.MONTHLY, null, "$6.99",
  ),
  GIFT_ANNUAL(
    "com.popopx.gift.node.annual", null, PopopxBillingKind.GIFT_CARD,
    PopopxNodeBadgePeriod.ANNUAL, null, "$49.99",
  ),
  CREDITS_100("com.popopx.credits.100", null, PopopxBillingKind.CREDITS, null, 100, "$1.99"),
  CREDITS_500("com.popopx.credits.500", null, PopopxBillingKind.CREDITS, null, 500, "$8.99"),
  CREDITS_2000("com.popopx.credits.2000", null, PopopxBillingKind.CREDITS, null, 2_000, "$29.99"),
  ;

  val isSubscription: Boolean get() = kind == PopopxBillingKind.SUBSCRIPTION
  val isOneTime: Boolean get() = !isSubscription

  companion object {
    fun fromProductId(productId: String): PopopxBillingSku? = entries.firstOrNull { it.productId == productId }

    val subscriptions: List<PopopxBillingSku> = entries.filter { it.isSubscription }
    val oneTime: List<PopopxBillingSku> = entries.filter { it.isOneTime }
  }
}

enum class PopopxBillingKind { SUBSCRIPTION, GIFT_CARD, CREDITS }

/**
 * Which purchase channel this build runs: Play Billing in the google flavor, voucher redemption (no third-party
 * payment SDK) in the foss flavor, the same split `sku-map.json` records under `channels.androidGoogle/androidFoss`.
 */
enum class PopopxBillingChannel { GOOGLE_PLAY, VOUCHER }

/**
 * One sellable row as the store knows it: its SKU, the price string the store itself printed, and — when the
 * store hands one over — the same price as a number. The numeric pair exists so the paywall can compute the
 * annual tier's "Save %" from live prices (iOS `percentSaved`); a row without it simply carries no badge
 * rather than a guessed one.
 */
data class PopopxBillingProduct(
  val sku: PopopxBillingSku,
  val priceText: String,
  val priceAmountMicros: Long? = null,
  val currencyCode: String? = null,
)

/** The outcome of one purchase attempt. The raw token never crosses this boundary — only its short digest. */
sealed class PopopxBillingResult {
  /**
   * A settled purchase. [receiptExpiresAtMs] is the store's own expiry for a subscription when it can be read
   * without server verification; null means "use the period's days", iOS's `:239-241` fallback.
   */
  data class Purchased(
    val sku: PopopxBillingSku,
    val receiptDigest: String,
    val receiptExpiresAtMs: Long? = null,
    /** The store's own auto-renew flag for a subscription purchase; null for one-time rows and older stores. */
    val autoRenewing: Boolean? = null,
  ) : PopopxBillingResult()

  /** The store accepted but has not settled yet (slow payment, Ask-to-Buy equivalent); nothing is lit. */
  data object Pending : PopopxBillingResult()

  data object Cancelled : PopopxBillingResult()

  data object StoreUnavailable : PopopxBillingResult()

  data class Failed(val reason: String?) : PopopxBillingResult()
}

/** The raw answer of a restore sweep; entitlement application happens in [PopopxStoreEntitlements]. */
sealed class PopopxBillingRestoreResult {
  data class Purchases(val purchases: List<PopopxBillingResult.Purchased>) : PopopxBillingRestoreResult()
  data object StoreUnavailable : PopopxBillingRestoreResult()
}

/**
 * The dual-channel billing gateway (D-C): `expect` picks the actual per flavor through the platform seam —
 * google delegates to Play Billing, foss answers `VOUCHER` and sells nothing through a store. Every method is a
 * suspend function because both real implementations await a store callback.
 */
expect object PopopxBillingGateway {
  val channel: PopopxBillingChannel

  /** True when the store can be queried at all; foss is always false (its channel is redemption, not purchase). */
  fun isStoreReady(): Boolean

  /**
   * The real handshake behind [isStoreReady]: the google flavor verifies the Play package, Play
   * services availability and an actual `BillingClient.startConnection` answering OK. A package
   * that exists without a working store (Huawei ROM residue) must answer false so the paywall can
   * move to the external checkout/voucher lane instead of offering a CTA that can only fail.
   */
  suspend fun probeStoreReadiness(): Boolean

  /** The seven SKUs with the store's own prices, or empty when the store could not answer. */
  suspend fun loadCatalog(): List<PopopxBillingProduct>

  suspend fun purchase(sku: PopopxBillingSku): PopopxBillingResult

  /** Acknowledge (subscription) or consume (one-time) a settled purchase; called only after the entitlement landed. */
  suspend fun finishPurchase(purchase: PopopxBillingResult.Purchased)

  /** Purchases the store still holds (paid but not settled locally) — iOS's `unfinishedReceipts` (`BadgeManager:316-322`). */
  suspend fun unfinishedPurchases(): List<PopopxBillingResult.Purchased>

  suspend fun restorePurchases(): PopopxBillingRestoreResult
}
