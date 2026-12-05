//
//  PopopxDeviceSyncStore.swift
//  POPOPX (iOS)
//
//  What a completed link leaves on this phone, and the counters「已关联设备」shows. Two pieces of
//  state, deliberately separated the same way the Mac and Android ports separate them:
//
//  - the link record (device id, name, LAN endpoint, linked time, sync-history choice and the
//    user's local note) lives in UserDefaults as JSON — it is bookkeeping, not a secret;
//  - the one-time pairing token lives in the Keychain: it keys every history snapshot and
//    authenticates a later `PPX-REVOKE`, and it must never sit in a plist that a backup could
//    carry. The token never appears in any log line.
//
//  v1 pairs one phone with one Mac, so a single record is the whole state — exactly the Android
//  `PopopxLinkedDeviceStore`.
//

import Foundation
import Security

// MARK: - Record

struct PopopxLinkedDesktop: Equatable {
    let deviceId: String?
    let macName: String?
    let lanAddress: String
    let handshakePort: Int
    let syncPort: Int
    let linkedAtMs: Int64
    let syncHistory: Bool
    /// The user's own note for this desktop ("Office Mac"), set on the authorize card.
    let localNote: String

    var displayName: String {
        let note = localNote.trimmingCharacters(in: .whitespacesAndNewlines)
        if !note.isEmpty { return note }
        if let macName, !macName.isEmpty { return macName }
        if let deviceId, !deviceId.isEmpty { return deviceId }
        return "POPOPX Mac"
    }

    var endpoint: String { "\(lanAddress):\(syncPort)" }
}

// MARK: - Keychain

enum PopopxSyncKeychain {
    static let service = "popopx.sync"
    /// The single pairing token of the one v1 link.
    static let tokenAccount = "linked.token"

    private static var accessGroup: String? { PopopxCommerceKeychain.accessGroup }

    static func read(_ account: String) -> Data? {
        var query = lookupQuery(account)
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess, let data = result as? Data else { return nil }
        return data
    }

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

// MARK: - Link record

enum PopopxLinkedDeviceStore {
    private static let defaultsKey = "popopx.sync.linked.v1"

    static var record: PopopxLinkedDesktop? {
        guard let data = UserDefaults.standard.data(forKey: defaultsKey),
              let stored = try? JSONDecoder().decode(StoredRecord.self, from: data)
        else { return nil }
        return stored.record
    }

    static var token: String? {
        PopopxSyncKeychain.read(PopopxSyncKeychain.tokenAccount).flatMap { String(data: $0, encoding: .utf8) }
    }

    /// Saves the link; the token goes to the Keychain and the record to UserDefaults. Both writes
    /// must land — a half-saved link would leave snapshots unkeyable after a restart.
    @discardableResult
    static func save(_ linked: PopopxLinkedDesktop, token: String) -> Bool {
        guard PopopxSyncKeychain.write(Data(token.utf8), account: PopopxSyncKeychain.tokenAccount),
              let data = try? JSONEncoder().encode(StoredRecord(record: linked))
        else { return false }
        UserDefaults.standard.set(data, forKey: defaultsKey)
        return true
    }

    static func clear() {
        PopopxSyncKeychain.remove(PopopxSyncKeychain.tokenAccount)
        UserDefaults.standard.removeObject(forKey: defaultsKey)
    }

    /// JSON shape only exists so the record can be decoded with `try?` in one step.
    private struct StoredRecord: Codable {
        let deviceId: String?
        let macName: String?
        let lanAddress: String
        let handshakePort: Int
        let syncPort: Int
        let linkedAtMs: Int64
        let syncHistory: Bool
        let localNote: String

        init(record: PopopxLinkedDesktop) {
            deviceId = record.deviceId
            macName = record.macName
            lanAddress = record.lanAddress
            handshakePort = record.handshakePort
            syncPort = record.syncPort
            linkedAtMs = record.linkedAtMs
            syncHistory = record.syncHistory
            localNote = record.localNote
        }

        var record: PopopxLinkedDesktop {
            PopopxLinkedDesktop(
                deviceId: deviceId, macName: macName, lanAddress: lanAddress,
                handshakePort: handshakePort, syncPort: syncPort, linkedAtMs: linkedAtMs,
                syncHistory: syncHistory, localNote: localNote
            )
        }
    }
}

// MARK: - Journal

/// Counters shown in「已关联设备」. Persisted so the page stays honest across restarts.
@MainActor
final class PopopxSyncJournal: ObservableObject {
    static let shared = PopopxSyncJournal()

    private static let defaultsKey = "popopx.sync.journal.v1"

    @Published private(set) var envelopesOut = 0
    @Published private(set) var envelopesIn = 0
    @Published private(set) var rosterRowsOut = 0
    @Published private(set) var messagesOut = 0
    @Published private(set) var receiptsOut = 0
    @Published private(set) var recallsOut = 0
    @Published private(set) var historyMessagesOut = 0
    @Published private(set) var remoteRosterRows = 0
    @Published private(set) var lastAtMs: Int64 = 0
    @Published private(set) var lastNote = ""

    private init() { load() }

    func sent(_ note: String) {
        envelopesOut += 1
        lastAtMs = Int64(Date().timeIntervalSince1970 * 1000)
        lastNote = note
        save()
    }

    func received() { envelopesIn += 1; save() }
    func bumpRosterOut() { rosterRowsOut += 1; save() }
    func bumpMessageOut() { messagesOut += 1; save() }
    func bumpReceiptOut() { receiptsOut += 1; save() }
    func bumpRecallOut() { recallsOut += 1; save() }
    func bumpHistoryOut(_ n: Int) { historyMessagesOut += n; save() }
    func bumpRemoteRoster(_ n: Int = 1) { remoteRosterRows += n; save() }

    func note(_ text: String) {
        lastAtMs = Int64(Date().timeIntervalSince1970 * 1000)
        lastNote = text
        save()
    }

    func reset() {
        envelopesOut = 0
        envelopesIn = 0
        rosterRowsOut = 0
        messagesOut = 0
        receiptsOut = 0
        recallsOut = 0
        historyMessagesOut = 0
        remoteRosterRows = 0
        lastAtMs = 0
        lastNote = ""
        save()
    }

    private struct Stored: Codable {
        var envelopesOut = 0
        var envelopesIn = 0
        var rosterRowsOut = 0
        var messagesOut = 0
        var receiptsOut = 0
        var recallsOut = 0
        var historyMessagesOut = 0
        var remoteRosterRows = 0
        var lastAtMs: Int64 = 0
        var lastNote = ""
    }

    private func load() {
        guard let data = UserDefaults.standard.data(forKey: Self.defaultsKey),
              let stored = try? JSONDecoder().decode(Stored.self, from: data) else { return }
        envelopesOut = stored.envelopesOut
        envelopesIn = stored.envelopesIn
        rosterRowsOut = stored.rosterRowsOut
        messagesOut = stored.messagesOut
        receiptsOut = stored.receiptsOut
        recallsOut = stored.recallsOut
        historyMessagesOut = stored.historyMessagesOut
        remoteRosterRows = stored.remoteRosterRows
        lastAtMs = stored.lastAtMs
        lastNote = stored.lastNote
    }

    private func save() {
        let stored = Stored(
            envelopesOut: envelopesOut, envelopesIn: envelopesIn, rosterRowsOut: rosterRowsOut,
            messagesOut: messagesOut, receiptsOut: receiptsOut, recallsOut: recallsOut,
            historyMessagesOut: historyMessagesOut, remoteRosterRows: remoteRosterRows,
            lastAtMs: lastAtMs, lastNote: lastNote
        )
        if let data = try? JSONEncoder().encode(stored) {
            UserDefaults.standard.set(data, forKey: Self.defaultsKey)
        }
    }
}
