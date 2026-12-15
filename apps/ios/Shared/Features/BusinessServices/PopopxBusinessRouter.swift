//
//  PopopxBusinessRouter.swift
//  POPOPX (iOS)
//
//  The business-service brain: turns a scanned `popopx://service/…` join link into a confirmed
//  pairwise session, absorbs inbound `::POPOPX_BCARD::` cards into the session/order stores, answers
//  quote and booking cards with one-shot uplinks, and executes the one-tap revoke.
//
//  ### Join, and what "pairwise" means here
//  The link's `channel` token is handed to `planAndConnect` exactly as a pasted invite is — the chat
//  core owns the actual E2EE connection, and this module never sees message keys. What this module
//  mints at confirm time is the *bookkeeping* identity the whole brief turns on: a fresh
//  `pairwise_connection_id` per (device, merchant) join, stored beside the fingerprint pinned from
//  the link. Nothing about the phone, the e-mail or any cross-merchant identifier exists in this
//  grammar to upload; the join sheet shows the id and the key fingerprint and nothing else.
//
//  The session binds to a local contact id in one of two ways, both already proven by the eco
//  module: `filterKnownContact` when the core recognised the invite address as an existing contact,
//  and the first inbound card otherwise (`chatId` is the contact's apiId). `cleanup` fires on cancel,
//  refusal *and* success, so the abort test is the eco one — nothing in progress and no contact the
//  snapshot did not already have — deferred one main-actor turn, and it only ever removes a session
//  that never bound.
//
//  ### Answers are one-shot
//  A quote approval or booking-slot pick is claimed in the store *before* the send and released only
//  when the send fails. The bubbles read that record, so a card re-read from history cannot answer
//  twice, and a failed send does not spend the user's one answer.
//
//  ### The uplink vocabulary
//  `::CB::` + one opaque token, the same callback line the eco suite already implements, sent through
//  `PopopxEcoRouter.sendCallback` so it rides the app's single outbound decision table and is
//  suppressed at render by the existing `PopopxEcoUplink.isUplinkText` predicate. Tokens:
//
//    bqa:<quote_id>:approve|reject     one quote decision
//    bks:<booking_id>:<slot_id>        one booking-slot pick
//    brv:<pairwise_connection_id>      revocation receipt, sent just before the local teardown
//
//  No whitespace, no colons inside the ids — the wire layer's `isOpaqueId` enforces that at decode
//  time, because the callback line is concatenated without escaping.
//
//  ### Revoke is local-first
//  `revoke(serviceId:)` destroys the session record, its cached orders and the decision lock
//  synchronously. Only then does a task send the revocation receipt (the connection must still exist
//  for that send) and delete the bound contact chat, which destroys the pairwise connection and its
//  keys in the chat core. A device with no network still revokes locally; the receipt is best-effort
//  by construction.
//

import Foundation
import Observation
import OSLog
import POPOPXChat
import SwiftUI

/// The uplink tokens this router sends. Kept in one enum so the format is defined once.
enum PopopxBusinessUplink {
    static func quoteAnswer(quoteId: String, approve: Bool) -> String {
        "bqa:\(quoteId):\(approve ? "approve" : "reject")"
    }

    static func bookingChoice(bookingId: String, slotId: String) -> String {
        "bks:\(bookingId):\(slotId)"
    }

    static func revocation(pairwiseConnectionId: String) -> String {
        "brv:\(pairwiseConnectionId)"
    }
}

@MainActor
@Observable
final class PopopxBusinessRouter {
    static let shared = PopopxBusinessRouter()

    /// The join confirmation sheet's request. One at a time, `sheet(item:)` clears it on dismissal.
    struct JoinRequest: Identifiable, Equatable {
        let id: UUID
        let link: PopopxServiceLink

        init(link: PopopxServiceLink) {
            id = UUID()
            self.link = link
        }
    }

    enum AnswerOutcome: Equatable {
        case sent
        case alreadyAnswered
        case noSession
        case failed
    }

    var joinRequest: JoinRequest?
    /// Monotonic counter bumped whenever a session, order cache row or suite card changes. Pages observe
    /// it to re-read the store after a background sync or revoke.
    private(set) var revision: Int = 0
    /// Card ids with a decision send in flight; the bubble disables its buttons while listed.
    private(set) var decisionsInFlight: Set<String> = []

    private let store: PopopxBusinessSessionStore
    private let log = Logger(subsystem: "com.popopxchat.popopx", category: "business")

    init(store: PopopxBusinessSessionStore = .shared) {
        self.store = store
    }

    // MARK: Entry points

    /// Scan/paste entry for a claimed service link. True means the string was this grammar and has
    /// been consumed (sheet shown, or a specific malformed-link alert shown); false means "not mine".
    @discardableResult
    func handleScanned(text: String) -> Bool {
        guard PopopxServiceLink.claims(text) else { return false }
        guard let link = PopopxServiceLink.parse(text) else {
            AlertManager.shared.showAlert(Alert(
                title: Text(NSLocalizedString("Invalid service code", comment: "business join alert title")),
                message: Text(NSLocalizedString("This service code is malformed and was not opened.", comment: "business join alert message"))
            ))
            return true
        }
        joinRequest = JoinRequest(link: link)
        return true
    }

    /// Deep-link entry, mounted in `ContentView.connectViaUrl_` beside the eco handler.
    @discardableResult
    func handleURLOpen(_ url: URL) -> Bool {
        handleScanned(text: url.absoluteString)
    }

    // MARK: Join

    /// The user tapped "Connect" on the join sheet. The link's token decides the flow: a `bct_…`
    /// connection token is redeemed at the suite gateway; anything else is an SMP invite channel and
    /// goes through `planAndConnect` exactly as before.
    func confirmJoin(_ request: JoinRequest, preview: PopopxBusinessIdentityPreview? = nil) {
        let link = request.link
        joinRequest = nil
        if link.redeemToken != nil {
            Task { await redeemJoin(link, preview: preview) }
            return
        }
        guard let channel = link.channel else { return }
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        let existing = store.session(serviceId: link.serviceId)
        let session = PopopxBusinessSession(
            serviceId: link.serviceId,
            pairwiseConnectionID: existing?.pairwiseConnectionID ?? UUID().uuidString.lowercased(),
            displayName: existing?.displayName ?? link.serviceId,
            operatorRaw: existing?.operatorRaw ?? "",
            // The freshly scanned link is authoritative for trust: re-pinning is the point of re-scanning.
            fingerprint: link.fingerprint,
            scopes: existing?.scopes ?? [],
            connectedAtMs: existing?.connectedAtMs ?? nowMs,
            contactId: existing?.contactId
        )
        guard store.upsert(session) else {
            AlertManager.shared.showAlert(Alert(
                title: Text(NSLocalizedString("Invalid service code", comment: "business join alert title")),
                message: Text(NSLocalizedString("This device could not save the service connection.", comment: "business join alert message"))
            ))
            return
        }
        touch()
        let knownContactIds = directContactIds()
        let serviceId = link.serviceId
        planAndConnect(channel, theme: AppTheme.shared, dismiss: true,
                       cleanup: { [weak self] in
            // One main-actor turn, like the eco intent discard: the progress flag is cleared after
            // its handler runs, so read in the same turn it would still say "in progress".
            Task { @MainActor in
                self?.discardUnboundSessionIfConnectionAborted(serviceId: serviceId, knownContactIds: knownContactIds)
            }
        },
                       filterKnownContact: { [weak self] contact in
            let contactId = contact.contactId
            Task { @MainActor in
                _ = self?.store.bindContact(contactId: contactId, serviceId: serviceId)
            }
        })
    }

    func cancelJoin() {
        joinRequest = nil
    }

    /// The suite v1.2.0 redeem join. Nothing is written until the client's verification chain has passed
    /// (the card's key hashes to the scanned fingerprint and the card signature verifies under it); a
    /// failure surfaces one sentence and leaves the store untouched.
    private func redeemJoin(_ link: PopopxServiceLink, preview: PopopxBusinessIdentityPreview? = nil) async {
        switch await PopopxBusinessRedeemClient.shared.redeem(link: link) {
        case let .success(receipt):
            let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
            let existing = store.session(serviceId: link.serviceId)
            let session = PopopxBusinessSession(
                serviceId: link.serviceId,
                pairwiseConnectionID: receipt.pairwiseConnectionID,
                displayName: receipt.displayName,
                operatorRaw: receipt.operatorRaw,
                fingerprint: receipt.fingerprint,
                // A gateway that grants no scopes (or an envelope without the consent block) keeps the
                // scopes of the previous connection instead of blanking the merchant's permissions.
                scopes: receipt.scopes.isEmpty ? (existing?.scopes ?? []) : receipt.scopes,
                connectedAtMs: existing?.connectedAtMs ?? nowMs,
                contactId: existing?.contactId,
                sessionToken: receipt.sessionToken ?? existing?.sessionToken,
                gateway: receipt.gateway,
                servicePublicKey: receipt.servicePublicKey.isEmpty ? existing?.servicePublicKey : receipt.servicePublicKey,
                descriptionText: receipt.descriptionText ?? existing?.descriptionText,
                industry: receipt.industry ?? existing?.industry,
                certificationStatus: receipt.certificationStatus ?? existing?.certificationStatus,
                trustLevel: preview?.trustLevel ?? existing?.trustLevel
            )
            guard store.upsert(session) else {
                AlertManager.shared.showAlert(Alert(
                    title: Text(NSLocalizedString("Connection failed", comment: "business redeem alert title")),
                    message: Text(NSLocalizedString("This device could not save the service connection.", comment: "business join alert message"))
                ))
                return
            }
            touch()
            log.info("business: redeemed \(link.serviceId, privacy: .public) via \(receipt.gateway, privacy: .public)")
            AlertManager.shared.showAlert(Alert(
                title: Text(NSLocalizedString("Service connected", comment: "business redeem success title")),
                message: Text(String(
                    format: NSLocalizedString(
                        "The connection to %@ is ready in My Business Services.",
                        comment: "business redeem success message"
                    ),
                    receipt.displayName
                ))
            ))
        case let .failure(failure):
            log.info("business: redeem of \(link.serviceId, privacy: .public) failed: \(String(describing: failure), privacy: .public)")
            AlertManager.shared.showAlert(Alert(
                title: Text(NSLocalizedString("Connection failed", comment: "business redeem alert title")),
                message: Text(redeemFailureCopy(failure))
            ))
        }
    }

    private func redeemFailureCopy(_ failure: PopopxBusinessRedeemFailure) -> String {
        switch failure {
        case .noGateway:
            return NSLocalizedString(
                "No service gateway is configured. Scan a connection code that includes the gateway address.",
                comment: "business redeem failure"
            )
        case .tokenInvalid:
            return NSLocalizedString(
                "The connection code is invalid, expired or already used.",
                comment: "business redeem failure"
            )
        case .gatewayRejected:
            return NSLocalizedString(
                "The service gateway reported an error. Try again later.",
                comment: "business redeem failure"
            )
        case .gatewayUnavailable:
            return NSLocalizedString(
                "The service gateway could not be reached. Check your connection and try again.",
                comment: "business redeem failure"
            )
        case .invalidResponse, .identityMismatch:
            return NSLocalizedString(
                "The service could not be verified and the connection was not saved.",
                comment: "business redeem failure"
            )
        }
    }

    /// The eco abort test, verbatim in meaning: nothing in progress, and no contact exists that the
    /// pre-join snapshot did not already have. Only a never-bound session is removed — a session that
    /// already bound belongs to a live connection and is the user's, not this cleanup's.
    private func discardUnboundSessionIfConnectionAborted(serviceId: String, knownContactIds: Set<Int64>) {
        guard let session = store.session(serviceId: serviceId), session.contactId == nil else { return }
        guard !ConnectProgressManager.shared.isInProgress else { return }
        guard directContactIds().subtracting(knownContactIds).isEmpty else { return }
        store.revoke(serviceId: serviceId)
        log.info("business: aborted join for \(serviceId, privacy: .public) cleaned up")
    }

    private func directContactIds() -> Set<Int64> {
        Set(ChatModel.shared.chats.compactMap { chat in
            guard case let .direct(contact) = chat.chatInfo else { return nil }
            return contact.contactId
        })
    }

    // MARK: Incoming cards

    /// Called from `POPOPXAPI.swift` beside the eco observer. Business sessions are pairwise direct
    /// contacts by construction, so a card in a group is refused — the same rule the eco router
    /// applies to its per-person frames.
    func observeIncoming(chatType: ChatType, chatId: Int64, itemId: Int64, text: String) {
        guard chatType == .direct else { return }
        if let card = PopopxBusinessCardWire.parseVisibleCard(in: text) {
            absorb(card: card, contactId: chatId)
            return
        }
        if let card = PopopxSuiteBusinessCardWire.parseVisibleCard(in: text) {
            absorb(suiteCard: card, contactId: chatId)
        }
    }

    /// Bind the merchant to this conversation and keep the page's caches current. A card from a
    /// service that never completed a join still renders in its bubble, but nothing is written for it.
    private func absorb(card: PopopxBusinessCard, contactId: Int64) {
        let serviceId = card.merchant.serviceId
        guard var session = store.session(serviceId: serviceId) else { return }
        var changed = false
        if session.contactId != contactId {
            session.contactId = contactId
            changed = true
        }
        // Only a card that verifies under the pinned key may update the identity facts the page and
        // the badge render. An unsigned or forged profile stays a bubble, not a trust upgrade.
        if card.type == .merchantProfile,
           PopopxBusinessSignature.verify(card: card, fingerprint: session.fingerprint),
           case let .merchantProfile(profile) = card.payload {
            let name = card.merchant.name.resolve()
            if session.displayName != name { session.displayName = name; changed = true }
            if session.operatorRaw != card.merchant.operator.rawValue {
                session.operatorRaw = card.merchant.operator.rawValue
                changed = true
            }
            if session.scopes != profile.scopes { session.scopes = profile.scopes; changed = true }
        }
        if changed {
            _ = store.upsert(session)
        }
        if let record = card.orderRecord() {
            _ = store.upsertOrder(record)
        }
    }

    /// A raw suite card from a direct chat: only a card that verifies under the session's pinned key may
    /// bind the contact or refresh the order cache. A forged or unsigned card stays a bubble.
    private func absorb(suiteCard: PopopxSuiteBusinessCard, contactId: Int64) {
        let serviceId = suiteCard.merchant.serviceId
        guard var session = store.session(serviceId: serviceId) else { return }
        guard let key = session.servicePublicKey, !key.isEmpty,
              suiteCard.verify(publicKeyBase64URL: key, expectedFingerprint: session.fingerprint)
        else { return }
        var changed = false
        if session.contactId != contactId {
            session.contactId = contactId
            changed = true
        }
        if changed { _ = store.upsert(session) }
        if let record = suiteOrderRecord(suiteCard) { _ = store.upsertOrder(record) }
        touch()
    }

    /// Whether a suite card authenticates under the key pinned at redeem time.
    func isVerified(suiteCard: PopopxSuiteBusinessCard) -> Bool {
        guard let session = store.session(serviceId: suiteCard.merchant.serviceId),
              let key = session.servicePublicKey, !key.isEmpty
        else { return false }
        return suiteCard.verify(publicKeyBase64URL: key, expectedFingerprint: session.fingerprint)
    }

    /// Cache order/progress cards received from the suite gateway (desk refresh or action reply).
    func cacheSuiteCards(_ cards: [PopopxSuiteBusinessCard]) {
        var changed = false
        for card in cards {
            if let record = suiteOrderRecord(card) {
                _ = store.upsertOrder(record)
                changed = true
            }
        }
        if changed { touch() }
    }

    func cacheSuiteCard(_ card: PopopxSuiteBusinessCard?) {
        guard let card else { return }
        cacheSuiteCards([card])
    }

    private func suiteOrderRecord(_ card: PopopxSuiteBusinessCard) -> PopopxBusinessOrderRecord? {
        guard let legacyType = PopopxBusinessCardType(rawValue: card.cardType.rawValue) else { return nil }
        switch card.cardType {
        case .orderSummary, .bookingSlot, .quoteApproval, .aiTaskProgress, .afterSalesTicket:
            break
        default:
            return nil
        }
        let title: String
        switch card.cardType {
        case .orderSummary:
            title = card.text("order_id") ?? card.text("title") ?? card.cardId
        default:
            title = card.text("title") ?? card.text("workflow_id") ?? card.cardId
        }
        let stateRaw = card.text("state") ?? ""
        return PopopxBusinessOrderRecord(
            id: "suite:\(card.merchant.serviceId):\(card.suiteLogicalKey)",
            type: legacyType,
            serviceId: card.merchant.serviceId,
            title: title,
            stateRaw: stateRaw,
            updatedAtMs: card.issuedAtMs
        )
    }

    func session(serviceId: String) -> PopopxBusinessSession? {
        store.session(serviceId: serviceId)
    }

    /// Whether this card is vouched for by the key pinned at join time. Bubbles ask this; the store
    /// is the only source of the fingerprint, never the card itself.
    func isVerified(card: PopopxBusinessCard) -> Bool {
        guard let session = store.session(serviceId: card.merchant.serviceId) else { return false }
        return PopopxBusinessSignature.verify(card: card, fingerprint: session.fingerprint)
    }

    // MARK: Answers

    func answerQuote(card: PopopxBusinessCard, approve: Bool) async -> AnswerOutcome {
        guard case let .quoteApproval(quote) = card.payload else { return .failed }
        return await sendDecision(
            card: card,
            decision: "quote:\(quote.quoteId):\(approve ? "approve" : "reject")",
            wire: PopopxBusinessUplink.quoteAnswer(quoteId: quote.quoteId, approve: approve)
        )
    }

    func chooseBookingSlot(card: PopopxBusinessCard, slotId: String) async -> AnswerOutcome {
        guard case let .bookingSlot(booking) = card.payload,
              booking.slots.contains(where: { $0.id == slotId })
        else { return .failed }
        return await sendDecision(
            card: card,
            decision: "booking:\(booking.bookingId):\(slotId)",
            wire: PopopxBusinessUplink.bookingChoice(bookingId: booking.bookingId, slotId: slotId)
        )
    }

    private func sendDecision(card: PopopxBusinessCard, decision: String, wire: String) async -> AnswerOutcome {
        guard let session = store.session(serviceId: card.merchant.serviceId),
              let contactId = session.contactId
        else { return .noSession }
        guard decisionsInFlight.insert(card.id).inserted else { return .failed }
        defer { decisionsInFlight.remove(card.id) }
        guard store.claimDecision(cardId: card.id, decision: decision) else { return .alreadyAnswered }
        let outcome = await PopopxEcoRouter.shared.sendCallback(payload: wire, toContactId: contactId)
        if case .sent = outcome { return .sent }
        store.releaseDecision(cardId: card.id)
        return .failed
    }

    // MARK: Revoke

    /// One-tap revoke. The local half runs synchronously and first; the receipt and the contact-chat
    /// teardown follow in a task, because the receipt needs the connection the teardown destroys.
    @discardableResult
    func revoke(serviceId: String) -> PopopxBusinessSession? {
        guard let removed = store.revoke(serviceId: serviceId) else { return nil }
        touch()
        log.info("business: revoked \(serviceId, privacy: .public), local record and caches destroyed")
        if removed.sessionToken != nil, removed.gateway != nil {
            Task { @MainActor in
                _ = await PopopxSuiteBusinessClient.shared.disconnect(session: removed)
                if let contactId = removed.contactId { await self.destroyChat(contactId: contactId) }
                self.touch()
            }
        } else if let contactId = removed.contactId {
            let pairwise = removed.pairwiseConnectionID
            Task { @MainActor in
                _ = await PopopxEcoRouter.shared.sendCallback(
                    payload: PopopxBusinessUplink.revocation(pairwiseConnectionId: pairwise),
                    toContactId: contactId
                )
                await self.destroyChat(contactId: contactId)
            }
        }
        return removed
    }

    /// Local-first revoke with the suite's server-side disconnect awaited, so the page can report the
    /// gateway's 200 (or a server refusal) honestly. The local destroy happened synchronously before any
    /// bytes left the device; a transport failure never keeps the local session alive.
    func revokeAndDisconnect(serviceId: String) async -> PopopxSuiteClientError? {
        guard let removed = store.revoke(serviceId: serviceId) else { return nil }
        touch()
        log.info("business: revoked \(serviceId, privacy: .public), local record and caches destroyed")
        if removed.sessionToken != nil, removed.gateway != nil {
            let outcome = await PopopxSuiteBusinessClient.shared.disconnect(session: removed)
            if let contactId = removed.contactId { await destroyChat(contactId: contactId) }
            touch()
            switch outcome {
            case .success:
                log.info("business: gateway disconnect for \(serviceId, privacy: .public) returned 200")
                return nil
            case let .failure(error):
                log.info("business: gateway disconnect for \(serviceId, privacy: .public) failed: \(error.code, privacy: .public)")
                return error
            }
        }
        if let contactId = removed.contactId {
            _ = await PopopxEcoRouter.shared.sendCallback(
                payload: PopopxBusinessUplink.revocation(pairwiseConnectionId: removed.pairwiseConnectionID),
                toContactId: contactId
            )
            await destroyChat(contactId: contactId)
            touch()
        }
        return nil
    }

    private func touch() {
        revision &+= 1
    }

    /// Destroys the pairwise connection (and the keys the chat core holds for it) by deleting the
    /// contact conversation, the same destructive path the chat list offers with `.full(notify:)`.
    private func destroyChat(contactId: Int64) async {
        guard let chat = ChatModel.shared.getContactChat(contactId) else { return }
        _ = await deleteContactChat(chat, chatDeleteMode: .full(notify: true))
    }
}
