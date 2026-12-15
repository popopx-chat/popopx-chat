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
    private var task: Task<Void, Never>?

    func start(_ hub: PopopxMeshEventHub) async {
        let stream = await hub.subscribe()
        task = Task { [weak self] in
            for await event in stream {
                guard case let .bridgedAck(ack) = event else { continue }
                guard let self else { return }
                self.lock.withLock { self.acks.append(ack) }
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
    bridgeService: PopopxMeshBridgeService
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
    let engine = PopopxMeshEngine(
        config: config,
        transport: transport,
        hub: hub,
        secrets: secrets,
        groupStore: PopopxGroupStore(secrets: secrets, directory: directory),
        groupHub: PopopxMeshGroupEventHub(),
        defaultHopTTL: defaultHopTTL,
        bridgeService: bridgeService,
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
