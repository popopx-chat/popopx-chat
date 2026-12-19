package chat.popopx.app.mesh

import chat.popopx.common.mesh.PopopxBluetoothState
import chat.popopx.common.mesh.PopopxMeshBody
import chat.popopx.common.mesh.PopopxMeshControlFrame
import chat.popopx.common.mesh.PopopxMeshEvent
import chat.popopx.common.mesh.PopopxMeshEventHub
import chat.popopx.common.mesh.PopopxMeshInbound
import chat.popopx.common.mesh.PopopxMeshPeer
import chat.popopx.common.mesh.PopopxMeshPeerID
import chat.popopx.common.mesh.PopopxMeshSendFailure
import chat.popopx.common.mesh.meshHex
import chat.popopx.common.views.cabin.PopopxCabinStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Cabin's own reduction of the mesh's event stream. iOS drives `PopopxMeshStateSource.ingest(_:)` the
 * same way in its tests — no radio, no hub — because the ordering, the dedup and the split between the
 * plaza and a private thread are the whole of what this type is.
 */
class PopopxCabinStoreTest {
  private fun peerID(seed: Int): PopopxMeshPeerID =
    PopopxMeshPeerID.of(ByteArray(8) { index -> if (index == 0) seed.toByte() else 0x10.toByte() })!!

  private fun peer(seed: Int, nickname: String? = null, direct: Boolean = true): PopopxMeshPeer =
    PopopxMeshPeer(
      peerID = peerID(seed),
      meshPublicKey = null,
      nickname = nickname,
      hopCount = if (direct) 0 else 2,
      lastSeenAtMillis = 1_700_000_000_000L,
      rssi = null,
      isDirect = direct,
    )

  private fun inbound(
    id: String,
    seed: Int,
    text: String,
    broadcast: Boolean,
    meshKey: ByteArray? = null,
  ): PopopxMeshInbound = PopopxMeshInbound(
    messageId = id,
    sender = peerID(seed),
    senderMeshPublicKey = meshKey,
    recipient = if (broadcast) null else peerID(0x7F),
    hopCount = 1,
    isBroadcast = broadcast,
    receivedAtMillis = 1_700_000_000_000L,
    body = PopopxMeshBody.Text(text),
  )

  @Test
  fun peersArriveOnceAndStayOrderedByWireId() {
    val store = PopopxCabinStore(PopopxMeshEventHub())
    store.ingest(PopopxMeshEvent.PeerAppeared(peer(0x30, nickname = "third")))
    store.ingest(PopopxMeshEvent.PeerAppeared(peer(0x10, nickname = "first")))
    store.ingest(PopopxMeshEvent.PeerAppeared(peer(0x20, nickname = "second")))
    assertEquals(listOf("first", "second", "third"), store.peers.value.mapNotNull { it.nickname })

    // The same id again replaces in place rather than adding a row the plaza would show twice.
    store.ingest(PopopxMeshEvent.PeerAppeared(peer(0x20, nickname = "renamed")))
    assertEquals(3, store.peers.value.size)
    assertEquals(listOf("first", "renamed", "third"), store.peers.value.mapNotNull { it.nickname })

    store.ingest(PopopxMeshEvent.PeerDisappeared(peerID(0x10)))
    assertEquals(listOf("renamed", "third"), store.peers.value.mapNotNull { it.nickname })
  }

  @Test
  fun thePlazaAndADirectThreadAreSeparateStreamsAndControlFramesAreNeither() {
    val store = PopopxCabinStore(PopopxMeshEventHub())
    store.ingest(PopopxMeshEvent.Inbound(inbound("b1", 0x11, "plaza", broadcast = true)))
    store.ingest(PopopxMeshEvent.Inbound(inbound("d1", 0x22, "private", broadcast = false)))
    assertEquals(listOf("plaza"), store.broadcasts.value.map { it.text })
    assertEquals(listOf("private"), store.privateThreads.value.getValue(peerID(0x22).hex).map { it.text })
    assertEquals(1, store.privateThreads.value.size)

    val control = PopopxMeshInbound(
      messageId = "c1",
      sender = peerID(0x33),
      senderMeshPublicKey = null,
      recipient = null,
      hopCount = 1,
      isBroadcast = true,
      receivedAtMillis = 1_700_000_000_000L,
      body = PopopxMeshBody.Binary(byteArrayOf(1, 2, 3)),
    )
    store.ingest(PopopxMeshEvent.Inbound(control))
    assertEquals(1, store.broadcasts.value.size)
  }

  @Test
  fun aNeighbourIsHeardAndAnsweredInTheSameThread() {
    val store = PopopxCabinStore(PopopxMeshEventHub())
    val key = ByteArray(32) { (it + 1).toByte() }
    val keyHex = key.meshHex()

    // The bug this pins: an inbound was filed under the 8-byte wire id while the composer filed the reply
    // under the public key, so one conversation had two map entries and the 1:1 panel — which reads only
    // the key it selected — showed one direction and an empty thread for the other.
    store.ingest(PopopxMeshEvent.Inbound(inbound("d1", 0x22, "from the peer", broadcast = false, meshKey = key)))
    store.noteLocalPrivate("to the peer", keyHex, "p1", refusal = null)

    assertEquals(1, store.privateThreads.value.size)
    assertEquals(listOf("from the peer", "to the peer"), store.privateThreads.value.getValue(keyHex).map { it.text })
    // The row carries the address a tap needs, because `send()` takes the public key and not the wire id.
    assertEquals(keyHex, store.privateThreads.value.getValue(keyHex).first().meshPublicKeyHex)
    assertNull(store.privateThreads.value.getValue(keyHex).last().meshPublicKeyHex)

    // The control: a sender whose key the mesh never learned is still listed, under the only identity
    // there is, and does not fold into the keyed thread of a different neighbour.
    store.ingest(PopopxMeshEvent.Inbound(inbound("d2", 0x33, "no key yet", broadcast = false)))
    assertEquals(2, store.privateThreads.value.size)
    val byWireId = store.privateThreads.value.getValue(peerID(0x33).hex)
    assertEquals(listOf("no key yet"), byWireId.map { it.text })
    assertNull(byWireId.single().meshPublicKeyHex)
  }

  @Test
  fun aFloodKeepsOnlyTheNewestWindowAndNeverGrowsForever() {
    val store = PopopxCabinStore(PopopxMeshEventHub(), capacity = 3)
    (1..5).forEach { index ->
      store.ingest(PopopxMeshEvent.Inbound(inbound("m$index", 0x11, "text $index", broadcast = true)))
    }
    assertEquals(listOf("text 3", "text 4", "text 5"), store.broadcasts.value.map { it.text })
  }

  @Test
  fun aSendFailureMarksTheRowAwaitingRelayAndNothingElse() {
    val store = PopopxCabinStore(PopopxMeshEventHub())
    store.noteLocal("mine", "local-1")
    store.noteLocal("also mine", "local-2")
    store.ingest(PopopxMeshEvent.SendFailed("local-1", peerID(0x11), PopopxMeshSendFailure.NoLinkToPeer))
    // iOS has no red "not delivered" row state: a link that was gone at send time leaves the post
    // in the timeline marked as waiting for a relay, and that is the only row the event touches.
    assertEquals(listOf(true, false), store.broadcasts.value.map { it.awaitingRelay })
    assertTrue(store.broadcasts.value.first().mine)
  }

  @Test
  fun aPrivateSendFailureMarksOnlyThatThread() {
    val store = PopopxCabinStore(PopopxMeshEventHub())
    val key = peerID(0x22).hex
    store.noteLocalPrivate("to peer", key, "p1", refusal = null)
    store.noteLocal("to plaza", "b1")
    store.ingest(PopopxMeshEvent.SendFailed("p1", peerID(0x22), PopopxMeshSendFailure.LinkDropped))
    assertTrue(store.privateThreads.value.getValue(key).single().awaitingRelay)
    assertFalse(store.broadcasts.value.single().awaitingRelay)
  }

  @Test
  fun aDecryptedDirectFrameProvesTheChannelAndAnInvitationIsKeptOnePerPeer() {
    val store = PopopxCabinStore(PopopxMeshEventHub())
    val key = ByteArray(32) { (it + 3).toByte() }
    val keyHex = key.meshHex()

    // A flood is readable without any session, so it must not count as a channel.
    store.ingest(PopopxMeshEvent.Inbound(inbound("b1", 0x11, "flood", broadcast = true, meshKey = key)))
    assertEquals(emptySet<String>(), store.channels.value)

    // A sealed 1:1 that decrypts could not have been read without the session this list counts.
    store.ingest(PopopxMeshEvent.Inbound(inbound("d1", 0x22, "sealed", broadcast = false, meshKey = key)))
    assertEquals(setOf(keyHex), store.channels.value)

    val first = PopopxMeshInbound(
      messageId = "c1",
      sender = peerID(0x22),
      senderMeshPublicKey = key,
      recipient = peerID(0x7F),
      hopCount = 1,
      isBroadcast = false,
      receivedAtMillis = 1_000L,
      body = PopopxMeshBody.Control(PopopxMeshControlFrame.PairingRequest("link-a")),
    )
    store.ingest(PopopxMeshEvent.Inbound(first))
    assertEquals(listOf("link-a"), store.pendingPairings.value.map { it.inviteLink })

    // A repeat from the same key replaces its earlier invitation instead of stacking a second card.
    store.ingest(
      PopopxMeshEvent.Inbound(
        PopopxMeshInbound(
          messageId = "c2",
          sender = peerID(0x22),
          senderMeshPublicKey = key,
          recipient = peerID(0x7F),
          hopCount = 1,
          isBroadcast = false,
          receivedAtMillis = 2_000L,
          body = PopopxMeshBody.Control(PopopxMeshControlFrame.PairingRequest("link-b")),
        )
      )
    )
    assertEquals(listOf("link-b"), store.pendingPairings.value.map { it.inviteLink })
    assertEquals(2_000L, store.pendingPairings.value.single().receivedAtMillis)

    // A frame from a sender whose key is unresolved cannot be filed under a key, so it is not an invitation here.
    store.ingest(
      PopopxMeshEvent.Inbound(
        PopopxMeshInbound(
          messageId = "c3",
          sender = peerID(0x44),
          senderMeshPublicKey = null,
          recipient = peerID(0x7F),
          hopCount = 1,
          isBroadcast = false,
          receivedAtMillis = 3_000L,
          body = PopopxMeshBody.Control(PopopxMeshControlFrame.PairingRequest("link-c")),
        )
      )
    )
    assertEquals(1, store.pendingPairings.value.size)

    // The fuse's teardown keeps nothing: a closed switch leaves no "channel established" behind it.
    store.stop()
    assertEquals(emptySet<String>(), store.channels.value)
    assertEquals(emptyList(), store.pendingPairings.value)
  }

  // The composers' 「待转发」 line reads this depth, not the throw that queued the post: it must
  // follow the queue down to empty, or the line would outlive the condition it states.
  @Test
  fun theHeldQueueDepthFollowsTheEngineDownToEmpty() {
    val store = PopopxCabinStore(PopopxMeshEventHub())
    store.ingest(PopopxMeshEvent.PendingForwardHeld(3))
    assertEquals(3, store.pendingForwardDepth.value)
    store.ingest(PopopxMeshEvent.PendingForwardDrained)
    assertEquals(0, store.pendingForwardDepth.value)
  }

  @Test
  fun startingHoldsOneHubSlotAndStoppingHoldsNoneAndRetainsNothing() {
    val hub = PopopxMeshEventHub()
    val store = PopopxCabinStore(hub)
    store.ingest(PopopxMeshEvent.BluetoothState(PopopxBluetoothState.POWERED_ON))
    store.ingest(PopopxMeshEvent.PeerAppeared(peer(0x10)))
    store.ingest(PopopxMeshEvent.PendingForwardHeld(2))
    store.noteLocal("kept?", "x1")
    assertEquals(0, hub.subscriberCount)

    store.start()
    store.start()
    assertEquals(1, hub.subscriberCount)
    assertTrue(store.isPumping)

    store.stop()
    assertEquals(0, hub.subscriberCount)
    assertFalse(store.isPumping)
    assertEquals(PopopxBluetoothState.UNKNOWN, store.radioState.value)
    assertEquals(emptyList(), store.peers.value)
    assertEquals(emptyList(), store.broadcasts.value)
    assertEquals(emptyMap(), store.privateThreads.value)
    assertEquals(0, store.pendingForwardDepth.value)
  }
}
