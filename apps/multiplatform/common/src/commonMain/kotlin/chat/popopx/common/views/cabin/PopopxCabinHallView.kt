package chat.popopx.common.views.cabin

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.DropdownMenu
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import chat.popopx.common.mesh.PopopxMeshKillSwitch
import chat.popopx.common.mesh.PopopxMeshNicknameStore
import chat.popopx.common.mesh.PopopxMeshPeer
import chat.popopx.common.mesh.PopopxMeshSendError
import chat.popopx.common.mesh.PopopxMeshSendFailure
import chat.popopx.common.mesh.meshHex
import chat.popopx.common.mesh.rememberPopopxMeshTurnOn
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.showToast
import chat.popopx.common.ui.components.PopopxCard
import chat.popopx.common.ui.components.PopopxDivider
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxFieldSurface
import chat.popopx.common.ui.theme.PopopxMeshInk
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.DefaultBasicTextField
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

// `PopopxCabinHallView` of `apps/ios/Shared/Features/Cabin/PopopxCabinView.swift:1841-2202`: the whole
// "#Cabin Hall" screen — the complete broadcast stream, this device's temporary nickname, and the broadcast
// input. The top-right "discovery mode" mounts the root page's own nearby card (`PopopxCabinNearbyCard`),
// the same view with the same peers, rather than a second list.
//
// Presenting it as the app's full-screen modal keeps the iOS shape: it is a pushed page with its own top
// bar, not a section of the Cabin tab. The composer is pinned below the scroll area, so the keyboard rises
// against it the way it does on the main chat page.
//
// Deliberately absent on Android, and said rather than faked: the speaker menu's "send a friend request"
// action. This engine relays PAIRING_REQUEST frames but exposes no pairing state or send call, so the menu
// offers the one offline action that exists — the private chat — and nothing that cannot happen.

fun showPopopxCabinHall() {
  // Read by both the top-bar chip and the content, so the chip *is* the discovery state and the page does
  // not keep a second copy of it.
  val showsDiscovery = mutableStateOf(false)
  ModalManager.start.showModalCloseable(
    cardScreen = true,
    endButtons = {
      CabinDiscoveryChip(showsDiscovery.value) { showsDiscovery.value = !showsDiscovery.value }
    },
  ) {
    PopopxCabinHallView(showsDiscovery)
  }
}

@Composable
private fun PopopxCabinHallView(showsDiscovery: MutableState<Boolean>) {
  val store = PopopxCabinStore.shared
  val fuse = PopopxMeshKillSwitch.shared
  val uiScope = rememberCoroutineScope()

  val enabled by fuse.isEnabled.collectAsState()
  val radio by store.radioState.collectAsState()
  val peers by store.peers.collectAsState()
  val posts by store.broadcasts.collectAsState()
  val nickname by fuse.nickname.collectAsState()
  // The engine's live held-for-forwarding queue depth: the 「待转发」 line below states this, so the
  // line clears itself when the flush empties the queue instead of outliving it.
  val heldDepth by store.pendingForwardDepth.collectAsState()
  // Same rule as the root screen: until a Cabin name is saved, the field carries the Messages profile's
  // name, and a rename while the mesh runs re-announces this node under it.
  val profileNickname = PopopxMeshNicknameStore.clamped(chatModel.currentUser.value?.displayName)
  val shownNickname = nickname ?: profileNickname
  LaunchedEffect(profileNickname) { fuse.followProfileName() }

  // The same pre-flight-then-fuse funnel every other way on uses.
  val requestTurnOn = rememberPopopxMeshTurnOn(fuse)

  var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }
  LaunchedEffect(Unit) {
    while (true) {
      delay(2_000)
      nowMillis = System.currentTimeMillis()
    }
  }

  val draft = rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }
  var sending by remember { mutableStateOf(false) }
  var failure by remember { mutableStateOf<PopopxMeshSendFailure?>(null) }
  val nicknameDraft = rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(shownNickname ?: PopopxMeshNicknameStore.DEFAULT_NICKNAME)) }
  // A save replaces the draft with the clamped value the fuse actually stored, so the field never shows a
  // name the mesh did not take.
  LaunchedEffect(shownNickname) { nicknameDraft.value = TextFieldValue(shownNickname ?: PopopxMeshNicknameStore.DEFAULT_NICKNAME) }

  fun send() {
    val text = draft.value.text.trim()
    if (text.isEmpty() || sending) return
    val body = text.take(CABIN_MAX_DRAFT_CHARACTERS)
    // iOS clears the draft before the await and the words stay on the post instead
    // (`MeshPlazaView.broadcastDraft`); a refusal never destroys what the user typed.
    draft.value = TextFieldValue("")
    sending = true
    uiScope.launch {
      try {
        val engine = fuse.engine()
        val result = runCatching { requireNotNull(engine).sendBroadcast(body) }
        val error = result.exceptionOrNull() as? PopopxMeshSendError
        val messageId = result.getOrNull() ?: error?.messageId ?: UUID.randomUUID().toString().lowercase()
        store.noteLocal(body, messageId)
        // A held flood (`pendingForward`) is not a failure: the post stays a normal local bubble, and
        // the footer's 「待转发」 line reads the store's live queue depth, so it clears itself the
        // moment the flush empties the queue — not only on the next send, as iOS' lastFailure does.
        failure = error?.failure?.takeUnless { it is PopopxMeshSendFailure.PendingForward }
      } finally {
        sending = false
      }
    }
  }

  AppBarTitle(stringResource(MR.strings.cabin_hall_row))
  Column(Modifier.fillMaxSize().imePadding()) {
    // The same receipt rule as the room's timeline: a post that lands below the fold reads as lost,
    // so every new line pulls the list to the newest one after layout.
    val timelineScroll = rememberScrollState()
    LaunchedEffect(posts.lastOrNull()?.id) {
      if (posts.isNotEmpty()) {
        withFrameNanos { }
        timelineScroll.animateScrollTo(timelineScroll.maxValue)
      }
    }
    ColumnWithScrollBar(state = timelineScroll, modifier = Modifier.weight(1f).fillMaxWidth()) {
      Column(
        Modifier
          .padding(horizontal = 16.dp)
          .padding(top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp),
      ) {
        if (showsDiscovery.value) {
          PopopxCabinNearbyCard(
            peers = peers,
            radio = radio,
            enabled = enabled,
            nowMillis = nowMillis,
            onOpenChat = { peer -> openPeerChat(peer) },
            onTurnOnFuse = requestTurnOn,
            onRescan = { uiScope.launch { fuse.engine()?.let { store.seed(it) } } },
          )
        }

        PopopxSection(
          title = stringResource(MR.strings.cabin_hall_channel, posts.size),
          footnote = stringResource(MR.strings.cabin_hall_footnote),
        ) {
          HallFeed(posts, peers)
        }

        if (enabled) {
          PopopxSection(
            title = stringResource(MR.strings.cabin_nickname_title),
            footnote = stringResource(
              MR.strings.cabin_nickname_footnote,
              PopopxMeshNicknameStore.DEFAULT_NICKNAME,
              PopopxMeshNicknameStore.MAX_CHARACTERS,
            ),
          ) {
            Row(
              Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              DefaultBasicTextField(
                modifier = Modifier
                  .weight(1f)
                  .background(PopopxFieldSurface, RoundedCornerShape(PopopxRadiusControl))
                  .heightIn(min = PopopxSize.control)
                  .padding(horizontal = 12.dp, vertical = 10.dp),
                state = nicknameDraft,
                placeholder = {
                  Text(
                    stringResource(MR.strings.cabin_nickname_prompt),
                    style = PopopxTypeScale.calloutSmall,
                    color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
                  )
                },
                onValueChange = { nicknameDraft.value = it },
              )
              // The shared button fills its width; inside this row it keeps the intrinsic one.
              PopopxSecondaryButton(
                text = stringResource(MR.strings.cabin_nickname_save),
                modifier = Modifier.width(IntrinsicSize.Max),
                onClick = {
                  uiScope.launch {
                    fuse.setNickname(nicknameDraft.value.text)
                    showToast(generalGetString(MR.strings.cabin_nickname_saved_toast))
                  }
                },
              )
            }
          }
        } else {
          PopopxSection(
            title = stringResource(MR.strings.cabin_fuse_off_headline),
            footnote = stringResource(MR.strings.cabin_fuse_off_footnote),
          ) {
            PopopxPrimaryButton(
              text = stringResource(MR.strings.cabin_fuse_turn_on),
              icon = MR.images.ic_wifi_tethering,
              modifier = Modifier.fillMaxWidth(),
              onClick = requestTurnOn,
            )
          }
        }
      }
    }

    if (enabled) {
      Column(
        Modifier
          .fillMaxWidth()
          .background(MaterialTheme.colors.background)
          .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        if (!radio.isUsable) {
          Text(
            stringResource(MR.strings.cabin_composer_radio_off),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          )
        }
        // A real refusal outranks the held line; the held line itself lives only as long as the queue.
        val note = failure?.let { cabinFailureWords(it) }
          ?: if (heldDepth > 0) cabinFailureWords(PopopxMeshSendFailure.PendingForward(heldDepth)) else null
        when {
          note != null -> Text(note, style = PopopxTypeScale.subheadline, color = MaterialTheme.colors.error)
          draft.value.text.length > CABIN_MAX_DRAFT_CHARACTERS ->
            Text(
              "${draft.value.text.length} / $CABIN_MAX_DRAFT_CHARACTERS",
              style = PopopxTypeScale.subheadline,
              color = MaterialTheme.colors.error,
            )
        }
        CabinSendRow(
          value = draft,
          fieldLabel = stringResource(MR.strings.cabin_composer_field),
          placeholder = stringResource(MR.strings.cabin_composer_prompt),
          action = stringResource(MR.strings.cabin_broadcast_send),
          enabled = radio.isUsable && draft.value.text.isNotBlank() && !sending,
          onSubmit = { send() },
        )
      }
    }
  }
}

/** The one landing point of a node row's or a bubble's tap while C3 is still to come: the private chat. */
private fun openPeerChat(peer: PopopxMeshPeer) {
  cabinPeerKey(peer)?.let { showPopopxCabinPrivateChat(it) }
}

/**
 * The broadcast timeline, shared by the hall screen and the Cabin tab's room. The default empty copy is
 * the hall's own; the room passes the plaza's two sentences (`MeshPlazaView.timeline`, the same slot) and
 * `emptyOnCard = true`, because the plaza's list rows — the empty sentence included — sit on white cards.
 */
@Composable
internal fun HallFeed(
  posts: List<PopopxCabinPost>,
  peers: List<PopopxMeshPeer>,
  emptyHeadline: String = stringResource(MR.strings.cabin_hall_empty_headline),
  emptyDetail: String = stringResource(MR.strings.cabin_hall_empty_detail),
  emptyOnCard: Boolean = false,
) {
  if (posts.isEmpty()) {
    if (emptyOnCard) {
      PopopxCard {
        Text(
          emptyHeadline,
          style = PopopxTypeScale.headline,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
        Spacer(Modifier.height(6.dp))
        Text(
          emptyDetail,
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
      }
    } else {
      Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
          emptyHeadline,
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
        Text(
          emptyDetail,
          style = PopopxTypeScale.caption,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
      }
    }
    return
  }
  val shown = posts.takeLast(60)
  shown.forEachIndexed { index, post ->
    HallBubble(post, peers)
    if (index < shown.size - 1) PopopxDivider()
  }
}

@Composable
private fun HallBubble(post: PopopxCabinPost, peers: List<PopopxMeshPeer>) {
  val key = post.meshPublicKeyHex
  val known = peers.firstOrNull {
    if (key != null) it.meshPublicKey?.meshHex() == key else it.peerID.hex == post.author
  }
  val name = if (post.mine) {
    stringResource(MR.strings.cabin_local_author)
  } else {
    cabinPeerLabel(known?.nickname, key, post.author)
  }
  val bubbleWords = stringResource(MR.strings.cabin_bubble_label, name, post.hopCount, post.text)
  Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (post.mine || key == null) {
          // The local row has nothing to attach, and a neighbour whose key is not resolved has no action
          // that could succeed; both are plain text. The menu explanation lives in the hall's refusal
          // sentence instead of a dead button.
          Text(
            name,
            style = if (!post.mine && known?.nickname.isNullOrBlank()) {
              PopopxTypeScale.subheadline.copy(textDirection = TextDirection.Ltr)
            } else {
              PopopxTypeScale.subheadline
            },
            color = if (post.mine) MaterialTheme.colors.onSurface else MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          )
        } else {
          HallAuthorMenu(name) { showPopopxCabinPrivateChat(key) }
        }
        if (!post.mine) CabinHopBadge(post.hopCount)
        // The plaza draws no delivery badge on a post at all: iOS keeps the local bubble plain and
        // states a refusal in the footer, and a held flood is not a failure. (`post.awaitingRelay`
        // exists for the merged timeline; this room has no per-row state to show.)
      }
      Text(
        post.text,
        style = PopopxTypeScale.callout,
        modifier = Modifier.semantics { contentDescription = bubbleWords },
      )
    }
    Spacer(Modifier.width(12.dp))
    Text(
      cabinClock(post.atMillis),
      style = PopopxTypeScale.metricSmall,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
  }
}

/** `authorControl`: the speaker's name is the one entry point of a neighbour's broadcast. */
@Composable
private fun HallAuthorMenu(name: String, onOpenChat: () -> Unit) {
  var expanded by remember { mutableStateOf(false) }
  val hint = stringResource(MR.strings.cabin_author_menu_hint)
  Box {
    Text(
      name,
      style = PopopxTypeScale.subheadline,
      color = PopopxMeshInk,
      modifier = Modifier
        .heightIn(min = PopopxSize.hitTarget)
        .clickable { expanded = true }
        .padding(horizontal = 4.dp, vertical = 12.dp)
        .semantics { contentDescription = hint },
    )
    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
      DropdownMenuItem(onClick = {
        expanded = false
        onOpenChat()
      }) {
        Text(stringResource(MR.strings.cabin_author_chat), style = PopopxTypeScale.calloutSmall)
      }
    }
  }
}
