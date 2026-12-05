import Foundation
import CoreBluetooth

// POPOPX BLE data-plane helper for the macOS desktop host.
//
// It owns the radio so the JVM never links CoreBluetooth, and it carries the same GATT service the
// iOS app publishes: one characteristic that is notified and written without response, advertised as
// the service UUID alone (no local name — the bytes are what a background scanner can read anyway, and
// a name would tell every passer-by which app is installed on this Mac).
//
// The helper is the radio, not the mesh: frames arrive from and leave to the JVM as base64 inside JSON
// lines. Queueing, MTU accounting, fragment assembly, Noise and routing all live in the Kotlin engine
// (`chat.popopx.common.mesh`), which binds a link from the first packet that arrives on it. What the
// helper must get right is exactly the radio half of `PopopxBLETransport.swift` on iOS: dual role,
// scan duty cycle, connect deadlines, ATT write batching, and the write/notify backpressure signals
// that let the link table above decide when a link may take the next frame.
//
// Protocol — one JSON object per line on stdout (events), on stdin (commands):
//
//   in : {"cmd":"start"|"stop"|"quit"}
//        {"cmd":"send","link":"<uuid>","data":"<base64>"}
//        {"cmd":"connect"|"disconnect","link":"<uuid>"}
//   out: {"ev":"state","state":"poweredOn","central":"...","peripheral":"...","advertising":true,"devices":N}
//        {"ev":"open","link":"<uuid>","central":true,"rssi":-54}
//        {"ev":"writable","link":"<uuid>","budget":244}
//        {"ev":"notWritable","link":"<uuid>"}
//        {"ev":"busy","link":"<uuid>","data":"<base64>"}      // notify refused; the JVM re-queues it
//        {"ev":"close","link":"<uuid>","error":"..."}
//        {"ev":"recv","link":"<uuid>","data":"<base64>"}
//        {"ev":"sendfail","link":"<uuid>","data":"<base64>","error":"..."}
//
// All CoreBluetooth callbacks are delivered on the main queue (`queue: nil`), so every mutation of the
// state below happens there; commands from stdin hop onto it. `emit` is therefore only ever called
// from the main queue, and stdout lines are serialised by that alone.

let serviceUUID = CBUUID(string: "D3A6F5A1-2C4E-4B9A-8F7D-1E2C3B4A5960")
let characteristicUUID = CBUUID(string: "B7C1D4E2-5A6F-4B3C-9D8E-0F1A2B3C4D5E")

// Mirrors `PopopxMeshConfig.swift`. Kept in the helper because these are radio timings — the engine
// never sees a scan cycle or a connect deadline.
let scanOnDuration: TimeInterval = 5
let scanOffDuration: TimeInterval = 10
let connectTimeout: TimeInterval = 8
let maintenanceInterval: TimeInterval = 5
let maxCentralLinks = 6

func emit(_ fields: [String: Any]) {
    guard let data = try? JSONSerialization.data(withJSONObject: fields, options: []),
          let line = String(data: data, encoding: .utf8) else { return }
    print(line)
    fflush(stdout)
}

func stateName(_ state: CBManagerState) -> String {
    switch state {
    case .poweredOn: return "poweredOn"
    case .poweredOff: return "poweredOff"
    case .unauthorized: return "unauthorized"
    case .resetting: return "resetting"
    case .unsupported: return "unsupported"
    default: return "unknown"
    }
}

final class Radio: NSObject, CBCentralManagerDelegate, CBPeripheralManagerDelegate, CBPeripheralDelegate {
    private var centralManager: CBCentralManager!
    private var peripheralManager: CBPeripheralManager!
    private var characteristic: CBMutableCharacteristic?

    /// Peripherals we have seen, for redialling a peer whose bearer dropped.
    private var dialable: [UUID: CBPeripheral] = [:]
    /// Peripherals we dialled and are connected to (central role).
    private var dialed: [UUID: CBPeripheral] = [:]
    /// The writable characteristic of each dialled peer; without it a link is connected but mute.
    private var writeTargets: [UUID: CBCharacteristic] = [:]
    /// Centrals connected to us (peripheral role).
    private var centrals: [UUID: CBCentral] = [:]
    /// Which role each live link is, keyed like the table above.
    private var roles: [UUID: Bool] = [:]
    private var rssiByPeer: [UUID: Int] = [:]

    private var wantsToRun = false
    private var centralState: CBManagerState = .unknown
    private var peripheralState: CBManagerState = .unknown
    private var lastReported = ""

    private var scanTimer: Timer?
    private var maintenanceTimer: Timer?
    private var scanning = false
    private var connectDeadlines: [UUID: DispatchWorkItem] = [:]

    override init() {
        super.init()
        // Built here rather than in `start()`: iOS offers state restoration to a process that hands
        // over the restore identifiers at launch, and a manager allocated off its own delegate queue
        // races the first callbacks it exists to receive.
        centralManager = CBCentralManager(
            delegate: self,
            queue: nil,
            options: [CBCentralManagerOptionShowPowerAlertKey: false]
        )
        peripheralManager = CBPeripheralManager(
            delegate: self,
            queue: nil,
            options: [CBPeripheralManagerOptionShowPowerAlertKey: false]
        )
    }

    // MARK: - Commands

    func start() {
        if wantsToRun { return }
        wantsToRun = true
        reportState(forcing: true)
        if combinedState() == .poweredOn { bringRadioUp() }
    }

    func stop() {
        wantsToRun = false
        teardownRadio()
        reportState(forcing: true)
    }

    /// One frame from the JVM. Central-role links write; peripheral-role links notify. Both paths
    /// report their backpressure the way the iOS transport does, so the Kotlin link table can keep
    /// its per-link queue honest.
    func send(linkID: UUID, data: Data) {
        if let peripheral = dialed[linkID], let target = writeTargets[linkID] {
            peripheral.writeValue(data, for: target, type: .withoutResponse)
            if !peripheral.canSendWriteWithoutResponse {
                emit(["ev": "notWritable", "link": linkID.uuidString])
            }
            return
        }
        if let central = centrals[linkID] {
            guard let characteristic,
                  (characteristic.subscribedCentrals ?? []).contains(where: { $0.identifier == central.identifier }),
                  let peripheralManager else {
                emit(["ev": "sendfail", "link": linkID.uuidString,
                      "data": data.base64EncodedString(), "error": "notSubscribed"])
                return
            }
            if !peripheralManager.updateValue(data, for: characteristic, onSubscribedCentrals: [central]) {
                // A full transmit queue. iOS promises `peripheralManagerIsReady(toUpdateSubscribers:)`
                // afterwards, so the frame goes back to the JVM's queue and the gate stays shut
                // until that callback.
                emit(["ev": "busy", "link": linkID.uuidString, "data": data.base64EncodedString()])
            }
            return
        }
        emit(["ev": "sendfail", "link": linkID.uuidString,
              "data": data.base64EncodedString(), "error": "linkNotFound"])
    }

    func connect(linkID: UUID) {
        guard wantsToRun, centralState == .poweredOn else {
            emit(["ev": "close", "link": linkID.uuidString, "error": "radioOff"])
            return
        }
        if dialed[linkID] != nil, writeTargets[linkID] != nil {
            emit(["ev": "writable", "link": linkID.uuidString, "budget": writeBudget(linkID) ?? 20])
            return
        }
        guard let peripheral = dialed[linkID] ?? dialable[linkID] else {
            emit(["ev": "close", "link": linkID.uuidString, "error": "unknownPeripheral"])
            return
        }
        if dialed[linkID] != nil {
            // Connected but mute (restored link): rediscover instead of dialling again.
            peripheral.delegate = self
            peripheral.discoverServices([serviceUUID])
            return
        }
        _ = beginDial(peripheral)
    }

    func disconnect(linkID: UUID) {
        if let peripheral = dialed[linkID], peripheral.state == .connected {
            // `didDisconnectPeripheral` closes the link; doing it here too would report a close for a
            // bearer the radio has not released yet.
            centralManager.cancelPeripheralConnection(peripheral)
            return
        }
        closeLink(linkID, error: nil)
    }

    // MARK: - Radio lifecycle

    private var combinedStateValue: CBManagerState {
        let parts = [centralState, peripheralState]
        if parts.contains(.unauthorized) { return .unauthorized }
        if parts.contains(.poweredOff) { return .poweredOff }
        if parts.contains(.resetting) { return .resetting }
        if parts.contains(.unsupported) { return .unsupported }
        if parts.allSatisfy({ $0 == .poweredOn }) { return .poweredOn }
        return .unknown
    }

    private func combinedState() -> CBManagerState { combinedStateValue }

    private func reportState(forcing: Bool = false) {
        let name = stateName(combinedStateValue)
        guard forcing || name != lastReported else { return }
        lastReported = name
        emit([
            "ev": "state",
            "state": name,
            "central": stateName(centralState),
            "peripheral": stateName(peripheralState),
            "advertising": peripheralManager?.isAdvertising ?? false,
            "devices": Set(dialable.keys).union(roles.keys).count,
        ])
    }

    private func bringRadioUp() {
        startScanCycle()
        publishOurService()
        startMaintenance()
    }

    /// Either manager can be the one that finally reports `.poweredOn`, and `start()` may have run
    /// while only the other one had. Every `.poweredOn` re-arms the radio as a whole; each step is
    /// guarded on its own role and idempotent.
    private func resumeRadioIfReady() {
        guard wantsToRun, combinedStateValue == .poweredOn else { return }
        bringRadioUp()
    }

    private func teardownRadio() {
        scanTimer?.invalidate(); scanTimer = nil
        maintenanceTimer?.invalidate(); maintenanceTimer = nil
        scanning = false
        if centralState == .poweredOn {
            centralManager.stopScan()
            for peripheral in dialed.values { centralManager.cancelPeripheralConnection(peripheral) }
        }
        if peripheralState == .poweredOn {
            peripheralManager.stopAdvertising()
        }
        for id in Array(roles.keys) { closeLink(id, error: "stopped") }
        dialed.removeAll()
        writeTargets.removeAll()
        dialable.removeAll()
        centrals.removeAll()
        roles.removeAll()
        rssiByPeer.removeAll()
        characteristic = nil
    }

    /// A radio that went down below powered-off took our links with it and rejects commands about
    /// them. Tear down locally only, and let `.poweredOn` rebuild what is still wanted.
    private func handleRadioDown() {
        scanTimer?.invalidate(); scanTimer = nil
        maintenanceTimer?.invalidate(); maintenanceTimer = nil
        scanning = false
        for id in Array(roles.keys) { closeLink(id, error: "radioOff") }
        writeTargets.removeAll()
        centrals.removeAll()
        characteristic = nil
        reportState()
    }

    // MARK: - Scan duty cycle and maintenance

    /// Scan for `scanOnDuration`, rest for `scanOffDuration`. Advertising keeps running through the
    /// rest phase so neighbours dialling us are not the ones paying for it.
    private func startScanCycle() {
        guard wantsToRun, centralState == .poweredOn else { return }
        scanTimer?.invalidate()
        scanning = false
        stepScanDuty()
    }

    private func stepScanDuty() {
        guard wantsToRun, centralState == .poweredOn else { return }
        if scanning {
            centralManager.stopScan()
            scanning = false
            scanTimer = Timer.scheduledTimer(withTimeInterval: scanOffDuration, repeats: false) { [weak self] _ in
                self?.stepScanDuty()
            }
        } else {
            scanning = true
            centralManager.scanForPeripherals(withServices: [serviceUUID], options: nil)
            scanTimer = Timer.scheduledTimer(withTimeInterval: scanOnDuration, repeats: false) { [weak self] _ in
                self?.stepScanDuty()
            }
        }
    }

    /// iOS drops advertising when the app is backgrounded and a scan can be lost across a radio
    /// reset; those are the only failures this side can notice from the outside.
    private func startMaintenance() {
        maintenanceTimer?.invalidate()
        maintenanceTimer = Timer.scheduledTimer(withTimeInterval: maintenanceInterval, repeats: true) { [weak self] _ in
            guard let self, self.wantsToRun else { return }
            if self.centralState == .poweredOn, self.scanTimer == nil { self.startScanCycle() }
            if self.peripheralState == .poweredOn, self.characteristic != nil,
               self.peripheralManager?.isAdvertising == false {
                self.peripheralManager?.startAdvertising(self.advertisementPayload)
            }
        }
    }

    private var advertisementPayload: [String: Any] {
        [CBAdvertisementDataServiceUUIDsKey: [serviceUUID]]
    }

    // MARK: - Peripheral role: the GATT database

    private func publishOurService() {
        guard let peripheralManager, peripheralState == .poweredOn else { return }
        if characteristic != nil {
            if !peripheralManager.isAdvertising { peripheralManager.startAdvertising(advertisementPayload) }
            return
        }
        let mutable = CBMutableCharacteristic(
            type: characteristicUUID,
            // No `.read`: a readable characteristic with a nil value makes iOS ask us for one on
            // every read, and an ATT request we do not answer looks to the peer like a dead link.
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

    // MARK: - Central role: dialling

    @discardableResult
    private func beginDial(_ peripheral: CBPeripheral) -> Bool {
        guard centralState == .poweredOn else { return false }
        let linkID = peripheral.identifier
        dialable[linkID] = peripheral
        roles[linkID] = true
        peripheral.delegate = self
        armConnectDeadline(linkID, to: peripheral)
        if peripheral.state == .connected {
            dialed[linkID] = peripheral
            emit(["ev": "open", "link": linkID.uuidString, "central": true,
                  "rssi": rssiByPeer[linkID] ?? 0])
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

    private func armConnectDeadline(_ linkID: UUID, to peripheral: CBPeripheral) {
        connectDeadlines[linkID]?.cancel()
        let item = DispatchWorkItem { [weak self] in
            guard let self, self.wantsToRun, self.roles[linkID] != nil else { return }
            guard self.writeTargets[linkID] == nil else { return }
            self.centralManager.cancelPeripheralConnection(peripheral)
            self.closeLink(linkID, error: "connectTimeout")
        }
        connectDeadlines[linkID] = item
        DispatchQueue.main.asyncAfter(deadline: .now() + connectTimeout, execute: item)
    }

    private func cancelConnectDeadline(_ linkID: UUID) {
        connectDeadlines[linkID]?.cancel()
        connectDeadlines[linkID] = nil
    }

    private var activeCentralLinks: Int { roles.values.filter { $0 }.count }

    private func writeBudget(_ linkID: UUID) -> Int? {
        if let peripheral = dialed[linkID] {
            let usable = Int(peripheral.maximumWriteValueLength(for: .withoutResponse))
            return usable > 0 ? usable : nil
        }
        if let central = centrals[linkID] {
            let usable = Int(central.maximumUpdateValueLength)
            return usable > 0 ? usable : nil
        }
        return nil
    }

    // MARK: - Link events

    private func closeLink(_ linkID: UUID, error: String?) {
        cancelConnectDeadline(linkID)
        let known = roles.removeValue(forKey: linkID) != nil
        if let peripheral = dialed.removeValue(forKey: linkID) { peripheral.delegate = nil }
        writeTargets[linkID] = nil
        centrals[linkID] = nil
        guard known else { return }
        var fields: [String: Any] = ["ev": "close", "link": linkID.uuidString]
        if let error { fields["error"] = error }
        emit(fields)
    }

    // MARK: - CBCentralManagerDelegate

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        centralState = central.state
        reportState()
        switch central.state {
        case .poweredOn:
            resumeRadioIfReady()
        case .poweredOff, .unauthorized, .resetting, .unsupported:
            if peripheralState != .poweredOn || central.state != .poweredOff {
                handleRadioDown()
            }
        case .unknown:
            break
        @unknown default:
            break
        }
    }

    func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        guard wantsToRun, centralState == .poweredOn else { return }
        guard ((advertisementData[CBAdvertisementDataServiceUUIDsKey] as? [CBUUID]) ?? []).contains(serviceUUID) else { return }
        guard (advertisementData[CBAdvertisementDataIsConnectable] as? NSNumber)?.boolValue ?? true else { return }

        let linkID = peripheral.identifier
        dialable[linkID] = peripheral
        rssiByPeer[linkID] = RSSI.intValue
        if roles[linkID] != nil { return }
        guard activeCentralLinks < maxCentralLinks else { return }
        _ = beginDial(peripheral)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        let linkID = peripheral.identifier
        guard wantsToRun, roles[linkID] == true else {
            central.cancelPeripheralConnection(peripheral)
            return
        }
        dialed[linkID] = peripheral
        dialable[linkID] = peripheral
        peripheral.delegate = self
        emit(["ev": "open", "link": linkID.uuidString, "central": true,
              "rssi": rssiByPeer[linkID] ?? 0])
        // The deadline keeps running: connected is not the same as usable.
        peripheral.discoverServices([serviceUUID])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        closeLink(peripheral.identifier, error: error?.localizedDescription ?? "connectFailed")
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        // Keep the handle: it is the cheapest way to redial this neighbour later.
        dialable[peripheral.identifier] = peripheral
        closeLink(peripheral.identifier, error: error?.localizedDescription)
    }

    // MARK: - CBPeripheralDelegate

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        let linkID = peripheral.identifier
        guard wantsToRun else { return }
        guard error == nil else {
            closeLink(linkID, error: error?.localizedDescription)
            return
        }
        guard let service = peripheral.services?.first(where: { $0.uuid == serviceUUID }) else {
            centralManager.cancelPeripheralConnection(peripheral)
            closeLink(linkID, error: "serviceMissing")
            return
        }
        peripheral.discoverCharacteristics([characteristicUUID], for: service)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        let linkID = peripheral.identifier
        guard wantsToRun else { return }
        guard error == nil else {
            closeLink(linkID, error: error?.localizedDescription)
            return
        }
        guard let target = service.characteristics?.first(where: { $0.uuid == characteristicUUID }) else {
            centralManager.cancelPeripheralConnection(peripheral)
            closeLink(linkID, error: "characteristicMissing")
            return
        }
        writeTargets[linkID] = target
        peripheral.setNotifyValue(true, for: target)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        let linkID = peripheral.identifier
        guard wantsToRun else { return }
        guard error == nil else {
            closeLink(linkID, error: error?.localizedDescription)
            return
        }
        guard characteristic.isNotifying else { return }
        cancelConnectDeadline(linkID)
        var fields: [String: Any] = ["ev": "writable", "link": linkID.uuidString]
        if let budget = writeBudget(linkID) { fields["budget"] = budget }
        emit(fields)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        let linkID = peripheral.identifier
        guard wantsToRun else { return }
        guard error == nil else {
            closeLink(linkID, error: error?.localizedDescription)
            return
        }
        guard characteristic.uuid == characteristicUUID, let value = characteristic.value, !value.isEmpty else { return }
        emit(["ev": "recv", "link": linkID.uuidString, "data": value.base64EncodedString()])
    }

    func peripheralIsReady(toSendWriteWithoutResponse peripheral: CBPeripheral) {
        guard wantsToRun else { return }
        let linkID = peripheral.identifier
        guard roles[linkID] == true else { return }
        var fields: [String: Any] = ["ev": "writable", "link": linkID.uuidString]
        if let budget = writeBudget(linkID) { fields["budget"] = budget }
        emit(fields)
    }

    // MARK: - CBPeripheralManagerDelegate

    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        peripheralState = peripheral.state
        reportState()
        switch peripheral.state {
        case .poweredOn:
            resumeRadioIfReady()
        case .poweredOff, .unauthorized, .resetting, .unsupported:
            if centralState != .poweredOn || peripheral.state != .poweredOff {
                handleRadioDown()
            }
        case .unknown:
            break
        @unknown default:
            break
        }
    }

    func peripheralManagerDidStartAdvertising(_ peripheral: CBPeripheralManager, error: Error?) {
        if let error {
            emit(["ev": "state", "state": stateName(combinedStateValue),
                  "central": stateName(centralState), "peripheral": stateName(peripheralState),
                  "advertising": false, "devices": roles.count, "error": error.localizedDescription])
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        guard wantsToRun else { return }
        if let error {
            emit(["ev": "state", "state": stateName(combinedStateValue),
                  "central": stateName(centralState), "peripheral": stateName(peripheralState),
                  "advertising": false, "devices": roles.count, "error": error.localizedDescription])
            characteristic = nil
            return
        }
        peripheral.startAdvertising(advertisementPayload)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didSubscribeTo characteristic: CBCharacteristic) {
        guard wantsToRun, characteristic.uuid == characteristicUUID else { return }
        registerSubscriber(central)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didUnsubscribeFrom characteristic: CBCharacteristic) {
        guard characteristic.uuid == characteristicUUID else { return }
        closeLink(central.identifier, error: "unsubscribed")
        if wantsToRun, peripheralState == .poweredOn, !peripheral.isAdvertising {
            peripheral.startAdvertising(advertisementPayload)
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        // Answer ATT first: a request left hanging for a few milliseconds is a timeout at the peer,
        // whatever we end up doing with the bytes.
        for request in requests {
            peripheral.respond(to: request, withResult: .success)
        }
        guard wantsToRun, let first = requests.first else { return }
        // A prepared (long) write arrives as one batch of offset chunks that belong to a single ATT
        // payload, so concatenated in offset order they are the frame the peer wrote.
        var value = Data()
        for request in requests.sorted(by: { $0.offset < $1.offset }) {
            if let chunk = request.value { value.append(chunk) }
        }
        guard !value.isEmpty else { return }
        let linkID = first.central.identifier
        if roles[linkID] == nil {
            // A central can write without ever subscribing: a live link we must attribute traffic
            // to, but not a writable one — notifications need a subscription.
            roles[linkID] = false
            centrals[linkID] = first.central
            emit(["ev": "open", "link": linkID.uuidString, "central": false])
        }
        emit(["ev": "recv", "link": linkID.uuidString, "data": value.base64EncodedString()])
    }

    func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        guard wantsToRun else { return }
        // Our one characteristic is shared, so a full queue is reported without naming the central
        // that caused it: open every gate that has a subscription behind it.
        for (linkID, central) in centrals {
            guard let characteristic,
                  (characteristic.subscribedCentrals ?? []).contains(where: { $0.identifier == central.identifier })
            else { continue }
            var fields: [String: Any] = ["ev": "writable", "link": linkID.uuidString]
            if let budget = writeBudget(linkID) { fields["budget"] = budget }
            emit(fields)
        }
    }

    private func registerSubscriber(_ central: CBCentral) {
        let linkID = central.identifier
        if roles[linkID] == nil {
            roles[linkID] = false
            emit(["ev": "open", "link": linkID.uuidString, "central": false])
        }
        centrals[linkID] = central
        var fields: [String: Any] = ["ev": "writable", "link": linkID.uuidString]
        // The per-central notify budget is the ATT MTU this peer negotiated with us, minus the
        // notify header; the Kotlin table adds the three header bytes back.
        if let budget = writeBudget(linkID) { fields["budget"] = budget }
        emit(fields)
    }
}

// MARK: - Process wiring

let radio = Radio()

DispatchQueue.global(qos: .userInitiated).async {
    while let line = readLine(strippingNewline: true) {
        let trimmed = line.trimmingCharacters(in: .whitespaces)
        if trimmed.isEmpty { continue }
        guard let data = trimmed.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let cmd = object["cmd"] as? String
        else { continue }
        let linkID = (object["link"] as? String).flatMap(UUID.init(uuidString:))
        let payload = (object["data"] as? String).flatMap { Data(base64Encoded: $0) }
        DispatchQueue.main.async {
            switch cmd {
            case "start": radio.start()
            case "stop": radio.stop()
            case "quit": exit(0)
            case "send":
                if let linkID, let payload { radio.send(linkID: linkID, data: payload) }
            case "connect":
                if let linkID { radio.connect(linkID: linkID) }
            case "disconnect":
                if let linkID { radio.disconnect(linkID: linkID) }
            default: break
            }
        }
    }
    exit(0)
}

RunLoop.main.run()
