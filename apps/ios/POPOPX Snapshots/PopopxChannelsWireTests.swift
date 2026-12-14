import CryptoKit
import XCTest
@testable import POPOPX
@testable import POPOPXChat

/// Pins the POPOPX Channels v1 wire: the creator-signed manifest (canonical bytes, TOFU pinning,
/// staleness), the per-epoch key envelope, the creator grant, the chunked AES-GCM fragment layer
/// (hash-before-decrypt ordering, nonce prefix, channel-bound AAD), the `::popopx_sys::` marker
/// frames, and the compute-work eligibility matrix. No I/O beyond encoding; the socket paths are
/// covered by `PopopxChannelsLoopbackTests`.
final class PopopxChannelsWireTests: XCTestCase {

    // MARK: - Errors

    private func assertFails<T>(
        _ expression: @autoclosure () throws -> T,
        with expected: PopopxChannelsError,
        file: StaticString = #filePath, line: UInt = #line
    ) {
        XCTAssertThrowsError(try expression(), file: file, line: line) { error in
            XCTAssertEqual(error as? PopopxChannelsError, expected, file: file, line: line)
        }
    }

    // MARK: - Manifest verification

    func testManifestVerifiesAndPinsIdentity() throws {
        let identity = Curve25519.Signing.PrivateKey()
        let fixture = try PopopxChannelsTestFixtures.video(channelId: "chan-wire-1")
        let manifest = try PopopxChannelsTestFixtures.signedManifest(
            identity: identity, channelId: "chan-wire-1", videos: [fixture.video]
        )

        XCTAssertEqual(
            PopopxChannelsManifest.verify(manifest, trustedPublicKey: nil, newerThan: nil),
            .accepted(manifest)
        )
        XCTAssertEqual(
            PopopxChannelsManifest.verify(
                manifest, trustedPublicKey: manifest.body.identityKey, newerThan: nil
            ),
            .accepted(manifest)
        )

        let stranger = Curve25519.Signing.PrivateKey().publicKey.rawRepresentation.popopxBase64URL
        XCTAssertEqual(
            PopopxChannelsManifest.verify(manifest, trustedPublicKey: stranger, newerThan: nil),
            .refused(.keyMismatch)
        )

        let decoded = try JSONDecoder().decode(
            PopopxChannelsManifest.self, from: JSONEncoder().encode(manifest)
        )
        XCTAssertEqual(decoded, manifest)
    }

    func testManifestRefusesTamperedFields() throws {
        let identity = Curve25519.Signing.PrivateKey()
        let fixture = try PopopxChannelsTestFixtures.video(channelId: "chan-wire-2")
        var manifest = try PopopxChannelsTestFixtures.signedManifest(
            identity: identity, channelId: "chan-wire-2", videos: [fixture.video]
        )

        manifest.body.title = "Tampered after signing"
        XCTAssertEqual(
            PopopxChannelsManifest.verify(manifest, trustedPublicKey: nil, newerThan: nil),
            .refused(.signature)
        )

        manifest.signature = ""
        XCTAssertEqual(
            PopopxChannelsManifest.verify(manifest, trustedPublicKey: nil, newerThan: nil),
            .refused(.emptySignature)
        )
    }

    func testManifestRefusesStaleProtocolAndBadVideos() throws {
        let identity = Curve25519.Signing.PrivateKey()
        let fixture = try PopopxChannelsTestFixtures.video(channelId: "chan-wire-3")
        let manifest = try PopopxChannelsTestFixtures.signedManifest(
            identity: identity, channelId: "chan-wire-3", videos: [fixture.video]
        )

        XCTAssertEqual(
            PopopxChannelsManifest.verify(
                manifest, trustedPublicKey: nil, newerThan: manifest.body.generatedAtMs
            ),
            .refused(.stale)
        )
        XCTAssertEqual(
            PopopxChannelsManifest.verify(
                manifest, trustedPublicKey: nil, newerThan: manifest.body.generatedAtMs - 1
            ),
            .accepted(manifest)
        )

        var wrongProto = manifest
        wrongProto.body.proto = "popopx.channels.manifest.v2"
        XCTAssertEqual(
            PopopxChannelsManifest.verify(wrongProto, trustedPublicKey: nil, newerThan: nil),
            .refused(.protocolMismatch)
        )

        var shortHashes = manifest
        shortHashes.body.videos[0].fragSha256.removeLast()
        XCTAssertEqual(
            PopopxChannelsManifest.verify(shortHashes, trustedPublicKey: nil, newerThan: nil),
            .refused(.inconsistentVideo)
        )

        var duplicated = manifest
        duplicated.body.videos.append(manifest.body.videos[0])
        XCTAssertEqual(
            PopopxChannelsManifest.verify(duplicated, trustedPublicKey: nil, newerThan: nil),
            .refused(.inconsistentVideo)
        )
    }

    func testIdentifierRestrictions() {
        XCTAssertTrue(PopopxChannelsManifest.isValidIdentifier("abc-DEF_1.2", maximum: 64))
        XCTAssertFalse(PopopxChannelsManifest.isValidIdentifier("", maximum: 64))
        XCTAssertFalse(PopopxChannelsManifest.isValidIdentifier("a/b", maximum: 64))
        XCTAssertFalse(PopopxChannelsManifest.isValidIdentifier("a b", maximum: 64))
        XCTAssertFalse(PopopxChannelsManifest.isValidIdentifier(String(repeating: "a", count: 65), maximum: 64))
        XCTAssertEqual(PopopxChannelsStore.safeName("a/b"), "a_b")
    }

    // MARK: - Key envelope

    func testKeyEnvelopeVerifiesAgainstPinnedIdentity() throws {
        let identity = Curve25519.Signing.PrivateKey()
        let fixture = try PopopxChannelsTestFixtures.video(channelId: "chan-wire-4")
        let manifest = try PopopxChannelsTestFixtures.signedManifest(
            identity: identity, channelId: "chan-wire-4", videos: [fixture.video]
        )
        let key = PopopxChannelsTestFixtures.randomBytes(32)

        let envelope = try XCTUnwrap(
            PopopxChannelsKeyEnvelope.make(manifest: manifest, epoch: 2, key: key, signingKey: identity)
        )
        XCTAssertEqual(envelope.verifiedKey(manifest: manifest), key)

        var wrongKey = envelope
        wrongKey.key = PopopxChannelsTestFixtures.randomBytes(32).popopxBase64URL
        XCTAssertNil(wrongKey.verifiedKey(manifest: manifest), "a swapped key must break the signature")

        var wrongChannel = envelope
        wrongChannel.channelId = "chan-other"
        XCTAssertNil(wrongChannel.verifiedKey(manifest: manifest))

        let stranger = Curve25519.Signing.PrivateKey()
        let forged = try XCTUnwrap(
            PopopxChannelsKeyEnvelope.make(manifest: manifest, epoch: 2, key: key, signingKey: stranger)
        )
        XCTAssertNil(forged.verifiedKey(manifest: manifest), "only the pinned identity may sign keys")
    }

    // MARK: - Grant

    func testGrantVerifiesAndGatesUnlockWindow() throws {
        let identity = Curve25519.Signing.PrivateKey()
        let fixture = try PopopxChannelsTestFixtures.video(channelId: "chan-wire-5")
        let manifest = try PopopxChannelsTestFixtures.signedManifest(
            identity: identity, channelId: "chan-wire-5", videos: [fixture.video]
        )
        let now: Int64 = 1_700_000_000_000

        let grant = PopopxChannelsTestFixtures.signedGrant(
            identity: identity, channelId: "chan-wire-5", kind: "unlock", badgeLabel: "",
            unlockSeconds: 3_600, issuedAtMs: now, expiresAtMs: now + 3_600_000
        )
        XCTAssertTrue(grant.isSignatureValid(manifest: manifest))
        XCTAssertTrue(grant.unlocksChannel(at: now))
        XCTAssertFalse(grant.unlocksChannel(at: now + 3_600_000), "an expired unlock is not an unlock")

        let badge = PopopxChannelsTestFixtures.signedGrant(
            identity: identity, channelId: "chan-wire-5", kind: "badge", badgeLabel: "Supporter",
            unlockSeconds: 0, issuedAtMs: now, expiresAtMs: now + 1
        )
        XCTAssertTrue(badge.isSignatureValid(manifest: manifest))
        XCTAssertFalse(badge.unlocksChannel(at: now), "a badge grants no playback")

        var extended = grant
        extended.unlockSeconds = 7200
        XCTAssertFalse(extended.isSignatureValid(manifest: manifest), "stretching the window must break the signature")

        var unknownKind = grant
        unknownKind.grantKind = "lifetime"
        XCTAssertFalse(unknownKind.isSignatureValid(manifest: manifest))

        let anonymous = PopopxChannelsTestFixtures.signedGrant(
            identity: Curve25519.Signing.PrivateKey(), channelId: "chan-wire-5", kind: "unlock",
            badgeLabel: "", unlockSeconds: 3_600, issuedAtMs: now, expiresAtMs: now + 3_600_000
        )
        XCTAssertFalse(anonymous.isSignatureValid(manifest: manifest), "strangers cannot issue grants")
    }

    // MARK: - Fragment crypto

    func testFragmentSealOpenRoundTrip() throws {
        let fixture = try PopopxChannelsTestFixtures.video(channelId: "chan-wire-6")
        for index in 0..<fixture.video.fragmentCount {
            let plain = try PopopxChannelFragmentCrypto.openFragment(
                fixture.sealed[index], channelId: "chan-wire-6", video: fixture.video, index: index,
                key: fixture.key
            )
            XCTAssertEqual(plain, fixture.plain[index])
        }
    }

    func testFragmentRefusalsFollowCheckOrder() throws {
        let fixture = try PopopxChannelsTestFixtures.video(channelId: "chan-wire-7")

        var truncated = fixture.sealed[0]
        truncated.removeLast()
        assertFails(
            try PopopxChannelFragmentCrypto.openFragment(
                truncated, channelId: "chan-wire-7", video: fixture.video, index: 0, key: fixture.key
            ),
            with: .fragmentLength(index: 0)
        )

        var corrupted = fixture.sealed[0]
        corrupted[corrupted.index(corrupted.endIndex, offsetBy: -1)] ^= 0xFF
        assertFails(
            try PopopxChannelFragmentCrypto.openFragment(
                corrupted, channelId: "chan-wire-7", video: fixture.video, index: 0, key: fixture.key
            ),
            with: .fragmentHash(index: 0)
        )

        let wrongKey = PopopxChannelsTestFixtures.randomBytes(32)
        assertFails(
            try PopopxChannelFragmentCrypto.openFragment(
                fixture.sealed[0], channelId: "chan-wire-7", video: fixture.video, index: 0, key: wrongKey
            ),
            with: .fragmentDecrypt(index: 0)
        )

        assertFails(
            try PopopxChannelFragmentCrypto.openFragment(
                fixture.sealed[0], channelId: "chan-wire-other", video: fixture.video, index: 0,
                key: fixture.key
            ),
            with: .fragmentDecrypt(index: 0)
        )

        var wrongPrefix = fixture.video
        wrongPrefix.noncePrefix = PopopxChannelsTestFixtures.randomBytes(8).popopxBase64URL
        assertFails(
            try PopopxChannelFragmentCrypto.openFragment(
                fixture.sealed[0], channelId: "chan-wire-7", video: wrongPrefix, index: 0, key: fixture.key
            ),
            with: .fragmentHash(index: 0)
        )

        assertFails(
            try PopopxChannelFragmentCrypto.openFragment(
                fixture.sealed[0], channelId: "chan-wire-7", video: fixture.video, index: 99,
                key: fixture.key
            ),
            with: .fragmentLength(index: 99)
        )
    }

    // MARK: - Marker frames

    func testLikeFrameCodecRoundTripAndTamper() throws {
        let key = P256.Signing.PrivateKey()
        let signer = key.publicKey.x963Representation.popopxBase64URL
        let canonical = PopopxCommerceSignature.canonical(
            kind: "chan_like", parts: ["chan-wire-8", "vid-1", "1", "1700000000000", signer]
        )
        let frame = PopopxChannelLikeFrame(
            channelId: "chan-wire-8", videoId: "vid-1", liked: true, atMs: 1_700_000_000_000,
            signer: signer,
            signature: try key.signature(for: canonical).derRepresentation.popopxBase64URL
        )
        XCTAssertTrue(frame.isSignatureValid())

        let wire = try XCTUnwrap(PopopxChannelsFrameCodec.wire(kind: .like, frame: frame))
        XCTAssertTrue(wire.hasPrefix("::popopx_sys::CHAN_LIKE_V1::"))
        let parsed = try XCTUnwrap(PopopxChannelsFrameCodec.parse(wholeText: wire))
        XCTAssertEqual(parsed.kind, .like)
        let decoded = try XCTUnwrap(
            PopopxChannelsFrameCodec.decode(PopopxChannelLikeFrame.self, token: parsed.token)
        )
        XCTAssertEqual(decoded, frame)

        var tampered = decoded
        tampered.liked = false
        XCTAssertFalse(tampered.isSignatureValid(), "flipping the preference must break the signature")
    }

    func testUnlockRequestFrameVerification() throws {
        let key = P256.Signing.PrivateKey()
        let buyer = key.publicKey.x963Representation.popopxBase64URL
        let canonical = PopopxCommerceSignature.canonical(
            kind: "chan_unlock_req",
            parts: ["chan-wire-9", "3", buyer, "credits", "ticket-1", "1700000000000", buyer]
        )
        let frame = PopopxChannelUnlockRequestFrame(
            channelId: "chan-wire-9", epoch: 3, buyer: buyer, method: "credits", proof: "ticket-1",
            atMs: 1_700_000_000_000, signer: buyer,
            signature: try key.signature(for: canonical).derRepresentation.popopxBase64URL
        )
        XCTAssertTrue(frame.isSignatureValid())

        var replayed = frame
        replayed.epoch = 4
        XCTAssertFalse(replayed.isSignatureValid())
    }

    func testTipAndWorkFramesVerify() throws {
        let key = P256.Signing.PrivateKey()
        let signer = key.publicKey.x963Representation.popopxBase64URL

        let tipCanonical = PopopxCommerceSignature.canonical(
            kind: "chan_tip", parts: ["chan-wire-9", "vid-1", "2100", "lightning", "preimage-1", "1700000000000", signer]
        )
        let tip = PopopxChannelTipFrame(
            channelId: "chan-wire-9", videoId: "vid-1", amountSats: 2_100, method: "lightning",
            txReference: "preimage-1", atMs: 1_700_000_000_000, signer: signer,
            signature: try key.signature(for: tipCanonical).derRepresentation.popopxBase64URL
        )
        XCTAssertTrue(tip.isSignatureValid())
        XCTAssertTrue(tip.isMethodKnown)

        var inflated = tip
        inflated.amountSats = 2_100_000
        XCTAssertFalse(inflated.isSignatureValid(), "the receipt binds the amount")

        let workCanonical = PopopxCommerceSignature.canonical(
            kind: "chan_work",
            parts: ["chan-wire-9", "60000", "12", "98304", "1700000000000", "1700000060000", signer]
        )
        let work = PopopxChannelWorkFrame(
            channelId: "chan-wire-9", workMs: 60_000, fragmentsSwept: 12, bytesRelayed: 98_304,
            fromMs: 1_700_000_000_000, toMs: 1_700_000_060_000, signer: signer,
            signature: try key.signature(for: workCanonical).derRepresentation.popopxBase64URL
        )
        XCTAssertTrue(work.isSignatureValid())

        var longer = work
        longer.workMs = 600_000
        XCTAssertFalse(longer.isSignatureValid(), "claimed work must match the signed stretch")
    }

    func testGrantFrameCarriesCreatorSignedGrant() throws {
        let identity = Curve25519.Signing.PrivateKey()
        let fixture = try PopopxChannelsTestFixtures.video(channelId: "chan-wire-9")
        let manifest = try PopopxChannelsTestFixtures.signedManifest(
            identity: identity, channelId: "chan-wire-9", videos: [fixture.video]
        )
        let grant = PopopxChannelsTestFixtures.signedGrant(
            identity: identity, channelId: "chan-wire-9", kind: "unlock", badgeLabel: "",
            unlockSeconds: 600, issuedAtMs: 1_700_000_000_000, expiresAtMs: 1_700_000_600_000
        )

        let wire = try XCTUnwrap(PopopxChannelsFrameCodec.wire(kind: .grant, frame: grant))
        let parsed = try XCTUnwrap(PopopxChannelsFrameCodec.parse(wholeText: wire))
        XCTAssertEqual(parsed.kind, .grant)
        let decoded = try XCTUnwrap(
            PopopxChannelsFrameCodec.decode(PopopxChannelsGrant.self, token: parsed.token)
        )
        XCTAssertEqual(decoded, grant)
        XCTAssertTrue(decoded.isSignatureValid(manifest: manifest))

        var stretched = decoded
        stretched.unlockSeconds = 6_000
        XCTAssertFalse(stretched.isSignatureValid(manifest: manifest))
    }

    func testFrameParserRefusesEverythingElse() {
        XCTAssertNil(PopopxChannelsFrameCodec.parse(wholeText: "hello, ordinary message"))
        XCTAssertNil(PopopxChannelsFrameCodec.parse(wholeText: "::popopx_sys::CHAN_UNKNOWN_V1::abc"))
        XCTAssertNil(PopopxChannelsFrameCodec.parse(wholeText: "::popopx_sys::CHAN_LIKE_V1::"))
        let oversized = "::popopx_sys::CHAN_LIKE_V1::" + String(repeating: "A", count: 4_097)
        XCTAssertNil(PopopxChannelsFrameCodec.parse(wholeText: oversized))
    }

    // MARK: - Work policy

    func testWorkPolicyMatrix() {
        typealias Policy = PopopxChannelsWorkPolicy
        XCTAssertEqual(
            Policy.evaluate(isWiFi: true, isCharging: true, batteryLevel: 0.1, lowBatteryConfirmed: false),
            .allowed(.chargingOnWiFi)
        )
        XCTAssertEqual(
            Policy.evaluate(isWiFi: true, isCharging: false, batteryLevel: 0.8, lowBatteryConfirmed: true),
            .allowed(.batteryOnWiFi)
        )
        XCTAssertEqual(
            Policy.evaluate(isWiFi: true, isCharging: false, batteryLevel: 0.8, lowBatteryConfirmed: false),
            .refused(.batteryTooLow)
        )
        XCTAssertEqual(
            Policy.evaluate(isWiFi: true, isCharging: false, batteryLevel: 0.5, lowBatteryConfirmed: true),
            .refused(.batteryTooLow),
            "the floor is strict: exactly 50% is not above 50%"
        )
        XCTAssertEqual(
            Policy.evaluate(isWiFi: true, isCharging: false, batteryLevel: -1, lowBatteryConfirmed: true),
            .refused(.batteryTooLow),
            "UIDevice's unknown level is not a licence"
        )
        XCTAssertEqual(
            Policy.evaluate(isWiFi: false, isCharging: true, batteryLevel: 1, lowBatteryConfirmed: false),
            .refused(.notOnWiFi)
        )
    }

    // MARK: - Update file

    func testUpdateFileParsingAndArtifactRules() throws {
        let identity = Curve25519.Signing.PrivateKey()
        let fixture = try PopopxChannelsTestFixtures.video(channelId: "chan-wire-10")
        let manifest = try PopopxChannelsTestFixtures.signedManifest(
            identity: identity, channelId: "chan-wire-10", videos: [fixture.video]
        )

        let update = PopopxChannelsUpdate(
            proto: PopopxChannelsLimits.protocolUpdate, generatedAtMs: 1, manifests: [manifest]
        )
        let parsed = try XCTUnwrap(PopopxChannelsUpdate.parse(JSONEncoder().encode(update)))
        XCTAssertEqual(parsed.manifests, [manifest])

        let wrongProto = PopopxChannelsUpdate(proto: "popopx.channels.update.v2", generatedAtMs: 1, manifests: [])
        XCTAssertNil(PopopxChannelsUpdate.parse(try JSONEncoder().encode(wrongProto)))
        XCTAssertNil(PopopxChannelsUpdate.parse(Data(repeating: 0x20, count: PopopxChannelsLimits.maximumUpdateBytes + 1)))

        XCTAssertTrue(PopopxChannelsUpdate.isArtifact(fileName: "channels.json", byteCount: 100))
        XCTAssertFalse(PopopxChannelsUpdate.isArtifact(fileName: "feed.json", byteCount: 100))
        XCTAssertFalse(PopopxChannelsUpdate.isArtifact(fileName: "channels.json", byteCount: 0))
        XCTAssertFalse(PopopxChannelsUpdate.isArtifact(
            fileName: "channels.json", byteCount: Int64(PopopxChannelsLimits.maximumUpdateBytes) + 1
        ))
    }

    // MARK: - Sources

    func testSourceNormalizationAndDeduplication() throws {
        XCTAssertNotNil(PopopxChannelSources.normalized("https://node.example.com"))
        XCTAssertNotNil(PopopxChannelSources.normalized("http://127.0.0.1:8080"))
        XCTAssertNil(PopopxChannelSources.normalized("http://node.example.com"), "cleartext off loopback is refused")
        XCTAssertNil(PopopxChannelSources.normalized("ftp://node.example.com"))
        XCTAssertNil(PopopxChannelSources.normalized(""))

        let identity = Curve25519.Signing.PrivateKey()
        let fixture = try PopopxChannelsTestFixtures.video(channelId: "chan-wire-11")
        let manifest = try PopopxChannelsTestFixtures.signedManifest(
            identity: identity, channelId: "chan-wire-11", videos: [fixture.video],
            baseURL: "https://node.example.com",
            mirrors: ["https://node.example.com", "http://127.0.0.1:9", "not a url"]
        )
        let urls = PopopxChannelSources.baseURLs(manifest: manifest)
        XCTAssertEqual(urls.map(\.absoluteString), ["https://node.example.com", "http://127.0.0.1:9"])

        let base = try XCTUnwrap(URL(string: "https://node.example.com/root/"))
        let fragment = try XCTUnwrap(PopopxChannelSources.fragmentURL(
            base: base, channelId: "chan-wire-11", videoId: "vid-1", index: 3, grantToken: "tok"
        ))
        XCTAssertEqual(
            fragment.absoluteString,
            "https://node.example.com/root/channels/chan-wire-11/videos/vid-1/frag/3?g=tok"
        )
    }
}

// MARK: - Shared fixtures

enum PopopxChannelsTestFixtures {
    static func randomBytes(_ count: Int) -> Data {
        var bytes = [UInt8]()
        bytes.reserveCapacity(count)
        var generator = SystemRandomNumberGenerator()
        for _ in 0..<count { bytes.append(UInt8.random(in: 0...255, using: &generator)) }
        return Data(bytes)
    }

    struct VideoFixture {
        var video: PopopxChannelVideo
        var key: Data
        var plain: [Data]
        var sealed: [Data]
    }

    /// Two fragments (4 096 + 904 bytes) sealed exactly as a node would serve them, with the
    /// manifest hash table computed over the served ciphertext.
    static func video(channelId: String, videoId: String = "vid-1") throws -> VideoFixture {
        let fragmentBytes = 4 * 1_024
        let plaintexts = [randomBytes(fragmentBytes), randomBytes(904)]
        let key = randomBytes(32)
        let prefix = randomBytes(8)
        var video = PopopxChannelVideo(
            videoId: videoId, title: "Fixture video", durationMs: 2_000,
            fragmentBytes: fragmentBytes, fragmentCount: plaintexts.count,
            plainBytes: Int64(plaintexts.reduce(0) { $0 + $1.count }),
            fragSha256: Array(repeating: String(repeating: "0", count: 64), count: plaintexts.count),
            noncePrefix: prefix.popopxBase64URL, epoch: 1, publishedAtMs: 1_700_000_000_000
        )
        let sealed = try plaintexts.enumerated().map { index, plain in
            try PopopxChannelFragmentCrypto.sealFragment(
                plain, channelId: channelId, video: video, index: index, key: key
            )
        }
        video.fragSha256 = sealed.map(PopopxChannelFragmentCrypto.sha256Hex)
        return VideoFixture(video: video, key: key, plain: plaintexts, sealed: sealed)
    }

    static func signedManifest(
        identity: Curve25519.Signing.PrivateKey,
        channelId: String,
        generatedAtMs: Int64 = 1_700_000_000_000,
        videos: [PopopxChannelVideo],
        paid: Bool = false,
        priceCredits: Int = 0,
        baseURL: String = "https://node.example.com",
        mirrors: [String] = ["http://127.0.0.1:20401"]
    ) throws -> PopopxChannelsManifest {
        let body = PopopxChannelsManifestBody(
            proto: PopopxChannelsLimits.protocolManifest,
            channelId: channelId, title: "Fixture channel", creatorName: "Creator",
            identityKey: identity.publicKey.rawRepresentation.popopxBase64URL,
            paid: paid, priceCredits: priceCredits, priceSats: 0,
            tipBTC: "bc1qfixture", tipLightning: "creator@example.com", tipBTCPay: "",
            baseURL: baseURL, mirrors: mirrors, epoch: 1, generatedAtMs: generatedAtMs,
            videos: videos
        )
        let canonical = try PopopxChannelsManifest.canonicalBytes(of: body)
        let signature = try identity.signature(for: canonical).popopxBase64URL
        return PopopxChannelsManifest(body: body, signature: signature)
    }

    static func signedGrant(
        identity: Curve25519.Signing.PrivateKey,
        channelId: String,
        kind: String,
        badgeLabel: String,
        unlockSeconds: Int,
        issuedAtMs: Int64,
        expiresAtMs: Int64
    ) -> PopopxChannelsGrant {
        var grant = PopopxChannelsGrant(
            proto: PopopxChannelsLimits.protocolGrant,
            channelId: channelId, grantKind: kind, badgeLabel: badgeLabel,
            unlockSeconds: unlockSeconds, workMs: 5_000, issuedAtMs: issuedAtMs,
            expiresAtMs: expiresAtMs, signature: ""
        )
        let bodyBytes = try! PopopxChannelsManifest.canonicalEncoder.encode(grant.body)
        var signed = Data((PopopxChannelsLimits.protocolGrant + "\n").utf8)
        signed.append(bodyBytes)
        grant.signature = try! identity.signature(for: signed).popopxBase64URL
        return grant
    }
}
