//  PopopxChannelsView.swift
//
//  What the user actually sees of Channels:
//
//  * `PopopxChannelsDiscoverEntry` — the card in Discover's devices tier;
//  * `PopopxChannelsFeedView` — a full-screen vertical feed over every published video of every
//    accepted channel, TikTok-style paging on iOS 17 and a plain scroll below it;
//  * `PopopxChannelPlayerPage` — one video: the decrypted stream through
//    `PopopxChannelResourceLoader`, the locked/awaiting-key/downloading overlays, and the right
//    action rail (like, comment, tip) plus the unlock entry.
//
//  `PopopxChannelPlaybackModel` owns the AVFoundation objects so the view stays declarative.
//  Playback only exists while a page is the active one: leaving a page pauses and stops the
//  spool, which is resumable and picks up at the last completed fragment.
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
        Button {
            PopopxHaptics.selection()
            onOpen()
        } label: {
            HStack(spacing: PopopxMetrics.spaceS) {
                Image(systemName: "play.rectangle.on.rectangle")
                    .font(.system(size: 17, weight: .semibold))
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
                    if store.channelCount > 0 {
                        Text("\(store.channelCount)")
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

// MARK: - Feed

struct PopopxChannelFeedItem: Identifiable, Equatable {
    let record: PopopxChannelRecord
    let video: PopopxChannelVideo

    var id: String { "\(record.channelId)/\(video.videoId)" }
}

struct PopopxChannelsFeedView: View {
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var store = PopopxChannelsStore.shared
    @State private var showsSettings = false
    @State private var visibleID: String?

    private var items: [PopopxChannelFeedItem] {
        store.allVideos.map { PopopxChannelFeedItem(record: $0.record, video: $0.video) }
    }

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
            if visibleID == nil { visibleID = items.first?.id }
        }
        .sheet(isPresented: $showsSettings) {
            PopopxChannelsSettingsSheet()
        }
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
                .font(.system(size: 15, weight: .semibold))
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
                        PopopxChannelPlayerPage(item: item, isActive: visibleID == item.id)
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
            // Below iOS 17 there is no paging behaviour; a plain lazy scroll keeps memory
            // bounded and pages play only while their `onAppear` window holds.
            GeometryReader { proxy in
                ScrollView(.vertical) {
                    LazyVStack(spacing: 0) {
                        ForEach(items) { item in
                            PopopxChannelPlayerPage(item: item, isActive: true)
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
        case awaitingKey
        case downloading
        case ready
        case failed(String)
    }

    @Published private(set) var phase: Phase = .idle
    @Published private(set) var completedFragments = 0
    @Published private(set) var player: AVPlayer?

    let totalFragments: Int
    private let channelId: String
    private let video: PopopxChannelVideo
    private var spool: PopopxChannelSpool?
    private var loader: PopopxChannelResourceLoader?
    private var spoolObserver: AnyCancellable?

    init(channelId: String, video: PopopxChannelVideo) {
        self.channelId = channelId
        self.video = video
        self.totalFragments = max(1, video.fragmentCount)
    }

    /// Builds the player once and resumes. Repeated calls (page re-entry, key arrival) only
    /// restart a stopped spool or resume playback.
    func activate(record: PopopxChannelRecord, store: PopopxChannelsStore) {
        if let spool {
            spool.start()
            player?.play()
            return
        }
        guard let key = store.contentKey(channelId: channelId, epoch: video.epoch) else {
            phase = .awaitingKey
            return
        }
        guard let assetURL = PopopxChannelResourceLoader.assetURL(
            channelId: channelId, videoId: video.videoId
        ) else { return }

        let grantToken = store.grant(channelId: channelId)
            .flatMap { (try? JSONEncoder().encode($0))?.popopxBase64URL }
        let spool = PopopxChannelSpool(
            channelId: channelId,
            video: video,
            key: key,
            sources: PopopxChannelSources.baseURLs(manifest: record.manifest),
            grantToken: grantToken
        )
        let loader = PopopxChannelResourceLoader(
            plainURL: spool.plainURL,
            plainBytes: video.plainBytes,
            initialAvailable: spool.availablePlainBytes
        )
        let asset = AVURLAsset(url: assetURL)
        asset.resourceLoader.setDelegate(loader, queue: DispatchQueue(label: "popopx.channels.playback"))
        let player = AVPlayer(playerItem: AVPlayerItem(asset: asset))
        player.actionAtItemEnd = .pause

        spool.onAppend = { [weak loader] bytes in loader?.noteAvailable(bytes) }
        spoolObserver = spool.objectWillChange.sink { [weak self] _ in
            Task { @MainActor [weak self] in self?.syncFromSpool() }
        }
        self.spool = spool
        self.loader = loader
        self.player = player
        phase = .downloading
        spool.start()
        player.play()
    }

    private func syncFromSpool() {
        guard let spool else { return }
        completedFragments = spool.completedFragments
        switch spool.phase {
        case .idle:
            if case .failed = phase { /* keep the failure on screen */ } else { phase = .idle }
        case .locked:
            phase = .awaitingKey
        case .downloading:
            phase = .downloading
        case .ready:
            phase = .ready
        case let .failed(message):
            phase = .failed(message)
            loader?.noteFailure(PopopxChannelsError.downloadAborted)
        }
    }

    func pause() {
        player?.pause()
    }

    func resume() {
        player?.play()
    }

    func deactivate() {
        player?.pause()
        spool?.stop()
    }

    /// Drops everything for a retry; `activate` builds a fresh player afterwards.
    func teardown() {
        spoolObserver = nil
        spool?.onAppend = nil
        spool?.stop()
        player?.pause()
        loader?.detach()
        spool = nil
        loader = nil
        player = nil
        completedFragments = 0
        phase = .idle
    }
}

// MARK: - Player page

struct PopopxChannelPlayerPage: View {
    let item: PopopxChannelFeedItem
    let isActive: Bool

    @ObservedObject private var store = PopopxChannelsStore.shared
    @StateObject private var playback: PopopxChannelPlaybackModel
    @State private var userPaused = false
    @State private var showsUnlock = false
    @State private var showsComment = false
    @State private var showsTip = false

    init(item: PopopxChannelFeedItem, isActive: Bool) {
        self.item = item
        self.isActive = isActive
        _playback = StateObject(
            wrappedValue: PopopxChannelPlaybackModel(channelId: item.record.channelId, video: item.video)
        )
    }

    private var channelId: String { item.record.channelId }
    private var unlocked: Bool { store.isUnlocked(channelId: channelId) }
    private var liked: Bool { store.isLiked(channelId: channelId, videoId: item.video.videoId) }

    var body: some View {
        ZStack {
            Color.black
            if let player = playback.player, unlocked {
                PopopxChannelVideoSurface(player: player)
                    .onTapGesture(perform: togglePlayback)
            }
            if unlocked {
                bottomOverlay
                statusOverlays
            } else {
                lockedOverlay
            }
        }
        .readyForChannelPage()
        .onAppear { if isActive { activate() } }
        .onDisappear { playback.deactivate() }
        .onChange(of: isActive) { _, active in
            if active { activate() } else { playback.deactivate() }
        }
        .onChange(of: store.keyRevision) { _, _ in activate() }
        .sheet(isPresented: $showsUnlock) {
            PopopxChannelsUnlockSheet(channelId: channelId)
        }
        .sheet(isPresented: $showsComment) {
            PopopxChannelsCommentSheet(item: item)
        }
        .sheet(isPresented: $showsTip) {
            PopopxChannelsTipSheet(item: item)
        }
    }

    private func activate() {
        guard isActive else { return }
        store.loadIfNeeded()
        guard unlocked, let record = store.record(channelId: channelId) else { return }
        playback.activate(record: record, store: store)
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
        case .downloading:
            if playback.completedFragments == 0 {
                VStack(spacing: PopopxMetrics.spaceXS) {
                    ProgressView()
                        .tint(.white)
                    Text(ChannelsCopy.downloadProgress)
                        .font(PopopxType.caption)
                        .foregroundStyle(.white)
                }
            }
        case .awaitingKey:
            lockedOverlay
        case let .failed(message):
            VStack(spacing: PopopxMetrics.spaceS) {
                Text(ChannelsCopy.downloadFailed)
                    .font(PopopxType.caption)
                    .foregroundStyle(.white)
                    .multilineTextAlignment(.center)
                Text(message)
                    .font(PopopxType.metricSmall)
                    .foregroundStyle(.white.opacity(0.6))
                    .multilineTextAlignment(.center)
                    .lineLimit(3)
                PopopxButton(ChannelsCopy.retry, systemImage: "arrow.clockwise", role: .secondary, fullWidth: false) {
                    playback.teardown()
                    activate()
                }
            }
            .padding(PopopxMetrics.spaceL)
            .frame(maxWidth: 340)
            .background(.black.opacity(0.65), in: .rect(cornerRadius: PopopxMetrics.radiusCard))
            .padding(PopopxMetrics.gutter)
        case .idle, .ready:
            if userPaused, unlocked {
                Image(systemName: "play.fill")
                    .font(.system(size: 44, weight: .semibold))
                    .foregroundStyle(.white.opacity(0.85))
                    .accessibilityHidden(true)
            }
        }
    }

    private var bottomOverlay: some View {
        VStack {
            Spacer()
            HStack(alignment: .bottom, spacing: PopopxMetrics.spaceS) {
                VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                    Text(item.video.title)
                        .font(PopopxType.sectionHeader)
                        .foregroundStyle(.white)
                        .lineLimit(2)
                        .accessibilityAddTraits(.isHeader)
                    Text(item.record.manifest.body.creatorName)
                        .font(PopopxType.caption)
                        .foregroundStyle(.white.opacity(0.75))
                    if playback.phase == .downloading {
                        Text("\(playback.completedFragments) / \(playback.totalFragments)")
                            .font(PopopxType.metricSmall)
                            .foregroundStyle(.white.opacity(0.7))
                    }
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

    private var actionRail: some View {
        VStack(spacing: PopopxMetrics.spaceM) {
            railButton(
                symbol: liked ? "heart.fill" : "heart",
                label: liked ? ChannelsCopy.liked : ChannelsCopy.like
            ) {
                let target = !liked
                PopopxHaptics.selection()
                Task {
                    _ = await PopopxChannelsInbox.shared.sendLike(
                        channelId: channelId, videoId: item.video.videoId, liked: target
                    )
                }
            }
            railButton(symbol: "bubble.left", label: ChannelsCopy.comment) {
                showsComment = true
            }
            railButton(symbol: "dollarsign.circle", label: ChannelsCopy.tip) {
                showsTip = true
            }
            if item.record.manifest.body.paid, !unlocked {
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
                .font(.system(size: 20, weight: .semibold))
                .foregroundStyle(.white)
                .frame(width: PopopxMetrics.minHitTarget, height: PopopxMetrics.minHitTarget)
                .background(.black.opacity(0.35), in: Circle())
        }
        .buttonStyle(PopopxPressButtonStyle())
        .accessibilityLabel(label)
    }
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
