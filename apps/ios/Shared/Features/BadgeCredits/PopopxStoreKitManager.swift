//  PopopxStoreKitManager.swift
//
//  StoreKit 2 engine: loading the 7 SKUs, purchase, background renewal listening, entitlement reconciliation and restoring purchases.
//
//  The division of labour with `Shared/Views/Badges/BadgeStore.swift` (the upstream supporter badges) must be spelled out,
//  because both use StoreKit inside the same app yet mean the opposite:
//  BadgeStore hands the receipt to core for accounting (`apiCreateBadgeInvoice` + `apiPurchaseBadge`),
//  that is the path **with server-side bookkeeping**. This file hands nothing over — POPOPX has no account and no business server,
//  the receipt is only verified on-device and then minted into local credentials (voucher / compute credits / badge); `Transaction` is finished only after the local ledger write succeeds.
//  The two must never be mixed: this file never contains an `api*` call, and it recognises none of BadgeStore's product ids.
//  An unfamiliar product id goes through `finish()` rather than an error — it is somebody else's receipt, and keeping it only makes it be redelivered over and over.
//
//  The shape of the StoreKit API is copied from the pattern already in use in this repository (BadgeStore.swift:302/374/399/426/444/550),
//  not written from memory: what `Transaction.updates` yields item by item is a `VerificationResult<Transaction>`,
//  an unverified payload is still readable but never trustworthy, and this one criterion has to be exactly the same in both places.

import Foundation
import os
import StoreKit
// `groupDefaults` is a top-level declaration of `POPOPXChat` (`AppGroup.swift:72`): the membership gate
// persists its "has ever been entitled" memory in the app-group suite, like every other small record.
import POPOPXChat
#if canImport(UIKit)
import UIKit
#endif

// // MARK: - Value types

/// The shape, inside this module, of one **verified** transaction.
///
/// `jwsRepresentation` exists only here and only in memory: what lands in the Keychain is always its digest
/// (`PopopxNodeVoucher.jwsDigest`). That JWS string carries Apple-ID linkage information;
/// keeping the whole of it on the device only moves the risk into our own backup, and it adds no value at all for local double-spend prevention.
struct PopopxStoreReceipt: Hashable, Sendable {
    let transactionId: UInt64
    let originalTransactionId: UInt64
    let productId: String
    let jwsRepresentation: String
    let purchasedAtMs: Int64
    /// Subscriptions get their expiry from Apple; consumables are nil (this module computes the validity window itself).
    let expiresAtMs: Int64?
    /// Apple refund / revocation. When true, this module treats that receipt as worthless.
    let isRevoked: Bool

    var sku: PopopxNodeBadgeSku? { PopopxNodeBadgeSku.sku(for: productId) }

    var digest: String { PopopxCommerceSignature.shortDigest(jwsRepresentation) }

}

/// The result of one `purchase` call. `.pending` is Ask to Buy or a family-purchase approval still waiting,
/// it is **not a failure**: the receipt will come again through `Transaction.updates`, so nothing is booked and nothing is finished here.
enum PopopxStorePurchaseOutcome: Hashable, Sendable {
    case purchased(PopopxStoreReceipt)
    case pending
    case cancelled
}

/// The real renewal state, taken from `Product.SubscriptionInfo.Status`.
/// Whether the badge is lit is Apple's call: the local record only carries "expiry time", the renewal switch belongs to Apple.
struct PopopxSubscriptionSnapshot: Hashable, Sendable {
    var period: PopopxNodeBadgePeriod
    var isSubscribed: Bool
    var willAutoRenew: Bool
    var expiresAtMs: Int64?
    var state: PopopxSubscriptionRenewalState
}

enum PopopxSubscriptionRenewalState: Hashable, Sendable {
    case renewing
    case cancelled
    case billingRetry
    case ended
    case unknown
}

// // MARK: - Engine

/// The single entry point for StoreKit 2.
///
/// the delivery callback (`attachDelivery`) rather than letting this class call Badge/Credits directly:
/// all three live on `@MainActor`, holding each other forms an initialisation cycle,
/// and "who gets created first" would decide whether the badge lights up depending on one cold-start ordering change — that is the hardest kind of bug to reproduce.
@MainActor
@Observable
final class PopopxStoreKitManager {
    static let shared = PopopxStoreKitManager()

    /// product id → `Product`. An empty table does not mean "no in-app purchases", it may be a failed fetch,
    /// so callers must also read `productsLoadFailed` before deciding what the UI shows.
    private(set) var products: [String: Product] = [:]
    private(set) var isLoadingProducts = false
    private(set) var productsLoadFailed = false
    private(set) var lastLoadAt: Date?
    /// Product ids that were requested but Apple never returned (only meaningful when the most recent fetch **succeeded**).
    ///
    /// This difference set is what turns the "temporarily unavailable" toast into diagnosable information: an empty batch = the store is unreachable /
    /// the configuration file is not attached; only `com.popopx.credits.100` missing = that identifier does not exist at all
    /// in App Store Connect (or in the `.storekit` file). The two diseases read as the same sentence in the UI,
    /// only here can they be told apart, so it has to be recorded and said out loud in the log.
    private(set) var missingProductIDs: [String] = []
    /// The error thrown by the most recent fetch (`String(describing:)`). Logs and console only, never the user interface:
    /// Apple's error descriptions are English technical sentences, and throwing one straight at a user is another kind of undignified.
    private(set) var lastLoadError: String?
    /// Log. A product id is not a secret (it is right there in the App Store receipt); without it this investigation can only guess.
    /// `let` rather than `var`: `@Observable` only tracks mutable stored properties, so this line never enters view dependencies.
    private let log = Logger(subsystem: "com.popopxchat.popopx", category: "storekit")

    /// Ids of transactions already handled. `Transaction.updates` and one foreground purchase can report the same transaction twice,
    /// and booking twice = compute credits given away for free, so the dedup key must be the transaction id, not the product id.
    private var settledTransactionIds: Set<UInt64> = []
    private var deliveries: [UUID: @MainActor (PopopxStoreReceipt) async -> Void] = [:]
    private var updatesTask: Task<Void, Never>?

    private init() {}

    // MARK: Loading

    /// Fetch all 7 SKUs dynamically (two auto-renewable subscriptions and five consumables in one `Product.products(for:)` call;
    /// when something really breaks, "which ids were missing" is in `missingProductIDs`).
    /// Price always follows `displayPrice` (the local currency is Apple's decision),
    /// and `PopopxNodeBadgeSku.fallbackPriceText` only stands in when the fetch fails.
    func loadProducts(force: Bool = false) async {
        if !force, !products.isEmpty, let lastLoadAt, Date().timeIntervalSince(lastLoadAt) < 600 { return }
        isLoadingProducts = true
        defer { isLoadingProducts = false }
        do {
            let fetched = try await Product.products(for: PopopxNodeBadgeSku.productIds)
            var table: [String: Product] = [:]
            for product in fetched where PopopxNodeBadgeSku.sku(for: product.id) != nil {
                table[product.id] = product
            }
            products = table
            // The difference set is computed in request order, so the order read out of the log matches the enum and the `.storekit` file, which makes word-by-word comparison easy.
            missingProductIDs = PopopxNodeBadgeSku.productIds.filter { table[$0] == nil }
            lastLoadError = nil
            productsLoadFailed = table.isEmpty
            lastLoadAt = Date()
            if missingProductIDs.isEmpty {
                log.notice("storekit: all \(PopopxNodeBadgeSku.productIds.count, privacy: .public) SKUs loaded")
            } else {
                let missing = self.missingProductIDs.joined(separator: " ")
                self.log.notice("storekit: loaded \(table.count, privacy: .public)/\(PopopxNodeBadgeSku.productIds.count, privacy: .public) SKUs; missing: \(missing, privacy: .public)")
            }
        } catch {
            // When products cannot be fetched the old table is kept: one network fluke should not wipe every already-displayed price back to the fallback copy.
            productsLoadFailed = products.isEmpty
            // A throw has no "which ones were missing" fact (Apple returned not one word), so the difference set is cleared and the error is kept,
            // so that the `purchase` side can answer "whole batch failed" and "only this one is missing" as two different replies.
            missingProductIDs = []
            lastLoadError = String(describing: error)
            log.error("storekit: load products failed: \(String(describing: error), privacy: .public)")
        }
    }

    var isStoreReady: Bool { !products.isEmpty }

    func product(for sku: PopopxNodeBadgeSku) -> Product? { products[sku.productId] }

    /// Price text with a period, e.g. `"$49.99 / year"`.
    /// The suffix comes from `PopopxCommerceCopy` (the all-languages batch), because a word like "yearly" must be in the target language in review screenshots.
    func priceText(for sku: PopopxNodeBadgeSku, periodSuffix: Bool = true) -> String {
        guard let product = product(for: sku) else {
            return periodSuffix ? compact(sku.fallbackPriceText, suffix: suffix(for: sku)) : sku.fallbackPriceText
        }
        let head = product.displayPrice
        return periodSuffix ? compact(head, suffix: suffix(for: sku)) : head
    }

    private func suffix(for sku: PopopxNodeBadgeSku) -> String? {
        switch sku.kind {
        case .subscription(.annual): PopopxCommerceCopy.pricePerYear
        case .subscription(.monthly): PopopxCommerceCopy.pricePerMonth
        // Passes get no period suffix: they are not "monthly/yearly", that statement is made by the non-renewing declaration on the tier.
        case .oneTimePass, .giftCard, .credits, .creditGiftCard: nil
        }
    }

    private func compact(_ price: String, suffix: String?) -> String {
        guard let suffix else { return price }
        return "\(price) \(suffix)"
    }

    // MARK: Purchase

    /// Purchase. On success returns a **verified** receipt; this function is only responsible for the StoreKit part,
    /// and `finish` is only reached after the caller has completed the booking (writing the badge / minting the voucher / adding compute credits) in the same transaction.
    func purchase(_ sku: PopopxNodeBadgeSku) async -> Result<PopopxStorePurchaseOutcome, PopopxBadgeCreditsError> {
        if product(for: sku) == nil { await loadProducts(force: true) }
        guard let reloaded = product(for: sku) else {
            // Three diseases need three sentences, otherwise the line "this item is temporarily unavailable (com.popopx.credits.100)"
            // can never be traced down on a real device: whole batch not fetched / fetch threw / only this one is missing.
            // `lastLoadError != nil` takes precedence over `productsLoadFailed`: if the forced refetch threw,
            // what is left in the table may be last time's stale goods, and then "the product does not exist" would be a lie.
            let loadBroke = productsLoadFailed || lastLoadError != nil
            let missing = self.missingProductIDs.joined(separator: " ")
            log.error("storekit: purchase refused for \(sku.productId, privacy: .public); loadBroke=\(loadBroke, privacy: .public) lastLoadError=\(self.lastLoadError ?? "none", privacy: .public) missing=[\(missing, privacy: .public)]")
            return .failure(loadBroke ? .storeUnavailable : .productNotFound(sku.productId))
        }
        return await purchaseResolved(reloaded)
    }

    private func purchaseResolved(_ product: Product) async -> Result<PopopxStorePurchaseOutcome, PopopxBadgeCreditsError> {
        do {
            // No `appAccountToken`: in this architecture it has no server-side invoice to backfill,
            // and carrying an unclaimed UUID only adds a field to Apple's receipt that nobody can explain.
            switch try await product.purchase() {
            case let .success(verification):
                guard let receipt = Self.receipt(of: verification) else {
                    // A receipt that fails verification is neither booked nor finished: it is left for StoreKit to redeliver,
                    // silently finishing it is the same as quietly swallowing a real payment.
                    return .failure(.verificationFailed)
                }
                settledTransactionIds.insert(receipt.transactionId)
                return .success(.purchased(receipt))
            case .pending:
                return .success(.pending)
            case .userCancelled:
                return .success(.cancelled)
            @unknown default:
                return .failure(.purchaseFailed("unknown"))
            }
        } catch {
            return .failure(.purchaseFailed(error.localizedDescription))
        }
    }

    /// Booking: mark the transaction as finished. **Called only after the local write succeeded**,
    /// this is the only dividing line between "a consumable is not redeemed twice" and "money paid, nothing happened".
    func finish(_ receipt: PopopxStoreReceipt) async {
        for await transaction in Transaction.currentEntitlements {
            guard case let .verified(live) = transaction, live.id == receipt.transactionId else { continue }
            await live.finish()
            return
        }
        // Renewals and Ask-to-Buy settlements may no longer be in currentEntitlements (e.g. just revoked),
        // so finish once from unfinished instead, to keep the same transaction from being redelivered by updates over and over.
        for await transaction in Transaction.unfinished {
            guard case let .verified(live) = transaction, live.id == receipt.transactionId else { continue }
            await live.finish()
            return
        }
    }

    // MARK: Delivering subscriptions

    /// Register the booking callback and return a token; releasing the token does not unregister — `detachDelivery` must be called explicitly.
    @discardableResult
    func attachDelivery(_ handler: @escaping @MainActor (PopopxStoreReceipt) async -> Void) -> UUID {
        let token = UUID()
        deliveries[token] = handler
        return token
    }

    func detachDelivery(_ token: UUID) { deliveries.removeValue(forKey: token) }

    // MARK: Background renewal listener

    /// A resident listener. `Task.detached` rather than `Task { }`: this stream's lifetime belongs to the process,
    /// not to the view refresh that created it — attached to a view, one pop would lose the renewal notification.
    func startObservingTransactions() {
        guard updatesTask == nil else { return }
        updatesTask = Task.detached { [weak self] in
            for await verification in Transaction.updates {
                guard let receipt = Self.receipt(of: verification) else { continue }
                await Self.handleUpdate(receipt, in: self)
            }
        }
    }

    func stopObservingTransactions() {
        updatesTask?.cancel()
        updatesTask = nil
    }

    private static func handleUpdate(_ receipt: PopopxStoreReceipt, in manager: PopopxStoreKitManager?) async {
        guard let manager else { return }
        // Somebody else's receipt (the upstream badge family): finish it, do not let it sit in unfinished and be redelivered.
        guard let sku = receipt.sku else {
            if receipt.isRevoked { return }
            await manager.finishIgnoring(receipt)
            return
        }
        await manager.deliver(receipt, sku: sku)
    }

    /// A receipt for an SKU outside this module: finish only, never book.
    /// Look only in `unfinished` — a finished transaction cannot appear there again, which is exactly the proof that "nothing was left behind".
    private func finishIgnoring(_ receipt: PopopxStoreReceipt) async {
        settledTransactionIds.insert(receipt.transactionId)
        for await verification in Transaction.unfinished {
            guard case let .verified(live) = verification, live.id == receipt.transactionId else { continue }
            await live.finish()
            return
        }
    }

    private func deliver(_ receipt: PopopxStoreReceipt, sku: PopopxNodeBadgeSku) async {
        if receipt.isRevoked {
            // Refund: revoke what this receipt minted locally. The badge tier is handled by expiring it rather than snuffing it at once,
            // because "service the user already enjoyed is not clawed back", while compute credits must be clawed back (that is unspent balance).
            await notifyDeliveries(receipt)
            return
        }
        guard settledTransactionIds.insert(receipt.transactionId).inserted else { return }
        await notifyDeliveries(receipt)
    }

    private func notifyDeliveries(_ receipt: PopopxStoreReceipt) async {
        for handler in deliveries.values { await handler(receipt) }
    }

    // MARK: Entitlement reconciliation

    /// Open Apple's subscription management page. The shape (including the "take the scene holding keyWindow" step) is copied from
    /// `BadgeStore.manageSubscriptions()`（Shared/Views/Badges/BadgeStore.swift:461）——
    /// that is the StoreKit path already running in this repository, we do not start a second one. When no scene is found we do not raise:
    /// the job of this entry is "get the user over to Apple"; if we cannot get them there we do nothing, there is nothing to roll back.
    func manageSubscriptions() async {
        #if canImport(UIKit)
        // The whole class is already on `@MainActor`, no need to wrap another `MainActor.run` around it.
        let scene = UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }
            .first { $0.windows.contains(where: \.isKeyWindow) }
        guard let scene else { return }
        _ = try? await AppStore.showManageSubscriptions(in: scene)
        #endif
    }

    /// A snapshot of current entitlements. Used for cold-start reconciliation: when this device's badge record lags behind Apple (device swap, restore, renewal on another device),
    /// this snapshot wins and overwrites the local record.
    func currentEntitlementReceipts(includeUnfinished: Bool = false) async -> [PopopxStoreReceipt] {
        var collected: [PopopxStoreReceipt] = []
        var seen: Set<UInt64> = []
        let sequences: [Transaction.Transactions] = includeUnfinished
            ? [Transaction.currentEntitlements, Transaction.unfinished]
            : [Transaction.currentEntitlements]
        for sequence in sequences {
            for await verification in sequence {
                guard let receipt = Self.receipt(of: verification),
                      receipt.sku != nil,
                      seen.insert(receipt.transactionId).inserted
                else { continue }
                collected.append(receipt)
            }
        }
        return collected
    }

    /// Whether Apple currently says a subscription of this group is active (either tier).
    ///
    /// The paywall asks this before a subscription tap: once one tier is active, the other tier cannot be bought
    /// as a second purchase in the same group — the change belongs to Apple's management sheet, which applies it
    /// at the end of the current billing period.
    func hasActiveSubscriptionEntitlement(now: Date = Date()) async -> Bool {
        let nowMs = Int64(now.timeIntervalSince1970 * 1_000)
        for receipt in await currentEntitlementReceipts() {
            guard receipt.sku?.isSubscription == true, !receipt.isRevoked else { continue }
            if let expiresAtMs = receipt.expiresAtMs, expiresAtMs <= nowMs { continue }
            return true
        }
        return false
    }

    /// The auto-renewable periods Apple currently reports as active.
    ///
    /// `hasActiveSubscriptionEntitlement` answers "any period active" and is what diverts a tap to Apple's management
    /// sheet; the paywall needs the per-period fact instead, because a tier is disabled only when **its own** period is
    /// already subscribed (product ruling 2026-12-08: remaining badge days never disable a purchase). The filter is
    /// the same one the boolean uses — revoked and expired receipts are not subscriptions.
    func activeSubscriptionPeriods(now: Date = Date()) async -> Set<PopopxNodeBadgePeriod> {
        let nowMs = Int64(now.timeIntervalSince1970 * 1_000)
        var periods: Set<PopopxNodeBadgePeriod> = []
        for receipt in await currentEntitlementReceipts() {
            guard !receipt.isRevoked,
                  let kind = receipt.sku?.kind,
                  case let .subscription(period) = kind
            else { continue }
            if let expiresAtMs = receipt.expiresAtMs, expiresAtMs <= nowMs { continue }
            periods.insert(period)
        }
        return periods
    }

    /// Among the transactions not yet finished, the ones this module recognises.
    ///
    /// This sequence is the only hard evidence of "money paid, nothing booked locally": the module's iron rule is **book first, finish after**
    /// (seen in `purchase` and the two managers' `apply(storeReceipt:)`), so a receipt still sitting in `Transaction.unfinished`
    /// must be the one where the previous process died between "payment succeeded" and "local write".
    /// Handing it back to the delivery callback on cold start is the only fallback channel against "charged but never delivered"; once it is booked and finished
    /// it disappears from this sequence immediately, so this leg naturally never gives away a second entitlement.
    func unfinishedReceipts() async -> [PopopxStoreReceipt] {
        var collected: [PopopxStoreReceipt] = []
        var seen: Set<UInt64> = []
        for await verification in Transaction.unfinished {
            guard let receipt = Self.receipt(of: verification), receipt.sku != nil,
                  seen.insert(receipt.transactionId).inserted
            else { continue }
            collected.append(receipt)
        }
        return collected
    }

    /// Subscription status (renewing / cancelled / billing retry / expired). For the "renewal status" line on the badge detail page.
    func subscriptionSnapshot(for period: PopopxNodeBadgePeriod) async -> PopopxSubscriptionSnapshot? {
        let sku: PopopxNodeBadgeSku = period == .annual ? .subscriptionAnnual : .subscriptionMonthly
        let resolved: Product?
        if let cached = product(for: sku) {
            resolved = cached
        } else {
            // The local name must not be `product`: it would shadow the method of the same name `product(for:)`,
            // and then every later table lookup becomes "call a `Product?`".
            await loadProducts(force: true)
            resolved = product(for: sku)
        }
        guard let resolved else { return nil }
        // Not written as `try await resolved.subscription?.status ?? []`:
        // an `await` on the right-hand side of `??` is a syntax error, and adding parentheses only to dodge it reads worse.
        var statuses: [Product.SubscriptionInfo.Status] = []
        do {
            if let subscription = resolved.subscription {
                statuses = try await subscription.status
            }
        } catch {
            return nil
        }
        guard let status = statuses.first else { return nil }
        let renewalKnown: Bool
        let willRenew: Bool
        if case .verified(let renewalInfo) = status.renewalInfo {
            renewalKnown = true
            willRenew = renewalInfo.willAutoRenew
        } else {
            renewalKnown = false
            willRenew = false
        }
        guard case .verified(let transaction) = status.transaction else { return nil }
        let state: PopopxSubscriptionRenewalState = switch status.state {
        case .subscribed: willRenew ? .renewing : .cancelled
        case .inBillingRetryPeriod, .inGracePeriod: .billingRetry
        case .expired, .revoked: .ended
        // `.default` is a real sixth case (the unknown state Apple keeps in reserve), not a compiler fallback:
        // so this must be written `default` and not `@unknown default`; the criterion is copied from BadgeStore.swift:450.
        default: .unknown
        }
        return PopopxSubscriptionSnapshot(
            period: period,
            isSubscribed: status.state == .subscribed,
            willAutoRenew: renewalKnown ? willRenew : false,
            expiresAtMs: Int64(transaction.expirationDate?.timeIntervalSince1970 ?? transaction.purchaseDate.timeIntervalSince1970) * 1_000,
            state: state
        )
    }


    // MARK: Restoring purchases

    /// After `AppStore.sync()`, hand every entitlement **this module recognises** back to the subscribers for booking.
    /// Only auto-renewing subscriptions can be restored by Apple; consumables (vouchers and compute credits) are inherently non-restorable,
    /// and that difference must say the same sentence in the review document and in the UI — one place cannot say "restorable" while another says no.
    func restorePurchases() async -> Result<PopopxRestoreOutcome, PopopxBadgeCreditsError> {
        do {
            try await AppStore.sync()
        } catch {
            // The user cancelling on Apple's sign-in/confirmation panel is the normal case and must not be reported as a fault.
            // Not checking `SKError.Code`: that family of codes has no "cancelled" case (`.overlayCancelled` is a different matter),
            // and guessing a name would rot this path at compile time.
            if error is CancellationError { return .success(.cancelled) }
            return .failure(.purchaseFailed(error.localizedDescription))
        }
        var subscriptionReceipts: [PopopxStoreReceipt] = []
        var giftReceipts: [PopopxStoreReceipt] = []
        for receipt in await currentEntitlementReceipts(includeUnfinished: true) {
            guard let sku = receipt.sku else { continue }
            switch sku.kind {
            case .subscription: subscriptionReceipts.append(receipt)
            // Both gift-card families mint a *card*, and this leg is their only repair for "Apple charged, the process died before the vault wrote":
            // a consumable leaves both sequences the moment it is booked and finished, so a card already in hand cannot be minted twice here.
            case .giftCard, .creditGiftCard: giftReceipts.append(receipt)
            // One-off duration packs (non-renewing subscriptions) do not enter the restore flow: Apple never makes a "restore non-renewing" promise,
            // and the duration it lit is already in this device's badge record; redelivering it once would give away a second block of duration.
            case .oneTimePass, .credits: break   // A credit top-up is a wallet number, not an item: `apply` books and finishes it in one step, and it is spent as soon as it lands, so there is nothing here to hand back.
            }
        }
        for receipt in subscriptionReceipts + giftReceipts { await notifyDeliveries(receipt) }
        if !subscriptionReceipts.isEmpty { return .success(.restored(subscriptionReceipts.count)) }
        return .success(.nothingToRestore)
    }

    /// Whether some SKU was ever bought (for hints like "N gift cards already purchased").
    /// Goes through `Transaction.all` rather than `currentEntitlements`: a consumable is finished right after purchase,
    /// so it is never visible in `currentEntitlements`, and using that to judge "ever bought" yields false negatives.
    func hasPurchased(_ sku: PopopxNodeBadgeSku) async -> Bool {
        for await verification in Transaction.all {
            guard case let .verified(live) = verification, live.productID == sku.productId else { continue }
            return true
        }
        return false
    }

    // MARK: Verification

    /// The single verification entry: unverified always returns nil.
    /// `verification.unsafePayloadValue` appears exactly zero times in this file — that name means "unconfirmed".
    nonisolated static func receipt(of verification: VerificationResult<Transaction>) -> PopopxStoreReceipt? {
        guard case let .verified(transaction) = verification else { return nil }
        return PopopxStoreReceipt(
            transactionId: transaction.id,
            originalTransactionId: transaction.originalID,
            productId: transaction.productID,
            jwsRepresentation: verification.jwsRepresentation,
            purchasedAtMs: Int64(transaction.purchaseDate.timeIntervalSince1970 * 1_000),
            expiresAtMs: transaction.expirationDate.map { Int64($0.timeIntervalSince1970 * 1_000) },
            isRevoked: transaction.revocationDate != nil
        )
    }

    /// The dedup table. When cold start rebuilds entitlements it has to be able to push back into the processed set, otherwise the same transaction is delivered again by updates.
    func markSettled(_ transactionId: UInt64) { settledTransactionIds.insert(transactionId) }
}

// // MARK: - Restore result

enum PopopxRestoreOutcome: Hashable, Sendable {
    case restored(Int)
    case nothingToRestore
    case cancelled

    var announcementText: String {
        switch self {
        case let .restored(count):
            count == 1 ? PopopxCommerceCopy.restoredOne : PopopxCommerceCopy.restoredMany
                .replacingOccurrences(of: "%lld", with: String(count))
        case .nothingToRestore: PopopxCommerceCopy.restoredNothing
        case .cancelled: PopopxCommerceCopy.errorPurchaseCancelled
        }
    }
}

private extension PopopxCommerceCopy {
    static let restoredOne = NSLocalizedString("Your subscription was restored.", comment: "restore result")
    static let restoredMany = NSLocalizedString("%lld purchases were restored.", comment: "restore result")
    static let restoredNothing = NSLocalizedString("Nothing to restore for this item.", comment: "restore result")
}

// MARK: - Membership gate

/// The server-communication operation a blocked user attempted. It decides nothing but the log line —
/// the same paywall answers all of them — and it exists so "which entry was blocked" can be measured
/// instead of guessed.
enum PopopxMembershipAction: String, Sendable {
    case sendMessage
    case connect
    case createGroup
    case createChannel
    case call
}

/// The two shapes of "nothing entitles", kept apart because the remedy differs: one needs to renew what was
/// bought, the other never bought at all. Non-nil exactly when `allowsMembership` is false.
enum PopopxMembershipExpiryKind: Sendable, Equatable {
    /// Never bought anything: the 72-hour server-access window simply ran out.
    case trialExpired
    /// Bought time existed on this device (subscription, pass, credits or voucher) and is all spent.
    case subscriptionExpired
}

/// The membership entitlement (product ruling 2026-12-03, amended 2026-12-08): an active StoreKit 2 subscription — Apple's own
/// introductory free trial is just the first period of that same subscription — **or** any remaining bought badge time
/// (one-time pass / credit redemption / gift voucher, mirrored from `PopopxBadgeManager.record`) **or** the first 72 hours after
/// this installation first opened the app.
///
/// ### Entitlement first
/// A user who has paid and still has time left must never be asked to buy again, whatever the 72-hour trial says. The badge
/// record's expiry is the only local truth for the bought legs that are not a subscription, so it is mirrored here at launch
/// (Keychain) and pushed on every badge write; the unified predicate is `allowsMembership`.
///
/// ### The trial anchor is written once, to the Keychain, and never rewritten
/// `membershipFirstEnabled` is a `ThisDeviceOnly` Keychain slot, which outlives deleting and reinstalling the app
/// for the same team ID; writing it once is what keeps a reinstall from restarting the 3-day trial. When the slot
/// cannot be written at all, the trial is treated as **running**: a Keychain hiccup must never lock a paying user
/// out of chat, and the cost of the opposite default (a silent permanent lockout) is strictly worse than one
/// extra trial on one broken device.
///
/// ### What is gated and what is not
/// Only server communication is intercepted (`PopopxMembershipAction`): sending a message or a file, creating or
/// accepting a connection, creating a channel or group, starting a call. Opening the app, reading local history,
/// settings and backup export are never touched — building a paywall in front of data the user already has is the
/// ugliest form of App Store 3.1.1 (the same boundary as the badge downgrade, see `PopopxBadgeManager`).
///
/// ### Why this class is not `@MainActor`
/// The interceptors live where the user acts: a SwiftUI view, a global `planAndConnect`, and `CallController`
/// (a plain `NSObject`). Only `start()` / `refresh()` touch the StoreKit engine and are `@MainActor`; `allows(_:)`
/// is a synchronous read of a cached Bool plus a date comparison, called from the main thread at every site, and
/// the presentation flag hops to the main queue if it ever is not.
@Observable
final class PopopxMembershipGate {
    static let shared = PopopxMembershipGate()

    /// The root view presents the membership paywall while this is true. Set only by a blocked action, never by the
    /// paywall's own entry points (the badge capsule and the Me page open the same page directly).
    var paywallPresented = false
    /// Cached answer of the entitlement question; refreshed at launch, on every delivery, on foreground and after
    /// the paywall closes. A stale `false` only ever means "show the paywall once more", never "charge again".
    private(set) var hasActiveSubscription = false
    /// The Keychain-held first-enabled instant; nil only when the Keychain could neither be read nor written (fail-open).
    private(set) var firstEnabledAt: Date?
    private(set) var lastRefreshAt: Date?
    /// The badge record's expiry (`PopopxBadgeManager.record.expiresAtMs`), mirrored so paid non-subscription time
    /// (one-time pass / credit redemption / gift voucher) outranks the trial. Seeded from the Keychain at launch and
    /// pushed by every badge write (activate / demote / revocation).
    private(set) var badgeEntitlementExpiresAtMs: Int64?
    /// True once this device has ever held BOUGHT time: a subscription seen by any refresh, or a badge record
    /// written by a paid source (one-time pass / credit exchange / gift voucher / a healed subscription). The
    /// 72-hour pioneer trial never counts — that is the one source whose expiry must read "trial expired".
    /// Persisted in the app-group defaults so the distinction survives the relaunch that usually follows expiry
    /// (the Keychain record itself is cleared on expiry, so it alone cannot answer "was there ever a purchase").
    private(set) var hasEverBeenEntitled = false
    /// Flat camelCase, like every other app-group key in the app.
    static let everEntitledKey = "popopxMembershipEverEntitled"

    private var deliveryToken: UUID?
    private let log = Logger(subsystem: "com.popopxchat.popopx", category: "membership")

    private init() {
        firstEnabledAt = Self.loadOrRecordFirstEnabledAt()
        let storedRecord = PopopxCommerceKeychain.decode(PopopxBadgeRecord.self, .badgeRecord)
        badgeEntitlementExpiresAtMs = storedRecord?.expiresAtMs
        // Seed the bought-time memory from the persisted flag and from any record whose source is not the
        // pioneer trial — an upgrade from a build that predates the flag still classifies correctly.
        let bought = groupDefaults.bool(forKey: Self.everEntitledKey)
            || (storedRecord.map { $0.source != .pioneerTrial } ?? false)
        hasEverBeenEntitled = bought
        if bought {
            groupDefaults.set(true, forKey: Self.everEntitledKey)
        }
        if firstEnabledAt == nil {
            log.error("membership: trial anchor unavailable; treating the trial as running")
        }
    }

    /// Mirror of the badge record's expiry, written by `PopopxBadgeManager` on every record change.
    /// nil = no record in force (never claimed, or expired/revoked).
    func noteBadgeEntitlement(_ expiresAtMs: Int64?) {
        badgeEntitlementExpiresAtMs = expiresAtMs
    }

    /// Called by `PopopxBadgeManager.activate` for every source except the pioneer trial. This is what keeps a
    /// lapsed payer reading "⚠ Subscription expired — renew" instead of "⚠ Trial expired — buy": once bought
    /// time has ever existed on this device, the expired state must never claim the user never paid.
    func noteBoughtEntitlement() {
        markEverEntitled()
    }

    private func markEverEntitled() {
        guard !hasEverBeenEntitled else { return }
        hasEverBeenEntitled = true
        groupDefaults.set(true, forKey: Self.everEntitledKey)
    }

    /// Called from the app's launch path (same place as the badge/credits managers). Registers for StoreKit
    /// deliveries so a purchase or a restore flips the gate without waiting for the next launch, then reconciles
    /// once with Apple's current entitlements.
    @MainActor
    func start() async {
        guard deliveryToken == nil else { return }
        deliveryToken = PopopxStoreKitManager.shared.attachDelivery { [weak self] _ in
            await self?.refresh()
        }
        await refresh()
    }

    /// Re-read the subscription entitlement from StoreKit. Nothing here is cached across launches:
    /// `Transaction.currentEntitlements` is the local StoreKit truth and answers offline.
    @MainActor
    func refresh(now: Date = Date()) async {
        let nowMs = Int64(now.timeIntervalSince1970 * 1_000)
        let receipts = await PopopxStoreKitManager.shared.currentEntitlementReceipts()
        hasActiveSubscription = receipts.contains { receipt in
            guard receipt.sku?.isSubscription == true, !receipt.isRevoked else { return false }
            // An entitlement with no expiry date is a lifetime purchase of the same product family; it counts.
            return receipt.expiresAtMs.map { $0 > nowMs } ?? true
        }
        if hasActiveSubscription {
            markEverEntitled()
        }
        lastRefreshAt = now
        log.info("membership: subscription active=\(self.hasActiveSubscription, privacy: .public)")
    }

    // MARK: The decision

    /// The trial window. `nil` only on the fail-open path above, which `isTrialActive` treats as running.
    var trialEndsAt: Date? {
        firstEnabledAt?.addingTimeInterval(PopopxCommerceLimits.trialSeconds)
    }

    func isTrialActive(now: Date = Date()) -> Bool {
        guard let trialEndsAt else { return true }
        return now < trialEndsAt
    }

    /// Remaining bought badge time (time pack, credit redemption, gift voucher). The comparison uses the same
    /// millisecond clock the record stores, so a record expiring exactly now does not count.
    func hasRemainingBadgeTime(now: Date = Date()) -> Bool {
        guard let expiresAtMs = badgeEntitlementExpiresAtMs else { return false }
        return expiresAtMs > Int64(now.timeIntervalSince1970 * 1_000)
    }

    /// The unified entitlement predicate — the Entitlement-First order: paid subscription, then bought badge
    /// time, then the trial. The subscription is checked first only for the log; any true arm entitles.
    func allowsMembership(now: Date = Date()) -> Bool {
        hasActiveSubscription || hasRemainingBadgeTime(now: now) || isTrialActive(now: now)
    }

    /// The expired-state classifier the three surfaces read. The entitlement priority is unchanged — any true
    /// arm of `allowsMembership` answers nil; the split only refines the all-zero state.
    func expiredKind(now: Date = Date()) -> PopopxMembershipExpiryKind? {
        if allowsMembership(now: now) { return nil }
        return hasEverBeenEntitled ? .subscriptionExpired : .trialExpired
    }

    /// The one entitlement predicate every view and interceptor reads.
    var isMember: Bool { allowsMembership() }

    /// The single interception entry: true = the operation may proceed; false = it must not, and the membership
    /// paywall has been requested. Callers are the user-action choke points only (composer send, connect, create,
    /// call) — never the background receipt paths, which are not the user speaking.
    @discardableResult
    func allows(_ action: PopopxMembershipAction, now: Date = Date()) -> Bool {
        if allowsMembership(now: now) { return true }
        log.notice("membership: blocked \(action.rawValue, privacy: .public)")
        if Thread.isMainThread {
            paywallPresented = true
        } else {
            DispatchQueue.main.async { [weak self] in self?.paywallPresented = true }
        }
        return false
    }

    // MARK: The anchor

    private static func loadOrRecordFirstEnabledAt(now: Date = Date()) -> Date? {
        #if DEBUG
        // QA-only override so the *blocked* path can be exercised on a real device without waiting
        // 72 hours: the environment value is milliseconds elapsed since first launch, and the
        // synthetic instant is used for reads only — the write-once slot below is deliberately not
        // written, so removing the variable restores the natural anchor. Release builds (what ships
        // and what is submitted to App Review) never compile this branch.
        if let raw = ProcessInfo.processInfo.environment["POPOPX_MEMBERSHIP_TRIAL_ELAPSED_MS"],
           let elapsedMs = Int64(raw) {
            return now.addingTimeInterval(-TimeInterval(elapsedMs) / 1_000)
        }
        #endif
        if let data = PopopxCommerceKeychain.read(.membershipFirstEnabled) {
            if let text = String(data: data, encoding: .utf8), let ms = Int64(text) {
                return Date(timeIntervalSince1970: TimeInterval(ms) / 1_000)
            }
            // Present but unreadable: never overwrite it (write-once), and never lock the user out over one corrupt byte.
            return nil
        }
        let ms = Int64(now.timeIntervalSince1970 * 1_000)
        guard PopopxCommerceKeychain.write(Data(String(ms).utf8), .membershipFirstEnabled) else { return nil }
        return now
    }

    #if DEBUG
    /// Test seam (Debug builds only): stage the cached answers so each priority scenario runs on a known state
    /// without waiting for real anchors, receipts or Keychain writes.
    func resetForMembershipTests(
        firstEnabledAt: Date?,
        hasActiveSubscription: Bool,
        badgeEntitlementExpiresAtMs: Int64?,
        hasEverBeenEntitled: Bool = false,
        now: Date = Date()
    ) {
        self.firstEnabledAt = firstEnabledAt
        self.hasActiveSubscription = hasActiveSubscription
        self.badgeEntitlementExpiresAtMs = badgeEntitlementExpiresAtMs
        self.hasEverBeenEntitled = hasEverBeenEntitled
        self.lastRefreshAt = now
        self.paywallPresented = false
    }
    #endif
}
