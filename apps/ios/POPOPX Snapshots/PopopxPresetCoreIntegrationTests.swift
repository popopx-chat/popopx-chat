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
//  A local developer build can link a precompiled Haskell archive whose
//  Presets.hs was built with production literals while the tracked generated C
//  table stays at the committed placeholders (markers are 0). In that mixed
//  state effective_hosts carries the archive's non-placeholder rows, so assert
//  a non-empty list of valid scheme hosts instead of placeholder equality.
//

import Darwin
import Foundation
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

    private static let presetHostAllowed = CharacterSet(
        charactersIn: "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.-"
    )

    private func runtimeInjectedMarker(kind: Int32) -> Int32? {
        let name: String
        switch kind {
        case 0:
            name = "popopx_preset_nodes_smp_injected"
        case 1:
            name = "popopx_preset_nodes_xftp_injected"
        default:
            return nil
        }
        guard let address = dlsym(UnsafeMutableRawPointer(bitPattern: -2), name) else {
            return nil
        }
        return address.load(as: Int32.self)
    }

    private func usesPrecompiledArchiveHosts(kind: Int32, effective: [String]?) -> Bool {
        guard runtimeInjectedMarker(kind: kind) == 0,
              let effective,
              !effective.isEmpty else { return false }
        return effective.contains { !$0.hasSuffix(".invalid") }
    }

    private func isValidPresetHost(_ host: String, scheme: String) -> Bool {
        guard !host.isEmpty, host.utf8.count <= 253 else { return false }
        guard host.unicodeScalars.allSatisfy(Self.presetHostAllowed.contains) else { return false }
        let labels = host.split(separator: ".", omittingEmptySubsequences: false)
        guard labels.count >= 2,
              labels.allSatisfy({ !$0.isEmpty && $0.count <= 63 && !$0.hasPrefix("-") && !$0.hasSuffix("-") }),
              let url = URL(string: "\(scheme)://\(host)"),
              url.scheme == scheme,
              url.host?.lowercased() == host.lowercased(),
              url.user == nil,
              url.password == nil,
              url.port == nil,
              url.path.isEmpty,
              url.query == nil,
              url.fragment == nil else { return false }
        return true
    }

    private func assertValidEffectiveHostList(
        _ hosts: [String]?,
        scheme: String,
        file: StaticString = #filePath,
        line: UInt = #line
    ) {
        guard let hosts else {
            XCTFail("\(scheme) effective hosts unavailable", file: file, line: line)
            return
        }
        XCTAssertFalse(hosts.isEmpty, "\(scheme) effective host list is empty", file: file, line: line)
        for (index, host) in hosts.enumerated() {
            XCTAssertTrue(
                isValidPresetHost(host, scheme: scheme),
                "\(scheme) effective host[\(index)] is not a valid \(scheme):// preset host",
                file: file,
                line: line
            )
        }
    }

    func testEffectiveHostsMatchSwiftDecode() {
        let smp = effectiveHosts(kind: 0)
        let xftp = effectiveHosts(kind: 1)
        if usesPrecompiledArchiveHosts(kind: 0, effective: smp) {
            assertValidEffectiveHostList(smp, scheme: "smp")
        } else {
            XCTAssertEqual(smp, PopopxPresetNodes.hosts(.smp))
        }
        if usesPrecompiledArchiveHosts(kind: 1, effective: xftp) {
            assertValidEffectiveHostList(xftp, scheme: "xftp")
        } else {
            XCTAssertEqual(xftp, PopopxPresetNodes.hosts(.xftp))
        }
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
        let smp = effectiveHosts(kind: 0)
        let xftp = effectiveHosts(kind: 1)
        if usesPrecompiledArchiveHosts(kind: 0, effective: smp) {
            assertValidEffectiveHostList(smp, scheme: "smp")
        } else {
            XCTAssertEqual(smp, smpPlaceholders)
        }
        if usesPrecompiledArchiveHosts(kind: 1, effective: xftp) {
            assertValidEffectiveHostList(xftp, scheme: "xftp")
        } else {
            XCTAssertEqual(xftp, xftpPlaceholders)
        }
    }
}
