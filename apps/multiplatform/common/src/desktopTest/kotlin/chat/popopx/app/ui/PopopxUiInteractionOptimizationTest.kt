package chat.popopx.app.ui

import chat.popopx.common.model.OperatorTag
import chat.popopx.common.model.ServerOperator
import chat.popopx.common.views.usersettings.networkAndServers.popopxPresetOperatorIsReadOnly
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PopopxUiInteractionOptimizationTest {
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

  private fun stripped(relative: String): String =
    repoFile(relative).readText()
      .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
      .replace(Regex("//[^\n]*"), " ")

  @Test
  fun presetPopopxChatOperatorIsReadOnlyWhileCustomOperatorsStayClickable() {
    val preset = ServerOperator.sampleData1
    assertTrue(popopxPresetOperatorIsReadOnly(preset), "the built-in POPOPX Chat operator is read-only")
    assertTrue(
      popopxPresetOperatorIsReadOnly(preset.copy(operatorTag = null, operatorId = 2L)),
      "the built-in trade name alone keeps the preset row read-only",
    )
    assertTrue(
      popopxPresetOperatorIsReadOnly(preset.copy(operatorTag = null, operatorId = 1L, tradeName = "Other")),
      "the built-in operator id keeps the preset row read-only",
    )
    assertTrue(
      popopxPresetOperatorIsReadOnly(preset.copy(operatorTag = preset.operatorTag, operatorId = 2L, tradeName = "Other")),
      "the built-in operator tag keeps the preset row read-only",
    )
    assertTrue(
      popopxPresetOperatorIsReadOnly(preset.copy(operatorTag = OperatorTag.Flux, operatorId = 2L, tradeName = "popopx chat")),
      "the built-in trade name comparison ignores case",
    )
    assertFalse(
      popopxPresetOperatorIsReadOnly(preset.copy(operatorTag = OperatorTag.Flux, operatorId = 2L, tradeName = "Flux Mesh")),
      "a third-party operator remains clickable",
    )
    assertFalse(
      popopxPresetOperatorIsReadOnly(preset.copy(operatorTag = null, operatorId = 9L, tradeName = "Community Relay")),
      "a custom operator remains clickable",
    )

    val servers = stripped(
      "common/src/commonMain/kotlin/chat/popopx/common/views/usersettings/networkAndServers/NetworkAndServers.kt"
    )
    assertTrue("network_preset_servers_title" in servers, "preset servers section must still render")
    assertTrue("ServerOperatorRow(index, it" in servers, "preset section must use the operator row")
    assertTrue(
      Regex("popopxPresetOperatorIsReadOnly\\(operator\\)\\)\\s*\\{\\s*null\\s*\\}\\s*else").containsMatchIn(servers),
      "the preset row must pass null click instead of opening OperatorView",
    )
    assertTrue("val openSettings: (() -> Unit)? = if (popopxPresetOperatorIsReadOnly(operator))" in servers)
    assertTrue("SectionItemView(openSettings)" in servers, "null click must reach SectionItemView without a clickable")
    assertTrue("OperatorView(" in servers, "non-preset operators must still open OperatorView")
  }

  @Test
  fun bottomTabBarUsesOpaqueSurfaceAndSeparatorInsteadOfGlassBackdrop() {
    val tabs = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/tabs/PopopxMainTabView.kt")
    assertTrue("Column(modifier.fillMaxWidth().background(PopopxSurface))" in tabs)
    assertTrue("Box(Modifier.fillMaxWidth().height(1.dp).background(PopopxSeparator))" in tabs)
    assertTrue("Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))" in tabs)
    for (token in listOf(
      "PopopxGlassSurface(", ".popopxGlassBackdrop(", "rememberGraphicsLayer",
      "PopopxGlassTier", "popopxGlassRealtimeSupported",
    )) {
      assertFalse(token in tabs, "bottom tab bar must not use a translucent glass backdrop: $token")
    }
  }

  @Test
  fun createPublicChannelHidesConfigureRelaysRowAndStillResolvesRelaysAutomatically() {
    val addChannel = stripped(
      "common/src/commonMain/kotlin/chat/popopx/common/views/newchat/AddChannelView.kt"
    )
    assertFalse("configure_relays" in addChannel, "the configure-relays entry row must stay hidden")
    assertFalse("NetworkAndServersView" in addChannel, "the relay configuration modal must not be opened from channel creation")
    assertTrue("chooseRandomRelays(rhId)" in addChannel, "relay selection must remain automatic")
    assertTrue("checkHasRelays(rhId)" in addChannel, "the automatic relay availability check must remain")
    assertTrue("canCreateProfile(displayName.value) && hasRelays.value && !creationInProgress.value" in addChannel)
    assertTrue("SettingsActionItem(" in addChannel, "other creation actions must remain")
  }

  @Test
  fun contactGroupAndMemberDetailsHideForConsoleCards() {
    val detailPages = listOf(
      "common/src/commonMain/kotlin/chat/popopx/common/views/chat/ChatInfoView.kt" to "ChatInfoLayout(",
      "common/src/commonMain/kotlin/chat/popopx/common/views/chat/group/GroupChatInfoView.kt" to "GroupChatInfoLayout(",
      "common/src/commonMain/kotlin/chat/popopx/common/views/chat/group/GroupMemberInfoView.kt" to "GroupMemberInfoLayout(",
    )
    for ((file, layout) in detailPages) {
      val source = stripped(file)
      for (token in listOf(
        "section_title_for_console", "apiContactQueueInfo", "apiGroupMemberQueueInfo",
        "info_row_debug_delivery", "developerTools",
      )) {
        assertFalse(token in source, "$file still carries a for-console card token: $token")
      }
      assertTrue(layout in source, "$file lost its detail layout")
      assertTrue("SectionView" in source, "$file lost its normal settings sections")
    }
  }

  @Test
  fun channelDetailsHideChatRelaysButtonWhileGroupAndChannelActionsRemain() {
    val groupInfo = stripped(
      "common/src/commonMain/kotlin/chat/popopx/common/views/chat/group/GroupChatInfoView.kt"
    )
    for (token in listOf("button_channel_relays", "ChannelRelaysButton", "ChannelRelaysView")) {
      assertFalse(token in groupInfo, "channel details must not expose chat relays: $token")
    }
    assertTrue("ChannelMembersButton(chat.remoteHostId, groupInfo, showMemberInfo)" in groupInfo)
    assertTrue("ClearChatButton(clearChat)" in groupInfo)
    assertTrue("MR.strings.button_delete_channel" in groupInfo)
    assertTrue("MR.strings.button_delete_group" in groupInfo)
    assertTrue("MR.strings.button_leave_channel" in groupInfo)
    assertTrue("MR.strings.button_leave_group" in groupInfo)
    assertTrue("popopx_local_group_webpage_title" in groupInfo)
  }

  @Test
  fun settingsDropdownsDoNotDoubleToggleTheExposedDropdownBox() {
    val dropdown = stripped(
      "common/src/commonMain/kotlin/chat/popopx/common/views/helpers/ExposedDropDownSettingRow.kt"
    )
    assertTrue("ExposedDropdownMenuBox(" in dropdown, "settings dropdowns must keep the Material box")
    assertTrue("onExpandedChange = {" in dropdown)
    assertFalse(
      "clickable(enabled = enabled.value) { expanded.value = !expanded.value }" in dropdown,
      "ExposedDropdownMenuBox already toggles in the Initial pass; an inner clickable cancels it out",
    )
    assertFalse(
      "onClick = { if (enabled.value) expanded.value = !expanded.value }" in dropdown,
      "ExposedDropdownMenuBox already toggles in the Initial pass; an inner clickable cancels it out",
    )
  }

  @Test
  fun contactInfoE2ELabelsUseLocalizedResourcesInEveryShippedLocaleTable() {
    val info = stripped("common/src/commonMain/kotlin/chat/popopx/common/views/chat/ChatInfoView.kt")
    for (literal in listOf("\"E2E encryption\"", "\"Quantum resistant\"", "\"Standard\"")) {
      assertFalse(literal in info, "ChatInfoView must not hardcode $literal")
    }
    assertTrue("MR.strings.popopx_e2e_encryption_row_label" in info)
    assertTrue("MR.strings.popopx_e2e_quantum_resistant_value" in info)
    assertTrue("MR.strings.popopx_e2e_standard_value" in info)
    val keys = listOf(
      "popopx_e2e_encryption_row_label",
      "popopx_e2e_quantum_resistant_value",
      "popopx_e2e_standard_value",
    )
    for (locale in listOf("base", "zh-rCN", "zh-rTW", "ar", "ko", "pt-rBR")) {
      val xml = repoFile("common/src/commonMain/moko-resources/$locale/strings.xml").readText()
      for (key in keys) {
        assertTrue(
          Regex("<string name=\"$key\">[^<]+</string>").containsMatchIn(xml),
          "$locale is missing $key",
        )
      }
    }
    val zh = repoFile("common/src/commonMain/moko-resources/zh-rCN/strings.xml").readText()
    assertTrue("<string name=\"popopx_e2e_encryption_row_label\">端到端加密</string>" in zh)
    assertTrue("<string name=\"popopx_e2e_quantum_resistant_value\">抗量子</string>" in zh)
    assertTrue("<string name=\"popopx_e2e_standard_value\">标准</string>" in zh)
    assertTrue(
      "<string name=\"discover_service_creator_paywall_hub_title\">创作者付费墙</string>" in zh,
      "the directory card title must fit one card width without an orphaned character",
    )
  }

  @Test
  fun assistantPanelStartsCollapsedAndFocusingComposerFoldsItOnEveryPlatform() {
    val collapse = stripped(
      "common/src/commonMain/kotlin/chat/popopx/common/copilot/PopopxWhisperBarCollapse.kt"
    )
    assertTrue("internal class PopopxWhisperBarCollapse(initialCollapsed: Boolean = true)" in collapse)
    assertTrue("fun onComposerFocus()" in collapse)

    val bar = stripped(
      "common/src/commonMain/kotlin/chat/popopx/common/copilot/PopopxEcoWhisperBar.kt"
    )
    assertTrue("composerFocusSignal: Int = 0" in bar)
    assertTrue("LaunchedEffect(composerFocusSignal)" in bar)
    assertTrue("if (composerFocusSignal > 0) collapse.onComposerFocus()" in bar)
    assertTrue(".animateContentSize()" in bar)
    assertTrue("PopopxEcoWhisperBarFoldedRow(onExpand = { collapse.expand() })" in bar)
    assertTrue("collapse.collapse()" in bar)

    val compose = stripped(
      "common/src/commonMain/kotlin/chat/popopx/common/views/chat/ComposeView.kt"
    )
    assertTrue("var composerFocusSignal by remember { mutableStateOf(0) }" in compose)
    assertEquals(
      2,
      Regex("onMessageFieldFocused = \\{ composerFocusSignal\\+\\+ \\}").findAll(compose).count(),
      "Android and desktop composer branches must both report field focus",
    )
    assertTrue("composerFocusSignal = composerFocusSignal" in compose)

    val send = stripped(
      "common/src/commonMain/kotlin/chat/popopx/common/views/chat/SendMsgView.kt"
    )
    assertTrue("onMessageFieldFocused: () -> Unit = {}" in send)
    assertTrue("onFocused = onMessageFieldFocused" in send)

    val expectField = stripped(
      "common/src/commonMain/kotlin/chat/popopx/common/platform/PlatformTextField.kt"
    )
    assertTrue("onFocused: () -> Unit = {}" in expectField)

    val androidField = stripped(
      "common/src/androidMain/kotlin/chat/popopx/common/platform/PlatformTextField.android.kt"
    )
    assertTrue("onFocused: () -> Unit" in androidField)
    assertTrue("editText.onFocusChangeListener = View.OnFocusChangeListener" in androidField)
    assertTrue("currentOnFocused()" in androidField)
    assertTrue("MotionEvent.ACTION_DOWN" in androidField)

    val desktopField = stripped(
      "common/src/desktopMain/kotlin/chat/popopx/common/platform/PlatformTextField.desktop.kt"
    )
    assertTrue("onFocused: () -> Unit" in desktopField)
    assertTrue(".onFocusChanged { if (it.isFocused) currentOnFocused() }" in desktopField)
    assertTrue("awaitFirstDown(requireUnconsumed = false)" in desktopField)
  }
}
