import Foundation
import PopopxMeshKit
@testable import POPOPX
import XCTest

private let messageIDOne = String(repeating: "a", count: 32)
private let messageIDTwo = String(repeating: "b", count: 32)
private let smpRelayBase = "smp://smp-key@smp.relay.invalid:5223"
private let xftpRelayBase = "xftp://xftp-key@xftp.relay.invalid"

private func makeActiveRelayConfig() -> PopopxHardwareActiveRelayConfig {
    PopopxHardwareActiveRelayConfig(
        smpServers: [smpRelayBase],
        xftpServers: [xftpRelayBase]
    )
}

private func tokenHex(_ byte: UInt8, bytes: Int = 12) -> String {
    String(repeating: String(format: "%02x", byte), count: bytes)
}

private final class IncrementingRandomBytes: @unchecked Sendable {
    private let lock = NSLock()
    private var nextByte: UInt8

    init(start: UInt8 = 0x01) {
        self.nextByte = start
    }

    func next(_ count: Int) -> Data {
        lock.lock()
        let byte = nextByte
        nextByte = nextByte == 0xFF ? 0x01 : nextByte + 1
        lock.unlock()
        return Data(repeating: byte, count: max(count, 0))
    }
}

// MARK: - Fixtures and helpers

private func base64URL(_ data: Data) -> String {
    data.base64EncodedString()
        .replacingOccurrences(of: "+", with: "-")
        .replacingOccurrences(of: "/", with: "_")
        .replacingOccurrences(of: "=", with: "")
}

private func containsBytes(_ haystack: Data, _ needle: Data) -> Bool {
    guard !needle.isEmpty, haystack.count >= needle.count else { return false }
    return haystack.range(of: needle) != nil
}

private func assertNoRelaySecrets(
    _ data: Data,
    smpQueue: String,
    xftpQueue: String,
    key: Data,
    file: StaticString = #filePath,
    line: UInt = #line
) {
    let text = String(decoding: data, as: UTF8.self)
    let keyHex = key.map { String(format: "%02x", $0) }.joined()
    let secrets = [
        smpRelayBase,
        xftpRelayBase,
        "smp.relay.invalid",
        "xftp.relay.invalid",
        smpQueue,
        xftpQueue,
        keyHex
    ]
    for secret in secrets where !secret.isEmpty {
        XCTAssertFalse(text.contains(secret), "leaked plaintext secret", file: file, line: line)
    }
    for secret in [
        Data(smpRelayBase.utf8),
        Data(xftpRelayBase.utf8),
        Data(smpQueue.utf8),
        Data(xftpQueue.utf8),
        key
    ] where !secret.isEmpty {
        XCTAssertFalse(containsBytes(data, secret), "leaked binary secret", file: file, line: line)
    }
}

private func makePreexistingFriends(count: Int) throws -> [PopopxHardwareFriend] {
    try (0..<count).map { index in
        let identity = try PopopxHardwarePairIdentity(
            id: "node-\(index)",
            x25519Private: Data(repeating: UInt8(0x60 + index), count: 32)
        )
        return PopopxHardwareFriend(
            nodeID: identity.id,
            x25519PublicKey: identity.x25519Public,
            ed25519PublicKey: identity.ed25519Public,
            caps: [.ble, .smp, .lora],
            pairedAtMs: 1_000
        )
    }
}

private func decodeFriends(_ store: InMemoryHardwareStore) -> [PopopxHardwareFriend] {
    guard let data = store.friendsArchive,
          let friends = try? PopopxHardwareFriendArchive.decode(data)
    else { return [] }
    return friends
}

private func decodeMeta(_ data: Data?) -> [String: PopopxHardwareFriendMeta] {
    guard let data,
          let decoded = try? JSONDecoder().decode([String: PopopxHardwareFriendMeta].self, from: data)
    else { return [:] }
    return decoded
}

private func decodeLedger(_ data: Data?) -> [PopopxHardwareLedgerEntry] {
    guard let data,
          let decoded = try? JSONDecoder().decode([PopopxHardwareLedgerEntry].self, from: data)
    else { return [] }
    return decoded
}

private func decodeRecords(_ data: Data?) -> [String: PopopxHardwareProvisionRecord] {
    guard let data,
          let decoded = try? JSONDecoder().decode([String: PopopxHardwareProvisionRecord].self, from: data)
    else { return [:] }
    return decoded
}

private func nodePacketFrames(
    type: PopopxMeshMessageType,
    payload: Data,
    recipient: PopopxHardwarePairIdentity,
    timestampMs: UInt64
) throws -> [Data] {
    let packet = PopopxMeshPacket(
        type: type.rawValue,
        ttl: PopopxHardwareNodeProtocol.defaultTTL,
        timestamp: timestampMs,
        senderID: PopopxHardwareNodeProtocol.nodeSenderID,
        recipientID: PopopxHardwarePacketComposer.senderID(for: recipient),
        payload: payload
    )
    return try PopopxHardwarePacketComposer.frames(
        for: packet,
        maxFrameBytes: PopopxHardwareNodeProtocol.firmwareMTU
    )
}

private func plainInboundFrames(
    phone: PopopxHardwarePairIdentity,
    id: String,
    body: String,
    sentAt: UInt64 = 5_000
) throws -> [Data] {
    let envelope = PopopxMeshEnvelope(id: id, sentAt: sentAt, kind: .text, body: body)
    let payload = try PopopxHardwareEnvelopeCodec.encode(envelope)
    return try nodePacketFrames(
        type: .message,
        payload: payload,
        recipient: phone,
        timestampMs: sentAt
    )
}

private func sealedInboundFrames(
    phone: PopopxHardwarePairIdentity,
    sender: PopopxHardwarePairIdentity,
    messageID: String,
    body: String,
    sentAt: UInt64 = 5_000
) throws -> [Data] {
    let envelope = PopopxMeshEnvelope(id: messageID, sentAt: sentAt, kind: .text, body: body)
    let envelopeData = try PopopxHardwareEnvelopeCodec.encode(envelope)
    let sealed = try PopopxHardwareNativeBridge.seal(
        senderPrivateKey: sender.x25519Private,
        recipientPublicKey: phone.x25519Public,
        messageID: messageID,
        plaintext: envelopeData
    )
    let request = try PopopxHardwareMeshBridgeRequest(messageID: messageID, ciphertext: sealed)
    let payload = try request.encodedJSON()
    return try nodePacketFrames(
        type: .meshBridge,
        payload: payload,
        recipient: phone,
        timestampMs: sentAt
    )
}

@MainActor
private func waitUntil(
    timeout: TimeInterval = 2.0,
    _ condition: @MainActor () async -> Bool
) async -> Bool {
    let deadline = Date().addingTimeInterval(timeout)
    repeat {
        if await condition() { return true }
        try? await Task.sleep(nanoseconds: 5_000_000)
    } while Date() < deadline
    return await condition()
}

@MainActor
private func assertHardwareError(
    _ expected: PopopxHardwareNodeError,
    file: StaticString = #filePath,
    line: UInt = #line,
    _ operation: @MainActor () async throws -> Void
) async {
    do {
        try await operation()
        XCTFail("expected \(expected)", file: file, line: line)
    } catch {
        XCTAssertEqual(error as? PopopxHardwareNodeError, expected, file: file, line: line)
    }
}

// MARK: - Fake hardware node

private actor FakeHardwareNode {
    enum ProvisionReply: Sendable {
        case accept
        case reject
        case tamper
    }

    struct PairingHelloRecord: Equatable, Sendable {
        let phoneID: String
        let code: UInt32
        let phoneNonce: Data
        let phoneX25519Public: Data
    }

    struct BridgeMessageRecord: Equatable, Sendable {
        let messageID: String
        let envelope: PopopxMeshEnvelope
        let plaintextByteCount: Int
        let ciphertextByteCount: Int
        let rawPayload: Data
    }

    struct InboundFrameRecord: Equatable, Sendable {
        let type: UInt8?
        let ttl: UInt8?
    }

    let nodeIdentity: PopopxHardwarePairIdentity
    let phoneIdentity: PopopxHardwarePairIdentity
    let qr: PopopxHardwarePairQR
    let nowMs: UInt64
    let phoneSenderID: Data

    private(set) var pairingHellos: [PairingHelloRecord] = []
    private(set) var pairingHelloFailureCount = 0
    private(set) var receivedProvisions: [PopopxHardwareProvision] = []
    private(set) var provisionRequests: [Data] = []
    private(set) var provisionFailureCount = 0
    private(set) var bridgeMessages: [BridgeMessageRecord] = []
    private(set) var rejectedBridgeSenders: [Data] = []
    private(set) var receivedAckIDs: [String] = []
    private(set) var unexpectedTypes: [UInt8] = []
    private(set) var unexpectedSenders: [Data] = []
    private(set) var invalidFrameCount = 0
    private(set) var receivedFrames: [InboundFrameRecord] = []

    private var tamperPairAck = false
    private var autoAckBridged = true
    private var provisionReply: ProvisionReply = .accept
    private var provisionReplyCopies = 1
    private var assembler = PopopxHardwareInboundAssembler()

    init(
        nodeIdentity: PopopxHardwarePairIdentity,
        phoneIdentity: PopopxHardwarePairIdentity,
        qr: PopopxHardwarePairQR,
        nowMs: UInt64
    ) {
        self.nodeIdentity = nodeIdentity
        self.phoneIdentity = phoneIdentity
        self.qr = qr
        self.nowMs = nowMs
        self.phoneSenderID = PopopxHardwarePacketComposer.senderID(for: phoneIdentity)
    }

    func setTamperPairAck(_ value: Bool) {
        tamperPairAck = value
    }

    func setAutoAckBridged(_ value: Bool) {
        autoAckBridged = value
    }

    func setProvisionReply(_ value: ProvisionReply) {
        provisionReply = value
    }

    func setProvisionReplyCopies(_ value: Int) {
        provisionReplyCopies = max(1, value)
    }

    func process(frames: [Data]) async throws -> [Data] {
        var outbound: [Data] = []
        for frame in frames {
            if let packet = PopopxMeshPacket.decode(frame) {
                receivedFrames.append(
                    InboundFrameRecord(type: packet.type, ttl: packet.ttl)
                )
            } else {
                receivedFrames.append(InboundFrameRecord(type: nil, ttl: nil))
            }
            let outcome = await assembler.accept(
                frame: frame,
                now: Date(timeIntervalSince1970: Double(nowMs) / 1_000)
            )
            switch outcome {
            case let .packet(packet):
                guard packet.senderID == phoneSenderID else {
                    unexpectedSenders.append(packet.senderID)
                    continue
                }
                outbound.append(contentsOf: try handle(type: packet.type, payload: packet.payload))
            case let .reassembled(type, senderID, payload):
                guard senderID == phoneSenderID else {
                    unexpectedSenders.append(senderID)
                    continue
                }
                outbound.append(contentsOf: try handle(type: type, payload: payload))
            case .stored:
                break
            case .dropped:
                invalidFrameCount += 1
            }
        }
        return outbound
    }

    func outboundBridgedAckFrames(messageID: String) throws -> [Data] {
        try bridgedAckFrames(messageID: messageID)
    }

    private func handle(type: UInt8, payload: Data) throws -> [Data] {
        guard let messageType = PopopxMeshMessageType(rawValue: type) else {
            unexpectedTypes.append(type)
            return []
        }
        switch messageType {
        case .pairingRequest:
            if payload.starts(with: Data("PXH1".utf8)) {
                return try handlePairingHello(payload)
            }
            return try handleProvisionRequest(payload)
        case .meshBridge:
            return try handleBridgeRequest(payload)
        case .bridgedAck:
            guard let text = String(data: payload, encoding: .utf8),
                  case let .bridgedAck(messageID) = PopopxMeshControlFrame(text)
            else {
                unexpectedTypes.append(type)
                return []
            }
            receivedAckIDs.append(messageID)
            return []
        default:
            unexpectedTypes.append(type)
            return []
        }
    }

    private func handlePairingHello(_ payload: Data) throws -> [Data] {
        let hello: PopopxHardwarePairHello
        do {
            hello = try PopopxHardwarePairHello.parse(packet: payload)
            try hello.verify(qr: qr, nowMs: nowMs)
        } catch {
            pairingHelloFailureCount += 1
            return []
        }
        pairingHellos.append(
            PairingHelloRecord(
                phoneID: hello.phoneID,
                code: hello.code,
                phoneNonce: hello.phoneNonce,
                phoneX25519Public: hello.phoneX25519Public
            )
        )
        var ackBytes = try PopopxHardwarePairAck.build(
            node: nodeIdentity,
            caps: qr.caps,
            nodeNonce: qr.nonce,
            phoneNonce: hello.phoneNonce,
            timestampMs: nowMs
        )
        if tamperPairAck, let last = ackBytes.indices.last {
            ackBytes[last] ^= 0x01
        }
        return try frames(for: nodePacket(type: .pairingAck, payload: ackBytes))
    }

    private func handleProvisionRequest(_ payload: Data) throws -> [Data] {
        provisionRequests.append(payload)
        let provision: PopopxHardwareProvision
        do {
            let request = try PopopxHardwarePairPayload.channelReply(from: payload)
            guard request.kind == .provision else {
                provisionFailureCount += 1
                return []
            }
            let opened = try PopopxHardwarePairChannel.open(
                recipientPrivate: nodeIdentity.x25519Private,
                kind: .provision,
                blob: request.sealedBlob
            )
            guard opened.senderPublicKey == phoneIdentity.x25519Public else {
                provisionFailureCount += 1
                return []
            }
            provision = try PopopxHardwareProvision(decoding: opened.plaintext)
        } catch {
            provisionFailureCount += 1
            return []
        }
        receivedProvisions.append(provision)
        let replyPayload: Data
        switch provisionReply {
        case .accept:
            replyPayload = try sealedProvisionReply(plaintext: "PROVISION_OK", tamper: false)
        case .reject:
            replyPayload = try sealedProvisionReply(plaintext: "PROVISION_DENIED", tamper: false)
        case .tamper:
            replyPayload = try sealedProvisionReply(plaintext: "PROVISION_OK", tamper: true)
        }
        let replyFrames = try frames(for: nodePacket(type: .pairingAck, payload: replyPayload))
        return Array(repeating: replyFrames, count: provisionReplyCopies).flatMap { $0 }
    }

    private func handleBridgeRequest(_ payload: Data) throws -> [Data] {
        let request: PopopxHardwareMeshBridgeRequest
        let opened: (plaintext: Data, senderPublicKey: Data)
        do {
            request = try PopopxHardwareMeshBridgeRequest.decode(payload)
            opened = try PopopxHardwareNativeBridge.open(
                recipientPrivateKey: nodeIdentity.x25519Private,
                blob: request.ciphertext,
                messageID: request.messageID
            )
        } catch {
            bridgeFailureCount += 1
            return []
        }
        guard opened.senderPublicKey == phoneIdentity.x25519Public else {
            rejectedBridgeSenders.append(opened.senderPublicKey)
            return []
        }
        let envelope: PopopxMeshEnvelope
        do {
            envelope = try PopopxHardwareEnvelopeCodec.decode(opened.plaintext)
        } catch {
            bridgeFailureCount += 1
            return []
        }
        bridgeMessages.append(
            BridgeMessageRecord(
                messageID: request.messageID,
                envelope: envelope,
                plaintextByteCount: opened.plaintext.count,
                ciphertextByteCount: request.ciphertext.count,
                rawPayload: payload
            )
        )
        guard autoAckBridged else { return [] }
        return try bridgedAckFrames(messageID: request.messageID)
    }

    private var bridgeFailureCount = 0

    private func sealedProvisionReply(plaintext: String, tamper: Bool) throws -> Data {
        var sealed = try PopopxHardwarePairChannel.seal(
            senderPrivate: nodeIdentity.x25519Private,
            recipientPublic: phoneIdentity.x25519Public,
            kind: .provision,
            plaintext: Data(plaintext.utf8)
        )
        if tamper, let last = sealed.indices.last {
            sealed[last] ^= 0x01
        }
        var payload = Data([PopopxHardwarePairChannelKind.provision.rawValue])
        payload.append(sealed)
        return payload
    }

    private func bridgedAckFrames(messageID: String) throws -> [Data] {
        try frames(
            for: nodePacket(
                type: .bridgedAck,
                payload: Data("\(PopopxMeshControlFrame.bridgedAckPrefix)\(messageID)".utf8)
            )
        )
    }

    private func nodePacket(type: PopopxMeshMessageType, payload: Data) -> PopopxMeshPacket {
        PopopxMeshPacket(
            type: type.rawValue,
            ttl: PopopxHardwareNodeProtocol.defaultTTL,
            timestamp: nowMs,
            senderID: PopopxHardwareNodeProtocol.nodeSenderID,
            recipientID: phoneSenderID,
            payload: payload
        )
    }

    private func frames(for packet: PopopxMeshPacket) throws -> [Data] {
        try PopopxHardwarePacketComposer.frames(
            for: packet,
            maxFrameBytes: PopopxHardwareNodeProtocol.firmwareMTU
        )
    }
}

// MARK: - Fake BLE link, persistence and harness

private final class FakeHardwareNodeLinkPlan: @unchecked Sendable {
    private let lock = NSLock()
    private var directConnectErrorStorage: PopopxHardwareNodeError?
    private var directIdentifierStorage = "fake-peripheral-1"
    private var failPreferredIdentifiersStorage: Set<String> = []
    private var scanResultsStorage: [PopopxHardwareNearbyPeripheral] = []
    private var scanErrorStorage: PopopxHardwareNodeError?
    private var scanReportStorage: PopopxHardwareScanReport?
    private var connectReportStorage: PopopxHardwareScanReport?
    private var scanDelayNanosecondsStorage: UInt64 = 0
    private var connectDelayNanosecondsStorage: UInt64 = 0
    private var emitDelayNanosecondsStorage: UInt64 = 30_000_000

    var directConnectError: PopopxHardwareNodeError? {
        get {
            lock.lock()
            defer { lock.unlock() }
            return directConnectErrorStorage
        }
        set {
            lock.lock()
            directConnectErrorStorage = newValue
            lock.unlock()
        }
    }

    var directIdentifier: String {
        get {
            lock.lock()
            defer { lock.unlock() }
            return directIdentifierStorage
        }
        set {
            lock.lock()
            directIdentifierStorage = newValue
            lock.unlock()
        }
    }

    var failPreferredIdentifiers: Set<String> {
        get {
            lock.lock()
            defer { lock.unlock() }
            return failPreferredIdentifiersStorage
        }
        set {
            lock.lock()
            failPreferredIdentifiersStorage = Set(newValue.map { $0.lowercased() })
            lock.unlock()
        }
    }

    var scanResults: [PopopxHardwareNearbyPeripheral] {
        get {
            lock.lock()
            defer { lock.unlock() }
            return scanResultsStorage
        }
        set {
            lock.lock()
            scanResultsStorage = newValue
            lock.unlock()
        }
    }

    var scanError: PopopxHardwareNodeError? {
        get {
            lock.lock()
            defer { lock.unlock() }
            return scanErrorStorage
        }
        set {
            lock.lock()
            scanErrorStorage = newValue
            lock.unlock()
        }
    }

    var scanReport: PopopxHardwareScanReport? {
        get {
            lock.lock()
            defer { lock.unlock() }
            return scanReportStorage
        }
        set {
            lock.lock()
            scanReportStorage = newValue
            lock.unlock()
        }
    }

    var connectReport: PopopxHardwareScanReport? {
        get {
            lock.lock()
            defer { lock.unlock() }
            return connectReportStorage
        }
        set {
            lock.lock()
            connectReportStorage = newValue
            lock.unlock()
        }
    }

    var scanDelayNanoseconds: UInt64 {
        get {
            lock.lock()
            defer { lock.unlock() }
            return scanDelayNanosecondsStorage
        }
        set {
            lock.lock()
            scanDelayNanosecondsStorage = newValue
            lock.unlock()
        }
    }

    var connectDelayNanoseconds: UInt64 {
        get {
            lock.lock()
            defer { lock.unlock() }
            return connectDelayNanosecondsStorage
        }
        set {
            lock.lock()
            connectDelayNanosecondsStorage = newValue
            lock.unlock()
        }
    }

    var emitDelayNanoseconds: UInt64 {
        get {
            lock.lock()
            defer { lock.unlock() }
            return emitDelayNanosecondsStorage
        }
        set {
            lock.lock()
            emitDelayNanosecondsStorage = newValue
            lock.unlock()
        }
    }

    func shouldFailPreferred(_ identifier: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return failPreferredIdentifiersStorage.contains(identifier.lowercased())
    }
}

private final class FakeHardwareNodeLink: PopopxHardwareBLELink {
    let maximumFrameBytes: Int = PopopxHardwareNodeProtocol.firmwareMTU
    var onEvent: ((PopopxHardwareBLEEvent) -> Void)?

    private let node: FakeHardwareNode
    private let plan: FakeHardwareNodeLinkPlan
    private let lock = NSLock()
    private var peripheralIdentifierStorage: String?
    private var connectCountStorage = 0
    private var disconnectCountStorage = 0
    private var frameCountStorage = 0
    private var writeCallCountStorage = 0
    private var scanCountStorage = 0
    private var scanKnownIdentifiersStorage: [Set<String>] = []
    private var connectAttemptsStorage: [String] = []
    private var connectTimeoutsStorage: [TimeInterval] = []
    private var lastScanReportStorage: PopopxHardwareScanReport?

    init(node: FakeHardwareNode, plan: FakeHardwareNodeLinkPlan) {
        self.node = node
        self.plan = plan
    }

    var peripheralIdentifier: String? {
        lock.lock()
        defer { lock.unlock() }
        return peripheralIdentifierStorage
    }

    var connectCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return connectCountStorage
    }

    var disconnectCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return disconnectCountStorage
    }

    var frameCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return frameCountStorage
    }

    var writeCallCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return writeCallCountStorage
    }

    var scanCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return scanCountStorage
    }

    var scanKnownIdentifiers: [Set<String>] {
        lock.lock()
        defer { lock.unlock() }
        return scanKnownIdentifiersStorage
    }

    var connectAttempts: [String] {
        lock.lock()
        defer { lock.unlock() }
        return connectAttemptsStorage
    }

    var connectTimeouts: [TimeInterval] {
        lock.lock()
        defer { lock.unlock() }
        return connectTimeoutsStorage
    }

    var lastScanReport: PopopxHardwareScanReport? {
        lock.lock()
        defer { lock.unlock() }
        return lastScanReportStorage
    }

    func connect(preferredPeripheralID: UUID?, timeout: TimeInterval) async throws {
        let preferred = preferredPeripheralID?.uuidString
        lock.withLock {
            connectCountStorage += 1
            connectAttemptsStorage.append(preferred ?? "<direct>")
            connectTimeoutsStorage.append(timeout)
        }
        let delay = plan.connectDelayNanoseconds
        if delay > 0 {
            try? await Task.sleep(nanoseconds: delay)
        }
        let report = plan.connectReport
        lock.withLock {
            lastScanReportStorage = report
        }
        if let error = plan.directConnectError {
            throw error
        }
        if let preferred {
            if plan.shouldFailPreferred(preferred) {
                throw PopopxHardwareNodeError.connectTimeout
            }
            lock.withLock {
                peripheralIdentifierStorage = preferred
            }
            return
        }
        lock.withLock {
            peripheralIdentifierStorage = plan.directIdentifier
        }
    }

    func scanNearby(timeout: TimeInterval) async throws -> [PopopxHardwareNearbyPeripheral] {
        try await scanNearby(timeout: timeout, knownPeripheralIdentifiers: [])
    }

    func scanNearby(
        timeout: TimeInterval,
        knownPeripheralIdentifiers: Set<String>
    ) async throws -> [PopopxHardwareNearbyPeripheral] {
        lock.withLock {
            scanCountStorage += 1
            scanKnownIdentifiersStorage.append(knownPeripheralIdentifiers)
        }
        let delay = plan.scanDelayNanoseconds
        if delay > 0 {
            try? await Task.sleep(nanoseconds: delay)
        }
        let report = plan.scanReport
        lock.withLock {
            lastScanReportStorage = report
        }
        if let error = plan.scanError {
            throw error
        }
        return plan.scanResults
    }

    func writeFrames(_ frames: [Data], timeout: TimeInterval) async throws {
        guard !frames.isEmpty else { return }
        lock.withLock {
            frameCountStorage += frames.count
            writeCallCountStorage += 1
        }
        let outbound = try await node.process(frames: frames)
        guard !outbound.isEmpty else { return }
        let delay = plan.emitDelayNanoseconds
        Task { @MainActor [weak self] in
            if delay > 0 {
                try? await Task.sleep(nanoseconds: delay)
            }
            self?.emitFrames(outbound)
        }
    }

    func disconnect() {
        lock.lock()
        disconnectCountStorage += 1
        lock.unlock()
    }

    func emitFrames(_ frames: [Data]) {
        guard let onEvent else { return }
        for frame in frames {
            onEvent(.frame(frame))
        }
    }

    func emitDisconnected() {
        onEvent?(.disconnected)
    }
}

private final class FakeHardwareNodeLinkFactory {
    private let node: FakeHardwareNode
    let plan: FakeHardwareNodeLinkPlan
    private let lock = NSLock()
    private var links: [FakeHardwareNodeLink] = []

    init(node: FakeHardwareNode, plan: FakeHardwareNodeLinkPlan = FakeHardwareNodeLinkPlan()) {
        self.node = node
        self.plan = plan
    }

    var connectError: PopopxHardwareNodeError? {
        get { plan.directConnectError }
        set { plan.directConnectError = newValue }
    }

    func make() -> PopopxHardwareBLELink {
        lock.lock()
        let link = FakeHardwareNodeLink(node: node, plan: plan)
        links.append(link)
        lock.unlock()
        return link
    }

    var createdCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return links.count
    }

    var lastLink: FakeHardwareNodeLink? {
        lock.lock()
        defer { lock.unlock() }
        return links.last
    }
}

private final class InMemoryHardwareStore: PopopxHardwarePersisting {
    var phoneIdentity: Data?
    var friendsArchive: Data?
    var friendMeta: Data?
    var ledger: Data?
    var provisionRecords: Data?

    func loadPhoneIdentity() -> Data? { phoneIdentity }

    func savePhoneIdentity(_ data: Data) -> Bool {
        phoneIdentity = data
        return true
    }

    func loadFriendsArchive() -> Data? { friendsArchive }

    func saveFriendsArchive(_ data: Data) -> Bool {
        friendsArchive = data
        return true
    }

    func loadFriendMeta() -> Data? { friendMeta }

    func saveFriendMeta(_ data: Data) -> Bool {
        friendMeta = data
        return true
    }

    func loadLedger() -> Data? { ledger }

    func saveLedger(_ data: Data) -> Bool {
        ledger = data
        return true
    }

    func loadProvisionRecords() -> Data? { provisionRecords }

    func saveProvisionRecords(_ data: Data) -> Bool {
        provisionRecords = data
        return true
    }
}

@MainActor
private final class HardwareHarness {
    let store: InMemoryHardwareStore
    let phone: PopopxHardwarePairIdentity
    let nodeIdentity: PopopxHardwarePairIdentity
    let qr: PopopxHardwarePairQR
    let code: String
    let node: FakeHardwareNode
    let plan: FakeHardwareNodeLinkPlan
    let factory: FakeHardwareNodeLinkFactory
    let random: IncrementingRandomBytes
    let activeRelay: PopopxHardwareActiveRelayConfig
    let contactId: Int64
    let nowMs: UInt64
    let manager: PopopxHardwareNodeManager

    init(
        nodeID: String = "node-1",
        nowMs: UInt64 = 5_000,
        qrIssuedMs: UInt64 = 1_000,
        activeRelay: PopopxHardwareActiveRelayConfig = makeActiveRelayConfig(),
        randomBytes: ((Int) -> Data)? = nil,
        preexistingFriendCount: Int = 0,
        usesChatIntegration: Bool = false,
        plan: FakeHardwareNodeLinkPlan = FakeHardwareNodeLinkPlan()
    ) throws {
        let store = InMemoryHardwareStore()
        if preexistingFriendCount > 0 {
            let existing = try makePreexistingFriends(count: preexistingFriendCount)
            store.friendsArchive = try PopopxHardwareFriendArchive.encode(existing)
        }
        let phone = try PopopxHardwarePairIdentity(
            id: "phone-1",
            x25519Private: Data(repeating: 0x22, count: 32)
        )
        let nodeIdentity = try PopopxHardwarePairIdentity(
            id: nodeID,
            x25519Private: Data(repeating: 0x11, count: 32)
        )
        let qr = try PopopxHardwarePairQR.create(
            node: nodeIdentity,
            caps: [.ble, .smp, .lora],
            code: 123_456,
            issuedMs: qrIssuedMs,
            ttlMs: 60_000,
            nonce: Data((0..<16).map { UInt8($0) })
        )
        let code = try PopopxHardwarePairCode.format(qr.code)
        let node = FakeHardwareNode(
            nodeIdentity: nodeIdentity,
            phoneIdentity: phone,
            qr: qr,
            nowMs: nowMs
        )
        let factory = FakeHardwareNodeLinkFactory(node: node, plan: plan)
        let random = IncrementingRandomBytes()
        let contactId = PopopxHardwareContactID.contactId(forNodeID: nodeID)

        self.store = store
        self.phone = phone
        self.nodeIdentity = nodeIdentity
        self.qr = qr
        self.code = code
        self.node = node
        self.plan = plan
        self.factory = factory
        self.random = random
        self.activeRelay = activeRelay
        self.contactId = contactId
        self.nowMs = nowMs
        self.manager = PopopxHardwareNodeManager(
            persistence: store,
            linkFactory: { factory.make() },
            phoneIdentityProvider: { phone },
            activeRelayProvider: { activeRelay },
            randomBytesProvider: randomBytes ?? { random.next($0) },
            usesChatIntegration: usesChatIntegration,
            nowProvider: { nowMs }
        )
    }
}

// MARK: - Tests

final class PopopxHardwareNodeManagerTests: XCTestCase {

    // MARK: - PXQ1 QR and scanner routing

    @MainActor
    func testPXQ1QRParsesAndRoutesThroughUnifiedScanner() async throws {
        let h = try HardwareHarness()
        let uri = try h.qr.uri
        XCTAssertTrue(uri.hasPrefix("popopx://pair?v=1&p="))

        let decoded = try PopopxHardwarePairQR(uri: uri)
        XCTAssertEqual(decoded, h.qr)
        XCTAssertEqual(decoded.nodeID, "node-1")
        XCTAssertEqual(decoded.nodeX25519Public, h.nodeIdentity.x25519Public)
        XCTAssertEqual(decoded.nodeEd25519Public, h.nodeIdentity.ed25519Public)
        XCTAssertEqual(decoded.code, 123_456)
        XCTAssertEqual(decoded.caps, [.ble, .smp, .lora])
        XCTAssertEqual(decoded.caps.labels, ["BLE", "SMP", "LORA"])
        try decoded.verify(nowMs: 5_000)

        XCTAssertEqual(PopopxScanRouter.classify(uri), .hardwareNodePairing(uri))
        XCTAssertEqual(PopopxScanRouter.classify("  \(uri)\n"), .hardwareNodePairing(uri))
        XCTAssertEqual(PopopxScannedPayload.hardwareNodePairing(uri).text, uri)

        var tamperedPacket = try h.qr.packet
        tamperedPacket[tamperedPacket.count - 1] ^= 0x01
        let tampered = try PopopxHardwarePairQR.parse(packet: tamperedPacket)
        XCTAssertThrowsError(try tampered.verify(nowMs: 5_000))
        XCTAssertThrowsError(try h.qr.verify(nowMs: 61_001))

        var badMagic = try h.qr.packet
        badMagic[0] = UInt8(ascii: "X")
        let badMagicURI = PopopxHardwarePairQR.uriPrefix + base64URL(badMagic)
        if case .hardwareNodePairing = PopopxScanRouter.classify(badMagicURI) {
            XCTFail("malformed PXQ1 payload must not route to hardware pairing")
        }
        let badBase64URI = PopopxHardwarePairQR.uriPrefix + "not-base64!"
        if case .hardwareNodePairing = PopopxScanRouter.classify(badBase64URI) {
            XCTFail("non-base64 payload must not route to hardware pairing")
        }
    }

    // MARK: - Pairing PXH1 / PXA1

    @MainActor
    func testPairSuccessPersistsFriendBadgeAndDirectory() async throws {
        let h = try HardwareHarness()
        let friend = try await h.manager.pair(qr: h.qr, code: h.code)

        XCTAssertEqual(friend.nodeID, "node-1")
        XCTAssertEqual(friend.x25519PublicKey, h.nodeIdentity.x25519Public)
        XCTAssertEqual(friend.ed25519PublicKey, h.nodeIdentity.ed25519Public)
        XCTAssertEqual(friend.caps, [.ble, .smp, .lora])
        XCTAssertEqual(friend.pairedAtMs, 5_000)
        XCTAssertEqual(friend.peripheralIdentifier, "fake-peripheral-1")
        XCTAssertEqual(h.manager.friends, [friend])
        XCTAssertEqual(h.manager.connectionState, .connected(nodeID: "node-1"))
        XCTAssertNil(h.manager.lastError)
        XCTAssertTrue(h.manager.isHardwareContact(h.contactId))
        XCTAssertTrue(PopopxHardwareContactDirectory.contains(h.contactId))
        XCTAssertEqual(popopxHardwareContactId(fromChatId: "@\(h.contactId)"), h.contactId)
        XCTAssertNil(popopxHardwareContactId(fromChatId: "@\(h.contactId + 1)"))

        let hellos = await h.node.pairingHellos
        XCTAssertEqual(hellos.count, 1)
        XCTAssertEqual(hellos.first?.phoneID, "phone-1")
        XCTAssertEqual(hellos.first?.code, 123_456)
        XCTAssertEqual(hellos.first?.phoneX25519Public, h.phone.x25519Public)
        let helloFailures = await h.node.pairingHelloFailureCount
        XCTAssertEqual(helloFailures, 0)

        let persisted = decodeFriends(h.store)
        XCTAssertEqual(persisted.count, 1)
        XCTAssertEqual(persisted.first?.nodeID, "node-1")
        XCTAssertEqual(persisted.first?.x25519PublicKey, h.nodeIdentity.x25519Public)
        let meta = decodeMeta(h.store.friendMeta)
        XCTAssertEqual(meta["node-1"]?.peripheralIdentifier, "fake-peripheral-1")
        XCTAssertEqual(h.factory.createdCount, 1)
        XCTAssertEqual(h.factory.lastLink?.connectCount, 1)

        let again = try await h.manager.pair(qr: h.qr, code: h.code)
        XCTAssertEqual(again.nodeID, "node-1")
        XCTAssertEqual(h.manager.friends.count, 1)
        XCTAssertEqual(decodeFriends(h.store).count, 1)
        XCTAssertEqual(h.factory.createdCount, 1)
        let helloCount = await h.node.pairingHellos.count
        XCTAssertEqual(helloCount, 2)
    }

    @MainActor
    func testPairRejectsBadQRCodeExpiredAndMismatch() async throws {
        let h = try HardwareHarness()
        var tamperedPacket = try h.qr.packet
        tamperedPacket[tamperedPacket.count - 1] ^= 0x01
        let tampered = try PopopxHardwarePairQR.parse(packet: tamperedPacket)
        await assertHardwareError(.invalidQR) {
            _ = try await h.manager.pair(qr: tampered, code: h.code)
        }
        XCTAssertEqual(h.manager.lastError, .invalidQR)
        XCTAssertEqual(h.factory.createdCount, 0)
        XCTAssertTrue(h.manager.friends.isEmpty)
        XCTAssertNil(h.store.friendsArchive)

        await assertHardwareError(.invalidCode) {
            _ = try await h.manager.pair(qr: h.qr, code: "12345")
        }
        XCTAssertEqual(h.manager.lastError, .invalidCode)
        await assertHardwareError(.invalidCode) {
            _ = try await h.manager.pair(qr: h.qr, code: "12345a")
        }
        XCTAssertEqual(h.factory.createdCount, 0)

        await assertHardwareError(.codeMismatch) {
            _ = try await h.manager.pair(qr: h.qr, code: "000000")
        }
        XCTAssertEqual(h.manager.lastError, .codeMismatch)
        XCTAssertEqual(h.factory.createdCount, 0)

        let expired = try HardwareHarness(nowMs: 61_001)
        await assertHardwareError(.qrExpired) {
            _ = try await expired.manager.pair(qr: expired.qr, code: expired.code)
        }
        XCTAssertEqual(expired.manager.lastError, .qrExpired)
        XCTAssertEqual(expired.factory.createdCount, 0)
        XCTAssertTrue(expired.manager.friends.isEmpty)
        XCTAssertNil(expired.store.friendsArchive)
    }

    @MainActor
    func testPairRejectsTamperedAck() async throws {
        let h = try HardwareHarness()
        await h.node.setTamperPairAck(true)
        await assertHardwareError(.pairingRejected) {
            _ = try await h.manager.pair(qr: h.qr, code: h.code)
        }
        XCTAssertEqual(h.manager.lastError, .pairingRejected)
        XCTAssertTrue(h.manager.friends.isEmpty)
        XCTAssertFalse(h.manager.isHardwareContact(h.contactId))
        XCTAssertFalse(PopopxHardwareContactDirectory.contains(h.contactId))
        XCTAssertEqual(h.manager.connectionState, .disconnected)
        XCTAssertNil(h.store.friendsArchive)
        XCTAssertEqual(h.factory.createdCount, 1)
        let link = try XCTUnwrap(h.factory.lastLink)
        XCTAssertEqual(link.disconnectCount, 1)
        let helloCount = await h.node.pairingHellos.count
        XCTAssertEqual(helloCount, 1)
    }

    @MainActor
    func testPairCapAtEightFriends() async throws {
        let full = try HardwareHarness(nodeID: "node-9", preexistingFriendCount: 8)
        XCTAssertEqual(full.manager.friends.count, 8)
        await assertHardwareError(.full) {
            _ = try await full.manager.pair(qr: full.qr, code: full.code)
        }
        XCTAssertEqual(full.manager.lastError, .full)
        XCTAssertEqual(full.manager.friends.count, 8)
        XCTAssertEqual(full.factory.createdCount, 0)
        let persistedFull = decodeFriends(full.store)
        XCTAssertEqual(persistedFull.count, 8)
        XCTAssertFalse(persistedFull.contains { $0.nodeID == "node-9" })

        let existing = try HardwareHarness(nodeID: "node-0", preexistingFriendCount: 8)
        let friend = try await existing.manager.pair(qr: existing.qr, code: existing.code)
        XCTAssertEqual(friend.nodeID, "node-0")
        XCTAssertEqual(friend.x25519PublicKey, existing.nodeIdentity.x25519Public)
        XCTAssertEqual(existing.manager.friends.count, 8)
        XCTAssertEqual(existing.factory.createdCount, 1)
        let archive = try XCTUnwrap(existing.store.friendsArchive)
        let restored = try PopopxHardwareFriendArchive.decode(archive)
        XCTAssertEqual(restored.count, 8)
        XCTAssertEqual(
            restored.first(where: { $0.nodeID == "node-0" })?.x25519PublicKey,
            existing.nodeIdentity.x25519Public
        )
    }

    @MainActor
    func testPairMapsBluetoothConnectFailure() async throws {
        let h = try HardwareHarness()
        h.factory.connectError = .bluetoothOff
        await assertHardwareError(.bluetoothOff) {
            _ = try await h.manager.pair(qr: h.qr, code: h.code)
        }
        XCTAssertEqual(h.manager.lastError, .bluetoothOff)
        XCTAssertEqual(h.manager.connectionState, .disconnected)
        XCTAssertTrue(h.manager.friends.isEmpty)
        XCTAssertNil(h.store.friendsArchive)
        XCTAssertEqual(h.factory.createdCount, 1)
        let link = try XCTUnwrap(h.factory.lastLink)
        XCTAssertEqual(link.disconnectCount, 1)
        XCTAssertEqual(link.scanCount, 0)
        XCTAssertEqual(link.connectAttempts, ["<direct>"])
    }

    // MARK: - 61-byte native bridge and BRIDGED_ACK

    @MainActor
    func testSendTextSealsNativeBridgeAndDeliversOnBridgedAck() async throws {
        let h = try HardwareHarness()
        _ = try await h.manager.pair(qr: h.qr, code: h.code)
        await h.node.setAutoAckBridged(false)
        let link = try XCTUnwrap(h.factory.lastLink)

        let text = "hello hardware node"
        let returned = try await h.manager.sendText(contactId: h.contactId, text: text)
        XCTAssertTrue(returned.isEmpty)

        let messages = await h.node.bridgeMessages
        XCTAssertEqual(messages.count, 1)
        let message = try XCTUnwrap(messages.first)
        XCTAssertEqual(message.envelope.kind, .text)
        XCTAssertEqual(message.envelope.body, text)
        XCTAssertEqual(message.envelope.id, message.messageID)
        XCTAssertEqual(
            message.ciphertextByteCount - message.plaintextByteCount,
            PopopxHardwareNativeBridge.overhead
        )
        XCTAssertEqual(message.ciphertextByteCount - message.plaintextByteCount, 61)
        XCTAssertFalse(String(decoding: message.rawPayload, as: UTF8.self).contains(text))

        var entries = decodeLedger(h.store.ledger)
        XCTAssertEqual(entries.count, 1)
        let entry = try XCTUnwrap(entries.first)
        XCTAssertFalse(entry.inbound)
        XCTAssertFalse(entry.delivered)
        XCTAssertTrue(entry.read)
        XCTAssertEqual(entry.text, text)
        XCTAssertEqual(entry.messageId, message.messageID)
        XCTAssertEqual(entry.contactId, h.contactId)
        XCTAssertEqual(entry.timestampMs, 5_000)

        let ackFrames = try await h.node.outboundBridgedAckFrames(messageID: message.messageID)
        link.emitFrames(ackFrames)
        let delivered = await waitUntil {
            decodeLedger(h.store.ledger)
                .first(where: { $0.messageId == message.messageID })?.delivered == true
        }
        XCTAssertTrue(delivered)
        entries = decodeLedger(h.store.ledger)
        XCTAssertEqual(entries.count, 1)
        XCTAssertEqual(entries.first?.messageId, message.messageID)

        let framesBefore = link.frameCount
        let blankReturned = try await h.manager.sendText(contactId: h.contactId, text: "  \n ")
        XCTAssertTrue(blankReturned.isEmpty)
        XCTAssertEqual(link.frameCount, framesBefore)
        XCTAssertEqual(decodeLedger(h.store.ledger).count, 1)

        await assertHardwareError(.notPaired) {
            _ = try await h.manager.sendText(contactId: 7_999_999_999, text: "hi")
        }
        XCTAssertEqual(h.manager.lastError, .notPaired)
        XCTAssertEqual(link.frameCount, framesBefore)
    }

    @MainActor
    func testInboundEnvelopeAddsLedgerAcksAndDedupes() async throws {
        let h = try HardwareHarness()
        _ = try await h.manager.pair(qr: h.qr, code: h.code)
        let link = try XCTUnwrap(h.factory.lastLink)

        link.emitFrames(
            try plainInboundFrames(phone: h.phone, id: messageIDOne, body: "from the node", sentAt: 1_700_000_001_000)
        )
        let firstAcked = await waitUntil {
            let ids = await h.node.receivedAckIDs
            return ids.contains(messageIDOne)
        }
        XCTAssertTrue(firstAcked)

        var entries = decodeLedger(h.store.ledger)
        XCTAssertEqual(entries.count, 1)
        let first = try XCTUnwrap(entries.first)
        XCTAssertTrue(first.inbound)
        XCTAssertTrue(first.delivered)
        XCTAssertFalse(first.read)
        XCTAssertEqual(first.text, "from the node")
        XCTAssertEqual(first.messageId, messageIDOne)
        XCTAssertEqual(first.contactId, h.contactId)
        XCTAssertEqual(first.timestampMs, 1_700_000_001_000)
        XCTAssertLessThan(first.localItemId, 0)

        link.emitFrames(
            try plainInboundFrames(phone: h.phone, id: messageIDOne, body: "from the node", sentAt: 1_700_000_001_000)
        )
        let ackedTwice = await waitUntil {
            let ids = await h.node.receivedAckIDs
            return ids.filter { $0 == messageIDOne }.count >= 2
        }
        XCTAssertTrue(ackedTwice)
        XCTAssertEqual(decodeLedger(h.store.ledger).count, 1)

        link.emitFrames(
            try plainInboundFrames(phone: h.phone, id: messageIDTwo, body: "second", sentAt: 1_700_000_002_000)
        )
        let secondAcked = await waitUntil {
            let ids = await h.node.receivedAckIDs
            return ids.contains(messageIDTwo)
        }
        XCTAssertTrue(secondAcked)
        entries = decodeLedger(h.store.ledger)
        XCTAssertEqual(entries.count, 2)
        let second = try XCTUnwrap(entries.first(where: { $0.messageId == messageIDTwo }))

        h.manager.markRead(contactId: h.contactId, itemIds: [second.localItemId])
        entries = decodeLedger(h.store.ledger)
        XCTAssertEqual(entries.first(where: { $0.messageId == messageIDTwo })?.read, true)
        XCTAssertEqual(entries.first(where: { $0.messageId == messageIDOne })?.read, false)

        h.manager.markRead(contactId: h.contactId)
        XCTAssertTrue(decodeLedger(h.store.ledger).allSatisfy(\.read))
        XCTAssertGreaterThanOrEqual(h.manager.ledgerItems(forContactId: h.contactId).count, 2)

        h.manager.clearHistory(contactId: h.contactId)
        XCTAssertTrue(h.manager.ledgerItems(forContactId: h.contactId).isEmpty)
        XCTAssertTrue(decodeLedger(h.store.ledger).isEmpty)
    }

    @MainActor
    func testInboundNativeBridgeRequestOpensSealedEnvelopeAndRejectsWrongSender() async throws {
        let h = try HardwareHarness()
        _ = try await h.manager.pair(qr: h.qr, code: h.code)
        let link = try XCTUnwrap(h.factory.lastLink)
        let imposter = try PopopxHardwarePairIdentity(
            id: "node-evil",
            x25519Private: Data(repeating: 0x99, count: 32)
        )

        link.emitFrames(
            try sealedInboundFrames(
                phone: h.phone,
                sender: imposter,
                messageID: messageIDTwo,
                body: "forged",
                sentAt: 1_700_000_008_000
            )
        )
        link.emitFrames(
            try sealedInboundFrames(
                phone: h.phone,
                sender: h.nodeIdentity,
                messageID: messageIDOne,
                body: "sealed hello",
                sentAt: 1_700_000_009_000
            )
        )
        let acked = await waitUntil {
            let ids = await h.node.receivedAckIDs
            return ids.contains(messageIDOne)
        }
        XCTAssertTrue(acked)

        let entries = decodeLedger(h.store.ledger)
        XCTAssertEqual(entries.count, 1)
        let entry = try XCTUnwrap(entries.first)
        XCTAssertEqual(entry.messageId, messageIDOne)
        XCTAssertEqual(entry.text, "sealed hello")
        XCTAssertTrue(entry.inbound)
        XCTAssertEqual(entry.timestampMs, 1_700_000_009_000)

        let ackIDs = await h.node.receivedAckIDs
        XCTAssertFalse(ackIDs.contains(messageIDTwo))
    }

    @MainActor
    func testInboundOfflineTimestampFallsBackToLocalReceiveTime() async throws {
        let receiveMs: UInt64 = 1_700_000_000_000
        let chatID = "@\(PopopxHardwareContactID.contactId(forNodeID: "node-1"))"
        let previousChatId = ChatModel.shared.chatId
        ChatModel.shared.removeChat(chatID)
        ChatModel.shared.chatId = nil
        defer {
            ChatModel.shared.removeChat(chatID)
            ChatModel.shared.chatId = previousChatId
        }

        let h = try HardwareHarness(
            nowMs: receiveMs,
            qrIssuedMs: receiveMs - 1_000,
            usesChatIntegration: true
        )
        _ = try await h.manager.pair(qr: h.qr, code: h.code)
        let link = try XCTUnwrap(h.factory.lastLink)

        link.emitFrames(
            try plainInboundFrames(
                phone: h.phone,
                id: messageIDOne,
                body: "offline uptime",
                sentAt: 5_000
            )
        )
        let firstAcked = await waitUntil {
            let ids = await h.node.receivedAckIDs
            return ids.contains(messageIDOne)
        }
        XCTAssertTrue(firstAcked)

        link.emitFrames(
            try sealedInboundFrames(
                phone: h.phone,
                sender: h.nodeIdentity,
                messageID: messageIDTwo,
                body: "sealed offline",
                sentAt: 123_456
            )
        )
        let secondAcked = await waitUntil {
            let ids = await h.node.receivedAckIDs
            return ids.contains(messageIDTwo)
        }
        XCTAssertTrue(secondAcked)

        let entries = decodeLedger(h.store.ledger)
        XCTAssertEqual(entries.count, 2)
        let plain = try XCTUnwrap(entries.first(where: { $0.messageId == messageIDOne }))
        let sealed = try XCTUnwrap(entries.first(where: { $0.messageId == messageIDTwo }))
        XCTAssertEqual(plain.timestampMs, receiveMs)
        XCTAssertEqual(sealed.timestampMs, receiveMs)
        XCTAssertGreaterThan(plain.timestampMs, PopopxHardwareNodeProtocol.minimumInboundTimestampMs)

        let expectedDate = Date(timeIntervalSince1970: Double(receiveMs) / 1_000)
        let restoredItems = h.manager.ledgerItems(forContactId: h.contactId)
        XCTAssertEqual(restoredItems.count, 2)
        for item in restoredItems {
            XCTAssertEqual(item.meta.itemTs, expectedDate)
        }

        h.manager.reattachChats()
        let chat = try XCTUnwrap(ChatModel.shared.getContactChat(h.contactId))
        let itemsByID = Dictionary(
            uniqueKeysWithValues: chat.chatItems.compactMap { item in
                item.meta.itemSharedMsgId.map { ($0, item) }
            }
        )
        let plainItem = try XCTUnwrap(itemsByID[messageIDOne])
        let sealedItem = try XCTUnwrap(itemsByID[messageIDTwo])
        XCTAssertEqual(plainItem.meta.itemTs, expectedDate)
        XCTAssertEqual(sealedItem.meta.itemTs, expectedDate)
    }

    // MARK: - One-tap sealed PPV1 provisioning and entry state

    @MainActor
    func testProvisionEntryStatePureHelperCoversAllSources() {
        XCTAssertEqual(
            popopxHardwareProvisionEntryState(
                nodeID: "   ",
                provisionedNodeIDs: ["node-1"],
                relayConfiguredAtMs: 5_000,
                runtimeProvisioned: true
            ),
            .notConfigured
        )
        XCTAssertEqual(
            popopxHardwareProvisionEntryState(
                nodeID: "node-1",
                provisionedNodeIDs: [],
                relayConfiguredAtMs: nil
            ),
            .notConfigured
        )
        XCTAssertEqual(
            popopxHardwareProvisionEntryState(
                nodeID: " node-1 ",
                provisionedNodeIDs: ["node-1"],
                relayConfiguredAtMs: nil
            ),
            .configured
        )
        XCTAssertEqual(
            popopxHardwareProvisionEntryState(
                nodeID: "node-1",
                provisionedNodeIDs: [" node-1 "],
                relayConfiguredAtMs: nil
            ),
            .configured
        )
        XCTAssertEqual(
            popopxHardwareProvisionEntryState(
                nodeID: "node-2",
                provisionedNodeIDs: [],
                relayConfiguredAtMs: 5_000
            ),
            .configured
        )
        XCTAssertEqual(
            popopxHardwareProvisionEntryState(
                nodeID: "node-2",
                provisionedNodeIDs: [],
                relayConfiguredAtMs: nil,
                runtimeProvisioned: true
            ),
            .configured
        )
        XCTAssertEqual(
            popopxHardwareProvisionEntryState(
                nodeID: "node-3",
                provisionedNodeIDs: ["node-2"],
                relayConfiguredAtMs: nil
            ),
            .notConfigured
        )
    }

    @MainActor
    func testOneTapProvisionSealsPPV1WithoutPlaintextAndSyncsEntryState() async throws {
        let h = try HardwareHarness()
        _ = try await h.manager.pair(qr: h.qr, code: h.code)
        XCTAssertEqual(h.manager.provisionEntryState(forNodeID: "node-1"), .notConfigured)
        XCTAssertFalse(h.manager.isProvisioned(nodeID: "node-1"))
        XCTAssertFalse(h.manager.isProvisioned(contactId: h.contactId))
        XCTAssertNil(h.manager.provisionRecord(forContactId: h.contactId))
        XCTAssertNil(h.store.provisionRecords)

        try await h.manager.provisionOneTap(contactId: h.contactId)

        let smpQueue = "hw-node-1-\(tokenHex(0x01))"
        let xftpQueue = "hw-node-1-\(tokenHex(0x02))"
        let key = Data(repeating: 0x03, count: 32)
        let smpRelay = "\(smpRelayBase)/\(smpQueue)"
        let xftpRelay = "xftp://xftp-key@xftp.relay.invalid:443/\(xftpQueue)"
        let expectedFingerprint = PopopxHardwareProvisionMapping.nodeRecipientFingerprint(
            nodeID: "node-1"
        )

        var provisions = await h.node.receivedProvisions
        XCTAssertEqual(provisions.count, 1)
        let provision = try XCTUnwrap(provisions.first)
        let smp = try XCTUnwrap(provision.smp)
        XCTAssertEqual(smp.host, "smp.relay.invalid")
        XCTAssertEqual(smp.port, 5223)
        XCTAssertEqual(smp.relayAddress, smpRelay)
        XCTAssertEqual(smp.queueID, smpQueue)
        XCTAssertEqual(smp.recipientFingerprint, expectedFingerprint)
        XCTAssertEqual(smp.recipientKey, key)
        XCTAssertTrue(
            PopopxHardwareProvisionMapping.isValidFullRelayAddress(
                smp.relayAddress,
                expectedKind: .smp
            )
        )
        let xftp = try XCTUnwrap(provision.xftp)
        XCTAssertEqual(xftp.relayAddress, xftpRelay)
        XCTAssertTrue(
            PopopxHardwareProvisionMapping.isValidFullRelayAddress(
                xftp.relayAddress,
                expectedKind: .xftp
            )
        )
        XCTAssertEqual(xftp.queueID, xftpQueue)
        XCTAssertEqual(xftp.recipientKey, key)

        XCTAssertFalse(h.manager.isProvisioning)
        XCTAssertNil(h.manager.lastError)
        XCTAssertEqual(h.manager.connectionState, .connected(nodeID: "node-1"))
        XCTAssertEqual(h.manager.provisionEntryState(forNodeID: "node-1"), .configured)
        XCTAssertTrue(h.manager.isProvisioned(nodeID: "node-1"))
        XCTAssertTrue(h.manager.isProvisioned(contactId: h.contactId))
        let record = PopopxHardwareProvisionRecord(
            hasSMP: true,
            hasXFTP: true,
            updatedAtMs: 5_000
        )
        XCTAssertEqual(h.manager.provisionRecord(forContactId: h.contactId), record)
        let meta = decodeMeta(h.store.friendMeta)
        XCTAssertEqual(meta["node-1"]?.relayConfiguredAtMs, 5_000)
        XCTAssertEqual(meta["node-1"]?.peripheralIdentifier, "fake-peripheral-1")
        XCTAssertEqual(decodeRecords(h.store.provisionRecords)[String(h.contactId)], record)
        XCTAssertEqual(
            h.manager.friend(forNodeID: "node-1")?.peripheralIdentifier,
            "fake-peripheral-1"
        )

        let rawRequests = await h.node.provisionRequests
        XCTAssertEqual(rawRequests.count, 1)
        let rawRequest = try XCTUnwrap(rawRequests.first)
        assertNoRelaySecrets(rawRequest, smpQueue: smpQueue, xftpQueue: xftpQueue, key: key)
        let persisted = [
            h.store.friendsArchive,
            h.store.friendMeta,
            h.store.ledger,
            h.store.provisionRecords
        ].compactMap { $0 }
        XCTAssertFalse(persisted.isEmpty)
        for data in persisted {
            assertNoRelaySecrets(data, smpQueue: smpQueue, xftpQueue: xftpQueue, key: key)
        }

        try await h.manager.provisionOneTap(contactId: h.contactId)
        let resyncSMPQueue = "hw-node-1-\(tokenHex(0x04))"
        let resyncXFTPQueue = "hw-node-1-\(tokenHex(0x05))"
        let resyncKey = Data(repeating: 0x06, count: 32)
        provisions = await h.node.receivedProvisions
        XCTAssertEqual(provisions.count, 2)
        let resync = try XCTUnwrap(provisions.last)
        XCTAssertEqual(resync.smp?.queueID, resyncSMPQueue)
        XCTAssertEqual(resync.smp?.recipientKey, resyncKey)
        XCTAssertEqual(resync.smp?.recipientFingerprint, expectedFingerprint)
        XCTAssertEqual(resync.xftp?.queueID, resyncXFTPQueue)
        XCTAssertEqual(resync.xftp?.recipientKey, resyncKey)
        XCTAssertNotEqual(resync.smp?.recipientKey, key)
        let resyncSMPRelay = "\(smpRelayBase)/\(resyncSMPQueue)"
        let resyncXFTPRelay = "xftp://xftp-key@xftp.relay.invalid:443/\(resyncXFTPQueue)"
        XCTAssertEqual(resync.smp?.relayAddress, resyncSMPRelay)
        XCTAssertEqual(resync.xftp?.relayAddress, resyncXFTPRelay)
        XCTAssertTrue(
            PopopxHardwareProvisionMapping.isValidFullRelayAddress(
                resyncSMPRelay,
                expectedKind: .smp
            )
        )
        XCTAssertTrue(
            PopopxHardwareProvisionMapping.isValidFullRelayAddress(
                resyncXFTPRelay,
                expectedKind: .xftp
            )
        )
        XCTAssertEqual(h.manager.provisionEntryState(forNodeID: "node-1"), .configured)
        let rawRequestsAfter = await h.node.provisionRequests
        XCTAssertEqual(rawRequestsAfter.count, 2)
        for raw in rawRequestsAfter {
            assertNoRelaySecrets(raw, smpQueue: smpQueue, xftpQueue: xftpQueue, key: key)
            assertNoRelaySecrets(
                raw,
                smpQueue: resyncSMPQueue,
                xftpQueue: resyncXFTPQueue,
                key: resyncKey
            )
        }

        let restoreFactory = FakeHardwareNodeLinkFactory(node: h.node, plan: h.plan)
        let restored = PopopxHardwareNodeManager(
            persistence: h.store,
            linkFactory: { restoreFactory.make() },
            phoneIdentityProvider: { h.phone },
            activeRelayProvider: { h.activeRelay },
            randomBytesProvider: { h.random.next($0) },
            usesChatIntegration: false,
            nowProvider: { h.nowMs }
        )
        XCTAssertEqual(restored.friends.count, 1)
        XCTAssertEqual(restored.provisionEntryState(forNodeID: "node-1"), .configured)
        XCTAssertTrue(restored.isProvisioned(nodeID: "node-1"))
        XCTAssertTrue(restored.isProvisioned(contactId: h.contactId))
        XCTAssertEqual(restored.provisionRecord(forContactId: h.contactId), record)
        XCTAssertEqual(restoreFactory.createdCount, 0)

        _ = try await h.manager.pair(qr: h.qr, code: h.code)
        XCTAssertEqual(h.manager.provisionEntryState(forNodeID: "node-1"), .notConfigured)
        XCTAssertFalse(h.manager.isProvisioned(nodeID: "node-1"))
        XCTAssertFalse(h.manager.isProvisioned(contactId: h.contactId))
        XCTAssertNil(h.manager.provisionRecord(forContactId: h.contactId))
        XCTAssertNil(decodeMeta(h.store.friendMeta)["node-1"]?.relayConfiguredAtMs)
        XCTAssertTrue(decodeRecords(h.store.provisionRecords).isEmpty)
    }

    @MainActor
    func testOneTapProvisionRejectTamperAcceptAndUnpaired() async throws {
        let unprepared = try HardwareHarness()
        await assertHardwareError(.notPaired) {
            try await unprepared.manager.provisionOneTap(contactId: unprepared.contactId)
        }
        XCTAssertEqual(unprepared.manager.lastError, .notPaired)
        XCTAssertEqual(unprepared.factory.createdCount, 0)
        XCTAssertFalse(unprepared.manager.isProvisioning)

        let h = try HardwareHarness()
        _ = try await h.manager.pair(qr: h.qr, code: h.code)
        await h.node.setProvisionReply(.reject)
        await assertHardwareError(.provisionRejected) {
            try await h.manager.provisionOneTap(contactId: h.contactId)
        }
        XCTAssertEqual(h.manager.lastError, .provisionRejected)
        XCTAssertEqual(h.manager.lastError?.diagnosticCode, "provision_rejected")
        let description = try XCTUnwrap(h.manager.lastError?.errorDescription)
        XCTAssertFalse(description.contains("smp.relay.invalid"))
        XCTAssertFalse(description.contains("xftp.relay.invalid"))
        XCTAssertFalse(description.contains("smp://"))
        XCTAssertFalse(description.contains("xftp://"))
        XCTAssertFalse(h.manager.isProvisioning)
        XCTAssertNil(h.manager.provisionRecord(forContactId: h.contactId))
        XCTAssertEqual(h.manager.provisionEntryState(forNodeID: "node-1"), .notConfigured)
        XCTAssertNil(h.store.provisionRecords)
        XCTAssertEqual(h.manager.connectionState, .disconnected)
        let firstLink = try XCTUnwrap(h.factory.lastLink)
        XCTAssertEqual(firstLink.disconnectCount, 1)
        let firstReceived = await h.node.receivedProvisions.count
        XCTAssertEqual(firstReceived, 1)

        await h.node.setProvisionReply(.tamper)
        await assertHardwareError(.provisionRejected) {
            try await h.manager.provisionOneTap(contactId: h.contactId)
        }
        XCTAssertEqual(h.manager.lastError, .provisionRejected)
        XCTAssertNil(h.manager.provisionRecord(forContactId: h.contactId))
        XCTAssertNil(h.store.provisionRecords)
        let secondReceived = await h.node.receivedProvisions.count
        XCTAssertEqual(secondReceived, 2)
        let secondLink = try XCTUnwrap(h.factory.lastLink)
        XCTAssertTrue(secondLink !== firstLink)
        XCTAssertEqual(secondLink.disconnectCount, 1)

        await h.node.setProvisionReply(.accept)
        try await h.manager.provisionOneTap(contactId: h.contactId)
        XCTAssertNil(h.manager.lastError)
        let record = PopopxHardwareProvisionRecord(
            hasSMP: true,
            hasXFTP: true,
            updatedAtMs: 5_000
        )
        XCTAssertEqual(h.manager.provisionRecord(forContactId: h.contactId), record)
        XCTAssertEqual(h.manager.provisionEntryState(forNodeID: "node-1"), .configured)
        XCTAssertTrue(h.manager.isProvisioned(contactId: h.contactId))
        XCTAssertEqual(h.manager.connectionState, .connected(nodeID: "node-1"))
        let thirdLink = try XCTUnwrap(h.factory.lastLink)
        XCTAssertTrue(thirdLink !== secondLink)
        XCTAssertEqual(thirdLink.disconnectCount, 0)
        let thirdReceived = await h.node.receivedProvisions.count
        XCTAssertEqual(thirdReceived, 3)
    }

    @MainActor
    func testOneTapProvisionNoRelayInvalidConfigShortAndZeroKey() async throws {
        let empty = try HardwareHarness(
            activeRelay: PopopxHardwareActiveRelayConfig(smpServers: [], xftpServers: [])
        )
        _ = try await empty.manager.pair(qr: empty.qr, code: empty.code)
        await assertHardwareError(.noRelayAvailable) {
            try await empty.manager.provisionOneTap(contactId: empty.contactId)
        }
        XCTAssertEqual(empty.manager.lastError, .noRelayAvailable)
        XCTAssertFalse(empty.manager.isProvisioning)
        XCTAssertNil(empty.manager.provisionRecord(forContactId: empty.contactId))
        XCTAssertEqual(empty.manager.provisionEntryState(forNodeID: "node-1"), .notConfigured)
        let emptyRequests = await empty.node.provisionRequests
        XCTAssertTrue(emptyRequests.isEmpty)

        let invalid = try HardwareHarness(
            activeRelay: PopopxHardwareActiveRelayConfig(
                smpServers: [
                    "http://relay.invalid",
                    "smp://relay.invalid:notaport",
                    "smp://relay.invalid:5223"
                ],
                xftpServers: ["xftp://"]
            )
        )
        _ = try await invalid.manager.pair(qr: invalid.qr, code: invalid.code)
        await assertHardwareError(.invalidConfig) {
            try await invalid.manager.provisionOneTap(contactId: invalid.contactId)
        }
        XCTAssertEqual(invalid.manager.lastError, .invalidConfig)
        XCTAssertFalse(invalid.manager.isProvisioning)
        XCTAssertNil(invalid.manager.provisionRecord(forContactId: invalid.contactId))
        let invalidRequests = await invalid.node.provisionRequests
        XCTAssertTrue(invalidRequests.isEmpty)

        let xftpOnly = try HardwareHarness(
            activeRelay: PopopxHardwareActiveRelayConfig(
                smpServers: ["smtp://not-smp.invalid"],
                xftpServers: [xftpRelayBase]
            )
        )
        _ = try await xftpOnly.manager.pair(qr: xftpOnly.qr, code: xftpOnly.code)
        try await xftpOnly.manager.provisionOneTap(contactId: xftpOnly.contactId)
        let xftpOnlyProvisions = await xftpOnly.node.receivedProvisions
        let xftpOnlyProvision = try XCTUnwrap(xftpOnlyProvisions.first)
        XCTAssertNil(xftpOnlyProvision.smp)
        XCTAssertEqual(xftpOnlyProvision.xftp?.queueID, "hw-node-1-\(tokenHex(0x02))")
        XCTAssertEqual(xftpOnlyProvision.xftp?.recipientKey, Data(repeating: 0x03, count: 32))
        XCTAssertEqual(
            xftpOnly.manager.provisionRecord(forContactId: xftpOnly.contactId),
            PopopxHardwareProvisionRecord(hasSMP: false, hasXFTP: true, updatedAtMs: 5_000)
        )

        let shortKey = try HardwareHarness(randomBytes: { count in
            if count == 32 { return Data(repeating: 0x09, count: 31) }
            return Data(repeating: 0x07, count: count)
        })
        _ = try await shortKey.manager.pair(qr: shortKey.qr, code: shortKey.code)
        await assertHardwareError(.invalidConfig) {
            try await shortKey.manager.provisionOneTap(contactId: shortKey.contactId)
        }
        XCTAssertEqual(shortKey.manager.lastError, .invalidConfig)
        XCTAssertFalse(shortKey.manager.isProvisioning)
        XCTAssertNil(shortKey.manager.provisionRecord(forContactId: shortKey.contactId))
        let shortRequests = await shortKey.node.provisionRequests
        XCTAssertTrue(shortRequests.isEmpty)

        let zeroKey = try HardwareHarness(randomBytes: { count in
            if count == 32 { return Data(repeating: 0, count: 32) }
            return Data(repeating: 0x0A, count: count)
        })
        _ = try await zeroKey.manager.pair(qr: zeroKey.qr, code: zeroKey.code)
        try await zeroKey.manager.provisionOneTap(contactId: zeroKey.contactId)
        let zeroProvisions = await zeroKey.node.receivedProvisions
        let zeroProvision = try XCTUnwrap(zeroProvisions.first)
        var expectedKey = Data(repeating: 0, count: 32)
        expectedKey[0] = 1
        XCTAssertEqual(zeroProvision.smp?.recipientKey, expectedKey)
        XCTAssertEqual(zeroProvision.xftp?.recipientKey, expectedKey)
        XCTAssertEqual(zeroKey.manager.provisionEntryState(forNodeID: "node-1"), .configured)
    }

    @MainActor
    func testOneTapProvisionSingleFlightAndDuplicateReply() async throws {
        let h = try HardwareHarness()
        _ = try await h.manager.pair(qr: h.qr, code: h.code)
        let link = try XCTUnwrap(h.factory.lastLink)
        let pairFrames = await h.node.receivedFrames
        XCTAssertFalse(pairFrames.isEmpty)
        XCTAssertTrue(pairFrames.allSatisfy {
            $0.ttl == PopopxHardwareNodeProtocol.directTTL
        })
        XCTAssertTrue(pairFrames.contains {
            $0.type == PopopxMeshMessageType.pairingRequest.rawValue
                || $0.type == PopopxMeshMessageType.fragment.rawValue
        })
        let writesBefore = link.writeCallCount
        h.plan.emitDelayNanoseconds = 250_000_000

        let first = Task { @MainActor in
            try await h.manager.provisionOneTap(contactId: h.contactId)
        }
        let started = await waitUntil {
            let count = await h.node.provisionRequests.count
            return count == 1
        }
        XCTAssertTrue(started)
        XCTAssertTrue(h.manager.isProvisioning)

        let second = Task { @MainActor in
            try await h.manager.provisionOneTap(contactId: h.contactId)
        }
        try await first.value
        try await second.value

        XCTAssertFalse(h.manager.isProvisioning)
        XCTAssertNil(h.manager.lastError)
        let requests = await h.node.provisionRequests
        XCTAssertEqual(requests.count, 1)
        let provisions = await h.node.receivedProvisions
        XCTAssertEqual(provisions.count, 1)
        XCTAssertEqual(link.writeCallCount - writesBefore, 1)
        let allFrames = await h.node.receivedFrames
        let provisionFrames = Array(allFrames.dropFirst(pairFrames.count))
        XCTAssertFalse(provisionFrames.isEmpty)
        XCTAssertTrue(provisionFrames.allSatisfy {
            $0.ttl == PopopxHardwareNodeProtocol.directTTL
        })
        XCTAssertTrue(provisionFrames.contains {
            $0.type == PopopxMeshMessageType.fragment.rawValue
                || $0.type == PopopxMeshMessageType.pairingRequest.rawValue
        })
        XCTAssertEqual(h.manager.provisionEntryState(forNodeID: "node-1"), .configured)
        let record = PopopxHardwareProvisionRecord(
            hasSMP: true,
            hasXFTP: true,
            updatedAtMs: 5_000
        )
        XCTAssertEqual(h.manager.provisionRecord(forContactId: h.contactId), record)

        let duplicate = try HardwareHarness()
        _ = try await duplicate.manager.pair(qr: duplicate.qr, code: duplicate.code)
        let duplicateLink = try XCTUnwrap(duplicate.factory.lastLink)
        let duplicateWritesBefore = duplicateLink.writeCallCount
        await duplicate.node.setProvisionReplyCopies(2)
        try await duplicate.manager.provisionOneTap(contactId: duplicate.contactId)
        XCTAssertFalse(duplicate.manager.isProvisioning)
        XCTAssertNil(duplicate.manager.lastError)
        XCTAssertEqual(duplicateLink.writeCallCount - duplicateWritesBefore, 1)
        let duplicateProvisions = await duplicate.node.receivedProvisions
        XCTAssertEqual(duplicateProvisions.count, 1)
        let duplicateFrames = await duplicate.node.receivedFrames
        XCTAssertTrue(duplicateFrames.allSatisfy {
            $0.ttl == PopopxHardwareNodeProtocol.directTTL
        })
        XCTAssertEqual(duplicate.manager.provisionEntryState(forNodeID: "node-1"), .configured)
        XCTAssertEqual(duplicate.manager.provisionRecord(forContactId: duplicate.contactId), record)
    }

    // MARK: - BLE identifier drift fallback

    @MainActor
    func testConnectScanFallbackReconnectsStrongestCandidateAndPersistsIdentifier() async throws {
        let oldID = "11111111-1111-1111-1111-111111111111"
        let strongID = "33333333-3333-3333-3333-333333333333"
        let weakID = "22222222-2222-2222-2222-222222222222"
        let otherID = "44444444-4444-4444-4444-444444444444"
        let serviceOnlyID = "55555555-5555-5555-5555-555555555555"
        let plan = FakeHardwareNodeLinkPlan()
        plan.directIdentifier = oldID
        let h = try HardwareHarness(plan: plan)
        let friend = try await h.manager.pair(qr: h.qr, code: h.code)
        XCTAssertEqual(friend.peripheralIdentifier, oldID)
        XCTAssertEqual(decodeMeta(h.store.friendMeta)["node-1"]?.peripheralIdentifier, oldID)
        let pairingLink = try XCTUnwrap(h.factory.lastLink)
        pairingLink.emitDisconnected()
        let dropped = await waitUntil { h.manager.connectionState == .disconnected }
        XCTAssertTrue(dropped)

        plan.failPreferredIdentifiers = [oldID]
        plan.scanResults = [
            PopopxHardwareNearbyPeripheral(
                identifier: weakID,
                name: "Cabin Phone",
                rssi: -80,
                serviceUUIDs: [PopopxHardwareNodeProtocol.serviceUUID]
            ),
            PopopxHardwareNearbyPeripheral(
                identifier: serviceOnlyID,
                name: nil,
                rssi: -30,
                serviceUUIDs: [PopopxHardwareNodeProtocol.serviceUUID]
            ),
            PopopxHardwareNearbyPeripheral(
                identifier: otherID,
                name: "Other",
                rssi: 0,
                serviceUUIDs: ["0000180F-0000-1000-8000-00805F9B34FB"]
            ),
            PopopxHardwareNearbyPeripheral(
                identifier: strongID,
                name: "popopx-relay",
                rssi: -40
            )
        ]
        await h.node.setAutoAckBridged(false)
        _ = try await h.manager.sendText(contactId: h.contactId, text: "after reboot")

        let link = try XCTUnwrap(h.factory.lastLink)
        XCTAssertTrue(link !== pairingLink)
        XCTAssertEqual(link.scanCount, 1)
        XCTAssertEqual(link.scanKnownIdentifiers, [Set([oldID])])
        XCTAssertEqual(link.connectAttempts, [oldID, strongID])
        XCTAssertEqual(link.connectTimeouts, [PopopxHardwareNodeManager.reconnectDirectConnectTimeout, 12])
        XCTAssertEqual(link.peripheralIdentifier, strongID)
        XCTAssertEqual(h.manager.connectionState, .connected(nodeID: "node-1"))
        XCTAssertEqual(h.manager.friend(forNodeID: "node-1")?.peripheralIdentifier, strongID)
        XCTAssertEqual(decodeMeta(h.store.friendMeta)["node-1"]?.peripheralIdentifier, strongID)
        let messages = await h.node.bridgeMessages
        XCTAssertEqual(messages.count, 1)
        XCTAssertEqual(messages.first?.envelope.body, "after reboot")
        let acks = await h.node.receivedAckIDs
        XCTAssertTrue(acks.isEmpty)
    }

    @MainActor
    func testReconnectShortensCachedDirectTimeoutWhilePairKeepsFullTimeout() async throws {
        let oldID = "11111111-1111-1111-1111-111111111111"
        let newID = "33333333-3333-3333-3333-333333333333"
        let plan = FakeHardwareNodeLinkPlan()
        plan.directIdentifier = oldID
        let h = try HardwareHarness(plan: plan)

        _ = try await h.manager.pair(qr: h.qr, code: h.code)
        let pairingLink = try XCTUnwrap(h.factory.lastLink)
        XCTAssertEqual(pairingLink.connectTimeouts, [12])

        pairingLink.emitDisconnected()
        let droppedForRepair = await waitUntil { h.manager.connectionState == .disconnected }
        XCTAssertTrue(droppedForRepair)

        _ = try await h.manager.pair(qr: h.qr, code: h.code)
        let repairLink = try XCTUnwrap(h.factory.lastLink)
        XCTAssertTrue(repairLink !== pairingLink)
        XCTAssertEqual(repairLink.connectAttempts, [oldID])
        XCTAssertEqual(repairLink.connectTimeouts, [12], "pairing with a cached identifier keeps the full timeout")

        repairLink.emitDisconnected()
        let droppedForReconnect = await waitUntil { h.manager.connectionState == .disconnected }
        XCTAssertTrue(droppedForReconnect)

        plan.failPreferredIdentifiers = [oldID]
        plan.scanResults = [
            PopopxHardwareNearbyPeripheral(
                identifier: newID,
                name: "POPOPX-RELAY",
                rssi: -40
            )
        ]
        await h.node.setAutoAckBridged(false)
        _ = try await h.manager.sendText(contactId: h.contactId, text: "fast reconnect")

        let link = try XCTUnwrap(h.factory.lastLink)
        XCTAssertTrue(link !== repairLink)
        XCTAssertEqual(link.connectAttempts, [oldID, newID])
        XCTAssertEqual(link.connectTimeouts, [3.5, 12])
        XCTAssertEqual(link.scanCount, 1)
        XCTAssertEqual(link.scanKnownIdentifiers, [Set([oldID])])
        XCTAssertEqual(link.peripheralIdentifier, newID)
        XCTAssertEqual(h.manager.friend(forNodeID: "node-1")?.peripheralIdentifier, newID)
        XCTAssertEqual(decodeMeta(h.store.friendMeta)["node-1"]?.peripheralIdentifier, newID)
        XCTAssertEqual(h.manager.connectionState, .connected(nodeID: "node-1"))
        let messages = await h.node.bridgeMessages
        XCTAssertEqual(messages.first?.envelope.body, "fast reconnect")
    }

    @MainActor
    func testConnectScanFallbackTriesNextCandidateAndHandlesNotFoundOrNoScan() async throws {
        let oldID = "11111111-1111-1111-1111-111111111111"
        let strongID = "33333333-3333-3333-3333-333333333333"
        let weakID = "22222222-2222-2222-2222-222222222222"
        let plan = FakeHardwareNodeLinkPlan()
        plan.directIdentifier = oldID
        let h = try HardwareHarness(plan: plan)
        _ = try await h.manager.pair(qr: h.qr, code: h.code)
        let pairingLink = try XCTUnwrap(h.factory.lastLink)
        pairingLink.emitDisconnected()
        let dropped = await waitUntil { h.manager.connectionState == .disconnected }
        XCTAssertTrue(dropped)

        plan.failPreferredIdentifiers = [oldID, strongID]
        plan.scanResults = [
            PopopxHardwareNearbyPeripheral(
                identifier: weakID,
                name: "POPOPX-RELAY",
                rssi: -75
            ),
            PopopxHardwareNearbyPeripheral(
                identifier: strongID,
                name: "POPOPX",
                rssi: -35
            )
        ]
        await h.node.setAutoAckBridged(false)
        _ = try await h.manager.sendText(contactId: h.contactId, text: "second candidate")
        let link = try XCTUnwrap(h.factory.lastLink)
        XCTAssertEqual(link.connectAttempts, [oldID, strongID, weakID])
        XCTAssertEqual(h.manager.friend(forNodeID: "node-1")?.peripheralIdentifier, weakID)
        XCTAssertEqual(decodeMeta(h.store.friendMeta)["node-1"]?.peripheralIdentifier, weakID)
        XCTAssertEqual(h.manager.connectionState, .connected(nodeID: "node-1"))

        let missingPlan = FakeHardwareNodeLinkPlan()
        missingPlan.directIdentifier = oldID
        let missing = try HardwareHarness(plan: missingPlan)
        _ = try await missing.manager.pair(qr: missing.qr, code: missing.code)
        let missingPairingLink = try XCTUnwrap(missing.factory.lastLink)
        missingPairingLink.emitDisconnected()
        let missingDropped = await waitUntil { missing.manager.connectionState == .disconnected }
        XCTAssertTrue(missingDropped)
        missingPlan.failPreferredIdentifiers = [oldID]
        missingPlan.scanResults = [
            PopopxHardwareNearbyPeripheral(
                identifier: "44444444-4444-4444-4444-444444444444",
                name: "Other",
                rssi: -10,
                serviceUUIDs: ["0000180F-0000-1000-8000-00805F9B34FB"]
            ),
            PopopxHardwareNearbyPeripheral(
                identifier: "55555555-5555-5555-5555-555555555555",
                name: "Cabin Phone",
                rssi: -5,
                serviceUUIDs: [PopopxHardwareNodeProtocol.serviceUUID]
            )
        ]
        await assertHardwareError(.notFound) {
            _ = try await missing.manager.sendText(contactId: missing.contactId, text: "nobody home")
        }
        XCTAssertEqual(missing.manager.lastError, .notFound)
        XCTAssertEqual(missing.manager.connectionState, .disconnected)
        XCTAssertEqual(missing.manager.friend(forNodeID: "node-1")?.peripheralIdentifier, oldID)
        XCTAssertEqual(decodeMeta(missing.store.friendMeta)["node-1"]?.peripheralIdentifier, oldID)
        let missingLink = try XCTUnwrap(missing.factory.lastLink)
        XCTAssertEqual(missingLink.scanCount, 1)
        XCTAssertEqual(missingLink.scanKnownIdentifiers, [Set([oldID])])
        XCTAssertEqual(missingLink.connectAttempts, [oldID])

        let offPlan = FakeHardwareNodeLinkPlan()
        offPlan.directConnectError = .bluetoothOff
        let off = try HardwareHarness(plan: offPlan)
        await assertHardwareError(.bluetoothOff) {
            _ = try await off.manager.pair(qr: off.qr, code: off.code)
        }
        let offLink = try XCTUnwrap(off.factory.lastLink)
        XCTAssertEqual(offLink.scanCount, 0)
        XCTAssertEqual(offLink.connectAttempts, ["<direct>"])
    }

    @MainActor
    func testPairAndReconnectRecordScanTelemetry() async throws {
        let oldID = "11111111-1111-1111-1111-111111111111"
        let strongID = "33333333-3333-3333-3333-333333333333"
        let plan = FakeHardwareNodeLinkPlan()
        plan.directIdentifier = oldID
        plan.connectReport = PopopxHardwareScanReport(filteredNonHardwareCount: 4)
        plan.connectDelayNanoseconds = 30_000_000
        let h = try HardwareHarness(plan: plan)
        _ = try await h.manager.pair(qr: h.qr, code: h.code)
        let pairTelemetry = try XCTUnwrap(h.manager.lastScanTelemetry)
        XCTAssertEqual(pairTelemetry.phase, .pair)
        XCTAssertGreaterThanOrEqual(pairTelemetry.scanLockMs, 20)
        XCTAssertEqual(pairTelemetry.filteredNonHardwareCount, 4)

        let pairingLink = try XCTUnwrap(h.factory.lastLink)
        pairingLink.emitDisconnected()
        let dropped = await waitUntil { h.manager.connectionState == .disconnected }
        XCTAssertTrue(dropped)

        plan.failPreferredIdentifiers = [oldID]
        plan.scanResults = [
            PopopxHardwareNearbyPeripheral(
                identifier: strongID,
                name: "popopx-relay",
                rssi: -40
            )
        ]
        plan.scanReport = PopopxHardwareScanReport(filteredNonHardwareCount: 7)
        plan.scanDelayNanoseconds = 40_000_000
        await h.node.setAutoAckBridged(false)
        _ = try await h.manager.sendText(contactId: h.contactId, text: "telemetry")

        let reconnectTelemetry = try XCTUnwrap(h.manager.lastScanTelemetry)
        XCTAssertEqual(reconnectTelemetry.phase, .reconnect)
        XCTAssertGreaterThanOrEqual(reconnectTelemetry.scanLockMs, 30)
        XCTAssertEqual(reconnectTelemetry.filteredNonHardwareCount, 7)
        let link = try XCTUnwrap(h.factory.lastLink)
        XCTAssertEqual(link.scanCount, 1)
        XCTAssertEqual(link.connectAttempts, [oldID, strongID])
    }

    @MainActor
    func testPeripheralMatchingAndOrdering() {
        XCTAssertTrue(PopopxHardwareNodeManager.matchesFriendPeripheral(
            nodeID: "node-1",
            candidate: PopopxHardwareNearbyPeripheral(
                identifier: "a",
                name: "popopx-relay",
                rssi: -60
            )
        ))
        XCTAssertTrue(PopopxHardwareNodeManager.matchesFriendPeripheral(
            nodeID: "node-1",
            candidate: PopopxHardwareNearbyPeripheral(
                identifier: "a",
                name: "  POPOPX\n",
                rssi: -60
            )
        ))
        XCTAssertTrue(PopopxHardwareNodeManager.matchesFriendPeripheral(
            nodeID: "node-1",
            candidate: PopopxHardwareNearbyPeripheral(
                identifier: "a",
                name: "POPOPX-RELAY",
                rssi: -60,
                serviceUUIDs: [PopopxHardwareNodeProtocol.serviceUUID.lowercased()]
            )
        ))
        XCTAssertFalse(PopopxHardwareNodeManager.matchesFriendPeripheral(
            nodeID: "node-1",
            candidate: PopopxHardwareNearbyPeripheral(
                identifier: "a",
                name: "Unrelated",
                rssi: -60,
                serviceUUIDs: [PopopxHardwareNodeProtocol.serviceUUID.lowercased()]
            )
        ))
        XCTAssertFalse(PopopxHardwareNodeManager.matchesFriendPeripheral(
            nodeID: "node-1",
            candidate: PopopxHardwareNearbyPeripheral(
                identifier: "a",
                name: "Cabin Phone",
                rssi: -60,
                serviceUUIDs: [PopopxHardwareNodeProtocol.serviceUUID]
            )
        ))
        XCTAssertFalse(PopopxHardwareNodeManager.matchesFriendPeripheral(
            nodeID: "node-1",
            candidate: PopopxHardwareNearbyPeripheral(
                identifier: "a",
                name: "POPOPX-RELAY",
                rssi: -60,
                serviceUUIDs: ["0000180F-0000-1000-8000-00805F9B34FB"]
            )
        ))
        XCTAssertTrue(PopopxHardwareNodeManager.matchesFriendPeripheral(
            nodeID: "node-1",
            candidate: PopopxHardwareNearbyPeripheral(
                identifier: "a",
                name: "Unrelated",
                rssi: -60,
                serviceUUIDs: ["0000180F-0000-1000-8000-00805F9B34FB"],
                nodeID: "node-1"
            )
        ))
        XCTAssertFalse(PopopxHardwareNodeManager.matchesFriendPeripheral(
            nodeID: "node-1",
            candidate: PopopxHardwareNearbyPeripheral(
                identifier: "a",
                name: "POPOPX-RELAY",
                rssi: -60,
                serviceUUIDs: [PopopxHardwareNodeProtocol.serviceUUID],
                nodeID: "node-2"
            )
        ))
        XCTAssertFalse(PopopxHardwareNodeManager.matchesFriendPeripheral(
            nodeID: "node-1",
            candidate: PopopxHardwareNearbyPeripheral(
                identifier: "a",
                name: "Unrelated",
                rssi: -60,
                serviceUUIDs: ["0000180F-0000-1000-8000-00805F9B34FB"]
            )
        ))
        XCTAssertFalse(PopopxHardwareNodeManager.matchesFriendPeripheral(
            nodeID: "   ",
            candidate: PopopxHardwareNearbyPeripheral(
                identifier: "a",
                name: "POPOPX-RELAY",
                rssi: -60
            )
        ))
        XCTAssertFalse(PopopxHardwareNodeManager.matchesFriendPeripheral(
            nodeID: "node-1",
            candidate: PopopxHardwareNearbyPeripheral(identifier: "a", name: nil, rssi: -60)
        ))
        XCTAssertTrue(PopopxHardwareNodeManager.matchesFriendPeripheral(
            nodeID: "node-1",
            candidate: PopopxHardwareNearbyPeripheral(
                identifier: "CACHED-ID",
                name: "Cabin Phone",
                rssi: -60,
                serviceUUIDs: [PopopxHardwareNodeProtocol.serviceUUID]
            ),
            storedIdentifier: "cached-id"
        ))
        XCTAssertTrue(PopopxHardwareNodeManager.matchesFriendPeripheral(
            nodeID: "node-1",
            candidate: PopopxHardwareNearbyPeripheral(
                identifier: "cached-id",
                name: nil,
                rssi: -60
            ),
            storedIdentifier: "  CACHED-ID "
        ))
        XCTAssertFalse(PopopxHardwareNodeManager.matchesFriendPeripheral(
            nodeID: "node-1",
            candidate: PopopxHardwareNearbyPeripheral(
                identifier: "cached-id",
                name: "Cabin Phone",
                rssi: -60,
                serviceUUIDs: ["0000180F-0000-1000-8000-00805F9B34FB"]
            ),
            storedIdentifier: "cached-id"
        ))
        XCTAssertFalse(PopopxHardwareNodeManager.matchesFriendPeripheral(
            nodeID: "node-1",
            candidate: PopopxHardwareNearbyPeripheral(
                identifier: "other-id",
                name: "Cabin Phone",
                rssi: -60,
                serviceUUIDs: [PopopxHardwareNodeProtocol.serviceUUID]
            ),
            storedIdentifier: "cached-id"
        ))

        let explicitLow = PopopxHardwareNearbyPeripheral(
            identifier: "d",
            name: nil,
            rssi: -99,
            nodeID: "node-1"
        )
        let strong = PopopxHardwareNearbyPeripheral(identifier: "b", name: nil, rssi: -40)
        let storedWeak = PopopxHardwareNearbyPeripheral(identifier: "c", name: nil, rssi: -90)
        let weak = PopopxHardwareNearbyPeripheral(identifier: "a", name: nil, rssi: -70)
        let ordered = PopopxHardwareNodeManager.orderPeripheralCandidates(
            [weak, storedWeak, strong, explicitLow],
            nodeID: "node-1",
            storedIdentifier: "c"
        )
        XCTAssertEqual(ordered.map(\.identifier), ["d", "c", "b", "a"])
        let tieA = PopopxHardwareNearbyPeripheral(identifier: "c", name: nil, rssi: -40)
        let tieB = PopopxHardwareNearbyPeripheral(identifier: "b", name: nil, rssi: -40)
        let tieBroken = PopopxHardwareNodeManager.orderPeripheralCandidates(
            [tieA, tieB],
            nodeID: "node-1",
            storedIdentifier: nil
        )
        XCTAssertEqual(tieBroken.map(\.identifier), ["b", "c"])
    }

    @MainActor
    func testHardwareAdvertisementFilterSkipsCabinPhonesAndRequiresNameOrCachedIdentifier() {
        let hardwareUUID = PopopxHardwareNodeProtocol.serviceUUID
        let otherUUID = "0000180F-0000-1000-8000-00805F9B34FB"
        XCTAssertFalse(PopopxHardwareBLECentralLink.matchesHardwareAdvertisement(
            identifier: "cabin-service-only",
            name: "Cabin Phone",
            serviceUUIDs: [hardwareUUID],
            knownPeripheralIdentifiers: []
        ))
        XCTAssertFalse(PopopxHardwareBLECentralLink.matchesHardwareAdvertisement(
            identifier: "unnamed-service-only",
            name: nil,
            serviceUUIDs: [hardwareUUID],
            knownPeripheralIdentifiers: []
        ))
        XCTAssertTrue(PopopxHardwareBLECentralLink.matchesHardwareAdvertisement(
            identifier: "relay-name-only",
            name: "POPOPX-RELAY",
            serviceUUIDs: [],
            knownPeripheralIdentifiers: []
        ))
        XCTAssertTrue(PopopxHardwareBLECentralLink.matchesHardwareAdvertisement(
            identifier: "short-name-lowercase",
            name: " popopx ",
            serviceUUIDs: [hardwareUUID.lowercased()],
            knownPeripheralIdentifiers: []
        ))
        XCTAssertFalse(PopopxHardwareBLECentralLink.matchesHardwareAdvertisement(
            identifier: "named-other-service",
            name: "POPOPX",
            serviceUUIDs: [otherUUID],
            knownPeripheralIdentifiers: []
        ))
        XCTAssertTrue(PopopxHardwareBLECentralLink.matchesHardwareAdvertisement(
            identifier: "cached-service",
            name: "Cabin Phone",
            serviceUUIDs: [hardwareUUID],
            knownPeripheralIdentifiers: ["CACHED-SERVICE"]
        ))
        XCTAssertTrue(PopopxHardwareBLECentralLink.matchesHardwareAdvertisement(
            identifier: "cached-no-service",
            name: nil,
            serviceUUIDs: [],
            knownPeripheralIdentifiers: ["cached-no-service"]
        ))
        XCTAssertFalse(PopopxHardwareBLECentralLink.matchesHardwareAdvertisement(
            identifier: "cached-other-service",
            name: nil,
            serviceUUIDs: [otherUUID],
            knownPeripheralIdentifiers: ["cached-other-service"]
        ))
        XCTAssertFalse(PopopxHardwareBLECentralLink.matchesHardwareAdvertisement(
            identifier: "not-cached",
            name: nil,
            serviceUUIDs: [],
            knownPeripheralIdentifiers: ["someone-else"]
        ))
    }

    func testConnectCandidateOrderPrefersCachedIdentifierThenFullRelayNameThenRSSI() {
        let staleShort = PopopxHardwareNearbyPeripheral(
            identifier: "11111111-1111-1111-1111-111111111111",
            name: "POPOPX",
            rssi: -30
        )
        let freshRelay = PopopxHardwareNearbyPeripheral(
            identifier: "22222222-2222-2222-2222-222222222222",
            name: "POPOPX-RELAY",
            rssi: -70
        )
        let weakRelay = PopopxHardwareNearbyPeripheral(
            identifier: "33333333-3333-3333-3333-333333333333",
            name: "popopx-relay",
            rssi: -80
        )
        let ordered = PopopxHardwareBLECentralLink.orderConnectCandidates(
            [staleShort, weakRelay, freshRelay],
            preferredPeripheralID: nil
        )
        XCTAssertEqual(ordered.map(\.identifier), [freshRelay.identifier, weakRelay.identifier, staleShort.identifier])

        let preferredID = UUID(uuidString: staleShort.identifier)
        let pinned = PopopxHardwareBLECentralLink.orderConnectCandidates(
            [freshRelay, staleShort],
            preferredPeripheralID: preferredID
        )
        XCTAssertEqual(pinned.map(\.identifier), [staleShort.identifier, freshRelay.identifier])
    }

    // MARK: - Persistence, cold restore, display and unpair

    @MainActor
    func testColdStartRestoresFriendsHistoryAndBridgedAckStatus() async throws {
        let nodeID = "restore-node-1"
        let contactId = PopopxHardwareContactID.contactId(forNodeID: nodeID)
        let chatID = "@\(contactId)"
        let previousChatId = ChatModel.shared.chatId
        ChatModel.shared.removeChat(chatID)
        ChatModel.shared.chatId = nil
        defer {
            ChatModel.shared.removeChat(chatID)
            ChatModel.shared.chatId = previousChatId
        }

        let h = try HardwareHarness(nodeID: nodeID, usesChatIntegration: false)
        let friend = try await h.manager.pair(qr: h.qr, code: h.code)
        await h.node.setAutoAckBridged(false)
        _ = try await h.manager.sendText(contactId: h.contactId, text: "persist me")
        let bridgeMessages = await h.node.bridgeMessages
        let sentID = try XCTUnwrap(bridgeMessages.first?.messageID)
        try await h.manager.provisionOneTap(contactId: h.contactId)
        let link = try XCTUnwrap(h.factory.lastLink)
        link.emitFrames(
            try plainInboundFrames(phone: h.phone, id: messageIDOne, body: "restore me", sentAt: 1_700_000_001_000)
        )
        let acked = await waitUntil {
            let ids = await h.node.receivedAckIDs
            return ids.contains(messageIDOne)
        }
        XCTAssertTrue(acked)
        XCTAssertEqual(decodeLedger(h.store.ledger).count, 2)
        let record = try XCTUnwrap(h.manager.provisionRecord(forContactId: h.contactId))

        let restoreFactory = FakeHardwareNodeLinkFactory(node: h.node, plan: h.plan)
        let restored = PopopxHardwareNodeManager(
            persistence: h.store,
            linkFactory: { restoreFactory.make() },
            phoneIdentityProvider: { h.phone },
            activeRelayProvider: { h.activeRelay },
            randomBytesProvider: { h.random.next($0) },
            usesChatIntegration: true,
            nowProvider: { h.nowMs }
        )
        defer {
            restored.unpair(contactId: h.contactId)
        }

        XCTAssertEqual(restored.friends, [friend])
        XCTAssertEqual(restored.provisionEntryState(forNodeID: nodeID), .configured)
        XCTAssertTrue(restored.isProvisioned(contactId: h.contactId))
        XCTAssertEqual(restored.provisionRecord(forContactId: h.contactId), record)
        XCTAssertEqual(restoreFactory.createdCount, 0)
        XCTAssertEqual(restored.connectionState, .disconnected)
        XCTAssertFalse(restored.isPairing)
        XCTAssertFalse(restored.isProvisioning)
        XCTAssertNil(restored.lastError)
        XCTAssertTrue(restored.isHardwareContact(h.contactId))
        XCTAssertTrue(PopopxHardwareContactDirectory.contains(h.contactId))
        let restoredItems = restored.ledgerItems(forContactId: h.contactId)
        XCTAssertEqual(restoredItems.map(\.text), ["restore me", "persist me"])
        XCTAssertNil(ChatModel.shared.getContactChat(h.contactId))

        var named = friend
        named.displayName = "  My Node  "
        XCTAssertEqual(restored.displayName(for: named), "My Node")
        named.displayName = "   "
        XCTAssertEqual(restored.displayName(for: named), "Hardware node \(nodeID)")
        named.displayName = String(repeating: "x", count: 80)
        XCTAssertEqual(restored.displayName(for: named).count, 60)

        restored.reattachChats()
        let chat = try XCTUnwrap(ChatModel.shared.getContactChat(h.contactId))
        XCTAssertEqual(chat.chatInfo.id, chatID)
        XCTAssertEqual(chat.chatInfo.contact?.displayName, restored.displayName(for: friend))
        XCTAssertEqual(chat.chatItems.map(\.text), ["persist me", "restore me"])
        let sentItem = try XCTUnwrap(chat.chatItems.first)
        XCTAssertEqual(sentItem.meta.itemSharedMsgId, sentID)
        XCTAssertEqual(
            sentItem.meta.itemStatus,
            .sndSent(sndProgress: .complete)
        )
        let inboundItem = try XCTUnwrap(chat.chatItems.last)
        XCTAssertEqual(inboundItem.meta.itemSharedMsgId, messageIDOne)
        XCTAssertEqual(inboundItem.meta.itemStatus, .rcvRead)

        restored.reattachChats()
        XCTAssertEqual(chat.chatItems.count, 2)
        XCTAssertEqual(chat.chatItems.map(\.text), ["persist me", "restore me"])

        ChatModel.shared.removeChat(chatID)
        XCTAssertNil(ChatModel.shared.getContactChat(h.contactId))
        restored.reattachChats()
        let recreated = try XCTUnwrap(ChatModel.shared.getContactChat(h.contactId))
        XCTAssertEqual(recreated.chatItems.map(\.text), ["persist me", "restore me"])

        try await restored.provisionOneTap(contactId: h.contactId)
        XCTAssertEqual(restoreFactory.createdCount, 1)
        XCTAssertEqual(restored.connectionState, .connected(nodeID: nodeID))
        let restoredLink = try XCTUnwrap(restoreFactory.lastLink)
        let ackFrames = try await h.node.outboundBridgedAckFrames(messageID: sentID)
        restoredLink.emitFrames(ackFrames)
        let delivered = await waitUntil {
            restored.ledgerItems(forContactId: h.contactId)
                .first(where: { $0.meta.itemSharedMsgId == sentID })?
                .meta.itemStatus == .sndRcvd(msgRcptStatus: .ok, sndProgress: .complete)
        }
        XCTAssertTrue(delivered)
        let ledgerEntries = decodeLedger(h.store.ledger)
        XCTAssertEqual(ledgerEntries.first(where: { $0.messageId == sentID })?.delivered, true)
        restored.reattachChats()
        let updatedChat = try XCTUnwrap(ChatModel.shared.getContactChat(h.contactId))
        XCTAssertEqual(updatedChat.chatItems.count, 2)
        let updatedSent = try XCTUnwrap(updatedChat.chatItems.first)
        XCTAssertEqual(updatedSent.meta.itemSharedMsgId, sentID)
        XCTAssertEqual(updatedSent.text, "persist me")
        XCTAssertEqual(updatedSent.meta.itemStatus, .sndRcvd(msgRcptStatus: .ok, sndProgress: .complete))
    }

    @MainActor
    func testPersistenceRoundTripRestoresFriendsLedgerAndProvisionFlags() async throws {
        let h = try HardwareHarness()
        let friend = try await h.manager.pair(qr: h.qr, code: h.code)
        _ = try await h.manager.sendText(contactId: h.contactId, text: "persist me")
        let messages = await h.node.bridgeMessages
        XCTAssertEqual(messages.count, 1)
        let sentID = try XCTUnwrap(messages.first?.messageID)
        try await h.manager.provisionOneTap(contactId: h.contactId)
        let link = try XCTUnwrap(h.factory.lastLink)
        link.emitFrames(
            try plainInboundFrames(phone: h.phone, id: messageIDOne, body: "restore me", sentAt: 1_700_000_001_000)
        )
        let acked = await waitUntil {
            let ids = await h.node.receivedAckIDs
            return ids.contains(messageIDOne)
        }
        XCTAssertTrue(acked)

        let record = try XCTUnwrap(h.manager.provisionRecord(forContactId: h.contactId))
        let restoreFactory = FakeHardwareNodeLinkFactory(node: h.node)
        let restored = PopopxHardwareNodeManager(
            persistence: h.store,
            linkFactory: { restoreFactory.make() },
            phoneIdentityProvider: { h.phone },
            activeRelayProvider: { h.activeRelay },
            randomBytesProvider: { h.random.next($0) },
            usesChatIntegration: false,
            nowProvider: { h.nowMs }
        )

        XCTAssertEqual(restored.friends, [friend])
        XCTAssertEqual(restored.provisionRecords, h.manager.provisionRecords)
        XCTAssertEqual(restored.provisionRecord(forContactId: h.contactId), record)
        XCTAssertEqual(restored.provisionEntryState(forNodeID: "node-1"), .configured)
        XCTAssertTrue(restored.isProvisioned(nodeID: "node-1"))
        XCTAssertTrue(restored.isProvisioned(contactId: h.contactId))
        XCTAssertEqual(restoreFactory.createdCount, 0)
        XCTAssertEqual(restored.connectionState, .disconnected)
        XCTAssertFalse(restored.isPairing)
        XCTAssertFalse(restored.isProvisioning)
        XCTAssertNil(restored.lastError)
        XCTAssertTrue(restored.isHardwareContact(h.contactId))
        XCTAssertTrue(PopopxHardwareContactDirectory.contains(h.contactId))
        XCTAssertEqual(
            restored.ledgerItems(forContactId: h.contactId).count,
            h.manager.ledgerItems(forContactId: h.contactId).count
        )
        XCTAssertEqual(restored.ledgerItems(forContactId: h.contactId).count, 2)
        let entries = decodeLedger(h.store.ledger)
        XCTAssertEqual(entries.map(\.text).sorted(), ["persist me", "restore me"])
        XCTAssertTrue(entries.contains { $0.messageId == sentID })

        var named = friend
        named.displayName = "  My Node  "
        XCTAssertEqual(restored.displayName(for: named), "My Node")
        named.displayName = "   "
        XCTAssertEqual(restored.displayName(for: named), "Hardware node node-1")
        named.displayName = String(repeating: "x", count: 80)
        XCTAssertEqual(restored.displayName(for: named).count, 60)
    }

    @MainActor
    func testUnpairRemovesFriendLedgerProvisionAndDirectory() async throws {
        let h = try HardwareHarness()
        _ = try await h.manager.pair(qr: h.qr, code: h.code)
        _ = try await h.manager.sendText(contactId: h.contactId, text: "doomed")
        try await h.manager.provisionOneTap(contactId: h.contactId)
        let link = try XCTUnwrap(h.factory.lastLink)
        link.emitFrames(
            try plainInboundFrames(phone: h.phone, id: messageIDOne, body: "inbound", sentAt: 1_700_000_001_000)
        )
        let acked = await waitUntil {
            let ids = await h.node.receivedAckIDs
            return ids.contains(messageIDOne)
        }
        XCTAssertTrue(acked)
        XCTAssertEqual(decodeLedger(h.store.ledger).count, 2)
        XCTAssertNotNil(h.manager.provisionRecord(forContactId: h.contactId))
        XCTAssertEqual(h.manager.provisionEntryState(forNodeID: "node-1"), .configured)

        h.manager.unpair(contactId: h.contactId)
        XCTAssertTrue(h.manager.friends.isEmpty)
        XCTAssertNil(h.manager.provisionRecord(forContactId: h.contactId))
        XCTAssertTrue(h.manager.provisionRecords.isEmpty)
        XCTAssertTrue(h.manager.ledgerItems(forContactId: h.contactId).isEmpty)
        XCTAssertEqual(h.manager.provisionEntryState(forNodeID: "node-1"), .notConfigured)
        XCTAssertFalse(h.manager.isProvisioned(nodeID: "node-1"))
        XCTAssertFalse(h.manager.isProvisioned(contactId: h.contactId))
        XCTAssertFalse(h.manager.isHardwareContact(h.contactId))
        XCTAssertFalse(PopopxHardwareContactDirectory.contains(h.contactId))
        XCTAssertNil(popopxHardwareContactId(fromChatId: "@\(h.contactId)"))
        XCTAssertEqual(h.manager.connectionState, .disconnected)
        XCTAssertEqual(link.disconnectCount, 1)

        let archive = try XCTUnwrap(h.store.friendsArchive)
        XCTAssertTrue(try PopopxHardwareFriendArchive.decode(archive).isEmpty)
        XCTAssertTrue(decodeLedger(h.store.ledger).isEmpty)
        XCTAssertNil(decodeMeta(h.store.friendMeta)["node-1"])
        XCTAssertTrue(decodeRecords(h.store.provisionRecords).isEmpty)

        let restoreFactory = FakeHardwareNodeLinkFactory(node: h.node)
        let restored = PopopxHardwareNodeManager(
            persistence: h.store,
            linkFactory: { restoreFactory.make() },
            phoneIdentityProvider: { h.phone },
            activeRelayProvider: { h.activeRelay },
            randomBytesProvider: { h.random.next($0) },
            usesChatIntegration: false,
            nowProvider: { h.nowMs }
        )
        XCTAssertTrue(restored.friends.isEmpty)
        XCTAssertTrue(restored.provisionRecords.isEmpty)
        XCTAssertTrue(restored.ledgerItems(forContactId: h.contactId).isEmpty)
        XCTAssertEqual(restored.provisionEntryState(forNodeID: "node-1"), .notConfigured)
        XCTAssertFalse(restored.isProvisioned(contactId: h.contactId))
        XCTAssertFalse(restored.isHardwareContact(h.contactId))
        XCTAssertEqual(restoreFactory.createdCount, 0)

        restored.unpair(contactId: 7_999_999_999)
        XCTAssertTrue(restored.friends.isEmpty)
    }
}
