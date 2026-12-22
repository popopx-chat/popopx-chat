//
//  PopopxBlindRelayProduction.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Production seam for the three-way stranger blind relay. The anonymous SMP transport used to be a
//  fail-closed placeholder, so a bridge holding an island's `PPXREV1:` carrier had no queue writer to
//  put it on. This file supplies the missing half without growing a second connection path: the host
//  (the app) reuses its ordinary high-level connect/send/delete APIs silently, while this layer only
//  keeps the hidden-route bookkeeping that tells every list, badge and notification gate to keep the
//  temporary contact out of sight and to sweep it the moment the delivery settles.
//

import CryptoKit
import Foundation

/// Derives the connectable invitation/address link a bridge may open for a stranger's delivery header.
public enum PopopxBlindRelayLinkDeriver {
    public static func connectableLink(for header: PopopxMeshSMPDeliveryHeader) -> String? {
        guard header.isValid else { return nil }
        let link = header.recipientKey.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !link.isEmpty,
              link.utf8.count <= PopopxMeshBridgeLimits.maxHeaderFieldBytes
        else { return nil }
        if PopopxMeshBridgeHeaderBuilder.smpRelayAddress(fromContactLink: link) != nil { return link }
        if PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(fromContactLink: link) != nil { return link }
        return nil
    }
}

/// Turns a freshly minted one-time invitation link into the return header an island's grant carries.
/// The link rides as both the recipient key and the queue id: `PopopxMeshBlindRelayBridge.resolveQueueId`
/// then hands the same string back to `replyBeacon.queueId`, and the reply header's recipient key is
/// the link the island would have to open.
public enum PopopxBlindRelayReturnHeader {
    public static func header(forMintedLink rawLink: String) -> PopopxMeshSMPDeliveryHeader? {
        let link = rawLink.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !link.isEmpty, link.utf8.count <= PopopxMeshReverseLimits.maxFieldBytes else { return nil }
        guard let relay = PopopxMeshBridgeHeaderBuilder.smpRelayAddress(fromContactLink: link)
            ?? PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(fromContactLink: link)
        else { return nil }
        let header = PopopxMeshSMPDeliveryHeader(relayAddress: relay, recipientKey: link, queueID: link)
        return header.isValid ? header : nil
    }
}

/// One hidden temporary route: the link the bridge opened, and the contact/connection the core
/// assigned once the connection came up. Immutable snapshot; the registry owns the live record.
public struct PopopxBlindRelayHiddenRoute: Hashable, Sendable {
    public let routeId: String
    public let link: String
    public let contactId: Int64?
    public let connectionId: Int64?
    public let beaconId: String?
    public let createdAtMs: Int64
    public let expiresAtMs: Int64
    /// The island this route serves: its mesh identity key (hex) and the Curve25519 key its beacon
    /// registration carried. Restoring the beacon table after a relaunch needs both.
    public let islandMeshPublicKeyHex: String?
    public let islandPublicKey: Data?
    /// Uplift carrier message ids forwarded for this island whose bridge receipt has not come back
    /// yet. A restarted bridge rebuilds its ack routing table from this list.
    public let forwardedMessageIds: [String]

    public init(
        routeId: String,
        link: String,
        contactId: Int64? = nil,
        connectionId: Int64? = nil,
        beaconId: String? = nil,
        createdAtMs: Int64,
        expiresAtMs: Int64,
        islandMeshPublicKeyHex: String? = nil,
        islandPublicKey: Data? = nil,
        forwardedMessageIds: [String] = []
    ) {
        self.routeId = routeId
        self.link = link
        self.contactId = contactId
        self.connectionId = connectionId
        self.beaconId = beaconId
        self.createdAtMs = createdAtMs
        self.expiresAtMs = expiresAtMs
        self.islandMeshPublicKeyHex = islandMeshPublicKeyHex
        self.islandPublicKey = islandPublicKey
        self.forwardedMessageIds = forwardedMessageIds
    }
}

/// The visibility ledger for temporary blind-relay routes. Every list, badge and notification gate
/// consults `hides` before a row is shown; the ids stay hidden through late asynchronous events and
/// after the temporary contact is deleted (tombstones), so a stranger bridge never sees a contact or
/// chat appear, not even for the instant between connect and destroy.
public final class PopopxBlindRelayHiddenRoutes: @unchecked Sendable {
    public static let fileName = "blind_relay_hidden_routes.json"
    public static let schemaVersion = 1
    /// The app's one registry, persisted in the mesh directory: a relaunch between a return-link mint
    /// and the anonymous answer that comes back to it must still hide the temporary contact, and the
    /// in-memory ledger alone lost exactly that window.
    public static let shared = PopopxBlindRelayHiddenRoutes(
        storeURL: PopopxMeshPaths.meshDirectory().appendingPathComponent(PopopxBlindRelayHiddenRoutes.fileName)
    )
    /// Concurrent temporary routes; past this the handler refuses rather than evicting a live route.
    public static let maximumActive = 64
    public static let maximumTombstones = 128
    /// A settled id stays hidden for an hour — long enough for every replayed core event to land.
    public static let tombstoneTTLMs: Int64 = 3_600_000
    /// A return-link mint that timed out on the command fence can still surface its pending
    /// connection seconds later; the window marks the span the mint was in flight so that late row
    /// is hidden and swept although no route record ever bound it.
    public static let mintWindowTTLMs: Int64 = 300_000
    public static let mintWindowSlackMs: Int64 = 2_000
    public static let maximumMintWindows = 16

    private let lock = NSLock()
    private let nowProvider: @Sendable () -> Int64
    /// `nil` keeps the registry in memory only (unit tests that do not name a file).
    private let storeURL: URL?

    private struct Record: Codable {
        let routeId: String
        var link: String
        var contactId: Int64?
        var connectionId: Int64?
        var beaconId: String?
        let createdAtMs: Int64
        var expiresAtMs: Int64
        var islandMeshPublicKeyHex: String? = nil
        var islandPublicKeyBase64: String? = nil
        var forwardedMessageIds: [String]? = nil

        var snapshot: PopopxBlindRelayHiddenRoute {
            PopopxBlindRelayHiddenRoute(
                routeId: routeId,
                link: link,
                contactId: contactId,
                connectionId: connectionId,
                beaconId: beaconId,
                createdAtMs: createdAtMs,
                expiresAtMs: expiresAtMs,
                islandMeshPublicKeyHex: islandMeshPublicKeyHex,
                islandPublicKey: islandPublicKeyBase64.flatMap { Data(base64Encoded: $0) },
                forwardedMessageIds: forwardedMessageIds ?? []
            )
        }
    }

    private struct Tombstone: Codable, Equatable {
        var contactId: Int64?
        var connectionId: Int64?
        var retiredAtMs: Int64
    }

    private struct MintWindow: Codable, Equatable {
        var routeId: String
        var startedAtMs: Int64
        var expiresAtMs: Int64
    }

    private struct Stored: Codable {
        var schemaVersion: Int
        var records: [Record]
        var tombstones: [Tombstone]
        var mintWindows: [MintWindow]? = nil
    }

    private var records: [String: Record] = [:]
    private var tombstones: [Tombstone] = []
    private var mintWindows: [MintWindow] = []

    public init(
        storeURL: URL? = nil,
        nowMs: @escaping @Sendable () -> Int64 = { PopopxMeshReverseClock.millis(Date()) }
    ) {
        self.storeURL = storeURL
        self.nowProvider = nowMs
        withLock { loadLocked() }
    }

    // MARK: Registration and binding

    public func register(
        routeId: String,
        link: String,
        connectionId: Int64? = nil,
        beaconId: String? = nil,
        expiresAtMs: Int64
    ) -> PopopxBlindRelayHiddenRoute? {
        let trimmedRoute = routeId.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedLink = link.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedRoute.isEmpty, trimmedRoute.utf8.count <= 128,
              !trimmedLink.isEmpty,
              trimmedLink.utf8.count <= PopopxMeshBridgeLimits.maxHeaderFieldBytes
        else { return nil }
        return withLock {
            let nowMs = nowProvider()
            pruneTombstonesLocked(nowMs: nowMs)
            guard expiresAtMs > nowMs else { return nil }
            if var existing = records[trimmedRoute] {
                existing.link = trimmedLink
                if let connectionId { existing.connectionId = connectionId }
                if let beaconId { existing.beaconId = beaconId }
                existing.expiresAtMs = max(existing.expiresAtMs, expiresAtMs)
                records[trimmedRoute] = existing
                persistLocked()
                return existing.snapshot
            }
            guard records.count < Self.maximumActive else { return nil }
            let record = Record(
                routeId: trimmedRoute,
                link: trimmedLink,
                contactId: nil,
                connectionId: connectionId,
                beaconId: beaconId,
                createdAtMs: nowMs,
                expiresAtMs: expiresAtMs
            )
            records[trimmedRoute] = record
            persistLocked()
            return record.snapshot
        }
    }

    public func bindContact(routeId: String, contactId: Int64) -> Bool {
        withLock {
            guard var record = records[routeId] else { return false }
            if let existing = record.contactId, existing != contactId { return false }
            record.contactId = contactId
            records[routeId] = record
            persistLocked()
            return true
        }
    }

    public func bindConnection(routeId: String, connectionId: Int64) -> Bool {
        withLock {
            guard var record = records[routeId] else { return false }
            if let existing = record.connectionId, existing != connectionId { return false }
            record.connectionId = connectionId
            records[routeId] = record
            persistLocked()
            return true
        }
    }

    public func bindBeacon(routeId: String, beaconId: String, expiresAtMs: Int64) -> Bool {
        let trimmed = beaconId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return false }
        return withLock {
            guard var record = records[routeId] else { return false }
            record.beaconId = trimmed
            record.expiresAtMs = max(record.expiresAtMs, expiresAtMs)
            records[routeId] = record
            persistLocked()
            return true
        }
    }

    /// Binds the island a route serves: its mesh key (hex) and the Curve25519 key its beacon grant
    /// carried. Persisted so a restarted bridge rebuilds the beacon table and its receipt routing.
    public func bindIsland(
        routeId: String,
        islandMeshPublicKeyHex: String,
        islandPublicKey: Data,
        expiresAtMs: Int64
    ) -> Bool {
        guard let canonical = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(islandMeshPublicKeyHex),
              islandPublicKey.count == PopopxMeshIdentity.keyByteCount,
              (try? Curve25519.KeyAgreement.PublicKey(rawRepresentation: islandPublicKey)) != nil
        else { return false }
        return withLock {
            guard var record = records[routeId] else { return false }
            if let existing = record.islandMeshPublicKeyHex, existing != canonical { return false }
            record.islandMeshPublicKeyHex = canonical
            record.islandPublicKeyBase64 = islandPublicKey.base64EncodedString()
            record.expiresAtMs = max(record.expiresAtMs, expiresAtMs)
            records[routeId] = record
            persistLocked()
            return true
        }
    }

    /// Remembers an uplift carrier forwarded for this island so its bridge receipt still resolves after
    /// a process relaunch. Returns false when no live route serves the island.
    @discardableResult
    public func noteForwardedUplift(
        messageId: String,
        islandMeshPublicKeyHex: String,
        maxPerRoute: Int = 64
    ) -> Bool {
        let trimmedId = messageId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedId.isEmpty, trimmedId.utf8.count <= PopopxMeshReverseLimits.maxMessageIdBytes,
              let canonical = PopopxMeshReverseCodec.canonicalMeshPublicKeyHex(islandMeshPublicKeyHex)
        else { return false }
        return withLock {
            let nowMs = nowProvider()
            let candidates = records.values
                .filter { $0.islandMeshPublicKeyHex == canonical && $0.expiresAtMs > nowMs }
                .sorted { ($0.createdAtMs, $0.routeId) > ($1.createdAtMs, $1.routeId) }
            guard var record = candidates.first else { return false }
            var list = record.forwardedMessageIds ?? []
            if list.contains(trimmedId) { return true }
            list.append(trimmedId)
            let cap = max(1, maxPerRoute)
            if list.count > cap { list.removeFirst(list.count - cap) }
            record.forwardedMessageIds = list
            records[record.routeId] = record
            persistLocked()
            return true
        }
    }

    /// Drops a settled uplift id from every route that still carries it.
    @discardableResult
    public func clearForwardedUplift(messageId: String) -> Bool {
        let trimmedId = messageId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedId.isEmpty else { return false }
        return withLock {
            var changed = false
            for (routeId, var record) in records {
                guard var list = record.forwardedMessageIds, list.contains(trimmedId) else { continue }
                list.removeAll { $0 == trimmedId }
                record.forwardedMessageIds = list
                records[routeId] = record
                changed = true
            }
            if changed { persistLocked() }
            return changed
        }
    }

    /// Tombstones an id pair the core created outside any tracked route (a minted pending connection
    /// that surfaced after its mint already failed), keeping it dark until the tombstone TTL runs out.
    @discardableResult
    public func hideConnection(connectionId: Int64, contactId: Int64? = nil) -> Bool {
        guard connectionId > 0 || (contactId ?? 0) > 0 else { return false }
        return withLock {
            let nowMs = nowProvider()
            tombstoneLocked(
                contactId: contactId,
                connectionId: connectionId > 0 ? connectionId : nil,
                nowMs: nowMs
            )
            pruneTombstonesLocked(nowMs: nowMs)
            persistLocked()
            return true
        }
    }

    /// Called from the contact event handlers: a connection bound to a route takes the contact id the
    /// core assigned it. Never steals an id another route already owns; a tombstoned connection still
    /// answers true so a late duplicate event stays hidden.
    public func claimConnection(_ connectionId: Int64, contactId: Int64) -> Bool {
        withLock {
            if let routeId = records.first(where: { $0.value.connectionId == connectionId })?.key,
               var record = records[routeId]
            {
                if record.contactId == nil {
                    record.contactId = contactId
                    records[routeId] = record
                    persistLocked()
                }
                return true
            }
            return tombstones.contains { $0.connectionId == connectionId }
        }
    }

    // MARK: Mint windows

    /// Opens the window a return-link mint is in flight: a pending connection the core surfaces
    /// inside it is a blind-relay residue even when no route record names it. Persisted so a
    /// relaunch between the timeout and the late row still hides and sweeps it.
    @discardableResult
    public func noteMintAttempt(routeId: String) -> Bool {
        let trimmed = routeId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.utf8.count <= 128 else { return false }
        return withLock {
            let nowMs = nowProvider()
            pruneMintWindowsLocked(nowMs: nowMs)
            mintWindows.removeAll { $0.routeId == trimmed }
            mintWindows.append(
                MintWindow(
                    routeId: trimmed,
                    startedAtMs: nowMs,
                    expiresAtMs: nowMs + Self.mintWindowTTLMs
                )
            )
            if mintWindows.count > Self.maximumMintWindows {
                mintWindows.sort { $0.startedAtMs < $1.startedAtMs }
                mintWindows.removeFirst(mintWindows.count - Self.maximumMintWindows)
            }
            persistLocked()
            return true
        }
    }

    /// Closes the window once the mint succeeded and the route record itself hides its ids.
    @discardableResult
    public func clearMintAttempt(routeId: String) -> Bool {
        let trimmed = routeId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return false }
        return withLock {
            let before = mintWindows.count
            mintWindows.removeAll { $0.routeId == trimmed }
            guard mintWindows.count != before else { return false }
            persistLocked()
            return true
        }
    }

    /// True when a pending connection last updated at `updatedAtMs` falls inside a live mint window:
    /// the only witness a timed-out return-link mint leaves behind.
    public func hidesMintedResidue(updatedAtMs: Int64) -> Bool {
        guard updatedAtMs > 0 else { return false }
        return withLock {
            mintWindows.contains {
                updatedAtMs >= $0.startedAtMs - Self.mintWindowSlackMs
                    && updatedAtMs <= $0.expiresAtMs
            }
        }
    }

    public var mintWindowCount: Int {
        withLock { mintWindows.count }
    }

    // MARK: Visibility

    public func hides(contactId: Int64) -> Bool {
        withLock {
            records.values.contains { $0.contactId == contactId }
                || tombstones.contains { $0.contactId == contactId }
        }
    }

    public func hides(connectionId: Int64) -> Bool {
        withLock {
            records.values.contains { $0.connectionId == connectionId }
                || tombstones.contains { $0.connectionId == connectionId }
        }
    }

    // MARK: Lookup

    public func route(routeId: String) -> PopopxBlindRelayHiddenRoute? {
        withLock { records[routeId]?.snapshot }
    }

    public func route(forContactId contactId: Int64) -> PopopxBlindRelayHiddenRoute? {
        withLock {
            records.values
                .filter { $0.contactId == contactId }
                .sorted { $0.routeId < $1.routeId }
                .first?
                .snapshot
        }
    }

    public func route(forConnectionId connectionId: Int64) -> PopopxBlindRelayHiddenRoute? {
        withLock {
            records.values
                .filter { $0.connectionId == connectionId }
                .sorted { $0.routeId < $1.routeId }
                .first?
                .snapshot
        }
    }

    /// Live lookup by link: a route past its expiry no longer answers here even though its record
    /// stays hidden until the sweep removes it.
    public func route(forLink link: String) -> PopopxBlindRelayHiddenRoute? {
        let trimmed = link.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        return withLock {
            let nowMs = nowProvider()
            return records.values
                .filter { $0.link == trimmed && $0.expiresAtMs > nowMs }
                .sorted { $0.routeId < $1.routeId }
                .first?
                .snapshot
        }
    }

    public func activeRoutes() -> [PopopxBlindRelayHiddenRoute] {
        withLock {
            let nowMs = nowProvider()
            return records.values
                .filter { $0.expiresAtMs > nowMs }
                .sorted { $0.routeId < $1.routeId }
                .map(\.snapshot)
        }
    }

    public var count: Int {
        withLock { records.count }
    }

    public var tombstoneCount: Int {
        withLock {
            pruneTombstonesLocked(nowMs: nowProvider())
            return tombstones.count
        }
    }

    // MARK: Settlement

    /// Removes a route and returns its final snapshot (record-bound ids win over the passed ones).
    /// Bound ids become tombstones; unbound ones write nothing.
    public func finish(
        routeId: String,
        contactId: Int64? = nil,
        connectionId: Int64? = nil
    ) -> PopopxBlindRelayHiddenRoute? {
        withLock {
            let nowMs = nowProvider()
            guard let record = records.removeValue(forKey: routeId) else { return nil }
            let finalContact = record.contactId ?? contactId
            let finalConnection = record.connectionId ?? connectionId
            tombstoneLocked(contactId: finalContact, connectionId: finalConnection, nowMs: nowMs)
            pruneTombstonesLocked(nowMs: nowMs)
            persistLocked()
            return PopopxBlindRelayHiddenRoute(
                routeId: record.routeId,
                link: record.link,
                contactId: finalContact,
                connectionId: finalConnection,
                beaconId: record.beaconId,
                createdAtMs: record.createdAtMs,
                expiresAtMs: record.expiresAtMs,
                islandMeshPublicKeyHex: record.islandMeshPublicKeyHex,
                islandPublicKey: record.islandPublicKeyBase64.flatMap { Data(base64Encoded: $0) },
                forwardedMessageIds: record.forwardedMessageIds ?? []
            )
        }
    }

    /// Drops a route that never bound anything user-visible (failed registration, mints, sweeps):
    /// only already-bound ids are tombstoned.
    public func abandon(routeId: String) -> PopopxBlindRelayHiddenRoute? {
        withLock {
            let nowMs = nowProvider()
            guard let record = records.removeValue(forKey: routeId) else { return nil }
            tombstoneLocked(contactId: record.contactId, connectionId: record.connectionId, nowMs: nowMs)
            persistLocked()
            return record.snapshot
        }
    }

    public func pruneExpired() -> [PopopxBlindRelayHiddenRoute] {
        withLock {
            let nowMs = nowProvider()
            let expired = records.values
                .filter { $0.expiresAtMs <= nowMs }
                .sorted { ($0.expiresAtMs, $0.routeId) < ($1.expiresAtMs, $1.routeId) }
            guard !expired.isEmpty else {
                if pruneTombstonesLocked(nowMs: nowMs) {
                    persistLocked()
                }
                return []
            }
            var purged: [PopopxBlindRelayHiddenRoute] = []
            for record in expired {
                records.removeValue(forKey: record.routeId)
                tombstoneLocked(contactId: record.contactId, connectionId: record.connectionId, nowMs: nowMs)
                purged.append(record.snapshot)
            }
            pruneTombstonesLocked(nowMs: nowMs)
            persistLocked()
            return purged
        }
    }

    public func drainAll() -> [PopopxBlindRelayHiddenRoute] {
        withLock {
            let nowMs = nowProvider()
            let all = records.values.sorted { $0.routeId < $1.routeId }
            records.removeAll()
            for record in all {
                tombstoneLocked(contactId: record.contactId, connectionId: record.connectionId, nowMs: nowMs)
            }
            if !all.isEmpty {
                persistLocked()
            }
            return all.map(\.snapshot)
        }
    }

    public func reset() {
        withLock {
            records.removeAll()
            tombstones.removeAll()
            mintWindows.removeAll()
            persistLocked()
        }
    }

    // MARK: Lock helpers

    private func withLock<T>(_ body: () -> T) -> T {
        lock.lock()
        defer { lock.unlock() }
        return body()
    }

    private func tombstoneLocked(contactId: Int64?, connectionId: Int64?, nowMs: Int64) {
        guard contactId != nil || connectionId != nil else { return }
        pruneTombstonesLocked(nowMs: nowMs)
        if let index = tombstones.firstIndex(where: {
            ($0.contactId != nil && $0.contactId == contactId)
                || ($0.connectionId != nil && $0.connectionId == connectionId)
        }) {
            if let contactId { tombstones[index].contactId = contactId }
            if let connectionId { tombstones[index].connectionId = connectionId }
            tombstones[index].retiredAtMs = nowMs
        } else {
            tombstones.append(
                Tombstone(contactId: contactId, connectionId: connectionId, retiredAtMs: nowMs)
            )
        }
        if tombstones.count > Self.maximumTombstones {
            tombstones.sort { $0.retiredAtMs < $1.retiredAtMs }
            tombstones.removeFirst(tombstones.count - Self.maximumTombstones)
        }
    }

    @discardableResult
    private func pruneTombstonesLocked(nowMs: Int64) -> Bool {
        let before = tombstones
        tombstones.removeAll { nowMs - $0.retiredAtMs > Self.tombstoneTTLMs }
        if tombstones.count > Self.maximumTombstones {
            tombstones.sort { $0.retiredAtMs < $1.retiredAtMs }
            tombstones.removeFirst(tombstones.count - Self.maximumTombstones)
        }
        return tombstones != before
    }

    @discardableResult
    private func pruneMintWindowsLocked(nowMs: Int64) -> Bool {
        let before = mintWindows.count
        mintWindows.removeAll { nowMs > $0.expiresAtMs }
        return mintWindows.count != before
    }

    // MARK: Durable ledger

    /// A record whose link outlived its TTL stays loaded here on purpose: its ids must remain hidden
    /// until the sweep destroys the temporary contact and writes the tombstone. Missing or unreadable
    /// files simply leave the registry empty.
    private func loadLocked() {
        guard let storeURL,
              let data = try? Data(contentsOf: storeURL),
              let stored = try? JSONDecoder().decode(Stored.self, from: data),
              stored.schemaVersion == Self.schemaVersion
        else { return }
        records.removeAll()
        tombstones.removeAll()
        var seen: Set<String> = []
        for candidate in stored.records.sorted(by: { $0.routeId < $1.routeId }) {
            let routeId = candidate.routeId.trimmingCharacters(in: .whitespacesAndNewlines)
            let link = candidate.link.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !routeId.isEmpty, routeId.utf8.count <= 128,
                  !link.isEmpty,
                  link.utf8.count <= PopopxMeshBridgeLimits.maxHeaderFieldBytes,
                  seen.insert(routeId).inserted,
                  records.count < Self.maximumActive
            else { continue }
            records[routeId] = Record(
                routeId: routeId,
                link: link,
                contactId: candidate.contactId,
                connectionId: candidate.connectionId,
                beaconId: candidate.beaconId,
                createdAtMs: candidate.createdAtMs,
                expiresAtMs: candidate.expiresAtMs,
                islandMeshPublicKeyHex: candidate.islandMeshPublicKeyHex,
                islandPublicKeyBase64: candidate.islandPublicKeyBase64,
                forwardedMessageIds: candidate.forwardedMessageIds
            )
        }
        tombstones = stored.tombstones
        var seenWindow: Set<String> = []
        mintWindows = (stored.mintWindows ?? []).filter { candidate in
            let routeId = candidate.routeId.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !routeId.isEmpty, routeId.utf8.count <= 128,
                  candidate.expiresAtMs > candidate.startedAtMs,
                  seenWindow.insert(routeId).inserted
            else { return false }
            return true
        }
        let nowMs = nowProvider()
        var changed = pruneTombstonesLocked(nowMs: nowMs)
        if pruneMintWindowsLocked(nowMs: nowMs) { changed = true }
        if mintWindows.count > Self.maximumMintWindows {
            mintWindows.sort { $0.startedAtMs < $1.startedAtMs }
            mintWindows.removeFirst(mintWindows.count - Self.maximumMintWindows)
            changed = true
        }
        if changed {
            persistLocked()
        }
    }

    private func persistLocked() {
        guard let storeURL else { return }
        let stored = Stored(
            schemaVersion: Self.schemaVersion,
            records: records.values.sorted { $0.routeId < $1.routeId },
            tombstones: tombstones,
            mintWindows: mintWindows.isEmpty ? nil : mintWindows
        )
        do {
            try PopopxMeshFileStore.write(stored, to: storeURL)
        } catch {
            do {
                let encoder = JSONEncoder()
                encoder.outputFormatting = [.sortedKeys]
                let data = try encoder.encode(stored)
                try FileManager.default.createDirectory(
                    at: storeURL.deletingLastPathComponent(),
                    withIntermediateDirectories: true
                )
                try data.write(to: storeURL, options: [.atomic])
            } catch let fallbackError {
                PopopxMeshLog.store.error(
                    "blind relay hidden routes persist failed path=\(storeURL.path, privacy: .public) reason=\(String(describing: fallbackError), privacy: .public)"
                )
            }
        }
    }
}

/// What a silent delivery produced: the contact/connection the core assigned, whether that pair is
/// temporary (destroy after settling) and the internal item ids of the row that was sent.
public struct PopopxBlindRelayDelivery: Hashable, Sendable {
    public let contactId: Int64
    public let connectionId: Int64?
    public let temporary: Bool
    public let sentItemIds: [Int64]

    public init(contactId: Int64, connectionId: Int64?, temporary: Bool, sentItemIds: [Int64]) {
        self.contactId = contactId
        self.connectionId = connectionId
        self.temporary = temporary
        self.sentItemIds = sentItemIds
    }
}

/// A one-time return link freshly minted through the ordinary invitation API for an island's grant.
public struct PopopxBlindRelayMintedLink: Hashable, Sendable {
    public let routeId: String
    public let link: String
    public let header: PopopxMeshSMPDeliveryHeader
    public let connectionId: Int64

    public init(routeId: String, link: String, header: PopopxMeshSMPDeliveryHeader, connectionId: Int64) {
        self.routeId = routeId
        self.link = link
        self.header = header
        self.connectionId = connectionId
    }
}

public enum PopopxBlindRelaySilentError: Error, Hashable, Sendable {
    case connectFailed
    case connectTimedOut
    case sendFailed
    case sendTimedOut
    case mintFailed

    public var code: String {
        switch self {
        case .connectFailed: return "connect_failed"
        case .connectTimedOut: return "connect_timed_out"
        case .sendFailed: return "send_failed"
        case .sendTimedOut: return "send_timed_out"
        case .mintFailed: return "return_link_mint_failed"
        }
    }
}

/// The app side of the production blind relay. The host owns every call into the core (connect, send,
/// delete, mint); the MeshKit handler only decides what to hide and when to sweep.
public protocol PopopxBlindRelaySilentHost: Sendable {
    func deliverSilently(
        _ text: String,
        to link: String,
        routeId: String,
        timeout: TimeInterval
    ) async -> Result<PopopxBlindRelayDelivery, PopopxBlindRelaySilentError>

    func destroySilently(_ route: PopopxBlindRelayHiddenRoute) async

    func mintReturnLink(routeId: String) async -> Result<PopopxBlindRelayMintedLink, PopopxBlindRelaySilentError>
}

/// The registered production handler for `PopopxAnonymousSMPTransport`: derive the connectable link
/// from the delivery header, hide it while the host connects and sends, then settle and destroy.
public struct PopopxBlindRelayProductionHandler: PopopxAnonymousSMPDelivering {
    private let host: any PopopxBlindRelaySilentHost
    private let routes: PopopxBlindRelayHiddenRoutes
    private let timeout: TimeInterval
    private let nowMs: @Sendable () -> Int64
    private let routeIDProvider: @Sendable () -> String

    public init(
        host: any PopopxBlindRelaySilentHost,
        routes: PopopxBlindRelayHiddenRoutes,
        timeout: TimeInterval = 30,
        nowMs: @escaping @Sendable () -> Int64 = { PopopxMeshReverseClock.millis(Date()) },
        routeIDProvider: @escaping @Sendable () -> String = { UUID().uuidString.lowercased() }
    ) {
        self.host = host
        self.routes = routes
        self.timeout = timeout
        self.nowMs = nowMs
        self.routeIDProvider = routeIDProvider
    }

    public func deliverAnonymousText(
        _ text: String,
        to header: PopopxMeshSMPDeliveryHeader
    ) async -> Result<String, PopopxMeshBridgeError> {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.utf8.count <= PopopxMeshReverseLimits.maxCarrierTextBytes else {
            return .failure(.invalidEnvelope)
        }
        guard let link = PopopxBlindRelayLinkDeriver.connectableLink(for: header) else {
            PopopxMeshLog.bridge.warning(
                "PopopxBlindRelay: no connectable link relay=\(header.relayAddress.prefix(24), privacy: .public)"
            )
            return .failure(.deliveryRejected(code: "no_connectable_link"))
        }
        let routeId = routeIDProvider().trimmingCharacters(in: .whitespacesAndNewlines)
        let expiresAtMs = nowMs() + Int64(PopopxMeshReverseLimits.defaultTTLSeconds) * 1_000
        guard let route = routes.register(routeId: routeId, link: link, expiresAtMs: expiresAtMs) else {
            PopopxMeshLog.bridge.warning(
                "PopopxBlindRelay: hidden routes full active=\(routes.count, privacy: .public)"
            )
            return .failure(.deliveryRejected(code: "hidden_routes_full"))
        }
        PopopxMeshLog.bridge.notice(
            "PopopxBlindRelay: hidden route registered route=\(route.routeId, privacy: .public) text_bytes=\(trimmed.utf8.count, privacy: .public)"
        )
        let outcome = await host.deliverSilently(trimmed, to: link, routeId: route.routeId, timeout: timeout)
        switch outcome {
        case let .success(delivery):
            if delivery.temporary {
                _ = routes.bindContact(routeId: route.routeId, contactId: delivery.contactId)
                if let connectionId = delivery.connectionId {
                    _ = routes.bindConnection(routeId: route.routeId, connectionId: connectionId)
                }
                PopopxMeshLog.bridge.notice(
                    "PopopxBlindRelay: hidden route retained route=\(route.routeId, privacy: .public) contact=\(delivery.contactId, privacy: .public) connection=\(delivery.connectionId ?? 0, privacy: .public) awaiting_ack=1"
                )
                return .success("smp-anon-\(route.routeId)")
            }
            _ = routes.finish(routeId: route.routeId)
            PopopxMeshLog.bridge.notice(
                "PopopxBlindRelay: hidden route settled route=\(route.routeId, privacy: .public) temporary=0 destroyed=0"
            )
            return .success("smp-anon-\(route.routeId)")
        case let .failure(error):
            let retired = routes.finish(routeId: route.routeId)
            if let retired, retired.contactId != nil || retired.connectionId != nil {
                await host.destroySilently(retired)
            }
            PopopxMeshLog.bridge.warning(
                "PopopxBlindRelay: hidden route failed route=\(route.routeId, privacy: .public) reason=\(error.code, privacy: .public)"
            )
            return .failure(.deliveryRejected(code: error.code))
        }
    }
}
