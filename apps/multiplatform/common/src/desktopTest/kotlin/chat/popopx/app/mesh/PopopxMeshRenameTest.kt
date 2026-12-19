package chat.popopx.app.mesh

import chat.popopx.common.mesh.PopopxBLELinkTable
import chat.popopx.common.mesh.PopopxMeshBody
import chat.popopx.common.mesh.PopopxMeshConfig
import chat.popopx.common.mesh.PopopxMeshEngine
import chat.popopx.common.mesh.PopopxMeshEvent
import chat.popopx.common.mesh.PopopxMeshEventHub
import chat.popopx.common.mesh.PopopxMeshIdentity
import chat.popopx.common.mesh.PopopxMeshMessageType
import chat.popopx.common.mesh.PopopxMeshPacket
import chat.popopx.common.mesh.PopopxMeshPeerID
import chat.popopx.common.mesh.PopopxNoiseXXHandshake
import chat.popopx.common.mesh.meshHex
import chat.popopx.common.mesh.meshHexToBytes
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The rename round-trip a real pair performs when Cabin's name is saved on the iPhone: the iOS switch
 * restarts its whole engine (`PopopxMeshKillSwitch.restart()`), which tears the transport down and
 * re-publishes the GATT service with a NEW characteristic, and comes back announcing a new nickname
 * under the same static key.
 *
 * Three places used to go silent on that and are pinned here: the frames from the restarted peer must
 * all decode (the announce carries a variable-length name; Chinese is longer than English), the parked
 * handshake state must age out so a fresh exchange can start, and Android's central link — the one the
 * iOS peripheral cannot disconnect from its side — must be reported as silent so the transport can
 * retire and re-dial it (that check lives in [PopopxBLELinkTable.silentCentralLinks]).
 */
class PopopxMeshRenameTest {
  private fun engineWith(
    transport: FakeMeshTransport,
    now: () -> Long = { 1_700_000_000_000L },
  ): Pair<PopopxMeshEngine, EventLog> {
    val hub = PopopxMeshEventHub()
    val engine = PopopxMeshEngine(
      config = PopopxMeshConfig.default,
      transport = transport,
      hub = hub,
      secrets = FakeMeshSecrets(),
      nowMillis = now,
      relayDelay = { 0.0 },
    )
    return engine to EventLog(hub.subscribe())
  }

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

  private fun announcePayload(peer: PopopxMeshIdentity, nickname: String?): ByteArray {
    val fields = mutableListOf<String>()
    if (nickname != null) fields += "\"nickname\":\"$nickname\""
    fields += "\"pubkey\":\"${peer.meshPublicKeyHex}\""
    return "{${fields.joinToString(",")}}".toByteArray(Charsets.UTF_8)
  }

  @Test
  fun everyFrameDecodesAcrossARenameAndARebuiltLink() = runBlocking {
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("in")))
    val (engine, events) = engineWith(transport)
    val peer = PopopxMeshIdentity.generate()
    try {
      engine.start()
      events.drain()
      val ttl = PopopxMeshConfig.default.ttlDefault

      engine.receive(incoming(peer, PopopxMeshMessageType.ANNOUNCE, ttl, announcePayload(peer, "Elliot")), "in")
      assertEquals("Elliot", engine.peers().single().nickname)

      val before = (0 until 6).map { "before rename $it" }
      for (body in before) {
        engine.receive(incoming(peer, PopopxMeshMessageType.MESSAGE, ttl, body.toByteArray(Charsets.UTF_8)), "in")
      }

      // The iOS restart behind a rename: the bearer drops and the peer comes back as the same static
      // identity, announcing a longer (multi-byte) name. Both must survive every frame.
      transport.linkList.clear()
      transport.linkList.add(meshLink("in"))
      val beforeRestart = announcePayload(peer, "Elliot")
      val afterRestart = announcePayload(peer, "陈小理")
      // The payload really did change size — the parser cannot lean on a fixed nickname width.
      assertTrue(
        afterRestart.size != beforeRestart.size,
        "expected a longer announce, ${afterRestart.size} vs ${beforeRestart.size}",
      )
      engine.receive(incoming(peer, PopopxMeshMessageType.ANNOUNCE, ttl, afterRestart), "in")
      assertEquals("陈小理", engine.peers().single().nickname)

      val after = (0 until 6).map { "after rename $it" }
      for (body in after) {
        engine.receive(incoming(peer, PopopxMeshMessageType.MESSAGE, ttl, body.toByteArray(Charsets.UTF_8)), "in")
      }

      val bodies = events.drain().filterIsInstance<PopopxMeshEvent.Inbound>().map {
        (it.inbound.body as PopopxMeshBody.Text).text
      }
      // 100% of the frames, on both sides of the rename and the link rebuild — not "most".
      assertEquals(before + after, bodies)
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  @Test
  fun aFreshMsg1IsParkedStampedAndExpiresSoTheNextExchangeCanStart() = runBlocking {
    var clock = 1_700_000_000_000L
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("in")))
    val (engine, events) = engineWith(transport, now = { clock })
    val peer = PopopxMeshIdentity.generate()
    try {
      engine.start()
      events.drain()
      val ttl = PopopxMeshConfig.default.ttlDefault
      val us = PopopxMeshPeerID.fromPublicKey(engine.localMeshPublicKeyHex.meshHexToBytes()!!)

      // The peer announced before restarting, so its key is known — the exact state in which the old
      // code parked a responder handshake without a start time and could never expire it.
      engine.receive(incoming(peer, PopopxMeshMessageType.ANNOUNCE, ttl, announcePayload(peer, "Elliot")), "in")

      // A fresh msg1 from the restarted peer.
      val initiator = PopopxNoiseXXHandshake.initiator(peer)
      val msg1 = initiator.nextMessage(ByteArray(0))
      engine.receive(incoming(peer, PopopxMeshMessageType.NOISE_HANDSHAKE, ttl, msg1, recipient = us.bytes), "in")

      val replies = transport.packets().filter { it.type == PopopxMeshMessageType.NOISE_HANDSHAKE.wireValue }
      assertEquals(1, replies.size, "the responder must answer the new exchange")
      // Noise_XX msg2 is the responder's own e, ee, s, es (+ tag) — 96 bytes — not the received bytes echoed.
      assertEquals(96, replies.single().payload.size)
      val reply = initiator.consume(replies.single().payload)
      assertFalse(reply.complete)
      assertTrue(reply.payload.isEmpty())

      // While the exchange is parked, the engine will not open a second one to the same peer.
      val sentBefore = transport.sent.size
      engine.beginHandshake(peer.meshPublicKeyHex)
      assertEquals(sentBefore, transport.sent.size, "a parked handshake already owns this peer")

      // The exchange stalls before msg3, so the parked state must age out — anything else wedges
      // every later attempt behind something that can never finish.
      clock += PopopxMeshConfig.default.connectTimeout.toLong() * 1000 + 1_000
      engine.maintain()
      engine.beginHandshake(peer.meshPublicKeyHex)

      val opened = transport.packets().filter { it.type == PopopxMeshMessageType.NOISE_HANDSHAKE.wireValue }
      assertEquals(2, opened.size, "after expiry the engine dials the peer again")
      assertEquals(peer.peerID, PopopxMeshPeerID.of(opened.last().recipientID!!))
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  @Test
  fun theLinkTableReportsOnlyLinksTheEvidenceSaysAreSilent() {
    val table = PopopxBLELinkTable()
    table.open("c:aa", isCentralRole = true, nowMillis = 1_000)
    table.recordInbound("c:aa", 2_000)

    // Exact boundary: 15 s after the last inbound is not yet silence; one millisecond more is.
    assertEquals(emptyList(), table.silentCentralLinks(16_999, 15_000))
    assertEquals(listOf("c:aa"), table.silentCentralLinks(17_001, 15_000).map { it.linkID })

    // A peripheral-role link is the peer's to drop — re-dialing one is not this transport's to do.
    table.open("p:bb", isCentralRole = false, nowMillis = 1_000)
    assertEquals(listOf("c:aa"), table.silentCentralLinks(100_000, 15_000).map { it.linkID })

    // A link still in its dial handshake is bounded by the connect deadline, not by silence.
    table.open("c:cc", isCentralRole = true, nowMillis = 1_000)
    table.markHandshakePending("c:cc")
    // A link opened without a clock can never be called silent: there is no start to measure from.
    table.open("c:dd", isCentralRole = true)
    assertEquals(listOf("c:aa"), table.silentCentralLinks(100_000, 15_000).map { it.linkID })

    // The re-dial itself resets the evidence.
    table.open("c:aa", isCentralRole = true, nowMillis = 100_000)
    assertEquals(emptyList(), table.silentCentralLinks(114_999, 15_000))
    assertEquals(listOf("c:aa"), table.silentCentralLinks(115_001, 15_000).map { it.linkID })

    // A link that is gone is nobody's stale link.
    table.close("c:aa")
    assertEquals(emptyList(), table.silentCentralLinks(200_000, 15_000))
  }
}
