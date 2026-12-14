package chat.popopx.common.views.tabs

import SectionItemView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.AlertDialog
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.material.pullrefresh.PullRefreshIndicator
import androidx.compose.material.pullrefresh.pullRefresh
import androidx.compose.material.pullrefresh.rememberPullRefreshState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import chat.popopx.common.cfgsec.PopopxOfficialConfigLinks
import chat.popopx.common.channels.PopopxChannelsFeedView
import chat.popopx.common.cfgsec.popopxHiddenChat
import chat.popopx.common.commerce.PopopxCreditsManager
import chat.popopx.common.copilot.PopopxEcoAssistantHost
import chat.popopx.common.copilot.showPopopxEcoAssistantSheet
import chat.popopx.common.discover.PopopxActivationResult
import chat.popopx.common.discover.PopopxDiscoverCatalog
import chat.popopx.common.discover.PopopxDiscoverCopy
import chat.popopx.common.discover.PopopxDiscoverFilter
import chat.popopx.common.discover.PopopxDiscoverLimits
import chat.popopx.common.discover.PopopxDiscoverSection
import chat.popopx.common.discover.PopopxDiscoverServiceStatus
import chat.popopx.common.discover.PopopxMacNodeBinding
import chat.popopx.common.discover.PopopxNodeCycleCost
import chat.popopx.common.discover.PopopxNodeFeedItem
import chat.popopx.common.discover.PopopxNodeFeedSnapshot
import chat.popopx.common.discover.PopopxNodeMenuAction
import chat.popopx.common.discover.PopopxNodeResultCard
import chat.popopx.common.discover.PopopxNodeResultStatus
import chat.popopx.common.discover.PopopxNodeServiceId
import chat.popopx.common.discover.PopopxNodeCapability
import chat.popopx.common.discover.PopopxPairingAccept
import chat.popopx.common.discover.PopopxSubscriptionEngine
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.signal.PopopxSilentSignalingRouter
import chat.popopx.common.views.chatlist.connectIfOpenedViaUri
import chat.popopx.common.views.chatlist.showPopopxPrivateToolsSheet
import chat.popopx.common.ui.components.LocalPopopxToast
import chat.popopx.common.ui.components.POPOPX_ASYNC_ACTION_TIMEOUT_MS
import chat.popopx.common.ui.components.PopopxCard
import chat.popopx.common.ui.components.PopopxChip
import chat.popopx.common.ui.components.PopopxDivider
import chat.popopx.common.ui.components.PopopxPressable
import chat.popopx.common.ui.components.PopopxOtpCodeField
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.components.PopopxSlideToConfirm
import chat.popopx.common.ui.components.PopopxToggleRow
import chat.popopx.common.ui.components.PopopxToastTone
import chat.popopx.common.ui.components.rememberAsyncActionGuard
import chat.popopx.common.ui.glass.LocalPopopxTabBarReserve
import chat.popopx.common.ui.glass.PopopxGlassCard
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxDangerFill
import chat.popopx.common.ui.theme.PopopxElevation
import chat.popopx.common.ui.theme.PopopxFieldSurface
import chat.popopx.common.ui.theme.PopopxHairlineInner
import chat.popopx.common.ui.theme.PopopxHairlineStrong
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxMesh
import chat.popopx.common.ui.theme.PopopxMeshInk
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxOnDanger
import chat.popopx.common.ui.theme.PopopxRadiusCard
import chat.popopx.common.ui.theme.PopopxRadiusChip
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSeparator
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSuccess
import chat.popopx.common.ui.theme.PopopxSuccessInk
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.ui.theme.isInDarkTheme
import chat.popopx.common.views.commerce.showPopopxBadgePaywall
import chat.popopx.common.views.health.PopopxDiscoverHealthBriefingRow
import chat.popopx.common.views.localai.PopopxDiscoverAiEngineRow
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.AutoMirroredIcon
import chat.popopx.common.views.helpers.DefaultBasicTextField
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.usersettings.popopxTeamUri
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.common.views.newchat.PopopxCardActionButton
import chat.popopx.common.views.newchat.QRCodeScanner
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

// The Discover tab: the local edge-service shelf. Ported from
// apps/ios/Shared/Features/Discover/PopopxDiscoverView.swift, DiscoverServiceDetailSheet.swift and
// DiscoverServiceRoomView.swift, and it deliberately contains no new protocol logic — every name,
// price and command token on this screen comes out of PopopxDiscoverCatalog, so the plaza cannot
// say something the wire layer does not.
//
// The live cycle state is read from PopopxSubscriptionEngine. The engine is not observable, so the
// screens derive their values inside `remember(…, tick)` and bump a local tick after every mutation
// — the same explicit invalidation the pairing sheet already uses for its probe. The service room
// polls the engine on a short interval while it is on screen, because a Mac's result cards land
// through the signal router with no listener this module can subscribe to.
//
// The room's send is `PopopxSubscriptionEngine.dispatch(action, send)` — the suspend overload that
// takes the app's real router as the sender. The engine's constructor seam cannot be installed on
// `shared` (it is a private constructor val defaulting to "refuse"), so the room injects the one
// honest transport instead of pretending the sync seam works.
//
// The Mac-node QR camera is no longer absent: bonding offers the same two actions iOS does — scan the
// node's QR code (the shared `QRCodeScanner`) or reveal the paste field. Both feed the one engine
// entry, `acceptPastedCode`, so a scanned string passes through exactly the same signature and
// freshness checks a pasted one does; the camera grants no shortcut into the pairing state.

@Composable
fun PopopxDiscoverTabView() {
  // Two independent stores own this screen's state (PopopxDiscoverStores.kt): the directory's
  // chip and query, and the devices tier's derived capability summary. The engine keeps owning
  // the cycles themselves; nothing here adds observable surface to ChatModel.
  val directory = rememberSaveable(saver = PopopxDiscoverDirectoryStore.Saver) { PopopxDiscoverDirectoryStore() }
  val searchState = rememberSaveable(stateSaver = TextFieldValue.Saver) {
    mutableStateOf(TextFieldValue(directory.searchText))
  }
  val engine = PopopxSubscriptionEngine.shared
  val connection = PopopxConnectionStore
  // Re-derive the summary after every recomposition; the store's signature gate makes this a
  // no-op unless the binding or a running cycle actually changed.
  SideEffect { connection.sync(engine) }

  val binding = engine.binding
  val nodeFeed = engine.nodeFeed
  val shelves = PopopxDiscoverCatalog.visibleSections(directory.filter, directory.searchText)
  var showRevokeConfirm by remember { mutableStateOf(false) }
  // Bumped by the detail sheet after the engine mutates in place, because the engine holds no
  // observable state: the chips, the followed strip and the card badges re-derive on this key.
  var engineTick by remember { mutableStateOf(0) }
  // The plaza's `.refreshable { data.sweep() }` (PopopxDiscoverView.swift:79): cycle renewals run
  // on pull, same trigger as the iOS list. The sweep is synchronous, so the short hold keeps the
  // indicator perceivable instead of flashing for one frame.
  val refreshScope = rememberCoroutineScope()
  var refreshing by remember { mutableStateOf(false) }
  val pullRefreshState = rememberPullRefreshState(
    refreshing = refreshing,
    onRefresh = {
      if (!refreshing) {
        refreshing = true
        refreshScope.launch {
          engine.onPullToRefresh()
          delay(300)
          refreshing = false
          engineTick++
        }
      }
    }
  )

  Box(Modifier.fillMaxSize().statusBarsPadding().pullRefresh(pullRefreshState)) {
    LazyColumn(Modifier.fillMaxSize()) {
      // Tier 1 · my devices and connection capabilities. The node banner, the capability summary
      // it feeds, the setup guide and the node's own signed feed.
      item(key = "tier1.header") {
        PopopxDiscoverTierHeader("01", stringResource(MR.strings.discover_tier_devices_title))
      }
      item(key = "tier1.banner") { PopopxDiscoverNodeBanner(binding) }
      if (binding != null) {
        item(key = "tier1.capabilities") {
          PopopxDiscoverCapabilityCard(
            deviceLabel = connection.deviceLabel ?: stringResource(MR.strings.discover_node_heading),
            connected = connection.isConnected,
            mounted = connection.mounted,
            onManage = { showNodePairingSheet() },
            onRevoke = { showRevokeConfirm = true },
          )
        }
      }
      item(key = "tier1.guide") { PopopxDiscoverGuideRow(binding) }
      item(key = "tier1.feed") { PopopxNodeFeedSection(nodeFeed) }
      item(key = "tier1.channels") { PopopxDiscoverChannelsRow() }

      // Tier 2 · official and followed services. "Followed" is exactly the subscription records:
      // activation is the catalogue's only persistent relationship.
      item(key = "tier2.header") {
        PopopxDiscoverTierHeader("02", stringResource(MR.strings.discover_tier_official_title))
      }
      item(key = "tier2.official") { PopopxDiscoverOfficialShelf() }
      item(key = "tier2.followed") {
        PopopxDiscoverFollowedSection(engineTick) { service -> showServiceDetail(service) { engineTick++ } }
      }

      // Tier 3 · new services and tools. The assistant runs on this phone and is not a paid shelf;
      // the search and the category chips belong to the directory below them.
      item(key = "tier3.header") {
        PopopxDiscoverTierHeader("03", stringResource(MR.strings.discover_tier_directory_title))
      }
      item(key = "tier3.assistant") { PopopxDiscoverAssistantRow() }
      item(key = "tier3.health") { PopopxDiscoverHealthBriefingRow() }
      item(key = "tier3.engine") { PopopxDiscoverAiEngineRow() }
      item(key = "tier3.search") {
        PopopxDiscoverSearchField(searchState) { directory.searchText = it }
      }
      item(key = "tier3.filters") {
        PopopxDiscoverFilterChips(directory.filter, engineTick) { index -> directory.filterIndex = index }
      }
      items(shelves, key = { it.id }) { shelf ->
        PopopxDiscoverDirectoryShelf(shelf.section, shelf.services, engineTick) { service ->
          showServiceDetail(service) { engineTick++ }
        }
      }
      // The shelf boundary note (PopopxDiscoverView.swift:298-303): printed only under a non-empty
      // directory, because a caption over nothing reads as a bug in the catalogue.
      if (shelves.isNotEmpty()) {
        item(key = "tier3.footer.note") {
          Text(
            stringResource(MR.strings.discover_service_section_footer),
            style = PopopxTypeScale.caption,
            color = PopopxLabelHint,
            modifier = Modifier
              .padding(horizontal = PopopxSpace.gutter)
              .padding(top = PopopxSpace.xxs)
          )
        }
      }
      item(key = "tier3.footer") { Spacer(Modifier.height(PopopxSpace.m + LocalPopopxTabBarReserve.current)) }
    }
    PullRefreshIndicator(
      refreshing = refreshing,
      state = pullRefreshState,
      modifier = Modifier.align(Alignment.TopCenter),
      backgroundColor = PopopxSurface,
      contentColor = PopopxBrand,
    )
  }

  // The one-tap revoke confirms first, then forgets the node through the pairing sheet's own
  // `unbind` path — no second bookkeeping route.
  if (showRevokeConfirm) {
    AlertDialog(
      onDismissRequest = { showRevokeConfirm = false },
      text = { Text(stringResource(MR.strings.discover_unbind_note)) },
      confirmButton = {
        TextButton(onClick = {
          showRevokeConfirm = false
          connection.revoke(engine)
        }) { Text(stringResource(MR.strings.discover_unbind_action)) }
      },
      dismissButton = {
        TextButton(onClick = { showRevokeConfirm = false }) { Text(stringResource(MR.strings.cancel_verb)) }
      },
    )
  }
}

@Composable
private fun PopopxDiscoverSearchField(searchText: MutableState<TextFieldValue>, onQueryChange: (String) -> Unit = {}) {
  Surface(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = PopopxSpace.gutter, vertical = PopopxSpace.xs),
    shape = RoundedCornerShape(PopopxRadiusControl),
    color = PopopxFieldSurface,
    border = BorderStroke(PopopxSize.hairline, PopopxHairlineStrong),
  ) {
    DefaultBasicTextField(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = PopopxSpace.s, vertical = PopopxSpace.xs),
      state = searchText,
      leadingIcon = {
        Icon(painterResource(MR.images.ic_search), null, Modifier.size(PopopxSize.iconM), tint = PopopxLabelHint)
      },
      placeholder = {
        Text(
          stringResource(MR.strings.discover_search_services),
          style = PopopxTypeScale.body,
          color = PopopxLabelHint
        )
      },
      keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
      onValueChange = {
        searchText.value = it
        onQueryChange(it.text)
      },
    )
  }
}

@Composable
private fun PopopxDiscoverFilterChips(selected: PopopxDiscoverFilter, refreshKey: Int, onSelect: (Int) -> Unit) {
  // `activeCountByFilter` omits empty filters rather than printing zero (engine :255-265), so a
  // chip count appearing means something is live under it right now.
  val counts = remember(refreshKey) { PopopxSubscriptionEngine.shared.activeCountByFilter() }
  Row(
    Modifier
      .fillMaxWidth()
      .horizontalScroll(rememberScrollState())
      .padding(horizontal = PopopxSpace.gutter, vertical = PopopxSpace.xxs),
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
  ) {
    PopopxDiscoverFilter.entries.forEach { filter ->
      val count = counts[filter]
      PopopxChip(
        text = if (count != null) "${filter.title} · $count" else filter.title,
        selected = filter == selected,
        onClick = { onSelect(PopopxDiscoverFilter.entries.indexOf(filter)) }
      )
    }
  }
}

// The three tier headers of the reorganised tab (PopopxDiscoverView.swift:63-71), numbered like
// the iOS metric label so the three layers read in one glance: devices, official, directory.
@Composable
private fun PopopxDiscoverTierHeader(index: String, title: String) {
  Row(
    Modifier
      .fillMaxWidth()
      .padding(start = PopopxSpace.gutter, end = PopopxSpace.gutter, top = PopopxSpace.l, bottom = PopopxSpace.xs),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)
  ) {
    // `firstTextBaseline` on iOS, and the number sits in metricSmall — eleven points against the
    // seventeen-point title, so baseline alignment is visible rather than academic.
    Text(index, style = PopopxTypeScale.metricSmall, color = PopopxBrand, modifier = Modifier.alignByBaseline())
    Text(
      title,
      style = PopopxTypeScale.headline,
      color = MaterialTheme.colors.onBackground,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.alignByBaseline()
    )
  }
}

// Tier 1's capability summary (PopopxDiscoverView.swift:186-291): the union of capabilities behind
// the services whose cycle is actually running, plus the two lifecycle actions. The chips are the
// five fixed capabilities, always all shown — an unmounted one is the honest "not available" state
// rather than a missing entry the user has to notice.
@Composable
private fun PopopxDiscoverCapabilityCard(
  deviceLabel: String,
  connected: Boolean,
  mounted: List<PopopxNodeCapability>,
  onManage: () -> Unit,
  onRevoke: () -> Unit,
) {
  PopopxCard(Modifier.padding(horizontal = PopopxSpace.gutter, vertical = PopopxSpace.xxs)) {
    Text(
      deviceLabel,
      style = PopopxTypeScale.headline,
      color = MaterialTheme.colors.onBackground,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis
    )
    Spacer(Modifier.height(PopopxSpace.xxs))
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
    ) {
      Box(
        Modifier
          .size(PopopxSize.statusDot)
          .clip(CircleShape)
          .background(if (connected) PopopxMeshInk else PopopxLabelHint)
      )
      Text(stringResource(MR.strings.discover_capabilities_label), style = PopopxTypeScale.caption, color = PopopxLabelHint)
    }
    Spacer(Modifier.height(PopopxSpace.s))
    Row(
      Modifier
        .fillMaxWidth()
        .horizontalScroll(rememberScrollState()),
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
    ) {
      PopopxNodeCapability.entries.forEach { capability ->
        val isMounted = capability in mounted
        Row(
          Modifier
            .clip(RoundedCornerShape(PopopxRadiusChip))
            .background((if (isMounted) PopopxBrand else PopopxLabelHint).copy(alpha = PopopxAlpha.wash))
            .padding(horizontal = PopopxSpace.s, vertical = PopopxSpace.xxs),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs)
        ) {
          Icon(
            painterResource(popopxCapabilityIcon(capability)),
            null,
            Modifier.size(PopopxSize.iconS),
            tint = if (isMounted) PopopxBrand else PopopxLabelHint
          )
          Text(
            popopxCapabilityTitle(capability),
            style = PopopxTypeScale.caption,
            color = if (isMounted) PopopxBrand else PopopxLabelHint,
            maxLines = 1
          )
        }
      }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.m)) {
      TextButton(onClick = onManage, contentPadding = PaddingValues(0.dp)) {
        Text(stringResource(MR.strings.discover_manage_action), style = PopopxTypeScale.callout, color = PopopxBrand)
      }
      TextButton(onClick = onRevoke, contentPadding = PaddingValues(0.dp)) {
        Text(stringResource(MR.strings.discover_unbind_action), style = PopopxTypeScale.callout, color = PopopxDangerFill)
      }
    }
  }
}

private fun popopxCapabilityIcon(capability: PopopxNodeCapability): ImageResource = when (capability) {
  PopopxNodeCapability.COMPUTE_SANDBOX -> MR.images.ic_dns
  PopopxNodeCapability.SMART_HOME -> MR.images.ic_lightbulb
  PopopxNodeCapability.CALENDAR -> MR.images.ic_calendar
  PopopxNodeCapability.VISUAL_SECURITY -> MR.images.ic_videocam
  PopopxNodeCapability.IM_BRIDGE -> MR.images.ic_arrows_left_right
}

@Composable
private fun popopxCapabilityTitle(capability: PopopxNodeCapability): String = stringResource(
  when (capability) {
    PopopxNodeCapability.COMPUTE_SANDBOX -> MR.strings.discover_capability_compute
    PopopxNodeCapability.SMART_HOME -> MR.strings.discover_capability_smarthome
    PopopxNodeCapability.CALENDAR -> MR.strings.discover_capability_calendar
    PopopxNodeCapability.VISUAL_SECURITY -> MR.strings.discover_capability_security
    PopopxNodeCapability.IM_BRIDGE -> MR.strings.discover_capability_imbridge
  }
)

// Tier 2's followed strip (PopopxDiscoverView.swift:351-431): "followed" is exactly the
// subscription records — an activated cycle is the catalogue's only persistent relationship, so
// nothing here invents a second follow concept.
@Composable
private fun PopopxDiscoverFollowedSection(refreshKey: Int, onOpen: (PopopxNodeServiceId) -> Unit) {
  val engine = PopopxSubscriptionEngine.shared
  val followed = remember(refreshKey) {
    PopopxNodeServiceId.entries.filter {
      engine.statusFor(it) !is PopopxDiscoverServiceStatus.NotActivated
    }
  }
  Column(
    Modifier
      .fillMaxWidth()
      .padding(horizontal = PopopxSpace.gutter, vertical = PopopxSpace.xxs),
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
  ) {
    if (followed.isEmpty()) {
      Text(stringResource(MR.strings.discover_followed_empty), style = PopopxTypeScale.caption, color = PopopxLabelHint)
    } else {
      followed.forEach { service ->
        key(service, refreshKey) {
          PopopxDiscoverFollowedRow(service, engine.statusFor(service), onOpen)
        }
      }
    }
  }
}

@Composable
private fun PopopxDiscoverFollowedRow(
  service: PopopxNodeServiceId,
  status: PopopxDiscoverServiceStatus,
  onOpen: (PopopxNodeServiceId) -> Unit,
) {
  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(PopopxRadiusControl),
    color = PopopxSurface,
    border = BorderStroke(PopopxSize.hairline, PopopxHairlineStrong),
    elevation = if (isInDarkTheme()) 0.dp else PopopxElevation.card,
  ) {
    Row(
      Modifier
        .clickable { onOpen(service) }
        .padding(horizontal = PopopxSpace.s, vertical = PopopxSpace.xs),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)
    ) {
      PopopxDiscoverMonogram(service, 34.dp)
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          service.title,
          style = PopopxTypeScale.headline,
          color = MaterialTheme.colors.onBackground,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis
        )
        Text(status.label, style = PopopxTypeScale.caption, color = PopopxLabelHint, maxLines = 1, overflow = TextOverflow.Ellipsis)
      }
      PopopxDiscoverTag(stringResource(MR.strings.discover_follows_badge))
      Icon(painterResource(MR.images.ic_chevron_right), null, Modifier.size(PopopxSize.iconS), tint = PopopxLabelHint)
    }
  }
}

// Tier 3's directory: the same shelves as before, now as a two-column card grid
// (PopopxDiscoverView.swift:1110-1211). An odd last row keeps its card at half width so one card
// never stretches across the page.
@Composable
private fun PopopxDiscoverDirectoryShelf(
  section: PopopxDiscoverSection,
  services: List<PopopxNodeServiceId>,
  refreshKey: Int,
  onOpen: (PopopxNodeServiceId) -> Unit,
) {
  Column(Modifier.fillMaxWidth().padding(horizontal = PopopxSpace.gutter, vertical = PopopxSpace.xxs)) {
    Text(
      section.title,
      style = PopopxTypeScale.headline,
      color = MaterialTheme.colors.onBackground,
      modifier = Modifier.padding(top = PopopxSpace.s, bottom = PopopxSpace.xs)
    )
    Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
      services.chunked(2).forEach { row ->
        Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
          row.forEach { service ->
            PopopxDiscoverDirectoryCard(service, Modifier.weight(1f), refreshKey, onOpen)
          }
          if (row.size == 1) Spacer(Modifier.weight(1f))
        }
      }
    }
  }
}

@Composable
private fun PopopxDiscoverDirectoryCard(
  service: PopopxNodeServiceId,
  modifier: Modifier = Modifier,
  refreshKey: Int = 0,
  onOpen: (PopopxNodeServiceId) -> Unit,
) {
  val status = remember(refreshKey) { PopopxSubscriptionEngine.shared.statusFor(service) }
  val priceLabel = popopxDiscoverPriceLabel(service.cycleCost)
  Surface(
    modifier = modifier.clickable { onOpen(service) },
    shape = RoundedCornerShape(PopopxRadiusCard),
    color = PopopxSurface,
    border = BorderStroke(PopopxSize.hairline, PopopxHairlineStrong),
    elevation = if (isInDarkTheme()) 0.dp else PopopxElevation.card,
  ) {
    Column(Modifier.padding(PopopxSpace.s), verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
      Row(verticalAlignment = Alignment.Top) {
        PopopxDiscoverMonogram(service, 30.dp)
        Spacer(Modifier.weight(1f))
        PopopxDiscoverStatusBadge(status)
      }
      Text(
        service.title,
        style = PopopxTypeScale.headline,
        color = MaterialTheme.colors.onBackground,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis
      )
      Text(
        service.tagline,
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis
      )
      Text(
        priceLabel,
        style = PopopxTypeScale.metricSmall,
        color = PopopxBrand,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis
      )
      // The on-device chip (PopopxDiscoverView.swift:1322-1331): every shelf card names the Mac
      // as where the work runs, so "official" never reads as "cloud".
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
          .clip(RoundedCornerShape(PopopxRadiusChip))
          .background(PopopxMesh.copy(alpha = PopopxAlpha.wash))
          .padding(horizontal = 6.dp, vertical = 3.dp)
      ) {
        Icon(painterResource(MR.images.ic_desktop), null, Modifier.size(9.dp), tint = PopopxMeshInk)
        Text(stringResource(MR.strings.discover_edge_badge), style = PopopxTypeScale.micro, color = PopopxMeshInk, maxLines = 1)
      }
    }
  }
}

// iOS draws each tile with the service's SF Symbol. The moko set has no such catalogue, so each
// service maps to the shipped icon that keeps its meaning; the mapping lives here, one row per
// service, so a new service must choose its glyph instead of silently inheriting an initial.
private fun popopxDiscoverServiceIcon(service: PopopxNodeServiceId): ImageResource = when (service) {
  PopopxNodeServiceId.ShadowCos -> MR.images.ic_agent
  PopopxNodeServiceId.ZeroTrustWarroom -> MR.images.ic_all_inclusive
  PopopxNodeServiceId.ZerotraceStudio -> MR.images.ic_visibility_off
  PopopxNodeServiceId.SoloAutopilot -> MR.images.ic_photo_library
  PopopxNodeServiceId.CreatorPaywallHub -> MR.images.ic_smart_display
  PopopxNodeServiceId.EdgeComputeMesh -> MR.images.ic_wifi_tethering
  PopopxNodeServiceId.MorningTv -> MR.images.ic_light_mode
  PopopxNodeServiceId.PhantomSentinel -> MR.images.ic_secure_shield_lock
  PopopxNodeServiceId.ChronoArk -> MR.images.ic_timer
  PopopxNodeServiceId.HealthSentinel -> MR.images.ic_article
}

@Composable
private fun PopopxDiscoverMonogram(service: PopopxNodeServiceId, size: Dp) {
  Box(
    contentAlignment = Alignment.Center,
    modifier = Modifier
      .size(size)
      .clip(RoundedCornerShape(PopopxRadiusChip))
      .background(PopopxBrand.copy(alpha = PopopxAlpha.wash))
  ) {
    Icon(
      painterResource(popopxDiscoverServiceIcon(service)),
      null,
      Modifier.size(size * 0.5f),
      tint = PopopxBrand,
    )
  }
}

@Composable
private fun PopopxDiscoverTag(text: String) {
  Text(
    text,
    style = PopopxTypeScale.micro,
    color = PopopxBrand,
    maxLines = 1,
    modifier = Modifier
      .clip(RoundedCornerShape(PopopxRadiusChip))
      .background(PopopxBrand.copy(alpha = PopopxAlpha.wash))
      .padding(horizontal = PopopxSpace.xs, vertical = 2.dp)
  )
}

// The three states that matter at a glance are "running", "needs something" and "nothing yet";
// the dot only carries those meanings and the label says the rest in words
// (PopopxDiscoverView.swift:1350-1410). NotActivated keeps a neutral badge instead of vanishing:
// an unactivated service that loses its badge reads as a different class of service.
@Composable
private fun PopopxDiscoverStatusBadge(status: PopopxDiscoverServiceStatus) {
  val (dot, ink, fill) = when (status) {
    is PopopxDiscoverServiceStatus.Active, PopopxDiscoverServiceStatus.Metered ->
      Triple(PopopxSuccess, PopopxSuccessInk, PopopxSuccess)
    is PopopxDiscoverServiceStatus.ExpiringToday ->
      Triple(PopopxBrand, PopopxBrand, PopopxBrand)
    is PopopxDiscoverServiceStatus.AwaitingBalance, PopopxDiscoverServiceStatus.Expired ->
      Triple(PopopxDangerFill, PopopxDangerFill, PopopxDangerFill)
    PopopxDiscoverServiceStatus.NotActivated ->
      Triple(PopopxLabelHint, MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary), PopopxSeparator)
  }
  Row(
    Modifier
      .clip(RoundedCornerShape(PopopxRadiusChip))
      .background(fill.copy(alpha = PopopxAlpha.wash))
      .padding(horizontal = 6.dp, vertical = 3.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(3.dp)
  ) {
    Box(
      Modifier
        .size(5.dp)
        .clip(CircleShape)
        .background(dot)
    )
    Text(popopxDiscoverStatusLabel(status), style = PopopxTypeScale.micro, color = ink, maxLines = 1)
  }
}

/** `status.label` localized. The engine keeps the English constants for wire/tests; the UI reads resources. */
@Composable
private fun popopxDiscoverStatusLabel(status: PopopxDiscoverServiceStatus): String = stringResource(
  when (status) {
    PopopxDiscoverServiceStatus.NotActivated -> MR.strings.discover_status_not_activated
    is PopopxDiscoverServiceStatus.Active ->
      if (status.autoRenew) MR.strings.discover_status_running_auto_renew else MR.strings.discover_status_running
    is PopopxDiscoverServiceStatus.ExpiringToday -> MR.strings.discover_status_expires_today
    is PopopxDiscoverServiceStatus.AwaitingBalance -> MR.strings.discover_status_waiting_credits
    PopopxDiscoverServiceStatus.Expired -> MR.strings.discover_status_paused
    PopopxDiscoverServiceStatus.Metered -> MR.strings.discover_status_pay_per_task
  }
)

/** `cycleCost.priceLabel` localized (`cyclePriceFormat`, DiscoverCatalogModels.swift:765). */
@Composable
private fun popopxDiscoverPriceLabel(cost: PopopxNodeCycleCost): String = when (cost) {
  is PopopxNodeCycleCost.Credits -> stringResource(MR.strings.discover_price_format, cost.amount)
  PopopxNodeCycleCost.UsageBased -> stringResource(MR.strings.discover_status_pay_per_task)
}

private fun showServiceDetail(service: PopopxNodeServiceId, onEngineChanged: () -> Unit) {
  ModalManager.start.showModalCloseable(cardScreen = true) { _ ->
    PopopxDiscoverServiceDetailPage(service, onEngineChanged)
  }
}

private fun showServiceRoom(service: PopopxNodeServiceId) {
  ModalManager.start.showModalCloseable(cardScreen = true) { _ ->
    PopopxDiscoverServiceRoomPage(service)
  }
}

/**
 * `DiscoverServiceDetailSheet.swift` on Android tokens: the balance + hero card, what-it-does,
 * the billing facts read from `cycleCost` (never restated in prose), the renewal switch with its
 * consent dialog, history, and the price action. The engine mutates in place, so every derived
 * value sits inside `remember(service, tick)` and each mutation bumps the tick and fans it out to
 * the plaza behind this sheet via [onEngineChanged].
 */
@Composable
private fun PopopxDiscoverServiceDetailPage(service: PopopxNodeServiceId, onEngineChanged: () -> Unit) {
  val engine = PopopxSubscriptionEngine.shared
  val toast = LocalPopopxToast.current
  var tick by remember { mutableStateOf(0) }
  val status = remember(service, tick) { engine.statusFor(service) }
  val subscription = remember(service, tick) { engine.subscriptionFor(service) }
  val balance = remember(tick) { PopopxCreditsManager.shared.balance }
  val amount = service.cycleCost.renewalCredits
  var showActivationConfirm by remember { mutableStateOf(false) }
  var showStopConfirm by remember { mutableStateOf(false) }
  var pendingAutoRenew by remember { mutableStateOf(false) }
  val notifyChanged = {
    tick++
    onEngineChanged()
  }

  // Copy the click handlers will need after leaving composition context.
  val activationBody = stringResource(
    MR.strings.discover_activation_confirm_body,
    service.title,
    PopopxDiscoverLimits.CYCLE_DAYS,
    amount ?: 0,
  )
  val autoRenewConfirmBody = stringResource(
    MR.strings.discover_auto_renew_confirm_body,
    PopopxDiscoverLimits.CYCLE_DAYS,
    amount ?: 0,
  )
  val stopBody = stringResource(MR.strings.discover_stop_body_format, service.title)
  val activatedMessage = stringResource(MR.strings.discover_activated_format, service.title)
  val deactivatedMessage = stringResource(MR.strings.discover_deactivated_notice)

  ColumnWithScrollBar {
    AppBarTitle(service.title)
    Column(
      Modifier.padding(horizontal = PopopxSpace.gutter),
      verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
    ) {
      // Balance + hero (DiscoverServiceDetailSheet.swift:47-60).
      PopopxCard {
        Text(
          stringResource(MR.strings.discover_credits_balance),
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
        )
        Text(
          stringResource(MR.strings.discover_credits_amount_format, balance),
          style = PopopxTypeScale.title2,
          color = MaterialTheme.colors.onBackground
        )
        Spacer(Modifier.height(PopopxSpace.xs))
        PopopxDivider()
        Spacer(Modifier.height(PopopxSpace.xs))
        PopopxDiscoverDetailHero(service, status)
      }

      // What it does.
      PopopxCard {
        PopopxDiscoverCardTitle(stringResource(MR.strings.discover_detail_highlights_title))
        service.highlights.forEach { highlight ->
          Row(
            Modifier.padding(vertical = 2.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
          ) {
            Icon(painterResource(MR.images.ic_check_circle), null, Modifier.size(11.dp), tint = PopopxSuccessInk)
            Text(
              highlight,
              style = PopopxTypeScale.subheadline,
              color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
              modifier = Modifier.weight(1f)
            )
          }
        }
      }

      // Billing facts, read from the same cycleCost the charge reads.
      PopopxCard {
        PopopxDiscoverCardTitle(stringResource(MR.strings.discover_detail_billing_title))
        when (val cost = service.cycleCost) {
          is PopopxNodeCycleCost.Credits -> {
            PopopxDiscoverFactRow(
              stringResource(MR.strings.discover_detail_price_label),
              stringResource(MR.strings.discover_price_format, cost.amount),
              emphasised = true
            )
            PopopxDiscoverFactRow(
              stringResource(MR.strings.discover_detail_cycle_label),
              stringResource(MR.strings.discover_detail_cycle_length)
            )
            val sub = subscription
            if (sub != null && sub.expiresAtMs > 0) {
              PopopxDiscoverFactRow(
                stringResource(MR.strings.discover_detail_ends_label),
                stringResource(MR.strings.discover_expiry_format, popopxDiscoverDate(sub.expiresAtMs))
              )
              if (sub.autoRenew) {
                PopopxDiscoverFactRow(
                  stringResource(MR.strings.discover_detail_renews_label),
                  stringResource(
                    MR.strings.discover_expiry_format,
                    popopxDiscoverDate(sub.expiresAtMs + PopopxDiscoverLimits.CYCLE_MILLIS)
                  )
                )
              }
            }
          }
          PopopxNodeCycleCost.UsageBased ->
            PopopxDiscoverNote(stringResource(MR.strings.discover_detail_metered_body))
        }
        Spacer(Modifier.height(PopopxSpace.xs))
        PopopxDiscoverNote(stringResource(MR.strings.discover_auto_renew_explanation))
      }

      // Renewal switch + history exist only once there is a cycle (DiscoverServiceDetailSheet.swift:182-238).
      val sub = subscription
      if (sub != null) {
        PopopxCard {
          PopopxDiscoverCardTitle(stringResource(MR.strings.discover_detail_renewal_title))
          PopopxToggleRow(
            title = stringResource(MR.strings.discover_auto_renew_title),
            checked = sub.autoRenew,
            note = stringResource(MR.strings.discover_auto_renew_footnote),
            onCheckedChange = { enabled ->
              if (enabled) {
                // Turning renewal on is consent to future debits; it is the one direction that asks first.
                if (!sub.autoRenew) pendingAutoRenew = true
              } else {
                engine.setAutoRenew(false, service)
                notifyChanged()
              }
            },
          )
          if (sub.autoRenew) {
            Spacer(Modifier.height(PopopxSpace.xs))
            PopopxDiscoverNote(
              stringResource(
                MR.strings.discover_next_renewal_format,
                popopxDiscoverDate(sub.expiresAtMs),
                amount ?: 0,
              )
            )
          }
        }
      }

      // The three commands, previewed; nothing here is tappable (PopopxDiscoverDetailMenuCard).
      PopopxCard {
        PopopxDiscoverCardTitle(stringResource(MR.strings.discover_menu))
        service.menuActions.forEach { action ->
          Row(
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
          ) {
            Icon(painterResource(MR.images.ic_arrow_outward), null, Modifier.size(11.dp), tint = PopopxBrand)
            Text(
              action.title,
              style = PopopxTypeScale.callout,
              color = MaterialTheme.colors.onBackground,
              modifier = Modifier.weight(1f)
            )
            Text(
              "${service.rawValue} · ${action.action}",
              style = PopopxTypeScale.metricSmall,
              color = PopopxLabelHint,
              maxLines = 1
            )
          }
        }
        Text(
          stringResource(MR.strings.discover_detail_menu_hint),
          style = PopopxTypeScale.caption,
          color = PopopxLabelHint,
          modifier = Modifier.padding(top = PopopxSpace.xxs)
        )
      }

      val historySub = subscription
      if (historySub != null) {
        PopopxCard {
          PopopxDiscoverCardTitle(stringResource(MR.strings.discover_detail_history_title))
          PopopxDiscoverFactRow(
            stringResource(MR.strings.discover_detail_cycles_label),
            popopxDiscoverCyclesPaid(historySub.cyclesPaid)
          )
          PopopxDiscoverFactRow(
            stringResource(MR.strings.discover_detail_entries_label),
            stringResource(MR.strings.discover_entries_format, remember(service, tick) { engine.resultsFor(service).size })
          )
          Text(
            stringResource(MR.strings.discover_detail_history_hint),
            style = PopopxTypeScale.caption,
            color = PopopxLabelHint,
            modifier = Modifier.padding(top = PopopxSpace.xxs)
          )
        }
      }

      // Actions (DiscoverServiceDetailSheet.swift:247-296).
      Spacer(Modifier.height(PopopxSpace.xs))
      when (val cost = service.cycleCost) {
        PopopxNodeCycleCost.UsageBased ->
          PopopxPrimaryButton(
            text = stringResource(MR.strings.discover_activate_metered),
            onClick = { showServiceRoom(service) },
            icon = MR.images.ic_desktop,
          )
        is PopopxNodeCycleCost.Credits -> {
          if (subscription == null) {
            PopopxPrimaryButton(
              text = stringResource(MR.strings.discover_activate_now_format, cost.amount),
              onClick = { showActivationConfirm = true },
              icon = MR.images.ic_check_circle,
            )
            if (balance < cost.amount) {
              Spacer(Modifier.height(PopopxSpace.xs))
              PopopxSecondaryButton(
                text = stringResource(MR.strings.discover_go_to_top_up),
                onClick = { showPopopxBadgePaywall() },
                icon = MR.images.ic_add,
              )
            }
          } else {
            PopopxPrimaryButton(
              text = stringResource(MR.strings.discover_detail_open_room),
              onClick = { showServiceRoom(service) },
              icon = MR.images.ic_arrow_outward,
            )
            Spacer(Modifier.height(PopopxSpace.xs))
            PopopxSecondaryButton(
              text = stringResource(MR.strings.discover_stop_service),
              onClick = { showStopConfirm = true },
              icon = MR.images.ic_pause_filled,
            )
          }
        }
      }
      Spacer(Modifier.height(PopopxSpace.l))
    }
  }

  if (showActivationConfirm && amount != null) {
    AlertDialog(
      onDismissRequest = { showActivationConfirm = false },
      title = { Text(stringResource(MR.strings.discover_activation_confirm_title), style = PopopxTypeScale.headline) },
      text = { Text(activationBody, style = PopopxTypeScale.callout) },
      confirmButton = {
        TextButton(onClick = {
          showActivationConfirm = false
          when (val result = engine.activate(service)) {
            is PopopxActivationResult.Charged -> {
              toast.show(activatedMessage, PopopxToastTone.Success)
              notifyChanged()
              showServiceRoom(service)
            }
            is PopopxActivationResult.AlreadyActive -> notifyChanged()
            is PopopxActivationResult.ActivationNotSupported -> toast.show(result.notice, PopopxToastTone.Warning)
            is PopopxActivationResult.ChargeRefused -> {
              // The only failure one tap can fix goes straight to the top-up page (iOS `report`).
              toast.show(result.notice, PopopxToastTone.Warning)
              showPopopxBadgePaywall()
            }
            is PopopxActivationResult.PersistenceFailed -> {
              toast.show(result.notice, PopopxToastTone.Warning)
              notifyChanged()
            }
          }
        }) { Text(stringResource(MR.strings.confirm_verb), color = PopopxBrand) }
      },
      dismissButton = {
        TextButton(onClick = { showActivationConfirm = false }) { Text(stringResource(MR.strings.cancel_verb)) }
      },
    )
  }

  if (pendingAutoRenew) {
    AlertDialog(
      onDismissRequest = { pendingAutoRenew = false },
      title = { Text(stringResource(MR.strings.discover_auto_renew_confirm_title), style = PopopxTypeScale.headline) },
      text = { Text(autoRenewConfirmBody, style = PopopxTypeScale.callout) },
      confirmButton = {
        TextButton(onClick = {
          pendingAutoRenew = false
          engine.setAutoRenew(true, service)
          notifyChanged()
        }) { Text(stringResource(MR.strings.confirm_verb), color = PopopxBrand) }
      },
      dismissButton = {
        TextButton(onClick = { pendingAutoRenew = false }) { Text(stringResource(MR.strings.cancel_verb)) }
      },
    )
  }

  if (showStopConfirm) {
    AlertDialog(
      onDismissRequest = { showStopConfirm = false },
      title = { Text(stringResource(MR.strings.discover_stop_confirm_title), style = PopopxTypeScale.headline) },
      text = { Text(stopBody, style = PopopxTypeScale.callout) },
      confirmButton = {
        TextButton(onClick = {
          showStopConfirm = false
          engine.stop(service)
          notifyChanged()
          toast.show(deactivatedMessage, PopopxToastTone.Success)
        }) { Text(stringResource(MR.strings.discover_stop_action), color = PopopxDangerFill) }
      },
      dismissButton = {
        TextButton(onClick = { showStopConfirm = false }) { Text(stringResource(MR.strings.discover_keep_action)) }
      },
    )
  }
}

@Composable
private fun PopopxDiscoverDetailHero(service: PopopxNodeServiceId, status: PopopxDiscoverServiceStatus) {
  Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
      PopopxDiscoverMonogram(service, 44.dp)
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(service.title, style = PopopxTypeScale.title2, color = MaterialTheme.colors.onBackground)
        Text(
          service.tagline,
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
        )
      }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
      PopopxDiscoverStatusBadge(status)
      Text(service.nodeDisplayName, style = PopopxTypeScale.metricSmall, color = PopopxLabelHint, maxLines = 1)
    }
    Text(
      stringResource(MR.strings.discover_detail_runs_on_node),
      style = PopopxTypeScale.caption,
      color = PopopxMeshInk
    )
  }
}

@Composable
private fun PopopxDiscoverCardTitle(text: String) {
  Text(
    text,
    style = PopopxTypeScale.headline,
    color = MaterialTheme.colors.onBackground,
    modifier = Modifier.padding(bottom = PopopxSpace.xs)
  )
}

@Composable
private fun PopopxDiscoverFactRow(label: String, value: String, emphasised: Boolean = false) {
  Row(
    Modifier.fillMaxWidth().padding(vertical = 2.dp),
    verticalAlignment = Alignment.Top
  ) {
    Text(
      label,
      style = PopopxTypeScale.subheadline,
      color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
      modifier = Modifier.weight(1f)
    )
    Spacer(Modifier.width(PopopxSpace.xs))
    Text(
      value,
      style = if (emphasised) PopopxTypeScale.callout.copy(fontWeight = FontWeight.SemiBold) else PopopxTypeScale.subheadline,
      color = if (emphasised) MaterialTheme.colors.onBackground else MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
      textAlign = TextAlign.End
    )
  }
}

@Composable
private fun PopopxDiscoverNote(text: String) {
  Row(
    Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(PopopxRadiusChip))
      .background(PopopxSurface.copy(alpha = 0.6f))
      .padding(PopopxSpace.xs),
    verticalAlignment = Alignment.Top,
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
  ) {
    Icon(painterResource(MR.images.ic_info), null, Modifier.size(11.dp), tint = PopopxLabelHint)
    Text(text, style = PopopxTypeScale.caption, color = PopopxLabelHint, modifier = Modifier.weight(1f))
  }
}

@Composable
private fun popopxDiscoverCyclesPaid(cycles: Int): String =
  if (cycles == 1) stringResource(MR.strings.discover_cycles_one) else stringResource(MR.strings.discover_cycles_other, cycles)

/**
 * `DiscoverServiceRoomView.swift` on Android tokens: the header card, the Mac's receipt cards
 * (or the empty card), and the pinned bottom menu bar. The engine has no listener surface, so a
 * short in-screen tick re-derives the transcript: a receipt lands through the signal router, not
 * through anything this module can observe.
 */
@Composable
private fun PopopxDiscoverServiceRoomPage(service: PopopxNodeServiceId) {
  val engine = PopopxSubscriptionEngine.shared
  val toast = LocalPopopxToast.current
  val scope = rememberCoroutineScope()
  var tick by remember { mutableStateOf(0) }
  LaunchedEffect(service) {
    while (true) {
      delay(2_000)
      tick++
    }
  }
  val status = remember(service, tick) { engine.statusFor(service) }
  val subscription = remember(service, tick) { engine.subscriptionFor(service) }
  val results = remember(service, tick) { engine.resultsFor(service) }
  val binding = remember(tick) { engine.binding }
  val contactId = remember(tick) { engine.nodeContactId }
  val canSend = contactId != null && status.isUsable
  var sendingId by remember { mutableStateOf<String?>(null) }
  val sentMessage = stringResource(MR.strings.discover_command_sent)
  val notDeliveredMessage = stringResource(MR.strings.discover_command_not_delivered)

  Column(Modifier.fillMaxSize()) {
    ColumnWithScrollBar(Modifier.weight(1f)) {
      AppBarTitle(service.title)
      Column(
        Modifier.padding(horizontal = PopopxSpace.gutter),
        verticalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
      ) {
        PopopxDiscoverRoomHeader(service, status, subscription?.expiresAtMs)
        if (results.isEmpty()) {
          PopopxDiscoverRoomEmpty(service, Modifier.padding(top = PopopxSpace.l))
        } else {
          results.forEach { card -> PopopxDiscoverResultCardRow(card) }
        }
        Spacer(Modifier.height(PopopxSpace.m))
      }
    }
    PopopxDiscoverRoomMenuBar(
      service = service,
      canSend = canSend,
      status = status,
      binding = binding,
      contactId = contactId,
      sendingId = sendingId,
      onSend = { action ->
        if (sendingId == null) {
          sendingId = action.id
          scope.launch {
            val delivered = withTimeoutOrNull(POPOPX_ASYNC_ACTION_TIMEOUT_MS) {
              engine.dispatch(action) { command, target ->
                PopopxSilentSignalingRouter.shared.sendNodeCommand(command, target)
              }
            } ?: false
            sendingId = null
            tick++
            toast.show(
              if (delivered) sentMessage else notDeliveredMessage,
              if (delivered) PopopxToastTone.Success else PopopxToastTone.Warning
            )
          }
        }
      },
      onPair = { showNodePairingSheet() },
      onTopUp = { showPopopxBadgePaywall() },
    )
  }
}

@Composable
private fun PopopxDiscoverRoomHeader(
  service: PopopxNodeServiceId,
  status: PopopxDiscoverServiceStatus,
  expiresAtMs: Long?,
) {
  val expiryLine = when (val cost = service.cycleCost) {
    is PopopxNodeCycleCost.Credits ->
      if (expiresAtMs == null || expiresAtMs <= 0) {
        stringResource(MR.strings.discover_status_not_activated)
      } else {
        val days = ((expiresAtMs - System.currentTimeMillis()) / 86_400_000L).coerceAtLeast(0L)
        stringResource(MR.strings.discover_room_days_left_format, days) +
          " · " +
          stringResource(MR.strings.discover_price_format, cost.amount)
      }
    PopopxNodeCycleCost.UsageBased -> stringResource(MR.strings.discover_status_pay_per_task)
  }
  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(PopopxRadiusCard),
    color = PopopxSurface,
    border = BorderStroke(PopopxSize.hairline, PopopxHairlineInner),
    elevation = if (isInDarkTheme()) 0.dp else PopopxElevation.card,
  ) {
    Row(
      Modifier.padding(PopopxSpace.s),
      verticalAlignment = Alignment.Top,
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)
    ) {
      PopopxDiscoverMonogram(service, 38.dp)
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
          service.tagline,
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
          PopopxDiscoverStatusBadge(status)
          Text(
            expiryLine,
            style = PopopxTypeScale.caption,
            color = PopopxLabelHint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
          )
        }
      }
    }
  }
}

@Composable
private fun PopopxDiscoverRoomEmpty(service: PopopxNodeServiceId, modifier: Modifier = Modifier) {
  PopopxCard(modifier) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)) {
      Icon(painterResource(MR.images.ic_bedtime_moon), null, Modifier.size(PopopxSize.iconM), tint = PopopxLabelHint)
      Text(
        stringResource(MR.strings.discover_room_empty_title),
        style = PopopxTypeScale.headline,
        color = MaterialTheme.colors.onBackground
      )
    }
    Text(
      stringResource(MR.strings.discover_room_empty_hint),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
      modifier = Modifier.padding(top = PopopxSpace.xxs)
    )
    service.highlights.forEach { highlight ->
      Row(
        Modifier.padding(top = PopopxSpace.xxs),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
      ) {
        Icon(painterResource(MR.images.ic_check_circle), null, Modifier.size(11.dp), tint = PopopxSuccessInk)
        Text(
          highlight,
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
          modifier = Modifier.weight(1f)
        )
      }
    }
  }
}

/** One answer from the Mac, rendered in the Mac's own vocabulary (PopopxNodeResultCardRow). */
@Composable
private fun PopopxDiscoverResultCardRow(card: PopopxNodeResultCard) {
  val succeeded = card.status == PopopxNodeResultStatus.SUCCEEDED
  PopopxCard {
    Row(
      verticalAlignment = Alignment.Top,
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
    ) {
      Icon(
        painterResource(if (succeeded) MR.images.ic_check_circle else MR.images.ic_warning),
        null,
        Modifier.size(13.dp),
        tint = if (succeeded) PopopxSuccessInk else PopopxDangerFill,
      )
      Text(
        card.headline,
        style = PopopxTypeScale.subheadline,
        color = MaterialTheme.colors.onBackground,
        modifier = Modifier.weight(1f)
      )
      Text(popopxDiscoverTimestamp(card.receivedAtMs), style = PopopxTypeScale.metricSmall, color = PopopxLabelHint, maxLines = 1)
    }
    if (card.detail.isNotEmpty()) {
      Text(
        card.detail,
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
        modifier = Modifier.padding(top = PopopxSpace.xxs)
      )
    }
    val duration = card.durationMilliseconds
    if (duration != null && duration > 0) {
      Row(
        Modifier.padding(top = PopopxSpace.xxs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
      ) {
        Icon(painterResource(MR.images.ic_timer), null, Modifier.size(9.dp), tint = PopopxLabelHint)
        Text(stringResource(MR.strings.discover_duration_ms_format, duration), style = PopopxTypeScale.metricSmall, color = PopopxLabelHint)
      }
    }
    Row(
      Modifier
        .padding(top = PopopxSpace.xs)
        .clip(RoundedCornerShape(PopopxRadiusChip))
        .background(PopopxMesh.copy(alpha = PopopxAlpha.wash))
        .padding(horizontal = 6.dp, vertical = 3.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
      Icon(painterResource(MR.images.ic_desktop), null, Modifier.size(9.dp), tint = PopopxMeshInk)
      Text(card.serviceId.nodeDisplayName, style = PopopxTypeScale.micro, color = PopopxMeshInk, maxLines = 1)
    }
  }
}

/**
 * The service's buttons at the bottom edge where a chat puts its input bar, plus the blocked bar
 * that names the one cause and offers its fix (PopopxDiscoverMenuBar / PopopxDiscoverBlockedBar).
 */
@Composable
private fun PopopxDiscoverRoomMenuBar(
  service: PopopxNodeServiceId,
  canSend: Boolean,
  status: PopopxDiscoverServiceStatus,
  binding: PopopxMacNodeBinding?,
  contactId: Long?,
  sendingId: String?,
  onSend: (PopopxNodeMenuAction) -> Unit,
  onPair: () -> Unit,
  onTopUp: () -> Unit,
) {
  Column(Modifier.fillMaxWidth().background(PopopxSurface)) {
    Box(Modifier.fillMaxWidth().height(PopopxSize.hairline).background(PopopxSeparator))
    if (!canSend) {
      PopopxDiscoverBlockedBar(status, binding, contactId, onPair, onTopUp)
    }
    Row(
      Modifier
        .fillMaxWidth()
        .horizontalScroll(rememberScrollState())
        .padding(horizontal = PopopxSpace.gutter, vertical = PopopxSpace.s),
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
      verticalAlignment = Alignment.CenterVertically
    ) {
      service.menuActions.forEach { action ->
        val busy = sendingId == action.id
        val enabled = canSend && sendingId == null
        Row(
          Modifier
            .clip(RoundedCornerShape(PopopxRadiusChip))
            .background(if (enabled) PopopxBrand.copy(alpha = PopopxAlpha.wash) else Color.Transparent)
            .border(PopopxSize.hairline, PopopxHairlineInner, RoundedCornerShape(PopopxRadiusChip))
            .clickable(enabled = enabled) { onSend(action) }
            .padding(horizontal = PopopxSpace.s)
            .height(34.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
          if (busy) {
            CircularProgressIndicator(Modifier.size(12.dp), color = PopopxBrand, strokeWidth = 1.5.dp)
          } else {
            Icon(
              painterResource(MR.images.ic_arrow_outward),
              null,
              Modifier.size(10.dp),
              tint = if (enabled) PopopxBrand else PopopxLabelHint
            )
          }
          Text(
            action.title,
            style = PopopxTypeScale.metric,
            color = if (enabled) PopopxBrand else PopopxLabelHint,
            maxLines = 1
          )
        }
      }
    }
  }
}

@Composable
private fun PopopxDiscoverBlockedBar(
  status: PopopxDiscoverServiceStatus,
  binding: PopopxMacNodeBinding?,
  contactId: Long?,
  onPair: () -> Unit,
  onTopUp: () -> Unit,
) {
  val needsCredits = status is PopopxDiscoverServiceStatus.AwaitingBalance
  val copy = when {
    binding == null -> stringResource(MR.strings.discover_room_needs_bonding)
    contactId == null -> stringResource(MR.strings.discover_room_needs_chat)
    needsCredits -> stringResource(MR.strings.discover_room_needs_credits)
    else -> stringResource(MR.strings.discover_room_needs_activation)
  }
  val actionTitle = stringResource(if (needsCredits) MR.strings.discover_go_to_top_up else MR.strings.discover_bond_action)
  Row(
    Modifier
      .fillMaxWidth()
      .clickable { if (needsCredits) onTopUp() else onPair() }
      .background(PopopxDangerFill.copy(alpha = 0.06f))
      .padding(horizontal = PopopxSpace.gutter, vertical = PopopxSpace.xs),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
  ) {
    Icon(painterResource(MR.images.ic_warning_filled), null, Modifier.size(12.dp), tint = PopopxDangerFill)
    Text(
      copy,
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
      modifier = Modifier.weight(1f),
      maxLines = 2
    )
    Text(actionTitle, style = PopopxTypeScale.metric, color = PopopxBrand, maxLines = 1)
  }
}

/** Today at HH:mm, otherwise the short date (PopopxDiscoverTimestamp): a console is read in order. */
private fun popopxDiscoverTimestamp(milliseconds: Long): String {
  val date = Date(milliseconds)
  val now = Calendar.getInstance()
  val then = Calendar.getInstance().apply { time = date }
  val sameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
    now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
  return SimpleDateFormat(if (sameDay) "HH:mm" else "MMM d", Locale.getDefault()).format(date)
}

private fun popopxDiscoverDate(milliseconds: Long): String =
  SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(Date(milliseconds))

@Composable
private fun SheetHeading(text: String) {
  Text(
    text,
    style = PopopxTypeScale.headline,
    color = MaterialTheme.colors.onBackground,
    modifier = Modifier.padding(top = PopopxSpace.m, bottom = PopopxSpace.xs)
  )
}

@Composable
private fun SheetDone(close: () -> Unit) {
  Text(
    stringResource(MR.strings.ok),
    style = PopopxTypeScale.callout,
    fontWeight = FontWeight.SemiBold,
    color = PopopxBrand,
    modifier = Modifier.clickable { close() }.padding(vertical = PopopxSpace.xs)
  )
}

/**
 * 「发现 → 频道」. Android only, like the whole service tier: the feed plays through ExoPlayer and the
 * encrypted shard source, neither of which exists on the desktop app. The row stays present even with an
 * empty catalog — that page's own empty state is where the user learns what a Channels catalog is, and a
 * row that appears only after content arrives can never be found on a fresh install.
 */
@Composable
private fun PopopxDiscoverChannelsRow() {
  if (!appPlatform.isAndroid) return
  PopopxCard(
    modifier = Modifier.padding(horizontal = PopopxSpace.gutter, vertical = PopopxSpace.xs),
    contentPadding = PaddingValues(0.dp),
  ) {
    Row(
      Modifier
        .fillMaxWidth()
        .clickable {
          ModalManager.fullscreen.showCustomModal { close -> PopopxChannelsFeedView(close) }
        }
        .padding(PopopxSpace.s),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)
    ) {
      Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
          .size(38.dp)
          .clip(RoundedCornerShape(PopopxRadiusControl))
          .background(PopopxBrand.copy(alpha = PopopxAlpha.wash))
      ) {
        Icon(painterResource(MR.images.ic_videocam_filled), null, Modifier.size(18.dp), tint = PopopxBrand)
      }
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          stringResource(MR.strings.cabin_channels_title),
          style = PopopxTypeScale.headline,
          color = MaterialTheme.colors.onBackground,
          maxLines = 1
        )
        Text(
          stringResource(MR.strings.channels_entry_subtitle),
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
          maxLines = 2
        )
      }
    }
  }
}

@Composable
private fun PopopxDiscoverAssistantRow() {
  // 「发现 → 我的私人助理」. Shown only where a copilot glue was installed, so the entry never leads to
  // a sheet that cannot answer: on a platform without calendar access the assistant does not exist, and
  // an absent row is honest where a dead one would not be.
  if (!PopopxEcoAssistantHost.available) return
  PopopxCard(
    modifier = Modifier.padding(horizontal = PopopxSpace.gutter, vertical = PopopxSpace.xs),
    contentPadding = PaddingValues(0.dp),
  ) {
    Row(
      Modifier
        .fillMaxWidth()
        .clickable { showPopopxEcoAssistantSheet() }
        .padding(PopopxSpace.s),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)
    ) {
      Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
          .size(38.dp)
          .clip(RoundedCornerShape(PopopxRadiusControl))
          .background(PopopxBrand.copy(alpha = PopopxAlpha.wash))
      ) {
        Text(
          stringResource(MR.strings.discover_private_assistant).take(1),
          style = PopopxTypeScale.headline,
          color = PopopxBrand
        )
      }
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          stringResource(MR.strings.discover_private_assistant),
          style = PopopxTypeScale.headline,
          color = MaterialTheme.colors.onBackground,
          maxLines = 1
        )
        Text(
          stringResource(MR.strings.copilot_local_only_note),
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
          maxLines = 2
        )
      }
    }
  }
}

/**
 * The iOS node banner rebuilt on Android tokens: a `radiusCard` card on the page, a `radiusControl`
 * icon chip tinted at 12%, an emphasis headline, a two-line caption and a trailing chevron in
 * `labelHint`. The tint is the whole status: `meshInk` once the node answered, brand while bonded
 * but unanswered, `labelHint` before any bonding — the same three states and the same strings as
 * `DiscoverCopy` on iOS.
 */
@Composable
private fun PopopxDiscoverNodeBanner(binding: PopopxMacNodeBinding?) {
  val connected = binding?.handshakeConfirmed == true && binding?.contactId != null
  val tint = when {
    connected -> PopopxMeshInk
    binding == null -> PopopxLabelHint
    else -> PopopxBrand
  }
  val label = binding?.let {
    it.deviceLabel.ifEmpty {
      it.contactDisplayName?.takeIf { name -> name.isNotEmpty() }
        ?: generalGetString(MR.strings.discover_node_heading)
    }
  }
  val headline = when {
    binding == null -> stringResource(MR.strings.discover_banner_no_node)
    connected -> String.format(generalGetString(MR.strings.discover_banner_connected_format), label)
    else -> label.orEmpty()
  }
  val subline = when {
    binding == null -> stringResource(MR.strings.discover_pairing_intro)
    binding.contactId == null -> stringResource(MR.strings.discover_banner_needs_chat)
    connected -> stringResource(MR.strings.discover_banner_ready)
    else -> stringResource(MR.strings.discover_banner_idle)
  }
  PopopxCard(
    modifier = Modifier
      .padding(horizontal = PopopxSpace.gutter)
      .padding(top = PopopxSpace.xxs),
    contentPadding = PaddingValues(0.dp),
  ) {
    Row(
      Modifier
        .fillMaxWidth()
        .clickable { showNodePairingSheet() }
        .padding(PopopxSpace.s),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
    ) {
      Box(
        Modifier
          .size(38.dp)
          .clip(RoundedCornerShape(PopopxRadiusControl))
          .background(tint.copy(alpha = PopopxAlpha.wash)),
        contentAlignment = Alignment.Center
      ) {
        Icon(painterResource(MR.images.ic_desktop), null, Modifier.size(22.dp), tint = tint)
      }
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          headline,
          style = PopopxTypeScale.headline,
          color = MaterialTheme.colors.onBackground,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis
        )
        Text(
          subline,
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
          maxLines = 2,
          overflow = TextOverflow.Ellipsis
        )
      }
      Spacer(Modifier.width(PopopxSpace.xxs))
      AutoMirroredIcon(painterResource(MR.images.ic_chevron_right), null, Modifier.size(PopopxSize.iconXs), tint = PopopxLabelHint)
    }
  }
}

private fun showNodePairingSheet() {
  ModalManager.start.showModalCloseable(cardScreen = true) { close ->
    PopopxNodePairingSheet(close)
  }
}

/**
 * 「发现 → 如何安装并使用 Mac Node」(`PopopxDiscoverGuideEntry` in `PopopxDiscoverView.swift`): with no
 * node bonded it is a prominent brand-washed card — the pairing sheet assumes a signed credential
 * already exists, and this card teaches the three steps that produce one. With a node bonded it
 * collapses to the compact "Usage guide" shortcut, because a five-line installation card under a
 * working banner is noise. The word inside the card carries every sentence; the card is a button
 * for the same reason the node banner is one. Desktop keeps the screen it always had.
 */
@Composable
private fun PopopxDiscoverGuideRow(binding: PopopxMacNodeBinding?) {
  if (!appPlatform.isAndroid) return
  if (binding == null) {
    PopopxCard(
      modifier = Modifier
        .padding(horizontal = PopopxSpace.gutter)
        .padding(top = PopopxSpace.xxs),
      color = PopopxBrand.copy(alpha = 0.10f),
      border = BorderStroke(PopopxSize.hairline, PopopxBrand.copy(alpha = 0.28f)),
      contentPadding = PaddingValues(0.dp),
    ) {
      Row(
        Modifier
          .fillMaxWidth()
          .clickable { showNodeGuideSheet() }
          .padding(PopopxSpace.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)
      ) {
        Box(
          Modifier
            .size(38.dp)
            .clip(RoundedCornerShape(PopopxRadiusControl))
            .background(PopopxBrand.copy(alpha = PopopxAlpha.washStrong)),
          contentAlignment = Alignment.Center
        ) {
          Icon(painterResource(MR.images.ic_checklist), null, Modifier.size(22.dp), tint = PopopxBrand)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(
            stringResource(MR.strings.discover_guide_card_title),
            style = PopopxTypeScale.headline,
            color = MaterialTheme.colors.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
          )
          Text(
            stringResource(MR.strings.discover_guide_card_subtitle),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
          )
        }
        Spacer(Modifier.width(PopopxSpace.xxs))
        AutoMirroredIcon(painterResource(MR.images.ic_chevron_right), null, Modifier.size(PopopxSize.iconXs), tint = PopopxLabelHint)
      }
    }
  } else {
    Row(Modifier.fillMaxWidth().padding(horizontal = PopopxSpace.gutter, vertical = PopopxSpace.xxs)) {
      PopopxPressable(onClick = { showNodeGuideSheet() }) {
        Row(
          Modifier
            .heightIn(min = PopopxSize.control)
            .background(PopopxBrand.copy(alpha = 0.12f), RoundedCornerShape(PopopxRadiusControl))
            .border(PopopxSize.hairline, PopopxHairlineStrong, RoundedCornerShape(PopopxRadiusControl))
            .padding(horizontal = PopopxSpace.s),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Icon(painterResource(MR.images.ic_checklist), null, Modifier.size(PopopxSize.iconM), tint = PopopxBrand)
          Text(
            stringResource(MR.strings.discover_guide_chip),
            style = PopopxTypeScale.subheadline,
            color = PopopxBrand,
            maxLines = 1
          )
        }
      }
    }
  }
}

private fun showNodeGuideSheet() {
  ModalManager.start.showModalCloseable(cardScreen = true) { close ->
    PopopxNodeGuideSheet(close)
  }
}

/** The address the guide's copy button carries across; the desktop half of the guide lives there. */
private const val DISCOVER_GUIDE_SITE_LINK = "https://popopx.chat"

/**
 * The three steps that end with a bonded Mac, in the order the machines require them: the Mac must
 * exist before it can mint a credential, and the credential must exist before a phone can scan it.
 * 「立即配对」 hands over to `PopopxNodePairingSheet` — the one screen that owns the scanner and the
 * bond store. `close()` followed immediately by the next sheet is the modal manager's documented
 * supported sequence (`showCustomModal` flushes the close queue first).
 */
@Composable
private fun PopopxNodeGuideSheet(close: () -> Unit) {
  val clipboard = LocalClipboardManager.current
  var copied by remember { mutableStateOf(false) }
  ColumnWithScrollBar {
    AppBarTitle(stringResource(MR.strings.discover_guide_title))
    Column(Modifier.padding(horizontal = PopopxSpace.gutter)) {
      PopopxCard {
        Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.m)) {
          GuideStepRow(
            stringResource(MR.strings.discover_guide_step_install_title),
            stringResource(MR.strings.discover_guide_step_install_detail),
            "1"
          )
          GuideStepRow(
            stringResource(MR.strings.discover_guide_step_credential_title),
            stringResource(MR.strings.discover_guide_step_credential_detail),
            "2"
          )
          GuideStepRow(
            stringResource(MR.strings.discover_guide_step_scan_title),
            stringResource(MR.strings.discover_guide_step_scan_detail),
            "3"
          )
        }
      }
      Spacer(Modifier.height(PopopxSpace.m))
      PopopxSecondaryButton(
        text = stringResource(if (copied) MR.strings.copied else MR.strings.discover_guide_copy_link),
        onClick = {
          clipboard.setText(AnnotatedString(DISCOVER_GUIDE_SITE_LINK))
          copied = true
        },
        icon = MR.images.ic_content_copy,
      )
      Spacer(Modifier.height(PopopxSpace.xs))
      PopopxPrimaryButton(
        text = stringResource(MR.strings.discover_guide_pair_now),
        onClick = {
          close()
          showNodePairingSheet()
        },
        icon = MR.images.ic_qr_code_scanner,
      )
      Spacer(Modifier.height(PopopxSpace.m))
      SheetDone(close)
    }
  }
}

@Composable
private fun GuideStepRow(title: String, detail: String, number: String) {
  Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s), verticalAlignment = Alignment.Top) {
    Box(
      Modifier
        .size(22.dp)
        .background(PopopxBrand, CircleShape),
      contentAlignment = Alignment.Center
    ) {
      Text(number, style = PopopxTypeScale.caption, color = PopopxOnBrand)
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(title, style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground)
      Text(
        detail,
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
      )
    }
  }
}

@Composable
private fun PopopxNodePairingSheet(close: () -> Unit) {
  val engine = PopopxSubscriptionEngine.shared
  val toast = LocalPopopxToast.current
  val code = rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }
  // The engine's own paste gate: trim, empty means ignore, and every failure collapses into ONE
  // sentence, so this screen structurally cannot tell "not a code" from "forged code".
  val verdict = remember(code.value.text) { engine.acceptPastedCode(code.value.text) }
  var bondedTo: String? by remember { mutableStateOf(null) }
  // iOS's shape (MacNodePairingSheet.swift:126-149): Scan is the primary action, paste is revealed
  // behind its own button. The field also appears by itself once a scan or paste put a string in
  // `code`, so the result being verified is never invisible.
  var scanning by remember { mutableStateOf(false) }
  var pasteFieldShown by remember { mutableStateOf(false) }
  val scannerEnabled = remember { mutableStateOf(true) }

  ColumnWithScrollBar {
    AppBarTitle(stringResource(if (scanning) MR.strings.discover_pairing_scan else MR.strings.discover_pairing_title))
    Column(Modifier.padding(horizontal = PopopxSpace.gutter)) {
      if (scanning) {
        // The shared camera from the connect screen. Recognition hands the string to the same
        // `acceptPastedCode` verdict below — a scan grants no shortcut into the pairing state.
        QRCodeScanner(scannerEnabled) { text ->
          code.value = TextFieldValue(text.trim())
          scanning = false
          true
        }
      } else {
        Text(
          stringResource(MR.strings.discover_pairing_intro),
          style = PopopxTypeScale.callout,
          color = MaterialTheme.colors.onBackground
        )
        Spacer(Modifier.height(PopopxSpace.xs))
        PopopxCardActionButton(
          stringResource(MR.strings.discover_pairing_scan),
          painterResource(MR.images.ic_qr_code_scanner),
          primary = true,
          Modifier.fillMaxWidth()
        ) {
          scannerEnabled.value = true
          scanning = true
        }
        Spacer(Modifier.height(PopopxSpace.xs))
        PopopxCardActionButton(
          stringResource(MR.strings.discover_pairing_paste),
          painterResource(MR.images.ic_content_paste),
          primary = false,
          Modifier.fillMaxWidth()
        ) { pasteFieldShown = true }
        if (pasteFieldShown || code.value.text.isNotEmpty()) {
          Spacer(Modifier.height(PopopxSpace.xs))
          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(PopopxRadiusControl),
            color = PopopxFieldSurface,
            border = BorderStroke(PopopxSize.hairline, PopopxHairlineStrong),
          ) {
            DefaultBasicTextField(
              modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PopopxSpace.s, vertical = PopopxSpace.xs),
              state = code,
              textStyle = PopopxTypeScale.code,
              placeholder = {
                Text(
                  stringResource(MR.strings.discover_paste_placeholder),
                  style = PopopxTypeScale.body,
                  color = PopopxLabelHint
                )
              },
              keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
              onValueChange = { code.value = it },
            )
          }
        }
        when (val result = verdict) {
          is PopopxPairingAccept.Pending -> {
            // The one-time pairing confirmation is a card of its own: node identity, the confirmation
            // window, the typed code and the bond action read as one decision surface.
            PopopxGlassCard(Modifier.fillMaxWidth().padding(top = PopopxSpace.s)) {
              Column(Modifier.padding(16.dp)) {
            var enteredCode by remember(result.offer.code) { mutableStateOf("") }
            val expectedCode = result.offer.confirmCode
            val codeSatisfied = expectedCode == null || enteredCode == expectedCode
            Text(
              result.offer.nodeId,
              style = PopopxTypeScale.code,
              color = MaterialTheme.colors.onBackground,
              modifier = Modifier.padding(top = PopopxSpace.xs)
            )
            Text(
              stringResource(MR.strings.discover_pairing_window),
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
            )
            if (expectedCode != null) {
              Text(
                stringResource(MR.strings.discover_pairing_code_hint),
                style = PopopxTypeScale.caption,
                color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
                modifier = Modifier.padding(top = PopopxSpace.xs)
              )
              PopopxOtpCodeField(
                code = enteredCode,
                onCodeChange = { enteredCode = it },
                label = stringResource(MR.strings.discover_pairing_code_label),
                modifier = Modifier.padding(top = PopopxSpace.xs)
              )
            }
            Text(
              stringResource(MR.strings.discover_bond_action),
              style = PopopxTypeScale.callout,
              fontWeight = FontWeight.SemiBold,
              color = if (codeSatisfied) PopopxBrand else PopopxLabelHint,
              modifier = Modifier
                .clickable(enabled = codeSatisfied) {
                  val bonded = engine.bond(result.offer)
                  bondedTo = if (bonded) result.offer.nodeId else null
                  toast.show(
                    if (bonded) {
                      generalGetString(MR.strings.discover_bonded_format).format(result.offer.nodeId)
                    } else {
                      generalGetString(MR.strings.discover_pairing_failed)
                    },
                    tone = if (bonded) PopopxToastTone.Success else PopopxToastTone.Warning
                  )
                }
                .padding(top = PopopxSpace.xs, bottom = PopopxSpace.xs)
            )
              }
            }
          }
          is PopopxPairingAccept.Rejected -> Text(
            PopopxDiscoverCopy.GENERIC_PAIRING_NOTICE,
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.error,
            modifier = Modifier.padding(top = PopopxSpace.xs)
          )
          else -> {}
        }
        bondedTo?.let { nodeId ->
          Text(
            stringResource(MR.strings.discover_bonded_format).format(nodeId),
            style = PopopxTypeScale.subheadline,
            color = PopopxBrand
          )
        }
        // Ruling ③: the bond is half of it. `PopopxSubscriptionEngine` can store a node and still have
        // `contactId = null`, which makes every protocol that ANSWERS the node — the feed's TOFU gate, the
        // upgrade card's two buttons — refuse quietly forever. iOS asks "which conversation is this Mac?"
        // (MacNodePairingSheet.swift:401-413); this asks the same question in the same sheet.
        engine.binding?.let { binding ->
          PopopxNodeContactPicker(binding)
          Spacer(Modifier.height(PopopxSpace.s))
          var unbindArmed by remember { mutableStateOf(false) }
          if (unbindArmed) {
            Text(
              stringResource(MR.strings.discover_unbind_note),
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
            )
            Spacer(Modifier.height(PopopxSpace.xs))
            PopopxSlideToConfirm(
              title = stringResource(MR.strings.discover_unbind_slide),
              confirmedTitle = stringResource(MR.strings.discover_unbind_release),
              onConfirm = {
                engine.unbind()
                unbindArmed = false
                close()
              },
              tint = PopopxDangerFill,
              ink = PopopxOnDanger
            )
            Text(
              stringResource(MR.strings.cancel_verb),
              style = PopopxTypeScale.callout,
              color = PopopxBrand,
              modifier = Modifier
                .clickable { unbindArmed = false }
                .padding(top = PopopxSpace.xs, bottom = PopopxSpace.xs)
            )
          } else {
            Text(
              stringResource(MR.strings.discover_unbind_action),
              style = PopopxTypeScale.callout,
              fontWeight = FontWeight.SemiBold,
              color = MaterialTheme.colors.error,
              modifier = Modifier
                .clickable { unbindArmed = true }
                .padding(top = PopopxSpace.xs, bottom = PopopxSpace.xs)
            )
          }
        }
      }
      Spacer(Modifier.height(PopopxSpace.m))
      SheetDone(close)
    }
  }
}

/**
 * The second half of bonding: naming the conversation the Mac answers on.
 *
 * The list is the app's own contact chats, unfiltered by name — iOS does the same and states the reason
 * (MacNodePairingSheet.swift:405-413): the chat is whatever the user called the machine, and a search box
 * here would imply the app knows which one it is. Nothing may guess either; a wrong guess sends control
 * signals into a person's private thread, which is why [PopopxSubscriptionEngine.attach] is only ever
 * reached from this tap.
 */
@Composable
private fun PopopxNodeContactPicker(binding: PopopxMacNodeBinding) {
  val engine = PopopxSubscriptionEngine.shared
  val scope = rememberCoroutineScope()
  // Read live off the engine instead of using the `binding` argument: `attach` writes through to the store, and
  // a copy taken when this sheet was composed would keep showing the OLD conversation as the chosen one after
  // the user picks another. Only the probe line needs local state, because it is this tap's outcome.
  val attachedId = engine.nodeContactId
  var probe by remember(binding.nodeId) {
    mutableStateOf(if (binding.handshakeConfirmed) NodeProbeState.CONFIRMED else NodeProbeState.IDLE)
  }

  SheetHeading(stringResource(MR.strings.discover_node_chat_picker_title))
  Text(
    stringResource(MR.strings.discover_node_chat_picker_hint),
    style = PopopxTypeScale.caption,
    color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
  )
  when (probe) {
    NodeProbeState.IDLE -> {}
    NodeProbeState.SENDING -> Text(
      stringResource(MR.strings.discover_node_probe_sending),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
      modifier = Modifier.padding(top = PopopxSpace.xxs)
    )
    NodeProbeState.CONFIRMED -> Text(
      stringResource(MR.strings.discover_node_probe_confirmed),
      style = PopopxTypeScale.caption,
      color = PopopxBrand,
      modifier = Modifier.padding(top = PopopxSpace.xxs)
    )
    NodeProbeState.FAILED -> Text(
      stringResource(MR.strings.discover_node_probe_failed),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.error,
      modifier = Modifier.padding(top = PopopxSpace.xxs)
    )
  }

  val contacts = popopxNodePickableContacts()
  if (contacts.isEmpty()) {
    Text(
      stringResource(MR.strings.discover_node_chat_picker_none),
      style = PopopxTypeScale.subheadline,
      color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
      modifier = Modifier.padding(top = PopopxSpace.xs)
    )
  }
  if (contacts.isNotEmpty()) {
    PopopxCard(contentPadding = PaddingValues(vertical = PopopxSpace.xxs)) {
      contacts.forEachIndexed { index, contact ->
        if (index > 0) PopopxDivider()
        SectionItemView(
          {
            if (probe == NodeProbeState.SENDING) return@SectionItemView
            engine.attach(contact.contactId, contact.displayName)
            probe = NodeProbeState.SENDING
            // The probe IS the handshake: `sendPairingProbe` emits the same `edge_compute_mesh::status` pairing
            // line the engine's `sendHandshake` documents, and only a delivered one may confirm the binding —
            // otherwise the sheet would carry a confirmation the node never saw.
            scope.launch {
              val delivered = withTimeoutOrNull(POPOPX_ASYNC_ACTION_TIMEOUT_MS) {
                PopopxSilentSignalingRouter.shared.sendPairingProbe(contact.contactId)
              }
              if (delivered == true) engine.confirmHandshake()
              // A timed-out probe has no verdict: back to idle so the pick can be retried,
              // instead of leaving the sheet stuck on "sending".
              probe = when (delivered) {
                true -> NodeProbeState.CONFIRMED
                false -> NodeProbeState.FAILED
                null -> NodeProbeState.IDLE
              }
            }
          },
          padding = PaddingValues(horizontal = PopopxSpace.s, vertical = PopopxSpace.xs)
        ) {
          Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
              contact.displayName,
              style = PopopxTypeScale.headline,
              color = MaterialTheme.colors.onBackground,
              maxLines = 1
            )
            Text(
              stringResource(MR.strings.discover_node_chat_picker_confirm),
              style = PopopxTypeScale.caption,
              color = PopopxBrand
            )
          }
          if (contact.contactId == attachedId) {
            Text(
              stringResource(MR.strings.discover_node_chat_picker_selected),
              style = PopopxTypeScale.caption,
              color = PopopxBrand
            )
          }
        }
      }
    }
  }
}

private enum class NodeProbeState { IDLE, SENDING, CONFIRMED, FAILED }

private class PopopxNodePickableContact(val contactId: Long, val displayName: String)

/**
 * iOS's `contacts` (MacNodePairingSheet.swift:405-413): direct chats whose contact is still active and whose
 * chat has not been deleted, because a command sent into a deleted chat goes nowhere, which is the whole
 * point of attaching.
 */
private fun popopxNodePickableContacts(): List<PopopxNodePickableContact> =
  chatModel.chats.value.mapNotNull { chat ->
    val info = chat.chatInfo
    if (popopxHiddenChat(chat)) return@mapNotNull null
    if (info !is ChatInfo.Direct || !info.contact.active || info.chatDeleted) return@mapNotNull null
    PopopxNodePickableContact(info.apiId, info.displayName)
  }

/**
 * 「发现 → 来自你的 Mac」 — the signed content a bonded Mac published, already decoded and verified by
 * `PopopxNodeFeedWire` before it was stored.
 *
 * It is not a shelf: a shelf is a service credits are spent to run, and these rows are the user's own
 * machine's content. Among the tiles they would read as something that bills.
 *
 * The rows show the envelope's bytes. Each item's seven fields are covered by a digest and a signature, so
 * rewriting or trimming one here would put on screen something no key attests to; only the header's own
 * timestamp is reformatted, and that is display, not content.
 *
 * Like `binding` above, this reads the engine directly instead of observing it, so a feed that arrives while
 * the tab is open shows on the tab's next recomposition.
 */
@Composable
private fun PopopxNodeFeedSection(snapshot: PopopxNodeFeedSnapshot?) {
  val items = snapshot?.items.orEmpty()
  val keyChanged = snapshot?.keyChangedAtMs != null
  if (items.isEmpty() && !keyChanged) return
  val uriHandler = LocalUriHandler.current

  Column(Modifier.fillMaxWidth().padding(horizontal = PopopxSpace.gutter)) {
    Row(
      Modifier.fillMaxWidth().padding(top = PopopxSpace.m, bottom = PopopxSpace.xs),
      verticalAlignment = Alignment.CenterVertically
    ) {
      Text(
        stringResource(MR.strings.discover_node_feed_title),
        style = PopopxTypeScale.headline,
        color = MaterialTheme.colors.onBackground,
        modifier = Modifier.weight(1f)
      )
      val generatedAt = snapshot?.generatedAt.orEmpty().substringBefore('T')
      if (generatedAt.isNotEmpty()) {
        Text(
          stringResource(MR.strings.discover_node_feed_updated).format(generatedAt),
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
        )
      }
    }
    if (keyChanged) {
      // The one refusal that is not silent: content that stopped updating looks exactly like content that
      // did not change, so the panel says the key no longer matches rather than holding a stale list.
      Text(
        stringResource(MR.strings.discover_node_feed_key_changed),
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.error,
        modifier = Modifier.padding(bottom = PopopxSpace.xs)
      )
    }
    items.forEach { item -> PopopxNodeFeedRow(item, uriHandler) }
    Text(
      stringResource(MR.strings.discover_node_feed_footer),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
      modifier = Modifier.padding(top = PopopxSpace.xs, bottom = PopopxSpace.m)
    )
  }
}

@Composable
private fun PopopxNodeFeedRow(item: PopopxNodeFeedItem, uriHandler: UriHandler) {
  // Only a web address becomes a tap target. The producer allows a local path in this same field
  // (`PopopxNodeFeedItem.link`), and turning that into a tap would have this app open a file the user never
  // saw, so anything else renders as text.
  val target = popopxNodeFeedTarget(item.link)
  Surface(
    modifier = Modifier
      .fillMaxWidth()
      .padding(bottom = PopopxSpace.xs),
    shape = RoundedCornerShape(PopopxRadiusControl),
    color = PopopxSurface,
    border = BorderStroke(PopopxSize.hairline, PopopxHairlineStrong),
  ) {
    Column(
      Modifier
        .fillMaxWidth()
        .let { if (target != null) it.clickable { uriHandler.openUri(target) } else it }
        .padding(horizontal = PopopxSpace.s, vertical = PopopxSpace.xs),
      verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
      Text(item.title, style = PopopxTypeScale.callout, color = MaterialTheme.colors.onBackground)
      if (item.summary.isNotEmpty()) {
        Text(
          item.summary,
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
          maxLines = 3
        )
      }
      Text(
        listOf(item.sourceLabel.ifEmpty { item.source }, item.timestamp)
          .filter { it.isNotEmpty() }
          .joinToString(" · "),
        style = PopopxTypeScale.metricSmall,
        color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
        maxLines = 1
      )
    }
  }
}

private fun popopxNodeFeedTarget(link: String): String? {
  val scheme = link.substringBefore("://", "").lowercase()
  return if (scheme == "http" || scheme == "https") link else null
}

// MARK: - Official shelf

/** Row ids of the two shelf entries that start a connection flow (tools opens a local sheet). */
private const val SHELF_ROW_GUIDE = 0
private const val SHELF_ROW_CHANNEL = 2

/**
 * `PopopxDiscoverOfficialShelf` (PopopxDiscoverView.swift:629-708): three official entries pinned above
 * the node feed, each with the 「Official · Zero retention」 micro-badge in its header. Every row reaches
 * a real destination — the guide is the same POPOPX support contact Settings uses, the tools row is the
 * local-only sheet, and the channel is the signed official configuration channel. When the encrypted
 * service is still starting the shelf stays visible and says so, instead of failing silently.
 */
@Composable
private fun PopopxDiscoverOfficialShelf() {
  val serviceReady = chatModel.chatRunning.value == true
  // One connection flow at a time from this shelf: the guard takes its lock synchronously at the tap,
  // so taps while the planner's dialogs are open are dropped instead of stacking a second flow. The
  // row that took the lock shows the wait in place of its chevron; the lock releases when the flow
  // reports done, or by the guard's ceiling if it never does.
  val connectGuard = rememberAsyncActionGuard()
  var connectingRow by remember { mutableStateOf<Int?>(null) }
  fun connectFromRow(row: Int, link: String) {
    connectGuard.launch {
      connectingRow = row
      try {
        connectIfOpenedViaUri(null, link, chatModel)?.await()
      } finally {
        connectingRow = null
      }
    }
  }
  Column(
    Modifier.fillMaxWidth().padding(top = PopopxSpace.s),
    verticalArrangement = Arrangement.spacedBy(PopopxSpace.s),
  ) {
    Row(
      Modifier.padding(horizontal = PopopxSpace.gutter),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        stringResource(MR.strings.discover_official_shelf_title),
        style = PopopxTypeScale.headline,
        color = MaterialTheme.colors.onBackground,
      )
      Spacer(Modifier.width(PopopxSpace.xs))
      Text(
        stringResource(MR.strings.discover_official_badge),
        style = PopopxTypeScale.micro,
        color = PopopxBrand,
        modifier = Modifier
          .clip(RoundedCornerShape(PopopxSpace.l))
          .background(PopopxBrand.copy(alpha = 0.12f))
          .padding(horizontal = PopopxSpace.xs, vertical = 2.dp),
      )
    }
    PopopxOfficialShelfRow(
      MR.images.ic_forum,
      stringResource(MR.strings.discover_official_guide_title),
      stringResource(MR.strings.discover_official_guide_detail),
      busy = connectGuard.isRunning && connectingRow == SHELF_ROW_GUIDE,
    ) { connectFromRow(SHELF_ROW_GUIDE, popopxTeamUri) }
    PopopxOfficialShelfRow(
      MR.images.ic_checklist,
      stringResource(MR.strings.discover_official_tools_title),
      stringResource(MR.strings.discover_official_tools_detail),
    ) { showPopopxPrivateToolsSheet() }
    PopopxOfficialShelfRow(
      MR.images.ic_wifi_tethering,
      stringResource(MR.strings.discover_official_channel_title),
      stringResource(MR.strings.discover_official_channel_detail),
      busy = connectGuard.isRunning && connectingRow == SHELF_ROW_CHANNEL,
    ) { connectFromRow(SHELF_ROW_CHANNEL, PopopxOfficialConfigLinks.CHANNEL_URI) }
    if (!serviceReady) {
      Text(
        stringResource(MR.strings.discover_official_not_ready),
        style = PopopxTypeScale.micro,
        color = PopopxLabelHint,
        modifier = Modifier.padding(horizontal = PopopxSpace.gutter),
      )
    }
  }
}

@Composable
private fun PopopxOfficialShelfRow(
  icon: ImageResource,
  title: String,
  detail: String,
  busy: Boolean = false,
  onClick: () -> Unit,
) {
  PopopxCard(
    modifier = Modifier.padding(horizontal = PopopxSpace.gutter),
    contentPadding = PaddingValues(PopopxSpace.s),
  ) {
    Row(
      Modifier.fillMaxWidth().clickable(enabled = !busy, onClick = onClick),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Box(
        Modifier
          .size(38.dp)
          .clip(RoundedCornerShape(PopopxRadiusControl))
          .background(PopopxBrand.copy(alpha = 0.12f)),
        contentAlignment = Alignment.Center,
      ) {
        Icon(painterResource(icon), null, Modifier.size(PopopxSize.iconL), tint = PopopxBrand)
      }
      Spacer(Modifier.width(PopopxSpace.s))
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground)
        Text(
          if (busy) stringResource(MR.strings.in_progress) else detail,
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.secondary,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis
        )
      }
      Spacer(Modifier.width(PopopxSpace.xs))
      if (busy) {
        CircularProgressIndicator(
          Modifier.size(PopopxSize.iconS),
          color = PopopxBrand,
          strokeWidth = 2.dp,
        )
      } else {
        AutoMirroredIcon(
          painterResource(MR.images.ic_chevron_right),
          null,
          Modifier.size(PopopxSize.iconS),
          tint = PopopxLabelHint,
        )
      }
    }
  }
}
