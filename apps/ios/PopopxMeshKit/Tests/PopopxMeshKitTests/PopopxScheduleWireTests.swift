//
//  PopopxScheduleWireTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The `popopx.schedule.negotiate.v1` contract from the receiver's side: what must parse, what must
//  be refused, and the exact bytes a second implementation has to reproduce. The pinned literals here
//  are mirrored byte-for-byte in the Kotlin `PopopxScheduleWireTest`, so an encoder that sorts a key
//  differently, escapes `/`, renders `start` as a JSON number, or admits a slot the other side refuses
//  fails on one side of the wire even when each side round-trips against itself.
//
//  The receipt tests pin an Ed25519 key and signature derived from the seed `00 01 … 1f`. Both stacks
//  (`CryptoKit` here, BouncyCastle in Kotlin) must produce these same 32/64 bytes.
//

import Foundation
import Testing

@testable import PopopxMeshKit

@Suite("PopopxScheduleWire")
struct PopopxScheduleWireTests {
    private static let marker = "::POPOPX_SCHEDULE::"

    private static func proposal() -> PopopxScheduleProposal {
        PopopxScheduleProposal(
            threadId: "sched-4b91",
            round: 1,
            state: .propose,
            slots: [
                .init(id: "s1", start: 1_796_083_200, minutes: 30),
                .init(id: "s2", start: 1_796_117_400, minutes: 60),
                .init(id: "s3", start: 1_796_140_800, minutes: 45),
            ],
            updatedAt: "2026-11-30T08:00:00Z",
            retentionZero: true
        )
    }

    private static let proposalBody = #"{"retention":"zero","round":"1","schema":"popopx.schedule.negotiate.v1","slots":[{"id":"s1","mins":"30","start":"1796083200"},{"id":"s2","mins":"60","start":"1796117400"},{"id":"s3","mins":"45","start":"1796140800"}],"state":"propose","thread":"sched-4b91","updated":"2026-11-30T08:00:00Z"}"#

    private static func counter() -> PopopxScheduleProposal {
        PopopxScheduleProposal(
            threadId: "sched-4b91",
            round: 2,
            state: .counter,
            slots: [
                .init(id: "c1", start: 1_796_205_600, minutes: 30),
                .init(id: "c2", start: 1_796_047_200, minutes: 15),
            ],
            retentionZero: false
        )
    }

    private static let counterBody = #"{"round":"2","schema":"popopx.schedule.negotiate.v1","slots":[{"id":"c1","mins":"30","start":"1796205600"},{"id":"c2","mins":"15","start":"1796047200"}],"state":"counter","thread":"sched-4b91"}"#

    // MARK: Canonical bytes

    @Test func proposalBodyIsPinned() {
        let body = PopopxScheduleWire.canonicalBody(Self.proposal())
        #expect(String(decoding: body, as: UTF8.self) == Self.proposalBody)
    }

    @Test func counterBodyIsPinned() {
        let body = PopopxScheduleWire.canonicalBody(Self.counter())
        #expect(String(decoding: body, as: UTF8.self) == Self.counterBody)
    }

    @Test func wireTextIsMarkerVersionAndBody() {
        let text = PopopxScheduleWire.wireText(for: Self.proposal())
        #expect(text == Self.marker + "v1::" + Self.proposalBody)
    }

    // MARK: Round trips

    @Test func proposalRoundTrips() throws {
        let parsed = try #require(
            PopopxScheduleWire.parseVisibleCard(in: PopopxScheduleWire.wireText(for: Self.proposal()))
        )
        #expect(parsed == Self.proposal())
        #expect(parsed.retentionZero)
        #expect(parsed.state == .propose)
        #expect(parsed.slots.count == 3)
    }

    @Test func counterRoundTrips() throws {
        let parsed = try #require(
            PopopxScheduleWire.parseVisibleCard(in: PopopxScheduleWire.wireText(for: Self.counter()))
        )
        #expect(parsed == Self.counter())
        #expect(!parsed.retentionZero)
        #expect(parsed.updatedAt == nil)
        #expect(parsed.state == .counter)
    }

    @Test func validFixturesPassLocalValidation() {
        #expect(PopopxScheduleWire.isValid(Self.proposal()))
        #expect(PopopxScheduleWire.isValid(Self.counter()))
    }

    @Test func escapesRoundTripAndStayLowercaseHex() throws {
        var proposal = Self.counter()
        proposal.updatedAt = "quote \" ctl \u{01} unicode é 中 slash / raw"
        let body = String(decoding: PopopxScheduleWire.canonicalBody(proposal), as: UTF8.self)
        #expect(body.contains(#"ctl \u0001"#))
        #expect(body.contains("slash / raw"))
        #expect(!body.contains(#"\/"#))
        let parsed = try #require(
            PopopxScheduleWire.parseVisibleCard(in: PopopxScheduleWire.wireText(for: proposal))
        )
        #expect(parsed.updatedAt == proposal.updatedAt)
    }

    @Test func humanSentenceBeforeMarkerIsTolerated() throws {
        let wire = PopopxScheduleWire.wireText(for: Self.proposal())
        let parsed = try #require(
            PopopxScheduleWire.parseVisibleCard(in: "Can you make any of these?\n\(wire)\ntrailing")
        )
        #expect(parsed == Self.proposal())
    }

    @Test func plainTextIsNotACard() {
        #expect(!PopopxScheduleWire.isScheduleCard("just a sentence"))
        #expect(!PopopxScheduleWire.isScheduleCard(""))
        #expect(PopopxScheduleWire.isScheduleCard(Self.marker + "v1::" + Self.proposalBody))
    }

    // MARK: Refusals

    private static func refuses(_ body: String, sourceLocation: SourceLocation = #_sourceLocation) {
        #expect(
            PopopxScheduleWire.parseVisibleCard(in: marker + "v1::" + body) == nil,
            sourceLocation: sourceLocation
        )
    }

    @Test func refusesUnknownSchemaStateAndVersion() {
        Self.refuses(Self.proposalBody.replacingOccurrences(
            of: "\"schema\":\"popopx.schedule.negotiate.v1\"",
            with: "\"schema\":\"popopx.schedule.negotiate.v2\""))
        Self.refuses(Self.proposalBody.replacingOccurrences(
            of: "\"state\":\"propose\"", with: "\"state\":\"accepted\""))
        Self.refuses(Self.proposalBody.replacingOccurrences(
            of: "\"thread\":\"sched-4b91\"", with: "\"thread\":\"bad thread\""))
        #expect(PopopxScheduleWire.parseVisibleCard(
            in: Self.marker + "v2::" + Self.proposalBody) == nil)
    }

    @Test func refusesBadRound() {
        for bad in ["0", "1000000", "12x", "-1", "0000001"] {
            Self.refuses(Self.proposalBody.replacingOccurrences(
                of: "\"round\":\"1\"", with: "\"round\":\"\(bad)\""))
        }
    }

    @Test func refusesBadSlots() {
        // Empty set.
        Self.refuses(Self.proposalBody.replacingOccurrences(
            of: #""slots":[{"id":"s1","mins":"30","start":"1796083200"},{"id":"s2","mins":"60","start":"1796117400"},{"id":"s3","mins":"45","start":"1796140800"}]"#,
            with: "\"slots\":[]"))
        // Duplicate slot id.
        Self.refuses(Self.proposalBody.replacingOccurrences(
            of: "\"id\":\"s2\"", with: "\"id\":\"s1\""))
        // Ids outside the wire charset.
        Self.refuses(Self.proposalBody.replacingOccurrences(
            of: "\"id\":\"s2\"", with: "\"id\":\"bad id\""))
        // Durations outside 5…480, or non-decimal.
        for bad in ["0", "481", "4", "abc", ""] {
            Self.refuses(Self.proposalBody.replacingOccurrences(
                of: "\"mins\":\"60\"", with: "\"mins\":\"\(bad)\""))
        }
        // Starts that are not minute-aligned, before 2000, or after 2100.
        for bad in ["1796083261", "1", "9999999999", "17960832000", "abc"] {
            Self.refuses(Self.proposalBody.replacingOccurrences(
                of: "\"start\":\"1796083200\"", with: "\"start\":\"\(bad)\""))
        }
    }

    @Test func refusesMoreThanMaximumSlots() {
        let slots = (0...PopopxScheduleWire.maximumSlots)
            .map { #"{"id":"s\#($0)","mins":"30","start":"1796083200"}"# }
            .joined(separator: ",")
        Self.refuses(#"{"round":"1","schema":"popopx.schedule.negotiate.v1","slots":[\#(slots)],"state":"propose","thread":"sched-4b91"}"#)
    }

    @Test func acceptsExactlyMaximumSlots() throws {
        let slots = (0..<PopopxScheduleWire.maximumSlots)
            .map { #"{"id":"s\#($0)","mins":"30","start":"1796083200"}"# }
            .joined(separator: ",")
        let body = #"{"round":"1","schema":"popopx.schedule.negotiate.v1","slots":[\#(slots)],"state":"propose","thread":"sched-4b91"}"#
        let parsed = try #require(
            PopopxScheduleWire.parseVisibleCard(in: Self.marker + "v1::" + body)
        )
        #expect(parsed.slots.count == PopopxScheduleWire.maximumSlots)
    }

    @Test func refusesEmptyOrNonStringOptionalFields() {
        Self.refuses(Self.proposalBody.replacingOccurrences(
            of: "\"updated\":\"2026-11-30T08:00:00Z\"", with: "\"updated\":\"\""))
        Self.refuses(Self.proposalBody.replacingOccurrences(
            of: "\"retention\":\"zero\"", with: "\"retention\":0"))
        // A present-but-wrong-type slots value is refused, not defaulted.
        Self.refuses(Self.proposalBody.replacingOccurrences(
            of: "\"round\":\"1\"", with: "\"round\":1"))
    }

    @Test func nonZeroRetentionParsesWithoutBadge() throws {
        // Well-formed display data that is not the zero retention this client sends: the card
        // parses, and the privacy badge stays off because the wire does not claim it.
        let body = Self.proposalBody.replacingOccurrences(
            of: "\"retention\":\"zero\"", with: "\"retention\":\"keep\"")
        let parsed = try #require(
            PopopxScheduleWire.parseVisibleCard(in: Self.marker + "v1::" + body)
        )
        #expect(!parsed.retentionZero)
    }

    @Test func refusesOversizedLineEvenWhenBodyWouldParse() {
        let body = Self.proposalBody + String(repeating: " ", count: 5_000)
        #expect((Self.marker + "v1::" + body).count > 4_096)
        Self.refuses(body)
    }

    @Test func refusesNonObjectBody() {
        Self.refuses("[]")
        Self.refuses("\"text\"")
        Self.refuses("")
    }

    // MARK: Slot validation shared with the UI

    @Test func slotValidationBoundaries() {
        #expect(PopopxScheduleWire.isSlotValid(
            .init(id: "s", start: PopopxScheduleWire.minimumStart, minutes: 5)))
        #expect(PopopxScheduleWire.isSlotValid(
            .init(id: "s", start: PopopxScheduleWire.maximumStart, minutes: 480)))
        #expect(!PopopxScheduleWire.isSlotValid(
            .init(id: "s", start: PopopxScheduleWire.minimumStart - 60, minutes: 30)))
        #expect(!PopopxScheduleWire.isSlotValid(
            .init(id: "s", start: PopopxScheduleWire.maximumStart + 60, minutes: 30)))
        #expect(!PopopxScheduleWire.isSlotValid(.init(id: "s", start: 1_796_083_261, minutes: 30)))
        #expect(!PopopxScheduleWire.isSlotValid(.init(id: "", start: 1_796_083_200, minutes: 30)))
        #expect(!PopopxScheduleWire.isSlotValid(
            .init(id: String(repeating: "a", count: 33), start: 1_796_083_200, minutes: 30)))
        #expect(!PopopxScheduleWire.isValid(PopopxScheduleProposal(
            threadId: "sched-4b91", round: 1, state: .propose, slots: [])))
        #expect(!PopopxScheduleWire.isValid(PopopxScheduleProposal(
            threadId: "sched-4b91", round: 0, state: .propose,
            slots: [.init(id: "s1", start: 1_796_083_200, minutes: 30)])))
    }
}

@Suite("PopopxScheduleReceiptWire")
struct PopopxScheduleReceiptWireTests {
    /// Seed `00 01 … 1f`, the same key the agent-receipt suite pins. The signature is *not* pinned
    /// from CryptoKit (it signs hedged); the Kotlin twin pins its deterministic signature and this
    /// suite verifies a foreign receipt carrying it.
    private static let seed = Data((0..<32).map { UInt8($0) })
    private static let pinnedPublicKey = "A6EHv_POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg"

    private static let slot = PopopxScheduleSlot(id: "s2", start: 1_796_117_400, minutes: 60)

    private static let receiptBody = #"{"at":"2026-11-30T08:05:00Z","key":"A6EHv_POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg","mins":"60","round":"1","schema":"popopx.schedule.receipt.v1","slot":"s2","start":"1796117400","thread":"sched-4b91"}"#

    @Test func agreementReceiptIsPinned() throws {
        let receipt = try #require(PopopxScheduleReceiptWire.make(
            threadId: "sched-4b91", round: 1, slot: Self.slot,
            at: "2026-11-30T08:05:00Z", seed: Self.seed
        ))
        #expect(receipt.publicKey == Self.pinnedPublicKey)
        #expect(Data(base64URL: receipt.signature)?.count == 64)
        let body = PopopxScheduleReceiptWire.canonicalBody(
            threadId: receipt.threadId, round: receipt.round, slotId: receipt.slotId,
            start: receipt.start, minutes: receipt.minutes, at: receipt.at,
            publicKey: receipt.publicKey
        )
        #expect(String(decoding: body, as: UTF8.self) == Self.receiptBody)
        #expect(PopopxScheduleReceiptWire.verify(receipt))
    }

    /// The signature the Kotlin twin's BouncyCastle signer produced over `receiptBody` with the pinned
    /// seed (deterministic there, so it is a fixed literal). CryptoKit must accept it.
    private static let kotlinSignature = "q4vNvPnXZolax9j3Fh-ywMqUarTjzsnJRaBCYvvAQLVSXu4lbMx19lS6LV_G1A1_aMQWxr2RlZ81hAlRh7qqCA"

    @Test func foreignSignedReceiptVerifies() {
        let receipt = PopopxScheduleReceipt(
            threadId: "sched-4b91", round: 1, slotId: "s2", start: 1_796_117_400, minutes: 60,
            at: "2026-11-30T08:05:00Z", publicKey: Self.pinnedPublicKey,
            signature: Self.kotlinSignature
        )
        #expect(PopopxScheduleReceiptWire.verify(receipt))
        #expect(PopopxScheduleReceiptWire.parseReceipt(
            in: PopopxScheduleReceiptWire.wireText(for: receipt)) == receipt)
    }

    @Test func receiptRoundTripsThroughWire() throws {
        let made = try #require(PopopxScheduleReceiptWire.make(
            threadId: "sched-4b91", round: 2,
            slot: .init(id: "c1", start: 1_796_205_600, minutes: 30),
            at: "2026-11-30T08:06:00Z", seed: Self.seed
        ))
        let text = PopopxScheduleReceiptWire.wireText(for: made)
        #expect(PopopxScheduleReceiptWire.isReceiptText(text))
        let parsed = try #require(PopopxScheduleReceiptWire.parseReceipt(in: "\n  " + text + "  \n"))
        #expect(parsed == made)
        #expect(PopopxScheduleReceiptWire.verify(parsed))
    }

    @Test func tamperedReceiptFailsVerification() throws {
        let made = try #require(PopopxScheduleReceiptWire.make(
            threadId: "sched-4b91", round: 1, slot: Self.slot,
            at: "2026-11-30T08:05:00Z", seed: Self.seed
        ))
        var movedSlot = made
        movedSlot.slotId = "s1"
        #expect(!PopopxScheduleReceiptWire.verify(movedSlot))
        var movedStart = made
        movedStart.start = 1_796_083_200
        #expect(!PopopxScheduleReceiptWire.verify(movedStart))
        var movedMinutes = made
        movedMinutes.minutes = 30
        #expect(!PopopxScheduleReceiptWire.verify(movedMinutes))
        var otherRound = made
        otherRound.round = 2
        #expect(!PopopxScheduleReceiptWire.verify(otherRound))
        var otherThread = made
        otherThread.threadId = "sched-0000"
        #expect(!PopopxScheduleReceiptWire.verify(otherThread))
        var movedAt = made
        movedAt.at = "2026-11-30T08:05:01Z"
        #expect(!PopopxScheduleReceiptWire.verify(movedAt))
        let damagedSig = PopopxScheduleReceipt(
            threadId: made.threadId, round: made.round, slotId: made.slotId,
            start: made.start, minutes: made.minutes, at: made.at,
            publicKey: made.publicKey, signature: Self.pinnedPublicKey
        )
        #expect(!PopopxScheduleReceiptWire.verify(damagedSig))
    }

    @Test func makeRefusesInvalidInputs() {
        #expect(PopopxScheduleReceiptWire.make(
            threadId: "bad thread", round: 1, slot: Self.slot,
            at: "2026-11-30T08:05:00Z", seed: Self.seed) == nil)
        #expect(PopopxScheduleReceiptWire.make(
            threadId: "sched-4b91", round: 0, slot: Self.slot,
            at: "2026-11-30T08:05:00Z", seed: Self.seed) == nil)
        #expect(PopopxScheduleReceiptWire.make(
            threadId: "sched-4b91", round: 1,
            slot: .init(id: "s", start: 1_796_083_261, minutes: 30),
            at: "2026-11-30T08:05:00Z", seed: Self.seed) == nil)
        #expect(PopopxScheduleReceiptWire.make(
            threadId: "sched-4b91", round: 1, slot: Self.slot,
            at: "", seed: Self.seed) == nil)
        #expect(PopopxScheduleReceiptWire.make(
            threadId: "sched-4b91", round: 1, slot: Self.slot,
            at: "2026-11-30T08:05:00Z", seed: Data(repeating: 0, count: 31)) == nil)
    }

    @Test func parseRefusesBadSlotFields() {
        let badSlot = Self.receiptBody.replacingOccurrences(
            of: "\"slot\":\"s2\"", with: "\"slot\":\"bad slot\"")
        #expect(PopopxScheduleReceiptWire.parseReceipt(
            in: "::POPOPX_SCHEDULE_RCPT::v1::" + badSlot) == nil)
        let badStart = Self.receiptBody.replacingOccurrences(
            of: "\"start\":\"1796117400\"", with: "\"start\":\"1796117461\"")
        #expect(PopopxScheduleReceiptWire.parseReceipt(
            in: "::POPOPX_SCHEDULE_RCPT::v1::" + badStart) == nil)
        let badRound = Self.receiptBody.replacingOccurrences(
            of: "\"round\":\"1\"", with: "\"round\":\"0\"")
        #expect(PopopxScheduleReceiptWire.parseReceipt(
            in: "::POPOPX_SCHEDULE_RCPT::v1::" + badRound) == nil)
        let badSchema = Self.receiptBody.replacingOccurrences(
            of: "\"schema\":\"popopx.schedule.receipt.v1\"",
            with: "\"schema\":\"popopx.schedule.receipt.v2\"")
        #expect(PopopxScheduleReceiptWire.parseReceipt(
            in: "::POPOPX_SCHEDULE_RCPT::v1::" + badSchema) == nil)
    }

    @Test func isReceiptTextIsWholeStringOnly() {
        #expect(!PopopxScheduleReceiptWire.isReceiptText("hello ::POPOPX_SCHEDULE_RCPT::v1::{}"))
        #expect(!PopopxScheduleReceiptWire.isReceiptText("::POPOPX_SCHEDULE::v1::{}"))
        #expect(!PopopxScheduleReceiptWire.isReceiptText("::POPOPX_AGENT_RCPT::v1::{}"))
        #expect(!PopopxScheduleReceiptWire.isReceiptText(""))
        #expect(PopopxScheduleReceiptWire.isReceiptText("  \n::POPOPX_SCHEDULE_RCPT::v1::{}"))
    }

    @Test func proposalIsNotAReceiptAndViceVersa() throws {
        let proposal = PopopxScheduleWire.wireText(for: PopopxScheduleProposal(
            threadId: "t", round: 1, state: .propose,
            slots: [.init(id: "s", start: 1_796_083_200, minutes: 30)]))
        #expect(!PopopxScheduleReceiptWire.isReceiptText(proposal))
        #expect(PopopxScheduleWire.isScheduleCard(proposal))
        let made = try #require(PopopxScheduleReceiptWire.make(
            threadId: "sched-4b91", round: 1, slot: Self.slot,
            at: "2026-11-30T08:05:00Z", seed: Self.seed))
        #expect(!PopopxScheduleWire.isScheduleCard(PopopxScheduleReceiptWire.wireText(for: made)))
    }
}

@Suite("PopopxBookingWire")
struct PopopxBookingWireTests {
    private static func confirmed() -> PopopxBookingReceipt {
        PopopxBookingReceipt(
            bookingId: "bk-88f2",
            service: "Night Owl Studio",
            start: 1_796_205_600,
            minutes: 60,
            state: .confirmed,
            updatedAt: "2026-11-30T08:10:00Z"
        )
    }

    private static let confirmedBody = #"{"booking":"bk-88f2","mins":"60","schema":"popopx.booking.receipt.v1","service":"Night Owl Studio","start":"1796205600","state":"confirmed","updated":"2026-11-30T08:10:00Z"}"#

    @Test func bookingBodyIsPinned() {
        let body = PopopxBookingWire.canonicalBody(Self.confirmed())
        #expect(String(decoding: body, as: UTF8.self) == Self.confirmedBody)
    }

    @Test func bookingRoundTrips() throws {
        let wire = PopopxBookingWire.wireText(for: Self.confirmed())
        #expect(wire.hasPrefix(PopopxBookingWire.marker + "v1::"))
        let parsed = try #require(PopopxBookingWire.parseVisibleCard(in: "Your booking:\n\(wire)"))
        #expect(parsed == Self.confirmed())
    }

    @Test func pendingBookingWithoutUpdatedRoundTrips() throws {
        let pending = PopopxBookingReceipt(
            bookingId: "bk-0001", service: "Desk", start: 1_796_083_200, minutes: 30,
            state: .pending
        )
        let parsed = try #require(
            PopopxBookingWire.parseVisibleCard(in: PopopxBookingWire.wireText(for: pending))
        )
        #expect(parsed == pending)
        #expect(parsed.updatedAt == nil)
    }

    @Test func refusesBadBookingFields() {
        func refuses(_ body: String) {
            #expect(PopopxBookingWire.parseVisibleCard(
                in: PopopxBookingWire.marker + "v1::" + body) == nil)
        }
        refuses(Self.confirmedBody.replacingOccurrences(
            of: "\"state\":\"confirmed\"", with: "\"state\":\"held\""))
        refuses(Self.confirmedBody.replacingOccurrences(
            of: "\"service\":\"Night Owl Studio\"", with: "\"service\":\"\""))
        refuses(Self.confirmedBody.replacingOccurrences(
            of: "\"booking\":\"bk-88f2\"", with: "\"booking\":\"bad id\""))
        refuses(Self.confirmedBody.replacingOccurrences(
            of: "\"start\":\"1796205600\"", with: "\"start\":\"1796205661\""))
        refuses(Self.confirmedBody.replacingOccurrences(
            of: "\"mins\":\"60\"", with: "\"mins\":\"0\""))
        refuses(Self.confirmedBody.replacingOccurrences(
            of: "\"schema\":\"popopx.booking.receipt.v1\"",
            with: "\"schema\":\"popopx.booking.receipt.v2\""))
        #expect(PopopxBookingWire.parseVisibleCard(
            in: PopopxBookingWire.marker + "v2::" + Self.confirmedBody) == nil)
    }

    @Test func markersDoNotCrossParse() {
        let booking = PopopxBookingWire.wireText(for: Self.confirmed())
        #expect(!PopopxScheduleWire.isScheduleCard(booking))
        #expect(!PopopxAgentTaskWire.isAgentTaskCard(booking))
        let proposal = PopopxScheduleWire.wireText(for: PopopxScheduleProposal(
            threadId: "t", round: 1, state: .propose,
            slots: [.init(id: "s", start: 1_796_083_200, minutes: 30)]))
        #expect(!PopopxBookingWire.isBookingCard(proposal))
    }
}
