//
//  PopopxPresetNodesTests.swift
//  POPOPX Snapshots
//
//  Pins the runtime decoder of the build-time preset-node obfuscator against
//  the committed fallback payload and the cross-platform contract:
//  kind 0 = SMP, kind 1 = XFTP, "\n"-separated bare hostnames, 0/-2 failures.
//

import XCTest
@testable import POPOPX
@testable import POPOPXChat

final class PopopxPresetNodesTests: XCTestCase {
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

    func testSMPFallbackDecodesToPlaceholderHosts() {
        XCTAssertEqual(PopopxPresetNodes.hosts(.smp), smpPlaceholders)
    }

    func testXFTPFallbackDecodesToPlaceholderHosts() {
        XCTAssertEqual(PopopxPresetNodes.hosts(.xftp), xftpPlaceholders)
    }

    func testRoundtripJoinedPayload() {
        XCTAssertEqual(PopopxPresetNodes.joined(.smp), smpPlaceholders.joined(separator: "\n"))
        XCTAssertEqual(PopopxPresetNodes.joined(.xftp), xftpPlaceholders.joined(separator: "\n"))
    }

    func testDecodedHostsAreBareHostnames() {
        let allowed = CharacterSet(charactersIn: "abcdefghijklmnopqrstuvwxyz0123456789.-")
        for host in PopopxPresetNodes.hosts(.smp) + PopopxPresetNodes.hosts(.xftp) {
            XCTAssertTrue(host.unicodeScalars.allSatisfy(allowed.contains), host)
            XCTAssertTrue(host.contains("."), host)
            XCTAssertFalse(host.contains(":"), host)
            XCTAssertFalse(host.contains("/"), host)
        }
    }

    func testDecodeIsDeterministic() {
        XCTAssertEqual(PopopxPresetNodes.hosts(.smp), PopopxPresetNodes.hosts(.smp))
        XCTAssertEqual(PopopxPresetNodes.hosts(.xftp), PopopxPresetNodes.hosts(.xftp))
    }

    func testBufferTooSmallRefused() {
        var buffer = [CChar](repeating: 0, count: 8)
        let rc = buffer.withUnsafeMutableBufferPointer { pointer in
            popopx_preset_nodes_copy(0, pointer.baseAddress, pointer.count)
        }
        XCTAssertEqual(rc, -2)
        XCTAssertEqual(buffer, [CChar](repeating: 0, count: 8))
    }

    func testNullBufferRefused() {
        XCTAssertEqual(popopx_preset_nodes_copy(0, nil, 64), -2)
        XCTAssertEqual(popopx_preset_nodes_copy(0, nil, 0), -2)
    }

    func testUnknownKindRefused() {
        var buffer = [CChar](repeating: 0, count: 64)
        let rc = buffer.withUnsafeMutableBufferPointer { pointer in
            popopx_preset_nodes_copy(99, pointer.baseAddress, pointer.count)
        }
        XCTAssertEqual(rc, -1)
    }

    func testNonASCIIByteAbsentFromPlaceholders() {
        // The fallback payload is pure ASCII; a decoded non-ASCII byte would mean a
        // broken keystream or segment order.
        for host in PopopxPresetNodes.hosts(.smp) {
            XCTAssertTrue(host.utf8.allSatisfy { $0 < 0x80 }, host)
        }
    }
}
