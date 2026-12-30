//
//  PopopxInputBar.swift
//  POPOPX (iOS)
//
//  [Phase 5 · conversation input bar] A frosted-glass-backed pop-up input bar + the "smart routing" seam.
//
//  This is a **host-owned** layer, not a replacement for `ComposeView`. Today the conversation page hangs the composer
//  on it at `Shared/Views/Chat/ChatView.swift:237`-`:245`, with 7 arguments actually passed (`chat`, `im`,
//  `$composeState`、`$showCommandsMenu`、`$keyboardVisible`、`$keyboardHiddenDate`、`$selectedRange`），
//  while `ComposeView.swift` is 2732 lines and the `Shared/Views/Chat/ComposeMessage/` directory holds 13 files in total;
//  the real text field is `NativeTextEditor` (`SendMessageView.swift:67`, the struct at :16, built by
//  `ComposeView.swift:1160 sendMessageView(_:placeholder:sendToConnect:)`). In multi-selection mode the conversation page
//  also swaps it for `SelectedItemsBottomToolbar` (`ChatView.swift:247`). So this file:
//  ① neither imports nor rewrites `ComposeState`, it only takes the values the host folded in; ② changes no existing initializer;
//  ③ hands every side effect out through closures. **"Replace it or mount it alongside" is for a human to rule on; this bar can serve either.**
//
//  ── The five wires the host must connect ────────────────────────────────────────────────────────────
//  1. `text`: the host's own draft binding (`composeState.message` works too).
//  2. `context`: fold the nine preconditions of `ComposeState` into a `PopopxComposerContext` (see the field comments of that struct,
//     matching `ComposeView.swift:1324` mentions, the four `:1323` contextItem branches and the three `:1317-1322` preview branches).
//  3. `ttlSeconds` / `onTTLChange`: view-once. **The true value lives with the host**; this bar only reads and reports, it keeps no second copy.
//  4. `onSend`: receives a `PopopxComposerSend` whose `dispatch` has already picked the branch:
//     · `.routeViaMesh(message)` → the host runs `await PopopxOptimisticOutbound.send(message)`, which shows the bubble at once and then routes it
//       (`PopopxMeshKit/…/Router/PopopxMessageRouter.swift:630`); the returned `PopopxRoutedMessage`
//       (:244) is handed to module 7's timeline; this bar **sends nothing itself** and never touches `router.start()`/`stop()` — that is the fuse's
//       business (`Shared/Model/POPOPXAPI.swift:3818` registers the router into killSwitch).
//     · `.hostShouldSend(reason)` → the host takes the original chain (`ComposeView.swift:2193 sendMessage(ttl:sign:)` →
//       `:2202 sendMessageAsync` → `:2231 send(.text…)` → `:2259`/`:2419 send(_ msgs:)` →
//       `apiSendMessages`（`POPOPXAPI.swift:588`）→ `processSendMessageCmd`（:593）→ `chatApiSendCmd`）。
//  5. Keyboard avoidance, the safe area and `keyboardVisible` belong to the host: this bar only draws its own strip and reads no screen constants.
//
//  ── Why the `hostShouldSend` branch must exist (TTL / sign limits, red-line-grade facts)────────────
//  Module 5's public-network leg **is the app's own send**: `PopopxSMPSendRequest` (`PopopxMessageRouter.swift:39`) has only
//  the four fields `messageId / contactId / text / sentAt`, and the app-side implementation composes `.text(request.text)` into a
//  `ComposedMessage`, then calls `apiSendMessages(type: .direct, id: contactId, …)` and does its own `addChatItem`
//  (`POPOPXAPI.swift:3467`-`:3480`). So routing a plain-text direct chat message **does not fork a second network line**;
//  but that leg carries **neither `ttl` nor `sign`** (those two `apiSendMessages` parameters are at `POPOPXAPI.swift:588`),
//  and supports only the contactId of `.direct`. So "hand everything to the router" would silently drop view-once, signatures, group scope, quotes,
//  attachments, @mentions and live messages. That limit is therefore written into the decision table instead of being hidden in view code.
//
//  ── Decision table (`PopopxComposerRouting.dispatch`, pure function, unit-testable)───────────────────────
//  | input | verdict | why |
//  |---|---|---|
//  | draft all whitespace and no attachment carried | `.ignoreEmptyDraft` | neither sends nor hands back, so the host is never called twice; an empty text box that carries an attachment is still sent (`.richContent` → hand back to the host) |
//  | `ttlSeconds != nil` | `.hostShouldSend(.timedMessage)` | the routed leg carries no ttl, so view-once would be dropped |
//  | `requiresSignature` | `.hostShouldSend(.signedMessage)` | same as above, the leg has no sign |
//  | not a direct-chat contact (group / this device's notes / pending acceptance / invalid / not active) | `.hostShouldSend(.notDirectContact)` | of `PopopxRouteTarget` (:102) only `.contactId` can be written to by the public network; a group's scope/sendAsGroup has no place in the request body |
//  | quote / edit / forward / report | `.hostShouldSend(.quotedOrEditing)` | none of these live in the `.text` message |
//  | attachment / link preview / @mention / live | `.hostShouldSend(.richContent)` | same as above |
//  | Cabin master fuse off | `.hostShouldSend(.meshFuseOff)` | the whole mesh is switched off, so a message should not be handed to the mesh router |
//  | binding table not read to the end yet | `.hostShouldSend(.bindingUnknown)` | do not guess the channel on the user's behalf |
//  | no Cabin binding | `.hostShouldSend(.contactNotBoundToMesh)` | the router would only conclude `.notBound` and fall back to SMP, one hop wasted |
//  | radio unavailable | `.hostShouldSend(.radioUnavailable)` | same as above: with `.radioUnavailable` there is no mesh to send over |
//  | neighbour out of window, but the public network is down and module 5 has a carrier in reach | `.routeViaMesh(message)` | the island's uplink: `PopopxMessageRouter.bridgeUplinkAvailable` answers with the router's own gate, and a send it admits goes out as a bridge carrier instead of waiting in a queue nothing can flush |
//  | neighbour out of window otherwise | `.hostShouldSend(.peerOutOfRange)` | with no carrier in reach the only line left is the host's SMP |
//  | none of the above holds: plain text + direct chat + bound + radio on + neighbour reachable | `.routeViaMesh(message)` | at this moment the mesh really can carry it, and only module 5 knows "retransmit concurrently when the public network does not ACK within 3 seconds", "reroute by the original id when delivery fails", "enter the offline fallback queue when both lines are down" |
//
//  ── Channel colours (`Docs/popopx-brand-spec.md` §1.1; inside one control indigo and teal are never both present as equals)──────
//  `PopopxComposerChannel` picks one of three: `.smp` = `brand` + `lock.shield.fill`; `.mesh` = `mesh` background +
//  `onMesh` text (hairline teal used as text has to be drawn with `meshInk`); `.undetermined` = `labelSecondary` grey and **no icon at all**.
//  The grey `clock` means only Cabin relay backlog (`Awaiting relay: N`, the number comes from `router.pendingMessageCount`,
//  `PopopxMessageRouter.swift:863`). Here view-once has words but no glyph: the chat-bubble side already owns
//  the `timer` symbol (`Shared/Views/Chat/ChatItem/CIMetaView.swift:135`), so this bar does not claim a second meaning for it.
//  Green never appears on this bar — it is a one-shot acknowledgement colour.
//  The only accent colour that appears in the "+" panel is indigo's "selected" state (reusing `PopopxCheckbox`'s own tint); no teal appears inside the panel.
//
//  ── When mesh facts are read (no per-keystroke, per-line await allowed)────────────────────────────────────────
//  `PopopxInputBarModel.refresh(contactId:)` reads four things in one batch: `IdentityMappingStore
//  .meshPublicKeyHexes(forContactId:)`（`Identity/IdentityMappingStore.swift:185`）、
//  `PopopxBluetoothHealthJudge`'s `radioState` and `isPeerReachable` (`PopopxMessageRouter.swift:391`,
//  the order of those checks is aligned line by line with module 5's own `predictBluetooth` (:1054-:1063), and the timeout is likewise taken from
//  `PopopxMeshConfig.default.peerReachabilityTimeout`), plus `NetworkStateMonitor.shared.currentPath()`
//  (`Router/NetworkStateMonitor.swift:365`, nil = not reported yet, **never guessed as "online"**). The result is cached as a
//  `PopopxMeshEligibility` value; refresh moments = opening the conversation + the master fuse flipping + one hop every 5 seconds (the hop count is read
//  from the already observed `PopopxMeshStateSource.state` synchronously, which produces no hop).
//
//  All design values come from Shared/Theme/PopopxTheme.swift and the controls from Shared/Components/; this file has no bare colour values,
//  no AppTheme styles, no home-grown button styles, and no bare `UIScreen` constants.
//
//  ⚠️ Xcode project integration: this file must be dragged into the POPOPX (iOS) target by hand (the iron rule forbids scripts from touching project.pbxproj).
//

import Combine
import SwiftUI
import UIKit
import POPOPXChat
import PopopxMeshKit
import PopopxMeshUI

// MARK: - Send preconditions folded in by the host

/// All preconditions of "what this line is about to send" other than the text.
///
/// Deliberately not a wrapper around `ComposeState`: that struct (`ComposeView.swift:47`) carries `parsedMessage`,
/// `preview`, `contextItem`, `voiceMessageRecordingState` and a whole set of things only the old composer understands,
/// while this bar only wants to know "can this be handed to module 5".
struct PopopxComposerContext: Hashable {
    /// The SMP address of the direct-chat contact. `nil` = this conversation has no contactId (group / this device's notes / a contact pending acceptance / invalid data).
    var contactId: Int64?
    /// `ChatInfo.direct(contact:)` with the contact `active` (`POPOPXChat/ChatTypes.swift:1995`) —
    /// only this kind of conversation has a queue on the server that can be written to.
    var isDirectContact = false
    /// A paired ESP32 hardware-node contact: its chat talks over BLE, never through the mesh router.
    var isHardwareContact = false
    /// The draft carries an attachment (image / file / voice / multimedia).
    var hasAttachments = false
    /// The draft's attachment is only photos (`PopopxSecureRoute.isImage`). The top-secret note under the switch then
    /// says what actually happens to a photo - encrypted, burns after the chosen time, metadata stripped, and no
    /// biometrics to open it - instead of the text-only sentence.
    var carriesImage = false
    /// `composeState.preview != .noPreview` (`ComposeView.swift:1317-1322`): a link preview is part of the message body too.
    var hasLinkPreview = false
    /// `contextItem` is one of the four branches quoted / editing / forwarding / reported (`ComposeView.swift:1323`).
    var carriesContextItem = false
    /// `composeState.memberMentions` is not empty (`ComposeView.swift:1324`).
    var hasMentions = false
    /// Live message (live), `ComposeView.swift:1325`.
    var isLiveMessage = false
    /// A signature is required, `ComposeView.swift:1326` (the true value comes from `groupInfo?.useRelays`, the signing action itself is the `send(…sign:)` at `:2410`).
    var requiresSignature = false

    /// The most frequently used case: an active direct-chat contact, plain text, no TTL, no signature.
    static func directContact(_ contactId: Int64) -> PopopxComposerContext {
        var context = PopopxComposerContext()
        context.contactId = contactId
        context.isDirectContact = true
        return context
    }

    /// The conversation is not an active direct chat (group, this device's notes, a contact pending acceptance, data that cannot be read).
    static let outsideDirectContact = PopopxComposerContext()
}

// MARK: - A snapshot of the mesh facts

/// The mesh facts read in one batch. A value type: the decision table only reads it, and the view never awaits it on the render path.
struct PopopxMeshEligibility: Equatable {
    /// The Cabin master fuse (`PopopxMeshRuntime.isFuseOn`, `POPOPXAPI.swift:3740`).
    var fuseOn = false
    /// Whether the binding table has been read to the end. While it has not, any channel conclusion is premature.
    var bindingLoaded = false
    /// This contact's Cabin public key (with several bindings the first one is taken, the same choice module 5's `resolveBinding` makes).
    var meshPublicKeyHex: String?
    /// This device's radio, module 4's conclusion.
    var radioState: PopopxBluetoothState = .unknown
    /// The advance prediction — the conclusion of the same rule module 5's `predictBluetooth` uses.
    var prediction: PopopxBluetoothPrediction = .notBound
    /// The public network: `true` connected, `false` disconnected, `nil` = `NWPathMonitor` has not reported yet (module 5 does not guess "online" either).
    var networkConnected: Bool?
    /// The number of messages already in the offline fallback queue that have not received an ACK — the only data source of the grey `clock`.
    var queuedCount = 0
    /// Module 5's latest routing verdict. Used only to follow a relay timeout that already stepped over to Bluetooth for this same peer.
    var routingStatus: PopopxRoutingStatus = .pathUnknown
    /// Module 5's own answer to "could an offline send to this peer leave over the bridge uplink right
    /// now" (`PopopxMessageRouter.bridgeUplinkAvailable`). Only read when the peer is past the direct
    /// range: it is what separates a send the router would flood from one it would park.
    var bridgeUplinkAvailable = false

    /// The peer whose relay attempt has already fallen back to Bluetooth, when module 5 says so.
    var relayFallbackPeerKey: String? {
        switch routingStatus {
        case let .dualChannel(peerMeshPublicKeyHex): return peerMeshPublicKeyHex
        case let .meshOnly(peerMeshPublicKeyHex): return peerMeshPublicKeyHex
        default: return nil
        }
    }

    /// Whether Bluetooth can carry a message away at this moment.
    var isMeshCapable: Bool {
        if case .reachable = prediction { return true }
        return allowsBridgeUplink
    }

    /// The peer is past the direct range, but module 5 has a carrier in reach and the public network is
    /// down, so the mesh — not the silent queue — is the only way out. The rule itself is module 5's
    /// (`PopopxBridgeUplinkAdmission`), so this seam cannot promise a route the router then parks.
    var allowsBridgeUplink: Bool {
        PopopxBridgeUplinkAdmission.takesUplink(
            prediction: prediction,
            networkConnected: networkConnected,
            bridgeUplinkAvailable: bridgeUplinkAvailable
        )
    }

    /// The neighbour public key the prediction names (carried by both `.reachable` and `.peerOutOfRange`, `peerKey` at :211).
    var reachableMeshKey: String? { prediction.peerKey }

    static let notLoaded = PopopxMeshEligibility()
}

// MARK: - The verdict

/// The reasons for handing back to the host. Each one corresponds to a parameter genuinely missing on module 5's public-network leg, or to a real mesh fact.
enum PopopxHostSendReason: Hashable {
    /// View-once: the `ttl` of `apiSendMessages` (`POPOPXAPI.swift:588`) has no place in `PopopxSMPSendRequest`.
    case timedMessage(seconds: Int)
    /// Signed message: same as above, the leg carries no `sign`.
    case signedMessage
    /// Not an active direct-chat contact: only the one address `.contactId` can be written to by the public network.
    case notDirectContact
    /// Quote / edit / forward / report.
    case quotedOrEditing
    /// Attachment / link preview / @mention / live message.
    case richContent
    /// The Cabin master fuse is off.
    case meshFuseOff
    /// The binding table has not been read to the end yet.
    case bindingUnknown
    /// This contact has no Cabin binding.
    case contactNotBoundToMesh
    /// This device's radio is unavailable.
    case radioUnavailable(PopopxBluetoothState)
    /// Bound, but no neighbour has been heard inside the 15-second window and no bridge carrier is in
    /// reach either, so handing it to module 5 would only park it.
    case peerOutOfRange

    /// Only the two the user can make sense of come with an explanation; the rest are internal conclusions and do not disturb them.
    ///
    /// `NSLocalizedString` is used here deliberately instead of `Text("…")`: `explanation` returns `String?`,
    /// the host (`ProfileAutoSender.meshBlockText`) takes it away as a plain string, and it lands on the `Text(verbatim:)` side.
    /// The keys are still the English source sentences, the same table as the app-wide `Text("Send")` convention.
    var explanation: String? {
        switch self {
        case let .timedMessage(seconds):
            return String(
                format: NSLocalizedString("Burn after reading · %@", comment: "composer channel strip"),
                PopopxComposerRouting.durationText(seconds)
            )
        case .richContent: return NSLocalizedString("Attachments and previews do not go over Bluetooth Mesh", comment: "composer channel strip")
        case .quotedOrEditing: return NSLocalizedString("Quotes and edits do not go over Bluetooth Mesh", comment: "composer channel strip")
        case .signedMessage: return NSLocalizedString("Signed messages do not go over Bluetooth Mesh", comment: "composer channel strip")
        case .meshFuseOff, .bindingUnknown, .contactNotBoundToMesh, .radioUnavailable, .peerOutOfRange, .notDirectContact:
            return nil
        }
    }
}

/// Who a send ultimately belongs to. This enum is the "seam" itself: verdicts are kept apart from side effects, and the verdict is unit-testable.
enum PopopxComposerDispatch: Hashable {
    /// Handed to module 5: the host runs `await PopopxOptimisticOutbound.send(message)`, which inserts the optimistic bubble on the tap frame and then calls `router.send(message)` (`PopopxMessageRouter.swift:630`).
    case routeViaMesh(PopopxOutboundMessage)
    /// Handed back to the host unchanged, with the reason why it cannot be routed.
    case hostShouldSend(reason: PopopxHostSendReason)
    /// Empty draft: nothing happens.
    case ignoreEmptyDraft

    var isRouted: Bool {
        if case .routeViaMesh = self { return true }
        return false
    }

    /// The reason for handing back to the host; nil for the other two cases.
    var hostReason: PopopxHostSendReason? {
        if case let .hostShouldSend(reason) = self { return reason }
        return nil
    }
}

/// Which channel will carry the next message away — the only source of the send key's accent colour.
enum PopopxComposerChannel: Hashable {
    /// Public-network SMP (indigo).
    case smp
    /// Cabin Bluetooth (teal). `hops` is the hop count the mesh measured, nil = the hop count is not known yet.
    case mesh(hops: Int?)
    /// The public-network state has not been reported and Bluetooth is already a candidate — no guessing on the user's behalf.
    case undetermined
}

/// The payload of `onSend`: the verdict plus the preconditions at the moment of the verdict, so the host can reproduce this conclusion exactly.
struct PopopxComposerSend: Hashable {
    let text: String
    let context: PopopxComposerContext
    let ttlSeconds: Int?
    /// The top-secret tier's on-screen dwell time in seconds; nil = this is not a top-secret message.
    ///
    /// and `ttlSeconds` **are two independent values that must not be merged**: that field is "how long until the message disappears from the server" on the SMP side,
    /// this one is "how long plaintext is allowed to stay on the recipient's screen". They are enforced by different modules and can be on at the same time
    /// (a message that is both view-once over the public network and view-once on screen is a legitimate combination).
    /// In the payload file, `PopopxSecureCopy.ttlOptions` refusing to reuse `durationOptions` is the same reason seen from the other side.
    let secureTTLSeconds: Int?
    let dispatch: PopopxComposerDispatch
    let channel: PopopxComposerChannel

    init(
        text: String,
        context: PopopxComposerContext,
        ttlSeconds: Int?,
        secureTTLSeconds: Int? = nil,
        dispatch: PopopxComposerDispatch,
        channel: PopopxComposerChannel
    ) {
        self.text = text
        self.context = context
        self.ttlSeconds = ttlSeconds
        self.secureTTLSeconds = secureTTLSeconds
        self.dispatch = dispatch
        self.channel = channel
    }
}

/// Duration tiers must be drawable by the same row of chips: view-once and top-secret use the same control, only the data and the landing point differ.
/// The two types each stay in their own file (`PopopxComposerDurationOption` in this file,
/// `PopopxSecureTTLOption` in the top-secret payload file); this protocol is their only intersection.
protocol PopopxDurationOption {
    var seconds: Int { get }
    var title: String { get }
}

extension PopopxComposerDurationOption: PopopxDurationOption {}
extension PopopxSecureTTLOption: PopopxDurationOption {}

/// A row of duration chips. Moved out of `disappearingBlock` verbatim (every modifier unchanged),
/// so that the top-secret tier does not have to be copied a second time — two rows of chips looking different is the harder bug to track down.
private struct PopopxDurationChips<Option>: View where Option: PopopxDurationOption & Identifiable {
    let options: [Option]
    let selectedSeconds: Int
    /// `LocalizedStringKey` rather than `String`: this field is a VoiceOver label, and a bare `String` does not enter the localisation tables.
    let label: LocalizedStringKey
    let onSelect: (Int) -> Void

    var body: some View {
        HStack(spacing: PopopxMetrics.spaceXS) {
            ForEach(options) { option in
                let isSelected = selectedSeconds == option.seconds
                Button {
                    PopopxHaptics.selection()
                    onSelect(option.seconds)
                } label: {
                    // `title`'s protocol signature is `String` (the top-secret tier in the payload file uses it too),
                    // so it is looked up explicitly as a key here; a miss just shows it verbatim, the same behaviour as before the change.
                    Text(LocalizedStringKey(option.title))
                        .font(PopopxType.meta)
                        .foregroundStyle(isSelected ? PopopxPalette.onBrand : PopopxPalette.labelSecondary)
                        .lineLimit(1)
                        .frame(minWidth: PopopxMetrics.space2XL, minHeight: PopopxMetrics.minHitTarget)
                        .background(
                            isSelected ? PopopxPalette.brand : Color.clear,
                            in: .rect(cornerRadius: PopopxMetrics.radiusChip)
                        )
                        .overlay(
                            RoundedRectangle(cornerRadius: PopopxMetrics.radiusChip)
                                .strokeBorder(
                                    isSelected ? Color.clear : PopopxPalette.labelHint,
                                    lineWidth: PopopxMetrics.hairline
                                )
                        )
                        .contentShape(Rectangle())
                }
                .buttonStyle(PopopxPressButtonStyle(feedback: nil))
                .accessibilityAddTraits(isSelected ? .isSelected : [])
            }
            Spacer(minLength: PopopxMetrics.spaceXS)
        }
        .accessibilityElement(children: .contain)
        .accessibilityLabel(Text(label))
    }
}

/// One view-once tier. Made a struct rather than a labelled tuple: the key path of `ForEach(…, id: \.seconds)` cannot reach tuple members.
struct PopopxComposerDurationOption: Hashable, Identifiable {
    let seconds: Int
    let title: String

    var id: Int { seconds }
}

// MARK: - The decision table (pure function)

/// No state, no side effects: the entire decision table lives here, and the view only draws it.
enum PopopxComposerRouting {
    /// The view-once tiers, identical to the three tiers in the old composer's send-key menu (`SendMessageView.swift:199`-`:201`).
    static let durationOptions: [PopopxComposerDurationOption] = [
        .init(seconds: 30, title: "30 seconds"),
        .init(seconds: 60, title: "1 minute"),
        .init(seconds: 300, title: "5 minutes")
    ]

    /// The default tier when the host has never chosen one, taken straight from the persisted value the app already has (`SettingsView.swift:230`).
    static var fallbackDurationSeconds: Int {
        customDisappearingMessageTimeDefault.get()
    }

    /// The duration phrase. It returns `String` (taken away by `explanation` and by the host), so the table is queried with `NSLocalizedString`
    /// + `String(format:)` here, not the implicit key of `Text("…")`. The order of `%@`/`%lld` matches the whole table.
    static func durationText(_ seconds: Int) -> String {
        if seconds % 86_400 == 0 { return String(format: NSLocalizedString("%lld days", comment: "composer duration"), seconds / 86_400) }
        if seconds % 3_600 == 0 { return String(format: NSLocalizedString("%lld hours", comment: "composer duration"), seconds / 3_600) }
        if seconds % 60 == 0 { return String(format: NSLocalizedString("%lld minutes", comment: "composer duration"), seconds / 60) }
        return String(format: NSLocalizedString("%lld seconds", comment: "composer duration"), seconds)
    }

    /// The core of the decision table: whether this draft can be handed to module 5 at this moment. `nil` = it can.
    ///
    /// Its separation from `dispatch` has a reason: the channel strip asks this on every redraw, while minting a `messageId` should only happen
    /// When a message is really being handed off.
    static func hostReason(
        context: PopopxComposerContext,
        eligibility: PopopxMeshEligibility,
        ttlSeconds: Int?
    ) -> PopopxHostSendReason? {
        if context.isHardwareContact {
            return .notDirectContact
        }
        if let ttlSeconds {
            return .timedMessage(seconds: ttlSeconds)
        }
        if context.requiresSignature {
            return .signedMessage
        }
        guard context.isDirectContact, context.contactId != nil else {
            return .notDirectContact
        }
        if context.carriesContextItem {
            return .quotedOrEditing
        }
        if context.hasAttachments || context.hasLinkPreview || context.hasMentions || context.isLiveMessage {
            return .richContent
        }
        guard eligibility.fuseOn else {
            return .meshFuseOff
        }
        guard eligibility.bindingLoaded else {
            return .bindingUnknown
        }
        switch eligibility.prediction {
        case .notBound: return .contactNotBoundToMesh
        case let .radioUnavailable(state): return .radioUnavailable(state)
        // Past the direct range is only a reason to hand back when there is nobody to carry the frame
        // either: with the public network down and a neighbour in reach, module 5 floods the bridge
        // carrier instead, and keeping that send away from it is what made the island silent.
        case .peerOutOfRange: return eligibility.allowsBridgeUplink ? nil : .peerOutOfRange
        case .reachable: return nil
        }
    }

    /// the verdict. **The order is meaningful**: first rule out the cases where "the router silently drops things" (TTL, signing, non-direct chat, rich content),
    /// then look at the mesh facts themselves. Reversing the order would let a view-once message enter the mesh queue first.
    static func dispatch(
        text: String,
        context: PopopxComposerContext,
        eligibility: PopopxMeshEligibility,
        ttlSeconds: Int?,
        messageId: String = PopopxOutboundMessage.newMessageId()
    ) -> PopopxComposerDispatch {
        let blankDraft = text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        // An empty draft is not the same as "nothing to send": a draft carrying an attachment (image / file / voice) has an empty text box by nature,
        // while the old path's `ComposeState.sendEnabled` returns true for every one of these. Ignoring them across the board would mean
        // that this seam can never send an attachment without text.
        if blankDraft && !context.hasAttachments {
            return .ignoreEmptyDraft
        }
        if let reason = hostReason(context: context, eligibility: eligibility, ttlSeconds: ttlSeconds) {
            return .hostShouldSend(reason: reason)
        }
        // `hostReason` has already confirmed contactId is non-empty; this only unwraps the optional value, it is not a new branch.
        guard let contactId = context.contactId else {
            return .hostShouldSend(reason: .notDirectContact)
        }
        return .routeViaMesh(
            PopopxOutboundMessage(
                messageId: messageId,
                target: .contactId(contactId),
                text: text
            )
        )
    }

    /// The channel verdict. Note that it is wider than `dispatch`: with an empty draft it still has to answer "which route would a send right now take",
    /// because that information is a state, not a verdict about one particular message.
    static func channel(eligibility: PopopxMeshEligibility, ttlSeconds: Int?, hops: Int?) -> PopopxComposerChannel {
        guard ttlSeconds == nil, eligibility.fuseOn, eligibility.isMeshCapable else { return .smp }
        let relayFellBack = eligibility.relayFallbackPeerKey != nil
            && eligibility.relayFallbackPeerKey == eligibility.reachableMeshKey
        switch eligibility.networkConnected {
        case true: return relayFellBack ? .mesh(hops: hops) : .smp
        case false: return .mesh(hops: hops)
        case nil: return relayFellBack ? .mesh(hops: hops) : .undetermined
        }
    }
}

// MARK: - Batch reading the mesh facts

/// The input bar's state layer: it does only two things - read the mesh facts once in a batch and cache them, and hand the conclusion to the decision table.
///
/// Testability lives here: replacing `resolver` with a closure lets you feed any snapshot, with no radio, no session and no router needed.
@MainActor
final class PopopxInputBarModel: ObservableObject {
    /// The one cached copy of the mesh facts.
    @Published private(set) var eligibility = PopopxMeshEligibility.notLoaded
    /// Whether the table is being read (used only to draw "channel pending"; it takes no part in the verdict - the verdict looks at `bindingLoaded`).
    @Published private(set) var isResolving = false

    /// Injection point. `nil` = use the real runtime (`resolveFromRuntime`).
    var resolver: (@MainActor (Int64?) async -> PopopxMeshEligibility)?

    /// One tick every 5 s, only so that "a neighbour has gone quiet past the window" fades away on its own; the same cadence as the message list page
    /// （`Shared/Features/Chats/ChatsListView.swift:187`、`:502`）。
    static let pollIntervalSeconds: Double = 5

    func refresh(contactId: Int64?) async {
        isResolving = true
        let next: PopopxMeshEligibility
        if let resolver {
            next = await resolver(contactId)
        } else {
            next = await Self.resolveFromRuntime(contactId: contactId)
        }
        eligibility = next
        isResolving = false
    }

    /// Refreshes repeatedly until this `Task` is cancelled (session switched, master kill switch flipped, input bar left the screen).
    func poll(contactId: Int64?) async {
        while !Task.isCancelled {
            try? await Task.sleep(for: .seconds(Self.pollIntervalSeconds))
            guard !Task.isCancelled else { break }
            await refresh(contactId: contactId)
        }
    }

    /// Follows module 5's routing verdict while the bar is mounted, so a relay timeout that
    /// already stepped over to Bluetooth flips the capsule without waiting for the next poll.
    func observeRouting() async {
        let stream = await PopopxMeshRuntime.shared.router.statusChanges()
        for await status in stream {
            if Task.isCancelled { break }
            var next = eligibility
            next.routingStatus = status
            if next != eligibility { eligibility = next }
        }
    }

    /// One batched read, four hops at most, happening only when the session opens and on the 5 s tick - never on the keypress path.
    ///
    /// The ordering of the verdicts copies module 5's `predictBluetooth` (`PopopxMessageRouter.swift:1054`-`:1063`) exactly:
    /// no binding → `.notBound`; radio unavailable → `.radioUnavailable`; ask reachability one by one and stop at the first one that is really reachable;
    /// all unreachable → `.peerOutOfRange(first)`. It also uses **the same judge and the same timeout**,
    /// so this seam's conclusion cannot tell a different story from the router's own conclusion.
    static func resolveFromRuntime(contactId: Int64?) async -> PopopxMeshEligibility {
        let runtime = PopopxMeshRuntime.shared
        var snapshot = PopopxMeshEligibility()
        snapshot.fuseOn = runtime.isFuseOn
        guard runtime.isFuseOn, let contactId else {
            // Master switch off, or this session has no contact: the binding table is not read and `bindingLoaded` stays false.
            return snapshot
        }
        let judge = PopopxBluetoothHealthJudge(monitor: runtime.healthMonitor)
        var hexes = await runtime.mappingStore.meshPublicKeyHexes(forContactId: contactId)
        if hexes.isEmpty {
            let fingerprints = await runtime.mappingStore.fingerprintBindings(forContactId: contactId)
            if !fingerprints.isEmpty {
                for hex in await judge.observedMeshPublicKeyHexes() {
                    guard let key = Data(popopxHex: hex) else { continue }
                    let fingerprint = PopopxMeshIdentity.fingerprintHex(publicKey: key)
                    guard let bound = fingerprints.first(where: { $0.meshFingerprintHex == fingerprint }) else { continue }
                    if (try? await runtime.mappingStore.bind(
                        contactId: contactId,
                        meshPublicKeyHex: hex,
                        nickname: bound.nickname,
                        meshFingerprintHex: fingerprint
                    )) != nil {
                        hexes = await runtime.mappingStore.meshPublicKeyHexes(forContactId: contactId)
                    }
                    break
                }
            }
        }
        snapshot.bindingLoaded = true
        snapshot.meshPublicKeyHex = hexes.first
        let radio = await judge.radioState
        snapshot.radioState = radio
        // nil is left exactly as it is: that means "not reported yet", not "disconnected".
        let online = await NetworkStateMonitor.shared.currentPath()?.isConnected
        snapshot.networkConnected = online
        if hexes.isEmpty {
            snapshot.prediction = .notBound
        } else if !radio.isUsable {
            snapshot.prediction = .radioUnavailable(radio)
        } else {
            var answer = PopopxBluetoothPrediction.peerOutOfRange(peerMeshPublicKeyHex: hexes[0])
            let timeout = PopopxMeshConfig.default.peerReachabilityTimeout
            for hex in hexes where await judge.isPeerReachable(publicKey: hex, timeout: timeout) {
                answer = .reachable(peerMeshPublicKeyHex: hex)
                break
            }
            snapshot.prediction = answer
            // Only the case where module 5 could still take the send over the radio is worth asking
            // about, and only while the public network cannot: an online peer-out-of-range goes SMP.
            if case .peerOutOfRange = answer, online != true {
                snapshot.bridgeUplinkAvailable = await runtime.router.bridgeUplinkAvailable(
                    peerMeshPublicKeyHex: hexes[0],
                    contactId: contactId
                )
            }
        }
        snapshot.queuedCount = await runtime.router.pendingMessageCount
        snapshot.routingStatus = await runtime.router.currentStatus()
        return snapshot
    }
}

// MARK: - Actions of the "+" panel

/// A cell in the WeChat-style function panel. This bar is only responsible for "which one was pressed"; the implementation is entirely in the host.
enum PopopxPlusAction: String, CaseIterable, Identifiable {
    case photo
    case camera
    case file
    case location
    /// The top-secret cell is an **arm switch**, not a picker: it marks this draft as top-secret, and the duration is tuned on the row of chips in that same panel.
    /// So it differs from the other four cells - pressing it does not close the panel (see the one `action != .secure` inside `plusPanel`).
    case secure
    /// The encrypted profile cell is a **send entry**, in the same family as `.location`: pressing it closes the panel and the host presents this send's
    /// mode confirmation sheet (`ProfileSendModeSheet`); the panel itself carries no duration - the profile's duration is a property of "this send",
    /// not of this draft, so it cannot be built as a standing arm switch the way `.secure` is.
    case personalProfile
    /// Compute-point red packet: pressing it closes the panel and the host presents `PopopxSendRedPacketSheet`. It holds in both direct chats and groups,
    /// because the destination is supplied by the session itself (`PopopxPacketDestination` computes it from `ChatInfo`), and the cap on the share count follows the member count.
    case redPacket
    /// Badge gift card: pressing it closes the panel and the host presents `PopopxGiftBadgeCardSheet(contactId:)`.
    /// **Only direct chats should show this cell** - the gift card's redemption receipt travels over the direct-chat connection, and groups and channels have no matching destination,
    /// so the host filters it out with `plusActions` instead of putting up a button that can only report an error (see that parameter in init).
    case giftCard
    /// Compute-credit gift card: pressing it closes the panel and the host presents `PopopxCreditsStoreView(contactId:)` on its gift segment,
    /// where the user picks one of the cards this device holds and the card face grows a "send in this conversation" button.
    /// **Direct chats only**, for the same reason as `.giftCard`: the credit redemption receipt travels over the direct-chat connection,
    /// and a group has no destination for it.
    ///
    /// It opens the credits page instead of a dedicated picker on purpose: the unused-card list, the mint and the code face all already
    /// live there, and a second picker would be a second place that has to keep agreeing with `PopopxP2PVoucherVault` about which cards exist.
    case creditsGiftCard
    /// The schedule-negotiation cell. Pressing it closes the panel and the host presents
    /// `PopopxScheduleComposerSheet`: the user picks 2–4 candidate times (or asks for free windows
    /// from the local calendar — numbers only) and one `popopx.schedule.negotiate.v1` card goes out.
    /// **Direct chats only**, for the same reason as the two gift cells: the signed agreement is a
    /// receipt addressed to one contact, and a group row has no single destination.
    case schedule

    var id: String { rawValue }

    /// The caption of a "+" panel cell. Its type is `LocalizedStringKey` rather than `String`: a bare `String` going into `Text`
    /// does not consult the table, so an English locale would leak Chinese straight through. The English source sentence is the key; the existing translations are looked up in the 16 tables.
    var title: LocalizedStringKey {
        switch self {
        case .photo: return "Album"
        case .camera: return "Camera"
        case .file: return "Files"
        case .location: return "Location"
        case .secure: return "Top secret"
        case .personalProfile: return "Profile page"
        case .redPacket: return "Red packet"
        case .giftCard: return "Gift card"
        case .creditsGiftCard: return "Credits gift card"
        case .schedule: return "Schedule"
        }
    }

    var symbolName: String {
        switch self {
        case .photo: return "photo.on.rectangle.angled"
        case .camera: return "camera.fill"
        case .file: return "folder.fill"
        case .location: return "location.fill"
        case .secure: return "lock.shield.fill"
        case .personalProfile: return "person.text.rectangle.fill"
        case .redPacket: return "gift"
        case .giftCard: return "giftcard.fill"
        // The outline twin of the badge card's filled glyph: two gift cards, one family filled and one outlined, so the panel
        // reads as "the same kind of thing, two kinds of value" without inventing a third metaphor.
        case .creditsGiftCard: return "giftcard"
        case .schedule: return "calendar.badge.clock"
        }
    }
}

// MARK: - Composer marked-text handling

/// The composer's draft is the **committed** body only. While an IME composition is active, UIKit's
/// `text` includes the temporary marked range; every read of the binding must strip it, so a send
/// or a draft save never captures pinyin that has not been confirmed yet.
enum PopopxComposerMarkedText {
    static func markedRange(in textView: UITextView) -> NSRange? {
        guard let marked = textView.markedTextRange else { return nil }
        let start = textView.offset(from: textView.beginningOfDocument, to: marked.start)
        let end = textView.offset(from: textView.beginningOfDocument, to: marked.end)
        guard end >= start else { return nil }
        return NSRange(location: start, length: end - start)
    }

    static func committedText(_ text: String, markedRange: NSRange?) -> String {
        guard let markedRange,
              markedRange.location != NSNotFound,
              markedRange.length > 0 else { return text }
        let ns = text as NSString
        let (rawEnd, overflow) = markedRange.location.addingReportingOverflow(markedRange.length)
        let start = max(0, min(markedRange.location, ns.length))
        let end = max(start, min(overflow ? ns.length : rawEnd, ns.length))
        guard start < end else { return text }
        return ns.replacingCharacters(in: NSRange(location: start, length: end - start), with: "")
    }
}

/// UIKit-backed composer field: the SwiftUI `TextField` binding carries the marked range too, and while
/// marked it swallows an external clear; when focus then resigns the IME commits the pinyin back into the
/// binding. Owning the `UITextView` lets us publish committed text only and drop marked composition when
/// the binding clears externally or focus leaves.
final class PopopxComposerUITextView: UITextView {
    private let placeholderLabel = UILabel()
    private var lastLayoutWidth: CGFloat = 0
    var maxLines = 5
    var isUpdatingFromSwiftUI = false

    override init(frame: CGRect, textContainer: NSTextContainer?) {
        super.init(frame: frame, textContainer: textContainer)
        backgroundColor = .clear
        isOpaque = false
        isScrollEnabled = true
        showsVerticalScrollIndicator = false
        alwaysBounceVertical = false
        textContainerInset = .zero
        textContainer?.lineFragmentPadding = 0
        font = UIFont.preferredFont(forTextStyle: .body)
        adjustsFontForContentSizeCategory = true
        autocapitalizationType = .sentences
        returnKeyType = .send
        accessibilityIdentifier = "popopx.inputBar.textField"
        placeholderLabel.numberOfLines = 1
        placeholderLabel.isAccessibilityElement = false
        placeholderLabel.adjustsFontForContentSizeCategory = true
        addSubview(placeholderLabel)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    var textValue: String { text ?? "" }

    func applyColors(label: UIColor, hint: UIColor, tint: UIColor) {
        textColor = label
        tintColor = tint
        placeholderLabel.textColor = hint
    }

    func setPlaceholder(_ value: String) {
        placeholderLabel.text = value
        placeholderLabel.font = font ?? UIFont.preferredFont(forTextStyle: .body)
        accessibilityLabel = value
        placeholderLabel.isHidden = !textValue.isEmpty
        setNeedsLayout()
    }

    /// Mirrors the SwiftUI binding into the field; an external change (send clear, draft restore, emoji
    /// tap) replaces any active marked composition instead of being swallowed by it.
    func setTextFromBinding(_ value: String) {
        replacingTextDiscardingMarked(value)
    }

    func discardMarkedComposition() {
        guard let markedRange = PopopxComposerMarkedText.markedRange(in: self) else { return }
        let committed = PopopxComposerMarkedText.committedText(textValue, markedRange: markedRange)
        replacingTextDiscardingMarked(committed)
    }

    private func replacingTextDiscardingMarked(_ replacement: String) {
        let wasUpdating = isUpdatingFromSwiftUI
        isUpdatingFromSwiftUI = true
        defer { isUpdatingFromSwiftUI = wasUpdating }
        if markedTextRange != nil { unmarkText() }
        if textValue != replacement { text = replacement }
        let end = (replacement as NSString).length
        if selectedRange != NSRange(location: end, length: 0) {
            selectedRange = NSRange(location: end, length: 0)
        }
        refreshAfterTextMutation()
    }

    func refreshAfterTextMutation() {
        placeholderLabel.isHidden = !textValue.isEmpty
        invalidateIntrinsicContentSize()
        setNeedsLayout()
    }

    func measuredHeight(forWidth width: CGFloat) -> CGFloat {
        let lineHeight = (font ?? UIFont.preferredFont(forTextStyle: .body)).lineHeight
        let maxHeight = ceil(lineHeight * CGFloat(max(1, maxLines)))
        let fitting = sizeThatFits(CGSize(width: max(width, 1), height: CGFloat.greatestFiniteMagnitude)).height
        return min(max(ceil(fitting), 1), maxHeight)
    }

    override var intrinsicContentSize: CGSize {
        let lineHeight = ceil((font ?? UIFont.preferredFont(forTextStyle: .body)).lineHeight)
        let width = bounds.width
        return CGSize(width: UIView.noIntrinsicMetric, height: width > 0 ? measuredHeight(forWidth: width) : lineHeight)
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        let placeholderSize = placeholderLabel.sizeThatFits(CGSize(width: bounds.width, height: CGFloat.greatestFiniteMagnitude))
        placeholderLabel.frame = CGRect(x: 0, y: 0, width: min(bounds.width, ceil(placeholderSize.width)), height: ceil(placeholderSize.height))
        if lastLayoutWidth != bounds.width {
            lastLayoutWidth = bounds.width
            invalidateIntrinsicContentSize()
        }
    }

    @discardableResult
    override func resignFirstResponder() -> Bool {
        discardMarkedComposition()
        return super.resignFirstResponder()
    }
}

private struct PopopxComposerTextEditor: UIViewRepresentable {
    @Binding var text: String
    let focus: FocusState<Bool>.Binding
    let placeholder: String
    let maxLines: Int
    let colorScheme: ColorScheme
    let onSubmit: () -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(self)
    }

    func makeUIView(context: Context) -> PopopxComposerUITextView {
        let field = PopopxComposerUITextView(frame: .zero, textContainer: nil)
        field.delegate = context.coordinator
        field.maxLines = maxLines
        field.setTextFromBinding(text)
        field.setPlaceholder(localizedPlaceholder)
        field.applyColors(label: resolved(PopopxPalette.label), hint: resolved(PopopxPalette.labelHint), tint: resolved(PopopxPalette.brand))
        return field
    }

    func updateUIView(_ field: PopopxComposerUITextView, context: Context) {
        context.coordinator.parent = self
        field.isUpdatingFromSwiftUI = true
        defer { field.isUpdatingFromSwiftUI = false }

        let committed = PopopxComposerMarkedText.committedText(
            field.textValue,
            markedRange: PopopxComposerMarkedText.markedRange(in: field)
        )
        let differs = field.textValue != text
        if differs && (field.markedTextRange == nil || committed != text) {
            field.setTextFromBinding(text)
        }
        field.maxLines = maxLines
        field.setPlaceholder(localizedPlaceholder)
        field.applyColors(label: resolved(PopopxPalette.label), hint: resolved(PopopxPalette.labelHint), tint: resolved(PopopxPalette.brand))

        if focus.wrappedValue {
            if !field.isFirstResponder { field.becomeFirstResponder() }
        } else if field.isFirstResponder {
            field.discardMarkedComposition()
            field.resignFirstResponder()
        }
    }

    func sizeThatFits(_ proposal: ProposedViewSize, uiView: PopopxComposerUITextView, context: Context) -> CGSize? {
        guard let width = proposal.width, width.isFinite, width > 0 else { return nil }
        return CGSize(width: width, height: uiView.measuredHeight(forWidth: width))
    }

    private var localizedPlaceholder: String {
        NSLocalizedString(placeholder, comment: "composer placeholder")
    }

    private func resolved(_ color: Color) -> UIColor {
        UIColor(color).resolvedColor(with: UITraitCollection(userInterfaceStyle: colorScheme == .dark ? .dark : .light))
    }

    final class Coordinator: NSObject, UITextViewDelegate {
        var parent: PopopxComposerTextEditor

        init(_ parent: PopopxComposerTextEditor) {
            self.parent = parent
        }

        func textViewDidChange(_ textView: UITextView) {
            guard let field = textView as? PopopxComposerUITextView else { return }
            field.refreshAfterTextMutation()
            guard !field.isUpdatingFromSwiftUI else { return }
            let committed = PopopxComposerMarkedText.committedText(
                field.textValue,
                markedRange: PopopxComposerMarkedText.markedRange(in: field)
            )
            if parent.text != committed {
                parent.text = committed
            }
        }

        func textViewDidBeginEditing(_ textView: UITextView) {
            guard let field = textView as? PopopxComposerUITextView else { return }
            if !field.isUpdatingFromSwiftUI && !parent.focus.wrappedValue {
                parent.focus.wrappedValue = true
            }
        }

        func textViewDidEndEditing(_ textView: UITextView) {
            guard let field = textView as? PopopxComposerUITextView else { return }
            if !field.isUpdatingFromSwiftUI && parent.focus.wrappedValue {
                parent.focus.wrappedValue = false
            }
        }

        func textView(_ textView: UITextView, shouldChangeTextIn range: NSRange, replacementText text: String) -> Bool {
            guard text == "\n" else { return true }
            if textView.markedTextRange != nil { return false }
            parent.onSubmit()
            return false
        }
    }
}

// MARK: - Input bar

/// The conversation input bar on a frosted-glass base: voice key · self-growing text box · emoji · the "+" function panel (which contains view-once) · send key.
struct PopopxInputBar: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.layoutDirection) private var layoutDirection

    @Binding private var text: String
    /// The composer's focus, owned by the host so one switch drives both the keyboard and the assistant
    /// drawer. It is a passed-in `FocusState` binding, not a private `@FocusState`: the old private value
    /// was attached to a container in `ComposeView` and never followed the real first responder.
    private let focus: FocusState<Bool>.Binding

    @StateObject private var model: PopopxInputBarModel
    @ObservedObject private var runtime: PopopxMeshRuntime
    @ObservedObject private var meshState: PopopxMeshStateSource
    /// The on-device assistant. Held as an observed singleton, the same way this bar already holds the two
    /// mesh singletons, because the confirm gate has to outlive a recomposition of the composer.
    @ObservedObject private var copilot: PopopxCopilotModel

    private let context: PopopxComposerContext
    private let ttlSeconds: Int?
    private let secureTTLSeconds: Int?
    private let isSendEnabled: Bool
    private let placeholder: String
    private let onSend: (PopopxComposerSend) -> Void
    /// The press and the release of the hold-to-record key. The release carries
    /// `cancelled` when the finger slid past the cancel threshold, and `isTap`
    /// when it was a short press without a slide — a tap leaves the recording
    /// running under the control bar instead of ending it.
    private let onVoiceHoldStart: () -> Void
    private let onVoiceHoldEnd: (Bool, Bool) -> Void
    private let onPlusTap: (PopopxPlusAction) -> Void
    private let isIncognito: Bool
    private let onIncognitoChange: (Bool) -> Void
    private let isAgentTaskRunning: Bool
    private let onStopAgentTask: () -> Void
    private let onTTLChange: (Int?) -> Void
    private let onSecureTTLChange: (Int?) -> Void
    /// Which cells are actually drawn in the "+" panel. The default is all of them; the host filters out, per session, the ones that **cannot be sent at all in this session**
    /// (the gift card only holds in direct chats). Deliberately not built as "draw it, then show a hint when it is pressed": one cell fewer is just one entry point fewer,
    /// whereas a cell whose tap buys nothing but a "not possible here" is tricking the user into pressing it.
    private let plusActions: [PopopxPlusAction]
    /// Live-message entry, present only while the host allows it (no live message yet, not editing
    /// a reply, not in voice/media preview). It hangs off the send key's long-press menu when there
    /// is a draft, and gets its own bolt key beside the mic while the draft is empty — the same
    /// reach as the old chain. Never a context menu on the whole bar: that steals the mic's hold.
    private let onLiveMessage: (() -> Void)?
    /// The assistant's read-only view of the thread, fed to `PopopxCopilotModel` in a task rather than in
    /// the view tree, because setting observed state while SwiftUI is computing a body is the one thing
    /// this file must not do.
    private let copilotContext: [String]

    @State private var showsPlusPanel = false
    @State private var showsEmojiTray = false
    @State private var voicePressed = false
    /// True for exactly as long as the mic's DragGesture is alive. SwiftUI resets it even when the
    /// gesture is cancelled (a system alert taking the touch) instead of ending — the one way
    /// `voicePressed` could otherwise stay true and swallow every later press.
    @GestureState private var voiceGestureActive = false
    @State private var voiceCancelArmed = false
    /// Monotonic instant of the current press, so the release can tell a tap
    /// (keep recording under the control bar) from a hold (release sends).
    @State private var voicePressBeganAt: TimeInterval?
    @State private var stopAcknowledged = false

    /// How many lines the text box grows to at most; beyond that it scrolls on its own.
    private static let maxComposerLines = 5

    /// `@MainActor` is there so that init can obtain those two `@MainActor` singletons (`PopopxMeshRuntime.shared`
    /// `POPOPXAPI.swift:3732`、`PopopxMeshStateSource.shared` `PopopxMeshStateSource.swift:161`）——
    /// and the same spelling used by the phase four pages (`Shared/Features/Chats/ChatsListView.swift:189`).
    @MainActor
    init(
        text: Binding<String>,
        focus: FocusState<Bool>.Binding,
        context: PopopxComposerContext = .outsideDirectContact,
        ttlSeconds: Int? = nil,
        secureTTLSeconds: Int? = nil,
        isSendEnabled: Bool = true,
        placeholder: String = "Message…",
        onSend: @escaping (PopopxComposerSend) -> Void,
        onVoiceHoldStart: @escaping () -> Void = {},
        onVoiceHoldEnd: @escaping (Bool, Bool) -> Void = { _, _ in },
        onPlusTap: @escaping (PopopxPlusAction) -> Void = { _ in },
        onTTLChange: @escaping (Int?) -> Void = { _ in },
        onSecureTTLChange: @escaping (Int?) -> Void = { _ in },
        isIncognito: Bool = false,
        onIncognitoChange: @escaping (Bool) -> Void = { _ in },
        isAgentTaskRunning: Bool = false,
        onStopAgentTask: @escaping () -> Void = {},
        plusActions: [PopopxPlusAction] = PopopxPlusAction.allCases,
        onLiveMessage: (() -> Void)? = nil,
        /// The thread's most recent messages, for a summon turn's five-message context window. The composer
        /// does not own the timeline, so the host hands them over when it has them; the default is empty,
        /// which is the `.off` observer's own answer and needs no special case anywhere downstream.
        ///
        /// Copied, never moved: `PopopxInputBarModel` does not see this value and no path from it reaches
        /// `onSend`, so the messages the assistant reads cannot become a message the assistant writes.
        copilotContext: [String] = []
    ) {
        _text = text
        self.focus = focus
        _model = StateObject(wrappedValue: PopopxInputBarModel())
        _runtime = ObservedObject(wrappedValue: PopopxMeshRuntime.shared)
        _meshState = ObservedObject(wrappedValue: PopopxMeshStateSource.shared)
        _copilot = ObservedObject(wrappedValue: PopopxCopilotModel.shared)
        self.copilotContext = copilotContext
        self.context = context
        self.ttlSeconds = ttlSeconds
        self.secureTTLSeconds = secureTTLSeconds
        self.isSendEnabled = isSendEnabled
        self.placeholder = placeholder
        self.onSend = onSend
        self.onVoiceHoldStart = onVoiceHoldStart
        self.onVoiceHoldEnd = onVoiceHoldEnd
        self.onPlusTap = onPlusTap
        self.onTTLChange = onTTLChange
        self.onSecureTTLChange = onSecureTTLChange
        self.isIncognito = isIncognito
        self.onIncognitoChange = onIncognitoChange
        self.isAgentTaskRunning = isAgentTaskRunning
        self.onStopAgentTask = onStopAgentTask
        self.plusActions = plusActions
        self.onLiveMessage = onLiveMessage
    }

    var body: some View {
        VStack(spacing: PopopxMetrics.space2XS) {
            channelStrip
            inputRow
            // The whisper bar is a sibling of the composer, not part of it: it reads `text` and writes
            // nothing to it, and it has no send closure in scope, so a token typed for the assistant can
            // only ever reach the assistant. An Auto-Reply suggestion for this conversation raises the
            // bar too — that draft is the whole point of the default draft mode.
            //
            // Keyboard up = compact strip, keyboard down = the full panel. The two never share the screen:
            // the strip's tap resigns the composer, and the panel appears once the keyboard is gone.
            if assistantPresent {
                if focus.wrappedValue {
                    assistantChip
                } else {
                    PopopxWhisperBar(
                        model: copilot,
                        draft: text,
                        sessionId: String(context.contactId ?? 0),
                        contactId: context.contactId
                    )
                }
            }
            if showsEmojiTray { emojiTray }
            if showsPlusPanel { plusPanel }
        }
        .padding(.top, PopopxMetrics.spaceXS)
        .padding(.bottom, PopopxMetrics.space2XS)
        .padding(.horizontal, PopopxMetrics.spaceS)
        .background {
            Color.clear.popopxGlass(
                .lens,
                in: RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous),
                wash: PopopxPalette.brand
            )
        }
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous)
                .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
        )
        .popopxCardElevation(colorScheme: colorScheme)
        .popopxAnimation(PopopxSpring.snappy, value: showsPlusPanel, reduceMotion: reduceMotion)
        .popopxAnimation(PopopxSpring.snappy, value: showsEmojiTray, reduceMotion: reduceMotion)
        .popopxAnimation(PopopxSpring.snappy, value: focus.wrappedValue, reduceMotion: reduceMotion)
        .popopxAnimation(PopopxSpring.fluid, value: channel, reduceMotion: reduceMotion)
        // Read once when the session opens; when the master switch flips this pair of tasks is restarted (`refresh` itself first clears the old verdict to unread).
        .task(id: context.contactId) {
            copilot.noteHistory(copilotContext)
            await model.refresh(contactId: context.contactId)
        }
        .task(id: runtime.isFuseOn) { await model.poll(contactId: context.contactId) }
        .task(id: runtime.isFuseOn) { await model.observeRouting() }
    }

    // MARK: Assistant vs keyboard

    /// Whether the assistant has anything to show in this conversation. Both entries are read here so the
    /// body's branch and the chip talk about the same condition.
    private var assistantPresent: Bool {
        copilot.showsBar(for: text) || copilot.autoDraft(for: context.contactId) != nil
    }

    /// The assistant while the keyboard is up: one compact strip instead of the full drawer. Tapping it is
    /// the other half of the handoff — resign the composer first, and the suggestion panel appears once
    /// the keyboard is down. The label is the sheet's own title, so no new copy is needed.
    private var assistantChip: some View {
        Button {
            focus.wrappedValue = false
            PopopxHaptics.selection()
        } label: {
            HStack(spacing: PopopxMetrics.spaceXS) {
                Image(systemName: "sparkles")
                    .font(PopopxType.caption)
                    .accessibilityHidden(true)
                Text(PopopxCopilotCopy.sheetTitle)
                    .font(PopopxType.caption)
                    .lineLimit(1)
                Spacer(minLength: 0)
                Image(systemName: "chevron.up")
                    .font(PopopxType.caption)
                    .accessibilityHidden(true)
            }
            .foregroundStyle(PopopxPalette.labelSecondary)
            .padding(.horizontal, PopopxMetrics.spaceS)
            .frame(maxWidth: .infinity, minHeight: 32, alignment: .leading)
            .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                    .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
            )
            .contentShape(Rectangle())
        }
        .buttonStyle(PopopxPressButtonStyle(feedback: .light))
        .accessibilityLabel(Text(PopopxCopilotCopy.sheetTitle))
        .accessibilityIdentifier("popopx.inputBar.assistantChip")
    }

    // MARK: Channel strip

    private var channel: PopopxComposerChannel {
        PopopxComposerRouting.channel(
            eligibility: model.eligibility,
            ttlSeconds: ttlSeconds,
            hops: currentHops
        )
    }

    /// The hop count is read synchronously from the already observed mesh snapshot, so it produces no actor hop (`peer(withHex:)` is at PopopxMeshStateSource.swift:56).
    private var currentHops: Int? {
        guard let hex = model.eligibility.reachableMeshKey else { return nil }
        return meshState.state.peer(withHex: hex)?.hopCount
    }

    /// The half of the verdict that the channel strip asks on every redraw (no messageId is minted - there is no "this message" yet).
    private var hostSendReason: PopopxHostSendReason? {
        PopopxComposerRouting.hostReason(
            context: context,
            eligibility: model.eligibility,
            ttlSeconds: ttlSeconds
        )
    }

    /// The send key's graphic follows only the **channel**, not "who gets to send it": in this product teal has always meant "Bluetooth took this one away",
    /// not "module 5 got hold of it" (the verdict is in the `dispatch` of `onSend`, for the host to read itself).
    private var sendSymbolName: String {
        if case .mesh = channel { return "antenna.radiowaves.left.and.right" }
        return "arrow.up"
    }

    @ViewBuilder private var channelStrip: some View {
        let note = stripNote
        if note != nil || model.eligibility.queuedCount > 0 {
            HStack(spacing: PopopxMetrics.spaceXS) {
                channelBadge
                if model.eligibility.queuedCount > 0 {
                    // A grey clock says exactly one thing: Cabin relay backlog.
                    Label("Awaiting relay: \(model.eligibility.queuedCount)", systemImage: "clock")
                        .font(PopopxType.metricSmall)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .accessibilityLabel(Text("Mesh relay backlog: \(model.eligibility.queuedCount) messages"))
                }
                Spacer(minLength: PopopxMetrics.spaceXS)
            }
            .padding(.leading, PopopxMetrics.space2XS)
        }
    }

    @ViewBuilder private var channelBadge: some View {
        switch channel {
        case .smp:
            Label("Online encryption · SMP", systemImage: "lock.shield.fill")
                .font(PopopxType.microTag)
                .foregroundStyle(PopopxPalette.brand)
        case .mesh:
            Label("Bluetooth direct", systemImage: "antenna.radiowaves.left.and.right")
                .font(PopopxType.microTag)
                .foregroundStyle(PopopxPalette.meshInk)
        case .undetermined:
            // We do not guess the channel on the user's behalf, so this deliberately gets no icon and no accent color.
            Text(model.isResolving ? "Reading mesh bindings…" : "Channel undetermined")
                .font(PopopxType.microTag)
                .foregroundStyle(PopopxPalette.labelSecondary)
        }
    }

    /// The one line of explanation beyond the accent color (grey, never competing with the accent color for the second color inside the same control).
    /// The same reason as `PopopxHostSendReason.explanation`: it returns `String?`, so the table lookup goes through `NSLocalizedString`.
    private var stripNote: String? {
        if let reason = hostSendReason { return reason.explanation }
        switch channel {
        case .smp:
            // When the public network is up and Bluetooth can also reach directly, say clearly that mesh is only a resend / fallback (module 5's 3 second rule).
            return model.eligibility.isMeshCapable && model.eligibility.networkConnected == true
                ? NSLocalizedString("If the internet does not acknowledge within 3 seconds it is also sent over Bluetooth", comment: "composer channel strip")
                : nil
        case .mesh:
            if model.eligibility.networkConnected == true {
                let key = model.eligibility.reachableMeshKey ?? ""
                return String(
                    format: NSLocalizedString("The public network is slow — also sending over Bluetooth mesh (%@)", comment: "composer channel strip"),
                    String(key.prefix(8))
                )
            }
            return NSLocalizedString("No internet connection; this message will be relayed over Bluetooth", comment: "composer channel strip")
        case .undetermined:
            return nil
        }
    }

    // MARK: Main rows

    /// One full-width writing row above one fixed toolbar row. The first row is the only place the
    /// draft lives; the second row never grows with the text, so the primary key stays under the
    /// thumb no matter how many lines the draft takes.
    private var inputRow: some View {
        VStack(spacing: PopopxMetrics.space2XS) {
            composerField
            toolbarRow
        }
    }

    private var composerField: some View {
        HStack(spacing: PopopxMetrics.space2XS) {
            PopopxComposerTextEditor(
                text: $text,
                focus: focus,
                placeholder: placeholder,
                maxLines: Self.maxComposerLines,
                colorScheme: colorScheme,
                onSubmit: send
            )
            .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget, alignment: .leading)
            if !text.isEmpty {
                Button {
                    text = ""
                    PopopxHaptics.impact(.light)
                } label: {
                    Image(systemName: "xmark.circle.fill")
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .frame(width: PopopxMetrics.minHitTarget, height: PopopxMetrics.minHitTarget)
                        .contentShape(Rectangle())
                }
                .buttonStyle(PopopxPressButtonStyle(feedback: nil))
                .accessibilityLabel(Text("Clear message"))
                .accessibilityIdentifier("popopx.inputBar.clearButton")
            }
        }
        .padding(.leading, PopopxMetrics.spaceS)
        .padding(.trailing, text.isEmpty ? PopopxMetrics.spaceS : PopopxMetrics.space2XS)
        .padding(.vertical, PopopxMetrics.space2XS)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                .strokeBorder(
                    focus.wrappedValue ? PopopxPalette.hairlineInner : Color.clear,
                    lineWidth: PopopxMetrics.hairline
                )
        )
    }

    private var toolbarRow: some View {
        HStack(spacing: PopopxMetrics.spaceXS) {
            PopopxBarKey(
                symbol: "face.smiling",
                label: "Emoji",
                active: showsEmojiTray
            ) {
                showsPlusPanel = false
                showsEmojiTray.toggle()
                if showsEmojiTray { focus.wrappedValue = false }
                PopopxHaptics.selection()
            }

            PopopxBarKey(
                symbol: showsPlusPanel ? "xmark" : "plus",
                label: showsPlusPanel ? "Hide functions" : "More functions",
                active: showsPlusPanel
            ) {
                showsEmojiTray = false
                showsPlusPanel.toggle()
                if showsPlusPanel { focus.wrappedValue = false }
                PopopxHaptics.selection()
            }
            .accessibilityIdentifier("popopx.inputBar.plusButton")

            PopopxBarKey(
                symbol: "flame",
                label: ttlSeconds == nil ? "Burn after reading" : "Burn after reading on",
                active: ttlSeconds != nil
            ) {
                disappearingSwitch.wrappedValue.toggle()
            }

            PopopxBarKey(
                symbol: isIncognito ? "eye.slash.fill" : "eye.slash",
                label: isIncognito ? "Incognito send on" : "Incognito send",
                active: isIncognito
            ) {
                onIncognitoChange(!isIncognito)
                PopopxHaptics.selection()
            }
            .accessibilityIdentifier("popopx.inputBar.incognitoButton")

            // The quick entry goes straight to the album; `+` above keeps the full picker panel,
            // including camera and files, so neither entry has to become a menu.
            PopopxBarKey(
                symbol: "photo.on.rectangle",
                label: "Quick attachment",
                active: false
            ) {
                closeTrays()
                PopopxHaptics.selection()
                onPlusTap(.photo)
            }
            .accessibilityIdentifier("popopx.inputBar.quickAttachmentButton")

            Spacer(minLength: 0)
            if let onLiveMessage, draftIsEmpty && !isAgentTaskRunning {
                PopopxBarKey(symbol: "bolt.fill", label: "Send live message", active: false) {
                    onLiveMessage()
                }
                .accessibilityIdentifier("popopx.inputBar.liveMessageButton")
            }
            primaryKey
        }
    }

    /// What the primary key's two forms agree on for "nothing to send": the text is blank and no
    /// attachment/preview is staged. The voice gesture forces the voice key on top of this, so the
    /// key never swaps out from under a finger while the recording it started spins up.
    private var draftIsEmpty: Bool {
        text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && !context.hasAttachments
    }

    @ViewBuilder private var primaryKey: some View {
        if !voicePressed && isAgentTaskRunning {
            stopKey
        } else if voicePressed || draftIsEmpty {
            voiceKey
        } else {
            sendKey
        }
    }

    /// A running agent owns the primary key while the draft is empty. The square is deliberately
    /// not a toggle: it sends one signed `cancel` and then shows a checkmark, because a second
    /// press before the agent's next frame would otherwise sign a duplicate stop.
    private var stopKey: some View {
        Button {
            guard !stopAcknowledged else { return }
            stopAcknowledged = true
            PopopxHaptics.impact(.heavy)
            onStopAgentTask()
            Task { @MainActor in
                // The host hides the key at 1.2 s; the local flag resets a touch later so a losing
                // race cannot flash the red square for one frame on the way out.
                try? await Task.sleep(for: .seconds(1.5))
                stopAcknowledged = false
            }
        } label: {
            Image(systemName: stopAcknowledged ? "checkmark" : "stop.fill")
                .font(PopopxType.emphasis)
                .foregroundStyle(PopopxPalette.onDanger)
                .frame(width: PopopxMetrics.minHitTarget, height: PopopxMetrics.minHitTarget)
                .background(PopopxPalette.danger, in: Circle())
                .contentShape(Circle())
        }
        .buttonStyle(PopopxPressButtonStyle(feedback: nil))
        .accessibilityLabel(Text(stopAcknowledged
            ? NSLocalizedString("Stop request sent", comment: "agent task stop ack")
            : NSLocalizedString("Stop agent task", comment: "agent task stop")))
        .accessibilityIdentifier("popopx.inputBar.stopAgentButton")
    }

    /// Hold to record, slide away from the composer to cancel. A quick tap
    /// without a slide keeps the recording alive under the host's control bar
    /// instead of ending it, so a tap can no longer strand the recorder.
    /// The recorder still lives in the host; this key only turns the gesture
    /// into a start / end pair and never keeps a filename.
    private var voiceKey: some View {
        let armed = voiceCancelArmed
        return Image(systemName: armed ? "mic.slash.fill" : "mic.fill")
            .font(PopopxType.emphasis)
            .foregroundStyle(armed ? PopopxPalette.onDanger : PopopxPalette.onBrand)
            .frame(width: PopopxMetrics.minHitTarget, height: PopopxMetrics.minHitTarget)
            .background(armed ? PopopxPalette.danger : PopopxPalette.brand, in: Circle())
            .contentShape(Circle())
            .scaleEffect(voicePressed ? 1.08 : 1)
            .popopxAnimation(PopopxSpring.snappy, value: voicePressed, reduceMotion: reduceMotion)
            .gesture(
                DragGesture(minimumDistance: 0)
                    .updating($voiceGestureActive) { _, active, _ in active = true }
                    .onChanged { value in
                        if !voicePressed {
                            voicePressed = true
                            voicePressBeganAt = ProcessInfo.processInfo.systemUptime
                            PopopxHaptics.impact(.medium)
                            onVoiceHoldStart()
                        }
                        let inward = layoutDirection == .rightToLeft
                            ? value.translation.width
                            : -value.translation.width
                        let nextArmed = inward > Self.voiceCancelThreshold
                        if nextArmed != voiceCancelArmed {
                            voiceCancelArmed = nextArmed
                            PopopxHaptics.selection()
                        }
                    }
                    .onEnded { value in
                        let inward = layoutDirection == .rightToLeft
                            ? value.translation.width
                            : -value.translation.width
                        let pressedFor = voicePressBeganAt
                            .map { ProcessInfo.processInfo.systemUptime - $0 } ?? 0
                        voicePressBeganAt = nil
                        let cancelled = voiceCancelArmed || inward > Self.voiceCancelThreshold
                        let isTap = PopopxVoiceRecordingFlow.isTap(
                            pressSeconds: pressedFor,
                            cancelled: cancelled
                        )
                        voicePressed = false
                        voiceCancelArmed = false
                        PopopxHaptics.impact(cancelled ? .light : .medium)
                        onVoiceHoldEnd(cancelled, isTap)
                    }
            )
            .onChange(of: voiceGestureActive) { _, active in
                // Gesture cancelled without onEnded (system alert took the touch): treat the
                // finger as lifted so the host and the key state stay in step.
                if !active && voicePressed {
                    let pressedFor = voicePressBeganAt
                        .map { ProcessInfo.processInfo.systemUptime - $0 } ?? 0
                    let cancelled = voiceCancelArmed
                    voicePressed = false
                    voiceCancelArmed = false
                    voicePressBeganAt = nil
                    onVoiceHoldEnd(
                        cancelled,
                        PopopxVoiceRecordingFlow.isTap(pressSeconds: pressedFor, cancelled: cancelled)
                    )
                }
            }
            .accessibilityLabel(Text(armed
                ? NSLocalizedString("Release to cancel recording", comment: "voice key armed")
                : NSLocalizedString("Hold to record a voice message", comment: "voice key idle")))
            .accessibilityHint(Text("Slide away from the composer to cancel"))
            .accessibilityIdentifier("popopx.inputBar.voiceButton")
    }

    private static let voiceCancelThreshold: CGFloat = 56

    @ViewBuilder private var sendKey: some View {
        if let onLiveMessage {
            sendKeyButton.contextMenu {
                Button {
                    onLiveMessage()
                } label: {
                    Label("Send live message", systemImage: "bolt.fill")
                }
            }
        } else {
            sendKeyButton
        }
    }

    private var sendKeyButton: some View {
        let blank = text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        let canFire = isSendEnabled && (!blank || context.hasAttachments)
        return Button(action: send) {
            Image(systemName: sendSymbolName)
                .font(PopopxType.emphasis)
                .foregroundStyle(sendAccent.ink)
                .frame(width: PopopxMetrics.minHitTarget, height: PopopxMetrics.minHitTarget)
                .background(sendAccent.fill, in: Circle())
                .contentShape(Circle())
        }
        .buttonStyle(PopopxPressButtonStyle(feedback: nil))
        .disabled(!canFire)
        .opacity(canFire ? 1 : 0.45)
        .accessibilityLabel(Text("Send"))
        .accessibilityValue(sendAccessoryLabel)
        .accessibilityIdentifier("popopx.inputBar.sendButton")
    }

    /// Only one accent color is possible inside a single control: indigo (SMP) or teal (mesh), or a neutral gray that is neither.
    private var sendAccent: (fill: Color, ink: Color) {
        switch channel {
        case .smp: (PopopxPalette.brand, PopopxPalette.onBrand)
        case .mesh: (PopopxPalette.mesh, PopopxPalette.onMesh)
        case .undetermined: (PopopxPalette.separator, PopopxPalette.labelSecondary)
        }
    }

    /// The VoiceOver value: the send key itself carries no text, so the channel can only be told through this sentence.
    private var sendAccessoryLabel: LocalizedStringKey {
        switch channel {
        case .smp: return "Will be sent over online encryption · SMP"
        case .mesh: return "Will be sent over the mesh Bluetooth channel"
        case .undetermined: return "Send channel undetermined"
        }
    }

    // MARK: Emoji tray

    private var emojiTray: some View {
        LazyVGrid(
            columns: [GridItem(.adaptive(minimum: PopopxMetrics.space2XL), spacing: PopopxMetrics.spaceXS)],
            spacing: PopopxMetrics.space2XS
        ) {
            ForEach(Self.quickEmoji, id: \.self) { glyph in
                Button {
                    text += glyph
                    PopopxHaptics.impact(.soft)
                } label: {
                    Text(glyph)
                        .font(PopopxType.title)
                        .frame(minWidth: PopopxMetrics.minHitTarget, minHeight: PopopxMetrics.minHitTarget)
                        .contentShape(Rectangle())
                }
                .buttonStyle(PopopxPressButtonStyle(feedback: nil))
                .accessibilityLabel(Text("Insert emoji \(glyph)"))
            }
            Button {
                if !text.isEmpty { text.removeLast() }
                PopopxHaptics.impact(.light)
            } label: {
                Image(systemName: "delete.left")
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .frame(minWidth: PopopxMetrics.minHitTarget, minHeight: PopopxMetrics.minHitTarget)
                    .contentShape(Rectangle())
            }
            .buttonStyle(PopopxPressButtonStyle(feedback: nil))
            .accessibilityLabel(Text("Delete the previous character"))
        }
        .padding(.top, PopopxMetrics.space2XS)
    }

    /// The 24 most frequently used ones. A fuller emoji set belongs to the system emoji keyboard (switch back to the keyboard); this bar does not build a second picker -
    /// the old composer's `ElegantEmojiPicker` was only ever hooked in when choosing a tag icon on the list page (`TagListView.swift:250`).
    private static let quickEmoji: [String] = [
        "😀", "😄", "😂", "🥰", "😍", "😉",
        "😊", "😎", "🤔", "😴", "😭", "😱",
        "👍", "👎", "👏", "🙏", "💪", "🤝",
        "❤️", "🔥", "🎉", "✨", "🌙", "⚡️"
    ]

    // MARK: "+" function panel

    private var plusPanel: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
            Rectangle()
                .fill(PopopxPalette.separator)
                .frame(height: PopopxMetrics.divider)

            LazyVGrid(
                columns: [GridItem(.adaptive(minimum: PopopxMetrics.space2XL), spacing: PopopxMetrics.spaceS)],
                spacing: PopopxMetrics.spaceXS
            ) {
                ForEach(plusActions) { action in
                    // So far the only cell with an "armed" state is top secret: drawn as an ordinary one-shot action,
                    // the user cannot tell whether this draft is in fact a top-secret message - and that is the only visible clue before sending.
                    // The declaration must go before `Button` rather than inside `label:`: the `.accessibilityAddTraits` below
                    // hangs off Button's return value, so it cannot see the scope inside the label closure.
                    let armed = action == .secure && secureTTLSeconds != nil
                    Button {
                        // The top-secret cell **does not close the panel** when pressed: it is an arm switch, and once closed the user would only see
                        // the panel vanish with nothing happening; staying inside the panel is what lets the row of duration chips light up immediately.
                        // The other four cells are one-shot actions (open a picker / system panel) and must close it.
                        if action != .secure { closeTrays() }
                        onPlusTap(action)
                    } label: {
                        VStack(spacing: PopopxMetrics.space2XS) {
                            Image(systemName: action.symbolName)
                                .font(PopopxType.sectionHeader)
                                .foregroundStyle(armed ? PopopxPalette.onBrand : PopopxPalette.label)
                                .frame(
                                    minWidth: PopopxMetrics.minHitTarget,
                                    minHeight: PopopxMetrics.minHitTarget
                                )
                                .background {
                                    if armed {
                                        RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                                            .fill(PopopxPalette.brand)
                                            .overlay {
                                                RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                                                    .fill(PopopxGlassTokens.gloss(highlight: 0.14))
                                            }
                                    } else {
                                        Color.clear.popopxGlass(
                                            .frost,
                                            in: RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                                        )
                                    }
                                }
                            Text(action.title)
                                .font(PopopxType.microTag)
                                .foregroundStyle(armed ? PopopxPalette.brand : PopopxPalette.labelSecondary)
                        }
                        .frame(maxWidth: .infinity)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(PopopxPressButtonStyle(feedback: .light))
                    .accessibilityLabel(action.title)
                    .accessibilityAddTraits(armed ? .isSelected : [])
                    // `isSelected` reads 1 for every element that carries a conditional trait on the iOS 27 simulator
                    // (measured), so the armed state also goes out as an accessibilityValue: the one channel UI tests can read.
                    .accessibilityValue(armed ? "1" : "0")
                }
            }

            disappearingBlock

            secureBlock

            Text("Burn after reading, attachments and quotes are not relayed over Bluetooth - they are still sent over the internet, unchanged.")
                .font(PopopxType.microTag)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(.top, PopopxMetrics.space2XS)
    }

    @ViewBuilder private var disappearingBlock: some View {
        // `PopopxCheckbox` takes a `String` (`Shared/Components/PopopxControls.swift:412`),
        // and the `Text(title)` inside it does not consult the table, so the key has to be resolved before it is handed in.
        PopopxCheckbox(
            NSLocalizedString("Burn after reading", comment: "composer option"),
            note: NSLocalizedString("When this is on the message goes only over online encryption, never relayed by Bluetooth", comment: "composer option"),
            isOn: disappearingSwitch
        )
        if let ttlSeconds {
            // The three tiers are exactly the three tiers of the old send-key menu (`SendMessageView.swift:199`-`:201`); no separate duration is set up here.
            PopopxDurationChips(
                options: PopopxComposerRouting.durationOptions,
                selectedSeconds: ttlSeconds,
                label: "Burn-after-reading duration",
                onSelect: onTTLChange
            )
        }
    }

    /// The top-secret tier. It sits adjacent to the tier above in the layout, so the two pieces of copy must state the **difference**:
    /// one governs how long the server keeps it, the other how long the screen keeps it, and this one may travel over Bluetooth (what goes out is ciphertext).
    @ViewBuilder private var secureBlock: some View {
        PopopxCheckbox(
            NSLocalizedString("Top-secret burn after reading", comment: "composer option"),
            // Two sentences, because the tier now carries two shapes: the text window is sealed and biometric-gated,
            // while a photo is an ordinary encrypted attachment with the same burn timer and no biometrics to open it.
            // Promising the text story over a photo draft would be the one dishonest line in the panel.
            note: context.carriesImage
                ? PopopxSecureCopy.imageNote
                : NSLocalizedString("The text is sent as ciphertext; the recipient must pass biometrics to view it. Can be relayed over Bluetooth (relays store ciphertext only)", comment: "composer option"),
            isOn: secureSwitch
        )
        if let secureTTLSeconds {
            PopopxDurationChips(
                options: PopopxSecureCopy.ttlOptions,
                selectedSeconds: secureTTLSeconds,
                label: "How long the top-secret message stays on the recipient's screen",
                onSelect: onSecureTTLChange
            )
        }
    }

    /// There is only one source of truth: `ttlSeconds` read in, `onTTLChange` written out. This bar does not store "the duration chosen last time".
    private var disappearingSwitch: Binding<Bool> {
        Binding(
            get: { ttlSeconds != nil },
            set: { turnedOn in
                PopopxHaptics.impact(.light)
                guard turnedOn else {
                    onTTLChange(nil)
                    return
                }
                onTTLChange(ttlSeconds ?? PopopxComposerRouting.fallbackDurationSeconds)
            }
        )
    }

    /// The same rule for the top-secret tier: read `secureTTLSeconds`, write `onSecureTTLChange`, keep no local copy.
    /// The default tier comes from the payload layer (`PopopxSecureCopy.defaultTTLSeconds`); see there for the reason.
    private var secureSwitch: Binding<Bool> {
        Binding(
            get: { secureTTLSeconds != nil },
            set: { turnedOn in
                PopopxHaptics.impact(.light)
                onSecureTTLChange(turnedOn
                    ? secureTTLSeconds ?? PopopxSecureCopy.defaultTTLSeconds
                    : nil)
            }
        )
    }

    // MARK: Actions

    private func closeTrays() {
        showsPlusPanel = false
        showsEmojiTray = false
    }

    private func send() {
        let dispatch = PopopxComposerRouting.dispatch(
            text: text,
            context: context,
            eligibility: model.eligibility,
            ttlSeconds: ttlSeconds
        )
        // Empty draft: do not send, and do not call the host either.
        if case .ignoreEmptyDraft = dispatch { return }
        PopopxHaptics.impact(dispatch.isRouted ? .medium : .light)
        onSend(
            PopopxComposerSend(
                text: text,
                context: context,
                ttlSeconds: ttlSeconds,
                secureTTLSeconds: secureTTLSeconds,
                dispatch: dispatch,
                channel: channel
            )
        )
        // Only the router branch is this bar's job to clear the draft: module 5's SMP leg inserts the row into the timeline itself
        // (`POPOPXAPI.swift:3467`-`:3480`), and apart from here nobody else clears `text`.
        // The branch handed back to the host keeps the host's own clearing timing (`SendMessageView.swift:152`); this bar does not touch it,
        // otherwise the host's failure refill and draft rewriting would be wiped out.
        if dispatch.isRouted { text = "" }
        closeTrays()
    }
}

// MARK: - Keys (starting at 44pt, all through atomic controls)

/// An icon key on the input bar. The selected state uses ink color + a card backing, **neither indigo nor teal**:
/// those two colors carry the semantics of the transport channel in this product and cannot be borrowed for something like "the panel is open".
private struct PopopxBarKey: View {
    let symbol: String
    /// `LocalizedStringKey`: this cell has only an icon, the caption is for VoiceOver, and a bare `String` does not enter the localization table.
    let label: LocalizedStringKey
    let active: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Image(systemName: symbol)
                .font(PopopxType.sectionHeader)
                .foregroundStyle(active ? PopopxPalette.label : PopopxPalette.labelSecondary)
                .frame(width: PopopxMetrics.minHitTarget, height: PopopxMetrics.minHitTarget)
                .background(
                    active ? PopopxPalette.card : Color.clear,
                    in: .rect(cornerRadius: PopopxMetrics.radiusControl)
                )
                .contentShape(Rectangle())
        }
        .buttonStyle(PopopxPressButtonStyle(feedback: .light))
        .accessibilityLabel(label)
        .accessibilityAddTraits(active ? .isSelected : [])
    }
}

// MARK: - Copilot

// The calendar half of the on-device assistant. The engine, the grammar, the confirm gate and the `.ics`
// writer are in `Shared/Features/Discover/DiscoverCatalogModels.swift` (its `// MARK: - Copilot` section);
// this file holds only what needs EventKit and only the UI, because this is the view that already owns
// the composer and is already mounted on the conversation screen (`Shared/Views/Chat/ChatView.swift:237`).
//
// Two facts here are worth stating before the code, because both are easy to break by accident:
//
// **The time base is local civil minutes, not UTC.** `PopopxEcoFacts` builds `now` from local epoch
// seconds, `PopopxEcoDateTime.epochMinutes` is built from a *local* calendar date, and the planner
// compares a proposal against the busy set. So `EKEvent.startDate` — an absolute instant — must be
// shifted by `TimeZone`'s offset **at that event's own date** before it becomes minutes. Reading
// `timeIntervalSince1970 / 60` straight would put every busy slot hours away from every proposal, and
// 「查空闲」 would answer confidently and wrongly. The Kotlin doc comment on `PopopxEcoBusySlot` says
// "UTC"; the type cannot be used that way, because `conflicts(events:start:)` subtracts one from the
// other. Local is what the arithmetic requires, and it is what is implemented on both platforms.
//
// **Nothing but numbers leaves `PopopxEventKitCalendar.busySlots`.** The raw events are a local in that
// function and the return type is `[PopopxEcoBusySlot]`, which has no field that can hold a word. The
// protocol's `rawEvents` exists for parity with the shared Kotlin design, where the sanitizer is the
// choke point, and the *view layer never calls it* — see `PopopxCopilotModel`, which only ever asks for
// slots. The single title the assistant is allowed to show is the one the user just typed, carried in
// `PopopxEcoProposal.create(title:)` from the message, never read back off the store.

/// Copilot strings. English keys, with the Chinese values in `zh-Hans.lproj/Localizable.strings`, which
/// is how this app localizes (`ios/LOCALIZATION.md`). The 「确认写入日历」/「取消」/
/// 「本机助理实时协助中 · 数据不出设备」 wording the feature is specified in lives there.
enum PopopxCopilotCopy {
    static let entryTitle = NSLocalizedString("My personal assistant", comment: "copilot discover entry")
    static let entrySubtitle = NSLocalizedString("Reads your own calendar on this device. Books nothing without your tap.", comment: "copilot discover entry footnote")
    static let sheetTitle = NSLocalizedString("Personal assistant", comment: "copilot assistant sheet title")

    /// The green line. One sentence, because it is making one claim: this is local, and it is live.
    static let liveIndicator = NSLocalizedString("On-device assistant · live assistance · data never leaves this device", comment: "copilot live indicator")
    static let turnOff = NSLocalizedString("Turn off", comment: "copilot one-tap off")

    static let confirmWrite = NSLocalizedString("Confirm and write to calendar", comment: "copilot confirm card primary action")
    static let dismissProposal = NSLocalizedString("Cancel", comment: "copilot confirm card secondary action")

    static let whisperFootnote = NSLocalizedString("Whispered to the assistant only. Nothing here is sent to the other side.", comment: "copilot whisper bar footnote")
    static let askPrompt = NSLocalizedString("Ask about your day", comment: "copilot whisper field prompt")
    static let realAskPrompt = NSLocalizedString("What should the assistant do?", comment: "copilot assistant field prompt")
    /// Reuses the existing exported key so the working row needs no new locale entries.
    static let generating = NSLocalizedString("Generating…", comment: "copilot whisper working indicator")
    /// Reuses the existing exported key for the conversation sheet's dismiss button.
    static let close = NSLocalizedString("Close", comment: "copilot conversation close")

    /// Existing exported keys, reused so the message card needs no new translations for its verbs.
    static let send = NSLocalizedString("Send", comment: "copilot message card send")
    static let sending = NSLocalizedString("Sending", comment: "copilot message card queued")
    static let messageSent = NSLocalizedString("Sent", comment: "copilot message card result")
    static let messageRefused = NSLocalizedString("Cannot send right now", comment: "copilot message card refusal")

    static let scheduleEmpty = NSLocalizedString("Nothing is booked.", comment: "copilot availability empty")
    static let bookedFormat = NSLocalizedString("Booked: %@", comment: "copilot availability busy intervals")
    static let freeFormat = NSLocalizedString("Free: %@", comment: "copilot availability free intervals")
    static let messageNoMatchFormat = NSLocalizedString("No contact named “%@”.", comment: "copilot message recipient not found")
    static let messageAmbiguousFormat = NSLocalizedString("More than one contact matches “%@”. Use the full name.", comment: "copilot message recipient ambiguous")

    static func messageNoMatch(_ name: String) -> String { String(format: messageNoMatchFormat, name) }
    static func messageAmbiguous(_ name: String) -> String { String(format: messageAmbiguousFormat, name) }

    /// The availability answer in the user's language, phrased from intervals only.
    static func availabilityText(_ answer: PopopxEcoAvailabilityAnswer) -> String {
        guard !answer.busy.isEmpty else { return scheduleEmpty }
        var lines = [String(format: bookedFormat, intervals(answer.busy))]
        if !answer.free.isEmpty { lines.append(String(format: freeFormat, intervals(answer.free))) }
        return lines.joined(separator: "\n")
    }

    /// 「09:00 – 10:00, 14:30 – 15:00」. Wall clocks, so a span that crosses midnight keeps both.
    private static func intervals(_ slots: [PopopxEcoBusySlot]) -> String {
        slots.map { slot in
            let range = slot.toLocalRange
            return "\(clock(range.start.minuteOfDay)) – \(clock(range.end.minuteOfDay))"
        }.joined(separator: ", ")
    }

    private static func clock(_ minuteOfDay: Int) -> String {
        String(format: "%02d:%02d", minuteOfDay / 60, minuteOfDay % 60)
    }

    /// The six slash tokens. **Never localized** — they are matched verbatim by `PopopxEcoCommand.parse`,
    /// the same way `PopopxNodeServiceId.nodeDisplayName` is a wire literal.
    static let slashTokens = "/查空闲 /约时间 /改时间 /取消日程 /总结文件 /发消息"

    static let summonHint = NSLocalizedString("Start with @助理, or use one of the commands above.", comment: "copilot hint")
    static let permissionTitle = NSLocalizedString("Allow calendar access", comment: "copilot permission button")
    static let permissionDenied = NSLocalizedString("Calendar access is off, so the assistant can still read your message but cannot see your day.", comment: "copilot permission footnote")
    static let realtimeToggle = NSLocalizedString("Assist in this conversation", comment: "copilot realtime toggle")
    static let written = NSLocalizedString("Written to your calendar", comment: "copilot confirmation toast")
    static let notWritten = NSLocalizedString("Nothing was written", comment: "copilot refusal toast")
    static let expired = NSLocalizedString("That proposal expired before you confirmed it.", comment: "copilot expired card")
    static let conflictFootnote = NSLocalizedString("It lands inside something already booked.", comment: "copilot conflict footnote")
    static let copyICS = NSLocalizedString("Copy the .ics for this", comment: "copilot ics export")
    static let engineNote = NSLocalizedString("Deterministic on-device grammar. The bundled model is not used.", comment: "copilot engine note")

    static func dispatched(_ reason: String) -> String {
        String(format: NSLocalizedString("Mac Node: %@", comment: "copilot dispatch result"), reason)
    }
}

// ---------------------------------------------------------------- The coordinator

/// The single object the composer and the assistant sheet both hold, and the only place in the app that
/// knows the calendar, the gate and the Mac Node transport at once.
///
/// `PopopxEcoAssistant` is deliberately *not* a `ObservableObject`: it is shared with the Kotlin design as
/// behaviour and must stay free of UI concerns. This type is the seam — it publishes what the gate already
/// knows, and owns the one thing the shared design cannot express: which OS notifications the feature
/// subscribes to.
///
/// There is exactly one notification, `UIApplication.didEnterBackgroundNotification`, and its handler does
/// two things: drop the loaded weights, and expire every outstanding card. **There is no foreground
/// handler, and that is the point.** Kotlin's `enteredBackground()` releases the engine but leaves the
/// observer mode alone unless it was `.realtimeSession`; re-loading weights or re-opening a live assist on
/// `willEnterForegroundNotification` would silently undo a choice the user made with their finger. The
/// absence of the second subscription is the enforcement, so this comment is the only place the rule is
/// written down twice.
@MainActor
final class PopopxCopilotModel: ObservableObject {
    static let shared = PopopxCopilotModel()

    /// The last turn's sentence, or nil. Shown in the whisper bar, never in the conversation.
    @Published private(set) var answer: String?
    /// Cards waiting for a tap, newest last.
    @Published private(set) var pending: [PopopxEcoConfirmGate.Pending] = []
    /// What the last action produced when it was not a card — a write that failed, a dispatch refused.
    @Published private(set) var footnote: String?
    @Published private(set) var observer: PopopxEcoObserverMode = .off
    @Published private(set) var showsLiveIndicator = false
    @Published private(set) var calendarGranted = false
    @Published private(set) var isWorking = false
    /// The question behind `answer`, so the conversation sheet can open on a finished turn. Not
    /// published: nothing draws it, the sheet reads it once at presentation time.
    private(set) var lastQuestion: String?
    /// A message the assistant staged for a contact, waiting for the send tap. Cleared on send,
    /// dismiss, or background expiry — nothing is sent until the tap.
    @Published private(set) var messagePending: PopopxPendingMessage?
    /// Auto-Reply suggestions, one per conversation, written by `PopopxAutoReplyCoordinator` when
    /// an incoming message lands in draft mode. The bar shows only the entry for its own chat.
    @Published private(set) var autoDrafts: [Int64: PopopxAutoReplySuggestion] = [:]

    let calendar = PopopxEventKitCalendar()
    private let assistant = PopopxEcoAssistant.shared
    private let dispatcher: PopopxEcoMacNodeDispatcher
    /// The busy set as of the last turn or the last write. Numbers only — `PopopxEcoBusySlot` has no field
    /// that can hold a word — and it exists so a card can repeat the planner's own warning without a second
    /// EventKit query per render.
    private var busySnapshot: [PopopxEcoBusySlot] = []
    /// The thread's last messages, for a summon turn's context window. Set by the host view, read by
    /// `ask`, and never persisted anywhere.
    private var history: [String] = []

    private init() {
        calendarGranted = calendar.permissionsGranted()
        dispatcher = PopopxEcoMacNodeDispatcher(
            pairedServices: {
                // The services the user actually activated on this device. Read from the manager's own
                // list, so an engine name that appears in a model reply is not enough to reach a contact.
                DiscoverSubscriptionManager.shared.subscriptions.map(\.serviceId)
            },
            send: { command in
                guard let contactId = DiscoverSubscriptionManager.shared.nodeContactId else { return false }
                // "Accepted" for the dispatcher's `queued` result means the transport took it,
                // which includes the in-memory lane: only a definite failure is a refusal.
                return await PopopxSilentSignalingRouter.shared.sendNodeCommand(command, toContactId: contactId) != .notDelivered
            }
        )
        // Released when the app leaves the foreground; nothing is re-established when it comes back. The
        // observer stays registered for the life of the process, which is also the life of this singleton,
        // so there is no token left to remove and no `deinit` to write.
        NotificationCenter.default.addObserver(
            forName: UIApplication.didEnterBackgroundNotification,
            object: nil,
            queue: .main
        ) { _ in
            Task { @MainActor in PopopxCopilotModel.shared.enteredBackground() }
        }
    }

    // MARK: Whether the bar shows

    /// The draft-only test the composer asks before drawing anything. Pure read: `PopopxInputBar.body` calls
    /// it while SwiftUI is computing the view tree, so it may not touch `@Published` state.
    func whispers(to draft: String) -> Bool {
        PopopxEcoCommand.isSummon(draft) || PopopxEcoCommand.parse(draft) != nil
    }

    /// The bar is up while the user is addressing the assistant, or while there is something of the
    /// assistant's still on screen. Once a card is answered or dismissed and the draft carries no token,
    /// the whole bar goes away — it is not a persistent panel that can be left open by accident.
    func showsBar(for draft: String) -> Bool {
        whispers(to: draft) || !pending.isEmpty || showsLiveIndicator || answer != nil || messagePending != nil
    }

    // MARK: Turns

    /// Hosts hand over the thread so a summon can read five messages of it. Nothing here reaches the peer:
    /// the history is an in-memory array on a MainActor object and it is replaced, not appended, per turn.
    func noteHistory(_ messages: [String]) {
        history = messages.suffix(PopopxEcoAssistantState.contextWindow)
    }

    /// One whisper. `text` is the draft the user typed into the private bar, and `sessionId` is the
    /// conversation it was typed in — used only as the key of the summon, never as a destination.
    func ask(_ text: String, sessionId: String = "") async {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !isWorking else { return }
        // Kept for the conversation sheet's seed: the sheet opens from the bar's answer and needs
        // the question that produced it. Not published — read once at sheet open.
        lastQuestion = trimmed
        footnote = nil

        // A message request stages a card and sends nothing yet; it never reaches the calendar
        // engine, so a contact name cannot be parsed into an event title.
        if let intent = PopopxAssistantMessageIntent.parse(trimmed) {
            let matches = PopopxAssistantRecipients.matches(intent.recipient)
            switch matches.count {
            case 0:
                messagePending = nil
                answer = PopopxCopilotCopy.messageNoMatch(intent.recipient)
            case 1:
                messagePending = PopopxPendingMessage(
                    contactId: matches[0].contactId,
                    recipient: matches[0].name,
                    body: intent.body
                )
                answer = nil
            default:
                messagePending = nil
                answer = PopopxCopilotCopy.messageAmbiguous(intent.recipient)
            }
            return
        }
        messagePending = nil

        // 「@助理」 is the summon: it authorizes this turn to read the five messages before it, and chooses
        // no tool. It is set before the turn so the context window the engine sees is the one the token
        // asked for; a plain message leaves the observer exactly as it was.
        if PopopxEcoCommand.isSummon(trimmed) { assistant.observe(sessionId: sessionId, mode: .summonLastMessages) }
        isWorking = true
        let reply = await assistant.onMessage(trimmed, history: history, calendar: calendar)
        // The spinner must live across the whole turn, the local fallback generation included — that
        // is the multi-second rung. Clearing `isWorking` before the fallback re-enabled the send
        // arrow mid-generation and invited exactly the duplicate taps this guards against.
        var composed = reply.text
        if reply.needsCalendarPermission {
            composed = PopopxCopilotCopy.permissionDenied
        } else if let availability = reply.availability {
            composed = PopopxCopilotCopy.availabilityText(availability)
        } else if composed == nil && reply.proposals.isEmpty {
            // The ladder's free-chat rung: when the calendar assistant has neither a sentence nor a
            // card for this turn, the local engines answer in the whisper bar instead. A card-bearing
            // turn is left untouched — the card is the answer there. The session's reply persona is
            // resolved here on the main actor, so the generation lane receives a plain string.
            let personaContactId = Int64(sessionId).flatMap { $0 > 0 ? $0 : nil }
            let personaInstruction = personaContactId.map { PopopxReplyPersonaStore.shared.instruction(for: $0) }
            composed = await PopopxLocalAIFreeChat.reply(to: trimmed, history: history, personaInstruction: personaInstruction)
            if composed == nil {
                // The one silence worth explaining: the installed model exists but does not fit in
                // memory right now, so the tier refused the load instead of letting jetsam kill
                // the app mid-sentence.
                footnote = await PopopxMNNEngine.shared.memoryRefusalReason()
            }
        }
        answer = composed
        pending = assistant.pendingProposals
        observer = assistant.state.observer
        showsLiveIndicator = assistant.liveIndicatorVisible
        calendarGranted = calendar.permissionsGranted()
        await refreshBusy()
        for task in reply.computeTasks { footnote = await dispatch(task) }
        isWorking = false
    }

    func confirm(_ item: PopopxEcoConfirmGate.Pending) async {
        // The gate removes the card as it returns the write, so a second tap on the same card finds
        // nothing and writes nothing; the refresh below is what stops the first tap's card staying up.
        pending = []
        let written = await assistant.confirm(id: item.id, calendar: calendar)
        footnote = written ? PopopxCopilotCopy.written : PopopxCopilotCopy.notWritten
        if written { PopopxHaptics.notice(.success) } else { PopopxHaptics.impact(.light) }
        await refreshBusy()
        pending = assistant.pendingProposals
        calendarGranted = calendar.permissionsGranted()
    }

    /// The 「确认写入日历」 tap. A missing OS grant is the reason the button looked dead, so the tap
    /// asks for the permission right there and writes only when the grant is real.
    func confirmOrAsk(_ item: PopopxEcoConfirmGate.Pending) async {
        if !calendarGranted { await askPermission() }
        guard calendarGranted else {
            footnote = PopopxCopilotCopy.permissionDenied
            return
        }
        await confirm(item)
    }

    func dismiss(_ item: PopopxEcoConfirmGate.Pending) {
        assistant.dismiss(id: item.id)
        pending = assistant.pendingProposals
    }

    /// The staged message card's send tap — the only path in this feature that writes into a
    /// conversation. Both gates are re-read at the tap: membership can lapse between staging and
    /// sending, and `sendMsgEnabled` is the chat-level verdict the composer itself honours.
    func sendMessage(_ message: PopopxPendingMessage) async {
        guard !isWorking else { return }
        guard PopopxMembershipGate.shared.allows(.sendMessage) else {
            footnote = PopopxCopilotCopy.messageRefused
            return
        }
        guard let chat = ChatModel.shared.getContactChat(message.contactId), chat.chatInfo.sendMsgEnabled else {
            footnote = PopopxCopilotCopy.messageRefused
            return
        }
        messagePending = nil
        await deliver(message, restore: { self.messagePending = message })
    }

    func dismissMessage() { messagePending = nil }

    // MARK: Auto-Reply suggestions

    func stageAutoDraft(_ suggestion: PopopxAutoReplySuggestion) {
        autoDrafts[suggestion.contactId] = suggestion
    }

    /// Scoped by conversation on purpose: a suggestion produced for one chat is drawn only under
    /// that chat's whisper bar, never under whichever conversation happens to be open.
    func autoDraft(for contactId: Int64?) -> PopopxAutoReplySuggestion? {
        contactId.flatMap { autoDrafts[$0] }
    }

    func dismissAutoDraft(contactId: Int64) { autoDrafts[contactId] = nil }

    /// The suggestion card's send tap. Same gates as the staged-message card; a refusal restores
    /// the suggestion, because the card is the only place the text lives.
    func sendAutoDraft(_ suggestion: PopopxAutoReplySuggestion) async {
        guard !isWorking else { return }
        guard PopopxMembershipGate.shared.allows(.sendMessage) else {
            footnote = PopopxCopilotCopy.messageRefused
            return
        }
        guard let chat = ChatModel.shared.getContactChat(suggestion.contactId), chat.chatInfo.sendMsgEnabled else {
            footnote = PopopxCopilotCopy.messageRefused
            return
        }
        autoDrafts[suggestion.contactId] = nil
        let message = PopopxPendingMessage(
            contactId: suggestion.contactId,
            recipient: suggestion.recipient,
            body: suggestion.body
        )
        await deliver(message, restore: { self.autoDrafts[suggestion.contactId] = suggestion })
    }

    private func deliver(_ message: PopopxPendingMessage, restore: @escaping () -> Void) async {
        isWorking = true
        let outcome = await PopopxAssistantMessageSender.send(message.body, toContactId: message.contactId)
        isWorking = false
        switch outcome {
        case .sent:
            footnote = PopopxCopilotCopy.messageSent
            PopopxHaptics.notice(.success)
        case .queued:
            // Held in the mesh queue and retried; the row appears when it lands.
            footnote = PopopxCopilotCopy.sending
        case .failed:
            // The text survives a refused send: the card is the only place it lives.
            restore()
            footnote = PopopxCopilotCopy.messageRefused
            PopopxHaptics.impact(.light)
        }
    }

    /// The one-tap off on the green indicator. Turning real-time assist off is the only direction this
    /// exposes; turning it on is a deliberate switch in the sheet, so the indicator can never be a toggle
    /// that re-enables listening behind the user's back.
    func turnOff() {
        assistant.observe(sessionId: "", mode: .off)
        observer = assistant.state.observer
        showsLiveIndicator = assistant.liveIndicatorVisible
        pending = assistant.pendingProposals
    }

    func setRealtime(_ on: Bool, sessionId: String) {
        assistant.observe(sessionId: sessionId, mode: on ? .realtimeSession : .off)
        observer = assistant.state.observer
        showsLiveIndicator = assistant.liveIndicatorVisible
    }

    func askPermission() async {
        calendarGranted = await assistant.requestPermissions(calendar)
    }

    /// A confirmed proposal as `.ics`, so what was booked is readable as text outside the app. Rendered
    /// from the proposal the user tapped, never from a store lookup, which is what keeps a title the
    /// assistant wrote from becoming a title the assistant read.
    func ics(for item: PopopxEcoConfirmGate.Pending) -> String {
        PopopxEcoICS.calendar(item.proposal, stampEpochMinutes: PopopxEcoFacts.now().now.epochMinutes)
    }

    /// The card's second line: the interval the proposal would land inside, from the snapshot the last turn
    /// took. nil means the card shows no warning, not that the calendar is empty.
    func collision(for item: PopopxEcoConfirmGate.Pending) -> PopopxEcoBusySlot? {
        item.proposal.collision(in: busySnapshot)
    }

    // MARK: Internals

    private func refreshBusy() async {
        let facts = PopopxEcoFacts.now()
        let from = facts.now.epochMinutes
        busySnapshot = await calendar.busySlots(
            windowStartEpochMinutes: from,
            windowEndEpochMinutes: from + Int64(facts.defaultWindowHours) * PopopxTimePreferences.dayMinutes
        )
    }

    private func dispatch(_ task: PopopxEcoCall) async -> String {
        switch await dispatcher.dispatch(task) {
        case .queued: PopopxCopilotCopy.dispatched("queued")
        case .rejected(let reason): PopopxCopilotCopy.dispatched(reason)
        }
    }

    private func enteredBackground() {
        // Say it out loud: a card that vanishes because the app was backgrounded must not look like a card
        // the user somehow lost.
        if !pending.isEmpty { footnote = PopopxCopilotCopy.expired }
        assistant.enteredBackground()
        answer = nil
        messagePending = nil
        autoDrafts = [:]
        pending = assistant.pendingProposals
        observer = assistant.state.observer
        showsLiveIndicator = assistant.liveIndicatorVisible
        busySnapshot = []
        history = []
    }
}

// ---------------------------------------------------------------- Message requests

/// A staged 「给张三发消息」: the recipient resolved to exactly one contact, and nothing is sent
/// until the card's send tap.
struct PopopxPendingMessage: Identifiable, Equatable {
    var id: Int64 { contactId }
    let contactId: Int64
    let recipient: String
    let body: String
}

/// The message-intent grammar. Conservative on purpose: a phrase that could read as two different
/// intents is not parsed, and the turn falls through to the calendar grammar rather than guessing
/// a recipient or a body.
enum PopopxAssistantMessageIntent {
    struct Parsed: Equatable {
        let recipient: String
        let body: String
    }

    private static let command = PopopxEcoPattern(#"^/发消息[\s：:]+(.{1,40}?)(?:[：:]\s*|\s+)([\s\S]{1,2000})$"#)
    private static let giveVerb = PopopxEcoPattern(#"^给(.{1,40}?)发消息\s*(?:说|：|:)?\s*([\s\S]{1,2000})$"#)
    private static let sendTo = PopopxEcoPattern(#"^发消息给(.{1,40}?)\s*(?:说|：|:)\s*([\s\S]{1,2000})$"#)
    private static let english = PopopxEcoPattern(#"^send\s+(?:a\s+)?message\s+to\s+(.{1,60}?)\s*(?:saying|that says|:)\s*([\s\S]{1,2000})$"#, ignoreCase: true)

    static func parse(_ text: String) -> Parsed? {
        var trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        // A summon prefix addresses the assistant, not the recipient.
        for token in ["@assistant", "@助理"] where trimmed.lowercased().hasPrefix(token) {
            trimmed = String(trimmed.dropFirst(token.count)).trimmingCharacters(in: .whitespacesAndNewlines)
            break
        }
        guard !trimmed.isEmpty else { return nil }
        for pattern in [command, giveVerb, sendTo, english] {
            guard let groups = pattern.firstGroups(in: trimmed), groups.count > 2 else { continue }
            let recipient = groups[1].trimmingCharacters(in: .whitespacesAndNewlines)
            let body = groups[2].trimmingCharacters(in: .whitespacesAndNewlines)
            // 「给张三发消息」 with nothing after the keyword is a half sentence, not a send.
            if !recipient.isEmpty, !body.isEmpty { return Parsed(recipient: recipient, body: body) }
        }
        return nil
    }
}

/// Contact resolution for a message request: exact match over every spelling, then prefix, then
/// contains — applied in that order across all chats, so 「张三」 finds 「张三」 before 「张三丰」
/// and the model never guesses.
@MainActor
enum PopopxAssistantRecipients {
    struct Match: Equatable {
        let contactId: Int64
        let name: String
    }

    static func matches(_ needle: String) -> [Match] {
        let query = needle.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !query.isEmpty else { return [] }
        var exact: [Match] = []
        var prefix: [Match] = []
        var contains: [Match] = []
        var seen = Set<Int64>()
        for chat in ChatModel.shared.chats {
            guard case let .direct(contact) = chat.chatInfo else { continue }
            guard !contact.chatDeleted, !chat.chatInfo.contactCard else { continue }
            guard seen.insert(contact.contactId).inserted else { continue }
            let name = chat.chatInfo.chatViewName
            guard !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { continue }
            let spellings = [name, contact.displayName, contact.fullName].map { $0.lowercased() }
            let match = Match(contactId: contact.contactId, name: name)
            if spellings.contains(query) {
                exact.append(match)
            } else if spellings.contains(where: { $0.hasPrefix(query) }) {
                prefix.append(match)
            } else if spellings.contains(where: { $0.contains(query) }) {
                contains.append(match)
            }
        }
        if !exact.isEmpty { return exact }
        if !prefix.isEmpty { return prefix }
        return contains
    }
}

/// The confirmed message's exit. Mirrors `PopopxEcoRouter.send`: the app's own routing table
/// decides mesh vs SMP, so a staged message reaches a Cabin-bound contact exactly the way a typed
/// one would.
@MainActor
enum PopopxAssistantMessageSender {
    enum Outcome { case sent, queued, failed }

    static func send(_ text: String, toContactId contactId: Int64) async -> Outcome {
        let eligibility = await PopopxInputBarModel.resolveFromRuntime(contactId: Optional(contactId))
        switch PopopxComposerRouting.dispatch(
            text: text,
            context: .directContact(contactId),
            eligibility: eligibility,
            ttlSeconds: nil
        ) {
        case let .routeViaMesh(message):
            let routed = await PopopxOptimisticOutbound.send(message)
            switch routed.outcome {
            case .smpAcknowledged, .smpUnacknowledgedMeshParallel, .smpUnacknowledgedNoMesh, .meshSent,
                    .meshBridgeUplifted:
                return .sent
            case .queuedOffline:
                return .queued
            case .refusedUnboundStranger, .duplicate, .nothingToReroute:
                return .failed
            }
        case .hostShouldSend:
            return await sendViaSMP(text, contactId: contactId) ? .sent : .failed
        case .ignoreEmptyDraft:
            return .failed
        }
    }

    /// The plain `apiSendMessages` text send, spelled exactly as `PopopxEcoRouter.sendViaSMP`
    /// spells it; the returned items must be pushed into `ChatModel` by hand or the row exists on
    /// the server and in the database but not in the open conversation.
    private static func sendViaSMP(_ text: String, contactId: Int64) async -> Bool {
        guard let chat = ChatModel.shared.getContactChat(contactId) else { return false }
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
        for item in items { ChatModel.shared.addChatItem(chat.chatInfo, item) }
        return true
    }
}

// ---------------------------------------------------------------- The whisper bar

/// The private strip under the composer. It has no send path: there is no `onSend`, no composer binding,
/// and no reference to `PopopxInputBarModel` anywhere in this type, so "the whisper bar must never send a
/// message to the peer" is a property of the code rather than a behaviour it tries to remember.
private struct PopopxWhisperBar: View {
    @ObservedObject var model: PopopxCopilotModel
    /// The draft, read-only, so a summon token typed into the real composer is what raises this bar.
    var draft: String
    /// Which conversation the bar is sitting under, handed to `ask` as the summon's key. It is a `String`
    /// derived from `contactId` and there is no code path in this type that resolves it back into one.
    var sessionId: String
    /// The conversation as a real id, used for exactly two things: scoping the Auto-Reply suggestion
    /// shown here, and keying the per-chat override in the conversation sheet.
    var contactId: Int64?

    @State private var whisper = ""
    @State private var showsConversation = false

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
            if model.showsLiveIndicator {
                PopopxCopilotLiveIndicator(model: model)
            }

            HStack(spacing: PopopxMetrics.spaceXS) {
                Image(systemName: "sparkles")
                    .font(PopopxType.sectionHeader)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .accessibilityHidden(true)

                TextField(PopopxCopilotCopy.askPrompt, text: $whisper)
                    .font(PopopxType.body)
                    .textFieldStyle(.plain)
                    .submitLabel(.send)
                    .onSubmit { send() }
                    .disabled(model.isWorking)

                Button(action: send) {
                    Group {
                        if model.isWorking {
                            ProgressView()
                                .controlSize(.small)
                        } else {
                            Image(systemName: "arrow.up.circle.fill")
                                .font(PopopxType.sectionHeader)
                                .foregroundStyle(PopopxPalette.label)
                        }
                    }
                    .frame(width: PopopxMetrics.minHitTarget, height: PopopxMetrics.minHitTarget)
                    .contentShape(Rectangle())
                }
                .buttonStyle(PopopxPressButtonStyle(feedback: .light))
                .accessibilityLabel(PopopxCopilotCopy.askPrompt)
                .disabled(model.isWorking || whisper.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }

            if let contactId {
                PopopxReplyPersonaCapsule(contactId: contactId)
            }

            if showsConversationAffordance {
                HStack(spacing: PopopxMetrics.spaceXS) {
                    if model.isWorking {
                        HStack(spacing: PopopxMetrics.spaceXS) {
                            ProgressView()
                                .controlSize(.small)
                            Text(PopopxCopilotCopy.generating)
                                .font(PopopxType.caption)
                                .foregroundStyle(PopopxPalette.labelSecondary)
                        }
                        .accessibilityElement(children: .combine)
                    }
                    Spacer(minLength: PopopxMetrics.spaceXS)
                    Button { showsConversation = true } label: {
                        Image(systemName: "arrow.up.left.and.arrow.down.right")
                            .font(PopopxType.caption)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                            .frame(width: PopopxMetrics.minHitTarget, height: PopopxMetrics.minHitTarget)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(PopopxPressButtonStyle(feedback: .light))
                    .accessibilityLabel(PopopxCopilotCopy.sheetTitle)
                }
            }

            if let answer = model.answer {
                // Long answers must stay readable: the bar caps the viewport and lets the text scroll
                // instead of clipping the tail below the composer.
                ScrollView(.vertical) {
                    Text(answer)
                        .font(PopopxType.secondary)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
                .frame(maxHeight: 220)
                .scrollIndicators(.visible)
            }

            ForEach(model.pending) { item in
                PopopxCopilotConfirmCard(item: item, model: model)
            }

            if let message = model.messagePending {
                PopopxCopilotMessageCard(message: message, model: model)
            }

            if let suggestion = model.autoDraft(for: contactId) {
                PopopxCopilotSuggestionCard(suggestion: suggestion, model: model)
            }

            // The tokens are the other way in, shown only while there is nothing to read yet, so a
            // turn that already answered does not have the manual printed over it. Never localized: the
            // tokens are matched verbatim by `PopopxEcoCommand.parse`.
            if model.answer == nil && model.pending.isEmpty && model.messagePending == nil
                && model.autoDraft(for: contactId) == nil {
                Text(PopopxCopilotCopy.slashTokens)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelHint)
                Text(PopopxCopilotCopy.summonHint)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelHint)
            }

            if let footnote = model.footnote {
                Text(footnote)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelHint)
            }

            // The claim the whole feature rests on, printed where the user is about to type.
            Text(PopopxCopilotCopy.whisperFootnote)
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelHint)
        }
        .padding(.horizontal, PopopxMetrics.spaceS)
        .padding(.vertical, PopopxMetrics.spaceXS)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(PopopxPalette.cardHigh, in: .rect(cornerRadius: PopopxMetrics.radiusControl, style: .continuous))
        .transition(.opacity.combined(with: .move(edge: .bottom)))
        // A token typed into the real composer is the other way in; here it is moved over, not copied, so
        // the peer never sees it and the draft does not keep the private text.
        .onChange(of: draft) { _, next in
            guard model.whispers(to: next), !next.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return }
            whisper = next
        }
        .sheet(isPresented: $showsConversation) {
            PopopxCopilotConversationSheet(model: model, sessionId: sessionId, contactId: contactId)
        }
    }

    /// The sheet is reachable while there is a turn on screen — working, answered, a card, a
    /// staged message, or an Auto-Reply suggestion for this chat. Once they are cleared the entry
    /// point goes with them.
    private var showsConversationAffordance: Bool {
        model.isWorking || model.answer != nil || model.messagePending != nil
            || model.autoDraft(for: contactId) != nil || !model.pending.isEmpty
    }

    private func send() {
        let text = whisper.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        whisper = ""
        PopopxHaptics.impact(.light)
        Task { await model.ask(text, sessionId: sessionId) }
    }
}

/// The card the tap happens on. 「确认写入日历」 is the only thing in this feature that can produce an
/// event, and it produces one exactly once: `PopopxEcoConfirmGate.confirm` removes the proposal before it
/// returns the write.
private struct PopopxCopilotConfirmCard: View {
    let item: PopopxEcoConfirmGate.Pending
    @ObservedObject var model: PopopxCopilotModel
    @State private var copied = false

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
            Text(item.proposal.description)
                .font(PopopxType.emphasis)
                .foregroundStyle(PopopxPalette.label)
                .fixedSize(horizontal: false, vertical: true)

            if !item.proposal.whenText.isEmpty {
                Text(item.proposal.whenText)
                    .font(PopopxType.meta)
                    .foregroundStyle(PopopxPalette.labelSecondary)
            }

            if let collision = model.collision(for: item) {
                // Two lines rather than one interpolated string: `Text`/`Label` overload between
                // `LocalizedStringKey` and `String`, and an interpolation is resolved as a *key*, which
                // would send an already-localized sentence back through the table.
                Label(PopopxCopilotCopy.conflictFootnote, systemImage: "exclamationmark.triangle.fill")
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.dangerInk)
                Text(spanText(collision))
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.dangerInk)
            }

            if !model.calendarGranted {
                Button(PopopxCopilotCopy.permissionTitle) {
                    Task { await model.askPermission() }
                }
                .font(PopopxType.secondary)
                .buttonStyle(PopopxPressButtonStyle(feedback: .light))
            }

            HStack(spacing: PopopxMetrics.spaceXS) {
                Button {
                    Task { await model.confirmOrAsk(item) }
                } label: {
                    Text(PopopxCopilotCopy.confirmWrite)
                        .font(PopopxType.emphasis)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, PopopxMetrics.spaceXS)
                }
                .buttonStyle(PopopxPressButtonStyle(feedback: .medium))

                Button {
                    model.dismiss(item)
                } label: {
                    Text(PopopxCopilotCopy.dismissProposal)
                        .font(PopopxType.secondary)
                        .padding(.vertical, PopopxMetrics.spaceXS)
                }
                .buttonStyle(PopopxPressButtonStyle(feedback: .light))
            }

            Button {
                UIPasteboard.general.string = model.ics(for: item)
                copied = true
            } label: {
                Text(copied ? PopopxCopilotCopy.written : PopopxCopilotCopy.copyICS)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelHint)
            }
            .buttonStyle(.plain)
        }
        .padding(PopopxMetrics.spaceS)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl, style: .continuous)
                .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
        )
    }

    /// The colliding interval as one plain `String`, so `Text` takes the non-localizing overload and the
    /// two already-localized times cannot be re-read as a format key.
    private func spanText(_ slot: PopopxEcoBusySlot) -> String {
        let range = slot.toLocalRange
        return "\(range.start.isoLocal()) – \(range.end.isoLocal())"
    }
}

/// The staged message card. Sending is a tap, and its button is the only code path in this feature
/// that reaches a conversation — the whisper bar itself still cannot send.
private struct PopopxCopilotMessageCard: View {
    let message: PopopxPendingMessage
    @ObservedObject var model: PopopxCopilotModel

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
            Text(verbatim: message.recipient)
                .font(PopopxType.meta)
                .foregroundStyle(PopopxPalette.labelSecondary)
            Text(verbatim: message.body)
                .font(PopopxType.emphasis)
                .foregroundStyle(PopopxPalette.label)
                .fixedSize(horizontal: false, vertical: true)

            HStack(spacing: PopopxMetrics.spaceXS) {
                Button {
                    Task { await model.sendMessage(message) }
                } label: {
                    Text(PopopxCopilotCopy.send)
                        .font(PopopxType.emphasis)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, PopopxMetrics.spaceXS)
                }
                .buttonStyle(PopopxPressButtonStyle(feedback: .medium))

                Button {
                    model.dismissMessage()
                } label: {
                    Text(PopopxCopilotCopy.dismissProposal)
                        .font(PopopxType.secondary)
                        .padding(.vertical, PopopxMetrics.spaceXS)
                }
                .buttonStyle(PopopxPressButtonStyle(feedback: .light))
            }
        }
        .padding(PopopxMetrics.spaceS)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl, style: .continuous)
                .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
        )
    }
}

/// The Auto-Reply draft. The same tap-to-send shape as the staged message card, with the reason a
/// would-be auto-send was kept back printed underneath, so the downgrade is visible rather than
/// mysterious.
private struct PopopxCopilotSuggestionCard: View {
    let suggestion: PopopxAutoReplySuggestion
    @ObservedObject var model: PopopxCopilotModel

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
            Label(PopopxAutoReplyCopy.suggestionLabel, systemImage: "sparkles")
                .font(PopopxType.meta)
                .foregroundStyle(PopopxPalette.labelSecondary)

            Text(verbatim: suggestion.body)
                .font(PopopxType.emphasis)
                .foregroundStyle(PopopxPalette.label)
                .fixedSize(horizontal: false, vertical: true)

            if let caption = PopopxAutoReplyCopy.triggerCaption(suggestion.trigger) {
                Text(caption)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelHint)
                    .fixedSize(horizontal: false, vertical: true)
            }

            HStack(spacing: PopopxMetrics.spaceXS) {
                Button {
                    Task { await model.sendAutoDraft(suggestion) }
                } label: {
                    Text(PopopxCopilotCopy.send)
                        .font(PopopxType.emphasis)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, PopopxMetrics.spaceXS)
                }
                .buttonStyle(PopopxPressButtonStyle(feedback: .medium))

                Button {
                    model.dismissAutoDraft(contactId: suggestion.contactId)
                } label: {
                    Text(PopopxCopilotCopy.dismissProposal)
                        .font(PopopxType.secondary)
                        .padding(.vertical, PopopxMetrics.spaceXS)
                }
                .buttonStyle(PopopxPressButtonStyle(feedback: .light))
            }
        }
        .padding(PopopxMetrics.spaceS)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl, style: .continuous)
                .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
        )
    }
}

/// 「本机助理实时协助中 · 数据不出设备」, with the off button next to it rather than three taps away.
private struct PopopxCopilotLiveIndicator: View {
    @ObservedObject var model: PopopxCopilotModel

    var body: some View {
        HStack(spacing: PopopxMetrics.spaceXS) {
            Circle()
                .fill(PopopxPalette.successInk)
                .frame(width: 8, height: 8)
                .accessibilityHidden(true)

            Text(PopopxCopilotCopy.liveIndicator)
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)

            Spacer(minLength: PopopxMetrics.spaceXS)

            Button(PopopxCopilotCopy.turnOff) { model.turnOff() }
                .font(PopopxType.caption)
                .buttonStyle(PopopxPressButtonStyle(feedback: .light))
        }
        .padding(.horizontal, PopopxMetrics.spaceS)
        .padding(.vertical, PopopxMetrics.spaceXS)
        .background(PopopxPalette.success, in: .rect(cornerRadius: PopopxMetrics.radiusChip, style: .continuous))
    }
}

// ---------------------------------------------------------------- The conversation sheet

/// The dedicated assistant conversation, expanded from the whisper bar. The bar stays a glance;
/// the sheet is where a long answer is readable above the keyboard, follow-up turns continue with
/// the same model and history, and the same confirm cards gate every write or send.
private struct PopopxCopilotConversationSheet: View {
    @ObservedObject var model: PopopxCopilotModel
    var sessionId: String
    /// The conversation the sheet was opened over; keys the Auto-Reply suggestion and the per-chat
    /// override mounted at the bottom.
    var contactId: Int64?
    @ObservedObject private var autoReply: PopopxAutoReplyStore

    @Environment(\.dismiss) private var dismissSheet
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var turns: [Turn] = []
    @State private var input = ""

    @MainActor
    init(model: PopopxCopilotModel, sessionId: String, contactId: Int64?) {
        _model = ObservedObject(wrappedValue: model)
        _autoReply = ObservedObject(wrappedValue: PopopxAutoReplyStore.shared)
        self.sessionId = sessionId
        self.contactId = contactId
    }

    private struct Turn: Identifiable {
        let id = UUID()
        let isUser: Bool
        let text: String
    }

    var body: some View {
        NavigationStack {
            ScrollViewReader { proxy in
                ScrollView {
                    VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                        ForEach(turns) { bubble($0) }
                        if model.isWorking {
                            HStack(spacing: PopopxMetrics.spaceXS) {
                                ProgressView()
                                    .controlSize(.small)
                                Text(PopopxCopilotCopy.generating)
                                    .font(PopopxType.caption)
                                    .foregroundStyle(PopopxPalette.labelSecondary)
                            }
                            .accessibilityElement(children: .combine)
                        }
                        if let suggestion = model.autoDraft(for: contactId) {
                            PopopxCopilotSuggestionCard(suggestion: suggestion, model: model)
                        }
                        if let message = model.messagePending {
                            PopopxCopilotMessageCard(message: message, model: model)
                        }
                        ForEach(model.pending) { item in
                            PopopxCopilotConfirmCard(item: item, model: model)
                        }
                        if turns.isEmpty, model.answer == nil, model.pending.isEmpty, model.messagePending == nil,
                           model.autoDraft(for: contactId) == nil {
                            Text(PopopxCopilotCopy.whisperFootnote)
                                .font(PopopxType.caption)
                                .foregroundStyle(PopopxPalette.labelHint)
                        }
                        if let contactId {
                            PopopxReplyPersonaCapsule(contactId: contactId)
                        }
                        PopopxAutoReplyChatOverridePicker(contactId: contactId, store: autoReply)
                        if let footnote = model.footnote {
                            Text(footnote)
                                .font(PopopxType.caption)
                                .foregroundStyle(PopopxPalette.labelHint)
                        }
                        Color.clear.frame(height: 1).id("bottom")
                    }
                    .padding(PopopxMetrics.spaceS)
                }
                .scrollDismissesKeyboard(.interactively)
                .onAppear(perform: seed)
                .onChange(of: turns.count) { _, _ in scrollToBottom(proxy) }
                .onChange(of: model.isWorking) { _, working in
                    if !working, turns.last?.isUser == true, let answer = model.answer {
                        turns.append(Turn(isUser: false, text: answer))
                    }
                    scrollToBottom(proxy)
                }
            }
            .safeAreaInset(edge: .bottom) { composer }
            .navigationTitle(PopopxCopilotCopy.sheetTitle)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(PopopxCopilotCopy.close) { dismissSheet() }
                }
            }
        }
        .presentationDetents([.large])
        .presentationDragIndicator(.visible)
    }

    private var composer: some View {
        HStack(spacing: PopopxMetrics.spaceXS) {
            Image(systemName: "sparkles")
                .font(PopopxType.sectionHeader)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .accessibilityHidden(true)

            TextField(PopopxCopilotCopy.realAskPrompt, text: $input)
                .font(PopopxType.body)
                .textFieldStyle(.plain)
                .submitLabel(.send)
                .onSubmit { send() }
                .disabled(model.isWorking)
                .accessibilityLabel(PopopxCopilotCopy.realAskPrompt)

            Button(action: send) {
                Group {
                    if model.isWorking {
                        ProgressView()
                            .controlSize(.small)
                    } else {
                        Image(systemName: "arrow.up.circle.fill")
                            .font(PopopxType.sectionHeader)
                            .foregroundStyle(PopopxPalette.label)
                    }
                }
                .frame(width: PopopxMetrics.minHitTarget, height: PopopxMetrics.minHitTarget)
                .contentShape(Rectangle())
            }
            .buttonStyle(PopopxPressButtonStyle(feedback: .light))
            .disabled(model.isWorking || input.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        }
        .padding(.horizontal, PopopxMetrics.spaceS)
        .padding(.vertical, PopopxMetrics.spaceXS)
        .background(PopopxPalette.cardHigh)
    }

    private func bubble(_ turn: Turn) -> some View {
        Text(verbatim: turn.text)
            .font(PopopxType.secondary)
            .foregroundStyle(turn.isUser ? PopopxPalette.label : PopopxPalette.labelSecondary)
            .fixedSize(horizontal: false, vertical: true)
            .padding(PopopxMetrics.spaceS)
            .background(
                turn.isUser ? PopopxPalette.cardHigh : PopopxPalette.card,
                in: .rect(cornerRadius: PopopxMetrics.radiusControl, style: .continuous)
            )
            .frame(maxWidth: .infinity, alignment: turn.isUser ? .trailing : .leading)
    }

    private func send() {
        let text = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty, !model.isWorking else { return }
        input = ""
        turns.append(Turn(isUser: true, text: text))
        Task {
            await model.ask(text, sessionId: sessionId)
            // Turns that never flip `isWorking` — a staged message card, a no-contact answer —
            // reach here without the onChange append; this closes that gap and skips prose the
            // onChange already appended.
            if turns.last?.isUser == true, let answer = model.answer {
                turns.append(Turn(isUser: false, text: answer))
            }
        }
    }

    /// The bar may already have answered before the sheet opened; its last question and answer
    /// become the first two turns. `turns.isEmpty` guards against re-seeding on a re-appear.
    private func seed() {
        guard turns.isEmpty, let question = model.lastQuestion, !question.isEmpty else { return }
        turns.append(Turn(isUser: true, text: question))
        if let answer = model.answer, !model.isWorking {
            turns.append(Turn(isUser: false, text: answer))
        }
    }

    private func scrollToBottom(_ proxy: ScrollViewProxy) {
        withAnimation(reduceMotion ? nil : Animation.easeOut(duration: 0.2)) {
            proxy.scrollTo("bottom", anchor: .bottom)
        }
    }
}

/// 「发现 → 我的私人助理」. The full-screen version of the whisper bar: the same model, the same gate, and
/// the only place the real-time assist can be switched on.
struct PopopxCopilotAssistantView: View {
    @ObservedObject private var model: PopopxCopilotModel
    @Environment(\.dismiss) private var dismissEnvironment

    @State private var prompt = ""
    @State private var realtime = false

    @MainActor
    init(model: PopopxCopilotModel? = nil) {
        // `nil` rather than `.shared` as the default: a default argument is evaluated in the caller's
        // (nonisolated) context, so naming the main-actor singleton there is a concurrency error. Resolved
        // inside the initializer, which is main-actor like the singleton.
        let model = model ?? .shared
        _model = ObservedObject(wrappedValue: model)
        _realtime = State(initialValue: model.observer == .realtimeSession)
    }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    if model.showsLiveIndicator { PopopxCopilotLiveIndicator(model: model) }

                    Toggle(PopopxCopilotCopy.realtimeToggle, isOn: $realtime)
                        .font(PopopxType.body)
                        .onChange(of: realtime) { _, on in model.setRealtime(on, sessionId: "discover") }

                    Toggle(PopopxCopilotCopy.permissionTitle, isOn: permissionBinding)
                        .font(PopopxType.body)

                    Text(PopopxCopilotCopy.engineNote)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelHint)
                } footer: {
                    Text(model.calendarGranted ? PopopxCopilotCopy.whisperFootnote : PopopxCopilotCopy.permissionDenied)
                }

                // The shortcut entry the ruling asks the Discover page to carry; the full page
                // also lives under Settings → Local AI engines.
                Section(PopopxAutoReplyCopy.title) {
                    NavigationLink {
                        PopopxAutoReplySettingsView()
                    } label: {
                        VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                            Text(PopopxAutoReplyCopy.title)
                                .font(PopopxType.emphasis)
                            Text(PopopxAutoReplyCopy.subtitle)
                                .font(PopopxType.caption)
                                .foregroundStyle(PopopxPalette.labelSecondary)
                        }
                    }
                }

                Section(PopopxCopilotCopy.sheetTitle) {
                    VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                        TextField(PopopxCopilotCopy.realAskPrompt, text: $prompt)
                            .font(PopopxType.body)
                            .textFieldStyle(.plain)
                            .submitLabel(.send)
                            .onSubmit { ask() }

                        Text(PopopxCopilotCopy.slashTokens)
                            .font(PopopxType.caption)
                            .foregroundStyle(PopopxPalette.labelHint)

                        Button(PopopxCopilotCopy.askPrompt, action: ask)
                            .font(PopopxType.emphasis)
                            .buttonStyle(PopopxPressButtonStyle(feedback: .medium))
                            .disabled(model.isWorking || prompt.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }

                    if let answer = model.answer {
                        Text(answer)
                            .font(PopopxType.secondary)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                    }

                    ForEach(model.pending) { item in
                        PopopxCopilotConfirmCard(item: item, model: model)
                    }

                    if let message = model.messagePending {
                        PopopxCopilotMessageCard(message: message, model: model)
                    }

                    if let footnote = model.footnote {
                        Text(footnote)
                            .font(PopopxType.caption)
                            .foregroundStyle(PopopxPalette.labelHint)
                    }
                }
            }
            .navigationTitle(PopopxCopilotCopy.entryTitle)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(PopopxCopilotCopy.dismissProposal) { dismissEnvironment() }
                }
            }
            .scrollDismissesKeyboard(.interactively)
        }
    }

    /// A toggle whose only setter is the system dialog. Switching it off sends the user to Settings, because
    /// an app may not revoke a grant it did not make, and a toggle that silently stayed on would be worse.
    private var permissionBinding: Binding<Bool> {
        Binding(
            get: { model.calendarGranted },
            set: { granted in
                guard !granted else { Task { await model.askPermission() }; return }
                dismissEnvironment()
            }
        )
    }

    private func ask() {
        let text = prompt.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        prompt = ""
        Task { await model.ask(text) }
    }
}


// MARK: - Schedule composer

enum PopopxScheduleComposerCopy {
    static var title: String { NSLocalizedString("Schedule a time", comment: "schedule composer") }
    static var counterTitle: String { NSLocalizedString("Suggest another time", comment: "schedule composer") }
    static var hint: String {
        NSLocalizedString("Pick 2–4 times that could work; the other side picks one.", comment: "schedule composer")
    }
    static var addSlot: String { NSLocalizedString("Add a time", comment: "schedule composer") }
    static var removeSlot: String { NSLocalizedString("Remove time", comment: "schedule composer") }
    static var suggest: String { NSLocalizedString("Suggest free times from my calendar", comment: "schedule composer") }
    static var suggestionEmpty: String {
        NSLocalizedString("No free windows in the next three days — pick times by hand.", comment: "schedule composer")
    }
    static var suggestionDenied: String {
        NSLocalizedString("Calendar access is off — pick times by hand.", comment: "schedule composer")
    }
    static var sendFormat: String { NSLocalizedString("Send %lld times", comment: "schedule composer action") }
    static var cancel: String { NSLocalizedString("Cancel", comment: "schedule composer action") }
}

/// The form behind the "+" panel's Schedule cell and the card's counter button. It only builds a
/// `popopx.schedule.negotiate.v1` value — sending is the caller's business (the composer sends on
/// the plain-message path, the card on the signalling path). The "suggest" button reads free/busy
/// windows through `PopopxEventKitCalendar.freeSlots`, which is numbers-only by construction.
struct PopopxScheduleComposerSheet: View {
    let counterOf: PopopxScheduleProposal?
    let onSend: (PopopxScheduleProposal) -> Void

    private struct DraftSlot: Identifiable {
        let id = UUID()
        var start: Date
        var minutes: Int
    }

    @Environment(\.dismiss) private var dismiss
    @State private var draftSlots: [DraftSlot] = []
    @State private var suggesting = false
    @State private var suggestionNote: String?
    @State private var sending = false

    private var isCounter: Bool { counterOf != nil }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: PopopxMetrics.spaceM) {
                    privacyCard
                    Text(verbatim: PopopxScheduleComposerCopy.hint)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                    ForEach($draftSlots) { $slot in
                        slotRow($slot)
                    }
                    if draftSlots.count < 4 {
                        Button {
                            addSlot()
                        } label: {
                            HStack(spacing: PopopxMetrics.space2XS) {
                                Image(systemName: "plus.circle")
                                Text(verbatim: PopopxScheduleComposerCopy.addSlot)
                            }
                            .font(PopopxType.emphasis)
                            .foregroundStyle(PopopxPalette.brand)
                            .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget, alignment: .leading)
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                    }
                    suggestBlock
                }
                .padding(.horizontal, PopopxMetrics.gutter)
                .padding(.vertical, PopopxMetrics.spaceM)
            }
            .background(PopopxPalette.base)
            .navigationTitle(isCounter ? PopopxScheduleComposerCopy.counterTitle : PopopxScheduleComposerCopy.title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button {
                        dismiss()
                    } label: {
                        Text(verbatim: PopopxScheduleComposerCopy.cancel)
                    }
                }
            }
            .safeAreaInset(edge: .bottom) { sendBar }
        }
        .onAppear(perform: seed)
    }

    private var privacyCard: some View {
        HStack(spacing: PopopxMetrics.space2XS) {
            Image(systemName: "lock.fill")
                .font(PopopxType.caption)
            Text(verbatim: PopopxScheduleCopy.privacyLine)
                .font(PopopxType.caption)
                .fixedSize(horizontal: false, vertical: true)
        }
        .foregroundStyle(PopopxPalette.meshInk)
        .padding(PopopxMetrics.spaceS)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(PopopxPalette.mesh.opacity(0.12), in: .rect(cornerRadius: PopopxMetrics.radiusControl))
        .accessibilityElement(children: .combine)
    }

    private func slotRow(_ slot: Binding<DraftSlot>) -> some View {
        HStack(spacing: PopopxMetrics.spaceS) {
            DatePicker(
                "",
                selection: slot.start,
                in: Date()...,
                displayedComponents: [.date, .hourAndMinute]
            )
            .labelsHidden()
            .datePickerStyle(.compact)
            Picker("", selection: slot.minutes) {
                ForEach([15, 30, 45, 60, 90], id: \.self) { value in
                    Text(verbatim: PopopxScheduleTime.durationText(value)).tag(value)
                }
            }
            .labelsHidden()
            .pickerStyle(.menu)
            // The menu compresses character-by-character when the DatePicker claims the row, so the
            // duration keeps its intrinsic width and the date picker absorbs the squeeze.
            .fixedSize()
            if draftSlots.count > 2 {
                Button {
                    let id = slot.wrappedValue.id
                    draftSlots.removeAll { $0.id == id }
                } label: {
                    Image(systemName: "xmark.circle.fill")
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.labelHint)
                        .frame(width: PopopxMetrics.minHitTarget, height: PopopxMetrics.minHitTarget)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(Text(verbatim: PopopxScheduleComposerCopy.removeSlot))
            }
        }
        .padding(PopopxMetrics.spaceS)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
        )
    }

    private var suggestBlock: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
            Button {
                guard !suggesting else { return }
                suggesting = true
                Task { await suggestFreeTimes() }
            } label: {
                HStack(spacing: PopopxMetrics.space2XS) {
                    if suggesting {
                        ProgressView().controlSize(.small)
                    } else {
                        Image(systemName: "sparkles")
                    }
                    Text(verbatim: PopopxScheduleComposerCopy.suggest)
                }
                .font(PopopxType.emphasis)
                .foregroundStyle(PopopxPalette.brand)
                .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget, alignment: .leading)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .disabled(suggesting)
            if let suggestionNote {
                Text(verbatim: suggestionNote)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    private var sendBar: some View {
        VStack(spacing: 0) {
            Rectangle()
                .fill(PopopxPalette.hairlineInner)
                .frame(height: PopopxMetrics.hairline)
            Button {
                send()
            } label: {
                HStack(spacing: PopopxMetrics.space2XS) {
                    if sending {
                        ProgressView()
                            .controlSize(.mini)
                            .tint(PopopxPalette.onBrand)
                    }
                    Text(verbatim: String(format: PopopxScheduleComposerCopy.sendFormat, draftSlots.count))
                }
                .font(PopopxType.emphasis)
                .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget)
                .background(PopopxPalette.brand, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
                .foregroundStyle(PopopxPalette.onBrand)
                .contentShape(RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl))
            }
            .buttonStyle(PopopxPressButtonStyle(feedback: .medium))
            .disabled(!canSend || sending)
            .opacity(canSend && !sending ? 1 : 0.55)
            .padding(.horizontal, PopopxMetrics.gutter)
            .padding(.vertical, PopopxMetrics.spaceS)
        }
        .background(PopopxPalette.base)
    }

    private var canSend: Bool {
        (2...4).contains(draftSlots.count)
    }

    private func seed() {
        guard draftSlots.isEmpty else { return }
        let calendar = Calendar.current
        let now = Date()
        var components = calendar.dateComponents([.year, .month, .day, .hour], from: now.addingTimeInterval(3_600))
        components.minute = 0
        let first = calendar.date(from: components) ?? now.addingTimeInterval(3_600)
        let second = calendar.date(byAdding: .day, value: 1, to: first) ?? first.addingTimeInterval(86_400)
        draftSlots = [
            DraftSlot(start: first, minutes: 30),
            DraftSlot(start: second, minutes: 30),
        ]
    }

    private func addSlot() {
        guard draftSlots.count < 4 else { return }
        let base = draftSlots.last?.start ?? Date().addingTimeInterval(3_600)
        let next = Calendar.current.date(byAdding: .hour, value: 2, to: base) ?? base.addingTimeInterval(7_200)
        draftSlots.append(DraftSlot(start: next, minutes: 30))
    }

    private func suggestFreeTimes() async {
        suggesting = true
        suggestionNote = nil
        defer { suggesting = false }
        let calendar = PopopxEventKitCalendar()
        var granted = calendar.permissionsGranted()
        if !granted { granted = await calendar.requestPermissions() }
        guard granted else {
            suggestionNote = PopopxScheduleComposerCopy.suggestionDenied
            return
        }
        let nowMinutes = PopopxScheduleCalendarWriter.localMinutes(Int(Date().timeIntervalSince1970))
        let windows = await calendar.freeSlots(
            windowStartEpochMinutes: nowMinutes,
            windowEndEpochMinutes: nowMinutes + 3 * 24 * 60
        )
        var drafts: [DraftSlot] = []
        for window in windows {
            guard drafts.count < 4, window.durationMinutes >= 15 else { continue }
            // Snap to the next half hour so the suggestion is a time a person would have typed.
            var start = window.startEpochMinutes
            let remainder = start % 30
            if remainder != 0 { start += 30 - remainder }
            let available = window.endEpochMinutes - start
            guard available >= 15 else { continue }
            let minutes = available >= 45 ? 45 : (available >= 30 ? 30 : 15)
            drafts.append(
                DraftSlot(start: PopopxScheduleCalendarWriter.date(fromLocalMinutes: start), minutes: minutes)
            )
        }
        if drafts.isEmpty {
            suggestionNote = PopopxScheduleComposerCopy.suggestionEmpty
        } else {
            draftSlots = drafts
        }
    }

    private func send() {
        guard canSend, !sending else { return }
        let prefix = isCounter ? "c" : "s"
        let slots = draftSlots.enumerated().map { index, draft in
            PopopxScheduleSlot(
                id: "\(prefix)\(index + 1)",
                start: Int((draft.start.timeIntervalSince1970 / 60).rounded(.down)) * 60,
                minutes: draft.minutes
            )
        }
        let proposal = PopopxScheduleProposal(
            threadId: counterOf?.threadId ?? Self.newThreadId(),
            round: (counterOf?.round ?? 0) + 1,
            state: isCounter ? .counter : .propose,
            slots: slots,
            updatedAt: Self.timestamp()
        )
        // The receiver's parser is the same code; a value it would refuse must not leave here.
        guard PopopxScheduleWire.isValid(proposal) else { return }
        // Claimed synchronously right before handing over: the sheet dismisses on `onSend`, and a
        // second tap landing during the dismissal must not hand the same draft over twice.
        sending = true
        onSend(proposal)
    }

    private static func newThreadId() -> String {
        "sched-" + UUID().uuidString.prefix(8).lowercased()
    }

    private static func timestamp() -> String {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime]
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        return formatter.string(from: Date())
    }
}
