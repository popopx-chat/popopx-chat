package chat.popopx.app.commerce

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// The Me tab's assets card is shared with Android, which still sells: only the desktop branch loses
// the primary renew/buy button and the top-up row, replaced by the neutral mobile-only hint. These
// source-level assertions guard exactly the regression the Mac screenshots showed — a purchase
// entry point reappearing on macOS — while pinning that phones keep both.

class DesktopMeAssetsGatingTest {
  @Test
  fun theAssetsCardHidesTheRenewButtonAndTopUpRowOnDesktop() {
    val code = codeOnly(repoSource("chat/popopx/common/views/me/PopopxMeView.kt"))
    val start = code.indexOf("private fun MeAssetsCard(")
    assertTrue(start >= 0, "MeAssetsCard must exist")
    val end = code.indexOf("\n@Composable", start)
    assertTrue(end > start, "the card function must be followed by the next composable")
    val card = code.substring(start, end)

    val deskAt = card.indexOf("if (appPlatform.isDesktop)")
    assertTrue(deskAt >= 0, "the assets card must branch on the desktop platform")
    val elseAt = card.indexOf("} else {", deskAt)
    assertTrue(elseAt > deskAt, "the desktop branch must keep an else for the phone path")
    val branch = card.substring(deskAt, elseAt)
    assertTrue("ent_plan_mobile_only_hint" in branch, "desktop shows the neutral mobile-only hint")
    assertTrue("me_badge_renew" !in branch && "me_badge_buy" !in branch, "no renew/buy CTA inside the desktop branch")
    assertTrue("PopopxPrimaryButton(" !in branch, "no primary purchase button inside the desktop branch")

    val renewAt = card.indexOf("me_badge_renew")
    assertTrue(renewAt > elseAt, "phones keep the renew/buy CTA")

    val topupGuard = card.indexOf("creditsEnabled && !appPlatform.isDesktop")
    assertTrue(topupGuard >= 0, "the top-up row must be gated off on desktop")
    val topupAt = card.indexOf("me_topup_credits")
    assertTrue(topupAt > topupGuard, "the top-up row must sit behind the desktop guard")
    assertEquals(1, Regex("me_topup_credits").findAll(card).count(), "exactly one top-up row site")

    assertTrue("me_credits_wallet" in card, "the wallet balance row stays visible as read-only display")
  }

  private fun repoSource(moduleRelative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(
        File(dir, "apps/multiplatform/common/src/commonMain/kotlin/$moduleRelative"),
        File(dir, "common/src/commonMain/kotlin/$moduleRelative"),
        File(dir, "src/commonMain/kotlin/$moduleRelative"),
      )) {
        if (candidate.isFile) return candidate.readText()
      }
      dir = dir.parentFile
    }
    error("source not found from ${File("").absolutePath}: $moduleRelative")
  }

  private fun codeOnly(text: String): String =
    text.lines().filterNot { line ->
      val t = line.trimStart()
      t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
    }.joinToString("\n")
}
