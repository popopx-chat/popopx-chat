//
//  PopopxMessageRouter.swift
//  PopopxMeshKit  —  module 5
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Seamless all-direction switching and SMP re-routing hub. One entry point for "send this text to this peer" that always picks
//  the channel that can carry it right now, and one exit for the two ways a channel can disappoint:
//  the public network does not answer inside `PopopxMeshConfig.smpAckTimeout` (3 s), or Bluetooth
//  reports `onBluetoothDeliveryFailed` after `bleAckTimeout` (5 s) without a BLE_ACK.
//
//  Scenario A (online → offline / weak-network downgrade): SMP is the default while `NetworkStateMonitor` says the path is
//  up. When the window runs out and the peer is reachable on the mesh, the same message goes out on
//  the mesh too — concurrently, never instead, because cancelling a live SMP send to go look at a
//  radio would lose a message that was already leaving the device.
//
//  Scenario B (Bluetooth → SMP): the same rules read the other way. Pre-send prediction skips Bluetooth when the peer left
//  range (`peerReachabilityTimeout`, 15 s) or the radio is off while this device is online and bound;
//  In-flight re-routing turns a delivery failure into an SMP re-send that keeps the original `messageId`;
//  and the pure-offline fallback parks what neither channel could take in `unacknowledgedMeshMessages` until
//  `flushPendingMessagesOnNetworkRestore()` runs on the restore edge.
//
//  Two invariants. `messageId` is minted once and never replaced — it is the only thing that makes a
//  parallel re-send and a re-route safe to look at twice, and the peer's single
//  `PopopxMeshDeduplicator` entry is what collapses both copies into one message. And nothing here
//  reaches the network on its own: the public channel goes through module 2's seam
//  (`PopopxSMPChatCore` refines `PopopxOfflineChatCore`), so the app target keeps the FFI and this
//  package keeps the rules.
//

import Foundation

// MARK: - The public door

/// One text message handed to the POPOPX SMP server. `messageId` is the global id the router minted
/// (or kept from the Bluetooth attempt that failed): the adapter must carry it verbatim into the
/// message it sends, so the peer sees one id across both channels.
public struct PopopxSMPSendRequest: Hashable, Sendable {
    public let messageId: String
    public let contactId: Int64
    public let text: String
    public let sentAt: Date

    public init(messageId: String, contactId: Int64, text: String, sentAt: Date = .now) {
        self.messageId = messageId
        self.contactId = contactId
        self.text = text
        self.sentAt = sentAt
    }
}

/// The local `sendTextOverSMP` call returned. This is explicitly **not** a remote server
/// acknowledgement: `acknowledgedAt` feeds `smp_local_settle_at`, and the core row's later
/// `.sndSent`/`.sndRcvd` status is what supplies `remote_server_ack_at`. Returning it is the only
/// positive answer the router accepts from the send call; the 3-second window measures this return.
public struct PopopxSMPAck: Hashable, Sendable {
    public let messageId: String
    public let contactId: Int64
    /// When the local send call returned (`smp_local_settle_at`), never a remote server ACK.
    public let acknowledgedAt: Date
    /// The row the host's own chat database now holds for this message, if the host can name it.
    ///
    /// One offline message and the SMP copy that replaced it are the same text under two unrelated
    /// ids: the mesh `messageId` this router minted, and the main database's `ChatItem` id. Without
    /// the second one the merged timeline cannot tell that the row it is about to add is already
    /// drawn, and the user sees the bubble twice after a restore. A host that leaves it nil gets the
    /// old behaviour, which is correct for a message the app never stored.
    public let appChatItemId: Int64?
    /// The id the SMP wire row actually carries (`CIMeta.itemSharedMsgId`), when the host can name it.
    /// The router's own `messageId` never travels in `ComposedMessage`; this is the id a near-field
    /// BLE companion must copy so the receiver's shared deduplicator can drop the later duplicate.
    public let sharedMsgId: String?

    public init(
        messageId: String,
        contactId: Int64,
        acknowledgedAt: Date = .now,
        appChatItemId: Int64? = nil,
        sharedMsgId: String? = nil
    ) {
        self.messageId = messageId
        self.contactId = contactId
        self.acknowledgedAt = acknowledgedAt
        self.appChatItemId = appChatItemId
        self.sharedMsgId = sharedMsgId
    }
}

/// What module 5 needs on top of module 2's seam, so the router's public channel is the *same* door the
/// offline pairing already uses rather than a second one the host has to wire twice.
///
/// The app's adapter implements this with the send path that already exists —
/// `apiSendMessages(type:id:scope:sendAsGroup:live:ttl:sign:composedMessages:)`
/// (`Shared/Model/POPOPXAPI.swift:577`) over `sendPOPOPXCmd` (`POPOPXChat/API.swift:121`) — and must not
/// block on anything the mesh owns: throwing is reported as "no ACK", which is what routes the
/// message elsewhere.
public protocol PopopxSMPChatCore: PopopxOfflineChatCore {
    /// Hands the message to the host's local SMP send path and returns when that call returns.
    /// Returning is a local settlement (`smp_local_settle_at`) — explicitly not a remote server
    /// acknowledgement — and the router's 3-second window waits on it. Throwing means no local
    /// settlement, and the router then falls back to the mesh or to `unacknowledgedMeshMessages`; it
    /// never retries on its own, because the chat core owns SMP's own retry queue.
    ///
    /// `onSharedMessageId` fires as soon as the core has minted the `itemSharedMsgId` that the SMP
    /// wire carries, before this call returns. The router launches the near-field BLE companion from
    /// that callback while the SMP request is still in flight instead of waiting for settlement or
    /// the 3-second deadline.
    func sendTextOverSMP(
        _ request: PopopxSMPSendRequest,
        onSharedMessageId: @escaping @Sendable (String) -> Void
    ) async throws -> PopopxSMPAck

    /// The restore-flush door: the same send as `sendTextOverSMP`, for a message the router kept in
    /// its offline queue rather than one the user just typed. The host may keep a recoverable
    /// failure silent (the router requeues the message and replays it on the next restore) instead
    /// of alerting the user — a flush is triggered by `NWPathMonitor`, so an alert here is the
    /// "Error sending message" popup a user gets for switching Airplane Mode off in the background.
    func flushTextOverSMP(
        _ request: PopopxSMPSendRequest,
        onSharedMessageId: @escaping @Sendable (String) -> Void
    ) async throws -> PopopxSMPAck

    /// Target SMP queue header for a bound contact, when the band has one cached. Nil keeps the mesh
    /// envelope free of a bridge attachment.
    func bridgeDeliveryHeader(forContactId contactId: Int64) async -> PopopxMeshSMPDeliveryHeader?

    /// Whether this contact's mesh traffic is locked to local links and must never carry a bridge
    /// attachment.
    func isLocalMeshOnly(contactId: Int64) async -> Bool

    /// Whether the anonymous Internet bridge switch is on. Off means no outbound envelope may carry
    /// a bridge attachment, and the mesh engine must not broadcast `.meshBridge`.
    func isAnonymousBridgeAllowed() async -> Bool

    /// Tells the far end which wire id the core minted for a message whose bridge carrier was sealed
    /// under `routerId`. Returns true when the binding frame was handed to the core.
    func sendRouterWireBinding(routerId: String, wireId: String, contactId: Int64) async -> Bool
}

public extension PopopxSMPChatCore {
    func sendTextOverSMP(_ request: PopopxSMPSendRequest) async throws -> PopopxSMPAck {
        try await sendTextOverSMP(request, onSharedMessageId: { _ in })
    }

    /// A host that does not tell a queue flush from an ordinary send gets the ordinary send.
    func flushTextOverSMP(
        _ request: PopopxSMPSendRequest,
        onSharedMessageId: @escaping @Sendable (String) -> Void
    ) async throws -> PopopxSMPAck {
        try await sendTextOverSMP(request, onSharedMessageId: onSharedMessageId)
    }

    func bridgeDeliveryHeader(forContactId contactId: Int64) async -> PopopxMeshSMPDeliveryHeader? { nil }
    func isLocalMeshOnly(contactId: Int64) async -> Bool { false }
    func isAnonymousBridgeAllowed() async -> Bool { true }
    func sendRouterWireBinding(routerId: String, wireId: String, contactId: Int64) async -> Bool { false }
}

// MARK: - Addresses

/// Who a message is for, in whichever id space the caller holds. The three spellings are the three
/// moments of a pairing: a mesh key alone (a neighbour no card was exchanged with), a temporary
/// `connId` (an offline `/_connect` that is not a contact yet), and a real `contactId` (the SMP
/// address). Module 6 turns the second into the third.
public enum PopopxRouteTarget: Hashable, Sendable, Codable {
    case contactId(Int64)
    case tempConnId(Int64)
    case meshPublicKeyHex(String)

    /// The SMP address, when there is one. Only a real contact can be reached over the public network
    /// — a pending connection has no server-side queue to write to yet.
    public var contactId: Int64? {
        if case let .contactId(id) = self { id } else { nil }
    }

    public var tempConnId: Int64? {
        if case let .tempConnId(id) = self { id } else { nil }
    }

    public var meshPublicKeyHex: String? {
        if case let .meshPublicKeyHex(hex) = self { hex } else { nil }
    }
}

/// A message the caller asked the router to deliver.
public struct PopopxOutboundMessage: Hashable, Sendable {
    public let messageId: String
    public let target: PopopxRouteTarget
    public let text: String
    public let sentAt: Date

    public init(messageId: String, target: PopopxRouteTarget, text: String, sentAt: Date = .now) {
        self.messageId = messageId
        self.target = target
        self.text = text
        self.sentAt = sentAt
    }

    /// The id every channel and every retry of this message keeps, spelled the way
    /// `PopopxMeshEngine` spells a control frame's id: a lower-case UUID string.
    public static func newMessageId() -> String {
        UUID().uuidString.lowercased()
    }
}

/// Why a message is sitting in `unacknowledgedMeshMessages`.
public enum PopopxQueueReason: String, Codable, Hashable, Sendable {
    /// Pure-offline fallback: no path, and nothing on the radio to take it either.
    case noNetwork
    /// The bound peer has not been heard of inside `peerReachabilityTimeout`, or our radio is off.
    case peerUnreachable
    /// SMP was chosen, no ACK came, and there was no mesh to add the copy to.
    case smpUnacknowledged
    /// The mesh refused the frame before it reached the radio.
    case meshRefused
    /// Still addressed to a temporary `connId`; flushable once module 6 upgrades that connection.
    case awaitingContactUpgrade
}

/// One entry of `unacknowledgedMeshMessages`. `messageId` is kept so a flush re-sends the very same
/// message rather than a new one: the peer's dedup is the only thing standing between a restore and a
/// duplicated conversation.
public struct PopopxPendingMeshMessage: Codable, Hashable, Sendable, Identifiable {
    public let messageId: String
    public let target: PopopxRouteTarget
    public let text: String
    public let peerMeshPublicKeyHex: String?
    public let queuedAt: Date
    public let reason: PopopxQueueReason
    /// The entry came from a bridge uplift whose carrier was sealed under the router id, so a later
    /// SMP flush must report the wire id the core mints against that router id.
    public let bridgedUplift: Bool?

    public var id: String { messageId }

    public init(
        messageId: String,
        target: PopopxRouteTarget,
        text: String,
        peerMeshPublicKeyHex: String?,
        queuedAt: Date = .now,
        reason: PopopxQueueReason,
        bridgedUplift: Bool? = nil
    ) {
        self.messageId = messageId
        self.target = target
        self.text = text
        self.peerMeshPublicKeyHex = peerMeshPublicKeyHex
        self.queuedAt = queuedAt
        self.reason = reason
        self.bridgedUplift = bridgedUplift
    }

    /// The same entry under a new address or reason — the id, the text and `queuedAt` never move.
    func relocated(to target: PopopxRouteTarget, reason: PopopxQueueReason? = nil) -> PopopxPendingMeshMessage {
        PopopxPendingMeshMessage(
            messageId: messageId,
            target: target,
            text: text,
            peerMeshPublicKeyHex: peerMeshPublicKeyHex,
            queuedAt: queuedAt,
            reason: reason ?? self.reason,
            bridgedUplift: bridgedUplift
        )
    }
}

/// The pre-send prediction's answer, kept in the decision so the UI can say *why* a channel was not used and a test
/// can assert the prediction instead of a timing accident.
public enum PopopxBluetoothPrediction: Hashable, Sendable {
    case reachable(peerMeshPublicKeyHex: String)
    /// The peer was bound and heard of, but has been silent longer than the reachability window.
    case peerOutOfRange(peerMeshPublicKeyHex: String)
    /// Our own radio is off, resetting or unauthorized.
    case radioUnavailable(PopopxBluetoothState)
    /// Nothing bound on the mesh side at all — a stranger, or a card that was never exchanged.
    case notBound

    /// The peer the prediction is about, whichever arm answered it.
    public var peerKey: String? {
        switch self {
        case let .reachable(hex), let .peerOutOfRange(hex): hex
        case .radioUnavailable, .notBound: nil
        }
    }
}

/// What the router actually did with one message.
public enum PopopxRouteOutcome: Hashable, Sendable {
    /// Scenario A, the normal case: the local `sendTextOverSMP` call returned inside the window.
    /// This is `smp_local_settle_at`, not a remote server acknowledgement; remote confirmation is
    /// tracked separately once the core row reaches `.sndSent` / `.sndRcvd`.
    case smpAcknowledged(contactId: Int64)
    /// Scenario A rule 1's tail: no SMP local settlement inside `smpAckTimeout` and the peer is reachable, so the same
    /// `messageId` went out on the mesh as well, concurrently.
    case smpUnacknowledgedMeshParallel(contactId: Int64, peerMeshPublicKeyHex: String)
    /// No SMP local settlement and no second channel to add. The attempt stays in flight; its later failure queues
    /// the message.
    case smpUnacknowledgedNoMesh(contactId: Int64)
    /// Bluetooth carried it, because there is no path (offline downgrade) or because pre-send prediction chose it.
    case meshSent(peerMeshPublicKeyHex: String)
    /// Offline and the recipient is past the direct range: the `PPXBRG1:` carrier was flooded to a live
    /// neighbour, so an online one may settle it on the public network. `replyBeacon` says whether the
    /// sealed return path rode along — without it the recipient's answer has nowhere to come back to.
    /// The message stays in the reconnect queue under the same id: a flood is never acknowledged, and
    /// the recipient dedups the id.
    case meshBridgeUplifted(recipientMeshPublicKeyHex: String, replyBeacon: Bool)
    /// Pure-offline fallback: the message is in `unacknowledgedMeshMessages`.
    case queuedOffline(PopopxQueueReason)
    /// Unbound stranger: no SMP address exists and nothing on the radio can take it, so nothing was sent.
    case refusedUnboundStranger(peerMeshPublicKeyHex: String?)
    /// This `messageId` is already being routed, or was already re-routed. The second request was
    /// ignored on purpose — that is what makes a retry idempotent.
    case duplicate(messageId: String)
    /// A failure callback named a message this router has no record of, so there is no text to
    /// re-send. Happens after a relaunch, whose in-flight attempts are gone.
    case nothingToReroute(messageId: String)
}

/// The whole answer for one send, including the prediction that shaped it.
public struct PopopxRoutedMessage: Hashable, Sendable {
    public let messageId: String
    public let target: PopopxRouteTarget
    public let outcome: PopopxRouteOutcome
    public let bluetooth: PopopxBluetoothPrediction?

    public init(
        messageId: String,
        target: PopopxRouteTarget,
        outcome: PopopxRouteOutcome,
        bluetooth: PopopxBluetoothPrediction? = nil
    ) {
        self.messageId = messageId
        self.target = target
        self.outcome = outcome
        self.bluetooth = bluetooth
    }
}

/// What one chat page's status bar should say right now. `unboundStranger` is the prompt's
/// Unbound-stranger notice and carries its wording verbatim in `displayText`.
public enum PopopxRoutingStatus: Hashable, Sendable {
    /// Public network is up; SMP is the default channel.
    case smpOnline
    /// Offline, Bluetooth up: the message goes over Mesh.
    case meshOnly(peerMeshPublicKeyHex: String?)
    /// Public network marginal (no ACK in 3 s), Mesh is re-sending concurrently.
    case dualChannel(peerMeshPublicKeyHex: String)
    /// Neither path works; the backlog message count.
    case queued(messageCount: Int)
    /// "Bluetooth has disconnected; no public card exchanged yet (move closer again to continue sending)"
    case unboundStranger
    /// `NWPathMonitor` has not reported yet — deliberately not guessed as "online".
    case pathUnknown

    /// A stable code for a view that switches instead of reading text, so a copy edit cannot break a
    /// binding.
    public var statusCode: String {
        switch self {
        case .smpOnline: "smpOnline"
        case .meshOnly: "meshOnly"
        case .dualChannel: "dualChannel"
        case .queued: "queued"
        case .unboundStranger: "unboundStranger"
        case .pathUnknown: "pathUnknown"
        }
    }

    /// nil for the statuses that need no banner, so an overlay can bind to this directly.
    public var displayText: String? {
        switch self {
        case .smpOnline:
            nil
        case .meshOnly:
            NSLocalizedString("The public network is unavailable — messages go over Bluetooth mesh", comment: "")
        case let .dualChannel(peer):
            String(format: NSLocalizedString("The public network is slow — also sending over Bluetooth mesh (%@)", comment: ""), String(peer.prefix(8)))
        case let .queued(count):
            String(format: NSLocalizedString("Neither Bluetooth nor the public network is available — %lld messages waiting to send", comment: ""), count)
        case .unboundStranger:
            PopopxMessageRouter.unboundStrangerStatusText
        case .pathUnknown:
            NSLocalizedString("Checking the public network status", comment: "")
        }
    }
}

/// How many things moved when module 6 upgraded a temporary connection.
public struct PopopxMigrationReport: Hashable, Sendable {
    public let movedQueuedMessages: Int
    public let movedOfflineRecords: Int

    public init(movedQueuedMessages: Int = 0, movedOfflineRecords: Int = 0) {
        self.movedQueuedMessages = movedQueuedMessages
        self.movedOfflineRecords = movedOfflineRecords
    }

    public var isEmpty: Bool { movedQueuedMessages == 0 && movedOfflineRecords == 0 }
}

/// One offline Bluetooth message the mesh delivered for a recipient that was still a pending
/// connection. `PopopxEventObserver` moves these to the real `contactId` when the upgrade lands.
///
/// The `messageId` here is an address, not a memory: the only thing that decides whether an id has
/// been seen before is `PopopxMeshDeduplicator`, which this router asks through `shouldDeliver`.
public struct PopopxMeshOfflineRecord: Codable, Hashable, Sendable, Identifiable {
    public let messageId: String
    public let target: PopopxRouteTarget
    public let peerMeshPublicKeyHex: String?
    public let text: String
    public let receivedAt: Date

    public var id: String { messageId }

    public init(
        messageId: String,
        target: PopopxRouteTarget,
        peerMeshPublicKeyHex: String?,
        text: String,
        receivedAt: Date = .now
    ) {
        self.messageId = messageId
        self.target = target
        self.peerMeshPublicKeyHex = peerMeshPublicKeyHex
        self.text = text
        self.receivedAt = receivedAt
    }

    func relocated(to target: PopopxRouteTarget) -> PopopxMeshOfflineRecord {
        PopopxMeshOfflineRecord(
            messageId: messageId,
            target: target,
            peerMeshPublicKeyHex: peerMeshPublicKeyHex,
            text: text,
            receivedAt: receivedAt
        )
    }
}

// MARK: - The Bluetooth seam this router reads

/// What module 5 needs from module 4: the pre-send prediction question, the radio state it is answered against, and the
/// failure sink in-flight re-routing installs itself into.
///
/// `BluetoothHealthMonitor` is the only production answer — see `PopopxBluetoothHealthJudge` — and the
/// protocol exists because the monitor's own state is written by CoreBluetooth callbacks and mesh
/// events that a unit test cannot raise. The router's routing rules are the thing under test here, so
/// the radio facts come in through a seam a fixture can hold, exactly like
/// `PopopxPathProviding` does for connectivity.
public protocol PopopxBluetoothJudging: Sendable {
    /// Our own radio, as module 4 sees it. `isUsable` false is the prompt's "Bluetooth off" case.
    var radioState: PopopxBluetoothState { get async }

    /// Whether the peer is still in Bluetooth range: heard from within `timeout`, which the router always takes from
    /// `PopopxMeshConfig.peerReachabilityTimeout` (15 s).
    func isPeerReachable(publicKey meshPublicKeyHex: String, timeout: TimeInterval) async -> Bool

    /// Installs the re-routing sink, or retracts it. `nil` must mean "no callback", the same contract
    /// module 4 documents.
    func setDeliveryFailureHandler(
        _ handler: (@Sendable (PopopxBluetoothDeliveryFailure) async -> Void)?
    ) async

    /// Installs the BLE_ACK sink, or retracts it. `at` is the moment this device observed the peer's
    /// `BLE_ACK:<messageId>`, which feeds `ble_peer_ack_at`.
    func setDeliveryConfirmationHandler(
        _ handler: (@Sendable (String, Date) async -> Void)?
    ) async

    /// Mesh public keys this device can vouch for, used to resolve a contact that was bound by
    /// `mesh_fp` alone (invite QR scanned before the first Bluetooth sighting): keys the radio
    /// currently hears, plus keys a face-to-face pairing verified even while the radio is silent.
    func observedMeshPublicKeyHexes() async -> [String]
}

public extension PopopxBluetoothJudging {
    func setDeliveryConfirmationHandler(_ handler: (@Sendable (String, Date) async -> Void)?) async {}
    func observedMeshPublicKeyHexes() async -> [String] { [] }
}

/// The production judge: module 4's `BluetoothHealthMonitor`, reached through the three calls that
/// already exist on it. Nothing here adds behaviour to the monitor — the module stays the only owner
/// of radio state, node sightings and the 5-second BLE_ACK guard. The verified-peers ledger answers
/// the one question the radio cannot when it is silent: which keys a pairing already proved.
public struct PopopxBluetoothHealthJudge: PopopxBluetoothJudging {
    private let monitor: BluetoothHealthMonitor
    private let verifiedPeers: PopopxMeshVerifiedPeersStore

    public init(
        monitor: BluetoothHealthMonitor = .shared,
        verifiedPeers: PopopxMeshVerifiedPeersStore = .shared
    ) {
        self.monitor = monitor
        self.verifiedPeers = verifiedPeers
    }

    public var radioState: PopopxBluetoothState {
        get async { await monitor.currentRadioState }
    }

    public func isPeerReachable(publicKey meshPublicKeyHex: String, timeout: TimeInterval) async -> Bool {
        // The monitor's own answer, synchronously inside its actor; `peerReachabilityTimeout` is the
        // default it uses for the same question, so the two cannot drift apart.
        await monitor.isPeerReachable(publicKey: meshPublicKeyHex, timeout: timeout)
    }

    public func setDeliveryFailureHandler(
        _ handler: (@Sendable (PopopxBluetoothDeliveryFailure) async -> Void)?
    ) async {
        await monitor.setDeliveryFailureHandler(handler)
    }

    public func setDeliveryConfirmationHandler(
        _ handler: (@Sendable (String, Date) async -> Void)?
    ) async {
        await monitor.setDeliveryConfirmationHandler(handler)
    }

    public func observedMeshPublicKeyHexes() async -> [String] {
        var hexes = await monitor.allNodes().compactMap(\.meshPublicKeyHex)
        var seen = Set(hexes)
        for hex in await verifiedPeers.all() where seen.insert(hex).inserted {
            hexes.append(hex)
        }
        return hexes
    }
}

// MARK: - The router

public actor PopopxMessageRouter {
    // No `shared`, like module 3: this type needs the app's chat core, which only the host target can
    // supply. The host builds one router, hands it to the send path and to module 6, and starts it with
    // the global fuse.

    /// Unbound-stranger notice, exactly as module 5 writes it. Reachable from `PopopxRoutingStatus
    /// .unboundStranger.displayText`, from the status stream and from the notification's `userInfo`,
    /// so no chat page has to rebuild the sentence.
    public static let unboundStrangerStatusText = NSLocalizedString("Not paired with this device yet — move closer and confirm pairing before sending.", comment: "")

    /// Posted whenever the routing status changes — including the card-upgraded notification module 6
    /// forwards. `userInfo` carries `statusCode`, and `statusText` only when there is something to
    /// show. No app-side `Notification.Name` carried this meaning before, so this package declares it.
    public static let statusNotification = Notification.Name("chat.popopx.mesh.routingStatus")

    public static let statusTextKey = "statusText"
    public static let statusCodeKey = "statusCode"

    /// The queue is a fuse box, not a mailbox: a device that never gets a network again must not grow
    /// an unbounded plaintext list of everything the user tried to send.
    public static let maxUnacknowledgedMessages = 256

    /// Live routing attempts, kept for the same bound. An attempt is dropped as soon as a channel is
    /// proven, so the cap only bites on a device that keeps failing.
    public static let maxTrackedAttempts = 512

    /// Send-pipeline timestamp rows kept in memory, oldest dropped first. The ledger is observational
    /// only and is never persisted.
    public static let maxTrackedSendPipelines = 512

    /// Offline messages remembered per recipient, for the module 6 migration. The "already delivered"
    /// question is answered by the deduplicator, not by this list.
    public static let maxOfflineRecords = 512

    /// Flushed mesh-id → `ChatItem` id pairs kept, oldest dropped first. It has to outlive the queue,
    /// because the pair is what tells the timeline that the offline row and the stored row are one
    /// message — but it may not grow with the whole chat history. Past this many, the oldest flushes
    /// forget their pairing, and an offline row that far back can be drawn next to its stored twin
    /// instead of being replaced by it.
    public static let maxTrackedFlushedAppItems = 1_024

    /// Everything the router knows about one peer's two identities: the SMP address if there is one,
    /// and the mesh key(s) that could carry the message instead.
    private struct Binding {
        let target: PopopxRouteTarget
        let contactId: Int64?
        let meshPublicKeyHexes: [String]

        func withContactId(_ contactId: Int64?) -> Binding {
            Binding(target: target, contactId: contactId, meshPublicKeyHexes: meshPublicKeyHexes)
        }
    }

    /// One message this router is still doing something about. Not a dedup ledger: it holds the text
    /// and which channels already took this id, so a retry can be refused and a re-send can be proven
    /// to have happened once.
    private struct Attempt {
        let messageId: String
        var target: PopopxRouteTarget
        let text: String
        let startedAt: Date
        var contactId: Int64?
        var peerMeshPublicKeyHex: String?
        var nearFieldPeerMeshPublicKeyHex: String?
        var sentOverMesh = false
        /// One near-field companion per message: set before its task is spawned so the early
        /// shared-id callback, the ACK/failure path and the 3-second deadline cannot race a second
        /// BLE copy.
        var nearFieldCompanionAttempted = false
        var nearFieldCompanionInFlight = false
        var reroutedOverSMP = false
        var queued = false
        /// The mesh carrier went out under the router's own message id (a bridge uplift), so the
        /// wire id the core mints later is a second key for the same carrier.
        var meshCopyRouterId = false
        /// Mesh attempts already spent waiting on a `BLE_ACK` that never came. Private to this router
        /// and never persisted: a retry is a radio decision, and a queue file that survived a
        /// relaunch holding a retry count would promise a re-send nobody armed a deadline for.
        var bleRetries = 0
    }

    /// One flush that landed in the host's own database: the id this router minted, and the row id the
    /// host stored under.
    struct FlushedAppItem: Codable, Hashable {
        var messageId: String
        var appChatItemId: Int64
    }

    private struct StoredQueue: Codable {
        var schemaVersion: Int
        var messages: [PopopxPendingMeshMessage]
        /// Optional so a queue file written before the pairing existed still decodes: an absent key is
        /// "no pairs known", not a corrupt file.
        var flushedAppItems: [FlushedAppItem]?
    }

    private struct StoredRecords: Codable {
        var schemaVersion: Int
        var records: [PopopxMeshOfflineRecord]
    }

    private let core: any PopopxSMPChatCore
    private let outbound: any PopopxMeshOutbound
    private let network: any PopopxConnectivitySource
    private let health: any PopopxBluetoothJudging
    private let store: IdentityMappingStore
    private let deduplicator: PopopxMeshDeduplicator
    private let sharedDeduplicator: PopopxSharedMessageDeduplicator
    private let config: PopopxMeshConfig
    private let clock: PopopxRoutingClock

    /// nil keeps the queue in memory only. The host passes `PopopxMeshPaths.unacknowledgedQueueURL()`
    /// so an offline backlog survives a relaunch in `Documents/popopx_mesh/` — never in the chat
    /// database, per the brief's rule 5.
    private let queueURL: URL?
    private let recordsURL: URL?

    /// Pure-offline fallback queue, the prompt's `unacknowledgedMeshMessages`: what neither channel could take.
    public internal(set) var unacknowledgedMeshMessages: [String: PopopxPendingMeshMessage] = [:]

    private var attempts: [String: Attempt] = [:]
    private var nearFieldCompanionTasks: [String: Task<Bool, Never>] = [:]
    private var deadlineTasks: [String: Task<Void, Never>] = [:]
    private var offlineRecords: [String: [PopopxMeshOfflineRecord]] = [:]
    private struct SMPSettlement: Sendable {
        let acked: Bool
        let sharedMsgId: String?
    }

    private var smpWaiters: [String: [CheckedContinuation<SMPSettlement, Never>]] = [:]
    private var settledAcks: [String: SMPSettlement] = [:]
    private var awaitingSMP: Set<String> = []
    private var lastStatusPath: PopopxNetworkPath?
    /// The last verdict the composer's poll got from `bridgeUplinkAvailable` (reason plus the
    /// diagnostic counts behind it), so an island that cannot leave names its blocker once instead of
    /// every five seconds, and names it again whenever the reading changes.
    private var lastBridgeUplinkVerdict: String?
    private var status: PopopxRoutingStatus = .pathUnknown
    private var statusSubscriptions: [UUID: AsyncStream<PopopxRoutingStatus>.Continuation] = [:]
    private var observationTask: Task<Void, Never>?
    private var inFlightFlush: Task<Int, Never>?
    /// Set when a network-restore flush was due while the chat store was not ready (app backgrounded,
    /// DB closed, or mid-activation). `resumeQueueFlushIfNeeded()` drains it once the store reopens.
    public internal(set) var needsResumeFlush = false
    /// Whether the host's chat store can take an SMP send right now. A restore edge or a flush that
    /// arrives while this is false is deferred (`needsResumeFlush`) instead of calling the core —
    /// the store is closed then, and the send used to fail with `withTransaction: database closed`.
    private let canFlushOutboundQueue: @Sendable () -> Bool

    /// The host's optimistic-send ledger, so a send that has no database row yet can still be seen and
    /// updated by the routing layer. nil keeps the router free of it, which is what the test fakes use.
    private let optimisticOutbox: PopopxMeshOptimisticOutbox?

    /// The mesh event fan-out this router listens to for `bridged_ack` relay receipts. nil means the
    /// router runs without the bus and the host delivers receipts by calling `recordBridgedAck`.
    private let eventHub: PopopxMeshEventHub?
    private var eventTask: Task<Void, Never>?
    /// Keeps the relay's `PPXBRG1_ACK:` reverse carrier alive across a transient BLE ack timeout:
    /// the id is a reverse-carrier `ack-…` the router never journaled, so its failure re-sends the
    /// same frame instead of reporting "nothing to re-route". nil leaves the router's old behaviour.
    private let bridgeAckRetrier: PopopxMeshBridgeAckRetrier?
    /// Fired after the optimistic ledger has moved forward, so the host can repaint the bubble in
    /// place. The ledger is already written when this runs.
    private let onOptimisticPhase: (@Sendable (String, PopopxMeshOptimisticPhase) -> Void)?

    /// Ruling 1: the mesh `messageId` → main-database `ChatItem` id pairs, for the messages this router
    /// flushed over SMP. The merged timeline needs them because the two ids name one message, and the
    /// offline row is the only copy that carries the mesh id.
    private var appChatItemIDs: [String: Int64] = [:]

    /// The same pairs oldest first, and the reason the cap can mean "drop the oldest": a dictionary's
    /// iteration order is not its insertion order, so `appChatItemIDs` alone cannot say which pairing
    /// is stale.
    private var flushedAppItems: [FlushedAppItem] = []

    /// Bounded observational ledger for the three acknowledgement layers, keyed by wire id
    /// (`itemSharedMsgId` when the host minted one, else the router's message id).
    private var sendPipelines: [String: PopopxSendPipelineFields] = [:]
    private var sendPipelineOrder: [String] = []

    public init(
        core: any PopopxSMPChatCore,
        outbound: any PopopxMeshOutbound = PopopxMeshEngine.shared,
        network: any PopopxConnectivitySource = NetworkStateMonitor.shared,
        health: any PopopxBluetoothJudging = PopopxBluetoothHealthJudge(),
        store: IdentityMappingStore = .shared,
        deduplicator: PopopxMeshDeduplicator = PopopxMeshDeduplicator(),
        sharedDeduplicator: PopopxSharedMessageDeduplicator = .shared,
        config: PopopxMeshConfig = .default,
        clock: PopopxRoutingClock = .wall,
        queueURL: URL? = nil,
        recordsURL: URL? = nil,
        optimisticOutbox: PopopxMeshOptimisticOutbox? = nil,
        eventHub: PopopxMeshEventHub? = nil,
        onOptimisticPhase: (@Sendable (String, PopopxMeshOptimisticPhase) -> Void)? = nil,
        canFlushOutboundQueue: @escaping @Sendable () -> Bool = { true },
        bridgeAckRetrier: PopopxMeshBridgeAckRetrier? = nil
    ) {
        self.core = core
        self.outbound = outbound
        self.network = network
        self.health = health
        self.store = store
        self.deduplicator = deduplicator
        self.sharedDeduplicator = sharedDeduplicator
        self.config = config
        self.clock = clock
        self.queueURL = queueURL
        self.recordsURL = recordsURL
        self.canFlushOutboundQueue = canFlushOutboundQueue
        self.optimisticOutbox = optimisticOutbox
        self.eventHub = eventHub
        self.onOptimisticPhase = onOptimisticPhase
        self.bridgeAckRetrier = bridgeAckRetrier
    }

    // MARK: - Lifecycle

    /// Subscribes to connectivity (starting the shared `NetworkStateMonitor` if nothing else has),
    /// installs itself as module 4's delivery-failure sink, and takes back whatever the last run left on
    /// disk. Idempotent.
    public func start() async {
        loadQueueFromDisk()
        loadRecordsFromDisk()
        await installBluetoothFailureHandler()
        await installBluetoothDeliveryConfirmationHandler()
        if eventTask == nil, let eventHub {
            let events = await eventHub.subscribe()
            eventTask = Task { [weak self] in
                for await event in events {
                    if Task.isCancelled { break }
                    await self?.handleMeshEvent(event)
                }
                // The stream ended by itself (the hub went away or the subscription finished); forget
                // the handle so a later `start()` can subscribe again, but never clear a newer task's.
                if !Task.isCancelled { await self?.clearEventHandle() }
            }
        }
        await network.start()
        guard observationTask == nil else { return }
        let stream = await network.pathChanges()
        observationTask = Task { [weak self] in
            for await path in stream {
                if Task.isCancelled { break }
                await self?.networkChanged(path)
            }
            // The stream ended by itself — `NetworkStateMonitor.stop()` finished it when the global
            // fuse went off. Forget the handle so a later `start()` can subscribe again; a cancelled
            // task must not clear the handle of a newer subscription.
            if !Task.isCancelled { await self?.clearObservationHandle() }
        }
        PopopxMeshLog.route.notice(
            "▶️ router up, queued=\(self.unacknowledgedMeshMessages.count, privacy: .public)"
        )
    }

    /// Stops the pipeline and retracts every timer this router owns. It deliberately does **not**
    /// cancel SMP sends already handed to the chat core: killing a user's in-flight public send would
    /// break the zero-breakage red line, and the message is already on its way.
    public func stop() async {
        observationTask?.cancel()
        observationTask = nil
        eventTask?.cancel()
        eventTask = nil
        lastStatusPath = nil
        cancelAllDeadlines()
        drainSMPWaiters()
        let live = statusSubscriptions.values
        for continuation in live { continuation.finish() }
        statusSubscriptions.removeAll()
        await health.setDeliveryFailureHandler(nil)
        await health.setDeliveryConfirmationHandler(nil)
        PopopxMeshLog.route.notice(
            "⏹ router down, queued=\(self.unacknowledgedMeshMessages.count, privacy: .public)"
        )
    }

    /// True while any connectivity subscription is live — the fuse's measurement.
    public var isObservingNetwork: Bool { observationTask != nil }

    /// How many ACK deadlines are still armed. Must be 0 after `stop()`: a router the app has torn
    /// down may not keep waking a timer, and a timer that keeps the router alive keeps the whole
    /// mesh graph alive with it.
    public var outstandingTimerCount: Int { deadlineTasks.count }

    /// How many status streams are live. Must be 0 after `stop()`: a banner view that went away
    /// cannot be the reason a router is still retained.
    public var statusSubscriptionCount: Int { statusSubscriptions.count }

    /// How many messages have a live routing attempt, i.e. what a duplicate id is measured against.
    public var trackedAttemptCount: Int { attempts.count }

    /// How many send-pipeline rows the observational ledger holds.
    public var trackedSendPipelineCount: Int { sendPipelines.count }

    // MARK: - The one entry point

    /// Scenario A and scenario B in the order the prompt writes them: online means SMP; no SMP local settlement in time
    /// means Bluetooth in parallel; Bluetooth being the only way means the mesh; neither means the
    /// queue — unless there is no public card behind the peer at all, which is the stranger refusal.
    ///
    /// The optimistic-send ledger is updated with the verdict the moment routing settles, so a bubble the
    /// host put on screen at tap time moves from "waiting to send" to "sent over the radio" without ever
    /// becoming a second row.
    @discardableResult
    public func send(_ message: PopopxOutboundMessage) async -> PopopxRoutedMessage {
        let routed = await route(message)
        noteOptimisticOutflow(of: routed)
        return routed
    }

    private func route(_ message: PopopxOutboundMessage) async -> PopopxRoutedMessage {
        // Reserved before the first suspension, so a second call with the same id — the peer's retry,
        // or our own re-route racing it — cannot put one message on two more channels.
        guard attempts[message.messageId] == nil else {
            return PopopxRoutedMessage(
                messageId: message.messageId,
                target: message.target,
                outcome: .duplicate(messageId: message.messageId)
            )
        }
        let now = clock.date()
        trimAttemptsIfNeeded(now: now)
        attempts[message.messageId] = Attempt(
            messageId: message.messageId,
            target: message.target,
            text: message.text,
            startedAt: now,
            contactId: message.target.contactId
        )

        let binding = await resolveBinding(for: message.target)
        let prediction = await predictBluetooth(for: binding)

        if await isConnected(), let contactId = binding.contactId {
            // Scenario A rule 1: when online, default to POPOPX SMP.
            return await routeOverSMP(
                messageId: message.messageId,
                contactId: contactId,
                text: message.text,
                binding: binding,
                prediction: prediction,
                // Only after 3 s without an ACK is a concurrent Bluetooth re-send allowed.
                allowParallelMesh: true
            )
        }
        // Offline, or no SMP address to write to: the mesh is the only candidate (offline downgrade).
        if case let .reachable(peerMeshPublicKeyHex) = prediction,
           let outcome = await sendOverMesh(
                messageId: message.messageId,
                text: message.text,
                peerMeshPublicKeyHex: peerMeshPublicKeyHex,
                contactId: binding.contactId
           ) {
            publishStatus(for: outcome)
            return PopopxRoutedMessage(
                messageId: message.messageId,
                target: message.target,
                outcome: outcome,
                bluetooth: prediction
            )
        }
        // Past the direct range, but a neighbour is close enough to take the carrier and an online one
        // can settle it on the public network. Skipping this parks the message in a queue nothing can
        // flush until this phone's own internet returns — which is the silence the reverse bridge exists
        // to break.
        if case .peerOutOfRange = prediction,
           let outcome = await sendBridgeUplift(messageId: message.messageId, binding: binding) {
            publishStatus(for: outcome)
            return PopopxRoutedMessage(
                messageId: message.messageId,
                target: message.target,
                outcome: outcome,
                bluetooth: prediction
            )
        }
        return await parkOrRefuse(messageId: message.messageId, binding: binding, prediction: prediction)
    }

    /// Convenience for the app's own send sites, which hold a `contactId` and no id at all.
    @discardableResult
    public func sendText(_ text: String, toContactId contactId: Int64) async -> PopopxRoutedMessage {
        await send(
            PopopxOutboundMessage(
                messageId: PopopxOutboundMessage.newMessageId(),
                target: .contactId(contactId),
                text: text
            )
        )
    }

    // MARK: - Optimistic send ledger

    /// Records what a channel did with a message the host already drew. A direct Bluetooth send
    /// advances the entry to `sent` (single tick); a bridge uplink stays `queued` until a relay's
    /// `bridged_ack` confirms the handoff, and a message with no carrier either stays `queued`; a
    /// refusal takes the bubble back out, because nothing will ever send those bytes.
    private func noteOptimisticOutflow(of routed: PopopxRoutedMessage) {
        guard optimisticOutbox != nil else { return }
        switch routed.outcome {
        case .queuedOffline:
            noteOptimisticPhase(.queued, messageId: routed.messageId)
        case .meshSent, .smpUnacknowledgedMeshParallel:
            noteOptimisticPhase(.sent, messageId: routed.messageId)
        case .meshBridgeUplifted, .smpUnacknowledgedNoMesh:
            break
        case .smpAcknowledged:
            // The host's send already stored the row; the optimistic one is retired with it.
            dropOptimisticEntry(messageId: routed.messageId)
        case .refusedUnboundStranger:
            dropOptimisticEntry(messageId: routed.messageId)
        case .duplicate, .nothingToReroute:
            break
        }
    }

    /// Writes one forward-only phase to the ledger and tells the host to repaint, but only when the
    /// entry actually moved: a repeated signal is not a second repaint.
    @discardableResult
    private func noteOptimisticPhase(_ phase: PopopxMeshOptimisticPhase, messageId: String) -> Bool {
        guard let optimisticOutbox else { return false }
        let nowMs = PopopxMeshReverseClock.millis(clock.date())
        let advanced = (try? optimisticOutbox.note(phase, messageId: messageId, nowMs: nowMs)) ?? false
        guard advanced else { return false }
        onOptimisticPhase?(messageId, phase)
        return true
    }

    /// The database took the message over, so the optimistic row is no longer the only copy of it.
    private func dropOptimisticEntry(messageId: String) {
        guard let optimisticOutbox else { return }
        _ = try? optimisticOutbox.remove(messageId: messageId)
    }

    // MARK: - Bluetooth handoff and end-to-end receipts

    private func handleMeshEvent(_ event: PopopxMeshEvent) async {
        switch event {
        case let .bridgedAck(ack):
            _ = recordBridgedAck(ack)
        case let .inbound(inbound):
            guard case let .text(text) = inbound.body else { return }
            _ = recordBridgeDeliveryReceipt(text: text)
        default:
            break
        }
    }

    /// The far end's end-to-end receipt for a bridge-uplifted send (`PPXBRG1_ACK:`), handed back by
    /// the bridge node over Bluetooth. The frame carries only the original message id; the ledger
    /// moves `sent` → `delivered` (double tick) and the host repaints the row in place.
    @discardableResult
    public func recordBridgeDeliveryReceipt(text: String) -> Bool {
        guard text.hasPrefix(PopopxMeshBridgeDeliveryAck.wirePrefix) else { return false }
        guard let ack = PopopxMeshBridgeDeliveryAck.decode(text) else {
            PopopxMeshLog.route.warning(
                "🛰 route=PPXBRG1_ACK decode_failed bytes=\(text.utf8.count, privacy: .public)"
            )
            return false
        }
        let advanced = recordRemoteDeliveryReceipt(messageId: ack.ackedMessageId)
        PopopxMeshLog.route.notice(
            "🛰 route=PPXBRG1_ACK acked_id=\(ack.ackedMessageId.prefix(8), privacy: .public) advanced=\(advanced ? 1 : 0, privacy: .public)"
        )
        return advanced
    }

    /// A reverse reply (`PPXREV1:`) from the far end proves the conversation is live end to end:
    /// every earlier outbound send for that friend still on the single tick was received before the
    /// reply was written, so it moves to `delivered` too. Later and queued sends stay untouched.
    @discardableResult
    public func recordReverseReplyDelivery(contactId: Int64, upToMs: Int64) -> Int {
        guard let optimisticOutbox else { return 0 }
        let nowMs = PopopxMeshReverseClock.millis(clock.date())
        let entries = (try? optimisticOutbox.entries(contactId: contactId, nowMs: nowMs)) ?? []
        var advanced = 0
        for entry in entries where entry.phase == .sent && entry.createdAtMs < upToMs {
            if markOptimisticDelivered(messageId: entry.messageId, source: "reverse_reply") {
                advanced += 1
            }
        }
        return advanced
    }

    /// A bridge node's answer to a bridge-uplifted send. Acceptance is the relay's receipt for the
    /// Bluetooth handoff: the relay already holds the message for SMP, so the pending retry entry is
    /// dropped (a later restore must not send a second copy) and the optimistic ledger moves to
    /// `sent`. A refusal leaves both in place: the restore flush still has to deliver the message.
    @discardableResult
    public func recordBridgedAck(_ ack: PopopxMeshBridgedAck) -> Bool {
        let trimmed = ack.messageId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return false }
        guard ack.accepted else {
            PopopxMeshLog.route.notice(
                "🛰 route=bridged_ack refused id=\(trimmed.prefix(8), privacy: .public) reason=\(ack.reason ?? "-", privacy: .public)"
            )
            return false
        }
        var cleared = false
        if unacknowledgedMeshMessages.removeValue(forKey: trimmed) != nil {
            persistQueue()
            cleared = true
        }
        if attempts[trimmed] != nil {
            attempts[trimmed]?.queued = false
        }
        let advanced = noteOptimisticPhase(.sent, messageId: trimmed)
        if advanced {
            PopopxMeshLog.route.notice(
                "🛰 route=bridged_ack accepted id=\(trimmed.prefix(8), privacy: .public) queued_cleared=\(cleared ? 1 : 0, privacy: .public)"
            )
        }
        return cleared || advanced
    }

    /// The far end's end-to-end receipt (`PPXREV1_ACK`), relayed back over Bluetooth or the public
    /// network. The host may hand over the wire id (the shared message id); the pipeline row maps it
    /// back to the router id the ledger was keyed under.
    @discardableResult
    public func recordRemoteDeliveryReceipt(messageId: String) -> Bool {
        let trimmed = messageId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return false }
        return markOptimisticDelivered(
            messageId: resolvedRouterId(forWireId: trimmed),
            source: "remote_receipt"
        )
    }

    @discardableResult
    private func markOptimisticDelivered(messageId: String, source: String) -> Bool {
        let trimmed = messageId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return false }
        var cleared = false
        if unacknowledgedMeshMessages.removeValue(forKey: trimmed) != nil {
            persistQueue()
            cleared = true
        }
        if attempts[trimmed] != nil {
            attempts[trimmed]?.queued = false
        }
        let advanced = noteOptimisticPhase(.delivered, messageId: trimmed)
        if advanced {
            PopopxMeshLog.route.notice(
                "✅✅ delivered source=\(source, privacy: .public) id=\(trimmed.prefix(8), privacy: .public) queued_cleared=\(cleared ? 1 : 0, privacy: .public)"
            )
        }
        return cleared || advanced
    }

    private func resolvedRouterId(forWireId wireId: String) -> String {
        if let routerId = sendPipelines[wireId]?.routerId?.trimmingCharacters(in: .whitespacesAndNewlines),
           !routerId.isEmpty {
            return routerId
        }
        return wireId
    }

    // MARK: - Scenario B in-flight: the delivery-failure callback

    /// Module 4's `onBluetoothDeliveryFailed(messageId:peerMeshKey:)`.
    ///
    /// The network is checked the moment this is called: online and bound means the very same
    /// `messageId` goes out over SMP — it is never replaced, because a new id would show the message
    /// twice. Offline means `unacknowledgedMeshMessages`. An id this router never journaled means
    /// nothing to re-send.
    @discardableResult
    public func onBluetoothDeliveryFailed(messageId: String, peerMeshKey: String?) async -> PopopxRouteOutcome {
        guard var attempt = attempts[messageId] else {
            if let bridgeAckRetrier, await bridgeAckRetrier.deliveryFailed(messageId: messageId) {
                return .nothingToReroute(messageId: messageId)
            }
            PopopxMeshLog.route.warning(
                "🤷 delivery failure for an id this router never journaled=\(messageId.prefix(8), privacy: .public)"
            )
            return .nothingToReroute(messageId: messageId)
        }
        guard !attempt.reroutedOverSMP else {
            // The second failure of the same id, from a relay that re-flooded the frame: the SMP copy
            // is already on its way.
            PopopxMeshLog.route.info(
                "⏭ second failure for id=\(messageId.prefix(8), privacy: .public) — SMP re-send already issued"
            )
            return .duplicate(messageId: messageId)
        }
        if attempt.peerMeshPublicKeyHex == nil { attempt.peerMeshPublicKeyHex = peerMeshKey }
        attempts[messageId] = attempt

        // Module 4's deadline says the peer did not answer. It does not say the frame was never
        // sent, and it cannot: handing a frame to CoreBluetooth is not delivering it. So before this
        // id is handed to SMP — which needs a network, a bound contact, and a second copy of a
        // message the mesh may still be carrying — the same envelope goes back on the radio, up to
        // `meshDeliveryRetries` times. The id is never replaced, for the reason the SMP path below
        // already gives: a new id would show the message twice.
        //
        // Two conditions make a retry worth starting. Our own radio has to be up: module 4 reports
        // `.radioUnavailable` when it is not, and a retry into a dead radio spends budget and cannot
        // land. And the peer has to still be on the mesh list, because the commonest reason a frame
        // never gets an ACK is a link that was still negotiating when it was attempted — which is a
        // link that exists a few seconds later, provided the neighbour is still being heard of.
        if attempt.bleRetries < config.meshDeliveryRetries,
           let peerKey = attempt.peerMeshPublicKeyHex,
           await health.radioState.isUsable,
           await health.isPeerReachable(publicKey: peerKey, timeout: config.peerReachabilityTimeout) {
            attempt.bleRetries += 1
            attempts[messageId] = attempt
            if let outcome = await sendOverMesh(
                messageId: messageId,
                text: attempt.text,
                peerMeshPublicKeyHex: peerKey,
                contactId: attempt.contactId
            ) {
                let spent = attempt.bleRetries
                let ceiling = config.meshDeliveryRetries
                PopopxMeshLog.route.notice(
                    "🔁 mesh retry \(spent, privacy: .public)/\(ceiling, privacy: .public) id=\(messageId.prefix(8), privacy: .public)"
                )
                publishStatus(for: outcome)
                return outcome
            }
            // The radio refused the frame outright rather than losing it: no ACK deadline was armed,
            // so waiting another five seconds for one would be waiting for nothing. Fall through with
            // the attempt spent.
        }

        let binding = await resolveBinding(for: attempt.target)
        var contactId = binding.contactId
        if contactId == nil, let peerMeshPublicKeyHex = peerMeshKey {
            // The failure callback only knows the mesh key; module 1 turns it into the SMP address.
            contactId = await store.resolveContactId(forMeshPublicKeyHex: peerMeshPublicKeyHex)
        }
        let online = await isConnected()

        guard online else {
            // Bluetooth unreachable and this device offline too → pending-send queue, with the id kept.
            let parked = await parkOrRefuse(
                messageId: messageId,
                binding: binding.withContactId(contactId),
                prediction: .radioUnavailable(await health.radioState)
            )
            return parked.outcome
        }
        guard let resolvedContactId = contactId else {
            // Unbound stranger: online, but no public card to re-send behind.
            let refused: PopopxRouteOutcome = .refusedUnboundStranger(peerMeshPublicKeyHex: attempt.peerMeshPublicKeyHex)
            publishStatus(for: refused)
            return refused
        }
        attempt.reroutedOverSMP = true
        attempts[messageId] = attempt
        unacknowledgedMeshMessages[messageId] = nil
        PopopxMeshLog.route.notice(
            "🔁 re-routing id=\(messageId.prefix(8), privacy: .public) over SMP, id kept"
        )
        return await routeOverSMP(
            messageId: messageId,
            contactId: resolvedContactId,
            text: attempt.text,
            binding: binding.withContactId(resolvedContactId),
            prediction: .notBound,
            // This *is* the re-send: there is no second channel to add underneath it.
            allowParallelMesh: false
        ).outcome
    }

    /// The same callback in the value module 4 actually produces.
    @discardableResult
    public func onBluetoothDeliveryFailed(_ failure: PopopxBluetoothDeliveryFailure) async -> PopopxRouteOutcome {
        if failure.reason == .ackTimeout, let peerMeshKey = failure.peerMeshPublicKeyHex {
            // Let the engine judge: two timeouts in a row on a session still on the books is a
            // peer that lost its half of the tunnel (cold restart), and only a fresh msg1 fixes it.
            await outbound.noteDeliveryAckTimeout(peerMeshPublicKeyHex: peerMeshKey)
        }
        return await onBluetoothDeliveryFailed(messageId: failure.messageId, peerMeshKey: failure.peerMeshPublicKeyHex)
    }

    /// Installs the router as module 4's failure sink. `start()` does it; a host that would rather wire
    /// the two by hand can call this instead.
    public func installBluetoothFailureHandler() async {
        await health.setDeliveryFailureHandler { [weak self] failure in
            guard let self else { return }
            _ = await self.onBluetoothDeliveryFailed(failure)
        }
    }

    /// Installs the router as module 4's BLE_ACK sink. `start()` calls it; the callback records
    /// `ble_peer_ack_at` for the message id the peer acknowledged.
    public func installBluetoothDeliveryConfirmationHandler() async {
        await health.setDeliveryConfirmationHandler { [weak self] messageId, at in
            guard let self else { return }
            _ = await self.recordBLEPeerAck(wireId: messageId, at: at)
        }
    }

    // MARK: - Send pipeline observation

    /// The observational row for one wire id, or nil when the router never saw a pipeline stage for
    /// it. The row is bounded and in-memory; it is never written to the offline queue.
    public func sendPipelineFields(forWireId wireId: String) -> PopopxSendPipelineFields? {
        let trimmed = wireId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        return sendPipelines[trimmed]
    }

    /// Records the independent remote confirmation from the host's core row (`.sndSent` / `.sndRcvd`).
    /// Only ids this router is already observing are recorded, so ordinary direct traffic does not
    /// grow the ledger. The first observation wins.
    @discardableResult
    public func recordRemoteServerAck(
        wireId: String?,
        appChatItemId: Int64? = nil,
        at: Date? = nil
    ) -> Bool {
        guard let resolved = resolvedPipelineWireId(wireId: wireId, appChatItemId: appChatItemId),
              var fields = sendPipelines[resolved],
              fields.remoteServerAckAt == nil else { return false }
        let observedAt = at ?? clock.date()
        fields.remoteServerAckAt = observedAt
        sendPipelines[resolved] = fields
        let rowDetail = appChatItemId.map(String.init) ?? PopopxSendPipelineLog.missingValue
        PopopxMeshLog.route.notice(
            "\(fields.line(stage: .remoteServerAck, detail: "app_item=\(rowDetail) remote_source=core_row_sndSent_or_sndRcvd"), privacy: .public)"
        )
        return true
    }

    /// Records the peer's `BLE_ACK:<wire_id>` arrival from module 4. The first observation wins.
    /// The direct-link ACK is also the end-to-end receipt for the send, so the optimistic ledger
    /// advances to `delivered` (double tick) and any lingering queue entry is dropped.
    @discardableResult
    public func recordBLEPeerAck(wireId: String, at: Date? = nil) async -> Bool {
        let trimmed = wireId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return false }
        if let bridgeAckRetrier {
            await bridgeAckRetrier.acknowledged(messageId: trimmed)
        }
        var fields = ensureSendPipeline(wireId: trimmed)
        var recorded = false
        if fields.blePeerAckAt == nil {
            let observedAt = at ?? clock.date()
            fields.blePeerAckAt = observedAt
            sendPipelines[trimmed] = fields
            PopopxMeshLog.route.notice(
                "\(fields.line(stage: .blePeerAck, detail: "ack_source=BLE_ACK_control_frame"), privacy: .public)"
            )
            recorded = true
        }
        let delivered = markOptimisticDelivered(
            messageId: resolvedRouterId(forWireId: trimmed),
            source: "ble_peer_ack"
        )
        return recorded || delivered
    }

    @discardableResult
    private func recordEarlyBLE(
        wireId: String,
        routerId: String,
        peerMeshPublicKeyHex: String,
        at: Date
    ) -> PopopxSendPipelineFields {
        let fields = updateSendPipeline(wireId: wireId, routerId: routerId, earlyBLEAt: at)
        PopopxMeshLog.route.notice(
            "\(fields.line(stage: .earlyBLE, detail: "peer=\(peerMeshPublicKeyHex.prefix(8)) shared=1 while_smp_in_flight=1"), privacy: .public)"
        )
        return fields
    }

    private func resolvedPipelineWireId(wireId: String?, appChatItemId: Int64?) -> String? {
        if let wireId {
            let trimmed = wireId.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty { return trimmed }
        }
        guard let appChatItemId else { return nil }
        return appChatItemIDs
            .filter { $0.value == appChatItemId && sendPipelines[$0.key] != nil }
            .map(\.key)
            .sorted()
            .first
    }

    private func ensureSendPipeline(wireId: String) -> PopopxSendPipelineFields {
        if let existing = sendPipelines[wireId] { return existing }
        let fresh = PopopxSendPipelineFields(wireId: wireId)
        sendPipelines[wireId] = fresh
        sendPipelineOrder.append(wireId)
        trimSendPipelinesIfNeeded()
        return fresh
    }

    @discardableResult
    private func updateSendPipeline(
        wireId: String,
        routerId: String? = nil,
        earlyBLEAt: Date? = nil,
        smpLocalSettleAt: Date? = nil
    ) -> PopopxSendPipelineFields {
        var fields = ensureSendPipeline(wireId: wireId)
        if let routerId, !routerId.isEmpty { fields.routerId = routerId }
        if let earlyBLEAt { fields.earlyBLEAt = earlyBLEAt }
        if let smpLocalSettleAt { fields.smpLocalSettleAt = smpLocalSettleAt }
        sendPipelines[wireId] = fields
        return fields
    }

    private func trimSendPipelinesIfNeeded() {
        while sendPipelineOrder.count > Self.maxTrackedSendPipelines, let oldest = sendPipelineOrder.first {
            sendPipelineOrder.removeFirst()
            sendPipelines[oldest] = nil
        }
    }

    // MARK: - Scenario B pure-offline fallback / network-restore flush

    /// Every queued message goes out over SMP with the id it was queued under.
    ///
    /// `start()`'s own connectivity subscription calls this on the restore edge, and the host may pull
    /// it after the user turns the mesh back on. A message still addressed to a temporary `connId`
    /// stays queued — it has no SMP address until module 6 upgrades that connection — and a message whose
    /// send failed again goes back with its original `queuedAt`, so the order the user typed in is the
    /// order a restore replays.
    ///
    /// Returns how many messages the public network actually took.
    @discardableResult
    public func flushPendingMessagesOnNetworkRestore() async -> Int {
        guard canFlushOutboundQueue() else {
            deferQueueFlushUntilChatResumes()
            return 0
        }
        needsResumeFlush = false
        if let inFlight = inFlightFlush {
            // `start()`'s restore-edge subscription gets here first on a real device, so this call
            // usually arrives while a flush is running. Joining that run is the only honest answer:
            // returning 0 claimed nothing was flushed while the queue was being handed to SMP, and a
            // caller that believed it could start a second copy of the same send.
            return await inFlight.value
        }
        let flush = Task { await self.flushBacklog() }
        inFlightFlush = flush
        let flushed = await flush.value
        inFlightFlush = nil
        return flushed
    }

    /// Drains the backlog the network-restore edge had to defer because the chat store was closed,
    /// and a queue that is still waiting while the path is up. The host calls this once it has
    /// reopened the store (`apiActivateChat` on foreground activation, after `startChat`).
    ///
    /// Returns how many messages the public network took.
    @discardableResult
    public func resumeQueueFlushIfNeeded() async -> Int {
        guard observationTask != nil else { return 0 }
        guard canFlushOutboundQueue() else { return 0 }
        guard await isConnected() else { return 0 }
        let hasBacklog = !unacknowledgedMeshMessages.isEmpty
        guard needsResumeFlush || hasBacklog else { return 0 }
        needsResumeFlush = false
        guard hasBacklog else {
            publishStatus(.smpOnline)
            return 0
        }
        return await flushPendingMessagesOnNetworkRestore()
    }

    private func deferQueueFlushUntilChatResumes() {
        needsResumeFlush = true
        PopopxMeshLog.route.notice("⏸ deferring queue flush until chat DB resumes")
    }

    private func flushBacklog() async -> Int {
        let backlog = pendingMessages()
        guard !backlog.isEmpty else { return 0 }
        guard await isConnected() else {
            PopopxMeshLog.route.info("🌫 flush asked while offline — queue left as is")
            return 0
        }
        PopopxMeshLog.route.notice(
            "🌐 network restored — flushing \(backlog.count, privacy: .public) queued message(s) over SMP"
        )
        var flushed = 0
        for pending in backlog {
            let binding = await resolveBinding(for: pending.target)
            guard let contactId = binding.contactId else {
                requeue(pending, reason: .awaitingContactUpgrade)
                continue
            }
            // A restore must not stack a second copy of a message that is already in flight. An
            // attempt marked `queued` is not in flight: it is the record of the attempt that put the
            // message in the queue, and it is this loop's own job to replace it.
            if attempts[pending.messageId]?.queued == false {
                requeue(pending)
                continue
            }
            attempts[pending.messageId] = Attempt(
                messageId: pending.messageId,
                target: pending.target,
                text: pending.text,
                startedAt: clock.date(),
                contactId: contactId,
                peerMeshPublicKeyHex: pending.peerMeshPublicKeyHex
            )
            attempts[pending.messageId]?.meshCopyRouterId = pending.bridgedUplift == true
            let routed = await routeOverSMP(
                messageId: pending.messageId,
                contactId: contactId,
                text: pending.text,
                binding: binding,
                prediction: .notBound,
                allowParallelMesh: false,
                isQueueFlush: true
            )
            if case .smpAcknowledged = routed.outcome {
                flushed += 1
                // The queue entry outlives the send on purpose. `pendingMessageCount == 0` is the
                // signal a caller waits for, and it has to mean "every queued message reached SMP" —
                // clearing it before the hand-off let a drain look like a success two milliseconds
                // early.
                unacknowledgedMeshMessages[pending.messageId] = nil
                PopopxMeshLog.route.notice(
                    "📤 flushed id=\(pending.messageId.prefix(8), privacy: .public) over SMP"
                )
            } else {
                requeue(pending, reason: .smpUnacknowledged)
            }
        }
        publishStatus(flushed > 0 ? .smpOnline : .queued(messageCount: unacknowledgedMeshMessages.count))
        persistQueue()
        return flushed
    }

    public var pendingMessageCount: Int { unacknowledgedMeshMessages.count }

    /// The backlog in the order a restore will replay it.
    public func pendingMessages() -> [PopopxPendingMeshMessage] {
        unacknowledgedMeshMessages.values.sorted {
            if $0.queuedAt != $1.queuedAt { return $0.queuedAt < $1.queuedAt }
            return $0.messageId < $1.messageId
        }
    }

    /// Every flush this router can still name: the mesh id it minted and the row id the host stored it
    /// under. Module 7's merged timeline is the only reader, and it uses the pair to replace an offline
    /// row with the stored copy instead of drawing both.
    ///
    /// Named `recorded…`, not the name `PopopxMeshRoutingObserving` gives its requirement: a host that
    /// implements that requirement by forwarding here would otherwise write `flushedAppChatItemIDs()`,
    /// which resolves to the async requirement it is inside — recursion, not this dictionary. The
    /// distinct name is what makes the witness an unambiguous call.
    public func recordedFlushedAppChatItemIDs() -> [String: Int64] { appChatItemIDs }

    /// The same pairs in the order they were flushed, oldest first.
    public func flushedAppItemHistory() -> [(messageId: String, appChatItemId: Int64)] {
        flushedAppItems.map { (messageId: $0.messageId, appChatItemId: $0.appChatItemId) }
    }

    private func recordFlushedAppItem(messageId: String, appChatItemId: Int64) {
        if appChatItemIDs[messageId] != nil {
            // The same flush named twice (a late ACK after a deadline): the newest row id wins and the
            // position in the oldest-first list does not move.
            appChatItemIDs[messageId] = appChatItemId
            return
        }
        appChatItemIDs[messageId] = appChatItemId
        flushedAppItems.append(FlushedAppItem(messageId: messageId, appChatItemId: appChatItemId))
        while flushedAppItems.count > Self.maxTrackedFlushedAppItems, let oldest = flushedAppItems.first {
            flushedAppItems.removeFirst()
            appChatItemIDs[oldest.messageId] = nil
        }
    }

    // MARK: - Status surface for the UI layer

    public func currentStatus() -> PopopxRoutingStatus { status }

    /// The banner's feed: the current status replayed first, then every change. Nothing in this stream
    /// is a message — it is the one sentence a chat page's status bar shows.
    public func statusChanges() -> AsyncStream<PopopxRoutingStatus> {
        let id = UUID()
        let (stream, continuation) = AsyncStream<PopopxRoutingStatus>.makeStream(bufferingPolicy: .unbounded)
        continuation.onTermination = { [weak self] _ in
            Task { await self?.unsubscribeStatus(id) }
        }
        statusSubscriptions[id] = continuation
        continuation.yield(status)
        return stream
    }

    /// The unbound-stranger sentence on its own, so a caller that only needs to know whether to show it does
    /// not have to switch over the status.
    public func unboundStrangerStatus() async -> String? {
        status == .unboundStranger ? Self.unboundStrangerStatusText : nil
    }

    /// Module 6 calls this after a pairing upgrade. A banner that only ever changes on a send decision
    /// would go on promising "no public card exchanged yet" after the card arrived, which is the one moment the
    /// user most needs the status bar to be right. Only the stranger banner is rewritten: anything
    /// else on screen came from a real attempt and stays until the next one.
    public func refreshStatus(afterUpgradeContact contactId: Int64) async {
        guard status == .unboundStranger else { return }
        if await isConnected() {
            // Online and now bound: SMP is the default channel again, for this peer and for anybody
            // else whose banner was showing the same sentence.
            PopopxMeshLog.route.notice(
                "🃏 @\(contactId, privacy: .public) upgraded — stranger banner lifted, SMP is the default channel again"
            )
            publishStatus(.smpOnline)
            return
        }
        // Still offline: the card exists now, so the honest next sentence is the mesh one — but only
        // when the radio can actually carry it; with neither channel up the stranger banner is still
        // the closest thing to the truth and rewriting it would be a lie of a different shape.
        if await health.radioState.isUsable {
            publishStatus(.meshOnly(peerMeshPublicKeyHex: nil))
        }
    }

    // MARK: - global-unique messageId idempotent dedup

    /// The one message-id memory in the system, asked instead of duplicated: `true` means "show or
    /// store this id", `false` means another channel already delivered it. This router keeps no second
    /// ledger — `PopopxMeshDeduplicator` is the thing that decides, keyed by the id the sender minted
    /// and reuses verbatim across Bluetooth and SMP.
    public func shouldDeliver(messageId: String) async -> Bool {
        guard await deduplicator.noteMessage(id: messageId) else { return false }
        guard await sharedDeduplicator.claim(id: messageId) else { return false }
        return true
    }

    /// Records an offline Bluetooth message for its recipient, answering `false` — and storing nothing —
    /// when the same id already arrived over another channel.
    @discardableResult
    public func recordIncoming(_ record: PopopxMeshOfflineRecord) async -> Bool {
        guard await shouldDeliver(messageId: record.messageId) else {
            PopopxMeshLog.route.debug(
                "PopopxMessageRouter 🔁 id=\(record.messageId.prefix(8), privacy: .public) already delivered over another channel — not recorded twice (PopopxSharedMessageDeduplicator)"
            )
            return false
        }
        offlineRecords[record.messageId, default: []].append(record)
        trimOfflineRecordsIfNeeded()
        persistRecords()
        return true
    }

    public func offlineRecords(for target: PopopxRouteTarget) -> [PopopxMeshOfflineRecord] {
        offlineRecords.values.flatMap { $0 }
            .filter { $0.target == target }
            .sorted { $0.receivedAt < $1.receivedAt }
    }

    // MARK: - module 6's migration

    /// Moves everything hung on a temporary `connId` — the offline records, the
    /// `unacknowledgedMeshMessages` queue and any live attempt — onto the real `contactId`, so a
    /// message the user typed while the pairing was pending goes out over SMP the moment the contact
    /// exists.
    ///
    /// Only the address they are filed under moves; the ids never do.
    @discardableResult
    public func migrateQueuedMessages(fromTempConnId tempConnId: Int64, toContactId contactId: Int64)
        -> PopopxMigrationReport
    {
        let source: PopopxRouteTarget = .tempConnId(tempConnId)
        let destination: PopopxRouteTarget = .contactId(contactId)
        var movedQueue = 0
        var movedRecords = 0

        for (messageId, pending) in unacknowledgedMeshMessages where pending.target == source {
            unacknowledgedMeshMessages[messageId] = pending.relocated(to: destination, reason: .noNetwork)
            movedQueue += 1
        }
        for messageId in attempts.keys where attempts[messageId]?.target == source {
            attempts[messageId]?.target = destination
            attempts[messageId]?.contactId = contactId
        }
        let snapshot = offlineRecords
        for (key, list) in snapshot {
            guard list.contains(where: { $0.target == source }) else { continue }
            movedRecords += list.filter { $0.target == source }.count
            offlineRecords[key] = list.map { $0.target == source ? $0.relocated(to: destination) : $0 }
        }
        if movedQueue > 0 { persistQueue() }
        if movedRecords > 0 { persistRecords() }
        if movedQueue > 0 || movedRecords > 0 {
            PopopxMeshLog.route.notice(
                "🧳 migrated queued=\(movedQueue, privacy: .public) records=\(movedRecords, privacy: .public) from pending :\(tempConnId, privacy: .public) to @\(contactId, privacy: .public)"
            )
        }
        return PopopxMigrationReport(movedQueuedMessages: movedQueue, movedOfflineRecords: movedRecords)
    }

    // MARK: - Channel choice

    /// Both identities of one peer, from module 1's store, whichever way the caller addressed it.
    private func resolveBinding(for target: PopopxRouteTarget) async -> Binding {
        switch target {
        case let .contactId(contactId):
            var keys = await store.meshPublicKeyHexes(forContactId: contactId)
            if keys.isEmpty {
                let fingerprints = await store.fingerprintBindings(forContactId: contactId)
                if !fingerprints.isEmpty {
                    let observed = await health.observedMeshPublicKeyHexes()
                    for hex in observed {
                        guard let data = Data(popopxHex: hex) else { continue }
                        let candidate = PopopxMeshIdentity.fingerprintHex(publicKey: data)
                        guard let bound = fingerprints.first(where: { $0.meshFingerprintHex == candidate }) else {
                            continue
                        }
                        if (try? await store.bind(
                            contactId: contactId,
                            meshPublicKeyHex: hex,
                            nickname: bound.nickname,
                            meshFingerprintHex: candidate
                        )) != nil {
                            keys = await store.meshPublicKeyHexes(forContactId: contactId)
                        }
                        break
                    }
                }
            }
            return Binding(
                target: target,
                contactId: contactId,
                meshPublicKeyHexes: keys
            )
        case let .tempConnId(tempConnId):
            let rows = await store.pendingMappings(forTempConnId: tempConnId)
            return Binding(
                target: target,
                contactId: rows.first(where: { $0.contactId != nil })?.contactId,
                meshPublicKeyHexes: rows.map(\.meshPublicKeyHex)
            )
        case let .meshPublicKeyHex(hex):
            let mapping = await store.mapping(forMeshPublicKeyHex: hex)
            var contactId = mapping?.contactId
            if contactId == nil {
                contactId = await store.resolveContactId(forMeshPublicKeyHex: hex)
            }
            return Binding(
                target: target,
                contactId: contactId,
                meshPublicKeyHexes: (mapping == nil && contactId == nil) ? [] : [hex]
            )
        }
    }

    /// Pre-send prediction: could Bluetooth carry anything right now? The two refusals the prompt names are the
    /// peer's silence (`peerReachabilityTimeout`, 15 s — the window module 4 measures against) and our
    /// own radio being down. `PopopxOfflineBridge`'s second rule is the same one, stated from the
    /// pairing side.
    private func predictBluetooth(for binding: Binding) async -> PopopxBluetoothPrediction {
        guard let candidate = binding.meshPublicKeyHexes.first else { return .notBound }
        let radio = await health.radioState
        guard radio.isUsable else { return .radioUnavailable(radio) }
        for meshPublicKeyHex in binding.meshPublicKeyHexes
        where await health.isPeerReachable(publicKey: meshPublicKeyHex, timeout: config.peerReachabilityTimeout) {
            return .reachable(peerMeshPublicKeyHex: meshPublicKeyHex)
        }
        return .peerOutOfRange(peerMeshPublicKeyHex: candidate)
    }

    private func isConnected() async -> Bool {
        (await network.currentPath())?.isConnected ?? false
    }

    /// The edges of the path, not its level: only a change says anything the status bar has not been
    /// told already.
    private func networkChanged(_ path: PopopxNetworkPath) async {
        let wasConnected = lastStatusPath?.isConnected
        lastStatusPath = path
        if path.isConnected {
            // Once NWPathMonitor detects the network is back, immediately call flushPendingMessagesOnNetworkRestore().
            guard wasConnected != true else { return }
            // The restore edge is driven by NWPathMonitor, not by the user: in the background the
            // chat store is closed (or closing), and a send here used to fail with `database closed`
            // and pop "Error sending message". Defer it until the store is open again.
            guard canFlushOutboundQueue() else {
                deferQueueFlushUntilChatResumes()
                return
            }
            if unacknowledgedMeshMessages.isEmpty {
                publishStatus(.smpOnline)
            } else {
                _ = await flushPendingMessagesOnNetworkRestore()
            }
            return
        }
        guard wasConnected == true else { return }
        // Offline: say what carries the next message instead of leaving the old "online" banner up.
        let radioUsable = await health.radioState.isUsable
        publishStatus(
            radioUsable
                ? .meshOnly(peerMeshPublicKeyHex: nil)
                : .queued(messageCount: unacknowledgedMeshMessages.count)
        )
    }

    private func clearObservationHandle() {
        observationTask = nil
    }

    private func clearEventHandle() {
        eventTask = nil
    }

    /// Scenario A's first choice, shared by `send`, the failure re-route and the restore flush.
    private func routeOverSMP(
        messageId: String,
        contactId: Int64,
        text: String,
        binding: Binding,
        prediction: PopopxBluetoothPrediction,
        allowParallelMesh: Bool,
        isQueueFlush: Bool = false
    ) async -> PopopxRoutedMessage {
        let target = binding.target
        // Near-field BLE companion racing: an active direct Noise session is a second live channel
        // even while SMP is healthy. Probe before starting the SMP task so both sends leave together.
        if allowParallelMesh {
            let companionPeer = await activeNearFieldPeer(for: binding, contactId: contactId)
            if let companionPeer {
                attempts[messageId]?.nearFieldPeerMeshPublicKeyHex = companionPeer
            }
        }
        awaitingSMP.insert(messageId)
        startSMPSend(messageId: messageId, contactId: contactId, text: text, isQueueFlush: isQueueFlush)
        let settlement = await awaitSMPAcknowledgement(messageId: messageId, timeout: config.smpAckTimeout)
        awaitingSMP.remove(messageId)
        if settlement.acked {
            let outcome = PopopxRouteOutcome.smpAcknowledged(contactId: contactId)
            publishStatus(for: outcome)
            return PopopxRoutedMessage(
                messageId: messageId, target: target, outcome: outcome, bluetooth: prediction
            )
        }
        // No SMP local settlement inside `smpAckTimeout`. The send is still live — the window
        // measures the local `sendTextOverSMP` return, not a remote server ACK — so the mesh copy
        // goes out alongside it rather than replacing it.
        if allowParallelMesh, let attempt = attempts[messageId], attempt.sentOverMesh,
           let peer = attempt.peerMeshPublicKeyHex {
            let outcome = PopopxRouteOutcome.smpUnacknowledgedMeshParallel(
                contactId: contactId,
                peerMeshPublicKeyHex: peer
            )
            publishStatus(for: outcome)
            return PopopxRoutedMessage(
                messageId: messageId, target: target, outcome: outcome, bluetooth: prediction
            )
        }
        if allowParallelMesh, let attempt = attempts[messageId], attempt.nearFieldCompanionInFlight,
           let peer = attempt.nearFieldPeerMeshPublicKeyHex {
            if let task = nearFieldCompanionTasks[messageId] {
                _ = await task.value
            }
            if let latest = attempts[messageId], latest.sentOverMesh {
                let sentPeer = latest.peerMeshPublicKeyHex ?? peer
                let outcome = PopopxRouteOutcome.smpUnacknowledgedMeshParallel(
                    contactId: contactId,
                    peerMeshPublicKeyHex: sentPeer
                )
                publishStatus(for: outcome)
                return PopopxRoutedMessage(
                    messageId: messageId, target: target, outcome: outcome, bluetooth: prediction
                )
            }
        }
        if allowParallelMesh, let attempt = attempts[messageId], !attempt.sentOverMesh, !attempt.queued,
           let peer = attempt.nearFieldPeerMeshPublicKeyHex,
           await sendNearFieldCompanion(
                messageId: messageId,
                envelopeId: messageId,
                text: text,
                peerMeshPublicKeyHex: peer,
                contactId: contactId
           ) {
            let outcome = PopopxRouteOutcome.smpUnacknowledgedMeshParallel(
                contactId: contactId,
                peerMeshPublicKeyHex: peer
            )
            publishStatus(for: outcome)
            return PopopxRoutedMessage(
                messageId: messageId, target: target, outcome: outcome, bluetooth: prediction
            )
        }
        if let attempt = attempts[messageId], attempt.queued,
           let pending = unacknowledgedMeshMessages[messageId] {
            let outcome = PopopxRouteOutcome.queuedOffline(pending.reason)
            publishStatus(for: outcome)
            return PopopxRoutedMessage(
                messageId: messageId, target: target, outcome: outcome, bluetooth: prediction
            )
        }
        if allowParallelMesh, let attempt = attempts[messageId], !attempt.sentOverMesh, !attempt.queued,
           case let .reachable(peerMeshPublicKeyHex) = prediction,
           await sendOverMesh(
                messageId: messageId,
                text: text,
                peerMeshPublicKeyHex: peerMeshPublicKeyHex,
                contactId: contactId
           ) != nil {
            let outcome = PopopxRouteOutcome.smpUnacknowledgedMeshParallel(
                contactId: contactId,
                peerMeshPublicKeyHex: peerMeshPublicKeyHex
            )
            publishStatus(for: outcome)
            return PopopxRoutedMessage(
                messageId: messageId, target: target, outcome: outcome, bluetooth: prediction
            )
        }
        let outcome = PopopxRouteOutcome.smpUnacknowledgedNoMesh(contactId: contactId)
        publishStatus(for: outcome)
        return PopopxRoutedMessage(
            messageId: messageId, target: target, outcome: outcome, bluetooth: prediction
        )
    }

    /// The bound peer whose direct BLE link already carries a Noise session. Contact privacy wins:
    /// a `localMeshOnly` contact never gets the SMP-side companion.
    private func activeNearFieldPeer(for binding: Binding, contactId: Int64) async -> String? {
        guard !binding.meshPublicKeyHexes.isEmpty else { return nil }
        guard !(await core.isLocalMeshOnly(contactId: contactId)) else { return nil }
        for hex in binding.meshPublicKeyHexes {
            if await outbound.hasActiveNoiseSession(peerMeshPublicKeyHex: hex) {
                PopopxMeshLog.route.notice(
                    "PopopxMessageRouter ⚡ near-field BLE race armed contact=@\(contactId, privacy: .public) peer=\(hex.prefix(8), privacy: .public) active_noise=1"
                )
                return hex
            }
        }
        return nil
    }

    /// Sends the bridge-less direct copy with the cross-channel id from a path that is already
    /// awaiting the send (3-second deadline or late ACK fallback). The early shared-id callback uses
    /// `dispatchNearFieldCompanionEarly` instead so the BLE copy leaves while SMP is still in flight.
    @discardableResult
    private func sendNearFieldCompanion(
        messageId: String,
        envelopeId: String,
        text: String,
        peerMeshPublicKeyHex: String,
        contactId: Int64
    ) async -> Bool {
        guard let attempt = attempts[messageId], !attempt.sentOverMesh, !attempt.queued,
              !attempt.nearFieldCompanionAttempted, !attempt.nearFieldCompanionInFlight else { return false }
        attempts[messageId]?.nearFieldCompanionAttempted = true
        attempts[messageId]?.nearFieldCompanionInFlight = true
        let task = makeNearFieldCompanionTask(
            messageId: messageId,
            envelopeId: envelopeId,
            text: text,
            peerMeshPublicKeyHex: peerMeshPublicKeyHex,
            contactId: contactId
        )
        nearFieldCompanionTasks[messageId] = task
        return await task.value
    }

    /// Starts the companion from the host's early `itemSharedMsgId` callback without waiting for the
    /// SMP call to settle. State is claimed before the task is spawned, so the later ACK, failure and
    /// timeout paths cannot launch a second BLE copy.
    private func dispatchNearFieldCompanionEarly(
        messageId: String,
        contactId: Int64,
        sharedMsgId: String
    ) {
        let wireId = sharedMsgId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !wireId.isEmpty else { return }
        guard let attempt = attempts[messageId],
              let peer = attempt.nearFieldPeerMeshPublicKeyHex,
              !attempt.sentOverMesh, !attempt.queued,
              !attempt.nearFieldCompanionAttempted, !attempt.nearFieldCompanionInFlight else { return }
        attempts[messageId]?.nearFieldCompanionAttempted = true
        attempts[messageId]?.nearFieldCompanionInFlight = true
        let text = attempt.text
        let resolvedContactId = attempt.contactId ?? contactId
        _ = recordEarlyBLE(
            wireId: wireId,
            routerId: messageId,
            peerMeshPublicKeyHex: peer,
            at: clock.date()
        )
        nearFieldCompanionTasks[messageId] = makeNearFieldCompanionTask(
            messageId: messageId,
            envelopeId: wireId,
            text: text,
            peerMeshPublicKeyHex: peer,
            contactId: resolvedContactId
        )
    }

    private func makeNearFieldCompanionTask(
        messageId: String,
        envelopeId: String,
        text: String,
        peerMeshPublicKeyHex: String,
        contactId: Int64
    ) -> Task<Bool, Never> {
        Task { [weak self] in
            guard let self else { return false }
            return await self.performNearFieldCompanion(
                messageId: messageId,
                envelopeId: envelopeId,
                text: text,
                peerMeshPublicKeyHex: peerMeshPublicKeyHex,
                contactId: contactId
            )
        }
    }

    @discardableResult
    private func performNearFieldCompanion(
        messageId: String,
        envelopeId: String,
        text: String,
        peerMeshPublicKeyHex: String,
        contactId: Int64
    ) async -> Bool {
        let sent = await sendOverMesh(
            messageId: messageId,
            envelopeId: envelopeId,
            text: text,
            peerMeshPublicKeyHex: peerMeshPublicKeyHex,
            contactId: contactId,
            attachBridge: false,
            isNearFieldCompanion: true
        )
        attempts[messageId]?.nearFieldCompanionInFlight = false
        nearFieldCompanionTasks[messageId] = nil
        if sent != nil {
            PopopxMeshLog.route.notice(
                "PopopxMessageRouter ⚡ near-field BLE companion sent wire_id=\(envelopeId.prefix(8), privacy: .public) router_id=\(messageId.prefix(8), privacy: .public) shared=\(envelopeId == messageId ? 0 : 1, privacy: .public) to \(peerMeshPublicKeyHex.prefix(8), privacy: .public) alongside SMP, smp_bridge=0"
            )
            return true
        }
        PopopxMeshLog.route.warning(
            "PopopxMessageRouter ⚡ near-field BLE companion failed wire_id=\(envelopeId.prefix(8), privacy: .public) router_id=\(messageId.prefix(8), privacy: .public) to \(peerMeshPublicKeyHex.prefix(8), privacy: .public); SMP continues"
        )
        return false
    }

    /// Hands one envelope to the mesh, keeping the id. `PopopxMeshEngine` arms module 4's 5-second
    /// BLE_ACK guard for us, so a *successful* return here is only "the frame went out": the failure
    /// callback is what says whether it landed. A throw means it never reached the radio, so no
    /// callback is coming and this router must park the message itself.
    private func sendOverMesh(
        messageId: String,
        envelopeId: String? = nil,
        text: String,
        peerMeshPublicKeyHex: String,
        contactId: Int64? = nil,
        attachBridge: Bool = true,
        isNearFieldCompanion: Bool = false
    ) async -> PopopxRouteOutcome? {
        let wireId = envelopeId ?? messageId
        let resolvedContactId: Int64?
        if let contactId {
            resolvedContactId = contactId
        } else {
            resolvedContactId = await store.resolveContactId(forMeshPublicKeyHex: peerMeshPublicKeyHex)
        }
        var localOnly = false
        if let resolvedContactId {
            localOnly = await core.isLocalMeshOnly(contactId: resolvedContactId)
        }
        if isNearFieldCompanion, localOnly {
            PopopxMeshLog.route.notice(
                "PopopxMessageRouter ⚡ near-field BLE companion skipped id=\(wireId.prefix(8), privacy: .public) local_mesh_only=1"
            )
            return nil
        }
        let requestedTTL = await outbound.bridgeHopTTL()
        let ttlValid = PopopxMeshHopPolicy.isValid(requestedTTL)
        let hopTTL = ttlValid ? requestedTTL : PopopxMeshHopPolicy.defaultHopTTL
        if !ttlValid {
            PopopxMeshLog.route.warning(
                "PopopxMessageRouter 🛑 bridge hop_ttl \(requestedTTL, privacy: .public) outside 1...\(PopopxMeshHopPolicy.maxHopTTL, privacy: .public) — bridge attachment refused"
            )
        }
        var bridgeAttachment: PopopxMeshSMPBridgeAttachment?
        if attachBridge {
            let anonymousBridgeAllowed = await core.isAnonymousBridgeAllowed()
            if localOnly {
                PopopxMeshLog.route.notice(
                    "PopopxMessageRouter local_mesh_only=1 id=\(wireId.prefix(8), privacy: .public) — smpBridge not attached, local BLE only"
                )
            }
            if !anonymousBridgeAllowed {
                PopopxMeshLog.route.notice(
                    "PopopxMessageRouter allow_anonymous_bridge=0 id=\(wireId.prefix(8), privacy: .public) — smpBridge not attached, local BLE only"
                )
            }
            if ttlValid, !localOnly, anonymousBridgeAllowed, let resolvedContactId,
               let header = await core.bridgeDeliveryHeader(forContactId: resolvedContactId),
               header.isValid {
                let replyBeacon = await outbound.reverseReplyBeacon(
                    forMessageId: wireId,
                    peerMeshPublicKeyHex: peerMeshPublicKeyHex
                )
                if let ciphertext = await outbound.bridgeCiphertext(
                    messageId: wireId,
                    text: text,
                    replyBeacon: replyBeacon,
                    peerMeshPublicKeyHex: peerMeshPublicKeyHex
                ),
                   !ciphertext.isEmpty,
                   ciphertext.count <= PopopxMeshBridgeLimits.maxCiphertextBytes {
                    bridgeAttachment = PopopxMeshSMPBridgeAttachment(
                        smpHeader: header,
                        ciphertext: ciphertext,
                        payloadKind: .text,
                        recipientMeshFingerprint: peerMeshPublicKeyHex,
                        sharedMsgId: wireId
                    )
                    PopopxMeshLog.route.notice(
                        "PopopxMessageRouter smpBridge attached id=\(wireId.prefix(8), privacy: .public) hop_ttl=\(hopTTL, privacy: .public) ciphertext_bytes=\(ciphertext.count, privacy: .public) reply_beacon=\(replyBeacon == nil ? 0 : 1, privacy: .public) beacon=\(replyBeacon?.beaconId.prefix(8) ?? "-", privacy: .public)"
                    )
                } else if !localOnly, ttlValid {
                    PopopxMeshLog.route.debug(
                        "PopopxMessageRouter smpBridge not attached id=\(wireId.prefix(8), privacy: .public) (missing header or ciphertext\(anonymousBridgeAllowed ? "" : "; allow_anonymous_bridge=0"))"
                    )
                }
            } else if !localOnly, ttlValid {
                PopopxMeshLog.route.debug(
                    "PopopxMessageRouter smpBridge not attached id=\(wireId.prefix(8), privacy: .public) (missing header or ciphertext\(anonymousBridgeAllowed ? "" : "; allow_anonymous_bridge=0"))"
                )
            }
        }
        let envelope = PopopxMeshEnvelope.text(
            id: wireId,
            body: text,
            hopTTL: hopTTL,
            localMeshOnly: localOnly,
            smpBridge: bridgeAttachment
        )
        do {
            try await outbound.send(envelope: envelope, to: peerMeshPublicKeyHex)
        } catch {
            PopopxMeshLog.route.warning(
                "📡 mesh refused id=\(wireId.prefix(8), privacy: .public): \(error.failureReason, privacy: .public)"
            )
            return nil
        }
        attempts[messageId]?.sentOverMesh = true
        if !isNearFieldCompanion, wireId == messageId {
            attempts[messageId]?.meshCopyRouterId = true
        }
        attempts[messageId]?.peerMeshPublicKeyHex = peerMeshPublicKeyHex
        unacknowledgedMeshMessages[messageId] = nil
        _ = updateSendPipeline(wireId: wireId, routerId: messageId)
        persistQueue()
        PopopxMeshLog.route.notice(
            "PopopxMessageRouter 📶 sent id=\(wireId.prefix(8), privacy: .public) router_id=\(messageId.prefix(8), privacy: .public) over mesh to \(peerMeshPublicKeyHex.prefix(8), privacy: .public), hop_ttl=\(hopTTL, privacy: .public), local_mesh_only=\(localOnly ? 1 : 0, privacy: .public), smp_bridge=\(bridgeAttachment == nil ? 0 : 1, privacy: .public), BLE_ACK guard armed"
        )
        return .meshSent(peerMeshPublicKeyHex: peerMeshPublicKeyHex)
    }

    /// The island's uplink when the recipient is past the direct range: flood the bridge carrier and
    /// let an online neighbour settle it on the public network.
    ///
    /// Every refusal the addressed path makes, this one makes too — `local_mesh_only`,
    /// `allow_anonymous_bridge=0`, a hop budget outside the policy, no resolvable SMP header, a
    /// ciphertext that will not fit — and it adds the two things an addressed send does not need:
    /// somebody within radio range to take the frame at all, and the recipient's own key, which an
    /// addressed send got from `.reachable` and this one reads off the prediction.
    ///
    /// Nil means nothing went out, so the caller parks the message exactly as it did before.
    /// The refusal the bridge uplink walks into, named once so `sendBridgeUplift` can log it and
    /// `bridgeUplinkAvailable` can answer the composer with the same rule instead of a copy of it.
    private enum BridgeUplinkBlock: Equatable {
        case localMeshOnly
        case anonymousBridgeRefused
        case hopTTLInvalid(Int)
        case noCarrier
    }

    /// The four facts that decide whether a carrier could go out at all, ahead of anything to do with
    /// a particular message. It is asked, and answered, twice per send: once by the composer on its
    /// poll tick to draw the channel, once here when the frame is actually built.
    private func bridgeUplinkBlock(
        contactId resolvedContactId: Int64?,
        targetHex: String,
        hopTTL: Int
    ) async -> BridgeUplinkBlock? {
        if let resolvedContactId, await core.isLocalMeshOnly(contactId: resolvedContactId) {
            return .localMeshOnly
        }
        guard await core.isAnonymousBridgeAllowed() else {
            return .anonymousBridgeRefused
        }
        guard PopopxMeshHopPolicy.isValid(hopTTL) else {
            return .hopTTLInvalid(hopTTL)
        }
        // A live registered beacon is the trusted case; a neighbour with no beacon is still worth the
        // flood, because the bridge only needs to reach the recipient's queue and the recipient's
        // reply arrives over ordinary SMP.
        let beacon = await outbound.hasActiveReverseBridge(peerMeshPublicKeyHex: targetHex)
        let carriers = await outbound.bridgeCandidatePeers()
        guard beacon || !carriers.isEmpty else {
            return .noCarrier
        }
        return nil
    }

    /// Whether an offline send to this peer would take the bridge uplink instead of the silent queue.
    ///
    /// The composer's decision table reads it so the strip and the router cannot tell different stories
    /// about the next send: it walks the same doors `sendBridgeUplift` walks, with no message and no
    /// side effect on the radio — including the SMP header, because a peer with no queue of its own is
    /// a flood that would be refused one step later anyway. Nil contact id means "resolve it the way a
    /// send would".
    public func bridgeUplinkAvailable(peerMeshPublicKeyHex hex: String, contactId: Int64?) async -> Bool {
        let refusal = await bridgeUplinkRefusal(peerMeshPublicKeyHex: hex, contactId: contactId)
        let diagnostics = await outbound.bridgeUplinkDiagnostics()
        let verdict = "\(refusal ?? "available") \(diagnostics.logFields)"
        if verdict != lastBridgeUplinkVerdict {
            lastBridgeUplinkVerdict = verdict
            if let refusal {
                PopopxMeshLog.route.notice(
                    "PopopxMessageRouter 🛰 bridge uplink refused target=\(hex.prefix(8), privacy: .public) reason=\(refusal, privacy: .public) \(diagnostics.logFields, privacy: .public)"
                )
            } else {
                PopopxMeshLog.route.notice(
                    "PopopxMessageRouter 🛰 bridge uplink available target=\(hex.prefix(8), privacy: .public) \(diagnostics.logFields, privacy: .public)"
                )
            }
        }
        return refusal == nil
    }

    /// `nil` when an offline send to this peer would leave over the bridge, otherwise the door that
    /// shut. `bridgeUplinkAvailable` is the yes/no the composer reads; this is the same walk with the
    /// reason kept, so the island silence is never only a screenshot.
    func bridgeUplinkRefusal(peerMeshPublicKeyHex hex: String, contactId: Int64?) async -> String? {
        guard !hex.isEmpty else { return "no_key" }
        let resolved: Int64?
        if let contactId {
            resolved = contactId
        } else {
            resolved = await store.resolveContactId(forMeshPublicKeyHex: hex)
        }
        let hopTTL = await outbound.bridgeHopTTL()
        if let block = await bridgeUplinkBlock(contactId: resolved, targetHex: hex, hopTTL: hopTTL) {
            switch block {
            case .localMeshOnly: return "local_mesh_only"
            case .anonymousBridgeRefused: return "allow_anonymous_bridge_off"
            case let .hopTTLInvalid(ttl): return "hop_ttl_\(ttl)"
            case .noCarrier: return "no_bridge_peer"
            }
        }
        guard let resolved else { return "contact_unresolved" }
        guard let header = await core.bridgeDeliveryHeader(forContactId: resolved), header.isValid else {
            return "no_smp_header"
        }
        return nil
    }

    private func sendBridgeUplift(messageId: String, binding: Binding) async -> PopopxRouteOutcome? {
        guard let targetHex = binding.meshPublicKeyHexes.first else { return nil }
        let resolvedContactId: Int64?
        if let contactId = binding.contactId {
            resolvedContactId = contactId
        } else {
            resolvedContactId = await store.resolveContactId(forMeshPublicKeyHex: targetHex)
        }
        let requestedTTL = await outbound.bridgeHopTTL()
        if let block = await bridgeUplinkBlock(
            contactId: resolvedContactId,
            targetHex: targetHex,
            hopTTL: requestedTTL
        ) {
            switch block {
            case .localMeshOnly:
                PopopxMeshLog.route.notice(
                    "PopopxMessageRouter 🛰 route=mesh_bridge_upward skipped=local_mesh_only id=\(messageId.prefix(8), privacy: .public)"
                )
            case .anonymousBridgeRefused:
                PopopxMeshLog.route.notice(
                    "PopopxMessageRouter 🛰 route=mesh_bridge_upward skipped=allow_anonymous_bridge id=\(messageId.prefix(8), privacy: .public)"
                )
            case let .hopTTLInvalid(ttl):
                PopopxMeshLog.route.warning(
                    "PopopxMessageRouter 🛑 route=mesh_bridge_upward skipped=hop_ttl \(ttl, privacy: .public) outside 1...\(PopopxMeshHopPolicy.maxHopTTL, privacy: .public) id=\(messageId.prefix(8), privacy: .public)"
                )
            case .noCarrier:
                let diagnostics = await outbound.bridgeUplinkDiagnostics()
                PopopxMeshLog.route.notice(
                    "PopopxMessageRouter 🛰 route=mesh_bridge_upward skipped=no_bridge_peer id=\(messageId.prefix(8), privacy: .public) target=\(targetHex.prefix(8), privacy: .public) \(diagnostics.logFields, privacy: .public)"
                )
            }
            return nil
        }
        let replyBeacon = await outbound.reverseReplyBeacon(
            forMessageId: messageId,
            peerMeshPublicKeyHex: targetHex
        )
        let candidates = await outbound.bridgeCandidatePeers()
        guard let resolvedContactId,
              let header = await core.bridgeDeliveryHeader(forContactId: resolvedContactId),
              header.isValid
        else {
            PopopxMeshLog.route.notice(
                "PopopxMessageRouter 🛰 route=mesh_bridge_upward skipped=no_smp_header id=\(messageId.prefix(8), privacy: .public) contact=\(resolvedContactId.map { String($0) } ?? "nil", privacy: .public)"
            )
            return nil
        }
        guard let ciphertext = await outbound.bridgeCiphertext(
            messageId: messageId,
            text: attempts[messageId]?.text ?? "",
            replyBeacon: replyBeacon,
            peerMeshPublicKeyHex: targetHex
        ), !ciphertext.isEmpty,
           ciphertext.count <= PopopxMeshBridgeLimits.maxCiphertextBytes
        else {
            PopopxMeshLog.route.notice(
                "PopopxMessageRouter 🛰 route=mesh_bridge_upward skipped=no_ciphertext id=\(messageId.prefix(8), privacy: .public)"
            )
            return nil
        }
        let envelope = PopopxMeshEnvelope.text(
            id: messageId,
            body: attempts[messageId]?.text ?? "",
            hopTTL: requestedTTL,
            localMeshOnly: false,
            smpBridge: PopopxMeshSMPBridgeAttachment(
                smpHeader: header,
                ciphertext: ciphertext,
                payloadKind: .text,
                recipientMeshFingerprint: targetHex,
                sharedMsgId: messageId
            )
        )
        guard await outbound.broadcastBridge(envelope: envelope) else {
            PopopxMeshLog.route.notice(
                "PopopxMessageRouter 🛰 route=mesh_bridge_upward skipped=broadcast_refused id=\(messageId.prefix(8), privacy: .public)"
            )
            return nil
        }
        attempts[messageId]?.sentOverMesh = true
        _ = updateSendPipeline(wireId: messageId, routerId: messageId)
        // Durability, not a second copy: a flood arms no ACK guard, so the only witness this router
        // can get is its own return to the public network, where the same id goes out over SMP and the
        // recipient's ledger folds the two together.
        enqueue(
            PopopxPendingMeshMessage(
                messageId: messageId,
                target: binding.target,
                text: attempts[messageId]?.text ?? "",
                peerMeshPublicKeyHex: targetHex,
                queuedAt: attempts[messageId]?.startedAt ?? clock.date(),
                reason: .noNetwork,
                bridgedUplift: true
            )
        )
        attempts[messageId]?.queued = true
        persistQueue()
        let bridgePeer = candidates.first?.meshPublicKey.map { String($0.popopxHex.prefix(8)) } ?? "beacon"
        PopopxMeshLog.route.notice(
            "PopopxMessageRouter 🛰 route=mesh_bridge_upward id=\(messageId.prefix(8), privacy: .public) target=\(targetHex.prefix(8), privacy: .public) bridge_peer=\(bridgePeer, privacy: .public) carry_peers=\(candidates.count, privacy: .public) reply_beacon=\(replyBeacon == nil ? 0 : 1, privacy: .public) beacon=\(replyBeacon?.beaconId.prefix(8) ?? "-", privacy: .public) hop_ttl=\(requestedTTL, privacy: .public) ciphertext_bytes=\(ciphertext.count, privacy: .public)"
        )
        return .meshBridgeUplifted(recipientMeshPublicKeyHex: targetHex, replyBeacon: replyBeacon != nil)
    }

    /// Pure-offline fallback, or the unbound-stranger refusal when there is no public card behind the peer at all.
    private func parkOrRefuse(
        messageId: String,
        binding: Binding,
        prediction: PopopxBluetoothPrediction
    ) async -> PopopxRoutedMessage {
        let text = attempts[messageId]?.text ?? ""
        let peerKey = attempts[messageId]?.peerMeshPublicKeyHex ?? prediction.peerKey
        // Nothing exchanged with the public network and nothing on the radio either: a queue entry
        // would be a promise no flush could keep, so the user is told instead.
        if binding.contactId == nil, binding.meshPublicKeyHexes.isEmpty {
            let outcome = PopopxRouteOutcome.refusedUnboundStranger(peerMeshPublicKeyHex: peerKey)
            cancelDeadline(messageId)
            attempts[messageId] = nil
            publishStatus(for: outcome)
            return PopopxRoutedMessage(
                messageId: messageId, target: binding.target, outcome: outcome, bluetooth: prediction
            )
        }
        let reason: PopopxQueueReason
        switch prediction {
        case .radioUnavailable, .peerOutOfRange: reason = .peerUnreachable
        case .notBound: reason = binding.contactId == nil ? .awaitingContactUpgrade : .noNetwork
        case .reachable: reason = .meshRefused
        }
        enqueue(
            PopopxPendingMeshMessage(
                messageId: messageId,
                target: binding.target,
                text: text,
                peerMeshPublicKeyHex: peerKey,
                queuedAt: attempts[messageId]?.startedAt ?? clock.date(),
                reason: reason
            )
        )
        attempts[messageId]?.queued = true
        let outcome = PopopxRouteOutcome.queuedOffline(reason)
        publishStatus(for: outcome)
        return PopopxRoutedMessage(
            messageId: messageId, target: binding.target, outcome: outcome, bluetooth: prediction
        )
    }

    // MARK: - SMP send and the 3-second ACK window

    private func startSMPSend(messageId: String, contactId: Int64, text: String, isQueueFlush: Bool = false) {
        // Not awaited from here on: the window measures the local send return, and abandoning the
        // request to go look at the radio would lose a message that was already leaving the device.
        // A flushed backlog message carries the time it was queued, not the flush's `attempts`
        // rewrite, so the host can display the bubble with when it was actually sent.
        let sentAt = unacknowledgedMeshMessages[messageId]?.queuedAt
            ?? attempts[messageId]?.startedAt
            ?? clock.date()
        let core = self.core
        let clock = self.clock
        Task { [weak self] in
            let acked: Bool
            let appChatItemId: Int64?
            let sharedMsgId: String?
            let settledAt: Date?
            do {
                let request = PopopxSMPSendRequest(
                    messageId: messageId,
                    contactId: contactId,
                    text: text,
                    sentAt: sentAt
                )
                let onSharedMessageId: @Sendable (String) -> Void = { [weak self] sharedMsgId in
                    Task { [weak self] in
                        await self?.dispatchNearFieldCompanionEarly(
                            messageId: messageId,
                            contactId: contactId,
                            sharedMsgId: sharedMsgId
                        )
                    }
                }
                let ack: PopopxSMPAck
                if isQueueFlush {
                    ack = try await core.flushTextOverSMP(request, onSharedMessageId: onSharedMessageId)
                } else {
                    ack = try await core.sendTextOverSMP(request, onSharedMessageId: onSharedMessageId)
                }
                settledAt = clock.date()
                // An ACK for a different id is not an ACK for this one: the adapter is promised to
                // carry the id verbatim, and a channel that loses it cannot be trusted to deliver.
                acked = ack.messageId == messageId
                // A row id from a send this router does not believe in is not recorded: the pairing
                // would then hide an offline row whose message never reached the server.
                appChatItemId = acked ? ack.appChatItemId : nil
                let trimmed = acked
                    ? ack.sharedMsgId?.trimmingCharacters(in: .whitespacesAndNewlines)
                    : nil
                sharedMsgId = (trimmed?.isEmpty == false) ? trimmed : nil
                if !acked {
                    PopopxMeshLog.route.error(
                        "🚫 SMP ack named id=\(ack.messageId.prefix(8), privacy: .public) for id=\(messageId.prefix(8), privacy: .public)"
                    )
                }
            } catch {
                PopopxMeshLog.route.error(
                    "❌ SMP send failed id=\(messageId.prefix(8), privacy: .public): \(String(describing: error), privacy: .public)"
                )
                acked = false
                appChatItemId = nil
                sharedMsgId = nil
                settledAt = nil
            }
            guard !Task.isCancelled else { return }
            await self?.recordSMPResult(
                messageId: messageId,
                contactId: contactId,
                acked: acked,
                appChatItemId: appChatItemId,
                sharedMsgId: sharedMsgId,
                settledAt: settledAt
            )
        }
    }

    /// Waits for the local `sendTextOverSMP` return for at most `timeout`. Running out resumes the
    /// waiter with `false` and cancels only the deadline — the send keeps running, and whatever it
    /// decides later is handled by `recordSMPResult`, which is why the first answer wins.
    private func awaitSMPAcknowledgement(messageId: String, timeout: TimeInterval) async -> SMPSettlement {
        if let settled = settledAcks.removeValue(forKey: messageId) {
            cancelDeadline(messageId)
            return settled
        }
        return await withCheckedContinuation { (continuation: CheckedContinuation<SMPSettlement, Never>) in
            smpWaiters[messageId, default: []].append(continuation)
            armDeadline(messageId, timeout: timeout)
        }
    }

    private func armDeadline(_ messageId: String, timeout: TimeInterval) {
        cancelDeadline(messageId)
        let delay = clock.delay
        deadlineTasks[messageId] = Task { [weak self] in
            await delay(timeout)
            guard !Task.isCancelled else { return }
            await self?.smpDeadlinePassed(messageId)
        }
    }

    private func smpDeadlinePassed(_ messageId: String) {
        deadlineTasks[messageId] = nil
        guard smpWaiters[messageId] != nil else {
            // Nobody is waiting any more: the send may still land, and `recordSMPResult` will take it.
            return
        }
        awaitingSMP.remove(messageId)
        settleSMPWaiters(messageId, settlement: SMPSettlement(acked: false, sharedMsgId: nil))
    }

    /// The real local send return or failure, whenever it arrives. First answer wins, which is what
    /// makes a deadline and a late return racing each other harmless. A received answer is recorded
    /// as `smp_local_settle_at`, explicitly not a remote server acknowledgement.
    private func recordSMPResult(
        messageId: String,
        contactId: Int64,
        acked: Bool,
        appChatItemId: Int64? = nil,
        sharedMsgId: String? = nil,
        settledAt: Date? = nil
    ) async {
        cancelDeadline(messageId)
        let settlement = SMPSettlement(acked: acked, sharedMsgId: sharedMsgId)
        guard acked else {
            // The public network refused it after all. The mesh takes the message if it can and the
            // queue if it cannot — but a copy already on the radio is not a copy to re-send.
            if let task = nearFieldCompanionTasks[messageId] {
                _ = await task.value
            }
            if let attempt = attempts[messageId], !attempt.sentOverMesh, !attempt.queued {
                if let peer = attempt.nearFieldPeerMeshPublicKeyHex {
                    _ = await sendNearFieldCompanion(
                        messageId: messageId,
                        envelopeId: sharedMsgId ?? messageId,
                        text: attempt.text,
                        peerMeshPublicKeyHex: peer,
                        contactId: attempt.contactId ?? contactId
                    )
                }
                // A queue entry that is still present belongs to a restore flush: this same send was
                // its replay, and the flush loop requeues the original snapshot itself once the
                // attempt comes back unacknowledged. This callback runs on its own task, so parking
                // here would race that requeue — last writer wins, and the entry's `queuedAt` and
                // reason would be decided by the scheduler instead of by the rule that a failed
                // restore costs no order.
                if let latest = attempts[messageId], !latest.sentOverMesh, !latest.queued,
                   unacknowledgedMeshMessages[messageId] == nil {
                    let binding = await resolveBinding(for: latest.target)
                    let prediction = await predictBluetooth(for: binding)
                    if case let .reachable(peerMeshPublicKeyHex) = prediction,
                       await sendOverMesh(
                            messageId: messageId,
                            text: latest.text,
                            peerMeshPublicKeyHex: peerMeshPublicKeyHex,
                            contactId: latest.contactId
                       ) != nil {
                        attempts[messageId]?.sentOverMesh = true
                    } else if let stillOpen = attempts[messageId],
                              !stillOpen.sentOverMesh, !stillOpen.queued,
                              unacknowledgedMeshMessages[messageId] == nil {
                        _ = await parkOrRefuse(
                            messageId: messageId,
                            binding: binding,
                            prediction: prediction
                        )
                    }
                }
            }
            deliverSMPSettlement(messageId, settlement)
            return
        }
        if let attempt = attempts[messageId], !attempt.sentOverMesh, !attempt.queued,
           let peer = attempt.nearFieldPeerMeshPublicKeyHex {
            _ = await sendNearFieldCompanion(
                messageId: messageId,
                envelopeId: sharedMsgId ?? messageId,
                text: attempt.text,
                peerMeshPublicKeyHex: peer,
                contactId: attempt.contactId ?? contactId
            )
        }
        let meshCopyRouterId = attempts[messageId]?.meshCopyRouterId == true
        attempts[messageId] = nil
        unacknowledgedMeshMessages[messageId] = nil
        dropOptimisticEntry(messageId: messageId)
        if let appChatItemId {
            recordFlushedAppItem(messageId: messageId, appChatItemId: appChatItemId)
        }
        let wireId = sharedMsgId ?? messageId
        let fields = updateSendPipeline(
            wireId: wireId,
            routerId: messageId,
            smpLocalSettleAt: settledAt ?? clock.date()
        )
        let rowDetail = appChatItemId.map(String.init) ?? PopopxSendPipelineLog.missingValue
        persistQueue()
        PopopxMeshLog.route.notice(
            "\(fields.line(stage: .smpLocalSettle, detail: "contact=@\(contactId) app_item=\(rowDetail)"), privacy: .public)"
        )
        // Settle the send's waiters first: the wire-binding frame is a second core round trip and
        // must not hold the `smpAckTimeout` window open behind the ACK that already arrived.
        deliverSMPSettlement(messageId, settlement)
        if meshCopyRouterId, wireId != messageId {
            let sent = await core.sendRouterWireBinding(
                routerId: messageId,
                wireId: wireId,
                contactId: contactId
            )
            PopopxMeshLog.route.notice(
                "🛰 route=wire_binding router_id=\(messageId.prefix(8), privacy: .public) wire_id=\(wireId.prefix(8), privacy: .public) contact=@\(contactId, privacy: .public) sent=\(sent ? 1 : 0, privacy: .public)"
            )
        }
    }

    private func deliverSMPSettlement(_ messageId: String, _ settlement: SMPSettlement) {
        if smpWaiters[messageId] != nil {
            settleSMPWaiters(messageId, settlement: settlement)
        } else if awaitingSMP.contains(messageId) {
            // The send finished before the waiter registered itself. Only a route that is still
            // awaiting consumes this; a late answer after a timeout is handled by the late branch,
            // never stored as a stale entry.
            settledAcks[messageId] = settlement
        }
    }

    private func settleSMPWaiters(_ messageId: String, settlement: SMPSettlement) {
        guard let waiters = smpWaiters.removeValue(forKey: messageId) else { return }
        for waiter in waiters { waiter.resume(returning: settlement) }
    }

    private func cancelDeadline(_ messageId: String) {
        deadlineTasks[messageId]?.cancel()
        deadlineTasks[messageId] = nil
    }

    private func cancelAllDeadlines() {
        for task in deadlineTasks.values { task.cancel() }
        deadlineTasks.removeAll()
    }

    /// Resumes anyone still waiting so no `send` is left suspended after the router stops. No
    /// continuation is ever dropped: a lost resume is a hung send, not a cancelled one.
    private func drainSMPWaiters() {
        for messageId in smpWaiters.keys {
            settleSMPWaiters(messageId, settlement: SMPSettlement(acked: false, sharedMsgId: nil))
        }
        settledAcks.removeAll()
    }

    // MARK: - Queue and record storage

    private func enqueue(_ message: PopopxPendingMeshMessage) {
        unacknowledgedMeshMessages[message.messageId] = message
        trimQueueIfNeeded()
        persistQueue()
    }

    /// Puts a message back as it was, so a failed restore costs the user nothing but time.
    private func requeue(_ message: PopopxPendingMeshMessage, reason: PopopxQueueReason? = nil) {
        unacknowledgedMeshMessages[message.messageId] = message.relocated(to: message.target, reason: reason)
        attempts[message.messageId]?.queued = true
        cancelDeadline(message.messageId)
        persistQueue()
    }

    private func trimQueueIfNeeded() {
        guard unacknowledgedMeshMessages.count > Self.maxUnacknowledgedMessages else { return }
        let drop = unacknowledgedMeshMessages.count - Self.maxUnacknowledgedMessages
        for message in pendingMessages().prefix(drop) {
            unacknowledgedMeshMessages[message.messageId] = nil
            PopopxMeshLog.route.warning(
                "🧹 queue capped at \(PopopxMessageRouter.maxUnacknowledgedMessages, privacy: .public) — dropped oldest id=\(message.messageId.prefix(8), privacy: .public)"
            )
        }
    }

    private func trimAttemptsIfNeeded(now: Date) {
        guard attempts.count >= Self.maxTrackedAttempts else { return }
        let oldest = attempts.values
            .filter { $0.sentOverMesh || $0.queued }
            .sorted { $0.startedAt < $1.startedAt }
            .prefix(attempts.count - Self.maxTrackedAttempts + 1)
        for attempt in oldest {
            cancelDeadline(attempt.messageId)
            attempts[attempt.messageId] = nil
        }
    }

    private func trimOfflineRecordsIfNeeded() {
        let total = offlineRecords.values.reduce(0) { $0 + $1.count }
        guard total > Self.maxOfflineRecords else { return }
        let keep = offlineRecords.values.flatMap { $0 }
            .sorted { $0.receivedAt < $1.receivedAt }
            .suffix(Self.maxOfflineRecords)
        var rebuilt: [String: [PopopxMeshOfflineRecord]] = [:]
        for record in keep { rebuilt[record.messageId, default: []].append(record) }
        offlineRecords = rebuilt
    }

    private func persistQueue() {
        guard let queueURL else { return }
        do {
            try PopopxMeshFileStore.write(
                StoredQueue(
                    schemaVersion: 1,
                    messages: pendingMessages(),
                    flushedAppItems: flushedAppItems
                ),
                to: queueURL
            )
        } catch {
            PopopxMeshLog.store.error(
                "❌ offline queue not written: \(String(describing: error), privacy: .public)"
            )
        }
    }

    private func loadQueueFromDisk() {
        guard let queueURL, unacknowledgedMeshMessages.isEmpty else { return }
        guard let snapshot = try? PopopxMeshFileStore.read(StoredQueue.self, from: queueURL) else { return }
        for message in snapshot.messages where unacknowledgedMeshMessages[message.messageId] == nil {
            unacknowledgedMeshMessages[message.messageId] = message
        }
        // Read before the `messages.isEmpty` gate below: the pairs outlive the queue on purpose, so a
        // file whose backlog is empty is exactly the normal case after a successful flush.
        for item in snapshot.flushedAppItems ?? [] {
            recordFlushedAppItem(messageId: item.messageId, appChatItemId: item.appChatItemId)
        }
        guard !snapshot.messages.isEmpty else { return }
        PopopxMeshLog.store.info(
            "📖 offline queue restored — \(snapshot.messages.count, privacy: .public) message(s)"
        )
    }

    private func persistRecords() {
        guard let recordsURL else { return }
        do {
            try PopopxMeshFileStore.write(
                StoredRecords(
                    schemaVersion: 1,
                    records: offlineRecords.values.flatMap { $0 }.sorted { $0.receivedAt < $1.receivedAt }
                ),
                to: recordsURL
            )
        } catch {
            PopopxMeshLog.store.error(
                "❌ offline records not written: \(String(describing: error), privacy: .public)"
            )
        }
    }

    private func loadRecordsFromDisk() {
        guard let recordsURL, offlineRecords.isEmpty else { return }
        guard let snapshot = try? PopopxMeshFileStore.read(StoredRecords.self, from: recordsURL) else { return }
        for record in snapshot.records {
            var list = offlineRecords[record.messageId, default: []]
            guard !list.contains(where: { $0.target == record.target }) else { continue }
            list.append(record)
            offlineRecords[record.messageId] = list
        }
    }

    // MARK: - Status

    /// The status a decision implies. `.nothingToReroute` deliberately says nothing: an id from another
    /// run is not evidence about the network.
    private func publishStatus(for outcome: PopopxRouteOutcome) {
        switch outcome {
        case .smpAcknowledged, .smpUnacknowledgedNoMesh:
            publishStatus(.smpOnline)
        case let .smpUnacknowledgedMeshParallel(_, peerMeshPublicKeyHex):
            publishStatus(.dualChannel(peerMeshPublicKeyHex: peerMeshPublicKeyHex))
        case let .meshSent(peerMeshPublicKeyHex):
            publishStatus(.meshOnly(peerMeshPublicKeyHex: peerMeshPublicKeyHex))
        case let .meshBridgeUplifted(recipientMeshPublicKeyHex, _):
            publishStatus(.meshOnly(peerMeshPublicKeyHex: recipientMeshPublicKeyHex))
        case .queuedOffline:
            publishStatus(.queued(messageCount: unacknowledgedMeshMessages.count))
        case .refusedUnboundStranger:
            publishStatus(.unboundStranger)
        case .duplicate:
            break
        case .nothingToReroute:
            break
        }
    }

    private func publishStatus(_ next: PopopxRoutingStatus) {
        guard next != status else { return }
        status = next
        for continuation in statusSubscriptions.values {
            continuation.yield(next)
        }
        var userInfo: [String: Any] = [Self.statusCodeKey: next.statusCode]
        if let displayText = next.displayText {
            userInfo[Self.statusTextKey] = displayText
        }
        // `object: self` so an observer can bind to one router. A host that observes with
        // `object: nil` sees every post, exactly as before; inside the test suite, where several
        // routers run concurrently in one process, that distinction is what makes an assertion about
        // "the first status" mean the first status *this* router sent.
        NotificationCenter.default.post(name: Self.statusNotification, object: self, userInfo: userInfo)
        if let displayText = next.displayText {
            PopopxMeshLog.route.notice(
                "🪧 status \(next.statusCode, privacy: .public): \(displayText, privacy: .public)"
            )
        }
    }

    private func unsubscribeStatus(_ id: UUID) {
        statusSubscriptions[id] = nil
    }
}

// MARK: - Reading a mesh refusal

extension PopopxMeshSendError {
    /// The refusal in the router's own words, because a queue entry that says nothing about why it is
    /// sitting there is indistinguishable from a bug.
    var failureReason: String {
        "failure=\(failure) message=\(messageId.prefix(8))"
    }
}
