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

    func testContactLinkCreationGetsItsOwnRelayRoundTripFence() {
        // A healthy apiAddContact measured about 29 s on device; the 20 s single-wait fence
        // abandoned it while the core went on to insert a pending connection row, so every
        // retry minted another row. The command gets 120 s and the screen fallback covers the
        // whole failover chain (three attempts plus backoff).
        let cmd = ChatCommand.apiAddContact(userId: 1, incognito: false)
        XCTAssertEqual(commandFence(cmd), PopopxTimeouts.contactLinkCreateCommandFence)
        XCTAssertEqual(seconds(PopopxTimeouts.contactLinkCreateCommandFence), 120, accuracy: 1e-9)
        XCTAssertEqual(seconds(PopopxTimeouts.contactLinkCreateFence), 420, accuracy: 1e-9)
        XCTAssertGreaterThan(PopopxTimeouts.contactLinkCreateCommandFence, PopopxTimeouts.ffiFence)
        XCTAssertGreaterThan(PopopxTimeouts.contactLinkCreateFence, PopopxTimeouts.contactLinkCreateCommandFence * 3)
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

    func testUniqueConnectionConstraintIsRecognisedOnlyForConnectionsContactId() {
        XCTAssertTrue(popopxIsUniqueConnectionConstraintMessage("UNIQUE constraint failed: connections.contact_id"))
        XCTAssertTrue(popopxIsUniqueConnectionConstraintMessage("store error: UNIQUE constraint failed: connections.contact_id"))
        XCTAssertFalse(popopxIsUniqueConnectionConstraintMessage("UNIQUE constraint failed: contacts.contact_id"))
        XCTAssertFalse(popopxIsUniqueConnectionConstraintMessage("database is locked"))

        let unique: APIResult<ChatResponse1> = .error(.errorStore(storeError: .dBException(message: "UNIQUE constraint failed: connections.contact_id")))
        XCTAssertTrue(popopxConnectionAlreadyExistsError(unique))
        let other: APIResult<ChatResponse1> = .error(.errorStore(storeError: .dBException(message: "database is locked")))
        XCTAssertFalse(popopxConnectionAlreadyExistsError(other))
        let duplicateCall: APIResult<ChatResponse1> = .result(.contactAlreadyExists(user: user, contact: contact))
        XCTAssertFalse(popopxConnectionAlreadyExistsError(duplicateCall))
        XCTAssertFalse(popopxConnectionAlreadyExistsError(nil as APIResult<ChatResponse1>?))
    }

    func testUniqueConstraintAdoptsTheExistingDirectContactInsteadOfAlerting() {
        let unique: APIResult<ChatResponse1> = .error(.errorStore(storeError: .dBException(message: "UNIQUE constraint failed: connections.contact_id")))
        XCTAssertNil(connectPreparedContactResult(unique), "without a lookup there is no contact to adopt")
        var lookedUp: Int64?
        let adopted = connectPreparedContactResult(unique, contactId: 3, lookupContact: { id in
            lookedUp = id
            return self.contact
        })
        XCTAssertEqual(adopted?.contactId, 3)
        XCTAssertEqual(lookedUp, 3)
        XCTAssertNil(connectPreparedContactResult(unique, contactId: 3, lookupContact: { _ in nil }))
    }

    func testContactAlreadyConnectedCoversInFlightAndEstablishedStatuses() {
        let connected: [ConnStatus] = [.joined, .requested, .accepted, .sndReady, .ready]
        for status in connected {
            var candidate = Contact.popopxBridgeIncoming(contactId: 4, displayName: "peer")
            candidate.activeConn?.connStatus = status
            XCTAssertTrue(popopxContactIsAlreadyConnected(candidate), "status \(status) must hide the Connect card")
        }
        let notConnected: [ConnStatus] = [.new, .prepared, .deleted, .failed(connError: "x")]
        for status in notConnected {
            var candidate = Contact.popopxBridgeIncoming(contactId: 4, displayName: "peer")
            candidate.activeConn?.connStatus = status
            XCTAssertFalse(popopxContactIsAlreadyConnected(candidate), "status \(status) still needs the Connect action")
        }
        var inactive = Contact.popopxBridgeIncoming(contactId: 4, displayName: "peer")
        inactive.contactStatus = .deleted
        XCTAssertFalse(popopxContactIsAlreadyConnected(inactive))
        var noConnection = Contact.popopxBridgeIncoming(contactId: 4, displayName: "peer")
        noConnection.activeConn = nil
        XCTAssertFalse(popopxContactIsAlreadyConnected(noConnection))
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

// MARK: - Contact-link creation gate (Bug 4)

private final class PopopxLinkGateCounter: @unchecked Sendable {
    private let lock = NSLock()
    private var value = 0

    @discardableResult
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

@MainActor
private final class PopopxLinkOutcomeBox {
    var outcome: PopopxContactLinkCreationOutcome?
}

@MainActor
private func popopxWaitOnMain(_ timeout: Duration = .seconds(5), _ condition: () -> Bool) async -> Bool {
    let clock = ContinuousClock()
    let deadline = clock.now + timeout
    while clock.now < deadline {
        if condition() { return true }
        try? await Task.sleep(for: .milliseconds(5))
    }
    return condition()
}

@MainActor
final class PopopxContactLinkCreationGateTests: XCTestCase {
    private static func link(_ tag: String) -> CreatedConnLink {
        CreatedConnLink(connFullLink: "https://smp1.example.invalid/a#\(tag)", connShortLink: nil)
    }

    private static func pending(_ id: Int64) -> PendingContactConnection {
        var connection = PendingContactConnection.getSampleData()
        connection.pccConnId = id
        connection.connLinkInv = link("pending-\(id)")
        return connection
    }

    func testConcurrentCreatesShareOneInFlightCommand() async {
        let gate = PopopxContactLinkCreationGate()
        let counter = PopopxLinkGateCounter()
        let pair = (Self.link("one"), Self.pending(11))
        let box = PopopxLinkOutcomeBox()
        let first = Task { @MainActor in
            box.outcome = await gate.create(incognito: false, reusePending: true, pendingExists: { _ in true }) {
                counter.next()
                try? await Task.sleep(for: .milliseconds(120))
                return pair
            }
        }
        let started = await popopxWaitOnMain { counter.count == 1 }
        XCTAssertTrue(started, "the first operation must be in flight before the second tap")
        let second = await gate.create(incognito: false, reusePending: true, pendingExists: { _ in true }) {
            counter.next()
            return (Self.link("two"), Self.pending(22))
        }
        await first.value
        XCTAssertEqual(counter.count, 1, "a second tap while the command is in flight must not mint again")
        XCTAssertEqual(box.outcome?.didRun, true)
        XCTAssertFalse(second.didRun)
        XCTAssertEqual(second.pair?.0.connFullLink, pair.0.connFullLink)
        XCTAssertEqual(box.outcome?.pair?.1.pccConnId, 11)
        XCTAssertEqual(second.pair?.1.pccConnId, 11)
    }

    func testFreshLinkCallersSerializeWithoutSharingTheirLink() async {
        let gate = PopopxContactLinkCreationGate()
        let counter = PopopxLinkGateCounter()
        let first = Task { @MainActor in
            await gate.create(incognito: true, pendingExists: { _ in true }) {
                let n = counter.next()
                try? await Task.sleep(for: .milliseconds(100))
                return (Self.link("fresh-\(n)"), Self.pending(Int64(80 + n)))
            }
        }
        let started = await popopxWaitOnMain { counter.count == 1 }
        XCTAssertTrue(started, "the first fresh command must be in flight before the second mints")
        let second = await gate.create(incognito: true, pendingExists: { _ in true }) {
            let n = counter.next()
            return (Self.link("fresh-\(n)"), Self.pending(Int64(80 + n)))
        }
        let firstOutcome = await first.value
        XCTAssertTrue(firstOutcome.didRun)
        XCTAssertTrue(second.didRun, "a fresh-link caller must run its own command")
        XCTAssertEqual(counter.count, 2)
        XCTAssertNotEqual(firstOutcome.pair?.0.connFullLink, second.pair?.0.connFullLink)
        XCTAssertNotEqual(firstOutcome.pair?.1.pccConnId, second.pair?.1.pccConnId)
    }

    func testPendingLinkIsReusedOnlyWhileItsRowExists() async {
        let gate = PopopxContactLinkCreationGate()
        let counter = PopopxLinkGateCounter()
        let firstPair = (Self.link("one"), Self.pending(21))
        let secondPair = (Self.link("two"), Self.pending(22))
        var pendingExists = true

        let first = await gate.create(incognito: false, reusePending: true, pendingExists: { _ in pendingExists }) {
            counter.next()
            return firstPair
        }
        XCTAssertTrue(first.didRun)
        XCTAssertEqual(first.pair?.0.connFullLink, "https://smp1.example.invalid/a#one")

        let reused = await gate.create(incognito: false, reusePending: true, pendingExists: { _ in pendingExists }) {
            counter.next()
            return secondPair
        }
        XCTAssertFalse(reused.didRun, "a live pending row must be reused instead of minting a duplicate")
        XCTAssertEqual(reused.pair?.0.connFullLink, "https://smp1.example.invalid/a#one")
        XCTAssertEqual(counter.count, 1)

        pendingExists = false
        let fresh = await gate.create(incognito: false, reusePending: true, pendingExists: { _ in pendingExists }) {
            counter.next()
            return secondPair
        }
        XCTAssertTrue(fresh.didRun, "a consumed pending row must mint a fresh link")
        XCTAssertEqual(fresh.pair?.0.connFullLink, "https://smp1.example.invalid/a#two")
        XCTAssertEqual(counter.count, 2)

        pendingExists = true
        let cachedAgain = await gate.create(incognito: false, reusePending: true, pendingExists: { _ in pendingExists }) {
            counter.next()
            return (Self.link("three"), Self.pending(23))
        }
        XCTAssertFalse(cachedAgain.didRun)
        XCTAssertEqual(cachedAgain.pair?.0.connFullLink, "https://smp1.example.invalid/a#two")
        XCTAssertEqual(counter.count, 2)
    }

    func testExistingPendingRowSeedsReuseCache() async {
        let gate = PopopxContactLinkCreationGate()
        let counter = PopopxLinkGateCounter()
        let existingQueries = PopopxLinkGateCounter()
        let existing = (Self.link("existing"), Self.pending(25))
        var pendingExists = true

        let reused = await gate.create(
            incognito: false,
            reusePending: true,
            existingPending: {
                existingQueries.next()
                return existing
            },
            pendingExists: { _ in pendingExists }
        ) {
            counter.next()
            return (Self.link("unused"), Self.pending(26))
        }
        XCTAssertFalse(reused.didRun, "an existing pending row already supplies the current link")
        XCTAssertEqual(reused.pair?.0.connFullLink, "https://smp1.example.invalid/a#existing")
        XCTAssertEqual(reused.pair?.1.pccConnId, 25)
        XCTAssertEqual(counter.count, 0)
        XCTAssertEqual(existingQueries.count, 1)

        let cached = await gate.create(
            incognito: false,
            reusePending: true,
            existingPending: {
                existingQueries.next()
                return nil
            },
            pendingExists: { _ in pendingExists }
        ) {
            counter.next()
            return (Self.link("unused-2"), Self.pending(27))
        }
        XCTAssertFalse(cached.didRun, "the existing row must seed the cache so later callers do not rescan or mint")
        XCTAssertEqual(cached.pair?.0.connFullLink, "https://smp1.example.invalid/a#existing")
        XCTAssertEqual(counter.count, 0)
        XCTAssertEqual(existingQueries.count, 1)

        pendingExists = false
        let fresh = await gate.create(
            incognito: false,
            reusePending: true,
            existingPending: { nil },
            pendingExists: { _ in pendingExists }
        ) {
            counter.next()
            return (Self.link("fresh"), Self.pending(28))
        }
        XCTAssertTrue(fresh.didRun)
        XCTAssertEqual(fresh.pair?.0.connFullLink, "https://smp1.example.invalid/a#fresh")
        XCTAssertEqual(counter.count, 1)
    }

    func testForceNewBypassesAndReplacesTheCachedPendingLink() async {
        let gate = PopopxContactLinkCreationGate()
        let counter = PopopxLinkGateCounter()
        let firstPair = (Self.link("one"), Self.pending(31))
        let secondPair = (Self.link("two"), Self.pending(32))

        _ = await gate.create(incognito: false, reusePending: true, pendingExists: { _ in true }) {
            counter.next()
            return firstPair
        }
        let forced = await gate.create(incognito: false, forceNew: true, reusePending: true, pendingExists: { _ in true }) {
            counter.next()
            return secondPair
        }
        XCTAssertTrue(forced.didRun)
        XCTAssertEqual(forced.pair?.0.connFullLink, "https://smp1.example.invalid/a#two")

        let reused = await gate.create(incognito: false, reusePending: true, pendingExists: { _ in true }) {
            counter.next()
            return (Self.link("three"), Self.pending(33))
        }
        XCTAssertFalse(reused.didRun)
        XCTAssertEqual(reused.pair?.0.connFullLink, "https://smp1.example.invalid/a#two", "a successful New code becomes the current pending link")
        XCTAssertEqual(counter.count, 2)
    }

    func testForceNewFailureInvalidatesTheCachedPendingLink() async {
        let gate = PopopxContactLinkCreationGate()
        let counter = PopopxLinkGateCounter()
        _ = await gate.create(incognito: false, reusePending: true, pendingExists: { _ in true }) {
            counter.next()
            return (Self.link("one"), Self.pending(41))
        }
        let forced = await gate.create(incognito: false, forceNew: true, reusePending: true, pendingExists: { _ in true }) {
            counter.next()
            return nil
        }
        XCTAssertTrue(forced.didRun)
        XCTAssertNil(forced.pair)

        let fresh = await gate.create(incognito: false, reusePending: true, pendingExists: { _ in true }) {
            counter.next()
            return (Self.link("three"), Self.pending(43))
        }
        XCTAssertTrue(fresh.didRun, "the invalidated cache must not serve the older link")
        XCTAssertEqual(fresh.pair?.0.connFullLink, "https://smp1.example.invalid/a#three")
        XCTAssertEqual(counter.count, 3)
    }

    func testNonReusingCallersNeverShareOrCacheAPendingLink() async {
        let gate = PopopxContactLinkCreationGate()
        let counter = PopopxLinkGateCounter()
        let first = await gate.create(incognito: false, pendingExists: { _ in true }) {
            counter.next()
            return (Self.link("one"), Self.pending(51))
        }
        let second = await gate.create(incognito: false, pendingExists: { _ in true }) {
            counter.next()
            return (Self.link("two"), Self.pending(52))
        }
        XCTAssertTrue(first.didRun)
        XCTAssertTrue(second.didRun, "a voucher/blind-relay caller requires a fresh link every time")
        XCTAssertEqual(second.pair?.0.connFullLink, "https://smp1.example.invalid/a#two")
        XCTAssertEqual(counter.count, 2)

        let reusing = await gate.create(incognito: false, reusePending: true, pendingExists: { _ in true }) {
            counter.next()
            return (Self.link("three"), Self.pending(53))
        }
        XCTAssertTrue(reusing.didRun, "non-reusing calls must not seed the reuse cache")
        XCTAssertEqual(counter.count, 3)
    }

    func testFailureIsNotCachedAndTheNextCallRunsAgain() async {
        let gate = PopopxContactLinkCreationGate()
        let counter = PopopxLinkGateCounter()
        let first = await gate.create(incognito: false, reusePending: true, pendingExists: { _ in true }) {
            counter.next()
            return nil
        }
        XCTAssertTrue(first.didRun)
        XCTAssertNil(first.pair)
        let second = await gate.create(incognito: false, reusePending: true, pendingExists: { _ in true }) {
            counter.next()
            return (Self.link("retry"), Self.pending(62))
        }
        XCTAssertTrue(second.didRun)
        XCTAssertEqual(second.pair?.0.connFullLink, "https://smp1.example.invalid/a#retry")
        XCTAssertEqual(counter.count, 2)
    }

    func testIncognitoAndNonIncognitoPendingLinksHaveSeparateLanes() async {
        let gate = PopopxContactLinkCreationGate()
        let counter = PopopxLinkGateCounter()
        let first = await gate.create(incognito: false, reusePending: true, pendingExists: { _ in true }) {
            counter.next()
            return (Self.link("normal"), Self.pending(71))
        }
        let second = await gate.create(incognito: true, reusePending: true, pendingExists: { _ in true }) {
            counter.next()
            return (Self.link("incognito"), Self.pending(72))
        }
        XCTAssertTrue(first.didRun)
        XCTAssertTrue(second.didRun)
        XCTAssertEqual(counter.count, 2)
        let reused = await gate.create(incognito: false, reusePending: true, pendingExists: { _ in true }) {
            counter.next()
            return (Self.link("unused"), Self.pending(73))
        }
        XCTAssertFalse(reused.didRun)
        XCTAssertEqual(reused.pair?.0.connFullLink, "https://smp1.example.invalid/a#normal")
    }
}

// MARK: - Profile card pending-row cleanup (Bug 4 regression)

final class PopopxProfileCardPendingCleanupTests: XCTestCase {
    private static let repoRoot = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()

    private func source(_ relativePath: String) throws -> String {
        let url = Self.repoRoot.appendingPathComponent(relativePath)
        return PopopxHealthPrivacyTests.strippingComments(try String(contentsOf: url, encoding: .utf8))
    }

    private func pending(
        _ id: Int64,
        status: ConnStatus = .new,
        viaContactUri: Bool = false,
        groupLinkId: String? = nil
    ) -> PendingContactConnection {
        var connection = PendingContactConnection.getSampleData(status, viaContactUri: viaContactUri)
        connection.pccConnId = id
        connection.groupLinkId = groupLinkId
        connection.connLinkInv = CreatedConnLink(
            connFullLink: "https://smp1.example.invalid/a#pending-\(id)",
            connShortLink: nil
        )
        return connection
    }

    func testForceNewPlanDeletesOnlyPreviousProfileCardPendingRows() {
        let pending = [
            self.pending(101),
            self.pending(102),
            self.pending(103),
            self.pending(200),
            self.pending(201, viaContactUri: true),
            self.pending(202, status: .joined),
            self.pending(203, groupLinkId: "group-link")
        ]
        let plan = PopopxProfileCardPendingCleanup.plan(
            trackedIds: [101, 102, 103, 999],
            pendingConnections: pending,
            newConnectionId: 103,
            adoptNew: true
        )
        XCTAssertEqual(plan.deleteIds, [101, 102], "only tracked old profile-card pending rows are deleted")
        XCTAssertEqual(plan.retainedTrackedIds, [103], "the freshly minted card row is the only one kept")
        XCTAssertFalse(plan.deleteIds.contains(200), "an ordinary external one-time invite must never be touched")
        XCTAssertFalse(plan.deleteIds.contains(201), "an incoming via-contact-URI invitation must never be touched")
        XCTAssertFalse(plan.deleteIds.contains(202), "a non-pending connection must never be touched")
        XCTAssertFalse(plan.deleteIds.contains(203), "a group-link pending row must never be touched")
    }

    func testReusingAnOrdinaryExternalInviteDoesNotAdoptIt() {
        let pending = [self.pending(200)]
        let reused = PopopxProfileCardPendingCleanup.plan(
            trackedIds: [],
            pendingConnections: pending,
            newConnectionId: 200,
            adoptNew: false
        )
        XCTAssertTrue(reused.deleteIds.isEmpty)
        XCTAssertTrue(reused.retainedTrackedIds.isEmpty, "a cached link minted by another flow is not owned by the profile card")

        let owned = PopopxProfileCardPendingCleanup.plan(
            trackedIds: [],
            pendingConnections: pending,
            newConnectionId: 200,
            adoptNew: true
        )
        XCTAssertTrue(owned.deleteIds.isEmpty)
        XCTAssertEqual(owned.retainedTrackedIds, [200], "a row actually minted for the card becomes its current row")
    }

    func testRepeatedNewCodesAlwaysLeaveOneProfileCardPendingRow() {
        var tracked: Set<Int64> = []
        var pending = [self.pending(1)]
        var plan = PopopxProfileCardPendingCleanup.plan(
            trackedIds: tracked,
            pendingConnections: pending,
            newConnectionId: 1,
            adoptNew: true
        )
        tracked = plan.retainedTrackedIds
        XCTAssertEqual(tracked, [1])

        for next in Int64(2)...Int64(5) {
            pending.append(self.pending(next))
            plan = PopopxProfileCardPendingCleanup.plan(
                trackedIds: tracked,
                pendingConnections: pending,
                newConnectionId: next,
                adoptNew: true
            )
            pending.removeAll { plan.deleteIds.contains($0.pccConnId) }
            tracked = plan.retainedTrackedIds
            XCTAssertEqual(tracked, [next])
            XCTAssertEqual(pending.count, 1, "after New code the list must contain only the current profile-card placeholder")
        }
    }

    func testMintForceNewWiresProfileCardCleanupToTheSheet() throws {
        let sheet = try source("apps/ios/Shared/Features/PersonalProfile/ProfileQRCodeSheet.swift")
        XCTAssertEqual(sheet.components(separatedBy: "await mint(forceNew: true)").count - 1, 2, "Retry and New code both force a fresh code")
        XCTAssertTrue(sheet.contains("profileCard: true"))

        let invite = try source("apps/ios/Shared/Navigation/PopopxTelemetryHeader.swift")
        XCTAssertTrue(invite.contains("profileCard: Bool = false"))
        XCTAssertTrue(invite.contains("reusePending: true, profileCard: profileCard"))

        let api = try source("apps/ios/Shared/Model/POPOPXAPI.swift")
        XCTAssertTrue(api.contains("profileCard: Bool = false"))
        XCTAssertTrue(api.contains("PopopxProfileCardPendingTracker.handleMintedConnection("))
        let start = try XCTUnwrap(api.range(of: "enum PopopxProfileCardPendingCleanup")?.lowerBound)
        let end = try XCTUnwrap(api.range(of: "func popopxReusablePendingInvite", range: start..<api.endIndex)?.lowerBound)
        let cleanup = String(api[start..<end])
        XCTAssertTrue(cleanup.contains("apiDeleteChat(type: .contactConnection, id: id, chatDeleteMode: .full(notify: false))"))
        XCTAssertTrue(cleanup.contains("ChatModel.shared.removeChat(\":\\(id)\")"))
        XCTAssertFalse(cleanup.contains("apiDeleteContact"), "real established contacts must never be deleted")
        XCTAssertFalse(cleanup.contains("type: .direct"), "direct contact chats must never be deleted")
    }
}

// MARK: - Device QA defect source tripwires (Bugs 3 and 4)

final class PopopxDualDeviceFixSourceTests: XCTestCase {
    private static let repoRoot = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent() // POPOPX Snapshots
        .deletingLastPathComponent() // ios
        .deletingLastPathComponent() // apps
        .deletingLastPathComponent() // repo root

    private func source(_ relativePath: String) throws -> String {
        let url = Self.repoRoot.appendingPathComponent(relativePath)
        return PopopxHealthPrivacyTests.strippingComments(try String(contentsOf: url, encoding: .utf8))
    }

    func testContactConnectedUpdatesTheModelThenNotifiesTheOpenChat() throws {
        let api = try source("apps/ios/Shared/Model/POPOPXAPI.swift")
        let start = try XCTUnwrap(api.range(of: "case let .contactConnected(user, contact, _):")?.lowerBound)
        let end = try XCTUnwrap(api.range(of: "case let .contactConnecting(user, contact):", range: start..<api.endIndex)?.lowerBound)
        let handler = String(api[start..<end])
        XCTAssertTrue(handler.contains("m.updateContact(contact)"))
        let updateIndex = try XCTUnwrap(handler.range(of: "m.updateContact(contact)")?.lowerBound)
        let postIndex = try XCTUnwrap(handler.range(of: "NotificationCenter.default.post(name: .popopxContactConnected")?.lowerBound)
        XCTAssertLessThan(updateIndex, postIndex, "the notification must fire after the model already carries the connected contact")
    }

    func testOpenChatViewResynchronizesItsChatOnModelAndNotificationEvents() throws {
        let view = try source("apps/ios/Shared/Views/Chat/ChatView.swift")
        XCTAssertTrue(view.contains(".onReceive(chatModel.$chats)"))
        XCTAssertTrue(view.contains(".onReceive(NotificationCenter.default.publisher(for: .popopxContactConnected))"))
        XCTAssertTrue(view.contains("popopxSyncChatFromModel()"))
        let syncStart = try XCTUnwrap(view.range(of: "private func popopxSyncChatFromModel()")?.lowerBound)
        let syncEnd = try XCTUnwrap(view.range(of: "private func handleChatIdChange", range: syncStart..<view.endIndex)?.lowerBound)
        let sync = String(view[syncStart..<syncEnd])
        XCTAssertTrue(sync.contains("chatModel.getChat(chatId)"))
        XCTAssertTrue(sync.contains("chat = current"))
    }

    func testConnectTapIsIdempotentAndRefreshesInsteadOfShowingTheDatabaseError() throws {
        let compose = try source("apps/ios/Shared/Views/Chat/ComposeMessage/ComposeView.swift")
        let start = try XCTUnwrap(compose.range(of: "private func sendConnectPreparedContact()")?.lowerBound)
        let end = try XCTUnwrap(compose.range(of: "private func connectPreparedGroup()", range: start..<compose.endIndex)?.lowerBound)
        let connect = String(compose[start..<end])
        let guardIndex = try XCTUnwrap(connect.range(of: "guard !composeState.inProgress else { return }")?.lowerBound)
        let precheckIndex = try XCTUnwrap(connect.range(of: "popopxContactIsAlreadyConnected(contact)")?.lowerBound)
        let claimIndex = try XCTUnwrap(connect.range(of: "composeState.inProgress = true")?.lowerBound)
        let taskIndex = try XCTUnwrap(connect.range(of: "Task {")?.lowerBound)
        XCTAssertLessThan(guardIndex, claimIndex)
        XCTAssertLessThan(precheckIndex, taskIndex)
        XCTAssertLessThan(claimIndex, taskIndex, "the loading latch must be claimed synchronously before the Task")
        XCTAssertTrue(connect.contains("apiConnectPreparedContact"))
        XCTAssertTrue(compose.contains("(composeState.inProgress || composeState.progressByTimeout)"))

        let api = try source("apps/ios/Shared/Model/POPOPXAPI.swift")
        XCTAssertTrue(api.contains("popopxIsUniqueConnectionConstraintMessage"))
        XCTAssertTrue(api.contains("connectPreparedContactResult(r, contactId: contactId, lookupContact: popopxLookupDirectContact)"))
        let alertStart = try XCTUnwrap(api.range(of: "private func connectionErrorAlert")?.lowerBound)
        let alertEnd = try XCTUnwrap(api.range(of: "func apiPrepareContact", range: alertStart..<api.endIndex)?.lowerBound)
        let alert = String(api[alertStart..<alertEnd])
        XCTAssertTrue(alert.contains("case .errorStore(.dBException) = r.unexpected"))
        XCTAssertTrue(alert.contains("The service did not respond. Please try again."))
    }

    func testProfileQRIsSquareWithWhiteQuietZoneAndNoFixedHeightClip() throws {
        let sheet = try source("apps/ios/Shared/Features/PersonalProfile/ProfileQRCodeSheet.swift")
        XCTAssertTrue(sheet.contains(".aspectRatio(1, contentMode: .fit)"))
        XCTAssertTrue(sheet.contains(".padding(Pass.qrQuietZone)"))
        XCTAssertTrue(sheet.contains(".background(Color.white"))
        XCTAssertTrue(sheet.contains("static let qrQuietZone: CGFloat = 16"))
        XCTAssertFalse(sheet.contains("qrPlaceholderHeight"), "the fixed placeholder height that clipped the code must be gone")
        XCTAssertTrue(sheet.contains("await mint(forceNew: true)"), "Retry and New code must request a fresh link")

        let me = try source("apps/ios/Shared/Features/Me/PopopxMeView.swift")
        let sheetStart = try XCTUnwrap(me.range(of: "ProfileQRCodeSheet(identityName:")?.lowerBound)
        let tail = String(me[sheetStart...].prefix(260))
        XCTAssertTrue(tail.contains(".presentationDetents([.large])"), "the QR sheet must use the large detent so its footer cannot clip the code")
    }

    func testContactLinkCreationCallSitesOptIntoReuseAndCoverTheWholeFailoverChain() throws {
        let api = try source("apps/ios/Shared/Model/POPOPXAPI.swift")
        let gateStart = try XCTUnwrap(api.range(of: "final class PopopxContactLinkCreationGate")?.lowerBound)
        let gateEnd = try XCTUnwrap(api.range(of: "func apiSetConnectionIncognito", range: gateStart..<api.endIndex)?.lowerBound)
        let gateAndApi = String(api[gateStart..<gateEnd])
        XCTAssertTrue(gateAndApi.contains("if let task = inFlight[lane]"))
        XCTAssertTrue(gateAndApi.contains("if reusePending, !forceNew, let entry = cached[incognito]"))
        XCTAssertTrue(gateAndApi.contains("existingPending: reusePending ? { popopxReusablePendingInvite(incognito: incognito) } : nil"))
        XCTAssertTrue(gateAndApi.contains("PopopxSystemChatFilter.hides(chat.chatInfo, refs: refs)"))
        XCTAssertTrue(gateAndApi.contains("ChatModel.shared.updateContactConnection(connection)"))
        XCTAssertTrue(gateAndApi.contains("if outcome.didRun"))
        XCTAssertTrue(gateAndApi.contains("PopopxCreationFailover.runCommand("))
        XCTAssertTrue(gateAndApi.contains(".apiAddContact(userId: userId, incognito: incognito)"))

        let invite = try source("apps/ios/Shared/Navigation/PopopxTelemetryHeader.swift")
        XCTAssertTrue(invite.contains("apiAddContact(incognito: incognito, forceNew: forceNew, reusePending: true, profileCard: profileCard)"))
        let newChat = try source("apps/ios/Shared/Views/NewChat/NewChatView.swift")
        XCTAssertTrue(newChat.contains("apiAddContact(incognito: incognitoGroupDefault.get(), reusePending: true)"))
        XCTAssertTrue(newChat.contains("timeout: PopopxTimeouts.contactLinkCreateFence"))
        XCTAssertFalse(newChat.contains("PopopxAsyncActionGate.defaultTimeout"), "the 15 s default must not cut a healthy mint")
    }
}

// MARK: - Official link guard and routing-alert redaction

final class PopopxOfficialLinkAndErrorRedactionTests: XCTestCase {
    private static let repoRoot = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()

    private func source(_ relativePath: String) throws -> String {
        let url = Self.repoRoot.appendingPathComponent(relativePath)
        return PopopxHealthPrivacyTests.strippingComments(try String(contentsOf: url, encoding: .utf8))
    }

    private func assertGenericAlert(
        _ alert: (title: String, message: String?)?,
        file: StaticString = #filePath,
        line: UInt = #line
    ) {
        guard let alert else {
            XCTFail("expected a generic connection-failure alert", file: file, line: line)
            return
        }
        XCTAssertEqual(alert.title, popopxConnectionFailureTitle, file: file, line: line)
        XCTAssertEqual(alert.message, popopxConnectionFailureMessage, file: file, line: line)
        let text = ((alert.message ?? "") + " " + alert.title).lowercased()
        XCTAssertFalse(text.contains(".invalid"), file: file, line: line)
        XCTAssertFalse(text.contains("example"), file: file, line: line)
    }

    func testPlaceholderOfficialLinksAreNeverDialable() {
        XCTAssertNil(PopopxOfficialLinks.dialableOfficialLink("https://smp2.example.invalid/g#GmC?c=key"))
        XCTAssertNil(PopopxOfficialLinks.dialableOfficialLink("https://smp6.EXAMPLE.INVALID/a#abc?c=key"))
        XCTAssertNil(PopopxOfficialLinks.dialableOfficialLink("https://smp2%2eexample.invalid/g#GmC"))
        XCTAssertNil(PopopxOfficialLinks.dialableOfficialLink("https://$(OFFICIAL_HOST)/g#GmC"))
        XCTAssertNil(PopopxOfficialLinks.dialableOfficialLink("http://relay.example.org/g#GmC"))
        XCTAssertNil(PopopxOfficialLinks.dialableOfficialLink("   "))

        let placeholders = PopopxOfficialLinks.subscriptionLinks(
            channel: "https://smp2.example.invalid/g#GmC?c=key",
            bot: "https://smp6.example.invalid/a#BLT?c=key"
        )
        XCTAssertTrue(placeholders.isEmpty)

        if PopopxOfficialConfigLinks.officialConfigChannelURI.lowercased().contains(".invalid") {
            XCTAssertNil(PopopxOfficialLinks.officialChannelURI)
            XCTAssertNil(PopopxOfficialLinks.officialChannelURL)
            XCTAssertTrue(PopopxOfficialLinks.subscriptionLinks().isEmpty)
        }
    }

    func testValidOfficialLinksArePreservedVerbatimAndPartialConfigurationStillSeeds() {
        let channel = "  https://relay.example.org/g#id?c=key&x=1  \n"
        XCTAssertEqual(PopopxOfficialLinks.dialableOfficialLink(channel), "https://relay.example.org/g#id?c=key&x=1")

        let links = PopopxOfficialLinks.subscriptionLinks(
            channel: channel,
            bot: "https://smp6.example.invalid/a#id"
        )
        XCTAssertEqual(links.channel, "https://relay.example.org/g#id?c=key&x=1")
        XCTAssertNil(links.bot)
        XCTAssertFalse(links.isEmpty)
    }

    func testTeamURLAcceptsOnlyNonPlaceholderCanonicalAndHTTPSLinks() {
        let canonical = URL(string: "popopx:/contact#/?v=6-8&smp=smp%3A%2F%2Frelay.example.org%2Fabc%23%2F%3Fq%3Dc")!
        XCTAssertTrue(PopopxOfficialLinks.isDialableTeamURL(canonical))
        XCTAssertTrue(PopopxOfficialLinks.isDialableTeamURL(URL(string: "https://relay.example.org/contact")!))
        XCTAssertFalse(PopopxOfficialLinks.isDialableTeamURL(nil))
        XCTAssertFalse(PopopxOfficialLinks.isDialableTeamURL(URL(string: "popopx:/contact#/?smp=smp%3A%2F%2Fsmp1.example.invalid%2Fabc")!))
        XCTAssertFalse(PopopxOfficialLinks.isDialableTeamURL(URL(string: "https://smp1.example.invalid/contact")!))
        XCTAssertFalse(PopopxOfficialLinks.isDialableTeamURL(URL(string: "ftp://relay.example.org/contact")!))
    }

    func testRoutingErrorsShowOnlyTheGenericConnectionFailureMessage() {
        let proxyTimeout = ChatError.errorAgent(agentError: .PROXY(
            proxyServer: "smp1.example.invalid:5223",
            relayServer: "smp2.example.invalid",
            proxyErr: .protocolError(protocolErr: .PROXY(proxyErr: .BROKER(brokerErr: .TIMEOUT)))
        ))
        let smpTimeout = ChatError.errorAgent(agentError: .SMP(
            serverAddress: "smp2.example.invalid",
            smpErr: .PROXY(proxyErr: .BROKER(brokerErr: .NETWORK(networkError: .unknownCAError)))
        ))
        let noSession = ChatError.errorAgent(agentError: .PROXY(
            proxyServer: "smp1.example.invalid",
            relayServer: "smp2.example.invalid",
            proxyErr: .protocolError(protocolErr: .PROXY(proxyErr: .NO_SESSION))
        ))
        let brokerTimeout = ChatError.errorAgent(agentError: .BROKER(
            brokerAddress: "smp1.example.invalid",
            brokerErr: .TIMEOUT
        ))
        let brokerBadCert = ChatError.errorAgent(agentError: .BROKER(
            brokerAddress: "smp1.example.invalid",
            brokerErr: .NETWORK(networkError: .unknownCAError)
        ))

        assertGenericAlert(getNetworkErrorAlert(proxyTimeout))
        assertGenericAlert(getNetworkErrorAlert(smpTimeout))
        assertGenericAlert(getNetworkErrorAlert(noSession))
        assertGenericAlert(getNetworkErrorAlert(brokerTimeout))
        assertGenericAlert(getNetworkErrorAlert(brokerBadCert))

        assertGenericAlert(retryableNetworkErrorAlert(proxyTimeout))
        assertGenericAlert(retryableNetworkErrorAlert(noSession))
        assertGenericAlert(retryableNetworkErrorAlert(brokerTimeout))
        XCTAssertNil(retryableNetworkErrorAlert(smpTimeout))
        XCTAssertNil(retryableNetworkErrorAlert(brokerBadCert))
    }

    func testErrorMessageSanitizerHidesHostsIPsAndURLsButKeepsPlainText() {
        let proxyError = ChatError.errorAgent(agentError: .PROXY(
            proxyServer: "smp1.example.invalid:5223",
            relayServer: "smp2.example.invalid",
            proxyErr: .protocolError(protocolErr: .PROXY(proxyErr: .BROKER(brokerErr: .TIMEOUT)))
        ))
        let text = chatErrorString(proxyError)
        XCTAssertFalse(text.lowercased().contains(".invalid"))
        XCTAssertFalse(text.contains("smp1"))
        XCTAssertFalse(text.contains("smp2"))

        let json = chatErrorString(.invalidJSON(json: Data("{\"server\":\"smp2.example.invalid\"}".utf8)))
        XCTAssertFalse(json.contains("example.invalid"))

        XCTAssertEqual(popopxSanitizeUserErrorText("Connection failed: TIMEOUT"), "Connection failed: TIMEOUT")
        XCTAssertEqual(popopxSanitizeUserErrorText("connect smp://abc@relay.example.org:5223/path failed"), "connect <server> failed")
        XCTAssertEqual(popopxSanitizeUserErrorText("dial 192.0.2.10:5223 failed"), "dial <server> failed")
        let ipv6 = popopxSanitizeUserErrorText("dial [2001:db8::1]:5223 failed")
        XCTAssertFalse(ipv6.contains("2001:db8"))
        XCTAssertTrue(ipv6.contains("<server>"))
        XCTAssertEqual(popopxSanitizeUserErrorText("connect relay.unknown-tld:5223 failed"), "connect <server> failed")
        let enumDump = "error(errorType: POPOPXChat.ChatErrorType.contact(contact: POPOPXChat.Contact(contactId: 1)))"
        XCTAssertEqual(popopxSanitizeUserErrorText(enumDump), enumDump)
        XCTAssertEqual(popopxSanitizeUserErrorText("cannot save photo.jpg"), "cannot save photo.jpg")
    }

    func testSndServerAndFileErrorsStripHostsFromServerDetails() {
        let srv = SrvError.other(srvError: "connect to smp2.example.invalid failed").errorInfo
        XCTAssertFalse(srv.lowercased().contains(".invalid"))
        XCTAssertTrue(srv.contains("<server>"))

        let relay = SndError.relay(srvError: .other(srvError: "connect to smp2.example.invalid failed"))
        XCTAssertFalse(relay.errorInfo.lowercased().contains(".invalid"))

        let proxy = SndError.proxy(
            proxyServer: "smp1.example.invalid:5223",
            srvError: .other(srvError: "cannot reach smp2.example.invalid")
        )
        XCTAssertFalse(proxy.errorInfo.lowercased().contains(".invalid"))
        XCTAssertFalse(proxy.errorInfo.contains("smp1"))

        let proxyRelay = SndError.proxyRelay(
            proxyServer: "smp1.example.invalid",
            srvError: .other(srvError: "smp2.example.invalid refused")
        )
        XCTAssertFalse(proxyRelay.errorInfo.lowercased().contains(".invalid"))
        XCTAssertFalse(proxyRelay.errorInfo.contains("smp1"))

        let other = SndError.other(sndError: "timeout talking to smp2.example.invalid")
        XCTAssertFalse(other.errorInfo.lowercased().contains(".invalid"))

        let fileError = FileError.other(fileError: "cannot download from smp2.example.invalid")
        XCTAssertFalse(fileError.errorInfo.lowercased().contains(".invalid"))
        XCTAssertTrue(fileError.errorInfo.contains("<server>"))
    }

    func testOfficialEntrypointsNeverDialPlaceholderAddresses() throws {
        let discover = try source("apps/ios/Shared/Features/Discover/PopopxDiscoverView.swift")
        XCTAssertTrue(discover.contains("PopopxOfficialLinks.officialChannelURL"))
        XCTAssertTrue(discover.contains("PopopxOfficialLinks.teamURL"))
        XCTAssertTrue(discover.contains("PopopxOfficialLinks.showUnavailableAlert()"))
        XCTAssertFalse(discover.contains("URL(string: PopopxOfficialConfigLinks.officialConfigChannelURI)"))

        let handler = try source("apps/ios/Shared/Features/ServerConfigSync/PopopxServerConfigSignalHandler.swift")
        let seedStart = try XCTUnwrap(handler.range(of: "func seedOfficialSubscriptions()")?.lowerBound)
        let joinStart = try XCTUnwrap(handler.range(of: "private func joinOfficial", range: seedStart..<handler.endIndex)?.lowerBound)
        let seed = String(handler[seedStart..<joinStart])
        XCTAssertTrue(seed.contains("let links = PopopxOfficialLinks.subscriptionLinks()"))
        XCTAssertTrue(seed.contains("guard !links.isEmpty"))
        XCTAssertTrue(seed.contains("if let channel = links.channel { await joinOfficial(channel) }"))
        XCTAssertTrue(seed.contains("if let bot = links.bot { await joinOfficial(bot) }"))
        XCTAssertFalse(seed.contains("joinOfficial(PopopxOfficialConfigLinks."))

        let join = String(handler[joinStart...].prefix(1800))
        XCTAssertTrue(join.contains("guard let dialable = PopopxOfficialLinks.dialableOfficialLink(uri)"))
        XCTAssertTrue(join.contains("connLink: dialable"))
        XCTAssertFalse(join.contains("connLink: uri"))

        for path in [
            "apps/ios/Shared/Views/UserSettings/SettingsView.swift",
            "apps/ios/Shared/Features/Settings/PopopxSettingsViews.swift",
            "apps/ios/Shared/Views/ChatList/ChatHelp.swift",
            "apps/ios/Shared/Features/Chats/ChatsListView.swift",
        ] {
            let view = try source(path)
            XCTAssertTrue(view.contains("PopopxOfficialLinks.teamURL"), path)
            XCTAssertTrue(view.contains("PopopxOfficialLinks.showUnavailableAlert()"), path)
            XCTAssertFalse(view.contains("appOpenUrl = popopxTeamURL"), path)
            XCTAssertFalse(view.contains("onGuide: { ChatModel.shared.appOpenUrl = popopxTeamURL }"), path)
        }

        let chatInfo = try source("apps/ios/Shared/Features/ChatInfo/PopopxChatInfoView.swift")
        XCTAssertTrue(chatInfo.contains("guard let link = PopopxOfficialLinks.teamURL?.absoluteString else { return nil }"))
    }

    func testUserFacingRoutingAlertsAreHostFreeAndKeepPrivateDiagnostics() throws {
        let errorAlert = try source("apps/ios/POPOPXChat/ErrorAlert.swift")
        let alertStart = try XCTUnwrap(errorAlert.range(of: "public func getNetworkErrorAlert")?.lowerBound)
        let alertEnd = try XCTUnwrap(errorAlert.range(of: "public func serverHostname", range: alertStart..<errorAlert.endIndex)?.lowerBound)
        let alertSection = String(errorAlert[alertStart..<alertEnd])
        XCTAssertFalse(alertSection.contains("serverHostname("))
        XCTAssertFalse(alertSection.contains("Forwarding server"))
        XCTAssertFalse(alertSection.contains("Private routing error"))
        XCTAssertTrue(alertSection.contains("popopxConnectionFailureTitle"))
        XCTAssertTrue(alertSection.contains("popopxConnectionFailureMessage"))
        XCTAssertTrue(alertSection.contains("privacy: .private"))
        XCTAssertTrue(errorAlert.contains("errorAlertLogger.error(\"private routing error code=\\(String(describing: e), privacy: .private) destination=\\(serverAddress, privacy: .private)\")"))
        XCTAssertTrue(errorAlert.contains("errorAlertLogger.error(\"destination server error code=\\(String(describing: proxyErr), privacy: .private)\")"))

        let api = try source("apps/ios/Shared/Model/POPOPXAPI.swift")
        let retryStart = try XCTUnwrap(api.range(of: "func retryableNetworkErrorAlert")?.lowerBound)
        let retryEnd = try XCTUnwrap(api.range(of: "enum PopopxCreationFailover", range: retryStart..<api.endIndex)?.lowerBound)
        let retry = String(api[retryStart..<retryEnd])
        XCTAssertFalse(retry.contains("serverHostname"))
        XCTAssertFalse(retry.contains("Forwarding server"))
        XCTAssertFalse(retry.contains("Private routing error"))
        XCTAssertTrue(retry.contains("popopxConnectionFailureMessage"))
        XCTAssertTrue(api.contains("logger.error(\"chatApiSendCmdWithRetry retryable error code=\\(String(describing: e), privacy: .private)\")"))
        XCTAssertTrue(api.contains("logger.error(\"connectionErrorAlert code=\\(String(describing: r.unexpected), privacy: .private)\")"))
        XCTAssertTrue(api.contains("logger.error(\"apiConnectResponseAlert code=\\(String(describing: r.unexpected), privacy: .private)\")"))

        let apiTypes = try source("apps/ios/POPOPXChat/API.swift")
        XCTAssertTrue(apiTypes.contains("public func popopxSanitizeUserErrorText"))
        XCTAssertTrue(apiTypes.contains("popopxSanitizeUserErrorText(String(describing: err))"))

        let chatTypes = try source("apps/ios/POPOPXChat/ChatTypes.swift")
        let sndStart = try XCTUnwrap(chatTypes.range(of: "public enum SndError")?.lowerBound)
        let sndEnd = try XCTUnwrap(chatTypes.range(of: "public enum SrvError", range: sndStart..<chatTypes.endIndex)?.lowerBound)
        let snd = String(chatTypes[sndStart..<sndEnd])
        XCTAssertFalse(snd.contains("case let .proxy(proxyServer,"))
        XCTAssertFalse(snd.contains("case let .proxyRelay(proxyServer,"))
        XCTAssertFalse(snd.contains("Forwarding server"))
        XCTAssertTrue(snd.contains("popopxSanitizeUserErrorText(sndError)"))
        let srvStart = sndEnd
        let srvEnd = try XCTUnwrap(chatTypes.range(of: "public enum MsgReceiptStatus", range: srvStart..<chatTypes.endIndex)?.lowerBound)
        let srv = String(chatTypes[srvStart..<srvEnd])
        XCTAssertTrue(srv.contains("case let .other(srvError): popopxSanitizeUserErrorText(srvError)"))
    }

    func testAllTwentyOneLocalesCarryTheNewPendingAndConnectionFailureStrings() throws {
        let locales = [
            "ar", "bg", "cs", "de", "en", "es", "fi", "fr", "hu", "it", "ja",
            "ko", "nl", "pl", "pt-BR", "ru", "th", "tr", "uk", "zh-Hans", "zh-Hant",
        ]
        let required = [
            "Official service",
            "This official service is being connected. Please check back later.",
            "Unable to connect right now. Please try again later.",
            "Connection failed",
        ]
        for locale in locales {
            let path = Self.repoRoot.appendingPathComponent("apps/ios/\(locale).lproj/Localizable.strings")
            let text = try String(contentsOf: path, encoding: .utf8)
            for key in required {
                XCTAssertTrue(text.contains("\"\(key)\" ="), "\(locale) is missing \(key)")
            }
        }
        let zh = try String(
            contentsOf: Self.repoRoot.appendingPathComponent("apps/ios/zh-Hans.lproj/Localizable.strings"),
            encoding: .utf8
        )
        XCTAssertTrue(zh.contains("\"This official service is being connected. Please check back later.\" = \"该官方服务正在接入中，请稍后关注\";"))
    }
}
