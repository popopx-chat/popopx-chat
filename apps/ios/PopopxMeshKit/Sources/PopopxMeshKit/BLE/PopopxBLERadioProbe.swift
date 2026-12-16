import Foundation

/// Whether a mesh that is supposed to be running should go and ask the radio what it actually is.
///
/// CoreBluetooth reports a manager's state on *change*, and `PopopxBLETransport.shutDown()` detaches
/// both delegates from inside its own queue — the one point Apple guarantees no further callback will
/// arrive. A transport stopped and started again while the radio was off therefore re-attaches nothing
/// until `begin()` runs, and `begin()` returns early when it was already running; the cached role
/// states then keep whatever `.poweredOff` said last even though `manager.state` has been
/// `.poweredOn` for minutes. The phone sits on 「蓝牙已关闭」 with Bluetooth switched on in Settings.
///
/// `CBManager.state` is a live property, so the repair is to read it again rather than wait. The rules
/// are here, out of the transport, because the manager objects cannot be constructed in a test — and
/// the combined-state rule lives here too so the two cannot disagree about what "usable" means.
public enum PopopxBLERadioProbe {
    /// How long to wait between two rebuilds of the same role. A phone whose Bluetooth really is off
    /// answers a fresh manager with `.unknown` too, and without a bound the repair would allocate a
    /// CoreBluetooth manager on every maintenance tick.
    public static let defaultRebuildCooldown: TimeInterval = 60

    public struct Reading: Equatable, Sendable {
        /// True between a `start()` and a `stop()` that both reached the transport's queue.
        public var wantsToRun: Bool
        /// Whether both managers still point their callbacks at the transport.
        public var delegatesAttached: Bool
        /// Each role's live state, nil when that manager does not exist.
        public var central: PopopxBluetoothState?
        public var peripheral: PopopxBluetoothState?
        /// The last state published to the mesh.
        public var reported: PopopxBluetoothState
        public var now: Date
        public var lastCentralRebuild: Date?
        public var lastPeripheralRebuild: Date?
        public var rebuildCooldown: TimeInterval

        public init(
            wantsToRun: Bool,
            delegatesAttached: Bool,
            central: PopopxBluetoothState?,
            peripheral: PopopxBluetoothState?,
            reported: PopopxBluetoothState,
            now: Date = .now,
            lastCentralRebuild: Date? = nil,
            lastPeripheralRebuild: Date? = nil,
            rebuildCooldown: TimeInterval = PopopxBLERadioProbe.defaultRebuildCooldown
        ) {
            self.wantsToRun = wantsToRun
            self.delegatesAttached = delegatesAttached
            self.central = central
            self.peripheral = peripheral
            self.reported = reported
            self.now = now
            self.lastCentralRebuild = lastCentralRebuild
            self.lastPeripheralRebuild = lastPeripheralRebuild
            self.rebuildCooldown = rebuildCooldown
        }
    }

    public struct Plan: Equatable, Sendable {
        public var attachDelegates = false
        public var rebuildCentral = false
        public var rebuildPeripheral = false
        /// The state both roles add up to right now.
        public var combined: PopopxBluetoothState = .unknown
        /// Only a change is worth a log line and an event: the mirror and the health monitor both
        /// react to this, and republishing the same value would make "the radio flapped" indistinguishable
        /// from "nobody noticed".
        public var publish = false
        public var bringRadioUp = false
        /// We were told the radio was up and it is not: the links underneath it are gone.
        public var tearRadioDown = false

        public init() {}
    }

    public static func plan(for reading: Reading) -> Plan {
        var plan = Plan()
        // Until the roles say otherwise, the app keeps seeing what it saw last time.
        plan.combined = reading.reported
        // A transport that was told to stop stays stopped: the kill switch owns that decision, and a
        // probe that revived the radio behind it would leave a scanning phone behind an off switch.
        guard reading.wantsToRun else { return plan }
        plan.attachDelegates = !reading.delegatesAttached
        plan.rebuildCentral = needsRebuild(
            state: reading.central,
            last: reading.lastCentralRebuild,
            now: reading.now,
            cooldown: reading.rebuildCooldown
        )
        plan.rebuildPeripheral = needsRebuild(
            state: reading.peripheral,
            last: reading.lastPeripheralRebuild,
            now: reading.now,
            cooldown: reading.rebuildCooldown
        )
        let combined = combined(
            central: reading.central ?? .unknown,
            peripheral: reading.peripheral ?? .unknown
        )
        plan.combined = combined
        plan.publish = combined != reading.reported
        plan.bringRadioUp = combined == .poweredOn
        plan.tearRadioDown = !combined.isUsable && reading.reported.isUsable
        return plan
    }

    /// A manager that has never reported (`nil`, or still `.unknown` long after it was built) is not
    /// going to start again by itself; handing CoreBluetooth a fresh one is what forces the report.
    private static func needsRebuild(
        state: PopopxBluetoothState?,
        last: Date?,
        now: Date,
        cooldown: TimeInterval
    ) -> Bool {
        guard state == nil || state == .unknown else { return false }
        guard let last else { return true }
        return now.timeIntervalSince(last) >= cooldown
    }

    /// Both roles share one radio, so the state the app is shown is the most limiting of the two
    /// managers' — a node that can scan but cannot be dialed is not a mesh member.
    public static func combined(
        central: PopopxBluetoothState,
        peripheral: PopopxBluetoothState
    ) -> PopopxBluetoothState {
        let parts = [central, peripheral]
        if parts.contains(.unauthorized) { return .unauthorized }
        if parts.contains(.poweredOff) { return .poweredOff }
        if parts.contains(.resetting) { return .resetting }
        if parts.contains(.unsupported) { return .unsupported }
        if parts.allSatisfy({ $0 == .poweredOn }) { return .poweredOn }
        return .unknown
    }
}
