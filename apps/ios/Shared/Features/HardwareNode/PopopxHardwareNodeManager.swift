//
//  PopopxHardwareNodeManager.swift
//  POPOPX (iOS)
//
//  Main-actor owner of the ESP32 hardware node feature: pairing over the PXQ1 QR code
//  and PXH1/PXA1 handshake, the BLE frame pipeline, the 61-byte native bridge carrier
//  and BRIDGED_ACK receipts, and the sealed PPV1 relay provisioning flow.
//
//  The phone never reads the node's vault and never displays relay hosts, queues or
//  keys: configuration exists only inside the sealed PPV1 blob sent to the node.
//

import Combine
import CryptoKit
import Foundation
import os
import POPOPXChat
import PopopxMeshKit
import SwiftUI

private let hardwareLog = Logger(subsystem: "com.popopxchat.popopx", category: "hardware")

enum PopopxHardwareScanPhase: String, Sendable {
    case pair
    case reconnect
}

struct PopopxHardwareScanTelemetry: Equatable, Sendable {
    let phase: PopopxHardwareScanPhase
    let scanLockMs: Int
    let filteredNonHardwareCount: Int
}

// MARK: - Contact directory

/// Lock-guarded mirror of the hardware friend contact ids for non-isolated callers
/// (message send, chat loading, list presentation). Only ids derived from paired
/// friends live here; the node id itself never leaves the main actor.
final class PopopxHardwareContactRegistry: @unchecked Sendable {
    private let lock = NSLock()
    private var contactIDs: Set<Int64> = []

    func replace(_ ids: Set<Int64>) {
        lock.lock()
        contactIDs = ids
        lock.unlock()
    }

    func contains(_ contactId: Int64) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return contactIDs.contains(contactId)
    }
}

enum PopopxHardwareContactDirectory {
    private static let registry = PopopxHardwareContactRegistry()

    static func replace(_ ids: Set<Int64>) {
        registry.replace(ids)
    }

    static func contains(_ contactId: Int64) -> Bool {
        registry.contains(contactId)
    }
}

/// The hardware contact id behind a chat id (`"@<id>"`), or nil for any other chat.
func popopxHardwareContactId(fromChatId chatId: ChatId) -> Int64? {
    guard chatId.hasPrefix("@"),
          let contactId = Int64(chatId.dropFirst()),
          PopopxHardwareContactDirectory.contains(contactId)
    else { return nil }
    return contactId
}

// MARK: - Manager

@MainActor
final class PopopxHardwareNodeManager: ObservableObject {
    static let shared = PopopxHardwareNodeManager()
    static let maxLedgerEntries = 1_000

    enum ConnectionState: Equatable {
        case disconnected
        case connecting(nodeID: String)
        case connected(nodeID: String)

        var nodeID: String? {
            switch self {
            case .disconnected:
                return nil
            case let .connecting(nodeID):
                return nodeID
            case let .connected(nodeID):
                return nodeID
            }
        }
    }

    private enum HardwareOperation {
        case pair
        case provision
        case send
    }

    @Published private(set) var friends: [PopopxHardwareFriend] = []
    @Published private(set) var connectionState: ConnectionState = .disconnected
    @Published private(set) var provisionRecords: [String: PopopxHardwareProvisionRecord] = [:]
    @Published private(set) var isProvisioning = false
    @Published private(set) var isPairing = false
    @Published private(set) var lastError: PopopxHardwareNodeError?
    private(set) var lastScanTelemetry: PopopxHardwareScanTelemetry?

    private let persistence: PopopxHardwarePersisting
    private let linkFactory: () -> PopopxHardwareBLELink
    private let phoneIdentityProvider: (() throws -> PopopxHardwarePairIdentity)?
    private let activeRelayProvider: (() async -> PopopxHardwareActiveRelayConfig)?
    private let randomBytesProvider: (Int) -> Data
    private let usesChatIntegration: Bool
    private let nowProvider: () -> UInt64

    private var friendMeta: [String: PopopxHardwareFriendMeta] = [:]
    private var ledger: [PopopxHardwareLedgerEntry] = []
    private var provisionedNodeIDs: Set<String> = []
    private var oneTapFlights: [String: ProvisionFlight] = [:]
    private var provisionFlights: [String: ProvisionFlight] = [:]

    private var activeLink: PopopxHardwareBLELink?
    private var activeNodeID: String?
    private var linkGeneration = 0

    private var inboundAssembler = PopopxHardwareInboundAssembler()
    private var inboundQueue: [Data] = []
    private var inboundDrainRunning = false
    private var inboundGeneration = 0

    private var activeOperation: HardwareOperation?
    private var pairWaiter: PairWaiter?
    private var provisionWaiter: ProvisionWaiter?

    private struct PairWaiter {
        let id: UUID
        let nodeID: String
        let continuation: CheckedContinuation<PopopxHardwarePairAck, Error>
        let timeoutTask: Task<Void, Never>
    }

    private struct ProvisionWaiter {
        let id: UUID
        let nodeID: String
        let friend: PopopxHardwareFriend
        let phone: PopopxHardwarePairIdentity
        let continuation: CheckedContinuation<Void, Error>
        let timeoutTask: Task<Void, Never>
    }

    private struct ProvisionFlight {
        let id: UUID
        let task: Task<Void, Error>
    }

    init(
        persistence: PopopxHardwarePersisting = PopopxHardwareDefaultsStore(),
        linkFactory: @escaping () -> PopopxHardwareBLELink = { PopopxHardwareBLECentralLink() },
        phoneIdentityProvider: (() throws -> PopopxHardwarePairIdentity)? = nil,
        activeRelayProvider: (() async -> PopopxHardwareActiveRelayConfig)? = nil,
        randomBytesProvider: @escaping (Int) -> Data = { count in
            var generator = SystemRandomNumberGenerator()
            return Data((0..<max(count, 0)).map { _ in UInt8.random(in: 0...255, using: &generator) })
        },
        usesChatIntegration: Bool = true,
        nowProvider: @escaping () -> UInt64 = { PopopxMeshPacket.nowMillis }
    ) {
        self.persistence = persistence
        self.linkFactory = linkFactory
        self.phoneIdentityProvider = phoneIdentityProvider
        self.activeRelayProvider = activeRelayProvider
        self.randomBytesProvider = randomBytesProvider
        self.usesChatIntegration = usesChatIntegration
        self.nowProvider = nowProvider
        loadPersistedState()
    }

    // MARK: - Persistence

    private func loadPersistedState() {
        if let metaData = persistence.loadFriendMeta(),
           let decoded = try? JSONDecoder().decode([String: PopopxHardwareFriendMeta].self, from: metaData) {
            friendMeta = decoded
        }
        if let archive = persistence.loadFriendsArchive(),
           let decoded = try? PopopxHardwareFriendArchive.decode(archive) {
            friends = enriched(decoded)
        }
        if let ledgerData = persistence.loadLedger(),
           let decoded = try? JSONDecoder().decode([PopopxHardwareLedgerEntry].self, from: ledgerData) {
            ledger = Array(decoded.suffix(Self.maxLedgerEntries))
        }
        if let recordsData = persistence.loadProvisionRecords(),
           let decoded = try? JSONDecoder().decode([String: PopopxHardwareProvisionRecord].self, from: recordsData) {
            provisionRecords = decoded
        }
        provisionedNodeIDs = Set(friends.compactMap { friend in
            let contactId = PopopxHardwareContactID.contactId(forNodeID: friend.nodeID)
            if friendMeta[friend.nodeID]?.relayConfiguredAtMs != nil || provisionRecords[String(contactId)] != nil {
                return friend.nodeID
            }
            return nil
        })
        refreshDirectory()
    }

    private func enriched(_ list: [PopopxHardwareFriend]) -> [PopopxHardwareFriend] {
        list.map { friend in
            var copy = friend
            if let meta = friendMeta[friend.nodeID] {
                copy.displayName = meta.displayName ?? copy.displayName
                copy.peripheralIdentifier = meta.peripheralIdentifier ?? copy.peripheralIdentifier
            }
            return copy
        }
    }

    private func refreshDirectory() {
        PopopxHardwareContactDirectory.replace(
            Set(friends.map { PopopxHardwareContactID.contactId(forNodeID: $0.nodeID) })
        )
    }

    private func persistFriends(_ list: [PopopxHardwareFriend]) throws {
        do {
            let data = try PopopxHardwareFriendArchive.encode(list)
            guard persistence.saveFriendsArchive(data) else {
                throw PopopxHardwareNodeError.storage
            }
        } catch {
            throw PopopxHardwareNodeError.map(error, fallback: .storage)
        }
    }

    private func persistMeta(_ meta: [String: PopopxHardwareFriendMeta]) throws {
        do {
            let data = try JSONEncoder().encode(meta)
            guard persistence.saveFriendMeta(data) else {
                throw PopopxHardwareNodeError.storage
            }
        } catch {
            throw PopopxHardwareNodeError.map(error, fallback: .storage)
        }
    }

    private func persistLedger() throws {
        do {
            let data = try JSONEncoder().encode(ledger)
            guard persistence.saveLedger(data) else {
                throw PopopxHardwareNodeError.storage
            }
        } catch {
            throw PopopxHardwareNodeError.map(error, fallback: .storage)
        }
    }

    private func persistLedgerBestEffort() {
        do {
            try persistLedger()
        } catch {
            let mapped = PopopxHardwareNodeError.map(error, fallback: .storage)
            hardwareLog.error("hardware_persist failed kind=ledger code=\(mapped.diagnosticCode, privacy: .public)")
        }
    }

    private func persistProvisionRecords(_ records: [String: PopopxHardwareProvisionRecord]) throws {
        do {
            let data = try JSONEncoder().encode(records)
            guard persistence.saveProvisionRecords(data) else {
                throw PopopxHardwareNodeError.storage
            }
        } catch {
            throw PopopxHardwareNodeError.map(error, fallback: .storage)
        }
    }

    private func appendLedgerEntry(_ entry: PopopxHardwareLedgerEntry) {
        ledger.append(entry)
        if ledger.count > Self.maxLedgerEntries {
            ledger.removeFirst(ledger.count - Self.maxLedgerEntries)
        }
        persistLedgerBestEffort()
    }

    // MARK: - Phone identity

    private func loadOrCreatePhoneIdentity() throws -> PopopxHardwarePairIdentity {
        if let provider = phoneIdentityProvider {
            do {
                return try provider()
            } catch {
                throw PopopxHardwareNodeError.map(error, fallback: .storage)
            }
        }
        if let data = persistence.loadPhoneIdentity() {
            do {
                let snapshot = try PopopxHardwareIdentitySnapshot(decoding: data)
                guard let identity = snapshot.identity else {
                    throw PopopxHardwareNodeError.storage
                }
                return identity
            } catch {
                throw PopopxHardwareNodeError.map(error, fallback: .storage)
            }
        }
        let raw = UUID().uuidString.replacingOccurrences(of: "-", with: "")
        let identity: PopopxHardwarePairIdentity
        do {
            identity = try PopopxHardwarePairIdentity.generate(id: "PPX-IOS-" + String(raw.prefix(16)))
        } catch {
            throw PopopxHardwareNodeError.map(error, fallback: .crypto)
        }
        let snapshot = PopopxHardwareIdentitySnapshot(identity: identity)
        do {
            let encoded = try snapshot.encoded()
            guard persistence.savePhoneIdentity(encoded) else {
                throw PopopxHardwareNodeError.storage
            }
        } catch {
            throw PopopxHardwareNodeError.map(error, fallback: .storage)
        }
        return identity
    }

    private func loadPhoneIdentityIfPresent() -> PopopxHardwarePairIdentity? {
        if let provider = phoneIdentityProvider {
            return try? provider()
        }
        guard let data = persistence.loadPhoneIdentity(),
              let snapshot = try? PopopxHardwareIdentitySnapshot(decoding: data)
        else { return nil }
        return snapshot.identity
    }

    // MARK: - Lookup

    nonisolated func isHardwareContact(_ contactId: Int64) -> Bool {
        PopopxHardwareContactID.isHardwareRange(contactId)
            && PopopxHardwareContactDirectory.contains(contactId)
    }

    func friend(forNodeID nodeID: String) -> PopopxHardwareFriend? {
        friends.first(where: { $0.nodeID == nodeID })
    }

    func friend(forContactId contactId: Int64) -> PopopxHardwareFriend? {
        guard PopopxHardwareContactID.isHardwareRange(contactId) else { return nil }
        return friends.first(where: { PopopxHardwareContactID.contactId(forNodeID: $0.nodeID) == contactId })
    }

    func provisionRecord(forContactId contactId: Int64) -> PopopxHardwareProvisionRecord? {
        provisionRecords[String(contactId)]
    }

    func provisionEntryState(forNodeID nodeID: String) -> PopopxHardwareProvisionEntryState {
        let normalized = nodeID.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !normalized.isEmpty else { return .notConfigured }
        let recordProvisioned: Bool
        if let friend = friend(forNodeID: normalized) {
            let contactId = PopopxHardwareContactID.contactId(forNodeID: friend.nodeID)
            recordProvisioned = provisionRecords[String(contactId)] != nil
        } else {
            recordProvisioned = false
        }
        return popopxHardwareProvisionEntryState(
            nodeID: normalized,
            provisionedNodeIDs: provisionedNodeIDs,
            relayConfiguredAtMs: friendMeta[normalized]?.relayConfiguredAtMs,
            runtimeProvisioned: provisionedNodeIDs.contains(normalized) || recordProvisioned
        )
    }

    func isProvisioned(nodeID: String) -> Bool {
        provisionEntryState(forNodeID: nodeID) == .configured
    }

    func isProvisioned(contactId: Int64) -> Bool {
        guard let friend = friend(forContactId: contactId) else { return false }
        return isProvisioned(nodeID: friend.nodeID)
    }

    func displayName(for friend: PopopxHardwareFriend) -> String {
        let trimmed = (friend.displayName ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed.isEmpty {
            return String(trimmed.prefix(60))
        }
        return String(
            format: NSLocalizedString("Hardware node %@", comment: "Hardware node: default display name"),
            friend.nodeID
        )
    }

    // MARK: - Pairing (PXQ1 + PXH1/PXA1)

    func pair(qr: PopopxHardwarePairQR, code: String) async throws -> PopopxHardwareFriend {
        guard activeOperation == nil else {
            lastError = .busy
            throw PopopxHardwareNodeError.busy
        }
        guard let parsedCode = PopopxHardwarePairCode.parse(code) else {
            lastError = .invalidCode
            throw PopopxHardwareNodeError.invalidCode
        }
        let now = nowProvider()
        do {
            try qr.verify(nowMs: now)
        } catch {
            let mapped = PopopxHardwareNodeError.map(error, fallback: .invalidQR)
            lastError = mapped
            throw mapped
        }
        guard parsedCode == qr.code else {
            lastError = .codeMismatch
            throw PopopxHardwareNodeError.codeMismatch
        }
        let existing = friends.first(where: { $0.nodeID == qr.nodeID })
        if existing == nil, friends.count >= PopopxHardwareFriendArchive.maxFriends {
            lastError = .full
            throw PopopxHardwareNodeError.full
        }
        activeOperation = .pair
        isPairing = true
        lastError = nil
        var openedLink = false
        defer {
            activeOperation = nil
            isPairing = false
        }
        do {
            let phone = try loadOrCreatePhoneIdentity()
            let hello = try PopopxHardwarePairHello.create(
                phone: phone,
                qr: qr,
                code: parsedCode,
                timestampMs: now
            )
            let requestPacket = try PopopxHardwarePacketComposer.pairingRequestPacket(
                payload: hello.packet,
                phone: phone,
                nodeX25519PublicKey: qr.nodeX25519Public,
                timestampMs: now,
                ttl: PopopxHardwareNodeProtocol.directTTL
            )
            let preferred = existing?.peripheralIdentifier.flatMap { UUID(uuidString: $0) }
            let link = try await openLink(
                nodeID: qr.nodeID,
                preferredPeripheralID: preferred,
                phase: .pair
            )
            openedLink = true
            let ack = try await exchangePairAck(
                link: link,
                qr: qr,
                packet: requestPacket,
                timeout: 12
            )
            do {
                try ack.verify(qr: qr, hello: hello.hello, nowMs: nowProvider())
            } catch {
                throw PopopxHardwareNodeError.map(error, fallback: .pairingRejected)
            }
            let pairedAt = nowProvider()
            var friend = try PopopxHardwareFriend(
                qr: qr,
                pairedAtMs: pairedAt,
                peripheralIdentifier: link.peripheralIdentifier
            )
            if let existing {
                friend.displayName = existing.displayName ?? friendMeta[existing.nodeID]?.displayName
                friend.peripheralIdentifier = link.peripheralIdentifier ?? existing.peripheralIdentifier
            }
            var updated = friends.filter { $0.nodeID != friend.nodeID }
            updated.append(friend)
            try persistFriends(updated)
            var metas = friendMeta
            metas[friend.nodeID] = PopopxHardwareFriendMeta(
                peripheralIdentifier: friend.peripheralIdentifier,
                displayName: friend.displayName,
                relayConfiguredAtMs: nil
            )
            try persistMeta(metas)
            let contactId = PopopxHardwareContactID.contactId(forNodeID: friend.nodeID)
            var records = provisionRecords
            let removedRecord = records.removeValue(forKey: String(contactId)) != nil
            if removedRecord {
                try persistProvisionRecords(records)
            }
            friendMeta = metas
            provisionRecords = records
            provisionedNodeIDs.remove(friend.nodeID)
            friends = updated
            lastError = nil
            refreshDirectory()
            ensureChat(for: friend)
            hardwareLog.notice(
                "hardware_paired node=\(Self.shortNodeID(friend.nodeID), privacy: .public) caps=\(friend.caps.rawValue, privacy: .public)"
            )
            return friend
        } catch {
            let mapped = PopopxHardwareNodeError.map(error, fallback: .pairingRejected)
            lastError = mapped
            hardwareLog.error("hardware_pair failed code=\(mapped.diagnosticCode, privacy: .public)")
            if openedLink {
                closeActiveLink()
            }
            throw mapped
        }
    }

    private func exchangePairAck(
        link: PopopxHardwareBLELink,
        qr: PopopxHardwarePairQR,
        packet: PopopxMeshPacket,
        timeout: TimeInterval
    ) async throws -> PopopxHardwarePairAck {
        let frames: [Data]
        do {
            frames = try PopopxHardwarePacketComposer.frames(
                for: packet,
                maxFrameBytes: link.maximumFrameBytes
            )
        } catch {
            throw PopopxHardwareNodeError.map(error, fallback: .pairingRejected)
        }
        let waiterID = UUID()
        do {
            return try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<PopopxHardwarePairAck, Error>) in
                let seconds = max(timeout, 0.1)
                let timeoutTask = Task { @MainActor [weak self] in
                    try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
                    guard !Task.isCancelled else { return }
                    self?.failPairWaiter(id: waiterID, error: .timeout)
                }
                pairWaiter = PairWaiter(
                    id: waiterID,
                    nodeID: qr.nodeID,
                    continuation: continuation,
                    timeoutTask: timeoutTask
                )
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    do {
                        try await link.writeFrames(frames, timeout: min(seconds, 10))
                    } catch {
                        let mapped = PopopxHardwareNodeError.map(error, fallback: .writeFailed)
                        self.failPairWaiter(id: waiterID, error: mapped)
                    }
                }
            }
        } catch {
            throw PopopxHardwareNodeError.map(error, fallback: .pairingRejected)
        }
    }

    private func succeedPairWaiter(_ ack: PopopxHardwarePairAck) {
        guard let waiter = pairWaiter else { return }
        if waiter.nodeID != ack.nodeID {
            failPairWaiter(id: waiter.id, error: .pairingRejected)
            return
        }
        pairWaiter = nil
        waiter.timeoutTask.cancel()
        waiter.continuation.resume(returning: ack)
    }

    private func failPairWaiter(id: UUID? = nil, error: PopopxHardwareNodeError) {
        guard let waiter = pairWaiter else { return }
        if let id, waiter.id != id { return }
        pairWaiter = nil
        waiter.timeoutTask.cancel()
        waiter.continuation.resume(throwing: error)
    }

    // MARK: - Sending (61B native bridge carrier)

    func sendText(contactId: Int64, text: String) async throws -> [ChatItem] {
        guard activeOperation == nil else {
            lastError = .busy
            throw PopopxHardwareNodeError.busy
        }
        guard let friend = friend(forContactId: contactId) else {
            lastError = .notPaired
            throw PopopxHardwareNodeError.notPaired
        }
        guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            return []
        }
        activeOperation = .send
        lastError = nil
        defer { activeOperation = nil }
        do {
            let phone = try loadOrCreatePhoneIdentity()
            let sentAt = nowProvider()
            let messageID: String
            let packet: PopopxMeshPacket
            do {
                let built = try PopopxHardwareMessageBuilder.nativeMessage(
                    text: text,
                    phone: phone,
                    friend: friend,
                    sentAtMs: sentAt
                )
                messageID = built.messageID
                packet = built.packet
            } catch {
                throw PopopxHardwareNodeError.map(error, fallback: .payloadTooLarge)
            }
            let preferred = friend.peripheralIdentifier.flatMap { UUID(uuidString: $0) }
            let link = try await openLink(
                nodeID: friend.nodeID,
                preferredPeripheralID: preferred,
                phase: .reconnect
            )
            let frames: [Data]
            do {
                frames = try PopopxHardwarePacketComposer.frames(
                    for: packet,
                    maxFrameBytes: link.maximumFrameBytes
                )
            } catch {
                throw PopopxHardwareNodeError.map(error, fallback: .payloadTooLarge)
            }
            do {
                try await link.writeFrames(frames, timeout: 10)
            } catch {
                throw PopopxHardwareNodeError.map(error, fallback: .writeFailed)
            }
            let safeMs = min(sentAt, UInt64(Int64.max / 2_000))
            let localItemId = PopopxMeshOptimisticEntry.localItemId(
                createdAtMs: Int64(safeMs),
                tail: Int.random(in: 0..<1_000)
            )
            let entry = PopopxHardwareLedgerEntry(
                messageId: messageID,
                contactId: contactId,
                localItemId: localItemId,
                timestampMs: sentAt,
                text: text,
                inbound: false,
                delivered: false,
                read: true
            )
            appendLedgerEntry(entry)
            ensureChat(for: friend)
            hardwareLog.notice(
                "hardware_sent node=\(Self.shortNodeID(friend.nodeID), privacy: .public) msg=\(messageID.prefix(8), privacy: .public) bytes=\(text.utf8.count, privacy: .public)"
            )
            if usesChatIntegration, let chat = ChatModel.shared.getContactChat(contactId) {
                let item = makeItem(from: entry)
                ChatModel.shared.addChatItem(chat.chatInfo, item)
                return [item]
            }
            return []
        } catch {
            let mapped = PopopxHardwareNodeError.map(error, fallback: .writeFailed)
            lastError = mapped
            hardwareLog.error("hardware_send failed code=\(mapped.diagnosticCode, privacy: .public)")
            throw mapped
        }
    }

    // MARK: - Provisioning (one-tap PPV1, sealed)

    private static let fallbackScanTimeout: TimeInterval = 8
    /// A cached peripheral identifier goes stale after a device reset or BLE address rotation. A
    /// reconnect must not sit on the full 12 s direct-connect timeout before scanning; the fallback
    /// scan can rediscover the node and switch addresses within a few seconds.
    static let reconnectDirectConnectTimeout: TimeInterval = 3.5

    static func liveActiveRelayConfig() async -> PopopxHardwareActiveRelayConfig {
        var smp: [String] = []
        var xftp: [String] = []
        var seenSMP = Set<String>()
        var seenXFTP = Set<String>()

        func usable(
            _ raw: String,
            kind: PopopxHardwareRelayEndpoint.Kind
        ) -> (value: String, key: String)? {
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            guard let endpoint = PopopxHardwareProvisionMapping.parseBaseEndpoint(
                trimmed,
                expectedKind: kind
            ), let identity = endpoint.identity, !identity.isEmpty else { return nil }
            let host = endpoint.host.lowercased()
            guard host != "localhost",
                  !host.hasSuffix(".example.invalid"),
                  !host.hasSuffix(".onion")
            else { return nil }
            return (
                trimmed,
                "\(identity)|\(host)|\(endpoint.port)"
            )
        }

        func append(_ raw: String, kind: PopopxHardwareRelayEndpoint.Kind) {
            guard let entry = usable(raw, kind: kind) else { return }
            switch kind {
            case .smp:
                if seenSMP.insert(entry.key).inserted { smp.append(entry.value) }
            case .xftp:
                if seenXFTP.insert(entry.key).inserted { xftp.append(entry.value) }
            }
        }

        do {
            for servers in try await getUserServers() {
                for server in servers.smpServers where server.enabled && !server.deleted && !server.isEmpty {
                    append(server.server, kind: .smp)
                }
                for server in servers.xftpServers where server.enabled && !server.deleted && !server.isEmpty {
                    append(server.server, kind: .xftp)
                }
            }
        } catch {
            hardwareLog.error("hardware_relay_servers unavailable")
        }
        if smp.isEmpty || xftp.isEmpty {
            do {
                if let address = try await apiGetUserAddressAsync() {
                    let link = address.connLinkContact.connFullLink
                    if smp.isEmpty,
                       let raw = PopopxHardwareProvisionMapping.addressParameter(
                           named: "smp",
                           fromContactLink: link
                       ) {
                        append(raw, kind: .smp)
                    }
                    if xftp.isEmpty,
                       let raw = PopopxHardwareProvisionMapping.addressParameter(
                           named: "xftp",
                           fromContactLink: link
                       ) {
                        append(raw, kind: .xftp)
                    }
                }
            } catch {
                hardwareLog.error("hardware_relay_address unavailable")
            }
        }
        if smp.isEmpty {
            let officialLinks: [String?] = [
                PopopxOfficialLinks.officialChannelURI,
                PopopxOfficialLinks.officialBotURI,
                PopopxOfficialLinks.teamURL?.absoluteString
            ]
            for link in officialLinks.compactMap({ $0 }) {
                if let base = PopopxHardwareProvisionMapping.bootstrapRelayBase(
                    fromOfficialLink: link
                ) {
                    append(base, kind: .smp)
                } else if let raw = PopopxHardwareProvisionMapping.addressParameter(
                    named: "smp",
                    fromContactLink: link
                ) {
                    append(raw, kind: .smp)
                }
            }
        }
        return PopopxHardwareActiveRelayConfig(smpServers: smp, xftpServers: xftp)
    }

    func provisionOneTap(contactId: Int64) async throws {
        guard let friend = friend(forContactId: contactId) else {
            lastError = .notPaired
            throw PopopxHardwareNodeError.notPaired
        }
        let key = friend.nodeID.trimmingCharacters(in: .whitespacesAndNewlines)
        if let existing = oneTapFlights[key] {
            try await existing.task.value
            return
        }
        guard activeOperation == nil else {
            lastError = .busy
            throw PopopxHardwareNodeError.busy
        }
        activeOperation = .provision
        isProvisioning = true
        lastError = nil
        let flightID = UUID()
        let task: Task<Void, Error> = Task { @MainActor [weak self] in
            guard let self else { throw PopopxHardwareNodeError.cancelled }
            defer {
                if self.oneTapFlights[key]?.id == flightID {
                    self.oneTapFlights.removeValue(forKey: key)
                }
                if self.oneTapFlights.isEmpty {
                    self.isProvisioning = false
                    if self.activeOperation == .provision {
                        self.activeOperation = nil
                    }
                }
            }
            do {
                try await self.performOneTapProvision(nodeID: friend.nodeID, contactId: contactId)
                self.lastError = nil
            } catch {
                let mapped = PopopxHardwareNodeError.map(error, fallback: .provisionRejected)
                self.lastError = mapped
                hardwareLog.error("hardware_provision failed code=\(mapped.diagnosticCode, privacy: .public)")
                throw mapped
            }
        }
        oneTapFlights[key] = ProvisionFlight(id: flightID, task: task)
        try await task.value
    }

    private func performOneTapProvision(nodeID: String, contactId: Int64) async throws {
        guard let friend = friend(forNodeID: nodeID) else {
            throw PopopxHardwareNodeError.notPaired
        }
        let phone = try loadOrCreatePhoneIdentity()
        let active: PopopxHardwareActiveRelayConfig
        if let provider = activeRelayProvider {
            active = await provider()
        } else {
            active = await Self.liveActiveRelayConfig()
        }
        guard self.friend(forNodeID: nodeID) != nil else {
            throw PopopxHardwareNodeError.notPaired
        }
        guard var provision = PopopxHardwareOneTapProvisioning.generate(
            nodeID: friend.nodeID,
            active: active,
            randomBytes: randomBytesProvider
        ) else {
            if active.smpServers.isEmpty && active.xftpServers.isEmpty {
                throw PopopxHardwareNodeError.noRelayAvailable
            }
            throw PopopxHardwareNodeError.invalidConfig
        }
        let hasSMP = provision.smp != nil
        let hasXFTP = provision.xftp != nil
        var encoded = Data()
        let digest: String
        let packet: PopopxMeshPacket
        do {
            encoded = try provision.encoded()
            digest = Self.sha256Hex(encoded)
            packet = try PopopxHardwareMessageBuilder.provisioningPacket(
                provisionBytes: encoded,
                phone: phone,
                friend: friend
            ).packet
        } catch {
            PopopxHardwareOneTapProvisioning.wipe(&provision)
            Self.zeroData(&encoded)
            throw PopopxHardwareNodeError.map(error, fallback: .invalidConfig)
        }
        PopopxHardwareOneTapProvisioning.wipe(&provision)
        Self.zeroData(&encoded)
        try await submitEncodedProvision(
            nodeID: friend.nodeID,
            contactId: contactId,
            friend: friend,
            phone: phone,
            packet: packet,
            digest: digest,
            hasSMP: hasSMP,
            hasXFTP: hasXFTP
        )
    }

    private func submitEncodedProvision(
        nodeID: String,
        contactId: Int64,
        friend: PopopxHardwareFriend,
        phone: PopopxHardwarePairIdentity,
        packet: PopopxMeshPacket,
        digest: String,
        hasSMP: Bool,
        hasXFTP: Bool
    ) async throws {
        let flightKey = nodeID + ":" + digest
        if let existing = provisionFlights[flightKey] {
            try await existing.task.value
            return
        }
        let flightID = UUID()
        let task: Task<Void, Error> = Task { @MainActor [weak self] in
            guard let self else { throw PopopxHardwareNodeError.cancelled }
            defer {
                if self.provisionFlights[flightKey]?.id == flightID {
                    self.provisionFlights.removeValue(forKey: flightKey)
                }
            }
            try await self.exchangeProvisionLocked(
                nodeID: nodeID,
                contactId: contactId,
                friend: friend,
                phone: phone,
                packet: packet,
                hasSMP: hasSMP,
                hasXFTP: hasXFTP
            )
        }
        provisionFlights[flightKey] = ProvisionFlight(id: flightID, task: task)
        try await task.value
    }

    private func exchangeProvisionLocked(
        nodeID: String,
        contactId: Int64,
        friend: PopopxHardwareFriend,
        phone: PopopxHardwarePairIdentity,
        packet: PopopxMeshPacket,
        hasSMP: Bool,
        hasXFTP: Bool
    ) async throws {
        var openedLink = false
        do {
            let preferred = friend.peripheralIdentifier.flatMap { UUID(uuidString: $0) }
            let link = try await openLink(
                nodeID: nodeID,
                preferredPeripheralID: preferred,
                phase: .reconnect
            )
            openedLink = true
            try await exchangeProvisionReply(
                link: link,
                friend: friend,
                phone: phone,
                packet: packet,
                timeout: 15
            )
            try markProvisioned(
                nodeID: nodeID,
                contactId: contactId,
                peripheralIdentifier: link.peripheralIdentifier,
                hasSMP: hasSMP,
                hasXFTP: hasXFTP
            )
        } catch {
            if openedLink {
                closeActiveLink()
            }
            throw PopopxHardwareNodeError.map(error, fallback: .provisionRejected)
        }
    }

    private func markProvisioned(
        nodeID: String,
        contactId: Int64,
        peripheralIdentifier: String?,
        hasSMP: Bool,
        hasXFTP: Bool
    ) throws {
        let now = max(nowProvider(), 1)
        var metas = friendMeta
        var meta = metas[nodeID] ?? PopopxHardwareFriendMeta(
            peripheralIdentifier: peripheralIdentifier ?? friend(forNodeID: nodeID)?.peripheralIdentifier,
            displayName: friend(forNodeID: nodeID)?.displayName
        )
        if let peripheralIdentifier {
            meta.peripheralIdentifier = peripheralIdentifier
        }
        if meta.displayName == nil {
            meta.displayName = friend(forNodeID: nodeID)?.displayName
        }
        meta.relayConfiguredAtMs = now
        metas[nodeID] = meta
        var records = provisionRecords
        records[String(contactId)] = PopopxHardwareProvisionRecord(
            hasSMP: hasSMP,
            hasXFTP: hasXFTP,
            updatedAtMs: now
        )
        do {
            try persistProvisionRecords(records)
            try persistMeta(metas)
        } catch {
            throw PopopxHardwareNodeError.map(error, fallback: .storage)
        }
        friendMeta = metas
        provisionRecords = records
        provisionedNodeIDs.insert(nodeID)
        hardwareLog.notice(
            "hardware_provisioned node=\(Self.shortNodeID(nodeID), privacy: .public) smp=\(hasSMP, privacy: .public) xftp=\(hasXFTP, privacy: .public)"
        )
    }

    private func exchangeProvisionReply(
        link: PopopxHardwareBLELink,
        friend: PopopxHardwareFriend,
        phone: PopopxHardwarePairIdentity,
        packet: PopopxMeshPacket,
        timeout: TimeInterval
    ) async throws {
        let frames: [Data]
        do {
            frames = try PopopxHardwarePacketComposer.frames(
                for: packet,
                maxFrameBytes: link.maximumFrameBytes
            )
        } catch {
            throw PopopxHardwareNodeError.map(error, fallback: .provisionRejected)
        }
        let waiterID = UUID()
        do {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
                let seconds = max(timeout, 0.1)
                let timeoutTask = Task { @MainActor [weak self] in
                    try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
                    guard !Task.isCancelled else { return }
                    self?.failProvisionWaiter(id: waiterID, error: .timeout)
                }
                provisionWaiter = ProvisionWaiter(
                    id: waiterID,
                    nodeID: friend.nodeID,
                    friend: friend,
                    phone: phone,
                    continuation: continuation,
                    timeoutTask: timeoutTask
                )
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    do {
                        try await link.writeFrames(frames, timeout: min(seconds, 10))
                    } catch {
                        let mapped = PopopxHardwareNodeError.map(error, fallback: .writeFailed)
                        self.failProvisionWaiter(id: waiterID, error: mapped)
                    }
                }
            }
        } catch {
            throw PopopxHardwareNodeError.map(error, fallback: .provisionRejected)
        }
    }

    private func failProvisionWaiter(id: UUID? = nil, error: PopopxHardwareNodeError) {
        guard let waiter = provisionWaiter else { return }
        if let id, waiter.id != id { return }
        provisionWaiter = nil
        waiter.timeoutTask.cancel()
        waiter.continuation.resume(throwing: error)
    }

    private static func sha256Hex(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    private static func zeroData(_ data: inout Data) {
        guard !data.isEmpty else { return }
        data.withUnsafeMutableBytes { raw in
            guard let base = raw.baseAddress else { return }
            memset(base, 0, raw.count)
        }
        data.removeAll(keepingCapacity: false)
    }

    private static func shortNodeID(_ nodeID: String) -> String {
        let trimmed = nodeID.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? "unknown" : String(trimmed.prefix(8))
    }

    // MARK: - Link lifecycle

    private func openLink(
        nodeID: String,
        preferredPeripheralID: UUID?,
        phase: PopopxHardwareScanPhase,
        timeout: TimeInterval = 12
    ) async throws -> PopopxHardwareBLELink {
        if case let .connected(connectedID) = connectionState,
           connectedID == nodeID,
           let existing = activeLink {
            return existing
        }
        closeActiveLink()
        let generation = linkGeneration
        let link = linkFactory()
        activeLink = link
        activeNodeID = nodeID
        connectionState = .connecting(nodeID: nodeID)
        resetInboundPipeline()
        link.onEvent = { [weak self, weak link] event in
            Task { @MainActor [weak self, weak link] in
                guard let self, let link else { return }
                self.handleLinkEvent(event, link: link)
            }
        }
        do {
            try await connectWithScanFallback(
                link: link,
                nodeID: nodeID,
                preferredPeripheralID: preferredPeripheralID,
                phase: phase,
                timeout: timeout
            )
        } catch {
            let mapped = PopopxHardwareNodeError.map(error, fallback: .connectTimeout)
            if activeLink === link {
                link.onEvent = nil
                link.disconnect()
                activeLink = nil
                activeNodeID = nil
                connectionState = .disconnected
                linkGeneration += 1
                resetInboundPipeline()
            }
            throw mapped
        }
        guard activeLink === link, linkGeneration == generation else {
            link.onEvent = nil
            link.disconnect()
            throw PopopxHardwareNodeError.cancelled
        }
        connectionState = .connected(nodeID: nodeID)
        return link
    }

    private func connectWithScanFallback(
        link: PopopxHardwareBLELink,
        nodeID: String,
        preferredPeripheralID: UUID?,
        phase: PopopxHardwareScanPhase,
        timeout: TimeInterval
    ) async throws {
        lastScanTelemetry = nil
        let directStart = DispatchTime.now().uptimeNanoseconds
        let directTimeout: TimeInterval
        if phase == .reconnect, preferredPeripheralID != nil {
            directTimeout = min(timeout, Self.reconnectDirectConnectTimeout)
        } else {
            directTimeout = timeout
        }
        do {
            try await link.connect(preferredPeripheralID: preferredPeripheralID, timeout: directTimeout)
            let filtered = link.lastScanReport?.filteredNonHardwareCount ?? 0
            recordScanTelemetry(phase: phase, startedAt: directStart, filtered: filtered)
            refreshPeripheralIdentifier(nodeID: nodeID, identifier: link.peripheralIdentifier)
            return
        } catch {
            let directError = PopopxHardwareNodeError.map(error, fallback: .connectTimeout)
            guard Self.shouldScanFallback(after: directError) else { throw directError }
            let scanStart = DispatchTime.now().uptimeNanoseconds
            let scanned: [PopopxHardwareNearbyPeripheral]
            do {
                let knownIdentifiers = Set(
                    [preferredPeripheralID?.uuidString].compactMap { $0 }
                )
                scanned = try await link.scanNearby(
                    timeout: Self.fallbackScanTimeout,
                    knownPeripheralIdentifiers: knownIdentifiers
                )
            } catch {
                let filtered = link.lastScanReport?.filteredNonHardwareCount ?? 0
                recordScanTelemetry(phase: phase, startedAt: scanStart, filtered: filtered)
                throw directError
            }
            let filtered = link.lastScanReport?.filteredNonHardwareCount ?? 0
            let matching = scanned.filter {
                Self.matchesFriendPeripheral(
                    nodeID: nodeID,
                    candidate: $0,
                    storedIdentifier: preferredPeripheralID?.uuidString
                )
            }
            let ordered = Self.orderPeripheralCandidates(
                matching,
                nodeID: nodeID,
                storedIdentifier: preferredPeripheralID?.uuidString
            )
            guard !ordered.isEmpty else {
                recordScanTelemetry(phase: phase, startedAt: scanStart, filtered: filtered)
                throw PopopxHardwareNodeError.notFound
            }
            var lastError = directError
            for candidate in ordered {
                guard let identifier = UUID(uuidString: candidate.identifier) else { continue }
                do {
                    try await link.connect(
                        preferredPeripheralID: identifier,
                        timeout: min(timeout, 12)
                    )
                    recordScanTelemetry(phase: phase, startedAt: scanStart, filtered: filtered)
                    let stored = preferredPeripheralID?.uuidString
                    let changed = stored?.caseInsensitiveCompare(candidate.identifier) != .orderedSame
                    hardwareLog.notice(
                        "hardware_connect_rediscovered node=\(Self.shortNodeID(nodeID), privacy: .public) candidates=\(ordered.count, privacy: .public) changed=\(changed ? 1 : 0, privacy: .public)"
                    )
                    refreshPeripheralIdentifier(
                        nodeID: nodeID,
                        identifier: link.peripheralIdentifier ?? candidate.identifier
                    )
                    return
                } catch {
                    lastError = PopopxHardwareNodeError.map(error, fallback: .connectTimeout)
                }
            }
            recordScanTelemetry(phase: phase, startedAt: scanStart, filtered: filtered)
            throw lastError
        }
    }

    private func recordScanTelemetry(
        phase: PopopxHardwareScanPhase,
        startedAt: UInt64,
        filtered: Int
    ) {
        let now = DispatchTime.now().uptimeNanoseconds
        let elapsed = now >= startedAt ? now - startedAt : 0
        let elapsedMs = Int(min(elapsed / 1_000_000, UInt64(Int.max)))
        let filteredCount = max(filtered, 0)
        let telemetry = PopopxHardwareScanTelemetry(
            phase: phase,
            scanLockMs: elapsedMs,
            filteredNonHardwareCount: filteredCount
        )
        lastScanTelemetry = telemetry
        hardwareLog.notice(
            "hardware_scan_done phase=\(phase.rawValue, privacy: .public) scan_lock_ms=\(elapsedMs, privacy: .public) filtered_non_hw_count=\(filteredCount, privacy: .public)"
        )
    }

    private static func shouldScanFallback(after error: PopopxHardwareNodeError) -> Bool {
        switch error {
        case .bluetoothOff, .bluetoothUnauthorized, .bluetoothUnsupported, .cancelled, .busy:
            return false
        default:
            return true
        }
    }

    static func matchesFriendPeripheral(
        nodeID: String,
        candidate: PopopxHardwareNearbyPeripheral,
        storedIdentifier: String? = nil
    ) -> Bool {
        let normalizedNodeID = nodeID.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !normalizedNodeID.isEmpty else { return false }
        let candidateNodeID = candidate.nodeID?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if !candidateNodeID.isEmpty {
            return candidateNodeID == normalizedNodeID
        }
        let hardwareName = PopopxHardwareNodeProtocol.isHardwareName(candidate.name)
        let cachedIdentifier = storedIdentifier?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let cachedMatch = !cachedIdentifier.isEmpty
            && candidate.identifier.trimmingCharacters(in: .whitespacesAndNewlines)
                .caseInsensitiveCompare(cachedIdentifier) == .orderedSame
        guard hardwareName || cachedMatch else { return false }
        let services = candidate.serviceUUIDs
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
        if services.isEmpty { return true }
        return services.contains {
            $0.caseInsensitiveCompare(PopopxHardwareNodeProtocol.serviceUUID) == .orderedSame
        }
    }

    static func orderPeripheralCandidates(
        _ candidates: [PopopxHardwareNearbyPeripheral],
        nodeID: String,
        storedIdentifier: String?
    ) -> [PopopxHardwareNearbyPeripheral] {
        let normalizedNodeID = nodeID.trimmingCharacters(in: .whitespacesAndNewlines)
        let stored = storedIdentifier?
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased() ?? ""
        return candidates.sorted { lhs, rhs in
            let lhsNodeID = lhs.nodeID?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let rhsNodeID = rhs.nodeID?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let lhsExplicit = !normalizedNodeID.isEmpty && lhsNodeID == normalizedNodeID
            let rhsExplicit = !normalizedNodeID.isEmpty && rhsNodeID == normalizedNodeID
            if lhsExplicit != rhsExplicit { return lhsExplicit }
            let lhsStored = !stored.isEmpty && lhs.identifier.lowercased() == stored
            let rhsStored = !stored.isEmpty && rhs.identifier.lowercased() == stored
            if lhsStored != rhsStored { return lhsStored }
            if lhs.rssi != rhs.rssi { return lhs.rssi > rhs.rssi }
            return lhs.identifier.lowercased() < rhs.identifier.lowercased()
        }
    }

    private func refreshPeripheralIdentifier(nodeID: String, identifier: String?) {
        guard let identifier, !identifier.isEmpty else { return }
        guard let index = friends.firstIndex(where: { $0.nodeID == nodeID }) else { return }
        let current = friends[index].peripheralIdentifier
        let metaCurrent = friendMeta[nodeID]?.peripheralIdentifier
        guard current?.caseInsensitiveCompare(identifier) != .orderedSame
            || metaCurrent?.caseInsensitiveCompare(identifier) != .orderedSame
        else { return }
        var updatedFriend = friends[index]
        updatedFriend.peripheralIdentifier = identifier
        var updatedFriends = friends
        updatedFriends[index] = updatedFriend
        var metas = friendMeta
        var meta = metas[nodeID] ?? PopopxHardwareFriendMeta(
            peripheralIdentifier: identifier,
            displayName: updatedFriend.displayName
        )
        meta.peripheralIdentifier = identifier
        if meta.displayName == nil {
            meta.displayName = updatedFriend.displayName
        }
        metas[nodeID] = meta
        do {
            try persistFriends(updatedFriends)
            try persistMeta(metas)
        } catch {
            let mapped = PopopxHardwareNodeError.map(error, fallback: .storage)
            hardwareLog.error("hardware_persist failed kind=link code=\(mapped.diagnosticCode, privacy: .public)")
        }
        friends = updatedFriends
        friendMeta = metas
    }

    private func closeActiveLink() {
        activeLink?.onEvent = nil
        activeLink?.disconnect()
        activeLink = nil
        activeNodeID = nil
        connectionState = .disconnected
        linkGeneration += 1
        resetInboundPipeline()
        failPairWaiter(error: .connectionLost)
        failProvisionWaiter(error: .connectionLost)
    }

    private func resetInboundPipeline() {
        inboundGeneration += 1
        inboundQueue.removeAll()
        inboundDrainRunning = false
        inboundAssembler = PopopxHardwareInboundAssembler()
    }

    private func handleLinkEvent(_ event: PopopxHardwareBLEEvent, link: PopopxHardwareBLELink) {
        guard activeLink === link else { return }
        switch event {
        case let .frame(data):
            guard !data.isEmpty else { return }
            inboundQueue.append(data)
            startInboundDrainIfNeeded()
        case .disconnected:
            activeLink = nil
            activeNodeID = nil
            connectionState = .disconnected
            linkGeneration += 1
            resetInboundPipeline()
            failPairWaiter(error: .connectionLost)
            failProvisionWaiter(error: .connectionLost)
        }
    }

    // MARK: - Inbound pipeline

    private func startInboundDrainIfNeeded() {
        guard !inboundDrainRunning, !inboundQueue.isEmpty else { return }
        inboundDrainRunning = true
        let generation = inboundGeneration
        Task { @MainActor [weak self] in
            await self?.drainInbound(generation: generation)
        }
    }

    private func drainInbound(generation: Int) async {
        defer {
            if inboundGeneration == generation {
                inboundDrainRunning = false
                if !inboundQueue.isEmpty {
                    startInboundDrainIfNeeded()
                }
            }
        }
        while inboundGeneration == generation, !inboundQueue.isEmpty {
            let frame = inboundQueue.removeFirst()
            let assembler = inboundAssembler
            let now = Date(timeIntervalSince1970: Double(nowProvider()) / 1_000)
            let outcome = await assembler.accept(frame: frame, now: now)
            guard inboundGeneration == generation else { return }
            switch outcome {
            case let .packet(packet):
                if let message = PopopxHardwareInboundParser.classify(packet: packet) {
                    handleInboundMessage(message)
                }
            case let .reassembled(type, senderID, payload):
                if let message = PopopxHardwareInboundParser.classify(
                    type: type,
                    payload: payload,
                    senderID: senderID
                ) {
                    handleInboundMessage(message)
                }
            case .stored, .dropped:
                break
            }
        }
    }

    private func handleInboundMessage(_ message: PopopxHardwareInboundMessage) {
        switch message {
        case let .pairingAck(ack):
            succeedPairWaiter(ack)
        case let .pairingChannelReply(kind, sealedBlob):
            if kind == .provision {
                handleProvisionReply(sealedBlob)
            }
        case let .bridgedAck(messageID):
            markDelivered(messageID: messageID)
        case let .envelope(envelope):
            handleInboundEnvelope(envelope)
        case let .nativeBridgeRequest(request):
            handleNativeBridgeRequest(request)
        }
    }

    private func handleProvisionReply(_ sealedBlob: Data) {
        guard let waiter = provisionWaiter else { return }
        provisionWaiter = nil
        waiter.timeoutTask.cancel()
        let plaintext: Data
        do {
            plaintext = try PopopxHardwarePairChannel.open(
                recipient: waiter.phone,
                friend: waiter.friend,
                kind: .provision,
                blob: sealedBlob
            )
        } catch {
            let mapped = PopopxHardwareNodeError.map(error, fallback: .provisionRejected)
            waiter.continuation.resume(throwing: mapped)
            return
        }
        guard plaintext == Data("PROVISION_OK".utf8) else {
            waiter.continuation.resume(throwing: PopopxHardwareNodeError.provisionRejected)
            return
        }
        waiter.continuation.resume()
    }

    private func handleInboundEnvelope(_ envelope: PopopxMeshEnvelope) {
        guard envelope.kind == .text else { return }
        guard let nodeID = activeNodeID, let friend = friend(forNodeID: nodeID) else { return }
        guard let normalized = try? PopopxHardwareNativeBridge.normalizeMessageID(envelope.id) else {
            return
        }
        if ledger.contains(where: { $0.messageId == normalized }) {
            sendBridgedAck(messageID: normalized)
            return
        }
        let contactId = PopopxHardwareContactID.contactId(forNodeID: friend.nodeID)
        let timestampMs = PopopxHardwareNodeProtocol.resolvedInboundTimestamp(
            sentAt: envelope.sentAt,
            receivedAtMs: nowProvider()
        )
        let safeMs = min(timestampMs, UInt64(Int64.max / 2_000))
        let localItemId = -Int64(safeMs) * 1_000 - Int64.random(in: 0..<1_000)
        let entry = PopopxHardwareLedgerEntry(
            messageId: normalized,
            contactId: contactId,
            localItemId: localItemId,
            timestampMs: timestampMs,
            text: envelope.body,
            inbound: true,
            delivered: true,
            read: false
        )
        appendLedgerEntry(entry)
        hardwareLog.notice(
            "hardware_inbound node=\(Self.shortNodeID(friend.nodeID), privacy: .public) bytes=\(envelope.body.utf8.count, privacy: .public)"
        )
        ensureChat(for: friend)
        if usesChatIntegration, let chat = ChatModel.shared.getContactChat(contactId) {
            ChatModel.shared.addChatItem(chat.chatInfo, makeItem(from: entry, live: true))
        }
        sendBridgedAck(messageID: normalized)
    }

    private func handleNativeBridgeRequest(_ request: PopopxHardwareMeshBridgeRequest) {
        guard let nodeID = activeNodeID, let friend = friend(forNodeID: nodeID) else { return }
        guard let phone = loadPhoneIdentityIfPresent() else { return }
        do {
            let opened = try PopopxHardwareNativeBridge.open(
                recipientPrivateKey: phone.x25519Private,
                blob: request.ciphertext,
                messageID: request.messageID
            )
            guard opened.senderPublicKey == friend.x25519PublicKey else {
                hardwareLog.error("hardware_bridge rejected code=unpaired")
                return
            }
            let envelope = try PopopxHardwareEnvelopeCodec.decode(opened.plaintext)
            handleInboundEnvelope(envelope)
        } catch {
            let mapped = PopopxHardwareNodeError.map(error, fallback: .crypto)
            hardwareLog.error("hardware_bridge rejected code=\(mapped.diagnosticCode, privacy: .public)")
        }
    }

    private func markDelivered(messageID: String) {
        guard let index = ledger.firstIndex(where: { !$0.inbound && $0.messageId == messageID }) else {
            return
        }
        guard !ledger[index].delivered else { return }
        ledger[index].delivered = true
        persistLedgerBestEffort()
        let entry = ledger[index]
        hardwareLog.notice("hardware_delivered msg=\(messageID.prefix(8), privacy: .public)")
        guard usesChatIntegration, let chat = ChatModel.shared.getContactChat(entry.contactId) else {
            return
        }
        let item = makeItem(from: entry)
        if ChatModel.shared.chatId == chat.chatInfo.id {
            ChatModel.shared.updateChatItem(chat.chatInfo, item)
        }
        if let index = chat.chatItems.firstIndex(where: {
            $0.id == item.id || normalizedSharedMessageId($0.meta.itemSharedMsgId) == entry.messageId
        }) {
            chat.chatItems[index] = item
        } else if chat.chatItems.isEmpty {
            chat.chatItems = [item]
        }
    }

    private func sendBridgedAck(messageID: String) {
        guard Self.isHexMessageID(messageID) else { return }
        guard let phone = loadPhoneIdentityIfPresent(),
              let link = activeLink
        else { return }
        let packet = PopopxMeshPacket(
            type: PopopxMeshMessageType.bridgedAck.rawValue,
            ttl: PopopxHardwareNodeProtocol.defaultTTL,
            timestamp: nowProvider(),
            senderID: PopopxHardwarePacketComposer.senderID(for: phone),
            recipientID: PopopxHardwareNodeProtocol.nodeSenderID,
            payload: Data("\(PopopxMeshControlFrame.bridgedAckPrefix)\(messageID)".utf8)
        )
        let frames: [Data]
        do {
            frames = try PopopxHardwarePacketComposer.frames(
                for: packet,
                maxFrameBytes: link.maximumFrameBytes
            )
        } catch {
            let mapped = PopopxHardwareNodeError.map(error, fallback: .payloadTooLarge)
            hardwareLog.error("hardware_ack encode failed code=\(mapped.diagnosticCode, privacy: .public)")
            return
        }
        Task { @MainActor [weak link] in
            guard let link else { return }
            do {
                try await link.writeFrames(frames, timeout: 5)
            } catch {
                let mapped = PopopxHardwareNodeError.map(error, fallback: .writeFailed)
                hardwareLog.error("hardware_ack write failed code=\(mapped.diagnosticCode, privacy: .public)")
            }
        }
    }

    // MARK: - Chat integration

    private func makeItem(from entry: PopopxHardwareLedgerEntry, live: Bool = false) -> ChatItem {
        let direction: CIDirection
        let status: CIStatus
        let content: CIContent
        if entry.inbound {
            direction = .directRcv
            status = (!entry.read && live) ? .rcvNew : .rcvRead
            content = .rcvMsgContent(msgContent: .text(entry.text))
        } else {
            direction = .directSnd
            status = entry.delivered
                ? .sndRcvd(msgRcptStatus: .ok, sndProgress: .complete)
                : .sndSent(sndProgress: .complete)
            content = .sndMsgContent(msgContent: .text(entry.text))
        }
        var meta = CIMeta.getSample(
            entry.localItemId,
            entry.itemDate,
            entry.text,
            status,
            deletable: false,
            editable: false
        )
        meta.itemSharedMsgId = entry.messageId
        return ChatItem(chatDir: direction, meta: meta, content: content)
    }

    private func ensureChat(for friend: PopopxHardwareFriend) {
        let contactId = PopopxHardwareContactID.contactId(forNodeID: friend.nodeID)
        guard usesChatIntegration else { return }
        guard ChatModel.shared.getContactChat(contactId) == nil else { return }
        let contact = Contact.popopxHardwareNode(
            contactId: contactId,
            displayName: displayName(for: friend)
        )
        let chatInfo = ChatInfo.direct(contact: contact)
        ChatModel.shared.addChat(Chat(chatInfo: chatInfo, chatItems: []))
    }

    func ensureChat(forContactId contactId: Int64) {
        guard usesChatIntegration else { return }
        guard let friend = friend(forContactId: contactId) else { return }
        ensureChat(for: friend)
    }

    func reattachChats() {
        guard usesChatIntegration else { return }
        for friend in friends {
            let contactId = PopopxHardwareContactID.contactId(forNodeID: friend.nodeID)
            let contact = Contact.popopxHardwareNode(
                contactId: contactId,
                displayName: displayName(for: friend)
            )
            let chatInfo = ChatInfo.direct(contact: contact)
            let restored = ledgerItems(forContactId: contactId).reversed().map { $0 }
            if let existing = ChatModel.shared.getContactChat(contactId) {
                let merged = mergeRestoredHistory(existing.chatItems, with: restored)
                if merged.count != existing.chatItems.count
                    || zip(merged, existing.chatItems).contains(where: { pair in
                        pair.0.id != pair.1.id || pair.0.meta.itemStatus != pair.1.meta.itemStatus
                    }) {
                    existing.chatItems = merged
                }
                continue
            }
            ChatModel.shared.addChat(Chat(chatInfo: chatInfo, chatItems: restored))
        }
    }

    private func mergeRestoredHistory(_ existing: [ChatItem], with restored: [ChatItem]) -> [ChatItem] {
        var merged = existing
        var ids = Set(merged.map(\.id))
        var sharedIDs = Set(merged.compactMap { normalizedSharedMessageId($0.meta.itemSharedMsgId) })
        for item in restored {
            let sharedID = normalizedSharedMessageId(item.meta.itemSharedMsgId)
            if ids.contains(item.id) {
                if let sharedID, let index = merged.firstIndex(where: {
                    normalizedSharedMessageId($0.meta.itemSharedMsgId) == sharedID
                }) {
                    merged[index] = item
                }
                continue
            }
            if let sharedID, sharedIDs.contains(sharedID) { continue }
            merged.append(item)
            ids.insert(item.id)
            if let sharedID { sharedIDs.insert(sharedID) }
        }
        return merged.sorted { lhs, rhs in
            if lhs.meta.itemTs != rhs.meta.itemTs {
                return lhs.meta.itemTs < rhs.meta.itemTs
            }
            return lhs.id < rhs.id
        }
    }

    func reattach() {
        reattachChats()
    }

    func ledgerItems(forContactId contactId: Int64) -> [ChatItem] {
        let restored = ledger
            .filter { $0.contactId == contactId }
            .map { makeItem(from: $0, live: false) }
        return popopxMergeRestoredChatItems(restored, into: [])
    }

    func markRead(contactId: Int64) {
        var changed = false
        for index in ledger.indices
        where ledger[index].contactId == contactId && ledger[index].inbound && !ledger[index].read {
            ledger[index].read = true
            changed = true
        }
        if changed {
            persistLedgerBestEffort()
        }
    }

    func markRead(contactId: Int64, itemIds: [ChatItem.ID]) {
        guard !itemIds.isEmpty else { return }
        let ids = Set(itemIds)
        var changed = false
        for index in ledger.indices
        where ledger[index].contactId == contactId
            && ledger[index].inbound
            && !ledger[index].read
            && ids.contains(ledger[index].localItemId) {
            ledger[index].read = true
            changed = true
        }
        if changed {
            persistLedgerBestEffort()
        }
    }

    func clearHistory(contactId: Int64) {
        let before = ledger.count
        ledger.removeAll { $0.contactId == contactId }
        if ledger.count != before {
            persistLedgerBestEffort()
        }
    }

    func unpair(contactId: Int64) {
        guard let friend = friend(forContactId: contactId) else { return }
        let nodeID = friend.nodeID
        let updatedFriends = friends.filter { $0.nodeID != nodeID }
        do {
            try persistFriends(updatedFriends)
        } catch {
            let mapped = PopopxHardwareNodeError.map(error, fallback: .storage)
            hardwareLog.error("hardware_persist failed kind=friends code=\(mapped.diagnosticCode, privacy: .public)")
        }
        var metas = friendMeta
        metas.removeValue(forKey: nodeID)
        do {
            try persistMeta(metas)
        } catch {
            let mapped = PopopxHardwareNodeError.map(error, fallback: .storage)
            hardwareLog.error("hardware_persist failed kind=meta code=\(mapped.diagnosticCode, privacy: .public)")
        }
        friendMeta = metas
        friends = updatedFriends
        provisionedNodeIDs.remove(nodeID)
        var records = provisionRecords
        records.removeValue(forKey: String(contactId))
        do {
            try persistProvisionRecords(records)
        } catch {
            let mapped = PopopxHardwareNodeError.map(error, fallback: .storage)
            hardwareLog.error("hardware_persist failed kind=provision code=\(mapped.diagnosticCode, privacy: .public)")
        }
        provisionRecords = records
        let before = ledger.count
        ledger.removeAll { $0.contactId == contactId }
        if ledger.count != before {
            persistLedgerBestEffort()
        }
        refreshDirectory()
        if activeNodeID == nodeID {
            closeActiveLink()
        }
        if usesChatIntegration {
            let chatId: ChatId = "@\(contactId)"
            ChatModel.shared.removeChat(chatId)
            if ChatModel.shared.chatId == chatId {
                ChatModel.shared.chatId = nil
            }
        }
    }

    private static func isHexMessageID(_ id: String) -> Bool {
        let bytes = Array(id.utf8)
        guard bytes.count == 32 else { return false }
        return bytes.allSatisfy { byte in
            (byte >= 48 && byte <= 57)
                || (byte >= 65 && byte <= 70)
                || (byte >= 97 && byte <= 102)
        }
    }
}

// MARK: - Top-level seams

@MainActor
func popopxHardwareSendText(contactId: Int64, text: String) async -> [ChatItem]? {
    do {
        return try await PopopxHardwareNodeManager.shared.sendText(contactId: contactId, text: text)
    } catch {
        let mapped = PopopxHardwareNodeError.map(error, fallback: .writeFailed)
        AlertManager.shared.showAlert(Alert(
            title: Text(NSLocalizedString("Message not sent", comment: "Hardware node: alert title")),
            message: Text(verbatim: mapped.localizedDescription)
        ))
        return nil
    }
}

func popopxReattachHardwareChats() {
    Task { @MainActor in
        PopopxHardwareNodeManager.shared.reattachChats()
    }
}

@MainActor
func popopxLoadHardwareNodeChat(contactId: Int64, im: ItemsModel) async {
    let manager = PopopxHardwareNodeManager.shared
    guard manager.isHardwareContact(contactId) else { return }
    manager.reattachChats()
    manager.ensureChat(forContactId: contactId)
    guard let chat = ChatModel.shared.getContactChat(contactId) else { return }
    let merged = manager.ledgerItems(forContactId: contactId)
    im.reversedChatItems = merged
    ChatModel.shared.updateChatInfo(chat.chatInfo)
    im.chatState.splits = []
    im.chatState.totalAfter = merged.count
    im.chatState.unreadTotal = 0
    im.chatState.unreadAfter = 0
    im.chatState.unreadAfterNewestLoaded = 0
    im.preloadState.clear()
    manager.markRead(contactId: contactId)
}
