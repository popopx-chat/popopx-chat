//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
// POPOPX media pre-send editing models, renderer, video exporter and privacy gate.
//

import AVFoundation
import CoreImage
import Foundation
import ImageIO
import UIKit
import UniformTypeIdentifiers
import Vision

// MARK: - Palette / options

enum PopopxBrushColor: String, CaseIterable, Identifiable {
    case red, orange, yellow, green, blue, purple, white, black

    var id: String { rawValue }

    var uiColor: UIColor {
        switch self {
        case .red: return UIColor(red: 1.0, green: 0.23, blue: 0.19, alpha: 1)
        case .orange: return UIColor(red: 1.0, green: 0.58, blue: 0.0, alpha: 1)
        case .yellow: return UIColor(red: 1.0, green: 0.8, blue: 0.0, alpha: 1)
        case .green: return UIColor(red: 0.2, green: 0.78, blue: 0.35, alpha: 1)
        case .blue: return UIColor(red: 0.0, green: 0.48, blue: 1.0, alpha: 1)
        case .purple: return UIColor(red: 0.69, green: 0.32, blue: 0.87, alpha: 1)
        case .white: return .white
        case .black: return .black
        }
    }
}

enum PopopxTextColor: String, CaseIterable, Identifiable {
    case white, black, red, yellow, blue, green

    var id: String { rawValue }

    var uiColor: UIColor {
        switch self {
        case .white: return .white
        case .black: return .black
        case .red: return UIColor(red: 1.0, green: 0.23, blue: 0.19, alpha: 1)
        case .yellow: return UIColor(red: 1.0, green: 0.8, blue: 0.0, alpha: 1)
        case .blue: return UIColor(red: 0.0, green: 0.48, blue: 1.0, alpha: 1)
        case .green: return UIColor(red: 0.2, green: 0.78, blue: 0.35, alpha: 1)
        }
    }
}

enum PopopxTextBackground: String, CaseIterable, Identifiable {
    case black, white

    var id: String { rawValue }

    var uiColor: UIColor {
        switch self {
        case .black: return UIColor.black.withAlphaComponent(0.55)
        case .white: return UIColor.white.withAlphaComponent(0.72)
        }
    }
}

enum PopopxMosaicStyle: String, CaseIterable, Identifiable {
    case gaussian, pixelated

    var id: String { rawValue }

    var labelKey: String {
        switch self {
        case .gaussian: return "Gaussian"
        case .pixelated: return "Pixelate"
        }
    }
}

enum PopopxCropAspect: String, CaseIterable, Identifiable {
    case free, square, fourThree, sixteenNine

    var id: String { rawValue }

    var labelKey: String {
        switch self {
        case .free: return "Free"
        case .square: return "1:1"
        case .fourThree: return "4:3"
        case .sixteenNine: return "16:9"
        }
    }

    var ratio: CGFloat? {
        switch self {
        case .free: return nil
        case .square: return 1
        case .fourThree: return 4.0 / 3.0
        case .sixteenNine: return 16.0 / 9.0
        }
    }
}

// MARK: - Edit state

struct PopopxBrushStroke: Identifiable, Equatable {
    let id: UUID
    var color: PopopxBrushColor
    var lineWidth: CGFloat
    var points: [CGPoint]

    init(id: UUID = UUID(), color: PopopxBrushColor, lineWidth: CGFloat, points: [CGPoint] = []) {
        self.id = id
        self.color = color
        self.lineWidth = lineWidth
        self.points = points
    }
}

struct PopopxMosaicStroke: Identifiable, Equatable {
    let id: UUID
    var style: PopopxMosaicStyle
    var radius: CGFloat
    var points: [CGPoint]

    init(id: UUID = UUID(), style: PopopxMosaicStyle, radius: CGFloat, points: [CGPoint] = []) {
        self.id = id
        self.style = style
        self.radius = radius
        self.points = points
    }
}

struct PopopxTextAnnotation: Identifiable, Equatable {
    let id: UUID
    var text: String
    var center: CGPoint
    var scale: CGFloat
    var rotation: CGFloat
    var color: PopopxTextColor
    var background: PopopxTextBackground

    init(
        id: UUID = UUID(),
        text: String,
        center: CGPoint = CGPoint(x: 0.5, y: 0.5),
        scale: CGFloat = 1,
        rotation: CGFloat = 0,
        color: PopopxTextColor = .white,
        background: PopopxTextBackground = .black
    ) {
        self.id = id
        self.text = text
        self.center = center
        self.scale = scale
        self.rotation = rotation
        self.color = color
        self.background = background
    }
}

struct PopopxImageEditState: Equatable {
    var rotationQuarterTurns: Int = 0
    var cropRect: CGRect = CGRect(x: 0, y: 0, width: 1, height: 1)
    var cropAspect: PopopxCropAspect = .free
    var strokes: [PopopxBrushStroke] = []
    var mosaics: [PopopxMosaicStroke] = []
    var texts: [PopopxTextAnnotation] = []
    var aiMarkRects: [CGRect] = []
}

// MARK: - AI-generated mark detection

enum PopopxAIMarkDetector {
    static func normalizedText(_ text: String) -> String {
        String(text.lowercased().filter { $0.isLetter || $0.isNumber })
    }

    static func isAIMarkText(_ text: String) -> Bool {
        let compact = normalizedText(text)
        guard !compact.isEmpty else { return false }
        if compact.contains("aigc") { return true }
        if compact.contains("ai生成") || compact.contains("al生成") || compact.contains("a1生成") { return true }
        if compact.contains("人工智能生成") { return true }
        if compact.contains("ai创作") || compact.contains("ai绘制") || compact.contains("ai合成") || compact.contains("ai绘图") { return true }
        if compact.contains("aigenerated") || compact.contains("generatedbyai") || compact.contains("generatedwithai")
            || compact.contains("createdbyai") || compact.contains("createdwithai") || compact.contains("madewithai") {
            return true
        }
        if compact.contains("生成") && (compact.contains("ai") || compact.contains("人工") || compact.contains("智能")) {
            return true
        }
        return compact.contains("generated") && (compact.hasSuffix("ai") || compact.hasPrefix("ai") || compact.contains("withai") || compact.contains("byai"))
    }

    static func expandedMarkRect(_ rect: CGRect) -> CGRect {
        let unit = CGRect(x: 0, y: 0, width: 1, height: 1)
        let standardized = rect.standardized.intersection(unit)
        guard !standardized.isNull, standardized.width > 0, standardized.height > 0 else { return .zero }
        // Vision reports the glyph box, but a badge is a pill drawn around it with its own padding, and
        // measured badges overhang the glyphs by more than half the text width. Under-expanding leaves a
        // dark sliver of the mark behind, which defeats the point of the tool.
        let padX = max(0.030, standardized.width * 0.75)
        let padY = max(0.024, standardized.height * 0.90)
        return standardized.insetBy(dx: -padX, dy: -padY).intersection(unit)
    }

    static func mergedMarkRects(_ rects: [CGRect]) -> [CGRect] {
        var merged: [CGRect] = []
        for raw in rects {
            var candidate = raw.standardized.intersection(CGRect(x: 0, y: 0, width: 1, height: 1))
            guard !candidate.isNull, !candidate.isEmpty else { continue }
            var didMerge = true
            while didMerge {
                didMerge = false
                for index in merged.indices.reversed() {
                    let other = merged[index]
                    let padX = max(0.012, other.width * 0.5)
                    let padY = max(0.012, other.height * 0.5)
                    if other.insetBy(dx: -padX, dy: -padY).intersects(candidate) {
                        candidate = candidate.union(other)
                        merged.remove(at: index)
                        didMerge = true
                        break
                    }
                }
            }
            merged.append(candidate)
        }
        return merged
    }

    static func detectMarkRects(in source: UIImage) async -> [CGRect] {
        let image = detectionImage(from: source)
        guard let cgImage = image.cgImage else { return [] }
        return await Task.detached(priority: .userInitiated) { () -> [CGRect] in
            let request = VNRecognizeTextRequest()
            request.recognitionLevel = .accurate
            request.usesLanguageCorrection = false
            request.automaticallyDetectsLanguage = true
            request.recognitionLanguages = ["zh-Hans", "en-US"]
            request.minimumTextHeight = 0.006
            let handler = VNImageRequestHandler(cgImage: cgImage, orientation: .up, options: [:])
            do {
                try handler.perform([request])
            } catch {
                return []
            }
            var candidates: [(text: String, rect: CGRect)] = []
            for observation in request.results ?? [] {
                guard let candidate = observation.topCandidates(1).first, candidate.confidence >= 0.25 else { continue }
                let box = observation.boundingBox
                let topLeftRect = CGRect(
                    x: box.minX,
                    y: 1 - box.maxY,
                    width: box.width,
                    height: box.height
                )
                candidates.append((candidate.string, topLeftRect))
            }
            var matches: [CGRect] = []
            for item in candidates where isAIMarkText(item.text) {
                matches.append(expandedMarkRect(item.rect))
            }
            if candidates.count >= 2 {
                for i in candidates.indices {
                    for j in candidates.indices where j > i {
                        let first = candidates[i]
                        let second = candidates[j]
                        let gapX = max(0, max(first.rect.minX, second.rect.minX) - min(first.rect.maxX, second.rect.maxX))
                        let gapY = max(0, max(first.rect.minY, second.rect.minY) - min(first.rect.maxY, second.rect.maxY))
                        let height = max(first.rect.height, second.rect.height)
                        guard gapX <= max(0.04, height * 1.5), gapY <= max(0.025, height * 0.75) else { continue }
                        if isAIMarkText(first.text + second.text) || isAIMarkText(second.text + first.text) {
                            matches.append(expandedMarkRect(first.rect.union(second.rect)))
                        }
                    }
                }
            }
            return mergedMarkRects(matches)
        }.value
    }

    private static func detectionImage(from source: UIImage) -> UIImage {
        let upright = PopopxImageEditorRenderer.uprightImage(source)
        let size = upright.size
        let maxDimension: CGFloat = 2048
        let longest = max(size.width, size.height)
        guard longest > maxDimension else { return upright }
        let scale = maxDimension / longest
        let target = CGSize(
            width: max(1, (size.width * scale).rounded()),
            height: max(1, (size.height * scale).rounded())
        )
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        return UIGraphicsImageRenderer(size: target, format: format).image { _ in
            upright.draw(in: CGRect(origin: .zero, size: target))
        }
    }
}

// MARK: - Image renderer

enum PopopxImageEditorRenderer {
    private static let ciContext = CIContext(options: [.useSoftwareRenderer: false])

    static func uprightImage(_ image: UIImage) -> UIImage {
        let target = orientedPixelSize(of: image)
        guard image.imageOrientation != .up || image.scale != 1 || image.cgImage == nil
                || CGSize(width: image.cgImage?.width ?? 0, height: image.cgImage?.height ?? 0) != target else {
            return image
        }
        let renderer = UIGraphicsImageRenderer(size: target, format: rendererFormat())
        return renderer.image { _ in
            image.draw(in: CGRect(origin: .zero, size: target))
        }
    }

    static func orientedPixelSize(of image: UIImage) -> CGSize {
        let rawWidth = image.cgImage?.width ?? Int((image.size.width * image.scale).rounded())
        let rawHeight = image.cgImage?.height ?? Int((image.size.height * image.scale).rounded())
        switch image.imageOrientation {
        case .left, .right, .leftMirrored, .rightMirrored:
            return CGSize(width: max(1, rawHeight), height: max(1, rawWidth))
        default:
            return CGSize(width: max(1, rawWidth), height: max(1, rawHeight))
        }
    }

    static func rotatedSize(for source: UIImage, quarterTurns: Int) -> CGSize {
        let size = orientedPixelSize(of: source)
        return normalizedQuarterTurns(quarterTurns) % 2 == 0
            ? size
            : CGSize(width: size.height, height: size.width)
    }

    static func aspectFitRect(imageSize: CGSize, in bounds: CGSize) -> CGRect {
        guard imageSize.width > 0, imageSize.height > 0, bounds.width > 0, bounds.height > 0 else {
            return CGRect(origin: .zero, size: bounds)
        }
        let scale = min(bounds.width / imageSize.width, bounds.height / imageSize.height)
        let size = CGSize(width: imageSize.width * scale, height: imageSize.height * scale)
        return CGRect(
            x: (bounds.width - size.width) / 2,
            y: (bounds.height - size.height) / 2,
            width: size.width,
            height: size.height
        )
    }

    static func rotatingStateClockwise(_ state: PopopxImageEditState) -> PopopxImageEditState {
        var next = state
        next.rotationQuarterTurns = normalizedQuarterTurns(state.rotationQuarterTurns + 1)
        next.cropRect = rotatedCropRect(state.cropRect, clockwiseQuarterTurns: 1)
        next.cropAspect = .free
        let rotatePoint: (CGPoint) -> CGPoint = { point in
            CGPoint(
                x: min(max(1 - point.y, 0), 1),
                y: min(max(point.x, 0), 1)
            )
        }
        next.strokes = state.strokes.map { stroke in
            var copy = stroke
            copy.points = stroke.points.map(rotatePoint)
            return copy
        }
        next.mosaics = state.mosaics.map { stroke in
            var copy = stroke
            copy.points = stroke.points.map(rotatePoint)
            return copy
        }
        next.texts = state.texts.map { annotation in
            var copy = annotation
            copy.center = rotatePoint(annotation.center)
            copy.rotation = annotation.rotation + .pi / 2
            return copy
        }
        next.aiMarkRects = state.aiMarkRects.map { rotatedCropRect($0, clockwiseQuarterTurns: 1) }
        return next
    }

    static func render(
        state: PopopxImageEditState,
        source: UIImage,
        maxOutputDimension: Int? = nil,
        applyCrop: Bool = true,
        includeText: Bool = true
    ) -> UIImage {
        var base = uprightImage(source)
        if let maxOutputDimension, maxOutputDimension > 0 {
            base = downscaled(base, maxDimension: maxOutputDimension)
        }
        let rotated = rotatedImage(base, quarterTurns: state.rotationQuarterTurns)
        let cleaned = applyingAIMarkRemovals(to: rotated, rects: state.aiMarkRects)
        let mosaicked = applyingMosaics(to: cleaned, strokes: state.mosaics)
        let fullSize = mosaicked.size
        let crop = applyCrop ? clampedCropRect(state.cropRect) : CGRect(x: 0, y: 0, width: 1, height: 1)
        let cropOriginX = crop.minX * fullSize.width
        let cropOriginY = crop.minY * fullSize.height
        let outSize: CGSize
        if applyCrop && (crop.minX != 0 || crop.minY != 0 || crop.width != 1 || crop.height != 1) {
            outSize = CGSize(
                width: max(1, (crop.width * fullSize.width).rounded()),
                height: max(1, (crop.height * fullSize.height).rounded())
            )
        } else {
            outSize = fullSize
        }
        let renderer = UIGraphicsImageRenderer(size: outSize, format: rendererFormat())
        return renderer.image { context in
            let cg = context.cgContext
            mosaicked.draw(in: CGRect(x: -cropOriginX, y: -cropOriginY, width: fullSize.width, height: fullSize.height))
            for stroke in state.strokes {
                draw(stroke: stroke, cg: cg, fullSize: fullSize, originX: cropOriginX, originY: cropOriginY)
            }
            if includeText {
                for annotation in state.texts {
                    draw(annotation: annotation, cg: cg, fullSize: fullSize, originX: cropOriginX, originY: cropOriginY)
                }
            }
        }
    }

    static func clampedCropRect(_ rect: CGRect) -> CGRect {
        let unit = CGRect(x: 0, y: 0, width: 1, height: 1)
        guard rect.minX.isFinite, rect.minY.isFinite, rect.width.isFinite, rect.height.isFinite else {
            return unit
        }
        let standardized = rect.standardized
        var clipped = standardized.intersection(unit)
        if clipped.isNull || clipped.isEmpty {
            return unit
        }
        if clipped.width < 0.01 || clipped.height < 0.01 {
            return unit
        }
        clipped.origin.x = min(max(clipped.origin.x, 0), 1 - clipped.width)
        clipped.origin.y = min(max(clipped.origin.y, 0), 1 - clipped.height)
        return clipped
    }

    static func centeredCropRect(aspect: PopopxCropAspect, imageSize: CGSize) -> CGRect {
        guard let ratio = aspect.ratio, imageSize.width > 0, imageSize.height > 0 else {
            return CGRect(x: 0, y: 0, width: 1, height: 1)
        }
        let imageRatio = imageSize.width / imageSize.height
        if ratio <= imageRatio {
            let width = ratio / imageRatio
            return CGRect(x: (1 - width) / 2, y: 0, width: width, height: 1)
        } else {
            let height = imageRatio / ratio
            return CGRect(x: 0, y: (1 - height) / 2, width: 1, height: height)
        }
    }

    static func rotatedCropRect(_ rect: CGRect, clockwiseQuarterTurns turns: Int) -> CGRect {
        let k = normalizedQuarterTurns(turns)
        var result = clampedCropRect(rect)
        if k == 0 { return result }
        for _ in 0..<k {
            result = CGRect(x: 1 - result.maxY, y: result.minX, width: result.height, height: result.width)
        }
        return clampedCropRect(result)
    }

    static func normalizedQuarterTurns(_ turns: Int) -> Int {
        ((turns % 4) + 4) % 4
    }

    static func cgImage(from image: UIImage) -> CGImage? {
        if let cg = image.cgImage { return cg }
        return uprightImage(image).cgImage
    }

    // MARK: Private pipeline

    private static func rendererFormat(opaque: Bool = false) -> UIGraphicsImageRendererFormat {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = opaque
        return format
    }

    private static func downscaled(_ image: UIImage, maxDimension: Int) -> UIImage {
        let size = image.size
        let longest = max(size.width, size.height)
        guard longest > CGFloat(maxDimension) else { return image }
        let scale = CGFloat(maxDimension) / longest
        let target = CGSize(
            width: max(1, (size.width * scale).rounded()),
            height: max(1, (size.height * scale).rounded())
        )
        let renderer = UIGraphicsImageRenderer(size: target, format: rendererFormat())
        return renderer.image { _ in
            image.draw(in: CGRect(origin: .zero, size: target))
        }
    }

    private static func rotatedImage(_ image: UIImage, quarterTurns: Int) -> UIImage {
        let k = normalizedQuarterTurns(quarterTurns)
        guard k != 0 else { return image }
        let size = image.size
        let outSize = k % 2 == 0 ? size : CGSize(width: size.height, height: size.width)
        let renderer = UIGraphicsImageRenderer(size: outSize, format: rendererFormat())
        return renderer.image { context in
            let cg = context.cgContext
            cg.translateBy(x: outSize.width / 2, y: outSize.height / 2)
            cg.rotate(by: CGFloat(k) * .pi / 2)
            cg.translateBy(x: -size.width / 2, y: -size.height / 2)
            image.draw(in: CGRect(origin: .zero, size: size))
        }
    }

    private static func applyingMosaics(to image: UIImage, strokes: [PopopxMosaicStroke]) -> UIImage {
        guard !strokes.isEmpty, let cgImage = cgImage(from: image) else { return image }
        let fullSize = image.size
        let minDimension = min(fullSize.width, fullSize.height)
        var cache: [String: UIImage] = [:]
        let renderer = UIGraphicsImageRenderer(size: fullSize, format: rendererFormat())
        return renderer.image { context in
            let cg = context.cgContext
            image.draw(in: CGRect(origin: .zero, size: fullSize))
            for stroke in strokes where !stroke.points.isEmpty {
                let radius = max(1, stroke.radius * minDimension)
                let key = "\(stroke.style.rawValue)-\(Int(radius.rounded()))"
                let filtered: UIImage
                if let cached = cache[key] {
                    filtered = cached
                } else if let produced = filteredImage(cgImage, style: stroke.style, radius: radius) {
                    cache[key] = produced
                    filtered = produced
                } else {
                    continue
                }
                let clipPath = mosaicClipPath(for: stroke, radius: radius, fullSize: fullSize)
                cg.saveGState()
                cg.addPath(clipPath)
                cg.clip()
                filtered.draw(in: CGRect(origin: .zero, size: fullSize))
                cg.restoreGState()
            }
        }
    }

    private static func applyingAIMarkRemovals(to image: UIImage, rects: [CGRect]) -> UIImage {
        guard !rects.isEmpty else { return image }
        let bounds = CGRect(origin: .zero, size: image.size)
        guard bounds.width >= 2, bounds.height >= 2 else { return image }
        let sourceCG: CGImage
        if let cg = image.cgImage,
           cg.width == Int(bounds.width.rounded()),
           cg.height == Int(bounds.height.rounded()) {
            sourceCG = cg
        } else if let rendered = UIGraphicsImageRenderer(size: image.size, format: rendererFormat()).image(actions: { _ in
            image.draw(in: bounds)
        }).cgImage {
            sourceCG = rendered
        } else {
            return image
        }
        let renderer = UIGraphicsImageRenderer(size: image.size, format: rendererFormat())
        return renderer.image { _ in
            image.draw(in: bounds)
            for rect in rects {
                guard let target = aiMarkTargetRect(rect, bounds: bounds) else { continue }
                guard let patch = aiMarkPatch(source: sourceCG, target: target, bounds: bounds) else { continue }
                let feather = max(1, min(target.width, target.height) * 0.10)
                (featheredPatch(patch, feather: feather) ?? patch).draw(in: target)
            }
        }
    }

    private struct RGBAPixels {
        let width: Int
        let height: Int
        let bytes: [UInt8]
    }

    private static func rgbaPixels(of cg: CGImage, rect: CGRect) -> RGBAPixels? {
        let integral = CGRect(
            x: Int(rect.minX.rounded()),
            y: Int(rect.minY.rounded()),
            width: Int(rect.width.rounded()),
            height: Int(rect.height.rounded())
        )
        guard integral.width > 0, integral.height > 0, let crop = cg.cropping(to: integral) else { return nil }
        let w = crop.width
        let h = crop.height
        guard w > 0, h > 0 else { return nil }
        var bytes = [UInt8](repeating: 0, count: w * h * 4)
        let ok = bytes.withUnsafeMutableBytes { raw -> Bool in
            guard let context = CGContext(
                data: raw.baseAddress,
                width: w,
                height: h,
                bitsPerComponent: 8,
                bytesPerRow: w * 4,
                space: CGColorSpaceCreateDeviceRGB(),
                bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
            ) else { return false }
            context.draw(crop, in: CGRect(x: 0, y: 0, width: w, height: h))
            return true
        }
        return ok ? RGBAPixels(width: w, height: h, bytes: bytes) : nil
    }

    private static func aiMarkPatch(source cg: CGImage, target: CGRect, bounds: CGRect) -> UIImage? {
        let candidates = [
            target.offsetBy(dx: 0, dy: -target.height),
            target.offsetBy(dx: -target.width, dy: 0),
            target.offsetBy(dx: target.width, dy: 0),
            target.offsetBy(dx: 0, dy: target.height),
        ]
        guard let targetPixels = rgbaPixels(of: cg, rect: target) else { return nil }
        var best: (RGBAPixels, Double)?
        for candidate in candidates where bounds.contains(candidate) {
            guard let sourcePixels = rgbaPixels(of: cg, rect: candidate) else { continue }
            let score = boundaryDifference(target: targetPixels, source: sourcePixels)
            if best == nil || score < best!.1 {
                best = (sourcePixels, score)
            }
        }
        guard let sourcePixels = best?.0 else { return nil }
        guard let corrected = colorCorrectedPixels(target: targetPixels, source: sourcePixels) else { return nil }
        let data = Data(corrected)
        guard let provider = CGDataProvider(data: data as CFData) else { return nil }
        guard let image = CGImage(
            width: targetPixels.width,
            height: targetPixels.height,
            bitsPerComponent: 8,
            bitsPerPixel: 32,
            bytesPerRow: targetPixels.width * 4,
            space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.premultipliedLast.rawValue),
            provider: provider,
            decode: nil,
            shouldInterpolate: false,
            intent: .defaultIntent
        ) else { return nil }
        return UIImage(cgImage: image)
    }

    private static func boundaryDifference(target: RGBAPixels, source: RGBAPixels) -> Double {
        guard target.width == source.width, target.height == source.height else { return .greatestFiniteMagnitude }
        let w = target.width
        let h = target.height
        var sum = 0.0
        var count = 0
        func add(_ x: Int, _ y: Int) {
            let i = (y * w + x) * 4
            for c in 0..<3 {
                sum += abs(Double(target.bytes[i + c]) - Double(source.bytes[i + c]))
            }
            count += 3
        }
        for x in 0..<w {
            add(x, 0)
            if h > 1 { add(x, h - 1) }
        }
        if h > 2 {
            for y in 1..<(h - 1) {
                add(0, y)
                if w > 1 { add(w - 1, y) }
            }
        }
        return count > 0 ? sum / Double(count) : 0
    }

    private static func colorCorrectedPixels(target: RGBAPixels, source: RGBAPixels) -> [UInt8]? {
        guard target.width == source.width, target.height == source.height else { return nil }
        let w = target.width
        let h = target.height
        guard w > 0, h > 0 else { return nil }
        func averageDelta(_ points: [(Int, Int)]) -> [Double] {
            var sum = [0.0, 0.0, 0.0]
            for (x, y) in points {
                let i = (y * w + x) * 4
                for c in 0..<3 {
                    sum[c] += Double(target.bytes[i + c]) - Double(source.bytes[i + c])
                }
            }
            let n = Double(max(points.count, 1))
            return sum.map { $0 / n }
        }
        let top = averageDelta((0..<w).map { ($0, 0) })
        let bottom = averageDelta((0..<w).map { ($0, h - 1) })
        let left = averageDelta((0..<h).map { (0, $0) })
        let right = averageDelta((0..<h).map { (w - 1, $0) })
        let tl = (0..<3).map { (top[$0] + left[$0]) / 2 }
        let tr = (0..<3).map { (top[$0] + right[$0]) / 2 }
        let bl = (0..<3).map { (bottom[$0] + left[$0]) / 2 }
        let br = (0..<3).map { (bottom[$0] + right[$0]) / 2 }
        var out = source.bytes
        for y in 0..<h {
            let ty = h > 1 ? Double(y) / Double(h - 1) : 0.5
            for x in 0..<w {
                let tx = w > 1 ? Double(x) / Double(w - 1) : 0.5
                let w00 = (1 - tx) * (1 - ty)
                let w10 = tx * (1 - ty)
                let w01 = (1 - tx) * ty
                let w11 = tx * ty
                let i = (y * w + x) * 4
                for c in 0..<3 {
                    let offset = w00 * tl[c] + w10 * tr[c] + w01 * bl[c] + w11 * br[c]
                    let value = Double(source.bytes[i + c]) + offset
                    out[i + c] = UInt8(min(255, max(0, value)).rounded())
                }
                out[i + 3] = source.bytes[i + 3]
            }
        }
        return out
    }

    private static func aiMarkTargetRect(_ normalized: CGRect, bounds: CGRect) -> CGRect? {
        let clipped = normalized.standardized.intersection(CGRect(x: 0, y: 0, width: 1, height: 1))
        guard !clipped.isNull, clipped.width > 0.005, clipped.height > 0.005 else { return nil }
        let raw = CGRect(
            x: clipped.minX * bounds.width,
            y: clipped.minY * bounds.height,
            width: clipped.width * bounds.width,
            height: clipped.height * bounds.height
        )
        let integral = CGRect(
            x: floor(raw.minX),
            y: floor(raw.minY),
            width: ceil(raw.maxX) - floor(raw.minX),
            height: ceil(raw.maxY) - floor(raw.minY)
        ).intersection(bounds)
        guard integral.width >= 2, integral.height >= 2 else { return nil }
        return integral
    }

    private static func featheredPatch(_ patch: UIImage, feather: CGFloat) -> UIImage? {
        guard let cg = patch.cgImage else { return patch }
        let extent = CGRect(x: 0, y: 0, width: cg.width, height: cg.height)
        let f = max(1, min(feather, min(extent.width, extent.height) / 2 - 1))
        let maskImage = UIGraphicsImageRenderer(size: extent.size, format: rendererFormat()).image { ctx in
            let cgCtx = ctx.cgContext
            let colors = [
                UIColor.white.withAlphaComponent(0).cgColor,
                UIColor.white.withAlphaComponent(1).cgColor,
            ] as CFArray
            guard let gradient = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: colors, locations: [0, 1])
            else { return }
            let w = extent.width
            let h = extent.height
            cgCtx.setFillColor(UIColor.white.cgColor)
            cgCtx.fill(extent.insetBy(dx: f, dy: f))
            cgCtx.saveGState()
            cgCtx.clip(to: CGRect(x: 0, y: 0, width: w, height: f))
            cgCtx.drawLinearGradient(gradient, start: CGPoint(x: 0, y: 0), end: CGPoint(x: 0, y: f), options: [])
            cgCtx.restoreGState()
            cgCtx.saveGState()
            cgCtx.clip(to: CGRect(x: 0, y: h - f, width: w, height: f))
            cgCtx.drawLinearGradient(gradient, start: CGPoint(x: 0, y: h), end: CGPoint(x: 0, y: h - f), options: [])
            cgCtx.restoreGState()
            cgCtx.saveGState()
            cgCtx.clip(to: CGRect(x: 0, y: 0, width: f, height: h))
            cgCtx.drawLinearGradient(gradient, start: CGPoint(x: 0, y: 0), end: CGPoint(x: f, y: 0), options: [])
            cgCtx.restoreGState()
            cgCtx.saveGState()
            cgCtx.clip(to: CGRect(x: w - f, y: 0, width: f, height: h))
            cgCtx.drawLinearGradient(gradient, start: CGPoint(x: w, y: 0), end: CGPoint(x: w - f, y: 0), options: [])
            cgCtx.restoreGState()
        }
        guard let maskCG = maskImage.cgImage else { return patch }
        let patchCI = CIImage(cgImage: cg)
        let clear = CIImage(color: CIColor(red: 0, green: 0, blue: 0, alpha: 0)).cropped(to: extent)
        guard let filter = CIFilter(name: "CIBlendWithMask") else { return patch }
        filter.setValue(patchCI, forKey: kCIInputImageKey)
        filter.setValue(clear, forKey: kCIInputBackgroundImageKey)
        filter.setValue(CIImage(cgImage: maskCG), forKey: kCIInputMaskImageKey)
        guard let output = filter.outputImage, let outCG = ciContext.createCGImage(output, from: extent) else {
            return patch
        }
        return UIImage(cgImage: outCG)
    }

    private static func mosaicClipPath(for stroke: PopopxMosaicStroke, radius: CGFloat, fullSize: CGSize) -> CGPath {
        if stroke.points.count == 1, let point = stroke.points.first {
            let center = CGPoint(x: point.x * fullSize.width, y: point.y * fullSize.height)
            return CGPath(
                ellipseIn: CGRect(x: center.x - radius, y: center.y - radius, width: radius * 2, height: radius * 2),
                transform: nil
            )
        }
        let path = UIBezierPath()
        for (index, point) in stroke.points.enumerated() {
            let mapped = CGPoint(x: point.x * fullSize.width, y: point.y * fullSize.height)
            if index == 0 {
                path.move(to: mapped)
            } else {
                path.addLine(to: mapped)
            }
        }
        return path.cgPath.copy(
            strokingWithWidth: max(2, radius * 2),
            lineCap: .round,
            lineJoin: .round,
            miterLimit: 10
        )
    }

    private static func filteredImage(_ cgImage: CGImage, style: PopopxMosaicStyle, radius: CGFloat) -> UIImage? {
        let extent = CGRect(x: 0, y: 0, width: cgImage.width, height: cgImage.height)
        var input = CIImage(cgImage: cgImage)
        switch style {
        case .gaussian:
            guard let filter = CIFilter(name: "CIGaussianBlur") else { return nil }
            filter.setValue(input.clampedToExtent(), forKey: kCIInputImageKey)
            filter.setValue(max(1, radius), forKey: kCIInputRadiusKey)
            guard let output = filter.outputImage?.cropped(to: extent) else { return nil }
            input = output
        case .pixelated:
            guard let filter = CIFilter(name: "CIPixellate") else { return nil }
            filter.setValue(input.clampedToExtent(), forKey: kCIInputImageKey)
            filter.setValue(max(2, radius), forKey: kCIInputScaleKey)
            filter.setValue(CIVector(x: extent.midX, y: extent.midY), forKey: kCIInputCenterKey)
            guard let output = filter.outputImage?.cropped(to: extent) else { return nil }
            input = output
        }
        guard let outputCG = ciContext.createCGImage(input, from: extent) else { return nil }
        return UIImage(cgImage: outputCG)
    }

    private static func draw(stroke: PopopxBrushStroke, cg: CGContext, fullSize: CGSize, originX: CGFloat, originY: CGFloat) {
        guard !stroke.points.isEmpty else { return }
        let minDimension = min(fullSize.width, fullSize.height)
        let lineWidth = max(1, stroke.lineWidth * minDimension)
        let color = stroke.color.uiColor
        let mappedPoints = stroke.points.map {
            CGPoint(x: $0.x * fullSize.width - originX, y: $0.y * fullSize.height - originY)
        }
        if mappedPoints.count == 1, let center = mappedPoints.first {
            let radius = lineWidth / 2
            color.setFill()
            UIBezierPath(ovalIn: CGRect(x: center.x - radius, y: center.y - radius, width: lineWidth, height: lineWidth)).fill()
            return
        }
        let path = UIBezierPath()
        path.lineWidth = lineWidth
        path.lineCapStyle = .round
        path.lineJoinStyle = .round
        path.move(to: mappedPoints[0])
        for point in mappedPoints.dropFirst() {
            path.addLine(to: point)
        }
        color.setStroke()
        path.stroke()
    }

    private static func draw(annotation: PopopxTextAnnotation, cg: CGContext, fullSize: CGSize, originX: CGFloat, originY: CGFloat) {
        let minDimension = min(fullSize.width, fullSize.height)
        let fontSize = max(8, minDimension * 0.065 * max(0.2, annotation.scale))
        let font = UIFont.systemFont(ofSize: fontSize, weight: .semibold)
        let paragraph = NSMutableParagraphStyle()
        paragraph.alignment = .center
        paragraph.lineBreakMode = .byWordWrapping
        let attributes: [NSAttributedString.Key: Any] = [
            .font: font,
            .foregroundColor: annotation.color.uiColor,
            .paragraphStyle: paragraph,
        ]
        let text = annotation.text.isEmpty ? " " : annotation.text
        let maxTextWidth = max(fontSize * 2, fullSize.width * 0.78)
        let bounding = (text as NSString).boundingRect(
            with: CGSize(width: maxTextWidth, height: .greatestFiniteMagnitude),
            options: [.usesLineFragmentOrigin, .usesFontLeading],
            attributes: attributes,
            context: nil
        )
        let textSize = CGSize(width: ceil(bounding.width) + 2, height: ceil(bounding.height) + 2)
        let padding = max(4, fontSize * 0.3)
        let boxSize = CGSize(width: textSize.width + padding * 2, height: textSize.height + padding * 2)
        let center = CGPoint(
            x: annotation.center.x * fullSize.width - originX,
            y: annotation.center.y * fullSize.height - originY
        )
        cg.saveGState()
        cg.translateBy(x: center.x, y: center.y)
        cg.rotate(by: annotation.rotation)
        let boxRect = CGRect(x: -boxSize.width / 2, y: -boxSize.height / 2, width: boxSize.width, height: boxSize.height)
        annotation.background.uiColor.setFill()
        UIBezierPath(roundedRect: boxRect, cornerRadius: max(4, fontSize * 0.28)).fill()
        let textRect = CGRect(x: -textSize.width / 2, y: -textSize.height / 2, width: textSize.width, height: textSize.height)
        (text as NSString).draw(
            with: textRect,
            options: [.usesLineFragmentOrigin, .usesFontLeading],
            attributes: attributes,
            context: nil
        )
        cg.restoreGState()
    }
}

// MARK: - Video edit state & exporter

struct PopopxVideoEditState: Equatable {
    static let minimumTrimDuration: Double = 0.2

    var duration: Double
    var trimStart: Double
    var trimEnd: Double
    var rotationQuarterTurns: Int
    var muted: Bool

    init(
        duration: Double,
        trimStart: Double = 0,
        trimEnd: Double? = nil,
        rotationQuarterTurns: Int = 0,
        muted: Bool = false
    ) {
        let normalizedDuration = max(0, duration)
        self.duration = normalizedDuration
        let clampedStart = min(max(0, trimStart), normalizedDuration)
        let end = trimEnd ?? normalizedDuration
        self.trimStart = clampedStart
        self.trimEnd = min(max(clampedStart, end), normalizedDuration)
        self.rotationQuarterTurns = PopopxImageEditorRenderer.normalizedQuarterTurns(rotationQuarterTurns)
        self.muted = muted
    }

    var normalizedQuarterTurns: Int {
        PopopxImageEditorRenderer.normalizedQuarterTurns(rotationQuarterTurns)
    }

    var trimDuration: Double {
        max(0, trimEnd - trimStart)
    }

    func validatedTrimRange() throws -> (start: Double, end: Double) {
        guard duration > 0 else { throw PopopxVideoEditorError.unreadableAsset }
        let start = min(max(0, trimStart), duration)
        let end = min(max(0, trimEnd), duration)
        let minimum = min(Self.minimumTrimDuration, duration)
        guard end > start, end - start + 0.0001 >= minimum else {
            throw PopopxVideoEditorError.invalidTrimRange
        }
        return (start, end)
    }
}

enum PopopxVideoEditorError: Error, Equatable {
    case unreadableAsset
    case invalidTrimRange
    case exportFailed
}

enum PopopxVideoEditorExporter {
    static func export(
        source: URL,
        state: PopopxVideoEditState,
        destination: URL,
        progress: ((Double) -> Void)? = nil
    ) async throws -> URL {
        let (requestedStart, requestedEnd) = try state.validatedTrimRange()
        let asset = AVURLAsset(url: source)
        let assetDuration: CMTime
        let videoTracks: [AVAssetTrack]
        do {
            assetDuration = try await asset.load(.duration)
            videoTracks = try await asset.loadTracks(withMediaType: .video)
        } catch {
            throw PopopxVideoEditorError.unreadableAsset
        }
        guard let videoTrack = videoTracks.first else {
            throw PopopxVideoEditorError.unreadableAsset
        }
        let seconds = assetDuration.isValid ? assetDuration.seconds : 0
        guard seconds > 0 else { throw PopopxVideoEditorError.unreadableAsset }
        let start = min(requestedStart, seconds)
        let end = min(requestedEnd, seconds)
        guard end > start else { throw PopopxVideoEditorError.invalidTrimRange }

        let range = CMTimeRange(
            start: CMTime(seconds: start, preferredTimescale: 600),
            duration: CMTime(seconds: end - start, preferredTimescale: 600)
        )
        let composition = AVMutableComposition()
        guard let compositionVideo = composition.addMutableTrack(
            withMediaType: .video,
            preferredTrackID: kCMPersistentTrackID_Invalid
        ) else {
            throw PopopxVideoEditorError.exportFailed
        }
        do {
            try compositionVideo.insertTimeRange(range, of: videoTrack, at: .zero)
        } catch {
            throw PopopxVideoEditorError.exportFailed
        }
        if !state.muted {
            let audioTracks = (try? await asset.loadTracks(withMediaType: .audio)) ?? []
            if let audioTrack = audioTracks.first,
               let compositionAudio = composition.addMutableTrack(
                   withMediaType: .audio,
                   preferredTrackID: kCMPersistentTrackID_Invalid
               ) {
                do {
                    try compositionAudio.insertTimeRange(range, of: audioTrack, at: .zero)
                } catch {
                    composition.removeTrack(compositionAudio)
                }
            }
        }

        let naturalSize: CGSize
        let preferredTransform: CGAffineTransform
        let nominalFrameRate: Float
        do {
            (naturalSize, preferredTransform, nominalFrameRate) = try await videoTrack.load(
                .naturalSize, .preferredTransform, .nominalFrameRate
            )
        } catch {
            throw PopopxVideoEditorError.exportFailed
        }
        let transformResult = PopopxVideoEditorMath.layerTransform(
            naturalSize: naturalSize,
            preferredTransform: preferredTransform,
            rotationQuarterTurns: state.normalizedQuarterTurns
        )
        let videoComposition = AVMutableVideoComposition()
        videoComposition.renderSize = transformResult.renderSize
        let fps = nominalFrameRate > 0 ? Double(nominalFrameRate) : 30
        videoComposition.frameDuration = CMTime(
            value: 1,
            timescale: Int32(max(1, Int(fps.rounded())))
        )
        let instruction = AVMutableVideoCompositionInstruction()
        instruction.timeRange = CMTimeRange(start: .zero, duration: composition.duration)
        let layerInstruction = AVMutableVideoCompositionLayerInstruction(assetTrack: compositionVideo)
        layerInstruction.setTransform(transformResult.transform, at: .zero)
        instruction.layerInstructions = [layerInstruction]
        videoComposition.instructions = [instruction]

        guard let session = AVAssetExportSession(asset: composition, presetName: AVAssetExportPresetHighestQuality) else {
            throw PopopxVideoEditorError.exportFailed
        }
        session.outputURL = destination
        session.outputFileType = .mp4
        session.videoComposition = videoComposition
        session.metadata = []
        session.metadataItemFilter = AVMetadataItemFilter.forSharing()
        session.shouldOptimizeForNetworkUse = true

        let progressTask: Task<Void, Never>? = progress.map { report in
            Task {
                while !Task.isCancelled {
                    let value = Double(session.progress)
                    report(min(max(value, 0), 1))
                    try? await Task.sleep(nanoseconds: 100_000_000)
                }
            }
        }
        defer { progressTask?.cancel() }
        await withTaskCancellationHandler {
            await session.export()
        } onCancel: {
            session.cancelExport()
        }
        if Task.isCancelled || session.status == .cancelled {
            try? FileManager.default.removeItem(at: destination)
            throw CancellationError()
        }
        guard session.status == .completed, FileManager.default.fileExists(atPath: destination.path) else {
            try? FileManager.default.removeItem(at: destination)
            throw PopopxVideoEditorError.exportFailed
        }
        progress?(1)
        return destination
    }

    static func thumbnail(url: URL, at seconds: Double = 0) async -> UIImage? {
        let asset = AVURLAsset(url: url)
        let generator = AVAssetImageGenerator(asset: asset)
        generator.appliesPreferredTrackTransform = true
        generator.maximumSize = CGSize(width: 1280, height: 1280)
        let time = CMTime(seconds: max(0, seconds), preferredTimescale: 600)
        do {
            let (cgImage, _) = try await generator.image(at: time)
            return UIImage(cgImage: cgImage)
        } catch {
            return nil
        }
    }
}

enum PopopxVideoEditorMath {
    static func layerTransform(
        naturalSize: CGSize,
        preferredTransform: CGAffineTransform,
        rotationQuarterTurns: Int
    ) -> (transform: CGAffineTransform, renderSize: CGSize) {
        let sourceRect = CGRect(origin: .zero, size: naturalSize)
        let transformedRect = sourceRect.applying(preferredTransform)
        let displayWidth = max(1, abs(transformedRect.width))
        let displayHeight = max(1, abs(transformedRect.height))
        let normalize = preferredTransform.concatenating(
            CGAffineTransform(translationX: -transformedRect.minX, y: -transformedRect.minY)
        )
        let k = PopopxImageEditorRenderer.normalizedQuarterTurns(rotationQuarterTurns)
        let rotation: CGAffineTransform
        let renderSize: CGSize
        switch k {
        case 0:
            rotation = .identity
            renderSize = CGSize(width: displayWidth, height: displayHeight)
        case 1:
            rotation = CGAffineTransform(a: 0, b: 1, c: -1, d: 0, tx: displayHeight, ty: 0)
            renderSize = CGSize(width: displayHeight, height: displayWidth)
        case 2:
            rotation = CGAffineTransform(a: -1, b: 0, c: 0, d: -1, tx: displayWidth, ty: displayHeight)
            renderSize = CGSize(width: displayWidth, height: displayHeight)
        default:
            rotation = CGAffineTransform(a: 0, b: -1, c: 1, d: 0, tx: 0, ty: displayWidth)
            renderSize = CGSize(width: displayHeight, height: displayWidth)
        }
        return (normalize.concatenating(rotation), renderSize)
    }
}

// MARK: - Temporary storage

enum PopopxMediaEditStorage {
    static let directoryName = "popopx_media_edit"
    static let temporaryMediaMaxAge: TimeInterval = 24 * 60 * 60

    private static let orphanMediaPrefixes = [
        "image",
        "rawvideo",
        "video",
        "picked_video",
        "edited_video",
        "privacy",
        "privacy_video",
        "edit",
    ]

    private static let orphanMediaExtensions: Set<String> = [
        "jpg", "jpeg", "png", "heic", "heif", "gif", "webp", "bmp", "tif", "tiff",
        "mp4", "mov", "m4v", "3gp", "avi", "mkv", "webm",
    ]

    private static var defaultDirectoryURL: URL {
        FileManager.default.temporaryDirectory
            .appendingPathComponent("popopx", isDirectory: true)
            .appendingPathComponent(directoryName, isDirectory: true)
    }

    static func directory() -> URL {
        let manager = FileManager.default
        let target = defaultDirectoryURL
        if !manager.fileExists(atPath: target.path) {
            try? manager.createDirectory(
                at: target,
                withIntermediateDirectories: true,
                attributes: [.protectionKey: FileProtectionType.complete]
            )
        }
        return target
    }

    static func newURL(ext: String, prefix: String = "edit") -> URL {
        let safeExt = ext.isEmpty ? "dat" : ext
        let name = "\(prefix)-\(UUID().uuidString.prefix(12)).\(safeExt)"
        return directory().appendingPathComponent(name)
    }

    static func remove(_ url: URL) {
        try? FileManager.default.removeItem(at: url)
    }

    /// Best-effort sweep of expired edit-cache files and orphan media in temp_files.
    /// Returns the URLs removed. Symlinks, directories, recent files and unrelated temp files are kept.
    @discardableResult
    static func purgeExpiredTemporaryMedia(
        now: Date = Date(),
        maxAge: TimeInterval = temporaryMediaMaxAge,
        editDirectory: URL = defaultDirectoryURL,
        tempFilesDirectory: URL,
        fileManager: FileManager = .default
    ) -> [URL] {
        guard maxAge > 0 else { return [] }
        let cutoff = now.addingTimeInterval(-maxAge)
        var removed = purgeDirectory(
            editDirectory,
            cutoff: cutoff,
            fileManager: fileManager,
            matches: { _ in true }
        )
        removed += purgeDirectory(
            tempFilesDirectory,
            cutoff: cutoff,
            fileManager: fileManager,
            matches: isOrphanTemporaryMedia
        )
        return removed
    }

    private static func purgeDirectory(
        _ directory: URL,
        cutoff: Date,
        fileManager: FileManager,
        matches: (URL) -> Bool
    ) -> [URL] {
        let keys: Set<URLResourceKey> = [.isRegularFileKey, .isSymbolicLinkKey, .contentModificationDateKey]
        guard let urls = try? fileManager.contentsOfDirectory(
            at: directory,
            includingPropertiesForKeys: Array(keys),
            options: [.skipsHiddenFiles]
        ) else {
            return []
        }
        var removed: [URL] = []
        for url in urls where matches(url) {
            guard let values = try? url.resourceValues(forKeys: keys),
                  values.isSymbolicLink != true,
                  values.isRegularFile == true,
                  let modified = values.contentModificationDate,
                  modified < cutoff else {
                continue
            }
            do {
                try fileManager.removeItem(at: url)
                removed.append(url)
            } catch {
                continue
            }
        }
        return removed
    }

    private static func isOrphanTemporaryMedia(_ url: URL) -> Bool {
        guard orphanMediaExtensions.contains(url.pathExtension.lowercased()) else { return false }
        let name = url.lastPathComponent
        return orphanMediaPrefixes.contains { prefix in
            name.hasPrefix(prefix + "-") || name.hasPrefix(prefix + "_")
        }
    }
}

// MARK: - Privacy gate

enum PopopxMediaPrivacyGate {
    /// Re-encodes a composed/loaded image through ImageIO without any metadata dictionary.
    static func sanitizedImageFile(_ image: UIImage) throws -> URL {
        let upright = PopopxImageEditorRenderer.uprightImage(image)
        guard let cgImage = upright.cgImage ?? PopopxImageEditorRenderer.cgImage(from: upright) else {
            throw PopopxMediaEngineError.imageDecodeFailed
        }
        let hasAlpha = hasAlphaChannel(cgImage)
        let output = PopopxMediaEditStorage.newURL(ext: hasAlpha ? "png" : "jpg", prefix: "privacy")
        let type = hasAlpha ? UTType.png.identifier : UTType.jpeg.identifier
        guard let destination = CGImageDestinationCreateWithURL(output as CFURL, type as CFString, 1, nil) else {
            throw PopopxMediaEngineError.imageEncodeFailed
        }
        var properties: [CFString: Any] = [:]
        if !hasAlpha {
            properties[kCGImageDestinationLossyCompressionQuality] = 0.95
        }
        CGImageDestinationAddImage(destination, cgImage, properties as CFDictionary)
        guard CGImageDestinationFinalize(destination) else {
            try? FileManager.default.removeItem(at: output)
            throw PopopxMediaEngineError.imageEncodeFailed
        }
        do {
            try PopopxImageMetadataStripper.strip(at: output)
        } catch {
            try? FileManager.default.removeItem(at: output)
            throw error
        }
        return output
    }

    /// Original (full-resolution) image path: ImageIO decodes and re-encodes with no metadata dictionary.
    static func sanitizedImageFile(sourceURL: URL) throws -> URL {
        try PopopxMediaEngineCore.metadataFreeImageResult(sourceURL, maxDimension: nil, quality: 0.95)
    }

    /// Original video path: passthrough export with an empty metadata list. Falls back to a
    /// highest-quality re-encode (still empty metadata) when passthrough declines the container.
    static func sanitizedVideoFile(sourceURL: URL) async throws -> URL {
        let asset = AVURLAsset(url: sourceURL)
        let duration: CMTime
        do {
            duration = try await asset.load(.duration)
        } catch {
            throw PopopxVideoEditorError.unreadableAsset
        }
        guard duration.isValid, duration.seconds > 0 else {
            throw PopopxVideoEditorError.unreadableAsset
        }
        let presets = [AVAssetExportPresetPassthrough, AVAssetExportPresetHighestQuality]
        for preset in presets {
            guard let session = AVAssetExportSession(asset: asset, presetName: preset) else { continue }
            let supportsMP4 = session.supportedFileTypes.contains(.mp4)
            let fileType: AVFileType = supportsMP4 ? .mp4 : .mov
            let output = PopopxMediaEditStorage.newURL(
                ext: fileType == .mp4 ? "mp4" : "mov",
                prefix: "privacy_video"
            )
            session.outputURL = output
            session.outputFileType = fileType
            session.metadata = []
            session.metadataItemFilter = AVMetadataItemFilter.forSharing()
            session.shouldOptimizeForNetworkUse = true
            await session.export()
            if session.status == .completed, FileManager.default.fileExists(atPath: output.path) {
                return output
            }
            try? FileManager.default.removeItem(at: output)
        }
        throw PopopxVideoEditorError.exportFailed
    }

    private static func hasAlphaChannel(_ cgImage: CGImage) -> Bool {
        switch cgImage.alphaInfo {
        case .none, .noneSkipFirst, .noneSkipLast:
            return false
        case .premultipliedFirst, .premultipliedLast, .first, .last, .alphaOnly:
            return true
        @unknown default:
            return true
        }
    }
}

// MARK: - Preview models

struct PopopxPickedMedia: Identifiable {
    let id = UUID()
    let content: UploadContent
    let isLivePhoto: Bool
}

struct PopopxMediaPreviewItem: Identifiable {
    let id = UUID()
    let originalContent: UploadContent
    let originalImage: UIImage?
    let originalImageURL: URL?
    let originalVideoURL: URL?
    let videoThumbnail: UIImage?
    let originalVideoDuration: Int?
    let isLivePhoto: Bool
    let estimatedOriginalBytes: Int64
    var livePhotoEnabled: Bool = true
    var isSelected: Bool = true
    var editedImage: UIImage?
    var editedVideoURL: URL?
    var editedVideoThumbnail: UIImage?
    var editedVideoDuration: Int?

    init(picked: PopopxPickedMedia) {
        self.originalContent = picked.content
        self.isLivePhoto = picked.isLivePhoto
        switch picked.content {
        case let .simpleImage(image):
            self.originalImage = image
            self.originalImageURL = nil
            self.originalVideoURL = nil
            self.videoThumbnail = nil
            self.originalVideoDuration = nil
        case let .imageFile(image, url):
            self.originalImage = image
            self.originalImageURL = url
            self.originalVideoURL = nil
            self.videoThumbnail = nil
            self.originalVideoDuration = nil
        case let .animatedImage(image):
            self.originalImage = image
            self.originalImageURL = nil
            self.originalVideoURL = nil
            self.videoThumbnail = nil
            self.originalVideoDuration = nil
        case let .video(image, url, duration):
            self.originalImage = nil
            self.originalImageURL = nil
            self.originalVideoURL = url
            self.videoThumbnail = image
            self.originalVideoDuration = duration
        }
        self.estimatedOriginalBytes = Self.estimateBytes(picked.content)
    }

    static func estimateBytes(_ content: UploadContent) -> Int64 {
        switch content {
        case let .imageFile(_, url), let .video(_, url, _):
            return PopopxMediaEngineCore.fileSize(of: url)
        case let .simpleImage(image), let .animatedImage(image):
            if let cg = image.cgImage {
                return max(1, Int64(cg.bytesPerRow) * Int64(cg.height) / 3)
            }
            return Int64(image.jpegData(compressionQuality: 0.85)?.count ?? 0)
        }
    }

    var isVideo: Bool {
        originalVideoURL != nil || editedVideoURL != nil
    }

    var displayImage: UIImage? {
        editedImage ?? originalImage ?? editedVideoThumbnail ?? videoThumbnail
    }

    var thumbnailImage: UIImage {
        displayImage ?? UIImage()
    }

    var displayVideoURL: URL? {
        editedVideoURL ?? originalVideoURL
    }

    var displayVideoDuration: Int {
        editedVideoDuration ?? originalVideoDuration ?? 0
    }

    var ownedTempURLs: [URL] {
        var urls: [URL] = []
        if let originalImageURL { urls.append(originalImageURL) }
        if let originalVideoURL { urls.append(originalVideoURL) }
        if let editedVideoURL { urls.append(editedVideoURL) }
        return urls
    }
}

struct PopopxMediaPreviewSession: Identifiable {
    let id = UUID()
    let items: [PopopxMediaPreviewItem]
}

struct PopopxPreparedSendMedia {
    let content: UploadContent
    let bypassCompression: Bool
    let tempURLs: [URL]
}

// MARK: - Send preparation (privacy hard gate)

enum PopopxMediaSendPreparer {
    @MainActor
    static func prepare(items: [PopopxMediaPreviewItem], sendOriginal: Bool) async -> [PopopxPreparedSendMedia] {
        var result: [PopopxPreparedSendMedia] = []
        for item in items where item.isSelected {
            if let prepared = await prepareOne(item, sendOriginal: sendOriginal) {
                result.append(prepared)
            }
        }
        return result
    }

    @MainActor
    static func prepareOne(_ item: PopopxMediaPreviewItem, sendOriginal: Bool) async -> PopopxPreparedSendMedia? {
        var tempURLs: [URL] = []
        var seen = Set<URL>()
        func addURL(_ url: URL) {
            if seen.insert(url).inserted {
                tempURLs.append(url)
            }
        }
        for url in item.ownedTempURLs {
            addURL(url)
        }

        if item.isVideo {
            let thumbnail = item.editedVideoThumbnail ?? item.videoThumbnail ?? UIImage()
            guard let url = item.editedVideoURL ?? item.originalVideoURL else { return nil }
            let duration = item.editedVideoDuration ?? item.originalVideoDuration ?? 0
            if item.editedVideoURL != nil {
                return PopopxPreparedSendMedia(
                    content: .video(image: thumbnail, url: url, duration: duration),
                    bypassCompression: sendOriginal,
                    tempURLs: tempURLs
                )
            }
            if sendOriginal {
                do {
                    let sanitized = try await PopopxMediaPrivacyGate.sanitizedVideoFile(sourceURL: url)
                    addURL(sanitized)
                    return PopopxPreparedSendMedia(
                        content: .video(image: thumbnail, url: sanitized, duration: duration),
                        bypassCompression: true,
                        tempURLs: tempURLs
                    )
                } catch {
                    // Never fall back to the untouched source; the existing engine also strips metadata.
                    if case let .success(engineURL) = await PopopxMediaEngineCore.videoResult(url),
                       PopopxMediaEngineCore.fileSize(of: engineURL) > 0 {
                        addURL(engineURL)
                        return PopopxPreparedSendMedia(
                            content: .video(image: thumbnail, url: engineURL, duration: duration),
                            bypassCompression: true,
                            tempURLs: tempURLs
                        )
                    }
                    return nil
                }
            }
            return PopopxPreparedSendMedia(
                content: .video(image: thumbnail, url: url, duration: duration),
                bypassCompression: false,
                tempURLs: tempURLs
            )
        }

        guard let image = item.editedImage ?? item.originalImage else {
            if case let .imageFile(_, url) = item.originalContent {
                addURL(url)
                return PopopxPreparedSendMedia(
                    content: item.originalContent,
                    bypassCompression: false,
                    tempURLs: tempURLs
                )
            }
            return nil
        }
        if item.editedImage != nil {
            if let sanitized = try? PopopxMediaPrivacyGate.sanitizedImageFile(image) {
                addURL(sanitized)
                return PopopxPreparedSendMedia(
                    content: .imageFile(image: image, url: sanitized),
                    bypassCompression: sendOriginal,
                    tempURLs: tempURLs
                )
            }
            return PopopxPreparedSendMedia(
                content: .simpleImage(image: image),
                bypassCompression: false,
                tempURLs: tempURLs
            )
        }
        if case .animatedImage = item.originalContent {
            return PopopxPreparedSendMedia(
                content: item.originalContent,
                bypassCompression: false,
                tempURLs: tempURLs
            )
        }
        if sendOriginal {
            if let sourceURL = item.originalImageURL {
                do {
                    let sanitized = try PopopxMediaPrivacyGate.sanitizedImageFile(sourceURL: sourceURL)
                    addURL(sanitized)
                    return PopopxPreparedSendMedia(
                        content: .imageFile(image: image, url: sanitized),
                        bypassCompression: true,
                        tempURLs: tempURLs
                    )
                } catch {
                    // Fall through to the UIImage ImageIO path.
                }
            }
            if let sanitized = try? PopopxMediaPrivacyGate.sanitizedImageFile(image) {
                addURL(sanitized)
                return PopopxPreparedSendMedia(
                    content: .imageFile(image: image, url: sanitized),
                    bypassCompression: true,
                    tempURLs: tempURLs
                )
            }
            return PopopxPreparedSendMedia(
                content: .simpleImage(image: image),
                bypassCompression: false,
                tempURLs: tempURLs
            )
        }
        return PopopxPreparedSendMedia(
            content: item.originalContent,
            bypassCompression: false,
            tempURLs: tempURLs
        )
    }
}
