//
//  PopopxMeshBridgeTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The QR `mesh_fp` extension, the same-window online→mesh switch for a fingerprint-only contact,
//  bounded multi-hop relay, the Mesh-to-Internet bridge and the shared cross-channel message-id
//  ledger. Every wire/test decision is made through fakes: no Keychain, no real radio, no network.
//

import Foundation
@testable import PopopxMeshKit
import Testing

// MARK: - Fixtures

private final class BridgeTestSecrets: PopopxMeshSecretStoring, @unchecked Sendable {
    private let lock = NSLock()
    private var items: [String: Data] = [:]

    private static func keyed(_ service: String, _ account: String) -> String { service + "\u{1}" + account }

    func data(service: String, account: String) throws -> Data? {
        lock.lock()
        defer { lock.unlock() }
        return items[Self.keyed(service, account)]
    }

    func set(_ data: Data, service: String, account: String) throws {
        lock.lock()
        defer { lock.unlock() }
        items[Self.keyed(service, account)] = data
    }

    func remove(service: String, account: String) throws {
        lock.lock()
        defer { lock.unlock() }
        items[Self.keyed(service, account)] = nil
    }

    func removeAll(service: String) throws {
        lock.lock()
        defer { lock.unlock() }
        items = items.filter { !$0.key.hasPrefix(service + "\u{1}") }
    }
}

private final class BridgeTestTransport: PopopxBLETransporting, @unchecked Sendable {
    private let lock = NSLock()
    private var sentFrames: [Data] = []
    private let linkTable: [PopopxBLELink] = [
        PopopxBLELink(isCentralRole: true, canSend: true, negotiatedMTU: 517)
    ]

    var linkID: UUID { linkTable[0].linkID }

    var state: PopopxBluetoothState { get async { .poweredOn } }
    var links: [PopopxBLELink] { get async { linkTable } }

    var frames: [Data] {
        lock.withLock { sentFrames }
    }

    var packets: [PopopxMeshPacket] { frames.compactMap { PopopxMeshPacket.decode($0) } }

    func packets(of type: PopopxMeshMessageType) -> [PopopxMeshPacket] {
        packets.filter { $0.decodedType == type }
    }

    func setDelegate(_ delegate: (any PopopxBLETransportDelegate)?) async {}
    func start() async {}
    func stop() async {}

    func send(_ data: Data, to linkID: UUID) async -> Bool {
        lock.withLock { sentFrames.append(data) }
        return true
    }

    func notifySubscribers(_ data: Data) async {
        lock.withLock { sentFrames.append(data) }
    }

    func connect(to linkID: UUID) async {}
    func disconnect(_ linkID: UUID) async {}
}

private actor BridgeDelivererFake: PopopxSMPBridgeDelivering {
    private(set) var envelopes: [PopopxMeshBridgeEnvelope] = []
    private var failure: PopopxMeshBridgeError?

    func setFailure(_ error: PopopxMeshBridgeError?) { failure = error }

    func deliverBridgeEnvelope(
        _ envelope: PopopxMeshBridgeEnvelope
    ) async -> Result<PopopxSMPBridgeReceipt, PopopxMeshBridgeError> {
        if let failure { return .failure(failure) }
        envelopes.append(envelope)
        return .success(PopopxSMPBridgeReceipt(
            relayReference: "smp-ref-\(envelopes.count)",
            acceptedAt: Date(timeIntervalSince1970: 1_800_000_000)
        ))
    }

    var count: Int { envelopes.count }
    var firstCiphertext: Data? { envelopes.first?.ciphertext }
}

private final class BridgeEventCollector: @unchecked Sendable {
    private let lock = NSLock()
    private var acks: [PopopxMeshBridgedAck] = []
    private var inbounds: [PopopxMeshInbound] = []
    private var task: Task<Void, Never>?

    func start(_ hub: PopopxMeshEventHub) async {
        let stream = await hub.subscribe()
        task = Task { [weak self] in
            for await event in stream {
                guard let self else { return }
                switch event {
                case let .bridgedAck(ack):
                    self.lock.withLock { self.acks.append(ack) }
                case let .inbound(inbound):
                    self.lock.withLock { self.inbounds.append(inbound) }
                default:
                    break
                }
            }
        }
    }

    func stop() {
        task?.cancel()
        task = nil
    }

    var bridgedAcks: [PopopxMeshBridgedAck] {
        lock.withLock { acks }
    }

    var inboundMessages: [PopopxMeshInbound] {
        lock.withLock { inbounds }
    }

    func waitForInbound(messageId: String, timeout: TimeInterval = 3) async -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if inboundMessages.contains(where: { $0.messageId == messageId }) { return true }
            try? await Task.sleep(nanoseconds: 5_000_000)
        }
        return inboundMessages.contains(where: { $0.messageId == messageId })
    }

    func waitForAck(
        messageId: String,
        accepted: Bool,
        timeout: TimeInterval = 3
    ) async -> PopopxMeshBridgedAck? {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if let match = bridgedAcks.first(where: {
                $0.messageId == messageId && $0.accepted == accepted
            }) {
                return match
            }
            try? await Task.sleep(nanoseconds: 5_000_000)
        }
        return bridgedAcks.first(where: { $0.messageId == messageId && $0.accepted == accepted })
    }
}

private struct BridgeTestNode {
    let engine: PopopxMeshEngine
    let transport: BridgeTestTransport
    let collector: BridgeEventCollector
    let risk: PopopxMeshSecurityRiskCounters
    let directory: URL

    func cleanUp() {
        collector.stop()
        try? FileManager.default.removeItem(at: directory)
    }
}

private func bridgeTemporaryDirectory() throws -> URL {
    let url = URL(fileURLWithPath: NSTemporaryDirectory(), isDirectory: true)
        .appendingPathComponent("popopx-bridge-tests-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
    return url
}

private func bridgeWait(timeout: TimeInterval = 3, _ condition: () async -> Bool) async -> Bool {
    let deadline = Date().addingTimeInterval(timeout)
    while Date() < deadline {
        if await condition() { return true }
        try? await Task.sleep(nanoseconds: 5_000_000)
    }
    return await condition()
}

private func makeBridgeNode(
    name: String,
    defaultHopTTL: Int = 5,
    bridgeService: PopopxMeshBridgeService,
    anonymousBridgeAllowedProvider: @escaping @Sendable () -> Bool = { true },
    handshakeTimeout: TimeInterval? = nil
) async throws -> BridgeTestNode {
    let directory = try bridgeTemporaryDirectory()
    let secrets = BridgeTestSecrets()
    let transport = BridgeTestTransport()
    let hub = PopopxMeshEventHub()
    let collector = BridgeEventCollector()
    await collector.start(hub)
    let risk = PopopxMeshSecurityRiskCounters()
    var config = PopopxMeshConfig.default
    config.relayMinDelay = 0
    config.relayMaxDelay = 0.001
    config.maintenanceInterval = 3_600
    if let handshakeTimeout { config.handshakeTimeout = handshakeTimeout }
    let engine = PopopxMeshEngine(
        config: config,
        transport: transport,
        hub: hub,
        secrets: secrets,
        groupStore: PopopxGroupStore(secrets: secrets, directory: directory),
        groupHub: PopopxMeshGroupEventHub(),
        defaultHopTTL: defaultHopTTL,
        bridgeService: bridgeService,
        anonymousBridgeAllowedProvider: anonymousBridgeAllowedProvider,
        riskCounters: risk
    )
    await engine.start(nickname: name)
    return BridgeTestNode(
        engine: engine,
        transport: transport,
        collector: collector,
        risk: risk,
        directory: directory
    )
}

private func completeBridgeHandshake(_ sender: BridgeTestNode, _ target: BridgeTestNode) async throws {
    let senderKey = await sender.engine.localMeshPublicKeyHex
    let targetKey = await target.engine.localMeshPublicKeyHex
    await sender.engine.beginHandshake(with: targetKey)
    #expect(await bridgeWait { !sender.transport.packets(of: .noiseHandshake).isEmpty })
    let msg1 = try #require(sender.transport.packets(of: .noiseHandshake).first)
    target.engine.bleTransport(
        target.transport,
        didReceive: try #require(msg1.encoded(padded: false)),
        from: target.transport.linkID
    )
    #expect(await bridgeWait { !target.transport.packets(of: .noiseHandshake).isEmpty })
    let msg2 = try #require(target.transport.packets(of: .noiseHandshake).first)
    sender.engine.bleTransport(
        sender.transport,
        didReceive: try #require(msg2.encoded(padded: false)),
        from: sender.transport.linkID
    )
    #expect(await bridgeWait { sender.transport.packets(of: .noiseHandshake).count >= 2 })
    let msg3 = try #require(sender.transport.packets(of: .noiseHandshake).last)
    target.engine.bleTransport(
        target.transport,
        didReceive: try #require(msg3.encoded(padded: false)),
        from: target.transport.linkID
    )
    let handshakeDone = await bridgeWait {
        let senderPeers = await sender.engine.peers()
        let targetPeers = await target.engine.peers()
        return senderPeers.contains { $0.meshPublicKey == Data(popopxHex: targetKey) }
            && targetPeers.contains { $0.meshPublicKey == Data(popopxHex: senderKey) }
    }
    #expect(handshakeDone)
}

private func disabledBridgeService() -> PopopxMeshBridgeService {
    PopopxMeshBridgeService(
        enabledProvider: { false },
        onlineProvider: { false }
    )
}

private func bridgeTestEnvelope(
    id: String,
    hopTTL: Int = PopopxMeshHopPolicy.defaultHopTTL,
    localMeshOnly: Bool = false,
    payloadKind: PopopxMeshBridgePayloadKind = .text,
    ciphertext: Data = Data("opaque-bridge-ciphertext".utf8),
    packetId: String? = nil
) -> PopopxMeshBridgeEnvelope {
    PopopxMeshBridgeEnvelope(
        messageId: id,
        packetId: packetId ?? "pkt-\(id)",
        smpHeader: PopopxMeshSMPDeliveryHeader(
            relayAddress: "smp://relay.example.invalid/queue",
            recipientKey: "recipient-key-1234",
            queueID: "queue-1"
        ),
        ciphertext: ciphertext,
        payloadKind: payloadKind,
        localMeshOnly: localMeshOnly,
        hopTTL: hopTTL
    )
}

private func firstBridgeFrame(_ transport: BridgeTestTransport) -> Data? {
    transport.frames.first { PopopxMeshPacket.decode($0)?.decodedType == .meshBridge }
}

// MARK: - ① QR mesh_fp + first-connect binding

@Suite("PopopxMeshFingerprintQR")
struct PopopxMeshFingerprintQRTests {

    @Test("Old QR without mesh_fp is unchanged; new QR round-trips and replaces duplicates")
    func meshFingerprintRoundTripAndBackwardCompatibility() throws {
        let identity = PopopxMeshIdentity.generate()
        let fingerprint = identity.meshFingerprintHex
        #expect(PopopxMeshIdentity.isValidMeshFingerprint(fingerprint))
        #expect(PopopxMeshIdentity.fingerprintHex(publicKey: identity.publicKey) == fingerprint)

        let legacy = "https://popopx.chat/i#AbCdEfGh0123456789IJKL?h=smp1.example.invalid&p=5223&c=Zm9vYmFyYmF6"
        let legacyResult = PopopxInviteMeshFingerprint.extract(from: legacy)
        #expect(legacyResult.cleanURI == legacy)
        #expect(legacyResult.meshFingerprintHex == nil)

        let attached = PopopxInviteMeshFingerprint.attach(to: legacy, meshFingerprintHex: fingerprint)
        #expect(attached.contains("mesh_fp=\(fingerprint)"))
        let parsed = PopopxInviteMeshFingerprint.extract(from: attached)
        #expect(parsed.cleanURI == legacy)
        #expect(parsed.meshFingerprintHex == fingerprint)

        // The fragment query (`.../contact#/?v=2&smp=...`) is the active query on contact links.
        let fragmentLink = "https://popopx.chat/contact#/?v=2&smp=smp%3A%2F%2Fabc%40smp.example.invalid%2Fqueue"
        let fragmentAttached = PopopxInviteMeshFingerprint.attach(to: fragmentLink, meshFingerprintHex: fingerprint)
        #expect(fragmentAttached.contains("mesh_fp=\(fingerprint)"))
        let fragmentParsed = PopopxInviteMeshFingerprint.extract(from: fragmentAttached)
        #expect(fragmentParsed.cleanURI == fragmentLink)
        #expect(fragmentParsed.meshFingerprintHex == fingerprint)

        // Re-attaching (including an uppercase copy) replaces, never duplicates.
        let replaced = PopopxInviteMeshFingerprint.attach(to: attached, meshFingerprintHex: fingerprint.uppercased())
        #expect(replaced.components(separatedBy: "mesh_fp=").count == 2)
        #expect(PopopxInviteMeshFingerprint.extract(from: replaced).meshFingerprintHex == fingerprint)

        // Invalid values are ignored on attach and stripped on extract.
        #expect(PopopxInviteMeshFingerprint.attach(to: legacy, meshFingerprintHex: "not-a-fingerprint") == legacy)
        let malformed = PopopxInviteMeshFingerprint.extract(from: legacy + "&mesh_fp=zzzz")
        #expect(malformed.cleanURI == legacy)
        #expect(malformed.meshFingerprintHex == nil)
    }

    @Test("Sealed invitation shares carry mesh_fp inside the opaque payload and keep legacy shares identical")
    func shareCarriesMeshFingerprintInsideSeal() throws {
        let identity = PopopxMeshIdentity.generate()
        let fingerprint = identity.meshFingerprintHex
        let fullAddress = "https://popopx.chat/invitation#/?v=2&smp=smp%3A%2F%2F8yH7w55jipblnSA3Fk5l2T3BHFXTzZFvbX1CrsiDhBc%40smp7.example.invalid%2FAbCdEfGh0123456789IJKL&x3dh=MDEyMzQ1Njc4OQ%3D%3D"
        let nonce = Data((0..<PopopxOpaqueInviteCodec.nonceBytes).map { UInt8($0) })
        let seal: (String) -> String? = { PopopxOpaqueInviteCodec.link(forURI: $0, nonce: nonce) }

        let legacyShare = PopopxInviteShare.make(fullLink: fullAddress, short: false, seal: seal)
        #expect(legacyShare.original == fullAddress)
        #expect(try PopopxOpaqueInviteCodec.uri(fromLink: legacyShare.display) == fullAddress)

        let annotated = PopopxInviteShare.make(
            fullLink: fullAddress,
            short: false,
            meshFingerprintHex: fingerprint,
            seal: seal
        )
        #expect(annotated.sealed)
        #expect(annotated.original.contains("mesh_fp=\(fingerprint)"))
        let opened = try PopopxOpaqueInviteCodec.uri(fromLink: annotated.display)
        #expect(opened == annotated.original)
        let extracted = PopopxInviteMeshFingerprint.extract(from: opened)
        #expect(extracted.cleanURI == fullAddress)
        #expect(extracted.meshFingerprintHex == fingerprint)
        #expect(!annotated.display.contains("mesh_fp="), "the parameter is sealed, not appended in clear")
    }

    @Test("First connect persists the contact's SMP identity and mesh_fp on one record")
    func firstConnectBindsSMPIdentityAndMeshFingerprint() async throws {
        let sandbox = try MeshTestSandbox(label: "fingerprint")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let peer = PopopxMeshIdentity.generate()
        let fingerprint = peer.meshFingerprintHex
        let hex = peer.meshPublicKeyHex

        // Scan-time state: only the fingerprint is known.
        let scanned = try await store.bindFingerprint(
            contactId: 4242,
            meshFingerprintHex: fingerprint,
            nickname: "Nearby peer"
        )
        #expect(scanned.contactId == 4242)
        #expect(await store.contactId(forMeshFingerprintHex: fingerprint) == 4242)
        #expect(await store.resolveContactId(forMeshPublicKeyHex: hex) == 4242)
        #expect(await store.meshPublicKeyHexes(forContactId: 4242).isEmpty)

        // First connect: the announced key is matched by fingerprint and bound to the same contact.
        let bound = try await store.bind(
            contactId: 4242,
            meshPublicKeyHex: hex,
            nickname: "Nearby peer",
            meshFingerprintHex: fingerprint
        )
        #expect(bound.meshPublicKeyHex == hex)
        #expect(bound.meshFingerprintHex == fingerprint)
        #expect(await store.meshPublicKeyHexes(forContactId: 4242) == [hex])

        // Persisted across a relaunch (fresh actor, same defaults + secret store).
        let reloaded = try sandbox.makeStore()
        #expect(await reloaded.contactId(forMeshFingerprintHex: fingerprint) == 4242)
        #expect(await reloaded.meshPublicKeyHexes(forContactId: 4242) == [hex])
        #expect(await reloaded.mapping(forMeshPublicKeyHex: hex)?.meshFingerprintHex == fingerprint)
    }
}

// MARK: - ② Same-window online → mesh fallback

@Suite("PopopxMeshSeamlessFallback")
struct PopopxMeshSeamlessFallbackTests {

    @Test("Offline contact bound only by mesh_fp switches to mesh and back online in the same router")
    func fingerprintOnlyContactSwitchesOfflineAndRestoresOnline() async throws {
        let sandbox = try MeshTestSandbox(label: "seamless")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let peer = PopopxMeshIdentity.generate()
        let fingerprint = peer.meshFingerprintHex
        let hex = peer.meshPublicKeyHex
        try await store.bindFingerprint(contactId: 515, meshFingerprintHex: fingerprint, nickname: "Nearby")

        let (router, parts) = await makeRouterParts(
            store: store,
            online: false,
            reachable: [hex],
            ackInTime: true
        )
        defer { parts.openLatches() }

        // The radio has heard the peer's full mesh key, whose fingerprint matches the scanned QR.
        await parts.judge.setObserved([hex])

        let offline = await router.send(
            PopopxOutboundMessage(
                messageId: "id-seamless-offline",
                target: .contactId(515),
                text: "same window over Bluetooth"
            )
        )
        #expect(offline.outcome == .meshSent(peerMeshPublicKeyHex: hex))
        #expect(await parts.outbound.sentMessageIds == ["id-seamless-offline"])
        #expect(await parts.core.requests.isEmpty, "offline: the public network is never asked")
        #expect(await router.currentStatus() == .meshOnly(peerMeshPublicKeyHex: hex))
        #expect(await store.meshPublicKeyHexes(forContactId: 515) == [hex])

        // The network returns: the same router chooses SMP again without a confirmation or new window.
        await parts.network.setConnected(true)
        let online = await router.send(
            PopopxOutboundMessage(
                messageId: "id-seamless-online",
                target: .contactId(515),
                text: "back on the relay"
            )
        )
        #expect(online.outcome == .smpAcknowledged(contactId: 515))
        #expect(await parts.core.sentMessageIds == ["id-seamless-online"])
        #expect(await parts.outbound.sentMessageIds == ["id-seamless-offline"])
        #expect(await router.currentStatus() == .smpOnline)
    }
}

// MARK: - ③ Hop TTL, multi-hop relay, anti-flood

@Suite("PopopxMeshMultiHop")
struct PopopxMeshMultiHopTests {

    @Test("Protocol constants are pinned: default 5, ceiling 7, settings clamp to 1...7")
    func hopPolicyConstants() {
        #expect(PopopxMeshHopPolicy.defaultHopTTL == 5)
        #expect(PopopxMeshHopPolicy.maxHopTTL == 7)
        #expect(PopopxMeshHopPolicy.minHopTTL == 1)
        #expect(PopopxMeshHopPolicy.isValid(5))
        #expect(PopopxMeshHopPolicy.isValid(7))
        #expect(!PopopxMeshHopPolicy.isValid(0))
        #expect(!PopopxMeshHopPolicy.isValid(8))
        #expect(PopopxMeshHopPolicy.clamped(0) == 1)
        #expect(PopopxMeshHopPolicy.clamped(99) == 7)
    }

    @Test("A 5-hop and a 7-hop chain decrement TTL, keep the opaque bytes intact, and deliver once")
    func relayChains() async throws {
        for hopTTL in [5, 7] {
            let relayCount = hopTTL - 1
            var nodes: [BridgeTestNode] = []
            do {
                let deliverer = BridgeDelivererFake()
                let destinationService = PopopxMeshBridgeService(
                    enabledProvider: { true },
                    onlineProvider: { true },
                    deliverer: deliverer
                )
                let sender = try await makeBridgeNode(
                    name: "s-\(hopTTL)", defaultHopTTL: hopTTL, bridgeService: disabledBridgeService()
                )
                nodes.append(sender)
                var relays: [BridgeTestNode] = []
                for index in 1...relayCount {
                    let relay = try await makeBridgeNode(
                        name: "r-\(hopTTL)-\(index)", defaultHopTTL: hopTTL, bridgeService: disabledBridgeService()
                    )
                    relays.append(relay)
                    nodes.append(relay)
                }
                let destination = try await makeBridgeNode(
                    name: "d-\(hopTTL)", defaultHopTTL: hopTTL, bridgeService: destinationService
                )
                nodes.append(destination)

                let ciphertext = Data("opaque-\(hopTTL)-hop-ciphertext".utf8)
                let envelope = bridgeTestEnvelope(id: "bridge-\(hopTTL)", hopTTL: hopTTL, ciphertext: ciphertext)
                let packetID = try await sender.engine.sendBridge(envelope: envelope)
                #expect(!packetID.isEmpty)
                let original = try #require(sender.transport.packets(of: .meshBridge).first)
                #expect(original.ttl == UInt8(hopTTL))
                #expect(original.isBroadcast)
                let originalPayload = original.payload
                let originalSender = original.senderID
                let originalPacketID = original.packetID

                var frame = try #require(firstBridgeFrame(sender.transport))
                for (index, relay) in relays.enumerated() {
                    let before = relay.transport.packets(of: .meshBridge).count
                    relay.engine.bleTransport(relay.transport, didReceive: frame, from: UUID())
                    let forwarded = await bridgeWait {
                        relay.transport.packets(of: .meshBridge).count > before
                    }
                    #expect(forwarded, "relay \(index + 1) should forward a packet with TTL > 1")
                    let packet = try #require(relay.transport.packets(of: .meshBridge).last)
                    #expect(packet.ttl == UInt8(hopTTL - (index + 1)))
                    #expect(packet.payload == originalPayload, "relay is zero-knowledge: bytes unchanged")
                    #expect(packet.senderID == originalSender)
                    #expect(packet.packetID == originalPacketID)
                    frame = try #require(firstBridgeFrame(relay.transport))
                }

                // The final hop arrives at TTL 1: consumable, never re-flooded.
                let destinationBefore = destination.transport.packets(of: .meshBridge).count
                destination.engine.bleTransport(destination.transport, didReceive: frame, from: UUID())
                let ack = await destination.collector.waitForAck(messageId: "bridge-\(hopTTL)", accepted: true)
                let accepted = try #require(ack)
                #expect(accepted.messageId == "bridge-\(hopTTL)")
                #expect(accepted.relayReference == "smp-ref-1")
                #expect(await deliverer.count == 1)
                #expect(await deliverer.firstCiphertext == ciphertext)
                let forwardedByDestination = await bridgeWait(timeout: 0.2) {
                    destination.transport.packets(of: .meshBridge).count > destinationBefore
                }
                #expect(!forwardedByDestination, "hop_ttl has reached the floor and must not be re-broadcast")

                // The bridge node also answers the BLE source with a lightweight BRIDGED_ACK packet.
                let emittedAck = await bridgeWait {
                    !destination.transport.packets(of: .bridgedAck).isEmpty
                }
                #expect(emittedAck)
                let ackPacket = try #require(destination.transport.packets(of: .bridgedAck).first)
                let control = try #require(PopopxMeshControlFrame(String(decoding: ackPacket.payload, as: UTF8.self)))
                guard case let .bridgedAck(messageId) = control else {
                    Issue.record("expected BRIDGED_ACK control frame")
                    continue
                }
                #expect(messageId == "bridge-\(hopTTL)")

                // The BLE source receives that ack and marks its outgoing bubble as bridged.
                sender.engine.bleTransport(
                    sender.transport,
                    didReceive: try #require(ackPacket.encoded(padded: false)),
                    from: UUID()
                )
                let senderAck = await sender.collector.waitForAck(
                    messageId: "bridge-\(hopTTL)",
                    accepted: true
                )
                #expect(senderAck != nil)
            } catch {
                for node in nodes {
                    await node.engine.stop()
                    node.cleanUp()
                }
                throw error
            }
            for node in nodes {
                await node.engine.stop()
                node.cleanUp()
            }
        }
    }

    @Test("Over-ceiling and zero-TTL packets are dropped and counted; duplicate packet_id is not re-flooded")
    func antiFloodAndDuplicateWindow() async throws {
        var nodes: [BridgeTestNode] = []
        do {
            let guardNode = try await makeBridgeNode(name: "guard", bridgeService: disabledBridgeService())
            nodes.append(guardNode)
            let senderID = Data(repeating: 0x11, count: 8)
            let validPayload = Data("opaque".utf8)

            let overflow = PopopxMeshPacket(
                type: PopopxMeshMessageType.meshBridge.rawValue,
                ttl: 8,
                timestamp: 100,
                senderID: senderID,
                recipientID: nil,
                payload: validPayload
            )
            guardNode.engine.bleTransport(
                guardNode.transport,
                didReceive: try #require(overflow.encoded(padded: false)),
                from: UUID()
            )
            #expect(await bridgeWait { await guardNode.risk.current().hopTTLOverflowPackets == 1 })
            #expect(guardNode.transport.packets(of: .meshBridge).isEmpty)

            let zero = PopopxMeshPacket(
                type: PopopxMeshMessageType.meshBridge.rawValue,
                ttl: 0,
                timestamp: 101,
                senderID: senderID,
                recipientID: nil,
                payload: validPayload
            )
            guardNode.engine.bleTransport(
                guardNode.transport,
                didReceive: try #require(zero.encoded(padded: false)),
                from: UUID()
            )
            #expect(await bridgeWait { await guardNode.risk.current().zeroTTLPackets == 1 })
            #expect(guardNode.transport.packets(of: .meshBridge).isEmpty)

            // Duplicate packet_id: the same broadcast frame arriving a second time is dropped.
            let relay = try await makeBridgeNode(name: "dedup-relay", bridgeService: disabledBridgeService())
            nodes.append(relay)
            let sender = try await makeBridgeNode(
                name: "dedup-sender",
                defaultHopTTL: 5,
                bridgeService: disabledBridgeService()
            )
            nodes.append(sender)
            let envelope = bridgeTestEnvelope(id: "dedup-1", hopTTL: 5)
            _ = try await sender.engine.sendBridge(envelope: envelope)
            let frame = try #require(firstBridgeFrame(sender.transport))
            relay.engine.bleTransport(relay.transport, didReceive: frame, from: UUID())
            let firstForward = await bridgeWait {
                relay.transport.packets(of: .meshBridge).count == 1
            }
            #expect(firstForward)
            relay.engine.bleTransport(relay.transport, didReceive: frame, from: UUID())
            #expect(await bridgeWait { await relay.risk.current().duplicatePackets == 1 })
            let secondForward = await bridgeWait(timeout: 0.2) {
                relay.transport.packets(of: .meshBridge).count > 1
            }
            #expect(!secondForward)
            #expect(relay.transport.packets(of: .meshBridge).count == 1)
        } catch {
            for node in nodes {
                await node.engine.stop()
                node.cleanUp()
            }
            throw error
        }
        for node in nodes {
            await node.engine.stop()
            node.cleanUp()
        }
    }
}

// MARK: - ④ Mesh-to-Internet bridge

@Suite("PopopxMeshBridgePolicy")
struct PopopxMeshBridgePolicyTests {

    @Test("Accepted envelope delivers opaque ciphertext once and returns a cached bridged_ack")
    func acceptedDeliveryAndIdempotentAck() async throws {
        let deliverer = BridgeDelivererFake()
        let service = PopopxMeshBridgeService(
            enabledProvider: { true },
            onlineProvider: { true },
            deliverer: deliverer
        )
        let envelope = bridgeTestEnvelope(id: "msg-1", ciphertext: Data("ciphertext-1".utf8))

        let first = await service.handle(envelope: envelope, sourceMeshPublicKeyHex: "aa")
        let ack = try #require(try? first.get())
        #expect(ack.accepted)
        #expect(ack.messageId == "msg-1")
        #expect(ack.packetId == "pkt-msg-1")
        #expect(ack.relayReference == "smp-ref-1")
        #expect(await deliverer.count == 1)
        #expect(await deliverer.firstCiphertext == Data("ciphertext-1".utf8))

        // Same packet id again (duplicate bridge encounter): same ack, no second delivery.
        let second = await service.handle(envelope: envelope, sourceMeshPublicKeyHex: "aa")
        let repeated = try #require(try? second.get())
        #expect(repeated == ack)
        #expect(await deliverer.count == 1)
    }

    @Test("localMeshOnly is refused before the deliverer is ever consulted")
    func localMeshOnlyIsBlocked() async throws {
        let deliverer = BridgeDelivererFake()
        let service = PopopxMeshBridgeService(
            enabledProvider: { true },
            onlineProvider: { true },
            deliverer: deliverer
        )
        let envelope = bridgeTestEnvelope(id: "msg-local", localMeshOnly: true)
        let result = await service.handle(envelope: envelope, sourceMeshPublicKeyHex: "aa")
        #expect(result == .failure(.localMeshOnly))
        #expect(await deliverer.count == 0)
    }

    @Test("Files, media, oversized ciphertext and invalid headers are refused; only small text/control pass")
    func payloadAndSizeLimits() async throws {
        let deliverer = BridgeDelivererFake()
        let service = PopopxMeshBridgeService(
            enabledProvider: { true },
            onlineProvider: { true },
            deliverer: deliverer
        )

        for kind in [PopopxMeshBridgePayloadKind.file, .media, .binary] {
            let envelope = bridgeTestEnvelope(id: "msg-\(kind.rawValue)", payloadKind: kind)
            let result = await service.handle(envelope: envelope, sourceMeshPublicKeyHex: "aa")
            #expect(result == .failure(.unsupportedPayload))
        }

        let oversized = bridgeTestEnvelope(
            id: "msg-big",
            ciphertext: Data(repeating: 0x7A, count: PopopxMeshBridgeLimits.maxCiphertextBytes + 1)
        )
        let bigResult = await service.handle(envelope: oversized, sourceMeshPublicKeyHex: "aa")
        #expect(bigResult == .failure(.oversizedCiphertext(limit: PopopxMeshBridgeLimits.maxCiphertextBytes)))

        let badHeader = PopopxMeshBridgeEnvelope(
            messageId: "msg-header",
            packetId: "pkt-header",
            smpHeader: PopopxMeshSMPDeliveryHeader(
                relayAddress: "https://not-smp.example.invalid/queue",
                recipientKey: "key",
                queueID: nil
            ),
            ciphertext: Data("c".utf8)
        )
        let headerResult = await service.handle(envelope: badHeader, sourceMeshPublicKeyHex: "aa")
        #expect(headerResult == .failure(.invalidDeliveryHeader))
        #expect(await deliverer.count == 0)

        // Control signalling is a permitted small payload.
        let control = bridgeTestEnvelope(id: "msg-control", payloadKind: .control)
        let controlResult = await service.handle(envelope: control, sourceMeshPublicKeyHex: "aa")
        #expect((try? controlResult.get())?.accepted == true)
    }

    @Test("Disabled, offline and invalid hop_ttl states are refused; rate limiting caps one source per window")
    func guardStatesAndRateLimit() async throws {
        let deliverer = BridgeDelivererFake()
        let disabled = PopopxMeshBridgeService(
            enabledProvider: { false },
            onlineProvider: { true },
            deliverer: deliverer
        )
        #expect(await disabled.handle(envelope: bridgeTestEnvelope(id: "off-1"), sourceMeshPublicKeyHex: "aa")
            == .failure(.disabled))

        let offline = PopopxMeshBridgeService(
            enabledProvider: { true },
            onlineProvider: { false },
            deliverer: deliverer
        )
        #expect(await offline.handle(envelope: bridgeTestEnvelope(id: "off-2"), sourceMeshPublicKeyHex: "aa")
            == .failure(.offline))

        let service = PopopxMeshBridgeService(
            enabledProvider: { true },
            onlineProvider: { true },
            deliverer: deliverer
        )
        let overCeiling = bridgeTestEnvelope(id: "over-7", hopTTL: 8)
        #expect(await service.handle(envelope: overCeiling, sourceMeshPublicKeyHex: "aa")
            == .failure(.invalidEnvelope))

        let now = Date(timeIntervalSince1970: 1_800_000_000)
        for index in 0..<PopopxMeshBridgeLimits.maxDeliveriesPerWindow {
            let result = await service.handle(
                envelope: bridgeTestEnvelope(id: "rate-\(index)"),
                sourceMeshPublicKeyHex: "bb",
                now: now
            )
            #expect((try? result.get())?.accepted == true)
        }
        let limited = await service.handle(
            envelope: bridgeTestEnvelope(id: "rate-over"),
            sourceMeshPublicKeyHex: "bb",
            now: now.addingTimeInterval(1)
        )
        #expect(limited == .failure(.rateLimited))
        // A different source has its own bucket.
        let otherSource = await service.handle(
            envelope: bridgeTestEnvelope(id: "rate-other"),
            sourceMeshPublicKeyHex: "cc",
            now: now.addingTimeInterval(1)
        )
        #expect((try? otherSource.get())?.accepted == true)
    }

    @Test("Engine bridge blocks localMeshOnly and delivers/acks an online plain envelope")
    func engineBridgeLocalOnlyAndAccepted() async throws {
        var nodes: [BridgeTestNode] = []
        do {
            let deliverer = BridgeDelivererFake()
            let service = PopopxMeshBridgeService(
                enabledProvider: { true },
                onlineProvider: { true },
                deliverer: deliverer
            )
            let bridgeNode = try await makeBridgeNode(name: "edge", bridgeService: service)
            nodes.append(bridgeNode)
            let sender = try await makeBridgeNode(name: "source", bridgeService: disabledBridgeService())
            nodes.append(sender)

            let blocked = bridgeTestEnvelope(id: "engine-local", localMeshOnly: true)
            _ = try await sender.engine.sendBridge(envelope: blocked)
            let blockedPacket = try #require(sender.transport.packets(of: .meshBridge).last)
            let blockedFrame = try #require(blockedPacket.encoded(padded: false))
            bridgeNode.engine.bleTransport(bridgeNode.transport, didReceive: blockedFrame, from: UUID())
            let refusal = await bridgeNode.collector.waitForAck(messageId: "engine-local", accepted: false)
            #expect(refusal?.reason == "local_mesh_only")
            #expect(await deliverer.count == 0)

            let allowed = bridgeTestEnvelope(id: "engine-ok", ciphertext: Data("opaque-ok".utf8))
            _ = try await sender.engine.sendBridge(envelope: allowed)
            let allowedPacket = try #require(sender.transport.packets(of: .meshBridge).last)
            let allowedFrame = try #require(allowedPacket.encoded(padded: false))
            bridgeNode.engine.bleTransport(bridgeNode.transport, didReceive: allowedFrame, from: UUID())
            let acceptance = await bridgeNode.collector.waitForAck(messageId: "engine-ok", accepted: true)
            #expect(acceptance?.accepted == true)
            #expect(await deliverer.count == 1)
            #expect(await deliverer.firstCiphertext == Data("opaque-ok".utf8))
        } catch {
            for node in nodes {
                await node.engine.stop()
                node.cleanUp()
            }
            throw error
        }
        for node in nodes {
            await node.engine.stop()
            node.cleanUp()
        }
    }
}

// MARK: - ⑤ Cross-channel persistent dedup

@Suite("PopopxMeshCrossChannelDedup")
struct PopopxMeshCrossChannelDedupTests {

    @Test("BLE first and SMP first both collapse to one row; the ledger survives reload")
    func crossChannelIdempotentDedup() async throws {
        let sandbox = try MeshTestSandbox(label: "cross-dedup")
        defer { sandbox.reset() }
        let directory = try bridgeTemporaryDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }

        let ledgerURL = directory.appendingPathComponent("received_message_ids.json")
        let shared = PopopxSharedMessageDeduplicator(fileURL: ledgerURL, persists: true)
        let store = try sandbox.makeStore()
        let (bleRouter, bleParts) = await makeRouterParts(
            store: store,
            sharedDeduplicator: shared,
            queueURL: directory.appendingPathComponent("ble-queue.json"),
            recordsURL: directory.appendingPathComponent("ble-records.json")
        )
        let (smpRouter, smpParts) = await makeRouterParts(
            store: store,
            sharedDeduplicator: shared,
            queueURL: directory.appendingPathComponent("smp-queue.json"),
            recordsURL: directory.appendingPathComponent("smp-records.json")
        )
        defer { bleParts.openLatches(); smpParts.openLatches() }

        // Bluetooth copy arrives first, then the bridged/SMP copy.
        #expect(await bleRouter.shouldDeliver(messageId: "cross-msg-1"))
        #expect(await smpRouter.shouldDeliver(messageId: "cross-msg-1") == false)

        // SMP copy arrives first, then the Bluetooth copy.
        #expect(await smpRouter.shouldDeliver(messageId: "cross-msg-2"))
        #expect(await bleRouter.shouldDeliver(messageId: "cross-msg-2") == false)

        // An offline BLE record is inert when SMP already claimed the id.
        #expect(await smpRouter.shouldDeliver(messageId: "cross-msg-3"))
        let duplicateRecord = PopopxMeshOfflineRecord(
            messageId: "cross-msg-3",
            target: .contactId(9),
            peerMeshPublicKeyHex: meshTestHex("ee05"),
            text: "duplicate over Bluetooth"
        )
        #expect(await bleRouter.recordIncoming(duplicateRecord) == false)
        #expect(await bleRouter.offlineRecords(for: .contactId(9)).isEmpty)

        // A BLE record first makes the later SMP copy inert too.
        let firstRecord = PopopxMeshOfflineRecord(
            messageId: "cross-msg-4",
            target: .contactId(9),
            peerMeshPublicKeyHex: meshTestHex("ee05"),
            text: "first over Bluetooth"
        )
        #expect(await bleRouter.recordIncoming(firstRecord))
        #expect(await smpRouter.shouldDeliver(messageId: "cross-msg-4") == false)

        // Fresh actor over the same file sees the persisted ids (both orders).
        let reloaded = PopopxSharedMessageDeduplicator(fileURL: ledgerURL, persists: true)
        #expect(await reloaded.claim(id: "cross-msg-1") == false)
        #expect(await reloaded.claim(id: "cross-msg-2") == false)
        #expect(await reloaded.claim(id: "cross-msg-3") == false)
        #expect(await reloaded.claim(id: "cross-msg-4") == false)
    }
}

// MARK: - ⑥ Production bridge glue: crypto, carrier, router attachment, end-to-end chain

@Suite("PopopxMeshBridgeCryptoAndCarrier")
struct PopopxMeshBridgeCryptoAndCarrierTests {

    @Test("Header builder extracts the SMP relay and queue from a percent-encoded contact link")
    func headerBuilderParsesContactLink() throws {
        let link = "popopx:/contact#/?v=2&smp=smp%3A%2F%2FtargetKey%40relay.example.invalid%2Fqueue-target%23%2F%3Fv%3D1"
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: link))
        #expect(header.relayAddress == "smp://targetKey@relay.example.invalid/queue-target#/?v=1")
        #expect(header.recipientKey == link)
        #expect(header.queueID == "queue-target")
        #expect(header.isValid)

        let decodedRelay = try #require(PopopxMeshBridgeHeaderBuilder.smpRelayAddress(fromContactLink: link))
        #expect(decodedRelay == header.relayAddress)
        #expect(PopopxMeshBridgeHeaderBuilder.queueID(fromRelayAddress: decodedRelay) == "queue-target")

        #expect(PopopxMeshBridgeHeaderBuilder.header(forContactLink: "https://not-smp.example.invalid/queue") == nil)
        #expect(PopopxMeshBridgeHeaderBuilder.header(forContactLink: "smp=not-smp") == nil)
        #expect(PopopxMeshBridgeHeaderBuilder.queueID(fromRelayAddress: "https://relay.invalid/q") == nil)
    }

    @Test("Header builder accepts shortened profile contact links and rejects non-profile URLs")
    func headerBuilderParsesShortLink() throws {
        let key = String(repeating: "A", count: 43)
        let httpsLink = "https://relay.example.invalid/a#\(key)"
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: httpsLink))
        #expect(header.relayAddress == "smp://relay.example.invalid")
        #expect(header.recipientKey == httpsLink)
        #expect(header.queueID == nil)
        #expect(header.isValid)
        #expect(PopopxMeshBridgeHeaderBuilder.smpRelayAddress(fromContactLink: httpsLink) == nil)
        #expect(PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(fromContactLink: httpsLink) == "smp://relay.example.invalid")

        let withQuery = "https://relay.example.invalid/c#\(key)?p=5223"
        let queryHeader = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: withQuery))
        #expect(queryHeader.relayAddress == "smp://relay.example.invalid")
        #expect(queryHeader.queueID == nil)

        let popopxLink = "popopx:/a#\(key)?h=relay.example.invalid%2Cbackup.example.invalid"
        let popopxHeader = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: popopxLink))
        #expect(popopxHeader.relayAddress == "smp://relay.example.invalid")
        #expect(popopxHeader.recipientKey == popopxLink)
        #expect(popopxHeader.queueID == nil)
        #expect(popopxHeader.isValid)

        #expect(PopopxMeshBridgeHeaderBuilder.header(forContactLink: "https://relay.example.invalid/contact#\(key)") == nil)
        #expect(PopopxMeshBridgeHeaderBuilder.header(forContactLink: "https://relay.example.invalid/a#short") == nil)
        #expect(PopopxMeshBridgeHeaderBuilder.header(forContactLink: "https://relay.example.invalid/a#\(key.dropLast())") == nil)
        #expect(PopopxMeshBridgeHeaderBuilder.header(forContactLink: "https://relay.example.invalid/a#\(key.dropLast())=") == nil)
        #expect(PopopxMeshBridgeHeaderBuilder.header(forContactLink: "https://user@relay.example.invalid/a#\(key)") == nil)
        #expect(PopopxMeshBridgeHeaderBuilder.header(forContactLink: "popopx:/a#\(key)") == nil)
    }

    @Test("Header builder accepts Core invitation short links /i#<linkId>/<key>")
    func headerBuilderParsesInvitationShortLink() throws {
        let key = String(repeating: "B", count: 43)
        let linkId = "Wu_NH3_F5YphQrIMSCSfWhvqz7tjpZsu"
        let httpsLink = "https://relay.example.invalid/i#\(linkId)/\(key)"
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: httpsLink))
        #expect(header.relayAddress == "smp://relay.example.invalid")
        #expect(header.recipientKey == httpsLink)
        #expect(header.queueID == nil)
        #expect(header.isValid)
        #expect(PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(fromContactLink: httpsLink) == "smp://relay.example.invalid")
        #expect(PopopxMeshBridgeHeaderBuilder.normalizedShortLinkKey(httpsLink) == "smp://relay.example.invalid#\(linkId)/\(key)")
        #expect(PopopxBlindRelayLinkDeriver.connectableLink(for: header) == httpsLink)

        let popopxLink = "popopx:/i#\(linkId)/\(key)?h=relay.example.invalid%2Cbackup.example.invalid"
        let popopxHeader = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: popopxLink))
        #expect(popopxHeader.relayAddress == "smp://relay.example.invalid")
        #expect(popopxHeader.recipientKey == popopxLink)
        #expect(popopxHeader.queueID == nil)
        #expect(PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(fromContactLink: popopxLink) == "smp://relay.example.invalid")
        #expect(PopopxBlindRelayReturnHeader.header(forMintedLink: popopxLink)?.queueID == popopxLink)
        #expect(PopopxBlindRelayReturnHeader.header(forMintedLink: httpsLink)?.recipientKey == httpsLink)

        #expect(PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(fromContactLink: "https://relay.example.invalid/i#\(key)") == nil)
        #expect(PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(fromContactLink: "https://relay.example.invalid/i#/\(key)") == nil)
        #expect(PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(fromContactLink: "https://relay.example.invalid/i#\(linkId)/") == nil)
        #expect(PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(fromContactLink: "https://relay.example.invalid/i#\(linkId)/\(key)/extra") == nil)
        #expect(PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(fromContactLink: "https://relay.example.invalid/i#\(linkId)/\(key.dropLast())") == nil)
        #expect(PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(fromContactLink: "https://relay.example.invalid/i#\(linkId)=/\(key)") == nil)
        #expect(PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(fromContactLink: "https://relay.example.invalid/i#\(linkId)/\(key)==") == nil)
        #expect(PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(fromContactLink: "popopx:/i#\(linkId)/\(key)") == nil)
    }

    @Test("Seal/open round-trips only for the bound message id and recipient; tamper and oversize fail")
    func cryptoRoundTripAndRejections() throws {
        let sender = PopopxMeshIdentity.generate()
        let recipient = PopopxMeshIdentity.generate()
        let stranger = PopopxMeshIdentity.generate()
        let messageId = "msg-crypto-1"
        let text = "bridge e2e payload"

        let ciphertext = try #require(PopopxMeshBridgeCrypto.seal(
            messageId: messageId,
            text: text,
            sender: sender,
            recipientMeshPublicKeyHex: recipient.meshPublicKeyHex
        ))
        #expect(ciphertext.count == text.utf8.count + PopopxMeshBridgeCrypto.overheadBytes)
        #expect(PopopxMeshBridgeCrypto.open(ciphertext: ciphertext, messageId: messageId, recipient: recipient) == text)
        #expect(PopopxMeshBridgeCrypto.open(ciphertext: ciphertext, messageId: messageId, recipient: stranger) == nil)
        #expect(PopopxMeshBridgeCrypto.open(ciphertext: ciphertext, messageId: messageId, recipient: sender) == nil)
        #expect(PopopxMeshBridgeCrypto.open(ciphertext: ciphertext, messageId: "msg-other", recipient: recipient) == nil)

        var tampered = ciphertext
        let last = tampered.index(before: tampered.endIndex)
        tampered[last] ^= 0x01
        #expect(PopopxMeshBridgeCrypto.open(ciphertext: tampered, messageId: messageId, recipient: recipient) == nil)

        let oversized = String(repeating: "a", count: PopopxMeshBridgeLimits.maxCiphertextBytes)
        #expect(PopopxMeshBridgeCrypto.seal(
            messageId: messageId,
            text: oversized,
            sender: sender,
            recipientMeshPublicKeyHex: recipient.meshPublicKeyHex
        ) == nil)
        #expect(PopopxMeshBridgeCrypto.seal(
            messageId: "   ",
            text: text,
            sender: sender,
            recipientMeshPublicKeyHex: recipient.meshPublicKeyHex
        ) == nil)
    }

    @Test("The textual PPXBRG1 carrier round-trips and rejects malformed or oversized input")
    func carrierRoundTripAndValidation() throws {
        let ciphertext = Data("opaque-ciphertext".utf8)
        let carrier = try #require(PopopxMeshBridgeCarrier(
            messageId: "msg-carrier-1",
            packetId: "pkt-carrier-1",
            ciphertext: ciphertext
        ))
        let encoded = try #require(carrier.encodedText())
        #expect(encoded.hasPrefix(PopopxMeshBridgeCarrier.wirePrefix))
        #expect(!encoded.contains("="), "base64url padding is stripped")
        let decoded = try #require(PopopxMeshBridgeCarrier.decode(encoded))
        #expect(decoded == carrier)
        #expect(decoded.messageId == "msg-carrier-1")
        #expect(decoded.packetId == "pkt-carrier-1")
        #expect(decoded.v == PopopxMeshBridgeCarrier.schemaVersion)

        #expect(PopopxMeshBridgeCarrier.decode("PPXBRG1:not base64!!") == nil)
        #expect(PopopxMeshBridgeCarrier.decode("OTHER:\(encoded)") == nil)
        #expect(PopopxMeshBridgeCarrier(messageId: " ", ciphertext: ciphertext) == nil)
        #expect(PopopxMeshBridgeCarrier(messageId: "msg", ciphertext: Data()) == nil)
        #expect(PopopxMeshBridgeCarrier(
            messageId: "msg",
            ciphertext: Data(repeating: 0x7A, count: PopopxMeshBridgeLimits.maxCiphertextBytes + 1)
        ) == nil)
    }
}

private actor ProductionBridgeQueueSimulator: PopopxSMPBridgeDelivering {
    private(set) var envelopes: [PopopxMeshBridgeEnvelope] = []
    private(set) var carriers: [String] = []

    func deliverBridgeEnvelope(
        _ envelope: PopopxMeshBridgeEnvelope
    ) async -> Result<PopopxSMPBridgeReceipt, PopopxMeshBridgeError> {
        guard let carrier = PopopxMeshBridgeCarrier(envelope: envelope),
              let text = carrier.encodedText()
        else { return .failure(.invalidEnvelope) }
        envelopes.append(envelope)
        carriers.append(text)
        return .success(PopopxSMPBridgeReceipt(
            relayReference: "sim-smp-\(envelopes.count)",
            acceptedAt: Date(timeIntervalSince1970: 1_800_000_000)
        ))
    }

    var count: Int { envelopes.count }
    var firstEnvelope: PopopxMeshBridgeEnvelope? { envelopes.first }
    var firstCarrier: String? { carriers.first }
}

@Suite("PopopxMeshBridgeRouterIntegration")
struct PopopxMeshBridgeRouterIntegrationTests {

    @Test("sendOverMesh fills smpBridge with the validated header and opaque ciphertext")
    func sendOverMeshPopulatesBridgeAttachment() async throws {
        let sandbox = try MeshTestSandbox(label: "bridge-router")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let senderIdentity = PopopxMeshIdentity.generate()
        let targetIdentity = PopopxMeshIdentity.generate()
        let hex = targetIdentity.meshPublicKeyHex
        try await bindAsContact(store, hex: hex, tempConnId: 3_101, contactId: 777)
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [hex])
        defer { parts.openLatches() }

        let link = "popopx:/contact#/?v=2&smp=smp%3A%2F%2FtargetKey%40relay.example.invalid%2Fqueue-target"
        let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: link))
        await parts.core.setBridgeHeader(header, contactId: 777)
        await parts.outbound.setBridgeSealer(senderIdentity)

        let messageId = "id-bridge-attach"
        let text = "hello through the nearest online relay"
        let routed = await router.send(
            PopopxOutboundMessage(messageId: messageId, target: .contactId(777), text: text)
        )
        #expect(routed.outcome == .meshSent(peerMeshPublicKeyHex: hex))

        let captured = await parts.outbound.lastEnvelope
        let envelope = try #require(captured)
        #expect(envelope.id == messageId)
        #expect(envelope.hopTTL == PopopxMeshHopPolicy.defaultHopTTL)
        #expect(envelope.localMeshOnly == false)
        let attachment = try #require(envelope.smpBridge)
        #expect(attachment.smpHeader == header)
        #expect(attachment.payloadKind == .text)
        #expect(!attachment.ciphertext.isEmpty)
        #expect(attachment.ciphertext.count <= PopopxMeshBridgeLimits.maxCiphertextBytes)
        #expect(PopopxMeshBridgeCrypto.open(
            ciphertext: attachment.ciphertext,
            messageId: messageId,
            recipient: targetIdentity
        ) == text)
        #expect(PopopxMeshBridgeCrypto.open(
            ciphertext: attachment.ciphertext,
            messageId: messageId,
            recipient: senderIdentity
        ) == nil)
        #expect(await parts.outbound.bridgeCiphertextCallCount() == 1)
    }

    @Test("hop_ttl above 7, localMeshOnly and missing/invalid headers all omit smpBridge")
    func gatesRefuseBridgeAttachment() async throws {
        let sandbox = try MeshTestSandbox(label: "bridge-gates")
        defer { sandbox.reset() }
        let store = try sandbox.makeStore()
        let targetTTL = PopopxMeshIdentity.generate()
        let targetLocal = PopopxMeshIdentity.generate()
        let targetStrict = PopopxMeshIdentity.generate()
        let targetNoHeader = PopopxMeshIdentity.generate()
        try await bindAsContact(store, hex: targetTTL.meshPublicKeyHex, tempConnId: 3_111, contactId: 778)
        try await bindAsContact(store, hex: targetLocal.meshPublicKeyHex, tempConnId: 3_112, contactId: 779)
        try await bindAsContact(store, hex: targetStrict.meshPublicKeyHex, tempConnId: 3_113, contactId: 780)
        try await bindAsContact(store, hex: targetNoHeader.meshPublicKeyHex, tempConnId: 3_114, contactId: 781)
        let reachable: Set<String> = [
            targetTTL.meshPublicKeyHex,
            targetLocal.meshPublicKeyHex,
            targetStrict.meshPublicKeyHex,
            targetNoHeader.meshPublicKeyHex
        ]
        let (router, parts) = await makeRouterParts(store: store, online: false, reachable: reachable)
        defer { parts.openLatches() }

        let link = "popopx:/contact#/?v=2&smp=smp%3A%2F%2FtargetKey%40relay.example.invalid%2Fqueue-target"
        let validHeader = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: link))
        await parts.core.setBridgeHeader(validHeader, contactId: 778)
        await parts.core.setBridgeHeader(validHeader, contactId: 779)
        await parts.core.setBridgeHeader(
            PopopxMeshSMPDeliveryHeader(
                relayAddress: "https://not-smp.example.invalid/queue",
                recipientKey: link,
                queueID: "queue-target"
            ),
            contactId: 780
        )
        await parts.outbound.setBridgeSealer(PopopxMeshIdentity.generate())

        // 1. hop_ttl 8 is refused; envelope falls back to the default 5 and carries no bridge.
        await parts.outbound.setBridgeHopTTL(8)
        let ttlRouted = await router.send(
            PopopxOutboundMessage(messageId: "id-bridge-ttl8", target: .contactId(778), text: "ttl eight")
        )
        #expect(ttlRouted.outcome == .meshSent(peerMeshPublicKeyHex: targetTTL.meshPublicKeyHex))
        let ttlEnvelope = try #require(await parts.outbound.lastEnvelope)
        #expect(ttlEnvelope.hopTTL == PopopxMeshHopPolicy.defaultHopTTL)
        #expect(ttlEnvelope.smpBridge == nil)
        #expect(await parts.outbound.bridgeCiphertextCallCount() == 0)

        // 2. localMeshOnly blocks the attachment even when hop_ttl is valid.
        await parts.outbound.setBridgeHopTTL(5)
        await parts.core.setLocalMeshOnly(true, contactId: 779)
        let localRouted = await router.send(
            PopopxOutboundMessage(messageId: "id-bridge-local", target: .contactId(779), text: "local only")
        )
        #expect(localRouted.outcome == .meshSent(peerMeshPublicKeyHex: targetLocal.meshPublicKeyHex))
        let localEnvelope = try #require(await parts.outbound.lastEnvelope)
        #expect(localEnvelope.localMeshOnly == true)
        #expect(localEnvelope.smpBridge == nil)
        #expect(await parts.outbound.bridgeCiphertextCallCount() == 0)

        // 3. An invalid SMP header blocks the attachment.
        let invalidRouted = await router.send(
            PopopxOutboundMessage(messageId: "id-bridge-bad-header", target: .contactId(780), text: "bad header")
        )
        #expect(invalidRouted.outcome == .meshSent(peerMeshPublicKeyHex: targetStrict.meshPublicKeyHex))
        let invalidEnvelope = try #require(await parts.outbound.lastEnvelope)
        #expect(invalidEnvelope.smpBridge == nil)

        // 4. No SMP header at all blocks the attachment.
        let noneRouted = await router.send(
            PopopxOutboundMessage(messageId: "id-bridge-no-header", target: .contactId(781), text: "no header")
        )
        #expect(noneRouted.outcome == .meshSent(peerMeshPublicKeyHex: targetNoHeader.meshPublicKeyHex))
        let noneEnvelope = try #require(await parts.outbound.lastEnvelope)
        #expect(noneEnvelope.smpBridge == nil)
        #expect(await parts.outbound.bridgeCiphertextCallCount() == 0)

        // 5. Turning the global anonymous bridge switch off blocks the attachment too.
        await parts.core.setAnonymousBridgeAllowed(false)
        let anonOffRouted = await router.send(
            PopopxOutboundMessage(messageId: "id-bridge-anon-off", target: .contactId(778), text: "anonymous off")
        )
        #expect(anonOffRouted.outcome == .meshSent(peerMeshPublicKeyHex: targetTTL.meshPublicKeyHex))
        let anonOffEnvelope = try #require(await parts.outbound.lastEnvelope)
        #expect(anonOffEnvelope.localMeshOnly == false)
        #expect(anonOffEnvelope.smpBridge == nil)
        #expect(await parts.outbound.bridgeCiphertextCallCount() == 0)
        await parts.core.setAnonymousBridgeAllowed(true)

        // A valid hop_ttl still works after the refused one.
        await parts.outbound.setBridgeHopTTL(7)
        let validRouted = await router.send(
            PopopxOutboundMessage(messageId: "id-bridge-ttl7", target: .contactId(778), text: "ttl seven")
        )
        #expect(validRouted.outcome == .meshSent(peerMeshPublicKeyHex: targetTTL.meshPublicKeyHex))
        let validEnvelope = try #require(await parts.outbound.lastEnvelope)
        #expect(validEnvelope.hopTTL == 7)
        #expect(validEnvelope.smpBridge != nil)
    }

    @Test("sendOverMesh -> bridge node deliverer -> bridged_ack -> target decrypts -> cross-channel dedup")
    func endToEndBridgeChain() async throws {
        let sandbox = try MeshTestSandbox(label: "bridge-chain")
        defer { sandbox.reset() }
        let directory = try bridgeTemporaryDirectory()
        let ledgerURL = directory.appendingPathComponent("received_message_ids.json")
        let shared = PopopxSharedMessageDeduplicator(fileURL: ledgerURL, persists: true)
        let store = try sandbox.makeStore()
        let targetIdentity = PopopxMeshIdentity.generate()
        let targetHex = targetIdentity.meshPublicKeyHex
        try await bindAsContact(store, hex: targetHex, tempConnId: 3_201, contactId: 555)

        var sourceNode: BridgeTestNode?
        var bridgeNode: BridgeTestNode?
        try await withTeardown({
            let source = try await makeBridgeNode(name: "chain-source", bridgeService: disabledBridgeService())
            sourceNode = source
            let simulator = ProductionBridgeQueueSimulator()
            let service = PopopxMeshBridgeService(
                enabledProvider: { true },
                onlineProvider: { true },
                deliverer: simulator
            )
            let bridge = try await makeBridgeNode(name: "chain-bridge", bridgeService: service)
            bridgeNode = bridge

            let (router, parts) = await makeRouterParts(store: store, online: false, reachable: [targetHex])
            parts.openLatches()
            let link = "popopx:/contact#/?v=2&smp=smp%3A%2F%2FtargetKey%40relay.example.invalid%2Fqueue-target"
            let header = try #require(PopopxMeshBridgeHeaderBuilder.header(forContactLink: link))
            await parts.core.setBridgeHeader(header, contactId: 555)
            let sourceIdentity = await source.engine.identity
            await parts.outbound.setBridgeSealer(sourceIdentity)

            let messageId = "id-bridge-chain"
            let text = "bridged end to end"
            let routed = await router.send(
                PopopxOutboundMessage(messageId: messageId, target: .contactId(555), text: text)
            )
            #expect(routed.outcome == .meshSent(peerMeshPublicKeyHex: targetHex))
            let capturedOptional = await parts.outbound.lastEnvelope
            let captured = try #require(capturedOptional)
            let attachment = try #require(captured.smpBridge)
            #expect(captured.id == messageId)
            #expect(PopopxMeshBridgeCrypto.open(
                ciphertext: attachment.ciphertext,
                messageId: captured.id,
                recipient: targetIdentity
            ) == text)

            // The online intermediate node receives the bridgeable envelope as a BLE meshBridge frame.
            let bridgeEnvelope = PopopxMeshBridgeEnvelope(
                messageId: captured.id,
                packetId: captured.packetID,
                smpHeader: attachment.smpHeader,
                ciphertext: attachment.ciphertext,
                payloadKind: attachment.payloadKind,
                localMeshOnly: captured.localMeshOnly,
                hopTTL: captured.hopTTL
            )
            let payload = try #require(PopopxMeshBridgeCodec.encode(bridgeEnvelope))
            let sourcePeerID = sourceIdentity.peerID
            let packet = PopopxMeshPacket(
                type: PopopxMeshMessageType.meshBridge.rawValue,
                ttl: UInt8(captured.hopTTL),
                timestamp: PopopxMeshPacket.nowMillis,
                senderID: sourcePeerID.bytes,
                recipientID: nil,
                payload: payload
            )
            let frame = try #require(packet.encoded(padded: false))
            bridge.engine.bleTransport(bridge.transport, didReceive: frame, from: UUID())

            let bridgeAck = await bridge.collector.waitForAck(messageId: messageId, accepted: true)
            #expect(bridgeAck?.accepted == true)
            #expect(bridgeAck?.relayReference == "sim-smp-1")
            #expect(await simulator.count == 1)
            let delivered = await simulator.firstEnvelope
            #expect(delivered?.ciphertext == attachment.ciphertext)
            #expect(delivered?.smpHeader == header)
            let bridgeIdentity = await bridge.engine.identity
            #expect(PopopxMeshBridgeCrypto.open(
                ciphertext: attachment.ciphertext,
                messageId: messageId,
                recipient: bridgeIdentity
            ) == nil, "the bridge node must not be able to read the opaque ciphertext")

            // The lightweight bridged_ack travels back to the BLE source and marks the bubble bridged.
            let emittedAck = await bridgeWait {
                !bridge.transport.packets(of: .bridgedAck).isEmpty
            }
            #expect(emittedAck)
            let ackPacket = try #require(bridge.transport.packets(of: .bridgedAck).first)
            let ackFrame = try #require(ackPacket.encoded(padded: false))
            source.engine.bleTransport(source.transport, didReceive: ackFrame, from: UUID())
            let sourceAck = await source.collector.waitForAck(messageId: messageId, accepted: true)
            #expect(sourceAck != nil)

            // The target later comes online, pulls the carrier from its SMP queue and opens it.
            let carrierTextOptional = await simulator.firstCarrier
            let carrierText = try #require(carrierTextOptional)
            #expect(carrierText.hasPrefix(PopopxMeshBridgeCarrier.wirePrefix))
            let carrier = try #require(PopopxMeshBridgeCarrier.decode(carrierText))
            #expect(carrier.messageId == messageId)
            #expect(carrier.packetId == captured.packetID)
            #expect(PopopxMeshBridgeCrypto.open(
                ciphertext: carrier.ciphertext,
                messageId: carrier.messageId,
                recipient: targetIdentity
            ) == text)

            // Direct BLE copy and bridged/SMP copy share msg_uuid: only one row survives, both orders.
            let (bleRouter, bleParts) = await makeRouterParts(
                store: store,
                sharedDeduplicator: shared,
                queueURL: directory.appendingPathComponent("ble-queue.json"),
                recordsURL: directory.appendingPathComponent("ble-records.json")
            )
            let (smpRouter, smpParts) = await makeRouterParts(
                store: store,
                sharedDeduplicator: shared,
                queueURL: directory.appendingPathComponent("smp-queue.json"),
                recordsURL: directory.appendingPathComponent("smp-records.json")
            )
            bleParts.openLatches()
            smpParts.openLatches()
            #expect(await bleRouter.shouldDeliver(messageId: captured.id))
            #expect(await smpRouter.shouldDeliver(messageId: carrier.messageId) == false)
            let reloaded = PopopxSharedMessageDeduplicator(fileURL: ledgerURL, persists: true)
            #expect(await reloaded.claim(id: carrier.messageId.uppercased()) == false)
            #expect(await shared.count() == 1)
        }, teardown: {
            if let sourceNode {
                await sourceNode.engine.stop()
                sourceNode.cleanUp()
            }
            if let bridgeNode {
                await bridgeNode.engine.stop()
                bridgeNode.cleanUp()
            }
            try? FileManager.default.removeItem(at: directory)
        })
    }
}

@Suite("PopopxMeshBridgeEngineBroadcast")
struct PopopxMeshBridgeEngineBroadcastTests {

    @Test("send(envelope with smpBridge) also broadcasts a meshBridge packet for online neighbours")
    func envelopeWithBridgeBroadcastsForNeighbours() async throws {
        var nodes: [BridgeTestNode] = []
        do {
            let sender = try await makeBridgeNode(name: "bcast-sender", bridgeService: disabledBridgeService())
            nodes.append(sender)
            let target = try await makeBridgeNode(name: "bcast-target", bridgeService: disabledBridgeService())
            nodes.append(target)
            let senderKey = await sender.engine.localMeshPublicKeyHex
            let targetKey = await target.engine.localMeshPublicKeyHex

            // Complete the three-message Noise handshake between sender and target.
            await sender.engine.beginHandshake(with: targetKey)
            let sentMsg1 = await bridgeWait { !sender.transport.packets(of: .noiseHandshake).isEmpty }
            #expect(sentMsg1)
            let msg1 = try #require(sender.transport.packets(of: .noiseHandshake).first)
            target.engine.bleTransport(
                target.transport,
                didReceive: try #require(msg1.encoded(padded: false)),
                from: target.transport.linkID
            )
            let sentMsg2 = await bridgeWait { !target.transport.packets(of: .noiseHandshake).isEmpty }
            #expect(sentMsg2)
            let msg2 = try #require(target.transport.packets(of: .noiseHandshake).first)
            sender.engine.bleTransport(
                sender.transport,
                didReceive: try #require(msg2.encoded(padded: false)),
                from: sender.transport.linkID
            )
            let sentMsg3 = await bridgeWait { sender.transport.packets(of: .noiseHandshake).count >= 2 }
            #expect(sentMsg3)
            let msg3 = try #require(sender.transport.packets(of: .noiseHandshake).last)
            target.engine.bleTransport(
                target.transport,
                didReceive: try #require(msg3.encoded(padded: false)),
                from: target.transport.linkID
            )
            let handshakeDone = await bridgeWait {
                let senderPeers = await sender.engine.peers()
                let targetPeers = await target.engine.peers()
                return senderPeers.contains { $0.meshPublicKey == Data(popopxHex: targetKey) }
                    && targetPeers.contains { $0.meshPublicKey == Data(popopxHex: senderKey) }
            }
            #expect(handshakeDone)

            let header = PopopxMeshSMPDeliveryHeader(
                relayAddress: "smp://relay.example.invalid/queue",
                recipientKey: "recipient-key-1234",
                queueID: "queue-1"
            )
            let ciphertext = Data("opaque-broadcast-ciphertext".utf8)
            let envelope = PopopxMeshEnvelope.text(
                id: "bcast-bridge-1",
                body: "hello",
                hopTTL: PopopxMeshHopPolicy.defaultHopTTL,
                packetID: "pkt-bcast-1",
                localMeshOnly: false,
                smpBridge: PopopxMeshSMPBridgeAttachment(
                    smpHeader: header,
                    ciphertext: ciphertext,
                    payloadKind: .text
                )
            )
            try await sender.engine.send(envelope: envelope, to: targetKey)

            let bridgePacket = try #require(sender.transport.packets(of: .meshBridge).last)
            #expect(bridgePacket.isBroadcast)
            #expect(bridgePacket.ttl == UInt8(PopopxMeshHopPolicy.defaultHopTTL))
            let bridgeEnvelope = try #require(PopopxMeshBridgeCodec.decode(bridgePacket.payload))
            #expect(bridgeEnvelope.messageId == "bcast-bridge-1")
            #expect(bridgeEnvelope.packetId == "pkt-bcast-1")
            #expect(bridgeEnvelope.smpHeader == header)
            #expect(bridgeEnvelope.ciphertext == ciphertext)
            #expect(bridgeEnvelope.localMeshOnly == false)
            #expect(!sender.transport.packets(of: .noiseEncrypted).isEmpty)

            // localMeshOnly envelopes must not leak a broadcast bridge packet.
            let before = sender.transport.packets(of: .meshBridge).count
            let localEnvelope = PopopxMeshEnvelope.text(
                id: "bcast-local-1",
                body: "local",
                hopTTL: PopopxMeshHopPolicy.defaultHopTTL,
                packetID: "pkt-local-1",
                localMeshOnly: true,
                smpBridge: PopopxMeshSMPBridgeAttachment(
                    smpHeader: header,
                    ciphertext: ciphertext,
                    payloadKind: .text
                )
            )
            try await sender.engine.send(envelope: localEnvelope, to: targetKey)
            #expect(sender.transport.packets(of: .meshBridge).count == before)
        } catch {
            for node in nodes {
                await node.engine.stop()
                node.cleanUp()
            }
            throw error
        }
        for node in nodes {
            await node.engine.stop()
            node.cleanUp()
        }
    }

    @Test("the engine publishes direct BLE text without claiming the shared dedup ledger; the app claims it after bound-contact validation")
    func directTextAndSMPBridgeShareDedupLedger() async throws {
        let ledger = PopopxSharedMessageDeduplicator.inMemory()
        var nodes: [BridgeTestNode] = []
        do {
            let sender = try await makeBridgeNode(
                name: "dedup-sender",
                bridgeService: disabledBridgeService()
            )
            nodes.append(sender)
            let target = try await makeBridgeNode(
                name: "dedup-target",
                bridgeService: disabledBridgeService()
            )
            nodes.append(target)
            try await completeBridgeHandshake(sender, target)
            let targetKey = await target.engine.localMeshPublicKeyHex

            // F3: a direct frame the app cannot bind (no_bound_contact) must leave the dedup slot
            // free, so the later SMP bridge copy of the same id still claims it and renders.
            let rescued = "cross-rescued"
            let beforeRescued = sender.transport.packets(of: .noiseEncrypted).count
            try await sender.engine.send(
                envelope: PopopxMeshEnvelope.text(
                    id: rescued,
                    body: "direct frame the app drops before the claim",
                    hopTTL: PopopxMeshHopPolicy.defaultHopTTL,
                    packetID: "pkt-\(rescued)"
                ),
                to: targetKey
            )
            #expect(await bridgeWait { sender.transport.packets(of: .noiseEncrypted).count > beforeRescued })
            let rescuedPacket = try #require(sender.transport.packets(of: .noiseEncrypted).last)
            target.engine.bleTransport(
                target.transport,
                didReceive: try #require(rescuedPacket.encoded(padded: false)),
                from: target.transport.linkID
            )
            #expect(await target.collector.waitForInbound(messageId: rescued))
            #expect(
                await ledger.contains(id: rescued) == false,
                "the engine must not claim the ledger before the app validated the bound contact"
            )
            #expect(
                await ledger.claim(id: rescued),
                "the later SMP bridge copy must still claim the id after a dropped direct frame"
            )

            // Bluetooth copy accepted by the app: the app claims after validation, so the later
            // carrier of the same id is refused by the shared ledger.
            let bleFirst = "cross-ble-first"
            let beforeFirst = sender.transport.packets(of: .noiseEncrypted).count
            try await sender.engine.send(
                envelope: PopopxMeshEnvelope.text(
                    id: bleFirst,
                    body: "over bluetooth first",
                    hopTTL: PopopxMeshHopPolicy.defaultHopTTL,
                    packetID: "pkt-\(bleFirst)"
                ),
                to: targetKey
            )
            #expect(await bridgeWait { sender.transport.packets(of: .noiseEncrypted).count > beforeFirst })
            let firstPacket = try #require(sender.transport.packets(of: .noiseEncrypted).last)
            target.engine.bleTransport(
                target.transport,
                didReceive: try #require(firstPacket.encoded(padded: false)),
                from: target.transport.linkID
            )
            #expect(await target.collector.waitForInbound(messageId: bleFirst))
            #expect(await ledger.contains(id: bleFirst) == false)
            #expect(await ledger.claim(id: bleFirst))
            #expect(await ledger.claim(id: bleFirst) == false, "the later SMP carrier must be intercepted")

            // SMP copy arrives first: the BLE frame still reaches the hub (the engine never
            // claims), and the app's ledger claim refuses it as a duplicate.
            let smpFirst = "cross-smp-first"
            #expect(await ledger.claim(id: smpFirst))
            let beforeSecond = sender.transport.packets(of: .noiseEncrypted).count
            try await sender.engine.send(
                envelope: PopopxMeshEnvelope.text(
                    id: smpFirst,
                    body: "over smp first",
                    hopTTL: PopopxMeshHopPolicy.defaultHopTTL,
                    packetID: "pkt-\(smpFirst)"
                ),
                to: targetKey
            )
            #expect(await bridgeWait { sender.transport.packets(of: .noiseEncrypted).count > beforeSecond })
            let secondPacket = try #require(sender.transport.packets(of: .noiseEncrypted).last)
            target.engine.bleTransport(
                target.transport,
                didReceive: try #require(secondPacket.encoded(padded: false)),
                from: target.transport.linkID
            )
            #expect(await target.collector.waitForInbound(messageId: smpFirst))
            #expect(await ledger.claim(id: smpFirst) == false)
            #expect(await ledger.count() == 3)
        } catch {
            for node in nodes {
                await node.engine.stop()
                node.cleanUp()
            }
            throw error
        }
        for node in nodes {
            await node.engine.stop()
            node.cleanUp()
        }
    }

    @Test("anonymous bridge off suppresses .meshBridge broadcast")
    func anonymousBridgeOffSuppressesBroadcast() async throws {
        final class Flag: @unchecked Sendable {
            private let lock = NSLock()
            private var value: Bool
            init(_ value: Bool) { self.value = value }
            var isOn: Bool {
                lock.lock()
                defer { lock.unlock() }
                return value
            }
            func set(_ newValue: Bool) {
                lock.lock()
                value = newValue
                lock.unlock()
            }
        }
        let flag = Flag(false)
        var nodes: [BridgeTestNode] = []
        do {
            let sender = try await makeBridgeNode(
                name: "anon-bridge-off",
                bridgeService: disabledBridgeService(),
                anonymousBridgeAllowedProvider: { flag.isOn },
                handshakeTimeout: 0.1
            )
            nodes.append(sender)
            let targetKey = PopopxMeshIdentity.generate().meshPublicKeyHex
            let header = PopopxMeshSMPDeliveryHeader(
                relayAddress: "smp://relay.example.invalid/queue",
                recipientKey: "recipient-key-1234",
                queueID: "queue-1"
            )
            let ciphertext = Data("opaque-bridge-ciphertext".utf8)
            func envelope(id: String, packetId: String) -> PopopxMeshEnvelope {
                PopopxMeshEnvelope.text(
                    id: id,
                    body: "hello",
                    hopTTL: PopopxMeshHopPolicy.defaultHopTTL,
                    packetID: packetId,
                    localMeshOnly: false,
                    smpBridge: PopopxMeshSMPBridgeAttachment(
                        smpHeader: header,
                        ciphertext: ciphertext,
                        payloadKind: .text
                    )
                )
            }

            try? await sender.engine.send(envelope: envelope(id: "anon-off-1", packetId: "pkt-off-1"), to: targetKey)
            #expect(sender.transport.packets(of: .meshBridge).isEmpty)

            flag.set(true)
            try? await sender.engine.send(envelope: envelope(id: "anon-on-1", packetId: "pkt-on-1"), to: targetKey)
            #expect(sender.transport.packets(of: .meshBridge).count == 1)
        } catch {
            for node in nodes {
                await node.engine.stop()
                node.cleanUp()
            }
            throw error
        }
        for node in nodes {
            await node.engine.stop()
            node.cleanUp()
        }
    }
}
