//
//  PopopxTaskRegistry.swift
//  POPOPX
//
//  One place to look up "what background work is this app still running", per domain. The four
//  long-lived loops the coordination audit named (copilot, node, cabin, device sync — plus the
//  AI runtime) hold their tasks here so a caller can cancel a whole domain or drain everything
//  without reaching into each manager's private storage.
//
//  Adoption is deliberately gradual: the device-sync mirror loop is the first resident
//  (`PopopxDeviceSyncManager`), the rest keep their own references until their next touch.
//

import Foundation

actor PopopxTaskRegistry {
    static let shared = PopopxTaskRegistry()

    enum Domain: Hashable, Sendable, CaseIterable {
        case copilot
        case node
        case cabin
        case deviceSync
        case ai
    }

    private struct Entry {
        let domain: Domain
        let task: Task<Void, Never>
    }

    private var entries: [String: Entry] = [:]

    /// Registers a task under a caller-chosen id (re-registering the same id replaces the old
    /// entry, after cancelling it — one live task per id).
    func register(_ id: String, domain: Domain, task: Task<Void, Never>) {
        entries.removeValue(forKey: id)?.task.cancel()
        entries[id] = Entry(domain: domain, task: task)
    }

    func cancel(_ id: String) {
        entries.removeValue(forKey: id)?.task.cancel()
    }

    func cancel(domain: Domain) {
        for (id, entry) in entries where entry.domain == domain {
            entry.task.cancel()
            entries.removeValue(forKey: id)
        }
    }

    /// Cancels everything and waits for every task to finish — a wipe or a test teardown should
    /// not return while a loop is still mid-iteration.
    func drain() async {
        let tasks = entries.values.map(\.task)
        entries.removeAll()
        for task in tasks { task.cancel() }
        for task in tasks { _ = await task.value }
    }

    /// Live entries that have not finished yet; finished tasks are pruned on the way through.
    func liveCount(domain: Domain) -> Int {
        entries = entries.filter { !$0.value.task.isCancelled }
        return entries.values.filter { $0.domain == domain }.count
    }
}
