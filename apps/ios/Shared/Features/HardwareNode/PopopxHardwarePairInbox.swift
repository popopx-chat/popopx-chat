//
//  PopopxHardwarePairInbox.swift
//  POPOPX (iOS)
//
//  Where a scanned or pasted `popopx://pair?v=1&p=...` PXQ1 hardware node code lands
//  regardless of which surface saw it first. The Connect scanner, the photo picker,
//  the Add Friend view and the deep-link funnel all feed this one inbox; the surface
//  that owns the attach point presents the confirmation sheet.
//

import Combine
import Foundation
import PopopxMeshKit

@MainActor
final class PopopxHardwarePairInbox: ObservableObject {
    static let shared = PopopxHardwarePairInbox()

    enum AttachPoint {
        case scanner
        case url
        case addFriend
    }

    struct Pending: Identifiable {
        let qr: PopopxHardwarePairQR
        let attach: AttachPoint

        var id: String {
            let surface: String
            switch attach {
            case .scanner: surface = "scanner"
            case .url: surface = "url"
            case .addFriend: surface = "addFriend"
            }
            return "\(surface)-\(qr.nodeID)-\(qr.nonce.base64EncodedString())"
        }
    }

    @Published var pending: Pending?

    private init() {}

    func handleScanned(text: String) -> Bool {
        guard let qr = Self.parse(text) else { return false }
        pending = Pending(qr: qr, attach: .scanner)
        return true
    }

    func handleAddFriend(text: String) -> Bool {
        guard let qr = Self.parse(text) else { return false }
        pending = Pending(qr: qr, attach: .addFriend)
        return true
    }

    func handleURLOpen(_ url: URL) -> Bool {
        guard url.scheme?.lowercased() == "popopx",
              url.host?.lowercased() == "pair"
        else { return false }
        guard let qr = Self.parse(url.absoluteString) else { return false }
        pending = Pending(qr: qr, attach: .url)
        return true
    }

    func clear() {
        pending = nil
    }

    private static func parse(_ text: String) -> PopopxHardwarePairQR? {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        return try? PopopxHardwarePairQR(uri: trimmed)
    }
}
