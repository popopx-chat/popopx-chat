package chat.popopx.common.commerce

/**
 * The store side of settlement as [PopopxStoreEntitlements] reads it: what the store still holds, finishing a
 * settled transaction, restoring the account's purchases. The default is [PopopxBillingGateway]; tests inject a
 * scripted double so the apply-before-finish ordering and the replay rules are assertable without a store.
 */
interface PopopxStoreSource {
  suspend fun unfinishedPurchases(): List<PopopxBillingResult.Purchased>
  suspend fun finishPurchase(purchase: PopopxBillingResult.Purchased)
  suspend fun restorePurchases(): PopopxBillingRestoreResult

  companion object {
    val gateway: PopopxStoreSource = object : PopopxStoreSource {
      override suspend fun unfinishedPurchases(): List<PopopxBillingResult.Purchased> =
        PopopxBillingGateway.unfinishedPurchases()

      override suspend fun finishPurchase(purchase: PopopxBillingResult.Purchased) =
        PopopxBillingGateway.finishPurchase(purchase)

      override suspend fun restorePurchases(): PopopxBillingRestoreResult =
        PopopxBillingGateway.restorePurchases()
    }
  }
}

/**
 * Applies settled store purchases to the local entitlement tables — the settling half of the D-C gateway.
 *
 * The split from [PopopxBillingGateway] mirrors iOS's (`PopopxBadgeManager.apply(storeReceipt:)`
 * `:238-253` + `PopopxCreditsManager.apply(storeReceipt:)`): the gateway answers "did the store take the money",
 * this answers "whose badge/wallet/voucher does this receipt light", and only after that does the caller finish the
 * transaction — the iOS order (`activate` → `finish`) that guarantees a failed activation leaves the purchase
 * recoverable instead of "paid and received nothing".
 */
class PopopxStoreEntitlements(
  private val badge: PopopxBadgeManager = PopopxBadgeManager.shared,
  private val vault: PopopxP2PVoucherVault = PopopxP2PVoucherVault.shared,
  private val credits: PopopxCreditsManager = PopopxCreditsManager.shared,
  private val gate: PopopxMembershipGate = PopopxMembershipGate.shared,
  private val source: PopopxStoreSource = PopopxStoreSource.gateway,
) {

  sealed class Outcome {
    data class BadgeLit(val record: PopopxBadgeRecord) : Outcome()
    data class GiftVoucherMinted(val voucher: PopopxNodeVoucher) : Outcome()
    data class CreditsCredited(val balance: Int) : Outcome()

    /** This receipt's goods are already on the device (the second delivery of one purchase). */
    data object AlreadyApplied : Outcome()
    data class Failed(val error: PopopxBadgeCreditsError) : Outcome()
  }

  sealed class RestoreOutcome {
    data class Restored(val applied: Int) : RestoreOutcome()
    data object NothingToRestore : RestoreOutcome()
    data object StoreUnavailable : RestoreOutcome()
    data object Failed : RestoreOutcome()
  }

  /** The one receipt router (`:238-253`): subscriptions light the badge, gifts mint a voucher, credits credit. */
  fun apply(purchase: PopopxBillingResult.Purchased): Outcome {
    val sku = purchase.sku
    return try {
      when (sku.kind) {
        PopopxBillingKind.SUBSCRIPTION -> {
          val period = sku.period ?: return Outcome.Failed(PopopxBadgeCreditsError.SignalRejected)
          val record = badge.activateStoreSubscription(period, purchase.receiptDigest, purchase.receiptExpiresAtMs)
            ?: return Outcome.Failed(PopopxBadgeCreditsError.KeychainUnavailable)
          gate.refreshSubscription(true)
          Outcome.BadgeLit(record)
        }
        PopopxBillingKind.GIFT_CARD -> {
          val period = sku.period ?: return Outcome.Failed(PopopxBadgeCreditsError.SignalRejected)
          // A gift purchase's voucher is local currency for sharing: its identity is the receipt digest, so the
          // same restored purchase can never mint a second card (`transactionId` is what restore dedupes on).
          val existing = vault.vouchers().firstOrNull { it.transactionId == purchase.receiptDigest && !it.isCreditVoucher }
          if (existing != null) Outcome.AlreadyApplied
          else {
            val source = PopopxVoucherSource.Receipt(purchase.receiptDigest, purchase.receiptDigest)
            Outcome.GiftVoucherMinted(vault.mint(period, 1, source).first())
          }
        }
        PopopxBillingKind.CREDITS -> {
          val amount = sku.creditAmount ?: return Outcome.Failed(PopopxBadgeCreditsError.SignalRejected)
          val balance = credits.creditStorePurchase(amount, purchase.receiptDigest)
          Outcome.CreditsCredited(balance)
        }
      }
    } catch (e: PopopxBadgeCreditsError) {
      Outcome.Failed(e)
    }
  }

  /**
   * Launch-time recovery (`BadgeManager.recoverUnsettledPasses` `:316-322`): drains what the store still holds and
   * applies it, finishing each transaction that landed. A purchase that fails to apply stays unfinished, so the
   * next launch retries it.
   */
  suspend fun recoverUnfinished() {
    val purchases = try {
      source.unfinishedPurchases()
    } catch (e: Exception) {
      return
    }
    for (purchase in purchases) {
      val outcome = apply(purchase)
      if (outcome !is Outcome.Failed) {
        try {
          source.finishPurchase(purchase)
        } catch (e: Exception) {
          // An unfinished finish is retried by the next sweep; the entitlement is already durable.
        }
      }
    }
  }

  /** The paywall's "Restore purchases" (`PopopxStoreKitManager:512-520` outcomes). */
  suspend fun restore(): RestoreOutcome {
    val restored = try {
      source.restorePurchases()
    } catch (e: Exception) {
      return RestoreOutcome.StoreUnavailable
    }
    val purchases = when (restored) {
      is PopopxBillingRestoreResult.Purchases -> restored.purchases
      PopopxBillingRestoreResult.StoreUnavailable -> return RestoreOutcome.StoreUnavailable
    }
    var applied = 0
    for (purchase in purchases) {
      val outcome = apply(purchase)
      if (outcome is Outcome.Failed) continue
      if (outcome != Outcome.AlreadyApplied) applied += 1
      // A one-time product still listed by the store was never finished; finish it now that its goods landed.
      if (purchase.sku.isOneTime) {
        try {
          source.finishPurchase(purchase)
        } catch (e: Exception) {
        }
      }
    }
    return if (applied == 0) RestoreOutcome.NothingToRestore else RestoreOutcome.Restored(applied)
  }

  companion object {
    val shared: PopopxStoreEntitlements = PopopxStoreEntitlements()
  }
}
