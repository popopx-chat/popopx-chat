package chat.popopx.common.views.tabs

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.material.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.StartPartOfScreen
import chat.popopx.common.cfgsec.PopopxOfficialConfigLinks
import chat.popopx.common.cfgsec.PopopxServerConfigSignalHandler
import chat.popopx.common.cfgsec.popopxHiddenChat
import chat.popopx.common.model.*
import chat.popopx.common.platform.*
import chat.popopx.common.ui.components.PopopxBadge
import chat.popopx.common.ui.glass.LocalPopopxTabBarReserve
import chat.popopx.common.ui.glass.PopopxGlassSurface
import chat.popopx.common.ui.glass.PopopxGlassTier
import chat.popopx.common.ui.glass.popopxGlassBackdrop
import chat.popopx.common.ui.glass.popopxGlassRealtimeSupported
import chat.popopx.common.ui.glass.popopxSpringPress
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxCanvas
import chat.popopx.common.ui.theme.PopopxElevation
import chat.popopx.common.ui.theme.PopopxHairlineStrong
import chat.popopx.common.ui.theme.PopopxRadiusSheet
import chat.popopx.common.ui.theme.PopopxRadiusChip
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.ui.theme.isInDarkTheme
import chat.popopx.common.views.cabin.PopopxCabinView
import chat.popopx.common.views.chatlist.unreadCountStr
import chat.popopx.common.views.contacts.PopopxContactsTabView
import chat.popopx.common.views.helpers.AnimatedViewState
import chat.popopx.common.views.helpers.LocalAppBarHandler
import chat.popopx.common.views.helpers.rememberAppBarHandler
import chat.popopx.common.views.helpers.withBGApi
import chat.popopx.common.views.usersettings.showPopopxMyAddress
import chat.popopx.common.views.me.PopopxMeView
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.StringResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged

// The four-tab shell, ported from apps/ios/Shared/Navigation/MainTabView.swift. It is mounted by
// AndroidScreen (App.kt:332) and nowhere else, and `AndroidScreen` itself is reached only under
// `appPlatform.isAndroid` (App.kt:166), so the desktop tree — and with it the 376 snapshot
// baselines — is untouched by construction rather than by a second gate here.
//
// iOS has five tabs and this bar now carries all five in the iOS order: Chats / Contacts / Cabin /
// Discover / Me. Cabin is the offline Bluetooth mesh plaza and is shown on Android only —
// `PopopxTab.entries` is filtered by `appPlatform.isAndroid` where the bar is built — so a desktop
// composition sees the same four tabs, in the same positions, as before this tab existed. No "service
// accounts" tab is invented: on iOS the eco service accounts are a page inside the Contacts feature, not
// a tab, and their conversations stay in the chat list.
//
// The three structural decisions of the source file port as follows:
// 1. the conversation stays presented by the Chats page's own tree — here that is the existing
//    `ChatView` slide-over of `AndroidScreen`, which covers this whole column, so nothing is
//    re-parented and `chatModel.chatId` keeps exactly one reader;
// 2. the unread badge reuses the definition the app already maintains (`UserInfo.unreadCount`, the
//    same value the profile picker badges) rather than computing a second one;
// 3. opening a conversation from another tab switches the tab back to Chats, because a chat opened
//    while the Contacts tab is showing must be found again when the slide-over is dismissed.

// The glyph of each tab carries the same meaning as the SF Symbol on iOS (MainTabView.swift:87-97):
// two overlapping bubbles (`bubble.left.and.bubble.right`), two people (`person.2`), a broadcasting
// mast (`antenna.radiowaves.left.and.right` — the offline mesh, not the Bluetooth logo), a compass
// (`safari`) and an outlined person in a circle (`person.crop.circle`). All five are outlines so no
// single tab reads as a different state rather than a different place.
enum class PopopxTab(val title: StringResource, val icon: ImageResource) {
  CHATS(MR.strings.main_tab_messages, MR.images.ic_forum),
  CONTACTS(MR.strings.main_tab_contacts, MR.images.ic_group),
  CABIN(MR.strings.cabin_title, MR.images.ic_wifi_tethering),
  DISCOVER(MR.strings.main_tab_discover, MR.images.ic_explore),
  ME(MR.strings.main_tab_me, MR.images.ic_account_circle),
  ;

  companion object {
    fun fromOrdinal(ordinal: Int): PopopxTab = entries.getOrElse(ordinal) { CHATS }
  }
}

/**
 * A one-slot inbox for "land on this tab", for the corners of the app that live outside the shell
 * (`PopopxConnectivityExplainer`'s Cabin radar shortcut). The selected tab lives in [PopopxTabScaffold]'s
 * own `rememberSaveable`, so writes are consumed there and cleared; nothing else reads this.
 */
object PopopxTabRouter {
  val requested = mutableStateOf<PopopxTab?>(null)
}

/**
 * Visual height of the floating glass bar above the navigation-bar inset, with headroom for font
 * scale. Pages add [LocalPopopxTabBarReserve] (this value plus the inset) at the end of their
 * scroll content.
 */
private val PopopxTabBarReserve = 76.dp

@Composable
fun PopopxTabScaffold(userPickerState: MutableStateFlow<AnimatedViewState>) {
  val selected = rememberSaveable { mutableStateOf(PopopxTab.CHATS.ordinal) }
  val tab = PopopxTab.fromOrdinal(selected.value)
  var chatsTabClickSignal by remember { mutableStateOf(0) }

  LaunchedEffect(Unit) {
    snapshotFlow { chatModel.chatId.value }
      .distinctUntilChanged()
      .collect { chatId -> if (chatId != null) selected.value = PopopxTab.CHATS.ordinal }
  }

  val requested = PopopxTabRouter.requested.value
  LaunchedEffect(requested) {
    if (requested != null) {
      selected.value = requested.ordinal
      PopopxTabRouter.requested.value = null
    }
  }

  // The launch seam for the signed cluster configuration, at the same place iOS puts it
  // (MainTabView.swift:240-262): reaching the tab bar is what proves both halves of the precondition — a
  // profile exists, and the controller has started far enough to answer a request. Keying on the user id is
  // what covers iOS's two separate hooks at once: the first composition is its `onAppear`, and a second profile
  // made inside a running process never passes through `onAppear` but does change this key.
  //
  // `promoteStagedIfNeeded` settles an interrupted probe before it looks at the staged frame, so one call
  // covers both halves of the launch path, and it returns immediately when nothing is staged. The seeding delay
  // is not decoration: a subscription issued into the middle of launch is one whose failure has no dialog left
  // to explain it, and `seedOfficialSubscriptions` is silent by design.
  val userId = chatModel.currentUser.value?.userId
  LaunchedEffect(userId) {
    withBGApi { PopopxServerConfigSignalHandler.shared.promoteStagedIfNeeded() }
    delay(PopopxOfficialConfigLinks.SEEDING_DELAY_MILLIS)
    withBGApi { PopopxServerConfigSignalHandler.shared.seedOfficialSubscriptions() }
  }

  // Pages draw edge-to-edge under the floating bar instead of sitting above it in a Column.
  // [LocalPopopxTabBarReserve] is the room each page leaves at the end of its scroll content so the
  // bar never covers the last row; when the bar is hidden the reserve shrinks to the navigation-bar
  // inset alone, so a page that owns the whole column (Cabin's composer) sits flush above the gesture
  // area instead of leaving a bar-sized gap.
  // The bottom bar yields to a conversation (iOS pushes it full-screen over the shell) and to the
  // Cabin tab, whose full-screen plaza hides the five items itself on iOS (`meshHallTabBarHidden`,
  // MeshPlazaView.swift:691); a desktop composition never shows CABIN, so only chat can hide it there.
  val barVisible = popopxTabBarVisible(tab, chatOpen = chatModel.chatId.value != null)
  val navigationBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
  val backdropLayer = rememberGraphicsLayer()
  var backdropOrigin by remember { mutableStateOf(Offset.Unspecified) }
  val recordBackdrop = barVisible && appPlatform.isAndroid && popopxGlassRealtimeSupported()
  Box(Modifier.fillMaxSize().background(PopopxCanvas)) {
    Box(
      Modifier
        .fillMaxSize()
        .background(PopopxCanvas)
        .onGloballyPositioned { backdropOrigin = it.positionInRoot() }
        .popopxGlassBackdrop(backdropLayer, enabled = recordBackdrop)
    ) {
      CompositionLocalProvider(
        LocalPopopxTabBarReserve provides
          (if (barVisible) PopopxTabBarReserve + navigationBarBottom else navigationBarBottom)
      ) {
        // Pages may park off-screen content below their own bounds (the chat list's user picker is a
        // bottom sheet that hides itself with a graphicsLayer translation). Unclipped, that layer shows
        // through the tab bar as a tappable sliver of the last page row.
        Box(Modifier.fillMaxSize().clipToBounds()) {
          when (tab) {
            PopopxTab.CHATS -> StartPartOfScreen(userPickerState, chatsTabClickSignal = chatsTabClickSignal)
            PopopxTab.CONTACTS -> WithAppBar { PopopxContactsTabView() }
            PopopxTab.CABIN -> WithAppBar { PopopxCabinView(onBack = { selected.value = PopopxTab.CHATS.ordinal }) }
            PopopxTab.DISCOVER -> WithAppBar { PopopxDiscoverTabView() }
            PopopxTab.ME -> WithAppBar { PopopxMeView() }
          }
        }
      }
    }
    // iOS presents a conversation as a full-screen push over the shell; while one is open the
    // floating bar must not compose at all. Left composed, it painted over the chat's composer and
    // swallowed taps meant for the chat bar (phase-1 C2: a tap on the header landed on a tab).
    if (barVisible) {
      PopopxTabBar(
        tab,
        backdrop = if (appPlatform.isAndroid) backdropLayer else null,
        backdropOrigin = backdropOrigin,
        modifier = Modifier.align(Alignment.BottomCenter),
      ) {
        if (it == PopopxTab.CHATS) chatsTabClickSignal++
        selected.value = it.ordinal
      }
    }
  }
}

/**
 * Whether the floating tab bar composes at all: hidden while a conversation covers the shell and
 * while Cabin (厢语) is open, where the plaza is full-screen. Factored out so a desktopTest can pin
 * both states (Cabin itself is filtered out of the bar on non-Android).
 */
internal fun popopxTabBarVisible(tab: PopopxTab, chatOpen: Boolean): Boolean =
  !chatOpen && tab != PopopxTab.CABIN

// The pages other than Chats are hosted by the shell, so they need the app-bar collaborator that
// StartPartOfScreen provides for the chat list: `AppBarTitle` and `ColumnWithScrollBar` both read it.
@Composable
private fun WithAppBar(content: @Composable () -> Unit) {
  CompositionLocalProvider(LocalAppBarHandler provides rememberAppBarHandler()) {
    content()
  }
}

/**
 * `ChatModel.totalUnreadCountForAllUsers()` (ChatModel.swift:1191-1210), field for field: each
 * conversation contributes what its own notification setting says it contributes (`enableNtfs` all →
 * unread count, mentions only → the mentions count), the official configuration conversations are
 * excluded, and every non-active profile adds its user-level count. Summing `users[].unreadCount`
 * alone would ignore `enableNtfs` and would badge the hidden configuration chats.
 */
private fun popopxTabBadge(): Int {
  var unread = popopxChatsUnread(chatModel.chats.value)
  chatModel.users.forEach { if (!it.user.activeUser) unread += it.unreadCount }
  return unread
}

/**
 * The chats half of [popopxTabBadge], factored out and injectable so the sys-cfg exclusion is pinned by a
 * test: the per-platform predicate returns false on desktop by design, so a desktopTest can only hold the
 * exclusion through a supplied predicate.
 */
internal fun popopxChatsUnread(
  chats: List<Chat>,
  hidden: (Chat) -> Boolean = ::popopxHiddenChat,
): Int {
  var unread = 0
  chats.forEach { chat ->
    if (hidden(chat)) return@forEach
    when (chat.chatInfo.chatSettings?.enableNtfs) {
      MsgFilter.All -> unread += chat.chatStats.unreadCount
      MsgFilter.Mentions -> unread += chat.chatStats.unreadMentions
      else -> {}
    }
  }
  return unread
}

@Composable
private fun PopopxTabBar(
  selected: PopopxTab,
  backdrop: androidx.compose.ui.graphics.layer.GraphicsLayer?,
  backdropOrigin: Offset,
  modifier: Modifier = Modifier,
  onSelect: (PopopxTab) -> Unit,
) {
  val unread = popopxTabBadge()
  Column(modifier.fillMaxWidth()) {
    // Glisse Regular glass: realtime backdrop blur on Android 12+, dense frost fallback elsewhere
    // (composite fill over the theme surface keeps label contrast AA on every device); 1dp specular
    // rim and a soft layered shadow. The navigation-bar inset stays outside the glass so the bar
    // floats above the system gesture area. Geometry (12dp gutters, sheet radius) is unchanged.
    PopopxGlassSurface(
      tier = PopopxGlassTier.Regular,
      cornerRadius = PopopxRadiusSheet,
      backdrop = backdrop,
      backdropOrigin = backdropOrigin,
      modifier = Modifier
        .fillMaxWidth()
        .padding(start = PopopxSpace.s, end = PopopxSpace.s, top = PopopxSpace.xxs),
    ) {
      Row(Modifier.fillMaxWidth()) {
        // The tab the red line keeps off every other platform, filtered where the bar is built rather than
        // inside the page: an entry that renders nothing would still take a slot in the row.
        PopopxTab.entries.filter { it != PopopxTab.CABIN || appPlatform.isAndroid }.forEach { tab ->
          PopopxTabBarItem(tab, tab == selected, if (tab == PopopxTab.CHATS) unread else 0, onSelect)
        }
      }
    }
    Spacer(Modifier.height(PopopxSpace.xs))
    Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
  }
}

@Composable
private fun RowScope.PopopxTabBarItem(tab: PopopxTab, isSelected: Boolean, unread: Int, onSelect: (PopopxTab) -> Unit) {
  val tint = if (isSelected) PopopxBrand else MaterialTheme.colors.secondary
  val haptics = LocalHapticFeedback.current
  val pressSource = remember { MutableInteractionSource() }
  Column(
    Modifier
      .weight(1f)
      .heightIn(min = PopopxSize.hitTarget)
      .popopxSpringPress(pressSource)
      .selectable(
        selected = isSelected,
        interactionSource = pressSource,
        indication = LocalIndication.current,
        role = Role.Tab,
        onClick = {
          if (!isSelected) haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
          onSelect(tab)
        }
      )
      .padding(top = PopopxSpace.xs, bottom = 6.dp),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    // iOS 26 marks the selected tab with a tinted wash behind its glyph and label, not with a
    // different bar material; the pill hugs the content so each slot keeps its own width.
    Column(
      Modifier
        .clip(RoundedCornerShape(PopopxRadiusChip))
        .background(if (isSelected) PopopxBrand.copy(alpha = PopopxAlpha.wash) else Color.Transparent)
        .padding(horizontal = PopopxSpace.xs, vertical = PopopxSpace.xxs),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
      Box(contentAlignment = Alignment.TopEnd) {
        Icon(painterResource(tab.icon), null, Modifier.size(PopopxSize.iconXl), tint = tint)
        if (unread > 0) {
          val offset = with(LocalDensity.current) { (4.sp).toDp() }
          PopopxBadge(unreadCountStr(unread), Modifier.offset(x = offset, y = -offset))
        }
      }
      Spacer(Modifier.height(3.dp))
      Text(
        stringResource(tab.title),
        style = PopopxTypeScale.micro,
        fontWeight = FontWeight.Medium,
        color = tint,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
      )
    }
  }
}
