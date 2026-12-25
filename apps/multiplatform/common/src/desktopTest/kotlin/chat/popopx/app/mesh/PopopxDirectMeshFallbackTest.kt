package chat.popopx.app.mesh

import chat.popopx.common.invite.PopopxMeshFingerprint
import chat.popopx.common.mesh.PopopxChannelRouteInput
import chat.popopx.common.mesh.PopopxChannelRoutingPolicy
import chat.popopx.common.mesh.PopopxChatTransport
import chat.popopx.common.mesh.PopopxDirectMeshBridgeAck
import chat.popopx.common.mesh.PopopxDirectMeshChat
import chat.popopx.common.mesh.PopopxDirectMeshIngress
import chat.popopx.common.mesh.PopopxMeshBody
import chat.popopx.common.mesh.PopopxMeshBridgeEnvelope
import chat.popopx.common.mesh.PopopxMeshBridgePayloadKind
import chat.popopx.common.mesh.PopopxMeshSMPBridgeAttachment
import chat.popopx.common.mesh.PopopxMeshSMPDeliveryHeader
import chat.popopx.common.mesh.PopopxMeshBridgeService
import chat.popopx.common.mesh.PopopxMeshBindingStore
import chat.popopx.common.mesh.PopopxMeshConfig
import chat.popopx.common.mesh.PopopxMeshContactLink
import chat.popopx.common.mesh.PopopxMeshContactLinkStore
import chat.popopx.common.mesh.PopopxMeshControlFrame
import chat.popopx.common.mesh.PopopxMeshEngine
import chat.popopx.common.mesh.PopopxMeshEnvelope
import chat.popopx.common.mesh.PopopxMeshEvent
import chat.popopx.common.mesh.PopopxMeshEventHub
import chat.popopx.common.mesh.PopopxMeshIdentity
import chat.popopx.common.mesh.PopopxMeshMessageType
import chat.popopx.common.mesh.PopopxMeshInbound
import chat.popopx.common.mesh.PopopxMeshPeerID
import chat.popopx.common.mesh.PopopxMeshBridgedAck
import chat.popopx.common.mesh.PopopxMeshSendError
import chat.popopx.common.mesh.PopopxMeshSendFailure
import chat.popopx.common.mesh.PopopxOfflinePhase
import chat.popopx.common.mesh.PopopxOfflineQueue
import chat.popopx.common.mesh.PopopxOfflineQueueEntry
import chat.popopx.common.mesh.PopopxOfflineQueueReconciler
import chat.popopx.common.mesh.PopopxSMPBridgeDelivering
import chat.popopx.common.mesh.PopopxSMPBridgeReceipt
import chat.popopx.common.mesh.PopopxSharedMessageDeduplicator
import chat.popopx.common.mesh.meshHex
import chat.popopx.common.mesh.meshHexToBytes
import chat.popopx.common.model.CIContent
import chat.popopx.common.model.CIDirection
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.CIMeta
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.Contact
import chat.popopx.common.model.LinkPreview
import chat.popopx.common.model.MsgContent
import chat.popopx.common.model.SndCIStatusProgress
import chat.popopx.common.model.UserNetworkInfo
import chat.popopx.common.model.UserNetworkType
import chat.popopx.common.views.chat.item.popopxIsBridged
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxDirectMeshFallbackTest {
  private val fpA = "11".repeat(32)
  private val fpB = "22".repeat(32)

  private fun link(contactId: Long, fingerprint: String, updated: Long, smpIdentity: String = "smp://peer@relay.example/q"): PopopxMeshContactLink =
    PopopxMeshContactLink(
      contactId = contactId,
      meshFingerprint = fingerprint,
      smpIdentity = smpIdentity,
      createdAtMillis = updated,
      updatedAtMillis = updated,
    )

  private fun route(networkOnline: Boolean, relayReachable: Boolean, links: List<PopopxMeshContactLink>, inRange: Boolean): PopopxChatTransport =
    runBlocking {
      PopopxDirectMeshChat.routeForContact(networkOnline, relayReachable, links) { it in setOf(fpA, fpB) && inRange }
    }

  @Test
  fun onlineRouteStaysOnlineAndOfflineFallsBackWithoutConfirmation() {
    val bound = listOf(link(7L, fpA, updated = 100L))
    var peerProbed = false
    runBlocking {
      val online = PopopxDirectMeshChat.routeForContact(true, true, bound) {
        peerProbed = true
        true
      }
      assertEquals(PopopxChatTransport.ONLINE, online)
      assertFalse(peerProbed, "online delivery must not need a mesh probe")
    }
    assertEquals(PopopxChatTransport.MESH_NEARBY, route(networkOnline = false, relayReachable = false, links = bound, inRange = true))
    // Relay unreachable while the radio still says online is the same seamless fallback.
    assertEquals(PopopxChatTransport.MESH_NEARBY, route(networkOnline = true, relayReachable = false, links = bound, inRange = true))
    // Recovering connectivity returns to the online relay automatically.
    assertEquals(PopopxChatTransport.ONLINE, route(networkOnline = true, relayReachable = true, links = bound, inRange = false))
  }

  @Test
  fun offlineWithoutBindingOrCoverageFallsToOffline() {
    val bound = listOf(link(7L, fpA, updated = 100L))
    assertEquals(PopopxChatTransport.OFFLINE, route(false, false, bound, inRange = false))
    assertEquals(PopopxChatTransport.OFFLINE, route(false, false, emptyList(), inRange = true))
    assertEquals(
      PopopxChatTransport.OFFLINE,
      route(false, false, listOf(link(7L, "not-a-fingerprint", updated = 100L)), inRange = true),
    )
    // An invalid newer row is skipped in favour of the newest valid binding.
    assertEquals(
      PopopxChatTransport.MESH_NEARBY,
      route(
        false,
        false,
        listOf(link(7L, "not-a-fingerprint", updated = 300L), link(7L, fpA, updated = 200L)),
        inRange = true,
      ),
    )
  }

  @Test
  fun offlineOutOfRangeChatRoutesToMeshWhenBridgeUplinkIsAvailable() = runBlocking {
    val bound = listOf(link(7L, fpA, updated = 100L))
    var probed = false
    val uplink = PopopxDirectMeshChat.routeForContact(false, false, bound, bridgeUplinkAvailable = true) {
      probed = true
      false
    }
    assertEquals(PopopxChatTransport.MESH_NEARBY, uplink)
    assertTrue(probed)
    assertEquals(
      PopopxChatTransport.OFFLINE,
      PopopxDirectMeshChat.routeForContact(false, false, bound, bridgeUplinkAvailable = false) { false },
    )
    // Recovering connectivity returns to the online relay even while a bridge uplink is possible.
    assertEquals(
      PopopxChatTransport.ONLINE,
      PopopxDirectMeshChat.routeForContact(true, true, bound, bridgeUplinkAvailable = true) { false },
    )
    // Online radio state with an unreachable relay still falls back to the mesh uplink.
    assertEquals(
      PopopxChatTransport.MESH_NEARBY,
      PopopxDirectMeshChat.routeForContact(true, false, bound, bridgeUplinkAvailable = true) { false },
    )
    assertEquals(
      PopopxChatTransport.OFFLINE,
      PopopxDirectMeshChat.routeForContact(false, false, emptyList(), bridgeUplinkAvailable = true) { false },
      "an unbound chat cannot use the mesh uplink",
    )
    assertEquals(
      PopopxChatTransport.MESH_NEARBY,
      PopopxChannelRoutingPolicy.route(
        PopopxChannelRouteInput(
          networkOnline = false,
          relayReachable = false,
          boundMeshFingerprint = fpA,
          meshPeerInRange = false,
          meshBridgeUplink = true,
        )
      ),
    )
  }

  @Test
  fun routingPolicyNormalizesTheBoundFingerprintAndReportsNearbyMesh() {
    fun input(networkOnline: Boolean, reachable: Boolean, fp: String?, inRange: Boolean) =
      PopopxChannelRoutingPolicy.route(
        PopopxChannelRouteInput(
          networkOnline = networkOnline,
          relayReachable = reachable,
          boundMeshFingerprint = fp,
          meshPeerInRange = inRange,
        )
      )
    assertEquals(PopopxChatTransport.ONLINE, input(true, true, null, false))
    assertEquals(PopopxChatTransport.MESH_NEARBY, input(false, false, fpA.uppercase(), true))
    assertTrue(PopopxChatTransport.MESH_NEARBY.isNearbyMesh)
    assertFalse(PopopxChatTransport.ONLINE.isNearbyMesh)
    assertEquals(PopopxChatTransport.OFFLINE, input(false, false, "bad", true))
    assertEquals(PopopxChatTransport.OFFLINE, input(false, false, null, true))
  }

  @Test
  fun networkOnlineRequiresAnActualInterface() {
    assertTrue(PopopxDirectMeshChat.networkOnline(UserNetworkInfo(UserNetworkType.WIFI, online = true)))
    assertTrue(PopopxDirectMeshChat.networkOnline(UserNetworkInfo(UserNetworkType.CELLULAR, online = true)))
    assertFalse(PopopxDirectMeshChat.networkOnline(UserNetworkInfo(UserNetworkType.NONE, online = true)))
    assertFalse(PopopxDirectMeshChat.networkOnline(UserNetworkInfo(UserNetworkType.WIFI, online = false)))
  }

  @Test
  fun onlyPlainDirectTextCanTakeTheMeshFallback() {
    val direct = ChatInfo.Direct(Contact.sampleData.copy(contactId = 7L))
    val ok = PopopxDirectMeshChat.directFallbackText(
      chatInfo = direct,
      mc = MsgContent.MCText("hello offline"),
      quoted = null,
      file = null,
      live = false,
      ttl = null,
      mentions = emptyMap(),
      sign = false,
    )
    assertEquals("hello offline", ok)
    assertEquals(
      "https://smp1.example.invalid/a#k",
      PopopxDirectMeshChat.directFallbackText(
        direct,
        MsgContent.MCLink("https://smp1.example.invalid/a#k", LinkPreview.sampleData),
        null,
        null,
        false,
        null,
        emptyMap(),
        false,
      ),
    )
    assertNull(
      PopopxDirectMeshChat.directFallbackText(
        ChatInfo.Group.sampleData, MsgContent.MCText("hi"), null, null, false, null, emptyMap(), false,
      )
    )
    assertNull(
      PopopxDirectMeshChat.directFallbackText(
        direct, MsgContent.MCText("   "), null, null, false, null, emptyMap(), false,
      )
    )
    assertNull(
      PopopxDirectMeshChat.directFallbackText(
        direct, MsgContent.MCImage("", "img"), null, null, false, null, emptyMap(), false,
      )
    )
    assertNull(PopopxDirectMeshChat.directFallbackText(direct, MsgContent.MCText("hi"), 1L, null, false, null, emptyMap(), false))
    assertNull(PopopxDirectMeshChat.directFallbackText(direct, MsgContent.MCText("hi"), null, Any(), false, null, emptyMap(), false))
    assertNull(PopopxDirectMeshChat.directFallbackText(direct, MsgContent.MCText("hi"), null, null, true, null, emptyMap(), false))
    assertNull(PopopxDirectMeshChat.directFallbackText(direct, MsgContent.MCText("hi"), null, null, false, 30, emptyMap(), false))
    assertNull(PopopxDirectMeshChat.directFallbackText(direct, MsgContent.MCText("hi"), null, null, false, null, mapOf("1" to 2L), false))
    assertNull(PopopxDirectMeshChat.directFallbackText(direct, MsgContent.MCText("hi"), null, null, false, null, emptyMap(), true))
  }

  @Test
  fun sentAndReceivedItemsCarryStableMessageUuids() {
    val sent = PopopxDirectMeshChat.sentItem("sent", "uuid-sent", itemId = -101L, timestampMillis = 1_700_000_000_123L)
    assertTrue(sent.chatDir is CIDirection.DirectSnd)
    assertEquals(-101L, sent.meta.itemId)
    assertEquals("sent", sent.meta.itemText)
    assertEquals("uuid-sent", sent.meta.msgUuid)
    assertEquals(Instant.fromEpochMilliseconds(1_700_000_000_123L), sent.meta.itemTs)
    assertTrue(sent.meta.itemStatus is CIStatus.SndNew)
    val sentContent = sent.content as CIContent.SndMsgContent
    assertTrue(sentContent.msgContent is MsgContent.MCText)
    assertEquals("sent", (sentContent.msgContent as MsgContent.MCText).text)

    val received = PopopxDirectMeshChat.receivedItem("received", "uuid-recv", itemId = -102L, timestampMillis = 1_700_000_000_456L)
    assertTrue(received.chatDir is CIDirection.DirectRcv)
    assertEquals(-102L, received.meta.itemId)
    assertEquals("uuid-recv", received.meta.msgUuid)
    assertEquals(Instant.fromEpochMilliseconds(1_700_000_000_456L), received.meta.itemTs)
    assertTrue(received.meta.itemStatus is CIStatus.RcvNew)
    val receivedContent = received.content as CIContent.RcvMsgContent
    assertTrue(receivedContent.msgContent is MsgContent.MCText)
    assertEquals("received", (receivedContent.msgContent as MsgContent.MCText).text)
  }

  private class RecordingDeliverer : PopopxSMPBridgeDelivering {
    val delivered = CopyOnWriteArrayList<PopopxMeshBridgeEnvelope>()
    @Volatile var result: Result<PopopxSMPBridgeReceipt> =
      Result.success(PopopxSMPBridgeReceipt(relayReference = "relay-ref-1"))

    override suspend fun deliverBridgeEnvelope(envelope: PopopxMeshBridgeEnvelope): Result<PopopxSMPBridgeReceipt> {
      delivered.add(envelope)
      return result
    }
  }

  private class DuplexPair(
    val a: PopopxMeshEngine,
    val b: PopopxMeshEngine,
    val wireA: DuplexMeshWire,
    val wireB: DuplexMeshWire,
    val eventsA: EventLog,
    val eventsB: EventLog,
  ) {
    suspend fun start() {
      a.start()
      b.start()
      eventsA.drain()
      eventsB.drain()
      a.beginHandshake(b.localMeshPublicKeyHex)
      withTimeout(5_000) {
        while (a.meshPublicKeyHexForFingerprint(b.localMeshFingerprintHex) == null) delay(10)
      }
    }

    suspend fun stop() {
      a.stop()
      b.stop()
      a.shutdown()
      b.shutdown()
    }
  }

  private fun pair(
    bridgeService: PopopxMeshBridgeService? = null,
    secretsA: FakeMeshSecrets = FakeMeshSecrets(),
    secretsB: FakeMeshSecrets = FakeMeshSecrets(),
    nowMillis: () -> Long = { System.currentTimeMillis() },
  ): DuplexPair {
    val wireA = DuplexMeshWire(mtu = 4096)
    val wireB = DuplexMeshWire(mtu = 4096)
    wireA.peer = wireB
    wireB.peer = wireA
    val hubA = PopopxMeshEventHub()
    val hubB = PopopxMeshEventHub()
    val config = PopopxMeshConfig(connectTimeout = 1.0)
    val a = PopopxMeshEngine(
      config = config,
      transport = wireA,
      hub = hubA,
      secrets = secretsA,
      nowMillis = nowMillis,
      relayDelay = { 0.0 },
      bridgeService = bridgeService,
    )
    val b = PopopxMeshEngine(
      config = config,
      transport = wireB,
      hub = hubB,
      secrets = secretsB,
      nowMillis = nowMillis,
      relayDelay = { 0.0 },
      bridgeService = bridgeService,
    )
    return DuplexPair(a, b, wireA, wireB, EventLog(hubA.subscribe()), EventLog(hubB.subscribe()))
  }

  @Test
  fun bleHandshakeExchangesFullPublicKeysAndPersistsFingerprintBindings() = runBlocking {
    val secretsA = FakeMeshSecrets()
    val secretsB = FakeMeshSecrets()
    val pair = pair(secretsA = secretsA, secretsB = secretsB)
    try {
      val linkA = assertNotNull(
        PopopxMeshContactLinkStore(secretsA).bind(
          81L,
          pair.b.localMeshFingerprintHex,
          "smp://peer-b@relay.example/q",
          nowMillis = 1L,
        )
      )
      val linkB = assertNotNull(
        PopopxMeshContactLinkStore(secretsB).bind(
          82L,
          pair.a.localMeshFingerprintHex,
          "smp://peer-a@relay.example/q",
          nowMillis = 1L,
        )
      )
      assertNull(linkA.meshPublicKeyHex)
      assertNull(linkB.meshPublicKeyHex)
      pair.start()
      withTimeout(5_000) {
        while (true) {
          val adoptedA = PopopxMeshContactLinkStore(secretsA).forContact(81L).singleOrNull()
          val adoptedB = PopopxMeshContactLinkStore(secretsB).forContact(82L).singleOrNull()
          if (adoptedA?.meshPublicKeyHex == pair.b.localMeshPublicKeyHex &&
            adoptedB?.meshPublicKeyHex == pair.a.localMeshPublicKeyHex
          ) break
          delay(10)
        }
      }
      assertEquals(
        pair.b.localMeshFingerprintHex,
        PopopxMeshIdentity.fingerprintHex(
          assertNotNull(
            assertNotNull(PopopxMeshContactLinkStore(secretsA).forContact(81L).single().meshPublicKeyHex)
              .meshHexToBytes()
          )
        ),
      )
    } finally {
      pair.stop()
    }
  }

  private suspend fun awaitBridgedAck(events: EventLog, messageId: String): PopopxMeshEvent.BridgedAck =
    withTimeout(5_000) {
      while (true) {
        val event = events.channel.receive()
        if (event is PopopxMeshEvent.BridgedAck && event.ack.messageId == messageId) {
          return@withTimeout event
        }
      }
      error("unreachable")
    }

  @Test
  fun inboundPpxid1SendsBlePeerAckAndSuppressesDuplicateBeacons() = runBlocking {
    val baseNow = 1_800_000_000_000L
    var now = baseNow
    val secretsA = FakeMeshSecrets()
    val pair = pair(secretsA = secretsA, nowMillis = { now })
    val contactId = 91L
    val bound = assertNotNull(
      PopopxMeshContactLinkStore(secretsA).bind(
        contactId,
        pair.b.localMeshFingerprintHex,
        "smp://peer-b@relay.example/q",
        nowMillis = 1L,
      ),
    )
    assertNull(bound.meshPublicKeyHex)
    try {
      pair.start()
      withTimeout(5_000) {
        while (true) {
          val link = PopopxMeshContactLinkStore(secretsA).forContact(contactId).singleOrNull()
          if (link?.meshPublicKeyHex == pair.b.localMeshPublicKeyHex) break
          delay(10)
        }
      }
      val handshakeAdopted = assertNotNull(
        PopopxMeshContactLinkStore(secretsA).forContact(contactId).singleOrNull(),
      )
      assertEquals(pair.b.localMeshPublicKeyHex, handshakeAdopted.meshPublicKeyHex)
      assertEquals(baseNow, handshakeAdopted.updatedAtMillis)

      // Outside the dedup window: a fresh PPXID1 beacon is adopted and ACKed over BLE.
      now = baseNow + 31_000L
      val firstId = pair.b.sendControl(
        PopopxMeshControlFrame.MeshIdentity(pair.b.localMeshPublicKeyHex),
        pair.a.localMeshPublicKeyHex,
      )
      val firstAck = awaitMeshControl(pair.eventsB) {
        it is PopopxMeshControlFrame.DeliveryAck && it.messageId == firstId
      }
      assertEquals(firstId, (firstAck as PopopxMeshControlFrame.DeliveryAck).messageId)
      val afterFirst = assertNotNull(
        PopopxMeshContactLinkStore(secretsA).forContact(contactId).singleOrNull(),
      )
      assertEquals(now, afterFirst.updatedAtMillis)

      // A repeated beacon inside the window is still ACKed but has no adoption side effects.
      now += 1_000L
      val duplicateId = pair.b.sendControl(
        PopopxMeshControlFrame.MeshIdentity(pair.b.localMeshPublicKeyHex),
        pair.a.localMeshPublicKeyHex,
      )
      val duplicateAck = awaitMeshControl(pair.eventsB) {
        it is PopopxMeshControlFrame.DeliveryAck && it.messageId == duplicateId
      }
      assertEquals(duplicateId, (duplicateAck as PopopxMeshControlFrame.DeliveryAck).messageId)
      val afterDuplicate = assertNotNull(
        PopopxMeshContactLinkStore(secretsA).forContact(contactId).singleOrNull(),
      )
      assertEquals(afterFirst.updatedAtMillis, afterDuplicate.updatedAtMillis)

      // Once the window lapses the same beacon is processed again.
      now = afterFirst.updatedAtMillis + 31_000L
      val laterId = pair.b.sendControl(
        PopopxMeshControlFrame.MeshIdentity(pair.b.localMeshPublicKeyHex),
        pair.a.localMeshPublicKeyHex,
      )
      val laterAck = awaitMeshControl(pair.eventsB) {
        it is PopopxMeshControlFrame.DeliveryAck && it.messageId == laterId
      }
      assertEquals(laterId, (laterAck as PopopxMeshControlFrame.DeliveryAck).messageId)
      val afterWindow = assertNotNull(
        PopopxMeshContactLinkStore(secretsA).forContact(contactId).singleOrNull(),
      )
      assertEquals(now, afterWindow.updatedAtMillis)
    } finally {
      pair.stop()
    }
  }

  @Test
  fun sendOverMeshFillsSmpBridgeAndProductionDelivererAcksBridged() = runBlocking {
    val deliverer = RecordingDeliverer()
    val bridge = PopopxMeshBridgeService(
      enabledProvider = { true },
      onlineProvider = { true },
      deliverer = deliverer,
    )
    val pair = pair(bridge)
    try {
      pair.start()
      val contactLink = "https://relay.example/contact#/?smp=smp%3A%2F%2Fpeer-b%40relay.example%2Fqueue"
      val binding = assertNotNull(
        PopopxMeshContactLinkStore(FakeMeshSecrets()).bind(
          42L,
          pair.b.localMeshFingerprintHex,
          contactLink,
          nowMillis = 100L,
        )
      )

      val sent = withTimeout(5_000) {
        PopopxDirectMeshChat.sendText(
          engine = pair.a,
          link = binding,
          text = "offline hello",
          messageId = "direct-msg-1",
          itemId = -99L,
          timestampMillis = 1_700_000_000_123L,
          allowAnonymousBridge = true,
          offlineQueue = PopopxOfflineQueue.inMemory(),
        )
      }
      assertTrue(sent.chatDir is CIDirection.DirectSnd)
      assertEquals("direct-msg-1", sent.meta.msgUuid)
      assertEquals("offline hello", sent.meta.itemText)

      val inbound = awaitMeshText(pair.eventsB, "offline hello")
      assertEquals("direct-msg-1", inbound.inbound.messageId)
      assertEquals(pair.a.localMeshPublicKeyHex, inbound.inbound.senderMeshPublicKey?.meshHex())
      val senderKey = assertNotNull(inbound.inbound.senderMeshPublicKey)
      assertEquals(
        PopopxMeshIdentity.fingerprintHex(senderKey),
        PopopxDirectMeshChat.senderFingerprintHex(inbound.inbound),
      )
      assertNull(PopopxDirectMeshChat.newestLink(emptyList()))

      val bridged = awaitBridgedAck(pair.eventsA, "direct-msg-1")
      assertTrue(bridged.ack.accepted)

      val carried = deliverer.delivered.single()
      assertEquals("direct-msg-1", carried.messageId)
      assertEquals("direct-msg-1", carried.packetId)
      assertEquals("smp://peer-b@relay.example/queue", carried.smpHeader.relayAddress)
      assertEquals(contactLink, carried.smpHeader.recipientKey)
      assertEquals("queue", carried.smpHeader.queueID)
      assertEquals("offline hello", pair.b.openBridgeCiphertext(carried.ciphertext, carried.messageId))
      assertEquals(PopopxMeshBridgePayloadKind.TEXT, carried.payloadKind)
      assertFalse(carried.localMeshOnly)
      assertEquals(5, carried.hopTTL)
    } finally {
      pair.stop()
    }
  }

  @Test
  fun sendOverMeshFallsBackToLiveContactLinkWhenStoredIdentityIsEmpty() = runBlocking {
    val deliverer = RecordingDeliverer()
    val bridge = PopopxMeshBridgeService(
      enabledProvider = { true },
      onlineProvider = { true },
      deliverer = deliverer,
    )
    val pair = pair(bridge)
    try {
      pair.start()
      val store = PopopxMeshContactLinkStore(FakeMeshSecrets())
      val stale = assertNotNull(
        store.bind(46L, pair.b.localMeshFingerprintHex, "", nowMillis = 100L)
      )
      val live = "https://relay.example.invalid/a#${"A".repeat(43)}"
      withTimeout(5_000) {
        PopopxDirectMeshChat.sendOverMesh(
          engine = pair.a,
          link = stale,
          text = "live link hello",
          messageId = "live-link-1",
          allowAnonymousBridge = true,
          contactLink = live,
          offlineQueue = PopopxOfflineQueue.inMemory(),
        )
      }
      awaitMeshText(pair.eventsB, "live link hello")
      val bridged = awaitBridgedAck(pair.eventsA, "live-link-1")
      assertTrue(bridged.ack.accepted)
      val carried = deliverer.delivered.single()
      assertEquals("live-link-1", carried.messageId)
      assertEquals("smp://relay.example.invalid", carried.smpHeader.relayAddress)
      assertEquals(live, carried.smpHeader.recipientKey)
      assertNull(carried.smpHeader.queueID)
    } finally {
      pair.stop()
    }
  }

  @Test
  fun localMeshOnlyAndMissingTargetNeverAttemptBridge() = runBlocking {
    val deliverer = RecordingDeliverer()
    val bridge = PopopxMeshBridgeService(
      enabledProvider = { true },
      onlineProvider = { true },
      deliverer = deliverer,
    )
    val pair = pair(bridge)
    try {
      pair.start()
      val store = PopopxMeshContactLinkStore(FakeMeshSecrets())
      val contactLink = "https://relay.example/contact#/?smp=smp%3A%2F%2Fpeer-b%40relay.example%2Fqueue"
      val bound = assertNotNull(
        store.bind(43L, pair.b.localMeshFingerprintHex, contactLink, nowMillis = 100L)
      )
      withTimeout(5_000) {
        PopopxDirectMeshChat.sendOverMesh(
          engine = pair.a,
          link = bound,
          text = "local only",
          messageId = "local-1",
          localMeshOnly = true,
          allowAnonymousBridge = true,
          offlineQueue = PopopxOfflineQueue.inMemory(),
        )
      }
      awaitMeshText(pair.eventsB, "local only")
      delay(100)
      assertTrue(deliverer.delivered.isEmpty())
      assertTrue(pair.eventsA.drain().none { it is PopopxMeshEvent.BridgedAck })

      val rawTarget = assertNotNull(
        store.bind(45L, pair.b.localMeshFingerprintHex, "smp://peer-b@relay.example/queue", nowMillis = 102L)
      )
      withTimeout(5_000) {
        PopopxDirectMeshChat.sendOverMesh(
          engine = pair.a,
          link = rawTarget,
          text = "raw target no bridge",
          messageId = "raw-target-1",
          allowAnonymousBridge = true,
          offlineQueue = PopopxOfflineQueue.inMemory(),
        )
      }
      awaitMeshText(pair.eventsB, "raw target no bridge")
      delay(100)
      assertTrue(deliverer.delivered.isEmpty())
      assertTrue(pair.eventsA.drain().none { it is PopopxMeshEvent.BridgedAck })

      val noTarget = assertNotNull(
        store.bind(44L, pair.b.localMeshFingerprintHex, "https://not-an-smp-link.example", nowMillis = 101L)
      )
      withTimeout(5_000) {
        PopopxDirectMeshChat.sendOverMesh(
          engine = pair.a,
          link = noTarget,
          text = "no bridge target",
          messageId = "no-target-1",
          allowAnonymousBridge = true,
          offlineQueue = PopopxOfflineQueue.inMemory(),
        )
      }
      awaitMeshText(pair.eventsB, "no bridge target")
      delay(100)
      assertTrue(deliverer.delivered.isEmpty())
    } finally {
      pair.stop()
    }
  }

  @Test
  fun engineSkipsBridgeBroadcastWhenLocalMeshOnlyIsSet() = runBlocking {
    val deliverer = RecordingDeliverer()
    val bridge = PopopxMeshBridgeService(
      enabledProvider = { true },
      onlineProvider = { true },
      deliverer = deliverer,
    )
    val pair = pair(bridge)
    try {
      pair.start()
      val ciphertext = assertNotNull(
        pair.a.bridgeCiphertext("strip-1", "local only strip", pair.b.localMeshPublicKeyHex)
      )
      val attachment = PopopxMeshSMPBridgeAttachment(
        smpHeader = PopopxMeshSMPDeliveryHeader("smp://peer-b@relay.example/queue", "peer-b", "queue"),
        ciphertext = ciphertext,
      )
      val envelope = PopopxMeshEnvelope.text(
        id = "strip-1",
        body = "local only strip",
        hopTTL = 5,
        localMeshOnly = true,
        smpBridge = attachment,
      )
      pair.a.send(envelope, pair.b.localMeshPublicKeyHex)
      val inbound = awaitMeshText(pair.eventsB, "local only strip")
      assertEquals("strip-1", inbound.inbound.messageId)
      delay(100)
      assertTrue(pair.wireA.packets().none { it.type == PopopxMeshMessageType.MESH_BRIDGE.wireValue })
      assertTrue(deliverer.delivered.isEmpty())
      assertTrue(pair.eventsA.drain().none { it is PopopxMeshEvent.BridgedAck })
    } finally {
      pair.stop()
    }
  }

  @Test
  fun sendOverMeshOmitsBridgeWhenAllowAnonymousBridgeIsDisabled() = runBlocking {
    val deliverer = RecordingDeliverer()
    val bridge = PopopxMeshBridgeService(
      enabledProvider = { true },
      onlineProvider = { true },
      deliverer = deliverer,
    )
    val pair = pair(bridge)
    try {
      pair.start()
      val contactLink = "https://relay.example/contact#/?smp=smp%3A%2F%2Fpeer-b%40relay.example%2Fqueue"
      val binding = assertNotNull(
        PopopxMeshContactLinkStore(FakeMeshSecrets()).bind(
          42L,
          pair.b.localMeshFingerprintHex,
          contactLink,
          nowMillis = 100L,
        )
      )
      withTimeout(5_000) {
        PopopxDirectMeshChat.sendOverMesh(
          engine = pair.a,
          link = binding,
          text = "gate closed",
          messageId = "gate-off-1",
          allowAnonymousBridge = false,
          offlineQueue = PopopxOfflineQueue.inMemory(),
        )
      }
      val inbound = awaitMeshText(pair.eventsB, "gate closed")
      assertEquals("gate-off-1", inbound.inbound.messageId)
      delay(100)
      assertTrue(pair.wireA.packets().none { it.type == PopopxMeshMessageType.MESH_BRIDGE.wireValue })
      assertTrue(deliverer.delivered.isEmpty())
      assertTrue(pair.eventsA.drain().none { it is PopopxMeshEvent.BridgedAck })
    } finally {
      pair.stop()
    }
  }

  @Test
  fun engineSkipsBridgeBroadcastWhenBridgeGateIsDisabled() = runBlocking {
    val deliverer = RecordingDeliverer()
    val bridge = PopopxMeshBridgeService(
      enabledProvider = { false },
      onlineProvider = { true },
      deliverer = deliverer,
    )
    val pair = pair(bridge)
    try {
      pair.start()
      val ciphertext = assertNotNull(
        pair.a.bridgeCiphertext("gate-off-2", "gate closed broadcast", pair.b.localMeshPublicKeyHex)
      )
      val attachment = PopopxMeshSMPBridgeAttachment(
        smpHeader = PopopxMeshSMPDeliveryHeader("smp://peer-b@relay.example/queue", "peer-b", "queue"),
        ciphertext = ciphertext,
      )
      val envelope = PopopxMeshEnvelope.text(
        id = "gate-off-2",
        body = "gate closed broadcast",
        hopTTL = 5,
        localMeshOnly = false,
        smpBridge = attachment,
      )
      pair.a.send(envelope, pair.b.localMeshPublicKeyHex)
      val inbound = awaitMeshText(pair.eventsB, "gate closed broadcast")
      assertEquals("gate-off-2", inbound.inbound.messageId)
      delay(100)
      assertTrue(pair.wireA.packets().none { it.type == PopopxMeshMessageType.MESH_BRIDGE.wireValue })
      assertTrue(deliverer.delivered.isEmpty())
      assertTrue(pair.eventsA.drain().none { it is PopopxMeshEvent.BridgedAck })
    } finally {
      pair.stop()
    }
  }

  @Test
  fun offlineIslandResolvesDurableBindingKeyAndBridgeOnlySendSucceedsWithoutSession() = runBlocking {
    val secrets = FakeMeshSecrets()
    val remote = PopopxMeshIdentity.generate()
    assertNotNull(PopopxMeshBindingStore(secrets).bind(remote.meshPublicKeyHex, "Remote iPhone", now = 100L))
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("ble-relay-1", writable = true, mtu = 4096)))
    val bridge = PopopxMeshBridgeService(
      enabledProvider = { true },
      onlineProvider = { true },
      deliverer = RecordingDeliverer(),
    )
    val engine = PopopxMeshEngine(
      config = PopopxMeshConfig(connectTimeout = 0.05),
      transport = transport,
      hub = PopopxMeshEventHub(),
      secrets = secrets,
      nowMillis = { 1_700_000_000_000L },
      relayDelay = { 0.0 },
      bridgeService = bridge,
    )
    try {
      engine.start("Offline Island")
      assertEquals(remote.meshPublicKeyHex, engine.meshPublicKeyHexForFingerprint(remote.meshFingerprintHex))
      assertEquals(remote.meshPublicKeyHex, engine.meshPublicKeyHexForFingerprint(remote.meshFingerprintHex.uppercase()))
      assertNull(engine.meshPublicKeyHexForFingerprint("ab".repeat(32)))

      val link = PopopxMeshContactLink(
        contactId = 7L,
        meshFingerprint = remote.meshFingerprintHex,
        smpIdentity = "https://relay.example.invalid/a#${"A".repeat(43)}",
        createdAtMillis = 1L,
        updatedAtMillis = 1L,
      )
      val sent = withTimeout(5_000) {
        PopopxDirectMeshChat.sendOverMesh(
          engine = engine,
          link = link,
          text = "offline island bridge",
          messageId = "island-1",
          allowAnonymousBridge = true,
          offlineQueue = PopopxOfflineQueue.inMemory(),
        )
      }
      assertEquals("island-1", sent.meta.msgUuid)
      assertTrue(
        transport.packets().any { it.type == PopopxMeshMessageType.MESH_BRIDGE.wireValue },
        "offline island must hand the bridge envelope to the relay link even without a Noise session",
      )

      val plain = PopopxMeshEnvelope.text(id = "island-plain", body = "no bridge", hopTTL = 5)
      val failure = assertFailsWith<PopopxMeshSendError> { engine.send(plain, remote.meshPublicKeyHex) }
      assertTrue(failure.failure is PopopxMeshSendFailure.NoSessionWithPeer)
    } finally {
      engine.stop()
      engine.shutdown()
    }
  }

  @Test
  fun sendOverMeshPersistsSentLedgerWhenNoQueuedEntryExists() = runBlocking {
    val pair = pair()
    val queue = PopopxOfflineQueue.inMemory()
    val now = System.currentTimeMillis()
    val messageId = "mesh-persist-1"
    try {
      pair.start()
      val binding = PopopxMeshContactLink(
        contactId = 79L,
        meshFingerprint = pair.b.localMeshFingerprintHex,
        smpIdentity = "smp://peer@relay.example/q",
        createdAtMillis = now,
        updatedAtMillis = now,
      )
      val item = PopopxDirectMeshChat.sendOverMesh(
        engine = pair.a,
        link = binding,
        text = "online mesh persisted",
        messageId = messageId,
        itemId = PopopxOfflineQueue.localItemIdFor(messageId),
        timestampMillis = now,
        localMeshOnly = false,
        allowAnonymousBridge = false,
        offlineQueue = queue,
        markSentOnTransportSuccess = true,
      )
      val entry = assertNotNull(queue.entry(messageId))
      assertEquals(79L, entry.contactId)
      assertEquals("online mesh persisted", entry.text)
      assertEquals(PopopxOfflineQueue.localItemIdFor(messageId), entry.localItemId)
      assertEquals(PopopxOfflinePhase.SENT, entry.phase)
      assertTrue(entry.bleDelivered)
      assertFalse(entry.pendingSmp)
      assertEquals(messageId, item.meta.msgUuid)
      assertEquals(messageId, item.meta.itemSharedMsgId)
      assertIs<CIStatus.SndSent>(item.meta.itemStatus)
      assertTrue(queue.pendingSmpEntries(now + 1).isEmpty())

      val restored = PopopxOfflineQueueReconciler.restoreChatItems(
        store = queue,
        contactId = 79L,
        existingItems = emptyList(),
        nowMs = now + 1,
      )
      assertEquals(1, restored.size)
      assertEquals(messageId, restored.single().meta.msgUuid)
      assertEquals("online mesh persisted", restored.single().meta.itemText)
      assertEquals(PopopxOfflineQueue.localItemIdFor(messageId), restored.single().id)

      val holdId = "mesh-hold-no-entry-1"
      PopopxDirectMeshChat.sendOverMesh(
        engine = pair.a,
        link = binding,
        text = "held without queued row",
        messageId = holdId,
        itemId = PopopxOfflineQueue.localItemIdFor(holdId),
        timestampMillis = now,
        localMeshOnly = false,
        allowAnonymousBridge = false,
        offlineQueue = queue,
        markSentOnTransportSuccess = false,
      )
      assertNull(queue.entry(holdId))
    } finally {
      pair.stop()
      queue.clear()
    }
  }

  @Test
  fun sendOverMeshMarksQueuedLedgerBleSentAndSingleCheck() = runBlocking {
    val pair = pair()
    val queue = PopopxOfflineQueue.inMemory()
    val messageId = "offline-ble-sent-1"
    val now = 1_800_000_000_000L
    try {
      pair.start()
      val binding = PopopxMeshContactLink(
        contactId = 77L,
        meshFingerprint = pair.b.localMeshFingerprintHex,
        smpIdentity = "smp://peer@relay.example/q",
        createdAtMillis = now,
        updatedAtMillis = now,
      )
      assertTrue(
        queue.append(
          PopopxOfflineQueueEntry(
            messageId = messageId,
            contactId = 77L,
            text = "offline ble",
            localItemId = PopopxOfflineQueue.localItemIdFor(messageId),
            createdAtMs = now,
            updatedAtMs = now,
            phase = PopopxOfflinePhase.QUEUED,
            bleDelivered = false,
            pendingSmp = true,
          ),
          now,
        ),
      )
      val item = PopopxDirectMeshChat.sendOverMesh(
        engine = pair.a,
        link = binding,
        text = "offline ble",
        messageId = messageId,
        itemId = PopopxOfflineQueue.localItemIdFor(messageId),
        timestampMillis = now,
        localMeshOnly = false,
        allowAnonymousBridge = false,
        offlineQueue = queue,
        markSentOnTransportSuccess = true,
      )
      val status = assertIs<CIStatus.SndSent>(item.meta.itemStatus)
      assertEquals(SndCIStatusProgress.Complete, status.sndProgress)
      val entry = assertNotNull(queue.entry(messageId))
      assertEquals(PopopxOfflinePhase.SENT, entry.phase)
      assertTrue(entry.bleDelivered)
      assertFalse(entry.pendingSmp)
      assertTrue(queue.pendingSmpEntries(now + 1).isEmpty())
    } finally {
      pair.stop()
      queue.clear()
    }
  }

  @Test
  fun bridgeUplinkHoldStaysQueuedUntilAcceptedBridgedAckMarksSingleCheck() = runBlocking {
    val pair = pair()
    val queue = PopopxOfflineQueue.inMemory()
    val messageId = "offline-bridge-hold-1"
    val now = 1_800_000_000_000L
    PopopxDirectMeshBridgeAck.clear()
    try {
      pair.start()
      val binding = PopopxMeshContactLink(
        contactId = 78L,
        meshFingerprint = pair.b.localMeshFingerprintHex,
        smpIdentity = "smp://peer-b@relay.example/q",
        createdAtMillis = now,
        updatedAtMillis = now,
      )
      assertTrue(
        queue.append(
          PopopxOfflineQueueEntry(
            messageId = messageId,
            contactId = 78L,
            text = "offline bridge",
            localItemId = PopopxOfflineQueue.localItemIdFor(messageId),
            createdAtMs = now,
            updatedAtMs = now,
            phase = PopopxOfflinePhase.QUEUED,
            bleDelivered = false,
            pendingSmp = true,
          ),
          now,
        ),
      )
      val held = PopopxDirectMeshChat.sendOverMesh(
        engine = pair.a,
        link = binding,
        text = "offline bridge",
        messageId = messageId,
        itemId = PopopxOfflineQueue.localItemIdFor(messageId),
        timestampMillis = now,
        localMeshOnly = false,
        allowAnonymousBridge = false,
        offlineQueue = queue,
        markSentOnTransportSuccess = false,
      )
      assertIs<CIStatus.SndQueued>(held.meta.itemStatus)
      assertEquals(PopopxOfflinePhase.QUEUED, assertNotNull(queue.entry(messageId)).phase)
      assertTrue(queue.pendingSmpEntries(now + 1).any { it.messageId == messageId })

      val ingress = PopopxDirectMeshIngress(
        hub = PopopxMeshEventHub(),
        links = { PopopxMeshContactLinkStore(FakeMeshSecrets()) },
        dedup = PopopxSharedMessageDeduplicator.inMemory(),
        deliver = { _, _ -> true },
        offlineQueue = queue,
      )
      assertFalse(ingress.ingest(PopopxMeshEvent.BridgedAck(PopopxMeshBridgedAck(messageId = messageId, accepted = false))))
      val stillQueued = assertNotNull(queue.entry(messageId))
      assertEquals(PopopxOfflinePhase.QUEUED, stillQueued.phase)
      assertFalse(stillQueued.bleDelivered)
      assertTrue(stillQueued.pendingSmp)
      assertFalse(stillQueued.bridgedAcked)

      assertTrue(ingress.ingest(PopopxMeshEvent.BridgedAck(PopopxMeshBridgedAck(messageId = messageId, accepted = true))))
      val sent = assertNotNull(queue.entry(messageId))
      assertEquals(PopopxOfflinePhase.SENT, sent.phase)
      assertTrue(sent.bleDelivered)
      assertFalse(sent.pendingSmp)
      assertTrue(sent.bridgedAcked)
      assertTrue(queue.pendingSmpEntries(now + 1).isEmpty())
    } finally {
      pair.stop()
      queue.clear()
      PopopxDirectMeshBridgeAck.clear()
    }
  }

  @Test
  fun bridgedAckPersistsBridgedAckedAndRestoresSingleCheckAfterRestart() = runBlocking {
    val tempDir = Files.createTempDirectory("popopx-bridge-ack-persist").toFile()
    val file = File(tempDir, PopopxOfflineQueue.FILE_NAME)
    val now = 1_800_000_000_000L
    val queue = PopopxOfflineQueue(fileURL = file)
    val messageId = "Router-Bridged-Persist-1"
    val failedId = "Router-Bridged-Rejected-1"
    fun queued(id: String) = PopopxOfflineQueueEntry(
      messageId = id,
      contactId = 7L,
      text = "bridged persist",
      localItemId = PopopxOfflineQueue.localItemIdFor(id),
      createdAtMs = now,
      updatedAtMs = now,
      phase = PopopxOfflinePhase.QUEUED,
      bleDelivered = false,
      pendingSmp = true,
    )
    PopopxDirectMeshBridgeAck.clear()
    try {
      assertTrue(queue.append(queued(messageId), now))
      assertTrue(queue.append(queued(failedId), now))
      val peer = PopopxMeshIdentity.generate()
      val links = PopopxMeshContactLinkStore(FakeMeshSecrets())
      assertNotNull(links.bind(7L, peer.meshFingerprintHex, "smp://peer@relay.example/q", nowMillis = 10L))
      val ingress = PopopxDirectMeshIngress(
        hub = PopopxMeshEventHub(),
        links = { links },
        dedup = PopopxSharedMessageDeduplicator.inMemory(),
        deliver = { _, _ -> true },
        offlineQueue = queue,
      )

      assertTrue(ingress.ingest(PopopxMeshEvent.BridgedAck(PopopxMeshBridgedAck(messageId = messageId, accepted = true))))
      assertTrue(PopopxDirectMeshBridgeAck.isBridged(messageId))
      val persisted = assertNotNull(queue.entry(messageId))
      assertTrue(persisted.bridgedAcked)
      assertEquals(PopopxOfflinePhase.SENT, persisted.phase)
      assertTrue(persisted.bleDelivered)
      assertFalse(persisted.pendingSmp)
      assertTrue(file.readText().contains("\"bridged_acked\":true"))
      assertFalse(queue.markBridgedAcked(messageId, now + 1L), "repeat bridged ack is idempotent")

      assertFalse(ingress.ingest(PopopxMeshEvent.BridgedAck(PopopxMeshBridgedAck(messageId = failedId, accepted = false))))
      assertFalse(PopopxDirectMeshBridgeAck.isBridged(failedId))
      assertFalse(assertNotNull(queue.entry(failedId)).bridgedAcked)
      assertEquals(PopopxOfflinePhase.QUEUED, assertNotNull(queue.entry(failedId)).phase)

      // Simulate a process restart: memory state is gone, then the ledger is reopened and restored.
      PopopxDirectMeshBridgeAck.clear()
      assertFalse(PopopxDirectMeshBridgeAck.isBridged(messageId))
      val reopened = PopopxOfflineQueue(fileURL = file)
      assertTrue(assertNotNull(reopened.entry(messageId)).bridgedAcked)
      val restored = PopopxOfflineQueueReconciler.restoreChatItems(
        store = reopened,
        contactId = 7L,
        existingItems = emptyList(),
        nowMs = now + 20L,
      )
      assertTrue(restored.any { it.meta.msgUuid == messageId })
      assertTrue(PopopxDirectMeshBridgeAck.isBridged(messageId))
      assertFalse(PopopxDirectMeshBridgeAck.isBridged(failedId))
      val restoredItem = restored.first { it.meta.msgUuid == messageId }
      assertTrue(popopxIsBridged(restoredItem.meta))
      val meta = CIMeta.getSample(
        id = 1L,
        ts = Instant.fromEpochMilliseconds(now),
        text = "bridged persist",
        msgUuid = messageId,
        itemSharedMsgId = messageId,
      )
      assertTrue(popopxIsBridged(meta))

      // A fresh ingress startup rehydrates the bridged label from the reopened ledger as well.
      PopopxDirectMeshBridgeAck.clear()
      val restartedIngress = PopopxDirectMeshIngress(
        hub = PopopxMeshEventHub(),
        links = { links },
        dedup = PopopxSharedMessageDeduplicator.inMemory(),
        deliver = { _, _ -> true },
        offlineQueue = reopened,
      )
      restartedIngress.start()
      try {
        assertTrue(restartedIngress.isPumping)
        assertTrue(PopopxDirectMeshBridgeAck.isBridged(messageId))
        assertFalse(PopopxDirectMeshBridgeAck.isBridged(failedId))
      } finally {
        restartedIngress.stop()
      }
    } finally {
      PopopxDirectMeshBridgeAck.clear()
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun sendOverMeshDefersUnknownFingerprintAndRejectsInvalidFingerprintBeforeSending() = runBlocking {
    val pair = pair()
    val queue = PopopxOfflineQueue.inMemory()
    try {
      pair.start()
      // pair.start() returns once the peer key is recorded; Noise XX and identity frames may still land on the wire.
      fun dataPackets() = pair.wireA.packets().count {
        it.type != PopopxMeshMessageType.NOISE_HANDSHAKE.wireValue &&
          it.type != PopopxMeshMessageType.NOISE_ENCRYPTED.wireValue
      }
      val sentBefore = dataPackets()
      val unknown = link(45L, "ab".repeat(32), updated = 1L)
      val deferred = PopopxDirectMeshChat.sendOverMesh(
        pair.a,
        unknown,
        "nobody home",
        messageId = "unknown-1",
        itemId = -4501L,
        timestampMillis = 1_800_000_000_000L,
        offlineQueue = queue,
      )
      assertEquals("unknown-1", deferred.meta.msgUuid)
      assertTrue(deferred.meta.itemStatus is CIStatus.SndQueued)
      val queued = assertNotNull(queue.entry("unknown-1"))
      assertEquals(45L, queued.contactId)
      assertEquals(PopopxOfflinePhase.QUEUED, queued.phase)
      assertFalse(queued.bleDelivered)
      assertTrue(queued.pendingSmp)
      assertEquals("nobody home", queued.text)

      val invalid = link(46L, "not-a-key", updated = 1L)
      assertFailsWith<IllegalArgumentException> {
        PopopxDirectMeshChat.sendOverMesh(pair.a, invalid, "bad", messageId = "invalid-1", offlineQueue = queue)
      }
      assertNull(queue.entry("invalid-1"))
      assertEquals(sentBefore, dataPackets())
    } finally {
      pair.stop()
      queue.clear()
    }
  }

  private fun inboundEvent(
    peer: PopopxMeshIdentity,
    messageId: String,
    body: PopopxMeshBody,
    broadcast: Boolean = false,
    receivedAtMillis: Long = 1_700_000_000_000L,
  ): PopopxMeshEvent.Inbound {
    val keyBytes = requireNotNull(peer.meshPublicKeyHex.meshHexToBytes())
    return PopopxMeshEvent.Inbound(
      PopopxMeshInbound(
        messageId = messageId,
        sender = PopopxMeshPeerID.fromPublicKey(keyBytes),
        senderMeshPublicKey = keyBytes,
        recipient = null,
        hopCount = 0,
        isBroadcast = broadcast,
        receivedAtMillis = receivedAtMillis,
        body = body,
      )
    )
  }

  @Test
  fun ingressDeliversBoundTextOnceAndHandlesBridgedAck() = runBlocking {
    val peer = PopopxMeshIdentity.generate()
    val fp = peer.meshFingerprintHex
    val store = PopopxMeshContactLinkStore(FakeMeshSecrets())
    assertNotNull(store.bind(7L, fp, "smp://peer@relay.example/q", nowMillis = 10L))
    val delivered = CopyOnWriteArrayList<Pair<Long, ChatItem>>()
    var accept = true
    val ingress = PopopxDirectMeshIngress(
      hub = PopopxMeshEventHub(),
      links = { store },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      deliver = { contactId, item ->
        if (accept) delivered.add(contactId to item)
        accept
      },
    )
    PopopxDirectMeshBridgeAck.clear()
    try {
      val event = inboundEvent(peer, "mesh-msg-1", PopopxMeshBody.Text("hi mesh"), receivedAtMillis = 1_700_000_000_777L)
      assertTrue(ingress.ingest(event))
      assertEquals(1, delivered.size)
      assertEquals(7L, delivered.first().first)
      val item = delivered.first().second
      assertTrue(item.chatDir is CIDirection.DirectRcv)
      assertEquals("mesh-msg-1", item.meta.msgUuid)
      assertEquals("hi mesh", item.meta.itemText)
      assertEquals(Instant.fromEpochMilliseconds(1_700_000_000_777L), item.meta.itemTs)

      // A second copy of the same id is rejected without invoking delivery again.
      assertFalse(ingress.ingest(event))
      assertEquals(1, delivered.size)

      // Failed delivery stays retryable because the id was not marked seen.
      accept = false
      val retryEvent = inboundEvent(peer, "mesh-msg-2", PopopxMeshBody.Text("retry me"))
      assertFalse(ingress.ingest(retryEvent))
      accept = true
      assertTrue(ingress.ingest(retryEvent))
      assertEquals(2, delivered.size)
      assertFalse(ingress.ingest(retryEvent))

      // Broadcasts, unknown senders, delivery acks and non-inbound events are ignored.
      assertFalse(ingress.ingest(inboundEvent(peer, "broadcast-1", PopopxMeshBody.Text("b"), broadcast = true)))
      val foreign = PopopxMeshIdentity.generate()
      assertFalse(ingress.ingest(inboundEvent(foreign, "foreign-1", PopopxMeshBody.Text("f"))))
      assertFalse(ingress.ingest(inboundEvent(peer, "ack-1", PopopxMeshBody.Control(PopopxMeshControlFrame.DeliveryAck("mesh-msg-1")))))
      assertFalse(ingress.ingest(PopopxMeshEvent.BluetoothState(chat.popopx.common.mesh.PopopxBluetoothState.POWERED_ON)))
      assertEquals(2, delivered.size)

      // A bridged receipt marks the sender's original message id, not the ack envelope's own id.
      assertTrue(ingress.ingest(inboundEvent(peer, "ack-envelope-id", PopopxMeshBody.Control(PopopxMeshControlFrame.BridgedAck("mesh-msg-1")))))
      assertTrue(PopopxDirectMeshBridgeAck.isBridged("mesh-msg-1"))
      assertTrue("mesh-msg-1" in PopopxDirectMeshBridgeAck.state.value)
      assertFalse(PopopxDirectMeshBridgeAck.isBridged("ack-envelope-id"))
      assertFalse(PopopxDirectMeshBridgeAck.isBridged(null))

      // Engine-published BridgedAck events follow the same accepted-only rule.
      assertTrue(ingress.ingest(PopopxMeshEvent.BridgedAck(PopopxMeshBridgedAck(messageId = "event-msg-1", accepted = true))))
      assertTrue(PopopxDirectMeshBridgeAck.isBridged("event-msg-1"))
      assertFalse(ingress.ingest(PopopxMeshEvent.BridgedAck(PopopxMeshBridgedAck(messageId = "event-msg-2", accepted = false))))
      assertFalse(PopopxDirectMeshBridgeAck.isBridged("event-msg-2"))
    } finally {
      PopopxDirectMeshBridgeAck.clear()
    }
  }

  @Test
  fun bridgeAckStateTrimsDedupesAndCapsItsMemory() {
    PopopxDirectMeshBridgeAck.clear()
    try {
      PopopxDirectMeshBridgeAck.mark("  id-1  ")
      PopopxDirectMeshBridgeAck.mark("id-1")
      PopopxDirectMeshBridgeAck.mark("")
      assertEquals(setOf("id-1"), PopopxDirectMeshBridgeAck.state.value)
      assertTrue(PopopxDirectMeshBridgeAck.isBridged("id-1"))
      assertFalse(PopopxDirectMeshBridgeAck.isBridged("id-2"))

      val total = 1_030
      for (i in 2..total) PopopxDirectMeshBridgeAck.mark("id-$i")
      assertEquals(1_024, PopopxDirectMeshBridgeAck.state.value.size)
      assertFalse(PopopxDirectMeshBridgeAck.isBridged("id-1"))
      assertTrue(PopopxDirectMeshBridgeAck.isBridged("id-$total"))
      PopopxDirectMeshBridgeAck.clear()
      assertTrue(PopopxDirectMeshBridgeAck.state.value.isEmpty())
    } finally {
      PopopxDirectMeshBridgeAck.clear()
    }
  }

  @Test
  fun ingressPumpDeliversPublishedEventsAndStopsCleanly() = runBlocking {
    val peer = PopopxMeshIdentity.generate()
    val fp = peer.meshFingerprintHex
    val store = PopopxMeshContactLinkStore(FakeMeshSecrets())
    assertNotNull(store.bind(9L, fp, "smp://peer@relay.example/q", nowMillis = 10L))
    val delivered = CopyOnWriteArrayList<Pair<Long, ChatItem>>()
    val hub = PopopxMeshEventHub()
    val ingress = PopopxDirectMeshIngress(
      hub = hub,
      links = { store },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      deliver = { contactId, item ->
        delivered.add(contactId to item)
        true
      },
    )
    try {
      ingress.start()
      assertTrue(ingress.isPumping)
      hub.publish(inboundEvent(peer, "pump-1", PopopxMeshBody.Text("pumped")))
      withTimeout(5_000) {
        while (delivered.isEmpty()) delay(10)
      }
      assertEquals(9L, delivered.single().first)
      assertEquals("pump-1", delivered.single().second.meta.msgUuid)
      assertEquals("pumped", delivered.single().second.meta.itemText)
    } finally {
      ingress.stop()
    }
    assertFalse(ingress.isPumping)
  }
}
