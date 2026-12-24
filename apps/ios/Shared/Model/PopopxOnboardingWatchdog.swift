//
//  PopopxOnboardingWatchdog.swift
//  POPOPX (iOS)
//
//  Hard time limits for every onboarding step that can hold a spinner, plus the one
//  background starter that keeps first-launch onboarding from waiting on chat start.
//

import Foundation
import Combine
import POPOPXChat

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

/// Screen 2's profile-creation state machine: the loading latch and the watchdog in one object,
/// so the view only mirrors `isLoading`. Every way a creation run can end returns the latch to
/// idle on the main actor: success, failure, timeout, and a duplicate tap while a run is in
/// flight (rejected, never queued). A late answer from a run that already timed out is
/// discarded by the watchdog's once claim and never touches the latch.
@MainActor
final class PopopxOnboardingProfileCreation: ObservableObject {
    @Published private(set) var isLoading = false

    /// Runs one creation attempt behind the watchdog. Returns nil when a run is already in
    /// flight, so a double tap - or a button rebuilt around a system dialog - can never start
    /// a second one. `defer` clears the latch on every path out.
    func run(
        timeout: Duration = PopopxOnboardingWatchdog.stepTimeout,
        attempts: Int = PopopxOnboardingWatchdog.stepAttempts,
        retryDelay: Duration = PopopxOnboardingWatchdog.retryDelay,
        operation: @escaping () async -> Result<User, Error>,
        onAttempt: @escaping (Int, PopopxWatchdogOutcome<User>) -> Void = { _, _ in }
    ) async -> PopopxWatchdogOutcome<User>? {
        guard !isLoading else { return nil }
        isLoading = true
        defer { isLoading = false }
        return await PopopxOnboardingWatchdog.run(
            timeout: timeout,
            attempts: attempts,
            retryDelay: retryDelay,
            operation: operation,
            onAttempt: onAttempt
        )
    }

    /// One creation attempt as screen 2 runs it: the local `createActiveUser` command, with a
    /// retry that meets `userExists` adopting the active user a timed-out earlier attempt may
    /// have created. Entirely local - no network call is made here.
    static func attempt(
        create: () async throws -> User,
        activeUser: () async throws -> User?
    ) async -> Result<User, Error> {
        do {
            return .success(try await create())
        } catch let error as ChatError {
            if case .error(.userExists) = error, let existing = try? await activeUser() {
                return .success(existing)
            }
            return .failure(error)
        } catch {
            return .failure(error)
        }
    }
}

/// The fourth screen's finish hand-off: the one place that flips onboarding to complete.
///
/// The persisted default is written first, so a relaunch always recovers. The live stage swap
/// must not depend on UIKit invoking the dismissal completion - a root controller with nothing
/// presented, a hierarchy rebuilt around a system alert, or a scene that went inactive at the
/// wrong moment can all swallow it - so a deadline fallback applies the same once-only swap.
/// Both paths hop to the main actor explicitly.
@MainActor
final class PopopxOnboardingCompletion {
    static let shared = PopopxOnboardingCompletion()

    /// Long enough for a synchronous sheet dismissal to call back; short enough that a lost
    /// completion can never hold the user on the fourth screen.
    static let fallbackDeadline: Duration = .milliseconds(600)

    private(set) var isCompleted = false

    /// Finishes onboarding exactly once. `persist` records the stage; the stage swap runs on
    /// the main actor through whichever comes first: the `dismiss` completion or `deadline`.
    func complete(
        persist: () -> Void,
        dismiss: (@escaping () -> Void) -> Void,
        applyStage: @escaping @MainActor () -> Void,
        deadline: Duration = PopopxOnboardingCompletion.fallbackDeadline
    ) {
        guard !isCompleted else { return }
        isCompleted = true
        persist()
        let claim = PopopxCompletionClaim()
        let apply: () -> Void = {
            claim.claim {
                Task { @MainActor in applyStage() }
            }
        }
        dismiss(apply)
        Task {
            try? await Task.sleep(for: deadline)
            apply()
        }
    }

    /// Re-applies the stored completion while the live stage still sits on an onboarding step:
    /// the fourth screen appearing again after a rebuilt view, or the scene returning to
    /// `.active` after a system alert interrupted its lifecycle. The persisted default is the
    /// record that onboarding finished, so the stage follows it and the user enters the app.
    @discardableResult
    static func recoverIfCompleted(
        stored: () -> OnboardingStage = { onboardingStageDefault.get() },
        currentUser: () -> Bool = { ChatModel.shared.currentUser != nil },
        currentStage: () -> OnboardingStage? = { ChatModel.shared.onboardingStage },
        applyStage: @MainActor (OnboardingStage) -> Void = { ChatModel.shared.onboardingStage = $0 }
    ) -> Bool {
        guard stored() == .onboardingComplete, currentUser(),
              let stage = currentStage(), stage != .onboardingComplete else { return false }
        applyStage(.onboardingComplete)
        return true
    }
}

/// The dismissal callback and the fallback deadline race to finish onboarding; the first
/// claim wins and every later one is a no-op.
private final class PopopxCompletionClaim: @unchecked Sendable {
    private let lock = NSLock()
    private var claimed = false

    func claim(_ apply: () -> Void) {
        lock.lock()
        if claimed {
            lock.unlock()
            return
        }
        claimed = true
        lock.unlock()
        apply()
    }
}
