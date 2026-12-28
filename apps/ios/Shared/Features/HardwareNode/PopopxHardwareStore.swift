//
//  PopopxHardwareStore.swift
//  POPOPX (iOS)
//
//  Local persistence and shared models for ESP32 hardware node friends:
//  the phone pairing identity (Keychain), the PPFS friend archive, sidecar
//  display metadata, the message ledger and the relay provisioning records.
//
//  Nothing here stores a relay host, queue or key: relay configuration is
//  sealed into PPV1 and written to the node's vault; only the "configured"
//  flags are kept on the phone.
//

import Combine
import CryptoKit
import Foundation
import PopopxMeshKit
import Security

// MARK: - Errors

enum PopopxHardwareNodeError: LocalizedError, Equatable {
    case bluetoothOff
    case bluetoothUnauthorized
    case bluetoothUnsupported
    case notFound
    case connectTimeout
    case serviceMissing
    case characteristicMissing
    case writeFailed
    case timeout
    case cancelled
    case invalidCode
    case invalidQR
    case qrExpired
    case codeMismatch
    case pairingRejected
    case provisionRejected
    case notPaired
    case invalidConfig
    case meshNotReady
    case storage
    case crypto
    case busy
    case connectionLost
    case payloadTooLarge
    case full
    case noRelayAvailable

    var errorDescription: String? {
        switch self {
        case .bluetoothOff:
            return NSLocalizedString("Bluetooth is turned off.", comment: "Hardware node: error")
        case .bluetoothUnauthorized:
            return NSLocalizedString("Bluetooth access is not allowed.", comment: "Hardware node: error")
        case .bluetoothUnsupported:
            return NSLocalizedString("This iPhone does not support Bluetooth.", comment: "Hardware node: error")
        case .notFound:
            return NSLocalizedString("The hardware node was not found nearby.", comment: "Hardware node: error")
        case .connectTimeout:
            return NSLocalizedString("Could not reach the hardware node in time.", comment: "Hardware node: error")
        case .serviceMissing:
            return NSLocalizedString("This device does not expose the POPOPX hardware service.", comment: "Hardware node: error")
        case .characteristicMissing:
            return NSLocalizedString("This device is missing a POPOPX hardware channel.", comment: "Hardware node: error")
        case .writeFailed:
            return NSLocalizedString("The message could not be written to the hardware node.", comment: "Hardware node: error")
        case .timeout:
            return NSLocalizedString("The hardware node did not respond in time.", comment: "Hardware node: error")
        case .cancelled:
            return NSLocalizedString("The Bluetooth exchange was cancelled.", comment: "Hardware node: error")
        case .invalidCode:
            return NSLocalizedString("Enter the 6-digit pairing code from the node.", comment: "Hardware node: error")
        case .invalidQR:
            return NSLocalizedString("This hardware pairing code is not valid.", comment: "Hardware node: error")
        case .qrExpired:
            return NSLocalizedString("This hardware pairing code has expired. Generate a new code on the node.", comment: "Hardware node: error")
        case .codeMismatch:
            return NSLocalizedString("The pairing code does not match this QR code. Check the 6 digits on the node.", comment: "Hardware node: error")
        case .pairingRejected:
            return NSLocalizedString("The hardware node rejected the pairing.", comment: "Hardware node: error")
        case .provisionRejected:
            return NSLocalizedString("The hardware node rejected the relay configuration.", comment: "Hardware node: error")
        case .notPaired:
            return NSLocalizedString("This hardware node is not paired.", comment: "Hardware node: error")
        case .invalidConfig:
            return NSLocalizedString("The selected relay configuration is not valid.", comment: "Hardware node: error")
        case .meshNotReady:
            return NSLocalizedString("The mesh identity is not ready yet. Open the app again and retry.", comment: "Hardware node: error")
        case .storage:
            return NSLocalizedString("The hardware node data could not be saved.", comment: "Hardware node: error")
        case .crypto:
            return NSLocalizedString("The secure channel could not be established.", comment: "Hardware node: error")
        case .busy:
            return NSLocalizedString("Another hardware node operation is in progress.", comment: "Hardware node: error")
        case .connectionLost:
            return NSLocalizedString("The hardware node is no longer connected.", comment: "Hardware node: error")
        case .payloadTooLarge:
            return NSLocalizedString("The message is too long for the hardware node.", comment: "Hardware node: error")
        case .full:
            return NSLocalizedString("You can pair up to 8 hardware nodes.", comment: "Hardware node: error")
        case .noRelayAvailable:
            return NSLocalizedString("No relay address is available in your profile. Add a server or address first.", comment: "Hardware node: error")
        }
    }

    /// Short, non-sensitive tag for diagnostics. Never includes hosts, queues or keys.
    var diagnosticCode: String {
        switch self {
        case .bluetoothOff: return "bluetooth_off"
        case .bluetoothUnauthorized: return "bluetooth_unauthorized"
        case .bluetoothUnsupported: return "bluetooth_unsupported"
        case .notFound: return "not_found"
        case .connectTimeout: return "connect_timeout"
        case .serviceMissing: return "service_missing"
        case .characteristicMissing: return "characteristic_missing"
        case .writeFailed: return "write_failed"
        case .timeout: return "timeout"
        case .cancelled: return "cancelled"
        case .invalidCode: return "invalid_code"
        case .invalidQR: return "invalid_qr"
        case .qrExpired: return "qr_expired"
        case .codeMismatch: return "code_mismatch"
        case .pairingRejected: return "pairing_rejected"
        case .provisionRejected: return "provision_rejected"
        case .notPaired: return "not_paired"
        case .invalidConfig: return "invalid_config"
        case .meshNotReady: return "mesh_not_ready"
        case .storage: return "storage"
        case .crypto: return "crypto"
        case .busy: return "busy"
        case .connectionLost: return "connection_lost"
        case .payloadTooLarge: return "payload_too_large"
        case .full: return "full"
        case .noRelayAvailable: return "no_relay_available"
        }
    }

    /// Maps a MeshKit protocol error into the nearest user-facing error.
    static func map(_ error: Error, fallback: PopopxHardwareNodeError) -> PopopxHardwareNodeError {
        if let known = error as? PopopxHardwareNodeError { return known }
        guard let hardware = error as? PopopxHardwareError else { return fallback }
        switch hardware {
        case .expired:
            return .qrExpired
        case .codeMismatch:
            return .codeMismatch
        case .tooLarge, .buffer:
            return .payloadTooLarge
        case .unpaired, .notFound:
            return .notPaired
        case .full:
            return .full
        case .state:
            return .busy
        case .storage:
            return .storage
        case .crypto:
            return .crypto
        case .auth, .format, .argument:
            return fallback
        }
    }
}

// MARK: - Contact id derivation

/// Deterministic synthetic contact id behind a hardware friend's chat. The range sits far above
/// any real contact id (which grows upward from 1) and the decoy profile's 90,000,001 base, so a
/// collision cannot give two chats the same id in the list.
enum PopopxHardwareContactID {
    static let base: Int64 = 7_000_000_000
    static let span: UInt64 = 1_000_000_000

    static func contactId(forNodeID nodeID: String) -> Int64 {
        let digest = SHA256.hash(data: Data("popopx.hardware.contact.v1:\(nodeID)".utf8))
        var value: UInt64 = 0
        for byte in digest.prefix(8) {
            value = (value << 8) | UInt64(byte)
        }
        return base + Int64(value % span)
    }

    static func isHardwareRange(_ contactId: Int64) -> Bool {
        contactId >= base && contactId < base + Int64(span)
    }
}

// MARK: - Keychain

/// The phone's long-lived pairing identity snapshot. Its own Keychain service so the commerce,
/// PECS and mesh namespaces stay untouched.
enum PopopxHardwareKeychain {
    static let service = "popopx.hardware.pair"
    static let phoneIdentityAccount = "phone.identity"

    private static var accessGroup: String? { PopopxCommerceKeychain.accessGroup }

    static func read(_ account: String) -> Data? {
        var query = lookupQuery(account)
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data
        else { return nil }
        return data
    }

    @discardableResult
    static func write(_ data: Data, account: String) -> Bool {
        if SecItemUpdate(lookupQuery(account) as CFDictionary, [kSecValueData as String: data] as CFDictionary) == errSecSuccess {
            return true
        }
        var add = lookupQuery(account)
        add[kSecValueData as String] = data
        add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        return SecItemAdd(add as CFDictionary, nil) == errSecSuccess
    }

    @discardableResult
    static func remove(account: String) -> Bool {
        let status = SecItemDelete(lookupQuery(account) as CFDictionary)
        return status == errSecSuccess || status == errSecItemNotFound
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
}

// MARK: - Persisted models

struct PopopxHardwareFriendMeta: Codable, Equatable, Sendable {
    var peripheralIdentifier: String?
    var displayName: String?
    var relayConfiguredAtMs: UInt64? = nil
}

struct PopopxHardwareLedgerEntry: Codable, Equatable, Sendable, Identifiable {
    let messageId: String
    let contactId: Int64
    let localItemId: Int64
    let timestampMs: UInt64
    let text: String
    let inbound: Bool
    var delivered: Bool
    var read: Bool

    var id: String { messageId }

    var itemDate: Date {
        Date(timeIntervalSince1970: Double(timestampMs) / 1_000)
    }
}

struct PopopxHardwareProvisionRecord: Codable, Equatable, Sendable {
    var hasSMP: Bool
    var hasXFTP: Bool
    var updatedAtMs: UInt64
}

enum PopopxHardwareProvisionEntryState: Equatable, Sendable {
    case notConfigured
    case configured
}

func popopxHardwareProvisionEntryState(
    nodeID: String,
    provisionedNodeIDs: Set<String>,
    relayConfiguredAtMs: UInt64?,
    runtimeProvisioned: Bool = false
) -> PopopxHardwareProvisionEntryState {
    let normalized = nodeID.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !normalized.isEmpty else { return .notConfigured }
    let matched = provisionedNodeIDs.contains { $0.trimmingCharacters(in: .whitespacesAndNewlines) == normalized }
    return (runtimeProvisioned || relayConfiguredAtMs != nil || matched) ? .configured : .notConfigured
}

// MARK: - Persistence seam

/// Synchronous persistence seam behind the hardware node manager. Production uses the Keychain
/// for the phone identity and UserDefaults for the small archives; tests inject an in-memory store.
protocol PopopxHardwarePersisting: AnyObject {
    func loadPhoneIdentity() -> Data?
    func savePhoneIdentity(_ data: Data) -> Bool
    func loadFriendsArchive() -> Data?
    func saveFriendsArchive(_ data: Data) -> Bool
    func loadFriendMeta() -> Data?
    func saveFriendMeta(_ data: Data) -> Bool
    func loadLedger() -> Data?
    func saveLedger(_ data: Data) -> Bool
    func loadProvisionRecords() -> Data?
    func saveProvisionRecords(_ data: Data) -> Bool
}

final class PopopxHardwareDefaultsStore: PopopxHardwarePersisting {
    enum Keys {
        static let friendsArchive = "popopx.hardware.friends.v1.archive"
        static let friendMeta = "popopx.hardware.friends.v1.meta"
        static let ledger = "popopx.hardware.ledger.v1"
        static let provisionRecords = "popopx.hardware.provision.v1"
    }

    private let defaults: UserDefaults

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
    }

    func loadPhoneIdentity() -> Data? {
        PopopxHardwareKeychain.read(PopopxHardwareKeychain.phoneIdentityAccount)
    }

    func savePhoneIdentity(_ data: Data) -> Bool {
        PopopxHardwareKeychain.write(data, account: PopopxHardwareKeychain.phoneIdentityAccount)
    }

    func loadFriendsArchive() -> Data? {
        defaults.data(forKey: Keys.friendsArchive)
    }

    func saveFriendsArchive(_ data: Data) -> Bool {
        defaults.set(data, forKey: Keys.friendsArchive)
        return defaults.data(forKey: Keys.friendsArchive) == data
    }

    func loadFriendMeta() -> Data? {
        defaults.data(forKey: Keys.friendMeta)
    }

    func saveFriendMeta(_ data: Data) -> Bool {
        defaults.set(data, forKey: Keys.friendMeta)
        return defaults.data(forKey: Keys.friendMeta) == data
    }

    func loadLedger() -> Data? {
        defaults.data(forKey: Keys.ledger)
    }

    func saveLedger(_ data: Data) -> Bool {
        defaults.set(data, forKey: Keys.ledger)
        return defaults.data(forKey: Keys.ledger) == data
    }

    func loadProvisionRecords() -> Data? {
        defaults.data(forKey: Keys.provisionRecords)
    }

    func saveProvisionRecords(_ data: Data) -> Bool {
        defaults.set(data, forKey: Keys.provisionRecords)
        return defaults.data(forKey: Keys.provisionRecords) == data
    }
}
