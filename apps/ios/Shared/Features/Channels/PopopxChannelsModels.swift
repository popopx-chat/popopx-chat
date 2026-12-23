//  PopopxChannelsModels.swift
//
//  `popopx.channels.v1` — the channel catalog envelope, locked byte-for-byte to Android's
//  `PopopxChannelsWire.kt` (`chat.popopx.common.channels`, feat/android-parity). The same rules
//  hold here with no local adaptations:
//
//  * canonical bodies are rendered by hand (sorted keys, one escape table) so the Ed25519
//    signatures cover the same bytes on both clients;
//  * strict JSON accessors never coerce: a string is a string, an integer is a JSON integer,
//    booleans and floats fail every numeric field;
//  * three gates verify in order — every shard signature, each video digest + signature, then
//    the envelope signature — followed by the recency check (a strictly newer `generatedAt`);
//  * `ingest` keeps the TOFU pin and the rotation refusal (KEY_MISMATCH stamps `keyChangedAtMs`,
//    which is the one refusal that still writes state).
//
//  The wire names `nodeId` where the rest of the commerce loop wants a `channelId`; the store
//  uses `nodeId` as that identifier (validated against `[A-Za-z0-9_-]{1,64}` before an order or
//  receipt can name it).
//
//  ⚠️ Xcode project integration: hand-wired into the POPOPX (iOS) target, four insertions.

import CoreFoundation
import CryptoKit
import Foundation

// MARK: - Strict wire primitives

/// JSON helpers shared by `popopx.channels.v1` and `popopx.tips.v1`. `JSONSerialization` is used
/// only to build the object tree; every field is then read through the strict accessors below.
enum PopopxWireJSON {
    static func parseObject(_ data: Data) -> [String: Any]? {
        guard let value = try? JSONSerialization.jsonObject(with: data, options: []),
              let object = value as? [String: Any] else { return nil }
        return object
    }

    /// A JSON string only — numbers and booleans are not strings.
    static func strictText(_ object: [String: Any], _ key: String) -> String? {
        object[key] as? String
    }

    /// A `{locale: string}` map only — non-string values are dropped, a non-object fails.
    static func strictTextMap(_ object: [String: Any], _ key: String) -> [String: String] {
        guard let raw = object[key] as? [String: Any] else { return [:] }
        var result: [String: String] = [:]
        for (locale, value) in raw {
            if let text = value as? String { result[locale] = text }
        }
        return result
    }

    /// A JSON integer that fits Int64 — strings, booleans, floats and out-of-range numbers fail.
    static func strictLong(_ object: [String: Any], _ key: String) -> Int64? {
        guard let value = object[key] else { return nil }
        return strictLong(value)
    }

    static func strictLong(_ value: Any) -> Int64? {
        guard let number = value as? NSNumber else { return nil }
        if CFGetTypeID(number) == CFBooleanGetTypeID() { return nil }
        if CFNumberIsFloatType(number) { return nil }
        let int64 = number.int64Value
        guard number.stringValue == String(int64) else { return nil }
        return int64
    }

    static func strictInt(_ object: [String: Any], _ key: String) -> Int? {
        guard let value = strictLong(object, key),
              value >= Int64(Int32.min), value <= Int64(Int32.max) else { return nil }
        return Int(value)
    }

    /// The one canonical string escape table: quote, backslash, the five short escapes, and
    /// `\u00xx` (lowercase hex) for other control characters. `/` and every other scalar stay raw.
    static func appendQuoted(_ out: inout String, _ text: String) {
        out.append("\"")
        escape(into: &out, text)
        out.append("\"")
    }

    static func escape(into out: inout String, _ text: String) {
        let hexDigits: [Character] = Array("0123456789abcdef")
        for scalar in text.unicodeScalars {
            switch scalar.value {
            case 0x22: out.append("\\\"")
            case 0x5C: out.append("\\\\")
            case 0x08: out.append("\\b")
            case 0x0C: out.append("\\f")
            case 0x09: out.append("\\t")
            case 0x0A: out.append("\\n")
            case 0x0D: out.append("\\r")
            case 0x00...0x1F:
                out.append("\\u00")
                out.append(hexDigits[Int(scalar.value >> 4)])
                out.append(hexDigits[Int(scalar.value & 0x0F)])
            default:
                out.unicodeScalars.append(scalar)
            }
        }
    }
}

/// Base64url helpers. Two shapes exist on purpose, matching Android:
/// * `isUnpaddedBase64URL` — the strict shape signatures, keys, IVs and content keys must have;
/// * `decodeURL` — the permissive decoder the pipeline uses on the shard signature/IV fields.
enum PopopxWireBase64 {
    private static let strictAlphabet = Set("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_")

    static func isUnpaddedBase64URL(_ text: String) -> Bool {
        !text.isEmpty && text.allSatisfy { strictAlphabet.contains($0) } && text.count % 4 != 1
    }

    static func decodeURL(_ text: String) -> Data? {
        guard !text.isEmpty else { return nil }
        var normalized = ""
        normalized.reserveCapacity(text.count + 2)
        for scalar in text.unicodeScalars {
            switch scalar {
            case "-": normalized.append("+")
            case "_": normalized.append("/")
            case "+", "/", "=":
                normalized.unicodeScalars.append(scalar)
            default:
                let value = scalar.value
                let isDigit = value >= 48 && value <= 57
                let isUpper = value >= 65 && value <= 90
                let isLower = value >= 97 && value <= 122
                guard isDigit || isUpper || isLower else { return nil }
                normalized.unicodeScalars.append(scalar)
            }
        }
        let remainder = normalized.count % 4
        if remainder == 1 { return nil }
        if remainder == 2 { normalized += "==" } else if remainder == 3 { normalized += "=" }
        return Data(base64Encoded: normalized)
    }

    static func encodeUnpadded(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }
}

enum PopopxWireCrypto {
    static func sha256Hex(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    static func ed25519Verify(publicKey: Data, message: Data, signature: Data) -> Bool {
        guard publicKey.count == 32, signature.count == 64,
              let key = try? Curve25519.Signing.PublicKey(rawRepresentation: publicKey)
        else { return false }
        return key.isValidSignature(signature, for: message)
    }
}

enum PopopxWireInstant {
    /// ISO-8601 to milliseconds, the twin of kotlinx-datetime's `Instant.parse(...).toEpochMilliseconds()`.
    static func millis(_ text: String) -> Int64? {
        guard !text.isEmpty else { return nil }
        let plain = ISO8601DateFormatter()
        plain.formatOptions = [.withInternetDateTime]
        let fractional = ISO8601DateFormatter()
        fractional.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        guard let date = plain.date(from: text) ?? fractional.date(from: text) else { return nil }
        let milliseconds = (date.timeIntervalSince1970 * 1_000).rounded()
        guard milliseconds.isFinite,
              milliseconds >= Double(Int64.min), milliseconds <= Double(Int64.max) else { return nil }
        return Int64(milliseconds)
    }
}

// MARK: - Types

struct PopopxChannelShard: Equatable, Sendable {
    let index: Int
    let url: String
    /// Ciphertext length including the 16-byte GCM tag.
    let bytes: Int64
    /// Unpadded base64url of the 12-byte AES-GCM nonce.
    let iv: String
    /// Lowercase hex SHA-256 of the ciphertext.
    let sha256: String
    let signature: String

    func stringField(_ key: String) -> String? {
        switch key {
        case "iv": return iv
        case "sha256": return sha256
        case "signature": return signature
        case "url": return url
        default: return nil
        }
    }
}

struct PopopxChannelVideo: Equatable, Sendable, Identifiable {
    let id: String
    let title: String
    let creator: String
    let timestamp: String
    let durationSeconds: Int
    /// Empty when the video is locked; otherwise unpadded base64url of the 32-byte AES-GCM key.
    let contentKey: String
    let shards: [PopopxChannelShard]
    let sha256: String
    let signature: String

    var locked: Bool { contentKey.isEmpty }

    var publishedAtMs: Int64 { PopopxWireInstant.millis(timestamp) ?? 0 }

    func stringField(_ key: String) -> String? {
        switch key {
        case "contentKey": return contentKey
        case "creator": return creator
        case "id": return id
        case "sha256": return sha256
        case "signature": return signature
        case "timestamp": return timestamp
        case "title": return title
        default: return nil
        }
    }
}

struct PopopxChannelsFeed: Equatable, Sendable {
    let schema: String
    let generatedAt: String
    let nodeId: String
    let publicKey: String
    let videos: [PopopxChannelVideo]
    let signature: String

    var generatedAtMs: Int64? { PopopxWireInstant.millis(generatedAt) }

    func stringField(_ key: String) -> String? {
        switch key {
        case "generatedAt": return generatedAt
        case "nodeId": return nodeId
        case "publicKey": return publicKey
        case "schema": return schema
        case "signature": return signature
        default: return nil
        }
    }
}

struct PopopxChannelsSnapshot: Equatable, Sendable {
    let videos: [PopopxChannelVideo]
    let generatedAt: String
    let nodeId: String
    let publicKey: String
    /// Milliseconds since 1970 of the first rotation refusal; survives the refused feed.
    let keyChangedAtMs: Int64?

    init(videos: [PopopxChannelVideo], generatedAt: String, nodeId: String, publicKey: String, keyChangedAtMs: Int64?) {
        self.videos = videos
        self.generatedAt = generatedAt
        self.nodeId = nodeId
        self.publicKey = publicKey
        self.keyChangedAtMs = keyChangedAtMs
    }

    init(feed: PopopxChannelsFeed, keyChangedAtMs: Int64? = nil) {
        self.init(
            videos: feed.videos,
            generatedAt: feed.generatedAt,
            nodeId: feed.nodeId,
            publicKey: feed.publicKey,
            keyChangedAtMs: keyChangedAtMs
        )
    }

    var generatedAtMs: Int64? { PopopxWireInstant.millis(generatedAt) }

    /// Stored snapshot reader — the same strict rules as the envelope decoder, without the signature
    /// checks (the bytes were verified before they were stored).
    static func fromJSON(_ data: Data) -> PopopxChannelsSnapshot? {
        guard let obj = PopopxWireJSON.parseObject(data) else { return nil }
        guard let generatedAt = PopopxWireJSON.strictText(obj, "generatedAt"),
              let nodeId = PopopxWireJSON.strictText(obj, "nodeId"),
              let publicKey = PopopxWireJSON.strictText(obj, "publicKey"),
              let rawVideos = obj["videos"] as? [Any] else { return nil }
        var videos: [PopopxChannelVideo] = []
        videos.reserveCapacity(rawVideos.count)
        for raw in rawVideos {
            guard let item = raw as? [String: Any],
                  let video = PopopxChannelsWire.decodeVideo(item) else { return nil }
            videos.append(video)
        }
        var keyChangedAtMs: Int64?
        if let rawKeyChanged = obj["keyChangedAtMs"] {
            keyChangedAtMs = PopopxWireJSON.strictLong(rawKeyChanged)
        }
        return PopopxChannelsSnapshot(
            videos: videos, generatedAt: generatedAt, nodeId: nodeId, publicKey: publicKey,
            keyChangedAtMs: keyChangedAtMs
        )
    }

    func toJSON() -> Data? {
        var object: [String: Any] = [
            "generatedAt": generatedAt,
            "nodeId": nodeId,
            "publicKey": publicKey,
            "videos": videos.map { PopopxChannelsWire.encodeVideo($0) },
        ]
        if let keyChangedAtMs { object["keyChangedAtMs"] = keyChangedAtMs }
        return try? JSONSerialization.data(withJSONObject: object, options: [.sortedKeys])
    }
}

enum PopopxChannelsRefusal: String, Equatable, Sendable {
    case malformedJSON = "MALFORMED_JSON"
    case schema = "SCHEMA"
    case emptyKey = "EMPTY_KEY"
    case emptySig = "EMPTY_SIG"
    case videoShape = "VIDEO_SHAPE"
    case videoDigest = "VIDEO_DIGEST"
    case shardSignature = "SHARD_SIGNATURE"
    case videoSignature = "VIDEO_SIGNATURE"
    case envelopeSignature = "ENVELOPE_SIGNATURE"
    case keyMismatch = "KEY_MISMATCH"
    case stale = "STALE"
}

enum PopopxChannelsVerdict: Equatable, Sendable {
    case accepted(PopopxChannelsFeed)
    case refused(PopopxChannelsRefusal)
}

enum PopopxChannelsApply: Equatable, Sendable {
    case stored(PopopxChannelsSnapshot)
    case refused(PopopxChannelsRefusal, PopopxChannelsSnapshot?)
}

// MARK: - Wire

enum PopopxChannelsWire {
    static let schemaIdentifier = "popopx.channels.v1"
    static let maximumVideos = 30
    static let maximumShardsPerVideo = 512
    static let maximumShardBytes: Int64 = 67_108_864
    static let maximumFeedBytes: Int64 = 2_097_152
    static let artifactFileName = "channels.json"

    private static let ed25519PublicBytes = 32
    private static let aeadNonceBytes = 12

    /// Sorted keys, measured against Foundation's `.sortedKeys` on the Android vectors.
    static let shardBodyKeys = ["bytes", "index", "iv", "sha256", "url"]
    static let shardKeys = ["bytes", "index", "iv", "sha256", "signature", "url"]
    static let videoBodyKeys = ["contentKey", "creator", "durationSeconds", "id", "shards", "timestamp", "title"]
    static let videoKeys = ["contentKey", "creator", "durationSeconds", "id", "sha256", "shards", "signature", "timestamp", "title"]
    static let envelopeBodyKeys = ["generatedAt", "items", "nodeId", "publicKey", "schema"]

    static func isArtifact(fileName: String, byteCount: Int64) -> Bool {
        fileName == artifactFileName && byteCount > 0 && byteCount <= maximumFeedBytes
    }

    // MARK: Canonical bodies

    static func canonicalShardBody(_ shard: PopopxChannelShard) -> Data {
        Data(renderShard(shard, keys: shardBodyKeys).utf8)
    }

    static func canonicalVideoBody(_ video: PopopxChannelVideo) -> Data {
        Data(renderVideo(video, keys: videoBodyKeys, shardKeys: shardKeys).utf8)
    }

    static func canonicalEnvelopeBody(_ feed: PopopxChannelsFeed) -> Data {
        var out = "{"
        for (index, key) in envelopeBodyKeys.enumerated() {
            if index > 0 { out.append(",") }
            PopopxWireJSON.appendQuoted(&out, key)
            out.append(":")
            if key == "items" {
                out.append("[")
                for (videoIndex, video) in feed.videos.enumerated() {
                    if videoIndex > 0 { out.append(",") }
                    out.append(renderVideo(video, keys: videoKeys, shardKeys: shardKeys))
                }
                out.append("]")
            } else {
                PopopxWireJSON.appendQuoted(&out, feed.stringField(key) ?? "")
            }
        }
        out.append("}")
        return Data(out.utf8)
    }

    private static func renderShard(_ shard: PopopxChannelShard, keys: [String]) -> String {
        var out = "{"
        for (index, key) in keys.enumerated() {
            if index > 0 { out.append(",") }
            PopopxWireJSON.appendQuoted(&out, key)
            out.append(":")
            switch key {
            case "bytes": out.append(String(shard.bytes))
            case "index": out.append(String(shard.index))
            default: PopopxWireJSON.appendQuoted(&out, shard.stringField(key) ?? "")
            }
        }
        out.append("}")
        return out
    }

    private static func renderVideo(_ video: PopopxChannelVideo, keys: [String], shardKeys: [String]) -> String {
        var out = "{"
        for (index, key) in keys.enumerated() {
            if index > 0 { out.append(",") }
            PopopxWireJSON.appendQuoted(&out, key)
            out.append(":")
            if key == "durationSeconds" {
                out.append(String(video.durationSeconds))
            } else if key == "shards" {
                out.append("[")
                for (shardIndex, shard) in video.shards.enumerated() {
                    if shardIndex > 0 { out.append(",") }
                    out.append(renderShard(shard, keys: shardKeys))
                }
                out.append("]")
            } else {
                PopopxWireJSON.appendQuoted(&out, video.stringField(key) ?? "")
            }
        }
        out.append("}")
        return out
    }

    // MARK: Parsing

    static func parse(_ bytes: Data) -> PopopxChannelsVerdict {
        if bytes.count > Int(maximumFeedBytes) { return .refused(.malformedJSON) }
        guard let obj = PopopxWireJSON.parseObject(bytes) else { return .refused(.malformedJSON) }

        guard let schema = PopopxWireJSON.strictText(obj, "schema") else { return .refused(.schema) }
        if schema != schemaIdentifier { return .refused(.schema) }

        guard let generatedAt = PopopxWireJSON.strictText(obj, "generatedAt"),
              let nodeId = PopopxWireJSON.strictText(obj, "nodeId"),
              let publicKey = PopopxWireJSON.strictText(obj, "publicKey") else { return .refused(.malformedJSON) }
        if publicKey.isEmpty || keyBytes(publicKey) == nil { return .refused(.emptyKey) }
        guard let signature = PopopxWireJSON.strictText(obj, "signature"), !signature.isEmpty else {
            return .refused(.emptySig)
        }

        guard let rawItems = obj["items"] as? [Any], !rawItems.isEmpty, rawItems.count <= maximumVideos else {
            return .refused(.videoShape)
        }
        var videos: [PopopxChannelVideo] = []
        videos.reserveCapacity(rawItems.count)
        for raw in rawItems {
            guard let item = raw as? [String: Any], let video = decodeVideo(item) else {
                return .refused(.videoShape)
            }
            videos.append(video)
        }
        return .accepted(PopopxChannelsFeed(
            schema: schema, generatedAt: generatedAt, nodeId: nodeId, publicKey: publicKey,
            videos: videos, signature: signature
        ))
    }

    /// Structural decode of one nine-key video object; nil on any deviation. Shared with the
    /// snapshot reader.
    static func decodeVideo(_ video: [String: Any]) -> PopopxChannelVideo? {
        guard let id = PopopxWireJSON.strictText(video, "id"),
              let title = PopopxWireJSON.strictText(video, "title"),
              let creator = PopopxWireJSON.strictText(video, "creator"),
              let timestamp = PopopxWireJSON.strictText(video, "timestamp"),
              let durationSeconds = PopopxWireJSON.strictInt(video, "durationSeconds"),
              let contentKey = PopopxWireJSON.strictText(video, "contentKey") else { return nil }
        if id.isEmpty || durationSeconds < 0 { return nil }
        if !contentKey.isEmpty {
            guard isUnpaddedBase64URL(contentKey), PopopxWireBase64.decodeURL(contentKey)?.count == 32 else {
                return nil
            }
        }
        guard let sha256 = PopopxWireJSON.strictText(video, "sha256"),
              let signature = PopopxWireJSON.strictText(video, "signature") else { return nil }
        if sha256.count != 64 || signature.isEmpty { return nil }

        guard let rawShards = video["shards"] as? [Any],
              !rawShards.isEmpty, rawShards.count <= maximumShardsPerVideo else { return nil }
        var shards: [PopopxChannelShard] = []
        shards.reserveCapacity(rawShards.count)
        for (position, raw) in rawShards.enumerated() {
            guard let shard = raw as? [String: Any],
                  let index = PopopxWireJSON.strictInt(shard, "index"),
                  let url = PopopxWireJSON.strictText(shard, "url"),
                  let bytes = PopopxWireJSON.strictLong(shard, "bytes"),
                  let iv = PopopxWireJSON.strictText(shard, "iv"),
                  let shardSha = PopopxWireJSON.strictText(shard, "sha256"),
                  let shardSig = PopopxWireJSON.strictText(shard, "signature") else { return nil }
            if index != position { return nil }
            if url.isEmpty || bytes <= 0 || bytes > maximumShardBytes { return nil }
            if shardSha.count != 64 || shardSig.isEmpty { return nil }
            if !isUnpaddedBase64URL(iv) || PopopxWireBase64.decodeURL(iv)?.count != aeadNonceBytes { return nil }
            shards.append(PopopxChannelShard(
                index: index, url: url, bytes: bytes, iv: iv, sha256: shardSha, signature: shardSig
            ))
        }
        return PopopxChannelVideo(
            id: id, title: title, creator: creator, timestamp: timestamp,
            durationSeconds: durationSeconds, contentKey: contentKey, shards: shards,
            sha256: sha256, signature: signature
        )
    }

    static func encodeVideo(_ video: PopopxChannelVideo) -> [String: Any] {
        [
            "id": video.id,
            "title": video.title,
            "creator": video.creator,
            "timestamp": video.timestamp,
            "durationSeconds": video.durationSeconds,
            "contentKey": video.contentKey,
            "sha256": video.sha256,
            "signature": video.signature,
            "shards": video.shards.map { shard -> [String: Any] in
                [
                    "index": shard.index,
                    "url": shard.url,
                    "bytes": shard.bytes,
                    "iv": shard.iv,
                    "sha256": shard.sha256,
                    "signature": shard.signature,
                ]
            },
        ]
    }

    // MARK: Verification

    static func verify(
        feed: PopopxChannelsFeed,
        trustedPublicKey: String?,
        newerThanMs: Int64?
    ) -> PopopxChannelsVerdict {
        if let trustedPublicKey, trustedPublicKey != feed.publicKey { return .refused(.keyMismatch) }
        guard let key = keyBytes(feed.publicKey) else { return .refused(.emptyKey) }

        for video in feed.videos {
            for shard in video.shards {
                if !verifySignature(shard.signature, canonicalShardBody(shard), key) {
                    return .refused(.shardSignature)
                }
            }
            let body = canonicalVideoBody(video)
            if PopopxWireCrypto.sha256Hex(body) != video.sha256.lowercased() {
                return .refused(.videoDigest)
            }
            if !verifySignature(video.signature, body, key) {
                return .refused(.videoSignature)
            }
        }
        if !verifySignature(feed.signature, canonicalEnvelopeBody(feed), key) {
            return .refused(.envelopeSignature)
        }
        guard let generatedAtMs = feed.generatedAtMs else { return .refused(.stale) }
        if let newerThanMs, generatedAtMs <= newerThanMs { return .refused(.stale) }
        return .accepted(feed)
    }

    static func verify(bytes: Data, trustedPublicKey: String?, newerThanMs: Int64?) -> PopopxChannelsVerdict {
        switch parse(bytes) {
        case let .refused(reason): return .refused(reason)
        case let .accepted(feed): return verify(feed: feed, trustedPublicKey: trustedPublicKey, newerThanMs: newerThanMs)
        }
    }

    /// TOFU pin + rotation refusal + strict recency. `KEY_MISMATCH` is the one refusal that still
    /// returns updated state (the rotation stamp), and only the first time.
    static func ingest(data: Data, current: PopopxChannelsSnapshot?, nowMs: Int64) -> PopopxChannelsApply {
        switch verify(bytes: data, trustedPublicKey: current?.publicKey, newerThanMs: current?.generatedAtMs) {
        case let .accepted(feed):
            return .stored(PopopxChannelsSnapshot(feed: feed, keyChangedAtMs: current?.keyChangedAtMs))
        case let .refused(reason):
            if reason != .keyMismatch || current == nil || current?.keyChangedAtMs != nil {
                return .refused(reason, current)
            }
            guard let current else { return .refused(reason, nil) }
            return .refused(reason, PopopxChannelsSnapshot(
                videos: current.videos, generatedAt: current.generatedAt, nodeId: current.nodeId,
                publicKey: current.publicKey, keyChangedAtMs: nowMs
            ))
        }
    }

    // MARK: Primitives

    /// The video's AES-GCM key, or nil for a locked video or a malformed key.
    static func contentKeyBytes(_ video: PopopxChannelVideo) -> Data? {
        if video.contentKey.isEmpty { return nil }
        guard let raw = PopopxWireBase64.decodeURL(video.contentKey), raw.count == 32 else { return nil }
        return raw
    }

    static func keyBytes(_ text: String) -> Data? {
        guard isUnpaddedBase64URL(text), let raw = PopopxWireBase64.decodeURL(text),
              raw.count == ed25519PublicBytes else { return nil }
        return raw
    }

    static func verifySignature(_ signature: String, _ body: Data, _ key: Data) -> Bool {
        guard isUnpaddedBase64URL(signature), let raw = PopopxWireBase64.decodeURL(signature) else { return false }
        return PopopxWireCrypto.ed25519Verify(publicKey: key, message: body, signature: raw)
    }

    static func isUnpaddedBase64URL(_ text: String) -> Bool {
        PopopxWireBase64.isUnpaddedBase64URL(text)
    }

    static func instantMillis(_ text: String) -> Int64? {
        PopopxWireInstant.millis(text)
    }
}

// MARK: - Copy

/// Every phrase this module draws. English source text is the catalogue key, one spelling each —
/// keys reused from the previous round already exist in all shipped `.lproj` files.
enum ChannelsCopy {
    static let entryTitle = NSLocalizedString("Channels", comment: "discover entry: video channels")
    static let entrySubtitle = NSLocalizedString(
        "Private video channels from creators you follow, decrypted on this device",
        comment: "discover entry subtitle"
    )
    static let directoryTitle = NSLocalizedString("Recommended channels", comment: "channels directory: section title")
    static let filterAll = NSLocalizedString("All", comment: "channels directory: all categories filter")
    static let feedEmptyTitle = NSLocalizedString("No channel updates yet", comment: "channels feed empty title")
    static let feedEmptyBody = NSLocalizedString(
        "When a creator you follow publishes a signed channel update from their Mac, it appears here.",
        comment: "channels feed empty body"
    )
    static let close = NSLocalizedString("Close", comment: "channels: close button")
    static let retry = NSLocalizedString("Retry", comment: "channels: retry button")
    static let cancel = NSLocalizedString("Cancel", comment: "channels: cancel button")
    static let done = NSLocalizedString("Done", comment: "channels: done button")
    static let copy = NSLocalizedString("Copy", comment: "channels: copy button")
    static let copied = NSLocalizedString("Copied", comment: "channels: copy confirmation")
    static let like = NSLocalizedString("Like", comment: "channels: like action")
    static let liked = NSLocalizedString("Liked", comment: "channels: liked state")
    static let comment = NSLocalizedString("Comment", comment: "channels: comment action")
    static let tip = NSLocalizedString("Tip", comment: "channels: tip action")
    static let unlock = NSLocalizedString("Unlock", comment: "channels: unlock action")
    static let settings = NSLocalizedString("Channel settings", comment: "channels: settings sheet title")

    static let lockedTitle = NSLocalizedString("Locked channel", comment: "channels player: locked overlay title")
    static let lockedBody = NSLocalizedString(
        "This video is encrypted. Unlock the channel to play it.", comment: "channels player: locked overlay body"
    )
    static let downloadProgress = NSLocalizedString(
        "Decrypting fragments…", comment: "channels player: download progress label"
    )
    static let downloadFailed = NSLocalizedString(
        "The fragments could not be verified from any source.", comment: "channels player: download failed"
    )
    static let playbackFetchFailed = NSLocalizedString(
        "The encrypted fragment could not be downloaded.", comment: "channels player: fragment fetch failed"
    )
    static let playbackKeyMissing = NSLocalizedString(
        "This video has no content key on this device yet.", comment: "channels player: key missing"
    )
    static let playbackDecryptFailed = NSLocalizedString(
        "The encrypted fragment could not be decrypted.", comment: "channels player: decrypt failed"
    )

    static let commentTitle = NSLocalizedString("Send a comment", comment: "channels comment: sheet title")
    static let commentPlaceholder = NSLocalizedString(
        "This goes to the creator over the encrypted chat, not as a public comment.",
        comment: "channels comment: field placeholder"
    )
    static let commentSend = NSLocalizedString("Send", comment: "channels comment: send button")
    static let commentSent = NSLocalizedString("Comment sent", comment: "channels comment: sent confirmation")
    static let commentFailed = NSLocalizedString(
        "The comment could not be sent. Pair your Mac Node first.", comment: "channels comment: send failed"
    )

    static let tipTitle = NSLocalizedString("Support this creator", comment: "channels tip: sheet title")
    static let tipNoAddress = NSLocalizedString(
        "The creator has not published a payment address for this channel.", comment: "channels tip: no address"
    )
    static let tipRouteBitcoin = NSLocalizedString("Bitcoin", comment: "channels tip: route bitcoin")
    static let tipRouteLightning = NSLocalizedString("Lightning", comment: "channels tip: route lightning")
    static let tipRouteBTCPay = NSLocalizedString("BTCPay", comment: "channels tip: route btcpay")
    static let tipSats = NSLocalizedString("sats", comment: "channels tip: satoshi unit")
    static func tipAmountLabel(_ sats: Int64) -> String {
        String(format: NSLocalizedString("%lld sats", comment: "channels tip: amount chip"), sats)
    }
    static func tipReference(_ reference: String) -> String {
        String(format: NSLocalizedString("Reference · %@", comment: "channels tip: reference line"), reference)
    }
    static let tipLightningHint = NSLocalizedString(
        "Pay this Lightning address from your wallet; enter the amount there.",
        comment: "channels tip: lightning hint"
    )
    static let tipWalletMissing = NSLocalizedString(
        "No wallet app on this device accepted the payment link.", comment: "channels tip: no wallet"
    )
    static let tipPaidAction = NSLocalizedString(
        "I have paid — send the receipt", comment: "channels tip: confirm payment button"
    )
    static let tipReceiptNote = NSLocalizedString(
        "The receipt records your own declaration; the creator reconciles it on their side.",
        comment: "channels tip: receipt note"
    )
    static let tipReceiptSent = NSLocalizedString(
        "Receipt sent to the creator over the encrypted chat.", comment: "channels tip: receipt confirmation"
    )
    static let tipReceiptFailed = NSLocalizedString(
        "Could not send the receipt. Pair your Mac Node first.", comment: "channels tip: receipt failed"
    )
    static let tipOpenWallet = NSLocalizedString("Open wallet", comment: "channels tip: open wallet button")
    static let needNodeContact = NSLocalizedString(
        "Pair your Mac Node to send this to the creator.", comment: "channels: no node contact"
    )

    static let computeTitle = NSLocalizedString("Tip with compute, not money", comment: "channels compute tip: title")
    static let computeBody = NSLocalizedString(
        "While this phone is on Wi-Fi and charging, it relays cached encrypted fragments to other subscribers. The creator receives a signed work report and can issue a badge or unlock time.",
        comment: "channels compute tip: body"
    )
    static let computeStart = NSLocalizedString("Start", comment: "channels compute tip: start button")
    static let computeStop = NSLocalizedString("Turn off", comment: "channels compute tip: stop button")
    static let computeRequiresWiFi = NSLocalizedString(
        "Requires Wi-Fi", comment: "channels compute tip: requires wifi"
    )
    static let computeRequiresCharging = NSLocalizedString(
        "Requires charging, or above 50% battery after your confirmation",
        comment: "channels compute tip: requires charging"
    )
    static let computeConfirmBattery = NSLocalizedString(
        "Use battery above 50 percent for a compute tip?", comment: "channels compute tip: battery confirmation"
    )
    static let computeConfirmBody = NSLocalizedString(
        "Battery is above 50 percent and the phone is not charging. Relaying uses battery and network.",
        comment: "channels compute tip: battery confirmation body"
    )
    static let computePending = NSLocalizedString(
        "Compute tipping is on. Only cached encrypted fragments of videos you follow are mirrored; turning off Wi-Fi or power stops it at once.",
        comment: "channels compute tip: enabled state"
    )
    static let computeRecheck = NSLocalizedString("Re-check", comment: "channels compute tip: refresh status")
    static func computeRelayedTotal(_ text: String) -> String {
        String(format: NSLocalizedString("Relayed so far: %@", comment: "channels compute tip: relayed total"), text)
    }
    static let computeStopNote = NSLocalizedString(
        "Relaying stops immediately when Wi-Fi or power is removed.",
        comment: "channels compute tip: stop note"
    )

    static let settingsNodeTitle = NSLocalizedString("Mac Node", comment: "channels settings: node section")
    static let settingsPublicKey = NSLocalizedString("Public key", comment: "channels settings: node public key")
    static let settingsFingerprint = NSLocalizedString(
        "Fingerprint", comment: "channels settings: node key fingerprint"
    )
    static let settingsVideos = NSLocalizedString("Videos", comment: "channels settings: video count")
    static let settingsUpdated = NSLocalizedString("Updated", comment: "channels settings: last update time")
    static let settingsRoutes = NSLocalizedString(
        "Payment details", comment: "channels settings: tips manifest routes"
    )
    static let settingsNoRoutes = NSLocalizedString(
        "No payment details from the creator yet.", comment: "channels settings: no tips manifest"
    )
    static let settingsKeyChanged = NSLocalizedString(
        "The creator's signing key changed since the last verified update. Review the new key before trusting new videos.",
        comment: "channels settings: key rotation warning"
    )
    static let settingsClearCache = NSLocalizedString(
        "Clear cached fragments", comment: "channels settings: clear cache button"
    )
    static let settingsCacheCleared = NSLocalizedString(
        "Cached fragments cleared", comment: "channels settings: cache cleared"
    )
    static let settingsMirrorTitle = NSLocalizedString("Help other fans", comment: "channels settings: mirror title")
    static let settingsMirrorExplainer = NSLocalizedString(
        "While on Wi-Fi and charging (or above 50% battery, after you confirm), this phone can pass cached encrypted fragments to other subscribers. It never serves decrypted content.",
        comment: "channels settings: mirror footnote"
    )
    static let settingsEnableMirror = NSLocalizedString(
        "Serve cached encrypted fragments while charging", comment: "channels settings: mirror toggle"
    )
    static func settingsMirrorStatus(_ fragmentsServed: Int, _ bytesServed: Int64) -> String {
        String(
            format: NSLocalizedString("%lld fragments served · %lld bytes", comment: "channels settings: mirror counters"),
            fragmentsServed, bytesServed
        )
    }
    static let settingsPrivacyTitle = NSLocalizedString(
        "Shard sharing privacy", comment: "channels settings: privacy section"
    )
    static let settingsAllowPublicDirect = NSLocalizedString(
        "Allow public direct acceleration", comment: "channels settings: public direct toggle"
    )
    static let settingsPublicDirectExplainer = NSLocalizedString(
        "Off by default. Shard sharing uses the POPOPX encrypted relay so peers never see your IP. Direct connections are used only on the same local Wi-Fi with a nearby Cabin peer, or when you turn this on.",
        comment: "channels settings: public direct explanation"
    )
    static let settingsMemberScopeNote = NSLocalizedString(
        "Only members who follow this channel can request its encrypted fragments; cross-channel subscription lists are never shared.",
        comment: "channels settings: member scope note"
    )
    static let settingsCachePolicyNote = NSLocalizedString(
        "Cached fragments are ciphertext only and are cleaned up automatically: oldest unused fragments are evicted first, and every fragment expires after 24 hours.",
        comment: "channels settings: cache policy note"
    )

    static let unlockTitle = NSLocalizedString("Unlock this channel", comment: "channels unlock: sheet title")
    static let unlockBody = NSLocalizedString(
        "Choose a plan. The order code goes to the payment bot in your chat, and the signed receipt arrives the same way. This device forwards it to your Mac Node to receive the channel key.",
        comment: "channels unlock: body"
    )
    static let unlockWithBitcoin = NSLocalizedString(
        "Unlock with Bitcoin", comment: "channels unlock: plans section"
    )
    static func unlockPlan(_ price: String, _ days: Int) -> String {
        String(format: NSLocalizedString("%1$@ · %2$lld days", comment: "channels unlock: plan row"), price, days)
    }
    static let unlockOrderCode = NSLocalizedString("Order code", comment: "channels unlock: order token title")
    static let unlockOrderHint = NSLocalizedString(
        "Show this code to the payment bot in your chat. The signed v2 receipt arrives as a message, and this device sends it to your Mac Node.",
        comment: "channels unlock: order instructions"
    )
    static let unlockWaiting = NSLocalizedString(
        "Waiting for the signed receipt…", comment: "channels unlock: waiting for receipt"
    )
    static func unlockActiveUntil(_ date: String) -> String {
        String(
            format: NSLocalizedString(
                "Subscription active until %@", comment: "channels unlock: active membership"
            ),
            date
        )
    }
    static let unlockTipNote = NSLocalizedString(
        "Tips are sent from the Tip sheet with a custom amount.", comment: "channels unlock: tip note"
    )
    static let unlockSubscriptionSettled = NSLocalizedString(
        "Signed receipt received and forwarded to your Mac Node.", comment: "channels unlock: receipt settled"
    )
    static let unlockReceiptInvalid = NSLocalizedString(
        "The receipt signature did not verify.", comment: "channels unlock: invalid receipt"
    )
    static let unlockInvalidChannel = NSLocalizedString(
        "This channel id cannot carry a v2 order.", comment: "channels unlock: invalid target")
}

// MARK: - Channel catalog localization

/// The four Discover channel categories. Labels come from the local dictionary, never from the wire.
enum PopopxChannelCategory: String, CaseIterable, Hashable, Sendable {
    case official
    case privacy
    case mesh
    case creators
}

/// The 21 shipped `.lproj` languages. `resourceTag` is the bundle folder name.
enum PopopxChannelLanguage: String, CaseIterable, Sendable {
    case en
    case ar
    case bg
    case cs
    case de
    case es
    case fi
    case fr
    case hu
    case it
    case ja
    case ko
    case nl
    case pl
    case ptBR = "pt-BR"
    case ru
    case th
    case tr
    case uk
    case zhHans = "zh-Hans"
    case zhHant = "zh-Hant"

    var resourceTag: String { rawValue }
}

struct PopopxLocalizedChannelText: Equatable, Sendable {
    let title: String
    let description: String
}

struct PopopxChannelServerContent: Equatable, Sendable {
    let defaultContent: PopopxLocalizedChannelText?
    let translations: [String: PopopxLocalizedChannelText]

    init(defaultContent: PopopxLocalizedChannelText? = nil,
         translations: [String: PopopxLocalizedChannelText] = [:]) {
        self.defaultContent = defaultContent
        self.translations = translations
    }
}

struct PopopxChannelListing: Equatable, Sendable {
    let id: String
    let category: PopopxChannelCategory
    let serverContent: PopopxChannelServerContent?

    init(id: String, category: PopopxChannelCategory, serverContent: PopopxChannelServerContent? = nil) {
        self.id = id
        self.category = category
        self.serverContent = serverContent
    }

    /// A directory entry carries `id`, `category`, optional default `title`/`description` and
    /// optional locale maps `title_i18n`/`description_i18n`. Strict readers only: a non-string
    /// value in a map is dropped, never coerced.
    static func parse(_ object: [String: Any]) -> PopopxChannelListing? {
        guard let id = PopopxWireJSON.strictText(object, "id"),
              popopxTrimmedNonEmpty(id) != nil,
              let rawCategory = PopopxWireJSON.strictText(object, "category"),
              let category = PopopxChannelCategory(rawValue: rawCategory.trimmingCharacters(in: .whitespacesAndNewlines).lowercased())
        else { return nil }
        let defaultTitle = PopopxWireJSON.strictText(object, "title") ?? ""
        let defaultDescription = PopopxWireJSON.strictText(object, "description") ?? ""
        let titleI18n = PopopxWireJSON.strictTextMap(object, "title_i18n")
        let descriptionI18n = PopopxWireJSON.strictTextMap(object, "description_i18n")
        let defaultContent: PopopxLocalizedChannelText? =
            popopxTrimmedNonEmpty(defaultTitle) == nil && popopxTrimmedNonEmpty(defaultDescription) == nil
            ? nil
            : PopopxLocalizedChannelText(title: defaultTitle, description: defaultDescription)
        var translations: [String: PopopxLocalizedChannelText] = [:]
        for key in Set(titleI18n.keys).union(descriptionI18n.keys) {
            guard let locale = popopxTrimmedNonEmpty(key) else { continue }
            let title = popopxFirstNonBlank(titleI18n[key], defaultTitle) ?? ""
            let description = popopxFirstNonBlank(descriptionI18n[key], defaultDescription) ?? ""
            guard popopxTrimmedNonEmpty(title) != nil || popopxTrimmedNonEmpty(description) != nil else { continue }
            translations[locale] = PopopxLocalizedChannelText(title: title, description: description)
        }
        let serverContent: PopopxChannelServerContent? = defaultContent == nil && translations.isEmpty
            ? nil
            : PopopxChannelServerContent(defaultContent: defaultContent, translations: translations)
        return PopopxChannelListing(id: id, category: category, serverContent: serverContent)
    }

    /// Top-level JSON array, or `{"channels": [...]}`. Invalid entries are skipped.
    static func parseList(_ data: Data) -> [PopopxChannelListing] {
        guard let value = try? JSONSerialization.jsonObject(with: data, options: []) else { return [] }
        let entries: [Any]
        if let array = value as? [Any] {
            entries = array
        } else if let object = value as? [String: Any], let array = object["channels"] as? [Any] {
            entries = array
        } else {
            return []
        }
        return entries.compactMap { entry in
            guard let object = entry as? [String: Any] else { return nil }
            return PopopxChannelListing.parse(object)
        }
    }
}

struct PopopxChannelCardContent: Identifiable, Equatable, Sendable {
    let id: String
    let category: PopopxChannelCategory
    let categoryLabel: String
    let title: String
    let description: String
}

protocol PopopxChannelLocalizationSource {
    func channelText(channelId: String, language: PopopxChannelLanguage) -> PopopxLocalizedChannelText?
    func categoryLabel(category: PopopxChannelCategory, language: PopopxChannelLanguage) -> String
}

/// Reads `Localizable.strings` for one app language through that language's `.lproj` bundle.
enum PopopxChannelStrings {
    static func localized(_ key: String, language: PopopxChannelLanguage, bundle: Bundle = .main) -> String {
        let localBundle: Bundle?
        if let path = bundle.path(forResource: language.resourceTag, ofType: "lproj") {
            localBundle = Bundle(path: path)
        } else {
            localBundle = nil
        }
        let value = localBundle?.localizedString(forKey: key, value: nil, table: nil) ?? key
        return popopxTrimmedNonEmpty(value) == nil ? key : value
    }
}

/// The local dictionary for the five default catalog channels and the four category labels.
/// English source text is the Localizable.strings key, so a missing translation falls back to English.
struct PopopxDefaultChannelsLocalization: PopopxChannelLocalizationSource {
    let bundle: Bundle

    init(bundle: Bundle = .main) {
        self.bundle = bundle
    }

    private static let channelKeys: [String: (title: String, description: String)] = [
        "official_updates": (
            "POPOPX Official Updates",
            "Releases, security advisories, and product updates straight from the team."
        ),
        "security_notes": (
            "Security Notes",
            "Practical habits for safer messaging, from device locks to spotting phishing."
        ),
        "privacy_basics": (
            "Privacy & Encryption Basics",
            "Plain-language guides to end-to-end encryption, identity keys, and local storage."
        ),
        "mesh_handbook": (
            "Offline Mesh Handbook",
            "How Bluetooth relays, offline messaging, and neighbour pairing work in practice."
        ),
        "creator_journal": (
            "Creator Journal",
            "Independent creators share their process, inspiration, and stories behind encrypted video channels."
        ),
    ]

    private static let categoryKeys: [PopopxChannelCategory: String] = [
        .official: "Official",
        .privacy: "Privacy & security",
        .mesh: "Offline mesh",
        .creators: "Creators",
    ]

    func channelText(channelId: String, language: PopopxChannelLanguage) -> PopopxLocalizedChannelText? {
        guard let keys = Self.channelKeys[channelId] else { return nil }
        return PopopxLocalizedChannelText(
            title: PopopxChannelStrings.localized(keys.title, language: language, bundle: bundle),
            description: PopopxChannelStrings.localized(keys.description, language: language, bundle: bundle)
        )
    }

    func categoryLabel(category: PopopxChannelCategory, language: PopopxChannelLanguage) -> String {
        let key = Self.categoryKeys[category] ?? category.rawValue
        return PopopxChannelStrings.localized(key, language: language, bundle: bundle)
    }
}

enum PopopxChannelLocalCatalog {
    static let defaultChannels: [PopopxChannelListing] = [
        PopopxChannelListing(id: "official_updates", category: .official),
        PopopxChannelListing(id: "security_notes", category: .privacy),
        PopopxChannelListing(id: "privacy_basics", category: .privacy),
        PopopxChannelListing(id: "mesh_handbook", category: .mesh),
        PopopxChannelListing(id: "creator_journal", category: .creators),
    ]

    static func localizedCards(
        localeTag: String,
        category: PopopxChannelCategory? = nil,
        channels: [PopopxChannelListing] = defaultChannels,
        local: PopopxChannelLocalizationSource = PopopxDefaultChannelsLocalization()
    ) -> [PopopxChannelCardContent] {
        channels
            .filter { category == nil || $0.category == category }
            .map { popopxResolveChannelCardContent(channel: $0, localeTag: localeTag, local: local) }
    }
}

func popopxChannelLanguageForTag(_ localeTag: String) -> PopopxChannelLanguage {
    let subtags = localeTag
        .trimmingCharacters(in: .whitespacesAndNewlines)
        .replacingOccurrences(of: "_", with: "-")
        .split(separator: "-")
        .map { $0.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() }
        .filter { !$0.isEmpty }
    guard let first = subtags.first else { return .en }
    switch first {
    case "zh":
        let traditional: Set<String> = ["tw", "hk", "mo", "hant"]
        return subtags.dropFirst().contains(where: { traditional.contains($0) }) ? .zhHant : .zhHans
    case "pt": return .ptBR
    case "en": return .en
    case "ar": return .ar
    case "bg": return .bg
    case "cs": return .cs
    case "de": return .de
    case "es": return .es
    case "fi": return .fi
    case "fr": return .fr
    case "hu": return .hu
    case "it": return .it
    case "ja": return .ja
    case "ko": return .ko
    case "nl": return .nl
    case "pl": return .pl
    case "ru": return .ru
    case "th": return .th
    case "tr": return .tr
    case "uk": return .uk
    default: return .en
    }
}

func popopxCurrentChannelLanguage(preferred: [String] = Locale.preferredLanguages) -> PopopxChannelLanguage {
    popopxChannelLanguageForTag(preferred.first ?? "en")
}

func popopxChannelCategoryLabel(
    category: PopopxChannelCategory,
    localeTag: String,
    local: PopopxChannelLocalizationSource = PopopxDefaultChannelsLocalization()
) -> String {
    local.categoryLabel(category: category, language: popopxChannelLanguageForTag(localeTag))
}

func popopxResolveChannelCardContent(
    channel: PopopxChannelListing,
    localeTag: String,
    local: PopopxChannelLocalizationSource = PopopxDefaultChannelsLocalization()
) -> PopopxChannelCardContent {
    let language = popopxChannelLanguageForTag(localeTag)
    let server = channel.serverContent
    let serverLocalized = popopxServerLocalizedForLocale(server, localeTag: localeTag, language: language)
    let localLocalized = local.channelText(channelId: channel.id, language: language)
    let serverDefault = popopxServerDefaultContent(server)
    let localDefault = language == .en ? nil : local.channelText(channelId: channel.id, language: .en)
    let title = popopxFirstNonBlank(
        serverLocalized?.title,
        localLocalized?.title,
        serverDefault?.title,
        localDefault?.title
    ) ?? channel.id
    let description = popopxFirstNonBlank(
        serverLocalized?.description,
        localLocalized?.description,
        serverDefault?.description,
        localDefault?.description
    ) ?? ""
    return PopopxChannelCardContent(
        id: channel.id,
        category: channel.category,
        categoryLabel: local.categoryLabel(category: channel.category, language: language),
        title: title,
        description: description
    )
}

func popopxChannelLocalizedTitle(
    channelId: String,
    fallbackTitle: String,
    localeTag: String,
    local: PopopxChannelLocalizationSource = PopopxDefaultChannelsLocalization()
) -> String {
    guard let listing = PopopxChannelLocalCatalog.defaultChannels.first(where: { $0.id == channelId }) else {
        return fallbackTitle
    }
    let resolved = popopxResolveChannelCardContent(channel: listing, localeTag: localeTag, local: local).title
    return popopxTrimmedNonEmpty(resolved) == nil ? fallbackTitle : resolved
}

private func popopxServerLocalizedForLocale(
    _ server: PopopxChannelServerContent?,
    localeTag: String,
    language: PopopxChannelLanguage
) -> PopopxLocalizedChannelText? {
    guard let entries = server?.translations, !entries.isEmpty else { return nil }
    let canonical = popopxNormalizeServerLocale(language.resourceTag)
    var candidates: [String] = [
        popopxNormalizeServerLocale(localeTag),
        canonical,
        canonical.split(separator: "-").first.map(String.init) ?? canonical,
    ]
    if language == .zhHant {
        candidates += ["zh-hant", "zh-tw"]
    } else if language == .zhHans {
        candidates += ["zh-hans", "zh-cn"]
    }
    var seen = Set<String>()
    for candidate in candidates where !candidate.isEmpty {
        guard seen.insert(candidate).inserted else { continue }
        if let match = entries.first(where: { popopxNormalizeServerLocale($0.key) == candidate })?.value {
            return match
        }
    }
    return nil
}

private func popopxServerDefaultContent(_ server: PopopxChannelServerContent?) -> PopopxLocalizedChannelText? {
    if let def = server?.defaultContent,
       popopxTrimmedNonEmpty(def.title) != nil || popopxTrimmedNonEmpty(def.description) != nil {
        return def
    }
    guard let entries = server?.translations else { return nil }
    for key in ["default", "en"] {
        for (rawKey, value) in entries where rawKey.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() == key {
            if popopxTrimmedNonEmpty(value.title) != nil || popopxTrimmedNonEmpty(value.description) != nil {
                return value
            }
        }
    }
    return nil
}

private func popopxNormalizeServerLocale(_ tag: String) -> String {
    tag.trimmingCharacters(in: .whitespacesAndNewlines)
        .replacingOccurrences(of: "_", with: "-")
        .lowercased()
}

private func popopxTrimmedNonEmpty(_ text: String) -> String? {
    let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
    return trimmed.isEmpty ? nil : trimmed
}

private func popopxFirstNonBlank(_ values: String?...) -> String? {
    values.first { value in
        guard let value else { return false }
        return popopxTrimmedNonEmpty(value) != nil
    } ?? nil
}

