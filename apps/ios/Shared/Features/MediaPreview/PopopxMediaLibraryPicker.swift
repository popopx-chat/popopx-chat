//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
// Raw PHPicker bridge for the pre-send preview. Unlike LibraryMediaListPicker it keeps the
// picked files at their original quality so editing and the 原图 (Full Image) switch operate on
// the real source; metadata stripping happens in PopopxMediaPrivacyGate right before sending.
//

import Foundation
import PhotosUI
import SwiftUI
import UniformTypeIdentifiers

struct PopopxMediaLibraryPicker: UIViewControllerRepresentable {
    typealias UIViewControllerType = PHPickerViewController

    var selectionLimit: Int = 10
    var filter: PHPickerFilter = .any(of: [.images, .videos])
    var onPicked: ([PopopxPickedMedia]) -> Void
    var onCancel: () -> Void

    final class Coordinator: NSObject, PHPickerViewControllerDelegate {
        let parent: PopopxMediaLibraryPicker

        init(_ parent: PopopxMediaLibraryPicker) {
            self.parent = parent
        }

        func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
            guard !results.isEmpty else {
                Task { @MainActor in parent.onCancel() }
                return
            }
            Task {
                var picked: [PopopxPickedMedia] = []
                for result in results {
                    if let item = await loadItem(result.itemProvider) {
                        picked.append(item)
                    }
                }
                let final = picked
                await MainActor.run {
                    parent.onPicked(final)
                }
            }
        }

        private func loadItem(_ provider: NSItemProvider) async -> PopopxPickedMedia? {
            if provider.hasItemConformingToTypeIdentifier(UTType.movie.identifier) {
                return await loadVideo(provider)
            }
            let isLivePhoto = provider.hasItemConformingToTypeIdentifier("com.apple.live-photo-bundle")
                || provider.hasItemConformingToTypeIdentifier("com.apple.live-photo")
            if provider.hasItemConformingToTypeIdentifier(UTType.data.identifier)
                || provider.hasItemConformingToTypeIdentifier(UTType.image.identifier) {
                if let content = await loadImageData(provider) {
                    return PopopxPickedMedia(content: content, isLivePhoto: isLivePhoto)
                }
            }
            if provider.canLoadObject(ofClass: UIImage.self), let image = await loadImage(provider) {
                return PopopxPickedMedia(content: .simpleImage(image: image), isLivePhoto: isLivePhoto)
            }
            return nil
        }

        private func loadImageData(_ provider: NSItemProvider) async -> UploadContent? {
            await withCheckedContinuation { continuation in
                loadFileURL(provider, type: imageFileType(provider)) { url in
                    if let url, let content = UploadContent.loadImageFileFromURL(url: url) {
                        continuation.resume(returning: content)
                    } else {
                        continuation.resume(returning: nil)
                    }
                }
            }
        }

        private func imageFileType(_ provider: NSItemProvider) -> UTType {
            let original = provider.hasItemConformingToTypeIdentifier(UTType.png.identifier)
                || provider.hasItemConformingToTypeIdentifier(UTType.gif.identifier)
            return original || !provider.hasItemConformingToTypeIdentifier(UTType.jpeg.identifier)
                ? UTType.data
                : UTType.jpeg
        }

        private func loadImage(_ provider: NSItemProvider) async -> UIImage? {
            await withCheckedContinuation { continuation in
                provider.loadObject(ofClass: UIImage.self) { object, error in
                    if let error {
                        logger.error("PopopxMediaLibraryPicker image error: \(error.localizedDescription)")
                        continuation.resume(returning: nil)
                    } else {
                        continuation.resume(returning: object as? UIImage)
                    }
                }
            }
        }

        private func loadVideo(_ provider: NSItemProvider) async -> PopopxPickedMedia? {
            let copiedURL: URL? = await withCheckedContinuation { continuation in
                loadFileURL(provider, type: UTType.movie) { url in
                    guard let url else {
                        continuation.resume(returning: nil)
                        return
                    }
                    let ext = url.pathExtension.isEmpty ? "mov" : url.pathExtension
                    let destination = PopopxMediaEditStorage.newURL(ext: ext, prefix: "picked_video")
                    do {
                        try FileManager.default.copyItem(at: url, to: destination)
                        continuation.resume(returning: destination)
                    } catch {
                        logger.error("PopopxMediaLibraryPicker video copy error: \(error.localizedDescription)")
                        continuation.resume(returning: nil)
                    }
                }
            }
            guard let copiedURL else { return nil }
            guard let content = await UploadContent.loadVideoFromURL(url: copiedURL) else {
                PopopxMediaEditStorage.remove(copiedURL)
                return nil
            }
            return PopopxPickedMedia(content: content, isLivePhoto: false)
        }

        private func loadFileURL(_ provider: NSItemProvider, type: UTType, completion: @escaping (URL?) -> Void) {
            provider.loadFileRepresentation(forTypeIdentifier: type.identifier) { url, error in
                if let error {
                    logger.error("PopopxMediaLibraryPicker loadFileURL error: \(error.localizedDescription)")
                    completion(nil)
                } else {
                    completion(url)
                }
            }
        }
    }

    func makeCoordinator() -> Coordinator {
        Coordinator(self)
    }

    func makeUIViewController(context: Context) -> PHPickerViewController {
        var config = PHPickerConfiguration()
        config.filter = filter
        config.selectionLimit = selectionLimit
        config.selection = .ordered
        config.preferredAssetRepresentationMode = .current
        let controller = PHPickerViewController(configuration: config)
        controller.delegate = context.coordinator
        return controller
    }

    func updateUIViewController(_ uiViewController: PHPickerViewController, context: Context) {}
}
