package chat.popopx.app.mesh

import androidx.compose.ui.graphics.Color
import chat.popopx.common.mesh.PopopxBridgeIncomingChats
import chat.popopx.common.mesh.PopopxBridgeIncomingStatus
import chat.popopx.common.mesh.PopopxCarrierSqlResult
import chat.popopx.common.mesh.PopopxCarrierSqlExecutor
import chat.popopx.common.mesh.PopopxDirectMeshChat
import chat.popopx.common.mesh.PopopxDirectMeshBridgeAck
import chat.popopx.common.mesh.PopopxDirectMeshIngress
import chat.popopx.common.mesh.PopopxDualPathPolicy
import chat.popopx.common.mesh.PopopxMeshAdvancedSettings
import chat.popopx.common.mesh.PopopxMeshBindingStore
import chat.popopx.common.mesh.PopopxMeshBody
import chat.popopx.common.mesh.PopopxMeshBridgeAck
import chat.popopx.common.mesh.PopopxMeshBridgeContact
import chat.popopx.common.mesh.PopopxMeshBridgeCrypto
import chat.popopx.common.mesh.PopopxMeshBridgeHeaderBuilder
import chat.popopx.common.mesh.PopopxMeshBridgeProductionDelivery
import chat.popopx.common.mesh.PopopxMeshBridgeEnvelope
import chat.popopx.common.mesh.PopopxMeshBridgeOpened
import chat.popopx.common.mesh.PopopxMeshBridgeService
import chat.popopx.common.mesh.PopopxMeshBridgedAck
import chat.popopx.common.mesh.PopopxMeshCarrierStore
import chat.popopx.common.mesh.PopopxMeshConfig
import chat.popopx.common.mesh.PopopxMeshContactLinkStore
import chat.popopx.common.mesh.PopopxMeshControlFrame
import chat.popopx.common.mesh.PopopxMeshEngine
import chat.popopx.common.mesh.PopopxMeshEvent
import chat.popopx.common.mesh.PopopxMeshEventHub
import chat.popopx.common.mesh.PopopxMeshIdentity
import chat.popopx.common.mesh.PopopxMeshInbound
import chat.popopx.common.mesh.PopopxMeshPeerID
import chat.popopx.common.mesh.PopopxMeshSMPDeliveryHeader
import chat.popopx.common.mesh.PopopxMeshSecretStore
import chat.popopx.common.mesh.PopopxMessageRouter
import chat.popopx.common.mesh.PopopxOfflineMessaging
import chat.popopx.common.mesh.PopopxOfflinePhase
import chat.popopx.common.mesh.PopopxOfflineQueue
import chat.popopx.common.mesh.PopopxOfflineQueueEntry
import chat.popopx.common.mesh.meshHexToBytes
import chat.popopx.common.mesh.PopopxReverseAck
import chat.popopx.common.mesh.PopopxReverseBridgePayload
import chat.popopx.common.mesh.PopopxReverseBridgeRegistry
import chat.popopx.common.mesh.PopopxReverseCarrier
import chat.popopx.common.mesh.PopopxReverseCarrierOutcome
import chat.popopx.common.mesh.PopopxReverseIslandBeacons
import chat.popopx.common.mesh.PopopxReverseLocalBeacon
import chat.popopx.common.mesh.PopopxReverseMeshBridgeCodec
import chat.popopx.common.mesh.PopopxReverseMeshBridgeCrypto
import chat.popopx.common.mesh.PopopxReverseMeshBridgeLimits
import chat.popopx.common.mesh.PopopxReverseMeshBridgeWire
import chat.popopx.common.mesh.PopopxReverseMeshRuntime
import chat.popopx.common.mesh.PopopxReverseRegistration
import chat.popopx.common.mesh.PopopxReverseRegistrationOutcome
import chat.popopx.common.mesh.PopopxReverseReplyBeacon
import chat.popopx.common.mesh.PopopxReverseResponderBeacons
import chat.popopx.common.mesh.PopopxReverseSmpSendResult
import chat.popopx.common.mesh.PopopxSMPBridgeDelivering
import chat.popopx.common.mesh.PopopxSMPBridgeReceipt
import chat.popopx.common.mesh.PopopxSharedMessageDeduplicator
import chat.popopx.common.mesh.PopopxSyntheticInboxMessage
import chat.popopx.common.mesh.PopopxSyntheticInboxReconciler
import chat.popopx.common.mesh.PopopxSyntheticInboxStore
import chat.popopx.common.model.CIContent
import chat.popopx.common.model.CIDirection
import chat.popopx.common.model.CIMeta
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.ChatPagination
import chat.popopx.common.model.ChatType
import chat.popopx.common.model.Contact
import chat.popopx.common.model.LocalProfile
import chat.popopx.common.model.MsgContent
import chat.popopx.common.model.MsgReceiptStatus
import chat.popopx.common.model.NavigationInfo
import chat.popopx.common.model.SndCIStatusProgress
import chat.popopx.common.platform.chatModel
import chat.popopx.common.views.chat.apiLoadMessages
import chat.popopx.res.MR
import chat.popopx.res.ic_check_filled
import chat.popopx.res.ic_double_check
import chat.popopx.res.ic_schedule
import com.russhwolf.settings.PropertiesSettings
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxReverseMeshBridgeTest {
  private class RecordingSqlExecutor(
    private val responder: (String) -> PopopxCarrierSqlResult,
  ) : PopopxCarrierSqlExecutor {
    val statements = ArrayList<String>()
    val rhIds = ArrayList<Long?>()

    override suspend fun execute(rhId: Long?, sql: String): PopopxCarrierSqlResult {
      rhIds += rhId
      statements += sql
      return responder(sql)
    }
  }

  private class RecordingBridgeDeliverer : PopopxSMPBridgeDelivering {
    val delivered = CopyOnWriteArrayList<PopopxMeshBridgeEnvelope>()

    override suspend fun deliverBridgeEnvelope(envelope: PopopxMeshBridgeEnvelope): Result<PopopxSMPBridgeReceipt> {
      delivered += envelope
      return Result.success(PopopxSMPBridgeReceipt(relayReference = "reverse-relay-ref"))
    }
  }

  private fun hex(text: String): String {
    val digits = "0123456789ABCDEF"
    val out = StringBuilder(text.length * 2)
    for (byte in text.encodeToByteArray()) {
      val value = byte.toInt() and 0xFF
      out.append(digits[value ushr 4])
      out.append(digits[value and 0x0F])
    }
    return out.toString()
  }

  private fun hexDecode(text: String): ByteArray {
    require(text.length % 2 == 0) { "odd hex length" }
    return ByteArray(text.length / 2) { index ->
      text.substring(index * 2, index * 2 + 2).toInt(16).toByte()
    }
  }

  private fun hexEncode(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

  private fun b64url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

  private fun b64url(text: String): String = b64url(text.encodeToByteArray())

  private fun loadVector(): Map<String, String> {
    val raw = assertNotNull(javaClass.classLoader.getResourceAsStream("reverse_vector.out"))
      .use { it.readBytes() }
    assertEquals(3248, raw.size)
    val digest = MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    assertEquals("7ffc8659a795077884c06eea6cf592341cdc9af0c40a103f7d41913481a9a1cf", digest)
    return raw.decodeToString().lineSequence()
      .filter { it.isNotBlank() }
      .associate { line ->
        val separator = line.indexOf('=')
        require(separator > 0) { "bad vector line" }
        line.substring(0, separator) to line.substring(separator + 1)
      }
  }

  private fun nonce(seed: Int): ByteArray =
    ByteArray(PopopxReverseMeshBridgeLimits.BEACON_NONCE_BYTES) { index ->
      ((seed * 37 + index) and 0xFF).toByte()
    }

  private fun registrationFrame(
    beaconId: String,
    issuedAt: Long,
    nonce: ByteArray,
    ttlSec: Int = PopopxReverseMeshBridgeLimits.DEFAULT_TTL_SEC,
    islandPub: ByteArray,
  ): String = assertNotNull(
    PopopxReverseMeshBridgeCodec.encodeRegistration(
      PopopxReverseRegistration(
        beaconId = beaconId,
        islandPub = islandPub,
        issuedAt = issuedAt,
        nonce = nonce,
        ttlSec = ttlSec,
      ),
    ),
  )

  private fun carrierText(
    beaconId: String,
    messageId: String,
    ciphertext: ByteArray = byteArrayOf(1, 2, 3),
    packetId: String = messageId,
  ): String = assertNotNull(
    PopopxReverseMeshBridgeCodec.encodeCarrier(
      PopopxReverseCarrier(
        beaconId = beaconId,
        messageId = messageId,
        packetId = packetId,
        ciphertext = ciphertext,
      ),
    ),
  )

  private fun replyBeacon(
    beaconId: String,
    islandPub: ByteArray,
    expiresAt: Long,
    relayAddress: String = "smp://relay.example/queue",
    queueId: String = "queue-1",
  ): PopopxReverseReplyBeacon =
    PopopxReverseReplyBeacon(
      beaconId = beaconId,
      islandPub = islandPub,
      expiresAt = expiresAt,
      relayAddress = relayAddress,
      queueId = queueId,
    )

  private fun fixedSecrets(seedHex: String): FakeMeshSecrets {
    val secrets = FakeMeshSecrets()
    assertTrue(
      secrets.set(
        hexDecode(seedHex),
        PopopxMeshSecretStore.IDENTITY_SERVICE,
        PopopxMeshSecretStore.IDENTITY_ACCOUNT,
      ),
    )
    return secrets
  }

  private fun newEngine(
    secrets: FakeMeshSecrets,
    transport: DuplexMeshWire,
    nowMillis: () -> Long,
    bridgeService: PopopxMeshBridgeService? = null,
  ): PopopxMeshEngine =
    PopopxMeshEngine(
      config = PopopxMeshConfig(connectTimeout = 1.0),
      transport = transport,
      hub = PopopxMeshEventHub(),
      secrets = secrets,
      nowMillis = nowMillis,
      relayDelay = { 0.0 },
      bridgeService = bridgeService,
    )

  @Test
  fun reverseVectorMatchesIosContractByteForByte() {
    val vector = loadVector()
    val sender = assertNotNull(PopopxMeshIdentity.of(hexDecode(vector.getValue("sender_priv_hex"))))
    val island = assertNotNull(PopopxMeshIdentity.of(hexDecode(vector.getValue("island_priv_hex"))))
    assertEquals(vector.getValue("sender_pub_hex"), sender.meshPublicKeyHex)
    assertEquals(vector.getValue("island_pub_hex"), island.meshPublicKeyHex)
    assertEquals(vector.getValue("island_pub_b64url"), PopopxReverseMeshBridgeCodec.encodeIslandPub(island.publicKey))
    assertContentEquals(island.publicKey, PopopxReverseMeshBridgeCodec.decodeIslandPub(vector.getValue("island_pub_b64url")))

    val messageId = vector.getValue("message_id")
    val packetId = vector.getValue("packet_id")
    val beaconId = vector.getValue("beacon_id")
    val text = vector.getValue("text")
    val nonce = hexDecode(vector.getValue("nonce_hex"))

    val aad = assertNotNull(
      PopopxReverseMeshBridgeCrypto.associatedData(messageId, beaconId, sender.publicKey, island.publicKey),
    )
    assertEquals(vector.getValue("aad_hex"), hexEncode(aad))
    assertTrue(aad.decodeToString().startsWith("${vector.getValue("domain")}\u0000"))

    val shared = assertNotNull(PopopxMeshBridgeCrypto.sharedSecret(sender, island.meshPublicKeyHex))
    assertEquals(vector.getValue("shared_hex"), hexEncode(shared))
    val key = assertNotNull(PopopxMeshBridgeCrypto.deriveKey(shared, aad))
    assertEquals(vector.getValue("key_hex"), hexEncode(key))

    val sealed = assertNotNull(
      PopopxReverseMeshBridgeCrypto.sealWithNonce(messageId, beaconId, text, sender, island.publicKey, nonce),
    )
    assertEquals(vector.getValue("ciphertext_hex"), hexEncode(sealed))
    assertEquals(vector.getValue("ciphertext_bytes").toInt(), sealed.size)
    assertEquals(vector.getValue("ciphertext_b64"), Base64.getEncoder().encodeToString(sealed))

    val opened = assertNotNull(PopopxReverseMeshBridgeCrypto.openEnvelope(sealed, messageId, beaconId, island))
    assertEquals(text, opened.text)
    assertContentEquals(sender.publicKey, opened.senderPublicKey)
    assertEquals(vector.getValue("opened"), PopopxReverseMeshBridgeCrypto.open(sealed, messageId, beaconId, island))

    val third = assertNotNull(PopopxMeshIdentity.of(hexDecode("b1".repeat(32))))
    assertNull(PopopxReverseMeshBridgeCrypto.openEnvelope(sealed, messageId, beaconId, third))
    assertNull(PopopxReverseMeshBridgeCrypto.openWithIslandPublic(sealed, messageId, beaconId, island, sender.publicKey))
    assertNull(PopopxReverseMeshBridgeCrypto.openEnvelope(sealed, "other-message", beaconId, island))
    assertNull(PopopxReverseMeshBridgeCrypto.openEnvelope(sealed, messageId, "other-beacon", island))
    assertEquals("true", vector.getValue("blind_box_open_nil"))

    val beacon = PopopxReverseReplyBeacon(
      beaconId = beaconId,
      islandPub = island.publicKey,
      expiresAt = 1_800_000_000_000L,
      relayAddress = "smp://relay.vector.popopx.chat",
      queueId = "reverse-vector-queue",
    )
    assertEquals(vector.getValue("reply_beacon_json"), PopopxReverseMeshBridgeCodec.encodeReplyBeacon(beacon))
    val payload = PopopxReverseBridgePayload(text = text, replyBeacon = beacon)
    val payloadJson = assertNotNull(PopopxReverseMeshBridgeCodec.encodeBridgePayload(payload))
    assertEquals(vector.getValue("bridge_payload_json"), payloadJson)
    assertEquals(payload, PopopxReverseMeshBridgeCodec.decodeBridgePayload(payloadJson))

    val carrier = PopopxReverseCarrier(
      beaconId = beaconId,
      messageId = messageId,
      packetId = packetId,
      ciphertext = sealed,
    )
    val encodedCarrier = assertNotNull(PopopxReverseMeshBridgeCodec.encodeCarrier(carrier))
    assertEquals(vector.getValue("carrier_text"), encodedCarrier)
    assertEquals(vector.getValue("carrier_text_bytes").toInt(), encodedCarrier.encodeToByteArray().size)
    assertEquals(carrier, PopopxReverseMeshBridgeCodec.decodeCarrier(encodedCarrier))
    val carrierJson = assertNotNull(
      PopopxReverseMeshBridgeCodec.decodeBase64UrlStrict(
        encodedCarrier.removePrefix(PopopxReverseMeshBridgeWire.CARRIER_PREFIX),
      ),
    ).decodeToString()
    assertEquals(
      Json.parseToJsonElement(vector.getValue("carrier_json")),
      Json.parseToJsonElement(carrierJson),
    )

    val registration = PopopxReverseRegistration(
      beaconId = beaconId,
      islandPub = island.publicKey,
      issuedAt = 1_799_999_000_000L,
      nonce = assertNotNull(PopopxReverseMeshBridgeCodec.decodeBase64UrlStrict("sLGys7S1tre4ubq7vL2-vw")),
      ttlSec = 1_800,
    )
    val registrationFrame = assertNotNull(PopopxReverseMeshBridgeCodec.encodeRegistration(registration))
    assertEquals(vector.getValue("registration_frame"), registrationFrame)
    assertEquals(registration, PopopxReverseMeshBridgeCodec.decodeRegistration(registrationFrame))
    val registrationJson = assertNotNull(
      PopopxReverseMeshBridgeCodec.decodeBase64UrlStrict(
        registrationFrame.removePrefix(PopopxReverseMeshBridgeWire.REGISTRATION_PREFIX),
      ),
    ).decodeToString()
    assertEquals(
      Json.parseToJsonElement(vector.getValue("registration_json")),
      Json.parseToJsonElement(registrationJson),
    )

    val ack = PopopxReverseAck(beaconId = beaconId, messageId = messageId, delivered = true)
    val ackText = assertNotNull(PopopxReverseMeshBridgeCodec.encodeAck(ack))
    assertEquals(vector.getValue("ack_text"), ackText)
    assertEquals(ack, PopopxReverseMeshBridgeCodec.decodeAck(ackText))
    val ackJson = assertNotNull(
      PopopxReverseMeshBridgeCodec.decodeBase64UrlStrict(
        ackText.removePrefix(PopopxReverseMeshBridgeWire.ACK_PREFIX),
      ),
    ).decodeToString()
    assertEquals(Json.parseToJsonElement(vector.getValue("ack_json")), Json.parseToJsonElement(ackJson))
  }

  @Test
  fun trustSwitchesDefaultFalseAndRegistryRejectsUnauthorizedPeers() {
    val defaults = PropertiesSettings(Properties())
    val advanced = PopopxMeshAdvancedSettings(defaults)
    val peer = "5714769d116bf76436ae74bc793d2c30ad1903c59ac5273805c7e2698b410c36"
    val peerUpper = peer.uppercase()

    assertFalse(advanced.isTrustedReverseBridge(peer))
    assertFalse(advanced.allowReverseBridgeForPeer(peer))
    assertFalse(advanced.isTrustedReverseBridge(peerUpper))
    assertFalse(advanced.isTrustedReverseBridge("not-a-key"))
    assertFalse(advanced.allowReverseBridgeForPeer(""))
    assertFalse(advanced.setIsTrustedReverseBridge("bad", true))
    assertFalse(advanced.setAllowReverseBridgeForPeer("bad", true))
    assertFalse(defaults.hasKey(PopopxMeshAdvancedSettings.TRUSTED_REVERSE_BRIDGE_KEY_PREFIX + peer))
    assertFalse(defaults.hasKey(PopopxMeshAdvancedSettings.ALLOW_REVERSE_BRIDGE_PEER_KEY_PREFIX + peer))

    assertTrue(advanced.setIsTrustedReverseBridge(peerUpper, true))
    assertTrue(advanced.isTrustedReverseBridge(peer))
    assertEquals(true, defaults.getBooleanOrNull(PopopxMeshAdvancedSettings.TRUSTED_REVERSE_BRIDGE_KEY_PREFIX + peer))
    assertFalse(advanced.allowReverseBridgeForPeer(peer))

    assertTrue(advanced.setAllowReverseBridgeForPeer(peerUpper, true))
    assertTrue(advanced.allowReverseBridgeForPeer(peer))
    assertEquals(true, defaults.getBooleanOrNull(PopopxMeshAdvancedSettings.ALLOW_REVERSE_BRIDGE_PEER_KEY_PREFIX + peer))
    assertTrue(advanced.isTrustedReverseBridge(peer))

    assertTrue(advanced.setIsTrustedReverseBridge(peer, false))
    assertFalse(advanced.isTrustedReverseBridge(peer))
    assertFalse(defaults.hasKey(PopopxMeshAdvancedSettings.TRUSTED_REVERSE_BRIDGE_KEY_PREFIX + peer))
    assertTrue(advanced.allowReverseBridgeForPeer(peer))
    assertTrue(advanced.setAllowReverseBridgeForPeer(peer, false))
    assertFalse(advanced.allowReverseBridgeForPeer(peer))
    assertFalse(defaults.hasKey(PopopxMeshAdvancedSettings.ALLOW_REVERSE_BRIDGE_PEER_KEY_PREFIX + peer))

    val islandPub = ByteArray(32) { (it + 1).toByte() }
    var now = 1_800_000_000_000L
    val allowed = mutableSetOf("a".repeat(64))
    val denied = "b".repeat(64)
    val registry = PopopxReverseBridgeRegistry(
      allowPeer = { it in allowed },
      nowMillis = { now },
    )
    val validFrame = registrationFrame("beacon-auth-01", now, nonce(1), islandPub = islandPub)
    assertIs<PopopxReverseRegistrationOutcome.Rejected>(registry.register(null, validFrame))
    assertIs<PopopxReverseRegistrationOutcome.Rejected>(registry.register("zz", validFrame))
    assertEquals(
      "unauthorized_sender",
      (registry.register("zz", validFrame) as PopopxReverseRegistrationOutcome.Rejected).reason,
    )
    assertEquals(
      "unauthorized_sender",
      (registry.register(denied, validFrame) as PopopxReverseRegistrationOutcome.Rejected).reason,
    )
    assertEquals(
      "invalid_registration",
      (registry.register("a".repeat(64), "PPXREV1_REG:not-base64!") as PopopxReverseRegistrationOutcome.Rejected).reason,
    )
    assertIs<PopopxReverseRegistrationOutcome.Accepted>(registry.register("a".repeat(64), validFrame))
    assertIs<PopopxReverseCarrierOutcome.Accepted>(
      registry.admitCarrier(carrierText("beacon-auth-01", "msg-auth-1", packetId = "msg-auth-1"), now),
    )
    allowed.remove("a".repeat(64))
    val revoked = registry.admitCarrier(carrierText("beacon-auth-01", "msg-auth-2", packetId = "msg-auth-2"), now)
    assertIs<PopopxReverseCarrierOutcome.Rejected>(revoked)
    assertEquals("unauthorized_sender", revoked.reason)
  }

  @Test
  fun registrationValidationTtlClockSkewReplayAndOwnership() {
    val islandPub = ByteArray(32) { (it * 3 + 5).toByte() }
    val peerA = "a".repeat(64)
    val peerB = "b".repeat(64)
    var now = 1_800_000_000_000L
    val registry = PopopxReverseBridgeRegistry(
      allowPeer = { it == peerA || it == peerB },
      nowMillis = { now },
    )

    val noTtlJson =
      """{"beacon_id":"beacon-notll-1","island_pub":"${b64url(islandPub)}","issued_at":$now,"nonce":"${b64url(nonce(2))}","v":1}"""
    val decodedDefault = assertNotNull(
      PopopxReverseMeshBridgeCodec.decodeRegistration("PPXREV1_REG:${b64url(noTtlJson)}"),
    )
    assertEquals(PopopxReverseMeshBridgeLimits.DEFAULT_TTL_SEC, decodedDefault.ttlSec)
    val acceptedDefault = assertIs<PopopxReverseRegistrationOutcome.Accepted>(
      registry.register(peerA, "PPXREV1_REG:${b64url(noTtlJson)}"),
    )
    assertEquals(now + 1_800_000L, acceptedDefault.expiresAt)

    for (ttl in listOf(0, 7201, -1)) {
      assertNull(
        PopopxReverseMeshBridgeCodec.encodeRegistration(
          PopopxReverseRegistration(
            beaconId = "beacon-ttl-bad",
            islandPub = islandPub,
            issuedAt = now,
            nonce = nonce(3),
            ttlSec = ttl,
          ),
        ),
      )
      val raw =
        """{"beacon_id":"beacon-ttl-bad","island_pub":"${b64url(islandPub)}","issued_at":$now,"nonce":"${b64url(nonce(3))}","ttl_sec":$ttl,"v":1}"""
      assertNull(PopopxReverseMeshBridgeCodec.decodeRegistration("PPXREV1_REG:${b64url(raw)}"))
    }
    assertIs<PopopxReverseRegistrationOutcome.Accepted>(
      registry.register(peerA, registrationFrame("beacon-ttl-max1", now, nonce(4), ttlSec = 7200, islandPub = islandPub)),
    )
    val nullTtlJson =
      """{"beacon_id":"beacon-ttl-non","island_pub":"${b64url(islandPub)}","issued_at":$now,"nonce":"${b64url(nonce(5))}","ttl_sec":null,"v":1}"""
    val decodedNullTtl = assertNotNull(
      PopopxReverseMeshBridgeCodec.decodeRegistration("PPXREV1_REG:${b64url(nullTtlJson)}"),
    )
    assertEquals(PopopxReverseMeshBridgeLimits.DEFAULT_TTL_SEC, decodedNullTtl.ttlSec)

    val exactPast = registry.register(peerA, registrationFrame("beacon-skew-01", now - 300_000L, nonce(6), islandPub = islandPub))
    assertIs<PopopxReverseRegistrationOutcome.Accepted>(exactPast)
    val exactFuture = registry.register(peerA, registrationFrame("beacon-skew-02", now + 300_000L, nonce(7), islandPub = islandPub))
    assertIs<PopopxReverseRegistrationOutcome.Accepted>(exactFuture)
    val stalePast = registry.register(peerA, registrationFrame("beacon-skew-03", now - 300_001L, nonce(8), islandPub = islandPub))
    assertEquals("stale_issued_at", (stalePast as PopopxReverseRegistrationOutcome.Rejected).reason)
    val staleFuture = registry.register(peerA, registrationFrame("beacon-skew-04", now + 300_001L, nonce(9), islandPub = islandPub))
    assertEquals("stale_issued_at", (staleFuture as PopopxReverseRegistrationOutcome.Rejected).reason)
    val invalidMin = registry.register(peerA, registrationFrame("beacon-skew-05", Long.MIN_VALUE, nonce(10), islandPub = islandPub))
    assertEquals("invalid_issued_at", (invalidMin as PopopxReverseRegistrationOutcome.Rejected).reason)
    val invalidMax = registry.register(peerA, registrationFrame("beacon-skew-06", Long.MAX_VALUE, nonce(11), islandPub = islandPub))
    assertEquals("invalid_issued_at", (invalidMax as PopopxReverseRegistrationOutcome.Rejected).reason)

    val replayFrame = registrationFrame("beacon-replay-1", now, nonce(12), islandPub = islandPub)
    assertIs<PopopxReverseRegistrationOutcome.Accepted>(registry.register(peerA, replayFrame))
    val replay = registry.register(peerA, replayFrame)
    assertEquals("replay_nonce", (replay as PopopxReverseRegistrationOutcome.Rejected).reason)
    now += PopopxReverseMeshBridgeLimits.RATE_WINDOW_MS
    val refreshed = registry.register(
      peerA,
      registrationFrame("beacon-replay-1", now, nonce(13), ttlSec = 60, islandPub = islandPub),
    )
    assertIs<PopopxReverseRegistrationOutcome.Accepted>(refreshed)
    assertEquals(now + 60_000L, refreshed.expiresAt)

    assertIs<PopopxReverseRegistrationOutcome.Accepted>(
      registry.register(peerA, registrationFrame("beacon-owner-1", now, nonce(14), islandPub = islandPub)),
    )
    val stolen = registry.register(peerB, registrationFrame("beacon-owner-1", now, nonce(15), islandPub = islandPub))
    assertEquals("beacon_owned", (stolen as PopopxReverseRegistrationOutcome.Rejected).reason)

    val expiryRegistry = PopopxReverseBridgeRegistry(
      allowPeer = { it == peerA },
      nowMillis = { now },
    )
    assertIs<PopopxReverseRegistrationOutcome.Accepted>(
      expiryRegistry.register(peerA, registrationFrame("beacon-expire-1", now, nonce(16), ttlSec = 1, islandPub = islandPub)),
    )
    assertIs<PopopxReverseCarrierOutcome.Accepted>(
      expiryRegistry.admitCarrier(carrierText("beacon-expire-1", "msg-expire-1", packetId = "msg-expire-1"), now + 500L),
    )
    assertNotNull(expiryRegistry.activeBeacon("beacon-expire-1"))
    now += 1_000L
    assertNull(expiryRegistry.activeBeacon("beacon-expire-1"))
    assertEquals(0, expiryRegistry.beaconCount())
    val expired = expiryRegistry.admitCarrier(
      carrierText("beacon-expire-1", "msg-expire-2", packetId = "msg-expire-2"),
      now,
    )
    assertEquals("unknown_beacon", (expired as PopopxReverseCarrierOutcome.Rejected).reason)
  }

  @Test
  fun registrationRateLimitEvictionAndCarrierAdmission() {
    val islandPub = ByteArray(32) { (it * 5 + 1).toByte() }
    val peerA = "a".repeat(64)
    var now = 1_800_000_000_000L
    val registry = PopopxReverseBridgeRegistry(
      allowPeer = { it == peerA },
      nowMillis = { now },
    )
    repeat(PopopxReverseMeshBridgeLimits.MAX_REGISTRATIONS_PER_WINDOW) { index ->
      val outcome = registry.register(
        peerA,
        registrationFrame("beacon-rate-${index.toString().padStart(2, '0')}", now, nonce(index + 1), islandPub = islandPub),
      )
      assertIs<PopopxReverseRegistrationOutcome.Accepted>(outcome)
    }
    val eleventh = registry.register(peerA, registrationFrame("beacon-rate-11", now, nonce(20), islandPub = islandPub))
    assertEquals("rate_limited", (eleventh as PopopxReverseRegistrationOutcome.Rejected).reason)
    now += PopopxReverseMeshBridgeLimits.RATE_WINDOW_MS
    assertIs<PopopxReverseRegistrationOutcome.Accepted>(
      registry.register(peerA, registrationFrame("beacon-rate-11", now, nonce(21), islandPub = islandPub)),
    )

    val carrierRegistry = PopopxReverseBridgeRegistry(
      allowPeer = { it == peerA },
      nowMillis = { now },
    )
    assertIs<PopopxReverseRegistrationOutcome.Accepted>(
      carrierRegistry.register(peerA, registrationFrame("beacon-carry-01", now, nonce(30), islandPub = islandPub)),
    )
    for (index in 0 until PopopxReverseMeshBridgeLimits.MAX_CARRIERS_PER_BEACON_WINDOW) {
      val id = "msg-carry-${index.toString().padStart(2, '0')}"
      assertIs<PopopxReverseCarrierOutcome.Accepted>(
        carrierRegistry.admitCarrier(carrierText("beacon-carry-01", id, packetId = id), now),
      )
    }
    val over = carrierRegistry.admitCarrier(carrierText("beacon-carry-01", "msg-carry-over", packetId = "msg-carry-over"), now)
    assertEquals("rate_limited", (over as PopopxReverseCarrierOutcome.Rejected).reason)
    now += PopopxReverseMeshBridgeLimits.RATE_WINDOW_MS
    val replay = carrierRegistry.admitCarrier(carrierText("beacon-carry-01", "msg-carry-00", packetId = "msg-carry-00"), now)
    assertEquals("replay_carrier", (replay as PopopxReverseCarrierOutcome.Rejected).reason)
    assertIs<PopopxReverseCarrierOutcome.Accepted>(
      carrierRegistry.admitCarrier(carrierText("beacon-carry-01", "msg-carry-new", packetId = "msg-carry-new"), now),
    )
    // A new message id is accepted; the same id from any time is still a replay.
    val replayAgain = carrierRegistry.admitCarrier(
      carrierText("beacon-carry-01", "msg-carry-new", packetId = "msg-carry-new"),
      now + 1L,
    )
    assertEquals("replay_carrier", (replayAgain as PopopxReverseCarrierOutcome.Rejected).reason)

    var lruNow = 1_800_000_000_000L
    val lru = PopopxReverseBridgeRegistry(
      allowPeer = { it == peerA },
      nowMillis = { lruNow },
      maxBeacons = 2,
    )
    assertIs<PopopxReverseRegistrationOutcome.Accepted>(
      lru.register(peerA, registrationFrame("beacon-lru-01", lruNow, nonce(40), islandPub = islandPub)),
    )
    lruNow += 1_000L
    assertIs<PopopxReverseRegistrationOutcome.Accepted>(
      lru.register(peerA, registrationFrame("beacon-lru-02", lruNow, nonce(41), islandPub = islandPub)),
    )
    lruNow += 1_000L
    assertIs<PopopxReverseCarrierOutcome.Accepted>(
      lru.admitCarrier(carrierText("beacon-lru-01", "msg-lru-1", packetId = "msg-lru-1"), lruNow),
    )
    lruNow += 1_000L
    assertIs<PopopxReverseRegistrationOutcome.Accepted>(
      lru.register(peerA, registrationFrame("beacon-lru-03", lruNow, nonce(42), islandPub = islandPub)),
    )
    assertEquals(2, lru.beaconCount())
    assertNotNull(lru.activeBeacon("beacon-lru-01"))
    assertNotNull(lru.activeBeacon("beacon-lru-03"))
    assertNull(lru.activeBeacon("beacon-lru-02"))

    val boundedReplay = PopopxReverseBridgeRegistry(
      allowPeer = { it == peerA },
      nowMillis = { now },
      maxReplayEntries = 2,
    )
    repeat(3) { index ->
      assertIs<PopopxReverseRegistrationOutcome.Accepted>(
        boundedReplay.register(
          peerA,
          registrationFrame("beacon-rep-${index.toString().padStart(2, '0')}", now, nonce(50 + index), islandPub = islandPub),
        ),
      )
    }
    assertEquals(2, boundedReplay.replayCount())
    val invalid = boundedReplay.admitCarrier("PPXREV1:not-json", now)
    assertEquals("invalid_carrier", (invalid as PopopxReverseCarrierOutcome.Rejected).reason)
    val unknown = boundedReplay.admitCarrier(carrierText("beacon-unknown-1", "msg-unknown-1", packetId = "msg-unknown-1"), now)
    assertEquals("unknown_beacon", (unknown as PopopxReverseCarrierOutcome.Rejected).reason)
  }

  @Test
  fun islandBeaconsRefreshKeepsIdRotatesNonceAndExpires() {
    var now = 1_800_000_000_000L
    var idCalls = 0
    var nonceCounter = 0
    val islandPub = ByteArray(32) { (it + 9).toByte() }
    val beacons = PopopxReverseIslandBeacons(
      nowMillis = { now },
      beaconIdGenerator = {
        idCalls += 1
        "beacon-id-${idCalls.toString().padStart(4, '0')}"
      },
      nonceGenerator = {
        nonceCounter += 1
        ByteArray(16) { index -> if (index == 0) nonceCounter.toByte() else 7 }
      },
      ttlSec = 1_800,
    )
    val bridge = "c".repeat(64)

    assertNull(beacons.ensureBeacon("bad", "smp://relay.example/q", "queue-1", now))
    assertNull(beacons.ensureBeacon(bridge, "https://relay.example/q", "queue-1", now))
    assertNull(beacons.ensureBeacon(bridge, "smp://relay.example/q", "", now))

    val first = assertNotNull(beacons.ensureBeacon(bridge, "smp://relay.example/q", "queue-1", now))
    assertEquals("beacon-id-0001", first.beaconId)
    assertEquals(1, idCalls)
    assertEquals(now + 1_800_000L, first.expiresAt)
    assertEquals(1, first.nonce[0].toInt())
    assertEquals(1, beacons.count(now))
    assertNull(beacons.activeForBridge(bridge, now))
    assertNotNull(beacons.active(first.beaconId, now))

    val repeated = assertNotNull(beacons.ensureBeacon(bridge, "smp://relay.example/q", "queue-1", now + 1_000L))
    assertEquals(first.beaconId, repeated.beaconId)
    assertContentEquals(first.nonce, repeated.nonce)
    assertEquals(first.expiresAt, repeated.expiresAt)
    assertEquals(1, idCalls)

    val bound = beacons.withIslandIdentity(first, islandPub)
    assertEquals(first.beaconId, bound.beaconId)
    assertContentEquals(islandPub, bound.islandPub)
    val activeForBridge = assertNotNull(beacons.activeForBridge(bridge, now))
    assertContentEquals(islandPub, activeForBridge.islandPub)
    val active = assertNotNull(beacons.active(first.beaconId, now))
    assertContentEquals(islandPub, active.islandPub)

    now = first.expiresAt - 450_000L
    val refreshed = assertNotNull(beacons.ensureBeacon(bridge, "smp://relay.example/q", "queue-1", now))
    assertEquals(first.beaconId, refreshed.beaconId)
    assertEquals(1, idCalls)
    assertFalse(refreshed.nonce.contentEquals(first.nonce))
    assertEquals(now + 1_800_000L, refreshed.expiresAt)
    assertContentEquals(islandPub, refreshed.islandPub)

    now += 1_000L
    val forced = assertNotNull(
      beacons.ensureBeacon(bridge, "smp://relay.example/q", "queue-1", now, forceRefresh = true),
    )
    assertEquals(first.beaconId, forced.beaconId)
    assertFalse(forced.nonce.contentEquals(refreshed.nonce))
    assertEquals(now + 1_800_000L, forced.expiresAt)

    now = forced.expiresAt
    assertNull(beacons.active(forced.beaconId, now))
    assertNull(beacons.activeForBridge(bridge, now))
    assertEquals(0, beacons.count(now))
    val reissued = assertNotNull(beacons.ensureBeacon(bridge, "smp://relay.example/q", "queue-1", now))
    assertEquals("beacon-id-0002", reissued.beaconId)
    assertEquals(2, idCalls)
    assertFalse(reissued.nonce.contentEquals(forced.nonce))

    beacons.remove(bridge)
    assertEquals(0, beacons.count(now))
    assertNotNull(beacons.ensureBeacon(bridge, "smp://relay.example/q", "queue-1", now))
    beacons.clear()
    assertEquals(0, beacons.count(now))
  }

  @Test
  fun responderBeaconCacheValidatesExpiryAndContactDominated() {
    var now = 1_800_000_000_000L
    val islandPub = ByteArray(32) { (it + 17).toByte() }
    val cache = PopopxReverseResponderBeacons(nowMillis = { now }, maxEntries = 2)

    assertFalse(cache.observe(0L, replyBeacon("beacon-cache-01", islandPub, now + 10_000L), now))
    assertFalse(cache.observe(1L, null, now))
    assertFalse(cache.observe(1L, replyBeacon("short", islandPub, now + 10_000L), now))
    assertFalse(cache.observe(1L, replyBeacon("beacon-cache-01", ByteArray(31), now + 10_000L), now))
    assertFalse(cache.observe(1L, replyBeacon("beacon-cache-01", islandPub, now + 10_000L, relayAddress = "https://x"), now))
    assertFalse(cache.observe(1L, replyBeacon("beacon-cache-01", islandPub, now + 10_000L, queueId = ""), now))
    assertFalse(cache.observe(1L, replyBeacon("beacon-cache-01", islandPub, now), now))

    val first = replyBeacon("beacon-cache-01", islandPub, now + 10_000L)
    assertTrue(cache.observe(1L, first, now))
    assertEquals(first, cache.active(1L, now))
    assertNull(cache.active(2L, now))

    assertTrue(cache.observe(1L, first.copy(expiresAt = now + 5_000L), now))
    assertEquals(now + 10_000L, assertNotNull(cache.active(1L, now)).expiresAt)
    val newer = first.copy(expiresAt = now + 20_000L)
    assertTrue(cache.observe(1L, newer, now))
    assertEquals(newer, cache.active(1L, now))

    val second = replyBeacon("beacon-cache-02", islandPub, now + 15_000L)
    assertTrue(cache.observe(2L, second, now))
    assertEquals(2, cache.count(now))
    val third = replyBeacon("beacon-cache-03", islandPub, now + 30_000L)
    assertTrue(cache.observe(3L, third, now))
    assertEquals(2, cache.count(now))
    assertEquals(newer, cache.active(1L, now))
    assertNull(cache.active(2L, now))
    assertEquals(third, cache.active(3L, now))

    now += 20_000L
    assertNull(cache.active(1L, now))
    assertEquals(1, cache.count(now))
    assertEquals(third, cache.active(3L, now))
    cache.remove(3L)
    assertEquals(0, cache.count(now))
    assertTrue(cache.observe(4L, first.copy(expiresAt = now + 1_000L), now))
    assertEquals(1, cache.count(now))
    cache.clear()
    assertEquals(0, cache.count(now))
  }

  @Test
  fun blindBoxCryptoRejectsOversizeTamperAndWrongKeys() {
    val vector = loadVector()
    val sender = assertNotNull(PopopxMeshIdentity.of(hexDecode(vector.getValue("sender_priv_hex"))))
    val island = assertNotNull(PopopxMeshIdentity.of(hexDecode(vector.getValue("island_priv_hex"))))
    val messageId = vector.getValue("message_id")
    val beaconId = vector.getValue("beacon_id")
    val nonce = hexDecode(vector.getValue("nonce_hex"))
    val sealed = assertNotNull(
      PopopxReverseMeshBridgeCrypto.sealWithNonce(messageId, beaconId, vector.getValue("text"), sender, island.publicKey, nonce),
    )

    val maxPlaintext = "a".repeat(PopopxReverseMeshBridgeLimits.MAX_PLAINTEXT_BYTES)
    val maxSealed = assertNotNull(
      PopopxReverseMeshBridgeCrypto.sealWithNonce(messageId, beaconId, maxPlaintext, sender, island.publicKey, nonce),
    )
    assertEquals(PopopxReverseMeshBridgeLimits.MAX_CIPHERTEXT_BYTES, maxSealed.size)
    assertEquals(maxPlaintext, PopopxReverseMeshBridgeCrypto.open(maxSealed, messageId, beaconId, island))
    assertNull(
      PopopxReverseMeshBridgeCrypto.sealWithNonce(
        messageId,
        beaconId,
        maxPlaintext + "a",
        sender,
        island.publicKey,
        nonce,
      ),
    )

    assertNull(PopopxReverseMeshBridgeCrypto.sealWithNonce(messageId, beaconId, "hi", sender, island.publicKey, ByteArray(11)))
    assertNull(PopopxReverseMeshBridgeCrypto.sealWithNonce(messageId, beaconId, "hi", sender, island.publicKey, ByteArray(13)))
    assertNull(PopopxReverseMeshBridgeCrypto.sealWithNonce("m".repeat(129), beaconId, "hi", sender, island.publicKey, nonce))
    assertNotNull(PopopxReverseMeshBridgeCrypto.sealWithNonce("m".repeat(128), beaconId, "hi", sender, island.publicKey, nonce))
    assertNull(PopopxReverseMeshBridgeCrypto.sealWithNonce(messageId, "abcdefg", "hi", sender, island.publicKey, nonce))
    assertNotNull(PopopxReverseMeshBridgeCrypto.sealWithNonce(messageId, "b".repeat(64), "hi", sender, island.publicKey, nonce))
    assertNull(PopopxReverseMeshBridgeCrypto.sealWithNonce(messageId, "b".repeat(65), "hi", sender, island.publicKey, nonce))
    assertNull(PopopxReverseMeshBridgeCrypto.sealWithNonce(messageId, beaconId, "hi", sender, ByteArray(31), nonce))
    assertNull(PopopxReverseMeshBridgeCrypto.sealWithNonce(messageId, beaconId, "hi", sender, ByteArray(32), nonce))
    assertNull(PopopxReverseMeshBridgeCrypto.associatedData("", beaconId, sender.publicKey, island.publicKey))
    assertNull(PopopxReverseMeshBridgeCrypto.associatedData(messageId, "short", sender.publicKey, island.publicKey))
    assertNull(PopopxReverseMeshBridgeCrypto.associatedData(messageId, beaconId, ByteArray(31), island.publicKey))
    assertNull(PopopxReverseMeshBridgeCrypto.associatedData(messageId, beaconId, sender.publicKey, ByteArray(33)))

    val wrongVersion = sealed.copyOf().also { it[0] = 2 }
    assertNull(PopopxReverseMeshBridgeCrypto.open(wrongVersion, messageId, beaconId, island))
    val flippedSender = sealed.copyOf().also { it[1] = (it[1].toInt() xor 1).toByte() }
    assertNull(PopopxReverseMeshBridgeCrypto.open(flippedSender, messageId, beaconId, island))
    val zeroSender = sealed.copyOf().also { for (index in 1..32) it[index] = 0 }
    assertNull(PopopxReverseMeshBridgeCrypto.open(zeroSender, messageId, beaconId, island))
    val flippedNonce = sealed.copyOf().also { it[PopopxReverseMeshBridgeCrypto.HEADER_BYTES] = (it[PopopxReverseMeshBridgeCrypto.HEADER_BYTES].toInt() xor 1).toByte() }
    assertNull(PopopxReverseMeshBridgeCrypto.open(flippedNonce, messageId, beaconId, island))
    val flippedBody = sealed.copyOf().also { it[PopopxReverseMeshBridgeCrypto.HEADER_BYTES + PopopxReverseMeshBridgeCrypto.NONCE_BYTES] = (it[PopopxReverseMeshBridgeCrypto.HEADER_BYTES + PopopxReverseMeshBridgeCrypto.NONCE_BYTES].toInt() xor 1).toByte() }
    assertNull(PopopxReverseMeshBridgeCrypto.open(flippedBody, messageId, beaconId, island))
    val flippedTag = sealed.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 1).toByte() }
    assertNull(PopopxReverseMeshBridgeCrypto.open(flippedTag, messageId, beaconId, island))
    assertNull(PopopxReverseMeshBridgeCrypto.open(sealed.copyOf(sealed.size - 1), messageId, beaconId, island))
    assertNull(PopopxReverseMeshBridgeCrypto.open(sealed + byteArrayOf(0), messageId, beaconId, island))
    assertNull(PopopxReverseMeshBridgeCrypto.open(maxSealed + byteArrayOf(0), messageId, beaconId, island))
    assertNull(PopopxReverseMeshBridgeCrypto.open(sealed.copyOf(60), messageId, beaconId, island))

    val carrierText = carrierText(beaconId, messageId, ciphertext = sealed)
    assertFalse(carrierText.contains(vector.getValue("text")))
    assertEquals(
      sealed.contentHashCode(),
      assertNotNull(PopopxReverseMeshBridgeCodec.decodeCarrier(carrierText)).ciphertext.contentHashCode(),
    )
    assertContentEquals(sealed, assertNotNull(PopopxReverseMeshBridgeCodec.decodeCarrier(carrierText)).ciphertext)
  }

  @Test
  fun codecStrictnessAndPayloadRules() {
    val codec = PopopxReverseMeshBridgeCodec
    val islandPub = ByteArray(32) { (it + 19).toByte() }
    val islandB64 = b64url(islandPub)

    assertTrue(codec.isValidBeaconId("abcdefgh"))
    assertFalse(codec.isValidBeaconId("abcdefg"))
    assertTrue(codec.isValidBeaconId("a".repeat(64)))
    assertFalse(codec.isValidBeaconId("a".repeat(65)))
    assertFalse(codec.isValidBeaconId("bad id!!"))
    assertFalse(codec.isValidBeaconId(null))
    assertTrue(codec.isValidMessageId("m"))
    assertTrue(codec.isValidMessageId("é".repeat(64)))
    assertFalse(codec.isValidMessageId("é".repeat(64) + "a"))
    assertFalse(codec.isValidMessageId(""))
    assertFalse(codec.isValidMessageId(null))
    assertFalse(codec.isValidPacketId("p".repeat(129)))
    assertTrue(codec.isValidRelayAddress("smp://relay.example/q"))
    assertFalse(codec.isValidRelayAddress("smp://"))
    assertFalse(codec.isValidRelayAddress("https://relay.example"))
    assertFalse(codec.isValidRelayAddress("smp://relay example"))
    assertTrue(codec.isValidRelayAddress("smp://" + "a".repeat(506)))
    assertFalse(codec.isValidRelayAddress("smp://" + "a".repeat(507)))
    assertTrue(codec.isValidQueueId("q".repeat(512)))
    assertFalse(codec.isValidQueueId("q".repeat(513)))
    assertFalse(codec.isValidQueueId(""))
    assertFalse(codec.isValidTtlSeconds(0))
    assertTrue(codec.isValidTtlSeconds(1))
    assertTrue(codec.isValidTtlSeconds(7200))
    assertFalse(codec.isValidTtlSeconds(7201))
    assertFalse(codec.isValidPublicKeyBytes(null))
    assertFalse(codec.isValidPublicKeyBytes(ByteArray(31)))
    assertTrue(codec.isValidPublicKeyBytes(ByteArray(32)))
    assertFalse(codec.isValidPublicKeyBytes(ByteArray(33)))

    assertEquals(islandB64, codec.encodeIslandPub(islandPub))
    assertNull(codec.encodeIslandPub(ByteArray(31)))
    assertNull(codec.decodeIslandPub("$islandB64="))
    assertNull(codec.decodeIslandPub("${islandB64}+"))
    assertNull(codec.decodeIslandPub("A"))
    assertNull(codec.decodeIslandPub("AAAA"))
    assertNull(codec.decodeBase64UrlStrict(""))
    assertNull(codec.decodeBase64UrlStrict("abc="))
    assertNull(codec.decodeBase64UrlStrict("ab+c"))
    assertNull(codec.decodeBase64UrlStrict("ab/c"))
    assertContentEquals(byteArrayOf(1, 2, 3), codec.decodeBase64UrlStrict("AQID"))
    assertNull(codec.decodeBase64Strict(""))
    assertNull(codec.decodeBase64Strict("AQI"))
    assertNull(codec.decodeBase64Strict("AQI==="))
    assertNull(codec.decodeBase64Strict("AQ=I"))
    assertNull(codec.decodeBase64Strict("AQ-E"))
    assertNull(codec.decodeBase64Strict("AQ E"))
    assertContentEquals(byteArrayOf(1, 2, 3, 4), codec.decodeBase64Strict("AQIDBA=="))

    val rawCarrierNoPacket =
      """{"beacon_id":"beacon-vector-0001","ciphertext":"AQID","message_id":"msg-1","v":1}"""
    val noPacket = assertNotNull(codec.decodeCarrier("PPXREV1:${b64url(rawCarrierNoPacket)}"))
    assertEquals("msg-1", noPacket.packetId)
    assertContentEquals(byteArrayOf(1, 2, 3), noPacket.ciphertext)
    val duplicateCarrier =
      """{"beacon_id":"beacon-vector-0001","beacon_id":"beacon-vector-0002","ciphertext":"AQID","message_id":"msg-1","v":1}"""
    assertNull(codec.decodeCarrier("PPXREV1:${b64url(duplicateCarrier)}"))
    val wrongVersion =
      """{"beacon_id":"beacon-vector-0001","ciphertext":"AQID","message_id":"msg-1","v":2}"""
    assertNull(codec.decodeCarrier("PPXREV1:${b64url(wrongVersion)}"))
    val unpaddedCipher =
      """{"beacon_id":"beacon-vector-0001","ciphertext":"AQI","message_id":"msg-1","v":1}"""
    assertNull(codec.decodeCarrier("PPXREV1:${b64url(unpaddedCipher)}"))
    val urlCipher =
      """{"beacon_id":"beacon-vector-0001","ciphertext":"AQ-E","message_id":"msg-1","v":1}"""
    assertNull(codec.decodeCarrier("PPXREV1:${b64url(urlCipher)}"))
    val emptyCipher =
      """{"beacon_id":"beacon-vector-0001","ciphertext":"","message_id":"msg-1","v":1}"""
    assertNull(codec.decodeCarrier("PPXREV1:${b64url(emptyCipher)}"))
    val packetNull =
      """{"beacon_id":"beacon-vector-0001","ciphertext":"AQID","message_id":"msg-1","packet_id":null,"v":1}"""
    assertEquals("msg-1", assertNotNull(codec.decodeCarrier("PPXREV1:${b64url(packetNull)}")).packetId)
    val packetWrongType =
      """{"beacon_id":"beacon-vector-0001","ciphertext":"AQID","message_id":"msg-1","packet_id":7,"v":1}"""
    assertNull(codec.decodeCarrier("PPXREV1:${b64url(packetWrongType)}"))
    assertNull(codec.decodeCarrier("PPXREV1:" + "A".repeat(8185)))
    assertNull(codec.decodeCarrier("PPXREV2:${b64url(rawCarrierNoPacket)}"))
    assertNull(codec.encodeCarrier(PopopxReverseCarrier(beaconId = "beacon-vector-0001", messageId = "m", packetId = "m", ciphertext = ByteArray(0))))
    assertNull(codec.encodeCarrier(PopopxReverseCarrier(beaconId = "beacon-vector-0001", messageId = "m", packetId = "m", ciphertext = ByteArray(4097))))
    assertNull(codec.encodeCarrier(PopopxReverseCarrier(beaconId = "short", messageId = "m", packetId = "m", ciphertext = byteArrayOf(1))))

    val ack = PopopxReverseAck(beaconId = "beacon-vector-0001", messageId = "msg-1", delivered = false)
    val ackText = assertNotNull(codec.encodeAck(ack))
    assertEquals(ack, codec.decodeAck(ackText))
    val duplicateAck =
      """{"beacon_id":"beacon-vector-0001","beacon_id":"beacon-vector-0002","delivered":true,"message_id":"msg-1","v":1}"""
    assertNull(codec.decodeAck("PPXREV1_ACK:${b64url(duplicateAck)}"))
    val wrongAckType =
      """{"beacon_id":"beacon-vector-0001","delivered":"true","message_id":"msg-1","v":1}"""
    assertNull(codec.decodeAck("PPXREV1_ACK:${b64url(wrongAckType)}"))
    assertNull(codec.decodeAck("PPXREV1_ACK:" + "A".repeat(1013)))
    assertNull(codec.encodeAck(PopopxReverseAck(beaconId = "short", messageId = "msg-1", delivered = true)))

    val dynamicNonce = b64url(ByteArray(16) { it.toByte() })
    fun rawRegistration(extraTtl: String, v: Int = 1, issuedAt: String = "1800000000000"): String =
      """{"beacon_id":"beacon-reg-0001","island_pub":"$islandB64","issued_at":$issuedAt,"nonce":"$dynamicNonce"$extraTtl,"v":$v}"""
    assertNotNull(codec.decodeRegistration("PPXREV1_REG:${b64url(rawRegistration(""))}"))
    assertNotNull(codec.decodeRegistration("PPXREV1_REG:${b64url(rawRegistration(",\"ttl_sec\":null"))}"))
    assertNotNull(codec.decodeRegistration("PPXREV1_REG:${b64url(rawRegistration(",\"ttl_sec\":7200"))}"))
    assertNull(codec.decodeRegistration("PPXREV1_REG:${b64url(rawRegistration(",\"ttl_sec\":0"))}"))
    assertNull(codec.decodeRegistration("PPXREV1_REG:${b64url(rawRegistration(",\"ttl_sec\":7201"))}"))
    assertNull(codec.decodeRegistration("PPXREV1_REG:${b64url(rawRegistration("", v = 2))}"))
    assertNull(codec.decodeRegistration("PPXREV1_REG:${b64url(rawRegistration("", issuedAt = "1800000000000.5"))}"))
    assertNull(codec.decodeRegistration("PPXREV1_REG:${b64url(rawRegistration("", issuedAt = "9223372036854775808"))}"))
    val duplicateReg =
      """{"beacon_id":"beacon-reg-0001","beacon_id":"beacon-reg-0002","island_pub":"$islandB64","issued_at":1800000000000,"nonce":"$dynamicNonce","v":1}"""
    assertNull(codec.decodeRegistration("PPXREV1_REG:${b64url(duplicateReg)}"))
    val shortNonce =
      """{"beacon_id":"beacon-reg-0001","island_pub":"$islandB64","issued_at":1800000000000,"nonce":"${b64url(ByteArray(15))}","v":1}"""
    assertNull(codec.decodeRegistration("PPXREV1_REG:${b64url(shortNonce)}"))
    assertNull(codec.decodeRegistration("PPXREV1_REG:" + "A".repeat(8181)))
    assertNull(
      codec.encodeRegistration(
        PopopxReverseRegistration(
          beaconId = "beacon-reg-0001",
          islandPub = islandPub,
          issuedAt = 1_800_000_000_000L,
          nonce = ByteArray(15),
        ),
      ),
    )
    assertNull(
      codec.encodeRegistration(
        PopopxReverseRegistration(
          beaconId = "beacon-reg-0001",
          islandPub = ByteArray(31),
          issuedAt = 1_800_000_000_000L,
          nonce = ByteArray(16),
        ),
      ),
    )

    assertEquals(PopopxReverseBridgePayload("plain", null), codec.decodeBridgePayload("plain"))
    assertEquals(PopopxReverseBridgePayload("{not json", null), codec.decodeBridgePayload("{not json"))
    assertEquals(PopopxReverseBridgePayload("{\"text\":\"hi\"}", null), codec.decodeBridgePayload("{\"text\":\"hi\"}"))
    assertNull(codec.decodeBridgePayload("{\"reply_beacon\":{},\"text\":\"x\"}"))
    assertNull(
      codec.decodeBridgePayload(
        "{\"reply_beacon\":{},\"text\":\"x\",\"text\":\"y\"}",
      ),
    )
    val beacon = replyBeacon("beacon-vector-0001", islandPub, 1_800_000_000_000L)
    assertEquals("legacy text", codec.encodeBridgePayload(PopopxReverseBridgePayload("legacy text", null)))
    assertNull(codec.encodeBridgePayload(PopopxReverseBridgePayload("x", beacon.copy(relayAddress = "https://x"))))
    assertNull(codec.encodeBridgePayload(PopopxReverseBridgePayload("a".repeat(4_000), beacon)))
    val encodedPayload = assertNotNull(codec.encodeBridgePayload(PopopxReverseBridgePayload("hello", beacon)))
    assertEquals(PopopxReverseBridgePayload("hello", beacon), codec.decodeBridgePayload(encodedPayload))
  }

  @Test
  fun scrubReverseCarriersDeletesAllFourPrefixesWithVerification() = runBlocking {
    val expectedPrefixes = listOf(
      PopopxReverseMeshBridgeWire.CARRIER_PREFIX,
      PopopxReverseMeshBridgeWire.ACK_PREFIX,
      PopopxReverseMeshBridgeWire.REGISTRATION_PREFIX,
      PopopxMeshBridgeAck.WIRE_PREFIX,
    )
    assertEquals(expectedPrefixes, PopopxMeshCarrierStore.REVERSE_PREFIXES)
    val prefixHexes = listOf(
      "505058524556313A",
      "505058524556315F41434B3A",
      "505058524556315F5245473A",
      "505058425247315F41434B3A",
    )
    assertEquals(expectedPrefixes.map { hex(it) }.toSet(), prefixHexes.toSet())

    fun rows(columns: List<String>, vararg data: List<String>): PopopxCarrierSqlResult =
      PopopxCarrierSqlResult.Rows(columns, data.toList())
    fun ok(): PopopxCarrierSqlResult = PopopxCarrierSqlResult.Rows(emptyList(), emptyList())

    val sql = RecordingSqlExecutor { statement ->
      when {
        statement.startsWith("SELECT chat_item_id AS item_id FROM chat_items WHERE") ->
          rows(listOf("item_id"), listOf("100"))
        statement.startsWith("SELECT COALESCE(contact_id, -1) AS contact_id") ->
          rows(listOf("contact_id", "group_id", "shared_hex", "created_by"), listOf("5", "-1", "ABCD", "-1"))
        statement.startsWith("SELECT message_id FROM chat_item_messages WHERE chat_item_id = 100") ->
          rows(listOf("message_id"), listOf("900"))
        statement.startsWith("DELETE FROM chat_item_reactions WHERE contact_id = 5") -> ok()
        statement.startsWith("DELETE FROM chat_item_messages WHERE message_id = 900") -> ok()
        statement.startsWith("UPDATE chat_items SET created_by_msg_id = NULL WHERE created_by_msg_id = 900") -> ok()
        statement.startsWith("DELETE FROM messages WHERE message_id = 900") -> ok()
        statement.startsWith("DELETE FROM chat_item_messages WHERE chat_item_id = 100") -> ok()
        statement.startsWith("DELETE FROM chat_item_versions WHERE chat_item_id = 100") -> ok()
        statement.startsWith("DELETE FROM chat_items WHERE chat_item_id = 100") -> ok()
        statement.startsWith("SELECT (SELECT COUNT(1) FROM chat_items WHERE chat_item_id = 100) AS c_items") ->
          rows(
            listOf("c_items", "c_versions", "c_links", "c_messages", "c_reactions"),
            listOf("0", "0", "0", "0", "0"),
          )
        statement.startsWith("SELECT chat_item_version_id AS version_id FROM chat_item_versions WHERE") ->
          rows(listOf("version_id"), listOf("501"))
        statement.startsWith("DELETE FROM chat_item_versions WHERE chat_item_version_id = 501") -> ok()
        statement.startsWith("SELECT message_id FROM messages WHERE") -> rows(listOf("message_id"), listOf("901"))
        statement.startsWith("DELETE FROM chat_item_messages WHERE message_id = 901") -> ok()
        statement.startsWith("UPDATE chat_items SET created_by_msg_id = NULL WHERE created_by_msg_id = 901") -> ok()
        statement.startsWith("DELETE FROM messages WHERE message_id = 901") -> ok()
        statement.startsWith("SELECT chat_item_reaction_id AS reaction_id FROM chat_item_reactions WHERE") ->
          rows(listOf("reaction_id"), listOf("701"))
        statement.startsWith("DELETE FROM chat_item_reactions WHERE chat_item_reaction_id = 701") -> ok()
        statement.startsWith("SELECT (SELECT COUNT(1) FROM chat_items WHERE (") ->
          rows(
            listOf("c_items", "c_versions", "c_messages", "c_reactions"),
            listOf("0", "0", "0", "0"),
          )
        else -> error("unexpected SQL: $statement")
      }
    }

    val summary = PopopxMeshCarrierStore(sql).scrubReverseCarriers(rhId = 9L)
    assertTrue(summary.completed)
    assertEquals(1, summary.itemsDeleted)
    assertEquals(1, summary.versionsDeleted)
    assertEquals(1, summary.messagesDeleted)
    assertEquals(1, summary.reactionsDeleted)
    assertEquals(0, summary.leftover)
    assertNull(summary.error)
    val scans = sql.statements.filter { it.startsWith("SELECT") && it.contains("instr(hex(") }
    val scanPrefixes = listOf(
      sql.statements.first { it.startsWith("SELECT chat_item_id AS item_id FROM chat_items WHERE") },
      sql.statements.first { it.startsWith("SELECT chat_item_version_id AS version_id FROM chat_item_versions WHERE") },
      sql.statements.first { it.startsWith("SELECT message_id FROM messages WHERE") },
      sql.statements.first { it.startsWith("SELECT chat_item_reaction_id AS reaction_id FROM chat_item_reactions WHERE") },
      sql.statements.first { it.startsWith("SELECT (SELECT COUNT(1) FROM chat_items WHERE (") },
    )
    assertTrue(scans.isNotEmpty())
    for (scan in scanPrefixes) {
      for (prefixHex in prefixHexes) {
        assertTrue(scan.contains(prefixHex), "missing reverse prefix $prefixHex in scan")
      }
    }
    assertTrue(sql.statements.any { it.startsWith("DELETE FROM chat_items WHERE chat_item_id = 100") })
    assertTrue(sql.statements.any { it.startsWith("DELETE FROM chat_item_versions WHERE chat_item_version_id = 501") })
    assertTrue(sql.statements.any { it.startsWith("DELETE FROM messages WHERE message_id = 901") })
    assertTrue(sql.statements.any { it.startsWith("DELETE FROM chat_item_reactions WHERE chat_item_reaction_id = 701") })
    assertTrue(sql.rhIds.all { it == 9L })

    fun emptyScrub(statement: String, leftovers: List<String>): PopopxCarrierSqlResult = when {
      statement.startsWith("SELECT chat_item_id AS item_id FROM chat_items WHERE") ->
        PopopxCarrierSqlResult.Rows(listOf("item_id"), emptyList())
      statement.startsWith("SELECT chat_item_version_id AS version_id FROM chat_item_versions WHERE") ->
        PopopxCarrierSqlResult.Rows(listOf("version_id"), emptyList())
      statement.startsWith("SELECT message_id FROM messages WHERE") ->
        PopopxCarrierSqlResult.Rows(listOf("message_id"), emptyList())
      statement.startsWith("SELECT chat_item_reaction_id AS reaction_id FROM chat_item_reactions WHERE") ->
        PopopxCarrierSqlResult.Rows(listOf("reaction_id"), emptyList())
      statement.startsWith("SELECT (SELECT COUNT(1) FROM chat_items WHERE (") ->
        PopopxCarrierSqlResult.Rows(listOf("c_items", "c_versions", "c_messages", "c_reactions"), listOf(leftovers))
      else -> error("unexpected SQL: $statement")
    }
    val leftoverStore = PopopxMeshCarrierStore(
      RecordingSqlExecutor { emptyScrub(it, listOf("1", "0", "0", "0")) },
    )
    val leftover = leftoverStore.scrubReverseCarriers(null)
    assertFalse(leftover.completed)
    assertEquals(1, leftover.leftover)
    assertEquals("reverse_leftover_rows", leftover.error)

    val failedScan = RecordingSqlExecutor { PopopxCarrierSqlResult.Failed("sql_down") }
    val failed = PopopxMeshCarrierStore(failedScan).scrubReverseCarriers(null)
    assertFalse(failed.completed)
    assertEquals("reverse_items_scan_failed", failed.error)
  }

  @Test
  fun endToEndReverseReplyDeliveryAckCleanupAndDedup() = runBlocking {
    val vector = loadVector()
    val islandPrivHex = vector.getValue("island_priv_hex")
    val responderPrivHex = vector.getValue("sender_priv_hex")
    val islandIdentity = assertNotNull(PopopxMeshIdentity.of(hexDecode(islandPrivHex)))
    val responderIdentity = assertNotNull(PopopxMeshIdentity.of(hexDecode(responderPrivHex)))
    val bridgeSeedHex = "b1".repeat(32)
    val bridgeIdentity = assertNotNull(PopopxMeshIdentity.of(hexDecode(bridgeSeedHex)))
    val islandHex = islandIdentity.meshPublicKeyHex
    val bridgeHex = bridgeIdentity.meshPublicKeyHex
    val beaconId = "beacon-vector-0001"
    val relayAddress = "smp://relay.popopx.test"
    val queueId = "queue-vector"
    val islandContactId = 7L
    val responderContactId = 77L

    var now = 1_799_999_500_000L
    val wireBridge = DuplexMeshWire(mtu = 4096)
    val wireIsland = DuplexMeshWire(mtu = 4096)
    wireBridge.peer = wireIsland
    wireIsland.peer = wireBridge
    val deliverer = RecordingBridgeDeliverer()
    val bridgeService = PopopxMeshBridgeService(
      enabledProvider = { true },
      onlineProvider = { true },
      deliverer = deliverer,
    )
    val bridgeEngine = newEngine(fixedSecrets(bridgeSeedHex), wireBridge, { now }, bridgeService)
    val islandEngine = newEngine(fixedSecrets(islandPrivHex), wireIsland, { now }, bridgeService)
    val responderEngine = newEngine(fixedSecrets(responderPrivHex), DuplexMeshWire(mtu = 1024), { now })
    assertEquals(bridgeHex, bridgeEngine.localMeshPublicKeyHex)
    assertEquals(islandHex, islandEngine.localMeshPublicKeyHex)
    assertEquals(responderIdentity.meshPublicKeyHex, responderEngine.localMeshPublicKeyHex)

    val islandScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val responderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val islandSettings = PropertiesSettings(Properties())
    val islandAdvanced = PopopxMeshAdvancedSettings(islandSettings)
    assertTrue(islandAdvanced.setIsTrustedReverseBridge(bridgeHex, true))
    var islandNonceCounter = 0
    val islandBeacons = PopopxReverseIslandBeacons(
      nowMillis = { now },
      beaconIdGenerator = { beaconId },
      nonceGenerator = {
        islandNonceCounter += 1
        ByteArray(16) { index -> if (index == 0) islandNonceCounter.toByte() else 0x33 }
      },
      ttlSec = 1_800,
    )
    val islandDedup = PopopxSharedMessageDeduplicator.inMemory()
    val islandHeader = PopopxMeshSMPDeliveryHeader(relayAddress, "peer-island", queueId)
    var islandOnline = false
    var islandDeliverOkay = true
    val delivered = CopyOnWriteArrayList<Pair<Long, ChatItem>>()
    val deliveryAttempts = CopyOnWriteArrayList<String>()
    val islandRuntime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = islandBeacons,
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = islandAdvanced,
      nowMillis = { now },
      networkOnline = { islandOnline },
      trustedBridgeHeader = { meshHex -> if (meshHex == bridgeHex) islandHeader else null },
      contactForSenderKey = { publicKey ->
        if (publicKey.contentEquals(responderIdentity.publicKey)) islandContactId else null
      },
      sendSmpText = { _, _ -> emptyList() },
      deleteInternal = { _, _ -> false },
      deliverInbound = { contactId, item ->
        val id = item.meta.msgUuid
        if (id != null) deliveryAttempts += id
        if (islandDeliverOkay) {
          delivered += contactId to item
          true
        } else {
          false
        }
      },
      dedup = islandDedup,
      engineProvider = { islandEngine },
      scope = islandScope,
    )

    val bridgeSettings = PropertiesSettings(Properties())
    val bridgeAdvanced = PopopxMeshAdvancedSettings(bridgeSettings)
    assertTrue(bridgeAdvanced.setAllowReverseBridgeForPeer(islandHex, true))
    val bridgeRegistry = PopopxReverseBridgeRegistry(
      allowPeer = { bridgeAdvanced.allowReverseBridgeForPeer(it) },
      nowMillis = { now },
    )
    val bridgeSmpSent = CopyOnWriteArrayList<Pair<Long, String>>()
    val bridgeDeleted = CopyOnWriteArrayList<Pair<Long, List<Long>>>()
    val bridgeRuntime = PopopxReverseMeshRuntime(
      registry = bridgeRegistry,
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = bridgeAdvanced,
      nowMillis = { now },
      networkOnline = { true },
      sendSmpText = { contactId, text ->
        bridgeSmpSent += contactId to text
        listOf(7_000L + bridgeSmpSent.size)
      },
      deleteInternal = { contactId, itemIds ->
        bridgeDeleted += contactId to itemIds
        true
      },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { bridgeEngine },
      scope = bridgeScope,
    )

    val responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now })
    val responderSent = CopyOnWriteArrayList<Pair<PopopxReverseReplyBeacon, String>>()
    val responderDeleted = CopyOnWriteArrayList<Pair<Long, List<Long>>>()
    var responderOnline = true
    val responderRuntime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = responderBeacons,
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { responderOnline },
      deleteInternal = { contactId, itemIds ->
        responderDeleted += contactId to itemIds
        true
      },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { responderEngine },
      scope = responderScope,
      sendReverseCarrier = { beacon, carrier ->
        responderSent += beacon to carrier
        PopopxReverseSmpSendResult(responderContactId, listOf(501L))
      },
    )

    try {
      bridgeRuntime.attach(bridgeEngine)
      islandRuntime.attach(islandEngine)
      bridgeEngine.start("Bridge")
      islandEngine.start("Island")
      bridgeEngine.beginHandshake(islandEngine.localMeshPublicKeyHex)
      withTimeout(5_000) {
        while (
          bridgeEngine.meshPublicKeyHexForFingerprint(islandEngine.localMeshFingerprintHex) == null ||
          islandEngine.meshPublicKeyHexForFingerprint(bridgeEngine.localMeshFingerprintHex) == null
        ) {
          delay(10)
        }
      }

      assertEquals(1, islandRuntime.tickIsland())
      withTimeout(5_000) {
        while (bridgeRegistry.activeBeacon(beaconId) == null) delay(10)
      }
      val registered = assertNotNull(bridgeRegistry.activeBeacon(beaconId))
      assertEquals(islandHex, registered.islandMeshPubHex)
      assertEquals(now + 1_800_000L, registered.expiresAt)
      assertContentEquals(islandIdentity.publicKey, registered.islandPub)
      assertEquals(0, islandRuntime.tickIsland())

      val firstBeacon = assertNotNull(islandBeacons.active(beaconId, now))
      assertEquals(now + 1_800_000L, firstBeacon.expiresAt)
      assertContentEquals(islandIdentity.publicKey, firstBeacon.islandPub)
      assertNotNull(islandRuntime.outboundReplyBeacon(now))
      val outboundBeforeRefresh = assertNotNull(islandRuntime.outboundReplyBeacon(now))
      assertEquals(beaconId, outboundBeforeRefresh.beaconId)
      assertContentEquals(islandIdentity.publicKey, outboundBeforeRefresh.islandPub)
      assertEquals(relayAddress, outboundBeforeRefresh.relayAddress)
      assertEquals(queueId, outboundBeforeRefresh.queueId)
      assertTrue(islandAdvanced.setIsTrustedReverseBridge(bridgeHex, false))
      assertNull(islandRuntime.outboundReplyBeacon(now))
      assertTrue(islandAdvanced.setIsTrustedReverseBridge(bridgeHex, true))
      islandOnline = true
      assertNull(islandRuntime.outboundReplyBeacon(now))
      assertEquals(0, islandRuntime.tickIsland())
      islandOnline = false

      now += 60_000L
      assertEquals(1, islandRuntime.tickIsland())
      withTimeout(5_000) {
        while (bridgeRegistry.activeBeacon(beaconId)?.expiresAt != now + 1_800_000L) delay(10)
      }
      val refreshed = assertNotNull(islandBeacons.active(beaconId, now))
      assertEquals(beaconId, refreshed.beaconId)
      assertFalse(refreshed.nonce.contentEquals(firstBeacon.nonce))
      assertEquals(now + 1_800_000L, refreshed.expiresAt)
      assertEquals(now + 1_800_000L, assertNotNull(bridgeRegistry.activeBeacon(beaconId)).expiresAt)
      val currentBeacon = assertNotNull(islandRuntime.outboundReplyBeacon(now))

      val contactLink = "https://relay.example/contact#/?smp=smp%3A%2F%2Fpeer-b%40relay.example%2Fqueue"
      val binding = assertNotNull(
        PopopxMeshContactLinkStore(FakeMeshSecrets()).bind(
          42L,
          bridgeEngine.localMeshFingerprintHex,
          contactLink,
          nowMillis = 100L,
        ),
      )
      withTimeout(5_000) {
        PopopxDirectMeshChat.sendOverMesh(
          engine = islandEngine,
          link = binding,
          text = vector.getValue("text"),
          messageId = vector.getValue("message_id"),
          itemId = -123L,
          timestampMillis = now,
          allowAnonymousBridge = true,
          replyBeacon = currentBeacon,
        )
      }
      withTimeout(5_000) {
        while (deliverer.delivered.none { it.messageId == vector.getValue("message_id") }) delay(10)
      }
      val carried = deliverer.delivered.first { it.messageId == vector.getValue("message_id") }
      assertEquals(vector.getValue("message_id"), carried.packetId)
      assertEquals(PopopxReverseMeshBridgeLimits.MESH_HOP_TTL, carried.hopTTL)
      assertFalse(carried.localMeshOnly)
      val bridgePlaintext = assertNotNull(bridgeEngine.openBridgeCiphertext(carried.ciphertext, carried.messageId))
      val decodedPayload = assertNotNull(PopopxReverseMeshBridgeCodec.decodeBridgePayload(bridgePlaintext))
      assertEquals(vector.getValue("text"), decodedPayload.text)
      assertEquals(currentBeacon, decodedPayload.replyBeacon)
      val replyBeacon = assertNotNull(decodedPayload.replyBeacon)

      assertTrue(responderRuntime.observeReplyBeacon(responderContactId, replyBeacon, now))
      responderOnline = false
      assertFalse(responderRuntime.sendReverseReply(responderEngine, responderContactId, "reply-offline-1", "x"))
      assertTrue(responderSent.isEmpty())
      responderOnline = true
      assertFalse(responderRuntime.sendReverseReply(responderEngine, 999L, "reply-no-beacon-1", "x"))
      assertFalse(responderRuntime.sendReverseReply(responderEngine, responderContactId, "x".repeat(129), "x"))
      assertTrue(responderSent.isEmpty())

      val replyId = "reverse-reply-0001"
      assertTrue(responderRuntime.sendReverseReply(responderEngine, responderContactId, replyId, "reply from online"))
      val sentPair = assertNotNull(responderSent.singleOrNull())
      assertEquals(replyBeacon.beaconId, sentPair.first.beaconId)
      val replyCarrier = assertNotNull(PopopxReverseMeshBridgeCodec.decodeCarrier(sentPair.second))
      assertEquals(replyId, replyCarrier.messageId)
      assertEquals(replyId, replyCarrier.packetId)
      assertEquals(replyBeacon.beaconId, replyCarrier.beaconId)
      assertEquals(1, responderRuntime.pendingResponderCount())
      assertEquals(listOf(responderContactId to listOf(501L)), responderDeleted)

      assertEquals(0, bridgeRuntime.pendingBridgeCount())
      assertTrue(bridgeRuntime.handleInboundSmpCarrier(responderContactId, sentPair.second))
      withTimeout(5_000) {
        while (delivered.isEmpty() || bridgeSmpSent.none { it.second.startsWith(PopopxReverseMeshBridgeWire.ACK_PREFIX) }) delay(10)
      }
      assertEquals(1, delivered.size)
      assertEquals(islandContactId, delivered.single().first)
      assertEquals("reply from online", delivered.single().second.meta.itemText)
      assertEquals(replyId, delivered.single().second.meta.msgUuid)
      assertFalse(islandDedup.claim(replyId))
      assertTrue(islandRuntime.onReverseCarrier(bridgeHex, replyId, sentPair.second, 1))
      assertEquals(1, delivered.size)
      assertEquals(1, deliveryAttempts.count { it == replyId })

      val ackEntry = bridgeSmpSent.first { it.second.startsWith(PopopxReverseMeshBridgeWire.ACK_PREFIX) }
      assertEquals(responderContactId, ackEntry.first)
      val ack = assertNotNull(PopopxReverseMeshBridgeCodec.decodeAck(ackEntry.second))
      assertEquals(replyBeacon.beaconId, ack.beaconId)
      assertEquals(replyId, ack.messageId)
      assertTrue(ack.delivered)
      assertEquals(0, bridgeRuntime.pendingBridgeCount())
      withTimeout(5_000) {
        while (bridgeDeleted.isEmpty()) delay(10)
      }
      assertEquals(responderContactId to listOf(7_001L), bridgeDeleted.first())
      assertFalse(responderRuntime.handleInboundSmpAck(999L, ackEntry.second))
      assertTrue(responderRuntime.handleInboundSmpAck(responderContactId, ackEntry.second))
      assertTrue(responderRuntime.isAckDelivered(replyId))
      assertTrue(replyId in responderRuntime.delivered.value)
      assertEquals(0, responderRuntime.pendingResponderCount())
      assertEquals(2, responderDeleted.size)
      assertEquals(responderContactId to listOf(501L), responderDeleted[1])
      assertFalse(responderRuntime.handleInboundSmpAck(responderContactId, ackEntry.second))

      val beforeAsync = responderSent.size
      assertTrue(responderRuntime.onNormalReplySent(responderContactId, "reverse-reply-async", "async reply"))
      withTimeout(5_000) {
        while (responderSent.size == beforeAsync) delay(10)
      }
      val asyncCarrier = assertNotNull(PopopxReverseMeshBridgeCodec.decodeCarrier(responderSent.last().second))
      assertEquals("reverse-reply-async", asyncCarrier.messageId)
      withTimeout(5_000) {
        while (responderDeleted.size < 3) delay(10)
      }

      islandDeliverOkay = false
      assertTrue(responderRuntime.sendReverseReply(responderEngine, responderContactId, "reverse-reply-0002", "second reply"))
      val secondCarrierText = responderSent.last().second
      assertTrue(bridgeRuntime.handleInboundSmpCarrier(responderContactId, secondCarrierText))
      withTimeout(5_000) {
        while (!deliveryAttempts.contains("reverse-reply-0002")) delay(10)
      }
      assertEquals(1, delivered.size)
      assertTrue(islandDedup.claim("reverse-reply-0002"))
      islandDedup.release("reverse-reply-0002")
      islandDeliverOkay = true
      assertTrue(islandRuntime.onReverseCarrier(bridgeHex, "reverse-reply-0002", secondCarrierText, 1))
      assertEquals(2, delivered.size)
      assertEquals("second reply", delivered.last().second.meta.itemText)
    } finally {
      runCatching { bridgeEngine.stop() }
      runCatching { islandEngine.stop() }
      bridgeEngine.shutdown()
      islandEngine.shutdown()
      responderEngine.shutdown()
      islandScope.cancel()
      bridgeScope.cancel()
      responderScope.cancel()
    }
  }

  @Test
  fun trustedBridgeQueueIdMatchesIosShortLinkFallback() {
    val shortLink = "https://relay.example/c#" + "A".repeat(43)
    val shortHeader = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(shortLink))
    assertNull(shortHeader.queueID)
    assertEquals(shortLink, PopopxReverseMeshRuntime.trustedBridgeQueueId(shortHeader))

    val fullLink = "https://relay.example/contact#/?smp=smp%3A%2F%2Fpeer-b%40relay.example%2Fqueue-target"
    val fullHeader = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(fullLink))
    assertEquals("queue-target", fullHeader.queueID)
    assertEquals("queue-target", PopopxReverseMeshRuntime.trustedBridgeQueueId(fullHeader))
    assertEquals(
      "queue-from-relay",
      PopopxReverseMeshRuntime.trustedBridgeQueueId(
        PopopxMeshSMPDeliveryHeader("smp://relay.example/queue-from-relay", "bridge"),
      ),
    )
    assertNull(
      PopopxReverseMeshRuntime.trustedBridgeQueueId(
        PopopxMeshSMPDeliveryHeader("smp://relay.example", "bridge"),
      ),
    )
  }

  @Test
  fun islandTickRegistersTrustedBridgeWithShortLinkHeaderQueueId() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    val shortLink = "https://relay.example/c#" + "A".repeat(43)
    val islandHeader = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(shortLink))
    assertNull(islandHeader.queueID)
    assertEquals("smp://relay.example", islandHeader.relayAddress)

    val bridgeSeedHex = "c4".repeat(32)
    val islandSeedHex = "d5".repeat(32)
    val bridgeIdentity = assertNotNull(PopopxMeshIdentity.of(hexDecode(bridgeSeedHex)))
    val islandIdentity = assertNotNull(PopopxMeshIdentity.of(hexDecode(islandSeedHex)))
    val bridgeHex = bridgeIdentity.meshPublicKeyHex
    val islandHex = islandIdentity.meshPublicKeyHex
    val beaconId = "beacon-short-link-reg"
    val wireBridge = DuplexMeshWire(mtu = 4096)
    val wireIsland = DuplexMeshWire(mtu = 4096)
    wireBridge.peer = wireIsland
    wireIsland.peer = wireBridge
    val bridgeEngine = newEngine(fixedSecrets(bridgeSeedHex), wireBridge, { now })
    val islandEngine = newEngine(fixedSecrets(islandSeedHex), wireIsland, { now })
    val islandScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val islandAdvanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties()))
    assertTrue(islandAdvanced.setIsTrustedReverseBridge(bridgeHex, true))
    val bridgeAdvanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties()))
    assertTrue(bridgeAdvanced.setAllowReverseBridgeForPeer(islandHex, true))
    val bridgeRegistry = PopopxReverseBridgeRegistry(
      allowPeer = { bridgeAdvanced.allowReverseBridgeForPeer(it) },
      nowMillis = { now },
    )
    val islandBeacons = PopopxReverseIslandBeacons(
      nowMillis = { now },
      beaconIdGenerator = { beaconId },
      nonceGenerator = { ByteArray(16) { 0x5A } },
      ttlSec = 1_800,
    )
    val islandRuntime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = islandBeacons,
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = islandAdvanced,
      nowMillis = { now },
      networkOnline = { false },
      trustedBridgeHeader = { meshHex -> if (meshHex == bridgeHex) islandHeader else null },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { islandEngine },
      scope = islandScope,
    )
    val bridgeRuntime = PopopxReverseMeshRuntime(
      registry = bridgeRegistry,
      advanced = bridgeAdvanced,
      nowMillis = { now },
      networkOnline = { true },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { bridgeEngine },
      scope = bridgeScope,
    )

    try {
      bridgeRuntime.attach(bridgeEngine)
      islandRuntime.attach(islandEngine)
      bridgeEngine.start("Bridge")
      islandEngine.start("Island")
      bridgeEngine.beginHandshake(islandEngine.localMeshPublicKeyHex)
      withTimeout(5_000) {
        while (
          bridgeEngine.meshPublicKeyHexForFingerprint(islandEngine.localMeshFingerprintHex) == null ||
          islandEngine.meshPublicKeyHexForFingerprint(bridgeEngine.localMeshFingerprintHex) == null
        ) {
          delay(10)
        }
      }
      assertEquals(1, islandRuntime.tickIsland())
      withTimeout(5_000) {
        while (bridgeRegistry.activeBeacon(beaconId) == null) delay(10)
      }
      val beacon = assertNotNull(islandRuntime.outboundReplyBeacon(now))
      assertEquals(beaconId, beacon.beaconId)
      assertEquals("smp://relay.example", beacon.relayAddress)
      assertEquals(shortLink, beacon.queueId)
      assertTrue(islandRuntime.hasActiveReverseBridge(now))
      assertNotNull(bridgeRegistry.activeBeacon(beaconId))
    } finally {
      runCatching { bridgeEngine.stop() }
      runCatching { islandEngine.stop() }
      bridgeEngine.shutdown()
      islandEngine.shutdown()
      islandScope.cancel()
      bridgeScope.cancel()
    }
  }

  @Test
  fun responderMatchesShortLinkBeaconQueueAndSendsReverseCarrier() = runBlocking {
    val vector = loadVector()
    val now = 1_800_000_000_000L
    val shortLink = "https://relay.example/c#" + "A".repeat(43)
    val relayAddress = assertNotNull(PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(shortLink))
    val beacon = replyBeacon(
      beaconId = "beacon-short-link-1",
      islandPub = hexDecode(vector.getValue("island_pub_hex")),
      expiresAt = now + 10_000L,
      relayAddress = relayAddress,
      queueId = shortLink,
    )
    val responderEngine = newEngine(
      fixedSecrets(vector.getValue("sender_priv_hex")),
      DuplexMeshWire(mtu = 1024),
      { now },
    )
    val responderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val sent = CopyOnWriteArrayList<Pair<Long, String>>()
    val deleted = CopyOnWriteArrayList<Pair<Long, List<Long>>>()
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      contacts = { listOf(PopopxMeshBridgeContact(77L, shortLink)) },
      sendSmpText = { contactId, text ->
        sent += contactId to text
        listOf(501L)
      },
      deleteInternal = { contactId, itemIds ->
        deleted += contactId to itemIds
        true
      },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { responderEngine },
      scope = responderScope,
    )

    try {
      assertTrue(runtime.observeReplyBeacon(77L, beacon, now))
      assertTrue(runtime.sendReverseReply(responderEngine, 77L, "reverse-reply-short-1", "short reply"))
      val sentPair = assertNotNull(sent.singleOrNull())
      assertEquals(77L, sentPair.first)
      assertTrue(sentPair.second.startsWith(PopopxReverseMeshBridgeWire.CARRIER_PREFIX))
      val carrier = assertNotNull(PopopxReverseMeshBridgeCodec.decodeCarrier(sentPair.second))
      assertEquals("reverse-reply-short-1", carrier.messageId)
      assertEquals(beacon.beaconId, carrier.beaconId)
      assertEquals(77L to listOf(501L), deleted.single())
    } finally {
      responderEngine.shutdown()
      responderScope.cancel()
    }
  }

  @Test
  fun reverseCarrierSurvivesPrimaryContactNotReadyWhenReplyBeaconActive() = runBlocking {
    val vector = loadVector()
    val now = 1_800_000_000_000L
    val shortLink = "https://relay.example/c#" + "A".repeat(43)
    val relayAddress = assertNotNull(PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(shortLink))
    val beacon = replyBeacon(
      beaconId = "beacon-notready-1",
      islandPub = hexDecode(vector.getValue("island_pub_hex")),
      expiresAt = now + 10_000L,
      relayAddress = relayAddress,
      queueId = shortLink,
    )
    val responderEngine = newEngine(
      fixedSecrets(vector.getValue("sender_priv_hex")),
      DuplexMeshWire(mtu = 1024),
      { now },
    )
    val responderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val attempts = CopyOnWriteArrayList<Pair<Long, String>>()
    val deleted = CopyOnWriteArrayList<Pair<Long, List<Long>>>()
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      contacts = {
        listOf(
          PopopxMeshBridgeContact(12L, shortLink),
          PopopxMeshBridgeContact(77L, shortLink),
        )
      },
      sendSmpText = { contactId, text ->
        attempts += contactId to text
        // Chat 12 is the reply chat whose primary send just returned contactNotReady.
        if (contactId == 12L) emptyList() else listOf(501L)
      },
      deleteInternal = { contactId, itemIds ->
        deleted += contactId to itemIds
        true
      },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { responderEngine },
      scope = responderScope,
    )

    try {
      assertTrue(runtime.observeReplyBeacon(12L, beacon, now))
      assertTrue(runtime.hasActiveReplyBeacon(12L, now))
      assertFalse(runtime.hasActiveReplyBeacon(77L, now))
      assertTrue(runtime.deliverReverseReply(12L, "reverse-reply-notready-1", "fallback reply"))
      assertEquals(listOf(12L, 77L), attempts.map { it.first }, "reply chat first, then matching candidates")
      val sentPair = attempts.last()
      assertEquals(77L, sentPair.first)
      assertTrue(sentPair.second.startsWith(PopopxReverseMeshBridgeWire.CARRIER_PREFIX))
      val carrier = assertNotNull(PopopxReverseMeshBridgeCodec.decodeCarrier(sentPair.second))
      assertEquals("reverse-reply-notready-1", carrier.messageId)
      assertEquals(beacon.beaconId, carrier.beaconId)
      assertEquals(1, runtime.pendingResponderCount())
      assertEquals(77L to listOf(501L), deleted.single())
      assertFalse(runtime.hasActiveReplyBeacon(12L, now + 10_000L), "expired beacon must not count as active")
    } finally {
      responderEngine.shutdown()
      responderScope.cancel()
    }
  }

  @Test
  fun reverseCarrierPrefersReplyChatContactOverOtherBeaconMatches() = runBlocking {
    val vector = loadVector()
    val now = 1_800_000_000_000L
    val shortLink = "https://relay.example/c#" + "B".repeat(43)
    val relayAddress = assertNotNull(PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(shortLink))
    val beacon = replyBeacon(
      beaconId = "beacon-prefer-1",
      islandPub = hexDecode(vector.getValue("island_pub_hex")),
      expiresAt = now + 10_000L,
      relayAddress = relayAddress,
      queueId = shortLink,
    )
    val responderEngine = newEngine(
      fixedSecrets(vector.getValue("sender_priv_hex")),
      DuplexMeshWire(mtu = 1024),
      { now },
    )
    val responderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val sent = CopyOnWriteArrayList<Pair<Long, String>>()
    val deleted = CopyOnWriteArrayList<Pair<Long, List<Long>>>()
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      contacts = {
        listOf(
          PopopxMeshBridgeContact(12L, shortLink),
          PopopxMeshBridgeContact(77L, shortLink),
        )
      },
      sendSmpText = { contactId, text ->
        sent += contactId to text
        listOf(601L)
      },
      deleteInternal = { contactId, itemIds ->
        deleted += contactId to itemIds
        true
      },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { responderEngine },
      scope = responderScope,
    )

    try {
      assertTrue(runtime.observeReplyBeacon(12L, beacon, now))
      assertTrue(runtime.deliverReverseReply(12L, "reverse-reply-prefer-1", "reply to chat 12"))
      assertEquals(12L, sent.single().first, "the reply chat contact wins over other link matches")
      assertTrue(sent.single().second.startsWith(PopopxReverseMeshBridgeWire.CARRIER_PREFIX))
      assertEquals(12L to listOf(601L), deleted.single())
      assertFalse(runtime.deliverReverseReply(99L, "reverse-reply-no-beacon-1", "no beacon here"))
    } finally {
      responderEngine.shutdown()
      responderScope.cancel()
    }
  }

  @Test
  fun reverseCarrierReachesLinklessDirectChatThatCachedTheBeacon() = runBlocking {
    val vector = loadVector()
    val now = 1_800_000_000_000L
    val shortLink = "https://relay.example/c#" + "C".repeat(43)
    val relayAddress = assertNotNull(PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(shortLink))
    val beacon = replyBeacon(
      beaconId = "beacon-linkless-1",
      islandPub = hexDecode(vector.getValue("island_pub_hex")),
      expiresAt = now + 10_000L,
      relayAddress = relayAddress,
      queueId = shortLink,
    )
    val responderEngine = newEngine(
      fixedSecrets(vector.getValue("sender_priv_hex")),
      DuplexMeshWire(mtu = 1024),
      { now },
    )
    val responderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val sent = CopyOnWriteArrayList<Pair<Long, String>>()
    val deleted = CopyOnWriteArrayList<Pair<Long, List<Long>>>()
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      // Link-bearing contacts only: chat 12 is a live direct chat without a contactLink, so it is
      // absent from productionContacts() exactly like the revA15 linkless reply chat.
      contacts = { listOf(PopopxMeshBridgeContact(13L, shortLink)) },
      directContactIds = { setOf(12L) },
      sendSmpText = { contactId, text ->
        sent += contactId to text
        if (contactId == 12L) listOf(701L) else emptyList()
      },
      deleteInternal = { contactId, itemIds ->
        deleted += contactId to itemIds
        true
      },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { responderEngine },
      scope = responderScope,
    )

    try {
      assertTrue(runtime.observeReplyBeacon(12L, beacon, now))
      assertTrue(runtime.hasActiveReplyBeacon(12L, now))
      assertTrue(runtime.deliverReverseReply(12L, "reverse-reply-linkless-1", "linkless reply"))
      val sentPair = assertNotNull(sent.singleOrNull())
      assertEquals(12L, sentPair.first, "the linkless reply chat must not be dropped as a candidate")
      assertTrue(sentPair.second.startsWith(PopopxReverseMeshBridgeWire.CARRIER_PREFIX))
      val carrier = assertNotNull(PopopxReverseMeshBridgeCodec.decodeCarrier(sentPair.second))
      assertEquals("reverse-reply-linkless-1", carrier.messageId)
      assertEquals(beacon.beaconId, carrier.beaconId)
      assertEquals(1, runtime.pendingResponderCount())
      assertEquals(12L to listOf(701L), deleted.single())
    } finally {
      responderEngine.shutdown()
      responderScope.cancel()
    }
  }

  @Test
  fun reverseCarrierTriesBeaconCachedLinklessContactsBeforeLinkMatches() = runBlocking {
    val vector = loadVector()
    val now = 1_800_000_000_000L
    val shortLink = "https://relay.example/c#" + "D".repeat(43)
    val relayAddress = assertNotNull(PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(shortLink))
    val beacon = replyBeacon(
      beaconId = "beacon-linkless-2",
      islandPub = hexDecode(vector.getValue("island_pub_hex")),
      expiresAt = now + 10_000L,
      relayAddress = relayAddress,
      queueId = shortLink,
    )
    val responderEngine = newEngine(
      fixedSecrets(vector.getValue("sender_priv_hex")),
      DuplexMeshWire(mtu = 1024),
      { now },
    )
    val responderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val attempts = CopyOnWriteArrayList<Pair<Long, String>>()
    val deleted = CopyOnWriteArrayList<Pair<Long, List<Long>>>()
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      contacts = { listOf(PopopxMeshBridgeContact(13L, shortLink)) },
      directContactIds = { setOf(12L) },
      sendSmpText = { contactId, text ->
        attempts += contactId to text
        if (contactId == 15L) listOf(801L) else emptyList()
      },
      deleteInternal = { contactId, itemIds ->
        deleted += contactId to itemIds
        true
      },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { responderEngine },
      scope = responderScope,
    )

    try {
      assertTrue(runtime.observeReplyBeacon(12L, beacon, now))
      assertTrue(runtime.observeReplyBeacon(15L, beacon, now))
      assertTrue(runtime.deliverReverseReply(12L, "reverse-reply-linkless-2", "reply via cached contact"))
      assertEquals(listOf(12L, 15L), attempts.map { it.first }, "beacon-cached contacts outrank link matches")
      assertTrue(attempts.last().second.startsWith(PopopxReverseMeshBridgeWire.CARRIER_PREFIX))
      val carrier = assertNotNull(PopopxReverseMeshBridgeCodec.decodeCarrier(attempts.last().second))
      assertEquals("reverse-reply-linkless-2", carrier.messageId)
      assertEquals(15L to listOf(801L), deleted.single())
    } finally {
      responderEngine.shutdown()
      responderScope.cancel()
    }
  }

  @Test
  fun offlineIslandOutOfRangeSendsBridgeEnvelopeWithReplyBeaconThroughNeighbour() = runBlocking {
    val vector = loadVector()
    val islandPrivHex = vector.getValue("island_priv_hex")
    val responderPrivHex = vector.getValue("sender_priv_hex")
    val islandIdentity = assertNotNull(PopopxMeshIdentity.of(hexDecode(islandPrivHex)))
    val responderIdentity = assertNotNull(PopopxMeshIdentity.of(hexDecode(responderPrivHex)))
    val bridgeSeedHex = "c2".repeat(32)
    val bridgeIdentity = assertNotNull(PopopxMeshIdentity.of(hexDecode(bridgeSeedHex)))
    val islandHex = islandIdentity.meshPublicKeyHex
    val bridgeHex = bridgeIdentity.meshPublicKeyHex
    val beaconId = "beacon-uplink-0001"
    val relayAddress = "smp://relay.popopx.test"
    val queueId = "queue-uplink"
    val responderFingerprint = responderIdentity.meshFingerprintHex
    var now = 1_799_999_500_000L

    val wireBridge = DuplexMeshWire(mtu = 4096)
    val wireIsland = DuplexMeshWire(mtu = 4096)
    wireBridge.peer = wireIsland
    wireIsland.peer = wireBridge
    val deliverer = RecordingBridgeDeliverer()
    val bridgeService = PopopxMeshBridgeService(
      enabledProvider = { true },
      onlineProvider = { true },
      deliverer = deliverer,
    )
    val bridgeEngine = newEngine(fixedSecrets(bridgeSeedHex), wireBridge, { now }, bridgeService)
    val islandSecrets = fixedSecrets(islandPrivHex)
    // The remote target is bound in the identity map but never sighted on a BLE link.
    assertNotNull(
      PopopxMeshBindingStore(islandSecrets).bind(
        responderIdentity.meshPublicKeyHex,
        "Remote",
        now,
        contactId = 77L,
      )
    )
    val islandEngine = newEngine(islandSecrets, wireIsland, { now }, bridgeService)
    val responderEngine = newEngine(
      fixedSecrets(responderPrivHex),
      DuplexMeshWire(mtu = 1024),
      { now },
    )
    assertFalse(islandEngine.hasMeshNeighbour(), "no neighbour before any link exists")

    val islandScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val islandAdvanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties()))
    assertTrue(islandAdvanced.setIsTrustedReverseBridge(bridgeHex, true))
    var islandNonceCounter = 0
    val islandBeacons = PopopxReverseIslandBeacons(
      nowMillis = { now },
      beaconIdGenerator = { beaconId },
      nonceGenerator = {
        islandNonceCounter += 1
        ByteArray(16) { index -> if (index == 0) islandNonceCounter.toByte() else 0x44 }
      },
      ttlSec = 1_800,
    )
    val islandHeader = PopopxMeshSMPDeliveryHeader(relayAddress, "peer-island", queueId)
    val islandRuntime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = islandBeacons,
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = islandAdvanced,
      nowMillis = { now },
      networkOnline = { false },
      trustedBridgeHeader = { meshHex -> if (meshHex == bridgeHex) islandHeader else null },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { islandEngine },
      scope = islandScope,
    )

    try {
      islandRuntime.attach(islandEngine)
      bridgeEngine.start("Bridge")
      islandEngine.start("Island")
      bridgeEngine.beginHandshake(islandEngine.localMeshPublicKeyHex)
      withTimeout(5_000) {
        while (islandEngine.meshPublicKeyHexForFingerprint(bridgeEngine.localMeshFingerprintHex) == null) delay(10)
      }
      assertTrue(islandEngine.hasMeshNeighbour(), "the trusted bridge peer is a live BLE neighbour")
      assertFalse(islandEngine.isFingerprintInRange(responderFingerprint), "target is out of direct BLE range")
      assertEquals(
        responderIdentity.meshPublicKeyHex,
        islandEngine.meshPublicKeyHexForFingerprint(responderFingerprint),
        "a bound target stays resolvable while out of range",
      )

      assertEquals(1, islandRuntime.tickIsland())
      assertTrue(islandRuntime.hasActiveReverseBridge(now))
      val currentBeacon = assertNotNull(islandRuntime.outboundReplyBeacon(now))
      assertEquals(beaconId, currentBeacon.beaconId)
      val activeMeshRoute = islandEngine.isFingerprintInRange(responderFingerprint)
      val hasNeighbour = islandEngine.hasMeshNeighbour()
      assertTrue(
        PopopxDualPathPolicy.offlineBridgeUplink(
          smpOnline = false,
          localMeshOnly = false,
          meshBound = true,
          activeMeshRoute = activeMeshRoute,
          hasActiveReverseBridge = islandRuntime.hasActiveReverseBridge(now),
          hasMeshNeighbour = hasNeighbour,
          allowAnonymousBridge = true,
        ),
        "an out-of-range island keeps the envelope on the mesh through its neighbour",
      )
      assertFalse(
        PopopxDualPathPolicy.offlineBridgeUplink(
          smpOnline = false,
          localMeshOnly = false,
          meshBound = true,
          activeMeshRoute = activeMeshRoute,
          hasActiveReverseBridge = islandRuntime.hasActiveReverseBridge(now),
          hasMeshNeighbour = hasNeighbour,
          allowAnonymousBridge = false,
        ),
        "anonymous bridge switch off keeps the out-of-range send parked",
      )

      val contactLink = "https://relay.example/contact#/?smp=smp%3A%2F%2Fpeer-b%40relay.example%2Fqueue"
      val binding = assertNotNull(
        PopopxMeshContactLinkStore(FakeMeshSecrets()).bind(
          77L,
          responderFingerprint,
          contactLink,
          nowMillis = 100L,
        )
      )
      val messageId = vector.getValue("message_id")
      withTimeout(5_000) {
        PopopxDirectMeshChat.sendOverMesh(
          engine = islandEngine,
          link = binding,
          text = vector.getValue("text"),
          messageId = messageId,
          timestampMillis = now,
          allowAnonymousBridge = true,
          replyBeacon = islandRuntime.outboundReplyBeacon(now),
        )
      }
      withTimeout(5_000) {
        while (deliverer.delivered.none { it.messageId == messageId }) delay(10)
      }
      val carried = deliverer.delivered.first { it.messageId == messageId }
      assertTrue(carried.smpHeader.isValid)
      assertNotNull(carried.smpHeader.queueID)
      val bridgePlaintext = assertNotNull(responderEngine.openBridgeCiphertext(carried.ciphertext, carried.messageId))
      val decodedPayload = assertNotNull(PopopxReverseMeshBridgeCodec.decodeBridgePayload(bridgePlaintext))
      assertEquals(vector.getValue("text"), decodedPayload.text)
      assertEquals(currentBeacon, decodedPayload.replyBeacon)

      // Beacon expiry ends the reply-beacon uplink, but the BLE neighbour still carries the envelope.
      assertFalse(islandRuntime.hasActiveReverseBridge(now + 1_800_000L))
      assertNull(islandRuntime.outboundReplyBeacon(now))
      assertTrue(islandEngine.hasMeshNeighbour())
      assertTrue(
        PopopxDualPathPolicy.offlineBridgeUplink(
          smpOnline = false,
          localMeshOnly = false,
          meshBound = true,
          activeMeshRoute = activeMeshRoute,
          hasActiveReverseBridge = islandRuntime.hasActiveReverseBridge(now),
          hasMeshNeighbour = hasNeighbour,
          allowAnonymousBridge = true,
        ),
        "a neighbour alone keeps the out-of-range uplink",
      )
      val neighbourOnlyId = "offline-uplink-neighbour-only-1"
      withTimeout(5_000) {
        PopopxDirectMeshChat.sendOverMesh(
          engine = islandEngine,
          link = binding,
          text = "neighbour-only text",
          messageId = neighbourOnlyId,
          timestampMillis = now,
          allowAnonymousBridge = true,
          replyBeacon = islandRuntime.outboundReplyBeacon(now),
        )
      }
      withTimeout(5_000) {
        while (deliverer.delivered.none { it.messageId == neighbourOnlyId }) delay(10)
      }
      val neighbourCarried = deliverer.delivered.first { it.messageId == neighbourOnlyId }
      val neighbourPlaintext = assertNotNull(
        responderEngine.openBridgeCiphertext(neighbourCarried.ciphertext, neighbourCarried.messageId)
      )
      assertEquals("neighbour-only text", neighbourPlaintext)
      val neighbourPayload = assertNotNull(PopopxReverseMeshBridgeCodec.decodeBridgePayload(neighbourPlaintext))
      assertEquals("neighbour-only text", neighbourPayload.text)
      assertNull(neighbourPayload.replyBeacon)
    } finally {
      runCatching { bridgeEngine.stop() }
      runCatching { islandEngine.stop() }
      bridgeEngine.shutdown()
      islandEngine.shutdown()
      responderEngine.shutdown()
      islandScope.cancel()
    }
  }

  @Test
  fun bridgeCarrierRoutesToOriginalSenderChatAndReplyHitsBoundBeacon() = runBlocking {
    val now = 1_800_000_000_000L
    val relayLink = "https://relay.example/c#" + "E".repeat(43)
    val relayAddress = assertNotNull(PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(relayLink))
    val responderEngine = newEngine(fixedSecrets("a1".repeat(32)), DuplexMeshWire(mtu = 1024), { now })
    val peerAEngine = newEngine(fixedSecrets("b2".repeat(32)), DuplexMeshWire(mtu = 1024), { now })
    val peerAHex = peerAEngine.localMeshPublicKeyHex
    val peerAPub = peerAEngine.reverseIslandPublicKey()
    val beacon = replyBeacon(
      beaconId = "beacon-peer-a-1",
      islandPub = peerAPub,
      expiresAt = now + 10_000L,
      relayAddress = relayAddress,
      queueId = relayLink,
    )
    val messageId = "bridge-attrib-1"
    val body = "hello from peer A"
    val plaintext = assertNotNull(
      PopopxReverseMeshBridgeCodec.encodeBridgePayload(
        PopopxReverseBridgePayload(
          text = body,
          replyBeacon = beacon,
          senderMeshPubKey = peerAHex,
          islandMeshPubKey = peerAHex,
        )
      )
    )
    val ciphertext = assertNotNull(
      peerAEngine.bridgeCiphertext(messageId, plaintext, responderEngine.localMeshPublicKeyHex)
    )
    val opened = assertNotNull(responderEngine.openBridgeEnvelope(ciphertext, messageId))
    assertContentEquals(peerAPub, opened.senderPublicKey)
    val payload = assertNotNull(PopopxReverseMeshBridgeCodec.decodeBridgePayload(opened.text))
    assertEquals(body, payload.text)
    assertEquals(peerAHex, payload.senderMeshPubKey)
    assertEquals(peerAHex, payload.islandMeshPubKey)
    assertEquals(beacon, payload.replyBeacon)

    val responderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val delivered = CopyOnWriteArrayList<Pair<Long, ChatItem>>()
    val attempts = CopyOnWriteArrayList<Pair<Long, String>>()
    val deleted = CopyOnWriteArrayList<Pair<Long, List<Long>>>()
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      contacts = { listOf(PopopxMeshBridgeContact(9L, relayLink)) },
      directContactIds = { setOf(9L, 21L) },
      resolveBridgeSender = { hex -> if (hex == peerAHex) 21L else null },
      deliverInbound = { contactId, item ->
        delivered += contactId to item
        true
      },
      sendSmpText = { contactId, carrierText ->
        attempts += contactId to carrierText
        if (contactId == 9L) listOf(901L) else emptyList()
      },
      deleteInternal = { contactId, itemIds ->
        deleted += contactId to itemIds
        true
      },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { responderEngine },
      scope = responderScope,
    )
    try {
      val outcome = assertNotNull(
        runtime.receiveBridgeMessage(
          relayContactId = 9L,
          messageId = messageId,
          opened = opened,
          payload = payload,
          remoteHostId = 1L,
          now = now,
        )
      )
      assertTrue(outcome.delivered)
      assertFalse(outcome.duplicate)
      assertEquals(21L, outcome.targetContactId)
      assertEquals(9L, outcome.relayContactId)
      assertEquals(peerAHex, outcome.senderMeshPubKeyHex)
      assertFalse(outcome.standalone)
      val routed = assertNotNull(delivered.singleOrNull())
      assertEquals(21L, routed.first, "message lands in peer A chat, not relay contact 9")
      assertEquals(body, routed.second.meta.itemText)
      assertEquals(messageId, routed.second.meta.msgUuid)
      assertEquals(beacon, payload.replyBeacon)
      assertEquals(beacon.beaconId, runtime.responderBeacons.active(21L, now)?.beaconId)
      assertTrue(runtime.hasActiveReplyBeacon(21L, now))
      assertFalse(runtime.hasActiveReplyBeacon(9L, now), "relay contact must not receive the reply beacon")

      val replyId = "reverse-reply-peer-a-1"
      assertTrue(runtime.deliverReverseReply(21L, replyId, "reply in peer A chat"))
      val sentPair = assertNotNull(attempts.singleOrNull())
      assertEquals(9L, sentPair.first, "reply from peer A chat returns through the relay contact")
      assertTrue(sentPair.second.startsWith(PopopxReverseMeshBridgeWire.CARRIER_PREFIX))
      val carrier = assertNotNull(PopopxReverseMeshBridgeCodec.decodeCarrier(sentPair.second))
      assertEquals(replyId, carrier.messageId)
      assertEquals(beacon.beaconId, carrier.beaconId)
      assertEquals(1, runtime.pendingResponderCount())
      assertEquals(9L to listOf(901L), deleted.single())

      val ackText = assertNotNull(
        PopopxReverseMeshBridgeCodec.encodeAck(
          PopopxReverseAck(beaconId = beacon.beaconId, messageId = replyId, delivered = true)
        )
      )
      assertTrue(runtime.handleInboundSmpAck(9L, ackText))
      assertTrue(runtime.isAckDelivered(replyId))
    } finally {
      peerAEngine.shutdown()
      responderEngine.shutdown()
      responderScope.cancel()
    }
  }

  @Test
  fun reverseAckOnRelayChannelUpdatesTargetFriendChatToDelivered() = runBlocking {
    val vector = loadVector()
    val now = 1_800_000_000_000L
    val targetContactId = 10L
    val relayContactId = 12L
    val replyId = "reverse-reply-delivered-10"
    val beacon = replyBeacon(
      beaconId = "beacon-delivered-10",
      islandPub = hexDecode(vector.getValue("island_pub_hex")),
      expiresAt = now + 10_000L,
    )
    val responderEngine = newEngine(
      fixedSecrets(vector.getValue("sender_priv_hex")),
      DuplexMeshWire(mtu = 1024),
      { now },
    )
    val responderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val targetContact = Contact.sampleData.copy(
      contactId = targetContactId,
      localDisplayName = "peer10",
      profile = LocalProfile.sampleData.copy(
        profileId = targetContactId,
        displayName = "peer10",
        fullName = "peer10",
      ),
    )
    val targetChat = Chat(
      remoteHostId = null,
      chatInfo = ChatInfo.Direct(targetContact),
      chatItems = emptyList(),
    )
    val replyItem = PopopxDirectMeshChat.sentItem(
      text = "reply from ELE",
      messageId = "local-reply-uuid-10",
      itemId = 7010L,
      timestampMillis = now,
      status = CIStatus.SndSent(SndCIStatusProgress.Complete),
    ).let { it.copy(meta = it.meta.copy(itemSharedMsgId = replyId)) }
    val previousChatId = chatModel.chatId.value
    val previousChats = chatModel.chatsContext.chats.value.toList()
    val previousItems = chatModel.chatsContext.chatItems.value.toList()
    val uiRefreshEvents = CopyOnWriteArrayList<Pair<Long, String>>()
    val carrierSent = CopyOnWriteArrayList<Pair<String, String>>()
    val deleted = CopyOnWriteArrayList<Pair<Long, List<Long>>>()
    try {
      withContext(Dispatchers.Main) {
        chatModel.chatsContext.chats.value.clear()
        chatModel.chatsContext.chats.value.add(targetChat.copy(chatItems = listOf(replyItem)))
        chatModel.chatsContext.chatItems.value.clear()
        chatModel.chatsContext.chatItems.value.add(replyItem)
        chatModel.chatId.value = targetChat.chatInfo.id
      }
      PopopxBridgeIncomingChats.recordItem(targetContactId, replyItem)
      val runtime = PopopxReverseMeshRuntime(
        registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
        islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
        responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
        advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
        nowMillis = { now },
        networkOnline = { true },
        contacts = {
          listOf(PopopxMeshBridgeContact(relayContactId, "https://relay.example/c#" + "D".repeat(43)))
        },
        directContactIds = { setOf(targetContactId, relayContactId) },
        sendReverseCarrier = { beaconArg, carrierText ->
          carrierSent += beaconArg.beaconId to carrierText
          PopopxReverseSmpSendResult(relayContactId, listOf(7001L))
        },
        deleteInternal = { contactId, itemIds ->
          deleted += contactId to itemIds
          true
        },
        dedup = PopopxSharedMessageDeduplicator.inMemory(),
        engineProvider = { responderEngine },
        scope = responderScope,
        onAckDelivered = { target, message ->
          val updated = PopopxMeshBridgeProductionDelivery.applyReverseAckDelivered(target, message)
          if (updated) uiRefreshEvents += target to message
          updated
        },
      )
      assertTrue(runtime.observeReplyBeacon(targetContactId, beacon, now))
      assertTrue(runtime.deliverReverseReply(targetContactId, replyId, "reply from ELE"))
      val carried = assertNotNull(carrierSent.singleOrNull())
      assertEquals(beacon.beaconId, carried.first)
      assertTrue(carried.second.startsWith(PopopxReverseMeshBridgeWire.CARRIER_PREFIX))
      assertEquals(1, runtime.pendingResponderCount())
      assertEquals(relayContactId to listOf(7001L), deleted.single())

      val ackText = assertNotNull(
        PopopxReverseMeshBridgeCodec.encodeAck(
          PopopxReverseAck(beaconId = beacon.beaconId, messageId = replyId, delivered = true)
        )
      )
      assertFalse(runtime.handleInboundSmpAck(999L, ackText))
      assertTrue(runtime.handleInboundSmpAck(relayContactId, ackText))
      assertTrue(runtime.isAckDelivered(replyId))
      assertTrue(replyId in runtime.delivered.value)
      assertEquals(0, runtime.pendingResponderCount())
      assertEquals(listOf(targetContactId to replyId), uiRefreshEvents)

      val activeItem = assertNotNull(
        chatModel.chatsContext.chatItems.value.firstOrNull { it.id == replyItem.id }
      )
      val activeStatus = assertIs<CIStatus.SndRcvd>(activeItem.meta.itemStatus)
      assertEquals(MsgReceiptStatus.Ok, activeStatus.msgRcptStatus)
      assertEquals(SndCIStatusProgress.Complete, activeStatus.sndProgress)
      val previewItem = assertNotNull(
        chatModel.chatsContext.chats.value
          .firstOrNull { it.chatInfo.id == targetChat.chatInfo.id }
          ?.chatItems
          ?.firstOrNull { it.id == replyItem.id }
      )
      assertIs<CIStatus.SndRcvd>(previewItem.meta.itemStatus)
      val memoryItem = assertNotNull(
        PopopxBridgeIncomingChats.items(targetContactId).firstOrNull { it.id == replyItem.id }
      )
      assertIs<CIStatus.SndRcvd>(memoryItem.meta.itemStatus)
      assertFalse(runtime.handleInboundSmpAck(relayContactId, ackText))
      assertEquals(1, uiRefreshEvents.size)
    } finally {
      withContext(Dispatchers.Main) {
        chatModel.chatsContext.chats.value.clear()
        chatModel.chatsContext.chats.value.addAll(previousChats)
        chatModel.chatsContext.chatItems.value.clear()
        chatModel.chatsContext.chatItems.value.addAll(previousItems)
        chatModel.chatId.value = previousChatId
      }
      responderEngine.shutdown()
      responderScope.cancel()
    }
  }

  @Test
  fun offlineSendStatusFlowPersistsAcrossReloadAndSkipsSmpResend() = runBlocking {
    val now = 1_800_000_000_000L
    val contactId = 10L
    val messageId = "offline-lifecycle-10"
    val tempDir = Files.createTempDirectory("popopx-offline-lifecycle").toFile()
    val ledgerFile = File(tempDir, PopopxOfflineQueue.FILE_NAME)
    val previousChatId = chatModel.chatId.value
    val previousChats = chatModel.chatsContext.chats.value.toList()
    val previousItems = chatModel.chatsContext.chatItems.value.toList()
    val peer = PopopxMeshIdentity.generate()
    val linkStore = PopopxMeshContactLinkStore(FakeMeshSecrets())
    assertNotNull(linkStore.bind(contactId, peer.meshFingerprintHex, "smp://peer@relay.example/q", nowMillis = now))
    val delivered = CopyOnWriteArrayList<Pair<Long, ChatItem>>()
    val store = PopopxOfflineQueue(fileURL = ledgerFile)
    val ingress = PopopxDirectMeshIngress(
      hub = PopopxMeshEventHub(),
      links = { linkStore },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      deliver = { contact, item ->
        delivered += contact to item
        true
      },
      offlineQueue = store,
    )
    PopopxDirectMeshBridgeAck.clear()
    try {
      val contact = Contact.sampleData.copy(
        contactId = contactId,
        localDisplayName = "peer10",
        profile = LocalProfile.sampleData.copy(
          profileId = contactId,
          displayName = "peer10",
          fullName = "peer10",
        ),
      )
      val baseChat = Chat(
        remoteHostId = null,
        chatInfo = ChatInfo.Direct(contact),
        chatItems = emptyList(),
      )
      withContext(Dispatchers.Main) {
        chatModel.chatsContext.chats.value.clear()
        chatModel.chatsContext.chats.value.add(baseChat)
        chatModel.chatsContext.chatItems.value.clear()
        chatModel.chatId.value = baseChat.chatInfo.id
      }
      suspend fun activeStatus(): CIStatus? = withContext(Dispatchers.Main) {
        chatModel.chatsContext.chatItems.value.firstOrNull { it.id == PopopxOfflineQueue.localItemIdFor(messageId) }
          ?.meta
          ?.itemStatus
      }

      val queued = PopopxOfflineMessaging.presentQueued(
        chat = baseChat,
        chatInfo = baseChat.chatInfo,
        text = "offline hello",
        messageId = messageId,
        localItemId = PopopxOfflineQueue.localItemIdFor(messageId),
        timestampMillis = now,
        pendingSmp = true,
        store = store,
      )
      assertEquals(PopopxOfflineQueue.localItemIdFor(messageId), queued.id)
      val queuedStatus = assertIs<CIStatus.SndQueued>(queued.meta.itemStatus)
      assertEquals(
        MR.images.ic_schedule,
        queuedStatus.statusIcon(Color.Black, Color.Gray, Color.LightGray)?.first,
      )
      assertIs<CIStatus.SndQueued>(activeStatus())
      val storedQueued = assertNotNull(PopopxOfflineQueue(fileURL = ledgerFile).entry(messageId))
      assertEquals(contactId, storedQueued.contactId)
      assertEquals(PopopxOfflinePhase.QUEUED, storedQueued.phase)
      assertFalse(storedQueued.bleDelivered)
      assertTrue(storedQueued.pendingSmp)

      assertFalse(ingress.ingest(PopopxMeshEvent.BridgedAck(PopopxMeshBridgedAck(messageId = messageId, accepted = false))))
      assertIs<CIStatus.SndQueued>(activeStatus())
      assertEquals(PopopxOfflinePhase.QUEUED, assertNotNull(store.entry(messageId)).phase)

      assertTrue(ingress.ingest(PopopxMeshEvent.BridgedAck(PopopxMeshBridgedAck(messageId = messageId, accepted = true))))
      val sentStatus = assertIs<CIStatus.SndSent>(activeStatus())
      assertEquals(SndCIStatusProgress.Complete, sentStatus.sndProgress)
      assertEquals(
        MR.images.ic_check_filled,
        sentStatus.statusIcon(Color.Black, Color.Gray, Color.LightGray)?.first,
      )
      val singleReopened = PopopxOfflineQueue(fileURL = ledgerFile)
      val storedSent = assertNotNull(singleReopened.entry(messageId))
      assertEquals(PopopxOfflinePhase.SENT, storedSent.phase)
      assertTrue(storedSent.bleDelivered)
      assertFalse(storedSent.pendingSmp)
      assertTrue(singleReopened.pendingSmpEntries(now + 1).isEmpty())

      val singleReloadCtx = ChatModel.ChatsContext(null)
      apiLoadMessages(
        chatsCtx = singleReloadCtx,
        rhId = null,
        chatType = ChatType.Direct,
        apiId = contactId,
        pagination = ChatPagination.Initial(50),
        syntheticInbox = PopopxSyntheticInboxStore.inMemory(),
        offlineQueue = singleReopened,
        loadChat = { baseChat.copy(chatItems = emptyList()) to NavigationInfo() },
      )
      val singleReloaded = singleReloadCtx.chatItems.value.single()
      assertEquals(queued.id, singleReloaded.id)
      val singleReloadedStatus = assertIs<CIStatus.SndSent>(singleReloaded.meta.itemStatus)
      assertEquals(SndCIStatusProgress.Complete, singleReloadedStatus.sndProgress)

      val senderKey = assertNotNull(peer.meshPublicKeyHex.meshHexToBytes())
      val deliveryAck = PopopxMeshEvent.Inbound(
        PopopxMeshInbound(
          messageId = "ack-envelope-10",
          sender = PopopxMeshPeerID.fromPublicKey(senderKey),
          senderMeshPublicKey = senderKey,
          recipient = null,
          hopCount = 0,
          isBroadcast = false,
          receivedAtMillis = now + 2,
          body = PopopxMeshBody.Control(PopopxMeshControlFrame.DeliveryAck(messageId)),
        ),
      )
      assertTrue(ingress.ingest(deliveryAck))
      val deliveredStatus = assertIs<CIStatus.SndRcvd>(activeStatus())
      assertEquals(MsgReceiptStatus.Ok, deliveredStatus.msgRcptStatus)
      assertEquals(SndCIStatusProgress.Complete, deliveredStatus.sndProgress)
      assertEquals(
        MR.images.ic_double_check,
        deliveredStatus.statusIcon(Color.Black, Color.Gray, Color.LightGray)?.first,
      )
      val deliveredReopened = PopopxOfflineQueue(fileURL = ledgerFile)
      val storedDelivered = assertNotNull(deliveredReopened.entry(messageId))
      assertEquals(PopopxOfflinePhase.DELIVERED, storedDelivered.phase)
      assertTrue(storedDelivered.bleDelivered)
      assertFalse(storedDelivered.pendingSmp)

      val deliveredReloadCtx = ChatModel.ChatsContext(null)
      apiLoadMessages(
        chatsCtx = deliveredReloadCtx,
        rhId = null,
        chatType = ChatType.Direct,
        apiId = contactId,
        pagination = ChatPagination.Initial(50),
        syntheticInbox = PopopxSyntheticInboxStore.inMemory(),
        offlineQueue = deliveredReopened,
        loadChat = { baseChat.copy(chatItems = emptyList()) to NavigationInfo() },
      )
      val deliveredReloaded = deliveredReloadCtx.chatItems.value.single()
      assertEquals(queued.id, deliveredReloaded.id)
      val deliveredReloadedStatus = assertIs<CIStatus.SndRcvd>(deliveredReloaded.meta.itemStatus)
      assertEquals(MsgReceiptStatus.Ok, deliveredReloadedStatus.msgRcptStatus)
      assertEquals(SndCIStatusProgress.Complete, deliveredReloadedStatus.sndProgress)

      val smpCalls = CopyOnWriteArrayList<String>()
      val router = PopopxMessageRouter(
        queue = deliveredReopened,
        online = { true },
        nowMillis = { now + 10 },
        membershipAllows = { true },
        sendSmp = { entry ->
          smpCalls += entry.messageId
          true
        },
        onFlushed = {},
      )
      assertEquals(0, router.flushPendingMessagesOnNetworkRestore(now + 10))
      assertTrue(smpCalls.isEmpty(), "network restore must not resend a message already sent over Bluetooth/relay")
      assertTrue(delivered.isEmpty())
    } finally {
      withContext(Dispatchers.Main) {
        chatModel.chatsContext.chats.value.clear()
        chatModel.chatsContext.chats.value.addAll(previousChats)
        chatModel.chatsContext.chatItems.value.clear()
        chatModel.chatsContext.chatItems.value.addAll(previousItems)
        chatModel.chatId.value = previousChatId
      }
      PopopxDirectMeshBridgeAck.clear()
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun reverseReplyCarrierAndRemoteAckAdvancePersistedOfflineLedger() = runBlocking {
    val vector = loadVector()
    val now = 1_800_000_000_000L
    val targetContactId = 10L
    val relayContactId = 12L
    val replyId = "reverse-ledger-delivered-10"
    val beacon = replyBeacon(
      beaconId = "beacon-ledger-10",
      islandPub = hexDecode(vector.getValue("island_pub_hex")),
      expiresAt = now + 10_000L,
    )
    val responderEngine = newEngine(
      fixedSecrets(vector.getValue("sender_priv_hex")),
      DuplexMeshWire(mtu = 1024),
      { now },
    )
    val responderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val tempDir = Files.createTempDirectory("popopx-offline-reverse-ledger").toFile()
    val ledgerFile = File(tempDir, PopopxOfflineQueue.FILE_NAME)
    try {
      val queue = PopopxOfflineQueue(fileURL = ledgerFile)
      assertTrue(
        queue.append(
          PopopxOfflineQueueEntry(
            messageId = replyId,
            contactId = targetContactId,
            text = "reply from ELE",
            localItemId = PopopxOfflineQueue.localItemIdFor(replyId),
            createdAtMs = now,
            updatedAtMs = now,
            phase = PopopxOfflinePhase.QUEUED,
            bleDelivered = false,
            pendingSmp = true,
          ),
          now,
        ),
      )
      val carrierSent = CopyOnWriteArrayList<Pair<String, String>>()
      val runtime = PopopxReverseMeshRuntime(
        registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
        islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
        responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
        advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
        nowMillis = { now },
        networkOnline = { true },
        contacts = {
          listOf(PopopxMeshBridgeContact(relayContactId, "https://relay.example/c#" + "D".repeat(43)))
        },
        directContactIds = { setOf(targetContactId, relayContactId) },
        sendReverseCarrier = { beaconArg, carrierText ->
          carrierSent += beaconArg.beaconId to carrierText
          PopopxReverseSmpSendResult(relayContactId, listOf(7101L))
        },
        deleteInternal = { _, _ -> true },
        dedup = PopopxSharedMessageDeduplicator.inMemory(),
        engineProvider = { responderEngine },
        scope = responderScope,
        offlineQueue = queue,
        onAckDelivered = { target, message ->
          PopopxMeshBridgeProductionDelivery.applyReverseAckDelivered(target, message)
        },
      )
      assertTrue(runtime.observeReplyBeacon(targetContactId, beacon, now))
      assertTrue(runtime.deliverReverseReply(targetContactId, replyId, "reply from ELE"))
      assertEquals(1, carrierSent.size)
      val sent = assertNotNull(PopopxOfflineQueue(fileURL = ledgerFile).entry(replyId))
      assertEquals(PopopxOfflinePhase.SENT, sent.phase)
      assertTrue(sent.bleDelivered)
      assertFalse(sent.pendingSmp)
      val sentStatus = assertIs<CIStatus.SndSent>(sent.status())
      assertEquals(SndCIStatusProgress.Complete, sentStatus.sndProgress)

      val ackText = assertNotNull(
        PopopxReverseMeshBridgeCodec.encodeAck(
          PopopxReverseAck(beaconId = beacon.beaconId, messageId = replyId, delivered = true),
        ),
      )
      assertTrue(runtime.handleInboundSmpAck(relayContactId, ackText))
      val delivered = assertNotNull(PopopxOfflineQueue(fileURL = ledgerFile).entry(replyId))
      assertEquals(PopopxOfflinePhase.DELIVERED, delivered.phase)
      assertTrue(delivered.bleDelivered)
      assertFalse(delivered.pendingSmp)
      val deliveredStatus = assertIs<CIStatus.SndRcvd>(delivered.status())
      assertEquals(MsgReceiptStatus.Ok, deliveredStatus.msgRcptStatus)
      assertEquals(SndCIStatusProgress.Complete, deliveredStatus.sndProgress)

      val smpCalls = CopyOnWriteArrayList<String>()
      val router = PopopxMessageRouter(
        queue = PopopxOfflineQueue(fileURL = ledgerFile),
        online = { true },
        nowMillis = { now + 10 },
        membershipAllows = { true },
        sendSmp = { entry ->
          smpCalls += entry.messageId
          true
        },
        onFlushed = {},
      )
      assertEquals(0, router.flushPendingMessagesOnNetworkRestore(now + 10))
      assertTrue(smpCalls.isEmpty())
    } finally {
      responderEngine.shutdown()
      responderScope.cancel()
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun bridgeRetriesReverseCarrierUntilDeliveryAckArrives() = runBlocking {
    val vector = loadVector()
    val islandIdentity = assertNotNull(PopopxMeshIdentity.of(hexDecode(vector.getValue("island_priv_hex"))))
    val responderIdentity = assertNotNull(PopopxMeshIdentity.of(hexDecode(vector.getValue("sender_priv_hex"))))
    val bridgeIdentity = assertNotNull(PopopxMeshIdentity.of(hexDecode("b1".repeat(32))))
    val islandHex = islandIdentity.meshPublicKeyHex
    val bridgeHex = bridgeIdentity.meshPublicKeyHex
    val beaconId = "beacon-retry-0001"
    val relayAddress = "smp://relay.popopx.test"
    val queueId = "queue-retry"
    val islandContactId = 7L
    val responderContactId = 77L
    var now = 1_799_999_500_000L

    val wireBridge = DuplexMeshWire(mtu = 4096)
    val wireIsland = DuplexMeshWire(mtu = 4096)
    wireBridge.peer = wireIsland
    wireIsland.peer = wireBridge
    val deliverer = RecordingBridgeDeliverer()
    val bridgeService = PopopxMeshBridgeService(
      enabledProvider = { true },
      onlineProvider = { true },
      deliverer = deliverer,
    )
    val bridgeEngine = newEngine(fixedSecrets("b1".repeat(32)), wireBridge, { now }, bridgeService)
    val islandEngine = newEngine(fixedSecrets(vector.getValue("island_priv_hex")), wireIsland, { now }, bridgeService)
    val responderEngine = newEngine(
      fixedSecrets(vector.getValue("sender_priv_hex")),
      DuplexMeshWire(mtu = 1024),
      { now },
    )
    assertEquals(bridgeHex, bridgeEngine.localMeshPublicKeyHex)
    assertEquals(islandHex, islandEngine.localMeshPublicKeyHex)

    val islandScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val responderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val islandAdvanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties()))
    assertTrue(islandAdvanced.setIsTrustedReverseBridge(bridgeHex, true))
    var islandNonceCounter = 0
    val islandBeacons = PopopxReverseIslandBeacons(
      nowMillis = { now },
      beaconIdGenerator = { beaconId },
      nonceGenerator = {
        islandNonceCounter += 1
        ByteArray(16) { index -> if (index == 0) islandNonceCounter.toByte() else 0x33 }
      },
      ttlSec = 1_800,
    )
    val islandDedup = PopopxSharedMessageDeduplicator.inMemory()
    val islandHeader = PopopxMeshSMPDeliveryHeader(relayAddress, "peer-island", queueId)
    var islandAcceptDeliveries = false
    var islandDeliverAttempts = 0
    val deliveredIds = CopyOnWriteArrayList<String>()
    val islandRuntime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = islandBeacons,
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = islandAdvanced,
      nowMillis = { now },
      networkOnline = { false },
      trustedBridgeHeader = { meshHex -> if (meshHex == bridgeHex) islandHeader else null },
      contactForSenderKey = { publicKey ->
        if (publicKey.contentEquals(responderIdentity.publicKey)) islandContactId else null
      },
      sendSmpText = { _, _ -> emptyList() },
      deleteInternal = { _, _ -> false },
      deliverInbound = { _, item ->
        islandDeliverAttempts += 1
        if (!islandAcceptDeliveries) {
          false
        } else {
          item.meta.msgUuid?.let { deliveredIds += it }
          true
        }
      },
      dedup = islandDedup,
      engineProvider = { islandEngine },
      scope = islandScope,
    )

    val bridgeAdvanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties()))
    assertTrue(bridgeAdvanced.setAllowReverseBridgeForPeer(islandHex, true))
    val bridgeRegistry = PopopxReverseBridgeRegistry(
      allowPeer = { bridgeAdvanced.allowReverseBridgeForPeer(it) },
      nowMillis = { now },
    )
    val bridgeSmpSent = CopyOnWriteArrayList<Pair<Long, String>>()
    val bridgeRuntime = PopopxReverseMeshRuntime(
      registry = bridgeRegistry,
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = bridgeAdvanced,
      nowMillis = { now },
      networkOnline = { true },
      sendSmpText = { contactId, text ->
        bridgeSmpSent += contactId to text
        listOf(7_000L + bridgeSmpSent.size)
      },
      deleteInternal = { _, _ -> true },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { bridgeEngine },
      scope = bridgeScope,
      reverseAckRetryDelayMillis = 150L,
      reverseAckMaxRetries = 2,
    )

    val responderSent = CopyOnWriteArrayList<Pair<PopopxReverseReplyBeacon, String>>()
    val responderRuntime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      deleteInternal = { _, _ -> true },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { responderEngine },
      scope = responderScope,
      sendReverseCarrier = { beacon, carrierText ->
        responderSent += beacon to carrierText
        PopopxReverseSmpSendResult(responderContactId, listOf(501L))
      },
    )

    try {
      bridgeRuntime.attach(bridgeEngine)
      islandRuntime.attach(islandEngine)
      bridgeEngine.start("Bridge")
      islandEngine.start("Island")
      bridgeEngine.beginHandshake(islandEngine.localMeshPublicKeyHex)
      withTimeout(5_000) {
        while (
          bridgeEngine.meshPublicKeyHexForFingerprint(islandEngine.localMeshFingerprintHex) == null ||
          islandEngine.meshPublicKeyHexForFingerprint(bridgeEngine.localMeshFingerprintHex) == null
        ) {
          delay(10)
        }
      }
      assertEquals(1, islandRuntime.tickIsland())
      withTimeout(5_000) {
        while (bridgeRegistry.activeBeacon(beaconId) == null) delay(10)
      }
      val beacon = assertNotNull(islandRuntime.outboundReplyBeacon(now))
      assertEquals(beaconId, beacon.beaconId)
      assertTrue(responderRuntime.observeReplyBeacon(responderContactId, beacon, now))

      val firstReplyId = "reverse-reply-retry-0001"
      assertTrue(responderRuntime.deliverReverseReply(responderContactId, firstReplyId, "first reply"))
      val firstCarrier = assertNotNull(responderSent.lastOrNull()).second
      assertTrue(bridgeRuntime.handleInboundSmpCarrier(responderContactId, firstCarrier))
      assertEquals(1, bridgeRuntime.pendingBridgeCount())
      withTimeout(5_000) {
        while (islandDeliverAttempts < 1) delay(10)
      }
      assertEquals(1, islandDeliverAttempts)
      assertTrue(deliveredIds.isEmpty())
      assertTrue(bridgeSmpSent.isEmpty())

      // The island failed the first attempt; the bridge has not seen an ack and re-forwards the carrier.
      islandAcceptDeliveries = true
      withTimeout(5_000) {
        while (bridgeSmpSent.none { it.second.startsWith(PopopxReverseMeshBridgeWire.ACK_PREFIX) }) delay(10)
      }
      assertEquals(2, islandDeliverAttempts)
      assertEquals(listOf(firstReplyId), deliveredIds.toList())
      assertEquals(0, bridgeRuntime.pendingBridgeCount())
      val firstAck = assertNotNull(PopopxReverseMeshBridgeCodec.decodeAck(bridgeSmpSent.single().second))
      assertEquals(responderContactId, bridgeSmpSent.single().first)
      assertEquals(beaconId, firstAck.beaconId)
      assertEquals(firstReplyId, firstAck.messageId)
      assertTrue(firstAck.delivered)
      assertEquals(1, responderSent.size)
      delay(600)
      assertEquals(2, islandDeliverAttempts)
      assertEquals(1, bridgeSmpSent.size)

      // A carrier the island never accepts is re-forwarded a bounded number of times, then dropped.
      islandAcceptDeliveries = false
      val attemptsBeforeSecond = islandDeliverAttempts
      val secondReplyId = "reverse-reply-retry-0002"
      assertTrue(responderRuntime.deliverReverseReply(responderContactId, secondReplyId, "second reply"))
      val secondCarrier = assertNotNull(responderSent.lastOrNull()).second
      assertTrue(bridgeRuntime.handleInboundSmpCarrier(responderContactId, secondCarrier))
      assertEquals(1, bridgeRuntime.pendingBridgeCount())
      withTimeout(5_000) {
        while (bridgeRuntime.pendingBridgeCount() != 0) delay(10)
      }
      assertEquals(attemptsBeforeSecond + 3, islandDeliverAttempts)
      assertEquals(1, bridgeSmpSent.size)
      assertEquals(2, responderSent.size)
    } finally {
      runCatching { bridgeEngine.stop() }
      runCatching { islandEngine.stop() }
      bridgeEngine.shutdown()
      islandEngine.shutdown()
      responderEngine.shutdown()
      islandScope.cancel()
      bridgeScope.cancel()
      responderScope.cancel()
    }
  }

  @Test
  fun bridgeCarrierCreatesStandaloneChatForUnknownOriginalSender() = runBlocking {
    val now = 1_800_000_000_000L
    val relayLink = "https://relay.example/c#" + "F".repeat(43)
    val relayAddress = assertNotNull(PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(relayLink))
    val responderEngine = newEngine(fixedSecrets("c3".repeat(32)), DuplexMeshWire(mtu = 1024), { now })
    val peerAEngine = newEngine(fixedSecrets("d4".repeat(32)), DuplexMeshWire(mtu = 1024), { now })
    val peerAHex = peerAEngine.localMeshPublicKeyHex
    val peerAPub = peerAEngine.reverseIslandPublicKey()
    val beacon = replyBeacon(
      beaconId = "beacon-standalone-1",
      islandPub = peerAPub,
      expiresAt = now + 10_000L,
      relayAddress = relayAddress,
      queueId = relayLink,
    )
    val messageId = "bridge-standalone-1"
    val plaintext = assertNotNull(
      PopopxReverseMeshBridgeCodec.encodeBridgePayload(
        PopopxReverseBridgePayload(
          text = "stranger text",
          replyBeacon = beacon,
          senderMeshPubKey = peerAHex,
          islandMeshPubKey = peerAHex,
        )
      )
    )
    val ciphertext = assertNotNull(
      peerAEngine.bridgeCiphertext(messageId, plaintext, responderEngine.localMeshPublicKeyHex)
    )
    val opened = assertNotNull(responderEngine.openBridgeEnvelope(ciphertext, messageId))
    val payload = assertNotNull(PopopxReverseMeshBridgeCodec.decodeBridgePayload(opened.text))

    val responderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val delivered = CopyOnWriteArrayList<Pair<Long, ChatItem>>()
    val attempts = CopyOnWriteArrayList<Pair<Long, String>>()
    var ensuredSender: String? = null
    var ensuredLabel: String? = null
    var ensuredRhId: Long? = null
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      contacts = { listOf(PopopxMeshBridgeContact(9L, relayLink)) },
      directContactIds = { setOf(9L, 900L) },
      resolveBridgeSender = { null },
      bridgeSenderNickname = { hex -> if (hex == peerAHex) "peerA" else null },
      ensureBridgeIncomingChat = { hex, label, rhId ->
        ensuredSender = hex
        ensuredLabel = label
        ensuredRhId = rhId
        900L
      },
      deliverInbound = { contactId, item ->
        delivered += contactId to item
        true
      },
      sendSmpText = { contactId, carrierText ->
        attempts += contactId to carrierText
        if (contactId == 9L) listOf(902L) else emptyList()
      },
      deleteInternal = { _, _ -> true },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { responderEngine },
      scope = responderScope,
    )
    try {
      val outcome = assertNotNull(
        runtime.receiveBridgeMessage(
          relayContactId = 9L,
          messageId = messageId,
          opened = opened,
          payload = payload,
          remoteHostId = 42L,
          now = now,
        )
      )
      assertTrue(outcome.delivered)
      assertTrue(outcome.standalone)
      assertEquals(900L, outcome.targetContactId)
      assertEquals(peerAHex, ensuredSender)
      assertEquals("peerA", ensuredLabel)
      assertEquals(42L, ensuredRhId)
      val routed = assertNotNull(delivered.singleOrNull())
      assertEquals(900L, routed.first, "unknown sender gets a standalone chat, not relay contact 9")
      assertEquals("stranger text", routed.second.meta.itemText)
      assertTrue(runtime.hasActiveReplyBeacon(900L, now))
      assertEquals(beacon.expiresAt, PopopxBridgeIncomingChats.replyBeaconExpiresAt(900L))
      assertFalse(runtime.hasActiveReplyBeacon(9L, now))
      assertTrue(runtime.deliverReverseReply(900L, "reverse-reply-standalone-1", "standalone reply"))
      val sentPair = assertNotNull(attempts.singleOrNull())
      assertEquals(9L, sentPair.first, "standalone chat reply still travels through the relay contact")
    } finally {
      peerAEngine.shutdown()
      responderEngine.shutdown()
      responderScope.cancel()
    }
  }

  @Test
  fun bridgeIncomingChatsKeepSyntheticHistory() {
    val sender = "e7".repeat(32)
    val otherSender = "e8".repeat(32)
    val contactId = PopopxBridgeIncomingChats.contactIdFor(" ${sender.uppercase()} ")
    assertTrue(contactId >= 9_000_000_000L)
    assertEquals(contactId, PopopxBridgeIncomingChats.contactIdFor(sender))
    assertTrue(PopopxBridgeIncomingChats.contactIdFor(otherSender) != contactId)
    assertTrue(PopopxBridgeIncomingChats.isBridgeIncoming(contactId))
    assertFalse(PopopxBridgeIncomingChats.isBridgeIncoming(12L))
    assertFalse(PopopxBridgeIncomingChats.isBridgeIncoming(0L))
    val inbound = PopopxDirectMeshChat.receivedItem("first", "m1", itemId = 501L, timestampMillis = 1L)
    val sent = PopopxDirectMeshChat.sentItem("reply", "m2", itemId = 502L, timestampMillis = 2L)
    val edited = PopopxDirectMeshChat.sentItem("reply edited", "m2", itemId = 502L, timestampMillis = 3L)
    PopopxBridgeIncomingChats.recordItem(-1L, sent)
    PopopxBridgeIncomingChats.recordItem(contactId, inbound)
    PopopxBridgeIncomingChats.recordItem(contactId, sent)
    PopopxBridgeIncomingChats.recordItem(contactId, edited)
    val items = PopopxBridgeIncomingChats.items(contactId)
    assertEquals(listOf(501L, 502L), items.map { it.id })
    assertEquals("first", items[0].meta.itemText)
    assertEquals("reply edited", items[1].meta.itemText)
    assertEquals(2, PopopxBridgeIncomingChats.items(contactId).size)
    assertTrue(PopopxBridgeIncomingChats.items(0L).isEmpty())
  }

  @Test
  fun bridgePayloadIdentityFieldsEncodeSortedAndRejectInvalidKeys() {
    val vector = loadVector()
    val beacon = replyBeacon(
      beaconId = "beacon-payload-identity-1",
      islandPub = hexDecode(vector.getValue("island_pub_hex")),
      expiresAt = 1_800_000_000_000L,
    )
    val sender = "ab".repeat(32)
    val payload = PopopxReverseBridgePayload(
      text = "identity payload",
      replyBeacon = beacon,
      senderMeshPubKey = sender.uppercase(),
      islandMeshPubKey = sender,
    )
    val encoded = assertNotNull(PopopxReverseMeshBridgeCodec.encodeBridgePayload(payload))
    assertTrue(encoded.startsWith("{\"island_mesh_pub_key\":\"$sender\",\"reply_beacon\":"))
    assertTrue(encoded.endsWith(",\"sender_mesh_pub_key\":\"$sender\",\"text\":\"identity payload\"}"))
    assertEquals(
      PopopxReverseBridgePayload("identity payload", beacon, sender, sender),
      PopopxReverseMeshBridgeCodec.decodeBridgePayload(encoded),
    )
    val onlySender = PopopxReverseBridgePayload("hi", null, sender, null)
    assertEquals(
      "{\"sender_mesh_pub_key\":\"$sender\",\"text\":\"hi\"}",
      PopopxReverseMeshBridgeCodec.encodeBridgePayload(onlySender),
    )
    assertEquals(onlySender, PopopxReverseMeshBridgeCodec.decodeBridgePayload(
      assertNotNull(PopopxReverseMeshBridgeCodec.encodeBridgePayload(onlySender))
    ))
    assertNull(PopopxReverseMeshBridgeCodec.encodeBridgePayload(PopopxReverseBridgePayload("hi", beacon, "zz")))
    assertNull(PopopxReverseMeshBridgeCodec.decodeBridgePayload("{\"sender_mesh_pub_key\":\"zz\",\"text\":\"hi\"}"))
    assertEquals(
      PopopxReverseBridgePayload("{not json", null),
      PopopxReverseMeshBridgeCodec.decodeBridgePayload("{not json"),
    )
  }

  @Test
  fun bridgeIncomingStatusTracksReplyBeaconExpiry() {
    val sender = "e9".repeat(32)
    val contactId = PopopxBridgeIncomingChats.contactIdFor(sender)
    assertEquals(PopopxBridgeIncomingStatus.AwaitingBeacon, PopopxBridgeIncomingChats.status(contactId, 1_000L))
    assertNull(PopopxBridgeIncomingChats.status(12L, 1_000L))
    PopopxBridgeIncomingChats.recordReplyBeacon(contactId, 5_000L)
    assertEquals(5_000L, PopopxBridgeIncomingChats.replyBeaconExpiresAt(contactId))
    assertEquals(PopopxBridgeIncomingStatus.RelayReachable, PopopxBridgeIncomingChats.status(contactId, 4_999L))
    assertEquals(PopopxBridgeIncomingStatus.BeaconExpired, PopopxBridgeIncomingChats.status(contactId, 5_000L))
    PopopxBridgeIncomingChats.recordReplyBeacon(contactId, 3_000L)
    assertEquals(5_000L, PopopxBridgeIncomingChats.replyBeaconExpiresAt(contactId))
    assertEquals(PopopxBridgeIncomingStatus.RelayReachable, PopopxBridgeIncomingChats.status(contactId, 4_999L))
    PopopxBridgeIncomingChats.recordReplyBeacon(contactId, 9_000L)
    assertEquals(9_000L, PopopxBridgeIncomingChats.replyBeaconExpiresAt(contactId))
    assertEquals(PopopxBridgeIncomingStatus.RelayReachable, PopopxBridgeIncomingChats.status(contactId, 5_000L))
    assertEquals(PopopxBridgeIncomingStatus.BeaconExpired, PopopxBridgeIncomingChats.status(contactId, 9_000L))
    PopopxBridgeIncomingChats.recordReplyBeacon(0L, 9_000L)
    assertNull(PopopxBridgeIncomingChats.replyBeaconExpiresAt(0L))
  }

  @Test
  fun bridgeCarrierDuplicateDropsBeforeEnsuringStandaloneChat() = runBlocking {
    val now = 1_800_000_000_000L
    val responderEngine = newEngine(fixedSecrets("11".repeat(32)), DuplexMeshWire(mtu = 1024), { now })
    val peerAEngine = newEngine(fixedSecrets("22".repeat(32)), DuplexMeshWire(mtu = 1024), { now })
    val peerAHex = peerAEngine.localMeshPublicKeyHex
    val peerAPub = peerAEngine.reverseIslandPublicKey()
    val beacon = replyBeacon("beacon-duplicate-1", peerAPub, now + 10_000L)
    val messageId = "bridge-duplicate-early-1"
    val plaintext = assertNotNull(
      PopopxReverseMeshBridgeCodec.encodeBridgePayload(
        PopopxReverseBridgePayload(
          text = "duplicate text",
          replyBeacon = beacon,
          senderMeshPubKey = peerAHex,
          islandMeshPubKey = peerAHex,
        )
      )
    )
    val ciphertext = assertNotNull(
      peerAEngine.bridgeCiphertext(messageId, plaintext, responderEngine.localMeshPublicKeyHex)
    )
    val opened = assertNotNull(responderEngine.openBridgeEnvelope(ciphertext, messageId))
    val payload = assertNotNull(PopopxReverseMeshBridgeCodec.decodeBridgePayload(opened.text))
    val dedup = PopopxSharedMessageDeduplicator.inMemory()
    assertTrue(dedup.claim(messageId))
    var resolveCalls = 0
    var ensureCalls = 0
    var deliverCalls = 0
    val responderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      contacts = { listOf(PopopxMeshBridgeContact(9L, "https://relay.example/c#" + "H".repeat(43))) },
      directContactIds = { setOf(9L) },
      resolveBridgeSender = { resolveCalls += 1; null },
      bridgeSenderNickname = { "peerA" },
      ensureBridgeIncomingChat = { _, _, _ -> ensureCalls += 1; 901L },
      deliverInbound = { _, _ -> deliverCalls += 1; true },
      dedup = dedup,
      engineProvider = { responderEngine },
      scope = responderScope,
    )
    try {
      val outcome = assertNotNull(
        runtime.receiveBridgeMessage(
          relayContactId = 9L,
          messageId = messageId,
          opened = opened,
          payload = payload,
          remoteHostId = 42L,
          now = now,
        )
      )
      assertTrue(outcome.delivered)
      assertTrue(outcome.duplicate)
      assertEquals(0L, outcome.targetContactId)
      assertFalse(outcome.standalone)
      assertEquals(0, resolveCalls, "duplicate must return before sender resolution")
      assertEquals(0, ensureCalls, "duplicate must not create a synthetic standalone chat")
      assertEquals(0, deliverCalls)
      assertFalse(runtime.hasActiveReplyBeacon(901L, now))
      assertNull(PopopxBridgeIncomingChats.replyBeaconExpiresAt(901L))
    } finally {
      peerAEngine.shutdown()
      responderEngine.shutdown()
      responderScope.cancel()
    }
  }

  @Test
  fun bridgeCarrierTargetFailureReleasesDedupClaimForRetry() = runBlocking {
    val now = 1_800_000_000_000L
    val responderEngine = newEngine(fixedSecrets("33".repeat(32)), DuplexMeshWire(mtu = 1024), { now })
    val peerAEngine = newEngine(fixedSecrets("44".repeat(32)), DuplexMeshWire(mtu = 1024), { now })
    val peerAHex = peerAEngine.localMeshPublicKeyHex
    val messageId = "bridge-retry-claim-1"
    val plaintext = assertNotNull(
      PopopxReverseMeshBridgeCodec.encodeBridgePayload(
        PopopxReverseBridgePayload(
          text = "retry text",
          replyBeacon = null,
          senderMeshPubKey = peerAHex,
          islandMeshPubKey = peerAHex,
        )
      )
    )
    val ciphertext = assertNotNull(
      peerAEngine.bridgeCiphertext(messageId, plaintext, responderEngine.localMeshPublicKeyHex)
    )
    val opened = assertNotNull(responderEngine.openBridgeEnvelope(ciphertext, messageId))
    val payload = assertNotNull(PopopxReverseMeshBridgeCodec.decodeBridgePayload(opened.text))
    val dedup = PopopxSharedMessageDeduplicator.inMemory()
    var ensureTarget: Long? = null
    var ensureCalls = 0
    val delivered = CopyOnWriteArrayList<Long>()
    val responderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      contacts = { listOf(PopopxMeshBridgeContact(9L, "https://relay.example/c#" + "J".repeat(43))) },
      directContactIds = { setOf(9L) },
      resolveBridgeSender = { null },
      bridgeSenderNickname = { "peerA" },
      ensureBridgeIncomingChat = { _, _, _ ->
        ensureCalls += 1
        ensureTarget
      },
      deliverInbound = { contactId, _ ->
        delivered += contactId
        true
      },
      dedup = dedup,
      engineProvider = { responderEngine },
      scope = responderScope,
    )
    try {
      assertNull(
        runtime.receiveBridgeMessage(
          relayContactId = 9L,
          messageId = messageId,
          opened = opened,
          payload = payload,
          remoteHostId = 42L,
          now = now,
        )
      )
      assertEquals(1, ensureCalls)
      assertFalse(dedup.contains(messageId), "failed target resolution must release the dedup claim")
      assertTrue(delivered.isEmpty())
      ensureTarget = 902L
      val retry = assertNotNull(
        runtime.receiveBridgeMessage(
          relayContactId = 9L,
          messageId = messageId,
          opened = opened,
          payload = payload,
          remoteHostId = 42L,
          now = now,
        )
      )
      assertTrue(retry.delivered)
      assertFalse(retry.duplicate)
      assertTrue(retry.standalone)
      assertEquals(902L, retry.targetContactId)
      assertEquals(2, ensureCalls)
      assertEquals(listOf(902L), delivered)
      assertTrue(dedup.contains(messageId))
    } finally {
      peerAEngine.shutdown()
      responderEngine.shutdown()
      responderScope.cancel()
    }
  }

  @Test
  fun bridgeRoutedInboundPersistsSyntheticInboxAndLoaderRestoresIt() = runBlocking {
    val now = 1_800_000_000_000L
    val tempDir = Files.createTempDirectory("popopx-synthetic-inbox-loader").toFile()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val ledgerFile = File(tempDir, PopopxSyntheticInboxStore.FILE_NAME)
    val contactId = 21L
    val relayContactId = 9L
    val sender = PopopxMeshIdentity.generate()
    val senderHex = sender.meshPublicKeyHex
    val messageId = "bridge-synthetic-inbox-1"
    val body = "persisted bridge body"
    val delivered = CopyOnWriteArrayList<Pair<Long, ChatItem>>()
    val dedup = PopopxSharedMessageDeduplicator.inMemory()
    val directContact = Contact.sampleData.copy(
      contactId = contactId,
      localDisplayName = "peerA",
      profile = LocalProfile.sampleData.copy(
        profileId = contactId,
        displayName = "peerA",
        fullName = "peerA",
      ),
    )
    val dbTs = Instant.fromEpochMilliseconds(now - 5_000L)
    val dbItem = ChatItem.getSampleData(
      id = 101L,
      dir = CIDirection.DirectRcv(),
      ts = dbTs,
      text = "older db",
      status = CIStatus.RcvRead(),
    )
    val directChat = Chat(
      remoteHostId = null,
      chatInfo = ChatInfo.Direct(directContact),
      chatItems = listOf(dbItem),
    )
    val previousChatId = chatModel.chatId.value
    try {
      val runtime = PopopxReverseMeshRuntime(
        nowMillis = { now },
        networkOnline = { true },
        contacts = { listOf(PopopxMeshBridgeContact(relayContactId, "https://relay.example/c#" + "K".repeat(43))) },
        directContactIds = { setOf(relayContactId, contactId) },
        resolveBridgeSender = { hex -> if (hex == senderHex) contactId else null },
        deliverInbound = { target, item ->
          delivered += target to item
          true
        },
        dedup = dedup,
        syntheticInbox = PopopxSyntheticInboxStore(fileURL = ledgerFile),
        scope = scope,
      )
      val outcome = assertNotNull(
        runtime.receiveBridgeMessage(
          relayContactId = relayContactId,
          messageId = messageId,
          opened = PopopxMeshBridgeOpened(text = body, senderPublicKey = sender.publicKey),
          payload = PopopxReverseBridgePayload(
            text = body,
            replyBeacon = null,
            senderMeshPubKey = senderHex,
            islandMeshPubKey = senderHex,
          ),
          now = now,
        )
      )
      assertTrue(outcome.delivered)
      assertFalse(outcome.duplicate)
      assertEquals(contactId, outcome.targetContactId)
      val routed = assertNotNull(delivered.singleOrNull())
      assertEquals(contactId, routed.first)
      assertTrue(routed.second.id < 0L)
      assertEquals(messageId, routed.second.meta.itemSharedMsgId)
      assertEquals(messageId, routed.second.meta.msgUuid)
      assertFalse(routed.second.meta.deletable)
      assertFalse(routed.second.meta.editable)

      val reopened = PopopxSyntheticInboxStore(fileURL = ledgerFile)
      val entry = assertNotNull(reopened.message(messageId))
      assertEquals(contactId, entry.routedContactId)
      assertEquals(now, entry.receivedAtMs)
      assertEquals(body, entry.text)
      assertEquals(PopopxSyntheticInboxMessage.SOURCE_BRIDGE, entry.source)
      assertEquals(senderHex, entry.senderMeshPublicKeyHex)
      assertEquals(entry.localItemId, routed.second.id)

      val chatsCtx = ChatModel.ChatsContext(null)
      apiLoadMessages(
        chatsCtx = chatsCtx,
        rhId = null,
        chatType = ChatType.Direct,
        apiId = contactId,
        pagination = ChatPagination.Initial(50),
        syntheticInbox = reopened,
        loadChat = { directChat to NavigationInfo() },
      )
      val restoredItems = chatsCtx.chatItems.value
      assertEquals(listOf(dbItem.id, entry.localItemId), restoredItems.map { it.id })
      assertEquals(body, restoredItems.last().meta.itemText)
      assertEquals(messageId, restoredItems.last().meta.itemSharedMsgId)
      assertIs<CIStatus.RcvRead>(restoredItems.last().meta.itemStatus)
      assertTrue(reopened.contains(messageId), "ledger stays until the main SMP copy takes over")

      val promoted = PopopxSyntheticInboxReconciler.reconcileInboundSmpSharedId(
        sharedMsgId = messageId,
        inboundContactId = contactId,
        dedup = dedup,
        store = reopened,
      )
      assertFalse(promoted.claimed, "the bridge carrier already claimed the shared id")
      assertTrue(promoted.synthetic)
      assertTrue(promoted.accept)
      assertTrue(promoted.shouldRemoveSyntheticRows)
      assertFalse(promoted.crossContactRetained)
      assertEquals(contactId, promoted.merge.targetContactId)
      val afterPromotion = PopopxSyntheticInboxStore(fileURL = ledgerFile)
      assertFalse(afterPromotion.contains(messageId))
      assertTrue(afterPromotion.messages().isEmpty())

      val realItem = ChatItem(
        chatDir = CIDirection.DirectRcv(),
        meta = CIMeta.getSample(
          id = 202L,
          ts = Instant.fromEpochMilliseconds(now),
          text = body,
          status = CIStatus.RcvRead(),
          msgUuid = messageId,
          itemSharedMsgId = messageId,
        ),
        content = CIContent.RcvMsgContent(msgContent = MsgContent.MCText(body)),
        quotedItem = null,
        reactions = emptyList(),
        file = null,
      )
      val afterCtx = ChatModel.ChatsContext(null)
      apiLoadMessages(
        chatsCtx = afterCtx,
        rhId = null,
        chatType = ChatType.Direct,
        apiId = contactId,
        pagination = ChatPagination.Initial(50),
        syntheticInbox = afterPromotion,
        loadChat = { directChat.copy(chatItems = listOf(realItem)) to NavigationInfo() },
      )
      assertEquals(listOf(realItem.id), afterCtx.chatItems.value.map { it.id })
    } finally {
      withContext(Dispatchers.Main) {
        chatModel.chatsContext.chats.value.removeAll { it.chatInfo.id == directChat.chatInfo.id }
        chatModel.chatId.value = previousChatId
      }
      scope.cancel()
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun syntheticInboxCrossContactMainCopyRetainsOriginalBubble() {
    val tempDir = Files.createTempDirectory("popopx-synthetic-inbox-cross").toFile()
    val ledgerFile = File(tempDir, PopopxSyntheticInboxStore.FILE_NAME)
    try {
      val store = PopopxSyntheticInboxStore(fileURL = ledgerFile)
      val messageId = "shared-cross-contact-1"
      val entry = PopopxSyntheticInboxMessage(
        localItemId = -101L,
        sharedMsgId = messageId,
        text = "cross contact reply",
        routedContactId = 21L,
        receivedAtMs = 1_800_000_000_000L,
        senderMeshPublicKeyHex = "ab".repeat(32),
      )
      assertTrue(store.append(entry))
      assertFalse(store.append(entry.copy(localItemId = -102L)))
      val dedup = PopopxSharedMessageDeduplicator.inMemory()
      assertTrue(dedup.claim(messageId), "the bridge carrier already claimed the shared id")
      val merged = PopopxSyntheticInboxReconciler.reconcileInboundSmpSharedId(
        sharedMsgId = messageId.uppercase(),
        inboundContactId = 33L,
        dedup = dedup,
        store = store,
      )
      assertFalse(merged.claimed)
      assertTrue(merged.synthetic)
      assertTrue(merged.accept)
      assertFalse(merged.shouldRemoveSyntheticRows)
      assertTrue(merged.crossContactRetained)
      assertEquals(21L, merged.merge.targetContactId)

      val reopened = PopopxSyntheticInboxStore(fileURL = ledgerFile)
      val retained = assertNotNull(reopened.message(" SHARED-CROSS-CONTACT-1 "))
      assertEquals(21L, retained.routedContactId)
      val restoredOriginal = PopopxSyntheticInboxReconciler.restoreChatItems(
        store = reopened,
        contactId = 21L,
        existingItems = emptyList(),
      )
      assertEquals(listOf(PopopxSyntheticInboxStore.itemIdFor(messageId)), restoredOriginal.map { it.id })
      assertEquals(messageId, restoredOriginal.single().meta.itemSharedMsgId)
      val restoredDuplicate = PopopxSyntheticInboxReconciler.restoreChatItems(
        store = reopened,
        contactId = 33L,
        existingItems = emptyList(),
      )
      assertTrue(restoredDuplicate.isEmpty())
    } finally {
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun syntheticInboxStorePersistsTrimsAndRestoresStandaloneHistoryChronologically() {
    val tempDir = Files.createTempDirectory("popopx-synthetic-inbox-store").toFile()
    val ledgerFile = File(tempDir, PopopxSyntheticInboxStore.FILE_NAME)
    try {
      val senderHex = "cd".repeat(32)
      fun message(id: String, localItemId: Long, ts: Long) = PopopxSyntheticInboxMessage(
        localItemId = localItemId,
        sharedMsgId = id,
        text = "text-$id",
        routedContactId = 77L,
        receivedAtMs = ts,
        senderMeshPublicKeyHex = senderHex,
      )
      val store = PopopxSyntheticInboxStore(fileURL = ledgerFile, maxCount = 2)
      assertTrue(store.append(message("id-1", -1L, 100L)))
      assertFalse(store.append(message("ID-1", -9L, 101L)))
      assertTrue(store.contains("Id-1"))
      assertTrue(store.append(message("id-2", -2L, 200L)))
      assertTrue(store.append(message("id-3", -3L, 300L)))

      val reopened = PopopxSyntheticInboxStore(fileURL = ledgerFile, maxCount = 2)
      val loaded = reopened.messages()
      assertEquals(listOf("id-2", "id-3"), loaded.map { it.sharedMsgId })
      assertEquals(senderHex, loaded.first().senderMeshPublicKeyHex)
      assertTrue(reopened.contains("ID-2"))
      assertTrue(reopened.remove("id-2"))
      assertFalse(reopened.remove("id-2"))
      assertEquals(listOf("id-3"), reopened.messages().map { it.sharedMsgId })
    } finally {
      tempDir.deleteRecursively()
    }

    val standaloneContactId = 9_000_000_077L
    val senderHex = "ef".repeat(32)
    val store = PopopxSyntheticInboxStore.inMemory(maxCount = 4)
    assertTrue(
      store.append(
        PopopxSyntheticInboxMessage(
          localItemId = -1L,
          sharedMsgId = "shared-old",
          text = "old",
          routedContactId = standaloneContactId,
          receivedAtMs = 50L,
          senderMeshPublicKeyHex = senderHex,
        )
      )
    )
    assertTrue(
      store.append(
        PopopxSyntheticInboxMessage(
          localItemId = -2L,
          sharedMsgId = "shared-new",
          text = "new",
          routedContactId = standaloneContactId,
          receivedAtMs = 250L,
          senderMeshPublicKeyHex = senderHex,
        )
      )
    )
    val memoryItem = PopopxDirectMeshChat.receivedItem(
      text = "memory",
      messageId = "memory-1",
      itemId = 501L,
      timestampMillis = 150L,
    )
    val restored = PopopxSyntheticInboxReconciler.restoreChatItems(
      store = store,
      contactId = standaloneContactId,
      existingItems = listOf(memoryItem),
      pruneExisting = false,
    )
    val merged = PopopxSyntheticInboxReconciler.mergeChronological(listOf(memoryItem), restored)
    assertEquals(
      listOf(
        PopopxSyntheticInboxStore.itemIdFor("shared-old"),
        501L,
        PopopxSyntheticInboxStore.itemIdFor("shared-new"),
      ),
      merged.map { it.id },
    )
    assertEquals(2, store.messages().size, "memory-only standalone reload must keep the ledger")
  }

  @Test
  fun syntheticInboxRestoresEntriesWithCollidingLegacyLocalItemIds() {
    val tempDir = Files.createTempDirectory("popopx-synthetic-inbox-collision").toFile()
    val ledgerFile = File(tempDir, PopopxSyntheticInboxStore.FILE_NAME)
    try {
      val contactId = 10L
      val senderHex = "ab".repeat(32)
      val olderId = "23b91e2c-5353-4800-885f-a736e88f98fa"
      val newerId = "28f380c4-ef3c-427f-bb99-06fb43d0decd"
      val store = PopopxSyntheticInboxStore(fileURL = ledgerFile)
      assertTrue(
        store.append(
          PopopxSyntheticInboxMessage(
            localItemId = -8_000_000_000L,
            sharedMsgId = olderId,
            text = "REVA-BU19-1552",
            routedContactId = contactId,
            receivedAtMs = 1_797_495_763_331L,
            senderMeshPublicKeyHex = senderHex,
          ),
        ),
      )
      assertTrue(
        store.append(
          PopopxSyntheticInboxMessage(
            localItemId = -8_000_000_000L,
            sharedMsgId = newerId,
            text = "RA20-1932",
            routedContactId = contactId,
            receivedAtMs = 1_797_506_728_205L,
            senderMeshPublicKeyHex = senderHex,
          ),
        ),
      )
      val reopened = PopopxSyntheticInboxStore(fileURL = ledgerFile)
      assertEquals(2, reopened.messages().size, "distinct shared ids sharing a legacy local_item_id must both persist")
      val restored = PopopxSyntheticInboxReconciler.restoreChatItems(
        store = reopened,
        contactId = contactId,
        existingItems = emptyList(),
      )
      val expectedIds = listOf(
        PopopxSyntheticInboxStore.itemIdFor(olderId),
        PopopxSyntheticInboxStore.itemIdFor(newerId),
      )
      assertEquals(expectedIds, restored.map { it.id })
      assertEquals(2, restored.map { it.id }.toSet().size, "restored synthetic rows must not collide on item id")
      assertEquals(listOf("REVA-BU19-1552", "RA20-1932"), restored.map { it.meta.itemText })
      val merged = PopopxSyntheticInboxReconciler.mergeChronological(emptyList(), restored)
      assertEquals(expectedIds, merged.map { it.id })
      assertTrue(expectedIds.all { it < 0L })
    } finally {
      tempDir.deleteRecursively()
    }
  }
  @Test
  fun bridgeAckWireFormatMatchesIosJsonAndStrictDecoder() {
    val id = "bridge-ack-msg-0001"
    val ack = assertNotNull(PopopxMeshBridgeAck.of(" $id "))
    assertEquals(1, ack.v)
    assertEquals(id, ack.ackedMessageId)
    val expected = "PPXBRG1_ACK:eyJhY2tlZF9tZXNzYWdlX2lkIjoiYnJpZGdlLWFjay1tc2ctMDAwMSIsInYiOjF9"
    assertEquals(expected, ack.encodedText())
    assertEquals(
      "{\"acked_message_id\":\"$id\",\"v\":1}",
      String(Base64.getUrlDecoder().decode(expected.removePrefix(PopopxMeshBridgeAck.WIRE_PREFIX))),
    )
    assertEquals(ack, PopopxMeshBridgeAck.decode(expected))

    val slash = assertNotNull(PopopxMeshBridgeAck.of(" msg/with/slash "))
    val slashExpected = "PPXBRG1_ACK:eyJhY2tlZF9tZXNzYWdlX2lkIjoibXNnXC93aXRoXC9zbGFzaCIsInYiOjF9"
    assertEquals(slashExpected, slash.encodedText())
    assertTrue(
      String(Base64.getUrlDecoder().decode(slashExpected.removePrefix(PopopxMeshBridgeAck.WIRE_PREFIX)))
        .contains("\\/"),
    )
    assertEquals(slash, PopopxMeshBridgeAck.decode(slashExpected))

    assertNull(PopopxMeshBridgeAck.of(" "))
    assertNull(PopopxMeshBridgeAck.of("i".repeat(129)))
    assertNull(PopopxMeshBridgeAck.decode(" $expected"))
    assertNull(PopopxMeshBridgeAck.decode("$expected\n"))
    assertNull(
      PopopxMeshBridgeAck.decode(
        PopopxMeshBridgeAck.WIRE_PREFIX + b64url("{\"acked_message_id\":\"$id\",\"v\":2}"),
      ),
    )
    assertNull(
      PopopxMeshBridgeAck.decode(
        PopopxMeshBridgeAck.WIRE_PREFIX + b64url("{\"acked_message_id\":\"$id\"}"),
      ),
    )
  }

  @Test
  fun remoteReceiverAutoSendsBridgeAckForPersistedCarrierWithLiveBeacon() = runBlocking {
    val vector = loadVector()
    val now = 1_800_000_000_000L
    val targetContactId = 10L
    val relayContactId = 12L
    val islandIdentity = assertNotNull(PopopxMeshIdentity.of(hexDecode(vector.getValue("island_priv_hex"))))
    val islandHex = islandIdentity.meshPublicKeyHex
    val inbox = PopopxSyntheticInboxStore.inMemory()
    val smpSent = CopyOnWriteArrayList<Pair<Long, String>>()
    val deleted = CopyOnWriteArrayList<Pair<Long, List<Long>>>()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      directContactIds = { setOf(relayContactId) },
      sendSmpText = { contactId, text ->
        smpSent += contactId to text
        listOf(9101L)
      },
      deleteInternal = { contactId, itemIds ->
        deleted += contactId to itemIds
        true
      },
      deliverInbound = { _, _ -> true },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      scope = scope,
      resolveBridgeSender = { sender -> if (sender == islandHex) targetContactId else null },
      syntheticInbox = inbox,
      offlineQueue = PopopxOfflineQueue.inMemory(),
    )
    try {
      val liveBeacon = replyBeacon(
        beaconId = "beacon-ack-live-0001",
        islandPub = islandIdentity.publicKey,
        expiresAt = now + 10_000L,
        relayAddress = "smp://relay.popopx.test",
        queueId = "queue-ack",
      )
      val opened = PopopxMeshBridgeOpened(
        text = "hello from island",
        senderPublicKey = islandIdentity.publicKey,
      )
      val messageId = "bridge-auto-ack-0001"
      val outcome = assertNotNull(
        runtime.receiveBridgeMessage(
          relayContactId = relayContactId,
          messageId = messageId,
          opened = opened,
          payload = PopopxReverseBridgePayload("hello from island", liveBeacon),
          now = now,
        ),
      )
      assertTrue(outcome.delivered)
      assertFalse(outcome.duplicate)
      assertEquals(targetContactId, outcome.targetContactId)
      assertTrue(inbox.contains(messageId))
      val sent = assertNotNull(smpSent.singleOrNull())
      assertEquals(relayContactId, sent.first)
      assertEquals(PopopxMeshBridgeAck.of(messageId)?.encodedText(), sent.second)
      val decodedAck = assertNotNull(PopopxMeshBridgeAck.decode(sent.second))
      assertEquals(messageId, decodedAck.ackedMessageId)
      assertEquals(1, decodedAck.v)
      assertEquals(listOf(relayContactId to listOf(9101L)), deleted.toList())

      val duplicate = assertNotNull(
        runtime.receiveBridgeMessage(
          relayContactId = relayContactId,
          messageId = messageId,
          opened = opened,
          payload = PopopxReverseBridgePayload("hello from island", liveBeacon),
          now = now + 1,
        ),
      )
      assertTrue(duplicate.duplicate)
      assertEquals(1, smpSent.size, "duplicate carrier must not send a second ack")

      val expiredId = "bridge-auto-ack-expired"
      val expired = assertNotNull(
        runtime.receiveBridgeMessage(
          relayContactId = relayContactId,
          messageId = expiredId,
          opened = opened,
          payload = PopopxReverseBridgePayload("expired beacon", liveBeacon.copy(expiresAt = now)),
          now = now,
        ),
      )
      assertTrue(expired.delivered)
      assertTrue(inbox.contains(expiredId))
      assertEquals(1, smpSent.size, "expired beacon must not emit an ack")

      val beaconlessId = "bridge-auto-ack-beaconless"
      val beaconless = assertNotNull(
        runtime.receiveBridgeMessage(
          relayContactId = relayContactId,
          messageId = beaconlessId,
          opened = opened,
          payload = PopopxReverseBridgePayload("no beacon", null),
          now = now,
        ),
      )
      assertTrue(beaconless.delivered)
      assertTrue(inbox.contains(beaconlessId))
      assertEquals(1, smpSent.size, "missing beacon must not emit an ack")
    } finally {
      scope.cancel()
    }
  }

  @Test
  fun bridgeAckRelayRejectsInvalidAndWhenNoIslandIsActive() = runBlocking {
    val now = 1_800_000_000_000L
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val engine = newEngine(fixedSecrets("b1".repeat(32)), DuplexMeshWire(mtu = 1024), { now })
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { engine },
      scope = scope,
      offlineQueue = PopopxOfflineQueue.inMemory(),
    )
    try {
      val valid = assertNotNull(PopopxMeshBridgeAck.of("no-active-island-msg")?.encodedText())
      assertFalse(runtime.handleInboundSmpBridgeAck(77L, "PPXBRG1_ACK:"))
      assertFalse(runtime.handleInboundSmpBridgeAck(77L, valid))
    } finally {
      engine.shutdown()
      scope.cancel()
    }
  }

  @Test
  fun relayForwardsBridgeAckOverBleAndIslandAdvancesSingleToDoubleCheck() = runBlocking {
    val vector = loadVector()
    val islandPrivHex = vector.getValue("island_priv_hex")
    val islandIdentity = assertNotNull(PopopxMeshIdentity.of(hexDecode(islandPrivHex)))
    val bridgeSeedHex = "b1".repeat(32)
    val bridgeIdentity = assertNotNull(PopopxMeshIdentity.of(hexDecode(bridgeSeedHex)))
    val islandHex = islandIdentity.meshPublicKeyHex
    val bridgeHex = bridgeIdentity.meshPublicKeyHex
    val beaconId = "beacon-ack-island-0001"
    val relayAddress = "smp://relay.popopx.test"
    val queueId = "queue-ack-island"
    val islandContactId = 7L
    val relayContactId = 77L
    val messageId = "offline-ack-island-0001"
    var now = 1_799_999_500_000L
    val wireBridge = DuplexMeshWire(mtu = 4096)
    val wireIsland = DuplexMeshWire(mtu = 4096)
    wireBridge.peer = wireIsland
    wireIsland.peer = wireBridge
    val deliverer = RecordingBridgeDeliverer()
    val bridgeService = PopopxMeshBridgeService(
      enabledProvider = { true },
      onlineProvider = { true },
      deliverer = deliverer,
    )
    val bridgeEngine = newEngine(fixedSecrets(bridgeSeedHex), wireBridge, { now }, bridgeService)
    val islandEngine = newEngine(fixedSecrets(islandPrivHex), wireIsland, { now }, bridgeService)
    assertEquals(bridgeHex, bridgeEngine.localMeshPublicKeyHex)
    assertEquals(islandHex, islandEngine.localMeshPublicKeyHex)

    val islandScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val islandAdvanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties()))
    assertTrue(islandAdvanced.setIsTrustedReverseBridge(bridgeHex, true))
    var islandNonceCounter = 0
    val islandBeacons = PopopxReverseIslandBeacons(
      nowMillis = { now },
      beaconIdGenerator = { beaconId },
      nonceGenerator = {
        islandNonceCounter += 1
        ByteArray(16) { index -> if (index == 0) islandNonceCounter.toByte() else 0x33 }
      },
      ttlSec = 1_800,
    )
    val islandHeader = PopopxMeshSMPDeliveryHeader(relayAddress, "peer-island", queueId)
    val ackRefreshed = CopyOnWriteArrayList<Pair<Long, String>>()
    val tempDir = Files.createTempDirectory("popopx-offline-bridge-ack").toFile()
    val ledgerFile = File(tempDir, PopopxOfflineQueue.FILE_NAME)
    val queue = PopopxOfflineQueue(fileURL = ledgerFile)
    val previousChatId = chatModel.chatId.value
    val previousChats = chatModel.chatsContext.chats.value.toList()
    val previousItems = chatModel.chatsContext.chatItems.value.toList()
    val contact = Contact.sampleData.copy(
      contactId = islandContactId,
      localDisplayName = "peer7",
      profile = LocalProfile.sampleData.copy(
        profileId = islandContactId,
        displayName = "peer7",
        fullName = "peer7",
      ),
    )
    val baseChat = Chat(
      remoteHostId = null,
      chatInfo = ChatInfo.Direct(contact),
      chatItems = emptyList(),
    )
    val islandRuntime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = islandBeacons,
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = islandAdvanced,
      nowMillis = { now },
      networkOnline = { false },
      trustedBridgeHeader = { meshHex -> if (meshHex == bridgeHex) islandHeader else null },
      sendSmpText = { _, _ -> emptyList() },
      deleteInternal = { _, _ -> false },
      deliverInbound = { _, _ -> true },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { islandEngine },
      scope = islandScope,
      offlineQueue = queue,
      onAckDelivered = { target, message ->
        ackRefreshed += target to message
        true
      },
    )
    val bridgeAdvanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties()))
    assertTrue(bridgeAdvanced.setAllowReverseBridgeForPeer(islandHex, true))
    val bridgeRegistry = PopopxReverseBridgeRegistry(
      allowPeer = { bridgeAdvanced.allowReverseBridgeForPeer(it) },
      nowMillis = { now },
    )
    val bridgeRuntime = PopopxReverseMeshRuntime(
      registry = bridgeRegistry,
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = bridgeAdvanced,
      nowMillis = { now },
      networkOnline = { true },
      sendSmpText = { _, _ -> emptyList() },
      deleteInternal = { _, _ -> false },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { bridgeEngine },
      scope = bridgeScope,
      offlineQueue = PopopxOfflineQueue.inMemory(),
    )

    suspend fun activeStatus(): CIStatus? = withContext(Dispatchers.Main) {
      chatModel.chatsContext.chatItems.value
        .firstOrNull { it.id == PopopxOfflineQueue.localItemIdFor(messageId) }
        ?.meta
        ?.itemStatus
    }

    try {
      withContext(Dispatchers.Main) {
        chatModel.chatsContext.chats.value.clear()
        chatModel.chatsContext.chats.value.add(baseChat)
        chatModel.chatsContext.chatItems.value.clear()
        chatModel.chatId.value = baseChat.chatInfo.id
      }
      PopopxOfflineMessaging.presentQueued(
        chat = baseChat,
        chatInfo = baseChat.chatInfo,
        text = "offline hello",
        messageId = messageId,
        localItemId = PopopxOfflineQueue.localItemIdFor(messageId),
        timestampMillis = now - 1_000L,
        pendingSmp = true,
        store = queue,
      )
      PopopxOfflineMessaging.markBleSent(
        messageId = messageId,
        viaBridge = true,
        nowMs = now,
        store = queue,
      )
      val single = assertIs<CIStatus.SndSent>(activeStatus())
      assertEquals(SndCIStatusProgress.Complete, single.sndProgress)
      assertEquals(
        MR.images.ic_check_filled,
        single.statusIcon(Color.Black, Color.Gray, Color.LightGray)?.first,
      )
      val beforeAck = assertNotNull(PopopxOfflineQueue(fileURL = ledgerFile).entry(messageId))
      assertEquals(PopopxOfflinePhase.SENT, beforeAck.phase)
      assertTrue(beforeAck.bleDelivered)
      assertFalse(beforeAck.pendingSmp)

      bridgeRuntime.attach(bridgeEngine)
      islandRuntime.attach(islandEngine)
      bridgeEngine.start("Bridge")
      islandEngine.start("Island")
      bridgeEngine.beginHandshake(islandEngine.localMeshPublicKeyHex)
      withTimeout(5_000) {
        while (
          bridgeEngine.meshPublicKeyHexForFingerprint(islandEngine.localMeshFingerprintHex) == null ||
          islandEngine.meshPublicKeyHexForFingerprint(bridgeEngine.localMeshFingerprintHex) == null
        ) {
          delay(10)
        }
      }
      assertEquals(1, islandRuntime.tickIsland())
      withTimeout(5_000) {
        while (bridgeRegistry.activeBeacon(beaconId) == null) delay(10)
      }
      assertEquals(listOf(islandHex), bridgeRegistry.activeIslands().map { it.islandMeshPubHex })
      assertTrue(bridgeRuntime.onBridgeForwarded(messageId, messageId, islandHex))

      val ackText = assertNotNull(PopopxMeshBridgeAck.of(messageId)?.encodedText())
      assertFalse(bridgeRuntime.handleInboundSmpBridgeAck(relayContactId, "PPXBRG1_ACK:bad"))
      assertTrue(bridgeRuntime.handleInboundSmpBridgeAck(relayContactId, ackText))
      withTimeout(5_000) {
        while (PopopxOfflineQueue(fileURL = ledgerFile).entry(messageId)?.phase != PopopxOfflinePhase.DELIVERED) {
          delay(10)
        }
      }
      withTimeout(5_000) {
        while (activeStatus() !is CIStatus.SndRcvd) delay(10)
      }
      val double = assertIs<CIStatus.SndRcvd>(activeStatus())
      assertEquals(MsgReceiptStatus.Ok, double.msgRcptStatus)
      assertEquals(SndCIStatusProgress.Complete, double.sndProgress)
      assertEquals(
        MR.images.ic_double_check,
        double.statusIcon(Color.Black, Color.Gray, Color.LightGray)?.first,
      )
      assertEquals(listOf(islandContactId to messageId), ackRefreshed.toList())
      assertTrue(messageId in islandRuntime.delivered.value)

      val reopened = PopopxOfflineQueue(fileURL = ledgerFile)
      val stored = assertNotNull(reopened.entry(messageId))
      assertEquals(PopopxOfflinePhase.DELIVERED, stored.phase)
      assertTrue(stored.bleDelivered)
      assertFalse(stored.pendingSmp)
      assertTrue(reopened.pendingSmpEntries(now + 60_000L).isEmpty())

      val reloadCtx = ChatModel.ChatsContext(null)
      apiLoadMessages(
        chatsCtx = reloadCtx,
        rhId = null,
        chatType = ChatType.Direct,
        apiId = islandContactId,
        pagination = ChatPagination.Initial(50),
        syntheticInbox = PopopxSyntheticInboxStore.inMemory(),
        offlineQueue = reopened,
        loadChat = { baseChat.copy(chatItems = emptyList()) to NavigationInfo() },
      )
      val reloaded = reloadCtx.chatItems.value.single()
      assertEquals(PopopxOfflineQueue.localItemIdFor(messageId), reloaded.id)
      val reloadedDouble = assertIs<CIStatus.SndRcvd>(reloaded.meta.itemStatus)
      assertEquals(MsgReceiptStatus.Ok, reloadedDouble.msgRcptStatus)
      assertEquals(SndCIStatusProgress.Complete, reloadedDouble.sndProgress)
    } finally {
      withContext(Dispatchers.Main) {
        chatModel.chatsContext.chats.value.clear()
        chatModel.chatsContext.chats.value.addAll(previousChats)
        chatModel.chatsContext.chatItems.value.clear()
        chatModel.chatsContext.chatItems.value.addAll(previousItems)
        chatModel.chatId.value = previousChatId
      }
      runCatching { bridgeEngine.stop() }
      runCatching { islandEngine.stop() }
      bridgeEngine.shutdown()
      islandEngine.shutdown()
      islandScope.cancel()
      bridgeScope.cancel()
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun reverseReplyImplicitlyAdvancesOnlyEarlierSentMessagesForSameContact() = runBlocking {
    val now = 1_800_000_000_000L
    val contactId = 7L
    val otherContactId = 8L
    val tempDir = Files.createTempDirectory("popopx-offline-implicit-reply").toFile()
    val ledgerFile = File(tempDir, PopopxOfflineQueue.FILE_NAME)
    val queue = PopopxOfflineQueue(fileURL = ledgerFile)
    val previousChatId = chatModel.chatId.value
    val previousChats = chatModel.chatsContext.chats.value.toList()
    val previousItems = chatModel.chatsContext.chatItems.value.toList()
    fun contact(id: Long): Contact = Contact.sampleData.copy(
      contactId = id,
      localDisplayName = "peer$id",
      profile = LocalProfile.sampleData.copy(
        profileId = id,
        displayName = "peer$id",
        fullName = "peer$id",
      ),
    )
    val chat = Chat(remoteHostId = null, chatInfo = ChatInfo.Direct(contact(contactId)), chatItems = emptyList())
    val otherChat = Chat(
      remoteHostId = null,
      chatInfo = ChatInfo.Direct(contact(otherContactId)),
      chatItems = emptyList(),
    )
    suspend fun present(targetChat: Chat, id: String, at: Long, sent: Boolean = true) {
      PopopxOfflineMessaging.presentQueued(
        chat = targetChat,
        chatInfo = targetChat.chatInfo,
        text = "hello $id",
        messageId = id,
        localItemId = PopopxOfflineQueue.localItemIdFor(id),
        timestampMillis = at,
        pendingSmp = true,
        store = queue,
      )
      if (sent) {
        PopopxOfflineMessaging.markBleSent(id, viaBridge = true, nowMs = at, store = queue)
      }
    }
    suspend fun activeStatus(id: String): CIStatus? = withContext(Dispatchers.Main) {
      chatModel.chatsContext.chatItems.value
        .firstOrNull { it.id == PopopxOfflineQueue.localItemIdFor(id) }
        ?.meta
        ?.itemStatus
    }
    try {
      withContext(Dispatchers.Main) {
        chatModel.chatsContext.chats.value.clear()
        chatModel.chatsContext.chats.value.add(chat)
        chatModel.chatsContext.chats.value.add(otherChat)
        chatModel.chatsContext.chatItems.value.clear()
        chatModel.chatId.value = chat.chatInfo.id
      }
      present(chat, "earlier-sent", now - 1_000L)
      present(chat, "same-time-sent", now)
      present(chat, "later-sent", now + 1_000L)
      present(chat, "earlier-queued", now - 2_000L, sent = false)
      present(otherChat, "other-contact-sent", now - 1_000L)

      assertEquals(
        1,
        PopopxOfflineMessaging.markPriorSentDelivered(
          contactId = contactId,
          replyAtMs = now,
          nowMs = now + 5L,
          store = queue,
        ),
      )
      val earlier = assertIs<CIStatus.SndRcvd>(activeStatus("earlier-sent"))
      assertEquals(MsgReceiptStatus.Ok, earlier.msgRcptStatus)
      assertEquals(SndCIStatusProgress.Complete, earlier.sndProgress)
      assertEquals(
        MR.images.ic_double_check,
        earlier.statusIcon(Color.Black, Color.Gray, Color.LightGray)?.first,
      )
      assertIs<CIStatus.SndQueued>(activeStatus("earlier-queued"))
      val sameTime = assertIs<CIStatus.SndSent>(activeStatus("same-time-sent"))
      assertEquals(SndCIStatusProgress.Complete, sameTime.sndProgress)
      val later = assertIs<CIStatus.SndSent>(activeStatus("later-sent"))
      assertEquals(SndCIStatusProgress.Complete, later.sndProgress)

      val reopened = PopopxOfflineQueue(fileURL = ledgerFile)
      assertEquals(PopopxOfflinePhase.DELIVERED, reopened.entry("earlier-sent")?.phase)
      assertEquals(PopopxOfflinePhase.QUEUED, reopened.entry("earlier-queued")?.phase)
      assertEquals(PopopxOfflinePhase.SENT, reopened.entry("same-time-sent")?.phase)
      assertEquals(PopopxOfflinePhase.SENT, reopened.entry("later-sent")?.phase)
      assertEquals(PopopxOfflinePhase.SENT, reopened.entry("other-contact-sent")?.phase)
      assertEquals(
        0,
        PopopxOfflineMessaging.markPriorSentDelivered(
          contactId = contactId,
          replyAtMs = now,
          nowMs = now + 10L,
          store = queue,
        ),
      )
    } finally {
      withContext(Dispatchers.Main) {
        chatModel.chatsContext.chats.value.clear()
        chatModel.chatsContext.chats.value.addAll(previousChats)
        chatModel.chatsContext.chatItems.value.clear()
        chatModel.chatsContext.chatItems.value.addAll(previousItems)
        chatModel.chatId.value = previousChatId
      }
      tempDir.deleteRecursively()
    }
  }

}
