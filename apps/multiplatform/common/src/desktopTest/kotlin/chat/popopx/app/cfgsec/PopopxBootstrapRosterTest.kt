package chat.popopx.app.cfgsec

import chat.popopx.common.cfgsec.PopopxBootstrapRoster
import chat.popopx.common.model.SMPProxyMode
import chat.popopx.common.model.UserOperatorServers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

// The bootstrap roster: a sanitized build's placeholder pool is retired and one dialable address derived from
// the injected operator links is offered, so the core has somewhere real to draw every new invitation from.
//
// Hosts follow the fixtures' `.example.invalid` convention for placeholders; the dialable ones use
// `test.invalid`, so the predicate and the implementation cannot agree by construction.
private val KEY43 = "B".repeat(43)
private val LINK_KEY43 = "A".repeat(43)
private const val DIALABLE_HOST = "smp5.test.invalid"
private val DERIVED_ROW = "smp://$KEY43=@$DIALABLE_HOST:443"
private val OPERATOR_LINK = "https://$DIALABLE_HOST/a#$LINK_KEY43?c=$KEY43"
private const val PLACEHOLDER_URI = "smp://cccc@smp2.example.invalid:443"

class PopopxBootstrapRosterTest {
  // MARK: - Derivation from the operator links

  @Test
  fun anOperatorLinkBecomesADialableRow() {
    assertEquals(listOf(DERIVED_ROW), PopopxBootstrapRoster.serverRows(listOf(OPERATOR_LINK)))
  }

  @Test
  fun aPlaceholderLinkOffersNothing() {
    val link = "https://smp2.example.invalid/g#$LINK_KEY43?c=$KEY43"
    assertEquals(emptyList(), PopopxBootstrapRoster.serverRows(listOf(link)))
  }

  @Test
  fun aLinkWithoutAKeyOffersNothing() {
    assertEquals(emptyList(), PopopxBootstrapRoster.serverRows(listOf("https://$DIALABLE_HOST/a#$LINK_KEY43")))
  }

  @Test
  fun aKeyThatIsNotAKeyHashIsRefused() {
    val short = "https://$DIALABLE_HOST/a#$LINK_KEY43?c=${"B".repeat(42)}"
    val wrongShape = "https://$DIALABLE_HOST/a#$LINK_KEY43?c=${"B".repeat(42)}="
    assertEquals(emptyList(), PopopxBootstrapRoster.serverRows(listOf(short, wrongShape)))
  }

  @Test
  fun anAlreadyPaddedKeyStaysAsItIs() {
    val link = "https://$DIALABLE_HOST/a#$LINK_KEY43?c=$KEY43="
    assertEquals(listOf(DERIVED_ROW), PopopxBootstrapRoster.serverRows(listOf(link)))
  }

  @Test
  fun aPortFromTheQueryIsHonoured() {
    val link = "https://$DIALABLE_HOST/a#$LINK_KEY43?p=8443&c=$KEY43"
    assertEquals(listOf("smp://$KEY43=@$DIALABLE_HOST:8443"), PopopxBootstrapRoster.serverRows(listOf(link)))
  }

  @Test
  fun duplicateLinksDedupe() {
    assertEquals(listOf(DERIVED_ROW), PopopxBootstrapRoster.serverRows(listOf(OPERATOR_LINK, OPERATOR_LINK)))
  }

  @Test
  fun anOnionAuthorityIsRefused() {
    val link = "https://abcdef.onion/a#$LINK_KEY43?c=$KEY43"
    assertEquals(emptyList(), PopopxBootstrapRoster.serverRows(listOf(link)))
  }

  @Test
  fun nonHttpsSchemesAndFreeTextAreRefused() {
    val links = listOf(
      "popopx:/a#$LINK_KEY43?c=$KEY43",
      "https://$DIALABLE_HOST/contact#/?v=1&c=$KEY43",
      "",
      "not a link",
    )
    assertEquals(emptyList(), PopopxBootstrapRoster.serverRows(links))
  }

  // MARK: - The table transform

  @Test
  fun placeholderRowsAreDisabledNotDeleted() {
    val table = cfgTable(PLACEHOLDER_URI, "smp://dddd@relay.test.invalid:443")
    val cleaned = PopopxBootstrapRoster.tableWithBootstrap(table, listOf(DERIVED_ROW))!!
    val rows = cleaned.single().smpServers
    assertEquals(3, rows.size)
    assertFalse(rows.first { it.server == PLACEHOLDER_URI }.enabled)
    assertTrue(rows.first { it.server == "smp://dddd@relay.test.invalid:443" }.enabled)
    assertTrue(rows.any { it.server == DERIVED_ROW && it.enabled })
  }

  @Test
  fun theDerivedRowJoinsTheFirstGroupWithSmpRows() {
    val emptyGroup = UserOperatorServers(operator = null, smpServers = emptyList(), xftpServers = emptyList())
    val table = listOf(emptyGroup, cfgTable(PLACEHOLDER_URI).single())
    val cleaned = PopopxBootstrapRoster.tableWithBootstrap(table, listOf(DERIVED_ROW))!!
    assertTrue(cleaned[0].smpServers.isEmpty())
    assertTrue(cleaned[1].smpServers.any { it.server == DERIVED_ROW })
  }

  @Test
  fun anEmptyTableGetsAGroupOfItsOwn() {
    val cleaned = PopopxBootstrapRoster.tableWithBootstrap(emptyList(), listOf(DERIVED_ROW))!!
    assertEquals(listOf(DERIVED_ROW), cleaned.single().smpServers.map { it.server })
    assertNull(cleaned.single().operator)
  }

  @Test
  fun nothingToDoAnswersNull() {
    val table = cfgTable("smp://dddd@relay.test.invalid:443", DERIVED_ROW)
    assertNull(PopopxBootstrapRoster.tableWithBootstrap(table, listOf(DERIVED_ROW)))
  }

  @Test
  fun aSecondRunIsANoOp() {
    val table = cfgTable(PLACEHOLDER_URI)
    val first = PopopxBootstrapRoster.tableWithBootstrap(table, listOf(DERIVED_ROW))!!
    assertNull(PopopxBootstrapRoster.tableWithBootstrap(first, listOf(DERIVED_ROW)))
  }

  @Test
  fun withNothingToOfferTheTableIsLeftAlone() {
    assertNull(PopopxBootstrapRoster.tableWithBootstrap(cfgTable(PLACEHOLDER_URI), emptyList()))
  }

  // MARK: - The launch seam

  @Test
  fun theLaunchSeamInstallsTheBootstrapRosterBeforeTheJoin() = runBlocking {
    val transport = CfgTransportDouble(table = cfgTable(PLACEHOLDER_URI)).apply { joins = cfgJoin() }
    val handler = cfgHandler(cfgStore(), transport, operatorLinks = { listOf(OPERATOR_LINK) })
    handler.seedOfficialSubscriptions()
    val written = transport.replacedTables.first().single().smpServers
    assertFalse(written.first { it.server == PLACEHOLDER_URI }.enabled)
    assertTrue(written.any { it.server == DERIVED_ROW })
    // The cleaned pool is dialable, so the direct-dial override never engages and the join runs normally.
    assertEquals(emptyList(), transport.appliedProxyModes)
  }

  @Test
  fun aRefusedBootstrapWriteFallsBackToDirectDial() = runBlocking {
    val transport = CfgTransportDouble(table = cfgTable(PLACEHOLDER_URI)).apply {
      replaces = false
      joins = cfgJoin()
    }
    val handler = cfgHandler(cfgStore(), transport, operatorLinks = { listOf(OPERATOR_LINK) })
    handler.seedOfficialSubscriptions()
    // The write was attempted and refused; the pool is still placeholder, so the old override still engages.
    assertTrue(transport.replacedTables.isNotEmpty())
    assertEquals(listOf(SMPProxyMode.Never), transport.appliedProxyModes)
  }
}
