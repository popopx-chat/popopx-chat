package chat.popopx.common.mesh

import chat.popopx.common.meshtastic.PopopxMeshtasticRuntime
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.settings
import com.russhwolf.settings.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The fuse's own four states, in iOS' order (`PopopxMeshFusePhase`). */
enum class PopopxMeshFusePhase {
  OFF,
  STARTING,
  ON,
  STOPPING,
  ;

  val isIdle: Boolean get() = this == OFF
}

private fun defaultProductionMeshEngine(): PopopxMeshEngine = PopopxMeshEngine(
  bridgeService = PopopxMeshBridgeService(
    enabledProvider = { PopopxMeshBridgeSettings().isEnabled() },
    onlineProvider = { PopopxDirectMeshChat.networkOnline(chatModel.networkInfo.value) },
    deliverer = PopopxMeshAppBridgeDeliverer.shared,
  ),
).also { engine ->
  PopopxReverseMeshRuntime.shared.attach(engine)
  PopopxMeshtasticRuntime.shared.attachToEngine(engine)
}

/**
 * The global mesh switch — `PopopxMeshUI/PopopxMeshKillSwitch.swift`, reduced to the components this port has.
 *
 * iOS declares four components (engine, health monitor, optional pairing, interface mirror); Groups, Proximity,
 * Health and the state source are all HOLD this round, so the only component here is the engine and the mirror is
 * the event hub the engine stops with itself. What is kept is the switch's *discipline*, which is the part that
 * matters for a security feature:
 *
 * - the persisted key is written before anything starts or stops (`:317`), so a process that dies mid-transition
 *   cannot leave a running radio behind an off switch;
 * - an absent key is false (`UserDefaults.bool`), so the fuse is off until somebody decides;
 * - turning the fuse on also enables the anonymous blind relay unless the user explicitly turned it off;
 * - a transition superseded mid-flight does not overwrite the newer answer (`generation`, `:361-374`);
 * - off means off: every component is stopped even when turning off from a state that was never started
 *   (`restoreOnLaunch`, `:305-306`).
 */
class PopopxMeshKillSwitch(
  private val defaults: Settings = settings,
  private val nicknameStore: PopopxMeshNicknameStore = PopopxMeshNicknameStore(defaults),
  private val makeEngine: () -> PopopxMeshEngine = ::defaultProductionMeshEngine,
  /**
   * The Messages profile's display name. Until the user saves a Cabin name of their own, this is what the
   * mesh advertises: a neighbour should read the same name here that the user answers to in Messages, not
   * a placeholder. A lambda because the profile load runs after this object is constructed, and because a
   * test needs to move the name without a ChatModel.
   */
  private val profileName: () -> String? = { chatModel.currentUser.value?.displayName },
) {
  /** iOS serialises this on `@MainActor`; one mutex is the same guarantee without forcing the caller onto a thread. */
  private val transition = Mutex()
  private var mounted: PopopxMeshEngine? = null
  private var generation = 0

  /** What `engine.start` was last given, so the follow below can skip a restart that would change nothing. */
  private var appliedNickname: String? = null

  val isEnabled: MutableStateFlow<Boolean> = MutableStateFlow(persistedIsEnabled())
  val phase: MutableStateFlow<PopopxMeshFusePhase> = MutableStateFlow(PopopxMeshFusePhase.OFF)

  /** The advertised display name, as the hall and the settings screen see it; null means "never chosen". */
  val nickname: MutableStateFlow<String?> = MutableStateFlow(nicknameStore.read())

  /** Straight from disk, without waiting on a transition: the settings row and this cannot disagree. */
  fun persistedIsEnabled(): Boolean =
    runCatching { defaults.getBoolean(MESH_ENABLED_KEY, false) }.getOrDefault(false)

  /**
   * The seam the app has no other place for: iOS calls `restoreOnLaunch()` from its launch path, and here the
   * Cabin page is the first screen that can. Re-entering a page that is already on leaves the radio alone, so
   * this cannot tear down a running mesh; a fuse that is off stops everything rather than doing nothing, which
   * is what makes "off" mean off after a crash that left the radio on.
   */
  suspend fun restore() = transition.withLock {
    val enabled = persistedIsEnabled()
    isEnabled.value = enabled
    if (!enabled) {
      stopEverything()
      return@withLock
    }
    syncAnonymousBlindRelayOnMeshEnable()
    if (phase.value == PopopxMeshFusePhase.ON) return@withLock
    startEverything()
  }

  suspend fun setEnabled(enabled: Boolean) = transition.withLock {
    defaults.putBoolean(MESH_ENABLED_KEY, enabled)
    isEnabled.value = enabled
    if (enabled) {
      syncAnonymousBlindRelayOnMeshEnable()
      if (phase.value == PopopxMeshFusePhase.ON) return@withLock
      startEverything()
    } else {
      stopEverything()
    }
  }

  /**
   * The UI's one way on. [setEnabled] is the persistence contract; this is the human story around it: the
   * user has just granted whatever the radio was missing, so the mounted engine must re-read the radio —
   * a transport that answered `UNAUTHORIZED` only looks at permissions in `start`, and a fuse that was
   * already switched on behind that denial would otherwise stay deaf with the switch reading `on`.
   * Restarting when mounted covers both "never started" and "running blind"; nothing here throws, so a
   * refusal further down cannot block the switch itself.
   */
  suspend fun enableRequested() = transition.withLock {
    defaults.putBoolean(MESH_ENABLED_KEY, true)
    isEnabled.value = true
    syncAnonymousBlindRelayOnMeshEnable()
    if (mounted == null) startEverything() else restartEverything()
  }

  private fun syncAnonymousBlindRelayOnMeshEnable() {
    runCatching { PopopxMeshAdvancedSettings(defaults).enableAnonymousBlindRelayForMesh() }
  }

  /**
   * Stores the nickname and re-applies it to the mesh. The engine reads its advertised name only in `start`, so
   * changing it while the fuse is open restarts the mesh; sessions re-handshake on the next send, which is cheap
   * next to the alternative of a name the user typed that nothing ever shows (`PopopxMeshKillSwitch.setNickname`).
   *
   * Saving the name the profile already carries is not an override. Both screens pre-fill their field with
   * the followed name, so a user who taps Save without editing it means "yes, that one" — freezing the old
   * spelling there would silently stop the follow they never opted out of.
   */
  suspend fun setNickname(raw: String) = transition.withLock {
    val clamped = PopopxMeshNicknameStore.clamped(raw)
    if (clamped != null && clamped == PopopxMeshNicknameStore.clamped(profileName())) {
      nicknameStore.clear()
    } else {
      nicknameStore.write(raw)
    }
    nickname.value = nicknameStore.read()
    if (!persistedIsEnabled()) return@withLock
    restartEverything()
  }

  suspend fun clearNickname() = transition.withLock {
    nicknameStore.clear()
    nickname.value = null
    if (!persistedIsEnabled()) return@withLock
    restartEverything()
  }

  /** The name `engine.start` should advertise: the user's own choice first, the Messages profile second. */
  fun advertisedNickname(): String? = nickname.value ?: PopopxMeshNicknameStore.clamped(profileName())

  /**
   * Live follow: while the user has never saved a Cabin name, the advertised name tracks the Messages
   * profile in real time. Cheap no-op once an override exists, while the fuse is off, or when the name did
   * not actually change; a real change restarts the engine, because the announced name is read in `start`
   * only. Called from the Cabin screens whenever the profile's display name changes.
   */
  suspend fun followProfileName() = transition.withLock {
    if (nickname.value != null) return@withLock
    if (!persistedIsEnabled() || mounted == null) return@withLock
    val target = PopopxMeshNicknameStore.clamped(profileName())
    if (target == appliedNickname) return@withLock
    restartEverything()
  }

  /** The engine the fuse mounted, or null while the mesh is off. The UI reads peers through this. */
  fun engine(): PopopxMeshEngine? = mounted

  private suspend fun startEverything() {
    val engine = mounted ?: makeEngine().also { mounted = it }
    val mine = ++generation
    phase.value = PopopxMeshFusePhase.STARTING
    val name = advertisedNickname()
    engine.start(name)
    appliedNickname = name
    // A newer transition owns the answer now; reporting `on` for a start it has abandoned would be a lie
    // the UI cannot tell apart from the truth.
    if (mine != generation) return
    phase.value = PopopxMeshFusePhase.ON
  }

  /**
   * The nickname's landing point (`PopopxMeshKillSwitch.restart()`): the engine reads its advertised name only
   * in `start`, so a changed name needs a stop/start cycle on the *same* engine — sessions re-handshake on the
   * next send, and the radio instance the fuse already owns is not replaced by a second one.
   */
  private suspend fun restartEverything() {
    val engine = mounted ?: return
    val mine = ++generation
    phase.value = PopopxMeshFusePhase.STARTING
    engine.stop()
    val name = advertisedNickname()
    engine.start(name)
    appliedNickname = name
    if (mine != generation) return
    phase.value = PopopxMeshFusePhase.ON
  }

  private suspend fun stopEverything() {
    val engine = mounted
    mounted = null
    if (engine == null && phase.value == PopopxMeshFusePhase.OFF) return
    val mine = ++generation
    phase.value = PopopxMeshFusePhase.STOPPING
    engine?.setReverseBridgeListener(null)
    engine?.stop()
    if (mine != generation) return
    phase.value = PopopxMeshFusePhase.OFF
  }

  companion object {
    /** `PopopxMeshKillSwitch.enabledDefaultsKey` — the one persisted key of the whole feature. */
    const val MESH_ENABLED_KEY: String = PopopxMeshSecretStore.MESH_ENABLED_KEY

    val shared: PopopxMeshKillSwitch = PopopxMeshKillSwitch()
  }
}
