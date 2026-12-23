package chat.popopx.app.mesh

import chat.popopx.common.mesh.PopopxMeshAdvancedSettings
import chat.popopx.common.mesh.PopopxMeshBridgeSettings
import chat.popopx.common.mesh.PopopxMeshEngine
import chat.popopx.common.mesh.PopopxMeshEventHub
import chat.popopx.common.mesh.PopopxMeshIdentity
import chat.popopx.common.mesh.PopopxMeshFusePhase
import chat.popopx.common.mesh.PopopxMeshKillSwitch
import chat.popopx.common.mesh.PopopxMeshNicknameStore
import chat.popopx.common.mesh.PopopxMeshSecretStore
import chat.popopx.common.mesh.PopopxMeshWipe
import com.russhwolf.settings.PropertiesSettings
import com.russhwolf.settings.Settings
import java.io.File
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** `chat.popopx.mesh.enabled`, read from the same place the settings row writes it. */
private fun meshEnabledKey(): String = PopopxMeshKillSwitch.MESH_ENABLED_KEY

private fun newSettings(): Settings = PropertiesSettings(Properties())

/** A store whose `remove` changes nothing, which is the failure step 2 and step 3 report. */
private class StubbornSettings(private val delegate: Settings = newSettings()) : Settings by delegate {
  override fun remove(key: String) = Unit
  override fun clear() = Unit
}

/**
 * The wipe's four mesh steps, and the fuse that decides whether the mesh may exist at all. The Android host's
 * own method bodies are `androidMain` and never compile here, so this asserts the behaviour those bodies
 * report — the seam, not the wiring.
 */
class PopopxMeshWipeTest {
  private fun runningEngine(
    secrets: FakeMeshSecrets = FakeMeshSecrets(),
  ): Pair<PopopxMeshEngine, FakeMeshTransport> {
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("a")))
    val engine = PopopxMeshEngine(
      transport = transport,
      hub = PopopxMeshEventHub(),
      secrets = secrets,
      relayDelay = { 0.0 },
    )
    runBlocking { engine.start() }
    return engine to transport
  }

  @Test
  fun stoppingTheRadioIsANoOpWhenNoMeshWasEverMounted() = runBlocking {
    assertEquals(emptyList(), PopopxMeshWipe.stopRadio(null))
  }

  @Test
  fun stepOneStopsTheRadioAndReportsNothing() = runBlocking {
    val (engine, transport) = runningEngine()
    try {
      assertEquals(emptyList(), PopopxMeshWipe.stopRadio(engine))
      assertEquals(1, transport.stopCount)
      assertFalse(engine.isRunning)
      assertEquals(null, PopopxMeshEngine.current)
    } finally {
      engine.shutdown()
    }
  }

  @Test
  fun stepTwoBurnsTheStaticKeyAndMintsAFreshIdentity() = runBlocking {
    val secrets = FakeMeshSecrets()
    val (engine, _) = runningEngine(secrets)
    val before = engine.localMeshPublicKeyHex
    assertTrue(secrets.items.containsKey("${PopopxMeshSecretStore.IDENTITY_SERVICE}/${PopopxMeshSecretStore.IDENTITY_ACCOUNT}"))
    try {
      assertEquals(emptyList(), PopopxMeshWipe.burnKeys(engine, secrets))
      assertNotEquals(before, engine.localMeshPublicKeyHex)
      assertEquals(emptyList(), secrets.items.keys.filter { it.startsWith(PopopxMeshSecretStore.IDENTITY_SERVICE) })
      // A node keeps working after its identity burns: the fresh key is minted, not nulled.
      assertTrue(engine.localMeshPublicKeyHex.length == PopopxMeshIdentity.KEY_BYTE_COUNT * 2)
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  @Test
  fun aKeyThatSurvivesRemovalIsReportedTwiceRatherThanSilently() = runBlocking {
    val secrets = FakeMeshSecrets(refuseRemove = true)
    val (engine, _) = runningEngine(secrets)
    try {
      val reasons = PopopxMeshWipe.burnKeys(engine, secrets)
      assertEquals(
        listOf(
          "mesh identity: the static key was still readable after destroyIdentity",
          "mesh identity: the stored key survived removal",
        ),
        reasons,
      )
      assertTrue(secrets.items.isNotEmpty())
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  @Test
  fun stepThreeErasesTheMappingServiceAndBothSwitches() = runBlocking {
    val secrets = FakeMeshSecrets().apply {
      set("peer-a".toByteArray(), PopopxMeshSecretStore.IDENTITY_MAP_SERVICE, PopopxMeshSecretStore.IDENTITY_MAP_ACCOUNT)
    }
    val defaults = newSettings().apply {
      putBoolean(meshEnabledKey(), true)
      putString(PopopxMeshSecretStore.PAIRING_POLICY_KEY, "manual")
    }
    assertEquals(emptyList(), PopopxMeshWipe.eraseMappings(secrets, defaults))
    assertEquals(4, secrets.removeAllCalls)
    assertEquals(emptyList(), secrets.items.keys.filter { it.startsWith(PopopxMeshSecretStore.IDENTITY_MAP_SERVICE) })
    assertEquals(emptyList(), secrets.items.keys.filter { it.startsWith("chat.popopx.mesh.groups") })
    assertFalse(defaults.hasKey(meshEnabledKey()))
    assertFalse(defaults.hasKey(PopopxMeshSecretStore.PAIRING_POLICY_KEY))
  }

  @Test
  fun aMappingServiceThatRefusesToEmptyIsNamedAsAFailure() = runBlocking {
    val secrets = FakeMeshSecrets(refuseRemove = true)
    val reasons = PopopxMeshWipe.eraseMappings(secrets, newSettings())
    assertEquals(
      listOf(
        "identity map: the mapping service was not fully erased",
        "offline groups: the group signing and key service was not fully erased",
        "contact links: the scanned contact/mesh_fp table was not fully erased",
        "cross-channel dedup: the received-id table was not fully erased",
      ),
      reasons,
    )
  }

  @Test
  fun aKillSwitchKeyThatSurvivesRemovalIsNamedAsAFailure() {
    val defaults: Settings = StubbornSettings().apply {
      putBoolean(meshEnabledKey(), true)
      putString(PopopxMeshSecretStore.PAIRING_POLICY_KEY, "manual")
    }
    val reasons = PopopxMeshWipe.eraseMappings(FakeMeshSecrets(), defaults)
    assertEquals(listOf("mesh switches: the kill-switch keys survived removal"), reasons)
    // The reason is only worth anything if the key really is still there afterwards.
    assertTrue(defaults.hasKey(meshEnabledKey()))
  }

  @Test
  fun stepFourNamesTheMeshSandboxInsideTheAppDirectory() {
    val dir = PopopxMeshWipe.sandboxDirectory(File("/data/user/0/com.popopxchat.popopx/files"))
    assertEquals(
      File("/data/user/0/com.popopxchat.popopx/files/popopx/popopx_mesh").path,
      dir.path,
    )
    // The directory is reported whether or not the mesh ever wrote to it.
    assertFalse(dir.exists())
  }
}

/**
 * The fuse, tested with a factory so the case can see exactly how many engines were built: a switch that
 * mounts a second engine on a double tap would leave the first one holding the radio forever.
 */
class PopopxMeshKillSwitchTest {
  private class Harness(
    makeTransport: () -> FakeMeshTransport = { FakeMeshTransport() },
    profileName: () -> String? = { null },
    seed: (Settings) -> Unit = {},
  ) {
    val transports = mutableListOf<FakeMeshTransport>()
    var built = 0
    val defaults: Settings = newSettings()
    val fuse: PopopxMeshKillSwitch

    init {
      seed(defaults)
      fuse = PopopxMeshKillSwitch(defaults = defaults, makeEngine = {
        built += 1
        val transport = makeTransport()
        transports += transport
        PopopxMeshEngine(
          transport = transport,
          hub = PopopxMeshEventHub(),
          secrets = FakeMeshSecrets(),
          relayDelay = { 0.0 },
        )
      }, profileName = profileName)
    }
  }

  @Test
  fun anUnsetKeyRestoresToOffAndBuildsNothing() = runBlocking {
    val harness = Harness()
    try {
      assertFalse(harness.fuse.isEnabled.value, "an absent key starts the switch off")
      harness.fuse.restore()
      assertEquals(0, harness.built)
      assertEquals(PopopxMeshFusePhase.OFF, harness.fuse.phase.value)
      assertEquals(null, harness.fuse.engine())
      assertFalse(harness.fuse.persistedIsEnabled())
      assertFalse(
        PopopxMeshAdvancedSettings(harness.defaults).allowAnonymousBridge(),
        "the bridge stays off until the mesh is explicitly enabled",
      )
    } finally {
      harness.fuse.engine()?.shutdown()
    }
  }

  @Test
  fun switchingOnMountsExactlyOneRunningEngine() = runBlocking {
    val harness = Harness()
    try {
      harness.fuse.setEnabled(true)
      assertEquals(PopopxMeshFusePhase.ON, harness.fuse.phase.value)
      assertEquals(1, harness.built)
      assertEquals(1, harness.transports.single().startCount)
      assertTrue(harness.fuse.persistedIsEnabled())
      harness.fuse.setEnabled(true)
      assertEquals(1, harness.built)
      assertEquals(1, harness.transports.single().startCount)
    } finally {
      harness.fuse.engine()?.shutdown()
    }
  }

  @Test
  fun switchingOffStopsTheRadioAndLeavesNoEngineMounted() = runBlocking {
    val harness = Harness()
    harness.fuse.setEnabled(true)
    val engine = harness.fuse.engine()!!
    try {
      harness.fuse.setEnabled(false)
      assertEquals(PopopxMeshFusePhase.OFF, harness.fuse.phase.value)
      assertEquals(null, harness.fuse.engine())
      assertEquals(1, harness.transports.single().stopCount)
      assertFalse(engine.isRunning)
      assertFalse(harness.fuse.persistedIsEnabled())
      assertEquals(null, PopopxMeshEngine.current)
      val relaunched = PopopxMeshKillSwitch(defaults = harness.defaults, makeEngine = { error("off switch must not build an engine") })
      assertFalse(relaunched.isEnabled.value, "an explicit off survives relaunch")
      relaunched.restore()
      assertEquals(PopopxMeshFusePhase.OFF, relaunched.phase.value)
    } finally {
      engine.shutdown()
    }
  }

  @Test
  fun aKeyLeftOnByACrashRestoresTheMeshWithoutAnyoneTappingTheSwitch() = runBlocking {
    val harness = Harness()
    harness.defaults.putBoolean(meshEnabledKey(), true)
    try {
      harness.fuse.restore()
      assertEquals(PopopxMeshFusePhase.ON, harness.fuse.phase.value)
      assertEquals(1, harness.built)
      assertTrue(
        PopopxMeshBridgeSettings(harness.defaults).isEnabled(),
        "a mesh left running links the anonymous blind relay on restore unless opted out",
      )
    } finally {
      val engine = harness.fuse.engine()
      harness.fuse.setEnabled(false)
      engine?.shutdown()
    }
  }

  @Test
  fun enablingTheMeshTurnsOnAnonymousBlindRelayUnlessExplicitlyOptedOut() = runBlocking {
    val harness = Harness()
    try {
      val advanced = PopopxMeshAdvancedSettings(harness.defaults)
      val bridge = PopopxMeshBridgeSettings(harness.defaults)
      assertFalse(bridge.isEnabled(), "the bridge stays off until the mesh is enabled")
      harness.fuse.enableRequested()
      assertTrue(bridge.isEnabled(), "onboarding turn-on links the anonymous blind relay")
      assertTrue(advanced.allowAnonymousBlindRelay())
      assertTrue(bridge.save(false), "the settings row can still turn blind relay off")
      harness.fuse.setEnabled(false)
      harness.fuse.setEnabled(true)
      assertFalse(bridge.isEnabled(), "an explicit opt-out survives a mesh off/on cycle")
      harness.fuse.enableRequested()
      assertFalse(bridge.isEnabled(), "re-mounting the mesh does not override the explicit opt-out")
      assertTrue(bridge.save(true))
      harness.fuse.setEnabled(false)
      harness.fuse.setEnabled(true)
      assertTrue(bridge.isEnabled(), "the saved preference survives the next mesh off/on cycle")
    } finally {
      val engine = harness.fuse.engine()
      harness.fuse.setEnabled(false)
      engine?.shutdown()
    }
  }

  @Test
  fun explicitLegacyOrBlindRelayOptOutsAreNotOverriddenByMeshEnable() = runBlocking {
    val legacyHarness = Harness(seed = {
      it.putBoolean(PopopxMeshSecretStore.BRIDGE_ENABLED_KEY, false)
    })
    try {
      legacyHarness.fuse.setEnabled(true)
      assertFalse(PopopxMeshBridgeSettings(legacyHarness.defaults).isEnabled())
      assertFalse(legacyHarness.defaults.hasKey(PopopxMeshAdvancedSettings.ALLOW_ANONYMOUS_BRIDGE_KEY))
      assertFalse(
        PopopxMeshAdvancedSettings(legacyHarness.defaults).admitsReverseBeaconRegistrant("a".repeat(64)),
      )
    } finally {
      val engine = legacyHarness.fuse.engine()
      legacyHarness.fuse.setEnabled(false)
      engine?.shutdown()
    }

    val blindHarness = Harness(seed = {
      PopopxMeshAdvancedSettings(it).setAllowAnonymousBlindRelay(false)
    })
    try {
      blindHarness.fuse.enableRequested()
      val advanced = PopopxMeshAdvancedSettings(blindHarness.defaults)
      assertFalse(advanced.allowAnonymousBlindRelay())
      assertFalse(PopopxMeshBridgeSettings(blindHarness.defaults).isEnabled())
      assertFalse(advanced.admitsReverseBeaconRegistrant("a".repeat(64)))
    } finally {
      val engine = blindHarness.fuse.engine()
      blindHarness.fuse.setEnabled(false)
      engine?.shutdown()
    }
  }

  @Test
  fun restoringWithTheKeyOffTearsDownAMeshThisProcessStarted() = runBlocking {
    val harness = Harness()
    harness.fuse.setEnabled(true)
    val engine = harness.fuse.engine()!!
    try {
      harness.defaults.remove(meshEnabledKey())
      harness.fuse.restore()
      assertEquals(PopopxMeshFusePhase.OFF, harness.fuse.phase.value)
      assertEquals(1, harness.transports.single().stopCount)
      assertFalse(engine.isRunning)
    } finally {
      engine.shutdown()
    }
  }

  @Test
  fun anUnsavedCabinNameFollowsTheMessagesProfileInRealTime() = runBlocking {
    var profile = "Elliot"
    val harness = Harness(profileName = { profile })
    val fuse = harness.fuse
    val radio = harness.transports
    try {
      fuse.setEnabled(true)
      val engine = fuse.engine()!!
      assertEquals("Elliot", engine.advertisedName)
      assertEquals("Elliot", fuse.advertisedNickname())

      // A Messages rename reaches the announce before the next start: the follow restarts the engine.
      profile = "Elliot 陈"
      fuse.followProfileName()
      assertEquals("Elliot 陈", engine.advertisedName)
      assertEquals(2, radio.single().startCount)
      assertEquals(1, radio.single().stopCount)

      // Repeating it with nothing changed is a no-op, not another radio cycle.
      fuse.followProfileName()
      assertEquals(2, radio.single().startCount)
    } finally {
      harness.fuse.engine()?.shutdown()
    }
  }

  @Test
  fun aSavedCabinNameOverridesTheFollowUntilItIsCleared() = runBlocking {
    var profile = "Elliot"
    val harness = Harness(profileName = { profile })
    val fuse = harness.fuse
    try {
      fuse.setEnabled(true)
      fuse.setNickname("Cabin Boss")
      assertEquals("Cabin Boss", fuse.engine()!!.advertisedName)

      // The profile moves on; an override must not move with it.
      profile = "Someone Else"
      fuse.followProfileName()
      assertEquals("Cabin Boss", fuse.engine()!!.advertisedName)

      // Clearing hands the field back to the follow — immediately, under the current profile name.
      fuse.clearNickname()
      assertEquals("Someone Else", fuse.engine()!!.advertisedName)
    } finally {
      harness.fuse.engine()?.shutdown()
    }
  }

  @Test
  fun savingTheNameTheProfileAlreadyCarriesIsNotAnOverride() = runBlocking {
    var profile = "Elliot"
    val harness = Harness(profileName = { profile })
    val fuse = harness.fuse
    try {
      fuse.setEnabled(true)
      // Both screens pre-fill the field with the followed name; pressing Save unchanged must keep
      // following, not freeze today's spelling.
      fuse.setNickname("Elliot")
      assertEquals(null, fuse.nickname.value)
      profile = "Elliot Chen"
      fuse.followProfileName()
      assertEquals("Elliot Chen", fuse.engine()!!.advertisedName)
    } finally {
      harness.fuse.engine()?.shutdown()
    }
  }

  @Test
  fun aWhitespaceProfileIsNoNameAndTheAnnounceOmitsIt() = runBlocking {
    val harness = Harness(profileName = { "   " })
    val fuse = harness.fuse
    try {
      fuse.setEnabled(true)
      assertEquals(null, fuse.advertisedNickname())
      assertEquals(null, fuse.engine()!!.advertisedName)
      // And a follow with nothing to follow does not cycle the radio.
      fuse.followProfileName()
      assertEquals(1, harness.transports.single().startCount)
    } finally {
      harness.fuse.engine()?.shutdown()
    }
  }

  @Test
  fun thePlaceholderOldBuildsSavedReadsAsNoNameAndNeverPinsTheFollow() = runBlocking {
    var profile = "Elliot"
    // The pre-follow builds pre-filled the field with the literal default, so a Save stored it as an
    // "override" the user never typed; an upgraded device carries exactly this key.
    val harness = Harness(profileName = { profile }, seed = { it.putString(PopopxMeshNicknameStore.KEY, "mesh user") })
    val fuse = harness.fuse
    try {
      assertEquals(null, fuse.nickname.value, "the old placeholder is not a saved name")
      fuse.setEnabled(true)
      assertEquals("Elliot", fuse.engine()!!.advertisedName)
      // And saving the field unchanged (it shows the placeholder before any name exists) does not pin it.
      fuse.setNickname("mesh user")
      assertEquals(null, fuse.nickname.value)
      assertFalse(harness.defaults.hasKey(PopopxMeshNicknameStore.KEY))
      profile = "Elliot 陈"
      fuse.followProfileName()
      assertEquals("Elliot 陈", fuse.engine()!!.advertisedName)
    } finally {
      harness.fuse.engine()?.shutdown()
    }
  }
}
