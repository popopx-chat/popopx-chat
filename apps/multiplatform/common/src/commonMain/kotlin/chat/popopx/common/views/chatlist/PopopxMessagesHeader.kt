package chat.popopx.common.views.chatlist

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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.popopx.common.mesh.PopopxBluetoothState
import chat.popopx.common.mesh.PopopxMeshKillSwitch
import chat.popopx.common.model.BadgeState
import chat.popopx.common.model.ChatModel.controller
import chat.popopx.common.model.UserNetworkInfo
import chat.popopx.common.model.UserNetworkType
import chat.popopx.common.views.badges.currentShownBadge
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.platform.chatModel
import chat.popopx.common.ui.components.PopopxStatusPill
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxCanvas
import chat.popopx.common.ui.theme.PopopxHairlineStrong
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxMeshInk
import chat.popopx.common.ui.theme.PopopxSeparator
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.badges.BadgesView
import chat.popopx.common.views.helpers.AppBarHeight
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.ModalViewId
import chat.popopx.common.views.helpers.PopopxGuidanceKind
import chat.popopx.common.views.helpers.fontSizeSqrtMultiplier
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.helpers.showGuidance
import chat.popopx.common.views.helpers.withBGApi
import chat.popopx.common.views.localauth.PopopxPanicWipeUiState
import chat.popopx.common.views.helpers.AnimatedViewState
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.ceil
import kotlin.math.max
import kotlinx.datetime.Clock

// The Android port of iOS `PopopxTelemetryHeader` (apps/ios/Shared/Navigation/PopopxTelemetryHeader.swift):
// brand mark (panic entry), identity capsule, the network + Bluetooth status cluster in the middle, the
// subscription entry and the plus menu, in the same order and with the same 4dp gaps and 16dp margins.
// The chat title moved into that centre slot's place and is not drawn here — iOS hides its navigation bar
// entirely and lets this header be the first row, and the brief asks for the same three-part bar. The
// title's tap-to-scroll-to-bottom affordance is therefore desktop-only now.
//
// The header is mounted from `ChatListToolbar` on Android and on desktop (the macOS workbench reuses
// this list), and ChatListView selects the top layout on the same platforms. No snapshot baseline
// renders the chat list, so the desktop reuse changes no baseline.

/**
 * The cluster steps up to labels only where iOS steps up too: iPhone portrait keeps the dots, wide screens
 * buy the labels. The gate is the header's own pane, not the window — the macOS workbench mounts this row
 * in a 388dp column of a 1366dp window, and three labelled pills with the capsule, badge and plus need
 * roughly 772dp together.
 */
private val POPOPX_STATUS_LABEL_MIN_WIDTH = 800.dp

/** Below this the row keeps every pill by shrinking the identity capsule to its glyph and chevron. */
private val POPOPX_IDENTITY_NAME_MIN_WIDTH = 480.dp

/** The brand mark is what a narrow phone yields first, after the capsule's name; desktop keeps it. */
private val POPOPX_BRAND_MARK_MIN_WIDTH = 390.dp

private val PopopxIdentityMaxWidth = 115.dp
private val PopopxIdentityNameMaxWidth = 46.dp

/**
 * The second header row (status pills) and the blank space ChatListView must reserve for it.
 * iOS puts `PopopxHomeStatusRow` on its own row below the brand bar; this port keeps the same
 * hierarchy: row 1 brand + identity + plus, row 2 status capsules, then search, then filters.
 */
internal val PopopxMessagesStatusRowHeight = 40.dp

@Composable
internal fun PopopxMessagesHeader(
  identity: @Composable RowScope.(compact: Boolean) -> Unit,
  panicWipe: PopopxPanicWipeUiState?,
  statusBadge: @Composable () -> Unit,
  buttons: List<@Composable RowScope.() -> Unit>,
  showNewChat: Boolean,
  onAddFriend: () -> Unit,
  onStartGroupChat: () -> Unit,
  onCreateChannel: () -> Unit,
  onScan: () -> Unit,
  onMyQR: () -> Unit,
  onMintLink: () -> Unit,
) {
  BoxWithConstraints(
    Modifier
      .fillMaxWidth()
      .background(PopopxCanvas)
      .statusBarsPadding()
  ) {
    val paneWidth = maxWidth
    val labelled = paneWidth >= POPOPX_STATUS_LABEL_MIN_WIDTH
    // Phones trade the capsule's name for the pills; the desktop column keeps the name and yields the
    // subscription badge instead — the iOS header this mirrors has no such badge, and the servers
    // summary stays one tap away on Me.
    val compactIdentity = paneWidth < POPOPX_IDENTITY_NAME_MIN_WIDTH && !appPlatform.isDesktop
    val showStatusBadge = !appPlatform.isDesktop || paneWidth >= POPOPX_IDENTITY_NAME_MIN_WIDTH
    val showBrandMark = appPlatform.isDesktop || paneWidth >= POPOPX_BRAND_MARK_MIN_WIDTH
    Column(Modifier.fillMaxWidth().padding(horizontal = PopopxSpace.m)) {
      Row(
        Modifier
          .fillMaxWidth()
          .height(AppBarHeight * fontSizeSqrtMultiplier),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)
      ) {
        if (showBrandMark) {
          PopopxBrandMark(panicWipe)
        }
        identity(compactIdentity)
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
          )
        }
      }
      // Row 2: the subscription entry and the four-in-one status cluster on their own line, never
      // sharing the width squeeze with the identity capsule and the plus.
      Row(
        Modifier
          .fillMaxWidth()
          .heightIn(min = PopopxMessagesStatusRowHeight * fontSizeSqrtMultiplier),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
      ) {
        if (showStatusBadge) {
          statusBadge()
        }
        PopopxMessagesStatusCluster(labelled)
        Spacer(Modifier.weight(1f))
      }
    }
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
      .clip(CircleShape)
      .clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = LocalIndication.current
      ) {
        if (fuseOn) panicWipe?.tap()
      },
    contentAlignment = Alignment.Center
  ) {
    // iOS `PopopxPanicWipeTrigger` shows `PopopxBrandAsset.mark` ("popopx_app_icon"): the purple
    // brand tile clipped to continuous corners — not a tinted glyph silhouette. The artwork is a
    // full-bleed square, so the clip here is what SwiftUI's `.rect(cornerRadius:continuous)` does.
    Image(
      painterResource(MR.images.popopx_app_icon),
      "POPOPX",
      Modifier
        .size(24.dp)
        .clip(RoundedCornerShape(6.dp))
    )
  }
}

/**
 * `PopopxIdentitySwitcher` (:203-254): person glyph, the active profile's display name truncated at its
 * own 46dp cap, and a chevron. The capsule stays ≤115dp wide, is 48dp high, and sits on the card
 * material with the inner hairline, so it reads as the same object as the two status pills beside it.
 */
@Composable
internal fun PopopxIdentityCapsule(name: String?, compact: Boolean = false, onClick: () -> Unit) {
  val label = generalGetString(MR.strings.your_chat_profiles)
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
        onClick = onClick
      )
      .padding(horizontal = PopopxSpace.m),
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Icon(painterResource(MR.images.ic_account_circle), null, Modifier.size(PopopxSize.iconM), tint = MaterialTheme.colors.onBackground)
    if (!compact) {
      Text(
        name ?: label,
        style = PopopxTypeScale.body,
        color = MaterialTheme.colors.onBackground,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.widthIn(max = PopopxIdentityNameMaxWidth)
      )
    }
    Icon(
      painterResource(MR.images.ic_chevron_down),
      null,
      Modifier.size(PopopxSize.iconXs),
      tint = PopopxLabelHint
    )
  }
}

/**
 * The iOS identity capsule with its dropdown (`PopopxIdentitySwitcher`, :203-254): tapping opens the
 * profile list, the active row carries a check, another row switches in place through the same
 * controller call the full picker uses, and the footer row opens the picker for everything the
 * dropdown leaves out (remote hosts, profile editing).
 */
@Composable
internal fun PopopxIdentitySwitcher(name: String?, userPickerState: MutableStateFlow<AnimatedViewState>, compact: Boolean = false) {
  var expanded by remember { mutableStateOf(false) }
  val users by remember {
    derivedStateOf {
      chatModel.users
        .filter { u -> u.user.activeUser || !u.user.hidden }
        .sortedByDescending { it.user.activeOrder }
    }
  }
  Box {
    PopopxIdentityCapsule(name, compact) { expanded = true }
    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
      users.forEach { u ->
        DropdownMenuItem(onClick = {
          expanded = false
          if (!u.user.activeUser) {
            withBGApi {
              controller.showProgressIfNeeded {
                ModalManager.closeAllModalsEverywhere()
                chatModel.controller.changeActiveUser(u.user.remoteHostId, u.user.userId, null)
              }
            }
          }
        }) {
          Icon(
            painterResource(if (u.user.activeUser) MR.images.ic_check_filled else MR.images.ic_account_circle),
            contentDescription = null,
            modifier = Modifier.size(PopopxSize.iconL),
            tint = if (u.user.activeUser) PopopxBrand else MaterialTheme.colors.onBackground
          )
          Spacer(Modifier.width(PopopxSpace.s))
          Text(
            u.user.chatViewName,
            style = PopopxTypeScale.body,
            color = MaterialTheme.colors.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
          )
        }
      }
      if (users.isNotEmpty()) {
        Divider(Modifier.padding(vertical = 4.dp), color = PopopxSeparator)
      }
      DropdownMenuItem(onClick = {
        expanded = false
        userPickerState.value = AnimatedViewState.VISIBLE
      }) {
        Icon(painterResource(MR.images.ic_account_circle), null, Modifier.size(PopopxSize.iconL), tint = MaterialTheme.colors.onBackground)
        Spacer(Modifier.width(PopopxSpace.s))
        Text(generalGetString(MR.strings.your_chat_profiles), style = PopopxTypeScale.body, color = MaterialTheme.colors.onBackground)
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
 * `PopopxDualStatusCapsule` (:342-400): a network pill and a Bluetooth pill. Both are `PopopxStatusPill`
 * dots — 32×32 circles with an 8dp dot, a small glyph and a hairline ring — because the iOS measurement
 * that matters here is the iPhone-portrait one: out of 393pt only the 76pt double-dot tier fits, so the
 * labels are what wide screens buy. The wording is never truncated, only dropped to the dot tier.
 */
@Composable
private fun PopopxMessagesStatusCluster(labelled: Boolean) {
  val status = rememberPopopxMessagesStatus()
  Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs), verticalAlignment = Alignment.CenterVertically) {
    val network = popopxNetworkPill(status.network, labelled)
    // The network pill is the explainer's door, as on iOS (`PopopxTelemetryHeader.onStatusTap`).
    Box(Modifier.clickable { showPopopxConnectivityExplainer() }) {
      PopopxStatusPill(
        icon = network.icon,
        tint = network.tint,
        text = if (labelled) network.text else null,
        spoken = stringResource(MR.strings.status_network_spoken, network.text),
        breathing = network.breathing
      )
    }
    val radio = popopxRadioPill(status.radio)
    // The unauthorized pill is the door to the only fix - granting the missing permission - so it
    // reuses the same one-tap settings guidance as the lock and biometric prompts.
    val radioModifier = if (status.radio == PopopxBluetoothState.UNAUTHORIZED) {
      Modifier.clickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = LocalIndication.current,
        onClickLabel = stringResource(MR.strings.permissions_open_settings),
      ) { showGuidance(PopopxGuidanceKind.BLUETOOTH_UNAUTHORIZED) }
    } else Modifier
    PopopxStatusPill(
      icon = radio.icon,
      tint = radio.tint,
      text = if (labelled) radio.text else null,
      spoken = stringResource(MR.strings.status_bluetooth_spoken, radio.text),
      modifier = radioModifier
    )
    PopopxBadgePill(labelled)
  }
}

/**
 * The fourth status pill: the dynamic privacy node badge (`me_badge_row`). Lit while the paid-through
 * moment is ahead of the clock, with the routing days the Me page prints; the pill is the same door
 * to the badges page the Me row is.
 */
@Composable
private fun PopopxBadgePill(labelled: Boolean) {
  var badge by remember { mutableStateOf(currentShownBadge()) }
  LaunchedEffect(Unit) {
    while (true) {
      badge = currentShownBadge()
      delay(2_000)
    }
  }
  val b = badge
  val lit = b != null && b.paidThrough > Clock.System.now()
  val text = if (b != null && lit) {
    stringResource(MR.strings.me_badge_routing).format(popopxBadgeDaysLeft(b))
  } else {
    stringResource(MR.strings.me_badge_dormant)
  }
  Box(
    Modifier.clickable(
      interactionSource = remember { MutableInteractionSource() },
      indication = LocalIndication.current,
      onClickLabel = stringResource(MR.strings.me_badge_row)
    ) {
      ModalManager.start.showCustomModal(id = ModalViewId.BADGES) { close -> BadgesView(ModalManager.start, close) }
    }
  ) {
    PopopxStatusPill(
      icon = MR.images.ic_shield,
      tint = if (lit) PopopxBrand else PopopxLabelHint,
      text = if (labelled) text else null,
      spoken = stringResource(MR.strings.me_badge_row)
    )
  }
}

private fun popopxBadgeDaysLeft(badge: BadgeState): Int {
  val ms = (badge.paidThrough - Clock.System.now()).inWholeMilliseconds
  return max(1, ceil(ms / 86_400_000.0).toInt())
}

internal data class PopopxNetworkPill(val icon: ImageResource, val tint: Color, val text: String, val breathing: Boolean)

@Composable
internal fun popopxNetworkPill(tier: PopopxNetworkTier, labelled: Boolean): PopopxNetworkPill = when (tier) {
  PopopxNetworkTier.Unknown -> PopopxNetworkPill(MR.images.ic_wifi, PopopxLabelHint, stringResource(MR.strings.status_unknown), false)
  PopopxNetworkTier.Online -> PopopxNetworkPill(MR.images.ic_lock_filled, PopopxBrand, stringResource(MR.strings.status_online), false)
  is PopopxNetworkTier.Degraded -> PopopxNetworkPill(MR.images.ic_lock_filled, PopopxBrand, stringResource(MR.strings.status_online_degraded, tier.reason), false)
  is PopopxNetworkTier.MeshOnly -> PopopxNetworkPill(MR.images.ic_wifi_tethering, PopopxMeshInk, stringResource(MR.strings.status_mesh_nodes, tier.nodes), true)
  PopopxNetworkTier.Offline -> PopopxNetworkPill(MR.images.ic_wifi_off, MaterialTheme.colors.secondary, stringResource(MR.strings.status_offline), false)
}

private data class PopopxRadioPill(val icon: ImageResource, val tint: Color, val text: String)

@Composable
private fun popopxRadioPill(state: PopopxBluetoothState): PopopxRadioPill {
  val text = when (state) {
    PopopxBluetoothState.POWERED_ON -> stringResource(MR.strings.audio_device_bluetooth)
    PopopxBluetoothState.POWERED_OFF -> stringResource(MR.strings.status_bluetooth_off)
    PopopxBluetoothState.UNAUTHORIZED -> stringResource(MR.strings.status_bluetooth_not_allowed)
    PopopxBluetoothState.UNSUPPORTED -> stringResource(MR.strings.status_bluetooth_unsupported)
    PopopxBluetoothState.RESETTING -> stringResource(MR.strings.status_bluetooth_resetting)
    PopopxBluetoothState.UNKNOWN -> stringResource(MR.strings.status_bluetooth_unknown)
  }
  val tint = if (state.isUsable) PopopxMeshInk else PopopxLabelHint
  val icon = if (state.isUsable) MR.images.ic_wifi_tethering else MR.images.ic_bluetooth
  return PopopxRadioPill(icon, tint, text)
}

internal sealed interface PopopxNetworkTier {
  data object Unknown : PopopxNetworkTier
  data object Online : PopopxNetworkTier
  data class Degraded(val reason: String) : PopopxNetworkTier
  data class MeshOnly(val nodes: Int) : PopopxNetworkTier
  data object Offline : PopopxNetworkTier
}

internal data class PopopxMessagesStatus(val network: PopopxNetworkTier, val radio: PopopxBluetoothState)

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

  LaunchedEffect(Unit) {
    while (true) {
      val engine = PopopxMeshKillSwitch.shared.engine()
      val state = engine?.bluetoothState ?: PopopxBluetoothState.UNKNOWN
      radio = state
      peers = if (state.isUsable) engine?.directNeighbourCount() ?: 0 else 0
      delay(2_000)
    }
  }

  return PopopxMessagesStatus(popopxResolveTier(networkInfo, peers), radio)
}

@Composable
private fun popopxResolveTier(info: UserNetworkInfo, peers: Int): PopopxNetworkTier = when {
  !info.online || info.networkType == UserNetworkType.NONE ->
    if (peers > 0) PopopxNetworkTier.MeshOnly(peers) else PopopxNetworkTier.Offline
  info.networkType == UserNetworkType.CELLULAR ->
    PopopxNetworkTier.Degraded(stringResource(MR.strings.network_type_cellular))
  else -> PopopxNetworkTier.Online
}