package chat.popopx.desktop.pairing

import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxBadgePhase
import chat.popopx.common.commerce.PopopxCommerceStore
import chat.popopx.common.commerce.PopopxMembershipGate
import chat.popopx.common.commerce.PopopxMembershipPhase
import chat.popopx.common.commerce.popopxMembershipPhase
import chat.popopx.common.model.ChatType
import com.russhwolf.settings.PropertiesSettings
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Properties
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

// What the Mac must do with the phone's authorization payload once the transport hands it over:
// roster rows are merged durably (they survive a restart, upsert instead of piling up, and can be
// wiped), and the sealed entitlement decodes into the badge state machine the nav pill and the
// membership gate read. The UDP receive path itself is covered by PopopxLinkHandshakeTest; these
// tests never touch the pairing store's real files or the Keychain.

class PopopxSyncImportTest {
  private val scratch: File = Files.createTempDirectory("popopx-roster-test").toFile()

  @AfterTest
  fun cleanup() {
    scratch.deleteRecursively()
  }

  private fun newStore(name: String = "roster.json") = PopopxLinkedRosterStore(File(scratch, name))

  @Test
  fun rosterRowsMergeByKindAndIdAndSurviveARestart() {
    val file = File(scratch, "roster.json")
    val first = PopopxLinkedRosterStore(file)
    assertTrue(first.ingest(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, mapOf(
      "id" to "7", "name" to "Alice", "full" to "Alice Doe", "active" to "true", "deleted" to "false",
    )))
    assertTrue(first.ingest(PopopxDeviceSync.Kind.GROUPS_SNAPSHOT, mapOf(
      "id" to "7", "name" to "Family", "deleted" to "false",
    )))
    assertEquals(2, first.rows.size, "the same numeric id under another kind is a different row")

    // The phone re-pushes the contact with a new name: merge, never duplicate.
    assertTrue(first.ingest(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, mapOf(
      "id" to "7", "name" to "Alice B.", "active" to "false", "deleted" to "false",
    )))
    assertEquals(2, first.rows.size)
    assertEquals("Alice B.", first.rows.single { it.kind == PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT }.name)

    // Durable: a fresh store over the same file is a relaunch and must list the same rows.
    val reopened = PopopxLinkedRosterStore(file)
    assertEquals(first.rows.map { it.kind to it.id }, reopened.rows.map { it.kind to it.id })
    val contact = reopened.rows.single { it.kind == PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT }
    assertEquals("Alice B.", contact.name)
    assertFalse(contact.listed, "active=false rows are listed but not lit")
    assertNull(contact.fullName, "an omitted optional field must not resurrect the old value")

    // Wipe (unlink/revoke path) deletes the file so a locked Mac keeps no phone names.
    reopened.clear()
    assertEquals(0, reopened.rows.size)
    assertFalse(file.exists(), "clear() must delete the on-disk snapshot")
  }

  @Test
  fun rosterRowsRejectPayloadsWithoutIdOrName() {
    val store = newStore()
    assertFalse(store.ingest(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, mapOf("name" to "no id")))
    assertFalse(store.ingest(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, mapOf("id" to "9")))
    assertEquals(0, store.rows.size)
  }

  @Test
  fun extendedRosterFieldsSurviveARestartAndBindingsOutlivePushes() {
    val file = File(scratch, "extended.json")
    val store = PopopxLinkedRosterStore(file)
    assertTrue(
      store.ingest(
        PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT,
        mapOf(
          "id" to "7", "name" to "Alice",
          "address" to "simplex:/contact#fabricated.invalid?k=abc",
          "members" to """[{"id":"1","name":"Alice"},{"id":"2","name":"Bob"}]""",
        ),
      ),
    )
    val row = store.rows.single()
    assertEquals("simplex:/contact#fabricated.invalid?k=abc", row.address)
    assertEquals("Alice", row.memberNames()["1"])
    assertEquals("Bob", row.memberNames()["2"])

    // The auto-link binds the local chat; the binding is part of the row, not a side table.
    store.bindLocalChat(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, "7", 4242)
    assertEquals(4242L, store.localChatIdFor(7))
    assertEquals("7", store.rowByLocalChat(4242)?.id, "the reverse lookup finds the same phone row")

    // Everything above survives a relaunch.
    val firstReopen = PopopxLinkedRosterStore(file)
    val persisted = firstReopen.rows.single()
    assertEquals(4242L, persisted.localChatId)
    assertEquals("Alice", persisted.memberNames()["1"])
    assertEquals("Bob", persisted.memberNames()["2"], "the members map survives restarts")

    // A later push of the same row keeps the binding and the one-shot mark…
    store.markLinkAttempted(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, "7")
    assertTrue(
      store.ingest(
        PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT,
        mapOf("id" to "7", "name" to "Alice B.", "address" to "simplex:/contact#fabricated.invalid?k=abc"),
      ),
    )
    var merged = store.rows.single()
    assertEquals(4242L, merged.localChatId, "a binding outlives later roster pushes")
    assertTrue(merged.linkAttempted)

    // …and a NEW address is a new connection: the one-shot mark resets, the binding stays.
    store.ingest(
      PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT,
      mapOf("id" to "7", "name" to "Alice B.", "address" to "simplex:/contact#second.invalid?k=def"),
    )
    merged = store.rows.single()
    assertEquals("simplex:/contact#second.invalid?k=def", merged.address)
    assertFalse(merged.linkAttempted, "a changed address is a fresh link attempt")
    assertEquals(4242L, merged.localChatId)

    val reopened = PopopxLinkedRosterStore(file)
    assertEquals(4242L, reopened.rows.single().localChatId, "the binding is durable, not in-memory")
    assertEquals("simplex:/contact#second.invalid?k=def", reopened.rows.single().address)
  }

  @Test
  fun memberNamesParseBothWireFormsAndDegradeGracefully() {
    val colonPairs = PopopxLinkedRosterRow(
      PopopxDeviceSync.Kind.GROUPS_SNAPSHOT, "9", "Family", null, active = true, deleted = false,
      updatedAtMs = 0, members = "1:Alice; 2:Bob ;broken;:nameless",
    )
    assertEquals(mapOf("1" to "Alice", "2" to "Bob"), colonPairs.memberNames())

    val garbage = colonPairs.copy(members = "{not json and not pairs}")
    assertTrue(garbage.memberNames().isEmpty(), "an unparsable members payload is emptiness, not a crash")
    assertTrue(colonPairs.copy(members = null).memberNames().isEmpty())
  }

  @Test
  fun singletonFeedsTheSameStoreAndFiltersByKind() {
    val previous = PopopxLinkedRoster.store
    try {
      PopopxLinkedRoster.store = newStore("singleton.json")
      assertEquals(0, PopopxLinkedRoster.rows.size)
      assertTrue(PopopxLinkedRoster.ingest(PopopxDeviceSync.Kind.CHANNELS_SNAPSHOT, mapOf("id" to "3", "name" to "News")))
      assertTrue(PopopxLinkedRoster.ingest(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, mapOf("id" to "4", "name" to "Bob")))
      assertEquals(2, PopopxLinkedRoster.rows.size)
      assertEquals(listOf("Bob"), PopopxLinkedRoster.rowsOf(setOf(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT)).map { it.name })
      assertEquals(listOf("News"), PopopxLinkedRoster.rowsOf(setOf(PopopxDeviceSync.Kind.CHANNELS_SNAPSHOT)).map { it.name })
      PopopxLinkedRoster.clear()
      assertEquals(0, PopopxLinkedRoster.rows.size)
    } finally {
      PopopxLinkedRoster.store = previous
    }
  }

  @Test
  fun sealedEntitlementDecodesAndLightsTheBadgeForThirtyDays() {
    val now = 1_700_000_000_000L
    val day = 86_400_000L
    val token = "one-time-pairing-token"
    // Exactly the payload the phone seals (Android pushEntitlement): five flat keys.
    val plain = """{"phase":"active","tier":"m","expiresAtMs":${now + 30 * day},"creditsBalance":230,"updatedAtMs":$now}"""
      .toByteArray(StandardCharsets.UTF_8)
    val (sealed, iv) = PopopxDeviceSync.sealSnapshot(plain, token)
    val reopened = PopopxDeviceSync.openSnapshot(sealed, iv, token)
    assertNotNull(reopened, "the phone's AES-GCM seal must open with the pairing token")

    val obj = Json.parseToJsonElement(String(reopened, StandardCharsets.UTF_8)).jsonObject
    val incoming = PopopxDeviceSync.parseInheritedEntitlement(obj)
    assertNotNull(incoming)
    assertEquals("active", incoming.phaseWire)
    assertEquals("m", incoming.tierWire)
    assertEquals(now + 30 * day, incoming.expiresAtMs)
    assertEquals(230, incoming.creditsBalance)
    assertEquals(now, incoming.updatedAtMs)

    // The seam the Mac UI reads: same injectable manager shape the commerce tests use.
    val defaults = PropertiesSettings(Properties()) { }
    val manager = PopopxBadgeManager(defaults = defaults, store = PopopxCommerceStore(defaults), nowMs = { now })
    assertTrue(manager.inheritEntitlement(incoming, now))
    val phase = assertIs<PopopxBadgePhase.Active>(manager.effectivePhase(now))
    assertEquals(now + 30 * day, phase.expiresAtMs, "the nav pill countdown comes from this expiry")
    assertEquals(PopopxBadgePhase.Active::class, manager.phase::class, "the Compose-observable phase flips in the same call")

    // The gate maps that lit badge to MEMBER and stays open for writes.
    val membership = popopxMembershipPhase(manager.effectivePhase(now), manager.hasClaimedTrial(), manager.hasPaidHistory())
    assertEquals(PopopxMembershipPhase.MEMBER, membership)
    val gate = PopopxMembershipGate(enforced = true, phaseProvider = {
      popopxMembershipPhase(manager.effectivePhase(now), manager.hasClaimedTrial(), manager.hasPaidHistory())
    })
    assertFalse(gate.blocksSend(ChatType.Direct))
    assertFalse(gate.blocksCreateChat())
  }

  @Test
  fun entitlementParserRejectsWhatItCannotDerive() {
    val json = Json { ignoreUnknownKeys = true }
    fun parse(text: String) = PopopxDeviceSync.parseInheritedEntitlement(json.parseToJsonElement(text).jsonObject)

    assertNull(parse("""{"tier":"m","updatedAtMs":5}"""), "no phase = no entitlement")
    assertNull(parse("""{"phase":"active"}"""), "no updatedAtMs = no watermark, refuse the frame")
    val dormant = parse("""{"phase":"dormant","updatedAtMs":9}""")
    assertNotNull(dormant)
    assertNull(dormant.tierWire)
    assertEquals(0L, dormant.expiresAtMs)
  }
}
