//
//  PopopxBusinessDeskView.swift
//  POPOPX (iOS)
//
//  The signed service desk for one connected service suite merchant: identity, catalog,
//  video channel, booking slots and orders. Every card comes from the strict suite decoder
//  (shape → compliance → signature under the pinned key); a refused card is counted and never
//  rendered. Refresh and actions revisit the gateway, so staff-side order transitions appear
//  here on the next refresh; nothing is cached from an unverified response.
//

import SwiftUI

struct PopopxBusinessDeskTarget: Identifiable, Equatable {
    let serviceId: String
    var id: String { serviceId }
}

struct PopopxBusinessDeskView: View {
    let serviceId: String
    var onRevoked: ((PopopxSuiteClientError?) -> Void)?

    @Environment(\.dismiss) private var dismiss
    @State private var router = PopopxBusinessRouter.shared
    @State private var session: PopopxBusinessSession?
    @State private var catalogCards: [PopopxSuiteBusinessCard] = []
    @State private var videoCards: [PopopxSuiteBusinessCard] = []
    @State private var orderCards: [PopopxSuiteBusinessCard] = []
    @State private var slotCards: [PopopxSuiteBusinessCard] = []
    @State private var refusedCount = 0
    @State private var isLoading = true
    @State private var catalogError: String?
    @State private var ordersError: String?
    @State private var showRevokeConfirm = false
    @State private var isRevoking = false
    @State private var revokedWarning: String?
    @State private var revokeError: PopopxSuiteClientError?

    var body: some View {
        NavigationStack {
            ZStack {
                PopopxPalette.base.ignoresSafeArea()
                if revokedWarning != nil {
                    revokedState
                } else {
                    content
                }
            }
            .navigationTitle(PopopxSuiteCopy.serviceDesk)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button {
                        dismiss()
                    } label: {
                        Text(PopopxSuiteCopy.cancelAction)
                    }
                }
                if revokedWarning == nil {
                    ToolbarItem(placement: .topBarTrailing) {
                        Button {
                            Task { @MainActor in await load(showSpinner: false) }
                        } label: {
                            Image(systemName: "arrow.clockwise")
                        }
                        .accessibilityLabel(Text(verbatim: PopopxSuiteCopy.refresh))
                    }
                }
            }
        }
        .task(id: serviceId) {
            await load(showSpinner: true)
        }
        .onChange(of: router.revision) { _, _ in
            session = router.session(serviceId: serviceId)
        }
        .confirmationDialog(
            Text(verbatim: PopopxSuiteCopy.disconnectAction),
            isPresented: $showRevokeConfirm,
            titleVisibility: .visible
        ) {
            Button(PopopxSuiteCopy.disconnectAction, role: .destructive) {
                Task { @MainActor in await performRevoke() }
            }
            Button(PopopxSuiteCopy.cancelAction, role: .cancel) {}
        }
    }

    // MARK: Content

    private var content: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceL) {
                if let session {
                    identityCard(session)
                    if refusedCount > 0 {
                        deskNotice(PopopxSuiteCopy.cardUnverified, error: true)
                    }
                    catalogSection(session)
                    videoSection(session)
                    ordersSection(session)
                    if !slotCards.isEmpty {
                        slotsSection(session)
                    }
                } else if isLoading {
                    loadingPanel
                } else {
                    PopopxSectionCard {
                        unavailablePanel
                    }
                }
            }
            .padding(.top, PopopxMetrics.spaceM)
            .padding(.bottom, PopopxMetrics.space2XL)
        }
        .refreshable {
            await load(showSpinner: false)
        }
    }

    private var loadingPanel: some View {
        PopopxSectionCard {
            HStack(spacing: PopopxMetrics.spaceS) {
                ProgressView()
                Text(verbatim: PopopxSuiteCopy.loadingService)
                    .font(PopopxType.secondary)
                    .foregroundStyle(PopopxPalette.labelSecondary)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private var unavailablePanel: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            Text(verbatim: PopopxSuiteCopy.sessionExpired)
                .font(PopopxType.secondary)
                .foregroundStyle(PopopxPalette.label)
                .fixedSize(horizontal: false, vertical: true)
            PopopxButton(NSLocalizedString("Close", comment: "service desk close"), role: .secondary) {
                dismiss()
            }
        }
    }

    private var revokedState: some View {
        VStack(spacing: PopopxMetrics.spaceM) {
            Image(systemName: "link.badge.minus")
                .font(.system(size: 40, weight: .semibold))
                .foregroundStyle(PopopxPalette.dangerInk)
                .accessibilityHidden(true)
            Text(verbatim: revokedWarning ?? PopopxSuiteCopy.disconnectedWarning)
                .font(PopopxType.secondary)
                .foregroundStyle(PopopxPalette.label)
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
            PopopxButton(NSLocalizedString("Close", comment: "service desk close"), role: .primary) {
                onRevoked?(revokeError)
                dismiss()
            }
        }
        .padding(PopopxMetrics.spaceL)
    }

    // MARK: Identity

    private func identityCard(_ session: PopopxBusinessSession) -> some View {
        let verified = PopopxSuiteCopy.sessionVerified(session)
        let operatorValue = PopopxBusinessOperator(rawValue: session.operatorRaw)
            ?? PopopxBusinessOperator(rawValue: session.trustLevel ?? "")
        return PopopxSectionCard(PopopxSuiteCopy.signedIdentity) {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                HStack(alignment: .top, spacing: PopopxMetrics.spaceS) {
                    Image(systemName: "storefront.fill")
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxIconTint.brand.ink)
                        .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
                        .background(PopopxIconTint.brand.fill, in: .rect(cornerRadius: PopopxMetrics.radiusChip))
                        .accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                        Text(verbatim: session.displayName)
                            .font(PopopxType.sectionHeader)
                            .foregroundStyle(PopopxPalette.label)
                            .fixedSize(horizontal: false, vertical: true)
                        Text(verbatim: session.serviceId)
                            .font(PopopxType.metric)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                            .lineLimit(1)
                            .truncationMode(.middle)
                    }
                    Spacer(minLength: PopopxMetrics.spaceS)
                    PopopxBusinessTrustBadge(operatorValue: operatorValue, verified: verified)
                }
                if let description = session.descriptionText, !description.isEmpty {
                    Text(verbatim: description)
                        .font(PopopxType.secondary)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                if let industry = session.industry, !industry.isEmpty {
                    identityFact(PopopxSuiteCopy.industry, industry)
                }
                if let certification = session.certificationStatus, !certification.isEmpty {
                    identityFact(PopopxSuiteCopy.certificationStatus, certification)
                }
                VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                    Text(verbatim: NSLocalizedString("Key fingerprint", comment: "service desk identity"))
                        .font(PopopxType.microTag)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                    Text(verbatim: session.fingerprint)
                        .font(PopopxType.metric)
                        .foregroundStyle(PopopxPalette.label)
                        .lineLimit(1)
                        .truncationMode(.middle)
                        .textSelection(.enabled)
                }
                if !session.scopes.isEmpty {
                    VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                        Text(verbatim: NSLocalizedString("Granted permissions", comment: "service desk identity"))
                            .font(PopopxType.microTag)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                        PopopxTagFlow(values: session.scopes)
                    }
                }
                PopopxButton(
                    PopopxSuiteCopy.disconnectAction,
                    systemImage: "link.badge.minus",
                    role: .destructive,
                    isLoading: isRevoking
                ) {
                    showRevokeConfirm = true
                }
                .accessibilityIdentifier("popopx.suite.disconnect")
            }
        }
    }

    private func identityFact(_ label: String, _ value: String) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceS) {
            Text(verbatim: label)
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
            Spacer(minLength: PopopxMetrics.spaceXS)
            Text(verbatim: value)
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.label)
                .multilineTextAlignment(.trailing)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    // MARK: Sections

    private func sectionHeader(_ title: String) -> some View {
        Text(verbatim: title)
            .font(PopopxType.sectionHeader)
            .foregroundStyle(PopopxPalette.label)
            .padding(.horizontal, PopopxMetrics.gutter + PopopxMetrics.space2XS)
            .accessibilityAddTraits(.isHeader)
    }

    @ViewBuilder
    private func catalogSection(_ session: PopopxBusinessSession) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            sectionHeader(PopopxSuiteCopy.catalog)
            if let error = catalogError {
                errorPanel(error)
            }
            if isLoading && catalogCards.isEmpty && catalogError == nil {
                loadingPanel
            } else if catalogCards.isEmpty && catalogError == nil {
                emptyPanel(PopopxSuiteCopy.noCatalogItems)
            } else {
                ForEach(catalogCards, id: \.suiteLogicalKey) { card in
                    interactiveCard(card, session: session)
                }
            }
        }
    }

    @ViewBuilder
    private func videoSection(_ session: PopopxBusinessSession) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            sectionHeader(NSLocalizedString("Videos", comment: "service desk section"))
            if isLoading && videoCards.isEmpty && catalogError == nil {
                loadingPanel
            } else if videoCards.isEmpty && catalogError == nil {
                emptyPanel(PopopxSuiteCopy.noVideos)
            } else {
                ForEach(videoCards, id: \.suiteLogicalKey) { card in
                    interactiveCard(card, session: session)
                }
            }
        }
    }

    @ViewBuilder
    private func ordersSection(_ session: PopopxBusinessSession) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            sectionHeader(PopopxSuiteCopy.orders)
            if let error = ordersError {
                errorPanel(error)
            }
            if isLoading && orderCards.isEmpty && ordersError == nil {
                loadingPanel
            } else if orderCards.isEmpty && ordersError == nil {
                emptyPanel(PopopxBusinessPageCopy.emptyOrders)
            } else {
                ForEach(orderCards, id: \.suiteLogicalKey) { card in
                    interactiveCard(card, session: session)
                }
            }
        }
    }

    @ViewBuilder
    private func slotsSection(_ session: PopopxBusinessSession) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            sectionHeader(PopopxBusinessCopy.bookingSlot)
            ForEach(slotCards, id: \.suiteLogicalKey) { card in
                interactiveCard(card, session: session)
            }
        }
    }

    private func interactiveCard(_ card: PopopxSuiteBusinessCard, session: PopopxBusinessSession) -> some View {
        let trust = PopopxBusinessOperator(rawValue: session.operatorRaw)
            ?? PopopxBusinessOperator(rawValue: session.trustLevel ?? "")
        return PopopxSuiteInteractiveCard(
            card: card,
            session: session,
            verified: PopopxSuiteCopy.sessionVerified(session),
            trust: trust,
            onProduced: handle
        )
        .padding(.horizontal, PopopxMetrics.gutter)
    }

    private func emptyPanel(_ text: String) -> some View {
        Text(verbatim: text)
            .font(PopopxType.secondary)
            .foregroundStyle(PopopxPalette.labelSecondary)
            .fixedSize(horizontal: false, vertical: true)
            .padding(PopopxMetrics.spaceM)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard)
                    .strokeBorder(PopopxPalette.separator, lineWidth: PopopxMetrics.hairline)
            )
            .padding(.horizontal, PopopxMetrics.gutter)
    }

    private func errorPanel(_ text: String) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
            HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
                Image(systemName: "exclamationmark.triangle.fill")
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.dangerInk)
                    .accessibilityHidden(true)
                Text(verbatim: text)
                    .font(PopopxType.secondary)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
            }
            PopopxButton(NSLocalizedString("Retry", comment: "service desk retry"), role: .secondary, fullWidth: false) {
                Task { @MainActor in await load(showSpinner: false) }
            }
        }
        .padding(PopopxMetrics.spaceM)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard)
                .strokeBorder(PopopxPalette.separator, lineWidth: PopopxMetrics.hairline)
        )
        .padding(.horizontal, PopopxMetrics.gutter)
    }

    private func deskNotice(_ text: String, error: Bool) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
            Image(systemName: error ? "exclamationmark.triangle.fill" : "checkmark.circle.fill")
                .font(PopopxType.microTag)
                .foregroundStyle(error ? PopopxPalette.dangerInk : PopopxPalette.successInk)
                .accessibilityHidden(true)
            Text(verbatim: text)
                .font(PopopxType.caption)
                .foregroundStyle(error ? PopopxPalette.dangerInk : PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(.horizontal, PopopxMetrics.gutter)
    }

    // MARK: Produced cards

    private func handle(_ event: PopopxSuiteCardProduced) {
        switch event {
        case let .orderPlaced(card):
            upsertOrder(card)
            Task { @MainActor in await load(showSpinner: false) }
        case let .slots(cards):
            for card in cards { slotCards = upserted(slotCards, card) }
        case let .cardChanged(card):
            switch card.cardType {
            case .videoContent:
                videoCards = upserted(videoCards, card)
            case .catalogItem:
                catalogCards = upserted(catalogCards, card)
            case .bookingSlot:
                slotCards = upserted(slotCards, card)
                orderCards = upserted(orderCards, card)
                Task { @MainActor in await load(showSpinner: false) }
            default:
                orderCards = upserted(orderCards, card)
                Task { @MainActor in await load(showSpinner: false) }
            }
        case let .openDesk(serviceID):
            if serviceID != serviceId {
                dismiss()
            }
        }
    }

    private func upsertOrder(_ card: PopopxSuiteBusinessCard) {
        orderCards = upserted(orderCards, card)
    }

    private func upserted(
        _ list: [PopopxSuiteBusinessCard],
        _ card: PopopxSuiteBusinessCard
    ) -> [PopopxSuiteBusinessCard] {
        var copy = list
        if let index = copy.firstIndex(where: { $0.suiteLogicalKey == card.suiteLogicalKey }) {
            copy[index] = card
        } else {
            copy.insert(card, at: 0)
        }
        return copy
    }

    // MARK: Load

    @MainActor
    private func load(showSpinner: Bool) async {
        if showSpinner { isLoading = true }
        guard let current = router.session(serviceId: serviceId) else {
            session = nil
            catalogError = nil
            ordersError = nil
            isLoading = false
            return
        }
        session = current
        guard current.sessionToken != nil, current.gateway != nil else {
            catalogError = PopopxSuiteCopy.sessionExpired
            ordersError = nil
            isLoading = false
            return
        }
        let client = PopopxSuiteBusinessClient.shared
        async let catalogTask = client.fetchCatalog(session: current)
        async let ordersTask = client.fetchOrders(session: current)
        let catalogResult = await catalogTask
        let ordersResult = await ordersTask
        var refused = 0
        catalogError = nil
        ordersError = nil
        switch catalogResult {
        case let .success(set):
            catalogCards = set.cards
            videoCards = set.videoCards
            refused += set.refused
        case let .failure(error):
            catalogError = PopopxSuiteCopy.message(for: error)
        }
        switch ordersResult {
        case let .success(set):
            orderCards = set.cards
            refused += set.refused
            router.cacheSuiteCards(set.cards)
        case let .failure(error):
            ordersError = PopopxSuiteCopy.message(for: error)
        }
        refusedCount = refused
        isLoading = false
    }

    // MARK: Revoke

    @MainActor
    private func performRevoke() async {
        guard !isRevoking else { return }
        isRevoking = true
        let error = await router.revokeAndDisconnect(serviceId: serviceId)
        isRevoking = false
        session = nil
        catalogCards = []
        videoCards = []
        orderCards = []
        slotCards = []
        catalogError = nil
        ordersError = nil
        if let error {
            revokeError = error
            revokedWarning = PopopxSuiteCopy.disconnectedWarning
        } else {
            onRevoked?(nil)
            dismiss()
        }
    }
}
