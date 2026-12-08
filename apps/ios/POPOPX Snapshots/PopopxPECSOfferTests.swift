import CryptoKit
import XCTest
@testable import POPOPX

/// Round I-C2-B: the iOS offer path executes the published v0.3 corpus
/// (`tests/interop/offer/offer-vectors.json`, byte-identical to the pinned
/// Embedded snapshot, digest `278e014a…`) through the strict Swift pipeline
/// and must land every branch on the same rc the C core produces.
///
/// The runner never rewrites a vector and never derives an expected value:
/// inputs are the corpus's raw bytes, expectations are its `expected_*`
/// fields, and the shared C core is the only crypto authority involved.
/// `executable_in_core == false` rows are transport declarations — they are
/// counted separately and never reported as executed.
final class PopopxPECSOfferTests: XCTestCase {

    // MARK: - Corpus fixtures

    private struct Corpus: Decodable {
        let vectors: [Vector]
    }

    private struct Identity: Decodable {
        let peer_pub_hex: String
        let pairing_id_hex: String
        let offer_nonce_hash_hex: String
    }

    private struct Vector: Decodable {
        let id: String
        let category: String
        let input_layer: String
        let executable_in_core: Bool
        let now_s: Int64
        let raw_input_hex: String
        let raw_input_len: Int
        let raw_input_sha256: String
        let expected_parse: String
        let expected_signature: String
        let expected_identity_binding: String
        let expected_final_result: String
        let expected_error: String
        let expected_core_rc: Int?
        let expected_core_rc_name: String?
        let expected_identity: Identity?
        let description: String
    }

    private struct Manifest: Decodable {
        struct Digest: Decodable { let vectors_sha256: String }
        struct Trusted: Decodable { let device_public_key_hex: String }
        let embedded_commit: String
        let digest: Digest
        let vector_count: Int
        let positive_count: Int
        let negative_count: Int
        let core_executable_count: Int
        let transport_declared_count: Int
        let trusted_context: Trusted
    }

    // apps/ios/POPOPX Snapshots/<this file> → repo root
    private static let repoRoot = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()

    private static let corpusURL = repoRoot.appendingPathComponent("tests/interop/offer/offer-vectors.json")
    private static let manifestURL = repoRoot.appendingPathComponent("tests/interop/offer/manifest.json")
    private static let identityCorpusURL = repoRoot
        .appendingPathComponent("tests/interop/ed25519-identity-eligibility/vectors.tsv")

    /// Pinned by the vendored manifest and by the audit that re-found it.
    private static let corpusSHA256 =
        "278e014ae24984a6322a86106679cc135759a555258fb8b2911fece1e761f6c1"

    private func loadCorpus() throws -> Corpus {
        let data = try Data(contentsOf: Self.corpusURL)
        return try JSONDecoder().decode(Corpus.self, from: data)
    }

    private func loadManifest() throws -> Manifest {
        try JSONDecoder().decode(Manifest.self, from: Data(contentsOf: Self.manifestURL))
    }

    private func inputBytes(for vector: Vector) throws -> Data {
        if vector.raw_input_hex.isEmpty { return Data() }
        return try XCTUnwrap(
            Data(popopxPECSHex: vector.raw_input_hex),
            "\(vector.id): raw_input_hex"
        )
    }

    private enum Outcome {
        case success(PopopxPECSOffer)
        case failure(PopopxPECSOfferError)
    }

    private func run(_ vector: Vector, input: Data) -> Outcome {
        do {
            let offer: PopopxPECSOffer
            switch vector.input_layer {
            case "URI_BYTES":
                offer = try PopopxPECSOffer.parse(uriBytes: input, nowSeconds: vector.now_s)
            case "SIGNED_OFFER_BYTES":
                offer = try PopopxPECSOffer.parse(recordBytes: input, nowSeconds: vector.now_s)
            case "GATT_CHARACTERISTIC_BYTES":
                offer = try PopopxPECSOffer.parse(transportBytes: input, nowSeconds: vector.now_s)
            default:
                XCTFail("\(vector.id): unknown input layer \(vector.input_layer)")
                return .failure(.coreUnavailable)
            }
            return .success(offer)
        } catch let error as PopopxPECSOfferError {
            return .failure(error)
        } catch {
            XCTFail("\(vector.id): error outside the taxonomy: \(error)")
            return .failure(.coreUnavailable)
        }
    }

    /// The corpus's `expected_error` vocabulary is the client taxonomy; this
    /// maps each parser case onto it so a vector can check both the class and
    /// the rc.
    private func corpusClass(_ error: PopopxPECSOfferError) -> String {
        switch error {
        case .uriInvalid, .unsupportedVersion, .invalidBase64URL:
            return "OFFER_URI_INVALID"
        case .valueInvalid:
            return "OFFER_VALUE_INVALID"
        case .inputTooLong:
            return "OFFER_INPUT_TOO_LONG"
        case .payloadLengthInvalid, .magicInvalid:
            return "OFFER_PAYLOAD_INVALID"
        case .signatureInvalid, .identityNotEligible, .publicKeyInvalid:
            // The corpus vocabulary has no parse-time identity class: every
            // post-decode crypto reject is SIGNATURE_INVALID (all rc −12),
            // and IDENTITY_MISMATCH is reserved for the pin stage after a
            // successful parse. The parser keeps the finer distinction; the
            // §5.4 separation tests assert it directly.
            return "OFFER_SIGNATURE_INVALID"
        case .expired:
            return "OFFER_EXPIRED"
        case .coreUnavailable:
            return "OFFER_UNAVAILABLE"
        }
    }

    // MARK: - Provenance

    func testCorpusMatchesPinnedDigestAndCounts() throws {
        let corpusData = try Data(contentsOf: Self.corpusURL)
        let digest = Data(SHA256.hash(data: corpusData)).popopxPECSHex
        XCTAssertEqual(digest, Self.corpusSHA256)

        let manifest = try loadManifest()
        XCTAssertEqual(manifest.digest.vectors_sha256, Self.corpusSHA256)
        XCTAssertEqual(manifest.embedded_commit, "d3d5c78362d8c6e15f3b8d80cfb8ebd0b7459e11")
        XCTAssertEqual(manifest.vector_count, 47)
        XCTAssertEqual(manifest.positive_count, 8)
        XCTAssertEqual(manifest.negative_count, 39)
        XCTAssertEqual(manifest.core_executable_count, 44)
        XCTAssertEqual(manifest.transport_declared_count, 3)

        let corpus = try loadCorpus()
        XCTAssertEqual(corpus.vectors.count, manifest.vector_count)
    }

    // MARK: - §5.1–§5.4 corpus execution

    func testCorpusExecutesEveryCoreVector() throws {
        let corpus = try loadCorpus()
        let manifest = try loadManifest()
        let trustedKey = try XCTUnwrap(Data(popopxPECSHex: manifest.trusted_context.device_public_key_hex))
        let trustedDeviceID = PopopxPECSDeviceID.make(publicKey: trustedKey)

        var executed = 0
        var declared = 0
        for vector in corpus.vectors {
            let input = try inputBytes(for: vector)
            XCTAssertEqual(input.count, vector.raw_input_len, "\(vector.id): raw_input_len")
            XCTAssertEqual(
                Data(SHA256.hash(data: input)).popopxPECSHex,
                vector.raw_input_sha256,
                "\(vector.id): raw_input_sha256"
            )

            guard vector.executable_in_core else {
                // Transport declarations (ATT read failure, link drop, NUL
                // framing) have no C-executable form; they are asserted
                // separately below and never counted as executed.
                declared += 1
                XCTAssertNil(vector.expected_core_rc, vector.id)
                continue
            }
            executed += 1

            switch run(vector, input: input) {
            case .success(let offer):
                XCTAssertEqual(vector.expected_core_rc, 0, vector.id)
                if vector.expected_error == "OFFER_IDENTITY_MISMATCH" {
                    // Parse succeeds; the rejection belongs to the pin stage.
                    XCTAssertEqual(vector.expected_final_result, "REJECT", vector.id)
                    XCTAssertEqual(vector.expected_identity_binding, "REJECT", vector.id)
                    XCTAssertNotEqual(
                        offer.derivedDeviceID,
                        trustedDeviceID,
                        "\(vector.id): mismatch vector must not derive the pinned id"
                    )
                } else {
                    XCTAssertEqual(vector.expected_error, "OFFER_OK", vector.id)
                    XCTAssertEqual(vector.expected_final_result, "ACCEPT", vector.id)
                    if vector.expected_identity_binding == "OK",
                       let identity = vector.expected_identity {
                        XCTAssertEqual(offer.peerPublicKey.popopxPECSHex, identity.peer_pub_hex, vector.id)
                        XCTAssertEqual(offer.binding?.pairingIDHex, identity.pairing_id_hex, vector.id)
                        XCTAssertEqual(
                            offer.binding?.offerNonceHashHex,
                            identity.offer_nonce_hash_hex,
                            vector.id
                        )
                    }
                }
            case .failure(let error):
                XCTAssertEqual(vector.expected_final_result, "REJECT", vector.id)
                XCTAssertEqual(corpusClass(error), vector.expected_error, vector.id)
                XCTAssertEqual(error.coreRc, vector.expected_core_rc, "\(vector.id): core rc")
            }
        }

        XCTAssertEqual(executed, manifest.core_executable_count)
        XCTAssertEqual(executed, 44)
        XCTAssertEqual(declared, manifest.transport_declared_count)
        XCTAssertEqual(declared, 3)
    }

    // MARK: - §5.4 identity eligibility vs signature

    private struct IdentityRow {
        let caseID: String
        let publicKey: Data
        let expectedReason: String
    }

    private func identityRows(caseIDs: Set<String>) throws -> [IdentityRow] {
        let text = try XCTUnwrap(String(data: try Data(contentsOf: Self.identityCorpusURL), encoding: .utf8))
        let lines = text.split(separator: "\n", omittingEmptySubsequences: true).map(String.init)
        return try lines.dropFirst().compactMap { line in
            let fields = line.components(separatedBy: "\t")
            guard fields.count == 11, caseIDs.contains(fields[0]) else { return nil }
            return IdentityRow(
                caseID: fields[0],
                publicKey: try XCTUnwrap(Data(popopxPECSHex: fields[3]), fields[0]),
                expectedReason: fields[6]
            )
        }
    }

    /// A torsion-subgroup point can carry a signature that mathematically
    /// verifies; the eligibility gate must still reject it, and it must reject
    /// it *as ineligible* rather than as a signature failure.
    func testIdentityGatePrecedesSignatureForTorsionKeys() throws {
        let rows = try identityRows(caseIDs: ["D1_mixed8_ground_sig", "G1_mixed2_ground_sig", "G3_mixed4_ground_sig"])
        XCTAssertEqual(rows.count, 3)

        for row in rows {
            XCTAssertEqual(row.expectedReason, "NOT_PRIME_ORDER", row.caseID)
            var record = Data([PopopxPECSOffer.magic])
            record.append(row.publicKey)
            record.append(Data(repeating: 0x5A, count: PopopxPECSOffer.nonceLength))
            record.append(Data(repeating: 0, count: 8))                       // not_after 0
            record.append(Data(repeating: 0, count: PopopxPECSOffer.signatureLength)) // dummy sig

            XCTAssertThrowsError(try PopopxPECSOffer.parse(recordBytes: record, nowSeconds: 0)) { error in
                XCTAssertEqual(
                    error as? PopopxPECSOfferError,
                    .identityNotEligible(reason: .notPrimeOrder),
                    "\(row.caseID): eligibility must win over signature"
                )
            }
        }
    }

    /// The positive control for the test above: an eligible key with the same
    /// dummy signature gets past the gate and fails at verification — the
    /// separation exists in both directions.
    func testEligibleKeyWithDummySignatureReportsSignatureInvalid() throws {
        let row = try XCTUnwrap(identityRows(caseIDs: ["A1_prime_key_valid_sig"]).first)
        var record = Data([PopopxPECSOffer.magic])
        record.append(row.publicKey)
        record.append(Data(repeating: 0x5A, count: PopopxPECSOffer.nonceLength))
        record.append(Data(repeating: 0, count: 8))
        record.append(Data(repeating: 0, count: PopopxPECSOffer.signatureLength))

        XCTAssertThrowsError(try PopopxPECSOffer.parse(recordBytes: record, nowSeconds: 0)) { error in
            XCTAssertEqual(error as? PopopxPECSOfferError, .signatureInvalid)
        }
    }

    func testIdentityPointReportsIdentityNotEligible() throws {
        let row = try XCTUnwrap(identityRows(caseIDs: ["B1_identity_forged"]).first)
        var record = Data([PopopxPECSOffer.magic])
        record.append(row.publicKey)
        record.append(Data(repeating: 0x5A, count: PopopxPECSOffer.nonceLength))
        record.append(Data(repeating: 0, count: 8))
        record.append(Data(repeating: 0, count: PopopxPECSOffer.signatureLength))

        XCTAssertThrowsError(try PopopxPECSOffer.parse(recordBytes: record, nowSeconds: 0)) { error in
            XCTAssertEqual(error as? PopopxPECSOfferError, .identityNotEligible(reason: .identity))
        }
    }

    // MARK: - §5.5 expiration

    func testExpirationBoundary() throws {
        let corpus = try loadCorpus()
        let vector = try XCTUnwrap(corpus.vectors.first { $0.id == "positive_expiry_future_uri" })
        let input = try inputBytes(for: vector)

        // not_after is 2000000000 in this vector; expiry fires only on `>`.
        XCTAssertNoThrow(try PopopxPECSOffer.parse(uriBytes: input, nowSeconds: 1999999999))
        XCTAssertNoThrow(try PopopxPECSOffer.parse(uriBytes: input, nowSeconds: 2000000000))
        XCTAssertNoThrow(try PopopxPECSOffer.parse(uriBytes: input, nowSeconds: 0))
        XCTAssertThrowsError(try PopopxPECSOffer.parse(uriBytes: input, nowSeconds: 2000000001)) { error in
            XCTAssertEqual(error as? PopopxPECSOfferError, .expired)
        }
    }

    func testOfferWithoutNotAfterNeverExpires() throws {
        let corpus = try loadCorpus()
        let vector = try XCTUnwrap(corpus.vectors.first { $0.id == "positive_canonical_offer" })
        let input = try inputBytes(for: vector)
        XCTAssertNoThrow(try PopopxPECSOffer.parse(recordBytes: input, nowSeconds: Int64.max))
        XCTAssertEqual(try PopopxPECSOffer.parse(recordBytes: input, nowSeconds: 123).notAfter, 0)
    }

    // MARK: - §5.6 BLE transport framing

    func testTransportFramingRules() throws {
        let corpus = try loadCorpus()
        func vector(_ id: String) throws -> Vector {
            try XCTUnwrap(corpus.vectors.first { $0.id == id })
        }

        let empty = try vector("negative_empty_value")
        XCTAssertEqual(empty.raw_input_len, 0)
        if case .failure(let error) = run(empty, input: Data()) {
            XCTAssertEqual(error, .uriInvalid)
            XCTAssertEqual(error.coreRc, -1)
        } else {
            XCTFail("empty GATT value must not parse")
        }

        // Embedded NUL is not representable to the C parser; rejected in
        // framing (the corpus's VALUE_INVALID declaration).
        let nul = try vector("negative_trailing_nul")
        if case .failure(let error) = run(nul, input: try inputBytes(for: nul)) {
            XCTAssertEqual(error, .valueInvalid)
            XCTAssertNil(error.coreRc, "framing rejections carry no C rc")
        } else {
            XCTFail("NUL-terminated value must not parse")
        }

        // Over the 288-byte URI bound the framing rejects before the parser.
        let oversized = try vector("negative_value_300_bytes")
        if case .failure(let error) = run(oversized, input: try inputBytes(for: oversized)) {
            XCTAssertEqual(error, .inputTooLong)
            XCTAssertEqual(error.coreRc, -5)
        } else {
            XCTFail("300-byte value must not parse")
        }
    }

    // MARK: - Strictness properties (§5.1)

    func testNoNormalizationNoTrimming() throws {
        let corpus = try loadCorpus()
        let canonical = try inputBytes(for: XCTUnwrap(corpus.vectors.first { $0.id == "positive_canonical_uri" }))

        // Whitespace is never trimmed from a transported value.
        XCTAssertThrowsError(try PopopxPECSOffer.parse(transportBytes: Data([0x20]) + canonical, nowSeconds: 0)) {
            XCTAssertEqual(($0 as? PopopxPECSOfferError)?.coreRc, -1)
        }
        // A trailing newline extends the payload past the 121-byte bound.
        XCTAssertThrowsError(try PopopxPECSOffer.parse(transportBytes: canonical + Data([0x0A]), nowSeconds: 0)) {
            XCTAssertEqual($0 as? PopopxPECSOfferError, .inputTooLong)
        }
        // Percent-decoding is never applied.
        var percent = canonical
        let marker = try XCTUnwrap(percent.range(of: Data([0x75, 0x4F])))  // "uO" inside the payload
        percent[marker.lowerBound] = UInt8(ascii: "%")
        XCTAssertThrowsError(try PopopxPECSOffer.parse(uriBytes: percent, nowSeconds: 0)) {
            XCTAssertEqual(($0 as? PopopxPECSOfferError)?.coreRc, -1)
        }
    }

    func testUnsupportedVersionIsDistinctButRejected() throws {
        let corpus = try loadCorpus()
        let canonical = try inputBytes(for: XCTUnwrap(corpus.vectors.first { $0.id == "positive_canonical_uri" }))
        let v2 = try XCTUnwrap(String(data: canonical, encoding: .utf8))
            .replacingOccurrences(of: "v=1&", with: "v=2&")
        XCTAssertThrowsError(try PopopxPECSOffer.parse(uri: v2, nowSeconds: 0)) {
            XCTAssertEqual($0 as? PopopxPECSOfferError, .unsupportedVersion)
            XCTAssertEqual(($0 as? PopopxPECSOfferError)?.coreRc, -1)
        }
    }

    // MARK: - Request factory and legacy isolation

    func testFactoryCarriesSignedNotAfterIntoTheRequest() throws {
        let corpus = try loadCorpus()
        for id in ["positive_canonical_uri", "positive_expiry_future_uri"] {
            let vector = try XCTUnwrap(corpus.vectors.first { $0.id == id })
            let identity = try XCTUnwrap(vector.expected_identity)
            let offer = try PopopxPECSOffer.parse(uriBytes: try inputBytes(for: vector), nowSeconds: vector.now_s)
            let request = PopopxPECSPairRequest(offer: offer)

            XCTAssertEqual(request.deviceID, PopopxPECSDeviceID.make(publicKey: offer.peerPublicKey))
            XCTAssertEqual(request.publicKey.popopxPECSHex, identity.peer_pub_hex)
            XCTAssertEqual(request.nonce.count, PopopxPECSOffer.nonceLength * 2)
            let raw = try inputBytes(for: vector)
            XCTAssertEqual(request.notAfter, offer.notAfter)
            XCTAssertEqual(request.transports, ["ble"])
            XCTAssertEqual(request.raw, try XCTUnwrap(String(data: raw, encoding: .utf8)))

            let binding = try XCTUnwrap(request.challengeBinding)
            XCTAssertEqual(binding.pairingIDHex, identity.pairing_id_hex, id)
            XCTAssertEqual(binding.offerNonceHashHex, identity.offer_nonce_hash_hex, id)
        }
    }

    func testLegacyParserNeverAcceptsABinaryOffer() throws {
        let corpus = try loadCorpus()
        let uri = try XCTUnwrap(String(
            data: try inputBytes(for: XCTUnwrap(corpus.vectors.first { $0.id == "positive_canonical_uri" })),
            encoding: .utf8
        ))
        XCTAssertNil(PopopxPECSPairRequest(legacyText: uri), "d= must not fall into the pk/n parser")
    }

    func testPinMismatchIsDetectedAfterSuccessfulParse() throws {
        let corpus = try loadCorpus()
        let manifest = try loadManifest()
        let trusted = try XCTUnwrap(Data(popopxPECSHex: manifest.trusted_context.device_public_key_hex))
        let trustedDeviceID = PopopxPECSDeviceID.make(publicKey: trusted)
        let mismatch = try XCTUnwrap(corpus.vectors.first { $0.id == "negative_identity_mismatch" })

        let offer = try PopopxPECSOffer.parse(uriBytes: try inputBytes(for: mismatch), nowSeconds: mismatch.now_s)
        let request = PopopxPECSPairRequest(offer: offer)
        // A stored device ID continues to pin the fleet identity.
        XCTAssertNotEqual(request.deviceID, trustedDeviceID)
    }

    // MARK: - Funnel routing

    @MainActor
    func testFunnelRoutesStrictBeforeLegacy() throws {
        let corpus = try loadCorpus()
        let uri = try XCTUnwrap(String(
            data: try inputBytes(for: XCTUnwrap(corpus.vectors.first { $0.id == "positive_canonical_uri" })),
            encoding: .utf8
        ))
        let inbox = PopopxPECSPairInbox.shared
        defer { inbox.pending = nil }
        inbox.pending = nil

        XCTAssertTrue(inbox.handleScanned(text: uri))
        XCTAssertEqual(inbox.pending?.request.nonce.count, PopopxPECSOffer.nonceLength * 2)

        // A deep link of the same offer reaches the same place.
        inbox.pending = nil
        XCTAssertTrue(inbox.handleURLOpen(try XCTUnwrap(URL(string: uri))))
        XCTAssertNotNil(inbox.pending?.request)

        // The legacy query format still routes through the legacy parser.
        inbox.pending = nil
        let legacy = "popopx://pair?v=1&pk=ed25519:\(try XCTUnwrap(Data(popopxPECSHex: "ed54a59fb1ac3a51239351362941b868e85a60e3d7b2485d828821dc7a69c279")).popopxBase64URL)&n=0011223344556677"
        XCTAssertTrue(inbox.handleScanned(text: legacy))
        XCTAssertNil(inbox.pending?.request.challengeBinding, "8-byte legacy nonce keeps the v1 grant body")

        // Rejects: v2 and a malformed d= payload. The funnel evaluates expiry
        // against the real clock, so the corpus's synthetic-clock expired
        // vector is not a valid funnel input — expiry is asserted at the
        // parser seam in testExpirationBoundary.
        inbox.pending = nil
        let v2 = uri.replacingOccurrences(of: "v=1&", with: "v=2&")
        XCTAssertFalse(inbox.handleScanned(text: v2))
        XCTAssertFalse(inbox.handleScanned(text: "popopx://pair?v=1&d=AAAA"))
    }
}
