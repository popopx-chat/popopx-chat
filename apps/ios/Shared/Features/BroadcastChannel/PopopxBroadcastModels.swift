//
//  PopopxBroadcastModels.swift
//  POPOPX (iOS)
//
//  Stage 2 broadcast channels: the values, the sealed envelope and the wire marker.
//
//  A channel is an ordinary group chat that already exists on the relay, plus a local
//  `PopopxBroadcastChannel` record created by the admin on this phone. Everything that
//  matters — trust root, epoch key, feed — lives on the device; the relay and every
//  other member of the group only ever carry one line of ciphertext per post.
//
//  ### The envelope
//
//      PPXBC1|<kind>|<base64url of the ChaChaPoly combined box>
//
//  The box seals the JSON `{"env": "<inner>", "sig": "<b64url>"}`, where `<inner>` is the
//  JSON of the envelope's own fields and `<sig>` is the sender's detached Ed25519
//  signature over the UTF-8 of `<inner>` exactly as it appears in the outer document.
//  Signing the received string rather than a re-serialised copy is what makes the check
//  byte-for-byte: the verifier never has to guess an encoder's key order.
//
//  ### One deviation from the brief, and why
//
//  The brief asks the AAD to bind "protocol + channelId + epoch + sender fingerprint".
//  The sender's key (`ik`) travels *inside* the box, so a receiver cannot rebuild an AAD
//  containing it without first decrypting — and decrypting needs the AAD. The AAD
//  therefore binds `popopx.broadcast.enc.v1|ch|e`, which is enough to make a box copied
//  between channels or epochs fail its authentication tag. The sender stays bound to the
//  content by the signature inside the box, and the admin stays bound to the channel by
//  the pinned public key that display and signature checks compare against.
//
//  ### Rich text, image and file (v1)
//
//  The sealed text is the source of truth. Rich text is multi-line text preserved as-is
//  (no HTML, no markup). An image or file post is a caption post whose text starts with
//  `[image] ` or `[file: <name>] `; the medium itself is sent by the admin through the
//  group chat's ordinary attachment pipeline, never inside the envelope. A binary
//  attachment pump inside the envelope is deliberately out of scope for v1.
//

import CryptoKit
import Foundation

// MARK: - Limits

enum PopopxBroadcastLimits {
    static let protocolVersion = 1
    /// A post's sealed text, in characters. Also the compose limit the UI enforces.
    static let maximumTextCharacters = 2_000
    static let maximumNameCharacters = 128
    static let maximumChannelNameCharacters = 256
    static let maximumGroupLinkCharacters = 2_048
    static let maximumChannelIdCharacters = 64
    static let minimumEpoch = 1
    static let maximumEpoch = 1_000_000
    static let keyBytes = 32
    static let signatureBytes = 64
    static let inviteTokenBytes = 12
    /// The wire line is a marker, a kind and a base64url box around at most ~2 000 characters
    /// of text; 64 KiB leaves generous room and still refuses an attachment sized as a post.
    static let maximumWireCharacters = 64 * 1024
    /// How many sealed posts one channel keeps. The newest survive: an old broadcast is
    /// the least useful thing on the device, and the feed is a convenience, not an archive.
    static let maximumFeedEntries = 500
}

// MARK: - Errors

enum PopopxBroadcastError: Error, Equatable, Sendable {
    case notMarker
    case malformedWire
    case unsupportedVersion
    case decryptionFailed
    case signatureInvalid
    case inviteExpired
    case inviteAlreadyRedeemed
    case inviteInvalid
    case notPermitted
    case textOutOfRange
    case keyUnavailable
    case sendFailed
    case channelMissing
}

// MARK: - Roles and kinds

enum PopopxBroadcastRole: String, Codable, Hashable, Sendable {
    /// The key holder that created the record on this phone: posts, meta, invites, deletion.
    case admin
    /// A phone that redeemed an invite: replies (when allowed), read otherwise.
    case subscriber
}

enum PopopxBroadcastKind: String, Codable, Hashable, CaseIterable, Sendable {
    case post
    case reply
    /// Channel bookkeeping signed by the admin (today: the reply switch). Never rendered.
    case meta
}

/// Whether one role may do one thing. Pure, so the gate is provable without a store.
enum PopopxBroadcastPermissions {
    static func canPublishPost(role: PopopxBroadcastRole) -> Bool {
        role == .admin
    }

    static func canReply(role: PopopxBroadcastRole, allowsReplies: Bool) -> Bool {
        guard allowsReplies else { return false }
        // The admin replies through the same cell a subscriber does; both roles are gated
        // by the switch, and only the post path is narrowed to the admin.
        return role == .admin || role == .subscriber
    }

    /// Whether a composer exists at all. Read-only is exactly "a subscriber of a channel
    /// whose admin turned replies off".
    static func canCompose(role: PopopxBroadcastRole, allowsReplies: Bool) -> Bool {
        canPublishPost(role: role) || canReply(role: role, allowsReplies: allowsReplies)
    }
}

/// The v1 caption convention. The prefix lives in the sealed text so every device reads
/// the same meaning without a second field or a second wire version.
enum PopopxBroadcastMedia: Hashable, Sendable {
    case image
    case file(name: String)

    static let imagePrefix = "[image]"
    static let filePrefix = "[file:"

    /// The text that actually gets sealed: the convention prefix plus the caption.
    func sealedText(caption: String) -> String {
        let trimmed = caption.trimmingCharacters(in: .whitespacesAndNewlines)
        switch self {
        case .image:
            return trimmed.isEmpty ? Self.imagePrefix : "\(Self.imagePrefix) \(trimmed)"
        case let .file(name):
            let safeName = name.trimmingCharacters(in: .whitespacesAndNewlines)
            return "\(Self.filePrefix) \(safeName.isEmpty ? "attachment" : safeName)]" + (trimmed.isEmpty ? "" : " \(trimmed)")
        }
    }
}

// MARK: - Channel

struct PopopxBroadcastChannel: Codable, Identifiable, Hashable, Sendable {
    /// `bc_` + 16 random bytes base64url, minted locally at enable time.
    var id: String
    var name: String
    /// The `apiId` of the underlying group chat. `0` means "invite redeemed, group not
    /// joined yet"; the first post that opens for this channel binds it.
    var chatId: Int64
    var role: PopopxBroadcastRole
    /// The epoch posts are currently sealed under.
    var epoch: Int
    /// Epoch numbers this device holds a key for. Numbers only — the keys are Keychain items.
    var epochs: [Int]
    /// The pinned Ed25519 public key (base64url) of the admin. A post is displayed as
    /// "Admin" only when its `ik` equals this value; every other sender is pseudonymous.
    var adminPublicKeyBase64URL: String
    var allowsReplies: Bool
    var createdAtMs: Int64
    /// The underlying group's short link, as the admin pasted it or as the invite carried it.
    var groupLink: String?
    /// The claimed sender name this device signs into its own posts. May be empty.
    var senderName: String

    var isBound: Bool { chatId != 0 }

    var adminPublicKeyData: Data? { Data(popopxBase64URL: adminPublicKeyBase64URL) }

    /// Short human form for a sender key: the first four bytes of SHA-256, hex.
    static func fingerprint(of keyBase64URL: String) -> String {
        guard let data = Data(popopxBase64URL: keyBase64URL) else { return "—" }
        return fingerprint(of: data)
    }

    static func fingerprint(of key: Data) -> String {
        SHA256.hash(data: key).prefix(4).map { String(format: "%02x", $0) }.joined()
    }
}

// MARK: - Post

/// One decrypted post. Only ever built in memory from a sealed feed entry; plaintext is
/// never persisted.
struct PopopxBroadcastPost: Codable, Identifiable, Hashable, Sendable {
    var id: String
    var channelId: String
    var epoch: Int
    var kind: PopopxBroadcastKind
    var text: String
    var createdAtMs: Int64
    var senderKeyBase64URL: String
    var senderName: String
    var replyTo: String?
    /// `ik == channel.adminPublicKeyBase64URL`. Everything else is "claimed by this key".
    var isAdmin: Bool

    var senderFingerprint: String {
        PopopxBroadcastChannel.fingerprint(of: senderKeyBase64URL)
    }

    /// `<ts>-<6 hex>`, derived from the signature rather than drawn at random so two
    /// devices that decrypt the same post agree on the id a reply can reference.
    static func identifier(timestampMs: Int64, signatureBase64URL: String) -> String {
        let digest = SHA256.hash(data: Data(signatureBase64URL.utf8))
        let hex = digest.prefix(3).map { String(format: "%02x", $0) }.joined()
        return "\(timestampMs)-\(hex)"
    }

    static func isSaneIdentifier(_ text: String) -> Bool {
        let parts = text.split(separator: "-", omittingEmptySubsequences: false)
        guard parts.count == 2, let ts = Int64(parts[0]), ts > 0 else { return false }
        let hex = parts[1]
        return hex.count == 6 && hex.allSatisfy { $0.isHexDigit }
    }

    init(id: String, channel: PopopxBroadcastChannel, envelope: PopopxBroadcastEnvelope) {
        self.id = id
        self.channelId = envelope.ch
        self.epoch = envelope.e
        self.kind = envelope.k
        self.text = envelope.text
        self.createdAtMs = envelope.ts
        self.senderKeyBase64URL = envelope.ik
        self.senderName = envelope.nm
        self.replyTo = envelope.rt
        self.isAdmin = envelope.ik == channel.adminPublicKeyBase64URL
    }
}

/// What the feed persists: the sealed wire string and nothing that can be read without
/// a Keychain key.
struct PopopxBroadcastFeedEntry: Codable, Hashable, Sendable {
    var id: String
    /// The epoch the line was sealed under, kept outside the box so a rotation can still open
    /// the feed without trial-opening every key this device holds.
    var epoch: Int
    var wire: String
    var addedAtMs: Int64

    private enum CodingKeys: String, CodingKey {
        case id, epoch, wire, addedAtMs
    }

    init(id: String, epoch: Int, wire: String, addedAtMs: Int64) {
        self.id = id
        self.epoch = epoch
        self.wire = wire
        self.addedAtMs = addedAtMs
    }

    /// Tolerant, like every other read path here: an epoch missing from an older record
    /// leaves the entry with `0`, which no Keychain lookup answers, so the entry is skipped
    /// at display time instead of failing the whole feed.
    init(from decoder: any Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        id = try container.decode(String.self, forKey: .id)
        epoch = try container.decodeIfPresent(Int.self, forKey: .epoch) ?? 0
        wire = try container.decode(String.self, forKey: .wire)
        addedAtMs = try container.decodeIfPresent(Int64.self, forKey: .addedAtMs) ?? 0
    }
}

// MARK: - Invite

/// A one-time subscription invite.
///
/// `popopx://bc-invite?v=1&tok=…&exp=…&ch=…&e=…&key=…&pub=…&name=…&group=…`
///
/// The epoch key travels in the link on purpose: the invite *is* the key handover, and a
/// link that a subscriber can forward is a link a second phone can try — single use is
/// enforced per device (the redeem ledger), and an expiry is enforced on both ends.
struct PopopxBroadcastInvite: Codable, Hashable, Sendable {
    static let uriScheme = "popopx"
    static let uriHost = "bc-invite"
    static let uriVersion = "1"
    /// 72 hours, the brief's default.
    static let defaultTTL: TimeInterval = 72 * 60 * 60

    var token: String
    var expiresAtMs: Int64
    var channelId: String
    var epoch: Int
    var epochKeyBase64URL: String
    var adminPublicKeyBase64URL: String
    var channelName: String
    var groupLink: String

    var isSane: Bool {
        guard let tokenData = Data(popopxBase64URL: token), tokenData.count == PopopxBroadcastLimits.inviteTokenBytes else { return false }
        guard expiresAtMs > 0 else { return false }
        guard channelId.hasPrefix("bc_"), channelId.count <= PopopxBroadcastLimits.maximumChannelIdCharacters else { return false }
        guard (PopopxBroadcastLimits.minimumEpoch...PopopxBroadcastLimits.maximumEpoch).contains(epoch) else { return false }
        guard Data(popopxBase64URL: epochKeyBase64URL)?.count == PopopxBroadcastLimits.keyBytes else { return false }
        guard Data(popopxBase64URL: adminPublicKeyBase64URL)?.count == PopopxBroadcastLimits.keyBytes else { return false }
        guard channelName.count <= PopopxBroadcastLimits.maximumChannelNameCharacters else { return false }
        let link = groupLink.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !link.isEmpty, link.count <= PopopxBroadcastLimits.maximumGroupLinkCharacters else { return false }
        return true
    }

    func isExpired(nowMs: Int64) -> Bool {
        nowMs >= expiresAtMs
    }

    var uri: String {
        var components = URLComponents()
        components.scheme = Self.uriScheme
        components.host = Self.uriHost
        components.queryItems = [
            URLQueryItem(name: "v", value: Self.uriVersion),
            URLQueryItem(name: "tok", value: token),
            URLQueryItem(name: "exp", value: String(expiresAtMs)),
            URLQueryItem(name: "ch", value: channelId),
            URLQueryItem(name: "e", value: String(epoch)),
            URLQueryItem(name: "key", value: epochKeyBase64URL),
            URLQueryItem(name: "pub", value: adminPublicKeyBase64URL),
            URLQueryItem(name: "name", value: channelName),
            URLQueryItem(name: "group", value: groupLink),
        ]
        return components.string ?? ""
    }

    /// Strict parse: scheme, host and `v` are checked, a duplicated parameter is refused
    /// (the fragment parsers in this app follow the same rule), and unknown parameters
    /// are ignored so a later version can add fields without becoming unreadable here.
    static func parse(_ url: URL) -> PopopxBroadcastInvite? {
        guard url.scheme?.lowercased() == uriScheme,
              let components = URLComponents(url: url, resolvingAgainstBaseURL: false),
              components.host?.lowercased() == uriHost,
              let items = components.queryItems
        else { return nil }
        var values: [String: String] = [:]
        for item in items {
            guard let value = item.value else { continue }
            guard values[item.name] == nil else { return nil }
            values[item.name] = value
        }
        guard values["v"] == uriVersion,
              let token = values["tok"],
              let expiresText = values["exp"], let expiresAtMs = Int64(expiresText),
              let channelId = values["ch"],
              let epochText = values["e"], let epoch = Int(epochText),
              let epochKey = values["key"],
              let adminKey = values["pub"],
              let name = values["name"],
              let group = values["group"]
        else { return nil }
        let invite = PopopxBroadcastInvite(
            token: token,
            expiresAtMs: expiresAtMs,
            channelId: channelId,
            epoch: epoch,
            epochKeyBase64URL: epochKey,
            adminPublicKeyBase64URL: adminKey,
            channelName: name,
            groupLink: group
        )
        return invite.isSane ? invite : nil
    }
}

/// The per-device single-use ledger.
///
/// A token can be redeemed once on this phone. That is the only honest reading of
/// "single use" without a central roster: every device holds its own copy of the link,
/// and the ledger refuses a second redemption of that copy here.
struct PopopxBroadcastInviteLedger: Codable, Hashable, Sendable {
    static let maximumTrackedTokens = 64

    private(set) var redeemedAtMs: [String: Int64] = [:]

    func canRedeem(token: String) -> Bool {
        redeemedAtMs[token] == nil
    }

    /// Records the redemption. False when the token was already spent here.
    mutating func redeem(token: String, atMs: Int64) -> Bool {
        guard canRedeem(token: token) else { return false }
        redeemedAtMs[token] = atMs
        if redeemedAtMs.count > Self.maximumTrackedTokens {
            let overflow = redeemedAtMs.count - Self.maximumTrackedTokens
            let oldest = redeemedAtMs.sorted { $0.value < $1.value }.prefix(overflow).map(\.key)
            for key in oldest { redeemedAtMs.removeValue(forKey: key) }
        }
        return true
    }

    mutating func reset() {
        redeemedAtMs.removeAll()
    }
}

// MARK: - Envelope

/// The outer document: the inner JSON string exactly as signed, and the signature.
struct PopopxBroadcastOuter: Codable, Hashable, Sendable {
    var env: String
    var sig: String
}

struct PopopxBroadcastEnvelope: Codable, Hashable, Sendable {
    /// The AAD protocol name, spelled once so seal and open cannot disagree.
    static let aadProtocol = "popopx.broadcast.enc.v1"

    var v: Int
    var ch: String
    var e: Int
    var ik: String
    var nm: String
    var ts: Int64
    var k: PopopxBroadcastKind
    var rt: String?
    var text: String
    /// Detached Ed25519 signature (base64url) over the UTF-8 of `innerString()`. Empty on
    /// the copy that is about to be signed; never empty on a decoded, verified envelope.
    var sig: String

    private enum CodingKeys: String, CodingKey {
        case v, ch, e, ik, nm, ts, k, rt, text, sig
    }

    init(v: Int, ch: String, e: Int, ik: String, nm: String, ts: Int64, k: PopopxBroadcastKind, rt: String?, text: String, sig: String) {
        self.v = v
        self.ch = ch
        self.e = e
        self.ik = ik
        self.nm = nm
        self.ts = ts
        self.k = k
        self.rt = rt
        self.text = text
        self.sig = sig
    }

    init(from decoder: any Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        v = try container.decode(Int.self, forKey: .v)
        ch = try container.decode(String.self, forKey: .ch)
        e = try container.decode(Int.self, forKey: .e)
        ik = try container.decode(String.self, forKey: .ik)
        nm = try container.decodeIfPresent(String.self, forKey: .nm) ?? ""
        ts = try container.decode(Int64.self, forKey: .ts)
        k = try container.decode(PopopxBroadcastKind.self, forKey: .k)
        rt = try container.decodeIfPresent(String.self, forKey: .rt)
        text = try container.decode(String.self, forKey: .text)
        sig = try container.decodeIfPresent(String.self, forKey: .sig) ?? ""
    }

    /// The inner form omits `sig` (the signature is not over itself) and omits an absent
    /// `rt`; everything else is written, including an empty `nm`, so the field set on the
    /// wire is fixed rather than dependent on what happened to be present.
    func encode(to encoder: any Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(v, forKey: .v)
        try container.encode(ch, forKey: .ch)
        try container.encode(e, forKey: .e)
        try container.encode(ik, forKey: .ik)
        try container.encode(nm, forKey: .nm)
        try container.encode(ts, forKey: .ts)
        try container.encode(k, forKey: .k)
        if let rt, !rt.isEmpty { try container.encode(rt, forKey: .rt) }
        try container.encode(text, forKey: .text)
        if !sig.isEmpty { try container.encode(sig, forKey: .sig) }
    }

    /// The bytes that are signed: the inner JSON string, serialised deterministically
    /// (`sortedKeys`) so the sender's copy is stable. The receiver never re-serialises —
    /// it verifies the exact string it received.
    func innerString() -> String? {
        guard sig.isEmpty else { return nil }
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        guard let data = try? encoder.encode(self) else { return nil }
        return String(data: data, encoding: .utf8)
    }

    var fieldsAreSane: Bool {
        v == PopopxBroadcastLimits.protocolVersion
            && Self.isSaneChannelId(ch)
            && (PopopxBroadcastLimits.minimumEpoch...PopopxBroadcastLimits.maximumEpoch).contains(e)
            && Data(popopxBase64URL: ik)?.count == PopopxBroadcastLimits.keyBytes
            && nm.count <= PopopxBroadcastLimits.maximumNameCharacters
            && ts > 0
            && !text.isEmpty
            && text.count <= PopopxBroadcastLimits.maximumTextCharacters
            && (rt == nil || PopopxBroadcastPost.isSaneIdentifier(rt ?? ""))
    }

    var isSane: Bool {
        fieldsAreSane && Data(popopxBase64URL: sig)?.count == PopopxBroadcastLimits.signatureBytes
    }

    static func isSaneChannelId(_ id: String) -> Bool {
        id.hasPrefix("bc_")
            && id.count > 3
            && id.count <= PopopxBroadcastLimits.maximumChannelIdCharacters
            && id.rangeOfCharacter(from: .whitespacesAndNewlines) == nil
    }

    /// The AAD: everything outside the box that the box must be bound to. See the file
    /// header for why `ik` cannot be in here.
    static func authenticationData(channelId: String, epoch: Int) -> Data {
        Data("\(aadProtocol)|\(channelId)|\(epoch)".utf8)
    }

    func verifies(signatureBase64URL: String, innerString: String) -> Bool {
        guard let pub = Data(popopxBase64URL: ik),
              pub.count == PopopxBroadcastLimits.keyBytes,
              let signature = Data(popopxBase64URL: signatureBase64URL),
              signature.count == PopopxBroadcastLimits.signatureBytes,
              let key = try? Curve25519.Signing.PublicKey(rawRepresentation: pub)
        else { return false }
        return key.isValidSignature(signature, for: Data(innerString.utf8))
    }

    // MARK: Sealing and opening

    /// Build, sign, seal and mark one line.
    ///
    /// Returns both halves so the caller that sends can append its own copy locally with
    /// exactly the values the receiver will verify.
    static func seal(
        kind: PopopxBroadcastKind,
        channelId: String,
        epoch: Int,
        epochKey: Data,
        senderKey: Curve25519.Signing.PrivateKey,
        senderName: String,
        timestampMs: Int64,
        replyTo: String?,
        text: String
    ) -> PopopxBroadcastSealed? {
        guard isSaneChannelId(channelId),
              (PopopxBroadcastLimits.minimumEpoch...PopopxBroadcastLimits.maximumEpoch).contains(epoch),
              epochKey.count == PopopxBroadcastLimits.keyBytes,
              timestampMs > 0,
              senderName.count <= PopopxBroadcastLimits.maximumNameCharacters,
              !text.isEmpty,
              text.count <= PopopxBroadcastLimits.maximumTextCharacters
        else { return nil }
        if let replyTo {
            guard PopopxBroadcastPost.isSaneIdentifier(replyTo) else { return nil }
        }
        let envelope = PopopxBroadcastEnvelope(
            v: PopopxBroadcastLimits.protocolVersion,
            ch: channelId,
            e: epoch,
            ik: senderKey.publicKey.rawRepresentation.popopxBase64URL,
            nm: senderName,
            ts: timestampMs,
            k: kind,
            rt: replyTo,
            text: text,
            sig: ""
        )
        guard let inner = envelope.innerString(),
              let rawSignature = try? senderKey.signature(for: Data(inner.utf8))
        else { return nil }
        let signature = Data(rawSignature).popopxBase64URL
        let outer = PopopxBroadcastOuter(env: inner, sig: signature)
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        guard let outerData = try? encoder.encode(outer),
              let box = try? ChaChaPoly.seal(
                  outerData,
                  using: SymmetricKey(data: epochKey),
                  authenticating: authenticationData(channelId: channelId, epoch: epoch)
              )
        else { return nil }
        var sealedEnvelope = envelope
        sealedEnvelope.sig = signature
        return PopopxBroadcastSealed(
            envelope: sealedEnvelope,
            wire: PopopxBroadcastWire.encode(kind: kind, sealed: box.combined)
        )
    }

    /// Open and verify. Nil for every failure: a caller holding no other state has one
    /// honest answer, and none of the failures may crash a message handler.
    static func open(sealed combined: Data, channelId: String, epoch: Int, epochKey: Data) -> PopopxBroadcastEnvelope? {
        guard epochKey.count == PopopxBroadcastLimits.keyBytes,
              let box = try? ChaChaPoly.SealedBox(combined: combined),
              let outerData = try? ChaChaPoly.open(
                  box,
                  using: SymmetricKey(data: epochKey),
                  authenticating: authenticationData(channelId: channelId, epoch: epoch)
              ),
              let outer = try? JSONDecoder().decode(PopopxBroadcastOuter.self, from: outerData),
              !outer.env.isEmpty, !outer.sig.isEmpty,
              let innerData = outer.env.data(using: .utf8),
              var envelope = try? JSONDecoder().decode(PopopxBroadcastEnvelope.self, from: innerData),
              envelope.fieldsAreSane,
              envelope.ch == channelId,
              envelope.e == epoch,
              envelope.verifies(signatureBase64URL: outer.sig, innerString: outer.env)
        else { return nil }
        envelope.sig = outer.sig
        return envelope
    }
}

struct PopopxBroadcastSealed: Hashable, Sendable {
    let envelope: PopopxBroadcastEnvelope
    let wire: String
}

// MARK: - Wire marker

enum PopopxBroadcastWire {
    static let marker = "PPXBC1|"

    static func isMarker(_ text: String) -> Bool {
        text.hasPrefix(marker)
    }

    static func encode(kind: PopopxBroadcastKind, sealed: Data) -> String {
        marker + kind.rawValue + "|" + sealed.popopxBase64URL
    }

    static func decode(_ text: String) -> (kind: PopopxBroadcastKind, sealed: Data)? {
        guard text.count <= PopopxBroadcastLimits.maximumWireCharacters, isMarker(text) else { return nil }
        let rest = text.dropFirst(marker.count)
        guard let separator = rest.firstIndex(of: "|") else { return nil }
        let kindText = String(rest[..<separator])
        let payload = String(rest[rest.index(after: separator)...])
        guard let kind = PopopxBroadcastKind(rawValue: kindText),
              !payload.isEmpty,
              let sealed = Data(popopxBase64URL: payload),
              // A combined ChaChaPoly box is nonce (12) + tag (16) + at least one byte.
              sealed.count > 28
        else { return nil }
        return (kind, sealed)
    }
}

// MARK: - Meta

/// The channel bookkeeping carried by a `meta` envelope, signed by the admin key.
/// Deliberately one tiny grammar instead of a new wire version.
enum PopopxBroadcastMeta {
    static func allowsRepliesText(_ allows: Bool) -> String {
        allows ? "allowsReplies=1" : "allowsReplies=0"
    }

    static func parseAllowsReplies(_ text: String) -> Bool? {
        switch text.trimmingCharacters(in: .whitespacesAndNewlines) {
        case "allowsReplies=1": return true
        case "allowsReplies=0": return false
        default: return nil
        }
    }
}

// MARK: - Randomness

/// The one random-byte source of this feature.
///
/// `SymmetricKey(size:)` draws from the system CSPRNG; its raw bytes are that draw. No
/// `Int.random`/`UUID` here: an epoch key and a channel id must be unpredictable to
/// somebody who can watch this device.
enum PopopxBroadcastRandom {
    static func bytes(_ count: Int) -> Data {
        guard count > 0 else { return Data() }
        var data = Data()
        while data.count < count {
            let key = SymmetricKey(size: .bits256)
            data.append(contentsOf: key.withUnsafeBytes { Data($0) })
        }
        return data.prefix(count)
    }
}
