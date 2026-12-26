package chat.popopx.common.views.cabin

import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import chat.popopx.common.mesh.PopopxBluetoothState
import chat.popopx.common.mesh.PopopxMeshBody
import chat.popopx.common.mesh.PopopxMeshConfig
import chat.popopx.common.mesh.PopopxMeshControlFrame
import chat.popopx.common.mesh.PopopxMeshEngine
import chat.popopx.common.mesh.PopopxMeshEvent
import chat.popopx.common.mesh.PopopxMeshEventHub
import chat.popopx.common.mesh.PopopxMeshFusePhase
import chat.popopx.common.mesh.PopopxMeshContactBinding
import chat.popopx.common.mesh.PopopxMeshGroup
import chat.popopx.common.mesh.PopopxMeshGroupEvent
import chat.popopx.common.mesh.PopopxMeshGroupEventHub
import chat.popopx.common.mesh.PopopxMeshGroupMessage
import chat.popopx.common.mesh.PopopxMeshInbound
import chat.popopx.common.mesh.PopopxMeshPairingEvent
import chat.popopx.common.mesh.PopopxMeshPairingEventHub
import chat.popopx.common.mesh.PopopxMeshPairingPolicy
import chat.popopx.common.mesh.PopopxMeshPendingPairing
import chat.popopx.common.mesh.PopopxPendingForwardInfo
import chat.popopx.common.mesh.PopopxMeshKillSwitch
import chat.popopx.common.mesh.PopopxMeshNicknameStore
import chat.popopx.common.mesh.PopopxMeshPeer
import chat.popopx.common.mesh.PopopxMeshSendError
import chat.popopx.common.mesh.PopopxMeshSendFailure
import chat.popopx.common.mesh.meshHex
import chat.popopx.common.mesh.rememberPopopxMeshTurnOn
import chat.popopx.common.model.ChatController.appPrefs
import chat.popopx.common.platform.chatModel
import chat.popopx.common.platform.ColumnWithScrollBar
import chat.popopx.common.platform.appPlatform
import chat.popopx.common.platform.showToast
import chat.popopx.common.ui.components.PopopxCard
import chat.popopx.common.ui.components.PopopxDivider
import chat.popopx.common.ui.components.PopopxIconBadge
import chat.popopx.common.ui.components.PopopxPickerRow
import chat.popopx.common.ui.components.PopopxPressable
import chat.popopx.common.ui.components.PopopxPrimaryButton
import chat.popopx.common.ui.components.PopopxSecondaryButton
import chat.popopx.common.ui.components.PopopxSection
import chat.popopx.common.ui.components.PopopxSwitch
import chat.popopx.common.ui.glass.LocalPopopxTabBarReserve
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassMaterial
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassTopBar
import chat.popopx.common.ui.theme.PopopxAlpha
import chat.popopx.common.ui.theme.PopopxBrand
import chat.popopx.common.ui.theme.PopopxDuration
import chat.popopx.common.ui.theme.PopopxHairlineStrong
import chat.popopx.common.ui.theme.PopopxMesh
import chat.popopx.common.ui.theme.PopopxMeshInk
import chat.popopx.common.ui.theme.PopopxOnBrand
import chat.popopx.common.ui.theme.PopopxOnMesh
import chat.popopx.common.ui.theme.PopopxRadiusChip
import chat.popopx.common.ui.theme.PopopxRadiusControl
import chat.popopx.common.ui.theme.PopopxSize
import chat.popopx.common.ui.theme.PopopxSpace
import chat.popopx.common.ui.theme.PopopxSurface
import chat.popopx.common.ui.theme.PopopxTypeScale
import chat.popopx.common.ui.theme.isInDarkTheme
import chat.popopx.common.ui.theme.popopxReducedMotion
import chat.popopx.common.views.helpers.AppBarTitle
import chat.popopx.common.views.helpers.AutoMirroredIcon
import chat.popopx.common.views.helpers.DefaultBasicTextField
import chat.popopx.common.views.helpers.ModalManager
import chat.popopx.common.views.helpers.generalGetString
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

// The Cabin tab: the offline Bluetooth mesh's root page, ported screen for screen from
// `apps/ios/Shared/Features/Cabin/PopopxCabinView.swift` — header, master-switch/radio card, the channels
// card (C2) and the nearby-nodes card with its radar (C1). The hall screen lives in
// `PopopxCabinHallView.kt`, the channels and pending pairings in `PopopxCabinChannelsView.kt`, and the
// settings centre in `PopopxCabinSettingsView.kt`, on the same atoms. It is reached only through `PopopxTab.CABIN`, which the tab bar shows on Android alone, so the
// desktop tree and its 376 snapshot baselines never compose this file.
//
// Offline groups, durable pairing bindings and the pending-link queue are mounted in the mesh
// engine; nothing here falls back to the internet, which is the whole point of the screen.
//
// Reduce Motion: iOS stops the radar pulse when the system asks. The radar reads the same gate here
// (`popopxReducedMotion`) and, when it is set, draws its travelling ring at a fixed radius instead of
// looping a transition.

/** One line of a Cabin timeline. */
class PopopxCabinPost(
  val id: String,
  val text: String,
  val atMillis: Long,
  val author: String,
  val mine: Boolean,
  val hopCount: Int,
  /**
   * iOS' merged-timeline `awaitingRelay` channel (`PopopxMeshStateSource.swift:278-281`): a
   * `sendFailed` event for this row. Drawn as the grey clock / "waiting for a relay" line — never as
   * a red "not delivered", which iOS has no state for. Only a delivery ack clears it; this port does
   * not read acks yet, so a row stays here once its link was gone at send time.
   */
  val awaitingRelay: Boolean = false,
  /** A refusal thrown at send time (radio off, no session): the reason the screen states. */
  val refusal: PopopxMeshSendFailure? = null,
  /**
   * The sender's mesh public key, when the mesh has one. This, not [author], is what a private send is
   * addressed with, so it is the value a tap on the author needs: [author] is the 8-byte wire id and
   * `send()` cannot take it.
   */
  val meshPublicKeyHex: String? = null,
  /** An online neighbour confirmed it handed this envelope to the SMP relay (`bridged_ack`). */
  val bridgedAck: Boolean = false,
) {
  fun asAwaitingRelay(): PopopxCabinPost =
    PopopxCabinPost(id, text, atMillis, author, mine, hopCount, true, refusal, meshPublicKeyHex, bridgedAck)

  fun asBridgedAck(): PopopxCabinPost =
    PopopxCabinPost(id, text, atMillis, author, mine, hopCount, awaitingRelay, refusal, meshPublicKeyHex, true)

  companion object {
    /** Control and binary bodies are not text and stay out of a text timeline, as they do on iOS. */
    fun of(inbound: PopopxMeshInbound): PopopxCabinPost? {
      val text = (inbound.body as? PopopxMeshBody.Text)?.text ?: return null
      return PopopxCabinPost(
        id = inbound.messageId,
        text = text,
        atMillis = inbound.receivedAtMillis,
        author = inbound.sender.hex,
        mine = false,
        hopCount = inbound.hopCount,
        meshPublicKeyHex = inbound.senderMeshPublicKey?.meshHex(),
      )
    }
  }
}

/**
 * `PopopxMeshReachEstimate` — how far a broadcast sent from here can travel. The metre figure is iOS'
 * 30 m/hop rule of thumb, and it is presented as one: the radius is what the TTL allows, not a measurement.
 */
object PopopxCabinReach {
  /** `PopopxMeshReachEstimate.metresPerHop`. */
  const val METRES_PER_HOP: Int = 30
}

/**
 * One pairing invitation this device received, as the sealed control frame carried it. Kept from the
 * moment it decrypts until the fuse goes off: it is a real frame that arrived, not a claim about a
 * pairing layer, and [inviteLink] is the peer's own argument.
 */
class PopopxCabinPairingRequest(
  val meshPublicKeyHex: String,
  val inviteLink: String,
  val receivedAtMillis: Long,
)

/**
 * The Cabin's mirror of the mesh — the reduced form of `PopopxMeshStateSource`, keeping its reduction
 * rules: peers ordered by wire id, one append-and-trim per stream, and a broadcast told from a direct
 * message by the packet's own flag rather than by anything the view guesses.
 *
 * Shared rather than remembered by the composable, because iOS' mirror outlives the screen that reads it:
 * leaving the tab and coming back does not empty the timeline. [stop] does clear it, which is what makes
 * "the fuse is off and nothing is retained" a checkable claim instead of a hope.
 */
class PopopxCabinStore(
  private val hub: PopopxMeshEventHub = PopopxMeshEventHub.shared,
  private val capacity: Int = DEFAULT_CAPACITY,
  private val groupHub: PopopxMeshGroupEventHub = PopopxMeshGroupEventHub.shared,
  private val pairingHub: PopopxMeshPairingEventHub = PopopxMeshPairingEventHub.shared,
) {
  val radioState = MutableStateFlow(PopopxBluetoothState.UNKNOWN)
  val peers = MutableStateFlow<List<PopopxMeshPeer>>(emptyList())
  val broadcasts = MutableStateFlow<List<PopopxCabinPost>>(emptyList())
  val privateThreads = MutableStateFlow<Map<String, List<PopopxCabinPost>>>(emptyMap())
  /** Mesh public keys this device has actually held a Noise session with this run. */
  val channels = MutableStateFlow<Set<String>>(emptySet())
  val pendingPairings = MutableStateFlow<List<PopopxCabinPairingRequest>>(emptyList())
  /**
   * The engine's held-for-forwarding queue depth. The broadcast composers draw their 「待转发」 line
   * from this rather than from the throw that queued the post, so the line clears itself when the
   * flush empties the queue instead of waiting for the user's next send (iOS' `lastFailure`).
   */
  val pendingForwardDepth = MutableStateFlow(0)
  val pendingForwardEntries = MutableStateFlow<List<PopopxPendingForwardInfo>>(emptyList())
  val groups = MutableStateFlow<List<PopopxMeshGroup>>(emptyList())
  val groupMessages = MutableStateFlow<Map<String, List<PopopxMeshGroupMessage>>>(emptyMap())
  val pairingRequests = MutableStateFlow<List<PopopxMeshPendingPairing>>(emptyList())
  val bindings = MutableStateFlow<List<PopopxMeshContactBinding>>(emptyList())
  val pairingPolicy = MutableStateFlow(PopopxMeshPairingPolicy.MANUAL_CONFIRM)

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private var pump: Job? = null
  private var groupPump: Job? = null
  private var pairingPump: Job? = null
  private var stream: Channel<PopopxMeshEvent>? = null
  private var groupStream: Channel<PopopxMeshGroupEvent>? = null
  private var pairingStream: Channel<PopopxMeshPairingEvent>? = null

  val isPumping: Boolean get() = pump?.isActive == true

  /** Idempotent, so several entries into the tab — or the fuse and the tab both — cannot double-subscribe. */
  fun start() {
    if (isPumping) return
    val channel = hub.subscribe()
    stream = channel
    pump = scope.launch {
      // Each event is isolated: an exception out of `ingest` would otherwise end this consumer for good,
      // and every event after it — peers, posts, radio state — would be published into a channel nobody
      // reads. A timeline that stops without a symptom is the one failure the screen cannot show.
      for (event in channel) runCatching { ingest(event) }
    }
    val groupChannel = groupHub.subscribe()
    groupStream = groupChannel
    groupPump = scope.launch {
      for (event in groupChannel) runCatching { ingestGroup(event) }
    }
    val pairingChannel = pairingHub.subscribe()
    pairingStream = pairingChannel
    pairingPump = scope.launch {
      for (event in pairingChannel) runCatching { ingestPairing(event) }
    }
  }

  /** Stops the pump, releases the hub slot and forgets the timeline. */
  fun stop() {
    pump?.cancel()
    pump = null
    stream?.close()
    stream = null
    groupPump?.cancel()
    groupPump = null
    groupStream?.close()
    groupStream = null
    pairingPump?.cancel()
    pairingPump = null
    pairingStream?.close()
    pairingStream = null
    radioState.value = PopopxBluetoothState.UNKNOWN
    peers.value = emptyList()
    broadcasts.value = emptyList()
    privateThreads.value = emptyMap()
    channels.value = emptySet()
    pendingPairings.value = emptyList()
    pendingForwardDepth.value = 0
    pendingForwardEntries.value = emptyList()
    groups.value = emptyList()
    groupMessages.value = emptyMap()
    pairingRequests.value = emptyList()
    bindings.value = emptyList()
    pairingPolicy.value = PopopxMeshPairingPolicy.MANUAL_CONFIRM
  }

  fun ingestGroup(event: PopopxMeshGroupEvent) {
    when (event) {
      is PopopxMeshGroupEvent.Changed -> {
        val rest = groups.value.filter { it.idHex != event.group.idHex }
        groups.value = (rest + event.group).sortedBy { it.name.lowercase() }
      }
      is PopopxMeshGroupEvent.Removed -> {
        groups.value = groups.value.filter { it.idHex != event.groupIDHex }
        groupMessages.value = groupMessages.value - event.groupIDHex
      }
      is PopopxMeshGroupEvent.Message -> {
        val key = event.message.groupIDHex
        val history = groupMessages.value[key].orEmpty()
        if (history.any { it.id == event.message.id }) return
        val next = history + event.message
        val trimmed = if (next.size > capacity) next.subList(next.size - capacity, next.size).toList() else next
        groupMessages.value = groupMessages.value + (key to trimmed)
      }
      is PopopxMeshGroupEvent.StateRefused -> {}
    }
  }

  fun ingestPairing(event: PopopxMeshPairingEvent) {
    when (event) {
      is PopopxMeshPairingEvent.PendingChanged -> pairingRequests.value = event.requests
      is PopopxMeshPairingEvent.BindingsChanged -> bindings.value = event.bindings
      is PopopxMeshPairingEvent.PolicyChanged -> pairingPolicy.value = event.policy
    }
  }

  /**
   * One event in, one state out. Public because it is the whole behaviour of this type and a test drives it
   * directly, without a radio and without a hub — the same reason iOS exposes `ingest(_:)`.
   */
  fun ingest(event: PopopxMeshEvent) {
    when (event) {
      is PopopxMeshEvent.BluetoothState -> radioState.value = event.state

      is PopopxMeshEvent.PeerAppeared -> {
        val rest = peers.value.filter { it.peerID != event.peer.peerID }
        peers.value = (rest + event.peer).sortedBy { it.peerID.hex }
      }

      is PopopxMeshEvent.PeerDisappeared ->
        peers.value = peers.value.filter { it.peerID != event.peerID }

      is PopopxMeshEvent.Inbound -> {
        val inbound = event.inbound
        val senderKey = inbound.senderMeshPublicKey?.meshHex()
        // A sealed 1:1 that decrypts proves the session behind the "encrypted channel" count; the
        // pairing frame rides the same kind of session, so it proves one too. A broadcast proves nothing
        // about sessions and never counts here.
        if (!inbound.isBroadcast && senderKey != null) {
          channels.value = channels.value + senderKey
          (inbound.controlFrame as? PopopxMeshControlFrame.PairingRequest)?.let { request ->
            notePendingPairing(senderKey, request.inviteLink, inbound.receivedAtMillis)
          }
        }
        (inbound.controlFrame as? PopopxMeshControlFrame.BridgedAck)?.let { ack ->
          markBridgedAck(ack.messageId)
          return
        }
        val post = PopopxCabinPost.of(inbound) ?: return
        if (event.inbound.isBroadcast) {
          broadcasts.value = append(post, broadcasts.value)
        } else {
          // One thread per peer, keyed the way the peer is addressed everywhere else on this screen: the
          // mesh public key, which is what `selected` holds and what `send()` takes. Keying an inbound by
          // the 8-byte wire id instead put the received half of a conversation in a different map entry
          // from the sent half, so the 1:1 panel showed only one direction — and showed nothing at all for
          // a peer announced by key. The wire id remains the fallback for a sender whose key is unknown,
          // which is the only state where there is no key to have used.
          val key = event.inbound.senderMeshPublicKey?.meshHex() ?: event.inbound.sender.hex
          privateThreads.value = privateThreads.value + (key to append(post, privateThreads.value[key].orEmpty()))
        }
      }

      is PopopxMeshEvent.BridgedAck -> {
        if (event.ack.accepted) markBridgedAck(event.ack.messageId)
      }

      is PopopxMeshEvent.SendFailed -> markAwaitingRelay(event.messageId)

      is PopopxMeshEvent.PendingForwardHeld -> pendingForwardDepth.value = event.depth

      is PopopxMeshEvent.PendingForwardDrained -> pendingForwardDepth.value = 0
    }
  }

  /**
   * The composer's own post. The plaza draws no delivery badge on it at all (iOS `MeshPlazaView`
   * keeps only the local post; the footer carries a refusal), so nothing about the send's fate is
   * stored here — `#mesh` posts live in `broadcasts` untouched.
   */
  fun noteLocal(text: String, messageId: String) {
    val post = PopopxCabinPost(
      id = messageId,
      text = text,
      atMillis = System.currentTimeMillis(),
      author = LOCAL_AUTHOR,
      mine = true,
      hopCount = 0,
    )
    broadcasts.value = append(post, broadcasts.value)
  }

  /** The private thread's own post, filed under the peer it was sent to. */
  fun noteLocalPrivate(text: String, meshPublicKeyHex: String, messageId: String, refusal: PopopxMeshSendFailure?) {
    val post = PopopxCabinPost(
      id = messageId,
      text = text,
      atMillis = System.currentTimeMillis(),
      author = LOCAL_AUTHOR,
      mine = true,
      hopCount = 0,
      refusal = refusal,
    )
    val current = privateThreads.value[meshPublicKeyHex].orEmpty()
    privateThreads.value = privateThreads.value + (meshPublicKeyHex to append(post, current))
  }

  /** Records that a sealed exchange with this key actually happened — the private chat calls it after a send. */
  fun noteChannel(meshPublicKeyHex: String) {
    channels.value = channels.value + meshPublicKeyHex
  }

  /**
   * Forgets every session claim. The fuse's own teardown kills the sessions, and the screens call this the
   * moment the master switch closes, so a closed fuse never leaves a "channel established" behind it.
   */
  fun clearChannels() {
    channels.value = emptySet()
  }

  /** One invitation per peer, latest wins: a repeat from the same key replaces its earlier link. */
  private fun notePendingPairing(meshPublicKeyHex: String, inviteLink: String, atMillis: Long) {
    val request = PopopxCabinPairingRequest(meshPublicKeyHex, inviteLink, atMillis)
    val rest = pendingPairings.value.filter { it.meshPublicKeyHex != meshPublicKeyHex }
    pendingPairings.value = (rest + request).sortedByDescending { it.receivedAtMillis }
  }

  fun dismissPendingPairing(meshPublicKeyHex: String) {
    pendingPairings.value = pendingPairings.value.filterNot { it.meshPublicKeyHex == meshPublicKeyHex }
    pairingRequests.value = pairingRequests.value.filterNot { it.meshPublicKeyHex == meshPublicKeyHex }
  }

  /** Re-seeds from a live engine, because a screen that mounts after the first announce must not wait for the next one. */
  suspend fun seed(engine: PopopxMeshEngine) {
    radioState.value = engine.bluetoothState
    peers.value = engine.peers()
    channels.value = engine.channelMeshPublicKeyHexes()
    groups.value = engine.meshGroups()
    pairingRequests.value = engine.pendingPairingRequests()
    bindings.value = engine.boundOfflineContacts()
    pairingPolicy.value = engine.pairingPolicy()
    pendingForwardEntries.value = engine.pendingForwardEntries()
    pendingForwardDepth.value = pendingForwardEntries.value.size
  }

  private fun markBridgedAck(messageId: String) {
    broadcasts.value = broadcasts.value.map { if (it.id == messageId && !it.bridgedAck) it.asBridgedAck() else it }
    privateThreads.value = privateThreads.value.mapValues { (_, posts) ->
      posts.map { if (it.id == messageId && !it.bridgedAck) it.asBridgedAck() else it }
    }
  }

  private fun markAwaitingRelay(messageId: String) {
    broadcasts.value = broadcasts.value.map { if (it.id == messageId && !it.awaitingRelay) it.asAwaitingRelay() else it }
    privateThreads.value = privateThreads.value.mapValues { (_, posts) ->
      posts.map { if (it.id == messageId && !it.awaitingRelay) it.asAwaitingRelay() else it }
    }
  }

  /** `PopopxMeshStateSource.append(_:to:capacity:)` — trim from the front, never refuse the newest. */
  private fun append(post: PopopxCabinPost, to: List<PopopxCabinPost>): List<PopopxCabinPost> {
    val next = to + post
    return if (next.size > capacity) next.subList(next.size - capacity, next.size).toList() else next
  }

  companion object {
    /** `PopopxMeshStateSource.defaultCapacity`. */
    const val DEFAULT_CAPACITY: Int = 256

    /** iOS shows a local post under the user's own nickname; there is none until that store is ported. */
    const val LOCAL_AUTHOR: String = "local"

    val shared: PopopxCabinStore = PopopxCabinStore()
  }
}

/**
 * The Cabin tab's root, rebuilt this round as the iOS "#mesh room" (`PopopxMeshPlazaRootView` +
 * `MeshPlazaView`, `apps/ios/Shared/Features/Cabin/PopopxCabinView.swift:506-720`): the plaza itself —
 * a `#mesh` scope line, the broadcast timeline, the radio footer, and the pinned composer (local
 * nickname + "say something to the room"). The three top capsules are iOS' three toolbar entries:
 * Back exits the tab, the teal Cabin capsule opens the old panel (master switch, channels, radar) as
 * a modal — iOS' drawer — and Settings opens the offline-mesh settings centre. The master switch
 * therefore no longer sits on the root, exactly as on iOS.
 */
@Composable
fun PopopxCabinView(onBack: () -> Unit) {
  val store = PopopxCabinStore.shared
  val fuse = PopopxMeshKillSwitch.shared
  val uiScope = rememberCoroutineScope()

  val enabled by fuse.isEnabled.collectAsState()
  val radio by store.radioState.collectAsState()
  val peers by store.peers.collectAsState()
  val posts by store.broadcasts.collectAsState()
  val nickname by fuse.nickname.collectAsState()
  val heldDepth by store.pendingForwardDepth.collectAsState()
  // The Messages profile's name, which the mesh advertises and this screen shows until the user saves a
  // Cabin name of their own — a neighbour should read the name the user answers to in Messages, not a
  // placeholder. Reading `currentUser` here is snapshot state, so a profile rename re-renders the field.
  val profileNickname = PopopxMeshNicknameStore.clamped(chatModel.currentUser.value?.displayName)
  val shownNickname = nickname ?: profileNickname

  // Every way on goes through this funnel: permissions first (the transport only reads them in `start`),
  // then the system switches, then the fuse. Each refusal ends in guidance whose one button lands on the
  // page that fixes it; nothing here throws, so a missing grant can never block the switch UI itself.
  val requestTurnOn = rememberPopopxMeshTurnOn(fuse)
  // The mirror and the fuse, not the view, own the mesh: entering the tab starts the pump and restores the
  // persisted switch, and leaving the tab stops neither. Only the switch (or a panic wipe) tears the radio down.
  LaunchedEffect(Unit) {
    store.start()
    fuse.restore()
    fuse.engine()?.let { store.seed(it) }
  }
  // The follow itself: a profile rename while the mesh is on re-announces this node under the new name.
  // A no-op once the user saved a Cabin name of their own (the switch decides), when the name did not
  // change, or while the fuse is off — the next start picks the name up anyway.
  LaunchedEffect(profileNickname) { fuse.followProfileName() }
  // The fuse's teardown kills every Noise session; a closed switch must not leave "N established" behind it.
  LaunchedEffect(enabled) {
    if (!enabled) store.clearChannels()
  }

  // The composer, ported from `PopopxMeshPlazaModel.broadcastDraft()`: a broadcast the radio refused is
  // still appended as a local post (the mesh has no queue and no acknowledgement, so saying so is the
  // whole error handling it deserves), the draft is cleared only when the send really left, and the
  // failure is spoken in the footer instead of being swallowed.
  val draft = rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }
  var sending by remember { mutableStateOf(false) }
  var failure by remember { mutableStateOf<PopopxMeshSendFailure?>(null) }
  val nicknameDraft = rememberSaveable(stateSaver = TextFieldValue.Saver) {
    mutableStateOf(TextFieldValue(shownNickname ?: PopopxMeshNicknameStore.DEFAULT_NICKNAME))
  }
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

  // The edge-swipe back (task 3). This tab's root screen is the bottom of its stack and its only
  // exit is the top-left capsule, so the system's back gesture has nothing to inherit from; this
  // hand-rolled one reproduces it: start inside the leading strip, drag inward horizontally.
  // Leading = left in LTR and right in RTL, the native mirror, and the action + haptic are the
  // capsule's own (`onBack` writes the tab selection). `detectHorizontalDragGestures` claims only
  // horizontal-dominant drags, so the page's vertical scrolling is untouched.
  val layoutDirection = LocalLayoutDirection.current
  val haptics = LocalHapticFeedback.current
  val density = LocalDensity.current
  val edgeStripPx = with(density) { CABIN_BACK_EDGE_STRIP.toPx() }
  val backDistancePx = with(density) { CABIN_BACK_SWIPE_DISTANCE.toPx() }
  var measuredWidthPx by remember { mutableStateOf(0f) }
  Column(
    Modifier
      .fillMaxSize()
      .imePadding()
      .onSizeChanged { measuredWidthPx = it.width.toFloat() }
      .pointerInput(layoutDirection, edgeStripPx, backDistancePx, measuredWidthPx) {
        var startX = 0f
        var totalDx = 0f
        detectHorizontalDragGestures(
          onDragStart = { offset ->
            startX = offset.x
            totalDx = 0f
          },
          onDragEnd = {
            val leadingIsLeft = layoutDirection != LayoutDirection.Rtl
            val startsAtLeadingEdge =
              if (leadingIsLeft) startX <= edgeStripPx
              else measuredWidthPx > 0f && startX >= measuredWidthPx - edgeStripPx
            val inward = if (leadingIsLeft) totalDx else -totalDx
            if (startsAtLeadingEdge && inward >= backDistancePx) {
              haptics.performHapticFeedback(HapticFeedbackType.LongPress)
              onBack()
            }
          },
          onDragCancel = { totalDx = 0f },
          onHorizontalDrag = { change, dragAmount ->
            change.consume()
            totalDx += dragAmount
          }
        )
      }
  ) {
    // iOS' three toolbar entries, in the app's own capsule shapes: back key, the teal Cabin capsule
    // (the old panel, now a modal — iOS' drawer), and Settings (the offline-mesh settings centre).
    val topContent: @Composable RowScope.() -> Unit = {
      CabinBackCapsule(onBack)
      Spacer(Modifier.weight(1f))
      CabinPanelChip()
      Spacer(Modifier.weight(1f))
      CabinSettingsCapsule(enabled)
    }
    if (appPlatform.isAndroid) {
      LiquidGlassTopBar(
        modifier = Modifier
          .statusBarsPadding()
          .fillMaxWidth()
          .padding(horizontal = 8.dp, vertical = 4.dp)
          .height(48.dp),
        material = LiquidGlassMaterial.Clear,
        cornerRadius = 24.dp,
        contentPadding = PaddingValues(horizontal = PopopxSpace.xs, vertical = 0.dp),
        content = topContent,
      )
    } else {
      Row(
        Modifier
          .statusBarsPadding()
          .fillMaxWidth()
          .padding(horizontal = CABIN_GUTTER)
          .padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = topContent,
      )
    }

    // The room: the scope line and the timeline scroll; the footer and the composer stay pinned, the way
    // `MeshPlazaView.body` stacks them (timeline, divider, footer, composer).
    val timelineScroll = rememberScrollState()
    // A post that lands below the fold reads as a lost post: the mesh has no acknowledgement, so the
    // screen itself is the only receipt. Each new line (ours or a neighbour's) pulls the timeline to
    // the newest one, after layout so the new height is already part of `maxValue`.
    LaunchedEffect(posts.lastOrNull()?.id) {
      if (posts.isNotEmpty()) {
        withFrameNanos { }
        timelineScroll.animateScrollTo(timelineScroll.maxValue)
      }
    }
    ColumnWithScrollBar(state = timelineScroll, modifier = Modifier.weight(1f).fillMaxWidth()) {
      Column(
        Modifier.padding(horizontal = CABIN_GUTTER).padding(top = 12.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        // The first-use guide (PopopxCabinView.swift:3206-3289, mounted there as a top overlay on the
        // plaza's own content layer). Kept in-flow at the same slot — above the `#mesh` line — dismissed
        // once and remembered per device.
        if (!appPrefs.popopxCabinGuideSeen.state.value) {
          PopopxCabinGuideCard { appPrefs.popopxCabinGuideSeen.set(true) }
        }
        if (enabled) {
          RoomScopeRow(posts.lastOrNull()?.hopCount ?: 0)
          HallFeed(
            posts,
            peers,
            emptyHeadline = stringResource(MR.strings.cabin_room_empty_headline),
            emptyDetail = stringResource(MR.strings.cabin_room_empty_detail),
            emptyOnCard = true,
          )
        } else {
          // With the fuse closed there is nothing to show and nothing to say into; the turn-on button
          // takes the room's place instead of a dead composer (the hall states the same, in its words).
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
      PopopxDivider()
      RoomFooter(radio, peers.size, failure, heldDepth)
      RoomComposer(
        nicknameDraft = nicknameDraft,
        draft = draft,
        sendEnabled = radio.isUsable && draft.value.text.isNotBlank() && !sending,
        onSaveNickname = {
          uiScope.launch {
            fuse.setNickname(nicknameDraft.value.text)
            showToast(generalGetString(MR.strings.cabin_nickname_saved_toast))
          }
        },
        onSend = { send() },
      )
    }
  }
}

/** The old Cabin panel (master switch and radio, channels, radar) as iOS' drawer: a stacked modal. */
fun showPopopxCabinPanel() {
  ModalManager.start.showModalCloseable(cardScreen = true) { close ->
    PopopxCabinPanelView(close)
  }
}

@Composable
private fun PopopxCabinPanelView(close: () -> Unit) {
  val store = PopopxCabinStore.shared
  val fuse = PopopxMeshKillSwitch.shared
  val uiScope = rememberCoroutineScope()

  val enabled by fuse.isEnabled.collectAsState()
  val phase by fuse.phase.collectAsState()
  val radio by store.radioState.collectAsState()
  val peers by store.peers.collectAsState()
  val posts by store.broadcasts.collectAsState()
  val channels by store.channels.collectAsState()
  val groups by store.groups.collectAsState()

  // The same funnel as the room screen: the panel's switch and the nearby card are the other two ways on.
  val requestTurnOn = rememberPopopxMeshTurnOn(fuse)

  var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }
  LaunchedEffect(Unit) {
    while (true) {
      delay(2_000)
      nowMillis = System.currentTimeMillis()
    }
  }

  AppBarTitle(stringResource(MR.strings.cabin_title))
  ColumnWithScrollBar(Modifier.fillMaxSize()) {
    Column(
      Modifier
        .padding(horizontal = CABIN_GUTTER)
        .padding(top = 8.dp, bottom = 48.dp),
      verticalArrangement = Arrangement.spacedBy(CABIN_SECTION_GAP),
    ) {
      PopopxCabinStatusCard(
        radio = radio,
        phase = phase,
        enabled = enabled,
        latestBroadcastAt = posts.lastOrNull { !it.mine }?.atMillis,
        nowMillis = nowMillis,
      ) { next -> if (next) requestTurnOn() else uiScope.launch { fuse.setEnabled(false) } }

      PopopxCabinChannelsCard(
        enabled = enabled,
        broadcastCount = posts.size,
        channelCount = if (enabled) peers.count { peer -> peer.meshPublicKey?.meshHex()?.let { it in channels } == true } else 0,
        groupCount = groups.size,
        onHall = { showPopopxCabinHall() },
        onEncryptedChannels = { showPopopxCabinChannels() },
        onGroups = { showPopopxCabinGroups() },
      )

      PopopxCabinNearbyCard(
        peers = peers,
        radio = radio,
        enabled = enabled,
        nowMillis = nowMillis,
        onOpenChat = { peer ->
          val key = cabinPeerKey(peer) ?: return@PopopxCabinNearbyCard
          showPopopxCabinPrivateChat(key)
        },
        onTurnOnFuse = requestTurnOn,
        onRescan = { uiScope.launch { fuse.engine()?.let { store.seed(it) } } },
      )

      PopopxSecondaryButton(
        text = stringResource(MR.strings.cabin_close),
        modifier = Modifier.fillMaxWidth(),
        onClick = close,
      )
    }
  }
}

/** `MeshPlazaView.timeline` header: the `#mesh` name, and how far one broadcast can travel from here. */
@Composable
private fun RoomScopeRow(hops: Int) {
  Row(
    Modifier.fillMaxWidth().padding(vertical = 2.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
      "#mesh".uppercase(),
      style = PopopxTypeScale.subheadline.copy(fontWeight = FontWeight.SemiBold),
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
    Spacer(Modifier.weight(1f))
    Text(
      cabinScopeWords(hops).uppercase(),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
  }
}

/** `MeshPlazaView.footer`: the radio reading, or why nothing can be heard, plus the last send failure. */
@Composable
private fun RoomFooter(radio: PopopxBluetoothState, neighbours: Int, failure: PopopxMeshSendFailure?, heldDepth: Int) {
  val ttl = PopopxMeshConfig.default.ttlDefault
  Row(
    Modifier.fillMaxWidth().padding(horizontal = CABIN_GUTTER, vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Icon(
      painterResource(if (radio.isUsable) MR.images.ic_wifi_tethering else MR.images.ic_wifi_off),
      null,
      Modifier.size(16.dp),
      tint = if (radio.isUsable) PopopxMeshInk else MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
    )
    Spacer(Modifier.width(10.dp))
    Text(
      if (radio.isUsable) cabinNeighbourhoodWords(neighbours, ttl) else cabinRadioWords(radio),
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      modifier = Modifier.weight(1f),
    )
    // A real refusal outranks the held line; the held line itself lives only as long as the queue.
    val note = failure?.let { cabinFailureWords(it) }
      ?: if (heldDepth > 0) cabinFailureWords(PopopxMeshSendFailure.PendingForward(heldDepth)) else null
    if (note != null) {
      Spacer(Modifier.width(8.dp))
      Text(
        note,
        style = PopopxTypeScale.caption,
        color = MaterialTheme.colors.error,
        maxLines = 2,
      )
    }
  }
}

/** `MeshPlazaView.composer`: the local nickname row and the one-line broadcast row, pinned above the bar. */
@Composable
private fun RoomComposer(
  nicknameDraft: MutableState<TextFieldValue>,
  draft: MutableState<TextFieldValue>,
  sendEnabled: Boolean,
  onSaveNickname: () -> Unit,
  onSend: () -> Unit,
) {
  Column(
    Modifier
      .fillMaxWidth()
      .padding(horizontal = CABIN_GUTTER)
      .padding(top = 8.dp, bottom = LocalPopopxTabBarReserve.current),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Row(
      Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Icon(
        painterResource(MR.images.ic_id_card),
        null,
        Modifier.size(18.dp),
        tint = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      )
      DefaultBasicTextField(
        modifier = Modifier
          .weight(1f)
          .heightIn(min = PopopxSize.control)
          .padding(horizontal = 8.dp, vertical = 10.dp),
        state = nicknameDraft,
        placeholder = {
          Text(
            stringResource(MR.strings.cabin_room_nickname_prompt),
            style = PopopxTypeScale.subheadline,
            color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          )
        },
        onValueChange = { nicknameDraft.value = it },
      )
      PopopxSecondaryButton(
        text = stringResource(MR.strings.cabin_nickname_save),
        modifier = Modifier.width(IntrinsicSize.Max),
        onClick = onSaveNickname,
      )
    }
    CabinSendRow(
      value = draft,
      fieldLabel = stringResource(MR.strings.cabin_composer_field),
      placeholder = stringResource(MR.strings.cabin_room_composer_prompt),
      action = stringResource(MR.strings.cabin_room_send_label),
      enabled = sendEnabled,
      onSubmit = onSend,
      actionIcon = MR.images.ic_send,
      bordered = false,
    )
  }
}

// MARK: - first-use guide

/**
 * The dismissible first-use card: what the near-field channel is, how it stands to the online
 * channel, and what "finding nearby devices" does not yet mean (PopopxCabinView.swift:3229-3289).
 * A card rather than a sheet, because the plaza is the thing being explained.
 */
@Composable
private fun PopopxCabinGuideCard(onDismiss: () -> Unit) {
  PopopxCard {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(PopopxSpace.xs)
    ) {
      Icon(painterResource(MR.images.ic_wifi_tethering), null, Modifier.size(PopopxSize.iconM), tint = PopopxMeshInk)
      Text(
        stringResource(MR.strings.cabin_guide_title),
        style = PopopxTypeScale.headline,
        color = MaterialTheme.colors.onBackground
      )
    }
    Spacer(Modifier.height(PopopxSpace.s))
    PopopxCabinGuideLine(MR.images.ic_wifi_off, stringResource(MR.strings.cabin_guide_offline))
    Spacer(Modifier.height(PopopxSpace.xs))
    PopopxCabinGuideLine(MR.images.ic_swap_horizontal_circle, stringResource(MR.strings.cabin_guide_switch))
    Spacer(Modifier.height(PopopxSpace.xs))
    PopopxCabinGuideLine(MR.images.ic_shield, stringResource(MR.strings.cabin_guide_distinction))
    Spacer(Modifier.height(PopopxSpace.s))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
      Box(
        Modifier
          .heightIn(min = PopopxSize.hitTarget)
          .clip(RoundedCornerShape(PopopxRadiusChip))
          .background(PopopxBrand)
          .clickable(onClick = onDismiss)
          .padding(horizontal = PopopxSpace.m),
        contentAlignment = Alignment.Center
      ) {
        Text(stringResource(MR.strings.cabin_guide_got_it), style = PopopxTypeScale.callout, color = PopopxOnBrand)
      }
    }
  }
}

@Composable
private fun PopopxCabinGuideLine(icon: ImageResource, text: String) {
  Row(verticalAlignment = Alignment.Top) {
    Icon(
      painterResource(icon),
      null,
      Modifier.padding(top = 2.dp).size(PopopxSize.iconS),
      tint = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
    )
    Spacer(Modifier.width(PopopxSpace.xs))
    Text(
      text,
      style = PopopxTypeScale.caption,
      color = MaterialTheme.colors.onBackground.copy(alpha = PopopxAlpha.secondary)
    )
  }
}

// MARK: - header capsules

/**
 * iOS' principal toolbar entry (`cabinPanelEntry`): the teal Cabin capsule that opens the old panel —
 * the nearby-node radar and the channels both live on that screen. Teal fill, `onMesh` ink, and the
 * tab bar's own glyph, so the entry reads as "this Cabin" rather than as another settings door.
 */
@Composable
private fun CabinPanelChip() {
  val hint = stringResource(MR.strings.cabin_room_panel_hint)
  PopopxPressable(onClick = { showPopopxCabinPanel() }) {
    Row(
      Modifier
        .heightIn(min = PopopxSize.control)
        .background(PopopxMesh, RoundedCornerShape(PopopxRadiusControl))
        .padding(horizontal = 10.dp)
        .semantics { contentDescription = hint },
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Icon(painterResource(MR.images.ic_wifi_tethering), null, Modifier.size(16.dp), tint = PopopxOnMesh)
      Text(
        stringResource(MR.strings.cabin_title),
        style = PopopxTypeScale.subheadline,
        color = PopopxOnMesh,
        maxLines = 1,
      )
    }
  }
}

/**
 * The top-trailing "Settings" capsule (`meshSettingsEntry`), kept from the previous root: the dot is
 * the fuse state — the same fact the first card in the settings centre reports — and the entry opens
 * that centre directly, without going through the panel.
 */
@Composable
private fun CabinSettingsCapsule(enabled: Boolean) {
  val entryLabel = stringResource(MR.strings.cabin_settings_entry)
  val stateWords = stringResource(
    if (enabled) MR.strings.cabin_settings_fuse_open else MR.strings.cabin_settings_fuse_closed
  )
  Row(
    Modifier
      .heightIn(min = PopopxSize.hitTarget)
      .background(PopopxSurface, RoundedCornerShape(PopopxRadiusControl))
      .clickable { showPopopxCabinSettings() }
      .padding(horizontal = 10.dp)
      .semantics {
        contentDescription = entryLabel
        stateDescription = stateWords
      },
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Icon(painterResource(MR.images.ic_settings), null, Modifier.size(16.dp), tint = PopopxMeshInk)
    Box(
      Modifier
        .size(6.dp)
        .background(
          if (enabled) PopopxMesh else MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.hint),
          CircleShape,
        )
    )
    Text(stringResource(MR.strings.cabin_settings_capsule), style = PopopxTypeScale.subheadline, maxLines = 1)
  }
}

/**
 * The iOS root bar's top-left back capsule on Android tokens: `ic_arrow_back_ios_new` + "Back", a
 * translucent surface fill (`PopopxSurface` at 88%) and the 0.5dp `PopopxHairlineStrong` edge — the
 * same edge every Android card strokes itself with, so it stays visible on the light canvas and on
 * the OLED ladder. `PopopxPressable` owns the spring press-scale and deliberately no haptic:
 * navigation is not a commit (`PopopxControls.kt` states that rule on the `haptic` parameter).
 * Under RTL `AutoMirroredIcon` flips the arrow and `Row` lays the word out on the mirrored side,
 * so the whole capsule reads right-to-left in Arabic.
 */
@Composable
private fun CabinBackCapsule(onBack: () -> Unit) {
  PopopxPressable(onClick = onBack) {
    Row(
      Modifier
        .heightIn(min = PopopxSize.control)
        .background(PopopxSurface.copy(alpha = 0.88f), RoundedCornerShape(PopopxRadiusControl))
        .border(PopopxSize.hairline, PopopxHairlineStrong, RoundedCornerShape(PopopxRadiusControl))
        .padding(horizontal = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      AutoMirroredIcon(
        painterResource(MR.images.ic_arrow_back_ios_new),
        null,
        Modifier.size(14.dp),
        tint = MaterialTheme.colors.onSurface,
      )
      Text(
        stringResource(MR.strings.back),
        style = PopopxTypeScale.subheadline,
        color = MaterialTheme.colors.onSurface,
        maxLines = 1,
      )
    }
  }
}

// MARK: - channels

/**
 * `PopopxCabinView.channelsCard`: the channel entries of the page. The hall, encrypted-channel and
 * offline-group screens are real local Bluetooth surfaces backed by the engine's Noise and group layers.
 */
@Composable
private fun PopopxCabinChannelsCard(
  enabled: Boolean,
  broadcastCount: Int,
  channelCount: Int,
  groupCount: Int,
  onHall: () -> Unit,
  onEncryptedChannels: () -> Unit,
  onGroups: () -> Unit,
) {
  PopopxSection(
    title = stringResource(MR.strings.cabin_channels_title),
    footnote = stringResource(MR.strings.cabin_channels_footnote),
  ) {
    PopopxPickerRow(
      label = stringResource(MR.strings.cabin_hall_row),
      value = when {
        !enabled -> stringResource(MR.strings.cabin_fuse_off_value)
        broadcastCount == 0 -> stringResource(MR.strings.cabin_hall_empty)
        else -> stringResource(MR.strings.cabin_hall_count, broadcastCount)
      },
      icon = MR.images.ic_forum,
      onClick = onHall,
      tint = PopopxMesh,
    )
    PopopxDivider()
    PopopxPickerRow(
      label = stringResource(MR.strings.cabin_channels_row),
      value = if (!enabled) {
        stringResource(MR.strings.cabin_fuse_off_value)
      } else {
        stringResource(MR.strings.cabin_encrypted_channels_value, channelCount)
      },
      icon = MR.images.ic_lock_filled,
      onClick = onEncryptedChannels,
      tint = PopopxMesh,
    )
    PopopxDivider()
    PopopxPickerRow(
      label = stringResource(MR.strings.cabin_groups_row),
      value = if (!enabled) {
        stringResource(MR.strings.cabin_fuse_off_value)
      } else {
        stringResource(MR.strings.cabin_groups_count, groupCount)
      },
      icon = MR.images.ic_group_filled,
      onClick = onGroups,
      tint = PopopxMesh,
    )
  }
}

// MARK: - master switch and radio

/**
 * The master switch + the radio + the time of the last broadcast heard within range, as the three facts
 * iOS keeps apart. A single "connected/disconnected" label would collapse them, and they disagree in real
 * life: the radio can be on with the fuse off, and the fuse on with nothing in range.
 */
@Composable
private fun PopopxCabinStatusCard(
  radio: PopopxBluetoothState,
  phase: PopopxMeshFusePhase,
  enabled: Boolean,
  latestBroadcastAt: Long?,
  nowMillis: Long,
  onToggle: (Boolean) -> Unit,
) {
  val busy = phase == PopopxMeshFusePhase.STARTING || phase == PopopxMeshFusePhase.STOPPING
  val windowSeconds = PopopxMeshConfig.default.peerReachabilityTimeout.toInt()
  PopopxSection(
    title = stringResource(MR.strings.cabin_status_title),
    footnote = if (enabled) {
      stringResource(MR.strings.cabin_status_footnote, windowSeconds)
    } else {
      stringResource(MR.strings.cabin_fuse_off_footnote)
    },
  ) {
    Row(
      Modifier.fillMaxWidth().heightIn(min = PopopxSize.control).padding(vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Column(Modifier.weight(1f)) {
        Text(stringResource(MR.strings.cabin_switch), style = PopopxTypeScale.headline)
        Spacer(Modifier.height(2.dp))
        Text(
          if (enabled) stringResource(MR.strings.cabin_fuse_note_on) else stringResource(MR.strings.cabin_fuse_note_off),
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
      }
      Spacer(Modifier.width(12.dp))
      PopopxSwitch(
        checked = enabled,
        onCheckedChange = onToggle,
        enabled = !busy,
      )
    }
    PopopxDivider()
    Row(
      Modifier.fillMaxWidth().padding(vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      PopopxIconBadge(
        if (radio.isUsable) MR.images.ic_wifi_tethering else MR.images.ic_wifi_off,
        if (radio.isUsable) PopopxMeshInk else MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      )
      Spacer(Modifier.width(12.dp))
      Column(Modifier.weight(1f)) {
        Text(
          cabinRadioWords(radio),
          style = PopopxTypeScale.body.copy(fontWeight = FontWeight.SemiBold),
        )
        Spacer(Modifier.height(2.dp))
        Text(
          radioFootnote(enabled, latestBroadcastAt, nowMillis),
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
      }
    }
  }
}

@Composable
private fun radioFootnote(enabled: Boolean, latestBroadcastAt: Long?, nowMillis: Long): String = when {
  !enabled -> stringResource(MR.strings.cabin_fuse_off_radio_note)
  latestBroadcastAt == null -> stringResource(MR.strings.cabin_no_broadcast_yet)
  else -> stringResource(MR.strings.cabin_last_broadcast, cabinSince(latestBroadcastAt, nowMillis))
}

// MARK: - nearby nodes (radar + per-device rows)

/**
 * `PopopxCabinNearbyCard` of iOS: the radar, the overflow note, the one real enable button when the master
 * switch is closed, and the per-device rows. The hop ceiling, TTL, silence window and dense-network
 * thresholds are read from `PopopxMeshConfig`, the same constants the iOS view cites, rather than passed in.
 */
@Composable
internal fun PopopxCabinNearbyCard(
  peers: List<PopopxMeshPeer>,
  radio: PopopxBluetoothState,
  enabled: Boolean,
  nowMillis: Long,
  onOpenChat: (PopopxMeshPeer) -> Unit,
  onTurnOnFuse: () -> Unit,
  onRescan: () -> Unit,
) {
  val hopCap = PopopxMeshConfig.default.fragmentRelayTtlCap
  val broadcastTTL = PopopxMeshConfig.default.ttlDefault
  val denseHopCap = PopopxMeshConfig.default.denseBroadcastTtlCap
  val highDegreeThreshold = PopopxMeshConfig.default.highDegreeThreshold
  val windowSeconds = PopopxMeshConfig.default.peerReachabilityTimeout.toInt()
  // A closed master switch means no scanning and no relaying, so a table left over from before it was
  // closed must not stay on screen looking alive; iOS' fold answers with empty tables in that case too.
  val visible = if (enabled) peers else emptyList()
  val directCount = visible.count { it.isDirect }
  val footnote = when {
    !enabled -> stringResource(MR.strings.cabin_fuse_off_footnote)
    directCount > highDegreeThreshold -> stringResource(MR.strings.cabin_nearby_dense_note, highDegreeThreshold, denseHopCap)
    else -> stringResource(
      MR.strings.cabin_nearby_footnote,
      windowSeconds,
      PopopxCabinReach.METRES_PER_HOP,
      broadcastTTL,
      cabinReachRadius(broadcastTTL),
    )
  }
  PopopxSection(
    title = stringResource(MR.strings.cabin_nearby_title, hopCap),
    footnote = footnote,
  ) {
    PopopxCabinRadar(
      peers = visible,
      hopCap = hopCap,
      markerLimit = RADAR_MARKER_LIMIT,
      scanning = enabled && radio.isUsable,
      nowMillis = nowMillis,
    )
    if (visible.size > RADAR_MARKER_LIMIT) {
      Text(
        stringResource(MR.strings.cabin_radar_overflow, visible.size, RADAR_MARKER_LIMIT),
        style = PopopxTypeScale.subheadline,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
      )
    } else {
      Spacer(Modifier.height(16.dp))
    }
    when {
      !enabled -> PopopxPrimaryButton(
        text = stringResource(MR.strings.cabin_fuse_turn_on),
        icon = MR.images.ic_wifi_tethering,
        modifier = Modifier.fillMaxWidth(),
        onClick = onTurnOnFuse,
      )
      visible.isEmpty() -> {
        Text(
          if (radio.isUsable) {
            stringResource(MR.strings.cabin_nearby_empty_scanning)
          } else {
            cabinRadioWords(radio)
          },
          style = PopopxTypeScale.subheadline,
          color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
        )
        Spacer(Modifier.height(8.dp))
        PopopxSecondaryButton(
          text = stringResource(MR.strings.cabin_nearby_rescan),
          icon = MR.images.ic_refresh,
          modifier = Modifier.fillMaxWidth(),
          onClick = onRescan,
        )
      }
      else -> visible.forEachIndexed { index, peer ->
        PopopxCabinNodeRow(
          peer = peer,
          reachable = cabinIsReachable(peer, nowMillis),
          nowMillis = nowMillis,
          onOpenChat = { onOpenChat(peer) },
        )
        if (index < visible.size - 1) PopopxDivider()
      }
    }
  }
}

/** The radar draws at most this many dots on one screen; the extras are still listed in full in the rows below. */
private const val RADAR_MARKER_LIMIT = 12

/** The pulse radius the reduced-motion radar holds: mid-travel, so the ring is visible and still. */
private const val STATIC_RADAR_PULSE = 0.5f

private val radarSide = 144.dp
private val radarDotSide = 20.dp

/**
 * The concentric radar of nearby nodes. The static part is rings + hop numbers; the moving ring is one
 * teal pulse travelling outward, held still when the system asks for reduced motion. Position uses only
 * two real numbers: radius = hops / ceiling, angle = the index spread evenly around the circle. There is
 * no fake data.
 */
@Composable
private fun PopopxCabinRadar(
  peers: List<PopopxMeshPeer>,
  hopCap: Int,
  markerLimit: Int,
  scanning: Boolean,
  nowMillis: Long,
) {
  val mesh = PopopxMesh
  val reduced = popopxReducedMotion()
  val shown = peers.take(markerLimit)
  val onlineCount = peers.count { cabinIsReachable(it, nowMillis) }
  val label = stringResource(MR.strings.cabin_radar_label, onlineCount, peers.size)
  val pulse by if (reduced) {
    remember { mutableStateOf(STATIC_RADAR_PULSE) }
  } else {
    val transition = rememberInfiniteTransition(label = "popopx-cabin-radar")
    transition.animateFloat(
      initialValue = 0f,
      targetValue = 1f,
      animationSpec = infiniteRepeatable(
        animation = tween(durationMillis = PopopxDuration.radar, easing = LinearOutSlowInEasing),
        repeatMode = RepeatMode.Restart,
      ),
      label = "popopx-cabin-radar-pulse",
    )
  }
  Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
    Box(
      Modifier
        .size(radarSide)
        .semantics { contentDescription = label },
      contentAlignment = Alignment.Center,
    ) {
      Canvas(Modifier.fillMaxSize()) {
        val stroke = 1.5.dp.toPx()
        val half = size.minDimension / 2
        for (index in 0..2) {
          // The further out, the more solid; the outermost ring is the hop-ceiling ring.
          val pad = size.minDimension * (0.055f + 0.135f * (2 - index))
          drawCircle(
            color = mesh.copy(alpha = 0.16f + 0.10f * index),
            radius = half - pad,
            style = Stroke(width = stroke),
          )
        }
        if (scanning) {
          val scale = 0.18f + 0.82f * pulse
          drawCircle(
            color = mesh.copy(alpha = 0.6f - 0.54f * pulse),
            radius = half * scale,
            style = Stroke(width = stroke),
          )
        }
      }
      shown.forEachIndexed { index, peer ->
        val hops = peer.hopCount.coerceIn(0, max(hopCap, 1))
        val radius: Dp = (radarSide / 2) * (0.18f + 0.74f * hops / max(hopCap, 1))
        val degrees = index.toFloat() / max(shown.size, 1) * 360f - 90f
        val radians = degrees * PI.toFloat() / 180f
        val dx: Dp = radius * cos(radians)
        val dy: Dp = radius * sin(radians)
        val online = cabinIsReachable(peer, nowMillis)
        Box(
          Modifier
            .offset {
              IntOffset(
                (dx - radarDotSide / 2).roundToPx(),
                (dy - radarDotSide / 2).roundToPx(),
              )
            }
            .size(radarDotSide)
            .background(if (online) mesh else Color.Transparent, CircleShape)
            .then(
              if (online) {
                Modifier
              } else {
                Modifier.border(
                  PopopxSize.focusRing,
                  MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.hint),
                  CircleShape,
                )
              }
            ),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            peer.hopCount.toString(),
            style = PopopxTypeScale.metricSmall,
            color = if (online) PopopxOnMesh else MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
          )
        }
      }
      // The centre is this device: the mesh ink carries "this device is itself in the mesh".
      Box(
        Modifier.size(28.dp).background(PopopxMeshInk.copy(alpha = PopopxAlpha.washStrong), CircleShape),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          painterResource(MR.images.ic_wifi_tethering),
          null,
          Modifier.size(14.dp),
          tint = PopopxMeshInk,
        )
      }
    }
  }
}

/** One device row of the nearby card and of the encrypted-channel lists: name, route facts, hop badge. */
@Composable
internal fun PopopxCabinNodeRow(
  peer: PopopxMeshPeer,
  reachable: Boolean,
  nowMillis: Long,
  onOpenChat: () -> Unit,
) {
  val key = cabinPeerKey(peer)
  val label = cabinPeerLabel(peer.nickname, key, peer.peerID.hex)
  val parts = mutableListOf(
    if (peer.isDirect) stringResource(MR.strings.cabin_link_direct) else stringResource(MR.strings.cabin_link_relayed),
    stringResource(MR.strings.cabin_last_heard, cabinSince(peer.lastSeenAtMillis, nowMillis)),
  )
  peer.rssi?.let { parts.add("${it.toInt()} dBm") }
  if (!reachable) parts.add(stringResource(MR.strings.cabin_out_of_range))
  if (key == null) parts.add(stringResource(MR.strings.cabin_no_key_mark))
  Row(
    Modifier
      .fillMaxWidth()
      .heightIn(min = PopopxSize.hitTarget)
      .clip(RoundedCornerShape(10.dp))
      .clickable(enabled = key != null, onClick = onOpenChat)
      .padding(vertical = 8.dp, horizontal = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
      Box(
        Modifier
          .fillMaxSize()
          .border(
            PopopxSize.focusRing,
            if (reachable) PopopxMesh else MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.hint),
            CircleShape,
          )
      )
      if (reachable) Box(Modifier.size(4.dp).background(PopopxMesh, CircleShape))
    }
    Spacer(Modifier.width(12.dp))
    Column(Modifier.weight(1f)) {
      val fallback = peer.nickname.isNullOrBlank()
      Text(
        label,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        // A fallback label is a machine value (a key or wire-id prefix) and keeps its LTR order under RTL.
        style = PopopxTypeScale.body.copy(
          fontWeight = FontWeight.SemiBold,
          textDirection = if (fallback) TextDirection.Ltr else TextDirection.Content,
        ),
      )
      Spacer(Modifier.height(2.dp))
      Text(
        parts.joinToString(" · "),
        style = PopopxTypeScale.subheadline,
        color = MaterialTheme.colors.onSurface.copy(alpha = PopopxAlpha.secondary),
      )
    }
    Spacer(Modifier.width(8.dp))
    CabinHopBadge(peer.hopCount)
  }
}

// MARK: - failure words

/** `MeshPlazaView.words(for:)`, branch for branch — including the radio case, which reuses the page's wording. */
@Composable
internal fun cabinFailureWords(failure: PopopxMeshSendFailure): String = when (failure) {
  is PopopxMeshSendFailure.NoLinkToPeer -> stringResource(MR.strings.cabin_fail_no_link)
  is PopopxMeshSendFailure.LinkDropped -> stringResource(MR.strings.cabin_fail_link_dropped)
  is PopopxMeshSendFailure.TtlExhausted -> stringResource(MR.strings.cabin_fail_ttl_exhausted)
  is PopopxMeshSendFailure.Oversized ->
    stringResource(MR.strings.cabin_fail_oversized, failure.payloadBytes, failure.limitBytes)
  is PopopxMeshSendFailure.NoSessionWithPeer -> stringResource(MR.strings.cabin_fail_no_session)
  is PopopxMeshSendFailure.RadioUnavailable -> cabinRadioWords(failure.state)
  is PopopxMeshSendFailure.PendingForward ->
    stringResource(MR.strings.cabin_fail_pending_forward, failure.queued)
}

/** One bubble's worth of text on one screen — `PopopxMeshPlazaModel.maxDraftCharacters`. */
internal const val CABIN_MAX_DRAFT_CHARACTERS: Int = 512

private val CABIN_GUTTER = 16.dp
private val CABIN_SECTION_GAP = 24.dp

/** The back-swipe strip each edge must be started in, and the inward travel that commits the back — the iOS values at `PopopxCabinView.swift` (`backEdgeStrip` / `backSwipeDistance`), 1:1. */
private val CABIN_BACK_EDGE_STRIP = 28.dp
private val CABIN_BACK_SWIPE_DISTANCE = 72.dp
