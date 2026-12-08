import CryptoKit
import XCTest
@testable import POPOPX

/// Pins the PECS phone-side BLE layer against the Mobile Profile's own
/// contract: `u16 LE | payload` units (no trailer) on the shared RX/TX
/// channel, raw payload writes (no length prefix) on the Authorization
/// characteristic, whole-write or v0.3 BEGIN/CHUNK/COMPLETE framing on the
/// CRL characteristic, and the fixed characteristic UUID set the device
/// adapter and the Android client share. The session tests drive the real
/// state machine through a fake transport — the simulator has no
/// CoreBluetooth radio — so chunk ordering, ack typing, telemetry delivery
/// and the exactly-once completion are all observable.
final class PopopxPECSBLETests: XCTestCase {

    // MARK: - Fixtures

    private func ack(_ type: String, status: String = "accepted", detail: String? = nil) -> Data {
        var json: [String: Any] = ["type": type, "status": status]
        if let detail { json["detail"] = detail }
        return (try? JSONSerialization.data(withJSONObject: json)) ?? Data()
    }

    private func unit(_ payload: Data) -> Data {
        (try? PopopxPECSBLEFraming.unit(payload: payload)) ?? Data()
    }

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

    private final class FakeTransport: PopopxPECSBLETransporting {
        enum Refusal: Error, Equatable {
            case refused
        }

        let mtu: Int
        private(set) var writes: [Data] = []
        private let failAtWrite: Int?

        init(mtu: Int = 23, failAtWrite: Int? = nil) {
            self.mtu = mtu
            self.failAtWrite = failAtWrite
        }

        func write(_ chunk: Data, completion: @escaping (Error?) -> Void) {
            writes.append(chunk)
            if let failAtWrite, writes.count == failAtWrite {
                completion(Refusal.refused)
                return
            }
            completion(nil)
        }
    }

    // MARK: - Framing

    func testProfileUUIDsMatchMobileProfile() {
        XCTAssertEqual(PopopxPECSBluetooth.serviceUUIDString, "5ec50001-706f-4f70-8a2b-706f706f7821")
        XCTAssertEqual(PopopxPECSBluetooth.rxUUIDString, "5ec50002-706f-4f70-8a2b-706f706f7821")
        XCTAssertEqual(PopopxPECSBluetooth.txUUIDString, "5ec50003-706f-4f70-8a2b-706f706f7821")
        XCTAssertEqual(PopopxPECSBluetooth.offerUUIDString, "5ec50004-706f-4f70-8a2b-706f706f7821")
        XCTAssertEqual(PopopxPECSBluetooth.authorizationUUIDString, "5ec50005-706f-4f70-8a2b-706f706f7821")
        XCTAssertEqual(PopopxPECSBluetooth.crlUUIDString, "5ec50006-706f-4f70-8a2b-706f706f7821")
    }

    func testUnitByteLayout() {
        let unit = try? PopopxPECSBLEFraming.unit(payload: Data("abc".utf8))
        XCTAssertEqual(
            unit.map { Array($0) },
            [0x03, 0x00, 0x61, 0x62, 0x63]
        )
        XCTAssertThrowsError(try PopopxPECSBLEFraming.unit(payload: Data())) { error in
            XCTAssertEqual(error as? PopopxPECSBLEFraming.FramingError, .invalidUnitLength(0))
        }
        XCTAssertThrowsError(try PopopxPECSBLEFraming.unit(
            payload: Data(repeating: 0, count: PopopxPECSBLEFraming.maxPayloadBytes + 1)
        )) { error in
            XCTAssertEqual(
                error as? PopopxPECSBLEFraming.FramingError,
                .payloadTooLarge(PopopxPECSBLEFraming.maxPayloadBytes + 1)
            )
        }
    }

    func testChunkSizeClampsToProfileWindow() {
        // Write capacity = min(MTU - 3, 512); 517 is the largest MTU the
        // profile floats, and its 514-byte window is capped by the ATT value
        // limit at 512. MTU 23 → 20 and MTU 247 → 244 are the interop matrix
        // rows the Embedded evidence page pins.
        XCTAssertEqual(PopopxPECSBLEFraming.chunkSize(mtu: 23), 20)
        XCTAssertEqual(PopopxPECSBLEFraming.chunkSize(mtu: 247), 244)
        XCTAssertEqual(PopopxPECSBLEFraming.chunkSize(mtu: 517), 512)
        XCTAssertEqual(PopopxPECSBLEFraming.chunkSize(mtu: 1_000), 512)
        XCTAssertEqual(PopopxPECSBLEFraming.chunkSize(mtu: 1), 17)
    }

    func testFragmentsAdaptToMTUAndReassemble() throws {
        let payload = Data((0..<300).map { UInt8($0 & 0xFF) })
        let expectations: [(mtu: Int, count: Int)] = [(20, 18), (23, 16), (100, 4), (247, 2), (512, 1)]
        for (mtu, count) in expectations {
            let fragments = try PopopxPECSBLEFraming.fragments(payload: payload, mtu: mtu)
            XCTAssertEqual(fragments.count, count, "MTU \(mtu)")
            let chunk = PopopxPECSBLEFraming.chunkSize(mtu: mtu)
            for fragment in fragments {
                XCTAssertLessThanOrEqual(fragment.count, chunk, "MTU \(mtu)")
            }
            XCTAssertEqual(fragments.reduce(into: Data()) { $0.append($1) }, try PopopxPECSBLEFraming.unit(payload: payload))

            var reassembler = PopopxPECSBLEFraming.Reassembler()
            var completed: [Data] = []
            for fragment in fragments {
                if let value = try reassembler.feed(fragment) {
                    completed.append(value)
                }
            }
            XCTAssertEqual(completed, [payload], "MTU \(mtu)")
            XCTAssertFalse(reassembler.expectsMore)
        }
    }

    func testReassemblerAcceptsByteByByteDelivery() throws {
        let payload = Data("frame-by-byte".utf8)
        let wire = try PopopxPECSBLEFraming.unit(payload: payload)
        var reassembler = PopopxPECSBLEFraming.Reassembler()
        var completed: Data?
        for byte in wire {
            if let value = try reassembler.feed(Data([byte])) {
                completed = value
            }
        }
        XCTAssertEqual(completed, payload)
    }

    func testReassemblerRejectsOversizeLengthAndOverrun() {
        var reassembler = PopopxPECSBLEFraming.Reassembler()
        XCTAssertThrowsError(try reassembler.feed(Data([0x01, 0x20]))) { error in
            XCTAssertEqual(
                error as? PopopxPECSBLEFraming.FramingError,
                .invalidUnitLength(PopopxPECSBLEFraming.maxPayloadBytes + 1)
            )
        }
        XCTAssertFalse(reassembler.expectsMore)

        // A second unit starting before the first one finished is an overrun:
        // the declared length says five bytes but seven have arrived.
        var overrun = PopopxPECSBLEFraming.Reassembler()
        _ = try? overrun.feed(Data([0x05, 0x00, 0x61]))
        XCTAssertThrowsError(try overrun.feed(Data(repeating: 0x42, count: 10))) { error in
            XCTAssertEqual(error as? PopopxPECSBLEFraming.FramingError, .unitOverrun)
        }
    }

    func testReassemblerReturnsThePayloadByteForByte() throws {
        let payload = Data((0..<64).map { UInt8($0) })
        var reassembler = PopopxPECSBLEFraming.Reassembler()
        XCTAssertEqual(try reassembler.feed(unit(payload)), payload)
        XCTAssertFalse(reassembler.expectsMore)

        // The profile carries no trailer: a flipped payload byte is data,
        // not a framing error. Only the prefix bounds the unit.
        var flipped = [UInt8](try PopopxPECSBLEFraming.unit(payload: payload))
        flipped[flipped.count - 1] ^= 0xFF
        var second = PopopxPECSBLEFraming.Reassembler()
        XCTAssertEqual(try second.feed(Data(flipped))?.last, payload.last.map { $0 ^ 0xFF })
    }

    func testRawFragmentsSliceWithoutPrefix() throws {
        let payload = Data((0..<45).map { UInt8($0) })
        let parts = try PopopxPECSBLEFraming.rawFragments(payload: payload, mtu: 23)
        XCTAssertEqual(parts.map(\.count), [20, 20, 5])
        XCTAssertEqual(parts.reduce(into: Data()) { $0.append($1) }, payload)
        XCTAssertEqual(parts.first?.first, payload.first)
        XCTAssertThrowsError(try PopopxPECSBLEFraming.rawFragments(payload: Data(), mtu: 23)) { error in
            XCTAssertEqual(error as? PopopxPECSBLEFraming.FramingError, .invalidUnitLength(0))
        }
    }

    // MARK: - Messages

    func testDeviceMessageDecodesReceipts() throws {
        let grant = PopopxPECSBLEDeviceMessage.decode(ack("POPOPX_GRANT_ACK", detail: "welcome"))
        guard case .receipt(let receipt)? = grant else {
            return XCTFail("expected grant receipt")
        }
        XCTAssertEqual(receipt.kind, .grant)
        XCTAssertTrue(receipt.isAccepted)
        XCTAssertEqual(receipt.detail, "welcome")

        let refused = PopopxPECSBLEDeviceMessage.decode(ack("POPOPX_CRL_ACK", status: "refused"))
        guard case .receipt(let refusedReceipt)? = refused else {
            return XCTFail("expected crl receipt")
        }
        XCTAssertEqual(refusedReceipt.kind, .crl)
        XCTAssertFalse(refusedReceipt.isAccepted)

        XCTAssertEqual(
            PopopxPECSBLEDeviceMessage.decode(ack("POPOPX_CONTROL_ACK")),
            .receipt(PopopxPECSBLEReceipt(kind: .control, status: "accepted", pairingIDHex: nil, requestID: nil, detail: nil))
        )
        XCTAssertNil(PopopxPECSBLEDeviceMessage.decode(Data("not json".utf8)))
    }

    func testDeviceMessageDecodesTelemetryShapes() {
        let arrayShape = #"{"type":"POPOPX_TELEMETRY","readings":[{"key":"temp","value":21.5,"unit":"C"},{"key":"relay","value":true}]}"#
        guard case .telemetry(let arrayReadings)? = PopopxPECSBLEDeviceMessage.decode(Data(arrayShape.utf8)) else {
            return XCTFail("expected telemetry")
        }
        XCTAssertEqual(arrayReadings, [
            PopopxPECSTelemetryReading(key: "temp", value: "21.5", unit: "C"),
            PopopxPECSTelemetryReading(key: "relay", value: "1", unit: nil)
        ])

        let mapShape = #"{"type":"POPOPX_TELEMETRY","readings":{"humidity":"40","temp":21}}"#
        guard case .telemetry(let mapReadings)? = PopopxPECSBLEDeviceMessage.decode(Data(mapShape.utf8)) else {
            return XCTFail("expected telemetry")
        }
        XCTAssertEqual(mapReadings.map(\.key), ["humidity", "temp"])
        XCTAssertEqual(mapReadings.compactMap(\.unit), [])

        XCTAssertEqual(
            PopopxPECSBLEDeviceMessage.decode(Data(#"{"type":"POPOPX_FUTURE"}"#.utf8)),
            .unknown("POPOPX_FUTURE")
        )
    }

    func testControlCommandPayloadCarriesRequestID() throws {
        let payload = PopopxPECSControlCommand.query.payload(requestID: "abc-123")
        let json = try JSONSerialization.jsonObject(with: payload) as? [String: Any]
        XCTAssertEqual(json?["type"] as? String, "POPOPX_CONTROL")
        XCTAssertEqual(json?["command"] as? String, "query")
        XCTAssertEqual(json?["request_id"] as? String, "abc-123")
        XCTAssertEqual(PopopxPECSControlCommand.allCases.map(\.rawValue), ["query", "toggle"])
    }

    // MARK: - Session state machine

    func testGrantCompletesAfterSingleRawWrite() throws {
        // The canonical 167-byte C-authored credential fits the 244-byte
        // write window a 247 MTU negotiates and goes out as one raw write.
        let credential = try fixture("credential/valid.bin")
        XCTAssertEqual(credential.count, 167)
        let transport = FakeTransport(mtu: 247)
        let session = PopopxPECSBLESession()
        var phases: [PopopxPECSBLESession.Phase] = []
        session.onPhaseChange = { phases.append($0) }

        var result: Result<PopopxPECSBLEReceipt?, Error>?
        session.begin(payload: credential, expectation: .grant, transport: transport, timeout: 0) {
            result = $0
        }

        // A grant targets the Authorization characteristic: one complete
        // credential as raw bytes, and the write callback *is* delivery —
        // the profile defines no device receipt for provisioning writes.
        XCTAssertEqual(transport.writes, [credential])
        XCTAssertEqual(session.phase, .completed(nil))
        guard case .success(let receipt)? = result else {
            return XCTFail("expected success, got \(String(describing: result))")
        }
        XCTAssertNil(receipt)
        guard case .sending(let sent, let total)? = phases.first else {
            return XCTFail("expected a sending phase first")
        }
        XCTAssertEqual(sent, 1)
        XCTAssertEqual(total, 1)
    }

    func testControlWaitsForMatchingAck() throws {
        let transport = FakeTransport(mtu: 23)
        let session = PopopxPECSBLESession()
        var result: Result<PopopxPECSBLEReceipt?, Error>?
        session.begin(payload: Data(repeating: 0x41, count: 25), expectation: .control, transport: transport, timeout: 0) {
            result = $0
        }

        XCTAssertEqual(transport.writes.count, 2)
        XCTAssertEqual(session.phase, .awaitingReceipt)
        XCTAssertNil(result)

        session.receive(unit(ack("POPOPX_CRL_ACK")))
        XCTAssertNil(result)
        XCTAssertEqual(session.phase, .awaitingReceipt)

        session.receive(unit(ack("POPOPX_CONTROL_ACK")))
        guard case .success(let receipt)? = result else {
            return XCTFail("expected success after the right ack")
        }
        XCTAssertEqual(receipt?.kind, .control)
        XCTAssertEqual(session.phase, .completed(receipt))
    }

    func testGrantWritesAreRawByteForByte() throws {
        // The profile caps one Authorization write at the ATT window; the
        // canonical 167-byte fixture credential fits a 244-byte window (and
        // the 512-byte cap above it) and goes out as a single unframed write
        // whose bytes are the record verbatim, first byte 'P' included.
        let credential = try fixture("credential/valid.bin")
        for mtu in [247, 517] {
            let transport = FakeTransport(mtu: mtu)
            let session = PopopxPECSBLESession()
            var result: Result<PopopxPECSBLEReceipt?, Error>?
            session.begin(payload: credential, expectation: .grant, transport: transport, timeout: 0) {
                result = $0
            }

            // No `u16 LE` length header, no fragmentation.
            XCTAssertEqual(transport.writes, [credential], "MTU \(mtu)")
            XCTAssertEqual(transport.writes.first?.first, 0x50, "MTU \(mtu)")
            guard case .success(nil)? = result else {
                return XCTFail("expected delivered-without-receipt success at MTU \(mtu)")
            }
        }
    }

    func testGrantAboveTheWriteWindowIsRefusedBeforeAnyWrite() throws {
        // A 23 MTU window is 20 bytes — no PCI passes the *decoder* at that
        // size, and the real 167-byte credential cannot be sliced: 5ec50005
        // has no fragmentation, so the send is refused before any write.
        let credential = try fixture("credential/valid.bin")
        let transport = FakeTransport(mtu: 23)
        let session = PopopxPECSBLESession()
        var result: Result<PopopxPECSBLEReceipt?, Error>?
        session.begin(
            payload: credential,
            expectation: .grant,
            transport: transport,
            timeout: 0
        ) { result = $0 }

        XCTAssertEqual(transport.writes, [], "an over-window credential must not be sliced")
        guard case .failure(let error)? = result else {
            return XCTFail("expected a capacity refusal")
        }
        XCTAssertEqual(
            error as? PopopxPECSBLEFraming.FramingError,
            .payloadTooLarge(credential.count)
        )
    }

    func testGrantRejectsNonCredentialPayloads() throws {
        // The legacy 14-key JSON grant never reaches 5ec50005: the type gate
        // refuses anything that is not a structural 'PC' record.
        let cases: [Data] = [
            Data(repeating: 0x50, count: 20),
            Data(#"{"type":"POPOPX_GRANT","pairing_id":"00","capabilities":["d2d.relay"]}"#.utf8)
        ]
        for payload in cases {
            XCTAssertThrowsError(
                try PopopxPECSBLESession.chunks(
                    payload: payload, expectation: .grant, mtu: 517
                )
            ) { error in
                XCTAssertEqual(
                    error as? PopopxPECSBLEFraming.FramingError,
                    .credentialPayloadInvalid(payload.count)
                )
            }
        }
    }

    // MARK: - CRL fragmentation (v0.3)

    /// Junk of a given length for the bounds tests; the bytes never decode as
    /// a 'PR' record, so they exercise the profile-window gate that runs
    /// ahead of the type gate.
    private func crlPayload(_ count: Int) -> Data {
        Data((0..<count).map { UInt8(($0 + 1) & 0xFF) })
    }

    func testSmallCRLFitsOneWriteVerbatim() throws {
        // A CRL inside one ATT window keeps the whole-write form the device
        // has always accepted — first byte included ('P'-leading stays
        // 'P'-leading). The 120-byte profile minimum and the canonical list
        // both fit a 244-byte write, and the whole form needs no BEGIN
        // header, so no epoch is required.
        let minimum = try fixture("crl/valid_120.bin")
        let canonical = try fixture("crl/valid.bin")
        for payload in [minimum, canonical] {
            let frames = try PopopxPECSBLEFraming.crlFragments(
                payload: payload, mtu: 247, epoch: nil, transactionID: 0x11
            )
            XCTAssertEqual(frames, [payload])
            XCTAssertEqual(frames.first?.first, 0x50)
        }
    }

    func testCRLFragmentsFollowTheProfileLayout() throws {
        // The canonical C-authored list: 200 bytes, epoch 7, two entries.
        let payload = try fixture("crl/valid.bin")
        XCTAssertEqual(payload.count, 200)
        let epoch = 7
        let tx: UInt8 = 0x5A
        let frames = try PopopxPECSBLEFraming.crlFragments(
            payload: payload, mtu: 23, epoch: epoch, transactionID: tx
        )

        // 38-byte BEGIN payload over 17-byte parts = 3 BEGIN frames; 200 bytes
        // over 14-byte CHUNK data fields = 15 CHUNKs; one COMPLETE.
        XCTAssertEqual(frames.count, 3 + 15 + 1)
        for frame in frames {
            XCTAssertLessThanOrEqual(frame.count, 20, "every frame fits the 20-byte window")
        }

        let begins = frames.filter { $0.first == 0x42 }
        XCTAssertEqual(begins.map(\.count), [20, 20, 7])
        XCTAssertEqual(begins.map { $0[2] }, [0, 1, 2])

        var beginPayload = Data()
        for frame in begins {
            XCTAssertEqual(frame[1], tx)
            beginPayload.append(frame.dropFirst(3))
        }
        XCTAssertEqual(beginPayload.count, 38)
        XCTAssertEqual(Array(beginPayload.prefix(2)), [200, 0])               // total u16 LE
        XCTAssertEqual(Array(beginPayload.dropFirst(2).prefix(4)), [7, 0, 0, 0]) // epoch u32 LE
        XCTAssertEqual(
            Data(beginPayload.dropFirst(6)),
            Data(SHA256.hash(data: payload))
        )

        let chunks = frames.filter { $0.first == 0x4B }
        XCTAssertEqual(chunks.count, 15)
        var data = Data()
        for (index, frame) in chunks.enumerated() {
            XCTAssertEqual(frame[1], tx)
            let seq = UInt16(frame[2]) | UInt16(frame[3]) << 8
            let offset = UInt16(frame[4]) | UInt16(frame[5]) << 8
            XCTAssertEqual(seq, UInt16(index), "CHUNK seq counts from 0")
            XCTAssertEqual(offset, UInt16(data.count), "offsets are absolute u16 LE")
            data.append(frame.dropFirst(6))
        }
        XCTAssertEqual(data, payload)

        XCTAssertEqual(frames.last, Data([0x45, tx]))
    }

    func testCRLFragmentsAtMinimumWriteWindow() throws {
        // MTU 20 → 17-byte writes: BEGIN parts 14/14/10, CHUNK data 11 bytes.
        // The 120-byte minimum-size list carries epoch 8 in its record.
        let payload = try fixture("crl/valid_120.bin")
        let frames = try PopopxPECSBLEFraming.crlFragments(payload: payload, mtu: 20, epoch: 8, transactionID: 0x07)
        for frame in frames {
            XCTAssertLessThanOrEqual(frame.count, 17)
        }
        XCTAssertEqual(frames.filter { $0.first == 0x42 }.map(\.count), [17, 17, 13])
        XCTAssertEqual(frames.filter { $0.first == 0x4B }.count, 11) // ceil(120 / 11)
        XCTAssertEqual(frames.last, Data([0x45, 0x07]))
    }

    func testCRLFragmentsAtMaximumWriteWindow() throws {
        // MTU 512 → 509-byte writes: the whole 38-byte BEGIN payload in one
        // part, the 760-byte CRL maximum (epoch 9) in two CHUNKs, then
        // COMPLETE.
        let payload = try fixture("crl/valid_760.bin")
        XCTAssertEqual(payload.count, 760)
        let frames = try PopopxPECSBLEFraming.crlFragments(payload: payload, mtu: 512, epoch: 9, transactionID: 0x31)
        XCTAssertEqual(frames.count, 1 + 2 + 1)
        XCTAssertEqual(frames.first?.first, 0x42)
        XCTAssertEqual(frames.first?.count, 3 + 38)
        XCTAssertEqual(frames.filter { $0.first == 0x4B }.map(\.count), [509, 6 + 257])
        XCTAssertEqual(frames.reduce(into: Data()) { acc, frame in
            if frame.first == 0x4B { acc.append(frame.dropFirst(6)) }
        }, payload)
    }

    func testCRLFragmentationRequiresAnEpoch() throws {
        let payload = try fixture("crl/valid.bin")
        XCTAssertThrowsError(
            try PopopxPECSBLEFraming.crlFragments(payload: payload, mtu: 23, epoch: nil, transactionID: 1)
        ) { error in
            XCTAssertEqual(error as? PopopxPECSBLEFraming.FramingError, .crlEpochRequired)
        }
        XCTAssertThrowsError(
            try PopopxPECSBLEFraming.crlFragments(payload: payload, mtu: 23, epoch: -1, transactionID: 1)
        ) { error in
            XCTAssertEqual(error as? PopopxPECSBLEFraming.FramingError, .crlEpochRequired)
        }
    }

    func testCRLEpochMustMatchTheRecord() throws {
        // The record inside the payload is authoritative: the BEGIN header
        // epoch (which the device applies monotonically) must equal it, so a
        // disagreeing header is refused before a single frame is built.
        let payload = try fixture("crl/valid.bin") // epoch 7
        for header in [0, 6, 8] {
            XCTAssertThrowsError(
                try PopopxPECSBLEFraming.crlFragments(
                    payload: payload, mtu: 23, epoch: header, transactionID: 1
                )
            ) { error in
                XCTAssertEqual(
                    error as? PopopxPECSBLEFraming.FramingError,
                    .crlEpochMismatch(record: 7, header: header)
                )
            }
        }
    }

    func testCRLRejectsNonListPayloads() throws {
        // The legacy JSON CRL envelope never reaches 5ec50006: in-window
        // bytes of the wrong type are refused as a type violation, not
        // sliced into frames.
        let json = Data((
            #"{"type":"POPOPX_CRL","epoch":7,"entries":[]}"# + String(repeating: " ", count: 512)
        ).utf8)
        XCTAssertTrue((120...760).contains(json.count))
        XCTAssertThrowsError(
            try PopopxPECSBLEFraming.crlFragments(payload: json, mtu: 517, epoch: 7, transactionID: 1)
        ) { error in
            XCTAssertEqual(
                error as? PopopxPECSBLEFraming.FramingError,
                .crlPayloadInvalid(json.count)
            )
        }
        // A blob with the wrong magic is structurally invalid too.
        let badMagic = try fixture("crl/invalid_magic.bin")
        XCTAssertThrowsError(
            try PopopxPECSBLEFraming.crlFragments(payload: badMagic, mtu: 517, epoch: 7, transactionID: 1)
        ) { error in
            XCTAssertEqual(
                error as? PopopxPECSBLEFraming.FramingError,
                .crlPayloadInvalid(badMagic.count)
            )
        }
    }

    func testCRLLengthBounds() {
        // Bounds are checked before the type gate: an undersized or oversized
        // blob is a profile-window violation whichever bytes it holds.
        XCTAssertThrowsError(
            try PopopxPECSBLEFraming.crlFragments(payload: crlPayload(761), mtu: 512, epoch: 1, transactionID: 1)
        ) { error in
            XCTAssertEqual(error as? PopopxPECSBLEFraming.FramingError, .crlLengthOutOfRange(761))
        }
        // 119 is above the 20-byte window but below the profile's 120-byte
        // fragment minimum: neither form is legal.
        XCTAssertThrowsError(
            try PopopxPECSBLEFraming.crlFragments(payload: crlPayload(119), mtu: 23, epoch: 1, transactionID: 1)
        ) { error in
            XCTAssertEqual(error as? PopopxPECSBLEFraming.FramingError, .crlLengthOutOfRange(119))
        }
    }

    func testSessionCRLWritesAreTheFragmentedFrames() throws {
        let payload = try fixture("crl/valid.bin") // epoch 7
        let transport = FakeTransport(mtu: 23)
        let session = PopopxPECSBLESession()
        var result: Result<PopopxPECSBLEReceipt?, Error>?
        session.begin(
            payload: payload, expectation: .crl, transport: transport,
            timeout: 0, crlEpoch: 7, transactionID: 0x44
        ) { result = $0 }
        XCTAssertEqual(
            transport.writes,
            try PopopxPECSBLEFraming.crlFragments(payload: payload, mtu: 23, epoch: 7, transactionID: 0x44)
        )
        XCTAssertEqual(transport.writes.filter { $0.first == 0x42 }.count, 3)
        XCTAssertEqual(transport.writes.last, Data([0x45, 0x44]))
        // The CRL characteristic carries no receipt either: the last write's
        // callback completes the exchange, and the device verdict is read
        // back from the Authorization status afterwards.
        guard case .success(nil)? = result else {
            return XCTFail("expected delivered-without-receipt success")
        }
        XCTAssertEqual(session.phase, .completed(nil))
    }

    // MARK: - Authorization status (v0.3)

    func testAuthStatusDecodesAllSixStates() throws {
        let expectations: [(UInt8, PopopxPECSAuthStatus.State)] = [
            (0, .idle), (1, .received), (2, .verifying), (3, .stored), (4, .applied), (5, .failed)
        ]
        for (raw, expected) in expectations {
            let status = try XCTUnwrap(
                PopopxPECSAuthStatus.decode(Data([raw, 0x03, 0x6F, 0x6B])) // "ok"
            )
            XCTAssertEqual(status.state, expected, "state \(raw)")
            XCTAssertEqual(status.text, "ok")
            XCTAssertEqual(status.isApplied, expected == .applied)
            XCTAssertEqual(status.isFailed, expected == .failed)
        }
    }

    func testAuthStatusReasonIsSigned() throws {
        let status = try XCTUnwrap(PopopxPECSAuthStatus.decode(Data([5, 0xFF, 0x62, 0x61, 0x64])))
        XCTAssertEqual(status.signedReason, -1)
        XCTAssertTrue(status.isFailed)
        XCTAssertEqual(status.text, "bad")
    }

    func testAuthStatusDecodeDegradesGracefully() throws {
        // Unknown state byte: raw stays readable, the state is nil and the
        // surface treats it as a failure rather than pretending success.
        let unknown = try XCTUnwrap(PopopxPECSAuthStatus.decode(Data([0x09, 0x00, 0x68, 0x69])))
        XCTAssertNil(unknown.state)
        XCTAssertTrue(unknown.isFailed)
        XCTAssertEqual(unknown.text, "hi")

        // No text at all is legal — the header is exactly two bytes.
        XCTAssertEqual(PopopxPECSAuthStatus.decode(Data([4, 0x00]))?.text, "")

        // An unreadable tail degrades to "" instead of failing the read.
        XCTAssertEqual(PopopxPECSAuthStatus.decode(Data([4, 0x00, 0xFF, 0xFE]))?.text, "")

        // One byte is not a status.
        XCTAssertNil(PopopxPECSAuthStatus.decode(Data([4])))
        XCTAssertNil(PopopxPECSAuthStatus.decode(Data()))
    }

    func testControlWritesKeepTheFramedUnit() throws {
        let payload = Data(repeating: 0x41, count: 25)
        let transport = FakeTransport(mtu: 23)
        let session = PopopxPECSBLESession()
        session.begin(payload: payload, expectation: .control, transport: transport, timeout: 0) { _ in }

        XCTAssertEqual(transport.writes, try PopopxPECSBLEFraming.fragments(payload: payload, mtu: 23))
        // The RX unit opens with the u16 LE length prefix (25 = 0x19 0x00).
        XCTAssertEqual(transport.writes.first.map { Array($0.prefix(2)) }, [0x19, 0x00])
    }

    func testSessionRejectsRefusalAndCorruption() throws {
        let refusalTransport = FakeTransport()
        let refused = PopopxPECSBLESession()
        var refusalResult: Result<PopopxPECSBLEReceipt?, Error>?
        refused.begin(payload: Data("query".utf8), expectation: .control, transport: refusalTransport, timeout: 0) {
            refusalResult = $0
        }
        refused.receive(unit(ack("POPOPX_CONTROL_ACK", status: "denied", detail: "epoch-too-old")))
        guard case .failure(let refusal)? = refusalResult else {
            return XCTFail("expected a refusal failure")
        }
        XCTAssertEqual(refusal as? PopopxPECSBLECentralError, .receiptRejected("epoch-too-old"))

        let corrupt = PopopxPECSBLESession()
        var corruptResult: Result<PopopxPECSBLEReceipt?, Error>?
        corrupt.begin(payload: Data("query".utf8), expectation: .control, transport: FakeTransport(), timeout: 0) {
            corruptResult = $0
        }
        // Without a trailer the framing's failure surface is the prefix:
        // a declared length past the profile bound fails the exchange.
        corrupt.receive(Data([0x01, 0x20]))
        guard case .failure(let corruption)? = corruptResult else {
            return XCTFail("expected a framing failure")
        }
        XCTAssertEqual(
            corruption as? PopopxPECSBLEFraming.FramingError,
            .invalidUnitLength(PopopxPECSBLEFraming.maxPayloadBytes + 1)
        )
    }

    func testSessionDeliversTelemetryMidFlight() throws {
        let transport = FakeTransport()
        let session = PopopxPECSBLESession()
        var telemetry: [[PopopxPECSTelemetryReading]] = []
        session.onTelemetry = { telemetry.append($0) }
        session.begin(payload: Data("query".utf8), expectation: .control, transport: transport, timeout: 0) { _ in }

        session.receive(unit(Data(#"{"type":"POPOPX_TELEMETRY","readings":{"temp":"21"}}"#.utf8)))
        XCTAssertEqual(telemetry, [[PopopxPECSTelemetryReading(key: "temp", value: "21", unit: nil)]])
        XCTAssertEqual(session.phase, .awaitingReceipt)
    }

    func testSessionWriteFailureFailsFast() {
        let transport = FakeTransport(failAtWrite: 3)
        let session = PopopxPECSBLESession()
        var result: Result<PopopxPECSBLEReceipt?, Error>?
        session.begin(payload: Data(repeating: 0x33, count: 200), expectation: .control, transport: transport, timeout: 0) {
            result = $0
        }
        XCTAssertEqual(transport.writes.count, 3)
        guard case .failure(let error)? = result else {
            return XCTFail("expected failure")
        }
        XCTAssertEqual(error as? FakeTransport.Refusal, .refused)
    }

    func testSessionTimesOutExactlyOnce() {
        let session = PopopxPECSBLESession()
        let done = expectation(description: "timeout completion")
        var completions = 0
        session.begin(
            payload: Data("query".utf8),
            expectation: .control,
            transport: FakeTransport(),
            timeout: 0.1
        ) { result in
            completions += 1
            guard case .failure(let error) = result else {
                return XCTFail("expected timeout failure")
            }
            XCTAssertEqual(error as? PopopxPECSBLECentralError, .timedOut)
            done.fulfill()
        }
        wait(for: [done], timeout: 5)
        // A late ack after the timeout must not complete twice.
        session.receive(unit(ack("POPOPX_CONTROL_ACK")))
        XCTAssertEqual(completions, 1)
    }

    func testSessionCancelStopsTheExchange() {
        let session = PopopxPECSBLESession()
        var result: Result<PopopxPECSBLEReceipt?, Error>?
        session.begin(payload: Data("query".utf8), expectation: .control, transport: FakeTransport(), timeout: 0) {
            result = $0
        }
        session.cancel()
        guard case .failure(let error)? = result else {
            return XCTFail("expected cancellation")
        }
        XCTAssertEqual(error as? PopopxPECSBLECentralError, .cancelled)
        session.receive(unit(ack("POPOPX_CONTROL_ACK")))
        guard case .failure = result! else {
            return XCTFail("a cancelled session must not complete")
        }
    }

    func testSessionFailsOnUnframablePayload() {
        let session = PopopxPECSBLESession()
        var result: Result<PopopxPECSBLEReceipt?, Error>?
        session.begin(payload: Data(), expectation: .grant, transport: FakeTransport(), timeout: 0) {
            result = $0
        }
        guard case .failure(let error)? = result else {
            return XCTFail("expected an invalid-length failure")
        }
        XCTAssertEqual(error as? PopopxPECSBLEFraming.FramingError, .invalidUnitLength(0))
    }
}
