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
import POPOPXChat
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

final class PopopxOnboardingWatchdogTests: XCTestCase {
    func testWatchdogBudgetsAreTheAgreedConstants() {
        XCTAssertEqual(PopopxOnboardingWatchdog.stepTimeout, .seconds(8))
        XCTAssertEqual(PopopxOnboardingWatchdog.stepAttempts, 2)
        XCTAssertEqual(PopopxOnboardingWatchdog.retryDelay, .milliseconds(250))
    }

    func testOutcomeValueExposesOnlySuccess() {
        XCTAssertEqual(PopopxWatchdogOutcome<Int>.success(3).value, 3)
        XCTAssertNil(PopopxWatchdogOutcome<Int>.failed(RuntimeError("e")).value)
        XCTAssertNil(PopopxWatchdogOutcome<Int>.timedOut.value)
    }

    func testTimeoutErrorDescriptionNamesStepAndSeconds() {
        let error = PopopxOnboardingTimeoutError(step: "createProfile", seconds: 8)
        XCTAssertEqual(error.errorDescription, "createProfile timed out after 8 s")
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

/// Pins screen 2's profile-creation state machine: every way a creation run can end exits the
/// loading latch, a duplicate tap while one runs is rejected, and a late answer from a run
/// that already timed out never touches a later run.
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

    func testAttemptReturnsTheCreatedUser() async {
        let outcome = await PopopxOnboardingProfileCreation.attempt(
            create: { User.sampleData },
            activeUser: { nil }
        )
        XCTAssertEqual((try? outcome.get())?.userId, User.sampleData.userId)
    }

    func testAttemptAdoptsTheActiveUserWhenCreateReportsUserExists() async {
        let outcome = await PopopxOnboardingProfileCreation.attempt(
            create: { throw ChatError.error(errorType: .userExists) },
            activeUser: { User.sampleData }
        )
        if case let .success(user) = outcome {
            XCTAssertEqual(user.userId, User.sampleData.userId, "userExists with an active user is the success a timed-out attempt went looking for")
        } else {
            XCTFail("expected the existing active user to be adopted")
        }
    }

    func testAttemptFailsWhenUserExistsButNoActiveUserAnswers() async {
        let outcome = await PopopxOnboardingProfileCreation.attempt(
            create: { throw ChatError.error(errorType: .userExists) },
            activeUser: { nil }
        )
        if case .failure = outcome {} else { XCTFail("userExists without an active user must stay a failure") }
    }

    func testAttemptFailsOnOtherErrorsWithoutAskingForTheActiveUser() async {
        let activeCalls = PopopxTestAttemptCounter()
        let outcome = await PopopxOnboardingProfileCreation.attempt(
            create: { throw RuntimeError("boom") },
            activeUser: { _ = activeCalls.next(); return User.sampleData }
        )
        if case .failure = outcome {} else { XCTFail("a plain error must pass through as .failure") }
        XCTAssertEqual(activeCalls.count, 0)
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
