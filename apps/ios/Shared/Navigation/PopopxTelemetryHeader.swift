//
//  PopopxTelemetryHeader.swift
//  POPOPX (iOS)
//
//  [Phase 3 · 1] The Messages top bar: identity + "+".
//
//  Left: identity switcher capsule + brand mark (triple-tap = the second entry point of the panic wipe).
//  Right: a WeChat-style "+" menu — add friend, start a group chat or encrypted channel, create a public channel, scan, generate a one-time connection link.
//  2026-12-01: the node badge and the network / Bluetooth status capsule moved out of this row into the
//  "Encrypted" status row under the filters (`PopopxHomeStatusRow`, same file) — the row was budgeted to
//  the last point and the two clusters read as squeezed symbols there.
//
//  This layer only renders and dispatches: the real clearing, connection setup, and URL planning all live inside the callees, and this file touches none of them.
//  Design values come uniformly from Shared/Theme/PopopxTheme.swift (PopopxPalette / PopopxMetrics / PopopxType /
//  PopopxMaterial); this file contains no raw color value and no raw font size.
//
//  Panic wipe is not reimplemented: the triple-tap detection, the confirmation dialog, and the wipe order all live in `PopopxPanicWipeArming`
//  (PopopxMeshKit/Sources/PopopxMeshUI/PanicWipeManager.swift:360), and the app root has already mounted it once with
//  `PopopxMeshPanicWipeMount` (Shared/Model/POPOPXAPI.swift:4053). The mark in this file merely
//  **second entry point**: forwards the tap into the same state machine, and the confirmation dialog is still presented from that one place at the root - never two alerts
//  competing for the same arming.
//
//  The network tier deliberately does not read `UserNetworkInfo.networkType`: that enum is marked in POPOPXChat/ChatTypes.swift as
//  `@available(*, deprecated, 4.0)`, and its first case itself says "should not happen". Here we use the package's
//  `NetworkStateMonitor` (PopopxMeshKit/Router/NetworkStateMonitor.swift:290) - it is the source of truth for NWPath,
//  and `PopopxNetworkPath.displayText` is already in Chinese, so no second set of wording is needed.
//
//  ⚠️ Xcode project integration: this file must be dragged into the POPOPX (iOS) target by hand. The iron rule forbids scripts from modifying project.pbxproj.
//

import SwiftUI
import Combine
import CoreBluetooth
import PopopxMeshKit
import PopopxMeshUI
import POPOPXChat

// MARK: - Status tiers

/// The semantic tiers of the middle capsule, plus that decision table.
enum PopopxHeaderSignal: Hashable {
    /// No path reading yet: a neutral point, we do not guess on the user's behalf.
    case unknown
    /// The public network is available and the path is clean (Wi-Fi / wired).
    case online
    /// The public network is available but discounted: cellular, restricted (low data mode) or a personal hotspot.
    case degraded(reason: String)
    /// Only BLE near-field is left - it says plainly that the online channel is down.
    case meshOnly(note: String)
    /// Neither side is reachable.
    case offline

    var label: String {
        switch self {
        case .unknown: PopopxTelemetryCopy.unknown
        case .online: PopopxTelemetryCopy.online
        case let .degraded(reason): PopopxTelemetryCopy.onlineDegraded(reason)
        case let .meshOnly(note): note
        case .offline: PopopxTelemetryCopy.offline
        }
    }

    var symbol: String {
        switch self {
        case .unknown: "questionmark"
        case .online: "wifi"
        case .degraded: "wifi"
        case .meshOnly: "antenna.radiowaves.left.and.right"
        case .offline: "wifi.slash"
        }
    }

    /// Colour carries only the channel semantics (§1.1): online and degraded are both SMP and share `brand`, "cellular/restricted" is told apart by the text;
    /// §1.4 clause 4 forbids a permanent green, so the online tier does not use `successInk`, and there is no warning colour at all.
    var tint: Color {
        switch self {
        case .unknown: PopopxPalette.labelHint
        case .online: PopopxPalette.brand
        case .degraded: PopopxPalette.brand
        case .meshOnly: PopopxPalette.meshInk
        case .offline: PopopxPalette.labelSecondary
        }
    }

    /// Only the "near-field" tier breathes: it is a degraded state and needs to be noticed; the other tiers are static facts.
    var isBreathing: Bool {
        if case .meshOnly = self { return true }
        return false
    }

    /// Decision priority: near-field link > no reading > unavailable > discounted online > clean online.
    ///
    /// - Parameter proximityActive: reported by whoever mounts this as "the proximity engine is running right now". Deliberately no global signal bus is built:
    ///   `PopopxProximityEngine` is an `ObservableObject` held by the face-to-face page itself, the header cannot reach it and should not guess,
    ///   so this tier can only be set by the host that holds both ends, calling `PopopxTelemetryModel.update(proximityActive:)` when that page appears/disappears.
    ///   The wiring was completed in the fourth phase: `PopopxProximitySheetModel.begin()`/`finish()` (:64/:69) and
    ///   `shareByTapDrop()` (:101, handing over the period while ranging) write to `PopopxTelemetryModel.shared`.
    /// - Parameter path: nil = not a single NWPath has been read yet.
    static func resolve(proximityActive: Bool, directPeerCount: Int, path: PopopxNetworkPath?) -> PopopxHeaderSignal {
        if proximityActive {
            return .meshOnly(note: directPeerCount > 0
                ? PopopxTelemetryCopy.nearby(directPeerCount)
                : PopopxTelemetryCopy.nearbyOnly)
        }
        guard let path else { return .unknown }
        if !path.isConnected {
            return directPeerCount > 0 ? .meshOnly(note: PopopxTelemetryCopy.meshOnly(directPeerCount)) : .offline
        }
        if path.isExpensive || path.isConstrained || path.interface == .cellular {
            return .degraded(reason: degradedReason(path))
        }
        return .online
    }

    private static func degradedReason(_ path: PopopxNetworkPath) -> String {
        if path.isConstrained { return PopopxTelemetryCopy.lowDataMode }
        switch path.interface {
        case .cellular: return PopopxTelemetryCopy.cellular
        case .wifi: return PopopxTelemetryCopy.personalHotspot
        default: return PopopxTelemetryCopy.restricted
        }
    }
}

// MARK: - Status sources

/// Twists three real sources into a single tier: `NetworkStateMonitor` (public network path), `BluetoothHealthMonitor` (radio),
/// `PopopxMeshStateSource` (direct node count), plus the host reporting that "the proximity engine is running".
///
/// The pure decision lives in `PopopxHeaderSignal.resolve`; this class only subscribes and caches, so that table can be verified on its own, outside SwiftUI.
@MainActor
@Observable
final class PopopxTelemetryModel {
    /// The single process-wide instance of the top bar tier. It exists for exactly one reason: the end that reports "near-field is running" (the face-to-face page) and the end that renders the top bar
    /// (the messages page) are not the same host - the messages page `ChatsListView.swift:189` renders it, while `PopopxProximityAddContactView`
    /// writes it from its `begin()`/`finish()`. Building yet another bus just for it would be the redundant part; the "host that holds both ends" the `resolve` comment asks for
    /// is therefore this one object. `start()` is idempotent (it subscribes only when `pathStream == nil`), so repeated mounts cannot double-subscribe.
    static let shared = PopopxTelemetryModel()

    private(set) var signal: PopopxHeaderSignal = .unknown
    private(set) var radioState: PopopxBluetoothState = .unknown
    /// Whether the Cabin fuse is on. Off means there is no mesh radio to report on at all, so the
    /// Bluetooth capsule states a plain "Off" instead of an unknown tier nobody started.
    private(set) var fuseOn = false

    private var path: PopopxNetworkPath?
    private var proximityActive = false
    private var directPeerCount = 0
    private var pathStream: Task<Void, Never>?
    private var radioStream: Task<Void, Never>?
    private var fuseMirror: AnyCancellable?

    /// The raw device path reading behind the "local network" capsule: nil = no NWPath yet.
    /// Exposed instead of a second stream so the capsule and the explainer read one truth.
    var localPath: PopopxNetworkPath? { path }

    /// Written in the method body rather than on a default parameter: `= .shared` evaluates in a non-isolated context and would hit the `@MainActor` Swift 6 isolation error.
    private var mesh: PopopxMeshRuntime { .shared }

    /// Subscribes to public network path changes. Idempotent: if already subscribed it returns straight away, so one stream is never consumed twice.
    func start(runtime: PopopxMeshRuntime? = nil) async {
        guard pathStream == nil else { return }
        let runtime = runtime ?? mesh
        // The system path monitor is started here, not left to the mesh router: this row must read
        // the real Wi-Fi/cellular path from the first frame of Messages, while the router only runs
        // after the Cabin switch turns the mesh on. Leaving the start to the router was the
        // 2026-12-04 bug — all three capsules sat grey until `Cabin offline mesh` was flipped.
        // `startIfNeeded()` is idempotent, and nothing in production stops this monitor, so one
        // start here covers the whole process; the router's own `start()` stays a no-op.
        await NetworkStateMonitor.shared.startIfNeeded()
        pathStream = Task { [weak self] in
            for await path in await NetworkStateMonitor.shared.pathChanges() {
                self?.apply(path: path)
            }
        }
        // Live radio transitions. The mesh engine publishes `.bluetoothState` on start and on every
        // CBCentralManager update while the fuse is on, and the hub is a fan-out: subscribing to the
        // same broadcast lets the Bluetooth capsule follow the Cabin switch in real time instead of
        // only at the next unrelated refresh. With the fuse off no events flow — correct, since the
        // capsule then legitimately reads "Off" through `fuseOn`.
        radioStream = Task { [weak self] in
            for await event in await PopopxMeshEventHub.shared.subscribe() {
                guard case let .bluetoothState(state) = event else { continue }
                self?.apply(radio: state)
            }
        }
        // A fuse flip changes what the Bluetooth capsule may claim. Mirroring the switch keeps that
        // within one MainActor hop of the toggle; the radio event above then refines the reading as
        // the engine starts reporting its own state.
        fuseMirror = runtime.$isFuseOn
            .removeDuplicates()
            .sink { _ in
                Task { @MainActor in await PopopxTelemetryModel.shared.refresh() }
            }
        await refresh(runtime: runtime)
    }

    func stop() {
        pathStream?.cancel()
        pathStream = nil
        radioStream?.cancel()
        radioStream = nil
        fuseMirror?.cancel()
        fuseMirror = nil
    }

    /// Entry point for the near-field tier: called by the host that holds both the top bar and the face-to-face page when that page appears/disappears (see the notes on `resolve`).
    func update(proximityActive: Bool, runtime: PopopxMeshRuntime? = nil) async {
        self.proximityActive = proximityActive
        await refresh(runtime: runtime)
    }

    /// Re-reads the radio and the direct node count.
    ///
    /// `directPeerCount` refreshes only here and on path changes: `PopopxMeshStateSource.state` is observable, it is true,
    /// but attaching another layer of subscription for one capsule would invalidate the whole view tree along with it, which is not worth it.
    /// `BluetoothHealthMonitor` is an actor (`:59`), so this has to be async.
    func refresh(runtime: PopopxMeshRuntime? = nil) async {
        let runtime = runtime ?? mesh
        fuseOn = runtime.isFuseOn
        radioState = await runtime.healthMonitor.currentRadioState
        directPeerCount = runtime.stateSource.state.peers.filter(\.isDirect).count
        recompute()
    }

    private func apply(path: PopopxNetworkPath) {
        self.path = path
        recompute()
    }

    private func apply(radio: PopopxBluetoothState) {
        radioState = radio
    }

    /// What the Bluetooth capsule says. With the fuse off there is no radio to report on, so the
    /// tier is a plain "Off" — not the empty unknown of a monitor that was never started.
    var bluetoothTierWords: String {
        fuseOn
            ? PopopxDualStatusCapsule.words(for: radioState, permissionNotDetermined: CBManager.authorization == .notDetermined)
            : PopopxTelemetryCopy.off
    }

    private func recompute() {
        #if DEBUG
        // Screenshot builds need each tier on demand: the simulator cannot really lose its network
        // and gain a Bluetooth neighbour, so the launch arguments pin the tier instead.
        let arguments = ProcessInfo.processInfo.arguments
        if arguments.contains("-PopopxForceOfflineNearby") {
            signal = .meshOnly(note: PopopxTelemetryCopy.meshOnly(2))
            return
        }
        if arguments.contains("-PopopxForceEncrypted") {
            signal = .online
            return
        }
        #endif
        signal = .resolve(proximityActive: proximityActive, directPeerCount: directPeerCount, path: path)
    }
}

// MARK: - Left: identity switching

/// Identity-switch capsule: a plain `Picker` that only writes the selected userId back into the host's binding.
///
/// Deliberately does not call `changeActiveUserAsync_` here: switching the current user makes the api layer reload sessions and rebuild the whole chat view tree,
/// and that is the host's job. `identities` is passed `chatModel.users.map(\.user)`.
struct PopopxIdentitySwitcher: View {
    @Binding var userId: Int64?
    var identities: [User] = []
    /// The split-column variant: a sidebar's top row hands the identity capsule only ~50pt, and
    /// a menu label that gets less than one character wraps into a vertical column (the round-9
    /// note below describes the same failure). The compact tier keeps the symbol, the menu and the
    /// spoken name, and drops only the visible name text - never the feature.
    var compact = false

    var body: some View {
        // The compact tier is a `Menu`, not a compressed `Picker`: the menu-picker label is laid
        // out on the UIKit side, and at sidebar width it kept painting the selection text as a
        // vertical column even after the SwiftUI label went icon-only (measured 44×215pt,
        // StaticText 4×202pt at 330pt column). The `Menu` label is pure SwiftUI and stays a pill.
        if compact {
            Menu {
                ForEach(identities) { user in
                    Button(user.displayName) { userId = user.userId }
                }
            } label: {
                compactLabel
            }
            .menuIndicator(.hidden)
            .accessibilityLabel(PopopxTelemetryCopy.switchIdentity)
            .accessibilityValue(currentName)
        } else {
        Picker(selection: $userId) {
            ForEach(identities) { user in
                Text(verbatim: user.displayName)
                    .lineLimit(1)
                    .truncationMode(.tail)
                    .allowsTightening(false)
                    .tag(Optional(user.userId))
            }
        } label: {
            HStack(spacing: PopopxMetrics.spaceXS) {
                Image(systemName: "person.crop.circle")
                    .font(PopopxType.secondary)
                    .fixedSize()
                Text(verbatim: currentName)
                    .font(PopopxType.secondary)
                    .lineLimit(1)
                    .truncationMode(.tail)
                    // No letter-spacing tightening, no font-size reduction: a long name may only be truncated. From real-device round 5 onwards this element's footprint in the top bar
                    // is capped by `headerIdentityMaxWidth` (240 since the status pills moved out of the row); the trio is written out in full so that "wrapping" is impossible
                    // structurally at this layer, instead of depending on the width the outer layer hands out.
                    .allowsTightening(false)
                    // Real-device round 9: a cap alone does not stop wrapping. The label of `Picker(.menu)` is laid out on the UIKit side,
                    // so once the outer clamp reaches the `HStack` it still has to be shared with the symbol and the chevron, and by the time the proposal reaches the text it is already
                    // narrower than the name, while `lineLimit(1)` does not stop line breaks inside a menu label. Here the text's own width is clamped hard:
                    // the cap minus the left/right insets 16×2, the person symbol 18, the chevron 11, two gaps 4×2 = 69pt (240 - 69 = 171),
                    // then pinning `fixedSize(horizontal: false, vertical: true)` - vertically it may occupy only one line height,
                    // and any name beyond that is truncated instead of ever making this row taller.
                    .frame(maxWidth: PopopxMetrics.headerIdentityMaxWidth - 69, alignment: .leading)
                    .fixedSize(horizontal: false, vertical: true)
                Image(systemName: "chevron.down")
                    .font(PopopxType.microTag)
                    .fixedSize()
                    .opacity(0.7)
            }
            .foregroundStyle(PopopxPalette.label)
            .padding(.horizontal, PopopxMetrics.spaceM)
            .frame(height: PopopxMetrics.space2XL)
            .popopxGlass(.frost, in: Capsule(), wash: PopopxPalette.brand)
            .overlay {
                Capsule().strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
            }
            .contentShape(.capsule)
        }
        .pickerStyle(.menu)
        .accessibilityLabel(PopopxTelemetryCopy.switchIdentity)
        .accessibilityValue(currentName)
        }
    }

    /// The icon-only capsule of the compact tier: same 48pt row height and stroke as the full
    /// tier, 50pt wide so a 330pt sidebar row keeps ~56pt of slack.
    private var compactLabel: some View {
        Image(systemName: "person.crop.circle")
            .font(PopopxType.secondary)
            .fixedSize()
            .foregroundStyle(PopopxPalette.label)
            .padding(.horizontal, PopopxMetrics.spaceM)
            .frame(height: PopopxMetrics.space2XL)
            .popopxGlass(.frost, in: Capsule(), wash: PopopxPalette.brand)
            .overlay {
                Capsule().strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
            }
            .contentShape(.capsule)
    }

    private var currentName: String {
        identities.first { $0.userId == userId }?.displayName ?? PopopxTelemetryCopy.noIdentity
    }
}

// MARK: - Middle: capsules

/// A single status capsule. Also reused on its own, e.g. the Bluetooth health page uses it to show the radio tier.
struct PopopxStatusPill: View {
    let symbol: String
    let text: String
    let tint: Color
    var pulsing = false

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var dimmed = false

    var body: some View {
        // The two tiers each have their own outer shape, and both now stand 32 high: the dot tier is a locked 32×32 square
        // (`.frame(width:height:)` pins min/ideal/max to the same value, no matter how much the parent layout yields, and
        // the background and stroke switch to a true circle with it); the labelled tier matches the relay capsule beside it
        // in the Messages status row (32 high, `spaceS` horizontal padding), so the two capsules of one row read as equal.
        Group {
            if dotOnly {
                cluster
                    .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
                    .popopxGlass(.frost, in: Circle(), wash: PopopxPalette.brand)
                    .overlay {
                        Circle().strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
                    }
            } else {
                cluster
                    .padding(.horizontal, PopopxMetrics.spaceS)
                    .frame(height: PopopxMetrics.spaceXL)
                    .popopxGlass(.frost, in: Capsule(), wash: PopopxPalette.brand)
                    .overlay {
                        Capsule().strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
                    }
                    // Real-device round 9, the "outer ring deformed" tier: a bare `.frame(height:)` pins only the height while the width still yields to the outer
                    // proposal, so the capsule could be clamped narrower than the dot + symbol inside it, and the stroke was crushed into a horizontal ellipse.
                    // `fixedSize` clamps this one back to its content width: better that the whole row overflows (`ViewThatFits` first downshifts to the dot tier,
                    // whose 32×32 frame is locked and takes no part in yielding) than that the outer ring be smaller than what it has to enclose.
                    // Does not conflict with the `:364-365` line about "callers must not apply `.fixedSize()` to it again": that one says do not clamp
                    // outside `PopopxDualStatusCapsule`, which would pin the three tiers to the widest one; what is clamped here is inside a single candidate.
                    .fixedSize(horizontal: true, vertical: false)
            }
        }
        .onAppear { restart() }
        .onChange(of: pulsing) { _, _ in restart() }
        .onChange(of: text) { _, _ in restart() }
    }

    /// The dot-only tier (the wide-screen downgrade tier), whose outer ring is a true circle.
    private var dotOnly: Bool { text.isEmpty }

    /// Content shared by both tiers: status dot + symbol + (only in the labelled tier) a short phrase.
    private var cluster: some View {
        HStack(spacing: PopopxMetrics.spaceXS) {
            Circle()
                .fill(tint)
                .frame(width: PopopxMetrics.spaceXS, height: PopopxMetrics.spaceXS)
                // When the top bar is squeezed narrow by a long nickname, `frame(width:height:)` only clamps down to the smaller proposal, and the 8×8 dot
                // gets crushed into a horizontal ellipse (real-device round 3: the "outer ring deformed" on the network and Bluetooth capsules).
                // `fixedSize` locks only this one dot; the whole cluster still yields under the original rules - see the two corollaries in
                // `PopopxDualStatusCapsule.body` about callers not applying `.fixedSize()` to it again.
                .fixedSize()
                .opacity(dimmed ? 0.45 : 1)
                .scaleEffect(dimmed ? 0.8 : 1)
            Image(systemName: symbol)
                .font(PopopxType.microTag)
                .symbolRenderingMode(.hierarchical)
                .fixedSize()
            if !text.isEmpty {
                Text(verbatim: text)
                    // The labelled tier now lives in the Messages status row beside the relay
                    // capsule, whose text is `microTag`: a 16pt phrase next to 12pt "Online"
                    // read as an oversized capsule on the 2026-12-04 device round.
                    .font(PopopxType.microTag)
                    .lineLimit(1)
            }
        }
        .foregroundStyle(tint)
    }

    /// The breathing is on only when it genuinely needs to be noticed: under Reduce Motion it goes completely still, not merely shorter.
    private func restart() {
        guard pulsing, !reduceMotion else {
            dimmed = false
            return
        }
        withAnimation(.easeInOut(duration: 1.1).repeatForever(autoreverses: true)) { dimmed = true }
    }
}

/// Network capsule + Bluetooth capsule. On narrow screens `ViewThatFits` falls back to the "dots only" version, **the Chinese wording is never truncated**.
struct PopopxDualStatusCapsule: View {
    let network: PopopxHeaderSignal
    let bluetooth: PopopxStatusPill
    let bluetoothSpoken: String

    init(network: PopopxHeaderSignal, radio: PopopxBluetoothState, radioNote: String? = nil) {
        self.network = network
        let words = PopopxDualStatusCapsule.words(for: radio)
        self.bluetoothSpoken = radioNote ?? words
        self.bluetooth = PopopxStatusPill(
            symbol: radio.isUsable ? "radiowaves.right" : "antenna.radiowaves.left.and.right.slash",
            text: words,
            tint: radio.isUsable ? PopopxPalette.meshInk : PopopxPalette.labelHint
        )
    }

    var body: some View {
        // Three tiers: both ends fully labelled → radio falls back to a dot → both ends fall back to dots. The downgrade comes from switching tiers, not from truncating the Chinese wording.
        // The footprints were recomputed on 2026-11-20 after the top bar merged into the first row: fully labelled tier 206, mixed tier 141, double-dot tier 76,
        // and out of 393pt only the 76 tier is left for this cluster (the full row breakdown is in the `PopopxTelemetryHeader` file header),
        // so iPhone portrait always stays on the double dots - the three tiers are not written in vain, wide screens and iPad step back up.
        // Callers must not apply `.fixedSize()` to it again: that turns the proposal into nil, the three tiers always sit on the widest one,
        // and the overflowing HStack is centre-aligned, so both ends get pushed out of the safe area at once (that is where T0 first went red).
        ViewThatFits(in: .horizontal) {
            HStack(spacing: PopopxMetrics.spaceS) { networkPill; bluetooth }
            HStack(spacing: PopopxMetrics.spaceS) { networkPill; bluetoothDot }
            HStack(spacing: PopopxMetrics.spaceS) { networkDot; bluetoothDot }
        }
    }

    private var networkPill: some View {
        PopopxStatusPill(symbol: network.symbol, text: network.label, tint: network.tint,
                         pulsing: network.isBreathing)
            .accessibilityLabel(PopopxTelemetryCopy.networkSpoken(network.label))
    }

    private var networkDot: some View {
        PopopxStatusPill(symbol: network.symbol, text: "", tint: network.tint,
                         pulsing: network.isBreathing)
            .accessibilityLabel(PopopxTelemetryCopy.networkSpoken(network.label))
    }

    private var bluetoothDot: some View {
        PopopxStatusPill(symbol: bluetooth.symbol, text: "", tint: bluetooth.tint)
            .accessibilityLabel(PopopxTelemetryCopy.bluetoothSpoken(bluetoothSpoken))
    }

    /// Plain wording for the radio tiers. `unknown` and `resetting` cannot support a conclusion yet, so they get no danger colour.
    /// While the permission alert is unanswered CoreBluetooth reports `.unsupported`; that window gets its own waiting words instead.
    static func words(for radio: PopopxBluetoothState, permissionNotDetermined: Bool = false) -> String {
        if radio.isAwaitingPermission(permissionNotDetermined: permissionNotDetermined) {
            return PopopxTelemetryCopy.radioAwaitingPermission
        }
        return switch radio {
        case .poweredOn: PopopxTelemetryCopy.radioOn
        case .poweredOff: PopopxTelemetryCopy.radioOff
        case .unauthorized: PopopxTelemetryCopy.radioUnauthorized
        case .unsupported: PopopxTelemetryCopy.radioUnsupported
        case .resetting: PopopxTelemetryCopy.radioResetting
        case .unknown: PopopxTelemetryCopy.radioUnknown
        }
    }
}

// MARK: - Right: one-time link

/// One-time connection link.
struct PopopxMintedInvite: Hashable {
    let uri: String
    /// The same invitation with the server address visible, or nil when `uri` never hid one (a short
    /// link). The card only offers the fold when this is set, so the plain path stays exactly as wide.
    var original: String?
}

/// Creates the one-time connection link.
enum PopopxInviteLink {
    /// Uses the app's real interface `apiAddContact(incognito:)` to create a one-time connection, then wraps it in this app's route prefix.
    ///
    /// Deliberately does not call `PopopxOfflineBridge.normalizedInviteLink`: it only validates and normalises, it does not generate links.
    /// - Returns: nil = the connection failed (`apiAddContact` swallows its own errors and returns nil instead of throwing). Callers must give visible feedback and must never fake a link.
    static func mintOneTime(incognito: Bool, forceNew: Bool = false, profileCard: Bool = false) async -> PopopxMintedInvite? {
        guard let (link, _) = await apiAddContact(incognito: incognito, forceNew: forceNew, reusePending: true, profileCard: profileCard) else { return nil }
        // A freshly minted invitation has no short link yet, so what comes back names the SMP server
        // that holds the queue. Sealing it here covers the card, the QR and the share sheet at once.
        let form = PopopxInviteShareForm.make(from: link, short: true)
        return PopopxMintedInvite(uri: form.display, original: form.sealed ? form.original : nil)
    }
}

/// The "+" menu. The every-state items are injected as closures and are **disabled** while unwired,
/// rather than an empty button that looks tappable; the archive row is absent instead (see `onArchivedContacts`).
/// The one-time connection link works on its own and carries no closure.
struct PopopxPlusMenu: View {
    var onAddFriend: (() -> Void)? = nil
    var onStartGroupChat: (() -> Void)? = nil
    var onCreateChannel: (() -> Void)? = nil
    var onScan: (() -> Void)? = nil
    var onMyQR: (() -> Void)? = nil
    /// Desktop pairing (`ConnectDesktopView`: multicast discovery + QR scan). Disabled while unwired, like the five above it.
    var onConnectDesktop: (() -> Void)? = nil
    /// Archived contacts. Unlike the six above this item is **absent** (not disabled) while the host passes nil:
    /// the host only passes a closure when `ChatModel.hasArchivedContacts` is true, so an empty archive adds no entry.
    var onArchivedContacts: (() -> Void)? = nil

    @State private var invite: PopopxMintedInvite?
    @State private var showsInvite = false
    @State private var showsFailure = false
    @State private var isMinting = false

    var body: some View {
        Menu {
            Button(PopopxTelemetryCopy.addFriends, systemImage: "person.badge.plus") { onAddFriend?() }
                .disabled(onAddFriend == nil)
            Button(PopopxTelemetryCopy.startGroup, systemImage: "person.3") { onStartGroupChat?() }
                .disabled(onStartGroupChat == nil)
            Button(PopopxTelemetryCopy.createChannel, systemImage: "antenna.radiowaves.left.and.right") { onCreateChannel?() }
                .disabled(onCreateChannel == nil)
            Button(PopopxTelemetryCopy.scan, systemImage: "qrcode.viewfinder") { onScan?() }
                .disabled(onScan == nil)
            Button(PopopxTelemetryCopy.myQRCode, systemImage: "qrcode") { onMyQR?() }
                .disabled(onMyQR == nil)
            Button(PopopxTelemetryCopy.useFromDesktop, systemImage: "desktopcomputer") { onConnectDesktop?() }
                .disabled(onConnectDesktop == nil)
            if let onArchivedContacts {
                Button(PopopxTelemetryCopy.archivedContacts, systemImage: "archivebox") { onArchivedContacts() }
            }
            Divider()
            Button {
                Task { await mint() }
            } label: {
                if isMinting {
                    Label(PopopxTelemetryCopy.minting, systemImage: "hourglass")
                } else {
                    Label(PopopxTelemetryCopy.mintLink, systemImage: "link")
                }
            }
            .disabled(isMinting)
        } label: {
            Image(systemName: "plus")
                .font(PopopxType.sectionHeader)
                .foregroundStyle(PopopxPalette.label)
                .frame(width: PopopxMetrics.minHitTarget, height: PopopxMetrics.minHitTarget)
                .contentShape(.circle)
        }
        .menuIndicator(.hidden)
        .accessibilityLabel(PopopxTelemetryCopy.moreActions)
        .sheet(isPresented: $showsInvite, onDismiss: { invite = nil }) {
            if let invite {
                PopopxQRCardSheet(uri: invite.uri, identityName: PopopxTelemetryCopy.oneTimeLink)
            }
        }
        .alert(PopopxTelemetryCopy.mintFailedTitle, isPresented: $showsFailure) {
            Button(PopopxTelemetryCopy.dismiss, role: .cancel) {}
        } message: {
            Text(PopopxTelemetryCopy.mintFailedBody)
        }
    }

    private func mint() async {
        guard !isMinting else { return }
        isMinting = true
        defer { isMinting = false }
        // The menu closes the moment this starts, so the button's own "Generating…" label is
        // already gone; the page-level banner is what actually reports the wait.
        ConnectProgressManager.shared.startConnectProgress(NSLocalizedString("Generating…", comment: "connect progress"))
        defer { ConnectProgressManager.shared.stopConnectProgress() }
        guard let minted = await PopopxInviteLink.mintOneTime(incognito: true) else {
            showsFailure = true
            return
        }
        invite = minted
        showsInvite = true
        PopopxHaptics.notice(.success)
    }
}

// MARK: - Brand mark (second entry point for panic wipe)

/// Three taps in a row forward the tap into the panic-wipe state machine; it performs no wipe itself.
///
/// A completed triple only adds one `.heavy` haptic as the confirmation of "armed"; the real wipe must wait for the user to press the
/// destructive button in the confirmation dialog at the root (that path belongs to `PopopxPanicWipeGate`). Nothing is forwarded while the fuse is off - the root has no confirmation dialog mounted then,
/// so arming would become an intermediate state with no way out.
struct PopopxPanicWipeTrigger: View {
    /// It is an entry point only while the fuse is on.
    var isArmed: Bool = PopopxMeshRuntime.shared.isFuseOn

    var body: some View {
        Button {
            guard isArmed else { return }
            if PopopxMeshRuntime.shared.panicWipe.tap() {
                PopopxHaptics.impact(.heavy)
            }
        } label: {
            Image(PopopxBrandAsset.mark)
                .resizable()
                .aspectRatio(contentMode: .fit)
                // 24 visual + 44 hit target. The previous version had 48 visual wrapping a 44 hit target: the outer layer gave 44 while the inner one still laid out at 48,
                // so the mark overflowed 2pt on each side into the row gap, and this row's gap is only 4.
                .frame(width: PopopxMetrics.spaceL, height: PopopxMetrics.spaceL)
                // Every other in-app rendering of the mark is a continuous squircle (`radiusChip`);
                // the square corners here were the only straight edges in an otherwise rounded
                // Messages header (2026-12-04 device round).
                .clipShape(.rect(cornerRadius: PopopxMetrics.radiusChip, style: .continuous))
                .frame(width: PopopxMetrics.minHitTarget, height: PopopxMetrics.minHitTarget)
                .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .accessibilityLabel("POPOPX")
        .accessibilityHint(PopopxTelemetryCopy.panicHint)
    }
}

// MARK: - Three-section header

/// The Messages top bar. Use it inside the host's `NavigationStack` (or in any toolbar position).
///
/// 2026-12-01: two segments only — brand mark + identity on the left, "+" on the right. The node
/// badge and the dual-mode status capsule this row used to carry moved into `PopopxHomeStatusRow`
/// below the filter bar: with six items the row's minimum sum at 393pt was 391, so every status
/// label was already forced down to a symbol or a dot, and the row only held together by the
/// identity name truncating first. What remains keeps that deliberate order of yielding:
/// 1. The identity name is the compressible item (`lineLimit(1)` + trailing truncation + no
///    letter-spacing tightening) and carries `layoutPriority(0)`; the mark and the "+" keep 2.
/// 2. Margins stay at `gutter`(16) to line up with the filter bar below, and the 48pt row height
///    keeps the two 44pt hit targets from being clamped.
struct PopopxTelemetryHeader: View {
    @Binding var currentUserId: Int64?
    var identities: [User] = []
    var onAddFriend: (() -> Void)? = nil
    var onStartGroupChat: (() -> Void)? = nil
    var onCreateChannel: (() -> Void)? = nil
    var onScan: (() -> Void)? = nil
    var onMyQR: (() -> Void)? = nil
    /// Desktop pairing screen; see `PopopxPlusMenu.onConnectDesktop`.
    var onConnectDesktop: (() -> Void)? = nil
    /// Passed only while the archive is non-empty (see `PopopxPlusMenu.onArchivedContacts`): the
    /// "+" gains an "Archived contacts" row exactly when there is something to restore.
    var onArchivedContacts: (() -> Void)? = nil
    /// Split-column hosts set this: the sidebar's top row is 330-360pt wide, under this row's
    /// portrait budget, so the identity capsule runs its compact (symbol-only) tier.
    var compactIdentity: Bool = false

    var body: some View {
        HStack(spacing: PopopxMetrics.space2XS) {
            // The purple brand mark = the second entry point into the panic wipe. The triple-tap detection and the confirmation dialog both live on the state machine side,
            // and while the fuse is off it is just a graphic (the condition behind `PopopxPanicWipeTrigger.isArmed`).
            PopopxPanicWipeTrigger()
                .layoutPriority(2)
                .accessibilityIdentifier("popopx.header.mark")
            // Priority 0 = an explicit "this is the item in the row that must yield": the identity name truncates itself (`lineLimit(1)` +
            // trailing ellipsis + no letter-spacing tightening), so it shrinks first.
            PopopxIdentitySwitcher(userId: $currentUserId, identities: identities, compact: compactIdentity)
                .frame(maxWidth: PopopxMetrics.headerIdentityMaxWidth, alignment: .leading)
                .layoutPriority(0)
                .accessibilityIdentifier("popopx.header.identity")
            Spacer(minLength: PopopxMetrics.space2XS)
            PopopxPlusMenu(onAddFriend: onAddFriend, onStartGroupChat: onStartGroupChat, onCreateChannel: onCreateChannel, onScan: onScan, onMyQR: onMyQR, onConnectDesktop: onConnectDesktop, onArchivedContacts: onArchivedContacts)
                .fixedSize()
                .layoutPriority(2)
                .accessibilityIdentifier("popopx.header.plus")
        }
        // 16 rather than 24: lines up with the filter bar's `gutter` below.
        .padding(.horizontal, PopopxMetrics.gutter)
        // The capsules want 48 themselves: clamping them at 44 left only 34 on screen, and the tap targets shrank with it.
        .frame(height: PopopxMetrics.space2XL)
        .background(PopopxMaterial.bar)
        .accessibilityElement(children: .contain)
    }
}

// MARK: - Messages home: the "Encrypted" status row

/// The row under the filter bar: three explicit status capsules — encrypted relay, Cabin Bluetooth
/// near-field, and the device's own network path — then the node badge.
///
/// 2026-12-04 real-device round: the old row stated the relay tier in words and left a bare "?"
/// dot for both other ends, and at 393pt the trailing icon was clipped. The semantics are now:
/// - relay: green dot + lock/shield + Online; amber + Connecting while no path reading exists yet;
///   red + Offline (or the "Offline Nearby · N nodes" phrase when only the mesh is reachable);
/// - Bluetooth: antenna icon, teal when the radio is on, light grey + "Off" when it is off or
///   not allowed (never a mute "?");
/// - local network: Wi-Fi / cellular / wired symbol in green while the path is satisfied, the
///   slashed Wi-Fi in grey only when the device really has no network.
/// Every capsule is its own button onto `PopopxConnectivityExplainerSheet`, and the three pills
/// are `fixedSize` with a fixed 4pt gap, so the trailing icon cannot be squeezed off-screen —
/// the relay capsule's text is the only part allowed to shrink or truncate.
///
/// The caps are explicit so no locale, direction or font size can deform the row:
/// - the capsule text is `lineLimit(1)` + `minimumScaleFactor(0.85)`: it shrinks 15% first, then
///   truncates — it never wraps and never pushes the right cluster;
/// - the icon cluster and the badge are rigid (`PopopxStatusPill` / `PopopxBadgeCapsule` both lock
///   their width), so the only elastic gap is `Spacer(minLength: spaceXS)` — the two ends cannot
///   overlap, in LTR or RTL;
/// - the badge keeps the host-owned sheet: the page still mounts exactly one `.popopxBadgeSheets`
///   (`ChatsListView`), and this row only writes into it — the device-round-9 rule below holds.
struct PopopxHomeStatusRow: View {
    @State private var model = PopopxTelemetryModel.shared
    @Binding var badgeSheet: PopopxBadgeSheet?
    var onStatusTap: () -> Void
    /// The host page's membership tick: expiry is date-driven, and only a state change
    /// redraws this row, so the host's 30 s stamp is what lets the capsule swap in place.
    var now: Date = Date()

    var body: some View {
        HStack(spacing: PopopxMetrics.space2XS) {
            relayCapsule

            Spacer(minLength: PopopxMetrics.spaceXS)

            bluetoothCapsule
                .layoutPriority(2)
            deviceNetworkCapsule
                .layoutPriority(2)

            // The badge slot doubles as the trial-expired slot: while the gate denies membership
            // (trial over, no subscription, no bought days) the solid danger capsule takes the
            // badge's place at the same height, and tapping it opens the paywall. Any entitlement
            // arm true restores the badge — the capsule is `!allowsMembership`, nothing else.
            if let expiredKind = PopopxTrialExpiredSurfaces.kind(now: now) {
                PopopxTrialExpiredCapsule(kind: expiredKind) {
                    PopopxMembershipGate.shared.paywallPresented = true
                }
                .fixedSize()
                .layoutPriority(2)
            } else {
                PopopxBadgeHeaderEntry(sheet: $badgeSheet)
                    .fixedSize()
                    .layoutPriority(2)
            }
        }
        .padding(.vertical, PopopxMetrics.space2XS)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("popopx.home.statusRow")
    }

    // MARK: Capsule 1 · encrypted relay

    private var relayCapsule: some View {
        Button(action: onStatusTap) {
            HStack(spacing: PopopxMetrics.space2XS) {
                Circle()
                    .fill(relay.tint)
                    .frame(width: PopopxMetrics.spaceXS, height: PopopxMetrics.spaceXS)
                    .opacity(relay.pulsing ? 0.7 : 1)
                    .fixedSize()
                Image(systemName: relay.symbol)
                    .font(.caption2.weight(.medium))
                    .fixedSize()
                Text(verbatim: relay.text)
                    .font(PopopxType.microTag)
                    .lineLimit(1)
                    .minimumScaleFactor(0.85)
            }
            .foregroundStyle(relay.tint)
            .padding(.horizontal, PopopxMetrics.spaceS)
            .frame(height: PopopxMetrics.spaceXL)
            .popopxGlass(.frost, in: Capsule(), wash: PopopxPalette.brand)
            .overlay {
                Capsule().strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
            }
            .contentShape(.capsule)
        }
        .buttonStyle(.plain)
        // Priority 1: above the elastic `Spacer` (0), below the rigid pills and badge (2). At the same
        // priority as the spacer the two split the leftover width as equals, so on the 2026-12-04
        // device round the capsule truncated to "Encrypted…" while a 28pt-wide spacer sat beside it.
        // Now the capsule takes its ideal width first - still compressing via the 0.85 scale, then
        // truncation, when the row is genuinely over budget - and the spacer absorbs what remains.
        .layoutPriority(1)
        .accessibilityLabel(PopopxTelemetryCopy.networkSpoken(relay.text))
        .accessibilityHint(PopopxTelemetryCopy.statusHint)
        .accessibilityIdentifier("popopx.home.encryptedCapsule")
    }

    /// Green = the relay network is usable, amber = no reading yet / still connecting, red = the
    /// online channel is down. The nearby tier keeps its node count, since it is the one offline
    /// state that still has a working channel. The online tier leads with what protects it: a bare
    /// "Online" did not say what was online (2026-12-04 device round).
    private var relay: (text: String, symbol: String, tint: Color, pulsing: Bool) {
        switch model.signal {
        case .online, .degraded:
            return (PopopxTelemetryCopy.encryptedRelay(PopopxTelemetryCopy.relayOnline), "lock.shield.fill", PopopxPalette.successInk, false)
        case .unknown:
            return (PopopxTelemetryCopy.relayConnecting, "lock.shield", PopopxPalette.warningInk, true)
        case let .meshOnly(note):
            return (note, "antenna.radiowaves.left.and.right", PopopxPalette.dangerInk, true)
        case .offline:
            return (PopopxTelemetryCopy.offline, "wifi.slash", PopopxPalette.dangerInk, false)
        }
    }

    // MARK: Capsule 2 · Cabin Bluetooth

    private var bluetoothCapsule: some View {
        Button(action: onStatusTap) {
            PopopxStatusPill(symbol: bluetooth.symbol, text: bluetooth.text, tint: bluetooth.tint)
                .fixedSize()
        }
        .buttonStyle(.plain)
        .accessibilityLabel(PopopxTelemetryCopy.bluetoothSpoken(bluetoothWords))
        .accessibilityHint(PopopxTelemetryCopy.statusHint)
        .accessibilityIdentifier("popopx.home.bluetoothCapsule")
    }

    /// On: bare antenna in the mesh teal (the active state reads from colour alone). Off or not
    /// allowed: the slashed antenna in light grey with the word "Off" — a state, not an unknown.
    /// With the Cabin fuse off there is no radio at all, so the capsule states "Off" instead of
    /// leaving an unlabelled slash that reads like a broken sensor.
    private var bluetooth: (symbol: String, text: String, tint: Color) {
        guard model.fuseOn else {
            return ("antenna.radiowaves.left.and.right.slash", PopopxTelemetryCopy.off, PopopxPalette.labelHint)
        }
        switch model.radioState {
        case .poweredOn:
            return ("antenna.radiowaves.left.and.right", "", PopopxPalette.meshInk)
        case .poweredOff, .unauthorized:
            return ("antenna.radiowaves.left.and.right.slash", PopopxTelemetryCopy.off, PopopxPalette.labelHint)
        case .unsupported, .resetting, .unknown:
            return ("antenna.radiowaves.left.and.right.slash", "", PopopxPalette.labelHint)
        }
    }

    private var bluetoothWords: String { model.bluetoothTierWords }

    // MARK: Capsule 3 · device network path

    private var deviceNetworkCapsule: some View {
        Button(action: onStatusTap) {
            PopopxStatusPill(symbol: deviceNetwork.symbol, text: "", tint: deviceNetwork.tint)
                .accessibilityLabel(PopopxTelemetryCopy.networkSpoken(PopopxTelemetryCopy.deviceNetworkWords(model.localPath)))
                .accessibilityHint(PopopxTelemetryCopy.statusHint)
                .fixedSize()
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier("popopx.home.deviceNetworkCapsule")
    }

    /// Wi-Fi / cellular / wired as long as the path is satisfied; the slashed Wi-Fi in grey only
    /// when the device is really offline (airplane mode). No reading yet = neutral, not "offline".
    private var deviceNetwork: (symbol: String, tint: Color) {
        guard let path = model.localPath else { return ("wifi", PopopxPalette.labelHint) }
        guard path.isConnected else { return ("wifi.slash", PopopxPalette.labelHint) }
        switch path.interface {
        case .wifi: return ("wifi", PopopxPalette.successInk)
        case .cellular: return ("cellularbars", PopopxPalette.successInk)
        case .wiredEthernet, .loopback, .other: return ("network", PopopxPalette.successInk)
        case .none: return ("wifi.slash", PopopxPalette.labelHint)
        }
    }
}

// MARK: - Copy

/// All of the top bar's wording. The source text is the English sentence, and the English sentence is the Key (same convention as `key(_:)` in `PopopxCabinView.swift`):
/// `en.lproj` is not written by convention, a missing entry falls back to the Key itself, which is exactly English; the 16 translation directories each carry their own translation.
///
/// The 2026-11-20 real-device round 2 ruling on leftover Chinese was to **translate only this top bar**, so this file and
/// the short phrases used by the top bar in `PopopxBadgeCapsuleView.swift` go through entries, while the Chinese copy in the rest of the BadgeCredits modules stays as it is.
///
/// Sentences carrying numbers get exactly one placeholder (`%@` or `%d`); where two really are needed they are written as `%1$d ... %2$d`.
/// 16 languages order things differently, so laying out arguments by order of appearance would read "3 days 2 hours" as "2 hours 3 days" in some language.
enum PopopxTelemetryCopy {
    private static func key(_ value: String) -> String {
        NSLocalizedString(value, comment: "POPOPX telemetry header")
    }

    private static func fmt(_ value: String, _ argument: CVarArg) -> String {
        String(format: key(value), argument)
    }

    static let unknown = key("Status unknown")
    /// Plain language, per the connectivity round: the capsule names what protects the connection,
    /// not the transport ("Online" moved to "Encrypted", "Offline · N nodes" to "Offline Nearby").
    static let online = key("Encrypted")
    static let offline = key("Offline")
    static func onlineDegraded(_ reason: String) -> String { fmt("Encrypted · %@", reason) }

    // The three capsules of the Messages status row (2026-12-04 round). "Online", "Connecting",
    // "Off" and "Wi-Fi" are reused catalogue entries where they exist, so the same words already
    // translated for presence / connection states are not translated a second time.
    static let relayOnline = key("Online")
    static let relayConnecting = key("Connecting")
    static let off = key("Off")
    static let on = key("On")
    static let wifi = key("Wi-Fi")
    /// What protects the relay channel first, then its state — the " " · " " join matches the
    /// existing "Encrypted · %@" sentence, so no second separator style is invented.
    static func encryptedRelay(_ state: String) -> String { fmt("Encrypted · %@", state) }
    static let lowDataMode = key("Low data mode")
    static let cellular = key("Cellular")
    static let personalHotspot = key("Personal hotspot")
    static let restricted = key("Restricted")
    static func nearby(_ nodes: Int) -> String { fmt("Nearby · %d nodes", nodes) }
    static let nearbyOnly = key("Nearby only")
    static func meshOnly(_ nodes: Int) -> String { fmt("Offline Nearby · %d nodes", nodes) }

    /// The words for the third capsule (and the explainer's third line): what the device's own
    /// path is, not what the relay tier is. `nil` = no NWPath reading yet.
    static func deviceNetworkWords(_ path: PopopxNetworkPath?) -> String {
        guard let path else { return relayConnecting }
        guard path.isConnected else { return offline }
        switch path.interface {
        case .wifi: return wifi
        case .cellular: return cellular
        default: return relayOnline
        }
    }

    // The explainer sheet behind the status capsule.
    static let statusHint = key("Shows what each connection mode means")
    static let explainerTitle = key("How you stay connected")
    static let explainerEncryptedTitle = key("Encrypted")
    static let explainerEncryptedBody = key("Messages travel through the POPOPX relay network end-to-end encrypted. Nobody in between can read them.")
    static let explainerNearbyTitle = key("Offline Nearby")
    static let explainerNearbyBody = key("With no internet, POPOPX reaches people near you directly over Bluetooth, still end-to-end encrypted. Messages wait until you are close enough, or until you are back online.")
    static let explainerOfflineTitle = key("Offline")
    static let explainerOfflineBody = key("No relay and nobody nearby right now. Messages send automatically as soon as either comes back.")
    static let explainerCabin = key("Open Cabin radar")
    static let explainerNote = key("Switching between these modes is automatic. There is nothing to turn on or off.")

    static let radioOn = key("Bluetooth")
    static let radioOff = key("Bluetooth off")
    static let radioUnauthorized = key("Bluetooth not allowed")
    static let radioUnsupported = key("Not supported here")
    static let radioAwaitingPermission = key("Awaiting Bluetooth permission")
    static let radioResetting = key("Bluetooth resetting")
    static let radioUnknown = key("Bluetooth unknown")

    static func networkSpoken(_ label: String) -> String { fmt("Network: %@", label) }
    /// The explainer card's first line gets the same "label: state" shape as the other two lines;
    /// the bare "Encrypted" read like an unlabelled sentence beside "Network: Wi-Fi" (device round
    /// 2026-12-04).
    static func relaySpoken(_ label: String) -> String { fmt("Relay: %@", label) }
    /// The second line: only the bare words ("Off", "Not supported here") take the "Bluetooth:"
    /// label — the sentence tiers already lead with the radio's name ("Bluetooth off", "Bluetooth
    /// not allowed"), and prefixing those would read "Bluetooth: Bluetooth off".
    static func bluetoothSpoken(_ label: String) -> String {
        label.hasPrefix(radioOn) ? label : fmt("Bluetooth: %@", label)
    }

    static let switchIdentity = key("Switch identity")
    static let noIdentity = key("No identity selected")
    static let panicHint = key("Tap three times to clear local nearby data")

    static let addFriends = key("Add friends")
    static let startGroup = key("Start a group chat or an encrypted channel")
    /// Reuses an existing entry: `"Create public channel"` is the same sentence as the `AddChannelView` row button and the old menu title
    /// (already translated as "Create public channel" in `zh-Hans`); this page only moves it from the old menu into the "+".
    static let createChannel = key("Create public channel")
    static let scan = key("Scan")
    static let myQRCode = key("My QR Code")
    /// Reuses an existing entry: `"Use from desktop"` is the same sentence as the user-picker row that
    /// opens the same `ConnectDesktopView` page.
    static let useFromDesktop = key("Use from desktop")
    /// Reuses an existing entry: `"Archived contacts"` already has a translation in every locale (the
    /// `DeletedChats` page title uses it), so the menu item stays reachable in the user's language.
    static let archivedContacts = key("Archived contacts")
    static let minting = key("Generating…")
    static let mintLink = key("Create a one-time connection link")
    static let oneTimeLink = key("One-time connection link")
    static let moreActions = key("More actions")
    static let mintFailedTitle = key("The link could not be created")
    static let mintFailedBody = key("Not connected: check the network or try again later.")
    /// Reuses an existing entry: `"OK"` already has a translation in all 17 directories, so no new sentence is invented
    /// (same rule as the reuse lines in `PopopxCabinView.swift` that call `NSLocalizedString("Cancel", ...)` directly).
    static let dismiss = NSLocalizedString("OK", comment: "Telemetry: dismissing the failed invite link")
}

// MARK: - Connectivity explainer

extension Notification.Name {
    /// Asks the tab shell to land on Cabin. Posted by the connectivity explainer's radar shortcut.
    static let popopxCabinRadarRequested = Notification.Name("popopx.cabinRadarRequested")
}

/// The sheet behind a tap on the status capsule: what "Encrypted" and "Offline Nearby" mean in
/// ordinary words, what the current state is right now, and one tap to the Cabin radar.
struct PopopxConnectivityExplainerSheet: View {
    @Environment(\.dismiss) private var dismiss
    @State private var model = PopopxTelemetryModel.shared
    @State private var openCabin = false

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: PopopxMetrics.spaceL) {
                    current
                    modes
                    PopopxButton(PopopxTelemetryCopy.explainerCabin, systemImage: "antenna.radiowaves.left.and.right") {
                        openCabin = true
                        dismiss()
                    }
                    .padding(.horizontal, PopopxMetrics.gutter)
                    Text(PopopxTelemetryCopy.explainerNote)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelHint)
                        .fixedSize(horizontal: false, vertical: true)
                        .padding(.horizontal, PopopxMetrics.gutter)
                }
                .padding(.top, PopopxMetrics.spaceXS)
                .padding(.bottom, PopopxMetrics.spaceXL)
            }
            .background(PopopxPalette.base)
            .navigationTitle(PopopxTelemetryCopy.explainerTitle)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button(PopopxTelemetryCopy.dismiss) { dismiss() }
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.brand)
                }
            }
        }
        .presentationDetents([.medium, .large])
        .presentationDragIndicator(.visible)
        .onDisappear {
            guard openCabin else { return }
            openCabin = false
            NotificationCenter.default.post(name: .popopxCabinRadarRequested, object: nil)
        }
        .accessibilityIdentifier("popopx.connectivity.explainer")
    }

    private var current: some View {
        HStack(spacing: PopopxMetrics.spaceS) {
            Image(systemName: model.signal.symbol)
                .font(PopopxType.body)
                .foregroundStyle(model.signal.tint)
                .frame(width: 38, height: 38)
                .background(model.signal.tint.opacity(0.12), in: .rect(cornerRadius: PopopxMetrics.radiusControl))
            VStack(alignment: .leading, spacing: 2) {
                Text(PopopxTelemetryCopy.relaySpoken(model.signal.label))
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                Text(bluetoothLine)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                // The third line the capsules promise: the device's own path (Wi-Fi / cellular /
                // offline). It never names a server or a domain.
                Text(PopopxTelemetryCopy.networkSpoken(PopopxTelemetryCopy.deviceNetworkWords(model.localPath)))
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
            }
            Spacer(minLength: 0)
        }
        .padding(PopopxMetrics.spaceS)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
        .overlay {
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard)
                .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
        }
        .padding(.horizontal, PopopxMetrics.gutter)
    }

    /// The card's second line. The powered-on tier's whole word is the radio's own name
    /// ("Bluetooth"), so it is the one tier the shared helper leaves bare; against the two other
    /// labelled lines it reads as a missing state, so it states one.
    private var bluetoothLine: String {
        let words = model.bluetoothTierWords
        if words == PopopxTelemetryCopy.radioOn {
            return PopopxTelemetryCopy.bluetoothSpoken(PopopxTelemetryCopy.on)
        }
        return PopopxTelemetryCopy.bluetoothSpoken(words)
    }

    private var modes: some View {
        PopopxSectionCard {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceM) {
                modeRow(
                    symbol: "lock.shield.fill",
                    tint: PopopxPalette.brand,
                    title: PopopxTelemetryCopy.explainerEncryptedTitle,
                    body: PopopxTelemetryCopy.explainerEncryptedBody
                )
                Rectangle().fill(PopopxPalette.separator).frame(height: PopopxMetrics.divider)
                modeRow(
                    symbol: "antenna.radiowaves.left.and.right",
                    tint: PopopxPalette.meshInk,
                    title: PopopxTelemetryCopy.explainerNearbyTitle,
                    body: PopopxTelemetryCopy.explainerNearbyBody
                )
                Rectangle().fill(PopopxPalette.separator).frame(height: PopopxMetrics.divider)
                modeRow(
                    symbol: "wifi.slash",
                    tint: PopopxPalette.labelSecondary,
                    title: PopopxTelemetryCopy.explainerOfflineTitle,
                    body: PopopxTelemetryCopy.explainerOfflineBody
                )
            }
        }
    }

    private func modeRow(symbol: String, tint: Color, title: String, body: String) -> some View {
        HStack(alignment: .top, spacing: PopopxMetrics.spaceS) {
            Image(systemName: symbol)
                .font(.subheadline.weight(.medium))
                .foregroundStyle(tint)
                .frame(width: 28, height: 28)
                .background(tint.opacity(0.12), in: .rect(cornerRadius: PopopxMetrics.radiusChip))
            VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                Text(title)
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                Text(body)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }
}

/// A one-line connection capsule for the chat room's top area. It shows the same tier the messages
/// page reports, in the same words, and hides itself while the tier is still unknown.
struct PopopxChatConnectivityStrip: View {
    @State private var model = PopopxTelemetryModel.shared
    @State private var showsExplainer = false

    var body: some View {
        if let look {
            Button {
                showsExplainer = true
            } label: {
                HStack(spacing: PopopxMetrics.space2XS) {
                    Circle()
                        .fill(look.tint)
                        .frame(width: 6, height: 6)
                        .opacity(look.breathing ? 0.7 : 1)
                    Image(systemName: look.symbol)
                        .font(.caption2.weight(.medium))
                    Text(look.text)
                        .font(PopopxType.microTag)
                        .lineLimit(1)
                }
                .foregroundStyle(look.tint)
                .padding(.horizontal, PopopxMetrics.spaceS)
                .frame(height: 24)
                .popopxGlass(.frost, in: Capsule(), wash: PopopxPalette.brand)
                .overlay {
                    Capsule().strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
                }
                .padding(.vertical, PopopxMetrics.space2XS)
                .frame(maxWidth: .infinity)
                .contentShape(.rect)
            }
            .buttonStyle(.plain)
            .accessibilityLabel(look.text)
            .accessibilityHint(PopopxTelemetryCopy.statusHint)
            .sheet(isPresented: $showsExplainer) {
                PopopxConnectivityExplainerSheet()
            }
            .animation(.easeInOut(duration: 0.25), value: model.signal)
            .accessibilityIdentifier("popopx.chat.connectivityStrip")
        }
    }

    private var look: (text: String, symbol: String, tint: Color, breathing: Bool)? {
        switch model.signal {
        case .online, .degraded:
            return (PopopxTelemetryCopy.online, "lock.shield.fill", PopopxPalette.brand, false)
        case let .meshOnly(note):
            return (note, "antenna.radiowaves.left.and.right", PopopxPalette.meshInk, true)
        case .offline:
            return (PopopxTelemetryCopy.offline, "wifi.slash", PopopxPalette.labelSecondary, false)
        case .unknown:
            return nil
        }
    }
}

// MARK: - Previews

// 2026-12-01: the four state previews (online / cellular / proximity / Bluetooth off) all
// exercised the status capsule, which now lives in `PopopxHomeStatusRow` and reads the shared
// telemetry singleton — a preview cannot pin that state. The two left here pin what this file
// still renders: the identity + "+" row, light and dark.
struct PopopxTelemetryHeaderLight_Previews: PreviewProvider {
    static var previews: some View {
        PopopxTelemetryHeader(currentUserId: .constant(1))
            .padding(.vertical, PopopxMetrics.spaceS)
            .background(PopopxPalette.base)
    }
}

struct PopopxTelemetryHeaderDark_Previews: PreviewProvider {
    static var previews: some View {
        PopopxTelemetryHeader(currentUserId: .constant(1))
            .padding(.vertical, PopopxMetrics.spaceS)
            .background(PopopxPalette.base)
            .preferredColorScheme(.dark)
    }
}
