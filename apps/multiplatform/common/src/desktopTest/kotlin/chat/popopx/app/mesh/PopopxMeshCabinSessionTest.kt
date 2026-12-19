package chat.popopx.app.mesh

import chat.popopx.common.mesh.PopopxBLELink
import chat.popopx.common.mesh.PopopxBLETransportDelegate
import chat.popopx.common.mesh.PopopxBLETransporting
import chat.popopx.common.mesh.PopopxBluetoothState
import chat.popopx.common.mesh.PopopxMeshBody
import chat.popopx.common.mesh.PopopxMeshConfig
import chat.popopx.common.mesh.PopopxMeshEngine
import chat.popopx.common.mesh.PopopxMeshEnvelope
import chat.popopx.common.mesh.PopopxMeshEvent
import chat.popopx.common.mesh.PopopxMeshEventHub
import chat.popopx.common.mesh.PopopxMeshIdentity
import chat.popopx.common.mesh.PopopxMeshMessageType
import chat.popopx.common.mesh.PopopxMeshPacket
import chat.popopx.common.mesh.PopopxMeshPeerID
import chat.popopx.common.mesh.PopopxNoiseXXHandshake
import chat.popopx.common.mesh.meshHex
import chat.popopx.common.mesh.meshHexToBytes
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Cabin's 1:1 private chat rides a Noise_XX session this engine opens on demand. The exchange is three
 * messages — the initiator writes msg3 itself after reading msg2, and the responder writes msg2 after
 * reading msg1 — so a peer that only calls `consume()` never answers and `waitForHandshake` expires with
 * `NoSessionWithPeer`. These cases drive two engines over an in-memory duplex link to pin the complete
 * exchange, both with and without a prior announce.
 */
class PopopxMeshCabinSessionTest {
  private fun testConfig() = PopopxMeshConfig(connectTimeout = 1.0)

  private class DuplexTransport(private val linkID: String = "wire") : PopopxBLETransporting {
    var peer: DuplexTransport? = null
    private val linkList = mutableListOf(meshLink(linkID))
    private var delegate: PopopxBLETransportDelegate? = null
    val sent: MutableList<Pair<ByteArray, String>> = CopyOnWriteArrayList()

    override fun state(): PopopxBluetoothState = PopopxBluetoothState.POWERED_ON
    override fun links(): List<PopopxBLELink> = linkList.toList()
    override fun setDelegate(delegate: PopopxBLETransportDelegate?) {
      this.delegate = delegate
    }

    override fun start() = Unit
    override fun stop() = Unit

    override fun send(data: ByteArray, linkID: String): Boolean {
      sent += data.copyOf() to linkID
      peer?.delegate?.didReceive(data.copyOf(), linkID)
      return true
    }

    override fun notifySubscribers(data: ByteArray) {
      peer?.delegate?.didReceive(data.copyOf(), linkID)
    }

    override fun connect(linkID: String) = Unit
    override fun disconnect(linkID: String) = Unit

    fun packets(): List<PopopxMeshPacket> = sent.mapNotNull { PopopxMeshPacket.decode(it.first) }

    fun handshakeSizes(): List<Int> =
      packets().filter { it.type == PopopxMeshMessageType.NOISE_HANDSHAKE.wireValue }.map { it.payload.size }
  }

  private class PairHarness(
    val a: PopopxMeshEngine,
    val b: PopopxMeshEngine,
    val transportA: DuplexTransport,
    val transportB: DuplexTransport,
    val eventsA: EventLog,
    val eventsB: EventLog,
  ) {
    fun shutdown() {
      a.shutdown()
      b.shutdown()
    }
  }

  private fun pair(config: PopopxMeshConfig = testConfig()): PairHarness {
    val transportA = DuplexTransport()
    val transportB = DuplexTransport()
    transportA.peer = transportB
    transportB.peer = transportA
    val hubA = PopopxMeshEventHub()
    val hubB = PopopxMeshEventHub()
    val a = PopopxMeshEngine(
      config = config,
      transport = transportA,
      hub = hubA,
      secrets = FakeMeshSecrets(),
      nowMillis = { System.currentTimeMillis() },
      relayDelay = { 0.0 },
    )
    val b = PopopxMeshEngine(
      config = config,
      transport = transportB,
      hub = hubB,
      secrets = FakeMeshSecrets(),
      nowMillis = { System.currentTimeMillis() },
      relayDelay = { 0.0 },
    )
    return PairHarness(a, b, transportA, transportB, EventLog(hubA.subscribe()), EventLog(hubB.subscribe()))
  }

  private suspend fun awaitText(events: EventLog, text: String): PopopxMeshEvent.Inbound =
    withTimeout(5_000) {
      while (true) {
        val event = events.channel.receive()
        if (event is PopopxMeshEvent.Inbound && (event.inbound.body as? PopopxMeshBody.Text)?.text == text) {
          return@withTimeout event
        }
      }
      error("unreachable")
    }

  private suspend fun awaitPeer(engine: PopopxMeshEngine, peerID: PopopxMeshPeerID) {
    withTimeout(2_000) {
      while (engine.peers().none { it.peerID == peerID }) delay(10)
    }
  }

  @Test
  fun aPrivateMessageCompletesTheHandshakeWithoutAPriorAnnounce() = runBlocking {
    val harness = pair()
    try {
      harness.a.start()
      harness.b.start()
      harness.eventsA.drain()
      harness.eventsB.drain()

      val to = harness.b.localMeshPublicKeyHex
      val envelope = PopopxMeshEnvelope.text("cabin-unknown-1", "hello from cabin")
      withTimeout(5_000) { harness.a.send(envelope, to) }

      val inbound = awaitText(harness.eventsB, "hello from cabin")
      assertEquals(harness.a.localMeshPublicKeyHex, inbound.inbound.senderMeshPublicKey?.meshHex())
      assertEquals(to, harness.a.peers().single().meshPublicKey?.meshHex())
      assertEquals(setOf(to), harness.a.channelMeshPublicKeyHexes())
      assertEquals(setOf(harness.a.localMeshPublicKeyHex), harness.b.channelMeshPublicKeyHexes())

      // Noise_XX with empty payloads: msg1 = e (32), msg2 = e, ee, s, es (+tag) = 96, msg3 = s, se (+tag) = 64.
      assertEquals(listOf(32, 64), harness.transportA.handshakeSizes())
      assertEquals(listOf(96), harness.transportB.handshakeSizes())
    } finally {
      harness.a.stop()
      harness.b.stop()
      harness.shutdown()
    }
  }

  @Test
  fun announcedPeersCompleteOneHandshakeAndReuseTheSessionBothWays() = runBlocking {
    val harness = pair()
    try {
      harness.a.start()
      harness.b.start()
      val peerA = PopopxMeshPeerID.fromPublicKey(harness.a.localMeshPublicKeyHex.meshHexToBytes()!!)
      val peerB = PopopxMeshPeerID.fromPublicKey(harness.b.localMeshPublicKeyHex.meshHexToBytes()!!)
      harness.a.maintain()
      harness.b.maintain()
      awaitPeer(harness.a, peerB)
      awaitPeer(harness.b, peerA)
      harness.transportA.sent.clear()
      harness.transportB.sent.clear()
      harness.eventsA.drain()
      harness.eventsB.drain()

      withTimeout(5_000) { harness.a.send(PopopxMeshEnvelope.text("cabin-known-1", "first"), harness.b.localMeshPublicKeyHex) }
      awaitText(harness.eventsB, "first")
      assertEquals(listOf(32, 64), harness.transportA.handshakeSizes())
      assertEquals(listOf(96), harness.transportB.handshakeSizes())

      withTimeout(5_000) { harness.b.send(PopopxMeshEnvelope.text("cabin-known-2", "second"), harness.a.localMeshPublicKeyHex) }
      awaitText(harness.eventsA, "second")
      // The reply rides the session the first send opened: no second handshake in either direction.
      assertEquals(listOf(32, 64), harness.transportA.handshakeSizes())
      assertEquals(listOf(96), harness.transportB.handshakeSizes())
      assertEquals(setOf(harness.b.localMeshPublicKeyHex), harness.a.channelMeshPublicKeyHexes())
      assertEquals(setOf(harness.a.localMeshPublicKeyHex), harness.b.channelMeshPublicKeyHexes())
    } finally {
      harness.a.stop()
      harness.b.stop()
      harness.shutdown()
    }
  }

  @Test
  fun aHandshakeContinuationWithoutParkedStateIsNotAnswered() = runBlocking {
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("in")))
    val hub = PopopxMeshEventHub()
    val config = testConfig()
    val engine = PopopxMeshEngine(
      config = config,
      transport = transport,
      hub = hub,
      secrets = FakeMeshSecrets(),
      nowMillis = { 1_700_000_000_000L },
      relayDelay = { 0.0 },
    )
    val peer = PopopxMeshIdentity.generate()
    try {
      engine.start()
      val us = PopopxMeshPeerID.fromPublicKey(engine.localMeshPublicKeyHex.meshHexToBytes()!!)
      val initiator = PopopxNoiseXXHandshake.initiator(peer)
      val responder = PopopxNoiseXXHandshake.responder(PopopxMeshIdentity.generate())
      val msg1 = initiator.nextMessage(ByteArray(0))
      responder.consume(msg1)
      val msg2 = responder.nextMessage(ByteArray(0))
      initiator.consume(msg2)
      val msg3 = initiator.nextMessage(ByteArray(0))

      // Neither msg2 (96 B) nor msg3 (64 B) is a fresh msg1 (32 B); feeding one to a fresh responder
      // parses the tail as a plaintext payload and would answer with a bogus 96-byte msg2.
      for (continuation in listOf(msg2, msg3)) {
        val packet = PopopxMeshPacket(
          version = 1,
          type = PopopxMeshMessageType.NOISE_HANDSHAKE.wireValue,
          ttl = config.ttlDefault,
          timestamp = 1_700_000_000_000L,
          senderID = peer.peerID.bytes,
          recipientID = us.bytes,
          payload = continuation,
        ).encoded(padded = false)!!
        engine.receive(packet, "in")
      }
      assertEquals(emptyList(), transport.sent, "a continuation without parked state must not be answered")
      assertNull(engine.meshPublicKeyHexForPeerID(peer.peerID.hex))
      assertTrue(engine.channelMeshPublicKeyHexes().isEmpty())
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }
}
