import CryptoKit
import XCTest
@testable import POPOPX
@testable import POPOPXChat

/// Loopback coverage for the shard mirror: a real NWListener socket serves only cached, catalogued
/// ciphertext; the capped fetcher and the shard pipeline run end-to-end over 127.0.0.1:ephemeral.
final class PopopxChannelsLoopbackTests: XCTestCase {

    // MARK: - Fixtures

    private func b64(_ data: Data) -> String {
        PopopxWireBase64.encodeUnpadded(data)
    }

    private struct LoopFixture {
        let video: PopopxChannelVideo
        let shards: [PopopxChannelShard]
        let ciphertexts: [Data]
        let plaintexts: [Data]
        let nodeKey: Data
    }

    private func makeLoopFixture(
        videoId: String,
        shardCount: Int,
        baseURL: String? = nil
    ) throws -> LoopFixture {
        let nodeKey = Curve25519.Signing.PrivateKey()
        let keyData = Data((0..<32).map { UInt8(0x20 + $0) })
        let key = SymmetricKey(data: keyData)
        var shards: [PopopxChannelShard] = []
        var ciphertexts: [Data] = []
        var plaintexts: [Data] = []
        for index in 0..<shardCount {
            let nonceData = Data((0..<12).map { UInt8($0 + index) })
            let plaintext = Data("mirror fragment \(index) for \(videoId)".utf8)
            let sealed = try AES.GCM.seal(
                plaintext, using: key, nonce: try AES.GCM.Nonce(data: nonceData)
            )
            let ciphertext = sealed.ciphertext + sealed.tag
            let url = baseURL.map { "\($0)/shards/\(videoId)/\(index)" }
                ?? "http://127.0.0.1:1/placeholder/\(videoId)/\(index)"
            let placeholder = PopopxChannelShard(
                index: index, url: url, bytes: Int64(ciphertext.count), iv: b64(nonceData),
                sha256: PopopxWireCrypto.sha256Hex(ciphertext), signature: "c2ln"
            )
            let signature = b64(try nodeKey.signature(
                for: PopopxChannelsWire.canonicalShardBody(placeholder)
            ))
            shards.append(PopopxChannelShard(
                index: index, url: url, bytes: placeholder.bytes, iv: placeholder.iv,
                sha256: placeholder.sha256, signature: signature
            ))
            ciphertexts.append(ciphertext)
            plaintexts.append(plaintext)
        }
        let video = PopopxChannelVideo(
            id: videoId, title: "Loop", creator: "Alice", timestamp: "2026-12-14T00:00:00Z",
            durationSeconds: 5, contentKey: b64(keyData), shards: shards,
            sha256: String(repeating: "a", count: 64), signature: "c2ln"
        )
        return LoopFixture(
            video: video, shards: shards, ciphertexts: ciphertexts, plaintexts: plaintexts,
            nodeKey: nodeKey.publicKey.rawRepresentation
        )
    }

    private func fetch(
        _ url: URL,
        method: String = "GET"
    ) async throws -> (data: Data, status: Int, response: HTTPURLResponse?) {
        var request = URLRequest(url: url)
        request.httpMethod = method
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForRequest = 10
        configuration.timeoutIntervalForResource = 10
        configuration.requestCachePolicy = .reloadIgnoringLocalAndRemoteCacheData
        configuration.urlCache = nil
        let session = URLSession(configuration: configuration)
        defer { session.finishTasksAndInvalidate() }
        let (data, response) = try await session.data(for: request)
        let http = response as? HTTPURLResponse
        return (data, http?.statusCode ?? -1, http)
    }

    private final class ServedCounter: @unchecked Sendable {
        private let lock = NSLock()
        private var values: [Int64] = []

        func add(_ bytes: Int64) {
            lock.lock()
            values.append(bytes)
            lock.unlock()
        }

        var count: Int {
            lock.lock()
            defer { lock.unlock() }
            return values.count
        }

        var total: Int64 {
            lock.lock()
            defer { lock.unlock() }
            return values.reduce(0, +)
        }
    }

    private func cacheDirectory(for videoId: String) -> URL {
        PopopxChannelsStore.cacheRoot().appendingPathComponent(PopopxChannelsStore.safeName(videoId))
    }

    // MARK: - Mirror server

    func testMirrorServerServesCachedShardsAndRejectsOthers() async throws {
        let videoId = "loop-\(UUID().uuidString.prefix(8))"
        defer { try? FileManager.default.removeItem(at: cacheDirectory(for: videoId)) }
        let fixture = try makeLoopFixture(videoId: videoId, shardCount: 2)
        for index in fixture.shards.indices {
            XCTAssertTrue(PopopxChannelsStore.writeCachedShard(
                videoId: videoId, shard: fixture.shards[index], ciphertext: fixture.ciphertexts[index]
            ))
        }

        let served = expectation(description: "two cached shards served")
        served.expectedFulfillmentCount = 2
        let counter = ServedCounter()
        let server = PopopxChannelMirrorServer(videos: [fixture.video]) { bytes in
            counter.add(bytes)
            served.fulfill()
        }
        let port = try await server.start()
        defer { server.stop() }
        XCTAssertEqual(server.port, port)

        let base = "http://127.0.0.1:\(port)/shards/\(videoId)"
        let first = try await fetch(try XCTUnwrap(URL(string: "\(base)/0")))
        XCTAssertEqual(first.status, 200)
        XCTAssertEqual(first.data, fixture.ciphertexts[0])
        XCTAssertEqual(first.response?.value(forHTTPHeaderField: "Content-Type"), "application/octet-stream")

        let second = try await fetch(try XCTUnwrap(URL(string: "\(base)/1?g=ignored")))
        XCTAssertEqual(second.status, 200)
        XCTAssertEqual(second.data, fixture.ciphertexts[1])

        await fulfillment(of: [served], timeout: 5)
        XCTAssertEqual(counter.count, 2)
        XCTAssertEqual(
            counter.total,
            Int64(fixture.ciphertexts[0].count + fixture.ciphertexts[1].count)
        )

        let unknownVideo = try await fetch(try XCTUnwrap(
            URL(string: "http://127.0.0.1:\(port)/shards/other-\(videoId)/0")
        ))
        XCTAssertEqual(unknownVideo.status, 404)
        let unknownIndex = try await fetch(try XCTUnwrap(URL(string: "\(base)/7")))
        XCTAssertEqual(unknownIndex.status, 404)
        let wrongPath = try await fetch(try XCTUnwrap(
            URL(string: "http://127.0.0.1:\(port)/videos/\(videoId)/0")
        ))
        XCTAssertEqual(wrongPath.status, 404)
        let shortPath = try await fetch(try XCTUnwrap(URL(string: base)))
        XCTAssertEqual(shortPath.status, 404)
        let post = try await fetch(try XCTUnwrap(URL(string: "\(base)/0")), method: "POST")
        XCTAssertEqual(post.status, 400)

        // Catalogued but not yet cached → 404.
        let shardOnePath = PopopxChannelsStore.shardFileURL(videoId: videoId, shard: fixture.shards[1])
        try FileManager.default.removeItem(at: shardOnePath)
        let uncached = try await fetch(try XCTUnwrap(URL(string: "\(base)/1")))
        XCTAssertEqual(uncached.status, 404)

        // Cached file with the wrong byte length → 404.
        let shardZeroPath = PopopxChannelsStore.shardFileURL(videoId: videoId, shard: fixture.shards[0])
        try Data("short".utf8).write(to: shardZeroPath)
        let wrongSize = try await fetch(try XCTUnwrap(URL(string: "\(base)/0")))
        XCTAssertEqual(wrongSize.status, 404)
    }

    // MARK: - Fetch + pipeline over loopback

    func testFetchAndPipelineEndToEndOverLoopback() async throws {
        let videoId = "e2e-\(UUID().uuidString.prefix(8))"
        defer { try? FileManager.default.removeItem(at: cacheDirectory(for: videoId)) }
        let catalog = try makeLoopFixture(videoId: videoId, shardCount: 1)
        let server = PopopxChannelMirrorServer(videos: [catalog.video])
        let port = try await server.start()
        defer { server.stop() }

        let baseURL = "http://127.0.0.1:\(port)"
        let final = try makeLoopFixture(videoId: videoId, shardCount: 1, baseURL: baseURL)
        XCTAssertEqual(final.shards[0].url, "\(baseURL)/shards/\(videoId)/0")
        XCTAssertEqual(catalog.ciphertexts[0], final.ciphertexts[0])
        XCTAssertTrue(PopopxChannelsStore.writeCachedShard(
            videoId: videoId, shard: final.shards[0], ciphertext: final.ciphertexts[0]
        ))

        let shardURL = try XCTUnwrap(URL(string: final.shards[0].url))
        let fetched = await PopopxShardFetch.fetch(
            url: shardURL, maximumBytes: final.shards[0].bytes
        )
        XCTAssertEqual(fetched, final.ciphertexts[0])
        let capped = await PopopxShardFetch.fetch(
            url: shardURL, maximumBytes: final.shards[0].bytes - 1
        )
        XCTAssertNil(capped)
        let missing = await PopopxShardFetch.fetch(
            url: try XCTUnwrap(URL(string: "\(baseURL)/shards/\(videoId)/9")), maximumBytes: 1_024
        )
        XCTAssertNil(missing)
        let ftpFetch = await PopopxShardFetch.fetch(
            url: try XCTUnwrap(URL(string: "ftp://127.0.0.1/\(videoId)/0")), maximumBytes: 1_024
        )
        XCTAssertNil(ftpFetch)
        let fileFetch = await PopopxShardFetch.fetch(
            url: URL(fileURLWithPath: "/tmp/\(videoId)"), maximumBytes: 1_024
        )
        XCTAssertNil(fileFetch)
        let zeroCapFetch = await PopopxShardFetch.fetch(url: shardURL, maximumBytes: 0)
        XCTAssertNil(zeroCapFetch)

        let verdict = await PopopxShardPipeline.fetchAndOpen(
            video: final.video, shard: final.shards[0], nodeKey: final.nodeKey
        )
        XCTAssertEqual(verdict, .opened(final.plaintexts[0]))
    }

    // MARK: - Cache layout and shard plan

    func testCacheLayoutAndShardPlan() throws {
        let videoId = "cache-\(UUID().uuidString.prefix(8))"
        defer { try? FileManager.default.removeItem(at: cacheDirectory(for: videoId)) }
        let fixture = try makeLoopFixture(videoId: videoId, shardCount: 2)

        for index in fixture.shards.indices {
            XCTAssertTrue(PopopxChannelsStore.writeCachedShard(
                videoId: videoId, shard: fixture.shards[index], ciphertext: fixture.ciphertexts[index]
            ))
            XCTAssertEqual(
                PopopxChannelsStore.readCachedShard(videoId: videoId, shard: fixture.shards[index]),
                fixture.ciphertexts[index]
            )
        }
        XCTAssertFalse(PopopxChannelsStore.writeCachedShard(
            videoId: videoId, shard: fixture.shards[0], ciphertext: Data()
        ))
        XCTAssertFalse(PopopxChannelsStore.writeCachedShard(
            videoId: videoId, shard: fixture.shards[0],
            ciphertext: Data(fixture.ciphertexts[0].dropLast())
        ))
        XCTAssertEqual(
            PopopxChannelsStore.readCachedShard(videoId: videoId, shard: fixture.shards[0]),
            fixture.ciphertexts[0],
            "rejected writes must not corrupt the cached bytes"
        )

        let url = PopopxChannelsStore.shardFileURL(videoId: videoId, shard: fixture.shards[0])
        XCTAssertEqual(url.lastPathComponent, "0-\(fixture.shards[0].sha256.prefix(16)).bin")
        XCTAssertEqual(url.deletingLastPathComponent().lastPathComponent, PopopxChannelsStore.safeName(videoId))
        XCTAssertEqual(PopopxChannelsStore.safeName("a/b c:d"), "a_b_c_d")
        XCTAssertEqual(PopopxChannelsStore.safeName("video_1-ok"), "video_1-ok")

        let files = PopopxChannelsStore.cachedShardFiles().filter { $0.videoId == videoId }
        XCTAssertEqual(files.map(\.index).sorted(), [0, 1])
        XCTAssertEqual(Set(files.map(\.bytes)), Set(fixture.ciphertexts.map { Int64($0.count) }))

        let missingShard = PopopxChannelShard(
            index: 0, url: fixture.shards[0].url, bytes: fixture.shards[0].bytes,
            iv: fixture.shards[0].iv, sha256: String(repeating: "f", count: 64),
            signature: fixture.shards[0].signature
        )
        XCTAssertNil(PopopxChannelsStore.readCachedShard(videoId: videoId, shard: missingShard))

        let plan = PopopxChannelShardPlan(video: fixture.video)
        let firstLength = Int64(fixture.ciphertexts[0].count - 16)
        let secondLength = Int64(fixture.ciphertexts[1].count - 16)
        XCTAssertEqual(plan.totalLength, firstLength + secondLength)
        XCTAssertEqual(plan.pieces.count, 2)
        XCTAssertEqual(plan.pieces[0].plaintextOffset, 0)
        XCTAssertEqual(plan.pieces[0].plaintextLength, firstLength)
        XCTAssertEqual(plan.pieces[1].plaintextOffset, firstLength)
        XCTAssertEqual(plan.pieces[1].plaintextLength, secondLength)
        XCTAssertEqual(plan.piece(at: 0)?.index, 0)
        XCTAssertEqual(plan.piece(at: firstLength - 1)?.index, 0)
        XCTAssertEqual(plan.piece(at: firstLength)?.index, 1)
        XCTAssertEqual(plan.piece(at: plan.totalLength - 1)?.index, 1)
        XCTAssertNil(plan.piece(at: plan.totalLength))
        XCTAssertNil(plan.piece(at: -1))

        let tinyShard = PopopxChannelShard(
            index: 0, url: fixture.shards[0].url, bytes: 10, iv: fixture.shards[0].iv,
            sha256: fixture.shards[0].sha256, signature: fixture.shards[0].signature
        )
        let tinyVideo = PopopxChannelVideo(
            id: videoId, title: "Tiny", creator: "Alice", timestamp: "2026-12-14T00:00:00Z",
            durationSeconds: 0, contentKey: "", shards: [tinyShard],
            sha256: String(repeating: "b", count: 64), signature: "c2ln"
        )
        let tinyPlan = PopopxChannelShardPlan(video: tinyVideo)
        XCTAssertEqual(tinyPlan.totalLength, 0)
        XCTAssertEqual(tinyPlan.pieces[0].plaintextLength, 0)
        XCTAssertNil(tinyPlan.piece(at: 0))

        try FileManager.default.removeItem(at: cacheDirectory(for: videoId))
        XCTAssertTrue(
            PopopxChannelsStore.cachedShardFiles().filter { $0.videoId == videoId }.isEmpty
        )
    }
}
