package chat.popopx.common.views.chatlist

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.DropdownMenu
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.foundation.LocalIndication
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.popopx.common.mesh.PopopxBridgeIncomingStatus
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxCanvas
import chat.popopx.common.ui.theme.PopopxLabelHint
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.chat.item.ReactionIcon
import chat.popopx.common.views.chat.rememberPopopxBridgeIncomingStatus
import chat.popopx.common.views.helpers.fontSizeSqrtMultiplier
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource

// `PopopxChatFilter` / `PopopxRowChannel` / `PopopxChatFilterBar` (apps/ios/Shared/Features/Chats/
// ChatsListView.swift:102-129, 894-1157): the route axis on top of the list — All / Online encrypted /
// Cabin offline / Channels capsules with counts, the Lists menu, and the create-list plus.
//
// Android degrades one tier honestly: there is no mesh identity-binding store on this port, so no row
// can ever be "Cabin offline" — that capsule counts 0 and its filter matches nothing, instead of the
// iOS antenna badge. `PopopxChannelRowBadge` therefore only draws the two reachable states.

enum class PopopxChatFilter { ALL, ONLINE, MESH_OFFLINE, CHANNEL }

sealed interface PopopxRowChannel {
  data object Smp : PopopxRowChannel
  data object Unreachable : PopopxRowChannel
  data object None : PopopxRowChannel
}

fun popopxRowChannel(chat: Chat): PopopxRowChannel = when (val cInfo = chat.chatInfo) {
  is ChatInfo.Direct -> if (cInfo.sndReady) PopopxRowChannel.Smp else PopopxRowChannel.Unreachable
  is ChatInfo.Group -> if (cInfo.sndReady) PopopxRowChannel.Smp else PopopxRowChannel.Unreachable
  else -> PopopxRowChannel.None
}

fun popopxChatFilterMatches(filter: PopopxChatFilter, chat: Chat): Boolean = when (filter) {
  PopopxChatFilter.ALL -> true
  PopopxChatFilter.ONLINE -> popopxRowChannel(chat) == PopopxRowChannel.Smp
  PopopxChatFilter.MESH_OFFLINE -> false
  PopopxChatFilter.CHANNEL -> chat.chatInfo.isChannel
}

/** `PopopxListOption` (ChatsListView.swift:138-152): one row of the Lists menu. */
data class PopopxListOption(
  val filter: ActiveFilter?,
  val title: String,
  val emoji: String?,
  val count: Int?,
)

@Composable
internal fun PopopxChatFilterBar(
  selection: PopopxChatFilter,
  onSelect: (PopopxChatFilter) -> Unit,
  channelCounts: Map<PopopxChatFilter, Int>,
  lists: List<PopopxListOption>,
  listSelection: ActiveFilter?,
  onSelectList: (ActiveFilter?) -> Unit,
  onCreateList: () -> Unit,
  rhId: Long?,
  hasUserLists: Boolean,
  // `onSearch` (`ChatsListView.swift:909-912`): the search entry pinned at the end of the row, not
  // drawn when nil. Deliberately kept out of the horizontal scroll area so it is reachable whatever
  // capsule is scrolled to; the dissolve mask stays on the scroll area's own frame, so the pinned
  // magnifier is never dimmed.
  onSearch: (() -> Unit)? = null,
) {
  val canvas = PopopxCanvas
  Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Box(
      Modifier
        .weight(1f)
        .drawWithContent {
          drawContent()
          // Symmetric edge-dissolve, the mask iOS puts over the capsule strip: content fades into the
          // canvas on both sides instead of ending on a hard cut.
          val edge = 24.dp.toPx()
          drawRect(
            Brush.horizontalGradient(0f to canvas, 1f to Color.Transparent, startX = 0f, endX = edge),
            size = Size(edge, size.height)
          )
          drawRect(
            Brush.horizontalGradient(0f to Color.Transparent, 1f to canvas, startX = size.width - edge, endX = size.width),
            topLeft = Offset(size.width - edge, 0f),
            size = Size(edge, size.height)
          )
        }
    ) {
      Row(
        Modifier
          .horizontalScroll(rememberScrollState())
          .padding(start = PopopxSpace.gutter, end = if (onSearch == null) PopopxSpace.gutter else PopopxSpace.xs, top = PopopxSpace.xxs, bottom = PopopxSpace.xxs),
        horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        PopopxChatFilter.entries.forEach { filter ->
          val title = when (filter) {
            PopopxChatFilter.ALL -> stringResource(MR.strings.chat_list_all)
            PopopxChatFilter.ONLINE -> stringResource(MR.strings.chat_filter_online)
            PopopxChatFilter.MESH_OFFLINE -> stringResource(MR.strings.chat_filter_mesh_offline)
            PopopxChatFilter.CHANNEL -> stringResource(MR.strings.chat_list_channels)
          }
          PopopxCapsule(
            title = title,
            count = channelCounts[filter] ?: 0,
            selected = selection == filter,
            onClick = { onSelect(filter) }
          )
        }
        PopopxListsMenuCapsule(
          lists = lists,
          listSelection = listSelection,
          onSelectList = onSelectList,
          rhId = rhId,
          hasUserLists = hasUserLists,
        )
        PopopxCreateListCapsule(onCreateList)
      }
    }
    if (onSearch != null) {
      Box(
        Modifier
          .padding(end = PopopxSpace.gutter - PopopxSpace.xxs)
          .size(PopopxSize.control)
          .clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = LocalIndication.current,
            onClick = onSearch
          ),
        contentAlignment = Alignment.Center
      ) {
        Icon(
          painterResource(MR.images.ic_search),
          stringResource(MR.strings.search_verb),
          Modifier.size(22.dp * fontSizeSqrtMultiplier),
          tint = MaterialTheme.colors.secondary
        )
      }
    }
  }
}

/** `capsule(_:)` (ChatsListView.swift:938-990): selected = brand fill, idle = card with a hint hairline. */
@Composable
private fun PopopxCapsule(
  title: String,
  count: Int?,
  selected: Boolean,
  onClick: () -> Unit,
) {
  val haptics = LocalHapticFeedback.current
  Row(
    Modifier
      .height(PopopxSize.control)
      .clip(CircleShape)
      .then(
        if (selected) {
          Modifier.background(PopopxBrand)
        } else {
          Modifier.background(PopopxSurface).border(PopopxSize.hairline, PopopxLabelHint, CircleShape)
        }
      )
      .combinedClickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = LocalIndication.current,
        onClick = {
          // iOS fires the selection haptic only when the tap really changes the selection.
          if (!selected) {
            haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
            onClick()
          }
        },
      )
      .padding(horizontal = PopopxSpace.m),
    horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    val ink = if (selected) PopopxOnBrand else MaterialTheme.colors.onBackground
    Text(
      title,
      style = PopopxTypeScale.callout.copy(fontWeight = FontWeight.Medium),
      color = ink,
      maxLines = 1,
    )
    if (count != null) {
      Text(
        "$count",
        style = PopopxTypeScale.metricSmall,
        color = ink.copy(alpha = if (selected) 1f else 0.7f),
        maxLines = 1,
      )
    }
  }
}

/**
 * `listsMenu()` (ChatsListView.swift:1005-1075): the capsule names the active list, the menu holds the
 * All / Unread rows and every user list with its count. User lists keep their manage sheet reachable
 * from here: long-press an active custom list opens the same edit / delete / reorder menu the old tag
 * chips carried, since the chips themselves are gone.
 */
@Composable
private fun PopopxListsMenuCapsule(
  lists: List<PopopxListOption>,
  listSelection: ActiveFilter?,
  onSelectList: (ActiveFilter?) -> Unit,
  rhId: Long?,
  hasUserLists: Boolean,
) {
  var expanded by remember { mutableStateOf(false) }
  val showMenu = rememberSaveable { mutableStateOf(false) }
  val saving = remember { mutableStateOf(false) }
  val active = lists.firstOrNull { it.filter == listSelection }
  val activeUserTag = (listSelection as? ActiveFilter.UserTag)?.tag
  val label = active?.title ?: stringResource(MR.strings.chats_filter_lists)

  Box {
    Row(
      Modifier
        .height(PopopxSize.control)
        .clip(CircleShape)
        .then(
          if (active != null) {
            Modifier.background(PopopxBrand)
          } else {
            Modifier.background(PopopxSurface).border(PopopxSize.hairline, PopopxLabelHint, CircleShape)
          }
        )
        .combinedClickable(
          interactionSource = remember { MutableInteractionSource() },
          indication = LocalIndication.current,
          onClick = { expanded = true },
          onLongClick = { if (activeUserTag != null) showMenu.value = true },
        )
        .padding(horizontal = PopopxSpace.m),
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xxs),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      val ink = if (active != null) PopopxOnBrand else MaterialTheme.colors.onBackground
      when {
        active?.emoji != null -> ReactionIcon(active.emoji, fontSize = 14.sp)
        active != null -> Icon(painterResource(MR.images.ic_label_filled), null, Modifier.size(PopopxSize.iconM), tint = ink)
        else -> Icon(painterResource(MR.images.ic_filter_list), null, Modifier.size(PopopxSize.iconM), tint = ink)
      }
      Text(
        clampedListName(label),
        style = PopopxTypeScale.callout.copy(fontWeight = FontWeight.Medium),
        color = ink,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      if (active?.count != null) {
        Text("${active.count}", style = PopopxTypeScale.metricSmall, color = ink.copy(alpha = 1f), maxLines = 1)
      }
    }
    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
      lists.forEach { option ->
        DropdownMenuItem(onClick = {
          expanded = false
          onSelectList(option.filter)
        }) {
          when {
            option.filter == listSelection ->
              Icon(painterResource(MR.images.ic_done_filled), null, Modifier.size(PopopxSize.iconL), tint = MaterialTheme.colors.onBackground)
            option.emoji != null -> ReactionIcon(option.emoji, fontSize = 14.sp)
            else ->
              Icon(painterResource(MR.images.ic_label), null, Modifier.size(PopopxSize.iconL), tint = MaterialTheme.colors.onBackground)
          }
          Spacer(Modifier.width(PopopxSpace.s))
          Text(
            if (option.count != null) "${option.title} · ${option.count}" else option.title,
            style = PopopxTypeScale.body,
            color = MaterialTheme.colors.onBackground,
          )
        }
      }
      if (!hasUserLists) {
        DropdownMenuItem(onClick = { expanded = false }, enabled = false) {
          Text(
            stringResource(MR.strings.chats_filter_no_lists_hint),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.secondary,
          )
        }
      }
    }
    if (activeUserTag != null) {
      TagsDropdownMenu(rhId, activeUserTag, showMenu, saving)
    }
  }
}

/** `createListButton` (ChatsListView.swift:1077-1091): a bare 44dp plus, card fill with a hint hairline. */
@Composable
private fun PopopxCreateListCapsule(onCreateList: () -> Unit) {
  Box(
    Modifier
      .size(PopopxSize.control)
      .clip(CircleShape)
      .background(PopopxSurface)
      .border(PopopxSize.hairline, PopopxLabelHint, CircleShape)
      .combinedClickable(
        interactionSource = remember { MutableInteractionSource() },
        indication = LocalIndication.current,
        onClick = onCreateList,
      ),
    contentAlignment = Alignment.Center,
  ) {
    Icon(
      painterResource(MR.images.ic_add),
      stringResource(MR.strings.create_list),
      Modifier.size(PopopxSize.iconL),
      tint = MaterialTheme.colors.onBackground,
    )
  }
}

/** `PopopxChannelBadge` (ChatsListView.swift:1997-2045), reduced to the two states this port can reach. */
@Composable
internal fun PopopxChannelRowBadge(chat: Chat) {
  val contactId = (chat.chatInfo as? ChatInfo.Direct)?.contact?.contactId
  val bridgeStatus = rememberPopopxBridgeIncomingStatus(contactId)
  if (bridgeStatus != null) {
    when (bridgeStatus) {
      PopopxBridgeIncomingStatus.RelayReachable ->
        Text(
          stringResource(MR.strings.bridge_reply_beacon_reachable),
          style = PopopxTypeScale.micro,
          color = PopopxBrand,
          maxLines = 1,
        )
      PopopxBridgeIncomingStatus.BeaconExpired ->
        Text(
          stringResource(MR.strings.bridge_reply_beacon_expired),
          style = PopopxTypeScale.micro,
          color = MaterialTheme.colors.secondary,
          maxLines = 1,
        )
      PopopxBridgeIncomingStatus.AwaitingBeacon -> {}
    }
  } else {
    when (popopxRowChannel(chat)) {
      PopopxRowChannel.Smp ->
        Icon(
          painterResource(MR.images.ic_lock_filled),
          stringResource(MR.strings.channel_badge_smp),
          Modifier.size(PopopxSize.iconXs),
          tint = PopopxBrand,
        )
      PopopxRowChannel.Unreachable ->
        Text(
          stringResource(MR.strings.channel_badge_unreachable),
          style = PopopxTypeScale.micro,
          color = MaterialTheme.colors.secondary,
          maxLines = 1,
        )
      PopopxRowChannel.None -> {}
    }
  }
}

private fun clampedListName(name: String): String = if (name.length <= 12) name else name.take(12) + "…"
