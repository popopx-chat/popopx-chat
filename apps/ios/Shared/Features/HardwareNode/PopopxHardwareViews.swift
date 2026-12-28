//
//  PopopxHardwareViews.swift
//  POPOPX (iOS)
//
//  Pairing sheet (PXQ1 + 6-digit code), hardware node info sheet and the one-tap
//  sealed PPV1 relay setup dialog. Relay hosts, queues and keys never render here:
//  configuration is derived on device and only the configured state is shown.
//

import SwiftUI
import POPOPXChat
import PopopxMeshKit

// MARK: - Pairing sheet

struct PopopxHardwarePairSheet: View {
    let qr: PopopxHardwarePairQR

    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var manager = PopopxHardwareNodeManager.shared
    @State private var code = ""
    @State private var errorText: String?

    var body: some View {
        PopopxSheetContainer(Copy.pairTitle, subtitle: Copy.pairSubtitle) {
            nodeCard
            codeCard
            if let errorText {
                errorCard(errorText)
            }
        } footer: {
            footer
        }
        .presentationDetents([.large])
        .interactiveDismissDisabled(manager.isPairing)
    }

    private var nodeCard: some View {
        PopopxSectionCard(Copy.nodeSectionTitle, footnote: Copy.nodeFootnote) {
            infoRow(Copy.nodeIDLabel, qr.nodeID, mono: true)
            if !qr.caps.labels.isEmpty {
                PopopxSettingsDivider()
                infoRow(Copy.capabilitiesLabel, qr.caps.labels.joined(separator: " · "))
            }
        }
    }

    private var codeCard: some View {
        PopopxSectionCard(Copy.codeSectionTitle, footnote: Copy.codeFootnote) {
            PopopxOtpCodeField(
                Copy.codeFieldLabel,
                code: $code,
                length: PopopxHardwarePairCode.digitCount,
                masked: true,
                contentType: nil
            )
            .onChange(of: code) { _, _ in
                errorText = nil
            }
        }
    }

    private func errorCard(_ message: String) -> some View {
        PopopxSectionCard {
            HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
                Image(systemName: "exclamationmark.triangle.fill")
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.dangerInk)
                Text(verbatim: message)
                    .font(PopopxType.meta)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    private var footer: some View {
        VStack(spacing: PopopxMetrics.spaceXS) {
            PopopxButton(
                Copy.confirmPairing,
                systemImage: "link",
                isLoading: manager.isPairing,
                loadingTitle: Copy.pairing
            ) {
                await pair()
            }
            .disabled(code.count != PopopxHardwarePairCode.digitCount || manager.isPairing)
            PopopxButton(Copy.close, role: .ghost) {
                dismiss()
            }
            .disabled(manager.isPairing)
        }
        .padding(.horizontal, PopopxMetrics.gutter)
        .padding(.top, PopopxMetrics.spaceS)
        .padding(.bottom, PopopxMetrics.spaceS)
    }

    private func pair() async {
        guard !manager.isPairing else { return }
        errorText = nil
        do {
            _ = try await manager.pair(qr: qr, code: code)
            PopopxHaptics.notice(.success)
            PopopxHardwarePairInbox.shared.clear()
            dismiss()
        } catch {
            let mapped = PopopxHardwareNodeError.map(error, fallback: .pairingRejected)
            errorText = mapped.localizedDescription
            PopopxHaptics.notice(.error)
        }
    }
}

// MARK: - Hardware node details

struct PopopxHardwareNodeInfoView: View {
    let contact: Contact

    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var manager = PopopxHardwareNodeManager.shared
    @State private var showsProvision = false
    @State private var confirmingUnpair = false

    private var friend: PopopxHardwareFriend? {
        manager.friend(forContactId: contact.contactId)
    }

    private var subtitle: String {
        if let friend {
            return manager.displayName(for: friend)
        }
        return contact.displayName
    }

    var body: some View {
        PopopxSheetContainer(Copy.detailsTitle, subtitle: subtitle) {
            if let friend {
                nodeCard(friend)
                relayCard
            } else {
                PopopxSectionCard {
                    Text(verbatim: NSLocalizedString("This hardware node is not paired.", comment: "Hardware node: error"))
                        .font(PopopxType.meta)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
        } footer: {
            footer
        }
        .presentationDetents([.large])
        .sheet(isPresented: $showsProvision) {
            PopopxHardwareProvisionSheet(contactId: contact.contactId)
        }
        .confirmationDialog(Copy.unpairConfirmTitle, isPresented: $confirmingUnpair, titleVisibility: .visible) {
            Button(Copy.unpairAction, role: .destructive) { unpair() }
            Button(Copy.cancel, role: .cancel) {}
        } message: {
            Text(verbatim: Copy.unpairConfirmMessage)
        }
    }

    private func nodeCard(_ friend: PopopxHardwareFriend) -> some View {
        PopopxSectionCard(Copy.nodeSectionTitle) {
            infoRow(Copy.nodeIDLabel, friend.nodeID, mono: true)
            PopopxSettingsDivider()
            infoRow(
                Copy.capabilitiesLabel,
                friend.caps.labels.isEmpty ? "—" : friend.caps.labels.joined(separator: " · ")
            )
            PopopxSettingsDivider()
            infoRow(
                Copy.pairedLabel,
                Date(timeIntervalSince1970: Double(friend.pairedAtMs) / 1_000)
                    .formatted(date: .abbreviated, time: .shortened)
            )
            PopopxSettingsDivider()
            infoRow(Copy.connectionLabel, connectionLabel(for: friend.nodeID))
        }
    }

    private var relayCard: some View {
        let record = manager.provisionRecord(forContactId: contact.contactId)
        return PopopxSectionCard(Copy.relaySectionTitle, footnote: Copy.relayFootnote) {
            infoRow("SMP", record?.hasSMP == true ? Copy.configured : Copy.notConfigured)
            PopopxSettingsDivider()
            infoRow("XFTP", record?.hasXFTP == true ? Copy.configured : Copy.notConfigured)
        }
    }

    @ViewBuilder private var footer: some View {
        if let friend {
            let configured = manager.provisionEntryState(forNodeID: friend.nodeID) == .configured
            VStack(spacing: PopopxMetrics.spaceXS) {
                PopopxButton(
                    configured ? Copy.provisionSuccess : Copy.provisionEntry,
                    systemImage: configured ? "checkmark.shield.fill" : "key.horizontal",
                    role: .secondary
                ) {
                    showsProvision = true
                }
                PopopxButton(Copy.unpairAction, systemImage: "person.badge.minus", role: .destructive) {
                    confirmingUnpair = true
                }
            }
            .padding(.horizontal, PopopxMetrics.gutter)
            .padding(.top, PopopxMetrics.spaceS)
            .padding(.bottom, PopopxMetrics.spaceS)
        }
    }

    private func connectionLabel(for nodeID: String) -> String {
        switch manager.connectionState {
        case let .connected(connectedID) where connectedID == nodeID:
            return Copy.connected
        case let .connecting(connectingID) where connectingID == nodeID:
            return Copy.connecting
        case .disconnected, .connected, .connecting:
            return Copy.notConnected
        }
    }

    private func unpair() {
        manager.unpair(contactId: contact.contactId)
        PopopxHaptics.notice(.success)
        dismiss()
    }
}

// MARK: - Cloud relay configuration (PPV1)

struct PopopxHardwareProvisionSheet: View {
    let contactId: Int64

    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var manager = PopopxHardwareNodeManager.shared
    @State private var succeeded = false
    @State private var errorText: String?

    private var displayName: String {
        if let friend = manager.friend(forContactId: contactId) {
            return manager.displayName(for: friend)
        }
        return String(contactId)
    }

    private var configured: Bool {
        succeeded || manager.isProvisioned(contactId: contactId)
    }

    var body: some View {
        PopopxSheetContainer(
            String(format: Copy.provisionTitleFormat, displayName),
            subtitle: nil
        ) {
            PopopxSectionCard {
                HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
                    if configured {
                        Image(systemName: "checkmark.shield.fill")
                            .font(PopopxType.microTag)
                            .foregroundStyle(PopopxPalette.successInk)
                    }
                    Text(verbatim: configured ? Copy.provisionSuccess : Copy.provisionDescription)
                        .font(PopopxType.meta)
                        .foregroundStyle(configured ? PopopxPalette.successInk : PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            if let errorText {
                errorCard(errorText)
            }
        } footer: {
            footer
        }
        .presentationDetents([.large])
        .interactiveDismissDisabled(manager.isProvisioning)
    }

    private func errorCard(_ message: String) -> some View {
        PopopxSectionCard {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
                    Image(systemName: "exclamationmark.triangle.fill")
                        .font(PopopxType.microTag)
                        .foregroundStyle(PopopxPalette.dangerInk)
                    Text(verbatim: Copy.provisionFailed)
                        .font(PopopxType.meta)
                        .foregroundStyle(PopopxPalette.dangerInk)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Text(verbatim: message)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    private var footer: some View {
        VStack(spacing: PopopxMetrics.spaceXS) {
            PopopxButton(
                Copy.provisionAction,
                systemImage: "lock.shield",
                isLoading: manager.isProvisioning,
                loadingTitle: Copy.provisionBusy
            ) {
                await provision()
            }
            .disabled(manager.isProvisioning)
            PopopxButton(Copy.back, role: .ghost) {
                dismiss()
            }
            .disabled(manager.isProvisioning)
        }
        .padding(.horizontal, PopopxMetrics.gutter)
        .padding(.top, PopopxMetrics.spaceS)
        .padding(.bottom, PopopxMetrics.spaceS)
    }

    private func provision() async {
        guard !manager.isProvisioning else { return }
        errorText = nil
        do {
            try await manager.provisionOneTap(contactId: contactId)
            succeeded = true
            PopopxHaptics.notice(.success)
        } catch {
            let mapped = PopopxHardwareNodeError.map(error, fallback: .provisionRejected)
            errorText = mapped.localizedDescription
            PopopxHaptics.notice(.error)
        }
    }
}

// MARK: - Shared row and copy

private func infoRow(_ label: String, _ value: String, mono: Bool = false) -> some View {
    HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
        Text(verbatim: label)
            .font(PopopxType.meta)
            .foregroundStyle(PopopxPalette.labelSecondary)
        Spacer(minLength: PopopxMetrics.spaceXS)
        Text(verbatim: value)
            .font(mono ? PopopxType.metric : PopopxType.meta)
            .foregroundStyle(PopopxPalette.label)
            .multilineTextAlignment(.trailing)
            .lineLimit(2)
    }
    .padding(.vertical, PopopxMetrics.spaceXS)
}

private enum Copy {
    static let pairTitle = NSLocalizedString("Hardware node pairing", comment: "Hardware node: pair sheet title")
    static let pairSubtitle = NSLocalizedString("Enter the 6-digit code shown on the node to finish pairing.", comment: "Hardware node: pair sheet subtitle")
    static let nodeSectionTitle = NSLocalizedString("Hardware node", comment: "Hardware node: section title")
    static let nodeFootnote = NSLocalizedString("The node details come from the verified QR code.", comment: "Hardware node: pair sheet node footnote")
    static let nodeIDLabel = NSLocalizedString("Node ID", comment: "Hardware node: field label")
    static let capabilitiesLabel = NSLocalizedString("Capabilities", comment: "Hardware node: field label")
    static let codeSectionTitle = NSLocalizedString("Pairing code", comment: "Hardware node: section title")
    static let codeFieldLabel = NSLocalizedString("Pairing code", comment: "Hardware node: field label")
    static let codeFootnote = NSLocalizedString("The code is shown on the node's screen or serial console. It is never shared.", comment: "Hardware node: pair sheet code footnote")
    static let confirmPairing = NSLocalizedString("Confirm pairing", comment: "Hardware node: button")
    static let pairing = NSLocalizedString("Pairing…", comment: "Hardware node: button loading title")
    static let close = NSLocalizedString("Close", comment: "Hardware node: button")

    static let detailsTitle = NSLocalizedString("Hardware node details", comment: "Hardware node: details sheet title")
    static let pairedLabel = NSLocalizedString("Paired", comment: "Hardware node: field label")
    static let connectionLabel = NSLocalizedString("Connection", comment: "Hardware node: field label")
    static let connected = NSLocalizedString("Connected", comment: "Hardware node: connection state")
    static let connecting = NSLocalizedString("Connecting…", comment: "Hardware node: connection state")
    static let notConnected = NSLocalizedString("Not connected", comment: "Hardware node: connection state")
    static let relaySectionTitle = NSLocalizedString("Cloud relay (SMP / XFTP)", comment: "Hardware node: section title")
    static let relayFootnote = NSLocalizedString("Relay settings are sealed to the node and never shown again.", comment: "Hardware node: relay footnote")
    static let configured = NSLocalizedString("Configured", comment: "Hardware node: relay state")
    static let notConfigured = NSLocalizedString("Not configured", comment: "Hardware node: relay state")
    static let provisionEntry = NSLocalizedString("One-tap ESP32 cloud relay setup", comment: "Hardware node: one-tap setup entry")
    static let provisionSuccess = NSLocalizedString("✓ Encrypted setup complete · Tap to resync", comment: "Hardware node: one-tap setup success")
    static let provisionTitleFormat = NSLocalizedString("Configure cloud relay for %@", comment: "Hardware node: one-tap setup title")
    static let provisionDescription = NSLocalizedString("When you tap the button, this device generates encrypted relay settings for this node from the active POPOPX relay configuration and writes them directly to the ESP32 secure vault over Bluetooth. No server address or key is ever shown.", comment: "Hardware node: one-tap setup description")
    static let provisionAction = NSLocalizedString("Configure ESP32 cloud relay", comment: "Hardware node: one-tap setup action")
    static let provisionBusy = NSLocalizedString("Encrypting configuration…", comment: "Hardware node: one-tap setup loading title")
    static let provisionFailed = NSLocalizedString("Configuration failed. Please try again.", comment: "Hardware node: one-tap setup failure")
    static let back = NSLocalizedString("Back", comment: "Hardware node: button")
    static let unpairAction = NSLocalizedString("Unpair hardware node", comment: "Hardware node: button")
    static let unpairConfirmTitle = NSLocalizedString("Unpair this hardware node?", comment: "Hardware node: confirmation title")
    static let unpairConfirmMessage = NSLocalizedString("This removes the hardware friend and its chat from this phone. The node's own pairing data is unchanged.", comment: "Hardware node: confirmation message")
    static let cancel = NSLocalizedString("Cancel", comment: "Hardware node: button")
}
