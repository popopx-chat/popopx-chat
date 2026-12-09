package chat.popopx.desktop.pairing

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Source tripwires for the sign-out flow. The action revokes this Mac's authorization and returns
// the window to the scan gate, but it must stay non-destructive: the local profile and its data
// survive so the same phone can authorize the Mac again without a re-push. These assertions pin the
// mechanism at the source level (there is no Compose UI-test runtime in this module's cached
// dependencies); the live proof was taken from the running app.

class DesktopSignOutTest {
  private fun source(moduleRelative: String): String {
    val candidates = listOf(
      File("src/jvmMain/kotlin/$moduleRelative"),
      File("apps/multiplatform/desktop/src/jvmMain/kotlin/$moduleRelative"),
    )
    return candidates.firstOrNull { it.isFile }?.readText()
      ?: error("source not found from ${File("").absolutePath}: $moduleRelative")
  }

  private fun commonSource(moduleRelative: String): String {
    val candidates = listOf(
      File("../common/src/commonMain/kotlin/$moduleRelative"),
      File("common/src/commonMain/kotlin/$moduleRelative"),
      File("apps/multiplatform/common/src/commonMain/kotlin/$moduleRelative"),
    )
    return candidates.firstOrNull { it.isFile }?.readText()
      ?: error("source not found from ${File("").absolutePath}: $moduleRelative")
  }

  // The files explain their own design in comments; absence checks must only look at code.
  private fun codeOnly(text: String): String =
    text.lines().filterNot { line ->
      val t = line.trimStart()
      t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
    }.joinToString("\n")

  private val signOut by lazy {
    source("chat/popopx/desktop/pairing/DesktopSignOut.kt")
  }
  private val linkSync by lazy {
    source("chat/popopx/desktop/pairing/DesktopLinkSync.kt")
  }
  private val settingsView by lazy {
    source("chat/popopx/desktop/settings/PopopxDesktopSettingsView.kt")
  }
  private val core by lazy {
    commonSource("chat/popopx/common/platform/Core.kt")
  }

  @Test
  fun signOutStopsTheSessionAndReturnsToTheScanGate() {
    val code = codeOnly(signOut)
    assertTrue("stopChatAsync(chatModel)" in code, "sign-out must stop the messaging session")
    assertTrue(
      "appPrefs.onboardingStage.set(OnboardingStage.LinkAMobile)" in code,
      "the window must flip to the scan-authorization gate",
    )
    assertTrue(
      "ModalManager.closeAllModalsEverywhere()" in code,
      "every modal (including the Settings page that invoked sign-out) must close before the gate renders",
    )
  }

  @Test
  fun signOutRevokesTheLinkButKeepsTheDeviceIdentity() {
    val code = codeOnly(signOut)
    assertTrue(
      "DesktopPairingStore.clear(locked = false)" in code,
      "clear(locked = false) revokes the record/token but keeps the device key the phone recognizes",
    )
    assertFalse("locked = true" in code, "locking would force the phone to re-pair from scratch")
    assertTrue("DesktopLinkSync.reset()" in code, "stale sync progress must not leak into the next link")
  }

  @Test
  fun signOutIsNonDestructive() {
    val code = codeOnly(signOut)
    assertFalse(
      "apiDeleteUser" in code,
      "sign-out keeps the local profile so the same phone can re-authorize without losing its mirror",
    )
    assertFalse("File(" in code, "sign-out must not touch the database or sync files on disk")
  }

  @Test
  fun relinkRestartsChatForTheRetainedProfile() {
    val code = codeOnly(linkSync)
    assertTrue(
      "chatModel.chatRunning.value != true" in code,
      "a phone authorization after sign-out must notice chat is stopped",
    )
    val stopCheck = code.indexOf("chatModel.chatRunning.value != true")
    val restart = code.indexOf("startChat(active)", stopCheck)
    assertTrue(restart > stopCheck, "the retained-profile branch must restart chat, not only refresh the snapshot")
  }

  @Test
  fun startupAtTheGateSkipsTheRestartChatPrompt() {
    val code = codeOnly(core)
    val gateBranch = code.indexOf("appPreferences.onboardingStage.get() == OnboardingStage.LinkAMobile")
    assertTrue(gateBranch >= 0, "a Mac relaunched at the gate must not start chat behind it")
    val prompt = code.indexOf("startChat().await()", gateBranch)
    assertTrue(prompt > gateBranch, "the gate branch must precede (and bypass) the restart-chat prompt")
    val window = code.substring(gateBranch, prompt)
    assertTrue(
      "chatRunning.value = false" in window,
      "no session may run while the scan gate is on screen",
    )
  }

  @Test
  fun settingsRowOffersSignOutBeforeQuit() {
    val code = codeOnly(settingsView)
    val signOutRow = code.indexOf("MR.strings.shell_sign_out")
    val quitRow = code.indexOf("MR.strings.tray_quit")
    assertTrue(signOutRow >= 0, "the Settings page must offer the sign-out row")
    assertTrue(quitRow >= 0, "the quit row must still render")
    assertTrue(signOutRow < quitRow, "sign-out belongs above Quit, matching the destructive-action order")
    assertTrue(
      "DesktopSignOut.requestSignOut()" in code,
      "the row must reach the detached-scope entry point (a remembered scope dies with the closed modal)",
    )
  }
}
