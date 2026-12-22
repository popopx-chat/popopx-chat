package chat.popopx.common.mesh

import chat.popopx.common.model.API
import chat.popopx.common.model.CC
import chat.popopx.common.model.CR
import chat.popopx.common.model.ChatModel
import chat.popopx.common.platform.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

sealed class PopopxCarrierSqlResult {
  data class Rows(val columns: List<String>, val rows: List<List<String>>) : PopopxCarrierSqlResult()
  data class Failed(val reason: String) : PopopxCarrierSqlResult()
}

fun interface PopopxCarrierSqlExecutor {
  suspend fun execute(rhId: Long?, sql: String): PopopxCarrierSqlResult
}

sealed class PopopxCarrierItemOutcome {
  data class Rewritten(val plaintext: String?) : PopopxCarrierItemOutcome()
  data class Deleted(val reason: String) : PopopxCarrierItemOutcome()
  data class NotFound(val reason: String = "item_not_found") : PopopxCarrierItemOutcome()
  data class Failed(val reason: String) : PopopxCarrierItemOutcome()
}

data class PopopxCarrierScrubSummary(
  val completed: Boolean,
  val itemsRewritten: Int = 0,
  val itemsDeleted: Int = 0,
  val versionsRewritten: Int = 0,
  val versionsDeleted: Int = 0,
  val messagesRewritten: Int = 0,
  val messagesDeleted: Int = 0,
  val reactionsRewritten: Int = 0,
  val reactionsDeleted: Int = 0,
  val leftover: Int = 0,
  val error: String? = null,
)

/**
 * Rewrites `PPXBRG1:` mesh bridge carrier rows in the core SQLite store into their opened plaintext
 * and deletes invalid or duplicate carrier rows with a read-back check. The core only allows
 * `/sql chat` on the local controller (`allowRemoteCommand ExecChatStoreSQL _ = False`), so remote
 * hosts are rejected by the production executor instead of pretending to scrub them.
 */
class PopopxMeshCarrierStore(
  private val sql: PopopxCarrierSqlExecutor,
) {
  suspend fun rewriteCarrierItem(
    rhId: Long?,
    itemId: Long,
    plaintextOverride: String? = null,
    resolver: (String) -> String?,
  ): PopopxCarrierItemOutcome {
    if (itemId <= 0L) return PopopxCarrierItemOutcome.Failed("invalid_item_id")
    val rows = queryRows(rhId, itemSelectSql(itemId))
      ?: return PopopxCarrierItemOutcome.Failed("item_select_failed")
    val row = rows.firstOrNull() ?: return PopopxCarrierItemOutcome.NotFound()
    val sent = row.value("sent") == "1"
    val contentText = decodeHexString(row.value("content_hex"))
      ?: return deleteAfterFailure(rhId, itemId, "content_hex_invalid")
    val itemText = decodeHexString(row.value("text_hex"))
      ?: return deleteAfterFailure(rhId, itemId, "text_hex_invalid")
    val quoteText = decodeHexStringOrNull(row.value("quoted_hex"))
    val bodyRaw = containsRawPrefixHex(row.value("body_hex"))
    val bindingRaw = containsRawPrefixHex(row.value("binding_hex"))
    val signaturesRaw = containsRawPrefixHex(row.value("signatures_hex"))

    val ownTextRaw = itemText.contains(RAW_PREFIX)
    val ownContentRaw = contentText.contains(RAW_PREFIX)
    val forcedPlaintext = plaintextOverride
    if (forcedPlaintext != null && forcedPlaintext.contains(RAW_PREFIX)) {
      return deleteAfterFailure(rhId, itemId, "plaintext_still_carrier")
    }
    val plaintext = when {
      forcedPlaintext != null -> forcedPlaintext
      ownTextRaw -> {
        val raw = itemText.takeIf { it.startsWith(RAW_PREFIX) } ?: extractRawString(contentText)
          ?: return deleteAfterFailure(rhId, itemId, "unresolvable_item")
        resolver(raw)
      }
      ownContentRaw -> {
        val raw = extractRawString(contentText) ?: return deleteAfterFailure(rhId, itemId, "unresolvable_content")
        resolver(raw)
      }
      else -> itemText
    }
    if ((forcedPlaintext != null || ownTextRaw || ownContentRaw) &&
      (plaintext == null || plaintext.contains(RAW_PREFIX))
    ) {
      return deleteAfterFailure(rhId, itemId, "unresolvable_item")
    }

    val rewriteOwn = forcedPlaintext != null || ownTextRaw || ownContentRaw
    val quoteHasRaw = quoteText?.contains(RAW_PREFIX) == true
    val quoteUpdate = if (quoteHasRaw) rewriteJsonStrings(quoteText, resolver) else null
    val clearQuote = quoteHasRaw && (quoteUpdate == null || quoteUpdate.contains(RAW_PREFIX))
    val clearSigned = rewriteOwn || bodyRaw || bindingRaw || signaturesRaw

    val sets = mutableListOf<String>()
    if (rewriteOwn) {
      val text = plaintext ?: return deleteAfterFailure(rhId, itemId, "missing_plaintext")
      val contentJson = databaseContentJson(sent = sent, text = text)
      sets += "item_content = ${sqlText(contentJson)}"
      sets += "item_text = ${sqlText(text)}"
      sets += "item_content_tag = '${if (sent) "sndMsgContent" else "rcvMsgContent"}'"
      sets += "msg_content_tag = 'text'"
      sets += "has_link = ${if (carrierHasLink(text)) 1 else 0}"
    }
    if (clearSigned) {
      sets += "msg_signed = NULL"
      sets += "item_msg_body = NULL"
      sets += "item_chat_binding = NULL"
      sets += "item_signatures = NULL"
      sets += "item_signed_by_group_member_id = NULL"
    }
    if (quoteHasRaw) {
      if (clearQuote) {
        sets += "quoted_shared_msg_id = NULL"
        sets += "quoted_sent_at = NULL"
        sets += "quoted_content = NULL"
        sets += "quoted_sent = NULL"
        sets += "quoted_member_id = NULL"
      } else {
        sets += "quoted_content = ${sqlText(quoteUpdate!!)}"
      }
    }
    if (sets.isNotEmpty()) {
      if (!executeOk(rhId, "UPDATE chat_items SET ${sets.joinToString(", ")} WHERE chat_item_id = $itemId")) {
        return deleteAfterFailure(rhId, itemId, "item_update_failed")
      }
    }
    if (!rewriteVersions(rhId, itemId, resolver)) {
      return deleteAfterFailure(rhId, itemId, "versions_rewrite_failed")
    }
    if (!rewriteLinkedMessages(rhId, itemId, resolver)) {
      return deleteAfterFailure(rhId, itemId, "messages_rewrite_failed")
    }
    val counts = itemRawCounts(rhId, itemId)
    if (counts == null || counts.any { it != 0 }) {
      return deleteAfterFailure(rhId, itemId, "verification_leftover")
    }
    return PopopxCarrierItemOutcome.Rewritten(plaintext ?: itemText)
  }

  suspend fun deleteCarrierItem(rhId: Long?, itemId: Long): Boolean {
    if (itemId <= 0L) return false
    val rows = queryRows(rhId, itemMetaSelectSql(itemId)) ?: return false
    if (rows.isEmpty()) return true
    val row = rows[0]
    val contactId = row.value("contact_id").toLongOrNull() ?: -1L
    val groupId = row.value("group_id").toLongOrNull() ?: -1L
    val sharedHex = row.value("shared_hex")
    val messageIds = linkedMessageIds(rhId, itemId)
    if (messageIds == null) return false

    if (sharedHex.isNotEmpty() && sharedHex.all { it.isHexDigit() }) {
      if (contactId > 0L &&
        !executeOk(rhId, "DELETE FROM chat_item_reactions WHERE contact_id = $contactId AND hex(shared_msg_id) = '$sharedHex'")
      ) return false
      if (groupId > 0L &&
        !executeOk(rhId, "DELETE FROM chat_item_reactions WHERE group_id = $groupId AND hex(shared_msg_id) = '$sharedHex'")
      ) return false
    }
    for (messageId in messageIds) {
      if (!deleteMessageSafely(rhId, messageId)) return false
    }
    if (!executeOk(rhId, "DELETE FROM chat_item_messages WHERE chat_item_id = $itemId")) return false
    if (!executeOk(rhId, "DELETE FROM chat_item_versions WHERE chat_item_id = $itemId")) return false
    if (!executeOk(rhId, "DELETE FROM chat_items WHERE chat_item_id = $itemId")) return false
    val verified = deleteVerificationCounts(rhId, itemId, messageIds, contactId, groupId, sharedHex)
    return verified != null && verified.all { it == 0 }
  }

  /** Removes every persisted `PPXREV1*:` carrier row, version, message and reaction with a read-back check. */
  suspend fun scrubReverseCarriers(rhId: Long?): PopopxCarrierScrubSummary {
    var itemsDeleted = 0
    var versionsDeleted = 0
    var messagesDeleted = 0
    var reactionsDeleted = 0
    val itemIds = queryIds(rhId, "SELECT chat_item_id AS item_id FROM chat_items WHERE $REVERSE_ITEM_PREDICATE")
      ?: return PopopxCarrierScrubSummary(completed = false, error = "reverse_items_scan_failed")
    for (itemId in itemIds) {
      if (!deleteCarrierItem(rhId, itemId)) {
        return PopopxCarrierScrubSummary(
          completed = false,
          itemsDeleted = itemsDeleted,
          versionsDeleted = versionsDeleted,
          messagesDeleted = messagesDeleted,
          reactionsDeleted = reactionsDeleted,
          error = "reverse_item_${itemId}_delete_failed",
        )
      }
      itemsDeleted += 1
    }
    val versionIds = queryIds(
      rhId,
      "SELECT chat_item_version_id AS version_id FROM chat_item_versions WHERE $REVERSE_VERSION_PREDICATE",
    ) ?: return PopopxCarrierScrubSummary(
      completed = false,
      itemsDeleted = itemsDeleted,
      versionsDeleted = versionsDeleted,
      messagesDeleted = messagesDeleted,
      reactionsDeleted = reactionsDeleted,
      error = "reverse_versions_scan_failed",
    )
    for (versionId in versionIds) {
      if (!executeOk(rhId, "DELETE FROM chat_item_versions WHERE chat_item_version_id = $versionId")) {
        return PopopxCarrierScrubSummary(
          completed = false,
          itemsDeleted = itemsDeleted,
          versionsDeleted = versionsDeleted,
          messagesDeleted = messagesDeleted,
          reactionsDeleted = reactionsDeleted,
          error = "reverse_version_${versionId}_delete_failed",
        )
      }
      versionsDeleted += 1
    }
    val messageIds = queryIds(
      rhId,
      "SELECT message_id FROM messages WHERE $REVERSE_MESSAGE_PREDICATE",
    ) ?: return PopopxCarrierScrubSummary(
      completed = false,
      itemsDeleted = itemsDeleted,
      versionsDeleted = versionsDeleted,
      messagesDeleted = messagesDeleted,
      reactionsDeleted = reactionsDeleted,
      error = "reverse_messages_scan_failed",
    )
    for (messageId in messageIds) {
      if (!deleteMessageSafely(rhId, messageId)) {
        return PopopxCarrierScrubSummary(
          completed = false,
          itemsDeleted = itemsDeleted,
          versionsDeleted = versionsDeleted,
          messagesDeleted = messagesDeleted,
          reactionsDeleted = reactionsDeleted,
          error = "reverse_message_${messageId}_delete_failed",
        )
      }
      messagesDeleted += 1
    }
    val reactionIds = queryIds(
      rhId,
      "SELECT chat_item_reaction_id AS reaction_id FROM chat_item_reactions WHERE $REVERSE_REACTION_PREDICATE",
    ) ?: return PopopxCarrierScrubSummary(
      completed = false,
      itemsDeleted = itemsDeleted,
      versionsDeleted = versionsDeleted,
      messagesDeleted = messagesDeleted,
      reactionsDeleted = reactionsDeleted,
      error = "reverse_reactions_scan_failed",
    )
    for (reactionId in reactionIds) {
      if (!executeOk(rhId, "DELETE FROM chat_item_reactions WHERE chat_item_reaction_id = $reactionId")) {
        return PopopxCarrierScrubSummary(
          completed = false,
          itemsDeleted = itemsDeleted,
          versionsDeleted = versionsDeleted,
          messagesDeleted = messagesDeleted,
          reactionsDeleted = reactionsDeleted,
          error = "reverse_reaction_${reactionId}_delete_failed",
        )
      }
      reactionsDeleted += 1
    }
    val leftover = reverseRawCounts(rhId) ?: return PopopxCarrierScrubSummary(
      completed = false,
      itemsDeleted = itemsDeleted,
      versionsDeleted = versionsDeleted,
      messagesDeleted = messagesDeleted,
      reactionsDeleted = reactionsDeleted,
      error = "reverse_verify_failed",
    )
    return PopopxCarrierScrubSummary(
      completed = leftover == 0,
      itemsDeleted = itemsDeleted,
      versionsDeleted = versionsDeleted,
      messagesDeleted = messagesDeleted,
      reactionsDeleted = reactionsDeleted,
      leftover = leftover,
      error = if (leftover == 0) null else "reverse_leftover_rows",
    )
  }

  suspend fun scrubLegacy(
    rhId: Long?,
    resolver: (String) -> String?,
  ): PopopxCarrierScrubSummary {
    var itemsRewritten = 0
    var itemsDeleted = 0
    var versionsRewritten = 0
    var versionsDeleted = 0
    var messagesRewritten = 0
    var messagesDeleted = 0
    var reactionsRewritten = 0
    var reactionsDeleted = 0

    val itemIds = queryIds(rhId, "SELECT chat_item_id AS item_id FROM chat_items WHERE $ITEM_RAW_PREDICATE")
      ?: return PopopxCarrierScrubSummary(completed = false, error = "items_scan_failed")
    for (itemId in itemIds) {
      val rows = queryRows(rhId, itemSelectSql(itemId))
        ?: return PopopxCarrierScrubSummary(completed = false, error = "item_read_failed")
      val row = rows.firstOrNull() ?: continue
      val itemText = decodeHexString(row.value("text_hex")) ?: ""
      val contentText = decodeHexString(row.value("content_hex")) ?: ""
      val ownRaw = itemText.contains(RAW_PREFIX) || contentText.contains(RAW_PREFIX)
      val rawCandidate = when {
        itemText.startsWith(RAW_PREFIX) -> itemText
        contentText.contains(RAW_PREFIX) -> extractRawString(contentText)
        else -> null
      }
      val plaintext = if (ownRaw) rawCandidate?.let(resolver) else null
      val outcome = rewriteCarrierItem(
        rhId = rhId,
        itemId = itemId,
        plaintextOverride = if (ownRaw) plaintext else null,
        resolver = resolver,
      )
      when (outcome) {
        is PopopxCarrierItemOutcome.Rewritten -> itemsRewritten += 1
        is PopopxCarrierItemOutcome.Deleted -> itemsDeleted += 1
        is PopopxCarrierItemOutcome.Failed -> return PopopxCarrierScrubSummary(
          completed = false,
          itemsRewritten = itemsRewritten,
          itemsDeleted = itemsDeleted,
          error = "item_${itemId}_${outcome.reason}",
        )
        is PopopxCarrierItemOutcome.NotFound -> {}
      }
    }

    versionsRewritten += scrubVersions(rhId, resolver)
    messagesRewritten += scrubMessages(rhId, resolver)
    reactionsRewritten += scrubReactions(rhId, resolver)
    val leftover = globalRawCounts(rhId) ?: return PopopxCarrierScrubSummary(
      completed = false,
      itemsRewritten = itemsRewritten,
      itemsDeleted = itemsDeleted,
      versionsRewritten = versionsRewritten,
      versionsDeleted = versionsDeleted,
      messagesRewritten = messagesRewritten,
      messagesDeleted = messagesDeleted,
      reactionsRewritten = reactionsRewritten,
      reactionsDeleted = reactionsDeleted,
      error = "verify_failed",
    )
    return PopopxCarrierScrubSummary(
      completed = leftover == 0,
      itemsRewritten = itemsRewritten,
      itemsDeleted = itemsDeleted,
      versionsRewritten = versionsRewritten,
      versionsDeleted = versionsDeleted,
      messagesRewritten = messagesRewritten,
      messagesDeleted = messagesDeleted,
      reactionsRewritten = reactionsRewritten,
      reactionsDeleted = reactionsDeleted,
      leftover = leftover,
      error = if (leftover == 0) null else "leftover_raw_rows",
    )
  }

  private suspend fun deleteAfterFailure(rhId: Long?, itemId: Long, reason: String): PopopxCarrierItemOutcome =
    if (deleteCarrierItem(rhId, itemId)) {
      PopopxCarrierItemOutcome.Deleted(reason)
    } else {
      PopopxCarrierItemOutcome.Failed(reason)
    }

  private suspend fun rewriteVersions(
    rhId: Long?,
    itemId: Long,
    resolver: (String) -> String?,
  ): Boolean {
    val result = sql.execute(
      rhId,
      "SELECT chat_item_version_id AS version_id, hex(COALESCE(msg_content, '')) AS content_hex " +
        "FROM chat_item_versions WHERE chat_item_id = $itemId " +
        "AND instr(hex(COALESCE(msg_content, '')), '$PREFIX_HEX') > 0",
    )
    val rows = result.rowsOrNull() ?: return false
    for (row in rows) {
      val versionId = row.value("version_id").toLongOrNull() ?: return false
      val content = decodeHexString(row.value("content_hex")) ?: return false
      if (!content.contains(RAW_PREFIX)) continue
      val rewritten = rewriteJsonStrings(content, resolver)
      val ok = if (rewritten != null && !rewritten.contains(RAW_PREFIX)) {
        executeOk(rhId, "UPDATE chat_item_versions SET msg_content = ${sqlText(rewritten)} WHERE chat_item_version_id = $versionId")
      } else {
        executeOk(rhId, "DELETE FROM chat_item_versions WHERE chat_item_version_id = $versionId")
      }
      if (!ok) return false
    }
    return true
  }

  private suspend fun rewriteLinkedMessages(
    rhId: Long?,
    itemId: Long,
    resolver: (String) -> String?,
  ): Boolean {
    val result = sql.execute(
      rhId,
      "SELECT m.message_id AS message_id, hex(COALESCE(m.msg_body, X'')) AS body_hex, " +
        "hex(COALESCE(m.msg_chat_binding, '')) AS binding_hex, " +
        "hex(COALESCE(m.msg_signatures, X'')) AS signatures_hex, " +
        "CASE WHEN m.msg_signatures IS NOT NULL OR COALESCE(m.msg_chat_binding, '') <> '' THEN 1 ELSE 0 END AS signed " +
        "FROM messages m WHERE (m.message_id IN (SELECT message_id FROM chat_item_messages WHERE chat_item_id = $itemId) " +
        "OR m.message_id = COALESCE((SELECT created_by_msg_id FROM chat_items WHERE chat_item_id = $itemId), -1)) " +
        "AND (instr(hex(COALESCE(m.msg_body, X'')), '$PREFIX_HEX') > 0 " +
        "OR instr(hex(COALESCE(m.msg_chat_binding, '')), '$PREFIX_HEX') > 0 " +
        "OR instr(hex(COALESCE(m.msg_signatures, X'')), '$PREFIX_HEX') > 0)",
    )
    val rows = result.rowsOrNull() ?: return false
    for (row in rows) {
      val messageId = row.value("message_id").toLongOrNull() ?: return false
      if (!rewriteMessageRow(rhId, messageId, row, resolver)) return false
    }
    return true
  }

  private suspend fun rewriteMessageRow(
    rhId: Long?,
    messageId: Long,
    row: PopopxCarrierQueryRow,
    resolver: (String) -> String?,
  ): Boolean {
    val signed = row.value("signed") == "1"
    val body = decodeHexString(row.value("body_hex")) ?: return deleteMessageSafely(rhId, messageId)
    val bodyRaw = body.contains(RAW_PREFIX)
    val bindingRaw = containsRawPrefixHex(row.value("binding_hex"))
    val signaturesRaw = containsRawPrefixHex(row.value("signatures_hex"))
    if (signed || bindingRaw || signaturesRaw) return deleteMessageSafely(rhId, messageId)
    if (!bodyRaw) return true
    val rewritten = rewriteJsonStrings(body, resolver)
    if (rewritten == null || rewritten.contains(RAW_PREFIX)) {
      return deleteMessageSafely(rhId, messageId)
    }
    return executeOk(
      rhId,
      "UPDATE messages SET msg_body = ${sqlTextBlob(rewritten.encodeToByteArray())} WHERE message_id = $messageId",
    )
  }

  private suspend fun deleteMessageSafely(rhId: Long?, messageId: Long): Boolean {
    if (!executeOk(rhId, "DELETE FROM chat_item_messages WHERE message_id = $messageId")) return false
    if (!executeOk(rhId, "UPDATE chat_items SET created_by_msg_id = NULL WHERE created_by_msg_id = $messageId")) return false
    return executeOk(rhId, "DELETE FROM messages WHERE message_id = $messageId")
  }

  private suspend fun scrubVersions(rhId: Long?, resolver: (String) -> String?): Int {
    val result = sql.execute(
      rhId,
      "SELECT chat_item_version_id AS version_id, hex(COALESCE(msg_content, '')) AS content_hex " +
        "FROM chat_item_versions WHERE instr(hex(COALESCE(msg_content, '')), '$PREFIX_HEX') > 0",
    )
    val rows = result.rowsOrNull() ?: return 0
    var changed = 0
    for (row in rows) {
      val versionId = row.value("version_id").toLongOrNull() ?: continue
      val content = decodeHexString(row.value("content_hex")) ?: continue
      if (!content.contains(RAW_PREFIX)) continue
      val rewritten = rewriteJsonStrings(content, resolver)
      val ok = if (rewritten != null && !rewritten.contains(RAW_PREFIX)) {
        executeOk(rhId, "UPDATE chat_item_versions SET msg_content = ${sqlText(rewritten)} WHERE chat_item_version_id = $versionId")
      } else {
        executeOk(rhId, "DELETE FROM chat_item_versions WHERE chat_item_version_id = $versionId")
      }
      if (ok) changed += 1
    }
    return changed
  }

  private suspend fun scrubMessages(rhId: Long?, resolver: (String) -> String?): Int {
    val result = sql.execute(
      rhId,
      "SELECT message_id, hex(COALESCE(msg_body, X'')) AS body_hex, " +
        "hex(COALESCE(msg_chat_binding, '')) AS binding_hex, " +
        "hex(COALESCE(msg_signatures, X'')) AS signatures_hex, " +
        "CASE WHEN msg_signatures IS NOT NULL OR COALESCE(msg_chat_binding, '') <> '' THEN 1 ELSE 0 END AS signed " +
        "FROM messages WHERE instr(hex(COALESCE(msg_body, X'')), '$PREFIX_HEX') > 0 " +
        "OR instr(hex(COALESCE(msg_chat_binding, '')), '$PREFIX_HEX') > 0 " +
        "OR instr(hex(COALESCE(msg_signatures, X'')), '$PREFIX_HEX') > 0",
    )
    val rows = result.rowsOrNull() ?: return 0
    var changed = 0
    for (row in rows) {
      val messageId = row.value("message_id").toLongOrNull() ?: continue
      if (rewriteMessageRow(rhId, messageId, row, resolver)) changed += 1
    }
    return changed
  }

  private suspend fun scrubReactions(rhId: Long?, resolver: (String) -> String?): Int {
    val result = sql.execute(
      rhId,
      "SELECT chat_item_reaction_id AS reaction_id, hex(COALESCE(reaction, '')) AS reaction_hex " +
        "FROM chat_item_reactions WHERE instr(hex(COALESCE(reaction, '')), '$PREFIX_HEX') > 0",
    )
    val rows = result.rowsOrNull() ?: return 0
    var changed = 0
    for (row in rows) {
      val reactionId = row.value("reaction_id").toLongOrNull() ?: continue
      val reaction = decodeHexString(row.value("reaction_hex")) ?: continue
      if (!reaction.contains(RAW_PREFIX)) continue
      val rewritten = rewriteJsonStrings(reaction, resolver)
      val ok = if (rewritten != null && !rewritten.contains(RAW_PREFIX)) {
        executeOk(rhId, "UPDATE chat_item_reactions SET reaction = ${sqlText(rewritten)} WHERE chat_item_reaction_id = $reactionId")
      } else {
        executeOk(rhId, "DELETE FROM chat_item_reactions WHERE chat_item_reaction_id = $reactionId")
      }
      if (ok) changed += 1
    }
    return changed
  }

  private suspend fun itemRawCounts(rhId: Long?, itemId: Long): List<Int>? {
    val result = sql.execute(
      rhId,
      "SELECT " +
        "(SELECT COUNT(1) FROM chat_items WHERE chat_item_id = $itemId AND $ITEM_RAW_PREDICATE) AS raw_item, " +
        "(SELECT COUNT(1) FROM chat_item_versions WHERE chat_item_id = $itemId " +
        "AND instr(hex(COALESCE(msg_content, '')), '$PREFIX_HEX') > 0) AS raw_versions, " +
        "(SELECT COUNT(1) FROM messages WHERE (message_id IN (SELECT message_id FROM chat_item_messages WHERE chat_item_id = $itemId) " +
        "OR message_id = COALESCE((SELECT created_by_msg_id FROM chat_items WHERE chat_item_id = $itemId), -1)) " +
        "AND (instr(hex(COALESCE(msg_body, X'')), '$PREFIX_HEX') > 0 " +
        "OR instr(hex(COALESCE(msg_chat_binding, '')), '$PREFIX_HEX') > 0 " +
        "OR instr(hex(COALESCE(msg_signatures, X'')), '$PREFIX_HEX') > 0)) AS raw_messages",
    )
    val row = result.rowsOrNull()?.firstOrNull() ?: return null
    return listOf(
      row.value("raw_item").toIntOrNull() ?: return null,
      row.value("raw_versions").toIntOrNull() ?: return null,
      row.value("raw_messages").toIntOrNull() ?: return null,
    )
  }

  private suspend fun deleteVerificationCounts(
    rhId: Long?,
    itemId: Long,
    messageIds: List<Long>,
    contactId: Long,
    groupId: Long,
    sharedHex: String,
  ): List<Int>? {
    val messageList = if (messageIds.isEmpty()) "-1" else messageIds.joinToString(",")
    var reactionClause = "0"
    if (sharedHex.isNotEmpty() && sharedHex.all { it.isHexDigit() }) {
      reactionClause = when {
        contactId > 0L -> "(SELECT COUNT(1) FROM chat_item_reactions WHERE contact_id = $contactId AND hex(shared_msg_id) = '$sharedHex')"
        groupId > 0L -> "(SELECT COUNT(1) FROM chat_item_reactions WHERE group_id = $groupId AND hex(shared_msg_id) = '$sharedHex')"
        else -> "0"
      }
    }
    val result = sql.execute(
      rhId,
      "SELECT " +
        "(SELECT COUNT(1) FROM chat_items WHERE chat_item_id = $itemId) AS c_items, " +
        "(SELECT COUNT(1) FROM chat_item_versions WHERE chat_item_id = $itemId) AS c_versions, " +
        "(SELECT COUNT(1) FROM chat_item_messages WHERE chat_item_id = $itemId) AS c_links, " +
        "(SELECT COUNT(1) FROM messages WHERE message_id IN ($messageList)) AS c_messages, " +
        "$reactionClause AS c_reactions",
    )
    val row = result.rowsOrNull()?.firstOrNull() ?: return null
    return listOf("c_items", "c_versions", "c_links", "c_messages", "c_reactions").map {
      row.value(it).toIntOrNull() ?: return null
    }
  }

  private suspend fun globalRawCounts(rhId: Long?): Int? {
    val result = sql.execute(
      rhId,
      "SELECT " +
        "(SELECT COUNT(1) FROM chat_items WHERE $ITEM_RAW_PREDICATE) AS c_items, " +
        "(SELECT COUNT(1) FROM chat_item_versions WHERE instr(hex(COALESCE(msg_content, '')), '$PREFIX_HEX') > 0) AS c_versions, " +
        "(SELECT COUNT(1) FROM messages WHERE instr(hex(COALESCE(msg_body, X'')), '$PREFIX_HEX') > 0 " +
        "OR instr(hex(COALESCE(msg_chat_binding, '')), '$PREFIX_HEX') > 0 " +
        "OR instr(hex(COALESCE(msg_signatures, X'')), '$PREFIX_HEX') > 0) AS c_messages, " +
        "(SELECT COUNT(1) FROM chat_item_reactions WHERE instr(hex(COALESCE(reaction, '')), '$PREFIX_HEX') > 0) AS c_reactions",
    )
    val row = result.rowsOrNull()?.firstOrNull() ?: return null
    val counts = listOf("c_items", "c_versions", "c_messages", "c_reactions").map {
      row.value(it).toIntOrNull() ?: return null
    }
    return counts.sum()
  }

  private suspend fun reverseRawCounts(rhId: Long?): Int? {
    val result = sql.execute(
      rhId,
      "SELECT " +
        "(SELECT COUNT(1) FROM chat_items WHERE $REVERSE_ITEM_PREDICATE) AS c_items, " +
        "(SELECT COUNT(1) FROM chat_item_versions WHERE $REVERSE_VERSION_PREDICATE) AS c_versions, " +
        "(SELECT COUNT(1) FROM messages WHERE $REVERSE_MESSAGE_PREDICATE) AS c_messages, " +
        "(SELECT COUNT(1) FROM chat_item_reactions WHERE $REVERSE_REACTION_PREDICATE) AS c_reactions",
    )
    val row = result.rowsOrNull()?.firstOrNull() ?: return null
    val counts = listOf("c_items", "c_versions", "c_messages", "c_reactions").map {
      row.value(it).toIntOrNull() ?: return null
    }
    return counts.sum()
  }

  private suspend fun linkedMessageIds(rhId: Long?, itemId: Long): List<Long>? {
    val result = sql.execute(
      rhId,
      "SELECT message_id FROM chat_item_messages WHERE chat_item_id = $itemId " +
        "UNION SELECT created_by_msg_id AS message_id FROM chat_items " +
        "WHERE chat_item_id = $itemId AND created_by_msg_id IS NOT NULL",
    )
    val rows = result.rowsOrNull() ?: return null
    return rows.mapNotNull { it.value("message_id").toLongOrNull() }
  }

  private suspend fun queryIds(rhId: Long?, sqlText: String): List<Long>? {
    val result = sql.execute(rhId, sqlText)
    val rows = result.rowsOrNull() ?: return null
    return rows.mapNotNull { row -> row.values.firstOrNull()?.toLongOrNull() }
  }

  private suspend fun queryRows(rhId: Long?, sqlText: String): List<PopopxCarrierQueryRow>? =
    sql.execute(rhId, sqlText).rowsOrNull()

  private suspend fun executeOk(rhId: Long?, sqlText: String): Boolean =
    when (val r = sql.execute(rhId, sqlText)) {
      is PopopxCarrierSqlResult.Rows -> true
      is PopopxCarrierSqlResult.Failed -> {
        Log.w("POPOPX_MESH", "carrier_sql_failed reason=${r.reason}")
        false
      }
    }

  private fun itemSelectSql(itemId: Long): String =
    "SELECT COALESCE(item_sent, 0) AS sent, " +
      "hex(COALESCE(item_content, '')) AS content_hex, " +
      "hex(COALESCE(item_text, '')) AS text_hex, " +
      "hex(COALESCE(quoted_content, '')) AS quoted_hex, " +
      "hex(COALESCE(item_msg_body, X'')) AS body_hex, " +
      "hex(COALESCE(item_chat_binding, '')) AS binding_hex, " +
      "hex(COALESCE(item_signatures, X'')) AS signatures_hex " +
      "FROM chat_items WHERE chat_item_id = $itemId"

  private fun itemMetaSelectSql(itemId: Long): String =
    "SELECT COALESCE(contact_id, -1) AS contact_id, COALESCE(group_id, -1) AS group_id, " +
      "hex(COALESCE(shared_msg_id, X'')) AS shared_hex, COALESCE(created_by_msg_id, -1) AS created_by " +
      "FROM chat_items WHERE chat_item_id = $itemId"

  companion object {
    const val RAW_PREFIX: String = PopopxMeshBridgeCarrier.WIRE_PREFIX
    private val ITEM_RAW_PREDICATE: String =
      "(instr(hex(COALESCE(item_content, '')), '$PREFIX_HEX') > 0 " +
        "OR instr(hex(COALESCE(item_text, '')), '$PREFIX_HEX') > 0 " +
        "OR instr(hex(COALESCE(quoted_content, '')), '$PREFIX_HEX') > 0 " +
        "OR instr(hex(COALESCE(item_msg_body, X'')), '$PREFIX_HEX') > 0 " +
        "OR instr(hex(COALESCE(item_chat_binding, '')), '$PREFIX_HEX') > 0 " +
        "OR instr(hex(COALESCE(item_signatures, X'')), '$PREFIX_HEX') > 0)"

    val REVERSE_PREFIXES: List<String> = listOf(
      PopopxReverseMeshBridgeWire.CARRIER_PREFIX,
      PopopxReverseMeshBridgeWire.ACK_PREFIX,
      PopopxReverseMeshBridgeWire.REGISTRATION_PREFIX,
      PopopxReverseMeshBridgeWire.GRANT_PREFIX,
      PopopxReverseMeshBridgeWire.NACK_PREFIX,
      PopopxMeshBridgeAck.WIRE_PREFIX,
      PopopxMeshWireBinding.WIRE_PREFIX,
    )
    private val REVERSE_PREFIX_HEXES: List<String> = listOf(
      "505058524556313A",
      "505058524556315F41434B3A",
      "505058524556315F5245473A",
      "505058524556315F5245475F41434B3A",
      "505058524556315F5245475F4E41434B3A",
      "505058425247315F41434B3A",
      "505058425247315F42494E443A",
    )
    private fun reverseHexClause(column: String): String =
      "(" + REVERSE_PREFIX_HEXES.joinToString(" OR ") { hex ->
        "instr(hex(COALESCE($column, '')), '$hex') > 0"
      } + ")"
    private val REVERSE_ITEM_PREDICATE: String = "(" + listOf(
      "item_content",
      "item_text",
      "quoted_content",
      "item_msg_body",
      "item_chat_binding",
      "item_signatures",
    ).joinToString(" OR ") { column ->
      "(" + REVERSE_PREFIX_HEXES.joinToString(" OR ") { hex ->
        "instr(hex(COALESCE($column, X'')), '$hex') > 0"
      } + ")"
    } + ")"
    private val REVERSE_VERSION_PREDICATE: String = reverseHexClause("msg_content")
    private val REVERSE_MESSAGE_PREDICATE: String =
      "(" + listOf("msg_body", "msg_chat_binding", "msg_signatures").joinToString(" OR ") { column ->
        "(" + REVERSE_PREFIX_HEXES.joinToString(" OR ") { hex ->
          "instr(hex(COALESCE($column, X'')), '$hex') > 0"
        } + ")"
      } + ")"
    private val REVERSE_REACTION_PREDICATE: String = reverseHexClause("reaction")

    val production: PopopxMeshCarrierStore by lazy {
      PopopxMeshCarrierStore(PopopxCarrierConsoleSqlExecutor)
    }

    fun parseSqlResponse(response: CR): PopopxCarrierSqlResult =
      when (response) {
        is CR.Response -> parseSqlJson(response.type, response.json)
        else -> PopopxCarrierSqlResult.Failed("unexpected_response_${response::class.simpleName}")
      }

    fun parseSqlJson(type: String, jsonText: String): PopopxCarrierSqlResult {
      if (type != "sQLResult") return PopopxCarrierSqlResult.Failed("unexpected_type_$type")
      val root = runCatching { Json.parseToJsonElement(jsonText) }.getOrNull() as? JsonObject
        ?: return PopopxCarrierSqlResult.Failed("invalid_json")
      val rootType = (root["type"] as? JsonPrimitive)?.contentOrNull
      if (rootType != null && rootType != "sQLResult") {
        return PopopxCarrierSqlResult.Failed("unexpected_json_type_$rootType")
      }
      val data = (root["data"] as? JsonObject) ?: root
      val rowsArray = data["rows"] as? JsonArray ?: return PopopxCarrierSqlResult.Failed("missing_rows")
      val lines = ArrayList<String>(rowsArray.size)
      for (element in rowsArray) {
        val line = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
          ?: return PopopxCarrierSqlResult.Failed("row_not_string")
        lines += line
      }
      if (lines.isEmpty()) return PopopxCarrierSqlResult.Rows(emptyList(), emptyList())
      val columns = lines.first().split("|").map { it.lowercase() }
      val rows = ArrayList<List<String>>(lines.size - 1)
      for (index in 1 until lines.size) {
        val values = lines[index].split("|")
        if (values.size != columns.size) {
          return PopopxCarrierSqlResult.Failed("row_width_${values.size}_${columns.size}")
        }
        rows += values
      }
      return PopopxCarrierSqlResult.Rows(columns, rows)
    }
  }
}

object PopopxCarrierConsoleSqlExecutor : PopopxCarrierSqlExecutor {
  override suspend fun execute(rhId: Long?, sql: String): PopopxCarrierSqlResult {
    if (rhId != null) return PopopxCarrierSqlResult.Failed("remote_sql_unsupported")
    if (sql.contains('\n') || sql.contains('\r')) return PopopxCarrierSqlResult.Failed("multiline_sql")
    return try {
      val response = ChatModel.controller.sendCmd(rhId, CC.Console("/sql chat $sql"), log = false)
      when (response) {
        is API.Result -> PopopxMeshCarrierStore.parseSqlResponse(response.res)
        is API.Error -> PopopxCarrierSqlResult.Failed("api_error_${response.responseType}")
        else -> PopopxCarrierSqlResult.Failed("unexpected_api_${response::class.simpleName}")
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      PopopxCarrierSqlResult.Failed("exception_${e::class.simpleName}")
    }
  }
}

/** One-time-per-launch scrub of legacy raw carrier rows before chats or history are loaded. */
object PopopxMeshCarrierStartupScrub {
  private val mutex = Mutex()
  private val completed = mutableSetOf<String>()

  suspend fun ensure(rhId: Long?) {
    if (rhId != null) return
    val key = "local"
    mutex.withLock {
      if (key in completed) return
      val summary = PopopxMeshCarrierStore.production.scrubLegacy(
        rhId = rhId,
        resolver = PopopxMeshBridgeProductionDelivery::openCarrierText,
      )
      Log.i(
        "POPOPX_MESH",
        "carrier_startup_scrub completed=${summary.completed} items=${summary.itemsRewritten}/${summary.itemsDeleted} " +
          "versions=${summary.versionsRewritten}/${summary.versionsDeleted} " +
          "messages=${summary.messagesRewritten}/${summary.messagesDeleted} " +
          "reactions=${summary.reactionsRewritten}/${summary.reactionsDeleted} leftover=${summary.leftover} " +
          "error=${summary.error ?: "none"}",
      )
      val reverse = PopopxMeshCarrierStore.production.scrubReverseCarriers(rhId)
      Log.i(
        "POPOPX_MESH",
        "reverse_carrier_startup_scrub completed=${reverse.completed} " +
          "items_deleted=${reverse.itemsDeleted} versions_deleted=${reverse.versionsDeleted} " +
          "messages_deleted=${reverse.messagesDeleted} reactions_deleted=${reverse.reactionsDeleted} " +
          "leftover=${reverse.leftover} error=${reverse.error ?: "none"}",
      )
      if (summary.completed && reverse.completed) completed.add(key)
    }
  }

  internal fun resetForTests() {
    completed.clear()
  }
}

private class PopopxCarrierQueryRow(
  private val columns: List<String>,
  val values: List<String>,
) {
  fun value(column: String): String {
    val index = columns.indexOf(column.lowercase())
    return if (index in values.indices) values[index] else ""
  }
}

private fun PopopxCarrierSqlResult.rowsOrNull(): List<PopopxCarrierQueryRow>? =
  when (this) {
    is PopopxCarrierSqlResult.Rows -> rows.map { PopopxCarrierQueryRow(columns, it) }
    is PopopxCarrierSqlResult.Failed -> null
  }

private fun sqlText(value: String): String = "CAST(X'${encodeHex(value.encodeToByteArray())}' AS TEXT)"

private fun sqlTextBlob(bytes: ByteArray): String = "X'${encodeHex(bytes)}'"

private const val PREFIX_HEX: String = "505058425247313A"
private const val RAW_PREFIX: String = PopopxMeshBridgeCarrier.WIRE_PREFIX

private fun encodeHex(bytes: ByteArray): String {
  val digits = "0123456789ABCDEF"
  val out = StringBuilder(bytes.size * 2)
  for (byte in bytes) {
    val value = byte.toInt() and 0xFF
    out.append(digits[value ushr 4])
    out.append(digits[value and 0x0F])
  }
  return out.toString()
}

private fun decodeHex(hex: String): ByteArray? {
  if (hex.length % 2 != 0) return null
  val out = ByteArray(hex.length / 2)
  var index = 0
  while (index < hex.length) {
    val high = hex[index].hexDigitValue() ?: return null
    val low = hex[index + 1].hexDigitValue() ?: return null
    out[index / 2] = ((high shl 4) or low).toByte()
    index += 2
  }
  return out
}

private fun decodeHexString(hex: String): String? {
  if (hex.isEmpty()) return ""
  val bytes = decodeHex(hex) ?: return null
  return decodeBridgeUtf8Strict(bytes)
}

private fun decodeHexStringOrNull(hex: String): String? =
  if (hex.isEmpty()) null else decodeHexString(hex)

private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

private fun Char.hexDigitValue(): Int? = when (this) {
  in '0'..'9' -> this - '0'
  in 'a'..'f' -> this - 'a' + 10
  in 'A'..'F' -> this - 'A' + 10
  else -> null
}

private fun containsRawPrefixHex(hex: String): Boolean =
  hex.contains(PREFIX_HEX, ignoreCase = true)

private fun databaseContentJson(sent: Boolean, text: String): String =
  buildJsonObject {
    put(
      if (sent) "sndMsgContent" else "rcvMsgContent",
      buildJsonObject {
        put(
          "msgContent",
          buildJsonObject {
            put("type", "text")
            put("text", text)
          },
        )
      },
    )
  }.toString()

private fun extractRawString(jsonText: String): String? {
  val element = runCatching { Json.parseToJsonElement(jsonText) }.getOrNull() ?: return null
  return findRawString(element)
}

private fun findRawString(element: JsonElement): String? {
  return when (element) {
    is JsonPrimitive -> {
      if (element.isString && element.content.contains(RAW_PREFIX)) element.content else null
    }
    is JsonObject -> {
      var found: String? = null
      for ((key, value) in element) {
        if (key.contains(RAW_PREFIX)) return null
        val candidate = findRawString(value)
        if (candidate != null) {
          if (found != null && found != candidate) return null
          found = candidate
        }
      }
      found
    }
    is JsonArray -> {
      var found: String? = null
      for (value in element) {
        val candidate = findRawString(value)
        if (candidate != null) {
          if (found != null && found != candidate) return null
          found = candidate
        }
      }
      found
    }
  }
}

private fun rewriteJsonStrings(jsonText: String, resolver: (String) -> String?): String? {
  val element = runCatching { Json.parseToJsonElement(jsonText) }.getOrNull() ?: return null
  val rewritten = rewriteJsonElement(element, resolver) ?: return null
  val text = rewritten.toString()
  return if (text.contains(RAW_PREFIX)) null else text
}

private fun rewriteJsonElement(element: JsonElement, resolver: (String) -> String?): JsonElement? {
  return when (element) {
    is JsonPrimitive -> {
      if (!element.isString || !element.content.contains(RAW_PREFIX)) {
        element
      } else {
        if (!element.content.startsWith(RAW_PREFIX)) return null
        val opened = resolver(element.content) ?: return null
        if (opened.contains(RAW_PREFIX)) null else JsonPrimitive(opened)
      }
    }
    is JsonObject -> {
      val out = LinkedHashMap<String, JsonElement>(element.size)
      for ((key, value) in element) {
        if (key.contains(RAW_PREFIX)) return null
        val rewritten = rewriteJsonElement(value, resolver) ?: return null
        out[key] = rewritten
      }
      JsonObject(out)
    }
    is JsonArray -> {
      val out = ArrayList<JsonElement>(element.size)
      for (value in element) {
        out += rewriteJsonElement(value, resolver) ?: return null
      }
      JsonArray(out)
    }
  }
}

private fun carrierHasLink(text: String): Boolean {
  val lower = text.lowercase()
  if (lower.contains("http://") || lower.contains("https://") || lower.contains("popopx:/")) return true
  if (Regex("""(^|[^\w])[\w.+-]+@[\w-]+(\.[\w-]+)+""").containsMatchIn(lower)) return true
  if (Regex("""(^|[^\w])[a-z0-9-]+(\.[a-z0-9-]+)+/[^\s]*""").containsMatchIn(lower)) return true
  return false
}

data class PopopxCarrierUiRow(val itemId: Long, val msgUuid: String?)

data class PopopxCarrierUiInspection(
  val hasSameCoreItem: Boolean,
  val duplicatePositive: Boolean,
  val hasNegativeDuplicate: Boolean,
)

fun popopxCarrierSameMessageId(a: String?, b: String?): Boolean {
  val left = a?.trim()?.lowercase().orEmpty()
  val right = b?.trim()?.lowercase().orEmpty()
  return left.isNotEmpty() && left == right
}

fun popopxInspectCarrierUi(
  rows: List<PopopxCarrierUiRow>,
  coreItemId: Long,
  messageId: String,
): PopopxCarrierUiInspection {
  var same = false
  var duplicatePositive = false
  var negative = false
  for (row in rows) {
    if (row.itemId == coreItemId && row.itemId > 0L) {
      same = true
      continue
    }
    if (!popopxCarrierSameMessageId(row.msgUuid, messageId)) continue
    if (row.itemId < 0L) {
      negative = true
    } else if (row.itemId > 0L && row.itemId != coreItemId) {
      duplicatePositive = true
    }
  }
  return PopopxCarrierUiInspection(
    hasSameCoreItem = same,
    duplicatePositive = duplicatePositive,
    hasNegativeDuplicate = negative,
  )
}
