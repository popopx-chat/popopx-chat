package chat.popopx.app.mesh

import chat.popopx.common.mesh.PopopxMeshEngine
import chat.popopx.common.mesh.PopopxMeshEventHub
import chat.popopx.common.mesh.PopopxMeshFusePhase
import chat.popopx.common.mesh.PopopxMeshKillSwitch
import chat.popopx.common.mesh.PopopxMeshNicknameStore
import com.russhwolf.settings.PropertiesSettings
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

/**
 * The plaza's display name: the signed-in account's own name fills the place the hard-coded "mesh user" used
 * to hold (the literal survives only as the no-account default), and a profile change — a PROFILE_SNAPSHOT
 * landing or an account switch — re-announces the new name while an unchanged one restarts nothing.
 */
class PopopxMeshNicknameTest {

  @Test
  fun theSignedInNameWinsOverTheDefaultButNotOverAnExplicitChoice() {
    assertEquals("Alice", PopopxMeshNicknameStore.effective(stored = "Alice", userName = "Bob"))
    assertEquals("Bob", PopopxMeshNicknameStore.effective(stored = null, userName = "Bob"))
  }

  @Test
  fun anEmptyNameFallsBackSafely() {
    assertEquals("mesh user", PopopxMeshNicknameStore.effective(stored = null, userName = null))
    assertEquals("mesh user", PopopxMeshNicknameStore.effective(stored = " ", userName = ""))
    assertEquals("mesh user", PopopxMeshNicknameStore.effective(stored = "", userName = "  "))
  }

  @Test
  fun aLongProfileNameIsClampedToTheAnnounceLimit() {
    val long = "名".repeat(40)
    val effective = PopopxMeshNicknameStore.effective(stored = null, userName = long)
    assertEquals(PopopxMeshNicknameStore.MAX_CHARACTERS, effective.codePointCount(0, effective.length))
  }

  private class Harness {
    val defaults = PropertiesSettings(Properties())
    val transports = mutableListOf<FakeMeshTransport>()
    val engines = mutableListOf<PopopxMeshEngine>()
    var profile: String? = null
    val fuse = PopopxMeshKillSwitch(
      defaults = defaults,
      makeEngine = {
        val transport = FakeMeshTransport()
        transports += transport
        PopopxMeshEngine(
          transport = transport,
          hub = PopopxMeshEventHub(),
          secrets = FakeMeshSecrets(),
          relayDelay = { 0.0 },
        ).also { engines += it }
      },
      profileName = { profile },
    )

    fun shutDown() = runBlocking {
      fuse.setEnabled(false)
      engines.forEach { it.shutdown() }
    }
  }

  @Test
  fun switchingOnAdvertisesTheSignedInName() = runBlocking {
    val h = Harness()
    h.profile = "Bob"
    try {
      h.fuse.setEnabled(true)
      assertEquals(PopopxMeshFusePhase.ON, h.fuse.phase.value)
      assertEquals("Bob", h.fuse.startedNickname)
      assertEquals("Bob", h.fuse.effectiveNickname())
    } finally {
      h.shutDown()
    }
  }

  @Test
  fun aSignedOutFuseAdvertisesTheDefault() = runBlocking {
    val h = Harness()
    try {
      h.fuse.setEnabled(true)
      assertEquals(PopopxMeshNicknameStore.DEFAULT_NICKNAME, h.fuse.startedNickname)
    } finally {
      h.shutDown()
    }
  }

  @Test
  fun aProfileChangeReannouncesWhileAnUnchangedNameRestartsNothing() = runBlocking {
    val h = Harness()
    h.profile = "Bob"
    try {
      h.fuse.setEnabled(true)
      val transport = h.transports.single()
      assertEquals(1, transport.startCount)

      h.fuse.syncProfileName()
      assertEquals(1, transport.startCount)

      h.profile = "Carol"
      h.fuse.syncProfileName()
      assertEquals("Carol", h.fuse.startedNickname)
      assertEquals(2, transport.startCount)
      assertEquals(1, h.engines.size)
    } finally {
      h.shutDown()
    }
  }

  @Test
  fun anExplicitCabinNicknameSurvivesProfileChanges() = runBlocking {
    val h = Harness()
    h.profile = "Bob"
    try {
      h.fuse.setNickname("Alice")
      h.fuse.setEnabled(true)
      assertEquals("Alice", h.fuse.startedNickname)

      h.profile = "Carol"
      h.fuse.syncProfileName()
      assertEquals("Alice", h.fuse.startedNickname)
      assertEquals(1, h.transports.single().startCount)
    } finally {
      h.shutDown()
    }
  }

  @Test
  fun aClosedFuseIgnoresProfileChanges() = runBlocking {
    val h = Harness()
    h.profile = "Bob"
    try {
      h.fuse.syncProfileName()
      assertEquals(0, h.transports.size)
      assertEquals(PopopxMeshFusePhase.OFF, h.fuse.phase.value)
    } finally {
      h.shutDown()
    }
  }
}
