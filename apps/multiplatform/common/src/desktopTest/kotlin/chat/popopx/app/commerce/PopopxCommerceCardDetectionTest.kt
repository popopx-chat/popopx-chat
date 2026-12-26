package chat.popopx.app.commerce

import chat.popopx.common.commerce.PopopxChannelAccessPayload
import chat.popopx.common.commerce.PopopxCommerceLimits
import chat.popopx.common.commerce.PopopxCreditGiftPayload
import chat.popopx.common.commerce.PopopxGiftCardPayload
import chat.popopx.common.commerce.PopopxNodeBadgePeriod
import chat.popopx.common.commerce.PopopxRedPacketPayload
import chat.popopx.common.views.commerce.PopopxCommerceContent
import chat.popopx.common.views.commerce.popopxCommerceSummary
import chat.popopx.common.views.commerce.popopxCommerceSummaryFor
import chat.popopx.common.views.commerce.summaryText
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The commerce wire tokens and the one-line summaries that replace them in chat-list previews,
// quotes, notifications and link cards. The parser is the Android twin of
// `PopopxBadgeCreditsModels.swift:640-965`: scheme/host gate, allow-listed fields, first duplicate
// wins, last token in the line wins, caps reject the whole token.

private fun base64Url(text: String): String =
  Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray())

private fun giftToken(
  voucher: String = "voucher-SECRET-1",
  period: String = "m",
  note: String = "Happy birthday",
  mintedAt: String = "1700000000000",
  signature: String = "signature-SECRET-1",
  noteField: String = base64Url(note),
): String = "popopx://gift?v=$voucher&p=$period&n=$noteField&t=$mintedAt&s=$signature"

private fun creditGiftToken(
  voucher: String = "credit-voucher-SECRET-2",
  amount: String = "500",
  note: String = "For your nodes",
  mintedAt: String = "1700000000001",
  signature: String = "signature-SECRET-2",
  noteField: String = base64Url(note),
): String = "popopx://creditgift?v=$voucher&a=$amount&n=$noteField&t=$mintedAt&s=$signature"

private fun packetToken(
  id: String = "packet-SECRET-3",
  amount: String = "100",
  recipients: String? = null,
  note: String = "Enjoy",
  signature: String = "signature-SECRET-3",
  noteField: String = base64Url(note),
): String = buildString {
  append("popopx://redpacket?id=").append(id)
  append("&amount=").append(amount)
  if (recipients != null) append("&n=").append(recipients)
  append("&note=").append(noteField)
  append("&sig=").append(signature)
}

class PopopxCommerceCardDetectionTest {
  @Test
  fun giftCardParsesEverySignedFieldAndItsHumanHeadLine() {
    val token = giftToken(period = "y")
    val payload = assertNotNull(PopopxGiftCardPayload.parseToken(token))
    assertEquals("voucher-SECRET-1", payload.voucherId)
    assertEquals(PopopxNodeBadgePeriod.ANNUAL, payload.period)
    assertEquals("Happy birthday", payload.note)
    assertEquals(1_700_000_000_000L, payload.mintedAtMs)
    assertEquals("signature-SECRET-1", payload.signature)

    val content = assertIs<PopopxCommerceContent.Gift>(
      PopopxCommerceContent.detect("🎁 [Gift badge] 365 days · Happy birthday\n$token"),
    )
    assertEquals(payload, content.payload)
  }

  @Test
  fun creditGiftCardParsesAmountVoucherAndNote() {
    val payload = assertNotNull(PopopxCreditGiftPayload.parseToken(creditGiftToken()))
    assertEquals("credit-voucher-SECRET-2", payload.voucherId)
    assertEquals(500, payload.creditsAmount)
    assertEquals("For your nodes", payload.note)
    assertEquals(1_700_000_000_001L, payload.mintedAtMs)
    assertEquals("signature-SECRET-2", payload.signature)

    val content = assertIs<PopopxCommerceContent.CreditGift>(
      PopopxCommerceContent.detect("🎁 [Compute Credits gift card] 500\n${creditGiftToken()}"),
    )
    assertEquals(payload, content.payload)
  }

  @Test
  fun redPacketDefaultsMissingShareCountToOneAndKeepsAnExplicitSplit() {
    val single = assertNotNull(PopopxRedPacketPayload.parseToken(packetToken(recipients = null)))
    assertEquals(1, single.recipients)
    assertEquals(100, single.amount)
    assertEquals("Enjoy", single.note)
    assertTrue(single.isAmountAuthorized)
    assertEquals(100, single.amountPerRecipient)

    val split = assertNotNull(
      PopopxRedPacketPayload.parseToken(packetToken(amount = "100", recipients = "4")),
    )
    assertEquals(4, split.recipients)
    assertEquals(25, split.amountPerRecipient)
    val content = assertIs<PopopxCommerceContent.Packet>(
      PopopxCommerceContent.detect("🧧 [Compute Credits packet] 100\n${packetToken(recipients = "4")}"),
    )
    assertEquals(split, content.payload)
  }

  @Test
  fun redPacketRefusesOffTierAmountsAndUnevenSplitsAtTheCardGate() {
    val offTier = assertNotNull(PopopxRedPacketPayload.parseToken(packetToken(amount = "37")))
    assertFalse(offTier.isAmountAuthorized, "only the calibrated tiers may be credited")
    val uneven = assertNotNull(PopopxRedPacketPayload.parseToken(packetToken(amount = "100", recipients = "3")))
    assertTrue(uneven.isAmountAuthorized)
    assertNull(uneven.amountPerRecipient, "a packet that does not divide evenly is treated as forged")
  }

  @Test
  fun theLastTokenWinsAndTheFirstDuplicateFieldWins() {
    val older = giftToken(voucher = "older-voucher")
    val newer = creditGiftToken(voucher = "newer-voucher")
    // `detect` keeps iOS's fixed family order; within one family the parser walks tokens backwards.
    assertEquals("new", PopopxGiftCardPayload.parse("$older ${giftToken(voucher = "new")}")?.voucherId)
    assertEquals("older-voucher", PopopxGiftCardPayload.parse("${giftToken(voucher = "new")} $older")?.voucherId)
    assertEquals("newer-voucher", PopopxCreditGiftPayload.parse("$older $newer")?.voucherId)

    val duplicateVoucher = "popopx://gift?v=first-v&v=second-v&p=m&n=&t=1&s=sig"
    assertEquals("first-v", PopopxGiftCardPayload.parseToken(duplicateVoucher)?.voucherId)
  }

  @Test
  fun fragmentsUnknownFieldsAndValuelessPairsCannotSmuggleAnExtraField() {
    val token = "popopx://creditgift?ignored&v=v1&a=100&n=${base64Url("ok")}&t=123&s=sig&evil=1#v=evil"
    val payload = assertNotNull(PopopxCreditGiftPayload.parseToken(token))
    assertEquals("v1", payload.voucherId)
    assertEquals(100, payload.creditsAmount)
    assertEquals("ok", payload.note)
    // A fragment after `#` is outside the query, as URLComponents sees it.
    assertNull(PopopxCreditGiftPayload.parseToken("popopx://creditgift?v=v1&a=100&n=&t=123#s=sig"))
  }

  @Test
  fun capsMalformedNumbersAndUndecodableNotesRejectTheWholeToken() {
    assertNull(PopopxGiftCardPayload.parseToken(giftToken(noteField = "A")), "a 1-char base64 group is undecodable")
    assertNull(PopopxGiftCardPayload.parseToken(giftToken(noteField = "not!base64")))
    assertNull(PopopxGiftCardPayload.parseToken(giftToken(voucher = "v".repeat(PopopxCommerceLimits.MAXIMUM_VOUCHER_ID_CHARACTERS + 1))))
    assertNull(PopopxGiftCardPayload.parseToken(giftToken(signature = "s".repeat(PopopxCommerceLimits.MAXIMUM_SIGNATURE_CHARACTERS + 1))))
    assertNull(PopopxGiftCardPayload.parseToken(giftToken(mintedAt = "1".repeat(PopopxCommerceLimits.MAXIMUM_TIME_DIGITS + 1))))
    assertNull(PopopxGiftCardPayload.parseToken(giftToken(period = "x")))

    assertNull(PopopxCreditGiftPayload.parseToken(creditGiftToken(amount = "0")))
    assertNull(PopopxCreditGiftPayload.parseToken(creditGiftToken(amount = "-5")))
    assertNull(PopopxCreditGiftPayload.parseToken(creditGiftToken(amount = "1234567")))
    assertNull(PopopxCreditGiftPayload.parseToken(creditGiftToken(amount = "2147483648")))
    assertNull(PopopxCreditGiftPayload.parseToken(creditGiftToken(voucher = "")))

    assertNull(PopopxRedPacketPayload.parseToken(packetToken(amount = "0")))
    assertNull(PopopxRedPacketPayload.parseToken(packetToken(recipients = "0")))
    assertNull(PopopxRedPacketPayload.parseToken(packetToken(recipients = "101")))
    assertNull(PopopxRedPacketPayload.parseToken(packetToken(signature = "")))
    assertNull(PopopxRedPacketPayload.parseToken("popopx://redpacket?amount=100&sig=s"))
    assertNull(PopopxRedPacketPayload.parseToken("popopx://redpacket?id=p&amount=100&note=&sig=s&n=abc"))
  }

  @Test
  fun schemeHostAndFamilyOrderMatchIos() {
    assertNull(PopopxGiftCardPayload.parseToken("https://gift?v=v&p=m&n=&t=1&s=s"))
    assertNull(PopopxGiftCardPayload.parseToken("popopx://creditgift?v=v&a=100&n=&t=1&s=s"))
    assertNull(PopopxCreditGiftPayload.parseToken(giftToken()))
    assertNull(PopopxChannelAccessPayload.parseToken("popopx://channel?p=1&t=1&e=key"))
    assertNotNull(PopopxChannelAccessPayload.parseToken("popopx://channel?p=1&t=1&e=key&s=sig"))

    // A line carrying two different families keeps iOS's detect order: packet, gift, credit gift.
    val both = "${giftToken()}\n${packetToken()}"
    assertIs<PopopxCommerceContent.Packet>(PopopxCommerceContent.detect(both))
    assertNull(PopopxCommerceContent.detect("just a sentence with popopx://gift in it"))
    assertNull(PopopxCommerceContent.detect(null))
  }

  @Test
  fun summariesShowFaceValueNoteAndSplitWithoutLeakingTheSignedToken() {
    val gift = assertIs<PopopxCommerceContent.Gift>(PopopxCommerceContent.detect(giftToken()))
    val giftSummary = assertNotNull(gift.summaryText())
    assertEquals(
      String.format(generalGetString(MR.strings.gift_line_note_format), 30, "Happy birthday"),
      giftSummary,
    )

    val credit = assertIs<PopopxCommerceContent.CreditGift>(PopopxCommerceContent.detect(creditGiftToken()))
    val creditSummary = assertNotNull(credit.summaryText())
    assertEquals(
      String.format(generalGetString(MR.strings.gift_credit_line_note_format), 500, "For your nodes"),
      creditSummary,
    )

    val split = assertIs<PopopxCommerceContent.Packet>(
      PopopxCommerceContent.detect(packetToken(amount = "100", recipients = "2", note = "Enjoy")),
    )
    val splitSummary = assertNotNull(split.summaryText())
    assertEquals(
      String.format(generalGetString(MR.strings.commerce_rp_line_format), 100) + " · " +
        String.format(generalGetString(MR.strings.commerce_packet_split), 2) + " · Enjoy",
      splitSummary,
    )

    val single = assertIs<PopopxCommerceContent.Packet>(
      PopopxCommerceContent.detect(packetToken(amount = "50", recipients = null, note = "")),
    )
    assertEquals(
      String.format(generalGetString(MR.strings.commerce_rp_line_format), 50),
      single.summaryText(),
    )

    for (summary in listOf(giftSummary, creditSummary, splitSummary)) {
      for (secret in listOf(
        "popopx://", "voucher-SECRET", "credit-voucher-SECRET", "packet-SECRET",
        "signature-SECRET", "voucher=", "amount=", "sig=", "&s=",
      )) {
        assertFalse(secret in summary, "summary leaked signed token material '$secret': $summary")
      }
    }
  }

  @Test
  fun theSummaryHelperMasksOnlyOnAndroidAndIgnoresUnrelatedText() {
    val token = creditGiftToken()
    assertEquals(
      assertIs<PopopxCommerceContent.CreditGift>(PopopxCommerceContent.detect(token)).summaryText(),
      popopxCommerceSummaryFor(token, android = true),
    )
    assertNull(popopxCommerceSummaryFor(token, android = false), "desktop has no commerce card and keeps the raw line")
    // The desktop test JVM is not Android, so the production entry point is a no-op here.
    assertNull(popopxCommerceSummary(token))
    assertNull(popopxCommerceSummaryFor("hello", android = true))
    assertNull(popopxCommerceSummaryFor("popopx://gift?v=1", android = true))
  }
}
