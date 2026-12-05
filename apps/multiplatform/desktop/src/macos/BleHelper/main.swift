import Foundation
import CoreBluetooth

// POPOPX BLE helper for the macOS desktop host.
//
// It owns the radio so the JVM never links CoreBluetooth: it advertises the POPOPX mesh service and
// scans for peers, then reports health as JSON lines on stdout (one object per line). Commands are
// read from stdin: start / stop / quit. Payload relay stays on the SMP mesh; this helper only keeps
// the Bluetooth presence that the Cabin tab reports.

let serviceUUID = CBUUID(string: "D3A6F5A1-2C4E-4B9A-8F7D-1E2C3B4A5960")

func emit(_ fields: [String: Any]) {
    var object = fields
    if object["type"] == nil { object["type"] = "state" }
    object["ts"] = Int(Date().timeIntervalSince1970 * 1000)
    guard
        let data = try? JSONSerialization.data(withJSONObject: object, options: []),
        let line = String(data: data, encoding: .utf8)
    else { return }
    print(line)
    fflush(stdout)
}

final class Helper: NSObject, CBCentralManagerDelegate, CBPeripheralManagerDelegate {
    private var central: CBCentralManager?
    private var peripheral: CBPeripheralManager?
    private var devices = Set<UUID>()
    private var advertising = false

    func begin() {
        central = CBCentralManager(delegate: self, queue: nil,
                                   options: [CBCentralManagerOptionShowPowerAlertKey: false])
        peripheral = CBPeripheralManager(delegate: self, queue: nil,
                                         options: [CBPeripheralManagerOptionShowPowerAlertKey: false])
        emit(["central": centralState, "advertising": false, "devices": 0])
    }

    func advertise() {
        guard let peripheral = peripheral, peripheral.state == .poweredOn else {
            emit(["central": centralState, "advertising": false, "devices": devices.count,
                  "error": "peripheral not powered on"])
            return
        }
        peripheral.startAdvertising([
            CBAdvertisementDataServiceUUIDsKey: [serviceUUID],
            CBAdvertisementDataLocalNameKey: "POPOPX Mac",
        ])
        advertising = true
        emit(["central": centralState, "advertising": true, "devices": devices.count])
    }

    func stopAdvertising() {
        peripheral?.stopAdvertising()
        advertising = false
        emit(["central": centralState, "advertising": false, "devices": devices.count])
    }

    private var centralState: String {
        guard let state = central?.state else { return "unknown" }
        switch state {
        case .poweredOn: return "poweredOn"
        case .poweredOff: return "poweredOff"
        case .unauthorized: return "unauthorized"
        case .unsupported: return "unsupported"
        case .resetting: return "resetting"
        default: return "unknown"
        }
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        if central.state == .poweredOn {
            central.scanForPeripherals(withServices: [serviceUUID], options: nil)
        }
        emit(["central": centralState, "advertising": advertising, "devices": devices.count])
    }

    func centralManager(_ central: CBCentralManager,
                        didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any],
                        rssi RSSI: NSNumber) {
        devices.insert(peripheral.identifier)
        emit(["central": centralState, "advertising": advertising, "devices": devices.count,
              "peer": peripheral.identifier.uuidString, "rssi": RSSI.intValue])
    }

    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        if peripheral.state == .poweredOn {
            advertise()
        } else {
            advertising = false
            emit(["central": centralState, "advertising": false, "devices": devices.count])
        }
    }

    func peripheralManagerDidStartAdvertising(_ peripheral: CBPeripheralManager, error: Error?) {
        if let error = error {
            advertising = false
            emit(["central": centralState, "advertising": false, "devices": devices.count,
                  "error": error.localizedDescription])
        }
    }
}

let helper = Helper()
helper.begin()

DispatchQueue.global().async {
    while let line = readLine(strippingNewline: true) {
        let command = line.trimmingCharacters(in: .whitespaces).lowercased()
        switch command {
        case "start":
            DispatchQueue.main.async { helper.advertise() }
        case "stop":
            DispatchQueue.main.async { helper.stopAdvertising() }
        case "quit":
            exit(0)
        case "":
            break
        default:
            emit(["central": "unknown", "advertising": false, "devices": 0,
                  "error": "unknown command: \(command)"])
        }
    }
    exit(0)
}

RunLoop.main.run()
