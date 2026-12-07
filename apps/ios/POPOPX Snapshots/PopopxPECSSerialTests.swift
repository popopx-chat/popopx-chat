import XCTest
@testable import POPOPX

/// Boundary tests for the binary 'PC' credential serial (audit round).
///
/// The wire format treats the serial as an opaque little-endian u64; the C
/// Core reserves only serial 0 as the CRL wildcard (`core/revocation.c`).
/// The non-zero u63 ceiling is the store's minting policy (Android parity),
/// not a protocol restriction, so these tests pin both domains separately.
final class PopopxPECSSerialTests: XCTestCase {

    private let serialCeiling = UInt64.max >> 1

    private func identity(_ firstSeedByte: UInt8) -> PopopxPECSOwnerIdentity {
        PopopxPECSOwnerIdentity(
            seed: Data((0..<32).map { firstSeedByte &+ UInt8($0) })
        )!
    }

    private func makeDevice(serial: UInt64?) -> PopopxPECSDevice {
        PopopxPECSDevice(
            deviceID: "dev-audit",
            name: "Audit device",
            chip: "esp32-s3",
            publicKeyB64URL: identity(0x21).publicKey.popopxBase64URL,
            x25519KeyB64URL: nil,
            transports: ["ble"],
            lanAddress: nil,
            lanPort: nil,
            addedAtMs: 0,
            status: .authorized,
            scopes: ["d2d.message"],
            issuedAtISO: nil,
            expiresAtISO: nil,
            crlEpoch: nil,
            grantToken: nil,
            grantCompact: nil,
            revokedAtMs: nil,
            crlToken: nil,
            crlCompact: nil,
            pairingIDHex: nil,
            offerNonceHashHex: nil,
            blePeripheralID: nil,
            credentialSerial: serial
        )
    }

    @MainActor
    func testFreshSerialStaysInNonZeroU63Range() {
        XCTAssertEqual(serialCeiling, 0x7FFF_FFFF_FFFF_FFFF)
        for _ in 0..<256 {
            let serial = PopopxPECSDeviceStore.freshSerial()
            XCTAssertGreaterThanOrEqual(serial, 1)
            XCTAssertLessThanOrEqual(serial, serialCeiling)
        }
    }

    @MainActor
    func testConsecutiveMintsAreDistinct() {
        let drawn = (0..<64).map { _ in PopopxPECSDeviceStore.freshSerial() }
        XCTAssertEqual(Set(drawn).count, drawn.count)
    }

    func testCredentialCodecTreatsSerialAsOpaqueU64() throws {
        // 0 is legal inside a 'PC' credential (the owner self-credential uses
        // it); it only carries wildcard meaning inside a 'PR' entry. Values
        // above the store's u63 minting ceiling still round-trip, because the
        // C decoder reads a plain u64.
        let issuer = identity(0x01)
        let subject = identity(0x21)
        for serial: UInt64 in [0, 1, serialCeiling, UInt64.max] {
            let data = try XCTUnwrap(PopopxPECSBinaryCredential.issue(
                issuer: issuer,
                subjectPublicKey: subject.publicKey,
                capabilities: 1,
                serial: serial,
                notBefore: 0,
                notAfter: 0,
                label: Data("device".utf8)
            ))
            let decoded = try XCTUnwrap(PopopxPECSBinaryCredential(decoding: data))
            XCTAssertEqual(decoded.serial, serial)
        }
    }

    func testDeviceRecordRestartRoundTripPreservesSerial() throws {
        // The store persists records as JSONEncoder output and reloads them
        // with JSONDecoder on the next launch (PopopxPECSDeviceStore.load),
        // so this round trip is the restart-persistence path.
        for serial: UInt64? in [nil, 0, 1, serialCeiling] {
            let encoded = try JSONEncoder().encode(makeDevice(serial: serial))
            let decoded = try JSONDecoder().decode(PopopxPECSDevice.self, from: encoded)
            XCTAssertEqual(decoded.credentialSerial, serial)
        }
    }

    func testLegacyRecordWithoutSerialKeyDecodesToNil() throws {
        // Records authorized before the binary form existed carry no serial
        // key; they must decode to nil so the first binary push assigns one
        // and the CRL emits the serial-0 wildcard until then.
        let encoded = try JSONEncoder().encode(makeDevice(serial: 42))
        var object = try XCTUnwrap(
            JSONSerialization.jsonObject(with: encoded) as? [String: Any]
        )
        object.removeValue(forKey: "credentialSerial")
        let legacy = try JSONSerialization.data(withJSONObject: object)
        let decoded = try JSONDecoder().decode(PopopxPECSDevice.self, from: legacy)
        XCTAssertNil(decoded.credentialSerial)
    }

    func testCRLWildcardAndExactSerialMatching() throws {
        let issuer = identity(0x01)
        let subject = identity(0x21)

        let wildcard = try XCTUnwrap(PopopxPECSBinaryCRL.sign(
            issuer: issuer,
            epoch: 1,
            issuedAt: 0,
            ttl: 0,
            entries: [.init(subject: subject.publicKey, serial: 0)]
        ))
        let wildcardList = try XCTUnwrap(PopopxPECSBinaryCRL(decoding: wildcard))
        XCTAssertTrue(wildcardList.contains(subject: subject.publicKey, serial: 0))
        XCTAssertTrue(wildcardList.contains(subject: subject.publicKey, serial: 1))
        XCTAssertTrue(wildcardList.contains(subject: subject.publicKey, serial: UInt64.max))
        XCTAssertFalse(wildcardList.contains(subject: issuer.publicKey, serial: 1))

        let exact = try XCTUnwrap(PopopxPECSBinaryCRL.sign(
            issuer: issuer,
            epoch: 2,
            issuedAt: 0,
            ttl: 0,
            entries: [.init(subject: subject.publicKey, serial: 1)]
        ))
        let exactList = try XCTUnwrap(PopopxPECSBinaryCRL(decoding: exact))
        XCTAssertTrue(exactList.contains(subject: subject.publicKey, serial: 1))
        XCTAssertFalse(exactList.contains(subject: subject.publicKey, serial: 2))
        XCTAssertFalse(exactList.contains(subject: subject.publicKey, serial: 0))
    }
}
