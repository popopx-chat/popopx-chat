package chat.popopx.desktop.pairing

import chat.popopx.common.views.helpers.desktopLayoutTightening
import chat.popopx.common.views.onboarding.OnboardingStage
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

// The two-phase sync boundary: the initial scan gate only binds this Mac to the phone — roster and
// chat-plane frames arriving before the phone's devices-QR session ("Use from desktop") are held,
// not imported. The release event is the remote-control session connecting (CR.RemoteHostConnected
// raises chatModel.currentRemoteHost; DesktopLinkSync watches it). Sign-out and unlink re-lock the
// gate so the next scan also starts unsynced. These tests drive the real apply() path with the
// pairing record, roster store and journal redirected to scratch files.

class DesktopPhaseTwoSyncTest {
  private val scratch: File = Files.createTempDirectory("popopx-phase-two").toFile()
  private lateinit var previousStore: PopopxLinkedRosterStore

  private fun link() = DesktopLinkRecord(
    deviceId = "dev-test",
    phoneName = "Pixel",
    linkedAtMs = 0,
    simulated = false,
  )

  @BeforeTest
  fun setUp() {
    previousStore = PopopxLinkedRoster.store
    PopopxLinkedRoster.store = PopopxLinkedRosterStore(File(scratch, "roster.json"))
    DesktopSyncJournal.fileOverride = File(scratch, "sync.json")
    DesktopPairingStore.fileOverride = File(scratch, "link.json")
    DesktopPairingStore.replaceRecordForTest(link())
    DesktopLinkSync.reset()
  }

  @AfterTest
  fun tearDown() {
    DesktopLinkSync.reset()
    DesktopPairingStore.replaceRecordForTest(null)
    DesktopPairingStore.fileOverride = null
    DesktopSyncJournal.fileOverride = null
    PopopxLinkedRoster.store = previousStore
    scratch.deleteRecursively()
  }

  private fun rosterText(kind: PopopxDeviceSync.Kind, id: String, name: String): String =
    PopopxDeviceSync.encode(PopopxDeviceSync.Envelope(kind, id, mapOf("id" to id, "name" to name)))

  private fun chatText(kind: PopopxDeviceSync.Kind, id: String, payload: Map<String, String>): String =
    PopopxDeviceSync.encode(PopopxDeviceSync.Envelope(kind, id, payload))

  private fun message(chat: String, msg: String) = chatText(
    PopopxDeviceSync.Kind.MESSAGE, "m$msg",
    mapOf("chat" to chat, "msg" to msg, "ts" to "1000", "text" to "hello", "dir" to "rcv"),
  )

  private fun receipt(chat: String, msg: String) =
    chatText(PopopxDeviceSync.Kind.READ_RECEIPT, "r$msg", mapOf("chat" to chat, "msg" to msg))

  private fun recall(chat: String, msg: String) =
    chatText(PopopxDeviceSync.Kind.RECALL, "x$msg", mapOf("chat" to chat, "msg" to msg))

  private fun history() =
    chatText(PopopxDeviceSync.Kind.HISTORY_SNAPSHOT, "history-1", mapOf("alg" to "AES-GCM", "iv" to "AAAA", "data" to "AAAA"))

  @Test
  fun initialScanAuthorizationImportsZeroContacts() = runBlocking<Unit> {
    val rosterBefore = DesktopSyncJournal.rosterRows
    PopopxDeviceSync.apply(rosterText(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, "7", "Alice"))
    PopopxDeviceSync.apply(rosterText(PopopxDeviceSync.Kind.GROUPS_SNAPSHOT, "9", "Family"))
    // The phone re-pushes a contact with a new name: the held merge must still be one row.
    PopopxDeviceSync.apply(rosterText(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, "7", "Alice B."))

    assertEquals(0, PopopxLinkedRoster.rows.size, "the initial authorization imports no contacts")
    assertEquals(rosterBefore, DesktopSyncJournal.rosterRows, "the roster counters must not move either")
    assertFalse(DesktopLinkSync.sessionSyncReady, "the scan gate alone must not unlock roster import")
    assertEquals(2, DesktopLinkSync.heldFrameCount, "held frames merge by (kind, id)")
  }

  @Test
  fun initialScanAuthorizationHoldsChatPlaneFramesToo() = runBlocking<Unit> {
    val messagesBefore = DesktopSyncJournal.appliedMessages
    val receiptsBefore = DesktopSyncJournal.appliedReceipts
    val recallsBefore = DesktopSyncJournal.appliedRecalls
    val historyBefore = DesktopSyncJournal.historyMessages
    PopopxDeviceSync.apply(rosterText(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, "7", "Alice"))
    PopopxDeviceSync.apply(message("1001", "5001"))
    PopopxDeviceSync.apply(receipt("1001", "5001"))
    PopopxDeviceSync.apply(recall("1001", "5001"))
    PopopxDeviceSync.apply(history())

    assertEquals(0, PopopxLinkedRoster.rows.size)
    assertEquals(messagesBefore, DesktopSyncJournal.appliedMessages, "no message may be mirrored at phase one")
    assertEquals(receiptsBefore, DesktopSyncJournal.appliedReceipts, "no receipt may apply at phase one")
    assertEquals(recallsBefore, DesktopSyncJournal.appliedRecalls, "no recall may apply at phase one")
    assertEquals(historyBefore, DesktopSyncJournal.historyMessages, "history must not import at phase one")
    assertEquals(5, DesktopLinkSync.heldFrameCount, "roster and every chat-plane frame is held")
  }

  @Test
  fun devicesQrSessionReleasesEverythingHeld() = runBlocking<Unit> {
    val rosterBefore = DesktopSyncJournal.rosterRows
    PopopxDeviceSync.apply(rosterText(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, "7", "Alice"))
    PopopxDeviceSync.apply(rosterText(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, "8", "Bob"))

    // What the currentRemoteHost observer runs when the phone's "Use from desktop" session lands.
    PopopxDeviceSync.authorizeDeviceSession()

    assertTrue(DesktopLinkSync.sessionSyncReady)
    assertEquals(0, DesktopLinkSync.heldFrameCount)
    assertEquals(listOf("Alice", "Bob"), PopopxLinkedRoster.rows.map { it.name }.sorted())
    assertEquals(rosterBefore + 2, DesktopSyncJournal.rosterRows)

    // From here on the roster sync is live: a fresh frame imports immediately.
    PopopxDeviceSync.apply(rosterText(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, "9", "Carol"))
    assertEquals(3, PopopxLinkedRoster.rows.size)
  }

  @Test
  fun devicesQrSessionReplaysHeldChatPlaneFrames() = runBlocking<Unit> {
    PopopxDeviceSync.apply(message("1001", "5001"))
    PopopxDeviceSync.apply(receipt("1001", "5001"))
    PopopxDeviceSync.apply(recall("1001", "5001"))
    assertEquals(3, DesktopLinkSync.heldFrameCount)
    val envelopesAfterHold = DesktopSyncJournal.envelopes

    PopopxDeviceSync.authorizeDeviceSession()

    assertEquals(0, DesktopLinkSync.heldFrameCount)
    // Each held frame was replayed through the live path and journaled its own note; no chat with
    // id 1001 exists in this test model, so the dispatches fail per-frame instead of crashing.
    assertEquals(envelopesAfterHold + 3, DesktopSyncJournal.envelopes, "every held chat frame must be replayed")
    assertTrue(DesktopSyncJournal.lastNote.isNotEmpty())

    // Chat-plane frames landing after the unlock apply directly, no holding.
    PopopxDeviceSync.apply(message("1001", "5002"))
    assertEquals(0, DesktopLinkSync.heldFrameCount, "post-unlock frames must not be held")
    assertEquals(envelopesAfterHold + 4, DesktopSyncJournal.envelopes)
  }

  @Test
  fun identityAndLedgerFramesWaitForTheSessionThenReplay() = runBlocking<Unit> {
    // The step-two selector can create a local profile; the phone's PROFILE frame must not land
    // before the phone session does, or step one would carry data. Same for the ledger frames.
    PopopxDeviceSync.apply(chatText(PopopxDeviceSync.Kind.PROFILE_SNAPSHOT, "p1", mapOf("displayName" to "Phone", "fullName" to "")))
    PopopxDeviceSync.apply(chatText(PopopxDeviceSync.Kind.ENTITLEMENT_SNAPSHOT, "e1", mapOf("kind" to "badge")))
    PopopxDeviceSync.apply(chatText(PopopxDeviceSync.Kind.HEALTH_SNAPSHOT, "h1", mapOf("score" to "90")))
    assertEquals(3, DesktopLinkSync.heldFrameCount, "profile, entitlement and health wait for the session")

    val envelopesAfterHold = DesktopSyncJournal.envelopes
    PopopxDeviceSync.authorizeDeviceSession()
    assertEquals(0, DesktopLinkSync.heldFrameCount)
    assertEquals(envelopesAfterHold + 3, DesktopSyncJournal.envelopes, "every held identity frame must be replayed")

    PopopxDeviceSync.apply(chatText(PopopxDeviceSync.Kind.PROFILE_SNAPSHOT, "p2", mapOf("displayName" to "Later", "fullName" to "")))
    assertEquals(0, DesktopLinkSync.heldFrameCount, "post-unlock identity frames must not be held")
  }

  @Test
  fun revokeNeverWaitsForTheSession() = runBlocking<Unit> {
    val envelopesBefore = DesktopSyncJournal.envelopes
    PopopxDeviceSync.apply(chatText(PopopxDeviceSync.Kind.REVOKE, "rev-1", mapOf("token" to "test")))
    assertEquals(0, DesktopLinkSync.heldFrameCount, "a revocation is a security action and must never be held")
    assertEquals(envelopesBefore + 1, DesktopSyncJournal.envelopes, "REVOKE goes straight down the live path")
  }

  @Test
  fun signOutRelocksTheGateForTheNextLink() = runBlocking<Unit> {
    PopopxDeviceSync.apply(rosterText(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, "7", "Alice"))
    PopopxDeviceSync.authorizeDeviceSession()
    assertEquals(1, PopopxLinkedRoster.rows.size)

    // DesktopSignOut.signOut() ends with DesktopLinkSync.reset(); the next scan must hold again.
    // The real sign-out also drops the link record (DesktopPairingStore.clear), so re-install one
    // to exercise the gate itself rather than the not-linked rejection.
    DesktopLinkSync.reset()
    assertFalse(DesktopLinkSync.sessionSyncReady)
    DesktopPairingStore.replaceRecordForTest(link())
    PopopxDeviceSync.apply(rosterText(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, "8", "Bob"))
    PopopxDeviceSync.apply(message("1001", "5003"))
    assertEquals(1, PopopxLinkedRoster.rows.size, "phase one of the re-link imports nothing")
    assertEquals(2, DesktopLinkSync.heldFrameCount, "roster and chat frames are held again after sign-out")
  }

  @Test
  fun phaseTwoOverlayNeverReleasesTheGate() = runBlocking<Unit> {
    PopopxDeviceSync.apply(rosterText(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, "7", "Alice"))

    // Composing the overlay that shows the QR changes nothing: the frame stays held and the roster
    // stays untouched until the phone's "Use from desktop" session actually connects.
    assertFalse(DesktopLinkSync.sessionSyncReady, "showing the QR must not unlock sync")
    assertEquals(1, DesktopLinkSync.heldFrameCount)
    assertEquals(0, PopopxLinkedRoster.rows.size)

    PopopxDeviceSync.authorizeDeviceSession()
    assertTrue(DesktopLinkSync.sessionSyncReady)
    assertEquals(listOf("Alice"), PopopxLinkedRoster.rows.map { it.name })

    // The surface itself must stay a pure reader of the sync machinery.
    val code = codeOnly(source("chat/popopx/desktop/shell/PopopxDesktopWorkbench.kt"))
    val overlay = code.indexOf("private fun PhaseTwoScanOverlay()")
    val overlayEnd = code.indexOf("\n}", overlay)
    assertTrue(overlay > 0 && overlayEnd > overlay, "the overlay must exist in the workbench")
    val body = code.substring(overlay, overlayEnd)
    listOf("authorizeSession", "sessionSyncReady", "markSessionConfirmed").forEach {
      assertFalse(it in body, "the overlay must never touch the sync gate: $it")
    }
  }

  // ---------------------------------------------------------------- source tripwires

  private fun source(moduleRelative: String): String {
    val candidates = listOf(
      File("src/jvmMain/kotlin/$moduleRelative"),
      File("apps/multiplatform/desktop/src/jvmMain/kotlin/$moduleRelative"),
    )
    return candidates.firstOrNull { it.isFile }?.readText()
      ?: error("source not found from ${File("").absolutePath}: $moduleRelative")
  }

  private fun codeOnly(text: String): String =
    text.lines().filterNot { line ->
      val t = line.trimStart()
      t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
    }.joinToString("\n")

  private fun commonSource(moduleRelative: String): String {
    val candidates = listOf(
      File("../common/src/commonMain/kotlin/$moduleRelative"),
      File("apps/multiplatform/common/src/commonMain/kotlin/$moduleRelative"),
    )
    return candidates.firstOrNull { it.isFile }?.readText()
      ?: error("common source not found from ${File("").absolutePath}: $moduleRelative")
  }

  @Test
  fun linkCompletionNeverReleasesTheRosterGate() {
    val code = codeOnly(source("chat/popopx/desktop/pairing/DesktopLinkSync.kt"))
    val start = code.indexOf("suspend fun completeLinkSilently")
    val end = code.indexOf("suspend fun applySnapshotToCurrentUser", start)
    assertTrue(start > 0 && end > start, "completeLinkSilently must stay the scan-completion entry point")
    val body = code.substring(start, end)
    assertFalse("authorizeSession" in body, "the scan completion must not release held roster frames")
    assertFalse("sessionSyncReady = true" in body, "the scan completion must not flip the gate")
  }

  @Test
  fun applyChecksThePhaseGateBeforeApplyingAnyGatedKind() {
    val code = codeOnly(source("chat/popopx/desktop/pairing/PopopxDeviceSync.kt"))
    val apply = code.indexOf("suspend fun apply(text: String)")
    val gate = code.indexOf("isGatedByPhaseTwo()", apply)
    val hold = code.indexOf("DesktopLinkSync.holdFrame(envelope)", apply)
    val live = code.indexOf("return applyEnvelope(envelope)", apply)
    assertTrue(apply >= 0 && gate > apply, "apply() must consult the phase-two gate")
    assertTrue(hold > gate, "gated frames must be held instead of applied")
    assertTrue(live > hold, "ungated frames reach applyEnvelope only after the gate")
  }

  @Test
  fun phaseGateCoversChatPlaneKinds() {
    val code = codeOnly(source("chat/popopx/desktop/pairing/PopopxDeviceSync.kt"))
    val start = code.indexOf("fun Kind.isChatPlane()")
    val end = code.indexOf("fun Kind.isGatedByPhaseTwo()", start)
    assertTrue(start > 0 && end > start, "the chat-plane predicate must stay next to the gate")
    val chatBody = code.substring(start, end)
    listOf("Kind.MESSAGE", "Kind.READ_RECEIPT", "Kind.RECALL", "Kind.HISTORY_SNAPSHOT").forEach {
      assertTrue(it in chatBody, "the phase-two gate must cover $it")
    }
    val gated = code.indexOf("fun Kind.isGatedByPhaseTwo()")
    val gatedBody = code.substring(gated, code.indexOf("\n\n", gated).takeIf { it > gated } ?: code.length)
    assertTrue("isRoster()" in gatedBody && "isChatPlane()" in gatedBody, "both families feed the gate")
  }

  @Test
  fun devicesQrConnectionReleasesTheGate() {
    val sync = codeOnly(source("chat/popopx/desktop/pairing/DesktopLinkSync.kt"))
    assertTrue(
      "snapshotFlow { chatModel.currentRemoteHost.value?.remoteHostId }" in sync,
      "the release trigger is the remote-host connection raised by the devices-QR session",
    )
    assertTrue("PopopxDeviceSync.authorizeDeviceSession()" in sync)
    val main = codeOnly(source("chat/popopx/desktop/Main.kt"))
    assertTrue("DesktopLinkSync.installSessionObserver()" in main, "the observer must be installed at launch")
  }

  @Test
  fun unlinkAndRevokeLockTheGate() {
    val code = codeOnly(source("chat/popopx/desktop/pairing/PopopxLinkDevice.kt"))
    val clear = code.indexOf("fun clear(locked: Boolean)")
    val lock = code.indexOf("DesktopLinkSync.lockSessionSync()", clear)
    val nextMember = code.indexOf("fun setMock", clear)
    assertTrue(clear >= 0 && lock > clear, "clear() must re-lock the phase-two gate")
    assertTrue(nextMember > lock, "the lock belongs to clear(), not to a later member")
  }

  // ---------------------------------------------------------------- three-step gate tripwires

  @Test
  fun stepTwoKeepsTheGateAuthoritativeAgainstStartChat() {
    val sync = codeOnly(source("chat/popopx/desktop/pairing/DesktopLinkSync.kt"))
    val keep = sync.indexOf("private fun keepGateAuthoritative")
    val end = sync.indexOf("suspend fun finishGateOnboarding", keep)
    assertTrue(keep > 0 && end > keep, "keepGateAuthoritative must stay next to the gate helpers")
    val body = sync.substring(keep, end)
    assertTrue("record.simulated || record.sessionConfirmed" in body, "confirmed links skip the re-assertion")
    assertTrue("OnboardingStage.LinkAMobile" in body, "step two must re-assert the gate stage startChat overwrites")
    val activate = sync.indexOf("suspend fun activateGateUser")
    assertTrue(
      activate >= 0 && sync.indexOf("keepGateAuthoritative()", activate) in (activate + 1)..keep,
      "picking an account must re-assert the gate after startChat",
    )
    val create = sync.indexOf("suspend fun createGateUser")
    val finish = sync.indexOf("suspend fun finishGateOnboarding")
    assertTrue(
      create >= 0 && sync.indexOf("keepGateAuthoritative()", create) in (create + 1)..finish,
      "creating an account must re-assert the gate too",
    )
  }

  @Test
  fun finishGateOnlyRunsForAConfirmedLink() {
    val sync = codeOnly(source("chat/popopx/desktop/pairing/DesktopLinkSync.kt"))
    val start = sync.indexOf("suspend fun finishGateOnboarding")
    val end = sync.indexOf("suspend fun applySnapshotToCurrentUser", start)
    assertTrue(start > 0 && end > start, "finishGateOnboarding must stay ahead of the snapshot hot-update")
    val body = sync.substring(start, end)
    assertTrue("!record.simulated && !record.sessionConfirmed" in body, "an unconfirmed link must never complete")
    assertTrue("completeLinkSilently(record.phoneName)" in body, "completion reuses the verified silent path")
  }

  @Test
  fun sessionObserverAuthorizesBeforeCompletingOnboarding() {
    val sync = codeOnly(source("chat/popopx/desktop/pairing/DesktopLinkSync.kt"))
    val collect = sync.indexOf("collect { rhId ->")
    val authorize = sync.indexOf("PopopxDeviceSync.authorizeDeviceSession()", collect)
    val finish = sync.indexOf("finishGateOnboarding()", authorize)
    assertTrue(collect >= 0 && authorize > collect, "the session observer authorizes the held frames")
    assertTrue(finish > authorize, "onboarding completes only after the held frames are authorized")
  }

  @Test
  fun everyNewLinkAndSignOutResetsTheGateStep() {
    val sync = codeOnly(source("chat/popopx/desktop/pairing/DesktopLinkSync.kt"))
    val begin = sync.indexOf("fun begin(")
    val reset = sync.indexOf("PopopxDesktopGateFlow.reset()", begin)
    assertTrue(
      begin >= 0 && reset in (begin + 1)..sync.indexOf("fun advanceTo", begin),
      "a fresh handshake must drop the account picked for a previous link",
    )
    val link = codeOnly(source("chat/popopx/desktop/pairing/PopopxLinkDevice.kt"))
    val clearAt = link.indexOf("fun clear(locked: Boolean)")
    val clearReset = link.indexOf("PopopxDesktopGateFlow.reset()", clearAt)
    assertTrue(
      clearAt >= 0 && clearReset in (clearAt + 1)..link.indexOf("fun setMock", clearAt).takeIf { it > 0 }.let { it ?: link.length },
      "unlink/sign-out must drop the picked account",
    )
    val accept = link.indexOf("fun acceptLink(")
    val beginAt = link.indexOf("DesktopLinkSync.begin(record.displayName)", accept)
    assertTrue(accept >= 0 && beginAt > accept, "a completed handshake must re-lock the gate behind it")
  }

  @Test
  fun workbenchRailOpensTheSwitcherBelowTheSecurityOverlay() {
    val code = codeOnly(source("chat/popopx/desktop/shell/PopopxDesktopWorkbench.kt"))
    assertTrue(
      "DesktopShellState.openUserSwitcher()" in code,
      "the rail entry must spend the one-shot counter, not compose the switcher directly",
    )
    val mount = code.indexOf("UserSwitcherOverlay(onClose = { userSwitcherOpen = false })")
    val overlay = code.indexOf("PhaseTwoScanOverlay()")
    assertTrue(mount > 0 && overlay > mount, "the switcher mounts below the phase-two security overlay")
    val def = code.indexOf("private fun UserSwitcherOverlay(")
    assertTrue(def > 0, "the switcher overlay must exist")
    val body = code.substring(def, code.indexOf("\nprivate fun SwitcherUserRow", def))
    assertTrue("pointerInput(Unit) {}" in body, "a full-size pointer node keeps clicks out of the panes below")
    assertTrue("changeActiveUser_(null, user.userId, null)" in body, "switching activates the core user")
    assertTrue("apiCreateActiveUser(null, Profile(" in body, "the new-account row creates a local profile")
    assertTrue("AddingMobileDevice(" in body, "picking an account immediately arms its devices QR")
    assertTrue("close = onClose" in body, "the switcher's QR closes the switcher when the phone connects")
  }

  @Test
  fun switcherAndGateQrShareTheSamePerUserWire() {
    val gate = codeOnly(source("chat/popopx/desktop/pairing/PopopxDesktopPairingView.kt"))
    val connect = gate.indexOf("private fun GateConnectStep(")
    val end = gate.indexOf("private fun GateUserRow", connect)
    assertTrue(connect > 0 && end > connect, "GateConnectStep must stay ahead of the row composables")
    val body = gate.substring(connect, end)
    assertTrue("AddingMobileDevice(" in body, "step three renders the per-user devices QR")
    assertTrue("chatModel.chatRunning.value == true" in body, "the QR waits for the running core")
    assertTrue("close = {}" in body, "a foreign session must not silently lift the gate")
    assertTrue("PopopxDesktopGateFlow.backToUsers()" in body, "the only step-three escape is re-picking the account")
    assertTrue("DesktopSignOut.requestSignOut()" in body, "plus Sign out")
    assertEquals(
      body.indexOf("DesktopSignOut.requestSignOut()"),
      body.lastIndexOf("DesktopSignOut.requestSignOut()"),
      "Sign out appears once; nothing else may bypass the blocking page",
    )
  }

  // ---------------------------------------------------------------- phase-two blocking overlay

  @Test
  fun gateCompletionHandsOverOnThePhoneSessionNotATimeline() {
    val gate = codeOnly(source("chat/popopx/desktop/pairing/PopopxDesktopPairingView.kt"))
    assertFalse(
      "DesktopPhaseTwoPrompt" in gate,
      "the gate no longer arms a prompt; the workbench overlay derives from the link record",
    )

    // The old counted-down timeline is gone: an unattended gate must never fall into the workbench
    // on its own — only the phone's devices-QR session (DesktopLinkSync's observer) completes it.
    assertFalse("LaunchedEffect(session?.phase" in gate, "no timed timeline may complete the link")
    assertFalse("completeLinkSilently(linkedPhoneName)" in gate, "the gate never completes on a timer")

    // The devtools/mock shortcuts still complete through Enter-app.
    val enter = gate.indexOf("fun enterAfterLink()")
    assertTrue(enter >= 0 && gate.indexOf("completeLinkSilently", enter) > enter, "Enter-app completes the link")

    // The three-step machine routes an unconfirmed link into the picker/QR pages before any scan UI.
    val steps = gate.indexOf("PopopxDesktopGateFlow.step(linked)")
    val connect = gate.indexOf("GateConnectStep(selected)", steps)
    val choose = gate.indexOf("GateChooseUserStep(linked)", steps)
    assertTrue(steps >= 0 && connect > steps && choose > steps, "the gate derives its step from the link record")
    assertTrue(connect < choose, "the connect branch is matched before the picker branch")
    assertTrue(steps < gate.indexOf("LinkedCard("), "an unconfirmed link never reaches the linked-card shortcuts")
  }

  @Test
  fun workbenchBlocksOnTheUnconfirmedRecord() {
    val code = codeOnly(source("chat/popopx/desktop/shell/PopopxDesktopWorkbench.kt"))
    val overlay = code.indexOf("private fun PhaseTwoScanOverlay()")
    assertTrue(overlay > 0, "the phase-two presentation lives in a dedicated overlay")
    val body = code.substring(overlay, code.indexOf("\n}", overlay))
    assertTrue("val record = DesktopPairingStore.record" in body, "visibility derives from the link record")
    assertTrue(
      "if (record == null || record.simulated || record.sessionConfirmed) return" in body,
      "simulated links and confirmed real links never block the workbench",
    )
    // Drawn after every pane and the start-column modal host, so it covers the rail too.
    val root = code.indexOf("BoxWithConstraints(Modifier.fillMaxSize().background(desktopCanvasBrush()))")
    val row = code.indexOf("Row(Modifier.fillMaxSize())", root)
    val host = code.indexOf("ModalManager.start.showInView()", root)
    val mount = code.indexOf("PhaseTwoScanOverlay()", host)
    assertTrue(row > root && host > row && mount > host, "the overlay must be drawn above the panes and the modal host")

    val adding = body.indexOf("AddingMobileDevice(")
    assertTrue(adding > 0, "the overlay shows the devices QR")
    assertTrue("chatModel.chatRunning.value == true" in body.substring(0, adding), "the QR waits for the running core")
    assertTrue("DesktopSignOut.requestSignOut()" in body, "Sign out is the sanctioned way back")
  }

  @Test
  fun coldStartLaunchNeverArmsThePrompt() {
    val main = codeOnly(source("chat/popopx/desktop/Main.kt"))
    assertFalse("PhaseTwo" in main, "launch must never arm or present the guidance surface")
  }

  @Test
  fun addingMobileDeviceClosesItselfOnPhaseTwoConnection() {
    val code = codeOnly(commonSource("chat/popopx/common/views/remote/ConnectMobileView.kt"))
    val adding = code.indexOf("fun AddingMobileDevice(")
    val layout = code.indexOf("ConnectMobileViewLayout(", adding)
    val watcher = code.indexOf(
      "chatModel.currentRemoteHost.value?.remoteHostId != oldRemoteHostId", layout,
    )
    val close = code.indexOf("close()", watcher)
    assertTrue(adding >= 0 && layout > adding, "AddingMobileDevice renders the QR layout")
    assertTrue(watcher > layout && close > watcher, "the modal must auto-close once the phone's session connects")
  }

  @Test
  fun signOutDropsSessionAndPendingIntents() {
    val code = codeOnly(source("chat/popopx/desktop/pairing/DesktopSignOut.kt"))
    assertTrue("DesktopShellState.resetOneShots()" in code, "sign-out must drop stale one-shot intents")
    assertTrue(
      "chatModel.currentRemoteHost.value = null" in code,
      "a stale remote session must not survive sign-out and mask the next phase-two QR",
    )
    assertTrue("chatModel.remoteHostPairing.value = null" in code)
  }

  @Test
  fun workbenchConsumesOneShotCounters() {
    val code = codeOnly(source("chat/popopx/desktop/shell/PopopxDesktopWorkbench.kt"))
    listOf(
      "settingsRequest", "newConnectionRequest", "voucherRequest", "linkedDevicesRequest",
      "embeddedDevicesRequest", "userSwitcherRequest",
    ).forEach {
      assertTrue("DesktopShellState.$it = 0" in code, "the workbench must consume $it so a remount cannot replay it")
    }
  }

  // ---------------------------------------------------------------- strict scan gate

  @Test
  fun authorizeDeviceSessionConfirmsTheLinkOnDisk() = runBlocking<Unit> {
    assertFalse(DesktopPairingStore.record!!.sessionConfirmed, "a fresh scan link starts unconfirmed")
    PopopxDeviceSync.authorizeDeviceSession()
    assertTrue(DesktopPairingStore.record!!.sessionConfirmed, "the phone's session confirms the link")
    val persisted = File(scratch, "link.json").readText()
    assertTrue(
      "\"sessionConfirmed\":true" in persisted,
      "the confirmation must be serialized so the record on disk carries the last run's truth: $persisted",
    )
  }

  @Test
  fun relaunchGatePolicyRegatesEveryRealLink() {
    val complete = OnboardingStage.OnboardingComplete
    assertTrue(DesktopGatePolicy.mustRegate(complete, null, mockEnabled = false), "no record must re-scan")
    assertTrue(DesktopGatePolicy.mustRegate(complete, link(), mockEnabled = false), "an unconfirmed link must re-scan")
    assertTrue(
      DesktopGatePolicy.mustRegate(complete, link().copy(sessionConfirmed = true), mockEnabled = false),
      "a confirmed link must re-gate too: the phone session is per-process, not a property of the disk record",
    )
    assertFalse(
      DesktopGatePolicy.mustRegate(complete, link().copy(simulated = true), mockEnabled = false),
      "self-test links never gate",
    )
    assertFalse(DesktopGatePolicy.mustRegate(complete, null, mockEnabled = true), "mock mode skips the gate")
    assertFalse(
      DesktopGatePolicy.mustRegate(OnboardingStage.LinkAMobile, null, mockEnabled = false),
      "stages before completion already sit on the gate",
    )
  }

  /**
   * The user's field report: quit the app and reopen — a completed three-step Mac used to land
   * straight in the workbench. Cold start must instead re-lock the session to step two (account
   * picker), arm the blocking step-three QR on a pick, and release phase two only when the phone's
   * "Use from desktop" session connects again.
   */
  @Test
  fun coldStartRelocksACompletedLinkToTheAccountAndQrSteps() = runBlocking<Unit> {
    // The previous run: the phone scanned, the session was confirmed and phase two released.
    PopopxDeviceSync.authorizeDeviceSession()
    val confirmed = DesktopPairingStore.record!!
    assertTrue(confirmed.sessionConfirmed)
    val persistedBefore = File(scratch, "link.json").readText()
    assertTrue("\"sessionConfirmed\":true" in persistedBefore, "the relaunch reads this truth from disk")

    // ⌘Q and reopen: process state is gone, the durable record (and its Ed25519 binding) stays.
    DesktopLinkSync.reset()
    val complete = OnboardingStage.OnboardingComplete
    assertTrue(
      DesktopGatePolicy.mustRegate(complete, confirmed, mockEnabled = false),
      "a completed real link must re-enter the gate on cold start",
    )

    // The launch resolver re-locks instead of clearing: the gate parks at step two.
    DesktopPairingStore.lockSessionForRelaunch()
    val relocked = DesktopPairingStore.record!!
    assertFalse(relocked.sessionConfirmed, "the phone session is withdrawn for the new process run")
    assertEquals(confirmed.deviceId, relocked.deviceId, "step one survives: the binding and its device key stay")
    assertTrue(
      "\"sessionConfirmed\":false" in File(scratch, "link.json").readText(),
      "the re-lock must be durable, or a crash-loop would resurrect the confirmed state",
    )
    assertFalse(DesktopLinkSync.sessionSyncReady, "phase two is locked by default on a cold start")
    assertEquals(
      PopopxDesktopGateFlow.Step.ChooseUser,
      PopopxDesktopGateFlow.step(relocked),
      "the gate must dock at the account picker, never at the workbench",
    )

    // A pick arms the full-window step-three QR; neither step unlocks the sync gate.
    assertTrue(PopopxDesktopGateFlow.applyPick(chat.popopx.common.model.User.sampleData))
    assertEquals(
      PopopxDesktopGateFlow.Step.Connect,
      PopopxDesktopGateFlow.step(relocked),
      "the picked account arms its blocking Use-from-desktop QR",
    )
    assertFalse(DesktopLinkSync.sessionSyncReady, "nothing before the phone's scan releases phase two")

    // The phone's Use-from-desktop session is the only release.
    PopopxDeviceSync.authorizeDeviceSession()
    assertTrue(DesktopPairingStore.record!!.sessionConfirmed, "the fresh scan re-confirms the record")
    assertTrue(DesktopLinkSync.sessionSyncReady, "the phone session is the one unlock event")
  }

  @Test
  fun relaunchLockKeepsTheDeviceBinding() {
    val link = codeOnly(source("chat/popopx/desktop/pairing/PopopxLinkDevice.kt"))
    val start = link.indexOf("fun lockSessionForRelaunch(")
    assertTrue(start >= 0, "the store must expose the cold-start re-lock")
    val rest = link.substring(start)
    val next = listOf("\n  fun ", "\n  private fun ", "\n  internal fun ")
      .map { rest.indexOf(it) }.filter { it > 0 }.minOrNull() ?: rest.length
    val body = rest.substring(0, next)
    assertTrue("sessionConfirmed = false" in body, "the re-lock withdraws the per-process session")
    assertFalse("record = null" in body, "the record must survive: step one is done and stays done")
    assertFalse("PairingKeychain.delete" in body, "the Ed25519 device key must survive the re-lock")
    assertTrue("DesktopLinkSync.lockSessionSync()" in body, "phase-two frames are held until the next scan")
  }

  @Test
  fun launchGateRunsBeforeTheCoreSessionStarts() {
    val main = codeOnly(source("chat/popopx/desktop/Main.kt"))
    val gate = main.indexOf("enforceDesktopPairingGate()")
    val init = main.indexOf("initApp()")
    assertTrue(
      gate in 1 until init,
      "the gate must be decided before initApp launches the async core init, or the core starts " +
        "the session against a stale stage and rewrites the gate away when startChat finishes",
    )
  }

  @Test
  fun chatInitNeverResurrectsAConcurrentlyChangedStage() {
    val core = codeOnly(commonSource("chat/popopx/common/platform/Core.kt"))
    assertFalse("set(newStage)" in core, "startChat must never write a stale saved stage back over the launch gate")
    assertTrue(
      "appPreferences.onboardingStage.get() == savedOnboardingStage" in core,
      "the wizard advance must only fire while the stage it read is still current",
    )
  }

  @Test
  fun launchRegatesEveryRealLinkByRelockingAndNormalizesFontScale() {
    val main = codeOnly(source("chat/popopx/desktop/Main.kt"))
    assertTrue("DesktopGatePolicy.mustRegate(" in main, "launch must consult the strict gate policy")
    assertTrue(
      "DesktopPairingStore.lockSessionForRelaunch()" in main,
      "re-gating a real link re-locks the phone session so the gate opens at the account step",
    )
    assertFalse(
      "DesktopPairingStore.clear(locked = false)" in main,
      "clearing at launch would drop the completed device binding and force step one again",
    )
    assertTrue("normalizeDesktopFontScale()" in main, "launch must normalize a stale font scale")
    assertTrue(
      "fontScale.set(1f)" in main,
      "a stale 1.5 font scale inflated every desktop label; launch clamps it to the native ladder",
    )
  }

  @Test
  fun pairingGateHidesEveryBypassBehindDeveloperTools() {
    val code = codeOnly(source("chat/popopx/desktop/pairing/PopopxDesktopPairingView.kt"))
    assertEquals(
      5,
      Regex("appPrefs\\.developerTools\\.get\\(\\)").findAll(code).count(),
      "voucher/legacy, mock section, sync debug, self-test button and field note are the bypass surfaces",
    )
    listOf("shell_use_voucher", "shell_mock_title", "shell_sync_show", "shell_field_note").forEach { key ->
      assertTrue(insideDevtoolsGuard(code, key), "$key must sit inside a Developer tools guard")
    }
    val def = code.indexOf("private fun PairingActionButtons")
    val selfTestGuard = code.indexOf("if (showSelfTest) {", def)
    val selfTestButton = code.indexOf("onSelfTest,", selfTestGuard)
    assertTrue(
      def >= 0 && selfTestGuard > def && selfTestButton > selfTestGuard,
      "the loopback self-test completes a link without a phone; it must render only behind showSelfTest",
    )
    assertTrue(
      "showSelfTest = chatModel.controller.appPrefs.developerTools.get()" in code,
      "showSelfTest must come from Developer tools, not from a hardcoded true",
    )
  }

  private fun insideDevtoolsGuard(code: String, key: String): Boolean {
    val keyAt = code.indexOf(key)
    if (keyAt < 0) return false
    var from = 0
    while (true) {
      val guard = code.indexOf("chatModel.controller.appPrefs.developerTools.get()", from)
      if (guard < 0 || guard > keyAt) return false
      val open = code.indexOf('{', guard)
      if (open in 1 until keyAt) {
        var depth = 0
        var i = open
        while (i < code.length) {
          when (code[i]) {
            '{' -> depth++
            '}' -> depth--
          }
          if (depth == 0) break
          i++
        }
        if (keyAt < i) return true
      }
      from = guard + 1
    }
  }

  @Test
  fun phaseTwoOverlayBlocksEveryClickButSignOut() {
    val code = codeOnly(source("chat/popopx/desktop/shell/PopopxDesktopWorkbench.kt"))
    val overlay = code.indexOf("private fun PhaseTwoScanOverlay()")
    val overlayEnd = code.indexOf("\n}", overlay)
    assertTrue(overlay > 0 && overlayEnd > overlay, "the overlay must exist in the workbench")
    val body = code.substring(overlay, overlayEnd)
    assertTrue(
      "Box(Modifier.fillMaxSize().pointerInput(Unit) {}.background(desktopCanvasBrush()))" in body,
      "a full-size pointer-input node keeps every click out of the panes below",
    )
    assertFalse("showModalCloseable" in body, "the blocking surface is not a pushable modal; a second modal disposed the QR")
    assertTrue("close = {}" in body, "AddingMobileDevice's internal close is a no-op inside the overlay")
    val signOut = body.indexOf("DesktopSignOut.requestSignOut()")
    assertTrue(signOut > 0, "Sign out must be offered on the overlay")
    assertEquals(signOut, body.lastIndexOf("DesktopSignOut.requestSignOut()"), "Sign out is the only action")
    val guards = Regex("if \\(phaseTwoGateActive\\(\\)\\) return@LaunchedEffect").findAll(code).count()
    assertEquals(6, guards, "every modal-opening intent must be consumed and dropped while the gate is up")
  }

  @Test
  fun badgePitchBannerIsDesktopGated() {
    val code = codeOnly(commonSource("chat/popopx/common/views/chatlist/ChatListView.kt"))
    assertTrue(
      "!appPlatform.isDesktop && chatModel.bannerSlotFree(ChatListBanner.BadgePitch)" in code,
      "the badge/supporter pitch banner is a mobile affordance; desktop must not show it",
    )
  }

  @Test
  fun bothThemeSitesInstallTheDesktopTypography() {
    val theme = codeOnly(commonSource("chat/popopx/common/ui/theme/Theme.kt"))
    val sites = Regex("typography = if \\(appPlatform\\.isDesktop\\) DesktopTypography else Typography").findAll(theme).count()
    assertEquals(2, sites, "POPOPXTheme and POPOPXThemeOverride must both install the desktop variant")
  }

  @Test
  fun desktopTighteningScalesTextAndPaddingTogether() {
    assertEquals(0.85f, desktopLayoutTightening, "the desktop ladder is a uniform 0.85 density multiplier")
    val utils = codeOnly(commonSource("chat/popopx/common/views/helpers/Utils.kt"))
    assertTrue(
      "appPrefs.densityScale.state }.value * desktopLayoutTightening else 1f" in utils,
      "mobile keeps multiplier 1f; only desktop consumes the tightening",
    )
  }

  // ------------------------------------------------- held-store concurrency (field crash 2026-12-10)

  @Test
  fun theHeldFrameStoreSerializesWritersAgainstDrains() {
    // Field NPE 2026-12-10 13:27: a listener worker held frames while the session observer drained
    // the map from another worker; the unsynchronized LinkedHashMap yielded a torn entry, the NPE
    // killed the one-shot observer and the gate sat at the device step until a relaunch. The store
    // must survive hammering, and the hold decision must be atomic with the drain.
    fun frame(id: String) = PopopxDeviceSync.Envelope(PopopxDeviceSync.Kind.MESSAGE, id, mapOf("id" to id))
    DesktopLinkSync.lockSessionSync()
    assertTrue(DesktopLinkSync.holdFrame(frame("probe-held")), "locked: the frame must be held")
    assertEquals(1, DesktopLinkSync.authorizeSession().size, "the drain returns what was held")
    assertFalse(
      DesktopLinkSync.holdFrame(frame("probe-live")),
      "authorized: the frame must take the live path, not vanish into the held map",
    )

    val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
    val stop = java.util.concurrent.atomic.AtomicBoolean(false)
    val pool = java.util.concurrent.Executors.newFixedThreadPool(5)
    pool.submit {
      try {
        while (!stop.get()) {
          val held: List<Any?> = DesktopLinkSync.authorizeSession()
          check(held.none { it == null }) { "a torn entry escaped the held store" }
          DesktopLinkSync.lockSessionSync()
        }
      } catch (t: Throwable) {
        errors.add(t)
      }
    }
    repeat(4) { w ->
      pool.submit {
        try {
          var i = 0
          while (!stop.get()) {
            DesktopLinkSync.holdFrame(frame("w$w-$i"))
            i += 1
            if (i % 256 == 0) Thread.yield()
          }
        } catch (t: Throwable) {
          errors.add(t)
        }
      }
    }
    Thread.sleep(1_000)
    stop.set(true)
    pool.shutdown()
    assertTrue(pool.awaitTermination(15, java.util.concurrent.TimeUnit.SECONDS), "workers must wind down")
    assertTrue(errors.isEmpty(), "concurrent hold/drain failed: ${errors.firstOrNull()}")
  }

  @Test
  fun theHeldStoreAndObserverKeepTheirLockAndGuardDiscipline() {
    val sync = codeOnly(source("chat/popopx/desktop/pairing/DesktopLinkSync.kt"))
    listOf("fun holdFrame(", "fun authorizeSession(", "fun lockSessionSync(").forEach {
      assertTrue(it in sync, "the held-store API must keep $it")
    }
    assertEquals(
      3,
      Regex("synchronized\\(heldLock\\)").findAll(sync).count(),
      "every held-map touchpoint must share one lock — lock a new touchpoint before adding it",
    )
    val observer = sync.indexOf("fun installSessionObserver()")
    assertTrue(observer > 0, "the session observer must exist")
    val body = sync.substring(observer, sync.indexOf("fun planLinkCompletion", observer))
    assertTrue(
      "catch (e: Throwable)" in body && "device sync replay failed" in body,
      "a failed replay must leave the one-shot observer alive, not wedge the gate until relaunch",
    )
    val device = codeOnly(source("chat/popopx/desktop/pairing/PopopxDeviceSync.kt"))
    assertTrue(
      "isGatedByPhaseTwo() && DesktopLinkSync.holdFrame(envelope)" in device,
      "apply() must consume the atomic hold-or-live answer",
    )
  }
}
