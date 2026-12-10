package chat.popopx.common.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The pure half of the Round D database self-heal (field incident 2026-12-10): the
 * `ErrorNotADatabase` predicate with its negative controls, the platform gates, and the
 * close-before-delete ordering contract every deleter now relies on.
 *
 * The side-effecting recovery itself (close live store → rename aside → rebuild) is not driven
 * here: in this JVM [ChatController.getChatCtrl] is `-1`, so an end-to-end intercept would
 * rename real database files instead of fixtures.
 */
class PopopxDatabaseSelfHealTest {

  // The exact text the field dialog showed (2026-12-10: "error store: error store dBException
  // SQLite3 returned ErrorNotADatabase while attempting to perform step: file is not a database").
  private val fieldText =
    "error store: error store dBException SQLite3 returned ErrorNotADatabase while attempting to perform step: file is not a database"

  @Test
  fun theFieldFailureTextIsRecognised() {
    assertTrue(PopopxDatabaseSelfHeal.isNotADatabaseFailure(fieldText))
  }

  @Test
  fun theBareSqliteMarkerIsAlsoRecognised() {
    assertTrue(PopopxDatabaseSelfHeal.isNotADatabaseFailure("SQLite3 returned Error while attempting to perform step: file is not a database"))
  }

  @Test
  fun unrelatedDatabaseFailuresAreNotClaimed() {
    assertFalse(PopopxDatabaseSelfHeal.isNotADatabaseFailure("error store: error store dBException SQLite3 returned ErrorNotAnError while attempting to prepare: table chats has no column named x"))
    assertFalse(PopopxDatabaseSelfHeal.isNotADatabaseFailure("database is locked"))
    assertFalse(PopopxDatabaseSelfHeal.isNotADatabaseFailure("database disk image is malformed"))
    assertFalse(PopopxDatabaseSelfHeal.isNotADatabaseFailure(""))
    assertFalse(PopopxDatabaseSelfHeal.isNotADatabaseFailure(null))
  }

  @Test
  fun theGatesRequireDesktopKeychainModeAndASqliteBackend() {
    assertTrue(PopopxDatabaseSelfHeal.shouldSelfHeal(fieldText, isDesktop = true, databaseBackend = "sqlite", storeDBPassphrase = true))
    assertFalse(PopopxDatabaseSelfHeal.shouldSelfHeal(fieldText, isDesktop = false, databaseBackend = "sqlite", storeDBPassphrase = true), "phones must keep their own recovery UI")
    assertFalse(PopopxDatabaseSelfHeal.shouldSelfHeal(fieldText, isDesktop = true, databaseBackend = "postgres", storeDBPassphrase = true), "postgres never has file headers to rename")
    assertFalse(PopopxDatabaseSelfHeal.shouldSelfHeal(fieldText, isDesktop = true, databaseBackend = "sqlite", storeDBPassphrase = false), "a user-typed passphrase may simply be wrong for an intact file")
    assertFalse(PopopxDatabaseSelfHeal.shouldSelfHeal("database is locked", isDesktop = true, databaseBackend = "sqlite", storeDBPassphrase = true))
  }

  @Test
  fun theLiveStoreIsClosedBeforeAnythingIsDeleted() {
    val events = mutableListOf<String>()
    val ctrl = 42L
    closeLiveStoreBeforeDeletion(
      getCtrl = { ctrl },
      close = { events += "close:$it" },
    )
    events += "delete"
    assertEquals(listOf("close:42", "delete"), events)
  }

  @Test
  fun aMissingOrSentinelControllerSkipsTheClose() {
    var renders = 0
    closeLiveStoreBeforeDeletion(getCtrl = { null }, close = { renders += 1 })
    closeLiveStoreBeforeDeletion(getCtrl = { -1L }, close = { renders += 1 })
    assertEquals(0, renders)
  }

  @Test
  fun aFailingCloseNeverAbortsTheDeletion() {
    val deleted = mutableListOf<String>()
    closeLiveStoreBeforeDeletion(
      getCtrl = { 7L },
      close = { throw IllegalStateException("store already closed") },
    )
    deleted += "delete"
    assertEquals(listOf("delete"), deleted, "the deletion the caller asked for must still happen")
  }
}
