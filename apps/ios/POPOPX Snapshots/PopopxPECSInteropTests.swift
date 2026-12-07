import CryptoKit
import PopopxMeshKit
import XCTest
@testable import POPOPX

/// Cross-platform parity against the Embedded C Core. Every artifact under
/// `tests/interop/` is produced by `scripts/interop/fixture_gen.c` linked
/// against the embedded `libpecs.a` (commit pinned in the manifest), so these
/// tests compare the Swift side against C-authored bytes, not Swift round
/// trips:
///
/// - C encode → Swift decode/verify (valid fixtures),
/// - Swift encode with the same deterministic seeds → the signed prefix is
///   byte-equal to the C artifact and the signature is valid Ed25519 over it
///   (CryptoKit randomizes the nonce, so whole-artifact byte equality is
///   neither expected nor required — `popopx_credential_verify` and
///   `popopx_crl_verify` check the prefix signature, not its bytes),
/// - C-authored negatives must be rejected,
/// - C-sliced B/K/E frame sequences must equal the Swift fragmenter's output,
/// - C-authored auth-status reads must decode per the six-state contract.
final class PopopxPECSInteropTests: XCTestCase {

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

    private func identity(_ firstSeedByte: UInt8) -> PopopxPECSOwnerIdentity {
        PopopxPECSOwnerIdentity(
            seed: Data((0..<32).map { firstSeedByte &+ UInt8($0) })
        )!
    }

    private var issuerIdentity: PopopxPECSOwnerIdentity { identity(0x01) }
    private var deviceAIdentity: PopopxPECSOwnerIdentity { identity(0x21) }
    private var deviceBIdentity: PopopxPECSOwnerIdentity { identity(0x41) }

    // MARK: - Manifest

    func testManifestCoversEveryFixtureWithMatchingHash() throws {
        let manifestData = try fixture("manifest.json")
        let object = try XCTUnwrap(
            try JSONSerialization.jsonObject(with: manifestData) as? [String: Any]
        )
        XCTAssertEqual(object["schema"] as? String, "popopx-pecs-interop/1")
        let embedded = try XCTUnwrap(object["embedded"] as? [String: Any])
        XCTAssertEqual(
            embedded["commit"] as? String,
            "d3d5c78362d8c6e15f3b8d80cfb8ebd0b7459e11",
            "fixtures must be pinned to the embedded baseline this round targets"
        )
        let entries = try XCTUnwrap(object["fixtures"] as? [[String: Any]])

        var byPath: [String: (sha: String, bytes: Int)] = [:]
        for entry in entries {
            let path = try XCTUnwrap(entry["path"] as? String)
            byPath[path] = (
                try XCTUnwrap(entry["sha256"] as? String),
                try XCTUnwrap(entry["bytes"] as? Int)
            )
        }

        var onDisk: [String] = []
        let enumerator = try XCTUnwrap(
            FileManager.default.enumerator(
                at: Self.fixtureRoot,
                includingPropertiesForKeys: nil
            )
        )
        for case let url as URL in enumerator where url.pathExtension == "bin" {
            let relative = url.path.replacingOccurrences(
                of: Self.fixtureRoot.path + "/", with: ""
            )
            onDisk.append(relative)
        }
        XCTAssertEqual(
            Set(onDisk), Set(byPath.keys),
            "every shipped fixture must be listed in the manifest and vice versa"
        )

        for (path, expected) in byPath {
            let data = try fixture(path)
            XCTAssertEqual(data.count, expected.bytes, path)
            XCTAssertEqual(
                Data(SHA256.hash(data: data)).popopxPECSHex,
                expected.sha,
                path
            )
        }
    }

    // MARK: - Credential ('PC')

    func testCredentialSignedPrefixMatchesCCoreBytes() throws {
        // The fixture's own identity pins: issuer seed 0x01..0x20, device
        // subject seed 0x21..0x40, both derived by popopx_identity_from_seed.
        XCTAssertEqual(
            issuerIdentity.publicKey.popopxPECSHex,
            "79b5562e8fe654f94078b112e8a98ba7901f853ae695bed7e0e3910bad049664"
        )
        XCTAssertEqual(
            deviceAIdentity.publicKey.popopxPECSHex,
            "e7f162a10bec559afea195e4dce84b69568d5d2cb0963eb446c0685e2b17f2f0"
        )
        XCTAssertEqual(
            deviceBIdentity.publicKey.popopxPECSHex,
            "adc14011f82d1c56d956aa4f9d73d8858361a606048525e0d08c638dc75dd8c7"
        )

        let issued = try XCTUnwrap(PopopxPECSBinaryCredential.issue(
            issuer: issuerIdentity,
            subjectPublicKey: deviceAIdentity.publicKey,
            capabilities: 7,
            serial: 42,
            notBefore: 0,
            notAfter: 1_893_456_000,
            label: Data("device".utf8)
        ))
        let cArtifact = try fixture("credential/valid.bin")
        XCTAssertEqual(issued.count, 167)
        XCTAssertEqual(issued.count, cArtifact.count)

        // CryptoKit's Ed25519 signs with a randomized nonce, so the 64-byte
        // signature is not byte-reproducible across calls or platforms. The
        // parity that matters is (a) the signed prefix — every field the C
        // decoder reads — being byte-identical, and (b) the signature being
        // valid RFC 8032 Ed25519 over that prefix, which is exactly what
        // popopx_credential_verify checks.
        let prefixLength = PopopxPECSBinaryCredential.headerSize + "device".utf8.count
        XCTAssertEqual(
            issued.prefix(prefixLength),
            cArtifact.prefix(prefixLength),
            "every decoded field must match the C encoder byte-for-byte"
        )

        let decoded = try XCTUnwrap(PopopxPECSBinaryCredential(decoding: issued))
        XCTAssertEqual(decoded.flags, 0)
        XCTAssertEqual(decoded.capabilities, 7)
        XCTAssertEqual(decoded.serial, 42)
        XCTAssertEqual(decoded.notBefore, 0)
        XCTAssertEqual(decoded.notAfter, 1_893_456_000)
        XCTAssertEqual(decoded.issuer, issuerIdentity.publicKey)
        XCTAssertEqual(decoded.subject, deviceAIdentity.publicKey)
        XCTAssertEqual(decoded.label, Data("device".utf8))
        XCTAssertTrue(decoded.permits(PopopxPECSBinaryCaps.message))
        XCTAssertTrue(decoded.permits(PopopxPECSBinaryCaps.route | PopopxPECSBinaryCaps.relay))
        XCTAssertFalse(decoded.permits(PopopxPECSBinaryCaps.pair))

        // C-signed bytes verify in Swift against the pinned issuer anchor;
        // the Swift-signed artifact verifies the same way.
        XCTAssertNotNil(PopopxPECSBinaryCredential.verify(
            cArtifact, anchor: issuerIdentity.publicKey, now: 1_790_000_000
        ))
        XCTAssertNotNil(PopopxPECSBinaryCredential.verify(
            issued, anchor: issuerIdentity.publicKey, now: 1_790_000_000
        ))
        // Wrong anchor, expired window and tamper each fail.
        XCTAssertNil(PopopxPECSBinaryCredential.verify(
            issued, anchor: deviceBIdentity.publicKey, now: 1_790_000_000
        ))
        XCTAssertNil(PopopxPECSBinaryCredential.verify(
            issued, anchor: issuerIdentity.publicKey, now: 1_893_456_001
        ))
        var tampered = issued
        tampered[tampered.count - 1] ^= 0x01
        XCTAssertNotNil(PopopxPECSBinaryCredential(decoding: tampered))
        XCTAssertNil(PopopxPECSBinaryCredential.verify(
            tampered, anchor: issuerIdentity.publicKey, now: 1_790_000_000
        ))

        let maxLabel = try XCTUnwrap(PopopxPECSBinaryCredential(
            decoding: try fixture("credential/valid_maxlabel.bin")
        ))
        XCTAssertEqual(maxLabel.label.count, 32)
        XCTAssertEqual(maxLabel.signedPrefixLength, 97 + 32)
    }

    func testCredentialNegativesAreRejected() throws {
        for name in ["invalid_length", "invalid_magic", "invalid_label_len"] {
            XCTAssertNil(
                PopopxPECSBinaryCredential(decoding: try fixture("credential/\(name).bin")),
                name
            )
        }
        let badSignature = try fixture("credential/invalid_signature.bin")
        XCTAssertNotNil(PopopxPECSBinaryCredential(decoding: badSignature))
        XCTAssertNil(PopopxPECSBinaryCredential.verify(
            badSignature, anchor: issuerIdentity.publicKey, now: 1_790_000_000
        ), "a flipped signature byte must fail Ed25519 verification")
    }

    // MARK: - Revocation list ('PR')

    func testCRLSignedPrefixMatchesCCoreBytes() throws {
        let entries = [
            PopopxPECSBinaryCRL.Entry(subject: deviceAIdentity.publicKey, serial: 42),
            PopopxPECSBinaryCRL.Entry(subject: deviceBIdentity.publicKey, serial: 0)
        ]
        let signed = try XCTUnwrap(PopopxPECSBinaryCRL.sign(
            issuer: issuerIdentity,
            epoch: 7,
            issuedAt: 1_767_225_600,
            ttl: 0,
            entries: entries
        ))
        let cArtifact = try fixture("crl/valid.bin")
        XCTAssertEqual(signed.count, 200)
        XCTAssertEqual(signed.count, cArtifact.count)

        // Same randomized-nonce caveat as the credential: the signed prefix
        // is the cross-platform contract; the signature is valid Ed25519 over
        // it in both directions rather than byte-identical.
        let prefixLength = PopopxPECSBinaryCRL.headerSize + PopopxPECSBinaryCRL.entrySize * entries.count
        XCTAssertEqual(
            signed.prefix(prefixLength),
            cArtifact.prefix(prefixLength),
            "every decoded field must match the C encoder byte-for-byte"
        )

        let decoded = try XCTUnwrap(PopopxPECSBinaryCRL(decoding: signed))
        XCTAssertEqual(decoded.flags, 0)
        XCTAssertEqual(decoded.epoch, 7)
        XCTAssertEqual(decoded.issuedAt, 1_767_225_600)
        XCTAssertEqual(decoded.ttl, 0)
        XCTAssertEqual(decoded.entries, entries)
        XCTAssertEqual(decoded.issuer, issuerIdentity.publicKey)

        XCTAssertNotNil(PopopxPECSBinaryCRL.verify(
            cArtifact, anchor: issuerIdentity.publicKey, now: 1_767_225_600
        ))
        XCTAssertNotNil(PopopxPECSBinaryCRL.verify(
            signed, anchor: issuerIdentity.publicKey, now: 1_767_225_600
        ))
        XCTAssertNil(PopopxPECSBinaryCRL.verify(
            signed, anchor: deviceAIdentity.publicKey, now: 1_767_225_600
        ))

        // Exact serial, wrong serial and the serial-0 wildcard.
        XCTAssertTrue(decoded.contains(subject: deviceAIdentity.publicKey, serial: 42))
        XCTAssertFalse(decoded.contains(subject: deviceAIdentity.publicKey, serial: 43))
        XCTAssertTrue(decoded.contains(subject: deviceBIdentity.publicKey, serial: 9))
        XCTAssertFalse(decoded.contains(subject: issuerIdentity.publicKey, serial: 42))

        let min = try XCTUnwrap(PopopxPECSBinaryCRL(decoding: try fixture("crl/valid_120.bin")))
        XCTAssertEqual(min.entries.count, 0)
        XCTAssertNotNil(PopopxPECSBinaryCRL.verify(
            try fixture("crl/valid_120.bin"), anchor: issuerIdentity.publicKey, now: 1_767_225_600
        ))
        let max = try XCTUnwrap(PopopxPECSBinaryCRL(decoding: try fixture("crl/valid_760.bin")))
        XCTAssertEqual(max.entries.count, 16)
        XCTAssertEqual(max.signedPrefixLength, 56 + 40 * 16)
    }

    func testCRLNegativesAreRejected() throws {
        for name in ["invalid_magic", "invalid_count", "undersize_119"] {
            XCTAssertNil(
                PopopxPECSBinaryCRL(decoding: try fixture("crl/\(name).bin")),
                name
            )
        }
        let badSignature = try fixture("crl/invalid_signature.bin")
        XCTAssertNotNil(PopopxPECSBinaryCRL(decoding: badSignature))
        XCTAssertNil(PopopxPECSBinaryCRL.verify(
            badSignature, anchor: issuerIdentity.publicKey, now: 1_767_225_600
        ))
    }

    // MARK: - CRL fragmentation (B/K/E)

    func testCRLFragmentFramesMatchCCoreSlices() throws {
        let payload = try fixture("crl/valid.bin")
        let matrix: [(directory: String, mtu: Int)] = [
            ("cap17_mtu20", 20),
            ("cap20_mtu23", 23),
            ("cap38_mtu41", 41)
        ]
        for (directory, mtu) in matrix {
            let framesData = try fixture("crl-fragment/\(directory)/frames.json")
            let frames = try XCTUnwrap(
                try JSONSerialization.jsonObject(with: framesData) as? [String: Any]
            )
            XCTAssertEqual(frames["mtu"] as? Int, mtu, directory)
            XCTAssertEqual(frames["tx_id"] as? Int, 0x5A, directory)
            XCTAssertEqual(frames["epoch"] as? Int, 7, directory)
            XCTAssertEqual(frames["payload_bytes"] as? Int, payload.count, directory)
            XCTAssertEqual(
                frames["payload_sha256"] as? String,
                Data(SHA256.hash(data: payload)).popopxPECSHex,
                directory
            )
            XCTAssertEqual(
                frames["write_capacity"] as? Int,
                PopopxPECSBLEFraming.chunkSize(mtu: mtu),
                directory
            )
            let order = try XCTUnwrap(frames["order"] as? [String])

            let expected = try order.map {
                try fixture("crl-fragment/\(directory)/\($0)")
            }
            let actual = try PopopxPECSBLEFraming.crlFragments(
                payload: payload,
                mtu: mtu,
                epoch: 7,
                transactionID: 0x5A
            )
            XCTAssertEqual(actual.count, expected.count, directory)
            for (index, pair) in zip(actual, expected).enumerated() {
                XCTAssertEqual(pair.0, pair.1, "\(directory) frame \(index)")
                XCTAssertLessThanOrEqual(pair.0.count, mtu - 3, "\(directory) frame \(index)")
            }
            XCTAssertEqual(actual.last, Data([0x45, 0x5A]), directory)
        }
    }

    // MARK: - Authorization status

    func testAuthStatusFixturesDecodeAsPinned() throws {
        struct Case {
            let file: String
            let state: PopopxPECSAuthStatus.State?
            let reason: Int8
            let text: String
        }
        let cases: [Case] = [
            .init(file: "00_idle.bin", state: .idle, reason: 0, text: "awaiting credential"),
            .init(file: "01_received.bin", state: .received, reason: 0, text: ""),
            .init(file: "02_verifying.bin", state: .verifying, reason: 0, text: ""),
            .init(file: "03_stored.bin", state: .stored, reason: 0, text: "credential stored"),
            .init(file: "04_applied.bin", state: .applied, reason: 0, text: "credential stored"),
            .init(file: "05_failed.bin", state: .failed, reason: -5, text: "credential rejected (5)"),
            .init(file: "unknown_state.bin", state: nil, reason: 0, text: "future status"),
            .init(file: "invalid_utf8.bin", state: .applied, reason: 0, text: ""),
            .init(file: "cjk_text.bin", state: .applied, reason: 0, text: "凭证已应用")
        ]
        for testCase in cases {
            let status = try XCTUnwrap(
                PopopxPECSAuthStatus.decode(try fixture("auth-status/\(testCase.file)")),
                testCase.file
            )
            XCTAssertEqual(status.state, testCase.state, testCase.file)
            XCTAssertEqual(status.signedReason, testCase.reason, testCase.file)
            XCTAssertEqual(status.text, testCase.text, testCase.file)
            // Only state 4 is APPLIED — in particular an unknown state is not.
            XCTAssertEqual(status.isApplied, testCase.state == .applied, testCase.file)
        }

        XCTAssertNil(
            PopopxPECSAuthStatus.decode(try fixture("auth-status/malformed_short.bin")),
            "a one-byte read is not a status"
        )
    }

    // MARK: - Formal BLE payloads are binary

    func testFormalProvisioningPayloadsAreBinaryNotJSON() throws {
        let credential = try XCTUnwrap(PopopxPECSBinaryCredential.issue(
            issuer: issuerIdentity,
            subjectPublicKey: deviceAIdentity.publicKey,
            capabilities: PopopxPECSBinaryCaps.capabilities(forScopes: ["d2d.relay"]),
            serial: 42
        ))
        XCTAssertEqual(Array(credential.prefix(2)), Array("PC".utf8))
        XCTAssertNil(try? JSONSerialization.jsonObject(with: credential))

        let crl = try XCTUnwrap(PopopxPECSBinaryCRL.sign(
            issuer: issuerIdentity,
            epoch: 1,
            issuedAt: 1_767_225_600,
            entries: [.init(subject: deviceAIdentity.publicKey, serial: 42)]
        ))
        XCTAssertEqual(Array(crl.prefix(2)), Array("PR".utf8))
        XCTAssertNil(try? JSONSerialization.jsonObject(with: crl))
        XCTAssertEqual(PopopxPECSBinaryCaps.capabilities(forScopes: ["d2d.relay"]), 7)
        XCTAssertEqual(PopopxPECSBinaryCaps.capabilities(forScopes: []), 1)
    }

    // MARK: - Ed25519 → X25519 (the static-key map session.c runs Noise with)

    func testCurve25519BirationalMapMatchesX25519Derivation() throws {
        // Fixture value from px_ed_to_mont_pub() for the two transcript identities.
        XCTAssertEqual(
            PopopxPECSCurve25519.x25519PublicKey(ed25519PublicKey: issuerIdentity.publicKey),
            try fixture("session/owner_x25519_pub.bin")
        )
        XCTAssertEqual(
            PopopxPECSCurve25519.x25519PublicKey(ed25519PublicKey: deviceAIdentity.publicKey),
            try fixture("session/device_x25519_pub.bin")
        )

        // Independent oracle: scalar·base with the clamped SHA-512 half must equal
        // the map of the Ed25519 public key for every identity, not just the fixtures.
        for round in 0..<64 {
            let seed = Data((0..<32).map {
                UInt8(truncatingIfNeeded: round &* 7 &+ $0 &* 13 &+ 1)
            })
            let signingKey = try Curve25519.Signing.PrivateKey(rawRepresentation: seed)
            let xSeed = try XCTUnwrap(
                PopopxPECSCurve25519.clampedX25519Seed(ed25519Seed: seed)
            )
            let derived = try XCTUnwrap(
                PopopxPECSCurve25519.x25519PublicKey(scalar: xSeed)
            )
            XCTAssertEqual(
                PopopxPECSCurve25519.x25519PublicKey(
                    ed25519PublicKey: signingKey.publicKey.rawRepresentation
                ),
                derived,
                "round \(round)"
            )
        }

        // Non-canonical y (p itself) and y == 1 have no Montgomery point.
        var yIsP = Data(repeating: 0xFF, count: 32)
        yIsP[0] = 0xED
        yIsP[31] = 0x7F
        XCTAssertNil(PopopxPECSCurve25519.x25519PublicKey(ed25519PublicKey: yIsP))
        var yIsOne = Data(repeating: 0, count: 32)
        yIsOne[0] = 1
        XCTAssertNil(PopopxPECSCurve25519.x25519PublicKey(ed25519PublicKey: yIsOne))

        // The Ed25519 sign bit lives in bit 255 and must not influence u.
        var signBitFlipped = issuerIdentity.publicKey
        signBitFlipped[signBitFlipped.startIndex + 31] |= 0x80
        XCTAssertEqual(
            PopopxPECSCurve25519.x25519PublicKey(ed25519PublicKey: signBitFlipped),
            try fixture("session/owner_x25519_pub.bin")
        )
    }

    // MARK: - D2D session (Noise_XX rev 34, embedded dialect)

    private var sessionExpectations: [String: Any] {
        get throws {
            try XCTUnwrap(
                try JSONSerialization.jsonObject(
                    with: try fixture("session/expected.json")
                ) as? [String: Any]
            )
        }
    }

    private func sessionHex(_ key: String) throws -> Data {
        let hex = try XCTUnwrap(try sessionExpectations[key] as? String, key)
        return try XCTUnwrap(Data(popopxPECSHex: hex), key)
    }

    private var initiatorEphemeral: Data {
        Data((0..<32).map { 0xA0 &+ UInt8($0) })
    }

    private var responderEphemeral: Data {
        Data((0..<32).map { 0xC0 &+ UInt8($0) })
    }

    private func makeActiveSession() throws -> PopopxPECSNoiseSession {
        let session = try XCTUnwrap(PopopxPECSNoiseSession(
            owner: issuerIdentity,
            devicePublicKey: deviceAIdentity.publicKey,
            ephemeralSeed: initiatorEphemeral
        ))
        _ = try session.start()
        _ = try session.receive(try fixture("session/frames/02_responder_msg2.bin"))
        _ = try session.receive(try fixture("session/frames/05_responder_bind.bin"))
        _ = try session.receive(try fixture("session/frames/06_device_credential.bin"))
        XCTAssertTrue(session.isActive, "credential exchange must reach ACTIVE")
        return session
    }

    func testSessionHandshakeInitiatorMatchesCCoreBytes() throws {
        let expectations = try sessionExpectations
        XCTAssertEqual(
            expectations["protocol"] as? String,
            "Noise_XX_25519_ChaChaPoly_SHA256 rev 34"
        )
        XCTAssertEqual(try sessionHex("initiator_ephemeral_seed"), initiatorEphemeral)
        XCTAssertEqual(try sessionHex("owner_public_key"), issuerIdentity.publicKey)
        XCTAssertEqual(try sessionHex("device_public_key"), deviceAIdentity.publicKey)

        let session = try XCTUnwrap(PopopxPECSNoiseSession(
            owner: issuerIdentity,
            devicePublicKey: deviceAIdentity.publicKey,
            ephemeralSeed: initiatorEphemeral
        ))
        XCTAssertEqual(
            PopopxPECSNoiseSession.nodeID(for: issuerIdentity.publicKey),
            UInt64(littleEndianBytes: try sessionHex("owner_node_id"))
        )
        XCTAssertEqual(
            PopopxPECSNoiseSession.nodeID(for: deviceAIdentity.publicKey),
            UInt64(littleEndianBytes: try sessionHex("device_node_id"))
        )

        // Message 1 is a pure e token under the embedded dialect: byte-equal to C.
        XCTAssertEqual(
            try session.start(),
            try fixture("session/frames/01_initiator_msg1.bin")
        )

        let replies = try session.receive(
            try fixture("session/frames/02_responder_msg2.bin")
        )
        XCTAssertEqual(replies.count, 2, "msg3 and bind go out together")
        XCTAssertEqual(
            replies[0],
            try fixture("session/frames/03_initiator_msg3.bin"),
            "s and se tokens must match the C transcript byte-for-byte"
        )

        let handshakeHash = try XCTUnwrap(session.handshakeHash)
        XCTAssertEqual(handshakeHash, try fixture("session/handshake_hash.bin"))

        // The bind signature itself is randomized by CryptoKit, so the parity
        // claim is the 33-byte claim prefix (magic + owner key) plus a valid
        // Ed25519 signature over label32 || h || ed_pub.
        let cBindFrame = try fixture("session/frames/04_initiator_bind.bin")
        let bindFrame = replies[1]
        XCTAssertEqual(bindFrame.prefix(68), cBindFrame.prefix(68))
        let bindBody = bindFrame.dropFirst(35)
        XCTAssertEqual(bindBody.count, PopopxPECSNoiseSession.bindPacketBytes)
        var bindMessage = PopopxPECSNoiseSession.label32(
            PopopxPECSNoiseSession.bindLabel
        )
        bindMessage.append(handshakeHash)
        bindMessage.append(issuerIdentity.publicKey)
        XCTAssertTrue(PopopxPECSOwnerIdentity.verify(
            Data(bindBody.suffix(64)),
            for: bindMessage,
            publicKey: issuerIdentity.publicKey
        ))

        // Device bind verifies; the reply carries the owner credential.
        let credentialReplies = try session.receive(
            try fixture("session/frames/05_responder_bind.bin")
        )
        XCTAssertEqual(credentialReplies.count, 1)
        XCTAssertEqual(session.remoteEdPublicKey, deviceAIdentity.publicKey)

        let expectedCredential = try fixture("session/owner_credential.bin")
        let presentedCredential = credentialReplies[0].dropFirst(35)
        XCTAssertEqual(presentedCredential.first, UInt8(ascii: "P"))
        XCTAssertEqual(
            presentedCredential.prefix(expectedCredential.count - 64),
            expectedCredential.prefix(expectedCredential.count - 64),
            "credential fields must match the C-issued owner credential"
        )
        XCTAssertEqual(
            presentedCredential.dropLast(64).count,
            expectedCredential.count - 64
        )

        // The device credential the C responder signed moves us to ACTIVE.
        XCTAssertEqual(
            try session.receive(try fixture("session/frames/06_device_credential.bin")),
            []
        )
        XCTAssertTrue(session.isActive)
        XCTAssertEqual(
            PopopxPECSNoiseSession.nodeID(for: deviceAIdentity.publicKey),
            UInt64(littleEndianBytes: try sessionHex("device_node_id"))
        )
    }

    func testSessionTransportRecordsOpenAndSeal() throws {
        let session = try makeActiveSession()
        let topic = try XCTUnwrap(try sessionExpectations["record_topic"] as? String)
        let payload = try sessionHex("record_payload")

        XCTAssertEqual(
            try session.receive(try fixture("session/frames/07_device_record.bin")),
            []
        )
        let message = try XCTUnwrap(session.pollMessage())
        XCTAssertEqual(message, PopopxPECSNoiseMessage(topic: topic, payload: payload))

        // A replay of the same sequence is dropped exactly like open_record().
        XCTAssertEqual(
            try session.receive(try fixture("session/frames/07_device_record.bin")),
            []
        )
        XCTAssertNil(session.pollMessage())

        // Sealing the same plaintext at tx sequence 0 must reproduce the C
        // responder-independent initiator record byte-for-byte: identical
        // transport keys, nonce and TTL-zeroed header AAD.
        XCTAssertEqual(
            try session.sealMessage(topic: topic, payload: payload),
            try fixture("session/frames/08_initiator_record.bin")
        )
    }

    func testSessionRejectsTamperedTranscript() throws {
        let session = try XCTUnwrap(PopopxPECSNoiseSession(
            owner: issuerIdentity,
            devicePublicKey: deviceAIdentity.publicKey,
            ephemeralSeed: initiatorEphemeral
        ))
        _ = try session.start()
        XCTAssertThrowsError(
            try session.receive(try fixture("session/frames/09_msg2_tampered.bin"))
        )
        XCTAssertEqual(session.phase, .failed)
    }

    func testSessionRejectsBindFromAnotherIdentity() throws {
        let session = try XCTUnwrap(PopopxPECSNoiseSession(
            owner: issuerIdentity,
            devicePublicKey: deviceAIdentity.publicKey,
            ephemeralSeed: initiatorEphemeral
        ))
        _ = try session.start()
        _ = try session.receive(try fixture("session/frames/02_responder_msg2.bin"))
        XCTAssertThrowsError(
            try session.receive(try fixture("session/frames/10_bind_wrong_identity.bin"))
        )
        XCTAssertEqual(session.phase, .failed)
    }

    func testSessionRejectsAADTamperedRecord() throws {
        let session = try makeActiveSession()
        XCTAssertThrowsError(
            try session.receive(try fixture("session/frames/11_aad_tampered_record.bin"))
        ) {
            XCTAssertEqual($0 as? PopopxPECSNoiseError, .dataAuthenticationFailed)
        }
        XCTAssertEqual(session.phase, .failed)
    }

    func testSessionResponderArmMatchesCCoreBytes() throws {
        // The device side of the same transcript: consume the C initiator's
        // messages and reproduce the C responder's bytes.
        let xSeed = try XCTUnwrap(
            PopopxPECSCurve25519.clampedX25519Seed(ed25519Seed: deviceAIdentity.seed)
        )
        let xPublic = try XCTUnwrap(
            PopopxPECSCurve25519.x25519PublicKey(
                ed25519PublicKey: deviceAIdentity.publicKey
            )
        )
        XCTAssertEqual(xPublic, try fixture("session/device_x25519_pub.bin"))
        let staticIdentity = try XCTUnwrap(
            PopopxMeshIdentity(privateSeed: xSeed, publicKey: xPublic)
        )
        var responder = PopopxNoiseXXHandshake.create(
            role: .responder,
            localIdentity: staticIdentity,
            ephemeralSeed: responderEphemeral,
            hashProtocolName: true,
            omitEmptyPayloadField: true
        )
        _ = try responder.consume(try fixture("session/msg1_initiator.bin"))
        XCTAssertEqual(
            try responder.nextMessage(payload: Data()),
            try fixture("session/msg2_responder.bin"),
            "e, ee, s, es must match the C responder byte-for-byte"
        )
        _ = try responder.consume(try fixture("session/msg3_initiator.bin"))
        let result = try responder.finalize()
        XCTAssertEqual(result.handshakeHash, try fixture("session/handshake_hash.bin"))
        XCTAssertEqual(
            result.peerStaticPublicKey,
            try fixture("session/owner_x25519_pub.bin")
        )

        // The C initiator's bind verifies against its claimed Ed25519 key.
        let bind = try fixture("session/bind_initiator.bin")
        let ownerED = bind.subdata(in: 1..<33)
        XCTAssertEqual(ownerED, issuerIdentity.publicKey)
        var message = PopopxPECSNoiseSession.label32(PopopxPECSNoiseSession.bindLabel)
        message.append(result.handshakeHash)
        message.append(ownerED)
        XCTAssertTrue(PopopxPECSOwnerIdentity.verify(
            bind.suffix(64), for: message, publicKey: ownerED
        ))

        // Transport, responder arm: rx opens the initiator record and tx
        // reproduces the responder record from the C transcript.
        let topic = try XCTUnwrap(try sessionExpectations["record_topic"] as? String)
        let payload = try sessionHex("record_payload")
        let initiatorRecord = try fixture("session/frames/08_initiator_record.bin")
        let parsed = try XCTUnwrap(PopopxPECSD2DWire.parse(initiatorRecord))
        let plaintext: Data
        do {
            let box = try ChaChaPoly.SealedBox(
                nonce: ChaChaPoly.Nonce(
                    data: PopopxPECSD2DWire.nonce(seq: parsed.seq)
                ),
                ciphertext: parsed.payload.dropLast(16),
                tag: parsed.payload.suffix(16)
            )
            plaintext = try ChaChaPoly.open(
                box,
                using: SymmetricKey(data: result.transportKeys.receiveKey),
                authenticating: PopopxPECSD2DWire.aad(
                    header: Data(initiatorRecord.prefix(34))
                )
            )
        }
        var expectedPlaintext = Data([UInt8(topic.utf8.count)])
        expectedPlaintext.append(contentsOf: topic.utf8)
        expectedPlaintext.append(payload)
        XCTAssertEqual(plaintext, expectedPlaintext)

        let header = PopopxPECSD2DWire.header(
            type: PopopxPECSD2DWire.typeData,
            flags: PopopxPECSD2DWire.flagEncrypted,
            src: UInt64(littleEndianBytes: try sessionHex("device_node_id")),
            dst: UInt64(littleEndianBytes: try sessionHex("owner_node_id")),
            seq: 0,
            payloadBytes: expectedPlaintext.count + 16
        )
        let box = try ChaChaPoly.seal(
            expectedPlaintext,
            using: SymmetricKey(data: result.transportKeys.sendKey),
            nonce: ChaChaPoly.Nonce(data: PopopxPECSD2DWire.nonce(seq: 0)),
            authenticating: PopopxPECSD2DWire.aad(header: header)
        )
        var sealedFrame = header
        sealedFrame.append(box.ciphertext)
        sealedFrame.append(box.tag)
        XCTAssertEqual(
            sealedFrame,
            try fixture("session/frames/07_device_record.bin")
        )
    }
}

private extension UInt64 {
    /// Reads up to 8 little-endian bytes, e.g. the `popopx_node_id()` hex in
    /// the session expectations.
    init(littleEndianBytes data: Data) {
        var value: UInt64 = 0
        for (index, byte) in data.prefix(8).enumerated() {
            value |= UInt64(byte) << (8 * index)
        }
        self = value
    }
}
