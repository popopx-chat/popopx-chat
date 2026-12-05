package chat.popopx.desktop.pairing

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.platform.chatModel
import chat.popopx.common.views.onboarding.OnboardingStage
import chat.popopx.desktop.shell.DesktopIndigo
import chat.popopx.desktop.shell.desktopRaisedTint
import chat.popopx.desktop.shell.desktopSecondaryInk
import chat.popopx.desktop.shell.glassPanel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The device-management half of the pairing gate: what this Mac is linked to, the persisted Mock
 * switch, and the lock/revoke path. It is mounted from the Me tab and from the linked card so the
 * same state is reachable before and after onboarding.
 */
@Composable
fun PopopxLinkedDevicesPanel(close: () -> Unit) {
  val record = DesktopPairingStore.record
  val mock = DesktopPairingStore.mockEnabled
  val locked = DesktopPairingStore.lockedByPrimary
  val formatter = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }

  Column(Modifier.fillMaxWidth().padding(2.dp)) {
    Text("这台 Mac 的授权", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
    Spacer(Modifier.height(6.dp))
    when {
      locked -> StatusPill("主设备已撤销授权", Color(0xFFFF453A))
      record == null -> StatusPill("尚未关联主设备", Color(0xFFFF9F0A))
      else -> StatusPill(if (record.simulated) "本机模拟关联" else "已关联", Color(0xFF34C759))
    }
    Spacer(Modifier.height(16.dp))
    if (record != null) {
      Column(
        Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 14.dp).padding(14.dp)
      ) {
        InfoRow("手机", record.displayName)
        InfoRow("设备 ID", record.deviceId)
        InfoRow("关联时间", if (record.linkedAtMs > 0) formatter.format(Date(record.linkedAtMs)) else "未知")
        InfoRow("来源", if (record.simulated) "本机模拟（未连接真实手机）" else "扫码协议")
      }
      Spacer(Modifier.height(16.dp))
    }
    Text("设备同步通道", fontWeight = FontWeight.Medium, fontSize = 13.sp)
    Text(
      if (DesktopSyncListener.running) {
        "本机 UDP 端口 ${DesktopSyncListener.port} 监听中。名录快照、消息、回执、撤回与加密历史快照都走这个通道。"
      } else {
        "通道未运行；关联后自动绑定，端口随关联邀请一起发给手机。"
      },
      fontSize = 11.sp,
      color = desktopSecondaryInk(),
    )
    Spacer(Modifier.height(8.dp))
    Column(
      Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 14.dp).padding(14.dp)
    ) {
      InfoRow("信封", "${DesktopSyncJournal.envelopes} 个")
      InfoRow("名录", "${DesktopSyncJournal.rosterRows} 行 · 本机缺 ${DesktopSyncJournal.missingRosterRows}")
      InfoRow("消息", "${DesktopSyncJournal.appliedMessages} 条 · 回执 ${DesktopSyncJournal.appliedReceipts} · 撤回 ${DesktopSyncJournal.appliedRecalls}")
      InfoRow("历史", "${DesktopSyncJournal.historyMessages} 条")
      InfoRow(
        "最近",
        if (DesktopSyncJournal.lastEnvelopeAtMs > 0) formatter.format(Date(DesktopSyncJournal.lastEnvelopeAtMs)) else "无",
      )
    }
    Spacer(Modifier.height(6.dp))
    Text(DesktopSyncJournal.lastNote, fontSize = 10.sp, color = desktopSecondaryInk())
    Spacer(Modifier.height(8.dp))
    OutlinedButton(onClick = { DesktopSyncListener.runSelfTest() }) {
      Text("运行同步通道自测", fontSize = 12.sp)
    }
    Spacer(Modifier.height(16.dp))
    Text("本机预览（Mock）", fontWeight = FontWeight.Medium, fontSize = 13.sp)
    Text(
      "开启后首次启动可跳过扫码门禁，用本机资料验证桌面主界面；不会创建或伪造手机端账户。",
      fontSize = 11.sp,
      color = desktopSecondaryInk(),
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
      Switch(
        checked = mock,
        onCheckedChange = { DesktopPairingStore.setMock(it) },
        colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = DesktopIndigo),
      )
      Spacer(Modifier.width(8.dp))
      Text(if (mock) "已开启" else "已关闭", fontSize = 12.sp, color = desktopSecondaryInk())
    }
    Spacer(Modifier.height(16.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      if (record != null || locked) {
        OutlinedButton(
          onClick = {
            DesktopPairingStore.clear(locked = false)
            chatModel.chatId.value = null
            chatModel.controller.appPrefs.onboardingStage.set(OnboardingStage.LinkAMobile)
            close()
          }
        ) { Text("重新扫码配对", fontSize = 12.sp) }
      }
      Button(
        onClick = {
          DesktopPairingStore.clear(locked = true)
          chatModel.chatId.value = null
          chatModel.controller.appPrefs.onboardingStage.set(OnboardingStage.LinkAMobile)
          close()
        },
        colors = ButtonDefaults.buttonColors(backgroundColor = Color(0xFFD70015), contentColor = Color.White),
      ) { Text("解除关联并锁定", fontSize = 12.sp) }
    }
    Spacer(Modifier.height(10.dp))
    Text(
      "锁定后本机数据库保留，但主界面会被配对门禁挡住；重新扫码或开启 Mock 才能继续。iOS 主设备也可通过同一 token 发送撤回信封。",
      fontSize = 10.sp,
      color = desktopSecondaryInk(),
    )
  }
}

@Composable
private fun StatusPill(text: String, color: Color) {
  Row(
    Modifier.clip(RoundedCornerShape(9.dp)).background(color.copy(alpha = 0.16f)).padding(horizontal = 10.dp, vertical = 5.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.size(7.dp).clip(CircleShape).background(color))
    Spacer(Modifier.width(7.dp))
    Text(text, fontSize = 12.sp, color = color, fontWeight = FontWeight.Medium)
  }
}

@Composable
private fun InfoRow(label: String, value: String) {
  Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
    Text(label, fontSize = 11.sp, color = desktopSecondaryInk(), modifier = Modifier.width(72.dp))
    Text(value, fontSize = 11.sp, maxLines = 2)
  }
}
