import XCTest
@testable import POPOPX

/// Round I-C3 wire-parity pins at the session seam: the binary type gates on
/// the Auth (5ec50005) and CRL (5ec50006) characteristics, the MTU
/// 23/247/517 matrix against the real C-authored 'PC' / 'PR' artifacts, and
/// the per-device monotonic epoch ledger that fronts `sendCRL`.
final class PopopxPECSProvisioningParityTests: XCTestCase {

    // apps/ios/POPOPX Snapshots/<this file> → repo root → tests/interop
    private static let fixtureRoot = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .appendingPathComponent("tests/interop")

    private func fixture(_ relative: String) throws -> Data {
        try Data(contentsOf: Self.fixtureRoot.appendingPathComponent(relative))
    }

    // MARK: - Binary type gates

    func testGrantCharacteristicCarriesOnlyBinaryCredentials() throws {
        let credential = try fixture("credential/valid.bin")
        XCTAssertEqual(
            try PopopxPECSBLESession.chunks(
                payload: credential, expectation: .grant, mtu: 247
            ),
            [credential]
        )

        // The legacy JSON grant is refused before any slicing.
        let json = Data(#"{"type":"POPOPX_GRANT","pairing_id":"aa","credential":{}}"#.utf8)
        XCTAssertThrowsError(
            try PopopxPECSBLESession.chunks(payload: json, expectation: .grant, mtu: 247)
        ) { error in
            XCTAssertEqual(
                error as? PopopxPECSBLEFraming.FramingError,
                .credentialPayloadInvalid(json.count)
            )
        }

        // A signed-prefix-only fragment (no signature) is not a credential.
        let unsigned = credential.prefix(96)
        XCTAssertThrowsError(
            try PopopxPECSBLESession.chunks(payload: unsigned, expectation: .grant, mtu: 247)
        ) { error in
            XCTAssertEqual(
                error as? PopopxPECSBLEFraming.FramingError,
                .credentialPayloadInvalid(unsigned.count)
            )
        }
    }

    func testCRLCharacteristicCarriesOnlyBinaryLists() throws {
        let list = try fixture("crl/valid.bin")
        XCTAssertEqual(
            try PopopxPECSBLESession.chunks(payload: list, expectation: .crl, mtu: 247),
            [list]
        )

        let json = Data((#"{"type":"POPOPX_CRL","epoch":7,"entries":[]}"#
            + String(repeating: " ", count: 512)).utf8)
        XCTAssertThrowsError(
            try PopopxPECSBLESession.chunks(payload: json, expectation: .crl, mtu: 247)
        ) { error in
            XCTAssertEqual(
                error as? PopopxPECSBLEFraming.FramingError,
                .crlPayloadInvalid(json.count)
            )
        }
    }

    // MARK: - MTU matrix (23 / 247 / 517)

    func testPCFits247And517ButIsRefusedAt23() throws {
        let credential = try fixture("credential/valid.bin")
        XCTAssertEqual(credential.count, 167)
        XCTAssertEqual(
            try PopopxPECSBLESession.chunks(payload: credential, expectation: .grant, mtu: 247),
            [credential]
        )
        XCTAssertEqual(
            try PopopxPECSBLESession.chunks(payload: credential, expectation: .grant, mtu: 517),
            [credential]
        )
        // A 23 MTU negotiates a 20-byte write window; 5ec50005 has no
        // fragmentation, so the credential is refused, never sliced.
        XCTAssertThrowsError(
            try PopopxPECSBLESession.chunks(payload: credential, expectation: .grant, mtu: 23)
        ) { error in
            XCTAssertEqual(
                error as? PopopxPECSBLEFraming.FramingError,
                .payloadTooLarge(credential.count)
            )
        }
    }

    func testPRIsWholeAt247AndFragmentedAt23() throws {
        let list = try fixture("crl/valid.bin")
        XCTAssertEqual(
            try PopopxPECSBLESession.chunks(payload: list, expectation: .crl, mtu: 247),
            [list]
        )

        let frames = try PopopxPECSBLESession.chunks(
            payload: list, expectation: .crl, mtu: 23, crlEpoch: 7, transactionID: 0x21
        )
        XCTAssertGreaterThan(frames.count, 1)
        for frame in frames {
            XCTAssertLessThanOrEqual(frame.count, 20)
        }
        XCTAssertEqual(frames.last, Data([0x45, 0x21]))
    }

    func test517MTUClampsTheWriteWindowTo512() throws {
        // The profile floats MTU 517; the usable write window is capped at
        // 512 by the ATT value limit, so a 760-byte list fragments into
        // frames of at most 512 bytes, one exactly 512.
        let list = try fixture("crl/valid_760.bin")
        let frames = try PopopxPECSBLESession.chunks(
            payload: list, expectation: .crl, mtu: 517, crlEpoch: 9, transactionID: 0x31
        )
        XCTAssertEqual(frames.map(\.count).max(), 512)
        XCTAssertTrue(frames.contains { $0.count == 512 })
        XCTAssertEqual(
            frames.reduce(into: Data()) { acc, frame in
                if frame.first == 0x4B { acc.append(frame.dropFirst(6)) }
            },
            list
        )
        XCTAssertEqual(frames.last, Data([0x45, 0x31]))
    }

    // MARK: - Epoch ledger

    private func scratchDefaults() throws -> UserDefaults {
        let name = "PopopxPECSProvisioningParityTests." + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defaults.removePersistentDomain(forName: name)
        addTeardownBlock { defaults.removePersistentDomain(forName: name) }
        return defaults
    }

    func testEpochLedgerIsMonotonicPerDevice() throws {
        let defaults = try scratchDefaults()
        let device = UUID()
        XCTAssertNil(
            PopopxPECSProvisioningEpochLedger.lastEpoch(for: device, defaults: defaults)
        )

        // No history: any epoch passes and the first delivery is recorded.
        try PopopxPECSProvisioningEpochLedger.guardMonotonic(7, for: device, defaults: defaults)
        PopopxPECSProvisioningEpochLedger.record(7, for: device, defaults: defaults)
        XCTAssertEqual(
            PopopxPECSProvisioningEpochLedger.lastEpoch(for: device, defaults: defaults), 7
        )

        // An equal epoch may be retried verbatim (a failed transfer of the
        // same list is not a regression) …
        try PopopxPECSProvisioningEpochLedger.guardMonotonic(7, for: device, defaults: defaults)

        // … a newer epoch passes and advances …
        try PopopxPECSProvisioningEpochLedger.guardMonotonic(8, for: device, defaults: defaults)
        PopopxPECSProvisioningEpochLedger.record(8, for: device, defaults: defaults)

        // … and a regression is refused before a single write.
        XCTAssertThrowsError(
            try PopopxPECSProvisioningEpochLedger.guardMonotonic(6, for: device, defaults: defaults)
        ) { error in
            XCTAssertEqual(
                error as? PopopxPECSBLEFraming.FramingError,
                .crlEpochRegression(last: 8, attempted: 6)
            )
        }

        // Recording never moves backwards.
        PopopxPECSProvisioningEpochLedger.record(6, for: device, defaults: defaults)
        XCTAssertEqual(
            PopopxPECSProvisioningEpochLedger.lastEpoch(for: device, defaults: defaults), 8
        )
    }

    func testEpochLedgerIsPerDeviceAndNilSafe() throws {
        let defaults = try scratchDefaults()
        let delivered = UUID()
        let fresh = UUID()
        PopopxPECSProvisioningEpochLedger.record(9, for: delivered, defaults: defaults)
        XCTAssertNil(
            PopopxPECSProvisioningEpochLedger.lastEpoch(for: fresh, defaults: defaults)
        )
        // A device with no history is never held back by another device's
        // epoch.
        try PopopxPECSProvisioningEpochLedger.guardMonotonic(1, for: fresh, defaults: defaults)

        // Without a connected peripheral identity nothing is tracked and
        // nothing is refused.
        try PopopxPECSProvisioningEpochLedger.guardMonotonic(1, for: nil, defaults: defaults)
        XCTAssertNil(PopopxPECSProvisioningEpochLedger.lastEpoch(for: nil, defaults: defaults))
    }
}
