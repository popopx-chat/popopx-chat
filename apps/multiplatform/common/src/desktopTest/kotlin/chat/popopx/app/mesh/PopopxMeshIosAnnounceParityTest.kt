package chat.popopx.app.mesh

import chat.popopx.common.mesh.PopopxMeshConfig
import chat.popopx.common.mesh.PopopxMeshEngine
import chat.popopx.common.mesh.PopopxMeshEvent
import chat.popopx.common.mesh.PopopxMeshEventHub
import chat.popopx.common.mesh.PopopxMeshIdentity
import chat.popopx.common.mesh.PopopxMeshMessageType
import chat.popopx.common.mesh.PopopxMeshPacket
import chat.popopx.common.mesh.meshHex
import chat.popopx.common.views.cabin.PopopxCabinStore
import chat.popopx.common.views.cabin.cabinPeerLabel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The nickname contract against the bytes iOS actually sends — `PopopxMeshEngine.announcePayload()`
 * (apps/ios/PopopxMeshKit/Sources/PopopxMeshKit/Engine/PopopxMeshEngine.swift:1317-1328) and its reader.
 *
 * iOS encodes the announce as a flat `[String: String]` JSON object whose key order varies per process
 * (the encoder's seed), with `nickname` present only when the plaza nickname is non-empty and `signpub`
 * only when the group layer is mounted. The field names here are the wire contract: one side renaming a
 * key compiles on both sides and decodes to nothing on the other — the failure the user saw as a wrong
 * sender name is exactly this class of mistake, so it gets its own oracle rather than a hand check.
 */
class PopopxMeshIosAnnounceParityTest {
  private fun engineWith(
    transport: FakeMeshTransport,
    hub: PopopxMeshEventHub = PopopxMeshEventHub(),
  ): Pair<PopopxMeshEngine, EventLog> {
    val engine = PopopxMeshEngine(
      config = PopopxMeshConfig.default,
      transport = transport,
      hub = hub,
      secrets = FakeMeshSecrets(),
      nowMillis = { 1_700_000_000_000L },
      relayDelay = { 0.0 },
    )
    return engine to EventLog(hub.subscribe())
  }

  private fun incoming(
    peer: PopopxMeshIdentity,
    type: PopopxMeshMessageType,
    ttl: Int,
    payload: ByteArray,
  ): ByteArray = PopopxMeshPacket(
    version = 1,
    type = type.wireValue,
    ttl = ttl,
    timestamp = 1_700_000_000_000L,
    senderID = peer.peerID.bytes,
    recipientID = null,
    payload = payload,
  ).encoded(padded = false)!!

  /** Key order deliberately not sorted: iOS' encoder order varies between runs, so a reader keyed by
   * position — or one that required a specific first member — would pass a hand-built frame and fail here. */
  private fun iosAnnounce(
    peer: PopopxMeshIdentity,
    nickname: String?,
    capabilities: String? = null,
  ): ByteArray {
    val members = buildList {
      add("\"pubkey\":\"${peer.meshPublicKeyHex}\"")
      if (capabilities != null) add("\"capabilities\":\"$capabilities\"")
      if (nickname != null) add("\"nickname\":\"$nickname\"")
      // The signing key rides along on iOS when the group layer is mounted; it is optional here.
      add("\"signpub\":\"${peer.meshPublicKeyHex}\"")
    }
    return ("{" + members.joinToString(",") + "}").toByteArray(Charsets.UTF_8)
  }

  @Test
  fun anIosShapedAnnounceCarriesTheIosNicknameIntoTheRoster() = runBlocking {
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("in")))
    val (engine, events) = engineWith(transport)
    val peer = PopopxMeshIdentity.generate()
    try {
      engine.start()
      events.drain()
      engine.receive(incoming(peer, PopopxMeshMessageType.ANNOUNCE, ttl = 1, payload = iosAnnounce(peer, "Elliot 陈")), "in")

      val appeared = events.drain().filterIsInstance<PopopxMeshEvent.PeerAppeared>().single()
      assertEquals("Elliot 陈", appeared.peer.nickname)
      assertNotNull(appeared.peer.meshPublicKey)
      assertEquals(peer.meshPublicKeyHex, appeared.peer.meshPublicKey!!.meshHex())
      assertEquals("Elliot 陈", engine.peers().single().nickname)
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  @Test
  fun anAnnounceWithoutANicknameKeepsTheNameAlreadyLearned() = runBlocking {
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("in")))
    val (engine, events) = engineWith(transport)
    val peer = PopopxMeshIdentity.generate()
    try {
      engine.start()
      events.drain()
      engine.receive(incoming(peer, PopopxMeshMessageType.ANNOUNCE, ttl = 1, payload = iosAnnounce(peer, "Elliot")), "in")
      engine.receive(incoming(peer, PopopxMeshMessageType.ANNOUNCE, ttl = 1, payload = iosAnnounce(peer, null)), "in")
      // `fields[nickname] ?: record.nickname`: absence is not a rename.
      assertEquals("Elliot", engine.peers().single().nickname)
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  @Test
  fun aRenamedPeerIsRereadOnTheNextAnnounce() = runBlocking {
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("in")))
    val (engine, events) = engineWith(transport)
    val peer = PopopxMeshIdentity.generate()
    try {
      engine.start()
      events.drain()
      engine.receive(incoming(peer, PopopxMeshMessageType.ANNOUNCE, ttl = 1, payload = iosAnnounce(peer, "Elliot")), "in")
      engine.receive(incoming(peer, PopopxMeshMessageType.ANNOUNCE, ttl = 1, payload = iosAnnounce(peer, "Elliot 2")), "in")
      assertEquals("Elliot 2", engine.peers().single().nickname)
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  @Test
  fun anIosShapedAnnounceCarriesTheBridgeCapabilityIntoTheRoster() = runBlocking {
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("in")))
    val (engine, events) = engineWith(transport)
    val peer = PopopxMeshIdentity.generate()
    try {
      engine.start()
      events.drain()
      engine.receive(
        incoming(
          peer,
          PopopxMeshMessageType.ANNOUNCE,
          ttl = 1,
          payload = iosAnnounce(peer, "Bridge B", capabilities = "LORA_BRIDGE_AVAILABLE,FUTURE"),
        ),
        "in",
      )

      val appeared = events.drain().filterIsInstance<PopopxMeshEvent.PeerAppeared>().single()
      assertEquals(setOf("LORA_BRIDGE_AVAILABLE", "FUTURE"), appeared.peer.capabilities)
      assertEquals(setOf("LORA_BRIDGE_AVAILABLE", "FUTURE"), engine.peers().single().capabilities)
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  @Test
  fun anOutgoingAnnounceAdvertisesSortedCapabilitiesAndOmitsThemWhenEmpty() = runBlocking {
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("out")))
    val (engine, _) = engineWith(transport)
    try {
      engine.setAnnounceCapabilitiesProvider { setOf("ZETA", "LORA_BRIDGE_AVAILABLE") }
      engine.start()
      engine.maintain()
      val announce = transport.packets().single { it.decodedType == PopopxMeshMessageType.ANNOUNCE }
      val json = announce.payload.toString(Charsets.UTF_8)
      assertTrue(json.contains("\"capabilities\":\"LORA_BRIDGE_AVAILABLE,ZETA\""), json)
    } finally {
      engine.stop()
      engine.shutdown()
    }

    val plainTransport = FakeMeshTransport(linkList = mutableListOf(meshLink("out")))
    val (plainEngine, _) = engineWith(plainTransport)
    try {
      plainEngine.setAnnounceCapabilitiesProvider { emptySet() }
      plainEngine.start()
      plainEngine.maintain()
      val announce = plainTransport.packets().single { it.decodedType == PopopxMeshMessageType.ANNOUNCE }
      val json = announce.payload.toString(Charsets.UTF_8)
      assertFalse(json.contains("\"capabilities\""), json)
    } finally {
      plainEngine.stop()
      plainEngine.shutdown()
    }
  }

  @Test
  fun theTimelineLabelsAnIosSenderWithTheAnnouncedNameEndToEnd() = runBlocking {
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("in")))
    val (engine, events) = engineWith(transport)
    val store = PopopxCabinStore(hub = PopopxMeshEventHub(), capacity = 8)
    val peer = PopopxMeshIdentity.generate()
    try {
      engine.start()
      events.drain()
      engine.receive(incoming(peer, PopopxMeshMessageType.ANNOUNCE, ttl = 1, payload = iosAnnounce(peer, "Elliot 陈")), "in")
      engine.receive(incoming(peer, PopopxMeshMessageType.MESSAGE, ttl = 1, payload = "hi from iOS".toByteArray()), "in")

      // The store only sees what the hub publishes, so this is the same road the hall takes.
      for (event in events.drain()) store.ingest(event)
      val post = store.broadcasts.value.single()
      assertEquals("hi from iOS", post.text)
      val key = post.meshPublicKeyHex
      assertNotNull(key)
      assertEquals(peer.meshPublicKeyHex, key)
      // The one function `HallBubble` asks: name first, key abbreviation second, wire id last.
      val shown = store.peers.value.single().nickname
      assertEquals("Elliot 陈", cabinPeerLabel(shown, key, post.author))
      // And the wire id itself never becomes the label while a name exists.
      assertEquals("Elliot 陈", cabinPeerLabel(shown, null, peer.peerID.hex))
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }
}
