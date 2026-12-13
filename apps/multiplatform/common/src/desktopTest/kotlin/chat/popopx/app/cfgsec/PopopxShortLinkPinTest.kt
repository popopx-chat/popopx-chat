package chat.popopx.app.cfgsec

import chat.popopx.common.cfgsec.PopopxShortLinkPin
import chat.popopx.common.cfgsec.PopopxShortLinkRosterCache
import chat.popopx.common.model.UserOperatorServers
import chat.popopx.common.model.UserServer
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// The app-side half of the preset-roster swap: a host-only short link (the form a desktop core mints
// when the relay is its compiled-in preset) cannot be completed on a build whose core carries only
// placeholder presets, so apiConnectPlan completes it from the signed server table before the core
// sees it. These fixtures stand in for that table; the relay host and keys here are made up, and the
// real ones must stay out of repo text.
private const val KEY_A = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
private const val KEY_B = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"
private const val LINK_KEY = "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC"

private fun row(server: String) =
  UserServer(remoteHostId = null, serverId = null, server = server, preset = false, enabled = true, deleted = false)

private fun group(vararg servers: String) =
  UserOperatorServers(operator = null, smpServers = servers.map(::row), xftpServers = emptyList())

class PopopxShortLinkPinTest {

  private val bare = "https://relay.example.invalid/a#$LINK_KEY"
  private val roster = mapOf("relay.example.invalid" to KEY_A)

  @Test
  fun aBareLinkForARosterHostGainsItsIdentityPin() {
    assertEquals("$bare?c=$KEY_A", PopopxShortLinkPin.pinned(bare, roster))
  }

  @Test
  fun hostMatchingIsCaseInsensitive() {
    val upper = "https://Relay.Example.Invalid/a#$LINK_KEY"
    assertEquals("$upper?c=$KEY_A", PopopxShortLinkPin.pinned(upper, roster))
  }

  @Test
  fun aLinkThatAlreadyCarriesAPinIsLeftUntouched() {
    val pinned = "$bare?c=$KEY_B"
    assertEquals(pinned, PopopxShortLinkPin.pinned(pinned, roster))
  }

  @Test
  fun aHostOutsideTheRosterIsLeftUntouched() {
    val elsewhere = "https://other.example.invalid/a#$LINK_KEY"
    assertEquals(elsewhere, PopopxShortLinkPin.pinned(elsewhere, roster))
  }

  @Test
  fun unrelatedStringsAreLeftUntouched() {
    val untouched = listOf(
      "https://popopx.chat/i/v1/cG9wb3B4YmlsbDAy",
      "popopx:/contact#/?v=1-4&smp=smp%3A%2F%2FAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA%40relay.example.invalid",
      "https://relay.example.invalid/", // no type character and no fragment
      "http://relay.example.invalid/a#$LINK_KEY", // the core grammar is https-only
      "PPXNODE1-hello",
      "relay.example.invalid",
      "",
    )
    for (uri in untouched) assertEquals(uri, PopopxShortLinkPin.pinned(uri, roster))
  }

  @Test
  fun existingQueryParametersGainAnAmpersandAppend() {
    val withHosts = "$bare?h=alternative.example.invalid"
    assertEquals("$withHosts&c=$KEY_A", PopopxShortLinkPin.pinned(withHosts, roster))
  }

  @Test
  fun invitationLinksWithALinkIdArePinnedToo() {
    val invitation = "https://relay.example.invalid/i#$LINK_KEY/$KEY_B"
    assertEquals("$invitation?c=$KEY_A", PopopxShortLinkPin.pinned(invitation, roster))
  }

  @Test
  fun everyContactTypeCharacterIsRecognized() {
    for (type in listOf("a", "c", "g", "r", "A", "C", "G", "R")) {
      val link = "https://relay.example.invalid/$type#$LINK_KEY"
      assertEquals("$link?c=$KEY_A", PopopxShortLinkPin.pinned(link, roster), "type $type")
    }
  }

  @Test
  fun theRosterComesFromTheCoreServerRows() {
    val rows = listOf(
      group("smp://$KEY_A@relay.example.invalid,onionrelay.example.invalid:443"),
      group("smp://$KEY_B@second.example.invalid"), // no port: the core default applies
    )
    val extracted = PopopxShortLinkPin.rosterFromServerTable(rows)
    assertEquals(KEY_A, extracted["relay.example.invalid"])
    assertEquals(KEY_A, extracted["onionrelay.example.invalid"])
    assertEquals(KEY_B, extracted["second.example.invalid"])
    assertEquals(3, extracted.size)
  }

  @Test
  fun aPaddedServerKeyEntersTheRosterUnpadded() {
    val extracted = PopopxShortLinkPin.rosterFromServerTable(
      listOf(group("smp://$KEY_A=@relay.example.invalid"))
    )
    assertEquals(KEY_A, extracted["relay.example.invalid"])
  }

  @Test
  fun rowsWithoutAWellFormedKeyAreSkipped() {
    val rows = listOf(
      group("smp://${KEY_A.dropLast(1)}@short.example.invalid"),
      group("smp://${KEY_A}Z@long.example.invalid"),
      group("smp://@empty.example.invalid"),
      group("smp://$KEY_A@"),
      group("https://not-smp.example.invalid"),
      group("smp://$KEY_A@relay.example.invalid"),
    )
    val extracted = PopopxShortLinkPin.rosterFromServerTable(rows)
    assertEquals(mapOf("relay.example.invalid" to KEY_A), extracted)
  }

  @Test
  fun theFirstRowForAHostWins() {
    val extracted = PopopxShortLinkPin.rosterFromServerTable(
      listOf(group("smp://$KEY_A@relay.example.invalid"), group("smp://$KEY_B@relay.example.invalid"))
    )
    assertEquals(KEY_A, extracted["relay.example.invalid"])
  }

  @Test
  fun theCacheServesOneReadPerWindow() = runBlocking {
    val cache = PopopxShortLinkRosterCache(ttlMillis = 60_000L)
    var fetches = 0
    val fetch = suspend {
      fetches++
      listOf(group("smp://$KEY_A@relay.example.invalid"))
    }
    assertEquals(KEY_A, cache.get(fetch)["relay.example.invalid"])
    assertEquals(KEY_A, cache.get(fetch)["relay.example.invalid"])
    assertEquals(1, fetches)
  }

  @Test
  fun aFailedReadKeepsThePreviousRoster() = runBlocking {
    val cache = PopopxShortLinkRosterCache(ttlMillis = 0L)
    cache.get { listOf(group("smp://$KEY_A@relay.example.invalid")) }
    val kept = cache.get { null }
    assertEquals(KEY_A, kept["relay.example.invalid"])
    val thrown = cache.get { throw IllegalStateException("core busy") }
    assertEquals(KEY_A, thrown["relay.example.invalid"])
  }

  @Test
  fun anEmptyRosterIsNeverCached() = runBlocking {
    val cache = PopopxShortLinkRosterCache(ttlMillis = 60_000L)
    var fetches = 0
    val empty = suspend {
      fetches++
      listOf(group("smp://bad@relay.example.invalid"))
    }
    assertTrue(cache.get(empty).isEmpty())
    assertTrue(cache.get(empty).isEmpty())
    assertEquals(2, fetches, "a fresh install must see the first signed rows on the very next link")
  }
}
