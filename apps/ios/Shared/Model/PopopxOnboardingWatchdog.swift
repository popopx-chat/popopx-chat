//
//  PopopxOnboardingWatchdog.swift
//  POPOPX (iOS)
//
//  Hard time limits for every onboarding step that can hold a spinner, plus the one
//  background starter that keeps first-launch onboarding from waiting on chat start.
//

import Foundation

enum PopopxWatchdogOutcome<T> {
    case success(T)
    case failed(Error)
    case timedOut

    var value: T? {
        if case let .success(v) = self { return v }
        return nil
    }
}

struct PopopxOnboardingTimeoutError: Error, LocalizedError {
    let step: String
    let seconds: Int
    var errorDescription: String? { "\(step) timed out after \(seconds) s" }
}

/// Runs one onboarding step under a deadline and retries it a bounded number of times.
/// The step itself is never cancelled (Core's own FFI fences bound it); a late answer is
/// discarded once the deadline has won, so the UI can always leave its loading state.
enum PopopxOnboardingWatchdog {
    static let stepTimeout: Duration = .seconds(8)
    static let stepAttempts = 2
    static let retryDelay: Duration = .milliseconds(250)

    static func run<T>(
        timeout: Duration = stepTimeout,
        attempts: Int = stepAttempts,
        retryDelay: Duration = retryDelay,
        operation: @escaping () async -> Result<T, Error>,
        onAttempt: @escaping (Int, PopopxWatchdogOutcome<T>) -> Void = { _, _ in }
    ) async -> PopopxWatchdogOutcome<T> {
        let total = max(1, attempts)
        var last: PopopxWatchdogOutcome<T> = .timedOut
        for attempt in 1...total {
            let outcome = await raceOnce(timeout: timeout, operation: operation)
            onAttempt(attempt, outcome)
            last = outcome
            if case .success = outcome { return outcome }
            if attempt < total {
                try? await Task.sleep(for: retryDelay)
            }
        }
        return last
    }

    static func raceOnce<T>(
        timeout: Duration,
        operation: @escaping () async -> Result<T, Error>
    ) async -> PopopxWatchdogOutcome<T> {
        await withCheckedContinuation { continuation in
            let race = PopopxWatchdogRace(continuation)
            Task {
                switch await operation() {
                case let .success(value): race.claim(.success(value))
                case let .failure(error): race.claim(.failed(error))
                }
            }
            Task {
                try? await Task.sleep(for: timeout)
                race.claim(.timedOut)
            }
        }
    }

    static func race<T>(
        timeout: Duration = stepTimeout,
        operation: @escaping () async throws -> T
    ) async -> PopopxWatchdogOutcome<T> {
        await raceOnce(timeout: timeout) {
            do { return .success(try await operation()) }
            catch { return .failure(error) }
        }
    }
}

/// A continuation may only be resumed once: the operation and the deadline race to be first.
private final class PopopxWatchdogRace<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var settled = false
    private let continuation: CheckedContinuation<PopopxWatchdogOutcome<T>, Never>

    init(_ continuation: CheckedContinuation<PopopxWatchdogOutcome<T>, Never>) {
        self.continuation = continuation
    }

    func claim(_ outcome: PopopxWatchdogOutcome<T>) {
        lock.lock()
        if settled {
            lock.unlock()
            return
        }
        settled = true
        lock.unlock()
        continuation.resume(returning: outcome)
    }
}

/// Starts the chat side of onboarding off the navigation path.
///
/// Screen 2 creates the local identity, pushes screen 3 immediately, and calls `startIfNeeded()`
/// so the FFI start chain (network config, user list, token, chat start) runs in the background.
/// Screen 4 waits for it with `waitStarted(timeout:)` before submitting conditions - and never
/// blocks on it: a failed or late start only logs, it does not hold the user on a spinner.
@MainActor
final class PopopxOnboardingRuntime {
    static let shared = PopopxOnboardingRuntime()

    private var startTask: Task<Bool, Never>?
    private(set) var isStarted = false
    /// True once `startIfNeeded()` actually launched a chain in this app session.
    private(set) var hasAttempted = false
    /// Set while the screen-4 completion chain runs, so a rebuilt view cannot start it twice.
    private(set) var finishInProgress = false
    /// Injectable for tests; production starts the chat through the fenced async chain.
    var startOperation: () async -> Bool = { await startChatForOnboardingAsync() }

    init() {}

    func beginFinish() -> Bool {
        guard !finishInProgress else { return false }
        finishInProgress = true
        return true
    }

    func endFinish() {
        finishInProgress = false
    }

    func startIfNeeded() {
        guard startTask == nil, !isStarted else { return }
        hasAttempted = true
        startTask = Task { [weak self] in
            guard let self else { return false }
            var started = false
            for attempt in 1...PopopxOnboardingWatchdog.stepAttempts {
                started = await self.startOperation()
                if started { break }
                if attempt < PopopxOnboardingWatchdog.stepAttempts {
                    try? await Task.sleep(for: PopopxOnboardingWatchdog.retryDelay)
                }
            }
            self.isStarted = started
            if !started { self.startTask = nil }
            return started
        }
    }

    func waitStarted(timeout: Duration = PopopxOnboardingWatchdog.stepTimeout) async -> Bool {
        if isStarted { return true }
        guard let startTask else { return false }
        let outcome = await PopopxOnboardingWatchdog.race(timeout: timeout) { await startTask.value }
        return outcome.value ?? false
    }
}
