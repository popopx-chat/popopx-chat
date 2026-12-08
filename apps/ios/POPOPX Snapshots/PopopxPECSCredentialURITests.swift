import CryptoKit
import PopopxPECSCore
import XCTest
@testable import POPOPX

/// Credential URI (`popopx://cred?v=1&c=…`) conformance against the
/// C-authored corpus in `tests/interop/credential-uri/`.
///
/// The corpus is produced by `scripts/interop/cred_uri_gen.c` linked against
/// a fresh out-of-tree `libpecs.a` from the Embedded checkout pinned in
/// `manifest.json` — every rc asserted below was measured from the C core
/// (`popopx_pair_cred_uri` / `popopx_pair_cred_from_uri` /
/// `popopx_credential_verify`), not hand-computed. Regeneration is
/// deterministic (`ZERO_AR_DATE=1`); see
/// `tests/interop/credential-uri/PROVENANCE.md`.
final class PopopxPECSCredentialURITests: XCTestCase {

    // apps/ios/POPOPX Snapshots/<this file> → repo root → tests/interop
    private static let corpusRoot = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .appendingPathComponent("tests/interop/credential-uri")

    private func corpus(_ name: String) throws -> Data {
        try Data(contentsOf: Self.corpusRoot.appendingPathComponent(name))
    }

    private func manifest() throws -> [String: Any] {
        try XCTUnwrap(
            try JSONSerialization.jsonObject(with: corpus("manifest.json")) as? [String: Any]
        )
    }

    private func vectors() throws -> [[String: Any]] {
        let object = try XCTUnwrap(
            try JSONSerialization.jsonObject(
                with: corpus("credential-uri-vectors.json")
            ) as? [String: Any]
        )
        return try XCTUnwrap(object["vectors"] as? [[String: Any]])
    }

    private func vector(_ id: String) throws -> [String: Any] {
        try XCTUnwrap(vectors().first { ($0["id"] as? String) == id }, id)
    }

    private func hex(_ string: Any?, _ message: String) throws -> Data {
        try XCTUnwrap(Data(popopxPECSHex: try XCTUnwrap(string as? String)), message)
    }

    /// The protocol rc a typed failure maps to; nil for the transport-only
    /// failures that are framed before a C call.
    private func coreRc(_ error: Error) -> Int? {
        if let credentialError = error as? PopopxPECSCredentialVerifyError {
            return credentialError.coreRc
        }
        if let uriError = error as? PopopxPECSCredentialURIError {
            return uriError.coreRc
        }
        return nil
    }

    // MARK: - Manifest

    func testManifestPinsTheMeasuredOracle() throws {
        let manifest = try manifest()
        XCTAssertEqual(manifest["schema_version"] as? Int, 1)
        XCTAssertEqual(manifest["profile"] as? String, "POPOPX_MOBILE_PROFILE_V0_3")
        XCTAssertEqual(manifest["contract"] as? String, "CREDENTIAL_URI")
        XCTAssertEqual(manifest["vector_count"] as? Int, 37)
        XCTAssertEqual(manifest["positive_count"] as? Int, 10)
        XCTAssertEqual(manifest["negative_count"] as? Int, 27)

        let digest = try XCTUnwrap(manifest["digest"] as? [String: Any])
        XCTAssertEqual(
            digest["vectors_sha256"] as? String,
            Data(SHA256.hash(data: try corpus("credential-uri-vectors.json"))).popopxPECSHex
        )
        // The checkout HEAD the oracle was built from. It is the child of
        // the `31ed6e5` contract baseline that published the golden-vector
        // corpus; `git diff 31ed6e5 1ecd14e -- core include` is empty and
        // both commits build the same ZERO_AR_DATE archive, so the measured
        // bytes are the baseline's.
        XCTAssertEqual(
            manifest["embedded_commit"] as? String,
            "1ecd14e44bca445886cb927f1d76bdc41e12631e"
        )
        XCTAssertEqual(
            manifest["oracle_archive_sha256"] as? String,
            "479ba9855e41f36c1c02e7ea8b933e2cbf3a0b666032b5440c34d6b9fe0862ad"
        )
    }

    // MARK: - Corpus conformance

    func testEveryCorpusVectorMatchesItsMeasuredVerdict() throws {
        let vectors = try vectors()
        XCTAssertEqual(vectors.count, 37)
        for vector in vectors {
            let id = try XCTUnwrap(vector["id"] as? String)
            let layer = try XCTUnwrap(vector["input_layer"] as? String, id)
            let raw = try hex(vector["raw_input_hex"], id)
            XCTAssertEqual(raw.count, vector["raw_input_len"] as? Int, id)
            XCTAssertEqual(
                Data(SHA256.hash(data: raw)).popopxPECSHex,
                vector["raw_input_sha256"] as? String,
                id
            )

            switch layer {
            case "CREDENTIAL_BYTES":
                let rc = try XCTUnwrap(vector["expected_encode_rc"] as? Int, id)
                if rc == Int(POPOPX_OK) {
                    let uri = try PopopxPECSCredentialURI.make(uriFor: raw)
                    XCTAssertEqual(uri, vector["expected_uri"] as? String, id)
                } else {
                    XCTAssertThrowsError(
                        try PopopxPECSCredentialURI.make(uriFor: raw), id
                    ) { error in
                        XCTAssertEqual(self.coreRc(error), rc, id)
                    }
                }

            case "URI_BYTES":
                let parseRc = try XCTUnwrap(vector["expected_parse_rc"] as? Int, id)
                guard parseRc == Int(POPOPX_OK) else {
                    XCTAssertThrowsError(
                        try PopopxPECSCredentialURI.parse(uriBytes: raw), id
                    ) { error in
                        XCTAssertEqual(self.coreRc(error), parseRc, id)
                    }
                    continue
                }
                let parsed = try PopopxPECSCredentialURI.parse(uriBytes: raw)
                guard let verifyRc = vector["expected_verify_rc"] as? Int else {
                    continue
                }
                let anchor = try hex(vector["trust_anchor_hex"], id)
                let now = Int64(try XCTUnwrap(vector["now_s"] as? Int, id))
                if verifyRc == Int(POPOPX_OK) {
                    let verified = try parsed.verify(anchor: anchor, nowSeconds: now)
                    XCTAssertEqual(verified.subject.count, 32, id)
                } else {
                    XCTAssertThrowsError(
                        try parsed.verify(anchor: anchor, nowSeconds: now), id
                    ) { error in
                        XCTAssertEqual(self.coreRc(error), verifyRc, id)
                    }
                }

            case "SIGNED_CREDENTIAL_BYTES":
                let verifyRc = try XCTUnwrap(vector["expected_verify_rc"] as? Int, id)
                let anchor = try hex(vector["trust_anchor_hex"], id)
                let now = Int64(try XCTUnwrap(vector["now_s"] as? Int, id))
                if verifyRc == Int(POPOPX_OK) {
                    let verified = try PopopxPECSBinaryCredential.verifyTyped(
                        raw, anchor: anchor, now: now
                    )
                    XCTAssertEqual(verified.subject.count, 32, id)
                } else {
                    XCTAssertThrowsError(
                        try PopopxPECSBinaryCredential.verifyTyped(
                            raw, anchor: anchor, now: now
                        ), id
                    ) { error in
                        XCTAssertEqual(self.coreRc(error), verifyRc, id)
                    }
                }

            case "URI_BYTES_WITH_NUL":
                // Not executable inside the C core (a C string truncates at
                // NUL); the Swift transport frames it as valueInvalid before
                // calling the parser at all.
                XCTAssertEqual(vector["executable_in_core"] as? Bool, false, id)
                XCTAssertEqual(vector["expected_swift_error"] as? String, "valueInvalid", id)
                XCTAssertThrowsError(
                    try PopopxPECSCredentialURI.parse(uriBytes: raw), id
                ) { error in
                    XCTAssertEqual(error as? PopopxPECSCredentialURIError, .valueInvalid, id)
                }

            default:
                XCTFail("unhandled input layer \(layer) in vector \(id)")
            }
        }
    }

    /// The canonical record in the URI corpus is the same signed credential
    /// the binary corpus pins, and the published URI round-trips to it.
    func testCanonicalRecordIsTheSharedCredentialFixture() throws {
        let canonical = try vector("encode_canonical")
        let record = try hex(canonical["raw_input_hex"], "encode_canonical")
        let fixture = try Data(contentsOf: Self.corpusRoot
            .deletingLastPathComponent()
            .appendingPathComponent("credential/valid.bin"))
        XCTAssertEqual(record, fixture)

        let uri = try XCTUnwrap(canonical["expected_uri"] as? String)
        XCTAssertEqual(try PopopxPECSCredentialURI.parse(uri: uri).record, fixture)
        XCTAssertEqual(try PopopxPECSCredentialURI.make(uriFor: fixture), uri)
    }

    // MARK: - Pairing bindings

    /// `popopx_pair_respond`: a credential may only be emitted for the offer
    /// whose peer key it certifies. The completion side re-checks the same
    /// binding after verification.
    func testRespondBindsTheCredentialToTheOfferSubject() throws {
        let record = try hex(try vector("encode_canonical")["raw_input_hex"], "record")
        let keys = try XCTUnwrap(try manifest()["keys"] as? [String: Any])
        let subject = try hex(keys["subject_public_key_hex"], "subject")
        let other = Data(repeating: 0x51, count: 32)

        let matching = PopopxPECSOffer(
            record: Data(repeating: 0, count: 121),
            peerPublicKey: subject,
            nonce: Data(repeating: 0, count: 16),
            notAfter: 0,
            rawURI: ""
        )
        XCTAssertEqual(
            try PopopxPECSCredentialURI.respond(credential: record, to: matching),
            try PopopxPECSCredentialURI.make(uriFor: record)
        )

        let mismatched = PopopxPECSOffer(
            record: Data(repeating: 0, count: 121),
            peerPublicKey: other,
            nonce: Data(repeating: 0, count: 16),
            notAfter: 0,
            rawURI: ""
        )
        XCTAssertThrowsError(
            try PopopxPECSCredentialURI.respond(credential: record, to: mismatched)
        ) { error in
            XCTAssertEqual(error as? PopopxPECSCredentialVerifyError, .subjectMismatch)
        }
    }

    /// `popopx_pairing_complete`: verify first, bind second — a credential
    /// that verifies against the anchor still fails when the subject is not
    /// the peer key the session is bound to.
    func testVerifyChecksTheExpectedSubjectAfterTheSignature() throws {
        let uri = try XCTUnwrap(try vector("encode_canonical")["expected_uri"] as? String)
        let parsed = try PopopxPECSCredentialURI.parse(uri: uri)
        let keys = try XCTUnwrap(try manifest()["keys"] as? [String: Any])
        let issuer = try hex(keys["issuer_public_key_hex"], "issuer")
        let subject = try hex(keys["subject_public_key_hex"], "subject")

        XCTAssertNoThrow(
            try parsed.verify(anchor: issuer, expectedSubject: subject, nowSeconds: 1_790_000_000)
        )
        XCTAssertThrowsError(
            try parsed.verify(
                anchor: issuer,
                expectedSubject: Data(repeating: 0x51, count: 32),
                nowSeconds: 1_790_000_000
            )
        ) { error in
            XCTAssertEqual(error as? PopopxPECSCredentialVerifyError, .subjectMismatch)
        }
    }
}
