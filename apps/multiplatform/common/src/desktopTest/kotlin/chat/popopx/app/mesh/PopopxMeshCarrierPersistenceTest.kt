package chat.popopx.app.mesh

import chat.popopx.common.mesh.PopopxCarrierConsoleSqlExecutor
import chat.popopx.common.mesh.PopopxCarrierItemOutcome
import chat.popopx.common.mesh.PopopxCarrierSqlExecutor
import chat.popopx.common.mesh.PopopxCarrierSqlResult
import chat.popopx.common.mesh.PopopxCarrierUiRow
import chat.popopx.common.mesh.PopopxMeshCarrierStore
import chat.popopx.common.mesh.popopxInspectCarrierUi
import chat.popopx.common.model.CR
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class PopopxMeshCarrierPersistenceTest {
  private class RecordingSqlExecutor(
    private val responder: (String) -> PopopxCarrierSqlResult,
  ) : PopopxCarrierSqlExecutor {
    val statements = ArrayList<String>()
    val rhIds = ArrayList<Long?>()

    override suspend fun execute(rhId: Long?, sql: String): PopopxCarrierSqlResult {
      rhIds += rhId
      statements += sql
      return responder(sql)
    }
  }

  private fun hex(text: String): String {
    val digits = "0123456789ABCDEF"
    val out = StringBuilder(text.encodeToByteArray().size * 2)
    for (byte in text.encodeToByteArray()) {
      val value = byte.toInt() and 0xFF
      out.append(digits[value ushr 4])
      out.append(digits[value and 0x0F])
    }
    return out.toString()
  }

  private fun rows(columns: List<String>, vararg data: List<String>): PopopxCarrierSqlResult =
    PopopxCarrierSqlResult.Rows(columns, data.toList())

  private fun ok(): PopopxCarrierSqlResult =
    PopopxCarrierSqlResult.Rows(emptyList(), emptyList())

  private val itemColumns = listOf(
    "sent", "content_hex", "text_hex", "quoted_hex", "body_hex", "binding_hex", "signatures_hex",
  )

  private fun contentJson(raw: String) =
    """{"rcvMsgContent":{"msgContent":{"type":"text","text":"$raw"}}}"""

  @Test
  fun parseSqlResponseHandlesCoreRowsAndRejectsMalformedPayloads() {
    val response = CR.Response(
      type = "sQLResult",
      json = """{"type":"sQLResult","data":{"rows":["sent|text_hex","0|4142","1|4344"]}}""",
    )
    val parsed = PopopxMeshCarrierStore.parseSqlResponse(response)
    assertIs<PopopxCarrierSqlResult.Rows>(parsed)
    assertEquals(listOf("sent", "text_hex"), parsed.columns)
    assertEquals(listOf(listOf("0", "4142"), listOf("1", "4344")), parsed.rows)

    val empty = PopopxMeshCarrierStore.parseSqlJson("sQLResult", """{"rows":[]}""")
    assertIs<PopopxCarrierSqlResult.Rows>(empty)
    assertTrue(empty.columns.isEmpty())
    assertTrue(empty.rows.isEmpty())

    val width = PopopxMeshCarrierStore.parseSqlJson("sQLResult", """{"rows":["a|b","only-one"]}""")
    assertIs<PopopxCarrierSqlResult.Failed>(width)
    assertEquals("row_width_1_2", width.reason)

    val wrongType = PopopxMeshCarrierStore.parseSqlJson("apiChats", """{"rows":[]}""")
    assertIs<PopopxCarrierSqlResult.Failed>(wrongType)
    assertEquals("unexpected_type_apiChats", wrongType.reason)

    val invalid = PopopxMeshCarrierStore.parseSqlJson("sQLResult", "not json")
    assertIs<PopopxCarrierSqlResult.Failed>(invalid)
    assertEquals("invalid_json", invalid.reason)
  }

  @Test
  fun consoleExecutorRefusesRemoteAndMultilineSqlWithoutTouchingTheCore() = runBlocking {
    val remote = PopopxCarrierConsoleSqlExecutor.execute(7L, "SELECT 1")
    assertIs<PopopxCarrierSqlResult.Failed>(remote)
    assertEquals("remote_sql_unsupported", remote.reason)
    val multiline = PopopxCarrierConsoleSqlExecutor.execute(null, "SELECT 1\nSELECT 2")
    assertIs<PopopxCarrierSqlResult.Failed>(multiline)
    assertEquals("multiline_sql", multiline.reason)
  }

  @Test
  fun rewriteCarrierItemReplacesContentQuoteVersionAndMessageThenVerifiesZeroRaw() = runBlocking {
    val rawItem = "PPXBRG1:item-carrier"
    val plainItem = "plain item body"
    val rawQuote = "PPXBRG1:quote-carrier"
    val plainQuote = "plain quoted body"
    val rawVersion = "PPXBRG1:version-carrier"
    val plainVersion = "plain version body"
    val rawMessage = "PPXBRG1:message-carrier"
    val plainMessage = "plain message body"

    val seen = ArrayList<String>()
    val mapping = mapOf(
      rawItem to plainItem,
      rawQuote to plainQuote,
      rawVersion to plainVersion,
      rawMessage to plainMessage,
    )
    val resolver: (String) -> String? = { value ->
      seen += value
      mapping[value]
    }
    val versionJson = """{"type":"text","text":"$rawVersion"}"""
    val messageJson =
      """{"v":"1","msgId":"m1","event":"xMsgNew","params":{"content":{"type":"text","text":"$rawMessage"}}}"""
    val quoteJson = """{"type":"text","text":"$rawQuote"}"""

    val sql = RecordingSqlExecutor { statement ->
      when {
        statement.startsWith("SELECT COALESCE(item_sent") -> rows(
          itemColumns,
          listOf("0", hex(contentJson(rawItem)), hex(rawItem), hex(quoteJson), "", "", ""),
        )
        statement.startsWith("UPDATE chat_items SET") -> ok()
        statement.startsWith("SELECT chat_item_version_id AS version_id") &&
          statement.contains("WHERE chat_item_id = 100") -> rows(
          listOf("version_id", "content_hex"),
          listOf("501", hex(versionJson)),
        )
        statement.contains("UPDATE chat_item_versions") -> ok()
        statement.contains("FROM messages m WHERE") -> rows(
          listOf("message_id", "body_hex", "binding_hex", "signatures_hex", "signed"),
          listOf("900", hex(messageJson), "", "", "0"),
        )
        statement.contains("UPDATE messages SET") -> ok()
        statement.startsWith("SELECT (SELECT COUNT(1) FROM chat_items WHERE chat_item_id = 100") -> rows(
          listOf("raw_item", "raw_versions", "raw_messages"),
          listOf("0", "0", "0"),
        )
        else -> error("unexpected SQL: $statement")
      }
    }

    val outcome = PopopxMeshCarrierStore(sql).rewriteCarrierItem(
      rhId = null,
      itemId = 100,
      plaintextOverride = plainItem,
      resolver = resolver,
    )
    assertEquals(PopopxCarrierItemOutcome.Rewritten(plainItem), outcome)
    assertTrue(sql.rhIds.all { it == null })
    assertTrue(seen.containsAll(listOf(rawQuote, rawVersion, rawMessage)))

    val itemUpdate = sql.statements.first { it.startsWith("UPDATE chat_items SET") }
    assertTrue(itemUpdate.contains("CAST(X'${hex(plainItem)}' AS TEXT)"))
    assertTrue(itemUpdate.contains("item_text = CAST(X'${hex(plainItem)}' AS TEXT)"))
    assertTrue(itemUpdate.contains(hex("""{"type":"text","text":"$plainQuote"}""")))
    assertFalse(itemUpdate.contains("505058425247313A"))
    assertTrue(itemUpdate.contains("msg_signed = NULL"))
    assertTrue(itemUpdate.contains("has_link = 0"))
    assertFalse(itemUpdate.contains("PPXBRG1:"))
    val versionUpdate = sql.statements.first { it.contains("UPDATE chat_item_versions") }
    assertTrue(versionUpdate.contains(hex(plainVersion)))
    assertFalse(versionUpdate.contains("505058425247313A"))
    val messageUpdate = sql.statements.first { it.contains("UPDATE messages SET") }
    assertTrue(messageUpdate.contains(hex(plainMessage)))
    assertFalse(messageUpdate.contains("505058425247313A"))
  }

  @Test
  fun rewriteCarrierItemDeletesSignedLinkedMessagesAndClearsCarrierColumns() = runBlocking {
    val rawItem = "PPXBRG1:item-carrier"
    val plainItem = "plain item body"
    val sql = RecordingSqlExecutor { statement ->
      when {
        statement.startsWith("SELECT COALESCE(item_sent") -> rows(
          itemColumns,
          listOf(
            "0",
            hex(contentJson(rawItem)),
            hex(rawItem),
            "",
            hex("PPXBRG1:item-msg-body"),
            "",
            "",
          ),
        )
        statement.startsWith("UPDATE chat_items SET") -> ok()
        statement.startsWith("SELECT chat_item_version_id AS version_id") &&
          statement.contains("WHERE chat_item_id = 100") ->
          rows(listOf("version_id", "content_hex"))
        statement.contains("FROM messages m WHERE") -> rows(
          listOf("message_id", "body_hex", "binding_hex", "signatures_hex", "signed"),
          listOf("900", hex("""{"event":"xMsgNew","params":{"content":{"type":"text","text":"PPXBRG1:msg"}}}"""), "", "", "1"),
        )
        statement.startsWith("DELETE FROM chat_item_messages WHERE message_id = 900") -> ok()
        statement.startsWith("UPDATE chat_items SET created_by_msg_id = NULL") -> ok()
        statement.startsWith("DELETE FROM messages WHERE message_id = 900") -> ok()
        statement.startsWith("SELECT (SELECT COUNT(1) FROM chat_items WHERE chat_item_id = 100") -> rows(
          listOf("raw_item", "raw_versions", "raw_messages"),
          listOf("0", "0", "0"),
        )
        else -> error("unexpected SQL: $statement")
      }
    }

    val outcome = PopopxMeshCarrierStore(sql).rewriteCarrierItem(
      rhId = null,
      itemId = 100,
      plaintextOverride = plainItem,
      resolver = { null },
    )
    assertEquals(PopopxCarrierItemOutcome.Rewritten(plainItem), outcome)
    val itemUpdate = sql.statements.first { it.startsWith("UPDATE chat_items SET") }
    assertTrue(itemUpdate.contains("item_msg_body = NULL"))
    assertTrue(itemUpdate.contains("item_chat_binding = NULL"))
    assertTrue(itemUpdate.contains("item_signatures = NULL"))
    assertTrue(itemUpdate.contains("item_signed_by_group_member_id = NULL"))
    assertTrue(sql.statements.any { it.startsWith("DELETE FROM messages WHERE message_id = 900") })
    assertFalse(sql.statements.any { it.startsWith("UPDATE messages SET") })
  }

  @Test
  fun rewriteCarrierItemDeletesVerifiedCarrierRowWhenPlaintextCannotBeOpened() = runBlocking {
    val rawItem = "PPXBRG1:unresolvable"
    val sql = RecordingSqlExecutor { statement ->
      when {
        statement.startsWith("SELECT COALESCE(item_sent") -> rows(
          itemColumns,
          listOf("0", hex(contentJson(rawItem)), hex(rawItem), "", "", "", ""),
        )
        statement.startsWith("SELECT COALESCE(contact_id") -> rows(
          listOf("contact_id", "group_id", "shared_hex", "created_by"),
          listOf("5", "-1", "ABCD", "-1"),
        )
        statement.startsWith("SELECT message_id FROM chat_item_messages WHERE chat_item_id") ->
          rows(listOf("message_id"))
        statement.startsWith("DELETE FROM chat_item_reactions") -> ok()
        statement.startsWith("DELETE FROM chat_item_messages") -> ok()
        statement.startsWith("DELETE FROM chat_item_versions") -> ok()
        statement.startsWith("DELETE FROM chat_items") -> ok()
        statement.startsWith("SELECT (SELECT COUNT(1) FROM chat_items WHERE chat_item_id = 100) AS c_items") -> rows(
          listOf("c_items", "c_versions", "c_links", "c_messages", "c_reactions"),
          listOf("0", "0", "0", "0", "0"),
        )
        else -> error("unexpected SQL: $statement")
      }
    }

    val outcome = PopopxMeshCarrierStore(sql).rewriteCarrierItem(
      rhId = null,
      itemId = 100,
      plaintextOverride = null,
      resolver = { null },
    )
    assertEquals(PopopxCarrierItemOutcome.Deleted("unresolvable_item"), outcome)
    assertTrue(sql.statements.any { it.contains("DELETE FROM chat_item_reactions WHERE contact_id = 5") })
    assertTrue(sql.statements.any { it.startsWith("DELETE FROM chat_items WHERE chat_item_id = 100") })
    assertFalse(sql.statements.any { it.startsWith("UPDATE chat_items SET") })
  }

  @Test
  fun deleteCarrierItemReturnsFalseWhenVerificationFindsLeftoverRows() = runBlocking {
    val sql = RecordingSqlExecutor { statement ->
      when {
        statement.startsWith("SELECT COALESCE(contact_id") -> rows(
          listOf("contact_id", "group_id", "shared_hex", "created_by"),
          listOf("5", "-1", "ABCD", "-1"),
        )
        statement.startsWith("SELECT message_id FROM chat_item_messages WHERE chat_item_id") ->
          rows(listOf("message_id"))
        statement.startsWith("DELETE ") -> ok()
        statement.startsWith("SELECT (SELECT COUNT(1) FROM chat_items WHERE chat_item_id = 100) AS c_items") -> rows(
          listOf("c_items", "c_versions", "c_links", "c_messages", "c_reactions"),
          listOf("1", "0", "0", "0", "0"),
        )
        else -> error("unexpected SQL: $statement")
      }
    }
    assertFalse(PopopxMeshCarrierStore(sql).deleteCarrierItem(null, 100))
  }

  @Test
  fun scrubLegacyRewritesResolvableRawRowsAndVerifiesGlobalZero() = runBlocking {
    val rawItem = "PPXBRG1:legacy-carrier"
    val plainItem = "legacy plaintext"
    val sql = RecordingSqlExecutor { statement ->
      when {
        statement.startsWith("SELECT chat_item_id AS item_id FROM chat_items WHERE") ->
          rows(listOf("item_id"), listOf("100"))
        statement.startsWith("SELECT COALESCE(item_sent") -> rows(
          itemColumns,
          listOf("0", hex(contentJson(rawItem)), hex(rawItem), "", "", "", ""),
        )
        statement.startsWith("UPDATE chat_items SET") -> ok()
        statement.startsWith("SELECT chat_item_version_id AS version_id") &&
          statement.contains("WHERE chat_item_id = 100") -> rows(listOf("version_id", "content_hex"))
        statement.contains("FROM messages m WHERE") ->
          rows(listOf("message_id", "body_hex", "binding_hex", "signatures_hex", "signed"))
        statement.startsWith("SELECT (SELECT COUNT(1) FROM chat_items WHERE chat_item_id = 100") -> rows(
          listOf("raw_item", "raw_versions", "raw_messages"),
          listOf("0", "0", "0"),
        )
        statement.startsWith("SELECT chat_item_version_id AS version_id") -> rows(listOf("version_id", "content_hex"))
        statement.startsWith("SELECT message_id, hex(COALESCE(msg_body") ->
          rows(listOf("message_id", "body_hex", "binding_hex", "signatures_hex", "signed"))
        statement.startsWith("SELECT chat_item_reaction_id AS reaction_id") ->
          rows(listOf("reaction_id", "reaction_hex"))
        statement.startsWith("SELECT (SELECT COUNT(1) FROM chat_items WHERE (instr") -> rows(
          listOf("c_items", "c_versions", "c_messages", "c_reactions"),
          listOf("0", "0", "0", "0"),
        )
        else -> error("unexpected SQL: $statement")
      }
    }

    val outcome = PopopxMeshCarrierStore(sql).scrubLegacy(
      rhId = null,
      resolver = { value -> if (value == rawItem) plainItem else null },
    )
    assertTrue(outcome.completed)
    assertEquals(1, outcome.itemsRewritten)
    assertEquals(0, outcome.itemsDeleted)
    assertEquals(0, outcome.leftover)
    assertEquals(null, outcome.error)
    val itemUpdate = sql.statements.first { it.startsWith("UPDATE chat_items SET") }
    assertTrue(itemUpdate.contains("CAST(X'${hex(plainItem)}' AS TEXT)"))
    assertFalse(itemUpdate.contains("505058425247313A"))
  }

  @Test
  fun carrierUiInspectionDistinguishesBleReplacementFromPositiveDuplicates() {
    val messageId = "shared-msg-1"
    val bleFirst = popopxInspectCarrierUi(
      rows = listOf(
        PopopxCarrierUiRow(-8_000_000_000L, messageId),
      ),
      coreItemId = 101L,
      messageId = messageId,
    )
    assertFalse(bleFirst.hasSameCoreItem)
    assertFalse(bleFirst.duplicatePositive)
    assertTrue(bleFirst.hasNegativeDuplicate)

    val duplicatePositive = popopxInspectCarrierUi(
      rows = listOf(
        PopopxCarrierUiRow(-8_000_000_000L, messageId),
        PopopxCarrierUiRow(77L, "  SHARED-MSG-1  "),
      ),
      coreItemId = 101L,
      messageId = messageId,
    )
    assertFalse(duplicatePositive.hasSameCoreItem)
    assertTrue(duplicatePositive.duplicatePositive)
    assertTrue(duplicatePositive.hasNegativeDuplicate)

    val replayedCoreRow = popopxInspectCarrierUi(
      rows = listOf(
        PopopxCarrierUiRow(101L, messageId),
        PopopxCarrierUiRow(77L, messageId),
      ),
      coreItemId = 101L,
      messageId = messageId,
    )
    assertTrue(replayedCoreRow.hasSameCoreItem)
    assertTrue(replayedCoreRow.duplicatePositive)
  }
}
