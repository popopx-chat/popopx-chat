import CryptoKit
import XCTest
@testable import POPOPX
@testable import POPOPXChat

/// Pins `popopx.tips.v1` to the Android vectors: Ed25519-signed creator manifest, the payer's
/// receipt declaration, the relay compute ticket, the compute-tip power gate and artifact bounds.
final class PopopxTipsWireTests: XCTestCase {

    // MARK: - Helpers

    private func b64(_ data: Data) -> String {
        PopopxWireBase64.encodeUnpadded(data)
    }

    private struct ManifestFixture {
        let key: Curve25519.Signing.PrivateKey
        let publicKey: String
        let manifest: PopopxCreatorManifest
        let data: Data
    }

    private func makeManifest(
        key: Curve25519.Signing.PrivateKey = Curve25519.Signing.PrivateKey(),
        generatedAt: String = "2026-12-14T09:00:00Z",
        nodeId: String = "node-1",
        btc: String = "bc1qexampleaddress0000000000000000000000000",
        lightning: String = "creator@example.org",
        btcpay: String = "https://pay.example.org/apps/1/pos"
    ) throws -> ManifestFixture {
        let publicKey = b64(key.publicKey.rawRepresentation)
        let unsigned = PopopxCreatorManifest(
            schema: PopopxTipsWire.manifestSchemaIdentifier, generatedAt: generatedAt,
            nodeId: nodeId, publicKey: publicKey, btc: btc, lightning: lightning,
            btcpay: btcpay, signature: "c2ln"
        )
        let body = PopopxTipsWire.canonicalManifestBody(unsigned)
        let signature = b64(try key.signature(for: body))
        let manifest = PopopxCreatorManifest(
            schema: unsigned.schema, generatedAt: generatedAt, nodeId: nodeId,
            publicKey: publicKey, btc: btc, lightning: lightning, btcpay: btcpay,
            signature: signature
        )
        var json = try XCTUnwrap(String(data: body, encoding: .utf8))
        json.removeLast()
        json += ",\"signature\":\"\(signature)\"}"
        return ManifestFixture(
            key: key, publicKey: publicKey, manifest: manifest, data: Data(json.utf8)
        )
    }

    private func mutated(_ data: Data, _ change: (inout [String: Any]) -> Void) throws -> Data {
        var object = try XCTUnwrap(
            try JSONSerialization.jsonObject(with: data, options: []) as? [String: Any]
        )
        change(&object)
        return try JSONSerialization.data(withJSONObject: object, options: [])
    }

    // MARK: - Pinned canonical vectors

    func testPinnedManifestBodyVector() throws {
        let fixture = try makeManifest()
        let expected = "{\"btc\":\"bc1qexampleaddress0000000000000000000000000\",\"btcpay\":\"https://pay.example.org/apps/1/pos\",\"generatedAt\":\"2026-12-14T09:00:00Z\",\"lightning\":\"creator@example.org\",\"nodeId\":\"node-1\",\"publicKey\":\"\(fixture.publicKey)\",\"schema\":\"popopx.tips.manifest.v1\"}"
        XCTAssertEqual(
            String(data: PopopxTipsWire.canonicalManifestBody(fixture.manifest), encoding: .utf8),
            expected
        )
    }

    func testPinnedReceiptBodyVector() {
        let receipt = PopopxTipsWire.receipt(
            reference: "4E4F2EA3", scheme: .lightning, amountSats: 5_000,
            videoId: "video-abc", claimedAtMs: 1_766_000_000_000
        )
        XCTAssertEqual(receipt.schema, "popopx.tips.receipt.v1")
        XCTAssertEqual(
            String(data: PopopxTipsWire.canonicalReceiptBody(receipt), encoding: .utf8),
            "{\"amountSats\":5000,\"claimedAtMs\":1766000000000,\"reference\":\"4E4F2EA3\",\"schema\":\"popopx.tips.receipt.v1\",\"scheme\":\"lightning\",\"videoId\":\"video-abc\"}"
        )
    }

    func testPinnedTicketBodyVector() throws {
        let ticket = try XCTUnwrap(PopopxTipsWire.relayTicket(
            bytes: 2_097_152, seconds: 600, endedAtMs: 1_766_000_000_000
        ))
        XCTAssertEqual(
            String(data: PopopxTipsWire.canonicalTicketBody(ticket), encoding: .utf8),
            "{\"bytes\":2097152,\"endedAtMs\":1766000000000,\"kind\":\"relay\",\"schema\":\"popopx.tips.compute.v1\",\"startedAtMs\":1765999400000}"
        )
    }

    // MARK: - Manifest parse and verify

    func testManifestParseVerifyAndRoutes() throws {
        let fixture = try makeManifest()
        guard case let .accepted(manifest) = PopopxTipsWire.verify(bytes: fixture.data, trustedPublicKey: nil) else {
            return XCTFail("valid manifest must verify")
        }
        XCTAssertEqual(manifest, fixture.manifest)
        XCTAssertEqual(manifest.routes, [.btc, .lightning, .btcpay])
        XCTAssertEqual(manifest.address(for: .btc), fixture.manifest.btc)
        XCTAssertEqual(manifest.address(for: .lightning), fixture.manifest.lightning)
        XCTAssertEqual(manifest.address(for: .btcpay), fixture.manifest.btcpay)
        XCTAssertEqual(
            PopopxTipsWire.verify(bytes: fixture.data, trustedPublicKey: fixture.publicKey),
            .accepted(fixture.manifest)
        )
        XCTAssertEqual(
            PopopxTipsWire.verify(bytes: fixture.data, trustedPublicKey: b64(Data(repeating: 7, count: 32))),
            .refused(.keyMismatch)
        )

        let lightningOnly = try makeManifest(btc: "", btcpay: "")
        guard case let .accepted(partial) = PopopxTipsWire.verify(bytes: lightningOnly.data, trustedPublicKey: nil) else {
            return XCTFail("single-route manifest must verify")
        }
        XCTAssertEqual(partial.routes, [.lightning])
        XCTAssertEqual(partial.address(for: .btc), "")
        XCTAssertEqual(partial.address(for: .btcpay), "")
    }

    func testManifestShapeRefusals() throws {
        let fixture = try makeManifest()
        let cases: [(String, (inout [String: Any]) -> Void)] = [
            ("all routes empty", { $0["btc"] = ""; $0["lightning"] = ""; $0["btcpay"] = "" }),
            ("btcpay http", { $0["btcpay"] = "http://pay.example.org/apps/1" }),
            ("btcpay too short", { $0["btcpay"] = "https://" }),
            ("lightning no domain", { $0["lightning"] = "creator" }),
            ("lightning two at", { $0["lightning"] = "a@b@c" }),
            ("lightning whitespace", { $0["lightning"] = "creator@example .org" }),
            ("btc whitespace", { $0["btc"] = "bc1q example address 0000" }),
            ("btc too short", { $0["btc"] = "bc1qshort" }),
            ("generatedAt bad", { $0["generatedAt"] = "not-a-date" }),
            ("nodeId empty", { $0["nodeId"] = "" }),
            ("publicKey invalid", { $0["publicKey"] = "not base64!" }),
            ("signature empty", { $0["signature"] = "" }),
            ("extra key", { $0["bonus"] = "x" }),
            ("missing btc", { $0.removeValue(forKey: "btc") }),
        ]
        for (name, change) in cases {
            let data = try mutated(fixture.data, change)
            XCTAssertEqual(PopopxTipsWire.verify(bytes: data, trustedPublicKey: nil), .refused(.shape), name)
        }

        XCTAssertEqual(
            PopopxTipsWire.verify(
                bytes: try mutated(fixture.data) { $0["schema"] = "popopx.tips.manifest.v2" },
                trustedPublicKey: nil
            ),
            .refused(.schema)
        )
        XCTAssertEqual(
            PopopxTipsWire.verify(
                bytes: try mutated(fixture.data) { $0.removeValue(forKey: "schema") },
                trustedPublicKey: nil
            ),
            .refused(.schema)
        )
        XCTAssertEqual(
            PopopxTipsWire.verify(
                bytes: Data(repeating: 0x20, count: Int(PopopxTipsWire.maximumManifestBytes) + 1),
                trustedPublicKey: nil
            ),
            .refused(.malformedJSON)
        )
        XCTAssertEqual(
            PopopxTipsWire.verify(bytes: Data("nope".utf8), trustedPublicKey: nil),
            .refused(.malformedJSON)
        )
    }

    func testManifestTamperAndDirectVerifyRefusals() throws {
        let fixture = try makeManifest()
        let tamperedBtc = try mutated(fixture.data) { $0["btc"] = "bc1qtamperedaddress00000000000000000000000" }
        guard case let .accepted(decodedTampered) = PopopxTipsWire.parse(tamperedBtc) else {
            return XCTFail("shape still valid after address edit")
        }
        XCTAssertEqual(
            PopopxTipsWire.verify(manifest: decodedTampered, trustedPublicKey: nil),
            .refused(.signature)
        )
        XCTAssertEqual(
            PopopxTipsWire.verify(manifest: decodedTampered, trustedPublicKey: b64(Data(repeating: 1, count: 32))),
            .refused(.keyMismatch),
            "identity gate fires before the signature gate"
        )

        let emptyKey = PopopxCreatorManifest(
            schema: fixture.manifest.schema, generatedAt: fixture.manifest.generatedAt,
            nodeId: fixture.manifest.nodeId, publicKey: "", btc: fixture.manifest.btc,
            lightning: fixture.manifest.lightning, btcpay: fixture.manifest.btcpay,
            signature: fixture.manifest.signature
        )
        XCTAssertEqual(
            PopopxTipsWire.verify(manifest: emptyKey, trustedPublicKey: nil),
            .refused(.emptyKey)
        )
        let emptySig = PopopxCreatorManifest(
            schema: fixture.manifest.schema, generatedAt: fixture.manifest.generatedAt,
            nodeId: fixture.manifest.nodeId, publicKey: fixture.manifest.publicKey,
            btc: fixture.manifest.btc, lightning: fixture.manifest.lightning,
            btcpay: fixture.manifest.btcpay, signature: ""
        )
        XCTAssertEqual(
            PopopxTipsWire.verify(manifest: emptySig, trustedPublicKey: nil),
            .refused(.signature)
        )

        // Ed25519 signature over the manufacturer's body must not verify under another key.
        let otherKey = Curve25519.Signing.PrivateKey()
        let crossSigned = PopopxCreatorManifest(
            schema: fixture.manifest.schema, generatedAt: fixture.manifest.generatedAt,
            nodeId: fixture.manifest.nodeId, publicKey: fixture.manifest.publicKey,
            btc: fixture.manifest.btc, lightning: fixture.manifest.lightning,
            btcpay: fixture.manifest.btcpay,
            signature: b64(try otherKey.signature(for: PopopxTipsWire.canonicalManifestBody(fixture.manifest)))
        )
        XCTAssertEqual(
            PopopxTipsWire.verify(manifest: crossSigned, trustedPublicKey: nil),
            .refused(.signature)
        )
    }

    // MARK: - Ingest and snapshot

    func testIngestTofuRotationAndSnapshot() throws {
        let first = try makeManifest(nodeId: "node-1")
        guard case let .stored(snapshot) = PopopxTipsWire.ingest(
            data: first.data, current: nil, nowMs: 100
        ) else {
            return XCTFail("first manifest must store")
        }
        XCTAssertNil(snapshot.keyChangedAtMs)
        XCTAssertEqual(snapshot.manifest, first.manifest)

        // Same manifest replayed still stores (no recency gate on tips manifests).
        XCTAssertEqual(
            PopopxTipsWire.ingest(data: first.data, current: snapshot, nowMs: 200),
            .stored(snapshot)
        )

        let rotated = try makeManifest(nodeId: "node-1")
        guard case let .refused(.keyMismatch, stamped?) = PopopxTipsWire.ingest(
            data: rotated.data, current: snapshot, nowMs: 2_000
        ) else {
            return XCTFail("rotation must refuse with a stamped state")
        }
        XCTAssertEqual(stamped.keyChangedAtMs, 2_000)
        XCTAssertEqual(stamped.manifest, first.manifest)
        XCTAssertEqual(
            PopopxTipsWire.ingest(data: rotated.data, current: stamped, nowMs: 3_000),
            .refused(.keyMismatch, stamped)
        )

        let encoded = try XCTUnwrap(stamped.toJSON())
        let decoded = try XCTUnwrap(PopopxTipsSnapshot.fromJSON(encoded))
        XCTAssertEqual(decoded, stamped)
        let minimal = PopopxTipsSnapshot(manifest: first.manifest, keyChangedAtMs: nil)
        XCTAssertEqual(
            PopopxTipsSnapshot.fromJSON(try XCTUnwrap(minimal.toJSON())), minimal
        )
        XCTAssertNil(PopopxTipsSnapshot.fromJSON(
            try mutated(encoded) { $0["schema"] = "bad" }
        ))
    }

    // MARK: - Ticket, amount, size and gate vectors

    func testRelayTicketBounds() {
        XCTAssertNil(PopopxTipsWire.relayTicket(
            bytes: PopopxTipsWire.minimumTicketBytes - 1, seconds: 600, endedAtMs: 1_766_000_000_000
        ))
        XCTAssertNotNil(PopopxTipsWire.relayTicket(
            bytes: PopopxTipsWire.minimumTicketBytes, seconds: 600, endedAtMs: 1_766_000_000_000
        ))
        XCTAssertNil(PopopxTipsWire.relayTicket(bytes: 2_097_152, seconds: 0, endedAtMs: 1_766_000_000_000))
        XCTAssertNil(PopopxTipsWire.relayTicket(bytes: 2_097_152, seconds: -5, endedAtMs: 1_766_000_000_000))
        XCTAssertNil(PopopxTipsWire.relayTicket(bytes: 2_097_152, seconds: 600, endedAtMs: 0))
        XCTAssertNil(PopopxTipsWire.relayTicket(bytes: 2_097_152, seconds: 600, endedAtMs: 60_000))
        let ticket = PopopxTipsWire.relayTicket(bytes: 2_097_152, seconds: 600, endedAtMs: 600_001)
        XCTAssertEqual(ticket?.startedAtMs, 1)
        XCTAssertEqual(ticket?.kind, "relay")
        XCTAssertEqual(ticket?.schema, "popopx.tips.compute.v1")
    }

    func testBip21AndRelaySizeText() {
        XCTAssertEqual(PopopxTipsWire.bip21AmountText(sats: 1), "0.00000001")
        XCTAssertEqual(PopopxTipsWire.bip21AmountText(sats: 1_000), "0.00001")
        XCTAssertEqual(PopopxTipsWire.bip21AmountText(sats: 5_000), "0.00005")
        XCTAssertEqual(PopopxTipsWire.bip21AmountText(sats: 10_000), "0.0001")
        XCTAssertEqual(PopopxTipsWire.bip21AmountText(sats: 100_000_000), "1")
        XCTAssertEqual(PopopxTipsWire.bip21AmountText(sats: 150_000_000), "1.5")
        XCTAssertEqual(PopopxTipsWire.bip21AmountText(sats: 99_999_999), "0.99999999")
        XCTAssertEqual(PopopxTipsWire.bip21AmountText(sats: 0), "0")

        XCTAssertEqual(PopopxTipsWire.relaySizeText(bytes: 0), "0 B")
        XCTAssertEqual(PopopxTipsWire.relaySizeText(bytes: 1_023), "1023 B")
        XCTAssertEqual(PopopxTipsWire.relaySizeText(bytes: 1_024), "1 KB")
        XCTAssertEqual(PopopxTipsWire.relaySizeText(bytes: 1_048_575), "1023 KB")
        XCTAssertEqual(PopopxTipsWire.relaySizeText(bytes: 1_048_576), "1.0 MB")
        XCTAssertEqual(PopopxTipsWire.relaySizeText(bytes: 1_572_864), "1.5 MB")
        XCTAssertEqual(PopopxTipsWire.relaySizeText(bytes: 3_145_728), "3.0 MB")
    }

    func testComputeTipGateTruthTable() {
        typealias Status = PopopxComputeTipDeviceStatus
        typealias GateResult = PopopxComputeTipGateResult

        XCTAssertEqual(
            popopxComputeTipDecision(
                status: Status(onWifi: false, charging: true, batteryPercent: 100),
                confirmedLowBattery: true
            ),
            GateResult(decision: .ineligible, blocker: .notOnWiFi)
        )
        XCTAssertEqual(
            popopxComputeTipDecision(
                status: Status(onWifi: true, charging: true, batteryPercent: 10),
                confirmedLowBattery: false
            ),
            GateResult(decision: .eligible, blocker: nil)
        )
        XCTAssertEqual(
            popopxComputeTipDecision(
                status: Status(onWifi: true, charging: false, batteryPercent: 51),
                confirmedLowBattery: false
            ),
            GateResult(decision: .needsConfirmation, blocker: nil)
        )
        XCTAssertEqual(
            popopxComputeTipDecision(
                status: Status(onWifi: true, charging: false, batteryPercent: 51),
                confirmedLowBattery: true
            ),
            GateResult(decision: .eligible, blocker: nil)
        )
        XCTAssertEqual(
            popopxComputeTipDecision(
                status: Status(onWifi: true, charging: false, batteryPercent: 100),
                confirmedLowBattery: false
            ),
            GateResult(decision: .needsConfirmation, blocker: nil)
        )
        XCTAssertEqual(
            popopxComputeTipDecision(
                status: Status(onWifi: true, charging: false, batteryPercent: 50),
                confirmedLowBattery: true
            ),
            GateResult(decision: .ineligible, blocker: .notCharging)
        )
        XCTAssertEqual(
            popopxComputeTipDecision(
                status: Status(onWifi: true, charging: false, batteryPercent: nil),
                confirmedLowBattery: true
            ),
            GateResult(decision: .ineligible, blocker: .notCharging)
        )
        XCTAssertEqual(
            popopxComputeTipDecision(
                status: Status(onWifi: true, charging: false, batteryPercent: 30),
                confirmedLowBattery: false
            ),
            GateResult(decision: .ineligible, blocker: .notCharging)
        )
    }

    // MARK: - Artifact and builder helpers

    func testTipsArtifactAndReferences() {
        XCTAssertTrue(PopopxTipsWire.isArtifact(fileName: "manifest.json", byteCount: 1))
        XCTAssertTrue(PopopxTipsWire.isArtifact(
            fileName: "manifest.json", byteCount: PopopxTipsWire.maximumManifestBytes
        ))
        XCTAssertFalse(PopopxTipsWire.isArtifact(fileName: "manifest.json", byteCount: 0))
        XCTAssertFalse(PopopxTipsWire.isArtifact(
            fileName: "manifest.json", byteCount: PopopxTipsWire.maximumManifestBytes + 1
        ))
        XCTAssertFalse(PopopxTipsWire.isArtifact(fileName: "channels.json", byteCount: 10))
        XCTAssertTrue(PopopxChannelsInbox.isArtifact(fileName: "manifest.json", byteCount: 10))
        XCTAssertTrue(PopopxChannelsInbox.isArtifact(fileName: "channels.json", byteCount: 10))
        XCTAssertFalse(PopopxChannelsInbox.isArtifact(fileName: "tips.json", byteCount: 10))

        let allowed = Set("0123456789ABCDEF")
        for _ in 0..<12 {
            let reference = PopopxTipsWire.newReceiptReference()
            XCTAssertEqual(reference.count, 8)
            XCTAssertTrue(reference.allSatisfy { allowed.contains($0) }, reference)
        }
        XCTAssertNotNil(PopopxTipsWire.instantMillis("2026-12-14T09:00:00Z"))
        XCTAssertNotNil(PopopxTipsWire.instantMillis("2026-12-14T09:00:00.250Z"))
        XCTAssertNil(PopopxTipsWire.instantMillis("not-a-date"))
    }
}
