//
//  PopopxPECSViews.swift
//  POPOPX (iOS)
//
//  The PECS faces of the wallet:
//
//  -「我的设备」— the management page under Me (and the Discover quick entry):
//    one Glisse glass card per authorized hardware identity with its name,
//    chip, Device ID, status, validity and scope tags;
//  - the authorize sheet a `popopx://device-pair` code raises from the scanner,
//    the photo picker or a deep link: fine-grained scope checkboxes and the
//    four validity periods, then the signed grant with its QR, copy and LAN
//    hand-off;
//  - the device detail sheet: the grant QR again, the signed JSON, LAN push
//    and the one-tap revoke that writes a locally signed `POPOPX_CRL`.
//
//  Copy is the English original sentence as the Key, new entries are written
//  into the translation directories; colours, type, spacing and materials are
//  all PopopxTheme tokens (PopopxGlassTokens via `.popopxGlass`), controls are
//  the existing atoms (`PopopxButton`, `PopopxCheckbox`, `PopopxRadioRow`,
//  `PopopxSheetContainer`, `PopopxSectionCard`).
//

import CryptoKit
import SwiftUI
import UIKit

// MARK: - Inbox

/// Where a pairing code lands regardless of how it arrived. The scanner and the
/// photo picker call `handleScanned`; the deep-link funnel calls `handleURLOpen`.
/// The host that owns the presentation (`ConnectView` for `.scanner`,
/// `POPOPXApp` for `.url`) mirrors the DeviceSync card's split.
@MainActor
final class PopopxPECSPairInbox: ObservableObject {
    static let shared = PopopxPECSPairInbox()

    enum AttachPoint {
        case scanner
        case url
    }

    struct Pending: Identifiable {
        let request: PopopxPECSPairRequest
        let attach: AttachPoint

        var id: String {
            let surface = attach == .scanner ? "scanner" : "url"
            return "\(surface)-\(request.deviceID)-\(request.nonce)"
        }
    }

    @Published var pending: Pending?

    private init() {}

    func handleScanned(text: String) -> Bool {
        guard let request = Self.strictRequest(from: text)
            ?? PopopxPECSPairRequest(legacyText: text)
        else { return false }
        pending = Pending(request: request, attach: .scanner)
        return true
    }

    func handleURLOpen(_ url: URL) -> Bool {
        guard url.scheme?.lowercased() == PopopxPECS.pairingScheme,
              let host = url.host?.lowercased(),
              PopopxPECS.pairingHosts.contains(host),
              let request = Self.strictRequest(from: url.absoluteString)
                ?? PopopxPECSPairRequest(legacyText: url.absoluteString)
        else { return false }
        pending = Pending(request: request, attach: .url)
        return true
    }

    /// The v0.3 binary offer is tried first and byte-strict; only if the text
    /// is not one does the legacy query-code parser get a look.
    private static func strictRequest(from text: String) -> PopopxPECSPairRequest? {
        guard let offer = try? PopopxPECSOffer.parse(
            uri: text,
            nowSeconds: Int64(Date().timeIntervalSince1970)
        ) else { return nil }
        return PopopxPECSPairRequest(offer: offer)
    }
}

// MARK: - Copy

private enum Copy {
    static let myDevices = NSLocalizedString("My devices", comment: "PECS: page title")
    static let discoverSubtitle = NSLocalizedString("Pair a hardware identity and sign its grant on this phone.", comment: "PECS: Discover entry subtitle")
    static let emptyTitle = NSLocalizedString("No devices yet", comment: "PECS: empty state title")
    static let emptyBody = NSLocalizedString("Scan a device's pairing code from + → Connect, or from the camera, and authorize it here.", comment: "PECS: empty state body")
    static let footerNote = NSLocalizedString("Every grant and revocation is signed on this phone with your local Ed25519 key. Nothing is uploaded.", comment: "PECS: page footer")
    static let authorized = NSLocalizedString("Authorized", comment: "PECS: device status")
    static let revoked = NSLocalizedString("Revoked", comment: "PECS: device status")
    static let validUntilFormat = NSLocalizedString("Valid until %@", comment: "PECS: validity line")
    static let neverExpires = NSLocalizedString("Never expires", comment: "PECS: validity line")
    static let expired = NSLocalizedString("Expired", comment: "PECS: validity line")
    static let unnamedDevice = NSLocalizedString("Unnamed device", comment: "PECS: fallback device name")
    static let unknownChip = NSLocalizedString("Unknown chip", comment: "PECS: fallback chip")

    static let authorizeTitle = NSLocalizedString("Authorize device", comment: "PECS: authorize sheet title")
    static let pairingCode = NSLocalizedString("Pairing code", comment: "PECS: authorize sheet section")
    static let transports = NSLocalizedString("Transports", comment: "PECS: authorize sheet label")
    static let pairingNote = NSLocalizedString("This code contains only public keys and a nonce. The grant is signed by this phone and works offline.", comment: "PECS: authorize sheet note")
    static let permissions = NSLocalizedString("Permissions", comment: "PECS: authorize sheet section")
    static let validity = NSLocalizedString("Validity", comment: "PECS: authorize sheet section")
    static let authorize = NSLocalizedString("Authorize", comment: "PECS: authorize button")
    static let grantIssued = NSLocalizedString("Grant issued", comment: "PECS: issued stage title")
    static let grantIssuedBody = NSLocalizedString("The device is now authorized. Scan this code on it, or send the grant over your local network.", comment: "PECS: issued stage body")

    static let scopeSensorReadNote = NSLocalizedString("Read the sensor values this device reports.", comment: "PECS: scope note")
    static let scopeGPIOControlNote = NSLocalizedString("Drive GPIO pins and actuators.", comment: "PECS: scope note")
    static let scopeD2DRelayNote = NSLocalizedString("Forward device-to-device frames.", comment: "PECS: scope note")
    static let scopeOTAVerifyNote = NSLocalizedString("Verify signed firmware updates.", comment: "PECS: scope note")

    static let sevenDays = NSLocalizedString("7 days", comment: "PECS: validity option")
    static let thirtyDays = NSLocalizedString("30 days", comment: "PECS: validity option")
    static let oneYear = NSLocalizedString("1 year", comment: "PECS: validity option")
    static let permanent = NSLocalizedString("Permanent", comment: "PECS: validity option")

    static let detailTitle = NSLocalizedString("Device details", comment: "PECS: detail sheet title")
    static let deviceID = NSLocalizedString("Device ID", comment: "PECS: detail label")
    static let chip = NSLocalizedString("Chip", comment: "PECS: detail label")
    static let status = NSLocalizedString("Status", comment: "PECS: detail label")
    static let issued = NSLocalizedString("Issued", comment: "PECS: detail label")
    static let revokedAt = NSLocalizedString("Revoked at", comment: "PECS: detail label")
    static let expires = NSLocalizedString("Expires", comment: "PECS: detail label")
    static let crlEpoch = NSLocalizedString("CRL epoch", comment: "PECS: detail label")
    static let keySHA256 = NSLocalizedString("Key SHA-256", comment: "PECS: detail label")
    static let scopesSection = NSLocalizedString("Authorized scopes", comment: "PECS: detail section")
    static let authorizationQR = NSLocalizedString("Authorization QR", comment: "PECS: detail section")
    static let authorizationQRBody = NSLocalizedString("Point the device's camera at this code to load the signed grant.", comment: "PECS: detail QR caption")
    static let copyJSON = NSLocalizedString("Copy JSON", comment: "PECS: action")
    static let sendOverLAN = NSLocalizedString("Send over LAN", comment: "PECS: action")
    static let revokeDevice = NSLocalizedString("Revoke device", comment: "PECS: action")
    static let revokeTitle = NSLocalizedString("Revoke this device?", comment: "PECS: revoke confirmation title")
    static let revokeMessage = NSLocalizedString("A signed revocation record (POPOPX_CRL) is created locally. The device refuses the revoked identity at its next check.", comment: "PECS: revoke confirmation message")
    static let revoke = NSLocalizedString("Revoke", comment: "PECS: revoke confirmation action")
    static let noLAN = NSLocalizedString("The pairing code carried no LAN address — deliver over QR instead.", comment: "PECS: LAN unavailable")
    static let sentFormat = NSLocalizedString("Sent to %@", comment: "PECS: LAN sent toast")
    static let sendFailed = NSLocalizedString("Could not send. Check that the device is on the same network.", comment: "PECS: LAN failure toast")
    static let revokedNote = NSLocalizedString("This device is revoked. A signed CRL entry is stored on this phone.", comment: "PECS: revoked note")
    static let revocationRecord = NSLocalizedString("Revocation record", comment: "PECS: revoked section")
    static let deviceNotFound = NSLocalizedString("The device record could not be found.", comment: "PECS: missing device")
    static let done = NSLocalizedString("Done", comment: "PECS: done button")

    static let scanTitle = NSLocalizedString("Scan nearby hardware", comment: "PECS BLE: entry title")
    static let scanEntrySubtitle = NSLocalizedString("Find a PECS device advertising over Bluetooth, then authorize it on this phone.", comment: "PECS BLE: entry subtitle")
    static let pairingID = NSLocalizedString("Pairing ID", comment: "PECS: challenge binding label")
    static let bluetooth = NSLocalizedString("Bluetooth", comment: "PECS: BLE section label")
    static let bleSending = NSLocalizedString("Sending the grant over Bluetooth…", comment: "PECS: BLE grant in flight")
    static let bleDelivered = NSLocalizedString("Delivered over Bluetooth", comment: "PECS: BLE grant acked")
    static let bleNotDelivered = NSLocalizedString("Not delivered over Bluetooth", comment: "PECS: BLE grant failed")
    static let bleFallback = NSLocalizedString("You can still deliver the grant with the QR code or over the local network.", comment: "PECS: BLE fallback note")
    static let revocationDelivered = NSLocalizedString("Revocation delivered over Bluetooth.", comment: "PECS: BLE CRL acked")
    static let revocationNotDelivered = NSLocalizedString("Revocation not delivered over Bluetooth — deliver the CRL over QR or LAN.", comment: "PECS: BLE CRL failed")
}

// MARK: - Shared bits

/// Wrapping tag row. Tags are variable width, so an `HStack` truncates and a
/// grid wastes a column; this lays them out like words on a line.
private struct PopopxPECSTagFlow: Layout {
    var spacing: CGFloat = 6
    var lineSpacing: CGFloat = 6

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let maxWidth = proposal.width ?? .infinity
        var x: CGFloat = 0
        var y: CGFloat = 0
        var lineHeight: CGFloat = 0
        for subview in subviews {
            let size = subview.sizeThatFits(.unspecified)
            if x > 0, x + size.width > maxWidth {
                x = 0
                y += lineHeight + lineSpacing
                lineHeight = 0
            }
            x += size.width + spacing
            lineHeight = max(lineHeight, size.height)
        }
        return CGSize(width: maxWidth.isFinite ? maxWidth : max(0, x - spacing), height: y + lineHeight)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var x = bounds.minX
        var y = bounds.minY
        var lineHeight: CGFloat = 0
        for subview in subviews {
            let size = subview.sizeThatFits(.unspecified)
            if x > bounds.minX, x + size.width > bounds.maxX {
                x = bounds.minX
                y += lineHeight + lineSpacing
                lineHeight = 0
            }
            subview.place(at: CGPoint(x: x, y: y), proposal: ProposedViewSize(size))
            x += size.width + spacing
            lineHeight = max(lineHeight, size.height)
        }
    }
}

private struct PopopxPECSScopeTag: View {
    let text: String

    var body: some View {
        Text(text)
            .font(PopopxType.metricSmall)
            .foregroundStyle(PopopxPalette.brand)
            .padding(.horizontal, PopopxMetrics.spaceXS)
            .padding(.vertical, PopopxMetrics.space2XS)
            .background(PopopxPalette.brand.opacity(0.10), in: .capsule)
    }
}

private struct PopopxPECSStatusPill: View {
    let status: PopopxPECSDevice.Status

    var body: some View {
        let authorized = status == .authorized
        Text(authorized ? Copy.authorized : Copy.revoked)
            .font(PopopxType.microTag)
            .fontWeight(.semibold)
            .foregroundStyle(authorized ? PopopxPalette.successInk : PopopxPalette.dangerInk)
            .padding(.horizontal, PopopxMetrics.spaceXS)
            .padding(.vertical, PopopxMetrics.space2XS)
            .background(
                (authorized ? PopopxPalette.success : PopopxPalette.danger).opacity(0.14),
                in: .capsule
            )
    }
}

private func popopxPECSValidityText(_ device: PopopxPECSDevice, now: Date = Date()) -> String {
    if device.status == .revoked { return Copy.revoked }
    guard let expires = device.expiresAt else { return Copy.neverExpires }
    if expires < now { return Copy.expired }
    return String(
        format: Copy.validUntilFormat,
        expires.formatted(date: .abbreviated, time: .omitted)
    )
}

private func popopxPECSScopeNote(_ token: String) -> String {
    switch token {
    case PopopxPECS.scopeSensorRead: return Copy.scopeSensorReadNote
    case PopopxPECS.scopeGPIOControl: return Copy.scopeGPIOControlNote
    case PopopxPECS.scopeD2DRelay: return Copy.scopeD2DRelayNote
    case PopopxPECS.scopeOTAVerify: return Copy.scopeOTAVerifyNote
    default: return ""
    }
}

private func popopxPECSValidityTitle(_ validity: PopopxPECSValidity) -> String {
    switch validity {
    case .sevenDays: return Copy.sevenDays
    case .thirtyDays: return Copy.thirtyDays
    case .oneYear: return Copy.oneYear
    case .permanent: return Copy.permanent
    }
}

private func popopxPECSDisplayName(_ device: PopopxPECSDevice) -> String {
    let name = device.name.trimmingCharacters(in: .whitespacesAndNewlines)
    return name.isEmpty ? Copy.unnamedDevice : name
}

private func popopxPECSDisplayChip(_ device: PopopxPECSDevice) -> String {
    let chip = device.chip.trimmingCharacters(in: .whitespacesAndNewlines)
    return chip.isEmpty ? Copy.unknownChip : chip
}

private func popopxPECSQRInk(_ colorScheme: ColorScheme) -> UIColor {
    UIColor(PopopxPalette.brand).resolvedColor(
        with: UITraitCollection(userInterfaceStyle: colorScheme == .dark ? .dark : .light)
    )
}

@MainActor
private func popopxPECSSendPayload(
    _ payload: String?,
    device: PopopxPECSDevice,
    completion: @escaping (Bool) -> Void
) {
    guard let payload,
          let host = device.lanAddress,
          let port = device.lanPort,
          let deviceKey = device.publicKey
    else {
        completion(false)
        return
    }
    guard let owner = PopopxPECSOwnerIdentity.loadOrMake() else {
        completion(false)
        return
    }
    guard let frame = PopopxPECSD2D.controlFrame(
        payload: payload,
        ownerPublicKey: owner.publicKey,
        devicePublicKey: deviceKey
    ) else {
        completion(false)
        return
    }
    PopopxPECSLANPusher.send(frame: frame, host: host, port: port) { result in
        completion((try? result.get()) != nil)
    }
}

// MARK: - Devices page

struct PopopxDevicesView: View {
    @ObservedObject private var store = PopopxPECSDeviceStore.shared
    @State private var selected: SelectedDevice?
    @State private var toast = PopopxToastModel()

    private struct SelectedDevice: Identifiable {
        let id: String
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceM) {
                scanEntry
                if store.devices.isEmpty {
                    emptyCard
                } else {
                    ForEach(store.devices) { device in
                        Button {
                            PopopxHaptics.selection()
                            selected = SelectedDevice(id: device.deviceID)
                        } label: {
                            deviceCard(device)
                        }
                        .buttonStyle(PopopxPressButtonStyle())
                        .accessibilityElement(children: .combine)
                    }
                }
                Text(Copy.footerNote)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, PopopxMetrics.space2XS)
            }
            .padding(.horizontal, PopopxMetrics.gutter)
            .padding(.vertical, PopopxMetrics.spaceM)
        }
        .popopxToast(toast)
        .sheet(item: $selected) { selection in
            PopopxDeviceDetailSheet(deviceID: selection.id)
        }
    }

    private var emptyCard: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            Image(systemName: "cpu")
                .font(.system(size: 28, weight: .semibold))
                .foregroundStyle(PopopxPalette.brand)
            Text(Copy.emptyTitle)
                .font(PopopxType.title)
                .foregroundStyle(PopopxPalette.label)
            Text(Copy.emptyBody)
                .font(PopopxType.secondary)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(PopopxMetrics.spaceL)
        .frame(maxWidth: .infinity, alignment: .leading)
        .popopxGlass(
            .lens,
            in: RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous),
            wash: PopopxPalette.brand
        )
    }

    private var scanEntry: some View {
        NavigationLink {
            PopopxPECSBLEScanView()
        } label: {
            HStack(spacing: PopopxMetrics.spaceS) {
                Image(systemName: "antenna.radiowaves.left.and.right")
                    .font(.system(size: 17, weight: .semibold))
                    .foregroundStyle(PopopxPalette.brand)
                    .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
                    .background(PopopxPalette.brand.opacity(0.10), in: .rect(cornerRadius: PopopxMetrics.radiusControl))
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 2) {
                    Text(Copy.scanTitle)
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                    Text(Copy.scanEntrySubtitle)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .lineLimit(2)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: PopopxMetrics.spaceXS)
                Image(systemName: "chevron.right")
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.labelHint)
            }
            .padding(PopopxMetrics.spaceM)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous)
                    .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
            )
        }
        .buttonStyle(PopopxPressButtonStyle())
    }

    private func deviceCard(_ device: PopopxPECSDevice) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            HStack(alignment: .top, spacing: PopopxMetrics.spaceS) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(popopxPECSDisplayName(device))
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                        .lineLimit(1)
                    HStack(spacing: PopopxMetrics.space2XS) {
                        Image(systemName: "cpu")
                            .font(PopopxType.microTag)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                        Text(popopxPECSDisplayChip(device))
                            .font(PopopxType.caption)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                            .lineLimit(1)
                    }
                }
                Spacer(minLength: PopopxMetrics.spaceXS)
                PopopxPECSStatusPill(status: device.status)
            }

            Text(device.deviceID)
                .font(PopopxType.metric)
                .foregroundStyle(PopopxPalette.labelSecondary)

            if !device.scopes.isEmpty {
                PopopxPECSTagFlow {
                    ForEach(device.scopes, id: \.self) { scope in
                        PopopxPECSScopeTag(text: scope)
                    }
                }
            }

            HStack(spacing: PopopxMetrics.spaceXS) {
                Text(popopxPECSValidityText(device))
                    .font(PopopxType.caption)
                    .foregroundStyle(device.status == .revoked ? PopopxPalette.dangerInk : PopopxPalette.labelSecondary)
                Spacer(minLength: PopopxMetrics.spaceXS)
                Image(systemName: "chevron.right")
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.labelHint)
            }
        }
        .padding(PopopxMetrics.spaceM)
        .frame(maxWidth: .infinity, alignment: .leading)
        .popopxGlass(
            .lens,
            in: RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous),
            wash: PopopxPalette.brand
        )
        .contentShape(Rectangle())
    }
}

// MARK: - Authorize sheet

struct PopopxDeviceAuthorizeSheet: View {
    let request: PopopxPECSPairRequest
    /// Set when this sheet was raised from a live BLE scan: after signing, the
    /// grant is written to RX in framed fragments and confirmed by its ack.
    var ble: PopopxPECSBLECentral? = nil

    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var store = PopopxPECSDeviceStore.shared

    @State private var selectedScopes: Set<String> = [PopopxPECS.scopeSensorRead, PopopxPECS.scopeGPIOControl]
    @State private var validity: PopopxPECSValidity = .thirtyDays
    @State private var issued: IssuedGrant?
    @State private var busy = false
    @State private var bleStage: BLEStage = .idle
    @State private var credentialStatus: PopopxPECSAuthStatus?
    @State private var toast = PopopxToastModel()

    private struct IssuedGrant {
        let device: PopopxPECSDevice
        let token: String
    }

    private enum BLEStage: Equatable {
        case idle
        case sending
        case acknowledged(String)
        case failed(String)
    }

    var body: some View {
        PopopxSheetContainer(Copy.authorizeTitle, subtitle: subtitle) {
            if let issued {
                issuedContent(issued)
            } else {
                configureContent
            }
        } footer: {
            footer
        }
        .popopxToast(toast)
        .presentationDetents([.large])
        .interactiveDismissDisabled(busy)
    }

    private var subtitle: String {
        let name = request.name ?? Copy.unnamedDevice
        let chip = request.chip ?? Copy.unknownChip
        return "\(name) · \(chip)"
    }

    // MARK: Configure stage

    private var configureContent: some View {
        Group {
            PopopxSectionCard(Copy.pairingCode) {
                infoRow(Copy.deviceID, request.deviceID, mono: true)
                PopopxSettingsDivider()
                infoRow(Copy.chip, request.chip ?? Copy.unknownChip)
                if !request.transports.isEmpty {
                    PopopxSettingsDivider()
                    HStack(alignment: .top, spacing: PopopxMetrics.spaceS) {
                        Text(Copy.transports)
                            .font(PopopxType.meta)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                            .padding(.top, PopopxMetrics.space2XS)
                        Spacer(minLength: PopopxMetrics.spaceXS)
                        PopopxPECSTagFlow {
                            ForEach(request.transports, id: \.self) { PopopxPECSScopeTag(text: $0) }
                        }
                    }
                    .padding(.vertical, PopopxMetrics.spaceXS)
                }
                if let binding = request.challengeBinding {
                    PopopxSettingsDivider()
                    infoRow(Copy.pairingID, String(binding.pairingIDHex.prefix(12)) + "…", mono: true)
                }
            }

            HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
                Image(systemName: "lock.shield.fill")
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.brand)
                Text(Copy.pairingNote)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .padding(.horizontal, PopopxMetrics.gutter)

            PopopxSectionCard(Copy.permissions) {
                ForEach(PopopxPECS.allScopes, id: \.self) { scope in
                    if scope != PopopxPECS.allScopes.first {
                        PopopxSettingsDivider()
                    }
                    PopopxCheckbox(scope, note: popopxPECSScopeNote(scope), isOn: binding(for: scope))
                }
            }

            PopopxSectionCard(Copy.validity) {
                ForEach(PopopxPECSValidity.allCases) { option in
                    if option != PopopxPECSValidity.allCases.first {
                        PopopxSettingsDivider()
                    }
                    PopopxRadioRow(popopxPECSValidityTitle(option), selected: validity == option) {
                        PopopxHaptics.selection()
                        validity = option
                    }
                }
            }
        }
    }

    private func binding(for scope: String) -> Binding<Bool> {
        Binding(
            get: { selectedScopes.contains(scope) },
            set: { isOn in
                if isOn { selectedScopes.insert(scope) } else { selectedScopes.remove(scope) }
            }
        )
    }

    // MARK: Issued stage

    private func issuedContent(_ issued: IssuedGrant) -> some View {
        Group {
            HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
                Image(systemName: "checkmark.seal.fill")
                    .font(PopopxType.sectionHeader)
                    .foregroundStyle(PopopxPalette.successInk)
                VStack(alignment: .leading, spacing: 2) {
                    Text(Copy.grantIssued)
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                    Text(Copy.grantIssuedBody)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            .padding(.horizontal, PopopxMetrics.gutter)

            if ble != nil {
                bleCard
            }

            qrCard(token: issued.token)

            PopopxSectionCard {
                infoRow(Copy.deviceID, issued.device.deviceID, mono: true)
                PopopxSettingsDivider()
                infoRow(Copy.expires, issued.device.expiresAt.map { $0.formatted(date: .abbreviated, time: .omitted) } ?? Copy.neverExpires)
            }
        }
    }

    @ViewBuilder private var bleCard: some View {
        PopopxSectionCard(Copy.bluetooth) {
            if let credentialStatus {
                credentialStatusRow(credentialStatus)
            } else {
                switch bleStage {
                case .idle, .sending:
                    HStack(spacing: PopopxMetrics.spaceS) {
                        ProgressView().tint(PopopxPalette.brand)
                        Text(Copy.bleSending)
                            .font(PopopxType.meta)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    .padding(.vertical, PopopxMetrics.spaceXS)
                case .acknowledged(let detail):
                    HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
                        Image(systemName: "checkmark.circle.fill")
                            .font(PopopxType.microTag)
                            .foregroundStyle(PopopxPalette.successInk)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(Copy.bleDelivered)
                                .font(PopopxType.meta)
                                .foregroundStyle(PopopxPalette.label)
                            if !detail.isEmpty, detail.lowercased() != "accepted", detail.lowercased() != "ok" {
                                Text(detail)
                                    .font(PopopxType.caption)
                                    .foregroundStyle(PopopxPalette.labelSecondary)
                            }
                        }
                    }
                    .padding(.vertical, PopopxMetrics.spaceXS)
                case .failed(let message):
                    HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
                        Image(systemName: "exclamationmark.triangle.fill")
                            .font(PopopxType.microTag)
                            .foregroundStyle(PopopxPalette.dangerInk)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(Copy.bleNotDelivered)
                                .font(PopopxType.meta)
                                .foregroundStyle(PopopxPalette.label)
                            Text(message)
                                .font(PopopxType.caption)
                                .foregroundStyle(PopopxPalette.labelSecondary)
                                .fixedSize(horizontal: false, vertical: true)
                            Text(Copy.bleFallback)
                                .font(PopopxType.caption)
                                .foregroundStyle(PopopxPalette.labelSecondary)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                    }
                    .padding(.vertical, PopopxMetrics.spaceXS)
                }
            }
        }
    }

    /// The device's own account of the credential (`5ec50005` status header).
    /// It outlives the link, so it supersedes the app-private ack whenever it
    /// could be read.
    private func credentialStatusRow(_ status: PopopxPECSAuthStatus) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
            Image(systemName: popopxPECSAuthStatusIcon(status))
                .font(PopopxType.microTag)
                .foregroundStyle(popopxPECSAuthStatusTint(status))
            VStack(alignment: .leading, spacing: 2) {
                Text(status.localizedHeadline)
                    .font(PopopxType.meta)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
                if !status.text.isEmpty {
                    Text(status.text)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
        }
        .padding(.vertical, PopopxMetrics.spaceXS)
        .accessibilityElement(children: .combine)
    }

    private func qrCard(token: String) -> some View {
        VStack(spacing: PopopxMetrics.spaceS) {
            POPOPXLinkQRCode(uri: token, withLogo: false, tintColor: popopxPECSQRInk(colorScheme))
                .aspectRatio(1, contentMode: .fit)
            Text(Copy.authorizationQRBody)
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .multilineTextAlignment(.center)
        }
        .padding(PopopxMetrics.spaceM)
        .frame(maxWidth: .infinity)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous)
                .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
        )
        .padding(.horizontal, PopopxMetrics.gutter)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Copy.authorizationQR)
    }

    // MARK: Footer

    @ViewBuilder private var footer: some View {
        if let issued {
            VStack(spacing: PopopxMetrics.spaceS) {
                HStack(spacing: PopopxMetrics.spaceS) {
                    PopopxButton(Copy.copyJSON, systemImage: "doc.on.doc", role: .secondary) {
                        copy(issued.token)
                    }
                    PopopxButton(Copy.sendOverLAN, systemImage: "wifi", role: .primary) {
                        send(payload: issued.device.grantCompact, device: issued.device)
                    }
                    .disabled(issued.device.endpoint == nil)
                }
                PopopxButton(Copy.done, role: .secondary) {
                    dismiss()
                }
            }
            .padding(PopopxMetrics.spaceM)
        } else {
            PopopxButton(Copy.authorize, systemImage: "checkmark.shield", isLoading: busy) {
                await authorize()
            }
            .padding(PopopxMetrics.spaceM)
        }
    }

    // MARK: Actions

    private func authorize() async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        do {
            let result = try store.authorize(
                request,
                name: request.name ?? "",
                scopes: Array(selectedScopes),
                validity: validity,
                blePeripheralID: ble?.connectedPeripheralID?.uuidString
            )
            issued = IssuedGrant(device: result.device, token: result.token)
            PopopxHaptics.notice(.success)
            if let ble {
                bleStage = .sending
                sendOverBluetooth(ble, deviceID: result.device.deviceID)
            }
        } catch {
            PopopxHaptics.notice(.error)
            toast.show(error.localizedDescription, kind: .danger)
        }
    }

    /// The formal BLE authorization payload is the binary 'PC' credential the
    /// store mints for this device — one complete write, no JSON envelope.
    private func sendOverBluetooth(_ central: PopopxPECSBLECentral, deviceID: String) {
        let credential: Data
        do {
            credential = try store.binaryCredential(for: deviceID)
        } catch {
            bleStage = .failed(error.localizedDescription)
            PopopxHaptics.notice(.error)
            return
        }
        Task {
            var writeFailed = false
            do {
                _ = try await central.sendGrant(credential)
                bleStage = .acknowledged("")
                PopopxHaptics.notice(.success)
            } catch {
                writeFailed = true
                bleStage = .failed(error.localizedDescription)
                PopopxHaptics.notice(.error)
            }
            // The v0.3 status header is the device's own account of the write,
            // and it outlives the link — prefer it over the app-private ack.
            guard let status = await pollCredentialStatus(central) else { return }
            credentialStatus = status
            if status.isApplied, writeFailed {
                bleStage = .acknowledged("")
                PopopxHaptics.notice(.success)
            } else if status.isFailed, !writeFailed {
                bleStage = .failed(status.localizedHeadline)
                PopopxHaptics.notice(.error)
            }
        }
    }

    /// Reads `5ec50005` until the state settles (applied / stored / failed /
    /// unknown), so the sheet reports what the device did rather than what the
    /// write returned.
    private func pollCredentialStatus(_ central: PopopxPECSBLECentral) async -> PopopxPECSAuthStatus? {
        var settled: PopopxPECSAuthStatus?
        for _ in 0..<5 {
            guard let status = try? await central.readAuthStatus(timeout: 2) else {
                return settled
            }
            settled = status
            switch status.state {
            case .idle?, .received?, .verifying?:
                try? await Task.sleep(nanoseconds: 400_000_000)
            default:
                return status
            }
        }
        return settled
    }

    private func copy(_ text: String) {
        UIPasteboard.general.string = text
        toast.show(NSLocalizedString("Copied to clipboard", comment: "PECS: copy toast"), kind: .success)
    }

    private func send(payload: String?, device: PopopxPECSDevice) {
        guard device.endpoint != nil else {
            toast.show(Copy.noLAN, kind: .danger)
            return
        }
        popopxPECSSendPayload(payload, device: device) { ok in
            if ok, let endpoint = device.endpoint {
                toast.show(String(format: Copy.sentFormat, endpoint), kind: .success)
            } else {
                toast.show(Copy.sendFailed, kind: .danger)
            }
        }
    }
}

// MARK: - Detail sheet

struct PopopxDeviceDetailSheet: View {
    let deviceID: String

    @Environment(\.colorScheme) private var colorScheme
    @ObservedObject private var store = PopopxPECSDeviceStore.shared
    @StateObject private var ble = PopopxPECSBLECentral()
    @State private var confirmingRevoke = false
    @State private var toast = PopopxToastModel()

    private var device: PopopxPECSDevice? { store.device(id: deviceID) }

    var body: some View {
        PopopxSheetContainer(
            Copy.detailTitle,
            subtitle: device.map { popopxPECSDisplayName($0) }
        ) {
            if let device {
                heroCard(device)
                infoCard(device)
                scopesCard(device)
                if device.status == .authorized {
                    PopopxPECSBLEControlPanel(device: device, central: ble)
                }
                if device.status == .authorized, let token = device.grantToken {
                    qrCard(token: token)
                }
                if device.status == .revoked {
                    revokedCard(device)
                }
            } else {
                Text(Copy.deviceNotFound)
                    .font(PopopxType.secondary)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .padding(.horizontal, PopopxMetrics.gutter)
            }
        } footer: {
            if let device {
                footer(device)
            }
        }
        .popopxToast(toast)
        .presentationDetents([.large])
        .onDisappear {
            ble.shutdown()
        }
        .confirmationDialog(Copy.revokeTitle, isPresented: $confirmingRevoke, titleVisibility: .visible) {
            Button(Copy.revoke, role: .destructive) { revoke() }
            Button("Cancel", role: .cancel) { }
        } message: {
            Text(Copy.revokeMessage)
        }
    }

    // MARK: Cards

    private func heroCard(_ device: PopopxPECSDevice) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            HStack(alignment: .top, spacing: PopopxMetrics.spaceS) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(popopxPECSDisplayName(device))
                        .font(PopopxType.title)
                        .foregroundStyle(PopopxPalette.label)
                        .lineLimit(2)
                    Text(popopxPECSDisplayChip(device))
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                }
                Spacer(minLength: PopopxMetrics.spaceXS)
                PopopxPECSStatusPill(status: device.status)
            }
            Text(device.deviceID)
                .font(PopopxType.metric)
                .foregroundStyle(PopopxPalette.labelSecondary)
            if !device.scopes.isEmpty {
                PopopxPECSTagFlow {
                    ForEach(device.scopes, id: \.self) { PopopxPECSScopeTag(text: $0) }
                }
            }
        }
        .padding(PopopxMetrics.spaceL)
        .frame(maxWidth: .infinity, alignment: .leading)
        .popopxGlass(
            .dome,
            in: RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous),
            wash: PopopxPalette.brand
        )
        .padding(.horizontal, PopopxMetrics.gutter)
    }

    private func infoCard(_ device: PopopxPECSDevice) -> some View {
        PopopxSectionCard {
            infoRow(Copy.deviceID, device.deviceID, mono: true)
            PopopxSettingsDivider()
            infoRow(Copy.chip, popopxPECSDisplayChip(device))
            PopopxSettingsDivider()
            infoRow(Copy.status, device.status == .authorized ? Copy.authorized : Copy.revoked)
            if let issuedAt = device.issuedAt {
                PopopxSettingsDivider()
                infoRow(Copy.issued, issuedAt.formatted(date: .abbreviated, time: .shortened))
            }
            PopopxSettingsDivider()
            infoRow(Copy.expires, device.expiresAt.map { $0.formatted(date: .abbreviated, time: .omitted) } ?? Copy.neverExpires)
            if let epoch = device.crlEpoch {
                PopopxSettingsDivider()
                infoRow(Copy.crlEpoch, "\(epoch)")
            }
            if let publicKey = device.publicKey {
                PopopxSettingsDivider()
                infoRow(Copy.keySHA256, String(Data(SHA256.hash(data: publicKey)).popopxPECSHex.prefix(16)) + "…", mono: true)
            }
        }
    }

    private func scopesCard(_ device: PopopxPECSDevice) -> some View {
        PopopxSectionCard(Copy.scopesSection) {
            ForEach(device.scopes, id: \.self) { scope in
                if scope != device.scopes.first { PopopxSettingsDivider() }
                HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
                    Image(systemName: "checkmark.circle.fill")
                        .font(PopopxType.microTag)
                        .foregroundStyle(PopopxPalette.successInk)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(scope)
                            .font(PopopxType.metric)
                            .foregroundStyle(PopopxPalette.label)
                        Text(popopxPECSScopeNote(scope))
                            .font(PopopxType.caption)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }
                .padding(.vertical, PopopxMetrics.spaceXS)
            }
        }
    }

    private func qrCard(token: String) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            Text(Copy.authorizationQR)
                .font(PopopxType.sectionHeader)
                .foregroundStyle(PopopxPalette.label)
            VStack(spacing: PopopxMetrics.spaceS) {
                POPOPXLinkQRCode(uri: token, withLogo: false, tintColor: popopxPECSQRInk(colorScheme))
                    .aspectRatio(1, contentMode: .fit)
                Text(Copy.authorizationQRBody)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .multilineTextAlignment(.center)
            }
            .padding(PopopxMetrics.spaceM)
            .frame(maxWidth: .infinity)
            .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous)
                    .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
            )
        }
        .padding(.horizontal, PopopxMetrics.gutter)
    }

    private func revokedCard(_ device: PopopxPECSDevice) -> some View {
        PopopxSectionCard(Copy.revocationRecord) {
            HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
                Image(systemName: "exclamationmark.shield.fill")
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.dangerInk)
                Text(Copy.revokedNote)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if let revokedAtMs = device.revokedAtMs {
                PopopxSettingsDivider()
                infoRow(
                    Copy.revokedAt,
                    Date(timeIntervalSince1970: TimeInterval(revokedAtMs) / 1000)
                        .formatted(date: .abbreviated, time: .shortened)
                )
            }
            if let epoch = device.crlEpoch {
                PopopxSettingsDivider()
                infoRow(Copy.crlEpoch, "\(epoch)")
            }
        }
    }

    // MARK: Footer

    @ViewBuilder private func footer(_ device: PopopxPECSDevice) -> some View {
        let authorized = device.status == .authorized
        VStack(spacing: PopopxMetrics.spaceS) {
            if device.endpoint == nil {
                Text(Copy.noLAN)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            HStack(spacing: PopopxMetrics.spaceS) {
                PopopxButton(Copy.copyJSON, systemImage: "doc.on.doc", role: .secondary) {
                    copy(authorized ? device.grantToken : device.crlToken)
                }
                PopopxButton(Copy.sendOverLAN, systemImage: "wifi", role: authorized ? .primary : .secondary) {
                    send(payload: authorized ? device.grantCompact : device.crlCompact, device: device)
                }
                .disabled(device.endpoint == nil)
            }
            if authorized {
                PopopxButton(Copy.revokeDevice, systemImage: "xmark.shield", role: .destructive) {
                    confirmingRevoke = true
                }
            }
        }
        .padding(PopopxMetrics.spaceM)
    }

    // MARK: Actions

    private func copy(_ text: String?) {
        guard let text else { return }
        UIPasteboard.general.string = text
        toast.show(NSLocalizedString("Copied to clipboard", comment: "PECS: copy toast"), kind: .success)
    }

    private func send(payload: String?, device: PopopxPECSDevice) {
        guard device.endpoint != nil else {
            toast.show(Copy.noLAN, kind: .danger)
            return
        }
        popopxPECSSendPayload(payload, device: device) { ok in
            if ok, let endpoint = device.endpoint {
                toast.show(String(format: Copy.sentFormat, endpoint), kind: .success)
            } else {
                toast.show(Copy.sendFailed, kind: .danger)
            }
        }
    }

    private func revoke() {
        do {
            _ = try store.revoke(deviceID: deviceID)
            PopopxHaptics.notice(.warning)
            toast.show(Copy.revoked, kind: .danger)
            pushRevocationOverBluetooth()
        } catch {
            PopopxHaptics.notice(.error)
            toast.show(error.localizedDescription, kind: .danger)
        }
    }

    /// When the direct channel is up, the fresh binary `'PR'` list goes to the
    /// device immediately; QR and LAN stay available regardless.
    private func pushRevocationOverBluetooth() {
        switch ble.phase {
        case .ready, .offerReady:
            Task {
                do {
                    let list = try store.binaryRevocationList()
                    _ = try await ble.sendCRL(list, epoch: store.crlEpoch)
                    toast.show(Copy.revocationDelivered, kind: .success)
                } catch {
                    toast.show(Copy.revocationNotDelivered, kind: .danger)
                }
            }
        default:
            break
        }
    }
}

// MARK: - Shared row

private func infoRow(_ label: String, _ value: String, mono: Bool = false) -> some View {
    HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
        Text(label)
            .font(PopopxType.meta)
            .foregroundStyle(PopopxPalette.labelSecondary)
        Spacer(minLength: PopopxMetrics.spaceXS)
        Text(value)
            .font(mono ? PopopxType.metric : PopopxType.meta)
            .foregroundStyle(PopopxPalette.label)
            .multilineTextAlignment(.trailing)
            .lineLimit(2)
    }
    .padding(.vertical, PopopxMetrics.spaceXS)
}

// MARK: - Discover entry

/// The Discover quick entry, drawn in the plaza's card language (card fill +
/// hairline + the same radius the bento tiles use) rather than the settings
/// list's `PopopxSectionCard`, so it reads as one of the devices tier's tiles.
struct PopopxPECSDiscoverEntry: View {
    @ObservedObject private var store = PopopxPECSDeviceStore.shared

    var body: some View {
        NavigationLink {
            PopopxDevicesView()
                .navigationTitle(Copy.myDevices)
                .modifier(ThemedBackground(grouped: true))
        } label: {
            HStack(spacing: PopopxMetrics.spaceS) {
                Image(systemName: "cpu.fill")
                    .font(.system(size: 17, weight: .semibold))
                    .foregroundStyle(PopopxPalette.brand)
                    .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
                    .background(PopopxPalette.brand.opacity(0.10), in: .rect(cornerRadius: PopopxMetrics.radiusControl))
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 2) {
                    Text(Copy.myDevices)
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                    Text(Copy.discoverSubtitle)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .lineLimit(2)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: PopopxMetrics.spaceXS)
                if store.authorizedCount > 0 {
                    Text("\(store.authorizedCount)")
                        .font(PopopxType.metricSmall)
                        .foregroundStyle(PopopxPalette.brand)
                        .padding(.horizontal, PopopxMetrics.spaceXS)
                        .padding(.vertical, PopopxMetrics.space2XS)
                        .background(PopopxPalette.brand.opacity(0.10), in: .capsule)
                }
                Image(systemName: "chevron.right")
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.labelHint)
            }
            .padding(PopopxMetrics.spaceM)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous)
                    .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
            )
        }
        .buttonStyle(PopopxPressButtonStyle())
    }
}
