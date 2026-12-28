//
//  PopopxBLETransport.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The dual-role CoreBluetooth transport: one serial queue, one link table, and both of Apple's
//  manager objects created on that queue so their callbacks arrive in the order the radio produced
//  them and cannot interleave with anything else.
//
//  Isolation — the single thing `@unchecked Sendable` rests on: apart from the four immutable fields
//  set in `init`, every property here is read and written on `queue` only. The managers take `queue`
//  as their delegate queue, so CoreBluetooth delivers to us *on* that queue rather than alongside it,
//  and each `PopopxBLETransporting` method lands its work there through `onQueue` instead of touching
//  state from the caller's executor.
//
//  Two mechanisms make `stop()` mean it, because cancelling a queue cannot retract a callback that has
//  already run onto it: the manager delegates are detached from inside `queue` (the one point Apple
//  guarantees no further callback will be dispatched), and every callback body re-checks `wantsToRun`,
//  which is true only between a `start()` and a `stop()` that both ran on this queue.
//

import CoreBluetooth
import Foundation
import os

/// One object holding both manager roles, so a neighbour can dial us while we dial it.
public final class PopopxBLETransport: NSObject, PopopxBLETransporting, CBCentralManagerDelegate, CBPeripheralManagerDelegate, CBPeripheralDelegate, @unchecked Sendable {
    /// Frames one link may hold while its radio gate is shut. Room for a couple of flooded broadcasts
    /// per neighbour and nothing more: past that the mesh should reroute rather than buffer, because a
    /// queue in front of a dead peer is a memory leak with extra steps.
    public static let queuedFramesPerLink = 64

    // MARK: Immutable

    private let queue: DispatchQueue
    private let config: PopopxMeshConfig
    private let serviceUUID: CBUUID
    private let characteristicUUID: CBUUID
    /// Link bookkeeping — writability, MTU, per-link queues, the central budget. Kept apart from this
    /// class because none of it needs CoreBluetooth, so all of it is unit-testable without a radio.
    private let linkTable: PopopxBLELinkTable

    // MARK: Queue-confined mutable state

    private weak var delegate: (any PopopxBLETransportDelegate)?
    private var centralManager: CBCentralManager?
    private var peripheralManager: CBPeripheralManager?
    /// Our published characteristic. Held because `updateValue` needs the mutable instance and because
    /// state restoration hands this back rather than rebuilding it.
    private var characteristic: CBMutableCharacteristic?

    /// Peripherals we dialed that are connected, keyed by their central-role link id.
    private var peripherals: [UUID: CBPeripheral] = [:]
    /// The writable characteristic of each dialed peer; without it a link is connected but mute.
    private var writeTargets: [UUID: CBCharacteristic] = [:]
    /// Handles kept from discovery, restoration and disconnection, so `connect(to:)` can redial a peer
    /// it has seen. CoreBluetooth will not accept a bare UUID in place of a `CBPeripheral`.
    private var dialablePeripherals: [UUID: CBPeripheral] = [:]
    /// Hardware nodes restored while the app was away are disconnected on `.poweredOn`: the dedicated
    /// hardware channel owns those peripherals, and CoreBluetooth will not carry a second link to the
    /// same board from this process.
    private var restoredHardwarePeripherals: [UUID: CBPeripheral] = [:]
    /// Centrals connected to us (peripheral role), keyed by their peripheral-role link id.
    private var centrals: [UUID: CBCentral] = [:]
    /// Peers whose advertised characteristic could not be subscribed to (missing CCCD / CBATTError
    /// 10). Re-dialing them on every scan duty only tears down the bearer the peer dialed into us, so
    /// the dial is skipped until this cooldown expires.
    private var dialCooldownUntil: [UUID: Date] = [:]
    private static let unsubscribableDialCooldown: TimeInterval = 60

    /// Connect attempts waiting on a callback. A link id is present only between `beginDial` and
    /// `didConnect` / `didFailToConnect` / close / its deadline, and each of those removes it before
    /// resuming — which is what keeps a continuation resumed exactly once and never parked.
    private var pendingConnects: [UUID: CheckedContinuation<Bool, Never>] = [:]
    private var connectDeadlines: [UUID: DispatchWorkItem] = [:]
    private var scanDutyItem: DispatchWorkItem?
    private var maintenanceItem: DispatchWorkItem?
    private enum ScanPhase { case scanning, paused }
    private var scanPhase: ScanPhase = .paused

    private var centralRoleState: CBManagerState = .unknown
    private var peripheralRoleState: CBManagerState = .unknown
    private var reportedState: PopopxBluetoothState = .unknown
    /// When each role's manager was last replaced by `probeRadio()`, so a phone with Bluetooth genuinely
    /// off does not allocate a CoreBluetooth manager on every maintenance tick.
    private var centralRebuiltAt: Date?
    private var peripheralRebuiltAt: Date?
    private var wantsToRun = false

    // MARK: - Life

    public init(config: PopopxMeshConfig = .default, queueLabel: String = "chat.popopx.mesh.ble") {
        self.config = config
        self.queue = DispatchQueue(label: queueLabel, qos: .userInitiated)
        self.serviceUUID = CBUUID(string: config.serviceUUID)
        self.characteristicUUID = CBUUID(string: config.characteristicUUID)
        self.linkTable = PopopxBLELinkTable(
            maxQueuedFrames: Self.queuedFramesPerLink,
            maxCentralLinks: config.maxCentralLinks,
            maxMTU: config.maxMTU
        )
        super.init()
        // Built here rather than in `start()`, and on `queue` rather than on the caller's thread: iOS
        // offers state restoration only to a process that hands it the restore identifiers at launch,
        // and a manager allocated off its own delegate queue races the first callbacks it exists to
        // receive.
        queue.sync {
            self.centralManager = Self.makeCentralManager(config: config, queue: queue, delegate: self)
            self.peripheralManager = Self.makePeripheralManager(config: config, queue: queue, delegate: self)
        }
    }

    private static func makeCentralManager(
        config: PopopxMeshConfig,
        queue: DispatchQueue,
        delegate: CBCentralManagerDelegate
    ) -> CBCentralManager {
        CBCentralManager(
            delegate: delegate,
            queue: queue,
            options: [
                CBCentralManagerOptionRestoreIdentifierKey: config.centralRestoreIdentifier,
                CBCentralManagerOptionShowPowerAlertKey: true,
            ]
        )
    }

    private static func makePeripheralManager(
        config: PopopxMeshConfig,
        queue: DispatchQueue,
        delegate: CBPeripheralManagerDelegate
    ) -> CBPeripheralManager {
        CBPeripheralManager(
            delegate: delegate,
            queue: queue,
            options: [
                CBPeripheralManagerOptionRestoreIdentifierKey: config.peripheralRestoreIdentifier,
                CBPeripheralManagerOptionShowPowerAlertKey: true,
            ]
        )
    }

    // MARK: - PopopxBLETransporting

    public var state: PopopxBluetoothState {
        get async { await onQueue { self.reportedState } }
    }

    public var links: [PopopxBLELink] {
        get async { await onQueue { self.linkTable.links } }
    }

    public func setDelegate(_ delegate: (any PopopxBLETransportDelegate)?) async {
        await onQueue { self.delegate = delegate }
    }

    public func start() async {
        await onQueue { self.begin() }
    }

    public func stop() async {
        await onQueue { self.shutDown() }
    }

    /// Asks the manager objects what the radio is right now, instead of waiting for the change
    /// notification a detached delegate will never receive. Idempotent; the engine calls it from its
    /// maintenance tick while it believes the radio is down, and from the app's foreground hook.
    public func reprobeRadioState() async {
        await onQueue { self.probeRadio() }
    }

    public func send(_ data: Data, to linkID: UUID) async -> Bool {
        await onQueue { self.dispatch(data, to: linkID) }
    }

    /// Peripheral-side flood: delivered link by link instead of with `onSubscribedCentrals: nil`, so
    /// one slow subscriber parks the frame in its own queue rather than making a single `updateValue`
    /// call decide that the whole flood was sent when half the neighbourhood never got it.
    public func notifySubscribers(_ data: Data) async {
        await onQueue {
            guard self.wantsToRun else { return }
            for linkID in Array(self.centrals.keys) { _ = self.dispatch(data, to: linkID) }
        }
    }

    /// Dials a peer this transport has seen. Awaits the outcome, bounded by `bleConnectTimeoutSeconds`
    /// and resolved early by `didConnect`, `didFailToConnect`, a close or a `stop()` — there is no
    /// path on which it waits for a radio event without one of those four.
    public func connect(to linkID: UUID) async {
        let writable: Bool = await withCheckedContinuation { continuation in
            self.queue.async { [weak self] in
                guard let self else {
                    continuation.resume(returning: false)
                    return
                }
                guard self.wantsToRun, self.centralRoleIsUsable, self.pendingConnects[linkID] == nil else {
                    continuation.resume(returning: false)
                    return
                }
                if self.linkTable.link(for: linkID)?.canSend == true {
                    continuation.resume(returning: true)
                    return
                }
                guard let peripheral = self.peripherals[linkID] ?? self.dialablePeripherals[linkID] else {
                    continuation.resume(returning: false)
                    return
                }
                self.pendingConnects[linkID] = continuation
                if !self.beginDial(linkID, to: peripheral) {
                    self.resumeConnect(linkID: linkID, with: false)
                }
            }
        }
        // The contract reports link state through the delegate, so the outcome is already delivered;
        // this only keeps the call from pretending success it did not get.
        if !writable {
            PopopxMeshLog.ble.debug("connect(\(linkID.uuidString.prefix(8), privacy: .public)) produced no writable link")
        }
    }

    public func disconnect(_ linkID: UUID) async {
        await onQueue {
            guard let link = self.linkTable.link(for: linkID) else { return }
            if link.isCentralRole {
                let peripheral = self.peripherals[linkID] ?? self.dialablePeripherals[linkID]
                if let peripheral, peripheral.state == .connected {
                    // `didDisconnectPeripheral` closes the link; doing it here too would report a
                    // close for a bearer the radio has not released yet.
                    self.centralManager?.cancelPeripheralConnection(peripheral)
                    return
                }
                self.closeLink(linkID, error: nil)
                return
            }
            // `CBPeripheralManager` cannot drop a central that dialed us — only the peer can close an
            // ATT bearer. Retiring our side is all this role can do, and it is enough: the engine stops
            // using the link and a peer that keeps writing reopens it.
            self.closeLink(linkID, error: nil)
        }
    }

    // MARK: - Queue bridge and radio facts

    /// Runs `operation` on the transport's queue and waits for its answer. Nothing in these operations
    /// waits on the radio, so this cannot park; the only radio-shaped continuation in the file is
    /// `connect(to:)`, and that one carries a deadline plus three early exits.
    private func onQueue<Value: Sendable>(_ operation: @escaping @Sendable () -> Value) async -> Value {
        await withCheckedContinuation { continuation in
            self.queue.async { continuation.resume(returning: operation()) }
        }
    }

    private var centralRoleIsUsable: Bool { centralRoleState == .poweredOn }
    private var peripheralRoleIsUsable: Bool { peripheralRoleState == .poweredOn }

    private func centralLinkID(for peerID: UUID) -> UUID {
        PopopxBLELinkIdentity.linkID(peerID: peerID, isCentralRole: true)
    }

    private func peripheralLinkID(for peerID: UUID) -> UUID {
        PopopxBLELinkIdentity.linkID(peerID: peerID, isCentralRole: false)
    }

    private func isDialCoolingDown(_ peerID: UUID) -> Bool {
        guard let until = dialCooldownUntil[peerID] else { return false }
        guard until <= Date() else { return true }
        dialCooldownUntil.removeValue(forKey: peerID)
        return false
    }

    /// Closes a dialed link and drops the CBPeripheral connection too: closing only our tables leaves
    /// CoreBluetooth reconnecting and re-running discovery for a peer we cannot use.
    private func abandonCentralLink(_ peripheral: CBPeripheral, linkID: UUID, error: (any Error)?, coolDown: Bool) {
        if coolDown {
            dialCooldownUntil[peripheral.identifier] = Date().addingTimeInterval(Self.unsubscribableDialCooldown)
        }
        centralManager?.cancelPeripheralConnection(peripheral)
        closeLink(linkID, error: error)
    }

    // MARK: - Start / stop

    private func begin() {
        guard !wantsToRun else {
            // Already running. The one thing a repeated `start()` can still fix is deafness: a
            // transport whose delegates were detached while the radio was off never hears about it
            // coming back, so re-attach and read the state instead of returning quietly.
            probeRadio()
            return
        }
        wantsToRun = true
        centralManager?.delegate = self
        peripheralManager?.delegate = self
        guard combinedState == .poweredOn else {
            // Safe to call twice, and a no-op while the radio is down — but say so, because the engine
            // cannot otherwise tell "starting" from "refused".
            publishState(forcing: combinedState == .unknown ? .poweredOff : combinedState)
            return
        }
        bringRadioUp()
    }

    /// The repair for "system Bluetooth is on, the app says 蓝牙已关闭": read both managers' live state,
    /// take the callbacks back if they were detached, replace a manager that has never answered, and
    /// drive the radio to whatever that adds up to. Rules live in `PopopxBLERadioProbe` so they can be
    /// tested without a radio.
    private func probeRadio() {
        let reading = PopopxBLERadioProbe.Reading(
            wantsToRun: wantsToRun,
            delegatesAttached: centralManager?.delegate === self && peripheralManager?.delegate === self,
            central: centralManager.map { Self.state(of: $0.state) },
            peripheral: peripheralManager.map { Self.state(of: $0.state) },
            reported: reportedState,
            now: .now,
            lastCentralRebuild: centralRebuiltAt,
            lastPeripheralRebuild: peripheralRebuiltAt
        )
        let plan = PopopxBLERadioProbe.plan(for: reading)
        if plan.attachDelegates {
            centralManager?.delegate = self
            peripheralManager?.delegate = self
        }
        if plan.rebuildCentral {
            centralManager = Self.makeCentralManager(config: config, queue: queue, delegate: self)
            centralRebuiltAt = .now
        }
        if plan.rebuildPeripheral {
            peripheralManager = Self.makePeripheralManager(config: config, queue: queue, delegate: self)
            peripheralRebuiltAt = .now
        }
        centralRoleState = centralManager?.state ?? .unknown
        peripheralRoleState = peripheralManager?.state ?? .unknown
        if plan.tearRadioDown { handleRadioDown() }
        publishState()
        if plan.bringRadioUp { resumeRadioIfReady() }
    }

    private func bringRadioUp() {
        startScanCycle()
        publishOurService()
        // A restored characteristic comes back with its subscribers already attached, and no callback
        // tells us so; without this their links would stay invisible in the relaunched process.
        for central in characteristic?.subscribedCentrals ?? [] { registerSubscriber(central) }
        startMaintenance()
    }

    /// Either manager can be the one that finally reports `.poweredOn`, and `start()` may have run
    /// while only the other one had. Every `.poweredOn` callback therefore re-arms the radio as a
    /// whole; each step inside `bringRadioUp` is guarded on its own role and idempotent, so calling
    /// it twice costs nothing and calling it once from either delegate is enough.
    private func resumeRadioIfReady() {
        guard wantsToRun, combinedState == .poweredOn else { return }
        bringRadioUp()
    }

    private func shutDown() {
        wantsToRun = false
        cancelTimers()
        // Commands are legal only while the radio is up; on a power-off Apple rejects them as API
        // misuse, and the local teardown below is what has to carry the meaning of "stopped".
        if centralRoleIsUsable {
            centralManager?.stopScan()
            for peripheral in Array(peripherals.values) { centralManager?.cancelPeripheralConnection(peripheral) }
        }
        if peripheralRoleIsUsable {
            peripheralManager?.stopAdvertising()
        }
        dropAllLinks(error: nil)
        writeTargets.removeAll()
        dialablePeripherals.removeAll()
        restoredHardwarePeripherals.removeAll()
        dialCooldownUntil.removeAll()
        characteristic = nil

        // Detached from inside `queue`, the one point at which Apple guarantees no further callback
        // will reach us. `wantsToRun` above is what catches the ones already in flight.
        centralManager?.delegate = nil
        peripheralManager?.delegate = nil
    }

    private func cancelTimers() {
        scanDutyItem?.cancel()
        scanDutyItem = nil
        scanPhase = .paused
        maintenanceItem?.cancel()
        maintenanceItem = nil
        for deadline in connectDeadlines.values { deadline.cancel() }
        connectDeadlines.removeAll()
    }

    /// The local half of a teardown: forget the handles, then report every link the table was holding.
    /// Used by `stop()` and by a radio that went down under us; a peer that merely disconnects reaches
    /// `closeLink` through its own callback.
    private func dropAllLinks(error: (any Error)?) {
        for peripheral in Array(peripherals.values) { peripheral.delegate = nil }
        peripherals.removeAll()
        centrals.removeAll()
        for outcome in linkTable.closeAll() {
            // Unconditional: a dial still in flight has a waiter parked on this link id, and the close
            // of the entry is the last moment anyone can still answer it.
            resumeConnect(linkID: outcome.link.linkID, with: false)
            reportDropped(outcome, error: error)
        }
    }

    // MARK: - Duty cycle and maintenance

    /// Scan for `bleDutyOnDuration`, rest for `bleDutyOffDuration`. Duty cycling is what lets a phone
    /// carry a mesh for hours instead of an hour; advertising keeps running through the rest phase so
    /// neighbours dialing us are not the ones paying for it.
    private func startScanCycle() {
        guard centralRoleIsUsable, wantsToRun else { return }
        scanDutyItem?.cancel()
        scanPhase = .paused
        stepScanDuty()
    }

    private func stepScanDuty() {
        guard wantsToRun, centralRoleIsUsable, let central = centralManager else { return }
        switch scanPhase {
        case .scanning:
            if central.isScanning { central.stopScan() }
            scanPhase = .paused
            armScanDuty(after: config.scanOffDuration)
        case .paused:
            scanPhase = .scanning
            central.scanForPeripherals(withServices: [serviceUUID], options: nil)
            armScanDuty(after: config.scanOnDuration)
        }
    }

    private func armScanDuty(after delay: TimeInterval) {
        scanDutyItem?.cancel()
        let item = DispatchWorkItem { [weak self] in self?.stepScanDuty() }
        scanDutyItem = item
        queue.asyncAfter(deadline: .now() + delay, execute: item)
    }

    /// A liveness pass every `bleMaintenanceInterval`. iOS drops advertising when the app is
    /// backgrounded without the peripheral background mode keeping it alive, and a scan can be lost
    /// across a radio reset; those are the only failures this transport can notice from the outside,
    /// so they are the only ones this tries to repair.
    private func startMaintenance() {
        guard config.maintenanceInterval > 0 else { return }
        maintenanceItem?.cancel()
        let item = DispatchWorkItem { [weak self] in self?.tickMaintenance() }
        maintenanceItem = item
        queue.asyncAfter(deadline: .now() + config.maintenanceInterval, execute: item)
    }

    private func tickMaintenance() {
        guard wantsToRun else { return }
        if centralRoleIsUsable, scanDutyItem == nil { startScanCycle() }
        if peripheralRoleIsUsable, characteristic != nil, peripheralManager?.isAdvertising == false {
            PopopxMeshLog.ble.notice("advertising had stopped; restarting")
            peripheralManager?.startAdvertising(advertisementPayload)
        }
        startMaintenance()
    }

    /// Service UUID and nothing else. No local name on purpose: the bytes are needed by the service
    /// list (which is all a background scanner can read out of the overflow area anyway), and a name
    /// would tell every passer-by which app is installed on this phone.
    private var advertisementPayload: [String: Any] {
        [CBAdvertisementDataServiceUUIDsKey: [serviceUUID]]
    }

    // MARK: - Peripheral role: the GATT database

    private func publishOurService() {
        guard let peripheralManager, peripheralRoleIsUsable else { return }
        if characteristic != nil {
            // Published already, or handed back by state restoration: re-adding would clear the
            // subscriptions iOS just carefully preserved for us.
            if !peripheralManager.isAdvertising { peripheralManager.startAdvertising(advertisementPayload) }
            return
        }
        let mutable = CBMutableCharacteristic(
            type: characteristicUUID,
            // No `.read`: a readable characteristic with a nil value makes iOS ask us for one on every
            // read, and an ATT request we do not answer looks to the peer like a dead link.
            properties: [.notify, .write, .writeWithoutResponse],
            value: nil,
            permissions: [.writeable]
        )
        let service = CBMutableService(type: serviceUUID, primary: true)
        service.characteristics = [mutable]
        peripheralManager.removeAllServices()
        peripheralManager.add(service)
        characteristic = mutable
    }

    // MARK: - Central role: dialing

    /// Starts a connection and the clock that bounds it. Returns false when nothing was started, which
    /// the caller must treat as an immediate failure so no continuation is left waiting on a radio
    /// command that was never issued.
    @discardableResult
    private func beginDial(_ linkID: UUID, to peripheral: CBPeripheral) -> Bool {
        guard let centralManager, centralRoleIsUsable else { return false }
        if linkTable.link(for: linkID) == nil {
            _ = linkTable.open(linkID: linkID, isCentralRole: true)
        }
        linkTable.markHandshakePending(for: linkID)
        dialablePeripherals[linkID] = peripheral
        peripheral.delegate = self
        // The deadline is armed whatever happens next. A bearer that connects but never delivers a
        // characteristic is as stuck as one that never connects, and it is as expensive: it holds one
        // of `bleMaxCentralLinks`.
        armConnectDeadline(linkID, to: peripheral)
        guard peripheral.state != .connected else {
            // A restored link, or one we already held the handle for: `didConnect` is not coming, so
            // read the database here and let the discovery callbacks answer whoever is waiting.
            peripherals[linkID] = peripheral
            peripheral.discoverServices([serviceUUID])
            return true
        }
        centralManager.connect(peripheral, options: [
            CBConnectPeripheralOptionNotifyOnConnectionKey: true,
            CBConnectPeripheralOptionNotifyOnDisconnectionKey: true,
            CBConnectPeripheralOptionNotifyOnNotificationKey: true,
        ])
        return true
    }

    /// iOS never times a pending connect out on its own, so an unanswerable peer would hold a central
    /// slot — one of `bleMaxCentralLinks` — forever.
    private func armConnectDeadline(_ linkID: UUID, to peripheral: CBPeripheral) {
        connectDeadlines[linkID]?.cancel()
        let item = DispatchWorkItem { [weak self] in
            guard let self, self.wantsToRun, self.linkTable.link(for: linkID) != nil else { return }
            guard self.writeTargets[linkID] == nil else { return }
            PopopxMeshLog.ble.notice("connect deadline expired for \(linkID.uuidString.prefix(8), privacy: .public)")
            self.centralManager?.cancelPeripheralConnection(peripheral)
            self.closeLink(linkID, error: PopopxBLETransportError.linkNotFound(linkID))
        }
        connectDeadlines[linkID] = item
        queue.asyncAfter(deadline: .now() + config.connectTimeout, execute: item)
    }

    private func cancelConnectDeadline(_ linkID: UUID) {
        connectDeadlines[linkID]?.cancel()
        connectDeadlines[linkID] = nil
    }

    private func resumeConnect(linkID: UUID, with succeeded: Bool) {
        guard let continuation = pendingConnects.removeValue(forKey: linkID) else { return }
        continuation.resume(returning: succeeded)
    }

    /// Reads back what the system settled the link on. Apple exposes no ATT MTU control at all — there
    /// is no `CBATTRequestMTUMaximum` and no `didUpdateMaximumATTMTU:` in any iOS or macOS SDK; the
    /// stack negotiates the MTU by itself and reports the result only as a byte budget. Both ends of a
    /// POPOPX link are this same stack, so reading the budget is the whole of the negotiation available
    /// here, and `bleMaxMTU` is the ceiling we honour by never writing past it.
    private func readLinkMTU(of peripheral: CBPeripheral, linkID: UUID) {
        let usable = Int(peripheral.maximumWriteValueLength(for: .withoutResponse))
        recordWriteBudget(usableBytes: usable, for: linkID)
    }

    // MARK: - Link events

    private func closeLink(_ linkID: UUID, error: (any Error)?) {
        cancelConnectDeadline(linkID)
        if let peripheral = peripherals.removeValue(forKey: linkID) { peripheral.delegate = nil }
        writeTargets[linkID] = nil
        centrals[linkID] = nil
        resumeConnect(linkID: linkID, with: false)
        guard let outcome = linkTable.close(linkID: linkID) else { return }
        reportDropped(outcome, error: error)
    }

    private func reportDropped(_ outcome: PopopxBLELinkTable.CloseOutcome, error: (any Error)?) {
        for frame in outcome.droppedQueuedFrames {
            delegate?.bleTransport(self, didFailToSend: frame, to: outcome.link.linkID, error: error)
        }
        delegate?.bleTransport(self, didClose: outcome.link.linkID, error: error)
    }

    /// Opens the link's gate. `setCanSend` answers nil when nothing flipped, which is how a link that
    /// was already writable avoids announcing itself writable for the tenth time.
    private func makeLinkWritable(_ linkID: UUID) {
        guard let link = linkTable.setCanSend(true, for: linkID) else { return }
        // A `connect(to:)` still waiting on this link has its answer now, and no later.
        resumeConnect(linkID: linkID, with: true)
        delegate?.bleTransport(self, didBecomeWritable: link)
    }

    // MARK: - Sending

    /// The whole send path for both roles, on `queue`: ask the table, then do what it said.
    private func dispatch(_ data: Data, to linkID: UUID) -> Bool {
        guard wantsToRun else {
            delegate?.bleTransport(self, didFailToSend: data, to: linkID, error: PopopxBLETransportError.radioOff)
            return false
        }
        switch linkTable.requestSend(data, to: linkID) {
        case let .rejected(error):
            // `.frameTooLarge` lands here, and the frame is refused whole rather than truncated.
            // Splitting a message into MTU-sized pieces is the engine's job — it owns fragment
            // lifetimes, relay TTLs and reassembly — while a transport that quietly cut a frame in
            // half would hand the peer a corrupt packet instead of an error it can act on.
            PopopxMeshLog.ble.debug(
                "send refused link=\(linkID.uuidString.prefix(8), privacy: .public) error=\(String(describing: error), privacy: .public)"
            )
            delegate?.bleTransport(self, didFailToSend: data, to: linkID, error: error)
            return false
        case .queued:
            // Accepted, not delivered: the drain for this link owns it from here.
            return true
        case let .transmit(frame):
            return putOnRadio(frame, to: linkID)
        }
    }

    /// Hands one released frame to CoreBluetooth. The frame stays counted as in flight until the radio
    /// reports the buffer drained or the link closes; that is the only acknowledgement ATT writes
    /// without response ever get.
    private func putOnRadio(_ frame: Data, to linkID: UUID) -> Bool {
        linkTable.link(for: linkID)?.isCentralRole == true
            ? writeAsCentral(frame, to: linkID)
            : notifyAsPeripheral(frame, to: linkID)
    }

    private func writeAsCentral(_ frame: Data, to linkID: UUID) -> Bool {
        guard let peripheral = peripherals[linkID], let target = writeTargets[linkID] else {
            // Connected but mute (a restored link whose services are not rediscovered yet, or a peer
            // that dropped our characteristic): the frame has no destination, so it is reported failed
            // rather than parked where nothing will ever drain it.
            linkTable.abandonFrame(linkID: linkID)
            delegate?.bleTransport(self, didFailToSend: frame, to: linkID, error: PopopxBLETransportError.linkNotFound(linkID))
            return false
        }
        // `.withoutResponse` rather than `.withResponse`: a write that demands a response costs a round
        // trip per frame and lets one lagging neighbour stall the link, and the mesh already has its own
        // ACK above this layer. Backpressure comes from `canSendWriteWithoutResponse` and the table.
        peripheral.writeValue(frame, for: target, type: .withoutResponse)
        if !peripheral.canSendWriteWithoutResponse { _ = linkTable.setCanSend(false, for: linkID) }
        return true
    }

    private func notifyAsPeripheral(_ frame: Data, to linkID: UUID) -> Bool {
        guard let characteristic, let central = centrals[linkID],
              isSubscribed(central, on: characteristic),
              let peripheralManager
        else {
            // Either the peer never subscribed for notifications or our service is gone: a notification
            // to that central cannot exist, so fail the frame instead of queueing it forever.
            PopopxMeshLog.ble.notice(
                "notify failed link=\(linkID.uuidString, privacy: .public) char=\(self.characteristic != nil ? 1 : 0, privacy: .public) central=\(self.centrals[linkID] != nil ? 1 : 0, privacy: .public) centralID=\(self.centrals[linkID]?.identifier.uuidString ?? "nil", privacy: .public) subscribed=\((self.characteristic?.subscribedCentrals ?? []).count, privacy: .public) subscribedIDs=\((self.characteristic?.subscribedCentrals ?? []).map { $0.identifier.uuidString }.joined(separator: ","), privacy: .public)"
            )
            // An unsubscribed central can still write (and did): keep the receive path, but shut the
            // write gate so the engine stops choosing a link that can never carry a notification.
            _ = linkTable.setCanSend(false, for: linkID)
            linkTable.abandonFrame(linkID: linkID)
            delegate?.bleTransport(self, didFailToSend: frame, to: linkID, error: PopopxBLETransportError.linkNotFound(linkID))
            return false
        }
        guard !peripheralManager.updateValue(frame, for: characteristic, onSubscribedCentrals: [central]) else {
            return true
        }
        // Refused for a full transmit queue. iOS promises
        // `peripheralManagerIsReady(toUpdateSubscribers:)` afterwards, so the frame keeps its place at
        // the head of this link's queue and the gate shuts until that call — otherwise the rest of the
        // flood would be offered to the same full buffer one frame at a time.
        if !linkTable.returnFrame(frame, to: linkID) {
            delegate?.bleTransport(self, didFailToSend: frame, to: linkID, error: PopopxBLETransportError.writeQueueFull(linkID: linkID))
        }
        _ = linkTable.setCanSend(false, for: linkID)
        return true
    }

    /// Empties a link's queue for as long as the gate is open. It stops by itself three ways: the queue
    /// runs dry, the radio shuts the gate, or the link goes away underneath us.
    private func drain(_ linkID: UUID) {
        while wantsToRun, let frame = linkTable.nextPendingFrame(linkID: linkID) {
            guard putOnRadio(frame, to: linkID) else { return }
            guard linkTable.link(for: linkID)?.canSend == true else { return }
        }
    }

    // MARK: - Receiving

    private func receive(_ data: Data, on linkID: UUID) {
        guard wantsToRun, !data.isEmpty, linkTable.link(for: linkID) != nil else { return }
        refreshWriteBudget(for: linkID)
        delegate?.bleTransport(self, didReceive: data, from: linkID)
    }

    /// Re-reads the peer's write budget. A central role can raise the ATT MTU after the
    /// subscription event, so the value sampled at subscribe time can stay at the 23-byte default;
    /// without a refresh every frame past 20 bytes is refused locally while the radio can carry it.
    private func refreshWriteBudget(for linkID: UUID) {
        if let central = centrals[linkID] {
            recordWriteBudget(usableBytes: Int(central.maximumUpdateValueLength), for: linkID)
        } else if let peripheral = peripherals[linkID] {
            readLinkMTU(of: peripheral, linkID: linkID)
        }
    }

    private func recordWriteBudget(usableBytes: Int, for linkID: UUID) {
        guard usableBytes > 0 else { return }
        let before = linkTable.link(for: linkID)?.negotiatedMTU
        guard let after = linkTable.recordWriteBudget(usableBytes: usableBytes, for: linkID),
              after != before else { return }
        PopopxMeshLog.ble.notice(
            "📶 link \(linkID.uuidString.prefix(8), privacy: .public) write budget \(usableBytes, privacy: .public) B mtu=\(after, privacy: .public)"
        )
    }

    // MARK: - Radio state

    private var combinedState: PopopxBluetoothState {
        Self.combinedState(central: centralRoleState, peripheral: peripheralRoleState)
    }

    private func publishState() {
        publishState(forcing: combinedState)
    }

    private func publishState(forcing state: PopopxBluetoothState) {
        guard state != reportedState else { return }
        reportedState = state
        PopopxMeshLog.ble.notice("radio state \(String(describing: state), privacy: .public)")
        delegate?.bleTransport(self, didUpdateState: state)
    }

    /// A hardware relay board reuses the Cabin service UUID. Its advertisement carries the short
    /// `POPOPX` name and its scan response (or GAP name) carries `POPOPX-RELAY`.
    static func isHardwareNodePeripheral(localName: String?, peripheralName: String?) -> Bool {
        PopopxHardwareNodeProtocol.isHardwareName(localName)
            || PopopxHardwareNodeProtocol.isHardwareName(peripheralName)
    }

    /// Both roles share one radio, so the state the app is shown is the most limiting of the two
    /// managers'. `.poweredOn` only when both are up: a node that can scan but cannot be dialed is not
    /// a mesh member, and the banner should not claim otherwise.
    private static func combinedState(central: CBManagerState, peripheral: CBManagerState) -> PopopxBluetoothState {
        PopopxBLERadioProbe.combined(central: state(of: central), peripheral: state(of: peripheral))
    }

    private static func state(of managerState: CBManagerState) -> PopopxBluetoothState {
        switch managerState {
        case .poweredOn: .poweredOn
        case .poweredOff: .poweredOff
        case .unauthorized: .unauthorized
        case .resetting: .resetting
        case .unsupported: .unsupported
        case .unknown: .unknown
        @unknown default: .unknown
        }
    }

    /// A radio that went down below powered-off took our links with it and rejects commands about them.
    /// Tear down locally only, and let `.poweredOn` rebuild what is still wanted.
    private func handleRadioDown() {
        cancelTimers()
        dropAllLinks(error: PopopxBLETransportError.radioOff)
        writeTargets.removeAll()
        dialablePeripherals.removeAll()
        restoredHardwarePeripherals.removeAll()
        dialCooldownUntil.removeAll()
        characteristic = nil
    }

    // MARK: - CBCentralManagerDelegate

    public func centralManagerDidUpdateState(_ central: CBCentralManager) {
        centralRoleState = central.state
        publishState()
        switch central.state {
        case .poweredOn:
            // A restored hardware-node link belongs to the dedicated hardware channel; release it
            // before discovery so the board is free for that channel's own central.
            for (restoredID, restoredPeripheral) in restoredHardwarePeripherals {
                dialablePeripherals.removeValue(forKey: restoredID)
                central.cancelPeripheralConnection(restoredPeripheral)
            }
            restoredHardwarePeripherals.removeAll()
            // A link restored as connected arrives without its `CBCharacteristic` objects — connected
            // but mute until this process reads the database again.
            if wantsToRun {
                for (linkID, peripheral) in Array(peripherals)
                where peripheral.state == .connected && writeTargets[linkID] == nil {
                    peripheral.delegate = self
                    peripheral.discoverServices([serviceUUID])
                }
            }
            resumeRadioIfReady()
        case .poweredOff, .unauthorized, .resetting, .unsupported:
            handleRadioDown()
        case .unknown:
            break
        @unknown default:
            break
        }
    }

    public func centralManager(_ central: CBCentralManager, willRestoreState dict: [String: Any]) {
        let restored = (dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral]) ?? []
        for peripheral in restored {
            if Self.isHardwareNodePeripheral(
                localName: nil,
                peripheralName: peripheral.name
            ) {
                restoredHardwarePeripherals[peripheral.identifier] = peripheral
                continue
            }
            let linkID = centralLinkID(for: peripheral.identifier)
            peripheral.delegate = self
            dialablePeripherals[linkID] = peripheral
            guard peripheral.state == .connected else { continue }
            _ = linkTable.open(linkID: linkID, isCentralRole: true)
            linkTable.markHandshakePending(for: linkID)
            peripherals[linkID] = peripheral
            if let link = linkTable.link(for: linkID) {
                delegate?.bleTransport(self, didOpen: link)
            }
        }
        // Nothing is issued from here on a link whose services are not back: CoreBluetooth discards
        // commands sent during restoration. `.poweredOn` rediscovers them a few lines later.
        guard central.state == .poweredOn else { return }
        for (linkID, peripheral) in Array(peripherals) where writeTargets[linkID] == nil {
            peripheral.discoverServices([serviceUUID])
        }
    }

    public func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        guard wantsToRun, centralRoleIsUsable else { return }
        // Re-checked here even though the scan is filtered: iOS answers a scan response from devices
        // that only partly match, and a dial spent on a stranger is a slot a neighbour did not get.
        guard ((advertisementData[CBAdvertisementDataServiceUUIDsKey] as? [CBUUID]) ?? []).contains(serviceUUID) else { return }
        guard (advertisementData[CBAdvertisementDataIsConnectable] as? NSNumber)?.boolValue ?? true else { return }
        // Hardware relay boards reuse the Cabin service UUID but speak the hardware channel's protocol;
        // letting the mesh dial them steals the single radio link the hardware central needs.
        guard !Self.isHardwareNodePeripheral(
            localName: advertisementData[CBAdvertisementDataLocalNameKey] as? String,
            peripheralName: peripheral.name
        ) else { return }

        let linkID = centralLinkID(for: peripheral.identifier)
        dialablePeripherals[linkID] = peripheral
        let rssi = Int8(clamping: RSSI.intValue)
        if linkTable.link(for: linkID) != nil {
            linkTable.record(rssi: rssi, for: linkID)
            return
        }
        guard !isDialCoolingDown(peripheral.identifier) else { return }
        // Over `bleMaxCentralLinks`: keep the handle, spend nothing. The next duty cycle offers it again.
        guard linkTable.admitsCentralLink() else { return }
        _ = beginDial(linkID, to: peripheral)
    }

    public func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        let linkID = centralLinkID(for: peripheral.identifier)
        guard wantsToRun, linkTable.link(for: linkID) != nil else {
            central.cancelPeripheralConnection(peripheral)
            resumeConnect(linkID: linkID, with: false)
            return
        }
        peripherals[linkID] = peripheral
        dialablePeripherals[linkID] = peripheral
        peripheral.delegate = self
        // The deadline keeps running: connected is not the same as usable, and a peer that answers
        // `connect` and then nothing else would otherwise occupy its slot forever.
        if let link = linkTable.link(for: linkID) {
            delegate?.bleTransport(self, didOpen: link)
        }
        resumeConnect(linkID: linkID, with: true)
        peripheral.discoverServices([serviceUUID])
    }

    public func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: (any Error)?) {
        closeLink(centralLinkID(for: peripheral.identifier), error: error)
    }

    public func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: (any Error)?) {
        // Keep the handle: it is the cheapest way to redial this neighbour if `connect(to:)` asks
        // before the next discovery event.
        let linkID = centralLinkID(for: peripheral.identifier)
        dialablePeripherals[linkID] = peripheral
        closeLink(linkID, error: error)
    }

    // MARK: - CBPeripheralDelegate

    public func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: (any Error)?) {
        let linkID = centralLinkID(for: peripheral.identifier)
        guard wantsToRun else { return }
        guard error == nil else {
            abandonCentralLink(peripheral, linkID: linkID, error: error, coolDown: false)
            return
        }
        guard let service = peripheral.services?.first(where: { $0.uuid == serviceUUID }) else {
            // Nothing of ours behind that advertisement — stop paying ATT traffic for it.
            abandonCentralLink(peripheral, linkID: linkID, error: nil, coolDown: false)
            return
        }
        peripheral.discoverCharacteristics([characteristicUUID], for: service)
    }

    public func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: (any Error)?) {
        let linkID = centralLinkID(for: peripheral.identifier)
        guard wantsToRun else { return }
        guard error == nil else {
            abandonCentralLink(peripheral, linkID: linkID, error: error, coolDown: false)
            return
        }
        guard let target = service.characteristics?.first(where: { $0.uuid == characteristicUUID }) else {
            // Our service without our characteristic is not a POPOPX peer we can speak to.
            abandonCentralLink(peripheral, linkID: linkID, error: nil, coolDown: false)
            return
        }
        guard target.properties.contains(.notify) || target.properties.contains(.indicate) else {
            PopopxMeshLog.ble.notice("characteristic on \(linkID.uuidString.prefix(8), privacy: .public) cannot notify; skipping dial")
            abandonCentralLink(peripheral, linkID: linkID, error: nil, coolDown: true)
            return
        }
        writeTargets[linkID] = target
        readLinkMTU(of: peripheral, linkID: linkID)
        peripheral.setNotifyValue(true, for: target)
    }

    public func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: (any Error)?) {
        let linkID = centralLinkID(for: peripheral.identifier)
        guard wantsToRun else { return }
        guard error == nil else {
            PopopxMeshLog.ble.notice(
                "subscribing to \(linkID.uuidString.prefix(8), privacy: .public) failed: \(error?.localizedDescription ?? "unknown", privacy: .public); cooling down dial"
            )
            abandonCentralLink(peripheral, linkID: linkID, error: error, coolDown: true)
            return
        }
        guard characteristic.isNotifying else { return }
        // The negotiated MTU usually settles around subscription time, so read the budget once more.
        readLinkMTU(of: peripheral, linkID: linkID)
        _ = linkTable.completeHandshake(for: linkID)
        cancelConnectDeadline(linkID)
        makeLinkWritable(linkID)
        drain(linkID)
    }

    public func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: (any Error)?) {
        let linkID = centralLinkID(for: peripheral.identifier)
        guard wantsToRun else { return }
        guard error == nil else {
            abandonCentralLink(peripheral, linkID: linkID, error: error, coolDown: false)
            return
        }
        guard characteristic.uuid == characteristicUUID, let value = characteristic.value else { return }
        receive(value, on: linkID)
    }

    public func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: (any Error)?) {
        // Only writes without response are issued on this path, so a callback here means the peer
        // republished the characteristic with different properties. Nothing to retry; say it once.
        guard let error else { return }
        PopopxMeshLog.ble.error(
            "unexpected write error on \(peripheral.identifier.uuidString.prefix(8), privacy: .public): \(error.localizedDescription, privacy: .public)"
        )
    }

    public func peripheralIsReady(toSendWriteWithoutResponse peripheral: CBPeripheral) {
        guard wantsToRun else { return }
        let linkID = centralLinkID(for: peripheral.identifier)
        makeLinkWritable(linkID)
        drain(linkID)
    }

    // MARK: - CBPeripheralManagerDelegate

    public func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        peripheralRoleState = peripheral.state
        publishState()
        switch peripheral.state {
        case .poweredOn:
            resumeRadioIfReady()
        case .poweredOff, .unauthorized, .resetting, .unsupported:
            handleRadioDown()
        case .unknown:
            break
        @unknown default:
            break
        }
    }

    public func peripheralManager(_ peripheral: CBPeripheralManager, willRestoreState dict: [String: Any]) {
        let services = (dict[CBPeripheralManagerRestoredStateServicesKey] as? [CBMutableService]) ?? []
        guard let service = services.first(where: { $0.uuid == serviceUUID }),
              let restored = service.characteristics?.first(where: { $0.uuid == characteristicUUID }) as? CBMutableCharacteristic
        else { return }
        characteristic = restored
    }

    public func peripheralManagerDidStartAdvertising(_ peripheral: CBPeripheralManager, error: (any Error)?) {
        guard let error else { return }
        PopopxMeshLog.ble.error("advertising failed: \(error.localizedDescription, privacy: .public)")
    }

    public func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: (any Error)?) {
        guard wantsToRun else { return }
        if let error {
            PopopxMeshLog.ble.error("service add failed: \(error.localizedDescription, privacy: .public)")
            characteristic = nil
            return
        }
        peripheral.startAdvertising(advertisementPayload)
    }

    public func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didSubscribeTo characteristic: CBCharacteristic) {
        guard wantsToRun, characteristic.uuid == characteristicUUID else { return }
        registerSubscriber(central)
    }

    public func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didUnsubscribeFrom characteristic: CBCharacteristic) {
        guard characteristic.uuid == characteristicUUID else { return }
        closeLink(peripheralLinkID(for: central.identifier), error: nil)
        // Giving up a subscriber is a moment our own advertisement can quietly vanish behind.
        if wantsToRun, peripheralRoleIsUsable, !peripheral.isAdvertising {
            peripheral.startAdvertising(advertisementPayload)
        }
    }

    public func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        // Answer ATT first: a request left hanging for a few milliseconds is a timeout at the peer,
        // whatever we end up doing with the bytes.
        for request in requests {
            peripheral.respond(to: request, withResult: .success)
        }
        guard wantsToRun, let first = requests.first else { return }
        // A prepared (long) write arrives as one batch of offset chunks that belong to a single ATT
        // payload, so concatenated in offset order they are the frame the peer wrote. Forwarding only
        // `requests.first` would deliver its first chunk and orphan the rest.
        var value = Data()
        for request in requests.sorted(by: { $0.offset < $1.offset }) {
            if let chunk = request.value { value.append(chunk) }
        }
        let linkID = peripheralLinkID(for: first.central.identifier)
        if linkTable.link(for: linkID) == nil {
            // A central can write without ever subscribing. That makes it a live link we must be able
            // to attribute traffic to, but not a writable one: notifications need a subscription.
            _ = linkTable.open(linkID: linkID, isCentralRole: false)
            if let link = linkTable.link(for: linkID) {
                delegate?.bleTransport(self, didOpen: link)
            }
        }
        // Keep the freshest CBCentral instance: subscriptions are matched by identifier against this
        // object, and after a reconnect the old instance can still be the one stored here.
        centrals[linkID] = first.central
        receive(value, on: linkID)
    }

    public func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        guard wantsToRun else { return }
        // Our one characteristic is shared, so a full queue is reported without naming the central that
        // caused it: open every gate that has a queue behind it and let the drains find the work. The
        // table keeps a refused frame from overtaking the ones already waiting.
        //
        // Only subscribers may be reopened: a central that wrote without subscribing (or whose
        // subscription was torn down without unsubscribing) is receive-only, and marking it writable
        // sends every broadcast into the notify guard above.
        for (linkID, central) in centrals {
            guard let characteristic, isSubscribed(central, on: characteristic) else {
                _ = linkTable.setCanSend(false, for: linkID)
                continue
            }
            refreshWriteBudget(for: linkID)
            makeLinkWritable(linkID)
            drain(linkID)
        }
    }

    private func isSubscribed(_ central: CBCentral, on characteristic: CBMutableCharacteristic) -> Bool {
        (characteristic.subscribedCentrals ?? []).contains(where: { $0.identifier == central.identifier })
    }

    private func registerSubscriber(_ central: CBCentral) {
        let linkID = peripheralLinkID(for: central.identifier)
        if linkTable.link(for: linkID) == nil {
            _ = linkTable.open(linkID: linkID, isCentralRole: false)
            if let link = linkTable.link(for: linkID) {
                delegate?.bleTransport(self, didOpen: link)
            }
        }
        centrals[linkID] = central
        // The per-central notify budget is the ATT MTU this peer negotiated with us, header included
        // again by the table. Without it a link would sit at the 23-byte default and refuse frames the
        // peer could actually take.
        refreshWriteBudget(for: linkID)
        _ = linkTable.completeHandshake(for: linkID)
        makeLinkWritable(linkID)
        drain(linkID)
        // Android requests its MTU right after the CCCD write; sample again once the exchange lands.
        queue.asyncAfter(deadline: .now() + 0.6) { [weak self] in
            guard let self, self.wantsToRun, self.linkTable.link(for: linkID) != nil else { return }
            self.refreshWriteBudget(for: linkID)
        }
    }
}
