//
//  PopopxOnboardingWatchdogTests.swift
//  POPOPX Snapshot
//
//  Pins the onboarding hard-timeout guard (App Store review 1.2.0: first launch stuck on
//  the loading spinner): the deadline releases the caller even when the operation never
//  answers, retries are bounded and reported, and the onboarding runtime starts the chat
//  in the background once, retrying after a failure, without holding the UI.
//

import XCTest
import UIKit
@testable import POPOPXChat
@testable import POPOPX

private final class PopopxTestAttemptCounter: @unchecked Sendable {
    private let lock = NSLock()
    private var value = 0

    func next() -> Int {
        lock.lock()
        defer { lock.unlock() }
        value += 1
        return value
    }

    var count: Int {
        lock.lock()
        defer { lock.unlock() }
        return value
    }
}

private final class PopopxLockedBox<Value>: @unchecked Sendable {
    private let lock = NSLock()
    private var value: Value

    init(_ value: Value) {
        self.value = value
    }

    func get() -> Value {
        lock.lock()
        defer { lock.unlock() }
        return value
    }

    func set(_ newValue: Value) {
        lock.lock()
        value = newValue
        lock.unlock()
    }
}

private final class PopopxProfileRecorder: @unchecked Sendable {
    private let lock = NSLock()
    private var values: [Profile] = []

    func append(_ profile: Profile) {
        lock.lock()
        values.append(profile)
        lock.unlock()
    }

    var all: [Profile] {
        lock.lock()
        defer { lock.unlock() }
        return values
    }
}

private func popopxSeconds(_ duration: Duration) -> Double {
    let components = duration.components
    return Double(components.seconds) + Double(components.attoseconds) / 1e18
}

private func popopxUser(
    for profile: Profile,
    displayName: String? = nil,
    image: String? = nil,
    overrideImage: Bool = false
) -> User {
    var user = User.sampleData
    user.profile.displayName = displayName ?? profile.displayName
    user.profile.fullName = profile.fullName
    user.profile.shortDescr = profile.shortDescr
    user.profile.description = profile.description
    user.profile.image = overrideImage ? image : profile.image
    return user
}

private func popopxNoiseImage(width: Int, height: Int, seed initialSeed: UInt32 = 0x9E3779B9) -> UIImage {
    var pixels = [UInt8](repeating: 0, count: width * height * 4)
    var seed = initialSeed
    for index in stride(from: 0, to: pixels.count, by: 4) {
        seed = seed &* 1_664_525 &+ 1_013_904_223
        pixels[index] = UInt8(truncatingIfNeeded: seed >> 24)
        pixels[index + 1] = UInt8(truncatingIfNeeded: seed >> 16)
        pixels[index + 2] = UInt8(truncatingIfNeeded: seed >> 8)
        pixels[index + 3] = 255
    }
    let provider = CGDataProvider(data: Data(pixels) as CFData)!
    let colorSpace = CGColorSpaceCreateDeviceRGB()
    let bitmapInfo = CGBitmapInfo(rawValue: CGImageAlphaInfo.premultipliedLast.rawValue)
    let cgImage = CGImage(
        width: width,
        height: height,
        bitsPerComponent: 8,
        bitsPerPixel: 32,
        bytesPerRow: width * 4,
        space: colorSpace,
        bitmapInfo: bitmapInfo,
        provider: provider,
        decode: nil,
        shouldInterpolate: true,
        intent: .defaultIntent
    )!
    return UIImage(cgImage: cgImage)
}

final class PopopxOnboardingWatchdogTests: XCTestCase {
    func testWatchdogBudgetsAreTheAgreedConstants() {
        XCTAssertEqual(PopopxOnboardingWatchdog.stepTimeout, .seconds(30))
        XCTAssertEqual(PopopxOnboardingWatchdog.stepAttempts, 2)
        XCTAssertEqual(PopopxOnboardingWatchdog.retryDelay, .milliseconds(250))
        XCTAssertEqual(PopopxOnboardingWatchdog.profilePollInterval, .milliseconds(500))
        XCTAssertEqual(PopopxOnboardingWatchdog.profilePreCheckTimeout, .seconds(2))
    }

    func testOutcomeValueExposesOnlySuccess() {
        XCTAssertEqual(PopopxWatchdogOutcome<Int>.success(3).value, 3)
        XCTAssertNil(PopopxWatchdogOutcome<Int>.failed(RuntimeError("e")).value)
        XCTAssertNil(PopopxWatchdogOutcome<Int>.timedOut.value)
    }

    func testTimeoutErrorDescriptionIsFriendlyLocalizedCopy() {
        let error = PopopxOnboardingTimeoutError(step: "createProfile", seconds: 30)
        let description = error.errorDescription ?? ""
        XCTAssertFalse(description.isEmpty)
        XCTAssertFalse(description.contains("PopopxOnboardingTimeoutError"), "the raw struct must never reach the user")
        XCTAssertFalse(description.contains("createProfile"))
        XCTAssertFalse(description.contains("timed out"))
        XCTAssertEqual(
            description,
            NSLocalizedString(
                "Creating your encrypted profile is taking longer than expected. Please try again.",
                comment: "onboarding createProfile timeout"
            )
        )
        XCTAssertEqual(error.description, "createProfile timed out after 30 s", "the diagnostic description stays available for logs")

        let generic = PopopxOnboardingTimeoutError(step: "acceptConditions", seconds: 30)
        XCTAssertEqual(
            generic.errorDescription,
            NSLocalizedString(
                "This step is taking longer than expected. Please try again.",
                comment: "onboarding step timeout"
            )
        )
        XCTAssertEqual(generic.description, "acceptConditions timed out after 30 s")
    }

    func testRaceReturnsTheOperationValueBeforeTheDeadline() async {
        let outcome = await PopopxOnboardingWatchdog.race(timeout: .seconds(1)) { "ready" }
        XCTAssertEqual(outcome.value, "ready")
    }

    func testRaceReturnsTimedOutWhenTheOperationHangs() async {
        let outcome = await PopopxOnboardingWatchdog.race(timeout: .milliseconds(50)) { () -> String in
            try? await Task.sleep(for: .seconds(2))
            return "late"
        }
        if case .timedOut = outcome {
            XCTAssertNil(outcome.value)
        } else {
            XCTFail("the deadline must win over a hanging operation, got \(outcome)")
        }
    }

    func testRaceReportsAFailureBeforeTheDeadline() async {
        let outcome = await PopopxOnboardingWatchdog.race(timeout: .seconds(1)) { () async throws -> Int in
            throw RuntimeError("boom")
        }
        if case .failed = outcome {
            XCTAssertNil(outcome.value)
        } else {
            XCTFail("a thrown error must surface as .failed, got \(outcome)")
        }
    }

    func testRunRetriesUntilSuccessAndReportsEachAttempt() async {
        let counter = PopopxTestAttemptCounter()
        var attempts: [(Int, String)] = []
        let outcome = await PopopxOnboardingWatchdog.run(
            timeout: .seconds(1),
            attempts: 3,
            retryDelay: .milliseconds(10),
            operation: {
                let attempt = counter.next()
                return attempt == 1 ? .failure(RuntimeError("first attempt")) : .success("ok")
            },
            onAttempt: { attempt, outcome in
                switch outcome {
                case .success: attempts.append((attempt, "success"))
                case .failed: attempts.append((attempt, "failed"))
                case .timedOut: attempts.append((attempt, "timedOut"))
                }
            }
        )
        XCTAssertEqual(outcome.value, "ok")
        XCTAssertEqual(attempts.map(\.0), [1, 2])
        XCTAssertEqual(attempts.map(\.1), ["failed", "success"])
        XCTAssertEqual(counter.count, 2)
    }

    func testRunStopsAfterTheAttemptBudgetAndKeepsTheFailure() async {
        let counter = PopopxTestAttemptCounter()
        let outcome = await PopopxOnboardingWatchdog.run(
            timeout: .seconds(1),
            attempts: 2,
            retryDelay: .milliseconds(10),
            operation: { () -> Result<Int, Error> in
                _ = counter.next()
                return .failure(RuntimeError("still broken"))
            }
        )
        if case .failed = outcome {
            XCTAssertNil(outcome.value)
        } else {
            XCTFail("the last failure must be returned, got \(outcome)")
        }
        XCTAssertEqual(counter.count, 2, "exactly the configured number of attempts")
    }

    func testRunTimesOutEachAttemptThatNeverAnswers() async {
        let counter = PopopxTestAttemptCounter()
        var timedOutAttempts: [Int] = []
        let outcome = await PopopxOnboardingWatchdog.run(
            timeout: .milliseconds(40),
            attempts: 2,
            retryDelay: .milliseconds(10),
            operation: { () -> Result<Int, Error> in
                _ = counter.next()
                try? await Task.sleep(for: .seconds(2))
                return .success(1)
            },
            onAttempt: { attempt, outcome in
                if case .timedOut = outcome { timedOutAttempts.append(attempt) }
            }
        )
        if case .timedOut = outcome {
            XCTAssertNil(outcome.value)
        } else {
            XCTFail("hanging attempts must end in .timedOut, got \(outcome)")
        }
        XCTAssertEqual(counter.count, 2)
        XCTAssertEqual(timedOutAttempts, [1, 2])
    }

    @MainActor
    func testRuntimeStartsOnceAndReportsStarted() async {
        let runtime = PopopxOnboardingRuntime()
        let counter = PopopxTestAttemptCounter()
        runtime.startOperation = {
            _ = counter.next()
            return true
        }
        runtime.startIfNeeded()
        runtime.startIfNeeded()
        let started = await runtime.waitStarted(timeout: .seconds(2))
        XCTAssertTrue(started)
        XCTAssertTrue(runtime.isStarted)
        XCTAssertTrue(runtime.hasAttempted)
        XCTAssertEqual(counter.count, 1, "a second startIfNeeded must not start a second chain")
    }

    @MainActor
    func testRuntimeRetriesAFailedStart() async {
        let runtime = PopopxOnboardingRuntime()
        let counter = PopopxTestAttemptCounter()
        runtime.startOperation = { counter.next() >= 2 }
        runtime.startIfNeeded()
        let started = await runtime.waitStarted(timeout: .seconds(2))
        XCTAssertTrue(started)
        XCTAssertTrue(runtime.isStarted)
        XCTAssertEqual(counter.count, 2)
    }

    @MainActor
    func testRuntimeCanTryAgainAfterAllAttemptsFail() async {
        let runtime = PopopxOnboardingRuntime()
        let counter = PopopxTestAttemptCounter()
        runtime.startOperation = {
            _ = counter.next()
            return false
        }
        runtime.startIfNeeded()
        let started = await runtime.waitStarted(timeout: .seconds(2))
        XCTAssertFalse(started)
        XCTAssertFalse(runtime.isStarted)
        XCTAssertEqual(counter.count, 2, "the start chain is bounded to stepAttempts")

        runtime.startOperation = { true }
        runtime.startIfNeeded()
        let retried = await runtime.waitStarted(timeout: .seconds(2))
        XCTAssertTrue(retried, "a failed chain clears itself so a later call can retry")
    }

    @MainActor
    func testRuntimeWaitStartedWithoutStartReturnsFalse() async {
        let runtime = PopopxOnboardingRuntime()
        let started = await runtime.waitStarted(timeout: .milliseconds(50))
        XCTAssertFalse(started)
        XCTAssertFalse(runtime.hasAttempted)
    }

    @MainActor
    func testRuntimeWaitStartedTimesOutForAHangingStart() async {
        let runtime = PopopxOnboardingRuntime()
        runtime.startOperation = {
            try? await Task.sleep(for: .seconds(2))
            return true
        }
        runtime.startIfNeeded()
        let started = await runtime.waitStarted(timeout: .milliseconds(50))
        XCTAssertFalse(started, "waitStarted must return at its deadline, not wait for the start")
    }

    @MainActor
    func testFinishGuardAllowsOnlyOneCompletionChain() {
        let runtime = PopopxOnboardingRuntime()
        XCTAssertTrue(runtime.beginFinish())
        XCTAssertFalse(runtime.beginFinish())
        runtime.endFinish()
        XCTAssertTrue(runtime.beginFinish(), "the guard reopens when the chain finishes")
        runtime.endFinish()
    }
}

/// Pins the third onboarding page's step guide: the pointer walks the three commitments in
/// order, the one-shot scroll-to-bottom fires the first time all three are checked, and the
/// pointer then rests on the agreement row and finally on the enter button.
final class PopopxCommitmentsGuideStateTests: XCTestCase {
    func testInitialFocusIsTheFirstCommitment() {
        let guide = PopopxCommitmentsGuideState()
        XCTAssertEqual(guide.focus, .commitment(0))
        XCTAssertFalse(guide.didAutoScroll)
    }

    func testCompletingTheThirdCommitmentFiresTheOneShotScroll() {
        var guide = PopopxCommitmentsGuideState()
        XCTAssertFalse(guide.update(relay: true, routing: false, wipe: false, agreed: false))
        XCTAssertEqual(guide.focus, .commitment(1))
        XCTAssertFalse(guide.didAutoScroll)

        XCTAssertFalse(guide.update(relay: true, routing: true, wipe: false, agreed: false))
        XCTAssertEqual(guide.focus, .commitment(2))
        XCTAssertFalse(guide.didAutoScroll)

        XCTAssertTrue(guide.update(relay: true, routing: true, wipe: true, agreed: false), "the third check scrolls to bottom")
        XCTAssertEqual(guide.focus, .agreement)
        XCTAssertTrue(guide.didAutoScroll)

        XCTAssertFalse(guide.update(relay: true, routing: true, wipe: true, agreed: true))
        XCTAssertEqual(guide.focus, .confirm)
    }

    func testAutoScrollFiresOnlyOnceEvenAfterUnchecking() {
        var guide = PopopxCommitmentsGuideState()
        XCTAssertTrue(guide.update(relay: true, routing: true, wipe: true, agreed: false))
        XCTAssertFalse(guide.update(relay: false, routing: true, wipe: true, agreed: false), "a stray re-check must not scroll again")
        XCTAssertEqual(guide.focus, .commitment(0))
        XCTAssertFalse(guide.update(relay: true, routing: true, wipe: true, agreed: false))
        XCTAssertTrue(guide.didAutoScroll)
    }

    func testUncheckingStepsBackToTheMissingCommitment() {
        var guide = PopopxCommitmentsGuideState()
        XCTAssertTrue(guide.update(relay: true, routing: true, wipe: true, agreed: true))
        XCTAssertEqual(guide.focus, .confirm)
        XCTAssertFalse(guide.update(relay: true, routing: false, wipe: true, agreed: true))
        XCTAssertEqual(guide.focus, .commitment(1))
        XCTAssertFalse(guide.update(relay: false, routing: false, wipe: true, agreed: true))
        XCTAssertEqual(guide.focus, .commitment(0))
    }

    func testFocusTable() {
        XCTAssertEqual(PopopxCommitmentsGuideState.focus(relay: false, routing: true, wipe: true, agreed: true), .commitment(0), "a missing earlier commitment wins")
        XCTAssertEqual(PopopxCommitmentsGuideState.focus(relay: true, routing: false, wipe: false, agreed: true), .commitment(1))
        XCTAssertEqual(PopopxCommitmentsGuideState.focus(relay: true, routing: true, wipe: false, agreed: true), .commitment(2))
        XCTAssertEqual(PopopxCommitmentsGuideState.focus(relay: true, routing: true, wipe: true, agreed: false), .agreement)
        XCTAssertEqual(PopopxCommitmentsGuideState.focus(relay: true, routing: true, wipe: true, agreed: true), .confirm)
    }
}

@MainActor
private func popopxWaitUntil(_ timeout: Duration = .seconds(10), _ condition: () -> Bool) async -> Bool {
    let deadline = ContinuousClock.now + timeout
    while ContinuousClock.now < deadline {
        if condition() { return true }
        try? await Task.sleep(for: .milliseconds(5))
    }
    return condition()
}

/// Pins screen 2's profile-creation state machine: the 30 s watchdog, the 0.5 s silent poll,
/// the non-cancelling timeout with late-success adoption, the idempotent retry after a timeout,
/// and the fast local fallback (with avatar backfill flag) when a custom avatar retries slowly.
final class PopopxOnboardingProfileCreationTests: XCTestCase {
    @MainActor
    func testRunClearsLoadingOnSuccess() async {
        let creation = PopopxOnboardingProfileCreation()
        XCTAssertFalse(creation.isLoading)
        let outcome = await creation.run { .success(User.sampleData) }
        XCTAssertEqual(outcome?.value?.userId, User.sampleData.userId)
        XCTAssertFalse(creation.isLoading)
    }

    @MainActor
    func testRunClearsLoadingOnFailure() async {
        let creation = PopopxOnboardingProfileCreation()
        let outcome = await creation.run { .failure(RuntimeError("create failed")) }
        if case .failed = outcome {} else { XCTFail("expected .failed, got \(String(describing: outcome))") }
        XCTAssertFalse(creation.isLoading, "a failed attempt must return the latch to idle")
    }

    @MainActor
    func testRunClearsLoadingWhenEveryAttemptHangs() async {
        let creation = PopopxOnboardingProfileCreation()
        let counter = PopopxTestAttemptCounter()
        let outcome = await creation.run(timeout: .milliseconds(40), attempts: 2, retryDelay: .milliseconds(10)) { () -> Result<User, Error> in
            _ = counter.next()
            try? await Task.sleep(for: .seconds(2))
            return .success(User.sampleData)
        }
        if case .timedOut = outcome {} else { XCTFail("expected .timedOut, got \(String(describing: outcome))") }
        XCTAssertEqual(counter.count, 2)
        XCTAssertFalse(creation.isLoading, "the latch must be idle after the watchdog gives up")
    }

    @MainActor
    func testSecondRunIsRejectedWhileTheFirstIsInFlight() async {
        let creation = PopopxOnboardingProfileCreation()
        let counter = PopopxTestAttemptCounter()
        let first = Task { @MainActor in
            await creation.run(timeout: .seconds(2), attempts: 1) { () -> Result<User, Error> in
                _ = counter.next()
                try? await Task.sleep(for: .milliseconds(80))
                return .success(User.sampleData)
            }
        }
        let loading = await popopxWaitUntil { creation.isLoading }
        XCTAssertTrue(loading, "the first run must take the latch")
        let second = await creation.run { () -> Result<User, Error> in
            _ = counter.next()
            return .success(User.sampleData)
        }
        XCTAssertNil(second, "a tap while a run is in flight must not start a second run")
        let firstOutcome = await first.value
        XCTAssertEqual(firstOutcome?.value?.userId, User.sampleData.userId)
        XCTAssertEqual(counter.count, 1)
        XCTAssertFalse(creation.isLoading)
    }

    @MainActor
    func testRunCanStartAgainAfterATimeout() async {
        let creation = PopopxOnboardingProfileCreation()
        let hung = await creation.run(timeout: .milliseconds(30), attempts: 1) { () -> Result<User, Error> in
            try? await Task.sleep(for: .seconds(2))
            return .success(User.sampleData)
        }
        if case .timedOut = hung {} else { XCTFail("expected the first run to time out") }
        XCTAssertFalse(creation.isLoading)

        let retried = await creation.run(timeout: .seconds(1), attempts: 1) { .success(User.sampleData) }
        XCTAssertEqual(retried?.value?.userId, User.sampleData.userId, "a run after a timeout starts clean")
        XCTAssertFalse(creation.isLoading)
    }

    @MainActor
    func testLateAnswerFromATimedOutRunNeverTouchesALaterRun() async {
        let creation = PopopxOnboardingProfileCreation()
        let firstOutcome = await creation.run(timeout: .milliseconds(30), attempts: 1) { () -> Result<User, Error> in
            try? await Task.sleep(for: .milliseconds(120))
            return .failure(RuntimeError("late failure"))
        }
        if case .timedOut = firstOutcome {} else { XCTFail("expected the first run to time out") }
        let secondOutcome = await creation.run(timeout: .seconds(1), attempts: 1) { .success(User.sampleData) }
        XCTAssertEqual(secondOutcome?.value?.userId, User.sampleData.userId)
        XCTAssertFalse(creation.isLoading)
        // Let the discarded first operation finish; its late failure must not flip the latch.
        try? await Task.sleep(for: .milliseconds(200))
        XCTAssertFalse(creation.isLoading)
    }

    @MainActor
    func testSlowCreationOverEightSecondsSucceedsWithoutTimeout() async {
        let creation = PopopxOnboardingProfileCreation()
        let profile = Profile(displayName: "slow", fullName: "", shortDescr: "slow note")
        let createCalls = PopopxTestAttemptCounter()
        let activeCalls = PopopxTestAttemptCounter()
        let clock = ContinuousClock()
        let start = clock.now
        let outcome = await creation.runProfileCreation(
            profile: profile,
            timeout: .seconds(30),
            pollInterval: .milliseconds(500),
            preCheckTimeout: .milliseconds(200),
            create: { received in
                _ = createCalls.next()
                try? await Task.sleep(for: .milliseconds(8_100))
                return popopxUser(for: received)
            },
            activeUser: { () async throws -> User? in
                _ = activeCalls.next()
                return nil
            }
        )
        let elapsed = popopxSeconds(start.duration(to: clock.now))
        XCTAssertEqual(outcome?.value?.displayName, profile.displayName)
        XCTAssertGreaterThanOrEqual(elapsed, 8.0, "the fixture must actually exceed the old 8 s deadline")
        XCTAssertLessThan(elapsed, 20.0)
        XCTAssertEqual(createCalls.count, 1)
        XCTAssertGreaterThanOrEqual(activeCalls.count, 5, "the 0.5 s poll keeps checking during a slow creation")
        XCTAssertFalse(creation.isLoading)
        XCTAssertFalse(creation.hasTimedOut)
    }

    @MainActor
    func testPollingDetectsPersistedActiveUserBeforeCreateResponds() async {
        let creation = PopopxOnboardingProfileCreation()
        let profile = Profile(displayName: "poll", fullName: "", shortDescr: "bio")
        let persisted = popopxUser(for: profile)
        let createCalls = PopopxTestAttemptCounter()
        let createFinished = PopopxTestAttemptCounter()
        let createCancelled = PopopxTestAttemptCounter()
        let activeCalls = PopopxTestAttemptCounter()
        let clock = ContinuousClock()
        let start = clock.now
        let outcome = await creation.runProfileCreation(
            profile: profile,
            timeout: .seconds(2),
            pollInterval: .milliseconds(20),
            preCheckTimeout: .milliseconds(20),
            create: { _ in
                _ = createCalls.next()
                do {
                    try await Task.sleep(for: .milliseconds(400))
                } catch {
                    _ = createCancelled.next()
                    throw error
                }
                _ = createFinished.next()
                return popopxUser(for: profile)
            },
            activeUser: { () async throws -> User? in
                let call = activeCalls.next()
                return call >= 2 ? persisted : nil
            }
        )
        let elapsed = popopxSeconds(start.duration(to: clock.now))
        XCTAssertEqual(outcome?.value?.userId, persisted.userId)
        XCTAssertLessThan(elapsed, 0.3, "the poll must adopt the persisted user before create answers")
        XCTAssertEqual(createCalls.count, 1)
        XCTAssertGreaterThanOrEqual(activeCalls.count, 2)
        let finished = await popopxWaitUntil { createFinished.count == 1 }
        XCTAssertTrue(finished)
        XCTAssertEqual(createCancelled.count, 0)
        XCTAssertFalse(creation.isLoading)
        XCTAssertFalse(creation.hasTimedOut)
    }

    @MainActor
    func testWatchdogTimeoutLeavesCreationAliveAndAdvancesOnLateSuccess() async {
        let creation = PopopxOnboardingProfileCreation()
        let profile = Profile(displayName: "late", fullName: "", shortDescr: "late note")
        let lateUser = PopopxLockedBox<User?>(nil)
        let lateFastFallback = PopopxLockedBox<Bool?>(nil)
        let lateCallbacks = PopopxTestAttemptCounter()
        let createStarted = PopopxTestAttemptCounter()
        let createFinished = PopopxTestAttemptCounter()
        let createCancelled = PopopxTestAttemptCounter()
        let activeCalls = PopopxTestAttemptCounter()
        let outcome = await creation.runProfileCreation(
            profile: profile,
            timeout: .milliseconds(80),
            pollInterval: .milliseconds(20),
            preCheckTimeout: .milliseconds(20),
            create: { received in
                _ = createStarted.next()
                do {
                    try await Task.sleep(for: .milliseconds(250))
                } catch {
                    _ = createCancelled.next()
                    throw error
                }
                _ = createFinished.next()
                return popopxUser(for: received)
            },
            activeUser: { () async throws -> User? in
                _ = activeCalls.next()
                return nil
            },
            onLateSuccess: { user, usedFastFallback in
                lateUser.set(user)
                lateFastFallback.set(usedFastFallback)
                _ = lateCallbacks.next()
            }
        )
        if case .timedOut = outcome {} else { XCTFail("expected .timedOut, got \(String(describing: outcome))") }
        XCTAssertEqual(createStarted.count, 1)
        XCTAssertEqual(createCancelled.count, 0, "the watchdog must not cancel the in-flight local create")
        XCTAssertTrue(creation.hasTimedOut)
        XCTAssertFalse(creation.isLoading)

        let called = await popopxWaitUntil { lateCallbacks.count == 1 }
        XCTAssertTrue(called, "a create that finishes after the watchdog must still advance the UI")
        XCTAssertEqual(lateUser.get()?.displayName, profile.displayName)
        XCTAssertEqual(lateFastFallback.get(), false)
        XCTAssertEqual(createFinished.count, 1)
        XCTAssertEqual(createCancelled.count, 0)
        XCTAssertFalse(creation.hasTimedOut, "late success clears the timed-out state")
    }

    @MainActor
    func testPollingAfterTimeoutAdvancesWhenActiveUserAppears() async {
        let creation = PopopxOnboardingProfileCreation()
        let profile = Profile(displayName: "late-poll", fullName: "")
        let persisted = popopxUser(for: profile)
        let persistedStore = PopopxLockedBox<User?>(nil)
        let lateUser = PopopxLockedBox<User?>(nil)
        let lateCallbacks = PopopxTestAttemptCounter()
        let createFinished = PopopxTestAttemptCounter()
        let createCancelled = PopopxTestAttemptCounter()
        let outcome = await creation.runProfileCreation(
            profile: profile,
            timeout: .milliseconds(70),
            pollInterval: .milliseconds(20),
            preCheckTimeout: .milliseconds(20),
            create: { _ in
                do {
                    try await Task.sleep(for: .milliseconds(180))
                } catch {
                    _ = createCancelled.next()
                    throw error
                }
                _ = createFinished.next()
                throw RuntimeError("the abandoned create failed later")
            },
            activeUser: { () async throws -> User? in persistedStore.get() },
            onLateSuccess: { user, _ in
                lateUser.set(user)
                _ = lateCallbacks.next()
            }
        )
        if case .timedOut = outcome {} else { XCTFail("expected .timedOut, got \(String(describing: outcome))") }
        // The persisting write is observed at a later 0.5 s-style poll, i.e. after the watchdog.
        persistedStore.set(persisted)
        let called = await popopxWaitUntil { lateCallbacks.count == 1 }
        XCTAssertTrue(called)
        XCTAssertEqual(lateUser.get()?.userId, persisted.userId)
        XCTAssertFalse(creation.hasTimedOut)
        let finished = await popopxWaitUntil { createFinished.count == 1 }
        XCTAssertTrue(finished)
        XCTAssertEqual(createCancelled.count, 0)
        XCTAssertEqual(lateCallbacks.count, 1)
    }

    @MainActor
    func testRetryAfterTimeoutAdoptsPersistedActiveUserWithoutCreatingAgain() async {
        let creation = PopopxOnboardingProfileCreation()
        let profile = Profile(displayName: "retry", fullName: "", shortDescr: "retry note")
        let persisted = popopxUser(for: profile)
        let persistedStore = PopopxLockedBox<User?>(nil)
        let createCalls = PopopxTestAttemptCounter()
        let secondCreateCalls = PopopxTestAttemptCounter()
        let createFinished = PopopxTestAttemptCounter()
        let createCancelled = PopopxTestAttemptCounter()
        let firstLate = PopopxTestAttemptCounter()
        let secondLate = PopopxTestAttemptCounter()
        let activeCalls = PopopxTestAttemptCounter()

        let firstOutcome = await creation.runProfileCreation(
            profile: profile,
            timeout: .milliseconds(50),
            pollInterval: .seconds(5),
            preCheckTimeout: .milliseconds(20),
            create: { _ in
                _ = createCalls.next()
                do {
                    try await Task.sleep(for: .milliseconds(250))
                } catch {
                    _ = createCancelled.next()
                    throw error
                }
                _ = createFinished.next()
                return popopxUser(for: profile)
            },
            activeUser: { () async throws -> User? in
                _ = activeCalls.next()
                return persistedStore.get()
            },
            onLateSuccess: { _, _ in _ = firstLate.next() }
        )
        if case .timedOut = firstOutcome {} else { XCTFail("expected the first run to time out") }
        XCTAssertTrue(creation.hasTimedOut)

        // The first attempt persisted the user just after the watchdog; the retry must adopt it.
        persistedStore.set(persisted)
        let retried = await creation.runProfileCreation(
            profile: profile,
            timeout: .seconds(1),
            pollInterval: .milliseconds(20),
            preCheckTimeout: .milliseconds(300),
            create: { _ in
                _ = secondCreateCalls.next()
                return popopxUser(for: profile)
            },
            activeUser: { () async throws -> User? in
                _ = activeCalls.next()
                return persistedStore.get()
            },
            onLateSuccess: { _, _ in _ = secondLate.next() }
        )
        XCTAssertEqual(retried?.value?.userId, persisted.userId)
        XCTAssertEqual(secondCreateCalls.count, 0, "the idempotent pre-check must adopt the existing active user")
        XCTAssertEqual(createCalls.count, 1)
        XCTAssertFalse(creation.hasTimedOut, "a recovered run clears the timed-out state")
        XCTAssertFalse(creation.lastRunUsedFastFallback)
        let finished = await popopxWaitUntil { createFinished.count == 1 }
        XCTAssertTrue(finished)
        XCTAssertEqual(createCancelled.count, 0, "the old create is still never cancelled")
        XCTAssertEqual(firstLate.count, 0, "the superseded run must not report a late success")
        XCTAssertEqual(secondLate.count, 0)
    }

    @MainActor
    func testRetryAfterTimeoutAdoptsPersistedUserDespiteEditedOptionalFields() async {
        let creation = PopopxOnboardingProfileCreation()
        let avatar = "data:image/jpg;base64,AAAA"
        let profile = Profile(displayName: "edited-retry", fullName: "", shortDescr: "edited note", image: avatar)
        let persistedProfile = Profile(
            displayName: profile.displayName,
            fullName: "",
            shortDescr: "original note",
            image: "data:image/jpg;base64,BBBB"
        )
        let persisted = popopxUser(for: persistedProfile)
        let persistedStore = PopopxLockedBox<User?>(nil)
        let firstCreateCalls = PopopxTestAttemptCounter()
        let secondCreateCalls = PopopxTestAttemptCounter()
        let lateCallbacks = PopopxTestAttemptCounter()

        let firstOutcome = await creation.runProfileCreation(
            profile: profile,
            timeout: .milliseconds(50),
            pollInterval: .seconds(5),
            preCheckTimeout: .milliseconds(20),
            create: { _ in
                _ = firstCreateCalls.next()
                try? await Task.sleep(for: .milliseconds(150))
                return persisted
            },
            activeUser: { () async throws -> User? in persistedStore.get() },
            onLateSuccess: { _, _ in _ = lateCallbacks.next() }
        )
        if case .timedOut = firstOutcome {} else { XCTFail("expected the first run to time out") }
        XCTAssertTrue(creation.hasTimedOut)

        persistedStore.set(persisted)
        let retried = await creation.runProfileCreation(
            profile: profile,
            timeout: .seconds(1),
            pollInterval: .milliseconds(20),
            preCheckTimeout: .milliseconds(300),
            create: { _ in
                _ = secondCreateCalls.next()
                return popopxUser(for: profile)
            },
            activeUser: { () async throws -> User? in persistedStore.get() },
            onLateSuccess: { _, _ in _ = lateCallbacks.next() }
        )
        XCTAssertEqual(retried?.value?.userId, persisted.userId)
        XCTAssertEqual(firstCreateCalls.count, 1)
        XCTAssertEqual(secondCreateCalls.count, 0, "the same display name still identifies the persisted user")
        XCTAssertFalse(creation.hasTimedOut)
        XCTAssertTrue(creation.lastRunUsedFastFallback)
        XCTAssertEqual(lateCallbacks.count, 0, "the superseded run must not report a late success")
    }

    @MainActor
    func testPollAdoptsSameDisplayNameAfterOptionalFieldEdits() async {
        let creation = PopopxOnboardingProfileCreation()
        let profile = Profile(displayName: "poll-edited", fullName: "", shortDescr: "new note")
        let persisted = popopxUser(for: Profile(
            displayName: profile.displayName,
            fullName: "",
            shortDescr: "old note",
            image: "data:image/jpg;base64,BBBB"
        ))
        let outcome = await creation.runProfileCreation(
            profile: profile,
            timeout: .milliseconds(500),
            pollInterval: .milliseconds(20),
            preCheckTimeout: .milliseconds(20),
            create: { _ in
                try? await Task.sleep(for: .milliseconds(200))
                throw RuntimeError("create arrives later")
            },
            activeUser: { () async throws -> User? in persisted }
        )
        XCTAssertEqual(outcome?.value?.userId, persisted.userId)
    }

    @MainActor
    func testRetryWithAvatarAfterTimeoutFallsBackToFastProfile() async {
        let creation = PopopxOnboardingProfileCreation()
        let avatar = "data:image/jpg;base64,AAAA"
        let profile = Profile(
            displayName: "avatar",
            fullName: "",
            shortDescr: "avatar note",
            description: "avatar description",
            image: avatar
        )
        let recorder = PopopxProfileRecorder()
        let createCalls = PopopxTestAttemptCounter()
        let createFinished = PopopxTestAttemptCounter()
        let createCancelled = PopopxTestAttemptCounter()
        let firstLate = PopopxTestAttemptCounter()
        let secondLate = PopopxTestAttemptCounter()

        let firstOutcome = await creation.runProfileCreation(
            profile: profile,
            timeout: .milliseconds(50),
            pollInterval: .seconds(5),
            preCheckTimeout: .milliseconds(20),
            create: { received in
                _ = createCalls.next()
                recorder.append(received)
                do {
                    try await Task.sleep(for: .milliseconds(200))
                } catch {
                    _ = createCancelled.next()
                    throw error
                }
                _ = createFinished.next()
                return popopxUser(for: received)
            },
            activeUser: { () async throws -> User? in nil },
            onLateSuccess: { _, _ in _ = firstLate.next() }
        )
        if case .timedOut = firstOutcome {} else { XCTFail("expected the first run to time out") }
        XCTAssertTrue(creation.hasTimedOut)

        let retried = await creation.runProfileCreation(
            profile: profile,
            timeout: .seconds(1),
            pollInterval: .seconds(5),
            preCheckTimeout: .milliseconds(20),
            create: { received in
                _ = createCalls.next()
                recorder.append(received)
                return popopxUser(for: received)
            },
            activeUser: { () async throws -> User? in nil },
            onLateSuccess: { _, _ in _ = secondLate.next() }
        )
        let receivedProfiles = recorder.all
        XCTAssertEqual(receivedProfiles.count, 2)
        XCTAssertEqual(receivedProfiles.first?.image, avatar, "the first attempt keeps the prepared avatar")
        XCTAssertNil(receivedProfiles.last?.image, "the retry after a timeout drops the avatar for the fast local path")
        XCTAssertEqual(receivedProfiles.last?.displayName, profile.displayName)
        XCTAssertEqual(receivedProfiles.last?.fullName, profile.fullName)
        XCTAssertEqual(receivedProfiles.last?.shortDescr, profile.shortDescr)
        XCTAssertEqual(receivedProfiles.last?.description, profile.description)
        XCTAssertEqual(retried?.value?.displayName, profile.displayName)
        XCTAssertNil(retried?.value?.image)
        XCTAssertTrue(creation.lastRunUsedFastFallback, "the caller must know to backfill the avatar asynchronously")
        XCTAssertFalse(creation.hasTimedOut)
        XCTAssertEqual(secondLate.count, 0)

        let finished = await popopxWaitUntil { createFinished.count == 1 }
        XCTAssertTrue(finished)
        XCTAssertEqual(createCancelled.count, 0)
        XCTAssertEqual(firstLate.count, 0, "the old run was superseded by the fast retry")
    }

    @MainActor
    func testSecondProfileRunIsRejectedWhileTheFirstIsInFlight() async {
        let creation = PopopxOnboardingProfileCreation()
        let profile = Profile(displayName: "double", fullName: "")
        let firstCreateCalls = PopopxTestAttemptCounter()
        let secondCreateCalls = PopopxTestAttemptCounter()
        let secondActiveCalls = PopopxTestAttemptCounter()
        let first = Task { @MainActor in
            await creation.runProfileCreation(
                profile: profile,
                timeout: .seconds(2),
                pollInterval: .milliseconds(20),
                preCheckTimeout: .milliseconds(10),
                create: { _ in
                    _ = firstCreateCalls.next()
                    try? await Task.sleep(for: .milliseconds(150))
                    return popopxUser(for: profile)
                },
                activeUser: { () async throws -> User? in nil }
            )
        }
        let loading = await popopxWaitUntil { creation.isLoading }
        XCTAssertTrue(loading)
        let second = await creation.runProfileCreation(
            profile: profile,
            timeout: .seconds(1),
            pollInterval: .milliseconds(20),
            preCheckTimeout: .milliseconds(10),
            create: { _ in
                _ = secondCreateCalls.next()
                return popopxUser(for: profile)
            },
            activeUser: { () async throws -> User? in
                _ = secondActiveCalls.next()
                return nil
            }
        )
        XCTAssertNil(second, "a double tap must not start a second creation")
        XCTAssertEqual(secondCreateCalls.count, 0)
        XCTAssertEqual(secondActiveCalls.count, 0)
        let firstOutcome = await first.value
        XCTAssertEqual(firstOutcome?.value?.displayName, profile.displayName)
        XCTAssertEqual(firstCreateCalls.count, 1)
        XCTAssertFalse(creation.isLoading)
    }

    @MainActor
    func testUserExistsAdoptsOnlyAMatchingActiveUser() async {
        let creation = PopopxOnboardingProfileCreation()
        let profile = Profile(displayName: "exists", fullName: "", shortDescr: "note")
        let persisted = popopxUser(for: profile)
        let createCalls = PopopxTestAttemptCounter()
        let activeCalls = PopopxTestAttemptCounter()
        let outcome = await creation.runProfileCreation(
            profile: profile,
            timeout: .seconds(1),
            pollInterval: .seconds(5),
            preCheckTimeout: .milliseconds(20),
            create: { _ in
                _ = createCalls.next()
                throw ChatError.error(errorType: .userExists)
            },
            activeUser: { () async throws -> User? in
                let call = activeCalls.next()
                return call >= 2 ? persisted : nil
            }
        )
        XCTAssertEqual(outcome?.value?.userId, persisted.userId)
        XCTAssertEqual(createCalls.count, 1)
        XCTAssertGreaterThanOrEqual(activeCalls.count, 2)
        XCTAssertFalse(creation.hasTimedOut)
    }

    @MainActor
    func testUserExistsWithoutActiveUserStaysAFailure() async {
        let creation = PopopxOnboardingProfileCreation()
        let profile = Profile(displayName: "exists-none", fullName: "")
        let outcome = await creation.runProfileCreation(
            profile: profile,
            timeout: .seconds(1),
            pollInterval: .seconds(5),
            preCheckTimeout: .milliseconds(20),
            create: { _ in throw ChatError.error(errorType: .userExists) },
            activeUser: { () async throws -> User? in nil }
        )
        if case .failed = outcome {
            XCTAssertNil(outcome?.value)
        } else {
            XCTFail("expected .failed, got \(String(describing: outcome))")
        }
    }

    @MainActor
    func testUserExistsAdoptsSameDisplayNameAfterOptionalFieldEdits() async {
        let creation = PopopxOnboardingProfileCreation()
        let profile = Profile(displayName: "edited-exists", fullName: "", shortDescr: "new note")
        let persisted = popopxUser(for: Profile(
            displayName: profile.displayName,
            fullName: "",
            shortDescr: "old note",
            image: "data:image/jpg;base64,BBBB"
        ))
        let activeCalls = PopopxTestAttemptCounter()
        let outcome = await creation.runProfileCreation(
            profile: profile,
            timeout: .seconds(1),
            pollInterval: .seconds(5),
            preCheckTimeout: .milliseconds(20),
            create: { _ in throw ChatError.error(errorType: .userExists) },
            activeUser: { () async throws -> User? in
                _ = activeCalls.next()
                return persisted
            }
        )
        XCTAssertEqual(outcome?.value?.userId, persisted.userId)
        XCTAssertGreaterThanOrEqual(activeCalls.count, 2)
    }

    @MainActor
    func testUserExistsWithMismatchedActiveUserIsNotAdopted() async {
        let creation = PopopxOnboardingProfileCreation()
        let profile = Profile(displayName: "mine", fullName: "", shortDescr: "note")
        let someoneElse = popopxUser(for: profile, displayName: "someone-else")
        let outcome = await creation.runProfileCreation(
            profile: profile,
            timeout: .seconds(1),
            pollInterval: .seconds(5),
            preCheckTimeout: .milliseconds(20),
            create: { _ in throw ChatError.error(errorType: .userExists) },
            activeUser: { () async throws -> User? in someoneElse }
        )
        if case .failed = outcome {
            XCTAssertNil(outcome?.value, "a different display name is not this onboarding's user")
        } else {
            XCTFail("expected .failed, got \(String(describing: outcome))")
        }
    }

    @MainActor
    func testPollDoesNotAdoptAMismatchedActiveUser() async {
        let creation = PopopxOnboardingProfileCreation()
        let profile = Profile(displayName: "mine-poll", fullName: "")
        let someoneElse = popopxUser(for: profile, displayName: "someone-else")
        let lateCallbacks = PopopxTestAttemptCounter()
        let activeCalls = PopopxTestAttemptCounter()
        let createFinished = PopopxTestAttemptCounter()
        let outcome = await creation.runProfileCreation(
            profile: profile,
            timeout: .milliseconds(60),
            pollInterval: .milliseconds(15),
            preCheckTimeout: .milliseconds(20),
            create: { _ in
                try? await Task.sleep(for: .milliseconds(180))
                _ = createFinished.next()
                throw RuntimeError("create failed later")
            },
            activeUser: { () async throws -> User? in
                _ = activeCalls.next()
                return someoneElse
            },
            onLateSuccess: { _, _ in _ = lateCallbacks.next() }
        )
        if case .timedOut = outcome {} else { XCTFail("expected .timedOut, got \(String(describing: outcome))") }
        XCTAssertGreaterThanOrEqual(activeCalls.count, 2, "the poll kept checking and rejected the mismatch")
        let finished = await popopxWaitUntil { createFinished.count == 1 }
        XCTAssertTrue(finished)
        try? await Task.sleep(for: .milliseconds(40))
        XCTAssertEqual(lateCallbacks.count, 0, "a mismatched active user must never trigger late success")
    }

    func testProfileMatchesComparesIdentityAndImage() {
        let avatar = "data:image/jpg;base64,AAAA"
        let profile = Profile(
            displayName: "alice",
            fullName: "",
            shortDescr: "",
            description: nil,
            image: avatar
        )
        let matching = popopxUser(for: profile)
        XCTAssertTrue(PopopxOnboardingProfileCreation.profileMatches(matching, profile))

        let differentImage = popopxUser(for: profile, image: "data:image/jpg;base64,BBBB", overrideImage: true)
        XCTAssertFalse(PopopxOnboardingProfileCreation.profileMatches(differentImage, profile))
        XCTAssertTrue(PopopxOnboardingProfileCreation.profileMatches(differentImage, profile, ignoreImage: true))

        let differentName = popopxUser(for: profile, displayName: "bob")
        XCTAssertFalse(PopopxOnboardingProfileCreation.profileMatches(differentName, profile))

        var differentNote = matching
        differentNote.profile.shortDescr = "other"
        XCTAssertFalse(PopopxOnboardingProfileCreation.profileMatches(differentNote, profile))

        var nilNote = matching
        nilNote.profile.shortDescr = nil
        XCTAssertTrue(PopopxOnboardingProfileCreation.profileMatches(nilNote, profile), "empty and nil descriptions normalize alike")
    }

    func testProfileMatchesForRunIsStrictOnFirstAttemptAndDisplayNameOnlyOnRetry() {
        let profile = Profile(
            displayName: "alice",
            fullName: "",
            shortDescr: "new note",
            image: "data:image/jpg;base64,AAAA"
        )
        let persisted = popopxUser(for: Profile(
            displayName: "alice",
            fullName: "",
            shortDescr: "old note",
            image: "data:image/jpg;base64,BBBB"
        ))
        XCTAssertFalse(PopopxOnboardingProfileCreation.profileMatchesForRun(
            persisted, profile, ignoreImage: false, isRetry: false
        ))
        XCTAssertTrue(PopopxOnboardingProfileCreation.profileMatchesForRun(
            persisted, profile, ignoreImage: false, isRetry: true
        ))
        let other = popopxUser(for: profile, displayName: "someone-else")
        XCTAssertFalse(PopopxOnboardingProfileCreation.profileMatchesForRun(
            other, profile, ignoreImage: true, isRetry: true
        ))
    }

    func testFastFallbackProfileDropsOnlyTheImage() {
        let profile = Profile(
            displayName: "alice",
            fullName: "Alice",
            shortDescr: "note",
            description: "description",
            image: "data:image/jpg;base64,AAAA"
        )
        let fast = PopopxOnboardingProfileCreation.fastFallbackProfile(from: profile)
        XCTAssertNil(fast.image)
        XCTAssertEqual(fast.displayName, profile.displayName)
        XCTAssertEqual(fast.fullName, profile.fullName)
        XCTAssertEqual(fast.shortDescr, profile.shortDescr)
        XCTAssertEqual(fast.description, profile.description)
    }
}

final class PopopxOnboardingLocalCreationGateTests: XCTestCase {
    @MainActor
    func testDeferredGateHoldsActionsUntilRelease() async {
        let gate = PopopxOnboardingLocalCreationGate(deferred: true)
        let fired = PopopxTestAttemptCounter()
        XCTAssertTrue(gate.isDeferred)
        gate.whenReleased { _ = fired.next() }
        try? await Task.sleep(for: .milliseconds(30))
        XCTAssertEqual(fired.count, 0, "nothing may start while local profile creation is deferred")
        gate.release()
        XCTAssertFalse(gate.isDeferred)
        let released = await popopxWaitUntil { fired.count == 1 }
        XCTAssertTrue(released)
        gate.release()
        try? await Task.sleep(for: .milliseconds(20))
        XCTAssertEqual(fired.count, 1, "release is idempotent")
    }

    @MainActor
    func testOpenGateRunsActionsOnTheMainThread() async {
        let gate = PopopxOnboardingLocalCreationGate(deferred: false)
        let fired = PopopxTestAttemptCounter()
        let onMain = PopopxLockedBox<Bool>(false)
        gate.whenReleased {
            onMain.set(Thread.isMainThread)
            _ = fired.next()
        }
        let done = await popopxWaitUntil { fired.count == 1 }
        XCTAssertTrue(done)
        XCTAssertTrue(onMain.get())
    }
}

final class PopopxAvatarPreparationTests: XCTestCase {
    func testPreparedAvatarFitsAllLimitsAndProducesACoreAcceptedURI() async throws {
        let image = popopxNoiseImage(width: 512, height: 512)
        let preparedValue = await prepareAvatarImage(image)
        let prepared = try XCTUnwrap(preparedValue)
        XCTAssertGreaterThan(prepared.pixelSize, 0)
        XCTAssertLessThanOrEqual(prepared.pixelSize, 256)
        XCTAssertLessThanOrEqual(prepared.byteCount, 80_000)
        XCTAssertEqual(prepared.byteCount, prepared.jpegData.count)
        XCTAssertEqual(Array(prepared.jpegData.prefix(3)), [0xFF, 0xD8, 0xFF], "must be a real JPEG byte stream")
        XCTAssertTrue(prepared.imageURI.hasPrefix("data:image/jpg;base64,"))
        XCTAssertLessThanOrEqual(prepared.imageURI.count, 12_500)
        let base64 = String(prepared.imageURI.dropFirst("data:image/jpg;base64,".count))
        XCTAssertNotNil(Data(base64Encoded: base64), "the URI payload must be valid base64")
    }

    func testPreparedAvatarIsCachedForTheSameImageInstance() async throws {
        let image = popopxNoiseImage(width: 512, height: 512)
        let firstValue = await prepareAvatarImage(image)
        let first = try XCTUnwrap(firstValue)
        XCTAssertEqual(cachedPreparedAvatar(for: image), first)
        let second = await prepareAvatarImage(image)
        XCTAssertEqual(second, first)
    }

    func testCachedAvatarDoesNotMatchADifferentImageInstance() async throws {
        let firstImage = popopxNoiseImage(width: 512, height: 512, seed: 1)
        let secondImage = popopxNoiseImage(width: 512, height: 512, seed: 2)
        let firstValue = await prepareAvatarImage(firstImage)
        let first = try XCTUnwrap(firstValue)
        XCTAssertNil(cachedPreparedAvatar(for: secondImage), "cache identity must be the exact source image instance")
        let secondValue = await prepareAvatarImage(secondImage)
        let second = try XCTUnwrap(secondValue)
        XCTAssertNotEqual(second.imageURI, first.imageURI)
    }
}

/// Pins the screen-4 finish hand-off: the persisted stage, the once-only stage swap through
/// either the dismissal completion or the deadline, and the stored-completion recovery that
/// runs when the scene returns from a system alert or the fourth screen appears again.
final class PopopxOnboardingCompletionTests: XCTestCase {
    @MainActor
    func testCompletePersistsAndAppliesStageThroughTheDismissalCompletion() async {
        let completion = PopopxOnboardingCompletion()
        let persist = PopopxTestAttemptCounter()
        let applied = PopopxTestAttemptCounter()
        completion.complete(
            persist: { _ = persist.next() },
            dismiss: { done in done() },
            applyStage: { _ = applied.next() },
            deadline: .seconds(30)
        )
        XCTAssertTrue(completion.isCompleted)
        XCTAssertEqual(persist.count, 1)
        let appliedOnce = await popopxWaitUntil { applied.count == 1 }
        XCTAssertTrue(appliedOnce)
        XCTAssertEqual(applied.count, 1)
    }

    @MainActor
    func testCompleteAppliesStageFromTheDeadlineWhenDismissalNeverCallsBack() async {
        let completion = PopopxOnboardingCompletion()
        let persist = PopopxTestAttemptCounter()
        let applied = PopopxTestAttemptCounter()
        completion.complete(
            persist: { _ = persist.next() },
            dismiss: { _ in /* the dismissal completion is lost */ },
            applyStage: { _ = applied.next() },
            deadline: .milliseconds(40)
        )
        XCTAssertEqual(persist.count, 1)
        let appliedByDeadline = await popopxWaitUntil { applied.count == 1 }
        XCTAssertTrue(appliedByDeadline, "the deadline must apply the stage when the dismissal completion is lost")
        XCTAssertEqual(applied.count, 1)
    }

    @MainActor
    func testLateDismissalCallbackAfterTheDeadlineAppliesNothing() async {
        let completion = PopopxOnboardingCompletion()
        let applied = PopopxTestAttemptCounter()
        var savedDone: (() -> Void)?
        completion.complete(
            persist: {},
            dismiss: { done in savedDone = done },
            applyStage: { _ = applied.next() },
            deadline: .milliseconds(40)
        )
        let appliedByDeadline = await popopxWaitUntil { applied.count == 1 }
        XCTAssertTrue(appliedByDeadline)
        savedDone?()
        try? await Task.sleep(for: .milliseconds(30))
        XCTAssertEqual(applied.count, 1, "the late dismissal completion must not apply the stage again")
    }

    @MainActor
    func testConcurrentDismissalAndDeadlineApplyExactlyOnce() async {
        let completion = PopopxOnboardingCompletion()
        let applied = PopopxTestAttemptCounter()
        completion.complete(
            persist: {},
            dismiss: { done in done() },
            applyStage: { _ = applied.next() },
            deadline: .milliseconds(20)
        )
        let appliedOnce = await popopxWaitUntil { applied.count == 1 }
        XCTAssertTrue(appliedOnce)
        try? await Task.sleep(for: .milliseconds(60))
        XCTAssertEqual(applied.count, 1)
    }

    @MainActor
    func testSecondCompleteIsIgnored() async {
        let completion = PopopxOnboardingCompletion()
        let persist = PopopxTestAttemptCounter()
        let applied = PopopxTestAttemptCounter()
        let dismiss: (@escaping () -> Void) -> Void = { done in done() }
        completion.complete(persist: { _ = persist.next() }, dismiss: dismiss, applyStage: { _ = applied.next() }, deadline: .milliseconds(10))
        completion.complete(persist: { _ = persist.next() }, dismiss: dismiss, applyStage: { _ = applied.next() }, deadline: .milliseconds(10))
        let appliedOnce = await popopxWaitUntil { applied.count == 1 }
        XCTAssertTrue(appliedOnce)
        try? await Task.sleep(for: .milliseconds(60))
        XCTAssertEqual(persist.count, 1)
        XCTAssertEqual(applied.count, 1)
    }

    @MainActor
    func testRecoverAppliesTheStoredCompletionWhenTheLiveStageIsStillOnboarding() {
        var stage: OnboardingStage? = .step4_NetworkCommitments
        let recovered = PopopxOnboardingCompletion.recoverIfCompleted(
            stored: { .onboardingComplete },
            currentUser: { true },
            currentStage: { stage },
            applyStage: { stage = $0 }
        )
        XCTAssertTrue(recovered)
        XCTAssertEqual(stage, .onboardingComplete)
    }

    @MainActor
    func testRecoverLeavesAnUnfinishedOnboardingAlone() {
        var stage: OnboardingStage? = .step2_CreateProfile
        let recovered = PopopxOnboardingCompletion.recoverIfCompleted(
            stored: { .step4_NetworkCommitments },
            currentUser: { true },
            currentStage: { stage },
            applyStage: { stage = $0 }
        )
        XCTAssertFalse(recovered)
        XCTAssertEqual(stage, .step2_CreateProfile)
    }

    @MainActor
    func testRecoverNeedsAnActiveUserAndAnUnfinishedLiveStage() {
        var stage: OnboardingStage? = .step4_NetworkCommitments
        var applied = 0
        XCTAssertFalse(PopopxOnboardingCompletion.recoverIfCompleted(
            stored: { .onboardingComplete },
            currentUser: { false },
            currentStage: { stage },
            applyStage: { applied += 1; stage = $0 }
        ))
        XCTAssertEqual(stage, .step4_NetworkCommitments)

        stage = .onboardingComplete
        XCTAssertFalse(PopopxOnboardingCompletion.recoverIfCompleted(
            stored: { .onboardingComplete },
            currentUser: { true },
            currentStage: { stage },
            applyStage: { applied += 1; stage = $0 }
        ), "an already-complete stage is not applied again")
        XCTAssertEqual(applied, 0)
    }
}

// MARK: - Suspend before profile creation (Bug 1)

final class PopopxSuspendBeforeProfileTests: XCTestCase {
    private static let repoRoot = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent() // POPOPX Snapshots
        .deletingLastPathComponent() // ios
        .deletingLastPathComponent() // apps
        .deletingLastPathComponent() // repo root

    private func source(_ relativePath: String) throws -> String {
        let url = Self.repoRoot.appendingPathComponent(relativePath)
        return PopopxHealthPrivacyTests.strippingComments(try String(contentsOf: url, encoding: .utf8))
    }

    func testSuspendIsRefusedBeforeTheFirstProfileExists() {
        for state in [AppState.active, .activating, .bgRefresh, .suspending, .suspended, .stopped] {
            XCTAssertFalse(
                PopopxSuspendGuard.shouldSuspend(hasActiveUser: false, state: state),
                "state \(state.rawValue) must not suspend the agent before the first profile exists"
            )
        }
    }

    func testSuspendStillRunsForAnActiveProfileInSuspendableStates() {
        for state in [AppState.active, .activating, .bgRefresh] {
            XCTAssertTrue(PopopxSuspendGuard.shouldSuspend(hasActiveUser: true, state: state))
        }
        for state in [AppState.suspending, .suspended, .stopped] {
            XCTAssertFalse(PopopxSuspendGuard.shouldSuspend(hasActiveUser: true, state: state))
        }
    }

    func testRestoreBeforeProfileCoversPendingMarkerAndNonActiveState() {
        XCTAssertTrue(PopopxSuspendGuard.needsRestoreBeforeProfile(hasActiveUser: false, state: .active, pendingRestore: true))
        XCTAssertFalse(PopopxSuspendGuard.needsRestoreBeforeProfile(hasActiveUser: false, state: .active, pendingRestore: false))
        XCTAssertTrue(PopopxSuspendGuard.needsRestoreBeforeProfile(hasActiveUser: false, state: .suspended, pendingRestore: false))
        XCTAssertTrue(PopopxSuspendGuard.needsRestoreBeforeProfile(hasActiveUser: false, state: .activating, pendingRestore: false))
        XCTAssertFalse(PopopxSuspendGuard.needsRestoreBeforeProfile(hasActiveUser: true, state: .suspended, pendingRestore: true))
    }

    func testPendingRestoreMarkerRoundTripsInGroupDefaults() {
        let previous = pendingProfileRestoreGroupDefault.get()
        defer { pendingProfileRestoreGroupDefault.set(previous) }
        pendingProfileRestoreGroupDefault.set(false)
        XCTAssertFalse(pendingProfileRestoreGroupDefault.get())
        pendingProfileRestoreGroupDefault.set(true)
        XCTAssertTrue(pendingProfileRestoreGroupDefault.get())
        XCTAssertEqual(GROUP_DEFAULT_PENDING_PROFILE_RESTORE, "pendingProfileRestore")
    }

    func testLifecycleSuspendPathsUseTheGuardAndRestoreBeforeCreatingProfile() throws {
        let suspend = try source("apps/ios/Shared/Model/SuspendChat.swift")
        XCTAssertTrue(suspend.contains("PopopxSuspendGuard.shouldSuspend"))
        XCTAssertTrue(suspend.contains("pendingProfileRestoreGroupDefault.set(true)"))
        XCTAssertTrue(suspend.contains("func popopxRestoreChatBeforeProfileCreation()"))
        XCTAssertTrue(suspend.contains("activateChat()"))
        let api = try source("apps/ios/Shared/Model/POPOPXAPI.swift")
        XCTAssertTrue(api.contains("guard ChatModel.shared.currentUser != nil else"))
        XCTAssertTrue(api.contains("pendingProfileRestoreGroupDefault.set(true)"))
        let createProfile = try source("apps/ios/Shared/Views/Onboarding/CreateProfile.swift")
        let restoreIndex = createProfile.range(of: "popopxRestoreChatBeforeProfileCreation()")?.lowerBound
        let createIndex = createProfile.range(of: "apiCreateActiveUser")?.lowerBound
        XCTAssertNotNil(restoreIndex)
        XCTAssertNotNil(createIndex)
        if let restoreIndex, let createIndex {
            XCTAssertLessThan(restoreIndex, createIndex, "the agent must be restored before createActiveUser runs")
        }
    }
}

// MARK: - Onboarding step 2 back to step 1 (Bug 2)

final class PopopxOnboardingReturnToIdentityTests: XCTestCase {
    private static let repoRoot = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent() // POPOPX Snapshots
        .deletingLastPathComponent() // ios
        .deletingLastPathComponent() // apps
        .deletingLastPathComponent() // repo root

    private func source(_ relativePath: String) throws -> String {
        let url = Self.repoRoot.appendingPathComponent(relativePath)
        return PopopxHealthPrivacyTests.strippingComments(try String(contentsOf: url, encoding: .utf8))
    }

    func testNextButtonIsEnabledAgainAfterReturningFromStepTwo() {
        XCTAssertTrue(PopopxOnboardingNextButton.isEnabled(
            nameIsUsable: true,
            noteFitsLimit: true,
            isLoading: false,
            avatarProcessing: false,
            didComplete: false
        ), "returning from step 2 resets the latch, so a valid name keeps Next tappable")
        XCTAssertFalse(PopopxOnboardingNextButton.isEnabled(nameIsUsable: false, noteFitsLimit: true, isLoading: false, avatarProcessing: false, didComplete: false))
        XCTAssertFalse(PopopxOnboardingNextButton.isEnabled(nameIsUsable: true, noteFitsLimit: false, isLoading: false, avatarProcessing: false, didComplete: false))
        XCTAssertFalse(PopopxOnboardingNextButton.isEnabled(nameIsUsable: true, noteFitsLimit: true, isLoading: true, avatarProcessing: false, didComplete: false))
        XCTAssertFalse(PopopxOnboardingNextButton.isEnabled(nameIsUsable: true, noteFitsLimit: true, isLoading: false, avatarProcessing: true, didComplete: false))
        XCTAssertFalse(PopopxOnboardingNextButton.isEnabled(nameIsUsable: true, noteFitsLimit: true, isLoading: false, avatarProcessing: false, didComplete: true))
    }

    func testExistingProfileAdvancesWithoutAnUpdateWhenNothingChanged() {
        let profile = Profile(displayName: "alice", fullName: "Alice", shortDescr: nil, description: nil, image: nil)
        let existing = popopxUser(for: profile)
        XCTAssertEqual(
            PopopxExistingProfileAdvance.plan(current: existing, requested: profile, incognitoChanged: false),
            .unchanged
        )
    }

    func testExistingProfileUpdatesWhenAnyEditableFieldOrIncognitoChanges() {
        let original = Profile(displayName: "alice", fullName: "Alice", shortDescr: "hello", description: nil, image: "avatar://one")
        let existing = popopxUser(for: original)
        let edits: [(String, Profile, Bool)] = [
            ("displayName", Profile(displayName: "alice2", fullName: "Alice", shortDescr: "hello", description: nil, image: "avatar://one"), false),
            ("fullName", Profile(displayName: "alice", fullName: "Alicia", shortDescr: "hello", description: nil, image: "avatar://one"), false),
            ("bio", Profile(displayName: "alice", fullName: "Alice", shortDescr: "changed", description: nil, image: "avatar://one"), false),
            ("description", Profile(displayName: "alice", fullName: "Alice", shortDescr: "hello", description: "note", image: "avatar://one"), false),
            ("avatar", Profile(displayName: "alice", fullName: "Alice", shortDescr: "hello", description: nil, image: "avatar://two"), false),
            ("incognito", original, true),
        ]
        for (field, requested, incognitoChanged) in edits {
            XCTAssertEqual(
                PopopxExistingProfileAdvance.plan(current: existing, requested: requested, incognitoChanged: incognitoChanged),
                .update,
                "\(field) changed, so the existing profile must be updated"
            )
        }
    }

    func testReturningToStepOneResetsLatchAndHidesTheBackButton() throws {
        let code = try source("apps/ios/Shared/Views/Onboarding/CreateProfile.swift")
        XCTAssertTrue(code.contains(".navigationBarBackButtonHidden(true)"))
        XCTAssertTrue(code.contains(".onChange(of: nextStepNavLinkActive)"))
        XCTAssertTrue(code.contains("resetAfterReturnFromNetworkStep()"))
        XCTAssertTrue(code.contains("didCompleteProfileCreation = false"))
        XCTAssertTrue(code.contains("isAdvancingExistingProfile = false"))
        XCTAssertTrue(code.contains("let loading = creation.isLoading || isAdvancingExistingProfile"))
        XCTAssertTrue(code.contains("PopopxOnboardingNextButton.isEnabled("))
        XCTAssertTrue(code.contains("PopopxExistingProfileAdvance.plan("))
        XCTAssertTrue(code.contains("apiUpdateProfile(profile: profile, reportError: false)"))
        XCTAssertTrue(code.contains("ChatModel.shared.updateCurrentUser(updatedProfile)"))
    }

    func testReturningToStepOneResetsScrollToTheTopAnchorAndHidesTheKeyboard() throws {
        let code = try source("apps/ios/Shared/Views/Onboarding/CreateProfile.swift")
        XCTAssertTrue(code.contains("ScrollViewReader { proxy in"))
        XCTAssertTrue(code.contains("private static let topAnchorId = \"onboarding-identity-top\""))
        XCTAssertTrue(code.contains(".id(Self.topAnchorId)"))
        XCTAssertTrue(code.contains(".onChange(of: scrollResetToken) { _, _ in"))
        XCTAssertTrue(code.contains("proxy.scrollTo(Self.topAnchorId, anchor: .top)"))

        let resetStart = try XCTUnwrap(code.range(of: "private func resetAfterReturnFromNetworkStep()")?.lowerBound)
        let resetEnd = try XCTUnwrap(code.range(of: "private func saveIncognitoDefault()", range: resetStart..<code.endIndex)?.lowerBound)
        let reset = String(code[resetStart..<resetEnd])
        XCTAssertTrue(reset.contains("hideKeyboard()"), "returning to step 1 must dismiss the keyboard before resetting the scroll position")
        XCTAssertTrue(reset.contains("scrollResetToken &+= 1"))
        XCTAssertLessThan(
            try XCTUnwrap(reset.range(of: "hideKeyboard()")?.lowerBound),
            try XCTUnwrap(reset.range(of: "scrollResetToken &+= 1")?.lowerBound),
            "the keyboard dismisses before the scroll reset token fires the top-anchor scroll"
        )
    }
}
