//
//  ConnectDesktopView.swift
//  POPOPX (iOS)
//
//  Created by Evgeny on 13/10/2023.
//  Copyright © 2023 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//

import SwiftUI
import POPOPXChat
import CodeScanner

struct ConnectDesktopView: View {
    @EnvironmentObject var m: ChatModel
    @EnvironmentObject var theme: AppTheme
    @Environment(\.dismiss) var dismiss: DismissAction
    /// A desktop invitation handed over by another scanner: connected once on first appearance,
    /// exactly as if `processDesktopQRCode` had received it here.
    var initialAddress: String = ""
    /// Codes from this page's own scanner that belong to another flow (chat links, names,
    /// device-link offers, PECS codes). Hosts route them; nil keeps the pre-router behaviour of
    /// sending everything to the core, which answers `badInvitation` for non-invitations.
    var onScannedNonDesktopPayload: ((PopopxScannedPayload) -> Void)? = nil
    @AppStorage(DEFAULT_DEVICE_NAME_FOR_REMOTE_ACCESS) private var deviceName = remoteAccessDeviceName()
    @AppStorage(DEFAULT_CONFIRM_REMOTE_SESSIONS) private var confirmRemoteSessions = false
    @AppStorage(DEFAULT_CONNECT_REMOTE_VIA_MULTICAST) private var connectRemoteViaMulticast = true
    @AppStorage(DEFAULT_CONNECT_REMOTE_VIA_MULTICAST_AUTO) private var connectRemoteViaMulticastAuto = true
    @AppStorage(DEFAULT_DEVELOPER_TOOLS) private var developerTools = false
    @State private var sessionAddress: String = ""
    @State private var remoteCtrls: [RemoteCtrlInfo] = []
    @State private var alert: ConnectDesktopAlert?
    @State private var showConnectScreen = true
    @State private var showQRCodeScanner = true
    @State private var isProcessingScan = false
    @State private var scannerRestartToken = 0
    @State private var firstAppearance = true
    @State private var initialAddressConsumed = false
    @ObservedObject private var deviceSync = PopopxDeviceSyncManager.shared
    @ObservedObject private var hardwareInbox = PopopxHardwarePairInbox.shared

    private var useMulticast: Bool {
        connectRemoteViaMulticast && !remoteCtrls.isEmpty
    }

    private enum ConnectDesktopAlert: Identifiable {
        case unlinkDesktop(rc: RemoteCtrlInfo)
        case disconnectDesktop(action: UserDisconnectAction)
        case badInvitationError
        case badVersionError(version: String?)
        case desktopDisconnectedError
        case cannotConnectDesktop(endpoint: String)
        case healthSyncResult(message: String)
        case error(title: LocalizedStringKey, error: LocalizedStringKey?)

        var id: String {
            switch self {
            case let .unlinkDesktop(rc): "unlinkDesktop \(rc.remoteCtrlId)"
            case let .disconnectDesktop(action): "disconnectDecktop \(action)"
            case .badInvitationError: "badInvitationError"
            case let .badVersionError(v): "badVersionError \(v ?? "")"
            case .desktopDisconnectedError: "desktopDisconnectedError"
            case let .cannotConnectDesktop(endpoint): "cannotConnectDesktop \(endpoint)"
            case let .healthSyncResult(message): "healthSyncResult \(message)"
            case let .error(title, _): "error \(title)"
            }
        }
    }

    private enum UserDisconnectAction: String {
        case back
        case dismiss // TODO dismiss settings after confirmation
    }

    var body: some View {
        Group {
            let discovery = m.remoteCtrlSession?.discovery
            if discovery == true || (discovery == nil && !showConnectScreen) {
                searchingDesktopView()
            } else if let session = m.remoteCtrlSession {
                switch session.sessionState {
                case .starting: connectingDesktopView(session, nil)
                case .searching: searchingDesktopView()
                case let .found(rc, compatible): foundDesktopView(session, rc, compatible)
                case let .connecting(rc_): connectingDesktopView(session, rc_)
                case let .pendingConfirmation(rc_, sessCode):
                    if confirmRemoteSessions || rc_ == nil {
                        verifySessionView(session, rc_, sessCode)
                    } else {
                        connectingDesktopView(session, rc_).onAppear {
                            verifyDesktopSessionCode(sessCode)
                        }
                    }
                case let .connected(rc, _): activeSessionView(session, rc)
                }
            // The hack below prevents camera freezing when exiting linked devices view.
            // Using showQRCodeScanner inside connectDesktopView or passing it as parameter still results in freezing.
            } else if showQRCodeScanner || firstAppearance {
                connectDesktopView()
            } else {
                connectDesktopView(showScanner: false)
            }
        }
        .onAppear {
            setDeviceName(deviceName)
            updateRemoteCtrls()
            showConnectScreen = !useMulticast
            if !initialAddressConsumed, !initialAddress.isEmpty {
                // A scanned invitation skips discovery entirely: the address is the destination.
                initialAddressConsumed = true
                connectInitialDesktop(initialAddress)
            } else if m.remoteCtrlSession == nil, useMulticast {
                // An existing session is deliberately left alone: reopening the page shows it
                // (the `.connected` branch below) instead of tearing the connection down.
                findKnownDesktop()
            }
            // The hack below prevents camera freezing when exiting linked devices view.
            // `firstAppearance` prevents camera flicker when the view first opens.
            // moving `showQRCodeScanner = false` to `onDisappear` (to avoid `firstAppearance`) does not prevent freeze.
            showQRCodeScanner = false
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) {
                firstAppearance = false
                showQRCodeScanner = true
            }
        }
        .onChange(of: deviceName) { _, name in
            setDeviceName(name)
        }
        .onChange(of: m.activeRemoteCtrl) { _, active in
            UIApplication.shared.isIdleTimerDisabled = active
        }
        .onChange(of: alert?.id) { _, alertId in
            if alertId == nil {
                releaseScannerLock()
                scannerRestartToken += 1
            }
        }
        .onChange(of: m.remoteCtrlSession?.desktopEndpoint) { _, _ in
            releaseScannerLock()
        }
        .onDisappear {
            releaseScannerLock()
        }
        .alert(item: $alert) { a in
            switch a {
            case let .unlinkDesktop(rc):
                Alert(
                    title: Text("Unlink desktop?"),
                    primaryButton: .destructive(Text("Unlink")) {
                        unlinkDesktop(rc)
                    },
                    secondaryButton: .cancel()
                )
            case let .disconnectDesktop(action):
                Alert(
                    title: Text("Disconnect desktop?"),
                    primaryButton: .destructive(Text("Disconnect")) {
                        disconnectDesktop(action)
                    },
                    secondaryButton: .cancel()
                )
            case .badInvitationError:
                Alert(title: Text("Bad desktop address"))
            case let .badVersionError(v):
                Alert(
                    title: Text("Incompatible version"),
                    message: Text("Desktop app version \(v ?? "") is not compatible with this app.")
                )
            case .desktopDisconnectedError:
                Alert(title: Text("Connection terminated"))
            case let .cannotConnectDesktop(endpoint):
                Alert(
                    title: Text(Copy.cannotConnectTitle),
                    message: Text(String(format: Copy.cannotConnectFormat, endpoint))
                )
            case let .healthSyncResult(message):
                Alert(
                    title: Text("Apple Watch morning brief"),
                    message: Text(message)
                )
            case let .error(title, error):
                mkAlert(title: title, message: error)
            }
        }
        // A device-link offer scanned on a page whose host wired no hand-off closure opens its
        // authorize card right here — the first-step pairing code must never fall through to the
        // desktop invitation parser, which could only answer `badInvitation`.
        .sheet(item: Binding(
            get: { onScannedNonDesktopPayload == nil && deviceSync.pending?.attach == .scanner ? deviceSync.pending : nil },
            set: { deviceSync.pending = $0 }
        )) { pending in
            PopopxLinkDeviceCard(pending: pending)
                .onDisappear { releaseScannerLock() }
        }
        .sheet(item: Binding(
            get: { onScannedNonDesktopPayload == nil && hardwareInbox.pending?.attach == .scanner ? hardwareInbox.pending : nil },
            set: { hardwareInbox.pending = $0 }
        )) { pending in
            PopopxHardwarePairSheet(qr: pending.qr)
                .onDisappear { releaseScannerLock() }
        }
        // Closing this page never tears the remote-control session down: "use from desktop"
        // outlives the view (the footer's "keep the app open" is the contract), and the only
        // teardown is the page's own Disconnect button. Every host presents this view as the
        // root of a sheet, so `dismiss` closes the sheet; the swipe-down gesture is left
        // enabled for the same reason — previously it was blocked while a session was active,
        // which left Disconnect as the only way out.
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button {
                    dismiss()
                } label: {
                    Image(systemName: "xmark")
                }
                .accessibilityLabel(Text("Close"))
            }
        }
    }

    private func connectDesktopView(showScanner: Bool = true) -> some View {
        List {
            Section(header: Text("This device name").foregroundColor(theme.colors.secondary)) {
                devicesView()
            }
            if showScanner {
                scanDesctopAddressView()
            }
            if developerTools {
                desktopAddressView()
            }
        }
        .navigationTitle("Connect to desktop")
        .modifier(ThemedBackground(grouped: true))
    }

    private func connectingDesktopView(_ session: RemoteCtrlSession, _ rc: RemoteCtrlInfo?) -> some View {
        ZStack {
            List {
                Section(header: Text("Connecting to desktop").foregroundColor(theme.colors.secondary)) {
                    ctrlDeviceNameText(session, rc)
                    ctrlDeviceVersionText(session)
                }

                if let sessCode = session.sessionCode {
                    Section(header: Text("Session code").foregroundColor(theme.colors.secondary)) {
                        sessionCodeText(sessCode)
                    }
                }

                Section {
                    disconnectButton()
                }
            }
            .navigationTitle("Connecting to desktop")

            ProgressView().scaleEffect(2)
        }
        .modifier(ThemedBackground(grouped: true))
    }

    private func searchingDesktopView() -> some View {
        List {
            Section(header: Text("This device name").foregroundColor(theme.colors.secondary)) {
                devicesView()
            }
            Section(header: Text("Found desktop").foregroundColor(theme.colors.secondary)) {
                Text("Waiting for desktop...").italic()
                Button {
                    disconnectDesktop()
                } label: {
                    Label("Scan QR code", systemImage: "qrcode")
                }
            }
        }
        .navigationTitle("Connecting to desktop")
        .modifier(ThemedBackground(grouped: true))
    }

    @ViewBuilder private func foundDesktopView(_ session: RemoteCtrlSession, _ rc: RemoteCtrlInfo, _ compatible: Bool) -> some View {
        let v = List {
            Section(header: Text("This device name").foregroundColor(theme.colors.secondary)) {
                devicesView()
            }
            Section(header: Text("Found desktop").foregroundColor(theme.colors.secondary)) {
                ctrlDeviceNameText(session, rc)
                ctrlDeviceVersionText(session)
                if !compatible {
                    Text("Not compatible!").foregroundColor(.red)
                } else if !connectRemoteViaMulticastAuto {
                    Button {
                        confirmKnownDesktop(rc)
                    } label: {
                        Label("Connect", systemImage: "checkmark")
                    }
                }
            }
            if !compatible && !connectRemoteViaMulticastAuto {
                Section {
                    disconnectButton("Cancel")
                }
            }
        }
        .navigationTitle("Found desktop")
        .modifier(ThemedBackground(grouped: true))

        if compatible && connectRemoteViaMulticastAuto {
            v.onAppear { confirmKnownDesktop(rc) }
        } else {
            v
        }
    }

    private func verifySessionView(_ session: RemoteCtrlSession, _ rc: RemoteCtrlInfo?, _ sessCode: String) -> some View {
        List {
            Section(header: Text("Connected to desktop").foregroundColor(theme.colors.secondary)) {
                ctrlDeviceNameText(session, rc)
                ctrlDeviceVersionText(session)
            }

            Section(header: Text("Verify code with desktop").foregroundColor(theme.colors.secondary)) {
                sessionCodeText(sessCode)
                Button {
                    verifyDesktopSessionCode(sessCode)
                } label: {
                    Label("Confirm", systemImage: "checkmark")
                }
            }

            Section {
                disconnectButton()
            }
        }
        .navigationTitle("Verify connection")
        .modifier(ThemedBackground(grouped: true))
    }

    private func ctrlDeviceNameText(_ session: RemoteCtrlSession, _ rc: RemoteCtrlInfo?) -> Text {
        var t = Text(rc?.deviceViewName ?? session.ctrlAppInfo?.deviceName ?? "")
        if (rc == nil) {
            t = t + textSpace + Text("(new)").italic()
        }
        return t
    }

    private func ctrlDeviceVersionText(_ session: RemoteCtrlSession) -> Text {
        let v = session.ctrlAppInfo?.appVersionRange.maxVersion
        var t = Text("v\(v ?? "")")
        if v != session.appVersion {
            t = t + textSpace + Text("(this device v\(session.appVersion))").italic()
        }
        return t
    }

    private func activeSessionView(_ session: RemoteCtrlSession, _ rc: RemoteCtrlInfo) -> some View {
        List {
            Section(header: Text("Connected desktop").foregroundColor(theme.colors.secondary)) {
                Text(rc.deviceViewName)
                ctrlDeviceVersionText(session)
            }

            if let sessCode = session.sessionCode {
                Section(header: Text("Session code").foregroundColor(theme.colors.secondary)) {
                    sessionCodeText(sessCode)
                }
            }

            Section {
                disconnectButton()
            } footer: {
                // This is specific to iOS
                Text("Keep the app open to use it from desktop")
                    .foregroundColor(theme.colors.secondary)
            }
        }
        .navigationTitle("Connected to desktop")
        .modifier(ThemedBackground(grouped: true))
    }

    private func sessionCodeText(_ code: String) -> some View {
        Text(code.prefix(23))
    }

    private func devicesView() -> some View {
        Group {
            TextField("Enter this device name…", text: $deviceName)
            if !remoteCtrls.isEmpty {
                NavigationLink {
                    linkedDesktopsView()
                } label: {
                    Text("Linked desktops")
                }
            }
        }
    }

    private func scanDesctopAddressView() -> some View {
        Section(header: Text("Scan QR code from desktop").foregroundColor(theme.colors.secondary)) {
            ScannerInView(
                showQRCodeScanner: $showQRCodeScanner,
                isProcessingScan: $isProcessingScan,
                scannerRestartToken: $scannerRestartToken,
                externalAlertPresented: Binding(
                    get: { alert != nil },
                    set: { _ in }
                ),
                processQRCode: processDesktopQRCode,
                scanMode: .oncePerCode
            )
        }
    }

    private func desktopAddressView() -> some View {
        Section(header: Text("Desktop address").foregroundColor(theme.colors.secondary)) {
            if sessionAddress.isEmpty {
                Button {
                    sessionAddress = UIPasteboard.general.string ?? ""
                } label: {
                    Label("Paste desktop address", systemImage: "doc.plaintext")
                }
                .disabled(!UIPasteboard.general.hasStrings)
            } else {
                HStack {
                    Text(sessionAddress).lineLimit(1)
                    Spacer()
                    Image(systemName: "multiply.circle.fill")
                        .foregroundColor(theme.colors.secondary)
                        .onTapGesture { sessionAddress = "" }
                }
            }
            Button {
                connectDesktopAddress(sessionAddress)
            } label: {
                Label("Connect to desktop", systemImage: "rectangle.connected.to.line.below")
            }
            .disabled(sessionAddress.isEmpty)
        }
    }

    private func linkedDesktopsView() -> some View {
        List {
            Section(header: Text("Desktop devices").foregroundColor(theme.colors.secondary)) {
                ForEach(remoteCtrls, id: \.remoteCtrlId) { rc in
                    remoteCtrlView(rc)
                }
                .onDelete { indexSet in
                    if let i = indexSet.first, i < remoteCtrls.count {
                        alert = .unlinkDesktop(rc: remoteCtrls[i])
                    }
                }
            }

            Section(header: Text("Linked desktop options").foregroundColor(theme.colors.secondary)) {
                Toggle("Verify connections", isOn: $confirmRemoteSessions)
                Toggle("Discover via local network", isOn: $connectRemoteViaMulticast)
                if connectRemoteViaMulticast {
                    Toggle("Connect automatically", isOn: $connectRemoteViaMulticastAuto)
                }
            }
        }
        .navigationTitle("Linked desktops")
        .modifier(ThemedBackground(grouped: true))
    }

    private func remoteCtrlView(_ rc: RemoteCtrlInfo) -> some View {
        Text(rc.deviceViewName)
    }


    private func setDeviceName(_ name: String) {
        do {
            try setLocalDeviceName(deviceName)
        } catch let e {
            errorAlert(e)
        }
    }

    private func updateRemoteCtrls() {
        do {
            remoteCtrls = try listRemoteCtrls()
        } catch let e {
            errorAlert(e)
        }
    }

    private func processDesktopQRCode(_ resp: Result<ScanResult, ScanError>) {
        switch resp {
        case let .success(r): handleDesktopScannedText(r.string)
        case let .failure(e): errorAlert(e)
        }
    }

    /// Same classifier as the generic Scan page: a desktop invitation connects here, any other
    /// POPOPX code goes to the hosting scanner flow through `onScannedNonDesktopPayload`, and
    /// text the table does not know keeps the old path — the core answers `badInvitation`.
    private func handleDesktopScannedText(_ text: String) {
        let payload = PopopxScanRouter.classify(text)
        switch payload {
        case .desktopPairing:
            connectDesktopAddress(payload.text)
        case let .businessService(link):
            // The business flow is app-wide (its join sheet is mounted on the root view), so when
            // this page was not opened from another scanner it can run the link itself instead of
            // handing a service code to the desktop invitation parser, which would answer badly.
            if let onScannedNonDesktopPayload {
                releaseScannerLock()
                onScannedNonDesktopPayload(payload)
            } else if PopopxBusinessRouter.shared.handleScanned(text: link) {
                releaseScannerLock()
            } else {
                connectDesktopAddress(text)
            }
        case .deviceLinkOffer:
            // The first-step pairing code belongs to the device-sync flow: hand it to the hosting
            // scanner when there is one; otherwise the authorize card is presented by this page's
            // own sheet slot. A malformed offer keeps the old path so the core can answer.
            if let onScannedNonDesktopPayload {
                releaseScannerLock()
                onScannedNonDesktopPayload(payload)
            } else if PopopxDeviceSyncManager.shared.handleScanned(text: text) {
                releaseScannerLock()
            } else {
                connectDesktopAddress(text)
            }
        case .hardwareNodePairing:
            if let onScannedNonDesktopPayload {
                releaseScannerLock()
                onScannedNonDesktopPayload(payload)
            } else {
                _ = PopopxHardwarePairInbox.shared.handleScanned(text: text)
                releaseScannerLock()
            }
        case .pecsPairing, .chatLink, .opaqueChatLink, .contactName:
            if let onScannedNonDesktopPayload {
                releaseScannerLock()
                onScannedNonDesktopPayload(payload)
            } else {
                connectDesktopAddress(text)
            }
        case let .healthSync(link):
            // The one-shot health trigger never connects here: hand it to the hosting scanner
            // when there is one, otherwise run it under this page's own alert.
            if let onScannedNonDesktopPayload {
                releaseScannerLock()
                onScannedNonDesktopPayload(payload)
            } else if let url = URL(string: link) {
                let consumed = PopopxHealthSyncLinkRouter.shared.handleURLOpen(url) { message in
                    alert = .healthSyncResult(message: message)
                }
                if consumed {
                    releaseScannerLock()
                } else {
                    connectDesktopAddress(text)
                }
            } else {
                connectDesktopAddress(text)
            }
        case .unknown:
            connectDesktopAddress(text)
        }
    }

    private func findKnownDesktop() {
        Task {
            do {
                try await findKnownRemoteCtrl()
                await MainActor.run {
                    m.remoteCtrlSession = RemoteCtrlSession(
                        ctrlAppInfo: nil,
                        appVersion: "",
                        sessionState: .searching
                    )
                    showConnectScreen = true
                }
            } catch let e {
                await MainActor.run {
                    errorAlert(e)
                }
            }
        }
    }

    private func confirmKnownDesktop(_ rc: RemoteCtrlInfo) {
        connectDesktop_(endpoint: nil) {
            try await confirmRemoteCtrl(rc.remoteCtrlId)
        }
    }

    /// A scanned invitation names the destination outright, so discovery is skipped — but a
    /// session left over from a previous visit must be stopped (and awaited) first: the old
    /// fire-and-forget disconnect raced `connectRemoteCtrl` and surfaced as `.busy`.
    private func connectInitialDesktop(_ address: String) {
        Task {
            if m.remoteCtrlSession != nil {
                await MainActor.run { m.remoteCtrlSession?.userRequestedStop = true }
                try? await stopRemoteCtrl()
                await MainActor.run {
                    if case .connected = m.remoteCtrlSession?.sessionState {
                        switchToLocalSession()
                    } else {
                        m.remoteCtrlSession = nil
                    }
                }
            }
            await MainActor.run {
                connectDesktopAddress(address)
            }
        }
    }

    private func connectDesktopAddress(_ addr: String) {
        let endpoint = PopopxScanRouter.desktopPairingEndpoint(addr) ?? addr
        connectDesktop_(endpoint: endpoint) {
            try await connectRemoteCtrl(desktopAddress: addr)
        }
    }

    private func connectDesktop_(
        endpoint: String?,
        _ connect: @escaping () async throws -> (RemoteCtrlInfo?, CtrlAppInfo, String)
    ) {
        Task {
            do {
                let (rc_, ctrlAppInfo, v) = try await connect()
                await MainActor.run {
                    sessionAddress = ""
                    m.remoteCtrlSession = RemoteCtrlSession(
                        ctrlAppInfo: ctrlAppInfo,
                        appVersion: v,
                        sessionState: .connecting(remoteCtrl_: rc_),
                        desktopEndpoint: endpoint
                    )
                }
            } catch let e {
                await MainActor.run {
                    // A timeout or a dead socket is worth the actionable copy (same Wi-Fi, Local
                    // Network access) instead of the raw protocol error; the alert names the
                    // destination when the address is known.
                    if let endpoint, PopopxDesktopConnectFailure.isConnectivityFailure(e) {
                        alert = .cannotConnectDesktop(endpoint: endpoint)
                    } else {
                        switch e as? ChatError {
                        case .errorRemoteCtrl(.badInvitation): alert = .badInvitationError
                        case .error(.commandError): alert = .badInvitationError
                        case let .errorRemoteCtrl(.badVersion(v)): alert = .badVersionError(version: v)
                        case .errorAgent(.RCP(.version)): alert = .badVersionError(version: nil)
                        case .errorAgent(.RCP(.ctrlAuth)): alert = .desktopDisconnectedError
                        default: errorAlert(e)
                        }
                    }
                }
            }
        }
    }

    private func verifyDesktopSessionCode(_ sessCode: String) {
        Task {
            do {
                let rc = try await verifyRemoteCtrlSession(sessCode)
                await MainActor.run {
                    m.remoteCtrlSession = m.remoteCtrlSession?.updateState(.connected(remoteCtrl: rc, sessionCode: sessCode))
                }
                await MainActor.run {
                    updateRemoteCtrls()
                }
            } catch let error {
                await MainActor.run {
                    errorAlert(error)
                }
            }
        }
    }

    private func disconnectButton(_ label: LocalizedStringKey = "Disconnect") -> some View {
        Button {
            disconnectDesktop(.dismiss)
        } label: {
            Label(label, systemImage: "multiply")
        }
    }

    private func disconnectDesktop(_ action: UserDisconnectAction? = nil) {
        Task {
            // The flag goes on before the command: the core may emit `remoteCtrlStopped`
            // while this Task is still suspended, and that event must not be reported as
            // the desktop hanging up.
            await MainActor.run { m.remoteCtrlSession?.userRequestedStop = true }
            do {
                try await stopRemoteCtrl()
                await MainActor.run {
                    if case .connected = m.remoteCtrlSession?.sessionState {
                        switchToLocalSession()
                    } else {
                        m.remoteCtrlSession = nil
                    }
                    switch action {
                    case .back: dismiss()
                    case .dismiss: dismiss()
                    case .none: ()
                    }
                }
            } catch let e {
                await MainActor.run {
                    errorAlert(e)
                }
            }
        }
    }

    private func unlinkDesktop(_ rc: RemoteCtrlInfo) {
        Task {
            do {
                try await deleteRemoteCtrl(rc.remoteCtrlId)
                await MainActor.run {
                    remoteCtrls.removeAll(where: { $0.remoteCtrlId == rc.remoteCtrlId })
                }
            } catch let e {
                await MainActor.run {
                    errorAlert(e)
                }
            }
        }
    }

    private func errorAlert(_ error: Error) {
        showErrorAlert(error, NSLocalizedString("Error", comment: ""))
    }

    private func releaseScannerLock() {
        if isProcessingScan {
            isProcessingScan = false
        }
    }

    private enum Copy {
        static let cannotConnectTitle = NSLocalizedString(
            "Cannot connect to Mac",
            comment: "connect desktop: unreachable Mac alert title"
        )
        static let cannotConnectFormat = NSLocalizedString(
            "Could not reach the Mac at %@. Make sure this iPhone and the Mac are on the same Wi-Fi network and that Local Network access is allowed for POPOPX.",
            comment: "connect desktop: unreachable Mac alert message, %@ is the scanning target"
        )
    }
}

/// Which connect failures are worth the actionable "same Wi-Fi / Local Network" alert instead of
/// the raw protocol error. A timeout covers an unreachable or filtered host, `exception` covers
/// the socket failing outright, and `noLocalAddress` means this phone has no usable LAN interface.
enum PopopxDesktopConnectFailure {
    static func isConnectivityFailure(_ error: Error) -> Bool {
        guard let error = error as? ChatError else { return false }
        switch error {
        case .errorRemoteCtrl(.timeout),
             .errorAgent(.RCP(.exception)),
             .errorAgent(.RCP(.noLocalAddress)):
            return true
        default:
            return false
        }
    }
}

// The @AppStorage default is re-evaluated on every init of this view, so the generated name
// must be stored before it is returned, otherwise it changes each time the screen opens.
private func remoteAccessDeviceName() -> String {
    if UserDefaults.standard.object(forKey: DEFAULT_DEVICE_NAME_FOR_REMOTE_ACCESS) == nil {
        UserDefaults.standard.set(randomDeviceName(), forKey: DEFAULT_DEVICE_NAME_FOR_REMOTE_ACCESS)
    }
    return UserDefaults.standard.string(forKey: DEFAULT_DEVICE_NAME_FOR_REMOTE_ACCESS) ?? ""
}

private func randomDeviceName() -> String {
    let alphabet = Array("abcdefghjkmnpqrstuvwxyz23456789")
    return String((0 ..< 6).map { _ in alphabet[Int.random(in: 0 ..< alphabet.count)] })
}

struct ConnectDesktopView_Previews: PreviewProvider {
    static var previews: some View {
        ConnectDesktopView()
    }
}
