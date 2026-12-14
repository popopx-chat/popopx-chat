//  PopopxChannelsSheets.swift
//
//  The four sheets of Channels:
//
//  * `PopopxChannelsUnlockSheet` — compute credits first (the default posture); a BTCPay order
//    appears only when the fan configured their own gateway and turned it on;
//  * `PopopxChannelsCommentSheet` — one message to the creator over the existing E2EE chat;
//  * `PopopxChannelsTipSheet` — money (addresses out of the signed manifest, receipt frame after
//    payment) and compute (the integrity sweep / relay work, policy-gated) on two tabs;
//  * `PopopxChannelsSettingsSheet` — the gateway URL plus the two default-off switches.
//
//  ⚠️ Xcode project integration: hand-wired into the POPOPX (iOS) target, four insertions.

import SwiftUI
import UIKit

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
                        .font(.system(size: 13, weight: .semibold))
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
    @State private var busy = false
    @State private var failure: String?
    @State private var showsCreditsConfirm = false
    @State private var invoice: PopopxChannelOrderRecord?
    @State private var orderBusy = false
    @State private var orderFailure: String?

    private var manifest: PopopxChannelsManifest? {
        store.manifest(channelId: channelId)
    }

    var body: some View {
        PopopxChannelsSheetChrome(title: ChannelsCopy.unlockTitle) {
            if let manifest {
                VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                    if manifest.body.paid {
                        Text(ChannelsCopy.unlockBody(manifest.body.title, manifest.body.priceCredits))
                            .font(PopopxType.secondary)
                            .foregroundStyle(PopopxPalette.label)
                            .fixedSize(horizontal: false, vertical: true)
                    } else {
                        Text(manifest.body.title)
                            .font(PopopxType.secondary)
                            .foregroundStyle(PopopxPalette.label)
                    }
                    PopopxButton(
                        manifest.body.paid
                            ? ChannelsCopy.unlockCreditsAction(manifest.body.priceCredits)
                            : ChannelsCopy.unlock,
                        systemImage: "bolt.fill",
                        isLoading: busy,
                        loadingTitle: ChannelsCopy.unlockKeyFetching
                    ) {
                        if manifest.body.paid {
                            showsCreditsConfirm = true
                        } else {
                            unlock()
                        }
                    }
                }

                if PopopxChannelsSettings.usableGateway() != nil {
                    VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                        Text(ChannelsCopy.settingsGatewayTitle)
                            .font(PopopxType.sectionHeader)
                            .foregroundStyle(PopopxPalette.label)
                        if let invoice {
                            Text(ChannelsCopy.tipInvoiceWaiting)
                                .font(PopopxType.caption)
                                .foregroundStyle(PopopxPalette.labelSecondary)
                            Link(destination: URL(string: invoice.invoiceURL) ?? URL(fileURLWithPath: "/")) {
                                Text(ChannelsCopy.tipOpenInvoice)
                                    .font(PopopxType.emphasis)
                            }
                            .disabled(URL(string: invoice.invoiceURL) == nil)
                            if orderBusy {
                                ProgressView()
                                    .tint(PopopxPalette.brand)
                            }
                            if let orderFailure {
                                PopopxChannelsNote(text: orderFailure, tint: PopopxPalette.dangerInk)
                            }
                        } else {
                            PopopxButton(
                                ChannelsCopy.unlockBitcoinAction,
                                systemImage: "bitcoinsign.circle",
                                role: .secondary,
                                isLoading: orderBusy
                            ) {
                                createOrder()
                            }
                        }
                    }
                    .task(id: invoice?.nonce) { await pollOrder() }
                }

                if let failure {
                    PopopxChannelsNote(text: ChannelsCopy.unlockKeyFailed)
                    PopopxChannelsNote(text: failure, tint: PopopxPalette.labelHint)
                }
            } else {
                PopopxChannelsNote(text: ChannelsCopy.unlockKeyFailed)
            }
        }
        .confirmationDialog(
            manifest.map { ChannelsCopy.unlockCreditsAction($0.body.priceCredits) } ?? ChannelsCopy.unlock,
            isPresented: $showsCreditsConfirm,
            titleVisibility: .visible
        ) {
            Button(ChannelsCopy.unlock) { unlock() }
            Button(ChannelsCopy.cancel, role: .cancel) { }
        }
        .onAppear {
            store.loadIfNeeded()
            PopopxCreditsManager.shared.loadIfNeeded()
        }
    }

    private func unlock() {
        busy = true
        failure = nil
        Task {
            let outcome = await PopopxChannelsInbox.shared.unlockWithCredits(channelId: channelId)
            busy = false
            switch outcome {
            case .unlocked:
                PopopxHaptics.notice(.success)
                dismiss()
            case let .refused(detail):
                failure = detail
            }
        }
    }

    private func createOrder() {
        guard let manifest else { return }
        orderBusy = true
        orderFailure = nil
        Task {
            do {
                invoice = try await PopopxChannelsInbox.shared.createBTCPayOrder(
                    channelId: channelId, amountSats: Int64(manifest.body.priceSats)
                )
            } catch {
                orderFailure = (error as? LocalizedError)?.errorDescription ?? "\(error)"
            }
            orderBusy = false
        }
    }

    private func pollOrder() async {
        guard let invoice else { return }
        orderBusy = true
        defer { orderBusy = false }
        for _ in 0..<30 {
            if Task.isCancelled { return }
            do {
                let paid = try await PopopxChannelsInbox.shared.refreshBTCPayOrder(nonce: invoice.nonce)
                if paid {
                    PopopxHaptics.notice(.success)
                    dismiss()
                    return
                }
            } catch PopopxChannelsError.orderNotPaid {
                // Not paid yet — this is the expected interim state, keep waiting.
            } catch {
                orderFailure = (error as? LocalizedError)?.errorDescription ?? "\(error)"
                return
            }
            try? await Task.sleep(nanoseconds: 4_000_000_000)
        }
    }
}

// MARK: - Comment

struct PopopxChannelsCommentSheet: View {
    let item: PopopxChannelFeedItem

    @Environment(\.dismiss) private var dismiss
    @State private var text = ""
    @State private var sending = false
    @State private var failed = false

    private var trimmed: String { text.trimmingCharacters(in: .whitespacesAndNewlines) }

    var body: some View {
        PopopxChannelsSheetChrome(title: ChannelsCopy.commentTitle) {
            Text(item.video.title)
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
                PopopxChannelsNote(text: ChannelsCopy.downloadFailed, tint: PopopxPalette.dangerInk)
            }
        }
    }

    private func send() {
        sending = true
        failed = false
        let channelId = item.record.channelId
        let videoId = item.video.videoId
        let body = trimmed
        Task {
            let delivered = await PopopxChannelsInbox.shared.sendComment(
                channelId: channelId, videoId: videoId, text: body
            )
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
    enum Tab: Hashable {
        case money
        case compute
    }

    let item: PopopxChannelFeedItem

    @ObservedObject private var store = PopopxChannelsStore.shared
    @ObservedObject private var runner = PopopxChannelsComputeRunner.shared
    @ObservedObject private var monitor = PopopxChannelsPowerMonitor.shared
    @ObservedObject private var mirror = PopopxChannelsMirrorService.shared
    @State private var tab: Tab = .money
    @State private var amountText = "1000"
    @State private var method = ""
    @State private var txReference = ""
    @State private var copiedValue: String?
    @State private var sendingReceipt = false
    @State private var receiptSent = false
    @State private var receiptFailed = false
    @State private var refusal: String?
    @State private var showsBatteryConfirm = false
    @State private var relayedBaseline: Int64 = 0

    private let pollTimer = Timer.publish(every: 2, on: .main, in: .common).autoconnect()

    private var manifest: PopopxChannelsManifest? { store.manifest(channelId: item.record.channelId) }

    private var amountSats: Int64? {
        let trimmed = amountText.trimmingCharacters(in: .whitespaces)
        guard let value = Int64(trimmed), value > 0,
              value <= Int64(PopopxChannelsLimits.maximumPriceSats) else { return nil }
        return value
    }

    private var paymentMethods: [(method: String, label: String, value: String)] {
        guard let body = manifest?.body else { return [] }
        var methods: [(String, String, String)] = []
        if !body.tipBTC.isEmpty { methods.append(("btc", ChannelsCopy.tipAddressBTC, body.tipBTC)) }
        if !body.tipLightning.isEmpty {
            methods.append(("lightning", ChannelsCopy.tipAddressLightning, body.tipLightning))
        }
        if !body.tipBTCPay.isEmpty {
            methods.append(("btcpay", ChannelsCopy.tipBTCPayAction, body.tipBTCPay))
        }
        return methods
    }

    var body: some View {
        PopopxChannelsSheetChrome(title: ChannelsCopy.tipTitle) {
            Picker(ChannelsCopy.tipTitle, selection: $tab) {
                Text(ChannelsCopy.tipMoney).tag(Tab.money)
                Text(ChannelsCopy.tipCompute).tag(Tab.compute)
            }
            .pickerStyle(.segmented)

            switch tab {
            case .money: moneyForm
            case .compute: computeForm
            }
        }
        .onAppear {
            store.loadIfNeeded()
            PopopxChannelsPowerMonitor.shared.start()
            if method.isEmpty { method = paymentMethods.first?.method ?? "" }
        }
        .onReceive(pollTimer) { _ in
            if tab == .compute, runner.running {
                PopopxChannelsMirrorService.shared.synchronizeSnapshot()
            }
        }
        .confirmationDialog(
            ChannelsCopy.computeConfirmBattery,
            isPresented: $showsBatteryConfirm,
            titleVisibility: .visible
        ) {
            Button(ChannelsCopy.computeStart) { startCompute(confirmed: true) }
            Button(ChannelsCopy.cancel, role: .cancel) { }
        }
    }

    // MARK: Money

    @ViewBuilder private var moneyForm: some View {
        if paymentMethods.isEmpty {
            PopopxChannelsNote(text: ChannelsCopy.tipNoAddress)
        } else {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                Text(ChannelsCopy.tipAmount)
                    .font(PopopxType.sectionHeader)
                    .foregroundStyle(PopopxPalette.label)
                HStack(spacing: PopopxMetrics.spaceXS) {
                    TextField("0", text: $amountText)
                        .keyboardType(.numberPad)
                        .font(PopopxType.metric)
                        .padding(PopopxMetrics.spaceS)
                        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
                    Text(ChannelsCopy.tipSats)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                }
            }

            ForEach(paymentMethods, id: \.method) { entry in
                VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                    Text(entry.label)
                        .font(PopopxType.meta)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                    HStack(alignment: .top, spacing: PopopxMetrics.spaceXS) {
                        Text(entry.value)
                            .font(PopopxType.metric)
                            .foregroundStyle(PopopxPalette.label)
                            .textSelection(.enabled)
                            .frame(maxWidth: .infinity, alignment: .leading)
                        Button {
                            UIPasteboard.general.string = entry.value
                            copiedValue = entry.value
                            PopopxHaptics.selection()
                        } label: {
                            Text(copiedValue == entry.value ? ChannelsCopy.copied : ChannelsCopy.copy)
                                .font(PopopxType.caption)
                        }
                        .buttonStyle(.bordered)
                        .accessibilityLabel(ChannelsCopy.copy)
                    }
                }
                .padding(PopopxMetrics.spaceS)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
            }

            if let btc = paymentMethods.first(where: { $0.method == "btc" }) {
                QRCode(uri: qrPayload(for: btc.value), small: true, withLogo: false)
                    .frame(maxWidth: 180)
                    .frame(maxWidth: .infinity)
                    .accessibilityLabel(ChannelsCopy.tipAddressBTC)
            }

            VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                if paymentMethods.count > 1 {
                    Picker(ChannelsCopy.tipAmount, selection: $method) {
                        ForEach(paymentMethods, id: \.method) { entry in
                            Text(entry.label).tag(entry.method)
                        }
                    }
                    .pickerStyle(.menu)
                }
                TextField(ChannelsCopy.tipPaidAction, text: $txReference)
                    .font(PopopxType.meta)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .padding(PopopxMetrics.spaceS)
                    .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
                PopopxButton(
                    ChannelsCopy.tipPaidAction,
                    systemImage: "arrow.up.right.circle",
                    role: .secondary,
                    isLoading: sendingReceipt
                ) {
                    sendReceipt()
                }
                .disabled(amountSats == nil || method.isEmpty)

                if receiptSent {
                    PopopxChannelsNote(text: ChannelsCopy.tipReceiptSent, tint: PopopxPalette.successInk)
                }
                if receiptFailed {
                    PopopxChannelsNote(text: ChannelsCopy.downloadFailed, tint: PopopxPalette.dangerInk)
                }
            }

            let history = store.tips(channelId: item.record.channelId).prefix(3)
            if !history.isEmpty {
                VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                    Text(ChannelsCopy.tipsHistoryTitle)
                        .font(PopopxType.sectionHeader)
                        .foregroundStyle(PopopxPalette.label)
                    ForEach(Array(history), id: \.atMs) { record in
                        Text("\(record.amountSats) \(ChannelsCopy.tipSats) · \(record.method)")
                            .font(PopopxType.metricSmall)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                    }
                }
            }
        }
    }

    private func qrPayload(for address: String) -> String {
        address.lowercased().hasPrefix("bitcoin:") ? address : "bitcoin:\(address)"
    }

    private func sendReceipt() {
        guard let amountSats else { return }
        sendingReceipt = true
        receiptSent = false
        receiptFailed = false
        Task {
            let delivered = await PopopxChannelsInbox.shared.sendTipReceipt(
                channelId: item.record.channelId,
                videoId: item.video.videoId,
                amountSats: amountSats,
                method: method,
                txReference: txReference.trimmingCharacters(in: .whitespacesAndNewlines)
            )
            sendingReceipt = false
            receiptSent = delivered
            receiptFailed = !delivered
            if delivered { PopopxHaptics.notice(.success) }
        }
    }

    // MARK: Compute

    @ViewBuilder private var computeForm: some View {
        Text(ChannelsCopy.computeTitle)
            .font(PopopxType.sectionHeader)
            .foregroundStyle(PopopxPalette.label)
        PopopxChannelsNote(text: ChannelsCopy.computeBody)

        let runningHere = runner.running && runner.runningChannelId == item.record.channelId
        if runningHere {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                Text(ChannelsCopy.computeProgress(runner.fragmentsSwept, relayedMiB))
                    .font(PopopxType.metric)
                    .foregroundStyle(PopopxPalette.label)
                PopopxButton(
                    ChannelsCopy.computeStop,
                    systemImage: "stop.circle",
                    role: .destructive
                ) {
                    Task {
                        await PopopxChannelsComputeRunner.shared.stopAndReport()
                        refusal = nil
                    }
                }
            }
        } else {
            PopopxButton(ChannelsCopy.computeStart, systemImage: "bolt.circle") {
                handleStart()
            }
            if let refusal {
                PopopxChannelsNote(text: refusal, tint: PopopxPalette.dangerInk)
            }
        }

        if !runner.lastMessage.isEmpty, !runningHere {
            PopopxChannelsNote(text: runner.lastMessage, tint: PopopxPalette.successInk)
        }

        if let grant = latestGrant {
            VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                let label = grant.badgeLabel.isEmpty ? ChannelsCopy.computeGrantBadge : grant.badgeLabel
                Label(label, systemImage: "rosette")
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.brand)
                if grant.unlockSeconds > 0 {
                    Text(ChannelsCopy.computeGrantUnlock(max(1, grant.unlockSeconds / 3_600)))
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                }
            }
            .padding(PopopxMetrics.spaceS)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
        }
    }

    private var relayedMiB: Int64 {
        max(0, mirror.bytesServed - relayedBaseline) / 1_048_576
    }

    private var latestGrant: PopopxChannelsGrant? {
        store.state.grants
            .filter { $0.channelId == item.record.channelId }
            .max { $0.issuedAtMs < $1.issuedAtMs }
    }

    private func handleStart() {
        let verdict = PopopxChannelsWorkPolicy.evaluate(
            isWiFi: monitor.isWiFi, isCharging: monitor.isCharging,
            batteryLevel: monitor.batteryLevel, lowBatteryConfirmed: false
        )
        switch verdict {
        case .allowed:
            startCompute(confirmed: false)
        case .refused(.batteryTooLow):
            showsBatteryConfirm = true
        case .refused(.notOnWiFi):
            refusal = ChannelsCopy.computeRefusedNoWiFi
        case .refused(.chargingOnWiFi), .refused(.batteryOnWiFi):
            refusal = ChannelsCopy.computeRefusedBattery
        }
    }

    private func startCompute(confirmed: Bool) {
        relayedBaseline = PopopxChannelsMirrorService.shared.currentRelayedBytes()
        let verdict = PopopxChannelsComputeRunner.shared.start(
            channelId: item.record.channelId, lowBatteryConfirmed: confirmed
        )
        switch verdict {
        case .allowed:
            refusal = nil
            PopopxHaptics.notice(.success)
        case .refused(.notOnWiFi):
            refusal = ChannelsCopy.computeRefusedNoWiFi
        case .refused:
            refusal = ChannelsCopy.computeRefusedBattery
        }
    }
}

// MARK: - Settings

struct PopopxChannelsSettingsSheet: View {
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var mirror = PopopxChannelsMirrorService.shared
    @State private var gateway = PopopxChannelsSettings.gatewayURL
    @State private var gatewayEnabled = PopopxChannelsSettings.gatewayEnabled
    @State private var mirrorEnabled = PopopxChannelsSettings.mirrorEnabled

    var body: some View {
        PopopxChannelsSheetChrome(title: ChannelsCopy.settings) {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                Text(ChannelsCopy.settingsGatewayTitle)
                    .font(PopopxType.sectionHeader)
                    .foregroundStyle(PopopxPalette.label)
                TextField(ChannelsCopy.settingsGatewayPlaceholder, text: $gateway)
                    .keyboardType(.URL)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .font(PopopxType.meta)
                    .padding(PopopxMetrics.spaceS)
                    .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
                Toggle(ChannelsCopy.settingsEnableGateway, isOn: $gatewayEnabled)
                    .font(PopopxType.secondary)
                    .tint(PopopxPalette.brand)
                PopopxChannelsNote(text: ChannelsCopy.settingsGatewayExplainer)
            }

            VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                Text(ChannelsCopy.settingsMirrorTitle)
                    .font(PopopxType.sectionHeader)
                    .foregroundStyle(PopopxPalette.label)
                Toggle(ChannelsCopy.settingsEnableMirror, isOn: $mirrorEnabled)
                    .font(PopopxType.secondary)
                    .tint(PopopxPalette.brand)
                PopopxChannelsNote(text: ChannelsCopy.settingsMirrorExplainer)
                Text(ChannelsCopy.settingsMirrorStatus(mirror.fragmentsServed, mirror.bytesServed))
                    .font(PopopxType.metricSmall)
                    .foregroundStyle(PopopxPalette.labelHint)
            }

            PopopxButton(ChannelsCopy.done, systemImage: "checkmark") {
                save()
            }
        }
        .onAppear {
            PopopxChannelsMirrorService.shared.synchronizeSnapshot()
        }
    }

    private func save() {
        let defaults = UserDefaults.standard
        defaults.set(gateway.trimmingCharacters(in: .whitespacesAndNewlines), forKey: PopopxChannelsSettings.gatewayURLKey)
        defaults.set(gatewayEnabled, forKey: PopopxChannelsSettings.gatewayEnabledKey)
        defaults.set(mirrorEnabled, forKey: PopopxChannelsSettings.mirrorEnabledKey)
        PopopxChannelsMirrorService.shared.refreshPolicy()
        dismiss()
    }
}
