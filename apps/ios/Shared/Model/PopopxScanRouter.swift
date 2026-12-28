//
//  PopopxScanRouter.swift
//  POPOPX (iOS)
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//

import Foundation
import PopopxMeshKit

/// One classification of a scanned or pasted code, shared by every scanner in the app.
///
/// The generic Scan page (`ConnectView` inside `NewChatView`) and the desktop pairing page
/// (`ConnectDesktopView`) both classify first and hand the payload to the flow that owns its
/// shape, so the same QR code behaves the same wherever it is scanned.
enum PopopxScannedPayload: Equatable {
    /// A desktop pairing invitation in the core's `xrcp:/…` wire form (`RCSignedInvitation`
    /// once signed). The string travels unchanged to `connectRemoteCtrl(desktopAddress:)`.
    case desktopPairing(String)
    /// `popopx://link-device…` — opens the DeviceSync authorize card.
    case deviceLinkOffer(String)
    /// A PECS hardware pairing code (`popopx://pair…`).
    case pecsPairing(String)
    /// An ESP32 hardware node pairing code (`PXQ1`, `popopx://pair?v=1&p=…`).
    case hardwareNodePairing(String)
    /// A sealed `/i/v1/` invite; the connect plan opens the envelope.
    case opaqueChatLink(String)
    /// A plain POPOPX connection link.
    case chatLink(String)
    /// A `popopx://health/sync` link: one user-requested health read, sealed on this phone.
    case healthSync(String)
    /// A `popopx://service/<service_id>?fp=…&channel=…` join link. The business router parses it
    /// strictly and shows the join confirmation sheet (or "invalid service code" for a claimed but
    /// malformed form — telling the user so beats letting a generic classifier misread it).
    case businessService(String)
    /// A `@name` reference to a contact or group.
    case contactName(String)
    /// Matches none of the above.
    case unknown

    /// The text as scanned, trimmed the same way the parsers trim it.
    var text: String {
        switch self {
        case let .desktopPairing(t), let .deviceLinkOffer(t), let .pecsPairing(t),
             let .hardwareNodePairing(t),
             let .healthSync(t), let .businessService(t), let .opaqueChatLink(t), let .chatLink(t), let .contactName(t):
            return t
        case .unknown:
            return ""
        }
    }
}

/// The shared classifier behind both scanners. Pure: no side effects and no singletons, so the
/// hosts act on the result and the table itself is unit-testable.
enum PopopxScanRouter {
    /// - Parameter nowSeconds: injected so the expiry-sensitive PECS parser is deterministic in tests.
    static func classify(
        _ raw: String,
        nowSeconds: Int64 = Int64(Date().timeIntervalSince1970)
    ) -> PopopxScannedPayload {
        let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if isDesktopPairingInvitation(text) { return .desktopPairing(text) }
        if PopopxHealthSyncRoute.matches(text) { return .healthSync(text) }
        // The business join grammar is a whole prefix of its own (`popopx://service/`) and is disjoint
        // from the eco form (`popopx://service?uri=…`, no path segment) and from every invitation
        // parser below, so it is claimed before them: a claimed-but-malformed link still belongs to
        // the business flow, which answers "invalid service code" instead of a generic parse failure.
        if PopopxServiceLink.claims(text) { return .businessService(text) }
        if PopopxLinkOffer.parse(from: text) != nil { return .deviceLinkOffer(text) }
        if (try? PopopxHardwarePairQR(uri: text)) != nil { return .hardwareNodePairing(text) }
        if (try? PopopxPECSOffer.parse(uri: text, nowSeconds: nowSeconds)) != nil
            || PopopxPECSPairRequest(legacyText: text) != nil {
            return .pecsPairing(text)
        }
        if PopopxOpaqueInviteCodec.looksLikeOpaqueLink(text) { return .opaqueChatLink(text) }
        switch strConnectTarget(text) {
        case .link: return .chatLink(text)
        case let .name(text: name, nameInfo: _): return .contactName(name)
        case .none: return .unknown
        }
    }

    /// Coarse shape of the invitation `RCInvitation.strEncode` produces and the core's parser
    /// accepts: `xrcp:/<ca>@<host>:<port>#/?<query>`, the signed form adding `&ssig=…&idsig=…`.
    /// Deliberately not a full parse — the core re-parses strictly and answers `badInvitation`;
    /// this check only decides which flow a scanned code belongs to.
    static func isDesktopPairingInvitation(_ text: String) -> Bool {
        guard text.hasPrefix("xrcp:/") else { return false }
        guard let marker = text.range(of: "#/?") else { return false }
        let authority = text[text.index(text.startIndex, offsetBy: 6)..<marker.lowerBound]
        guard authority.contains("@"), authority.contains(":") else { return false }
        return text[marker.upperBound...]
            .split(separator: "&", omittingEmptySubsequences: false)
            .contains { $0.hasPrefix("v=") }
    }

    /// `host:port` from a desktop invitation, for failure copy that names the destination
    /// ("could not reach the Mac at 192.168.3.161:54938"). Display only — the core re-parses and
    /// verifies the invitation itself.
    static func desktopPairingEndpoint(_ text: String) -> String? {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix("xrcp:/") else { return nil }
        guard let marker = trimmed.range(of: "#/?") else { return nil }
        let authority = trimmed[trimmed.index(trimmed.startIndex, offsetBy: 6)..<marker.lowerBound]
        guard let at = authority.lastIndex(of: "@") else { return nil }
        let hostPort = authority[authority.index(after: at)...]
        guard let colon = hostPort.lastIndex(of: ":"),
              colon > hostPort.startIndex,
              let port = Int(hostPort[hostPort.index(after: colon)...]),
              (1...65535).contains(port)
        else { return nil }
        return String(hostPort)
    }
}
