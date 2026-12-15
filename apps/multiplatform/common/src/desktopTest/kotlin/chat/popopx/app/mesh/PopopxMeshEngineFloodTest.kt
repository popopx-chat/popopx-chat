package chat.popopx.app.mesh

import chat.popopx.common.mesh.PopopxBluetoothState
import chat.popopx.common.mesh.PopopxMeshConfig
import chat.popopx.common.mesh.PopopxMeshEngine
import chat.popopx.common.mesh.PopopxMeshBody
import chat.popopx.common.mesh.PopopxMeshEvent
import chat.popopx.common.mesh.PopopxMeshEventHub
import chat.popopx.common.mesh.PopopxMeshHopPolicy
import chat.popopx.common.mesh.PopopxMeshIdentity
import chat.popopx.common.mesh.PopopxMeshMessageType
import chat.popopx.common.mesh.PopopxMeshPacket
import chat.popopx.common.mesh.PopopxMeshSendError
import chat.popopx.common.mesh.PopopxMeshSendFailure
import chat.popopx.common.mesh.meshHex
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The flood rules, tested against an in-memory radio. Every case here is a claim about
 * `PopopxMeshEngine.swift` that the port must keep: a packet is forwarded once with one hop less, never
 * back out of the link it came in on, and never twice.
 */
class PopopxMeshEngineFloodTest {
  private fun engineWith(
    transport: FakeMeshTransport,
    hub: PopopxMeshEventHub = PopopxMeshEventHub(),
    config: PopopxMeshConfig = PopopxMeshConfig.default,
    now: () -> Long = { 1_700_000_000_000L },
  ): Pair<PopopxMeshEngine, EventLog> {
    val engine = PopopxMeshEngine(
      config = config,
      transport = transport,
      hub = hub,
      secrets = FakeMeshSecrets(),
      nowMillis = now,
      // Pinned, so the relay's jitter (0.008...0.025s of delay on the engine thread) cannot make a case flaky.
      relayDelay = { 0.0 },
    )
    return engine to EventLog(hub.subscribe())
  }

  private fun foreignIdentity(): PopopxMeshIdentity = PopopxMeshIdentity.generate()

  private fun incoming(
    peer: PopopxMeshIdentity,
    type: PopopxMeshMessageType,
    ttl: Int,
    payload: ByteArray,
    recipient: ByteArray? = null,
  ): ByteArray = PopopxMeshPacket(
    version = 1,
    type = type.wireValue,
    ttl = ttl,
    timestamp = 1_700_000_000_000L,
    senderID = peer.peerID.bytes,
    recipientID = recipient,
    payload = payload,
  ).encoded(padded = false)!!

  @Test
  fun startingHandsTheDelegateToTheRadioAndPublishesItsState() = runBlocking {
    val transport = FakeMeshTransport()
    val (engine, events) = engineWith(transport)
    try {
      engine.start()
      assertEquals(1, transport.startCount)
      assertTrue(engine.isRunning)
      assertNotNull(transport.sink)
      assertTrue(
        events.drain().any {
          it is PopopxMeshEvent.BluetoothState && it.state == PopopxBluetoothState.POWERED_ON
        }
      )
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  @Test
  fun broadcastLeavesOnEveryWritableLinkWithTheDefaultTTL() = runBlocking {
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("a"), meshLink("b")))
    val (engine, events) = engineWith(transport)
    try {
      engine.start()
      events.drain()
      val id = engine.sendBroadcast("hello mesh")
      assertEquals(2, transport.sent.size)
      val packet = transport.packets().first()
      assertEquals(PopopxMeshMessageType.MESSAGE.wireValue, packet.type)
      assertEquals(chat.popopx.common.mesh.PopopxMeshHopPolicy.DEFAULT_HOP_TTL, packet.ttl)
      assertEquals("hello mesh", String(packet.payload, Charsets.UTF_8))
      assertEquals(id, packet.packetID.meshHex())
      assertEquals(emptyList(), events.drain().filterIsInstance<PopopxMeshEvent.SendFailed>())
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  @Test
  fun broadcastWithNoWritableLinkIsHeldForTheNextLinkRatherThanLost() = runBlocking {
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("a", writable = false)))
    val (engine, events) = engineWith(transport)
    try {
      engine.start()
      events.drain()
      // iOS' contract (`PopopxMeshEngine.swift:288-308, 490-503`): a usable radio with no writable
      // link is not a failure — the post is held for the next link and the caller told 「待转发」.
      val thrown = assertFailsWith<PopopxMeshSendError> {
        engine.sendBroadcast("nobody to hear it yet")
      }
      assertTrue(thrown.failure is PopopxMeshSendFailure.PendingForward, "reported as ${thrown.failure}")
      assertEquals(1, (thrown.failure as PopopxMeshSendFailure.PendingForward).queued)
      assertEquals(emptyList(), events.drain().filterIsInstance<PopopxMeshEvent.SendFailed>())
      assertEquals(0, transport.sent.size)

      // The next writable link takes the held post out of the queue unchanged.
      transport.linkList[0] = meshLink("a", writable = true)
      transport.sink!!.didBecomeWritable(meshLink("a"))
      withTimeout(3_000) { while (transport.sent.isEmpty()) delay(10) }
      assertEquals(listOf("a"), transport.sent.map { it.second })
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  // A composer's 「待转发」 line must not outlive the queue it describes: the queue states its live
  // depth while held, and one drained notice the moment a link carries everything out.
  @Test
  fun aHeldQueueStatesItsLiveDepthAndSaysWhenItIsEmpty() = runBlocking {
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("a", writable = false)))
    val (engine, events) = engineWith(transport)
    try {
      engine.start()
      events.drain()
      assertFailsWith<PopopxMeshSendError> { engine.sendBroadcast("first") }
      assertFailsWith<PopopxMeshSendError> { engine.sendBroadcast("second") }
      assertEquals(
        listOf(1, 2),
        events.drain().filterIsInstance<PopopxMeshEvent.PendingForwardHeld>().map { it.depth },
        "each held broadcast publishes the depth the queue is at",
      )
      transport.linkList[0] = meshLink("a", writable = true)
      transport.sink!!.didBecomeWritable(meshLink("a"))
      withTimeout(3_000) { while (transport.sent.size < 2) delay(10) }
      withTimeout(3_000) {
        var drained = false
        while (!drained) drained = events.channel.receive() is PopopxMeshEvent.PendingForwardDrained
      }
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  // The fuse rule: a queue must not outlive the radio, and the depth line it drew goes with it.
  @Test
  fun aRadioThatDiesDropsHeldBroadcastsAndSaysTheQueueIsEmpty() = runBlocking {
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("a", writable = false)))
    val (engine, events) = engineWith(transport)
    try {
      engine.start()
      events.drain()
      assertFailsWith<PopopxMeshSendError> { engine.sendBroadcast("nobody yet") }
      events.drain()
      transport.radio = PopopxBluetoothState.POWERED_OFF
      transport.sink!!.didUpdateState(PopopxBluetoothState.POWERED_OFF)
      withTimeout(3_000) {
        var drained = false
        while (!drained) drained = events.channel.receive() is PopopxMeshEvent.PendingForwardDrained
      }
      // And a radio that is off refuses outright: nothing is re-held to wait for a link it cannot get.
      val refused = assertFailsWith<PopopxMeshSendError> { engine.sendBroadcast("after the radio died") }
      assertTrue(refused.failure is PopopxMeshSendFailure.RadioUnavailable, "reported as ${refused.failure}")
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  @Test
  fun aForeignBroadcastIsRelayedOnceOneHopLessAndNotBackOutItsOwnLink() = runBlocking {
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("in"), meshLink("out"), meshLink("other")))
    val (engine, events) = engineWith(transport)
    val peer = foreignIdentity()
    try {
      engine.start()
      events.drain()
      val data = incoming(peer, PopopxMeshMessageType.MESSAGE, ttl = 5, payload = "flood me".toByteArray())
      // receive() rather than the transport's delegate hop: the latter is a launch and would not be done
      // by the time the next line asserts.
      engine.receive(data, "in")
      val linkIDs = transport.sent.map { it.second }
      assertEquals(listOf("other", "out"), linkIDs.sorted())
      assertFalse(linkIDs.contains("in"))
      val relayed = transport.packets().first()
      assertEquals(4, relayed.ttl)
      assertEquals(peer.peerID.bytes.toList(), relayed.senderID.toList())
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  @Test
  fun theSamePacketSeenTwiceIsNotFloodedTwice() = runBlocking {
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("in"), meshLink("out")))
    val (engine, events) = engineWith(transport)
    val peer = foreignIdentity()
    try {
      engine.start()
      events.drain()
      val data = incoming(peer, PopopxMeshMessageType.MESSAGE, ttl = 5, payload = "one flood".toByteArray())
      engine.receive(data, "in")
      val afterFirst = transport.sent.size
      engine.receive(data, "in")
      assertEquals(afterFirst, transport.sent.size)
      assertEquals(1, afterFirst)
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  @Test
  fun aPacketThatDiesAtOurDoorIsNotRelayed() = runBlocking {
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("in"), meshLink("out")))
    val (engine, events) = engineWith(transport)
    val peer = foreignIdentity()
    try {
      engine.start()
      events.drain()
      val data = incoming(peer, PopopxMeshMessageType.MESSAGE, ttl = 1, payload = "last hop".toByteArray())
      engine.receive(data, "in")
      assertEquals(0, transport.sent.size)
      // It is still delivered, and the hop count says where it has been: ttl 1 means it reached us after
      // defaultHopTTL - 1 hops, which is exactly what stops it travelling further.
      val inbound = events.drain().filterIsInstance<PopopxMeshEvent.Inbound>()
      assertEquals(1, inbound.size)
      assertEquals(PopopxMeshHopPolicy.defaultHopTTL - 1, inbound.first().inbound.hopCount)
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  @Test
  fun hopCountIsTheHopsItTookNotTheTTLWeHandedOut() = runBlocking {
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("in"), meshLink("out")))
    val (engine, events) = engineWith(transport)
    val peer = foreignIdentity()
    try {
      engine.start()
      events.drain()
      engine.receive(
        incoming(peer, PopopxMeshMessageType.MESSAGE, ttl = 4, payload = "two hops".toByteArray()),
        "in",
      )
      val inbound = events.drain().filterIsInstance<PopopxMeshEvent.Inbound>().single()
      assertEquals(
        PopopxMeshHopPolicy.defaultHopTTL - 4,
        inbound.inbound.hopCount,
      )
      assertTrue(inbound.inbound.isBroadcast)
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  @Test
  fun aDenseNeighbourhoodClampsBroadcastsButNotDirectedTraffic() = runBlocking {
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("in")))
    val (engine, events) = engineWith(transport)
    val peers = List(PopopxMeshConfig.default.highDegreeThreshold + 1) { foreignIdentity() }
    try {
      engine.start()
      events.drain()
      peers.forEach { peer ->
        val payload = "{\"${PopopxMeshEngine.ANNOUNCE_PUBLIC_KEY_FIELD}\":\"${peer.meshPublicKeyHex}\"}"
        engine.receive(
          incoming(peer, PopopxMeshMessageType.ANNOUNCE, ttl = 1, payload = payload.toByteArray()),
          "in",
        )
      }
      assertEquals(peers.size, engine.directNeighbourCount())
      transport.linkList = mutableListOf(meshLink("out"))
      transport.sent.clear()
      engine.sendBroadcast("dense room")
      assertEquals(PopopxMeshConfig.default.denseBroadcastTtlCap, transport.packets().first().ttl)
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  /**
   * The one case that does go through the radio's delegate: `didReceive` hands the frame to a coroutine
   * rather than processing it inline, so the only honest wait is for the event the receive publishes.
   */
  @Test
  fun aFrameFromTheRadioReachesTheEngineThroughTheDelegateSeam() = runBlocking {
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("in"), meshLink("out")))
    val (engine, events) = engineWith(transport)
    val peer = foreignIdentity()
    try {
      engine.start()
      events.drain()
      transport.sink!!.didReceive(
        incoming(peer, PopopxMeshMessageType.MESSAGE, ttl = 1, payload = "through the seam".toByteArray()),
        "in",
      )
      val inbound = events.awaitInbound().inbound
      assertEquals("through the seam", (inbound.body as? PopopxMeshBody.Text)?.text)
      assertEquals(PopopxMeshHopPolicy.defaultHopTTL - 1, inbound.hopCount)
      assertEquals(0, transport.sent.size)
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  @Test
  fun stoppingClearsTheCurrentEngineAndLeavesNoDelegateBehind() = runBlocking {
    val transport = FakeMeshTransport()
    val (engine, _) = engineWith(transport)
    engine.start()
    assertEquals(engine, PopopxMeshEngine.current)
    engine.stop()
    assertFalse(engine.isRunning)
    assertEquals(1, transport.stopCount)
    assertEquals(null, transport.sink)
    assertEquals(null, PopopxMeshEngine.current)
    engine.shutdown()
  }
}
