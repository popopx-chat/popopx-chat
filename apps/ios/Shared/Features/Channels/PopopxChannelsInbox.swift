//  PopopxChannelsInbox.swift
//
//  The receiving and sending seams between Channels and the rest of the app:
//
//  * two manifest receivers — the `channels.json` artifact that rides beside the bonded Mac's
//    discover feed, and a `CHANNEL_MANIFEST` PPXSYNC1 frame — both end in
//    `PopopxChannelsStore.ingest`, so there is one verifier, not two;
//  * the marker frames (`CHAN_LIKE_V1` / `CHAN_TIP_V1` / `CHAN_WORK_V1` /
//    `CHAN_UNLOCK_REQ_V1`) that travel as ordinary `::popopx_sys::` text messages over the
//    existing end-to-end encrypted chat — the same pipe, not a new protocol;
//  * the unlock machine (compute credits by default; a user-configured BTCPay gateway only when
//    the fan turned it on) and its key exchange with the creator node;
//  * the comment lane, which is deliberately a plain readable chat message: a comment the
//    creator cannot read in a normal conversation is not a comment.
//
//  ⚠️ Xcode project integration: hand-wired into the POPOPX (iOS) target, four insertions.

import CryptoKit
import Foundation
import POPOPXChat
import os

// MARK: - HTTP clients

/// Fetches one epoch's key envelope from the creator's base URL. The request is the signed
/// unlock frame itself (`?req=<token>`), so the node can decide whether this fan may have the key
/// without any session state of its own; the response's signature is checked against the
/// manifest's pinned identity before anything is stored.
final class PopopxChannelsKeyClient {
    private let session: URLSession
    private let log = Logger(subsystem: "com.popopxchat.popopx", category: "channels")

    init(session: URLSession? = nil) {
        if let session {
            self.session = session
        } else {
            let configuration = URLSessionConfiguration.ephemeral
            configuration.timeoutIntervalForRequest = 20
            configuration.timeoutIntervalForResource = 60
            self.session = URLSession(configuration: configuration)
        }
    }

    func fetchKey(manifest: PopopxChannelsManifest, epoch: Int, requestToken: String) async throws
        -> PopopxChannelsKeyEnvelope {
        guard let base = PopopxChannelSources.normalized(manifest.body.baseURL) else {
            throw PopopxChannelsError.keyUnavailable
        }
        let url = base
            .appendingPathComponent("channels")
            .appendingPathComponent(manifest.body.channelId)
            .appendingPathComponent("key")
            .appendingPathComponent(String(epoch))
        guard var components = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
            throw PopopxChannelsError.keyUnavailable
        }
        components.queryItems = [URLQueryItem(name: "req", value: requestToken)]
        guard let finalURL = components.url else { throw PopopxChannelsError.keyUnavailable }
        var request = URLRequest(url: finalURL)
        request.httpMethod = "GET"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        let (data, response) = try await session.data(for: request)
        guard let http = response as? HTTPURLResponse, http.statusCode == 200,
              data.count <= PopopxChannelsLimits.maximumUpdateBytes
        else { throw PopopxChannelsError.keyUnavailable }
        guard let envelope = try? JSONDecoder().decode(PopopxChannelsKeyEnvelope.self, from: data) else {
            throw PopopxChannelsError.keyUnavailable
        }
        log.info("channels: key envelope received for epoch \(epoch, privacy: .public)")
        return envelope
    }
}

/// The BTCPay-side order contract, deliberately small and host-agnostic:
///
///   POST {gateway}/api/v1/channels/order
///        {"channelId","amountSats","buyerPublicKey","nonce"}
///     →  {"nonce","invoiceURL","paid"?,"receipt"?}
///   GET  {gateway}/api/v1/channels/order/{nonce}
///     →  {"nonce","paid","receipt"?,"unlockSeconds"?}
///
/// No gateway is compiled in; the fan types the URL in Channels settings and flips the switch
/// (default off), which is also the App Store posture: compute credits stay the default path,
/// and bitcoin appears only when the fan configured their own gateway.
final class PopopxChannelsOrderClient {
    private let session: URLSession

    struct OrderRequest: Codable {
        var channelId: String
        var amountSats: Int64
        var buyerPublicKey: String
        var nonce: String
    }

    struct OrderResponse: Codable {
        var nonce: String
        var invoiceURL: String
        var paid: Bool?
        var receipt: String?
        var unlockSeconds: Int?
    }

    init(session: URLSession? = nil) {
        if let session {
            self.session = session
        } else {
            let configuration = URLSessionConfiguration.ephemeral
            configuration.timeoutIntervalForRequest = 20
            configuration.timeoutIntervalForResource = 60
            self.session = URLSession(configuration: configuration)
        }
    }

    private func endpoint(_ base: URL, nonce: String?) -> URL {
        var url = base.appendingPathComponent("api").appendingPathComponent("v1")
            .appendingPathComponent("channels").appendingPathComponent("order")
        if let nonce {
            url = url.appendingPathComponent(nonce)
        }
        return url
    }

    func create(base: URL, request value: OrderRequest) async throws -> OrderResponse {
        var request = URLRequest(url: endpoint(base, nonce: nil))
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try JSONEncoder().encode(value)
        return try await send(request)
    }

    func status(base: URL, nonce: String) async throws -> OrderResponse {
        var request = URLRequest(url: endpoint(base, nonce: nonce))
        request.httpMethod = "GET"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        return try await send(request)
    }

    private func send(_ request: URLRequest) async throws -> OrderResponse {
        let (data, response) = try await session.data(for: request)
        guard let http = response as? HTTPURLResponse, http.statusCode == 200 else {
            throw PopopxChannelsError.orderRejected
        }
        guard let decoded = try? JSONDecoder().decode(OrderResponse.self, from: data) else {
            throw PopopxChannelsError.orderRejected
        }
        guard let invoice = PopopxChannelSources.normalized(decoded.invoiceURL) else {
            throw PopopxChannelsError.orderRejected
        }
        var sanitized = decoded
        sanitized.invoiceURL = invoice.absoluteString
        return sanitized
    }
}

// MARK: - Inbox

@MainActor
final class PopopxChannelsInbox {
    static let shared = PopopxChannelsInbox()

    static let unlockWindowsSeconds = 30 * 86_400

    private let store = PopopxChannelsStore.shared
    private let keyClient = PopopxChannelsKeyClient()
    private let orderClient = PopopxChannelsOrderClient()
    private let log = Logger(subsystem: "com.popopxchat.popopx", category: "channels")

    private init() {}

    // MARK: Manifest reception

    /// The `channels.json` artifact delivered over the bonded Mac's conversation.
    @discardableResult
    func ingestArtifact(data: Data, senderContactId: Int64) -> String {
        let results = store.ingestUpdateFile(data, senderContactId: senderContactId)
        let stored = results.filter {
            if case .stored = $0 { return true } else { return false }
        }
        let refused = results.count - stored.count
        registerMirrorManifests()
        return "channel update: \(stored.count) stored, \(refused) refused"
    }

    /// The PPXSYNC1 `CHANNEL_MANIFEST` frame. The contact binding comes from the Discover bond:
    /// the sync channel has no chat row of its own, and there is exactly one bonded node.
    func applySyncManifest(_ envelope: PopopxSyncEnvelope) -> String {
        store.loadIfNeeded()
        guard let json = envelope.value("json"), let data = json.data(using: .utf8) else {
            return "channel manifest: missing body"
        }
        guard data.count <= PopopxChannelsLimits.maximumUpdateBytes else {
            return "channel manifest: oversized"
        }
        guard let manifest = try? JSONDecoder().decode(PopopxChannelsManifest.self, from: data) else {
            return "channel manifest: unparsable"
        }
        let contactId = DiscoverSubscriptionManager.shared.binding?.contactId
        switch store.ingest(manifest: manifest, senderContactId: contactId) {
        case let .stored(channelId):
            registerMirrorManifests()
            return "channel manifest stored: \(channelId)"
        case let .refused(channelId, reason):
            return "channel manifest refused (\(reason.rawValue)): \(channelId)"
        }
    }

    private func registerMirrorManifests() {
        PopopxChannelsMirrorService.shared.refreshManifests()
    }

    // MARK: Marker frames in

    /// Called from the `.newChatItems` choke point, beside the other `::popopx_sys::` handlers.
    /// Only direct conversations are accepted: a like frame has no meaning from a group member
    /// this device never subscribed anything with, and the commerce routers drew the same line.
    func observeIncoming(chatType: ChatType, chatId: Int64, itemId: Int64, text: String, sent: Bool) {
        guard chatType == .direct else { return }
        guard let parsed = PopopxChannelsFrameCodec.parse(wholeText: text) else { return }
        let handled: Bool
        switch parsed.kind {
        case .like:
            handled = observeLike(parsed.token, sent: sent)
        case .tip:
            handled = observeTip(parsed.token, sent: sent)
        case .work:
            handled = observeWork(parsed.token, sent: sent)
        case .unlockRequest:
            handled = observeUnlockRequest(parsed.token, sent: sent)
        case .grant:
            handled = observeGrant(parsed.token, sent: sent)
        }
        if handled, !sent {
            deleteCarrier(chatId: chatId, itemId: itemId)
        }
    }

    private func observeLike(_ token: String, sent: Bool) -> Bool {
        guard let frame = PopopxChannelsFrameCodec.decode(PopopxChannelLikeFrame.self, token: token),
              frame.isSignatureValid()
        else { return false }
        store.loadIfNeeded()
        guard store.record(channelId: frame.channelId) != nil else { return true }
        if !sent {
            store.setLiked(frame.liked, channelId: frame.channelId, videoId: frame.videoId)
        }
        return true
    }

    private func observeTip(_ token: String, sent: Bool) -> Bool {
        guard let frame = PopopxChannelsFrameCodec.decode(PopopxChannelTipFrame.self, token: token),
              frame.isMethodKnown, frame.isSignatureValid()
        else { return false }
        store.loadIfNeeded()
        guard store.record(channelId: frame.channelId) != nil else { return true }
        if !sent {
            store.recordTip(PopopxChannelTipRecord(
                channelId: frame.channelId, videoId: frame.videoId, amountSats: frame.amountSats,
                method: frame.method, txReference: frame.txReference, atMs: frame.atMs
            ))
        }
        return true
    }

    private func observeWork(_ token: String, sent: Bool) -> Bool {
        guard let frame = PopopxChannelsFrameCodec.decode(PopopxChannelWorkFrame.self, token: token),
              frame.isSignatureValid(), frame.workMs >= 0, frame.fragmentsSwept >= 0,
              frame.bytesRelayed >= 0
        else { return false }
        store.loadIfNeeded()
        guard store.record(channelId: frame.channelId) != nil else { return true }
        if !sent {
            store.recordWorkReport(PopopxChannelsWorkReport(
                channelId: frame.channelId, workMs: frame.workMs,
                fragmentsSwept: frame.fragmentsSwept, bytesRelayed: frame.bytesRelayed,
                fromMs: frame.fromMs, toMs: frame.toMs
            ))
        }
        return true
    }

    private func observeUnlockRequest(_ token: String, sent: Bool) -> Bool {
        guard let frame = PopopxChannelsFrameCodec.decode(PopopxChannelUnlockRequestFrame.self, token: token),
              frame.isSignatureValid(), ["credits", "btcpay"].contains(frame.method)
        else { return false }
        // The creator node answers this out of band by serving the key envelope; this device is
        // the fan side, so there is nothing further to do here.
        return true
    }

    /// A grant arrives as the grant JSON itself; it carries its own Ed25519 signature by the
    /// channel identity, and `applyGrant` checks it against the pinned manifest — a stranger
    /// cannot mint a badge by sending a frame.
    private func observeGrant(_ token: String, sent: Bool) -> Bool {
        guard !sent,
              let grant = PopopxChannelsFrameCodec.decode(PopopxChannelsGrant.self, token: token),
              store.applyGrant(grant)
        else { return false }
        return true
    }

    private func deleteCarrier(chatId: Int64, itemId: Int64) {
        Task { @MainActor in
            let model = ChatModel.shared
            guard let chat = model.chats.first(where: { $0.chatInfo.apiId == chatId }) else { return }
            do {
                let deletions = try await apiDeleteChatItems(
                    type: chat.chatInfo.chatType,
                    id: chat.chatInfo.apiId,
                    scope: chat.chatInfo.groupChatScope(),
                    itemIds: [itemId],
                    mode: .cidmInternal
                )
                for deletion in deletions {
                    if let toItem = deletion.toChatItem {
                        _ = model.upsertChatItem(chat.chatInfo, toItem.chatItem)
                    } else {
                        model.removeChatItem(chat.chatInfo, deletion.deletedChatItem.chatItem)
                    }
                    model.updateChatInfo(deletion.deletedChatItem.chatInfo)
                }
            } catch {
                log.error("channels: carrier row delete failed; the row stays suppressed")
            }
        }
    }

    // MARK: Outbound

    private func contactId(for channelId: String) -> Int64? {
        store.loadIfNeeded()
        return store.senderContactId(channelId: channelId)
            ?? DiscoverSubscriptionManager.shared.binding?.contactId
    }

    /// One plain text message down the existing encrypted chat. Same call shape as
    /// `PopopxSilentSignalingRouter.sendItems`: nil or empty means "did not go out".
    @discardableResult
    private func sendText(_ text: String, toContactId contactId: Int64) async -> Bool {
        guard let chat = ChatModel.shared.getContactChat(contactId) else {
            log.error("channels: no direct chat for the creator contact")
            return false
        }
        let items = await apiSendMessages(
            type: chat.chatInfo.chatType,
            id: chat.chatInfo.apiId,
            scope: chat.chatInfo.groupChatScope(),
            sendAsGroup: chat.chatInfo.sendAsGroup,
            live: false,
            ttl: nil,
            sign: false,
            composedMessages: [ComposedMessage(msgContent: .text(text))]
        )
        guard let items, !items.isEmpty else { return false }
        for item in items {
            ChatModel.shared.addChatItem(chat.chatInfo, item)
        }
        return true
    }

    @discardableResult
    func sendLike(channelId: String, videoId: String, liked: Bool) async -> Bool {
        guard let frame = PopopxChannelLikeFrame.make(channelId: channelId, videoId: videoId, liked: liked),
              let wire = PopopxChannelsFrameCodec.wire(kind: .like, frame: frame),
              let contactId = contactId(for: channelId)
        else { return false }
        let delivered = await sendText(wire, toContactId: contactId)
        if delivered {
            store.setLiked(liked, channelId: channelId, videoId: videoId)
        }
        return delivered
    }

    /// The money-tip receipt. This is the "after payment, automatically send an encrypted
    /// receipt" half: the payment itself happens in the fan's wallet (address or invoice shown
    /// from the signed manifest); the frame proves to the creator which fan claims to have paid,
    /// with an optional transaction reference the creator can check.
    @discardableResult
    func sendTipReceipt(channelId: String, videoId: String, amountSats: Int64, method: String,
                        txReference: String) async -> Bool {
        guard let frame = PopopxChannelTipFrame.make(
            channelId: channelId, videoId: videoId, amountSats: amountSats,
            method: method, txReference: txReference
        ), let wire = PopopxChannelsFrameCodec.wire(kind: .tip, frame: frame),
           let contactId = contactId(for: channelId) else { return false }
        let delivered = await sendText(wire, toContactId: contactId)
        if delivered {
            store.recordTip(PopopxChannelTipRecord(
                channelId: channelId, videoId: videoId, amountSats: amountSats,
                method: method, txReference: txReference, atMs: frame.atMs
            ))
        }
        return delivered
    }

    @discardableResult
    func sendWorkReport(channelId: String, report: PopopxChannelsWorkReport) async -> Bool {
        guard let frame = PopopxChannelWorkFrame.make(channelId: channelId, report: report),
              let wire = PopopxChannelsFrameCodec.wire(kind: .work, frame: frame),
              let contactId = contactId(for: channelId) else { return false }
        let delivered = await sendText(wire, toContactId: contactId)
        if delivered {
            store.recordWorkReport(report)
        }
        return delivered
    }

    @discardableResult
    func sendComment(channelId: String, videoId: String, text: String) async -> Bool {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.count <= 2_000 else { return false }
        store.loadIfNeeded()
        guard let record = store.record(channelId: channelId),
              let video = record.manifest.body.videos.first(where: { $0.videoId == videoId }),
              let contactId = contactId(for: channelId)
        else { return false }
        return await sendText("Re: \(video.title)\n\(trimmed)", toContactId: contactId)
    }

    // MARK: Unlock

    enum UnlockOutcome: Equatable {
        case unlocked
        case refused(String)
    }

    private func frameToken<T: Encodable>(_ frame: T) -> String? {
        guard let data = try? PopopxChannelsManifest.canonicalEncoder.encode(frame) else { return nil }
        return data.popopxBase64URL
    }

    private func fetchAndStoreKey(record: PopopxChannelRecord, epoch: Int, requestToken: String) async
        -> UnlockOutcome {
        do {
            let envelope = try await keyClient.fetchKey(
                manifest: record.manifest, epoch: epoch, requestToken: requestToken
            )
            guard let key = envelope.verifiedKey(manifest: record.manifest) else {
                return .refused(PopopxChannelsError.keySignature.errorDescription ?? "key refused")
            }
            guard store.storeKey(key, channelId: record.channelId, epoch: epoch) else {
                return .refused(PopopxChannelsError.keyUnavailable.errorDescription ?? "key refused")
            }
            return .unlocked
        } catch {
            return .refused((error as? LocalizedError)?.errorDescription ?? "\(error)")
        }
    }

    /// Paying with credits and receiving the key. A channel that is already paid for (a valid
    /// ticket) is not charged twice — it only refreshes the key.
    func unlockWithCredits(channelId: String) async -> UnlockOutcome {
        store.loadIfNeeded()
        guard let record = store.record(channelId: channelId) else {
            return .refused(PopopxChannelsError.notUnlocked.errorDescription ?? "no channel")
        }
        let manifest = record.manifest
        let manager = PopopxCreditsManager.shared
        if manager.channelIssuerConflict(
            channelId: channelId, issuerPublicKeyBase64URL: manifest.body.identityKey
        ) {
            return .refused(PopopxChannelsError.creditsConflict.errorDescription ?? "conflict")
        }
        var proof = ""
        if manifest.body.paid, manifest.body.priceCredits > 0 {
            if let ticket = manager.ticket(forChannelId: channelId) {
                proof = ticket.transactionId
            } else {
                do {
                    let ticket = try manager.subscribeToChannel(
                        channelId: channelId,
                        channelTitle: manifest.body.title,
                        price: manifest.body.priceCredits,
                        issuerPublicKeyBase64URL: manifest.body.identityKey
                    )
                    proof = ticket.transactionId
                } catch {
                    return .refused(
                        PopopxChannelsError.creditsUnavailable.errorDescription ?? "credits unavailable"
                    )
                }
            }
        }
        let epoch = manifest.body.epoch
        guard let frame = PopopxChannelUnlockRequestFrame.make(
            channelId: channelId, epoch: epoch, method: "credits", proof: proof
        ), let token = frameToken(frame) else {
            return .refused("unlock request could not be built")
        }
        if let contactId = contactId(for: channelId),
           let wire = PopopxChannelsFrameCodec.wire(kind: .unlockRequest, frame: frame) {
            _ = await sendText(wire, toContactId: contactId)
        }
        return await fetchAndStoreKey(record: record, epoch: epoch, requestToken: token)
    }

    func createBTCPayOrder(channelId: String, amountSats: Int64) async throws -> PopopxChannelOrderRecord {
        guard let gateway = PopopxChannelsSettings.usableGateway() else {
            throw PopopxChannelsError.orderGatewayUnavailable
        }
        store.loadIfNeeded()
        guard store.record(channelId: channelId) != nil else {
            throw PopopxChannelsError.notUnlocked
        }
        let nonce = UUID().uuidString.lowercased()
        let buyer = PopopxCommerceSignature.localPublicKeyBase64URL()
        guard !buyer.isEmpty else { throw PopopxChannelsError.orderRejected }
        let response = try await orderClient.create(
            base: gateway,
            request: PopopxChannelsOrderClient.OrderRequest(
                channelId: channelId, amountSats: amountSats, buyerPublicKey: buyer, nonce: nonce
            )
        )
        let order = PopopxChannelOrderRecord(
            nonce: response.nonce,
            channelId: channelId,
            amountSats: amountSats,
            invoiceURL: response.invoiceURL,
            createdAtMs: Int64(Date().timeIntervalSince1970 * 1_000),
            paid: response.paid ?? false,
            receipt: response.receipt
        )
        store.upsertOrder(order)
        return order
    }

    /// Polls the gateway once. When it reports paid with a receipt, the key is requested with
    /// that receipt as proof and the local unlock window starts.
    func refreshBTCPayOrder(nonce: String) async throws -> Bool {
        guard let gateway = PopopxChannelsSettings.usableGateway() else {
            throw PopopxChannelsError.orderGatewayUnavailable
        }
        guard let existing = store.order(nonce: nonce) else {
            throw PopopxChannelsError.orderRejected
        }
        let response = try await orderClient.status(base: gateway, nonce: nonce)
        var updated = existing
        updated.paid = response.paid ?? false
        updated.receipt = response.receipt
        store.upsertOrder(updated)
        guard updated.paid, let receipt = response.receipt, !receipt.isEmpty else {
            throw PopopxChannelsError.orderNotPaid
        }
        store.loadIfNeeded()
        guard let record = store.record(channelId: updated.channelId) else {
            throw PopopxChannelsError.notUnlocked
        }
        let epoch = record.manifest.body.epoch
        guard let frame = PopopxChannelUnlockRequestFrame.make(
            channelId: updated.channelId, epoch: epoch, method: "btcpay", proof: receipt
        ), let token = frameToken(frame) else {
            throw PopopxChannelsError.orderRejected
        }
        switch await fetchAndStoreKey(record: record, epoch: epoch, requestToken: token) {
        case .unlocked:
            let seconds = min(max(response.unlockSeconds ?? Self.unlockWindowsSeconds, 0),
                              PopopxChannelsLimits.maximumGrantSeconds)
            store.markBTCPayUnlocked(channelId: updated.channelId, seconds: seconds)
            return true
        case .refused:
            throw PopopxChannelsError.receiptRefused
        }
    }
}
