//
//  PopopxPECSDeviceStore.swift
//  POPOPX (iOS)
//
//  What the phone keeps after it authorizes an embedded device: the device
//  record, the signed grant it handed out, and the revocation state (CRL epoch
//  plus entries) it has signed so far. Three separations, the same ones the
//  DeviceSync store makes:
//
//  - records and CRL state are bookkeeping — UserDefaults JSON, no secrets;
//    the grant token is a public signed statement, so it may sit there too;
//  - the owner Ed25519 seed lives only in the Keychain (`popopx.pecs`);
//  - the CRL epoch only ever moves forward: revoking bumps it, and a grant
//    always carries the epoch that was current when it was signed.
//

import CryptoKit
import Foundation

// MARK: - Validity

/// The four validity periods the authorization sheet offers. `permanent`
/// rides the grant as `expires_at: null` (the schema's "no expiry").
enum PopopxPECSValidity: String, CaseIterable, Identifiable, Sendable {
    case sevenDays
    case thirtyDays
    case oneYear
    case permanent

    var id: String { rawValue }

    func expiry(from issuedAt: Date) -> Date? {
        switch self {
        case .sevenDays: return issuedAt.addingTimeInterval(7 * 24 * 60 * 60)
        case .thirtyDays: return issuedAt.addingTimeInterval(30 * 24 * 60 * 60)
        case .oneYear: return issuedAt.addingTimeInterval(365 * 24 * 60 * 60)
        case .permanent: return nil
        }
    }
}

// MARK: - Record

struct PopopxPECSDevice: Codable, Identifiable, Equatable {
    enum Status: String, Codable, Sendable {
        case authorized
        case revoked
    }

    var deviceID: String
    var name: String
    var chip: String
    var publicKeyB64URL: String
    var x25519KeyB64URL: String?
    var transports: [String]
    var lanAddress: String?
    var lanPort: Int?
    var addedAtMs: Int64
    var status: Status
    var scopes: [String]
    var issuedAtISO: String?
    var expiresAtISO: String?
    var crlEpoch: Int?
    var grantToken: String?
    var grantCompact: String?
    var revokedAtMs: Int64?
    var crlToken: String?
    var crlCompact: String?

    var id: String { deviceID }

    var publicKey: Data? { Data(popopxBase64URL: publicKeyB64URL) }

    var expiresAt: Date? {
        guard let expiresAtISO else { return nil }
        return PopopxPECSClock.date(fromISO: expiresAtISO)
    }

    var issuedAt: Date? {
        guard let issuedAtISO else { return nil }
        return PopopxPECSClock.date(fromISO: issuedAtISO)
    }

    var endpoint: String? {
        guard let lanAddress, let lanPort else { return nil }
        return "\(lanAddress):\(lanPort)"
    }
}

// MARK: - Store

@MainActor
final class PopopxPECSDeviceStore: ObservableObject {
    static let shared = PopopxPECSDeviceStore()

    private static let devicesKey = "popopx.pecs.devices.v1"
    private static let crlKey = "popopx.pecs.crl.v1"

    @Published private(set) var devices: [PopopxPECSDevice] = []
    /// Starts at 1; every revocation bumps it by exactly one.
    @Published private(set) var crlEpoch = 1
    @Published private(set) var crlEntries: [PopopxPECSCRL.Entry] = []

    enum StoreError: LocalizedError {
        case ownerKeyUnavailable
        case signingFailed
        case noScopes
        case deviceNotFound

        var errorDescription: String? {
            switch self {
            case .ownerKeyUnavailable:
                return NSLocalizedString("Secure storage is unavailable, so the grant cannot be signed.", comment: "PECS store: keychain unavailable")
            case .signingFailed:
                return NSLocalizedString("Signing failed. Try again.", comment: "PECS store: signing failed")
            case .noScopes:
                return NSLocalizedString("Choose at least one permission.", comment: "PECS store: no scopes")
            case .deviceNotFound:
                return NSLocalizedString("The device record could not be found.", comment: "PECS store: missing device")
            }
        }
    }

    private init() { load() }

    var authorizedCount: Int {
        devices.filter { $0.status == .authorized }.count
    }

    func device(id: String) -> PopopxPECSDevice? {
        devices.first { $0.deviceID == id }
    }

    // MARK: Authorize

    /// Signs a `POPOPX_AUTHORIZATION` for the scanned request and persists the
    /// device. Returns the record and the copyable pretty-JSON token.
    @discardableResult
    func authorize(
        _ request: PopopxPECSPairRequest,
        name: String,
        scopes: [String],
        validity: PopopxPECSValidity,
        now: Date = Date()
    ) throws -> (device: PopopxPECSDevice, token: String) {
        let orderedScopes = PopopxPECS.allScopes.filter(scopes.contains)
        guard !orderedScopes.isEmpty else { throw StoreError.noScopes }
        let owner = PopopxPECSOwnerIdentity.loadOrMake()
        // A Keychain the process cannot write must not mint a throwaway key:
        // last round's grants would stop verifying at the next launch.
        guard PopopxPECSKeychain.read(PopopxPECSKeychain.ownerSeedAccount) != nil else {
            throw StoreError.ownerKeyUnavailable
        }

        let grant = PopopxPECSGrant(
            issuer: owner.issuer,
            subject: "popx:device:\(request.deviceID)",
            devicePublicKey: "ed25519:" + request.publicKeyBase64URL,
            scopes: orderedScopes,
            transports: request.transports.isEmpty ? ["wifi", "ble"] : request.transports,
            issuedAt: now,
            expiresAt: validity.expiry(from: now),
            crlEpoch: crlEpoch,
            nonce: request.nonce
        )
        guard let signature = owner.sign(grant.canonicalBody()) else { throw StoreError.signingFailed }

        let record = PopopxPECSDevice(
            deviceID: request.deviceID,
            name: name,
            chip: request.chip ?? "",
            publicKeyB64URL: request.publicKeyBase64URL,
            x25519KeyB64URL: request.x25519Key?.popopxBase64URL,
            transports: request.transports,
            lanAddress: request.lanAddress,
            lanPort: request.lanPort,
            addedAtMs: existingRecord(for: request.deviceID)?.addedAtMs
                ?? Int64(now.timeIntervalSince1970 * 1000),
            status: .authorized,
            scopes: orderedScopes,
            issuedAtISO: PopopxPECSClock.iso(now),
            expiresAtISO: grant.expiresAt.map { PopopxPECSClock.iso($0) },
            crlEpoch: crlEpoch,
            grantToken: grant.token(signature: signature),
            grantCompact: grant.compactToken(signature: signature),
            revokedAtMs: nil,
            crlToken: nil,
            crlCompact: nil
        )
        upsert(record)
        return (record, record.grantToken ?? "")
    }

    // MARK: Revoke

    /// Appends a CRL entry for the device, bumps the epoch, signs the CRL with
    /// the owner key and marks the record revoked. Returns the copyable
    /// envelope token.
    @discardableResult
    func revoke(deviceID: String, now: Date = Date()) throws -> String {
        guard let index = devices.firstIndex(where: { $0.deviceID == deviceID }),
              devices[index].status == .authorized,
              let publicKey = devices[index].publicKey
        else { throw StoreError.deviceNotFound }

        let owner = PopopxPECSOwnerIdentity.loadOrMake()
        let epoch = crlEpoch + 1
        let entry = PopopxPECSCRL.Entry(
            deviceID: deviceID,
            keySHA256: Data(SHA256.hash(data: publicKey)).popopxPECSHex,
            revokedAtISO: PopopxPECSClock.iso(now),
            reason: "revoked-by-owner"
        )
        let entries = crlEntries + [entry]
        let body = PopopxPECSCRL.Body(epoch: epoch, issuedAt: now, entries: entries)
        guard let signature = owner.sign(body.canonical()) else { throw StoreError.signingFailed }
        guard PopopxPECSCRL.verify(signature: signature, body: body, ownerPublicKey: owner.publicKey) else {
            throw StoreError.signingFailed
        }
        let token = PopopxPECSCRL.token(body: body, ownerPublicKey: owner.publicKey, signature: signature)
        let compact = PopopxPECSCRL.compactToken(body: body, ownerPublicKey: owner.publicKey, signature: signature)

        crlEpoch = epoch
        crlEntries = entries
        devices[index].status = .revoked
        devices[index].revokedAtMs = Int64(now.timeIntervalSince1970 * 1000)
        devices[index].crlToken = token
        devices[index].crlCompact = compact
        devices[index].crlEpoch = epoch
        persist()
        return token
    }

    // MARK: Private

    private func existingRecord(for deviceID: String) -> PopopxPECSDevice? {
        devices.first { $0.deviceID == deviceID }
    }

    private func upsert(_ record: PopopxPECSDevice) {
        if let index = devices.firstIndex(where: { $0.deviceID == record.deviceID }) {
            devices[index] = record
        } else {
            devices.append(record)
        }
        persist()
    }

    private struct StoredCRL: Codable {
        var epoch: Int
        var entries: [PopopxPECSCRL.Entry]
    }

    private func load() {
        if let data = UserDefaults.standard.data(forKey: Self.devicesKey),
           let stored = try? JSONDecoder().decode([PopopxPECSDevice].self, from: data) {
            devices = stored.sorted { $0.addedAtMs < $1.addedAtMs }
        }
        if let data = UserDefaults.standard.data(forKey: Self.crlKey),
           let stored = try? JSONDecoder().decode(StoredCRL.self, from: data) {
            crlEpoch = max(1, stored.epoch)
            crlEntries = stored.entries
        }
    }

    private func persist() {
        if let data = try? JSONEncoder().encode(devices) {
            UserDefaults.standard.set(data, forKey: Self.devicesKey)
        }
        if let data = try? JSONEncoder().encode(StoredCRL(epoch: crlEpoch, entries: crlEntries)) {
            UserDefaults.standard.set(data, forKey: Self.crlKey)
        }
    }
}
