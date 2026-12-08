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

// MARK: - Replay ring

/// The responder-side twin of the embedded SDK's consumed-challenge ring
/// (`PECS_PAIR_REPLAY_SLOTS` = 4): the last four `(pairing_id,
/// offer_nonce_hash)` pairs this phone has signed against. A captured offer
/// that arrives twice — including after an app relaunch — is refused before a
/// second grant can exist. Either digest matching counts as the same offer,
/// exactly like `pair_used_contains()` in `core/pairing.c`.
struct PopopxPECSReplayRing: Codable, Equatable {
    static let capacity = 4

    struct Entry: Codable, Equatable {
        let pairingIDHex: String
        let offerNonceHashHex: String
    }

    private(set) var entries: [Entry] = []

    func contains(_ binding: PopopxPECSChallengeBinding) -> Bool {
        entries.contains {
            $0.pairingIDHex == binding.pairingIDHex || $0.offerNonceHashHex == binding.offerNonceHashHex
        }
    }

    mutating func consume(_ binding: PopopxPECSChallengeBinding) {
        entries.append(Entry(pairingIDHex: binding.pairingIDHex, offerNonceHashHex: binding.offerNonceHashHex))
        if entries.count > Self.capacity {
            entries.removeFirst(entries.count - Self.capacity)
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
    /// PECS v1.2.1: the challenge digests the issuing grant carries (absent on
    /// records authorized before the binding existed).
    var pairingIDHex: String?
    var offerNonceHashHex: String?
    /// CoreBluetooth `CBPeripheral.identifier` of the hardware this record was
    /// paired with over BLE; the detail page's direct channel reconnects by it.
    var blePeripheralID: String?
    /// Serial inside the binary 'PC' credential minted for this device.
    /// Absent on records authorized before the binary form existed; it is
    /// assigned lazily on the first binary push and persisted here, so the
    /// serial a CRL entry revokes is the serial the credential carried.
    var credentialSerial: UInt64?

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
    private static let replayRingKey = "popopx.pecs.pairUsed.v1"

    @Published private(set) var devices: [PopopxPECSDevice] = []
    /// Starts at 1; every revocation bumps it by exactly one.
    @Published private(set) var crlEpoch = 1
    @Published private(set) var crlEntries: [PopopxPECSCRL.Entry] = []
    private var replayRing = PopopxPECSReplayRing()

    enum StoreError: LocalizedError {
        case ownerKeyUnavailable
        case signingFailed
        case noScopes
        case deviceNotFound
        case replay
        case noRevokedDevices
        case tooManyRevocations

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
            case .replay:
                return NSLocalizedString("This pairing code was already used. Generate a fresh code on the device.", comment: "PECS store: replayed challenge")
            case .noRevokedDevices:
                return NSLocalizedString("There are no revoked devices to put on a list.", comment: "PECS store: empty revocation list")
            case .tooManyRevocations:
                return NSLocalizedString("The revocation list holds at most sixteen devices.", comment: "PECS store: revocation list overflow")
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
    ///
    /// A request carrying the v1.2.1 16-byte challenge is one-shot: the two
    /// digests join the signed body and the ring refuses a second grant for
    /// the same offer (`StoreError.replay`).
    @discardableResult
    func authorize(
        _ request: PopopxPECSPairRequest,
        name: String,
        scopes: [String],
        validity: PopopxPECSValidity,
        blePeripheralID: String? = nil,
        now: Date = Date()
    ) throws -> (device: PopopxPECSDevice, token: String) {
        let orderedScopes = PopopxPECS.allScopes.filter(scopes.contains)
        guard !orderedScopes.isEmpty else { throw StoreError.noScopes }
        // Intake already gates the key (PairRequest parsing); this is the
        // persistence boundary's own check so no state can be written for an
        // identity the shared core rejects.
        guard PopopxPECSIdentityGate.isEligible(request.publicKey) else {
            throw PopopxPECSIneligibleIdentityError()
        }
        guard let owner = PopopxPECSOwnerIdentity.loadOrMake() else {
            throw StoreError.ownerKeyUnavailable
        }
        // A Keychain the process cannot write must not mint a throwaway key:
        // last round's grants would stop verifying at the next launch.
        guard PopopxPECSKeychain.read(PopopxPECSKeychain.ownerSeedAccount) != nil else {
            throw StoreError.ownerKeyUnavailable
        }

        let binding = request.challengeBinding
        if let binding, replayRing.contains(binding) {
            throw StoreError.replay
        }

        var grant = PopopxPECSGrant(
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
        grant.binding = binding
        guard let signature = owner.sign(grant.canonicalBody()) else { throw StoreError.signingFailed }

        if let binding {
            replayRing.consume(binding)
        }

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
            crlCompact: nil,
            pairingIDHex: binding?.pairingIDHex,
            offerNonceHashHex: binding?.offerNonceHashHex,
            blePeripheralID: blePeripheralID ?? existingRecord(for: request.deviceID)?.blePeripheralID,
            credentialSerial: existingRecord(for: request.deviceID)?.credentialSerial ?? Self.freshSerial()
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

        guard let owner = PopopxPECSOwnerIdentity.loadOrMake() else {
            throw StoreError.ownerKeyUnavailable
        }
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

    // MARK: Binary provisioning artifacts

    /// The canonical binary 'PC' credential for the Auth characteristic: one
    /// complete wire message, issuer-signed by the owner key. Serial policy
    /// matches the Android client: a random non-zero u63 persisted with the
    /// record so later CRL entries revoke exactly this serial.
    func binaryCredential(for deviceID: String) throws -> Data {
        guard let index = devices.firstIndex(where: { $0.deviceID == deviceID }),
              let subject = devices[index].publicKey
        else { throw StoreError.deviceNotFound }
        guard let owner = PopopxPECSOwnerIdentity.loadOrMake() else {
            throw StoreError.ownerKeyUnavailable
        }
        guard PopopxPECSKeychain.read(PopopxPECSKeychain.ownerSeedAccount) != nil else {
            throw StoreError.ownerKeyUnavailable
        }
        if devices[index].credentialSerial == nil {
            devices[index].credentialSerial = Self.freshSerial()
            persist()
        }
        let serial = devices[index].credentialSerial ?? Self.freshSerial()
        let notAfter = devices[index].expiresAt.map {
            Int64($0.timeIntervalSince1970.rounded(.down))
        } ?? 0
        guard let data = PopopxPECSBinaryCredential.issue(
            issuer: owner,
            subjectPublicKey: subject,
            capabilities: PopopxPECSBinaryCaps.capabilities(forScopes: devices[index].scopes),
            serial: serial,
            notBefore: 0,
            notAfter: notAfter,
            label: Data("device".utf8)
        ) else { throw StoreError.signingFailed }
        return data
    }

    /// The canonical binary 'PR' revocation list carrying every revoked
    /// device, ordered by device id the way the Android client orders entries.
    /// Pre-binary records without a persisted serial revoke as the serial-0
    /// wildcard for their subject.
    func binaryRevocationList(now: Date = Date()) throws -> Data {
        guard let owner = PopopxPECSOwnerIdentity.loadOrMake() else {
            throw StoreError.ownerKeyUnavailable
        }
        guard PopopxPECSKeychain.read(PopopxPECSKeychain.ownerSeedAccount) != nil else {
            throw StoreError.ownerKeyUnavailable
        }
        let revoked = devices.filter { $0.status == .revoked }
            .sorted { $0.deviceID < $1.deviceID }
        guard !revoked.isEmpty else { throw StoreError.noRevokedDevices }
        guard revoked.count <= PopopxPECSBinaryCRL.maxEntries else {
            throw StoreError.tooManyRevocations
        }
        var entries: [PopopxPECSBinaryCRL.Entry] = []
        entries.reserveCapacity(revoked.count)
        for record in revoked {
            guard let key = record.publicKey else { throw StoreError.deviceNotFound }
            entries.append(.init(subject: key, serial: record.credentialSerial ?? 0))
        }
        guard let data = PopopxPECSBinaryCRL.sign(
            issuer: owner,
            epoch: UInt32(crlEpoch),
            issuedAt: Int64(now.timeIntervalSince1970.rounded(.down)),
            ttl: 0,
            entries: entries
        ) else { throw StoreError.signingFailed }
        return data
    }

    static func freshSerial() -> UInt64 {
        var serial: UInt64 = 0
        while serial == 0 {
            serial = UInt64.random(in: 1...(UInt64.max >> 1))
        }
        return serial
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
        if let data = UserDefaults.standard.data(forKey: Self.replayRingKey),
           let stored = try? JSONDecoder().decode(PopopxPECSReplayRing.self, from: data) {
            replayRing = stored
        }
    }

    private func persist() {
        if let data = try? JSONEncoder().encode(devices) {
            UserDefaults.standard.set(data, forKey: Self.devicesKey)
        }
        if let data = try? JSONEncoder().encode(StoredCRL(epoch: crlEpoch, entries: crlEntries)) {
            UserDefaults.standard.set(data, forKey: Self.crlKey)
        }
        if let data = try? JSONEncoder().encode(replayRing) {
            UserDefaults.standard.set(data, forKey: Self.replayRingKey)
        }
    }
}
