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
        let scope: PopopxChannelMirrorScope
        let headers: [String: String]
    }

    private func makeLoopFixture(
        videoId: String,
        shardCount: Int,
        baseURL: String? = nil,
        channelId: String = "node-loop",
        memberId: String = "member-1"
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
        let scope = PopopxChannelMirrorScope(
            channelId: channelId, channelPublicKey: nodeKey.publicKey.rawRepresentation
        )
        let memberBody = try XCTUnwrap(
            PopopxChannelsPrivacy.canonicalMemberBody(channelId: channelId, memberId: memberId)
        )
        let memberSignature = b64(try nodeKey.signature(for: memberBody))
        let headers = [
            PopopxChannelsPrivacy.channelHeader: channelId,
            PopopxChannelsPrivacy.memberHeader: memberId,
            PopopxChannelsPrivacy.memberSignatureHeader: memberSignature,
        ]
        return LoopFixture(
            video: video, shards: shards, ciphertexts: ciphertexts, plaintexts: plaintexts,
            nodeKey: nodeKey.publicKey.rawRepresentation, scope: scope, headers: headers
        )
    }

    private func fetch(
        _ url: URL,
        method: String = "GET",
        headers: [String: String] = [:]
    ) async throws -> (data: Data, status: Int, response: HTTPURLResponse?) {
        var request = URLRequest(url: url)
        request.httpMethod = method
        for (name, value) in headers {
            request.setValue(value, forHTTPHeaderField: name)
        }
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
        let server = PopopxChannelMirrorServer(
            videos: [fixture.video], scope: fixture.scope
        ) { bytes in
            counter.add(bytes)
            served.fulfill()
        }
        let port = try await server.start()
        defer { server.stop() }
        XCTAssertEqual(server.port, port)
        XCTAssertFalse(server.exposeOnLocalNetwork)

        let base = "http://127.0.0.1:\(port)/shards/\(videoId)"
        let unauthorized = try await fetch(try XCTUnwrap(URL(string: "\(base)/0")))
        XCTAssertEqual(unauthorized.status, 403)
        var wrongChannel = fixture.headers
        wrongChannel[PopopxChannelsPrivacy.channelHeader] = "other-channel"
        let crossChannel = try await fetch(try XCTUnwrap(URL(string: "\(base)/0")), headers: wrongChannel)
        XCTAssertEqual(crossChannel.status, 403)
        var wrongMember = fixture.headers
        wrongMember[PopopxChannelsPrivacy.memberHeader] = "member-999"
        let foreignMember = try await fetch(try XCTUnwrap(URL(string: "\(base)/0")), headers: wrongMember)
        XCTAssertEqual(foreignMember.status, 403)
        var badSignature = fixture.headers
        let originalSignature = badSignature[PopopxChannelsPrivacy.memberSignatureHeader] ?? ""
        badSignature[PopopxChannelsPrivacy.memberSignatureHeader] =
            String(originalSignature.first == "A" ? "B" : "A") + String(originalSignature.dropFirst())
        let tampered = try await fetch(try XCTUnwrap(URL(string: "\(base)/0")), headers: badSignature)
        XCTAssertEqual(tampered.status, 403)

        let first = try await fetch(try XCTUnwrap(URL(string: "\(base)/0")), headers: fixture.headers)
        XCTAssertEqual(first.status, 200)
        XCTAssertEqual(first.data, fixture.ciphertexts[0])
        XCTAssertEqual(first.response?.value(forHTTPHeaderField: "Content-Type"), "application/octet-stream")

        let second = try await fetch(
            try XCTUnwrap(URL(string: "\(base)/1?g=ignored")), headers: fixture.headers
        )
        XCTAssertEqual(second.status, 200)
        XCTAssertEqual(second.data, fixture.ciphertexts[1])

        await fulfillment(of: [served], timeout: 5)
        XCTAssertEqual(counter.count, 2)
        XCTAssertEqual(
            counter.total,
            Int64(fixture.ciphertexts[0].count + fixture.ciphertexts[1].count)
        )

        let unknownVideo = try await fetch(
            try XCTUnwrap(URL(string: "http://127.0.0.1:\(port)/shards/other-\(videoId)/0")),
            headers: fixture.headers
        )
        XCTAssertEqual(unknownVideo.status, 404)
        let unknownIndex = try await fetch(
            try XCTUnwrap(URL(string: "\(base)/7")), headers: fixture.headers
        )
        XCTAssertEqual(unknownIndex.status, 404)
        let wrongPath = try await fetch(
            try XCTUnwrap(URL(string: "http://127.0.0.1:\(port)/videos/\(videoId)/0")),
            headers: fixture.headers
        )
        XCTAssertEqual(wrongPath.status, 404)
        let shortPath = try await fetch(try XCTUnwrap(URL(string: base)), headers: fixture.headers)
        XCTAssertEqual(shortPath.status, 404)
        let subscriptionList = try await fetch(
            try XCTUnwrap(URL(string: "http://127.0.0.1:\(port)/subscriptions")),
            headers: fixture.headers
        )
        XCTAssertEqual(subscriptionList.status, 404)
        let post = try await fetch(try XCTUnwrap(URL(string: "\(base)/0")), method: "POST")
        XCTAssertEqual(post.status, 400)

        // Catalogued but not yet cached → 404.
        let shardOnePath = PopopxChannelsStore.shardFileURL(videoId: videoId, shard: fixture.shards[1])
        try FileManager.default.removeItem(at: shardOnePath)
        let uncached = try await fetch(try XCTUnwrap(URL(string: "\(base)/1")), headers: fixture.headers)
        XCTAssertEqual(uncached.status, 404)

        // Cached file with the wrong byte length → 404.
        let shardZeroPath = PopopxChannelsStore.shardFileURL(videoId: videoId, shard: fixture.shards[0])
        try Data("short".utf8).write(to: shardZeroPath)
        let wrongSize = try await fetch(try XCTUnwrap(URL(string: "\(base)/0")), headers: fixture.headers)
        XCTAssertEqual(wrongSize.status, 404)
    }

    // MARK: - Fetch + pipeline over loopback

    func testFetchAndPipelineEndToEndOverLoopback() async throws {
        let videoId = "e2e-\(UUID().uuidString.prefix(8))"
        defer { try? FileManager.default.removeItem(at: cacheDirectory(for: videoId)) }
        let catalog = try makeLoopFixture(videoId: videoId, shardCount: 1)
        let server = PopopxChannelMirrorServer(videos: [catalog.video], scope: catalog.scope)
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
        let unauthorizedFetch = await PopopxShardFetch.fetch(
            url: shardURL, maximumBytes: final.shards[0].bytes
        )
        XCTAssertNil(unauthorizedFetch)
        let fetched = await PopopxShardFetch.fetch(
            url: shardURL, maximumBytes: final.shards[0].bytes, headers: catalog.headers
        )
        XCTAssertEqual(fetched, final.ciphertexts[0])
        let capped = await PopopxShardFetch.fetch(
            url: shardURL, maximumBytes: final.shards[0].bytes - 1, headers: catalog.headers
        )
        XCTAssertNil(capped)
        let missing = await PopopxShardFetch.fetch(
            url: try XCTUnwrap(URL(string: "\(baseURL)/shards/\(videoId)/9")),
            maximumBytes: 1_024, headers: catalog.headers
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
        let zeroCapFetch = await PopopxShardFetch.fetch(
            url: shardURL, maximumBytes: 0, headers: catalog.headers
        )
        XCTAssertNil(zeroCapFetch)

        let verdict = await PopopxShardPipeline.fetchAndOpen(
            video: final.video, shard: final.shards[0], nodeKey: final.nodeKey,
            headers: catalog.headers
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

    // MARK: - Privacy policy and scope

    func testTransferPathPolicyIsRelayFirstAndScopeBound() {
        let channel = "node-privacy"
        let followed = PopopxChannelPeer(
            authenticated: true, channelId: channel, memberId: "member-1", followsChannel: true
        )
        XCTAssertEqual(
            PopopxChannelsPrivacy.transferPath(
                requestingChannelId: channel, peer: followed,
                allowPublicDirectAcceleration: false, onWiFi: true
            ),
            .allowed(.encryptedRelay)
        )
        XCTAssertEqual(
            PopopxChannelsPrivacy.transferPath(
                requestingChannelId: channel, peer: followed,
                allowPublicDirectAcceleration: true, onWiFi: false
            ),
            .allowed(.publicDirect)
        )

        let cabin = PopopxChannelPeer(
            authenticated: true, channelId: channel, memberId: "member-2",
            followsChannel: true, sameLocalWiFiCabin: true
        )
        XCTAssertEqual(
            PopopxChannelsPrivacy.transferPath(
                requestingChannelId: channel, peer: cabin,
                allowPublicDirectAcceleration: false, onWiFi: true
            ),
            .allowed(.localWiFiCabin)
        )
        XCTAssertEqual(
            PopopxChannelsPrivacy.transferPath(
                requestingChannelId: channel, peer: cabin,
                allowPublicDirectAcceleration: true, onWiFi: true
            ),
            .allowed(.localWiFiCabin)
        )
        XCTAssertEqual(
            PopopxChannelsPrivacy.transferPath(
                requestingChannelId: channel, peer: cabin,
                allowPublicDirectAcceleration: false, onWiFi: false
            ),
            .allowed(.encryptedRelay),
            "Cabin peers without Wi-Fi still fall back to the encrypted relay"
        )
        XCTAssertEqual(
            PopopxChannelsPrivacy.transferPath(
                requestingChannelId: channel, peer: cabin,
                allowPublicDirectAcceleration: true, onWiFi: false
            ),
            .allowed(.publicDirect)
        )

        let unauthenticated = PopopxChannelPeer(
            authenticated: false, channelId: channel, followsChannel: true, sameLocalWiFiCabin: true
        )
        XCTAssertEqual(
            PopopxChannelsPrivacy.transferPath(
                requestingChannelId: channel, peer: unauthenticated,
                allowPublicDirectAcceleration: true, onWiFi: true
            ),
            .refused(.unauthenticatedPeer)
        )
        let crossChannel = PopopxChannelPeer(
            authenticated: true, channelId: "different-channel", followsChannel: true,
            sameLocalWiFiCabin: true
        )
        XCTAssertEqual(
            PopopxChannelsPrivacy.transferPath(
                requestingChannelId: channel, peer: crossChannel,
                allowPublicDirectAcceleration: true, onWiFi: true
            ),
            .refused(.crossChannel)
        )
        let notFollowing = PopopxChannelPeer(
            authenticated: true, channelId: channel, followsChannel: false, sameLocalWiFiCabin: true
        )
        XCTAssertEqual(
            PopopxChannelsPrivacy.transferPath(
                requestingChannelId: channel, peer: notFollowing,
                allowPublicDirectAcceleration: true, onWiFi: true
            ),
            .refused(.notFollowedMember)
        )
        XCTAssertEqual(
            Set(PopopxChannelTransferPath.allCases),
            [.encryptedRelay, .localWiFiCabin, .publicDirect],
            "there is no DHT transfer path"
        )
    }

    func testDirectFetchAndListenerPolicy() throws {
        let loopback = try XCTUnwrap(URL(string: "http://127.0.0.1:8080/shards/a/0"))
        XCTAssertTrue(PopopxChannelsPrivacy.mayFetchDirectly(
            url: loopback, allowPublicDirectAcceleration: false,
            onWiFi: false, sameLocalWiFiCabin: false
        ))
        XCTAssertTrue(PopopxChannelsPrivacy.mayFetchDirectly(
            url: try XCTUnwrap(URL(string: "http://localhost:8080/x")),
            allowPublicDirectAcceleration: false, onWiFi: false, sameLocalWiFiCabin: false
        ))
        XCTAssertTrue(PopopxChannelsPrivacy.mayFetchDirectly(
            url: try XCTUnwrap(URL(string: "http://[::1]:8080/x")),
            allowPublicDirectAcceleration: false, onWiFi: false, sameLocalWiFiCabin: false
        ))

        let lan = try XCTUnwrap(URL(string: "http://192.168.1.20:8080/shards/a/0"))
        XCTAssertFalse(PopopxChannelsPrivacy.mayFetchDirectly(
            url: lan, allowPublicDirectAcceleration: false, onWiFi: true, sameLocalWiFiCabin: false
        ))
        XCTAssertFalse(PopopxChannelsPrivacy.mayFetchDirectly(
            url: lan, allowPublicDirectAcceleration: false, onWiFi: false, sameLocalWiFiCabin: true
        ))
        XCTAssertTrue(PopopxChannelsPrivacy.mayFetchDirectly(
            url: lan, allowPublicDirectAcceleration: false, onWiFi: true, sameLocalWiFiCabin: true
        ))
        XCTAssertTrue(PopopxChannelsPrivacy.mayFetchDirectly(
            url: lan, allowPublicDirectAcceleration: true, onWiFi: false, sameLocalWiFiCabin: false
        ))

        let publicURL = try XCTUnwrap(URL(string: "https://mirror.example.org/shards/a/0"))
        XCTAssertFalse(PopopxChannelsPrivacy.mayFetchDirectly(
            url: publicURL, allowPublicDirectAcceleration: false, onWiFi: true, sameLocalWiFiCabin: true
        ))
        XCTAssertTrue(PopopxChannelsPrivacy.mayFetchDirectly(
            url: publicURL, allowPublicDirectAcceleration: true, onWiFi: false, sameLocalWiFiCabin: false
        ))
        XCTAssertTrue(PopopxChannelsPrivacy.isLoopbackHost("127.0.0.1"))
        XCTAssertTrue(PopopxChannelsPrivacy.isLoopbackHost("127.255.255.254"))
        XCTAssertFalse(PopopxChannelsPrivacy.isLoopbackHost("127.evil.example"))
        XCTAssertFalse(PopopxChannelsPrivacy.isLoopbackHost("127.0.0.1.evil.example"))
        XCTAssertFalse(PopopxChannelsPrivacy.isLoopbackHost("127.0.0.256"))
        XCTAssertFalse(PopopxChannelsPrivacy.mayFetchDirectly(
            url: try XCTUnwrap(URL(string: "http://127.evil.example/shards/a/0")),
            allowPublicDirectAcceleration: false, onWiFi: true, sameLocalWiFiCabin: true
        ))
        XCTAssertFalse(PopopxChannelsPrivacy.mayFetchDirectly(
            url: try XCTUnwrap(URL(string: "ftp://127.0.0.1/a")),
            allowPublicDirectAcceleration: true, onWiFi: true, sameLocalWiFiCabin: true
        ))
        XCTAssertFalse(PopopxChannelsPrivacy.mayFetchDirectly(
            url: URL(fileURLWithPath: "/tmp/a"),
            allowPublicDirectAcceleration: true, onWiFi: true, sameLocalWiFiCabin: true
        ))

        XCTAssertTrue(PopopxChannelsPrivacy.isPrivateLocalHost("10.1.2.3"))
        XCTAssertTrue(PopopxChannelsPrivacy.isPrivateLocalHost("172.16.0.1"))
        XCTAssertFalse(PopopxChannelsPrivacy.isPrivateLocalHost("172.15.0.1"))
        XCTAssertTrue(PopopxChannelsPrivacy.isPrivateLocalHost("192.168.1.1"))
        XCTAssertTrue(PopopxChannelsPrivacy.isPrivateLocalHost("169.254.1.1"))
        XCTAssertTrue(PopopxChannelsPrivacy.isPrivateLocalHost("printer.local"))
        XCTAssertTrue(PopopxChannelsPrivacy.isPrivateLocalHost("fd00::1"))
        XCTAssertTrue(PopopxChannelsPrivacy.isPrivateLocalHost("fe80::1"))
        XCTAssertFalse(PopopxChannelsPrivacy.isPrivateLocalHost("8.8.8.8"))

        XCTAssertFalse(PopopxChannelsPrivacy.mayListenOnLocalNetwork(
            allowPublicDirectAcceleration: false, sameLocalWiFiCabinNearby: false
        ))
        XCTAssertTrue(PopopxChannelsPrivacy.mayListenOnLocalNetwork(
            allowPublicDirectAcceleration: true, sameLocalWiFiCabinNearby: false
        ))
        XCTAssertTrue(PopopxChannelsPrivacy.mayListenOnLocalNetwork(
            allowPublicDirectAcceleration: false, sameLocalWiFiCabinNearby: true
        ))
    }

    func testMirrorScopeMemberCredentials() throws {
        let signingKey = Curve25519.Signing.PrivateKey()
        let otherKey = Curve25519.Signing.PrivateKey()
        let channelId = "node-scope"
        let memberId = "member-42"
        let scope = PopopxChannelMirrorScope(
            channelId: channelId, channelPublicKey: signingKey.publicKey.rawRepresentation
        )
        let body = try XCTUnwrap(
            PopopxChannelsPrivacy.canonicalMemberBody(channelId: channelId, memberId: memberId)
        )
        XCTAssertEqual(
            String(data: body, encoding: .utf8),
            "ppx-channel-member-v1\nchannel=node-scope\nmember=member-42"
        )
        XCTAssertNil(PopopxChannelsPrivacy.canonicalMemberBody(
            channelId: "bad id", memberId: memberId
        ))
        XCTAssertNil(PopopxChannelsPrivacy.canonicalMemberBody(
            channelId: channelId, memberId: "bad\nmember"
        ))
        let signature = b64(try signingKey.signature(for: body))
        XCTAssertTrue(scope.authorizes(channelId: channelId, memberId: memberId, signature: signature))
        XCTAssertFalse(scope.authorizes(channelId: "other", memberId: memberId, signature: signature))
        XCTAssertFalse(scope.authorizes(channelId: channelId, memberId: "member-43", signature: signature))
        XCTAssertFalse(scope.authorizes(channelId: channelId, memberId: "", signature: signature))
        XCTAssertFalse(scope.authorizes(channelId: channelId, memberId: "member 43", signature: signature))
        XCTAssertFalse(scope.authorizes(channelId: channelId, memberId: memberId, signature: ""))
        let otherSignature = b64(try otherKey.signature(for: body))
        XCTAssertFalse(scope.authorizes(
            channelId: channelId, memberId: memberId, signature: otherSignature
        ))
        let tamperedSignature = String(signature.first == "A" ? "B" : "A") + String(signature.dropFirst())
        XCTAssertFalse(scope.authorizes(
            channelId: channelId, memberId: memberId, signature: tamperedSignature
        ))

        let narrow = PopopxChannelMirrorScope(
            channelId: channelId, channelPublicKey: signingKey.publicKey.rawRepresentation,
            allowedMemberIds: [memberId]
        )
        XCTAssertTrue(narrow.authorizes(channelId: channelId, memberId: memberId, signature: signature))
        let blocked = PopopxChannelMirrorScope(
            channelId: channelId, channelPublicKey: signingKey.publicKey.rawRepresentation,
            allowedMemberIds: ["someone-else"]
        )
        XCTAssertFalse(blocked.authorizes(channelId: channelId, memberId: memberId, signature: signature))
    }

    // MARK: - Cache TTL + LRU

    func testCacheTTLAndLRUPruneCiphertextOnly() throws {
        let videoId = "privacy-\(UUID().uuidString.prefix(8))"
        let expiredId = "expired-\(UUID().uuidString.prefix(8))"
        defer {
            try? FileManager.default.removeItem(at: cacheDirectory(for: videoId))
            try? FileManager.default.removeItem(at: cacheDirectory(for: expiredId))
            PopopxChannelsStore.pruneCache()
        }
        let fixture = try makeLoopFixture(videoId: videoId, shardCount: 3)
        let base = PopopxChannelsStore.nowMs()
        for index in fixture.shards.indices {
            XCTAssertNotEqual(fixture.ciphertexts[index], fixture.plaintexts[index])
            XCTAssertTrue(PopopxChannelsStore.writeCachedShard(
                videoId: videoId, shard: fixture.shards[index],
                ciphertext: fixture.ciphertexts[index],
                nowMs: base + Int64((index + 1) * 1_000)
            ))
        }
        let listed = PopopxChannelsStore.cachedShardFiles().filter { $0.videoId == videoId }
        XCTAssertEqual(listed.count, 3)
        for item in listed {
            let cached = try Data(contentsOf: item.url)
            XCTAssertTrue(fixture.ciphertexts.contains(cached))
            XCTAssertFalse(fixture.plaintexts.contains(cached))
        }

        let sizes = fixture.ciphertexts.map { Int64($0.count) }
        let touchedAt = base + 10_000
        XCTAssertEqual(
            PopopxChannelsStore.readCachedShard(
                videoId: videoId, shard: fixture.shards[0],
                nowMs: touchedAt, ttlMs: 1_000_000
            ),
            fixture.ciphertexts[0]
        )
        PopopxChannelsStore.pruneCache(
            nowMs: touchedAt, ttlMs: 1_000_000,
            maximumBytes: sizes[0] + sizes[2], maximumEntries: 512
        )
        XCTAssertFalse(FileManager.default.fileExists(
            atPath: PopopxChannelsStore.shardFileURL(videoId: videoId, shard: fixture.shards[1]).path
        ))
        XCTAssertNil(PopopxChannelsStore.readCachedShard(
            videoId: videoId, shard: fixture.shards[1], nowMs: touchedAt, ttlMs: 1_000_000
        ))
        XCTAssertNotNil(PopopxChannelsStore.readCachedShard(
            videoId: videoId, shard: fixture.shards[0], nowMs: touchedAt, ttlMs: 1_000_000
        ))
        XCTAssertNotNil(PopopxChannelsStore.readCachedShard(
            videoId: videoId, shard: fixture.shards[2], nowMs: touchedAt, ttlMs: 1_000_000
        ))

        PopopxChannelsStore.pruneCache(
            nowMs: touchedAt, ttlMs: 5_000, maximumBytes: 64 * 1024 * 1024,
            maximumEntries: 512
        )
        XCTAssertFalse(FileManager.default.fileExists(
            atPath: PopopxChannelsStore.shardFileURL(videoId: videoId, shard: fixture.shards[2]).path
        ))
        XCTAssertTrue(PopopxChannelsStore.cachedShardFiles().filter { $0.videoId == videoId }.isEmpty)

        let expiredFixture = try makeLoopFixture(videoId: expiredId, shardCount: 1)
        XCTAssertTrue(PopopxChannelsStore.writeCachedShard(
            videoId: expiredId, shard: expiredFixture.shards[0],
            ciphertext: expiredFixture.ciphertexts[0], nowMs: base
        ))
        XCTAssertNotNil(PopopxChannelsStore.readCachedShard(
            videoId: expiredId, shard: expiredFixture.shards[0], nowMs: base
        ))
        XCTAssertNil(PopopxChannelsStore.readCachedShard(
            videoId: expiredId, shard: expiredFixture.shards[0],
            nowMs: base + PopopxChannelsStore.cacheTTLMs + 1
        ))
        XCTAssertFalse(FileManager.default.fileExists(
            atPath: PopopxChannelsStore.shardFileURL(
                videoId: expiredId, shard: expiredFixture.shards[0]
            ).path
        ))
    }

    func testStoreDirectAccelerationSettingRoundTrips() async {
        await MainActor.run {
            let store = PopopxChannelsStore.shared
            store.loadIfNeeded()
            let original = store.allowPublicDirectAcceleration
            defer { store.setAllowPublicDirectAcceleration(original) }
            store.setAllowPublicDirectAcceleration(false)
            XCTAssertFalse(store.allowPublicDirectAcceleration)
            store.setAllowPublicDirectAcceleration(true)
            XCTAssertTrue(store.allowPublicDirectAcceleration)
        }
    }
}
