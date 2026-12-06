//
//  main.swift
//  MeshVec
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  MeshVec --check <PopopxMeshSwiftVectors.kt> [--emit <out.txt>]
//
//  Re-derives every frozen row from the same inputs the vectors were minted from and compares the
//  result with the stored value under the freeze's own storage encoding. Exits nonzero on any drift.
//
//  Section-by-section honesty note (also in the report):
//    * Regenerated from inputs: noise, identity, xxEmpty, xxPayload, xxFail, session, window,
//      packet, packetBad, decode, pad, envelope, envelopeDecode, control, announceShape, fragment,
//      gcs, config. The two XX sections rebuild the pinned ephemerals through the library's test
//      hook, so message bytes, hashes and transport frames are computed, never echoed.
//    * Replayed bytes, derived verdicts: announceOrder. `announce.ordering0` is a plain
//      JSONEncoder dictionary whose key order belongs to the process seed, and
//      `announce.distinctOrderings` is a process measurement (this host saw both 1 and 2), so
//      those two rows are verified structurally (same three keys once each, same values, count
//      positive — the way the Kotlin port reads them) instead of byte-compared;
//      `sortedKeysForm` and `decodesFromSorted` are regenerated.
//
//  Exit codes: 0 = all rows match, 1 = drift, 2 = usage error.
//

import Foundation

let status = MeshVecMain.run(arguments: Array(CommandLine.arguments.dropFirst()))
exit(status)

enum MeshVecMain {
    static func run(arguments: [String]) -> Int32 {
        var checkPath: String?
        var emitPath: String?
        var index = 0
        while index < arguments.count {
            switch arguments[index] {
            case "--check":
                index += 1
                guard index < arguments.count else { return usage("--check needs a path") }
                checkPath = arguments[index]
            case "--emit":
                index += 1
                guard index < arguments.count else { return usage("--emit needs a path") }
                emitPath = arguments[index]
            default:
                return usage("unknown argument \(arguments[index])")
            }
            index += 1
        }
        guard let checkPath else {
            return usage("missing --check <path-to-PopopxMeshSwiftVectors.kt>")
        }
        do {
            return try check(path: checkPath, emitPath: emitPath)
        } catch {
            print("MESHVEC ERROR: \(error)")
            return 1
        }
    }

    private static func usage(_ message: String) -> Int32 {
        print("MESHVEC USAGE: \(message)")
        print("MESHVEC USAGE: MeshVec --check <PopopxMeshSwiftVectors.kt> [--emit <out.txt>]")
        return 2
    }

    private static func check(path: String, emitPath: String?) throws -> Int32 {
        let sections = try parseVectorFile(at: path)
        let rowCount = sections.reduce(0) { $0 + $1.rows.count }
        guard sections.count == 19, rowCount == 605 else {
            print("MESHVEC MISMATCH: parsed \(sections.count) sections, \(rowCount) rows, expected 19, 605")
            return 1
        }
        let byName = Dictionary(uniqueKeysWithValues: sections.map { ($0.name, $0) })

        var mismatches = 0
        var emitted: [String] = []
        for section in sections {
            let computed: [(String, String)]
            do {
                computed = try computedRows(for: section, all: byName)
            } catch {
                for row in section.rows {
                    print("MESHVEC MISMATCH \(section.name).\(row.label): expected \(row.value) got <driver failed: \(error)>")
                    emitted.append("\(section.name).\(row.label) = \(row.value)")
                    mismatches += 1
                }
                continue
            }

            let report = compare(section: section, computed: computed)
            mismatches += report.mismatches
            emitted.append(contentsOf: report.emitted)
        }

        if let emitPath {
            let document = emitted.joined(separator: "\n") + "\n"
            do {
                try document.write(toFile: emitPath, atomically: true, encoding: .utf8)
            } catch {
                throw MeshVecFailure("cannot write \(emitPath): \(error)")
            }
        }

        if mismatches > 0 { return 1 }
        print("MESHVEC OK: 19 sections, 605 rows")
        return 0
    }

    private static func compare(section: VectorSection, computed: [(String, String)]) -> (mismatches: Int, emitted: [String]) {
        var mismatches = 0
        var emitted: [String] = []
        let stored = section.rows
        let limit = max(stored.count, computed.count)
        for index in 0..<limit {
            if index >= computed.count {
                let row = stored[index]
                print("MESHVEC MISMATCH \(section.name).\(row.label): expected \(row.value) got <no computed row>")
                emitted.append("\(section.name).\(row.label) = \(row.value)")
                mismatches += 1
                continue
            }
            let expectedLabel = stripDuplicateSuffix(index < stored.count ? stored[index].label : computed[index].0)
            let (computedLabel, computedText) = computed[index]
            let encoded = storageEncode(computedText)
            if index >= stored.count {
                print("MESHVEC MISMATCH \(section.name).\(computedLabel): expected <absent> got \(encoded)")
                mismatches += 1
                continue
            }
            let row = stored[index]
            if expectedLabel != computedLabel {
                print("MESHVEC MISMATCH \(section.name).\(row.label): expected \(row.value) got <row \(computedLabel) at this position>")
                emitted.append("\(section.name).\(row.label) = \(row.value)")
                mismatches += 1
                continue
            }
            emitted.append("\(section.name).\(row.label) = \(row.value)")
            if encoded != row.value {
                print("MESHVEC MISMATCH \(section.name).\(row.label): expected \(row.value) got \(encoded)")
                mismatches += 1
            }
        }
        return (mismatches, emitted)
    }

    private static func computedRows(for section: VectorSection, all: [String: VectorSection]) throws -> [(String, String)] {
        switch section.name {
        case "noise": return NoiseRows.noise()
        case "identity": return try NoiseRows.identity()
        case "xxEmpty":
            return try NoiseRows.xx(
                payload1: "",
                payload2: "",
                payload3: "",
                transport: "hello popopx mesh"
            )
        case "xxPayload":
            return try NoiseRows.xx(
                payload1: "SYS_POPOPX_ACK:" + String(repeating: "0a", count: 32),
                payload2: "announce",
                payload3: "BLE_ACK:message-1",
                transport: "{\"body\":\"x\",\"id\":\"y\",\"kind\":\"text\",\"sentAt\":1795614944000}"
            )
        case "xxFail": return try NoiseRows.xxFail()
        case "session": return try NoiseRows.session()
        case "window": return NoiseRows.window()
        case "packet": return try PacketRows.packet()
        case "packetBad": return try PacketRows.packetBad()
        case "decode": return try PacketRows.decode(all: all)
        case "pad": return PacketRows.pad()
        case "envelope": return try JSONRows.envelope(section: section)
        case "announceOrder": return try JSONRows.announceOrder(section: section)
        case "announceShape": return try JSONRows.announceShape(section: section)
        case "envelopeDecode": return JSONRows.envelopeDecode(section: section)
        case "control": return JSONRows.control()
        case "fragment": return try WireRows.fragment()
        case "gcs": return try WireRows.gcs()
        case "config": return WireRows.config()
        default:
            throw MeshVecFailure("unknown section \(section.name)")
        }
    }
}
