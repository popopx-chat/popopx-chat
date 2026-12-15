//
//  PopopxSuiteBusinessCardView.swift
//  POPOPX (iOS)
//
//  Native renderer and action runner for the service-suite signed cards
//  (`popopx.business.card.v1`). Every card shown here passed the strict suite decoder: shape,
//  compliance (no external payment link) and Ed25519 verification against the key pinned at
//  redeem time. Actions run through `PopopxSuiteBusinessClient`; a video opens only through
//  `PopopxTicketURLResolver` + `PopopxTicketWebLauncher`, and only inside `/h5/` on the
//  connected gateway. There is no other way a URL leaves this file.
//

import CryptoKit
import SwiftUI

// MARK: - Copy

enum PopopxSuiteCopy {
    private static func key(_ value: String) -> String {
        NSLocalizedString(value, comment: "service suite card")
    }

    // Desk and identity
    static var serviceDesk: String { key("Service desk") }
    static var openService: String { key("Open service") }
    static var signedIdentity: String { key("Signed identity") }
    static var checkingIdentity: String { key("Checking signed identity…") }
    static var previewFailed: String { key("Could not load the public identity preview.") }
    static var industry: String { key("Industry") }
    static var certificationStatus: String { key("Certification status") }

    // Actions
    static var watchVideo: String { key("Watch video") }
    static var addToCart: String { key("Add to cart") }
    static var buyToUnlock: String { key("Buy to unlock") }
    static var confirmOrder: String { key("Confirm order") }
    static var cancelOrder: String { key("Cancel order") }
    static var bookSlot: String { key("Book a slot") }
    static var bookThisSlot: String { key("Book this slot") }
    static var browseCatalog: String { key("Browse catalog") }
    static var myServices: String { key("My services") }
    static var checkProgress: String { key("Check progress") }
    static var cancelRequest: String { key("Cancel request") }
    static var cancelAction: String { NSLocalizedString("Cancel", comment: "service suite action") }
    static var disconnectAction: String { NSLocalizedString("Disconnect", comment: "service suite action") }

    // Sections and empty states
    static var videoChannel: String { key("Video channel") }
    static var catalog: String { key("Catalog") }
    static var orders: String { key("Orders") }
    static var noCatalogItems: String { key("No catalog items yet.") }
    static var noVideos: String { key("No videos yet.") }
    static var videoLocked: String { key("Video locked") }
    static var loadingService: String { key("Loading service…") }
    static var refresh: String { key("Refresh") }
    static var noBookingSlots: String { key("No booking slots available.") }

    // Feedback
    static var orderPlaced: String { key("Order placed") }
    static var orderConfirmed: String { key("Order confirmed") }
    static var orderCancelled: String { key("Order cancelled") }
    static var actionFailed: String { key("Action failed") }
    static var videoPageFailed: String { key("Could not open the video page.") }
    static var addItemConfirm: String { key("Add this item to your order?") }
    static var afterSalesConfirm: String { key("Open an after-sales request?") }
    static var sessionExpired: String { key("Session expired. Reconnect to continue.") }
    static var gatewayUnreachable: String { key("The service gateway could not be reached.") }
    static var actionRefused: String { key("The service refused this action.") }
    static var cardUnverified: String { key("This card is not signed by the connected service.") }
    static var itemMissing: String { key("The linked item is missing.") }
    static var orderMissing: String { key("This order has no ID.") }
    static var actionUnsupported: String { key("This action is not supported.") }
    static var disconnectedWarning: String { key("Disconnected on this device; the service gateway did not confirm.") }
    static var disconnected: String { key("Disconnected") }
    static var afterSalesReason: String { key("After-sales requested from the app") }

    // Fulfillment and states
    static var physicalGoods: String { key("Physical goods") }
    static var digitalEntitlement: String { key("Digital entitlement") }
    static var localService: String { key("Local service") }
    static var aiCompute: String { key("AI compute") }
    static var awaitingConfirmation: String { key("Awaiting confirmation") }
    static var fulfilled: String { key("Fulfilled") }

    // MARK: Mapping

    static func spoken(_ card: PopopxSuiteBusinessCard) -> String {
        let title = card.text("title")
            ?? card.text("order_id")
            ?? card.text("video_id")
            ?? card.text("workflow_id")
            ?? card.merchant.displayName
        return "\(typeName(card.cardType))，\(card.merchant.displayName)，\(title)"
    }

    static func typeName(_ type: PopopxSuiteCardType) -> String {
        switch type {
        case .merchantProfile: return PopopxBusinessCopy.merchantProfile
        case .catalogItem: return PopopxBusinessCopy.catalogItem
        case .orderSummary: return PopopxBusinessCopy.orderSummary
        case .bookingSlot: return PopopxBusinessCopy.bookingSlot
        case .quoteApproval: return PopopxBusinessCopy.quoteApproval
        case .aiTaskProgress: return PopopxBusinessCopy.aiTaskProgress
        case .afterSalesTicket: return PopopxBusinessCopy.afterSalesTicket
        case .videoContent: return videoChannel
        }
    }

    static func fulfillmentName(_ raw: String?) -> String? {
        switch raw?.lowercased() {
        case "physical_goods": return physicalGoods
        case "digital_entitlement": return digitalEntitlement
        case "local_service": return localService
        case "ai_compute": return aiCompute
        default: return nil
        }
    }

    static func isDigital(_ raw: String?) -> Bool {
        let value = raw?.lowercased()
        return value == "digital_entitlement" || value == "ai_compute"
    }

    static func stateLabel(raw: String, type: PopopxSuiteCardType) -> String {
        let value = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        switch type {
        case .orderSummary:
            switch value {
            case "pending_confirmation": return awaitingConfirmation
            case "confirmed": return PopopxBusinessCopy.confirmed
            case "processing": return PopopxBusinessCopy.processing
            case "fulfilled": return fulfilled
            case "completed": return PopopxBusinessCopy.completed
            case "cancelled": return PopopxBusinessCopy.cancelled
            case "refunded": return PopopxBusinessCopy.refunded
            default: return raw
            }
        case .bookingSlot:
            switch value {
            case "proposed": return PopopxBusinessCopy.proposed
            case "approved": return PopopxBusinessCopy.confirmed
            case "confirmed": return PopopxBusinessCopy.confirmed
            case "cancelled": return PopopxBusinessCopy.cancelled
            default: return raw
            }
        case .quoteApproval:
            switch value {
            case "pending": return PopopxBusinessCopy.waitingForYou
            case "approved": return PopopxBusinessCopy.youApproved
            case "rejected": return PopopxBusinessCopy.youRejected
            case "expired": return PopopxBusinessCopy.quoteExpired
            default: return raw
            }
        case .aiTaskProgress:
            switch value {
            case "queued": return PopopxBusinessCopy.queued
            case "running": return PopopxBusinessCopy.running
            case "waiting_approval": return PopopxBusinessCopy.waitingApproval
            case "done": return PopopxBusinessCopy.done
            case "failed": return PopopxBusinessCopy.failed
            default: return raw
            }
        case .afterSalesTicket:
            switch value {
            case "open": return PopopxBusinessCopy.opened
            case "approved": return PopopxBusinessCopy.confirmed
            case "processing": return PopopxBusinessCopy.processing
            case "waiting_merchant": return PopopxBusinessCopy.waitingMerchant
            case "resolved": return PopopxBusinessCopy.resolved
            case "refund_pending": return PopopxBusinessCopy.refundPending
            case "refunded": return PopopxBusinessCopy.refunded
            case "closed": return PopopxBusinessCopy.closed
            case "cancelled": return PopopxBusinessCopy.cancelled
            default: return raw
            }
        default:
            return raw
        }
    }

    static func actionTitle(_ action: PopopxSuiteBusinessAction, card: PopopxSuiteBusinessCard) -> String {
        switch action.actionId {
        case "open_catalog": return browseCatalog
        case "my_services": return myServices
        case "watch_video": return watchVideo
        case "add_to_cart": return card.cardType == .videoContent ? buyToUnlock : addToCart
        case "confirm_order": return confirmOrder
        case "cancel_order": return cancelOrder
        case "book_slot": return card.cardType == .bookingSlot ? bookThisSlot : bookSlot
        case "request_after_sales", "start_after_sales": return PopopxBusinessCopy.afterSalesTicket
        case "cancel_ticket": return cancelRequest
        case "check_progress", "task_progress": return checkProgress
        case "approve": return NSLocalizedString("Approve", comment: "service suite action")
        case "decline": return PopopxBusinessCopy.reject
        case "cancel_booking": return PopopxBusinessCopy.cancelled
        default: return action.label
        }
    }

    static func actionSymbol(_ actionId: String) -> String {
        switch actionId {
        case "open_catalog": return "square.grid.2x2"
        case "my_services": return "person.crop.circle"
        case "watch_video": return "play.circle.fill"
        case "add_to_cart": return "cart.badge.plus"
        case "confirm_order": return "checkmark.circle"
        case "cancel_order": return "xmark.circle"
        case "book_slot": return "calendar"
        case "request_after_sales", "start_after_sales": return "wrench.and.screwdriver"
        case "cancel_ticket", "cancel_booking": return "xmark.circle"
        case "check_progress", "task_progress": return "arrow.clockwise"
        case "approve": return "checkmark"
        case "decline": return "xmark"
        default: return "chevron.right"
        }
    }

    static func message(for error: PopopxSuiteClientError) -> String {
        switch error {
        case .missingSession, .unauthorized:
            return sessionExpired
        case .invalidGateway, .gatewayUnavailable:
            return gatewayUnreachable
        case .cardRefused:
            return cardUnverified
        case let .gatewayRejected(code, _):
            if code == "video_locked" { return videoLocked }
            return actionRefused
        case .invalidEndpoint, .invalidResponse:
            return actionFailed
        }
    }

    // MARK: Value checks

    static func sessionVerified(_ session: PopopxBusinessSession?) -> Bool {
        guard let session,
              let key = session.servicePublicKey, !key.isEmpty,
              let keyData = PopopxBusinessSignature.decodeBase64URL(key), keyData.count == 32
        else { return false }
        let fingerprint = session.fingerprint.lowercased()
        guard PopopxBusinessSignature.isHexFingerprint(fingerprint) else { return false }
        let published = SHA256.hash(data: keyData).map { String(format: "%02x", $0) }.joined()
        return published == fingerprint
    }

    static func coverURL(_ raw: String?) -> URL? {
        guard let text = raw?.trimmingCharacters(in: .whitespacesAndNewlines),
              !text.isEmpty, text.count <= PopopxSuiteLimits.maximumCoverURLCharacters,
              !text.contains(where: { $0.isWhitespace }),
              let url = URL(string: text),
              let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https",
              let host = url.host, !host.isEmpty,
              url.user == nil, url.password == nil
        else { return nil }
        return url
    }

    static func durationText(milliseconds: Int64) -> String {
        let total = max(0, Int(milliseconds / 1000))
        let hours = total / 3600
        let minutes = (total % 3600) / 60
        let seconds = total % 60
        if hours > 0 {
            return String(format: "%d:%02d:%02d", hours, minutes, seconds)
        }
        return String(format: "%d:%02d", minutes, seconds)
    }

    static func priceText(minor: Int64, currency: String) -> String {
        PopopxBusinessCopy.priceText(Int(minor), currency: currency)
    }

    static func dateText(milliseconds: Int64) -> String {
        Date(timeIntervalSince1970: Double(milliseconds) / 1000)
            .formatted(date: .abbreviated, time: .shortened)
    }
}

// MARK: - Logical identity

extension PopopxSuiteBusinessCard {
    /// Stable identity across gateway re-signs (each fetch mints a fresh `card_id`).
    var suiteLogicalKey: String {
        switch cardType {
        case .orderSummary:
            return "order:" + (text("order_id") ?? cardId)
        case .videoContent:
            return "video:" + (text("video_id") ?? cardId)
        case .catalogItem:
            return "item:" + (text("item_id") ?? cardId)
        case .bookingSlot:
            if let slot = text("slot_id"), !slot.isEmpty { return "slot:" + slot }
            return "booking:" + (text("workflow_id") ?? cardId)
        case .quoteApproval:
            return "quote:" + (text("workflow_id") ?? cardId)
        case .aiTaskProgress:
            return "task:" + (text("task_id") ?? cardId)
        case .afterSalesTicket:
            return "ticket:" + (text("ticket_id") ?? cardId)
        case .merchantProfile:
            return "profile:" + merchant.serviceId
        }
    }
}

// MARK: - Action outcome

enum PopopxSuiteActionOutcome: Equatable {
    case orderPlaced(PopopxSuiteBusinessCard)
    case cardUpdated(PopopxSuiteBusinessCard)
    case slots([PopopxSuiteBusinessCard])
    case player(url: URL, title: String, updatedCard: PopopxSuiteBusinessCard?)
    case openDesk(serviceId: String)
    case message(String)
    case failed(String)
}

enum PopopxSuiteCardStatusPolicy {
    /// A refreshed card whose content differs from the local copy is newer remote state: the receipt
    /// of an earlier action ("Order confirmed") must not keep claiming that old state beside it. A
    /// re-signed copy of the same content (fresh `card_id`, `issued_at_ms` and signature) is not a
    /// state change and leaves the receipt in place.
    static func clearsStatusOnRemoteCardChange(
        from previous: PopopxSuiteBusinessCard,
        to updated: PopopxSuiteBusinessCard,
        busy: Bool
    ) -> Bool {
        !busy && !sameContent(previous, updated)
    }

    private static func sameContent(
        _ lhs: PopopxSuiteBusinessCard,
        _ rhs: PopopxSuiteBusinessCard
    ) -> Bool {
        lhs.cardType == rhs.cardType
            && lhs.merchant == rhs.merchant
            && lhs.fields == rhs.fields
            && lhs.actions == rhs.actions
    }
}

// MARK: - Action runner

@MainActor
enum PopopxSuiteCardActionRunner {
    static func run(
        action: PopopxSuiteBusinessAction,
        card: PopopxSuiteBusinessCard,
        session: PopopxBusinessSession,
        client: PopopxSuiteBusinessClient = .shared
    ) async -> PopopxSuiteActionOutcome {
        guard PopopxSuiteBusinessCard.endpointAllowed(action.endpoint) else {
            return .failed(PopopxSuiteCopy.actionUnsupported)
        }
        guard session.serviceId == card.merchant.serviceId else {
            return .failed(PopopxSuiteCopy.sessionExpired)
        }
        guard let key = session.servicePublicKey, !key.isEmpty,
              card.verify(publicKeyBase64URL: key, expectedFingerprint: session.fingerprint)
        else { return .failed(PopopxSuiteCopy.cardUnverified) }

        switch action.actionId {
        case "open_catalog", "my_services":
            return .openDesk(serviceId: session.serviceId)

        case "watch_video":
            let outcome = await client.perform(session: session, endpoint: action.endpoint)
            guard case let .success(result) = outcome else { return .failed(failure(outcome)) }
            let updated = result.card
            let player = result.tree.objectValue?["player_url"]?.stringValue
                ?? updated?.text("player_url")
                ?? card.text("player_url")
                ?? ""
            let videoId = card.text("video_id")
            guard let resolved = PopopxTicketURLResolver.resolve(
                playerURL: player,
                gateway: session.gateway ?? "",
                videoId: videoId
            ) else { return .failed(PopopxSuiteCopy.videoPageFailed) }
            let title = updated?.text("title") ?? card.text("title") ?? PopopxSuiteCopy.videoChannel
            return .player(url: resolved, title: title, updatedCard: updated)

        case "add_to_cart":
            let itemId = card.text("item_id")
                ?? (card.cardType == .videoContent ? card.text("required_item_id") : nil)
            guard let itemId, !itemId.isEmpty else { return .failed(PopopxSuiteCopy.itemMissing) }
            let payload = PopopxSuiteJSONValue.object([
                "items": .array([
                    .object(["item_id": .string(itemId), "quantity": .int(1)]),
                ]),
            ])
            let cartOutcome = await client.perform(session: session, endpoint: action.endpoint, payload: payload)
            guard case let .success(cartResult) = cartOutcome else { return .failed(failure(cartOutcome)) }
            guard let cartId = cartResult.tree.objectValue?["cart"]?.objectValue?["cart_id"]?.stringValue,
                  !cartId.isEmpty
            else { return .failed(PopopxSuiteCopy.actionFailed) }
            let orderOutcome = await client.perform(
                session: session,
                endpoint: "/api/v1/business/orders",
                payload: .object(["cart_id": .string(cartId)])
            )
            guard case let .success(orderResult) = orderOutcome else { return .failed(failure(orderOutcome)) }
            guard let orderCard = orderResult.card, orderCard.cardType == .orderSummary else {
                return .failed(PopopxSuiteCopy.actionFailed)
            }
            PopopxBusinessRouter.shared.cacheSuiteCard(orderCard)
            return .orderPlaced(orderCard)

        case "confirm_order", "cancel_order":
            guard let orderId = card.text("order_id"), !orderId.isEmpty else {
                return .failed(PopopxSuiteCopy.orderMissing)
            }
            let outcome = await client.perform(
                session: session,
                endpoint: action.endpoint,
                payload: .object(["order_id": .string(orderId)])
            )
            guard let updated = tryCard(outcome) else { return .failed(failure(outcome)) }
            PopopxBusinessRouter.shared.cacheSuiteCard(updated)
            return .cardUpdated(updated)

        case "book_slot":
            if card.cardType == .bookingSlot {
                guard let slotId = card.text("slot_id"), !slotId.isEmpty else {
                    return .failed(PopopxSuiteCopy.actionFailed)
                }
                let outcome = await client.perform(
                    session: session,
                    endpoint: action.endpoint,
                    payload: .object(["slot_id": .string(slotId)])
                )
                guard let updated = tryCard(outcome) else { return .failed(failure(outcome)) }
                PopopxBusinessRouter.shared.cacheSuiteCard(updated)
                return .cardUpdated(updated)
            }
            guard let itemId = card.text("item_id"), !itemId.isEmpty else {
                return .failed(PopopxSuiteCopy.itemMissing)
            }
            let outcome = await client.perform(
                session: session,
                endpoint: action.endpoint,
                queryItems: [URLQueryItem(name: "item_id", value: itemId)]
            )
            guard case let .success(result) = outcome else { return .failed(failure(outcome)) }
            guard !result.cards.isEmpty else { return .message(PopopxSuiteCopy.noBookingSlots) }
            PopopxBusinessRouter.shared.cacheSuiteCards(result.cards)
            return .slots(result.cards)

        case "request_after_sales", "start_after_sales":
            var body: [String: PopopxSuiteJSONValue] = [
                "kind": .string("refund"),
                "reason": .string(PopopxSuiteCopy.afterSalesReason),
            ]
            if let orderId = card.text("order_id"), !orderId.isEmpty {
                body["order_id"] = .string(orderId)
            }
            let outcome = await client.perform(
                session: session,
                endpoint: action.endpoint,
                payload: .object(body)
            )
            guard case let .success(result) = outcome else { return .failed(failure(outcome)) }
            guard let updated = result.card else {
                return .message(result.message ?? PopopxSuiteCopy.actionFailed)
            }
            PopopxBusinessRouter.shared.cacheSuiteCard(updated)
            return .cardUpdated(updated)

        case "cancel_ticket":
            guard let ticketId = card.text("ticket_id"), !ticketId.isEmpty else {
                return .failed(PopopxSuiteCopy.actionFailed)
            }
            let outcome = await client.perform(
                session: session,
                endpoint: action.endpoint,
                payload: .object(["ticket_id": .string(ticketId)])
            )
            guard let updated = tryCard(outcome) else { return .failed(failure(outcome)) }
            PopopxBusinessRouter.shared.cacheSuiteCard(updated)
            return .cardUpdated(updated)

        case "check_progress":
            guard let ticketId = card.text("ticket_id"), !ticketId.isEmpty else {
                return .failed(PopopxSuiteCopy.actionFailed)
            }
            let outcome = await client.perform(
                session: session,
                endpoint: action.endpoint,
                queryItems: [URLQueryItem(name: "ticket_id", value: ticketId)]
            )
            guard let updated = tryCard(outcome) else { return .failed(failure(outcome)) }
            PopopxBusinessRouter.shared.cacheSuiteCard(updated)
            return .cardUpdated(updated)

        case "task_progress":
            guard let taskId = card.text("task_id"), !taskId.isEmpty else {
                return .failed(PopopxSuiteCopy.actionFailed)
            }
            let outcome = await client.perform(
                session: session,
                endpoint: action.endpoint,
                queryItems: [URLQueryItem(name: "task_id", value: taskId)]
            )
            guard let updated = tryCard(outcome) else { return .failed(failure(outcome)) }
            PopopxBusinessRouter.shared.cacheSuiteCard(updated)
            return .cardUpdated(updated)

        case "approve", "decline":
            guard let workflowId = card.text("workflow_id"), !workflowId.isEmpty else {
                return .failed(PopopxSuiteCopy.actionFailed)
            }
            let outcome = await client.perform(
                session: session,
                endpoint: action.endpoint,
                payload: .object([
                    "workflow_id": .string(workflowId),
                    "approve": .bool(action.actionId == "approve"),
                ])
            )
            guard let updated = tryCard(outcome) else { return .failed(failure(outcome)) }
            PopopxBusinessRouter.shared.cacheSuiteCard(updated)
            return .cardUpdated(updated)

        case "cancel_booking":
            guard let workflowId = card.text("workflow_id"), !workflowId.isEmpty else {
                return .failed(PopopxSuiteCopy.actionFailed)
            }
            let outcome = await client.perform(
                session: session,
                endpoint: action.endpoint,
                payload: .object(["workflow_id": .string(workflowId)])
            )
            guard let updated = tryCard(outcome) else { return .failed(failure(outcome)) }
            PopopxBusinessRouter.shared.cacheSuiteCard(updated)
            return .cardUpdated(updated)

        default:
            return .failed(PopopxSuiteCopy.actionUnsupported)
        }
    }

    private static func tryCard(_ outcome: Result<PopopxSuiteActionResult, PopopxSuiteClientError>) -> PopopxSuiteBusinessCard? {
        guard case let .success(result) = outcome else { return nil }
        return result.card
    }

    private static func failure(_ outcome: Result<PopopxSuiteActionResult, PopopxSuiteClientError>) -> String {
        guard case let .failure(error) = outcome else { return PopopxSuiteCopy.actionFailed }
        return PopopxSuiteCopy.message(for: error)
    }
}

// MARK: - Interactive card

enum PopopxSuiteCardProduced: Equatable {
    case orderPlaced(PopopxSuiteBusinessCard)
    case slots([PopopxSuiteBusinessCard])
    case cardChanged(PopopxSuiteBusinessCard)
    case openDesk(String)
}

struct PopopxSuiteBusinessCardBubble: View {
    let card: PopopxSuiteBusinessCard
    let incoming: Bool
    let contactId: Int64

    @State private var router = PopopxBusinessRouter.shared
    @State private var session: PopopxBusinessSession?
    @State private var verified = false
    @State private var produced: [PopopxSuiteBusinessCard] = []
    @State private var deskServiceId: String?

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            PopopxSuiteInteractiveCard(
                card: card,
                session: verified ? session : nil,
                verified: verified,
                trust: trust,
                onProduced: handle
            )
            ForEach(produced, id: \.suiteLogicalKey) { item in
                PopopxSuiteInteractiveCard(
                    card: item,
                    session: verified ? session : nil,
                    verified: verified,
                    trust: trust,
                    onProduced: handle
                )
            }
        }
        .task(id: "\(card.cardId)-\(router.revision)") {
            session = router.session(serviceId: card.merchant.serviceId)
            verified = router.isVerified(suiteCard: card)
        }
        .sheet(item: Binding(
            get: { deskServiceId.map(PopopxBusinessDeskTarget.init(serviceId:)) },
            set: { target in if target == nil { deskServiceId = nil } }
        )) { target in
            PopopxBusinessDeskView(serviceId: target.serviceId)
        }
    }

    private var trust: PopopxBusinessOperator? {
        guard let session else { return nil }
        return PopopxBusinessOperator(rawValue: session.operatorRaw)
            ?? PopopxBusinessOperator(rawValue: session.trustLevel ?? "")
    }

    private func handle(_ event: PopopxSuiteCardProduced) {
        switch event {
        case let .orderPlaced(orderCard):
            appendProduced(orderCard)
        case let .slots(cards):
            for card in cards { appendProduced(card) }
        case let .cardChanged(updated):
            if let index = produced.firstIndex(where: {
                $0.cardId == updated.cardId || $0.suiteLogicalKey == updated.suiteLogicalKey
            }) {
                produced[index] = updated
            } else if updated.suiteLogicalKey != card.suiteLogicalKey {
                produced.append(updated)
            }
        case let .openDesk(serviceId):
            deskServiceId = serviceId
        }
    }

    private func appendProduced(_ card: PopopxSuiteBusinessCard) {
        if let index = produced.firstIndex(where: { $0.suiteLogicalKey == card.suiteLogicalKey }) {
            produced[index] = card
        } else {
            produced.append(card)
        }
    }
}

struct PopopxSuiteInteractiveCard: View {
    let card: PopopxSuiteBusinessCard
    let session: PopopxBusinessSession?
    let verified: Bool
    let trust: PopopxBusinessOperator?
    let onProduced: (PopopxSuiteCardProduced) -> Void

    @State private var currentCard: PopopxSuiteBusinessCard
    @State private var busyActionId: String?
    @State private var statusMessage: String?
    @State private var statusIsError = false
    @State private var pendingAction: PopopxSuiteBusinessAction?

    init(
        card: PopopxSuiteBusinessCard,
        session: PopopxBusinessSession?,
        verified: Bool,
        trust: PopopxBusinessOperator?,
        onProduced: @escaping (PopopxSuiteCardProduced) -> Void
    ) {
        self.card = card
        self.session = session
        self.verified = verified
        self.trust = trust
        self.onProduced = onProduced
        _currentCard = State(initialValue: card)
    }

    var body: some View {
        PopopxSuiteCardPanel(
            card: currentCard,
            verified: verified,
            trust: trust,
            busyActionId: busyActionId,
            actionsEnabled: verified && session != nil && busyActionId == nil,
            statusMessage: statusMessage,
            statusIsError: statusIsError,
            onAction: tapped
        )
        .onChange(of: card) { _, newValue in
            guard PopopxSuiteCardStatusPolicy.clearsStatusOnRemoteCardChange(
                from: currentCard,
                to: newValue,
                busy: busyActionId != nil
            ) else { return }
            currentCard = newValue
            statusMessage = nil
            statusIsError = false
        }
        .confirmationDialog(
            confirmationTitle,
            isPresented: Binding(
                get: { pendingAction != nil },
                set: { if !$0 { pendingAction = nil } }
            ),
            titleVisibility: .visible
        ) {
            if let action = pendingAction {
                Button(
                    PopopxSuiteCopy.actionTitle(action, card: currentCard),
                    role: isDestructive(action) ? .destructive : nil
                ) {
                    pendingAction = nil
                    Task { @MainActor in await execute(action) }
                }
            }
            Button(PopopxSuiteCopy.cancelAction, role: .cancel) {
                pendingAction = nil
            }
        }
    }

    private var confirmationTitle: String {
        guard let action = pendingAction else { return "" }
        switch action.actionId {
        case "add_to_cart": return PopopxSuiteCopy.addItemConfirm
        case "request_after_sales", "start_after_sales": return PopopxSuiteCopy.afterSalesConfirm
        default: return PopopxSuiteCopy.actionTitle(action, card: currentCard)
        }
    }

    private func isDestructive(_ action: PopopxSuiteBusinessAction) -> Bool {
        action.actionId == "cancel_order" || action.actionId == "cancel_ticket"
            || action.actionId == "cancel_booking" || action.actionId == "decline"
    }

    private func tapped(_ action: PopopxSuiteBusinessAction) {
        guard verified, session != nil, busyActionId == nil else { return }
        if action.actionId == "open_catalog" || action.actionId == "my_services" {
            onProduced(.openDesk(currentCard.merchant.serviceId))
            return
        }
        if action.requiresConfirmation
            || action.actionId == "request_after_sales"
            || action.actionId == "start_after_sales" {
            pendingAction = action
            return
        }
        Task { @MainActor in await execute(action) }
    }

    @MainActor
    private func execute(_ action: PopopxSuiteBusinessAction) async {
        guard let session else {
            statusIsError = true
            statusMessage = PopopxSuiteCopy.sessionExpired
            return
        }
        busyActionId = action.actionId
        statusMessage = nil
        let outcome = await PopopxSuiteCardActionRunner.run(
            action: action,
            card: currentCard,
            session: session
        )
        busyActionId = nil
        switch outcome {
        case let .orderPlaced(orderCard):
            statusIsError = false
            statusMessage = PopopxSuiteCopy.orderPlaced
            onProduced(.orderPlaced(orderCard))
        case let .cardUpdated(updated):
            currentCard = updated
            statusIsError = false
            switch action.actionId {
            case "confirm_order": statusMessage = PopopxSuiteCopy.orderConfirmed
            case "cancel_order": statusMessage = PopopxSuiteCopy.orderCancelled
            default: statusMessage = nil
            }
            onProduced(.cardChanged(updated))
        case let .slots(cards):
            statusIsError = false
            statusMessage = nil
            onProduced(.slots(cards))
        case let .player(url, title, updated):
            if let updated {
                currentCard = updated
                onProduced(.cardChanged(updated))
            }
            statusIsError = false
            statusMessage = nil
            if !PopopxTicketWebLauncher.shared.present(resolvedURL: url, title: title) {
                statusIsError = true
                statusMessage = PopopxSuiteCopy.videoPageFailed
            }
        case let .openDesk(serviceId):
            onProduced(.openDesk(serviceId))
        case let .message(text):
            statusIsError = false
            statusMessage = text
        case let .failed(text):
            statusIsError = true
            statusMessage = text
        }
    }
}

// MARK: - Card chrome and body

struct PopopxSuiteCardPanel: View {
    let card: PopopxSuiteBusinessCard
    let verified: Bool
    let trust: PopopxBusinessOperator?
    let busyActionId: String?
    let actionsEnabled: Bool
    let statusMessage: String?
    let statusIsError: Bool
    let onAction: (PopopxSuiteBusinessAction) -> Void

    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            header
            PopopxSuiteCardBody(card: card)
            if !card.actions.isEmpty {
                if verified {
                    VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                        ForEach(card.actions) { action in
                            PopopxButton(
                                PopopxSuiteCopy.actionTitle(action, card: card),
                                systemImage: PopopxSuiteCopy.actionSymbol(action.actionId),
                                role: actionRole(action),
                                fullWidth: true,
                                isLoading: busyActionId == action.actionId
                            ) {
                                onAction(action)
                            }
                            .disabled(!actionsEnabled || (busyActionId != nil && busyActionId != action.actionId))
                            .accessibilityIdentifier("popopx.suite.action.\(action.actionId)")
                        }
                    }
                } else {
                    notice(PopopxSuiteCopy.cardUnverified, error: true)
                }
            }
            if let statusMessage, !statusMessage.isEmpty {
                notice(statusMessage, error: statusIsError)
                    .accessibilityIdentifier("popopx.suite.status")
            }
        }
        .padding(PopopxMetrics.spaceM)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard)
                .strokeBorder(PopopxPalette.separator, lineWidth: PopopxMetrics.hairline)
        )
        .popopxCardElevation(colorScheme: colorScheme)
        .popopxAnimation(PopopxSpring.fluid, value: card.cardId, reduceMotion: reduceMotion)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("popopx.suite.card.\(card.cardId)")
    }

    private var header: some View {
        HStack(alignment: .top, spacing: PopopxMetrics.spaceS) {
            Image(systemName: "storefront.fill")
                .font(PopopxType.emphasis)
                .foregroundStyle(PopopxIconTint.brand.ink)
                .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
                .background(PopopxIconTint.brand.fill, in: .rect(cornerRadius: PopopxMetrics.radiusChip))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                Text(verbatim: card.merchant.displayName)
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
                HStack(spacing: PopopxMetrics.spaceXS) {
                    Text(verbatim: PopopxSuiteCopy.typeName(card.cardType))
                        .font(PopopxType.microTag)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                    PopopxBusinessTrustBadge(
                        operatorValue: verified ? trust : nil,
                        verified: verified
                    )
                }
            }
            Spacer(minLength: PopopxMetrics.spaceS)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: spoken))
    }

    private var spoken: String {
        var pieces = [
            PopopxBusinessCopy.spokenPrefix,
            PopopxSuiteCopy.typeName(card.cardType),
            card.merchant.displayName,
        ]
        switch card.cardType {
        case .catalogItem, .videoContent:
            if let title = card.text("title") { pieces.append(title) }
            if let minor = card.int("price_minor"), let currency = card.text("currency") {
                pieces.append(PopopxSuiteCopy.priceText(minor: minor, currency: currency))
            }
        case .orderSummary:
            if let id = card.text("order_id") { pieces.append(id) }
            if let state = card.text("state") {
                pieces.append(PopopxSuiteCopy.stateLabel(raw: state, type: card.cardType))
            }
        default:
            if let text = card.text("title") ?? card.text("description") { pieces.append(text) }
        }
        return pieces.joined(separator: "，")
    }

    private func actionRole(_ action: PopopxSuiteBusinessAction) -> PopopxButtonRole {
        switch action.actionId {
        case "watch_video", "add_to_cart", "confirm_order", "book_slot", "open_catalog",
             "my_services", "approve", "check_progress", "task_progress":
            return .primary
        default:
            return .secondary
        }
    }

    private func notice(_ text: String, error: Bool) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
            Image(systemName: error ? "exclamationmark.triangle.fill" : "checkmark.circle.fill")
                .font(PopopxType.microTag)
                .foregroundStyle(error ? PopopxPalette.dangerInk : PopopxPalette.successInk)
                .accessibilityHidden(true)
            Text(verbatim: text)
                .font(PopopxType.caption)
                .foregroundStyle(error ? PopopxPalette.dangerInk : PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)
        }
    }
}

struct PopopxSuiteCardBody: View {
    let card: PopopxSuiteBusinessCard

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            switch card.cardType {
            case .merchantProfile:
                profileBody
            case .catalogItem:
                catalogBody
            case .videoContent:
                videoBody
            case .orderSummary:
                orderBody
            case .bookingSlot:
                bookingBody
            case .quoteApproval:
                quoteBody
            case .aiTaskProgress:
                aiTaskBody
            case .afterSalesTicket:
                afterSalesBody
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    // MARK: Merchant profile

    @ViewBuilder private var profileBody: some View {
        if let welcome = card.welcomeMessage, !welcome.isEmpty {
            Text(verbatim: welcome)
                .font(PopopxType.emphasis)
                .foregroundStyle(PopopxPalette.label)
                .fixedSize(horizontal: false, vertical: true)
        }
        if let description = card.descriptionText, !description.isEmpty {
            Text(verbatim: description)
                .font(PopopxType.secondary)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        if let industry = card.industry, !industry.isEmpty {
            factRow(label: PopopxSuiteCopy.industry, value: industry)
        }
        if let certification = card.certificationStatus, !certification.isEmpty {
            factRow(label: PopopxSuiteCopy.certificationStatus, value: certification)
        }
    }

    // MARK: Catalog item

    @ViewBuilder private var catalogBody: some View {
        if let title = card.text("title"), !title.isEmpty {
            Text(verbatim: title)
                .font(PopopxType.emphasis)
                .foregroundStyle(PopopxPalette.label)
                .fixedSize(horizontal: false, vertical: true)
        }
        if let description = card.descriptionText, !description.isEmpty {
            Text(verbatim: description)
                .font(PopopxType.secondary)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        priceAndFulfillmentRow
        if let raw = card.text("fulfillment_type"), PopopxSuiteCopy.isDigital(raw) {
            Text(verbatim: PopopxBusinessCopy.entitlementOnly)
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        if let inventory = card.int("inventory") {
            Text(verbatim: inventory > 0 ? PopopxBusinessCopy.inStock : PopopxBusinessCopy.outOfStock)
                .font(PopopxType.caption)
                .foregroundStyle(inventory > 0 ? PopopxPalette.successInk : PopopxPalette.dangerInk)
        }
    }

    private var priceAndFulfillmentRow: some View {
        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
            if let minor = card.int("price_minor"), let currency = card.text("currency") {
                Text(verbatim: PopopxSuiteCopy.priceText(minor: minor, currency: currency))
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
            }
            Spacer(minLength: PopopxMetrics.spaceXS)
            if let fulfillment = PopopxSuiteCopy.fulfillmentName(card.text("fulfillment_type")) {
                Text(verbatim: fulfillment)
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .padding(.horizontal, PopopxMetrics.spaceXS)
                    .padding(.vertical, PopopxMetrics.space2XS)
                    .background(PopopxPalette.base, in: .rect(cornerRadius: PopopxMetrics.radiusChip))
            }
        }
    }

    // MARK: Video content

    @ViewBuilder private var videoBody: some View {
        cover
        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
            if let title = card.text("title"), !title.isEmpty {
                Text(verbatim: title)
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
            }
            Spacer(minLength: PopopxMetrics.spaceXS)
            if card.bool("locked") == true {
                Label {
                    Text(verbatim: PopopxSuiteCopy.videoLocked)
                        .font(PopopxType.microTag)
                } icon: {
                    Image(systemName: "lock.fill")
                        .font(PopopxType.microTag)
                }
                .foregroundStyle(PopopxPalette.labelSecondary)
                .padding(.horizontal, PopopxMetrics.spaceXS)
                .padding(.vertical, PopopxMetrics.space2XS)
                .background(PopopxPalette.base, in: .rect(cornerRadius: PopopxMetrics.radiusChip))
            }
        }
        if let description = card.descriptionText, !description.isEmpty {
            Text(verbatim: description)
                .font(PopopxType.secondary)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        if let duration = card.int("duration_ms"), duration > 0 {
            Label {
                Text(verbatim: PopopxSuiteCopy.durationText(milliseconds: duration))
                    .font(PopopxType.metric)
            } icon: {
                Image(systemName: "clock")
                    .font(PopopxType.microTag)
            }
            .foregroundStyle(PopopxPalette.labelSecondary)
        }
    }

    private var cover: some View {
        let url = PopopxSuiteCopy.coverURL(card.text("cover_url"))
        return Color.clear
            .aspectRatio(16.0 / 9.0, contentMode: .fit)
            .overlay {
                if let url {
                    AsyncImage(url: url) { phase in
                        switch phase {
                        case let .success(image):
                            image.resizable().scaledToFill()
                        default:
                            coverPlaceholder
                        }
                    }
                } else {
                    coverPlaceholder
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl, style: .continuous)
                    .strokeBorder(PopopxPalette.separator, lineWidth: PopopxMetrics.hairline)
            )
            .accessibilityHidden(true)
    }

    private var coverPlaceholder: some View {
        LinearGradient(
            colors: [PopopxPalette.brand.opacity(0.35), PopopxPalette.cardHigh],
            startPoint: .topLeading,
            endPoint: .bottomTrailing
        )
        .overlay {
            Image(systemName: "play.circle.fill")
                .font(.system(size: 36, weight: .semibold))
                .foregroundStyle(PopopxPalette.onBrand)
                .shadow(color: PopopxPalette.cardShadow, radius: 4, y: 2)
        }
    }

    // MARK: Order summary

    @ViewBuilder private var orderBody: some View {
        if let orderId = card.text("order_id"), !orderId.isEmpty {
            HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
                Text(verbatim: orderId)
                    .font(PopopxType.metric)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .lineLimit(1)
                    .truncationMode(.middle)
                Spacer(minLength: PopopxMetrics.spaceXS)
                if let state = card.text("state"), !state.isEmpty {
                    PopopxBusinessStateChip(text: PopopxSuiteCopy.stateLabel(raw: state, type: .orderSummary))
                }
            }
        }
        if let items = card.array("items"), !items.isEmpty {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                ForEach(Array(items.enumerated()), id: \.offset) { _, value in
                    if let line = value.objectValue {
                        orderLine(line)
                    }
                }
            }
            .padding(PopopxMetrics.spaceS)
            .background(PopopxPalette.base, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
        }
        if let total = card.int("total_minor"), let currency = card.text("currency") {
            HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
                Text(verbatim: PopopxBusinessCopy.total)
                    .font(PopopxType.meta)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                Spacer(minLength: PopopxMetrics.spaceXS)
                Text(verbatim: PopopxSuiteCopy.priceText(minor: total, currency: currency))
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
            }
        }
    }

    private func orderLine(_ line: [String: PopopxSuiteJSONValue]) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
            VStack(alignment: .leading, spacing: 2) {
                Text(verbatim: line["title"]?.stringValue ?? line["item_id"]?.stringValue ?? "")
                    .font(PopopxType.meta)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
                if let quantity = line["quantity"]?.intValue, quantity > 1 {
                    Text(verbatim: "×\(quantity)")
                        .font(PopopxType.metric)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                }
            }
            Spacer(minLength: PopopxMetrics.spaceXS)
            if let minor = line["line_total_minor"]?.intValue ?? line["unit_price_minor"]?.intValue,
               let currency = card.text("currency") {
                Text(verbatim: PopopxSuiteCopy.priceText(minor: minor, currency: currency))
                    .font(PopopxType.metric)
                    .foregroundStyle(PopopxPalette.labelSecondary)
            }
        }
    }

    // MARK: Booking slot

    @ViewBuilder private var bookingBody: some View {
        if let state = card.text("state"), !state.isEmpty {
            PopopxBusinessStateChip(text: PopopxSuiteCopy.stateLabel(raw: state, type: .bookingSlot))
        }
        if let starts = card.int("starts_at_ms"), let ends = card.int("ends_at_ms") {
            Label {
                Text(verbatim: bookingRange(starts: starts, ends: ends))
                    .font(PopopxType.secondary)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
            } icon: {
                Image(systemName: "calendar")
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxIconTint.brand.ink)
            }
        }
        if let remaining = card.int("remaining"), let capacity = card.int("capacity"), capacity > 0 {
            Text(verbatim: "\(remaining)/\(capacity)")
                .font(PopopxType.metric)
                .foregroundStyle(remaining > 0 ? PopopxPalette.labelSecondary : PopopxPalette.dangerInk)
        }
    }

    private func bookingRange(starts: Int64, ends: Int64) -> String {
        let start = Date(timeIntervalSince1970: Double(starts) / 1000)
        let end = Date(timeIntervalSince1970: Double(ends) / 1000)
        return "\(start.formatted(date: .abbreviated, time: .shortened)) – \(end.formatted(date: .omitted, time: .shortened))"
    }

    // MARK: Quote approval

    @ViewBuilder private var quoteBody: some View {
        if let state = card.text("state"), !state.isEmpty {
            PopopxBusinessStateChip(text: PopopxSuiteCopy.stateLabel(raw: state, type: .quoteApproval))
        }
        if let detail = card.object("detail") {
            if let title = detail["title"]?.stringValue, !title.isEmpty {
                Text(verbatim: title)
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if let note = detail["note"]?.stringValue, !note.isEmpty {
                Text(verbatim: note)
                    .font(PopopxType.secondary)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if let minor = detail["amount_minor"]?.intValue,
               let currency = detail["currency"]?.stringValue {
                Text(verbatim: PopopxSuiteCopy.priceText(minor: minor, currency: currency))
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
            }
        }
        if let expires = card.int("expires_at_ms"), expires > 0 {
            Text(verbatim: String(
                format: PopopxBusinessCopy.validUntilFormat,
                PopopxSuiteCopy.dateText(milliseconds: expires)
            ))
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
        }
    }

    // MARK: AI task progress

    @ViewBuilder private var aiTaskBody: some View {
        if let state = card.text("state"), !state.isEmpty {
            PopopxBusinessStateChip(text: PopopxSuiteCopy.stateLabel(raw: state, type: .aiTaskProgress))
        }
        if let prompt = card.text("prompt"), !prompt.isEmpty {
            Text(verbatim: prompt)
                .font(PopopxType.secondary)
                .foregroundStyle(PopopxPalette.label)
                .fixedSize(horizontal: false, vertical: true)
        }
        if let progress = card.int("progress") {
            Text(verbatim: "\(progress)%")
                .font(PopopxType.metric)
                .foregroundStyle(PopopxPalette.labelSecondary)
        }
        if let result = card.text("result"), !result.isEmpty {
            Text(verbatim: result)
                .font(PopopxType.secondary)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    // MARK: After-sales ticket

    @ViewBuilder private var afterSalesBody: some View {
        if let state = card.text("state"), !state.isEmpty {
            PopopxBusinessStateChip(text: PopopxSuiteCopy.stateLabel(raw: state, type: .afterSalesTicket))
        }
        if let ticketId = card.text("ticket_id"), !ticketId.isEmpty {
            Text(verbatim: ticketId)
                .font(PopopxType.metric)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .lineLimit(1)
                .truncationMode(.middle)
        }
        if let reason = card.text("reason"), !reason.isEmpty {
            Text(verbatim: reason)
                .font(PopopxType.secondary)
                .foregroundStyle(PopopxPalette.label)
                .fixedSize(horizontal: false, vertical: true)
        }
        if let resolution = card.text("resolution"), !resolution.isEmpty {
            Text(verbatim: resolution)
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    // MARK: Shared

    private func factRow(label: String, value: String) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
            Text(verbatim: label)
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
            Spacer(minLength: PopopxMetrics.spaceXS)
            Text(verbatim: value)
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.label)
                .multilineTextAlignment(.trailing)
                .fixedSize(horizontal: false, vertical: true)
        }
    }
}
