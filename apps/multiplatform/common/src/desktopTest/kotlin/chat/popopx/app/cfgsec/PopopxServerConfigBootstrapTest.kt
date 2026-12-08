package chat.popopx.app.cfgsec

import chat.popopx.common.model.SMPProxyMode
import chat.popopx.common.model.ServerOperator
import chat.popopx.common.model.ServerProtocol
import chat.popopx.common.model.UserOperatorServers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

// The direct-dial bootstrap: what a build whose compiled preset roster is placeholder hosts does so that
// traffic has somewhere to go, and the one condition under which it steps out of the way again.
//
// The hosts here follow the fixtures' `.example.invalid` convention; the one address that must *not* read as a
// placeholder uses `test.invalid`, because a fixture whose only non-placeholder row was still under
// `.example.invalid` would let the predicate agree with the implementation by construction.

private const val PLACEHOLDER_URI = "smp://aaaa@smp2.example.invalid"
private const val PLACEHOLDER_URI_2 = "smp://cccc@smp4.example.invalid"
private const val DIALABLE_URI = "smp://bbbb@smp1.test.invalid"
private const val BOOTSTRAP_URI = "smp://dddd@smp3.test.invalid"

class PopopxServerConfigBootstrapTest {
  private class Drive(
    table: List<UserOperatorServers>,
    placement: (String, List<UserOperatorServers>) -> Pair<ServerProtocol, ServerOperator?>? =
      { _, _ -> ServerProtocol.SMP to null },
  ) {
    val transport = CfgTransportDouble(table = table)
    val store = cfgStore()
    val logs = mutableListOf<String>()
    val handler = cfgHandler(store, transport, placement = placement, log = { logs.add(it) })
  }

  @Test
  fun aPlaceholderRosterAsksForDirectDialBeforeTheFirstJoin() = runBlocking {
    val drive = Drive(cfgTable(PLACEHOLDER_URI, PLACEHOLDER_URI_2))
    drive.transport.joins = cfgJoin()
    drive.handler.seedOfficialSubscriptions()
    assertEquals(listOf(SMPProxyMode.Never), drive.transport.appliedProxyModes)
    // The mode change is the first effect of the launch seam: a join attempted before it would take the proxy
    // path and fail on a hostname that does not exist.
    assertEquals("proxy", drive.transport.events.first())
    assertTrue(drive.transport.events.drop(1).all { it == "join" })
    assertTrue(drive.logs.any { it.contains("placeholder rows in the server table") })
  }

  @Test
  fun onePlaceholderRowAmongRealOnesStillGetsDirectDial() = runBlocking {
    // The core's proxy picker is one uniform choice over every enabled SMP row, and a signed roster merges in
    // without removing the presets, so a mixed pool keeps failing at random. One placeholder row keeps the
    // override on.
    val drive = Drive(cfgTable(PLACEHOLDER_URI, DIALABLE_URI))
    drive.handler.ensureBootstrapDial()
    assertEquals(listOf(SMPProxyMode.Never), drive.transport.appliedProxyModes)
  }

  @Test
  fun aFullyDialableTableLeavesTheModeAlone() = runBlocking {
    val drive = Drive(cfgTable(DIALABLE_URI))
    drive.transport.joins = cfgJoin()
    drive.handler.seedOfficialSubscriptions()
    assertEquals(emptyList(), drive.transport.appliedProxyModes)
    assertEquals(listOf("join", "join"), drive.transport.events)
  }

  @Test
  fun theOverrideIsAppliedOnceAndRestoredOnceThePoolIsDialable() = runBlocking {
    val drive = Drive(cfgTable(PLACEHOLDER_URI))
    drive.handler.ensureBootstrapDial()
    // A later launch on the same placeholder table asks again and must not write again.
    drive.handler.ensureBootstrapDial()
    assertEquals(listOf(SMPProxyMode.Never), drive.transport.appliedProxyModes)

    drive.transport.table = cfgTable(DIALABLE_URI)
    drive.handler.ensureBootstrapDial()
    drive.handler.ensureBootstrapDial()
    // Never, then the user's own answer exactly once — and nothing after that.
    assertEquals(listOf(SMPProxyMode.Never, SMPProxyMode.Unknown), drive.transport.appliedProxyModes)
    assertTrue(drive.logs.any { it.contains("proxy mode restored") })
  }

  @Test
  fun aRefusedOverrideIsRetriedRatherThanRemembered() = runBlocking {
    val drive = Drive(cfgTable(PLACEHOLDER_URI))
    drive.transport.proxyModeApplies = false
    drive.handler.ensureBootstrapDial()
    assertTrue(drive.logs.any { it.contains("could not be changed") })
    // The refusal was not a state change, so the next check asks again instead of assuming it is in force.
    drive.transport.proxyModeApplies = true
    drive.handler.ensureBootstrapDial()
    assertEquals(listOf(SMPProxyMode.Never, SMPProxyMode.Never), drive.transport.appliedProxyModes)
  }

  @Test
  fun returningToAPlaceholderRosterTurnsDirectDialBackOn() = runBlocking {
    val drive = Drive(cfgTable(PLACEHOLDER_URI))
    drive.handler.ensureBootstrapDial()
    // The pool becomes dialable, so the override is gone...
    drive.transport.table = cfgTable(DIALABLE_URI)
    drive.handler.ensureBootstrapDial()
    // ...and a rollback that puts the placeholders back must bring it back, or the restored table cannot be
    // dialled at all.
    drive.transport.table = cfgTable(PLACEHOLDER_URI)
    drive.handler.ensureBootstrapDial()
    assertEquals(
      listOf(SMPProxyMode.Never, SMPProxyMode.Unknown, SMPProxyMode.Never),
      drive.transport.appliedProxyModes,
    )
  }

  // MARK: - The offline bootstrap roster (operator builds only; empty everywhere else)

  @Test
  fun theOfflineBootstrapRosterIsInsertedIntoTheLiveTable() = runBlocking {
    // The operator build's preset table carries NODE_SMP_SERVERS so a fresh install can dial real servers
    // before the signed channel has delivered anything. The rows must reach the core's table through the
    // same replaceTable path a signed roster takes - anything less is a list the dialler never sees.
    val drive = Drive(cfgTable(PLACEHOLDER_URI))
    drive.handler.ensureBootstrapDial(bootstrap = listOf(BOOTSTRAP_URI, DIALABLE_URI))
    assertEquals(1, drive.transport.replacedTables.size)
    val rows = drive.transport.table.flatMap { group -> group.smpServers }.map { it.server }
    assertTrue(rows.containsAll(listOf(PLACEHOLDER_URI, BOOTSTRAP_URI, DIALABLE_URI)))
    // The inserted rows land in the unowned group (the placement said "self-hosted"), not in one a signed
    // frame owns and may later delete from.
    assertEquals(listOf<ServerOperator?>(null), drive.transport.table.map { it.operator })
  }

  @Test
  fun aBootstrapUriAlreadyInTheTableIsNotInsertedTwice() = runBlocking {
    val drive = Drive(cfgTable(DIALABLE_URI))
    drive.handler.ensureBootstrapDial(bootstrap = listOf(DIALABLE_URI))
    assertEquals(emptyList(), drive.transport.replacedTables)
    // A dialable table stays dialable: no proxy override is applied or restored.
    assertEquals(emptyList(), drive.transport.appliedProxyModes)
  }

  @Test
  fun aBootstrapRosterTheTableCannotPlaceIsSkippedWithoutLosingDirectDial() = runBlocking {
    // A URI the placement refuses must not take the whole bootstrap down with it, and it must not
    // prevent the direct-dial decision the placeholder roster still needs.
    val drive = Drive(cfgTable(PLACEHOLDER_URI), placement = { _, _ -> null })
    drive.handler.ensureBootstrapDial(bootstrap = listOf(BOOTSTRAP_URI))
    assertEquals(emptyList(), drive.transport.replacedTables)
    assertTrue(drive.logs.any { it.contains("no group to join") })
    assertEquals(listOf(SMPProxyMode.Never), drive.transport.appliedProxyModes)
  }
}
