@file:OptIn(ExperimentalFoundationApi::class)

package chat.popopx.common.views.contacts

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import chat.popopx.common.cfgsec.popopxHiddenChat
import chat.popopx.common.eco.PopopxEcoSessionStore
import chat.popopx.common.mesh.PopopxMeshKillSwitch
import chat.popopx.common.model.*
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.platform.chatModel
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassInput
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassMaterial
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassTopBar
import chat.popopx.common.ui.components.*
import chat.popopx.common.ui.glass.LocalPopopxTabBarReserve
import chat.popopx.common.ui.theme.*
import chat.popopx.common.views.cabin.PopopxCabinStore
import chat.popopx.common.views.chatlist.acceptContactRequest
import chat.popopx.common.views.chatlist.rejectContactRequest
import chat.popopx.common.views.chatlist.unreadCountStr
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.newchat.AddContactLearnMoreButton
import chat.popopx.common.views.newchat.AddGroupView
import chat.popopx.common.views.newchat.ContactConnectionInfoView
import chat.popopx.common.views.newchat.DeletedContactsView
import chat.popopx.common.views.newchat.NewChatOption
import chat.popopx.common.views.newchat.NewChatView
import chat.popopx.common.views.newchat.chatContactType
import chat.popopx.common.views.newchat.ContactType
import chat.popopx.common.views.usersettings.showPopopxMyAddress
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.launch
import kotlinx.datetime.Instant

// Tab 2, ported from `PopopxContactsView.swift`: the pinned category card (new connections / groups /
// channels / service accounts / identity grouping), the recents strip, the conditional archive row,
// the always-visible search field, the A–Z sectioned address book with its right-hand index and the
// toolbar "jump to a letter" menu, and the five pages those rows push.
//
// Deliberate deviations, all recorded in the parity ledger:
// - No Latin transliteration in commonMain: names whose first character is not A–Z (CJK included)
//   land in the `#` section where iOS would bucket them by pinyin initial.
// - The Bluetooth mesh section of the new-connections page is read-only: this build decrypts pairing
//   invitations but has no contact-binding layer for a decision to land on (same statement the Cabin
//   channel sheet already makes), so the section lists what arrived and says so instead of drawing
//   two buttons that would write nowhere.
// - Wide-window two-pane layout (iOS `adaptive.showsTwoColumn`) has no Android equivalent here; the
//   phone form is the one shipped.

enum class PopopxIdentityGrouping { ALL, MAIN, ANON }

@Composable
private fun PopopxIdentityGrouping.label(): String = stringResource(
  when (this) {
    PopopxIdentityGrouping.ALL -> MR.strings.contacts_grouping_all
    PopopxIdentityGrouping.MAIN -> MR.strings.contacts_grouping_main
    PopopxIdentityGrouping.ANON -> MR.strings.contacts_grouping_anon
  }
)

/**
 * `PopopxContactsView.contactChats` (PopopxContactsView.swift:503-521), field for field: not a deleted
 * chat, not a contact card, not one of the official configuration conversations, then an active direct
 * contact that is not itself a card and is not a service account, or a group that is neither a
 * business chat nor a channel.
 *
 * `hidden` and [hasEcoSession] are parameters (defaults = the real platform predicates) so a desktopTest
 * can pin the exclusions without a store-recorded id or keychain state.
 */
internal fun popopxContactChat(
  chat: Chat,
  hidden: (Chat) -> Boolean = ::popopxHiddenChat,
  hasEcoSession: (Long) -> Boolean = { PopopxEcoSessionStore.hasSession(it) },
): Boolean {
  val info = chat.chatInfo
  if (info.chatDeleted || info.contactCard || hidden(chat)) return false
  return when (info) {
    is ChatInfo.Direct -> info.contact.active
      && !info.contact.isContactCard
      && !hasEcoSession(info.contact.contactId)
    is ChatInfo.Group -> info.groupInfo.businessChat == null && !info.groupInfo.isChannel
    else -> false
  }
}

/** `isPopopxChannel(_:)` (PopopxContactsView.swift:1434-1440): a channel still joined. Hidden sys-cfg excluded. */
internal fun popopxChannelChat(
  chat: Chat,
  hidden: (Chat) -> Boolean = ::popopxHiddenChat,
): Boolean {
  val info = chat.chatInfo
  if (info.chatDeleted || info.contactCard || hidden(chat)) return false
  val group = info.groupInfo_ ?: return false
  return info.isChannel && group.membership.memberCurrent
}

/** `serviceAccountChats` (PopopxContactsView.swift:538-548): an eco-handshaked direct contact. */
internal fun popopxServiceAccountChat(
  chat: Chat,
  hidden: (Chat) -> Boolean = ::popopxHiddenChat,
  hasEcoSession: (Long) -> Boolean = { PopopxEcoSessionStore.hasSession(it) },
): Boolean {
  val info = chat.chatInfo
  if (info.chatDeleted || info.contactCard || hidden(chat)) return false
  val direct = info as? ChatInfo.Direct ?: return false
  return direct.contact.active
    && !direct.contact.isContactCard
    && hasEcoSession(direct.contact.contactId)
}

internal fun popopxArchivedContactChat(
  chat: Chat,
  hidden: (Chat) -> Boolean = ::popopxHiddenChat,
): Boolean = !hidden(chat) && chatContactType(chat) == ContactType.CHAT_DELETED

/** The `contactRequests` category: pending requests, with the hidden sys-cfg channel excluded like every other. */
internal fun popopxContactRequestChats(
  chats: List<Chat>,
  hidden: (Chat) -> Boolean = ::popopxHiddenChat,
): List<Chat> = chats.filter { chat ->
  !hidden(chat) &&
    !chat.chatInfo.chatDeleted &&
    !chat.chatInfo.contactCard &&
    chat.chatInfo is ChatInfo.ContactRequest
}

/**
 * `PopopxContactIndex.key(forName:)` (PopopxContactsView.swift:66-85) without the to-Latin
 * transliteration commonMain does not have: the first character upper-cased when it is a Latin
 * letter, `#` for everything else (digits, punctuation, CJK, emoji). Nothing is ever dropped.
 */
internal fun popopxContactSectionKey(name: String): String {
  val trimmed = name.trim()
  if (trimmed.isEmpty()) return "#"
  val upper = trimmed.first().uppercaseChar()
  return if (upper in 'A'..'Z') upper.toString() else "#"
}

private data class PopopxContactSection(val key: String, val chats: List<Chat>)

private fun popopxContactSections(
  chats: List<Chat>,
  grouping: PopopxIdentityGrouping,
  normalizedSearch: String,
): List<PopopxContactSection> {
  val searching = normalizedSearch.isNotEmpty()
  val visible = chats.filter { chat ->
    val matchesGrouping = when (grouping) {
      PopopxIdentityGrouping.ALL -> true
      PopopxIdentityGrouping.MAIN -> !chat.chatInfo.incognito
      PopopxIdentityGrouping.ANON -> chat.chatInfo.incognito
    }
    if (!matchesGrouping) return@filter false
    if (!searching) return@filter true
    val info = chat.chatInfo
    info.chatViewName.lowercase().contains(normalizedSearch) ||
      info.displayName.lowercase().contains(normalizedSearch) ||
      info.fullName.lowercase().contains(normalizedSearch)
  }
  val buckets = visible.groupBy { popopxContactSectionKey(it.chatInfo.chatViewName) }
  return buckets.keys
    .sortedWith(compareBy({ it == "#" }, { it }))
    .map { key ->
      PopopxContactSection(
        key,
        buckets.getValue(key).sortedWith(
          compareBy(String.CASE_INSENSITIVE_ORDER) { it.chatInfo.chatViewName }
        ),
      )
    }
}

/**
 * `PopopxRecentContacts.top(_:)` (PopopxContactsView.swift:708-721): the five most recently active
 * direct contacts; groups, channels, service accounts and contact cards excluded.
 */
internal fun popopxRecentContacts(
  chats: List<Chat>,
  limit: Int = 5,
  hidden: (Chat) -> Boolean = ::popopxHiddenChat,
  hasEcoSession: (Long) -> Boolean = { PopopxEcoSessionStore.hasSession(it) },
): List<Chat> =
  chats
    .filter { chat ->
      val info = chat.chatInfo
      !hidden(chat) &&
        info is ChatInfo.Direct &&
        info.contact.active &&
        !info.contact.isContactCard &&
        !info.chatDeleted &&
        !hasEcoSession(info.contact.contactId)
    }
    .sortedByDescending { it.chatItems.lastOrNull()?.meta?.itemTs ?: it.chatInfo.chatTs }
    .take(limit)

@Composable
fun PopopxContactsTabView() {
  var searchText by rememberSaveable { mutableStateOf("") }
  var groupingOrdinal by rememberSaveable { mutableStateOf(PopopxIdentityGrouping.ALL.ordinal) }
  val grouping = PopopxIdentityGrouping.entries[groupingOrdinal]

  val allChats = chatModel.chats.value
  val contacts = allChats.filter { popopxContactChat(it) }
  val contactRequests = popopxContactRequestChats(allChats)
  val groups = contacts.filter { it.chatInfo is ChatInfo.Group }
  val channels = allChats.filter { popopxChannelChat(it) }
  val serviceAccounts = allChats.filter { popopxServiceAccountChat(it) }
  val archived = allChats.filter { popopxArchivedContactChat(it) }

  val fuseEnabled by PopopxMeshKillSwitch.shared.isEnabled.collectAsState()
  val meshPending by PopopxCabinStore.shared.pendingPairings.collectAsState()
  val meshPendingCount = if (fuseEnabled) meshPending.size else 0
  val hiddenIdentities = chatModel.users.count { !it.user.hidden }

  val normalizedSearch = searchText.trim().lowercase()
  val searching = normalizedSearch.isNotEmpty()
  val sections = popopxContactSections(contacts, grouping, normalizedSearch)
  val recents = if (searching) emptyList() else popopxRecentContacts(allChats)
  val engineReady = chatModel.chatRunning.value == true
  val showArchive = !searching && archived.isNotEmpty()

  val listState = rememberLazyListState()
  val scope = rememberCoroutineScope()

  // Item indices for the two jump entry points (index strip + toolbar menu). They must be built with
  // the same conditional steps the LazyColumn uses below, or a jump lands a row or two off. The pinned
  // card is not an item: it sits above the list and never scrolls, like the iOS section header.
  val sectionItemIndex = buildMap {
    var index = 0
    if (recents.isNotEmpty()) index += 1
    if (showArchive) index += 1
    if (!engineReady) index += 1
    if (!(searching && sections.isEmpty()) && !(!searching && contacts.isEmpty())) {
      sections.forEach { section ->
        put(section.key, index)
        index += 2 // section title + its card
      }
    }
  }
  val jumpTo: (String) -> Unit = { key ->
    sectionItemIndex[key]?.let { index -> scope.launch { listState.animateScrollToItem(index) } }
  }

  // Wide windows cap and center the whole contacts page so the pinned card and the grouped
  // contact cards keep a readable measure; phones below the 600 dp cap see the identical column.
  // Android only — the desktop layout never enters this box.
  PopopxWidePage {
  Column(Modifier.fillMaxSize().background(PopopxCanvas)) {
    PopopxContactsHeader(
      indexKeys = if (!searching && sections.size > 1) sections.map { it.key } else emptyList(),
      onJump = jumpTo,
    )
    PopopxContactsSearchField(searchText) { searchText = it }
    // The five pinned rows + grouping notice stay mounted while the contact list scrolls beneath
    // them, which is what the iOS `pinnedViews: [.sectionHeaders]` header does.
    Box(Modifier.background(PopopxCanvas)) {
      PopopxContactsPinnedCard(
        requestCount = contactRequests.size,
        meshPendingCount = meshPendingCount,
        serviceAccountCount = serviceAccounts.size,
        groupNote = if (groups.isEmpty()) stringResource(MR.strings.contacts_groups_note_empty)
        else stringResource(MR.strings.contacts_groups_note_format, groups.size),
        channelNote = if (channels.isEmpty()) stringResource(MR.strings.contacts_channels_note_empty)
        else stringResource(MR.strings.contacts_channels_note_format, channels.size),
        serviceAccountNote = if (serviceAccounts.isEmpty()) stringResource(MR.strings.contacts_service_accounts_note_empty)
        else stringResource(MR.strings.contacts_service_accounts_note_format, serviceAccounts.size),
        identitiesValue = stringResource(MR.strings.contacts_identities_value_format, hiddenIdentities),
        requestNote = if (contactRequests.isEmpty()) stringResource(MR.strings.contacts_new_connections_note_empty)
        else stringResource(MR.strings.contacts_new_connections_note_format, contactRequests.size),
        grouping = grouping,
        onGrouping = { groupingOrdinal = it.ordinal },
        contactChats = contacts,
      )
    }
    Box(Modifier.fillMaxWidth().weight(1f)) {
      LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
        if (recents.isNotEmpty()) {
          item(key = "recents") {
            PopopxRecentContactsStrip(recents) { chat ->
              ModalManager.start.closeModals()
              chatModel.chatId.value = chat.id
            }
          }
        }
        if (showArchive) {
          item(key = "archive") {
            PopopxCard(contentPadding = PaddingValues(horizontal = PopopxSpace.m, vertical = 0.dp)) {
              PopopxSidebarRow(
                title = stringResource(MR.strings.contacts_archived_title),
                note = stringResource(MR.strings.contacts_archived_note),
                icon = MR.images.ic_inventory_2,
                onClick = { showPopopxArchivedContacts() },
              )
            }
            Spacer(Modifier.height(PopopxSpace.s))
          }
        }
        if (!engineReady) {
          item(key = "engine") {
            PopopxEngineNotice()
          }
        }
        if (searching && sections.isEmpty()) {
          item(key = "no-match") {
            PopopxContactsEmptyState(
              icon = MR.images.ic_search,
              title = stringResource(MR.strings.contacts_no_match_title),
              note = stringResource(MR.strings.contacts_no_match_note),
            )
          }
        } else if (!searching && contacts.isEmpty()) {
          item(key = "empty") {
            PopopxContactsEmptyState(
              icon = MR.images.ic_group,
              title = stringResource(MR.strings.contacts_empty_title),
              note = stringResource(MR.strings.contacts_empty_note),
            )
          }
        } else {
          sections.forEach { section ->
            item(key = "section-${section.key}") {
              Text(
                section.key,
                style = PopopxTypeScale.headline,
                color = MaterialTheme.colors.onBackground,
                modifier = Modifier.padding(start = PopopxSpace.xxs, top = PopopxSpace.s, bottom = PopopxSpace.xs),
              )
            }
            item(key = "card-${section.key}") {
              PopopxCard(contentPadding = PaddingValues(0.dp)) {
                Column {
                  section.chats.forEachIndexed { index, chat ->
                    PopopxContactRow(
                      chat = chat,
                      showAnonymousTag = grouping == PopopxIdentityGrouping.ALL,
                      modifier = Modifier.padding(horizontal = PopopxSpace.m),
                    ) {
                      ModalManager.start.closeModals()
                      chatModel.chatId.value = chat.id
                    }
                    if (index != section.chats.lastIndex) {
                      PopopxContactDivider(inset = PopopxSize.control + PopopxSpace.s)
                    }
                  }
                }
              }
              Spacer(Modifier.height(PopopxSpace.s))
            }
          }
        }
        item(key = "footer") {
          Spacer(Modifier.height(PopopxSpace.l + LocalPopopxTabBarReserve.current))
        }
      }
      if (!searching && sections.size > 1) {
        PopopxAlphabetIndex(
          keys = sections.map { it.key },
          onSelect = jumpTo,
          modifier = Modifier.align(Alignment.CenterEnd).padding(end = PopopxSpace.xxs),
        )
      }
    }
  }
  }
}

/** The tab's top bar: title, "jump to a letter" menu (trailing) and the My-QR shortcut. */
@Composable
private fun PopopxContactsHeader(indexKeys: List<String>, onJump: (String) -> Unit) {
  var menuExpanded by remember { mutableStateOf(false) }
  val content: @Composable RowScope.() -> Unit = {
    Text(
      stringResource(MR.strings.main_tab_contacts),
      style = PopopxTypeScale.title2,
      modifier = Modifier.weight(1f),
      maxLines = 1,
      overflow = TextOverflow.Ellipsis
    )
    if (indexKeys.isNotEmpty()) {
      Box {
        Box(
          Modifier
            .size(PopopxSize.control)
            .clip(RoundedCornerShape(percent = 50))
            .clickable { menuExpanded = true },
          contentAlignment = Alignment.Center
        ) {
          Text(
            "A–Z",
            style = PopopxTypeScale.micro,
            fontWeight = FontWeight.SemiBold,
            color = PopopxBrand,
          )
        }
        DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
          indexKeys.forEach { key ->
            DropdownMenuItem(onClick = {
              menuExpanded = false
              onJump(key)
            }) {
              Text(stringResource(MR.strings.contacts_jump_to_format, key))
            }
          }
        }
      }
    }
    Box(
      Modifier
        .size(PopopxSize.control)
        .clip(RoundedCornerShape(percent = 50))
        .clickable { showPopopxMyAddress(chatModel) },
      contentAlignment = Alignment.Center
    ) {
      Icon(
        painterResource(MR.images.ic_qr_code),
        stringResource(MR.strings.my_qr_code),
        Modifier.size(PopopxSize.iconL),
        tint = MaterialTheme.colors.onBackground
      )
    }
  }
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
      content = content,
    )
  } else {
    Row(
      Modifier
        .fillMaxWidth()
        .background(PopopxCanvas)
        .statusBarsPadding()
        .padding(horizontal = PopopxSpace.m)
        .height(AppBarHeight * fontSizeSqrtMultiplier),
      verticalAlignment = Alignment.CenterVertically,
      content = content,
    )
  }
}

/** `.searchable(placement: .navigationBarDrawer(displayMode: .always))` as an always-visible field. */
@Composable
private fun PopopxContactsSearchField(value: String, onChange: (String) -> Unit) {
  if (appPlatform.isAndroid) {
    LiquidGlassInput(
      modifier = Modifier
        .fillMaxWidth()
        .padding(start = PopopxSpace.m, end = PopopxSpace.m, bottom = PopopxSpace.xs),
      material = LiquidGlassMaterial.Clear,
      cornerRadius = PopopxRadiusControl,
      contentPadding = PaddingValues(0.dp),
    ) {
      PopopxContactsSearchInput(value, onChange, Modifier.fillMaxWidth(), Color.Transparent)
    }
  } else {
    PopopxContactsSearchInput(
      value,
      onChange,
      Modifier
        .fillMaxWidth()
        .padding(start = PopopxSpace.m, end = PopopxSpace.m, bottom = PopopxSpace.xs),
      PopopxFieldSurface,
    )
  }
}

@Composable
private fun PopopxContactsSearchInput(value: String, onChange: (String) -> Unit, modifier: Modifier, background: Color) {
  TextField(
    value = value,
    onValueChange = onChange,
    singleLine = true,
    textStyle = PopopxTypeScale.subheadline,
    placeholder = {
      Text(
        stringResource(MR.strings.contacts_search_prompt),
        style = PopopxTypeScale.subheadline,
        color = PopopxLabelHint,
      )
    },
    leadingIcon = {
      Icon(
        painterResource(MR.images.ic_search),
        null,
        Modifier.size(PopopxSize.iconM),
        tint = PopopxLabelHint,
      )
    },
    trailingIcon = if (value.isNotEmpty()) {
      {
        Box(
          Modifier.size(PopopxSize.hitTarget).clip(RoundedCornerShape(percent = 50)).clickable { onChange("") },
          contentAlignment = Alignment.Center
        ) {
          Icon(
            painterResource(MR.images.ic_close),
            null,
            Modifier.size(PopopxSize.iconM),
            tint = PopopxLabelHint,
          )
        }
      }
    } else null,
    shape = RoundedCornerShape(PopopxRadiusControl),
    colors = TextFieldDefaults.textFieldColors(
      backgroundColor = background,
      focusedIndicatorColor = Color.Transparent,
      unfocusedIndicatorColor = Color.Transparent,
      cursorColor = PopopxBrand,
      textColor = MaterialTheme.colors.onBackground,
    ),
    modifier = modifier,
  )
}

/** The five pinned rows + the active-grouping notice (`pinnedFunctions`, PopopxContactsView.swift:368-475). */
@Composable
private fun PopopxContactsPinnedCard(
  requestCount: Int,
  meshPendingCount: Int,
  serviceAccountCount: Int,
  requestNote: String,
  groupNote: String,
  channelNote: String,
  serviceAccountNote: String,
  identitiesValue: String,
  grouping: PopopxIdentityGrouping,
  onGrouping: (PopopxIdentityGrouping) -> Unit,
  contactChats: List<Chat>,
) {
  Column(
    Modifier
      .fillMaxWidth()
      .padding(top = PopopxSpace.s, start = PopopxSpace.m, end = PopopxSpace.m)
  ) {
    PopopxCard(contentPadding = PaddingValues(0.dp)) {
      Column {
        PopopxSidebarRow(
          title = stringResource(MR.strings.contacts_new_connections_title),
          note = requestNote,
          icon = MR.images.ic_person_add,
          onClick = { showPopopxContactsNewConnections() },
          modifier = Modifier.padding(horizontal = PopopxSpace.m),
        ) {
          if (requestCount > 0) {
            Spacer(Modifier.width(PopopxSpace.xs))
            PopopxCountBadge(requestCount, mesh = false)
          }
          if (meshPendingCount > 0) {
            Spacer(Modifier.width(PopopxSpace.xxs))
            PopopxCountBadge(meshPendingCount, mesh = true)
          }
        }
        PopopxContactDivider(inset = 0.dp)
        PopopxSidebarRow(
          title = stringResource(MR.strings.contacts_groups_title),
          note = groupNote,
          icon = MR.images.ic_group_filled,
          onClick = { showPopopxContactsGroups() },
          modifier = Modifier.padding(horizontal = PopopxSpace.m),
        )
        PopopxContactDivider(inset = 0.dp)
        PopopxSidebarRow(
          title = stringResource(MR.strings.contacts_channels_title),
          note = channelNote,
          icon = MR.images.ic_wifi_tethering,
          onClick = { showPopopxContactsChannels() },
          modifier = Modifier.padding(horizontal = PopopxSpace.m),
        )
        PopopxContactDivider(inset = 0.dp)
        PopopxSidebarRow(
          title = stringResource(MR.strings.contacts_service_accounts_title),
          note = serviceAccountNote,
          icon = MR.images.ic_work_filled,
          onClick = { showPopopxContactsServiceAccounts() },
          modifier = Modifier.padding(horizontal = PopopxSpace.m),
        ) {
          if (serviceAccountCount > 0) {
            Spacer(Modifier.width(PopopxSpace.xs))
            PopopxCountBadge(serviceAccountCount, mesh = false)
          }
        }
        PopopxContactDivider(inset = 0.dp)
        PopopxPickerRow(
          label = stringResource(MR.strings.contacts_identities_title),
          value = identitiesValue,
          icon = MR.images.ic_help,
          onClick = {
            showPopopxContactsIdentities(
              grouping = grouping,
              contactChats = contactChats,
              onGrouping = onGrouping,
            )
          },
          tint = PopopxBrand,
          modifier = Modifier.padding(horizontal = PopopxSpace.m),
        )
      }
    }
    if (grouping != PopopxIdentityGrouping.ALL) {
      Row(
        Modifier
          .fillMaxWidth()
          .padding(start = PopopxSpace.xs, end = PopopxSpace.xs, top = PopopxSpace.xs),
        verticalAlignment = Alignment.CenterVertically
      ) {
        Icon(
          painterResource(MR.images.ic_filter_list),
          null,
          Modifier.size(PopopxSize.iconM),
          tint = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
        Spacer(Modifier.width(PopopxSpace.xs))
        Text(
          stringResource(MR.strings.contacts_grouping_active_format, grouping.label()),
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          modifier = Modifier.weight(1f),
        )
        Text(
          stringResource(MR.strings.contacts_clear),
          style = PopopxTypeScale.callout,
          color = PopopxBrand,
          modifier = Modifier
            .clickable { onGrouping(PopopxIdentityGrouping.ALL) }
            .padding(horizontal = PopopxSpace.xs, vertical = PopopxSpace.xxs),
        )
      }
    }
    Spacer(Modifier.height(PopopxSpace.xs))
    PopopxContactDivider(inset = 0.dp)
  }
}

/** One row of the pinned card: 32dp icon badge, title + note, trailing accessory. */
@Composable
private fun PopopxSidebarRow(
  title: String,
  note: String,
  icon: ImageResource,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  accessory: @Composable RowScope.() -> Unit = {},
) {
  Row(
    modifier
      .fillMaxWidth()
      .heightIn(min = PopopxSize.hitTarget)
      .clickable(role = Role.Button, onClick = onClick)
      .padding(vertical = PopopxSpace.xs),
    verticalAlignment = Alignment.CenterVertically
  ) {
    PopopxIconBadge(icon, PopopxBrand)
    Spacer(Modifier.width(PopopxSpace.s))
    Column(Modifier.weight(1f)) {
      Text(
        title,
        style = PopopxTypeScale.body,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colors.onSurface,
      )
      Text(
        note,
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      )
    }
    accessory()
  }
}

@Composable
internal fun PopopxContactDivider(inset: Dp) {
  Box(
    Modifier
      .fillMaxWidth()
      .padding(start = inset)
      .height(PopopxSize.hairline)
      .background(PopopxSeparator)
  )
}

/** Brand capsule with the count; the mesh variant is the teal outline badge, never brand. */
@Composable
private fun PopopxCountBadge(count: Int, mesh: Boolean) {
  if (mesh) {
    Box(
      Modifier
        .heightIn(min = 20.dp)
        .widthIn(min = 24.dp)
        .border(PopopxSize.hairline, PopopxMeshInk, RoundedCornerShape(percent = 50))
        .padding(horizontal = PopopxSpace.xs),
      contentAlignment = Alignment.Center
    ) {
      Text(unreadCountStr(count), style = PopopxTypeScale.micro, color = PopopxMeshInk)
    }
  } else {
    Box(
      Modifier
        .heightIn(min = 20.dp)
        .widthIn(min = 24.dp)
        .background(PopopxBrand, RoundedCornerShape(percent = 50))
        .padding(horizontal = PopopxSpace.xs),
      contentAlignment = Alignment.Center
    ) {
      Text(unreadCountStr(count), style = PopopxTypeScale.micro, color = Color.White)
    }
  }
}

@Composable
private fun PopopxUnreadPill(count: Int) {
  Box(
    Modifier
      .heightIn(min = 24.dp)
      .widthIn(min = 24.dp)
      .background(PopopxBrand, RoundedCornerShape(percent = 50))
      .padding(horizontal = PopopxSpace.xs),
    contentAlignment = Alignment.Center
  ) {
    Text(unreadCountStr(count), style = PopopxTypeScale.metricSmall, color = Color.White)
  }
}

/** `PopopxAvatar` (PopopxContactsView.swift:926-948): the shared profile image at the row's side. */
@Composable
internal fun PopopxContactAvatar(chat: Chat, size: Dp, icon: ImageResource = MR.images.ic_account_circle_filled) {
  Box(Modifier.size(size)) {
    ProfileImage(size, chat.chatInfo.image, icon, color = PopopxBrand)
  }
}

/** `PopopxContactRow` (PopopxContactsView.swift:848-919). */
@Composable
internal fun PopopxContactRow(
  chat: Chat,
  showAnonymousTag: Boolean,
  modifier: Modifier = Modifier,
  onOpen: () -> Unit,
) {
  val stats = chat.chatStats
  val secondary = popopxContactSecondaryText(chat)
  Row(
    modifier
      .fillMaxWidth()
      .heightIn(min = PopopxSize.hitTarget)
      .clickable(role = Role.Button, onClick = onOpen)
      .padding(vertical = PopopxSpace.s),
    verticalAlignment = Alignment.CenterVertically
  ) {
    PopopxContactAvatar(chat, PopopxSize.control)
    Spacer(Modifier.width(PopopxSpace.s))
    Column(Modifier.weight(1f)) {
      Text(
        chat.chatInfo.chatViewName,
        style = PopopxTypeScale.body,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colors.onSurface,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
      if (secondary != null) {
        Text(
          secondary,
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
      }
      if (showAnonymousTag && chat.chatInfo.incognito) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Icon(
            painterResource(MR.images.ic_visibility_off),
            null,
            Modifier.size(12.dp),
            tint = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          )
          Spacer(Modifier.width(PopopxSpace.xxs))
          Text(
            stringResource(MR.strings.contacts_anon_tag),
            style = PopopxTypeScale.micro,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          )
        }
      }
    }
    Spacer(Modifier.width(PopopxSpace.xs))
    if (stats.unreadCount > 0 || stats.unreadChat) {
      PopopxUnreadPill(if (stats.unreadCount > 0) stats.unreadCount else 1)
    }
  }
}

@Composable
private fun popopxContactSecondaryText(chat: Chat): String? {
  val info = chat.chatInfo
  if (info is ChatInfo.Group) {
    return stringResource(MR.strings.contacts_members_format, info.groupInfo.groupSummary.currentMembers.toInt())
  }
  val descr = info.shortDescr?.takeIf { it.isNotBlank() }
    ?: info.profileDescription?.takeIf { it.isNotBlank() }
  return descr
}

@Composable
private fun PopopxEngineNotice() {
  Row(
    Modifier
      .fillMaxWidth()
      .padding(horizontal = PopopxSpace.m, vertical = PopopxSpace.xs),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Icon(
      painterResource(MR.images.ic_lock),
      null,
      Modifier.size(PopopxSize.iconM),
      tint = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
    Spacer(Modifier.width(PopopxSpace.xs))
    Text(
      stringResource(MR.strings.contacts_engine_not_ready),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
  }
}

@Composable
private fun PopopxContactsEmptyState(icon: ImageResource, title: String, note: String) {
  Column(
    Modifier
      .fillMaxWidth()
      .padding(top = PopopxSpace.xl, start = PopopxSpace.l, end = PopopxSpace.l),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Icon(
      painterResource(icon),
      null,
      Modifier.size(PopopxSize.iconL * 1.6f),
      tint = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
    Spacer(Modifier.height(PopopxSpace.s))
    Text(title, style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground, textAlign = TextAlign.Center)
    Spacer(Modifier.height(PopopxSpace.xs))
    Text(
      note,
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      textAlign = TextAlign.Center,
    )
  }
}

/** The dense A–Z strip (`PopopxAlphabetIndex`, PopopxContactsView.swift:952-979). */
@Composable
private fun PopopxAlphabetIndex(keys: List<String>, onSelect: (String) -> Unit, modifier: Modifier = Modifier) {
  Column(
    modifier
      .clip(RoundedCornerShape(percent = 50))
      .background(PopopxSurface.copy(alpha = 0.92f))
      .padding(vertical = PopopxSpace.xs, horizontal = 2.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(2.dp),
  ) {
    keys.forEach { key ->
      Box(
        Modifier
          .width(20.dp)
          .height(16.dp)
          .clickable { onSelect(key) },
        contentAlignment = Alignment.Center
      ) {
        Text(key, style = PopopxTypeScale.micro, color = PopopxLabelHint)
      }
    }
  }
}

/** `PopopxRecentContactsStrip` (PopopxContactsView.swift:649-706). */
@Composable
private fun PopopxRecentContactsStrip(chats: List<Chat>, onOpen: (Chat) -> Unit) {
  Column(Modifier.fillMaxWidth().padding(start = PopopxSpace.m, end = PopopxSpace.m, top = PopopxSpace.s)) {
    Text(
      stringResource(MR.strings.recent_contacts_title),
      style = PopopxTypeScale.headline,
      color = MaterialTheme.colors.onBackground,
    )
    Spacer(Modifier.height(PopopxSpace.xs))
    Row(
      Modifier
        .fillMaxWidth()
        .horizontalScroll(rememberScrollState()),
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.m),
    ) {
      chats.forEach { chat ->
        Column(
          Modifier
            .widthIn(min = PopopxSize.control)
            .clip(RoundedCornerShape(PopopxRadiusChip))
            .clickable { onOpen(chat) },
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
        ) {
          ProfileImage(PopopxSpace.xxl, chat.chatInfo.image)
          Text(
            chat.chatInfo.chatViewName,
            style = PopopxTypeScale.micro,
            color = MaterialTheme.colors.secondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 56.dp),
          )
        }
      }
    }
  }
}

// // MARK: - Entry points of the pushed pages

fun showPopopxContactsNewConnections() {
  ModalManager.start.showModalCloseable(cardScreen = true) {
    PopopxNewConnectionsPage()
  }
}

fun showPopopxContactsGroups() {
  ModalManager.start.showModalCloseable(cardScreen = true) {
    PopopxGroupsPage()
  }
}

fun showPopopxContactsChannels() {
  ModalManager.start.showModalCloseable(cardScreen = true) {
    PopopxChannelsPage()
  }
}

fun showPopopxContactsServiceAccounts() {
  ModalManager.start.showModalCloseable(cardScreen = true) {
    PopopxServiceAccountsPage()
  }
}

/** The archive page is the existing deleted-chats list, the same one the + menu opens. */
fun showPopopxArchivedContacts() {
  ModalManager.start.showCustomModal { closeDeletedChats ->
    ModalView(close = closeDeletedChats, showAppBar = true) {
      DeletedContactsView(
        rh = chatModel.currentRemoteHost.value,
        closeDeletedChats = closeDeletedChats,
        close = { ModalManager.start.closeModals() },
      )
    }
  }
}

private fun showPopopxContactsIdentities(
  grouping: PopopxIdentityGrouping,
  contactChats: List<Chat>,
  onGrouping: (PopopxIdentityGrouping) -> Unit,
) {
  ModalManager.start.showModalCloseable(cardScreen = true) { close ->
    PopopxContactsIdentitySheet(grouping, contactChats, onGrouping, close)
  }
}

// // MARK: - New encrypted connections page (`PopopxNewConnectionsPage`)

@Composable
private fun PopopxNewConnectionsPage() {
  val toast = LocalPopopxToast.current
  AppBarTitle(stringResource(MR.strings.contacts_new_connections_title))
  ColumnWithScrollBar(Modifier.fillMaxSize()) {
    Column(
      Modifier
        .padding(horizontal = PopopxSpace.m)
        .padding(top = PopopxSpace.s, bottom = PopopxSpace.xxl),
      verticalArrangement = Arrangement.spacedBy(PopopxSpace.l),
    ) {
      val requests = popopxContactRequestChats(chatModel.chats.value)
      PopopxSection(
        title = stringResource(MR.strings.contacts_online_section),
        footnote = stringResource(MR.strings.contacts_online_footnote),
      ) {
        if (requests.isEmpty()) {
          PopopxEmptyRow(
            title = stringResource(MR.strings.contacts_online_empty_title),
            note = stringResource(MR.strings.contacts_online_empty_note),
          )
        } else {
          Column {
            requests.forEachIndexed { index, chat ->
              PopopxContactRequestRow(chat, toast)
              if (index != requests.lastIndex) PopopxContactDivider(inset = 0.dp)
            }
          }
        }
      }

      val fuseEnabled by PopopxMeshKillSwitch.shared.isEnabled.collectAsState()
      val pendingPairings by PopopxCabinStore.shared.pendingPairings.collectAsState()
      PopopxSection(
        title = stringResource(MR.strings.contacts_mesh_section),
        footnote = stringResource(
          if (!fuseEnabled) MR.strings.contacts_mesh_footnote_off else MR.strings.contacts_mesh_readonly_note
        ),
      ) {
        when {
          !fuseEnabled -> PopopxEmptyRow(
            title = stringResource(MR.strings.contacts_mesh_fuse_off_title),
            note = stringResource(MR.strings.contacts_mesh_fuse_off_note),
          )
          pendingPairings.isEmpty() -> PopopxEmptyRow(
            title = stringResource(MR.strings.contacts_mesh_empty_title),
            note = stringResource(MR.strings.contacts_mesh_empty_note),
          )
          else -> Column {
            pendingPairings.forEachIndexed { index, request ->
              PopopxMeshPairingRow(request)
              if (index != pendingPairings.lastIndex) PopopxContactDivider(inset = 0.dp)
            }
          }
        }
      }

      val pendingConnections = chatModel.chats.value.filter {
        it.chatInfo is ChatInfo.ContactConnection && !popopxHiddenChat(it)
      }
      PopopxSection(
        title = stringResource(MR.strings.contacts_pending_section),
        footnote = stringResource(MR.strings.contacts_pending_footnote),
      ) {
        if (pendingConnections.isEmpty()) {
          PopopxEmptyRow(
            title = stringResource(MR.strings.contacts_pending_empty_title),
            note = stringResource(MR.strings.contacts_pending_empty_note),
          )
        } else {
          Column {
            pendingConnections.forEachIndexed { index, chat ->
              val info = chat.chatInfo as ChatInfo.ContactConnection
              Row(
                Modifier
                  .fillMaxWidth()
                  .heightIn(min = PopopxSize.hitTarget)
                  .clickable(role = Role.Button) {
                    ModalManager.start.showModalCloseable(cardScreen = true) { close ->
                      ContactConnectionInfoView(
                        chatModel,
                        chat.remoteHostId,
                        info.contactConnection.connLinkInv,
                        info.contactConnection,
                        true,
                        close,
                      )
                    }
                  }
                  .padding(vertical = PopopxSpace.s),
                verticalAlignment = Alignment.CenterVertically
              ) {
                PopopxContactAvatar(chat, PopopxSize.control)
                Spacer(Modifier.width(PopopxSpace.s))
                Column(Modifier.weight(1f)) {
                  Text(
                    info.localAlias.ifEmpty { stringResource(MR.strings.contacts_pending_unnamed) },
                    style = PopopxTypeScale.body,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colors.onSurface,
                  )
                  Text(
                    stringResource(MR.strings.contacts_pending_note),
                    style = PopopxTypeScale.caption,
                    color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
                  )
                }
                Spacer(Modifier.width(PopopxSpace.xs))
                Icon(
                  painterResource(MR.images.ic_chevron_right),
                  null,
                  Modifier.size(PopopxSize.iconL),
                  tint = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
                )
              }
              if (index != pendingConnections.lastIndex) PopopxContactDivider(inset = 0.dp)
            }
          }
        }
      }
    }
  }
}

/** One online encrypted connection request (`PopopxContactRequestRow`, PopopxContactsView.swift:1194-1270). */
@Composable
private fun PopopxContactRequestRow(chat: Chat, toast: PopopxToastController) {
  val engineReady = chatModel.chatRunning.value == true
  val inProgress = remember(chat.id) { mutableStateOf(false) }
  val acceptedMessage = stringResource(MR.strings.contacts_accepted_toast)
  val acceptedAnonMessage = stringResource(MR.strings.contacts_accepted_anon_toast)
  val rejectedMessage = stringResource(MR.strings.contacts_rejected_toast)
  val contactRequestId = (chat.chatInfo as ChatInfo.ContactRequest).apiId
  Column(
    Modifier
      .fillMaxWidth()
      .padding(vertical = PopopxSpace.s)
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      PopopxContactAvatar(chat, PopopxSize.control)
      Spacer(Modifier.width(PopopxSpace.s))
      Column(Modifier.weight(1f)) {
        Text(
          chat.chatInfo.chatViewName,
          style = PopopxTypeScale.body,
          fontWeight = FontWeight.SemiBold,
          color = MaterialTheme.colors.onSurface,
        )
        Text(
          stringResource(MR.strings.contacts_request_note),
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
      }
    }
    Spacer(Modifier.height(PopopxSpace.s))
    Row(
      Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
    ) {
      PopopxPrimaryButton(
        text = stringResource(MR.strings.contacts_accept),
        onClick = {
          acceptContactRequest(
            chat.remoteHostId,
            incognito = false,
            contactRequestId,
            isCurrentUser = true,
            chatModel = chatModel,
            close = { toast.show(acceptedMessage, PopopxToastTone.Success) },
            inProgress = inProgress,
          )
        },
        modifier = Modifier.weight(1f),
        icon = MR.images.ic_check,
        enabled = engineReady,
        loading = inProgress.value,
      )
      PopopxSecondaryButton(
        text = stringResource(MR.strings.contacts_accept_anon),
        onClick = {
          acceptContactRequest(
            chat.remoteHostId,
            incognito = true,
            contactRequestId,
            isCurrentUser = true,
            chatModel = chatModel,
            close = { toast.show(acceptedAnonMessage, PopopxToastTone.Success) },
            inProgress = inProgress,
          )
        },
        modifier = Modifier.weight(1f),
        icon = MR.images.ic_visibility_off,
        enabled = engineReady && !inProgress.value,
      )
      PopopxSecondaryButton(
        text = stringResource(MR.strings.contacts_reject),
        onClick = {
          rejectContactRequest(chat.remoteHostId, contactRequestId, chatModel)
          toast.show(rejectedMessage, PopopxToastTone.Info)
        },
        modifier = Modifier.weight(1f),
        icon = MR.images.ic_close,
        enabled = engineReady && !inProgress.value,
      )
    }
  }
}

/** One Cabin pairing invitation. Read-only on this build — see the file header. */
@Composable
private fun PopopxMeshPairingRow(request: chat.popopx.common.views.cabin.PopopxCabinPairingRequest) {
  Row(
    Modifier
      .fillMaxWidth()
      .padding(vertical = PopopxSpace.s),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Box(
      Modifier
        .size(PopopxSize.iconBadge)
        .background(PopopxMesh.copy(alpha = PopopxAlpha.wash), RoundedCornerShape(PopopxRadiusChip)),
      contentAlignment = Alignment.Center
    ) {
      Icon(
        painterResource(MR.images.ic_wifi_tethering),
        null,
        Modifier.size(PopopxSize.iconL),
        tint = PopopxMeshInk,
      )
    }
    Spacer(Modifier.width(PopopxSpace.s))
    Column(Modifier.weight(1f)) {
      Text(
        stringResource(MR.strings.contacts_mesh_peer_format, request.meshPublicKeyHex.take(8)),
        style = PopopxTypeScale.body,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colors.onSurface,
      )
      Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
          painterResource(MR.images.ic_schedule),
          null,
          Modifier.size(12.dp),
          tint = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
        Spacer(Modifier.width(PopopxSpace.xxs))
        Text(
          getTimestampText(Instant.fromEpochMilliseconds(request.receivedAtMillis)),
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
      }
    }
  }
}

// // MARK: - Groups page (`PopopxGroupsPage`)

@Composable
private fun PopopxGroupsPage() {
  AppBarTitle(stringResource(MR.strings.contacts_groups_title))
  ColumnWithScrollBar(Modifier.fillMaxSize()) {
    Column(
      Modifier
        .padding(horizontal = PopopxSpace.m)
        .padding(top = PopopxSpace.s, bottom = PopopxSpace.xxl),
      verticalArrangement = Arrangement.spacedBy(PopopxSpace.l),
    ) {
      val rows = chatModel.chats.value
        .filter { !popopxHiddenChat(it) }
        .mapNotNull { chat ->
          val info = chat.chatInfo
          val group = info.groupInfo_ ?: return@mapNotNull null
          if (!info.isChannel && group.businessChat == null && group.membership.memberCurrent) {
            chat to group.isOwner
          } else null
        }
      if (rows.isEmpty()) {
        PopopxSection {
          PopopxEmptyRow(
            title = stringResource(MR.strings.contacts_groups_note_empty),
            note = stringResource(MR.strings.contacts_groups_empty_note),
          )
        }
      } else {
        PopopxSection(
          title = stringResource(MR.strings.contacts_groups_owned),
          footnote = stringResource(MR.strings.contacts_groups_section_footnote),
        ) {
          PopopxGroupsRows(rows.filter { it.second })
        }
        PopopxSection(
          title = stringResource(MR.strings.contacts_groups_joined),
          footnote = stringResource(MR.strings.contacts_groups_section_footnote),
        ) {
          PopopxGroupsRows(rows.filterNot { it.second })
        }
      }
      PopopxPrimaryButton(
        text = stringResource(MR.strings.contacts_create_group),
        onClick = {
          ModalManager.start.showCustomModal { close ->
            AddGroupView(chatModel, chatModel.currentRemoteHost.value, close) {
              ModalManager.start.closeModals()
            }
          }
        },
        icon = MR.images.ic_add_group,
      )
    }
  }
}

@Composable
private fun PopopxGroupsRows(rows: List<Pair<Chat, Boolean>>) {
  if (rows.isEmpty()) {
    PopopxEmptyRow(
      title = stringResource(MR.strings.contacts_groups_none_title),
      note = stringResource(MR.strings.contacts_groups_none_note),
    )
  } else {
    Column {
      rows.forEachIndexed { index, row ->
        PopopxContactRow(row.first, showAnonymousTag = true) {
          ModalManager.start.closeModals()
          chatModel.chatId.value = row.first.id
        }
        if (index != rows.lastIndex) PopopxContactDivider(inset = PopopxSize.control + PopopxSpace.s)
      }
    }
  }
}

// // MARK: - Channels page (`PopopxChannelsPage`)

@Composable
private fun PopopxChannelsPage() {
  val showPreviews by chatModel.controller.appPrefs.privacyShowChatPreviews.state
  AppBarTitle(stringResource(MR.strings.contacts_channels_title))
  ColumnWithScrollBar(Modifier.fillMaxSize()) {
    Column(
      Modifier
        .padding(horizontal = PopopxSpace.m)
        .padding(top = PopopxSpace.s, bottom = PopopxSpace.xxl),
      verticalArrangement = Arrangement.spacedBy(PopopxSpace.l),
    ) {
      val channels = chatModel.chats.value.filter { popopxChannelChat(it) }
      if (channels.isEmpty()) {
        PopopxSection {
          PopopxEmptyRow(
            title = stringResource(MR.strings.contacts_channels_note_empty),
            note = stringResource(MR.strings.contacts_channels_empty_note),
          )
        }
      } else {
        PopopxSection(title = stringResource(MR.strings.contacts_channels_title)) {
          Column {
            channels.forEachIndexed { index, chat ->
              PopopxChannelRow(chat, showPreviews) {
                ModalManager.start.closeModals()
                chatModel.chatId.value = chat.id
              }
              if (index != channels.lastIndex) PopopxContactDivider(inset = PopopxSize.control + PopopxSpace.s)
            }
          }
        }
      }
      PopopxSecondaryButton(
        text = stringResource(MR.strings.contacts_join_channel),
        onClick = {
          ModalManager.start.showModalCloseable(endButtons = { AddContactLearnMoreButton() }) { _ ->
            NewChatView(
              chatModel.currentRemoteHost.value,
              NewChatOption.CONNECT,
              showQRCodeScanner = appPlatform.isAndroid,
              close = { ModalManager.start.closeModals() },
            )
          }
        },
        icon = MR.images.ic_qr_code_scanner,
      )
    }
  }
}

/** One channel row (`PopopxChannelRow`, PopopxContactsView.swift:1500-1580). */
@Composable
private fun PopopxChannelRow(chat: Chat, showsPreview: Boolean, onOpen: () -> Unit) {
  val stats = chat.chatStats
  val item = chat.chatItems.lastOrNull()
  val activity = if (!showsPreview) null else item?.text?.trim()?.ifEmpty {
    stringResource(MR.strings.contacts_channel_no_activity)
  } ?: stringResource(MR.strings.contacts_channel_no_activity)
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = PopopxSize.hitTarget)
      .clickable(role = Role.Button, onClick = onOpen)
      .padding(vertical = PopopxSpace.s),
    verticalAlignment = Alignment.CenterVertically
  ) {
    PopopxContactAvatar(chat, PopopxSize.control, icon = MR.images.ic_wifi_tethering)
    Spacer(Modifier.width(PopopxSpace.s))
    Column(Modifier.weight(1f)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
          painterResource(MR.images.ic_wifi_tethering),
          null,
          Modifier.size(PopopxSize.iconM),
          tint = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
        Spacer(Modifier.width(PopopxSpace.xxs))
        Text(
          chat.chatInfo.chatViewName,
          style = PopopxTypeScale.body,
          fontWeight = FontWeight.SemiBold,
          color = MaterialTheme.colors.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(PopopxSpace.xs))
        Text(
          getTimestampText(item?.meta?.itemTs ?: chat.chatInfo.chatTs),
          style = PopopxTypeScale.metricSmall,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
      }
      if (activity != null) {
        Text(
          activity,
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
    Spacer(Modifier.width(PopopxSpace.xs))
    if (stats.unreadCount > 0 || stats.unreadChat) {
      PopopxUnreadPill(if (stats.unreadCount > 0) stats.unreadCount else 1)
    }
  }
}

// // MARK: - Service accounts page (`PopopxServiceAccountsPage`)

@Composable
private fun PopopxServiceAccountsPage() {
  val toast = LocalPopopxToast.current
  val scope = rememberCoroutineScope()
  val showPreviews by chatModel.controller.appPrefs.privacyShowChatPreviews.state
  var unfollowing by remember { mutableStateOf<Chat?>(null) }
  val unfollowedMessage = stringResource(MR.strings.contacts_unfollowed_toast)
  AppBarTitle(stringResource(MR.strings.contacts_service_accounts_title))
  ColumnWithScrollBar(Modifier.fillMaxSize()) {
    Column(
      Modifier
        .padding(horizontal = PopopxSpace.m)
        .padding(top = PopopxSpace.s, bottom = PopopxSpace.xxl),
      verticalArrangement = Arrangement.spacedBy(PopopxSpace.l),
    ) {
      val accounts = chatModel.chats.value.filter { popopxServiceAccountChat(it) }
      if (accounts.isEmpty()) {
        PopopxSection {
          PopopxEmptyRow(
            title = stringResource(MR.strings.contacts_sa_page_empty_title),
            note = stringResource(MR.strings.contacts_sa_page_empty_note),
          )
        }
      } else {
        PopopxSection(
          title = stringResource(MR.strings.contacts_sa_section),
          footnote = stringResource(MR.strings.contacts_sa_section_footnote),
        ) {
          Column {
            accounts.forEachIndexed { index, chat ->
              PopopxServiceAccountRow(chat, showPreviews, unfollow = { unfollowing = chat }) {
                ModalManager.start.closeModals()
                chatModel.chatId.value = chat.id
              }
              if (index != accounts.lastIndex) PopopxContactDivider(inset = PopopxSize.control + PopopxSpace.s)
            }
          }
        }
      }
    }
  }
  val target = unfollowing
  if (target != null) {
    AlertDialog(
      onDismissRequest = { unfollowing = null },
      title = { Text(stringResource(MR.strings.contacts_unfollow_title)) },
      text = { Text(stringResource(MR.strings.contacts_unfollow_note)) },
      confirmButton = {
        TextButton(onClick = {
          unfollowing = null
          scope.launch {
            withBGApi { chatModel.controller.deleteChat(target) }
            toast.show(unfollowedMessage, PopopxToastTone.Success)
          }
        }) {
          Text(stringResource(MR.strings.contacts_unfollow), color = PopopxDangerFill)
        }
      },
      dismissButton = {
        TextButton(onClick = { unfollowing = null }) {
          Text(stringResource(MR.strings.contacts_unfollow_keep))
        }
      },
    )
  }
}

/** One service-account row (`PopopxServiceAccountRow`), with the Unfollow context menu. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PopopxServiceAccountRow(chat: Chat, showsPreview: Boolean, unfollow: () -> Unit, onOpen: () -> Unit) {
  val stats = chat.chatStats
  val item = chat.chatItems.lastOrNull()
  val activity = if (!showsPreview) null else item?.text?.trim()?.ifEmpty {
    stringResource(MR.strings.contacts_sa_no_activity)
  } ?: stringResource(MR.strings.contacts_sa_no_activity)
  var menuExpanded by remember { mutableStateOf(false) }
  Box {
    Row(
      Modifier
        .fillMaxWidth()
        .heightIn(min = PopopxSize.control)
        .combinedClickable(
          role = Role.Button,
          onClick = onOpen,
          onLongClick = { menuExpanded = true },
        )
        .padding(vertical = PopopxSpace.s),
      verticalAlignment = Alignment.CenterVertically
    ) {
      PopopxContactAvatar(chat, PopopxSize.control, icon = MR.images.ic_work_filled)
      Spacer(Modifier.width(PopopxSpace.s))
      Column(Modifier.weight(1f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Icon(
            painterResource(MR.images.ic_work_filled),
            null,
            Modifier.size(PopopxSize.iconM),
            tint = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          )
          Spacer(Modifier.width(PopopxSpace.xxs))
          Text(
            chat.chatInfo.chatViewName,
            style = PopopxTypeScale.body,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
          )
          Spacer(Modifier.width(PopopxSpace.xs))
          Text(
            getTimestampText(item?.meta?.itemTs ?: chat.chatInfo.chatTs),
            style = PopopxTypeScale.metricSmall,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          )
        }
        if (activity != null) {
          Text(
            activity,
            style = PopopxTypeScale.caption,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
      Spacer(Modifier.width(PopopxSpace.xs))
      if (stats.unreadCount > 0 || stats.unreadChat) {
        PopopxUnreadPill(if (stats.unreadCount > 0) stats.unreadCount else 1)
      }
    }
    DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
      DropdownMenuItem(onClick = {
        menuExpanded = false
        unfollow()
      }) {
        Icon(
          painterResource(MR.images.ic_person_off),
          null,
          Modifier.size(PopopxSize.iconL),
          tint = PopopxDangerFill,
        )
        Spacer(Modifier.width(PopopxSpace.xs))
        Text(stringResource(MR.strings.contacts_unfollow), color = PopopxDangerFill)
      }
    }
  }
}

// // MARK: - Group-by-anonymous-identity sheet (`PopopxIdentitySheet`)

@Composable
private fun PopopxContactsIdentitySheet(
  grouping: PopopxIdentityGrouping,
  contactChats: List<Chat>,
  onGrouping: (PopopxIdentityGrouping) -> Unit,
  close: () -> Unit,
) {
  val toast = LocalPopopxToast.current
  val scope = rememberCoroutineScope()
  var switchingUserId by remember { mutableStateOf<Long?>(null) }
  val switchedPattern = stringResource(MR.strings.contacts_identity_switched_format, "%1\$s")
  val switchFailedMessage = stringResource(MR.strings.contacts_identity_switch_failed)
  val engineNotReadyMessage = stringResource(MR.strings.contacts_engine_not_ready)
  AppBarTitle(stringResource(MR.strings.contacts_identities_title))
  ColumnWithScrollBar(Modifier.fillMaxSize()) {
    Column(
      Modifier
        .padding(horizontal = PopopxSpace.m)
        .padding(top = PopopxSpace.s, bottom = PopopxSpace.xxl),
      verticalArrangement = Arrangement.spacedBy(PopopxSpace.l),
    ) {
      val identities = chatModel.users.filter { !it.user.hidden }
      PopopxSection(
        title = stringResource(MR.strings.contacts_identity_list_title),
        footnote = stringResource(MR.strings.contacts_identity_hidden_note),
      ) {
        if (identities.isEmpty()) {
          PopopxEmptyRow(
            title = stringResource(MR.strings.contacts_identity_empty_title),
            note = stringResource(MR.strings.contacts_identity_empty_note),
          )
        } else {
          Column {
            identities.forEachIndexed { index, info ->
              PopopxIdentityRow(
                info = info,
                unread = popopxIdentityUnread(info),
                isActive = info.user.activeUser,
                busy = switchingUserId == info.user.userId,
                onClick = {
                  if (!info.user.activeUser && switchingUserId == null) {
                    if (chatModel.chatRunning.value != true) {
                      toast.show(engineNotReadyMessage, PopopxToastTone.Warning)
                      return@PopopxIdentityRow
                    }
                    switchingUserId = info.user.userId
                    scope.launch {
                      try {
                        withBGApi {
                          chatModel.controller.changeActiveUser(info.user.remoteHostId, info.user.userId, null)
                        }
                        toast.show(switchedPattern.replace("%1\$s", info.user.displayName), PopopxToastTone.Success)
                        switchingUserId = null
                        close()
                      } catch (_: Exception) {
                        switchingUserId = null
                        toast.show(switchFailedMessage, PopopxToastTone.Warning)
                      }
                    }
                  }
                },
              )
              if (index != identities.lastIndex) PopopxContactDivider(inset = PopopxSize.control + PopopxSpace.s)
            }
          }
        }
      }
      PopopxSection(
        title = stringResource(MR.strings.contacts_grouping_title),
        footnote = stringResource(MR.strings.contacts_grouping_footnote),
      ) {
        Column {
          PopopxIdentityGrouping.entries.forEachIndexed { index, choice ->
            val count = when (choice) {
              PopopxIdentityGrouping.ALL -> contactChats.size
              PopopxIdentityGrouping.MAIN -> contactChats.count { !it.chatInfo.incognito }
              PopopxIdentityGrouping.ANON -> contactChats.count { it.chatInfo.incognito }
            }
            PopopxPickerRow(
              label = choice.label(),
              value = stringResource(MR.strings.contacts_grouping_count_format, count),
              icon = MR.images.ic_check_circle,
              onClick = { onGrouping(choice) },
              tint = if (choice == grouping) PopopxBrand else PopopxLabelHint,
            )
            if (index != PopopxIdentityGrouping.entries.lastIndex) PopopxContactDivider(inset = 0.dp)
          }
        }
      }
      PopopxSecondaryButton(
        text = stringResource(MR.strings.contacts_done),
        onClick = close,
      )
    }
  }
}

/** The unread definition `ChatModel.totalUnreadCountForAllUsers()` uses in both places it appears. */
@Composable
private fun popopxIdentityUnread(info: UserInfo): Int {
  if (!info.user.activeUser) return info.unreadCount
  var unread = 0
  chatModel.chats.value.forEach { chat ->
    if (popopxHiddenChat(chat)) return@forEach
    when (chat.chatInfo.chatSettings?.enableNtfs) {
      MsgFilter.All -> unread += chat.chatStats.unreadCount
      MsgFilter.Mentions -> unread += chat.chatStats.unreadMentions
      else -> {}
    }
  }
  return unread
}

@Composable
private fun PopopxIdentityRow(
  info: UserInfo,
  unread: Int,
  isActive: Boolean,
  busy: Boolean,
  onClick: () -> Unit,
) {
  val shape = RoundedCornerShape(PopopxRadiusChip)
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = PopopxSize.hitTarget)
      .clickable(enabled = !busy, role = Role.Button, onClick = onClick)
      .padding(vertical = PopopxSpace.s),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Box(
      Modifier
        .size(PopopxSize.control)
        .clip(shape)
        .background(PopopxSurface)
        .border(if (isActive) PopopxSize.stroke else PopopxSize.hairline, if (isActive) PopopxBrand else PopopxHairlineInner, shape),
      contentAlignment = Alignment.Center
    ) {
      ProfileImage(PopopxSize.control, info.user.image, color = PopopxBrand)
    }
    Spacer(Modifier.width(PopopxSpace.s))
    Column(Modifier.weight(1f)) {
      Text(
        info.user.displayName,
        style = PopopxTypeScale.body,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colors.onSurface,
      )
      Text(
        stringResource(if (isActive) MR.strings.contacts_identity_active else MR.strings.contacts_identity_switch_note),
        style = PopopxTypeScale.caption,
        color = if (isActive) PopopxBrand else MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      )
    }
    Spacer(Modifier.width(PopopxSpace.xs))
    if (busy) {
      CircularProgressIndicator(
        Modifier.size(PopopxSize.iconL),
        color = PopopxBrand,
        strokeWidth = 2.dp,
      )
    } else if (unread > 0) {
      PopopxUnreadPill(unread)
    }
  }
}

/** `PopopxEmptyRow` (PopopxContactsView.swift:1173-1191): a title + note inside a section card. */
@Composable
internal fun PopopxEmptyRow(title: String, note: String) {
  Column(Modifier.fillMaxWidth().padding(vertical = PopopxSpace.xs)) {
    Text(title, style = PopopxTypeScale.body, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colors.onSurface)
    Text(
      note,
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
  }
}
