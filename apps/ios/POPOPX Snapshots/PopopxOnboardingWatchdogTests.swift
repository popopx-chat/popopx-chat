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
