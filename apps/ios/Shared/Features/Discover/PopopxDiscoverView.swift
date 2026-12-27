//
//  PopopxDiscoverView.swift
//  POPOPX (iOS / Shared)
//
//  The third tab: the Mac node banner and the three-shelf bento plaza of the ten official
//  service accounts.
//
//  Three layout facts worth keeping next to the code that depends on them:
//
//  * The navigation stack belongs to the host. `MainTabView` already wraps this view in its
//    `NavigationStack`, so the body starts at the `ScrollView` and the title, display mode and
//    `.refreshable` attach there — the same shape `PopopxContactsView` uses. A second stack
//    inside this view stacked two nav bars on top of each other, which is why Discover was the
//    only tab of the five that did it: Chats (`ChatsListView`) and Cabin (`PopopxCabinView`)
//    build their own stack and the shell leaves them alone, Contacts and Me let the shell own it.
//  * The plaza deliberately does **not** use `PopopxSectionCard` for the shelves. That atom
//    is a single-column grouped list, and its `VStack(spacing: 0)` row stack is the right
//    shape for settings and the wrong shape for six cards a user scans for an icon. The
//    plaza borrows its visual language instead — same `radiusCard`, same `card` fill, same
//    hairline, same `PopopxType` ramp — so a bento tile and a settings card are unmistakably
//    one family. `PopopxSectionCard` still wraps the one genuinely list-shaped block on this
//    screen: the section footers.
//  * The grid is two columns and never adaptive. `GridItem(.adaptive(minimum: 168))` gives
//    three columns on an iPad and *one* column in a 320 pt Split View, which would make the
//    same service cost a different amount of scrolling depending on how Spaces happens to be
//    arranged. Two columns is the one count that holds from iPhone SE to iPad Pro, and the
//    tiles are built for that width.
//

import SwiftUI
import PopopxMeshKit

// MARK: - Plaza

/// The directory tier's own state — the category chip and the search line. Split out of the
/// view so the two tiers above (which read the node and the subscriptions) can be reasoned
/// about, and later moved, without carrying this page's transient state along.
@MainActor
@Observable
final class PopopxDiscoverDirectoryStore {
    static let shared = PopopxDiscoverDirectoryStore()

    var filter: PopopxDiscoverFilter = .all
    var search = ""
}

struct PopopxDiscoverView: View {
    @EnvironmentObject private var chatModel: ChatModel
    @State private var data = DiscoverSubscriptionManager.shared
    @State private var credits = PopopxCreditsManager.shared
    @State private var connection = PopopxConnectionStore.shared
    @State private var directory = PopopxDiscoverDirectoryStore.shared
    @State private var detailService: PopopxNodeServiceId?
    @State private var showsPairing = false
    /// The local private-tools sheet shared with the Messages icebreaker card.
    @State private var showsPrivateTools = false
    /// "Pair now" inside the setup guide cannot present the pairing sheet from within the guide sheet —
    /// two sheets cannot stand in one transaction. The guide sets this flag and dismisses itself; the
    /// pairing sheet is presented from the guide sheet's `onDismiss`.
    @State private var pendingPairingAfterGuide = false
    @State private var showsGuide = false
    @State private var showsAssistant = false
    /// The Channels full-screen feed. Presented as a cover rather than a push: the feed is a
    /// media surface with its own chrome, and a nav bar above a video page is a place for the
    /// back-swipe to fight the vertical pager.
    @State private var showsChannels = false
    /// The one-tap revoke in the devices tier confirms here before it forgets the node.
    @State private var showsRevokeConfirm = false
    @FocusState private var searchFocused: Bool

    /// Window metrics: regular width moves categories and the bonded device into a left rail and
    /// lets the service grid seat a third tile per row. Narrower windows keep today's one column
    /// and strictly two tiles.
    @Environment(\.popopxAdaptiveLayout) private var adaptive

    private var columns: [GridItem] {
        Array(
            repeating: GridItem(.flexible(), spacing: PopopxMetrics.spaceS),
            count: adaptive.discoverGridColumnCount
        )
    }

    var body: some View {
        Group {
            if adaptive.showsTwoColumn {
                HStack(alignment: .top, spacing: 0) {
                    discoverSidebar
                        .frame(width: adaptive.sidebarWidth)
                    Divider()
                    discoverContent
                }
            } else {
                discoverContent
            }
        }
        .background(PopopxPalette.base)
        .navigationTitle(DiscoverCopy.plazaTitle)
        .navigationBarTitleDisplayMode(.large)
        .toolbarTitleDisplayMode(.large)
        .sheet(item: $detailService) { service in
            DiscoverServiceDetailSheet(serviceId: service)
        }
        .sheet(isPresented: $showsPairing) {
            MacNodePairingSheet()
                .popopxWideSheet()
        }
        .sheet(isPresented: $showsGuide, onDismiss: {
            if pendingPairingAfterGuide {
                pendingPairingAfterGuide = false
                showsPairing = true
            }
        }) {
            MacNodeGuideSheet { pendingPairingAfterGuide = true }
        }
        .sheet(isPresented: $showsAssistant) {
            PopopxCopilotAssistantView()
        }
        .sheet(isPresented: $showsPrivateTools) {
            PopopxPrivateToolsSheet()
        }
        .fullScreenCover(isPresented: $showsChannels) {
            PopopxChannelsFeedView()
        }
        .confirmationDialog(DiscoverCopy.confirmUnbond, isPresented: $showsRevokeConfirm, titleVisibility: .visible) {
            Button(DiscoverCopy.unbond, role: .destructive) {
                connection.revoke(with: data)
            }
            Button("Cancel", role: .cancel) { }
        }
        .onAppear {
            credits.loadIfNeeded()
            data.loadIfNeeded()
            connection.sync(with: data)
        }
        // Re-derive the capability summary whenever the binding or a running cycle changes.
        // `.task(id:)` keeps a body render from mutating the store mid-update.
        .task(id: PopopxConnectionStore.signature(of: data)) {
            connection.sync(with: data)
        }
    }

    private var discoverContent: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceL) {
                devicesTier
                officialTier
                directoryTier
            }
            .padding(.bottom, PopopxMetrics.spaceXL)
        }
        .refreshable { data.sweep() }
    }

    /// The wide window's left rail: category navigation and the bonded device at a glance. Every
    /// control writes the same `directory.filter` / `showsPairing` state the right column reads,
    /// so the two columns cannot disagree.
    private var discoverSidebar: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceL) {
                VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                    Text(DiscoverCopy.filterBarLabel)
                        .font(PopopxType.sectionHeader)
                        .foregroundStyle(PopopxPalette.label)
                    ForEach(PopopxDiscoverFilter.allCases) { filter in
                        PopopxDiscoverSidebarRow(
                            title: filter.title,
                            count: data.activeCountByFilter[filter],
                            selected: directory.filter == filter
                        ) {
                            PopopxHaptics.selection()
                            directory.filter = filter
                        }
                    }
                }
                .padding(.top, PopopxMetrics.spaceS)

                VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                    Text(DiscoverCopy.tierDevicesTitle)
                        .font(PopopxType.sectionHeader)
                        .foregroundStyle(PopopxPalette.label)
                    discoverSidebarDeviceCard
                }
            }
            .padding(.horizontal, PopopxMetrics.gutter)
            .padding(.bottom, PopopxMetrics.spaceXL)
        }
        .background(PopopxPalette.base)
    }

    @ViewBuilder private var discoverSidebarDeviceCard: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
            if data.binding != nil {
                Label(
                    connection.deviceLabel ?? DiscoverCopy.defaultNodeName,
                    systemImage: PopopxMacNodeVisual.bondedSymbol
                )
                .font(PopopxType.emphasis)
                .foregroundStyle(PopopxPalette.label)
                Text(connection.isConnected ? DiscoverCopy.bannerReady : DiscoverCopy.bannerNeedsChat)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                PopopxButton(DiscoverCopy.manageAction, systemImage: "slider.horizontal.3", role: .secondary) {
                    showsPairing = true
                }
            } else {
                Text(DiscoverCopy.guideCardSubtitle)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                PopopxButton(DiscoverCopy.pairNow, systemImage: PopopxMacNodeVisual.symbol, role: .primary) {
                    showsPairing = true
                }
            }
        }
        .padding(PopopxMetrics.spaceS)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous)
                .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
        )
    }

    // MARK: Tier 1 · devices and capabilities

    private var devicesTier: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            PopopxDiscoverTierHeader(index: "01", title: DiscoverCopy.tierDevicesTitle)

            PopopxDiscoverBanner { showsPairing = true }

            if data.binding != nil {
                PopopxDiscoverCapabilityCard(
                    deviceLabel: connection.deviceLabel ?? DiscoverCopy.defaultNodeName,
                    connected: connection.isConnected,
                    mounted: connection.mounted,
                    onManage: { showsPairing = true },
                    onRevoke: { showsRevokeConfirm = true }
                )
            }

            // Directly under the node banner: when nothing is bonded, the question the banner
            // raises ("how do I get one?") is answered here, before the catalogue begins.
            // Bonded, the same entry collapses to its compact "usage guide" face.
            PopopxDiscoverGuideEntry { showsGuide = true }

            // The hardware identity wallet: PECS pairing lives next to the node guide because both
            // answer "what can this phone talk to offline?". Its row carries its own push.
            PopopxPECSDiscoverEntry()

            // The zero-HealthKit morning brief: a Shortcuts hand-off, so it belongs beside the
            // other widgets this phone accepts from the user's own devices.
            PopopxHealthBriefDiscoverEntry()

            // The local inference ladder: which engine answers, and where the open-weight
            // models come from. Same shelf — everything here runs on hardware the user owns.
            PopopxLocalAIEnginesEntry()

            // The user's own content, published by the bonded Mac — not part of the paid
            // catalogue below, which is why it stays in the devices tier.
            PopopxDiscoverNodeFeed()

            // Signed video channels from the same Mac: the entry card opens the full-screen
            // player, and the shelf below it lists the recommended channels with localized
            // titles, descriptions and category filters. Everything it shows was verified
            // against the creator's key first.
            PopopxDiscoverChannelsSection(onOpenChannel: { showsChannels = true })
        }
    }

    // MARK: Tier 2 · official and followed services

    private var officialTier: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            PopopxDiscoverTierHeader(index: "02", title: DiscoverCopy.tierOfficialTitle)

            PopopxDiscoverOfficialShelf(
                serviceReady: chatModel.chatRunning == true,
                onGuide: {
                    if let url = PopopxOfficialLinks.teamURL {
                        ChatModel.shared.appOpenUrl = url
                    } else {
                        PopopxOfficialLinks.showUnavailableAlert()
                    }
                },
                onTools: { showsPrivateTools = true },
                onChannel: {
                    if let url = PopopxOfficialLinks.officialChannelURL {
                        ChatModel.shared.appOpenUrl = url
                    } else {
                        PopopxOfficialLinks.showUnavailableAlert()
                    }
                }
            )

            // "Followed" is the set of services this device holds an activated cycle for: the
            // catalogue has no separate subscribe/follow gesture, and activation is the only
            // persistent relationship the engine records.
            PopopxDiscoverFollowedStrip { service in
                detailService = service
            }
        }
    }

    // MARK: Tier 3 · new services and tools

    private var directoryTier: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            PopopxDiscoverTierHeader(index: "03", title: DiscoverCopy.tierDirectoryTitle)

            PopopxDiscoverAssistantEntry { showsAssistant = true }

            PopopxDiscoverSearchField(text: searchBinding, focused: $searchFocused)

            PopopxDiscoverFilterBar(selection: filterBinding, counts: data.activeCountByFilter)

            if visibleSections.isEmpty {
                PopopxDiscoverEmptyState(searching: !directory.search.trimmingCharacters(in: .whitespaces).isEmpty)
                    .padding(.top, PopopxMetrics.spaceXL)
            } else {
                ForEach(visibleSections) { shelf in
                    PopopxDiscoverShelf(
                        section: shelf.section,
                        services: shelf.services,
                        columns: columns
                    ) { service in
                        detailService = service
                    }
                }
                Text(DiscoverCopy.serviceSectionFooter)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelHint)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, PopopxMetrics.gutter)
                    .padding(.top, PopopxMetrics.space2XS)
            }
        }
    }

    private var searchBinding: Binding<String> {
        Binding(get: { directory.search }, set: { directory.search = $0 })
    }

    private var filterBinding: Binding<PopopxDiscoverFilter> {
        Binding(get: { directory.filter }, set: { directory.filter = $0 })
    }

    /// Sections that still hold something after the filter and the search. An empty shelf
    /// would print a heading over nothing, which reads as a bug in the catalogue.
    private var visibleSections: [PopopxDiscoverShelfModel] {
        let query = directory.search.trimmingCharacters(in: .whitespacesAndNewlines)
        return PopopxDiscoverSection.allCases.compactMap { section in
            guard directory.filter.matches(section) else { return nil }
            let services = PopopxNodeServiceId.grouped(section).filter { service in
                query.isEmpty || service.matchesSearch(query)
            }
            return services.isEmpty ? nil : PopopxDiscoverShelfModel(section: section, services: services)
        }
    }
}

/// One category row of the wide window's left rail. Same selection truth as the chip bar.
private struct PopopxDiscoverSidebarRow: View {
    let title: String
    let count: Int?
    let selected: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: PopopxMetrics.spaceXS) {
                Text(title)
                    .font(PopopxType.emphasis)
                    .lineLimit(1)
                Spacer(minLength: 0)
                if let count {
                    Text("\(count)")
                        .font(PopopxType.metricSmall)
                }
            }
            .foregroundStyle(selected ? PopopxPalette.onBrand : PopopxPalette.labelSecondary)
            .padding(.horizontal, PopopxMetrics.spaceS)
            .frame(minHeight: PopopxMetrics.minHitTarget)
            .background(
                selected ? PopopxPalette.brand : PopopxPalette.card,
                in: .rect(cornerRadius: PopopxMetrics.radiusControl)
            )
        }
        .buttonStyle(PopopxPressButtonStyle())
        .accessibilityAddTraits(selected ? .isSelected : [])
    }
}

extension View {
    /// The pairing console needs the whole page on a wide window; iOS 17 keeps the system form.
    @ViewBuilder func popopxWideSheet() -> some View {
        if #available(iOS 18.0, *) {
            self.presentationSizing(.page)
        } else {
            self
        }
    }
}

// MARK: - Tier header

/// The numbered eyebrow over each of the three tiers. Numbers are Latin with a fixed reading
/// order, so they stay verbatim; only the title localizes.
struct PopopxDiscoverTierHeader: View {
    let index: String
    let title: String

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
            Text(verbatim: index)
                .font(PopopxType.metricSmall)
                .foregroundStyle(PopopxPalette.brand)
                .accessibilityHidden(true)
            Text(title)
                .font(PopopxType.sectionHeader)
                .foregroundStyle(PopopxPalette.label)
                .accessibilityAddTraits(.isHeader)
            Spacer(minLength: 0)
        }
        .padding(.horizontal, PopopxMetrics.gutter)
        .padding(.top, PopopxMetrics.spaceXS)
    }
}

// MARK: - Capability summary (tier 1)

/// What the bonded Mac can do right now: the five capability buckets, lit when at least one
/// running service mounts them, plus the two management entries — open the pairing sheet, or
/// revoke in one tap behind a confirmation.
struct PopopxDiscoverCapabilityCard: View {
    @Environment(\.colorScheme) private var colorScheme

    let deviceLabel: String
    let connected: Bool
    let mounted: [PopopxNodeCapability]
    let onManage: () -> Void
    let onRevoke: () -> Void

    private let columns = [GridItem(.adaptive(minimum: 104), spacing: PopopxMetrics.spaceXS)]

    private var mountedSet: Set<PopopxNodeCapability> { Set(mounted) }

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            HStack(spacing: PopopxMetrics.spaceXS) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(deviceLabel)
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                        .lineLimit(1)
                    Text(DiscoverCopy.capabilitiesLabel)
                        .font(PopopxType.microTag)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                }
                Spacer(minLength: PopopxMetrics.spaceXS)
                Circle()
                    .fill(connected ? PopopxPalette.success : PopopxPalette.labelHint)
                    .frame(width: 8, height: 8)
                    .accessibilityHidden(true)
            }

            LazyVGrid(columns: columns, alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                ForEach(PopopxNodeCapability.allCases) { capability in
                    chip(capability)
                }
            }

            HStack(spacing: PopopxMetrics.spaceS) {
                Spacer(minLength: 0)
                Button(DiscoverCopy.manageAction, action: onManage)
                    .font(PopopxType.meta)
                    .foregroundStyle(PopopxPalette.brand)
                    .frame(minHeight: PopopxMetrics.minHitTarget)
                Button(DiscoverCopy.unbond, role: .destructive, action: onRevoke)
                    .font(PopopxType.meta)
                    .foregroundStyle(PopopxPalette.dangerInk)
                    .frame(minHeight: PopopxMetrics.minHitTarget)
            }
        }
        .padding(PopopxMetrics.spaceS)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard)
                .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
        )
        .popopxCardElevation(colorScheme: colorScheme)
        .padding(.horizontal, PopopxMetrics.gutter)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("popopx.discover.capabilities")
    }

    private func chip(_ capability: PopopxNodeCapability) -> some View {
        let on = mountedSet.contains(capability)
        return HStack(spacing: 5) {
            Image(systemName: capability.symbol)
                .font(.caption2.weight(.semibold))
            Text(capability.title)
                .font(PopopxType.microTag)
                .lineLimit(1)
                .minimumScaleFactor(0.8)
        }
        .foregroundStyle(on ? PopopxPalette.brand : PopopxPalette.labelHint)
        .padding(.horizontal, PopopxMetrics.spaceXS)
        .frame(maxWidth: .infinity, minHeight: 28)
        .background(
            (on ? PopopxPalette.brand : PopopxPalette.labelHint).opacity(on ? 0.12 : 0.06),
            in: .capsule
        )
        .overlay(Capsule().strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline))
        .accessibilityLabel(Text(verbatim: capability.title))
        .accessibilityAddTraits(on ? .isSelected : [])
    }
}

// MARK: - Followed services (tier 2)

/// The services this device holds an activated cycle for. Activation is the catalogue's only
/// persistent relationship, so this strip is exactly the subscription records, not a second
/// "following" concept invented here.
struct PopopxDiscoverFollowedStrip: View {
    @Environment(\.colorScheme) private var colorScheme
    @State private var data = DiscoverSubscriptionManager.shared

    let open: (PopopxNodeServiceId) -> Void

    private var followed: [PopopxNodeServiceId] {
        PopopxNodeServiceId.allCases.filter { service in
            if case .notActivated = data.status(for: service) { return false }
            return true
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
            if followed.isEmpty {
                Text(DiscoverCopy.followedEmpty)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelHint)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, PopopxMetrics.gutter)
            } else {
                ForEach(followed) { service in
                    row(service)
                }
            }
        }
        .accessibilityIdentifier("popopx.discover.followed")
    }

    private func row(_ service: PopopxNodeServiceId) -> some View {
        let status = data.status(for: service)
        return Button {
            open(service)
        } label: {
            HStack(spacing: PopopxMetrics.spaceS) {
                Image(systemName: service.symbol)
                    .font(PopopxType.secondary)
                    .foregroundStyle(PopopxPalette.brand)
                    .frame(width: 34, height: 34)
                    .background(PopopxPalette.brand.opacity(0.12), in: .rect(cornerRadius: PopopxMetrics.radiusControl))
                VStack(alignment: .leading, spacing: 2) {
                    Text(service.title)
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                        .lineLimit(1)
                    Text(status.label)
                        .font(PopopxType.microTag)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .lineLimit(1)
                }
                Spacer(minLength: PopopxMetrics.spaceXS)
                Text(DiscoverCopy.followsBadge)
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.brand)
                    .padding(.horizontal, PopopxMetrics.spaceXS)
                    .padding(.vertical, 2)
                    .background(PopopxPalette.brand.opacity(0.12), in: .capsule)
                Image(systemName: "chevron.forward")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(PopopxPalette.labelHint)
            }
            .padding(PopopxMetrics.spaceXS)
            .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                    .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
            )
            .popopxCardElevation(colorScheme: colorScheme)
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isButton)
        .padding(.horizontal, PopopxMetrics.gutter)
    }
}

// MARK: - Node banner

/// The one place on this tab that says whether a Mac is reachable at all.
///
/// It is a button rather than a status row because the useful next action is always the
/// same: open the bonding sheet. A banner that cannot be tapped would make the user hunt
/// for the entry point in the tab bar.
struct PopopxDiscoverBanner: View {
    @Environment(\.colorScheme) private var colorScheme
    @State private var data = DiscoverSubscriptionManager.shared

    private let action: () -> Void

    init(action: @escaping () -> Void) {
        self.action = action
    }

    var body: some View {
        Button(action: action) {
            HStack(spacing: PopopxMetrics.spaceS) {
                Image(systemName: PopopxMacNodeVisual.symbol)
                    .font(.title2)
                    .foregroundStyle(tint)
                    .frame(width: 38, height: 38)
                    .background(tint.opacity(0.12), in: .rect(cornerRadius: PopopxMetrics.radiusControl))

                VStack(alignment: .leading, spacing: 2) {
                    Text(headline)
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                        .lineLimit(1)
                    Text(subheadline)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .lineLimit(2)
                        .fixedSize(horizontal: false, vertical: true)
                }

                Spacer(minLength: PopopxMetrics.spaceXS)

                Image(systemName: "chevron.forward")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(PopopxPalette.labelHint)
            }
            .padding(PopopxMetrics.spaceS)
            .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard)
                    .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
            )
            .popopxCardElevation(colorScheme: colorScheme)
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isButton)
        .padding(.horizontal, PopopxMetrics.gutter)
        .padding(.top, PopopxMetrics.spaceXS)
    }

    private var binding: PopopxMacNodeBinding? { data.binding }

    private var isConnected: Bool { binding?.handshakeConfirmed == true && binding?.contactId != nil }

    private var tint: Color {
        if isConnected { return PopopxPalette.meshInk }
        return binding == nil ? PopopxPalette.labelHint : PopopxPalette.brand
    }

    private var headline: String {
        guard let binding else { return DiscoverCopy.noNodeTitle }
        let label = binding.deviceLabel.isEmpty
            ? (binding.contactDisplayName?.isEmpty == false ? binding.contactDisplayName! : DiscoverCopy.defaultNodeName)
            : binding.deviceLabel
        return isConnected ? DiscoverCopy.nodeConnected(label) : label
    }

    private var subheadline: String {
        guard let binding else { return DiscoverCopy.pairingIntro }
        if binding.contactId == nil { return DiscoverCopy.bannerNeedsChat }
        return isConnected ? DiscoverCopy.bannerReady : DiscoverCopy.nodeIdle
    }
}

// MARK: - Setup guide

/// 「发现 → 如何安装并使用 Mac Node」: the guide entry, and the only place that answers
/// "how do I get one of these Macs" before the user has one.
///
/// It has two faces, chosen by whether a node is bonded at all:
///  * **No node** — a prominent brand-washed card. The pairing sheet alone assumes the user already
///    holds a signed credential; this card is what teaches the three steps that produce one.
///  * **Bonded** — collapses to a compact "Usage guide" shortcut, because a five-line installation
///    card under a working banner is noise; the guide stays reachable for the second Mac.
///
/// The card is a button for the same reason the banner is one: its only job is to open the sheet.
struct PopopxDiscoverGuideEntry: View {
    @Environment(\.colorScheme) private var colorScheme
    @State private var data = DiscoverSubscriptionManager.shared

    private let action: () -> Void

    init(action: @escaping () -> Void) {
        self.action = action
    }

    var body: some View {
        Button(action: action) {
            if data.binding == nil {
                prominentCard
            } else {
                compactShortcut
            }
        }
        .buttonStyle(PopopxPressButtonStyle())
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isButton)
        .accessibilityHint(Text(DiscoverCopy.guideEntryHint))
        .accessibilityIdentifier("popopx.discover.guideEntry")
        .padding(.horizontal, PopopxMetrics.gutter)
    }

    private var prominentCard: some View {
        HStack(spacing: PopopxMetrics.spaceS) {
            Image(systemName: "checklist")
                .font(.title2)
                .foregroundStyle(PopopxPalette.brand)
                .frame(width: 38, height: 38)
                .background(PopopxPalette.brand.opacity(0.14), in: .rect(cornerRadius: PopopxMetrics.radiusControl))

            VStack(alignment: .leading, spacing: 2) {
                Text(DiscoverCopy.guideCardTitle)
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                    .lineLimit(1)
                Text(DiscoverCopy.guideCardSubtitle)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .lineLimit(2)
                    .fixedSize(horizontal: false, vertical: true)
            }

            Spacer(minLength: PopopxMetrics.spaceXS)

            Image(systemName: "chevron.forward")
                .font(.caption.weight(.semibold))
                .foregroundStyle(PopopxPalette.labelHint)
        }
        .padding(PopopxMetrics.spaceS)
        // The wash is what makes this card read as "start here" above the white banner; the fill
        // stays translucent so the grouped background shows through in both schemes.
        .background(PopopxPalette.brand.opacity(0.10), in: .rect(cornerRadius: PopopxMetrics.radiusCard))
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard)
                .strokeBorder(PopopxPalette.brand.opacity(0.28), lineWidth: PopopxMetrics.hairline)
        )
        .popopxCardElevation(colorScheme: colorScheme)
    }

    private var compactShortcut: some View {
        HStack(spacing: PopopxMetrics.space2XS) {
            Image(systemName: "checklist")
                .font(PopopxType.microTag)
                .imageScale(.medium)
                .accessibilityHidden(true)
            Text(DiscoverCopy.guideChipTitle)
                .font(PopopxType.meta)
                .lineLimit(1)
                .minimumScaleFactor(0.85)
        }
        .foregroundStyle(PopopxPalette.brand)
        .padding(.horizontal, PopopxMetrics.spaceS)
        .frame(minHeight: PopopxMetrics.minHitTarget)
        .background(PopopxPalette.brand.opacity(0.12), in: .rect(cornerRadius: PopopxMetrics.radiusControl))
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
        )
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

/// The three steps that end with a bonded Mac, in the order the machines require them:
/// the Mac must exist before it can mint a credential, and the credential must exist before a phone
/// can scan it. The sheet deliberately does no pairing itself — 「立即配对」 hands over to
/// `MacNodePairingSheet`, the one screen that owns the code scanner and the bond store.
struct MacNodeGuideSheet: View {
    @Environment(\.dismiss) private var dismiss
    @State private var copied = false

    private let onPairNow: () -> Void

    /// The address the copy button carries across. Only one of the three steps happens on a phone,
    /// so the most useful thing this screen can hand over is where the desktop half lives.
    private static let siteLink = "https://popopx.chat"

    init(onPairNow: @escaping () -> Void) {
        self.onPairNow = onPairNow
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: PopopxMetrics.spaceM) {
                    PopopxSectionCard {
                        VStack(alignment: .leading, spacing: PopopxMetrics.spaceM) {
                            stepRow(
                                1,
                                title: DiscoverCopy.guideStepInstallTitle,
                                detail: DiscoverCopy.guideStepInstallDetail
                            )
                            stepRow(
                                2,
                                title: DiscoverCopy.guideStepCredentialTitle,
                                detail: DiscoverCopy.guideStepCredentialDetail
                            )
                            stepRow(
                                3,
                                title: DiscoverCopy.guideStepScanTitle,
                                detail: DiscoverCopy.guideStepScanDetail
                            )
                        }
                    }
                    .padding(.horizontal, PopopxMetrics.gutter)
                    .padding(.top, PopopxMetrics.spaceXS)

                    VStack(spacing: PopopxMetrics.spaceS) {
                        PopopxButton(
                            copied ? DiscoverCopy.copiedNotice : DiscoverCopy.copySiteLink,
                            systemImage: "doc.on.doc",
                            role: .secondary
                        ) {
                            UIPasteboard.general.string = Self.siteLink
                            copied = true
                            PopopxHaptics.impact(.light)
                        }
                        .accessibilityIdentifier("popopx.discover.guideCopy")

                        PopopxButton(DiscoverCopy.pairNow, systemImage: PopopxMacNodeVisual.cameraSymbol, role: .primary) {
                            // The caller presents the pairing sheet from this sheet's dismissal,
                            // so the hand-over is a flag plus this dismissal, never a second sheet here.
                            onPairNow()
                            dismiss()
                        }
                        .accessibilityIdentifier("popopx.discover.guidePair")
                    }
                    .padding(.horizontal, PopopxMetrics.gutter)
                }
                .padding(.bottom, PopopxMetrics.space2XL)
            }
            .background(PopopxPalette.base)
            .navigationTitle(DiscoverCopy.guideTitle)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button(DiscoverCopy.closeRoom) { dismiss() }
                        .font(PopopxType.meta)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                }
            }
        }
    }

    private func stepRow(_ index: Int, title: String, detail: String) -> some View {
        HStack(alignment: .top, spacing: PopopxMetrics.spaceS) {
            Text(verbatim: "\(index)")
                .font(.system(.footnote, weight: .semibold).monospacedDigit())
                .foregroundStyle(PopopxPalette.onBrand)
                .frame(width: 22, height: 22)
                .background(PopopxPalette.brand, in: .circle)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                Text(title)
                    .font(PopopxType.meta)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
                Text(detail)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .accessibilityElement(children: .combine)
    }
}

// MARK: - Node feed

/// 「发现 → 来自你的 Mac」: the signed content a bonded Mac publishes beside its result cards.
///
/// It is deliberately **not** a shelf. A shelf is a service the user spends credits to run; these rows
/// are content the user's own machine already collected and signed. Among the tiles they would read as
/// something that bills, and the plaza's whole point is that it does not track or recommend
/// (`DiscoverCopy.highlightNoTracking`).
///
/// The rows render as the envelope delivered them. `PopopxNodeFeedWire` verified a digest over exactly
/// these seven fields, so rewriting or trimming them here would put bytes on screen that no key covers;
/// only the header's own timestamp is reformatted, and that is display, not content.
struct PopopxDiscoverNodeFeed: View {
    @Environment(\.colorScheme) private var colorScheme
    @State private var data = DiscoverSubscriptionManager.shared

    var body: some View {
        let items = data.feedItems
        if items.isEmpty && data.feedKeyChangedAtMs == nil {
            // No feed and no refusal on record: the plaza stays exactly as it looked before a Mac ever
            // bonded. An empty "From your Mac" heading would be the section promising content it has none of.
            EmptyView()
        } else {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
                    Image(systemName: PopopxMacNodeVisual.symbol)
                        .font(PopopxType.meta)
                        .foregroundStyle(PopopxPalette.meshInk)
                        .accessibilityHidden(true)
                    Text(DiscoverCopy.nodeFeedTitle)
                        .font(PopopxType.sectionHeader)
                        .foregroundStyle(PopopxPalette.label)
                    Spacer(minLength: PopopxMetrics.spaceXS)
                    if let generatedAt = data.feed?.generatedAtDate {
                        Text(DiscoverCopy.nodeFeedUpdated(generatedAt))
                            .font(PopopxType.caption)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                            .accessibilityHidden(true)
                    }
                }
                if data.feedKeyChangedAtMs != nil {
                    HStack(alignment: .top, spacing: PopopxMetrics.space2XS) {
                        Image(systemName: "exclamationmark.triangle.fill")
                            .font(PopopxType.caption)
                        Text(DiscoverCopy.nodeFeedKeyChanged)
                            .font(PopopxType.caption)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    .foregroundStyle(PopopxPalette.dangerInk)
                }
                VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                    ForEach(items, id: \.id) { item in
                        row(item)
                    }
                }
                .padding(PopopxMetrics.spaceS)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
                .overlay(
                    RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard)
                        .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
                )
                .popopxCardElevation(colorScheme: colorScheme)
                Text(DiscoverCopy.nodeFeedFooter)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelHint)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .padding(.horizontal, PopopxMetrics.gutter)
        }
    }

    @ViewBuilder
    private func row(_ item: PopopxNodeFeedItem) -> some View {
        let content = VStack(alignment: .leading, spacing: 2) {
            Text(verbatim: item.title)
                .font(PopopxType.meta)
                .foregroundStyle(PopopxPalette.label)
                .fixedSize(horizontal: false, vertical: true)
            if !item.summary.isEmpty {
                Text(verbatim: item.summary)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .lineLimit(3)
                    .fixedSize(horizontal: false, vertical: true)
            }
            HStack(spacing: PopopxMetrics.space2XS) {
                Text(verbatim: item.sourceLabel.isEmpty ? item.source : item.sourceLabel)
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.meshInk)
                    .lineLimit(1)
                Text(verbatim: item.timestamp)
                    .font(PopopxType.metricSmall)
                    .foregroundStyle(PopopxPalette.labelHint)
                    .lineLimit(1)
            }
        }
        // Only a web address becomes a target. The producer states the reason (`PopopxNodeFeedItem.link`):
        // a local path on the Mac travels in the same field, and turning that into a tap would be this
        // app opening something the user never saw.
        if let url = URL(string: item.link), let scheme = url.scheme?.lowercased(),
           scheme == "https" || scheme == "http" {
            Link(destination: url) { content }
                .buttonStyle(PopopxPressButtonStyle(feedback: .light))
        } else {
            content
                .accessibilityElement(children: .combine)
        }
    }
}

// MARK: - Assistant entry

/// 「发现 → 我的私人助理」: the one door into the on-device assistant from outside a conversation.
///
/// It sits directly under the node banner rather than inside a shelf because it is not a service. The
/// ten shelf tiles are things the user pays credits to run on a Mac; this is a thing that runs on the
/// phone, reads the phone's own calendar, and costs nothing — putting it in a shelf would tell the user
/// it bills like the others.
///
/// A button, for the same reason the banner is one: the row's only job is to open the sheet, and a row
/// that only reports state would leave the settings inside it unreachable from here.
struct PopopxDiscoverAssistantEntry: View {
    @Environment(\.colorScheme) private var colorScheme
    @ObservedObject private var copilot: PopopxCopilotModel

    private let action: () -> Void

    @MainActor
    init(action: @escaping () -> Void) {
        _copilot = ObservedObject(wrappedValue: PopopxCopilotModel.shared)
        self.action = action
    }

    var body: some View {
        Button(action: action) {
            HStack(spacing: PopopxMetrics.spaceS) {
                Image(systemName: "sparkles")
                    .font(.title2)
                    .foregroundStyle(tint)
                    .frame(width: 38, height: 38)
                    .background(tint.opacity(0.12), in: .rect(cornerRadius: PopopxMetrics.radiusControl))

                VStack(alignment: .leading, spacing: 2) {
                    Text(PopopxCopilotCopy.entryTitle)
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                        .lineLimit(1)
                    Text(copilot.showsLiveIndicator ? PopopxCopilotCopy.liveIndicator : PopopxCopilotCopy.entrySubtitle)
                        .font(PopopxType.caption)
                        .foregroundStyle(copilot.showsLiveIndicator ? PopopxPalette.successInk : PopopxPalette.labelSecondary)
                        .lineLimit(2)
                        .fixedSize(horizontal: false, vertical: true)
                }

                Spacer(minLength: PopopxMetrics.spaceXS)

                Image(systemName: "chevron.forward")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(PopopxPalette.labelHint)
            }
            .padding(PopopxMetrics.spaceS)
            .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard)
                    .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
            )
            .popopxCardElevation(colorScheme: colorScheme)
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isButton)
        .padding(.horizontal, PopopxMetrics.gutter)
    }

    /// Green only while the real-time assist is genuinely on, which is the state the row would be lying
    /// about if it were a permanent brand color.
    private var tint: Color { copilot.showsLiveIndicator ? PopopxPalette.successInk : PopopxPalette.brand }
}

// MARK: - Official shelf

/// The three official entries pinned at the top of the plaza. Production builds carry the real
/// addresses; a build without them has `*.invalid` placeholders, and those rows answer with a
/// pending state instead of dialling the placeholder. When the encrypted service is still starting,
/// the shelf says so in one quiet line and leaves every entry tappable — the app's connect sheet
/// opens once the core is up.
struct PopopxDiscoverOfficialShelf: View {
    @Environment(\.colorScheme) private var colorScheme

    let serviceReady: Bool
    let onGuide: () -> Void
    let onTools: () -> Void
    let onChannel: () -> Void

    private enum LinkEntry: Hashable {
        case guide
        case channel
    }

    @State private var pendingLink: LinkEntry?

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            HStack(spacing: PopopxMetrics.spaceXS) {
                Text(DiscoverCopy.officialShelfTitle)
                    .font(PopopxType.sectionHeader)
                    .foregroundStyle(PopopxPalette.label)
                Text(DiscoverCopy.officialBadge)
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.brand)
                    .padding(.horizontal, PopopxMetrics.spaceXS)
                    .padding(.vertical, 2)
                    .background(PopopxPalette.brand.opacity(0.12), in: .capsule)
                Spacer(minLength: 0)
            }
            .padding(.horizontal, PopopxMetrics.gutter)

            VStack(spacing: PopopxMetrics.spaceXS) {
                row(symbol: "bubble.left.and.text.bubble.right",
                    title: DiscoverCopy.officialGuideTitle,
                    detail: DiscoverCopy.officialGuideDetail,
                    isPending: pendingLink == .guide,
                    action: { openLink(.guide, action: onGuide) })
                row(symbol: "wand.and.stars",
                    title: DiscoverCopy.officialToolsTitle,
                    detail: DiscoverCopy.officialToolsDetail,
                    isPending: false,
                    action: { if pendingLink == nil { onTools() } })
                row(symbol: "antenna.radiowaves.left.and.right",
                    title: DiscoverCopy.officialChannelTitle,
                    detail: DiscoverCopy.officialChannelDetail,
                    isPending: pendingLink == .channel,
                    action: { openLink(.channel, action: onChannel) })
            }
            .disabled(pendingLink != nil)

            if !serviceReady {
                Text(DiscoverCopy.officialNotReady)
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.labelHint)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, PopopxMetrics.gutter)
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("popopx.discover.officialShelf")
    }

    /// One connect flow at a time: a burst of taps would otherwise queue one flow per tap. The row
    /// stays busy until ContentView consumes the handoff (`appOpenUrl` clears) plus a short grace
    /// for the connect sheet to cover the shelf, so the second tap of a double-tap is always eaten.
    private func openLink(_ entry: LinkEntry, action: @escaping () -> Void) {
        guard pendingLink == nil,
              ChatModel.shared.appOpenUrl == nil,
              ChatModel.shared.appOpenUrlLater == nil else { return }
        withAnimation(.easeOut(duration: 0.15)) { pendingLink = entry }
        action()
        Task { @MainActor in
            for _ in 0..<160 {
                if ChatModel.shared.appOpenUrl == nil { break }
                try? await Task.sleep(nanoseconds: 50 * 1_000_000)
            }
            try? await Task.sleep(nanoseconds: 900 * 1_000_000)
            withAnimation(.easeIn(duration: 0.2)) { pendingLink = nil }
        }
    }

    private func row(symbol: String, title: String, detail: String, isPending: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: PopopxMetrics.spaceXS) {
                HStack(spacing: PopopxMetrics.spaceS) {
                    Image(systemName: symbol)
                        .font(PopopxType.body)
                        .foregroundStyle(PopopxPalette.brand)
                        .frame(width: 38, height: 38)
                        .background(PopopxPalette.brand.opacity(0.12), in: .rect(cornerRadius: PopopxMetrics.radiusControl))
                    VStack(alignment: .leading, spacing: 2) {
                        Text(title)
                            .font(PopopxType.emphasis)
                            .foregroundStyle(PopopxPalette.label)
                            .multilineTextAlignment(.leading)
                        Text(detail)
                            .font(PopopxType.caption)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                            .lineLimit(2)
                            .multilineTextAlignment(.leading)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    Spacer(minLength: PopopxMetrics.spaceXS)
                    if isPending {
                        ProgressView()
                            .controlSize(.small)
                            .tint(PopopxPalette.brand)
                    } else {
                        Image(systemName: "chevron.forward")
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(PopopxPalette.labelHint)
                    }
                }
                if isPending {
                    ProgressView()
                        .progressViewStyle(.linear)
                        .tint(PopopxPalette.brand)
                }
            }
            .padding(PopopxMetrics.spaceS)
            .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard)
                    .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
            )
            .popopxCardElevation(colorScheme: colorScheme)
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isButton)
        .padding(.horizontal, PopopxMetrics.gutter)
    }
}

// MARK: - Search

/// The search box, which is a control rather than a `.searchable` modifier on purpose:
/// `.searchable` on a tab that lives inside a `TabView` hands the field to the navigation
/// bar and pushes the bar's own title into the scroll area on compact widths, and this
/// screen's header carries the balance, which must not scroll away behind it.
struct PopopxDiscoverSearchField: View {
    @Binding var text: String
    var focused: FocusState<Bool>.Binding

    var body: some View {
        HStack(spacing: PopopxMetrics.spaceXS) {
            Image(systemName: "magnifyingglass")
                .font(.footnote.weight(.semibold))
                .foregroundStyle(PopopxPalette.labelHint)
            TextField(DiscoverCopy.searchPrompt, text: $text)
                .font(PopopxType.body)
                .foregroundStyle(PopopxPalette.label)
                .focused(focused)
                .textInputAutocapitalization(.never)
                .submitLabel(.search)
            if !text.isEmpty {
                Button {
                    text = ""
                } label: {
                    Image(systemName: "xmark.circle.fill")
                        .font(PopopxType.meta)
                        .foregroundStyle(PopopxPalette.labelHint.opacity(0.9))
                }
                .buttonStyle(.plain)
                .accessibilityLabel(DiscoverCopy.clearSearch)
            }
        }
        .padding(.horizontal, PopopxMetrics.spaceS)
        .frame(height: 38)
        .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
        .overlay(
            RoundedRectangle(cornerRadius: PopopxMetrics.radiusControl)
                .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
        )
        .padding(.horizontal, PopopxMetrics.gutter)
    }
}

// MARK: - Filter bar

/// One chip row: all, then the three shelves.
///
/// The counts come from `DiscoverSubscriptionManager.activeCountByFilter` — a shelf that holds
/// nothing is not the user's problem to discover, but a shelf that holds three running
/// services is worth showing a number on.
struct PopopxDiscoverFilterBar: View {
    @Binding var selection: PopopxDiscoverFilter
    let counts: [PopopxDiscoverFilter: Int]

    var body: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: PopopxMetrics.spaceXS) {
                ForEach(PopopxDiscoverFilter.allCases) { filter in
                    PopopxDiscoverFilterChip(
                        title: filter.title,
                        count: counts[filter],
                        selected: selection == filter
                    ) {
                        selection = filter
                    }
                }
            }
            .padding(.horizontal, PopopxMetrics.gutter)
        }
        .accessibilityElement(children: .contain)
        .accessibilityLabel(DiscoverCopy.filterBarLabel)
    }
}

struct PopopxDiscoverFilterChip: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    let title: String
    let count: Int?
    let selected: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: 4) {
                Text(title)
                    .font(PopopxType.meta)
                    .foregroundStyle(selected ? PopopxPalette.onBrand : PopopxPalette.labelSecondary)
                if let count {
                    Text("\(count)")
                        .font(PopopxType.metricSmall)
                        .foregroundStyle(selected ? PopopxPalette.onBrand.opacity(0.8) : PopopxPalette.labelHint)
                }
            }
            .padding(.horizontal, PopopxMetrics.spaceS)
            .frame(height: 30)
            .background(selected ? PopopxPalette.brand : PopopxPalette.card, in: .capsule)
            .overlay(Capsule().strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline))
        }
        .buttonStyle(PopopxPressButtonStyle(feedback: .rigid))
        .popopxAnimation(PopopxSpring.snappy, value: selected, reduceMotion: reduceMotion)
        .accessibilityAddTraits(selected ? .isSelected : [])
    }
}

// MARK: - Shelf

struct PopopxDiscoverShelfModel: Identifiable {
    let section: PopopxDiscoverSection
    let services: [PopopxNodeServiceId]

    var id: String { section.rawValue }
}

struct PopopxDiscoverShelf: View {
    let section: PopopxDiscoverSection
    let services: [PopopxNodeServiceId]
    let columns: [GridItem]
    let open: (PopopxNodeServiceId) -> Void

    @State private var data = DiscoverSubscriptionManager.shared

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
            HStack(spacing: PopopxMetrics.spaceXS) {
                Image(systemName: section.symbol)
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(PopopxPalette.labelSecondary)
                Text(section.title)
                    .font(PopopxType.sectionHeader)
                    .foregroundStyle(PopopxPalette.label)
                Spacer(minLength: 0)
            }
            .padding(.horizontal, PopopxMetrics.gutter)

            LazyVGrid(columns: columns, spacing: PopopxMetrics.spaceS) {
                ForEach(services) { service in
                    PopopxDiscoverServiceCard(service: service, status: data.status(for: service)) {
                        open(service)
                    }
                }
            }
            .padding(.horizontal, PopopxMetrics.gutter)
        }
    }
}

// MARK: - Service tile

struct PopopxDiscoverServiceCard: View {
    @Environment(\.colorScheme) private var colorScheme

    let service: PopopxNodeServiceId
    let status: PopopxDiscoverServiceStatus
    let open: () -> Void

    var body: some View {
        Button(action: open) {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                HStack(alignment: .top, spacing: PopopxMetrics.spaceXS) {
                    Image(systemName: service.symbol)
                        .font(PopopxType.body)
                        .foregroundStyle(PopopxPalette.brand)
                        .frame(width: 30, height: 30)
                        .background(PopopxPalette.brand.opacity(0.10), in: .rect(cornerRadius: PopopxMetrics.radiusChip))
                    Spacer(minLength: 0)
                    PopopxDiscoverStatusBadge(status: status)
                }

                Text(service.title)
                    .font(PopopxType.meta)
                    .foregroundStyle(PopopxPalette.label)
                    .lineLimit(2, reservesSpace: true)
                    .multilineTextAlignment(.leading)

                Text(service.tagline)
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .lineLimit(2, reservesSpace: true)
                    .multilineTextAlignment(.leading)

                HStack(spacing: 4) {
                    Text(service.cycleCost.priceLabel)
                        .font(PopopxType.metricSmall)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .lineLimit(2)
                        .multilineTextAlignment(.leading)
                    Spacer(minLength: 0)
                }

                HStack(spacing: 4) {
                    Image(systemName: "desktopcomputer")
                        .font(.system(size: 9, weight: .semibold))
                    Text(DiscoverCopy.edgeBadge)
                        .font(PopopxType.microTag)
                }
                .foregroundStyle(PopopxPalette.meshInk)
                .padding(.horizontal, 6)
                .padding(.vertical, 3)
                .background(PopopxPalette.mesh.opacity(0.12), in: .capsule)
            }
            .padding(PopopxMetrics.spaceS)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard)
                    .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
            )
            .popopxCardElevation(colorScheme: colorScheme)
        }
        .buttonStyle(PopopxPressButtonStyle(feedback: .light))
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isButton)
        .accessibilityHint(DiscoverCopy.openServiceHint)
    }
}

struct PopopxDiscoverStatusBadge: View {
    let status: PopopxDiscoverServiceStatus

    var body: some View {
        HStack(spacing: 3) {
            Circle()
                .fill(dotColor)
                .frame(width: 5, height: 5)
            Text(status.label)
                .font(PopopxType.microTag)
                .foregroundStyle(inkColor)
                .lineLimit(1)
                .layoutPriority(1)
        }
        .padding(.horizontal, 6)
        .padding(.vertical, 3)
        .background(fillColor.opacity(0.12), in: .capsule)
        .accessibilityElement(children: .combine)
        .accessibilityLabel(status.accessibilityLabel)
    }

    /// The three states that matter at a glance are "running", "needs something" and
    /// "nothing yet". Everything else the badge says in words, so the dot only ever carries
    /// those three meanings and never becomes a legend the user has to learn.
    private var tone: PopopxDiscoverBadgeTone {
        switch status {
        case .active, .metered: .running
        case .expiringToday: .warning
        case .awaitingBalance, .expired: .attention
        case .notActivated: .neutral
        }
    }

    private var dotColor: Color {
        switch tone {
        case .running: PopopxPalette.success
        case .warning: PopopxPalette.brand
        case .attention: PopopxPalette.danger
        case .neutral: PopopxPalette.labelHint
        }
    }

    private var inkColor: Color {
        switch tone {
        case .running: PopopxPalette.successInk
        case .warning: PopopxPalette.brand
        case .attention: PopopxPalette.dangerInk
        case .neutral: PopopxPalette.labelSecondary
        }
    }

    private var fillColor: Color {
        switch tone {
        case .running: PopopxPalette.success
        case .warning: PopopxPalette.brand
        case .attention: PopopxPalette.danger
        case .neutral: PopopxPalette.separator
        }
    }
}

// MARK: - Empty state

struct PopopxDiscoverEmptyState: View {
    let searching: Bool

    var body: some View {
        VStack(spacing: PopopxMetrics.spaceXS) {
            Image(systemName: searching ? "magnifyingglass" : "square.dashed")
                .font(.system(size: 26, weight: .light))
                .foregroundStyle(PopopxPalette.labelHint)
            Text(searching ? DiscoverCopy.noResultsTitle : DiscoverCopy.noResultsFilter)
                .font(PopopxType.meta)
                .foregroundStyle(PopopxPalette.label)
                .multilineTextAlignment(.center)
            Text(DiscoverCopy.noResultsHint)
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .multilineTextAlignment(.center)
        }
        .frame(maxWidth: .infinity)
        .padding(.horizontal, PopopxMetrics.spaceL)
        .accessibilityElement(children: .combine)
    }
}

// MARK: - Filter model

/// The plaza filter. `all` is a case rather than `nil` so that `Picker`, the count map and
/// the restored scroll position all speak one type.
enum PopopxDiscoverFilter: String, CaseIterable, Identifiable, Hashable, Sendable {
    case all
    case productivity
    case compute
    case sanctuary

    var id: String { rawValue }

    var title: String {
        switch self {
        case .all: DiscoverCopy.allFilter
        case .productivity: PopopxDiscoverSection.productivity.filterTitle
        case .compute: PopopxDiscoverSection.compute.filterTitle
        case .sanctuary: PopopxDiscoverSection.sanctuary.filterTitle
        }
    }

    func matches(_ section: PopopxDiscoverSection) -> Bool {
        switch self {
        case .all: true
        case .productivity: section == .productivity
        case .compute: section == .compute
        case .sanctuary: section == .sanctuary
        }
    }
}

enum PopopxDiscoverBadgeTone: Hashable {
    case running, warning, attention, neutral
}

// MARK: - Shared visuals

/// The node's own iconography, in one place, because the banner, the pairing sheet and the
/// service room all have to say "this runs on the Mac" with the same glyph.
enum PopopxMacNodeVisual {
    static let symbol = "desktopcomputer"
    static let bondedSymbol = "cable.connector"
    static let cameraSymbol = "qrcode.viewfinder"
}

extension PopopxNodeServiceId {
    /// Search matches the plaza name, the catalogue name the Mac itself prints, the one-line
    /// description and the service id. Matching `nodeDisplayName` is what lets a user who has
    /// already read a result card find the tile that produced it.
    func matchesSearch(_ query: String) -> Bool {
        let needle = query.lowercased()
        return title.lowercased().contains(needle)
            || nodeDisplayName.lowercased().contains(needle)
            || tagline.lowercased().contains(needle)
            || rawValue.lowercased().replacingOccurrences(of: "_", with: " ").contains(needle)
            || menuActions.contains { $0.title.lowercased().contains(needle) }
    }
}

extension DiscoverCopy {
    // The official shelf pinned above the money shelves. Production builds inject the real
    // addresses; the tracked fallback remains a guarded placeholder.
    static let officialShelfTitle = NSLocalizedString("Official picks", comment: "discover official shelf")
    static let officialBadge = NSLocalizedString("Official · Zero retention", comment: "discover official shelf badge")
    static let officialGuideTitle = NSLocalizedString("POPOPX Guide & Support", comment: "discover official shelf")
    static let officialGuideDetail = NSLocalizedString("Official support account: ask anything, answers in plain language.", comment: "discover official shelf")
    static let officialToolsTitle = NSLocalizedString("Private tools", comment: "discover official shelf")
    static let officialToolsDetail = NSLocalizedString("Clean tracking links and read the two-level privacy menu. Runs on this phone.", comment: "discover official shelf")
    static let officialChannelTitle = NSLocalizedString("Official safety & updates", comment: "discover official shelf")
    static let officialChannelDetail = NSLocalizedString("The read-only announcement channel: releases, incidents, security notes.", comment: "discover official shelf")
    static let officialNotReady = NSLocalizedString("The encrypted service is still starting; entries open as soon as it is ready.", comment: "discover official shelf")

    static let bannerReady = NSLocalizedString("Ready for the menu buttons below", comment: "discover banner")
    static let bannerNeedsChat = NSLocalizedString("Connected, but no chat is attached yet", comment: "discover banner")
    static let defaultNodeName = NSLocalizedString("Mac node", comment: "discover banner fallback name")
    static let clearSearch = NSLocalizedString("Clear search", comment: "discover search")
    static let filterBarLabel = NSLocalizedString("Filter services", comment: "discover filter bar")
    static let noResultsFilter = NSLocalizedString("No service in this shelf", comment: "discover empty shelf")
    static let openServiceHint = NSLocalizedString("Opens the service details", comment: "discover accessibility hint")
    // The setup guide ("how to install and use Mac Node"). The guide button copies this address,
    // which is also the download page the first step names.
    static let guideCardTitle = NSLocalizedString("Install and use Mac Node", comment: "discover setup guide card")
    static let guideCardSubtitle = NSLocalizedString(
        "Three steps: install the Mac app, create a one-time pairing credential, then scan to bond.",
        comment: "discover setup guide card"
    )
    static let guideChipTitle = NSLocalizedString("Usage guide", comment: "discover setup guide shortcut")
    static let guideEntryHint = NSLocalizedString("Opens the three-step Mac Node setup guide", comment: "discover setup guide accessibility hint")
    static let guideTitle = NSLocalizedString("Mac Node setup guide", comment: "discover setup guide sheet title")
    static let guideStepInstallTitle = NSLocalizedString("Install the Mac Node app", comment: "discover setup guide step 1")
    static let guideStepInstallDetail = NSLocalizedString(
        "Download the Mac Node desktop app from https://node.popopx.chat and install it.",
        comment: "discover setup guide step 1"
    )
    static let guideStepCredentialTitle = NSLocalizedString("Create a pairing credential", comment: "discover setup guide step 2")
    static let guideStepCredentialDetail = NSLocalizedString(
        "In the Mac app's local console, generate a one-time signed pairing credential.",
        comment: "discover setup guide step 2"
    )
    static let guideStepScanTitle = NSLocalizedString("Scan to pair", comment: "discover setup guide step 3")
    static let guideStepScanDetail = NSLocalizedString(
        "Scan the QR code with this phone, or paste the credential, to finish secure pairing.",
        comment: "discover setup guide step 3"
    )
    static let copySiteLink = NSLocalizedString("Copy site link", comment: "discover setup guide copy button")
    static let pairNow = NSLocalizedString("Pair now", comment: "discover setup guide primary button")
}

extension PopopxDiscoverServiceStatus {
    /// Spoken rather than visual: "Expiring today" and "Running · auto-renew" mean nothing to
    /// a VoiceOver reader as a coloured dot, and the dot is the only thing the badge adds.
    var accessibilityLabel: String {
        switch self {
        case .notActivated: NSLocalizedString("Not activated", comment: "discover badge spoken")
        case .active: NSLocalizedString("Running, auto-renew on", comment: "discover badge spoken")
        case .expiringToday: NSLocalizedString("Running, expires today", comment: "discover badge spoken")
        case .awaitingBalance: NSLocalizedString("Waiting for Compute Credits", comment: "discover badge spoken")
        case .expired: NSLocalizedString("Stopped", comment: "discover badge spoken")
        case .metered: NSLocalizedString("Charged per job", comment: "discover badge spoken")
        }
    }
}
