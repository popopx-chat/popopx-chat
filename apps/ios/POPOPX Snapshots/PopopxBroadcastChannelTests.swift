import CryptoKit
import XCTest
@testable import POPOPX

/// Pins down the broadcast-channel envelope: what must open, what must never open, and the
/// two rules a user can feel (an invite expires, a token is spent once).
///
/// Everything here is in memory. The Keychain is deliberately not part of these tests — the
/// store's key reads are a separate concern, and a test that needs a clean device keychain on
/// a shared simulator is a test that fails for reasons unrelated to this feature.
final class PopopxBroadcastChannelTests: XCTestCase {

    // MARK: - Fixtures

    private let channelId = "bc_channelfixture01"
    private let otherChannelId = "bc_channelfixture02"
    private let epoch = 1

    private var epochKeyBytes: Data { Data((0..<32).map { UInt8($0) }) }
    private var wrongKeyBytes: Data { Data((0..<32).map { UInt8(255 - $0) }) }

    private func signingKey(_ seed: UInt8) throws -> Curve25519.Signing.PrivateKey {
        try Curve25519.Signing.PrivateKey(rawRepresentation: Data(repeating: seed, count: 32))
    }

    private func channel(
        role: PopopxBroadcastRole = .admin,
        adminPublicKeyBase64URL: String,
        allowsReplies: Bool = true
    ) -> PopopxBroadcastChannel {
        PopopxBroadcastChannel(
            id: channelId,
            name: "Fixture channel",
            chatId: 42,
            role: role,
            epoch: epoch,
            epochs: [epoch],
            adminPublicKeyBase64URL: adminPublicKeyBase64URL,
            allowsReplies: allowsReplies,
            createdAtMs: 1_700_000_000_000,
            groupLink: nil,
            senderName: "Fixture admin"
        )
    }

    private func seal(
        kind: PopopxBroadcastKind = .post,
        channelId: String? = nil,
        text: String = "First broadcast",
        replyTo: String? = nil,
        sender: Curve25519.Signing.PrivateKey,
        name: String = "Fixture admin",
        ts: Int64 = 1_700_000_000_000
    ) throws -> PopopxBroadcastSealed {
        try XCTUnwrap(PopopxBroadcastEnvelope.seal(
            kind: kind,
            channelId: channelId ?? self.channelId,
            epoch: epoch,
            epochKey: epochKeyBytes,
            senderKey: sender,
            senderName: name,
            timestampMs: ts,
            replyTo: replyTo,
            text: text
        ))
    }

    // MARK: - Seal and open

    func testSealOpenRoundtripPreservesEveryField() throws {
        let key = try signingKey(1)
        let sealed = try seal(text: "Line one\nLine two", sender: key, name: "Fixture admin", ts: 1_700_000_000_123)

        XCTAssertTrue(sealed.wire.hasPrefix(PopopxBroadcastWire.marker + PopopxBroadcastKind.post.rawValue + "|"))
        XCTAssertFalse(sealed.wire.contains("="), "the wire must stay padding-free")

        let decoded = try XCTUnwrap(PopopxBroadcastWire.decode(sealed.wire))
        XCTAssertEqual(decoded.kind, .post)

        let opened = try XCTUnwrap(PopopxBroadcastEnvelope.open(
            sealed: decoded.sealed,
            channelId: channelId,
            epoch: epoch,
            epochKey: epochKeyBytes
        ))
        XCTAssertEqual(opened.v, PopopxBroadcastLimits.protocolVersion)
        XCTAssertEqual(opened.ch, channelId)
        XCTAssertEqual(opened.e, epoch)
        XCTAssertEqual(opened.k, .post)
        XCTAssertEqual(opened.text, "Line one\nLine two", "multi-line rich text must survive verbatim")
        XCTAssertEqual(opened.ts, 1_700_000_000_123)
        XCTAssertEqual(opened.nm, "Fixture admin")
        XCTAssertEqual(opened.ik, key.publicKey.rawRepresentation.popopxBase64URL)
        XCTAssertNil(opened.rt)
        XCTAssertFalse(opened.sig.isEmpty)
    }

    func testSealRefusesTextOverTheLimit() throws {
        let key = try signingKey(2)
        let long = String(repeating: "a", count: PopopxBroadcastLimits.maximumTextCharacters + 1)
        XCTAssertNil(PopopxBroadcastEnvelope.seal(
            kind: .post,
            channelId: channelId,
            epoch: epoch,
            epochKey: epochKeyBytes,
            senderKey: key,
            senderName: "Fixture admin",
            timestampMs: 1_700_000_000_000,
            replyTo: nil,
            text: long
        ))
    }

    // MARK: - Rejection

    func testTamperedCiphertextIsRejected() throws {
        let key = try signingKey(3)
        let sealed = try seal(sender: key)
        let decoded = try XCTUnwrap(PopopxBroadcastWire.decode(sealed.wire))

        var bytes = decoded.sealed
        try XCTSkipIf(bytes.isEmpty)
        bytes[bytes.count - 1] ^= 0xFF

        XCTAssertNil(PopopxBroadcastEnvelope.open(
            sealed: bytes,
            channelId: channelId,
            epoch: epoch,
            epochKey: epochKeyBytes
        ))
    }

    func testWrongChannelAADIsRejected() throws {
        let key = try signingKey(4)
        let sealed = try seal(sender: key)
        let decoded = try XCTUnwrap(PopopxBroadcastWire.decode(sealed.wire))

        XCTAssertNil(PopopxBroadcastEnvelope.open(
            sealed: decoded.sealed,
            channelId: otherChannelId,
            epoch: epoch,
            epochKey: epochKeyBytes
        ), "a box copied to another channel must fail its AAD")
    }

    func testWrongEpochAADIsRejected() throws {
        let key = try signingKey(5)
        let sealed = try seal(sender: key)
        let decoded = try XCTUnwrap(PopopxBroadcastWire.decode(sealed.wire))

        XCTAssertNil(PopopxBroadcastEnvelope.open(
            sealed: decoded.sealed,
            channelId: channelId,
            epoch: epoch + 1,
            epochKey: epochKeyBytes
        ), "a box copied to another epoch must fail its AAD")
    }

    func testWrongKeyIsRejected() throws {
        let key = try signingKey(6)
        let sealed = try seal(sender: key)
        let decoded = try XCTUnwrap(PopopxBroadcastWire.decode(sealed.wire))

        XCTAssertNil(PopopxBroadcastEnvelope.open(
            sealed: decoded.sealed,
            channelId: channelId,
            epoch: epoch,
            epochKey: wrongKeyBytes
        ))
    }

    // MARK: - Invite

    func testInviteExpiry() throws {
        let nowMs: Int64 = 1_700_000_000_000
        let invite = PopopxBroadcastInvite(
            token: Data(repeating: 9, count: PopopxBroadcastLimits.inviteTokenBytes).popopxBase64URL,
            expiresAtMs: nowMs + 60_000,
            channelId: channelId,
            epoch: epoch,
            epochKeyBase64URL: epochKeyBytes.popopxBase64URL,
            adminPublicKeyBase64URL: try signingKey(7).publicKey.rawRepresentation.popopxBase64URL,
            channelName: "Fixture channel",
            groupLink: "#fixture-group"
        )
        XCTAssertTrue(invite.isSane)
        XCTAssertFalse(invite.isExpired(nowMs: nowMs))
        XCTAssertTrue(invite.isExpired(nowMs: nowMs + 60_000), "the expiry instant is already expired")
        XCTAssertTrue(invite.isExpired(nowMs: nowMs + 60_001))

        let parsed = try XCTUnwrap(PopopxBroadcastInvite.parse(try XCTUnwrap(URL(string: invite.uri))))
        XCTAssertEqual(parsed.token, invite.token)
        XCTAssertEqual(parsed.expiresAtMs, invite.expiresAtMs)
        XCTAssertEqual(parsed.channelId, invite.channelId)
        XCTAssertEqual(parsed.epoch, invite.epoch)
        XCTAssertEqual(parsed.epochKeyBase64URL, invite.epochKeyBase64URL)
        XCTAssertEqual(parsed.groupLink, invite.groupLink)
    }

    func testInviteURIRefusesAnotherHostOrVersion() throws {
        let uri = "popopx://not-a-bc-invite?v=1&tok=AAAA&exp=1&ch=bc_x&e=1&key=AAAA&pub=AAAA&name=x&group=x"
        XCTAssertNil(PopopxBroadcastInvite.parse(try XCTUnwrap(URL(string: uri))))
        let badVersion = "popopx://bc-invite?v=2&tok=AAAA&exp=1&ch=bc_x&e=1&key=AAAA&pub=AAAA&name=x&group=x"
        XCTAssertNil(PopopxBroadcastInvite.parse(try XCTUnwrap(URL(string: badVersion))))
    }

    // MARK: - Ledger

    func testLedgerIsSingleUseAndBounded() {
        var ledger = PopopxBroadcastInviteLedger()
        let token = "single-use-token"
        XCTAssertTrue(ledger.canRedeem(token: token))
        XCTAssertTrue(ledger.redeem(token: token, atMs: 1))
        XCTAssertFalse(ledger.canRedeem(token: token))
        XCTAssertFalse(ledger.redeem(token: token, atMs: 2), "a second redemption on this device is refused")

        for index in 0..<(PopopxBroadcastInviteLedger.maximumTrackedTokens + 8) {
            _ = ledger.redeem(token: "token-\(index)", atMs: Int64(10 + index))
        }
        XCTAssertLessThanOrEqual(
            ledger.redeemedAtMs.count,
            PopopxBroadcastInviteLedger.maximumTrackedTokens,
            "the ledger must stay bounded"
        )
    }

    // MARK: - Permissions

    func testPermissionGate() {
        XCTAssertTrue(PopopxBroadcastPermissions.canPublishPost(role: .admin))
        XCTAssertFalse(PopopxBroadcastPermissions.canPublishPost(role: .subscriber), "a subscriber can never publish a post")

        XCTAssertFalse(PopopxBroadcastPermissions.canReply(role: .subscriber, allowsReplies: false))
        XCTAssertTrue(PopopxBroadcastPermissions.canReply(role: .subscriber, allowsReplies: true))
        XCTAssertFalse(PopopxBroadcastPermissions.canCompose(role: .subscriber, allowsReplies: false), "read-only is exactly this")
        XCTAssertTrue(PopopxBroadcastPermissions.canCompose(role: .subscriber, allowsReplies: true))
        XCTAssertTrue(PopopxBroadcastPermissions.canCompose(role: .admin, allowsReplies: false), "the admin posts regardless of replies")
    }

    func testMediaCaptionConvention() {
        XCTAssertEqual(PopopxBroadcastMedia.image.sealedText(caption: "sunset"), "[image] sunset")
        XCTAssertEqual(PopopxBroadcastMedia.image.sealedText(caption: "  "), "[image]")
        XCTAssertEqual(PopopxBroadcastMedia.file(name: "notes.pdf").sealedText(caption: "today"), "[file: notes.pdf] today")
        XCTAssertEqual(PopopxBroadcastMedia.file(name: "").sealedText(caption: ""), "[file: attachment]")
    }

    // MARK: - Wire

    func testWireCodecRefusesGarbage() throws {
        XCTAssertNil(PopopxBroadcastWire.decode("hello"))
        XCTAssertNil(PopopxBroadcastWire.decode("PPXBC1|"))
        XCTAssertNil(PopopxBroadcastWire.decode("PPXBC1|post"))
        XCTAssertNil(PopopxBroadcastWire.decode("PPXBC2|post|AAAA"))
        XCTAssertNil(PopopxBroadcastWire.decode("PPXBC1|bogus|AAAA"))
        XCTAssertNil(PopopxBroadcastWire.decode("PPXBC1|post|not base64 !!"))
        XCTAssertFalse(PopopxBroadcastWire.isMarker("PPXBC2|post|AAAA"))

        let oversized = PopopxBroadcastWire.marker + "post|" + String(repeating: "A", count: PopopxBroadcastLimits.maximumWireCharacters)
        XCTAssertNil(PopopxBroadcastWire.decode(oversized), "an oversized line is not a post and must not be decoded")
    }

    func testWireRoundtripsTheSealedBytes() throws {
        let key = try signingKey(8)
        let sealed = try seal(sender: key)
        let decoded = try XCTUnwrap(PopopxBroadcastWire.decode(sealed.wire))
        XCTAssertEqual(
            PopopxBroadcastWire.encode(kind: decoded.kind, sealed: decoded.sealed),
            sealed.wire
        )
    }

    // MARK: - Threading and identity

    func testReplyThreadingPreservesTheTarget() throws {
        let adminKey = try signingKey(9)
        let sealed = try seal(
            kind: .reply,
            text: "Replying to the announcement",
            replyTo: "1700000000000-abcdef",
            sender: adminKey
        )
        let decoded = try XCTUnwrap(PopopxBroadcastWire.decode(sealed.wire))
        let opened = try XCTUnwrap(PopopxBroadcastEnvelope.open(
            sealed: decoded.sealed,
            channelId: channelId,
            epoch: epoch,
            epochKey: epochKeyBytes
        ))
        XCTAssertEqual(opened.k, .reply)
        XCTAssertEqual(opened.rt, "1700000000000-abcdef")

        let post = PopopxBroadcastPost(
            id: PopopxBroadcastPost.identifier(timestampMs: opened.ts, signatureBase64URL: opened.sig),
            channel: channel(adminPublicKeyBase64URL: adminKey.publicKey.rawRepresentation.popopxBase64URL),
            envelope: opened
        )
        XCTAssertEqual(post.replyTo, "1700000000000-abcdef")
        XCTAssertTrue(post.isAdmin, "ik equals the pinned admin key")
    }

    func testReplyCannotPointAtGarbage() throws {
        let key = try signingKey(10)
        XCTAssertNil(PopopxBroadcastEnvelope.seal(
            kind: .reply,
            channelId: channelId,
            epoch: epoch,
            epochKey: epochKeyBytes,
            senderKey: key,
            senderName: "Fixture admin",
            timestampMs: 1_700_000_000_000,
            replyTo: "not-an-id",
            text: "text"
        ))
    }

    func testPostIdentifierIsDeterministicAcrossDevices() throws {
        let key = try signingKey(11)
        let sealed = try seal(sender: key)

        func identifier() -> String {
            PopopxBroadcastPost.identifier(
                timestampMs: sealed.envelope.ts,
                signatureBase64URL: sealed.envelope.sig
            )
        }
        XCTAssertEqual(identifier(), identifier(), "two devices decrypting one post must derive the same id")
        XCTAssertTrue(PopopxBroadcastPost.isSaneIdentifier(identifier()))
        XCTAssertFalse(PopopxBroadcastPost.isSaneIdentifier("garbage"))
        XCTAssertFalse(PopopxBroadcastPost.isSaneIdentifier("1700000000000-xyzxyz"))
    }

    func testANonAdminSenderIsNotDisplayedAsAdmin() throws {
        let adminKey = try signingKey(12)
        let strangerKey = try signingKey(13)
        let sealed = try seal(kind: .reply, replyTo: "1700000000000-abcdef", sender: strangerKey)
        let opened = try XCTUnwrap(PopopxBroadcastEnvelope.open(
            sealed: try XCTUnwrap(PopopxBroadcastWire.decode(sealed.wire)).sealed,
            channelId: channelId,
            epoch: epoch,
            epochKey: epochKeyBytes
        ))
        let post = PopopxBroadcastPost(
            id: PopopxBroadcastPost.identifier(timestampMs: opened.ts, signatureBase64URL: opened.sig),
            channel: channel(adminPublicKeyBase64URL: adminKey.publicKey.rawRepresentation.popopxBase64URL),
            envelope: opened
        )
        XCTAssertFalse(post.isAdmin, "only the pinned admin key is displayed as Admin")
        XCTAssertEqual(post.senderFingerprint.count, 8)
    }

    // MARK: - Meta grammar

    func testMetaGrammar() {
        XCTAssertEqual(PopopxBroadcastMeta.allowsRepliesText(true), "allowsReplies=1")
        XCTAssertEqual(PopopxBroadcastMeta.allowsRepliesText(false), "allowsReplies=0")
        XCTAssertEqual(PopopxBroadcastMeta.parseAllowsReplies(" allowsReplies=1 "), true)
        XCTAssertEqual(PopopxBroadcastMeta.parseAllowsReplies("allowsReplies=0"), false)
        XCTAssertNil(PopopxBroadcastMeta.parseAllowsReplies("allowsReplies=yes"))
        XCTAssertNil(PopopxBroadcastMeta.parseAllowsReplies(""))
    }
}
