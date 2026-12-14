import CryptoKit
import XCTest
@testable import POPOPX
@testable import POPOPXChat

/// Serves and consumes the mirror wire over a real loopback socket (NWListener on 127.0.0.1):
/// the exact path `PopopxChannelSources.fragmentURL` builds must be accepted by
/// `PopopxChannelMirrorServer`, a creator-signed grant must open it, everything else must not,
/// and the spool must assemble the served fragments into byte-exact plaintext.
///
/// Honest scope note: in the test process both halves share the app container, so the spool's
/// cache lookup (same `cipherURL` the server serves from) short-circuits the HTTP leg. The
/// socket behaviour itself is covered by the mirror tests above; the spool tests cover the
/// disk side (assembly, resume from a fragment boundary, phase reporting).
final class PopopxChannelsLoopbackTests: XCTestCase {
    private var server: PopopxChannelMirrorServer!
    private var identity: Curve25519.Signing.PrivateKey!
    private var channelId = ""
    private var fixture: PopopxChannelsTestFixtures.VideoFixture!
    private var manifest: PopopxChannelsManifest!
    private var port: UInt16 = 0
    private var base: URL!

    override func setUpWithError() throws {
        identity = Curve25519.Signing.PrivateKey()
        channelId = "chan-loop-\(UUID().uuidString.prefix(8))"
        fixture = try PopopxChannelsTestFixtures.video(channelId: channelId)
        manifest = try PopopxChannelsTestFixtures.signedManifest(
            identity: identity, channelId: channelId, videos: [fixture.video],
            paid: true, priceCredits: 5, mirrors: []
        )
        server = PopopxChannelMirrorServer()
        server.update(manifest: manifest)
        port = try XCTUnwrap(server.start(), "mirror server did not bind a loopback port")
        base = try XCTUnwrap(URL(string: "http://127.0.0.1:\(port)"))
    }

    override func tearDownWithError() throws {
        server?.stop()
        if let fixture {
            let directory = PopopxChannelsStore.videoDirectory(
                channelId: channelId, videoId: fixture.video.videoId
            )
            try? FileManager.default.removeItem(at: directory)
        }
    }

    // MARK: - Helpers

    private func nowMs() -> Int64 { Int64(Date().timeIntervalSince1970 * 1_000) }

    private func grant(kind: String = "unlock", unlockSeconds: Int = 3_600,
                       issuedAtMs: Int64? = nil, expiresAtMs: Int64? = nil) -> PopopxChannelsGrant {
        let now = issuedAtMs ?? nowMs()
        return PopopxChannelsTestFixtures.signedGrant(
            identity: identity, channelId: channelId, kind: kind, badgeLabel: kind == "badge" ? "Fan" : "",
            unlockSeconds: unlockSeconds, issuedAtMs: now,
            expiresAtMs: expiresAtMs ?? now + 3_600_000
        )
    }

    private func grantToken(_ grant: PopopxChannelsGrant) throws -> String {
        try JSONEncoder().encode(grant).popopxBase64URL
    }

    private func fetch(_ url: URL) async throws -> (Data, Int) {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForRequest = 10
        configuration.timeoutIntervalForResource = 20
        configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel() }
        let (data, response) = try await session.data(from: url)
        return (data, (response as? HTTPURLResponse)?.statusCode ?? -1)
    }

    private func writeCipher(_ data: Data, index: Int) throws {
        let url = PopopxChannelsStore.cipherURL(
            channelId: channelId, videoId: fixture.video.videoId, index: index
        )
        try FileManager.default.createDirectory(
            at: url.deletingLastPathComponent(), withIntermediateDirectories: true
        )
        try data.write(to: url, options: [.atomic])
    }

    private func fragmentURL(index: Int, grantToken: String?) -> URL? {
        PopopxChannelSources.fragmentURL(
            base: base, channelId: channelId, videoId: fixture.video.videoId,
            index: index, grantToken: grantToken
        )
    }

    // MARK: - Authorised serving

    func testMirrorServesCachedCiphertextWithGrant() async throws {
        let sealed = fixture.sealed[0]
        try writeCipher(sealed, index: 0)
        let url = try XCTUnwrap(fragmentURL(index: 0, grantToken: try grantToken(grant())))

        let (data, status) = try await fetch(url)
        XCTAssertEqual(status, 200)
        XCTAssertEqual(data, sealed, "the served payload is the cached ciphertext, byte for byte")

        let snapshot = server.snapshot()
        XCTAssertEqual(snapshot.fragmentsServed, 1)
        XCTAssertEqual(snapshot.bytesServed, Int64(sealed.count))
        XCTAssertEqual(snapshot.port, port)
    }

    // MARK: - Refusals

    func testMirrorRefusesRequestsWithoutGrant() async throws {
        try writeCipher(fixture.sealed[0], index: 0)

        let withoutGrant = try XCTUnwrap(fragmentURL(index: 0, grantToken: nil))
        let (_, missingStatus) = try await fetch(withoutGrant)
        XCTAssertEqual(missingStatus, 400, "a request with no ?g= at all is malformed, not forbidden")

        let garbage = try XCTUnwrap(fragmentURL(index: 0, grantToken: "%%%not-base64%%%"))
        let (_, garbageStatus) = try await fetch(garbage)
        XCTAssertEqual(garbageStatus, 403)

        XCTAssertEqual(server.snapshot().fragmentsServed, 0, "refusals must not count as served")
    }

    func testMirrorRefusesInvalidGrants() async throws {
        try writeCipher(fixture.sealed[0], index: 0)

        var forged = grant()
        forged.signature = try PopopxChannelsTestFixtures.randomBytes(64).popopxBase64URL
        let forgedURL = try XCTUnwrap(fragmentURL(index: 0, grantToken: try grantToken(forged)))
        let (_, forgedStatus) = try await fetch(forgedURL)
        XCTAssertEqual(forgedStatus, 403, "a grant with a broken signature must not serve")

        let expired = grant(expiresAtMs: nowMs() - 1_000)
        let expiredURL = try XCTUnwrap(fragmentURL(index: 0, grantToken: try grantToken(expired)))
        let (_, expiredStatus) = try await fetch(expiredURL)
        XCTAssertEqual(expiredStatus, 403, "an expired unlock must not serve")

        let badge = grant(kind: "badge", unlockSeconds: 0)
        let badgeURL = try XCTUnwrap(fragmentURL(index: 0, grantToken: try grantToken(badge)))
        let (_, badgeStatus) = try await fetch(badgeURL)
        XCTAssertEqual(badgeStatus, 403, "a badge is not a playback grant")

        XCTAssertEqual(server.snapshot().fragmentsServed, 0)
    }

    func testMirrorAnswers404ForUncachedOrUnknownFragments() async throws {
        try writeCipher(fixture.sealed[0], index: 0)
        let token = try grantToken(grant())

        let uncached = try XCTUnwrap(fragmentURL(index: 1, grantToken: token))
        let (_, uncachedStatus) = try await fetch(uncached)
        XCTAssertEqual(uncachedStatus, 404)

        let unknownVideo = try XCTUnwrap(PopopxChannelSources.fragmentURL(
            base: base, channelId: channelId, videoId: "vid-unknown", index: 0, grantToken: token
        ))
        let (_, unknownStatus) = try await fetch(unknownVideo)
        XCTAssertEqual(unknownStatus, 404)
    }

    func testMirrorAnswers400ForWrongPath() async throws {
        let wrongPath = base.appendingPathComponent("totally/wrong")
        let (_, status) = try await fetch(wrongPath)
        XCTAssertEqual(status, 400)
        XCTAssertEqual(server.snapshot().fragmentsServed, 0)
    }

    // MARK: - Spool (disk side)

    @MainActor
    func testSpoolAssemblesPlaintextAndReportsReady() async throws {
        try writeCipher(fixture.sealed[0], index: 0)
        try writeCipher(fixture.sealed[1], index: 1)

        let spool = PopopxChannelSpool(
            channelId: channelId, video: fixture.video, key: fixture.key,
            sources: [base], grantToken: try grantToken(grant())
        )
        spool.start()
        let phase = await waitForTerminalPhase(spool)
        XCTAssertEqual(phase, .ready)
        XCTAssertEqual(spool.completedFragments, 2)
        XCTAssertEqual(spool.availablePlainBytes, fixture.video.plainBytes)

        let plainURL = PopopxChannelsStore.plainURL(
            channelId: channelId, videoId: fixture.video.videoId
        )
        let assembled = try Data(contentsOf: plainURL)
        XCTAssertEqual(assembled, fixture.plain[0] + fixture.plain[1])
        XCTAssertEqual(Int64(assembled.count), fixture.video.plainBytes)
    }

    @MainActor
    func testSpoolResumesFromPlaintextFragmentBoundary() async throws {
        try writeCipher(fixture.sealed[0], index: 0)
        try writeCipher(fixture.sealed[1], index: 1)

        let plainURL = PopopxChannelsStore.plainURL(
            channelId: channelId, videoId: fixture.video.videoId
        )
        try FileManager.default.createDirectory(
            at: plainURL.deletingLastPathComponent(), withIntermediateDirectories: true
        )
        try fixture.plain[0].write(to: plainURL)

        let spool = PopopxChannelSpool(
            channelId: channelId, video: fixture.video, key: fixture.key, sources: [base]
        )
        spool.start()
        let phase = await waitForTerminalPhase(spool)
        XCTAssertEqual(phase, .ready, "an interrupted download resumes instead of restarting")

        let assembled = try Data(contentsOf: plainURL)
        XCTAssertEqual(assembled, fixture.plain[0] + fixture.plain[1])
    }

    @MainActor
    private func waitForTerminalPhase(
        _ spool: PopopxChannelSpool, timeout: TimeInterval = 15
    ) async -> PopopxChannelSpool.Phase {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            switch spool.phase {
            case .ready:
                return .ready
            case .failed(let message):
                return .failed(message)
            default:
                break
            }
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
        return spool.phase
    }
}
