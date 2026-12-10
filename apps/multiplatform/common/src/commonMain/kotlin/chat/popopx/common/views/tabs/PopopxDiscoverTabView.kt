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
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import chat.popopx.common.cfgsec.PopopxOfficialConfigLinks
import chat.popopx.common.copilot.PopopxEcoAssistantHost
import chat.popopx.common.copilot.showPopopxEcoAssistantSheet
import chat.popopx.common.localai.PopopxLocalAiPortal
import chat.popopx.common.localai.PopopxLocalAiTier
import chat.popopx.common.discover.PopopxDiscoverCatalog
import chat.popopx.common.discover.PopopxDiscoverFilter
import chat.popopx.common.discover.PopopxDiscoverSection
import chat.popopx.common.discover.PopopxDiscoverServiceStatus
import chat.popopx.common.discover.PopopxMacNodeBinding
import chat.popopx.common.discover.PopopxNodeConsole
import chat.popopx.common.discover.PopopxNodeFeedItem
import chat.popopx.common.discover.PopopxNodeFeedSnapshot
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
import chat.popopx.common.ui.components.PopopxToastTone
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxDangerFill
import chat.popopx.common.ui.theme.PopopxElevation
import chat.popopx.common.ui.theme.PopopxFieldSurface
import chat.popopx.common.ui.theme.PopopxHairlineStrong
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxMeshInk
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxOnDanger
import chat.popopx.common.ui.theme.PopopxRadiusCard
import chat.popopx.common.ui.theme.PopopxRadiusChip
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.ui.theme.isInDarkTheme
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// The Discover tab: the local edge-service shelf. Ported from
// apps/ios/Shared/Features/Discover/PopopxDiscoverView.swift and DiscoverServiceDetailSheet.swift,
// and it deliberately contains no new protocol logic — every name, price and command token on this
// screen comes out of PopopxDiscoverCatalog, so the plaza cannot say something the wire layer does
// not.
//
// What is NOT here yet, and is therefore visibly absent rather than faked:
// - the live per-service cycle state (running / expiring / waiting for credits). The catalogue is
//   static; that state belongs to PopopxSubscriptionEngine, whose wallet seam is commerce's lane.
// - the per-action send. iOS's detail sheet shows the three commands as readable text, not as
//   buttons (DiscoverServiceDetailSheet.swift:418-445: "Nothing is sent from this preview"), so
//   this sheet renders the same preview and offers no control that would do nothing.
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

  LazyColumn(Modifier.fillMaxSize().statusBarsPadding()) {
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

    // Tier 2 · official and followed services. "Followed" is exactly the subscription records:
    // activation is the catalogue's only persistent relationship.
    item(key = "tier2.header") {
      PopopxDiscoverTierHeader("02", stringResource(MR.strings.discover_tier_official_title))
    }
    item(key = "tier2.official") { PopopxDiscoverOfficialShelf() }
    item(key = "tier2.followed") { PopopxDiscoverFollowedSection { service -> showServiceDetail(service) } }

    // Tier 3 · new services and tools. The assistant runs on this phone and is not a paid shelf;
    // the search and the category chips belong to the directory below them.
    item(key = "tier3.header") {
      PopopxDiscoverTierHeader("03", stringResource(MR.strings.discover_tier_directory_title))
    }
    item(key = "tier3.localai") { PopopxDiscoverLocalAiRow() }
    item(key = "tier3.assistant") { PopopxDiscoverAssistantRow() }
    item(key = "tier3.search") {
      PopopxDiscoverSearchField(searchState) { directory.searchText = it }
    }
    item(key = "tier3.filters") {
      PopopxDiscoverFilterChips(directory.filter) { index -> directory.filterIndex = index }
    }
    items(shelves, key = { it.id }) { shelf ->
      PopopxDiscoverDirectoryShelf(shelf.section, shelf.services)
    }
    item(key = "tier3.footer") { Spacer(Modifier.height(PopopxSpace.m)) }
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
private fun PopopxDiscoverFilterChips(selected: PopopxDiscoverFilter, onSelect: (Int) -> Unit) {
  Row(
    Modifier
      .fillMaxWidth()
      .horizontalScroll(rememberScrollState())
      .padding(horizontal = PopopxSpace.gutter, vertical = PopopxSpace.xxs),
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
  ) {
    PopopxDiscoverFilter.entries.forEach { filter ->
      PopopxChip(
        text = stringResource(popopxDiscoverFilterLabel(filter)),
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
    Text(index, style = PopopxTypeScale.metric, color = PopopxBrand)
    Text(
      title,
      style = PopopxTypeScale.headline,
      color = MaterialTheme.colors.onBackground,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis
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
private fun PopopxDiscoverFollowedSection(onOpen: (PopopxNodeServiceId) -> Unit) {
  val engine = PopopxSubscriptionEngine.shared
  val followed = PopopxNodeServiceId.entries.filter {
    engine.statusFor(it) !is PopopxDiscoverServiceStatus.NotActivated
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
        PopopxDiscoverFollowedRow(service, engine.statusFor(service), onOpen)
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
          stringResource(popopxServiceTitle(service)),
          style = PopopxTypeScale.headline,
          color = MaterialTheme.colors.onBackground,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis
        )
        Text(stringResource(popopxStatusLabel(status)), style = PopopxTypeScale.caption, color = PopopxLabelHint, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
private fun PopopxDiscoverDirectoryShelf(section: PopopxDiscoverSection, services: List<PopopxNodeServiceId>) {
  Column(Modifier.fillMaxWidth().padding(horizontal = PopopxSpace.gutter, vertical = PopopxSpace.xxs)) {
    Text(
      stringResource(popopxDiscoverSectionHeading(section)),
      style = PopopxTypeScale.headline,
      color = MaterialTheme.colors.onBackground,
      modifier = Modifier.padding(top = PopopxSpace.s, bottom = PopopxSpace.xs)
    )
    Column(verticalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
      services.chunked(2).forEach { row ->
        Row(horizontalArrangement = Arrangement.spacedBy(PopopxSpace.s)) {
          row.forEach { service ->
            PopopxDiscoverDirectoryCard(service, Modifier.weight(1f))
          }
          if (row.size == 1) Spacer(Modifier.weight(1f))
        }
      }
    }
  }
}

@Composable
private fun PopopxDiscoverDirectoryCard(service: PopopxNodeServiceId, modifier: Modifier = Modifier) {
  val status = PopopxSubscriptionEngine.shared.statusFor(service)
  Surface(
    modifier = modifier.clickable { showServiceDetail(service) },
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
        stringResource(popopxServiceTitle(service)),
        style = PopopxTypeScale.headline,
        color = MaterialTheme.colors.onBackground,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis
      )
      Text(
        stringResource(popopxServiceTagline(service)),
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis
      )
      Text(
        popopxPriceText(service.cycleCost),
        style = PopopxTypeScale.metricSmall,
        color = PopopxBrand,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis
      )
    }
  }
}

// A monogram of the plaza name is the honest placeholder for a glyph: iOS picks these tiles by an
// SF Symbol name, and the moko drawable set has no equivalent for nine of the ten, so a mapping
// would silently rename what a service is.
@Composable
private fun PopopxDiscoverMonogram(service: PopopxNodeServiceId, size: Dp) {
  Box(
    contentAlignment = Alignment.Center,
    modifier = Modifier
      .size(size)
      .clip(RoundedCornerShape(PopopxRadiusChip))
      .background(PopopxBrand.copy(alpha = PopopxAlpha.wash))
  ) {
    Text(stringResource(popopxServiceTitle(service)).take(1), style = PopopxTypeScale.headline, color = PopopxBrand)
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
// the dot only carries the first two meanings and the label says the rest in words
// (PopopxDiscoverView.swift:1213-1240).
@Composable
private fun PopopxDiscoverStatusBadge(status: PopopxDiscoverServiceStatus) {
  if (status is PopopxDiscoverServiceStatus.NotActivated) return
  Row(
    Modifier
      .clip(RoundedCornerShape(PopopxRadiusChip))
      .background(PopopxBrand.copy(alpha = PopopxAlpha.wash))
      .padding(horizontal = 6.dp, vertical = 3.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(3.dp)
  ) {
    Box(
      Modifier
        .size(5.dp)
        .clip(CircleShape)
        .background(if (status.isUsable) PopopxBrand else PopopxLabelHint)
    )
    Text(stringResource(popopxStatusLabel(status)), style = PopopxTypeScale.micro, color = if (status.isUsable) PopopxBrand else PopopxLabelHint, maxLines = 1)
  }
}

private fun showServiceDetail(service: PopopxNodeServiceId) {
  ModalManager.start.showModalCloseable(cardScreen = true) { close ->
    PopopxDiscoverServiceSheet(service, close)
  }
}

@Composable
private fun PopopxDiscoverServiceSheet(service: PopopxNodeServiceId, close: () -> Unit) {
  val clipboard = LocalClipboardManager.current
  ColumnWithScrollBar {
    AppBarTitle(stringResource(popopxServiceTitle(service)))
    Column(Modifier.padding(horizontal = PopopxSpace.gutter)) {
      Text(stringResource(popopxServiceTagline(service)), style = PopopxTypeScale.callout, color = MaterialTheme.colors.onBackground)
      Spacer(Modifier.height(PopopxSpace.xs))
      Text(popopxPriceText(service.cycleCost), style = PopopxTypeScale.subheadline, color = PopopxBrand)

      SheetHeading(stringResource(MR.strings.discover_highlights))
      service.highlights.forEach { highlight ->
        Row(Modifier.padding(vertical = 2.dp)) {
          Text(
            "•",
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
          )
          Spacer(Modifier.width(PopopxSpace.xs))
          Text(
            popopxHighlightLabel(highlight)?.let { stringResource(it) } ?: highlight,
            style = PopopxTypeScale.callout,
            color = MaterialTheme.colors.onBackground,
            modifier = Modifier.weight(1f)
          )
        }
      }

      SheetHeading(stringResource(MR.strings.discover_menu))
      service.menuActions.forEach { action ->
        Row(
          Modifier.fillMaxWidth().padding(vertical = 4.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          Text(
            popopxMenuActionLabel(action)?.let { stringResource(it) } ?: action.title,
            style = PopopxTypeScale.callout,
            color = MaterialTheme.colors.onBackground,
            modifier = Modifier.weight(1f)
          )
          Text(
            "${service.rawValue} · ${action.action}",
            style = PopopxTypeScale.codeSmall,
            color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
            maxLines = 1
          )
        }
      }
      Text(
        stringResource(MR.strings.discover_menu_hint),
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
        modifier = Modifier.padding(top = PopopxSpace.xxs, bottom = PopopxSpace.m)
      )

      SheetHeading(stringResource(MR.strings.discover_bridge_title))
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(PopopxRadiusControl),
        color = PopopxSurface,
        border = BorderStroke(PopopxSize.hairline, PopopxHairlineStrong),
      ) {
        SectionItemView(
          { clipboard.setText(AnnotatedString(PopopxNodeConsole.copyText())) },
          padding = PaddingValues(horizontal = PopopxSpace.s, vertical = PopopxSpace.xs)
        ) {
          Column(Modifier.weight(1f)) {
            Text(
              stringResource(MR.strings.discover_bridge_address),
              style = PopopxTypeScale.caption,
              color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
            )
            Text(
              PopopxNodeConsole.consoleDisplayUrl(),
              style = PopopxTypeScale.code,
              color = MaterialTheme.colors.onBackground
            )
          }
          Text(stringResource(MR.strings.copy_verb), style = PopopxTypeScale.subheadline, color = PopopxBrand)
        }
      }
      Text(
        PopopxNodeConsole.tokenContractText(),
        style = PopopxTypeScale.codeSmall,
        color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
      )
      Text(
        stringResource(MR.strings.discover_console_local_only),
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
        modifier = Modifier.padding(top = PopopxSpace.xxs)
      )
      Spacer(Modifier.height(PopopxSpace.m))
      SheetDone(close)
    }
  }
}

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
 * 「发现 → 端侧 AI 引擎」: the route into the on-device engine panel. Shown only where the host
 * installed the panel (the Mac does, in `PopopxLocalAiManager.installPortal`), so the card never
 * leads to a panel that cannot open. The status line reports the tier that would answer the next
 * request — never a model that is not there.
 */
@Composable
private fun PopopxDiscoverLocalAiRow() {
  if (!PopopxLocalAiPortal.panelAvailable) return
  var tier by remember { mutableStateOf<PopopxLocalAiTier?>(null) }
  LaunchedEffect(Unit) {
    tier = PopopxLocalAiPortal.activeTier()
  }
  PopopxCard(
    modifier = Modifier.padding(horizontal = PopopxSpace.gutter, vertical = PopopxSpace.xs),
    contentPadding = PaddingValues(0.dp),
  ) {
    Row(
      Modifier
        .fillMaxWidth()
        .clickable { PopopxLocalAiPortal.openPanel() }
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
          stringResource(MR.strings.local_ai_portal_title).take(1),
          style = PopopxTypeScale.headline,
          color = PopopxBrand
        )
      }
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          stringResource(MR.strings.local_ai_portal_title),
          style = PopopxTypeScale.headline,
          color = MaterialTheme.colors.onBackground,
          maxLines = 1
        )
        val current = tier
        Text(
          if (current == null) {
            stringResource(MR.strings.local_ai_tier_checking)
          } else {
            stringResource(MR.strings.local_ai_tier_current_format, stringResource(popopxLocalAiTierLabel(current)))
          },
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary),
          maxLines = 2
        )
      }
    }
  }
}

@Composable
private fun popopxPriceText(cost: chat.popopx.common.discover.PopopxNodeCycleCost): String =
  when (cost) {
    is chat.popopx.common.discover.PopopxNodeCycleCost.Credits ->
      stringResource(MR.strings.discover_price_credits_format, cost.amount)
    chat.popopx.common.discover.PopopxNodeCycleCost.UsageBased ->
      stringResource(MR.strings.discover_price_usage)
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
          is PopopxPairingAccept.Rejected -> Text(
            stringResource(MR.strings.discover_pairing_rejected),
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
    ) { connectIfOpenedViaUri(null, popopxTeamUri, chatModel) }
    PopopxOfficialShelfRow(
      MR.images.ic_checklist,
      stringResource(MR.strings.discover_official_tools_title),
      stringResource(MR.strings.discover_official_tools_detail),
    ) { showPopopxPrivateToolsSheet() }
    PopopxOfficialShelfRow(
      MR.images.ic_wifi_tethering,
      stringResource(MR.strings.discover_official_channel_title),
      stringResource(MR.strings.discover_official_channel_detail),
    ) { connectIfOpenedViaUri(null, PopopxOfficialConfigLinks.CHANNEL_URI, chatModel) }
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
private fun PopopxOfficialShelfRow(icon: ImageResource, title: String, detail: String, onClick: () -> Unit) {
  PopopxCard(
    modifier = Modifier.padding(horizontal = PopopxSpace.gutter),
    contentPadding = PaddingValues(PopopxSpace.s),
  ) {
    Row(
      Modifier.fillMaxWidth().clickable(onClick = onClick),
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
        Text(detail, style = PopopxTypeScale.caption, color = MaterialTheme.colors.secondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
      }
      Spacer(Modifier.width(PopopxSpace.xs))
      AutoMirroredIcon(
        painterResource(MR.images.ic_chevron_right),
        null,
        Modifier.size(PopopxSize.iconS),
        tint = PopopxLabelHint,
      )
    }
  }
}
