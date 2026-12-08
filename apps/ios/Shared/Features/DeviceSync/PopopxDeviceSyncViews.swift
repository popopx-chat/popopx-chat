//
//  PopopxDeviceSyncViews.swift
//  POPOPX (iOS)
//
//  The three user-facing pieces of the linking flow: the Liquid Glass authorize card that follows
//  a scanned `popopx://link-device` code, the「已关联设备」page under Me → Settings, and the
//  photo-library QR fallback that sits beside the live camera (Vision, no new permission prompt —
//  the photos picker carries its own).
//

import SwiftUI
import PhotosUI
import Vision
import UIKit

// MARK: - Authorize card

struct PopopxLinkDeviceCard: View {
    let pending: PopopxDeviceSyncManager.PendingLinkOffer
    @ObservedObject private var manager = PopopxDeviceSyncManager.shared
    @Environment(\.dismiss) private var dismiss
    @State private var syncHistory = true
    @State private var note = ""
    @State private var authorizing = false
    @State private var toast = PopopxToastModel()

    private var offer: PopopxLinkOffer { pending.offer }

    /// How long the success receipt stays on screen before the sheet closes itself.
    private static let successDismissDelay: Duration = .milliseconds(900)

    var body: some View {
        PopopxSheetContainer(
            Copy.cardTitle(offer.macName ?? Copy.unknownDesktop),
            subtitle: Copy.cardSubtitle
        ) {
            PopopxSectionCard {
                infoRow(Copy.deviceRow, value: offer.macName ?? Copy.unknownDesktop, icon: "desktopcomputer")
                PopopxSettingsDivider()
                infoRow(Copy.addressRow, value: offer.endpoint, icon: "network")
                PopopxSettingsDivider()
                TimelineView(.periodic(from: .now, by: 1)) { context in
                    infoRow(
                        Copy.expiryRow,
                        value: expiryText(now: context.date),
                        icon: "clock",
                        tint: offer.isLive(nowMs: Int64(context.date.timeIntervalSince1970 * 1000)) ? .neutral : .danger
                    )
                }
            }

            PopopxSectionCard(Copy.thisPhoneGroup) {
                TextField(Copy.notePlaceholder, text: $note)
                    .font(PopopxType.body)
                    .textInputAutocapitalization(.sentences)
                    .autocorrectionDisabled()
                PopopxSettingsDivider()
                Toggle(Copy.syncHistoryToggle, isOn: $syncHistory)
                    .font(PopopxType.body)
                    .tint(PopopxPalette.brand)
                Text(Copy.syncHistoryNote)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }

            Text(Copy.securityNote)
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, PopopxMetrics.gutter)

            if let note = manager.lastNote {
                Text(note)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.dangerInk)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, PopopxMetrics.gutter)
            }
        } footer: {
            VStack(spacing: PopopxMetrics.spaceS) {
                PopopxButton(Copy.authorize, systemImage: "checkmark.shield", isLoading: authorizing) {
                    await authorize()
                }
                .disabled(!offer.isLive() || authorizing)
                PopopxButton(Copy.cancel, role: .secondary) {
                    manager.lastNote = nil
                    manager.pending = nil
                    dismiss()
                }
                .disabled(authorizing)
            }
            .padding(.horizontal, PopopxMetrics.gutter)
            .padding(.vertical, PopopxMetrics.spaceM)
        }
        .popopxToast(toast)
        .presentationDetents([.large])
        .presentationDragIndicator(.hidden)
        .interactiveDismissDisabled(authorizing)
    }

    /// One submit at a time: the guard keeps a double tap from ever starting a second handshake,
    /// `authorizing` keeps the button disabled, and every exit path re-enables it via `defer`.
    /// Success is the Mac's `PPX-LINK-ACK` receipt — the toast confirms it and the sheet closes
    /// itself; a failure leaves the specific reason in `manager.lastNote` and stays open.
    private func authorize() async {
        guard !authorizing else { return }
        authorizing = true
        defer { authorizing = false }
        let result = await manager.authorize(pending, syncHistory: syncHistory, note: note)
        guard result == .linked else { return }
        PopopxHaptics.notice(.success)
        toast.show(String(format: Copy.linkedToastFormat, offer.macName ?? Copy.unknownDesktop))
        manager.lastNote = nil
        try? await Task.sleep(for: Self.successDismissDelay)
        manager.pending = nil
        dismiss()
    }

    private func expiryText(now: Date) -> String {
        let remaining = Int64(offer.expiresAtMs - Int64(now.timeIntervalSince1970 * 1000))
        guard remaining > 0 else { return Copy.expired }
        let minutes = remaining / 60_000
        let seconds = (remaining % 60_000) / 1000
        return String(format: Copy.expiryFormat, minutes, seconds)
    }

    @ViewBuilder
    private func infoRow(_ title: String, value: String, icon: String, tint: PopopxIconTint = .neutral) -> some View {
        HStack(spacing: PopopxMetrics.spaceS) {
            Image(systemName: icon)
                .font(PopopxType.meta)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .frame(width: PopopxMetrics.spaceL, alignment: .center)
            Text(title)
                .font(PopopxType.body)
                .foregroundStyle(PopopxPalette.label)
            Spacer(minLength: PopopxMetrics.spaceXS)
            Text(value)
                .font(PopopxType.meta)
                .foregroundStyle(tint == .danger ? PopopxPalette.dangerInk : PopopxPalette.labelSecondary)
                .multilineTextAlignment(.trailing)
        }
        .frame(minHeight: PopopxMetrics.minHitTarget, alignment: .leading)
    }

    private enum Copy {
        static let unknownDesktop = NSLocalizedString("Desktop", comment: "linking card: fallback device name")
        static func cardTitle(_ name: String) -> String {
            String(format: NSLocalizedString("Link this phone to %@", comment: "linking card: title"), name)
        }
        static let cardSubtitle = NSLocalizedString("Review the desktop before anything leaves this phone.", comment: "linking card: subtitle")
        static let deviceRow = NSLocalizedString("Desktop", comment: "linking card: device row")
        static let addressRow = NSLocalizedString("Address", comment: "linking card: address row")
        static let expiryRow = NSLocalizedString("Code expires in", comment: "linking card: expiry row")
        static let expiryFormat = NSLocalizedString("%02lld:%02lld", comment: "linking card: countdown mm:ss")
        static let expired = NSLocalizedString("Expired", comment: "linking card: expired code")
        static let thisPhoneGroup = NSLocalizedString("This phone", comment: "linking card: phone section")
        static let notePlaceholder = NSLocalizedString("Name this desktop (optional)", comment: "linking card: local note field")
        static let syncHistoryToggle = NSLocalizedString("Sync recent chat history", comment: "linking card: history toggle")
        static let syncHistoryNote = NSLocalizedString("Sends a sealed snapshot of recent text messages; it can only be opened with this pairing code.", comment: "linking card: history note")
        static let securityNote = NSLocalizedString("The link is created over your local network. To unlink later, use Me → Settings → Linked devices.", comment: "linking card: security note")
        static let authorize = NSLocalizedString("Authorize", comment: "linking card: authorize button")
        static let linkedToastFormat = NSLocalizedString("Linked to %@", comment: "linking card: success toast")
        static let cancel = NSLocalizedString("Cancel", comment: "linking card: cancel button")
    }
}

// MARK: - Linked devices page

struct PopopxLinkedDevicesView: View {
    @ObservedObject private var manager = PopopxDeviceSyncManager.shared
    @ObservedObject private var journal = PopopxSyncJournal.shared
    @State private var confirmRevoke = false

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: PopopxMetrics.spaceL) {
                if let device = manager.linkedDevice {
                    linkedCard(device)
                    journalCard
                } else {
                    emptyCard
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.top, PopopxMetrics.spaceS)
            .padding(.bottom, PopopxMetrics.space2XL)
        }
        .background(PopopxPalette.base)
        .alert(Copy.revokeTitle, isPresented: $confirmRevoke) {
            Button(Copy.revokeConfirm, role: .destructive) {
                Task { await manager.revoke() }
            }
            Button(Copy.cancel, role: .cancel) {}
        } message: {
            Text(Copy.revokeMessage)
        }
    }

    private func linkedCard(_ device: PopopxLinkedDesktop) -> some View {
        PopopxSectionCard(Copy.linkedGroup) {
            PopopxSettingsRowLabel(
                title: device.displayName,
                value: manager.running ? Copy.connected : Copy.idle,
                note: device.endpoint,
                systemImage: "desktopcomputer",
                showsChevron: false
            )
            PopopxSettingsDivider()
            PopopxSettingsRowLabel(
                title: Copy.linkedAtRow,
                value: linkedAtText(device.linkedAtMs),
                systemImage: "calendar",
                showsChevron: false
            )
            PopopxSettingsDivider()
            PopopxSettingsRowLabel(
                title: Copy.historyRow,
                value: device.syncHistory ? Copy.on : Copy.off,
                systemImage: "clock.arrow.circlepath",
                showsChevron: false
            )
            if !device.localNote.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                PopopxSettingsDivider()
                PopopxSettingsRowLabel(
                    title: Copy.noteRow,
                    value: device.localNote,
                    systemImage: "text.quote",
                    showsChevron: false
                )
            }
            PopopxSettingsDivider()
            PopopxButton(Copy.revoke, systemImage: "xmark.circle", role: .destructive) {
                confirmRevoke = true
            }
            .padding(.top, PopopxMetrics.spaceXS)
        }
    }

    private var journalCard: some View {
        PopopxSectionCard(Copy.journalGroup, footnote: journal.lastNote.isEmpty ? nil : journal.lastNote) {
            counterRow(Copy.outEnvelopes, journal.envelopesOut)
            counterRow(Copy.inEnvelopes, journal.envelopesIn)
            counterRow(Copy.outRoster, journal.rosterRowsOut)
            counterRow(Copy.outMessages, journal.messagesOut)
            counterRow(Copy.outReceipts, journal.receiptsOut)
            counterRow(Copy.outRecalls, journal.recallsOut)
            counterRow(Copy.outHistory, journal.historyMessagesOut)
            counterRow(Copy.inRoster, journal.remoteRosterRows)
        }
    }

    private var emptyCard: some View {
        PopopxSectionCard(Copy.linkedGroup) {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                Image(systemName: "laptopcomputer.and.iphone")
                    .font(PopopxType.title)
                    .foregroundStyle(PopopxPalette.brand)
                    .accessibilityHidden(true)
                Text(Copy.emptyTitle)
                    .font(PopopxType.sectionHeader)
                    .foregroundStyle(PopopxPalette.label)
                Text(Copy.emptyBody)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    @ViewBuilder
    private func counterRow(_ title: String, _ value: Int) -> some View {
        HStack {
            Text(title)
                .font(PopopxType.body)
                .foregroundStyle(PopopxPalette.label)
            Spacer()
            Text(verbatim: "\(value)")
                .font(PopopxType.metric)
                .foregroundStyle(PopopxPalette.labelSecondary)
        }
        .frame(minHeight: PopopxMetrics.minHitTarget, alignment: .leading)
    }

    private func linkedAtText(_ ms: Int64) -> String {
        let date = Date(timeIntervalSince1970: Double(ms) / 1000)
        return date.formatted(date: .abbreviated, time: .shortened)
    }

    private enum Copy {
        static let linkedGroup = NSLocalizedString("Linked desktop", comment: "linked devices page: group title")
        static let journalGroup = NSLocalizedString("Sync activity", comment: "linked devices page: journal group")
        static let connected = NSLocalizedString("Connected", comment: "linked devices page: running state")
        static let idle = NSLocalizedString("Idle", comment: "linked devices page: not running state")
        static let linkedAtRow = NSLocalizedString("Linked", comment: "linked devices page: linked at row")
        static let historyRow = NSLocalizedString("Chat history", comment: "linked devices page: history row")
        static let noteRow = NSLocalizedString("Note", comment: "linked devices page: local note row")
        static let on = NSLocalizedString("Synced at link time", comment: "linked devices page: history on")
        static let off = NSLocalizedString("Not synced", comment: "linked devices page: history off")
        static let revoke = NSLocalizedString("Unlink", comment: "linked devices page: revoke button")
        static let revokeTitle = NSLocalizedString("Revoke this link?", comment: "linked devices page: revoke alert title")
        static let revokeMessage = NSLocalizedString("The desktop stops receiving mirrored messages and the sealed pairing code is deleted from this phone.", comment: "linked devices page: revoke alert message")
        static let revokeConfirm = NSLocalizedString("Unlink", comment: "linked devices page: revoke confirm")
        static let cancel = NSLocalizedString("Cancel", comment: "linked devices page: cancel")
        static let emptyTitle = NSLocalizedString("No desktop linked", comment: "linked devices page: empty title")
        static let emptyBody = NSLocalizedString("On your Mac open the linking screen, then scan its code with + → Scan QR code. This phone keeps only the link record and the pairing secret in the Keychain.", comment: "linked devices page: empty body")
        static let outEnvelopes = NSLocalizedString("Envelopes sent", comment: "journal row")
        static let inEnvelopes = NSLocalizedString("Envelopes received", comment: "journal row")
        static let outRoster = NSLocalizedString("Roster rows sent", comment: "journal row")
        static let outMessages = NSLocalizedString("Messages mirrored out", comment: "journal row")
        static let outReceipts = NSLocalizedString("Read receipts out", comment: "journal row")
        static let outRecalls = NSLocalizedString("Recalls out", comment: "journal row")
        static let outHistory = NSLocalizedString("History messages sent", comment: "journal row")
        static let inRoster = NSLocalizedString("Desktop roster rows", comment: "journal row")
    }
}

// MARK: - Photo-library QR fallback

/// Decodes a QR code out of a picked photo with Vision and hands the string to the same routing
/// the camera uses. Lives beside the scanner; the photos picker carries its own permission, so no
/// new Info.plist usage description is needed for it.
struct PopopxScanFromPhotoButton: View {
    let onText: (String) -> Void
    @State private var item: PhotosPickerItem?
    @State private var failed = false

    var body: some View {
        PhotosPicker(selection: $item, matching: .images) {
            Label(Copy.button, systemImage: "photo")
                .font(PopopxType.meta)
                .foregroundStyle(PopopxPalette.brand)
        }
        .onChange(of: item) { _, picked in
            guard let picked else { return }
            Task {
                let data = try? await picked.loadTransferable(type: Data.self)
                if let data, let text = Self.decodeQR(from: data) {
                    onText(text)
                } else {
                    failed = true
                }
                item = nil
            }
        }
        .alert(Copy.failedTitle, isPresented: $failed) {
            Button(Copy.failedOk, role: .cancel) {}
        } message: {
            Text(Copy.failedBody)
        }
    }

    static func decodeQR(from data: Data) -> String? {
        guard let image = UIImage(data: data)?.cgImage else { return nil }
        let request = VNDetectBarcodesRequest()
        request.symbologies = [.qr]
        let handler = VNImageRequestHandler(cgImage: image, options: [:])
        guard (try? handler.perform([request])) != nil else { return nil }
        return request.results?
            .compactMap(\.payloadStringValue)
            .first { !$0.isEmpty }
    }

    private enum Copy {
        static let button = NSLocalizedString("Scan from a photo", comment: "scanner: photo library QR fallback")
        static let failedTitle = NSLocalizedString("No QR code found", comment: "scanner: no QR in the chosen photo")
        static let failedBody = NSLocalizedString("Choose a photo that contains a QR code.", comment: "scanner: no QR in the chosen photo, body")
        static let failedOk = NSLocalizedString("OK", comment: "scanner: dismiss alert")
    }
}
