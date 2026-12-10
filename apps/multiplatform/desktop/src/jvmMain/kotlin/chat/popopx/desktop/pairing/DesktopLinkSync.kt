package chat.popopx.desktop.pairing

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import chat.popopx.common.model.ChatController
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.Profile
import chat.popopx.common.model.ServerOperator
import chat.popopx.common.model.User
import chat.popopx.common.platform.Log
import chat.popopx.common.platform.TAG
import chat.popopx.common.platform.chatModel
import chat.popopx.common.views.helpers.DBMigrationResult
import chat.popopx.common.views.mkValidName
import chat.popopx.common.views.onboarding.OnboardingStage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.util.Base64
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
      /** A profile avatar, not a photo: anything above this decoded size is dropped rather than stored. */
      const val MAX_AVATAR_BYTES = 1_048_576

      fun fromPayload(payload: Map<String, String>): PhoneProfileSnapshot? {
        val name = payload["displayName"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val rawImage = (payload["image"] ?: payload["avatar"])?.trim()?.takeIf { it.isNotEmpty() }
        val expectedHash = (payload["imageHash"] ?: payload["avatarHash"])?.trim()?.takeIf { it.isNotEmpty() }
        return PhoneProfileSnapshot(
          displayName = name,
          fullName = payload["fullName"]?.trim().orEmpty(),
          shortDescr = (payload["shortDescr"] ?: payload["bio"])?.trim()?.takeIf { it.isNotEmpty() },
          image = rawImage?.let { sanitizeAvatar(it, expectedHash) },
        )
      }

      /**
       * The avatar half of the snapshot, hardened: a `data:` URI preamble is stripped (the profile
       * field carries raw base64), the body must decode, the decoded image is bounded, and when the
       * frame names a SHA-256 it must match. A mismatched or unreadable avatar drops the IMAGE only —
       * the name and bio still land, because a broken picture must not block the identity frame.
       */
      internal fun sanitizeAvatar(raw: String, expectedHash: String? = null): String? {
        val body = raw.substringAfter(',', raw).filterNot { it == '\n' || it == '\r' || it == ' ' }.trim()
        if (body.isEmpty()) return null
        val padded = body + "=".repeat((4 - body.length % 4) % 4)
        val decoded = runCatching { Base64.getDecoder().decode(padded) }
          .recoverCatching { Base64.getUrlDecoder().decode(padded) }
          .getOrNull() ?: return null
        if (decoded.isEmpty() || decoded.size > MAX_AVATAR_BYTES) return null
        if (expectedHash != null) {
          val digest = MessageDigest.getInstance("SHA-256").digest(decoded)
          val actual = digest.joinToString("") { b -> "%02x".format(b) }
          if (!actual.equals(expectedHash, ignoreCase = true)) return null
        }
        return body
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

  /** Step two waits this long for the core store to open before failing a click (row stays retryable). */
  private const val STORE_READY_TIMEOUT_MS = 30_000L
  private const val STORE_READY_POLL_MS = 100L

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
    // A fresh handshake starts locked: roster and chat-plane frames wait for the devices-QR session,
    // and any account picked for a previous link no longer applies.
    lockSessionSync()
    PopopxDesktopGateFlow.reset()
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
      PopopxDeviceSync.Kind.GIFT_CARDS_SNAPSHOT -> Unit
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
    PopopxDesktopGateFlow.reset()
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

  // Listener packets hold frames on Default workers while the session observer drains the map
  // from another one: an unsynchronized LinkedHashMap let a drain read a half-published entry
  // (a null value on arm64) and the NPE killed the gate-completion coroutine for good (field
  // crash 2026-12-10 13:27). Every touch of the map and of sessionSyncReady shares this lock.
  private val heldLock = Any()

  /**
   * Holds a gated frame unless the session is already authorized, atomically with the drain.
   * `true` means held; `false` means the caller must apply the frame on the live path — the
   * old check-then-hold let a frame slip into the map right after a drain, where it would sit
   * unreplayed forever.
   */
  internal fun holdFrame(envelope: PopopxDeviceSync.Envelope): Boolean = synchronized(heldLock) {
    if (sessionSyncReady) return false
    val key = envelope.kind to envelope.id
    heldFrames.remove(key)
    heldFrames[key] = envelope
    while (heldFrames.size > MAX_HELD_FRAMES) heldFrames.remove(heldFrames.keys.first())
    heldFrameCount = heldFrames.size
    true
  }

  /** Flips the gate live and hands back everything held; the caller replays the frames. */
  internal fun authorizeSession(): List<PopopxDeviceSync.Envelope> = synchronized(heldLock) {
    sessionSyncReady = true
    val held = heldFrames.values.toList()
    heldFrames.clear()
    heldFrameCount = 0
    held
  }

  /** A fresh handshake, a sign-out or an unlink all mean: hold everything again. */
  internal fun lockSessionSync() = synchronized(heldLock) {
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
        .collect { rhId ->
          if (rhId != null) {
            // One failed replay must not kill the observer: the latch above never re-arms it,
            // and the gate would stay stuck at the device step until a relaunch (field crash:
            // a torn read in the held map threw here exactly when the phone confirmed,
            // 2026-12-10 13:27). The completion still runs — the record is already marked
            // confirmed, and the gated data plane re-applies live frames after the flip.
            try {
              PopopxDeviceSync.authorizeDeviceSession()
            } catch (e: CancellationException) {
              throw e
            } catch (e: Throwable) {
              Log.e(TAG, "device sync replay failed: ${e.message}")
            }
            try {
              // While the gate is up, the phone's session is also what completes onboarding; in the
              // workbench this is a no-op (the stage is already complete).
              finishGateOnboarding()
              // The gate is done: the first-step handshake socket has no phone to answer anymore.
              PopopxLinkDeviceHost.stop()
            } catch (e: CancellationException) {
              throw e
            } catch (e: Throwable) {
              Log.e(TAG, "gate completion failed: ${e.message}")
            }
          }
        }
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

  /**
   * Step two of the gate: the account list the selector shows. `null` means the store is still
   * opening — an uninitialized core ([ChatController.hasChatCtrl] sentinel, or init in progress)
   * looks nothing like an empty account list, and the selector must keep polling instead of
   * concluding there is nothing to pick. A settled store that is not OK renders as an empty list,
   * so the new-account row stays reachable and the failed attempt surfaces as retryable red text.
   */
  suspend fun listGateUsers(): List<User>? = withContext(Dispatchers.IO) {
    if (chatModel.ctrlInitInProgress.value || chatModel.chatDbStatus.value == null) return@withContext null
    if (!storeReadyNow()) return@withContext emptyList()
    runCatching { chatModel.controller.listUsers(null).map { it.user } }
      .onFailure { Log.e(TAG, "gate user list: ${it.message}") }
      .getOrDefault(emptyList())
  }

  /**
   * The core is not usable for account work until [initChatController] has opened the database:
   * the command channel is a sentinel before that, and [ChatModel.chatDbStatus] stays null (or an
   * error) while opening. Row clicks landing in that window used to fail into the generic red text
   * with no distinction from a broken store — the field's "empty step two deadlock".
   */
  private fun storeReadyNow(): Boolean =
    ChatController.hasChatCtrl() &&
      !chatModel.ctrlInitInProgress.value &&
      chatModel.chatDbStatus.value == DBMigrationResult.OK

  /** Waits (bounded) for the store to open; false means the caller must stay retryable. */
  suspend fun awaitStoreReady(timeoutMs: Long = STORE_READY_TIMEOUT_MS): Boolean {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (!storeReadyNow()) {
      if (System.currentTimeMillis() >= deadline) {
        Log.d(TAG, "gate: store not ready after ${timeoutMs}ms (status=${chatModel.chatDbStatus.value})")
        return false
      }
      delay(STORE_READY_POLL_MS)
    }
    return true
  }

  /**
   * Step two: activate the picked account and start its session behind the gate. No onboarding
   * stage is written beyond [keepGateAuthoritative]'s re-assertion, so the phone's step-three
   * session is what completes the flow.
   */
  suspend fun activateGateUser(user: User): Boolean = withContext(Dispatchers.IO) {
    if (!awaitStoreReady()) return@withContext false
    runCatching {
      chatModel.desktopOnboardingRandomPassword.value = true
      if (!user.activeUser) chatModel.controller.changeActiveUser_(null, user.userId, null)
      val active = ChatModel.currentUser.value ?: return@runCatching false
      acceptConditionsHeadlessly()
      if (chatModel.chatRunning.value != true) {
        runCatching { chatModel.controller.startChat(active) }
          .onFailure { Log.e(TAG, "gate user startChat: ${it.message}") }
      }
      keepGateAuthoritative()
      true
    }.onFailure { Log.e(TAG, "gate user switch: ${it.message}") }.getOrDefault(false)
  }

  /** Step two, "new account" row: create the local profile the phone's snapshot will fill in. */
  suspend fun createGateUser(): User? = withContext(Dispatchers.IO) {
    if (!awaitStoreReady()) return@withContext null
    runCatching {
      val plan = planLinkCompletion(DesktopPairingStore.record?.phoneName ?: "", null)
      val displayName = runCatching { mkValidName(plan.displayName) }.getOrDefault(plan.displayName)
        .takeIf { it.isNotBlank() } ?: FALLBACK_DISPLAY_NAME
      chatModel.desktopOnboardingRandomPassword.value = true
      val profile = Profile(displayName, plan.fullName, plan.shortDescr, null, image = plan.image)
      val user = chatModel.controller.apiCreateActiveUser(null, profile) ?: return@runCatching null
      ChatModel.currentUser.value = user
      ChatModel.localUserCreated.value = true
      chatModel.controller.appPrefs.privacyShowEncryption.set(false)
      acceptConditionsHeadlessly()
      runCatching { chatModel.controller.startChat(user) }
        .onFailure { Log.e(TAG, "gate user startChat: ${it.message}") }
      chatModel.controller.switchUIRemoteHost(null)
      keepGateAuthoritative()
      user
    }.onFailure { Log.e(TAG, "gate user create: ${it.message}") }.getOrNull()
  }

  /**
   * Step three liveness: the devices QR needs a running chat, and a failed `startChat` used to
   * leave the step on a spinner forever. Called in a bounded poll by the connect step; a no-op
   * once the core is running.
   */
  suspend fun ensureGateChatRunning(): Boolean = withContext(Dispatchers.IO) {
    if (chatModel.chatRunning.value == true) return@withContext true
    if (!awaitStoreReady()) return@withContext false
    val active = ChatModel.currentUser.value ?: PopopxDesktopGateFlow.selectedUser ?: return@withContext false
    runCatching { chatModel.controller.startChat(active) }
      .onFailure { Log.e(TAG, "gate chat retry: ${it.message}") }
    keepGateAuthoritative()
    chatModel.chatRunning.value == true
  }

  /**
   * `startChat` finishing writes [OnboardingStage.OnboardingComplete]. While the link record is
   * still unconfirmed the gate must stay the authority — the phone's session connect completes
   * onboarding — otherwise step two would fall through to the workbench behind a blocking overlay.
   */
  private fun keepGateAuthoritative() {
    val record = DesktopPairingStore.record ?: return
    if (record.simulated || record.sessionConfirmed) return
    chatModel.controller.appPrefs.onboardingStage.set(OnboardingStage.LinkAMobile)
  }

  /**
   * Step three completion: the phone's "Use from desktop" session connected and
   * [PopopxDeviceSync.authorizeDeviceSession] confirmed the record. Runs the wizard-equivalent
   * completion (including the profile-snapshot hot-update) and releases the gate.
   */
  suspend fun finishGateOnboarding(): Boolean = withContext(Dispatchers.IO) {
    val record = DesktopPairingStore.record ?: return@withContext false
    if (!record.simulated && !record.sessionConfirmed) return@withContext false
    if (chatModel.controller.appPrefs.onboardingStage.get() == OnboardingStage.OnboardingComplete) return@withContext true
    val done = completeLinkSilently(record.phoneName)
    if (done) Log.d(TAG, "gate: phone session confirmed; entering the workbench")
    done
  }

  /** Hot-update of the signed-in profile from a later PROFILE_SNAPSHOT frame. */
  suspend fun applySnapshotToCurrentUser(snap: PhoneProfileSnapshot): Boolean = withContext(Dispatchers.IO) {    val user = ChatModel.currentUser.value ?: return@withContext false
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
