//
//  PopopxMeshRadioRecoveryTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The defect is the one visible on the screenshots: Control Center says Bluetooth is on, the
//  permission is granted, and 「厢语」 still says 「蓝牙已关闭」 — with `🧯 mesh fuse off — radio quiet`
//  behind it — until the app is relaunched. `PopopxMeshEngine.radioState` is a copy of the last
//  callback it was handed, and CoreBluetooth reports state *changes*, so a power-on that happens
//  while the transport's delegates are detached (`shutDown()` nils them from inside its own queue,
//  the one point Apple guarantees no further callback arrives) is never learned. `begin()` used to
//  return early in exactly that situation.
//
//  The repair is to stop waiting for the callback and read `CBManager.state` again, and the rules
//  for when asking is allowed live in `PopopxBLERadioProbe` because a CoreBluetooth manager cannot
//  be built in a test. What the probe cannot show — that a real phone leaves 「蓝牙已关闭」 without a
//  relaunch — is the device round's job.
//

import Foundation
import PopopxMeshKit
import Testing

// MARK: - Doubles

/// A radio that answers when it is asked, rather than only announcing changes.
///
/// The fake models the live `manager.state` read: `recover(to:)` is what the hardware did while
/// nobody was listening, and `reprobeRadioState()` is the moment the transport looks again.
private final class RecoveryTransport: PopopxBLETransporting, @unchecked Sendable {
    private let lock = TestMutex()
    private var radio: PopopxBluetoothState
    private var pending: PopopxBluetoothState?
    private var probes = 0
    private var starts = 0
    private var sentFrames: [Data] = []

    init(radio: PopopxBluetoothState) { self.radio = radio }

    var state: PopopxBluetoothState { lock.withLock { radio } }
    var probeCount: Int { lock.withLock { probes } }
    var startCount: Int { lock.withLock { starts } }
    var frames: [Data] { lock.withLock { sentFrames } }
    var links: [PopopxBLELink] {
        // A radio that is off has no open ATT link to hand a frame to; a fake that kept one listed
        // would let a stuck node look healthy.
        lock.withLock {
            radio == .poweredOn
                ? [PopopxBLELink(isCentralRole: true, canSend: true, negotiatedMTU: 180)]
                : []
        }
    }

    /// The state the next probe finds.
    func recover(to state: PopopxBluetoothState) { lock.withLock { pending = state } }

    func setDelegate(_ delegate: (any PopopxBLETransportDelegate)?) async {}
    func start() async { lock.withLock { starts += 1 } }
    func stop() async {}

    func reprobeRadioState() async {
        lock.withLock {
            probes += 1
            if let pending {
                radio = pending
                self.pending = nil
            }
        }
    }

    func send(_ data: Data, to linkID: UUID) async -> Bool {
        lock.withLock { sentFrames.append(data); return true }
    }

    func notifySubscribers(_ data: Data) async { lock.withLock { sentFrames.append(data) } }
    func connect(to linkID: UUID) async {}
    func disconnect(_ linkID: UUID) async {}
}

private func recoveryDirectory() throws -> URL {
    let url = URL(fileURLWithPath: NSTemporaryDirectory(), isDirectory: true)
        .appendingPathComponent("popopx-radio-recovery-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
    return url
}

/// Everything the hub was told about the radio, from before the engine started.
///
/// `watch` subscribes before it returns, so nothing lands in the gap a late subscription would leave.
private final class RadioEventLog: @unchecked Sendable {
    private let lock = TestMutex()
    private var states: [PopopxBluetoothState] = []
    private var task: Task<Void, Never>?

    func watch(_ hub: PopopxMeshEventHub) async {
        let stream = await hub.subscribe()
        task = Task { [weak self] in
            for await event in stream {
                guard case let .bluetoothState(state) = event else { continue }
                guard let self else { return }
                self.lock.withLock { self.states.append(state) }
            }
        }
    }

    func stop() {
        task?.cancel()
        task = nil
    }

    var publishedStates: [PopopxBluetoothState] { lock.withLock { states } }
}

/// A node whose radio is in `radio`, plus everything the hub was told.
///
/// The maintenance interval is enormous on purpose: every expectation below is about an explicit
/// probe, and a background tick that re-probes between two assertions would make the counts mean
/// nothing.
private func makeRecoveryNode(
    radio: PopopxBluetoothState
) async throws -> (PopopxMeshEngine, RecoveryTransport, RadioEventLog, URL) {
    var config = PopopxMeshConfig()
    config.maintenanceInterval = 600
    let directory = try recoveryDirectory()
    let transport = RecoveryTransport(radio: radio)
    let hub = PopopxMeshEventHub()
    let engine = PopopxMeshEngine(
        config: config,
        transport: transport,
        hub: hub,
        secrets: MeshTestSecrets(),
        groupStore: PopopxGroupStore(secrets: MeshTestSecrets(), directory: directory)
    )
    let log = RadioEventLog()
    await log.watch(hub)
    await engine.start(nickname: "Recovery")
    return (engine, transport, log, directory)
}

/// Polls until the condition holds or the deadline passes, and returns whether it ever did: the
/// delegate path publishes from a `Task`, so the event lands some time after the call returns.
private func recoveryUntil(timeout: TimeInterval = 3, _ condition: () async -> Bool) async -> Bool {
    let deadline = Date().addingTimeInterval(timeout)
    while Date() < deadline {
        if await condition() { return true }
        try? await Task.sleep(nanoseconds: 5_000_000)
    }
    return await condition()
}

private func reading(
    wantsToRun: Bool = true,
    delegatesAttached: Bool = true,
    central: PopopxBluetoothState?,
    peripheral: PopopxBluetoothState?,
    reported: PopopxBluetoothState,
    now: Date = Date(timeIntervalSince1970: 1_800_000_000),
    lastCentralRebuild: Date? = nil,
    lastPeripheralRebuild: Date? = nil,
    rebuildCooldown: TimeInterval = PopopxBLERadioProbe.defaultRebuildCooldown
) -> PopopxBLERadioProbe.Reading {
    PopopxBLERadioProbe.Reading(
        wantsToRun: wantsToRun,
        delegatesAttached: delegatesAttached,
        central: central,
        peripheral: peripheral,
        reported: reported,
        now: now,
        lastCentralRebuild: lastCentralRebuild,
        lastPeripheralRebuild: lastPeripheralRebuild,
        rebuildCooldown: rebuildCooldown
    )
}

// MARK: - The probe's decision table

@Test("a transport that was told to stop is left stopped, whatever the radio is doing now")
func fuseOffIsNotRevivedByAProbe() {
    let plan = PopopxBLERadioProbe.plan(
        for: reading(
            wantsToRun: false,
            delegatesAttached: false,
            central: .poweredOn,
            peripheral: .poweredOn,
            reported: .poweredOff
        )
    )
    #expect(!plan.attachDelegates, "the kill switch owns this decision; a probe that revived the radio would leave a scanning phone behind an off switch")
    #expect(!plan.rebuildCentral && !plan.rebuildPeripheral)
    #expect(!plan.publish)
    #expect(!plan.bringRadioUp)
    #expect(!plan.tearRadioDown)
    #expect(plan.combined == .poweredOff, "the reported state is still what the app is shown")
}

@Test("a transport whose delegates were dropped gets them back even while the radio reads fine")
func deafTransportIsReAttached() {
    let plan = PopopxBLERadioProbe.plan(
        for: reading(
            delegatesAttached: false,
            central: .poweredOn,
            peripheral: .poweredOn,
            reported: .poweredOn
        )
    )
    #expect(plan.attachDelegates)
    #expect(!plan.rebuildCentral && !plan.rebuildPeripheral, "a manager that answers needs replacing with nothing")
    #expect(!plan.publish, "republishing the same value makes 「the radio flapped」 indistinguishable from 「nobody noticed」")
    #expect(plan.bringRadioUp, "scan and advertising are re-offered, which is what a manager without delegates cannot have done")
}

@Test("a role that has never answered is rebuilt once per cooldown")
func silentRoleIsRebuiltOnABound() {
    let now = Date(timeIntervalSince1970: 1_800_000_000)
    let neverBuilt = PopopxBLERadioProbe.plan(
        for: reading(central: nil, peripheral: .poweredOn, reported: .unknown, now: now)
    )
    #expect(neverBuilt.rebuildCentral, "a manager that has not reported is not going to start again by itself")
    #expect(!neverBuilt.rebuildPeripheral)

    let justBuilt = PopopxBLERadioProbe.plan(
        for: reading(
            central: .unknown,
            peripheral: .poweredOn,
            reported: .unknown,
            now: now,
            lastCentralRebuild: now.addingTimeInterval(-1)
        )
    )
    #expect(!justBuilt.rebuildCentral, "a phone whose Bluetooth really is off answers a fresh manager with .unknown too")

    let stale = PopopxBLERadioProbe.plan(
        for: reading(
            central: .unknown,
            peripheral: .poweredOn,
            reported: .unknown,
            now: now,
            lastCentralRebuild: now.addingTimeInterval(-PopopxBLERadioProbe.defaultRebuildCooldown)
        )
    )
    #expect(stale.rebuildCentral)
}

@Test("poweredOff -> unknown -> poweredOn ends with the radio brought back up")
func recoverySequenceEndsPoweredOn() {
    // The window the screenshots were taken in: the app still says 「蓝牙已关闭」, so nothing on the
    // mesh side has been re-offered even though the hardware has been back on for minutes.
    let off = PopopxBLERadioProbe.plan(
        for: reading(central: .poweredOff, peripheral: .poweredOff, reported: .poweredOff)
    )
    #expect(off.combined == .poweredOff)
    #expect(!off.publish, "still wrong, but no worse: a repeated down is not an event")
    #expect(!off.bringRadioUp)

    let mid = PopopxBLERadioProbe.plan(
        for: reading(delegatesAttached: false, central: .unknown, peripheral: .unknown, reported: .poweredOff)
    )
    #expect(mid.attachDelegates, "the deaf half of the bug is repaired before the radio is trusted")
    #expect(mid.rebuildCentral && mid.rebuildPeripheral)
    #expect(mid.combined == .unknown)
    #expect(!mid.tearRadioDown, "the roles have not answered yet — that is not evidence the radio went down")

    let back = PopopxBLERadioProbe.plan(
        for: reading(delegatesAttached: true, central: .poweredOn, peripheral: .poweredOn, reported: .poweredOff)
    )
    #expect(back.combined == .poweredOn)
    #expect(back.publish, "the views read this event, which is why 「蓝牙已关闭」 cannot outlive it")
    #expect(back.bringRadioUp)
    #expect(!back.tearRadioDown)
}

@Test("a radio found down after reporting usable tears the links, and one already known down does not")
func wrongAboutUpTearsTheRadioOnce() {
    let contradicted = PopopxBLERadioProbe.plan(
        for: reading(central: .poweredOff, peripheral: .poweredOn, reported: .poweredOn)
    )
    #expect(contradicted.tearRadioDown, "the links underneath a radio that is not there are gone")
    #expect(contradicted.publish)
    #expect(!contradicted.bringRadioUp)

    let alreadyDown = PopopxBLERadioProbe.plan(
        for: reading(central: .poweredOff, peripheral: .poweredOn, reported: .poweredOff)
    )
    #expect(!alreadyDown.tearRadioDown, "sessions were dropped the first time; tearing down again would wipe state on every tick")
}

@Test("the combined state is the most limiting role")
func combinedStatePrecedence() {
    #expect(PopopxBLERadioProbe.combined(central: .unauthorized, peripheral: .poweredOff) == .unauthorized)
    #expect(PopopxBLERadioProbe.combined(central: .poweredOff, peripheral: .resetting) == .poweredOff)
    #expect(PopopxBLERadioProbe.combined(central: .resetting, peripheral: .unsupported) == .resetting)
    #expect(PopopxBLERadioProbe.combined(central: .unsupported, peripheral: .poweredOn) == .unsupported)
    #expect(
        PopopxBLERadioProbe.combined(central: .poweredOn, peripheral: .unknown) == .unknown,
        "a node that can scan but cannot be dialed is not a mesh member"
    )
    #expect(PopopxBLERadioProbe.combined(central: .poweredOn, peripheral: .poweredOn) == .poweredOn)
    #expect(!PopopxBLERadioProbe.combined(central: .poweredOn, peripheral: .unknown).isUsable)
}

// MARK: - The engine adopts what the probe finds

@Test("a stuck 「蓝牙已关闭」 clears on a probe and the plaza works again")
func reprobeUnblocksTheMesh() async throws {
    let (engine, transport, log, directory) = try await makeRecoveryNode(radio: .poweredOff)
    defer { log.stop(); try? FileManager.default.removeItem(at: directory) }

    let stuck = await engine.bluetoothState
    #expect(stuck == .poweredOff)
    // What the stuck state costs the user: the plaza post is refused for a radio that is really on.
    do {
        try await engine.sendBroadcast(text: "while stuck")
        Issue.record("a mesh that believes the radio is off must not take a plaza post at face value")
    } catch let error as PopopxMeshSendError {
        #expect(error.failure == .radioUnavailable(.poweredOff))
    }
    #expect(transport.frames.isEmpty)

    transport.recover(to: .poweredOn)
    await engine.reprobeRadio()

    #expect(transport.probeCount == 1)
    try await engine.sendBroadcast(text: "after recovery")
    #expect(!transport.frames.isEmpty, "the flood goes out on the wire rather than into the held queue")
    let recovered = await recoveryUntil { log.publishedStates.contains(.poweredOn) }
    #expect(recovered, "the UI mirror follows the event, not a relaunch")
    #expect(log.publishedStates.first == .poweredOff, "start reports where the radio was")
}

@Test("a probe that finds the same state says nothing")
func unchangedProbeIsSilent() async throws {
    let (engine, transport, log, directory) = try await makeRecoveryNode(radio: .poweredOff)
    defer { log.stop(); try? FileManager.default.removeItem(at: directory) }

    await engine.reprobeRadio()
    await engine.reprobeRadio()
    #expect(transport.probeCount == 2, "the tick still asks — that is how a phone that came back is ever noticed")
    let stillStuck = await engine.bluetoothState
    #expect(stillStuck == .poweredOff)
    // Give a stray publish a chance to arrive before counting.
    _ = await recoveryUntil(timeout: 0.2) { log.publishedStates.count > 1 }
    #expect(log.publishedStates == [.poweredOff], "start published the reading; the probes after it published nothing")
}

@Test("returning from Control Center with the fuse off leaves the radio alone")
func stoppedEngineDoesNotProbe() async throws {
    let (engine, transport, log, directory) = try await makeRecoveryNode(radio: .poweredOn)
    defer { log.stop(); try? FileManager.default.removeItem(at: directory) }

    await engine.stop()
    transport.recover(to: .poweredOff)
    await engine.reprobeRadio()
    #expect(transport.probeCount == 0, "a stopped mesh must not go near the radio behind the switch")
    let forgotten = await engine.bluetoothState
    #expect(forgotten == .unknown, "stop forgets the radio rather than keeping a stale claim")
}
