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

struct PopopxOnboardingTimeoutError: Error, LocalizedError, CustomStringConvertible {
    let step: String
    let seconds: Int

    /// User-facing text: localized and free of the Swift struct dump that `String(describing:)`
    /// would otherwise put in the alert.
    var errorDescription: String? {
        switch step {
        case "createProfile":
            return NSLocalizedString(
                "Creating your encrypted profile is taking longer than expected. Please try again.",
                comment: "onboarding createProfile timeout"
            )
        default:
            return NSLocalizedString(
                "This step is taking longer than expected. Please try again.",
                comment: "onboarding step timeout"
            )
        }
    }

    /// Diagnostic form for logs only; never shown to the user.
    var description: String { "\(step) timed out after \(seconds) s" }
}

/// Runs one onboarding step under a deadline and retries it a bounded number of times.
/// The step itself is never cancelled (Core's own FFI fences bound it); a late answer is
/// discarded once the deadline has won, so the UI can always leave its loading state.
enum PopopxOnboardingWatchdog {
    /// Cold launch, the first encrypted database write, a full-resolution album avatar and Low
    /// Power Mode throttling can all overlap; the old 8 s deadline fired while the core was still
    /// completing a healthy `createActiveUser`.
    static let stepTimeout: Duration = .seconds(30)
    static let stepAttempts = 2
    static let retryDelay: Duration = .milliseconds(250)
    /// Silent `showActiveUser` polls while a local creation is in flight. The poll is single-flight
    /// (it awaits the previous query before sleeping again), so a blocked command lane never piles
    /// up active-user queries behind the creation.
    static let profilePollInterval: Duration = .milliseconds(500)
    /// A retry checks for an already-persisted matching active user before issuing another local
    /// create. Behind an abandoned slow command that pre-check must not eat the whole deadline.
    static let profilePreCheckTimeout: Duration = .seconds(2)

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

    /// Races an already-running unstructured task against a deadline WITHOUT cancelling it.
    /// The task stays alive after `.timedOut` so its eventual value can still be observed by a
    /// late-success watcher (profile creation relies on this).
    static func raceTask<T>(_ task: Task<T, Never>, timeout: Duration) async -> PopopxWatchdogOutcome<T> {
        await withCheckedContinuation { continuation in
            let race = PopopxWatchdogRace(continuation)
            Task {
                let value = await task.value
                race.claim(.success(value))
            }
            Task {
                try? await Task.sleep(for: timeout)
                race.claim(.timedOut)
            }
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

/// Holds back network observation / discovery until the local active user exists.
///
/// On a fresh install `createActiveUser` is a purely local encrypted-DB write, but the app's
/// `NWPathMonitor` callback would call `apiSetNetworkInfo` synchronously on the same core the
/// moment it starts, and the mesh state monitor starts another path monitor at launch. Both are
/// deferred while the gate is held: the onboarding profile creation runs alone, and releasing the
/// gate runs every deferred start on the main queue. An existing active user releases it from
/// `initializeChat` before the network monitor is (re)started.
final class PopopxOnboardingLocalCreationGate: @unchecked Sendable {
    static let shared = PopopxOnboardingLocalCreationGate()

    private let lock = NSLock()
    private var deferred: Bool
    private var pending: [() -> Void] = []

    init(deferred: Bool = true) {
        self.deferred = deferred
    }

    var isDeferred: Bool {
        lock.lock()
        defer { lock.unlock() }
        return deferred
    }

    /// Runs `action` on the main queue as soon as the gate opens. If the gate is already open,
    /// the action is scheduled immediately.
    func whenReleased(_ action: @escaping () -> Void) {
        lock.lock()
        if deferred {
            pending.append(action)
            lock.unlock()
            return
        }
        lock.unlock()
        DispatchQueue.main.async(execute: action)
    }

    func release() {
        lock.lock()
        guard deferred else {
            lock.unlock()
            return
        }
        deferred = false
        let actions = pending
        pending.removeAll()
        lock.unlock()
        for action in actions {
            DispatchQueue.main.async(execute: action)
        }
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

private enum PopopxProfileCreationEvent {
    case created(User)
    case failed(Error)
}

@MainActor
private final class PopopxProfileCreationSession {
    let continuation: AsyncStream<PopopxProfileCreationEvent>.Continuation
    let createTask: Task<Void, Never>
    let pollTask: Task<Void, Never>
    var lateTask: Task<Void, Never>?

    init(
        continuation: AsyncStream<PopopxProfileCreationEvent>.Continuation,
        createTask: Task<Void, Never>,
        pollTask: Task<Void, Never>
    ) {
        self.continuation = continuation
        self.createTask = createTask
        self.pollTask = pollTask
    }
}

/// Screen 2's profile-creation state machine: the loading latch, the 30 s watchdog, the silent
/// 0.5 s active-user poll and the late-success recovery all live in one object, so the view only
/// mirrors `isLoading`.
///
/// One run:
///  1. checks the already-persisted active user (bounded by `profilePreCheckTimeout`) and adopts
///     it when it matches the onboarding profile;
///  2. launches a single unstructured local `createActiveUser` task (never cancelled by the
///     watchdog) and a single-flight `showActiveUser` poll task;
///  3. waits for the first result (create response, poll hit or error) against the 30 s watchdog;
///  4. on timeout, keeps the create and poll alive and attaches a late watcher to the SAME event
///     consumer, so a success at 31 s (or later) still calls `onLateSuccess` and advances the UI
///     without showing an error box;
///  5. on a retry after a timeout, if the profile carries an avatar, creates with `image = nil`
///     (fast local identity) and reports `usedFastFallback` so the caller can backfill the avatar
///     with `apiUpdateProfile` once the chat/runtime is up.
@MainActor
final class PopopxOnboardingProfileCreation: ObservableObject {
    @Published private(set) var isLoading = false
    private(set) var hasTimedOut = false
    private(set) var lastRunUsedFastFallback = false
    private var activeSession: PopopxProfileCreationSession?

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

    /// Screen 2's end-to-end creation behind one loading latch. Returns nil only when another
    /// run already owns the latch. A `.timedOut` return leaves the underlying local write and
    /// the silent poll alive; a later matching active user invokes `onLateSuccess` on the main
    /// actor and can no longer produce a duplicate alert.
    func runProfileCreation(
        profile: Profile,
        timeout: Duration = PopopxOnboardingWatchdog.stepTimeout,
        pollInterval: Duration = PopopxOnboardingWatchdog.profilePollInterval,
        preCheckTimeout: Duration = PopopxOnboardingWatchdog.profilePreCheckTimeout,
        create: @escaping (Profile) async throws -> User,
        activeUser: @escaping () async throws -> User?,
        onLateSuccess: @escaping @MainActor (User, Bool) -> Void = { _, _ in },
        onAttempt: @escaping (Int, PopopxWatchdogOutcome<User>) -> Void = { _, _ in }
    ) async -> PopopxWatchdogOutcome<User>? {
        guard !isLoading else { return nil }
        isLoading = true
        defer { isLoading = false }

        let useFastFallback = hasTimedOut && profile.image != nil
        let isRetry = hasTimedOut
        lastRunUsedFastFallback = useFastFallback
        let creationProfile = useFastFallback
            ? Self.fastFallbackProfile(from: profile)
            : profile

        let outcome = await runSession(
            profile: profile,
            creationProfile: creationProfile,
            useFastFallback: useFastFallback,
            isRetry: isRetry,
            timeout: timeout,
            pollInterval: pollInterval,
            preCheckTimeout: preCheckTimeout,
            create: create,
            activeUser: activeUser,
            onLateSuccess: onLateSuccess,
            onAttempt: onAttempt
        )
        switch outcome {
        case .success:
            hasTimedOut = false
        case .timedOut:
            hasTimedOut = true
        case .failed:
            break
        }
        return outcome
    }

    private func runSession(
        profile: Profile,
        creationProfile: Profile,
        useFastFallback: Bool,
        isRetry: Bool,
        timeout: Duration,
        pollInterval: Duration,
        preCheckTimeout: Duration,
        create: @escaping (Profile) async throws -> User,
        activeUser: @escaping () async throws -> User?,
        onLateSuccess: @escaping @MainActor (User, Bool) -> Void,
        onAttempt: @escaping (Int, PopopxWatchdogOutcome<User>) -> Void
    ) async -> PopopxWatchdogOutcome<User> {
        closeActiveSession()

        if let existing = await Self.activeUserWithin(
            timeout: preCheckTimeout,
            activeUser: activeUser
        ), Self.profileMatchesForRun(
            existing,
            profile,
            ignoreImage: useFastFallback,
            isRetry: isRetry
        ) {
            onAttempt(1, .success(existing))
            return .success(existing)
        }

        let (stream, continuation) = AsyncStream<PopopxProfileCreationEvent>.makeStream(
            bufferingPolicy: .bufferingNewest(1)
        )

        let createTask = Task.detached(priority: .userInitiated) {
            do {
                let user = try await create(creationProfile)
                continuation.yield(.created(user))
            } catch let error as ChatError {
                if case .error(.userExists) = error,
                   let existing = try? await activeUser(),
                   PopopxOnboardingProfileCreation.profileHasSameDisplayName(existing, profile) {
                    continuation.yield(.created(existing))
                } else {
                    continuation.yield(.failed(error))
                }
            } catch {
                continuation.yield(.failed(error))
            }
            continuation.finish()
        }

        let pollTask = Task.detached(priority: .utility) {
            while !Task.isCancelled {
                try? await Task.sleep(for: pollInterval)
                if Task.isCancelled { break }
                guard let existing = try? await activeUser() else { continue }
                if PopopxOnboardingProfileCreation.profileHasSameDisplayName(existing, profile) {
                    continuation.yield(.created(existing))
                    continuation.finish()
                    return
                }
            }
        }

        let eventTask = Task<PopopxProfileCreationEvent?, Never> {
            var iterator = stream.makeAsyncIterator()
            return await iterator.next()
        }

        let session = PopopxProfileCreationSession(
            continuation: continuation,
            createTask: createTask,
            pollTask: pollTask
        )
        activeSession = session

        let eventOutcome = await PopopxOnboardingWatchdog.raceTask(eventTask, timeout: timeout)
        switch eventOutcome {
        case let .success(event):
            let outcome: PopopxWatchdogOutcome<User>
            if let event {
                switch event {
                case let .created(user):
                    outcome = .success(user)
                case let .failed(error):
                    outcome = .failed(error)
                }
            } else {
                outcome = .failed(RuntimeError("profile creation ended without a result"))
            }
            closeActiveSession()
            onAttempt(1, outcome)
            return outcome
        case .timedOut:
            let lateTask = Task { @MainActor [weak self] in
                let event = await eventTask.value
                guard !Task.isCancelled, let self else { return }
                guard let event else { return }
                guard self.activeSession === session, !Task.isCancelled else { return }
                switch event {
                case let .created(user):
                    self.hasTimedOut = false
                    self.closeActiveSession(cancelLate: false)
                    onLateSuccess(user, useFastFallback)
                case .failed:
                    self.closeActiveSession(cancelLate: false)
                }
            }
            session.lateTask = lateTask
            onAttempt(1, .timedOut)
            return .timedOut
        case let .failed(error):
            closeActiveSession()
            onAttempt(1, .failed(error))
            return .failed(error)
        }
    }

    private func closeActiveSession(cancelLate: Bool = true) {
        guard let session = activeSession else { return }
        activeSession = nil
        if cancelLate {
            session.lateTask?.cancel()
        }
        session.pollTask.cancel()
        session.continuation.finish()
        // The unstructured create task is deliberately NOT cancelled: its local write may still
        // persist the active user, which the next run's pre-check can adopt.
    }

    /// Bounded pre-check / recovery query. A timed-out query is abandoned by the race and cannot
    /// produce a late UI effect.
    nonisolated static func activeUserWithin(
        timeout: Duration,
        activeUser: @escaping () async throws -> User?
    ) async -> User? {
        let outcome = await PopopxOnboardingWatchdog.race(timeout: timeout) { () async throws -> User? in
            try await activeUser()
        }
        if case let .success(value) = outcome { return value }
        return nil
    }

    nonisolated static func fastFallbackProfile(from profile: Profile) -> Profile {
        var fast = profile
        fast.image = nil
        return fast
    }

    nonisolated static func profileHasSameDisplayName(_ user: User, _ profile: Profile) -> Bool {
        user.displayName == profile.displayName
    }

    /// A retry after a timeout only needs the persisted user to be the one this onboarding
    /// created (same display name, the core's duplicate check); optional fields the user may
    /// have edited before retrying must not turn an idempotent recovery into a duplicate-name
    /// dead end. The first attempt keeps the strict comparison.
    nonisolated static func profileMatchesForRun(
        _ user: User,
        _ profile: Profile,
        ignoreImage: Bool,
        isRetry: Bool
    ) -> Bool {
        isRetry
            ? profileHasSameDisplayName(user, profile)
            : profileMatches(user, profile, ignoreImage: ignoreImage)
    }

    nonisolated static func profileMatches(_ user: User, _ profile: Profile, ignoreImage: Bool = false) -> Bool {
        user.displayName == profile.displayName
            && user.fullName == profile.fullName
            && normalizedOptional(user.shortDescr) == normalizedOptional(profile.shortDescr)
            && normalizedOptional(user.profileDescription) == normalizedOptional(profile.description)
            && (ignoreImage || user.image == profile.image)
    }

    nonisolated private static func normalizedOptional(_ value: String?) -> String? {
        guard let value, !value.isEmpty else { return nil }
        return value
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
    nonisolated static let fallbackDeadline: Duration = .milliseconds(600)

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
