package chat.popopx.app.hardware

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PopopxHardwareLocaleStringsTest {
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

  private fun hardwareStrings(xml: String): Map<String, String> {
    val regex = Regex("<string name=\"(popopx_hardware_[^\"]+)\"[^>]*>(.*?)</string>", RegexOption.DOT_MATCHES_ALL)
    val result = LinkedHashMap<String, String>()
    for (match in regex.findAll(xml)) {
      val key = match.groupValues[1]
      result[key] = match.groupValues[2]
    }
    return result
  }

  private fun placeholderTokens(value: String): List<String> =
    Regex("%(?:\\d+\\$)?[sd]|%%").findAll(value).map { it.value }.sorted().toList()

  @Test
  fun allFortyOneLocalesDefineTheSameHardwareKeysWithMatchingPlaceholders() {
    val dir = repoDir("common/src/commonMain/moko-resources")
    val localeDirs = dir.listFiles()
      ?.filter { it.isDirectory && File(it, "strings.xml").isFile }
      ?.map { it.name }
      ?.sorted()
      .orEmpty()
    val expectedLocales = listOf(
      "ar", "az", "base", "bg", "bn", "ca", "cs", "da", "de", "el", "es", "fa", "fi", "fr",
      "hi", "hr", "hu", "in", "it", "iw", "ja", "ko", "ku", "lt", "lv", "ml", "nb-rNO", "nl",
      "pl", "pt", "pt-rBR", "ro", "ru", "sk", "sv", "th", "tr", "uk", "vi", "zh-rCN", "zh-rTW",
    ).sorted()
    assertEquals(41, localeDirs.size, "Hardware UI must ship in base plus 40 locales: $localeDirs")
    assertEquals(expectedLocales, localeDirs)

    val baseXml = File(dir, "base/strings.xml").readText()
    val base = hardwareStrings(baseXml)
    assertEquals(33, base.size, "base must define all 33 hardware keys: ${base.keys}")
    assertTrue(base.keys.all { it.startsWith("popopx_hardware_") })

    for (locale in localeDirs) {
      val xml = File(dir, "$locale/strings.xml").readText()
      val values = hardwareStrings(xml)
      assertEquals(base.keys, values.keys, "$locale hardware key set differs from base")
      for (key in base.keys) {
        val value = assertNotNull(values[key], "$locale missing $key")
        assertTrue(value.isNotBlank(), "$locale has blank $key")
        val definitions = Regex("<string name=\"${Regex.escape(key)}\"").findAll(xml).count()
        assertEquals(1, definitions, "$locale must define $key exactly once")
        assertEquals(
          placeholderTokens(assertNotNull(base[key])),
          placeholderTokens(value),
          "$locale placeholder mismatch for $key: $value",
        )
      }
      for ((key, value) in values) {
        assertTrue(
          !value.contains("smp://", ignoreCase = true) &&
            !value.contains("xftp://", ignoreCase = true) &&
            !value.contains("SMP / XFTP", ignoreCase = true),
          "$locale $key exposes relay scheme/manual entry wording: $value",
        )
      }
    }
  }

  @Test
  fun allFortyOneLocalesCarryConfiguredProvisionEntryCopyWithoutSchemes() {
    val dir = repoDir("common/src/commonMain/moko-resources")
    val localeDirs = dir.listFiles()
      ?.filter { it.isDirectory && File(it, "strings.xml").isFile }
      ?.sortedBy { it.name }
      .orEmpty()
    assertEquals(41, localeDirs.size, "Configured entry copy must be present in all 41 locales")
    for (locale in localeDirs) {
      val xml = File(dir, "${locale.name}/strings.xml").readText()
      val copy = assertNotNull(
        hardwareStrings(xml)["popopx_hardware_provision_success"],
        "${locale.name} missing configured provision entry copy",
      )
      assertTrue(copy.isNotBlank(), "${locale.name} configured entry copy is blank")
      assertTrue(copy.startsWith("✓"), "${locale.name} configured entry copy lacks success marker: $copy")
      assertTrue(
        !copy.contains("smp://", ignoreCase = true) &&
          !copy.contains("xftp://", ignoreCase = true) &&
          !copy.contains("SMP / XFTP", ignoreCase = true),
        "${locale.name} configured entry copy exposes scheme/manual wording: $copy",
      )
    }
  }

  @Test
  fun chatInfoEntryRowUsesSharedProvisionStateAndConfiguredLabel() {
    val chatInfo = File(
      repoDir("common/src/commonMain/kotlin/chat/popopx/common/views/chat"),
      "ChatInfoView.kt",
    ).readText()
    val section = chatInfo
      .substringAfter("val hwFriend = hardwareFriend")
      .substringBefore("SectionView(stringResource(MR.strings.chat_summary_section_title))")
    assertTrue("hardwareRuntime.provisionedNodeIds.collectAsState()" in chatInfo)
    assertTrue("popopxHardwareProvisionEntryState(" in section)
    assertTrue("stringResource(popopxHardwareProvisionEntryLabel(entryState))" in section)
    assertFalse("stringResource(MR.strings.popopx_hardware_provision_entry)" in section)
  }

  @Test
  fun zhCnCarriesTheExactHardwarePairingProvisioningAndErrorCopy() {
    val xml = File(repoDir("common/src/commonMain/moko-resources"), "zh-rCN/strings.xml").readText()
    val zh = hardwareStrings(xml)
    val expected = mapOf(
      "popopx_hardware_chip_node" to "硬件节点",
      "popopx_hardware_status_connected" to "已连接",
      "popopx_hardware_status_disconnected" to "未连接",
      "popopx_hardware_mode_short_text_only" to "硬件节点模式仅支持短文本（最多 1987 字节）",
      "popopx_hardware_pair_title" to "配对你的硬件节点",
      "popopx_hardware_pair_desc" to "输入 ESP32 节点上显示的 6 位一次性确认码，以完成加密配对握手。",
      "popopx_hardware_pair_node" to "节点 %1\$s",
      "popopx_hardware_pair_code_label" to "一次性配对确认码",
      "popopx_hardware_pair_code_hint" to "6 位确认码",
      "popopx_hardware_pair_action" to "配对",
      "popopx_hardware_pair_busy" to "配对中…",
      "popopx_hardware_pair_success" to "硬件节点配对成功",
      "popopx_hardware_pair_success_desc" to "%1\$s 已添加为端到端加密的硬件好友。",
      "popopx_hardware_pair_done" to "完成",
      "popopx_hardware_details_section" to "硬件节点",
      "popopx_hardware_details_node_id" to "节点 ID",
      "popopx_hardware_provision_entry" to "一键配置 ESP32 云端中继",
      "popopx_hardware_provision_title" to "为 %1\$s 配置云端中继",
      "popopx_hardware_provision_desc" to "点击下方按钮后，客户端会自动从当前活跃的中继配置中生成该节点的加密参数，并通过蓝牙写入 ESP32 安全保险库。全程不显示任何服务器地址或密钥。",
      "popopx_hardware_provision_action" to "一键配置 ESP32 云端中继",
      "popopx_hardware_provision_busy" to "正在加密配置…",
      "popopx_hardware_provision_success" to "✓ 已完成加密配置 · 点击重新同步",
      "popopx_hardware_provision_failed" to "配置失败，请重试。",
      "popopx_hardware_error_invalid_qr" to "此硬件配对码无效或已过期。",
      "popopx_hardware_error_invalid_code" to "6 位确认码不正确。",
      "popopx_hardware_error_bluetooth" to "蓝牙不可用，或未找到该硬件节点。",
      "popopx_hardware_error_timeout" to "硬件节点响应超时或已断开连接。",
      "popopx_hardware_error_rejected" to "硬件节点拒绝了该请求。",
      "popopx_hardware_error_limit" to "最多可配对 8 个硬件好友。",
      "popopx_hardware_error_storage" to "无法访问受保护的硬件好友存储。",
      "popopx_hardware_error_not_paired" to "此硬件节点尚未配对。",
      "popopx_hardware_error_provision_invalid" to "中继配置或消息无效。",
      "popopx_hardware_error_generic" to "出现错误，请重试。",
    )
    assertEquals(33, expected.size)
    for ((key, value) in expected) {
      assertEquals(value, zh[key], "zh-rCN mismatch for $key")
    }
  }

  @Test
  fun provisioningDialogHasNoManualSecretInputsOrPlaintextSchemeCopy() {
    val uiFile = File(
      repoDir("common/src/commonMain/kotlin/chat/popopx/common/views/hardware"),
      "PopopxHardwareUi.kt",
    )
    val source = uiFile.readText()
    val dialog = source.substringAfter("fun PopopxHardwareProvisionDialog")
    assertTrue("runtime.provisionOneTap(friend.nodeId)" in dialog)
    assertTrue("popopx_hardware_provision_action" in dialog)
    assertTrue("popopx_hardware_provision_success" in dialog)
    assertFalse("HardwareSecretField" in source)
    assertFalse("PopopxHardwareProvisionMapping" in source)
    assertFalse("popopx_hardware_provision_smp_address" in source)
    assertFalse("popopx_hardware_provision_xftp_address" in source)
    assertFalse("popopx_hardware_provision_recipient_key" in source)
    assertFalse("BasicTextField" in dialog, "provisioning dialog must not expose text inputs")
    assertFalse("LiquidGlassInput" in dialog, "provisioning dialog must not expose text inputs")
    assertFalse(source.contains("smp://", ignoreCase = true))
    assertFalse(source.contains("xftp://", ignoreCase = true))
    assertFalse("64" in dialog, "no 64-char key hint belongs in the one-tap dialog")
  }
}
