package chat.popopx.desktop.pairing

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.model.ChatModel
import chat.popopx.common.platform.chatModel
import chat.popopx.common.views.badges.BadgesRedeemCodeView
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.newchat.QRCode
import chat.popopx.common.views.onboarding.OnboardingStage
import chat.popopx.common.views.remote.AddingMobileDevice
import chat.popopx.desktop.shell.DesktopIndigo
import chat.popopx.desktop.shell.DesktopIndigoLight
import chat.popopx.desktop.shell.desktopCanvasBrush
import chat.popopx.desktop.shell.desktopGlassTint
import chat.popopx.desktop.shell.desktopIsDark
import chat.popopx.desktop.shell.desktopRaisedTint
import chat.popopx.desktop.shell.desktopSecondaryInk
import chat.popopx.desktop.shell.glassPanel
import chat.popopx.desktop.shell.indigoButton
import chat.popopx.desktop.shell.specularRim
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay

/**
 * The first-run gate. It replaces the desktop onboarding wizard for Step1/LinkAMobile only; the
 * database passphrase stage is never intercepted (App.kt) and profile/network steps continue
 * through the existing wizard once a link exists.
 *
 * The QR is generated locally and no server is contacted. If the phone apps in the field do not
 * speak this wire yet, the panel says so and offers three honest paths: the legacy pairing panel
 * (existing phone app), a self-test of the handshake, and a persisted Mock switch for UI work.
 */
@Composable
fun PopopxDesktopPairingGate(stage: OnboardingStage) {
  val clipboard = LocalClipboardManager.current
  val linked = DesktopPairingStore.record
  val locked = DesktopPairingStore.lockedByPrimary
  val mock = DesktopPairingStore.mockEnabled
  var identity by remember { mutableStateOf<DesktopDeviceIdentity?>(null) }
  var identityError by remember { mutableStateOf<String?>(null) }
  var showLegacy by remember { mutableStateOf(false) }
  var showSyncSkeleton by remember { mutableStateOf(false) }
  var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }

  LaunchedEffect(Unit) {
    runCatching { DesktopDeviceIdentity.load() }
      .onSuccess { identity = it }
      .onFailure { identityError = it.message ?: it.toString() }
  }
  val session = remember(identity) { identity?.let { PopopxLinkDeviceSession(it) } }
  LaunchedEffect(session) { session?.start() }
  DisposableEffect(session) {
    onDispose { session?.stop() }
  }
  LaunchedEffect(Unit) {
    while (true) {
      delay(1_000)
      nowMs = System.currentTimeMillis()
    }
  }
  LaunchedEffect(session?.phase) {
    if (session?.phase == LinkPhase.Linked) {
      delay(700)
      continueAfterLink()
    }
  }

  BoxWithConstraints(Modifier.fillMaxSize().background(desktopCanvasBrush())) {
    val wide = maxWidth >= 900.dp
    Column(
      Modifier
        .fillMaxSize()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = if (wide) 48.dp else 24.dp, vertical = 40.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      PairingBrandHeader()
      Spacer(Modifier.height(28.dp))
      if (locked) {
        LockedBanner()
        Spacer(Modifier.height(16.dp))
      }
      if (linked != null && !locked) {
        LinkedCard(linked)
        Spacer(Modifier.height(24.dp))
      }
      if (wide) {
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.Top) {
          Box(Modifier.weight(1.05f)) {
            QrCard(
              session = session,
              offer = session?.offer,
              phase = session?.phase ?: LinkPhase.Idle,
              error = session?.error ?: identityError,
              identity = identity,
              nowMs = nowMs,
              mock = mock,
              locked = locked,
              onRefresh = { session?.refresh() },
              onSelfTest = { session?.simulateHandshake() },
              onCopy = { session?.offer?.let { clipboard.setText(AnnotatedString(it.uri)) } },
              onLegacy = { showLegacy = !showLegacy },
              onVoucher = {
                ModalManager.fullscreen.showModalCloseable(cardScreen = true) { _ ->
                  BadgesRedeemCodeView(ModalManager.fullscreen, 0)
                }
              },
              legacyAvailable = chatModel.currentUser.value != null,
              showLegacy = showLegacy,
            )
          }
          Box(Modifier.weight(0.95f)) {
            SideCard(
              mock = mock,
              onMockChange = { DesktopPairingStore.setMock(it) },
              onContinueLocal = {
                DesktopPairingStore.setMock(true)
                continueAfterLink()
              },
              onContinueLinked = { continueAfterLink() },
              linked = linked,
              onShowSync = { showSyncSkeleton = !showSyncSkeleton },
              showSync = showSyncSkeleton,
            )
          }
        }
      } else {
        QrCard(
          session = session,
          offer = session?.offer,
          phase = session?.phase ?: LinkPhase.Idle,
          error = session?.error ?: identityError,
          identity = identity,
          nowMs = nowMs,
          mock = mock,
          locked = locked,
          onRefresh = { session?.refresh() },
          onSelfTest = { session?.simulateHandshake() },
          onCopy = { session?.offer?.let { clipboard.setText(AnnotatedString(it.uri)) } },
          onLegacy = { showLegacy = !showLegacy },
          onVoucher = {
            ModalManager.fullscreen.showModalCloseable(cardScreen = true) { _ ->
              BadgesRedeemCodeView(ModalManager.fullscreen, 0)
            }
          },
          legacyAvailable = chatModel.currentUser.value != null,
          showLegacy = showLegacy,
        )
        Spacer(Modifier.height(20.dp))
        SideCard(
          mock = mock,
          onMockChange = { DesktopPairingStore.setMock(it) },
          onContinueLocal = {
            DesktopPairingStore.setMock(true)
            continueAfterLink()
          },
          onContinueLinked = { continueAfterLink() },
          linked = linked,
          onShowSync = { showSyncSkeleton = !showSyncSkeleton },
          showSync = showSyncSkeleton,
        )
      }
      if (showLegacy && chatModel.currentUser.value != null) {
        Spacer(Modifier.height(24.dp))
        LegacyPairingCard()
      }
      Spacer(Modifier.height(28.dp))
      Text(
        "POPOPX Desktop · 端到端加密 · 无中心服务器",
        fontSize = 11.sp,
        color = desktopSecondaryInk(),
      )
    }
  }
}

@Composable
private fun PairingBrandHeader() {
  Column(horizontalAlignment = Alignment.CenterHorizontally) {
    Box(
      Modifier
        .size(64.dp)
        .clip(RoundedCornerShape(19.dp))
        .background(androidx.compose.ui.graphics.Brush.linearGradient(listOf(DesktopIndigo, DesktopIndigoLight)))
        .specularRim(19.dp, Color.White.copy(alpha = 0.85f), 1.dp),
      contentAlignment = Alignment.Center,
    ) {
      Text("P", color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold)
    }
    Spacer(Modifier.height(16.dp))
    Text("使用手机授权这台 Mac", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colors.onBackground)
    Spacer(Modifier.height(8.dp))
    Text(
      "请使用 iPhone 或 Android 版 POPOPX 扫码授权登录",
      fontSize = 15.sp,
      color = desktopSecondaryInk(),
    )
    Text(
      "Use POPOPX on iPhone or Android to authorize this Mac",
      fontSize = 12.sp,
      color = desktopSecondaryInk(),
    )
  }
}

@Composable
private fun LockedBanner() {
  Row(
    Modifier.glassPanel(Color(0x33FF453A), 14.dp, rim = Color(0x88FF453A)).padding(14.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.size(10.dp).clip(CircleShape).background(Color(0xFFFF453A)))
    Spacer(Modifier.width(10.dp))
    Column {
      Text("主设备已撤销本机授权", fontWeight = FontWeight.SemiBold, color = MaterialTheme.colors.onBackground)
      Text("请重新扫码授权，或切换本机预览继续验证界面。", fontSize = 12.sp, color = desktopSecondaryInk())
    }
  }
}

@Composable
private fun LinkedCard(record: DesktopLinkRecord) {
  Row(
    Modifier.glassPanel(Color(0x2E34C759), 16.dp, rim = Color(0x7734C759)).padding(16.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.size(10.dp).clip(CircleShape).background(Color(0xFF34C759)))
    Spacer(Modifier.width(12.dp))
    Column(Modifier.weight(1f)) {
      Text("已关联：${record.displayName}", fontWeight = FontWeight.SemiBold)
      Text(
        if (record.simulated) "本机模拟记录（未连接真实手机）" else "设备 ${record.deviceId}",
        fontSize = 12.sp,
        color = desktopSecondaryInk(),
      )
    }
    TextButton(onClick = { continueAfterLink() }) { Text("进入 POPOPX") }
    TextButton(onClick = { DesktopPairingStore.clear(locked = false) }) { Text("解除关联", color = Color(0xFFD70015)) }
  }
}

@Composable
private fun QrCard(
  session: PopopxLinkDeviceSession?,
  offer: LinkOffer?,
  phase: LinkPhase,
  error: String?,
  identity: DesktopDeviceIdentity?,
  nowMs: Long,
  mock: Boolean,
  locked: Boolean,
  onRefresh: () -> Unit,
  onSelfTest: () -> Unit,
  onCopy: () -> Unit,
  onLegacy: () -> Unit,
  onVoucher: () -> Unit,
  legacyAvailable: Boolean,
  showLegacy: Boolean,
) {
  Column(
    Modifier
      .fillMaxWidth()
      .glassPanel(desktopGlassTint(), 22.dp)
      .padding(22.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Text("1", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = DesktopIndigoLight)
      Spacer(Modifier.width(8.dp))
      Text("扫码授权", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
      Spacer(Modifier.weight(1f))
      Text(
        when (phase) {
          LinkPhase.Waiting -> "等待授权"
          LinkPhase.Linked -> "已连接"
          LinkPhase.Locked -> "已锁定"
          LinkPhase.Error -> "需要刷新"
          LinkPhase.Idle -> "准备中"
        },
        fontSize = 12.sp,
        color = if (phase == LinkPhase.Linked) Color(0xFF34C759) else desktopSecondaryInk(),
      )
    }
    Spacer(Modifier.height(18.dp))
    if (identity == null && error == null) {
      Box(Modifier.size(232.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = DesktopIndigo) }
      Text("正在生成设备密钥…", fontSize = 12.sp, color = desktopSecondaryInk())
    } else if (offer != null && offer.isLive(nowMs)) {
      Box(
        Modifier
          .size(244.dp)
          .clip(RoundedCornerShape(18.dp))
          .background(Color.White)
          .padding(8.dp),
      ) {
        QRCode(
          connReq = offer.uri,
          small = false,
          modifier = Modifier,
          padding = PaddingValues(4.dp),
          tintColor = Color(0xFF2D2A6B),
          withLogo = true,
        )
      }
      Spacer(Modifier.height(12.dp))
      Text(
        "链接仅在局域网内有效 · ${((offer.expiresAtMs - nowMs) / 1000).coerceAtLeast(0)} 秒后轮换",
        fontSize = 11.sp,
        color = desktopSecondaryInk(),
      )
      Spacer(Modifier.height(4.dp))
      Text(
        "局域网地址 ${offer.lanAddress}:${offer.port}",
        fontSize = 11.sp,
        color = desktopSecondaryInk(),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    } else {
      Box(
        Modifier.size(244.dp).clip(RoundedCornerShape(18.dp)).background(desktopRaisedTint()),
        contentAlignment = Alignment.Center,
      ) {
        Text("二维码已过期", color = desktopSecondaryInk())
      }
    }
    if (error != null) {
      Spacer(Modifier.height(10.dp))
      Text(error, fontSize = 12.sp, color = Color(0xFFFF453A), textAlign = TextAlign.Center)
    }
    identity?.storageNote?.let {
      Spacer(Modifier.height(8.dp))
      Text(it, fontSize = 11.sp, color = Color(0xFFFF9F0A), textAlign = TextAlign.Center)
    }
    Spacer(Modifier.height(16.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
      Button(
        onClick = onRefresh,
        modifier = Modifier.indigoButton().height(38.dp),
        colors = ButtonDefaults.buttonColors(backgroundColor = Color.Transparent, contentColor = Color.White),
        elevation = ButtonDefaults.elevation(0.dp, 0.dp, 0.dp),
      ) { Text("刷新二维码", fontSize = 13.sp) }
      OutlinedButton(onClick = onCopy, enabled = offer != null, modifier = Modifier.height(38.dp)) {
        Text("复制链接", fontSize = 13.sp)
      }
      OutlinedButton(onClick = onSelfTest, enabled = offer != null, modifier = Modifier.height(38.dp)) {
        Text("本机模拟握手", fontSize = 13.sp)
      }
    }
    Spacer(Modifier.height(14.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
      TextButton(onClick = onVoucher) { Text("使用兑换码", fontSize = 12.sp) }
      if (legacyAvailable) {
        TextButton(onClick = onLegacy) {
          Text(if (showLegacy) "收起旧版配对" else "使用现有手机的旧版配对", fontSize = 12.sp)
        }
      }
    }
    if (!legacyAvailable) {
      Text(
        "兑换码用于激活会员；旧版配对在存在本机资料后可用。",
        fontSize = 10.sp,
        color = desktopSecondaryInk(),
        textAlign = TextAlign.Center,
      )
    }
    if (mock) {
      Spacer(Modifier.height(6.dp))
      Text(
        "本机预览已开启：可跳过扫码验证主界面。",
        fontSize = 11.sp,
        color = Color(0xFFFF9F0A),
        textAlign = TextAlign.Center,
      )
    }
    Text(
      "当前手机版本尚未内置此扫码入口；扫码协议已按 v1 落地，可用「本机模拟握手」验证。",
      fontSize = 10.sp,
      color = desktopSecondaryInk(),
      textAlign = TextAlign.Center,
      modifier = Modifier.padding(top = 6.dp),
    )
  }
}

@Composable
private fun SideCard(
  mock: Boolean,
  onMockChange: (Boolean) -> Unit,
  onContinueLocal: () -> Unit,
  onContinueLinked: () -> Unit,
  linked: DesktopLinkRecord?,
  onShowSync: () -> Unit,
  showSync: Boolean,
) {
  Column(
    Modifier
      .fillMaxWidth()
      .glassPanel(desktopGlassTint(), 22.dp)
      .padding(22.dp),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text("2", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = DesktopIndigoLight)
      Spacer(Modifier.width(8.dp))
      Text("授权后同步", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
    }
    Spacer(Modifier.height(12.dp))
    listOf(
      "身份与会员权益（含 72 小时新会员窗口）" to "会员、徽章与设备绑定写入同一账户",
      "联系人、群组、频道与服务号" to "双向增量同步，端到端加密信封",
      "新消息、已读与撤回状态" to "实时推送，不经过中心服务器",
      "可选的历史快照导入" to "AES-256-GCM，密钥由一次性配对 token 派生",
    ).forEach { (title, note) ->
      Row(Modifier.padding(vertical = 6.dp)) {
        Box(
          Modifier.padding(top = 5.dp).size(6.dp).clip(CircleShape).background(DesktopIndigoLight)
        )
        Spacer(Modifier.width(10.dp))
        Column {
          Text(title, fontSize = 13.sp, fontWeight = FontWeight.Medium)
          Text(note, fontSize = 11.sp, color = desktopSecondaryInk())
        }
      }
    }
    Spacer(Modifier.height(14.dp))
    Divider(color = Color(0x227D7AFF))
    Spacer(Modifier.height(14.dp))
    Text("本机预览（Mock）", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
    Text(
      "仅用于在未持有手机时验证桌面主界面。开关会持久化，可随时在「关联设备」中关闭。",
      fontSize = 11.sp,
      color = desktopSecondaryInk(),
    )
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
      Switch(checked = mock, onCheckedChange = onMockChange, colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = DesktopIndigo))
      Spacer(Modifier.width(10.dp))
      Text(if (mock) "已开启" else "已关闭", fontSize = 12.sp, color = desktopSecondaryInk())
      Spacer(Modifier.weight(1f))
      TextButton(onClick = onContinueLocal) { Text(if (mock) "进入本机预览" else "跳过并按本机预览", fontSize = 12.sp) }
    }
    if (linked != null) {
      Divider(color = Color(0x227D7AFF))
      Spacer(Modifier.height(12.dp))
      Button(
        onClick = onContinueLinked,
        modifier = Modifier.fillMaxWidth().indigoButton().height(40.dp),
        colors = ButtonDefaults.buttonColors(backgroundColor = Color.Transparent, contentColor = Color.White),
        elevation = ButtonDefaults.elevation(0.dp, 0.dp, 0.dp),
      ) { Text("已关联，进入 POPOPX", fontSize = 13.sp) }
    }
    Spacer(Modifier.height(10.dp))
    TextButton(onClick = onShowSync) {
      Text(if (showSync) "收起设备同步协议" else "查看设备同步协议（9 类信封）", fontSize = 12.sp)
    }
    if (showSync) {
      Spacer(Modifier.height(6.dp))
      val kinds = PopopxDeviceSync.Kind.entries
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        kinds.chunked(3).forEach { row ->
          Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            row.forEach { kind ->
              Text(
                kind.name.lowercase().replace('_', ' '),
                fontSize = 9.sp,
                color = DesktopIndigoLight,
                modifier = Modifier
                  .clip(RoundedCornerShape(6.dp))
                  .background(Color(0x167D7AFF))
                  .padding(horizontal = 6.dp, vertical = 3.dp),
              )
            }
          }
        }
      }
      Text(
        "信封格式：PPXSYNC1|kind|id|urlencoded(k=v&…)。关联后由本机 UDP 同步端口收发名录、消息、回执与历史快照；未关联时通道不处理信封。",
        fontSize = 9.sp,
        color = desktopSecondaryInk(),
        modifier = Modifier.padding(top = 6.dp),
      )
    }
  }
}

@Composable
private fun LegacyPairingCard() {
  Column(
    Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 22.dp).padding(18.dp)
  ) {
    Text("旧版手机配对（当前 App Store 版本可用）", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
    Text(
      "使用现有手机连接这台 Mac 的远程主机。仅在与旧版手机应用配对时使用；不会完成 Link-a-Device 账户同步。",
      fontSize = 11.sp,
      color = desktopSecondaryInk(),
    )
    Spacer(Modifier.height(12.dp))
    Box(Modifier.fillMaxWidth().heightIn(min = 420.dp, max = 620.dp)) {
      AddingMobileDevice(
        showTitle = false,
        staleQrCode = remember { mutableStateOf(false) },
        connecting = remember { mutableStateOf(false) },
        close = {},
      )
    }
  }
}

private fun continueAfterLink() {
  val complete = ChatModel.currentUser.value != null
  chatModel.controller.appPrefs.onboardingStage.set(
    if (complete) OnboardingStage.OnboardingComplete else OnboardingStage.Step2_CreateProfile
  )
}
