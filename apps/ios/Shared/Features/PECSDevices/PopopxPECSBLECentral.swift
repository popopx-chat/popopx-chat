//
//  PopopxPECSBLECentral.swift
//  POPOPX (iOS)
//
//  The native CoreBluetooth central behind "Scan Nearby PECS Devices".
//  One vendor service per the Mobile Profile: the phone writes framed units
//  to RX, receives framed notifications on TX, and reads the v1.2.1 Offer
//  characteristic after subscribing. The offered `popopx://device-pair` URI
//  runs through the exact parser the QR path uses, so the signed grant is
//  built from the same request either way.
//
//  Threading follows the mesh BLE transport precedent: one serial queue owns
//  every CoreBluetooth object and delegate callback; `@Published` state is
//  hopped to the main queue for SwiftUI.
//

import Combine
import CoreBluetooth
import Foundation

// MARK: - Errors

enum PopopxPECSBLECentralError: LocalizedError, Equatable {
    case bluetoothUnavailable(String)
    case notConnected
    case serviceMissing
    case characteristicMissing
    case connectTimeout
    case offerTimeout
    case timedOut
    case offerInvalid
    case offerMismatch
    case receiptRejected(String)
    case authStatusInvalid
    case cancelled

    var errorDescription: String? {
        switch self {
        case .bluetoothUnavailable(let state):
            return NSLocalizedString("Bluetooth is not available right now.", comment: "PECS BLE: state")
                + " (\(state))"
        case .notConnected:
            return NSLocalizedString("The device is no longer connected.", comment: "PECS BLE: not connected")
        case .serviceMissing:
            return NSLocalizedString("This device does not expose the POPOPX hardware service.", comment: "PECS BLE: service missing")
        case .characteristicMissing:
            return NSLocalizedString("This device is missing a POPOPX hardware channel.", comment: "PECS BLE: characteristic missing")
        case .connectTimeout:
            return NSLocalizedString("Could not reach the device in time.", comment: "PECS BLE: connect timeout")
        case .offerTimeout:
            return NSLocalizedString("The device did not present its pairing offer in time.", comment: "PECS BLE: offer timeout")
        case .timedOut:
            return NSLocalizedString("The device did not confirm in time.", comment: "PECS BLE: ack timeout")
        case .offerInvalid:
            return NSLocalizedString("The device's pairing offer could not be read.", comment: "PECS BLE: bad offer")
        case .offerMismatch:
            return NSLocalizedString("This radio belongs to a different device than the one saved.", comment: "PECS BLE: offer mismatch")
        case .receiptRejected(let detail):
            return NSLocalizedString("The device refused the request.", comment: "PECS BLE: rejected")
                + (detail.isEmpty ? "" : " (\(detail))")
        case .authStatusInvalid:
            return NSLocalizedString("The device's credential status could not be read.", comment: "PECS BLE: bad auth status")
        case .cancelled:
            return NSLocalizedString("The Bluetooth exchange was cancelled.", comment: "PECS BLE: cancelled")
        }
    }
}

// MARK: - Write transport seam

/// What a session needs from the link: the usable single-write size and an
/// asynchronous chunk write. The CoreBluetooth implementation resolves each
/// write from `didWriteValueFor`; the test transport completes synchronously.
protocol PopopxPECSBLETransporting: AnyObject {
    var mtu: Int { get }
    func write(_ chunk: Data, completion: @escaping (Error?) -> Void)
}

// MARK: - Provisioning epoch ledger

/// Per-device monotonic CRL epoch ledger. The device applies a 'PR' list
/// only when its epoch is not older than the one already held, so the sender
/// must never regress: an epoch below the last successfully delivered one is
/// refused before a single write. Equal epochs are allowed so a failed
/// transfer of the same list can be retried verbatim. Persisted per
/// peripheral identifier under `PopopxPECS.crlEpoch.<uuid>`.
enum PopopxPECSProvisioningEpochLedger {
    static let keyPrefix = "PopopxPECS.crlEpoch."

    static func lastEpoch(for device: UUID?, defaults: UserDefaults = .standard) -> Int? {
        guard let device else { return nil }
        return defaults.object(forKey: keyPrefix + device.uuidString) as? Int
    }

    static func guardMonotonic(
        _ epoch: Int,
        for device: UUID?,
        defaults: UserDefaults = .standard
    ) throws {
        guard let last = lastEpoch(for: device, defaults: defaults), epoch < last else { return }
        throw PopopxPECSBLEFraming.FramingError.crlEpochRegression(last: last, attempted: epoch)
    }

    static func record(
        _ epoch: Int,
        for device: UUID?,
        defaults: UserDefaults = .standard
    ) {
        guard let device else { return }
        let key = keyPrefix + device.uuidString
        if let last = defaults.object(forKey: key) as? Int, last >= epoch { return }
        defaults.set(epoch, forKey: key)
    }
}

// MARK: - Session state machine

/// Sends one exchange through a transport — raw payload bytes on the
/// dedicated Authorization/CRL characteristics, a framed unit on the shared
/// RX channel — then waits for the device's receipt of the expected kind.
/// Confined by an internal lock so the write results (CoreBluetooth queue)
/// and the timeout (global queue) can race safely; completion fires exactly
/// once.
final class PopopxPECSBLESession {

    enum Phase: Equatable {
        case idle
        case sending(sent: Int, total: Int)
        case awaitingReceipt
        case completed(PopopxPECSBLEReceipt?)
        case failed(String)
    }

    typealias Completion = (Result<PopopxPECSBLEReceipt?, Error>) -> Void

    private let lock = NSLock()
    private var phaseStorage: Phase = .idle
    private var completion: Completion?
    private var transport: PopopxPECSBLETransporting?
    private var fragments: [Data] = []
    private var sentCount = 0
    private var expectedKind: PopopxPECSBLEReceipt.Kind = .grant
    private var reassembler = PopopxPECSBLEFraming.Reassembler()
    private var timeoutItem: DispatchWorkItem?
    private var finished = false

    var onPhaseChange: ((Phase) -> Void)?
    var onTelemetry: (([PopopxPECSTelemetryReading]) -> Void)?

    var phase: Phase {
        lock.lock()
        defer { lock.unlock() }
        return phaseStorage
    }

    func begin(
        payload: Data,
        expectation: PopopxPECSBLEReceipt.Kind,
        transport: PopopxPECSBLETransporting,
        timeout: TimeInterval,
        crlEpoch: Int? = nil,
        transactionID: UInt8 = UInt8.random(in: .min ... .max),
        completion: @escaping Completion
    ) {
        let fragments: [Data]
        do {
            fragments = try Self.chunks(
                payload: payload,
                expectation: expectation,
                mtu: transport.mtu,
                crlEpoch: crlEpoch,
                transactionID: transactionID
            )
        } catch {
            completion(.failure(error))
            return
        }
        lock.lock()
        guard !finished else {
            lock.unlock()
            completion(.failure(PopopxPECSBLECentralError.cancelled))
            return
        }
        self.completion = completion
        self.transport = transport
        self.fragments = fragments
        self.sentCount = 0
        self.expectedKind = expectation
        lock.unlock()

        if timeout > 0 {
            let item = DispatchWorkItem { [weak self] in
                self?.finish(.failure(PopopxPECSBLECentralError.timedOut))
            }
            lock.lock()
            timeoutItem = item
            lock.unlock()
            DispatchQueue.global(qos: .userInitiated).asyncAfter(deadline: .now() + timeout, execute: item)
        }
        sendNext()
    }

    /// Feeds one reassembled-boundary chunk from TX. Telemetry is delivered
    /// through `onTelemetry`; a receipt only completes the session when its
    /// ack type matches the exchange in flight — a late ack for a different
    /// exchange is ignored, per the v1.2.1 request_id discipline.
    func receive(_ chunk: Data) {
        lock.lock()
        guard !finished else {
            lock.unlock()
            return
        }
        var message: PopopxPECSBLEDeviceMessage?
        do {
            if let payload = try reassembler.feed(chunk) {
                message = PopopxPECSBLEDeviceMessage.decode(payload)
            }
        } catch {
            lock.unlock()
            finish(.failure(error))
            return
        }
        let kind = expectedKind
        lock.unlock()

        guard let message else { return }
        switch message {
        case .receipt(let receipt):
            guard receipt.kind == kind else { return }
            if receipt.isAccepted {
                finish(.success(receipt))
            } else {
                finish(.failure(PopopxPECSBLECentralError.receiptRejected(receipt.detail ?? receipt.status)))
            }
        case .telemetry(let readings):
            onTelemetry?(readings)
        case .unknown:
            break
        }
    }

    /// One exchange's write slicing. The Authorization characteristic
    /// (5ec50005) carries one complete binary 'PC' credential as raw bytes —
    /// no `u16 LE` prefix, no fragmentation, refused above the ATT write
    /// window — and the CRL characteristic (5ec50006) carries one 'PR'
    /// list: whole when it fits one ATT window, the v0.3
    /// BEGIN/CHUNK/COMPLETE protocol when it does not, while the shared RX
    /// channel keeps the framed unit for D2D/control. Both provisioning
    /// characteristics accept only their binary artifact; the legacy JSON
    /// envelopes are refused here and never reach the wire.
    static func chunks(
        payload: Data,
        expectation: PopopxPECSBLEReceipt.Kind,
        mtu: Int,
        crlEpoch: Int? = nil,
        transactionID: UInt8 = UInt8.random(in: .min ... .max)
    ) throws -> [Data] {
        switch expectation {
        case .grant:
            guard !payload.isEmpty else {
                throw PopopxPECSBLEFraming.FramingError.invalidUnitLength(0)
            }
            guard PopopxPECSBinaryCredential(decoding: payload) != nil else {
                throw PopopxPECSBLEFraming.FramingError.credentialPayloadInvalid(payload.count)
            }
            let capacity = PopopxPECSBLEFraming.chunkSize(mtu: mtu)
            guard payload.count <= capacity else {
                throw PopopxPECSBLEFraming.FramingError.payloadTooLarge(payload.count)
            }
            return [payload]
        case .crl:
            return try PopopxPECSBLEFraming.crlFragments(
                payload: payload,
                mtu: mtu,
                epoch: crlEpoch,
                transactionID: transactionID
            )
        case .control:
            return try PopopxPECSBLEFraming.fragments(payload: payload, mtu: mtu)
        }
    }

    func cancel() {
        finish(.failure(PopopxPECSBLECentralError.cancelled))
    }

    // MARK: Private

    private func sendNext() {
        lock.lock()
        guard !finished else {
            lock.unlock()
            return
        }
        guard let transport else {
            lock.unlock()
            finish(.failure(PopopxPECSBLECentralError.notConnected))
            return
        }
        if sentCount < fragments.count {
            let fragment = fragments[sentCount]
            sentCount += 1
            let sent = sentCount
            let total = fragments.count
            phaseStorage = .sending(sent: sent, total: total)
            let phase = phaseStorage
            lock.unlock()
            onPhaseChange?(phase)
            transport.write(fragment) { [weak self] error in
                guard let self else { return }
                if let error {
                    self.finish(.failure(error))
                } else {
                    self.sendNext()
                }
            }
        } else {
            // Provisioning pushes have no device receipt in the profile — the
            // write callback is the whole delivery contract, and the device's
            // state is polled on 5ec50005 afterwards. Only control traffic
            // still waits for an ack.
            if expectedKind == .control {
                phaseStorage = .awaitingReceipt
                lock.unlock()
                onPhaseChange?(.awaitingReceipt)
            } else {
                lock.unlock()
                finish(.success(nil))
            }
        }
    }

    private func finish(_ result: Result<PopopxPECSBLEReceipt?, Error>) {
        lock.lock()
        guard !finished else {
            lock.unlock()
            return
        }
        finished = true
        timeoutItem?.cancel()
        timeoutItem = nil
        let completion = self.completion
        self.completion = nil
        self.transport = nil
        switch result {
        case .success(let receipt):
            phaseStorage = .completed(receipt)
        case .failure(let error):
            phaseStorage = .failed((error as? LocalizedError)?.errorDescription ?? error.localizedDescription)
        }
        let phase = phaseStorage
        lock.unlock()
        onPhaseChange?(phase)
        completion?(result)
    }
}

// MARK: - CoreBluetooth transport

/// Routes `didWriteValueFor` results back to the session waiting on them.
/// Only one write is ever in flight (the session sends fragments serially).
final class PopopxPECSBLECentralTransport: PopopxPECSBLETransporting {
    let mtu: Int
    private weak var peripheral: CBPeripheral?
    private let characteristic: CBCharacteristic
    private let queue: DispatchQueue
    private var pending: ((Error?) -> Void)?

    init(peripheral: CBPeripheral, characteristic: CBCharacteristic, mtu: Int, queue: DispatchQueue) {
        self.peripheral = peripheral
        self.characteristic = characteristic
        self.mtu = mtu
        self.queue = queue
    }

    func write(_ chunk: Data, completion: @escaping (Error?) -> Void) {
        queue.async {
            guard let peripheral = self.peripheral, peripheral.state == .connected else {
                completion(PopopxPECSBLECentralError.notConnected)
                return
            }
            self.pending = completion
            peripheral.writeValue(chunk, for: self.characteristic, type: .withResponse)
        }
    }

    /// Called from the central's `didWriteValueFor` (same serial queue).
    func resolve(error: Error?) {
        let completion = pending
        pending = nil
        completion?(error)
    }
}

// MARK: - Central

final class PopopxPECSBLECentral: NSObject, ObservableObject {

    enum Phase: Equatable {
        case idle
        case unavailable(String)
        case scanning
        case connecting(name: String)
        case readingOffer(name: String)
        case offerReady
        case ready
        case sending(label: String)
        case failed(String)
    }

    struct Discovery: Identifiable, Equatable {
        let id: UUID
        let name: String
        let rssi: Int
    }

    @Published private(set) var phase: Phase = .idle
    @Published private(set) var discoveries: [Discovery] = []
    @Published private(set) var offer: PopopxPECSPairRequest?
    @Published private(set) var connectedPeripheralID: UUID?
    @Published private(set) var connectedName: String?
    @Published private(set) var telemetry: [PopopxPECSTelemetryReading] = []
    @Published private(set) var lastReceipt: PopopxPECSBLEReceipt?
    @Published private(set) var authStatus: PopopxPECSAuthStatus?

    /// Wait windows; the BLE round trip is local, so ten seconds is generous.
    static let connectTimeout: TimeInterval = 10
    static let offerTimeout: TimeInterval = 10
    static let defaultAckTimeout: TimeInterval = 10

    private let queue = DispatchQueue(label: "dev.popopx.pecs.ble.central")
    private var manager: CBCentralManager?
    private var peripheral: CBPeripheral?
    private var rxCharacteristic: CBCharacteristic?
    private var txCharacteristic: CBCharacteristic?
    private var offerCharacteristic: CBCharacteristic?
    private var authorizationCharacteristic: CBCharacteristic?
    private var crlCharacteristic: CBCharacteristic?

    private var session: PopopxPECSBLESession?
    private var transport: PopopxPECSBLECentralTransport?

    private var phaseStorage: Phase = .idle
    private var scanWanted = false
    private var scanFilter: UUID?
    private var pendingConnect: (identifier: UUID, name: String)?
    private var expectedDeviceID: String?
    private var connectName = ""
    private var connectTimeoutItem: DispatchWorkItem?
    private var offerTimeoutItem: DispatchWorkItem?
    private var authReadCompletion: ((Result<PopopxPECSAuthStatus, Error>) -> Void)?
    private var authReadTimeoutItem: DispatchWorkItem?
    private var seenDiscoveries: [UUID: Discovery] = [:]

    // MARK: Public control

    /// Starts a PECS service scan. `identifier` narrows the list to one known
    /// radio (the detail page's reconnect path); nil lists every PECS device.
    func startScan(matching identifier: UUID? = nil) {
        queue.async { self.beginScan(matching: identifier) }
    }

    func stopScan() {
        queue.async {
            self.scanWanted = false
            self.scanFilter = nil
            self.pendingConnect = nil
            if let manager = self.manager, manager.isScanning {
                manager.stopScan()
            }
            if self.phaseStorage == .scanning {
                self.publishPhase(.idle)
            }
        }
    }

    func connect(to discovery: Discovery, expectedDeviceID: String? = nil) {
        connect(identifier: discovery.id, name: discovery.name, expectedDeviceID: expectedDeviceID)
    }

    /// Connects by the stored `CBPeripheral.identifier`; falls back to a
    /// filtered scan when the peripheral is not in the retrieval cache.
    func connect(identifier: UUID, name: String, expectedDeviceID: String? = nil) {
        queue.async { self.beginConnect(identifier: identifier, name: name, expectedDeviceID: expectedDeviceID) }
    }

    func disconnect() {
        queue.async { self.teardownConnection(publishIdle: true) }
    }

    /// Leaves the page: stops scanning and drops the connection.
    func shutdown() {
        queue.async {
            self.scanWanted = false
            self.scanFilter = nil
            self.pendingConnect = nil
            if let manager = self.manager, manager.isScanning {
                manager.stopScan()
            }
            self.teardownConnection(publishIdle: false)
            self.manager = nil
            self.seenDiscoveries = [:]
            self.publish { $0.discoveries = [] }
            self.publishPhase(.idle)
        }
    }

    // MARK: Public exchanges

    /// Writes one complete binary 'PC' credential to the Authorization
    /// characteristic. The profile defines no device receipt for provisioning
    /// writes: success means the write reached the device, and the device's
    /// own verdict is read from `5ec50005` afterwards (never equated with it).
    func sendGrant(_ credential: Data, timeout: TimeInterval = defaultAckTimeout) async throws -> PopopxPECSBLEReceipt? {
        try await send(
            payload: credential,
            expectation: .grant,
            label: NSLocalizedString("Sending the authorization to the device…", comment: "PECS BLE: grant in flight"),
            timeout: timeout
        )
    }

    /// Writes one binary 'PR' revocation list to the CRL characteristic:
    /// verbatim when it fits one ATT write (legacy 'P' form), otherwise the
    /// v0.3 BEGIN/CHUNK/COMPLETE sequence. The epoch may not precede the
    /// highest one already delivered to this radio (generation-only
    /// revocation must not undo a newer list).
    func sendCRL(_ payload: Data, epoch: Int, timeout: TimeInterval = defaultAckTimeout) async throws -> PopopxPECSBLEReceipt? {
        try PopopxPECSProvisioningEpochLedger.guardMonotonic(epoch, for: connectedPeripheralID)
        let receipt = try await send(
            payload: payload,
            expectation: .crl,
            label: NSLocalizedString("Sending the revocation to the device…", comment: "PECS BLE: crl in flight"),
            timeout: timeout,
            crlEpoch: epoch
        )
        PopopxPECSProvisioningEpochLedger.record(epoch, for: connectedPeripheralID)
        return receipt
    }

    func sendControl(_ command: PopopxPECSControlCommand, timeout: TimeInterval = defaultAckTimeout) async throws -> PopopxPECSBLEReceipt {
        let payload = command.payload(requestID: UUID().uuidString.lowercased())
        let receipt = try await send(
            payload: payload,
            expectation: .control,
            label: NSLocalizedString("Talking to the device…", comment: "PECS BLE: control in flight"),
            timeout: timeout
        )
        guard let receipt else { throw PopopxPECSBLECentralError.receiptRejected("") }
        return receipt
    }

    /// Reads the Authorization characteristic (5ec50005): the device's
    /// `state | reason | text` view of its last credential push. The status
    /// survives a disconnect on purpose, so this answers both right after
    /// the grant write and again after reconnecting.
    func readAuthStatus(timeout: TimeInterval = PopopxPECSBLECentral.defaultAckTimeout) async throws -> PopopxPECSAuthStatus {
        try await withCheckedThrowingContinuation { continuation in
            queue.async {
                guard let peripheral = self.peripheral, peripheral.state == .connected else {
                    continuation.resume(throwing: PopopxPECSBLECentralError.notConnected)
                    return
                }
                guard let characteristic = self.authorizationCharacteristic else {
                    continuation.resume(throwing: PopopxPECSBLECentralError.characteristicMissing)
                    return
                }
                if self.authReadCompletion != nil {
                    self.finishAuthRead(.failure(PopopxPECSBLECentralError.cancelled))
                }
                self.authReadCompletion = { result in
                    continuation.resume(with: result)
                }
                if timeout > 0 {
                    let item = DispatchWorkItem { [weak self] in
                        self?.finishAuthRead(.failure(PopopxPECSBLECentralError.timedOut))
                    }
                    self.authReadTimeoutItem = item
                    self.queue.asyncAfter(deadline: .now() + timeout, execute: item)
                }
                peripheral.readValue(for: characteristic)
            }
        }
    }

    /// Resolves the one pending status read exactly once; runs on `queue`.
    private func finishAuthRead(_ result: Result<PopopxPECSAuthStatus, Error>) {
        authReadTimeoutItem?.cancel()
        authReadTimeoutItem = nil
        let completion = authReadCompletion
        authReadCompletion = nil
        if case .success(let status) = result {
            publish { $0.authStatus = status }
        }
        completion?(result)
    }

    // MARK: Scan internals

    private func ensureManager() -> CBCentralManager {
        if let manager { return manager }
        let created = CBCentralManager(
            delegate: self,
            queue: queue,
            options: [CBCentralManagerOptionShowPowerAlertKey: true]
        )
        manager = created
        return created
    }

    private func beginScan(matching identifier: UUID?) {
        scanWanted = true
        scanFilter = identifier
        pendingConnect = nil
        seenDiscoveries = [:]
        publish { $0.discoveries = [] }
        let manager = ensureManager()
        guard manager.state == .poweredOn else {
            phaseStorage = .unavailable(describe(manager.state))
            publishPhase(phaseStorage)
            return
        }
        runScan(manager)
    }

    private func runScan(_ manager: CBCentralManager) {
        manager.scanForPeripherals(
            withServices: [PopopxPECSBluetooth.serviceUUID],
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: false]
        )
        publishPhase(.scanning)
    }

    private func beginConnect(identifier: UUID, name: String, expectedDeviceID: String?) {
        scanWanted = false
        if let manager = self.manager, manager.isScanning {
            manager.stopScan()
        }
        connectName = name
        self.expectedDeviceID = expectedDeviceID
        let manager = ensureManager()
        guard manager.state == .poweredOn else {
            publishPhase(.unavailable(describe(manager.state)))
            return
        }
        if let found = manager.retrievePeripherals(withIdentifiers: [identifier]).first {
            attachAndConnect(found, name: name)
        } else {
            pendingConnect = (identifier, name)
            scanFilter = identifier
            scanWanted = true
            runScan(manager)
        }
    }

    private func attachAndConnect(_ target: CBPeripheral, name: String) {
        connectTimeoutItem?.cancel()
        peripheral = target
        target.delegate = self
        publishPhase(.connecting(name: name))
        let item = DispatchWorkItem { [weak self] in
            guard let self, self.peripheral === target else { return }
            self.fail(PopopxPECSBLECentralError.connectTimeout)
        }
        connectTimeoutItem = item
        queue.asyncAfter(deadline: .now() + Self.connectTimeout, execute: item)
        ensureManager().connect(target, options: nil)
    }

    private func armOfferTimeout() {
        offerTimeoutItem?.cancel()
        let item = DispatchWorkItem { [weak self] in
            self?.fail(PopopxPECSBLECentralError.offerTimeout)
        }
        offerTimeoutItem = item
        queue.asyncAfter(deadline: .now() + Self.offerTimeout, execute: item)
    }

    // MARK: Exchange internals

    private func send(
        payload: Data,
        expectation: PopopxPECSBLEReceipt.Kind,
        label: String,
        timeout: TimeInterval,
        crlEpoch: Int? = nil
    ) async throws -> PopopxPECSBLEReceipt? {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<PopopxPECSBLEReceipt?, Error>) in
            queue.async {
                guard let peripheral = self.peripheral, peripheral.state == .connected else {
                    continuation.resume(throwing: PopopxPECSBLECentralError.notConnected)
                    return
                }
                // The profile dedicates one write characteristic per artifact:
                // grant → Authorization (5ec50005), CRL → CRL (5ec50006);
                // control traffic keeps the shared RX channel (5ec50002).
                let target: CBCharacteristic?
                switch expectation {
                case .grant: target = self.authorizationCharacteristic
                case .crl: target = self.crlCharacteristic
                case .control: target = self.rxCharacteristic
                }
                guard let targetCharacteristic = target else {
                    continuation.resume(throwing: PopopxPECSBLECentralError.characteristicMissing)
                    return
                }
                if let existing = self.session {
                    existing.cancel()
                    self.session = nil
                }
                // `maximumWriteValueLength(for:)` is the ATT payload size
                // (negotiated MTU − 3); `chunkSize` subtracts the 3 again,
                // so the round trip nets `min(payload, 512)` exactly.
                let mtu = peripheral.maximumWriteValueLength(for: .withResponse) + PopopxPECSBluetooth.attOverhead
                let transport = PopopxPECSBLECentralTransport(
                    peripheral: peripheral,
                    characteristic: targetCharacteristic,
                    mtu: mtu,
                    queue: self.queue
                )
                let session = PopopxPECSBLESession()
                self.transport = transport
                self.session = session
                session.onPhaseChange = { [weak self] phase in
                    switch phase {
                    case .sending, .awaitingReceipt:
                        self?.publishPhase(.sending(label: label))
                    default:
                        break
                    }
                }
                session.onTelemetry = { [weak self] readings in
                    self?.publish { $0.telemetry = readings }
                }
                session.begin(payload: payload, expectation: expectation, transport: transport, timeout: timeout, crlEpoch: crlEpoch) { result in
                    self.queue.async {
                        if self.session === session {
                            self.session = nil
                            self.transport = nil
                        }
                        switch result {
                        case .success(let receipt):
                            if let receipt {
                                self.publish { $0.lastReceipt = receipt }
                            }
                            self.publishPhase(.ready)
                        case .failure(let error):
                            if case PopopxPECSBLECentralError.cancelled = error {
                                // A teardown owns the phase in that case.
                            } else {
                                self.publishPhase(.failed(
                                    (error as? LocalizedError)?.errorDescription ?? error.localizedDescription
                                ))
                            }
                        }
                        continuation.resume(with: result)
                    }
                }
            }
        }
    }

    // MARK: Offer

    private func handleOffer(_ data: Data) {
        offerTimeoutItem?.cancel()
        offerTimeoutItem = nil
        // Byte-for-byte: no trimming, no UTF-8 repair. The value is the
        // published v0.3 URI and must parse exactly as the C core would.
        let offer: PopopxPECSOffer
        do {
            offer = try PopopxPECSOffer.parse(
                transportBytes: data,
                nowSeconds: Int64(Date().timeIntervalSince1970)
            )
        } catch {
            fail(PopopxPECSBLECentralError.offerInvalid)
            return
        }
        let request = PopopxPECSPairRequest(offer: offer)
        if let expectedDeviceID, request.deviceID != expectedDeviceID {
            fail(PopopxPECSBLECentralError.offerMismatch)
            return
        }
        publish { $0.offer = request }
        publishPhase(.offerReady)
    }

    // MARK: Teardown

    private func teardownConnection(publishIdle: Bool) {
        connectTimeoutItem?.cancel()
        connectTimeoutItem = nil
        offerTimeoutItem?.cancel()
        offerTimeoutItem = nil
        if let session {
            session.onPhaseChange = nil
            session.onTelemetry = nil
            session.cancel()
            self.session = nil
        }
        transport = nil
        finishAuthRead(.failure(PopopxPECSBLECentralError.notConnected))
        if let peripheral, let manager {
            manager.cancelPeripheralConnection(peripheral)
        }
        peripheral = nil
        rxCharacteristic = nil
        txCharacteristic = nil
        offerCharacteristic = nil
        authorizationCharacteristic = nil
        crlCharacteristic = nil
        expectedDeviceID = nil
        pendingConnect = nil
        publish { $0.offer = nil }
        publish { $0.connectedPeripheralID = nil }
        publish { $0.connectedName = nil }
        if publishIdle {
            publishPhase(.idle)
        }
    }

    private func fail(_ error: PopopxPECSBLECentralError) {
        if let session {
            session.onPhaseChange = nil
            session.onTelemetry = nil
            session.cancel()
            self.session = nil
        }
        transport = nil
        finishAuthRead(.failure(PopopxPECSBLECentralError.notConnected))
        publishPhase(.failed(error.errorDescription ?? "Bluetooth error"))
        if let peripheral, let manager {
            manager.cancelPeripheralConnection(peripheral)
        }
    }

    private func describe(_ state: CBManagerState) -> String {
        switch state {
        case .poweredOff:
            return NSLocalizedString("Bluetooth is turned off.", comment: "PECS BLE: powered off")
        case .unauthorized:
            return NSLocalizedString("Bluetooth permission is not granted.", comment: "PECS BLE: unauthorized")
        case .unsupported:
            return NSLocalizedString("This device does not support Bluetooth.", comment: "PECS BLE: unsupported")
        case .resetting:
            return NSLocalizedString("Bluetooth is restarting.", comment: "PECS BLE: resetting")
        default:
            return NSLocalizedString("Bluetooth is not ready yet.", comment: "PECS BLE: unknown state")
        }
    }

    // MARK: Publishing helpers

    private func publishPhase(_ phase: Phase) {
        phaseStorage = phase
        DispatchQueue.main.async { [weak self] in
            self?.phase = phase
        }
    }

    private func publish(_ mutate: @escaping (PopopxPECSBLECentral) -> Void) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            mutate(self)
        }
    }
}

// MARK: - CBCentralManagerDelegate

extension PopopxPECSBLECentral: CBCentralManagerDelegate {
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        switch central.state {
        case .poweredOn:
            publishPhase(.idle)
            if scanWanted {
                runScan(central)
            }
        default:
            scanWanted = false
            publishPhase(.unavailable(describe(central.state)))
        }
    }

    func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        let name = (advertisementData[CBAdvertisementDataLocalNameKey] as? String)
            ?? peripheral.name
            ?? NSLocalizedString("Unnamed device", comment: "PECS BLE: unnamed peripheral")
        if let pending = pendingConnect, pending.identifier == peripheral.identifier {
            pendingConnect = nil
            scanWanted = false
            scanFilter = nil
            if central.isScanning { central.stopScan() }
            connectName = pending.name
            attachAndConnect(peripheral, name: pending.name)
            return
        }
        if let scanFilter, scanFilter != peripheral.identifier {
            return
        }
        seenDiscoveries[peripheral.identifier] = Discovery(
            id: peripheral.identifier,
            name: name,
            rssi: RSSI.intValue
        )
        let sorted = seenDiscoveries.values.sorted { lhs, rhs in
            lhs.name.localizedCaseInsensitiveCompare(rhs.name) == .orderedAscending
        }
        publish { $0.discoveries = sorted }
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        connectTimeoutItem?.cancel()
        connectTimeoutItem = nil
        peripheral.delegate = self
        publish { $0.connectedPeripheralID = peripheral.identifier }
        let displayName = connectName.isEmpty ? peripheral.name : connectName
        publish { $0.connectedName = displayName }
        publishPhase(.readingOffer(name: connectName))
        armOfferTimeout()
        peripheral.discoverServices([PopopxPECSBluetooth.serviceUUID])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        connectTimeoutItem?.cancel()
        connectTimeoutItem = nil
        self.peripheral = nil
        let message = error?.localizedDescription
            ?? NSLocalizedString("Could not connect to the device.", comment: "PECS BLE: connect failed")
        publishPhase(.failed(message))
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        if let current = self.peripheral, current !== peripheral {
            return
        }
        if let session {
            session.onPhaseChange = nil
            session.onTelemetry = nil
            session.cancel()
            self.session = nil
        }
        transport = nil
        finishAuthRead(.failure(PopopxPECSBLECentralError.notConnected))
        self.peripheral = nil
        rxCharacteristic = nil
        txCharacteristic = nil
        offerCharacteristic = nil
        authorizationCharacteristic = nil
        crlCharacteristic = nil
        publish { $0.connectedPeripheralID = nil }
        publish { $0.connectedName = nil }
        if case .failed = phaseStorage {
            return
        }
        if let error {
            publishPhase(.failed(error.localizedDescription))
        } else {
            publishPhase(.idle)
        }
    }
}

// MARK: - CBPeripheralDelegate

extension PopopxPECSBLECentral: CBPeripheralDelegate {
    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard error == nil else {
            fail(PopopxPECSBLECentralError.serviceMissing)
            return
        }
        guard let service = peripheral.services?.first(where: { $0.uuid == PopopxPECSBluetooth.serviceUUID }) else {
            fail(PopopxPECSBLECentralError.serviceMissing)
            return
        }
        peripheral.discoverCharacteristics(
            [
                PopopxPECSBluetooth.rxUUID,
                PopopxPECSBluetooth.txUUID,
                PopopxPECSBluetooth.offerUUID,
                PopopxPECSBluetooth.authorizationUUID,
                PopopxPECSBluetooth.crlUUID
            ],
            for: service
        )
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard error == nil else {
            fail(PopopxPECSBLECentralError.characteristicMissing)
            return
        }
        for characteristic in service.characteristics ?? [] {
            switch characteristic.uuid {
            case PopopxPECSBluetooth.rxUUID: rxCharacteristic = characteristic
            case PopopxPECSBluetooth.txUUID: txCharacteristic = characteristic
            case PopopxPECSBluetooth.offerUUID: offerCharacteristic = characteristic
            case PopopxPECSBluetooth.authorizationUUID: authorizationCharacteristic = characteristic
            case PopopxPECSBluetooth.crlUUID: crlCharacteristic = characteristic
            default: break
            }
        }
        guard rxCharacteristic != nil, let tx = txCharacteristic, let offer = offerCharacteristic,
              authorizationCharacteristic != nil, crlCharacteristic != nil else {
            fail(PopopxPECSBLECentralError.characteristicMissing)
            return
        }
        peripheral.setNotifyValue(true, for: tx)
        peripheral.readValue(for: offer)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard characteristic.uuid == PopopxPECSBluetooth.txUUID else { return }
        if error != nil || !characteristic.isNotifying {
            fail(PopopxPECSBLECentralError.characteristicMissing)
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        if characteristic.uuid == PopopxPECSBluetooth.authorizationUUID {
            if let error {
                finishAuthRead(.failure(error))
            } else if let data = characteristic.value, let status = PopopxPECSAuthStatus.decode(data) {
                finishAuthRead(.success(status))
            } else {
                finishAuthRead(.failure(PopopxPECSBLECentralError.authStatusInvalid))
            }
            return
        }
        guard error == nil, let data = characteristic.value else { return }
        switch characteristic.uuid {
        case PopopxPECSBluetooth.offerUUID:
            handleOffer(data)
        case PopopxPECSBluetooth.txUUID:
            session?.receive(data)
        default:
            break
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        transport?.resolve(error: error)
    }
}
