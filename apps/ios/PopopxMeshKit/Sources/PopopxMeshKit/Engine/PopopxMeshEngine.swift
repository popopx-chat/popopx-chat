//
//  PopopxMeshEngine.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The mesh's only façade: it owns the radio, the per-peer Noise sessions, the fragment path, the
//  flood decisions and the identity key. Everything above it — module 3 pairing, module 4 health,
//  module 5 routing — talks to either `PopopxMeshOutbound` or the event hub, never to CoreBluetooth.
//
//  Two invariants hold this file together. A peer is only ever addressed by a public key that a
//  handshake or an announce proved, never by the 8-byte wire id alone; and every packet that is
//  neither for us nor seen before is re-flooded once, with one less hop, never back out of the
//  link it came in on.
//

import Foundation

public actor PopopxMeshEngine {
    public static let shared = PopopxMeshEngine(sharedDeduplicator: .shared)

    private struct PeerRecord {
        let meshPublicKeyHex: String
        var peerID: PopopxMeshPeerID
        var nickname: String?
        var hopCount: Int
        var lastSeenAt: Date
        var isDirect: Bool
        var linkIDs: Set<UUID>
        var session: PopopxNoiseSession?
        var handshake: PopopxNoiseXXHandshake?
        /// When our msg1 went out, so a stalled initiator is retried instead of hanging forever.
        var handshakeStartedAt: Date?

        var peer: PopopxMeshPeer {
            PopopxMeshPeer(
                peerID: peerID,
                meshPublicKey: Data(popopxHex: meshPublicKeyHex),
                nickname: nickname,
                hopCount: hopCount,
                lastSeenAt: lastSeenAt,
                rssi: nil,
                isDirect: isDirect
            )
        }
    }

    private let config: PopopxMeshConfig
    private let transport: any PopopxBLETransporting
    private let hub: PopopxMeshEventHub
    private let secrets: any PopopxMeshSecretStoring
    private let riskCounters: PopopxMeshSecurityRiskCounters
    private let bridgeService: PopopxMeshBridgeService
    private let anonymousBridgeAllowedProvider: @Sendable () -> Bool
    private let sharedDeduplicator: PopopxSharedMessageDeduplicator
    private var defaultHopTTL: Int

    private(set) public var identity: PopopxMeshIdentity

    private var peersByHex: [String: PeerRecord] = [:]
    private var meshHexByPeerID: [String: String] = [:]
    private var meshHexByLink: [UUID: String] = [:]
    /// Responder handshakes, keyed by the initiator's 8-byte wire id. Until msg3 decrypts we do not
    /// know the initiator's public key, so nothing else can index them.
    private var responders: [String: (handshake: PopopxNoiseXXHandshake, startedAt: Date)] = [:]
    private var handshakeWaiters: [String: [CheckedContinuation<Void, Never>]] = [:]
    /// module 4's ACK timeouts per peer since the last fresh session. Two in a row on a session
    /// that is still on the books is how a peer that no longer holds its half of the tunnel looks
    /// (a cold restart leaves the persisted grant but not the Noise state): the session is stale
    /// and only a new msg1 clears it.
    private var ackTimeoutStreaks: [String: Int] = [:]
    /// When this peer last had its session torn down to be rebuilt. A cooldown so a bad radio or
    /// a stream of garbage frames makes us ask for a handshake over and over.
    private var lastSessionResetAt: [String: Date] = [:]
    private static let sessionResetCooldown: TimeInterval = 10

    private var radioState: PopopxBluetoothState = .unknown
    private var running = false
    private var maintenanceTask: Task<Void, Never>?
    private var nickname: String?
    private var lastAnnounceAt: Date?

    private var recentPackets: PopopxMeshDeduplicator
    private var fragments: PopopxMeshFragmentAssembler
    /// This device's own floods that met no writable link. Held here rather than in the UI so the
    /// moment a link opens is the moment they go out, and so `stop()` can empty them with everything
    /// else.
    private var pendingForward: PopopxMeshPendingForwardQueue

    /// module 8: the private-group state machine. It does no I/O — this type is the only thing that
    /// touches the radio, and the group layer is handed bytes that already arrived.
    private let groups: PopopxGroupCoordinator

    private static let identityKeychainService = "chat.popopx.mesh.identity"
    private static let identityKeychainAccount = "noise-static-key"
    /// How far back a peer's nonce may move before a frame is called a replay.
    private static let noiseReplayWindow = PopopxNoiseSession.defaultReplayWindow

    /// Announce payload keys: our public key and the nickname we chose, advertised in the clear the
    /// way Bitchat advertises its peer id, so a neighbour can bind an 8-byte wire id to a contact
    /// before any handshake.
    public static let announcePublicKeyField = "pubkey"
    public static let announceNicknameField = "nickname"
    /// The Ed25519 signing key, in the same dictionary. This is an added *key in the JSON*, not a
    /// change to the packet or to the dictionary's shape: every reader here decodes `[String: String]`
    /// and picks the fields it knows, so a build without module 8 keeps parsing our announce exactly as
    /// before and simply does not learn our signing key. Bitchat's roster rows carry a signing key
    /// sourced from the announce for the same reason (`GroupProtocol.swift:23`).
    public static let announceSigningKeyField = "signpub"

    public init(
        config: PopopxMeshConfig = .default,
        transport: any PopopxBLETransporting = PopopxBLETransport(),
        hub: PopopxMeshEventHub = .shared,
        secrets: any PopopxMeshSecretStoring = PopopxMeshKeychain.shared,
        groupStore: PopopxGroupStore? = nil,
        groupHub: PopopxMeshGroupEventHub = .shared,
        defaultHopTTL: Int? = nil,
        bridgeService: PopopxMeshBridgeService? = nil,
        anonymousBridgeAllowedProvider: @escaping @Sendable () -> Bool = {
            PopopxMeshAdvancedSettings.allowAnonymousBridge()
        },
        riskCounters: PopopxMeshSecurityRiskCounters = .shared,
        sharedDeduplicator: PopopxSharedMessageDeduplicator = .inMemory()
    ) {
        self.config = config
        self.transport = transport
        self.hub = hub
        self.secrets = secrets
        self.defaultHopTTL = PopopxMeshHopPolicy.clamped(
            defaultHopTTL ?? PopopxMeshAdvancedSettings.defaultHopTTL()
        )
        self.bridgeService = bridgeService ?? PopopxMeshBridgeService(onlineProvider: { false })
        self.anonymousBridgeAllowedProvider = anonymousBridgeAllowedProvider
        self.riskCounters = riskCounters
        self.sharedDeduplicator = sharedDeduplicator
        self.recentPackets = PopopxMeshDeduplicator(config: config)
        self.fragments = PopopxMeshFragmentAssembler(
            lifetime: config.fragmentLifetime,
            maxInFlight: config.maxInFlightAssemblies,
            maxReassembledBytes: config.maxReassembledBytes
        )
        self.pendingForward = PopopxMeshPendingForwardQueue()
        self.identity = PopopxMeshEngine.loadOrMakeIdentity(secrets: secrets)
        self.groups = PopopxGroupCoordinator(
            meshPublicKeyHex: identity.meshPublicKeyHex,
            secrets: secrets,
            store: groupStore,
            hub: groupHub
        )
    }

    // MARK: - Identity

    private static func loadOrMakeIdentity(secrets: any PopopxMeshSecretStoring) -> PopopxMeshIdentity {
        if let stored = try? secrets.data(service: identityKeychainService, account: identityKeychainAccount),
           let restored = PopopxMeshIdentity(privateSeed: stored) {
            return restored
        }
        let fresh = PopopxMeshIdentity.generate()
        do {
            try secrets.set(
                fresh.privateSeed,
                service: identityKeychainService,
                account: identityKeychainAccount
            )
        } catch {
            // A node that cannot keep its static key loses its identity at the next launch, which
            // silently invalidates every pairing bound to it. Say so; do not run a second key by
            // accident and let the two drift apart.
            PopopxMeshLog.store.error(
                "❌ mesh identity not persisted: \(String(describing: error), privacy: .public)"
            )
        }
        return fresh
    }

    public var localMeshPublicKeyHex: String { identity.meshPublicKeyHex }

    public var localMeshFingerprintHex: String { identity.meshFingerprintHex }

    /// Static identity fingerprint usable from a QR/share path that must not open the radio.
    public static func localMeshFingerprintHex(
        secrets: any PopopxMeshSecretStoring = PopopxMeshKeychain.shared
    ) -> String {
        loadOrMakeIdentity(secrets: secrets).meshFingerprintHex
    }

    public var currentDefaultHopTTL: Int { defaultHopTTL }

    public func setDefaultHopTTL(_ value: Int, persist: Bool = true) {
        let clamped = PopopxMeshHopPolicy.clamped(value)
        defaultHopTTL = clamped
        if persist { PopopxMeshAdvancedSettings.setDefaultHopTTL(clamped) }
    }

    public func setBridgeOnline(_ online: Bool) async {
        await bridgeService.setOnlineProvider { online }
    }

    public func setBridgeOnlineProvider(_ provider: @escaping @Sendable () async -> Bool) async {
        await bridgeService.setOnlineProvider(provider)
    }

    public func setBridgeDeliverer(_ deliverer: (any PopopxSMPBridgeDelivering)?) async {
        await bridgeService.setDeliverer(deliverer)
    }

    public func bridgeServiceHandle() -> PopopxMeshBridgeService { bridgeService }

    public func securityRiskSnapshot() async -> PopopxMeshSecurityRiskSnapshot {
        await riskCounters.current()
    }

    /// Panic wipe (module 7), the group half. `destroyIdentity()` cannot call this: it is synchronous
    /// and app-facing, while burning group state is an actor hop, a Keychain `removeAll` and a file
    /// removal. Kept separate so the app can burn the mesh identity alone (the existing module 7
    /// contract) and add this to the same call site.
    public func destroyGroupState() async {
        await groups.destroyAll()
    }

    /// Panic wipe (module 7) calls this after it has cleared the mapping table: the static key leaves
    /// the Keychain and memory, and every session dies with it.
    public func destroyIdentity() {
        identity = PopopxMeshIdentity.generate()
        peersByHex.removeAll()
        meshHexByPeerID.removeAll()
        meshHexByLink.removeAll()
        responders.removeAll()
        try? secrets.remove(service: Self.identityKeychainService, account: Self.identityKeychainAccount)
    }

    // MARK: - Lifecycle

    /// Opens the radio. The global switch (module 1 `meshEnabled`) is read by the host, so a Mesh that
    /// is off never leaves a manager scanning.
    public func start(nickname: String? = nil) async {
        guard !running else { return }
        running = true
        self.nickname = nickname
        await groups.setLocalNickname(nickname ?? PopopxGroupCoordinator.defaultNickname)
        await transport.setDelegate(self)
        radioState = await transport.state
        await transport.start()
        let interval = config.maintenanceInterval
        maintenanceTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: UInt64(interval * 1_000_000_000))
                await self?.maintain()
            }
        }
        await publish(.bluetoothState(radioState))
        PopopxMeshLog.route.notice("▶️ mesh engine up, peer \(self.identity.peerID.hex, privacy: .public)")
    }

    /// Stops everything and forgets every session: with the fuse off the app must behave exactly as
    /// the stock build, with no mesh state left in memory.
    public func stop() async {
        guard running else { return }
        running = false
        maintenanceTask?.cancel()
        maintenanceTask = nil
        await transport.stop()
        await transport.setDelegate(nil)
        peersByHex.removeAll()
        meshHexByPeerID.removeAll()
        meshHexByLink.removeAll()
        responders.removeAll()
        settleAllHandshakeWaiters()
        recentPackets = PopopxMeshDeduplicator(config: config)
        pendingForward.removeAll()
        fragments = PopopxMeshFragmentAssembler(
            lifetime: config.fragmentLifetime,
            maxInFlight: config.maxInFlightAssemblies
        )
        radioState = .unknown
        PopopxMeshLog.route.notice("⏹ mesh engine down")
    }

    public var isRunning: Bool { running }

    /// What the radio is doing, for the UI's "Bluetooth unavailable" copy (module 4 rule 2).
    public var bluetoothState: PopopxBluetoothState { radioState }

    /// Asks the transport what the radio is *now* and publishes the answer if it moved.
    ///
    /// `radioState` is a copy of the last callback this engine was handed. CoreBluetooth only reports
    /// changes, and a transport that was stopped and started again around a power-off can be left
    /// without delegates, so "off" here is sometimes a reading rather than a fact — and every reader
    /// (module 4's reachability, the plaza banner's 「蓝牙已关闭」, module 5's channel choice) then acts
    /// on a radio that has been back on for minutes. Cheap enough to call on a timer.
    public func reprobeRadio() async {
        guard running else { return }
        await transport.reprobeRadioState()
        let observed = await transport.state
        guard observed != radioState else { return }
        PopopxMeshLog.ble.notice(
            "🔁 radio re-probed: \(String(describing: self.radioState), privacy: .public) -> \(String(describing: observed), privacy: .public)"
        )
        await radioChanged(observed)
    }

    // MARK: - Outbound

    public func send(envelope: PopopxMeshEnvelope, to meshPublicKeyHex: String) async throws(PopopxMeshSendError) {
        let normalized = envelope.withTransport(hopTTL: defaultHopTTL)
        PopopxMeshLog.route.notice(
            "PopopxMeshEngine send id=\(normalized.id.prefix(8), privacy: .public) to=\(meshPublicKeyHex.prefix(8), privacy: .public) hop_ttl=\(normalized.hopTTL, privacy: .public) smp_bridge=\(normalized.smpBridge == nil ? 0 : 1, privacy: .public) local_mesh_only=\(normalized.localMeshOnly ? 1 : 0, privacy: .public)"
        )
        await broadcastBridgeAttachment(of: normalized)
        try await send(
            plaintext: Self.encode(normalized),
            as: .noiseEncrypted,
            to: meshPublicKeyHex,
            messageId: envelope.id
        )
    }

    /// Hands one envelope's `PPXBRG1:` carrier to any online neighbour, keeping the plaintext to
    /// ourselves. Shared by an addressed send's side-broadcast and the router's bridge-first uplink:
    /// both obey the same anonymity switch and the same skip reasons, and a second copy of that rule
    /// is how the two would drift apart.
    @discardableResult
    private func broadcastBridgeAttachment(of normalized: PopopxMeshEnvelope) async -> Bool {
        guard let attachment = normalized.smpBridge else { return false }
        if normalized.localMeshOnly {
            PopopxMeshLog.route.notice(
                "PopopxMeshEngine .meshBridge skipped id=\(normalized.id.prefix(8), privacy: .public) local_mesh_only=1"
            )
            return false
        }
        guard anonymousBridgeAllowedProvider() else {
            PopopxMeshLog.route.notice(
                "PopopxMeshEngine .meshBridge skipped id=\(normalized.id.prefix(8), privacy: .public) allow_anonymous_bridge=0"
            )
            return false
        }
        let bridgeEnvelope = PopopxMeshBridgeEnvelope(
            messageId: normalized.id,
            packetId: normalized.packetID,
            smpHeader: attachment.smpHeader,
            ciphertext: attachment.ciphertext,
            payloadKind: attachment.payloadKind,
            localMeshOnly: normalized.localMeshOnly,
            hopTTL: normalized.hopTTL,
            recipientMeshFingerprint: attachment.recipientMeshFingerprint,
            sharedMsgId: attachment.sharedMsgId
        )
        do {
            let bridgePacketID = try await sendBridge(envelope: bridgeEnvelope, toMeshPublicKeyHex: nil)
            PopopxMeshLog.bridge.notice(
                "PopopxMeshEngine .meshBridge broadcast ok id=\(normalized.id.prefix(8), privacy: .public) hop_ttl=\(normalized.hopTTL, privacy: .public) ciphertext_bytes=\(attachment.ciphertext.count, privacy: .public) frame_bytes=\(bridgePacketID.count, privacy: .public)"
            )
            return true
        } catch {
            PopopxMeshLog.bridge.warning(
                "PopopxMeshEngine .meshBridge broadcast failed id=\(normalized.id.prefix(8), privacy: .public) ttl=\(normalized.hopTTL, privacy: .public) reason=\(String(describing: error), privacy: .public)"
            )
            return false
        }
    }

    /// Floods a carrier with no recipient in mind, for a sender whose recipient is out of range.
    /// Normalized exactly like `send(envelope:to:)` so the hop budget the neighbour sees is the same
    /// one it would see on an addressed send.
    public func broadcastBridge(envelope: PopopxMeshEnvelope) async -> Bool {
        guard running else {
            PopopxMeshLog.bridge.warning(
                "PopopxMeshEngine .meshBridge uplift refused id=\(envelope.id.prefix(8), privacy: .public) engine_not_running"
            )
            return false
        }
        return await broadcastBridgeAttachment(of: envelope.withTransport(hopTTL: defaultHopTTL))
    }

    /// Route-table entries a broadcast can realistically reach, best first. `peers()` is already aged
    /// out by the engine (`peerReachabilityTimeout` × 4), so an entry here is a peer the mesh heard
    /// from recently; the hop bound keeps a chain longer than the carrier's own budget off the list.
    public func bridgeCandidatePeers() -> [PopopxMeshPeer] {
        PopopxMeshBridgeCandidateFilter.candidates(from: peers())
    }

    /// Injects one `PPXREV1:` reverse carrier over the Noise session with the registered island
    /// peer, pinning both the envelope hop budget and the BLE packet TTL to the reverse ceiling (5).
    @discardableResult
    public func sendReverseCarrier(
        text: String,
        to meshPublicKeyHex: String
    ) async throws(PopopxMeshSendError) -> String {
        guard text.utf8.count <= PopopxMeshReverseLimits.maxCarrierTextBytes else {
            throw PopopxMeshSendError(
                messageId: "PPXREV1",
                failure: .oversized(
                    payloadBytes: text.utf8.count,
                    limitBytes: PopopxMeshReverseLimits.maxCarrierTextBytes
                )
            )
        }
        guard let carrier = PopopxMeshReverseCarrier.decode(text),
              let canonicalText = carrier.encodedText()
        else {
            throw PopopxMeshSendError(messageId: "PPXREV1", failure: .noLinkToPeer)
        }
        let hopTTL = PopopxMeshReverseLimits.reverseHopTTL
        let envelope = PopopxMeshEnvelope.text(
            id: carrier.messageId,
            body: canonicalText,
            hopTTL: hopTTL,
            packetID: carrier.packetId,
            localMeshOnly: false,
            smpBridge: nil
        )
        try await send(
            plaintext: Self.encode(envelope),
            as: .noiseEncrypted,
            to: meshPublicKeyHex,
            messageId: envelope.id,
            packetHopTTL: UInt8(hopTTL)
        )
        PopopxMeshLog.route.notice(
            "PopopxMeshEngine reverse carrier sent id=\(carrier.messageId.prefix(8), privacy: .public) beacon=\(carrier.beaconId.prefix(8), privacy: .public) to=\(meshPublicKeyHex.prefix(8), privacy: .public) hop_ttl=\(hopTTL, privacy: .public)"
        )
        return envelope.id
    }

    /// Sends a bridgeable opaque envelope over the mesh. It is broadcast when no target mesh key is
    /// given so any online neighbour may act as the bridge; `hop_ttl` is bounded by the protocol
    /// ceiling and the payload is never inspected beyond the bridge envelope header.
    @discardableResult
    public func sendBridge(
        envelope: PopopxMeshBridgeEnvelope,
        toMeshPublicKeyHex: String? = nil
    ) async throws(PopopxMeshSendError) -> Data {
        guard running else {
            throw PopopxMeshSendError(messageId: envelope.messageId, failure: .radioUnavailable(radioState))
        }
        guard PopopxMeshHopPolicy.isValid(envelope.hopTTL),
              !envelope.messageId.isEmpty, envelope.messageId.utf8.count <= PopopxMeshBridgeLimits.maxMessageIdBytes,
              envelope.ciphertext.count <= PopopxMeshBridgeLimits.maxCiphertextBytes,
              envelope.payloadKind.isSmallPayload,
              envelope.smpHeader.isValid
        else {
            throw PopopxMeshSendError(
                messageId: envelope.messageId,
                failure: envelope.ciphertext.count > PopopxMeshBridgeLimits.maxCiphertextBytes
                    ? .oversized(payloadBytes: envelope.ciphertext.count, limitBytes: PopopxMeshBridgeLimits.maxCiphertextBytes)
                    : .ttlExhausted
            )
        }
        guard let payload = PopopxMeshBridgeCodec.encode(envelope) else {
            throw PopopxMeshSendError(messageId: envelope.messageId, failure: .noLinkToPeer)
        }
        let peer = toMeshPublicKeyHex.flatMap { peersByHex[$0] }
        let packet = PopopxMeshPacket(
            type: PopopxMeshMessageType.meshBridge.rawValue,
            ttl: UInt8(PopopxMeshHopPolicy.clamped(envelope.hopTTL)),
            timestamp: PopopxMeshPacket.nowMillis,
            senderID: identity.peerID.bytes,
            recipientID: peer?.peerID.bytes,
            payload: payload
        )
        switch await deliver(packet, messageId: envelope.messageId, peer: peer, origin: nil, queueWhenBlocked: true) {
        case .handedOff:
            return packet.packetID
        case .queued:
            throw PopopxMeshSendError(messageId: envelope.messageId, failure: .pendingForward(queued: pendingForward.count))
        case let .refused(failure):
            throw PopopxMeshSendError(messageId: envelope.messageId, failure: failure)
        }
    }

    /// One plaintext, sealed in the Noise session with `meshPublicKeyHex` and put on the radio as
    /// `type`. Both the chat envelope (`.noiseEncrypted`) and a group state blob (`.groupState`) go
    /// through here, because the framing, the session bookkeeping and the TTL rule are the same and
    /// the last thing either of them should do is drift apart in a second copy of this code.
    private func send(
        plaintext: Data,
        as type: PopopxMeshMessageType,
        to meshPublicKeyHex: String,
        messageId: String,
        packetHopTTL: UInt8? = nil
    ) async throws(PopopxMeshSendError) {
        guard running else {
            throw PopopxMeshSendError(messageId: messageId, failure: .radioUnavailable(radioState))
        }
        var session = try await openSession(with: meshPublicKeyHex, messageId: messageId)
        let ciphertext: Data
        do {
            ciphertext = try session.encrypt(plaintext)
        } catch {
            // The nonce space is spent, or the session was never keyed: drop it so the next send
            // re-handshakes rather than emitting frames this peer cannot read.
            peersByHex[meshPublicKeyHex]?.session = nil
            throw PopopxMeshSendError(messageId: messageId, failure: .noSessionWithPeer)
        }
        // A session is a value: its counters only move if the used copy goes back.
        peersByHex[meshPublicKeyHex]?.session = session
        guard let peer = peersByHex[meshPublicKeyHex] else {
            throw PopopxMeshSendError(messageId: messageId, failure: .noSessionWithPeer)
        }
        let packet = PopopxMeshPacket(
            type: type.rawValue,
            ttl: packetHopTTL.map { UInt8(PopopxMeshHopPolicy.clamped(Int($0))) } ?? outboundTTL(broadcast: false),
            timestamp: PopopxMeshPacket.nowMillis,
            senderID: identity.peerID.bytes,
            recipientID: peer.peerID.bytes,
            payload: ciphertext
        )
        await deliver(packet, messageId: messageId, peer: peer, origin: nil)
        // module 4's ACK watchdog only ever sees envelope traffic: it tracks `PopopxMeshEnvelope.id`,
        // and a group state blob is not an envelope. Saying so here rather than letting a group send
        // look like it had an acknowledgement it would never receive.
        if type == .noiseEncrypted {
            await BluetoothHealthMonitor.shared.recordOutbound(
                messageId: messageId,
                peerMeshPublicKeyHex: meshPublicKeyHex,
                peerIDHex: peer.peerID.hex
            )
        }
    }

    /// The local `#mesh` plaza: unencrypted, flooded, never acknowledged.
    ///
    /// A flood with no link is held for the next one rather than lost, and says so: the plaza has no
    /// queue of its own, so this is the only place that can tell the user their post went nowhere *yet*.
    public func sendBroadcast(text: String) async throws(PopopxMeshSendError) {
        guard running else {
            throw PopopxMeshSendError(messageId: identity.peerID.hex, failure: .radioUnavailable(radioState))
        }
        let packet = PopopxMeshPacket(
            type: PopopxMeshMessageType.message.rawValue,
            ttl: outboundTTL(broadcast: true),
            timestamp: PopopxMeshPacket.nowMillis,
            senderID: identity.peerID.bytes,
            recipientID: nil,
            payload: Data(text.utf8)
        )
        let messageID = packet.packetID.popopxHex
        switch await deliver(packet, messageId: messageID, peer: nil, origin: nil, queueWhenBlocked: true) {
        case .handedOff: break
        case .queued:
            throw PopopxMeshSendError(messageId: messageID, failure: .pendingForward(queued: pendingForward.count))
        case let .refused(failure):
            throw PopopxMeshSendError(messageId: messageID, failure: failure)
        }
    }

    /// Asks a peer to identify itself again. The reply refreshes its reachability, so a ping is how
    /// module 4's 15-second window gets evidence for a silent contact.
    public func ping(_ meshPublicKeyHex: String) async {
        guard running, let peer = peersByHex[meshPublicKeyHex] else { return }
        let nonce = Data((0..<8).map { _ in UInt8.random(in: 0...255) })
        let packet = PopopxMeshPacket(
            type: PopopxMeshMessageType.ping.rawValue,
            ttl: outboundTTL(broadcast: false),
            timestamp: PopopxMeshPacket.nowMillis,
            senderID: identity.peerID.bytes,
            recipientID: peer.peerID.bytes,
            payload: nonce
        )
        await deliver(packet, messageId: packet.packetID.popopxHex, peer: peer, origin: nil)
    }

    public func peers() -> [PopopxMeshPeer] {
        peersByHex.values
            .map { record in
                PopopxMeshPeer(
                    peerID: record.peerID,
                    meshPublicKey: Data(popopxHex: record.meshPublicKeyHex),
                    nickname: record.nickname,
                    hopCount: record.hopCount,
                    lastSeenAt: record.lastSeenAt,
                    rssi: nil,
                    isDirect: record.isDirect
                )
            }
            .sorted { $0.peerID.hex < $1.peerID.hex }
    }

    public func meshPublicKeyHex(forPeerIDHex peerIDHex: String) -> String? {
        meshHexByPeerID[peerIDHex.lowercased()]
    }

    /// Whether an open direct BLE link currently carries a Noise session with this peer. A closed
    /// link keeps its old session value, so `isDirect` and a live link id are part of the answer.
    public func hasActiveNoiseSession(peerMeshPublicKeyHex: String) async -> Bool {
        guard running else { return false }
        let normalized = peerMeshPublicKeyHex.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard let record = peersByHex[normalized] ?? peersByHex[peerMeshPublicKeyHex] else { return false }
        return record.session != nil && record.isDirect && !record.linkIDs.isEmpty
    }

    /// module 4 reported another ACK timeout for a frame sent to this peer. One timeout can be
    /// radio loss; two in a row on a session that is still on the books means the peer is not
    /// reading what we seal — the session it held before its cold restart is gone. Reset it and
    /// let msg1 rebuild the tunnel so the next retry lands on a session both ends share.
    public func noteDeliveryAckTimeout(peerMeshPublicKeyHex: String) async {
        guard running else { return }
        let normalized = peerMeshPublicKeyHex.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !normalized.isEmpty else { return }
        let streak = (ackTimeoutStreaks[normalized] ?? 0) + 1
        ackTimeoutStreaks[normalized] = streak
        guard streak >= 2 else { return }
        await resetStaleSession(with: normalized, reason: "ack_timeout")
    }

    /// Drops a session the peer can no longer read against and starts a fresh Noise_XX (msg1).
    /// Coalesces with a handshake already in flight and is rate-limited per peer, so a burst of
    /// timeouts or unreadable frames costs one msg1, not a storm.
    private func resetStaleSession(with meshPublicKeyHex: String, reason: String) async {
        let now = Date.now
        if let started = peersByHex[meshPublicKeyHex]?.handshakeStartedAt,
           peersByHex[meshPublicKeyHex]?.handshake != nil,
           now.timeIntervalSince(started) < config.handshakeTimeout {
            // A fresh msg1 is already on its way; the frames that tripped this verdict can belong
            // to it.
            return
        }
        if let last = lastSessionResetAt[meshPublicKeyHex], now.timeIntervalSince(last) < Self.sessionResetCooldown {
            return
        }
        lastSessionResetAt[meshPublicKeyHex] = now
        ackTimeoutStreaks[meshPublicKeyHex] = nil
        let hadSession = peersByHex[meshPublicKeyHex]?.session != nil
        peersByHex[meshPublicKeyHex]?.session = nil
        peersByHex[meshPublicKeyHex]?.handshake = nil
        peersByHex[meshPublicKeyHex]?.handshakeStartedAt = nil
        PopopxMeshLog.noise.notice(
            "♻️ stale session reset peer=\(meshPublicKeyHex.prefix(8), privacy: .public) had_session=\(hadSession ? 1 : 0, privacy: .public) reason=\(reason, privacy: .public) rehandshake=1"
        )
        await beginHandshake(with: meshPublicKeyHex)
    }

    /// Host-driven cold-start recovery: this process holds a persisted relay grant whose bridge may
    /// still believe an older Noise tunnel is live. Drop whatever half state exists for the peer
    /// and send a fresh msg1 right away; a handshake already in flight is left alone.
    public func forceRehandshake(with meshPublicKeyHex: String) async {
        guard running else { return }
        let normalized = meshPublicKeyHex.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard normalized.count == PopopxMeshIdentity.keyByteCount * 2 else { return }
        let now = Date.now
        if peersByHex[normalized]?.handshake != nil,
           let started = peersByHex[normalized]?.handshakeStartedAt,
           now.timeIntervalSince(started) < config.handshakeTimeout {
            return
        }
        let hadSession = peersByHex[normalized]?.session != nil
        peersByHex[normalized]?.session = nil
        peersByHex[normalized]?.handshake = nil
        peersByHex[normalized]?.handshakeStartedAt = nil
        lastSessionResetAt[normalized] = now
        ackTimeoutStreaks[normalized] = nil
        PopopxMeshLog.noise.notice(
            "♻️ forced session reset peer=\(normalized.prefix(8), privacy: .public) had_session=\(hadSession ? 1 : 0, privacy: .public) reason=restored_grant rehandshake=1"
        )
        await beginHandshake(with: normalized)
    }

    // MARK: - Sessions

    /// The Noise session with a peer, handshaking on demand: a paired contact whose link just came
    /// up is reachable the first time the router tries to send, without anyone calling
    /// `beginHandshake`.
    private func openSession(with meshPublicKeyHex: String, messageId: String) async throws(PopopxMeshSendError) -> PopopxNoiseSession {
        if let session = peersByHex[meshPublicKeyHex]?.session { return session }
        try await startHandshake(asInitiatorWith: meshPublicKeyHex, messageId: messageId)
        await waitForHandshake(toSettle: meshPublicKeyHex, timeout: config.handshakeTimeout)
        if let session = peersByHex[meshPublicKeyHex]?.session { return session }
        // The exchange stalled or failed. Drop the initiator state this wait was holding so the next
        // attempt sends a fresh msg1 instead of tripping over a parked handshake that can never finish.
        if peersByHex[meshPublicKeyHex]?.handshake != nil {
            peersByHex[meshPublicKeyHex]?.handshake = nil
            peersByHex[meshPublicKeyHex]?.handshakeStartedAt = nil
        }
        throw PopopxMeshSendError(messageId: messageId, failure: .noSessionWithPeer)
    }

    /// Opens a Noise_XX session with a peer whose public key we know — from a `SYS_POPOPX_*`
    /// exchange, an announce, or a previous contact. Safe to call while a handshake is in flight.
    public func beginHandshake(with meshPublicKeyHex: String) async {
        do {
            try await startHandshake(asInitiatorWith: meshPublicKeyHex, messageId: meshPublicKeyHex)
        } catch {
            PopopxMeshLog.noise.debug(
                "🚫 cannot open a session with \(meshPublicKeyHex.prefix(8), privacy: .public): \(String(describing: error.failure), privacy: .public)"
            )
        }
    }

    private func startHandshake(asInitiatorWith meshPublicKeyHex: String, messageId: String) async throws(PopopxMeshSendError) {
        guard running else {
            throw PopopxMeshSendError(messageId: messageId, failure: .radioUnavailable(radioState))
        }
        var peer = try peerRecord(named: meshPublicKeyHex, messageId: messageId)
        if let started = peer.handshakeStartedAt, Date.now.timeIntervalSince(started) > config.handshakeTimeout {
            peer.handshake = nil
            peer.handshakeStartedAt = nil
            peersByHex[meshPublicKeyHex] = peer
        }
        guard peer.session == nil, peer.handshake == nil, responders[peer.peerID.hex] == nil else { return }
        var handshake = PopopxNoiseXXHandshake(role: .initiator, localIdentity: identity)
        let message: Data
        do {
            message = try handshake.nextMessage(payload: Data())
        } catch {
            PopopxMeshLog.noise.error(
                "❌ msg1 for \(meshPublicKeyHex.prefix(8), privacy: .public): \(String(describing: error), privacy: .public)"
            )
            throw PopopxMeshSendError(messageId: messageId, failure: .noSessionWithPeer)
        }
        peersByHex[meshPublicKeyHex]?.handshake = handshake
        peersByHex[meshPublicKeyHex]?.handshakeStartedAt = .now
        let packet = PopopxMeshPacket(
            type: PopopxMeshMessageType.noiseHandshake.rawValue,
            ttl: outboundTTL(broadcast: false),
            timestamp: PopopxMeshPacket.nowMillis,
            senderID: identity.peerID.bytes,
            recipientID: peer.peerID.bytes,
            payload: message
        )
        let outcome = await deliver(
            packet,
            messageId: packet.packetID.popopxHex,
            peer: peer,
            origin: nil,
            queueWhenBlocked: true
        )
        switch outcome {
        case .handedOff:
            PopopxMeshLog.noise.notice("📡 handshake msg1 sent to \(meshPublicKeyHex.prefix(8), privacy: .public)")
        case .queued:
            PopopxMeshLog.noise.notice("🍃 handshake msg1 held for \(meshPublicKeyHex.prefix(8), privacy: .public)")
        case .refused(let failure):
            PopopxMeshLog.noise.warning("🚫 handshake msg1 refused for \(meshPublicKeyHex.prefix(8), privacy: .public): \(String(describing: failure), privacy: .public)")
        }
    }

    /// The record for a peer named by public key, created from that key if we have never seen it.
    /// A malformed key is refused here, which is the one place a caller-supplied hex becomes mesh
    /// state, so it is also the one place it has to be checked.
    private func peerRecord(named meshPublicKeyHex: String, messageId: String) throws(PopopxMeshSendError) -> PeerRecord {
        if let known = peersByHex[meshPublicKeyHex] { return known }
        guard meshPublicKeyHex.count == PopopxMeshIdentity.keyByteCount * 2,
              let peerPublicKey = Data(popopxHex: meshPublicKeyHex) else {
            throw PopopxMeshSendError(messageId: messageId, failure: .noSessionWithPeer)
        }
        let created = PeerRecord(
            meshPublicKeyHex: meshPublicKeyHex,
            peerID: PopopxMeshPeerID(publicKey: peerPublicKey),
            nickname: nil,
            hopCount: 0,
            lastSeenAt: .now,
            isDirect: false,
            linkIDs: [],
            session: nil,
            handshake: nil,
            handshakeStartedAt: nil
        )
        peersByHex[meshPublicKeyHex] = created
        meshHexByPeerID[created.peerID.hex] = meshPublicKeyHex
        return created
    }

    private func waitForHandshake(toSettle meshPublicKeyHex: String, timeout: TimeInterval) async {
        if peersByHex[meshPublicKeyHex]?.session != nil { return }
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            handshakeWaiters[meshPublicKeyHex, default: []].append(continuation)
            Task { [weak self] in
                try? await Task.sleep(nanoseconds: UInt64(timeout * 1_000_000_000))
                await self?.settleHandshakeWaiters(meshPublicKeyHex)
            }
        }
    }

    /// Resumes everyone waiting on this peer. Idempotent, so a completion and its timeout racing is
    /// harmless: only the first caller finds the waiters.
    private func settleHandshakeWaiters(_ meshPublicKeyHex: String) {
        guard let waiters = handshakeWaiters.removeValue(forKey: meshPublicKeyHex) else { return }
        for waiter in waiters { waiter.resume() }
    }

    private func settleAllHandshakeWaiters() {
        for meshPublicKeyHex in handshakeWaiters.keys { settleHandshakeWaiters(meshPublicKeyHex) }
    }

    // MARK: - Delivery

    /// What one call to `deliver` did with the packet.
    private enum Delivery {
        /// At least one frame reached the transport.
        case handedOff
        /// No link could take it, so it waits in `pendingForward` for the next link that can.
        case queued
        /// It is gone: refused before the radio could be blamed on it.
        case refused(PopopxMeshSendFailure)
    }

    /// Puts one packet on the radio, fragmented if a link cannot take it whole. `origin` is the link
    /// the packet arrived on, for a relay: a frame is never sent back the way it came. A peer with a
    /// live link of ours gets it there and only there; anything else is flooded and dedup keeps the
    /// loops out of it.
    ///
    /// The answer distinguishes "no frame reached the transport" from "nothing could be tried": the
    /// group send path needs to report honestly either way, and `queueWhenBlocked` decides which of
    /// the two a caller that is about to give up the packet deserves. A relay never passes it —
    /// buffering other people's traffic is a different service, and one this mesh does not offer.
    @discardableResult
    private func deliver(
        _ packet: PopopxMeshPacket,
        messageId: String,
        peer: PeerRecord?,
        origin: UUID?,
        queueWhenBlocked: Bool = false
    ) async -> Delivery {
        guard running else {
            let failure = PopopxMeshSendFailure.radioUnavailable(radioState)
            await publish(.sendFailed(messageId: messageId, peer: peer?.peerID, reason: failure))
            return .refused(failure)
        }
        let links = await transport.links
        var writable = links.filter { $0.canSend && $0.linkID != origin }
        if let peer, !peer.linkIDs.isEmpty {
            let direct = writable.filter { peer.linkIDs.contains($0.linkID) }
            if !direct.isEmpty { writable = direct }
        }
        guard !writable.isEmpty else {
            if queueWhenBlocked && radioState.isUsable
                && pendingForward.enqueue(
                    PopopxMeshPendingForward(
                        packet: packet,
                        messageID: messageId,
                        peerMeshPublicKeyHex: peer?.meshPublicKeyHex
                    )
                ) {
                // Nothing is published: a queued flood is not a failed one, and the clock the merged
                // timeline draws for `sendFailed` would then have no flush that knows to clear it. The
                // caller reports 「待转发」 from this return value instead.
                return .queued
            }
            // A radio that is off is not "nothing in range": it is the one case the user can act on, and
            // the banner already has words for it. Nothing is queued for it either — an off radio has no
            // next link to wait for.
            let failure: PopopxMeshSendFailure =
                radioState.isUsable ? .noLinkToPeer : .radioUnavailable(radioState)
            await publish(.sendFailed(messageId: messageId, peer: peer?.peerID, reason: failure))
            return .refused(failure)
        }
        guard let encoded = packet.encoded(padded: false) else {
            let failure = PopopxMeshSendFailure.oversized(
                payloadBytes: packet.payload.count,
                limitBytes: Int(UInt16.max)
            )
            await publish(
                .sendFailed(messageId: messageId, peer: peer?.peerID, reason: failure)
            )
            return .refused(failure)
        }
        // A payload past the ceiling a receiving node is allowed to hold for one stream is deleted at
        // the far end without a word: the fragment table refuses it and the sender hears nothing, so
        // the only place this node can still say so is on the way out. A relayed copy is not ours to
        // judge — we are not the node that has to reassemble it.
        if origin == nil, packet.payload.count > config.maxReassembledBytes {
            let failure = PopopxMeshSendFailure.oversized(
                payloadBytes: packet.payload.count,
                limitBytes: config.maxReassembledBytes
            )
            await publish(.sendFailed(messageId: messageId, peer: peer?.peerID, reason: failure))
            return .refused(failure)
        }
        let frames = frames(of: packet, encoded: encoded, for: writable)
        var handedOff = false
        var failure: PopopxMeshSendFailure?
        for frame in frames {
            for link in writable {
                guard frame.count <= link.usablePayloadBytes else {
                    failure = failure ?? .oversized(payloadBytes: frame.count, limitBytes: link.usablePayloadBytes)
                    continue
                }
                if await transport.send(frame, to: link.linkID) { handedOff = true }
            }
        }
        guard handedOff else {
            // Too narrow everywhere is the same fact as an empty table — no link in range can carry
            // this right now — so a caller that asked to be held waits for a wider link. Dropping it
            // here would lose the send outright: the flush that drained it already took it out of the
            // queue, and ATT can renegotiate back to 23 bytes at any time.
            if queueWhenBlocked && radioState.isUsable
                && pendingForward.enqueue(
                    PopopxMeshPendingForward(
                        packet: packet,
                        messageID: messageId,
                        peerMeshPublicKeyHex: peer?.meshPublicKeyHex
                    )
                ) {
                return .queued
            }
            let reason = failure ?? .noLinkToPeer
            await publish(.sendFailed(messageId: messageId, peer: peer?.peerID, reason: reason))
            return .refused(reason)
        }
        // Remember it as soon as we transmit, so our own flood coming back is dropped, and only
        // after the fragments exist, so a failed send stays retryable.
        _ = await recentPackets.note(packetID: packet.packetID)
        return .handedOff
    }

    /// One frame when the smallest link can take it, otherwise a fragment stream. The budget is the
    /// link's payload minus what every fragment packet itself carries: the fixed header plus the
    /// sender and recipient fields, which the fragmenter keeps so a relay still dedups the run.
    private func frames(of packet: PopopxMeshPacket, encoded: Data, for links: [PopopxBLELink]) -> [Data] {
        let largest = links.map(\.usablePayloadBytes).max() ?? 0
        guard encoded.count > largest else { return [encoded] }
        let frameOverhead = PopopxMeshPacket.headerSize + PopopxMeshPeerID.byteCount * 2
        let budget = largest - frameOverhead
        guard budget > PopopxMeshFragmentHeader.byteCount,
              let fragments = PopopxMeshFragmenter.fragment(packet, maxPayloadBytes: budget) else {
            return [encoded]
        }
        return fragments.compactMap { $0.encoded(padded: false) }
    }

    /// A dense neighbourhood makes a full-TTL broadcast the most expensive frame in the mesh, so
    /// broadcasts are clamped the way Bitchat clamps them. Directed traffic keeps its TTL: losing
    /// hops there means losing the message.
    private func outboundTTL(broadcast: Bool) -> UInt8 {
        let base = PopopxMeshHopPolicy.clamped(defaultHopTTL)
        guard broadcast else { return UInt8(base) }
        let neighbours = peersByHex.values.filter(\.isDirect).count
        guard neighbours > config.highDegreeThreshold else { return UInt8(base) }
        return UInt8(min(base, Int(config.denseBroadcastTtlCap)))
    }

    // MARK: - Inbound

    fileprivate func receive(data: Data, linkID: UUID) async {
        guard running else { return }
        guard let packet = PopopxMeshPacket.decode(data) else {
            PopopxMeshLog.route.debug("🗑 undecodable frame from link \(linkID.uuidString.prefix(8), privacy: .public)")
            return
        }
        guard packet.senderID.count == PopopxMeshPeerID.byteCount else { return }
        if packet.senderPeerID == identity.peerID { return }
        guard packet.ttl > 0 else {
            await riskCounters.recordZeroTTLPacket()
            PopopxMeshLog.route.warning(
                "PopopxMeshEngine 🛑 packet ttl 0 dropped type=\(packet.type, privacy: .public)"
            )
            return
        }
        guard Int(packet.ttl) <= PopopxMeshHopPolicy.maxHopTTL else {
            await riskCounters.recordHopTTLOverflowPacket()
            PopopxMeshLog.route.warning(
                "PopopxMeshEngine 🛑 packet ttl overflow \(packet.ttl, privacy: .public) > \(PopopxMeshHopPolicy.maxHopTTL, privacy: .public) dropped"
            )
            return
        }
        // The id is claimed, not remembered: taking it up-front put the packet in the flood window
        // before this node knew whether it could do anything with it, and the retransmission that
        // would have finished the job — the sibling fragment of a stream with a hole in it, the copy
        // that arrives after the handshake it was waiting on — carries the same bytes, so it was
        // eaten for the rest of the window. A claim holds for the short window instead, and only a
        // packet this node actually used or forwarded is promoted to the flood memory.
        guard await recentPackets.claim(packetID: packet.packetID) else {
            await riskCounters.recordDuplicatePacket()
            return
        }

        let hopCount = max(0, max(defaultHopTTL, Int(packet.ttl)) - Int(packet.ttl))
        if let sender = packet.senderPeerID, let meshHex = meshHexByPeerID[sender.hex] {
            touch(meshPublicKeyHex: meshHex, hopCount: hopCount, linkID: linkID)
        }

        var used = false
        if packet.isBroadcast || packet.recipientPeerID == identity.peerID {
            used = await consume(packet, hopCount: hopCount, linkID: linkID)
        }
        let forwarded = await relay(packet, incoming: linkID)
        if used || forwarded {
            await recentPackets.confirm(packetID: packet.packetID)
        }
    }

    /// true when this node did something with the packet: showed it, applied it, or answered it.
    /// false means the same bytes are worth another look, which is what the claim's short window
    /// buys. A branch that has nothing to retry — an unknown frame type, an announce that will
    /// parse the same way every time — reports true, because repeating the work is not a second
    /// chance at delivery, it is a second copy of the same failure.
    private func consume(_ packet: PopopxMeshPacket, hopCount: Int, linkID: UUID) async -> Bool {
        switch packet.decodedType {
        case .noiseHandshake:
            // A handshake that was refused is refused on its bytes, not on this node's timing: we
            // either have the state it continues from or we tore it down and the peer must start a
            // fresh exchange, which arrives as different bytes under a different id.
            await consumeHandshake(packet, hopCount: hopCount, linkID: linkID)
            return true
        case .noiseEncrypted:
            return await consumeEncrypted(packet, hopCount: hopCount, linkID: linkID)
        case .fragment:
            return await consumeFragment(packet, hopCount: hopCount, linkID: linkID)
        case .announce:
            await consumeAnnounce(packet, hopCount: hopCount, linkID: linkID)
            return true
        case .message:
            await consumeBroadcastMessage(packet, hopCount: hopCount)
            return true
        case .ping:
            await consumePing(packet)
            return true
        case .pong:
            return true
        case .leave:
            await consumeLeave(packet)
            return true
        case .groupState:
            return await consumeGroupState(packet, hopCount: hopCount, linkID: linkID)
        case .groupMessage:
            return await consumeGroupMessage(packet, hopCount: hopCount)
        case .bridgedAck:
            return await consumeBridgedAck(packet)
        case .meshBridge:
            return await consumeMeshBridge(packet, hopCount: hopCount, linkID: linkID)
        case .pairingRequest, .pairingAck, .deliveryAck, .reverseBeaconRegistration, .reverseBeaconGrant,
             .reverseBeaconNack, .meshIdentity:
            // These ride `.noiseEncrypted`; a bare one on the wire is not ours to trust.
            PopopxMeshLog.pairing.debug("🚫 unencrypted control frame type \(packet.type, privacy: .public) ignored")
            return true
        default:
            PopopxMeshLog.route.debug("🤷 frame type \(packet.type, privacy: .public) not in this mesh")
            return true
        }
    }

    /// Where an in-flight handshake lives: the initiator state is parked under the peer's mesh key
    /// (the only name it has until msg3 proves who the responder is), and the responder state is
    /// parked under the initiator's wire id, because msg1 carries no static key at all.
    private enum HandshakeSeat {
        case initiator(meshHex: String)
        case responder(senderHex: String)

        var initiatorMeshHex: String? {
            if case .initiator(let meshHex) = self { return meshHex }
            return nil
        }
    }

    private func consumeHandshake(_ packet: PopopxMeshPacket, hopCount: Int, linkID: UUID) async {
        guard let sender = packet.senderPeerID else { return }
        let knownMeshPublicKeyHex = meshHexByPeerID[sender.hex]
        if packet.recipientPeerID == identity.peerID {
            // We sent msg1: this can only be msg2 for the handshake parked under the peer's name.
            if let meshHex = knownMeshPublicKeyHex, let parked = peersByHex[meshHex]?.handshake {
                var candidate = parked
                var reply: (payload: Data, complete: Bool)?
                do {
                    reply = try candidate.consume(packet.payload)
                } catch {
                    peersByHex[meshHex]?.handshake = nil
                    peersByHex[meshHex]?.handshakeStartedAt = nil
                    settleHandshakeWaiters(meshHex)
                    PopopxMeshLog.noise.warning(
                        "🚫 handshake from \(meshHex.prefix(8), privacy: .public) aborted: \(String(describing: error), privacy: .public)"
                    )
                    // A frame that is not msg2 can be a fresh msg1 from a peer that restarted, so
                    // fall through to the responder path instead of dropping it on the floor.
                }
                if let reply {
                    await apply(
                        reply,
                        handshake: candidate,
                        from: sender,
                        seat: .initiator(meshHex: meshHex),
                        knownMeshPublicKeyHex: meshHex,
                        hopCount: hopCount,
                        linkID: linkID
                    )
                    return
                }
            }
            // We answered msg1 earlier and the initiator is finishing with msg3 (or its retried
            // msg1 arrives before we ever named it).
            if let parked = responders[sender.hex] {
                var candidate = parked.handshake
                var reply: (payload: Data, complete: Bool)?
                do {
                    reply = try candidate.consume(packet.payload)
                } catch {
                    responders[sender.hex] = nil
                    PopopxMeshLog.noise.warning(
                        "🚫 handshake from \(sender.hex, privacy: .public) rejected against parked state: \(String(describing: error), privacy: .public)"
                    )
                }
                if let reply {
                    await apply(
                        reply,
                        handshake: candidate,
                        from: sender,
                        seat: .responder(senderHex: sender.hex),
                        knownMeshPublicKeyHex: knownMeshPublicKeyHex,
                        hopCount: hopCount,
                        linkID: linkID
                    )
                    return
                }
            }
        }
        // msg1, from a peer we have never named (or one whose old handshake failed): we are the
        // responder, and the initiator's public key is not knowable yet, because msg1 carries no
        // identity at all. The mesh dialect sends msg1 with an empty payload, so it is exactly the
        // ephemeral key; a longer frame here is a msg2/msg3 left over from a simultaneous-msg1
        // collision that the parked seat above already refused. A fresh responder would take such a
        // frame's first 32 bytes for an ephemeral key and answer msg2 again — a reply ping-pong,
        // not a handshake — so anything that is not a msg1 is refused on its bytes.
        guard packet.payload.count == PopopxNoiseXXHandshake.publicKeySize else {
            PopopxMeshLog.noise.warning(
                "🚫 handshake msg from \(sender.hex, privacy: .public) rejected: not a msg1 bytes=\(packet.payload.count, privacy: .public)"
            )
            return
        }
        var responder = PopopxNoiseXXHandshake(role: .responder, localIdentity: identity)
        let reply: (payload: Data, complete: Bool)
        do {
            reply = try responder.consume(packet.payload)
        } catch {
            PopopxMeshLog.noise.warning(
                "🚫 handshake msg from \(sender.hex, privacy: .public) rejected: \(String(describing: error), privacy: .public)"
            )
            return
        }
        if let knownMeshPublicKeyHex {
            // A fresh msg1 proves the peer started a new handshake; a session left over from the
            // previous one must not swallow the messages this one is about to authenticate.
            peersByHex[knownMeshPublicKeyHex]?.session = nil
        }
        await apply(
            reply,
            handshake: responder,
            from: sender,
            seat: .responder(senderHex: sender.hex),
            knownMeshPublicKeyHex: knownMeshPublicKeyHex,
            hopCount: hopCount,
            linkID: linkID
        )
    }

    /// Applies one handshake step: sends whatever the handshake produced, keeps the in-flight state
    /// for the peer it belongs to, and installs the session once the peer's static key is proven.
    private func apply(
        _ reply: (payload: Data, complete: Bool),
        handshake: PopopxNoiseXXHandshake,
        from sender: PopopxMeshPeerID,
        seat: HandshakeSeat,
        knownMeshPublicKeyHex: String?,
        hopCount: Int,
        linkID: UUID
    ) async {
        var handshake = handshake
        var outgoing: Data?
        if !reply.complete {
            do {
                outgoing = try handshake.nextMessage(payload: Data())
            } catch {
                PopopxMeshLog.noise.warning(
                    "🚫 handshake reply from \(sender.hex, privacy: .public) not produced: \(String(describing: error), privacy: .public)"
                )
                abandonHandshake(seat: seat, knownMeshPublicKeyHex: knownMeshPublicKeyHex)
                return
            }
        }
        let complete = reply.complete || handshake.isComplete
        // A struct: this copy carries the state the next message needs, so it has to be kept
        // rather than dropped on return. Park it before awaiting delivery, so a concurrent send()
        // sees the handshake in flight instead of opening a second one.
        switch seat {
        case .initiator(let meshHex):
            peersByHex[meshHex]?.handshake = handshake
            peersByHex[meshHex]?.handshakeStartedAt = .now
        case .responder(let senderHex):
            responders[senderHex] = (handshake: handshake, startedAt: .now)
        }
        if let outgoing {
            let packet = PopopxMeshPacket(
                type: PopopxMeshMessageType.noiseHandshake.rawValue,
                ttl: outboundTTL(broadcast: false),
                timestamp: PopopxMeshPacket.nowMillis,
                senderID: identity.peerID.bytes,
                recipientID: sender.bytes,
                payload: outgoing
            )
            await deliverKnownPeer(packet, messageId: packet.packetID.popopxHex, peerIDHex: sender.hex, on: linkID)
        }
        guard complete else { return }
        switch seat {
        case .initiator(let meshHex):
            peersByHex[meshHex]?.handshake = nil
            peersByHex[meshHex]?.handshakeStartedAt = nil
        case .responder(let senderHex):
            responders[senderHex] = nil
        }
        var finished = handshake
        let result: PopopxNoiseHandshakeResult
        do {
            result = try finished.finalize()
        } catch {
            PopopxMeshLog.noise.error(
                "🚫 handshake completed but keys are unusable: \(String(describing: error), privacy: .public)"
            )
            settleHandshakeWaiters(knownMeshPublicKeyHex ?? seat.initiatorMeshHex ?? "")
            return
        }
        guard let session = PopopxNoiseSession(
            peerPublicKey: result.peerStaticPublicKey,
            keys: result.transportKeys,
            replayWindow: Self.noiseReplayWindow
        ) else {
            PopopxMeshLog.noise.error("🚫 transport keys rejected by the session")
            settleHandshakeWaiters(knownMeshPublicKeyHex ?? seat.initiatorMeshHex ?? "")
            return
        }
        let meshHex = result.peerStaticPublicKey.popopxHex
        let derived = PopopxMeshPeerID(publicKey: result.peerStaticPublicKey)
        guard derived == sender else {
            // The key that came out of the handshake does not hash to the id on the wire, so this is
            // not the peer it claims to be. No session is stored under either name.
            PopopxMeshLog.noise.error("🚫 handshake identity mismatch: \(derived.hex, privacy: .public) vs \(sender.hex, privacy: .public)")
            settleHandshakeWaiters(knownMeshPublicKeyHex ?? meshHex)
            return
        }
        var record = peersByHex[meshHex] ?? PeerRecord(
            meshPublicKeyHex: meshHex,
            peerID: derived,
            nickname: nil,
            hopCount: hopCount,
            lastSeenAt: .now,
            isDirect: false,
            linkIDs: [],
            session: nil,
            handshake: nil,
            handshakeStartedAt: nil
        )
        record.session = session
        record.handshake = nil
        record.handshakeStartedAt = nil
        // A fresh session is the answer the timeout streak and the reset cooldown were waiting for.
        ackTimeoutStreaks[meshHex] = nil
        lastSessionResetAt[meshHex] = nil
        touch(hopCount: hopCount, linkID: linkID, into: &record)
        peersByHex[meshHex] = record
        meshHexByPeerID[derived.hex] = meshHex
        await publish(.peerAppeared(record.peer))
        settleHandshakeWaiters(meshHex)
        if let previous = knownMeshPublicKeyHex, previous != meshHex { settleHandshakeWaiters(previous) }
        PopopxMeshLog.noise.notice("🔐 session up with \(meshHex.prefix(8), privacy: .public)")
    }

    private func abandonHandshake(seat: HandshakeSeat, knownMeshPublicKeyHex: String?) {
        switch seat {
        case .initiator(let meshHex):
            peersByHex[meshHex]?.handshake = nil
            peersByHex[meshHex]?.handshakeStartedAt = nil
            settleHandshakeWaiters(meshHex)
        case .responder(let senderHex):
            responders[senderHex] = nil
            if let knownMeshPublicKeyHex { settleHandshakeWaiters(knownMeshPublicKeyHex) }
        }
    }

    private func deliverKnownPeer(
        _ packet: PopopxMeshPacket,
        messageId: String,
        peerIDHex: String,
        on linkID: UUID?
    ) async {
        if let meshHex = meshHexByPeerID[peerIDHex] {
            await deliver(packet, messageId: messageId, peer: peersByHex[meshHex], origin: nil)
            return
        }
        let links = await transport.links
        let targets = links.filter { link in
            link.canSend && (linkID == nil || link.linkID == linkID)
        }
        guard let data = packet.encoded(padded: false),
              targets.contains(where: { data.count <= $0.usablePayloadBytes }) else {
            await publish(.sendFailed(messageId: messageId, peer: PopopxMeshPeerID(packet.senderID), reason: .noLinkToPeer))
            return
        }
        for link in targets where data.count <= link.usablePayloadBytes {
            _ = await transport.send(data, to: link.linkID)
        }
        _ = await recentPackets.note(packetID: packet.packetID)
    }

    private func consumeEncrypted(_ packet: PopopxMeshPacket, hopCount: Int, linkID: UUID) async -> Bool {
        guard let sender = packet.senderPeerID else { return false }
        guard let meshHex = meshHexByPeerID[sender.hex], var session = peersByHex[meshHex]?.session else {
            PopopxMeshLog.noise.debug("🚫 encrypted frame with no session from \(packet.senderID.popopxHex.prefix(16), privacy: .public)")
            // The peer sealed this frame, so it believes a session exists; if we know who it is,
            // the session on our side is gone (a cold restart does not restore Noise state). Answer
            // with msg1 so the peer tears its stale copy down instead of retrying into a wall.
            if let meshHex = meshHexByPeerID[sender.hex] {
                await resetStaleSession(with: meshHex, reason: "encrypted_without_session")
            }
            // Retryable, and this is the case the mesh loses messages on: a private frame sent while
            // the handshake was still in flight. The bytes are fine — this node just cannot read them
            // *yet*, and the copy that arrives after the session exists is the one that lands.
            return false
        }
        guard packet.recipientPeerID == identity.peerID else {
            // Directed at someone else: module 4 must not credit a neighbour for traffic that was not
            // ours, and we cannot read it anyway.
            return true
        }
        let plaintext: Data
        do {
            plaintext = try session.decrypt(packet.payload)
        } catch {
            PopopxMeshLog.noise.warning(
                "🚫 replay or tampering from \(meshHex.prefix(8), privacy: .public): \(String(describing: error), privacy: .public)"
            )
            // A frame that cannot open against a session both ends still hold means one end holds
            // a session the other lost. Replays and out-of-window frames are refused on their nonce
            // and are not evidence the session is stale.
            if let noiseError = error as? PopopxNoiseError, case .decryptionFailed = noiseError {
                await resetStaleSession(with: meshHex, reason: "decrypt_failed")
            }
            // The session is real and this frame did not open against it. A retransmit of the same
            // ciphertext fails the same way, and a replay of a spent nonce must not be rewarded with
            // a second look.
            return true
        }
        // A session is a value: the receiver's counter and replay window only move if the copy that
        // just decrypted goes back, or the next frame would be checked against a stale window.
        peersByHex[meshHex]?.session = session
        touch(meshPublicKeyHex: meshHex, hopCount: hopCount, linkID: linkID)
        guard let envelope = Self.decodeEnvelope(plaintext) else {
            PopopxMeshLog.route.debug("🗑 undecodable envelope from \(meshHex.prefix(8), privacy: .public)")
            return true
        }
        guard PopopxMeshHopPolicy.isValid(envelope.hopTTL) else {
            if envelope.hopTTL > PopopxMeshHopPolicy.maxHopTTL {
                await riskCounters.recordHopTTLOverflowEnvelope()
            } else {
                await riskCounters.recordZeroTTLPacket()
            }
            PopopxMeshLog.route.warning(
                "PopopxMeshEngine 🛑 envelope hop_ttl \(envelope.hopTTL, privacy: .public) outside 1...\(PopopxMeshHopPolicy.maxHopTTL, privacy: .public) dropped"
            )
            return true
        }
        PopopxMeshLog.route.notice(
            "PopopxMeshEngine envelope recv id=\(envelope.id.prefix(8), privacy: .public) hop_ttl=\(envelope.hopTTL, privacy: .public) hop_count=\(hopCount, privacy: .public) bridge=\(envelope.smpBridge == nil ? 0 : 1, privacy: .public) local_mesh_only=\(envelope.localMeshOnly ? 1 : 0, privacy: .public) from=\(meshHex.prefix(8), privacy: .public)"
        )
        if let attachment = envelope.smpBridge {
            await handleBridgeAttachment(
                attachment,
                envelope: envelope,
                sourceMeshHex: meshHex,
                sourcePeerID: sender
            )
        }
        let body: PopopxMeshBody
        switch envelope.kind {
        case .text:
            body = .text(envelope.body)
        case .control:
            guard let frame = PopopxMeshControlFrame(envelope.body) else {
                PopopxMeshLog.pairing.debug("🚫 unknown control frame from \(meshHex.prefix(8), privacy: .public)")
                return true
            }
            body = .control(frame)
        }
        if case let .control(frame) = body, case let .bridgedAck(id) = frame {
            PopopxMeshLog.bridge.notice(
                "PopopxMeshEngine bridged_ack received id=\(id.prefix(8), privacy: .public) accepted=true source=control"
            )
            await publish(.bridgedAck(PopopxMeshBridgedAck(messageId: id, accepted: true)))
            return true
        }
        let isReverseCarrierText: Bool
        if case let .text(text) = body, text.hasPrefix(PopopxMeshReverseCarrier.wirePrefix) {
            isReverseCarrierText = true
        } else {
            isReverseCarrierText = false
        }
        if case .text = body, !isReverseCarrierText {
            guard await sharedDeduplicator.claim(id: envelope.id) else {
                PopopxMeshLog.route.notice(
                    "PopopxMeshEngine direct text duplicate id=\(envelope.id.prefix(8), privacy: .public) dropped by PopopxSharedMessageDeduplicator"
                )
                await acknowledge(messageId: envelope.id, to: meshHex)
                return true
            }
        }
        await publish(
            .inbound(
                PopopxMeshInbound(
                    messageId: envelope.id,
                    sender: sender,
                    senderMeshPublicKey: Data(popopxHex: meshHex),
                    recipient: packet.recipientPeerID,
                    hopCount: hopCount,
                    isBroadcast: false,
                    receivedAt: .now,
                    body: body
                )
            )
        )
        // A reverse carrier is claimed by the island receiver only after it authenticates the
        // ciphertext, then acknowledged explicitly; neither the shared ledger nor BLE_ACK fires here.
        if isReverseCarrierText { return true }
        // Everything we can read and that is not itself an acknowledgement gets acknowledged:
        // module 4's 5-second guard is waiting on exactly this reply.
        if case let .control(frame) = body, case .deliveryAck = frame { return true }
        await acknowledge(messageId: envelope.id, to: meshHex)
        return true
    }

    // MARK: - Mesh-to-Internet bridge

    private func handleBridgeAttachment(
        _ attachment: PopopxMeshSMPBridgeAttachment,
        envelope: PopopxMeshEnvelope,
        sourceMeshHex: String?,
        sourcePeerID: PopopxMeshPeerID?
    ) async {
        let bridgeEnvelope = PopopxMeshBridgeEnvelope(
            messageId: envelope.id,
            packetId: envelope.packetID,
            smpHeader: attachment.smpHeader,
            ciphertext: attachment.ciphertext,
            payloadKind: attachment.payloadKind,
            localMeshOnly: envelope.localMeshOnly,
            hopTTL: envelope.hopTTL,
            recipientMeshFingerprint: attachment.recipientMeshFingerprint,
            sharedMsgId: attachment.sharedMsgId
        )
        await forwardBridge(bridgeEnvelope, sourceMeshHex: sourceMeshHex, sourcePeerID: sourcePeerID)
    }

    private func forwardBridge(
        _ envelope: PopopxMeshBridgeEnvelope,
        sourceMeshHex: String?,
        sourcePeerID: PopopxMeshPeerID? = nil
    ) async {
        PopopxMeshLog.bridge.notice(
            "PopopxMeshEngine bridge forward start id=\(envelope.messageId.prefix(8), privacy: .public) hop_ttl=\(envelope.hopTTL, privacy: .public) ciphertext_bytes=\(envelope.ciphertext.count, privacy: .public) local_mesh_only=\(envelope.localMeshOnly ? 1 : 0, privacy: .public)"
        )
        let result = await bridgeService.handle(
            envelope: envelope,
            sourceMeshPublicKeyHex: sourceMeshHex
        )
        switch result {
        case let .success(ack):
            PopopxMeshLog.bridge.notice(
                "PopopxMeshEngine bridge accepted id=\(envelope.messageId.prefix(8), privacy: .public) bridged_ack=true relay_ref=\(ack.relayReference ?? "none", privacy: .public)"
            )
            await publish(.bridgedAck(ack))
            if let source = sourcePeerID {
                await sendBridgedAck(messageId: envelope.messageId, to: source)
            }
        case let .failure(error):
            PopopxMeshLog.bridge.warning(
                "PopopxMeshEngine bridge rejected id=\(envelope.messageId.prefix(8), privacy: .public) bridged_ack=false reason=\(error.code, privacy: .public)"
            )
            await publish(
                .bridgedAck(
                    PopopxMeshBridgedAck(
                        messageId: envelope.messageId,
                        packetId: envelope.packetId,
                        accepted: false,
                        reason: error.code
                    )
                )
            )
        }
    }

    private func consumeBridgedAck(_ packet: PopopxMeshPacket) async -> Bool {
        guard packet.isBroadcast || packet.recipientPeerID == identity.peerID else { return true }
        guard let text = String(data: packet.payload, encoding: .utf8),
              let frame = PopopxMeshControlFrame(text),
              case let .bridgedAck(messageId) = frame else {
            return true
        }
        PopopxMeshLog.bridge.notice(
            "PopopxMeshEngine bridged_ack received id=\(messageId.prefix(8), privacy: .public) accepted=true source=packet"
        )
        await publish(.bridgedAck(PopopxMeshBridgedAck(messageId: messageId, accepted: true)))
        return true
    }

    private func consumeMeshBridge(
        _ packet: PopopxMeshPacket,
        hopCount: Int,
        linkID: UUID
    ) async -> Bool {
        guard packet.isBroadcast || packet.recipientPeerID == identity.peerID else { return true }
        guard let envelope = PopopxMeshBridgeCodec.decode(packet.payload) else {
            await riskCounters.recordBridgeRejected()
            PopopxMeshLog.bridge.warning(
                "PopopxMeshEngine .meshBridge decode failed bytes=\(packet.payload.count, privacy: .public) — bridge envelope rejected"
            )
            return true
        }
        guard PopopxMeshHopPolicy.isValid(envelope.hopTTL) else {
            if envelope.hopTTL > PopopxMeshHopPolicy.maxHopTTL {
                await riskCounters.recordHopTTLOverflowEnvelope()
            } else {
                await riskCounters.recordZeroTTLPacket()
            }
            await riskCounters.recordBridgeRejected()
            PopopxMeshLog.bridge.warning(
                "PopopxMeshEngine .meshBridge hop_ttl \(envelope.hopTTL, privacy: .public) outside 1...\(PopopxMeshHopPolicy.maxHopTTL, privacy: .public) dropped"
            )
            return true
        }
        if let sender = packet.senderPeerID, let meshHex = meshHexByPeerID[sender.hex] {
            touch(meshPublicKeyHex: meshHex, hopCount: hopCount, linkID: linkID)
        }
        let sourceMeshHex = packet.senderPeerID.flatMap { meshHexByPeerID[$0.hex] }
        PopopxMeshLog.bridge.notice(
            "PopopxMeshEngine .meshBridge recv id=\(envelope.messageId.prefix(8), privacy: .public) hop_ttl=\(envelope.hopTTL, privacy: .public) hop_count=\(hopCount, privacy: .public) ciphertext_bytes=\(envelope.ciphertext.count, privacy: .public) local_mesh_only=\(envelope.localMeshOnly ? 1 : 0, privacy: .public)"
        )
        let result = await bridgeService.handle(envelope: envelope, sourceMeshPublicKeyHex: sourceMeshHex)
        switch result {
        case let .success(ack):
            PopopxMeshLog.bridge.notice(
                "PopopxMeshEngine bridge accepted id=\(envelope.messageId.prefix(8), privacy: .public) bridged_ack=true relay_ref=\(ack.relayReference ?? "none", privacy: .public)"
            )
            await publish(.bridgedAck(ack))
            if let source = PopopxMeshPeerID(packet.senderID) {
                await sendBridgedAck(messageId: envelope.messageId, to: source)
            }
        case let .failure(error):
            PopopxMeshLog.bridge.warning(
                "PopopxMeshEngine bridge rejected id=\(envelope.messageId.prefix(8), privacy: .public) bridged_ack=false reason=\(error.code, privacy: .public)"
            )
            await publish(
                .bridgedAck(
                    PopopxMeshBridgedAck(
                        messageId: envelope.messageId,
                        packetId: envelope.packetId,
                        accepted: false,
                        reason: error.code
                    )
                )
            )
        }
        return true
    }

    /// The lightweight acknowledgement goes back toward the BLE source as a bare directed control
    /// packet, so it works even when the source had no Noise session with this bridge node.
    private func sendBridgedAck(messageId: String, to peerID: PopopxMeshPeerID) async {
        guard running, !messageId.isEmpty,
              messageId.count <= PopopxMeshControlFrame.maxArgumentLength else { return }
        let frame = PopopxMeshControlFrame.bridgedAck(messageId: messageId)
        let packet = PopopxMeshPacket(
            type: PopopxMeshMessageType.bridgedAck.rawValue,
            ttl: outboundTTL(broadcast: false),
            timestamp: PopopxMeshPacket.nowMillis,
            senderID: identity.peerID.bytes,
            recipientID: peerID.bytes,
            payload: frame.payload
        )
        PopopxMeshLog.bridge.notice(
            "PopopxMeshEngine bridged_ack sent id=\(messageId.prefix(8), privacy: .public) to=\(peerID.hex.prefix(8), privacy: .public) ttl=\(packet.ttl, privacy: .public)"
        )
        if let meshHex = meshHexByPeerID[peerID.hex], let peer = peersByHex[meshHex] {
            await deliver(packet, messageId: packet.packetID.popopxHex, peer: peer, origin: nil)
        } else {
            await deliverKnownPeer(
                packet,
                messageId: packet.packetID.popopxHex,
                peerIDHex: peerID.hex,
                on: nil
            )
        }
    }

    /// Explicit end-to-end acknowledgement returned by an island after a reverse carrier
    /// authenticated and was stored.
    public func acknowledgeReverseMessage(messageId: String, to meshPublicKeyHex: String) async {
        guard !messageId.isEmpty else { return }
        await acknowledge(messageId: messageId, to: meshPublicKeyHex)
    }

    /// `BLE_ACK:<messageId>`, back over the same session the message came in on.
    private func acknowledge(messageId: String, to meshPublicKeyHex: String) async {
        guard running, messageId.count <= PopopxMeshControlFrame.maxArgumentLength else { return }
        let frame = PopopxMeshControlFrame.deliveryAck(messageId: messageId)
        guard var record = peersByHex[meshPublicKeyHex], var session = record.session else { return }
        let envelope = PopopxMeshEnvelope(
            id: UUID().uuidString.lowercased(),
            kind: .control,
            body: frame.text,
            hopTTL: defaultHopTTL
        )
        let ciphertext: Data
        do {
            ciphertext = try session.encrypt(Self.encode(envelope))
        } catch {
            return
        }
        // The acknowledgement's nonce is spent whether or not the radio takes it, so the advanced
        // session goes back before anything else.
        peersByHex[meshPublicKeyHex]?.session = session
        record.session = session
        let packet = PopopxMeshPacket(
            type: PopopxMeshMessageType.noiseEncrypted.rawValue,
            ttl: outboundTTL(broadcast: false),
            timestamp: PopopxMeshPacket.nowMillis,
            senderID: identity.peerID.bytes,
            recipientID: record.peerID.bytes,
            payload: ciphertext
        )
        await deliver(packet, messageId: packet.packetID.popopxHex, peer: record, origin: nil)
    }

    private func consumeFragment(_ packet: PopopxMeshPacket, hopCount: Int, linkID: UUID) async -> Bool {
        guard packet.isBroadcast || packet.recipientPeerID == identity.peerID else { return true }
        switch await fragments.append(packet) {
        case nil, .stored:
            // `nil` is not a fragment at all, which the type dispatch above already decided, and
            // `.stored` means the stream gained this piece. Neither is a hole a retransmission could
            // fill: the pieces still missing are separate packets with separate ids.
            return true
        case let .rejected(reason):
            PopopxMeshLog.route.warning("🧩 fragment stream refused: \(String(describing: reason), privacy: .public)")
            switch reason {
            case .malformedHeader, .oversized:
                return true
            case .tooManyInFlight, .expired:
                // Both are about when the piece arrived rather than what it holds: the table may have
                // room by the next copy, and a piece that opened a stream past its lifetime starts a
                // clean one. Refusing to look at them again is how a long message disappears.
                return false
            }
        case let .complete(_, originalType, payload):
            guard originalType != PopopxMeshMessageType.fragment.rawValue,
                  originalType != PopopxMeshMessageType.noiseHandshake.rawValue else {
                // A stream that reassembles into another fragment, or into a handshake we would feed to
                // the cipher, is a wrapper loop. A node cannot name our handshake messages for us.
                PopopxMeshLog.route.debug("🚫 fragment stream reassembles to type \(originalType, privacy: .public)")
                return true
            }
            // The fragmenter repeats the sender, recipient, timestamp, TTL and signature on every piece,
            // so the finished payload needs no second frame to become a packet.
            let inner = PopopxMeshPacket(
                type: originalType,
                ttl: packet.ttl,
                timestamp: packet.timestamp,
                senderID: packet.senderID,
                recipientID: packet.recipientID,
                payload: payload,
                signature: packet.signature,
                version: packet.version
            )
            guard inner.senderPeerID != identity.peerID else { return true }
            // The finished packet is a different id from every piece that carried it, and this one is
            // remembered the moment it exists: the stream is complete, so a second copy of any piece
            // can only duplicate a message this node has already run.
            guard await recentPackets.note(packetID: inner.packetID) else { return true }
            return await consume(inner, hopCount: hopCount, linkID: linkID)
        }
    }

    private func consumeAnnounce(_ packet: PopopxMeshPacket, hopCount: Int, linkID: UUID) async {
        guard let sender = packet.senderPeerID,
              let fields = try? JSONDecoder().decode([String: String].self, from: packet.payload),
              let keyHex = fields[Self.announcePublicKeyField],
              keyHex.count == PopopxMeshIdentity.keyByteCount * 2,
              let peerPublicKey = Data(popopxHex: keyHex),
              PopopxMeshPeerID(publicKey: peerPublicKey) == sender else {
            return
        }
        let meshHex = peerPublicKey.popopxHex
        var record = peersByHex[meshHex] ?? PeerRecord(
            meshPublicKeyHex: meshHex,
            peerID: sender,
            nickname: nil,
            hopCount: hopCount,
            lastSeenAt: .now,
            isDirect: false,
            linkIDs: [],
            session: nil,
            handshake: nil,
            handshakeStartedAt: nil
        )
        record.nickname = fields[Self.announceNicknameField] ?? record.nickname
        touch(hopCount: hopCount, linkID: linkID, into: &record)
        peersByHex[meshHex] = record
        meshHexByPeerID[sender.hex] = meshHex
        // module 8: the same key-by-key read the announce already does. A peer whose announce carries
        // no `signpub` — an older build, or one that has not started its group layer — is simply not
        // invitable into a group yet, and `invite` reports that rather than guessing a key.
        if let signingHex = fields[Self.announceSigningKeyField] {
            await groups.recordPeer(
                meshPublicKeyHex: meshHex,
                signingPublicKeyHex: signingHex,
                nickname: fields[Self.announceNicknameField]
            )
        }
        await publish(.peerAppeared(record.peer))
    }

    private func consumeBroadcastMessage(_ packet: PopopxMeshPacket, hopCount: Int) async {
        guard let sender = packet.senderPeerID, packet.isBroadcast else { return }
        await publish(
            .inbound(
                PopopxMeshInbound(
                    messageId: packet.packetID.popopxHex,
                    sender: sender,
                    senderMeshPublicKey: meshHexByPeerID[sender.hex].flatMap { Data(popopxHex: $0) },
                    recipient: nil,
                    hopCount: hopCount,
                    isBroadcast: true,
                    receivedAt: .now,
                    body: .text(String(decoding: packet.payload, as: UTF8.self))
                )
            )
        )
    }

    private func consumePing(_ packet: PopopxMeshPacket) async {
        guard let sender = packet.senderPeerID, packet.recipientPeerID == identity.peerID else { return }
        let packet = PopopxMeshPacket(
            type: PopopxMeshMessageType.pong.rawValue,
            ttl: outboundTTL(broadcast: false),
            timestamp: PopopxMeshPacket.nowMillis,
            senderID: identity.peerID.bytes,
            recipientID: sender.bytes,
            payload: packet.payload
        )
        await deliverKnownPeer(packet, messageId: packet.packetID.popopxHex, peerIDHex: sender.hex, on: nil)
    }

    private func consumeLeave(_ packet: PopopxMeshPacket) async {
        guard let sender = packet.senderPeerID, let meshHex = meshHexByPeerID[sender.hex] else { return }
        forget(meshHex)
        await publish(.peerDisappeared(sender))
    }

    // MARK: - Relay

    /// The flood: TTL 7 hops, never back out of the ingress link, never twice the same packet, and
    /// jittered so that two neighbours that heard the frame at once do not collide on the link.
    private func relay(_ packet: PopopxMeshPacket, incoming linkID: UUID) async -> Bool {
        guard packet.ttl > 1 else {
            // A frame that dies at our door is not a delivery failure of ours: module 4 owns that
            // verdict for traffic we sent, and this traffic belongs to someone else.
            PopopxMeshLog.route.debug(
                "PopopxMeshEngine ⏳ ttl spent, \(packet.decodedType.map { String($0.rawValue) } ?? "?", privacy: .public) not forwarded"
            )
            return false
        }
        var forwarded = packet
        forwarded.ttl = packet.ttl - 1
        PopopxMeshLog.route.notice(
            "PopopxMeshEngine relay type=\(packet.decodedType.map { String($0.rawValue) } ?? "?", privacy: .public) packet=\(packet.packetID.popopxHex.prefix(8), privacy: .public) ttl=\(packet.ttl, privacy: .public)->\(forwarded.ttl, privacy: .public)"
        )
        let delay = TimeInterval.random(in: config.relayMinDelay...config.relayMaxDelay)
        try? await Task.sleep(nanoseconds: UInt64(delay * 1_000_000_000))
        guard running else { return false }
        let peer = packet.recipientPeerID.flatMap { meshHexByPeerID[$0.hex] }.flatMap { peersByHex[$0] }
        let outcome = await deliver(forwarded, messageId: packet.packetID.popopxHex, peer: peer, origin: linkID)
        // "Forwarded" is what the flood window is asked to remember, and a queued relay copy is one:
        // the packet is on this node's hook and will leave on the next writable link.
        if case .refused = outcome { return false }
        return true
    }

    // MARK: - Private groups (module 8)

    /// The group layer's outbound half. Everything here is a thin wrapper: the decisions — who to
    /// believe, what a roster means, whether a message is ours to read — live in
    /// `PopopxGroupCoordinator`, and this is the part that puts bytes on the radio and hands bytes
    /// back to it.
    public func createGroup(named name: String) async throws(PopopxMeshGroupError) -> PopopxMeshGroup {
        try await groups.createGroup(named: name)
    }

    public func meshGroups() async -> [PopopxMeshGroup] {
        await groups.groups()
    }

    public func meshGroupMembers(of groupID: Data) async -> [PopopxMeshGroupMember] {
        await groups.members(of: groupID)
    }

    public var localSigningPublicKeyHex: String? {
        get async { await groups.localSigningPublicKeyHex }
    }

    public func invitableMeshPeers() async -> [String] {
        await groups.invitablePeers()
    }

    /// An invite: the coordinator rotates the key, advances the epoch, signs the roster and says who
    /// gets which blob; this puts each blob in that peer's Noise session.
    ///
    /// A peer the radio could not take is reported in `.deliveryFailed` *after* the local rotation
    /// has already happened. Undoing it is not on the table — the epoch would then move backwards
    /// for everyone who did get the state — so the honest answer is the list of peers to retry.
    public func invite(
        peerMeshPublicKeyHex: String,
        toGroupID groupID: Data
    ) async throws(PopopxMeshGroupError) -> PopopxGroupDistribution {
        try await distribute(await groups.invite(
            peerMeshPublicKeyHex: peerMeshPublicKeyHex,
            toGroupID: groupID
        ))
    }

    public func removeMeshGroupMember(
        _ peerMeshPublicKeyHex: String,
        fromGroupID groupID: Data
    ) async throws(PopopxMeshGroupError) -> PopopxGroupDistribution {
        try await distribute(await groups.removeMember(
            peerMeshPublicKeyHex,
            fromGroupID: groupID
        ))
    }

    private func distribute(
        _ distribution: PopopxGroupDistribution
    ) async throws(PopopxMeshGroupError) -> PopopxGroupDistribution {
        guard running else {
            throw PopopxMeshGroupError.deliveryFailed(
                peerMeshPublicKeyHexes: distribution.recipients,
                failure: .radioUnavailable(radioState)
            )
        }
        var undelivered: [String] = []
        var failure: PopopxMeshSendFailure?
        for stateSend in distribution.sends {
            do {
                // One id per send, so a failure names the frame that failed rather than the blob.
                try await send(
                    plaintext: stateSend.payload,
                    as: .groupState,
                    to: stateSend.recipientMeshPublicKeyHex,
                    messageId: "groupstate:\(distribution.group.idHex):\(stateSend.recipientMeshPublicKeyHex.prefix(8))"
                )
            } catch {
                undelivered.append(stateSend.recipientMeshPublicKeyHex)
                if failure == nil { failure = error.failure }
            }
        }
        if let failure {
            throw PopopxMeshGroupError.deliveryFailed(
                peerMeshPublicKeyHexes: undelivered,
                failure: failure
            )
        }
        return distribution
    }

    /// Seals one message under the group's current epoch and floods it. `deliver` is the same path a
    /// `#mesh` plaza post takes: broadcast TTL from the config, fragmentation if a link needs it,
    /// and the flood window remembers the packet so our own echo is dropped.
    public func sendGroupMessage(_ text: String, toGroupID groupID: Data) async throws(PopopxMeshGroupError) {
        guard running else {
            throw PopopxMeshGroupError.deliveryFailed(peerMeshPublicKeyHexes: [], failure: .radioUnavailable(radioState))
        }
        let (payload, message) = try await groups.sealMessage(text, toGroupID: groupID)
        let packet = PopopxMeshPacket(
            type: PopopxMeshMessageType.groupMessage.rawValue,
            ttl: outboundTTL(broadcast: true),
            timestamp: PopopxMeshPacket.nowMillis,
            senderID: identity.peerID.bytes,
            recipientID: nil,
            payload: payload
        )
        let delivery = await deliver(packet, messageId: message.id, peer: nil, origin: nil, queueWhenBlocked: true)
        switch delivery {
        case .handedOff: break
        case .queued:
            // The message is in the local timeline already and the queue holds it: a broadcast names no
            // peer, so the depth is the whole diagnosis, and it is not the failure the caller used to get.
            throw PopopxMeshGroupError.deliveryFailed(
                peerMeshPublicKeyHexes: [],
                failure: .pendingForward(queued: pendingForward.count)
            )
        case let .refused(failure):
            throw PopopxMeshGroupError.deliveryFailed(peerMeshPublicKeyHexes: [], failure: failure)
        }
    }

    /// A directed, session-authenticated group state blob: an invite, a rotation, a removal notice.
    /// The peer the handshake authenticated has to be the creator the state names, which is the
    /// first check inside `applyState` and the reason this hands it the session's key and not the
    /// header's.
    private func consumeGroupState(_ packet: PopopxMeshPacket, hopCount: Int, linkID: UUID) async -> Bool {
        guard let sender = packet.senderPeerID,
              let meshHex = meshHexByPeerID[sender.hex],
              var session = peersByHex[meshHex]?.session else {
            PopopxMeshLog.route.debug(
                "🚫 group state with no session from \(packet.senderID.popopxHex.prefix(16), privacy: .public) dropped"
            )
            // The invite is addressed to us and signed by the creator; the session that proves it is
            // simply not open yet. An invite whose copy is eaten here is a peer that never joins.
            return false
        }
        guard packet.recipientPeerID == identity.peerID else {
            // Addressed to someone else: we are a hop in its delivery, and the relay already ran.
            return true
        }
        let blob: Data
        do {
            blob = try session.decrypt(packet.payload)
        } catch {
            PopopxMeshLog.noise.warning(
                "🚫 group state frame from \(meshHex.prefix(8), privacy: .public) would not open: \(String(describing: error), privacy: .public)"
            )
            return true
        }
        peersByHex[meshHex]?.session = session
        touch(meshPublicKeyHex: meshHex, hopCount: hopCount, linkID: linkID)
        let outcome = await groups.applyState(blob, fromMeshPublicKeyHex: meshHex)
        if case .refused(let reason, _) = outcome {
            PopopxMeshLog.store.warning(
                "🚫 group state refused: \(String(describing: reason), privacy: .public)"
            )
        }
        return true
    }

    /// The flooded half. A node without the group key answers nil here without logging more than a
    /// debug line, and the packet has already been re-flooded by `relay` — that is the whole design:
    /// everyone carries it, only members read it.
    private func consumeGroupMessage(_ packet: PopopxMeshPacket, hopCount: Int) async -> Bool {
        guard packet.isBroadcast || packet.recipientPeerID == identity.peerID else { return true }
        // nil covers "not our group", "not this epoch", and "already shown". The first two are the
        // mesh's own race — the state that makes a peer a member is a separate packet that may well
        // be one hop behind the message — so a message this node could not read stays retryable.
        // The third costs one re-parse per refusal window and still shows the user one bubble.
        let shown = await groups.receiveMessage(packet.payload, hopCount: hopCount)
        return shown != nil
    }

    // MARK: - Peers

    /// Records that this peer was heard at this many hops, on this link. The `linkID` a frame
    /// arrived on proves the peer is one hop away *if the link is ours*; a relayed frame carries no
    /// link at all, so `nil` keeps the peer indirect.
    private func touch(hopCount: Int, linkID: UUID?, into record: inout PeerRecord) {
        record.hopCount = hopCount
        record.lastSeenAt = .now
        if let linkID {
            record.linkIDs.insert(linkID)
            meshHexByLink[linkID] = record.meshPublicKeyHex
            record.isDirect = true
        }
    }

    private func touch(meshPublicKeyHex: String, hopCount: Int, linkID: UUID?) {
        guard var record = peersByHex[meshPublicKeyHex] else { return }
        touch(hopCount: hopCount, linkID: linkID, into: &record)
        peersByHex[meshPublicKeyHex] = record
    }

    private func forget(_ meshPublicKeyHex: String) {
        guard let record = peersByHex.removeValue(forKey: meshPublicKeyHex) else { return }
        meshHexByPeerID[record.peerID.hex] = nil
        for (linkID, bound) in meshHexByLink where bound == meshPublicKeyHex { meshHexByLink[linkID] = nil }
        settleHandshakeWaiters(meshPublicKeyHex)
    }

    // MARK: - Maintenance

    private func maintain() async {
        let now = Date.now
        for (meshHex, record) in peersByHex {
            if let started = record.handshakeStartedAt,
               now.timeIntervalSince(started) > config.handshakeTimeout {
                peersByHex[meshHex]?.handshake = nil
                peersByHex[meshHex]?.handshakeStartedAt = nil
                settleHandshakeWaiters(meshHex)
                PopopxMeshLog.noise.warning("⌛ handshake with \(meshHex.prefix(8), privacy: .public) went nowhere")
            }
            // A peer we could not reach for four of module 4's windows, on no link of ours, is dropped;
            // its record is not the evidence a delivery failure is drawn from, that is the monitor.
            if record.linkIDs.isEmpty,
               record.session == nil,
               now.timeIntervalSince(record.lastSeenAt) > config.peerReachabilityTimeout * 4 {
                forget(meshHex)
            }
        }
        for (senderHex, handshake) in responders
        where now.timeIntervalSince(handshake.startedAt) > config.handshakeTimeout {
            responders[senderHex] = nil
        }
        await recentPackets.prune(now: now)
        await fragments.prune(now: now)
        guard running else { return }
        if !radioState.isUsable {
            // Before spending a tick on a radio that is not there, check that it is really not there:
            // this is the only path by which a phone that had Bluetooth switched back on leaves
            // 「蓝牙已关闭」 without a relaunch.
            await reprobeRadio()
            guard radioState.isUsable else { return }
        }
        await announceIfNeeded(now: now)
    }

    private func announceIfNeeded(now: Date) async {
        if let last = lastAnnounceAt, now.timeIntervalSince(last) < config.announceInterval { return }
        lastAnnounceAt = now
        let packet = PopopxMeshPacket(
            type: PopopxMeshMessageType.announce.rawValue,
            ttl: outboundTTL(broadcast: true),
            timestamp: PopopxMeshPacket.nowMillis,
            senderID: identity.peerID.bytes,
            recipientID: nil,
            payload: await announcePayload()
        )
        await deliver(packet, messageId: packet.packetID.popopxHex, peer: nil, origin: nil)
    }

    /// Announce carries our public key, nickname and Ed25519 signing key in the clear, so a neighbour
    /// can bind our 8-byte wire id to a POPOPX contact before either of us has a session, and so the
    /// creator of a group can write a roster row for us at all — a signing key has to be reachable
    /// from somewhere, and the only broadcast this protocol has is this one.
    ///
    /// Cost, stated plainly: a third long-term public key per node, visible to anyone in Bluetooth
    /// range, which is one more value that can be used to recognise the same device across days.
    /// Bitchat pays it for the same reason (`GroupProtocol.swift:23`), and unlike its announce the
    /// field is additive inside a JSON dictionary, so a node that does not know module 8 ignores it.
    private func announcePayload() async -> Data {
        var fields: [String: String] = [Self.announcePublicKeyField: identity.meshPublicKeyHex]
        if let nickname, !nickname.isEmpty { fields[Self.announceNicknameField] = nickname }
        if let signingHex = await groups.localSigningPublicKeyHex, !signingHex.isEmpty {
            fields[Self.announceSigningKeyField] = signingHex
        }
        return (try? JSONEncoder().encode(fields)) ?? Data()
    }

    // MARK: - Envelope codec

    /// The envelope JSON is what a Noise frame encrypts, so both ends of a session run this one
    /// codec. Sorted keys keep the bytes stable; `decodeEnvelope` answers nil for anything that is
    /// not our own JSON rather than guessing at a shape a stranger chose.
    nonisolated static func encode(_ envelope: PopopxMeshEnvelope) -> Data {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        return (try? encoder.encode(envelope)) ?? Data()
    }

    nonisolated static func decodeEnvelope(_ data: Data) -> PopopxMeshEnvelope? {
        try? JSONDecoder().decode(PopopxMeshEnvelope.self, from: data)
    }

    private func publish(_ event: PopopxMeshEvent) async {
        await hub.publish(event)
    }
}

extension PopopxMeshEngine: PopopxMeshOutbound {}

extension PopopxMeshEngine: PopopxMeshGroupOutbound {}

extension PopopxMeshEngine: PopopxBLETransportDelegate {
    public nonisolated func bleTransport(
        _ transport: any PopopxBLETransporting,
        didReceive data: Data,
        from linkID: UUID
    ) {
        Task { await self.receive(data: data, linkID: linkID) }
    }

    public nonisolated func bleTransport(
        _ transport: any PopopxBLETransporting,
        didUpdateState state: PopopxBluetoothState
    ) {
        Task { await self.radioChanged(state) }
    }

    public nonisolated func bleTransport(_ transport: any PopopxBLETransporting, didOpen link: PopopxBLELink) {
        Task { await self.linkOpened(link) }
    }

    public nonisolated func bleTransport(
        _ transport: any PopopxBLETransporting,
        didBecomeWritable link: PopopxBLELink
    ) {
        Task { await self.linkWritable(link) }
    }

    public nonisolated func bleTransport(
        _ transport: any PopopxBLETransporting,
        didClose linkID: UUID,
        error: (any Error)?
    ) {
        Task { await self.linkClosed(linkID, error: error) }
    }

    public nonisolated func bleTransport(
        _ transport: any PopopxBLETransporting,
        didFailToSend data: Data,
        to linkID: UUID,
        error: (any Error)?
    ) {
        Task { await self.writeFailed(data, linkID: linkID, error: error) }
    }

    private func radioChanged(_ state: PopopxBluetoothState) async {
        radioState = state
        await publish(.bluetoothState(state))
        guard !state.isUsable else { return }
        // A radio that died takes its sessions with it: the next start re-handshakes rather than
        // writing into a session CoreBluetooth has already forgotten.
        peersByHex.removeAll()
        meshHexByPeerID.removeAll()
        meshHexByLink.removeAll()
        responders.removeAll()
        // Held sends go with the sessions: a radio that has gone off cannot be blamed later for a
        // message the user was told was waiting, and a queue that outlives the switch is mesh state
        // the fuse rule says must not exist.
        pendingForward.removeAll()
        settleAllHandshakeWaiters()
    }

    private func linkOpened(_ link: PopopxBLELink) async {
        // Nothing is bound yet: a link becomes a peer's link when a packet names it.
        PopopxMeshLog.ble.debug(
            "🔗 link open link=\(link.linkID.uuidString, privacy: .public) mtu=\(link.negotiatedMTU, privacy: .public) central=\(link.isCentralRole, privacy: .public)"
        )
    }

    private func linkWritable(_ link: PopopxBLELink) async {
        // First, because everything below needs a peer already bound to this link and a link that has
        // just opened has bound nobody: a send held for want of a link is what names it.
        await flushPendingForwards()
        guard let meshHex = meshHexByLink[link.linkID] else { return }
        touch(meshPublicKeyHex: meshHex, hopCount: 0, linkID: link.linkID)
        guard let peer = peersByHex[meshHex] else { return }
        await publish(.peerAppeared(peer.peer))
    }

    /// Re-offers this device's held sends to the links that exist now.
    ///
    /// Drained first rather than iterated: a flush that finds nothing writable again puts its entries
    /// back into an empty queue instead of racing the list it is walking, and one newly writable link
    /// gets one pass rather than one pass per link. Order is kept oldest first, so what the user sent
    /// first is what a neighbour hears first.
    private func flushPendingForwards() async {
        guard !pendingForward.isEmpty else { return }
        let held = pendingForward.drain()
        PopopxMeshLog.route.notice(
            "🍃 re-offering \(held.count, privacy: .public) held send(s) to a writable link"
        )
        for entry in held {
            let peer = entry.peerMeshPublicKeyHex.flatMap { peersByHex[$0] }
            _ = await deliver(
                entry.packet,
                messageId: entry.messageID,
                peer: peer,
                origin: nil,
                queueWhenBlocked: true
            )
        }
    }

    private func linkClosed(_ linkID: UUID, error: (any Error)?) async {
        guard let meshHex = meshHexByLink.removeValue(forKey: linkID) else { return }
        peersByHex[meshHex]?.linkIDs.remove(linkID)
        guard var peer = peersByHex[meshHex] else { return }
        if peer.linkIDs.isEmpty {
            peer.isDirect = false
            peersByHex[meshHex] = peer
            // module 4 turns this into onBluetoothDeliveryFailed for everything still in flight.
            await publish(.peerDisappeared(peer.peerID))
        }
        PopopxMeshLog.ble.debug(
            "✂️ link \(linkID.uuidString.prefix(8), privacy: .public) closed: \(String(describing: error), privacy: .public)"
        )
    }

    private func writeFailed(_ data: Data, linkID: UUID, error: (any Error)?) async {
        // A broadcast has no recipient to name, and it used to be the case that nothing was reported
        // at all for one: the grey clock icon a user waits on stayed grey forever with no event behind
        // it. The peer is nil in that report, which is the truth rather than a substitute for it.
        guard let packet = PopopxMeshPacket.decode(data) else { return }
        let peer = packet.recipientPeerID
        let reason: PopopxMeshSendFailure
        if !radioState.isUsable {
            reason = .radioUnavailable(radioState)
        } else if error is PopopxBLETransportError {
            reason = .linkDropped
        } else {
            reason = .noLinkToPeer
        }
        PopopxMeshLog.ble.debug(
            "⚠️ write failed link=\(linkID.uuidString.prefix(8), privacy: .public) peer=\(String(describing: peer?.hex.prefix(8)), privacy: .public) reason=\(String(describing: reason), privacy: .public) error=\(String(describing: error), privacy: .public)"
        )
        await publish(.sendFailed(messageId: packet.packetID.popopxHex, peer: peer, reason: reason))
    }
}
