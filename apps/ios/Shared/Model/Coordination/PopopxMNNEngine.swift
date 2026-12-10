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
//  Every bridge touch runs on one serial `.utility` dispatch queue, never on the caller's
//  executor and never while holding a lock a UI path needs. A CPU turn parks its executor for
//  seconds: at the caller's executor that is a starved Swift-concurrency pool (the chat receive
//  lane is async work on the same pool), and holding a lock across it froze the main thread
//  whenever a memory warning — which the 1.1 GB of weights themselves provoke — called
//  `releaseKVCache` (field report 2026-12-10: send status, receipts and list refreshes stalled
//  exactly while the model ran). Callers now await a continuation; nothing they do can block.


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
    /// MNN-Pocket-0.3B materialises a far smaller embedding table (65,536 × 896 × 2 B ≈ 112 MiB
    /// fp16) and only 28 layers, so the Qwen3 load overhead would overprice it out of the low-RAM
    /// fallback slot it exists for. Measured on iPhone16,1 (2026-12-10) by the device probe that
    /// prices the real load (`PopopxMNNFourBProbeTests`): `phys_footprint` 405,686,976 B after
    /// the decrypt → 685,673,320 B once `load()` returned, so the load costs weights +
    /// 105,837,302 B; the first turn then grew it a further 6.3 MB.
    static let pocketOverheadBytes: Int64 = 105_837_302
    static let floorBytes: Int64 = 16 * 1024 * 1024

    static func overhead(for modelId: String) -> Int64 {
        modelId == PopopxMNNEngine.pocketModelId ? pocketOverheadBytes : overheadBytes
    }

    /// On this OS the chunked decrypt leaves ~⅗ of the plaintext size resident as live anonymous
    /// memory that neither the allocator nor `malloc_zone_pressure_relief` returns — four 1.7B
    /// runs measured 672.2–673.9 MB = 0.598–0.600 × weights, unchanged by FileHandle→read(2),
    /// buffer reuse, per-chunk pools or zone relief (probes H4–H7). The 4B's measured tails are
    /// lower (392–540 MB) and immaterial: even the smallest puts its total above the hardware's
    /// per-process limit, so it is honestly never runnable on this device class. MNN-Pocket-0.3B
    /// showed no measurable tail of its own (installed→decrypted +49 KB in the 2026-12-10 probe);
    /// the ⅗ fraction stays as a conservative carry-over, and ⅗ × 174 MB ≈ 105 MB keeps the
    /// light tier's pre-load budget at ~401 MB, inside the 350–450 MB band.
    static func tailReserveBytes(weights: Int64) -> Int64 {
        max(weights, 0) * 3 / 5
    }

    /// What the pre-load gate must see free: the load's cost plus the tail the decrypt will
    /// spend first.
    static func requiredBytes(weights: Int64, overhead: Int64 = PopopxMNNMemoryGate.overheadBytes) -> Int64 {
        loadBytes(weights: weights, overhead: overhead) + tailReserveBytes(weights: weights)
    }

    /// What the load itself needs free once the decrypt has already been paid.
    static func loadBytes(weights: Int64, overhead: Int64 = PopopxMNNMemoryGate.overheadBytes) -> Int64 {
        max(weights, 0) + overhead + floorBytes
    }

    static func admits(weights: Int64, available: Int64, overhead: Int64 = PopopxMNNMemoryGate.overheadBytes) -> Bool {
        available >= requiredBytes(weights: weights, overhead: overhead)
    }

    /// The post-decrypt re-check: `available` now already excludes the tail.
    static func loadFits(weights: Int64, available: Int64, overhead: Int64 = PopopxMNNMemoryGate.overheadBytes) -> Bool {
        available >= loadBytes(weights: weights, overhead: overhead)
    }
}

final class PopopxMNNEngine: PopopxLocalTextEngine, @unchecked Sendable {
    static let shared = PopopxMNNEngine()

    /// The signed-catalog id of the light tier: the model that must stay runnable on a phone
    /// even when a Qwen3 refuses to load, and therefore the fallback the fit-aware selection
    /// falls to and the RAM refusal points at.
    static let pocketModelId = "mnn-pocket-0.3b"

    /// Preference order when more than one model is installed: the smaller model answers first,
    /// the 4B is a deliberate upgrade the user can keep side by side, and the Pocket tier is the
    /// low-memory fallback — the fit-aware selection only lands on it when nothing ahead fits.
    static let preferredModelIds = ["qwen3-1.7b-4bit", "qwen3-4b-4bit", pocketModelId]

    /// Whether this build links the MNN bridge. The engines page reads this to explain why
    /// inference stays dormant; downloads and seals still work, because the bridge is only
    /// needed to RUN a model, not to fetch and store it.
    static var bridgeCompiledIn: Bool { PopopxMNNBridge.isCompiledIn() }

    let tier: PopopxLocalAITier = .mnnOnDevice

    private let manager: PopopxMNNModelManager
    private let bridge = PopopxMNNBridge()
    private let bridgeAvailable: @Sendable () -> Bool
    private let availableMemory: @Sendable () -> Int64
    /// Every bridge touch — decrypt, load, reset, generate, release — is confined to this one
    /// serial utility queue. Queue confinement replaces the old `NSLock`: the lock was held
    /// across the whole multi-second C++ turn, so a MainActor memory warning calling
    /// `releaseKVCache` froze the UI until generation finished.
    private let workQueue = DispatchQueue(label: "com.popopx.mnn.session", qos: .utility)
    /// Confined to `workQueue`.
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
        return await onQueue { [self] in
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
    }

    func complete(_ completion: PopopxLocalAICompletion) async -> String? {
        guard bridgeAvailable() else { return nil }
        return await onQueue { [self] in
            guard let model = preferredInstalled() else { return nil }
            // Refuse the load, not the turn: an oversized model that is already resident can still
            // answer with small KV growth, but re-loading it is what gets the process jetsam-killed.
            if wouldLoad(model), memoryRefusal(for: model) != nil { return nil }
            do {
                try loadIfNeeded(model)
            } catch {
                return nil
            }
            bridge.reset()
            return bridge.complete(
                Self.prompt(for: completion, modelId: model.id),
                maxNewTokens: completion.maxTokens
            )
        }
    }

    /// The small tier gets the compact template: MNN-Pocket repeats the contact's own sentence
    /// when the full rule inventory precedes it (field report 2026-12-10). Any other model keeps
    /// the full prompt; a compact-less completion degrades to the full one.
    static func prompt(for completion: PopopxLocalAICompletion, modelId: String) -> String {
        modelId == pocketModelId ? (completion.compactPrompt ?? completion.prompt) : completion.prompt
    }

    /// Drops the conversation but keeps the weights mapped (memory warning). Fire-and-forget on
    /// the work queue: if a turn is mid-flight the reset runs right after it, and the caller —
    /// often the main thread — never waits.
    func releaseKVCache() {
        workQueue.async { [self] in
            bridge.reset()
        }
    }

    /// Drops the conversation, the weights and the decrypted copy (30 s background).
    func releaseAll() {
        workQueue.async { [self] in
            bridge.releaseSession()
            loadedModelId = nil
            manager.releaseWorkingDirectory()
        }
    }

    /// The model this rung would run right now. The resident model stays selected; otherwise the
    /// first installed model in preference order whose load fits the current free budget, so a
    /// 600 MB phone with the 1.7B and Pocket side by side still answers — with Pocket. Only when
    /// nothing fits does the first preferred model come back, which is the one the refusal names.
    /// Internal so a test can pin the selection without a load.
    func preferredInstalled() -> PopopxMNNInstalledModel? {
        let installed = manager.installed()
        guard !installed.isEmpty else { return nil }
        if let id = loadedModelId, let resident = installed[id] { return resident }
        let ordered = Self.preferredModelIds.compactMap { installed[$0] }
            + installed.values
                .filter { !Self.preferredModelIds.contains($0.id) }
                .sorted { $0.sealedAtMs > $1.sealedAtMs }
        let available = availableMemory()
        if let fitting = ordered.first(where: {
            PopopxMNNMemoryGate.admits(
                weights: $0.totalBytes,
                available: available,
                overhead: PopopxMNNMemoryGate.overhead(for: $0.id)
            )
        }) {
            return fitting
        }
        return ordered.first
    }

    private func wouldLoad(_ model: PopopxMNNInstalledModel) -> Bool {
        loadedModelId != model.id || !bridge.isLoaded()
    }

    /// The one silence the whisper bar can explain: a model is installed but cannot fit into the
    /// per-process memory budget right now. Nil when it fits, when it is already resident, or when
    /// the platform reports no limit — the gate must never block a device that is not at risk.
    func memoryRefusalReason() async -> String? {
        guard bridgeAvailable() else { return nil }
        return await onQueue { [self] in
            guard let model = preferredInstalled(), wouldLoad(model) else { return nil }
            return memoryRefusal(for: model)
        }
    }

    private func memoryRefusal(for model: PopopxMNNInstalledModel) -> String? {
        Self.memoryRefusal(
            displayName: model.displayName,
            weights: model.totalBytes,
            available: availableMemory(),
            modelId: model.id,
            pocket: Self.pocketSuggestion(manager: manager)
        )
    }

    /// What "use the light model instead" can honestly offer: the display name and the catalog's
    /// own byte size, so the sentence never carries a stale hard-coded number. Nil when the
    /// bundled catalog is unreadable — the refusal then falls back to the generic sentence.
    static func pocketSuggestion(manager: PopopxMNNModelManager) -> PocketSuggestion? {
        guard case let .success(models) = manager.catalog(),
              let entry = models.first(where: { $0.id == pocketModelId }) else { return nil }
        return PocketSuggestion(
            displayName: entry.displayName,
            sizeLabel: PopopxMNNModelSize.label(entry.totalBytes)
        )
    }

    struct PocketSuggestion: Equatable, Sendable {
        let displayName: String
        let sizeLabel: String
    }

    static func memoryRefusal(
        displayName: String,
        weights: Int64,
        available: Int64,
        modelId: String = "",
        pocket: PocketSuggestion? = nil
    ) -> String? {
        guard available > 0 else { return nil }
        let overhead = PopopxMNNMemoryGate.overhead(for: modelId)
        guard !PopopxMNNMemoryGate.admits(weights: weights, available: available, overhead: overhead) else { return nil }
        let formatter = ByteCountFormatter()
        formatter.countStyle = .memory
        formatter.allowedUnits = [.useGB, .useMB]
        if let pocket, modelId != pocketModelId {
            return String(
                format: NSLocalizedString(
                    "Not enough free running memory (RAM) for %@: about %@ needed, about %@ available. The lighter %@ stays ready in this situation — switch to it instead.",
                    comment: "local AI tier state: an installed MNN model exceeds the per-process memory limit; the fourth placeholder names the light fallback model"
                ),
                displayName,
                formatter.string(fromByteCount: PopopxMNNMemoryGate.requiredBytes(weights: weights, overhead: overhead)),
                formatter.string(fromByteCount: available),
                "\(pocket.displayName) (\(pocket.sizeLabel))"
            )
        }
        return String(
            format: NSLocalizedString(
                "Not enough free running memory (RAM) for %@: about %@ needed, about %@ available. Install the smaller model.",
                comment: "local AI tier state: an installed MNN model exceeds the per-process memory limit"
            ),
            displayName,
            formatter.string(fromByteCount: PopopxMNNMemoryGate.requiredBytes(weights: weights, overhead: overhead)),
            formatter.string(fromByteCount: available)
        )
    }

    /// Runs on `workQueue`.
    private func loadIfNeeded(_ model: PopopxMNNInstalledModel) throws {
        if loadedModelId == model.id, bridge.isLoaded() { return }
        bridge.releaseSession()
        loadedModelId = nil
        let directory = try manager.prepareWorkingDirectory(model.id)
        // The pre-load gate priced the decrypt tail up front; re-measure for real before handing
        // gigabytes of weights to MNN, so a state that drifted since the check is a refusal
        // instead of a jetsam kill (the 4B death measured at load-start, probe G3).
        guard PopopxMNNMemoryGate.loadFits(
            weights: model.totalBytes,
            available: availableMemory(),
            overhead: PopopxMNNMemoryGate.overhead(for: model.id)
        ) else {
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

    /// Hops `body` onto the engine queue and suspends the caller until it returns. The caller's
    /// executor — main actor included — stays free for the whole span; only this utility thread
    /// parks on the blocking bridge call. The continuation is resumed exactly once on every path.
    private func onQueue<T: Sendable>(_ body: @escaping @Sendable () -> T) async -> T {
        await withCheckedContinuation { continuation in
            workQueue.async {
                continuation.resume(returning: body())
            }
        }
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
