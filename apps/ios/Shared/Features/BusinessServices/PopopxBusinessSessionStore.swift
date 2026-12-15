//
//  PopopxBusinessSessionStore.swift
//  POPOPX (iOS)
//
//  What this device remembers about business services: the connected merchants with their pairwise
//  connection ids and granted scopes, the cached order/progress rows, and the decision lock that stops a
//  quote from being answered twice.
//
//  Storage: its own Keychain service (`popopx.business`, `kSecAttrAccessibleWhenUnlockedThisDeviceOnly`),
//  one JSON blob per domain. Deliberately its own helper, not an `PopopxEcoKeychain` account and not a
//  `PopopxCommerceKeychainSlot` case: those two carry different accessibility policies, and an item's
//  accessibility can only be chosen at add time. The chat core still owns the actual E2EE session state —
//  this store never holds message keys, only the identifiers needed to find the connection and to tell
//  the merchant what was revoked.
//
//  The store is a thin read-modify-write layer over the Keychain on purpose: the router and the page may
//  hold separate instances (tests do), and a stale in-memory cache would make "revoke" and "list" tell
//  different stories. A failed write returns false and the caller surfaces it — the same contract the eco
//  keychain documents, for the same reason.
//

import Foundation

/// One connected merchant: the join-time facts and, once the chat core has resolved the invite, the local
/// contact id that carries the pairwise connection.
struct PopopxBusinessSession: Codable, Hashable, Identifiable, Sendable {
    var serviceId: String
    /// Minted by this device at join time; the merchant suite echoes it in every card's merchant block
    /// conversation and again in the revocation receipt.
    var pairwiseConnectionID: String
    var displayName: String
    var operatorRaw: String
    /// The Ed25519 key fingerprint pinned from the join link. Cards are verified against this value only —
    /// never against a key a later card claims for itself.
    var fingerprint: String
    var scopes: [String]
    var connectedAtMs: Int64
    var contactId: Int64?
    /// The `bcs_…` session token the gateway minted at redeem time. `nil` for legacy SMP joins, which
    /// never had one. Optional in both directions: older blobs decode without it, and a Keychain written
    /// by this build stays readable by the previous one.
    var sessionToken: String? = nil
    /// The gateway base URL the redeem was sent to. `nil` for legacy joins.
    var gateway: String? = nil
    /// The merchant's pinned Ed25519 public key (unpadded base64url of 32 bytes), learned at redeem time.
    var servicePublicKey: String? = nil
    /// Identity-card facts shown on the service desk.
    var descriptionText: String? = nil
    var industry: String? = nil
    var certificationStatus: String? = nil
    /// Public preview trust level (`self_hosted`, `official`, …), never trusted for card verification.
    var trustLevel: String? = nil

    var id: String { serviceId }

    var merchantOperator: PopopxBusinessOperator? { PopopxBusinessOperator(rawValue: operatorRaw) }

    private enum CodingKeys: String, CodingKey {
        case serviceId
        case pairwiseConnectionID = "pairwise_connection_id"
        case sessionToken = "session_token"
        case displayName, operatorRaw, fingerprint, scopes, connectedAtMs, contactId, gateway
        case servicePublicKey, descriptionText, industry, certificationStatus, trustLevel
    }
}

/// The Keychain of the business module. Same two-branch write and the same device-only access-group gate as
/// `PopopxEcoKeychain`, which itself mirrors `PopopxCommerceKeychain.write`.
enum PopopxBusinessKeychain {
    static let service = "popopx.business"

    private static var accessGroup: String? { PopopxCommerceKeychain.accessGroup }

    static let sessionsAccount = "sessions.v1"
    static let ordersAccount = "orders.v1"
    static let decisionsAccount = "decisions.v1"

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

/// The store itself. Every mutator returns whether the change reached the Keychain; the session survives in
/// memory for the current process either way, so a Keychain hiccup degrades durability, never the UI.
@MainActor
final class PopopxBusinessSessionStore {
    static let shared = PopopxBusinessSessionStore()

    // MARK: Sessions

    func sessions() -> [PopopxBusinessSession] {
        loadSessions().sorted { $0.connectedAtMs > $1.connectedAtMs }
    }

    func session(serviceId: String) -> PopopxBusinessSession? {
        loadSessions().first { $0.serviceId == serviceId }
    }

    func session(contactId: Int64) -> PopopxBusinessSession? {
        loadSessions().first { $0.contactId == contactId }
    }

    @discardableResult
    func upsert(_ session: PopopxBusinessSession) -> Bool {
        var all = loadSessions()
        all.removeAll { $0.serviceId == session.serviceId }
        all.append(session)
        return saveSessions(all)
    }

    @discardableResult
    func bindContact(contactId: Int64, serviceId: String) -> Bool {
        var all = loadSessions()
        guard let index = all.firstIndex(where: { $0.serviceId == serviceId }) else { return false }
        all[index].contactId = contactId
        return saveSessions(all)
    }

    /// One-tap revoke, local half: the session record and every cached order of that merchant go first, in
    /// one write each, before anything is sent anywhere. The caller receives the removed session so it can
    /// still address the revocation receipt — the chat core's connection is torn down after that send.
    @discardableResult
    func revoke(serviceId: String) -> PopopxBusinessSession? {
        var all = loadSessions()
        guard let index = all.firstIndex(where: { $0.serviceId == serviceId }) else { return nil }
        let removed = all.remove(at: index)
        saveSessions(all)
        removeOrders(serviceId: serviceId)
        clearDecisions()
        return removed
    }

    func clearSessions() {
        PopopxBusinessKeychain.remove(PopopxBusinessKeychain.sessionsAccount)
    }

    // MARK: Orders cache

    func orders() -> [PopopxBusinessOrderRecord] {
        loadOrders().sorted { $0.updatedAtMs > $1.updatedAtMs }
    }

    func orders(serviceId: String) -> [PopopxBusinessOrderRecord] {
        orders().filter { $0.serviceId == serviceId }
    }

    /// Newest-first, capped at `maximumCachedOrders`; the cap is applied after sorting so a burst of old
    /// cards cannot evict the newest rows.
    @discardableResult
    func upsertOrder(_ record: PopopxBusinessOrderRecord) -> Bool {
        var all = loadOrders()
        all.removeAll { $0.id == record.id }
        all.append(record)
        all = Array(all.sorted { $0.updatedAtMs > $1.updatedAtMs }.prefix(PopopxBusinessLimits.maximumCachedOrders))
        return saveOrders(all)
    }

    @discardableResult
    func removeOrders(serviceId: String) -> Bool {
        let kept = loadOrders().filter { $0.serviceId != serviceId }
        return saveOrders(kept)
    }

    func clearOrders() {
        PopopxBusinessKeychain.remove(PopopxBusinessKeychain.ordersAccount)
    }

    // MARK: Decision lock

    /// Claims the single answer allowed for a card id (`<type>:<action>`). False means "already answered" —
    /// the buttons must render disabled, not send a second confirmation to the merchant.
    @discardableResult
    func claimDecision(cardId: String, decision: String) -> Bool {
        var all = loadDecisions()
        guard all[cardId] == nil else { return false }
        all[cardId] = decision
        // Insertion order is lost in a dictionary; key on recency by re-encoding as pairs.
        if all.count > 400 {
            let bounded = all.sorted { $0.key < $1.key }.prefix(400)
            all = Dictionary(uniqueKeysWithValues: bounded.map { ($0.key, $0.value) })
        }
        persistDecisions(all)
        return true
    }

    func decision(cardId: String) -> String? {
        loadDecisions()[cardId]
    }

    /// Releases a claim whose send failed, so the user's one answer is still theirs to give.
    func releaseDecision(cardId: String) {
        var all = loadDecisions()
        guard all.removeValue(forKey: cardId) != nil else { return }
        persistDecisions(all)
    }

    /// Decisions are keyed by card id and card ids carry no service id, so a service-scoped clear cannot
    /// exist; clearing all is the honest behaviour, and the revoke path wants exactly that.
    func clearDecisions() {
        persistDecisions([:])
    }

    func clearAll() {
        clearSessions()
        clearOrders()
        persistDecisions([:])
    }

    // MARK: Persistence

    private func loadSessions() -> [PopopxBusinessSession] {
        guard let data = PopopxBusinessKeychain.read(PopopxBusinessKeychain.sessionsAccount) else { return [] }
        return (try? JSONDecoder().decode([PopopxBusinessSession].self, from: data)) ?? []
    }

    @discardableResult
    private func saveSessions(_ sessions: [PopopxBusinessSession]) -> Bool {
        guard let data = try? JSONEncoder().encode(sessions) else { return false }
        return PopopxBusinessKeychain.write(data, account: PopopxBusinessKeychain.sessionsAccount)
    }

    private func loadOrders() -> [PopopxBusinessOrderRecord] {
        guard let data = PopopxBusinessKeychain.read(PopopxBusinessKeychain.ordersAccount) else { return [] }
        return (try? JSONDecoder().decode([PopopxBusinessOrderRecord].self, from: data)) ?? []
    }

    @discardableResult
    private func saveOrders(_ orders: [PopopxBusinessOrderRecord]) -> Bool {
        guard let data = try? JSONEncoder().encode(orders) else { return false }
        return PopopxBusinessKeychain.write(data, account: PopopxBusinessKeychain.ordersAccount)
    }

    private func loadDecisions() -> [String: String] {
        guard let data = PopopxBusinessKeychain.read(PopopxBusinessKeychain.decisionsAccount) else { return [:] }
        return (try? JSONDecoder().decode([String: String].self, from: data)) ?? [:]
    }

    private func persistDecisions(_ decisions: [String: String]) {
        guard let data = try? JSONEncoder().encode(decisions) else { return }
        PopopxBusinessKeychain.write(data, account: PopopxBusinessKeychain.decisionsAccount)
    }
}
