package chat.popopx.desktop.pairing

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.Profile
import chat.popopx.common.model.ServerOperator
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.chatModel
import chat.popopx.common.views.mkValidName
import chat.popopx.common.views.onboarding.OnboardingStage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Post-handshake sync progress and silent onboarding for a phone-authorized desktop.
 *
 * Stages mirror the phone-side sync plan: 25% once the PPX-LINK handshake completes (the E2EE
 * data path is the pairing token itself), 50% when the phone's PROFILE_SNAPSHOT frame lands, 85%
 * when the first directory frame (roster/message/history) lands, 100% when the gate finishes.
 * The view advances stages with timed caps as well, so an older phone that pushes nothing still
 * completes — identity then inherits phoneName and later frames hot-update it.
 *
 * [completeLinkSilently] reproduces every side effect of the old desktop wizard (random DB
 * passphrase opt-in, profile creation, conditions acceptance, operator enablement, chat start)
 * without showing a single form: the phone already authorized this Mac, so a second wizard would
 * be re-asking a question the user answered on the phone.
 */
object DesktopLinkSync {
  enum class Stage(val percent: Int) {
    Idle(0),
    Tunnel(25),
    Profile(50),
    Directory(85),
    Done(100),
  }

  data class PhoneProfileSnapshot(
    val displayName: String,
    val fullName: String = "",
    val shortDescr: String? = null,
    val image: String? = null,
  ) {
    companion object {
      fun fromPayload(payload: Map<String, String>): PhoneProfileSnapshot? {
        val name = payload["displayName"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return PhoneProfileSnapshot(
          displayName = name,
          fullName = payload["fullName"]?.trim().orEmpty(),
          shortDescr = payload["shortDescr"]?.trim()?.takeIf { it.isNotEmpty() },
          image = payload["image"]?.trim()?.takeIf { it.isNotEmpty() },
        )
      }
    }
  }

  enum class Source { Snapshot, PhoneName, Fallback }

  data class CompletionPlan(
    val displayName: String,
    val fullName: String,
    val shortDescr: String?,
    val image: String?,
    val source: Source,
    // A scan link always lands in the main UI; no wizard stage is ever a valid target.
    val targetStage: OnboardingStage = OnboardingStage.OnboardingComplete,
  )

  /** Matches [DesktopLinkRecord.displayName]'s fallback so the gate and the profile agree. */
  const val FALLBACK_DISPLAY_NAME = "Primary phone"

  private const val MAX_HELD_FRAMES = 512

  var stage by mutableStateOf(Stage.Idle)
    private set
  var snapshot by mutableStateOf<PhoneProfileSnapshot?>(null)
    private set
  var phoneName by mutableStateOf("")
    private set

  fun begin(name: String) {
    phoneName = name
    snapshot = null
    stage = Stage.Tunnel
    // A fresh handshake starts locked: roster and chat-plane frames wait for the devices-QR session.
    lockSessionSync()
  }

  fun advanceTo(target: Stage) {
    if (target.ordinal > stage.ordinal) stage = target
  }

  fun noteEnvelope(kind: PopopxDeviceSync.Kind) {
    when (kind) {
      PopopxDeviceSync.Kind.PROFILE_SNAPSHOT -> advanceTo(Stage.Profile)
      PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT,
      PopopxDeviceSync.Kind.GROUPS_SNAPSHOT,
      PopopxDeviceSync.Kind.CHANNELS_SNAPSHOT,
      PopopxDeviceSync.Kind.SERVICE_ACCOUNTS_SNAPSHOT,
      PopopxDeviceSync.Kind.MESSAGE,
      PopopxDeviceSync.Kind.READ_RECEIPT,
      PopopxDeviceSync.Kind.RECALL,
      PopopxDeviceSync.Kind.HISTORY_SNAPSHOT,
      -> advanceTo(Stage.Directory)
      PopopxDeviceSync.Kind.ENTITLEMENT_SNAPSHOT -> Unit
      PopopxDeviceSync.Kind.HEALTH_SNAPSHOT -> Unit
      PopopxDeviceSync.Kind.REVOKE -> Unit
    }
  }

  fun noteSnapshot(snap: PhoneProfileSnapshot) {
    snapshot = snap
    advanceTo(Stage.Profile)
  }

  fun finish() {
    stage = Stage.Done
  }

  fun reset() {
    stage = Stage.Idle
    snapshot = null
    phoneName = ""
    lockSessionSync()
  }

  // ------------------------------------------------------------------ phase-two sync gate

  /**
   * Phase-one scan = device binding only. Roster and chat-plane frames (contacts, groups,
   * channels, services, messages, receipts, recalls, history) arriving before the phone
   * authorizes a desktop session are held here (merged by `(kind, id)` like the roster store
   * itself); nothing reaches [PopopxLinkedRoster], the chat model or the journal's counters until
   * [PopopxDeviceSync.authorizeDeviceSession] releases them. The unlock event is the remote-control
   * session connecting — the phone scanned this Mac's Devices QR and used "Use from desktop".
   */
  var sessionSyncReady by mutableStateOf(false)
    private set
  var heldFrameCount by mutableStateOf(0)
    private set
  private val heldFrames = LinkedHashMap<Pair<PopopxDeviceSync.Kind, String>, PopopxDeviceSync.Envelope>()

  internal fun holdFrame(envelope: PopopxDeviceSync.Envelope) {
    val key = envelope.kind to envelope.id
    heldFrames.remove(key)
    heldFrames[key] = envelope
    while (heldFrames.size > MAX_HELD_FRAMES) heldFrames.remove(heldFrames.keys.first())
    heldFrameCount = heldFrames.size
  }

  /** Flips the gate live and hands back everything held; the caller replays the frames. */
  internal fun authorizeSession(): List<PopopxDeviceSync.Envelope> {
    sessionSyncReady = true
    val held = heldFrames.values.toList()
    heldFrames.clear()
    heldFrameCount = 0
    return held
  }

  /** A fresh handshake, a sign-out or an unlink all mean: hold everything again. */
  internal fun lockSessionSync() {
    sessionSyncReady = false
    heldFrames.clear()
    heldFrameCount = 0
  }

  // CR.RemoteHostConnected (PopopxAPI) raises currentRemoteHost for both a new device's QR and a
  // known host's reconnect; the app's Recomposer dispatches the apply notifications snapshotFlow
  // waits for, so no composition is needed here.
  private val sessionObserverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  @Volatile private var sessionObserverStarted = false

  fun installSessionObserver() {
    if (sessionObserverStarted) return
    sessionObserverStarted = true
    sessionObserverScope.launch {
      snapshotFlow { chatModel.currentRemoteHost.value?.remoteHostId }
        .distinctUntilChanged()
        .collect { rhId -> if (rhId != null) PopopxDeviceSync.authorizeDeviceSession() }
    }
  }

  /**
   * The identity the Mac will sign in as. A full snapshot wins over the link datagram's
   * phoneName; both fall back to the record's own placeholder so a bare/test channel still
   * initializes silently.
   */
  fun planLinkCompletion(phoneName: String, snapshot: PhoneProfileSnapshot?): CompletionPlan {
    val fromSnapshot = snapshot?.displayName?.trim()?.takeIf { it.isNotEmpty() }
    val phone = phoneName.trim()
    return when {
      fromSnapshot != null -> CompletionPlan(
        displayName = fromSnapshot,
        fullName = snapshot.fullName.trim(),
        shortDescr = snapshot.shortDescr,
        image = snapshot.image,
        source = Source.Snapshot,
      )
      phone.isNotEmpty() -> CompletionPlan(
        displayName = phone,
        fullName = "",
        shortDescr = null,
        image = null,
        source = Source.PhoneName,
      )
      else -> CompletionPlan(
        displayName = FALLBACK_DISPLAY_NAME,
        fullName = "",
        shortDescr = null,
        image = null,
        source = Source.Fallback,
      )
    }
  }

  /**
   * Same selection the wizard applies on Accept: only the desk's enabled operators stay on, and
   * the first enabled one gains every missing SMP/XFTP role so chat can actually connect.
   */
  fun planEnabledOperators(operators: List<ServerOperator>, selected: Set<Long>): List<ServerOperator>? {
    if (operators.isEmpty()) return null
    val ops = operators.map { it.copy(enabled = selected.contains(it.operatorId)) }
    val first = ops.indexOfFirst { it.enabled }
    if (first == -1) return null
    val haveSmpStorage = ops.any { it.enabled && it.smpRoles.storage }
    val haveSmpProxy = ops.any { it.enabled && it.smpRoles.proxy }
    val haveXftpStorage = ops.any { it.enabled && it.xftpRoles.storage }
    val haveXftpProxy = ops.any { it.enabled && it.xftpRoles.proxy }
    if (haveSmpStorage && haveSmpProxy && haveXftpStorage && haveXftpProxy) return ops
    var op = ops[first]
    if (!haveSmpStorage) op = op.copy(smpRoles = op.smpRoles.copy(storage = true))
    if (!haveSmpProxy) op = op.copy(smpRoles = op.smpRoles.copy(proxy = true))
    if (!haveXftpStorage) op = op.copy(xftpRoles = op.xftpRoles.copy(storage = true))
    if (!haveXftpProxy) op = op.copy(xftpRoles = op.xftpRoles.copy(proxy = true))
    return ops.toMutableList().also { it[first] = op }
  }

  // The timeline effect and the gate's Enter button can both fire; only one completion may run.
  private val completing = AtomicBoolean(false)

  /**
   * Headless equivalent of the wizard after a phone authorization. Never routes to a wizard
   * stage: on success the stage is OnboardingComplete before this returns.
   */
  suspend fun completeLinkSilently(phoneName: String): Boolean {
    if (!completing.compareAndSet(false, true)) return true
    try {
      return withContext(Dispatchers.IO) {
        val plan = planLinkCompletion(phoneName, snapshot)
        // The core validates display names (no parentheses, punctuation runs or emoji) and the
        // phone's own name is free-form, so run the wizard's sanitizer before creating the user;
        // a name that sanitizes to nothing falls back to the record's placeholder.
        val displayName = runCatching { mkValidName(plan.displayName) }.getOrDefault(plan.displayName)
          .takeIf { it.isNotBlank() } ?: FALLBACK_DISPLAY_NAME
        val controller = chatModel.controller
        // The wizard's passphrase step resolves to its own "Use random passphrase" choice: a
        // phone-authorized Mac has no second secret to set.
        chatModel.desktopOnboardingRandomPassword.value = true
        val existing = ChatModel.currentUser.value
        if (existing == null) {
          val profile = Profile(displayName, plan.fullName, plan.shortDescr, null, image = plan.image)
          val user = runCatching { controller.apiCreateActiveUser(null, profile) }.getOrNull()
          if (user == null) {
            Log.e(TAG, "link onboarding: profile creation failed, staying on the gate")
            return@withContext false
          }
          // startChat must see the user as the active one (same order as the wizard's finishing step).
          ChatModel.currentUser.value = user
          ChatModel.localUserCreated.value = true
          controller.appPrefs.privacyShowEncryption.set(false)
          acceptConditionsHeadlessly()
          runCatching { controller.startChat(user) }
            .onFailure { Log.e(TAG, "link onboarding startChat: ${it.message}") }
          controller.switchUIRemoteHost(null)
        } else {
          snapshot?.let { applySnapshotToCurrentUser(it) }
          // Sign-out stops the session but keeps the local profile: the next authorization must
          // restart chat for that retained user, not only refresh its snapshot.
          if (chatModel.chatRunning.value != true) {
            val active = ChatModel.currentUser.value ?: existing
            runCatching { controller.startChat(active) }
              .onFailure { Log.e(TAG, "link onboarding startChat: ${it.message}") }
          }
        }
        controller.appPrefs.onboardingStage.set(OnboardingStage.OnboardingComplete)
        Log.d(TAG, "link onboarding: silent completion via ${plan.source} as ${plan.displayName}")
        true
      }
    } finally {
      completing.set(false)
    }
  }

  /** Hot-update of the signed-in profile from a later PROFILE_SNAPSHOT frame. */
  suspend fun applySnapshotToCurrentUser(snap: PhoneProfileSnapshot): Boolean = withContext(Dispatchers.IO) {
    val user = ChatModel.currentUser.value ?: return@withContext false
    val current = user.profile.toProfile()
    // Same sanitizer as the wizard: a profile update carrying a core-invalid name would be
    // rejected by apiUpdateProfile and leave the roster out of sync with the phone.
    val safeName = runCatching { mkValidName(snap.displayName) }.getOrDefault(snap.displayName).trim()
    val merged = current.copy(
      displayName = safeName.ifEmpty { current.displayName },
      fullName = snap.fullName.trim().ifEmpty { current.fullName },
      shortDescr = snap.shortDescr ?: current.shortDescr,
      image = snap.image ?: current.image,
    )
    if (merged == current) return@withContext true
    val updated = runCatching { chatModel.controller.apiUpdateProfile(user.remoteHostId, merged) }.getOrNull()
    chatModel.updateCurrentUser(user.remoteHostId, updated?.first ?: merged)
    Log.d(TAG, "link onboarding: profile hot-updated to ${merged.displayName}")
    true
  }

  private suspend fun acceptConditionsHeadlessly() {
    val detail = chatModel.conditions.value
    val conditionsId = detail.currentConditions.conditionsId
    if (conditionsId <= 0 || detail.serverOperators.isEmpty()) return
    val enabledIds = detail.serverOperators.filter { it.enabled }.map { it.operatorId }.toSet()
    val selected = enabledIds.ifEmpty { detail.serverOperators.map { it.operatorId }.toSet() }
    val accepted = runCatching { chatModel.controller.acceptConditions(null, conditionsId, selected.toList()) }
      .getOrNull() ?: return
    chatModel.conditions.value = accepted
    val ops = planEnabledOperators(accepted.serverOperators, selected) ?: return
    runCatching { chatModel.controller.setServerOperators(null, ops) }
      .getOrNull()?.let { chatModel.conditions.value = it }
  }
}
