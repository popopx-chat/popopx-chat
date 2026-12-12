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
//  keeps listening, and then keeps re-sending it while it waits for the Mac's `PPX-LINK-ACK`
//  receipt (the Mac re-answers retransmissions from its cached receipt for 30 s, so a lossy
//  first burst must not strand the card); only on the receipt is the link persisted; the
//  contacts roster and the sealed entitlement (with the badge's remaining days) go out right
//  after the receipt, and are held by the Mac until the phone's step-three session connects.
//  `resume` restarts the loops for an already-linked phone; `revoke` sends `PPX-REVOKE` and
//  forgets the link.
//

import Foundation
import SwiftUI

@MainActor
final class PopopxDeviceSyncManager: ObservableObject {
    static let shared = PopopxDeviceSyncManager()

    /// How `authorize` ends. The card keeps its submit lock until this returns, shows the success
    /// receipt only for `.linked`, and leaves `lastNote` set with the specific reason otherwise.
    enum AuthorizeResult: Equatable {
        case linked
        case offerExpired
        case socketUnavailable
        case recordNotSaved
        case handshakeNotSent
        case noAcknowledgement
    }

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
    /// When the Mac's `PPX-LINK-ACK` receipt landed for the current link attempt; nil until then.
    private var ackReceivedAtMs: Int64?
    /// Phase-two gate for address material: monotonic for the link lifetime, exactly like the
    /// Mac's `sessionSyncReady`. Armed by the first mirror tick that sees an active remote-control
    /// session; before that, no roster envelope carries a `route` field at all.
    private var routingArmed = false
    /// Sealed-at-send routing JSON per roster envelope id, built once when the gate arms.
    private var routingJSON: [String: Data] = [:]
    /// Last profile payload the desktop acknowledged by datagram leaving the socket.
    private var profileSignature: String?
    /// Last gift-card wallet signature sent.
    private var giftCardsSignature: String?
    private static let routingKinds: Set<PopopxSyncKind> = [
        .contactsSnapshot, .groupsSnapshot, .channelsSnapshot, .serviceAccountsSnapshot,
    ]
    private let startedAtMs = Int64(Date().timeIntervalSince1970 * 1000)

    private static let rosterTickInterval: Duration = .seconds(5)
    /// Total wait for the receipt after the first burst. The Mac keeps its pairing socket open
    /// for 30 s (`RECEIPT_LINGER_MS`) and re-answers retransmitted handshakes from a cached
    /// receipt, so the phone spends this window re-sending instead of giving up on a lost first
    /// datagram. The window must also outlast the first-use Local Network permission prompt:
    /// iOS drops datagrams sent while the prompt is up, so a user who reads it before granting
    /// permission still lands inside the wait with the next retransmission.
    static let ackWaitWindow: Duration = .seconds(20)
    /// Test seam: the wire tests drive a real socket and must not sit out the production wait.
    var ackWaitWindowOverride: Duration?
    private static let ackResendInterval: Duration = .milliseconds(1_500)
    private static let ackPollInterval: Duration = .milliseconds(50)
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

    /// Links this phone to the scanned desktop. `.linked` means the Mac acknowledged the handshake
    /// (`PPX-LINK-ACK`) and the contacts snapshot plus the sealed entitlement have been pushed; it
    /// does not mean "the datagram left the socket" — that only earns a wait for the receipt.
    func authorize(_ request: PendingLinkOffer, syncHistory: Bool, note: String) async -> AuthorizeResult {
        let offer = request.offer
        guard offer.isLive() else {
            lastNote = NSLocalizedString("The linking code has expired — generate a new one on the Mac.", comment: "device sync: expired offer")
            return .offerExpired
        }
        stop()
        guard channel.open() else {
            lastNote = NSLocalizedString("Could not open a local network socket.", comment: "device sync: socket error")
            return .socketUnavailable
        }
        // The link record is persisted only once the Mac's receipt arrives: a failed attempt must
        // leave a previously linked desktop (and the store) exactly as it was.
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
        target = record
        token = offer.token
        PopopxSyncJournal.shared.reset()
        ackReceivedAtMs = nil
        // Receiving starts before the first datagram leaves: the Mac answers the handshake on this
        // very socket, and an ACK must never be dropped just because it arrived ahead of a loop.
        startLoops(record)
        let datagram = popopxLinkDatagram(offer: offer, phoneName: ChatModel.shared.currentUser?.profile.displayName)
        var sent = false
        for attempt in 0..<3 {
            try? await Task.sleep(for: PopopxBackoff.deviceSyncHandshake.delay(beforeAttempt: attempt + 1))
            if channel.send(host: offer.lanAddress, port: offer.port, text: datagram) { sent = true }
        }
        guard sent else {
            endFailedAttempt()
            // The destination is named so the user can check it; the token stays out of the note.
            lastNote = String(
                format: NSLocalizedString(
                    "Could not reach the Mac at %@. Make sure this iPhone and the Mac are on the same Wi-Fi network and that Local Network access is allowed for POPOPX.",
                    comment: "device sync: handshake send error, %@ is the Mac's lan:port"
                ),
                offer.endpoint
            )
            return .handshakeNotSent
        }
        guard await awaitDesktopAck(timeout: ackWaitWindowOverride ?? Self.ackWaitWindow, resend: { [channel] in
            _ = channel.send(host: offer.lanAddress, port: offer.port, text: datagram)
        }) else {
            endFailedAttempt()
            lastNote = String(
                format: NSLocalizedString(
                    "The Mac at %@ did not confirm the link. Keep its linking screen open, make sure both devices are on the same Wi-Fi network and that Local Network access is allowed for POPOPX.",
                    comment: "device sync: no acknowledgement, %@ is the Mac's lan:port"
                ),
                offer.endpoint
            )
            return .noAcknowledgement
        }
        guard PopopxLinkedDeviceStore.save(record, token: offer.token) else {
            endFailedAttempt()
            lastNote = NSLocalizedString("The link record could not be saved.", comment: "device sync: save error")
            return .recordNotSaved
        }
        linkedDevice = record
        // The receipt is in: the authorization envelope is the contacts snapshot plus the sealed
        // entitlement (badge remaining days included), so the Mac can render the phone immediately.
        await pushInitialSync(record)
        return .linked
    }

    /// Tears down an unconfirmed attempt without persisting anything: the store keeps whatever it
    /// held before (nothing, or an earlier desktop), and the published device row follows it.
    private func endFailedAttempt() {
        stop()
        linkedDevice = PopopxLinkedDeviceStore.record
    }

    /// Bounded wait for the receipt stamped by `handleInbound`. The ACK may have landed while the
    /// handshake was still being retried, so the outcome is checked before ever sleeping. While
    /// waiting, the handshake is re-sent every `ackResendInterval`: the Mac re-answers a
    /// retransmission from its cached receipt instead of treating it as a second link.
    private func awaitDesktopAck(timeout: Duration, resend: (() -> Void)? = nil) async -> Bool {
        let deadline = ContinuousClock.now + timeout
        var nextResendAt = ContinuousClock.now + Self.ackResendInterval
        while ackReceivedAtMs == nil {
            guard ContinuousClock.now < deadline, !Task.isCancelled else { return false }
            if let resend, ContinuousClock.now >= nextResendAt {
                resend()
                nextResendAt = ContinuousClock.now + Self.ackResendInterval
            }
            try? await Task.sleep(for: Self.ackPollInterval)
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
        pushProfile(record)
        // The voucher vault is an actor; the wallet catch-up runs as the next main-actor turn.
        Task { [weak self] in await self?.pushGiftCards(record) }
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
        routingArmed = false
        routingJSON.removeAll()
        profileSignature = nil
        giftCardsSignature = nil
        ackReceivedAtMs = nil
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
                await self.diffRouting(record)
                self.diffRoster(record)
                self.diffEntitlement(record)
                self.diffProfile(record)
                await self.diffGiftCards(record)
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
        } else if let ack = PopopxLinkAck.parse(text) {
            if ack.matches(expectedDeviceId: target?.deviceId) {
                ackReceivedAtMs = nowMs()
                PopopxSyncJournal.shared.note("Desktop acknowledged (\(ack.deviceId?.prefix(16) ?? "unknown"))")
            } else {
                PopopxSyncJournal.shared.note("Link receipt from another desktop ignored")
            }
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
        // Identity and wallet ride the same early path: the Mac applies PROFILE on phase one, and
        // the sealed gift-card snapshot is one datagram.
        pushProfile(record)
        await pushGiftCards(record)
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

    /// Sends one envelope. While the phase-two routing gate is armed, a roster row with cached
    /// routing data goes out with its sealed `route` field attached; the base payload (and thus
    /// the diff signature) is untouched, so an absent route never causes resend churn.
    private func sendEnvelope(_ record: PopopxLinkedDesktop, _ envelope: PopopxSyncEnvelope) -> Bool {
        var outgoing = envelope
        if routingArmed, Self.routingKinds.contains(envelope.kind),
           let recordToken = token, let routeJSON = routingJSON[envelope.id],
           let routed = PopopxDeviceSyncOps.routeEnvelope(envelope, routeJSON: routeJSON, token: recordToken) {
            outgoing = routed
        }
        let ok = channel.send(host: record.lanAddress, port: record.syncPort, text: PopopxSyncWire.encode(outgoing))
        if ok { PopopxSyncJournal.shared.sent(envelope.kind.rawValue) }
        return ok
    }

    // MARK: Phase-two routing burst

    /// The activation burst: the first tick that observes an active remote-control session
    /// ("Use from desktop") builds every roster row's routing blob — peer links, session
    /// identifiers, group links and member tables — re-sends the whole roster with those sealed
    /// blobs attached, and re-announces identity and wallet. Until this fires, `sendEnvelope`
    /// ships plain roster rows with no address material at all.
    private func diffRouting(_ record: PopopxLinkedDesktop) async {
        guard !routingArmed, ChatModel.shared.activeRemoteCtrl else { return }
        routingArmed = true
        let chats = ChatModel.shared.chats
        routingJSON = await PopopxDeviceSyncOps.buildRoutingJSON(chats: chats)
        var sent = 0
        for envelope in PopopxDeviceSyncOps.exportRoster(chats: chats) {
            if sendEnvelope(record, envelope) {
                rosterSignatures[envelope.id] = rosterSignature(envelope)
                rosterEnvelopes[envelope.id] = envelope
                PopopxSyncJournal.shared.bumpRosterOut()
                sent += 1
            }
        }
        PopopxSyncJournal.shared.note("Desktop session active: routing roster pushed (\(sent) rows)")
        pushProfile(record)
        await pushGiftCards(record)
    }

    // MARK: Profile snapshot

    private func pushProfile(_ record: PopopxLinkedDesktop) {
        guard let snapshot = PopopxDeviceSyncOps.currentProfileSnapshot() else { return }
        let envelope = PopopxDeviceSyncOps.profileEnvelope(snapshot)
        if sendEnvelope(record, envelope) {
            profileSignature = PopopxDeviceSyncOps.profileSignature(snapshot)
        }
    }

    private func diffProfile(_ record: PopopxLinkedDesktop) {
        guard let snapshot = PopopxDeviceSyncOps.currentProfileSnapshot(),
              PopopxDeviceSyncOps.profileSignature(snapshot) != profileSignature else { return }
        pushProfile(record)
    }

    // MARK: Gift cards snapshot

    private func pushGiftCards(_ record: PopopxLinkedDesktop) async {
        guard let recordToken = token else { return }
        let snapshot = await PopopxDeviceSyncOps.currentGiftCardsSnapshot()
        guard let envelope = PopopxDeviceSyncOps.giftCardsEnvelope(snapshot, token: recordToken) else { return }
        if sendEnvelope(record, envelope) {
            giftCardsSignature = PopopxDeviceSyncOps.giftCardsSignature(snapshot)
        }
    }

    /// A mint or a redemption changes a voucher's state or timestamps; the wallet signature on
    /// the existing 5 s tick catches both without teaching every commerce call site about sync.
    private func diffGiftCards(_ record: PopopxLinkedDesktop) async {
        let snapshot = await PopopxDeviceSyncOps.currentGiftCardsSnapshot()
        guard PopopxDeviceSyncOps.giftCardsSignature(snapshot) != giftCardsSignature else { return }
        await pushGiftCards(record)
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
