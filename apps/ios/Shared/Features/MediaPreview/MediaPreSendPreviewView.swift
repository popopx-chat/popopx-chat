//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
// Full-screen pre-send media preview with multi-select, thumbnails, 原图 switch and editor entry.
//

import AVKit
import SwiftUI

struct MediaPreSendPreviewView: View {
    @State private var previewItems: [PopopxMediaPreviewItem]
    @State private var currentIndex: Int = 0
    @State private var fullImage: Bool
    @State private var showEditor = false
    @State private var editorIndex = 0
    @State private var isPreparingSend = false
    @State private var showPreparingError = false

    let onCancel: () -> Void
    let onSend: ([PopopxPreparedSendMedia]) -> Void

    init(
        items: [PopopxMediaPreviewItem],
        fullImage: Bool = false,
        onCancel: @escaping () -> Void,
        onSend: @escaping ([PopopxPreparedSendMedia]) -> Void
    ) {
        _previewItems = State(initialValue: items)
        _fullImage = State(initialValue: fullImage)
        self.onCancel = onCancel
        self.onSend = onSend
    }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            VStack(spacing: 0) {
                topBar
                previewPager
                bottomBar
            }
            if isPreparingSend {
                preparingOverlay
            }
        }
        .preferredColorScheme(.dark)
        .statusBarHidden(true)
        .fullScreenCover(isPresented: $showEditor) {
            if previewItems.indices.contains(editorIndex) {
                MediaLightweightEditorView(
                    item: previewItems[editorIndex],
                    fullImage: $fullImage,
                    onCancel: { showEditor = false },
                    onDone: { result in
                        applyEditorResult(result, at: editorIndex)
                        showEditor = false
                    }
                )
            }
        }
        .alert("Unable to prepare media. Please try again.", isPresented: $showPreparingError) {
            Button("OK", role: .cancel) {}
        }
    }

    // MARK: Sections

    private var topBar: some View {
        HStack(spacing: 12) {
            Button(action: popopxCancel) {
                Image(systemName: "chevron.left")
                    .font(.system(size: 18, weight: .semibold))
                    .foregroundStyle(.white)
                    .frame(width: 44, height: 44)
                    .contentShape(Rectangle())
            }
            .accessibilityLabel(Text(NSLocalizedString("Back", comment: "media preview")))
            .accessibilityIdentifier("popopx.mediaPreview.back")

            Spacer()

            Text(verbatim: "\(min(currentIndex + 1, previewItems.count))/\(previewItems.count)")
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(.white)
                .accessibilityIdentifier("popopx.mediaPreview.index")

            Spacer()

            if previewItems.indices.contains(currentIndex) {
                let selected = previewItems[currentIndex].isSelected
                Button {
                    previewItems[currentIndex].isSelected.toggle()
                } label: {
                    Image(systemName: selected ? "checkmark.circle.fill" : "circle")
                        .font(.system(size: 22, weight: .semibold))
                        .foregroundStyle(selected ? PopopxPalette.success : .white.opacity(0.9))
                        .frame(width: 44, height: 44)
                        .contentShape(Rectangle())
                }
                .accessibilityLabel(Text(NSLocalizedString("Select", comment: "media preview")))
                .accessibilityIdentifier("popopx.mediaPreview.selectToggle")
            }
        }
        .padding(.horizontal, 8)
        .padding(.top, 4)
    }

    private var previewPager: some View {
        TabView(selection: $currentIndex) {
            ForEach(Array(previewItems.enumerated()), id: \.element.id) { index, item in
                previewPage(item: item, index: index)
                    .tag(index)
            }
        }
        .tabViewStyle(.page(indexDisplayMode: .never))
        .background(Color.black)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    @ViewBuilder
    private func previewPage(item: PopopxMediaPreviewItem, index: Int) -> some View {
        ZStack(alignment: .topLeading) {
            if item.isVideo, let url = item.displayVideoURL {
                PopopxPreviewVideoPage(url: url)
            } else if let image = item.displayImage {
                PopopxPreviewImagePage(image: image)
            } else {
                Color.black
            }
            if item.isLivePhoto {
                Button {
                    guard previewItems.indices.contains(index) else { return }
                    previewItems[index].livePhotoEnabled.toggle()
                } label: {
                    HStack(spacing: 5) {
                        Text("Live")
                            .font(.system(size: 12, weight: .semibold))
                        Circle()
                            .fill(previewItems.indices.contains(index) && previewItems[index].livePhotoEnabled
                                  ? PopopxPalette.success
                                  : Color.white.opacity(0.45))
                            .frame(width: 7, height: 7)
                    }
                    .foregroundStyle(.white)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 6)
                    .background(.ultraThinMaterial, in: Capsule())
                }
                .padding(.top, 12)
                .padding(.leading, 16)
                .accessibilityIdentifier("popopx.mediaPreview.liveToggle")
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Color.black)
    }

    private var bottomBar: some View {
        VStack(spacing: 12) {
            thumbnailStrip
            controlRow
        }
        .padding(.top, 10)
        .padding(.bottom, 6)
        .background(Color.black.opacity(0.94))
    }

    private var thumbnailStrip: some View {
        ScrollViewReader { proxy in
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(Array(previewItems.enumerated()), id: \.element.id) { index, item in
                        Button {
                            currentIndex = index
                        } label: {
                            ZStack(alignment: .topTrailing) {
                                Image(uiImage: item.thumbnailImage)
                                    .resizable()
                                    .scaledToFill()
                                    .frame(width: 58, height: 58)
                                    .clipped()
                                    .clipShape(RoundedRectangle(cornerRadius: 7))
                                if item.isVideo {
                                    Text(verbatim: popopxDurationLabel(item.displayVideoDuration))
                                        .font(.system(size: 9, weight: .semibold))
                                        .foregroundStyle(.white)
                                        .padding(.horizontal, 4)
                                        .padding(.vertical, 2)
                                        .background(Color.black.opacity(0.55), in: Capsule())
                                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomLeading)
                                        .padding(4)
                                }
                                Image(systemName: item.isSelected ? "checkmark.circle.fill" : "circle")
                                    .font(.system(size: 15, weight: .bold))
                                    .foregroundStyle(item.isSelected ? PopopxPalette.success : .white.opacity(0.85))
                                    .background(Circle().fill(Color.black.opacity(item.isSelected ? 0.35 : 0.2)))
                                    .padding(3)
                                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topTrailing)
                            }
                            .frame(width: 58, height: 58)
                            .overlay(
                                RoundedRectangle(cornerRadius: 7)
                                    .stroke(
                                        item.isSelected ? PopopxPalette.success : Color.white.opacity(0.2),
                                        lineWidth: index == currentIndex ? 3 : (item.isSelected ? 2 : 1)
                                    )
                            )
                            .opacity(item.isSelected ? 1 : 0.55)
                        }
                        .buttonStyle(.plain)
                        .id(index)
                        .accessibilityIdentifier("popopx.mediaPreview.thumbnail.\(index)")
                    }
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 2)
            }
            .onChange(of: currentIndex) { _, newIndex in
                withAnimation(.easeInOut(duration: 0.2)) {
                    proxy.scrollTo(newIndex, anchor: .center)
                }
            }
        }
    }

    private var controlRow: some View {
        HStack(spacing: 10) {
            Button {
                guard previewItems.indices.contains(currentIndex) else { return }
                editorIndex = currentIndex
                showEditor = true
            } label: {
                HStack(spacing: 5) {
                    Image(systemName: "slider.horizontal.3")
                        .font(.system(size: 14, weight: .semibold))
                    Text("Edit")
                        .font(.system(size: 14, weight: .semibold))
                }
                .foregroundStyle(.white)
                .padding(.horizontal, 10)
                .padding(.vertical, 8)
                .background(Color.white.opacity(0.12), in: Capsule())
            }
            .disabled(!previewItems.indices.contains(currentIndex))
            .accessibilityIdentifier("popopx.mediaPreview.edit")

            Spacer(minLength: 4)

            Button {
                fullImage.toggle()
            } label: {
                HStack(spacing: 6) {
                    Image(systemName: fullImage ? "checkmark.circle.fill" : "circle")
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundStyle(fullImage ? PopopxPalette.success : .white.opacity(0.75))
                    VStack(alignment: .leading, spacing: 1) {
                        Text("Full Image")
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(.white)
                        Text(verbatim: PopopxMediaByteFormat.string(selectedOriginalBytes))
                            .font(.system(size: 10, weight: .regular))
                            .foregroundStyle(.white.opacity(0.65))
                    }
                }
                .padding(.horizontal, 8)
                .padding(.vertical, 5)
                .background(Color.white.opacity(0.08), in: Capsule())
            }
            .accessibilityIdentifier("popopx.mediaPreview.fullImageToggle")

            Spacer(minLength: 4)

            Button(action: popopxPrepareAndSend) {
                Text(verbatim: "\(NSLocalizedString("Send", comment: "media preview")) (\(selectedCount))")
                    .font(.system(size: 14, weight: .bold))
                    .foregroundStyle(PopopxPalette.onSuccess)
                    .padding(.horizontal, 16)
                    .padding(.vertical, 9)
                    .background(
                        selectedCount > 0 ? PopopxPalette.success : Color.gray.opacity(0.55),
                        in: Capsule()
                    )
            }
            .disabled(selectedCount == 0 || isPreparingSend)
            .accessibilityIdentifier("popopx.mediaPreview.send")
        }
        .padding(.horizontal, 14)
    }

    private var preparingOverlay: some View {
        ZStack {
            Color.black.opacity(0.55).ignoresSafeArea()
            ProgressView()
                .progressViewStyle(.circular)
                .tint(.white)
                .padding(20)
                .background(Color.black.opacity(0.7), in: RoundedRectangle(cornerRadius: 14))
        }
    }

    // MARK: Derived state

    private var selectedCount: Int {
        previewItems.filter(\.isSelected).count
    }

    private var selectedOriginalBytes: Int64 {
        previewItems.filter(\.isSelected).reduce(0) { $0 + $1.estimatedOriginalBytes }
    }

    private func popopxDurationLabel(_ seconds: Int) -> String {
        let clamped = max(0, seconds)
        return String(format: "%d:%02d", clamped / 60, clamped % 60)
    }

    // MARK: Actions

    private func popopxCancel() {
        let urls = previewItems.flatMap(\.ownedTempURLs)
        popopxRemoveFiles(urls)
        onCancel()
    }

    private func applyEditorResult(_ result: PopopxMediaEditResult, at index: Int) {
        guard previewItems.indices.contains(index) else { return }
        switch result {
        case let .image(image):
            previewItems[index].editedImage = image
        case let .video(url, duration, thumbnail):
            if let old = previewItems[index].editedVideoURL, old != url {
                popopxRemoveFiles([old])
            }
            previewItems[index].editedVideoURL = url
            previewItems[index].editedVideoDuration = duration
            previewItems[index].editedVideoThumbnail = thumbnail
        }
    }

    private func popopxPrepareAndSend() {
        guard !isPreparingSend, selectedCount > 0 else { return }
        let snapshot = previewItems
        let selected = snapshot.filter(\.isSelected)
        guard !selected.isEmpty else { return }
        let sendOriginal = fullImage
        isPreparingSend = true
        Task {
            let prepared = await PopopxMediaSendPreparer.prepare(items: snapshot, sendOriginal: sendOriginal)
            let unusedURLs = snapshot.filter { !$0.isSelected }.flatMap(\.ownedTempURLs)
            await MainActor.run {
                isPreparingSend = false
                if prepared.count != selected.count {
                    let owned = Set(snapshot.flatMap(\.ownedTempURLs))
                    let created = Array(Set(prepared.flatMap(\.tempURLs)).subtracting(owned))
                    popopxRemoveFiles(created)
                    showPreparingError = true
                    return
                }
                popopxRemoveFiles(unusedURLs)
                onSend(prepared)
            }
        }
    }

    private func popopxRemoveFiles(_ urls: [URL]) {
        var seen = Set<URL>()
        for url in urls where seen.insert(url).inserted {
            PopopxMediaEditStorage.remove(url)
            ChatModel.shared.filesToDelete.remove(url)
        }
    }
}

private struct PopopxPreviewImagePage: View {
    let image: UIImage

    var body: some View {
        ZoomableScrollView {
            ZStack {
                Color.black
                Image(uiImage: image)
                    .resizable()
                    .scaledToFit()
            }
        }
        .background(Color.black)
    }
}

private struct PopopxPreviewVideoPage: View {
    let url: URL
    @State private var player: AVPlayer?

    var body: some View {
        ZStack {
            Color.black
            if let player {
                VideoPlayer(player: player)
            } else {
                ProgressView()
                    .tint(.white)
            }
        }
        .task(id: url) {
            let next = AVPlayer(url: url)
            player = next
            next.play()
        }
        .onDisappear {
            player?.pause()
            player = nil
        }
    }
}
