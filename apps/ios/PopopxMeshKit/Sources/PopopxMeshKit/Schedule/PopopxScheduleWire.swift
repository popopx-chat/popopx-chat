//
//  PopopxScheduleWire.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Reader and writer for `popopx.schedule.negotiate.v1`, the free/busy slot card two people — or a
//  person and a booking service — exchange over the existing message channel to agree on a time.
//
//  The card carries *only* slot ids, minute-aligned start instants and durations. No calendar title,
//  detail, attendee, location or event identifier is ever read from the local calendar or written to
//  the wire; the privacy badge on the rendered card is derived from `"retention":"zero"`, never
//  assumed.
//
//  Shape: a marker line, exactly like `::POPOPX_AGENT::v1`, so a producer may prefix a human
//  sentence and a receiver that has never seen the kind still shows readable text:
//
//      ::POPOPX_SCHEDULE::v1::{"round":"1","schema":"popopx.schedule.negotiate.v1",…}
//
//  Canonical JSON follows the table `PopopxAgentTaskWire` measured against Foundation: sorted keys,
//  no whitespace, `/` unescaped, control characters as lowercase `\u00xx`, no Unicode normalization.
//  Numbers on the wire are JSON strings (`"round":"1"`, `"start":"1796083200"`) for the same reason
//  `percent` is: both stacks parse to the same value without a float, NSNumber or Int32 detour.
//
//  Refusals are values: an unknown schema/state, an id outside `[A-Za-z0-9._-]`, a start that is not
//  minute-aligned or outside 2000…2100, a duration outside 5…480 minutes, more than 8 slots, or a
//  duplicate slot id makes the whole card plain text on the receiving side.
//

import CryptoKit
import Foundation

// MARK: - Proposal

public struct PopopxScheduleSlot: Equatable, Hashable, Sendable, Identifiable {
    public var id: String
    /// Unix seconds, UTC. Minute-aligned; both sides derive display time from this alone.
    public var start: Int
    public var minutes: Int

    public init(id: String, start: Int, minutes: Int) {
        self.id = id
        self.start = start
        self.minutes = minutes
    }
}

public struct PopopxScheduleProposal: Equatable, Hashable, Sendable {
    public enum State: String, CaseIterable, Sendable {
        /// A fresh set of candidate slots.
        case propose
        /// A reply that replaces the previous candidate set with the sender's own.
        case counter
    }

    public var threadId: String
    public var round: Int
    public var state: State
    public var slots: [PopopxScheduleSlot]
    /// The producer's own clock, carried unvalidated (display data, never ordering).
    public var updatedAt: String?
    /// `retention == "zero"` on the wire. Drives the privacy badge; never assumed.
    public var retentionZero: Bool

    public init(
        threadId: String,
        round: Int,
        state: State,
        slots: [PopopxScheduleSlot],
        updatedAt: String? = nil,
        retentionZero: Bool = true
    ) {
        self.threadId = threadId
        self.round = round
        self.state = state
        self.slots = slots
        self.updatedAt = updatedAt
        self.retentionZero = retentionZero
    }
}

// MARK: - Proposal wire

public enum PopopxScheduleWire {
    public static let marker = "::POPOPX_SCHEDULE::"
    public static let schemaVersion = "v1"
    public static let schemaIdentifier = "popopx.schedule.negotiate.v1"

    static let maximumLineCharacters = 4_096
    public static let maximumSlots = 8
    static let maximumRound = 999_999
    static let minimumStart = 946_684_800      // 2000-01-01T00:00:00Z
    static let maximumStart = 4_102_444_800    // 2100-01-01T00:00:00Z
    public static let minimumMinutes = 5
    public static let maximumMinutes = 480
    static let maximumThreadCharacters = 64
    static let maximumSlotIdCharacters = 32
    static let maximumUpdatedAtCharacters = 40

    // MARK: Entry points

    /// Parses the first `::POPOPX_SCHEDULE::v1` marker in a received message. nil means "not a card
    /// this build can draw"; the caller then shows ordinary text.
    public static func parseVisibleCard(in text: String) -> PopopxScheduleProposal? {
        guard let line = markerLine(in: text), line.count <= maximumLineCharacters else { return nil }
        let afterMarker = line.dropFirst(marker.count)
        let versionPrefix = schemaVersion + "::"
        guard afterMarker.hasPrefix(versionPrefix) else { return nil }
        let body = afterMarker.dropFirst(versionPrefix.count)
        guard !body.isEmpty, let data = body.data(using: .utf8) else { return nil }
        return parseBody(data)
    }

    /// The run from a card marker to the end of its line, so a human sentence may precede it. The
    /// booking reader passes its own marker; the schedule reader uses the default.
    static func markerLine(in text: String, marker needle: String? = nil) -> Substring? {
        guard let start = text.range(of: needle ?? marker) else { return nil }
        let newline = text[start.lowerBound...].firstIndex(where: { $0.isNewline })
        return text[start.lowerBound..<(newline ?? text.endIndex)]
    }

    public static func isScheduleCard(_ text: String) -> Bool { parseVisibleCard(in: text) != nil }

    /// The one-line message a producer sends. `isValid` should hold; the UI checks it before send so
    /// a receiver is never handed a body its own parser would refuse.
    public static func wireText(for proposal: PopopxScheduleProposal) -> String {
        marker + schemaVersion + "::" + String(decoding: canonicalBody(proposal), as: UTF8.self)
    }

    public static func isValid(_ proposal: PopopxScheduleProposal) -> Bool {
        guard isIdentifier(proposal.threadId, maximum: maximumThreadCharacters),
              (1...maximumRound).contains(proposal.round),
              !proposal.slots.isEmpty, proposal.slots.count <= maximumSlots
        else { return false }
        var seen = Set<String>()
        for slot in proposal.slots {
            guard isSlotValid(slot), seen.insert(slot.id).inserted else { return false }
        }
        if let updated = proposal.updatedAt {
            guard (1...maximumUpdatedAtCharacters).contains(updated.count) else { return false }
        }
        return true
    }

    // MARK: Canonical body

    /// Keys in the order Foundation's `.sortedKeys` emits them; optional fields are omitted.
    static let proposalKeys = ["retention", "round", "schema", "slots", "state", "thread", "updated"]

    public static func canonicalBody(_ proposal: PopopxScheduleProposal) -> Data {
        var out = Data()
        out.append(ascii("{"))
        var first = true
        func key(_ name: String) {
            if !first { out.append(ascii(",")) }
            first = false
            out.append(jsonLiteral(name))
            out.append(ascii(":"))
        }
        if proposal.retentionZero {
            key("retention"); appendJSONString("zero", to: &out)
        }
        key("round"); appendJSONString(String(proposal.round), to: &out)
        key("schema"); appendJSONString(schemaIdentifier, to: &out)
        key("slots")
        out.append(ascii("["))
        for (index, slot) in proposal.slots.enumerated() {
            if index > 0 { out.append(ascii(",")) }
            out.append(ascii("{"))
            out.append(jsonLiteral("id")); out.append(ascii(":"))
            appendJSONString(slot.id, to: &out)
            out.append(ascii(","))
            out.append(jsonLiteral("mins")); out.append(ascii(":"))
            appendJSONString(String(slot.minutes), to: &out)
            out.append(ascii(","))
            out.append(jsonLiteral("start")); out.append(ascii(":"))
            appendJSONString(String(slot.start), to: &out)
            out.append(ascii("}"))
        }
        out.append(ascii("]"))
        key("state"); appendJSONString(proposal.state.rawValue, to: &out)
        key("thread"); appendJSONString(proposal.threadId, to: &out)
        if let updated = proposal.updatedAt, !updated.isEmpty {
            key("updated"); appendJSONString(updated, to: &out)
        }
        out.append(ascii("}"))
        return out
    }

    // MARK: Parsing

    private static func parseBody(_ data: Data) -> PopopxScheduleProposal? {
        guard let object = try? JSONSerialization.jsonObject(with: data, options: []),
              let root = object as? [String: Any]
        else { return nil }
        guard let schema = root["schema"] as? String, schema == schemaIdentifier,
              let threadId = root["thread"] as? String,
              isIdentifier(threadId, maximum: maximumThreadCharacters),
              let roundText = root["round"] as? String, let round = parseRound(roundText),
              let stateText = root["state"] as? String,
              let state = PopopxScheduleProposal.State(rawValue: stateText),
              let rawSlots = root["slots"] as? [Any],
              !rawSlots.isEmpty, rawSlots.count <= maximumSlots
        else { return nil }

        var slots: [PopopxScheduleSlot] = []
        var seen = Set<String>()
        for entry in rawSlots {
            guard let object = entry as? [String: Any],
                  let id = object["id"] as? String,
                  isIdentifier(id, maximum: maximumSlotIdCharacters), seen.insert(id).inserted,
                  let minsText = object["mins"] as? String, let minutes = parseMinutes(minsText),
                  let startText = object["start"] as? String, let start = parseStart(startText)
            else { return nil }
            slots.append(PopopxScheduleSlot(id: id, start: start, minutes: minutes))
        }

        var updatedAt: String?
        if let raw = root["updated"] {
            guard let text = raw as? String,
                  (1...maximumUpdatedAtCharacters).contains(text.count)
            else { return nil }
            updatedAt = text
        }

        var retentionZero = false
        if let raw = root["retention"] {
            guard let text = raw as? String else { return nil }
            retentionZero = text == "zero"
        }

        return PopopxScheduleProposal(
            threadId: threadId, round: round, state: state, slots: slots,
            updatedAt: updatedAt, retentionZero: retentionZero
        )
    }

    // MARK: Field validation (shared with the receipt and the UI)

    static func isIdentifier(_ text: String, maximum: Int) -> Bool {
        guard (1...maximum).contains(text.count) else { return false }
        let allowed = CharacterSet(charactersIn:
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789._-")
        return text.unicodeScalars.allSatisfy { allowed.contains($0) }
    }

    static func isSlotValid(_ slot: PopopxScheduleSlot) -> Bool {
        isIdentifier(slot.id, maximum: maximumSlotIdCharacters)
            && (minimumStart...maximumStart).contains(slot.start)
            && slot.start % 60 == 0
            && (minimumMinutes...maximumMinutes).contains(slot.minutes)
    }

    /// Decimal text, no sign, at most six digits, value in 1…999 999.
    static func parseRound(_ text: String) -> Int? {
        guard (1...6).contains(text.count), text.allSatisfy(\.isNumber),
              let value = Int(text), (1...maximumRound).contains(value)
        else { return nil }
        return value
    }

    /// Decimal epoch seconds, 9…10 digits, minute-aligned, inside 2000…2100.
    static func parseStart(_ text: String) -> Int? {
        guard (9...10).contains(text.count), text.allSatisfy(\.isNumber),
              let value = Int(text), (minimumStart...maximumStart).contains(value),
              value % 60 == 0
        else { return nil }
        return value
    }

    /// Decimal minutes, 1…3 digits, value in 5…480.
    static func parseMinutes(_ text: String) -> Int? {
        guard (1...3).contains(text.count), text.allSatisfy(\.isNumber),
              let value = Int(text), (minimumMinutes...maximumMinutes).contains(value)
        else { return nil }
        return value
    }

    // MARK: Escaping (measured against Foundation; same table as PopopxAgentTaskWire)

    private static func ascii(_ text: String) -> Data { Data(text.utf8) }

    private static func jsonLiteral(_ key: String) -> Data {
        var out = Data([0x22]); appendEscaped(key, to: &out); out.append(0x22); return out
    }

    private static func appendJSONString(_ text: String, to out: inout Data) {
        out.append(0x22); appendEscaped(text, to: &out); out.append(0x22)
    }

    private static func appendEscaped(_ text: String, to out: inout Data) {
        for scalar in text.unicodeScalars {
            switch scalar.value {
            case 0x22: out.append(contentsOf: [0x5C, 0x22])
            case 0x5C: out.append(contentsOf: [0x5C, 0x5C])
            case 0x08: out.append(contentsOf: [0x5C, 0x62])
            case 0x0C: out.append(contentsOf: [0x5C, 0x66])
            case 0x09: out.append(contentsOf: [0x5C, 0x74])
            case 0x0A: out.append(contentsOf: [0x5C, 0x6E])
            case 0x0D: out.append(contentsOf: [0x5C, 0x72])
            case let code where code < 0x20:
                out.append(contentsOf: Array("\\u00\(hexDigit(code >> 4))\(hexDigit(code & 0x0F))".utf8))
            default:
                out.append(contentsOf: Array(String(scalar).utf8))
            }
        }
    }

    private static func hexDigit(_ nibble: UInt32) -> Character {
        nibble < 10 ? Character(UnicodeScalar(UInt8(0x30 + UInt8(nibble))))
            : Character(UnicodeScalar(UInt8(0x61 + UInt8(nibble - 10))))
    }
}

// MARK: - Receipt

/// One party's signed "I agree to this slot". Both parties sign the same slot after a proposal; a
/// card with both receipts is the double-signed record. The signature covers the canonical
/// nine-key body rebuilt from decoded values, never the envelope it arrived in.
public struct PopopxScheduleReceipt: Equatable, Sendable {
    public var threadId: String
    public var round: Int
    public var slotId: String
    public var start: Int
    public var minutes: Int
    /// ISO 8601 UTC, second precision (`2026-11-30T08:05:00Z`).
    public var at: String
    /// Unpadded base64url of the 32-byte Ed25519 public key.
    public var publicKey: String
    /// Unpadded base64url of the 64-byte signature.
    public var signature: String

    public init(
        threadId: String, round: Int, slotId: String, start: Int, minutes: Int,
        at: String, publicKey: String, signature: String
    ) {
        self.threadId = threadId
        self.round = round
        self.slotId = slotId
        self.start = start
        self.minutes = minutes
        self.at = at
        self.publicKey = publicKey
        self.signature = signature
    }

    public var slot: PopopxScheduleSlot {
        PopopxScheduleSlot(id: slotId, start: start, minutes: minutes)
    }
}

public enum PopopxScheduleReceiptWire {
    public static let marker = "::POPOPX_SCHEDULE_RCPT::"
    public static let schemaVersion = "v1"
    public static let schemaIdentifier = "popopx.schedule.receipt.v1"
    static let maximumLineCharacters = 4_096
    static let maximumAtCharacters = 40

    /// Sorted-key order; `sig` is excluded from the signed body and appended to the envelope.
    static let bodyKeys = ["at", "key", "mins", "round", "schema", "slot", "start", "thread"]
    static let envelopeKeys = ["at", "key", "mins", "round", "schema", "sig", "slot", "start", "thread"]

    public static func canonicalBody(
        threadId: String, round: Int, slotId: String, start: Int, minutes: Int,
        at: String, publicKey: String
    ) -> Data {
        var out = Data()
        out.append(ascii("{"))
        for (index, key) in bodyKeys.enumerated() {
            if index > 0 { out.append(ascii(",")) }
            out.append(jsonLiteral(key))
            out.append(ascii(":"))
            switch key {
            case "at": appendJSONString(at, to: &out)
            case "key": appendJSONString(publicKey, to: &out)
            case "mins": appendJSONString(String(minutes), to: &out)
            case "round": appendJSONString(String(round), to: &out)
            case "schema": appendJSONString(schemaIdentifier, to: &out)
            case "slot": appendJSONString(slotId, to: &out)
            case "start": appendJSONString(String(start), to: &out)
            case "thread": appendJSONString(threadId, to: &out)
            default: break
            }
        }
        out.append(ascii("}"))
        return out
    }

    /// Signs the canonical body with a 32-byte Ed25519 seed.
    public static func make(
        threadId: String, round: Int, slot: PopopxScheduleSlot, at: String, seed: Data
    ) -> PopopxScheduleReceipt? {
        guard seed.count == 32,
              PopopxScheduleWire.isIdentifier(
                threadId, maximum: PopopxScheduleWire.maximumThreadCharacters),
              (1...PopopxScheduleWire.maximumRound).contains(round),
              PopopxScheduleWire.isSlotValid(slot),
              (1...maximumAtCharacters).contains(at.count),
              let key = try? Curve25519.Signing.PrivateKey(rawRepresentation: seed)
        else { return nil }
        let publicKey = key.publicKey.rawRepresentation.base64URL
        let body = canonicalBody(
            threadId: threadId, round: round, slotId: slot.id, start: slot.start,
            minutes: slot.minutes, at: at, publicKey: publicKey
        )
        guard let signature = try? key.signature(for: body) else { return nil }
        return PopopxScheduleReceipt(
            threadId: threadId, round: round, slotId: slot.id, start: slot.start,
            minutes: slot.minutes, at: at, publicKey: publicKey, signature: signature.base64URL
        )
    }

    public static func verify(_ receipt: PopopxScheduleReceipt) -> Bool {
        guard PopopxScheduleWire.isIdentifier(
                receipt.threadId, maximum: PopopxScheduleWire.maximumThreadCharacters),
              (1...PopopxScheduleWire.maximumRound).contains(receipt.round),
              PopopxScheduleWire.isSlotValid(receipt.slot),
              (1...maximumAtCharacters).contains(receipt.at.count),
              let key = Data(base64URL: receipt.publicKey), key.count == 32,
              let signature = Data(base64URL: receipt.signature), signature.count == 64,
              let publicKey = try? Curve25519.Signing.PublicKey(rawRepresentation: key)
        else { return false }
        let body = canonicalBody(
            threadId: receipt.threadId, round: receipt.round, slotId: receipt.slotId,
            start: receipt.start, minutes: receipt.minutes, at: receipt.at,
            publicKey: receipt.publicKey
        )
        return publicKey.isValidSignature(signature, for: body)
    }

    public static func wireText(for receipt: PopopxScheduleReceipt) -> String {
        var out = Data()
        out.append(ascii("{"))
        for (index, key) in envelopeKeys.enumerated() {
            if index > 0 { out.append(ascii(",")) }
            out.append(jsonLiteral(key))
            out.append(ascii(":"))
            switch key {
            case "at": appendJSONString(receipt.at, to: &out)
            case "key": appendJSONString(receipt.publicKey, to: &out)
            case "mins": appendJSONString(String(receipt.minutes), to: &out)
            case "round": appendJSONString(String(receipt.round), to: &out)
            case "schema": appendJSONString(schemaIdentifier, to: &out)
            case "sig": appendJSONString(receipt.signature, to: &out)
            case "slot": appendJSONString(receipt.slotId, to: &out)
            case "start": appendJSONString(String(receipt.start), to: &out)
            case "thread": appendJSONString(receipt.threadId, to: &out)
            default: break
            }
        }
        out.append(ascii("}"))
        return marker + schemaVersion + "::" + String(decoding: out, as: UTF8.self)
    }

    /// A whole-string test: receipts are machine frames and must never be drawn, previewed or read
    /// aloud.
    public static func isReceiptText(_ text: String) -> Bool {
        text.trimmingCharacters(in: .whitespacesAndNewlines).hasPrefix(marker)
    }

    public static func parseReceipt(in text: String) -> PopopxScheduleReceipt? {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix(marker), trimmed.count <= maximumLineCharacters else { return nil }
        let afterMarker = trimmed.dropFirst(marker.count)
        let versionPrefix = schemaVersion + "::"
        guard afterMarker.hasPrefix(versionPrefix),
              let data = String(afterMarker.dropFirst(versionPrefix.count)).data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data, options: []),
              let root = object as? [String: Any],
              let schema = root["schema"] as? String, schema == schemaIdentifier,
              let threadId = root["thread"] as? String,
              let roundText = root["round"] as? String,
              let round = PopopxScheduleWire.parseRound(roundText),
              let slotId = root["slot"] as? String,
              let startText = root["start"] as? String,
              let start = PopopxScheduleWire.parseStart(startText),
              let minsText = root["mins"] as? String,
              let minutes = PopopxScheduleWire.parseMinutes(minsText),
              let at = root["at"] as? String, (1...maximumAtCharacters).contains(at.count),
              let publicKey = root["key"] as? String,
              let signature = root["sig"] as? String
        else { return nil }
        let receipt = PopopxScheduleReceipt(
            threadId: threadId, round: round, slotId: slotId, start: start, minutes: minutes,
            at: at, publicKey: publicKey, signature: signature
        )
        guard PopopxScheduleWire.isIdentifier(
                threadId, maximum: PopopxScheduleWire.maximumThreadCharacters),
              PopopxScheduleWire.isSlotValid(receipt.slot)
        else { return nil }
        return receipt
    }

    // MARK: Escaping (same table as the proposal body)

    private static func ascii(_ text: String) -> Data { Data(text.utf8) }

    private static func jsonLiteral(_ key: String) -> Data {
        var out = Data([0x22]); appendEscaped(key, to: &out); out.append(0x22); return out
    }

    private static func appendJSONString(_ text: String, to out: inout Data) {
        out.append(0x22); appendEscaped(text, to: &out); out.append(0x22)
    }

    private static func appendEscaped(_ text: String, to out: inout Data) {
        for scalar in text.unicodeScalars {
            switch scalar.value {
            case 0x22: out.append(contentsOf: [0x5C, 0x22])
            case 0x5C: out.append(contentsOf: [0x5C, 0x5C])
            case 0x08: out.append(contentsOf: [0x5C, 0x62])
            case 0x0C: out.append(contentsOf: [0x5C, 0x66])
            case 0x09: out.append(contentsOf: [0x5C, 0x74])
            case 0x0A: out.append(contentsOf: [0x5C, 0x6E])
            case 0x0D: out.append(contentsOf: [0x5C, 0x72])
            case let code where code < 0x20:
                out.append(contentsOf: Array("\\u00\(hexDigit(code >> 4))\(hexDigit(code & 0x0F))".utf8))
            default:
                out.append(contentsOf: Array(String(scalar).utf8))
            }
        }
    }

    private static func hexDigit(_ nibble: UInt32) -> Character {
        nibble < 10 ? Character(UnicodeScalar(UInt8(0x30 + UInt8(nibble))))
            : Character(UnicodeScalar(UInt8(0x61 + UInt8(nibble - 10))))
    }
}

// MARK: - Booking receipt

/// A booking service's confirmation card. Unsigned for now: the card's purpose is one-tap calendar
/// insertion from a service the user already talks to, and the frame is display data like an agent
/// task card. It carries no title, detail or location — the same privacy shape as a slot proposal.
public struct PopopxBookingReceipt: Equatable, Hashable, Sendable {
    public enum State: String, CaseIterable, Sendable {
        case confirmed
        case pending
        case cancelled
    }

    public var bookingId: String
    /// The booking service's display name. Not a calendar title.
    public var service: String
    public var start: Int
    public var minutes: Int
    public var state: State
    /// The producer's own clock, carried unvalidated.
    public var updatedAt: String?

    public init(
        bookingId: String, service: String, start: Int, minutes: Int,
        state: State, updatedAt: String? = nil
    ) {
        self.bookingId = bookingId
        self.service = service
        self.start = start
        self.minutes = minutes
        self.state = state
        self.updatedAt = updatedAt
    }
}

public enum PopopxBookingWire {
    public static let marker = "::POPOPX_BOOKING::"
    public static let schemaVersion = "v1"
    public static let schemaIdentifier = "popopx.booking.receipt.v1"
    static let maximumLineCharacters = 2_048
    static let maximumBookingCharacters = 64
    static let maximumServiceCharacters = 64
    static let maximumUpdatedAtCharacters = 40

    /// Keys in sorted order; optional fields are omitted.
    static let bookingKeys = ["booking", "mins", "schema", "service", "start", "state", "updated"]

    public static func parseVisibleCard(in text: String) -> PopopxBookingReceipt? {
        guard let line = PopopxScheduleWire.markerLine(
                in: text, marker: marker), line.count <= maximumLineCharacters
        else { return nil }
        let afterMarker = line.dropFirst(marker.count)
        let versionPrefix = schemaVersion + "::"
        guard afterMarker.hasPrefix(versionPrefix) else { return nil }
        let body = afterMarker.dropFirst(versionPrefix.count)
        guard !body.isEmpty, let data = body.data(using: .utf8) else { return nil }
        return parseBody(data)
    }

    public static func isBookingCard(_ text: String) -> Bool { parseVisibleCard(in: text) != nil }

    public static func wireText(for receipt: PopopxBookingReceipt) -> String {
        marker + schemaVersion + "::" + String(decoding: canonicalBody(receipt), as: UTF8.self)
    }

    public static func canonicalBody(_ receipt: PopopxBookingReceipt) -> Data {
        var out = Data()
        out.append(ascii("{"))
        var first = true
        func key(_ name: String) {
            if !first { out.append(ascii(",")) }
            first = false
            out.append(jsonLiteral(name))
            out.append(ascii(":"))
        }
        key("booking"); appendJSONString(receipt.bookingId, to: &out)
        key("mins"); appendJSONString(String(receipt.minutes), to: &out)
        key("schema"); appendJSONString(schemaIdentifier, to: &out)
        key("service"); appendJSONString(receipt.service, to: &out)
        key("start"); appendJSONString(String(receipt.start), to: &out)
        key("state"); appendJSONString(receipt.state.rawValue, to: &out)
        if let updated = receipt.updatedAt, !updated.isEmpty {
            key("updated"); appendJSONString(updated, to: &out)
        }
        out.append(ascii("}"))
        return out
    }

    private static func parseBody(_ data: Data) -> PopopxBookingReceipt? {
        guard let object = try? JSONSerialization.jsonObject(with: data, options: []),
              let root = object as? [String: Any],
              let schema = root["schema"] as? String, schema == schemaIdentifier,
              let bookingId = root["booking"] as? String,
              PopopxScheduleWire.isIdentifier(bookingId, maximum: maximumBookingCharacters),
              let service = root["service"] as? String,
              (1...maximumServiceCharacters).contains(service.count),
              let startText = root["start"] as? String,
              let start = PopopxScheduleWire.parseStart(startText),
              let minsText = root["mins"] as? String,
              let minutes = PopopxScheduleWire.parseMinutes(minsText),
              let stateText = root["state"] as? String,
              let state = PopopxBookingReceipt.State(rawValue: stateText)
        else { return nil }
        var updatedAt: String?
        if let raw = root["updated"] {
            guard let text = raw as? String,
                  (1...maximumUpdatedAtCharacters).contains(text.count)
            else { return nil }
            updatedAt = text
        }
        return PopopxBookingReceipt(
            bookingId: bookingId, service: service, start: start, minutes: minutes,
            state: state, updatedAt: updatedAt
        )
    }

    // MARK: Escaping (same table as the proposal body)

    private static func ascii(_ text: String) -> Data { Data(text.utf8) }

    private static func jsonLiteral(_ key: String) -> Data {
        var out = Data([0x22]); appendEscaped(key, to: &out); out.append(0x22); return out
    }

    private static func appendJSONString(_ text: String, to out: inout Data) {
        out.append(0x22); appendEscaped(text, to: &out); out.append(0x22)
    }

    private static func appendEscaped(_ text: String, to out: inout Data) {
        for scalar in text.unicodeScalars {
            switch scalar.value {
            case 0x22: out.append(contentsOf: [0x5C, 0x22])
            case 0x5C: out.append(contentsOf: [0x5C, 0x5C])
            case 0x08: out.append(contentsOf: [0x5C, 0x62])
            case 0x0C: out.append(contentsOf: [0x5C, 0x66])
            case 0x09: out.append(contentsOf: [0x5C, 0x74])
            case 0x0A: out.append(contentsOf: [0x5C, 0x6E])
            case 0x0D: out.append(contentsOf: [0x5C, 0x72])
            case let code where code < 0x20:
                out.append(contentsOf: Array("\\u00\(hexDigit(code >> 4))\(hexDigit(code & 0x0F))".utf8))
            default:
                out.append(contentsOf: Array(String(scalar).utf8))
            }
        }
    }

    private static func hexDigit(_ nibble: UInt32) -> Character {
        nibble < 10 ? Character(UnicodeScalar(UInt8(0x30 + UInt8(nibble))))
            : Character(UnicodeScalar(UInt8(0x61 + UInt8(nibble - 10))))
    }
}
