package chat.popopx.desktop.pairing

import chat.popopx.common.model.User
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

// The three-step authorization machine (scan gate → account picker → per-account devices QR →
// workbench). Step derivation must come from durable state — the link record plus the picked
// account — so neither a relaunch nor a recomposition can fast-forward past the phone session.
// The tripwires pin the wiring that keeps the machine closed: the flow object is pure state, and
// the view reads its step instead of keeping a private copy.

class PopopxGateFlowTest {
  @BeforeTest
  fun clearSelection() = PopopxDesktopGateFlow.reset()

  @AfterTest
  fun tearDown() = PopopxDesktopGateFlow.reset()

  private fun link() = DesktopLinkRecord(
    deviceId = "dev-test",
    phoneName = "Pixel",
    linkedAtMs = 0,
    simulated = false,
  )

  @Test
  fun stepDerivesFromTheRecordAndThePickedAccount() {
    val user = User.sampleData
    assertEquals(PopopxDesktopGateFlow.Step.Scan, PopopxDesktopGateFlow.step(null), "no link means step one")
    assertEquals(
      PopopxDesktopGateFlow.Step.Scan,
      PopopxDesktopGateFlow.step(link().copy(simulated = true)),
      "developer self-test links never gate",
    )
    assertEquals(
      PopopxDesktopGateFlow.Step.Scan,
      PopopxDesktopGateFlow.step(link().copy(sessionConfirmed = true)),
      "a confirmed link is already through step three",
    )
    assertEquals(
      PopopxDesktopGateFlow.Step.ChooseUser,
      PopopxDesktopGateFlow.step(link()),
      "an unconfirmed real link opens the account picker",
    )
    PopopxDesktopGateFlow.select(user)
    assertEquals(
      PopopxDesktopGateFlow.Step.Connect,
      PopopxDesktopGateFlow.step(link()),
      "a picked account arms that account's devices QR",
    )
    assertEquals(user, PopopxDesktopGateFlow.selectedUser)
    PopopxDesktopGateFlow.backToUsers()
    assertEquals(PopopxDesktopGateFlow.Step.ChooseUser, PopopxDesktopGateFlow.step(link()))
    PopopxDesktopGateFlow.select(user)
    PopopxDesktopGateFlow.reset()
    assertNull(PopopxDesktopGateFlow.selectedUser, "reset drops the picked account")
    assertEquals(
      PopopxDesktopGateFlow.Step.ChooseUser,
      PopopxDesktopGateFlow.step(link()),
      "after a reset the picker decides again",
    )
  }

  @Test
  fun theFlowObjectIsPureState() {
    val code = codeOnly(source("chat/popopx/desktop/pairing/PopopxDesktopGateFlow.kt"))
    listOf("OnboardingStage", "completeLinkSilently", "authorizeSession", "startChat", "changeActiveUser")
      .forEach { assertFalse(it in code, "the flow object must not act on the app: $it") }
  }

  @Test
  fun emptyStoreNewAccountAdvancesToTheAccountQr() = runBlocking<Unit> {
    val record = link()
    assertEquals(
      PopopxDesktopGateFlow.Step.ChooseUser,
      PopopxDesktopGateFlow.step(record),
      "an unconfirmed link with no picked account opens the picker",
    )
    // A unit JVM has no core: "store still opening" must read as not-ready, never as "no accounts".
    // Collapsing the two is what deadlocked the field picker on a Mac whose store was initializing.
    assertNull(DesktopLinkSync.listGateUsers(), "an uninitialized store is not an empty account list")
    // With no existing accounts the new-account row is the only pick (createGateUser); a successful
    // creation is exactly this transition, and it must arm step three's per-account QR.
    assertTrue(PopopxDesktopGateFlow.applyPick(User.sampleData), "a created account advances the gate")
    assertEquals(
      PopopxDesktopGateFlow.Step.Connect,
      PopopxDesktopGateFlow.step(record),
      "step three generates the account-level QR",
    )
    // A failed pick leaves the picker where it is; every row stays clickable.
    PopopxDesktopGateFlow.backToUsers()
    assertFalse(PopopxDesktopGateFlow.applyPick(null), "a failed attempt must not pick anything")
    assertEquals(PopopxDesktopGateFlow.Step.ChooseUser, PopopxDesktopGateFlow.step(record))
  }

  @Test
  fun gateAccountActionsWaitForTheStoreAndStayRetryable() {
    val sync = codeOnly(source("chat/popopx/desktop/pairing/DesktopLinkSync.kt"))
    listOf("activateGateUser", "createGateUser", "ensureGateChatRunning").forEach { name ->
      assertTrue("awaitStoreReady()" in member(sync, name), "$name must wait for the core store before acting")
    }
    val list = member(sync, "listGateUsers")
    assertTrue(
      "return@withContext null" in list,
      "a still-opening store must answer null (not an empty list) so the picker keeps polling",
    )
    assertTrue("storeReadyNow()" in member(sync, "awaitStoreReady"), "readiness derives from the core's own state")
  }

  @Test
  fun theScanPageNoLongerOwnsTheSessionLifetime() {
    val gate = codeOnly(source("chat/popopx/desktop/pairing/PopopxDesktopPairingView.kt"))
    assertTrue("PopopxLinkDeviceHost.acquire(" in gate, "the session comes from the process-wide host")
    assertFalse("session?.stop()" in gate, "page unmount must not close the phone's handshake socket")
    assertFalse("onDispose" in gate, "no dispose-driven shutdown of the pairing session")
    assertTrue(
      "DesktopLinkSync.ensureGateChatRunning()" in gate,
      "step three retries the core start instead of a spinner with no retry",
    )
    assertTrue("while (users == null)" in gate, "the picker polls a not-yet-open store instead of a one-shot load")
  }

  @Test
  fun clearingTheLinkStopsTheHandshakeHost() {
    val link = codeOnly(source("chat/popopx/desktop/pairing/PopopxLinkDevice.kt"))
    val clear = link.indexOf("fun clear(locked: Boolean)")
    val next = link.indexOf("fun setMock", clear)
    assertTrue(clear >= 0 && next > clear, "clear() must stay ahead of setMock")
    assertTrue(
      "PopopxLinkDeviceHost.stop()" in link.substring(clear, next),
      "sign-out, unlink and revoke must close the handshake socket and drop its cached receipt",
    )
  }

  private fun member(code: String, name: String): String {
    val start = code.indexOf("fun $name(")
    check(start >= 0) { "$name must exist" }
    val rest = code.substring(start)
    val cuts = listOf("\n  fun ", "\n  private fun ", "\n  internal fun ", "\n  suspend fun ")
      .map { rest.indexOf(it) }.filter { it > 0 }
    return rest.substring(0, cuts.minOrNull() ?: rest.length)
  }

  @Test
  fun gateViewReadsTheStepInsteadOfKeepingItsOwn() {
    val gate = codeOnly(source("chat/popopx/desktop/pairing/PopopxDesktopPairingView.kt"))
    assertTrue("PopopxDesktopGateFlow.step(linked)" in gate, "the view must derive its step from durable state")
    assertTrue("PopopxDesktopGateFlow.applyPick(" in gate, "picking a row goes through the flow object")
    assertFalse("rememberSaveable" in gate, "a saved step could outlive a cleared link")
  }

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
}
