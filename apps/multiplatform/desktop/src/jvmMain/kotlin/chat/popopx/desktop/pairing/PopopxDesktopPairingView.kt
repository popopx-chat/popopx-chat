package chat.popopx.desktop.pairing

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import chat.popopx.common.model.User
import chat.popopx.common.platform.applyDesktopLanguage
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.desktopLanguageForTag
import chat.popopx.common.platform.desktopLanguages
import chat.popopx.common.platform.rememberDesktopLanguageTag
import chat.popopx.common.views.badges.BadgesRedeemCodeView
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.ProfileImage
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.newchat.QRCode
import chat.popopx.common.views.onboarding.OnboardingStage
import chat.popopx.common.views.remote.AddingMobileDevice
import chat.popopx.desktop.shell.DesktopIndigo
import chat.popopx.desktop.shell.DesktopIndigoLight
import chat.popopx.desktop.shell.desktopCanvasBrush
import chat.popopx.desktop.shell.desktopGlassTint
import chat.popopx.desktop.shell.desktopRaisedTint
import chat.popopx.desktop.shell.desktopSecondaryInk
import chat.popopx.desktop.shell.glassPanel
import chat.popopx.desktop.shell.indigoButton
import chat.popopx.desktop.shell.specularRim
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The waiting page's action controls share one vertical policy: a minimum height and real content
 * padding instead of a fixed box just taller than a 13sp glyph. A fixed `.height(32.dp)` clipped
 * the second line once a locale's label wrapped (or squeezed it into an ellipsis), and five
 * locales have five different label lengths; the min-height form lets the Material button keep
 * its single-line centring and grow if a font scale needs it.
 */
internal object PopopxPairingActionMetrics {
  val minHeight = 36.dp
  val contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
}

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

  // The gate is a three-step machine derived from the link record. An unconfirmed real link means
  // step one (device binding) finished, so the account picker and then the per-account devices QR
  // take over the whole window — the scan page must not remain as a banner behind them. Simulated
  // (Developer tools self-test) and confirmed records keep the linked-card shortcuts below.
  if (linked != null && !locked) {
    val selected = PopopxDesktopGateFlow.selectedUser
    when {
      PopopxDesktopGateFlow.step(linked) == PopopxDesktopGateFlow.Step.Connect && selected != null -> {
        GateConnectStep(selected)
        return
      }
      PopopxDesktopGateFlow.step(linked) == PopopxDesktopGateFlow.Step.ChooseUser -> {
        GateChooseUserStep(linked)
        return
      }
    }
  }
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
  // The handshake session lives in the process-wide host, not in this composition. A successful
  // scan persists the record and this page unmounts on the very next recomposition while the
  // phone is still retransmitting its PPX-LINK; a dispose-time stop would close the socket the
  // phone needs. Only clearing the link (sign-out/unlink) stops the host.
  var session by remember { mutableStateOf<PopopxLinkDeviceSession?>(null) }
  LaunchedEffect(identity) {
    session = identity?.let { PopopxLinkDeviceHost.acquire(it) }
  }
  LaunchedEffect(Unit) {
    while (true) {
      delay(1_000)
      nowMs = System.currentTimeMillis()
    }
  }
  val scope = rememberCoroutineScope()
  val linkPhase = session?.phase ?: LinkPhase.Idle

  // Buttons on the scan page (LinkedCard "Enter app", SideCard mock paths) skip straight to the
  // silent completion. Only simulated/confirmed records and the Mock switch ever reach them: a
  // real unconfirmed link returns above into the step-two picker.
  fun enterAfterLink() {
    scope.launch {
      if (!DesktopLinkSync.completeLinkSilently(DesktopPairingStore.record?.phoneName ?: "")) {
        PhaseTwoLog.write("enter-after-link: completion failed")
      }
    }
  }

  BoxWithConstraints(Modifier.fillMaxSize().background(desktopCanvasBrush())) {
    val wide = maxWidth >= 900.dp
    Column(
      Modifier
        .fillMaxSize()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = if (wide) 48.dp else 24.dp, vertical = 16.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      PairingBrandHeader()
      Spacer(Modifier.height(12.dp))
      if (locked) {
        LockedBanner()
        Spacer(Modifier.height(10.dp))
      }
      if (linked != null && !locked) {
        LinkedCard(linked, onEnter = { enterAfterLink() })
        Spacer(Modifier.height(12.dp))
      }
      val mainCard: @Composable () -> Unit = {
        QrCard(
          session = session,
          offer = session?.offer,
          phase = linkPhase,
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
      if (wide) {
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.Top) {
          Box(Modifier.weight(1.05f)) { mainCard() }
          Box(Modifier.weight(0.95f)) {
            SideCard(
              mock = mock,
              onMockChange = { DesktopPairingStore.setMock(it) },
              onContinueLocal = {
                DesktopPairingStore.setMock(true)
                enterAfterLink()
              },
              onContinueLinked = { enterAfterLink() },
              linked = linked,
              onShowSync = { showSyncSkeleton = !showSyncSkeleton },
              showSync = showSyncSkeleton,
            )
          }
        }
      } else {
        mainCard()
        Spacer(Modifier.height(20.dp))
        SideCard(
          mock = mock,
          onMockChange = { DesktopPairingStore.setMock(it) },
          onContinueLocal = {
            DesktopPairingStore.setMock(true)
            enterAfterLink()
          },
          onContinueLinked = { enterAfterLink() },
          linked = linked,
          onShowSync = { showSyncSkeleton = !showSyncSkeleton },
          showSync = showSyncSkeleton,
        )
      }
      if (showLegacy && chatModel.currentUser.value != null) {
        Spacer(Modifier.height(16.dp))
        LegacyPairingCard()
      }
      Spacer(Modifier.height(12.dp))
      Text(
        stringResource(MR.strings.shell_pairing_footer),
        fontSize = 11.sp,
        color = desktopSecondaryInk(),
      )
    }
    // Quick language switch while pairing: the full 21-language iOS set, applied and persisted
    // immediately so the whole gate re-renders in the chosen language.
    QuickLanguageCapsule(Modifier.align(Alignment.TopEnd).padding(16.dp))
  }
}

/**
 * Step two: pick the account this phone session will fill. The list comes from the core
 * ([DesktopLinkSync.listGateUsers]), so a profile retained from a previous authorization appears
 * next to anything created since. Picking a row activates it and arms that account's devices QR;
 * nothing here completes onboarding.
 */
@Composable
private fun GateChooseUserStep(record: DesktopLinkRecord) {
  val scope = rememberCoroutineScope()
  var users by remember { mutableStateOf<List<User>?>(null) }
  var busy by remember { mutableStateOf(false) }
  var failed by remember { mutableStateOf(false) }
  // The core store opens asynchronously; poll until it can answer. A null answer means "not open
  // yet" and must never render as an empty account list — that conflation deadlocked the picker
  // on machines whose store was still initializing when step two first composed.
  LaunchedEffect(Unit) {
    while (users == null) {
      users = DesktopLinkSync.listGateUsers()
      if (users == null) delay(300)
    }
  }

  fun activate(pick: suspend () -> User?) {
    if (busy) return
    busy = true
    failed = false
    scope.launch {
      // A failed pick (store still opening beyond the wait, creation refused) leaves the picker
      // where it is and keeps every row clickable: the machine must never deadlock here.
      failed = !PopopxDesktopGateFlow.applyPick(pick())
      busy = false
    }
  }

  BoxWithConstraints(Modifier.fillMaxSize().background(desktopCanvasBrush())) {
    Column(
      Modifier
        .fillMaxSize()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 24.dp, vertical = 16.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      PairingBrandHeader()
      Spacer(Modifier.height(16.dp))
      Column(
        Modifier.widthIn(max = 520.dp).fillMaxWidth().glassPanel(desktopGlassTint(), 22.dp).padding(18.dp),
      ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text("2", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = DesktopIndigoLight)
          Spacer(Modifier.width(8.dp))
          Text(stringResource(MR.strings.shell_gate_choose_user_title), fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
        }
        Spacer(Modifier.height(6.dp))
        Text(stringResource(MR.strings.shell_gate_choose_user_note), fontSize = 12.sp, color = desktopSecondaryInk())
        Spacer(Modifier.height(12.dp))
        val list = users
        if (list == null) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = DesktopIndigo)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(MR.strings.shell_gate_starting), fontSize = 12.sp, color = desktopSecondaryInk())
          }
        } else {
          Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            list.forEach { user ->
              GateUserRow(
                user = user,
                current = user.userId == chatModel.currentUser.value?.userId,
                enabled = !busy,
              ) {
                activate { if (DesktopLinkSync.activateGateUser(user)) ChatModel.currentUser.value else null }
              }
            }
            GateNewUserRow(record.displayName, enabled = !busy) {
              activate { DesktopLinkSync.createGateUser() }
            }
          }
        }
        if (failed) {
          Spacer(Modifier.height(10.dp))
          Text(stringResource(MR.strings.shell_gate_user_failed), fontSize = 12.sp, color = Color(0xFFFF453A))
        }
      }
      Spacer(Modifier.height(12.dp))
      // The gate allows exactly one way back: sign out clears the unconfirmed link and returns to
      // step one, where another phone (or this one) can scan a fresh authorization code.
      TextButton(onClick = { DesktopSignOut.requestSignOut() }) {
        Text(stringResource(MR.strings.shell_sign_out), color = Color(0xFFFF453A))
      }
    }
  }
}

/**
 * Step three: the picked account's own "Use from desktop" QR. This is the same devices-QR wire the
 * workbench overlay uses ([AddingMobileDevice] → `startRemoteHost`), bound to the now-active user.
 * The page is the whole window — no rail, tabs or modals exist behind it — and the only escapes are
 * "choose another account" and Sign out. Completion is event-driven: when the phone connects, the
 * session observer in [DesktopLinkSync] authorizes the held frames and completes onboarding.
 */
@Composable
private fun GateConnectStep(user: User) {
  // Step three reruns the session start until the core is running: the store may still be
  // opening when this page first composes, and a failed startChat must not park the QR on a
  // spinner with no retry (the phone has nothing to scan in that state).
  LaunchedEffect(user.userId) {
    while (chatModel.chatRunning.value != true) {
      DesktopLinkSync.ensureGateChatRunning()
      delay(2_000)
    }
  }
  BoxWithConstraints(Modifier.fillMaxSize().background(desktopCanvasBrush())) {
    Column(
      Modifier
        .fillMaxSize()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 24.dp, vertical = 16.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      PairingBrandHeader()
      Spacer(Modifier.height(16.dp))
      Column(
        Modifier.widthIn(max = 520.dp).fillMaxWidth().glassPanel(desktopGlassTint(), 22.dp).padding(18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
          Text("3", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = DesktopIndigoLight)
          Spacer(Modifier.width(8.dp))
          Text(
            stringResource(MR.strings.shell_gate_scan_user_title, user.displayName),
            fontWeight = FontWeight.SemiBold,
            fontSize = 16.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
        Spacer(Modifier.height(6.dp))
        Text(
          stringResource(MR.strings.shell_gate_scan_user_note),
          fontSize = 12.sp,
          color = desktopSecondaryInk(),
          textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(10.dp))
        if (chatModel.chatRunning.value == true) {
          Box(Modifier.fillMaxWidth().heightIn(min = 420.dp, max = 620.dp)) {
            AddingMobileDevice(
              showTitle = false,
              staleQrCode = remember { mutableStateOf(false) },
              connecting = remember { mutableStateOf(false) },
              // A foreign session or a cleared pairing must not silently lift this page; the only
              // exits are the two buttons below and the phone's own confirmation.
              close = {},
            )
          }
        } else {
          Box(Modifier.fillMaxWidth().height(200.dp), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
              CircularProgressIndicator(color = DesktopIndigo)
              Spacer(Modifier.height(10.dp))
              Text(stringResource(MR.strings.shell_gate_starting), fontSize = 12.sp, color = desktopSecondaryInk())
            }
          }
        }
        TextButton(onClick = { PopopxDesktopGateFlow.backToUsers() }) {
          Text(stringResource(MR.strings.shell_gate_back_to_users), fontSize = 13.sp)
        }
      }
      Spacer(Modifier.height(8.dp))
      TextButton(onClick = { DesktopSignOut.requestSignOut() }) {
        Text(stringResource(MR.strings.shell_sign_out), color = Color(0xFFFF453A))
      }
    }
  }
}

@Composable
private fun GateUserRow(user: User, current: Boolean, enabled: Boolean, onClick: () -> Unit) {
  val interaction = remember { MutableInteractionSource() }
  Row(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(14.dp))
      .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
      .padding(horizontal = 10.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    ProfileImage(size = 40.dp, image = user.image)
    Spacer(Modifier.width(12.dp))
    Column(Modifier.weight(1f)) {
      Text(user.displayName, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
      val sub = user.fullName.ifBlank { user.localDisplayName }
      if (sub.isNotBlank() && sub != user.displayName) {
        Text(sub, fontSize = 11.sp, color = desktopSecondaryInk(), maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
    }
    if (current) {
      Text(stringResource(MR.strings.shell_switch_user_current), fontSize = 10.sp, color = DesktopIndigoLight)
      Spacer(Modifier.width(6.dp))
    }
    Text("›", fontSize = 16.sp, color = desktopSecondaryInk())
  }
}

@Composable
private fun GateNewUserRow(suggestedName: String, enabled: Boolean, onClick: () -> Unit) {
  val interaction = remember { MutableInteractionSource() }
  Row(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(14.dp))
      .background(Color(0x117D7AFF))
      .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
      .padding(horizontal = 10.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.size(40.dp).clip(CircleShape).background(desktopRaisedTint()), contentAlignment = Alignment.Center) {
      Icon(painterResource(MR.images.ic_manage_accounts), contentDescription = null, modifier = Modifier.size(20.dp), tint = DesktopIndigoLight)
    }
    Spacer(Modifier.width(12.dp))
    Column(Modifier.weight(1f)) {
      Text(stringResource(MR.strings.shell_gate_new_user), fontSize = 14.sp, fontWeight = FontWeight.Medium)
      Text(suggestedName, fontSize = 11.sp, color = desktopSecondaryInk(), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    Text("+", fontSize = 16.sp, color = DesktopIndigoLight)
  }
}

@Composable
private fun QuickLanguageCapsule(modifier: Modifier = Modifier) {
  var open by remember { mutableStateOf(false) }
  val tag = rememberDesktopLanguageTag()
  val current = desktopLanguageForTag(tag)
  Box(modifier) {
    Row(
      Modifier
        .clip(RoundedCornerShape(100))
        .background(desktopRaisedTint())
        .specularRim(100.dp, Color.White.copy(alpha = 0.45f), 1.dp)
        .clickable(
          interactionSource = remember { MutableInteractionSource() },
          indication = null,
        ) { open = true }
        .padding(horizontal = 12.dp, vertical = 7.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Icon(
        painterResource(MR.images.ic_translate),
        contentDescription = null,
        modifier = Modifier.size(14.dp),
        tint = desktopSecondaryInk(),
      )
      Text(current.nativeName, fontSize = 12.sp, color = MaterialTheme.colors.onBackground)
      Text("▾", fontSize = 10.sp, color = desktopSecondaryInk())
    }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
      desktopLanguages.forEach { language ->
        DropdownMenuItem(onClick = {
          open = false
          applyDesktopLanguage(language.tag)
        }) {
          Text(
            language.displayName + if (language.tag == tag) "  ✓" else "",
            fontSize = 13.sp,
          )
        }
      }
    }
  }
}

@Composable
private fun PairingBrandHeader() {
  Column(horizontalAlignment = Alignment.CenterHorizontally) {
    Image(
      painter = androidx.compose.ui.res.painterResource("brand/popopx_appicon.png"),
      contentDescription = "POPOPX",
      modifier = Modifier.size(50.dp),
    )
    Spacer(Modifier.height(8.dp))
    Text(stringResource(MR.strings.shell_pairing_title), fontSize = 22.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colors.onBackground)
    Spacer(Modifier.height(4.dp))
    Text(
      stringResource(MR.strings.shell_pairing_subtitle),
      fontSize = 13.sp,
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
      Text(stringResource(MR.strings.shell_locked_banner), fontWeight = FontWeight.SemiBold, color = MaterialTheme.colors.onBackground)
      Text(stringResource(MR.strings.shell_locked_hint), fontSize = 12.sp, color = desktopSecondaryInk())
    }
  }
}

@Composable
private fun LinkedCard(record: DesktopLinkRecord, onEnter: () -> Unit) {
  Row(
    Modifier.glassPanel(Color(0x2E34C759), 16.dp, rim = Color(0x7734C759)).padding(12.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.size(10.dp).clip(CircleShape).background(Color(0xFF34C759)))
    Spacer(Modifier.width(12.dp))
    Column(Modifier.weight(1f)) {
      Text(stringResource(MR.strings.shell_linked_as, record.displayName), fontWeight = FontWeight.SemiBold)
      Text(
        if (record.simulated) stringResource(MR.strings.shell_mock_record) else stringResource(MR.strings.shell_device_id, record.deviceId),
        fontSize = 12.sp,
        color = desktopSecondaryInk(),
      )
    }
    TextButton(onClick = onEnter) { Text(stringResource(MR.strings.shell_enter_app)) }
    // Full-strength system red (iOS `systemRed` in dark appearance): the old #D70015 sat close to
    // the glass panel's luminance and read as body text instead of a destructive action.
    TextButton(onClick = { DesktopPairingStore.clear(locked = false) }) {
      Text(stringResource(MR.strings.shell_unlink), color = Color(0xFFFF453A), fontWeight = FontWeight.Medium)
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PairingActionButtons(
  offerPresent: Boolean,
  showSelfTest: Boolean,
  onRefresh: () -> Unit,
  onCopy: () -> Unit,
  onSelfTest: () -> Unit,
) {
  FlowRow(
    horizontalArrangement = Arrangement.spacedBy(10.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
    itemVerticalAlignment = Alignment.CenterVertically,
  ) {
    Button(
      onClick = onRefresh,
      modifier = Modifier.indigoButton().heightIn(min = PopopxPairingActionMetrics.minHeight),
      colors = ButtonDefaults.buttonColors(backgroundColor = Color.Transparent, contentColor = Color.White),
      elevation = ButtonDefaults.elevation(0.dp, 0.dp, 0.dp),
      contentPadding = PopopxPairingActionMetrics.contentPadding,
    ) {
      Text(stringResource(MR.strings.shell_refresh_qr), fontSize = 13.sp, maxLines = 1)
    }
    OutlinedButton(
      onClick = onCopy,
      enabled = offerPresent,
      modifier = Modifier.heightIn(min = PopopxPairingActionMetrics.minHeight),
      contentPadding = PopopxPairingActionMetrics.contentPadding,
    ) {
      Text(stringResource(MR.strings.shell_copy_link), fontSize = 13.sp, maxLines = 1)
    }
    // The loopback self-test completes a link without any phone, so it is a Developer tools
    // affordance only; with Developer tools off the QR scan is the sole way in.
    if (showSelfTest) {
      OutlinedButton(
        onClick = onSelfTest,
        enabled = offerPresent,
        modifier = Modifier.heightIn(min = PopopxPairingActionMetrics.minHeight),
        contentPadding = PopopxPairingActionMetrics.contentPadding,
      ) {
        Text(stringResource(MR.strings.shell_mock_handshake), fontSize = 13.sp, maxLines = 1)
      }
    }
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
      .padding(16.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Text("1", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = DesktopIndigoLight)
      Spacer(Modifier.width(8.dp))
      Text(stringResource(MR.strings.shell_scan_title), fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
      Spacer(Modifier.weight(1f))
      Text(
        stringResource(
          when (phase) {
            LinkPhase.Waiting -> MR.strings.shell_phase_waiting
            LinkPhase.Linked -> MR.strings.shell_phase_linked
            LinkPhase.Locked -> MR.strings.shell_phase_locked
            LinkPhase.Error -> MR.strings.shell_phase_error
            LinkPhase.Idle -> MR.strings.shell_phase_idle
          }
        ),
        fontSize = 12.sp,
        color = if (phase == LinkPhase.Linked) Color(0xFF34C759) else desktopSecondaryInk(),
      )
    }
    Spacer(Modifier.height(10.dp))
    if (identity == null && error == null) {
      Box(Modifier.size(196.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = DesktopIndigo) }
      Text(stringResource(MR.strings.shell_generating_keys), fontSize = 12.sp, color = desktopSecondaryInk())
    } else if (offer != null && offer.isLive(nowMs)) {
      Box(
        Modifier
          .size(196.dp)
          .clip(RoundedCornerShape(18.dp))
          .background(Color.White)
          .padding(6.dp),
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
      Spacer(Modifier.height(6.dp))
      Text(
        stringResource(MR.strings.shell_link_ttl, ((offer.expiresAtMs - nowMs) / 1000).coerceAtLeast(0).toInt()),
        fontSize = 11.sp,
        color = desktopSecondaryInk(),
      )
      Spacer(Modifier.height(2.dp))
      Text(
        stringResource(MR.strings.shell_lan_address, offer.lanAddress, offer.port),
        fontSize = 11.sp,
        color = desktopSecondaryInk(),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    } else {
      Box(
        Modifier.size(196.dp).clip(RoundedCornerShape(18.dp)).background(desktopRaisedTint()),
        contentAlignment = Alignment.Center,
      ) {
        Text(
          stringResource(if (offer == null) MR.strings.shell_phase_error else MR.strings.shell_qr_expired),
          color = desktopSecondaryInk(),
        )
      }
    }
    if (error != null) {
      Spacer(Modifier.height(6.dp))
      Text(error, fontSize = 12.sp, color = Color(0xFFFF453A), textAlign = TextAlign.Center)
    }
    identity?.storageNote?.let {
      Spacer(Modifier.height(6.dp))
      Text(it, fontSize = 11.sp, color = Color(0xFFFF9F0A), textAlign = TextAlign.Center)
    }
    Spacer(Modifier.height(10.dp))
    // FlowRow, not Row: with the fixed 32dp height gone, a long locale must be allowed to move a
    // whole button to the next line instead of squeezing three labels into one line and clipping.
    PairingActionButtons(
      offerPresent = offer != null,
      showSelfTest = chatModel.controller.appPrefs.developerTools.get(),
      onRefresh = onRefresh,
      onCopy = onCopy,
      onSelfTest = onSelfTest,
    )
    Spacer(Modifier.height(8.dp))
    // The gate is mandatory: with Developer tools off, scanning the QR is the only way forward.
    // Voucher and legacy pairing stay reachable for development builds only.
    if (chatModel.controller.appPrefs.developerTools.get()) {
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onVoucher) { Text(stringResource(MR.strings.shell_use_voucher), fontSize = 12.sp) }
        if (legacyAvailable) {
          TextButton(onClick = onLegacy) {
            Text(stringResource(if (showLegacy) MR.strings.shell_legacy_hide else MR.strings.shell_legacy_show), fontSize = 12.sp)
          }
        }
      }
    }
    if (!legacyAvailable) {
      Text(
        stringResource(MR.strings.shell_pairing_hint),
        fontSize = 10.sp,
        color = desktopSecondaryInk(),
        textAlign = TextAlign.Center,
      )
    }
    if (mock) {
      Spacer(Modifier.height(4.dp))
      Text(
        stringResource(MR.strings.shell_mock_on_hint),
        fontSize = 11.sp,
        color = Color(0xFFFF9F0A),
        textAlign = TextAlign.Center,
      )
    }
    // Dev-facing wire-status note (it advertises Simulate handshake); hidden with the button.
    if (chatModel.controller.appPrefs.developerTools.get()) {
      Text(
        stringResource(MR.strings.shell_field_note),
        fontSize = 10.sp,
        color = desktopSecondaryInk(),
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(top = 4.dp),
      )
    }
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
      .padding(16.dp),
  ) {
    Text(stringResource(MR.strings.shell_gate_next_title), fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
    Spacer(Modifier.height(8.dp))
    // The three steps of the flow, spelled out where the old benefit list used to claim a full
    // sync after authorization: step one binds this Mac only; contacts, messages and account
    // assets arrive at step three, after the account is picked and its devices QR is scanned.
    listOf(
      Triple("1", stringResource(MR.strings.shell_gate_step_bind), stringResource(MR.strings.shell_gate_step_bind_note)),
      Triple("2", stringResource(MR.strings.shell_gate_step_pick), stringResource(MR.strings.shell_gate_step_pick_note)),
      Triple("3", stringResource(MR.strings.shell_gate_step_sync), stringResource(MR.strings.shell_gate_step_sync_note)),
    ).forEachIndexed { index, (badge, title, note) ->
      Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.Top) {
        Box(
          Modifier
            .padding(top = 2.dp)
            .size(16.dp)
            .clip(CircleShape)
            .background(if (index == 0) Color(0x337D7AFF) else Color(0x117D7AFF)),
          contentAlignment = Alignment.Center,
        ) {
          Text(badge, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = if (index == 0) DesktopIndigoLight else desktopSecondaryInk())
        }
        Spacer(Modifier.width(10.dp))
        Column {
          Text(title, fontSize = 13.sp, fontWeight = FontWeight.Medium)
          Text(note, fontSize = 11.sp, color = desktopSecondaryInk())
        }
      }
    }
    Spacer(Modifier.height(10.dp))
    // Mock/self-test entry is a Developer tools affordance; a normal gate offers no way past the scan.
    if (chatModel.controller.appPrefs.developerTools.get()) {
      Divider(color = Color(0x227D7AFF))
      Spacer(Modifier.height(10.dp))
      Text(stringResource(MR.strings.shell_mock_title), fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
      Text(
        stringResource(MR.strings.shell_pairing_mock_desc),
        fontSize = 11.sp,
        color = desktopSecondaryInk(),
      )
      Spacer(Modifier.height(6.dp))
      Row(verticalAlignment = Alignment.CenterVertically) {
        Switch(checked = mock, onCheckedChange = onMockChange, colors = SwitchDefaults.colors(checkedThumbColor = Color.White, checkedTrackColor = DesktopIndigo))
        Spacer(Modifier.width(10.dp))
        Text(stringResource(if (mock) MR.strings.shell_on else MR.strings.shell_off), fontSize = 12.sp, color = desktopSecondaryInk())
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onContinueLocal) { Text(stringResource(if (mock) MR.strings.shell_enter_mock else MR.strings.shell_skip_mock), fontSize = 12.sp) }
      }
    }
    if (linked != null) {
      Divider(color = Color(0x227D7AFF))
      Spacer(Modifier.height(12.dp))
      Button(
        onClick = onContinueLinked,
        modifier = Modifier.fillMaxWidth().indigoButton().height(36.dp),
        colors = ButtonDefaults.buttonColors(backgroundColor = Color.Transparent, contentColor = Color.White),
        elevation = ButtonDefaults.elevation(0.dp, 0.dp, 0.dp),
      ) { Text(stringResource(MR.strings.shell_linked_enter), fontSize = 13.sp) }
    }
    // Sync-kind debug list: Developer tools only, so the gate surface stays scan-or-nothing.
    if (chatModel.controller.appPrefs.developerTools.get()) {
      Spacer(Modifier.height(6.dp))
      TextButton(onClick = onShowSync) {
        Text(stringResource(if (showSync) MR.strings.shell_sync_hide else MR.strings.shell_sync_show), fontSize = 12.sp)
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
          stringResource(MR.strings.shell_sync_explainer),
          fontSize = 9.sp,
          color = desktopSecondaryInk(),
          modifier = Modifier.padding(top = 6.dp),
        )
      }
    }
  }
}

@Composable
private fun LegacyPairingCard() {
  Column(
    Modifier.fillMaxWidth().glassPanel(desktopRaisedTint(), 22.dp).padding(18.dp)
  ) {
    Text(stringResource(MR.strings.shell_legacy_title), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
    Text(
      stringResource(MR.strings.shell_legacy_desc),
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
