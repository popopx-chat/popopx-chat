//  PopopxChannelsView.swift
//
//  What the user actually sees of Channels:
//
//  * `PopopxChannelsDiscoverEntry` — the card in Discover's devices tier;
//  * `PopopxChannelsFeedView` — a full-screen vertical feed over every published video of the
//    accepted channel snapshot, TikTok-style paging on iOS 17 and a plain scroll below it;
//  * `PopopxChannelPlayerPage` — one video: the decrypted stream through
//    `PopopxChannelResourceLoader`, the locked / preparing / failed overlays, and the right
//    action rail (like, comment, tip, unlock).
//
//  `PopopxChannelPlaybackModel` owns the AVFoundation objects so the view stays declarative.
//  Playback only runs while a page is the active one: leaving a page pauses and clears the
//  loader's in-memory plaintext, and the next visit resumes from the verified cache.
//
//  ⚠️ Xcode project integration: hand-wired into the POPOPX (iOS) target, four insertions.

import AVFoundation
import Combine
import SwiftUI

// MARK: - Discover entry

struct PopopxChannelsDiscoverEntry: View {
    let onOpen: () -> Void
    @ObservedObject private var store = PopopxChannelsStore.shared

    var body: some View {
        let count = store.videos.count
        Button {
            PopopxHaptics.selection()
            onOpen()
        } label: {
            HStack(spacing: PopopxMetrics.spaceS) {
                Image(systemName: "play.rectangle.on.rectangle")
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.brand)
                    .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
                    .background(PopopxPalette.brand.opacity(0.10), in: .rect(cornerRadius: PopopxMetrics.radiusControl))
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 2) {
                    Text(ChannelsCopy.entryTitle)
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                    Text(ChannelsCopy.entrySubtitle)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .lineLimit(2)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: PopopxMetrics.spaceXS)
                HStack(spacing: PopopxMetrics.spaceXS) {
                    if count > 0 {
                        Text("\(count)")
                            .font(PopopxType.metricSmall)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                    }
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
        }
        .buttonStyle(PopopxPressButtonStyle())
        .accessibilityElement(children: .combine)
        .accessibilityLabel(ChannelsCopy.entryTitle)
        .accessibilityHint(ChannelsCopy.entrySubtitle)
        .onAppear { store.loadIfNeeded() }
    }
}

// MARK: - Discover channels directory

/// The Discover shelf under the entry card: a category filter row and one card per recommended
/// channel. Titles, descriptions and category labels are resolved against the current locale on
/// every render, so switching the system language refreshes the shelf without any cached state.
struct PopopxDiscoverChannelsSection: View {
    @Environment(\.locale) private var locale
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    let onOpenChannel: () -> Void
    @State private var selectedCategory: PopopxChannelCategory?

    var body: some View {
        let localeTag = locale.identifier
        let cards = PopopxChannelLocalCatalog.localizedCards(localeTag: localeTag, category: selectedCategory)
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            PopopxChannelsDiscoverEntry(onOpen: onOpenChannel)

            Text(ChannelsCopy.directoryTitle)
                .font(PopopxType.sectionHeader)
                .foregroundStyle(PopopxPalette.label)
                .padding(.horizontal, PopopxMetrics.gutter)
                .padding(.top, PopopxMetrics.spaceXS)
                .accessibilityAddTraits(.isHeader)

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: PopopxMetrics.spaceXS) {
                    PopopxDiscoverFilterChip(
                        title: ChannelsCopy.filterAll,
                        count: nil,
                        selected: selectedCategory == nil
                    ) {
                        select(nil)
                    }
                    ForEach(PopopxChannelCategory.allCases, id: \.self) { category in
                        PopopxDiscoverFilterChip(
                            title: popopxChannelCategoryLabel(category: category, localeTag: localeTag),
                            count: nil,
                            selected: selectedCategory == category
                        ) {
                            select(category)
                        }
                    }
                }
                .padding(.horizontal, PopopxMetrics.gutter)
            }

            if !cards.isEmpty {
                VStack(spacing: PopopxMetrics.spaceS) {
                    ForEach(cards) { card in
                        PopopxDiscoverChannelCard(card: card, action: onOpenChannel)
                    }
                }
                .padding(.horizontal, PopopxMetrics.gutter)
            }
        }
        .popopxAnimation(PopopxSpring.snappy, value: selectedCategory, reduceMotion: reduceMotion)
    }

    private func select(_ category: PopopxChannelCategory?) {
        guard selectedCategory != category else { return }
        PopopxHaptics.selection()
        selectedCategory = category
    }
}

struct PopopxDiscoverChannelCard: View {
    @Environment(\.colorScheme) private var colorScheme

    let card: PopopxChannelCardContent
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                Text(card.categoryLabel)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.brand)
                    .lineLimit(1)
                Text(card.title)
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                    .lineLimit(2)
                    .fixedSize(horizontal: false, vertical: true)
                Text(card.description)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .lineLimit(3)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .padding(PopopxMetrics.spaceM)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard)
                    .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
            )
            .popopxCardElevation(colorScheme: colorScheme)
        }
        .buttonStyle(PopopxPressButtonStyle())
        .accessibilityElement(children: .combine)
        .accessibilityLabel(card.title)
        .accessibilityHint(card.description)
        .accessibilityAddTraits(.isButton)
    }
}

// MARK: - Feed

struct PopopxChannelFeedItem: Identifiable, Equatable {
    let channelId: String
    let video: PopopxChannelVideo

    var id: String { video.id }
}

struct PopopxChannelsFeedView: View {
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var store = PopopxChannelsStore.shared
    @State private var showsSettings = false
    @State private var visibleID: String?

    private var items: [PopopxChannelFeedItem] {
        let channelId = store.channelId ?? store.channels?.nodeId ?? ""
        return store.videos.map { PopopxChannelFeedItem(channelId: channelId, video: $0) }
    }

    private var publicKey: String { store.channels?.publicKey ?? "" }

    var body: some View {
        ZStack(alignment: .top) {
            Color.black.ignoresSafeArea()
            if items.isEmpty {
                emptyState
            } else {
                pager
            }
            topBar
        }
        .preferredColorScheme(.dark)
        .onAppear { store.loadIfNeeded() }
        .task {
            store.loadIfNeeded()
            syncVisibleID(items)
        }
        .onChange(of: items) { _, updated in
            syncVisibleID(updated)
        }
        .sheet(isPresented: $showsSettings) {
            PopopxChannelsSettingsSheet()
        }
    }

    private func syncVisibleID(_ list: [PopopxChannelFeedItem]) {
        if let visibleID, list.contains(where: { $0.id == visibleID }) { return }
        visibleID = list.first?.id
    }

    private var emptyState: some View {
        VStack(spacing: PopopxMetrics.spaceS) {
            Image(systemName: "play.rectangle.on.rectangle")
                .font(.system(size: 40, weight: .regular))
                .foregroundStyle(.white.opacity(0.5))
                .accessibilityHidden(true)
            Text(ChannelsCopy.feedEmptyTitle)
                .font(PopopxType.sectionHeader)
                .foregroundStyle(.white)
            Text(ChannelsCopy.feedEmptyBody)
                .font(PopopxType.caption)
                .foregroundStyle(.white.opacity(0.7))
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(PopopxMetrics.spaceXL)
        .frame(maxWidth: 420)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private var topBar: some View {
        HStack(spacing: PopopxMetrics.spaceS) {
            Text(ChannelsCopy.entryTitle)
                .font(PopopxType.sectionHeader)
                .foregroundStyle(.white)
            Spacer()
            overlayButton(symbol: "gearshape", label: ChannelsCopy.settings) {
                showsSettings = true
            }
            overlayButton(symbol: "xmark", label: ChannelsCopy.close) {
                dismiss()
            }
        }
        .padding(.horizontal, PopopxMetrics.gutter)
        .padding(.top, PopopxMetrics.spaceXS)
        .background {
            LinearGradient(
                colors: [.black.opacity(0.55), .clear],
                startPoint: .top, endPoint: .bottom
            )
            .ignoresSafeArea(edges: .top)
            .allowsHitTesting(false)
        }
    }

    private func overlayButton(symbol: String, label: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: symbol)
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(.white)
                .frame(width: 36, height: 36)
                .background(.black.opacity(0.35), in: Circle())
        }
        .buttonStyle(PopopxPressButtonStyle())
        .accessibilityLabel(label)
    }

    @ViewBuilder private var pager: some View {
        if #available(iOS 17.0, *) {
            ScrollView(.vertical) {
                LazyVStack(spacing: 0) {
                    ForEach(items) { item in
                        PopopxChannelPlayerPage(
                            item: item, isActive: visibleID == item.id, publicKey: publicKey
                        )
                        .containerRelativeFrame(.vertical)
                    }
                }
                .scrollTargetLayout()
            }
            .scrollTargetBehavior(.paging)
            .scrollPosition(id: $visibleID)
            .scrollIndicators(.hidden)
            .ignoresSafeArea()
        } else {
            GeometryReader { proxy in
                ScrollView(.vertical) {
                    LazyVStack(spacing: 0) {
                        ForEach(items) { item in
                            PopopxChannelPlayerPage(item: item, isActive: true, publicKey: publicKey)
                                .frame(width: proxy.size.width, height: proxy.size.height)
                        }
                    }
                }
                .scrollIndicators(.hidden)
            }
            .ignoresSafeArea()
        }
    }
}

// MARK: - Playback model

@MainActor
final class PopopxChannelPlaybackModel: ObservableObject {
    enum Phase: Equatable {
        case idle
        case preparing
        case playing
        case failed(String)
    }

    @Published private(set) var phase: Phase = .idle
    @Published private(set) var player: AVPlayer?

    private var video: PopopxChannelVideo
    private var publicKey: String
    private var loader: PopopxChannelResourceLoader?
    private var item: AVPlayerItem?
    private var statusObserver: AnyCancellable?
    private var loopObserver: AnyCancellable?
    private var active = false

    init(video: PopopxChannelVideo, publicKey: String) {
        self.video = video
        self.publicKey = publicKey
    }

    func activate(video: PopopxChannelVideo, publicKey: String) {
        if video != self.video || publicKey != self.publicKey {
            self.video = video
            self.publicKey = publicKey
            teardown()
        }
        guard !video.locked else {
            teardown()
            return
        }
        if let item, item.status == .failed {
            teardown()
        }
        active = true
        if player == nil {
            build()
        }
        if case .failed = phase { return }
        if phase == .idle { phase = .preparing }
        player?.play()
    }

    func pause() {
        player?.pause()
    }

    func resume() {
        active = true
        if player == nil {
            activate(video: video, publicKey: publicKey)
        } else {
            player?.play()
        }
    }

    func deactivate() {
        active = false
        player?.pause()
        loader?.cancelAll()
    }

    func teardown() {
        active = false
        statusObserver = nil
        loopObserver = nil
        player?.pause()
        loader?.cancelAll()
        player = nil
        item = nil
        loader = nil
        phase = .idle
    }

    func retry() {
        teardown()
        activate(video: video, publicKey: publicKey)
    }

    private func build() {
        guard let key = PopopxChannelsWire.keyBytes(publicKey) else {
            phase = .failed(ChannelsCopy.playbackKeyMissing)
            return
        }
        let loader = PopopxChannelResourceLoader(video: video, nodeKey: key) { [weak self] refusal in
            Task { @MainActor in self?.fail(refusal) }
        }
        let asset = AVURLAsset(url: PopopxChannelResourceLoader.streamURL)
        asset.resourceLoader.setDelegate(loader, queue: loader.queue)
        let item = AVPlayerItem(asset: asset)
        let player = AVPlayer(playerItem: item)
        player.isMuted = true
        player.actionAtItemEnd = .none

        statusObserver = item.publisher(for: \.status)
            .receive(on: RunLoop.main)
            .sink { [weak self] status in
                Task { @MainActor in self?.handleStatus(status) }
            }
        loopObserver = NotificationCenter.default.publisher(for: .AVPlayerItemDidPlayToEndTime, object: item)
            .receive(on: RunLoop.main)
            .sink { [weak self] _ in
                Task { @MainActor in
                    guard let self, let player = self.player else { return }
                    player.seek(to: .zero, toleranceBefore: .zero, toleranceAfter: .zero)
                    player.play()
                }
            }

        self.loader = loader
        self.item = item
        self.player = player
    }

    private func handleStatus(_ status: AVPlayerItem.Status) {
        switch status {
        case .readyToPlay:
            if phase == .idle || phase == .preparing {
                phase = .playing
            }
            if active { player?.play() }
        case .failed:
            guard active else { return }
            if case .failed = phase { return }
            let message = item?.error?.localizedDescription ?? ChannelsCopy.playbackFetchFailed
            phase = .failed(message)
        default:
            break
        }
    }

    private func fail(_ refusal: PopopxShardRefusal) {
        if case .failed = phase { return }
        let message: String
        switch refusal {
        case .key: message = ChannelsCopy.playbackKeyMissing
        case .decrypt: message = ChannelsCopy.playbackDecryptFailed
        case .size, .digest, .signature: message = ChannelsCopy.playbackFetchFailed
        }
        phase = .failed(message)
        loader?.cancelAll()
    }
}

// MARK: - Player page

struct PopopxChannelPlayerPage: View {
    @Environment(\.locale) private var locale

    let item: PopopxChannelFeedItem
    let isActive: Bool
    let publicKey: String

    @ObservedObject private var store = PopopxChannelsStore.shared
    @StateObject private var playback: PopopxChannelPlaybackModel
    @State private var userPaused = false
    @State private var showsUnlock = false
    @State private var showsComment = false
    @State private var showsTip = false

    init(item: PopopxChannelFeedItem, isActive: Bool, publicKey: String) {
        self.item = item
        self.isActive = isActive
        self.publicKey = publicKey
        _playback = StateObject(
            wrappedValue: PopopxChannelPlaybackModel(video: item.video, publicKey: publicKey)
        )
    }

    private var video: PopopxChannelVideo { item.video }
    private var unlocked: Bool { !video.locked }
    private var liked: Bool { store.isLiked(video.id) }
    private var localizedTitle: String {
        popopxChannelLocalizedTitle(
            channelId: item.channelId,
            fallbackTitle: video.title,
            localeTag: locale.identifier
        )
    }

    var body: some View {
        ZStack {
            Color.black
            if unlocked, let player = playback.player {
                PopopxChannelVideoSurface(player: player)
                    .onTapGesture(perform: togglePlayback)
            }
            if unlocked {
                bottomOverlay
                statusOverlays
            } else {
                lockedOverlay
                VStack {
                    Spacer()
                    HStack {
                        Spacer()
                        actionRail
                            .padding(.trailing, PopopxMetrics.gutter)
                            .padding(.bottom, PopopxMetrics.spaceXL)
                    }
                }
            }
        }
        .readyForChannelPage()
        .onAppear {
            store.loadIfNeeded()
            if isActive { activate() }
        }
        .onDisappear { playback.deactivate() }
        .onChange(of: isActive) { _, active in
            if active {
                activate()
            } else {
                playback.deactivate()
            }
        }
        .onChange(of: item.video) { _, updated in
            userPaused = false
            if isActive {
                playback.activate(video: updated, publicKey: publicKey)
            } else {
                playback.teardown()
            }
        }
        .onChange(of: publicKey) { _, updated in
            if isActive {
                playback.activate(video: video, publicKey: updated)
            }
        }
        .sheet(isPresented: $showsUnlock) {
            PopopxChannelsUnlockSheet(channelId: item.channelId)
        }
        .sheet(isPresented: $showsComment) {
            PopopxChannelsCommentSheet(video: video)
        }
        .sheet(isPresented: $showsTip) {
            PopopxChannelsTipSheet(video: video)
        }
    }

    private func activate() {
        guard isActive else { return }
        store.loadIfNeeded()
        playback.activate(video: video, publicKey: publicKey)
    }

    private func togglePlayback() {
        if userPaused {
            playback.resume()
            userPaused = false
        } else {
            playback.pause()
            userPaused = true
        }
    }

    // MARK: Overlays

    private var lockedOverlay: some View {
        VStack(spacing: PopopxMetrics.spaceS) {
            Image(systemName: "lock.fill")
                .font(.system(size: 32, weight: .semibold))
                .accessibilityHidden(true)
            Text(ChannelsCopy.lockedTitle)
                .font(PopopxType.sectionHeader)
            Text(ChannelsCopy.lockedBody)
                .font(PopopxType.caption)
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
            if let active = store.activeSubscription(channelId: item.channelId) {
                Text(ChannelsCopy.unlockActiveUntil(channelsDateText(active.expiresAtMs)))
                    .font(PopopxType.caption)
                    .foregroundStyle(.white.opacity(0.8))
                    .multilineTextAlignment(.center)
            }
            PopopxButton(ChannelsCopy.unlock, systemImage: "lock.open", fullWidth: false) {
                showsUnlock = true
            }
            .padding(.top, PopopxMetrics.space2XS)
        }
        .foregroundStyle(.white)
        .padding(PopopxMetrics.spaceL)
        .frame(maxWidth: 340)
        .background(.black.opacity(0.6), in: .rect(cornerRadius: PopopxMetrics.radiusCard))
        .padding(PopopxMetrics.gutter)
    }

    @ViewBuilder private var statusOverlays: some View {
        switch playback.phase {
        case .preparing:
            VStack(spacing: PopopxMetrics.spaceXS) {
                ProgressView()
                    .tint(.white)
                Text(ChannelsCopy.downloadProgress)
                    .font(PopopxType.caption)
                    .foregroundStyle(.white)
            }
            .padding(PopopxMetrics.spaceM)
            .background(.black.opacity(0.45), in: .rect(cornerRadius: PopopxMetrics.radiusControl))
        case .playing:
            if userPaused {
                Image(systemName: "play.fill")
                    .font(.system(size: 44, weight: .semibold))
                    .foregroundStyle(.white.opacity(0.85))
                    .accessibilityHidden(true)
            }
        case let .failed(message):
            VStack(spacing: PopopxMetrics.spaceS) {
                Text(message)
                    .font(PopopxType.caption)
                    .foregroundStyle(.white)
                    .multilineTextAlignment(.center)
                    .fixedSize(horizontal: false, vertical: true)
                PopopxButton(
                    ChannelsCopy.retry,
                    systemImage: "arrow.clockwise",
                    role: .secondary,
                    fullWidth: false
                ) {
                    userPaused = false
                    playback.retry()
                }
            }
            .padding(PopopxMetrics.spaceL)
            .frame(maxWidth: 340)
            .background(.black.opacity(0.65), in: .rect(cornerRadius: PopopxMetrics.radiusCard))
            .padding(PopopxMetrics.gutter)
        case .idle:
            EmptyView()
        }
    }

    private var bottomOverlay: some View {
        VStack {
            Spacer()
            HStack(alignment: .bottom, spacing: PopopxMetrics.spaceS) {
                VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                    Text(localizedTitle)
                        .font(PopopxType.sectionHeader)
                        .foregroundStyle(.white)
                        .lineLimit(2)
                        .accessibilityAddTraits(.isHeader)
                    Text(creatorLine)
                        .font(PopopxType.caption)
                        .foregroundStyle(.white.opacity(0.75))
                }
                .padding(.leading, PopopxMetrics.gutter)
                Spacer(minLength: PopopxMetrics.spaceS)
                actionRail
                    .padding(.trailing, PopopxMetrics.gutter)
            }
            .padding(.bottom, PopopxMetrics.spaceL)
        }
        .background {
            LinearGradient(
                colors: [.clear, .black.opacity(0.55)],
                startPoint: .top, endPoint: .bottom
            )
            .allowsHitTesting(false)
        }
    }

    private var creatorLine: String {
        let seconds = video.durationSeconds
        guard seconds > 0 else { return video.creator }
        let duration = String(format: "%d:%02d", seconds / 60, seconds % 60)
        return "\(video.creator) · \(duration)"
    }

    private var actionRail: some View {
        VStack(spacing: PopopxMetrics.spaceM) {
            railButton(
                symbol: liked ? "heart.fill" : "heart",
                label: liked ? ChannelsCopy.liked : ChannelsCopy.like
            ) {
                PopopxHaptics.selection()
                store.toggleLike(video.id)
            }
            railButton(symbol: "bubble.left", label: ChannelsCopy.comment) {
                showsComment = true
            }
            railButton(symbol: "dollarsign.circle", label: ChannelsCopy.tip) {
                showsTip = true
            }
            if !unlocked {
                railButton(symbol: "lock.open", label: ChannelsCopy.unlock) {
                    showsUnlock = true
                }
            }
        }
        .padding(.bottom, PopopxMetrics.spaceL)
    }

    private func railButton(symbol: String, label: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: symbol)
                .font(.title3.weight(.semibold))
                .foregroundStyle(.white)
                .frame(width: PopopxMetrics.minHitTarget, height: PopopxMetrics.minHitTarget)
                .background(.black.opacity(0.35), in: Circle())
        }
        .buttonStyle(PopopxPressButtonStyle())
        .accessibilityLabel(label)
    }
}

private func channelsDateText(_ milliseconds: Int64) -> String {
    Date(timeIntervalSince1970: Double(milliseconds) / 1_000)
        .formatted(date: .abbreviated, time: .omitted)
}

// MARK: - Video surface

private struct PopopxChannelVideoSurface: UIViewRepresentable {
    let player: AVPlayer

    func makeUIView(context: Context) -> PopopxPlayerLayerView {
        let view = PopopxPlayerLayerView()
        view.playerLayer.videoGravity = .resizeAspect
        view.playerLayer.player = player
        view.backgroundColor = .black
        return view
    }

    func updateUIView(_ uiView: PopopxPlayerLayerView, context: Context) {
        if uiView.playerLayer.player !== player {
            uiView.playerLayer.player = player
        }
    }
}

final class PopopxPlayerLayerView: UIView {
    override class var layerClass: AnyClass { AVPlayerLayer.self }
    var playerLayer: AVPlayerLayer { layer as! AVPlayerLayer }
}

// MARK: - Small conveniences

private extension View {
    /// Pages sit edge to edge; the modifier keeps that intent in one place for both pager
    /// branches so a future layout change cannot forget one of them.
    func readyForChannelPage() -> some View {
        frame(maxWidth: .infinity, maxHeight: .infinity)
            .clipped()
    }
}
