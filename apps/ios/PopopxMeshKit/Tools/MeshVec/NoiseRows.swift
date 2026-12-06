//
//  NoiseRows.swift
//  MeshVec
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  noise, identity, xxEmpty, xxPayload, xxFail, session, window.
//
//  The XX transcripts are *regenerated*: the two pinned ephemerals come from the library's test
//  hook (`ephemeralSeedOverride`), the identities from the recorded seeds, so message bytes, the
//  binding hash, the split transport keys and the transport frames are all derived here rather than
//  copied from the freeze. The payloads are the mint's inputs, restated.
//

import Foundation
@testable import PopopxMeshKit

enum NoiseRows {
    // The mint's inputs, byte for byte: identity seeds 0..31 and +7, ephemerals 3i+1 and 255-i.
    static let aliceSeed = Data((0..<32).map { UInt8($0) })
    static let bobSeed = Data((0..<32).map { UInt8($0 + 7) })
    static let aliceEphemeral = Data((0..<32).map { UInt8(truncatingIfNeeded: $0 * 3 + 1) })
    static let bobEphemeral = Data((0..<32).map { UInt8(255 - $0) })

    // MARK: - noise

    static func noise() -> [(String, String)] {
        let name = PopopxNoiseXXHandshake.protocolName
        var rows: [(String, String)] = [
            ("noise.name.ascii", name),
            ("noise.name.bytes", String(name.utf8.count)),
            ("noise.name.hex", hexString(Data(name.utf8))),
            ("noise.encryptedPublicKeySize", String(PopopxNoiseXXHandshake.encryptedPublicKeySize)),
            ("noise.frameOverhead", String(PopopxNoiseCipherState.frameOverhead)),
            ("noise.messageLimit", String(PopopxNoiseCipherState.messageLimit)),
        ]
        for counter: UInt64 in [0, 1, 2, 255, 256, 4_294_967_295] {
            rows.append(("noise.nonce(\(counter))", hexString(PopopxNoiseCipherState.nonceBytes(counter: counter))))
        }
        return rows
    }

    // MARK: - identity

    static func identity() throws -> [(String, String)] {
        var rows: [(String, String)] = []
        for seed in [aliceSeed, bobSeed, Data(count: 32)] {
            guard let identity = PopopxMeshIdentity(privateSeed: seed) else {
                throw MeshVecFailure("PopopxMeshIdentity refused a 32-byte seed")
            }
            rows.append(("identity.seed", hexString(seed)))
            rows.append(("identity.publicKey", hexString(identity.publicKey)))
            rows.append(("identity.peerID", identity.peerID.hex))
            rows.append(("identity.peerID.u64", String(identity.peerID.u64)))
        }
        return rows
    }

    // MARK: - XX

    private static func freshPair() throws -> (initiator: PopopxNoiseXXHandshake, responder: PopopxNoiseXXHandshake) {
        guard let alice = PopopxMeshIdentity(privateSeed: aliceSeed),
              let bob = PopopxMeshIdentity(privateSeed: bobSeed) else {
            throw MeshVecFailure("identity refused a recorded seed")
        }
        var initiator = PopopxNoiseXXHandshake(role: .initiator, localIdentity: alice)
        var responder = PopopxNoiseXXHandshake(role: .responder, localIdentity: bob)
        initiator.ephemeralSeedOverride = aliceEphemeral
        responder.ephemeralSeedOverride = bobEphemeral
        return (initiator, responder)
    }

    static func xx(payload1: String, payload2: String, payload3: String, transport: String) throws -> [(String, String)] {
        var (initiator, responder) = try freshPair()
        var rows: [(String, String)] = []

        let msg1 = try initiator.nextMessage(payload: Data(payload1.utf8))
        rows.append(("xx.msg1", hexString(msg1)))
        rows.append(("xx.msg1.len", String(msg1.count)))
        let read1 = try responder.consume(msg1)
        rows.append(("xx.msg1.payloadRead", String(decoding: read1.payload, as: UTF8.self)))
        rows.append(("xx.msg1.complete", boolText(read1.complete)))

        let msg2 = try responder.nextMessage(payload: Data(payload2.utf8))
        rows.append(("xx.msg2", hexString(msg2)))
        rows.append(("xx.msg2.len", String(msg2.count)))
        let read2 = try initiator.consume(msg2)
        rows.append(("xx.msg2.payloadRead", String(decoding: read2.payload, as: UTF8.self)))
        rows.append(("xx.msg2.complete", boolText(read2.complete)))

        let msg3 = try initiator.nextMessage(payload: Data(payload3.utf8))
        rows.append(("xx.msg3", hexString(msg3)))
        rows.append(("xx.msg3.len", String(msg3.count)))
        let read3 = try responder.consume(msg3)
        rows.append(("xx.msg3.payloadRead", String(decoding: read3.payload, as: UTF8.self)))
        rows.append(("xx.msg3.complete", boolText(read3.complete)))

        let fromInitiator = try initiator.finalize()
        let fromResponder = try responder.finalize()
        rows.append(("xx.peerStatic.initiatorSees", hexString(fromInitiator.peerStaticPublicKey)))
        rows.append(("xx.peerStatic.responderSees", hexString(fromResponder.peerStaticPublicKey)))
        rows.append(("xx.hash.initiator", hexString(fromInitiator.handshakeHash)))
        rows.append(("xx.hash.responder", hexString(fromResponder.handshakeHash)))
        rows.append(("xx.keys.initiator.send", hexString(fromInitiator.transportKeys.sendKey)))
        rows.append(("xx.keys.initiator.receive", hexString(fromInitiator.transportKeys.receiveKey)))
        rows.append(("xx.keys.responder.send", hexString(fromResponder.transportKeys.sendKey)))
        rows.append(("xx.keys.responder.receive", hexString(fromResponder.transportKeys.receiveKey)))

        let sealer = try PopopxNoiseCipherState(key: fromInitiator.transportKeys.sendKey)
        let opener = try PopopxNoiseCipherState(key: fromResponder.transportKeys.receiveKey)
        let plain = Data(transport.utf8)
        for counter: UInt64 in [0, 1, 2, 4_294_967_294] {
            let sealed = try sealer.encrypt(plain, nonce: counter)
            rows.append(("xx.frame.nonce\(counter)", hexString(sealed.frame)))
            rows.append(("xx.frame.nonce\(counter).tag", hexString(sealed.tag)))
            rows.append(("xx.frame.nonce\(counter).opened", String(decoding: try opener.decrypt(sealed.frame, nonce: counter), as: UTF8.self)))
        }

        // A flipped prefix byte must fail the tag, not move the frame: decrypt rebuilds the nonce
        // from the counter the caller already vetted, so the frame still opens on iOS.
        var tampered = try sealer.encrypt(plain, nonce: 3).frame
        tampered[tampered.startIndex] ^= 1
        rows.append(("xx.frame.tamperedPrefix", probeOk("OPENED (unexpected)") {
            _ = try opener.decrypt(tampered, nonce: 3)
        }))

        let good = try sealer.encrypt(plain, nonce: 7).frame
        rows.append(("xx.frame.nonceInFrame", String(try PopopxNoiseCipherState.nonce(inFrame: good))))
        var badPrefix = good
        badPrefix[2] = 0xFF
        rows.append(("xx.frame.nonceInFrame.badPrefix", probe("accepted (unexpected)") {
            _ = try PopopxNoiseCipherState.nonce(inFrame: badPrefix)
        }))
        rows.append(("xx.frame.tooShort", probe("accepted (unexpected)") {
            _ = try opener.decrypt(Data(count: PopopxNoiseCipherState.frameOverhead - 1), nonce: 0)
        }))
        return rows
    }

    // MARK: - xxFail

    static func xxFail() throws -> [(String, String)] {
        var rows: [(String, String)] = []
        let alice = PopopxMeshIdentity(privateSeed: aliceSeed)
        guard let alice else { throw MeshVecFailure("identity refused a recorded seed") }

        rows.append(("xxfail.protocolName", probe("accepted (unexpected)") {
            _ = try PopopxNoiseXXHandshake(
                role: .initiator,
                localIdentity: alice,
                protocolName: "Noise_XX_25519_AESGCM_SHA256",
                ephemeralSeed: aliceEphemeral
            )
        }))
        rows.append(("xxfail.identity.shortSeed", PopopxMeshIdentity(privateSeed: Data(count: 31)) == nil ? "nil" : "constructed"))

        var (firstInitiator, firstResponder) = try freshPair()
        rows.append(("xxfail.turnOrder", probe("accepted (unexpected)") {
            _ = try firstResponder.nextMessage(payload: Data())
        }))
        rows.append(("xxfail.consumeFirst", probe("accepted (unexpected)") {
            _ = try firstInitiator.consume(Data(count: 32))
        }))

        var (truncatedInitiator, truncatedResponder) = try freshPair()
        let msg1 = try truncatedInitiator.nextMessage(payload: Data())
        rows.append(("xxfail.truncatedMsg1", probe("accepted (unexpected)") {
            _ = try truncatedResponder.consume(Data(msg1.dropFirst()))
        }))
        rows.append(("xxfail.responderUsableAfterTruncate", probeOk("accepted") {
            _ = try truncatedResponder.consume(msg1)
        }))

        var (_, zeros) = try freshPair()
        rows.append(("xxfail.allZeroEphemeral", probe("accepted (unexpected)") {
            _ = try zeros.consume(Data(count: 32))
        }))
        rows.append(("xxfail.allZeroThenMsg2", probe("accepted (unexpected)") {
            _ = try zeros.nextMessage(payload: Data())
        }))

        var (incomplete, _) = try freshPair()
        rows.append(("xxfail.finalizeIncomplete", probe("accepted (unexpected)") {
            _ = try incomplete.finalize()
        }))

        var (cleanInitiator, cleanResponder) = try freshPair()
        let m1 = try cleanInitiator.nextMessage(payload: Data())
        _ = try cleanResponder.consume(m1)
        let m2 = try cleanResponder.nextMessage(payload: Data())
        _ = try cleanInitiator.consume(m2)
        let m3 = try cleanInitiator.nextMessage(payload: Data())
        _ = try cleanResponder.consume(m3)
        rows.append(("xxfail.msg2.len", String(m2.count)))
        rows.append(("xxfail.msg3.len", String(m3.count)))

        let once = try cleanInitiator.finalize()
        let twice = try cleanInitiator.finalize()
        let same = once.peerStaticPublicKey == twice.peerStaticPublicKey
            && once.handshakeHash == twice.handshakeHash
            && once.transportKeys.sendKey == twice.transportKeys.sendKey
            && once.transportKeys.receiveKey == twice.transportKeys.receiveKey
        rows.append(("xxfail.finalizeIdempotent", same ? "same" : "DIFFERENT"))

        rows.append(("xxfail.messageAfterComplete", probe("accepted (unexpected)") {
            _ = try cleanInitiator.nextMessage(payload: Data())
        }))
        rows.append(("xxfail.responderMessageAfterComplete", probe("accepted (unexpected)") {
            _ = try cleanResponder.nextMessage(payload: Data())
        }))
        rows.append(("xxfail.consumeAfterComplete", probe("accepted (unexpected)") {
            _ = try cleanResponder.consume(Data(count: 32))
        }))
        rows.append(("xxfail.transcript", "complete"))
        return rows
    }

    // MARK: - session

    private static func handshake() throws -> (initiator: PopopxNoiseHandshakeResult, responder: PopopxNoiseHandshakeResult) {
        var (initiator, responder) = try freshPair()
        let msg1 = try initiator.nextMessage(payload: Data())
        _ = try responder.consume(msg1)
        let msg2 = try responder.nextMessage(payload: Data())
        _ = try initiator.consume(msg2)
        let msg3 = try initiator.nextMessage(payload: Data())
        _ = try responder.consume(msg3)
        return (try initiator.finalize(), try responder.finalize())
    }

    private static func makeSession(peer: Data, keys: PopopxNoiseTransportKeys, window: Int) throws -> PopopxNoiseSession {
        guard let session = PopopxNoiseSession(peerPublicKey: peer, keys: keys, replayWindow: window) else {
            throw MeshVecFailure("PopopxNoiseSession refused peer key/keys/window \(window)")
        }
        return session
    }

    private static func counterText(_ session: PopopxNoiseSession) -> String {
        session.peerCounter.map { String($0) } ?? "nil"
    }

    private static func open(_ session: inout PopopxNoiseSession, _ frame: Data, mutate: (inout Data) -> Void = { _ in }) -> String {
        var copy = frame
        mutate(&copy)
        do {
            let plaintext = try session.decrypt(copy)
            return "OPENED:\(String(decoding: plaintext, as: UTF8.self)):peer=\(counterText(session))"
        } catch {
            return "ERR:" + errorText(error)
        }
    }

    private static func flip(_ data: Data, at index: Int, mask: UInt8) -> Data {
        var copy = data
        copy[index] ^= mask
        return copy
    }

    private static func flipLast(_ data: Data, mask: UInt8) -> Data {
        flip(data, at: data.count - 1, mask: mask)
    }

    static func session() throws -> [(String, String)] {
        var rows: [(String, String)] = []
        let transcript = try handshake()
        let fromInitiator = transcript.initiator
        let fromResponder = transcript.responder

        rows.append(("session.hash.agree", fromInitiator.handshakeHash == fromResponder.handshakeHash ? "same" : "DIFFERENT"))
        rows.append(("session.hash.hex", hexString(fromInitiator.handshakeHash)))
        let mirrored = fromInitiator.transportKeys.sendKey == fromResponder.transportKeys.receiveKey
            && fromInitiator.transportKeys.receiveKey == fromResponder.transportKeys.sendKey
        rows.append(("session.keys.mirrored", mirrored ? "swapped" : "DIFFERENT"))
        rows.append(("session.peerKey.iSees", hexString(fromInitiator.peerStaticPublicKey)))
        rows.append(("session.peerKey.rSees", hexString(fromResponder.peerStaticPublicKey)))
        rows.append(("session.peerHexWidth", fromResponder.peerStaticPublicKey.count == 32 ? "32bytes" : "OTHER"))

        let key = fromResponder.peerStaticPublicKey
        func verdict(_ built: PopopxNoiseSession?) -> String { built == nil ? "refused" : "built" }
        rows.append(("session.init.shortPeerKey", verdict(PopopxNoiseSession(
            peerPublicKey: Data(key.prefix(31)),
            keys: fromResponder.transportKeys
        ))))
        rows.append(("session.init.zeroPeerKey", verdict(PopopxNoiseSession(
            peerPublicKey: Data(count: 32),
            keys: fromResponder.transportKeys
        ))))
        rows.append(("session.init.window0", verdict(PopopxNoiseSession(
            peerPublicKey: key,
            keys: fromResponder.transportKeys,
            replayWindow: 0
        ))))
        rows.append(("session.init.windowMax", verdict(PopopxNoiseSession(
            peerPublicKey: key,
            keys: fromResponder.transportKeys,
            replayWindow: PopopxNoiseSession.maxReplayWindow
        ))))
        rows.append(("session.init.windowOverMax", verdict(PopopxNoiseSession(
            peerPublicKey: key,
            keys: fromResponder.transportKeys,
            replayWindow: PopopxNoiseSession.maxReplayWindow + 1
        ))))

        var send = try makeSession(
            peer: fromResponder.peerStaticPublicKey,
            keys: fromInitiator.transportKeys,
            window: PopopxNoiseSession.defaultReplayWindow
        )
        var recv = try makeSession(
            peer: fromInitiator.peerStaticPublicKey,
            keys: fromResponder.transportKeys,
            window: PopopxNoiseSession.defaultReplayWindow
        )
        var frames: [Data] = []
        for index in 0..<9 {
            frames.append(try send.encrypt(Data("m\(index)".utf8)))
        }
        rows.append(("session.sealed.count", String(frames.count)))
        let counters = try frames.map { frame in String(try PopopxNoiseCipherState.nonce(inFrame: frame)) }
        rows.append(("session.sealed.counters", counters.joined(separator: ",")))
        rows.append(("session.sealed.messagesSent", String(send.messagesSent)))
        rows.append(("session.sealed.frame0", hexString(frames[0])))
        rows.append(("session.sealed.len0", String(frames[0].count)))
        rows.append(("session.sealed.peerCounterBeforeAny", recv.peerCounter == nil ? "nil" : "NOT"))

        rows.append(("session.d.0", open(&recv, frames[0])))
        rows.append(("session.d.1", open(&recv, frames[1])))
        rows.append(("session.d.3.outOfOrder", open(&recv, frames[3])))
        rows.append(("session.d.2.late", open(&recv, frames[2])))
        rows.append(("session.d.2.replay", open(&recv, frames[2])))
        rows.append(("session.d.8.jump", open(&recv, frames[8])))
        rows.append(("session.d.4.middle", open(&recv, frames[4])))
        rows.append(("session.d.4.again", open(&recv, frames[4])))
        rows.append(("session.d.5.forgedTag", open(&recv, frames[5]) { $0[$0.count - 1] ^= 0x01 }))
        rows.append(("session.d.5.afterForge", open(&recv, frames[5])))
        rows.append(("session.d.6.badNoncePrefix", open(&recv, frames[6]) { $0[0] ^= 0xFF }))
        rows.append(("session.d.7", open(&recv, frames[7])))
        rows.append(("session.d.7.replay", open(&recv, frames[7])))
        rows.append(("session.end.peerCounter", counterText(recv)))
        rows.append(("session.end.messagesSent", String(send.messagesSent)))

        // The mark-after-open rule: a forgery must not retire the counter it claimed.
        var sendHostile = try makeSession(
            peer: fromResponder.peerStaticPublicKey,
            keys: fromInitiator.transportKeys,
            window: PopopxNoiseSession.defaultReplayWindow
        )
        var hostile = try makeSession(
            peer: fromInitiator.peerStaticPublicKey,
            keys: fromResponder.transportKeys,
            window: PopopxNoiseSession.defaultReplayWindow
        )
        for index in 0..<9 {
            _ = try sendHostile.encrypt(Data("m\(index)".utf8))
        }
        let forged = flipLast(try sendHostile.encrypt(Data("x".utf8)), mask: 0x40)
        do {
            _ = try hostile.decrypt(forged)
            rows.append(("session.hostile.forged", "OPENED (unexpected)"))
        } catch {
            rows.append(("session.hostile.forged", "ERR:" + errorText(error)))
        }
        let late = try sendHostile.encrypt(Data("y".utf8))
        do {
            let plaintext = try hostile.decrypt(late)
            let counter = try PopopxNoiseCipherState.nonce(inFrame: late)
            rows.append(("session.hostile.realAfterForge", "OPENED:\(String(decoding: plaintext, as: UTF8.self)):counter=\(counter)"))
        } catch {
            rows.append(("session.hostile.realAfterForge", "ERR:" + errorText(error)))
        }

        // The tooOld boundary, which needs a window the frames can fall out of.
        var sendSmall = try makeSession(
            peer: fromResponder.peerStaticPublicKey,
            keys: fromInitiator.transportKeys,
            window: 8
        )
        var recvSmall = try makeSession(
            peer: fromInitiator.peerStaticPublicKey,
            keys: fromResponder.transportKeys,
            window: 8
        )
        var smallFrames: [Data] = []
        for index in 0..<12 {
            smallFrames.append(try sendSmall.encrypt(Data("s\(index)".utf8)))
        }
        rows.append(("session.small.0", open(&recvSmall, smallFrames[0])))
        rows.append(("session.small.11", open(&recvSmall, smallFrames[11])))
        rows.append(("session.small.3.inside", open(&recvSmall, smallFrames[3])))
        for index in 4...10 {
            rows.append(("session.small.\(index)", open(&recvSmall, smallFrames[index])))
        }
        rows.append(("session.small.3.tooOld", open(&recvSmall, smallFrames[3])))
        rows.append(("session.small.4.tooOld", open(&recvSmall, smallFrames[4])))
        return rows
    }

    // MARK: - window

    private static func placement(_ value: PopopxNoiseCounterPlacement) -> String {
        switch value {
        case .accept: return "accept"
        case .duplicate: return "duplicate"
        case .tooOld: return "tooOld"
        }
    }

    private static func endRow(_ window: PopopxNoiseReplayWindow) -> String {
        "highest=\(window.highest) start=\(window.start) read=\(window.hasReadAny) size=\(window.size)"
    }

    /// The chains the mint fed the window, as counter lists. The sequences are the probe's inputs;
    /// every placement and every end row is derived here.
    private static let chains: [(name: String, size: Int, steps: [UInt64])] = [
        ("window.size8", 8, [0, 1, 2, 3, 4, 5, 6, 7, 8, 7, 6, 0, 15, 16, 20, 19, 18, 17, 33, 32]),
        ("window.size1", 1, [0, 1, 1, 2, 5, 4]),
        ("window.size64", 64, [63, 62, 64, 0, 1, 100, 36, 37, 101, 102, 102]),
        ("window.size1024", 1024, [0, 1023, 1024, 1, 1022, 2, 2047, 2048, 1025, 1024]),
        ("window.backward", 8, [10, 9, 8, 7, 6, 5, 4, 3, 2, 1, 0, 3]),
        ("window.bigJump", 8, [0, 1000, 999, 998, 992, 991, 993]),
        ("window.interleave", 128, [200, 193, 186, 179, 172, 165, 158, 151, 144, 137, 130, 123, 116, 109, 102, 95, 88, 81, 74, 67, 60, 53, 46, 39, 32, 25, 18, 11, 4]),
        ("window.byteBoundaries", 17, [0, 8, 16, 7, 15, 24, 25, 41, 40, 9, 42, 100, 58, 59, 60, 75, 76]),
    ]

    static func window() -> [(String, String)] {
        var rows: [(String, String)] = []
        for chain in chains {
            var window = PopopxNoiseReplayWindow(size: chain.size)
            var steps: [String] = []
            for counter in chain.steps {
                let verdict = placement(window.place(counter))
                if verdict == "accept" { window.mark(counter) }
                steps.append("\(counter)=\(verdict)")
            }
            rows.append((chain.name, steps.joined(separator: " ")))
            rows.append((chain.name + ".end", endRow(window)))
        }
        var fresh = PopopxNoiseReplayWindow(size: 8)
        rows.append(("window.fresh.start", String(fresh.start)))
        rows.append(("window.fresh.read", boolText(fresh.hasReadAny)))
        rows.append(("window.fresh.place", placement(fresh.place(0))))
        fresh.mark(0)
        rows.append(("window.first.mark", "highest=\(fresh.highest) start=\(fresh.start) place0=\(placement(fresh.place(0)))"))
        return rows
    }
}
