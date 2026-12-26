package chat.popopx.app

import chat.popopx.common.eco.popopxEcoSuppressesTextOnHost
import chat.popopx.common.mesh.PopopxChatListLedger
import chat.popopx.common.mesh.PopopxChatListLedgerSnapshot
import chat.popopx.common.mesh.PopopxSyntheticInboxStore
import chat.popopx.common.model.CIContent
import chat.popopx.common.model.CIDirection
import chat.popopx.common.model.CIMeta
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.Contact
import chat.popopx.common.model.LocalProfile
import chat.popopx.common.model.MsgContent
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.datetime.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxHiddenPreviewTest {
  private val base = 1_800_000_000_000L
  private val hiddenId = 72L

  private fun isHidden(item: ChatItem): Boolean = item.id == hiddenId

  private fun item(id: Long, tsMs: Long, text: String): ChatItem = ChatItem(
    chatDir = CIDirection.DirectRcv(),
    meta = CIMeta.getSample(
      id = id,
      ts = Instant.fromEpochMilliseconds(tsMs),
      text = text,
      status = CIStatus.RcvRead(),
    ),
    content = CIContent.RcvMsgContent(msgContent = MsgContent.MCText(text)),
    quotedItem = null,
    reactions = emptyList(),
    file = null,
  )

  private fun contact(id: Long, chatTsMs: Long? = null): Contact = Contact.sampleData.copy(
    contactId = id,
    localDisplayName = "peer$id",
    profile = LocalProfile.sampleData.copy(profileId = id, displayName = "peer$id", fullName = "peer$id"),
    chatTs = chatTsMs?.let { Instant.fromEpochMilliseconds(it) },
  )

  private fun chat(contactId: Long, items: List<ChatItem>, tsMs: Long? = null): Chat =
    Chat(remoteHostId = null, chatInfo = ChatInfo.Direct(contact(contactId, tsMs)), chatItems = items)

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

  @Test
  fun hiddenSignalPredicateRecognizesSilentSignalingRowsOnHost() {
    assertTrue(popopxEcoSuppressesTextOnHost("PPXREV1_ACK:abc"))
    assertTrue(popopxEcoSuppressesTextOnHost("::popopx_sys::{\"kind\":\"x\"}"))
    assertFalse(popopxEcoSuppressesTextOnHost("hello there"))
    assertFalse(popopxEcoSuppressesTextOnHost(null))
  }

  @Test
  fun ledgerPreviewSkipsHiddenSignalAndBacktracksToVisibleMessage() {
    val visible = item(70L, base - 10_000L, "old visible")
    val hidden = item(hiddenId, base, "PPXREV1_ACK:xyz")
    val preview = PopopxChatListLedger.effectivePreview(
      chat(4100L, listOf(visible, hidden), tsMs = base),
      PopopxChatListLedgerSnapshot.Empty,
      hiddenPreview = ::isHidden,
    )
    assertEquals(visible.id, preview.item?.id)
    assertEquals("old visible", preview.item?.meta?.itemText)
    assertEquals(base - 10_000L, preview.timestampMs)

    val allHidden = PopopxChatListLedger.effectivePreview(
      chat(4100L, listOf(hidden), tsMs = base - 50_000L),
      PopopxChatListLedgerSnapshot.Empty,
      hiddenPreview = ::isHidden,
    )
    assertNull(allHidden.item)
    assertEquals(base - 50_000L, allHidden.timestampMs)
  }

  @Test
  fun chatsContextKeepsVisiblePreviewWhenSignalItemAddedRemovedOrRefreshed() = runBlocking<Unit> {
    val ctx = ChatModel.ChatsContext(null, PopopxSyntheticInboxStore.inMemory(), ::isHidden)
    val cInfo = ChatInfo.Direct(contact(4101L))
    val visible = item(70L, base - 10_000L, "old visible")
    val hidden = item(hiddenId, base, "PPXREV1_ACK:xyz")
    withContext(Dispatchers.Main) { ctx.updateChats(listOf(chat(4101L, listOf(visible)))) }
    assertEquals(listOf(visible.id), ctx.chats.value.single().chatItems.map { it.id })

    withContext(Dispatchers.Main) { ctx.addChatItem(null, cInfo, hidden) }
    assertEquals(listOf(visible.id), ctx.chats.value.single().chatItems.map { it.id })

    withContext(Dispatchers.Main) { ctx.removeChatItem(null, cInfo, hidden) }
    assertEquals(listOf(visible.id), ctx.chats.value.single().chatItems.map { it.id })

    withContext(Dispatchers.Main) { ctx.updateChats(listOf(chat(4101L, listOf(hidden)))) }
    assertEquals(listOf(visible.id), ctx.chats.value.single().chatItems.map { it.id })
  }

  @Test
  fun chatsContextNewChatWithHiddenPreviewStaysEmpty() = runBlocking<Unit> {
    val ctx = ChatModel.ChatsContext(null, PopopxSyntheticInboxStore.inMemory(), ::isHidden)
    val cInfo = ChatInfo.Direct(contact(4103L))
    val hidden = item(hiddenId, base, "PPXREV1_ACK:xyz")
    withContext(Dispatchers.Main) { ctx.addChatItem(null, cInfo, hidden) }
    assertTrue(ctx.chats.value.single().chatItems.isEmpty())
  }

  @Test
  fun chatsContextStillMarksVisibleDeletionAsDeleted() = runBlocking<Unit> {
    val ctx = ChatModel.ChatsContext(null, PopopxSyntheticInboxStore.inMemory(), ::isHidden)
    val cInfo = ChatInfo.Direct(contact(4102L))
    val visible = item(71L, base, "hello")
    withContext(Dispatchers.Main) { ctx.updateChats(listOf(chat(4102L, listOf(visible)))) }
    withContext(Dispatchers.Main) { ctx.removeChatItem(null, cInfo, visible) }
    val preview = ctx.chats.value.single().chatItems.single()
    assertEquals(-1L, preview.id)
    assertIs<CIContent.RcvDeleted>(preview.content)
  }

  @Test
  fun chatsContextFillsPreviewBackfilledAfterCoreStart() = runBlocking<Unit> {
    val ctx = ChatModel.ChatsContext(null, PopopxSyntheticInboxStore.inMemory(), ::isHidden)
    val hidden = item(hiddenId, base, "PPXREV1_ACK:xyz")
    val visible = item(70L, base - 10_000L, "old visible")
    withContext(Dispatchers.Main) { ctx.updateChats(listOf(chat(4104L, listOf(hidden), tsMs = base))) }
    assertTrue(ctx.chats.value.single().chatItems.isEmpty())

    withContext(Dispatchers.Main) { ctx.fillMissingPreviews(listOf(chat(4104L, listOf(visible), tsMs = base))) }
    assertEquals(listOf(visible.id), ctx.chats.value.single().chatItems.map { it.id })
    val preview = PopopxChatListLedger.effectivePreview(
      ctx.chats.value.single(),
      PopopxChatListLedgerSnapshot.Empty,
      hiddenPreview = ::isHidden,
    )
    assertEquals(visible.id, preview.item?.id)
    assertEquals(base - 10_000L, preview.timestampMs)
  }

  @Test
  fun fillMissingPreviewsKeepsExistingVisiblePreview() = runBlocking<Unit> {
    val ctx = ChatModel.ChatsContext(null, PopopxSyntheticInboxStore.inMemory(), ::isHidden)
    val current = item(71L, base, "newer visible")
    val stale = item(70L, base - 10_000L, "old visible")
    withContext(Dispatchers.Main) { ctx.updateChats(listOf(chat(4105L, listOf(current), tsMs = base))) }
    withContext(Dispatchers.Main) { ctx.fillMissingPreviews(listOf(chat(4105L, listOf(stale), tsMs = base))) }
    assertEquals(listOf(current.id), ctx.chats.value.single().chatItems.map { it.id })
  }

  @Test
  fun coldStartRefreshesDeferredHiddenPreviewsAfterCoreChatStarts() {
    val source = repoFile("common/src/commonMain/kotlin/chat/popopx/common/model/PopopxAPI.kt")
      .readText()
      .replace(Regex("\\s+"), " ")
    val start = source.indexOf("suspend fun startChat(user: User)")
    val end = source.indexOf("suspend fun startChatWithoutUser()", start)
    assertTrue(start >= 0 && end > start)
    val body = source.substring(start, end)
    val startChatCall = body.indexOf("apiStartChat()")
    val refreshCall = body.indexOf("refreshDeferredHiddenPreviews()")
    assertTrue(startChatCall >= 0 && refreshCall > startChatCall)
    assertTrue("(res.err as? ChatError.ChatErrorChat)?.errorType is ChatErrorType.ChatNotStarted" in source)
  }
}
