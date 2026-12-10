package chat.popopx.app.commerce

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// A mint rollback used to surface one generic line for every failure leg, and on a packaged desktop
// the only diagnostic sink was stdout (discarded by a Finder launch). These assertions pin: distinct
// copy for the queue/network leg and the keychain leg, the SMP pin preflight before each one-time
// queue is created, a durable ops-log line per failure, and the sink wiring in the desktop entry.

class DesktopMintFailureMessagingTest {
  @Test
  fun theMintErrorLineNamesTheFailingLeg() {
    val code = codeOnly(repoSource("chat/popopx/common/views/commerce/PopopxEntitlementView.kt"))
    assertTrue(
      "is PopopxBadgeCreditsError.ConnectionUnavailable -> stringResource(MR.strings.ent_mint_error_connection)" in code,
      "the queue/network leg must render its own message, not the generic one",
    )
    assertTrue(
      "is PopopxBadgeCreditsError.KeychainUnavailable -> stringResource(MR.strings.ent_mint_error_keychain)" in code,
      "the keychain leg must render its own message",
    )
  }

  @Test
  fun thePinPreflightRunsBeforeEachQueueCreationAndFailuresAreLogged() {
    val code = codeOnly(repoSource("chat/popopx/common/views/commerce/PopopxEntitlementView.kt"))
    val invites = Regex("createEphemeralInvite\\(\\)").findAll(code).toList()
    assertEquals(2, invites.size, "badge mint and credit mint each open one queue")
    for (invite in invites) {
      val alignAt = code.lastIndexOf("PopopxSmpTablePinRepair.align()", invite.range.first)
      assertTrue(alignAt >= 0, "a pin preflight must precede the queue invite")
      val lineStart = code.lastIndexOf('\n', alignAt)
      assertTrue(
        "mint " in code.substring(lineStart, invite.range.first),
        "the preflight must sit inside the mint flow, on a line that names the mint",
      )
    }
    assertTrue(
      Regex("PopopxOpsLog\\.log\\(").findAll(code).count() >= 4,
      "each mint leg needs durable log lines (preflight, invite failure, error class)",
    )
  }

  @Test
  fun theDesktopEntryPointInstallsTheDurableSink() {
    val main = codeOnly(repoSource("desktop/src/jvmMain/kotlin/chat/popopx/desktop/Main.kt"))
    assertTrue(
      "PopopxOpsLog.install { logDesktopEvent(" in main,
      "the ops log must land in the durable desktop log, not only stdout",
    )
  }

  @Test
  fun theNewMintMessagesAreTranslatedAndPlaceholderSafe() {
    val locales = listOf("base", "zh-rCN", "ar", "ko", "pt-rBR")
    for (locale in locales) {
      val text = File(mokoResourcesRoot(), "$locale/strings.xml").readText()
      for (key in listOf("ent_mint_error_connection", "ent_mint_error_keychain")) {
        val marker = "name=\"$key\""
        assertTrue(marker in text, "$locale is missing $key")
        val value = text.substringAfter(marker).substringAfter('>').substringBefore("</string>")
        assertFalse("%" in value, "$locale $key must stay placeholder-free: $value")
        assertFalse("http" in value, "$locale $key must not hardcode a domain: $value")
      }
    }
  }

  @Test
  fun theMintFlowLetsTheSignatureLayerRepairItsKey() {
    // The field wedge: the stored signing-key row exists but never decrypts, and the mint flow used to
    // pre-guard on hasSigningKey() — which never mints — so the device could never recover. Both mint
    // legs must read-or-mint through the signature layer, the same contract every other signer uses.
    val view = codeOnly(repoSource("chat/popopx/common/views/commerce/PopopxEntitlementView.kt"))
    assertEquals(
      2,
      Regex("val publicKey = signing\\.localPublicKeyBase64URL\\(\\)").findAll(view).count(),
      "both mint legs must read-or-mint through the signature layer",
    )
    assertFalse(
      "hasSigningKey()" in view,
      "a non-minting guard never repairs an unreadable stored key — it refuses forever",
    )
    val signature = codeOnly(repoSource("chat/popopx/common/commerce/PopopxCommerceSignature.kt"))
    assertTrue(
      "PopopxEcoSecrets.hasStoredRows(ACCOUNT_SIGNING_KEY, defaults)" in signature,
      "the repair must tell an unreadable row apart from a first-use mint",
    )
    assertTrue(
      "PopopxOpsLog.log(\"signing key: stored rows unreadable" in signature,
      "replacing an unreadable identity must leave a durable log line",
    )
    assertTrue(
      "check.contentEquals(candidate)" in signature,
      "a freshly written row must be proven by reading the scalar back",
    )
  }

  @Test
  fun theMintedCodeIsPresentedAsTheSharedCardFace() {
    // Field report 2026-12-10: minting in the entitlement view showed the「已铸造」line and nothing
    // else — the result was an inline panel below the fold with the code clamped to three lines and
    // the QR plate pushed out of view. The result must be the shared presenter (modal card face,
    // full selectable code), handed the code this view already signed — a null pre-minted code would
    // make the presenter mint a second code for the same voucher and record a second digest.
    val view = codeOnly(repoSource("chat/popopx/common/views/commerce/PopopxEntitlementView.kt"))
    assertEquals(
      2,
      Regex("PopopxGiftCardPresenter\\(").findAll(view).count(),
      "both mint legs must present the shared gift-card presenter",
    )
    assertEquals(
      2,
      Regex("preMintedCode = code").findAll(view).count(),
      "the signed code must travel into the presenter on both legs",
    )
    assertFalse(
      "EntMintedPanel" in view,
      "the inline panel was the defect: below the fold, code clamped to three lines",
    )
    val sheet = codeOnly(repoSource("chat/popopx/common/views/commerce/PopopxGiftBadgeCardSheet.kt"))
    assertTrue(
      "preMintedCode: String? = null" in sheet,
      "the presenter needs the pre-minted-code seam the entitlement view feeds",
    )
    assertTrue(
      "mutableStateOf(preMintedCode)" in sheet,
      "the presenter must seed its code from the caller's, not mint again",
    )
  }

  private fun repoSource(moduleRelative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(
        File(dir, "apps/multiplatform/common/src/commonMain/kotlin/$moduleRelative"),
        File(dir, "common/src/commonMain/kotlin/$moduleRelative"),
        File(dir, "src/commonMain/kotlin/$moduleRelative"),
        File(dir, "apps/multiplatform/$moduleRelative"),
        File(dir, moduleRelative),
      )) {
        if (candidate.isFile) return candidate.readText()
      }
      dir = dir.parentFile
    }
    error("source not found from ${File("").absolutePath}: $moduleRelative")
  }

  private fun mokoResourcesRoot(): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(
        File(dir, "apps/multiplatform/common/src/commonMain/moko-resources"),
        File(dir, "common/src/commonMain/moko-resources"),
        File(dir, "src/commonMain/moko-resources"),
      )) {
        if (candidate.isDirectory) return candidate
      }
      dir = dir.parentFile
    }
    error("moko-resources not found from ${File("").absolutePath}")
  }

  private fun codeOnly(text: String): String =
    text.lines().filterNot { line ->
      val t = line.trimStart()
      t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
    }.joinToString("\n")
}
