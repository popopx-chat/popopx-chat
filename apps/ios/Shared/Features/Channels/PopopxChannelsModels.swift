//  PopopxChannelsModels.swift
//
//  Wire v1 of the decentralised private video channels (POPOPX Channels): the creator's signed
//  manifest, the per-epoch content-key envelope, the creator's work grant, and the four marker
//  frames that travel over the existing end-to-end encrypted pipe (like / money tip / compute
//  work / unlock request).
//
//  ### Why the manifest is signed before anything else
//  Everything else in this module hangs off `PopopxChannelsManifest.identityKey`: fragment
//  decryption keys are only believed when that key signs them, grants are only believed when
//  that key signs them, and the payment addresses a fan is about to send bitcoin to are only
//  shown when they live inside a manifest whose signature verifies. The signing rules are copied
//  from `PopopxNodeFeedWire` on purpose and not re-invented: canonical bytes are rebuilt from
//  the **decoded** values with `JSONEncoder` (`[.sortedKeys, .withoutEscapingSlashes]`) behind a
//  protocol-name prefix, and the signature covers that reconstruction — never the received
//  bytes, so whitespace or key order cannot make two readers disagree.
//
//  ### What this file deliberately does not do
//  It does not fetch, decrypt or play; those live in `PopopxChannelsCrypto`, `...Fetcher` and
//  `...Store`. It also does not decide whether an address is a *valid* bitcoin address — that is
//  the wallet's job when the fan pastes it. What it does enforce is that the address arrived
//  inside a signed manifest, i.e. it is the creator's own statement and nobody injected theirs.
//
//  ⚠️ Xcode project integration: this file must be dragged into the POPOPX (iOS) target by hand.
//  The red line forbids scripts modifying project.pbxproj.

import CryptoKit
import Foundation

// MARK: - Limits

enum PopopxChannelsLimits {
    static let protocolManifest = "popopx.channels.manifest.v1"
    static let protocolKeyEnvelope = "popopx.channels.key.v1"
    static let protocolGrant = "popopx.channels.grant.v1"
    static let protocolUpdate = "popopx.channels.update.v1"
    static let marker = "::popopx_sys::"

    /// A channel update file carries many manifests; 256 KiB matches the node-feed artifact cap
    /// this one rode in beside.
    static let maximumUpdateBytes = 262_144
    static let maximumManifestsPerUpdate = 64
    static let maximumVideosPerManifest = 200
    static let maximumChannelIdCharacters = 64
    static let maximumVideoIdCharacters = 64
    static let maximumTitleCharacters = 120
    static let maximumCreatorCharacters = 80
    static let maximumAddressCharacters = 200
    static let maximumURLCharacters = 512
    static let maximumMirrors = 8
    static let minimumFragmentBytes = 4 * 1_024
    static let maximumFragmentBytes = 4 * 1_024 * 1_024
    static let maximumFragments = 8_192
    /// 8 GiB of plaintext per video. Past that the creator needs a different transport, not a
    /// client with a bigger counter.
    static let maximumPlainBytes: Int64 = 8 * 1_024 * 1_024 * 1_024
    static let maximumEpoch = 1_000_000
    static let maximumPriceCredits = 100_000
    static let maximumPriceSats = 21_000_000 * 100_000_000
    /// One grant may hand out at most ten years; a channel that promises longer is answered with
    /// a shorter one, not with an error the fan cannot act on.
    static let maximumGrantSeconds = 10 * 365 * 86_400
    static let maximumFrameTokenCharacters = 4_096
    static let maximumTipTxReferenceCharacters = 128
    static let maximumBadgeLabelCharacters = 40
}

// MARK: - Manifest

/// One published video. `fragSha256[index]` is the SHA-256 of the **ciphertext** fragment as the
/// node serves it (the AES-GCM combined form: 12-byte nonce ‖ ciphertext ‖ 16-byte tag), so the
/// bytes are checked before any key touches them.
struct PopopxChannelVideo: Codable, Hashable, Sendable {
    var videoId: String
    var title: String
    var durationMs: Int64
    var fragmentBytes: Int
    var fragmentCount: Int
    var plainBytes: Int64
    var fragSha256: [String]
    /// Unpadded base64url of the 8-byte nonce prefix; fragment `index` uses prefix ‖ u32be(index).
    var noncePrefix: String
    var epoch: Int
    var publishedAtMs: Int64

    /// The plaintext length of one fragment: full chunks everywhere, the remainder on the last.
    func plaintextLength(ofFragment index: Int) -> Int? {
        guard index >= 0, index < fragmentCount else { return nil }
        if index < fragmentCount - 1 { return fragmentBytes }
        return Int(plainBytes - Int64(fragmentCount - 1) * Int64(fragmentBytes))
    }

    /// Ciphertext length as served: plaintext + 12-byte nonce + 16-byte tag.
    func ciphertextLength(ofFragment index: Int) -> Int? {
        plaintextLength(ofFragment: index).map { $0 + 28 }
    }

    var isInternallyConsistent: Bool {
        guard fragmentCount >= 1, fragmentCount <= PopopxChannelsLimits.maximumFragments,
              fragmentBytes >= PopopxChannelsLimits.minimumFragmentBytes,
              fragmentBytes <= PopopxChannelsLimits.maximumFragmentBytes,
              plainBytes > 0, plainBytes <= PopopxChannelsLimits.maximumPlainBytes,
              fragSha256.count == fragmentCount,
              epoch >= 1, epoch <= PopopxChannelsLimits.maximumEpoch,
              let prefix = Data(popopxBase64URL: noncePrefix), prefix.count == 8
        else { return false }
        let minimumPlain = Int64(fragmentCount - 1) * Int64(fragmentBytes) + 1
        guard plainBytes >= minimumPlain,
              plainBytes <= Int64(fragmentCount) * Int64(fragmentBytes) else { return false }
        return fragSha256.allSatisfy { Self.isHexDigest($0) }
    }

    private static func isHexDigest(_ text: String) -> Bool {
        text.count == 64 && text.unicodeScalars.allSatisfy { scalar in
            "0123456789abcdefABCDEF".unicodeScalars.contains(scalar)
        }
    }
}

/// The manifest without its signature — exactly the shape the canonical bytes are computed from.
struct PopopxChannelsManifestBody: Codable, Hashable, Sendable {
    var proto: String
    var channelId: String
    var title: String
    var creatorName: String
    var identityKey: String
    var paid: Bool
    var priceCredits: Int
    var priceSats: Int
    var tipBTC: String
    var tipLightning: String
    var tipBTCPay: String
    var baseURL: String
    var mirrors: [String]
    var epoch: Int
    var generatedAtMs: Int64
    var videos: [PopopxChannelVideo]

    enum CodingKeys: String, CodingKey {
        case proto = "protocol"
        case channelId, title, creatorName, identityKey, paid, priceCredits, priceSats
        case tipBTC, tipLightning, tipBTCPay, baseURL, mirrors, epoch, generatedAtMs, videos
    }
}

/// `popopx.channels.manifest.v1` — one creator, one channel, signed with the creator's Ed25519
/// node identity key (the same key `PopopxNodeFeedWire` pins for the bonded Mac).
struct PopopxChannelsManifest: Codable, Hashable, Sendable {
    var body: PopopxChannelsManifestBody
    var signature: String

    enum CodingKeys: String, CodingKey {
        case proto = "protocol"
        case channelId, title, creatorName, identityKey, paid, priceCredits, priceSats
        case tipBTC, tipLightning, tipBTCPay, baseURL, mirrors, epoch, generatedAtMs, videos, signature
    }

    init(body: PopopxChannelsManifestBody, signature: String) {
        self.body = body
        self.signature = signature
    }

    init(from decoder: any Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        body = PopopxChannelsManifestBody(
            proto: try container.decode(String.self, forKey: .proto),
            channelId: try container.decode(String.self, forKey: .channelId),
            title: try container.decode(String.self, forKey: .title),
            creatorName: try container.decode(String.self, forKey: .creatorName),
            identityKey: try container.decode(String.self, forKey: .identityKey),
            paid: try container.decode(Bool.self, forKey: .paid),
            priceCredits: try container.decode(Int.self, forKey: .priceCredits),
            priceSats: try container.decode(Int.self, forKey: .priceSats),
            tipBTC: try container.decode(String.self, forKey: .tipBTC),
            tipLightning: try container.decode(String.self, forKey: .tipLightning),
            tipBTCPay: try container.decode(String.self, forKey: .tipBTCPay),
            baseURL: try container.decode(String.self, forKey: .baseURL),
            mirrors: try container.decode([String].self, forKey: .mirrors),
            epoch: try container.decode(Int.self, forKey: .epoch),
            generatedAtMs: try container.decode(Int64.self, forKey: .generatedAtMs),
            videos: try container.decode([PopopxChannelVideo].self, forKey: .videos)
        )
        signature = try container.decode(String.self, forKey: .signature)
    }

    func encode(to encoder: any Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(body.proto, forKey: .proto)
        try container.encode(body.channelId, forKey: .channelId)
        try container.encode(body.title, forKey: .title)
        try container.encode(body.creatorName, forKey: .creatorName)
        try container.encode(body.identityKey, forKey: .identityKey)
        try container.encode(body.paid, forKey: .paid)
        try container.encode(body.priceCredits, forKey: .priceCredits)
        try container.encode(body.priceSats, forKey: .priceSats)
        try container.encode(body.tipBTC, forKey: .tipBTC)
        try container.encode(body.tipLightning, forKey: .tipLightning)
        try container.encode(body.tipBTCPay, forKey: .tipBTCPay)
        try container.encode(body.baseURL, forKey: .baseURL)
        try container.encode(body.mirrors, forKey: .mirrors)
        try container.encode(body.epoch, forKey: .epoch)
        try container.encode(body.generatedAtMs, forKey: .generatedAtMs)
        try container.encode(body.videos, forKey: .videos)
        try container.encode(signature, forKey: .signature)
    }

    // MARK: Canonical bytes

    static let canonicalEncoder: JSONEncoder = {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        return encoder
    }()

    static func canonicalBytes(of body: PopopxChannelsManifestBody) throws -> Data {
        var bytes = Data((PopopxChannelsLimits.protocolManifest + "\n").utf8)
        bytes.append(try canonicalEncoder.encode(body))
        return bytes
    }

    var canonicalBytesForSignature: Data? {
        try? Self.canonicalBytes(of: body)
    }

    // MARK: Verification

    enum Outcome: Equatable, Sendable {
        case accepted(PopopxChannelsManifest)
        case refused(Refusal)
    }

    enum Refusal: String, Equatable, Sendable {
        case protocolMismatch
        case fieldOutOfRange
        case inconsistentVideo
        case emptyKey
        case emptySignature
        case signature
        case keyMismatch
        case stale
        case tooManyVideos
    }

    /// Structural and cryptographic checks, least expensive first. `trustedPublicKey` is the key
    /// pinned for this `channelId` from an earlier accepted manifest, nil when nothing is pinned.
    static func verify(
        _ manifest: PopopxChannelsManifest, trustedPublicKey: String?, newerThan: Int64?
    ) -> Outcome {
        guard manifest.body.proto == PopopxChannelsLimits.protocolManifest else {
            return .refused(.protocolMismatch)
        }
        guard isValidIdentifier(manifest.body.channelId, maximum: PopopxChannelsLimits.maximumChannelIdCharacters),
              manifest.body.title.count <= PopopxChannelsLimits.maximumTitleCharacters,
              manifest.body.creatorName.count <= PopopxChannelsLimits.maximumCreatorCharacters,
              manifest.body.epoch >= 1, manifest.body.epoch <= PopopxChannelsLimits.maximumEpoch,
              manifest.body.priceCredits >= 0,
              manifest.body.priceCredits <= PopopxChannelsLimits.maximumPriceCredits,
              manifest.body.priceSats >= 0,
              manifest.body.priceSats <= PopopxChannelsLimits.maximumPriceSats,
              manifest.body.tipBTC.count <= PopopxChannelsLimits.maximumAddressCharacters,
              manifest.body.tipLightning.count <= PopopxChannelsLimits.maximumAddressCharacters,
              manifest.body.tipBTCPay.count <= PopopxChannelsLimits.maximumURLCharacters,
              manifest.body.baseURL.count <= PopopxChannelsLimits.maximumURLCharacters,
              manifest.body.mirrors.count <= PopopxChannelsLimits.maximumMirrors,
              manifest.body.mirrors.allSatisfy({ $0.count <= PopopxChannelsLimits.maximumURLCharacters })
        else { return .refused(.fieldOutOfRange) }
        guard manifest.body.videos.count <= PopopxChannelsLimits.maximumVideosPerManifest else {
            return .refused(.tooManyVideos)
        }
        let videoIds = Set(manifest.body.videos.map(\.videoId))
        guard videoIds.count == manifest.body.videos.count,
              manifest.body.videos.allSatisfy({
                  isValidIdentifier($0.videoId, maximum: PopopxChannelsLimits.maximumVideoIdCharacters)
                      && $0.title.count <= PopopxChannelsLimits.maximumTitleCharacters
                      && $0.isInternallyConsistent
              })
        else { return .refused(.inconsistentVideo) }
        guard trustedPublicKey == nil || trustedPublicKey == manifest.body.identityKey else {
            return .refused(.keyMismatch)
        }
        guard let key = identityBytes(manifest.body.identityKey) else { return .refused(.emptyKey) }
        guard !manifest.signature.isEmpty else { return .refused(.emptySignature) }
        guard let body = manifest.canonicalBytesForSignature,
              verifyIdentitySignature(manifest.signature, body: body, key: key)
        else { return .refused(.signature) }
        if let newerThan, manifest.body.generatedAtMs <= newerThan { return .refused(.stale) }
        return .accepted(manifest)
    }

    /// Channel and video ids become URL path segments and disk directory names; both ends of
    /// this module rely on the same restricted alphabet, so a manifest carrying anything else is
    /// refused at verification time rather than sanitised somewhere downstream.
    static func isValidIdentifier(_ text: String, maximum: Int) -> Bool {
        guard !text.isEmpty, text.count <= maximum else { return false }
        let allowed = CharacterSet(charactersIn:
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._")
        return text.unicodeScalars.allSatisfy { allowed.contains($0) }
    }

    static func identityBytes(_ text: String) -> Data? {
        guard let raw = Data(popopxBase64URL: text), raw.count == 32 else { return nil }
        // A padded key is read (the shared decoder accepts padding) but never written back:
        // pinning compares the exact string from the accepted manifest.
        return raw
    }

    static func verifyIdentitySignature(_ signature: String, body: Data, key: Data) -> Bool {
        guard let raw = Data(popopxBase64URL: signature), raw.count == 64,
              let publicKey = try? Curve25519.Signing.PublicKey(rawRepresentation: key)
        else { return false }
        return publicKey.isValidSignature(raw, for: body)
    }
}

// MARK: - Update file (`channels.json`)

/// The artifact the bonded Mac pushes beside its discover feed. The wrapper carries no signature
/// of its own; each manifest verifies on its own terms and the wrapper is only a list.
struct PopopxChannelsUpdate: Codable, Hashable, Sendable {
    var proto: String
    var generatedAtMs: Int64
    var manifests: [PopopxChannelsManifest]

    enum CodingKeys: String, CodingKey {
        case proto = "protocol"
        case generatedAtMs, manifests
    }

    static func parse(_ data: Data) -> PopopxChannelsUpdate? {
        guard data.count <= PopopxChannelsLimits.maximumUpdateBytes,
              let update = try? JSONDecoder().decode(PopopxChannelsUpdate.self, from: data),
              update.proto == PopopxChannelsLimits.protocolUpdate,
              update.manifests.count <= PopopxChannelsLimits.maximumManifestsPerUpdate
        else { return nil }
        return update
    }

    static func isArtifact(fileName: String, byteCount: Int64) -> Bool {
        fileName == "channels.json"
            && byteCount > 0
            && byteCount <= Int64(PopopxChannelsLimits.maximumUpdateBytes)
    }
}

// MARK: - Key envelope

/// `popopx.channels.key.v1` — the creator's answer to one unlock request: the content key of one
/// epoch, signed by the channel identity key. The fan stores it only after that signature checks
/// out against the manifest's pinned identity.
struct PopopxChannelsKeyEnvelope: Codable, Hashable, Sendable {
    var proto: String
    var channelId: String
    var epoch: Int
    /// Unpadded base64url of the raw 32-byte AES-GCM key.
    var key: String
    var generatedAtMs: Int64
    var signature: String

    enum CodingKeys: String, CodingKey {
        case proto = "protocol"
        case channelId, epoch, key, generatedAtMs, signature
    }

    struct Body: Codable, Hashable, Sendable {
        var proto: String
        var channelId: String
        var epoch: Int
        var key: String
        var generatedAtMs: Int64

        enum CodingKeys: String, CodingKey {
            case proto = "protocol"
            case channelId, epoch, key, generatedAtMs
        }
    }

    var body: Body {
        Body(proto: proto, channelId: channelId, epoch: epoch, key: key, generatedAtMs: generatedAtMs)
    }

    var keyBytes: Data? {
        guard let raw = Data(popopxBase64URL: key), raw.count == 32 else { return nil }
        return raw
    }

    /// Checks structure and the creator signature. Returns the raw key on success.
    func verifiedKey(manifest: PopopxChannelsManifest) -> Data? {
        guard proto == PopopxChannelsLimits.protocolKeyEnvelope,
              channelId == manifest.body.channelId,
              epoch >= 1, epoch <= PopopxChannelsLimits.maximumEpoch,
              let identity = PopopxChannelsManifest.identityBytes(manifest.body.identityKey),
              let keyBytes,
              let bodyBytes = try? PopopxChannelsManifest.canonicalEncoder.encode(body)
        else { return nil }
        var signed = Data((PopopxChannelsLimits.protocolKeyEnvelope + "\n").utf8)
        signed.append(bodyBytes)
        guard PopopxChannelsManifest.verifyIdentitySignature(signature, body: signed, key: identity) else {
            return nil
        }
        return keyBytes
    }

    static func make(manifest: PopopxChannelsManifest, epoch: Int, key: Data,
                     signingKey: Curve25519.Signing.PrivateKey) -> PopopxChannelsKeyEnvelope? {
        guard key.count == 32 else { return nil }
        var envelope = PopopxChannelsKeyEnvelope(
            proto: PopopxChannelsLimits.protocolKeyEnvelope,
            channelId: manifest.body.channelId,
            epoch: epoch,
            key: key.popopxBase64URL,
            generatedAtMs: Int64(Date().timeIntervalSince1970 * 1_000),
            signature: ""
        )
        guard let bodyBytes = try? PopopxChannelsManifest.canonicalEncoder.encode(envelope.body) else { return nil }
        var signed = Data((PopopxChannelsLimits.protocolKeyEnvelope + "\n").utf8)
        signed.append(bodyBytes)
        guard let signature = try? signingKey.signature(for: signed) else { return nil }
        envelope.signature = Data(signature).popopxBase64URL
        return envelope
    }
}

// MARK: - Grant

/// `popopx.channels.grant.v1` — what a creator hands back after accepting compute work: a badge
/// label and/or an unlock window. Signed by the channel identity key, so a fan can tell a real
/// grant from a stranger's message without asking any server.
struct PopopxChannelsGrant: Codable, Hashable, Sendable {
    var proto: String
    var channelId: String
    /// "badge" or "unlock".
    var grantKind: String
    var badgeLabel: String
    var unlockSeconds: Int
    var workMs: Int64
    var issuedAtMs: Int64
    var expiresAtMs: Int64
    var signature: String

    enum CodingKeys: String, CodingKey {
        case proto = "protocol"
        case channelId, grantKind, badgeLabel, unlockSeconds, workMs, issuedAtMs, expiresAtMs, signature
    }

    struct Body: Codable, Hashable, Sendable {
        var proto: String
        var channelId: String
        var grantKind: String
        var badgeLabel: String
        var unlockSeconds: Int
        var workMs: Int64
        var issuedAtMs: Int64
        var expiresAtMs: Int64

        enum CodingKeys: String, CodingKey {
            case proto = "protocol"
            case channelId, grantKind, badgeLabel, unlockSeconds, workMs, issuedAtMs, expiresAtMs
        }
    }

    var body: Body {
        Body(proto: proto, channelId: channelId, grantKind: grantKind, badgeLabel: badgeLabel,
             unlockSeconds: unlockSeconds, workMs: workMs, issuedAtMs: issuedAtMs, expiresAtMs: expiresAtMs)
    }

    func isSignatureValid(manifest: PopopxChannelsManifest) -> Bool {
        guard proto == PopopxChannelsLimits.protocolGrant,
              channelId == manifest.body.channelId,
              grantKind == "badge" || grantKind == "unlock",
              badgeLabel.count <= PopopxChannelsLimits.maximumBadgeLabelCharacters,
              unlockSeconds >= 0, unlockSeconds <= PopopxChannelsLimits.maximumGrantSeconds,
              let identity = PopopxChannelsManifest.identityBytes(manifest.body.identityKey),
              let bodyBytes = try? PopopxChannelsManifest.canonicalEncoder.encode(body)
        else { return false }
        var signed = Data((PopopxChannelsLimits.protocolGrant + "\n").utf8)
        signed.append(bodyBytes)
        return PopopxChannelsManifest.verifyIdentitySignature(signature, body: signed, key: identity)
    }

    func unlocksChannel(at nowMs: Int64) -> Bool {
        grantKind == "unlock" && unlockSeconds > 0 && nowMs < expiresAtMs
    }
}

// MARK: - Marker frames over the encrypted pipe

/// The four frames this module sends as `::popopx_sys::<KING>::<token>` text messages. The token
/// is the JSON of the frame (unpadded base64url); the signature covers a canonical `|`-joined
/// reconstruction with fixed field order, and always binds the sender's own public key.
///
/// None of these is a `PopopxCommerceSignalKind`: that parser caps payloads at 1 024 characters
/// and answers a fixed kind table, while the render suppression only needs the `::popopx_sys::`
/// prefix — which `PopopxSysMarker.isSignalText` already covers for any kind (its seventh term).
enum PopopxChannelsFrameKind: String, CaseIterable, Sendable {
    case like = "CHAN_LIKE_V1"
    case tip = "CHAN_TIP_V1"
    case work = "CHAN_WORK_V1"
    case unlockRequest = "CHAN_UNLOCK_REQ_V1"
    /// Creator → fan. Carries the grant JSON itself, which is already Ed25519-signed by the
    /// channel identity, so this frame adds only the transport.
    case grant = "CHAN_GRANT_V1"
}

struct PopopxChannelLikeFrame: Codable, Hashable, Sendable {
    static let kind = PopopxChannelsFrameKind.like
    var channelId: String
    var videoId: String
    var liked: Bool
    var atMs: Int64
    var signer: String
    var signature: String

    var canonicalBytes: Data {
        PopopxCommerceSignature.canonical(
            kind: "chan_like",
            parts: [channelId, videoId, liked ? "1" : "0", String(atMs), signer]
        )
    }

    func isSignatureValid() -> Bool {
        PopopxCommerceSignature.verify(
            signatureBase64URL: signature, for: canonicalBytes, publicKeyBase64URL: signer
        )
    }

    static func make(channelId: String, videoId: String, liked: Bool) -> PopopxChannelLikeFrame? {
        let signer = PopopxCommerceSignature.localPublicKeyBase64URL()
        guard !signer.isEmpty else { return nil }
        let atMs = Int64(Date().timeIntervalSince1970 * 1_000)
        let canonical = PopopxCommerceSignature.canonical(
            kind: "chan_like", parts: [channelId, videoId, liked ? "1" : "0", String(atMs), signer]
        )
        guard let signature = PopopxCommerceSignature.signatureBase64URL(for: canonical) else { return nil }
        return PopopxChannelLikeFrame(
            channelId: channelId, videoId: videoId, liked: liked, atMs: atMs,
            signer: signer, signature: signature
        )
    }
}

struct PopopxChannelTipFrame: Codable, Hashable, Sendable {
    static let kind = PopopxChannelsFrameKind.tip
    var channelId: String
    /// Empty for a channel-level tip.
    var videoId: String
    var amountSats: Int64
    /// "btc", "lightning" or "btcpay".
    var method: String
    var txReference: String
    var atMs: Int64
    var signer: String
    var signature: String

    var canonicalBytes: Data {
        PopopxCommerceSignature.canonical(
            kind: "chan_tip",
            parts: [channelId, videoId, String(amountSats), method, txReference, String(atMs), signer]
        )
    }

    func isSignatureValid() -> Bool {
        PopopxCommerceSignature.verify(
            signatureBase64URL: signature, for: canonicalBytes, publicKeyBase64URL: signer
        )
    }

    var isMethodKnown: Bool { ["btc", "lightning", "btcpay"].contains(method) }

    static func make(channelId: String, videoId: String, amountSats: Int64, method: String,
                     txReference: String) -> PopopxChannelTipFrame? {
        guard amountSats > 0, amountSats <= Int64(PopopxChannelsLimits.maximumPriceSats),
              ["btc", "lightning", "btcpay"].contains(method),
              txReference.count <= PopopxChannelsLimits.maximumTipTxReferenceCharacters
        else { return nil }
        let signer = PopopxCommerceSignature.localPublicKeyBase64URL()
        guard !signer.isEmpty else { return nil }
        let atMs = Int64(Date().timeIntervalSince1970 * 1_000)
        let canonical = PopopxCommerceSignature.canonical(
            kind: "chan_tip",
            parts: [channelId, videoId, String(amountSats), method, txReference, String(atMs), signer]
        )
        guard let signature = PopopxCommerceSignature.signatureBase64URL(for: canonical) else { return nil }
        return PopopxChannelTipFrame(
            channelId: channelId, videoId: videoId, amountSats: amountSats, method: method,
            txReference: txReference, atMs: atMs, signer: signer, signature: signature
        )
    }
}

struct PopopxChannelWorkFrame: Codable, Hashable, Sendable {
    static let kind = PopopxChannelsFrameKind.work
    var channelId: String
    var workMs: Int64
    var fragmentsSwept: Int
    var bytesRelayed: Int64
    var fromMs: Int64
    var toMs: Int64
    var signer: String
    var signature: String

    var canonicalBytes: Data {
        PopopxCommerceSignature.canonical(
            kind: "chan_work",
            parts: [channelId, String(workMs), String(fragmentsSwept), String(bytesRelayed),
                    String(fromMs), String(toMs), signer]
        )
    }

    func isSignatureValid() -> Bool {
        PopopxCommerceSignature.verify(
            signatureBase64URL: signature, for: canonicalBytes, publicKeyBase64URL: signer
        )
    }

    static func make(channelId: String, report: PopopxChannelsWorkReport) -> PopopxChannelWorkFrame? {
        let signer = PopopxCommerceSignature.localPublicKeyBase64URL()
        guard !signer.isEmpty else { return nil }
        let canonical = PopopxCommerceSignature.canonical(
            kind: "chan_work",
            parts: [channelId, String(report.workMs), String(report.fragmentsSwept),
                    String(report.bytesRelayed), String(report.fromMs), String(report.toMs), signer]
        )
        guard let signature = PopopxCommerceSignature.signatureBase64URL(for: canonical) else { return nil }
        return PopopxChannelWorkFrame(
            channelId: channelId, workMs: report.workMs, fragmentsSwept: report.fragmentsSwept,
            bytesRelayed: report.bytesRelayed, fromMs: report.fromMs, toMs: report.toMs,
            signer: signer, signature: signature
        )
    }
}

struct PopopxChannelUnlockRequestFrame: Codable, Hashable, Sendable {
    static let kind = PopopxChannelsFrameKind.unlockRequest
    var channelId: String
    var epoch: Int
    var buyer: String
    /// "credits" or "btcpay".
    var method: String
    /// The redemption proof this side holds: a compute-credits ticket transaction id, or a
    /// BTCPay receipt token. Empty when the channel is free.
    var proof: String
    var atMs: Int64
    var signer: String
    var signature: String

    var canonicalBytes: Data {
        PopopxCommerceSignature.canonical(
            kind: "chan_unlock_req",
            parts: [channelId, String(epoch), buyer, method, proof, String(atMs), signer]
        )
    }

    func isSignatureValid() -> Bool {
        PopopxCommerceSignature.verify(
            signatureBase64URL: signature, for: canonicalBytes, publicKeyBase64URL: signer
        )
    }

    static func make(channelId: String, epoch: Int, method: String, proof: String) -> PopopxChannelUnlockRequestFrame? {
        let signer = PopopxCommerceSignature.localPublicKeyBase64URL()
        guard !signer.isEmpty else { return nil }
        let atMs = Int64(Date().timeIntervalSince1970 * 1_000)
        let canonical = PopopxCommerceSignature.canonical(
            kind: "chan_unlock_req",
            parts: [channelId, String(epoch), signer, method, proof, String(atMs), signer]
        )
        guard let signature = PopopxCommerceSignature.signatureBase64URL(for: canonical) else { return nil }
        return PopopxChannelUnlockRequestFrame(
            channelId: channelId, epoch: epoch, buyer: signer, method: method, proof: proof,
            atMs: atMs, signer: signer, signature: signature
        )
    }
}

/// Decoding half of the marker frames. Accepts only a whole-string `::popopx_sys::` frame whose
/// kind is one of ours; an ordinary sentence never reaches a decoder.
enum PopopxChannelsFrameCodec {
    struct Parsed {
        var kind: PopopxChannelsFrameKind
        var token: String
    }

    static func parse(wholeText text: String) -> Parsed? {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix(PopopxChannelsLimits.marker) else { return nil }
        let rest = trimmed.dropFirst(PopopxChannelsLimits.marker.count)
        guard let separator = rest.range(of: "::") else { return nil }
        guard let kind = PopopxChannelsFrameKind(rawValue: String(rest[..<separator.lowerBound])) else {
            return nil
        }
        let token = String(rest[separator.upperBound...])
        guard !token.isEmpty, token.count <= PopopxChannelsLimits.maximumFrameTokenCharacters else {
            return nil
        }
        return Parsed(kind: kind, token: token)
    }

    static func wire<T: Encodable>(kind: PopopxChannelsFrameKind, frame: T) -> String? {
        guard let data = try? PopopxChannelsManifest.canonicalEncoder.encode(frame) else { return nil }
        let token = data.popopxBase64URL
        guard token.count <= PopopxChannelsLimits.maximumFrameTokenCharacters else { return nil }
        return "\(PopopxChannelsLimits.marker)\(kind.rawValue)::\(token)"
    }

    static func decode<T: Decodable>(_ type: T.Type, token: String) -> T? {
        guard let data = Data(popopxBase64URL: token) else { return nil }
        return try? JSONDecoder().decode(T.self, from: data)
    }
}

// MARK: - Compute work

/// One completed stretch of on-device work for a creator: an integrity sweep over the ciphertext
/// fragments this phone already cached (re-hashing them against the manifest) plus whatever this
/// phone relayed to other fans through the mirror server. Both are real work this build performs;
/// transcoding and subtitle jobs are reserved wire values a later build can add.
struct PopopxChannelsWorkReport: Codable, Hashable, Sendable {
    var channelId: String
    var workMs: Int64
    var fragmentsSwept: Int
    var bytesRelayed: Int64
    var fromMs: Int64
    var toMs: Int64
}

/// The eligibility rule, pure so it is testable without a radio or a battery: compute tips only
/// run on Wi-Fi, and either while charging or — with an explicit user confirmation — above 50%.
struct PopopxChannelsWorkPolicy {
    enum Verdict: Equatable, Sendable {
        case allowed(VerdictReason)
        case refused(VerdictReason)
    }

    enum VerdictReason: Equatable, Sendable {
        case chargingOnWiFi
        case batteryOnWiFi
        case notOnWiFi
        case batteryTooLow
    }

    static let lowBatteryConfirmationFloor: Float = 0.5

    static func evaluate(isWiFi: Bool, isCharging: Bool, batteryLevel: Float,
                         lowBatteryConfirmed: Bool) -> Verdict {
        guard isWiFi else { return .refused(.notOnWiFi) }
        if isCharging { return .allowed(.chargingOnWiFi) }
        // A negative level is UIDevice's "unknown"; unknown is not a licence to spend battery.
        guard batteryLevel > lowBatteryConfirmationFloor, lowBatteryConfirmed else {
            return .refused(.batteryTooLow)
        }
        return .allowed(.batteryOnWiFi)
    }
}

// MARK: - Errors

enum PopopxChannelsError: Error, LocalizedError, Hashable {
    case manifestRefused(PopopxChannelsManifest.Refusal)
    case keyUnavailable
    case keySignature
    case fragmentHash(index: Int)
    case fragmentLength(index: Int)
    case fragmentDecrypt(index: Int)
    case sourcesExhausted
    case creditsConflict
    case creditsUnavailable
    case notUnlocked
    case orderGatewayUnavailable
    case orderRejected
    case orderNotPaid
    case receiptRefused
    case downloadAborted

    var errorDescription: String? {
        switch self {
        case let .manifestRefused(reason): return "channel manifest refused: \(reason.rawValue)"
        case .keyUnavailable: return "the channel key has not arrived yet"
        case .keySignature: return "the channel key signature does not verify"
        case let .fragmentHash(index): return "fragment \(index) failed its SHA-256 check"
        case let .fragmentLength(index): return "fragment \(index) has the wrong length"
        case let .fragmentDecrypt(index): return "fragment \(index) did not decrypt"
        case .sourcesExhausted: return "no source served every fragment"
        case .creditsConflict: return "this channel was paid for under a different identity key"
        case .creditsUnavailable: return "not enough compute credits"
        case .notUnlocked: return "the channel is locked"
        case .orderGatewayUnavailable: return "no payment gateway is configured"
        case .orderRejected: return "the payment gateway rejected the order"
        case .orderNotPaid: return "the order is not paid yet"
        case .receiptRefused: return "the payment receipt did not verify"
        case .downloadAborted: return "the download was aborted"
        }
    }
}

// MARK: - Copy

/// Every phrase this module draws. English source text is the catalogue key, one spelling each.
enum ChannelsCopy {
    static let entryTitle = NSLocalizedString("Channels", comment: "discover entry: video channels")
    static let entrySubtitle = NSLocalizedString(
        "Private video channels from creators you follow, decrypted on this device",
        comment: "discover entry subtitle"
    )
    static let entryFooter = NSLocalizedString(
        "Updates arrive from your bonded Mac as signed frames. Videos are fetched as encrypted fragments and decrypted here.",
        comment: "discover entry footer"
    )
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
    static let settingsGatewayTitle = NSLocalizedString(
        "Payment gateway", comment: "channels settings: gateway section title"
    )
    static let settingsGatewayPlaceholder = NSLocalizedString(
        "https://gateway.example.com", comment: "channels settings: gateway URL field"
    )
    static let settingsGatewayExplainer = NSLocalizedString(
        "Off by default. When you configure your own BTCPay-compatible gateway and turn this on, paid channels offer a bitcoin option beside compute credits.",
        comment: "channels settings: gateway footnote"
    )
    static let settingsEnableGateway = NSLocalizedString(
        "Offer bitcoin payments through this gateway", comment: "channels settings: gateway toggle"
    )
    static let settingsMirrorTitle = NSLocalizedString("Help other fans", comment: "channels settings: mirror title")
    static let settingsMirrorExplainer = NSLocalizedString(
        "While on Wi-Fi and charging (or above 50% battery, after you confirm), this phone can pass cached encrypted fragments to other subscribers of the same channel. It never serves fragments of a channel you have not unlocked, and it never serves decrypted content.",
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
    static let unlockTitle = NSLocalizedString("Unlock this channel", comment: "channels unlock: sheet title")
    static func unlockBody(_ title: String, _ credits: Int) -> String {
        String(
            format: NSLocalizedString(
                "Unlock %1$@ with %2$lld Compute Credits. The key is issued by the creator and checked against their channel signature on this device.",
                comment: "channels unlock: body with credits price"
            ),
            title, credits
        )
    }
    static func unlockCreditsAction(_ credits: Int) -> String {
        String(format: NSLocalizedString("Unlock for %lld Compute Credits", comment: "channels unlock: credits button"), credits)
    }
    static let unlockBitcoinAction = NSLocalizedString(
        "Pay with Bitcoin (BTCPay)", comment: "channels unlock: bitcoin button"
    )
    static let unlockKeyFetching = NSLocalizedString("Requesting the channel key…", comment: "channels unlock: progress")
    static let unlockKeyFailed = NSLocalizedString(
        "The creator has not issued the key yet. Try again in a moment.", comment: "channels unlock: key failed"
    )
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
    static let commentTitle = NSLocalizedString("Send a comment", comment: "channels comment: sheet title")
    static let commentPlaceholder = NSLocalizedString(
        "This goes to the creator over the encrypted chat, not as a public comment.",
        comment: "channels comment: field placeholder"
    )
    static let commentSend = NSLocalizedString("Send", comment: "channels comment: send button")
    static let commentSent = NSLocalizedString("Comment sent", comment: "channels comment: sent confirmation")
    static let tipTitle = NSLocalizedString("Support this creator", comment: "channels tip: sheet title")
    static let tipMoney = NSLocalizedString("Send bitcoin", comment: "channels tip: money tab")
    static let tipCompute = NSLocalizedString("Use compute", comment: "channels tip: compute tab")
    static let tipAmount = NSLocalizedString("Amount", comment: "channels tip: amount label")
    static let tipSats = NSLocalizedString("sats", comment: "channels tip: satoshi unit")
    static let tipAddressBTC = NSLocalizedString("Bitcoin address", comment: "channels tip: on-chain address label")
    static let tipAddressLightning = NSLocalizedString("Lightning address", comment: "channels tip: lightning label")
    static let tipNoAddress = NSLocalizedString(
        "The creator has not published a payment address for this channel.", comment: "channels tip: no address"
    )
    static let tipPaidAction = NSLocalizedString(
        "I have paid — send the receipt", comment: "channels tip: confirm payment button"
    )
    static let tipReceiptSent = NSLocalizedString(
        "Receipt sent to the creator over the encrypted chat.", comment: "channels tip: receipt confirmation"
    )
    static let tipBTCPayAction = NSLocalizedString("Open a BTCPay invoice", comment: "channels tip: btcpay button")
    static let tipOpenInvoice = NSLocalizedString("Open invoice", comment: "channels tip: open invoice link")
    static let tipInvoiceWaiting = NSLocalizedString(
        "Waiting for the gateway to confirm payment…", comment: "channels tip: invoice status"
    )
    static let computeTitle = NSLocalizedString(
        "Tip with compute, not money", comment: "channels compute tip: title"
    )
    static let computeBody = NSLocalizedString(
        "While this phone is on Wi-Fi and charging, it re-verifies cached encrypted fragments and relays them to other subscribers. The creator receives a signed work report and can issue a badge or unlock time.",
        comment: "channels compute tip: body"
    )
    static let computeStart = NSLocalizedString("Start helping", comment: "channels compute tip: start button")
    static let computeStop = NSLocalizedString("Stop and send report", comment: "channels compute tip: stop button")
    static func computeProgress(_ fragmentsVerified: Int, _ megabytesRelayed: Int64) -> String {
        String(
            format: NSLocalizedString("%lld fragments verified · %lld MB relayed", comment: "channels compute tip: progress line"),
            fragmentsVerified, megabytesRelayed
        )
    }
    static let computeRefusedNoWiFi = NSLocalizedString(
        "Connect to Wi-Fi first — compute tips never run on cellular.", comment: "channels compute tip: refused wifi"
    )
    static let computeRefusedBattery = NSLocalizedString(
        "Plug in, or confirm this is fine above 50% battery.", comment: "channels compute tip: refused battery"
    )
    static let computeConfirmBattery = NSLocalizedString(
        "Use battery above 50% for a compute tip?", comment: "channels compute tip: battery confirmation"
    )
    static let computeGrantBadge = NSLocalizedString("Compute supporter", comment: "channels compute: badge fallback")
    static func computeGrantUnlock(_ hours: Int) -> String {
        String(format: NSLocalizedString("Unlocked for %lld hours", comment: "channels compute: grant line"), hours)
    }
    static let tipsHistoryTitle = NSLocalizedString("Recent support", comment: "channels tip: history title")
    static let followCreator = NSLocalizedString("Follow", comment: "channels feed: follow hint button")
}
