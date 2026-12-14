//  PopopxChannelsPrivacy.swift
//
//  The P2P shard-sharing privacy rules, shared by the mirror server, the playback fetcher and the
//  settings UI:
//
//  * Relay-First — cross-network shard assistance defaults to blind ciphertext forwarding over
//    the POPOPX encrypted relay. There is no DHT path and no unauthenticated peer path. Direct
//    transfer is permitted only on the same local Wi-Fi with a nearby Cabin peer, or after the
//    user explicitly enables public direct acceleration;
//  * same-channel followed members only — a peer must present a channel-scoped credential signed
//    by the channel node (`ppx-channel-member-v1`); cross-channel requests are refused, and the
//    mirror server exposes no subscription-list or catalog-listing routes;
//  * cached shards are ciphertext only, with LRU + TTL cleanup enforced by `PopopxChannelsStore`.
//
//  ⚠️ Xcode project integration: hand-wired into the POPOPX (iOS) target, four insertions.

import Foundation

enum PopopxChannelTransferPath: String, Equatable, Sendable, CaseIterable {
    /// Default: blind ciphertext forwarding over the POPOPX encrypted relay (never a direct socket).
    case encryptedRelay
    /// Same local Wi-Fi LAN, nearby Cabin peer.
    case localWiFiCabin
    /// Explicit opt-in: user turned on public direct acceleration.
    case publicDirect
}

enum PopopxChannelTransferRefusal: String, Equatable, Sendable {
    case unauthenticatedPeer
    case crossChannel
    case notFollowedMember
}

enum PopopxChannelPathDecision: Equatable, Sendable {
    case allowed(PopopxChannelTransferPath)
    case refused(PopopxChannelTransferRefusal)
}

struct PopopxChannelPeer: Equatable, Sendable {
    let authenticated: Bool
    let channelId: String?
    let memberId: String?
    let followsChannel: Bool
    let sameLocalWiFiCabin: Bool

    init(
        authenticated: Bool,
        channelId: String?,
        memberId: String? = nil,
        followsChannel: Bool,
        sameLocalWiFiCabin: Bool = false
    ) {
        self.authenticated = authenticated
        self.channelId = channelId
        self.memberId = memberId
        self.followsChannel = followsChannel
        self.sameLocalWiFiCabin = sameLocalWiFiCabin
    }
}

enum PopopxChannelsPrivacy {
    static let channelHeader = "X-Popopx-Channel"
    static let memberHeader = "X-Popopx-Member"
    static let memberSignatureHeader = "X-Popopx-Member-Signature"

    /// Relay-First path choice. Scope checks come before any direct-transfer exception: an
    /// unauthenticated, cross-channel or non-following peer is refused even when direct
    /// acceleration is enabled.
    static func transferPath(
        requestingChannelId: String,
        peer: PopopxChannelPeer,
        allowPublicDirectAcceleration: Bool,
        onWiFi: Bool
    ) -> PopopxChannelPathDecision {
        guard peer.authenticated else { return .refused(.unauthenticatedPeer) }
        guard !requestingChannelId.isEmpty,
              let peerChannelId = peer.channelId,
              peerChannelId == requestingChannelId else {
            return .refused(.crossChannel)
        }
        guard peer.followsChannel else { return .refused(.notFollowedMember) }
        if onWiFi, peer.sameLocalWiFiCabin {
            return .allowed(.localWiFiCabin)
        }
        if allowPublicDirectAcceleration {
            return .allowed(.publicDirect)
        }
        return .allowed(.encryptedRelay)
    }

    /// Whether playback may open a direct HTTP(S) socket to `url`. Loopback is always local and
    /// allowed. Private LAN / `.local` hosts need the same local Wi-Fi Cabin context. Any public
    /// host fails closed unless the user explicitly enabled public direct acceleration.
    static func mayFetchDirectly(
        url: URL,
        allowPublicDirectAcceleration: Bool,
        onWiFi: Bool,
        sameLocalWiFiCabin: Bool
    ) -> Bool {
        guard let scheme = url.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              let rawHost = url.host?.lowercased(),
              !rawHost.isEmpty else {
            return false
        }
        let host = rawHost.trimmingCharacters(in: CharacterSet(charactersIn: "[]"))
        if isLoopbackHost(host) { return true }
        if allowPublicDirectAcceleration { return true }
        return onWiFi && sameLocalWiFiCabin && isPrivateLocalHost(host)
    }

    /// Bind the mirror listener beyond loopback only when direct transfer has been explicitly
    /// enabled or a nearby same-Wi-Fi Cabin peer exists. Default is loopback-only (fail closed).
    static func mayListenOnLocalNetwork(
        allowPublicDirectAcceleration: Bool,
        sameLocalWiFiCabinNearby: Bool
    ) -> Bool {
        allowPublicDirectAcceleration || sameLocalWiFiCabinNearby
    }

    static func isLoopbackHost(_ host: String) -> Bool {
        let lower = host.lowercased()
        if lower == "localhost" || lower == "::1" { return true }
        let octets = lower.split(separator: ".", omittingEmptySubsequences: false)
        guard octets.count == 4,
              let first = UInt8(octets[0]),
              UInt8(octets[1]) != nil,
              UInt8(octets[2]) != nil,
              UInt8(octets[3]) != nil else {
            return false
        }
        return first == 127
    }

    static func isPrivateLocalHost(_ host: String) -> Bool {
        let lower = host.lowercased()
        if lower.hasSuffix(".local") { return true }
        if lower.contains(":") {
            if lower.hasPrefix("fc") || lower.hasPrefix("fd") { return true }
            return lower.hasPrefix("fe8") || lower.hasPrefix("fe9")
                || lower.hasPrefix("fea") || lower.hasPrefix("feb")
        }
        let octets = lower.split(separator: ".", omittingEmptySubsequences: false)
        guard octets.count == 4,
              let first = UInt8(octets[0]),
              let second = UInt8(octets[1]),
              UInt8(octets[2]) != nil,
              UInt8(octets[3]) != nil else {
            return false
        }
        if first == 10 { return true }
        if first == 172, (16...31).contains(second) { return true }
        if first == 192, second == 168 { return true }
        if first == 169, second == 254 { return true }
        return false
    }

    static func isValidMemberId(_ text: String) -> Bool {
        guard !text.isEmpty, text.unicodeScalars.count <= 128 else { return false }
        let allowed = Set("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_.:@-")
        return text.allSatisfy { $0.isASCII && allowed.contains($0) }
    }

    /// Canonical body the channel node signs to admit a member to this channel.
    static func canonicalMemberBody(channelId: String, memberId: String) -> Data? {
        guard PopopxChannelOrderFields.isValidChannelId(channelId),
              isValidMemberId(memberId) else {
            return nil
        }
        return Data("ppx-channel-member-v1\nchannel=\(channelId)\nmember=\(memberId)".utf8)
    }
}

/// The mirror's authorization scope: one channel identity plus the channel node's Ed25519 key.
/// A request must carry that exact channel id, a member id, and the node's signature over the
/// member credential body. Optionally the local device can narrow access further to a known set
/// of followed member ids.
struct PopopxChannelMirrorScope: Equatable, Sendable {
    let channelId: String
    let channelPublicKey: Data
    let allowedMemberIds: Set<String>?

    init(channelId: String, channelPublicKey: Data, allowedMemberIds: Set<String>? = nil) {
        self.channelId = channelId
        self.channelPublicKey = channelPublicKey
        self.allowedMemberIds = allowedMemberIds
    }

    func authorizes(channelId: String, memberId: String, signature: String) -> Bool {
        guard channelId == self.channelId,
              channelPublicKey.count == 32,
              !signature.isEmpty,
              let body = PopopxChannelsPrivacy.canonicalMemberBody(
                  channelId: channelId, memberId: memberId
              ) else {
            return false
        }
        if let allowedMemberIds, !allowedMemberIds.contains(memberId) { return false }
        return PopopxChannelsWire.verifySignature(signature, body, channelPublicKey)
    }
}
