import AVFoundation
import ImageIO
import SwiftUI
import UIKit
import UniformTypeIdentifiers
import XCTest
@testable import POPOPX
@testable import POPOPXChat

final class PopopxMediaPreSendEditTests: XCTestCase {

    // MARK: - Image editor: composition, orientation, crop

    func testClockwiseRotationSwapsDimensionsAndMovesHalves() throws {
        let source = makeHalfImage(width: 40, height: 20, left: .red, right: .blue)
        let state = PopopxImageEditState(rotationQuarterTurns: 1)

        XCTAssertEqual(
            PopopxImageEditorRenderer.rotatedSize(for: source, quarterTurns: 1),
            CGSize(width: 20, height: 40)
        )
        let rendered = PopopxImageEditorRenderer.render(state: state, source: source)
        XCTAssertEqual(rendered.size, CGSize(width: 20, height: 40))

        let top = try XCTUnwrap(pixelColor(in: rendered, x: 10, y: 5))
        let bottom = try XCTUnwrap(pixelColor(in: rendered, x: 10, y: 35))
        XCTAssertGreaterThan(top.r, 0.8)
        XCTAssertLessThan(top.b, 0.2)
        XCTAssertGreaterThan(bottom.b, 0.8)
        XCTAssertLessThan(bottom.r, 0.2)
    }

    func testFourQuarterTurnsRestoreDimensions() throws {
        let source = makeHalfImage(width: 40, height: 20, left: .red, right: .blue)
        var state = PopopxImageEditState()
        state.rotationQuarterTurns = 4
        let rendered = PopopxImageEditorRenderer.render(state: state, source: source)
        XCTAssertEqual(rendered.size, CGSize(width: 40, height: 20))
        let left = try XCTUnwrap(pixelColor(in: rendered, x: 5, y: 10))
        let right = try XCTUnwrap(pixelColor(in: rendered, x: 35, y: 10))
        XCTAssertGreaterThan(left.r, 0.8)
        XCTAssertGreaterThan(right.b, 0.8)
    }

    func testUIImageOrientationIsResolvedToUprightPixels() throws {
        let cg = try XCTUnwrap(makeHalfImage(width: 40, height: 20, left: .red, right: .blue).cgImage)
        let rotatedMetadataImage = UIImage(cgImage: cg, scale: 1, orientation: .right)

        XCTAssertEqual(
            PopopxImageEditorRenderer.orientedPixelSize(of: rotatedMetadataImage),
            CGSize(width: 20, height: 40)
        )
        let rendered = PopopxImageEditorRenderer.render(
            state: PopopxImageEditState(),
            source: rotatedMetadataImage
        )
        XCTAssertEqual(rendered.size, CGSize(width: 20, height: 40))
        let top = try XCTUnwrap(pixelColor(in: rendered, x: 10, y: 5))
        let bottom = try XCTUnwrap(pixelColor(in: rendered, x: 10, y: 35))
        XCTAssertGreaterThan(top.r, 0.8)
        XCTAssertGreaterThan(bottom.b, 0.8)
    }

    func testCropRectAndAspectRatiosProduceExpectedSizes() throws {
        let source = makePatternImage(size: CGSize(width: 80, height: 40))
        var state = PopopxImageEditState()
        state.cropRect = CGRect(x: 0.25, y: 0.25, width: 0.5, height: 0.5)

        let cropped = PopopxImageEditorRenderer.render(state: state, source: source)
        XCTAssertEqual(cropped.size, CGSize(width: 40, height: 20))

        let uncropped = PopopxImageEditorRenderer.render(state: state, source: source, applyCrop: false)
        XCTAssertEqual(uncropped.size, CGSize(width: 80, height: 40))

        let square = PopopxImageEditorRenderer.centeredCropRect(
            aspect: .square,
            imageSize: CGSize(width: 80, height: 40)
        )
        XCTAssertEqual(square.width, 0.5, accuracy: 0.0001)
        XCTAssertEqual(square.height, 1, accuracy: 0.0001)
        XCTAssertEqual(square.minX, 0.25, accuracy: 0.0001)

        let wide = PopopxImageEditorRenderer.centeredCropRect(
            aspect: .fourThree,
            imageSize: CGSize(width: 80, height: 40)
        )
        XCTAssertEqual(wide.width, (4.0 / 3.0) / 2.0, accuracy: 0.0001)
        XCTAssertEqual(wide.height, 1, accuracy: 0.0001)

        let cinematic = PopopxImageEditorRenderer.centeredCropRect(
            aspect: .sixteenNine,
            imageSize: CGSize(width: 80, height: 40)
        )
        XCTAssertEqual(cinematic.width, (16.0 / 9.0) / 2.0, accuracy: 0.0001)
        XCTAssertEqual(cinematic.height, 1, accuracy: 0.0001)

        XCTAssertEqual(
            PopopxImageEditorRenderer.centeredCropRect(
                aspect: .free,
                imageSize: CGSize(width: 80, height: 40)
            ),
            CGRect(x: 0, y: 0, width: 1, height: 1)
        )
    }

    func testMaxOutputDimensionDownscalesBeforeRotation() {
        let source = makePatternImage(size: CGSize(width: 400, height: 200))
        let state = PopopxImageEditState(rotationQuarterTurns: 1)
        let rendered = PopopxImageEditorRenderer.render(
            state: state,
            source: source,
            maxOutputDimension: 100
        )
        XCTAssertEqual(rendered.size, CGSize(width: 50, height: 100))
    }

    func testRotatingStateMovesOverlayCoordinatesAndCrop() {
        var state = PopopxImageEditState()
        state.cropRect = CGRect(x: 0, y: 0, width: 0.5, height: 0.5)
        state.strokes = [PopopxBrushStroke(color: .red, lineWidth: 0.05, points: [CGPoint(x: 0.2, y: 0.3)])]
        state.mosaics = [PopopxMosaicStroke(style: .pixelated, radius: 0.1, points: [CGPoint(x: 0.4, y: 0.6)])]
        state.texts = [PopopxTextAnnotation(text: "Hi", center: CGPoint(x: 0.25, y: 0.75), rotation: 0)]

        let rotated = PopopxImageEditorRenderer.rotatingStateClockwise(state)
        XCTAssertEqual(rotated.rotationQuarterTurns, 1)
        XCTAssertEqual(rotated.cropRect.minX, 0.5, accuracy: 0.0001)
        XCTAssertEqual(rotated.cropRect.minY, 0, accuracy: 0.0001)
        XCTAssertEqual(rotated.cropRect.width, 0.5, accuracy: 0.0001)
        XCTAssertEqual(rotated.cropRect.height, 0.5, accuracy: 0.0001)
        XCTAssertEqual(rotated.cropAspect, .free)
        XCTAssertEqual(rotated.strokes[0].points[0].x, 0.7, accuracy: 0.0001)
        XCTAssertEqual(rotated.strokes[0].points[0].y, 0.2, accuracy: 0.0001)
        XCTAssertEqual(rotated.mosaics[0].points[0].x, 0.4, accuracy: 0.0001)
        XCTAssertEqual(rotated.mosaics[0].points[0].y, 0.4, accuracy: 0.0001)
        XCTAssertEqual(rotated.texts[0].center.x, 0.25, accuracy: 0.0001)
        XCTAssertEqual(rotated.texts[0].center.y, 0.25, accuracy: 0.0001)
        XCTAssertEqual(rotated.texts[0].rotation, .pi / 2, accuracy: 0.0001)
    }

    // MARK: - AI-generated mark removal

    func testAIMarkDetectorRecognizesLocalizedAndEnglishLabels() {
        let positives = [
            "AI生成",
            "AI 生成",
            "由AI生成",
            "人工智能生成",
            "AI生成内容",
            "AI创作",
            "AIGC",
            "AI Generated",
            "AI-GENERATED",
            "Generated by AI",
            "Generated with AI",
            "Made with AI",
            "Created with AI",
        ]
        for text in positives {
            XCTAssertTrue(PopopxAIMarkDetector.isAIMarkText(text), "Expected AI mark match for \(text)")
        }
        for text in ["AI", "Holiday", "Trail", "Generated photo", "AI assistant"] {
            XCTAssertFalse(PopopxAIMarkDetector.isAIMarkText(text), "Unexpected AI mark match for \(text)")
        }

        let edgeRect = PopopxAIMarkDetector.expandedMarkRect(CGRect(x: 0.9, y: 0.9, width: 0.08, height: 0.05))
        XCTAssertLessThanOrEqual(edgeRect.maxX, 1)
        XCTAssertLessThanOrEqual(edgeRect.maxY, 1)
        XCTAssertGreaterThan(edgeRect.width, 0.08)
        XCTAssertGreaterThan(edgeRect.height, 0.05)

        let merged = PopopxAIMarkDetector.mergedMarkRects([
            CGRect(x: 0.8, y: 0.8, width: 0.1, height: 0.08),
            CGRect(x: 0.91, y: 0.8, width: 0.07, height: 0.08),
            CGRect(x: 0.1, y: 0.1, width: 0.1, height: 0.08),
        ])
        XCTAssertEqual(merged.count, 2)
        XCTAssertTrue(merged.contains { $0.minX <= 0.8 && $0.maxX >= 0.98 })
    }

    // Vision returns the glyph box, not the badge. A real badge is a pill drawn around the glyphs, and the
    // fixture measured on device overhangs the glyphs by ~55% of the text width on the trailing side, which
    // left a dark sliver of the mark behind after "removal".
    func testExpandedMarkRectCoversTheBadgePillAroundTheGlyphs() {
        // On a 400x300 badge: pill x 250...390, y 220...280; glyphs x 265...345.
        let pill = CGRect(x: 250 / 400.0, y: 220 / 300.0, width: 140 / 400.0, height: 60 / 300.0)
        let glyphs = CGRect(x: 265 / 400.0, y: 232 / 300.0, width: 80 / 400.0, height: 36 / 300.0)
        let expanded = PopopxAIMarkDetector.expandedMarkRect(glyphs)
        XCTAssertLessThanOrEqual(expanded.minX, pill.minX, "Badge still visible on the left")
        XCTAssertGreaterThanOrEqual(expanded.maxX, pill.maxX, "Badge still visible on the right")
        XCTAssertLessThanOrEqual(expanded.minY, pill.minY, "Badge still visible on top")
        XCTAssertGreaterThanOrEqual(expanded.maxY, pill.maxY, "Badge still visible on the bottom")
    }

    func testAIMarkRemovalReplacesMarkedRegionWithAdjacentPixels() throws {
        let size = CGSize(width: 120, height: 80)
        let source = makeAIMarkFixtureImage(size: size)
        let originalMark = try XCTUnwrap(pixelColor(in: source, x: 95, y: 60))
        XCTAssertGreaterThan(originalMark.r, 0.8)
        XCTAssertLessThan(originalMark.b, 0.2)

        var state = PopopxImageEditState()
        state.aiMarkRects = [
            CGRect(x: 75.0 / 120.0, y: 45.0 / 80.0, width: 40.0 / 120.0, height: 30.0 / 80.0)
        ]
        let rendered = PopopxImageEditorRenderer.render(state: state, source: source)
        XCTAssertEqual(rendered.size, size)

        let removed = try XCTUnwrap(pixelColor(in: rendered, x: 95, y: 60))
        XCTAssertLessThan(removed.r, 0.2)
        XCTAssertGreaterThan(removed.b, 0.8)

        let outsideTopLeft = try XCTUnwrap(pixelColor(in: rendered, x: 10, y: 10))
        XCTAssertLessThan(outsideTopLeft.r, 0.2)
        XCTAssertGreaterThan(outsideTopLeft.b, 0.8)
        let outsideBottomRight = try XCTUnwrap(pixelColor(in: rendered, x: 118, y: 78))
        XCTAssertLessThan(outsideBottomRight.r, 0.2)
        XCTAssertGreaterThan(outsideBottomRight.b, 0.8)
    }

    func testAIMarkRemovalComposesWithClockwiseRotation() throws {
        let source = makeAIMarkFixtureImage(size: CGSize(width: 120, height: 80))
        var state = PopopxImageEditState()
        state.aiMarkRects = [
            CGRect(x: 75.0 / 120.0, y: 45.0 / 80.0, width: 40.0 / 120.0, height: 30.0 / 80.0)
        ]
        state = PopopxImageEditorRenderer.rotatingStateClockwise(state)
        XCTAssertEqual(state.rotationQuarterTurns, 1)
        XCTAssertEqual(state.aiMarkRects.count, 1)
        XCTAssertEqual(state.aiMarkRects[0].minX, 0.0625, accuracy: 0.0001)
        XCTAssertEqual(state.aiMarkRects[0].minY, 0.625, accuracy: 0.0001)
        XCTAssertEqual(state.aiMarkRects[0].width, 0.375, accuracy: 0.0001)
        XCTAssertEqual(state.aiMarkRects[0].height, 1.0 / 3.0, accuracy: 0.0001)

        let rendered = PopopxImageEditorRenderer.render(state: state, source: source)
        XCTAssertEqual(rendered.size, CGSize(width: 80, height: 120))

        let removed = try XCTUnwrap(pixelColor(in: rendered, x: 20, y: 95))
        XCTAssertLessThan(removed.r, 0.2)
        XCTAssertGreaterThan(removed.b, 0.8)
    }

    func testAIMarkDetectorFindsRenderedMarkWithVisionOCR() async throws {
        let image = makeTextAIMarkImage(text: "AI生成", size: CGSize(width: 640, height: 320))
        let detected = await PopopxAIMarkDetector.detectMarkRects(in: image)
        XCTAssertFalse(detected.isEmpty, "Vision OCR should locate the rendered AI-generated mark")
        XCTAssertTrue(detected.contains { $0.midX > 0.5 && $0.midY > 0.5 }, "Mark should be detected in the bottom-right area")
    }

    // MARK: - Image editor: mosaic, brush and text overlays

    func testMosaicStrokesAlterOnlyTheirClippedRegionForBothStyles() throws {
        let size = CGSize(width: 100, height: 100)
        let source = makePatternImage(size: size)
        let originalCorner = try XCTUnwrap(pixelColor(in: source, x: 2, y: 2))
        let originalCenterSamples = try [(45, 48), (52, 44), (48, 55)].map { pair in
            try XCTUnwrap(pixelColor(in: source, x: pair.0, y: pair.1))
        }

        for style in PopopxMosaicStyle.allCases {
            var state = PopopxImageEditState()
            state.mosaics = [
                PopopxMosaicStroke(style: style, radius: 0.25, points: [CGPoint(x: 0.5, y: 0.5)])
            ]
            let rendered = PopopxImageEditorRenderer.render(state: state, source: source)
            XCTAssertEqual(rendered.size, size)

            let changed = [(45, 48), (52, 44), (48, 55)].enumerated().contains { index, pair in
                guard let sample = pixelColor(in: rendered, x: pair.0, y: pair.1) else { return false }
                return colorDistance(sample, originalCenterSamples[index]) > 0.05
            }
            XCTAssertTrue(changed, "Expected \(style.rawValue) mosaic to alter pixels inside the stroke")

            let corner = try XCTUnwrap(pixelColor(in: rendered, x: 2, y: 2))
            XCTAssertEqual(corner.r, originalCorner.r, accuracy: 0.01)
            XCTAssertEqual(corner.g, originalCorner.g, accuracy: 0.01)
            XCTAssertEqual(corner.b, originalCorner.b, accuracy: 0.01)
        }
    }

    func testBrushStrokeDrawsColorAndLeavesOutsideUntouched() throws {
        let source = makeSolidImage(size: CGSize(width: 100, height: 100), color: .white)
        var state = PopopxImageEditState()
        state.strokes = [
            PopopxBrushStroke(
                color: .red,
                lineWidth: 0.1,
                points: [CGPoint(x: 0.2, y: 0.5), CGPoint(x: 0.8, y: 0.5)]
            )
        ]
        let rendered = PopopxImageEditorRenderer.render(state: state, source: source)
        let onStroke = try XCTUnwrap(pixelColor(in: rendered, x: 50, y: 50))
        XCTAssertGreaterThan(onStroke.r, 0.8)
        XCTAssertLessThan(onStroke.g, 0.35)
        XCTAssertLessThan(onStroke.b, 0.35)

        let outside = try XCTUnwrap(pixelColor(in: rendered, x: 5, y: 5))
        XCTAssertGreaterThan(outside.r, 0.95)
        XCTAssertGreaterThan(outside.g, 0.95)
        XCTAssertGreaterThan(outside.b, 0.95)
    }

    func testTextAnnotationOverlaysPixelsAndCanBeDisabled() throws {
        let source = makeSolidImage(size: CGSize(width: 400, height: 400), color: .white)
        var state = PopopxImageEditState()
        state.texts = [
            PopopxTextAnnotation(
                text: "POPOPX",
                center: CGPoint(x: 0.5, y: 0.5),
                scale: 1.5,
                rotation: 0.2,
                color: .white,
                background: .black
            )
        ]
        let withText = PopopxImageEditorRenderer.render(state: state, source: source, includeText: true)
        let withoutText = PopopxImageEditorRenderer.render(state: state, source: source, includeText: false)

        let offsets: [(Int, Int)] = [
            (-40, -20), (-30, 0), (-20, 20), (0, -15), (0, 0), (0, 15), (20, -20), (30, 0), (40, 20)
        ]
        let changedCount = offsets.reduce(into: 0) { count, offset in
            let x = 200 + offset.0
            let y = 200 + offset.1
            guard let a = pixelColor(in: withText, x: x, y: y),
                  let b = pixelColor(in: withoutText, x: x, y: y) else { return }
            if colorDistance(a, b) > 0.05 {
                count += 1
            }
        }
        XCTAssertGreaterThan(changedCount, 0, "Text annotation should overlay the composite")

        let cornerWithText = try XCTUnwrap(pixelColor(in: withText, x: 5, y: 5))
        let cornerWithoutText = try XCTUnwrap(pixelColor(in: withoutText, x: 5, y: 5))
        XCTAssertEqual(cornerWithText.r, cornerWithoutText.r, accuracy: 0.01)
        XCTAssertEqual(cornerWithText.g, cornerWithoutText.g, accuracy: 0.01)
        XCTAssertEqual(cornerWithText.b, cornerWithoutText.b, accuracy: 0.01)
    }

    // MARK: - Privacy: EXIF/GPS zero residue on compressed, edited and original paths

    func testCompressedAndFullResolutionImagePathsStripEXIFAndGPS() throws {
        let directory = try makeTempDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let sourceURL = directory.appendingPathComponent("gps-source.jpg")
        try writeJPEGWithMetadata(at: sourceURL, width: 1800, height: 900)

        let sourceProperties = imageProperties(at: sourceURL)
        XCTAssertNotNil(sourceProperties[kCGImagePropertyGPSDictionary], "Fixture must carry GPS metadata")
        XCTAssertNotNil(sourceProperties[kCGImagePropertyExifDictionary], "Fixture must carry EXIF metadata")
        XCTAssertNotNil(
            try Data(contentsOf: sourceURL).range(of: Data("Exif\u{0}\u{0}".utf8)),
            "Fixture must carry an EXIF APP1 segment"
        )

        let fullResolution = try PopopxMediaEngineCore.metadataFreeImageResult(
            sourceURL,
            maxDimension: nil,
            quality: 0.95
        )
        defer { try? FileManager.default.removeItem(at: fullResolution) }
        let fullProperties = imageProperties(at: fullResolution)
        assertMetadataFree(fullProperties)
        assertNoRawMetadataBytes(at: fullResolution)
        XCTAssertEqual(pixelDimension(fullProperties, key: kCGImagePropertyPixelWidth), 1800)
        XCTAssertEqual(pixelDimension(fullProperties, key: kCGImagePropertyPixelHeight), 900)

        let compressed = try PopopxMediaEngineCore.imageResult(sourceURL, .standardHD)
        defer { try? FileManager.default.removeItem(at: compressed) }
        let compressedProperties = imageProperties(at: compressed)
        assertMetadataFree(compressedProperties)
        assertNoRawMetadataBytes(at: compressed)
        XCTAssertEqual(pixelDimension(compressedProperties, key: kCGImagePropertyPixelWidth), 1600)
        XCTAssertEqual(pixelDimension(compressedProperties, key: kCGImagePropertyPixelHeight), 800)

        let dataSaver = try PopopxMediaEngineCore.imageResult(sourceURL, .dataSaver)
        defer { try? FileManager.default.removeItem(at: dataSaver) }
        let dataSaverProperties = imageProperties(at: dataSaver)
        assertMetadataFree(dataSaverProperties)
        assertNoRawMetadataBytes(at: dataSaver)
        XCTAssertEqual(pixelDimension(dataSaverProperties, key: kCGImagePropertyPixelWidth), 1080)
        XCTAssertEqual(pixelDimension(dataSaverProperties, key: kCGImagePropertyPixelHeight), 540)
    }

    func testSanitizedEditedImageFileHasNoMetadataAndCorrectDimensions() throws {
        let source = makePatternImage(size: CGSize(width: 120, height: 80))
        var state = PopopxImageEditState()
        state.rotationQuarterTurns = 1
        state.texts = [PopopxTextAnnotation(text: "OK", center: CGPoint(x: 0.5, y: 0.5))]
        let composed = PopopxImageEditorRenderer.render(state: state, source: source)
        XCTAssertEqual(composed.size, CGSize(width: 80, height: 120))

        let sanitizedURL = try PopopxMediaPrivacyGate.sanitizedImageFile(composed)
        defer { try? FileManager.default.removeItem(at: sanitizedURL) }
        XCTAssertTrue(FileManager.default.fileExists(atPath: sanitizedURL.path))
        let properties = imageProperties(at: sanitizedURL)
        assertMetadataFree(properties)
        assertNoRawMetadataBytes(at: sanitizedURL)
        XCTAssertEqual(pixelDimension(properties, key: kCGImagePropertyPixelWidth), 80)
        XCTAssertEqual(pixelDimension(properties, key: kCGImagePropertyPixelHeight), 120)
    }

    @MainActor
    func testSendPreparerSanitizesOriginalImageBeforeQueueing() async throws {
        let directory = try makeTempDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let sourceURL = directory.appendingPathComponent("original-gps.jpg")
        try writeJPEGWithMetadata(at: sourceURL, width: 200, height: 100)
        XCTAssertNotNil(imageProperties(at: sourceURL)[kCGImagePropertyGPSDictionary])

        let sourceImage = try XCTUnwrap(UIImage(data: try Data(contentsOf: sourceURL)))
        let item = PopopxMediaPreviewItem(
            picked: PopopxPickedMedia(
                content: .imageFile(image: sourceImage, url: sourceURL),
                isLivePhoto: false
            )
        )

        let preparedValue = await PopopxMediaSendPreparer.prepareOne(item, sendOriginal: true)
        let prepared = try XCTUnwrap(preparedValue)
        XCTAssertTrue(prepared.bypassCompression)
        guard case let .imageFile(_, sanitizedURL) = prepared.content else {
            XCTFail("Expected sanitized image file content")
            return
        }
        defer { try? FileManager.default.removeItem(at: sanitizedURL) }
        XCTAssertNotEqual(sanitizedURL, sourceURL)
        XCTAssertTrue(prepared.tempURLs.contains(sanitizedURL))
        XCTAssertTrue(FileManager.default.fileExists(atPath: sanitizedURL.path))
        let properties = imageProperties(at: sanitizedURL)
        assertMetadataFree(properties)
        assertNoRawMetadataBytes(at: sanitizedURL)
        XCTAssertEqual(pixelDimension(properties, key: kCGImagePropertyPixelWidth), 200)
        XCTAssertEqual(pixelDimension(properties, key: kCGImagePropertyPixelHeight), 100)
    }

    @MainActor
    func testSendPreparerSanitizesEditedCompositeImage() async throws {
        let source = makePatternImage(size: CGSize(width: 90, height: 60))
        var state = PopopxImageEditState()
        state.mosaics = [
            PopopxMosaicStroke(style: .gaussian, radius: 0.2, points: [CGPoint(x: 0.5, y: 0.5)])
        ]
        let composed = PopopxImageEditorRenderer.render(state: state, source: source)
        var item = PopopxMediaPreviewItem(
            picked: PopopxPickedMedia(
                content: .simpleImage(image: source),
                isLivePhoto: false
            )
        )
        item.editedImage = composed

        let preparedValue = await PopopxMediaSendPreparer.prepareOne(item, sendOriginal: true)
        let prepared = try XCTUnwrap(preparedValue)
        XCTAssertTrue(prepared.bypassCompression)
        guard case let .imageFile(_, sanitizedURL) = prepared.content else {
            XCTFail("Expected sanitized edited image file")
            return
        }
        defer { try? FileManager.default.removeItem(at: sanitizedURL) }
        XCTAssertTrue(prepared.tempURLs.contains(sanitizedURL))
        XCTAssertTrue(FileManager.default.fileExists(atPath: sanitizedURL.path))
        let properties = imageProperties(at: sanitizedURL)
        assertMetadataFree(properties)
        assertNoRawMetadataBytes(at: sanitizedURL)
        XCTAssertEqual(pixelDimension(properties, key: kCGImagePropertyPixelWidth), 90)
        XCTAssertEqual(pixelDimension(properties, key: kCGImagePropertyPixelHeight), 60)
    }

    // MARK: - Video trim boundaries and export

    func testVideoEditStateClampsAndValidatesTrimRange() throws {
        let clamped = PopopxVideoEditState(
            duration: 2.5,
            trimStart: -1,
            trimEnd: 10,
            rotationQuarterTurns: -1,
            muted: true
        )
        XCTAssertEqual(clamped.duration, 2.5)
        XCTAssertEqual(clamped.trimStart, 0)
        XCTAssertEqual(clamped.trimEnd, 2.5)
        XCTAssertEqual(clamped.trimDuration, 2.5)
        XCTAssertEqual(clamped.normalizedQuarterTurns, 3)
        XCTAssertTrue(clamped.muted)
        let clampedRange = try clamped.validatedTrimRange()
        XCTAssertEqual(clampedRange.start, 0)
        XCTAssertEqual(clampedRange.end, 2.5)

        let reversed = PopopxVideoEditState(duration: 3, trimStart: 2, trimEnd: 1)
        XCTAssertEqual(reversed.trimStart, 2)
        XCTAssertEqual(reversed.trimEnd, 2)
        XCTAssertThrowsError(try reversed.validatedTrimRange()) { error in
            XCTAssertEqual(error as? PopopxVideoEditorError, .invalidTrimRange)
        }

        let exactMinimum = PopopxVideoEditState(
            duration: 3,
            trimStart: 1,
            trimEnd: 1 + PopopxVideoEditState.minimumTrimDuration
        )
        let exactRange = try exactMinimum.validatedTrimRange()
        XCTAssertEqual(exactRange.start, 1, accuracy: 1e-9)
        XCTAssertEqual(exactRange.end, 1.2, accuracy: 1e-9)

        let belowMinimum = PopopxVideoEditState(duration: 3, trimStart: 1, trimEnd: 1.19)
        XCTAssertThrowsError(try belowMinimum.validatedTrimRange()) { error in
            XCTAssertEqual(error as? PopopxVideoEditorError, .invalidTrimRange)
        }

        let zeroDuration = PopopxVideoEditState(duration: 0)
        XCTAssertThrowsError(try zeroDuration.validatedTrimRange()) { error in
            XCTAssertEqual(error as? PopopxVideoEditorError, .unreadableAsset)
        }

        let shortClip = PopopxVideoEditState(duration: 0.1)
        let shortRange = try shortClip.validatedTrimRange()
        XCTAssertEqual(shortRange.start, 0)
        XCTAssertEqual(shortRange.end, 0.1, accuracy: 1e-9)
    }

    func testVideoExportRespectsTrimRangeAndRotation() async throws {
        let directory = try makeTempDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let sourceURL = directory.appendingPathComponent("source.mp4")
        try await makeTestVideo(at: sourceURL, duration: 2.0, size: CGSize(width: 64, height: 48))
        let destination = directory.appendingPathComponent("trimmed.mp4")

        let state = PopopxVideoEditState(
            duration: 2.0,
            trimStart: 0.5,
            trimEnd: 1.1,
            rotationQuarterTurns: 1,
            muted: true
        )
        let recorder = VideoProgressRecorder()
        let outputURL = try await PopopxVideoEditorExporter.export(
            source: sourceURL,
            state: state,
            destination: destination,
            progress: { recorder.record($0) }
        )
        XCTAssertEqual(outputURL, destination)
        XCTAssertTrue(FileManager.default.fileExists(atPath: outputURL.path))

        let asset = AVURLAsset(url: outputURL)
        let exportedDuration = try await asset.load(.duration)
        XCTAssertEqual(exportedDuration.seconds, 0.6, accuracy: 0.08)

        let videoTracks = try await asset.loadTracks(withMediaType: .video)
        let track = try XCTUnwrap(videoTracks.first)
        let (naturalSize, transform) = try await track.load(.naturalSize, .preferredTransform)
        let displayed = CGRect(origin: .zero, size: naturalSize).applying(transform)
        XCTAssertEqual(abs(displayed.width), 48, accuracy: 1.5)
        XCTAssertEqual(abs(displayed.height), 64, accuracy: 1.5)

        let progressValues = recorder.values
        XCTAssertFalse(progressValues.isEmpty)
        XCTAssertTrue(progressValues.allSatisfy { $0 >= 0 && $0 <= 1 })
        XCTAssertEqual(progressValues.last ?? 0, 1, accuracy: 0.0001)

        let thumbnail = await PopopxVideoEditorExporter.thumbnail(url: outputURL, at: 0.1)
        XCTAssertNotNil(thumbnail)
    }

    func testVideoExportEnforcesMinimumDurationBoundary() async throws {
        let directory = try makeTempDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let sourceURL = directory.appendingPathComponent("source.mp4")
        try await makeTestVideo(at: sourceURL, duration: 1.0, size: CGSize(width: 64, height: 48))

        let tooShortDestination = directory.appendingPathComponent("too-short.mp4")
        let tooShort = PopopxVideoEditState(duration: 1.0, trimStart: 0.3, trimEnd: 0.49)
        do {
            _ = try await PopopxVideoEditorExporter.export(
                source: sourceURL,
                state: tooShort,
                destination: tooShortDestination
            )
            XCTFail("Expected export to reject a trim below the minimum duration")
        } catch {
            XCTAssertEqual(error as? PopopxVideoEditorError, .invalidTrimRange)
        }
        XCTAssertFalse(FileManager.default.fileExists(atPath: tooShortDestination.path))

        let exactDestination = directory.appendingPathComponent("exact-minimum.mp4")
        let exact = PopopxVideoEditState(
            duration: 1.0,
            trimStart: 0.3,
            trimEnd: 0.3 + PopopxVideoEditState.minimumTrimDuration
        )
        let output = try await PopopxVideoEditorExporter.export(
            source: sourceURL,
            state: exact,
            destination: exactDestination
        )
        let duration = try await AVURLAsset(url: output).load(.duration)
        XCTAssertEqual(duration.seconds, PopopxVideoEditState.minimumTrimDuration, accuracy: 0.08)
    }

    @MainActor
    func testOriginalVideoSendPathUsesSanitizedExport() async throws {
        let directory = try makeTempDirectory()
        defer { try? FileManager.default.removeItem(at: directory) }
        let sourceURL = directory.appendingPathComponent("source.mp4")
        try await makeTestVideo(at: sourceURL, duration: 1.0, size: CGSize(width: 64, height: 48))
        let sourceDuration = try await AVURLAsset(url: sourceURL).load(.duration)

        var item = PopopxMediaPreviewItem(
            picked: PopopxPickedMedia(
                content: .video(image: UIImage(), url: sourceURL, duration: 1),
                isLivePhoto: false
            )
        )
        item.isSelected = true
        let prepared = await PopopxMediaSendPreparer.prepareOne(item, sendOriginal: true)
        let unwrapped = try XCTUnwrap(prepared)
        XCTAssertTrue(unwrapped.bypassCompression)
        guard case let .video(_, sanitizedURL, _) = unwrapped.content else {
            XCTFail("Expected sanitized video content")
            return
        }
        defer { try? FileManager.default.removeItem(at: sanitizedURL) }
        XCTAssertNotEqual(sanitizedURL, sourceURL)
        XCTAssertTrue(unwrapped.tempURLs.contains(sanitizedURL))
        XCTAssertTrue(FileManager.default.fileExists(atPath: sanitizedURL.path))

        let exportedAsset = AVURLAsset(url: sanitizedURL)
        let metadata = try await exportedAsset.load(.metadata)
        XCTAssertTrue(metadata.isEmpty)
        let duration = try await exportedAsset.load(.duration)
        XCTAssertEqual(duration.seconds, sourceDuration.seconds, accuracy: 0.1)
    }

    // MARK: - Temporary media cleanup

    func testTemporaryMediaCleanupPurgesExpiredEditCacheAndKeepsRecentFiles() throws {
        let root = try makeTempDirectory()
        defer { try? FileManager.default.removeItem(at: root) }
        let editDirectory = root.appendingPathComponent(PopopxMediaEditStorage.directoryName, isDirectory: true)
        let tempFilesDirectory = root.appendingPathComponent("temp_files", isDirectory: true)
        try FileManager.default.createDirectory(at: editDirectory, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: tempFilesDirectory, withIntermediateDirectories: true)

        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let old = now.addingTimeInterval(-PopopxMediaEditStorage.temporaryMediaMaxAge - 1)
        let recent = now.addingTimeInterval(-23 * 60 * 60)

        let expiredPicked = try makeTempFile(
            at: editDirectory.appendingPathComponent("picked_video-OLD.mov"),
            modified: old
        )
        let expiredEdited = try makeTempFile(
            at: editDirectory.appendingPathComponent("edited_video-OLD.mp4"),
            modified: old
        )
        let expiredPrivacy = try makeTempFile(
            at: editDirectory.appendingPathComponent("privacy-OLD.jpg"),
            modified: old
        )
        let expiredOther = try makeTempFile(
            at: editDirectory.appendingPathComponent("edit-cache.bin"),
            modified: old
        )
        let freshPicked = try makeTempFile(
            at: editDirectory.appendingPathComponent("picked_video-NEW.mov"),
            modified: recent
        )

        let removed = PopopxMediaEditStorage.purgeExpiredTemporaryMedia(
            now: now,
            editDirectory: editDirectory,
            tempFilesDirectory: tempFilesDirectory
        )

        XCTAssertEqual(
            Set(removed.map(\.lastPathComponent)),
            [
                "picked_video-OLD.mov",
                "edited_video-OLD.mp4",
                "privacy-OLD.jpg",
                "edit-cache.bin",
            ]
        )
        XCTAssertFalse(FileManager.default.fileExists(atPath: expiredPicked.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: expiredEdited.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: expiredPrivacy.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: expiredOther.path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: freshPicked.path))
    }

    func testTemporaryMediaCleanupInTempFilesOnlyRemovesExpiredOrphanMedia() throws {
        let root = try makeTempDirectory()
        defer { try? FileManager.default.removeItem(at: root) }
        let editDirectory = root.appendingPathComponent(PopopxMediaEditStorage.directoryName, isDirectory: true)
        let tempFilesDirectory = root.appendingPathComponent("temp_files", isDirectory: true)
        try FileManager.default.createDirectory(at: editDirectory, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: tempFilesDirectory, withIntermediateDirectories: true)

        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let old = now.addingTimeInterval(-25 * 60 * 60)
        let recent = now.addingTimeInterval(-60 * 60)

        let expiredNames = [
            "picked_video-OLD.mov",
            "picked_video_OLD.mp4",
            "edited_video-OLD.mp4",
            "image_20261226_010203.jpeg",
            "rawvideo_OLD.mov",
            "video_OLD.mp4",
            "privacy-OLD.png",
            "privacy_video-OLD.mp4",
            "edit-OLD.jpg",
        ]
        for name in expiredNames {
            _ = try makeTempFile(at: tempFilesDirectory.appendingPathComponent(name), modified: old)
        }

        let keptNames = [
            "image_NEW.jpeg",
            "picked_video-NEW.mov",
            "popopx.theme",
            "IMG_0001.JPG",
            "image_OLD.txt",
            "report_OLD.pdf",
            "video_OLD.part",
        ]
        for name in keptNames {
            let modified = name.hasSuffix("NEW.jpeg") || name.hasSuffix("NEW.mov") ? recent : old
            _ = try makeTempFile(at: tempFilesDirectory.appendingPathComponent(name), modified: modified)
        }

        let nestedDirectory = tempFilesDirectory.appendingPathComponent("picked_video-NESTED.mov", isDirectory: true)
        try FileManager.default.createDirectory(at: nestedDirectory, withIntermediateDirectories: true)
        let nestedFile = try makeTempFile(
            at: nestedDirectory.appendingPathComponent("edited_video-OLD.mp4"),
            modified: old
        )
        try FileManager.default.setAttributes([.modificationDate: old], ofItemAtPath: nestedDirectory.path)
        let symlinkTarget = try makeTempFile(
            at: root.appendingPathComponent("target.mp4"),
            modified: old
        )
        let symlink = tempFilesDirectory.appendingPathComponent("edited_video-LINK.mp4")
        try FileManager.default.createSymbolicLink(at: symlink, withDestinationURL: symlinkTarget)

        let removed = PopopxMediaEditStorage.purgeExpiredTemporaryMedia(
            now: now,
            editDirectory: editDirectory,
            tempFilesDirectory: tempFilesDirectory
        )

        XCTAssertEqual(Set(removed.map(\.lastPathComponent)), Set(expiredNames))
        for name in expiredNames {
            XCTAssertFalse(
                FileManager.default.fileExists(atPath: tempFilesDirectory.appendingPathComponent(name).path),
                "\(name) should have been removed"
            )
        }
        for name in keptNames {
            XCTAssertTrue(
                FileManager.default.fileExists(atPath: tempFilesDirectory.appendingPathComponent(name).path),
                "\(name) should have been kept"
            )
        }
        XCTAssertTrue(FileManager.default.fileExists(atPath: nestedDirectory.path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: nestedFile.path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: symlink.path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: symlinkTarget.path))
    }

    func testTemporaryMediaCleanupHonorsStrict24HourBoundaryAndMissingDirectories() throws {
        let root = try makeTempDirectory()
        defer { try? FileManager.default.removeItem(at: root) }
        let editDirectory = root.appendingPathComponent(PopopxMediaEditStorage.directoryName, isDirectory: true)
        let tempFilesDirectory = root.appendingPathComponent("temp_files", isDirectory: true)
        try FileManager.default.createDirectory(at: editDirectory, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: tempFilesDirectory, withIntermediateDirectories: true)

        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let within24Hours = now.addingTimeInterval(-PopopxMediaEditStorage.temporaryMediaMaxAge + 1)
        let beyond24Hours = now.addingTimeInterval(-PopopxMediaEditStorage.temporaryMediaMaxAge - 1)

        let keptEdit = try makeTempFile(
            at: editDirectory.appendingPathComponent("picked_video-BOUNDARY.mov"),
            modified: within24Hours
        )
        let expiredEdit = try makeTempFile(
            at: editDirectory.appendingPathComponent("picked_video-EXPIRED.mov"),
            modified: beyond24Hours
        )
        let keptTemp = try makeTempFile(
            at: tempFilesDirectory.appendingPathComponent("image_BOUNDARY.jpeg"),
            modified: within24Hours
        )
        let expiredTemp = try makeTempFile(
            at: tempFilesDirectory.appendingPathComponent("image_EXPIRED.jpeg"),
            modified: beyond24Hours
        )

        let removed = PopopxMediaEditStorage.purgeExpiredTemporaryMedia(
            now: now,
            editDirectory: editDirectory,
            tempFilesDirectory: tempFilesDirectory
        )

        XCTAssertEqual(
            Set(removed.map(\.lastPathComponent)),
            ["picked_video-EXPIRED.mov", "image_EXPIRED.jpeg"]
        )
        XCTAssertTrue(FileManager.default.fileExists(atPath: keptEdit.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: expiredEdit.path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: keptTemp.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: expiredTemp.path))

        let missingDirectory = root.appendingPathComponent("missing", isDirectory: true)
        XCTAssertTrue(
            PopopxMediaEditStorage.purgeExpiredTemporaryMedia(
                now: now,
                editDirectory: missingDirectory,
                tempFilesDirectory: missingDirectory
            ).isEmpty
        )
    }

    // MARK: - Image editor: tool row reachability

    // The tool row used to be a horizontal ScrollView sharing its line with Full Image and Done, which
    // clipped "Mosaic" and "AI Mark" off-screen on a 393pt iPhone with no way to scroll them into view.
    @MainActor
    func testImageEditorToolRowHidesNothingBehindScrolling() throws {
        let image = makePatternImage(size: CGSize(width: 120, height: 90))
        let item = PopopxMediaPreviewItem(
            picked: PopopxPickedMedia(content: .simpleImage(image: image), isLivePhoto: false)
        )
        let windowScene = try XCTUnwrap(
            UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first,
            "No window scene is available to host the editor"
        )
        for width in [393.0, 320.0] {
            let host = UIHostingController(
                rootView: AnyView(
                    MediaLightweightEditorView(
                        item: item,
                        fullImage: .constant(false),
                        onCancel: {},
                        onDone: { _ in }
                    )
                    .frame(width: width, height: 852)
                )
            )
            let window = UIWindow(windowScene: windowScene)
            window.overrideUserInterfaceStyle = .dark
            window.rootViewController = host
            window.frame = CGRect(x: 0, y: 0, width: width, height: 852)
            window.isHidden = false
            defer {
                window.isHidden = true
                window.rootViewController = nil
            }
            host.view.layoutIfNeeded()
            RunLoop.current.run(until: Date().addingTimeInterval(0.2))
            XCTAssertGreaterThan(host.view.subviews.count, 0, "The editor produced no view tree to inspect")
            XCTAssertTrue(
                scrollViews(in: host.view).isEmpty,
                "Tools must be laid out flat; a scroll view at width \(width)pt can hide tools"
            )
        }
    }

    // Positive control for the assertion above: the same traversal must see a scroll view when one exists,
    // otherwise "no scroll views" would just mean the tree was never built.
    @MainActor
    func testScrollViewTraversalSeesAScrollableView() throws {
        let windowScene = try XCTUnwrap(
            UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
        )
        let host = UIHostingController(
            rootView: AnyView(
                ScrollView(.horizontal) {
                    ForEach(0..<5, id: \.self) { _ in
                        Color.red.frame(width: 80, height: 80)
                    }
                }
            )
        )
        let window = UIWindow(windowScene: windowScene)
        window.rootViewController = host
        window.frame = CGRect(x: 0, y: 0, width: 393, height: 200)
        window.isHidden = false
        defer {
            window.isHidden = true
            window.rootViewController = nil
        }
        host.view.layoutIfNeeded()
        RunLoop.current.run(until: Date().addingTimeInterval(0.2))
        XCTAssertFalse(scrollViews(in: host.view).isEmpty, "Traversal cannot see a UIScrollView it should find")
    }

    @MainActor
    func testEveryLocalizedToolLabelFitsItsColumn() throws {
        // Mirrors bottomBar: 14pt horizontal padding, 4pt gaps across the five tools plus Done. The Done
        // pill is fixedSize, so each locale must be measured with its own string — the tool columns are
        // whatever is left over.
        let narrowestWidth: CGFloat = 320
        let doneFont = UIFont.systemFont(ofSize: 14, weight: .bold)
        let smallestFont = UIFont.systemFont(ofSize: 10 * 0.7, weight: .medium)
        let bundles = localisationBundles()
        XCTAssertFalse(bundles.isEmpty, "No .lproj bundles in the app to measure tool labels against")
        for bundle in bundles {
            let locale = bundle.localizations.first ?? bundle.bundlePath
            let doneLabel = bundle.localizedString(forKey: "Done", value: "Done", table: nil)
            let doneWidth = ceil(
                (doneLabel as NSString).size(withAttributes: [.font: doneFont]).width + 24
            )
            let column = (narrowestWidth - 28 - 4 * 5 - doneWidth) / 5
            XCTAssertGreaterThan(column, 24, "\(locale): the Done pill (\"\(doneLabel)\") leaves no room for the tool columns")
            for tool in PopopxImageEditTool.allCases {
                let label = bundle.localizedString(forKey: tool.labelKey, value: tool.labelKey, table: nil)
                let rect = (label as NSString).boundingRect(
                    with: CGSize(width: column, height: 400),
                    options: [.usesLineFragmentOrigin],
                    attributes: [.font: smallestFont],
                    context: nil
                )
                let lines = ceil(rect.height / smallestFont.lineHeight)
                XCTAssertLessThanOrEqual(
                    lines, 2,
                    "\"\(label)\" (\(tool.rawValue), \(locale)) needs \(Int(lines)) lines in a \(Int(column))pt column"
                )
            }
        }
    }

    private func localisationBundles() -> [Bundle] {
        let contents = try? FileManager.default.contentsOfDirectory(
            at: Bundle.main.bundleURL,
            includingPropertiesForKeys: nil
        )
        return (contents ?? [])
            .filter { $0.pathExtension == "lproj" }
            .compactMap { Bundle(url: $0) }
    }

    private func scrollViews(in view: UIView) -> [UIScrollView] {
        var found: [UIScrollView] = []
        if let scroller = view as? UIScrollView {
            found.append(scroller)
        }
        for subview in view.subviews {
            found.append(contentsOf: scrollViews(in: subview))
        }
        return found
    }

    // MARK: - Fixtures & assertions

    private struct RGBA {
        let r: Double
        let g: Double
        let b: Double
        let a: Double
    }

    private final class VideoProgressRecorder: @unchecked Sendable {
        private let lock = NSLock()
        private var storage: [Double] = []

        func record(_ value: Double) {
            lock.lock()
            storage.append(value)
            lock.unlock()
        }

        var values: [Double] {
            lock.lock()
            defer { lock.unlock() }
            return storage
        }
    }

    private func makeTempDirectory() throws -> URL {
        let url = FileManager.default.temporaryDirectory
            .appendingPathComponent("PopopxMediaPreSendEditTests-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        return url
    }

    @discardableResult
    private func makeTempFile(at url: URL, modified: Date) throws -> URL {
        try Data([0x50, 0x4F, 0x50]).write(to: url)
        try FileManager.default.setAttributes([.modificationDate: modified], ofItemAtPath: url.path)
        return url
    }

    private func makeHalfImage(width: Int, height: Int, left: UIColor, right: UIColor) -> UIImage {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        return UIGraphicsImageRenderer(
            size: CGSize(width: width, height: height),
            format: format
        ).image { context in
            let cg = context.cgContext
            let rect = CGRect(x: 0, y: 0, width: width, height: height)
            cg.setFillColor(left.cgColor)
            cg.fill(CGRect(x: 0, y: 0, width: rect.width / 2, height: rect.height))
            cg.setFillColor(right.cgColor)
            cg.fill(CGRect(x: rect.width / 2, y: 0, width: rect.width / 2, height: rect.height))
        }
    }

    private func makeSolidImage(size: CGSize, color: UIColor) -> UIImage {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        return UIGraphicsImageRenderer(size: size, format: format).image { context in
            context.cgContext.setFillColor(color.cgColor)
            context.cgContext.fill(CGRect(origin: .zero, size: size))
        }
    }

    private func makePatternImage(size: CGSize) -> UIImage {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        return UIGraphicsImageRenderer(size: size, format: format).image { context in
            let cg = context.cgContext
            let tile: CGFloat = 5
            var row = 0
            var y: CGFloat = 0
            while y < size.height {
                var col = 0
                var x: CGFloat = 0
                while x < size.width {
                    let white = (row + col) % 2 == 0
                    cg.setFillColor((white ? UIColor.white : UIColor.black).cgColor)
                    cg.fill(CGRect(
                        x: x,
                        y: y,
                        width: min(tile, size.width - x),
                        height: min(tile, size.height - y)
                    ))
                    x += tile
                    col += 1
                }
                y += tile
                row += 1
            }
        }
    }

    private func makeAIMarkFixtureImage(size: CGSize) -> UIImage {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        return UIGraphicsImageRenderer(size: size, format: format).image { context in
            let cg = context.cgContext
            cg.setFillColor(UIColor(red: 0, green: 0, blue: 1, alpha: 1).cgColor)
            cg.fill(CGRect(origin: .zero, size: size))
            cg.setFillColor(UIColor(red: 1, green: 0, blue: 0, alpha: 1).cgColor)
            cg.fill(CGRect(x: 80, y: 50, width: 30, height: 20))
        }
    }

    private func makeTextAIMarkImage(text: String, size: CGSize) -> UIImage {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        return UIGraphicsImageRenderer(size: size, format: format).image { _ in
            UIColor.white.setFill()
            UIBezierPath(rect: CGRect(origin: .zero, size: size)).fill()
            let attributes: [NSAttributedString.Key: Any] = [
                .font: UIFont.systemFont(ofSize: 48, weight: .bold),
                .foregroundColor: UIColor.black,
            ]
            let textSize = (text as NSString).size(withAttributes: attributes)
            (text as NSString).draw(
                at: CGPoint(x: size.width - textSize.width - 28, y: size.height - textSize.height - 20),
                withAttributes: attributes
            )
        }
    }

    private func pixelColor(in image: UIImage, x: Int, y: Int) -> RGBA? {
        guard let cg = image.cgImage else { return nil }
        let clampedX = min(max(x, 0), cg.width - 1)
        let clampedY = min(max(y, 0), cg.height - 1)
        guard let cropped = cg.cropping(to: CGRect(x: clampedX, y: clampedY, width: 1, height: 1)) else {
            return nil
        }
        var bytes = [UInt8](repeating: 0, count: 4)
        let rendered = bytes.withUnsafeMutableBytes { raw -> Bool in
            guard let context = CGContext(
                data: raw.baseAddress,
                width: 1,
                height: 1,
                bitsPerComponent: 8,
                bytesPerRow: 4,
                space: CGColorSpaceCreateDeviceRGB(),
                bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
            ) else {
                return false
            }
            context.interpolationQuality = .none
            context.draw(cropped, in: CGRect(x: 0, y: 0, width: 1, height: 1))
            return true
        }
        guard rendered else { return nil }
        let a = Double(bytes[3]) / 255
        if a > 0 && a < 1 {
            return RGBA(
                r: Double(bytes[0]) / 255 / a,
                g: Double(bytes[1]) / 255 / a,
                b: Double(bytes[2]) / 255 / a,
                a: a
            )
        }
        return RGBA(
            r: Double(bytes[0]) / 255,
            g: Double(bytes[1]) / 255,
            b: Double(bytes[2]) / 255,
            a: a
        )
    }

    private func colorDistance(_ lhs: RGBA, _ rhs: RGBA) -> Double {
        max(abs(lhs.r - rhs.r), max(abs(lhs.g - rhs.g), abs(lhs.b - rhs.b)))
    }

    private func writeJPEGWithMetadata(at url: URL, width: Int, height: Int) throws {
        let colorSpace = CGColorSpaceCreateDeviceRGB()
        guard let context = CGContext(
            data: nil,
            width: width,
            height: height,
            bitsPerComponent: 8,
            bytesPerRow: width * 4,
            space: colorSpace,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else {
            throw FixtureError.contextCreationFailed
        }
        context.setFillColor(UIColor(red: 0.9, green: 0.2, blue: 0.2, alpha: 1).cgColor)
        context.fill(CGRect(x: 0, y: 0, width: width / 2, height: height))
        context.setFillColor(UIColor(red: 0.2, green: 0.3, blue: 0.9, alpha: 1).cgColor)
        context.fill(CGRect(x: width / 2, y: 0, width: width / 2, height: height))
        guard let cgImage = context.makeImage(),
              let destination = CGImageDestinationCreateWithURL(
                url as CFURL,
                UTType.jpeg.identifier as CFString,
                1,
                nil
              ) else {
            throw FixtureError.imageEncodingFailed
        }
        let properties: [CFString: Any] = [
            kCGImageDestinationLossyCompressionQuality: 0.92,
            kCGImagePropertyExifDictionary: [
                kCGImagePropertyExifUserComment: "POPOPX-TEST-SECRET" as NSString,
                kCGImagePropertyExifDateTimeOriginal: "2026:12:27 10:00:00" as NSString,
                kCGImagePropertyExifLensModel: "SecretLens" as NSString,
            ],
            kCGImagePropertyGPSDictionary: [
                kCGImagePropertyGPSLatitude: 37.77 as NSNumber,
                kCGImagePropertyGPSLatitudeRef: "N" as NSString,
                kCGImagePropertyGPSLongitude: 122.42 as NSNumber,
                kCGImagePropertyGPSLongitudeRef: "W" as NSString,
            ],
            kCGImagePropertyTIFFDictionary: [
                kCGImagePropertyTIFFMake: "SecretMake" as NSString,
                kCGImagePropertyTIFFModel: "SecretModel" as NSString,
            ],
        ]
        CGImageDestinationAddImage(destination, cgImage, properties as CFDictionary)
        guard CGImageDestinationFinalize(destination) else {
            throw FixtureError.imageEncodingFailed
        }
    }

    private func imageProperties(at url: URL) -> [CFString: Any] {
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any] else {
            return [:]
        }
        return properties
    }

    private func pixelDimension(_ properties: [CFString: Any], key: CFString) -> Int {
        (properties[key] as? NSNumber)?.intValue ?? 0
    }

    private func assertMetadataFree(
        _ properties: [CFString: Any],
        file: StaticString = #filePath,
        line: UInt = #line
    ) {
        XCTAssertNil(properties[kCGImagePropertyGPSDictionary], file: file, line: line)
        XCTAssertNil(properties[kCGImagePropertyExifDictionary], file: file, line: line)
        XCTAssertNil(properties[kCGImagePropertyExifAuxDictionary], file: file, line: line)
        XCTAssertNil(properties[kCGImagePropertyIPTCDictionary], file: file, line: line)
        XCTAssertNil(properties[kCGImagePropertyMakerAppleDictionary], file: file, line: line)
        let tiff = properties[kCGImagePropertyTIFFDictionary] as? [CFString: Any] ?? [:]
        XCTAssertNil(tiff[kCGImagePropertyTIFFMake], file: file, line: line)
        XCTAssertNil(tiff[kCGImagePropertyTIFFModel], file: file, line: line)
        XCTAssertNil(tiff[kCGImagePropertyTIFFSoftware], file: file, line: line)
        XCTAssertNil(tiff[kCGImagePropertyTIFFArtist], file: file, line: line)
        XCTAssertNil(tiff[kCGImagePropertyTIFFImageDescription], file: file, line: line)
        XCTAssertNil(tiff[kCGImagePropertyTIFFDateTime], file: file, line: line)
    }

    private func assertNoRawMetadataBytes(
        at url: URL,
        file: StaticString = #filePath,
        line: UInt = #line
    ) {
        let data = (try? Data(contentsOf: url)) ?? Data()
        for marker in ["Exif\u{0}\u{0}", "POPOPX-TEST-SECRET", "SecretLens", "SecretMake", "SecretModel"] {
            XCTAssertNil(data.range(of: Data(marker.utf8)), "Unexpected raw metadata \(marker)", file: file, line: line)
        }
    }

    private func makeTestVideo(at url: URL, duration: Double, size: CGSize) async throws {
        try? FileManager.default.removeItem(at: url)
        let writer = try AVAssetWriter(outputURL: url, fileType: .mp4)
        let width = Int(size.width)
        let height = Int(size.height)
        let settings: [String: Any] = [
            AVVideoCodecKey: AVVideoCodecType.h264,
            AVVideoWidthKey: width,
            AVVideoHeightKey: height,
        ]
        let input = AVAssetWriterInput(mediaType: .video, outputSettings: settings)
        input.expectsMediaDataInRealTime = false
        let adaptor = AVAssetWriterInputPixelBufferAdaptor(
            assetWriterInput: input,
            sourcePixelBufferAttributes: [
                kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
                kCVPixelBufferWidthKey as String: width,
                kCVPixelBufferHeightKey as String: height,
            ]
        )
        guard writer.canAdd(input) else { throw FixtureError.videoWriterFailed }
        writer.add(input)
        guard writer.startWriting() else { throw FixtureError.videoWriterFailed }
        writer.startSession(atSourceTime: .zero)
        guard let pool = adaptor.pixelBufferPool else { throw FixtureError.videoWriterFailed }

        let fps: Int32 = 10
        let frameCount = max(1, Int((duration * Double(fps)).rounded()))
        for frame in 0..<frameCount {
            while !input.isReadyForMoreMediaData {
                try await Task.sleep(nanoseconds: 5_000_000)
            }
            var pixelBuffer: CVPixelBuffer?
            guard CVPixelBufferPoolCreatePixelBuffer(nil, pool, &pixelBuffer) == kCVReturnSuccess,
                  let buffer = pixelBuffer else {
                throw FixtureError.videoWriterFailed
            }
            fillTestPixelBuffer(buffer, frame: frame, width: width, height: height)
            let presentationTime = CMTime(value: CMTimeValue(frame), timescale: fps)
            guard adaptor.append(buffer, withPresentationTime: presentationTime) else {
                throw FixtureError.videoWriterFailed
            }
        }
        input.markAsFinished()
        await withCheckedContinuation { continuation in
            writer.finishWriting {
                continuation.resume()
            }
        }
        guard writer.status == .completed else {
            throw writer.error ?? FixtureError.videoWriterFailed
        }
    }

    private func fillTestPixelBuffer(_ buffer: CVPixelBuffer, frame: Int, width: Int, height: Int) {
        CVPixelBufferLockBaseAddress(buffer, [])
        defer { CVPixelBufferUnlockBaseAddress(buffer, []) }
        guard let base = CVPixelBufferGetBaseAddress(buffer),
              let context = CGContext(
                data: base,
                width: width,
                height: height,
                bitsPerComponent: 8,
                bytesPerRow: CVPixelBufferGetBytesPerRow(buffer),
                space: CGColorSpaceCreateDeviceRGB(),
                bitmapInfo: CGBitmapInfo.byteOrder32Little.rawValue
                    | CGImageAlphaInfo.premultipliedFirst.rawValue
              ) else {
            return
        }
        let shade = CGFloat((frame % 10)) / 10
        context.setFillColor(UIColor(red: 0.2 + shade * 0.6, green: 0.4, blue: 0.8 - shade * 0.4, alpha: 1).cgColor)
        context.fill(CGRect(x: 0, y: 0, width: width, height: height))
    }

    private enum FixtureError: Error {
        case contextCreationFailed
        case imageEncodingFailed
        case videoWriterFailed
    }
}
