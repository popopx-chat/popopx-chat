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
    private let lock = NSLock()
    private var loadedModelId: String?

    init(manager: PopopxMNNModelManager = .shared) {
        self.manager = manager
    }

    func state() async -> PopopxLocalAIEngineState {
        guard PopopxMNNBridge.isCompiledIn() else {
            return .unavailable(
                reason: NSLocalizedString("The MNN engine is dormant in this build.", comment: "local AI tier state")
            )
        }
        guard let model = preferredInstalled() else {
            return .unavailable(
                reason: NSLocalizedString("No MNN model is installed.", comment: "local AI tier state")
            )
        }
        return .ready(note: model.displayName)
    }

    func complete(_ completion: PopopxLocalAICompletion) async -> String? {
        guard PopopxMNNBridge.isCompiledIn() else { return nil }
        guard let model = preferredInstalled() else { return nil }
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

    private func preferredInstalled() -> PopopxMNNInstalledModel? {
        let installed = manager.installed()
        for id in Self.preferredModelIds {
            if let model = installed[id] { return model }
        }
        return installed.values.sorted { $0.sealedAtMs > $1.sealedAtMs }.first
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
