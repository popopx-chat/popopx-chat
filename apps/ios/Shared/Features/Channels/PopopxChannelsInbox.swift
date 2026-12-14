//  PopopxChannelsInbox.swift
//
//  The intake and outbound side of POPOPX Channels:
//
//  * artifacts — `channels.json` (`popopx.channels.v1`) and `manifest.json` (`popopx.tips.v1`)
//    arrive over the bonded Mac Node's XFTP lane or as a `CHANNEL_MANIFEST` sync frame; the
//    schema string inside decides which wire verifies them, and the sender is remembered as the
//    node contact;
//  * v2 receipts — the payment bot's `popopx://btcpay?kind=receipt&v=2&…` token arrives as a
//    direct chat message; after `isIssuerSignatureValid` it is stored, and the canonical
//    `popopx.tips.receipt.v1` declaration plus the raw token are forwarded to the Mac Node over
//    the existing E2E chat so the node can hand out the channel key;
//  * outbound — comments, tip declarations and compute tickets all ride the same direct-message
//    helper (`apiSendMessages`), the same path the signalling router uses.
//
//  ⚠️ Xcode project integration: hand-wired into the POPOPX (iOS) target, four insertions.

import Foundation
import os
@preconcurrency import POPOPXChat

final class PopopxChannelsInbox: @unchecked Sendable {
    static let shared = PopopxChannelsInbox()

    private let log = Logger(subsystem: "com.popopxchat.popopx", category: "channels")

    private init() {}

    // MARK: Artifact matching

    /// `channels.json` or `manifest.json`, within each wire's byte ceiling.
    nonisolated static func isArtifact(fileName: String, byteCount: Int64) -> Bool {
        PopopxChannelsWire.isArtifact(fileName: fileName, byteCount: byteCount)
            || PopopxTipsWire.isArtifact(fileName: fileName, byteCount: byteCount)
    }

    // MARK: Artifact ingestion

    /// Verify and store one delivered artifact. The schema string picks the wire: the tips
    /// manifest identifier routes to `PopopxTipsWire`, everything else to `PopopxChannelsWire`
    /// (which refuses foreign schemas as SCHEMA).
    @MainActor
    @discardableResult
    func ingestArtifact(data: Data, senderContactId: Int64?) -> String {
        let store = PopopxChannelsStore.shared
        let schema: String? = (try? JSONSerialization.jsonObject(with: data, options: []))
            .flatMap { $0 as? [String: Any] }?["schema"] as? String
        if schema == PopopxTipsWire.manifestSchemaIdentifier {
            let result = store.ingestTips(data: data, senderContactId: senderContactId)
            switch result {
            case .stored:
                log.log("channels: tips manifest stored")
                return "tips manifest stored"
            case let .refused(reason, _):
                log.log("channels: tips manifest refused (\(reason.rawValue, privacy: .public))")
                return "tips manifest refused (\(reason.rawValue))"
            }
        }
        let result = store.ingestChannels(data: data, senderContactId: senderContactId)
        switch result {
        case .stored:
            log.log("channels: feed stored")
            return "channels feed stored"
        case let .refused(reason, _):
            log.log("channels: feed refused (\(reason.rawValue, privacy: .public))")
            return "channels feed refused (\(reason.rawValue))"
        }
    }

    @MainActor
    func applySyncManifest(_ envelope: PopopxSyncEnvelope) -> String {
        guard let json = envelope.value("json"), let data = json.data(using: .utf8) else {
            return "channel manifest missing json"
        }
        let sender = DiscoverSubscriptionManager.shared.binding?.contactId
        return ingestArtifact(data: data, senderContactId: sender)
    }

    // MARK: Incoming chat messages

    /// Mount point called for every `.newChatItems` line. Synchronous on purpose (the caller is a
    /// notification handler); parsing and sending run on the main actor.
    nonisolated func observeIncoming(chatType: ChatType, chatId: Int64, itemId: Int64, text: String, sent: Bool) {
        guard !sent, chatType == .direct else { return }
        Task { @MainActor in
            await self.handleIncomingText(text: text)
        }
    }

    @MainActor
    private func handleIncomingText(text: String) async {
        guard let receipt = PopopxBotChannelReceiptToken.parse(text) else { return }
        guard receipt.isIssuerSignatureValid else {
            log.error("channels: v2 receipt ignored — signature does not verify")
            return
        }
        let store = PopopxChannelsStore.shared
        guard store.storeReceipt(receipt) else { return }

        let now = PopopxChannelsStore.nowMs()
        store.markOrderSettled(nonce: receipt.nonce, atMs: now)

        guard let contactId = nodeContactId(store: store) else {
            log.error("channels: v2 receipt stored but no Mac Node contact to forward it to")
            return
        }
        // The canonical `popopx.tips.receipt.v1` declaration: reference = nonce's first 8 hex
        // uppercased (the payment bot's display reference), scheme btcpay, no sats claimed here.
        let declaration = PopopxTipsWire.receipt(
            reference: String(receipt.nonce.prefix(8)).uppercased(),
            scheme: .btcpay,
            amountSats: 0,
            videoId: receipt.videoId ?? "",
            claimedAtMs: receipt.issuedAtMs
        )
        let declarationText = String(data: PopopxTipsWire.canonicalReceiptBody(declaration), encoding: .utf8) ?? ""
        let forward = declarationText + "\n" + receipt.wireString()
        let delivered = await sendDirectText(to: contactId, text: forward)
        if delivered {
            log.log("channels: v2 receipt forwarded to the Mac Node")
        } else {
            log.error("channels: v2 receipt could not be forwarded to the Mac Node")
        }
    }

    // MARK: Outbound

    @MainActor
    func nodeContactId(store: PopopxChannelsStore = PopopxChannelsStore.shared) -> Int64? {
        store.loadIfNeeded()
        return store.nodeContactId ?? DiscoverSubscriptionManager.shared.binding?.contactId
    }

    /// Send one comment to the creator's Mac Node over the encrypted direct chat.
    @MainActor
    func sendComment(video: PopopxChannelVideo, text: String) async -> Bool {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return false }
        let capped = String(trimmed.unicodeScalars.prefix(2_000))
        guard let contactId = nodeContactId() else { return false }
        let body = "Re: \(video.title)\n\(capped)"
        return await sendDirectText(to: contactId, text: body)
    }

    /// Send the payer's `popopx.tips.receipt.v1` declaration (canonical body text) to the node.
    @MainActor
    func sendTipReceipt(
        video: PopopxChannelVideo,
        scheme: PopopxTipScheme,
        amountSats: Int64,
        reference: String
    ) async -> Bool {
        guard let contactId = nodeContactId() else { return false }
        let now = PopopxChannelsStore.nowMs()
        let receipt = PopopxTipsWire.receipt(
            reference: reference, scheme: scheme, amountSats: amountSats,
            videoId: video.id, claimedAtMs: now
        )
        guard let text = String(data: PopopxTipsWire.canonicalReceiptBody(receipt), encoding: .utf8) else {
            return false
        }
        let sent = await sendDirectText(to: contactId, text: text)
        if sent {
            PopopxChannelsStore.shared.recordTip(PopopxChannelsTipRecord(
                reference: reference, scheme: scheme.rawValue, amountSats: amountSats,
                videoId: video.id, claimedAtMs: now, sentAtMs: PopopxChannelsStore.nowMs()
            ))
        }
        return sent
    }

    /// Send one `popopx.tips.compute.v1` work record to the node and remember it locally.
    @MainActor
    @discardableResult
    func submitComputeTicket(_ ticket: PopopxComputeTicket) async -> Bool {
        guard let contactId = nodeContactId() else { return false }
        guard let text = String(data: PopopxTipsWire.canonicalTicketBody(ticket), encoding: .utf8) else {
            return false
        }
        let sent = await sendDirectText(to: contactId, text: text)
        if sent {
            PopopxChannelsStore.shared.recordComputeTicket(PopopxChannelsComputeRecord(
                bytes: ticket.bytes, startedAtMs: ticket.startedAtMs, endedAtMs: ticket.endedAtMs,
                sentAtMs: PopopxChannelsStore.nowMs(), body: text
            ))
        }
        return sent
    }

    /// Mint and persist a v1 order token extended with the channel target fields. The channel id
    /// is the verified snapshot's `nodeId`; the nonce ties the eventual v2 receipt back to this
    /// order.
    @MainActor
    func mintChannelOrder(
        sku: PopopxChannelSku,
        videoId: String?,
        amountUsd: String?
    ) -> PopopxChannelsOrderRecord? {
        let store = PopopxChannelsStore.shared
        store.loadIfNeeded()
        guard let channelId = store.channelId else { return nil }
        let target = PopopxChannelOrderTarget(
            channelId: channelId,
            videoId: videoId,
            amountUsd: sku.isTip ? amountUsd : nil
        )
        guard target.isValid else { return nil }
        if sku.isTip && target.amountUsd == nil { return nil }
        let now = PopopxChannelsStore.nowMs()
        guard let order = PopopxBotOrderToken.make(
            skuId: sku.productId, quantity: 1, createdAtMs: now
        ), let token = order.channelWireString(target: target) else { return nil }
        let record = PopopxChannelsOrderRecord(
            nonce: order.nonce, skuId: sku.productId, quantity: 1, createdAtMs: now,
            token: token, channelId: channelId, videoId: target.videoId,
            amountUsd: target.amountUsd, settledAtMs: nil
        )
        store.recordOrder(record)
        return record
    }

    /// The single outbound primitive for direct messages (same call shape as the signalling router).
    @MainActor
    private func sendDirectText(to contactId: Int64, text: String) async -> Bool {
        guard let chat = ChatModel.shared.getContactChat(contactId) else {
            log.error("channels: chat for node contact not found")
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
        guard let items, !items.isEmpty else {
            log.error("channels: send returned no chat item")
            return false
        }
        for item in items {
            ChatModel.shared.addChatItem(chat.chatInfo, item)
        }
        return true
    }
}
