//  PopopxChannelsSheets.swift
//
//  The four sheets of Channels:
//
//  * `PopopxChannelsUnlockSheet` — channel subscription plans minted as v1 order tokens with the
//    v2 target fragment; the signed v2 receipt arrives in chat and is bridged to the Mac Node by
//    `PopopxChannelsInbox`;
//  * `PopopxChannelsCommentSheet` — one message to the creator over the existing E2EE chat;
//  * `PopopxChannelsTipSheet` — money (routes out of the signed creator manifest, receipt
//    declaration after payment) and compute (the policy-gated relay mirror) on one page;
//  * `PopopxChannelsSettingsSheet` — node identity, routes, fragment cache, mirror switch.
//
//  ⚠️ Xcode project integration: hand-wired into the POPOPX (iOS) target, four insertions.

import SwiftUI
import UIKit

// MARK: - Shared helpers

private func channelsSheetDate(_ milliseconds: Int64, includeTime: Bool = false) -> String {
    let date = Date(timeIntervalSince1970: Double(milliseconds) / 1_000)
    return date.formatted(date: .abbreviated, time: includeTime ? .shortened : .omitted)
}

private func channelsRouteLabel(_ scheme: PopopxTipScheme) -> String {
    switch scheme {
    case .btc: return ChannelsCopy.tipRouteBitcoin
    case .lightning: return ChannelsCopy.tipRouteLightning
    case .btcpay: return ChannelsCopy.tipRouteBTCPay
    }
}

// MARK: - Shared chrome

private struct PopopxChannelsSheetChrome<Content: View>: View {
    @Environment(\.dismiss) private var dismiss
    let title: String
    @ViewBuilder var content: () -> Content

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: PopopxMetrics.spaceS) {
                Text(title)
                    .font(PopopxType.title)
                    .foregroundStyle(PopopxPalette.label)
                    .accessibilityAddTraits(.isHeader)
                Spacer()
                Button {
                    dismiss()
                } label: {
                    Image(systemName: "xmark")
                        .font(.footnote.weight(.semibold))
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .frame(width: 30, height: 30)
                        .background(PopopxPalette.card, in: Circle())
                }
                .buttonStyle(PopopxPressButtonStyle())
                .accessibilityLabel(ChannelsCopy.close)
            }
            .padding(.horizontal, PopopxMetrics.gutter)
            .padding(.top, PopopxMetrics.spaceM)

            ScrollView {
                VStack(alignment: .leading, spacing: PopopxMetrics.spaceL) {
                    content()
                }
                .padding(.horizontal, PopopxMetrics.gutter)
                .padding(.vertical, PopopxMetrics.spaceM)
            }
            .scrollDismissesKeyboard(.interactively)
        }
        .background(PopopxPalette.base)
        .presentationDragIndicator(.visible)
    }
}

private struct PopopxChannelsNote: View {
    let text: String
    var tint: Color = PopopxPalette.labelSecondary

    var body: some View {
        Text(text)
            .font(PopopxType.caption)
            .foregroundStyle(tint)
            .fixedSize(horizontal: false, vertical: true)
    }
}

// MARK: - Unlock

struct PopopxChannelsUnlockSheet: View {
    let channelId: String

    @ObservedObject private var store = PopopxChannelsStore.shared
    @Environment(\.dismiss) private var dismiss
    @State private var selectedSku: PopopxChannelSku = .subMonthly
    @State private var order: PopopxChannelsOrderRecord?
    @State private var copiedToken = false
    @State private var invalidChannel = false

    private static let plans: [PopopxChannelSku] = [.subMonthly, .subQuarterly, .subAnnual]

    private var activeSubscription: PopopxBotChannelReceiptToken? {
        store.activeSubscription(channelId: channelId)
    }

    private var liveOrder: PopopxChannelsOrderRecord? {
        guard let order else { return nil }
        return store.orders.first { $0.nonce == order.nonce } ?? order
    }

    var body: some View {
        PopopxChannelsSheetChrome(title: ChannelsCopy.unlockTitle) {
            if let active = activeSubscription {
                Label(
                    ChannelsCopy.unlockActiveUntil(channelsSheetDate(active.expiresAtMs)),
                    systemImage: "checkmark.seal.fill"
                )
                .font(PopopxType.emphasis)
                .foregroundStyle(PopopxPalette.successInk)
            }

            PopopxChannelsNote(text: ChannelsCopy.unlockBody, tint: PopopxPalette.label)

            if invalidChannel || !PopopxChannelOrderFields.isValidChannelId(channelId) {
                PopopxChannelsNote(text: ChannelsCopy.unlockInvalidChannel, tint: PopopxPalette.dangerInk)
            } else {
                VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                    Text(ChannelsCopy.unlockWithBitcoin)
                        .font(PopopxType.sectionHeader)
                        .foregroundStyle(PopopxPalette.label)
                    ForEach(Self.plans, id: \.productId) { sku in
                        planRow(sku)
                    }
                }

                PopopxButton(ChannelsCopy.unlock, systemImage: "qrcode") {
                    createOrder()
                }

                if let record = liveOrder {
                    if record.settledAtMs != nil {
                        PopopxChannelsNote(
                            text: ChannelsCopy.unlockSubscriptionSettled, tint: PopopxPalette.successInk
                        )
                    } else {
                        orderCodeSection(record)
                    }
                }
            }
        }
        .onAppear {
            store.loadIfNeeded()
            if order != nil, let current = liveOrder, current.settledAtMs != nil {
                PopopxHaptics.notice(.success)
            }
        }
        .onChange(of: liveOrder?.settledAtMs) { _, settled in
            if settled != nil { PopopxHaptics.notice(.success) }
        }
    }

    private func planRow(_ sku: PopopxChannelSku) -> some View {
        let selected = sku == selectedSku
        let title = ChannelsCopy.unlockPlan(sku.fallbackPriceText ?? "", Int(sku.days ?? 0))
        return Button {
            selectedSku = sku
            PopopxHaptics.selection()
        } label: {
            HStack(spacing: PopopxMetrics.spaceS) {
                Image(systemName: selected ? "largecircle.fill.circle" : "circle")
                    .foregroundStyle(selected ? PopopxPalette.brand : PopopxPalette.labelHint)
                    .accessibilityHidden(true)
                Text(title)
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                Spacer(minLength: PopopxMetrics.spaceXS)
            }
            .padding(PopopxMetrics.spaceS)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                    .strokeBorder(
                        selected ? PopopxPalette.brand : PopopxPalette.hairlineInner,
                        lineWidth: selected ? 1.5 : PopopxMetrics.hairline
                    )
            )
        }
        .buttonStyle(PopopxPressButtonStyle())
        .accessibilityLabel(title)
        .accessibilityAddTraits(selected ? .isSelected : [])
    }

    @ViewBuilder private func orderCodeSection(_ record: PopopxChannelsOrderRecord) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            Text(ChannelsCopy.unlockOrderCode)
                .font(PopopxType.sectionHeader)
                .foregroundStyle(PopopxPalette.label)
            Text(record.token)
                .font(PopopxType.metricSmall)
                .foregroundStyle(PopopxPalette.label)
                .textSelection(.enabled)
                .fixedSize(horizontal: false, vertical: true)
                .padding(PopopxMetrics.spaceS)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
            Button {
                UIPasteboard.general.string = record.token
                copiedToken = true
                PopopxHaptics.selection()
            } label: {
                Text(copiedToken ? ChannelsCopy.copied : ChannelsCopy.copy)
                    .font(PopopxType.caption)
            }
            .buttonStyle(.bordered)
            .accessibilityLabel(ChannelsCopy.copy)
            QRCode(uri: record.token, small: true, withLogo: false)
                .frame(maxWidth: 180)
                .frame(maxWidth: .infinity)
                .accessibilityLabel(ChannelsCopy.unlockOrderCode)
            Label(ChannelsCopy.unlockWaiting, systemImage: "clock")
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
            PopopxChannelsNote(text: ChannelsCopy.unlockOrderHint)
        }
    }

    private func createOrder() {
        guard PopopxChannelOrderFields.isValidChannelId(channelId) else {
            invalidChannel = true
            return
        }
        guard let record = PopopxChannelsInbox.shared.mintChannelOrder(
            sku: selectedSku, videoId: nil, amountUsd: nil
        ) else {
            invalidChannel = true
            return
        }
        order = record
        copiedToken = false
        PopopxHaptics.notice(.success)
    }
}

// MARK: - Comment

struct PopopxChannelsCommentSheet: View {
    @Environment(\.locale) private var locale
    let video: PopopxChannelVideo

    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var store = PopopxChannelsStore.shared
    @State private var text = ""
    @State private var sending = false
    @State private var failed = false

    private var trimmed: String { text.trimmingCharacters(in: .whitespacesAndNewlines) }

    private var localizedTitle: String {
        popopxChannelLocalizedTitle(
            channelId: store.channelId ?? "",
            fallbackTitle: video.title,
            localeTag: locale.identifier
        )
    }

    var body: some View {
        PopopxChannelsSheetChrome(title: ChannelsCopy.commentTitle) {
            Text(localizedTitle)
                .font(PopopxType.meta)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .lineLimit(2)

            TextField(ChannelsCopy.commentPlaceholder, text: $text, axis: .vertical)
                .font(PopopxType.body)
                .lineLimit(3...8)
                .padding(PopopxMetrics.spaceS)
                .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
                .overlay(
                    RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                        .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
                )

            PopopxButton(
                ChannelsCopy.commentSend,
                systemImage: "paperplane.fill",
                isLoading: sending
            ) {
                send()
            }
            .disabled(trimmed.isEmpty)

            if failed {
                PopopxChannelsNote(text: ChannelsCopy.commentFailed, tint: PopopxPalette.dangerInk)
            }
        }
    }

    private func send() {
        sending = true
        failed = false
        let video = self.video
        let body = trimmed
        Task { @MainActor in
            let delivered = await PopopxChannelsInbox.shared.sendComment(video: video, text: body)
            sending = false
            if delivered {
                PopopxHaptics.notice(.success)
                dismiss()
            } else {
                failed = true
            }
        }
    }
}

// MARK: - Tip

struct PopopxChannelsTipSheet: View {
    let video: PopopxChannelVideo

    @ObservedObject private var store = PopopxChannelsStore.shared
    @ObservedObject private var mirror = PopopxChannelMirrorService.shared
    @ObservedObject private var power = PopopxChannelPowerMonitor.shared
    @State private var amountText = "1000"
    @State private var scheme: PopopxTipScheme = .btc
    @State private var reference = PopopxTipsWire.newReceiptReference()
    @State private var copiedValue: String?
    @State private var sendingReceipt = false
    @State private var receiptSent = false
    @State private var receiptFailed = false
    @State private var walletMissing = false
    @State private var refusal: String?
    @State private var showsBatteryConfirm = false

    private static let presetAmounts: [Int64] = [1_000, 5_000, 10_000]

    private var manifest: PopopxCreatorManifest? { store.tips?.manifest }
    private var routes: [PopopxTipScheme] { manifest?.routes ?? [] }

    private var amountSats: Int64? {
        let trimmed = amountText.trimmingCharacters(in: .whitespaces)
        guard let value = Int64(trimmed), value > 0 else { return nil }
        return value
    }

    private var activeScheme: PopopxTipScheme {
        routes.contains(scheme) ? scheme : (routes.first ?? .btc)
    }

    var body: some View {
        PopopxChannelsSheetChrome(title: ChannelsCopy.tipTitle) {
            moneyForm
            Divider()
            computeForm
        }
        .onAppear {
            store.loadIfNeeded()
            power.start()
            mirror.startObservingIfNeeded()
            if !routes.contains(scheme), let first = routes.first { scheme = first }
            if mirror.needsBatteryConfirmation { showsBatteryConfirm = true }
        }
        .onChange(of: routes) { _, updated in
            if !updated.contains(scheme), let first = updated.first { scheme = first }
        }
        .onChange(of: mirror.needsBatteryConfirmation) { _, needs in
            if needs { showsBatteryConfirm = true }
        }
        .confirmationDialog(
            ChannelsCopy.computeConfirmBattery,
            isPresented: $showsBatteryConfirm,
            titleVisibility: .visible
        ) {
            Button(ChannelsCopy.computeStart) { confirmCompute() }
            Button(ChannelsCopy.cancel, role: .cancel) { }
        } message: {
            Text(ChannelsCopy.computeConfirmBody)
        }
    }

    // MARK: Money

    @ViewBuilder private var moneyForm: some View {
        if let manifest, !manifest.routes.isEmpty {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                HStack(spacing: PopopxMetrics.spaceXS) {
                    TextField("0", text: $amountText)
                        .keyboardType(.numberPad)
                        .font(PopopxType.metric)
                        .padding(PopopxMetrics.spaceS)
                        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
                        .accessibilityLabel(ChannelsCopy.tipSats)
                    Text(ChannelsCopy.tipSats)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                }
                HStack(spacing: PopopxMetrics.spaceXS) {
                    ForEach(Self.presetAmounts, id: \.self) { sats in
                        presetChip(sats)
                    }
                }
            }

            if routes.count > 1 {
                Picker(ChannelsCopy.tipTitle, selection: $scheme) {
                    ForEach(routes, id: \.self) { route in
                        Text(channelsRouteLabel(route)).tag(route)
                    }
                }
                .pickerStyle(.segmented)
            }

            let chosen = activeScheme
            let address = manifest.address(for: chosen)
            if !address.isEmpty {
                VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                    Text(channelsRouteLabel(chosen))
                        .font(PopopxType.meta)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                    HStack(alignment: .top, spacing: PopopxMetrics.spaceXS) {
                        Text(address)
                            .font(PopopxType.metric)
                            .foregroundStyle(PopopxPalette.label)
                            .textSelection(.enabled)
                            .frame(maxWidth: .infinity, alignment: .leading)
                        Button {
                            UIPasteboard.general.string = address
                            copiedValue = address
                            PopopxHaptics.selection()
                        } label: {
                            Text(copiedValue == address ? ChannelsCopy.copied : ChannelsCopy.copy)
                                .font(PopopxType.caption)
                        }
                        .buttonStyle(.bordered)
                        .accessibilityLabel(ChannelsCopy.copy)
                    }
                }
                .padding(PopopxMetrics.spaceS)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))

                QRCode(uri: paymentPayload(for: chosen, address: address), small: true, withLogo: false)
                    .frame(maxWidth: 180)
                    .frame(maxWidth: .infinity)
                    .accessibilityLabel(channelsRouteLabel(chosen))

                if chosen == .lightning {
                    PopopxChannelsNote(text: ChannelsCopy.tipLightningHint)
                }

                PopopxButton(
                    ChannelsCopy.tipOpenWallet,
                    systemImage: "arrow.up.right",
                    role: .secondary
                ) {
                    openPayment(for: chosen, address: address)
                }
                if walletMissing {
                    PopopxChannelsNote(text: ChannelsCopy.tipWalletMissing, tint: PopopxPalette.dangerInk)
                }

                Text(ChannelsCopy.tipReference(reference))
                    .font(PopopxType.metricSmall)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .textSelection(.enabled)

                PopopxButton(
                    ChannelsCopy.tipPaidAction,
                    systemImage: "checkmark.seal",
                    role: .secondary,
                    isLoading: sendingReceipt
                ) {
                    sendReceipt(scheme: chosen)
                }
                .disabled(amountSats == nil)

                if receiptSent {
                    PopopxChannelsNote(text: ChannelsCopy.tipReceiptSent, tint: PopopxPalette.successInk)
                }
                if receiptFailed {
                    PopopxChannelsNote(text: ChannelsCopy.tipReceiptFailed, tint: PopopxPalette.dangerInk)
                }
                PopopxChannelsNote(text: ChannelsCopy.tipReceiptNote)
            }
        } else {
            PopopxChannelsNote(text: ChannelsCopy.tipNoAddress)
        }
    }

    private func presetChip(_ sats: Int64) -> some View {
        let selected = amountText.trimmingCharacters(in: .whitespaces) == String(sats)
        let label = ChannelsCopy.tipAmountLabel(sats)
        return Button {
            amountText = String(sats)
            PopopxHaptics.selection()
        } label: {
            Text(label)
                .font(PopopxType.metricSmall)
                .foregroundStyle(selected ? PopopxPalette.onBrand : PopopxPalette.label)
                .padding(.horizontal, PopopxMetrics.spaceS)
                .padding(.vertical, PopopxMetrics.spaceXS)
                .background(
                    selected ? PopopxPalette.brand : PopopxPalette.card,
                    in: Capsule()
                )
        }
        .buttonStyle(PopopxPressButtonStyle())
        .accessibilityLabel(label)
        .accessibilityAddTraits(selected ? .isSelected : [])
    }

    private func paymentPayload(for scheme: PopopxTipScheme, address: String) -> String {
        switch scheme {
        case .btc:
            var text = "bitcoin:\(address)"
            if let sats = amountSats, sats > 0 {
                text += "?amount=\(PopopxTipsWire.bip21AmountText(sats: sats))"
            }
            return text
        case .lightning:
            return "lightning:\(address)"
        case .btcpay:
            return address
        }
    }

    private func openPayment(for scheme: PopopxTipScheme, address: String) {
        guard let url = URL(string: paymentPayload(for: scheme, address: address)) else {
            walletMissing = true
            return
        }
        UIApplication.shared.open(url, options: [:]) { accepted in
            Task { @MainActor in
                walletMissing = !accepted
            }
        }
    }

    private func sendReceipt(scheme: PopopxTipScheme) {
        guard let sats = amountSats else { return }
        sendingReceipt = true
        receiptSent = false
        receiptFailed = false
        let video = self.video
        let reference = self.reference
        Task { @MainActor in
            let delivered = await PopopxChannelsInbox.shared.sendTipReceipt(
                video: video, scheme: scheme, amountSats: sats, reference: reference
            )
            sendingReceipt = false
            receiptSent = delivered
            receiptFailed = !delivered
            if delivered { PopopxHaptics.notice(.success) }
        }
    }

    // MARK: Compute

    @ViewBuilder private var computeForm: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            Text(ChannelsCopy.computeTitle)
                .font(PopopxType.sectionHeader)
                .foregroundStyle(PopopxPalette.label)
            PopopxChannelsNote(text: ChannelsCopy.computeBody)

            if store.computeTipEnabled {
                PopopxChannelsNote(text: ChannelsCopy.computePending, tint: PopopxPalette.label)
                if let blocker = mirror.blocker {
                    PopopxChannelsNote(
                        text: blocker == .notOnWiFi
                            ? ChannelsCopy.computeRequiresWiFi
                            : ChannelsCopy.computeRequiresCharging,
                        tint: PopopxPalette.dangerInk
                    )
                }
                Text(ChannelsCopy.computeRelayedTotal(mirror.relayedTotalText))
                    .font(PopopxType.metricSmall)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                Text(ChannelsCopy.settingsMirrorStatus(mirror.fragmentsServed, mirror.bytesServed))
                    .font(PopopxType.metricSmall)
                    .foregroundStyle(PopopxPalette.labelHint)
                if mirror.blocker != nil || mirror.needsBatteryConfirmation {
                    PopopxButton(ChannelsCopy.computeRecheck, systemImage: "arrow.clockwise", role: .secondary) {
                        recheckCompute()
                    }
                }
                PopopxButton(ChannelsCopy.computeStop, systemImage: "stop.circle", role: .destructive) {
                    mirror.disable()
                    refusal = nil
                    PopopxHaptics.selection()
                }
            } else {
                PopopxButton(ChannelsCopy.computeStart, systemImage: "bolt.circle") {
                    startCompute()
                }
                if let refusal {
                    PopopxChannelsNote(text: refusal, tint: PopopxPalette.dangerInk)
                }
            }
            PopopxChannelsNote(text: ChannelsCopy.computeStopNote, tint: PopopxPalette.labelHint)
        }
    }

    private func startCompute() {
        let decision = mirror.requestStart()
        switch decision {
        case .eligible:
            refusal = nil
            PopopxHaptics.notice(.success)
        case .needsConfirmation:
            showsBatteryConfirm = true
        case .ineligible:
            refusal = mirror.blocker == .notOnWiFi
                ? ChannelsCopy.computeRequiresWiFi
                : ChannelsCopy.computeRequiresCharging
        }
    }

    private func confirmCompute() {
        mirror.confirmBatteryAndStart()
        if mirror.blocker == .notOnWiFi {
            refusal = ChannelsCopy.computeRequiresWiFi
        } else if mirror.blocker == .notCharging {
            refusal = ChannelsCopy.computeRequiresCharging
        } else if mirror.needsBatteryConfirmation {
            refusal = ChannelsCopy.computeRequiresCharging
        } else {
            refusal = nil
            PopopxHaptics.notice(.success)
        }
    }

    private func recheckCompute() {
        let decision = mirror.requestStart()
        if decision == .needsConfirmation {
            showsBatteryConfirm = true
        } else if decision == .ineligible {
            refusal = mirror.blocker == .notOnWiFi
                ? ChannelsCopy.computeRequiresWiFi
                : ChannelsCopy.computeRequiresCharging
        } else {
            refusal = nil
        }
    }
}

// MARK: - Settings

struct PopopxChannelsSettingsSheet: View {
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var store = PopopxChannelsStore.shared
    @ObservedObject private var mirror = PopopxChannelMirrorService.shared
    @State private var cacheBytes: Int64 = 0
    @State private var cacheFragments = 0
    @State private var cacheCleared = false
    @State private var showsBatteryConfirm = false

    private var snapshot: PopopxChannelsSnapshot? { store.channels }

    private var fingerprint: String {
        guard let keyText = snapshot?.publicKey,
              let raw = PopopxChannelsWire.keyBytes(keyText) else { return "—" }
        return String(PopopxWireCrypto.sha256Hex(raw).uppercased().prefix(16))
    }

    var body: some View {
        PopopxChannelsSheetChrome(title: ChannelsCopy.settings) {
            if let snapshot {
                VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                    Text(ChannelsCopy.settingsNodeTitle)
                        .font(PopopxType.sectionHeader)
                        .foregroundStyle(PopopxPalette.label)
                    infoRow(label: nil, value: snapshot.nodeId)
                    infoRow(label: ChannelsCopy.settingsPublicKey, value: snapshot.publicKey)
                    infoRow(label: ChannelsCopy.settingsFingerprint, value: fingerprint)
                    infoRow(label: ChannelsCopy.settingsVideos, value: "\(snapshot.videos.count)")
                    infoRow(
                        label: ChannelsCopy.settingsUpdated,
                        value: snapshot.generatedAtMs.map { channelsSheetDate($0, includeTime: true) }
                            ?? snapshot.generatedAt
                    )
                    if snapshot.keyChangedAtMs != nil {
                        PopopxChannelsNote(text: ChannelsCopy.settingsKeyChanged, tint: PopopxPalette.dangerInk)
                    }
                }
            }

            VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                Text(ChannelsCopy.settingsRoutes)
                    .font(PopopxType.sectionHeader)
                    .foregroundStyle(PopopxPalette.label)
                if let manifest = store.tips?.manifest, !manifest.routes.isEmpty {
                    ForEach(manifest.routes, id: \.self) { route in
                        infoRow(label: channelsRouteLabel(route), value: manifest.address(for: route))
                    }
                } else {
                    PopopxChannelsNote(text: ChannelsCopy.settingsNoRoutes)
                }
            }

            VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                Text(ChannelsCopy.settingsMirrorTitle)
                    .font(PopopxType.sectionHeader)
                    .foregroundStyle(PopopxPalette.label)
                Toggle(isOn: Binding(
                    get: { store.computeTipEnabled },
                    set: { enabled in setMirrorEnabled(enabled) }
                )) {
                    Text(ChannelsCopy.settingsEnableMirror)
                        .font(PopopxType.secondary)
                        .foregroundStyle(PopopxPalette.label)
                }
                .tint(PopopxPalette.brand)
                PopopxChannelsNote(text: ChannelsCopy.settingsMirrorExplainer)
                Text(ChannelsCopy.settingsMirrorStatus(mirror.fragmentsServed, mirror.bytesServed))
                    .font(PopopxType.metricSmall)
                    .foregroundStyle(PopopxPalette.labelHint)
                if store.computeTipEnabled, let blocker = mirror.blocker {
                    PopopxChannelsNote(
                        text: blocker == .notOnWiFi
                            ? ChannelsCopy.computeRequiresWiFi
                            : ChannelsCopy.computeRequiresCharging,
                        tint: PopopxPalette.dangerInk
                    )
                }
                if store.computeTipEnabled && (mirror.blocker != nil || mirror.needsBatteryConfirmation) {
                    PopopxButton(ChannelsCopy.computeRecheck, systemImage: "arrow.clockwise", role: .secondary) {
                        let decision = mirror.requestStart()
                        if decision == .needsConfirmation { showsBatteryConfirm = true }
                    }
                }
                PopopxChannelsNote(text: ChannelsCopy.computeStopNote, tint: PopopxPalette.labelHint)
            }

            VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                Text(ChannelsCopy.settingsPrivacyTitle)
                    .font(PopopxType.sectionHeader)
                    .foregroundStyle(PopopxPalette.label)
                Toggle(isOn: Binding(
                    get: { store.allowPublicDirectAcceleration },
                    set: { store.setAllowPublicDirectAcceleration($0) }
                )) {
                    Text(ChannelsCopy.settingsAllowPublicDirect)
                        .font(PopopxType.secondary)
                        .foregroundStyle(PopopxPalette.label)
                }
                .tint(PopopxPalette.brand)
                PopopxChannelsNote(text: ChannelsCopy.settingsPublicDirectExplainer)
                PopopxChannelsNote(text: ChannelsCopy.settingsMemberScopeNote)
                PopopxChannelsNote(
                    text: ChannelsCopy.settingsCachePolicyNote,
                    tint: PopopxPalette.labelHint
                )
            }

            VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                Text(ChannelsCopy.settingsClearCache)
                    .font(PopopxType.sectionHeader)
                    .foregroundStyle(PopopxPalette.label)
                Text("\(cacheFragments) · \(PopopxTipsWire.relaySizeText(bytes: cacheBytes))")
                    .font(PopopxType.metricSmall)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                PopopxButton(
                    ChannelsCopy.settingsClearCache,
                    systemImage: "trash",
                    role: .secondary
                ) {
                    clearCache()
                }
                if cacheCleared {
                    PopopxChannelsNote(text: ChannelsCopy.settingsCacheCleared, tint: PopopxPalette.successInk)
                }
            }

            PopopxButton(ChannelsCopy.done, systemImage: "checkmark") {
                dismiss()
            }
        }
        .onAppear {
            store.loadIfNeeded()
            mirror.startObservingIfNeeded()
            refreshCache()
            if mirror.needsBatteryConfirmation { showsBatteryConfirm = true }
        }
        .onChange(of: mirror.needsBatteryConfirmation) { _, needs in
            if needs { showsBatteryConfirm = true }
        }
        .confirmationDialog(
            ChannelsCopy.computeConfirmBattery,
            isPresented: $showsBatteryConfirm,
            titleVisibility: .visible
        ) {
            Button(ChannelsCopy.computeStart) {
                mirror.confirmBatteryAndStart()
                PopopxHaptics.notice(.success)
            }
            Button(ChannelsCopy.cancel, role: .cancel) { }
        } message: {
            Text(ChannelsCopy.computeConfirmBody)
        }
    }

    private func infoRow(label: String?, value: String) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
            if let label {
                Text(label)
                    .font(PopopxType.meta)
                    .foregroundStyle(PopopxPalette.labelSecondary)
            }
            Text(value)
                .font(PopopxType.metricSmall)
                .foregroundStyle(PopopxPalette.label)
                .textSelection(.enabled)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(PopopxMetrics.spaceS)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
    }

    private func setMirrorEnabled(_ enabled: Bool) {
        if enabled {
            let decision = mirror.requestStart()
            if decision == .needsConfirmation || mirror.needsBatteryConfirmation {
                showsBatteryConfirm = true
            }
        } else {
            mirror.disable()
            showsBatteryConfirm = false
        }
    }

    private func refreshCache() {
        cacheBytes = PopopxChannelsStore.cachedByteCount()
        cacheFragments = PopopxChannelsStore.cachedFragmentCount()
    }

    private func clearCache() {
        if PopopxChannelsStore.clearCache() {
            cacheCleared = true
            refreshCache()
            PopopxHaptics.notice(.success)
        }
    }
}
