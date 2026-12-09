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
import chat.popopx.common.commerce.PopopxBadgeCapsuleState
import chat.popopx.common.commerce.PopopxBadgeManager
import chat.popopx.common.commerce.PopopxBadgePhase
import chat.popopx.common.commerce.commerceNowMs
import chat.popopx.common.model.ChatModel.controller
import chat.popopx.common.model.UserNetworkInfo
import chat.popopx.common.model.UserNetworkType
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
import chat.popopx.common.views.helpers.PopopxGuidanceKind
import chat.popopx.common.views.helpers.AppBarHeight
import chat.popopx.common.views.commerce.PopopxEntitlementView
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.ModalViewId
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

/** The privacy badge keeps its compact chip well below the label tier, so a narrow pane never hides its days. */
private val POPOPX_BADGE_LABEL_MIN_WIDTH = 300.dp

/**
 * The macOS head's dedicated status lines gate. Line 2 holds the two status pills alone and line 3 the
 * privacy badge alone, so a line never competes with the title, the identity capsule or the plus: two
 * labelled pills need ~240dp and the longest badge chip ~150dp — both fit the 388dp Messages column.
 * Below this floor the lines fall back to the dot tier; the list reserve keeps the labelled height
 * either way, so a narrower pane only gains slack, never an overlap.
 */
private val POPOPX_STATUS_LINE_LABEL_MIN_WIDTH = 300.dp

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

/**
 * Structural decisions for the macOS Messages chrome: one navigation row instead of two, no
 * one-hand card, no connect banners, and the paste-link route living in the plus menu.
 */
internal object PopopxMacMessagesChrome {
  fun headerRows(desktop: Boolean): Int = if (desktop) 1 else 2
  fun showsStatusRow(desktop: Boolean): Boolean = !desktop
  fun showsOneHandToggleCard(desktop: Boolean): Boolean = !desktop
  fun showsConnectBanner(desktop: Boolean): Boolean = !desktop
  fun plusMenuShowsPasteLink(desktop: Boolean): Boolean = desktop
  fun statusRowReserve(android: Boolean, height: androidx.compose.ui.unit.Dp) = if (android) height else 0.dp
  fun statusStackReserve(desktop: Boolean, height: androidx.compose.ui.unit.Dp) = if (desktop) height else 0.dp
}

/**
 * The macOS head stacks the status capsules and the privacy badge each on their own line below the
 * navigation row — one capsule (network + Bluetooth) per the brief, then the badge — because sharing
 * the 388dp row with the title and the controls squeezed all of them. The lines take the labelled
 * tier wherever [POPOPX_STATUS_LINE_LABEL_MIN_WIDTH] allows; the reserve uses the labelled height
 * unconditionally so docking the list under the head never depends on the tier that renders.
 */
internal fun popopxDesktopStatusStackHeight(): androidx.compose.ui.unit.Dp =
  PopopxSpace.xxs + PopopxSize.hitTarget + PopopxSpace.xxs + PopopxSize.hitTarget + PopopxSpace.xs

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
  onPasteLink: (() -> Unit)? = null,
) {
  BoxWithConstraints(
    Modifier
      .fillMaxWidth()
      .background(PopopxCanvas)
      .statusBarsPadding()
  ) {
    if (PopopxMacMessagesChrome.headerRows(appPlatform.isDesktop) == 1) {
      // macOS navigation head: the title row keeps the identity capsule, the bar buttons and the
      // plus, and the status controls move to their own lines below it — the capsules on one line,
      // the privacy badge on the next — so the 388dp Messages column never has to squeeze the title.
      val paneWidth = maxWidth
      val linesLabelled = paneWidth >= POPOPX_STATUS_LINE_LABEL_MIN_WIDTH
      Column(Modifier.fillMaxWidth()) {
        Row(
          Modifier
            .fillMaxWidth()
            .height(AppBarHeight * fontSizeSqrtMultiplier)
            .padding(horizontal = PopopxSpace.m),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)
        ) {
          Text(
            stringResource(MR.strings.your_chats),
            style = PopopxTypeScale.headline,
            color = MaterialTheme.colors.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
          )
          identity(true)
          buttons.forEach { it() }
          if (showNewChat) {
            PopopxPlusMenu(
              onAddFriend = onAddFriend,
              onStartGroupChat = onStartGroupChat,
              onCreateChannel = onCreateChannel,
              onScan = onScan,
              onMyQR = onMyQR,
              onMintLink = onMintLink,
              onPasteLink = onPasteLink,
            )
          }
        }
        Column(
          Modifier
            .fillMaxWidth()
            .padding(horizontal = PopopxSpace.m)
            .padding(top = PopopxSpace.xxs, bottom = PopopxSpace.xs),
          verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)
        ) {
          PopopxMessagesStatusCluster(labelled = linesLabelled, badgeLabelled = linesLabelled, stacked = true)
        }
      }
    } else {
      val paneWidth = maxWidth
      val labelled = paneWidth >= POPOPX_STATUS_LABEL_MIN_WIDTH
      // The badge alone steps up to its compact chip at 300dp so its days stay legible.
      val badgeLabelled = labelled || (appPlatform.isDesktop && paneWidth >= POPOPX_BADGE_LABEL_MIN_WIDTH)
      // Phones trade the capsule's name for the pills.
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
              onPasteLink = onPasteLink,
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
          PopopxMessagesStatusCluster(labelled, badgeLabelled)
          Spacer(Modifier.weight(1f))
        }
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
 * entries — add friends, group, public channel, scan, my QR code, separator, one-time link — plus the
 * paste-invite entry on the desktop, where the old bottom banner no longer exists. The host passes
 * the destinations, so the entry stays a control rather than a second navigation tree.
 */
@Composable
private fun PopopxPlusMenu(
  onAddFriend: () -> Unit,
  onStartGroupChat: () -> Unit,
  onCreateChannel: () -> Unit,
  onScan: () -> Unit,
  onMyQR: () -> Unit,
  onMintLink: () -> Unit,
  onPasteLink: (() -> Unit)? = null,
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
      if (PopopxMacMessagesChrome.plusMenuShowsPasteLink(appPlatform.isDesktop) && onPasteLink != null) {
        PopopxPlusMenuItem(MR.images.ic_link, stringResource(MR.strings.paste_link)) {
          expanded = false
          onPasteLink()
        }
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
private fun PopopxMessagesStatusCluster(labelled: Boolean, badgeLabelled: Boolean, stacked: Boolean = false) {
  val status = rememberPopopxMessagesStatus()
  val network = popopxNetworkPill(status.network, labelled)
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
  val networkPill: @Composable () -> Unit = {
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
  }
  val radioPill: @Composable () -> Unit = {
    PopopxStatusPill(
      icon = radio.icon,
      tint = radio.tint,
      text = if (labelled) radio.text else null,
      spoken = stringResource(MR.strings.status_bluetooth_spoken, radio.text),
      modifier = radioModifier
    )
  }
  val badgePill: @Composable () -> Unit = { PopopxBadgePill(showLabel = badgeLabelled, fullText = labelled) }
  if (stacked) {
    // macOS head: the capsules own one line and the badge owns the next, so neither shares width
    // with the title row.
    Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)) {
      Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs), verticalAlignment = Alignment.CenterVertically) {
        networkPill()
        radioPill()
      }
      Row(verticalAlignment = Alignment.CenterVertically) { badgePill() }
    }
  } else {
    Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs), verticalAlignment = Alignment.CenterVertically) {
      networkPill()
      radioPill()
      badgePill()
    }
  }
}

/**
 * The fourth status pill: the dynamic privacy node badge. The text comes from the badge manager's effective
 * phase — a trial and a subscription both print their real remaining time (latest expiry within the class,
 * subscription always outranking trial), an inherited lifetime tier prints the permanent marker, and the
 * dormant state is the invitation to light up. Tapping opens the entitlement page, which is where lighting
 * actually happens: credits checkout, code redemption, and the phone-inheritance status.
 */
@Composable
private fun PopopxBadgePill(showLabel: Boolean, fullText: Boolean) {
  val badgeManager = PopopxBadgeManager.shared
  var nowMs by remember { mutableStateOf(commerceNowMs()) }
  LaunchedEffect(Unit) {
    badgeManager.loadIfNeeded()
    while (true) {
      badgeManager.recompute()
      nowMs = commerceNowMs()
      delay(30_000)
    }
  }
  val phase = badgeManager.phase
  val permanent = badgeManager.effectivePermanent(nowMs)
  val seconds = phase.remainingSeconds(nowMs)
  val days = maxOf(1L, (seconds + 86_399) / 86_400).toInt()
  val hours = maxOf(1L, (seconds + 3_599) / 3_600).toInt()
  val chip = popopxBadgeChipScale(phase is PopopxBadgePhase.Trial, permanent, seconds)
  val text = when (phase) {
    is PopopxBadgePhase.Trial ->
      if (fullText) {
        if (days >= 2) stringResource(MR.strings.me_badge_pill_trial_days, days)
        else stringResource(MR.strings.me_badge_pill_trial_hours, hours)
      } else when (chip) {
        PopopxBadgeChipScale.Days -> stringResource(MR.strings.me_badge_chip_trial_days, days)
        else -> stringResource(MR.strings.me_badge_chip_trial_hours, hours)
      }
    is PopopxBadgePhase.Active ->
      if (fullText) {
        if (permanent) stringResource(MR.strings.me_badge_pill_permanent)
        else if (days >= 1) stringResource(MR.strings.me_badge_pill_active_days, days)
        else stringResource(MR.strings.me_badge_pill_active_hours, hours)
      } else when (chip) {
        PopopxBadgeChipScale.Permanent -> stringResource(MR.strings.me_badge_pill_permanent)
        PopopxBadgeChipScale.Days -> stringResource(MR.strings.me_badge_chip_active_days, days)
        else -> stringResource(MR.strings.me_badge_chip_active_hours, hours)
      }
    PopopxBadgePhase.Dormant -> stringResource(MR.strings.me_badge_pill_dormant)
  }
  Box(
    Modifier.clickable(
      interactionSource = remember { MutableInteractionSource() },
      indication = LocalIndication.current,
      onClickLabel = stringResource(MR.strings.me_badge_row)
    ) {
      ModalManager.start.showCustomModal(id = ModalViewId.ENTITLEMENT) { close -> PopopxEntitlementView(close) }
    }
  ) {
    PopopxStatusPill(
      icon = MR.images.ic_shield,
      tint = if (phase.isLit) PopopxBrand else PopopxLabelHint,
      text = if (showLabel) text else null,
      spoken = stringResource(MR.strings.me_badge_row),
      breathing = phase.capsuleState == PopopxBadgeCapsuleState.TRIAL_PULSING,
      textPadding = if (fullText) PopopxSpace.m else PopopxSpace.s,
    )
  }
}

/** Which compact chip the privacy badge prints: whole days, whole hours, or the permanent marker. */
internal enum class PopopxBadgeChipScale { Days, Hours, Permanent }

internal fun popopxBadgeChipScale(
  isTrial: Boolean,
  permanent: Boolean,
  remainingSeconds: Long,
): PopopxBadgeChipScale {
  val days = maxOf(1L, (remainingSeconds + 86_399) / 86_400)
  return when {
    isTrial -> if (days >= 2) PopopxBadgeChipScale.Days else PopopxBadgeChipScale.Hours
    permanent -> PopopxBadgeChipScale.Permanent
    days >= 1 -> PopopxBadgeChipScale.Days
    else -> PopopxBadgeChipScale.Hours
  }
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