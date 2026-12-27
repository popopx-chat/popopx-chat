package chat.popopx.app.meshtastic

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PopopxMeshtasticLocaleStringsTest {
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

  private fun meshtasticStrings(xml: String): Map<String, String> {
    val regex = Regex("<string name=\"(popopx_meshtastic_[^\"]+)\"[^>]*>(.*?)</string>", RegexOption.DOT_MATCHES_ALL)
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
  fun allFortyOneLocalesDefineTheSameMeshtasticKeysWithMatchingPlaceholders() {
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
    assertEquals(41, localeDirs.size, "Meshtastic UI must ship in base plus 40 locales: $localeDirs")
    assertEquals(expectedLocales, localeDirs)

    val baseXml = File(dir, "base/strings.xml").readText()
    val base = meshtasticStrings(baseXml)
    assertEquals(77, base.size, "base must define all 77 Meshtastic keys: ${base.keys}")
    assertTrue(base.keys.all { it.startsWith("popopx_meshtastic_") })

    for (locale in localeDirs) {
      val xml = File(dir, "$locale/strings.xml").readText()
      val values = meshtasticStrings(xml)
      assertEquals(base.keys, values.keys, "$locale Meshtastic key set differs from base")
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
    }
  }

  @Test
  fun zhCnCarriesTheExactRequiredHardwareAndScanEmptyStateCopy() {
    val xml = File(repoDir("common/src/commonMain/moko-resources"), "zh-rCN/strings.xml").readText()
    val zh = meshtasticStrings(xml)
    val expected = mapOf(
      "popopx_meshtastic_channel_internet" to "互联网加密",
      "popopx_meshtastic_channel_cabin" to "Cabin 蓝牙 Mesh",
      "popopx_meshtastic_channel_meshtastic" to "Meshtastic LoRa",
      "popopx_meshtastic_guide_body" to
        "Meshtastic 离线模式需要配合外置 LoRa 无线电硬件（如 ESP32-S3 / Heltec V3 / RAK 节点）使用，手机本身不具备 LoRa 射频能力。",
      "popopx_meshtastic_scan_now" to "立即扫描附近电台",
      "popopx_meshtastic_scan_empty_title" to "未在附近搜索到可用的 Meshtastic 节点",
      "popopx_meshtastic_scan_hint_1" to "确认电台已开机并开启 BLE 广播；",
      "popopx_meshtastic_scan_hint_2" to "确认手机蓝牙及“附近设备/位置信息”权限已开启；",
      "popopx_meshtastic_scan_hint_3" to "确认电台未被其他手机占用或连接。",
      "popopx_meshtastic_rescan" to "重新扫描",
      "popopx_meshtastic_back_to_previous" to "返回先前通道",
      "popopx_meshtastic_mode_short_text_only" to "LoRa 模式仅支持短文本",
      "popopx_meshtastic_byte_counter" to "%1\$d/%2\$d 字节",
      "popopx_meshtastic_settings_entry" to "Meshtastic 离网电台与中继网关",
      "popopx_meshtastic_settings_title" to "Meshtastic 离网电台设置页",
      "popopx_meshtastic_gateway_title" to "允许作为离网中继网关（Bridge Relay）",
      "popopx_meshtastic_gateway_scope" to "仅限我的联系人",
      "popopx_meshtastic_gateway_low_battery" to "中继网关已暂停 — 电台电量低于 20%%",
      "popopx_meshtastic_gateway_uplink" to "上行 %1\$d",
      "popopx_meshtastic_gateway_downlink" to "下行 %1\$d",
      "popopx_meshtastic_cross_bridge_section" to "LoRa 蓝牙桥接（BLE ⇄ LoRa Bridge）",
      "popopx_meshtastic_cross_bridge_title" to "为附近蓝牙队友桥接 LoRa 消息（BLE ⇄ LoRa Bridge）",
      "popopx_meshtastic_cross_bridge_desc" to "默认关闭。断网且无互联网、Cabin 蓝牙可用、LoRa 电台已连接时，在附近蓝牙队友与 LoRa 网关之间转发加密消息。",
      "popopx_meshtastic_cross_bridge_active" to "桥接已启用 — 正在通过 LoRa 中继附近蓝牙队友的消息",
      "popopx_meshtastic_cross_bridge_inactive" to "桥接未启用",
      "popopx_meshtastic_cross_bridge_low_battery" to "桥接已暂停 — 电台电量低于 20%%",
      "popopx_meshtastic_cross_bridge_requirements" to "需要断开互联网、Cabin 蓝牙可用且 Meshtastic 电台已连接。",
      "popopx_meshtastic_cross_bridge_hint" to "已通过附近蓝牙队友桥接 LoRa 网络（限 140 字节）",
      "popopx_meshtastic_cross_stage_ble_forwarded" to "蓝牙已转发",
      "popopx_meshtastic_cross_stage_lora_relayed" to "LoRa 已中继",
      "popopx_meshtastic_cross_stage_public_delivered" to "公网已送达",
      "popopx_meshtastic_status_nearby_bridge" to "附近蓝牙队友桥接中",
      "popopx_meshtastic_capsule_bridge" to "已接入 LoRa 桥接网络",
    )
    for ((key, value) in expected) {
      assertEquals(value, zh[key], "zh-rCN mismatch for $key")
    }
  }
}
