package chat.popopx.desktop.pairing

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
    DesktopPairingStore.replaceRecordForTest(link())
    DesktopLinkSync.reset()
  }

  @AfterTest
  fun tearDown() {
    DesktopLinkSync.reset()
    DesktopPairingStore.replaceRecordForTest(null)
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
}
