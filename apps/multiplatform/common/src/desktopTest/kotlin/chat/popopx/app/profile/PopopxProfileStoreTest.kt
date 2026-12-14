package chat.popopx.app.profile

import chat.popopx.common.profile.PopopxProfileBlock
import chat.popopx.common.profile.PopopxProfileDelivery
import chat.popopx.common.profile.PopopxProfileError
import chat.popopx.common.profile.PopopxProfileException
import chat.popopx.common.profile.PopopxProfileLimits
import chat.popopx.common.profile.PopopxProfileManifest
import chat.popopx.common.profile.PopopxProfileMedia
import chat.popopx.common.profile.PopopxProfileMediaKind
import chat.popopx.common.profile.PopopxProfileMediaLoad
import chat.popopx.common.profile.PopopxProfileReadKey
import chat.popopx.common.profile.PopopxProfileReadState
import chat.popopx.common.profile.PopopxProfileSendMode
import chat.popopx.common.profile.PopopxProfileStore
import com.popopxchat.popopx.withTempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The archive and the read clock, pinned to `ProfileStorageManager.swift`: the ttl binds once while the card is
// still unopened, first-open is idempotent, a clock that jumps backwards is surfaced, and a state file that cannot
// be read degrades to memory instead of being silently replaced (which would hand out a second window).

class PopopxProfileStoreTest {

  private fun withStoreDir(block: (File) -> Unit) = withTempDir { block(it.toFile()) }

  private fun manifest() = PopopxProfileManifest(
    profileVersion = PopopxProfileLimits.VERSION,
    profileId = "0123abcd-0000-4000-8000-00000000abcd",
    title = "Zhang San",
    subtitle = null,
    sendMode = PopopxProfileSendMode.EPHEMERAL,
    ttlSeconds = 300,
    deliveryMode = PopopxProfileDelivery.FULL_MEDIA,
    omittedMediaCount = 0,
    enableAntiSpyCamera = false,
    updatedAt = 1_754_894_553.5,
    blocks = listOf(PopopxProfileBlock.Text("Hello")),
  )

  @Test
  fun safeComponentIsIdentityOnlyForTheAllowedAlphabet() = withStoreDir { dir ->
    val store = PopopxProfileStore(dir)
    assertEquals("abc_DEF-123", store.safeComponent("abc_DEF-123"))
    assertTrue(store.isSafeIdentifier("abc_DEF-123"))
    assertEquals("invalid", store.safeComponent("a/b"))
    assertEquals("invalid", store.safeComponent(".."))
    assertEquals("invalid", store.safeComponent(""))
    assertEquals("invalid", store.safeComponent("a".repeat(65)))
    assertFalse(store.isSafeIdentifier("../../etc"))
    assertEquals("invalid", store.mediaDirectory("../../etc").name)
  }

  @Test
  fun draftRoundTripsThroughTheMakeGate() = withStoreDir { dir ->
    val store = PopopxProfileStore(dir)
    assertNull(store.loadEditable())
    store.saveEditable(manifest())
    assertEquals(manifest().normalized(), store.loadEditable())
    assertTrue(store.manifestFile.isFile)
    assertTrue(store.manifestFile.readText().startsWith("{\"blocks\":[{\"text\":{\"_0\":\"Hello\"}}]"))
  }

  @Test
  fun draftThatTheWireWouldRefuseIsNeverArchived() = withStoreDir { dir ->
    val store = PopopxProfileStore(dir)
    val error = try {
      store.saveEditable(manifest().copy(sendMode = PopopxProfileSendMode.STANDARD))
      null
    } catch (e: PopopxProfileException) {
      e.error
    }
    assertEquals(PopopxProfileError.InvalidTTL(300), error)
    assertFalse(store.manifestFile.exists())
  }

  @Test
  fun unreadableDraftIsKeptNotDeleted() = withStoreDir { dir ->
    val store = PopopxProfileStore(dir)
    store.manifestFile.parentFile.mkdirs()
    store.manifestFile.writeText("{not json")
    val before = store.manifestFile.readBytes()
    assertNull(store.loadEditable())
    assertTrue(store.manifestFile.readBytes().contentEquals(before))
  }

  @Test
  fun ttlBindsOnTheFirstUnreadStateAndNeverMoves() = withStoreDir { dir ->
    val store = PopopxProfileStore(dir)
    val key = PopopxProfileReadKey(7, 11)
    assertEquals(PopopxProfileReadState.Unread, store.readState(key, 300, 1_000_000))
    assertTrue(store.readStateFile.readText().contains("\"ttlSeconds\":300"))
    assertEquals(PopopxProfileReadState.Unread, store.readState(key, 60, 1_001_000))
    assertTrue(store.readStateFile.readText().contains("\"ttlSeconds\":300"))
    val opened = store.markFirstOpened(key, 2_000_000) as PopopxProfileReadState.Counting
    assertEquals(2_000.0, opened.firstOpenedAt)
    assertEquals(300, opened.remainingSeconds)
    // A second open keeps the first instant; a state read five seconds in counts down from it.
    val again = store.markFirstOpened(key, 2_003_000) as PopopxProfileReadState.Counting
    assertEquals(2_000.0, again.firstOpenedAt)
    val counted = store.readState(key, 300, 2_005_400) as PopopxProfileReadState.Counting
    assertEquals(2_000.0, counted.firstOpenedAt)
    assertEquals(294, counted.remainingSeconds)
  }

  @Test
  fun theClockExpiresTheWayIosRoundsIt() = withStoreDir { dir ->
    val store = PopopxProfileStore(dir)
    val key = PopopxProfileReadKey(7, 12)
    store.readState(key, 300, 1_000_000)
    store.markFirstOpened(key, 2_000_000)
    assertEquals(1, (store.readState(key, 300, 2_299_000) as PopopxProfileReadState.Counting).remainingSeconds)
    assertTrue(store.readState(key, 300, 2_299_100) is PopopxProfileReadState.Expired)
    assertTrue(store.readState(key, 300, 2_301_000) is PopopxProfileReadState.Expired)
  }

  @Test
  fun aBackwardsClockIsSurfacedWithinTwoSecondsTolerance() = withStoreDir { dir ->
    val store = PopopxProfileStore(dir)
    val key = PopopxProfileReadKey(7, 13)
    store.readState(key, 300, 5_000_000)
    store.markFirstOpened(key, 6_000_000)
    val rewound = store.readState(key, 300, 5_996_000)
    assertTrue(rewound is PopopxProfileReadState.ClockRewound)
    assertEquals(6_000.0, (rewound as PopopxProfileReadState.ClockRewound).firstOpenedAt)
    // Within tolerance the max(0, elapsed) floor keeps the full window.
    val inside = store.readState(key, 300, 5_999_000) as PopopxProfileReadState.Counting
    assertEquals(300, inside.remainingSeconds)
  }

  @Test
  fun readStatePersistsAcrossInstances() = withStoreDir { dir ->
    val key = PopopxProfileReadKey(7, 14)
    PopopxProfileStore(dir).apply {
      readState(key, 300, 1_000_000)
      markFirstOpened(key, 2_000_000)
    }
    val second = PopopxProfileStore(dir).readState(key, 300, 2_010_000) as PopopxProfileReadState.Counting
    assertEquals(2_000.0, second.firstOpenedAt)
    assertEquals(290, second.remainingSeconds)
  }

  @Test
  fun forgetReadHandsTheNextWindowASecondChanceWithAFreshTtl() = withStoreDir { dir ->
    val store = PopopxProfileStore(dir)
    val key = PopopxProfileReadKey(7, 15)
    store.readState(key, 300, 1_000_000)
    store.markFirstOpened(key, 2_000_000)
    store.forgetRead(key)
    assertFalse(store.readStateFile.readText().contains("\"7:15\""))
    assertEquals(PopopxProfileReadState.Unread, store.readState(key, 60, 3_000_000))
    val reopened = store.markFirstOpened(key, 3_000_000) as PopopxProfileReadState.Counting
    assertEquals(60, reopened.remainingSeconds)
  }

  @Test
  fun anUnreadableStateFileStaysUntouchedAndTheTableLivesInMemory() = withStoreDir { dir ->
    val garbage = "{ half a record"
    File(dir, "read-state.json").writeText(garbage)
    val store = PopopxProfileStore(dir)
    val key = PopopxProfileReadKey(7, 16)
    assertEquals(PopopxProfileReadState.Unread, store.readState(key, 300, 1_000_000))
    val opened = store.markFirstOpened(key, 1_100_000)
    assertTrue(opened is PopopxProfileReadState.Counting)
    assertEquals(garbage, File(dir, "read-state.json").readText())
    // Nothing was persisted: a fresh instance starts from unread again rather than granting the memory view.
    assertEquals(
      PopopxProfileReadState.Unread,
      PopopxProfileStore(dir).readState(key, 300, 1_200_000),
    )
  }

  @Test
  fun aRecordWithoutATtlCountsZeroOnOpen() = withStoreDir { dir ->
    val store = PopopxProfileStore(dir)
    val key = PopopxProfileReadKey(7, 17)
    val opened = store.markFirstOpened(key, 1_000_000) as PopopxProfileReadState.Counting
    assertEquals(0, opened.remainingSeconds)
    // The stored record has no ttl to bind; a later state read counts with the caller's ttl from the same instant.
    val counted = store.readState(key, 300, 1_002_000) as PopopxProfileReadState.Counting
    assertEquals(298, counted.remainingSeconds)
  }

  @Test
  fun degenerateStoredInstantsReadAsExpired() = withStoreDir { dir ->
    File(dir, "read-state.json").writeText("""{"7:18":{"ttlSeconds":300,"firstOpenedAt":0},"7:19":{"firstOpenedAt":-5}}""")
    val store = PopopxProfileStore(dir)
    assertEquals(
      PopopxProfileReadState.Expired(0.0),
      store.readState(PopopxProfileReadKey(7, 18), 300, 1_000_000),
    )
    assertEquals(
      PopopxProfileReadState.Expired(0.0),
      store.readState(PopopxProfileReadKey(7, 19), 300, 1_000_000),
    )
  }

  @Test
  fun mediaWalksAdoptLoadAndRemove() = withStoreDir { dir ->
    val store = PopopxProfileStore(dir)
    val scratch = File(dir, "scratch.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
    val media = store.adoptMedia("p1", "m1", PopopxProfileMediaKind.IMAGE, scratch, 4, null)
    assertEquals(PopopxProfileMedia("m1", PopopxProfileMediaKind.IMAGE, 4), media)
    assertFalse(scratch.exists())
    val loaded = store.loadMedia("p1", media)
    assertTrue(loaded is PopopxProfileMediaLoad.Loaded)
    val loadedFile = (loaded as PopopxProfileMediaLoad.Loaded).file
    assertEquals(4L, loadedFile.length())
    assertEquals(
      File(File(File(dir, "media"), "p1"), "m1.jpg").absolutePath,
      loadedFile.absolutePath,
    )
    assertTrue(store.loadMedia("p1", media.copy(mediaId = "missing")) is PopopxProfileMediaLoad.Missing)
    store.removeMedia("p1", listOf("m1"))
    assertTrue(store.loadMedia("p1", media) is PopopxProfileMediaLoad.Missing)
  }

  @Test
  fun removeMediaAlsoSweepsInFlightExportNames() = withStoreDir { dir ->
    val store = PopopxProfileStore(dir)
    val directory = store.mediaDirectory("p2")
    directory.mkdirs()
    File(directory, "abc.mp4").writeText("done")
    File(directory, "abc.exporting.mp4").writeText("half")
    File(directory, "keep.mp4").writeText("other")
    store.removeMedia("p2", listOf("abc"))
    assertFalse(File(directory, "abc.mp4").exists())
    assertFalse(File(directory, "abc.exporting.mp4").exists())
    assertTrue(File(directory, "keep.mp4").exists())
    store.removeAllMedia("p2")
    assertFalse(directory.exists())
  }

  @Test
  fun adoptedFileLandsUnderTheSanitizedIdentifier() = withStoreDir { dir ->
    val store = PopopxProfileStore(dir)
    val scratch = File(dir, "s.bin").apply { writeText("x") }
    val media = store.adoptMedia("../../etc", "m9", PopopxProfileMediaKind.VIDEO, scratch, 1, 3)
    assertEquals(PopopxProfileMediaKind.VIDEO, media.kind)
    assertTrue(store.mediaFile("../../etc", "m9", PopopxProfileMediaKind.VIDEO).path.contains("${File.separator}invalid${File.separator}"))
  }
}
