//
//  HaskellFFIExecutor.swift
//  POPOPX
//
//  The serial command lane every asynchronous chat-core call goes through. Before this file the
//  async wrappers resumed their continuations on whichever cooperative-pool thread happened to
//  pick the task up and then blocked that thread inside the C call for up to 15 s — under load
//  the pool starves and Swift concurrency has no thread left to schedule anything on. A serial
//  queue with an explicit floor does the same work on a thread nobody else owns.
//
//  The receive path is deliberately NOT here: its loop lives on its own thread
//  (`PopopxRecvLaneThread`), because a 15 s receive wait sharing a lane with sends would delay
//  every outgoing command by up to the same 15 s.
//

import Foundation
import POPOPXChat

/// One resume authority shared by a lane job and its fence.
private final class OnceGate: @unchecked Sendable {
    private let lock = NSLock()
    private var done = false
    private var cancelFence: (() -> Void)?

    /// Runs `body` only for the first claimant; later callers are dropped.
    func claim() -> Bool {
        lock.lock()
        if done {
            lock.unlock()
            return false
        }
        done = true
        let cancel = cancelFence
        cancelFence = nil
        lock.unlock()
        cancel?()
        return true
    }

    /// Registers the fence's cancel action; runs it immediately when the job already won.
    func setCancel(_ action: @escaping () -> Void) {
        lock.lock()
        if done {
            lock.unlock()
            action()
            return
        }
        cancelFence = action
        lock.unlock()
    }
}

final class HaskellFFIExecutor: @unchecked Sendable {
    static let shared = HaskellFFIExecutor()

    private let commandQueue = DispatchQueue(
        label: "com.popopxchat.popopx.ffi.command",
        qos: .userInitiated
    )

    /// Separate from the command lane on purpose: a receive wait can hold its thread for the
    /// core's full 15 s, and sends issued during a migration must not queue behind it. Only the
    /// device-migration flows use this lane, and only one migration can run at a time.
    private let waiterQueue = DispatchQueue(
        label: "com.popopxchat.popopx.ffi.waiter",
        qos: .userInitiated
    )

    private let initLock = NSLock()
    private var initTask: Task<Void, Never>?
    private var initialized = false

    private init() {}

    // MARK: - RTS initialisation (app process only)

    /// Starts the one allowed `haskell_init()` and returns immediately.
    ///
    /// `App.init` used to `sync` this onto a background queue so the first frame waited for the
    /// runtime; nothing before the first chat-core call needs it, so the wait now lives at the
    /// call sites instead of on the launch path. The notification service and share extension are
    /// separate processes with their own entry points and keep their synchronous init.
    func beginInitialization() {
        _ = initializationTask()
    }

    /// Async barrier: every lane entry awaits this before touching the core.
    func awaitInitialization() async {
        await initializationTask().value
    }

    /// Blocking barrier for the legacy synchronous entry points. Those callers already block a
    /// thread by design; what must not happen is one of them running before the runtime exists.
    func ensureInitializedSync() {
        if isInitialized() { return }
        let task = initializationTask()
        let sem = DispatchSemaphore(value: 0)
        Task.detached { await task.value; sem.signal() }
        sem.wait()
    }

    private func isInitialized() -> Bool {
        initLock.lock(); defer { initLock.unlock() }
        return initialized
    }

    private func initializationTask() -> Task<Void, Never> {
        initLock.lock(); defer { initLock.unlock() }
        if let task = initTask { return task }
        let task = Task.detached(priority: .userInitiated) {
            haskell_init()
            self.initLock.lock()
            self.initialized = true
            self.initLock.unlock()
        }
        initTask = task
        return task
    }

    // MARK: - Command lane

    /// Runs one synchronous chat-core call on the serial command lane, fenced by `fence`.
    ///
    /// The fence only fires when the core wedged its own thread — a healthy call returns within
    /// `PopopxTimeouts.ffiInternalMicros` (15 s), well below it. A fired fence abandons the result
    /// and throws; the wedged job keeps the lane, exactly as a real wedged thread would, and the
    /// next command waits behind it.
    func runCommand<T>(
        _ operation: String,
        fence: Duration = PopopxTimeouts.ffiFence,
        _ work: @escaping @Sendable () throws -> T
    ) async throws -> T {
        try await run(operation, on: commandQueue, fence: fence, work)
    }

    /// Runs one blocking receive wait on the migration lane (see `waiterQueue`).
    func runWaiter<T>(
        _ operation: String,
        fence: Duration = PopopxTimeouts.ffiFence,
        _ work: @escaping @Sendable () throws -> T
    ) async throws -> T {
        try await run(operation, on: waiterQueue, fence: fence, work)
    }

    private func run<T>(
        _ operation: String,
        on queue: DispatchQueue,
        fence: Duration,
        _ work: @escaping @Sendable () throws -> T
    ) async throws -> T {
        let gate = OnceGate()
        return try await withCheckedThrowingContinuation { (cont: CheckedContinuation<T, Error>) in
            queue.async {
                self.ensureInitializedSync()
                let result = Result { try work() }
                if gate.claim() {
                    cont.resume(with: result)
                }
            }
            let fenceTask = Task.detached {
                do {
                    try await Task.sleep(for: fence)
                } catch {
                    return
                }
                if gate.claim() {
                    cont.resume(throwing: PopopxDeadlineExceeded(
                        operation: operation,
                        seconds: PopopxTimeouts.seconds(fence)
                    ))
                }
            }
            gate.setCancel { fenceTask.cancel() }
        }
    }
}

/// The blocking receive lane used by `ChatReceiver` (and only it).
///
/// One dedicated thread blocks inside `recvPOPOPXMsg` for up to the core's 15 s wait, yields
/// whatever came back into an `AsyncStream`, and repeats. `stop()` only flips a switch: the lane
/// survives a background/foreground cycle without the spawn/teardown race a dying thread would
/// create, and an idle-but-stopped lane costs one 50 ms sleep per cycle.
final class PopopxRecvLaneThread: @unchecked Sendable {
    static let shared = PopopxRecvLaneThread()

    private let lock = NSLock()
    private var running = false
    private var thread: Thread?
    private var continuation: AsyncStream<APIResult<ChatEvent>>.Continuation?

    private init() {}

    func stream() -> AsyncStream<APIResult<ChatEvent>> {
        lock.lock()
        defer { lock.unlock() }
        if let existing = continuation {
            _ = existing
            return makeStreamLocked(replacing: existing)
        }
        return makeStreamLocked(replacing: nil)
    }

    private func makeStreamLocked(replacing old: AsyncStream<APIResult<ChatEvent>>.Continuation?) -> AsyncStream<APIResult<ChatEvent>> {
        // Callers hold `lock`. One stream per lifetime of the app is the intended use; a second
        // `stream()` finishes the old one so no consumer is left waiting on a dead continuation.
        old?.finish()
        var captured: AsyncStream<APIResult<ChatEvent>>.Continuation!
        let stream = AsyncStream<APIResult<ChatEvent>> { captured = $0 }
        continuation = captured
        return stream
    }

    func start() {
        lock.lock()
        running = true
        let needThread = thread == nil
        if needThread {
            let t = Thread { [weak self] in self?.loop() }
            t.name = "com.popopxchat.popopx.ffi.recv"
            t.qualityOfService = .userInitiated
            thread = t
            lock.unlock()
            t.start()
        } else {
            lock.unlock()
        }
    }

    func stop() {
        lock.lock()
        running = false
        lock.unlock()
    }

    private func loop() {
        while true {
            lock.lock()
            let go = running
            lock.unlock()
            if !go {
                Thread.sleep(forTimeInterval: PopopxTimeouts.recvLaneIdlePoll)
                continue
            }
            let event: APIResult<ChatEvent>? = withBGTask(bgDelay: msgDelay) {
                recvPOPOPXMsg(nil)
            }
            // The continuation is read after the blocking wait, so a stop/start cycle that
            // replaced the stream during the wait cannot route this event to a dead consumer.
            lock.lock()
            let still = running
            let cont = continuation
            lock.unlock()
            if still, let event {
                cont?.yield(event)
            }
            Thread.sleep(forTimeInterval: PopopxTimeouts.recvPollPause)
        }
    }
}
