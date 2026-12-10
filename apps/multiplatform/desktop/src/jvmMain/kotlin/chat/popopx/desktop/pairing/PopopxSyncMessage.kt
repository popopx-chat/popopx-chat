package chat.popopx.desktop.pairing

import chat.popopx.common.model.CIContent
import chat.popopx.common.model.CIDeleted
import chat.popopx.common.model.CIDirection
import chat.popopx.common.model.CIFile
import chat.popopx.common.model.CIFileStatus
import chat.popopx.common.model.CIMeta
import chat.popopx.common.model.CIQuote
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.FileProtocol
import chat.popopx.common.model.MsgContent
import chat.popopx.common.model.MsgReceiptStatus
import chat.popopx.common.model.SndCIStatusProgress
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * One chat-plane message as the phone sends it, on both wires:
 *
 * - MESSAGE envelopes carry a flat urlencoded payload (`chat`, `msg`, `ts`, `dir`, `text`, optional
 *   `type`/`name`/`mime`/`size`/`xftp`/`thumb`/`dur`/`qid`/`qtext`/`qts`/`receipt`/`deleted`/`deletedAt`);
 * - HISTORY_SNAPSHOT rows are JSON objects with the same names plus optional nested `file` and `quote`.
 *
 * The fields beyond the original text contract are additive: a text-only sender keeps working
 * unchanged, and a row that arrives without `text` but with media metadata still lands. A row
 * marked deleted is imported as a tombstone — [buildSyncedChatItem] never carries its plaintext
 * into the item, even if the sender mistakenly included it.
 *
 * Thumbnails travel base64: the phone's preview image is exactly what the desktop's media renderer
 * consumes, so an imported photo shows the thumbnail without any file download.
 */
internal data class SyncMessageRow(
  val chat: Long,
  val msg: Long,
  val ts: Long,
  val dir: String,
  val text: String,
  val type: String = "text",
  val fileName: String? = null,
  val fileMime: String? = null,
  val fileSize: Long? = null,
  val fileXftp: String? = null,
  val thumb: String? = null,
  val durationSec: Int? = null,
  val quoteId: Long? = null,
  val quoteText: String? = null,
  val quoteTs: Long? = null,
  val receipt: String? = null,
  val deletedAtMs: Long? = null,
) {
  val sent: Boolean get() = dir == "snd"

  companion object {
    /** Bound on a base64 thumbnail: a preview, not a photograph; anything larger is dropped, not decoded. */
    const val MAX_THUMB_CHARS = 512_000

    fun fromPayload(payload: Map<String, String>): SyncMessageRow? {
      val chat = payload["chat"]?.toLongOrNull() ?: return null
      val msg = payload["msg"]?.toLongOrNull() ?: return null
      val ts = payload["ts"]?.toLongOrNull() ?: Clock.System.now().toEpochMilliseconds()
      val deleted = payload["deleted"]?.let { it == "1" || it.equals("true", ignoreCase = true) } == true
      val deletedAt = if (deleted) (payload["deletedAt"] ?: payload["dts"])?.toLongOrNull() ?: ts else null
      return SyncMessageRow(
        chat = chat,
        msg = msg,
        ts = ts,
        dir = payload["dir"] ?: "",
        text = payload["text"] ?: "",
        type = normalizeType(payload["type"], payload["mime"]),
        fileName = payload["name"]?.takeIf { it.isNotBlank() }?.take(256),
        fileMime = payload["mime"]?.takeIf { it.isNotBlank() }?.take(128),
        fileSize = payload["size"]?.toLongOrNull(),
        fileXftp = payload["xftp"]?.takeIf { it.isNotBlank() },
        thumb = payload["thumb"]?.takeIf { it.isNotEmpty() && it.length <= MAX_THUMB_CHARS },
        durationSec = payload["dur"]?.toIntOrNull(),
        quoteId = payload["qid"]?.toLongOrNull(),
        quoteText = payload["qtext"]?.takeIf { it.isNotEmpty() },
        quoteTs = payload["qts"]?.toLongOrNull(),
        receipt = payload["receipt"]?.lowercase()?.takeIf { it.isNotEmpty() },
        deletedAtMs = deletedAt,
      )
    }

    fun fromJson(obj: JsonObject): SyncMessageRow? {
      fun str(key: String): String? = (obj[key] as? JsonPrimitive)?.contentOrNull
      fun long(key: String): Long? = (obj[key] as? JsonPrimitive)?.longOrNull
      val chat = long("chat") ?: return null
      val msg = long("msg") ?: return null
      val ts = long("ts") ?: Clock.System.now().toEpochMilliseconds()
      val file = obj["file"] as? JsonObject
      val quote = obj["quote"] as? JsonObject
      fun fileStr(key: String): String? =
        (file?.get(key) as? JsonPrimitive)?.contentOrNull ?: str(key)
      fun fileLong(key: String): Long? =
        (file?.get(key) as? JsonPrimitive)?.longOrNull ?: long(key)
      val mime = fileStr("mime")?.takeIf { it.isNotBlank() }?.take(128)
      val deletedAt = when (val el = obj["deleted"]) {
        is JsonPrimitive -> when {
          el.booleanOrNull == true -> long("deletedAt") ?: long("dts") ?: ts
          else -> el.longOrNull
        }
        is JsonObject -> (el["atMs"] as? JsonPrimitive)?.longOrNull ?: (el["at"] as? JsonPrimitive)?.longOrNull
        else -> long("deletedAt") ?: long("dts")
      }?.takeIf { it > 0 }
      return SyncMessageRow(
        chat = chat,
        msg = msg,
        ts = ts,
        dir = str("dir") ?: "",
        text = str("text") ?: "",
        type = normalizeType(str("type"), mime),
        fileName = fileStr("name")?.takeIf { it.isNotBlank() }?.take(256),
        fileMime = mime,
        fileSize = fileLong("size"),
        fileXftp = fileStr("xftp")?.takeIf { it.isNotBlank() },
        thumb = str("thumb")?.takeIf { it.isNotEmpty() && it.length <= MAX_THUMB_CHARS },
        durationSec = ((file?.get("dur") ?: obj["dur"]) as? JsonPrimitive)?.contentOrNull?.toIntOrNull(),
        quoteId = ((quote?.get("id") ?: obj["qid"]) as? JsonPrimitive)?.longOrNull,
        quoteText = (((quote?.get("text") ?: obj["qtext"]) as? JsonPrimitive)?.contentOrNull)?.takeIf { it.isNotEmpty() },
        quoteTs = ((quote?.get("ts") ?: obj["qts"]) as? JsonPrimitive)?.longOrNull,
        receipt = str("receipt")?.lowercase()?.takeIf { it.isNotEmpty() },
        deletedAtMs = deletedAt,
      )
    }

    /** A sender that names no type but carries an attachment still lands as the right family. */
    private fun normalizeType(raw: String?, mime: String?): String {
      val type = raw?.lowercase()?.takeIf { it.isNotBlank() }
      return when {
        type != null -> type
        mime == null -> "text"
        mime.startsWith("image/") -> "image"
        mime.startsWith("video/") -> "video"
        mime.startsWith("audio/") -> "voice"
        else -> "file"
      }
    }
  }
}

/**
 * The ChatItem for one synced row. Pure so the codec and the landing rules are testable without a
 * chat model: media keeps its file metadata (name/MIME/size/XFTP pointer/thumbnail), a quote keeps
 * its excerpt, and a tombstone keeps only the deleted marker.
 */
internal fun buildSyncedChatItem(row: SyncMessageRow, direction: CIDirection): ChatItem {
  val sent = row.sent
  val ts = Instant.fromEpochMilliseconds(row.ts)
  val deletedAt = row.deletedAtMs
  val status: CIStatus = when {
    sent -> if (row.receipt == "delivered") {
      CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete)
    } else {
      CIStatus.SndSent(SndCIStatusProgress.Complete)
    }
    else -> if (row.receipt == "new") CIStatus.RcvNew() else CIStatus.RcvRead()
  }
  if (deletedAt != null) {
    // A recalled row must never re-expose its plaintext, whatever the payload still claims.
    val empty = if (sent) {
      CIContent.SndMsgContent(MsgContent.MCText(""))
    } else {
      CIContent.RcvMsgContent(MsgContent.MCText(""))
    }
    return ChatItem(
      chatDir = direction,
      meta = CIMeta.getSample(
        row.msg, ts, "", status,
        itemDeleted = CIDeleted.Deleted(Instant.fromEpochMilliseconds(deletedAt)),
        deletable = false, editable = false,
      ),
      content = empty,
      reactions = emptyList(),
    )
  }
  val file = syncedFile(row, sent)
  val content = when (row.type) {
    "image" -> wrap(sent, MsgContent.MCImage(row.text, row.thumb.orEmpty()))
    "video" -> wrap(sent, MsgContent.MCVideo(row.text, row.thumb.orEmpty(), row.durationSec ?: 0))
    "voice" -> wrap(sent, MsgContent.MCVoice(row.text, row.durationSec ?: 0))
    "file" -> wrap(sent, MsgContent.MCFile(row.text))
    else -> wrap(sent, MsgContent.MCText(row.text))
  }
  val quote = row.quoteText?.let { excerpt ->
    CIQuote(
      chatDir = null,
      itemId = null,
      sentAt = Instant.fromEpochMilliseconds(row.quoteTs ?: row.ts),
      content = MsgContent.MCText(excerpt),
    )
  }
  return ChatItem(
    chatDir = direction,
    meta = CIMeta.getSample(row.msg, ts, row.text, status, deletable = false, editable = false),
    content = content,
    quotedItem = quote,
    reactions = emptyList(),
    file = file,
  )
}

private fun wrap(sent: Boolean, content: MsgContent): CIContent =
  if (sent) CIContent.SndMsgContent(content) else CIContent.RcvMsgContent(content)

/**
 * The attachment record of a synced media/file row. The encrypted download pointer is metadata on
 * this Mac — the file itself lives in the phone's XFTP, so the status is the completed form without
 * a local source: the card renders name/size, and opening it truthfully answers "file not found"
 * instead of pretending a transfer that never happened.
 */
private fun syncedFile(row: SyncMessageRow, sent: Boolean): CIFile? {
  if (row.type == "text") return null
  return CIFile(
    fileId = row.msg,
    fileName = row.fileName.orEmpty(),
    fileSize = row.fileSize ?: 0L,
    fileSource = null,
    fileStatus = if (sent) CIFileStatus.SndComplete else CIFileStatus.RcvComplete,
    fileProtocol = if (row.fileXftp != null) FileProtocol.XFTP else FileProtocol.SMP,
  )
}
