//
//  CoordinationTests.swift
//  POPOPX (iOS)
//
//  Unit coverage for the shared coordination vocabulary: the retry rhythm value type, the
//  task registry the long-lived loops register with, and the status adapters that translate
//  the node wire, the mesh router and the device-sync flag into one set of cases.
//

import XCTest
import PopopxMeshKit
@testable import POPOPXChat
@testable import POPOPX

final class PopopxBackoffTests: XCTestCase {
    private func seconds(_ duration: Duration) -> Double {
        let c = duration.components
        return Double(c.seconds) + Double(c.attoseconds) / 1e18
    }

    func testFirstAttemptIsImmediate() {
        XCTAssertEqual(seconds(PopopxBackoff.creationFailover.delay(beforeAttempt: 1, random: 0.5)), 0, accuracy: 1e-9)
    }

    func testCreationFailoverGrowsAndClamps() {
        let backoff = PopopxBackoff.creationFailover
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 2, random: 0.5)), 0.5, accuracy: 0.001)
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 3, random: 0.5)), 1.0, accuracy: 0.001)
        // 500 ms × 2³ = 4 s would exceed the 2 s ceiling.
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 4, random: 0.5)), 2.0, accuracy: 0.001)
    }

    func testJitterStaysWithinBounds() {
        let backoff = PopopxBackoff.nodeWireRetry
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 2, random: 0)), 0.2, accuracy: 0.001)
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 2, random: 1)), 0.3, accuracy: 0.001)
        // Out-of-range random sources are clamped, never amplified.
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 2, random: -4)), 0.2, accuracy: 0.001)
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 2, random: 9)), 0.3, accuracy: 0.001)
    }

    func testDeviceSyncHandshakeMatchesThePreviousFlatRhythm() {
        let backoff = PopopxBackoff.deviceSyncHandshake
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 1, random: 0.5)), 0, accuracy: 1e-9)
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 2, random: 0.5)), 0.12, accuracy: 0.001)
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 3, random: 0.5)), 0.12, accuracy: 0.001)
    }

    func testConnectFailoverMatchesTheHandshakeRhythm() {
        let backoff = PopopxBackoff.connectFailover
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 1, random: 0.5)), 0, accuracy: 1e-9)
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 2, random: 0.5)), 0.5, accuracy: 0.001)
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 3, random: 0.5)), 1.0, accuracy: 0.001)
        // 500 ms × 2³ = 4 s would exceed the 2 s ceiling.
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 4, random: 0.5)), 2.0, accuracy: 0.001)
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 2, random: 0)), 0.425, accuracy: 0.001)
        XCTAssertEqual(seconds(backoff.delay(beforeAttempt: 2, random: 1)), 0.575, accuracy: 0.001)
    }

    func testImmediateNeverWaits() {
        for attempt in 1...5 {
            XCTAssertEqual(seconds(PopopxBackoff.immediate.delay(beforeAttempt: attempt, random: 0.5)), 0, accuracy: 1e-9)
        }
    }
}

final class PopopxConnectFailoverTests: XCTestCase {
    private enum Outcome: Equatable {
        case ok
        case retryable
        case hard
    }

    private final class Flag: @unchecked Sendable {
        private let lock = NSLock()
        private var v: Bool

        init(_ v: Bool) { self.v = v }

        var value: Bool {
            lock.lock()
            defer { lock.unlock() }
            return v
        }

        func set(_ newValue: Bool) {
            lock.lock()
            v = newValue
            lock.unlock()
        }
    }

    private func seconds(_ duration: Duration) -> Double {
        let c = duration.components
        return Double(c.seconds) + Double(c.attoseconds) / 1e18
    }

    private func failover(
        retries: Int = PopopxConnectFailover.maximumRetries,
        retryNum: Int32 = 0,
        backoff: PopopxBackoff = .connectFailover,
        sleep: @escaping (Duration) async -> Void = { _ = try? await Task.sleep(for: $0) },
        shouldContinue: @escaping () -> Bool = { true },
        isRetryable: @escaping (Outcome) -> Bool,
        send: @escaping (Int32) async -> Outcome
    ) async -> (result: Outcome, retryNum: Int32) {
        await PopopxConnectFailover.run(
            retries: retries,
            retryNum: retryNum,
            backoff: backoff,
            sleep: sleep,
            shouldContinue: shouldContinue,
            isRetryable: isRetryable,
            send: send
        )
    }

    func testFirstAttemptSuccessDoesNotReissue() async {
        var sleeps: [Duration] = []
        var sent: [Int32] = []
        let (result, retryNum) = await failover(
            backoff: .immediate,
            sleep: { sleeps.append($0) },
            isRetryable: { $0 == .retryable },
            send: { n in
                sent.append(n)
                return .ok
            }
        )
        XCTAssertEqual(result, .ok)
        XCTAssertEqual(sent, [0])
        XCTAssertEqual(retryNum, 0)
        XCTAssertTrue(sleeps.isEmpty)
    }

    func testRetryableFailureReissuesUpToTheBoundAndSucceedsSilently() async {
        var sent: [Int32] = []
        var sleeps: [Duration] = []
        let (result, retryNum) = await failover(
            backoff: .immediate,
            sleep: { sleeps.append($0) },
            isRetryable: { $0 == .retryable },
            send: { n in
                sent.append(n)
                return n < 2 ? .retryable : .ok
            }
        )
        XCTAssertEqual(result, .ok)
        XCTAssertEqual(sent, [0, 1, 2])
        XCTAssertEqual(retryNum, 2)
        XCTAssertEqual(sleeps.count, 2)
    }

    func testExhaustingEveryAttemptReturnsTheLastTransientFailureForTheAlert() async {
        XCTAssertEqual(PopopxConnectFailover.maximumRetries, 2)
        var sent: [Int32] = []
        var sleeps: [Duration] = []
        let (result, retryNum) = await failover(
            backoff: .immediate,
            sleep: { sleeps.append($0) },
            isRetryable: { $0 == .retryable },
            send: { n in
                sent.append(n)
                return .retryable
            }
        )
        XCTAssertEqual(result, .retryable)
        XCTAssertEqual(sent, [0, 1, 2])
        XCTAssertEqual(retryNum, 2)
        XCTAssertEqual(sleeps.count, 2)
    }

    func testNonRetryableAnswerStopsAtOnce() async {
        var sent: [Int32] = []
        let (result, retryNum) = await failover(
            backoff: .immediate,
            sleep: { _ in },
            isRetryable: { $0 == .retryable },
            send: { n in
                sent.append(n)
                return .hard
            }
        )
        XCTAssertEqual(result, .hard)
        XCTAssertEqual(sent, [0])
        XCTAssertEqual(retryNum, 0)
    }

    func testRetriesFollowTheConnectBackoffRhythm() async {
        var sleeps: [Duration] = []
        _ = await failover(
            sleep: { sleeps.append($0) },
            isRetryable: { $0 == .retryable },
            send: { _ in .retryable }
        )
        XCTAssertEqual(sleeps.count, 2)
        // 500 ms ±15%, then 1 s ±15%.
        XCTAssertGreaterThanOrEqual(seconds(sleeps[0]), 0.425 - 1e-6)
        XCTAssertLessThanOrEqual(seconds(sleeps[0]), 0.575 + 1e-6)
        XCTAssertGreaterThanOrEqual(seconds(sleeps[1]), 0.85 - 1e-6)
        XCTAssertLessThanOrEqual(seconds(sleeps[1]), 1.15 + 1e-6)
    }

    func testCancelledProgressStopsBeforeReissuing() async {
        var sent: [Int32] = []
        let (result, retryNum) = await failover(
            backoff: .immediate,
            sleep: { _ in },
            shouldContinue: { false },
            isRetryable: { $0 == .retryable },
            send: { n in
                sent.append(n)
                return .retryable
            }
        )
        XCTAssertEqual(result, .retryable)
        XCTAssertEqual(sent, [0])
        XCTAssertEqual(retryNum, 0)
    }

    func testCancellationDuringTheBackoffStopsTheNextSend() async {
        let running = Flag(true)
        var sent: [Int32] = []
        let (result, retryNum) = await failover(
            backoff: .immediate,
            sleep: { _ in running.set(false) },
            shouldContinue: { running.value },
            isRetryable: { $0 == .retryable },
            send: { n in
                sent.append(n)
                return .retryable
            }
        )
        XCTAssertEqual(result, .retryable)
        XCTAssertEqual(sent, [0])
        XCTAssertEqual(retryNum, 0)
    }

    func testRetryNumCarriesOverFromTheCaller() async {
        var sent: [Int32] = []
        let (_, retryNum) = await failover(
            retryNum: 5,
            backoff: .immediate,
            sleep: { _ in },
            isRetryable: { $0 == .retryable },
            send: { n in
                sent.append(n)
                return n < 7 ? .retryable : .ok
            }
        )
        XCTAssertEqual(sent, [5, 6, 7])
        XCTAssertEqual(retryNum, 7)
    }

    func testRetryableNetworkErrorAlertSeparatesTransientFromBadCertificate() {
        let transient = ChatError.errorAgent(agentError: .BROKER(brokerAddress: "smp1.example.invalid", brokerErr: .TIMEOUT))
        XCTAssertNotNil(retryableNetworkErrorAlert(transient))
        let badCertificate = ChatError.errorAgent(agentError: .BROKER(brokerAddress: "smp1.example.invalid", brokerErr: .NETWORK(networkError: .unknownCAError)))
        XCTAssertNil(retryableNetworkErrorAlert(badCertificate))
    }

    func testFenceTimeoutIsNotARetryableConnectFailure() {
        // Only a transient network error re-issues a connect command. A fence timeout is the
        // abandoned job still holding the serial lane: a re-issue runs after that job finished and
        // re-plays a command whose effect may already be in place (a prepared-group retry then
        // hits the group_members unique key and shows "Connection error" for a join that worked).
        let fenceTimeout = ChatError.unexpectedResult(type: "timeout")
        XCTAssertNil(retryableNetworkErrorAlert(fenceTimeout))
        // A response mismatch for another command type is not a transient failure.
        XCTAssertNil(retryableNetworkErrorAlert(.unexpectedResult(type: "contact")))
        let badCertificate = ChatError.errorAgent(agentError: .BROKER(brokerAddress: "smp1.example.invalid", brokerErr: .NETWORK(networkError: .unknownCAError)))
        XCTAssertNil(retryableNetworkErrorAlert(badCertificate))
        let transient = ChatError.errorAgent(agentError: .BROKER(brokerAddress: "smp1.example.invalid", brokerErr: .TIMEOUT))
        XCTAssertNotNil(retryableNetworkErrorAlert(transient))
    }
}

final class PopopxCommandFenceTests: XCTestCase {
    private func seconds(_ duration: Duration) -> Double {
        let c = duration.components
        return Double(c.seconds) + Double(c.attoseconds) / 1e18
    }

    func testConnectFenceSitsAboveTheSingleWaitFence() {
        XCTAssertEqual(seconds(PopopxTimeouts.connectFence), 120, accuracy: 1e-9)
        XCTAssertGreaterThan(PopopxTimeouts.connectFence, PopopxTimeouts.ffiFence)
    }

    func testConnectFamilyGetsTheConnectFence() {
        let commands: [ChatCommand] = [
            .apiConnectPlan(userId: 1, connLink: "", resolveMode: .unknown, linkOwnerSig: nil),
            .apiConnect(userId: 1, incognito: false, connLink: CreatedConnLink(connFullLink: "", connShortLink: nil)),
            .apiConnectPreparedContact(contactId: 1, incognito: false, msg: nil),
            .apiConnectPreparedGroup(groupId: 1, incognito: false, msg: nil),
            .apiConnectContactViaAddress(userId: 1, incognito: false, contactId: 1),
        ]
        for cmd in commands {
            XCTAssertEqual(commandFence(cmd), PopopxTimeouts.connectFence, cmd.cmdType)
        }
    }

    func testEveryOtherCommandKeepsTheDefaultFence() {
        for cmd: ChatCommand in [.showActiveUser, .listUsers, .apiGetChats(userId: 1)] {
            XCTAssertEqual(commandFence(cmd), PopopxTimeouts.ffiFence, cmd.cmdType)
        }
    }

    func testOnboardingCommandsOutliveTheCreateProfileWatchdog() {
        let commands: [ChatCommand] = [
            .createActiveUser(profile: nil, pastTimestamp: false),
            .apiAcceptConditions(conditionsId: 1, operatorIds: []),
            .apiSetServerOperators(operators: []),
        ]
        for cmd in commands {
            XCTAssertEqual(commandFence(cmd), PopopxTimeouts.onboardingCommandFence, cmd.cmdType)
        }
        XCTAssertEqual(seconds(PopopxTimeouts.onboardingCommandFence), 40, accuracy: 1e-9)
        XCTAssertGreaterThan(PopopxTimeouts.onboardingCommandFence, PopopxOnboardingWatchdog.stepTimeout)
    }

    func testChannelCreationCommandGetsItsOwnRelayRoundTripFence() {
        // apiNewPublicGroup creates the group link and adds up to three relays (short-link
        // request, join connection) before the core answers; measured on I1, the 20 s
        // single-wait fence abandoned the command at 20.0 s while the creation was still in
        // flight, so it needs a fence above ffiFence.
        let cmd = ChatCommand.apiNewPublicGroup(
            userId: 1,
            incognito: false,
            relayIds: [1],
            groupProfile: GroupProfile(displayName: "R5CH", fullName: "")
        )
        XCTAssertEqual(commandFence(cmd), PopopxTimeouts.channelCreateCommandFence)
        XCTAssertEqual(seconds(PopopxTimeouts.channelCreateCommandFence), 120, accuracy: 1e-9)
        XCTAssertGreaterThan(PopopxTimeouts.channelCreateCommandFence, PopopxTimeouts.ffiFence)
    }
}

final class PopopxConnectPreparedResultTests: XCTestCase {
    private let user = UserRef(userId: 1, localDisplayName: "alice")
    private let contact = Contact.popopxBridgeIncoming(contactId: 3, displayName: "A1Node")

    func testStartedConnectionAdoptsTheContact() {
        let r: APIResult<ChatResponse1> = .result(.startedConnectionToContact(user: user, contact: contact))
        XCTAssertEqual(connectPreparedContactResult(r)?.contactId, 3)
    }

    func testAlreadyStartedConnectionAdoptsTheContact() {
        // A retry after a late answer gets contactAlreadyExists for the connection the first attempt joined.
        let r: APIResult<ChatResponse1> = .result(.contactAlreadyExists(user: user, contact: contact))
        XCTAssertEqual(connectPreparedContactResult(r)?.contactId, 3)
    }

    func testOtherResultsAdoptNothing() {
        let error: APIResult<ChatResponse1> = .error(.unexpectedResult(type: "contact"))
        XCTAssertNil(connectPreparedContactResult(error))
        let invalid: APIResult<ChatResponse1> = .invalid(type: "contact", json: Data())
        XCTAssertNil(connectPreparedContactResult(invalid))
        XCTAssertNil(connectPreparedContactResult(nil))
    }
}

final class PopopxTaskRegistryTests: XCTestCase {
    private final class Flag: @unchecked Sendable {
        private let lock = NSLock()
        private var v = false

        func set() {
            lock.lock()
            v = true
            lock.unlock()
        }

        var value: Bool {
            lock.lock()
            defer { lock.unlock() }
            return v
        }
    }

    func testRegisteringTheSameIdCancelsTheOldTask() async {
        let registry = PopopxTaskRegistry.shared
        let id = "test.replace.\(UUID().uuidString)"
        let first = Task { _ = try? await Task.sleep(for: .seconds(60)) }
        await registry.register(id, domain: .ai, task: first)
        XCTAssertFalse(first.isCancelled)

        let second = Task { _ = try? await Task.sleep(for: .seconds(60)) }
        await registry.register(id, domain: .ai, task: second)
        XCTAssertTrue(first.isCancelled)
        XCTAssertFalse(second.isCancelled)

        await registry.cancel(id)
        XCTAssertTrue(second.isCancelled)
    }

    func testCancelByDomainOnlyTouchesThatDomain() async {
        let registry = PopopxTaskRegistry.shared
        let a = Task { _ = try? await Task.sleep(for: .seconds(60)) }
        let b = Task { _ = try? await Task.sleep(for: .seconds(60)) }
        await registry.register("test.domain.a", domain: .ai, task: a)
        await registry.register("test.domain.b", domain: .copilot, task: b)

        await registry.cancel(domain: .ai)
        XCTAssertTrue(a.isCancelled)
        XCTAssertFalse(b.isCancelled)

        await registry.cancel(domain: .copilot)
        XCTAssertTrue(b.isCancelled)
    }

    func testDrainWaitsForCancelledTasks() async {
        let registry = PopopxTaskRegistry.shared
        let flag = Flag()
        let task = Task {
            try? await Task.sleep(for: .seconds(60))
            flag.set()
        }
        await registry.register("test.drain.\(UUID().uuidString)", domain: .ai, task: task)

        await registry.drain()
        // drain returns only after the loop ran to completion, not merely asked to stop.
        XCTAssertTrue(flag.value)
    }

    func testLiveCountPrunesCancelledEntries() async {
        let registry = PopopxTaskRegistry.shared
        let before = await registry.liveCount(domain: .copilot)
        let id = "test.livecount.\(UUID().uuidString)"
        let task = Task { _ = try? await Task.sleep(for: .seconds(60)) }
        await registry.register(id, domain: .copilot, task: task)
        let counted = await registry.liveCount(domain: .copilot)
        XCTAssertEqual(counted, before + 1)

        task.cancel()
        let pruned = await registry.liveCount(domain: .copilot)
        XCTAssertEqual(pruned, before)
    }
}

final class PopopxCoordinationStatusTests: XCTestCase {
    func testNodeDeliveryVocabulary() {
        XCTAssertEqual(PopopxCoordinationStatus(nodeDelivery: .delivered), .delivered)
        XCTAssertEqual(PopopxCoordinationStatus(nodeDelivery: .queued), .queued)
        if case let .failed(reason) = PopopxCoordinationStatus(nodeDelivery: .notDelivered) {
            XCTAssertFalse(reason.isEmpty)
        } else {
            XCTFail("notDelivered must read as failed")
        }
    }

    func testMeshRoutingVocabulary() {
        XCTAssertEqual(PopopxCoordinationStatus(meshRouting: .smpOnline), .idle)
        XCTAssertEqual(PopopxCoordinationStatus(meshRouting: .pathUnknown), .idle)
        XCTAssertEqual(PopopxCoordinationStatus(meshRouting: .meshOnly(peerMeshPublicKeyHex: nil)), .inFlight)
        XCTAssertEqual(PopopxCoordinationStatus(meshRouting: .dualChannel(peerMeshPublicKeyHex: "ab")), .inFlight)
        XCTAssertEqual(PopopxCoordinationStatus(meshRouting: .queued(messageCount: 2)), .queued)
        if case .failed = PopopxCoordinationStatus(meshRouting: .unboundStranger) {
        } else {
            XCTFail("an unbound stranger must read as failed")
        }
    }

    func testDeviceSyncVocabulary() {
        XCTAssertEqual(PopopxCoordinationStatus.deviceSync(running: true), .inFlight)
        XCTAssertEqual(PopopxCoordinationStatus.deviceSync(running: false), .idle)
    }
}

final class PopopxAIRuntimeTests: XCTestCase {
    private final class FakeExecutor: PopopxAITaskExecuting, @unchecked Sendable {
        private let lock = NSLock()
        var result = PopopxAITaskResult(status: .delivered)
        var delay: Duration = .zero
        private var lanes: [PopopxAILane] = []

        var laneCount: Int {
            lock.lock()
            defer { lock.unlock() }
            return lanes.count
        }

        func execute(_ lane: PopopxAILane) async -> PopopxAITaskResult {
            lock.lock()
            lanes.append(lane)
            let result = self.result
            let delay = self.delay
            lock.unlock()
            if delay > .zero {
                try? await Task.sleep(for: delay)
            }
            return result
        }
    }

    private func collect(_ stream: AsyncStream<PopopxAITaskEvent>) async -> [PopopxAITaskEvent] {
        var events: [PopopxAITaskEvent] = []
        for await event in stream {
            events.append(event)
        }
        return events
    }

    func testAnswerEmitsQueuedInFlightThenTheTerminalStatus() async {
        let fake = FakeExecutor()
        fake.result = PopopxAITaskResult(status: .delivered, note: "done")
        let runtime = PopopxAIRuntime(executor: fake, registry: PopopxTaskRegistry())

        let stream = await runtime.submit(PopopxAIRuntime.Request(lane: .botStudio(contactId: 7, prompt: "plan my day")))
        let events = await collect(stream)

        XCTAssertEqual(events.map(\.status), [.queued, .inFlight, .delivered])
        XCTAssertEqual(events.last?.note, "done")
        XCTAssertEqual(fake.laneCount, 1)
    }

    func testExecutorFailureSurfacesAsFailed() async {
        let fake = FakeExecutor()
        fake.result = PopopxAITaskResult(status: .failed(reason: "the peer refused"))
        let runtime = PopopxAIRuntime(executor: fake, registry: PopopxTaskRegistry())

        let events = await collect(await runtime.submit(PopopxAIRuntime.Request(lane: .onDevice(prompt: "hi", history: []))))

        XCTAssertEqual(events.last?.status, .failed(reason: "the peer refused"))
    }

    func testDeadlineExpiresWithoutAnAnswer() async {
        let fake = FakeExecutor()
        fake.delay = .seconds(60)
        let runtime = PopopxAIRuntime(executor: fake, registry: PopopxTaskRegistry())

        let request = PopopxAIRuntime.Request(lane: .macNode(contactId: 1, command: PopopxNodeCmd(serviceId: PopopxNodeServiceId.allCases[0], action: "briefing")), deadline: .milliseconds(50))
        let events = await collect(await runtime.submit(request))

        XCTAssertEqual(events.last?.status, .expired)
    }

    func testCancelDowngradesTheAnswerToCancelled() async {
        let fake = FakeExecutor()
        fake.delay = .seconds(60)
        let runtime = PopopxAIRuntime(executor: fake, registry: PopopxTaskRegistry())

        let request = PopopxAIRuntime.Request(id: "test.ai.cancel", lane: .botStudio(contactId: 2, prompt: "slow"))
        let stream = await runtime.submit(request)
        await runtime.cancel(request.id)
        let events = await collect(stream)

        XCTAssertEqual(events.last?.status, .failed(reason: "cancelled"))
    }

    func testDrainCancelsEveryTask() async {
        let fake = FakeExecutor()
        fake.delay = .seconds(60)
        let runtime = PopopxAIRuntime(executor: fake, registry: PopopxTaskRegistry())

        let a = PopopxAIRuntime.Request(id: "test.ai.a", lane: .botStudio(contactId: 3, prompt: "a"))
        let b = PopopxAIRuntime.Request(id: "test.ai.b", lane: .botStudio(contactId: 4, prompt: "b"))
        let streamA = await runtime.submit(a)
        let streamB = await runtime.submit(b)
        await runtime.drain()

        let lastA = await collect(streamA).last
        let lastB = await collect(streamB).last
        XCTAssertEqual(lastA?.status, .failed(reason: "cancelled"))
        XCTAssertEqual(lastB?.status, .failed(reason: "cancelled"))
    }

    func testBotStudioWireKeepsTheControlMarker() {
        let line = PopopxAIBotStudioWire.wireText(prompt: "make a todo list")
        XCTAssertTrue(line.hasPrefix(PopopxSysMarker.marker + "BOT_STUDIO_V1::"))
        XCTAssertTrue(PopopxSysMarker.isSignalText(line))
    }
}
