package chat.popopx.desktop.pairing

import chat.popopx.common.model.CIDeleted
import chat.popopx.common.model.CIDirection
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.FileProtocol
import chat.popopx.common.model.MsgContent
import chat.popopx.common.model.MsgReceiptStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

// The chat-plane codec both wires share: flat urlencoded MESSAGE payloads and JSON HISTORY rows.
// The properties that matter are the ones where a wrong answer is silent — a tombstone that still
// carries its plaintext, a media row that loses its attachment metadata, or a quote excerpt that
// never reaches the imported item. All fixtures are fabricated ids and links.

class PopopxSyncMessageTest {
  private val rcv: CIDirection = CIDirection.DirectRcv()

  @Test
  fun aTextMessageRoundTripsEveryRequiredField() {
    val row = assertNotNull(
      SyncMessageRow.fromPayload(mapOf("chat" to "10", "msg" to "20", "ts" to "1700000000000", "dir" to "rcv", "text" to "hello")),
    )
    assertEquals(10L, row.chat)
    assertEquals(20L, row.msg)
    assertEquals(1_700_000_000_000L, row.ts)
    assertEquals("rcv", row.dir)
    assertEquals("text", row.type)
    assertEquals(false, row.sent)

    val item = buildSyncedChatItem(row, rcv)
    assertEquals(20L, item.id)
    assertEquals("hello", item.meta.itemText)
    assertEquals("hello", assertIs<MsgContent.MCText>(item.content.msgContent).text)
    assertIs<CIStatus.RcvRead>(item.meta.itemStatus, "a received row without a receipt marker reads as seen")
    assertNull(item.file)
    assertNull(item.quotedItem)
  }

  @Test
  fun chatAndMessageIdsAreRequired() {
    assertNull(SyncMessageRow.fromPayload(mapOf("msg" to "20", "text" to "hello")), "no chat id")
    assertNull(SyncMessageRow.fromPayload(mapOf("chat" to "10", "text" to "hello")), "no message id")
    assertNull(SyncMessageRow.fromPayload(mapOf("chat" to "x", "msg" to "20")), "non-numeric chat id")
    assertNull(SyncMessageRow.fromJson(Json.parseToJsonElement("""{"msg":20,"text":"hello"}""").jsonObject))
  }

  @Test
  fun mediaRowsKeepTheirAttachmentMetadata() {
    val row = assertNotNull(
      SyncMessageRow.fromPayload(
        mapOf(
          "chat" to "10", "msg" to "21", "ts" to "1000", "dir" to "snd", "text" to "caption",
          "type" to "image", "name" to "photo.jpg", "mime" to "image/jpeg", "size" to "4096",
          "xftp" to "xftp://fabricated.invalid/abc", "thumb" to "aGVsbG8=",
        ),
      ),
    )
    assertEquals("image", row.type)
    assertEquals("photo.jpg", row.fileName)
    assertEquals("image/jpeg", row.fileMime)
    assertEquals(4096L, row.fileSize)
    assertEquals("xftp://fabricated.invalid/abc", row.fileXftp)
    assertEquals("aGVsbG8=", row.thumb)

    val item = buildSyncedChatItem(row, CIDirection.DirectSnd())
    val media = assertIs<MsgContent.MCImage>(item.content.msgContent)
    assertEquals("caption", media.text)
    assertEquals("aGVsbG8=", media.image)
    assertIs<CIStatus.SndSent>(item.meta.itemStatus)
    val file = assertNotNull(item.file, "an image without a file row loses its open behaviour")
    assertEquals(21L, file.fileId)
    assertEquals("photo.jpg", file.fileName)
    assertEquals(4096L, file.fileSize)
    assertEquals(FileProtocol.XFTP, file.fileProtocol)
  }

  @Test
  fun attachmentTypeIsInferredFromTheMimeWhenTheSenderNamesNone() {
    assertEquals("image", assertNotNull(SyncMessageRow.fromPayload(mapOf("chat" to "1", "msg" to "2", "mime" to "image/png"))).type)
    assertEquals("video", assertNotNull(SyncMessageRow.fromPayload(mapOf("chat" to "1", "msg" to "2", "mime" to "video/mp4"))).type)
    assertEquals("voice", assertNotNull(SyncMessageRow.fromPayload(mapOf("chat" to "1", "msg" to "2", "mime" to "audio/ogg"))).type)
    assertEquals("file", assertNotNull(SyncMessageRow.fromPayload(mapOf("chat" to "1", "msg" to "2", "mime" to "application/pdf"))).type)
    assertEquals("text", assertNotNull(SyncMessageRow.fromPayload(mapOf("chat" to "1", "msg" to "2"))).type)
  }

  @Test
  fun voiceAndFileRowsCarryTheirOwnContentFamilies() {
    val voice = assertNotNull(
      SyncMessageRow.fromPayload(mapOf("chat" to "1", "msg" to "3", "type" to "voice", "dur" to "7", "dir" to "rcv")),
    )
    val voiceContent = assertIs<MsgContent.MCVoice>(buildSyncedChatItem(voice, rcv).content.msgContent)
    assertEquals(7, voiceContent.duration)

    val video = assertNotNull(
      SyncMessageRow.fromPayload(
        mapOf("chat" to "1", "msg" to "4", "type" to "video", "dur" to "12", "thumb" to "aGVsbG8=", "dir" to "rcv"),
      ),
    )
    val videoContent = assertIs<MsgContent.MCVideo>(buildSyncedChatItem(video, rcv).content.msgContent)
    assertEquals("aGVsbG8=", videoContent.image)
    assertEquals(12, videoContent.duration)

    val file = assertNotNull(
      SyncMessageRow.fromPayload(mapOf("chat" to "1", "msg" to "5", "type" to "file", "name" to "doc.pdf", "dir" to "rcv")),
    )
    val item = buildSyncedChatItem(file, rcv)
    assertIs<MsgContent.MCFile>(item.content.msgContent)
    assertEquals(FileProtocol.SMP, item.file?.fileProtocol, "no xftp pointer means the SMP protocol carried it")
    assertEquals("doc.pdf", item.file?.fileName)
  }

  @Test
  fun aTombstoneNeverReExposesItsPlaintext() {
    // The sender marked the row deleted but the payload still carries the original text; the
    // imported item must hold only the deletion marker, on both wire shapes.
    val flat = assertNotNull(
      SyncMessageRow.fromPayload(
        mapOf("chat" to "10", "msg" to "30", "ts" to "1000", "dir" to "rcv", "text" to "secret", "deleted" to "1", "deletedAt" to "2000"),
      ),
    )
    assertEquals(2000L, flat.deletedAtMs)
    val item = buildSyncedChatItem(flat, rcv)
    assertEquals("", assertIs<MsgContent.MCText>(item.content.msgContent).text, "a tombstone keeps no plaintext")
    assertEquals("", item.meta.itemText)
    val deleted = assertIs<CIDeleted.Deleted>(item.meta.itemDeleted)
    assertEquals(Instant.fromEpochMilliseconds(2000), deleted.deletedTs)

    // JSON form: boolean `deleted` falls back to ts; an object form names the instant.
    val boolRow = assertNotNull(
      SyncMessageRow.fromJson(
        Json.parseToJsonElement("""{"chat":10,"msg":31,"ts":1234,"dir":"rcv","text":"secret","deleted":true}""").jsonObject,
      ),
    )
    assertEquals(1234L, boolRow.deletedAtMs)
    val atRow = assertNotNull(
      SyncMessageRow.fromJson(
        Json.parseToJsonElement("""{"chat":10,"msg":32,"ts":1234,"dir":"snd","text":"secret","deleted":{"atMs":5678}}""").jsonObject,
      ),
    )
    assertEquals(5678L, atRow.deletedAtMs)
    assertIs<CIStatus.SndSent>(buildSyncedChatItem(atRow, CIDirection.DirectSnd()).meta.itemStatus)
  }

  @Test
  fun liveRowsAreNotTombstones() {
    val row = assertNotNull(
      SyncMessageRow.fromPayload(mapOf("chat" to "10", "msg" to "33", "text" to "still here", "deleted" to "false")),
    )
    assertNull(row.deletedAtMs)
    assertNull(buildSyncedChatItem(row, rcv).meta.itemDeleted)
  }

  @Test
  fun quoteExcerptsAndReceiptsLandOnTheItem() {
    val row = assertNotNull(
      SyncMessageRow.fromPayload(
        mapOf(
          "chat" to "10", "msg" to "40", "ts" to "5000", "dir" to "snd", "text" to "answering",
          "qid" to "39", "qtext" to "the question", "qts" to "4000", "receipt" to "Delivered",
        ),
      ),
    )
    assertEquals("delivered", row.receipt, "receipt markers normalize to lower case")
    val item = buildSyncedChatItem(row, CIDirection.DirectSnd())
    val quote = assertNotNull(item.quotedItem)
    assertEquals("the question", assertIs<MsgContent.MCText>(quote.content).text)
    assertEquals(Instant.fromEpochMilliseconds(4000), quote.sentAt)
    assertIs<CIStatus.SndRcvd>(item.meta.itemStatus)
    assertEquals(MsgReceiptStatus.Ok, (item.meta.itemStatus as CIStatus.SndRcvd).msgRcptStatus)

    val twoWay = assertNotNull(SyncMessageRow.fromPayload(mapOf("chat" to "1", "msg" to "41", "receipt" to "new")))
    assertIs<CIStatus.RcvNew>(buildSyncedChatItem(twoWay, rcv).meta.itemStatus)
  }

  @Test
  fun jsonHistoryRowsAcceptNestedFileAndQuoteObjects() {
    val row = assertNotNull(
      SyncMessageRow.fromJson(
        Json.parseToJsonElement(
          """
          {"chat":50,"msg":60,"ts":7000,"dir":"snd","text":"",
           "file":{"name":"report.pdf","mime":"application/pdf","size":900,"xftp":"xftp://fabricated.invalid/q"},
           "quote":{"id":59,"text":"earlier words","ts":6500}}
          """.trimIndent(),
        ).jsonObject,
      ),
    )
    assertEquals("file", row.type, "the nested file's mime infers the family when no type is named")
    assertEquals("report.pdf", row.fileName)
    assertEquals(900L, row.fileSize)
    assertEquals("earlier words", row.quoteText)
    assertEquals(6500L, row.quoteTs)
    assertEquals(59L, row.quoteId)
    assertEquals("xftp://fabricated.invalid/q", row.fileXftp)
  }

  @Test
  fun oversizedThumbnailsAreDroppedNotDecoded() {
    val oversized = "A".repeat(SyncMessageRow.MAX_THUMB_CHARS + 1)
    val row = assertNotNull(
      SyncMessageRow.fromPayload(mapOf("chat" to "1", "msg" to "2", "type" to "image", "thumb" to oversized)),
    )
    assertNull(row.thumb, "a preview beyond the cap is dropped at intake")
  }

  @Test
  fun payloadsAreBoundedBeforeTheyReachTheModel() {
    val row = assertNotNull(
      SyncMessageRow.fromPayload(mapOf("chat" to "1", "msg" to "2", "name" to "n".repeat(400), "mime" to "m".repeat(200))),
    )
    assertEquals(256, row.fileName?.length)
    assertEquals(128, row.fileMime?.length)
  }
}
