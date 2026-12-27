//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
// WeChat-style lightweight image/video editor presented from MediaPreSendPreviewView.
//

import AVFoundation
import AVKit
import SwiftUI

enum PopopxMediaEditResult {
    case image(UIImage)
    case video(url: URL, duration: Int, thumbnail: UIImage)
}

struct MediaLightweightEditorView: View {
    let item: PopopxMediaPreviewItem
    @Binding var fullImage: Bool
    let onCancel: () -> Void
    let onDone: (PopopxMediaEditResult) -> Void

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            if item.isVideo {
                PopopxVideoLightweightEditor(
                    item: item,
                    fullImage: $fullImage,
                    onCancel: onCancel,
                    onDone: onDone
                )
            } else {
                PopopxImageLightweightEditor(
                    item: item,
                    fullImage: $fullImage,
                    onCancel: onCancel,
                    onDone: onDone
                )
            }
        }
        .preferredColorScheme(.dark)
    }
}

// MARK: - Image editor

private enum PopopxImageEditTool: String, CaseIterable, Identifiable {
    case brush, text, crop, mosaic, aiMark

    var id: String { rawValue }

    var labelKey: String {
        switch self {
        case .brush: return "Doodle"
        case .text: return "Text"
        case .crop: return "Crop"
        case .mosaic: return "Mosaic"
        case .aiMark: return "AI Mark"
        }
    }

    var symbol: String {
        switch self {
        case .brush: return "paintbrush.pointed"
        case .text: return "textformat"
        case .crop: return "crop.rotate"
        case .mosaic: return "squareshape.split.3x3"
        case .aiMark: return "wand.and.stars"
        }
    }
}

private enum PopopxAIMarkScanState: Equatable {
    case idle
    case detecting
    case removed
    case notFound
}

private struct PopopxImageLightweightEditor: View {
    let item: PopopxMediaPreviewItem
    @Binding var fullImage: Bool
    let onCancel: () -> Void
    let onDone: (PopopxMediaEditResult) -> Void

    @State private var editState = PopopxImageEditState()
    @State private var undoStack: [PopopxImageEditState] = []
    @State private var tool: PopopxImageEditTool = .brush
    @State private var brushColor: PopopxBrushColor = .red
    @State private var brushWidth: CGFloat = 0.012
    @State private var mosaicStyle: PopopxMosaicStyle = .gaussian
    @State private var mosaicRadius: CGFloat = 0.05
    @State private var previewImage: UIImage?
    @State private var activeStrokeStarted = false
    @State private var renderToken = 0
    @State private var selectedTextID: UUID?
    @State private var textGestureBase: PopopxTextAnnotation?
    @State private var showTextComposer = false
    @State private var draftText = ""
    @State private var draftTextColor: PopopxTextColor = .white
    @State private var draftTextBackground: PopopxTextBackground = .black
    @State private var aiMarkStatus: PopopxAIMarkScanState = .idle
    @State private var aiMarkScanTask: Task<Void, Never>?

    private var baseImage: UIImage {
        item.editedImage ?? item.originalImage ?? UIImage()
    }

    private var fullRotatedPixelSize: CGSize {
        PopopxImageEditorRenderer.rotatedSize(
            for: baseImage,
            quarterTurns: editState.rotationQuarterTurns
        )
    }

    private var fullImageAspect: CGFloat {
        let size = fullRotatedPixelSize
        return max(0.0001, size.width / max(1, size.height))
    }

    var body: some View {
        VStack(spacing: 0) {
            topBar
            editorCanvas
            bottomBar
        }
        .background(Color.black.ignoresSafeArea())
        .onAppear {
            schedulePreviewRender(immediate: true)
        }
        .onChange(of: editState) { _, _ in
            schedulePreviewRender()
        }
        .onChange(of: tool) { _, _ in
            schedulePreviewRender(immediate: true)
        }
        .onDisappear {
            aiMarkScanTask?.cancel()
            aiMarkScanTask = nil
        }
        .sheet(isPresented: $showTextComposer) {
            PopopxTextComposerSheet(
                text: $draftText,
                color: $draftTextColor,
                background: $draftTextBackground,
                onCancel: { showTextComposer = false },
                onDone: {
                    addTextAnnotation(draftText)
                    showTextComposer = false
                }
            )
        }
    }

    // MARK: Chrome

    private var topBar: some View {
        HStack {
            Button(action: onCancel) {
                Text("Cancel")
                    .font(.system(size: 16, weight: .medium))
                    .foregroundStyle(.white)
                    .frame(minWidth: 52, minHeight: 44, alignment: .leading)
            }
            .accessibilityIdentifier("popopx.mediaEditor.cancel")

            Spacer()

            Text(NSLocalizedString(tool == .crop ? "Crop" : "Edit", comment: "media editor"))
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(.white)

            Spacer()

            Button(action: undo) {
                Text("Undo")
                    .font(.system(size: 16, weight: .medium))
                    .foregroundStyle(undoStack.isEmpty ? .white.opacity(0.35) : .white)
                    .frame(minWidth: 52, minHeight: 44, alignment: .trailing)
            }
            .disabled(undoStack.isEmpty)
            .accessibilityIdentifier("popopx.mediaEditor.undo")
        }
        .padding(.horizontal, 16)
        .padding(.top, 4)
    }

    private var editorCanvas: some View {
        GeometryReader { geo in
            ZStack {
                Color.black
                if let previewImage {
                    let imageRect = PopopxImageEditorRenderer.aspectFitRect(
                        imageSize: previewImage.size,
                        in: geo.size
                    )
                    canvasImage(previewImage, imageRect: imageRect, viewSize: geo.size)
                    if tool == .crop {
                        PopopxCropOverlay(
                            cropRect: $editState.cropRect,
                            imageFrame: imageRect,
                            imageAspect: fullImageAspect,
                            aspect: editState.cropAspect,
                            onBegin: { pushUndo() }
                        )
                    } else {
                        textOverlayLayer(imageRect: imageRect)
                    }
                } else {
                    ProgressView()
                        .tint(.white)
                }
            }
            .frame(width: geo.size.width, height: geo.size.height)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .clipped()
    }

    @ViewBuilder
    private func canvasImage(_ image: UIImage, imageRect: CGRect, viewSize: CGSize) -> some View {
        if tool == .brush || tool == .mosaic {
            Image(uiImage: image)
                .resizable()
                .scaledToFit()
                .frame(width: viewSize.width, height: viewSize.height)
                .contentShape(Rectangle())
                .gesture(drawingGesture(imageRect: imageRect))
        } else {
            Image(uiImage: image)
                .resizable()
                .scaledToFit()
                .frame(width: viewSize.width, height: viewSize.height)
        }
    }

    @ViewBuilder
    private func textOverlayLayer(imageRect: CGRect) -> some View {
        ForEach(editState.texts) { annotation in
            let point = displayPoint(for: annotation.center, in: imageRect)
            PopopxTextAnnotationView(
                annotation: annotation,
                fontSize: displayFontSize(for: annotation, imageRect: imageRect),
                isSelected: tool == .text && selectedTextID == annotation.id,
                onTap: {
                    selectedTextID = annotation.id
                },
                onDragChanged: { translation in
                    handleTextDrag(id: annotation.id, translation: translation, imageRect: imageRect)
                },
                onDragEnded: resetTextGestureBase,
                onMagnifyChanged: { scale in
                    handleTextMagnify(id: annotation.id, scale: scale)
                },
                onMagnifyEnded: resetTextGestureBase,
                onRotateChanged: { angle in
                    handleTextRotate(id: annotation.id, angle: angle)
                },
                onRotateEnded: resetTextGestureBase
            )
            .position(point)
            .allowsHitTesting(tool == .text)
        }
    }

    private var bottomBar: some View {
        VStack(spacing: 8) {
            toolOptionsTray
            HStack(spacing: 10) {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 16) {
                        ForEach(PopopxImageEditTool.allCases) { candidate in
                            toolButton(candidate)
                        }
                    }
                }
                Spacer(minLength: 2)
                Button {
                    fullImage.toggle()
                } label: {
                    HStack(spacing: 5) {
                        Image(systemName: fullImage ? "checkmark.circle.fill" : "circle")
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundStyle(fullImage ? PopopxPalette.success : .white.opacity(0.75))
                        Text("Full Image")
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(.white)
                    }
                    .padding(.horizontal, 8)
                    .padding(.vertical, 6)
                }
                .accessibilityIdentifier("popopx.mediaEditor.fullImageToggle")

                Button(action: finishEditing) {
                    Text("Done")
                        .font(.system(size: 14, weight: .bold))
                        .foregroundStyle(PopopxPalette.onSuccess)
                        .padding(.horizontal, 16)
                        .padding(.vertical, 9)
                        .background(PopopxPalette.success, in: Capsule())
                }
                .accessibilityIdentifier("popopx.mediaEditor.done")
            }
            .padding(.horizontal, 14)
        }
        .padding(.top, 8)
        .padding(.bottom, 6)
        .background(Color.black.opacity(0.94))
    }

    private func toolButton(_ candidate: PopopxImageEditTool) -> some View {
        Button {
            tool = candidate
            if candidate != .text {
                selectedTextID = nil
            }
            if candidate == .aiMark {
                removeAIMark()
            }
        } label: {
            VStack(spacing: 4) {
                Image(systemName: candidate.symbol)
                    .font(.system(size: 18, weight: .semibold))
                Text(NSLocalizedString(candidate.labelKey, comment: "media editor"))
                    .font(.system(size: 10, weight: .medium))
            }
            .foregroundStyle(tool == candidate ? PopopxPalette.success : .white.opacity(0.82))
            .frame(minWidth: 44)
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier("popopx.mediaEditor.tool.\(candidate.rawValue)")
    }

    @ViewBuilder
    private var toolOptionsTray: some View {
        switch tool {
        case .brush:
            VStack(spacing: 8) {
                HStack(spacing: 10) {
                    ForEach(PopopxBrushColor.allCases) { option in
                        Button {
                            brushColor = option
                        } label: {
                            Circle()
                                .fill(Color(option.uiColor))
                                .frame(width: 24, height: 24)
                                .overlay(
                                    Circle()
                                        .stroke(
                                            brushColor == option ? Color.white : Color.white.opacity(0.18),
                                            lineWidth: brushColor == option ? 2 : 1
                                        )
                                )
                                .frame(width: 30, height: 30)
                        }
                        .buttonStyle(.plain)
                    }
                }
                HStack(spacing: 10) {
                    Image(systemName: "paintbrush.pointed")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(.white.opacity(0.7))
                    Slider(value: $brushWidth, in: 0.004...0.04)
                        .tint(PopopxPalette.success)
                    Circle()
                        .fill(Color.white)
                        .frame(width: max(4, brushWidth * 320), height: max(4, brushWidth * 320))
                        .frame(width: 22, height: 22)
                }
                .padding(.horizontal, 16)
            }
        case .mosaic:
            VStack(spacing: 8) {
                Picker("Mosaic", selection: $mosaicStyle) {
                    ForEach(PopopxMosaicStyle.allCases) { style in
                        Text(NSLocalizedString(style.labelKey, comment: "media editor"))
                            .tag(style)
                    }
                }
                .pickerStyle(.segmented)
                .padding(.horizontal, 16)
                HStack(spacing: 10) {
                    Text("Mosaic")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(.white.opacity(0.7))
                    Slider(value: $mosaicRadius, in: 0.015...0.12)
                        .tint(PopopxPalette.success)
                }
                .padding(.horizontal, 16)
            }
        case .text:
            HStack {
                Button {
                    draftText = ""
                    draftTextColor = .white
                    draftTextBackground = .black
                    showTextComposer = true
                } label: {
                    Label(NSLocalizedString("Add Text", comment: "media editor"), systemImage: "plus")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(.white)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 7)
                        .background(Color.white.opacity(0.12), in: Capsule())
                }
                .buttonStyle(.plain)
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 16)
        case .aiMark:
            HStack(spacing: 10) {
                aiMarkStatusView
                Spacer(minLength: 0)
                Button(action: removeAIMark) {
                    Label(NSLocalizedString("Remove AI mark", comment: "media editor"), systemImage: "wand.and.stars")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(.white)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 7)
                        .background(Color.white.opacity(0.12), in: Capsule())
                        .lineLimit(1)
                        .minimumScaleFactor(0.75)
                }
                .buttonStyle(.plain)
                .disabled(aiMarkStatus == .detecting)
                .accessibilityIdentifier("popopx.mediaEditor.aiMarkRemove")
            }
            .padding(.horizontal, 16)
        case .crop:
            HStack(spacing: 8) {
                ForEach(PopopxCropAspect.allCases) { aspect in
                    Button {
                        applyCropAspect(aspect)
                    } label: {
                        Text(NSLocalizedString(aspect.labelKey, comment: "media editor"))
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(editState.cropAspect == aspect ? PopopxPalette.onSuccess : .white)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 6)
                            .background(
                                editState.cropAspect == aspect ? PopopxPalette.success : Color.white.opacity(0.12),
                                in: Capsule()
                            )
                    }
                    .buttonStyle(.plain)
                }
                Spacer(minLength: 2)
                Button(action: rotateClockwise) {
                    Label(NSLocalizedString("Rotate", comment: "media editor"), systemImage: "rotate.right")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(.white)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 6)
                        .background(Color.white.opacity(0.12), in: Capsule())
                }
                .buttonStyle(.plain)
            }
            .padding(.horizontal, 16)
        }
    }

    @ViewBuilder
    private var aiMarkStatusView: some View {
        switch aiMarkStatus {
        case .idle:
            Text(NSLocalizedString("AI Mark", comment: "media editor"))
                .font(.system(size: 12, weight: .semibold))
                .foregroundStyle(.white.opacity(0.65))
                .lineLimit(1)
                .minimumScaleFactor(0.75)
                .accessibilityIdentifier("popopx.mediaEditor.aiMarkStatus")
        case .detecting:
            HStack(spacing: 6) {
                ProgressView()
                    .controlSize(.small)
                    .tint(.white)
                Text(NSLocalizedString("Detecting AI-generated mark…", comment: "media editor"))
                    .font(.system(size: 12, weight: .medium))
                    .foregroundStyle(.white.opacity(0.85))
                    .lineLimit(1)
                    .minimumScaleFactor(0.7)
            }
            .accessibilityIdentifier("popopx.mediaEditor.aiMarkStatus")
        case .removed:
            Label(NSLocalizedString("AI-generated mark removed", comment: "media editor"), systemImage: "checkmark.circle.fill")
                .font(.system(size: 12, weight: .semibold))
                .foregroundStyle(PopopxPalette.success)
                .lineLimit(1)
                .minimumScaleFactor(0.7)
                .accessibilityIdentifier("popopx.mediaEditor.aiMarkStatus")
        case .notFound:
            Label(NSLocalizedString("No AI-generated mark detected", comment: "media editor"), systemImage: "info.circle")
                .font(.system(size: 12, weight: .medium))
                .foregroundStyle(.white.opacity(0.72))
                .lineLimit(1)
                .minimumScaleFactor(0.7)
                .accessibilityIdentifier("popopx.mediaEditor.aiMarkStatus")
        }
    }

    // MARK: Actions

    private func pushUndo() {
        undoStack.append(editState)
        if undoStack.count > 60 {
            undoStack.removeFirst(undoStack.count - 60)
        }
    }

    private func undo() {
        guard let previous = undoStack.popLast() else { return }
        editState = previous
        selectedTextID = nil
        textGestureBase = nil
        aiMarkStatus = .idle
    }

    private func removeAIMark() {
        guard aiMarkStatus != .detecting else { return }
        aiMarkScanTask?.cancel()
        let source = baseImage
        aiMarkStatus = .detecting
        aiMarkScanTask = Task(priority: .userInitiated) {
            let detected = await PopopxAIMarkDetector.detectMarkRects(in: source)
            guard !Task.isCancelled else { return }
            let turns = editState.rotationQuarterTurns
            let rects = detected.map {
                PopopxImageEditorRenderer.rotatedCropRect($0, clockwiseQuarterTurns: turns)
            }
            if rects.isEmpty {
                aiMarkStatus = .notFound
                return
            }
            pushUndo()
            for rect in rects where !editState.aiMarkRects.contains(rect) {
                editState.aiMarkRects.append(rect)
            }
            aiMarkStatus = .removed
            schedulePreviewRender(immediate: true)
        }
    }

    private func applyCropAspect(_ aspect: PopopxCropAspect) {
        pushUndo()
        editState.cropAspect = aspect
        if aspect.ratio != nil {
            editState.cropRect = PopopxImageEditorRenderer.centeredCropRect(
                aspect: aspect,
                imageSize: fullRotatedPixelSize
            )
        }
    }

    private func rotateClockwise() {
        pushUndo()
        editState = PopopxImageEditorRenderer.rotatingStateClockwise(editState)
    }

    private func addTextAnnotation(_ raw: String) {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        pushUndo()
        let annotation = PopopxTextAnnotation(
            text: trimmed,
            center: CGPoint(x: 0.5, y: 0.5),
            scale: 1,
            rotation: 0,
            color: draftTextColor,
            background: draftTextBackground
        )
        editState.texts.append(annotation)
        selectedTextID = annotation.id
        tool = .text
    }

    private func finishEditing() {
        let rendered = PopopxImageEditorRenderer.render(state: editState, source: baseImage)
        onDone(.image(rendered))
    }

    // MARK: Preview rendering

    private func schedulePreviewRender(immediate: Bool = false) {
        renderToken += 1
        let token = renderToken
        let snapshot = editState
        let source = baseImage
        let cropMode = tool == .crop
        if immediate {
            previewImage = PopopxImageEditorRenderer.render(
                state: snapshot,
                source: source,
                maxOutputDimension: 1400,
                applyCrop: !cropMode,
                includeText: false
            )
            return
        }
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: 15_000_000)
            guard token == renderToken else { return }
            let rendered = PopopxImageEditorRenderer.render(
                state: snapshot,
                source: source,
                maxOutputDimension: 1400,
                applyCrop: !cropMode,
                includeText: false
            )
            guard token == renderToken else { return }
            previewImage = rendered
        }
    }

    // MARK: Gestures

    private func drawingGesture(imageRect: CGRect) -> some Gesture {
        DragGesture(minimumDistance: 0)
            .onChanged { value in
                guard tool == .brush || tool == .mosaic, imageRect.width > 0, imageRect.height > 0 else { return }
                let point = normalizedFullPoint(from: value.location, in: imageRect)
                if !activeStrokeStarted {
                    activeStrokeStarted = true
                    pushUndo()
                    if tool == .brush {
                        editState.strokes.append(
                            PopopxBrushStroke(color: brushColor, lineWidth: brushWidth, points: [point])
                        )
                    } else {
                        editState.mosaics.append(
                            PopopxMosaicStroke(style: mosaicStyle, radius: mosaicRadius, points: [point])
                        )
                    }
                    return
                }
                if tool == .brush {
                    guard !editState.strokes.isEmpty else { return }
                    let index = editState.strokes.count - 1
                    if let last = editState.strokes[index].points.last, popopxDistance(last, point) < 0.0015 {
                        return
                    }
                    editState.strokes[index].points.append(point)
                } else {
                    guard !editState.mosaics.isEmpty else { return }
                    let index = editState.mosaics.count - 1
                    if let last = editState.mosaics[index].points.last, popopxDistance(last, point) < 0.0015 {
                        return
                    }
                    editState.mosaics[index].points.append(point)
                }
            }
            .onEnded { _ in
                activeStrokeStarted = false
            }
    }

    private func normalizedFullPoint(from location: CGPoint, in imageRect: CGRect) -> CGPoint {
        let u = min(max((location.x - imageRect.minX) / max(1, imageRect.width), 0), 1)
        let v = min(max((location.y - imageRect.minY) / max(1, imageRect.height), 0), 1)
        let crop = PopopxImageEditorRenderer.clampedCropRect(editState.cropRect)
        return CGPoint(x: crop.minX + u * crop.width, y: crop.minY + v * crop.height)
    }

    private func popopxDistance(_ a: CGPoint, _ b: CGPoint) -> CGFloat {
        hypot(a.x - b.x, a.y - b.y)
    }

    private func displayPoint(for normalized: CGPoint, in imageRect: CGRect) -> CGPoint {
        let crop = tool == .crop
            ? CGRect(x: 0, y: 0, width: 1, height: 1)
            : PopopxImageEditorRenderer.clampedCropRect(editState.cropRect)
        let u = (normalized.x - crop.minX) / max(0.0001, crop.width)
        let v = (normalized.y - crop.minY) / max(0.0001, crop.height)
        return CGPoint(x: imageRect.minX + u * imageRect.width, y: imageRect.minY + v * imageRect.height)
    }

    private func displayFontSize(for annotation: PopopxTextAnnotation, imageRect: CGRect) -> CGFloat {
        let fullSize = fullRotatedPixelSize
        let crop = tool == .crop
            ? CGRect(x: 0, y: 0, width: 1, height: 1)
            : PopopxImageEditorRenderer.clampedCropRect(editState.cropRect)
        let pixelsPerPoint = (fullSize.width * crop.width) / max(1, imageRect.width)
        let base = min(fullSize.width, fullSize.height) * 0.065 * max(0.2, annotation.scale)
        return max(8, base / max(0.0001, pixelsPerPoint))
    }

    private func beginTextGestureIfNeeded(id: UUID) -> PopopxTextAnnotation? {
        if let base = textGestureBase, base.id == id {
            return base
        }
        guard let current = editState.texts.first(where: { $0.id == id }) else { return nil }
        pushUndo()
        textGestureBase = current
        selectedTextID = id
        return current
    }

    private func handleTextDrag(id: UUID, translation: CGSize, imageRect: CGRect) {
        guard let base = beginTextGestureIfNeeded(id: id) else { return }
        let crop = tool == .crop
            ? CGRect(x: 0, y: 0, width: 1, height: 1)
            : PopopxImageEditorRenderer.clampedCropRect(editState.cropRect)
        let dx = translation.width / max(1, imageRect.width * crop.width)
        let dy = translation.height / max(1, imageRect.height * crop.height)
        guard let index = editState.texts.firstIndex(where: { $0.id == id }) else { return }
        editState.texts[index].center = CGPoint(
            x: min(max(base.center.x + dx, 0.02), 0.98),
            y: min(max(base.center.y + dy, 0.02), 0.98)
        )
    }

    private func handleTextMagnify(id: UUID, scale: CGFloat) {
        guard let base = beginTextGestureIfNeeded(id: id) else { return }
        guard let index = editState.texts.firstIndex(where: { $0.id == id }) else { return }
        editState.texts[index].scale = min(max(base.scale * scale, 0.25), 6)
    }

    private func handleTextRotate(id: UUID, angle: Angle) {
        guard let base = beginTextGestureIfNeeded(id: id) else { return }
        guard let index = editState.texts.firstIndex(where: { $0.id == id }) else { return }
        editState.texts[index].rotation = base.rotation + CGFloat(angle.radians)
    }

    private func resetTextGestureBase() {
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: 120_000_000)
            textGestureBase = nil
        }
    }
}

// MARK: - Text annotation overlay

private struct PopopxTextAnnotationView: View {
    let annotation: PopopxTextAnnotation
    let fontSize: CGFloat
    let isSelected: Bool
    let onTap: () -> Void
    let onDragChanged: (CGSize) -> Void
    let onDragEnded: () -> Void
    let onMagnifyChanged: (CGFloat) -> Void
    let onMagnifyEnded: () -> Void
    let onRotateChanged: (Angle) -> Void
    let onRotateEnded: () -> Void

    var body: some View {
        Text(verbatim: annotation.text)
            .font(.system(size: max(8, fontSize), weight: .semibold))
            .multilineTextAlignment(.center)
            .foregroundStyle(Color(annotation.color.uiColor))
            .padding(max(4, fontSize * 0.3))
            .background(
                RoundedRectangle(cornerRadius: max(4, fontSize * 0.28))
                    .fill(Color(annotation.background.uiColor))
            )
            .overlay(
                RoundedRectangle(cornerRadius: max(4, fontSize * 0.28))
                    .stroke(isSelected ? PopopxPalette.success : Color.clear, lineWidth: 1.5)
            )
            .rotationEffect(Angle(radians: Double(annotation.rotation)))
            .contentShape(Rectangle())
            .onTapGesture(perform: onTap)
            .simultaneousGesture(
                DragGesture()
                    .onChanged { value in onDragChanged(value.translation) }
                    .onEnded { _ in onDragEnded() }
            )
            .simultaneousGesture(
                MagnificationGesture()
                    .onChanged { value in onMagnifyChanged(value) }
                    .onEnded { _ in onMagnifyEnded() }
            )
            .simultaneousGesture(
                RotationGesture()
                    .onChanged { value in onRotateChanged(value) }
                    .onEnded { _ in onRotateEnded() }
            )
    }
}

// MARK: - Text composer

private struct PopopxTextComposerSheet: View {
    @Binding var text: String
    @Binding var color: PopopxTextColor
    @Binding var background: PopopxTextBackground
    let onCancel: () -> Void
    let onDone: () -> Void

    private var trimmedText: String {
        text.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack {
                Button("Cancel", action: onCancel)
                    .foregroundStyle(.white.opacity(0.85))
                Spacer()
                Text("Add Text")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(.white)
                Spacer()
                Button("Done", action: onDone)
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(trimmedText.isEmpty ? .white.opacity(0.35) : PopopxPalette.success)
                    .disabled(trimmedText.isEmpty)
            }
            TextField("Add Text", text: $text, axis: .vertical)
                .lineLimit(1...6)
                .textFieldStyle(.plain)
                .foregroundStyle(.white)
                .padding(12)
                .background(Color.white.opacity(0.1), in: RoundedRectangle(cornerRadius: 10))
            HStack(spacing: 12) {
                Text("Text")
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundStyle(.white.opacity(0.7))
                ForEach(PopopxTextColor.allCases) { option in
                    Button {
                        color = option
                    } label: {
                        Circle()
                            .fill(Color(option.uiColor))
                            .frame(width: 26, height: 26)
                            .overlay(
                                Circle()
                                    .stroke(
                                        color == option ? Color.white : Color.white.opacity(0.2),
                                        lineWidth: color == option ? 2 : 1
                                    )
                            )
                    }
                    .buttonStyle(.plain)
                }
                Spacer(minLength: 0)
            }
            HStack(spacing: 12) {
                ForEach(PopopxTextBackground.allCases) { option in
                    Button {
                        background = option
                    } label: {
                        RoundedRectangle(cornerRadius: 7)
                            .fill(Color(option.uiColor))
                            .frame(width: 44, height: 32)
                            .overlay(
                                RoundedRectangle(cornerRadius: 7)
                                    .stroke(
                                        background == option ? PopopxPalette.success : Color.white.opacity(0.2),
                                        lineWidth: background == option ? 2 : 1
                                    )
                            )
                            .overlay(
                                Image(systemName: background == option ? "checkmark" : "")
                                    .font(.system(size: 12, weight: .bold))
                                    .foregroundStyle(option == .black ? .white : .black)
                            )
                    }
                    .buttonStyle(.plain)
                }
                Spacer(minLength: 0)
            }
            Spacer(minLength: 0)
        }
        .padding(16)
        .background(Color(red: 0.09, green: 0.09, blue: 0.11).ignoresSafeArea())
        .presentationDetents([.medium])
        .preferredColorScheme(.dark)
    }
}

// MARK: - Crop overlay & math

enum PopopxCropCorner: String, CaseIterable, Identifiable {
    case topLeft, topRight, bottomLeft, bottomRight

    var id: String { rawValue }
}

enum PopopxCropMath {
    static func movedRect(start: CGRect, translation: CGSize, imageFrame: CGRect) -> CGRect {
        let dx = translation.width / max(1, imageFrame.width)
        let dy = translation.height / max(1, imageFrame.height)
        var rect = start.offsetBy(dx: dx, dy: dy)
        rect.origin.x = min(max(rect.origin.x, 0), max(0, 1 - rect.width))
        rect.origin.y = min(max(rect.origin.y, 0), max(0, 1 - rect.height))
        return rect
    }

    static func resizedRect(
        start: CGRect,
        corner: PopopxCropCorner,
        translation: CGSize,
        imageFrame: CGRect,
        aspectRatio: CGFloat?,
        imageAspect: CGFloat
    ) -> CGRect {
        let minSize: CGFloat = 0.06
        let dx = translation.width / max(1, imageFrame.width)
        let dy = translation.height / max(1, imageFrame.height)
        let leftSide = corner == .topLeft || corner == .bottomLeft
        let topSide = corner == .topLeft || corner == .topRight
        let anchor: CGPoint
        switch corner {
        case .topLeft:
            anchor = CGPoint(x: start.maxX, y: start.maxY)
        case .topRight:
            anchor = CGPoint(x: start.minX, y: start.maxY)
        case .bottomLeft:
            anchor = CGPoint(x: start.maxX, y: start.minY)
        case .bottomRight:
            anchor = CGPoint(x: start.minX, y: start.minY)
        }
        let maxWidth = leftSide ? anchor.x : 1 - anchor.x
        let maxHeight = topSide ? anchor.y : 1 - anchor.y
        let minWidth = min(minSize, maxWidth)
        let minHeight = min(minSize, maxHeight)
        var candidateX: CGFloat
        var candidateY: CGFloat
        switch corner {
        case .topLeft:
            candidateX = start.minX + dx
            candidateY = start.minY + dy
        case .topRight:
            candidateX = start.maxX + dx
            candidateY = start.minY + dy
        case .bottomLeft:
            candidateX = start.minX + dx
            candidateY = start.maxY + dy
        case .bottomRight:
            candidateX = start.maxX + dx
            candidateY = start.maxY + dy
        }
        if let ratio = aspectRatio, ratio > 0, imageAspect > 0 {
            let startWidth = leftSide ? anchor.x - start.minX : start.maxX - anchor.x
            let startHeight = topSide ? anchor.y - start.minY : start.maxY - anchor.y
            let rawWidth = leftSide ? anchor.x - candidateX : candidateX - anchor.x
            let rawHeight = topSide ? anchor.y - candidateY : candidateY - anchor.y
            let deltaWidth = rawWidth - startWidth
            let deltaHeight = rawHeight - startHeight
            let drivenWidth = abs(deltaWidth) >= abs(deltaHeight * ratio / imageAspect)
                ? rawWidth
                : startWidth + deltaHeight * ratio / imageAspect
            let minimumWidth = max(0.01, min(minSize * ratio / imageAspect, maxWidth))
            var width = min(max(drivenWidth, minimumWidth), maxWidth)
            var height = width * imageAspect / ratio
            if height > maxHeight {
                height = maxHeight
                width = height * ratio / imageAspect
            }
            if width > maxWidth {
                width = maxWidth
                height = width * imageAspect / ratio
            }
            guard width > 0.001, height > 0.001 else { return start }
            let x = leftSide ? anchor.x - width : anchor.x
            let y = topSide ? anchor.y - height : anchor.y
            return CGRect(x: x, y: y, width: width, height: height)
        }
        candidateX = min(max(candidateX, 0), 1)
        candidateY = min(max(candidateY, 0), 1)
        let width: CGFloat
        let height: CGFloat
        if leftSide {
            candidateX = min(candidateX, anchor.x - minWidth)
            width = max(minWidth, anchor.x - candidateX)
        } else {
            candidateX = max(candidateX, anchor.x + minWidth)
            width = max(minWidth, candidateX - anchor.x)
        }
        if topSide {
            candidateY = min(candidateY, anchor.y - minHeight)
            height = max(minHeight, anchor.y - candidateY)
        } else {
            candidateY = max(candidateY, anchor.y + minHeight)
            height = max(minHeight, candidateY - anchor.y)
        }
        let x = leftSide ? anchor.x - width : anchor.x
        let y = topSide ? anchor.y - height : anchor.y
        return CGRect(x: x, y: y, width: width, height: height)
    }
}

private struct PopopxCropOverlay: View {
    @Binding var cropRect: CGRect
    let imageFrame: CGRect
    let imageAspect: CGFloat
    let aspect: PopopxCropAspect
    let onBegin: () -> Void

    @State private var dragStartRect: CGRect?

    var body: some View {
        let cropFrame = displayRect(for: cropRect)
        ZStack(alignment: .topLeading) {
            Path { path in
                path.addRect(imageFrame)
                path.addRect(cropFrame)
            }
            .fill(Color.black.opacity(0.55), style: FillStyle(eoFill: true))

            Rectangle()
                .stroke(Color.white, lineWidth: 2)
                .frame(width: cropFrame.width, height: cropFrame.height)
                .position(x: cropFrame.midX, y: cropFrame.midY)
                .contentShape(Rectangle())
                .gesture(moveGesture)

            ForEach(PopopxCropCorner.allCases) { corner in
                Circle()
                    .fill(Color.white)
                    .frame(width: 14, height: 14)
                    .overlay(Circle().stroke(Color.black.opacity(0.35), lineWidth: 1))
                    .frame(width: 34, height: 34)
                    .contentShape(Rectangle())
                    .position(cornerPoint(corner, in: cropFrame))
                    .gesture(resizeGesture(corner: corner))
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private func displayRect(for normalized: CGRect) -> CGRect {
        CGRect(
            x: imageFrame.minX + normalized.minX * imageFrame.width,
            y: imageFrame.minY + normalized.minY * imageFrame.height,
            width: max(1, normalized.width * imageFrame.width),
            height: max(1, normalized.height * imageFrame.height)
        )
    }

    private func cornerPoint(_ corner: PopopxCropCorner, in frame: CGRect) -> CGPoint {
        switch corner {
        case .topLeft: return CGPoint(x: frame.minX, y: frame.minY)
        case .topRight: return CGPoint(x: frame.maxX, y: frame.minY)
        case .bottomLeft: return CGPoint(x: frame.minX, y: frame.maxY)
        case .bottomRight: return CGPoint(x: frame.maxX, y: frame.maxY)
        }
    }

    private var moveGesture: some Gesture {
        DragGesture(coordinateSpace: .local)
            .onChanged { value in
                if dragStartRect == nil {
                    dragStartRect = cropRect
                    onBegin()
                }
                guard let start = dragStartRect else { return }
                cropRect = PopopxCropMath.movedRect(
                    start: start,
                    translation: value.translation,
                    imageFrame: imageFrame
                )
            }
            .onEnded { _ in
                dragStartRect = nil
            }
    }

    private func resizeGesture(corner: PopopxCropCorner) -> some Gesture {
        DragGesture(coordinateSpace: .local)
            .onChanged { value in
                if dragStartRect == nil {
                    dragStartRect = cropRect
                    onBegin()
                }
                guard let start = dragStartRect else { return }
                cropRect = PopopxCropMath.resizedRect(
                    start: start,
                    corner: corner,
                    translation: value.translation,
                    imageFrame: imageFrame,
                    aspectRatio: aspect.ratio,
                    imageAspect: imageAspect
                )
            }
            .onEnded { _ in
                dragStartRect = nil
            }
    }
}

// MARK: - Video editor

private struct PopopxVideoLightweightEditor: View {
    let item: PopopxMediaPreviewItem
    @Binding var fullImage: Bool
    let onCancel: () -> Void
    let onDone: (PopopxMediaEditResult) -> Void

    @State private var state: PopopxVideoEditState
    @State private var player: AVPlayer?
    @State private var isPlaying = false
    @State private var isExporting = false
    @State private var exportProgress: Double = 0
    @State private var exportTask: Task<Void, Never>?
    @State private var showExportError = false

    init(
        item: PopopxMediaPreviewItem,
        fullImage: Binding<Bool>,
        onCancel: @escaping () -> Void,
        onDone: @escaping (PopopxMediaEditResult) -> Void
    ) {
        self.item = item
        self._fullImage = fullImage
        self.onCancel = onCancel
        self.onDone = onDone
        let initialDuration = Double(max(1, item.displayVideoDuration))
        self._state = State(initialValue: PopopxVideoEditState(duration: initialDuration))
    }

    private var sourceURL: URL? {
        item.editedVideoURL ?? item.originalVideoURL
    }

    var body: some View {
        ZStack {
            VStack(spacing: 0) {
                topBar
                videoPreview
                controls
                bottomBar
            }
            if isExporting {
                exportOverlay
            }
        }
        .background(Color.black.ignoresSafeArea())
        .task(id: sourceURL?.absoluteString ?? "") {
            guard let sourceURL else { return }
            await preparePlayer(url: sourceURL)
        }
        .onChange(of: state.muted) { _, muted in
            player?.isMuted = muted
        }
        .onChange(of: state.trimStart) { _, start in
            seek(to: start)
        }
        .onDisappear {
            player?.pause()
        }
        .alert("Unable to export video.", isPresented: $showExportError) {
            Button("OK", role: .cancel) {}
        }
    }

    private var topBar: some View {
        HStack {
            Button(action: cancelEditor) {
                Text("Cancel")
                    .font(.system(size: 16, weight: .medium))
                    .foregroundStyle(.white)
                    .frame(minWidth: 52, minHeight: 44, alignment: .leading)
            }
            Spacer()
            Text("Edit")
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(.white)
            Spacer()
            Color.clear
                .frame(width: 52, height: 44)
        }
        .padding(.horizontal, 16)
        .padding(.top, 4)
    }

    private var videoPreview: some View {
        GeometryReader { geo in
            ZStack {
                Color.black
                if let player {
                    let rotated = state.normalizedQuarterTurns
                    let thumbSize = item.videoThumbnail?.size ?? CGSize(width: 16, height: 9)
                    let baseAspect = thumbSize.width / max(1, thumbSize.height)
                    let aspect = rotated % 2 == 0 ? baseAspect : 1 / max(0.0001, baseAspect)
                    let box = PopopxVideoLightweightEditor.fitSize(
                        aspect: aspect,
                        in: CGSize(width: max(1, geo.size.width - 24), height: max(1, geo.size.height - 12))
                    )
                    let frameWidth = rotated % 2 == 0 ? box.width : box.height
                    let frameHeight = rotated % 2 == 0 ? box.height : box.width
                    PopopxVideoPlayerSurface(player: player)
                        .frame(width: frameWidth, height: frameHeight)
                        .rotationEffect(.degrees(Double(rotated) * 90))
                        .clipShape(RoundedRectangle(cornerRadius: 8))
                } else {
                    ProgressView()
                        .tint(.white)
                }
            }
            .frame(width: geo.size.width, height: geo.size.height)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .overlay(alignment: .bottom) {
            Button(action: togglePlayback) {
                Image(systemName: isPlaying ? "pause.circle.fill" : "play.circle.fill")
                    .font(.system(size: 34))
                    .foregroundStyle(.white.opacity(0.9))
                    .padding(10)
            }
            .buttonStyle(.plain)
        }
    }

    private var controls: some View {
        VStack(spacing: 14) {
            PopopxVideoTrimSlider(
                duration: max(0.01, state.duration),
                trimStart: $state.trimStart,
                trimEnd: $state.trimEnd,
                minimumDuration: PopopxVideoEditState.minimumTrimDuration
            )
            .padding(.horizontal, 16)

            HStack(spacing: 10) {
                Button {
                    state.rotationQuarterTurns = (state.normalizedQuarterTurns + 1) % 4
                } label: {
                    Label(NSLocalizedString("Rotate", comment: "media editor"), systemImage: "rotate.right")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(.white)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 8)
                        .background(Color.white.opacity(0.12), in: Capsule())
                }
                .buttonStyle(.plain)

                Button {
                    state.muted.toggle()
                } label: {
                    Label(
                        NSLocalizedString("Mute", comment: "media editor"),
                        systemImage: state.muted ? "speaker.slash.fill" : "speaker.wave.2.fill"
                    )
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(state.muted ? PopopxPalette.onSuccess : .white)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                    .background(
                        state.muted ? PopopxPalette.success : Color.white.opacity(0.12),
                        in: Capsule()
                    )
                }
                .buttonStyle(.plain)

                Spacer(minLength: 0)
            }
            .padding(.horizontal, 16)
        }
        .padding(.top, 10)
    }

    private var bottomBar: some View {
        HStack(spacing: 10) {
            Spacer(minLength: 0)
            Button {
                fullImage.toggle()
            } label: {
                HStack(spacing: 5) {
                    Image(systemName: fullImage ? "checkmark.circle.fill" : "circle")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(fullImage ? PopopxPalette.success : .white.opacity(0.75))
                    Text("Full Image")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(.white)
                }
                .padding(.horizontal, 8)
                .padding(.vertical, 6)
            }
            .buttonStyle(.plain)

            Button(action: startExport) {
                Text("Done")
                    .font(.system(size: 14, weight: .bold))
                    .foregroundStyle(PopopxPalette.onSuccess)
                    .padding(.horizontal, 16)
                    .padding(.vertical, 9)
                    .background(PopopxPalette.success, in: Capsule())
            }
            .buttonStyle(.plain)
            .disabled(isExporting)
            .opacity(isExporting ? 0.5 : 1)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 10)
        .background(Color.black.opacity(0.94))
    }

    private var exportOverlay: some View {
        ZStack {
            Color.black.opacity(0.78).ignoresSafeArea()
            VStack(spacing: 14) {
                Text("Exporting…")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(.white)
                ProgressView(value: min(max(exportProgress, 0), 1))
                    .progressViewStyle(.linear)
                    .tint(PopopxPalette.success)
                    .frame(width: 220)
                Text(verbatim: "\(Int((min(max(exportProgress, 0), 1) * 100).rounded()))%")
                    .font(.system(size: 12, weight: .medium))
                    .foregroundStyle(.white.opacity(0.75))
            }
            .padding(24)
            .background(Color(red: 0.11, green: 0.11, blue: 0.13), in: RoundedRectangle(cornerRadius: 16))
        }
    }

    // MARK: Actions

    private func cancelEditor() {
        if isExporting {
            exportTask?.cancel()
            exportTask = nil
            isExporting = false
        }
        player?.pause()
        onCancel()
    }

    private func preparePlayer(url: URL) async {
        let asset = AVURLAsset(url: url)
        if let loaded = try? await asset.load(.duration), loaded.seconds > 0 {
            let seconds = loaded.seconds
            if state.trimEnd >= state.duration - 0.01 && state.trimStart == 0 {
                state = PopopxVideoEditState(
                    duration: seconds,
                    trimStart: 0,
                    trimEnd: seconds,
                    rotationQuarterTurns: state.rotationQuarterTurns,
                    muted: state.muted
                )
            } else {
                state.duration = seconds
                state.trimStart = min(state.trimStart, max(0, seconds - 0.01))
                state.trimEnd = min(max(state.trimStart, state.trimEnd), seconds)
            }
        }
        player?.pause()
        let next = AVPlayer(url: url)
        next.isMuted = state.muted
        player = next
        next.play()
        isPlaying = true
    }

    private func togglePlayback() {
        guard let player else { return }
        if player.timeControlStatus == .playing {
            player.pause()
            isPlaying = false
        } else {
            let current = player.currentTime().seconds
            if !current.isFinite || current < state.trimStart || current >= state.trimEnd {
                seek(to: state.trimStart)
            }
            player.play()
            isPlaying = true
        }
    }

    private func seek(to seconds: Double) {
        guard let player else { return }
        let clamped = max(0, min(seconds, max(0, state.duration)))
        let wasPlaying = player.timeControlStatus == .playing
        player.seek(
            to: CMTime(seconds: clamped, preferredTimescale: 600),
            toleranceBefore: .zero,
            toleranceAfter: .zero
        )
        if wasPlaying {
            player.play()
        }
    }

    private func startExport() {
        guard !isExporting, let sourceURL else {
            showExportError = true
            return
        }
        isExporting = true
        exportProgress = 0
        let snapshot = state
        let destination = PopopxMediaEditStorage.newURL(ext: "mp4", prefix: "edited_video")
        player?.pause()
        isPlaying = false
        exportTask = Task {
            do {
                let outputURL = try await PopopxVideoEditorExporter.export(
                    source: sourceURL,
                    state: snapshot,
                    destination: destination,
                    progress: { value in
                        Task { @MainActor in
                            guard isExporting else { return }
                            exportProgress = min(max(value, 0), 1)
                        }
                    }
                )
                let outputDuration = (try? await AVURLAsset(url: outputURL).load(.duration))?.seconds
                    ?? snapshot.trimDuration
                let durationInt = max(1, Int(outputDuration.rounded()))
                let thumbnail = await PopopxVideoEditorExporter.thumbnail(url: outputURL)
                    ?? item.videoThumbnail
                    ?? UIImage()
                if Task.isCancelled {
                    PopopxMediaEditStorage.remove(outputURL)
                    await MainActor.run { isExporting = false }
                    return
                }
                await MainActor.run {
                    isExporting = false
                    exportProgress = 1
                    onDone(.video(url: outputURL, duration: durationInt, thumbnail: thumbnail))
                }
            } catch is CancellationError {
                PopopxMediaEditStorage.remove(destination)
                await MainActor.run { isExporting = false }
            } catch {
                PopopxMediaEditStorage.remove(destination)
                await MainActor.run {
                    isExporting = false
                    showExportError = true
                }
            }
        }
    }

    private static func fitSize(aspect: CGFloat, in bounds: CGSize) -> CGSize {
        guard bounds.width > 0, bounds.height > 0, aspect > 0 else { return .zero }
        let widthFromHeight = bounds.height * aspect
        if widthFromHeight <= bounds.width {
            return CGSize(width: widthFromHeight, height: bounds.height)
        }
        return CGSize(width: bounds.width, height: bounds.width / aspect)
    }
}

private struct PopopxVideoPlayerSurface: UIViewRepresentable {
    let player: AVPlayer

    final class PlayerContainerView: UIView {
        override class var layerClass: AnyClass { AVPlayerLayer.self }
        var playerLayer: AVPlayerLayer { layer as! AVPlayerLayer }
    }

    func makeUIView(context: Context) -> PlayerContainerView {
        let view = PlayerContainerView()
        view.backgroundColor = .black
        view.playerLayer.videoGravity = .resizeAspect
        view.playerLayer.player = player
        return view
    }

    func updateUIView(_ uiView: PlayerContainerView, context: Context) {
        uiView.playerLayer.player = player
    }
}

private struct PopopxVideoTrimSlider: View {
    let duration: Double
    @Binding var trimStart: Double
    @Binding var trimEnd: Double
    let minimumDuration: Double

    @State private var dragOrigin: (start: Double, end: Double)?

    var body: some View {
        VStack(spacing: 6) {
            HStack {
                Text("Trim")
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundStyle(.white.opacity(0.85))
                Spacer()
                Text(verbatim: "\(formatTime(trimStart)) – \(formatTime(trimEnd))")
                    .font(.system(size: 12, weight: .medium))
                    .foregroundStyle(.white.opacity(0.75))
            }
            GeometryReader { geo in
                let width = max(1, geo.size.width)
                let height: CGFloat = 44
                let trackHeight: CGFloat = 32
                let midY = height / 2
                let secondsPerPoint = duration / Double(width)
                let startX = CGFloat(min(max(trimStart, 0), duration) / max(duration, 0.001)) * width
                let endX = CGFloat(min(max(trimEnd, 0), duration) / max(duration, 0.001)) * width
                ZStack(alignment: .topLeading) {
                    RoundedRectangle(cornerRadius: 8)
                        .fill(Color.white.opacity(0.12))
                        .frame(width: width, height: trackHeight)
                        .position(x: width / 2, y: midY)
                    RoundedRectangle(cornerRadius: 6)
                        .fill(PopopxPalette.success.opacity(0.22))
                        .overlay(
                            RoundedRectangle(cornerRadius: 6)
                                .stroke(PopopxPalette.success, lineWidth: 2)
                        )
                        .frame(width: max(0, endX - startX), height: trackHeight)
                        .position(x: (startX + endX) / 2, y: midY)
                        .contentShape(Rectangle())
                        .gesture(bodyGesture(width: width, secondsPerPoint: secondsPerPoint))
                    trimHandle(symbol: "chevron.left")
                        .position(x: max(12, min(width - 12, startX)), y: midY)
                        .gesture(startGesture(secondsPerPoint: secondsPerPoint))
                    trimHandle(symbol: "chevron.right")
                        .position(x: max(12, min(width - 12, endX)), y: midY)
                        .gesture(endGesture(secondsPerPoint: secondsPerPoint))
                }
                .frame(width: width, height: height)
            }
            .frame(height: 44)
        }
    }

    private func trimHandle(symbol: String) -> some View {
        RoundedRectangle(cornerRadius: 6)
            .fill(PopopxPalette.success)
            .frame(width: 22, height: 40)
            .overlay(
                Image(systemName: symbol)
                    .font(.system(size: 10, weight: .bold))
                    .foregroundStyle(PopopxPalette.onSuccess)
            )
            .contentShape(Rectangle())
    }

    private func startGesture(secondsPerPoint: Double) -> some Gesture {
        DragGesture()
            .onChanged { value in
                if dragOrigin == nil {
                    dragOrigin = (trimStart, trimEnd)
                }
                guard let origin = dragOrigin else { return }
                let minimumGap = min(max(0.02, minimumDuration), max(0.02, origin.end))
                let proposed = origin.start + Double(value.translation.width) * secondsPerPoint
                trimStart = min(max(0, proposed), max(0, origin.end - minimumGap))
            }
            .onEnded { _ in
                dragOrigin = nil
            }
    }

    private func endGesture(secondsPerPoint: Double) -> some Gesture {
        DragGesture()
            .onChanged { value in
                if dragOrigin == nil {
                    dragOrigin = (trimStart, trimEnd)
                }
                guard let origin = dragOrigin else { return }
                let minimumGap = min(max(0.02, minimumDuration), max(0.02, duration - origin.start))
                let proposed = origin.end + Double(value.translation.width) * secondsPerPoint
                trimEnd = max(min(duration, proposed), min(duration, origin.start + minimumGap))
            }
            .onEnded { _ in
                dragOrigin = nil
            }
    }

    private func bodyGesture(width: CGFloat, secondsPerPoint: Double) -> some Gesture {
        DragGesture()
            .onChanged { value in
                if dragOrigin == nil {
                    dragOrigin = (trimStart, trimEnd)
                }
                guard let origin = dragOrigin else { return }
                let length = origin.end - origin.start
                let proposed = origin.start + Double(value.translation.width) * secondsPerPoint
                let clamped = min(max(0, proposed), max(0, duration - length))
                trimStart = clamped
                trimEnd = min(duration, clamped + length)
            }
            .onEnded { _ in
                dragOrigin = nil
            }
    }

    private func formatTime(_ seconds: Double) -> String {
        let total = max(0, Int(seconds.rounded()))
        return String(format: "%d:%02d", total / 60, total % 60)
    }
}
