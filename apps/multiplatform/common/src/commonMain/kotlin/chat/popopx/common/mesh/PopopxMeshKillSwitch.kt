package chat.popopx.common.mesh

import chat.popopx.common.model.ChatModel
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
 * - a transition superseded mid-flight does not overwrite the newer answer (`generation`, `:361-374`);
 * - off means off: every component is stopped even when turning off from a state that was never started
 *   (`restoreOnLaunch`, `:305-306`).
 */
class PopopxMeshKillSwitch(
  private val defaults: Settings = settings,
  private val nicknameStore: PopopxMeshNicknameStore = PopopxMeshNicknameStore(defaults),
  private val makeEngine: () -> PopopxMeshEngine = { PopopxMeshEngine() },
  /**
   * The signed-in account's name for the fallback nickname (the plaza used to show a hard-coded
   * "mesh user" here). A test replaces it to simulate a PROFILE_SNAPSHOT landing or an account switch.
   */
  private val profileName: () -> String? = {
    ChatModel.currentUser.value?.profile?.let { p -> p.displayName.ifBlank { p.fullName } }
  },
) {
  /** iOS serialises this on `@MainActor`; one mutex is the same guarantee without forcing the caller onto a thread. */
  private val transition = Mutex()
  private var mounted: PopopxMeshEngine? = null
  private var generation = 0

  /** What the running engine was started with — the value a profile change has to beat to restart it. */
  internal var startedNickname: String? = null
    private set

  val isEnabled: MutableStateFlow<Boolean> = MutableStateFlow(persistedIsEnabled())
  val phase: MutableStateFlow<PopopxMeshFusePhase> = MutableStateFlow(PopopxMeshFusePhase.OFF)

  /** The advertised display name, as the hall and the settings screen see it; null means "never chosen". */
  val nickname: MutableStateFlow<String?> = MutableStateFlow(nicknameStore.read())

  /** What the next announce will carry: an explicit nickname, else the signed-in user's name, else the wire default. */
  fun effectiveNickname(): String = PopopxMeshNicknameStore.effective(nickname.value, profileName())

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
    if (phase.value == PopopxMeshFusePhase.ON) return@withLock
    startEverything()
  }

  suspend fun setEnabled(enabled: Boolean) = transition.withLock {
    defaults.putBoolean(MESH_ENABLED_KEY, enabled)
    isEnabled.value = enabled
    if (enabled) {
      if (phase.value == PopopxMeshFusePhase.ON) return@withLock
      startEverything()
    } else {
      stopEverything()
    }
  }

  /**
   * Stores the nickname and re-applies it to the mesh. The engine reads its advertised name only in `start`, so
   * changing it while the fuse is open restarts the mesh; sessions re-handshake on the next send, which is cheap
   * next to the alternative of a name the user typed that nothing ever shows (`PopopxMeshKillSwitch.setNickname`).
   */
  suspend fun setNickname(raw: String) = transition.withLock {
    nicknameStore.write(raw)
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

  /**
   * Re-resolves the advertised name after the signed-in account or its synced profile changed
   * (`PROFILE_SNAPSHOT`, `changeActiveUser_`). The engine reads its name once, in `start`, so only a
   * running mesh whose effective name actually changed restart-and-reannounces; an unchanged name or a
   * closed fuse is left alone.
   */
  suspend fun syncProfileName() = transition.withLock {
    if (!persistedIsEnabled()) return@withLock
    if (phase.value != PopopxMeshFusePhase.ON) return@withLock
    if (effectiveNickname() == startedNickname) return@withLock
    restartEverything()
  }

  /** The engine the fuse mounted, or null while the mesh is off. The UI reads peers through this. */
  fun engine(): PopopxMeshEngine? = mounted

  private suspend fun startEverything() {
    val engine = mounted ?: makeEngine().also { mounted = it }
    val mine = ++generation
    phase.value = PopopxMeshFusePhase.STARTING
    val advertised = effectiveNickname()
    engine.start(advertised)
    startedNickname = advertised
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
    val advertised = effectiveNickname()
    engine.stop()
    engine.start(advertised)
    startedNickname = advertised
    if (mine != generation) return
    phase.value = PopopxMeshFusePhase.ON
  }

  private suspend fun stopEverything() {
    val engine = mounted
    mounted = null
    startedNickname = null
    if (engine == null && phase.value == PopopxMeshFusePhase.OFF) return
    val mine = ++generation
    phase.value = PopopxMeshFusePhase.STOPPING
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
