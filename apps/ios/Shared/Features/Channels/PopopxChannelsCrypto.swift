//  PopopxChannelsCrypto.swift
//
//  The fragment layer: one AES-GCM box per fragment, chunked with the same nonce discipline as
//  `PopopxMNNSealer` (prefix ‖ u32be(index)) but with the AAD widened to the channel, the video
//  and the epoch — a fragment lifted from channel A must not open under channel B's key, and a
//  fragment replayed at another index must not open at all.
//
//  Order of checks on receipt, and why it is this order:
//  1. length — a truncated fragment must not even be hashed against a budget;
//  2. SHA-256 of the **ciphertext as served** against the manifest entry — this runs before a
//     key is touched, so a hostile mirror cannot make this device do decryption work with
//     unverified input;
//  3. nonce prefix — the manifest pins the prefix, and the index is folded in here;
//  4. AES-GCM open with the AAD — the tag is the last word on whether the plaintext exists.
//
//  ⚠️ Xcode project integration: hand-wired into the POPOPX (iOS) target, four insertions.

import CryptoKit
import Foundation

enum PopopxChannelFragmentCrypto {
    static let aadPrefix = "popopx-channel-frag-v1|"

    static func sha256Hex(_ data: Data) -> String {
        Data(SHA256.hash(data: data)).map { String(format: "%02x", $0) }.joined()
    }

    static func nonce(for video: PopopxChannelVideo, index: Int, prefix: Data) -> Data {
        var nonce = prefix
        var bigEndian = UInt32(index).bigEndian
        withUnsafeBytes(of: &bigEndian) { nonce.append(contentsOf: $0) }
        return nonce
    }

    static func aad(channelId: String, video: PopopxChannelVideo, index: Int) -> Data {
        Data("\(aadPrefix)\(channelId)|\(video.videoId)|\(video.epoch)|\(index)".utf8)
    }

    /// The manifest hash for one fragment, lowercased for comparison. Returns nil when the index
    /// is outside the table — a caller past `fragmentCount` is a caller bug, not a wire condition.
    static func expectedHashHex(video: PopopxChannelVideo, index: Int) -> String? {
        guard index >= 0, index < video.fragSha256.count else { return nil }
        return video.fragSha256[index].lowercased()
    }

    /// Verifies and decrypts one served fragment. `served` is the whole fragment payload:
    /// 12-byte nonce ‖ ciphertext ‖ 16-byte tag.
    static func openFragment(
        _ served: Data, channelId: String, video: PopopxChannelVideo, index: Int, key: Data
    ) throws -> Data {
        guard let expectedLength = video.ciphertextLength(ofFragment: index) else {
            throw PopopxChannelsError.fragmentLength(index: index)
        }
        guard served.count == expectedLength else {
            throw PopopxChannelsError.fragmentLength(index: index)
        }
        guard let expected = expectedHashHex(video: video, index: index),
              sha256Hex(served) == expected else {
            throw PopopxChannelsError.fragmentHash(index: index)
        }
        guard let prefix = Data(popopxBase64URL: video.noncePrefix),
              served.count > 28
        else { throw PopopxChannelsError.fragmentLength(index: index) }
        let nonceBytes = served.prefix(12)
        guard Data(nonceBytes) == nonce(for: video, index: index, prefix: prefix) else {
            throw PopopxChannelsError.fragmentHash(index: index)
        }
        let box = try AES.GCM.SealedBox(
            nonce: AES.GCM.Nonce(data: nonceBytes),
            ciphertext: served.dropFirst(12).dropLast(16),
            tag: served.suffix(16)
        )
        guard let plain = try? AES.GCM.open(
            box, using: SymmetricKey(data: key),
            authenticating: aad(channelId: channelId, video: video, index: index)
        ) else {
            throw PopopxChannelsError.fragmentDecrypt(index: index)
        }
        guard plain.count == video.plaintextLength(ofFragment: index) else {
            throw PopopxChannelsError.fragmentLength(index: index)
        }
        return plain
    }

    /// The producer half, kept for tests and for a future on-device relay: seals one plaintext
    /// fragment and returns the combined payload exactly as a node would serve it.
    static func sealFragment(
        _ plain: Data, channelId: String, video: PopopxChannelVideo, index: Int, key: Data
    ) throws -> Data {
        guard let prefix = Data(popopxBase64URL: video.noncePrefix) else {
            throw PopopxChannelsError.fragmentLength(index: index)
        }
        let box = try AES.GCM.seal(
            plain, using: SymmetricKey(data: key),
            nonce: AES.GCM.Nonce(data: nonce(for: video, index: index, prefix: prefix)),
            authenticating: aad(channelId: channelId, video: video, index: index)
        )
        guard let combined = box.combined else {
            throw PopopxChannelsError.fragmentDecrypt(index: index)
        }
        return combined
    }

    /// The AAD the key envelope and the manifest never share: kept out of `PopopxChannelEnvelope`
    /// territory entirely, because that protocol boxes a single ChaChaPoly payload with a
    /// different protocol name; reusing its AAD constructor here would promise a compatibility
    /// that does not exist.
}
