//
//  PopopxPECSCurve25519.swift
//  POPOPX (iOS)
//
//  The Ed25519 → X25519 mapping `core/identity.c` uses to arm a Noise session
//  from a PECS identity, ported with the same edge rules as the C core:
//
//      popopx_identity_to_x25519()  x_sk = clamp(SHA-512(seed)[0..32)),
//                                   x_pk = px_ed_to_mont_pub(ed_pub)
//      px_ed_to_mont_pub()          u = (1 + y) / (1 - y) mod 2^255 - 19,
//                                   y taken from the public key with its sign
//                                   bit stripped, non-canonical y rejected and
//                                   y == 1 rejected (no Montgomery point).
//
//  CryptoKit has no birational map, so the field arithmetic lives here. The
//  private-scalar half needs no math at all: Curve25519.KeyAgreement clamps on
//  use exactly like the C core, and scalar·base equals the mapped public key
//  for the same identity — the interop tests pin that agreement against
//  CryptoKit as an independent oracle.
//

import CryptoKit
import Foundation

enum PopopxPECSCurve25519 {

    /// `popopx_identity_to_x25519()` private half: the clamped first half of
    /// SHA-512(seed). BouncyCastle/CryptoKit clamp again on use, idempotently.
    static func clampedX25519Seed(ed25519Seed: Data) -> Data? {
        guard ed25519Seed.count == 32 else { return nil }
        var az = Array(SHA512.hash(data: ed25519Seed))
        az[0] &= 248
        az[31] &= 127
        az[31] |= 64
        return Data(az.prefix(32))
    }

    /// `px_ed_to_mont_pub()`: the Montgomery u of an Ed25519 public key.
    /// Nil for a non-canonical y, y == 1, or an input that is not 32 bytes.
    static func x25519PublicKey(ed25519PublicKey: Data) -> Data? {
        guard ed25519PublicKey.count == 32 else { return nil }
        guard let y = Field25519(canonicalEncoding: ed25519PublicKey) else {
            return nil
        }
        let one = Field25519.one
        let denominator = one - y
        guard !denominator.isZero else { return nil }
        let u = (one + y) * denominator.inverted()
        return u.canonicalEncoding
    }

    /// X25519 public key of a raw scalar, the third leg the tests cross-check:
    /// `scalar · base(9)` must equal `x25519PublicKey(scalar · edBase)`.
    static func x25519PublicKey(scalar: Data) -> Data? {
        guard scalar.count == 32,
              let key = try? Curve25519.KeyAgreement.PrivateKey(rawRepresentation: scalar) else {
            return nil
        }
        return key.publicKey.rawRepresentation
    }
}

// MARK: - 2^255 - 19 field

/// Arithmetic modulo p = 2^255 - 19 over four 64-bit limbs, little-endian.
/// Values are kept fully reduced (< p, bit 255 clear) after every operation, so
/// `canonicalEncoding` is a straight serialization and the C core's canonical-y
/// rejection becomes a byte comparison.
private struct Field25519 {
    // Invariant: limbs < p (so the top bit of limb3 is always clear).
    private var l0: UInt64
    private var l1: UInt64
    private var l2: UInt64
    private var l3: UInt64

    static let one = Field25519(l0: 1, l1: 0, l2: 0, l3: 0)

    private init(l0: UInt64, l1: UInt64, l2: UInt64, l3: UInt64) {
        self.l0 = l0
        self.l1 = l1
        self.l2 = l2
        self.l3 = l3
    }

    /// p as four limbs: 2^255 - 19.
    private static let pLow: UInt64 = 0xFFFF_FFFF_FFFF_FFED
    private static let pHigh: UInt64 = 0x7FFF_FFFF_FFFF_FFFF

    var isZero: Bool { l0 | l1 | l2 | l3 == 0 }

    /// Reads a 32-byte little-endian encoding, strips the Ed25519 sign bit, and
    /// rejects non-canonical y (y >= p) exactly like `px_ed_to_mont_pub`.
    init?(canonicalEncoding bytes: Data) {
        guard bytes.count == 32 else { return nil }
        var b = Array(bytes)
        b[31] &= 0x7F
        let v = Field25519.unpack(b)
        guard v.reduced().canonical == v.canonical else { return nil }
        self = v.reduced()
    }

    var canonicalEncoding: Data {
        let v = reduced()
        var out = Data(capacity: 32)
        for limb in [v.l0, v.l1, v.l2, v.l3] {
            for shift in 0..<8 {
                out.append(UInt8(truncatingIfNeeded: limb >> (8 * shift)))
            }
        }
        return out
    }

    private var canonical: [UInt64] { [l0, l1, l2, l3] }

    private static func unpack(_ b: [UInt8]) -> Field25519 {
        func limb(_ offset: Int) -> UInt64 {
            var value: UInt64 = 0
            for i in 0..<8 {
                value |= UInt64(b[offset + i]) << (8 * i)
            }
            return value
        }
        return Field25519(l0: limb(0), l1: limb(8), l2: limb(16), l3: limb(24))
    }

    static func + (a: Field25519, b: Field25519) -> Field25519 {
        let aLimbs = [a.l0, a.l1, a.l2, a.l3]
        let bLimbs = [b.l0, b.l1, b.l2, b.l3]
        var out = [UInt64](repeating: 0, count: 4)
        var carry: UInt64 = 0
        for i in 0..<4 {
            let (s1, o1) = aLimbs[i].addingReportingOverflow(bLimbs[i])
            let (s2, o2) = s1.addingReportingOverflow(carry)
            out[i] = s2
            carry = (o1 || o2) ? 1 : 0
        }
        if carry != 0 {
            out.append(carry)
        }
        return reduceWide(out)
    }

    static func - (a: Field25519, b: Field25519) -> Field25519 {
        subtractModP(a, b)
    }

    /// a - b mod p for fully reduced inputs.
    private static func subtractModP(_ a: Field25519, _ b: Field25519) -> Field25519 {
        var out = [UInt64](repeating: 0, count: 4)
        var borrow: UInt64 = 0
        let aLimbs = [a.l0, a.l1, a.l2, a.l3]
        let bLimbs = [b.l0, b.l1, b.l2, b.l3]
        for i in 0..<4 {
            let (d1, b1) = aLimbs[i].subtractingReportingOverflow(bLimbs[i])
            let (d2, b2) = d1.subtractingReportingOverflow(borrow)
            out[i] = d2
            borrow = (b1 || b2) ? 1 : 0
        }
        if borrow != 0 {
            // Add p back: the true value was negative by less than p.
            var carry: UInt64 = 0
            let pLimbs = [pLow, UInt64.max, UInt64.max, pHigh]
            for i in 0..<4 {
                let (s1, o1) = out[i].addingReportingOverflow(pLimbs[i])
                let (s2, o2) = s1.addingReportingOverflow(carry)
                out[i] = s2
                carry = (o1 || o2) ? 1 : 0
            }
        }
        return Field25519(l0: out[0], l1: out[1], l2: out[2], l3: out[3]).reduced()
    }

    static func * (a: Field25519, b: Field25519) -> Field25519 {
        let aLimbs = [a.l0, a.l1, a.l2, a.l3]
        let bLimbs = [b.l0, b.l1, b.l2, b.l3]
        var t = [UInt64](repeating: 0, count: 8)
        for i in 0..<4 {
            var carry: UInt64 = 0
            for j in 0..<4 {
                let (high, low) = aLimbs[i].multipliedFullWidth(by: bLimbs[j])
                let (s1, o1) = t[i + j].addingReportingOverflow(low)
                let (s2, o2) = s1.addingReportingOverflow(carry)
                t[i + j] = s2
                // The true column carry is high + o1 + o2; the whole column
                // is below 2^128, so that sum cannot exceed 2^64 - 1.
                carry = high &+ UInt64(o1 ? 1 : 0) &+ UInt64(o2 ? 1 : 0)
            }
            var k = i + 4
            while carry != 0 {
                if k == t.count {
                    t.append(carry)
                    break
                }
                let (sum, overflow) = t[k].addingReportingOverflow(carry)
                t[k] = sum
                carry = overflow ? 1 : 0
                k += 1
            }
        }
        return reduceWide(t)
    }

    /// Folds any little-endian limb array into [0, p) using 2^256 ≡ 38 and
    /// 2^255 ≡ 19 (mod p).
    private static func reduceWide(_ input: [UInt64]) -> Field25519 {
        var value = input
        while true {
            while value.count > 4 {
                var low = Array(value.prefix(4))
                let high = Array(value.dropFirst(4))
                var carry: UInt64 = 0
                for i in 0..<4 {
                    var add: UInt64 = 0
                    var addHigh: UInt64 = 0
                    if i < high.count {
                        (addHigh, add) = high[i].multipliedFullWidth(by: 38)
                    }
                    let (s1, o1) = low[i].addingReportingOverflow(add)
                    let (s2, o2) = s1.addingReportingOverflow(carry)
                    low[i] = s2
                    // addHigh <= 37 and the column stays well below 2^96, so
                    // addHigh + o1 + o2 cannot overflow.
                    carry = addHigh &+ UInt64(o1 ? 1 : 0) &+ UInt64(o2 ? 1 : 0)
                }
                value = carry == 0 ? low : low + [carry]
            }
            guard value[3] >> 63 != 0 else { break }
            // Fold bit 255: 2^255 ≡ 19 (mod p).
            value[3] &= 0x7FFF_FFFF_FFFF_FFFF
            var carry: UInt64 = 19
            for i in 0..<4 {
                let (sum, overflow) = value[i].addingReportingOverflow(carry)
                value[i] = sum
                carry = overflow ? 1 : 0
            }
            if carry != 0 {
                value.append(carry)
            }
        }
        // Final conditional subtractions: at most two for values below 2p.
        var result = Field25519(l0: value[0], l1: value[1], l2: value[2], l3: value[3])
        while !result.lessThanP {
            result = subtractModP(result, Field25519(l0: pLow, l1: UInt64.max,
                                                     l2: UInt64.max, l3: pHigh))
        }
        return result
    }

    private var lessThanP: Bool {
        if l3 != Self.pHigh { return l3 < Self.pHigh }
        if l2 != UInt64.max { return l2 < UInt64.max }
        if l1 != UInt64.max { return l1 < UInt64.max }
        return l0 < Self.pLow
    }

    private func reduced() -> Field25519 {
        Self.reduceWide(canonical)
    }

    private func squared() -> Field25519 { self * self }

    /// Inverse by Fermat: x^(p-2) = x^(2^255 - 21). The exponent is all ones
    /// except bits 4 and 2, so the multiply steps are the two skipped bits.
    func inverted() -> Field25519 {
        var result = Field25519.one
        for bit in stride(from: 254, through: 0, by: -1) {
            result = result.squared()
            if bit != 4 && bit != 2 {
                result = result * self
            }
        }
        return result
    }
}
