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
/// hand. Measured on iPhone16,1 (2026-12-10) with device probes that load the real sealed 4B
/// in-process: the load returns at `phys_footprint` 3,516.6 MB against a per-process limit of
/// 3,540.0 MB this load costs `weights + 961.5 MB` — mostly the Qwen3 embedding table
/// materialised as fp16 (151,936 × 2,560 × 2 B ≈ 778 MB) — plus the caller's own base, and the
/// gate admits exactly when today's free budget covers that, the decrypt tail below, and a
/// small floor. The first turn then settles ~816 MB lower, which is why only the load peak needs
/// the margin. Every process re-decrypts before it loads (the plaintext copy must not outlive
/// its process), and that decrypt is not free: see `tailReserveBytes`.
enum PopopxMNNMemoryGate {
    static let overheadBytes: Int64 = 961_509_985
    static let floorBytes: Int64 = 16 * 1024 * 1024

    /// On this OS the chunked decrypt leaves ~⅗ of the plaintext size resident as live anonymous
    /// memory that neither the allocator nor `malloc_zone_pressure_relief` returns — four 1.7B
    /// runs measured 672.2–673.9 MB = 0.598–0.600 × weights, unchanged by FileHandle→read(2),
    /// buffer reuse, per-chunk pools or zone relief (probes H4–H7). The 4B's measured tails are
    /// lower (392–540 MB) and immaterial: even the smallest puts its total above the hardware's
    /// per-process limit, so it is honestly never runnable on this device class.
    static func tailReserveBytes(weights: Int64) -> Int64 {
        max(weights, 0) * 3 / 5
    }

    /// What the pre-load gate must see free: the load's cost plus the tail the decrypt will
    /// spend first.
    static func requiredBytes(weights: Int64) -> Int64 {
        loadBytes(weights: weights) + tailReserveBytes(weights: weights)
    }

    /// What the load itself needs free once the decrypt has already been paid.
    static func loadBytes(weights: Int64) -> Int64 {
        max(weights, 0) + overheadBytes + floorBytes
    }

    static func admits(weights: Int64, available: Int64) -> Bool {
        available >= requiredBytes(weights: weights)
    }

    /// The post-decrypt re-check: `available` now already excludes the tail.
    static func loadFits(weights: Int64, available: Int64) -> Bool {
        available >= loadBytes(weights: weights)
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
                "Not enough free running memory (RAM) for %@: about %@ needed, about %@ available. Install the smaller model.",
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
        // The pre-load gate priced the decrypt tail up front; re-measure for real before handing
        // gigabytes of weights to MNN, so a state that drifted since the check is a refusal
        // instead of a jetsam kill (the 4B death measured at load-start, probe G3).
        guard PopopxMNNMemoryGate.loadFits(weights: model.totalBytes, available: availableMemory()) else {
            manager.releaseWorkingDirectory()
            throw PopopxMNNEngineError.loadFailed
        }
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
