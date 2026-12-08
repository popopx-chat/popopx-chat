import CryptoKit
import XCTest
import PopopxPECSCore
@testable import POPOPX

/// Round I-C1-B: the shared Embedded C core is the only identity authority on
/// this phone. These tests execute the canonical 22-row corpus
/// (`tests/interop/ed25519-identity-eligibility/vectors.tsv`, byte-identical
/// to the pinned Embedded baseline `31ed6e5`) through the Swift adapter,
/// prove the fail-closed contract of every verdict shape, and pin the gate
/// ahead of the signature layer at each production seam it was wired into.
///
/// CryptoKit appears here only as a control: rows labelled "signature
/// verifies" must actually verify under the platform's Ed25519 before the
/// gate's rejection means anything.
final class PopopxPECSIdentityTests: XCTestCase {

    // MARK: - Corpus fixtures

    private struct Vector {
        let caseID: String
        let category: String
        let pkLen: Int
        let pk: Data
        let pkSHA256Hex: String
        let expectedEligibility: String
        let expectedReason: String
        let signature: Data
        let message: Data
        let signatureResult: String
        let evidenceOrigin: String
    }

    // apps/ios/POPOPX Snapshots/<this file> → repo root
    private static let repoRoot = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()

    private static let corpusURL = repoRoot
        .appendingPathComponent("tests/interop/ed25519-identity-eligibility/vectors.tsv")
    private static let manifestURL = repoRoot
        .appendingPathComponent("apps/ios/Vendor/PopopxPECSCore/MANIFEST.json")
    private static let fixtureRoot = repoRoot
        .appendingPathComponent("tests/interop")

    /// The corpus digest pinned by the vendored manifest and by the
    /// embedded baseline tag itself.
    private static let corpusSHA256 =
        "09b1ca03a04cc34fa8f71900502a31086c090c9a16aa44cc94a58aeecd4b1418"

    private func fixture(_ relative: String) throws -> Data {
        try Data(contentsOf: Self.fixtureRoot.appendingPathComponent(relative))
    }

    /// `-` is the corpus placeholder for an empty field (zero-length keys,
    /// the empty RFC 8032 message); everything else is strict hex.
    private func hexField(_ field: String, _ caseID: String) throws -> Data {
        if field == "-" { return Data() }
        return try XCTUnwrap(Data(popopxPECSHex: field), "\(caseID): hex field")
    }

    private func loadVectors() throws -> [Vector] {
        let text = try XCTUnwrap(
            String(data: try Data(contentsOf: Self.corpusURL), encoding: .utf8),
            "corpus text"
        )
        let lines = text.split(separator: "\n", omittingEmptySubsequences: true).map(String.init)
        let header = try XCTUnwrap(lines.first, "corpus header")
        XCTAssertEqual(
            header.split(separator: "\t").map(String.init),
            ["case_id", "category", "pk_len", "pk_hex", "pk_sha256",
             "expected_eligibility", "expected_reason", "sig_hex", "msg_hex",
             "signature_verification_result", "evidence_origin"]
        )
        return try lines.dropFirst().map { line in
            let fields = line.components(separatedBy: "\t")
            XCTAssertEqual(fields.count, 11, "corpus row fields: \(line.prefix(48))")
            let caseID = fields[0]
            return Vector(
                caseID: caseID,
                category: fields[1],
                pkLen: try XCTUnwrap(Int(fields[2]), "\(caseID): pk_len"),
                pk: try hexField(fields[3], caseID),
                pkSHA256Hex: fields[4],
                expectedEligibility: fields[5],
                expectedReason: fields[6],
                signature: try hexField(fields[7], caseID),
                message: try hexField(fields[8], caseID),
                signatureResult: fields[9],
                evidenceOrigin: fields[10]
            )
        }
    }

    private func expectedRejection(named name: String) -> PopopxPECSIdentityReason {
        switch name {
        case "INVALID_ARGUMENT": return .invalidArgument
        case "INVALID_LENGTH": return .invalidLength
        case "NON_CANONICAL": return .nonCanonical
        case "INVALID_POINT": return .invalidPoint
        case "IDENTITY": return .identity
        case "SMALL_ORDER": return .smallOrder
        case "NOT_PRIME_ORDER": return .notPrimeOrder
        case "INTERNAL": return .internalError
        default:
            XCTFail("unexpected expected_reason \(name)")
            return .internalError
        }
    }

    private func expectedVerdict(for vector: Vector) throws -> PopopxPECSIdentityVerdict {
        switch vector.expectedEligibility {
        case "eligible":
            XCTAssertEqual(vector.expectedReason, "OK", vector.caseID)
            return .eligible
        case "reject":
            return .ineligible(expectedRejection(named: vector.expectedReason))
        default:
            XCTFail("\(vector.caseID): unknown expected_eligibility \(vector.expectedEligibility)")
            return .unavailable
        }
    }

    // MARK: - Provenance

    func testCorpusMatchesVendoredManifestDigest() throws {
        let corpusData = try Data(contentsOf: Self.corpusURL)
        let digest = Data(SHA256.hash(data: corpusData)).popopxPECSHex
        XCTAssertEqual(digest, Self.corpusSHA256)

        let manifestData = try Data(contentsOf: Self.manifestURL)
        let manifest = try XCTUnwrap(
            try JSONSerialization.jsonObject(with: manifestData) as? [String: Any]
        )
        let corpus = try XCTUnwrap(manifest["corpus"] as? [String: Any])
        XCTAssertEqual(corpus["sha256"] as? String, Self.corpusSHA256)
        XCTAssertEqual(corpus["rows"] as? Int, 22)
    }

    func testCorpusIsInternallyConsistent() throws {
        let vectors = try loadVectors()
        XCTAssertEqual(vectors.count, 22)
        for vector in vectors {
            XCTAssertEqual(vector.pk.count, vector.pkLen, vector.caseID)
            XCTAssertFalse(vector.evidenceOrigin.isEmpty, vector.caseID)
            if vector.pkSHA256Hex != "-" {
                XCTAssertEqual(
                    Data(SHA256.hash(data: vector.pk)).popopxPECSHex,
                    vector.pkSHA256Hex, vector.caseID
                )
            } else {
                // The only `-` digest row is the empty-key boundary row.
                XCTAssertTrue(vector.pk.isEmpty, vector.caseID)
            }
            switch vector.signatureResult {
            case "verifies": XCTAssertEqual(vector.signature.count, 64, vector.caseID)
            case "rejects": XCTAssertEqual(vector.signature.count, 64, vector.caseID)
            case "length_layer": break
            default: XCTFail("\(vector.caseID): unknown sigcheck \(vector.signatureResult)")
            }
            XCTAssertTrue(["eligible", "reject"].contains(vector.expectedEligibility), vector.caseID)
        }
    }

    // MARK: - Verdicts

    func testSharedCoreMatchesEveryCorpusVector() throws {
        let vectors = try loadVectors()
        var eligible = 0
        var rejected = 0
        for vector in vectors {
            let verdict = PopopxPECSIdentityGate.verdict(for: vector.pk)
            XCTAssertEqual(verdict, try expectedVerdict(for: vector), vector.caseID)
            if verdict == .eligible { eligible += 1 } else { rejected += 1 }
        }
        XCTAssertEqual(eligible, 6, "A0/A1/I1/J1/K1/L3")
        XCTAssertEqual(rejected, 16)
        XCTAssertEqual(eligible + rejected, vectors.count, "no row may be skipped")
    }

    /// The verdicts that make Strategy 2 non-negotiable: these keys are pure
    /// small-order points or mixed-torsion points whose ground signatures the
    /// platform Ed25519 accepts (`[8]P != identity` alone would not stop
    /// them). The gate must reject the identity even though the signature
    /// layer verifies — CryptoKit is the control proving that.
    func testGateRejectsVerifyingSmallOrderAndMixedIdentities() throws {
        let vectors = try loadVectors()
        var controlled: [String] = []
        for vector in vectors where vector.signatureResult == "verifies" {
            guard vector.category.hasPrefix("B_") || vector.category.hasPrefix("C_")
                || vector.category.hasPrefix("D_") || vector.category.hasPrefix("G_")
            else { continue } // E rows: the BC oracle says verifies, CryptoKit does not.
            guard let key = try? Curve25519.Signing.PublicKey(rawRepresentation: vector.pk) else {
                return XCTFail("CryptoKit must load \(vector.caseID) for the control")
            }
            XCTAssertTrue(
                key.isValidSignature(vector.signature, for: vector.message),
                "control: CryptoKit must accept the \(vector.caseID) signature"
            )
            XCTAssertEqual(
                PopopxPECSIdentityGate.verdict(for: vector.pk),
                try expectedVerdict(for: vector),
                vector.caseID
            )
            XCTAssertNotEqual(
                PopopxPECSIdentityGate.verdict(for: vector.pk), .eligible, vector.caseID
            )
            controlled.append(vector.caseID)
        }
        XCTAssertEqual(
            controlled, ["B1_identity_forged", "C1_order2_forged", "C2_order4_forged",
                         "C3_order8_forged", "D1_mixed8_ground_sig",
                         "G1_mixed2_ground_sig", "G3_mixed4_ground_sig"]
        )
    }

    /// Eligibility is not authentication: a prime-order key is allowed in,
    /// and the signature layer still turns away a wrong signer, a tampered
    /// message, a substituted key and a truncated signature.
    func testEligibilityIsNotAuthentication() throws {
        let vectors = try loadVectors()
        let cases = ["I1_wrong_signer", "J1_tampered_message", "K1_substituted_key", "L3_sig_63_bytes"]
        for caseID in cases {
            let vector = try XCTUnwrap(vectors.first { $0.caseID == caseID }, caseID)
            XCTAssertEqual(PopopxPECSIdentityGate.verdict(for: vector.pk), .eligible, caseID)
            XCTAssertEqual(
                vector.signatureResult,
                caseID == "L3_sig_63_bytes" ? "length_layer" : "rejects",
                caseID
            )
            let key = try XCTUnwrap(
                try? Curve25519.Signing.PublicKey(rawRepresentation: vector.pk), caseID
            )
            XCTAssertFalse(
                key.isValidSignature(vector.signature, for: vector.message),
                "\(caseID): signature must fail even though the identity is eligible"
            )
        }
    }

    // MARK: - Adapter contract

    func testSharedCoreStatusAndReasonABI() {
        XCTAssertEqual(POPOPX_OK, 0)
        XCTAssertEqual(POPOPX_ERR_ARG, -1)
        XCTAssertEqual(POPOPX_ERR_AUTH, -3)
        let raws: [UInt32] = [
            POPOPX_ED25519_KEY_OK.rawValue,
            POPOPX_ED25519_KEY_INVALID_ARGUMENT.rawValue,
            POPOPX_ED25519_KEY_INVALID_LENGTH.rawValue,
            POPOPX_ED25519_KEY_NON_CANONICAL.rawValue,
            POPOPX_ED25519_KEY_INVALID_POINT.rawValue,
            POPOPX_ED25519_KEY_IDENTITY.rawValue,
            POPOPX_ED25519_KEY_SMALL_ORDER.rawValue,
            POPOPX_ED25519_KEY_NOT_PRIME_ORDER.rawValue,
            POPOPX_ED25519_KEY_INTERNAL.rawValue
        ]
        XCTAssertEqual(raws, (0...8).map { UInt32($0) })

        // A NULL buffer must be classified as an argument error, not a verdict.
        var reason = popopx_ed25519_key_reason(rawValue: 255)
        let rc = popopx_ed25519_public_key_eligible(nil, 32, &reason)
        XCTAssertEqual(Int(rc), POPOPX_ERR_ARG)
        XCTAssertEqual(reason.rawValue, POPOPX_ED25519_KEY_INVALID_ARGUMENT.rawValue)
    }

    func testReasonMappingCoversEverySharedCoreCode() {
        let expected: [(UInt32, PopopxPECSIdentityReason)] = [
            (1, .invalidArgument),
            (2, .invalidLength),
            (3, .nonCanonical),
            (4, .invalidPoint),
            (5, .identity),
            (6, .smallOrder),
            (7, .notPrimeOrder),
            (8, .internalError)
        ]
        for (raw, reason) in expected {
            XCTAssertEqual(PopopxPECSIdentityReason(rawReason: raw), reason)
        }
        // OK is never a rejection, and any unrecognized code fails closed.
        XCTAssertEqual(PopopxPECSIdentityReason(rawReason: 0), .unknown(0))
        XCTAssertEqual(PopopxPECSIdentityReason(rawReason: 42), .unknown(42))
        let verdict = PopopxPECSIdentityGate.withProvider(
            FixedVerdictProvider(.ineligible(.unknown(42)))
        ) {
            PopopxPECSIdentityGate.verdict(for: Data([0x01]))
        }
        XCTAssertEqual(verdict, .ineligible(.unknown(42)))
        XCTAssertNotEqual(verdict, .eligible)
    }

    /// `Data().withUnsafeBytes` hands C a nil pointer; the corpus row H1 is a
    /// zero-byte buffer and expects INVALID_LENGTH, so the adapter must route
    /// empty input through a stable non-nil byte.
    func testEmptyKeyIsInvalidLengthNotArgument() {
        XCTAssertEqual(
            PopopxPECSIdentityGate.verdict(for: Data()),
            .ineligible(.invalidLength)
        )
    }

    func testUnavailableVerdictFailsClosedAndSeamRestores() throws {
        let vectors = try loadVectors()
        let a1 = try XCTUnwrap(vectors.first { $0.caseID == "A1_prime_key_valid_sig" })
        XCTAssertEqual(PopopxPECSIdentityGate.verdict(for: a1.pk), .eligible)

        let injected = PopopxPECSIdentityGate.withProvider(
            FixedVerdictProvider(.unavailable)
        ) {
            (PopopxPECSIdentityGate.verdict(for: a1.pk),
             PopopxPECSIdentityGate.isEligible(a1.pk))
        }
        XCTAssertEqual(injected.0, .unavailable)
        XCTAssertFalse(injected.1, "unavailable must never permit an identity")

        // The shared core is back once the test seam is torn down.
        XCTAssertEqual(PopopxPECSIdentityGate.verdict(for: a1.pk), .eligible)
        XCTAssertTrue(PopopxPECSIdentityGate.isEligible(a1.pk))
    }

    // MARK: - Production seams

    func testPairRequestRefusesIneligibleIdentities() throws {
        let vectors = try loadVectors()
        func request(for publicKey: Data) -> PopopxPECSPairRequest? {
            PopopxPECSPairRequest(
                legacyText: "popopx://device-pair?v=1&pk=ed25519:\(publicKey.popopxBase64URL)&n=0011223344556677"
            )
        }
        let a1 = try XCTUnwrap(vectors.first { $0.caseID == "A1_prime_key_valid_sig" })
        XCTAssertNotNil(request(for: a1.pk), "eligible control must parse")

        for caseID in ["B1_identity_forged", "D1_mixed8_ground_sig", "K2_substituted_identity",
                       "G1_mixed2_ground_sig"] {
            let vector = try XCTUnwrap(vectors.first { $0.caseID == caseID }, caseID)
            XCTAssertNil(request(for: vector.pk), "\(caseID) must never become a pairing request")
        }
        XCTAssertNil(request(for: Data([1] + [UInt8](repeating: 0, count: 31))))
    }

    func testCredentialVerifierGatesIssuerBeforeSignature() throws {
        let vectors = try loadVectors()
        let a1 = try XCTUnwrap(vectors.first { $0.caseID == "A1_prime_key_valid_sig" })
        let identityKey = Data([0x01] + [UInt8](repeating: 0, count: 31))

        // A structurally perfect 'PC' whose issuer is the identity point and
        // whose signature is the classic forged (R = identity, s = 0) pair.
        var data = Data()
        data.append(contentsOf: [0x50, 0x43]) // "PC"
        data.append(1)                        // version
        data.append(0)                        // flags
        data.popopxPECSAppendU16(0x0001)      // capabilities
        data.popopxPECSAppendU16(0)           // reserved
        data.popopxPECSAppendU64(1)           // serial
        data.popopxPECSAppendU64(0)           // not_before
        data.popopxPECSAppendU64(0)           // not_after
        data.append(identityKey)              // issuer
        data.append(a1.pk)                    // subject
        let label = Data("device".utf8)
        data.append(UInt8(label.count))
        data.append(label)
        let prefix = data
        var signature = identityKey
        signature.append(Data(repeating: 0, count: 32))
        data.append(signature)

        // Control: the forged signature genuinely verifies under the identity
        // key, so only the eligibility gate stands between it and acceptance.
        let identityKeyControl = try Curve25519.Signing.PublicKey(rawRepresentation: identityKey)
        XCTAssertTrue(identityKeyControl.isValidSignature(signature, for: prefix))

        XCTAssertNil(
            PopopxPECSBinaryCredential.verify(data, anchor: identityKey, now: 0),
            "an identity issuer must be rejected before its signature is considered"
        )

        // Positive control: an eligible issuer still verifies end to end.
        let owner = PopopxPECSOwnerIdentity(seed: Data((0..<32).map { UInt8($0) }))!
        let issued = try XCTUnwrap(PopopxPECSBinaryCredential.issue(
            issuer: owner,
            subjectPublicKey: a1.pk,
            capabilities: 0x0001,
            serial: 42,
            label: label
        ))
        XCTAssertNotNil(
            PopopxPECSBinaryCredential.verify(issued, anchor: owner.publicKey, now: 0)
        )
    }

    func testCRLVerifierGatesAnchorBeforeSignature() throws {
        let vectors = try loadVectors()
        let a1 = try XCTUnwrap(vectors.first { $0.caseID == "A1_prime_key_valid_sig" })
        let identityKey = Data([0x01] + [UInt8](repeating: 0, count: 31))

        var data = Data()
        data.append(contentsOf: [0x50, 0x52]) // "PR"
        data.append(1)                        // version
        data.append(0)                        // flags
        data.popopxPECSAppendU32(1)           // epoch
        data.popopxPECSAppendU64(1_800_000_000) // issued_at
        data.popopxPECSAppendU32(0)           // ttl
        data.popopxPECSAppendU32(0)           // count
        data.append(identityKey)              // issuer
        let prefix = data
        var signature = identityKey
        signature.append(Data(repeating: 0, count: 32))
        data.append(signature)

        let identityKeyControl = try Curve25519.Signing.PublicKey(rawRepresentation: identityKey)
        XCTAssertTrue(identityKeyControl.isValidSignature(signature, for: prefix))

        XCTAssertNil(
            PopopxPECSBinaryCRL.verify(data, anchor: identityKey, now: 0, maxAge: 0),
            "an identity anchor must be rejected before its signature is considered"
        )

        let owner = PopopxPECSOwnerIdentity(seed: Data((0..<32).map { UInt8($0) }))!
        let issued = try XCTUnwrap(PopopxPECSBinaryCRL.sign(
            issuer: owner,
            epoch: 1,
            issuedAt: 1_800_000_000,
            entries: [.init(subject: a1.pk, serial: 1)]
        ))
        XCTAssertNotNil(
            PopopxPECSBinaryCRL.verify(issued, anchor: owner.publicKey, now: 1_800_000_000, maxAge: 0)
        )
    }

    func testNoiseBindGateConsultsSharedCore() throws {
        let owner = identity(0x01)
        let device = identity(0x21)
        let ephemeral = Data((0..<32).map { 0xA0 &+ UInt8($0) })
        let session = try XCTUnwrap(PopopxPECSNoiseSession(
            owner: owner,
            devicePublicKey: device.publicKey,
            ephemeralSeed: ephemeral
        ))
        _ = try session.start()
        _ = try session.receive(try fixture("session/frames/02_responder_msg2.bin"))

        // With the shared core unavailable, the bind identity can never be
        // admitted; the signature layer is not even consulted.
        var rejection: Error?
        try PopopxPECSIdentityGate.withProvider(FixedVerdictProvider(.unavailable)) {
            XCTAssertThrowsError(
                try session.receive(try fixture("session/frames/05_responder_bind.bin"))
            ) { rejection = $0 }
        }
        let error = try XCTUnwrap(rejection as? PopopxPECSNoiseError)
        guard case .bindInvalid = error else {
            return XCTFail("expected bindInvalid, got \(error)")
        }

        // Control: the same transcript passes the gate when the core is back.
        XCTAssertTrue(PopopxPECSIdentityGate.isEligible(device.publicKey))
        let control = try XCTUnwrap(PopopxPECSNoiseSession(
            owner: owner,
            devicePublicKey: device.publicKey,
            ephemeralSeed: ephemeral
        ))
        _ = try control.start()
        _ = try control.receive(try fixture("session/frames/02_responder_msg2.bin"))
        XCTAssertNoThrow(try control.receive(try fixture("session/frames/05_responder_bind.bin")))
    }

    func testOwnerSeedDerivedKeysAreEligible() {
        for firstByte: UInt8 in [0x00, 0x01, 0x21, 0x41, 0xFF] {
            let identity = PopopxPECSOwnerIdentity(
                seed: Data((0..<32).map { firstByte &+ UInt8($0) })
            )!
            XCTAssertTrue(
                PopopxPECSIdentityGate.isEligible(identity.publicKey),
                String(format: "seed 0x%02x", firstByte)
            )
        }
    }

    // MARK: - Helpers

    private func identity(_ firstSeedByte: UInt8) -> PopopxPECSOwnerIdentity {
        PopopxPECSOwnerIdentity(
            seed: Data((0..<32).map { firstSeedByte &+ UInt8($0) })
        )!
    }
}

private struct FixedVerdictProvider: PopopxPECSIdentityProviding {
    private let value: PopopxPECSIdentityVerdict

    init(_ value: PopopxPECSIdentityVerdict) {
        self.value = value
    }

    func verdict(for publicKey: Data) -> PopopxPECSIdentityVerdict {
        value
    }
}
