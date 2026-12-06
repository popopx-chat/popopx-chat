//
//  VectorFile.swift
//  MeshVec
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Reads the frozen Kotlin vector freeze (PopopxMeshSwiftVectors.kt) and renders values back into
//  the same storage encoding it uses, so a Swift-derived value can be compared with the frozen row
//  byte for byte. The file is an input: nothing here writes to it.
//

import Foundation

struct VectorRow {
    let label: String
    let value: String
}

struct VectorSection {
    let name: String
    let rows: [VectorRow]
}

struct MeshVecFailure: Error, CustomStringConvertible {
    let message: String

    init(_ message: String) { self.message = message }

    var description: String { message }
}

// MARK: - Parsing

/// Extracts the 19 `private val <section>: List<Pair<String, String>> = listOf(...)` blocks, in file
/// order. Labels and values never contain a quote, a backslash or a dollar sign — that is the
/// freeze's own storage rule, which is why the row grammar can be this small.
func parseVectorFile(at path: String) throws -> [VectorSection] {
    let text: String
    do {
        text = try String(contentsOfFile: path, encoding: .utf8)
    } catch {
        throw MeshVecFailure("cannot read \(path): \(error)")
    }
    var sections: [VectorSection] = []
    var currentName: String?
    var currentRows: [VectorRow] = []

    func flush() {
        if let name = currentName {
            sections.append(VectorSection(name: name, rows: currentRows))
        }
        currentRows = []
    }

    for rawLine in text.split(separator: "\n", omittingEmptySubsequences: false) {
        let line = String(rawLine).trimmingCharacters(in: .whitespacesAndNewlines)
        if let name = sectionName(of: line) {
            flush()
            currentName = name
            continue
        }
        if let row = row(of: line) {
            currentRows.append(row)
        }
    }
    flush()
    return sections
}

private func sectionName(of line: String) -> String? {
    let prefix = "private val "
    let suffix = ": List<Pair<String, String>> ="
    guard line.hasPrefix(prefix), line.hasSuffix(suffix) else { return nil }
    let name = line.dropFirst(prefix.count).dropLast(suffix.count)
    guard !name.isEmpty,
          name.allSatisfy({ $0.isLetter || $0.isNumber || $0 == "_" }) else { return nil }
    return String(name)
}

private func row(of line: String) -> VectorRow? {
    guard line.hasPrefix("\"") else { return nil }
    let trailing = "\","
    guard line.hasSuffix(trailing) else { return nil }
    // Drop the opening quote and the trailing `",`, then split on the one `" to "` seam.
    let inner = line.dropFirst().dropLast(trailing.count)
    guard let seam = inner.range(of: "\" to \"") else { return nil }
    let label = String(inner[inner.startIndex..<seam.lowerBound])
    let value = String(inner[seam.upperBound...])
    guard !label.contains("\""), !value.contains("\"") else { return nil }
    return VectorRow(label: label, value: value)
}

/// A repeated base label gets `#2`, `#3`... in the freeze; the tool computes base labels and the
/// comparison strips the suffix from the stored side.
func stripDuplicateSuffix(_ label: String) -> String {
    var digits = 0
    var index = label.endIndex
    while index > label.startIndex {
        let previous = label.index(before: index)
        let character = label[previous]
        guard character.isNumber else { break }
        digits += 1
        index = previous
    }
    guard digits > 0, index > label.startIndex else { return label }
    let hash = label.index(before: index)
    guard label[hash] == "#" else { return label }
    return String(label[label.startIndex..<hash])
}

// MARK: - Storage encoding

/// The freeze stores a value verbatim only when every scalar is printable ASCII (0x20...0x7e) and
/// none of them is a quote, a backslash or a dollar sign; anything else becomes `%` plus the hex of
/// its UTF-8 bytes. The empty string is printable by that rule and stays verbatim.
func storageEncode(_ text: String) -> String {
    let bytes = Array(text.utf8)
    var verbatim = true
    for byte in bytes {
        if byte < 0x20 || byte > 0x7e || byte == 0x22 || byte == 0x5c || byte == 0x24 {
            verbatim = false
            break
        }
    }
    if verbatim { return text }
    return "%" + hexString(bytes)
}

func storageDecode(_ stored: String) -> String? {
    guard stored.hasPrefix("%") else { return stored }
    guard let bytes = dataFromHex(String(stored.dropFirst())) else { return nil }
    return String(decoding: bytes, as: UTF8.self)
}

// MARK: - Bytes and text

func hexString(_ data: some DataProtocol) -> String {
    let alphabet = Array("0123456789abcdef")
    var characters: [Character] = []
    characters.reserveCapacity(data.count * 2)
    for byte in data {
        characters.append(alphabet[Int(byte >> 4)])
        characters.append(alphabet[Int(byte & 0x0f)])
    }
    return String(characters)
}

func dataFromHex(_ hex: String) -> Data? {
    let utf8 = Array(hex.utf8)
    guard utf8.count % 2 == 0 else { return nil }
    var bytes: [UInt8] = []
    bytes.reserveCapacity(utf8.count / 2)
    var high: UInt8?
    for character in utf8 {
        let nibble: UInt8
        switch character {
        case 0x30...0x39: nibble = character - 0x30
        case 0x61...0x66: nibble = character - 0x57
        case 0x41...0x46: nibble = character - 0x37
        default: return nil
        }
        if let head = high {
            bytes.append(head << 4 | nibble)
            high = nil
        } else {
            high = nibble
        }
    }
    guard high == nil else { return nil }
    return Data(bytes)
}

func boolText(_ value: Bool) -> String { value ? "true" : "false" }

/// `String(describing:)` of whatever was thrown, which is the wording the freeze recorded for a
/// Swift error value.
func errorText(_ error: Error) -> String { String(describing: error) }

/// The tool's `probe`: the call was expected to throw, so its own success is the surprise.
func probe(_ surprise: String, _ body: () throws -> Void) -> String {
    do {
        try body()
        return surprise
    } catch {
        return errorText(error)
    }
}

/// The tool's `probeOk`: a success is the expected outcome.
func probeOk(_ accepted: String, _ body: () throws -> Void) -> String {
    do {
        try body()
        return accepted
    } catch {
        return errorText(error)
    }
}
