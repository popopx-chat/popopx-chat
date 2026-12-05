//
//  PopopxBroadcastSecrets.swift
//  POPOPX (iOS)
//
//  The Keychain of broadcast channels. Three kinds of item, all per channel:
//
//    admin.<channelId>          the channel's Ed25519 admin key (private half), admin phone only
//    reply.<channelId>          this device's own Ed25519 key, used to sign its replies
//    epoch.<channelId>.<n>      the 32-byte ChaChaPoly epoch key that seals posts
//
//  Its own helper rather than a case on an existing slot enum, for the reason recorded in
//  `PopopxEcoKeychain` (PopopxEcoModels.swift:868): accessibility and lookup-query shape must
//  match the data's lifetime, and two policies quietly sharing one item is how a key ends up
//  readable at the wrong moment. `kSecAttrAccessibleWhenUnlockedThisDeviceOnly` is the right
//  lifetime for a key that only ever decrypts a feed on this phone.
//

import CryptoKit
import Foundation
import Security

enum PopopxBroadcastSecretStore {
    static let service = "popopx.broadcast"

    /// Inherited so App Group members that already share the commerce keychain can see the
    /// same items. Empty when the build has no entitlement, exactly like its neighbours.
    private static var accessGroup: String? { PopopxCommerceKeychain.accessGroup }

    // MARK: Accounts

    static func adminAccount(_ channelId: String) -> String { "admin.\(channelId)" }
    static func replyAccount(_ channelId: String) -> String { "reply.\(channelId)" }
    static func epochAccount(channelId: String, epoch: Int) -> String { "epoch.\(channelId).\(epoch)" }

    // MARK: Raw items

    static func read(_ account: String) -> Data? {
        var query = lookupQuery(account)
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess, let data = result as? Data else { return nil }
        return data
    }

    /// Write or replace. False when the item could not be stored; every caller must treat
    /// that as a failed enable/redeem rather than a silent downgrade.
    ///
    /// Two branches for the reason recorded at PopopxEcoModels.swift:906: `SecItemUpdate`
    /// cannot change accessibility, so the attribute hangs only on the add branch.
    @discardableResult
    static func write(_ data: Data, account: String) -> Bool {
        if SecItemUpdate(lookupQuery(account) as CFDictionary, [kSecValueData as String: data] as CFDictionary) == errSecSuccess {
            return true
        }
        var add = lookupQuery(account)
        add[kSecValueData as String] = data
        add[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        return SecItemAdd(add as CFDictionary, nil) == errSecSuccess
    }

    @discardableResult
    static func remove(_ account: String) -> Bool {
        let status = SecItemDelete(lookupQuery(account) as CFDictionary)
        return status == errSecSuccess || status == errSecItemNotFound
    }

    static func contains(_ account: String) -> Bool {
        read(account) != nil
    }

    private static func lookupQuery(_ account: String) -> [String: Any] {
        var query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account
        ]
        #if os(iOS) && !targetEnvironment(simulator)
        query[kSecAttrAccessGroup as String] = accessGroup
        #endif
        return query
    }

    // MARK: Typed keys

    /// The admin's Ed25519 key. This item existing is what makes this phone the admin.
    static func adminSigningKey(channelId: String) -> Curve25519.Signing.PrivateKey? {
        signingKey(account: adminAccount(channelId))
    }

    @discardableResult
    static func storeAdminSigningKey(_ key: Curve25519.Signing.PrivateKey, channelId: String) -> Bool {
        write(key.rawRepresentation, account: adminAccount(channelId))
    }

    /// The subscriber's own Ed25519 key for this channel, minted at redeem time. It is what
    /// a reply's `ik` points at; it is never the admin key, and it survives a reboot because
    /// replies already displayed must keep verifying against it.
    static func replySigningKey(channelId: String) -> Curve25519.Signing.PrivateKey? {
        signingKey(account: replyAccount(channelId))
    }

    @discardableResult
    static func storeReplySigningKey(_ key: Curve25519.Signing.PrivateKey, channelId: String) -> Bool {
        write(key.rawRepresentation, account: replyAccount(channelId))
    }

    /// The key this phone signs with, by role: the admin key for the admin, the reply key for
    /// a subscriber. Nil means "this device cannot speak in this channel".
    static func sendingSigningKey(channelId: String, role: PopopxBroadcastRole) -> Curve25519.Signing.PrivateKey? {
        switch role {
        case .admin: return adminSigningKey(channelId: channelId)
        case .subscriber: return replySigningKey(channelId: channelId)
        }
    }

    static func epochKey(channelId: String, epoch: Int) -> Data? {
        guard epoch >= PopopxBroadcastLimits.minimumEpoch else { return nil }
        guard let data = read(epochAccount(channelId: channelId, epoch: epoch)),
              data.count == PopopxBroadcastLimits.keyBytes
        else { return nil }
        return data
    }

    @discardableResult
    static func storeEpochKey(_ key: Data, channelId: String, epoch: Int) -> Bool {
        guard key.count == PopopxBroadcastLimits.keyBytes, epoch >= PopopxBroadcastLimits.minimumEpoch else { return false }
        return write(key, account: epochAccount(channelId: channelId, epoch: epoch))
    }

    // MARK: Deletion

    /// Removes every item this channel owns. Channel deletion is the one place where the
    /// private halves go away on purpose: the feed that is left behind is ciphertext nobody,
    /// including this phone, can open again.
    static func wipe(channelId: String, epochs: [Int]) {
        remove(adminAccount(channelId))
        remove(replyAccount(channelId))
        for epoch in epochs where epoch >= PopopxBroadcastLimits.minimumEpoch {
            remove(epochAccount(channelId: channelId, epoch: epoch))
        }
    }

    // MARK: Helpers

    private static func signingKey(account: String) -> Curve25519.Signing.PrivateKey? {
        guard let data = read(account), data.count == PopopxBroadcastLimits.keyBytes else { return nil }
        return try? Curve25519.Signing.PrivateKey(rawRepresentation: data)
    }
}
