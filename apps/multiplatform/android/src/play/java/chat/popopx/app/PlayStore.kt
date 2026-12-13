package com.popopxchat.popopx

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import chat.popopx.common.commerce.PopopxBillingChannel
import chat.popopx.common.commerce.PopopxBillingProduct
import chat.popopx.common.commerce.PopopxBillingRestoreResult
import chat.popopx.common.commerce.PopopxBillingResult
import chat.popopx.common.commerce.PopopxBillingSku
import chat.popopx.common.commerce.PopopxCommerceSignature
import chat.popopx.common.commerce.PopopxPlayPurchaseVerifier
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.androidAppContext
import chat.popopx.common.platform.androidPlayStoreCountry
import chat.popopx.common.platform.mainActivity
import chat.popopx.common.views.badges.*
import chat.popopx.common.views.helpers.withLongRunningApi
import com.android.billingclient.api.*
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

const val hasPlatformStore = true

// Requests the country of the Google Play account into [androidPlayStoreCountry].
// It stays null when Play is unavailable or the user is not signed in.
fun loadPlayStoreCountry() {
  val client = BillingClient.newBuilder(androidAppContext)
    .setListener { _, _ -> }
    .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
    .build()
  client.startConnection(object : BillingClientStateListener {
    override fun onBillingSetupFinished(result: BillingResult) {
      if (result.responseCode != BillingClient.BillingResponseCode.OK) {
        client.endConnection()
        return
      }
      client.getBillingConfigAsync(GetBillingConfigParams.newBuilder().build()) { configResult, config ->
        if (configResult.responseCode == BillingClient.BillingResponseCode.OK) {
          androidPlayStoreCountry.value = config?.countryCode
        }
        client.endConnection()
      }
    }

    // The connection is only used for this one request, it is not retried
    override fun onBillingServiceDisconnected() = client.endConnection()
  })
}

// One long-lived client for badges: ProductDetails obtained from it are passed back to it when the
// purchase is launched, and the purchase result arrives on its listener rather than as a return value.
// volatile: written by the purchase on a background dispatcher, read by the listener on another thread
@Volatile private var badgeBillingClient: BillingClient? = null
@Volatile private var badgeOffers: Map<BadgeStoreProductId, BadgeOffer> = emptyMap()
@Volatile private var badgePurchase: CompletableDeferred<BadgePurchaseOutcome>? = null
// two callers connecting at once would each keep a client open, and Play could deliver a purchase event to each
private val badgeBillingConnection = Mutex()

// offerToken is null for one-time products, which have no base plan to choose
private class BadgeOffer(
  val id: BadgeStoreProductId,
  val product: BadgeProduct,
  val details: ProductDetails,
  val offerToken: String?
)

suspend fun loadBadgeProducts(oneTimeIds: List<BadgeStoreProductId>, subscriptionIds: List<BadgeStoreProductId>): List<BadgeProduct> {
  val client = connectedBadgeBillingClient()
  val details = queryBadgeProducts(client, oneTimeIds, BillingClient.ProductType.INAPP) +
      queryBadgeProducts(client, subscriptionIds, BillingClient.ProductType.SUBS)
  val detailsByProductId = details.associateBy { it.productId }
  val ids = oneTimeIds + subscriptionIds
  val offers = ids.mapNotNull { id ->
    val productDetails = detailsByProductId[id.productId]
    if (productDetails == null) {
      Log.w(TAG, "loadBadgeProducts: Play returned no product ${id.productId}")
      null
    } else {
      productDetails.badgeOffer(id)
    }
  }
  if (offers.size < ids.size) {
    // a debug build's applicationIdSuffix is a common cause of Play not knowing the package
    Log.w(TAG, "loadBadgeProducts: ${offers.size} of ${ids.size} resolved - package ${androidAppContext.packageName}, country ${androidPlayStoreCountry.value ?: "none"}")
  }
  badgeOffers = offers.associateBy { it.id }
  return offers.map { it.product }
}

suspend fun purchaseBadge(id: BadgeStoreProductId, invoiceId: String): BadgePurchaseOutcome {
  val activity = mainActivity.get() ?: throw BadgeStoreError.StoreUnavailable
  val client = connectedBadgeBillingClient()
  val offer = badgeOffers[id] ?: throw BadgeStoreError.ProductUnavailable(id.productId)
  val productParams = BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(offer.details)
  offer.offerToken?.let { productParams.setOfferToken(it) }
  val params = BillingFlowParams.newBuilder()
    .setProductDetailsParamsList(listOf(productParams.build()))
    .setObfuscatedAccountId(invoiceId)
    .build()
  val purchase = CompletableDeferred<BadgePurchaseOutcome>()
  badgePurchase = purchase
  try {
    val launched = withContext(Dispatchers.Main) { client.launchBillingFlow(activity, params) }
    if (launched.responseCode != BillingClient.BillingResponseCode.OK) {
      throw badgePurchaseError(launched)
    }
    return purchase.await()
  } finally {
    badgePurchase = null
  }
}

// purchases Play still holds: one-time products bought and not consumed, subscriptions in a paid period,
// and either awaiting a slow payment
suspend fun unfinishedBadgePurchases(): List<BadgePurchaseOutcome> {
  val client = connectedBadgeBillingClient()
  val oneTime = queryBadgePurchases(client, BillingClient.ProductType.INAPP)
  // a Play that cannot sell subscriptions holds none; any other failure must not read as no purchases
  val subscriptions =
    if (client.isFeatureSupported(BillingClient.FeatureType.SUBSCRIPTIONS).responseCode == BillingClient.BillingResponseCode.FEATURE_NOT_SUPPORTED) emptyList()
    else queryBadgePurchases(client, BillingClient.ProductType.SUBS)
  return (oneTime + subscriptions).mapNotNull(::badgePurchaseOutcome)
}

private suspend fun queryBadgePurchases(client: BillingClient, productType: String): List<Purchase> {
  val params = QueryPurchasesParams.newBuilder().setProductType(productType).build()
  val queried = CompletableDeferred<List<Purchase>>()
  client.queryPurchasesAsync(params) { result, purchases ->
    if (result.responseCode == BillingClient.BillingResponseCode.OK) {
      queried.complete(purchases)
    } else {
      queried.completeExceptionally(BadgeStoreError.BillingError(result.responseCode, result.debugMessage))
    }
  }
  return queried.await()
}

private val badgePurchasesUpdatedListener = PurchasesUpdatedListener { result, purchases ->
  val pending = badgePurchase
  if (pending == null) {
    // settled outside a purchase call, such as a slow payment completing
    if (result.responseCode == BillingClient.BillingResponseCode.OK && purchases != null) {
      withLongRunningApi { purchases.mapNotNull(::badgePurchaseOutcome).forEach { BadgeStore.reconcileListed(it) } }
    }
    return@PurchasesUpdatedListener
  }
  when {
    result.responseCode == BillingClient.BillingResponseCode.OK && purchases != null -> {
      val outcomes = purchases.mapNotNull(::badgePurchaseOutcome)
      pending.complete(outcomes.firstOrNull() ?: BadgePurchaseOutcome.Cancelled)
      withLongRunningApi { outcomes.drop(1).forEach { BadgeStore.reconcileListed(it) } }
    }
    result.responseCode == BillingClient.BillingResponseCode.USER_CANCELED ->
      pending.complete(BadgePurchaseOutcome.Cancelled)
    else ->
      pending.completeExceptionally(badgePurchaseError(result))
  }
}

private fun badgePurchaseError(result: BillingResult): BadgeStoreError = when (result.responseCode) {
  BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> BadgeStoreError.AlreadyOwned
  BillingClient.BillingResponseCode.NETWORK_ERROR,
  BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
  BillingClient.BillingResponseCode.SERVICE_DISCONNECTED -> BadgeStoreError.StoreUnreachable
  BillingClient.BillingResponseCode.ITEM_UNAVAILABLE -> BadgeStoreError.NotOnSale
  else -> BadgeStoreError.BillingError(result.responseCode, result.debugMessage)
}

private fun badgePurchaseOutcome(purchase: Purchase): BadgePurchaseOutcome? = when (purchase.purchaseState) {
  Purchase.PurchaseState.PENDING -> BadgePurchaseOutcome.Pending(purchase.accountIdentifiers?.obfuscatedAccountId)
  Purchase.PurchaseState.PURCHASED -> BadgePurchaseOutcome.Purchased(
    BadgeStoreReceipt(
      token = purchase.purchaseToken,
      productId = purchase.products.firstOrNull() ?: "",
      invoiceId = purchase.accountIdentifiers?.obfuscatedAccountId,
      acknowledged = purchase.isAcknowledged,
      // Play answers false for a one-time product
      autoRenewing = if (purchase.products.firstOrNull() in badgeOneTimeProductIds) null else purchase.isAutoRenewing
    )
  )
  else -> null
}

private suspend fun connectedBadgeBillingClient(): BillingClient = badgeBillingConnection.withLock {
  badgeBillingClient?.let { replaced ->
    if (replaced.isReady) return@withLock replaced
    // ended, it no longer hears the result of a purchase launched on it, which the next sweep finds unfinished
    badgePurchase?.completeExceptionally(BadgeStoreError.BillingError(BillingClient.BillingResponseCode.SERVICE_DISCONNECTED, "billing client replaced"))
    replaced.endConnection()
    badgeBillingClient = null
  }
  val client = BillingClient.newBuilder(androidAppContext)
    .setListener(badgePurchasesUpdatedListener)
    .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
    .build()
  val connected = CompletableDeferred<BillingResult>()
  client.startConnection(object : BillingClientStateListener {
    override fun onBillingSetupFinished(result: BillingResult) {
      connected.complete(result)
    }

    override fun onBillingServiceDisconnected() {
      connected.complete(
        BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.SERVICE_DISCONNECTED).build()
      )
    }
  })
  val result = connected.await()
  if (result.responseCode != BillingClient.BillingResponseCode.OK) {
    client.endConnection()
    throw BadgeStoreError.BillingError(result.responseCode, result.debugMessage)
  }
  badgeBillingClient = client
  client
}

private suspend fun queryBadgeProducts(client: BillingClient, ids: List<BadgeStoreProductId>, productType: String): List<ProductDetails> {
  // durations of one subscription share a product id, so the same product is queried once
  val requested = ids.map { it.productId }.distinct()
  val params = QueryProductDetailsParams.newBuilder()
    .setProductList(
      requested.map {
        QueryProductDetailsParams.Product.newBuilder().setProductId(it).setProductType(productType).build()
      }
    )
    .build()
  val queried = CompletableDeferred<List<ProductDetails>>()
  client.queryProductDetailsAsync(params) { result, productDetailsResult ->
    if (result.responseCode == BillingClient.BillingResponseCode.OK) {
      queried.complete(productDetailsResult.productDetailsList)
    } else {
      Log.w(TAG, "queryBadgeProducts: $productType requested $requested, failed ${result.responseCode} ${result.debugMessage}")
      queried.complete(emptyList())
    }
  }
  return queried.await()
}

private fun ProductDetails.badgeOffer(id: BadgeStoreProductId): BadgeOffer? {
  if (id.basePlanId == null) {
    val purchase = oneTimePurchaseOfferDetails
    if (purchase == null) {
      Log.w(TAG, "badgeOffer: ${id.productId} has no one-time purchase price, type is $productType")
      return null
    }
    val product = BadgeProduct(id, purchase.formattedPrice, purchase.priceAmountMicros, purchase.priceCurrencyCode)
    return BadgeOffer(id, product, this, offerToken = null)
  }
  // the base plan's own offer: a promotional offer on the same base plan has an offerId and other pricing phases
  val offer = subscriptionOfferDetails?.firstOrNull { it.basePlanId == id.basePlanId && it.offerId == null }
  if (offer == null) {
    Log.w(TAG, "badgeOffer: ${id.productId} has no base plan ${id.basePlanId}, Play has ${subscriptionOfferDetails?.map { it.basePlanId }}")
    return null
  }
  val phase = offer.pricingPhases.pricingPhaseList.firstOrNull {
    it.recurrenceMode == ProductDetails.RecurrenceMode.INFINITE_RECURRING
  }
  if (phase == null) {
    Log.w(TAG, "badgeOffer: ${id.productId} base plan ${id.basePlanId} has no recurring price")
    return null
  }
  val product = BadgeProduct(id, phase.formattedPrice, phase.priceAmountMicros, phase.priceCurrencyCode)
  return BadgeOffer(id, product, this, offer.offerToken)
}

// acknowledged without consuming, so Play stops its 3-day refund clock and still lists the purchase until it is finished
suspend fun acknowledgeBadgePurchase(receipt: BadgeStoreReceipt) {
  if (!receipt.acknowledged) acknowledge(connectedBadgeBillingClient(), receipt.token)
}

// consumed if one-time so it can be bought again; a subscription is acknowledged by the service when it credits it,
// and Play lists it until it ends. Decided by product id, as after a restart there is no ProductDetails for the purchase
suspend fun finishBadgePurchase(receipt: BadgeStoreReceipt) {
  val client = connectedBadgeBillingClient()
  if (receipt.productId in badgeOneTimeProductIds) {
    val done = CompletableDeferred<BillingResult>()
    val params = ConsumeParams.newBuilder().setPurchaseToken(receipt.token).build()
    client.consumeAsync(params) { result, _ -> done.complete(result) }
    checkBillingResult(done.await())
  }
}

fun manageBadgeSubscription(productId: String) {
  val page = Uri.parse("https://play.google.com/store/account/subscriptions?sku=$productId&package=${androidAppContext.packageName}")
  try {
    androidAppContext.startActivity(Intent(Intent.ACTION_VIEW, page).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
  } catch (e: ActivityNotFoundException) {
    Log.e(TAG, "manageBadgeSubscription: ${e.message}")
  }
}

private suspend fun acknowledge(client: BillingClient, token: String) {
  val done = CompletableDeferred<BillingResult>()
  val params = AcknowledgePurchaseParams.newBuilder().setPurchaseToken(token).build()
  client.acknowledgePurchase(params) { done.complete(it) }
  checkBillingResult(done.await())
}

private fun checkBillingResult(result: BillingResult) {
  if (result.responseCode != BillingClient.BillingResponseCode.OK) {
    throw BadgeStoreError.BillingError(result.responseCode, result.debugMessage)
  }
}


// MARK: - The POPOPX seven-SKU lane (D-C)
//
// A BillingClient of its own, never the badge lane's: each listener settles the one pending deferred it owns, and
// two flows sharing a client would let a Play event settle the wrong caller's purchase. Offers are cached from the
// catalog query, because launchBillingFlow needs the very ProductDetails that was queried.

fun popopxBillingChannel(): PopopxBillingChannel = PopopxBillingChannel.GOOGLE_PLAY

// Play is present only if the Play Store package can actually be seen — Android 11+ hides it without the
// `<queries><package name="com.android.vending">` declaration carried in the play flavor manifest.
// Package presence alone is NOT availability: Chinese ROMs keep a com.android.vending package that cannot
// serve BillingClient at all (BILLING_UNAVAILABLE), which used to leave "Light up" on the paywall and a
// dead "store unavailable" toast. So the first paint answers from the package, the async probe tightens it
// to package + Play services + a real startConnection, and any unavailable verdict keeps it demoted.
@Volatile private var popopxBillingVerified: Boolean? = null

private fun popopxVendingPackagePresent(): Boolean = try {
  androidAppContext.packageManager.getPackageInfo("com.android.vending", 0)
  true
} catch (e: android.content.pm.PackageManager.NameNotFoundException) {
  false
}

fun popopxBillingReady(): Boolean = popopxBillingVerified ?: popopxVendingPackagePresent()

// The three locks of the handshake, each able to fail the whole probe: the manifest-visible Play package,
// Google Play services availability, and BillingClient.startConnection answering OK. Sticky within the
// process — a demoted session stays on the external lane instead of re-offering a CTA that can only fail.
suspend fun popopxProbeBillingReadiness(): Boolean {
  popopxBillingVerified?.let { return it }
  val packagePresent = popopxVendingPackagePresent()
  val gmsAvailable = packagePresent && googlePlayServicesAvailable()
  // Bounded: a ROM whose billing service never calls back must not leave the paywall waiting on a
  // provisional store lane — silence after three seconds reads as unavailable, like any other failure.
  val connectionOk = gmsAvailable && try {
    withTimeoutOrNull(3_000) { connectedPopopxBillingClient() } != null
  } catch (e: Exception) {
    false
  }
  Log.i(TAG, "popopxBillingProbe: package=$packagePresent gms=$gmsAvailable connection=$connectionOk")
  popopxBillingVerified = connectionOk
  return connectionOk
}

private fun googlePlayServicesAvailable(): Boolean = try {
  GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(androidAppContext) == ConnectionResult.SUCCESS
} catch (t: Throwable) {
  // A ROM without the GMS classes answers with a linkage error rather than a status code.
  false
}

private fun popopxDemoteIfUnavailable(result: PopopxBillingResult) {
  if (result == PopopxBillingResult.StoreUnavailable) popopxBillingVerified = false
}

@Volatile private var popopxBillingClient: BillingClient? = null
@Volatile private var popopxOffers: Map<PopopxBillingSku, PopopxOffer> = emptyMap()
@Volatile private var popopxPurchase: CompletableDeferred<PopopxBillingResult>? = null
private val popopxBillingConnection = Mutex()
// receipt digest -> purchase token, so finish() never has to print the token back out through a common type
private val popopxPurchaseTokens = java.util.concurrent.ConcurrentHashMap<String, String>()

private class PopopxOffer(
  val sku: PopopxBillingSku,
  val priceText: String,
  val details: ProductDetails,
  val offerToken: String?,
  val priceAmountMicros: Long? = null,
  val currencyCode: String? = null,
)

suspend fun loadPopopxBillingCatalog(): List<PopopxBillingProduct> = try {
  val client = connectedPopopxBillingClient()
  val details = queryPopopxBillingProducts(client, PopopxBillingSku.oneTime, BillingClient.ProductType.INAPP) +
    queryPopopxBillingProducts(client, PopopxBillingSku.subscriptions, BillingClient.ProductType.SUBS)
  val byProductId = details.associateBy { it.productId }
  popopxOffers = PopopxBillingSku.entries.mapNotNull { sku -> byProductId[sku.productId]?.popopxOffer(sku) }.associateBy { it.sku }
  if (popopxOffers.size < PopopxBillingSku.entries.size) {
    Log.w(TAG, "loadPopopxBillingCatalog: ${popopxOffers.size} of ${PopopxBillingSku.entries.size} resolved - package ${androidAppContext.packageName}")
  }
  popopxOffers.values.map { PopopxBillingProduct(it.sku, it.priceText, it.priceAmountMicros, it.currencyCode) }
} catch (e: Exception) {
  Log.w(TAG, "loadPopopxBillingCatalog: ${e.message}")
  emptyList()
}

suspend fun purchasePopopxBillingSku(sku: PopopxBillingSku): PopopxBillingResult {
  val activity = mainActivity.get() ?: return PopopxBillingResult.StoreUnavailable.also(::popopxDemoteIfUnavailable)
  val client = try {
    connectedPopopxBillingClient()
  } catch (e: Exception) {
    return PopopxBillingResult.StoreUnavailable.also(::popopxDemoteIfUnavailable)
  }
  val offer = popopxOffers[sku] ?: run {
    loadPopopxBillingCatalog()
    popopxOffers[sku]
  } ?: return PopopxBillingResult.StoreUnavailable.also(::popopxDemoteIfUnavailable)
  val productParams = BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(offer.details)
  offer.offerToken?.let { productParams.setOfferToken(it) }
  val params = BillingFlowParams.newBuilder()
    .setProductDetailsParamsList(listOf(productParams.build()))
    .build()
  val purchase = CompletableDeferred<PopopxBillingResult>()
  popopxPurchase = purchase
  try {
    val launched = withContext(Dispatchers.Main) { client.launchBillingFlow(activity, params) }
    if (launched.responseCode != BillingClient.BillingResponseCode.OK) {
      return popopxBillingError(launched).also(::popopxDemoteIfUnavailable)
    }
    return purchase.await().also(::popopxDemoteIfUnavailable)
  } finally {
    popopxPurchase = null
  }
}

suspend fun finishPopopxBillingPurchase(purchase: PopopxBillingResult.Purchased) {
  val client = try {
    connectedPopopxBillingClient()
  } catch (e: Exception) {
    return
  }
  val token = popopxPurchaseTokens[purchase.receiptDigest] ?: run {
    val held = try {
      queryPopopxBillingPurchases(client, BillingClient.ProductType.INAPP) +
        queryPopopxBillingPurchases(client, BillingClient.ProductType.SUBS)
    } catch (e: Exception) {
      emptyList()
    }
    (held.firstOrNull { PopopxCommerceSignature.shortDigest(it.purchaseToken) == purchase.receiptDigest }
      ?: return).purchaseToken
  }
  if (purchase.sku.isSubscription) {
    val held = try {
      queryPopopxBillingPurchases(client, BillingClient.ProductType.SUBS)
    } catch (e: Exception) {
      emptyList()
    }
    val row = held.firstOrNull { it.purchaseToken == token }
    if (row != null && !row.isAcknowledged) acknowledge(client, token)
  } else {
    val done = CompletableDeferred<BillingResult>()
    val params = ConsumeParams.newBuilder().setPurchaseToken(token).build()
    client.consumeAsync(params) { result, _ -> done.complete(result) }
    checkBillingResult(done.await())
  }
  popopxPurchaseTokens.remove(purchase.receiptDigest)
}

suspend fun unfinishedPopopxBillingPurchases(): List<PopopxBillingResult.Purchased> {
  val client = try {
    connectedPopopxBillingClient()
  } catch (e: Exception) {
    return emptyList()
  }
  val held = try {
    queryPopopxBillingPurchases(client, BillingClient.ProductType.INAPP) +
      queryPopopxBillingPurchases(client, BillingClient.ProductType.SUBS)
  } catch (e: Exception) {
    return emptyList()
  }
  return held.mapNotNull { popopxPurchaseResult(it) }
}

suspend fun restorePopopxBillingPurchases(): PopopxBillingRestoreResult {
  val client = try {
    connectedPopopxBillingClient()
  } catch (e: Exception) {
    popopxBillingVerified = false
    return PopopxBillingRestoreResult.StoreUnavailable
  }
  val inApp = try {
    queryPopopxBillingPurchases(client, BillingClient.ProductType.INAPP)
  } catch (e: Exception) {
    popopxBillingVerified = false
    return PopopxBillingRestoreResult.StoreUnavailable
  }
  // A Play that cannot sell subscriptions holds none; any other failure must not read as "nothing to restore".
  val subs =
    if (client.isFeatureSupported(BillingClient.FeatureType.SUBSCRIPTIONS).responseCode == BillingClient.BillingResponseCode.FEATURE_NOT_SUPPORTED) emptyList()
    else try {
      queryPopopxBillingPurchases(client, BillingClient.ProductType.SUBS)
    } catch (e: Exception) {
      popopxBillingVerified = false
      return PopopxBillingRestoreResult.StoreUnavailable
    }
  return PopopxBillingRestoreResult.Purchases((inApp + subs).mapNotNull { popopxPurchaseResult(it) })
}

private val popopxPurchasesUpdatedListener = PurchasesUpdatedListener { result, purchases ->
  val pending = popopxPurchase ?: return@PurchasesUpdatedListener
  when {
    result.responseCode == BillingClient.BillingResponseCode.OK && purchases != null ->
      pending.complete(purchases.firstNotNullOfOrNull { popopxPurchaseResult(it) } ?: PopopxBillingResult.Cancelled)
    result.responseCode == BillingClient.BillingResponseCode.USER_CANCELED ->
      pending.complete(PopopxBillingResult.Cancelled)
    else ->
      pending.complete(popopxBillingError(result))
  }
}

private fun popopxPurchaseResult(purchase: Purchase): PopopxBillingResult.Purchased? {
  if (purchase.purchaseState != Purchase.PurchaseState.PURCHASED) return null
  val sku = purchase.products.firstOrNull()?.let { PopopxBillingSku.fromProductId(it) } ?: return null
  // The local trust boundary: PURCHASED + a whitelisted SKU + a signature Google's license key verifies
  // over this receipt's exact bytes. Refused here, before the token is cached or a digest exists, so a
  // forged or tampered receipt can never be credited, acknowledged or consumed.
  if (!popopxPurchaseIsGenuine(purchase)) return null
  val digest = PopopxCommerceSignature.shortDigest(purchase.purchaseToken)
  popopxPurchaseTokens[digest] = purchase.purchaseToken
  return PopopxBillingResult.Purchased(
    sku, digest,
    receiptExpiresAtMs = null,
    autoRenewing = if (sku.isSubscription) purchase.isAutoRenewing else null,
  )
}

// An empty key is the unconfigured build and refuses everything: the license key is injected per build
// (`-Ppopopx.playLicensePublicKey`), and a build that cannot check receipts must not trust them.
private fun popopxPurchaseIsGenuine(purchase: Purchase): Boolean {
  val licenseKey = BuildConfig.PLAY_LICENSE_PUBLIC_KEY
  if (licenseKey.isEmpty()) {
    Log.w(TAG, "popopxPurchase: PLAY_LICENSE_PUBLIC_KEY is empty, refusing store purchases")
    return false
  }
  val genuine = PopopxPlayPurchaseVerifier.verify(licenseKey, purchase.originalJson, purchase.signature)
  if (!genuine) Log.w(TAG, "popopxPurchase: receipt signature did not verify for ${purchase.products}")
  return genuine
}

private fun popopxBillingError(result: BillingResult): PopopxBillingResult = when (result.responseCode) {
  BillingClient.BillingResponseCode.NETWORK_ERROR,
  BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
  BillingClient.BillingResponseCode.SERVICE_DISCONNECTED,
  BillingClient.BillingResponseCode.BILLING_UNAVAILABLE -> PopopxBillingResult.StoreUnavailable
  else -> PopopxBillingResult.Failed(result.debugMessage)
}

private suspend fun connectedPopopxBillingClient(): BillingClient = popopxBillingConnection.withLock {
  popopxBillingClient?.let { existing ->
    if (existing.isReady) return@withLock existing
    popopxPurchase?.complete(PopopxBillingResult.StoreUnavailable)
    existing.endConnection()
    popopxBillingClient = null
  }
  val client = BillingClient.newBuilder(androidAppContext)
    .setListener(popopxPurchasesUpdatedListener)
    .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
    .build()
  val connected = CompletableDeferred<BillingResult>()
  client.startConnection(object : BillingClientStateListener {
    override fun onBillingSetupFinished(result: BillingResult) {
      connected.complete(result)
    }

    override fun onBillingServiceDisconnected() {
      connected.complete(
        BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.SERVICE_DISCONNECTED).build()
      )
    }
  })
  val result = connected.await()
  if (result.responseCode != BillingClient.BillingResponseCode.OK) {
    client.endConnection()
    throw BadgeStoreError.BillingError(result.responseCode, result.debugMessage)
  }
  popopxBillingClient = client
  client
}

private suspend fun queryPopopxBillingProducts(client: BillingClient, skus: List<PopopxBillingSku>, productType: String): List<ProductDetails> {
  if (skus.isEmpty()) return emptyList()
  val params = QueryProductDetailsParams.newBuilder()
    .setProductList(
      skus.map {
        QueryProductDetailsParams.Product.newBuilder().setProductId(it.productId).setProductType(productType).build()
      }
    )
    .build()
  val queried = CompletableDeferred<List<ProductDetails>>()
  client.queryProductDetailsAsync(params) { result, productDetailsResult ->
    if (result.responseCode == BillingClient.BillingResponseCode.OK) {
      queried.complete(productDetailsResult.productDetailsList)
    } else {
      Log.w(TAG, "queryPopopxBillingProducts: $productType failed ${result.responseCode} ${result.debugMessage}")
      queried.complete(emptyList())
    }
  }
  return queried.await()
}

private suspend fun queryPopopxBillingPurchases(client: BillingClient, productType: String): List<Purchase> {
  val params = QueryPurchasesParams.newBuilder().setProductType(productType).build()
  val queried = CompletableDeferred<List<Purchase>>()
  client.queryPurchasesAsync(params) { result, purchases ->
    if (result.responseCode == BillingClient.BillingResponseCode.OK) {
      queried.complete(purchases)
    } else {
      queried.completeExceptionally(BadgeStoreError.BillingError(result.responseCode, result.debugMessage))
    }
  }
  return queried.await()
}

private fun ProductDetails.popopxOffer(sku: PopopxBillingSku): PopopxOffer? {
  if (sku.basePlanId == null) {
    val purchase = oneTimePurchaseOfferDetails ?: return null
    return PopopxOffer(sku, purchase.formattedPrice, this, offerToken = null,
      priceAmountMicros = purchase.priceAmountMicros, currencyCode = purchase.priceCurrencyCode)
  }
  val offer = subscriptionOfferDetails?.firstOrNull { it.basePlanId == sku.basePlanId && it.offerId == null } ?: return null
  val phase = offer.pricingPhases.pricingPhaseList.firstOrNull {
    it.recurrenceMode == ProductDetails.RecurrenceMode.INFINITE_RECURRING
  } ?: return null
  return PopopxOffer(sku, phase.formattedPrice, this, offer.offerToken,
    priceAmountMicros = phase.priceAmountMicros, currencyCode = phase.priceCurrencyCode)
}
