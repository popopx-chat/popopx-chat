//
//  PopopxHardwareBLECentral.swift
//  POPOPX (iOS)
//
//  CoreBluetooth central behind the ESP32 hardware node channel: service
//  D3A6F5A1, one characteristic B7C1D4E2 used for both directions. The phone
//  writes raw mesh frames (with response, one frame per write) and receives
//  notifications; the characteristic never supports reads.
//
//  One serial queue owns every CoreBluetooth object and delegate callback.
//  Inbound frames and disconnects are hopped to the main queue in order.
//

import CoreBluetooth
import Foundation
import PopopxMeshKit

enum PopopxHardwareBLEEvent: Equatable, Sendable {
    case frame(Data)
    case disconnected
}

struct PopopxHardwareNearbyPeripheral: Equatable, Sendable {
    let identifier: String
    let name: String?
    let rssi: Int
    let serviceUUIDs: [String]
    let nodeID: String?

    init(
        identifier: String,
        name: String?,
        rssi: Int,
        serviceUUIDs: [String] = [],
        nodeID: String? = nil
    ) {
        self.identifier = identifier
        self.name = name
        self.rssi = rssi
        self.serviceUUIDs = serviceUUIDs
        self.nodeID = nodeID
    }
}

struct PopopxHardwareScanReport: Equatable, Sendable {
    let filteredNonHardwareCount: Int
}

protocol PopopxHardwareBLELink: AnyObject {
    var peripheralIdentifier: String? { get }
    var maximumFrameBytes: Int { get }
    var lastScanReport: PopopxHardwareScanReport? { get }
    var onEvent: ((PopopxHardwareBLEEvent) -> Void)? { get set }
    func connect(preferredPeripheralID: UUID?, timeout: TimeInterval) async throws
    func scanNearby(timeout: TimeInterval) async throws -> [PopopxHardwareNearbyPeripheral]
    func scanNearby(
        timeout: TimeInterval,
        knownPeripheralIdentifiers: Set<String>
    ) async throws -> [PopopxHardwareNearbyPeripheral]
    func writeFrames(_ frames: [Data], timeout: TimeInterval) async throws
    func disconnect()
}

extension PopopxHardwareBLELink {
    var lastScanReport: PopopxHardwareScanReport? { nil }

    func scanNearby(timeout: TimeInterval) async throws -> [PopopxHardwareNearbyPeripheral] {
        []
    }

    func scanNearby(
        timeout: TimeInterval,
        knownPeripheralIdentifiers: Set<String>
    ) async throws -> [PopopxHardwareNearbyPeripheral] {
        try await scanNearby(timeout: timeout)
    }
}

final class PopopxHardwareBLECentralLink: NSObject, PopopxHardwareBLELink, @unchecked Sendable {
    private let queue: DispatchQueue
    private let stateLock = NSLock()
    private var onEventStorage: ((PopopxHardwareBLEEvent) -> Void)?
    private var peripheralIdentifierStorage: String?
    private var maximumFrameBytesStorage = PopopxHardwareNodeProtocol.firmwareMTU

    private var central: CBCentralManager?
    private var peripheral: CBPeripheral?
    private var characteristic: CBCharacteristic?
    private var isReady = false
    private var isScanning = false
    private var isNearbyScanning = false
    private var hasEverConnected = false
    private var connectContinuation: CheckedContinuation<Void, Error>?
    private var connectTimeoutItem: DispatchWorkItem?
    private var connectPreferredPeripheralID: UUID?
    private var nearbyScanContinuation: CheckedContinuation<[PopopxHardwareNearbyPeripheral], Error>?
    private var nearbyScanTimeoutItem: DispatchWorkItem?
    private var nearbyScanSettleItem: DispatchWorkItem?
    private var nearbyScanKnownPeripheralIdentifiers: Set<String> = []
    private var nearbyScanResults: [String: PopopxHardwareNearbyPeripheral] = [:]
    private var nearbyScanFilteredNonHardwareIdentifiers: Set<String> = []
    private var connectScanResults: [String: PopopxHardwareNearbyPeripheral] = [:]
    private var connectScanFilteredNonHardwareIdentifiers: Set<String> = []
    private var lastScanReportStorage: PopopxHardwareScanReport?
    private var connectScanSettleItem: DispatchWorkItem?
    private var discoveredPeripherals: [String: CBPeripheral] = [:]
    private static let hardwareCandidateSettleDelay: TimeInterval = 0.3
    private static let connectCandidateSettleDelay: TimeInterval = 0.5

    private struct PendingWrite {
        let frames: [Data]
        let timeout: TimeInterval
        let continuation: CheckedContinuation<Void, Error>
    }

    private struct ActiveWrite {
        let frames: [Data]
        var nextIndex: Int
        let continuation: CheckedContinuation<Void, Error>
        var timeoutItem: DispatchWorkItem?
    }

    private var writeQueue: [PendingWrite] = []
    private var activeWrite: ActiveWrite?

    init(label: String = "com.popopxchat.hardware.ble") {
        self.queue = DispatchQueue(label: label)
        super.init()
    }

    // MARK: - Link state

    var peripheralIdentifier: String? {
        stateLock.lock()
        defer { stateLock.unlock() }
        return peripheralIdentifierStorage
    }

    var maximumFrameBytes: Int {
        stateLock.lock()
        defer { stateLock.unlock() }
        return maximumFrameBytesStorage
    }

    var lastScanReport: PopopxHardwareScanReport? {
        stateLock.lock()
        defer { stateLock.unlock() }
        return lastScanReportStorage
    }

    var onEvent: ((PopopxHardwareBLEEvent) -> Void)? {
        get {
            stateLock.lock()
            defer { stateLock.unlock() }
            return onEventStorage
        }
        set {
            stateLock.lock()
            onEventStorage = newValue
            stateLock.unlock()
        }
    }

    // MARK: - Connect

    func connect(preferredPeripheralID: UUID?, timeout: TimeInterval) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            queue.async { [weak self] in
                guard let self else {
                    continuation.resume(throwing: PopopxHardwareNodeError.connectionLost)
                    return
                }
                if self.connectContinuation != nil || self.nearbyScanContinuation != nil {
                    continuation.resume(throwing: PopopxHardwareNodeError.busy)
                    return
                }
                if self.isReady, self.peripheral?.state == .connected {
                    continuation.resume()
                    return
                }
                self.manualDisconnect = false
                self.connectPreferredPeripheralID = preferredPeripheralID
                self.connectContinuation = continuation
                self.setLastScanReport(nil)
                self.resetConnectScanSelection()
                self.ensureCentral()
                let work = DispatchWorkItem { [weak self] in
                    guard let self, self.connectContinuation != nil else { return }
                    self.failConnect(PopopxHardwareNodeError.connectTimeout)
                }
                self.connectTimeoutItem = work
                self.queue.asyncAfter(deadline: .now() + max(timeout, 0.1), execute: work)
                if let central = self.central {
                    self.handleCentralState(central.state)
                }
            }
        }
    }

    private var manualDisconnect = false

    func scanNearby(timeout: TimeInterval) async throws -> [PopopxHardwareNearbyPeripheral] {
        try await scanNearby(timeout: timeout, knownPeripheralIdentifiers: [])
    }

    func scanNearby(
        timeout: TimeInterval,
        knownPeripheralIdentifiers: Set<String>
    ) async throws -> [PopopxHardwareNearbyPeripheral] {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<[PopopxHardwareNearbyPeripheral], Error>) in
            queue.async { [weak self] in
                guard let self else {
                    continuation.resume(throwing: PopopxHardwareNodeError.connectionLost)
                    return
                }
                if self.connectContinuation != nil || self.nearbyScanContinuation != nil || self.isReady {
                    continuation.resume(throwing: PopopxHardwareNodeError.busy)
                    return
                }
                self.manualDisconnect = false
                self.nearbyScanResults = [:]
                self.nearbyScanFilteredNonHardwareIdentifiers = []
                self.setLastScanReport(nil)
                self.discoveredPeripherals = [:]
                self.nearbyScanSettleItem?.cancel()
                self.nearbyScanSettleItem = nil
                self.nearbyScanKnownPeripheralIdentifiers = Self.normalizedIdentifiers(
                    knownPeripheralIdentifiers
                )
                self.nearbyScanContinuation = continuation
                self.ensureCentral()
                let work = DispatchWorkItem { [weak self] in
                    self?.finishNearbyScanWithResults()
                }
                self.nearbyScanTimeoutItem = work
                self.queue.asyncAfter(deadline: .now() + max(timeout, 0.1), execute: work)
                if let central = self.central {
                    self.handleCentralState(central.state)
                }
            }
        }
    }

    private func ensureCentral() {
        guard central == nil else { return }
        central = CBCentralManager(
            delegate: self,
            queue: queue,
            options: [CBCentralManagerOptionShowPowerAlertKey: true]
        )
    }

    private func handleCentralState(_ state: CBManagerState) {
        switch state {
        case .poweredOn:
            guard let central else { return }
            if nearbyScanContinuation != nil {
                startNearbyScanIfNeeded(central: central)
                return
            }
            guard connectContinuation != nil,
                  !isScanning,
                  !isNearbyScanning,
                  peripheral == nil
            else { return }
            beginSearch(central: central)
        case .poweredOff:
            failConnect(PopopxHardwareNodeError.bluetoothOff)
            failNearbyScan(PopopxHardwareNodeError.bluetoothOff)
        case .unauthorized:
            failConnect(PopopxHardwareNodeError.bluetoothUnauthorized)
            failNearbyScan(PopopxHardwareNodeError.bluetoothUnauthorized)
        case .unsupported:
            failConnect(PopopxHardwareNodeError.bluetoothUnsupported)
            failNearbyScan(PopopxHardwareNodeError.bluetoothUnsupported)
        case .unknown, .resetting:
            break
        @unknown default:
            break
        }
    }

    private func startNearbyScanIfNeeded(central: CBCentralManager) {
        guard nearbyScanContinuation != nil, !isNearbyScanning, !isReady else { return }
        isNearbyScanning = true
        central.scanForPeripherals(
            withServices: nil,
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: true]
        )
    }

    private func finishNearbyScanWithResults() {
        guard let continuation = nearbyScanContinuation else { return }
        nearbyScanTimeoutItem?.cancel()
        nearbyScanTimeoutItem = nil
        nearbyScanSettleItem?.cancel()
        nearbyScanSettleItem = nil
        let filteredCount = nearbyScanFilteredNonHardwareIdentifiers.count
        nearbyScanFilteredNonHardwareIdentifiers = []
        nearbyScanKnownPeripheralIdentifiers = []
        stopNearbyScanIfNeeded()
        nearbyScanContinuation = nil
        let results = nearbyScanResults.values.sorted { lhs, rhs in
            if lhs.rssi != rhs.rssi { return lhs.rssi > rhs.rssi }
            return lhs.identifier < rhs.identifier
        }
        nearbyScanResults = [:]
        setLastScanReport(PopopxHardwareScanReport(filteredNonHardwareCount: filteredCount))
        continuation.resume(returning: results)
    }

    private func failNearbyScan(_ error: PopopxHardwareNodeError) {
        guard let continuation = nearbyScanContinuation else { return }
        nearbyScanTimeoutItem?.cancel()
        nearbyScanTimeoutItem = nil
        nearbyScanSettleItem?.cancel()
        nearbyScanSettleItem = nil
        let filteredCount = nearbyScanFilteredNonHardwareIdentifiers.count
        nearbyScanFilteredNonHardwareIdentifiers = []
        nearbyScanKnownPeripheralIdentifiers = []
        stopNearbyScanIfNeeded()
        nearbyScanContinuation = nil
        nearbyScanResults = [:]
        setLastScanReport(PopopxHardwareScanReport(filteredNonHardwareCount: filteredCount))
        continuation.resume(throwing: error)
    }

    private func setLastScanReport(_ report: PopopxHardwareScanReport?) {
        stateLock.lock()
        lastScanReportStorage = report
        stateLock.unlock()
    }

    private func scheduleNearbyScanSettleIfNeeded() {
        guard nearbyScanContinuation != nil, nearbyScanSettleItem == nil else { return }
        let work = DispatchWorkItem { [weak self] in
            self?.finishNearbyScanWithResults()
        }
        nearbyScanSettleItem = work
        queue.asyncAfter(
            deadline: .now() + Self.hardwareCandidateSettleDelay,
            execute: work
        )
    }

    private static func normalizedIdentifiers(_ identifiers: Set<String>) -> Set<String> {
        Set(
            identifiers
                .map { $0.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() }
                .filter { !$0.isEmpty }
        )
    }

    private func stopNearbyScanIfNeeded() {
        guard isNearbyScanning else { return }
        isNearbyScanning = false
        central?.stopScan()
    }

    private func beginSearch(central: CBCentralManager) {
        if let preferred = connectPreferredPeripheralID {
            if let discovered = discoveredPeripherals[preferred.uuidString] {
                connectPeripheral(discovered)
                return
            }
            let found = central.retrievePeripherals(withIdentifiers: [preferred])
            if let target = found.first {
                discoveredPeripherals[preferred.uuidString] = target
                connectPeripheral(target)
                return
            }
        }
        resetConnectScanSelection(clearFiltered: false)
        isScanning = true
        central.scanForPeripherals(
            withServices: nil,
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: true]
        )
    }

    private func resetConnectScanSelection(clearFiltered: Bool = true) {
        connectScanSettleItem?.cancel()
        connectScanSettleItem = nil
        connectScanResults = [:]
        if clearFiltered {
            connectScanFilteredNonHardwareIdentifiers = []
        }
    }

    private func scheduleConnectScanSettleIfNeeded() {
        guard connectContinuation != nil, peripheral == nil, connectScanSettleItem == nil else { return }
        let work = DispatchWorkItem { [weak self] in
            self?.finishConnectScanSelection()
        }
        connectScanSettleItem = work
        queue.asyncAfter(deadline: .now() + Self.connectCandidateSettleDelay, execute: work)
    }

    private func finishConnectScanSelection() {
        connectScanSettleItem?.cancel()
        connectScanSettleItem = nil
        guard connectContinuation != nil, peripheral == nil else { return }
        let ordered = Self.orderConnectCandidates(
            Array(connectScanResults.values),
            preferredPeripheralID: connectPreferredPeripheralID
        )
        guard let best = ordered.first,
              let target = discoveredPeripherals[best.identifier]
        else { return }
        connectPeripheral(target)
    }

    static func orderConnectCandidates(
        _ candidates: [PopopxHardwareNearbyPeripheral],
        preferredPeripheralID: UUID?
    ) -> [PopopxHardwareNearbyPeripheral] {
        let preferred = preferredPeripheralID?.uuidString.lowercased() ?? ""
        return candidates.sorted { lhs, rhs in
            let lhsPreferred = !preferred.isEmpty && lhs.identifier.lowercased() == preferred
            let rhsPreferred = !preferred.isEmpty && rhs.identifier.lowercased() == preferred
            if lhsPreferred != rhsPreferred { return lhsPreferred }
            let lhsRelay = isFullRelayName(lhs.name)
            let rhsRelay = isFullRelayName(rhs.name)
            if lhsRelay != rhsRelay { return lhsRelay }
            if lhs.rssi != rhs.rssi { return lhs.rssi > rhs.rssi }
            return lhs.identifier.lowercased() < rhs.identifier.lowercased()
        }
    }

    private static func isFullRelayName(_ name: String?) -> Bool {
        guard let trimmed = name?.trimmingCharacters(in: .whitespacesAndNewlines),
              !trimmed.isEmpty
        else { return false }
        return trimmed.caseInsensitiveCompare(PopopxHardwareNodeProtocol.peripheralName) == .orderedSame
    }

    private static func mergedHardwareName(
        reported: String?,
        previous: String?
    ) -> String? {
        if isFullRelayName(reported) { return reported }
        if isFullRelayName(previous) { return previous }
        return reported ?? previous
    }

    private func connectPeripheral(_ target: CBPeripheral) {
        stopScanIfNeeded()
        resetConnectScanSelection(clearFiltered: false)
        if nearbyScanContinuation != nil {
            failNearbyScan(PopopxHardwareNodeError.cancelled)
        }
        discoveredPeripherals[target.identifier.uuidString] = target
        peripheral = target
        target.delegate = self
        central?.connect(target, options: nil)
    }

    private func stopScanIfNeeded() {
        guard isScanning else { return }
        isScanning = false
        central?.stopScan()
    }

    private func failConnect(_ error: PopopxHardwareNodeError) {
        let filteredCount = connectScanFilteredNonHardwareIdentifiers.count
        stopScanIfNeeded()
        resetConnectScanSelection()
        setLastScanReport(PopopxHardwareScanReport(filteredNonHardwareCount: filteredCount))
        connectTimeoutItem?.cancel()
        connectTimeoutItem = nil
        let continuation = connectContinuation
        connectContinuation = nil
        connectPreferredPeripheralID = nil
        let pendingPeripheral = peripheral
        peripheral = nil
        characteristic = nil
        isReady = false
        hasEverConnected = false
        if let pendingPeripheral {
            pendingPeripheral.delegate = nil
            central?.cancelPeripheralConnection(pendingPeripheral)
        }
        continuation?.resume(throwing: error)
    }

    private func finishConnectIfReady(_ peripheral: CBPeripheral, _ characteristic: CBCharacteristic) {
        let filteredCount = connectScanFilteredNonHardwareIdentifiers.count
        resetConnectScanSelection()
        setLastScanReport(PopopxHardwareScanReport(filteredNonHardwareCount: filteredCount))
        let negotiated = min(
            max(
                peripheral.maximumWriteValueLength(for: .withResponse),
                PopopxHardwareNodeProtocol.minATTFrameBytes
            ),
            2048
        )
        stateLock.lock()
        maximumFrameBytesStorage = negotiated
        peripheralIdentifierStorage = peripheral.identifier.uuidString
        stateLock.unlock()
        isReady = true
        hasEverConnected = true
        connectTimeoutItem?.cancel()
        connectTimeoutItem = nil
        let continuation = connectContinuation
        connectContinuation = nil
        connectPreferredPeripheralID = nil
        continuation?.resume()
        startNextWriteIfNeeded()
    }

    // MARK: - Write

    func writeFrames(_ frames: [Data], timeout: TimeInterval) async throws {
        guard !frames.isEmpty else { return }
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            queue.async { [weak self] in
                guard let self else {
                    continuation.resume(throwing: PopopxHardwareNodeError.connectionLost)
                    return
                }
                guard self.isReady,
                      let peripheral = self.peripheral,
                      self.characteristic != nil,
                      peripheral.state == .connected
                else {
                    continuation.resume(throwing: PopopxHardwareNodeError.connectionLost)
                    return
                }
                let limit = self.maximumFrameBytes
                for frame in frames {
                    guard !frame.isEmpty, frame.count <= limit else {
                        continuation.resume(throwing: PopopxHardwareNodeError.payloadTooLarge)
                        return
                    }
                }
                self.writeQueue.append(
                    PendingWrite(frames: frames, timeout: timeout, continuation: continuation)
                )
                self.startNextWriteIfNeeded()
            }
        }
    }

    private func startNextWriteIfNeeded() {
        guard activeWrite == nil, !writeQueue.isEmpty else { return }
        let next = writeQueue.removeFirst()
        var active = ActiveWrite(
            frames: next.frames,
            nextIndex: 0,
            continuation: next.continuation,
            timeoutItem: nil
        )
        let item = DispatchWorkItem { [weak self] in
            self?.handleWriteTimeout()
        }
        active.timeoutItem = item
        activeWrite = active
        queue.asyncAfter(deadline: .now() + max(next.timeout, 0.1), execute: item)
        sendNextActiveFrame()
    }

    private func sendNextActiveFrame() {
        guard let active = activeWrite,
              let peripheral,
              let characteristic,
              isReady
        else {
            failActiveWrite(PopopxHardwareNodeError.connectionLost)
            return
        }
        let frame = active.frames[active.nextIndex]
        peripheral.writeValue(frame, for: characteristic, type: .withResponse)
    }

    private func failActiveWrite(_ error: PopopxHardwareNodeError) {
        guard let active = activeWrite else { return }
        active.timeoutItem?.cancel()
        activeWrite = nil
        active.continuation.resume(throwing: error)
        startNextWriteIfNeeded()
    }

    private func failQueuedWrites(_ error: PopopxHardwareNodeError) {
        let queued = writeQueue
        writeQueue.removeAll()
        for pending in queued {
            pending.continuation.resume(throwing: error)
        }
    }

    private func failAllWrites(_ error: PopopxHardwareNodeError) {
        if let active = activeWrite {
            active.timeoutItem?.cancel()
            activeWrite = nil
            active.continuation.resume(throwing: error)
        }
        failQueuedWrites(error)
    }

    private func handleWriteTimeout() {
        guard let active = activeWrite else { return }
        active.timeoutItem?.cancel()
        activeWrite = nil
        let wasConnected = hasEverConnected
        let pendingPeripheral = peripheral
        stopScanIfNeeded()
        connectTimeoutItem?.cancel()
        connectTimeoutItem = nil
        peripheral = nil
        characteristic = nil
        isReady = false
        hasEverConnected = false
        if let pendingPeripheral {
            pendingPeripheral.delegate = nil
            central?.cancelPeripheralConnection(pendingPeripheral)
        }
        active.continuation.resume(throwing: PopopxHardwareNodeError.timeout)
        failQueuedWrites(PopopxHardwareNodeError.connectionLost)
        if wasConnected {
            emit(.disconnected)
        }
    }

    // MARK: - Disconnect

    func disconnect() {
        queue.async { [weak self] in
            guard let self else { return }
            self.manualDisconnect = true
            self.stopScanIfNeeded()
            self.resetConnectScanSelection()
            self.stopNearbyScanIfNeeded()
            self.nearbyScanTimeoutItem?.cancel()
            self.nearbyScanTimeoutItem = nil
            self.nearbyScanSettleItem?.cancel()
            self.nearbyScanSettleItem = nil
            self.nearbyScanKnownPeripheralIdentifiers = []
            self.nearbyScanFilteredNonHardwareIdentifiers = []
            self.connectScanFilteredNonHardwareIdentifiers = []
            let nearbyCont = self.nearbyScanContinuation
            self.nearbyScanContinuation = nil
            self.nearbyScanResults = [:]
            nearbyCont?.resume(throwing: PopopxHardwareNodeError.cancelled)
            self.connectTimeoutItem?.cancel()
            self.connectTimeoutItem = nil
            let connectCont = self.connectContinuation
            self.connectContinuation = nil
            self.connectPreferredPeripheralID = nil
            let pendingPeripheral = self.peripheral
            self.peripheral = nil
            self.characteristic = nil
            self.isReady = false
            self.hasEverConnected = false
            if let pendingPeripheral {
                pendingPeripheral.delegate = nil
                self.central?.cancelPeripheralConnection(pendingPeripheral)
            }
            self.manualDisconnect = false
            connectCont?.resume(throwing: PopopxHardwareNodeError.cancelled)
            self.failAllWrites(PopopxHardwareNodeError.cancelled)
        }
    }

    private func handleUnexpectedDisconnect(_ peripheral: CBPeripheral) {
        guard self.peripheral === peripheral else { return }
        stopScanIfNeeded()
        resetConnectScanSelection()
        connectTimeoutItem?.cancel()
        connectTimeoutItem = nil
        let shouldEmit = hasEverConnected && !manualDisconnect
        self.peripheral = nil
        characteristic = nil
        isReady = false
        hasEverConnected = false
        manualDisconnect = false
        let connectCont = connectContinuation
        connectContinuation = nil
        connectPreferredPeripheralID = nil
        connectCont?.resume(throwing: PopopxHardwareNodeError.connectionLost)
        failAllWrites(PopopxHardwareNodeError.connectionLost)
        if shouldEmit {
            emit(.disconnected)
        }
    }

    private func emit(_ event: PopopxHardwareBLEEvent) {
        stateLock.lock()
        let handler = onEventStorage
        stateLock.unlock()
        guard let handler else { return }
        DispatchQueue.main.async {
            handler(event)
        }
    }
}

// MARK: - CBCentralManagerDelegate

extension PopopxHardwareBLECentralLink: CBCentralManagerDelegate {
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        handleCentralState(central.state)
    }

    func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        let advertised = advertisementData[CBAdvertisementDataLocalNameKey] as? String
        let reportedName = advertised ?? peripheral.name
        let services = (advertisementData[CBAdvertisementDataServiceUUIDsKey] as? [CBUUID]) ?? []
        let serviceUUIDs = services.map(\.uuidString)
        let identifier = peripheral.identifier.uuidString
        let rssi = RSSI.intValue

        let normalizedIdentifier = identifier
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()

        if nearbyScanContinuation != nil, connectContinuation == nil, !isReady {
            let previous = nearbyScanResults[identifier]
            let candidateName = reportedName ?? previous?.name
            let candidateServices = serviceUUIDs.isEmpty
                ? (previous?.serviceUUIDs ?? [])
                : serviceUUIDs
            let candidateRSSI = max(rssi, previous?.rssi ?? rssi)
            guard Self.matchesHardwareAdvertisement(
                identifier: identifier,
                name: candidateName,
                serviceUUIDs: candidateServices,
                knownPeripheralIdentifiers: nearbyScanKnownPeripheralIdentifiers
            ) else {
                if !nearbyScanKnownPeripheralIdentifiers.contains(normalizedIdentifier) {
                    nearbyScanFilteredNonHardwareIdentifiers.insert(normalizedIdentifier)
                }
                return
            }
            nearbyScanFilteredNonHardwareIdentifiers.remove(normalizedIdentifier)
            discoveredPeripherals[identifier] = peripheral
            nearbyScanResults[identifier] = PopopxHardwareNearbyPeripheral(
                identifier: identifier,
                name: candidateName,
                rssi: candidateRSSI,
                serviceUUIDs: candidateServices,
                nodeID: previous?.nodeID
            )
            scheduleNearbyScanSettleIfNeeded()
            return
        }

        guard connectContinuation != nil, !isReady, self.peripheral == nil else { return }
        let known = connectPreferredPeripheralID.map { Set([$0.uuidString]) } ?? []
        let previous = connectScanResults[identifier]
        let candidateName = Self.mergedHardwareName(
            reported: reportedName,
            previous: previous?.name
        )
        let candidateServices = serviceUUIDs.isEmpty
            ? (previous?.serviceUUIDs ?? [])
            : serviceUUIDs
        let candidateRSSI = max(rssi, previous?.rssi ?? rssi)
        guard Self.matchesHardwareAdvertisement(
            identifier: identifier,
            name: candidateName,
            serviceUUIDs: candidateServices,
            knownPeripheralIdentifiers: known
        ) else {
            let normalizedPreferred = connectPreferredPeripheralID?.uuidString.lowercased()
            if normalizedPreferred != normalizedIdentifier {
                connectScanFilteredNonHardwareIdentifiers.insert(normalizedIdentifier)
            }
            return
        }
        connectScanFilteredNonHardwareIdentifiers.remove(normalizedIdentifier)
        discoveredPeripherals[identifier] = peripheral
        connectScanResults[identifier] = PopopxHardwareNearbyPeripheral(
            identifier: identifier,
            name: candidateName,
            rssi: candidateRSSI,
            serviceUUIDs: candidateServices,
            nodeID: previous?.nodeID
        )
        if let preferred = connectPreferredPeripheralID,
           identifier.caseInsensitiveCompare(preferred.uuidString) == .orderedSame {
            connectPeripheral(peripheral)
            return
        }
        scheduleConnectScanSettleIfNeeded()
    }

    static func matchesHardwareAdvertisement(
        identifier: String,
        name: String?,
        serviceUUIDs: [String],
        knownPeripheralIdentifiers: Set<String>
    ) -> Bool {
        let trimmedIdentifier = identifier.trimmingCharacters(in: .whitespacesAndNewlines)
        let known = !trimmedIdentifier.isEmpty && knownPeripheralIdentifiers.contains {
            let trimmed = $0.trimmingCharacters(in: .whitespacesAndNewlines)
            return !trimmed.isEmpty
                && trimmed.caseInsensitiveCompare(trimmedIdentifier) == .orderedSame
        }
        guard PopopxHardwareNodeProtocol.isHardwareName(name) || known else { return false }
        let normalizedServices = serviceUUIDs
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
        if normalizedServices.isEmpty { return true }
        return normalizedServices.contains {
            $0.caseInsensitiveCompare(PopopxHardwareNodeProtocol.serviceUUID) == .orderedSame
        }
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        guard self.peripheral === peripheral else {
            central.cancelPeripheralConnection(peripheral)
            return
        }
        peripheral.delegate = self
        peripheral.discoverServices([CBUUID(string: PopopxHardwareNodeProtocol.serviceUUID)])
    }

    func centralManager(
        _ central: CBCentralManager,
        didFailToConnect peripheral: CBPeripheral,
        error: Error?
    ) {
        guard self.peripheral === peripheral else { return }
        failConnect(PopopxHardwareNodeError.notFound)
    }

    func centralManager(
        _ central: CBCentralManager,
        didDisconnectPeripheral peripheral: CBPeripheral,
        error: Error?
    ) {
        handleUnexpectedDisconnect(peripheral)
    }
}

// MARK: - CBPeripheralDelegate

extension PopopxHardwareBLECentralLink: CBPeripheralDelegate {
    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard self.peripheral === peripheral else { return }
        guard error == nil,
              let service = peripheral.services?.first(where: {
                  $0.uuid == CBUUID(string: PopopxHardwareNodeProtocol.serviceUUID)
              })
        else {
            failConnect(PopopxHardwareNodeError.serviceMissing)
            return
        }
        peripheral.discoverCharacteristics(
            [CBUUID(string: PopopxHardwareNodeProtocol.characteristicUUID)],
            for: service
        )
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didDiscoverCharacteristicsFor service: CBService,
        error: Error?
    ) {
        guard self.peripheral === peripheral else { return }
        guard error == nil,
              let found = service.characteristics?.first(where: {
                  $0.uuid == CBUUID(string: PopopxHardwareNodeProtocol.characteristicUUID)
              })
        else {
            failConnect(PopopxHardwareNodeError.characteristicMissing)
            return
        }
        characteristic = found
        peripheral.setNotifyValue(true, for: found)
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateNotificationStateFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        guard self.peripheral === peripheral, self.characteristic === characteristic else { return }
        if error != nil || !characteristic.isNotifying {
            failConnect(error == nil
                ? PopopxHardwareNodeError.characteristicMissing
                : PopopxHardwareNodeError.connectionLost)
            return
        }
        guard connectContinuation != nil else { return }
        finishConnectIfReady(peripheral, characteristic)
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didWriteValueFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        guard self.peripheral === peripheral, self.characteristic === characteristic else { return }
        guard let active = activeWrite else { return }
        if error != nil {
            failActiveWrite(PopopxHardwareNodeError.writeFailed)
            return
        }
        let nextIndex = active.nextIndex + 1
        if nextIndex < active.frames.count {
            activeWrite?.nextIndex = nextIndex
            sendNextActiveFrame()
            return
        }
        activeWrite?.timeoutItem?.cancel()
        let continuation = activeWrite?.continuation
        activeWrite = nil
        continuation?.resume()
        startNextWriteIfNeeded()
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateValueFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        guard self.peripheral === peripheral,
              self.characteristic === characteristic,
              error == nil,
              let value = characteristic.value,
              !value.isEmpty
        else { return }
        emit(.frame(value))
    }
}
