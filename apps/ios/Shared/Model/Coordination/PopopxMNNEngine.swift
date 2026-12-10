//
//  PopopxMNNEngine.swift
//  POPOPX (iOS)
//
//  Tier 3's Swift half: the `PopopxLocalTextEngine` the router walks after Apple. Every call is
//  triple-gated — the bridge must be compiled in, a signed-and-verified model must be installed,
//  and the decrypted working copy must load — and every gate degrades to `nil`, which the router
//  reads as "move on to rules". Nothing here can throw into a caller or block a page.
//
//  KV-cache hygiene is a requirement, not an optimization on a 1.1–2.5 GB model: `reset()` runs
//  before every turn (no stale conversation), the cache is dropped on memory warnings, and the
//  whole session plus its decrypted copy is released 30 s after the app leaves the foreground.
//

import Foundation
import POPOPXChat
import UIKit

enum PopopxMNNEngineError: Error, Equatable {
    case loadFailed
}

/// The memory-fit arithmetic for tier 3, pure so it is pinned by a unit test instead of tuned by
/// hand. `os_proc_available_memory` must clear `weights × 1.6 + 256 MiB`: MNN reads the packed
/// 4-bit weights whole and the executor plus first-turn activations sit on top of them. Measured
/// on iPhone16,1 (2026-12-08): asking the whisper bar one question loaded the installed 4B
/// (2.46 GB weights) and the process died with a per-process-limit SIGKILL while the gauge still
/// read ~3.46 GB free — the load peak clears `weights × 1.4`. This bound keeps another fifth of
/// the weights as slack for generation. The 1.7B (1.12 GB weights) is verified to fit and run.
enum PopopxMNNMemoryGate {
    static let floorBytes: Int64 = 256 * 1024 * 1024
    static let weightOverheadNumerator: Int64 = 6
    static let weightOverheadDenominator: Int64 = 10

    static func requiredBytes(weights: Int64) -> Int64 {
        let packed = max(weights, 0)
        return packed + packed * weightOverheadNumerator / weightOverheadDenominator + floorBytes
    }

    static func admits(weights: Int64, available: Int64) -> Bool {
        available >= requiredBytes(weights: weights)
    }
}

final class PopopxMNNEngine: PopopxLocalTextEngine, @unchecked Sendable {
    static let shared = PopopxMNNEngine()

    /// Preference order when more than one model is installed: the smaller model answers first,
    /// the 4B is a deliberate upgrade the user can keep side by side.
    static let preferredModelIds = ["qwen3-1.7b-4bit", "qwen3-4b-4bit"]

    /// Whether this build links the MNN bridge. The engines page reads this to explain why
    /// inference stays dormant; downloads and seals still work, because the bridge is only
    /// needed to RUN a model, not to fetch and store it.
    static var bridgeCompiledIn: Bool { PopopxMNNBridge.isCompiledIn() }

    let tier: PopopxLocalAITier = .mnnOnDevice

    private let manager: PopopxMNNModelManager
    private let bridge = PopopxMNNBridge()
    private let bridgeAvailable: @Sendable () -> Bool
    private let availableMemory: @Sendable () -> Int64
    private let lock = NSLock()
    private var loadedModelId: String?

    init(
        manager: PopopxMNNModelManager = .shared,
        bridgeAvailable: @escaping @Sendable () -> Bool = { PopopxMNNBridge.isCompiledIn() },
        availableMemory: @escaping @Sendable () -> Int64 = { Int64(os_proc_available_memory()) }
    ) {
        self.manager = manager
        self.bridgeAvailable = bridgeAvailable
        self.availableMemory = availableMemory
    }

    func state() async -> PopopxLocalAIEngineState {
        guard bridgeAvailable() else {
            return .unavailable(
                reason: NSLocalizedString("The MNN engine is dormant in this build.", comment: "local AI tier state")
            )
        }
        guard let model = preferredInstalled() else {
            return .unavailable(
                reason: NSLocalizedString("No MNN model is installed.", comment: "local AI tier state")
            )
        }
        if wouldLoad(model), let reason = memoryRefusal(for: model) {
            return .unavailable(reason: reason)
        }
        return .ready(note: model.displayName)
    }

    func complete(_ completion: PopopxLocalAICompletion) async -> String? {
        guard bridgeAvailable() else { return nil }
        guard let model = preferredInstalled() else { return nil }
        // Refuse the load, not the turn: an oversized model that is already resident can still
        // answer with small KV growth, but re-loading it is what gets the process jetsam-killed.
        if wouldLoad(model), memoryRefusal(for: model) != nil { return nil }
        do {
            try loadIfNeeded(model)
        } catch {
            return nil
        }
        lock.lock()
        defer { lock.unlock() }
        bridge.reset()
        return bridge.complete(completion.prompt, maxNewTokens: completion.maxTokens)
    }

    /// Drops the conversation but keeps the weights mapped (memory warning).
    func releaseKVCache() {
        lock.lock()
        defer { lock.unlock() }
        bridge.reset()
    }

    /// Drops the conversation, the weights and the decrypted copy (30 s background).
    func releaseAll() {
        lock.lock()
        bridge.releaseSession()
        loadedModelId = nil
        lock.unlock()
        manager.releaseWorkingDirectory()
    }

    /// The model this rung would run right now: the preferred id when installed, otherwise the
    /// newest sealed model of any size. Internal so a test can pin the selection without a load.
    func preferredInstalled() -> PopopxMNNInstalledModel? {
        let installed = manager.installed()
        for id in Self.preferredModelIds {
            if let model = installed[id] { return model }
        }
        return installed.values.sorted { $0.sealedAtMs > $1.sealedAtMs }.first
    }

    private func wouldLoad(_ model: PopopxMNNInstalledModel) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return loadedModelId != model.id || !bridge.isLoaded()
    }

    /// The one silence the whisper bar can explain: a model is installed but cannot fit into the
    /// per-process memory budget right now. Nil when it fits, when it is already resident, or when
    /// the platform reports no limit — the gate must never block a device that is not at risk.
    func memoryRefusalReason() async -> String? {
        guard bridgeAvailable(),
              let model = preferredInstalled(),
              wouldLoad(model)
        else { return nil }
        return memoryRefusal(for: model)
    }

    private func memoryRefusal(for model: PopopxMNNInstalledModel) -> String? {
        Self.memoryRefusal(
            displayName: model.displayName,
            weights: model.totalBytes,
            available: availableMemory()
        )
    }

    static func memoryRefusal(displayName: String, weights: Int64, available: Int64) -> String? {
        guard available > 0 else { return nil }
        guard !PopopxMNNMemoryGate.admits(weights: weights, available: available) else { return nil }
        let formatter = ByteCountFormatter()
        formatter.countStyle = .memory
        formatter.allowedUnits = [.useGB, .useMB]
        return String(
            format: NSLocalizedString(
                "Not enough free memory for %@: about %@ needed, about %@ available. Install the smaller model.",
                comment: "local AI tier state: an installed MNN model exceeds the per-process memory limit"
            ),
            displayName,
            formatter.string(fromByteCount: PopopxMNNMemoryGate.requiredBytes(weights: weights)),
            formatter.string(fromByteCount: available)
        )
    }

    private func loadIfNeeded(_ model: PopopxMNNInstalledModel) throws {
        lock.lock()
        defer { lock.unlock() }
        if loadedModelId == model.id, bridge.isLoaded() { return }
        bridge.releaseSession()
        loadedModelId = nil
        let directory = try manager.prepareWorkingDirectory(model.id)
        let config = directory.appendingPathComponent("config.json")
        guard bridge.loadModel(atPath: config.path) else {
            manager.releaseWorkingDirectory()
            throw PopopxMNNEngineError.loadFailed
        }
        loadedModelId = model.id
    }
}

// MARK: - Lifecycle

/// The one place that knows when tier 3 must let go of its memory: a memory warning drops the
/// KV cache immediately, and 30 s in the background drops everything. Ferried through this
/// small MainActor object so AppDelegate stays a one-line caller.
@MainActor
final class PopopxLocalAIReclaimer {
    static let shared = PopopxLocalAIReclaimer()
    static let backgroundGrace: Duration = .seconds(30)

    private var pendingRelease: Task<Void, Never>?
    private var observing = false

    func start() {
        guard !observing else { return }
        observing = true
        NotificationCenter.default.addObserver(
            forName: UIApplication.didEnterBackgroundNotification,
            object: nil,
            queue: .main
        ) { _ in
            Task { @MainActor in PopopxLocalAIReclaimer.shared.didEnterBackground() }
        }
        NotificationCenter.default.addObserver(
            forName: UIApplication.willEnterForegroundNotification,
            object: nil,
            queue: .main
        ) { _ in
            Task { @MainActor in PopopxLocalAIReclaimer.shared.willEnterForeground() }
        }
    }

    func didEnterBackground() {
        pendingRelease?.cancel()
        pendingRelease = Task { [weak self] in
            try? await Task.sleep(for: Self.backgroundGrace)
            guard !Task.isCancelled else { return }
            self?.releaseAfterBackground()
        }
    }

    func willEnterForeground() {
        pendingRelease?.cancel()
        pendingRelease = nil
    }

    func memoryWarning() {
        PopopxMNNEngine.shared.releaseKVCache()
    }

    private func releaseAfterBackground() {
        PopopxMNNEngine.shared.releaseAll()
    }
}
