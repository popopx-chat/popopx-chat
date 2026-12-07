//
//  PopopxPECSBLEScanView.swift
//  POPOPX (iOS)
//
//  Two faces over `PopopxPECSBLECentral`:
//
//  - the scan page pushed from「我的设备」: discovers peripherals advertising
//    the PECS GATT service, connects on tap, reads the v1.2.1 offer and hands
//    it to the same authorize sheet the QR path uses — with the grant then
//    written back over the BLE channel;
//  - the control panel inside the device detail sheet: reconnect by the
//    remembered peripheral, live telemetry cards, query/toggle commands gated
//    by the `gpio.control` scope.
//
//  The scan starts on appear and stops on disappear; scanning never outlives
//  the page.
//

import SwiftUI

// MARK: - Copy

private enum ScanCopy {
    static let title = NSLocalizedString("Scan nearby hardware", comment: "PECS BLE: page title")
    static let entrySubtitle = NSLocalizedString("Find a PECS device advertising over Bluetooth, then authorize it on this phone.", comment: "PECS BLE: entry subtitle")
    static let nearby = NSLocalizedString("Nearby devices", comment: "PECS BLE: discovery list header")
    static let scanning = NSLocalizedString("Scanning for nearby hardware…", comment: "PECS BLE: scanning title")
    static let connecting = NSLocalizedString("Connecting…", comment: "PECS BLE: connecting title")
    static let readingOffer = NSLocalizedString("Reading the pairing offer…", comment: "PECS BLE: reading offer title")
    static let offerReceived = NSLocalizedString("Pairing offer received", comment: "PECS BLE: offer ready title")
    static let connected = NSLocalizedString("Connected", comment: "PECS BLE: connected title")
    static let readyToScan = NSLocalizedString("Ready to scan", comment: "PECS BLE: idle title")
    static let unavailable = NSLocalizedString("Bluetooth is unavailable", comment: "PECS BLE: unavailable title")
    static let failure = NSLocalizedString("Something went wrong", comment: "PECS BLE: failed title")
    static let startScanning = NSLocalizedString("Start scanning", comment: "PECS BLE: scan button")
    static let stopScanning = NSLocalizedString("Stop scanning", comment: "PECS BLE: stop button")
    static let tryAgain = NSLocalizedString("Try again", comment: "PECS BLE: retry button")
    static let emptyHint = NSLocalizedString("No nearby hardware yet. Make sure the device is powered on and advertising.", comment: "PECS BLE: empty hint")
    static let footnote = NSLocalizedString("The pairing offer is read straight from the device over Bluetooth. Nothing is uploaded.", comment: "PECS BLE: page footnote")
    static let scanBody = NSLocalizedString("Devices advertising the POPOPX hardware service appear here.", comment: "PECS BLE: idle body")

    static let channelTitle = NSLocalizedString("Bluetooth channel", comment: "PECS BLE: detail section")
    static let connectButton = NSLocalizedString("Connect over Bluetooth", comment: "PECS BLE: detail connect")
    static let disconnectButton = NSLocalizedString("Disconnect", comment: "PECS BLE: detail disconnect")
    static let channelBody = NSLocalizedString("Connect this phone to the device to read sensors and send commands directly.", comment: "PECS BLE: detail body")
    static let noRadio = NSLocalizedString("This device has no remembered Bluetooth radio. Scan it again to enable the direct channel.", comment: "PECS BLE: no radio")
    static let querySensors = NSLocalizedString("Query sensors", comment: "PECS BLE: query command")
    static let toggleActuator = NSLocalizedString("Toggle actuator", comment: "PECS BLE: toggle command")
    static let liveReadings = NSLocalizedString("Live readings", comment: "PECS BLE: telemetry section")
    static let lastAnswer = NSLocalizedString("Last answer", comment: "PECS BLE: receipt label")
    static let toggleScopeNote = NSLocalizedString("Sending commands needs the gpio.control permission.", comment: "PECS BLE: toggle scope note")
    static let credentialStatus = NSLocalizedString("Credential status", comment: "PECS BLE: credential status section")
    static let readCredentialStatus = NSLocalizedString("Read credential status", comment: "PECS BLE: credential status button")
    static let credentialStatusHint = NSLocalizedString("Read how the device applied the last credential it accepted.", comment: "PECS BLE: credential status hint")
}

// MARK: - Scan page

struct PopopxPECSBLEScanView: View {
    @StateObject private var central = PopopxPECSBLECentral()
    @State private var pendingOffer: OfferBox?
    @State private var toast = PopopxToastModel()

    private struct OfferBox: Identifiable {
        let request: PopopxPECSPairRequest
        var id: String { "\(request.deviceID)-\(request.nonce)" }
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceM) {
                phaseCard
                if !central.discoveries.isEmpty {
                    discoveryCard
                } else if central.phase == .scanning {
                    Text(ScanCopy.emptyHint)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                        .padding(.horizontal, PopopxMetrics.space2XS)
                }
                Text(ScanCopy.footnote)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, PopopxMetrics.space2XS)
            }
            .padding(.horizontal, PopopxMetrics.gutter)
            .padding(.vertical, PopopxMetrics.spaceM)
        }
        .navigationTitle(ScanCopy.title)
        .modifier(ThemedBackground(grouped: true))
        .popopxToast(toast)
        .onAppear {
            central.startScan()
        }
        .onDisappear {
            central.shutdown()
        }
        .onReceive(central.$offer.dropFirst()) { offer in
            if let offer {
                pendingOffer = OfferBox(request: offer)
            }
        }
        .sheet(item: $pendingOffer, onDismiss: {
            central.startScan()
        }) { box in
            PopopxDeviceAuthorizeSheet(request: box.request, ble: central)
        }
    }

    // MARK: Phase card

    private var phaseCard: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
                Image(systemName: phaseIcon)
                    .font(.system(size: 24, weight: .semibold))
                    .foregroundStyle(phaseTint)
                Text(phaseTitle)
                    .font(PopopxType.title)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if let detail = phaseDetail {
                Text(detail)
                    .font(PopopxType.secondary)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if central.phase == .scanning || isWorking {
                ProgressView()
                    .tint(PopopxPalette.brand)
            }
            phaseActions
        }
        .padding(PopopxMetrics.spaceL)
        .frame(maxWidth: .infinity, alignment: .leading)
        .popopxGlass(
            .lens,
            in: RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous),
            wash: PopopxPalette.brand
        )
    }

    @ViewBuilder private var phaseActions: some View {
        switch central.phase {
        case .scanning:
            PopopxButton(ScanCopy.stopScanning, systemImage: "stop.circle", role: .secondary) {
                central.stopScan()
            }
        case .connecting, .readingOffer, .offerReady, .sending, .ready:
            EmptyView()
        default:
            PopopxButton(ScanCopy.startScanning, systemImage: "antenna.radiowaves.left.and.right", role: .secondary) {
                central.startScan()
            }
        }
    }

    private var phaseIcon: String {
        switch central.phase {
        case .failed: return "exclamationmark.triangle.fill"
        case .offerReady, .ready: return "checkmark.circle.fill"
        case .unavailable: return "bolt.horizontal.circle"
        default: return "dot.radiowaves.left.and.right"
        }
    }

    private var phaseTint: Color {
        switch central.phase {
        case .failed: return PopopxPalette.dangerInk
        case .offerReady, .ready: return PopopxPalette.successInk
        default: return PopopxPalette.brand
        }
    }

    private var phaseTitle: String {
        switch central.phase {
        case .idle: return ScanCopy.readyToScan
        case .unavailable: return ScanCopy.unavailable
        case .scanning: return ScanCopy.scanning
        case .connecting: return ScanCopy.connecting
        case .readingOffer: return ScanCopy.readingOffer
        case .offerReady: return ScanCopy.offerReceived
        case .ready: return ScanCopy.connected
        case .sending(let label): return label
        case .failed: return ScanCopy.failure
        }
    }

    private var phaseDetail: String? {
        switch central.phase {
        case .idle: return ScanCopy.scanBody
        case .unavailable(let reason): return reason
        case .connecting(let name), .readingOffer(let name):
            return name.isEmpty ? nil : name
        case .failed(let message): return message
        default: return nil
        }
    }

    private var isWorking: Bool {
        switch central.phase {
        case .connecting, .readingOffer, .sending: return true
        default: return false
        }
    }

    // MARK: Discoveries

    private var discoveryCard: some View {
        PopopxSectionCard(ScanCopy.nearby) {
            ForEach(central.discoveries) { discovery in
                if discovery.id != central.discoveries.first?.id {
                    PopopxSettingsDivider()
                }
                Button {
                    PopopxHaptics.selection()
                    central.connect(to: discovery)
                } label: {
                    discoveryRow(discovery)
                }
                .buttonStyle(PopopxPressButtonStyle())
                .disabled(isWorking)
            }
        }
    }

    private func discoveryRow(_ discovery: PopopxPECSBLECentral.Discovery) -> some View {
        HStack(spacing: PopopxMetrics.spaceS) {
            Image(systemName: "cpu")
                .font(PopopxType.microTag)
                .foregroundStyle(PopopxPalette.brand)
                .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
                .background(PopopxPalette.brand.opacity(0.10), in: .rect(cornerRadius: PopopxMetrics.radiusControl))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                Text(discovery.name)
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                    .lineLimit(1)
                Text("\(discovery.rssi) dBm")
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
            }
            Spacer(minLength: PopopxMetrics.spaceXS)
            Image(systemName: "chevron.right")
                .font(PopopxType.microTag)
                .foregroundStyle(PopopxPalette.labelHint)
        }
        .padding(.vertical, PopopxMetrics.spaceXS)
        .contentShape(Rectangle())
    }
}

// MARK: - Control panel

/// Icon and tint shared by the two surfaces that show the device's
/// credential status (the authorize sheet and this panel).
func popopxPECSAuthStatusIcon(_ status: PopopxPECSAuthStatus) -> String {
    switch status.state {
    case .applied: return "checkmark.circle.fill"
    case .failed, nil: return "exclamationmark.triangle.fill"
    default: return "clock.badge.checkmark"
    }
}

func popopxPECSAuthStatusTint(_ status: PopopxPECSAuthStatus) -> Color {
    switch status.state {
    case .applied: return PopopxPalette.successInk
    case .failed, nil: return PopopxPalette.dangerInk
    default: return PopopxPalette.brand
    }
}

/// The direct-channel card inside the device detail sheet. Everything here
/// talks to the radio, not to the record: telemetry only appears after a
/// `query` answer, and the toggle only exists when the grant carried the
/// `gpio.control` scope.
struct PopopxPECSBLEControlPanel: View {
    let device: PopopxPECSDevice
    @ObservedObject var central: PopopxPECSBLECentral

    @State private var lastFeedback: String?

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceM) {
            PopopxSectionCard(ScanCopy.channelTitle) {
                channelContent
            }
            if central.authStatus != nil || channelUp {
                PopopxSectionCard(ScanCopy.credentialStatus) {
                    credentialStatusContent
                }
            }
            if !central.telemetry.isEmpty {
                telemetryCard
            }
        }
        .onChange(of: central.phase) { _, newPhase in
            // The v0.3 status survives a disconnect, so every fresh link
            // answers what happened to the last credential push.
            if case .ready = newPhase {
                Task { try? await central.readAuthStatus() }
            }
        }
    }

    private var channelUp: Bool {
        switch central.phase {
        case .ready, .offerReady, .sending: return true
        default: return false
        }
    }

    @ViewBuilder private var credentialStatusContent: some View {
        if let status = central.authStatus {
            VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
                    Image(systemName: popopxPECSAuthStatusIcon(status))
                        .font(PopopxType.microTag)
                        .foregroundStyle(popopxPECSAuthStatusTint(status))
                    Text(status.localizedHeadline)
                        .font(PopopxType.meta)
                        .foregroundStyle(PopopxPalette.label)
                        .fixedSize(horizontal: false, vertical: true)
                }
                if !status.text.isEmpty {
                    Text(status.text)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                        .padding(.leading, PopopxMetrics.spaceXL - PopopxMetrics.spaceM)
                }
            }
            .padding(.vertical, PopopxMetrics.space2XS)
            if channelUp {
                PopopxSettingsDivider()
                PopopxButton(ScanCopy.readCredentialStatus, systemImage: "arrow.clockwise", role: .ghost) {
                    Task { try? await central.readAuthStatus() }
                }
            }
        } else {
            Text(ScanCopy.credentialStatusHint)
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.vertical, PopopxMetrics.space2XS)
            PopopxButton(ScanCopy.readCredentialStatus, systemImage: "arrow.clockwise", role: .ghost) {
                Task { try? await central.readAuthStatus() }
            }
        }
    }

    @ViewBuilder private var channelContent: some View {
        switch central.phase {
        case .ready, .offerReady:
            connectedContent
        case .sending(let label):
            HStack(spacing: PopopxMetrics.spaceS) {
                ProgressView().tint(PopopxPalette.brand)
                Text(label)
                    .font(PopopxType.meta)
                    .foregroundStyle(PopopxPalette.labelSecondary)
            }
            .padding(.vertical, PopopxMetrics.spaceXS)
        case .connecting, .readingOffer:
            HStack(spacing: PopopxMetrics.spaceS) {
                ProgressView().tint(PopopxPalette.brand)
                Text(ScanCopy.connecting)
                    .font(PopopxType.meta)
                    .foregroundStyle(PopopxPalette.labelSecondary)
            }
            .padding(.vertical, PopopxMetrics.spaceXS)
        case .failed(let message):
            channelStatus(ok: false, text: message)
            if device.blePeripheralID != nil {
                connectButton
            }
        default:
            if device.blePeripheralID != nil {
                Text(ScanCopy.channelBody)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.vertical, PopopxMetrics.spaceXS)
                connectButton
            } else {
                Text(ScanCopy.noRadio)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.vertical, PopopxMetrics.spaceXS)
            }
        }
        if let lastFeedback {
            PopopxSettingsDivider()
            HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
                Text(ScanCopy.lastAnswer)
                    .font(PopopxType.meta)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                Spacer(minLength: PopopxMetrics.spaceXS)
                Text(lastFeedback)
                    .font(PopopxType.metric)
                    .foregroundStyle(PopopxPalette.label)
                    .multilineTextAlignment(.trailing)
            }
        }
    }

    private var connectedContent: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            channelStatus(ok: true, text: ScanCopy.connected)
            HStack(spacing: PopopxMetrics.spaceS) {
                PopopxButton(ScanCopy.querySensors, systemImage: "waveform.path.ecg", role: .secondary) {
                    await run(.query)
                }
                if device.scopes.contains(PopopxPECS.scopeGPIOControl) {
                    PopopxButton(ScanCopy.toggleActuator, systemImage: "switch.2", role: .secondary) {
                        await run(.toggle)
                    }
                }
            }
            if !device.scopes.contains(PopopxPECS.scopeGPIOControl) {
                Text(ScanCopy.toggleScopeNote)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            PopopxButton(ScanCopy.disconnectButton, systemImage: "bolt.slash", role: .ghost) {
                central.disconnect()
            }
        }
        .padding(.vertical, PopopxMetrics.space2XS)
    }

    private var connectButton: some View {
        PopopxButton(ScanCopy.connectButton, systemImage: "antenna.radiowaves.left.and.right", role: .secondary) {
            connect()
        }
    }

    private func channelStatus(ok: Bool, text: String) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
            Image(systemName: ok ? "checkmark.circle.fill" : "exclamationmark.triangle.fill")
                .font(PopopxType.microTag)
                .foregroundStyle(ok ? PopopxPalette.successInk : PopopxPalette.dangerInk)
            Text(text)
                .font(PopopxType.meta)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(.vertical, PopopxMetrics.space2XS)
    }

    private var telemetryCard: some View {
        PopopxSectionCard(ScanCopy.liveReadings) {
            ForEach(central.telemetry) { reading in
                if reading.id != central.telemetry.first?.id {
                    PopopxSettingsDivider()
                }
                HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
                    Text(reading.key)
                        .font(PopopxType.metricSmall)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                    Spacer(minLength: PopopxMetrics.spaceXS)
                    Text(reading.unit.map { "\(reading.value) \($0)" } ?? reading.value)
                        .font(PopopxType.metric)
                        .foregroundStyle(PopopxPalette.label)
                }
                .padding(.vertical, PopopxMetrics.spaceXS)
            }
        }
    }

    // MARK: Actions

    private func connect() {
        guard let raw = device.blePeripheralID, let identifier = UUID(uuidString: raw) else { return }
        central.connect(identifier: identifier, name: device.name, expectedDeviceID: device.deviceID)
    }

    private func run(_ command: PopopxPECSControlCommand) async {
        do {
            let receipt = try await central.sendControl(command)
            lastFeedback = receipt.detail ?? receipt.status
            PopopxHaptics.notice(.success)
        } catch {
            lastFeedback = error.localizedDescription
            PopopxHaptics.notice(.error)
        }
    }
}
