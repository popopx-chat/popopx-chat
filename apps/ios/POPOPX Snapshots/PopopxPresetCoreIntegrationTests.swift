//
//  PopopxPresetCoreIntegrationTests.swift
//  POPOPX Snapshots
//
//  Pins the Haskell-core consumption seam: popopx_chat_preset_effective_hosts
//  (a `foreign export` from Presets-consuming Haskell code) must return the
//  same host list the C decoder exposes to Swift, and must honour the same
//  buffer contract. In fallback builds both lists are the 13/5 committed
//  placeholders; in fixture builds both lists are the injected hosts, which
//  proves the Haskell side consumed the injected data instead of any literal
//  table compiled into the static library.
//

import XCTest
@testable import POPOPX
@testable import POPOPXChat

final class PopopxPresetCoreIntegrationTests: XCTestCase {
    // Mirrors scripts/preset-nodes/generate.py FALLBACK, which mirrors Presets.hs.
    private let smpPlaceholders = [
        "smp1.example.invalid", "smp2.example.invalid", "smp3.example.invalid",
        "smp4.example.invalid", "smp5.example.invalid", "smp6.example.invalid",
        "smp7.example.invalid", "smp8.example.invalid",
        "s1.example.invalid", "s2.example.invalid", "s3.example.invalid",
        "s4.example.invalid", "s5.example.invalid",
    ]
    private let xftpPlaceholders = [
        "xftp1.example.invalid", "xftp6.example.invalid", "xftp8.example.invalid",
        "x1.example.invalid", "x2.example.invalid",
    ]

    private func effectiveHosts(kind: Int32) -> [String]? {
        var capacity = 8192
        while capacity <= 1 << 20 {
            var buffer = [CChar](repeating: 0, count: capacity)
            let rc = buffer.withUnsafeMutableBufferPointer { pointer in
                popopx_chat_preset_effective_hosts(kind, pointer.baseAddress, pointer.count)
            }
            switch rc {
            case 0:
                return String(cString: buffer).split(separator: "\n").map(String.init)
            case -2:
                capacity *= 8
            default:
                return nil
            }
        }
        return nil
    }

    func testEffectiveHostsMatchSwiftDecode() {
        let smp = effectiveHosts(kind: 0)
        let xftp = effectiveHosts(kind: 1)
        print("effective-smp-hosts: \(smp ?? [])")
        print("effective-xftp-hosts: \(xftp ?? [])")
        XCTAssertEqual(smp, PopopxPresetNodes.hosts(.smp))
        XCTAssertEqual(xftp, PopopxPresetNodes.hosts(.xftp))
    }

    func testEffectiveHostsBufferContract() {
        XCTAssertEqual(popopx_chat_preset_effective_hosts(0, nil, 0), -2)
        XCTAssertEqual(popopx_chat_preset_effective_hosts(0, nil, 8192), -2)
        var small = [CChar](repeating: 0, count: 4)
        XCTAssertEqual(popopx_chat_preset_effective_hosts(0, &small, small.count), -2)
        XCTAssertEqual(popopx_chat_preset_effective_hosts(99, &small, small.count), -1)
    }

    func testEffectiveHostsPinFallbackPlaceholders() {
        // Without an injected env the effective rows must stay item-identical to
        // the static literals; only equality against both the C decode and the
        // literal placeholders proves nothing was dropped or reordered.
        XCTAssertEqual(effectiveHosts(kind: 0), smpPlaceholders)
        XCTAssertEqual(effectiveHosts(kind: 1), xftpPlaceholders)
    }
}
