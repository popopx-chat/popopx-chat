package chat.popopx.desktop.pairing

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.model.ChatModel
import chat.popopx.common.platform.applyDesktopLanguage
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.desktopLanguageForTag
import chat.popopx.common.platform.desktopLanguages
import chat.popopx.common.platform.rememberDesktopLanguageTag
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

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
  val scope = rememberCoroutineScope()
  var syncFailure by remember { mutableStateOf(false) }
  var syncAttempt by remember { mutableStateOf(0) }
  val linkPhase = session?.phase ?: LinkPhase.Idle
  val linkedPhoneName = session?.linkedRecord?.phoneName ?: linked?.phoneName ?: ""

  // Buttons on the gate (LinkedCard "Enter app", SideCard mock paths) skip straight to the
  // silent completion: the identity comes from the link record or its placeholder.
  fun enterAfterLink() {
    scope.launch {
      DesktopLinkSync.finish()
      if (!DesktopLinkSync.completeLinkSilently(DesktopPairingStore.record?.phoneName ?: "")) {
        syncFailure = true
        PhaseTwoLog.write("enter-after-link: completion failed")
      }
    }
  }

  // Handshake → progress → silent sign-in. Timed caps advance the stages when the phone pushes
  // nothing (mock channel / older peer); a real PROFILE_SNAPSHOT or directory frame advances
  // them earlier through DesktopLinkSync.noteEnvelope.
  LaunchedEffect(session?.phase, session?.linkedRecord?.deviceId, syncAttempt) {
    if (session?.phase != LinkPhase.Linked) return@LaunchedEffect
    syncFailure = false
    DesktopLinkSync.begin(linkedPhoneName)
    delay(900)
    withTimeoutOrNull(1_600) {
      snapshotFlow { DesktopLinkSync.stage }.first { it.ordinal >= DesktopLinkSync.Stage.Profile.ordinal }
    }
    DesktopLinkSync.advanceTo(DesktopLinkSync.Stage.Profile)
    delay(1_100)
    withTimeoutOrNull(2_400) {
      snapshotFlow { DesktopLinkSync.stage }.first { it.ordinal >= DesktopLinkSync.Stage.Directory.ordinal }
    }
    DesktopLinkSync.advanceTo(DesktopLinkSync.Stage.Directory)
    delay(900)
    DesktopLinkSync.finish()
    delay(700)
    if (!DesktopLinkSync.completeLinkSilently(linkedPhoneName)) {
      syncFailure = true
      PhaseTwoLog.write("gate completion failed")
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
        Crossfade(targetState = linkPhase == LinkPhase.Linked, animationSpec = tween(450)) { linkedNow ->
          if (linkedNow) {
            SyncProgressCard(
              phoneName = linkedPhoneName,
              failed = syncFailure,
              onRetry = { syncAttempt += 1 },
            )
          } else {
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
        }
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

@Composable
private fun SyncProgressCard(
  phoneName: String,
  failed: Boolean,
  onRetry: () -> Unit,
) {
  val stage = DesktopLinkSync.stage
  val fraction by animateFloatAsState(stage.percent / 100f, animationSpec = tween(650))
  Column(
    Modifier
      .fillMaxWidth()
      .glassPanel(desktopGlassTint(), 22.dp)
      .padding(16.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Box(Modifier.size(8.dp).clip(CircleShape).background(Color(0xFF34C759)))
      Spacer(Modifier.width(8.dp))
      Text(stringResource(MR.strings.shell_sync_title), fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
      Spacer(Modifier.weight(1f))
      Text("${stage.percent}%", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = DesktopIndigoLight)
    }
    if (phoneName.isNotBlank()) {
      Spacer(Modifier.height(4.dp))
      Text(
        stringResource(MR.strings.shell_linked_as, phoneName),
        fontSize = 12.sp,
        color = desktopSecondaryInk(),
        modifier = Modifier.fillMaxWidth(),
      )
    }
    Spacer(Modifier.height(18.dp))
    Box(
      Modifier
        .fillMaxWidth()
        .height(12.dp)
        .clip(RoundedCornerShape(100))
        .background(desktopRaisedTint())
        .specularRim(100.dp, Color.White.copy(alpha = 0.4f), 1.dp),
    ) {
      Box(
        Modifier
          .fillMaxWidth(fraction)
          .fillMaxHeight()
          .clip(RoundedCornerShape(100))
          .background(Brush.horizontalGradient(listOf(DesktopIndigo, DesktopIndigoLight))),
      )
    }
    Spacer(Modifier.height(20.dp))
    val rows = listOf(
      DesktopLinkSync.Stage.Tunnel to MR.strings.shell_sync_stage_tunnel,
      DesktopLinkSync.Stage.Profile to MR.strings.shell_sync_stage_profile,
      DesktopLinkSync.Stage.Directory to MR.strings.shell_sync_stage_directory,
      DesktopLinkSync.Stage.Done to MR.strings.shell_sync_stage_done,
    )
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      rows.forEach { (rowStage, label) ->
        val done = stage.ordinal > rowStage.ordinal || stage == DesktopLinkSync.Stage.Done
        val active = stage == rowStage
        Row(verticalAlignment = Alignment.CenterVertically) {
          Box(
            Modifier
              .size(18.dp)
              .clip(CircleShape)
              .background(
                when {
                  done -> Color(0xFF34C759)
                  active -> Color(0x337D7AFF)
                  else -> Color(0x117D7AFF)
                }
              ),
            contentAlignment = Alignment.Center,
          ) {
            Text(
              when {
                done -> "✓"
                active -> "•"
                else -> ""
              },
              fontSize = 11.sp,
              color = if (done) Color.White else DesktopIndigoLight,
            )
          }
          Spacer(Modifier.width(10.dp))
          Text(
            stringResource(label),
            fontSize = 13.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            color = if (stage.ordinal >= rowStage.ordinal) MaterialTheme.colors.onBackground else desktopSecondaryInk(),
          )
        }
      }
    }
    if (failed) {
      Spacer(Modifier.height(16.dp))
      Text(
        stringResource(MR.strings.shell_sync_failed),
        fontSize = 12.sp,
        color = Color(0xFFFF453A),
        textAlign = TextAlign.Center,
      )
      Spacer(Modifier.height(8.dp))
      Button(
        onClick = onRetry,
        modifier = Modifier.indigoButton().height(38.dp),
        colors = ButtonDefaults.buttonColors(backgroundColor = Color.Transparent, contentColor = Color.White),
        elevation = ButtonDefaults.elevation(0.dp, 0.dp, 0.dp),
      ) { Text(stringResource(MR.strings.shell_sync_retry), fontSize = 13.sp) }
    }
    Text(
      stringResource(MR.strings.shell_sync_hint),
      fontSize = 10.sp,
      color = desktopSecondaryInk(),
      textAlign = TextAlign.Center,
      modifier = Modifier.padding(top = 14.dp),
    )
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
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text("2", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = DesktopIndigoLight)
      Spacer(Modifier.width(8.dp))
      Text(stringResource(MR.strings.shell_benefits_title), fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
    }
    Spacer(Modifier.height(8.dp))
    listOf(
      stringResource(MR.strings.shell_benefit_identity) to stringResource(MR.strings.shell_benefit_identity_note),
      stringResource(MR.strings.shell_benefit_contacts) to stringResource(MR.strings.shell_benefit_contacts_note),
      stringResource(MR.strings.shell_benefit_messages) to stringResource(MR.strings.shell_benefit_messages_note),
      stringResource(MR.strings.shell_benefit_history) to stringResource(MR.strings.shell_benefit_history_note),
    ).forEach { (title, note) ->
      Row(Modifier.padding(vertical = 4.dp)) {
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
