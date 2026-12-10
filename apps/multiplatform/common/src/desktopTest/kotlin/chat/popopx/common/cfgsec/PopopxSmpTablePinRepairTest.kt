package chat.popopx.common.cfgsec

import chat.popopx.common.model.UserOperatorServers
import chat.popopx.common.model.UserServer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Fabricated hosts and pins only. The repair rewrites the key section of SMP rows whose pin no
// longer matches the compiled table, so a rotation day heals without a core rebuild; the decision
// is pure and tested here without a core: stale pin -> rewritten, current pin (padding-insensitive)
// -> untouched, unknown host / deleted row -> untouched, nothing but the key ever changes.

class PopopxSmpTablePinRepairTest {
  private val compiled = "compiledPinAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" // 43 chars: unpadded 32-byte key
  private val pins = mapOf(
    "smp1.example.test" to compiled,
    "smp2.example.test" to "compiledPinBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB",
  )

  private fun row(server: String, deleted: Boolean = false) =
    UserServer(
      remoteHostId = null,
      serverId = null,
      server = server,
      preset = true,
      tested = true,
      enabled = true,
      deleted = deleted,
    )

  @Test
  fun aStalePinIsRewrittenToTheCompiledOne() {
    assertEquals(43, compiled.length, "fixture shape: an unpadded 32-byte key is 43 base64 chars")
    val repin = popopxRepinSmpRow("smp://staleKey@smp1.example.test", pins)
    assertEquals("smp://$compiled@smp1.example.test", repin.uri)
    assertTrue(repin.hostPinned)
  }

  @Test
  fun aCurrentPinIsLeftAloneAndPaddingDoesNotMatter() {
    val unpadded = popopxRepinSmpRow("smp://$compiled@smp1.example.test", pins)
    assertNull(unpadded.uri)
    assertTrue(unpadded.hostPinned)
    val padded = popopxRepinSmpRow("smp://$compiled=@smp1.example.test", pins)
    assertNull(padded.uri)
    assertTrue(padded.hostPinned)
  }

  @Test
  fun paddedRowsStayPadded() {
    val repin = popopxRepinSmpRow("smp://staleKey=@smp1.example.test", pins)
    assertEquals("smp://$compiled=@smp1.example.test", repin.uri)
  }

  @Test
  fun basicAuthPortAndHostOrderSurviveTheRewrite() {
    val auth = popopxRepinSmpRow("smp://staleKey:secret@smp1.example.test", pins)
    assertEquals("smp://$compiled:secret@smp1.example.test", auth.uri)
    val ported = popopxRepinSmpRow("smp://staleKey@smp1.example.test:5223,smp2.example.test", pins)
    assertEquals("smp://$compiled@smp1.example.test:5223,smp2.example.test", ported.uri)
  }

  @Test
  fun hostsWithoutACompiledPinAreNotThisRepairsBusiness() {
    val custom = popopxRepinSmpRow("smp://someKey@custom.example.test", pins)
    assertNull(custom.uri)
    assertFalse(custom.hostPinned)
    assertNull(popopxRepinSmpRow("smp://someKey@custom.example.test", emptyMap()).uri)
  }

  @Test
  fun theTableAlignmentRewritesOnlyStaleLiveRows() {
    val table = listOf(
      UserOperatorServers(
        operator = null,
        smpServers = listOf(
          row("smp://$compiled@smp1.example.test"),
          row("smp://staleKey@smp2.example.test"),
          row("smp://staleKey@smp1.example.test", deleted = true),
          row("smp://anything@custom.example.test"),
        ),
        xftpServers = emptyList(),
      )
    )
    val aligned = PopopxSmpTablePinRepair.alignTable(table, pins)
    assertEquals(4, aligned.rows)
    assertEquals(1, aligned.matched)
    assertEquals(1, aligned.repaired)
    assertEquals(1, aligned.unknown)
    val smp = aligned.table.single().smpServers
    assertEquals("smp://compiledPinBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB@smp2.example.test", smp[1].server)
    assertEquals("smp://staleKey@smp1.example.test", smp[2].server, "a deleted row is never rewritten or resurrected")
    assertEquals("smp://anything@custom.example.test", smp[3].server)
  }

  @Test
  fun anEmptyCompiledTableIsANoOp() {
    val table = listOf(
      UserOperatorServers(
        operator = null,
        smpServers = listOf(row("smp://staleKey@smp1.example.test")),
        xftpServers = emptyList(),
      )
    )
    val aligned = PopopxSmpTablePinRepair.alignTable(table, emptyMap())
    assertEquals(0, aligned.matched)
    assertEquals(0, aligned.repaired)
    assertEquals(1, aligned.unknown)
    assertEquals(table, aligned.table)
  }
}
