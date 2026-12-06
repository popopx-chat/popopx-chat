//
//  JSONRows.swift
//  MeshVec
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  envelope, announceOrder, announceShape, envelopeDecode, control.
//
//  The envelope codec is regenerated from the recorded inputs (id/kind/body/sentAt) through the
//  engine's own `encode`/`decodeEnvelope`, so the byte order, the refusal list and the re-encoding
//  of accepted documents are all derived. Two `announceOrder` rows are structural rather than
//  byte-compared because they record a per-process measurement: `ordering0` is a plain
//  JSONEncoder dictionary whose key order belongs to the process seed (checked for the same keys
//  once each, same values, same length, decodable), and `distinctOrderings` is the number of
//  orderings a run happened to see (checked positive, the way the Kotlin port reads it — this host
//  observed both 1 and 2 across runs). `sortedKeysForm` and `decodesFromSorted` are regenerated.
//  `envelopeDecode.*.in` rows are the probe documents themselves and are replayed as inputs; their
//  verdicts are derived.
//

import Foundation
@testable import PopopxMeshKit

enum JSONRows {
    // MARK: - envelope

    static func envelope(section: VectorSection) throws -> [(String, String)] {
        let stored = section.rows
        guard stored.count % 9 == 0 else {
            throw MeshVecFailure("envelope holds \(stored.count) rows, not a multiple of 9")
        }
        var rows: [(String, String)] = []
        for group in 0..<(stored.count / 9) {
            let base = group * 9
            guard let idBytes = dataFromHex(stored[base].value),
                  let kind = PopopxMeshEnvelope.Kind(rawValue: stored[base + 1].value),
                  let bodyBytes = dataFromHex(stored[base + 2].value),
                  let sentAt = UInt64(stored[base + 3].value) else {
                throw MeshVecFailure("envelope group \(group + 1) has an unusable input row")
            }
            let envelope = PopopxMeshEnvelope(
                id: String(decoding: idBytes, as: UTF8.self),
                sentAt: sentAt,
                kind: kind,
                body: String(decoding: bodyBytes, as: UTF8.self)
            )
            let encoded = PopopxMeshEngine.encode(envelope)
            let decoded = PopopxMeshEngine.decodeEnvelope(encoded)
            // The four input rows are the probe's inputs, replayed in canonical form (lowercase
            // hex, decimal sentAt); the five rows below them are derived from those inputs.
            rows.append(("envelope.in.idHex", hexString(idBytes)))
            rows.append(("envelope.in.kind", kind.rawValue))
            rows.append(("envelope.in.bodyHex", hexString(bodyBytes)))
            rows.append(("envelope.in.sentAt", String(sentAt)))
            rows.append(("envelope.utf8", String(decoding: encoded, as: UTF8.self)))
            rows.append(("envelope.hex", hexString(encoded)))
            rows.append(("envelope.roundTrip", decoded == envelope ? "equal" : "MISMATCH"))
            rows.append(("envelope.decodeGarbage", boolText(PopopxMeshEngine.decodeEnvelope(Data("{}".utf8)) == nil)))
            rows.append(("envelope.decodeNotOurShape", boolText(PopopxMeshEngine.decodeEnvelope(Data("[1,2]".utf8)) == nil)))
        }
        return rows
    }

    // MARK: - announceOrder

    private static func verifyOrdering0(_ text: String, fields: [String: String], sortedLength: Int) -> String {
        // The recorded text carries a literal "…x " separator in front of the JSON (the freeze's
        // own prefix); everything after it is the dictionary the mint encoded.
        guard let seam = text.range(of: "x ") else {
            return "structural check failed: no x separator in \(text.prefix(8))"
        }
        let json = String(text[seam.upperBound...])
        guard json.utf8.count == sortedLength else {
            return "structural check failed: length \(json.utf8.count), expected \(sortedLength)"
        }
        guard let data = json.data(using: .utf8),
              let decoded = try? JSONDecoder().decode([String: String].self, from: data) else {
            return "structural check failed: not a [String: String] document"
        }
        guard decoded == fields else { return "structural check failed: values differ" }
        for key in ["nickname", "pubkey", "signpub"] {
            let occurrences = json.components(separatedBy: "\"\(key)\":").count - 1
            guard occurrences == 1 else {
                return "structural check failed: \(key) occurs \(occurrences) times"
            }
        }
        return text
    }

    static func announceOrder(section: VectorSection) throws -> [(String, String)] {
        let fields = [
            "pubkey": String(repeating: "ab", count: 32),
            "nickname": "ada",
            "signpub": String(repeating: "cd", count: 32),
        ]
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        let sortedData = try encoder.encode(fields)

        // The frozen count is a per-process measurement, not a protocol fact: dictionary iteration
        // is seeded per process, so repeated runs on this host observed 1 and 2 distinct orderings.
        // The row is therefore verified the way the Kotlin port reads it — a positive measurement
        // of at least one ordering — instead of byte-compared. Four insertion orders are measured.
        var seen = Set<Data>()
        for order in [["pubkey", "nickname", "signpub"], ["signpub", "pubkey", "nickname"], ["nickname", "signpub", "pubkey"], ["pubkey", "signpub", "nickname"]] {
            var dictionary: [String: String] = [:]
            for key in order { dictionary[key] = fields[key] }
            seen.insert(try JSONEncoder().encode(dictionary))
        }

        let stored = section.rows
        let rawOrdering0 = stored.count > 1 ? (storageDecode(stored[1].value) ?? "<unreadable>") : ""
        let ordering0 = verifyOrdering0(rawOrdering0, fields: fields, sortedLength: sortedData.count)
        let rawDistinct = stored.isEmpty ? "<unreadable>" : (storageDecode(stored[0].value) ?? "<unreadable>")
        let distinctOrderings: String
        if let claimed = Int(rawDistinct), claimed >= 1, seen.count >= 1 {
            distinctOrderings = rawDistinct
        } else {
            distinctOrderings = "structural check failed: measured \(seen.count), stored \(rawDistinct)"
        }
        let decodes = (try? JSONDecoder().decode([String: String].self, from: sortedData)) != nil

        return [
            ("announce.distinctOrderings", distinctOrderings),
            ("announce.ordering0", ordering0),
            ("announce.sortedKeysForm", String(decoding: sortedData, as: UTF8.self)),
            ("announce.decodesFromSorted", boolText(decodes)),
        ]
    }

    // MARK: - announceShape

    static func announceShape(section: VectorSection) throws -> [(String, String)] {
        let names = ["pubkeyOnly", "pubkeyNickname", "allThree", "emptyNickname", "unknownKey"]
        let stored = section.rows
        guard stored.count == names.count * 2 else {
            throw MeshVecFailure("announceShape holds \(stored.count) rows, \(names.count * 2) expected")
        }
        var rows: [(String, String)] = []
        for (index, name) in names.enumerated() {
            guard let bytes = dataFromHex(stored[index * 2].value) else {
                throw MeshVecFailure("announceShape.\(name).bytes is not hex")
            }
            let decoded = PopopxMeshPacket.decode(bytes)
            let reencoded: String
            if let decoded, let padded = decoded.encoded(padded: true) {
                reencoded = hexString(padded)
            } else {
                reencoded = "nil"
            }
            rows.append(("announceShape.\(name).bytes", reencoded))
            rows.append(("announceShape.\(name).decodes", boolText(decoded != nil)))
        }
        return rows
    }

    // MARK: - envelopeDecode

    static func envelopeDecode(section: VectorSection) -> [(String, String)] {
        let stored = section.rows
        var rows: [(String, String)] = []
        var index = 0
        while index + 1 < stored.count {
            let inputLabel = stripDuplicateSuffix(stored[index].label)
            let verdictLabel = stripDuplicateSuffix(stored[index + 1].label)
            guard inputLabel.hasSuffix(".in"),
                  verdictLabel == String(inputLabel.dropLast(3)) else {
                rows.append((verdictLabel, "label pair out of shape: \(stored[index].label), \(stored[index + 1].label)"))
                index += 2
                continue
            }
            guard let bytes = dataFromHex(stored[index].value) else {
                rows.append((inputLabel, "input row is not hex"))
                rows.append((verdictLabel, "input row is not hex"))
                index += 2
                continue
            }
            // The document is the probe's input, replayed; the verdict is derived.
            rows.append((inputLabel, stored[index].value))
            if let decoded = PopopxMeshEngine.decodeEnvelope(bytes) {
                let reencoded = String(decoding: PopopxMeshEngine.encode(decoded), as: UTF8.self)
                rows.append((verdictLabel, "ok->" + reencoded))
            } else {
                rows.append((verdictLabel, "nil"))
            }
            index += 2
        }
        return rows
    }

    // MARK: - control

    private static func verdictOf(_ text: String) -> String {
        let head = String(text.prefix(24))
        if let frame = PopopxMeshControlFrame(text) {
            return "\(head) len=\(text.count) -> type=\(frame.messageType.rawValue) bytes=\(hexString(frame.payload))"
        }
        return "\(head) len=\(text.count) -> nil"
    }

    static func control() -> [(String, String)] {
        // The seven frames the mint probed, in the order the rows hold them: three accepted, four
        // refused. The row labels carry which verdict is expected; the verdicts are derived.
        let probes: [(label: String, text: String)] = [
            ("control.accept", "SYS_POPOPX_REQ:popopx:/invite#abc:def"),
            ("control.accept", "SYS_POPOPX_ACK:" + String(repeating: "0a", count: 32)),
            ("control.reject", "SYS_POPOPX_ACK:tooshort"),
            ("control.accept", "BLE_ACK:msg-42"),
            ("control.reject", "BLE_ACK:"),
            ("control.reject", "BLE_ACK:" + String(repeating: "x", count: 129)),
            ("control.reject", "not a frame"),
        ]
        return probes.map { ($0.label, verdictOf($0.text)) }
    }
}
