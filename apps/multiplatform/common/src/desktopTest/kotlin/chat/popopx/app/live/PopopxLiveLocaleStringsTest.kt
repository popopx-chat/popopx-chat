package chat.popopx.app.live

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PopopxLiveLocaleStringsTest {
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

  private val newKeys = listOf(
    "popopx_channel_balance_line",
    "popopx_channel_insufficient_points",
    "popopx_channel_loop_off",
    "popopx_channel_loop_playback",
    "popopx_channel_loop_single",
    "popopx_channel_paid_unlock",
    "popopx_channel_pay_unlock",
    "popopx_channel_publish_quality_title",
    "popopx_channel_required_points",
    "popopx_channel_unlock_failed",
    "popopx_channel_unlock_offer",
    "popopx_live_abr_line",
    "popopx_live_action_add",
    "popopx_live_action_default_wish",
    "popopx_live_action_fan_request",
    "popopx_live_action_price_hint",
    "popopx_live_action_remove",
    "popopx_live_action_talent_show",
    "popopx_live_action_thanks_heart",
    "popopx_live_action_title_hint",
    "popopx_live_action_voice_wish",
    "popopx_live_actions_edit",
    "popopx_live_actions_invalid",
    "popopx_live_actions_title",
    "popopx_live_active_rooms",
    "popopx_live_beauty",
    "popopx_live_beauty_title",
    "popopx_live_beauty_off",
    "popopx_live_beauty_natural",
    "popopx_live_beauty_refined",
    "popopx_live_beauty_rosy",
    "popopx_live_beauty_smooth",
    "popopx_live_beauty_whiten",
    "popopx_live_beauty_rosy_level",
    "popopx_live_camera_back",
    "popopx_live_camera_front",
    "popopx_live_chat_hint",
    "popopx_live_chat_paid_only",
    "popopx_live_chat_policy_everyone",
    "popopx_live_chat_policy_paid",
    "popopx_live_chat_send",
    "popopx_live_chat_throttled",
    "popopx_live_chat_too_long",
    "popopx_live_cue_complete",
    "popopx_live_cue_countdown",
    "popopx_live_cue_from",
    "popopx_live_cue_title",
    "popopx_live_discover_entry",
    "popopx_live_empty_chat",
    "popopx_live_end",
    "popopx_live_entry",
    "popopx_live_entrance_invalid",
    "popopx_live_entrance_points",
    "popopx_live_guest",
    "popopx_live_host_entry",
    "popopx_live_leaderboard_row",
    "popopx_live_leaderboard_title",
    "popopx_live_likes_count",
    "popopx_live_mic_off",
    "popopx_live_mic_on",
    "popopx_live_paid_badge",
    "popopx_live_paid_entry",
    "popopx_live_preview_countdown",
    "popopx_live_quality_hd",
    "popopx_live_quality_smooth",
    "popopx_live_quality_title",
    "popopx_live_quality_ultra",
    "popopx_live_room_unavailable",
    "popopx_live_settings_title",
    "popopx_live_start",
    "popopx_live_start_failed",
    "popopx_live_stream_placeholder",
    "popopx_live_streaming",
    "popopx_live_tip_action_prefix",
    "popopx_live_tip_effect",
    "popopx_live_tip_insufficient",
    "popopx_live_tip_pure",
    "popopx_live_tip_quick",
    "popopx_live_tip_sent",
    "popopx_live_tip_title",
    "popopx_live_title",
    "popopx_live_title_default",
    "popopx_live_title_hint",
    "popopx_live_total_tips",
    "popopx_live_unlock_balance",
    "popopx_live_unlock_confirm",
    "popopx_live_unlock_failed",
    "popopx_live_unlock_insufficient",
    "popopx_live_unlock_offer",
    "popopx_live_unlock_title",
    "popopx_live_viewers",
    "popopx_live_scale_hint",
    "popopx_live_p2p_toggle",
    "popopx_live_p2p_saved_line",
    "popopx_live_seed_quota_line",
    "popopx_live_p2p_status_on",
    "popopx_live_p2p_status_off",
    "popopx_live_p2p_status_cellular",
    "popopx_live_p2p_status_low_battery",
    "popopx_stage_conference_entry",
    "popopx_stage_mode_title",
    "popopx_stage_mode_meeting",
    "popopx_stage_mode_multi_live",
    "popopx_stage_raise_hand",
    "popopx_stage_waiting_approval",
    "popopx_stage_leave_seat",
    "popopx_stage_camera_on",
    "popopx_stage_camera_off",
    "popopx_stage_raised_hands",
    "popopx_stage_approve",
    "popopx_stage_decline",
    "popopx_stage_remove",
    "popopx_stage_online_members",
    "popopx_stage_invite",
    "popopx_stage_profile_video",
    "popopx_stage_profile_audio",
    "popopx_stage_pinned_entrance",
    "popopx_stage_target_speaker",
    "popopx_stage_focus_hint",
    "popopx_stage_join",
    "popopx_live_xftp_node_title",
    "popopx_live_xftp_node_auto",
    "popopx_live_xftp_node_manual",
    "popopx_live_xftp_node_probing",
    "popopx_live_xftp_node_empty",
    "popopx_live_xftp_node_none_healthy",
    "popopx_live_xftp_node_reprobe",
    "popopx_live_xftp_node_generic",
    "popopx_live_xftp_node_unreachable",
    "popopx_live_xftp_node_hint",
    "popopx_live_xftp_node_ms",
  )

  private fun entries(xml: String): Map<String, List<String>> {
    val regex = Regex("<string name=\"([^\"]+)\">([^<]*)</string>")
    val map = LinkedHashMap<String, MutableList<String>>()
    for (match in regex.findAll(xml)) {
      map.getOrPut(match.groupValues[1]) { mutableListOf() }.add(match.groupValues[2])
    }
    return map
  }

  private fun placeholders(text: String): List<String> =
    Regex("%\\d+\\$[sd]").findAll(text).map { it.value }.sorted().toList()

  @Test
  fun allFortyOneLocalesDefineEveryNewLiveAndChannelKeyWithMatchingPlaceholders() {
    val root = repoDir("common/src/commonMain/moko-resources")
    val locales = root.listFiles()
      ?.filter { it.isDirectory && File(it, "strings.xml").isFile }
      ?.sortedBy { it.name }
      .orEmpty()
    assertEquals(41, locales.size, "expected all supported moko-resources locales")
    assertEquals(131, newKeys.size)
    assertEquals(newKeys.size, newKeys.toSet().size)

    val base = entries(File(root, "base/strings.xml").readText())
    val baseValues = newKeys.associateWith { key ->
      val values = base[key]
      assertEquals(1, values?.size, "base must define $key exactly once")
      values!!.single()
    }

    for (locale in locales) {
      val xml = File(locale, "strings.xml").readText()
      val all = entries(xml)
      for (key in newKeys) {
        val values = all[key]
        assertEquals(1, values?.size, "${locale.name}/strings.xml must define $key exactly once")
        val value = values!!.single()
        assertTrue(value.isNotBlank(), "${locale.name}/strings.xml has blank $key")
        assertEquals(
          placeholders(baseValues.getValue(key)),
          placeholders(value),
          "${locale.name}/strings.xml placeholder mismatch for $key",
        )
        assertFalse(value.contains("smp://"), "${locale.name}/strings.xml $key leaks scheme")
        assertFalse(value.contains("xftp://"), "${locale.name}/strings.xml $key leaks scheme")
        assertFalse(value.contains("http://"), "${locale.name}/strings.xml $key leaks URL")
        assertFalse(value.contains("https://"), "${locale.name}/strings.xml $key leaks URL")
      }
    }
  }

  @Test
  fun chineseLocalesCarryLocalizedLiveAndChannelCopy() {
    val root = repoDir("common/src/commonMain/moko-resources")
    val zhCn = entries(File(root, "zh-rCN/strings.xml").readText())
    val zhTw = entries(File(root, "zh-rTW/strings.xml").readText())
    val expectedZhCn = mapOf(
      "popopx_live_entry" to "加密直播",
      "popopx_live_host_entry" to "发起手机直播",
      "popopx_live_settings_title" to "直播设置",
      "popopx_live_start" to "开始直播",
      "popopx_live_chat_policy_paid" to "仅已付算力点观众可发言",
      "popopx_live_cue_complete" to "✓ 标记已完成",
      "popopx_channel_loop_playback" to "自动循环播放",
      "popopx_channel_paid_unlock" to "付费算力点观看",
      "popopx_live_quality_hd" to "高清均衡（720p · ~1.5 Mbps）",
      "popopx_live_seed_quota_line" to "种子 %1\$d · 画质 %2\$s",
      "popopx_stage_conference_entry" to "群内开启直播 / 多人连麦会议",
      "popopx_stage_mode_meeting" to "群组会议",
      "popopx_stage_mode_multi_live" to "多人连麦直播",
      "popopx_stage_profile_video" to "%1\$dp · %2\$d kbps",
      "popopx_stage_profile_audio" to "仅音频 · %1\$d kbps",
      "popopx_stage_join" to "点击加入",
      "popopx_live_beauty" to "美颜",
      "popopx_live_beauty_title" to "美颜调节",
      "popopx_live_beauty_off" to "关闭",
      "popopx_live_beauty_natural" to "自然",
      "popopx_live_beauty_refined" to "精致",
      "popopx_live_beauty_rosy" to "红润",
      "popopx_live_beauty_smooth" to "磨皮",
      "popopx_live_beauty_whiten" to "美白",
      "popopx_live_beauty_rosy_level" to "红润度",
    )
    for ((key, value) in expectedZhCn) {
      assertEquals(value, zhCn[key]?.single(), "zh-rCN $key")
    }
    assertTrue(zhTw.getValue("popopx_live_settings_title").single().any { it.code > 0x2E00 })
    assertTrue(zhTw.getValue("popopx_channel_loop_playback").single().any { it.code > 0x2E00 })
    assertTrue(zhTw.getValue("popopx_live_entry").single() != zhCn.getValue("popopx_live_entry").single())
    for (key in listOf(
      "popopx_live_seed_quota_line",
      "popopx_stage_mode_meeting",
      "popopx_stage_profile_audio",
      "popopx_stage_join",
      "popopx_live_beauty",
      "popopx_live_beauty_title",
      "popopx_live_beauty_off",
      "popopx_live_beauty_rosy_level",
    )) {
      assertTrue(zhTw.getValue(key).single().any { it.code > 0x2E00 }, "zh-rTW $key should be localized")
      assertTrue(zhTw.getValue(key).single() != zhCn.getValue(key).single(), "zh-rTW $key should differ from zh-rCN")
    }
  }
}
