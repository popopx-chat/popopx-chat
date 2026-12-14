import CryptoKit
import XCTest
@testable import POPOPX
@testable import POPOPXChat

/// Pins `popopx.channels.v1` byte-for-byte to the Android vectors: canonical JSON, Ed25519
/// gates, strict parsing, TOFU/rotation ingest, the shard verification pipeline, and the
/// BTCPay v2 channel receipt / channel order token shapes (ECDSA P-256, never Ed25519).
final class PopopxChannelsWireTests: XCTestCase {

    private let digest = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    // MARK: - Helpers

    private func b64(_ data: Data) -> String {
        PopopxWireBase64.encodeUnpadded(data)
    }

    private func sign(_ data: Data, with key: Curve25519.Signing.PrivateKey) throws -> String {
        b64(try key.signature(for: data))
    }

    private struct Fixture {
        let key: Curve25519.Signing.PrivateKey
        let publicKey: String
        let feed: PopopxChannelsFeed
        let data: Data
    }

    private func makeFixture(
        key: Curve25519.Signing.PrivateKey = Curve25519.Signing.PrivateKey(),
        title: String = "Hello",
        generatedAt: String = "2026-12-14T10:00:00Z",
        nodeId: String = "n1",
        videoId: String = "v1",
        contentKey: String = "",
        shardCount: Int = 1
    ) throws -> Fixture {
        let publicKey = b64(key.publicKey.rawRepresentation)
        var shards: [PopopxChannelShard] = []
        for index in 0..<max(1, shardCount) {
            let unsigned = PopopxChannelShard(
                index: index, url: "https://cdn.example/ch/1/\(index).bin", bytes: 4096,
                iv: "AAECAwQFBgcICQoL", sha256: digest, signature: "c2ln"
            )
            let signature = try sign(PopopxChannelsWire.canonicalShardBody(unsigned), with: key)
            shards.append(PopopxChannelShard(
                index: index, url: unsigned.url, bytes: unsigned.bytes, iv: unsigned.iv,
                sha256: unsigned.sha256, signature: signature
            ))
        }
        let unsignedVideo = PopopxChannelVideo(
            id: videoId, title: title, creator: "Alice", timestamp: "2026-12-14T00:00:00Z",
            durationSeconds: 75, contentKey: contentKey, shards: shards,
            sha256: String(repeating: "0", count: 64), signature: "c2ln"
        )
        let videoBody = PopopxChannelsWire.canonicalVideoBody(unsignedVideo)
        let video = PopopxChannelVideo(
            id: unsignedVideo.id, title: unsignedVideo.title, creator: unsignedVideo.creator,
            timestamp: unsignedVideo.timestamp, durationSeconds: unsignedVideo.durationSeconds,
            contentKey: contentKey, shards: shards,
            sha256: PopopxWireCrypto.sha256Hex(videoBody),
            signature: try sign(videoBody, with: key)
        )
        let unsignedFeed = PopopxChannelsFeed(
            schema: PopopxChannelsWire.schemaIdentifier, generatedAt: generatedAt, nodeId: nodeId,
            publicKey: publicKey, videos: [video], signature: "c2ln"
        )
        let envelopeBody = PopopxChannelsWire.canonicalEnvelopeBody(unsignedFeed)
        let envelopeSignature = try sign(envelopeBody, with: key)
        let feed = PopopxChannelsFeed(
            schema: unsignedFeed.schema, generatedAt: generatedAt, nodeId: nodeId,
            publicKey: publicKey, videos: [video], signature: envelopeSignature
        )
        var json = try XCTUnwrap(String(data: envelopeBody, encoding: .utf8))
        json.removeLast()
        json += ",\"signature\":\"\(envelopeSignature)\"}"
        return Fixture(key: key, publicKey: publicKey, feed: feed, data: Data(json.utf8))
    }

    private func mutated(_ data: Data, _ change: (inout [String: Any]) throws -> Void) throws -> Data {
        var object = try XCTUnwrap(
            try JSONSerialization.jsonObject(with: data, options: []) as? [String: Any]
        )
        try change(&object)
        return try JSONSerialization.data(withJSONObject: object, options: [])
    }

    private func mutateShader(_ data: Data, _ change: (inout [String: Any]) -> Void) throws -> Data {
        try mutated(data) { object in
            var items = try XCTUnwrap(object["items"] as? [[String: Any]])
            var shards = try XCTUnwrap(items[0]["shards"] as? [[String: Any]])
            change(&shards[0])
            items[0]["shards"] = shards
            object["items"] = items
        }
    }

    private func mutateVideo(_ data: Data, _ change: (inout [String: Any]) -> Void) throws -> Data {
        try mutated(data) { object in
            var items = try XCTUnwrap(object["items"] as? [[String: Any]])
            change(&items[0])
            object["items"] = items
        }
    }

    // MARK: - Pinned canonical vectors

    func testPinnedShardBodyVector() {
        let shard = PopopxChannelShard(
            index: 0, url: "https://cdn.example/ch/1/0.bin", bytes: 4096,
            iv: "AAECAwQFBgcICQoL", sha256: digest, signature: "c2ln"
        )
        let expected = "{\"bytes\":4096,\"index\":0,\"iv\":\"AAECAwQFBgcICQoL\",\"sha256\":\"\(digest)\",\"url\":\"https://cdn.example/ch/1/0.bin\"}"
        XCTAssertEqual(
            String(data: PopopxChannelsWire.canonicalShardBody(shard), encoding: .utf8), expected
        )
    }

    func testPinnedVideoBodyVector() {
        let shard = PopopxChannelShard(
            index: 0, url: "https://cdn.example/ch/1/0.bin", bytes: 4096,
            iv: "AAECAwQFBgcICQoL", sha256: digest, signature: "c2ln"
        )
        let video = PopopxChannelVideo(
            id: "v1", title: "He said \"hi\"\n/nice", creator: "Alice",
            timestamp: "2026-12-14T00:00:00Z", durationSeconds: 75, contentKey: "",
            shards: [shard], sha256: digest, signature: "c2ln"
        )
        let shardJSON = "{\"bytes\":4096,\"index\":0,\"iv\":\"AAECAwQFBgcICQoL\",\"sha256\":\"\(digest)\",\"signature\":\"c2ln\",\"url\":\"https://cdn.example/ch/1/0.bin\"}"
        let expected = "{\"contentKey\":\"\",\"creator\":\"Alice\",\"durationSeconds\":75,\"id\":\"v1\",\"shards\":[\(shardJSON)],\"timestamp\":\"2026-12-14T00:00:00Z\",\"title\":\"He said \\\"hi\\\"\\n/nice\"}"
        let actual = String(data: PopopxChannelsWire.canonicalVideoBody(video), encoding: .utf8)
        XCTAssertEqual(actual, expected)
        XCTAssertFalse(expected.contains("\\/"), "slashes stay raw in canonical JSON")
    }

    func testPinnedEnvelopeBodyVector() throws {
        let shard = PopopxChannelShard(
            index: 0, url: "https://cdn.example/ch/1/0.bin", bytes: 4096,
            iv: "AAECAwQFBgcICQoL", sha256: digest, signature: "c2ln"
        )
        let video = PopopxChannelVideo(
            id: "v1", title: "He said \"hi\"\n/nice", creator: "Alice",
            timestamp: "2026-12-14T00:00:00Z", durationSeconds: 75, contentKey: "",
            shards: [shard], sha256: digest, signature: "c2ln"
        )
        let publicKey = String(repeating: "A", count: 43)
        XCTAssertEqual(PopopxWireBase64.decodeURL(publicKey)?.count, 32)
        let feed = PopopxChannelsFeed(
            schema: "popopx.channels.v1", generatedAt: "2026-12-14T10:00:00Z", nodeId: "n1",
            publicKey: publicKey, videos: [video], signature: "c2ln"
        )
        let shardJSON = "{\"bytes\":4096,\"index\":0,\"iv\":\"AAECAwQFBgcICQoL\",\"sha256\":\"\(digest)\",\"signature\":\"c2ln\",\"url\":\"https://cdn.example/ch/1/0.bin\"}"
        let videoJSON = "{\"contentKey\":\"\",\"creator\":\"Alice\",\"durationSeconds\":75,\"id\":\"v1\",\"sha256\":\"\(digest)\",\"shards\":[\(shardJSON)],\"signature\":\"c2ln\",\"timestamp\":\"2026-12-14T00:00:00Z\",\"title\":\"He said \\\"hi\\\"\\n/nice\"}"
        let expected = "{\"generatedAt\":\"2026-12-14T10:00:00Z\",\"items\":[\(videoJSON)],\"nodeId\":\"n1\",\"publicKey\":\"\(publicKey)\",\"schema\":\"popopx.channels.v1\"}"
        let actual = String(data: PopopxChannelsWire.canonicalEnvelopeBody(feed), encoding: .utf8)
        XCTAssertEqual(actual, expected)
        XCTAssertTrue(try XCTUnwrap(actual).hasPrefix("{\"generatedAt\":\"2026-12-14T10:00:00Z\",\"items\":[{\"contentKey\":\"\""))
        XCTAssertTrue(try XCTUnwrap(actual).hasSuffix(",\"nodeId\":\"n1\",\"publicKey\":\"\(publicKey)\",\"schema\":\"popopx.channels.v1\"}"))
    }

    func testUnicodeTitleEscapingAndRoundTrip() throws {
        let title = "标題 \"q\" \\ \u{0001} 🎥"
        let shard = PopopxChannelShard(
            index: 0, url: "https://cdn.example/ch/1/0.bin", bytes: 4096,
            iv: "AAECAwQFBgcICQoL", sha256: digest, signature: "c2ln"
        )
        let video = PopopxChannelVideo(
            id: "v1", title: title, creator: "Alice", timestamp: "2026-12-14T00:00:00Z",
            durationSeconds: 75, contentKey: "", shards: [shard], sha256: digest, signature: "c2ln"
        )
        let canonical = try XCTUnwrap(
            String(data: PopopxChannelsWire.canonicalVideoBody(video), encoding: .utf8)
        )
        XCTAssertTrue(canonical.contains("\"title\":\"标題 \\\"q\\\" \\\\ \\u0001 🎥\""), canonical)
        XCTAssertTrue(canonical.contains("🎥"), "non-BMP scalars stay raw")

        let fixture = try makeFixture(title: title)
        let verdict = PopopxChannelsWire.verify(bytes: fixture.data, trustedPublicKey: nil, newerThanMs: nil)
        guard case let .accepted(feed) = verdict else {
            return XCTFail("expected accepted, got \(verdict)")
        }
        XCTAssertEqual(feed.videos.first?.title, title)
        let snapshot = PopopxChannelsSnapshot(feed: feed)
        let encoded = try XCTUnwrap(snapshot.toJSON())
        XCTAssertEqual(PopopxChannelsSnapshot.fromJSON(encoded), snapshot)
    }

    // MARK: - Parse refusal matrix

    func testParseMalformedAndSizeRefusals() throws {
        XCTAssertEqual(
            PopopxChannelsWire.parse(Data(repeating: 0x20, count: Int(PopopxChannelsWire.maximumFeedBytes) + 1)),
            .refused(.malformedJSON)
        )
        XCTAssertEqual(PopopxChannelsWire.parse(Data("not json".utf8)), .refused(.malformedJSON))
        XCTAssertEqual(PopopxChannelsWire.parse(Data("[1,2]".utf8)), .refused(.malformedJSON))
    }

    func testParseSchemaKeyAndSignatureRefusals() throws {
        let fixture = try makeFixture()
        XCTAssertEqual(
            PopopxChannelsWire.parse(try mutated(fixture.data) { $0["schema"] = "popopx.channels.v2" }),
            .refused(.schema)
        )
        XCTAssertEqual(
            PopopxChannelsWire.parse(try mutated(fixture.data) { $0.removeValue(forKey: "schema") }),
            .refused(.schema)
        )
        XCTAssertEqual(
            PopopxChannelsWire.parse(try mutated(fixture.data) { $0.removeValue(forKey: "generatedAt") }),
            .refused(.malformedJSON)
        )
        XCTAssertEqual(
            PopopxChannelsWire.parse(try mutated(fixture.data) { $0["publicKey"] = "" }),
            .refused(.emptyKey)
        )
        XCTAssertEqual(
            PopopxChannelsWire.parse(try mutated(fixture.data) { $0["publicKey"] = "not base64!" }),
            .refused(.emptyKey)
        )
        XCTAssertEqual(
            PopopxChannelsWire.parse(try mutated(fixture.data) { $0["signature"] = "" }),
            .refused(.emptySig)
        )
        XCTAssertEqual(
            PopopxChannelsWire.parse(try mutated(fixture.data) { $0.removeValue(forKey: "signature") }),
            .refused(.emptySig)
        )
    }

    func testParseVideoShapeRefusals() throws {
        let fixture = try makeFixture()
        let emptyItems = try mutated(fixture.data) { $0["items"] = [Any]() }
        XCTAssertEqual(PopopxChannelsWire.parse(emptyItems), .refused(.videoShape))
        let objectItems = try mutated(fixture.data) { $0["items"] = [String: Any]() }
        XCTAssertEqual(PopopxChannelsWire.parse(objectItems), .refused(.videoShape))
        let item = try XCTUnwrap((try JSONSerialization.jsonObject(with: fixture.data) as? [String: Any])?["items"] as? [Any])
        let tooMany = try mutated(fixture.data) { $0["items"] = Array(repeating: item[0], count: 31) }
        XCTAssertEqual(PopopxChannelsWire.parse(tooMany), .refused(.videoShape))

        let movedIndex = try mutateShader(fixture.data) { $0["index"] = 1 }
        XCTAssertEqual(PopopxChannelsWire.parse(movedIndex), .refused(.videoShape))
        let badIV = try mutateShader(fixture.data) { $0["iv"] = self.b64(Data(repeating: 1, count: 16)) }
        XCTAssertEqual(PopopxChannelsWire.parse(badIV), .refused(.videoShape))
        let emptyKey = try mutateVideo(fixture.data) { $0["contentKey"] = "c2ln" }
        XCTAssertEqual(PopopxChannelsWire.parse(emptyKey), .refused(.videoShape))
        let emptyShards = try mutateVideo(fixture.data) { $0["shards"] = [Any]() }
        XCTAssertEqual(PopopxChannelsWire.parse(emptyShards), .refused(.videoShape))
        let stringDuration = try mutateVideo(fixture.data) { $0["durationSeconds"] = "75" }
        XCTAssertEqual(PopopxChannelsWire.parse(stringDuration), .refused(.videoShape))
        let boolDuration = try mutateVideo(fixture.data) { $0["durationSeconds"] = true }
        XCTAssertEqual(PopopxChannelsWire.parse(boolDuration), .refused(.videoShape))
        let zeroID = try mutateVideo(fixture.data) { $0["id"] = "" }
        XCTAssertEqual(PopopxChannelsWire.parse(zeroID), .refused(.videoShape))
    }

    func testParseAcceptsValidFixtureAndContentKeyShape() throws {
        let keyBytes = Data((0..<32).map { UInt8($0) })
        let keyText = b64(keyBytes)
        let fixture = try makeFixture(contentKey: keyText)
        guard case let .accepted(feed) = PopopxChannelsWire.parse(fixture.data) else {
            return XCTFail("valid feed must parse")
        }
        XCTAssertEqual(feed, fixture.feed)
        XCTAssertEqual(feed.videos[0].contentKey, keyText)
        XCTAssertFalse(feed.videos[0].locked)
        XCTAssertEqual(PopopxChannelsWire.contentKeyBytes(feed.videos[0]), keyBytes)
        let lockedFixture = try makeFixture()
        XCTAssertTrue(lockedFixture.feed.videos[0].locked)
        XCTAssertNil(PopopxChannelsWire.contentKeyBytes(lockedFixture.feed.videos[0]))
    }

    // MARK: - Verification gates

    func testVerifyThreeGatesAndTamperClassification() throws {
        let fixture = try makeFixture()
        XCTAssertEqual(
            PopopxChannelsWire.verify(bytes: fixture.data, trustedPublicKey: fixture.publicKey, newerThanMs: nil),
            .accepted(fixture.feed)
        )

        // Shard signature gate fires first.
        let badShardSig = try mutateShader(fixture.data) { $0["signature"] = "c2ln" }
        XCTAssertEqual(
            PopopxChannelsWire.verify(bytes: badShardSig, trustedPublicKey: nil, newerThanMs: nil),
            .refused(.shardSignature)
        )

        // Renamed title breaks the video digest before the signature check.
        let renamed = try mutateVideo(fixture.data) { $0["title"] = "Renamed" }
        XCTAssertEqual(
            PopopxChannelsWire.verify(bytes: renamed, trustedPublicKey: nil, newerThanMs: nil),
            .refused(.videoDigest)
        )

        // Recomputed digest with the old signature fails at the video signature gate.
        var changedVideo = fixture.feed.videos[0]
        changedVideo = PopopxChannelVideo(
            id: changedVideo.id, title: "Renamed", creator: changedVideo.creator,
            timestamp: changedVideo.timestamp, durationSeconds: changedVideo.durationSeconds,
            contentKey: changedVideo.contentKey, shards: changedVideo.shards,
            sha256: changedVideo.sha256, signature: changedVideo.signature
        )
        let recomputed = PopopxWireCrypto.sha256Hex(PopopxChannelsWire.canonicalVideoBody(changedVideo))
        let unsigned = try mutated(renamed) { object in
            var items = try XCTUnwrap(object["items"] as? [[String: Any]])
            items[0]["sha256"] = recomputed
            object["items"] = items
        }
        XCTAssertEqual(
            PopopxChannelsWire.verify(bytes: unsigned, trustedPublicKey: nil, newerThanMs: nil),
            .refused(.videoSignature)
        )

        // Envelope signature gate.
        let strangerSignature = try sign(Data("other bytes".utf8), with: fixture.key)
        let badEnvelope = try mutated(fixture.data) { $0["signature"] = strangerSignature }
        XCTAssertEqual(
            PopopxChannelsWire.verify(bytes: badEnvelope, trustedPublicKey: nil, newerThanMs: nil),
            .refused(.envelopeSignature)
        )

        // TOFU pin mismatch.
        let strangerKey = Curve25519.Signing.PrivateKey().publicKey.rawRepresentation
        XCTAssertEqual(
            PopopxChannelsWire.verify(
                bytes: fixture.data, trustedPublicKey: b64(strangerKey), newerThanMs: nil
            ),
            .refused(.keyMismatch)
        )

        // Recency is strict.
        let generatedAtMs = try XCTUnwrap(fixture.feed.generatedAtMs)
        XCTAssertEqual(
            PopopxChannelsWire.verify(bytes: fixture.data, trustedPublicKey: nil, newerThanMs: generatedAtMs),
            .refused(.stale)
        )
        XCTAssertEqual(
            PopopxChannelsWire.verify(bytes: fixture.data, trustedPublicKey: nil, newerThanMs: generatedAtMs + 1),
            .refused(.stale)
        )
        XCTAssertEqual(
            PopopxChannelsWire.verify(bytes: fixture.data, trustedPublicKey: nil, newerThanMs: generatedAtMs - 1),
            .accepted(fixture.feed)
        )
    }

    func testVerifyDirectRefusals() {
        let key = Curve25519.Signing.PrivateKey()
        let publicKey = b64(key.publicKey.rawRepresentation)
        let shard = PopopxChannelShard(
            index: 0, url: "https://cdn.example/ch/1/0.bin", bytes: 4096,
            iv: "AAECAwQFBgcICQoL", sha256: digest, signature: "c2ln"
        )
        let video = PopopxChannelVideo(
            id: "v1", title: "T", creator: "Alice", timestamp: "2026-12-14T00:00:00Z",
            durationSeconds: 1, contentKey: "", shards: [shard], sha256: digest, signature: "c2ln"
        )
        let emptyKeyFeed = PopopxChannelsFeed(
            schema: "popopx.channels.v1", generatedAt: "2026-12-14T10:00:00Z", nodeId: "n1",
            publicKey: "", videos: [video], signature: "c2ln"
        )
        XCTAssertEqual(
            PopopxChannelsWire.verify(feed: emptyKeyFeed, trustedPublicKey: nil, newerThanMs: nil),
            .refused(.emptyKey)
        )
        let badDateFeed = PopopxChannelsFeed(
            schema: "popopx.channels.v1", generatedAt: "not-a-date", nodeId: "n1",
            publicKey: publicKey, videos: [video], signature: "c2ln"
        )
        XCTAssertEqual(
            PopopxChannelsWire.verify(feed: badDateFeed, trustedPublicKey: nil, newerThanMs: nil),
            .refused(.shardSignature)
        )
    }

    // MARK: - Ingest and snapshot

    func testIngestTofuStaleAndRotationStamp() throws {
        let first = try makeFixture(generatedAt: "2026-12-14T10:00:00Z", nodeId: "node-A")
        guard case let .stored(snapshot) = PopopxChannelsWire.ingest(
            data: first.data, current: nil, nowMs: 1_000
        ) else {
            return XCTFail("first feed must store")
        }
        XCTAssertNil(snapshot.keyChangedAtMs)
        XCTAssertEqual(snapshot.publicKey, first.publicKey)

        // Same feed again is stale.
        XCTAssertEqual(
            PopopxChannelsWire.ingest(data: first.data, current: snapshot, nowMs: 1_500),
            .refused(.stale, snapshot)
        )

        // Newer feed under a rotated key is refused, but stamps keyChangedAtMs once.
        let rotatedKey = Curve25519.Signing.PrivateKey()
        let rotated = try makeFixture(
            key: rotatedKey, generatedAt: "2026-12-14T11:00:00Z", nodeId: "node-A"
        )
        guard case let .refused(.keyMismatch, stamped?) = PopopxChannelsWire.ingest(
            data: rotated.data, current: snapshot, nowMs: 2_000
        ) else {
            return XCTFail("rotation must refuse with a stamped state")
        }
        XCTAssertEqual(stamped.keyChangedAtMs, 2_000)
        XCTAssertEqual(stamped.publicKey, first.publicKey)
        XCTAssertEqual(stamped.videos, snapshot.videos)
        XCTAssertEqual(stamped.generatedAt, snapshot.generatedAt)

        // A second rotation refusal does not restamp.
        XCTAssertEqual(
            PopopxChannelsWire.ingest(data: rotated.data, current: stamped, nowMs: 3_000),
            .refused(.keyMismatch, stamped)
        )

        // A newer feed under the same key still stores.
        let newer = try makeFixture(
            key: first.key, title: "Newer", generatedAt: "2026-12-14T12:00:00Z", nodeId: "node-A"
        )
        guard case let .stored(next) = PopopxChannelsWire.ingest(
            data: newer.data, current: snapshot, nowMs: 4_000
        ) else {
            return XCTFail("same-key newer feed must store")
        }
        XCTAssertEqual(next.videos.first?.title, "Newer")
    }

    func testSnapshotRoundTripAndStrictReader() throws {
        let fixture = try makeFixture()
        let snapshot = PopopxChannelsSnapshot(feed: fixture.feed, keyChangedAtMs: 1_234)
        let data = try XCTUnwrap(snapshot.toJSON())
        XCTAssertEqual(PopopxChannelsSnapshot.fromJSON(data), snapshot)

        let minimal = PopopxChannelsSnapshot(feed: fixture.feed, keyChangedAtMs: nil)
        XCTAssertEqual(PopopxChannelsSnapshot.fromJSON(try XCTUnwrap(minimal.toJSON())), minimal)

        let badKeyChanged = try mutated(data) { $0["keyChangedAtMs"] = true }
        XCTAssertEqual(PopopxChannelsSnapshot.fromJSON(badKeyChanged)?.keyChangedAtMs, nil)
        let badShard = try mutated(data) { object in
            var videos = try XCTUnwrap(object["videos"] as? [[String: Any]])
            videos[0]["shards"] = [Any]()
            object["videos"] = videos
        }
        XCTAssertNil(PopopxChannelsSnapshot.fromJSON(badShard))
    }

    func testArtifactPredicates() {
        XCTAssertTrue(PopopxChannelsWire.isArtifact(fileName: "channels.json", byteCount: 1))
        XCTAssertTrue(PopopxChannelsWire.isArtifact(
            fileName: "channels.json", byteCount: PopopxChannelsWire.maximumFeedBytes
        ))
        XCTAssertFalse(PopopxChannelsWire.isArtifact(fileName: "channels.json", byteCount: 0))
        XCTAssertFalse(PopopxChannelsWire.isArtifact(
            fileName: "channels.json", byteCount: PopopxChannelsWire.maximumFeedBytes + 1
        ))
        XCTAssertFalse(PopopxChannelsWire.isArtifact(fileName: "Channels.json", byteCount: 10))
        XCTAssertFalse(PopopxChannelsWire.isArtifact(fileName: "manifest.json", byteCount: 10))

        XCTAssertTrue(PopopxChannelsInbox.isArtifact(fileName: "channels.json", byteCount: 10))
        XCTAssertTrue(PopopxChannelsInbox.isArtifact(fileName: "manifest.json", byteCount: 10))
        XCTAssertFalse(PopopxChannelsInbox.isArtifact(fileName: "other.json", byteCount: 10))
        XCTAssertFalse(PopopxChannelsInbox.isArtifact(fileName: "channels.json", byteCount: 0))
    }

    // MARK: - Shard pipeline

    private struct SealedFixture {
        let video: PopopxChannelVideo
        let shard: PopopxChannelShard
        let nodeKey: Data
        let plaintext: Data
        let ciphertext: Data
    }

    private func makeSealed(
        contentKey: Data = Data((0..<32).map { UInt8(0x10 + $0) }),
        videoContentKey: Data? = nil
    ) throws -> SealedFixture {
        let nodeKey = Curve25519.Signing.PrivateKey()
        let nonceData = Data((0..<12).map { UInt8($0) })
        let plaintext = Data("channel shard plaintext".utf8)
        let key = SymmetricKey(data: contentKey)
        let nonce = try AES.GCM.Nonce(data: nonceData)
        let sealed = try AES.GCM.seal(plaintext, using: key, nonce: nonce)
        let ciphertext = sealed.ciphertext + sealed.tag
        let shardBase = PopopxChannelShard(
            index: 0, url: "https://cdn.example/ch/1/0.bin", bytes: Int64(ciphertext.count),
            iv: b64(nonceData), sha256: PopopxWireCrypto.sha256Hex(ciphertext), signature: "c2ln"
        )
        let signature = try sign(PopopxChannelsWire.canonicalShardBody(shardBase), with: nodeKey)
        let shard = PopopxChannelShard(
            index: 0, url: shardBase.url, bytes: shardBase.bytes, iv: shardBase.iv,
            sha256: shardBase.sha256, signature: signature
        )
        let encodedKey = b64(videoContentKey ?? contentKey)
        let video = PopopxChannelVideo(
            id: "v1", title: "T", creator: "Alice", timestamp: "2026-12-14T00:00:00Z",
            durationSeconds: 5, contentKey: encodedKey, shards: [shard],
            sha256: String(repeating: "a", count: 64), signature: "c2ln"
        )
        return SealedFixture(
            video: video, shard: shard, nodeKey: nodeKey.publicKey.rawRepresentation,
            plaintext: plaintext, ciphertext: ciphertext
        )
    }

    func testShardPipelineOpensVerifiedCiphertext() throws {
        let fixture = try makeSealed()
        XCTAssertEqual(
            PopopxShardPipeline.open(
                video: fixture.video, shard: fixture.shard,
                ciphertext: fixture.ciphertext, nodeKey: fixture.nodeKey
            ),
            .opened(fixture.plaintext)
        )
    }

    func testShardPipelineSizeBeforeDigestAndSignature() throws {
        let fixture = try makeSealed()
        XCTAssertEqual(
            PopopxShardPipeline.open(
                video: fixture.video, shard: fixture.shard,
                ciphertext: Data(fixture.ciphertext.dropLast()), nodeKey: fixture.nodeKey
            ),
            .refused(.size)
        )
        XCTAssertEqual(
            PopopxShardPipeline.open(
                video: fixture.video, shard: fixture.shard,
                ciphertext: Data(), nodeKey: fixture.nodeKey
            ),
            .refused(.size)
        )

        var flipped = fixture.ciphertext
        flipped[flipped.count - 1] ^= 0xFF
        let wrongKey = Curve25519.Signing.PrivateKey().publicKey.rawRepresentation
        XCTAssertEqual(
            PopopxShardPipeline.open(
                video: fixture.video, shard: fixture.shard, ciphertext: flipped, nodeKey: wrongKey
            ),
            .refused(.digest),
            "digest is checked before the signature"
        )
        XCTAssertEqual(
            PopopxShardPipeline.open(
                video: fixture.video, shard: fixture.shard,
                ciphertext: fixture.ciphertext, nodeKey: wrongKey
            ),
            .refused(.signature)
        )
    }

    func testShardPipelineSignatureBeforeKey() throws {
        let fixture = try makeSealed()
        let wrongKey = Curve25519.Signing.PrivateKey().publicKey.rawRepresentation
        XCTAssertEqual(
            PopopxShardPipeline.open(
                video: fixture.video, shard: fixture.shard,
                ciphertext: fixture.ciphertext, nodeKey: wrongKey
            ),
            .refused(.signature)
        )
        let lockedVideo = PopopxChannelVideo(
            id: fixture.video.id, title: fixture.video.title, creator: fixture.video.creator,
            timestamp: fixture.video.timestamp, durationSeconds: fixture.video.durationSeconds,
            contentKey: "", shards: fixture.video.shards, sha256: fixture.video.sha256,
            signature: fixture.video.signature
        )
        XCTAssertEqual(
            PopopxShardPipeline.open(
                video: lockedVideo, shard: fixture.shard,
                ciphertext: fixture.ciphertext, nodeKey: wrongKey
            ),
            .refused(.signature),
            "signature gate fires before the missing content key"
        )
        XCTAssertEqual(
            PopopxShardPipeline.open(
                video: lockedVideo, shard: fixture.shard,
                ciphertext: fixture.ciphertext, nodeKey: fixture.nodeKey
            ),
            .refused(.key)
        )
    }

    func testShardPipelineDecryptWithWrongContentKey() throws {
        let fixture = try makeSealed()
        let otherKey = Data((0..<32).map { UInt8(0x80 + $0) })
        let otherVideo = PopopxChannelVideo(
            id: fixture.video.id, title: fixture.video.title, creator: fixture.video.creator,
            timestamp: fixture.video.timestamp, durationSeconds: fixture.video.durationSeconds,
            contentKey: b64(otherKey), shards: fixture.video.shards,
            sha256: fixture.video.sha256, signature: fixture.video.signature
        )
        XCTAssertEqual(
            PopopxShardPipeline.open(
                video: otherVideo, shard: fixture.shard,
                ciphertext: fixture.ciphertext, nodeKey: fixture.nodeKey
            ),
            .refused(.decrypt)
        )
    }

    func testFetchAndOpenFailsClosedOnUnsupportedScheme() async throws {
        let fixture = try makeSealed()
        let ftpShard = PopopxChannelShard(
            index: 0, url: "ftp://127.0.0.1/0.bin", bytes: fixture.shard.bytes,
            iv: fixture.shard.iv, sha256: fixture.shard.sha256, signature: fixture.shard.signature
        )
        let verdict = await PopopxShardPipeline.fetchAndOpen(
            video: fixture.video, shard: ftpShard, nodeKey: fixture.nodeKey
        )
        XCTAssertEqual(verdict, .refused(.size))
    }

    // MARK: - v2 channel receipt (ECDSA P-256)

    private struct ReceiptFixture {
        let key: P256.Signing.PrivateKey
        let publicKey: String
        let token: PopopxBotChannelReceiptToken
        let wire: String
        let canonical: String
    }

    private func makeReceipt(
        sku: PopopxChannelSku = .subMonthly,
        videoId: String? = nil,
        channelId: String = "chan_1",
        issuedAtMs: Int64 = 1_766_000_000_000,
        expiresAtMs: Int64? = nil,
        quantity: Int = 1
    ) throws -> ReceiptFixture {
        let key = P256.Signing.PrivateKey()
        let publicKey = b64(key.publicKey.x963Representation)
        let expiry: Int64
        if let expiresAtMs {
            expiry = expiresAtMs
        } else if let days = sku.days {
            expiry = PopopxChannelSku.subscriptionExpiryMs(
                days: days, quantity: quantity, issuedAtMs: issuedAtMs
            )
        } else {
            expiry = 0
        }
        let nonce = "0123456789abcdef0123456789abcdef"
        let txId = "tx_abc-123"
        let parts = [
            nonce, sku.productId, String(quantity), txId, String(issuedAtMs),
            channelId, videoId ?? "", String(expiry),
        ]
        let canonical = "popopx|btcpay_channel_receipt|" + parts.joined(separator: "|")
        let signature = b64(try key.signature(for: Data(canonical.utf8)).derRepresentation)
        let token = PopopxBotChannelReceiptToken(
            nonce: nonce, sku: sku, quantity: quantity, txId: txId, issuedAtMs: issuedAtMs,
            channelId: channelId, videoId: videoId, expiresAtMs: expiry,
            issuerPublicKeyBase64URL: publicKey, signature: signature
        )
        return ReceiptFixture(
            key: key, publicKey: publicKey, token: token, wire: token.wireString(), canonical: canonical
        )
    }

    func testChannelReceiptCanonicalWireAndP256Verification() throws {
        let fixture = try makeReceipt()
        XCTAssertEqual(
            fixture.canonical,
            "popopx|btcpay_channel_receipt|0123456789abcdef0123456789abcdef|com.popopx.channel.sub.monthly|1|tx_abc-123|1766000000000|chan_1||1768592000000"
        )
        XCTAssertEqual(String(data: fixture.token.canonicalBytes, encoding: .utf8), fixture.canonical)
        XCTAssertEqual(fixture.token.expiresAtMs, 1_766_000_000_000 + 30 * 86_400_000)
        XCTAssertEqual(
            fixture.wire,
            "popopx://btcpay?kind=receipt&v=2&n=0123456789abcdef0123456789abcdef&sku=com.popopx.channel.sub.monthly&q=1&tx=tx_abc-123&t=1766000000000&ch=chan_1&x=1768592000000&e=\(fixture.publicKey)&s=\(fixture.token.signature)"
        )
        XCTAssertFalse(fixture.wire.contains("&vid="))
        XCTAssertTrue(fixture.token.isIssuerSignatureValid)
        XCTAssertFalse(fixture.token.isTrustedIssuer)
        XCTAssertEqual(PopopxBotChannelReceiptToken.parseToken(fixture.wire), fixture.token)
        XCTAssertEqual(
            PopopxBotChannelReceiptToken.parse("Payment received\n\(fixture.wire)\nthanks"),
            fixture.token
        )
    }

    func testChannelReceiptTipAndVideoVariant() throws {
        let tip = try makeReceipt(
            sku: .tip, videoId: "video-abc", channelId: "chan_1",
            issuedAtMs: 1_766_000_000_000, expiresAtMs: 0
        )
        XCTAssertEqual(
            tip.canonical,
            "popopx|btcpay_channel_receipt|0123456789abcdef0123456789abcdef|com.popopx.channel.tip|1|tx_abc-123|1766000000000|chan_1|video-abc|0"
        )
        XCTAssertTrue(tip.token.isIssuerSignatureValid)
        XCTAssertTrue(tip.wire.contains("&ch=chan_1&vid=video-abc&x=0&e="))
        XCTAssertEqual(PopopxBotChannelReceiptToken.parseToken(tip.wire), tip.token)

        let channelTip = try makeReceipt(
            sku: .tip, videoId: nil, issuedAtMs: 1_766_000_000_000, expiresAtMs: 0
        )
        XCTAssertFalse(channelTip.wire.contains("&vid="))
        XCTAssertTrue(channelTip.wire.contains("&ch=chan_1&x=0&e="))
        XCTAssertEqual(PopopxBotChannelReceiptToken.parseToken(channelTip.wire), channelTip.token)

        let quarterly = try makeReceipt(sku: .subQuarterly)
        XCTAssertEqual(quarterly.token.expiresAtMs, 1_766_000_000_000 + 90 * 86_400_000)
        let annual = try makeReceipt(sku: .subAnnual)
        XCTAssertEqual(annual.token.expiresAtMs, 1_766_000_000_000 + 365 * 86_400_000)
        let doubled = try makeReceipt(sku: .subMonthly, quantity: 2)
        XCTAssertEqual(doubled.token.expiresAtMs, 1_766_000_000_000 + 60 * 86_400_000)
    }

    func testChannelReceiptRejectsTamperingAndWrongAlgorithm() throws {
        let fixture = try makeReceipt()
        var mutatedToken = fixture.token
        mutatedToken = PopopxBotChannelReceiptToken(
            nonce: mutatedToken.nonce, sku: mutatedToken.sku, quantity: mutatedToken.quantity,
            txId: mutatedToken.txId, issuedAtMs: mutatedToken.issuedAtMs,
            channelId: mutatedToken.channelId, videoId: mutatedToken.videoId,
            expiresAtMs: mutatedToken.expiresAtMs,
            issuerPublicKeyBase64URL: mutatedToken.issuerPublicKeyBase64URL,
            signature: b64(Data(repeating: 0x30, count: 64))
        )
        XCTAssertFalse(mutatedToken.isIssuerSignatureValid)
        XCTAssertEqual(
            PopopxBotChannelReceiptToken.parseToken(
                fixture.wire.replacingOccurrences(of: "tx=tx_abc-123", with: "tx=tx_abc-124")
            )?.isIssuerSignatureValid,
            false
        )

        // Ed25519 signature under the canonical bytes must not verify as P-256, even when `e` carries
        // an Ed25519 key of the right shape.
        let edKey = Curve25519.Signing.PrivateKey()
        let edSignature = b64(try edKey.signature(for: fixture.token.canonicalBytes))
        let edToken = PopopxBotChannelReceiptToken(
            nonce: fixture.token.nonce, sku: fixture.token.sku, quantity: fixture.token.quantity,
            txId: fixture.token.txId, issuedAtMs: fixture.token.issuedAtMs,
            channelId: fixture.token.channelId, videoId: fixture.token.videoId,
            expiresAtMs: fixture.token.expiresAtMs,
            issuerPublicKeyBase64URL: b64(edKey.publicKey.rawRepresentation),
            signature: edSignature
        )
        XCTAssertFalse(edToken.isIssuerSignatureValid, "v2 receipts are ECDSA P-256, never Ed25519")
        let mixedToken = PopopxBotChannelReceiptToken(
            nonce: fixture.token.nonce, sku: fixture.token.sku, quantity: fixture.token.quantity,
            txId: fixture.token.txId, issuedAtMs: fixture.token.issuedAtMs,
            channelId: fixture.token.channelId, videoId: fixture.token.videoId,
            expiresAtMs: fixture.token.expiresAtMs,
            issuerPublicKeyBase64URL: fixture.publicKey, signature: edSignature
        )
        XCTAssertFalse(mixedToken.isIssuerSignatureValid)
    }

    func testChannelReceiptParseRejectedShapes() throws {
        let fixture = try makeReceipt()
        let wire = fixture.wire
        func replacing(_ old: String, _ new: String) -> String {
            wire.replacingOccurrences(of: old, with: new)
        }
        let invalid: [String] = [
            replacing("kind=receipt", "kind=receipt2"),
            replacing("v=2", "v=1"),
            replacing("kind=receipt", "kind=order"),
            replacing("n=0123456789abcdef0123456789abcdef", "n=0123456789abcde"),
            replacing("n=0123456789abcdef0123456789abcdef", "n=0123456789ABCDEF0123456789abcdef"),
            replacing("sku=com.popopx.channel.sub.monthly", "sku=com.popopx.channel.sub.weekly"),
            replacing("q=1", "q=0"),
            replacing("q=1", "q=10"),
            replacing("tx=tx_abc-123", "tx="),
            replacing("tx=tx_abc-123", "tx=tx:bad"),
            replacing("tx=tx_abc-123", "tx=" + String(repeating: "a", count: 81)),
            replacing("t=1766000000000", "t=17660000000x"),
            replacing("t=1766000000000", "t=1766000000000000"),
            replacing("ch=chan_1", "ch=bad:id"),
            replacing("ch=chan_1", "ch=" + String(repeating: "a", count: 65)),
            replacing("&ch=chan_1&x=", "&ch=chan_1&vid=&x="),
            replacing("x=1768592000000", "x=0"),
            replacing("x=1768592000000", "x=1766000000000"),
            replacing("x=1768592000000", "x=1765999999999"),
            replacing("&e=\(fixture.publicKey)", "&e="),
            replacing("&s=\(fixture.token.signature)", "&s="),
            wire.replacingOccurrences(of: "popopx://btcpay?", with: "https://btcpay?"),
            wire.replacingOccurrences(of: "popopx://btcpay?", with: "popopx://evilbtcpay?"),
            "popopx://btcpay?kind=bogus&" + wire.replacingOccurrences(of: "popopx://btcpay?", with: ""),
            replacing("e=\(fixture.publicKey)", "e=" + String(repeating: "A", count: 121)),
        ]
        for text in invalid {
            XCTAssertNil(PopopxBotChannelReceiptToken.parseToken(text), "should reject: \(text)")
        }

        let tip = try makeReceipt(sku: .tip, videoId: "video-abc", expiresAtMs: 0)
        XCTAssertNil(PopopxBotChannelReceiptToken.parseToken(
            tip.wire.replacingOccurrences(of: "x=0", with: "x=1766000000001")
        ))
        XCTAssertNil(PopopxBotChannelReceiptToken.parseToken(
            tip.wire.replacingOccurrences(of: "q=1", with: "q=2")
        ))
        let subscription = try makeReceipt(sku: .subQuarterly)
        XCTAssertNil(PopopxBotChannelReceiptToken.parseToken(
            subscription.wire.replacingOccurrences(of: "&x=1773776000000", with: "&x=0")
        ))
    }

    // MARK: - Channel order token and SKUs

    func testSkuCatalogAndExpiry() {
        XCTAssertEqual(PopopxChannelSku.subMonthly.productId, "com.popopx.channel.sub.monthly")
        XCTAssertEqual(PopopxChannelSku.subQuarterly.productId, "com.popopx.channel.sub.quarterly")
        XCTAssertEqual(PopopxChannelSku.subAnnual.productId, "com.popopx.channel.sub.annual")
        XCTAssertEqual(PopopxChannelSku.tip.productId, "com.popopx.channel.tip")
        XCTAssertEqual(PopopxChannelSku.subMonthly.days, 30)
        XCTAssertEqual(PopopxChannelSku.subQuarterly.days, 90)
        XCTAssertEqual(PopopxChannelSku.subAnnual.days, 365)
        XCTAssertNil(PopopxChannelSku.tip.days)
        XCTAssertTrue(PopopxChannelSku.tip.isTip)
        XCTAssertFalse(PopopxChannelSku.subMonthly.isTip)
        XCTAssertEqual(PopopxChannelSku.subMonthly.fallbackPriceText, "$9.99")
        XCTAssertEqual(PopopxChannelSku.subQuarterly.fallbackPriceText, "$24.99")
        XCTAssertEqual(PopopxChannelSku.subAnnual.fallbackPriceText, "$79.99")
        XCTAssertNil(PopopxChannelSku.tip.fallbackPriceText)
        XCTAssertEqual(
            PopopxChannelSku.subscriptionExpiryMs(days: 30, quantity: 2, issuedAtMs: 1_000),
            1_000 + 60 * 86_400_000
        )
        for sku in PopopxChannelSku.allCases {
            XCTAssertEqual(PopopxChannelSku.fromProductId(sku.productId), sku)
        }
        XCTAssertNil(PopopxChannelSku.fromProductId("com.popopx.badge.node.monthly"))
    }

    func testOrderTokenAndChannelTarget() throws {
        let nonce = "0123456789abcdef0123456789abcdef"
        let order = try XCTUnwrap(PopopxBotOrderToken.make(
            skuId: PopopxChannelSku.subMonthly.productId, quantity: 1,
            createdAtMs: 1_766_000_000_000, nonce: nonce
        ))
        XCTAssertEqual(
            order.wireString(),
            "popopx://btcpay?kind=order&v=1&sku=com.popopx.channel.sub.monthly&q=1&n=\(nonce)&t=1766000000000"
        )
        XCTAssertEqual(order.shortReference, "01234567")
        XCTAssertEqual(PopopxBotOrderToken.parse(order.wireString()), order)
        XCTAssertEqual(PopopxBotOrderToken.parse("see \(order.wireString()) now"), order)

        let target = PopopxChannelOrderTarget(
            channelId: "chan_1", videoId: "video-abc", amountUsd: "5.00"
        )
        XCTAssertEqual(target.queryFragment(), "&channel_id=chan_1&video_id=video-abc&amount_usd=5.00")
        let channelWire = try XCTUnwrap(order.channelWireString(target: target))
        XCTAssertEqual(channelWire, order.wireString() + "&channel_id=chan_1&video_id=video-abc&amount_usd=5.00")
        let parsed = try XCTUnwrap(PopopxBotOrderToken.parseChannelToken(channelWire))
        XCTAssertEqual(parsed.order, order)
        XCTAssertEqual(parsed.target, target)

        let subscriptionTarget = PopopxChannelOrderTarget(channelId: "chan_1")
        let subscriptionWire = try XCTUnwrap(order.channelWireString(target: subscriptionTarget))
        let parsedSubscription = try XCTUnwrap(PopopxBotOrderToken.parseChannelToken(subscriptionWire))
        XCTAssertEqual(parsedSubscription.target.channelId, "chan_1")
        XCTAssertNil(parsedSubscription.target.videoId)
        XCTAssertNil(parsedSubscription.target.amountUsd)
        XCTAssertNil(PopopxBotOrderToken.parseChannelToken(order.wireString()), "channel_id is required")

        XCTAssertNil(PopopxBotOrderToken.make(skuId: PopopxChannelSku.tip.productId, quantity: 0, createdAtMs: 1))
        XCTAssertNil(PopopxBotOrderToken.make(skuId: PopopxChannelSku.tip.productId, quantity: 10, createdAtMs: 1))
        XCTAssertNil(PopopxBotOrderToken.make(
            skuId: PopopxChannelSku.tip.productId, quantity: 1, createdAtMs: 1, nonce: "short"
        ))
        XCTAssertNil(PopopxBotOrderToken.make(
            skuId: PopopxChannelSku.tip.productId, quantity: 1, createdAtMs: 1,
            nonce: "0123456789ABCDEF0123456789abcdef"
        ))
        XCTAssertNil(PopopxBotOrderToken.parseToken(
            order.wireString().replacingOccurrences(of: "com.popopx.channel.sub.monthly", with: "com.popopx.unknown")
        ))
        XCTAssertNil(PopopxBotOrderToken.parseToken(order.wireString().replacingOccurrences(of: "v=1", with: "v=2")))
        let minted = PopopxBotOrderToken.mintNonce()
        XCTAssertEqual(minted.count, 32)
        XCTAssertTrue(PopopxBotOrderToken.isValidNonce(minted))
    }

    func testChannelOrderTargetAndAmountValidation() {
        XCTAssertTrue(PopopxChannelOrderFields.isValidUsdAmount("1"))
        XCTAssertTrue(PopopxChannelOrderFields.isValidUsdAmount("12.5"))
        XCTAssertTrue(PopopxChannelOrderFields.isValidUsdAmount("0.00000001"))
        XCTAssertTrue(PopopxChannelOrderFields.isValidUsdAmount("01.50"))
        for bad in ["", "0", "0.00", "1.", ".5", "1,5", "1.000000000", "-1", "1e2", "1.234567890"] {
            XCTAssertFalse(PopopxChannelOrderFields.isValidUsdAmount(bad), bad)
        }
        XCTAssertTrue(PopopxChannelOrderFields.isValidChannelId("chan_1"))
        XCTAssertTrue(PopopxChannelOrderFields.isValidVideoId("video-abc"))
        XCTAssertFalse(PopopxChannelOrderFields.isValidChannelId(""))
        XCTAssertFalse(PopopxChannelOrderFields.isValidChannelId("chan:1"))
        XCTAssertFalse(PopopxChannelOrderFields.isValidChannelId(String(repeating: "a", count: 65)))
        XCTAssertFalse(PopopxChannelOrderTarget(channelId: "chan:1").isValid)
        XCTAssertFalse(PopopxChannelOrderTarget(channelId: "chan_1", videoId: "bad/video").isValid)
        XCTAssertFalse(PopopxChannelOrderTarget(channelId: "chan_1", amountUsd: "0").isValid)
        XCTAssertNil(PopopxChannelOrderTarget(channelId: "chan:1").queryFragment())
        XCTAssertNil(PopopxChannelOrderTarget(channelId: "chan_1", amountUsd: "0").queryFragment())
        XCTAssertEqual(
            PopopxChannelOrderTarget.fromFields([
                "channel_id": "chan_1", "amount_usd": "2.5",
            ]),
            PopopxChannelOrderTarget(channelId: "chan_1", amountUsd: "2.5")
        )
        XCTAssertNil(PopopxChannelOrderTarget.fromFields(["video_id": "video-abc"]))
        XCTAssertEqual(PopopxCommerceWire.digits("123", maximumDigits: 3), 123)
        XCTAssertNil(PopopxCommerceWire.digits("1234", maximumDigits: 3))
        XCTAssertNil(PopopxCommerceWire.digits("12a", maximumDigits: 3))
        XCTAssertNil(PopopxCommerceWire.digits("-1", maximumDigits: 3))
    }
}
