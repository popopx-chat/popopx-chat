import XCTest
@testable import POPOPX

/// Pins the PECS phone-side wire against the documented standard
/// (`popopx-embedded/docs/PECS-v1.0.md`) and the executable provisioning demo
/// (`popopx-embedded-web`). The literals below were produced by independent
/// references, not by this implementation:
///
/// - the fixture device key is the Ed25519 public key of the seed bytes
///   `0x21…0x40` (`Python cryptography`, RFC 8032); it must pass the shared
///   C core's Strategy 2 eligibility predicate before a pairing request
///   exists, so a raw seed-shaped byte string cannot stand in for it;
/// - the device ID comes from the provisioning demo's own `crockford()`
///   routine executed under Node (`crypto.createHash('sha256')` plus the
///   exact JS from `popopx-embedded-web/src/components/
///   ProvisioningDemo.tsx`) over those 32 public-key bytes; the node ID pin
///   is `LE64(SHA-256)` over the raw bytes `0x00…0x1f` (Node reference);
/// - the canonical JSON line is Python `json.dumps(sort_keys=True,
///   separators=(",", ":"), ensure_ascii=False)` — RFC 8785 in practice;
/// - the owner public key and issuer prefix come from Python `cryptography`'s
///   Ed25519 over the seed bytes `0x00…0x1f`, i.e. RFC 8032.
///
/// A drift in key order, escaping, base32 alphabet or signature domain fails
/// here before any device on a bench can notice.
final class PopopxPECSWireTests: XCTestCase {

    // MARK: - Fixtures

    private let seedBytes = Data((0..<32).map { UInt8($0) })
    /// Ed25519 public key of seed bytes `0x21…0x40` (the interop `deviceA`
    /// identity); a prime-order point, so the Strategy 2 intake gate accepts it.
    private let publicKeyHex = "e7f162a10bec559afea195e4dce84b69568d5d2cb0963eb446c0685e2b17f2f0"
    private var publicKeyB64: String { Data(popopxPECSHex: publicKeyHex)!.popopxBase64URL }
    private let derivedDeviceID = "POPX-S52W-QWN5-C0G0-450Y"
    private let fixedIssuedAt = Date(timeIntervalSince1970: 1_800_000_000)

    private var owner: PopopxPECSOwnerIdentity {
        PopopxPECSOwnerIdentity(seed: seedBytes)!
    }

    private var validQuery: String {
        "v=1&id=POPX-S52W-QWN5-C0G0-450Y&pk=ed25519:\(publicKeyB64)"
            + "&x=x25519:\(publicKeyB64)&n=0011223344556677"
            + "&caps=wifi,ble,wifi&name=Greenhouse%20Hub&chip=ESP32-S3"
            + "&lan=192.168.4.1&port=47474"
    }

    private func pairingURI(_ query: String, host: String = "device-pair") -> String {
        "popopx://\(host)?\(query)"
    }

    // MARK: - Pairing request

    func testPairingRequestParsesValidDeviceQR() {
        let request = PopopxPECSPairRequest(legacyText: pairingURI(validQuery))
        XCTAssertNotNil(request)
        XCTAssertEqual(request?.deviceID, "POPX-S52W-QWN5-C0G0-450Y")
        XCTAssertEqual(request?.publicKeyBase64URL, publicKeyB64)
        XCTAssertEqual(request?.publicKey.count, 32)
        XCTAssertEqual(request?.x25519Key?.count, 32)
        XCTAssertEqual(request?.nonce, "0011223344556677")
        XCTAssertEqual(request?.transports, ["wifi", "ble"])
        XCTAssertEqual(request?.name, "Greenhouse Hub")
        XCTAssertEqual(request?.chip, "ESP32-S3")
        XCTAssertEqual(request?.lanAddress, "192.168.4.1")
        XCTAssertEqual(request?.lanPort, 47474)
        XCTAssertEqual(request?.endpoint, "192.168.4.1:47474")
    }

    func testPairingRequestAliasHostAndDerivedDeviceID() {
        // `popopx://pair` is the embedded-web demo's own spelling; a code with no
        // `id` still parses and the ID is derived from the key.
        let request = PopopxPECSPairRequest(
            legacyText: pairingURI("v=1&pk=\(publicKeyB64)&n=abcd", host: "pair")
        )
        XCTAssertNotNil(request)
        XCTAssertEqual(request?.deviceID, derivedDeviceID)
        XCTAssertNil(request?.lanAddress)
        XCTAssertNil(request?.lanPort)
        XCTAssertNil(request?.endpoint)
    }

    func testPairingRequestDefaultsPortWhenLANHasNone() {
        let request = PopopxPECSPairRequest(
            legacyText: pairingURI("v=1&pk=\(publicKeyB64)&n=abcd&lan=10.0.0.7")
        )
        XCTAssertEqual(request?.lanPort, PopopxPECS.lanDefaultPort)
        XCTAssertEqual(request?.endpoint, "10.0.0.7:\(PopopxPECS.lanDefaultPort)")
    }

    func testPairingRequestRejectsMalformedCodes() {
        let bad: [String] = [
            "https://device-pair?\(validQuery)",                     // wrong scheme
            pairingURI(validQuery, host: "link-device"),             // wrong host
            pairingURI(validQuery + "&sig=x"),                       // unknown key
            pairingURI(validQuery + "&v=1"),                         // duplicate key
            pairingURI(validQuery + "#fragment"),                    // fragment
            pairingURI(validQuery.replacingOccurrences(of: "v=1", with: "v=2")), // version
            "popopx://device-pair/v1?\(validQuery)",                 // non-empty path
            pairingURI("v=1&pk=AAEC&n=abcd"),                        // 3-byte key
            pairingURI("v=1&pk=\(publicKeyB64)&n=zz"),               // non-hex nonce
            pairingURI("v=1&pk=\(publicKeyB64)&n="),                 // empty nonce
            pairingURI("v=1&pk=\(publicKeyB64)&n=abcd&port=47474"),  // port without host
            pairingURI("v=1&pk=\(publicKeyB64)&n=abcd&lan=10.0.0.7&port=99999"), // port out of range
            pairingURI("v=1&pk=\(publicKeyB64)&n=abcd&caps=wifi,bluetooth!")     // bad caps token
        ]
        for text in bad {
            XCTAssertNil(PopopxPECSPairRequest(legacyText: text), "should reject: \(text)")
        }
    }

    // MARK: - Canonical JSON

    func testCanonicalJSONMatchesSortedKeyReference() {
        let value = PopopxPECSJSON.Value.object([
            ("b", .int(2)),
            ("a", .string("line\n\"q\" \u{01}")),
            ("c", .array([.int(1), .null, .object([("z", .string("é")), ("y", .int(-3))])]))
        ])
        let expected = #"{"a":"line\n\"q\" \u0001","b":2,"c":[1,null,{"y":-3,"z":"é"}]}"#
        XCTAssertEqual(PopopxPECSJSON.canonical(value), expected)
    }

    func testPrettyJSONMatchesJSONStringifyShape() {
        let value = PopopxPECSJSON.Value.object([
            ("a", .int(1)),
            ("b", .array([.string("x"), .null]))
        ])
        let expected = """
        {
          "a": 1,
          "b": [
            "x",
            null
          ]
        }
        """
        XCTAssertEqual(PopopxPECSJSON.pretty(value), expected)
    }

    // MARK: - Owner identity

    func testOwnerIdentityDerivesDocumentedIssuerAndVerifies() {
        let owner = self.owner
        XCTAssertEqual(owner.publicKeyBase64URL, "A6EHv_POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg")
        XCTAssertEqual(owner.issuer, "popx:owner:56475aa7")

        let message = Data("popopx-pecs-signature-test".utf8)
        let signature = owner.sign(message)
        XCTAssertNotNil(signature)
        XCTAssertEqual(signature?.count, 64)
        XCTAssertTrue(PopopxPECSOwnerIdentity.verify(signature!, for: message, publicKey: owner.publicKey))

        var tamperedMessage = Array(message)
        tamperedMessage[0] ^= 0xFF
        XCTAssertFalse(PopopxPECSOwnerIdentity.verify(
            signature!, for: Data(tamperedMessage), publicKey: owner.publicKey
        ))

        var tamperedSignature = Array(signature!)
        tamperedSignature[0] ^= 0xFF
        XCTAssertFalse(PopopxPECSOwnerIdentity.verify(
            Data(tamperedSignature), for: message, publicKey: owner.publicKey
        ))
    }

    func testDeviceIDDerivationMatchesCrockfordReference() {
        let publicKey = Data(popopxPECSHex: publicKeyHex)!
        XCTAssertEqual(PopopxPECSDeviceID.make(publicKey: publicKey), derivedDeviceID)
        XCTAssertTrue(PopopxPECSDeviceID.isValid("POPX-S52W-QWN5-C0G0-450Y"))
        XCTAssertTrue(PopopxPECSDeviceID.isValid("popx-s52w-qwn5-c0g0-450y"))
        XCTAssertFalse(PopopxPECSDeviceID.isValid("POPX-S52W-QWN5-C0G0-450"))
        XCTAssertFalse(PopopxPECSDeviceID.isValid("POPX-S52W-QWN5-C0G0-450O"))
    }

    func testClockISOShape() {
        XCTAssertEqual(PopopxPECSClock.iso(fixedIssuedAt), "2027-01-15T08:00:00.000Z")
        XCTAssertEqual(PopopxPECSClock.date(fromISO: "2027-01-15T08:00:00Z")?.timeIntervalSince1970, 1_800_000_000)
        XCTAssertEqual(
            PopopxPECSClock.date(fromISO: "2027-01-15T08:00:00.000Z")?.timeIntervalSince1970,
            1_800_000_000
        )
    }

    // MARK: - Grant

    func testGrantCanonicalBodyPinsSortedKeysAndPermanentExpiry() {
        let grant = PopopxPECSGrant(
            issuer: owner.issuer,
            subject: "popx:device:\(derivedDeviceID)",
            devicePublicKey: "ed25519:\(publicKeyB64)",
            scopes: ["gpio.control", "sensor.read"],
            transports: ["ble", "wifi"],
            issuedAt: fixedIssuedAt,
            expiresAt: nil,
            crlEpoch: 1,
            nonce: "0011223344556677"
        )
        let body = String(data: grant.canonicalBody(), encoding: .utf8)
        XCTAssertEqual(
            body,
            #"{"crl_epoch":1,"device_public_key":"ed25519:5_FioQvsVZr-oZXk3OhLaVaNXSywlj60RsBoXisX8vA","expires_at":null,"issued_at":"2027-01-15T08:00:00.000Z","issuer":"popx:owner:56475aa7","nonce":"0011223344556677","scopes":["gpio.control","sensor.read"],"subject":"popx:device:POPX-S52W-QWN5-C0G0-450Y","transports":["ble","wifi"],"type":"POPOPX_AUTHORIZATION","v":1}"#
        )

        // The same body with a real expiry carries the ISO timestamp instead of null.
        let expiring = PopopxPECSGrant(
            issuer: grant.issuer,
            subject: grant.subject,
            devicePublicKey: grant.devicePublicKey,
            scopes: grant.scopes,
            transports: grant.transports,
            issuedAt: grant.issuedAt,
            expiresAt: fixedIssuedAt.addingTimeInterval(30 * 24 * 3600),
            crlEpoch: grant.crlEpoch,
            nonce: grant.nonce
        )
        let expiringBody = String(data: expiring.canonicalBody(), encoding: .utf8)
        XCTAssertTrue(expiringBody?.contains(#""expires_at":"2027-02-14T08:00:00.000Z""#) ?? false)
    }

    func testGrantSignatureAndTokenForms() {
        let grant = PopopxPECSGrant(
            issuer: owner.issuer,
            subject: "popx:device:\(derivedDeviceID)",
            devicePublicKey: "ed25519:\(publicKeyB64)",
            scopes: ["sensor.read"],
            transports: ["wifi", "ble"],
            issuedAt: fixedIssuedAt,
            expiresAt: nil,
            crlEpoch: 3,
            nonce: "ab12"
        )
        let signature = owner.sign(grant.canonicalBody())
        XCTAssertNotNil(signature)
        XCTAssertTrue(PopopxPECSOwnerIdentity.verify(
            signature!, for: grant.canonicalBody(), publicKey: owner.publicKey
        ))

        let pretty = grant.token(signature: signature!)
        XCTAssertTrue(pretty.hasPrefix("{\n  \"v\": 1,"))
        XCTAssertTrue(pretty.contains("\"signature\": \"\(signature!.popopxBase64URL)\""))

        let compact = grant.compactToken(signature: signature!)
        // Compact form is fully canonical: `signature` sorts between `scopes` and
        // `subject`; the verifier lifts it out and re-canonicalizes the rest.
        XCTAssertTrue(compact.hasPrefix(#"{"crl_epoch":3,"#))
        XCTAssertTrue(compact.contains(#""signature":"\#(signature!.popopxBase64URL)""#))
        XCTAssertTrue(compact.hasSuffix("}"))
    }

    // MARK: - CRL

    func testCRLSignatureVerifiesAndTamperFails() {
        let entry = PopopxPECSCRL.Entry(
            deviceID: derivedDeviceID,
            keySHA256: String(repeating: "ab", count: 32),
            revokedAtISO: PopopxPECSClock.iso(fixedIssuedAt),
            reason: "revoked-by-owner"
        )
        let body = PopopxPECSCRL.Body(epoch: 2, issuedAt: fixedIssuedAt, entries: [entry])
        let signature = owner.sign(body.canonical())
        XCTAssertNotNil(signature)
        XCTAssertTrue(PopopxPECSCRL.verify(
            signature: signature!, body: body, ownerPublicKey: owner.publicKey
        ))

        let bumpedEpoch = PopopxPECSCRL.Body(epoch: 3, issuedAt: fixedIssuedAt, entries: [entry])
        XCTAssertFalse(PopopxPECSCRL.verify(
            signature: signature!, body: bumpedEpoch, ownerPublicKey: owner.publicKey
        ))

        let otherEntry = PopopxPECSCRL.Entry(
            deviceID: derivedDeviceID,
            keySHA256: String(repeating: "ab", count: 32),
            revokedAtISO: PopopxPECSClock.iso(fixedIssuedAt),
            reason: "tampered"
        )
        let tamperedEntry = PopopxPECSCRL.Body(epoch: 2, issuedAt: fixedIssuedAt, entries: [otherEntry])
        XCTAssertFalse(PopopxPECSCRL.verify(
            signature: signature!, body: tamperedEntry, ownerPublicKey: owner.publicKey
        ))

        let token = PopopxPECSCRL.token(body: body, ownerPublicKey: owner.publicKey, signature: signature!)
        XCTAssertTrue(token.hasPrefix("{\n  \"v\": 1,"))
        XCTAssertTrue(token.contains("\"type\": \"POPOPX_CRL\""))
        XCTAssertTrue(token.contains("\"epoch\": 2"))
        XCTAssertTrue(token.contains("\"reason\": \"revoked-by-owner\""))
        XCTAssertTrue(token.contains(
            "\"owner_public_key\": \"ed25519:A6EHv_POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg\""
        ))
        XCTAssertTrue(token.contains("\"signature\": \"\(signature!.popopxBase64URL)\""))

        let compact = PopopxPECSCRL.compactToken(body: body, ownerPublicKey: owner.publicKey, signature: signature!)
        XCTAssertTrue(compact.hasPrefix(#"{"entries":["#))
    }

    // MARK: - D2D framing

    func testD2DControlFrameByteLayout() {
        let payload = Data("relay".utf8) // 5 bytes
        let frame = PopopxPECSD2D.controlFrame(
            src: 0x0102030405060708,
            dst: 0x1112131415161718,
            seq: 0x2122232425262728,
            ttl: 9,
            payload: payload
        )
        XCTAssertNotNil(frame)
        XCTAssertEqual(frame!.count, PopopxPECS.d2dHeaderSize + payload.count)
        XCTAssertEqual(Array(frame!.prefix(8)), [0x50, 0x58, 1, 2, 0, 9, 0, 0])
        XCTAssertEqual(Array(frame![8..<16]), [0x08, 0x07, 0x06, 0x05, 0x04, 0x03, 0x02, 0x01])
        XCTAssertEqual(Array(frame![16..<24]), [0x18, 0x17, 0x16, 0x15, 0x14, 0x13, 0x12, 0x11])
        XCTAssertEqual(Array(frame![24..<32]), [0x28, 0x27, 0x26, 0x25, 0x24, 0x23, 0x22, 0x21])
        XCTAssertEqual(Array(frame![32..<34]), [0x05, 0x00])
        XCTAssertEqual(Data(frame![34...]), payload)
    }

    func testD2DFrameRefusesOversizePayloadAndDerivesNodeID() {
        XCTAssertNotNil(PopopxPECSD2D.controlFrame(
            src: 0, dst: 0, seq: 0, ttl: 1,
            payload: Data(repeating: 0, count: PopopxPECS.maxPayloadSize)
        ))
        XCTAssertNil(PopopxPECSD2D.controlFrame(
            src: 0, dst: 0, seq: 0, ttl: 1,
            payload: Data(repeating: 0, count: PopopxPECS.maxPayloadSize + 1)
        ))

        // node_id = LE64(SHA-256(public key)[0..8]) — Node reference.
        XCTAssertEqual(
            PopopxPECSD2D.nodeID(publicKey: Data((0..<32).map { UInt8($0) })),
            7_364_445_758_747_905_379
        )
    }

    // MARK: - Validity periods

    func testValidityPeriods() {
        let issued = Date(timeIntervalSince1970: 0)
        XCTAssertEqual(
            PopopxPECSValidity.sevenDays.expiry(from: issued)?.timeIntervalSince1970,
            7 * 24 * 3600
        )
        XCTAssertEqual(
            PopopxPECSValidity.thirtyDays.expiry(from: issued)?.timeIntervalSince1970,
            30 * 24 * 3600
        )
        XCTAssertEqual(
            PopopxPECSValidity.oneYear.expiry(from: issued)?.timeIntervalSince1970,
            365 * 24 * 3600
        )
        XCTAssertNil(PopopxPECSValidity.permanent.expiry(from: issued))
    }

    // MARK: - Challenge binding (PECS v1.2.1)

    private let challengeNonceHex = "00112233445566778899aabbccddeeff"
    /// Python `hashlib` over the exact `core/pairing.c` domains — independent
    /// of this implementation.
    private let pinnedPairingID = "50d16b30281316147f1d4a8075fe1739264eab19811fcab77376c28a59373e8b"
    /// Same Python recipe over the shipped fixture key `0x21…`'s public key.
    private let pinnedBoundPairingID = "8c5e909d33412ca7cbc544c637e568629a13dd7899b09e477d5c05c847d4a68f"
    private let pinnedOfferNonceHash = "25a767a367dd18c2a19c8906b17733fb83069c57a4afdc52cb393a8b976db297"

    func testChallengeBindingMatchesPythonReference() {
        let binding = PopopxPECSChallengeBinding(
            publicKey: Data((0..<32).map { UInt8($0) }),
            nonce: Data(popopxPECSHex: challengeNonceHex)!
        )
        XCTAssertNotNil(binding)
        XCTAssertEqual(binding?.pairingIDHex, pinnedPairingID)
        XCTAssertEqual(binding?.offerNonceHashHex, pinnedOfferNonceHash)

        // The 16-byte challenge is what the parser binds; a legacy 8-byte
        // nonce keeps the unbound 11-field grant.
        let bound = PopopxPECSPairRequest(legacyText: pairingURI("v=1&pk=\(publicKeyB64)&n=\(challengeNonceHex)"))
        XCTAssertEqual(bound?.challengeBinding?.pairingIDHex, pinnedBoundPairingID)
        XCTAssertNil(PopopxPECSPairRequest(legacyText: pairingURI(validQuery))?.challengeBinding)
        XCTAssertNil(PopopxPECSChallengeBinding(
            publicKey: Data((0..<32).map { UInt8($0) }),
            nonce: Data(popopxPECSHex: "0011223344556677")!
        ))
    }

    func testBoundGrantCanonicalBodyPinsChallengeFields() {
        let request = PopopxPECSPairRequest(legacyText: pairingURI("v=1&pk=\(publicKeyB64)&n=\(challengeNonceHex)"))
        let binding = request?.challengeBinding
        XCTAssertNotNil(binding)

        var grant = PopopxPECSGrant(
            issuer: owner.issuer,
            subject: "popx:device:\(derivedDeviceID)",
            devicePublicKey: "ed25519:\(publicKeyB64)",
            scopes: ["gpio.control", "sensor.read"],
            transports: ["ble", "wifi"],
            issuedAt: fixedIssuedAt,
            expiresAt: nil,
            crlEpoch: 1,
            nonce: challengeNonceHex
        )
        grant.binding = binding
        XCTAssertEqual(
            String(data: grant.canonicalBody(), encoding: .utf8),
            #"{"crl_epoch":1,"device_public_key":"ed25519:5_FioQvsVZr-oZXk3OhLaVaNXSywlj60RsBoXisX8vA","expires_at":null,"issued_at":"2027-01-15T08:00:00.000Z","issuer":"popx:owner:56475aa7","nonce":"00112233445566778899aabbccddeeff","offer_nonce_hash":"25a767a367dd18c2a19c8906b17733fb83069c57a4afdc52cb393a8b976db297","pairing_id":"8c5e909d33412ca7cbc544c637e568629a13dd7899b09e477d5c05c847d4a68f","scopes":["gpio.control","sensor.read"],"subject":"popx:device:POPX-S52W-QWN5-C0G0-450Y","transports":["ble","wifi"],"type":"POPOPX_AUTHORIZATION","v":1}"#
        )

        // Both challenge digests sit inside the owner signature.
        let signature = owner.sign(grant.canonicalBody())
        XCTAssertNotNil(signature)
        XCTAssertTrue(PopopxPECSOwnerIdentity.verify(
            signature!, for: grant.canonicalBody(), publicKey: owner.publicKey
        ))
        let compact = grant.compactToken(signature: signature!)
        XCTAssertTrue(compact.contains(#""pairing_id":"\#(pinnedBoundPairingID)""#))
        XCTAssertTrue(compact.contains(#""offer_nonce_hash":"\#(pinnedOfferNonceHash)""#))

        // The unbound grant keeps exactly 11 fields — the legacy body.
        let unbound = PopopxPECSGrant(
            issuer: owner.issuer,
            subject: "popx:device:\(derivedDeviceID)",
            devicePublicKey: "ed25519:\(publicKeyB64)",
            scopes: ["gpio.control", "sensor.read"],
            transports: ["ble", "wifi"],
            issuedAt: fixedIssuedAt,
            expiresAt: nil,
            crlEpoch: 1,
            nonce: "0011223344556677"
        )
        let unboundBody = String(data: unbound.canonicalBody(), encoding: .utf8) ?? ""
        XCTAssertFalse(unboundBody.contains("pairing_id"))
        XCTAssertFalse(unboundBody.contains("offer_nonce_hash"))
    }

    func testReplayRingConsumesEitherDigestAndKeepsFour() {
        var ring = PopopxPECSReplayRing()
        func binding(_ keyByte: UInt8, _ nonceByte: UInt8) -> PopopxPECSChallengeBinding {
            PopopxPECSChallengeBinding(
                publicKey: Data(repeating: keyByte, count: 32),
                nonce: Data(repeating: nonceByte, count: 16)
            )!
        }

        let first = binding(1, 0x10)
        XCTAssertFalse(ring.contains(first))
        ring.consume(first)
        XCTAssertTrue(ring.contains(first))
        // The same offer nonce from a different peer key is the same challenge.
        XCTAssertTrue(ring.contains(binding(2, 0x10)))
        // A fresh nonce from the same peer is not.
        XCTAssertFalse(ring.contains(binding(1, 0x11)))

        for index in 0..<4 {
            ring.consume(binding(UInt8(10 + index), UInt8(0x20 + index)))
        }
        XCTAssertEqual(ring.entries.count, PopopxPECSReplayRing.capacity)
        XCTAssertFalse(ring.contains(first))
    }
}
