package chat.popopx.desktop.pairing

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

// The phone seals its roster routing under `route` (PopopxRosterRoute: link/glink/agent/members) and
// attaches it once, when the phase-two desktop session arms. The store consumes plain `address` and
// `members`; these tests pin the fold-in decision table and the carry-over that keeps a later base
// push from erasing the address it already had.

class PopopxRosterRouteSyncTest {
  private val scratch: File = Files.createTempDirectory("popopx-route").toFile()
  private lateinit var previousStore: PopopxLinkedRosterStore

  @BeforeTest
  fun setUp() {
    previousStore = PopopxLinkedRoster.store
    PopopxLinkedRoster.store = PopopxLinkedRosterStore(File(scratch, "roster.json"))
  }

  @AfterTest
  fun tearDown() {
    PopopxLinkedRoster.store = previousStore
    scratch.deleteRecursively()
  }

  private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject

  @Test
  fun aContactRouteBecomesTheStoreAddress() {
    val fields = PopopxDeviceSync.routeFieldsFromJson(
      obj("""{"link":"simplex:/contact#abc","agent":"3","connid":4,"connstatus":"ready"}"""),
    )
    assertEquals(mapOf("address" to "simplex:/contact#abc"), fields)
  }

  @Test
  fun aGroupRouteCarriesItsGlinkAndReducedMembers() {
    val fields = PopopxDeviceSync.routeFieldsFromJson(
      obj(
        """{"glink":"https://smp1.example.invalid/g#grp","members":[
             {"id":"1","name":"Ada","role":"admin","status":"ready","link":"simplex:/contact#secret","agent":"9"},
             {"id":"2","name":"Bob"},
             {"id":"3"}
           ]}""",
      ),
    )
    assertEquals("https://smp1.example.invalid/g#grp", fields["address"])
    // The members' own routing links never land in this Mac's roster file; id+name is all the display reads.
    assertEquals("""[{"id":"1","name":"Ada"},{"id":"2","name":"Bob"},{"id":"3"}]""", fields["members"])
    assertFalse(fields["members"]!!.contains("secret"), "member routing links must not leak into the group row")
  }

  @Test
  fun linkWinsOverGlinkAndBlankValuesAreDropped() {
    assertEquals(
      "simplex:/contact#a",
      PopopxDeviceSync.routeFieldsFromJson(
        obj("""{"link":"simplex:/contact#a","glink":"https://smp1.example.invalid/g#b"}"""),
      )["address"],
    )
    assertTrue(
      PopopxDeviceSync.routeFieldsFromJson(obj("""{"link":"   ","glink":"","agent":"1"}""")).isEmpty(),
      "blank links route nothing",
    )
  }

  @Test
  fun junkMemberRowsAreDroppedNotGuessed() {
    assertEquals(
      emptyMap(),
      PopopxDeviceSync.routeFieldsFromJson(obj("""{"members":[{"name":"no-id"},{},"junk"]}""")),
    )
  }

  @Test
  fun aLaterBasePushDoesNotWipeTheRoutedAddress() {
    PopopxLinkedRoster.ingest(
      PopopxDeviceSync.Kind.GROUPS_SNAPSHOT,
      mapOf(
        "id" to "9", "name" to "Team",
        "address" to "https://smp1.example.invalid/g#grp",
        "members" to """[{"id":"1","name":"Ada"}]""",
      ),
    )
    PopopxLinkedRoster.markLinkAttempted(PopopxDeviceSync.Kind.GROUPS_SNAPSHOT, "9")

    // The mirror loop re-sends the base row (no route fields) on the next diff.
    PopopxLinkedRoster.ingest(PopopxDeviceSync.Kind.GROUPS_SNAPSHOT, mapOf("id" to "9", "name" to "Team Renamed"))
    val kept = PopopxLinkedRoster.rowFor(PopopxDeviceSync.Kind.GROUPS_SNAPSHOT, "9")!!
    assertEquals("https://smp1.example.invalid/g#grp", kept.address, "the routed address survives a plain push")
    assertEquals("""[{"id":"1","name":"Ada"}]""", kept.members)
    assertTrue(kept.linkAttempted, "the one-shot auto-link mark is not re-armed by the same address")

    // A genuinely new address is new information: it re-arms exactly one fresh attempt.
    PopopxLinkedRoster.ingest(
      PopopxDeviceSync.Kind.GROUPS_SNAPSHOT,
      mapOf("id" to "9", "name" to "Team Renamed", "address" to "https://smp1.example.invalid/g#grp2"),
    )
    val rerouted = PopopxLinkedRoster.rowFor(PopopxDeviceSync.Kind.GROUPS_SNAPSHOT, "9")!!
    assertEquals("https://smp1.example.invalid/g#grp2", rerouted.address)
    assertFalse(rerouted.linkAttempted, "a new address earns one new attempt")
    assertNull(rerouted.localChatId)
  }
}
