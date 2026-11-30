package chat.popopx.app.schedule

//
//  PopopxScheduleWireTest.kt
//  desktopTest
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Kotlin twin of apps/ios/PopopxMeshKit/Tests/PopopxMeshKitTests/PopopxScheduleWireTests.swift, held
//  to the *same* pinned canonical bodies. A key order, an escape rule or a type choice (`start` is a
//  decimal string, not a JSON number) that drifts between the two encoders fails here rather than on a
//  device.
//
//  Ed25519 signatures are deterministic on this stack (BouncyCastle) and hedged in CryptoKit, so the
//  Kotlin side pins its own signature and the Swift suite verifies a receipt carrying that exact
//  value.
//

import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.schedule.PopopxBookingReceipt
import chat.popopx.common.schedule.PopopxBookingWire
import chat.popopx.common.schedule.PopopxScheduleProposal
import chat.popopx.common.schedule.PopopxScheduleReceiptWire
import chat.popopx.common.schedule.PopopxScheduleSlot
import chat.popopx.common.schedule.PopopxScheduleWire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxScheduleWireTest {

  private fun proposal() = PopopxScheduleProposal(
    threadId = "sched-4b91",
    round = 1,
    state = PopopxScheduleProposal.State.PROPOSE,
    slots = listOf(
      PopopxScheduleSlot("s1", 1_796_083_200L, 30),
      PopopxScheduleSlot("s2", 1_796_117_400L, 60),
      PopopxScheduleSlot("s3", 1_796_140_800L, 45),
    ),
    updatedAt = "2026-11-30T08:00:00Z",
    retentionZero = true,
  )

  private val proposalBody =
    """{"retention":"zero","round":"1","schema":"popopx.schedule.negotiate.v1","slots":[{"id":"s1","mins":"30","start":"1796083200"},{"id":"s2","mins":"60","start":"1796117400"},{"id":"s3","mins":"45","start":"1796140800"}],"state":"propose","thread":"sched-4b91","updated":"2026-11-30T08:00:00Z"}"""

  private fun counter() = PopopxScheduleProposal(
    threadId = "sched-4b91",
    round = 2,
    state = PopopxScheduleProposal.State.COUNTER,
    slots = listOf(
      PopopxScheduleSlot("c1", 1_796_205_600L, 30),
      PopopxScheduleSlot("c2", 1_796_047_200L, 15),
    ),
    retentionZero = false,
  )

  private val counterBody =
    """{"round":"2","schema":"popopx.schedule.negotiate.v1","slots":[{"id":"c1","mins":"30","start":"1796205600"},{"id":"c2","mins":"15","start":"1796047200"}],"state":"counter","thread":"sched-4b91"}"""

  // MARK: Canonical bytes

  @Test
  fun proposalBodyIsPinned() {
    assertEquals(proposalBody, PopopxScheduleWire.canonicalBody(proposal()).decodeToString())
  }

  @Test
  fun counterBodyIsPinned() {
    assertEquals(counterBody, PopopxScheduleWire.canonicalBody(counter()).decodeToString())
  }

  @Test
  fun wireTextIsMarkerVersionAndBody() {
    assertEquals(
      PopopxScheduleWire.MARKER + "v1::" + proposalBody,
      PopopxScheduleWire.wireText(proposal()),
    )
  }

  // MARK: Round trips

  @Test
  fun proposalRoundTrips() {
    val parsed = assertNotNull(PopopxScheduleWire.parseVisibleCard(PopopxScheduleWire.wireText(proposal())))
    assertEquals(proposal(), parsed)
    assertTrue(parsed.retentionZero)
    assertEquals(PopopxScheduleProposal.State.PROPOSE, parsed.state)
    assertEquals(3, parsed.slots.size)
  }

  @Test
  fun counterRoundTrips() {
    val parsed = assertNotNull(PopopxScheduleWire.parseVisibleCard(PopopxScheduleWire.wireText(counter())))
    assertEquals(counter(), parsed)
    assertFalse(parsed.retentionZero)
    assertNull(parsed.updatedAt)
    assertEquals(PopopxScheduleProposal.State.COUNTER, parsed.state)
  }

  @Test
  fun validFixturesPassLocalValidation() {
    assertTrue(PopopxScheduleWire.isValid(proposal()))
    assertTrue(PopopxScheduleWire.isValid(counter()))
  }

  @Test
  fun escapesRoundTripAndStayLowercaseHex() {
    val proposal = counter().copy(updatedAt = "quote \" ctl \u0001 unicode é 中 slash / raw")
    val body = PopopxScheduleWire.canonicalBody(proposal).decodeToString()
    assertTrue(body.contains("ctl \\u0001"))
    assertTrue(body.contains("slash / raw"))
    assertFalse(body.contains("\\/"))
    val parsed = assertNotNull(PopopxScheduleWire.parseVisibleCard(PopopxScheduleWire.wireText(proposal)))
    assertEquals(proposal.updatedAt, parsed.updatedAt)
  }

  @Test
  fun humanSentenceBeforeMarkerIsTolerated() {
    val wire = PopopxScheduleWire.wireText(proposal())
    val parsed = assertNotNull(
      PopopxScheduleWire.parseVisibleCard("Can you make any of these?\n$wire\ntrailing"),
    )
    assertEquals(proposal(), parsed)
  }

  @Test
  fun plainTextIsNotACard() {
    assertFalse(PopopxScheduleWire.isScheduleCard("just a sentence"))
    assertFalse(PopopxScheduleWire.isScheduleCard(""))
    assertTrue(PopopxScheduleWire.isScheduleCard(PopopxScheduleWire.MARKER + "v1::" + proposalBody))
  }

  // MARK: Refusals

  private fun refuses(body: String) {
    assertNull(PopopxScheduleWire.parseVisibleCard(PopopxScheduleWire.MARKER + "v1::" + body))
  }

  @Test
  fun refusesUnknownSchemaStateAndVersion() {
    refuses(proposalBody.replace("\"schema\":\"popopx.schedule.negotiate.v1\"", "\"schema\":\"popopx.schedule.negotiate.v2\""))
    refuses(proposalBody.replace("\"state\":\"propose\"", "\"state\":\"accepted\""))
    refuses(proposalBody.replace("\"thread\":\"sched-4b91\"", "\"thread\":\"bad thread\""))
    assertNull(PopopxScheduleWire.parseVisibleCard(PopopxScheduleWire.MARKER + "v2::" + proposalBody))
  }

  @Test
  fun refusesBadRound() {
    for (bad in listOf("0", "1000000", "12x", "-1", "0000001")) {
      refuses(proposalBody.replace("\"round\":\"1\"", "\"round\":\"$bad\""))
    }
  }

  @Test
  fun refusesBadSlots() {
    refuses(
      proposalBody.replace(
        """[{"id":"s1","mins":"30","start":"1796083200"},{"id":"s2","mins":"60","start":"1796117400"},{"id":"s3","mins":"45","start":"1796140800"}]""",
        "[]",
      ),
    )
    refuses(proposalBody.replace("\"id\":\"s2\"", "\"id\":\"s1\""))
    refuses(proposalBody.replace("\"id\":\"s2\"", "\"id\":\"bad id\""))
    for (bad in listOf("0", "481", "4", "abc", "")) {
      refuses(proposalBody.replace("\"mins\":\"60\"", "\"mins\":\"$bad\""))
    }
    for (bad in listOf("1796083261", "1", "9999999999", "17960832000", "abc")) {
      refuses(proposalBody.replace("\"start\":\"1796083200\"", "\"start\":\"$bad\""))
    }
  }

  @Test
  fun refusesMoreThanMaximumSlots() {
    val slots = (0..PopopxScheduleWire.MAXIMUM_SLOTS)
      .joinToString(",") { "{\"id\":\"s$it\",\"mins\":\"30\",\"start\":\"1796083200\"}" }
    refuses(
      """{"round":"1","schema":"popopx.schedule.negotiate.v1","slots":[$slots],"state":"propose","thread":"sched-4b91"}""",
    )
  }

  @Test
  fun acceptsExactlyMaximumSlots() {
    val slots = (0 until PopopxScheduleWire.MAXIMUM_SLOTS)
      .joinToString(",") { "{\"id\":\"s$it\",\"mins\":\"30\",\"start\":\"1796083200\"}" }
    val body =
      """{"round":"1","schema":"popopx.schedule.negotiate.v1","slots":[$slots],"state":"propose","thread":"sched-4b91"}"""
    val parsed = assertNotNull(
      PopopxScheduleWire.parseVisibleCard(PopopxScheduleWire.MARKER + "v1::" + body),
    )
    assertEquals(PopopxScheduleWire.MAXIMUM_SLOTS, parsed.slots.size)
  }

  @Test
  fun refusesEmptyOrNonStringOptionalFields() {
    refuses(proposalBody.replace("\"updated\":\"2026-11-30T08:00:00Z\"", "\"updated\":\"\""))
    refuses(proposalBody.replace("\"retention\":\"zero\"", "\"retention\":0"))
    refuses(proposalBody.replace("\"round\":\"1\"", "\"round\":1"))
  }

  @Test
  fun nonZeroRetentionParsesWithoutBadge() {
    // Well-formed display data that is not the zero retention this client sends: the card parses,
    // and the privacy badge stays off because the wire does not claim it.
    val body = proposalBody.replace("\"retention\":\"zero\"", "\"retention\":\"keep\"")
    val parsed = assertNotNull(
      PopopxScheduleWire.parseVisibleCard(PopopxScheduleWire.MARKER + "v1::" + body),
    )
    assertFalse(parsed.retentionZero)
  }

  @Test
  fun refusesOversizedLineEvenWhenBodyWouldParse() {
    val body = proposalBody + " ".repeat(5_000)
    assertTrue((PopopxScheduleWire.MARKER + "v1::" + body).length > 4_096)
    refuses(body)
  }

  @Test
  fun refusesNonObjectBody() {
    refuses("[]")
    refuses("\"text\"")
    refuses("")
  }

  // MARK: Slot validation shared with the UI

  @Test
  fun slotValidationBoundaries() {
    assertTrue(
      PopopxScheduleWire.isSlotValid(
        PopopxScheduleSlot("s", PopopxScheduleWire.MINIMUM_START, 5),
      ),
    )
    assertTrue(
      PopopxScheduleWire.isSlotValid(
        PopopxScheduleSlot("s", PopopxScheduleWire.MAXIMUM_START, 480),
      ),
    )
    assertFalse(
      PopopxScheduleWire.isSlotValid(
        PopopxScheduleSlot("s", PopopxScheduleWire.MINIMUM_START - 60, 30),
      ),
    )
    assertFalse(
      PopopxScheduleWire.isSlotValid(
        PopopxScheduleSlot("s", PopopxScheduleWire.MAXIMUM_START + 60, 30),
      ),
    )
    assertFalse(PopopxScheduleWire.isSlotValid(PopopxScheduleSlot("s", 1_796_083_261L, 30)))
    assertFalse(PopopxScheduleWire.isSlotValid(PopopxScheduleSlot("", 1_796_083_200L, 30)))
    assertFalse(
      PopopxScheduleWire.isSlotValid(PopopxScheduleSlot("a".repeat(33), 1_796_083_200L, 30)),
    )
    assertFalse(
      PopopxScheduleWire.isValid(
        PopopxScheduleProposal("sched-4b91", 1, PopopxScheduleProposal.State.PROPOSE, emptyList()),
      ),
    )
    assertFalse(
      PopopxScheduleWire.isValid(
        PopopxScheduleProposal(
          "sched-4b91", 0, PopopxScheduleProposal.State.PROPOSE,
          listOf(PopopxScheduleSlot("s1", 1_796_083_200L, 30)),
        ),
      ),
    )
  }
}

class PopopxScheduleReceiptWireTest {

  // Seed 00 01 … 1f, the same key the agent-receipt suite pins. The signature is pinned because
  // BouncyCastle signs deterministically — the Swift suite verifies the same literal, which is the
  // cross-stack proof that the two envelope builders agree byte for byte.
  private val seed = ByteArray(32) { it.toByte() }
  private val pinnedPublicKey = "A6EHv_POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg"
  private val pinnedSignature =
    "q4vNvPnXZolax9j3Fh-ywMqUarTjzsnJRaBCYvvAQLVSXu4lbMx19lS6LV_G1A1_aMQWxr2RlZ81hAlRh7qqCA"

  private val slot = PopopxScheduleSlot("s2", 1_796_117_400L, 60)

  private val receiptBody =
    """{"at":"2026-11-30T08:05:00Z","key":"A6EHv_POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg","mins":"60","round":"1","schema":"popopx.schedule.receipt.v1","slot":"s2","start":"1796117400","thread":"sched-4b91"}"""

  @Test
  fun agreementReceiptIsPinned() {
    val receipt = assertNotNull(
      PopopxScheduleReceiptWire.make(
        threadId = "sched-4b91", round = 1, slot = slot,
        at = "2026-11-30T08:05:00Z", seed = seed,
      ),
    )
    assertEquals(pinnedPublicKey, receipt.publicKey)
    assertEquals(pinnedSignature, receipt.signature)
    assertEquals(
      receiptBody,
      PopopxScheduleReceiptWire.canonicalBody(
        receipt.threadId, receipt.round, receipt.slotId, receipt.start, receipt.minutes,
        receipt.at, receipt.publicKey,
      ).decodeToString(),
    )
    assertTrue(PopopxScheduleReceiptWire.verify(receipt))
    assertEquals(64, base64UrlDecode(receipt.signature)?.size)
  }

  @Test
  fun receiptRoundTripsThroughWire() {
    val made = assertNotNull(
      PopopxScheduleReceiptWire.make(
        threadId = "sched-4b91", round = 2,
        slot = PopopxScheduleSlot("c1", 1_796_205_600L, 30),
        at = "2026-11-30T08:06:00Z", seed = seed,
      ),
    )
    val text = PopopxScheduleReceiptWire.wireText(made)
    assertTrue(PopopxScheduleReceiptWire.isReceiptText(text))
    val parsed = assertNotNull(PopopxScheduleReceiptWire.parseReceipt("\n  $text  \n"))
    assertEquals(made, parsed)
    assertTrue(PopopxScheduleReceiptWire.verify(parsed))
  }

  @Test
  fun tamperedReceiptFailsVerification() {
    val made = assertNotNull(
      PopopxScheduleReceiptWire.make(
        threadId = "sched-4b91", round = 1, slot = slot,
        at = "2026-11-30T08:05:00Z", seed = seed,
      ),
    )
    assertFalse(PopopxScheduleReceiptWire.verify(made.copy(slotId = "s1")))
    assertFalse(PopopxScheduleReceiptWire.verify(made.copy(start = 1_796_083_200L)))
    assertFalse(PopopxScheduleReceiptWire.verify(made.copy(minutes = 30)))
    assertFalse(PopopxScheduleReceiptWire.verify(made.copy(round = 2)))
    assertFalse(PopopxScheduleReceiptWire.verify(made.copy(threadId = "sched-0000")))
    assertFalse(PopopxScheduleReceiptWire.verify(made.copy(at = "2026-11-30T08:05:01Z")))
    assertFalse(PopopxScheduleReceiptWire.verify(made.copy(signature = pinnedPublicKey)))
  }

  @Test
  fun makeRefusesInvalidInputs() {
    assertNull(
      PopopxScheduleReceiptWire.make(
        threadId = "bad thread", round = 1, slot = slot,
        at = "2026-11-30T08:05:00Z", seed = seed,
      ),
    )
    assertNull(
      PopopxScheduleReceiptWire.make(
        threadId = "sched-4b91", round = 0, slot = slot,
        at = "2026-11-30T08:05:00Z", seed = seed,
      ),
    )
    assertNull(
      PopopxScheduleReceiptWire.make(
        threadId = "sched-4b91", round = 1,
        slot = PopopxScheduleSlot("s", 1_796_083_261L, 30),
        at = "2026-11-30T08:05:00Z", seed = seed,
      ),
    )
    assertNull(
      PopopxScheduleReceiptWire.make(
        threadId = "sched-4b91", round = 1, slot = slot, at = "", seed = seed,
      ),
    )
    assertNull(
      PopopxScheduleReceiptWire.make(
        threadId = "sched-4b91", round = 1, slot = slot,
        at = "2026-11-30T08:05:00Z", seed = ByteArray(31),
      ),
    )
  }

  @Test
  fun parseRefusesBadSlotFields() {
    fun parse(body: String) = PopopxScheduleReceiptWire.parseReceipt("::POPOPX_SCHEDULE_RCPT::v1::$body")
    assertNull(parse(receiptBody.replace("\"slot\":\"s2\"", "\"slot\":\"bad slot\"")))
    assertNull(parse(receiptBody.replace("\"start\":\"1796117400\"", "\"start\":\"1796117461\"")))
    assertNull(parse(receiptBody.replace("\"round\":\"1\"", "\"round\":\"0\"")))
    assertNull(
      parse(
        receiptBody.replace(
          "\"schema\":\"popopx.schedule.receipt.v1\"",
          "\"schema\":\"popopx.schedule.receipt.v2\"",
        ),
      ),
    )
  }

  @Test
  fun isReceiptTextIsWholeStringOnly() {
    assertFalse(PopopxScheduleReceiptWire.isReceiptText("hello ::POPOPX_SCHEDULE_RCPT::v1::{}"))
    assertFalse(PopopxScheduleReceiptWire.isReceiptText("::POPOPX_SCHEDULE::v1::{}"))
    assertFalse(PopopxScheduleReceiptWire.isReceiptText("::POPOPX_AGENT_RCPT::v1::{}"))
    assertFalse(PopopxScheduleReceiptWire.isReceiptText(""))
    assertTrue(PopopxScheduleReceiptWire.isReceiptText("  \n::POPOPX_SCHEDULE_RCPT::v1::{}"))
  }

  @Test
  fun proposalIsNotAReceiptAndViceVersa() {
    val proposal = PopopxScheduleWire.wireText(
      PopopxScheduleProposal(
        "t", 1, PopopxScheduleProposal.State.PROPOSE,
        listOf(PopopxScheduleSlot("s", 1_796_083_200L, 30)),
      ),
    )
    assertFalse(PopopxScheduleReceiptWire.isReceiptText(proposal))
    assertTrue(PopopxScheduleWire.isScheduleCard(proposal))
    val made = assertNotNull(
      PopopxScheduleReceiptWire.make(
        threadId = "sched-4b91", round = 1, slot = slot,
        at = "2026-11-30T08:05:00Z", seed = seed,
      ),
    )
    assertFalse(PopopxScheduleWire.isScheduleCard(PopopxScheduleReceiptWire.wireText(made)))
  }
}

class PopopxBookingWireTest {

  private fun confirmed() = PopopxBookingReceipt(
    bookingId = "bk-88f2",
    service = "Night Owl Studio",
    start = 1_796_205_600L,
    minutes = 60,
    state = PopopxBookingReceipt.State.CONFIRMED,
    updatedAt = "2026-11-30T08:10:00Z",
  )

  private val confirmedBody =
    """{"booking":"bk-88f2","mins":"60","schema":"popopx.booking.receipt.v1","service":"Night Owl Studio","start":"1796205600","state":"confirmed","updated":"2026-11-30T08:10:00Z"}"""

  @Test
  fun bookingBodyIsPinned() {
    assertEquals(confirmedBody, PopopxBookingWire.canonicalBody(confirmed()).decodeToString())
  }

  @Test
  fun bookingRoundTrips() {
    val wire = PopopxBookingWire.wireText(confirmed())
    assertTrue(wire.startsWith(PopopxBookingWire.MARKER + "v1::"))
    val parsed = assertNotNull(PopopxBookingWire.parseVisibleCard("Your booking:\n$wire"))
    assertEquals(confirmed(), parsed)
  }

  @Test
  fun pendingBookingWithoutUpdatedRoundTrips() {
    val pending = PopopxBookingReceipt(
      bookingId = "bk-0001", service = "Desk", start = 1_796_083_200L, minutes = 30,
      state = PopopxBookingReceipt.State.PENDING,
    )
    val parsed = assertNotNull(PopopxBookingWire.parseVisibleCard(PopopxBookingWire.wireText(pending)))
    assertEquals(pending, parsed)
    assertNull(parsed.updatedAt)
  }

  @Test
  fun refusesBadBookingFields() {
    fun refuses(body: String) {
      assertNull(PopopxBookingWire.parseVisibleCard(PopopxBookingWire.MARKER + "v1::" + body))
    }
    refuses(confirmedBody.replace("\"state\":\"confirmed\"", "\"state\":\"held\""))
    refuses(confirmedBody.replace("\"service\":\"Night Owl Studio\"", "\"service\":\"\""))
    refuses(confirmedBody.replace("\"booking\":\"bk-88f2\"", "\"booking\":\"bad id\""))
    refuses(confirmedBody.replace("\"start\":\"1796205600\"", "\"start\":\"1796205661\""))
    refuses(confirmedBody.replace("\"mins\":\"60\"", "\"mins\":\"0\""))
    refuses(
      confirmedBody.replace(
        "\"schema\":\"popopx.booking.receipt.v1\"",
        "\"schema\":\"popopx.booking.receipt.v2\"",
      ),
    )
    assertNull(
      PopopxBookingWire.parseVisibleCard(PopopxBookingWire.MARKER + "v2::" + confirmedBody),
    )
  }

  @Test
  fun markersDoNotCrossParse() {
    val booking = PopopxBookingWire.wireText(confirmed())
    assertFalse(PopopxScheduleWire.isScheduleCard(booking))
    assertFalse(chat.popopx.common.agent.PopopxAgentTaskWire.isAgentTaskCard(booking))
    val proposal = PopopxScheduleWire.wireText(
      PopopxScheduleProposal(
        "t", 1, PopopxScheduleProposal.State.PROPOSE,
        listOf(PopopxScheduleSlot("s", 1_796_083_200L, 30)),
      ),
    )
    assertFalse(PopopxBookingWire.isBookingCard(proposal))
  }
}
