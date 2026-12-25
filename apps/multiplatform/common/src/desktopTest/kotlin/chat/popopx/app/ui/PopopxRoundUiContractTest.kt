package chat.popopx.app.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.unit.dp
import chat.popopx.common.ui.glass.PopopxGlassStyle
import chat.popopx.common.ui.theme.PopopxRadiusCard
import chat.popopx.common.ui.theme.PopopxRadiusSheet
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Source and token contracts for the round that unifies Glisse glass, root layer order, flavor
 * isolation, touch targets, single-flight forms and the six iOS-parity flows. Every scanner has a
 * positive control so a broken regex cannot pass as "clean".
 */
class PopopxRoundUiContractTest {
  private fun repoFile(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(File(dir, "apps/multiplatform/$relative"), File(dir, relative))) {
        if (candidate.isFile) return candidate
      }
      dir = dir.parentFile
    }
    error("$relative not found walking up from ${System.getProperty("user.dir")}")
  }

  private fun repoDir(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(File(dir, "apps/multiplatform/$relative"), File(dir, relative))) {
        if (candidate.isDirectory) return candidate
      }
      dir = dir.parentFile
    }
    error("$relative not found walking up from ${System.getProperty("user.dir")}")
  }

  private fun stripKotlinComments(text: String): String = text
    .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
    .replace(Regex("//[^\n]*"), " ")

  private fun stripped(relative: String): String =
    stripKotlinComments(repoFile(relative).readText())

  private fun productionKotlin(): List<File> =
    listOf("common/src/commonMain", "common/src/androidMain", "android/src/main", "android/src/foss", "android/src/play")
      .map { repoDir(it) }
      .filter { it.isDirectory }
      .flatMap { it.walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }

  private val fiveLocales = listOf("base", "zh-rCN", "ar", "ko", "pt-rBR")

  private val touchSizeRegex = Regex(
    "\\.(?:width|height|requiredWidth|requiredHeight|size|requiredSize)\\(\\s*([0-9]+(?:\\.[0-9]+)?)\\.dp\\s*\\)"
  )

  private fun sub48TouchSizes(code: String): List<Double> =
    touchSizeRegex.findAll(code)
      .mapNotNull { it.groupValues[1].toDoubleOrNull() }
      .filter { it < 48.0 }
      .toList()

  /** Balanced-parenthesis extraction of only an `IconButton(...)` / `IconToggleButton(...)` argument list. */
  private fun iconButtonArgumentLists(code: String): List<String> {
    val out = mutableListOf<String>()
    val marker = Regex("(?<![A-Za-z0-9_])Icon(?:Toggle)?Button\\s*\\(")
    var cursor = 0
    while (true) {
      val match = marker.find(code, cursor) ?: break
      val open = code.indexOf('(', match.range.first)
      var depth = 0
      var i = open
      var inString = false
      var escaped = false
      var closed = -1
      while (i < code.length) {
        val ch = code[i]
        if (inString) {
          if (escaped) escaped = false
          else if (ch == '\\') escaped = true
          else if (ch == '"') inString = false
        } else {
          if (ch == '"') inString = true
          else if (ch == '(') depth += 1
          else if (ch == ')') {
            depth -= 1
            if (depth == 0) {
              closed = i
              break
            }
          }
        }
        i += 1
      }
      if (closed < 0) break
      out.add(code.substring(open + 1, closed))
      cursor = closed + 1
    }
    return out
  }

  @Test
  fun glisseMaterialScaleAndFallbackStayWired() {
    assertEquals(48.dp, PopopxSize.hitTarget)
    assertEquals(48.dp, PopopxSize.button)
    assertEquals(16.dp, PopopxRadiusCard)
    assertEquals(20.dp, PopopxRadiusSheet)
    assertEquals(16.dp, PopopxSpace.m)

    val fill = Color.White.copy(alpha = 0.60f)
    val fallback = Color.Black.copy(alpha = 0.90f)
    val style = PopopxGlassStyle(
      fill = fill,
      fallback = fallback,
      blur = 16.dp,
      rimShine = 0.30f,
      edge = Color.Black.copy(alpha = 0.12f),
      shadow = Color.Black.copy(alpha = 0.10f),
      topLitRim = true,
    )
    assertEquals(fill.compositeOver(fallback), style.opaqueFill, "opaque fallback must composite the wash over its frost")

    val glisse = stripped("common/src/commonMain/kotlin/chat/popopx/common/ui/glass/PopopxGlisse.kt")
    for (name in listOf("fun GlisseGlassCard", "fun CommerceSurface", "fun GlissePillBadge", "fun GlisseActionButton")) {
      assertTrue(name in glisse, "missing Glisse primitive $name")
    }
    assertTrue("PopopxSize.hitTarget" in glisse, "GlisseActionButton must use the shared 48dp hit target token")

    val glass = stripped("common/src/commonMain/kotlin/chat/popopx/common/ui/glass/PopopxGlass.kt")
    for (tier in listOf("Clear", "Regular", "Tinted", "Elevated")) {
      assertTrue(Regex("\\b$tier\\b").containsMatchIn(glass), "missing glass tier $tier")
    }
    for (token in listOf("PopopxGlassSurface(", "BlurEffect", "shadow(4.dp", "shadow(16.dp", "popopxGlassRim", "opaqueFill")) {
      assertTrue(token in glass, "missing glass material token $token")
    }
    assertTrue("if (!appPlatform.isAndroid)" in glass, "desktop legacy tier branch must stay intact")
  }

  @Test
  fun rootLayersZOrderInsetsSecurityAndDesktopLockStayWired() {
    val app = stripped("common/src/commonMain/kotlin/chat/popopx/common/App.kt")
    val mainIndex = app.indexOf("MainScreen()")
    val lockIndex = app.indexOf("PopopxAppLockOverlayHost()")
    val desktopIndex = app.indexOf("DesktopSessionLockOverlay(")
    assertTrue(mainIndex >= 0 && lockIndex > mainIndex, "lock overlay must mount above MainScreen")
    assertTrue(desktopIndex > lockIndex, "desktop session lock must be the topmost root layer")
    assertEquals(1, Regex("PopopxAppLockOverlayHost\\(\\)").findAll(app).count())
    assertEquals(1, Regex("DesktopSessionLockOverlay\\(").findAll(app).count())
    assertTrue("PopopxDesktopSessionLock.isLocked" in app)
    for (token in listOf(
      "WindowInsets.safeDrawing", "WindowInsets.displayCutout", "WindowInsets.waterfall",
      "WindowInsets.mandatorySystemGestures", "consumeWindowInsets", "statusBarsPadding()",
    )) {
      assertTrue(token in app, "root App.kt missing edge-to-edge safe-area token $token")
    }

    val tabs = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/tabs/PopopxMainTabView.kt")
    for (token in listOf(
      "WindowInsets.navigationBars.asPaddingValues()", "windowInsetsBottomHeight(WindowInsets.navigationBars)",
      ".background(PopopxSurface)", ".background(PopopxSeparator)", "PopopxSize.hitTarget",
    )) {
      assertTrue(token in tabs, "bottom bar missing opaque token $token")
    }
    for (glass in listOf(
      ".popopxGlassBackdrop(", "PopopxGlassSurface(", "rememberGraphicsLayer", "PopopxGlassTier",
    )) {
      assertFalse(glass in tabs, "bottom bar must be opaque, not glass: $glass")
    }
    val chat = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/chat/ChatView.kt")
    assertTrue(".navigationBarsPadding()" in chat)
    assertTrue(".imePadding()" in chat)

    val lock = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/remote/DesktopSessionLockView.kt")
    assertTrue(Regex("BackHandler\\s*\\(\\s*enabled\\s*=\\s*true\\s*\\)\\s*\\{\\s*\\}").containsMatchIn(lock), "lock must swallow Back")
    for (token in listOf("PopopxDesktopSessionLock.durationText", "GlissePillBadge", "AlertDialog(", "disconnectDesktop", "ModalManager.closeAllModalsEverywhere()")) {
      assertTrue(token in lock, "desktop session lock missing $token")
    }

    val activity = stripped("android/src/main/java/chat/popopx/app/MainActivity.kt")
    assertTrue("WindowManager.LayoutParams.FLAG_SECURE" in activity)
    assertTrue("privacyProtectScreen.get()" in activity)
    val appFile = stripped("android/src/main/java/chat/popopx/app/PopopxApp.kt")
    assertTrue("androidApplyScreenProtection" in appFile)
    assertTrue("window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)" in appFile)

    val antiTheft = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/PopopxAntiTheftSettingsView.kt")
    assertTrue("DisposableEffect(Unit)" in antiTheft)
    assertTrue("platform.androidApplyScreenProtection(true)" in antiTheft)
  }

  @Test
  fun startupPreloadsDurableDedupLedgerBeforeReceivePipelines() {
    val popopxApp = stripped("android/src/main/java/chat/popopx/app/PopopxApp.kt")
    val tmpWipe = popopxApp.indexOf("tmpDir.deleteRecursively()")
    val preload = popopxApp.indexOf("PopopxSharedMessageDeduplicator.shared.preload()")
    val smpStart = popopxApp.indexOf("initChatControllerOnStart()")
    assertTrue(tmpWipe >= 0 && preload > tmpWipe, "PopopxApp must preload the ledger after tmpDir cleanup")
    assertTrue(smpStart > preload, "PopopxApp must preload the ledger before starting the SMP receive path")

    val app = stripped("common/src/commonMain/kotlin/chat/popopx/common/App.kt")
    val meshPreload = app.indexOf("PopopxSharedMessageDeduplicator.shared.preload()")
    val ingressStart = app.indexOf("PopopxDirectMeshIngress.shared.start()")
    assertTrue(meshPreload >= 0 && ingressStart > meshPreload, "mesh startup must preload the ledger before BLE ingress")

    val api = stripped("common/src/commonMain/kotlin/chat/popopx/common/model/PopopxAPI.kt")
    val receiver = api.indexOf("private fun startReceiver()")
    val receiverPreload = api.indexOf("PopopxSharedMessageDeduplicator.shared.preload()", receiver)
    val receiverJob = api.indexOf("receiverJob = CoroutineScope", receiver)
    assertTrue(
      receiver >= 0 && receiverPreload > receiver && receiverJob > receiverPreload,
      "SMP receiver must preload the ledger before launching",
    )
  }

  @Test
  fun flavorIsolationKeepsBillingAndStoreCopyApart() {
    val gradle = repoFile("android/build.gradle.kts").readText()
    val billingLine = gradle.lines().firstOrNull { "billing:9.1.0" in it }
    assertTrue(billingLine != null && "playImplementation" in billingLine, "Play Billing 9.1.0 must be play-only")
    assertFalse(gradle.lines().any { "fossImplementation" in it && "billing" in it })

    val play = stripped("android/src/play/java/chat/popopx/app/PlayStore.kt")
    val foss = stripped("android/src/foss/java/chat/popopx/app/PlayStore.kt")
    assertTrue("PopopxBillingChannel.GOOGLE_PLAY" in play)
    assertTrue("PopopxBillingChannel.VOUCHER" in foss)
    assertFalse("PopopxBillingChannel.GOOGLE_PLAY" in foss)

    val membership = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/commerce/PopopxMembershipViews.kt")
    val lane = Regex("val externalLane = admission\\.externalLane && channel == PopopxBillingChannel\\.VOUCHER")
    assertTrue(lane.findAll(membership).count() >= 2, "all voucher paywall lanes must be gated by the externalLane decision")
    assertTrue("PopopxBotTierCards(" in membership)
    assertTrue("PopopxBotSku.badgeTiers" in membership)
    assertTrue("if (PopopxBillingGateway.channel != PopopxBillingChannel.VOUCHER) return" in membership)
    assertTrue(Regex("if\\s*\\(externalLane\\)\\s*\\{").findAll(membership).count() >= 2)

    val commerce = stripped("common/src/commonMain/kotlin/chat/popopx/common/commerce/PopopxBotCommerce.kt")
    assertTrue("val badgeTiers: List<PopopxBotSku> = listOf(BADGE_MONTHLY, BADGE_ANNUAL)" in commerce)
    assertTrue("BADGE_QUARTERLY" in commerce && "BADGE_LIFETIME" in commerce, "legacy SKUs must stay parseable for old orders")
    assertTrue("BADGE_MONTHLY(\"com.popopx.badge.node.monthly\", PopopxNodeBadgePeriod.MONTHLY, null, \"\$6.99\")" in commerce)
    assertTrue("BADGE_ANNUAL(\"com.popopx.badge.node.annual\", PopopxNodeBadgePeriod.ANNUAL, null, \"\$49.99\")" in commerce)

    val xmlComment = Regex("<!--[\\s\\S]*?-->")
    val playUnavailable = Regex("(?i)Google Play[^<]{0,60}(?:not available|unavailable)")
    for (locale in fiveLocales) {
      val code = xmlComment.replace(repoFile("common/src/commonMain/moko-resources/$locale/strings.xml").readText(), " ")
      assertFalse("Google Play 商店不可用" in code, "$locale carries Play-unavailable copy")
      assertFalse(playUnavailable.containsMatchIn(code), "$locale carries Play-unavailable copy")
    }
  }

  @Test
  fun touchTargetsAreAtLeast48DpAcrossProduction() {
    val probe = "IconButton(modifier = Modifier.size(18.dp), onClick = {}) { Icon(x, null, Modifier.size(12.dp)) }"
    assertEquals(listOf(18.0), iconButtonArgumentLists(probe).single().let(::sub48TouchSizes))
    assertEquals(
      listOf(44.0),
      iconButtonArgumentLists("IconButton(Modifier.requiredSize(44.dp), onClick = {}) {}").single().let(::sub48TouchSizes),
    )
    assertTrue(
      iconButtonArgumentLists("IconButton(onClick = {}, modifier = Modifier.size(48.dp)) { Icon(x, null, Modifier.size(12.dp)) }")
        .single().let(::sub48TouchSizes).isEmpty(),
    )

    val files = productionKotlin()
    assertTrue(files.size > 100, "source liveness: ${files.size}")
    for (file in files) {
      val code = stripKotlinComments(file.readText())
      for (args in iconButtonArgumentLists(code)) {
        val small = sub48TouchSizes(args)
        assertTrue(small.isEmpty(), "${file.path} IconButton hit area below 48dp: $small in $args")
      }
    }

    val controls = stripped("common/src/commonMain/kotlin/chat/popopx/common/ui/components/PopopxControls.kt")
    val sharedTargets = Regex("heightIn\\(min = PopopxSize\\.hitTarget\\)").findAll(controls).count()
    assertTrue(sharedTargets >= 5, "shared controls must use the 48dp target token: $sharedTargets")

    val sendMsg = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/chat/SendMsgView.kt")
    val sendTargets = Regex("requiredSize\\(PopopxSize\\.hitTarget\\)").findAll(sendMsg).count()
    assertTrue(sendTargets >= 2, "composer icon buttons must use the 48dp target token: $sendTargets")
  }

  @Test
  fun singleFlightAndInlineValidationStayWired() {
    val pay = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/commerce/PopopxBotPaymentSheet.kt")
    assertTrue(Regex("if\\s*\\(actionBusy\\)\\s*return@PopopxSecondaryButton").findAll(pay).count() >= 2)
    assertTrue(Regex("if\\s*\\(actionBusy\\)\\s*return@GlisseActionButton").containsMatchIn(pay))
    assertTrue("enabled = !actionBusy" in pay)
    assertTrue("GlisseActionButton(" in pay)

    val redeem = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/badges/BadgesRedeemCodeView.kt")
    assertTrue("if (submitting.value) return" in redeem)
    assertTrue("background(MaterialTheme.colors.error.copy(alpha = 0.12f)" in redeem)
    val errorIndex = redeem.indexOf("inlineError?.let")
    val submitIndex = redeem.indexOf("SubmitButton(enabled = canonicalCode.value != null && !submitting.value")
    assertTrue(errorIndex >= 0 && submitIndex > errorIndex, "inline redeem error must render directly above submit")

    val connect = stripped("common/src/commonMain/kotlin/chat/popopx/common/business/PopopxBusinessConnectSheet.kt")
    assertTrue("if (phase is Phase.Busy || phase is Phase.Verified) return" in connect)
    assertTrue("phase = Phase.Busy" in connect)
    assertTrue("if (confirming) return" in connect)
    assertTrue("confirming = true" in connect)
    assertTrue("loading = current is Phase.Busy" in connect)
    val bizError = connect.indexOf("bizErrorString(current.code)")
    val connectButton = connect.indexOf("loading = current is Phase.Busy")
    assertTrue(bizError >= 0 && bizError < connectButton, "connect failure bar must sit above the action button")

    val antiTheft = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/PopopxAntiTheftSettingsView.kt")
    assertTrue("if (busy) return" in antiTheft)
    assertTrue("manager.setBothPins" in antiTheft)
    val pinFeedback = antiTheft.indexOf("AntiTheftCallout(feedback!!, danger = true)")
    val pinButton = antiTheft.indexOf("text = stringResource(MR.strings.at_pin_write_button)")
    assertTrue(pinFeedback >= 0 && pinButton > pinFeedback, "PIN validation bar must sit directly above the submit button")
    assertTrue("enabled = !busy" in antiTheft)

    val myBiz = stripped("common/src/commonMain/kotlin/chat/popopx/common/business/PopopxMyBusinessView.kt")
    assertTrue("busyDisconnectId" in myBiz)
    assertTrue("disconnectBusy" in myBiz)
    assertTrue("disconnectBestEffort" in myBiz)
  }

  @Test
  fun desktopPairingEntryAndEndpointHintStayWired() {
    val chatList = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/chatlist/ChatListView.kt")
    assertTrue("PopopxScanRouter.isDesktopPairingInvitation(uri)" in chatList)
    assertTrue("ConnectDesktopView(" in chatList)
    assertTrue("initialAddress = uri" in chatList)

    val newChat = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/newchat/NewChatView.kt")
    assertTrue("is PopopxScannedPayload.RemoteCtrl" in newChat)
    assertTrue("initialAddress = payload.text" in newChat)

    val router = stripped("common/src/commonMain/kotlin/chat/popopx/common/model/PopopxScanRouter.kt")
    assertTrue("xrcp:/" in router)
    assertTrue("desktopEndpoint" in router)

    val connect = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/remote/ConnectDesktopView.kt")
    assertTrue("PopopxScanRouter.desktopEndpoint(addr)" in connect)
    assertTrue("remoteCtrlAttemptedEndpoint.value" in connect)
    assertTrue("remote_ctrl_connection_stopped_desc_named" in connect)
  }

  @Test
  fun sixCoreFlowsStayWiredInProduction() {
    val ai = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/localai/PopopxAiEngineView.kt")
    for (token in listOf("sortedBy", "POCKET_MODEL_ID", "GlisseGlassCard", "ai_engine_retry", "onClick = onDownload")) {
      assertTrue(token in ai, "AI engine view missing $token")
    }

    val whisper = stripped("common/src/commonMain/kotlin/chat/popopx/common/copilot/PopopxEcoWhisperBar.kt")
    for (token in listOf(
      "PopopxWhisperBarCollapse.Saver", "rememberSaveable(sessionKey",
      "PopopxEcoWhisperBarFoldedRow(onExpand = { collapse.expand() })", "collapse.collapse()",
      "LaunchedEffect(composerFocusSignal)", "collapse.onComposerFocus()", ".animateContentSize()",
    )) {
      assertTrue(token in whisper, "whisper bar missing $token")
    }
    val chatComposer = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/chat/ComposeView.kt")
    assertTrue("PopopxEcoWhisperBar(" in chatComposer)
    assertTrue("composerFocusSignal = composerFocusSignal" in chatComposer)
    assertEquals(
      2,
      Regex("onMessageFieldFocused = \\{ composerFocusSignal\\+\\+ \\}").findAll(chatComposer).count(),
      "both Android and desktop composer branches must report field focus",
    )

    val cardUi = stripped("common/src/commonMain/kotlin/chat/popopx/common/business/PopopxBusinessCardUi.kt")
    assertTrue("CommerceSurface" in cardUi)
    for (kind in listOf(
      "merchant_profile", "catalog_item", "order_summary", "booking_slot",
      "quote_approval", "ai_task_progress", "after_sales_ticket",
    )) {
      assertTrue(kind in cardUi, "business card UI missing $kind")
    }
    val card = stripped("common/src/commonMain/kotlin/chat/popopx/common/business/PopopxBusinessCard.kt")
    for (token in listOf("PopopxBusinessSchema.CARD", "DIGITAL_FULFILLMENT_TYPES", "EXTERNAL_PAYMENT_KEYS", "compliance_external_payment")) {
      assertTrue(token in card, "business card decoder missing $token")
    }
    val link = repoFile("common/src/commonMain/kotlin/chat/popopx/common/business/PopopxBusinessLink.kt").readText()
    assertTrue("popopx://service/" in link)
    assertTrue("const val CARD = \"popopx.business.card.v1\"" in link)
    assertTrue("bct_" in link)
    assertTrue("showMyBusinessPage()" in stripped("common/src/commonMain/kotlin/chat/popopx/common/views/me/PopopxMeView.kt"))

    val cards = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/commerce/PopopxCommerceCards.kt")
    assertTrue("showPopopxBotPaymentSheet(invoice)" in cards)
    assertTrue("PopopxBotInvoice.PREFIX" in cards)
    assertTrue("PopopxBotOrderRequestCard" in cards)
    assertTrue("invoice.paymentChannels.isEmpty()" in cards)
    val invoice = stripped("common/src/commonMain/kotlin/chat/popopx/common/commerce/PopopxBotInvoice.kt")
    assertTrue("PREFIX = \"POPOPX order created\"" in invoice)
    assertTrue("ORDER_CARD_MARKER = \"POPOPX_ORDER_CARD\"" in invoice)
    assertTrue("payment_channels" in invoice)
    val payment = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/commerce/PopopxBotPaymentSheet.kt")
    for (token in listOf(
      "BotPayMethodTabs(", "BotPaymentChannelTabs(", "PaymentQrPlate(", "PopopxBotPaymentChannel",
      "invoice.paymentChannels", "activeChannel.qrUri", "activeChannel.copyText()",
      "commerce_bot_pay_title", "commerce_bot_pay_checkout", "LocalUriHandler",
    )) {
      assertTrue(token in payment, "native payment sheet missing $token")
    }

    val antiTheft = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/PopopxAntiTheftSettingsView.kt")
    for (token in listOf(
      "if (!manager.mnemonicConfigured) regenerate()", "words.joinToString(\" \")",
      "ic_content_copy", "requestRegenerate()", "at_pin_write_button",
    )) {
      assertTrue(token in antiTheft, "anti-theft settings missing $token")
    }
  }

  @Test
  fun meshPairingPolicyAndOfflineScreensStayWired() {
    val pairing = stripped("common/src/commonMain/kotlin/chat/popopx/common/mesh/PopopxMeshPairing.kt")
    for (token in listOf("MANUAL_CONFIRM(\"manualConfirm\")", "AUTO_SILENT(\"autoSilent\")", "PopopxMeshPairingPolicyStore")) {
      assertTrue(token in pairing, "mesh pairing missing $token")
    }
    assertTrue(Regex("entries\\.firstOrNull \\{ it\\.rawValue == raw \\} \\?: MANUAL_CONFIRM").containsMatchIn(pairing))
    val engine = stripped("common/src/commonMain/kotlin/chat/popopx/common/mesh/PopopxMeshEngine.kt")
    for (token in listOf("pairingPolicyStore", "fun pairingPolicy()", "fun setPairingPolicy(")) {
      assertTrue(token in engine, "mesh engine missing $token")
    }

    val settings = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/cabin/PopopxCabinSettingsView.kt")
    for (token in listOf(
      "showPopopxCabinBindings()", "showPopopxCabinQueue()", "setPairingPolicy",
      "PopopxMeshPairingPolicy.MANUAL_CONFIRM", "PopopxMeshPairingPolicy.AUTO_SILENT",
    )) {
      assertTrue(token in settings, "Cabin settings missing $token")
    }
    val offline = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/cabin/PopopxCabinOfflineScreens.kt")
    for (token in listOf(
      "showPopopxCabinBindings", "showPopopxCabinQueue", "flushPendingForwardsNow()",
      "discardAllPendingForwards()", "discardPendingForward(entry.messageId)", "cabin_queue_meta",
    )) {
      assertTrue(token in offline, "Cabin offline screens missing $token")
    }
    val groups = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/cabin/PopopxCabinGroupsView.kt")
    for (token in listOf(
      "showPopopxCabinGroups", "createMeshGroup(", "importMeshGroupCredential(",
      "meshGroupCredential(", "inviteMeshGroupMember(", "removeMeshGroupMember(", "sendMeshGroupMessage(",
    )) {
      assertTrue(token in groups, "Cabin groups view missing $token")
    }
  }

  @Test
  fun configurationChangeKeepsSavedLanguage() {
    val activity = stripped("android/src/main/java/chat/popopx/app/MainActivity.kt")
    val marker = "override fun onConfigurationChanged(newConfig: Configuration)"
    val start = activity.indexOf(marker)
    assertTrue(start >= 0, "MainActivity must keep a saved app language across in-place uiMode changes")
    val next = activity.indexOf("override fun onNewIntent", start)
    val body = activity.substring(start, if (next > start) next else activity.length)
    assertTrue("super.onConfigurationChanged(newConfig)" in body)
    assertTrue("if (pref.get() == null) return" in body)
    assertTrue("window.decorView.post {" in body)
    assertTrue("applyAppLocale(pref)" in body)
    assertTrue("window.decorView.dispatchConfigurationChanged(Configuration(resources.configuration))" in body)
    val onCreate = activity.substring(activity.indexOf("override fun onCreate"), start)
    assertTrue("applyAppLocale(ChatModel.controller.appPrefs.appLanguage)" in onCreate)
  }
}
