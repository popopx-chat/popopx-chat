//
//  PopopxEphemeralChatRegistry.swift
//  POPOPX (iOS)
//
//  The visibility guard for a redemption's one-time connection.
//
//  A `PPX1-…`/`PPXC1-…` redemption builds a temporary contact with `apiConnect(incognito:)`, and the core reports
//  it like any other contact: `.contactConnecting`/`.contactConnected` run `ChatModel.updateContact`, which inserts
//  the chat row into the session list. The ACK that settles the redemption (and deletes the contact) arrives one
//  round-trip later — seconds at best, never at all if the peer disappears — so without a guard the list shows a
//  stranger conversation for the whole flow, and a stranded one forever. The requirement is the opposite: the
//  redemption is a background operation whose only visible surface is the "redeemed +N days" result.
//
//  Deleting the contact at `.contactConnecting` is not an option (the REQ has not been sent yet, and the ACK
//  needs the connection alive), so the row is hidden instead: this registry holds the contact ids of connections
//  opened by `startExternalRedeem`/`startExternalCreditRedeem`, and `PopopxSystemChatFilter.hides` — the one gate
//  every list and unread counter asks — consults it before anything else. The row never renders, in any list, on
//  any counter. It is registered at `.contactConnecting`/`.contactConnected` (the two branches that insert the
//  row) and tombstoned when the flow settles: deleted after the ACK, or deleted after a REQ that never left.
//
//  Persistence: the Keychain already carries the pending REQ (`ephemeralConnections`), but that table is consumed
//  at `.contactConnected` — the visibility set must outlive it (a process killed between connect and ACK would
//  otherwise resurrect the stranger row on the next launch). App-group defaults is where the app keeps its small
//  records (`PopopxServerConfigStore` pattern), and the set is bounded oldest-first: sixteen simultaneous
//  redemptions cannot be real, and an unbounded set would hide a future genuine contact if the core ever reused an
//  id. An evicted ghost becoming visible again is the deliberate failure mode — a hidden row the user cannot reach
//  is worse than a stale empty one they can delete.
//
//  Tombstones (Android real-device finding, 2026-12-08): withdrawing an id from the live set the moment the
//  temporary contact is deleted is not enough. After the delete, the SMP layer still delivers asynchronous events
//  for that contact (`contactDeletedByContact` / replayed `contactConnected`), and `ChatModel.updateContact` — whose
//  `addMissing` is exactly `contact.directOrUsed`, and that reads `true` for any contact with no active connection —
//  re-inserts a chat row titled "Deleted" on the home list. Once a redemption's contactId has been settled
//  (ACK-settled delete, or a REQ that never left), it therefore moves to a persisted tombstone set that the same
//  list filter consults: the id stays hidden across those late events and across relaunches. Tombstones are bounded
//  oldest-first as well (a contact id is never reused while its row history exists, but the bound keeps a corrupt
//  future from growing without limit).
//

import Foundation
// `groupDefaults` is a top-level declaration of `POPOPXChat` (`AppGroup.swift:72`), not of this
// target — same import every other App Group consumer in `Shared/` carries.
import POPOPXChat

/// The contact ids whose chat rows must never be user-visible. Static, lock-guarded and nonisolated: the filter
/// reads it from whatever context a list renders in.
enum PopopxEphemeralChatRegistry {
    /// Flat camelCase, like every other app-group key in the app.
    static let storageKey = "popopxEphemeralChatIds"
    /// Consumed ids stay hidden (see the header); separate key so the live set stays small and diagnostic.
    static let tombstoneKey = "popopxEphemeralChatTombstones"
    /// The bound. Past this many live redemptions the oldest id is dropped with its row becoming visible again.
    static let maximumEntries = 16
    /// Settled ids outlive their flow; the bound only matters for a pathological event stream.
    static let maximumTombstones = 64

    private static let lock = NSLock()
    private static var ids: [Int64]?
    private static var tombstones: [Int64]?

    static func contains(contactId: Int64) -> Bool {
        withLock {
            loadLocked().contains(contactId) || loadTombstonesLocked().contains(contactId)
        }
    }

    static func register(contactId: Int64) {
        withLock {
            var current = loadLocked()
            guard !current.contains(contactId) else { return }
            current.append(contactId)
            if current.count > maximumEntries {
                current.removeFirst(current.count - maximumEntries)
            }
            ids = current
            saveLocked(current)
        }
    }

    /// The settlement step: withdraw the id from the live set and keep it hidden forever-ish. This is what the
    /// router calls after deleting a redemption's temporary contact — NOT a plain withdraw — because the delete's
    /// own asynchronous events can still re-insert the row, and an evicted ghost is preferable to one the user can
    /// see.
    static func tombstone(contactId: Int64) {
        withLock {
            var current = loadLocked()
            let index = current.firstIndex(of: contactId)
            if let index {
                current.remove(at: index)
                ids = current
                saveLocked(current)
            }
            var buried = loadTombstonesLocked()
            guard !buried.contains(contactId) else { return }
            buried.append(contactId)
            if buried.count > maximumTombstones {
                buried.removeFirst(buried.count - maximumTombstones)
            }
            tombstones = buried
            saveTombstonesLocked(buried)
        }
    }

    /// Test seam only — nothing in the app clears the whole set.
    static func removeAll() {
        withLock {
            ids = []
            tombstones = []
            saveLocked([])
            saveTombstonesLocked([])
        }
    }

    /// Test seam only — drop the in-memory caches so the next read reloads from the app-group defaults, which is
    /// exactly what a fresh process does on launch.
    static func reloadForTests() {
        withLock {
            ids = nil
            tombstones = nil
        }
    }

    private static func withLock<T>(_ body: () -> T) -> T {
        lock.lock()
        defer { lock.unlock() }
        return body()
    }

    private static func loadLocked() -> [Int64] {
        if let ids { return ids }
        let loaded = loadListLocked(storageKey)
        ids = loaded
        return loaded
    }

    private static func loadTombstonesLocked() -> [Int64] {
        if let tombstones { return tombstones }
        let loaded = loadListLocked(tombstoneKey)
        tombstones = loaded
        return loaded
    }

    private static func loadListLocked(_ key: String) -> [Int64] {
        if let data = groupDefaults.data(forKey: key),
           let decoded = try? JSONDecoder().decode([Int64].self, from: data) {
            return decoded
        }
        return []
    }

    private static func saveLocked(_ value: [Int64]) {
        if let data = try? JSONEncoder().encode(value) {
            groupDefaults.set(data, forKey: storageKey)
        }
    }

    private static func saveTombstonesLocked(_ value: [Int64]) {
        if let data = try? JSONEncoder().encode(value) {
            groupDefaults.set(data, forKey: tombstoneKey)
        }
    }
}
