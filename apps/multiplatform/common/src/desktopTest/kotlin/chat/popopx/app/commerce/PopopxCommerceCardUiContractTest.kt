package chat.popopx.app.commerce

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// Compute-credit gift cards and red packets are wire tokens in the message text; on Android the
// bubble must swap them for the dedicated card (icon, face value, status, one action button) and
// every place that cannot mount a card must show the summary line instead of leaking voucher ids,
// packet ids or signatures. The cards subscribe to ledger/router state so a redeem flips the card.

class PopopxCommerceCardUiContractTest {
  private fun repoFile(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(File(dir, "apps/multiplatform/$relative"), File(dir, relative))) {
        if (candidate.isFile) return candidate
      }
      dir = dir.parentFile
    }
    error("$relative not found walking up from ${System.getProperty("user.dir")}")
  }

  private fun stripKotlinComments(text: String): String = text
    .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
    .replace(Regex("//[^\n]*"), " ")

  private fun normalized(relative: String): String =
    stripKotlinComments(repoFile(relative).readText()).replace(Regex("\\s+"), " ")

  @Test
  fun creditGiftAndPacketCardsRenderIconAmountStatusAndSingleAction() {
    val cards = normalized("common/src/commonMain/kotlin/chat/popopx/common/views/commerce/PopopxCommerceCards.kt")

    for (token in listOf(
      "is PopopxCommerceContent.Gift -> PopopxGiftCardCard(content.payload, context)",
      "is PopopxCommerceContent.CreditGift -> PopopxCreditGiftCard(content.payload, context)",
      "is PopopxCommerceContent.Packet -> PopopxRedPacketCard(content.payload, context)",
    )) {
      assertTrue(token in cards, "card dispatcher missing branch: $token")
    }

    for (token in listOf(
      "MR.images.ic_bolt_filled, stringResource(MR.strings.commerce_credit_title)",
      "CommerceAmount(payload.creditsAmount)",
      "credits.hasRedeemed(payload.voucherId) -> CommerceNote(MR.images.ic_check_circle_filled, stringResource(MR.strings.commerce_redeemed_here)",
      "stringResource(MR.strings.commerce_credit_redeemed_amount, payload.creditsAmount)",
      "label = if (opening) stringResource(MR.strings.commerce_sending) else stringResource(MR.strings.commerce_redeem), loading = opening,",
      "router.redeemCreditInChat(payload.voucherId, contactId)",
    )) {
      assertTrue(token in cards, "credit gift card missing token: $token")
    }
    val creditRedeemed = cards.indexOf("credits.hasRedeemed(payload.voucherId)")
    val creditAction = cards.indexOf("router.redeemCreditInChat(payload.voucherId, contactId)")
    val creditSentState = cards.indexOf("!context.incoming -> CommerceNote(MR.images.ic_arrow_outward")
    assertTrue(
      creditRedeemed >= 0 && creditAction > creditRedeemed && creditSentState > creditRedeemed,
      "the redeemed branch must outrank both the sender's own card and the action button",
    )

    for (token in listOf(
      "MR.images.ic_bolt_filled, stringResource(MR.strings.commerce_packet_title)",
      "stringResource(MR.strings.commerce_credits_amount, payload.amount)",
      "val share = payload.amountPerRecipient",
      "(!context.incoming && !payload.isSelfSignatureValid) || !payload.isAmountAuthorized || share == null",
      "credits.hasClaimed(payload.packetId) || opened -> {",
      "stringResource(MR.strings.commerce_packet_claimed, share)",
      "label = if (opening) stringResource(MR.strings.commerce_sending) else stringResource(MR.strings.commerce_packet_open), loading = opening,",
      "credits.claimRedPacket(payload.packetId, share, payload.note)",
      "router.sendRedPacketReceipt(payload.packetId, it)",
      "if (firing) return@clickable",
      "firing = true",
      "val busy = loading || firing",
    )) {
      assertTrue(token in cards, "red packet card missing token: $token")
    }

    val zh = repoFile("common/src/commonMain/moko-resources/zh-rCN/strings.xml").readText()
    for (label in listOf("立即兑换", "拆开红包", "算力点礼品卡", "算力点红包")) {
      assertTrue(label in zh, "zh-rCN missing card label $label")
    }
    for (caption in listOf("你发出的一张算力点礼品卡", "对方发来的一个算力点红包", "你发出的一个算力点红包")) {
      assertTrue(caption in zh, "zh-rCN missing card caption $caption")
    }
    for (token in listOf(
      "LiquidGlassSurface(",
      "LiquidGlassButton(",
      "stringResource(if (context.incoming) MR.strings.commerce_credit_caption else MR.strings.commerce_credit_caption_sent)",
      "stringResource(if (context.incoming) MR.strings.commerce_packet_caption else MR.strings.commerce_packet_caption_sent)",
    )) {
      assertTrue(token in cards, "liquid glass commerce card missing token: $token")
    }
  }

  @Test
  fun bubblesMountTheCardAndSummariesKeepSignedTokensOutOfOtherSurfaces() {
    val framed = normalized("common/src/commonMain/kotlin/chat/popopx/common/views/chat/item/FramedItemView.kt")
    for (token in listOf(
      "val commerce = if (appPlatform.isAndroid && !isChannel && (chatInfo is ChatInfo.Direct || chatInfo is ChatInfo.Group)) remember(text) { PopopxCommerceContent.detect(text) } else null",
      "val commerceFirst = commerce != null && (chatInfo is ChatInfo.Direct || ecoCard == null)",
      "} else if (commerceFirst) { Column { PopopxCommerceCard( commerce!!, PopopxCommerceCardContext( target = when (chatInfo) {",
      "incoming = !ci.chatDir.sent,",
      "chatId = chatInfo.id,",
      "isChannel = isChannel,",
      "val summary = remember(qi.text) { popopxCommerceSummary(qi.text) }",
      "val commerceLink = appPlatform.isAndroid && (chatInfo is ChatInfo.Direct || chatInfo is ChatInfo.Group) && (chatInfo as? ChatInfo.Group)?.groupInfo?.isChannel != true && PopopxCommerceContent.detect(mc.text) != null",
      "if (!commerceLink) {",
    )) {
      assertTrue(token in framed, "FramedItemView missing card mount or quote summary: $token")
    }
    val quote = framed.indexOf("val summary = remember(qi.text) { popopxCommerceSummary(qi.text) }")
    assertTrue(
      quote >= 0 && Regex("MarkdownText\\(\\s*summary \\?: qi\\.text").containsMatchIn(framed),
      "a quoted card must render its summary, not the wire token",
    )

    val preview = normalized("common/src/commonMain/kotlin/chat/popopx/common/views/chatlist/ChatPreviewView.kt")
    for (token in listOf(
      "val commerce = ci.content.msgContent?.text?.let { popopxCommerceSummary(it) }",
      "if (commerce != null) { Text(commerce, color = previewColor, maxLines = 2, overflow = TextOverflow.Ellipsis) return",
      "is MsgContent.MCLink -> if (popopxCommerceSummary(mc.text) == null) {",
    )) {
      assertTrue(token in preview, "chat-list preview missing commerce summary token: $token")
    }

    val summarySites = listOf(
      "common/src/commonMain/kotlin/chat/popopx/common/views/chat/ContextItemView.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/views/chat/ChatItemInfoView.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/platform/NtfManager.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/invite/PopopxInviteCard.kt",
      "common/src/commonMain/kotlin/chat/popopx/common/views/chat/PopopxChatDigestSheet.kt",
    )
    for (path in summarySites) {
      assertTrue("popopxCommerceSummary(" in normalized(path), "$path must replace the wire token with its summary")
    }

    val manager = normalized("common/src/commonMain/kotlin/chat/popopx/common/commerce/PopopxCreditsManager.kt")
    val redeemedGetter = manager.indexOf("fun hasRedeemed(voucherId: String): Boolean")
    val load = manager.indexOf("loadIfNeeded()", redeemedGetter)
    val revision = manager.indexOf("revision.value", redeemedGetter)
    assertTrue(
      redeemedGetter >= 0 && load > redeemedGetter && revision > load,
      "hasRedeemed must read the ledger revision so a redeem repaints the card in place",
    )
    assertEquals(true, "outcomesByVoucher: Map<String, PopopxRedemptionOutcome> by mutableStateOf(emptyMap())" in
      normalized("common/src/commonMain/kotlin/chat/popopx/common/signal/PopopxSilentSignalingRouter.kt"))
  }

  @Test
  fun cardsSeedRedeemedAndClaimedStateFromPersistedReplayGuard() {
    val cards = normalized("common/src/commonMain/kotlin/chat/popopx/common/views/commerce/PopopxCommerceCards.kt")
    val seed = "var immediate by remember(payload.voucherId) { mutableStateOf<PopopxRedemptionOutcome?>( " +
      "if (credits.hasRedeemed(payload.voucherId)) PopopxRedemptionOutcome.Completed(payload.voucherId) else null ) }"
    val seeds = Regex(Regex.escape(seed)).findAll(cards).count()
    assertEquals(2, seeds, "gift and credit-gift cards must seed redeemed state from the replay guard")
    assertTrue(
      "var opened by remember(payload.packetId) { mutableStateOf(credits.hasClaimed(payload.packetId)) }" in cards,
      "red packet card must seed opened state from the replay guard",
    )
  }
}
