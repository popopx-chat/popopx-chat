//
//  PopopxBusinessServicesView.swift
//  POPOPX (iOS)
//
//  The two surfaces the business module adds besides the chat bubble:
//
//  1. `PopopxBusinessJoinSheet` — the confirmation step of a scanned `popopx://service/…` link. It
//     shows exactly what the join link actually carries (service id and pinned key fingerprint) and
//     the anonymity statement, cancels through `PopopxBusinessRouter.cancelJoin`, and only the
//     Connect button reaches `confirmJoin`. The full identity card with its trust badge appears in
//     the chat once the merchant's signed profile card arrives — a badge is never inferred here.
//
//  2. `PopopxBusinessServicesView` — 「我的商业服务」, pushed from the Me page. Connected services with
//     their granted scopes and a two-step revoke (confirmation dialog → `PopopxBusinessRouter.revoke`,
//     which destroys the store record synchronously and only then sends the receipt and tears the
//     connection down), plus the locally cached orders / bookings / after-sales progress rows.
//     Every row the page renders comes from `PopopxBusinessSessionStore`; nothing is fetched.
//

import SwiftUI

// MARK: - Copy

enum PopopxBusinessPageCopy {
    private static func key(_ value: String) -> String {
        NSLocalizedString(value, comment: "POPOPX business services page")
    }

    // Join sheet
    static var joinTitle: String { key("Connect to service") }
    static var joinSubtitle: String { key("Scanned from a POPOPX business service code") }
    static var joinServiceGroup: String { key("Service") }
    static var serviceIdLabel: String { key("Service ID") }
    static var keyFingerprintLabel: String { key("Key fingerprint") }
    static var joinAnonymityNote: String { key("This creates a new anonymous connection used only for this service. No phone number, e-mail or identity shared with other merchants leaves this device.") }
    static var joinTrustGroup: String { key("Trust") }
    static var joinTrustBody: String { key("Cards this service sends are checked against the key above. The official, self-hosted, community or third-party badge appears once a signed profile arrives.") }
    static var connectAction: String { NSLocalizedString("Connect", comment: "business join action") }
    static var cancelAction: String { NSLocalizedString("Cancel", comment: "business join action") }

    // Page
    static var pageTitle: String { key("My Business Services") }
    static var meRow: String { key("My Business Services") }
    static var connectedGroup: String { key("Connected services") }
    static var emptyConnections: String { key("No connected services yet.") }
    static var emptyConnectionsNote: String { key("Scan a merchant's service code to connect.") }
    static var connectedFormat: String { key("Connected %@") }
    static var grantedPermissions: String { key("Granted permissions") }
    static var ordersGroup: String { key("Orders and progress") }
    static var ordersFootnote: String { key("Cached on this device; updates as the merchant sends new cards.") }
    static var emptyOrders: String { key("No orders yet.") }
    static var emptyOrdersNote: String { key("Order, booking and after-sales updates you receive appear here.") }
    static var revokeAction: String { key("Revoke access") }
    static var revokeRowAction: String { key("Revoke") }
    static var revokeConfirmFormat: String { key("Revoke access to %@?") }
    static var revokeConfirmMessage: String { key("This destroys this device's connection keys for the service and removes its cached orders. The merchant is notified with a revocation receipt.") }
    static var revokeDone: String { key("Access revoked") }
    static var revokeKeep: String { key("Keep access") }

    static func orderStateLabel(_ record: PopopxBusinessOrderRecord) -> String {
        switch record.type {
        case .orderSummary:
            if let state = PopopxBusinessCard.OrderSummary.State(rawValue: record.stateRaw) {
                return PopopxBusinessCopy.orderState(state)
            }
        case .bookingSlot:
            if let state = PopopxBusinessCard.BookingSlot.State(rawValue: record.stateRaw) {
                return PopopxBusinessCopy.bookingState(state)
            }
        case .quoteApproval:
            if let state = PopopxBusinessCard.QuoteApproval.State(rawValue: record.stateRaw) {
                return PopopxBusinessCopy.quoteState(state)
            }
        case .aiTaskProgress:
            if let state = PopopxBusinessCard.AiTaskProgress.State(rawValue: record.stateRaw) {
                return PopopxBusinessCopy.aiState(state)
            }
        case .afterSalesTicket:
            if let state = PopopxBusinessCard.AfterSalesTicket.State(rawValue: record.stateRaw) {
                return PopopxBusinessCopy.afterSalesState(state)
            }
        case .merchantProfile, .catalogItem:
            break
        }
        return record.stateRaw
    }

    static func orderTypeSymbol(_ type: PopopxBusinessCardType) -> String {
        switch type {
        case .merchantProfile: "person.text.rectangle"
        case .catalogItem: "tag"
        case .orderSummary: "shippingbox"
        case .bookingSlot: "calendar"
        case .quoteApproval: "doc.text"
        case .aiTaskProgress: "sparkles"
        case .afterSalesTicket: "wrench.and.screwdriver"
        }
    }
}

// MARK: - Join sheet

/// The confirmation step of a scanned link. `sheet(item:)` on the router's `joinRequest` presents it;
/// both buttons nil that request (via the router) and dismiss.
struct PopopxBusinessJoinSheet: View {
    let request: PopopxBusinessRouter.JoinRequest

    @State private var router = PopopxBusinessRouter.shared
    @Environment(\.dismiss) private var dismiss
    @State private var preview: PopopxBusinessIdentityPreview?
    @State private var previewLoading = true
    @State private var previewFailed = false

    var body: some View {
        PopopxSheetContainer(PopopxBusinessPageCopy.joinTitle, subtitle: PopopxBusinessPageCopy.joinSubtitle) {
            PopopxSectionCard(PopopxSuiteCopy.signedIdentity) {
                identityPreview
            }
            PopopxSectionCard(PopopxBusinessPageCopy.joinServiceGroup, footnote: PopopxBusinessPageCopy.joinAnonymityNote) {
                factRow(PopopxBusinessPageCopy.serviceIdLabel, request.link.serviceId)
                PopopxBusinessFactDivider()
                factRow(
                    PopopxBusinessPageCopy.keyFingerprintLabel,
                    PopopxBusinessSignature.shortForm(fingerprint: request.link.fingerprint)
                )
            }
            PopopxSectionCard(PopopxBusinessPageCopy.joinTrustGroup) {
                Text(PopopxBusinessPageCopy.joinTrustBody)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        } footer: {
            VStack(spacing: PopopxMetrics.spaceS) {
                PopopxButton(PopopxBusinessPageCopy.connectAction, systemImage: "link.badge.plus") {
                    router.confirmJoin(request, preview: preview)
                    dismiss()
                }
                PopopxButton(PopopxBusinessPageCopy.cancelAction, role: .secondary) {
                    router.cancelJoin()
                    dismiss()
                }
            }
            .padding(PopopxMetrics.spaceM)
        }
        .presentationDragIndicator(.visible)
        .presentationDetents([.medium, .large])
        .task(id: request.id) {
            previewLoading = true
            previewFailed = false
            let result = await PopopxSuiteBusinessClient.shared.fetchIdentityPreview(link: request.link)
            switch result {
            case let .success(identity):
                preview = identity
                previewLoading = false
            case .failure:
                preview = nil
                previewLoading = false
                previewFailed = true
            }
        }
    }

    @ViewBuilder private var identityPreview: some View {
        if let preview {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                HStack(spacing: PopopxMetrics.spaceXS) {
                    Text(verbatim: preview.serviceName)
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                        .lineLimit(2)
                    PopopxBusinessTrustBadge(
                        operatorValue: PopopxBusinessOperator(rawValue: preview.trustLevel),
                        verified: true
                    )
                }
                if !preview.capabilities.isEmpty {
                    VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                        Text(verbatim: NSLocalizedString("Capabilities", comment: "business join preview"))
                            .font(PopopxType.microTag)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                        PopopxTagFlow(values: preview.capabilities)
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .accessibilityIdentifier("popopx.business.join.preview")
        } else if previewLoading {
            HStack(spacing: PopopxMetrics.spaceXS) {
                ProgressView()
                Text(PopopxSuiteCopy.checkingIdentity)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
            }
            .accessibilityIdentifier("popopx.business.join.preview.loading")
        } else if previewFailed {
            Text(PopopxSuiteCopy.previewFailed)
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityIdentifier("popopx.business.join.preview.failed")
        }
    }

    private func factRow(_ label: String, _ value: String) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
            Text(verbatim: label)
                .font(PopopxType.microTag)
                .foregroundStyle(PopopxPalette.labelSecondary)
            Text(verbatim: value)
                .font(PopopxType.body)
                .foregroundStyle(PopopxPalette.label)
                .lineLimit(1)
                .minimumScaleFactor(0.6)
                .textSelection(.enabled)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .combine)
    }
}

// MARK: - My Business Services page

struct PopopxBusinessServicesView: View {
    @State private var router = PopopxBusinessRouter.shared
    @State private var sessions: [PopopxBusinessSession] = []
    @State private var orders: [PopopxBusinessOrderRecord] = []
    @State private var revokeTarget: PopopxBusinessSession?
    @State private var deskTarget: PopopxBusinessDeskTarget?
    @State private var toast = PopopxToastModel()

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceL) {
                connectionsCard
                ordersCard
            }
            .padding(.top, PopopxMetrics.spaceL)
            .padding(.bottom, PopopxMetrics.space2XL)
        }
        .background(PopopxPalette.base)
        .navigationTitle(PopopxBusinessPageCopy.pageTitle)
        .navigationBarTitleDisplayMode(.inline)
        .popopxToast(toast)
        .onAppear { reload() }
        .onChange(of: router.revision) { _, _ in reload() }
        .sheet(item: $deskTarget) { target in
            PopopxBusinessDeskView(serviceId: target.serviceId) { _ in reload() }
        }
        .confirmationDialog(
            Text(verbatim: String(
                format: PopopxBusinessPageCopy.revokeConfirmFormat,
                revokeTarget?.displayName ?? ""
            )),
            isPresented: Binding(
                get: { revokeTarget != nil },
                set: { if !$0 { revokeTarget = nil } }
            ),
            titleVisibility: .visible,
            presenting: revokeTarget
        ) { session in
            Button(PopopxBusinessPageCopy.revokeAction, role: .destructive) {
                Task { @MainActor in await revoke(session) }
            }
            Button(PopopxBusinessPageCopy.revokeKeep, role: .cancel) {}
        } message: { _ in
            Text(PopopxBusinessPageCopy.revokeConfirmMessage)
        }
    }

    // MARK: Connected services

    private var connectionsCard: some View {
        PopopxSectionCard(PopopxBusinessPageCopy.connectedGroup) {
            if sessions.isEmpty {
                emptyState(
                    icon: "building.2",
                    title: PopopxBusinessPageCopy.emptyConnections,
                    note: PopopxBusinessPageCopy.emptyConnectionsNote
                )
            } else {
                ForEach(Array(sessions.enumerated()), id: \.element.id) { index, session in
                    if index > 0 {
                        PopopxBusinessFactDivider()
                    }
                    serviceRow(session)
                }
            }
        }
    }

    private func serviceRow(_ session: PopopxBusinessSession) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            HStack(spacing: PopopxMetrics.spaceXS) {
                Image(systemName: "building.2.fill")
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.brand)
                    .accessibilityHidden(true)
                Text(verbatim: session.displayName)
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                    .lineLimit(1)
                // A badge needs a verified profile behind it: `operatorRaw` is only ever written by a
                // card that passed the pinned-key check, and nil means "no signed profile yet". Suite
                // sessions pin a key at redeem time, so their badge comes from the live key/fingerprint
                // agreement instead of waiting for a profile card.
                if session.sessionToken != nil, session.gateway != nil {
                    if let trust = PopopxBusinessOperator(rawValue: session.trustLevel ?? "") {
                        PopopxBusinessTrustBadge(
                            operatorValue: trust,
                            verified: PopopxSuiteCopy.sessionVerified(session)
                        )
                    }
                } else if !session.operatorRaw.isEmpty {
                    PopopxBusinessTrustBadge(operatorValue: session.merchantOperator, verified: true)
                }
                Spacer(minLength: 0)
                Button {
                    revokeTarget = session
                } label: {
                    Text(PopopxBusinessPageCopy.revokeRowAction)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.dangerInk)
                        .padding(.vertical, PopopxMetrics.space2XS)
                        .padding(.horizontal, PopopxMetrics.spaceXS)
                        .contentShape(Rectangle())
                }
                .buttonStyle(PopopxPressButtonStyle(feedback: .light))
                .accessibilityLabel(Text(verbatim: "\(PopopxBusinessPageCopy.revokeAction) \(session.displayName)"))
            }
            metaLine(
                String(
                    format: PopopxBusinessPageCopy.connectedFormat,
                    Date(timeIntervalSince1970: Double(session.connectedAtMs) / 1_000)
                        .formatted(date: .abbreviated, time: .omitted)
                )
            )
            metaLine("\(session.serviceId) · \(PopopxBusinessSignature.shortForm(fingerprint: session.fingerprint))")
            if session.sessionToken != nil, session.gateway != nil {
                Button {
                    deskTarget = PopopxBusinessDeskTarget(serviceId: session.serviceId)
                } label: {
                    HStack(spacing: PopopxMetrics.space2XS) {
                        Image(systemName: "storefront")
                            .font(PopopxType.caption)
                        Text(verbatim: PopopxSuiteCopy.openService)
                            .font(PopopxType.secondary)
                    }
                    .foregroundStyle(PopopxPalette.brand)
                    .padding(.vertical, PopopxMetrics.space2XS)
                    .padding(.horizontal, PopopxMetrics.spaceXS)
                    .contentShape(Rectangle())
                }
                .buttonStyle(PopopxPressButtonStyle(feedback: .light))
                .accessibilityIdentifier("popopx.suite.openDesk.\(session.serviceId)")
            }
            if !session.scopes.isEmpty {
                VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                    Text(verbatim: PopopxBusinessPageCopy.grantedPermissions)
                        .font(PopopxType.microTag)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                    PopopxTagFlow(values: session.scopes)
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    // MARK: Orders and progress

    private var ordersCard: some View {
        PopopxSectionCard(PopopxBusinessPageCopy.ordersGroup, footnote: PopopxBusinessPageCopy.ordersFootnote) {
            if orders.isEmpty {
                emptyState(
                    icon: "shippingbox",
                    title: PopopxBusinessPageCopy.emptyOrders,
                    note: PopopxBusinessPageCopy.emptyOrdersNote
                )
            } else {
                ForEach(Array(orders.enumerated()), id: \.element.id) { index, record in
                    if index > 0 {
                        PopopxBusinessFactDivider()
                    }
                    orderRow(record)
                }
            }
        }
    }

    private func orderRow(_ record: PopopxBusinessOrderRecord) -> some View {
        HStack(spacing: PopopxMetrics.spaceS) {
            Image(systemName: PopopxBusinessPageCopy.orderTypeSymbol(record.type))
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .frame(width: 20)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                Text(verbatim: record.title)
                    .font(PopopxType.secondary)
                    .foregroundStyle(PopopxPalette.label)
                    .lineLimit(1)
                Text(verbatim: "\(PopopxBusinessCopy.typeName(record.type)) · \(record.serviceId)")
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .lineLimit(1)
            }
            Spacer(minLength: 0)
            PopopxBusinessStateChip(text: PopopxBusinessPageCopy.orderStateLabel(record))
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    // MARK: Pieces

    private func metaLine(_ text: String) -> some View {
        Text(verbatim: text)
            .font(PopopxType.microTag)
            .foregroundStyle(PopopxPalette.labelSecondary)
            .lineLimit(1)
    }

    private func emptyState(icon: String, title: String, note: String) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
            HStack(spacing: PopopxMetrics.spaceXS) {
                Image(systemName: icon)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelHint)
                    .accessibilityHidden(true)
                Text(verbatim: title)
                    .font(PopopxType.secondary)
                    .foregroundStyle(PopopxPalette.label)
            }
            Text(verbatim: note)
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    // MARK: Actions

    private func reload() {
        sessions = PopopxBusinessSessionStore.shared.sessions()
        orders = PopopxBusinessSessionStore.shared.orders()
    }

    private func revoke(_ session: PopopxBusinessSession) async {
        let error = await router.revokeAndDisconnect(serviceId: session.serviceId)
        reload()
        if error != nil {
            PopopxHaptics.notice(.warning)
            toast.show(PopopxSuiteCopy.disconnectedWarning, kind: .danger)
        } else {
            PopopxHaptics.notice(.success)
            toast.show(PopopxBusinessPageCopy.revokeDone, kind: .success)
        }
    }
}

/// Hairline between two rows inside a card; the session store and the page both want it.
private struct PopopxBusinessFactDivider: View {
    var body: some View {
        Rectangle()
            .fill(PopopxPalette.separator)
            .frame(height: PopopxMetrics.divider)
            .padding(.vertical, PopopxMetrics.spaceXS)
    }
}
