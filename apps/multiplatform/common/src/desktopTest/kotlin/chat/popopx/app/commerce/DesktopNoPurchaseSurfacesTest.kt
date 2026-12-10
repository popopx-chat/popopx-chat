package chat.popopx.app.commerce

import chat.popopx.common.views.commerce.entPlanPurchaseAllowed
import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Desktop sells nothing: buying and renewing a membership happen in the phone apps. These tests
// pin the whole desktop commerce surface as display-only — the entitlement page's plan section,
// the badge shop, the expiry strip and the blocked alert — while the balance, redeem and gift-card
// minting remain. Balances stay visible; no checkout call is reachable from any of them.

class DesktopNoPurchaseSurfacesTest {
  @Test
  fun theSharedPredicateRefusesPurchasesOnDesktop() {
    assertFalse(entPlanPurchaseAllowed(), "the desktop test target is a desktop build: purchase must be off")
  }

  @Test
  fun entitlementPlanSectionIsHintOnlyOnDesktop() {
    val code = codeOnly(repoSource("chat/popopx/common/views/commerce/PopopxEntitlementView.kt"))
    val guard = code.indexOf("if (!entPlanPurchaseAllowed())")
    assertTrue(guard >= 0, "the plan section must branch on the shared purchase predicate")
    val callAt = code.indexOf("EntPlan(")
    val defAt = code.indexOf("private fun EntPlan(")
    assertTrue(callAt >= 0 && defAt > callAt, "the plan row helper is defined after its single call")
    assertTrue(callAt > guard, "the only EntPlan call must sit behind the purchase guard")
    assertTrue(
      code.indexOf("EntPlan(", callAt + 1) == defAt + "private fun ".length &&
        code.indexOf("EntPlan(", defAt + "private fun ".length + 1) == -1,
      "exactly one call site: a second plan row would render outside the guard",
    )
    assertTrue(code.indexOf("purchase(period)") > guard, "the checkout confirm must sit behind the guard")
    val hint = code.indexOf("ent_plan_mobile_only_hint", guard)
    assertTrue(hint in (guard + 1) until callAt, "the guarded branch is the neutral hint text")
  }

  @Test
  fun badgeShopOnDesktopIsRedeemOnly() {
    val badges = codeOnly(repoSource("chat/popopx/common/views/badges/BadgesSupportPopopxView.kt"))
    val desk = badges.indexOf("if (appPlatform.isDesktop)")
    assertTrue(desk >= 0, "the badges shop must branch on the desktop platform")
    val elseAt = badges.indexOf("} else if (badgeStoreAvailable)", desk)
    assertTrue(elseAt > desk, "the desktop branch ends before the phone store branch")
    val branch = badges.substring(desk, elseAt)
    assertTrue("ent_plan_mobile_only_hint" in branch, "desktop shows the neutral mobile-only hint")
    assertTrue("RedeemCodeButton(" in branch, "paste-code redeem stays available on desktop")
    assertFalse("ChooseLevelButton(" in branch, "no plan shop renders on desktop")
    assertFalse("BuyInBrowser" in branch, "no browser checkout renders on desktop")
    assertFalse("PayWithTokens" in branch, "no token checkout renders on desktop")
  }

  @Test
  fun expiryStripLeadsToTheReadOnlyPageNotToRenew() {
    val banner = codeOnly(repoSource("chat/popopx/common/views/chatlist/PopopxMembershipBanner.kt"))
    assertFalse(
      "stringResource(copy.cta)" in banner,
      "the desktop strip must not label its way into checkout with Renew/Activate",
    )
    assertTrue("MR.strings.ent_title" in banner, "the strip names the destination: the badge page itself")
  }

  @Test
  fun blockedAlertConfirmsWithTheNeutralLabelOnDesktop() {
    val gate = codeOnly(repoSource("chat/popopx/common/commerce/PopopxMembershipGate.kt"))
    assertTrue(
      "if (entPlanPurchaseAllowed()) copy.cta else MR.strings.ent_title" in gate,
      "the desktop alert must not offer a Renew CTA; it opens the read-only page",
    )
  }

  @Test
  fun theNeutralHintIsLinkFreeInEveryShippedLocale() {
    val locales = listOf("base", "zh-rCN", "ar", "ko", "pt-rBR")
    for (locale in locales) {
      val text = File(mokoResourcesRoot(), "$locale/strings.xml").readText()
      val key = "name=\"ent_plan_mobile_only_hint\""
      assertTrue(key in text, "$locale is missing the neutral mobile-only hint")
      val value = text.substringAfter(key).substringAfter('>').substringBefore("</string>")
      assertFalse("free trial" in value.lowercase(), "$locale hint must not advertise a trial: $value")
      assertFalse("http" in value, "$locale hint must stay link-free (no hardcoded domain): $value")
    }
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
