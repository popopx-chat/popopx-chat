//
//  PopopxDeviceSyncManager.swift
//  POPOPX (iOS)
//
//  The live sync loop — the iOS counterpart of the Kotlin `PopopxPhoneSync`, with one deliberate
//  substitution: where the Android port polls the model every 1.5 s, iOS feeds the same signature
//  ledger from the ChatModel funnel (addChatItem/upsertChatItem), because on iOS the loaded
//  timeline of a closed chat is not in memory at all, so a poll could never see its status
//  changes. The ledger semantics are identical otherwise: first sight of a new text item becomes
//  MESSAGE, a `plain → sndRcvd` flip becomes READ_RECEIPT, a fresh tombstone becomes RECALL, and
//  the suppression ledger stops anything the desktop just applied from echoing back.
//
//  The roster still diffs on a timer (5 s): the chat list is small, always in memory, and a
//  rename/removal is the only roster event without a dedicated model hook.
//
//  Lifecycle: `authorize` opens the channel, sends `PPX-LINK` three times from the socket that
//  keeps listening (the Mac answers ACK and its roster to that very socket), persists the link,
//  then pushes the roster and the optional sealed history snapshot to `<lan>:<syncPort>`.
//  `resume` restarts the loops for an already-linked phone; `revoke` sends `PPX-REVOKE` and
//  forgets the link. Every inbound datagram is a full envelope; nothing is acknowledged.
//

import Foundation
import SwiftUI

@MainActor
final class PopopxDeviceSyncManager: ObservableObject {
    static let shared = PopopxDeviceSyncManager()

    enum AttachPoint {
        /// The offer arrived from the in-app QR scanner (ConnectView).
        case scanner
        /// The offer arrived as a deep link (ConnectView is not on screen).
        case url
    }

    struct PendingLinkOffer: Identifiable {
        let id = UUID()
        let offer: PopopxLinkOffer
        let attach: AttachPoint
    }

    /// Set by the scanner or the URL router; the matching host presents the authorize card.
    @Published var pending: PendingLinkOffer?
    @Published private(set) var running = false
    @Published private(set) var linkedDevice: PopopxLinkedDesktop? = PopopxLinkedDeviceStore.record
    /// One-line feedback for the card / the linked-devices page; cleared when consumed.
    @Published var lastNote: String?

    private let channel = PopopxSyncChannel()
    private var target: PopopxLinkedDesktop?
    private var token: String?
    private var mirrorTask: Task<Void, Never>?
    private var rosterSignatures: [String: String] = [:]
    private var itemSignatures: [String: String] = [:]
    private var itemSignatureOrder: [String] = []
    /// Last entitlement signature the desktop acknowledged by datagram leaving the socket; nil =
    /// nothing sent since this link session started, so the first diff tick sends.
    private var entitlementSignature: String?
    private let startedAtMs = Int64(Date().timeIntervalSince1970 * 1000)

    private static let rosterTickInterval: Duration = .seconds(5)
    private static let initialSyncDelay: Duration = .milliseconds(900)
    private static let historyDatagramBudget = 60_000
    private static let signatureCap = 8_192

    private init() {}

    // MARK: - Entry points

    /// Scanned text from the QR scanner. True means it was a link-device offer and the card is due.
    func handleScanned(text: String) -> Bool {
        guard let offer = PopopxLinkOffer.parse(from: text) else { return false }
        pending = PendingLinkOffer(offer: offer, attach: .scanner)
        return true
    }

    /// `popopx://link-device?...` opened as a URL. True means it was consumed here.
    func handleURLOpen(_ url: URL) -> Bool {
        guard url.scheme == "popopx", url.host == "link-device",
              let offer = PopopxLinkOffer.parse(from: url.absoluteString) else { return false }
        pending = PendingLinkOffer(offer: offer, attach: .url)
        return true
    }

    // MARK: - Authorize / lifecycle

    /// Sends the PPX-LINK handshake from the long-lived socket, persists the link and starts both
    /// loops. Returns true when the handshake bytes left the phone — UDP says nothing more.
    func authorize(_ request: PendingLinkOffer, syncHistory: Bool, note: String) async -> Bool {
        let offer = request.offer
        guard offer.isLive() else {
            lastNote = NSLocalizedString("The linking code has expired — generate a new one on the Mac.", comment: "device sync: expired offer")
            return false
        }
        stop()
        guard channel.open() else {
            lastNote = NSLocalizedString("Could not open a local network socket.", comment: "device sync: socket error")
            return false
        }
        let datagram = popopxLinkDatagram(offer: offer, phoneName: ChatModel.shared.currentUser?.profile.displayName)
        var sent = false
        for attempt in 0..<3 {
            try? await Task.sleep(for: PopopxBackoff.deviceSyncHandshake.delay(beforeAttempt: attempt + 1))
            if channel.send(host: offer.lanAddress, port: offer.port, text: datagram) { sent = true }
        }
        guard sent else {
            channel.close()
            // No address in the note: the token and endpoint belong to one 5-minute pairing window.
            lastNote = NSLocalizedString("The handshake could not be sent. Check that the Mac is on the same network.", comment: "device sync: handshake send error")
            return false
        }
        let recordToken = offer.token
        let record = PopopxLinkedDesktop(
            deviceId: offer.deviceId,
            macName: offer.macName,
            lanAddress: offer.lanAddress,
            handshakePort: offer.port,
            syncPort: offer.syncPort ?? offer.port,
            linkedAtMs: nowMs(),
            syncHistory: syncHistory,
            localNote: note
        )
        guard PopopxLinkedDeviceStore.save(record, token: recordToken) else {
            channel.close()
            lastNote = NSLocalizedString("The link record could not be saved.", comment: "device sync: save error")
            return false
        }
        target = record
        token = recordToken
        linkedDevice = record
        PopopxSyncJournal.shared.reset()
        startLoops(record)
        Task { [weak self] in
            try? await Task.sleep(for: Self.initialSyncDelay)
            await self?.pushInitialSync(record)
        }
        return true
    }

    /// Restarts the loops for an already-linked phone; called whenever the app becomes active.
    func resume() {
        guard !running else { return }
        guard let record = PopopxLinkedDeviceStore.record,
              let storedToken = PopopxLinkedDeviceStore.token else { return }
        guard channel.open() else { return }
        target = record
        token = storedToken
        linkedDevice = record
        startLoops(record)
        // Catch-up: while the phone was stopped the desktop may have missed changes; one sealed
        // snapshot costs one datagram and makes resume self-healing.
        pushEntitlement(record)
    }

    func stop() {
        mirrorTask?.cancel()
        mirrorTask = nil
        channel.close()
        target = nil
        token = nil
        running = false
        rosterSignatures.removeAll()
        rosterEnvelopes.removeAll()
        itemSignatures.removeAll()
        itemSignatureOrder.removeAll()
        entitlementSignature = nil
    }

    func appBecameActive() { resume() }
    func appMovedToBackground() { stop() }

    /// Sends `PPX-REVOKE 1 <token>` to the Mac, then forgets the link locally.
    func revoke() async {
        guard let record = target ?? PopopxLinkedDeviceStore.record,
              let storedToken = token ?? PopopxLinkedDeviceStore.token else { return }
        if !channel.isOpen { _ = channel.open() }
        let line = "PPX-REVOKE 1 \(storedToken)"
        for attempt in 0..<3 {
            try? await Task.sleep(for: PopopxBackoff.deviceSyncHandshake.delay(beforeAttempt: attempt + 1))
            _ = channel.send(host: record.lanAddress, port: record.syncPort, text: line)
        }
        PopopxLinkedDeviceStore.clear()
        PopopxSyncJournal.shared.reset()
        linkedDevice = nil
        lastNote = NSLocalizedString("The link was revoked on this phone.", comment: "device sync: revoked locally")
        stop()
    }

    // MARK: - Loops

    private func startLoops(_ record: PopopxLinkedDesktop) {
        running = true
        channel.startReceiving { [weak self] text in
            Task { @MainActor [weak self] in
                self?.handleInbound(text, record: record)
            }
        }
        mirrorTask = Task { [weak self] in
            guard let self else { return }
            self.seedRoster(record)
            while !Task.isCancelled {
                try? await Task.sleep(for: Self.rosterTickInterval)
                guard !Task.isCancelled else { return }
                self.diffRoster(record)
                self.diffEntitlement(record)
            }
        }
        if let mirrorTask {
            Task { await PopopxTaskRegistry.shared.register("deviceSync.mirror", domain: .deviceSync, task: mirrorTask) }
        }
    }

    private func handleInbound(_ text: String, record: PopopxLinkedDesktop) {
        if text.hasPrefix("PPXSYNC1|") {
            PopopxSyncJournal.shared.received()
            Task { [weak self] in
                guard let self, let recordToken = self.token else { return }
                let note = await PopopxDeviceSyncOps.apply(text: text, token: recordToken)
                PopopxSyncJournal.shared.note(note)
            }
        } else if text.hasPrefix("PPX-LINK-ACK ") {
            let did = text.split(separator: " ").dropFirst(2).first.map(String.init)
            PopopxSyncJournal.shared.note("Desktop acknowledged (\(did?.prefix(16) ?? "unknown"))")
        } else if text.hasPrefix("PPX-REVOKE ") {
            let revokeToken = text.split(separator: " ").dropFirst(2).first.map(String.init)
            guard revokeToken == token ?? PopopxLinkedDeviceStore.token else {
                PopopxSyncJournal.shared.note("Revoke token mismatch, ignored")
                return
            }
            PopopxLinkedDeviceStore.clear()
            PopopxSyncJournal.shared.reset()
            linkedDevice = nil
            lastNote = NSLocalizedString("The desktop revoked this link.", comment: "device sync: revoked by desktop")
            stop()
        }
    }

    private func pushInitialSync(_ record: PopopxLinkedDesktop) async {
        guard target?.linkedAtMs == record.linkedAtMs else { return }
        var rosterSent = 0
        for envelope in PopopxDeviceSyncOps.exportRoster(chats: ChatModel.shared.chats) {
            if sendEnvelope(record, envelope) {
                rosterSent += 1
                PopopxSyncJournal.shared.bumpRosterOut()
            }
        }
        PopopxSyncJournal.shared.note("Roster pushed (\(rosterSent) rows)")
        // The entitlement rides the first snapshot regardless of the history choice: it is tiny, and
        // the desktop needs the paid state to render the linked-phone row at all.
        pushEntitlement(record)
        guard record.syncHistory, let recordToken = token, !recordToken.isEmpty else { return }
        var limit = 200
        while limit >= 10 {
            guard let envelope = PopopxDeviceSyncOps.exportHistory(
                chats: ChatModel.shared.chats, token: recordToken, perChatLimit: limit
            ) else { return }
            let text = PopopxSyncWire.encode(envelope)
            if text.utf8.count <= Self.historyDatagramBudget {
                if sendEnvelope(record, envelope) {
                    PopopxSyncJournal.shared.bumpHistoryOut(Int(envelope.value("count") ?? "") ?? 0)
                }
                return
            }
            limit /= 2
        }
        PopopxSyncJournal.shared.note("History snapshot too large for one datagram, skipped")
    }

    private func sendEnvelope(_ record: PopopxLinkedDesktop, _ envelope: PopopxSyncEnvelope) -> Bool {
        let ok = channel.send(host: record.lanAddress, port: record.syncPort, text: PopopxSyncWire.encode(envelope))
        if ok { PopopxSyncJournal.shared.sent(envelope.kind.rawValue) }
        return ok
    }

    // MARK: Entitlement snapshot

    /// One sealed entitlement datagram to the linked desktop. The signature only advances when the
    /// datagram left the socket, so a failed send retries on the next mirror tick instead of being
    /// swallowed as "already told".
    private func pushEntitlement(_ record: PopopxLinkedDesktop) {
        guard let recordToken = token else { return }
        let snapshot = PopopxDeviceSyncOps.currentEntitlementSnapshot()
        guard let envelope = PopopxDeviceSyncOps.entitlementEnvelope(snapshot, token: recordToken) else { return }
        if sendEnvelope(record, envelope) {
            entitlementSignature = PopopxDeviceSyncOps.entitlementSignature(snapshot)
        }
    }

    /// Every purchase, voucher redemption and credits change lands in the badge phase / credits
    /// wallet; comparing the four-field signature on the existing 5 s roster tick catches all of
    /// them without teaching every commerce call site about the sync layer.
    private func diffEntitlement(_ record: PopopxLinkedDesktop) {
        guard PopopxDeviceSyncOps.currentEntitlementSignature() != entitlementSignature else { return }
        pushEntitlement(record)
    }

    // MARK: - Roster diff

    private var rosterEnvelopes: [String: PopopxSyncEnvelope] = [:]

    private func seedRoster(_ record: PopopxLinkedDesktop) {
        rosterSignatures.removeAll()
        rosterEnvelopes.removeAll()
        for envelope in PopopxDeviceSyncOps.exportRoster(chats: ChatModel.shared.chats) {
            rosterSignatures[envelope.id] = rosterSignature(envelope)
            rosterEnvelopes[envelope.id] = envelope
        }
    }

    private func diffRoster(_ record: PopopxLinkedDesktop) {
        let current = PopopxDeviceSyncOps.exportRoster(chats: ChatModel.shared.chats)
        let byId = Dictionary(uniqueKeysWithValues: current.map { ($0.id, $0) })
        for (key, envelope) in byId {
            let signature = rosterSignature(envelope)
            guard rosterSignatures[key] != signature else { continue }
            if sendEnvelope(record, envelope) {
                rosterSignatures[key] = signature
                rosterEnvelopes[key] = envelope
                PopopxSyncJournal.shared.bumpRosterOut()
            }
        }
        let removed = rosterSignatures.keys.filter { byId[$0] == nil }
        for key in removed {
            guard let previous = rosterEnvelopes[key] else {
                rosterSignatures.removeValue(forKey: key)
                continue
            }
            let tombstone = PopopxSyncEnvelope(
                kind: previous.kind, id: previous.id,
                payload: previous.payload.map { $0.key == "deleted" ? (key: "deleted", value: "true") : $0 }
            )
            if sendEnvelope(record, tombstone) {
                rosterSignatures.removeValue(forKey: key)
                rosterEnvelopes.removeValue(forKey: key)
                PopopxSyncJournal.shared.bumpRosterOut()
            }
        }
    }

    private func rosterSignature(_ envelope: PopopxSyncEnvelope) -> String {
        envelope.kind.rawValue + "|" + envelope.payload.map { "\($0.key)=\($0.value)" }.sorted().joined(separator: "|")
    }

    // MARK: - Chat item funnel (called from ChatModel)

    /// Fed by ChatModel.addChatItem / upsertChatItem with the Sendable slice of the event.
    func noteModelEvent(_ event: PopopxDeviceSyncItemEvent) {
        guard running, let record = target else { return }
        let key = "\(event.apiId):\(event.itemId)"
        let signature: String
        if event.isDeleted {
            signature = "deleted"
        } else if event.sent && event.isSndRcvd {
            signature = "sndRcvd"
        } else {
            signature = "plain"
        }
        let previous = itemSignatures[key]
        recordSignature(key, signature)
        switch previous {
        case .none:
            // First sight. Old rows (pagination of a lazy-loaded chat) are baselines, never live
            // messages — that is what the sealed history snapshot is for.
            guard !event.isDeleted, !event.text.isEmpty,
                  event.tsMs >= startedAtMs else { return }
            guard !PopopxDeviceSyncOps.consumeAppliedRemote(apiId: event.apiId, msgId: event.itemId, kind: .message) else { return }
            var payload: [(key: String, value: String)] = [
                ("chat", "\(event.apiId)"),
                ("msg", "\(event.itemId)"),
                ("ts", "\(event.tsMs)"),
                ("text", event.text),
                ("dir", event.sent ? "snd" : "rcv"),
            ]
            if let author = event.authorMemberId, !event.sent {
                payload.append((key: "author", value: author))
            }
            let envelope = PopopxSyncEnvelope(kind: .message, id: "m\(event.apiId)-\(event.itemId)", payload: payload)
            if sendEnvelope(record, envelope) {
                PopopxSyncJournal.shared.bumpMessageOut()
            }
        default:
            guard let previous, previous != signature else { return }
            if signature == "deleted", previous != "deleted" {
                guard !PopopxDeviceSyncOps.consumeAppliedRemote(apiId: event.apiId, msgId: event.itemId, kind: .recall) else { return }
                let envelope = PopopxSyncEnvelope(kind: .recall, id: "r\(event.apiId)-\(event.itemId)", payload: [
                    ("chat", "\(event.apiId)"),
                    ("msg", "\(event.itemId)"),
                    ("ts", "\(nowMs())"),
                ])
                if sendEnvelope(record, envelope) {
                    PopopxSyncJournal.shared.bumpRecallOut()
                }
            } else if event.sent && signature == "sndRcvd" && previous != "sndRcvd" {
                guard !PopopxDeviceSyncOps.consumeAppliedRemote(apiId: event.apiId, msgId: event.itemId, kind: .readReceipt) else { return }
                let envelope = PopopxSyncEnvelope(kind: .readReceipt, id: "rc\(event.apiId)-\(event.itemId)", payload: [
                    ("chat", "\(event.apiId)"),
                    ("msg", "\(event.itemId)"),
                ])
                if sendEnvelope(record, envelope) {
                    PopopxSyncJournal.shared.bumpReceiptOut()
                }
            }
        }
    }

    private func recordSignature(_ key: String, _ signature: String) {
        if itemSignatures.updateValue(signature, forKey: key) == nil {
            itemSignatureOrder.append(key)
        }
        if itemSignatureOrder.count > Self.signatureCap {
            let overflow = itemSignatureOrder.count - Self.signatureCap
            for key in itemSignatureOrder.prefix(overflow) {
                itemSignatures.removeValue(forKey: key)
            }
            itemSignatureOrder.removeFirst(overflow)
        }
    }

    private func nowMs() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
}
