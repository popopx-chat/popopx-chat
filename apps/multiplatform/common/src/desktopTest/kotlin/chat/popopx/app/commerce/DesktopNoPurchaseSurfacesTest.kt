package chat.popopx.app.commerce

import chat.popopx.common.views.commerce.entPlanPurchaseAllowed
import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Desktop is a 100% read-only mirror: buying, renewing, topping up, minting gift cards and
// redeeming codes all happen in the phone apps. These tests pin every desktop commerce surface as
// display-only — the entitlement page's plan/redeem/mint sections, the badge shop, the "+" panel's
// gift cells, the profile centre rows — while balance, badge days, ledger and the synced gift-card
// table remain visible. No write call is reachable from any of them.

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
  fun badgeShopOnDesktopIsHintOnly() {
    val badges = codeOnly(repoSource("chat/popopx/common/views/badges/BadgesSupportPopopxView.kt"))
    val desk = badges.indexOf("if (appPlatform.isDesktop)")
    assertTrue(desk >= 0, "the badges shop must branch on the desktop platform")
    val elseAt = badges.indexOf("} else if (badgeStoreAvailable)", desk)
    assertTrue(elseAt > desk, "the desktop branch ends before the phone store branch")
    val branch = badges.substring(desk, elseAt)
    assertTrue("ent_plan_mobile_only_hint" in branch, "desktop shows the neutral mobile-only hint")
    assertFalse("RedeemCodeButton(" in branch, "code redemption is phone-only: no redeem button on desktop")
    assertFalse("ChooseLevelButton(" in branch, "no plan shop renders on desktop")
    assertFalse("BuyInBrowser" in branch, "no browser checkout renders on desktop")
    assertFalse("PayWithTokens" in branch, "no token checkout renders on desktop")
  }

  @Test
  fun theWalletWritePanelsAreMobileOnly() {
    val code = codeOnly(repoSource("chat/popopx/common/views/commerce/PopopxEntitlementView.kt"))
    val guard = code.indexOf("if (entPlanPurchaseAllowed()) {")
    assertTrue(guard >= 0, "the redeem/mint block must branch on the shared write predicate")
    val mirrorAt = code.indexOf("EntGiftCardMirror(vault)", guard + 1)
    assertTrue(mirrorAt > guard, "the desktop branch renders the read-only gift-card mirror")
    val mobile = code.substring(guard, mirrorAt)
    for (marker in listOf(
      "stringResource(MR.strings.ent_redeem_title)",
      "OutlinedTextField(",
      "redeemCurrentInput()",
      "mintBadge(PopopxNodeBadgePeriod.MONTHLY)",
      "mintBadge(PopopxNodeBadgePeriod.ANNUAL)",
      "mintCredit(amount)",
    )) {
      assertTrue(marker in mobile, "the phone branch keeps the write panel element: $marker")
    }
    val guidanceAt = code.indexOf("EntMobileOnlyGuidance()", mirrorAt)
    assertTrue(guidanceAt > mirrorAt, "desktop shows ONE neutral guidance line after the mirror")
    val desk = code.substring(mirrorAt)
    for (marker in listOf(
      "OutlinedTextField(",
      "redeemCurrentInput()",
      "mintBadge(PopopxNodeBadgePeriod.",
      "mintCredit(",
      "exchangeCreditsFor",
    )) {
      assertFalse(marker in desk, "no desktop write entry may render after the guard: $marker")
    }
  }

  @Test
  fun theWalletAndLedgerAreObservableState() {
    val code = codeOnly(repoSource("chat/popopx/common/views/commerce/PopopxEntitlementView.kt"))
    assertTrue(
      "val balance = remember(credits.revision) { credits.balance }" in code,
      "the balance must key on the credits manager's observable revision — a phone snapshot repaints it",
    )
    assertTrue(
      "val entries = remember(credits.revision) { credits.recentEntries }" in code,
      "the ledger must key on the same revision",
    )
    assertTrue(
      "val rows = remember(revision) { vault.vouchers()" in code,
      "the gift-card mirror must key on the vault's observable revision",
    )
    val credits = codeOnly(repoSource("chat/popopx/common/commerce/PopopxCreditsManager.kt"))
    assertTrue("var revision by mutableStateOf(0)" in credits, "the credits revision must be Compose state")
    val vault = codeOnly(repoSource("chat/popopx/common/commerce/PopopxP2PVoucherVault.kt"))
    assertTrue("var revision by mutableStateOf(0)" in vault, "the vault revision must be Compose state")
  }

  @Test
  fun theChatPlusPanelHidesGiftCardsOnDesktop() {
    val plus = codeOnly(repoSource("chat/popopx/common/views/helpers/ChooseAttachmentView.kt"))
    assertTrue(
      "val giftCells = commerceCells && !appPlatform.isDesktop" in plus,
      "both gift-card sheets mint credits: the desktop \"+\" panel must not list them",
    )
    assertTrue(
      "if (giftCells) PlusCell(stringResource(MR.strings.plus_panel_gift_card)" in plus &&
        "if (giftCells) PlusCell(stringResource(MR.strings.plus_panel_credits_gift_card)" in plus,
      "both gift cells gate on the desktop-aware flag",
    )
    assertTrue(
      "if (commerceCells) PlusCell(stringResource(MR.strings.plus_panel_red_packet)" in plus,
      "the red packet is not part of this ruling and stays untouched",
    )
  }

  @Test
  fun theProfileCentreKeepsTheMirrorReadOnly() {
    val me = codeOnly(repoSource("chat/popopx/common/views/me/PopopxMeView.kt"))
    assertTrue(
      "val creditsRevision = runCatching { PopopxCreditsManager.shared.revision }" in me,
      "the wallet row must subscribe to the credits revision so a phone snapshot repaints it",
    )
    assertTrue(
      "remember(startModalCount, vaultRevision)" in me,
      "the vouchers-available count must follow the vault revision",
    )
    assertTrue(
      "if (appPlatform.isDesktop) MR.strings.ent_mint_title else MR.strings.badges_redeem_code_button" in me,
      "desktop relabels the redeem-code row to the mirror's title; phones keep the redeem label",
    )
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
      for (key in listOf("ent_plan_mobile_only_hint", "ent_mobile_only_guidance")) {
        val marker = "name=\"$key\""
        assertTrue(marker in text, "$locale is missing the neutral mobile-only copy: $key")
        val value = text.substringAfter(marker).substringAfter('>').substringBefore("</string>")
        assertFalse("free trial" in value.lowercase(), "$locale/$key must not advertise a trial: $value")
        assertFalse("http" in value, "$locale/$key must stay link-free (no hardcoded domain): $value")
      }
      for (key in listOf(
        "ent_giftcards_empty",
        "ent_giftcards_state_unused",
        "ent_giftcards_state_redeemed",
        "ent_giftcards_state_consumed",
      )) {
        assertTrue("name=\"$key\"" in text, "$locale is missing the gift-card mirror copy: $key")
      }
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
