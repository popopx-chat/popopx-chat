//
//  PopopxInviteMeshFingerprint.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The optional `mesh_fp` query extension on connection links. Old links without it parse exactly as
//  before; new links carry the static mesh public-key digest so the recipient can bind both channels
//  on first connect. The parameter is removed before the SMP core ever sees the link.
//

import Foundation

public struct PopopxInviteMeshFingerprintResult: Equatable, Sendable {
    public let cleanURI: String
    public let meshFingerprintHex: String?

    public init(cleanURI: String, meshFingerprintHex: String?) {
        self.cleanURI = cleanURI
        self.meshFingerprintHex = meshFingerprintHex
    }
}

public enum PopopxInviteMeshFingerprint {
    public static let parameterName = "mesh_fp"

    /// Appends `mesh_fp=<64 lowercase hex>` into the link's active query (the fragment query when
    /// one exists, because contact links put their parameters after `#/?`). Existing `mesh_fp`
    /// parameters are replaced, never duplicated. An invalid fingerprint leaves the URI untouched.
    public static func attach(to uri: String, meshFingerprintHex: String?) -> String {
        guard let raw = meshFingerprintHex?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(),
              PopopxMeshIdentity.isValidMeshFingerprint(raw)
        else { return uri }
        guard let range = activeQueryRange(in: uri) else {
            let separator = uri.contains("?") ? "&" : "?"
            return uri + separator + "\(parameterName)=\(raw)"
        }
        let query = String(uri[range.query])
        let filtered = query.split(separator: "&", omittingEmptySubsequences: true)
            .map(String.init)
            .filter { !isMeshFingerprintItem($0) }
        let joined = (filtered + ["\(parameterName)=\(raw)"]).joined(separator: "&")
        let prefix = String(uri[..<range.query.lowerBound])
        let suffix = String(uri[range.query.upperBound...])
        return prefix + joined + suffix
    }

    /// Extracts and strips every `mesh_fp` parameter. A missing parameter is the legacy case: the
    /// original URI is returned unchanged with nil fingerprint. A malformed value is stripped too,
    /// so it can never leak into the SMP parser, and reported as nil.
    public static func extract(from uri: String) -> PopopxInviteMeshFingerprintResult {
        guard let range = activeQueryRange(in: uri) else {
            return PopopxInviteMeshFingerprintResult(cleanURI: uri, meshFingerprintHex: nil)
        }
        let query = String(uri[range.query])
        let items = query.split(separator: "&", omittingEmptySubsequences: true).map(String.init)
        var fingerprint: String?
        var kept: [String] = []
        for item in items {
            if isMeshFingerprintItem(item) {
                if fingerprint == nil {
                    fingerprint = value(of: item)
                }
            } else {
                kept.append(item)
            }
        }
        let prefix = String(uri[..<range.query.lowerBound])
        let suffix = String(uri[range.query.upperBound...])
        let clean: String
        if kept.isEmpty {
            // Remove the now-empty `?` marker that introduced the active query.
            var cleanPrefix = prefix
            if cleanPrefix.hasSuffix("?") {
                cleanPrefix.removeLast()
            }
            clean = cleanPrefix + suffix
        } else {
            clean = prefix + kept.joined(separator: "&") + suffix
        }
        return PopopxInviteMeshFingerprintResult(cleanURI: clean, meshFingerprintHex: fingerprint)
    }

    /// Backwards-compatible convenience: `extract(from:).cleanURI`.
    public static func stripping(from uri: String) -> String {
        extract(from: uri).cleanURI
    }

    // MARK: Query ranges

    private struct QueryRange {
        let query: Range<String.Index>
    }

    /// Locates the characters holding query parameters, excluding the leading `?`. For links with a
    /// fragment query (`.../contact#/?v=2&smp=…`), that fragment query is the active one; otherwise
    /// it is the ordinary `?` query before any `#`. A link with neither still gets a synthetic empty
    /// range before the fragment (or at the end) so `attach` can add the parameter.
    private static func activeQueryRange(in uri: String) -> QueryRange? {
        if let hash = uri.firstIndex(of: "#") {
            let fragment = uri[uri.index(after: hash)...]
            if let mark = fragment.firstIndex(of: "?") {
                let start = fragment.index(after: mark)
                return QueryRange(query: start..<uri.endIndex)
            }
            // No fragment query: use the main query before '#', or append into the fragment.
            if let mark = uri[..<hash].firstIndex(of: "?") {
                let start = uri.index(after: mark)
                return QueryRange(query: start..<hash)
            }
            // Insert `?mesh_fp=` right after '#'? Contact fragments are `/#/...`, so append a new
            // query at the end of the fragment with a leading '?'.
            return nil
        }
        if let mark = uri.firstIndex(of: "?") {
            let start = uri.index(after: mark)
            return QueryRange(query: start..<uri.endIndex)
        }
        return nil
    }

    private static func isMeshFingerprintItem(_ item: String) -> Bool {
        item == parameterName || item.hasPrefix(parameterName + "=")
    }

    private static func value(of item: String) -> String? {
        guard let eq = item.firstIndex(of: "=") else { return nil }
        let raw = String(item[item.index(after: eq)...])
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
        return PopopxMeshIdentity.isValidMeshFingerprint(raw) ? raw : nil
    }
}
