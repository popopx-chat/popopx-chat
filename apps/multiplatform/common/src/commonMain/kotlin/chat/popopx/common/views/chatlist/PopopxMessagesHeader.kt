package chat.popopx.common.views.chatlist

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Divider
import androidx.compose.material.DropdownMenu
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.popopx.common.mesh.PopopxBluetoothState
import chat.popopx.common.mesh.PopopxMeshKillSwitch
import chat.popopx.common.meshtastic.PopopxMeshtasticConnectivity
import chat.popopx.common.meshtastic.PopopxMeshtasticConnectivityState
import chat.popopx.common.meshtastic.PopopxMeshtasticRuntime
import chat.popopx.common.meshtastic.popopxMeshtasticConnectivity
import chat.popopx.common.model.User
import chat.popopx.common.model.UserNetworkInfo
import chat.popopx.common.model.UserNetworkType
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.platform.chatModel
import chat.popopx.common.ui.components.LocalPopopxToast
import chat.popopx.common.ui.components.PopopxToastTone
import chat.popopx.common.ui.glass.PopopxGlassTier
import chat.popopx.common.ui.glass.popopxGlassRim
import chat.popopx.common.ui.glass.popopxSpringPress
import chat.popopx.common.ui.glass.style
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxCanvas
import chat.popopx.common.ui.theme.PopopxDangerFill
import chat.popopx.common.ui.theme.PopopxHairlineStrong
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxMeshInk
import chat.popopx.common.ui.theme.PopopxSeparator
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSuccessInk
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.ui.theme.PopopxWarningInk
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassMaterial
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassTopBar
import chat.popopx.common.ui.theme.popopxReducedMotion
import chat.popopx.common.commerce.PopopxMembershipPhase
import chat.popopx.common.commerce.popopxExpiredHomeBadgeVisible
import chat.popopx.common.views.commerce.PopopxBadgeCapsule
import chat.popopx.common.views.commerce.rememberPopopxMembershipPhase
import chat.popopx.common.views.commerce.showPopopxBadgePaywall
import chat.popopx.common.views.helpers.AppBarHeight
import chat.popopx.common.views.helpers.fontSizeSqrtMultiplier
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.helpers.withBGApi
import chat.popopx.common.views.localauth.PopopxPanicWipeUiState
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// The Android port of iOS `PopopxTelemetryHeader` (apps/ios/Shared/Navigation/PopopxTelemetryHeader.swift):
// brand mark (panic entry), identity capsule and the plus menu, in the same order and with the same 4dp
// gaps and 16dp margins. Since the 2026-12-01 top-bar round the iOS row carries **two segments only** —
// mark + identity on the left, "+" on the right; the status capsules and the membership capsule moved
// into `PopopxHomeStatusRow` below the filter bar, so they are not drawn here.
//
// The header is mounted only from `ChatListToolbar` under `appPlatform.isAndroid`, and ChatListView selects
// the top layout on the same platform, so the desktop tree (and its snapshot baselines) is untouched.

// iOS `headerIdentityMaxWidth` is 240 since the status pills left the row; the name's own cap is
// that minus the 16×2 insets, the 18pt person symbol, the 11pt chevron and two 4pt gaps (240 − 69).
private val PopopxIdentityMaxWidth = 240.dp
private val PopopxIdentityNameMaxWidth = 171.dp

@Composable
internal fun PopopxMessagesHeader(
  identity: @Composable RowScope.() -> Unit,
  panicWipe: PopopxPanicWipeUiState?,
  buttons: List<@Composable RowScope.() -> Unit>,
  showNewChat: Boolean,
  onAddFriend: () -> Unit,
  onStartGroupChat: () -> Unit,
  onCreateChannel: () -> Unit,
  onScan: () -> Unit,
  onMyQR: () -> Unit,
  onMintLink: () -> Unit,
  onArchivedContacts: (() -> Unit)? = null,
) {
  if (appPlatform.isAndroid) {
    LiquidGlassTopBar(
      modifier = Modifier
        .fillMaxWidth()
        .statusBarsPadding()
        .padding(horizontal = 8.dp, vertical = 4.dp)
        .height((AppBarHeight * fontSizeSqrtMultiplier) - 8.dp),
      material = LiquidGlassMaterial.Clear,
      cornerRadius = 24.dp,
      contentPadding = PaddingValues(horizontal = PopopxSpace.s, vertical = 0.dp),
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
    ) {
      PopopxMessagesHeaderContent(
        identity = identity,
        panicWipe = panicWipe,
        buttons = buttons,
        showNewChat = showNewChat,
        onAddFriend = onAddFriend,
        onStartGroupChat = onStartGroupChat,
        onCreateChannel = onCreateChannel,
        onScan = onScan,
        onMyQR = onMyQR,
        onMintLink = onMintLink,
        onArchivedContacts = onArchivedContacts,
      )
    }
  } else {
    Row(
      Modifier
        .fillMaxWidth()
        .background(PopopxCanvas)
        .statusBarsPadding()
        .padding(horizontal = PopopxSpace.m)
        .height(AppBarHeight * fontSizeSqrtMultiplier),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)
    ) {
      PopopxMessagesHeaderContent(
        identity = identity,
        panicWipe = panicWipe,
        buttons = buttons,
        showNewChat = showNewChat,
        onAddFriend = onAddFriend,
        onStartGroupChat = onStartGroupChat,
        onCreateChannel = onCreateChannel,
        onScan = onScan,
        onMyQR = onMyQR,
        onMintLink = onMintLink,
        onArchivedContacts = onArchivedContacts,
      )
    }
  }
}

@Composable
private fun RowScope.PopopxMessagesHeaderContent(
  identity: @Composable RowScope.() -> Unit,
  panicWipe: PopopxPanicWipeUiState?,
  buttons: List<@Composable RowScope.() -> Unit>,
  showNewChat: Boolean,
  onAddFriend: () -> Unit,
  onStartGroupChat: () -> Unit,
  onCreateChannel: () -> Unit,
  onScan: () -> Unit,
  onMyQR: () -> Unit,
  onMintLink: () -> Unit,
  onArchivedContacts: (() -> Unit)?,
) {
  PopopxBrandMark(panicWipe)
  identity()
  Spacer(Modifier.weight(1f))
  buttons.forEach { it() }
  if (showNewChat) {
    PopopxPlusMenu(
      onAddFriend = onAddFriend,
      onStartGroupChat = onStartGroupChat,
      onCreateChannel = onCreateChannel,
      onScan = onScan,
      onMyQR = onMyQR,
      onMintLink = onMintLink,
      onArchivedContacts = onArchivedContacts,
    )
  }
}

/**
 * `PopopxPanicWipeTrigger` (:504-528): a 24dp brand mark inside a 44dp hit target. Three taps arm the
 * panic wipe only while the mesh fuse is on — with the fuse off there is no confirmation surface to
 * back out of, so arming would be a state with no exit (the same rule iOS states in the header comment).
 */
@Composable
private fun PopopxBrandMark(panicWipe: PopopxPanicWipeUiState?) {
  val fuseOn by remember { PopopxMeshKillSwitch.shared.isEnabled }.collectAsState()
  Box(
    Modifier
      .size(PopopxSize.control)
      .clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = LocalIndication.current
      ) {
        if (fuseOn) panicWipe?.tap()
      },
    contentAlignment = Alignment.Center
  ) {
    // iOS draws the `popopx_app_icon` asset itself — 24×24, `.rect(cornerRadius: 8, style: .continuous)`,
    // no tint — rather than a monochrome glyph, so the mark keeps its own colours in both themes.
    Image(
      painterResource(MR.images.popopx_app_icon),
      "POPOPX",
      Modifier.size(24.dp).clip(RoundedCornerShape(8.dp)),
    )
  }
}

/**
 * `PopopxIdentitySwitcher` (:247-341): person glyph, the active profile's display name truncated at its
 * own 171dp cap, and a chevron at 0.7 opacity. The capsule stays ≤240dp wide and 48dp high, on the card
 * material with the inner hairline — the same object the status pills are.
 *
 * The tap target *is* the picker on iOS (`Picker` with `.menu` style): one list of identities, the current
 * one checkmarked, nothing else in the menu. Android opens the equivalent anchored `DropdownMenu` here and
 * performs the switch itself — the same `changeActiveUser` call the identity sheet makes — instead of
 * raising the legacy full-screen user-picker overlay the host used to open.
 */
@Composable
internal fun PopopxIdentityCapsule(identities: List<User>) {
  val label = generalGetString(MR.strings.your_chat_profiles)
  val toast = LocalPopopxToast.current
  val scope = rememberCoroutineScope()
  val haptics = LocalHapticFeedback.current
  var expanded by remember { mutableStateOf(false) }
  var switching by remember { mutableStateOf(false) }
  val switchedPattern = stringResource(MR.strings.contacts_identity_switched_format, "%1\$s")
  val switchFailedMessage = stringResource(MR.strings.contacts_identity_switch_failed)
  val engineNotReadyMessage = stringResource(MR.strings.contacts_engine_not_ready)
  val currentUserId = chatModel.currentUser.value?.userId
  // `ChatsListView.switchableIdentities`: locked (hidden) profiles stay out of the picker unless current.
  val switchable = identities.filter { it.activeUser || !it.hidden }
  val name = identities.firstOrNull { it.userId == currentUserId }?.displayName
  Box {
    Row(
      Modifier
        .height(PopopxSize.hitTarget)
        .widthIn(max = PopopxIdentityMaxWidth)
        .clip(CircleShape)
        .background(PopopxSurface, CircleShape)
        .border(PopopxSize.hairline, PopopxHairlineStrong, CircleShape)
        .clickable(
          interactionSource = remember { MutableInteractionSource() },
          indication = LocalIndication.current,
          onClickLabel = label,
          onClick = { expanded = true }
        )
        .padding(horizontal = PopopxSpace.m),
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
      verticalAlignment = Alignment.CenterVertically
    ) {
      Icon(painterResource(MR.images.ic_account_circle), null, Modifier.size(PopopxSize.iconL), tint = MaterialTheme.colors.onBackground)
      Text(
        name ?: label,
        style = PopopxTypeScale.body,
        color = MaterialTheme.colors.onBackground,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.widthIn(max = PopopxIdentityNameMaxWidth)
      )
      Icon(
        painterResource(MR.images.ic_chevron_down),
        null,
        Modifier.size(PopopxSize.iconXs),
        tint = PopopxLabelHint.copy(alpha = 0.7f)
      )
    }
    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
      switchable.forEach { user ->
        val isCurrent = user.userId == currentUserId
        DropdownMenuItem(onClick = {
          expanded = false
          if (isCurrent || switching) return@DropdownMenuItem
          if (chatModel.chatRunning.value != true) {
            toast.show(engineNotReadyMessage, PopopxToastTone.Warning)
            return@DropdownMenuItem
          }
          switching = true
          scope.launch {
            try {
              withBGApi { chatModel.controller.changeActiveUser(user.remoteHostId, user.userId, null) }
              haptics.performHapticFeedback(HapticFeedbackType.LongPress)
              toast.show(switchedPattern.replace("%1\$s", user.displayName), PopopxToastTone.Success)
            } catch (_: Exception) {
              toast.show(switchFailedMessage, PopopxToastTone.Warning)
            } finally {
              switching = false
            }
          }
        }) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(PopopxSize.iconL), contentAlignment = Alignment.Center) {
              if (isCurrent) Icon(painterResource(MR.images.ic_check), null, Modifier.size(PopopxSize.iconL), tint = PopopxBrand)
            }
            Spacer(Modifier.width(PopopxSpace.xs))
            Text(
              user.displayName,
              style = PopopxTypeScale.body,
              color = MaterialTheme.colors.onBackground,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis
            )
          }
        }
      }
    }
  }
}

/**
 * `PopopxPlusMenu` (:430-495): a plain 44dp plus (label ink, no filled chip) opening the same six
 * entries — add friends, group, public channel, scan, my QR code, separator, one-time link. The host
 * passes the destinations, so the entry stays a control rather than a second navigation tree.
 */
@Composable
private fun PopopxPlusMenu(
  onAddFriend: () -> Unit,
  onStartGroupChat: () -> Unit,
  onCreateChannel: () -> Unit,
  onScan: () -> Unit,
  onMyQR: () -> Unit,
  onMintLink: () -> Unit,
  onArchivedContacts: (() -> Unit)?,
) {
  var expanded by remember { mutableStateOf(false) }
  val haptics = LocalHapticFeedback.current
  Box {
    Box(
      Modifier
        .size(PopopxSize.control)
        .clip(CircleShape)
        .clickable(
          interactionSource = remember { MutableInteractionSource() },
          indication = LocalIndication.current
        ) {
          haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
          expanded = true
        },
      contentAlignment = Alignment.Center
    ) {
      Icon(
        painterResource(MR.images.ic_add),
        stringResource(MR.strings.icon_descr_more_button),
        Modifier.size(PopopxSize.iconL),
        tint = MaterialTheme.colors.onBackground
      )
    }
    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
      PopopxPlusMenuItem(MR.images.ic_person_add, stringResource(MR.strings.button_add_friends)) {
        expanded = false
        onAddFriend()
      }
      PopopxPlusMenuItem(MR.images.ic_group, stringResource(MR.strings.create_group_button)) {
        expanded = false
        onStartGroupChat()
      }
      PopopxPlusMenuItem(MR.images.ic_bigtop_updates, stringResource(MR.strings.create_channel_button)) {
        expanded = false
        onCreateChannel()
      }
      PopopxPlusMenuItem(MR.images.ic_qr_code_scanner, stringResource(MR.strings.scan_QR_code)) {
        expanded = false
        onScan()
      }
      PopopxPlusMenuItem(MR.images.ic_qr_code, stringResource(MR.strings.my_qr_code)) {
        expanded = false
        onMyQR()
      }
      // iOS lists the archive entry only while archived contacts exist (PopopxTelemetryHeader
      // :525-609); the row is absent, not disabled, when there is nothing to open.
      if (onArchivedContacts != null) {
        PopopxPlusMenuItem(MR.images.ic_inventory_2, stringResource(MR.strings.contacts_archived_title)) {
          expanded = false
          onArchivedContacts()
        }
      }
      Divider(Modifier.padding(vertical = 4.dp), color = PopopxSeparator)
      PopopxPlusMenuItem(MR.images.ic_link, stringResource(MR.strings.create_1_time_link)) {
        expanded = false
        onMintLink()
      }
    }
  }
}

@Composable
private fun PopopxPlusMenuItem(icon: ImageResource, text: String, action: () -> Unit) {
  DropdownMenuItem(onClick = action) {
    Icon(painterResource(icon), null, Modifier.size(PopopxSize.iconL), tint = MaterialTheme.colors.onBackground)
    Spacer(Modifier.width(PopopxSpace.s))
    Text(text, style = PopopxTypeScale.body, color = MaterialTheme.colors.onBackground)
  }
}

/**
 * `PopopxHomeStatusRow` (`PopopxTelemetryHeader.swift:694-786`): the row under the filter bar — three
 * 32dp capsules stating what carries the connection (encrypted relay, Cabin Bluetooth, the device's own
 * network) and, pinned to the trailing edge, the membership capsule. The relay capsule's words are the
 * only elastic part (the spacer absorbs the rest); the two pills and the badge keep their measured
 * sizes, so the trailing icon cannot be squeezed off-screen at 393dp.
 *
 * Every capsule is its own door onto `PopopxConnectivityExplainerSheet` (`onStatusTap` on iOS); the
 * badge opens the same sheet the phase routes to (`PopopxBadgeSheet.entry`).
 */
@Composable
internal fun PopopxHomeStatusRow(onBadgeClick: () -> Unit) {
  val status = rememberPopopxMessagesStatus()
  val networkInfo = chatModel.networkInfo.value
  val fuseOn by remember { PopopxMeshKillSwitch.shared.isEnabled }.collectAsState()
  Column(Modifier.fillMaxWidth()) {
    Row(
      Modifier
        .fillMaxWidth()
        .padding(horizontal = PopopxSpace.m)
        .padding(vertical = PopopxSpace.xxs),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)
    ) {
      Box(Modifier.weight(1f)) {
        if (status.meshtastic.showInStatusCapsule) {
          PopopxMeshtasticCapsule(status.meshtastic)
        } else {
          PopopxRelayCapsule(status.network)
        }
      }
      PopopxBluetoothCapsule(status.radio, fuseOn)
      PopopxDeviceNetworkCapsule(networkInfo)
      // While the membership is over the dormant dashed ring is replaced by the explicit expired
      // pill: the ring alone never said why sending was closed, and this one names the state on
      // sight — "trial expired" or "subscription expired", whichever is this install's story.
      val phase = rememberPopopxMembershipPhase()
      if (popopxExpiredHomeBadgeVisible(phase)) {
        PopopxMembershipExpiredCapsule(phase, onClick = { showPopopxBadgePaywall(notice = true) })
      } else {
        PopopxBadgeCapsule(onClick = onBadgeClick, animated = chatModel.chatId.value == null)
      }
    }
    if (status.meshtastic.bridgeActive) {
      PopopxMeshtasticBridgeBanner(
        connectivity = status.meshtastic,
        modifier = Modifier
          .padding(horizontal = PopopxSpace.m)
          .padding(bottom = PopopxSpace.xxs),
        onClick = { showPopopxConnectivityExplainer() },
      )
    }
  }
}

/** The explicit expired-membership pill of the home status row, in the shared 32dp capsule language. */
@Composable
private fun PopopxMembershipExpiredCapsule(phase: PopopxMembershipPhase, onClick: () -> Unit) {
  val danger = PopopxDangerFill
  val shape = RoundedCornerShape(PopopxSpace.l)
  val glass = PopopxGlassTier.Clear.style()
  val pressSource = remember { MutableInteractionSource() }
  // The pill carries the short label (the row has no slack for the full sentence across five
  // locales); the accessibility text keeps the full state name.
  val subscription = phase == PopopxMembershipPhase.SUBSCRIPTION_EXPIRED
  val label = stringResource(
    if (subscription) MR.strings.popopx_subscription_expired_capsule else MR.strings.popopx_trial_expired_capsule
  )
  val spoken = stringResource(
    if (subscription) MR.strings.popopx_subscription_expired_badge else MR.strings.popopx_trial_expired_badge
  )
  Box(
    Modifier
      .popopxSpringPress(pressSource)
      .clickable(interactionSource = pressSource, indication = LocalIndication.current) { onClick() }
  ) {
    Row(
      Modifier
        .height(PopopxSize.pill)
        .clip(shape)
        .background(glass.fill, shape)
        .popopxGlassRim(
          cornerRadius = PopopxSpace.l,
          shine = glass.rimShine,
          edge = glass.edge,
          topLit = glass.topLitRim,
        )
        .padding(horizontal = PopopxSpace.xs)
        .clearAndSetSemantics { contentDescription = spoken },
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs, Alignment.CenterHorizontally),
      verticalAlignment = Alignment.CenterVertically
    ) {
      Icon(painterResource(MR.images.ic_warning_filled), null, Modifier.size(PopopxSize.iconM), tint = danger)
      Text(label, style = PopopxTypeScale.micro, color = danger, maxLines = 1)
    }
  }
}

/** The 32dp capsule every pill of the row shares: Glisse Clear glass, specular rim, 12dp inner padding. */
@Composable
private fun PopopxStatusCapsule(
  icon: ImageResource,
  tint: Color,
  text: String?,
  spoken: String,
  pulsing: Boolean = false,
  leading: (@Composable () -> Unit)? = null,
) {
  val reduced = popopxReducedMotion()
  // The home scaffold stays composed behind an open chat; stop the breathing loop while another
  // page covers it so the chat page stops receiving vsync frames from the hidden home.
  val visible = chatModel.chatId.value == null
  val dim: State<Float> = if (pulsing && visible && !reduced) {
    val transition = rememberInfiniteTransition(label = "popopx-home-status-breath")
    transition.animateFloat(
      initialValue = 1f,
      targetValue = 0.7f,
      animationSpec = infiniteRepeatable(tween(1_100), RepeatMode.Reverse),
      label = "popopx-home-status-dim"
    )
  } else {
    remember { mutableStateOf(1f) }
  }
  val shape = if (text == null) CircleShape else RoundedCornerShape(PopopxSpace.l)
  // Clear tier: the 14% veil (12% dark) reads the connection state over whatever the list paints
  // under it, and the lit top rim + outer hairline give the capsule its edge - the iOS 26 status
  // capsule look. Press physics is Glisse's grow-and-settle, so every door on the row answers touch.
  val glass = PopopxGlassTier.Clear.style()
  val pressSource = remember { MutableInteractionSource() }
  Box(
    Modifier
      .popopxSpringPress(pressSource)
      .clickable(interactionSource = pressSource, indication = LocalIndication.current) {
        showPopopxConnectivityExplainer()
      }
  ) {
    Row(
      Modifier
        .then(if (text == null) Modifier.size(PopopxSize.pill) else Modifier.height(PopopxSize.pill))
        .clip(shape)
        .background(glass.fill, shape)
        .popopxGlassRim(
          cornerRadius = if (text == null) PopopxSize.pill / 2 else PopopxSpace.l,
          shine = glass.rimShine,
          edge = glass.edge,
          topLit = glass.topLitRim,
        )
        .then(if (text == null) Modifier else Modifier.padding(horizontal = PopopxSpace.s))
        .clearAndSetSemantics { contentDescription = spoken },
      horizontalArrangement = Arrangement.spacedBy(
        if (text == null) 4.dp else PopopxSpace.xs,
        Alignment.CenterHorizontally
      ),
      verticalAlignment = Alignment.CenterVertically
    ) {
      Box(
        Modifier
          .size(PopopxSize.statusDot)
          .graphicsLayer { alpha = dim.value }
          .background(tint, CircleShape)
      )
      if (leading != null) leading() else Icon(painterResource(icon), null, Modifier.size(PopopxSize.iconM), tint = tint)
      if (text != null) {
        Text(text, style = PopopxTypeScale.micro, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
    }
  }
}

/**
 * `relay` (`PopopxTelemetryHeader.swift:748-758`): green = relay usable, amber = no reading yet, red =
 * the online channel is down or only the mesh answers. "Encrypted · Online" leads with what protects
 * the channel, because a bare "Online" does not say what is online.
 */
@Composable
private fun PopopxRelayCapsule(tier: PopopxNetworkTier) {
  val online = stringResource(MR.strings.status_online_degraded, stringResource(MR.strings.chat_filter_online))
  val look = when (tier) {
    PopopxNetworkTier.Online -> StatusLook(MR.images.ic_secure_shield_lock, PopopxSuccessInk, online, false)
    is PopopxNetworkTier.Degraded ->
      StatusLook(MR.images.ic_secure_shield_lock, PopopxSuccessInk, stringResource(MR.strings.status_online_degraded, tier.reason), false)
    PopopxNetworkTier.Unknown -> StatusLook(MR.images.ic_secure_shield_lock, PopopxWarningInk, stringResource(MR.strings.status_connecting), true)
    is PopopxNetworkTier.MeshOnly -> StatusLook(MR.images.ic_wifi_tethering, PopopxDangerFill, stringResource(MR.strings.status_mesh_nodes, tier.nodes), true)
    PopopxNetworkTier.Offline -> StatusLook(MR.images.ic_wifi_off, PopopxDangerFill, stringResource(MR.strings.status_offline), false)
  }
  PopopxStatusCapsule(
    icon = look.icon,
    tint = look.tint,
    text = look.text,
    spoken = stringResource(MR.strings.status_network_spoken, look.text),
    pulsing = look.pulsing
  )
}

@Composable
private fun PopopxMeshtasticCapsule(connectivity: PopopxMeshtasticConnectivity) {
  val look = popopxMeshtasticPill(connectivity)
  PopopxStatusCapsule(
    icon = look.icon,
    tint = look.tint,
    text = look.text,
    spoken = look.text,
    pulsing = look.breathing,
  )
}

/**
 * `bluetoothCapsule` (`PopopxTelemetryHeader.swift:762-779`): on = a bare antenna in mesh ink (colour
 * alone states the active tier); off or not allowed = slashed glyph, hint grey, the word "Off". With
 * the Cabin fuse off there is no radio at all, so the capsule says "Off" instead of an unlabelled slash.
 */
@Composable
private fun PopopxBluetoothCapsule(radio: PopopxBluetoothState, fuseOn: Boolean) {
  val off = stringResource(MR.strings.cabin_switch_off)
  val radioOn = stringResource(MR.strings.audio_device_bluetooth)
  val words = when (radio) {
    PopopxBluetoothState.POWERED_ON -> radioOn
    PopopxBluetoothState.POWERED_OFF -> stringResource(MR.strings.status_bluetooth_off)
    PopopxBluetoothState.UNAUTHORIZED -> stringResource(MR.strings.status_bluetooth_not_allowed)
    PopopxBluetoothState.UNSUPPORTED -> stringResource(MR.strings.status_bluetooth_unsupported)
    PopopxBluetoothState.RESETTING -> stringResource(MR.strings.status_bluetooth_resetting)
    PopopxBluetoothState.UNKNOWN -> stringResource(MR.strings.status_bluetooth_unknown)
  }
  val (icon, tint, text) = when {
    !fuseOn -> Triple(MR.images.ic_bluetooth, PopopxLabelHint, off)
    radio == PopopxBluetoothState.POWERED_ON -> Triple(MR.images.ic_wifi_tethering, PopopxMeshInk, null)
    radio == PopopxBluetoothState.POWERED_OFF || radio == PopopxBluetoothState.UNAUTHORIZED ->
      Triple(MR.images.ic_bluetooth, PopopxLabelHint, off)
    else -> Triple(MR.images.ic_bluetooth, PopopxLabelHint, null)
  }
  // iOS `bluetoothSpoken` (PopopxTelemetryHeader.swift:961): tiers that already lead with the
  // radio's name stay bare; only label-less tiers take the "Bluetooth: " prefix.
  val spoken = if (words.startsWith(radioOn)) words else stringResource(MR.strings.status_bluetooth_spoken, words)
  PopopxStatusCapsule(icon = icon, tint = tint, text = text, spoken = spoken)
}

/**
 * `deviceNetworkCapsule` (`PopopxTelemetryHeader.swift:781-796`): Wi-Fi or cellular in success ink
 * while the path is satisfied, the slashed Wi-Fi in grey only when the device is really offline, and
 * the neutral Wi-Fi when there is no reading yet. No cellular-bars asset exists on this port, so the
 * four-bar glyph is drawn instead of flattened into a new drawable.
 */
@Composable
private fun PopopxDeviceNetworkCapsule(info: UserNetworkInfo) {
  val connected = info.online && info.networkType != UserNetworkType.NONE
  val cellular = connected && info.networkType == UserNetworkType.CELLULAR
  val words = when {
    !connected -> stringResource(MR.strings.status_offline)
    cellular -> stringResource(MR.strings.network_type_cellular)
    else -> stringResource(MR.strings.network_type_network_wifi)
  }
  val tint = if (connected) PopopxSuccessInk else PopopxLabelHint
  PopopxStatusCapsule(
    icon = if (connected) MR.images.ic_wifi else MR.images.ic_wifi_off,
    tint = tint,
    text = null,
    spoken = stringResource(MR.strings.status_network_spoken, words),
    leading = if (cellular) {
      { PopopxCellularBars(tint) }
    } else null
  )
}

@Composable
private fun PopopxCellularBars(tint: Color) {
  Canvas(Modifier.size(PopopxSize.iconM)) {
    val gap = size.width * 0.08f
    val barWidth = (size.width - gap * 3) / 4f
    listOf(0.4f, 0.6f, 0.8f, 1f).forEachIndexed { index, fraction ->
      val height = size.height * fraction
      drawRoundRect(
        color = tint,
        topLeft = Offset(index * (barWidth + gap), size.height - height),
        size = Size(barWidth, height),
        cornerRadius = CornerRadius(barWidth / 2f)
      )
    }
  }
}

private data class StatusLook(val icon: ImageResource, val tint: Color, val text: String, val pulsing: Boolean)

/** The legacy three-way look the connectivity explainer and the desktop strip still read. */
internal data class PopopxNetworkPill(val icon: ImageResource, val tint: Color, val text: String, val breathing: Boolean)

@Composable
internal fun popopxNetworkPill(tier: PopopxNetworkTier, labelled: Boolean): PopopxNetworkPill = when (tier) {
  PopopxNetworkTier.Unknown -> PopopxNetworkPill(MR.images.ic_wifi, PopopxLabelHint, stringResource(MR.strings.status_unknown), false)
  PopopxNetworkTier.Online -> PopopxNetworkPill(MR.images.ic_lock_filled, PopopxBrand, stringResource(MR.strings.status_online), false)
  is PopopxNetworkTier.Degraded -> PopopxNetworkPill(MR.images.ic_lock_filled, PopopxBrand, stringResource(MR.strings.status_online_degraded, tier.reason), false)
  is PopopxNetworkTier.MeshOnly -> PopopxNetworkPill(MR.images.ic_wifi_tethering, PopopxMeshInk, stringResource(MR.strings.status_mesh_nodes, tier.nodes), true)
  PopopxNetworkTier.Offline -> PopopxNetworkPill(MR.images.ic_wifi_off, MaterialTheme.colors.secondary, stringResource(MR.strings.status_offline), false)
}

@Composable
internal fun popopxMeshtasticPill(connectivity: PopopxMeshtasticConnectivity): PopopxNetworkPill {
  val label = stringResource(MR.strings.popopx_meshtastic_channel_meshtastic)
  val text = when {
    connectivity.bridgeActive ->
      "$label · ${stringResource(MR.strings.popopx_meshtastic_capsule_bridge)}"
    connectivity.state == PopopxMeshtasticConnectivityState.RADIO_CONNECTED ->
      "$label · ${stringResource(MR.strings.popopx_meshtastic_connected)}"
    else ->
      "$label · ${stringResource(MR.strings.popopx_meshtastic_radio_disconnected)}"
  }
  val tint = when {
    connectivity.bridgeActive -> PopopxBrand
    connectivity.state == PopopxMeshtasticConnectivityState.RADIO_CONNECTED -> PopopxSuccessInk
    else -> PopopxDangerFill
  }
  return PopopxNetworkPill(MR.images.ic_radiowaves_up_forward_4_bar, tint, text, connectivity.bridgeActive)
}

internal sealed interface PopopxNetworkTier {
  data object Unknown : PopopxNetworkTier
  data object Online : PopopxNetworkTier
  data class Degraded(val reason: String) : PopopxNetworkTier
  data class MeshOnly(val nodes: Int) : PopopxNetworkTier
  data object Offline : PopopxNetworkTier
}

internal data class PopopxMessagesStatus(
  val network: PopopxNetworkTier,
  val radio: PopopxBluetoothState,
  val meshtastic: PopopxMeshtasticConnectivity = PopopxMeshtasticConnectivity(),
)

/**
 * `PopopxHeaderSignal.resolve` (:89-109) over the sources this port has. iOS reads an `NWPath` and a
 * Bluetooth health actor; here `chatModel.networkInfo` is the SMP network reading, and direct neighbours
 * come from the mounted mesh engine. `proximityActive` has no Android counterpart this round (the
 * proximity page is a HOLD item), so that top-priority tier is simply never produced.
 */
@Composable
internal fun rememberPopopxMessagesStatus(): PopopxMessagesStatus {
  val networkInfo = chatModel.networkInfo.value
  var radio by remember { mutableStateOf(PopopxBluetoothState.UNKNOWN) }
  var peers by remember { mutableStateOf(0) }
  val runtime = PopopxMeshtasticRuntime.shared
  val router by runtime.routerState.collectAsState()
  val meshtasticRadio by runtime.radioStatus.collectAsState()
  val cross by runtime.crossTransportState.collectAsState()

  LaunchedEffect(Unit) {
    while (true) {
      val engine = PopopxMeshKillSwitch.shared.engine()
      val state = engine?.bluetoothState ?: PopopxBluetoothState.UNKNOWN
      radio = state
      peers = if (state.isUsable) engine?.directNeighbourCount() ?: 0 else 0
      delay(2_000)
    }
  }

  val meshtastic = remember(router, meshtasticRadio, cross) {
    popopxMeshtasticConnectivity(router, meshtasticRadio, cross)
  }
  return PopopxMessagesStatus(popopxResolveTier(networkInfo, peers), radio, meshtastic)
}

@Composable
private fun popopxResolveTier(info: UserNetworkInfo, peers: Int): PopopxNetworkTier = when {
  !info.online || info.networkType == UserNetworkType.NONE ->
    if (peers > 0) PopopxNetworkTier.MeshOnly(peers) else PopopxNetworkTier.Offline
  info.networkType == UserNetworkType.CELLULAR ->
    PopopxNetworkTier.Degraded(stringResource(MR.strings.network_type_cellular))
  else -> PopopxNetworkTier.Online
}