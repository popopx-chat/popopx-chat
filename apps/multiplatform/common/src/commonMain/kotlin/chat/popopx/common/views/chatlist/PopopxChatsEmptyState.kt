package chat.popopx.common.views.chatlist

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import chat.popopx.common.mesh.PopopxMeshConfig
import chat.popopx.common.ui.components.PopopxCard
import chat.popopx.common.ui.theme.PopopxHairlineInner
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource

// `PopopxChatsEmptyState` (apps/ios/Shared/Features/Chats/ChatsListView.swift:2081-2145): a leading-
// aligned card — 17sp title over a 13sp meta line, 8dp apart, 16dp inner padding, hairlineInner stroke.
// The copy answers "why is it empty" in the iOS order: search → no chats at all → the selected list has
// nothing in it → the route capsule's own explanation. The mesh "loading bindings" tier is skipped:
// this port has no identity-binding store, so bindings are always resolved (the route never matches).
@Composable
internal fun PopopxChatsEmptyState(
  searching: Boolean,
  query: String,
  hasAnyChat: Boolean,
  filter: PopopxChatFilter,
  listScoped: Int?,
  fuseOn: Boolean,
  radioUsable: Boolean,
) {
  val title = when {
    searching -> stringResource(MR.strings.chats_empty_search_title)
    !hasAnyChat -> stringResource(MR.strings.chats_empty_none_title)
    else -> stringResource(MR.strings.chats_empty_filtered_title)
  }
  val detail = when {
    searching -> stringResource(MR.strings.chats_empty_search_detail, query)
    !hasAnyChat -> stringResource(MR.strings.chats_empty_none_detail)
    listScoped == 0 -> stringResource(MR.strings.chats_empty_list_detail)
    filter == PopopxChatFilter.ALL -> stringResource(MR.strings.chats_empty_all_detail)
    filter == PopopxChatFilter.ONLINE -> stringResource(MR.strings.chats_empty_online_detail)
    filter == PopopxChatFilter.CHANNEL -> stringResource(MR.strings.chats_empty_channel_detail)
    !fuseOn -> stringResource(MR.strings.chats_empty_mesh_fuse_off_detail)
    !radioUsable -> stringResource(MR.strings.chats_empty_mesh_radio_off_detail)
    else -> stringResource(MR.strings.chats_empty_mesh_detail, PopopxMeshConfig.default.fragmentRelayTtlCap)
  }
  PopopxCard(border = BorderStroke(PopopxSize.hairline, PopopxHairlineInner)) {
    Text(title, style = PopopxTypeScale.headline, color = MaterialTheme.colors.onBackground)
    Spacer(Modifier.height(PopopxSpace.xs))
    Text(detail, style = PopopxTypeScale.subheadline, color = MaterialTheme.colors.secondary)
  }
}
