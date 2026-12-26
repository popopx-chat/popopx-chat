package chat.popopx.app.commerce

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

// Sending a gift card or red packet is: confirm → debit/sign → send → close every sheet → return to
// the chat and land on the bubble that just landed. These gates pin the awkward parts: a
// synchronous busy claim before the coroutine is dispatched (same-frame double tap), the send body
// surviving sheet dismissal (NonCancellable), closing before handing the item id up, and the chat
// view closing modals and scrolling to the returned row id.

class PopopxCardSendFlowContractTest {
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
  fun redPacketSheetLocksTapsClosesAndReportsTheSentItem() {
    val sheet = normalized("common/src/commonMain/kotlin/chat/popopx/common/views/commerce/PopopxSendRedPacketSheet.kt")

    for (token in listOf(
      "onSendText: suspend (String) -> PopopxSilentSendOutcome?,",
      "onSentItem: (Long?) -> Unit = {},",
      "if (stage is PacketStage.Busy) return stage = PacketStage.Busy scope.launch(start = CoroutineStart.UNDISPATCHED) {",
      "withContext(NonCancellable) { onSendText(text) }",
      "if (outcome != null) { stage = PacketStage.Sent(packet) haptics.performHapticFeedback(HapticFeedbackType.LongPress) close() onSentItem(outcome.itemId) } else { stage = PacketStage.Undelivered(packet, text) }",
      "loading = stage is PacketStage.Busy, loadingText = PopopxRedPacketCopy.sending(),",
      "if (confirming) { confirming = false performSend(intentAmount, intentNote) }",
      "onClick = { deliver(current.packet, current.text) }",
    )) {
      assertTrue(token in sheet, "red packet sheet missing send/close token: $token")
    }

    val busy = sheet.indexOf("if (stage is PacketStage.Busy) return")
    val claim = sheet.indexOf("stage = PacketStage.Busy", busy)
    val launch = sheet.indexOf("scope.launch(start = CoroutineStart.UNDISPATCHED)", claim)
    assertTrue(busy >= 0 && claim > busy && launch > claim, "the busy claim must be synchronous before the coroutine starts")

    val sent = sheet.indexOf("stage = PacketStage.Sent(packet)")
    val close = sheet.indexOf("close()", sent)
    val callback = sheet.indexOf("onSentItem(outcome.itemId)", close)
    assertTrue(sent >= 0 && close > sent && callback > close, "close the sheet before reporting the row id")

    val confirmGuard = sheet.indexOf("if (!confirming && balance >= amount)")
    val confirmClear = sheet.indexOf("if (confirming) { confirming = false performSend(intentAmount, intentNote) }", confirmGuard)
    assertTrue(confirmGuard >= 0 && confirmClear > confirmGuard, "dialog confirm must read-and-clear its synchronous gate")
  }

  @Test
  fun giftCardPresenterLocksSendClosesItsPendingCardAndHandsTheRowIdToTheSheet() {
    val sheet = normalized("common/src/commonMain/kotlin/chat/popopx/common/views/commerce/PopopxGiftBadgeCardSheet.kt")

    for (token in listOf(
      "onSentItem: (Long?) -> Unit = {},",
      "onSent = { itemId -> close() onSentItem(itemId) },",
      "if (busySending) return busySending = true message = null scope.launch(start = CoroutineStart.UNDISPATCHED) {",
      "val outcome: PopopxSilentSendOutcome? = if (isCreditCard) {",
      "withContext(NonCancellable) { router.sendCreditGiftCardTracked(creditGiftCardMessageText(payload), target) }",
      "withContext(NonCancellable) { router.sendGiftCardTracked(giftCardMessageText(payload), target) }",
      "if (outcome != null) { showToast(PopopxGiftCardCopy.sent()) haptics.performHapticFeedback(HapticFeedbackType.LongPress) close() onSent(outcome.itemId) } else { message = PopopxGiftCardCopy.sendFailed() }",
      "finally { busySending = false }",
      "loading = busySending, onClick = { sendToContact(contactId) }",
    )) {
      assertTrue(token in sheet, "gift sheet/presenter missing send/close token: $token")
    }

    val busy = sheet.indexOf("if (busySending) return")
    val claim = sheet.indexOf("busySending = true", busy)
    val launch = sheet.indexOf("scope.launch(start = CoroutineStart.UNDISPATCHED)", claim)
    assertTrue(busy >= 0 && claim > busy && launch > claim, "the busy claim must precede the coroutine launch")

    val sent = sheet.indexOf("if (outcome != null) { showToast(PopopxGiftCardCopy.sent())")
    val close = sheet.indexOf("close()", sent)
    val callback = sheet.indexOf("onSent(outcome.itemId)", close)
    assertTrue(sent >= 0 && close > sent && callback > close, "the presenter must close before reporting the sent row id")

    val presenterClose = sheet.indexOf("onSent = { itemId -> close() onSentItem(itemId) }")
    val sheetClose = sheet.indexOf("close()", presenterClose)
    val sheetCallback = sheet.indexOf("onSentItem(itemId)", sheetClose)
    assertTrue(presenterClose >= 0 && sheetClose > presenterClose && sheetCallback > sheetClose, "both modal layers must close")
  }

  @Test
  fun theComposerHandsTheSentRowIdFromHostSendUpToTheChatView() {
    val compose = normalized("common/src/commonMain/kotlin/chat/popopx/common/views/chat/ComposeView.kt")

    for (token in listOf(
      "onSentItem: (Long?) -> Unit = {},",
      "suspend fun popopxSendStandaloneText(text: String): PopopxSilentSendOutcome?",
      "if (!PopopxMembershipGate.shared.allows(PopopxMembershipAction.SEND_MESSAGE)) return null",
      "return withContext(Dispatchers.Default) { send( chat, MsgContent.MCText(text), quoted = null, file = null, live = false, ttl = null, mentions = emptyMap(), sign = false )?.let { PopopxSilentSendOutcome(it.id) } }",
      "onSendText = { text -> popopxSendStandaloneText(text) }, onSentItem = onSentItem,",
      "PopopxGiftBadgeCardSheet( close = close, contactId = direct.contact.contactId, startWithCredits = creditsGift, onSentItem = onSentItem,",
    )) {
      assertTrue(token in compose, "ComposeView missing standalone send wiring: $token")
    }

    val chat = normalized("common/src/commonMain/kotlin/chat/popopx/common/views/chat/ChatView.kt")
    for (token in listOf(
      "onSentItem = { itemId -> if (itemId != null) scrollToItemId.value = itemId },",
      "if (chatsCtx.secondaryContextFilter == null) { LaunchedEffect(Unit) { snapshotFlow { scrollToItemId.value }.filterNotNull().collect { if (appPlatform.isAndroid) { ModalManager.end.closeModals() } scrollToItem(it) scrollToItemId.value = null } } }",
      "ChatPagination.Around(itemId, ChatPagination.PRELOAD_COUNT * 2)",
      "highlightedItems.value = setOf(itemId)",
    )) {
      assertTrue(token in chat, "ChatView missing post-send landing wiring: $token")
    }
  }
}
