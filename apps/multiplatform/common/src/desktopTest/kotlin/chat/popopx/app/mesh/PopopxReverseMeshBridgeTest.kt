package chat.popopx.app.mesh

import androidx.compose.ui.graphics.Color
import chat.popopx.common.mesh.PopopxBridgeIncomingChats
import chat.popopx.common.mesh.PopopxBridgeIncomingStatus
import chat.popopx.common.mesh.PopopxCarrierSqlResult
import chat.popopx.common.mesh.PopopxCarrierSqlExecutor
import chat.popopx.common.mesh.PopopxChatListLedger
import chat.popopx.common.mesh.PopopxChatListLedgerSnapshot
import chat.popopx.common.mesh.PopopxDirectMeshChat
import chat.popopx.common.mesh.PopopxDirectMeshBridgeAck
import chat.popopx.common.mesh.PopopxDirectMeshIngress
import chat.popopx.common.mesh.PopopxDualPathPolicy
import chat.popopx.common.mesh.PopopxMeshAdvancedSettings
import chat.popopx.common.mesh.PopopxAnonymousSMPHandler
import chat.popopx.common.mesh.PopopxAnonymousSMPTransport
import chat.popopx.common.mesh.PopopxAckBoundaryNormalizer
import chat.popopx.common.mesh.PopopxBlindRelayDeliveryRoute
import chat.popopx.common.mesh.PopopxBlindRelayHostBackend
import chat.popopx.common.mesh.PopopxBlindRelayInvitation
import chat.popopx.common.mesh.PopopxBlindRelayMintedQueue
import chat.popopx.common.mesh.PopopxBlindRelayProductionHost
import chat.popopx.common.mesh.PopopxMeshBlindRelayBridge
import chat.popopx.common.mesh.popopxIsStaleAnonymousRelayTarget
import chat.popopx.common.mesh.popopxRouteKnownRelayTarget
import chat.popopx.common.mesh.PopopxMeshBlindRelayGrantRecord
import chat.popopx.common.mesh.PopopxMeshBlindRelayIsland
import chat.popopx.common.mesh.PopopxMeshBlindRelayIslandReceiver
import chat.popopx.common.mesh.PopopxMeshBlindRelayRegistration
import chat.popopx.common.mesh.PopopxMeshBridgeIncomingChatRestore
import chat.popopx.common.mesh.PopopxMeshBridgeInboundRouting
import chat.popopx.common.mesh.PopopxMeshBridgeCarrier
import chat.popopx.common.mesh.PopopxMeshBridgeOpenedPayload
import chat.popopx.common.mesh.PopopxMeshReverseBeaconGrant
import chat.popopx.common.mesh.PopopxMeshReverseError
import chat.popopx.common.mesh.PopopxMeshReverseException
import chat.popopx.common.mesh.PopopxReverseReceiveOutcome
import chat.popopx.common.mesh.PopopxReverseReceivedMessage
import chat.popopx.common.mesh.PopopxMeshBindingStore
import chat.popopx.common.mesh.PopopxMeshBody
import chat.popopx.common.mesh.PopopxMeshBridgeAck
import chat.popopx.common.mesh.PopopxMeshBridgeContact
import chat.popopx.common.mesh.PopopxMeshBridgeCodec
import chat.popopx.common.mesh.PopopxMeshBridgeCrypto
import chat.popopx.common.mesh.PopopxMeshBridgeDeliveryReceipt
import chat.popopx.common.mesh.PopopxMeshBridgeReceiptOutcome
import chat.popopx.common.mesh.PopopxMeshBridgeReceiptSender
import chat.popopx.common.mesh.PopopxMeshSMPBridgeAttachment
import chat.popopx.common.mesh.PopopxMeshBridgeError
import chat.popopx.common.mesh.PopopxMeshBridgeHeaderBuilder
import chat.popopx.common.mesh.PopopxMeshBridgeProduction
import chat.popopx.common.mesh.PopopxMeshBridgeProductionDelivery
import chat.popopx.common.mesh.PopopxMeshBridgeEnvelope
import chat.popopx.common.mesh.PopopxMeshBridgeOpened
import chat.popopx.common.mesh.PopopxMeshBridgeService
import chat.popopx.common.mesh.PopopxMeshBridgedAck
import chat.popopx.common.mesh.PopopxMeshCarrierStore
import chat.popopx.common.mesh.PopopxMeshConfig
import chat.popopx.common.mesh.PopopxMeshContactLinkStore
import chat.popopx.common.mesh.PopopxMeshControlFrame
import chat.popopx.common.mesh.PopopxMeshIdentityExchange
import chat.popopx.common.mesh.PopopxMeshRelayContactsStore
import chat.popopx.common.mesh.PopopxMeshEngine
import chat.popopx.common.mesh.PopopxMeshBridgePayloadKind
import chat.popopx.common.mesh.PopopxMeshHopPolicy
import chat.popopx.common.mesh.PopopxMeshEnvelope
import chat.popopx.common.mesh.PopopxMeshEvent
import chat.popopx.common.mesh.PopopxMeshEventHub
import chat.popopx.common.mesh.PopopxMeshIdentity
import chat.popopx.common.mesh.PopopxMeshMessageType
import chat.popopx.common.mesh.PopopxMeshWireBinding
import chat.popopx.common.mesh.PopopxReverseMeshBeaconNack
import chat.popopx.common.mesh.PopopxReverseMeshEngineListener
import chat.popopx.common.mesh.PopopxMeshInbound
import chat.popopx.common.mesh.PopopxMeshPeerID
import chat.popopx.common.mesh.PopopxMeshSMPDeliveryHeader
import chat.popopx.common.mesh.PopopxMeshSecretStore
import chat.popopx.common.mesh.PopopxMessageRouter
import chat.popopx.common.mesh.PopopxOfflineMessaging
import chat.popopx.common.mesh.PopopxOfflinePhase
import chat.popopx.common.mesh.PopopxOfflineQueue
import chat.popopx.common.mesh.PopopxOfflineQueueEntry
import chat.popopx.common.mesh.PopopxOfflineQueueReconciler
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
import chat.popopx.common.model.ChatController
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.ChatPagination
import chat.popopx.common.model.ChatType
import chat.popopx.common.model.ConnStatus
import chat.popopx.common.model.Contact
import chat.popopx.common.model.CreatedConnLink
import chat.popopx.common.model.LocalProfile
import chat.popopx.common.model.MsgContent
import chat.popopx.common.model.MsgReceiptStatus
import chat.popopx.common.model.NavigationInfo
import chat.popopx.common.model.PendingContactConnection
import chat.popopx.common.model.SndCIStatusProgress
import chat.popopx.common.model.User
import chat.popopx.common.model.UserContactRequest
import chat.popopx.common.model.UserInfo
import chat.popopx.common.model.VersionRange
import chat.popopx.common.model.popopxChatLink
import chat.popopx.common.platform.chatModel
import chat.popopx.app.signal.RecordingTransport
import chat.popopx.app.signal.ScriptedGate
import chat.popopx.common.signal.PopopxSilentChatMask
import chat.popopx.common.signal.PopopxSilentSignalingRouter
import chat.popopx.common.signal.PopopxSignalTombstoneStore
import chat.popopx.common.signal.PopopxSysMarker
import chat.popopx.common.signal.popopxHidesSilentChat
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
    fullInvitationLink: String? = null,
  ): PopopxReverseReplyBeacon =
    PopopxReverseReplyBeacon(
      beaconId = beaconId,
      islandPub = islandPub,
      expiresAt = expiresAt,
      relayAddress = relayAddress,
      queueId = queueId,
      fullInvitationLink = fullInvitationLink,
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
      PopopxReverseMeshBridgeWire.GRANT_PREFIX,
      PopopxReverseMeshBridgeWire.NACK_PREFIX,
      PopopxMeshBridgeAck.WIRE_PREFIX,
      PopopxMeshWireBinding.WIRE_PREFIX,
    )
    assertEquals(expectedPrefixes, PopopxMeshCarrierStore.REVERSE_PREFIXES)
    val prefixHexes = listOf(
      "505058524556313A",
      "505058524556315F41434B3A",
      "505058524556315F5245473A",
      "505058524556315F5245475F41434B3A",
      "505058524556315F5245475F4E41434B3A",
      "505058425247315F41434B3A",
      "505058425247315F42494E443A",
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
          offlineQueue = PopopxOfflineQueue.inMemory(),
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
  fun reverseCarrierNeverUsesLinklessFriendChatAndFallsBackToAnonymous() = runBlocking {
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
    val anonymousDeliveries = CopyOnWriteArrayList<Pair<String, PopopxMeshSMPDeliveryHeader>>()
    val transport = PopopxAnonymousSMPTransport()
    transport.register(PopopxAnonymousSMPHandler { text, header ->
      anonymousDeliveries += text to header
      Result.success("relay-anon-linkless")
    })
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      // Link-bearing contacts only: chat 9430 is a live direct chat without a contactLink, so it is
      // absent from productionContacts() exactly like the revA15 linkless reply chat.
      contacts = { listOf(PopopxMeshBridgeContact(9431L, shortLink)) },
      directContactIds = { setOf(9430L) },
      sendSmpText = { contactId, text ->
        sent += contactId to text
        if (contactId == 9430L) listOf(701L) else emptyList()
      },
      deleteInternal = { contactId, itemIds ->
        deleted += contactId to itemIds
        true
      },
      anonymousTransport = transport,
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { responderEngine },
      scope = responderScope,
      offlineQueue = PopopxOfflineQueue.inMemory(),
    )

    try {
      assertTrue(runtime.observeReplyBeacon(9430L, beacon, now))
      assertTrue(runtime.hasActiveReplyBeacon(9430L, now))
      assertTrue(runtime.deliverReverseReply(9430L, "reverse-reply-linkless-1", "linkless reply"))
      assertEquals(
        listOf(9431L),
        sent.map { it.first },
        "the friend chat where the reply was typed must never be a carrier target",
      )
      val delivery = assertNotNull(anonymousDeliveries.singleOrNull())
      assertEquals(beacon.deliveryHeader, delivery.second)
      assertTrue(delivery.first.startsWith(PopopxReverseMeshBridgeWire.CARRIER_PREFIX))
      val carrier = assertNotNull(PopopxReverseMeshBridgeCodec.decodeCarrier(delivery.first))
      assertEquals("reverse-reply-linkless-1", carrier.messageId)
      assertEquals(beacon.beaconId, carrier.beaconId)
      assertEquals(0, runtime.pendingResponderCount())
      assertTrue(deleted.isEmpty())
    } finally {
      responderEngine.shutdown()
      responderScope.cancel()
    }
  }

  @Test
  fun reverseCarrierSkipsUnwritableRelayContactAndFallsBackToAnonymous() = runBlocking {
    val vector = loadVector()
    val now = 1_800_000_000_000L
    val relayLink = relayFullLink("d")
    val header = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(relayLink))
    val beacon = replyBeacon(
      beaconId = "beacon-dead-relay-1",
      islandPub = hexDecode(vector.getValue("island_pub_hex")),
      expiresAt = now + 10_000L,
      relayAddress = header.relayAddress,
      queueId = assertNotNull(header.queueID),
      fullInvitationLink = relayLink,
    )
    val responderEngine = newEngine(
      fixedSecrets(vector.getValue("sender_priv_hex")),
      DuplexMeshWire(mtu = 1024),
      { now },
    )
    val responderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val attempts = CopyOnWriteArrayList<Pair<Long, String>>()
    val deleted = CopyOnWriteArrayList<Pair<Long, List<Long>>>()
    val anonymousDeliveries = CopyOnWriteArrayList<Pair<String, PopopxMeshSMPDeliveryHeader>>()
    val transport = PopopxAnonymousSMPTransport()
    transport.register(PopopxAnonymousSMPHandler { text, deliveryHeader ->
      anonymousDeliveries += text to deliveryHeader
      Result.success("relay-anon-dead-relay")
    })
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      contacts = { listOf(PopopxMeshBridgeContact(9471L, relayLink)) },
      directContactIds = { setOf(9470L, 9471L) },
      sendSmpText = { contactId, text ->
        attempts += contactId to text
        listOf(861L)
      },
      isCarrierContactUsable = { false },
      deleteInternal = { contactId, itemIds ->
        deleted += contactId to itemIds
        true
      },
      anonymousTransport = transport,
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { responderEngine },
      scope = responderScope,
      offlineQueue = PopopxOfflineQueue.inMemory(),
    )

    try {
      assertTrue(runtime.observeReplyBeacon(9470L, beacon, now))
      assertTrue(runtime.deliverReverseReply(9470L, "reverse-dead-relay-1", "reply via anonymous"))
      assertTrue(attempts.isEmpty(), "unwritable relay contact must not report an optimistic send")
      val delivery = assertNotNull(anonymousDeliveries.singleOrNull())
      assertEquals(beacon.deliveryHeader, delivery.second)
      assertTrue(delivery.first.startsWith(PopopxReverseMeshBridgeWire.CARRIER_PREFIX))
      val carrier = assertNotNull(PopopxReverseMeshBridgeCodec.decodeCarrier(delivery.first))
      assertEquals("reverse-dead-relay-1", carrier.messageId)
      assertEquals(beacon.beaconId, carrier.beaconId)
      assertEquals(0, runtime.pendingResponderCount())
      assertTrue(deleted.isEmpty())
    } finally {
      responderEngine.shutdown()
      responderScope.cancel()
    }
  }

  @Test
  fun reverseCarrierNeverTriesBeaconCachedFriendChats() = runBlocking {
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
    val anonymousDeliveries = CopyOnWriteArrayList<Pair<String, PopopxMeshSMPDeliveryHeader>>()
    val transport = PopopxAnonymousSMPTransport()
    transport.register(PopopxAnonymousSMPHandler { text, header ->
      anonymousDeliveries += text to header
      Result.success("relay-anon-cached")
    })
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      contacts = { listOf(PopopxMeshBridgeContact(9451L, shortLink)) },
      directContactIds = { setOf(9450L) },
      sendSmpText = { contactId, text ->
        attempts += contactId to text
        if (contactId == 9452L) listOf(801L) else emptyList()
      },
      deleteInternal = { contactId, itemIds ->
        deleted += contactId to itemIds
        true
      },
      anonymousTransport = transport,
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { responderEngine },
      scope = responderScope,
      offlineQueue = PopopxOfflineQueue.inMemory(),
    )

    try {
      assertTrue(runtime.observeReplyBeacon(9450L, beacon, now))
      assertTrue(runtime.observeReplyBeacon(9452L, beacon, now))
      assertTrue(runtime.deliverReverseReply(9450L, "reverse-reply-linkless-2", "reply via cached contact"))
      assertEquals(
        listOf(9451L),
        attempts.map { it.first },
        "beacon-cached friend chats must never be tried as carrier targets",
      )
      val delivery = assertNotNull(anonymousDeliveries.singleOrNull())
      assertEquals(beacon.deliveryHeader, delivery.second)
      assertTrue(delivery.first.startsWith(PopopxReverseMeshBridgeWire.CARRIER_PREFIX))
      val carrier = assertNotNull(PopopxReverseMeshBridgeCodec.decodeCarrier(delivery.first))
      assertEquals("reverse-reply-linkless-2", carrier.messageId)
      assertEquals(beacon.beaconId, carrier.beaconId)
      assertEquals(0, runtime.pendingResponderCount())
      assertTrue(deleted.isEmpty())
    } finally {
      responderEngine.shutdown()
      responderScope.cancel()
    }
  }

  @Test
  fun reverseReplyFallsBackToAnonymousWithoutTargetingFriendChat() = runBlocking {
    val vector = loadVector()
    val now = 1_800_000_000_000L
    val beacon = replyBeacon(
      beaconId = "beacon-friend-fallback-1",
      islandPub = hexDecode(vector.getValue("island_pub_hex")),
      expiresAt = now + 10_000L,
      relayAddress = "smp://relay.popopx.test",
      queueId = "queue-friend-fallback",
    )
    val responderEngine = newEngine(
      fixedSecrets(vector.getValue("sender_priv_hex")),
      DuplexMeshWire(mtu = 1024),
      { now },
    )
    val responderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val sent = CopyOnWriteArrayList<Pair<Long, String>>()
    val anonymousDeliveries = CopyOnWriteArrayList<Pair<String, PopopxMeshSMPDeliveryHeader>>()
    val transport = PopopxAnonymousSMPTransport()
    transport.register(PopopxAnonymousSMPHandler { text, header ->
      anonymousDeliveries += text to header
      Result.success("relay-anon-friend")
    })
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      contacts = { emptyList() },
      directContactIds = { setOf(9460L) },
      sendSmpText = { contactId, text ->
        sent += contactId to text
        listOf(811L)
      },
      deleteInternal = { _, _ -> true },
      anonymousTransport = transport,
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { responderEngine },
      scope = responderScope,
      offlineQueue = PopopxOfflineQueue.inMemory(),
    )

    try {
      assertTrue(runtime.observeReplyBeacon(9460L, beacon, now))
      assertTrue(runtime.deliverReverseReply(9460L, "reverse-reply-friend-fallback-1", "friend reply"))
      assertTrue(sent.isEmpty(), "friend chat must never be used for the reverse carrier")
      val delivery = assertNotNull(anonymousDeliveries.singleOrNull())
      assertEquals(beacon.deliveryHeader, delivery.second)
      assertTrue(delivery.first.startsWith(PopopxReverseMeshBridgeWire.CARRIER_PREFIX))
      val carrier = assertNotNull(PopopxReverseMeshBridgeCodec.decodeCarrier(delivery.first))
      assertEquals("reverse-reply-friend-fallback-1", carrier.messageId)
      assertEquals(0, runtime.pendingResponderCount())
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
          offlineQueue = PopopxOfflineQueue.inMemory(),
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
          offlineQueue = PopopxOfflineQueue.inMemory(),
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
  fun bridgeAckRetryOnDuplicateAfterWritableRelay() = runBlocking {
    val now = 1_800_000_000_000L
    val relayLink = "https://relay.example/c#" + "E".repeat(43)
    val responderEngine = newEngine(fixedSecrets("a1".repeat(32)), DuplexMeshWire(mtu = 1024), { now })
    val peerAEngine = newEngine(fixedSecrets("b2".repeat(32)), DuplexMeshWire(mtu = 1024), { now })
    val peerAHex = peerAEngine.localMeshPublicKeyHex
    val beacon = replyBeacon(
      beaconId = "beacon-ack-retry-1",
      islandPub = peerAEngine.reverseIslandPublicKey(),
      expiresAt = now + 10_000L,
    )
    val messageId = "bridge-ack-retry-1"
    val body = "hello ack retry"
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
    val payload = assertNotNull(PopopxReverseMeshBridgeCodec.decodeBridgePayload(opened.text))

    val responderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val delivered = CopyOnWriteArrayList<Pair<Long, ChatItem>>()
    val attempts = CopyOnWriteArrayList<Pair<Long, String>>()
    val deleted = CopyOnWriteArrayList<Pair<Long, List<Long>>>()
    val anonymousDeliveries = CopyOnWriteArrayList<Pair<String, PopopxMeshSMPDeliveryHeader>>()
    val transport = PopopxAnonymousSMPTransport()
    transport.register(PopopxAnonymousSMPHandler { text, header ->
      anonymousDeliveries += text to header
      Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
    })
    var writableRelay = 0L
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      contacts = {
        listOf(
          PopopxMeshBridgeContact(9L, relayLink),
          PopopxMeshBridgeContact(10L, relayLink),
        )
      },
      directContactIds = { setOf(9L, 10L, 21L) },
      resolveBridgeSender = { hex -> if (hex == peerAHex) 21L else null },
      deliverInbound = { contactId, item ->
        delivered += contactId to item
        true
      },
      sendSmpText = { contactId, carrierText ->
        attempts += contactId to carrierText
        if (contactId == 10L) listOf(777L) else emptyList()
      },
      isCarrierContactUsable = { it == writableRelay },
      deleteInternal = { contactId, itemIds ->
        deleted += contactId to itemIds
        true
      },
      anonymousTransport = transport,
      relayContactsStore = PopopxMeshRelayContactsStore.inMemory(),
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { responderEngine },
      scope = responderScope,
      offlineQueue = PopopxOfflineQueue.inMemory(),
      syntheticInbox = PopopxSyntheticInboxStore.inMemory(),
    )
    PopopxBridgeIncomingChats.reset()
    try {
      val first = assertNotNull(
        runtime.receiveBridgeMessage(
          relayContactId = 9L,
          messageId = messageId,
          opened = opened,
          payload = payload,
          now = now,
        )
      )
      assertTrue(first.delivered)
      assertFalse(first.duplicate)
      assertEquals(21L, first.targetContactId)
      assertEquals(21L, delivered.single().first)
      assertTrue(attempts.isEmpty(), "unwritable relay must not be asked to carry the ack")
      val failedAnonymous = assertNotNull(anonymousDeliveries.singleOrNull())
      assertEquals(beacon.deliveryHeader, failedAnonymous.second)
      assertEquals(PopopxMeshBridgeAck.of(messageId)?.encodedText(), failedAnonymous.first)

      writableRelay = 10L
      val duplicate = assertNotNull(
        runtime.receiveBridgeMessage(
          relayContactId = 10L,
          messageId = messageId,
          opened = opened,
          payload = payload,
          now = now,
        )
      )
      assertTrue(duplicate.delivered)
      assertTrue(duplicate.duplicate)
      assertEquals(10L, duplicate.relayContactId)
      assertEquals(1, delivered.size, "duplicate carrier must not append another bubble")
      val ack = assertNotNull(PopopxMeshBridgeAck.of(messageId)?.encodedText())
      val sent = assertNotNull(attempts.singleOrNull())
      assertEquals(10L, sent.first)
      assertEquals(ack, sent.second)
      assertEquals(10L to listOf(777L), deleted.single())
      assertEquals(10L, PopopxBridgeIncomingChats.relayContact(21L))

      val again = assertNotNull(
        runtime.receiveBridgeMessage(
          relayContactId = 10L,
          messageId = messageId,
          opened = opened,
          payload = payload,
          now = now,
        )
      )
      assertTrue(again.duplicate)
      assertEquals(1, attempts.size, "acknowledged message must not resend the ack")
      assertEquals(1, deleted.size)
    } finally {
      PopopxBridgeIncomingChats.reset()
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
  fun knownFriendBridgeReplyUsesDeliveringRelayContact() = runBlocking {
    val now = 1_800_000_000_000L
    val relayLink = "https://relay.example/c#" + "G".repeat(43)
    val relayAddress = assertNotNull(PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(relayLink))
    val responderEngine = newEngine(fixedSecrets("c5".repeat(32)), DuplexMeshWire(mtu = 1024), { now })
    val peerAEngine = newEngine(fixedSecrets("d6".repeat(32)), DuplexMeshWire(mtu = 1024), { now })
    val peerAHex = peerAEngine.localMeshPublicKeyHex
    val peerAPub = peerAEngine.reverseIslandPublicKey()
    val beacon = replyBeacon(
      beaconId = "beacon-known-friend-1",
      islandPub = peerAPub,
      expiresAt = now + 10_000L,
      relayAddress = relayAddress,
      queueId = relayLink,
    )
    val messageId = "bridge-known-friend-1"
    val plaintext = assertNotNull(
      PopopxReverseMeshBridgeCodec.encodeBridgePayload(
        PopopxReverseBridgePayload(
          text = "known friend text",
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
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      contacts = { listOf(PopopxMeshBridgeContact(9L, relayLink)) },
      directContactIds = { setOf(9L, 5L) },
      resolveBridgeSender = { hex -> if (hex == peerAHex) 5L else null },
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
      relayContactsStore = PopopxMeshRelayContactsStore.inMemory(),
    )
    PopopxBridgeIncomingChats.reset()
    try {
      val outcome = assertNotNull(
        runtime.receiveBridgeMessage(
          relayContactId = 9L,
          messageId = messageId,
          opened = opened,
          payload = payload,
          now = now,
        )
      )
      assertTrue(outcome.delivered)
      assertFalse(outcome.standalone)
      assertEquals(5L, outcome.targetContactId)
      val routed = assertNotNull(delivered.singleOrNull())
      assertEquals(5L, routed.first, "known friend merge must keep the main chat target")
      assertEquals("known friend text", routed.second.meta.itemText)
      assertTrue(runtime.hasActiveReplyBeacon(5L, now))
      assertEquals(9L, PopopxBridgeIncomingChats.relayContact(5L))
      assertTrue(runtime.deliverReverseReply(5L, "reverse-reply-known-1", "known friend reply"))
      val sentPair = assertNotNull(attempts.singleOrNull())
      assertEquals(9L, sentPair.first, "known friend reply must use the relay that delivered the carrier")
      val carrier = assertNotNull(PopopxReverseMeshBridgeCodec.decodeCarrier(sentPair.second))
      assertEquals("reverse-reply-known-1", carrier.messageId)
      assertEquals(beacon.beaconId, carrier.beaconId)
    } finally {
      PopopxBridgeIncomingChats.reset()
      peerAEngine.shutdown()
      responderEngine.shutdown()
      responderScope.cancel()
    }
  }

  @Test
  fun reverseCarrierSkipsNonOwnerDeliveringRelayAndUsesAnonymousBeaconHeader() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    val relayLink = "https://relay.example/c#" + "K".repeat(43)
    val ownerFullLink = relayFullLink("m")
    val ownerHeader = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(ownerFullLink))
    val responderEngine = newEngine(fixedSecrets("c7".repeat(32)), DuplexMeshWire(mtu = 1024), { now })
    val peerAEngine = newEngine(fixedSecrets("d8".repeat(32)), DuplexMeshWire(mtu = 1024), { now })
    val peerAHex = peerAEngine.localMeshPublicKeyHex
    val peerAPub = peerAEngine.reverseIslandPublicKey()
    val beacon = replyBeacon(
      beaconId = "beacon-other-bridge-1",
      islandPub = peerAPub,
      expiresAt = now + 10_000L,
      relayAddress = ownerHeader.relayAddress,
      queueId = assertNotNull(ownerHeader.queueID),
      fullInvitationLink = ownerFullLink,
    )
    val messageId = "bridge-multi-bridge-1"
    val plaintext = assertNotNull(
      PopopxReverseMeshBridgeCodec.encodeBridgePayload(
        PopopxReverseBridgePayload(
          text = "multi bridge text",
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
    val attempts = CopyOnWriteArrayList<Pair<Long, String>>()
    val anonymousDeliveries = CopyOnWriteArrayList<Pair<String, PopopxMeshSMPDeliveryHeader>>()
    val transport = PopopxAnonymousSMPTransport()
    transport.register(PopopxAnonymousSMPHandler { text, deliveryHeader ->
      anonymousDeliveries += text to deliveryHeader
      Result.success("relay-anon-other-bridge")
    })
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      contacts = { listOf(PopopxMeshBridgeContact(5L, relayLink)) },
      directContactIds = { setOf(5L, 4L) },
      resolveBridgeSender = { hex -> if (hex == peerAHex) 4L else null },
      deliverInbound = { _, _ -> true },
      sendSmpText = { contactId, text ->
        attempts += contactId to text
        listOf(661L)
      },
      deleteInternal = { _, _ -> true },
      anonymousTransport = transport,
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { responderEngine },
      scope = responderScope,
      syntheticInbox = PopopxSyntheticInboxStore.inMemory(),
      offlineQueue = PopopxOfflineQueue.inMemory(),
      relayContactsStore = PopopxMeshRelayContactsStore.inMemory(),
    )
    PopopxBridgeIncomingChats.reset()
    try {
      val outcome = assertNotNull(
        runtime.receiveBridgeMessage(
          relayContactId = 5L,
          messageId = messageId,
          opened = opened,
          payload = payload,
          now = now,
        )
      )
      assertTrue(outcome.delivered)
      assertEquals(4L, outcome.targetContactId)
      val ackAttempt = assertNotNull(attempts.singleOrNull())
      assertEquals(5L, ackAttempt.first, "plain ACK still goes to the delivering relay")
      assertTrue(ackAttempt.second.startsWith(PopopxMeshBridgeAck.WIRE_PREFIX))
      attempts.clear()

      assertTrue(runtime.deliverReverseReply(4L, "reverse-reply-other-bridge-1", "reply via other bridge"))
      assertTrue(attempts.isEmpty(), "non-owner delivering relay must not receive a sealed carrier")
      val delivery = assertNotNull(anonymousDeliveries.singleOrNull())
      assertEquals(beacon.deliveryHeader, delivery.second)
      assertTrue(delivery.first.startsWith(PopopxReverseMeshBridgeWire.CARRIER_PREFIX))
      val carrier = assertNotNull(PopopxReverseMeshBridgeCodec.decodeCarrier(delivery.first))
      assertEquals("reverse-reply-other-bridge-1", carrier.messageId)
      assertEquals(beacon.beaconId, carrier.beaconId)
      assertEquals(0, runtime.pendingResponderCount())
    } finally {
      PopopxBridgeIncomingChats.reset()
      peerAEngine.shutdown()
      responderEngine.shutdown()
      responderScope.cancel()
    }
  }

  @Test
  fun reverseCarrierUsesBeaconOwnerContactOverNonOwnerDeliveringRelay() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    val relayLink = "https://relay.example/c#" + "L".repeat(43)
    val ownerLink = "https://relay.example/c#" + "M".repeat(43)
    val ownerRelay = assertNotNull(PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(ownerLink))
    val responderEngine = newEngine(fixedSecrets("c8".repeat(32)), DuplexMeshWire(mtu = 1024), { now })
    val peerAEngine = newEngine(fixedSecrets("d9".repeat(32)), DuplexMeshWire(mtu = 1024), { now })
    val peerAHex = peerAEngine.localMeshPublicKeyHex
    val peerAPub = peerAEngine.reverseIslandPublicKey()
    val beacon = replyBeacon(
      beaconId = "beacon-owner-match-1",
      islandPub = peerAPub,
      expiresAt = now + 10_000L,
      relayAddress = ownerRelay,
      queueId = ownerLink,
    )
    val messageId = "bridge-owner-match-1"
    val plaintext = assertNotNull(
      PopopxReverseMeshBridgeCodec.encodeBridgePayload(
        PopopxReverseBridgePayload(
          text = "owner match text",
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
    val attempts = CopyOnWriteArrayList<Pair<Long, String>>()
    val anonymousDeliveries = CopyOnWriteArrayList<Pair<String, PopopxMeshSMPDeliveryHeader>>()
    val transport = PopopxAnonymousSMPTransport()
    transport.register(PopopxAnonymousSMPHandler { text, deliveryHeader ->
      anonymousDeliveries += text to deliveryHeader
      Result.success("relay-anon-owner-match")
    })
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      contacts = {
        listOf(
          PopopxMeshBridgeContact(5L, relayLink),
          PopopxMeshBridgeContact(8L, ownerLink),
        )
      },
      directContactIds = { setOf(5L, 4L, 8L) },
      resolveBridgeSender = { hex -> if (hex == peerAHex) 4L else null },
      deliverInbound = { _, _ -> true },
      sendSmpText = { contactId, text ->
        attempts += contactId to text
        listOf(662L)
      },
      deleteInternal = { _, _ -> true },
      anonymousTransport = transport,
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { responderEngine },
      scope = responderScope,
      syntheticInbox = PopopxSyntheticInboxStore.inMemory(),
      offlineQueue = PopopxOfflineQueue.inMemory(),
      relayContactsStore = PopopxMeshRelayContactsStore.inMemory(),
    )
    PopopxBridgeIncomingChats.reset()
    try {
      val outcome = assertNotNull(
        runtime.receiveBridgeMessage(
          relayContactId = 5L,
          messageId = messageId,
          opened = opened,
          payload = payload,
          now = now,
        )
      )
      assertTrue(outcome.delivered)
      val ackAttempt = assertNotNull(attempts.singleOrNull())
      assertEquals(5L, ackAttempt.first)
      assertTrue(ackAttempt.second.startsWith(PopopxMeshBridgeAck.WIRE_PREFIX))
      attempts.clear()

      assertTrue(runtime.deliverReverseReply(4L, "reverse-reply-owner-match-1", "reply via owner"))
      val sentPair = assertNotNull(attempts.singleOrNull())
      assertEquals(8L, sentPair.first, "sealed carrier must go to the beacon owner contact")
      val carrier = assertNotNull(PopopxReverseMeshBridgeCodec.decodeCarrier(sentPair.second))
      assertEquals("reverse-reply-owner-match-1", carrier.messageId)
      assertEquals(beacon.beaconId, carrier.beaconId)
      assertTrue(anonymousDeliveries.isEmpty())
      assertEquals(1, runtime.pendingResponderCount())
    } finally {
      PopopxBridgeIncomingChats.reset()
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
      assertFalse(outcome.standalone)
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
  fun directRoutedBridgeCarrierPersistsAcrossColdLoaderReload() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    val tempDir = Files.createTempDirectory("popopx-direct-bridge-cold-reload").toFile()
    val ledgerFile = File(tempDir, PopopxSyntheticInboxStore.FILE_NAME)
    val contactId = 21L
    val relayContactId = 9L
    val sender = PopopxMeshIdentity.generate()
    val senderHex = sender.meshPublicKeyHex
    val messageId = "direct-bridge-cold-1"
    val body = "direct routed bridge body"
    val directContact = Contact.sampleData.copy(
      contactId = contactId,
      localDisplayName = "peerA",
      profile = LocalProfile.sampleData.copy(
        profileId = contactId,
        displayName = "peerA",
        fullName = "peerA",
      ),
    )
    val dbItem = ChatItem.getSampleData(
      id = 301L,
      dir = CIDirection.DirectRcv(),
      ts = Instant.fromEpochMilliseconds(now - 5_000L),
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
        deliverInbound = { _, _ -> true },
        dedup = PopopxSharedMessageDeduplicator.inMemory(),
        syntheticInbox = PopopxSyntheticInboxStore(fileURL = ledgerFile),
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
      assertFalse(outcome.standalone)
      assertEquals(contactId, outcome.targetContactId)

      val reopened = PopopxSyntheticInboxStore(fileURL = ledgerFile)
      val entry = assertNotNull(reopened.message(messageId))
      assertEquals(contactId, entry.routedContactId)
      assertEquals(messageId, entry.sharedMsgId)
      assertEquals(body, entry.text)

      val reloadCtx = ChatModel.ChatsContext(null)
      apiLoadMessages(
        chatsCtx = reloadCtx,
        rhId = null,
        chatType = ChatType.Direct,
        apiId = contactId,
        pagination = ChatPagination.Initial(50),
        syntheticInbox = reopened,
        loadChat = { directChat to NavigationInfo() },
      )
      val reloaded = reloadCtx.chatItems.value
      assertEquals(listOf(dbItem.id, entry.localItemId), reloaded.map { it.id })
      assertEquals(body, reloaded.last().meta.itemText)
      assertEquals(messageId, reloaded.last().meta.itemSharedMsgId)
      assertIs<CIStatus.RcvRead>(reloaded.last().meta.itemStatus)
      assertTrue(reopened.contains(messageId))

      val coldCtx = ChatModel.ChatsContext(null)
      apiLoadMessages(
        chatsCtx = coldCtx,
        rhId = null,
        chatType = ChatType.Direct,
        apiId = contactId,
        pagination = ChatPagination.Initial(50),
        syntheticInbox = PopopxSyntheticInboxStore(fileURL = ledgerFile),
        loadChat = { directChat.copy(chatItems = emptyList()) to NavigationInfo() },
      )
      val coldReloaded = coldCtx.chatItems.value
      assertEquals(listOf(entry.localItemId), coldReloaded.map { it.id })
      assertEquals(body, coldReloaded.single().meta.itemText)
      assertEquals(messageId, coldReloaded.single().meta.itemSharedMsgId)
    } finally {
      withContext(Dispatchers.Main) {
        chatModel.chatsContext.chats.value.removeAll { it.chatInfo.id == directChat.chatInfo.id }
        chatModel.chatId.value = previousChatId
      }
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun duplicateContactMainSmpCopyLeavesOriginalRoutedBubbleRestorable() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    val tempDir = Files.createTempDirectory("popopx-cross-contact-loader").toFile()
    val ledgerFile = File(tempDir, PopopxSyntheticInboxStore.FILE_NAME)
    val originalContactId = 21L
    val duplicateContactId = 33L
    val messageId = "shared-cross-loader-1"
    val body = "cross contact body"
    val originalContact = Contact.sampleData.copy(
      contactId = originalContactId,
      localDisplayName = "peerA",
      profile = LocalProfile.sampleData.copy(
        profileId = originalContactId,
        displayName = "peerA",
        fullName = "peerA",
      ),
    )
    val olderItem = ChatItem.getSampleData(
      id = 401L,
      dir = CIDirection.DirectRcv(),
      ts = Instant.fromEpochMilliseconds(now - 5_000L),
      text = "older",
      status = CIStatus.RcvRead(),
    )
    val originalChat = Chat(
      remoteHostId = null,
      chatInfo = ChatInfo.Direct(originalContact),
      chatItems = listOf(olderItem),
    )
    val previousChatId = chatModel.chatId.value
    try {
      val store = PopopxSyntheticInboxStore(fileURL = ledgerFile)
      val entry = PopopxSyntheticInboxMessage(
        localItemId = PopopxSyntheticInboxStore.itemIdFor(messageId),
        sharedMsgId = messageId,
        text = body,
        routedContactId = originalContactId,
        receivedAtMs = now,
        senderMeshPublicKeyHex = "AB".repeat(32),
      )
      assertTrue(store.append(entry))
      val dedup = PopopxSharedMessageDeduplicator.inMemory()
      assertTrue(dedup.claim(messageId))
      val result = PopopxSyntheticInboxReconciler.reconcileInboundSmpSharedId(
        sharedMsgId = messageId.uppercase(),
        inboundContactId = duplicateContactId,
        dedup = dedup,
        store = store,
      )
      assertFalse(result.claimed)
      assertTrue(result.synthetic)
      assertFalse(result.accept)
      assertTrue(result.suppressDuplicateInbound)
      assertTrue(result.crossContactRetained)
      assertFalse(result.shouldRemoveSyntheticRows)
      assertEquals(originalContactId, result.merge.targetContactId)

      val reopened = PopopxSyntheticInboxStore(fileURL = ledgerFile)
      assertTrue(reopened.contains(messageId))
      val ctx = ChatModel.ChatsContext(null)
      apiLoadMessages(
        chatsCtx = ctx,
        rhId = null,
        chatType = ChatType.Direct,
        apiId = originalContactId,
        pagination = ChatPagination.Initial(50),
        syntheticInbox = reopened,
        loadChat = { originalChat to NavigationInfo() },
      )
      val restored = ctx.chatItems.value
      assertEquals(listOf(olderItem.id, entry.localItemId), restored.map { it.id })
      assertEquals(body, restored.last().meta.itemText)
      assertEquals(messageId, restored.last().meta.itemSharedMsgId)

      val duplicateRestore = PopopxSyntheticInboxReconciler.restoreChatItems(
        store = reopened,
        contactId = duplicateContactId,
        existingItems = emptyList(),
      )
      assertTrue(duplicateRestore.isEmpty())
    } finally {
      withContext(Dispatchers.Main) {
        chatModel.chatsContext.chats.value.removeAll { it.chatInfo.id == originalChat.chatInfo.id }
        chatModel.chatId.value = previousChatId
      }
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
      assertFalse(merged.accept)
      assertTrue(merged.suppressDuplicateInbound)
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
  fun bridgeAckSkipsFriendChatAndUsesAnonymousHeaderWhenRelayUnavailable() = runBlocking {
    val vector = loadVector()
    val now = 1_800_000_000_000L
    val targetContactId = 9470L
    val relayContactId = 9471L
    val islandIdentity = assertNotNull(PopopxMeshIdentity.of(hexDecode(vector.getValue("island_priv_hex"))))
    val islandHex = islandIdentity.meshPublicKeyHex
    val inbox = PopopxSyntheticInboxStore.inMemory()
    val smpSent = CopyOnWriteArrayList<Pair<Long, String>>()
    val anonymousDeliveries = CopyOnWriteArrayList<Pair<String, PopopxMeshSMPDeliveryHeader>>()
    val transport = PopopxAnonymousSMPTransport()
    transport.register(PopopxAnonymousSMPHandler { text, header ->
      anonymousDeliveries += text to header
      Result.success("relay-anon-ack")
    })
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      directContactIds = { setOf(targetContactId) },
      sendSmpText = { contactId, text ->
        smpSent += contactId to text
        if (contactId == targetContactId) listOf(9102L) else emptyList()
      },
      deleteInternal = { _, _ -> true },
      deliverInbound = { _, _ -> true },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      scope = scope,
      resolveBridgeSender = { sender -> if (sender == islandHex) targetContactId else null },
      syntheticInbox = inbox,
      anonymousTransport = transport,
      offlineQueue = PopopxOfflineQueue.inMemory(),
      relayContactsStore = PopopxMeshRelayContactsStore(persists = false),
    )
    try {
      val liveBeacon = replyBeacon(
        beaconId = "beacon-ack-friend-0001",
        islandPub = islandIdentity.publicKey,
        expiresAt = now + 10_000L,
        relayAddress = "smp://relay.popopx.test",
        queueId = "queue-ack-friend",
      )
      val opened = PopopxMeshBridgeOpened(
        text = "hello friend",
        senderPublicKey = islandIdentity.publicKey,
      )
      val messageId = "bridge-friend-ack-0001"
      val outcome = assertNotNull(
        runtime.receiveBridgeMessage(
          relayContactId = relayContactId,
          messageId = messageId,
          opened = opened,
          payload = PopopxReverseBridgePayload("hello friend", liveBeacon),
          now = now,
        ),
      )
      assertTrue(outcome.delivered)
      assertEquals(targetContactId, outcome.targetContactId)
      assertFalse(outcome.standalone)
      assertEquals(
        listOf(relayContactId),
        smpSent.map { it.first },
        "the friend chat must never receive the bridge ack as a plain message",
      )
      val anonymous = assertNotNull(anonymousDeliveries.singleOrNull())
      assertEquals(liveBeacon.deliveryHeader, anonymous.second)
      assertTrue(anonymous.first.startsWith(PopopxMeshBridgeAck.WIRE_PREFIX))
      val decoded = assertNotNull(PopopxMeshBridgeAck.decode(anonymous.first))
      assertEquals(messageId, decoded.ackedMessageId)
      assertEquals(1, decoded.v)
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
    val cleanedTemps = CopyOnWriteArrayList<Pair<Long, String>>()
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
      cleanupBridgeTempContact = { contactId, reason ->
        cleanedTemps += contactId to reason
        true
      },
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
      assertTrue(cleanedTemps.isEmpty(), "rejected ack must not clean the temporary relay contact")
      assertTrue(bridgeRuntime.handleInboundSmpBridgeAck(relayContactId, "  $ackText ; fallback=1  "))
      withTimeout(5_000) {
        while (PopopxOfflineQueue(fileURL = ledgerFile).entry(messageId)?.phase != PopopxOfflinePhase.DELIVERED) {
          delay(10)
        }
      }
      withTimeout(5_000) {
        while (activeStatus() !is CIStatus.SndRcvd) delay(10)
      }
      assertEquals(listOf(relayContactId to "bridge_ack_forwarded"), cleanedTemps.toList())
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

  private fun identitySeed(first: Int): PopopxMeshIdentity =
    assertNotNull(PopopxMeshIdentity.of(ByteArray(32) { ((first + it) and 0xFF).toByte() }))

  private fun reverseErrorOf(result: Result<*>): PopopxMeshReverseError? =
    (result.exceptionOrNull() as? PopopxMeshReverseException)?.error

  private fun grantText(
    beaconId: String = "beacon-grant-0001",
    islandPub: String,
    replyBeaconJson: String,
    issuedAt: String? = "1800000000000",
    version: String? = "1",
  ): String {
    val parts = ArrayList<String>()
    parts += "\"beacon_id\":" + PopopxMeshEnvelope.jsonString(beaconId)
    parts += "\"island_pub\":" + PopopxMeshEnvelope.jsonString(islandPub)
    if (issuedAt != null) parts += "\"issued_at\":$issuedAt"
    parts += "\"reply_beacon\":$replyBeaconJson"
    if (version != null) parts += "\"v\":$version"
    val json = "{" + parts.joinToString(",") + "}"
    return PopopxMeshReverseBeaconGrant.WIRE_PREFIX + b64url(json)
  }

  @Test
  fun blindRelaySettingsGrantWireAndParserRejectsTamperedPayloads() {
    val defaults = PropertiesSettings(Properties())
    val advanced = PopopxMeshAdvancedSettings(defaults)
    val island = identitySeed(101)
    val stranger = island.meshPublicKeyHex
    assertTrue(advanced.allowAnonymousBlindRelay())
    assertFalse(advanced.allowAnonymousBridge(), "anonymous bridge stays off until Bluetooth mesh is enabled")
    assertFalse(advanced.admitsReverseBeaconRegistrant(stranger))
    advanced.enableAnonymousBlindRelayForMesh()
    assertTrue(advanced.allowAnonymousBridge(), "enabling mesh links anonymous bridge by default")
    assertTrue(advanced.admitsReverseBeaconRegistrant(stranger), "linked bridge admits an anonymous island")
    assertTrue(advanced.admitsReverseBeaconRegistrant(stranger.uppercase()))
    advanced.setAllowAnonymousBlindRelay(false)
    assertFalse(advanced.allowAnonymousBlindRelay())
    assertTrue(advanced.allowAnonymousBridge(), "bridge switch stays independently on")
    assertFalse(advanced.admitsReverseBeaconRegistrant(stranger), "explicit blind-relay opt-out refuses anonymous islands")
    advanced.enableAnonymousBlindRelayForMesh()
    assertFalse(advanced.allowAnonymousBlindRelay(), "explicit blind-relay opt-out survives mesh re-enable")
    advanced.setAllowAnonymousBlindRelay(true)
    assertTrue(advanced.admitsReverseBeaconRegistrant(stranger))
    advanced.setAllowAnonymousBridge(false)
    assertFalse(advanced.allowAnonymousBridge())
    assertFalse(advanced.admitsReverseBeaconRegistrant(stranger), "explicit bridge opt-out refuses anonymous islands")
    advanced.enableAnonymousBlindRelayForMesh()
    assertFalse(advanced.allowAnonymousBridge(), "explicit bridge opt-out survives mesh re-enable")
    advanced.setAllowAnonymousBlindRelay(false)
    assertFalse(advanced.allowAnonymousBlindRelay())
    assertFalse(advanced.admitsReverseBeaconRegistrant(stranger))
    advanced.setAllowReverseBridgeForPeer(stranger, true)
    assertTrue(advanced.admitsReverseBeaconRegistrant(stranger), "an explicit per-peer grant still wins")
    assertFalse(advanced.admitsReverseBeaconRegistrant(null))
    assertFalse(advanced.admitsReverseBeaconRegistrant(""))
    assertFalse(advanced.admitsReverseBeaconRegistrant("zz"))
    assertTrue(PopopxMeshAdvancedSettings.allowAnonymousBlindRelay(PropertiesSettings(Properties())))
    assertFalse(PopopxMeshAdvancedSettings.allowAnonymousBridge(PropertiesSettings(Properties())))
    assertFalse(PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant(
      stranger,
      PropertiesSettings(Properties()),
    ))
    val linked = PropertiesSettings(Properties()).also {
      PopopxMeshAdvancedSettings.enableAnonymousBlindRelayForMesh(it)
    }
    assertTrue(PopopxMeshAdvancedSettings.allowAnonymousBridge(linked))
    assertTrue(PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant(stranger, linked))
    assertFalse(PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant(
      stranger,
      linked.also {
        PopopxMeshAdvancedSettings.setAllowAnonymousBridge(false, it)
      },
    ))

    val now = 1_800_000_000_000L
    val beacon = PopopxReverseReplyBeacon(
      beaconId = "beacon-grant-0001",
      islandPub = island.publicKey,
      expiresAt = now + 600_000L,
      relayAddress = "smp://bridge.relay.invalid/queue-bridge",
      queueId = "queue-bridge",
    )
    val grant = assertNotNull(
      PopopxMeshReverseBeaconGrant.of("beacon-grant-0001", island.publicKey, beacon, now),
    )
    assertEquals(
      grant,
      assertNotNull(
        PopopxMeshReverseBeaconGrant(
          beaconId = "beacon-grant-0001",
          islandPublicKey = island.publicKey,
          replyBeacon = beacon,
          issuedAt = now,
        ),
      ),
    )
    assertEquals(1, grant.v)
    assertEquals("PPXREV1_REG_ACK:", PopopxMeshReverseBeaconGrant.WIRE_PREFIX)
    val payload = assertNotNull(grant.encodedPayload())
    val text = assertNotNull(grant.encodedText())
    assertEquals(PopopxMeshReverseBeaconGrant.WIRE_PREFIX + payload, text)
    assertTrue(text.encodeToByteArray().size <= PopopxReverseMeshBridgeLimits.MAX_GRANT_TEXT_BYTES)
    val rawJson = Base64.getUrlDecoder().decode(payload).decodeToString()
    val positions = listOf("\"beacon_id\"", "\"island_pub\"", "\"issued_at\"", "\"reply_beacon\"", "\"v\"")
      .map { rawJson.indexOf(it) }
    assertTrue(positions.all { it >= 0 })
    assertEquals(positions.sorted(), positions, "grant JSON keys must stay sorted")
    assertEquals(grant, PopopxMeshReverseBeaconGrant.parse(text).getOrNull())
    assertEquals(grant, PopopxMeshReverseBeaconGrant.decode(text))
    assertContentEquals(island.publicKey, assertNotNull(grant.islandPublicKey))
    assertEquals(beacon, grant.replyBeacon)
    assertTrue(grant.isStructurallyValid)
    assertTrue(grant.isValid(now))
    assertTrue(grant.isValid(now + PopopxReverseMeshBridgeLimits.CLOCK_SKEW_MS))
    assertFalse(grant.isValid(now + PopopxReverseMeshBridgeLimits.CLOCK_SKEW_MS + 1))
    assertFalse(grant.isValid(now - PopopxReverseMeshBridgeLimits.CLOCK_SKEW_MS - 1))

    val frame = PopopxMeshControlFrame.ReverseBeaconGrant(payload)
    assertEquals(text, frame.text)
    assertEquals(frame, PopopxMeshControlFrame.of(text))
    assertTrue(PopopxSysMarker.isSignalText(text))
    assertTrue(PopopxSysMarker.isSignalText(" \t$text\r\n"))

    val otherBeacon = beacon.copy(beaconId = "beacon-grant-0002")
    assertNull(PopopxMeshReverseBeaconGrant.of("beacon-grant-0001", island.publicKey, otherBeacon, now))
    assertNull(PopopxMeshReverseBeaconGrant.of("beacon-grant-0001", island.publicKey, beacon, 0))
    assertNull(PopopxMeshReverseBeaconGrant.of("beacon-grant-0001", ByteArray(8), beacon, now))

    val islandB64 = b64url(island.publicKey)
    val beaconJson = assertNotNull(PopopxReverseMeshBridgeCodec.encodeReplyBeacon(beacon))
    assertEquals(PopopxMeshReverseError.INVALID_PAYLOAD, reverseErrorOf(PopopxMeshReverseBeaconGrant.parse("nope")))
    assertEquals(
      PopopxMeshReverseError.INVALID_PAYLOAD,
      reverseErrorOf(PopopxMeshReverseBeaconGrant.parse(PopopxMeshReverseBeaconGrant.WIRE_PREFIX + "!!not-base64!!")),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_PAYLOAD,
      reverseErrorOf(PopopxMeshReverseBeaconGrant.parse(
        PopopxMeshReverseBeaconGrant.WIRE_PREFIX + b64url("{}"),
      )),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_PAYLOAD,
      reverseErrorOf(PopopxMeshReverseBeaconGrant.parse(
        PopopxMeshReverseBeaconGrant.WIRE_PREFIX + "A".repeat(PopopxReverseMeshBridgeLimits.MAX_GRANT_TEXT_BYTES),
      )),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_VERSION,
      reverseErrorOf(PopopxMeshReverseBeaconGrant.parse(
        grantText(islandPub = islandB64, replyBeaconJson = beaconJson, version = "2"),
      )),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_PAYLOAD,
      reverseErrorOf(PopopxMeshReverseBeaconGrant.parse(
        grantText(islandPub = islandB64, replyBeaconJson = beaconJson, version = null),
      )),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_BEACON_ID,
      reverseErrorOf(PopopxMeshReverseBeaconGrant.parse(
        grantText(beaconId = "short", islandPub = islandB64, replyBeaconJson = beaconJson),
      )),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_PUBLIC_KEY,
      reverseErrorOf(PopopxMeshReverseBeaconGrant.parse(
        grantText(islandPub = b64url(ByteArray(8) { 2 }), replyBeaconJson = beaconJson),
      )),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_REPLY_BEACON,
      reverseErrorOf(PopopxMeshReverseBeaconGrant.parse(
        grantText(
          islandPub = islandB64,
          replyBeaconJson = beaconJson.replace("beacon-grant-0001", "beacon-grant-0002"),
        ),
      )),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_PAYLOAD,
      reverseErrorOf(PopopxMeshReverseBeaconGrant.parse(
        grantText(islandPub = islandB64, replyBeaconJson = beaconJson, issuedAt = "0"),
      )),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_PAYLOAD,
      reverseErrorOf(PopopxMeshReverseBeaconGrant.parse(
        grantText(islandPub = islandB64, replyBeaconJson = beaconJson, issuedAt = null),
      )),
    )
  }

  @Test
  fun blindIslandLedgerRegistersRefreshesAcceptsGrantBoundsAndExpires() {
    val bridge = identitySeed(201)
    val otherBridge = identitySeed(251)
    val island = identitySeed(101)
    var now = 1_800_000_000_000L
    val ledger = PopopxMeshBlindRelayIsland(
      admissionProvider = { true },
      nowMillis = { now },
      beaconIDProvider = { "beacon-blind-0001" },
      nonceProvider = { ByteArray(16) { 0x33 } },
      ttlSeconds = 600,
    )
    assertNull(ledger.replyBeacon(bridge.meshPublicKeyHex, now))
    assertNull(ledger.latestReplyBeacon(now))
    val bundle = assertNotNull(
      ledger.prepareAnonymousRegistration(bridge.meshPublicKeyHex, island, ttlSec = 600, now = now).getOrNull(),
    )
    assertEquals("beacon-blind-0001", bundle.beaconId)
    assertEquals(bridge.meshPublicKeyHex, bundle.bridgeMeshPublicKeyHex)
    assertEquals(now, bundle.issuedAtMs)
    assertEquals(now + 600_000L, bundle.expiresAtMs)
    assertTrue(bundle.registrationText.startsWith("PPXREV1_REG:"))
    assertEquals("PPXREV1_REG:" + bundle.registrationPayload, bundle.registrationText)
    assertEquals(
      bundle.registrationText,
      PopopxMeshControlFrame.ReverseBeaconRegistration(bundle.registrationPayload).text,
    )
    assertEquals(bundle.registration, PopopxReverseMeshBridgeCodec.decodeRegistration(bundle.registrationText))
    assertFalse(ledger.shouldRegisterOrRefresh(bridge.meshPublicKeyHex, now))
    now += 299_000L
    assertFalse(ledger.shouldRegisterOrRefresh(bridge.meshPublicKeyHex, now))
    now += 1_000L
    assertTrue(ledger.shouldRegisterOrRefresh(bridge.meshPublicKeyHex, now))
    now = 1_800_000_000_000L
    assertEquals(
      PopopxMeshReverseError.UNAUTHORIZED_SENDER,
      reverseErrorOf(ledger.prepareAnonymousRegistration("zz", island, 600, now)),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_TTL,
      reverseErrorOf(ledger.prepareAnonymousRegistration(bridge.meshPublicKeyHex, island, 0, now)),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_TTL,
      reverseErrorOf(
        ledger.prepareAnonymousRegistration(
          bridge.meshPublicKeyHex,
          island,
          PopopxReverseMeshBridgeLimits.MAX_TTL_SEC + 1,
          now,
        ),
      ),
    )
    val beacon = PopopxReverseReplyBeacon(
      beaconId = bundle.beaconId,
      islandPub = island.publicKey,
      expiresAt = bundle.expiresAtMs,
      relayAddress = "smp://bridge.relay.invalid/queue-bridge",
      queueId = "queue-bridge",
    )
    val grant = assertNotNull(
      PopopxMeshReverseBeaconGrant.of(bundle.beaconId, island.publicKey, beacon, bundle.issuedAtMs),
    )
    val grantText = assertNotNull(grant.encodedText())
    val staleIssued = bundle.issuedAtMs - PopopxReverseMeshBridgeLimits.CLOCK_SKEW_MS - 1_000L
    val staleGrant = assertNotNull(
      PopopxMeshReverseBeaconGrant.of(bundle.beaconId, island.publicKey, beacon, staleIssued),
    )
    assertEquals(
      PopopxMeshReverseError.STALE_REGISTRATION,
      reverseErrorOf(ledger.acceptGrant(assertNotNull(staleGrant.encodedText()), bridge.meshPublicKeyHex, now)),
    )
    assertEquals(
      PopopxMeshReverseError.UNKNOWN_BEACON,
      reverseErrorOf(ledger.acceptGrant(grantText, otherBridge.meshPublicKeyHex, now)),
    )
    val foreignBeacon = beacon.copy(beaconId = "beacon-grant-9999")
    val foreignGrant = assertNotNull(
      PopopxMeshReverseBeaconGrant.of("beacon-grant-9999", island.publicKey, foreignBeacon, bundle.issuedAtMs),
    )
    assertEquals(
      PopopxMeshReverseError.UNKNOWN_BEACON,
      reverseErrorOf(ledger.acceptGrant(assertNotNull(foreignGrant.encodedText()), bridge.meshPublicKeyHex, now)),
    )
    val expiredBeacon = beacon.copy(expiresAt = bundle.issuedAtMs - 1)
    val expiredGrant = assertNotNull(
      PopopxMeshReverseBeaconGrant.of(bundle.beaconId, island.publicKey, expiredBeacon, bundle.issuedAtMs),
    )
    assertEquals(
      PopopxMeshReverseError.EXPIRED_BEACON,
      reverseErrorOf(ledger.acceptGrant(assertNotNull(expiredGrant.encodedText()), bridge.meshPublicKeyHex, now)),
    )
    assertEquals(beacon, ledger.acceptGrant(grantText, bridge.meshPublicKeyHex, now).getOrNull())
    assertEquals(beacon, ledger.replyBeacon(bridge.meshPublicKeyHex, now))
    assertEquals(beacon, ledger.latestReplyBeacon(now))
    val downlink = assertNotNull(
      ledger.validateDownlink(bundle.beaconId, island.publicKey, bridge.meshPublicKeyHex, now).getOrNull(),
    )
    assertEquals(beacon, downlink.replyBeacon)
    assertEquals(bridge.meshPublicKeyHex, downlink.bridgeMeshPublicKeyHex)
    assertEquals(
      PopopxMeshReverseError.UNAUTHORIZED_SENDER,
      reverseErrorOf(
        ledger.validateDownlink(bundle.beaconId, island.publicKey, otherBridge.meshPublicKeyHex, now),
      ),
    )
    assertEquals(
      PopopxMeshReverseError.UNKNOWN_BEACON,
      reverseErrorOf(
        ledger.validateDownlink(bundle.beaconId, otherBridge.publicKey, bridge.meshPublicKeyHex, now),
      ),
    )
    assertEquals(
      PopopxMeshReverseError.UNKNOWN_BEACON,
      reverseErrorOf(
        ledger.validateDownlink("beacon-unknown-0001", island.publicKey, bridge.meshPublicKeyHex, now),
      ),
    )
    now += 601_000L
    assertEquals(
      PopopxMeshReverseError.EXPIRED_BEACON,
      reverseErrorOf(ledger.validateDownlink(bundle.beaconId, island.publicKey, bridge.meshPublicKeyHex, now)),
    )
    assertEquals(0, ledger.count(now))
    assertNull(ledger.replyBeacon(bridge.meshPublicKeyHex, now))

    var boundedIndex = 0
    val bounded = PopopxMeshBlindRelayIsland(
      admissionProvider = { true },
      nowMillis = { now },
      beaconIDProvider = {
        boundedIndex += 1
        "beacon-max-000$boundedIndex"
      },
      nonceProvider = { ByteArray(16) { 0x34 } },
      ttlSeconds = 600,
      maxEntries = 2,
    )
    repeat(3) {
      assertNotNull(
        bounded.prepareAnonymousRegistration(bridge.meshPublicKeyHex, island, 600, now).getOrNull(),
      )
    }
    assertEquals(2, bounded.count(now))
    assertNotNull(
      bounded.validateDownlink("beacon-max-0003", island.publicKey, bridge.meshPublicKeyHex, now).getOrNull(),
    )
    bounded.discardBeacon("beacon-max-0003")
    assertEquals(
      PopopxMeshReverseError.UNKNOWN_BEACON,
      reverseErrorOf(bounded.validateDownlink("beacon-max-0003", island.publicKey, bridge.meshPublicKeyHex, now)),
    )
    bounded.reset()
    assertEquals(0, bounded.count(now))

    val closed = PopopxMeshBlindRelayIsland(
      admissionProvider = { false },
      nowMillis = { now },
      beaconIDProvider = { "beacon-closed-0001" },
      nonceProvider = { ByteArray(16) { 0x35 } },
    )
    assertEquals(
      PopopxMeshReverseError.UNAUTHORIZED_SENDER,
      reverseErrorOf(closed.prepareAnonymousRegistration(bridge.meshPublicKeyHex, island, 600, now)),
    )
    assertEquals(
      PopopxMeshReverseError.UNAUTHORIZED_SENDER,
      reverseErrorOf(closed.acceptGrant(grantText, bridge.meshPublicKeyHex, bundle.issuedAtMs)),
    )
    assertFalse(closed.shouldRegisterOrRefresh(bridge.meshPublicKeyHex, bundle.issuedAtMs))
  }

  @Test
  fun blindIslandPrefersNewestAcceptedGrantAcrossBridges() {
    val bridgeOne = identitySeed(201)
    val bridgeTwo = identitySeed(251)
    val island = identitySeed(101)
    val now = 1_800_000_000_000L
    val beaconIds = ArrayDeque(listOf("beacon-order-0001", "beacon-order-0002"))
    val ledger = PopopxMeshBlindRelayIsland(
      admissionProvider = { true },
      nowMillis = { now },
      beaconIDProvider = { beaconIds.removeFirst() },
      nonceProvider = { ByteArray(16) { 0x41 } },
    )
    val bundleOne = assertNotNull(
      ledger.prepareAnonymousRegistration(bridgeOne.meshPublicKeyHex, island, 600, now).getOrNull(),
    )
    val bundleTwo = assertNotNull(
      ledger.prepareAnonymousRegistration(bridgeTwo.meshPublicKeyHex, island, 600, now).getOrNull(),
    )
    val beaconOne = replyBeacon(
      beaconId = bundleOne.beaconId,
      islandPub = island.publicKey,
      expiresAt = now + 590_000L,
      relayAddress = "smp://bridge-one.relay.invalid/queue-one",
      queueId = "queue-one",
    )
    val beaconTwo = replyBeacon(
      beaconId = bundleTwo.beaconId,
      islandPub = island.publicKey,
      expiresAt = now + 589_000L,
      relayAddress = "smp://bridge-two.relay.invalid/queue-two",
      queueId = "queue-two",
    )
    val grantOne = assertNotNull(
      PopopxMeshReverseBeaconGrant.of(bundleOne.beaconId, island.publicKey, beaconOne, now),
    )
    val grantTwo = assertNotNull(
      PopopxMeshReverseBeaconGrant.of(bundleTwo.beaconId, island.publicKey, beaconTwo, now + 1L),
    )
    assertNotNull(
      ledger.acceptGrant(assertNotNull(grantOne.encodedText()), bridgeOne.meshPublicKeyHex, now + 1L).getOrNull(),
    )
    assertNotNull(
      ledger.acceptGrant(assertNotNull(grantTwo.encodedText()), bridgeTwo.meshPublicKeyHex, now + 2L).getOrNull(),
    )
    assertEquals(beaconTwo, ledger.replyBeacon(forBridgeMeshPublicKeyHex = null, now = now + 3L))
    assertEquals(beaconOne, ledger.replyBeacon(bridgeOne.meshPublicKeyHex, now + 3L))
    assertEquals(beaconTwo, ledger.replyBeacon(bridgeTwo.meshPublicKeyHex, now + 3L))
    assertEquals(beaconTwo, ledger.latestReplyBeacon(now + 3L))

    val regrantOne = assertNotNull(
      PopopxMeshReverseBeaconGrant.of(bundleOne.beaconId, island.publicKey, beaconOne, now + 3L),
    )
    assertNotNull(
      ledger.acceptGrant(assertNotNull(regrantOne.encodedText()), bridgeOne.meshPublicKeyHex, now + 4L).getOrNull(),
    )
    assertEquals(beaconOne, ledger.replyBeacon(forBridgeMeshPublicKeyHex = null, now = now + 5L))
  }

  @Test
  fun blindBridgeAdmitsUnknownIslandGrantsOwnReturnHeaderAndSharesTable() {
    val bridge = identitySeed(201)
    val island = identitySeed(101)
    val bridgeHeader = PopopxMeshSMPDeliveryHeader(
      relayAddress = "smp://bridge.relay.invalid/queue-bridge",
      recipientKey = "queue-bridge",
      queueID = "queue-bridge",
    )
    var now = 1_800_000_000_000L
    val ledger = PopopxMeshBlindRelayIsland(
      admissionProvider = { true },
      nowMillis = { now },
      beaconIDProvider = { "beacon-blind-0001" },
      nonceProvider = { ByteArray(16) { 0x61 } },
    )
    val bundle = assertNotNull(
      ledger.prepareAnonymousRegistration(bridge.meshPublicKeyHex, island, 600, now).getOrNull(),
    )
    val table = PopopxReverseBridgeRegistry(allowPeer = { true }, nowMillis = { now })
    val blindBridge = PopopxMeshBlindRelayBridge(table, nowMillis = { now })
    assertEquals(
      PopopxMeshReverseError.UNAUTHORIZED_SENDER,
      reverseErrorOf(
        blindBridge.registerIsland(bundle.registrationText, null, bridgeHeader, now),
      ),
    )
    val badHeader = PopopxMeshSMPDeliveryHeader("https://not-smp.invalid", "", null)
    assertEquals(
      PopopxMeshReverseError.INVALID_REPLY_BEACON,
      reverseErrorOf(
        blindBridge.registerIsland(bundle.registrationText, island.meshPublicKeyHex, badHeader, now),
      ),
    )
    val unresolvable = PopopxMeshSMPDeliveryHeader("smp://bridge.relay.invalid", "not-a-short-link", null)
    assertEquals(
      PopopxMeshReverseError.INVALID_REPLY_BEACON,
      reverseErrorOf(
        blindBridge.registerIsland(bundle.registrationText, island.meshPublicKeyHex, unresolvable, now),
      ),
    )
    assertEquals(0, blindBridge.count(now))
    assertEquals(0, table.beaconCount())

    val grant = assertNotNull(
      blindBridge.registerIsland(bundle.registrationText, island.meshPublicKeyHex, bridgeHeader, now).getOrNull(),
    )
    assertEquals(bundle.beaconId, grant.beaconId)
    assertEquals(island.publicKey.toList(), assertNotNull(grant.islandPublicKey).toList())
    assertEquals(bundle.beaconId, grant.replyBeacon.beaconId)
    assertEquals(bridgeHeader.relayAddress, grant.replyBeacon.relayAddress)
    assertEquals("queue-bridge", grant.replyBeacon.queueId)
    assertEquals(island.publicKey.toList(), grant.replyBeacon.islandPub.toList())
    assertEquals(bundle.expiresAtMs, grant.replyBeacon.expiresAt)
    assertEquals(now, grant.issuedAt)
    assertEquals(grant, PopopxMeshReverseBeaconGrant.decode(assertNotNull(grant.encodedText())))
    assertNotNull(table.activeBeaconForIsland(island.meshPublicKeyHex, now))
    assertEquals(1, blindBridge.count(now))
    val record = assertNotNull(blindBridge.issuedGrant(bundle.beaconId, now))
    assertEquals(grant.replyBeacon, record.replyBeacon)
    assertEquals(island.meshPublicKeyHex, record.islandMeshPublicKeyHex)
    assertNull(blindBridge.issuedGrant("beacon-other-0009", now))

    val derivedLedger = PopopxMeshBlindRelayIsland(
      admissionProvider = { true },
      nowMillis = { now },
      beaconIDProvider = { "beacon-blind-0002" },
      nonceProvider = { ByteArray(16) { 0x62 } },
    )
    val second = assertNotNull(
      derivedLedger.prepareAnonymousRegistration(bridge.meshPublicKeyHex, island, 600, now).getOrNull(),
    )
    val derivedHeader = PopopxMeshSMPDeliveryHeader(
      relayAddress = "smp://bridge.relay.invalid/queue-derived",
      recipientKey = "derived-key",
      queueID = null,
    )
    val derivedGrant = assertNotNull(
      blindBridge.registerIsland(second.registrationText, island.meshPublicKeyHex, derivedHeader, now).getOrNull(),
    )
    assertEquals("queue-derived", derivedGrant.replyBeacon.queueId)
    assertEquals("smp://bridge.relay.invalid/queue-derived", derivedGrant.replyBeacon.relayAddress)

    assertEquals(
      PopopxMeshReverseError.REPLAYED_NONCE,
      reverseErrorOf(blindBridge.registerIsland(bundle.registrationText, island.meshPublicKeyHex, bridgeHeader, now)),
    )
    now += 601_000L
    assertEquals(0, blindBridge.count(now))
    assertNull(blindBridge.issuedGrant(bundle.beaconId, now))
    assertNull(table.activeBeaconForIsland(island.meshPublicKeyHex, now))
  }

  @Test
  fun anonymousSmpTransportFailsClosedAndForwardsThroughHandler() = runBlocking<Unit> {
    val transport = PopopxAnonymousSMPTransport()
    val header = PopopxMeshSMPDeliveryHeader(
      relayAddress = "smp://remote.relay.invalid/queue-remote",
      recipientKey = "remote-key",
      queueID = "queue-remote",
    )
    val invalidHeader = PopopxMeshSMPDeliveryHeader("http://insecure.invalid", "", "")
    assertNull(transport.currentHandler())
    assertEquals(
      PopopxMeshBridgeError.InvalidDeliveryHeader,
      transport.deliver("PPXBRG1:payload", invalidHeader).exceptionOrNull(),
    )
    assertEquals(
      PopopxMeshBridgeError.InvalidEnvelope,
      transport.deliver("   ", header).exceptionOrNull(),
    )
    assertEquals(
      PopopxMeshBridgeError.InvalidEnvelope,
      transport.deliver("A".repeat(PopopxReverseMeshBridgeLimits.MAX_CARRIER_TEXT_BYTES + 1), header)
        .exceptionOrNull(),
    )
    assertEquals(
      PopopxMeshBridgeError.DeliveryUnavailable,
      transport.deliver("PPXBRG1:payload", header).exceptionOrNull(),
    )
    val deliveries = ArrayList<Pair<String, PopopxMeshSMPDeliveryHeader>>()
    transport.register(PopopxAnonymousSMPHandler { text, target ->
      deliveries += text to target
      Result.success("relay-ref-1")
    })
    assertEquals("relay-ref-1", transport.deliver("  PPXBRG1:payload  ", header).getOrNull())
    assertEquals("  PPXBRG1:payload  " to header, deliveries.single())
    val failing = PopopxAnonymousSMPTransport()
    failing.register(PopopxAnonymousSMPHandler { _, _ -> Result.failure(PopopxMeshBridgeError.RateLimited) })
    assertEquals(
      PopopxMeshBridgeError.RateLimited,
      failing.deliver("PPXBRG1:payload", header).exceptionOrNull(),
    )
    transport.register(null)
    assertNull(transport.currentHandler())
    assertEquals(
      PopopxMeshBridgeError.DeliveryUnavailable,
      transport.deliver("PPXBRG1:payload", header).exceptionOrNull(),
    )
  }


  @Test
  fun threeWayStrangerBlindRelayKeepsBothPeersStrangersToTheBridge() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    val islandIdentity = identitySeed(101)
    val remoteIdentity = identitySeed(151)
    val bridgeIdentity = identitySeed(201)
    val islandSeed = ByteArray(32) { ((101 + it) and 0xFF).toByte() }
    val remoteSeed = ByteArray(32) { ((151 + it) and 0xFF).toByte() }
    val bridgeSeed = ByteArray(32) { ((201 + it) and 0xFF).toByte() }
    val islandHex = islandIdentity.meshPublicKeyHex
    val bridgeHex = bridgeIdentity.meshPublicKeyHex
    val bridgeHeader = PopopxMeshSMPDeliveryHeader(
      relayAddress = "smp://bridge.relay.invalid/queue-bridge",
      recipientKey = "queue-bridge",
      queueID = "queue-bridge",
    )
    val remoteHeader = PopopxMeshSMPDeliveryHeader(
      relayAddress = "smp://remote.relay.invalid/queue-remote",
      recipientKey = "remote-key",
      queueID = "queue-remote",
    )
    val wireBridge = DuplexMeshWire(mtu = 4096)
    val wireIsland = DuplexMeshWire(mtu = 4096)
    wireBridge.peer = wireIsland
    wireIsland.peer = wireBridge
    val bridgeEngine = newEngine(fixedSecrets(hexEncode(bridgeSeed)), wireBridge, { now })
    val islandEngine = newEngine(fixedSecrets(hexEncode(islandSeed)), wireIsland, { now })
    val remoteEngine = newEngine(fixedSecrets(hexEncode(remoteSeed)), DuplexMeshWire(mtu = 1024), { now })
    assertEquals(islandHex, islandEngine.localMeshPublicKeyHex)
    assertEquals(bridgeHex, bridgeEngine.localMeshPublicKeyHex)
    assertEquals(remoteIdentity.meshPublicKeyHex, remoteEngine.localMeshPublicKeyHex)

    val islandAdvanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties()))
    islandAdvanced.setAllowAnonymousBridge(true)
    val bridgeAdvanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties()))
    bridgeAdvanced.setAllowAnonymousBridge(true)
    val bridgeRegistry = PopopxReverseBridgeRegistry(
      allowPeer = { bridgeAdvanced.admitsReverseBeaconRegistrant(it) },
      nowMillis = { now },
    )
    val transport = PopopxAnonymousSMPTransport()
    val deliveries = CopyOnWriteArrayList<Pair<String, PopopxMeshSMPDeliveryHeader>>()
    transport.register(PopopxAnonymousSMPHandler { text, header ->
      deliveries += text to header
      Result.success("relay-ref-${deliveries.size}")
    })
    val islandDelivered = CopyOnWriteArrayList<Pair<Long, ChatItem>>()
    val islandInbox = PopopxSyntheticInboxStore.inMemory()
    val islandQueue = PopopxOfflineQueue.inMemory()
    val islandContactId = 42L
    val scopeIsland = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val scopeBridge = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val scopeRemote = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val islandRuntime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      advanced = islandAdvanced,
      nowMillis = { now },
      networkOnline = { false },
      contacts = { emptyList() },
      directContactIds = { setOf(islandContactId) },
      contactForSenderKey = { key -> if (key.contentEquals(remoteIdentity.publicKey)) islandContactId else null },
      deliverInbound = { contactId, item ->
        islandDelivered += contactId to item
        true
      },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { islandEngine },
      scope = scopeIsland,
      syntheticInbox = islandInbox,
      offlineQueue = islandQueue,
    )
    var bridgeEnsureCalls = 0
    val bridgeRuntime = PopopxReverseMeshRuntime(
      registry = bridgeRegistry,
      advanced = bridgeAdvanced,
      nowMillis = { now },
      networkOnline = { true },
      contacts = { emptyList() },
      directContactIds = { emptySet() },
      ownReturnHeader = { bridgeHeader },
      anonymousTransport = transport,
      ensureBridgeIncomingChat = { _, _, _ ->
        bridgeEnsureCalls += 1
        null
      },
      deliverInbound = { _, _ -> false },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { bridgeEngine },
      scope = scopeBridge,
      offlineQueue = PopopxOfflineQueue.inMemory(),
    )
    val remoteDelivered = CopyOnWriteArrayList<Pair<Long, ChatItem>>()
    val remoteInbox = PopopxSyntheticInboxStore.inMemory()
    val syntheticId = assertNotNull(PopopxMeshBridgeInboundRouting.bridgeIncomingContactId(islandHex))
    val remoteRuntime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      contacts = { emptyList() },
      directContactIds = { emptySet() },
      resolveBridgeSender = { null },
      ensureBridgeIncomingChat = { hex, label, _ ->
        assertEquals(islandHex, hex)
        assertEquals(islandHex.take(8), label)
        syntheticId
      },
      deliverInbound = { contactId, item ->
        remoteDelivered += contactId to item
        true
      },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { remoteEngine },
      scope = scopeRemote,
      syntheticInbox = remoteInbox,
      anonymousTransport = transport,
      offlineQueue = PopopxOfflineQueue.inMemory(),
    )
    try {
      islandRuntime.attach(islandEngine)
      bridgeRuntime.attach(bridgeEngine)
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
        while (islandRuntime.outboundReplyBeacon(now) == null) delay(10)
      }
      val replyBeacon = assertNotNull(islandRuntime.outboundReplyBeacon(now))
      assertEquals(bridgeHeader.relayAddress, replyBeacon.relayAddress)
      assertEquals("queue-bridge", replyBeacon.queueId)
      assertContentEquals(islandIdentity.publicKey, replyBeacon.islandPub)
      val registered = assertNotNull(bridgeRegistry.activeBeaconForIsland(islandHex, now))
      assertEquals(islandHex, registered.islandMeshPubHex)
      assertEquals(1, bridgeRuntime.blindBridge.count(now))

      val upliftId = "blind-uplift-0001"
      val uplinkText = "hello from the island"
      val ciphertext = assertNotNull(
        PopopxMeshBridgeCrypto.sealPayload(
          upliftId,
          uplinkText,
          replyBeacon,
          islandIdentity,
          remoteIdentity.meshPublicKeyHex,
        ),
      )
      val envelope = PopopxMeshBridgeEnvelope(
        messageId = upliftId,
        packetId = upliftId,
        smpHeader = remoteHeader,
        ciphertext = ciphertext,
        payloadKind = PopopxMeshBridgePayloadKind.TEXT,
        localMeshOnly = false,
        hopTTL = PopopxMeshHopPolicy.defaultHopTTL,
        recipientMeshFingerprint = remoteIdentity.meshPublicKeyHex,
      )
      val carrier = assertNotNull(PopopxMeshBridgeCarrier.of(envelope))
      assertEquals(remoteIdentity.meshPublicKeyHex, carrier.recipientMeshFingerprint)
      assertEquals(remoteHeader, carrier.recipientDeliveryRoute)
      val carrierText = assertNotNull(carrier.encodedText())
      val decodedCarrier = assertNotNull(PopopxMeshBridgeCarrier.decode(carrierText))
      assertEquals(carrier, decodedCarrier)
      assertEquals(remoteHeader, decodedCarrier.recipientDeliveryRoute)
      val legacyCarrier = assertNotNull(PopopxMeshBridgeCarrier.of(upliftId, upliftId, ciphertext))
      val legacyDecoded = assertNotNull(PopopxMeshBridgeCarrier.decode(assertNotNull(legacyCarrier.encodedText())))
      assertNull(legacyDecoded.recipientMeshFingerprint)
      assertNull(legacyDecoded.recipientDeliveryRoute)
      assertNull(
        PopopxMeshBridgeCarrier.of(
          messageId = upliftId,
          ciphertext = ciphertext,
          recipientDeliveryRoute = PopopxMeshSMPDeliveryHeader("https://not-smp.invalid", "x", null),
        ),
      )
      assertNull(
        PopopxMeshBridgeCarrier.of(
          messageId = upliftId,
          ciphertext = ciphertext,
          recipientMeshFingerprint = "not-hex",
        ),
      )

      val bridgeDelivery = PopopxMeshBridgeProductionDelivery(
        enabled = { true },
        online = { true },
        contacts = { emptyList() },
        sendCarrier = { _, _ -> emptyList() },
        deleteInternal = { _, _ -> false },
        nowMillis = { now },
        anonymousTransport = transport,
      )
      val receipt = assertNotNull(bridgeDelivery.deliverBridgeEnvelope(envelope).getOrNull())
      assertEquals("relay-ref-1", receipt.relayReference)
      val forwarded = assertNotNull(deliveries.lastOrNull())
      assertEquals(remoteHeader, forwarded.second)
      assertEquals(carrierText, forwarded.first)
      assertEquals(0, bridgeEnsureCalls, "the bridge must never create a chat while forwarding a stranger")
      assertEquals(1, bridgeRuntime.blindBridge.count(now))

      val remoteCarrier = assertNotNull(PopopxMeshBridgeCarrier.decode(forwarded.first))
      val openedPayload = assertNotNull(
        PopopxMeshBridgeCrypto.openPayload(remoteCarrier.ciphertext, remoteCarrier.messageId, remoteIdentity),
      )
      assertEquals(uplinkText, openedPayload.text)
      assertEquals(replyBeacon, openedPayload.replyBeacon)
      assertEquals(islandHex, openedPayload.senderMeshPublicKeyHex)
      val target = PopopxMeshBridgeInboundRouting.target(openedPayload, 0L) { null }
      assertTrue(target.isBridgeIncoming)
      assertEquals(syntheticId, target.contactId)

      val outcome = assertNotNull(
        remoteRuntime.receiveBridgeMessage(
          relayContactId = 0L,
          messageId = upliftId,
          opened = PopopxMeshBridgeOpened(
            text = "",
            senderPublicKey = assertNotNull(openedPayload.senderPublicKey),
          ),
          payload = PopopxReverseBridgePayload(
            text = openedPayload.text,
            replyBeacon = openedPayload.replyBeacon,
            senderMeshPubKey = openedPayload.senderMeshPublicKeyHex,
            islandMeshPubKey = openedPayload.senderMeshPublicKeyHex,
          ),
          remoteHostId = 42L,
          now = now,
        ),
      )
      assertTrue(outcome.delivered)
      assertEquals(syntheticId, outcome.targetContactId)
      assertTrue(outcome.standalone)
      val routed = assertNotNull(remoteDelivered.singleOrNull())
      assertEquals(syntheticId, routed.first)
      assertEquals(uplinkText, routed.second.meta.itemText)
      val inboxEntry = assertNotNull(remoteInbox.message(upliftId))
      assertTrue(inboxEntry.isInbound)
      assertEquals(syntheticId, inboxEntry.routedContactId)
      val ackDelivery = assertNotNull(deliveries.lastOrNull())
      assertEquals(2, deliveries.size)
      assertEquals(bridgeHeader, ackDelivery.second)
      assertTrue(ackDelivery.first.startsWith(PopopxMeshBridgeAck.WIRE_PREFIX))
      val ack = assertNotNull(PopopxMeshBridgeAck.decode(ackDelivery.first))
      assertEquals(upliftId, ack.ackedMessageId)

      // The bridge relays the remote's anonymous receipt to the island over BLE; the island's
      // offline bubble advances to the double tick.
      assertTrue(bridgeRuntime.onBridgeForwarded(upliftId, upliftId, islandHex))
      assertTrue(
        islandQueue.append(
          PopopxOfflineQueueEntry(
            messageId = upliftId,
            contactId = islandContactId,
            text = uplinkText,
            localItemId = -55L,
            createdAtMs = now - 1_000L,
            updatedAtMs = now - 1_000L,
            phase = PopopxOfflinePhase.SENT,
            bleDelivered = true,
            pendingSmp = false,
          ),
        ),
      )
      assertTrue(bridgeRuntime.handleInboundSmpBridgeAck(0L, ackDelivery.first))
      withTimeout(5_000) {
        while (islandQueue.entry(upliftId)?.phase != PopopxOfflinePhase.DELIVERED || !islandRuntime.isAckDelivered(upliftId)) delay(10)
      }
      assertTrue(islandRuntime.isAckDelivered(upliftId))
      assertNotNull(bridgeRuntime.blindBridge.issuedGrant(replyBeacon.beaconId, now))

      val replyId = "blind-reply-0001"
      val replyText = "hi stranger, got it"
      assertTrue(remoteRuntime.deliverReverseReply(syntheticId, replyId, replyText))
      val replyDelivery = assertNotNull(deliveries.lastOrNull())
      assertEquals(3, deliveries.size)
      assertEquals(bridgeHeader, replyDelivery.second)
      assertTrue(replyDelivery.first.startsWith(PopopxReverseMeshBridgeWire.CARRIER_PREFIX))

      assertTrue(bridgeRuntime.handleInboundSmpCarrier(0L, replyDelivery.first))
      withTimeout(5_000) {
        while (islandDelivered.none { it.second.meta.itemText == replyText }) delay(10)
      }
      val islandReply = islandDelivered.first { it.second.meta.itemText == replyText }
      assertEquals(islandContactId, islandReply.first)
      assertEquals(replyId, islandReply.second.meta.itemSharedMsgId)
      val storedReply = assertNotNull(islandInbox.message(replyId))
      assertTrue(storedReply.isInbound)
      assertEquals(replyId, storedReply.sharedMsgId)
      assertEquals(replyText, storedReply.text)
      assertEquals(islandContactId, storedReply.routedContactId)
      assertEquals(remoteIdentity.meshPublicKeyHex, storedReply.senderMeshPublicKeyHex)
      assertTrue(PopopxBridgeIncomingChats.contactIdFor(islandHex) == syntheticId)

      val bridgeContacts = bridgeRegistry.activeIslands()
      assertEquals(1, bridgeContacts.size)
      assertEquals(islandHex, bridgeContacts.single().islandMeshPubHex)
      assertEquals(0, bridgeEnsureCalls)
    } finally {
      runCatching { islandEngine.stop() }
      runCatching { bridgeEngine.stop() }
      islandEngine.shutdown()
      bridgeEngine.shutdown()
      remoteEngine.shutdown()
      scopeIsland.cancel()
      scopeBridge.cancel()
      scopeRemote.cancel()
    }
  }

  @Test
  fun blindIslandReceiverVerifiesLedgerOpensAndDeduplicates() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    val island = identitySeed(101)
    val bridge = identitySeed(201)
    val ledger = PopopxMeshBlindRelayIsland(
      admissionProvider = { true },
      nowMillis = { now },
      beaconIDProvider = { "beacon-blind-recv-1" },
      nonceProvider = { ByteArray(16) { 0x71 } },
    )
    val bundle = assertNotNull(
      ledger.prepareAnonymousRegistration(bridge.meshPublicKeyHex, island, 600, now).getOrNull(),
    )
    val replyBeacon = PopopxReverseReplyBeacon(
      beaconId = bundle.beaconId,
      islandPub = island.publicKey,
      expiresAt = bundle.expiresAtMs,
      relayAddress = "smp://bridge.relay.invalid/queue-bridge",
      queueId = "queue-bridge",
    )
    val grant = assertNotNull(
      PopopxMeshReverseBeaconGrant.of(bundle.beaconId, island.publicKey, replyBeacon, now),
    )
    assertNotNull(ledger.acceptGrant(assertNotNull(grant.encodedText()), bridge.meshPublicKeyHex, now).getOrNull())
    val messageId = "blind-recv-msg-0001"
    val text = "sealed reply"
    val ciphertext = assertNotNull(
      PopopxReverseMeshBridgeCrypto.seal(
        messageId,
        bundle.beaconId,
        text,
        bridge,
        island.publicKey,
      ),
    )
    val carrierText = assertNotNull(
      PopopxReverseMeshBridgeCodec.encodeCarrier(
        PopopxReverseCarrier(
          beaconId = bundle.beaconId,
          messageId = messageId,
          packetId = messageId,
          ciphertext = ciphertext,
        ),
      ),
    )
    val received = CopyOnWriteArrayList<PopopxReverseReceivedMessage>()
    val receiver = PopopxMeshBlindRelayIslandReceiver(
      island = ledger,
      deduplicator = PopopxSharedMessageDeduplicator.inMemory(),
      identityProvider = { island },
      deliver = { message ->
        received += message
        true
      },
      nowMillis = { now },
      localIDProvider = { -9_100L },
    )
    val outcome = assertNotNull(receiver.receive(carrierText, bridge.meshPublicKeyHex, now).getOrNull())
    val delivered = assertIs<PopopxReverseReceiveOutcome.Delivered>(outcome)
    assertEquals(messageId, delivered.message.messageId)
    assertEquals(text, delivered.message.text)
    assertEquals(bundle.beaconId, delivered.message.beaconId)
    assertEquals(bridge.meshPublicKeyHex, delivered.message.senderMeshPublicKeyHex)
    val duplicate = assertIs<PopopxReverseReceiveOutcome.Duplicate>(
      assertNotNull(receiver.receive(carrierText, bridge.meshPublicKeyHex, now).getOrNull()),
    )
    assertEquals(messageId, duplicate.messageId)
    assertEquals(1, received.size)
    val badSender = receiver.receive(carrierText, identitySeed(251).meshPublicKeyHex, now)
    assertEquals(PopopxMeshReverseError.UNAUTHORIZED_SENDER, reverseErrorOf(badSender))
    val unknownBeacon = assertNotNull(
      PopopxReverseMeshBridgeCodec.encodeCarrier(
        PopopxReverseCarrier(
          beaconId = "beacon-unknown-0001",
          messageId = "unknown-msg",
          packetId = "unknown-msg",
          ciphertext = ciphertext,
        ),
      ),
    )
    assertEquals(
      PopopxMeshReverseError.UNKNOWN_BEACON,
      reverseErrorOf(receiver.receive(unknownBeacon, bridge.meshPublicKeyHex, now)),
    )
  }

  @Test
  fun islandPersistsInboundReverseReplyAndColdReloadsIt() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    val island = identitySeed(101)
    val bridge = identitySeed(201)
    val remote = identitySeed(151)
    val contactId = 21L
    val beaconId = "beacon-t1-0000001"
    val tempDir = Files.createTempDirectory("popopx-t1-inbox").toFile()
    val ledgerFile = File(tempDir, PopopxSyntheticInboxStore.FILE_NAME)
    val wire = DuplexMeshWire(mtu = 1024)
    val engine = newEngine(fixedSecrets(hexEncode(ByteArray(32) { ((101 + it) and 0xFF).toByte() })), wire, { now })
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val received = CopyOnWriteArrayList<Pair<Long, ChatItem>>()
    val store = PopopxSyntheticInboxStore(fileURL = ledgerFile)
    val ledger = PopopxMeshBlindRelayIsland(
      admissionProvider = { true },
      nowMillis = { now },
      beaconIDProvider = { beaconId },
      nonceProvider = { ByteArray(16) { 0x72 } },
    )
    val bundle = assertNotNull(
      ledger.prepareAnonymousRegistration(bridge.meshPublicKeyHex, island, 600, now).getOrNull(),
    )
    val replyBeacon = PopopxReverseReplyBeacon(
      beaconId = beaconId,
      islandPub = island.publicKey,
      expiresAt = bundle.expiresAtMs,
      relayAddress = "smp://bridge.relay.invalid/queue-bridge",
      queueId = "queue-bridge",
    )
    val grant = assertNotNull(PopopxMeshReverseBeaconGrant.of(beaconId, island.publicKey, replyBeacon, now))
    assertNotNull(ledger.acceptGrant(assertNotNull(grant.encodedText()), bridge.meshPublicKeyHex, now).getOrNull())
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      blindIsland = ledger,
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties()).also {
        PopopxMeshAdvancedSettings(it).setAllowAnonymousBridge(true)
      }),
      nowMillis = { now },
      networkOnline = { false },
      contactForSenderKey = { key -> if (key.contentEquals(remote.publicKey)) contactId else null },
      deliverInbound = { id, item ->
        received += id to item
        true
      },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { engine },
      scope = scope,
      syntheticInbox = store,
      offlineQueue = PopopxOfflineQueue.inMemory(),
    )
    try {
      val messageId = "t1-inbound-reply-0001"
      val text = "reply persisted from reverse carrier"
      val ciphertext = assertNotNull(
        PopopxReverseMeshBridgeCrypto.seal(messageId, beaconId, text, remote, island.publicKey),
      )
      val carrierText = assertNotNull(
        PopopxReverseMeshBridgeCodec.encodeCarrier(
          PopopxReverseCarrier(
            beaconId = beaconId,
            messageId = messageId,
            packetId = messageId,
            ciphertext = ciphertext,
          ),
        ),
      )
      assertTrue(runtime.onReverseCarrier(bridge.meshPublicKeyHex, messageId, carrierText, 1))
      val item = assertNotNull(received.singleOrNull())
      assertEquals(contactId, item.first)
      assertEquals(messageId, item.second.meta.itemSharedMsgId)
      val persisted = assertNotNull(store.message(messageId))
      assertTrue(persisted.isInbound)
      assertEquals(contactId, persisted.routedContactId)
      assertEquals(text, persisted.text)
      assertEquals(remote.meshPublicKeyHex, persisted.senderMeshPublicKeyHex)
      assertEquals(now, persisted.receivedAtMs)
      assertEquals(persisted.localItemId, item.second.id)
      assertEquals(1, store.markReadForContact(contactId, setOf(item.second.id)))
      assertTrue(assertNotNull(store.message(messageId)).read)
      val reopened = PopopxSyntheticInboxStore(fileURL = ledgerFile)
      assertEquals(messageId, assertNotNull(reopened.message(messageId)).sharedMsgId)
      val restored = PopopxSyntheticInboxReconciler.restoreChatItems(
        store = reopened,
        contactId = contactId,
        existingItems = emptyList(),
      )
      val restoredItem = assertNotNull(restored.singleOrNull())
      assertEquals(text, restoredItem.meta.itemText)
      assertEquals(messageId, restoredItem.meta.itemSharedMsgId)
      assertIs<CIStatus.RcvRead>(restoredItem.meta.itemStatus)
    } finally {
      engine.shutdown()
      scope.cancel()
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun islandDetectsInnerBridgeAckAdvancesDeliveryAndEmitsNoBubble() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    val island = identitySeed(101)
    val bridge = identitySeed(201)
    val contactId = 21L
    val beaconId = "beacon-t3-0000001"
    val messageId = "t3-message-0001"
    val wire = DuplexMeshWire(mtu = 1024)
    val engine = newEngine(fixedSecrets(hexEncode(ByteArray(32) { ((101 + it) and 0xFF).toByte() })), wire, { now })
    val queue = PopopxOfflineQueue.inMemory()
    assertTrue(
      queue.append(
        PopopxOfflineQueueEntry(
          messageId = messageId,
          contactId = contactId,
          text = "offline hello",
          localItemId = -61L,
          createdAtMs = now - 1_000L,
          updatedAtMs = now - 1_000L,
          phase = PopopxOfflinePhase.SENT,
          bleDelivered = true,
          pendingSmp = false,
        ),
      ),
    )
    val store = PopopxSyntheticInboxStore.inMemory()
    val deliveredInbound = CopyOnWriteArrayList<Pair<Long, ChatItem>>()
    var ackRefreshed = false
    val ledger = PopopxMeshBlindRelayIsland(
      admissionProvider = { true },
      nowMillis = { now },
      beaconIDProvider = { beaconId },
      nonceProvider = { ByteArray(16) { 0x73 } },
    )
    val bundle = assertNotNull(ledger.prepareAnonymousRegistration(bridge.meshPublicKeyHex, island, 600, now).getOrNull())
    val replyBeacon = PopopxReverseReplyBeacon(
      beaconId = beaconId,
      islandPub = island.publicKey,
      expiresAt = bundle.expiresAtMs,
      relayAddress = "smp://bridge.relay.invalid/queue-bridge",
      queueId = "queue-bridge",
    )
    val grant = assertNotNull(PopopxMeshReverseBeaconGrant.of(beaconId, island.publicKey, replyBeacon, now))
    assertNotNull(ledger.acceptGrant(assertNotNull(grant.encodedText()), bridge.meshPublicKeyHex, now).getOrNull())
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      blindIsland = ledger,
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties()).also {
        PopopxMeshAdvancedSettings(it).setAllowAnonymousBridge(true)
      }),
      nowMillis = { now },
      networkOnline = { false },
      contactForSenderKey = { contactId },
      deliverInbound = { id, item ->
        deliveredInbound += id to item
        true
      },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      engineProvider = { engine },
      scope = scope,
      syntheticInbox = store,
      offlineQueue = queue,
      onAckDelivered = { target, message ->
        if (target == contactId && message == messageId) ackRefreshed = true
        true
      },
    )
    try {
      val ackText = assertNotNull(PopopxMeshBridgeAck.of(messageId)?.encodedText())
      val carrierText = assertNotNull(
        PopopxReverseMeshBridgeCodec.encodeCarrier(
          PopopxReverseCarrier(
            beaconId = beaconId,
            messageId = "ack-carrier-0001",
            packetId = "ack-carrier-0001",
            ciphertext = assertNotNull(
              PopopxReverseMeshBridgeCrypto.seal("ack-carrier-0001", beaconId, ackText, bridge, island.publicKey),
            ),
          ),
        ),
      )
      assertTrue(runtime.onReverseCarrier(bridge.meshPublicKeyHex, "ack-carrier-0001", carrierText, 1))
      assertTrue(runtime.isAckDelivered(messageId))
      assertTrue(ackRefreshed)
      assertEquals(PopopxOfflinePhase.DELIVERED, assertNotNull(queue.entry(messageId)).phase)
      assertTrue(deliveredInbound.isEmpty(), "inner delivery receipt must not become a chat bubble")
      assertTrue(store.messages().isEmpty())
      assertTrue(runtime.onReverseCarrier(bridge.meshPublicKeyHex, "ack-carrier-0001", carrierText, 1))
      assertEquals(0, store.messages().size)
    } finally {
      engine.shutdown()
      scope.cancel()
    }
  }

  @Test
  fun standaloneSyntheticChatOutboundRowsSurviveColdRestoreAndMergeRules() {
    val tempDir = Files.createTempDirectory("popopx-synthetic-outbound").toFile()
    val file = File(tempDir, PopopxSyntheticInboxStore.FILE_NAME)
    try {
      val peerHex = identitySeed(101).meshPublicKeyHex
      val contactId = assertNotNull(PopopxMeshBridgeInboundRouting.bridgeIncomingContactId(peerHex))
      val store = PopopxSyntheticInboxStore(fileURL = file)
      val inbound = PopopxSyntheticInboxMessage(
        localItemId = -1_800_000_000_010L,
        sharedMsgId = "blind-inbound-0001",
        text = "hello from the island",
        routedContactId = contactId,
        receivedAtMs = 1_800_000_000_000L,
        senderMeshPublicKeyHex = peerHex,
      )
      assertTrue(store.append(inbound))
      val outbound = assertNotNull(
        PopopxSyntheticInboxMessage.outbound(
          contactId = contactId,
          senderMeshPublicKeyHex = peerHex.uppercase(),
          localItemId = 1_800_000_000_250L,
          messageId = "blind-reply-0001",
          text = "hi stranger, got it",
          sentAtMs = 1_800_000_000_250L,
        ),
      )
      assertTrue(outbound.isOutbound)
      assertFalse(outbound.isInbound)
      assertEquals(PopopxSyntheticInboxMessage.OUTBOUND_SENT, outbound.outboundStatus)
      assertEquals(peerHex, outbound.senderMeshPublicKeyHex)
      assertEquals(contactId, outbound.routedContactId)
      assertEquals(
        PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED,
        outbound.withOutboundStatus(PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED).outboundStatus,
      )
      assertTrue(store.append(outbound))
      assertNull(
        PopopxSyntheticInboxMessage.outbound(contactId, "zz", 1L, "x", "x", 1L),
      )
      assertNull(
        PopopxSyntheticInboxMessage.outbound(contactId, "", 1L, "x", "x", 1L),
      )

      val cold = PopopxSyntheticInboxStore(fileURL = file)
      assertEquals(2, cold.messages().size)
      val plan = PopopxMeshBridgeIncomingChatRestore.plan(cold.messages())
      val contact = assertNotNull(plan.contacts.singleOrNull())
      assertEquals(contactId, contact.contactId)
      assertEquals(peerHex, contact.senderMeshPublicKeyHex)
      assertEquals(listOf("blind-inbound-0001"), contact.inbound.map { it.sharedMsgId })
      assertEquals(listOf("blind-reply-0001"), contact.outbound.map { it.sharedMsgId })
      assertEquals(listOf("blind-inbound-0001", "blind-reply-0001"), contact.timeline.map { it.sharedMsgId })
      assertEquals(PopopxSyntheticInboxMessage.OUTBOUND_SENT, contact.outbound.single().outboundStatus)

      val mismatched = PopopxSyntheticInboxMessage(
        localItemId = -1_800_000_000_020L,
        sharedMsgId = "blind-mismatch-0001",
        text = "x",
        routedContactId = contactId + 1,
        receivedAtMs = 1_800_000_000_100L,
        senderMeshPublicKeyHex = peerHex,
      )
      assertTrue(PopopxMeshBridgeIncomingChatRestore.plan(listOf(mismatched)).contacts.isEmpty())

      assertTrue(cold.setOutboundStatus("blind-reply-0001", PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED))
      assertFalse(cold.setOutboundStatus("blind-reply-0001", PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED))
      assertFalse(cold.setOutboundStatus("blind-inbound-0001", PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED))
      assertFalse(cold.setOutboundStatus("unknown", PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED))
      assertFalse(cold.setOutboundStatus("   ", PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED))
      val afterAck = PopopxMeshBridgeIncomingChatRestore.plan(
        PopopxSyntheticInboxStore(fileURL = file).messages(),
      )
      assertEquals(
        PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED,
        afterAck.contacts.single().outbound.single().outboundStatus,
      )
      assertEquals(2, afterAck.contacts.single().timeline.size)

      val pending = PopopxSyntheticInboxReconciler.pendingRestore(
        messages = cold.messages(),
        contactId = contactId,
        existingSharedMessageIds = emptySet(),
      )
      assertEquals(listOf("blind-inbound-0001"), pending.map { it.sharedMsgId })
      val mergeOutbound = PopopxSyntheticInboxReconciler.mergeMainCopy(
        messageId = "blind-reply-0001",
        inboundContactId = contactId,
        store = cold,
      )
      assertFalse(mergeOutbound.matched)
      assertTrue(cold.contains("blind-reply-0001"))
      val mergeInbound = PopopxSyntheticInboxReconciler.mergeMainCopy(
        messageId = "blind-inbound-0001",
        inboundContactId = contactId,
        store = cold,
      )
      assertTrue(mergeInbound.matched)
      assertTrue(mergeInbound.shouldRemoveSyntheticRows)
      assertFalse(mergeInbound.crossContactRetained)
      assertFalse(mergeInbound.crossContactRetained)
      assertFalse(cold.contains("blind-inbound-0001"))
      assertTrue(cold.contains("blind-reply-0001"))
      val restored = PopopxSyntheticInboxReconciler.restoreChatItems(
        store = cold,
        contactId = contactId,
        existingItems = emptyList(),
        pruneExisting = false,
      )
      assertEquals(listOf("blind-reply-0001"), restored.map { it.meta.itemSharedMsgId })
      assertIs<CIStatus.SndRcvd>(restored.single().meta.itemStatus)
    } finally {
      tempDir.deleteRecursively()
    }

    val legacyDir = Files.createTempDirectory("popopx-synthetic-legacy").toFile()
    try {
      val legacyFile = File(legacyDir, PopopxSyntheticInboxStore.FILE_NAME)
      val json = """{"schemaVersion":1,"messages":[{"local_item_id":-7,"shared_msg_id":"legacy-0001","text":"old row","routed_contact":9000000001,"received_at_ms":1800000000000,"sender_mesh_pub_key":"7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a7a"}]}"""
      legacyFile.writeText(json)
      val decoded = PopopxSyntheticInboxStore(fileURL = legacyFile).messages().single()
      assertTrue(decoded.isInbound)
      assertFalse(decoded.isOutbound)
      assertNull(decoded.outboundStatus)
      assertEquals(9_000_000_001L, decoded.routedContactId)
      assertEquals("7a".repeat(32), decoded.senderMeshPublicKeyHex)
    } finally {
      legacyDir.deleteRecursively()
    }
  }


  @Test
  fun recipientRouteFingerprintWireFieldsStayOptionalAndLegacyBytesRemainExact() {
    val bridge = identitySeed(201)
    val remote = identitySeed(151)
    val header = PopopxMeshSMPDeliveryHeader(
      relayAddress = "smp://remote.relay.invalid/queue-remote",
      recipientKey = "remote-key",
      queueID = "queue-remote",
    )
    val ciphertext = byteArrayOf(1, 2, 3, 4)
    val messageId = "route-wire-0001"
    val legacyEnvelope = PopopxMeshBridgeEnvelope(
      messageId = messageId,
      packetId = messageId,
      smpHeader = header,
      ciphertext = ciphertext,
    )
    val withFp = legacyEnvelope.copy(recipientMeshFingerprint = remote.meshPublicKeyHex)
    val legacyBytes = assertNotNull(PopopxMeshBridgeCodec.encode(legacyEnvelope))
    val withFpBytes = assertNotNull(PopopxMeshBridgeCodec.encode(withFp))
    val legacyJson = legacyBytes.decodeToString()
    val withFpJson = withFpBytes.decodeToString()
    assertFalse(legacyJson.contains("recipient_mesh_fp"))
    assertTrue(withFpJson.contains("\"recipient_mesh_fp\":\"${remote.meshPublicKeyHex}\""))
    assertEquals(legacyEnvelope, PopopxMeshBridgeCodec.decode(legacyBytes))
    assertEquals(withFp, PopopxMeshBridgeCodec.decode(withFpBytes))

    val legacyAttachment = PopopxMeshSMPBridgeAttachment(
      smpHeader = header,
      ciphertext = ciphertext,
    )
    val withFpAttachment = PopopxMeshSMPBridgeAttachment(
      smpHeader = header,
      ciphertext = ciphertext,
      recipientMeshFingerprint = remote.meshPublicKeyHex,
    )
    val legacyMeshEnvelope = PopopxMeshEnvelope.text(
      id = messageId,
      body = "hello",
      smpBridge = legacyAttachment,
    )
    val fpMeshEnvelope = PopopxMeshEnvelope.text(
      id = messageId,
      body = "hello",
      smpBridge = withFpAttachment,
    )
    val legacyMeshJson = PopopxMeshEnvelope.encode(legacyMeshEnvelope).decodeToString()
    val fpMeshJson = PopopxMeshEnvelope.encode(fpMeshEnvelope).decodeToString()
    assertFalse(legacyMeshJson.contains("recipient_mesh_fp"))
    assertTrue(fpMeshJson.contains("\"recipient_mesh_fp\":\"${remote.meshPublicKeyHex}\""))
    assertTrue(
      fpMeshJson.indexOf("\"payload_kind\"") < fpMeshJson.indexOf("\"recipient_mesh_fp\"") &&
        fpMeshJson.indexOf("\"recipient_mesh_fp\"") < fpMeshJson.indexOf("\"smp_header\""),
    )
    assertEquals(legacyMeshEnvelope, PopopxMeshEnvelope.decode(legacyMeshJson))
    assertEquals(fpMeshEnvelope, PopopxMeshEnvelope.decode(fpMeshJson))

    val legacyCarrier = assertNotNull(PopopxMeshBridgeCarrier.of(messageId, messageId, ciphertext))
    val legacyCarrierJson = String(
      Base64.getUrlDecoder().decode(assertNotNull(legacyCarrier.encodedText()).removePrefix("PPXBRG1:")),
    )
    assertFalse(legacyCarrierJson.contains("recipient_"))
    val routeCarrier = assertNotNull(
      PopopxMeshBridgeCarrier.of(
        messageId = messageId,
        packetId = messageId,
        ciphertext = ciphertext,
        recipientMeshFingerprint = remote.meshPublicKeyHex.uppercase(),
        recipientDeliveryRoute = header,
      ),
    )
    assertEquals(remote.meshPublicKeyHex, routeCarrier.recipientMeshFingerprint)
    val text = assertNotNull(routeCarrier.encodedText())
    val json = String(Base64.getUrlDecoder().decode(text.removePrefix("PPXBRG1:")))
    assertTrue(
      json.contains(
        "\"recipient_delivery_route\":{\"queue_id\":\"queue-remote\",\"recipient_key\":\"remote-key\"," +
          "\"relay_address\":" + PopopxMeshEnvelope.jsonString(header.relayAddress) + "}",
      ),
    )
    assertTrue(json.contains("\"recipient_mesh_fp\":\"${remote.meshPublicKeyHex}\""))
    assertTrue(
      json.indexOf("\"recipient_delivery_route\"") < json.indexOf("\"recipient_mesh_fp\"") &&
        json.indexOf("\"recipient_mesh_fp\"") < json.indexOf("\"v\""),
    )
    assertEquals(routeCarrier, PopopxMeshBridgeCarrier.decode(text))

    val carrier = assertNotNull(PopopxMeshBridgeCarrier.of(messageId, messageId, ciphertext))
    val now = 1_800_000_000_000L
    val replyBeacon = PopopxReverseReplyBeacon(
      beaconId = "beacon-grant-0001",
      islandPub = bridge.publicKey,
      expiresAt = now + 10_000L,
      relayAddress = header.relayAddress,
      queueId = "queue-remote",
    )
    val receipt = assertNotNull(PopopxMeshBridgeDeliveryReceipt.of(carrier, replyBeacon, now))
    assertEquals(receipt, PopopxMeshBridgeDeliveryReceipt(carrier, replyBeacon, now))
    assertEquals(messageId, receipt.ack.ackedMessageId)
    assertEquals(replyBeacon.deliveryHeader, receipt.deliveryHeader)
    val sent = ArrayList<Pair<String, Long>>()
    val cleaned = ArrayList<Pair<Long, List<Long>>>()
    val outcome = runBlocking {
      PopopxMeshBridgeReceiptSender.send(
        carrier = carrier,
        replyBeacon = replyBeacon,
        fallbackRelayContactId = null,
        now = now,
        resolveContactId = { null },
        send = { _, _ -> error("no relay contact") },
        cleanup = { _, _ -> },
      )
    }
    assertIs<PopopxMeshBridgeReceiptOutcome.NoRelayContact>(outcome)
    val sentOutcome = runBlocking {
      PopopxMeshBridgeReceiptSender.send(
        carrier = carrier,
        replyBeacon = replyBeacon,
        fallbackRelayContactId = null,
        now = now,
        resolveContactId = { 18L },
        send = { text, contact ->
          sent += text to contact
          listOf(71L)
        },
        cleanup = { contact, ids -> cleaned += contact to ids },
      )
    }
    assertIs<PopopxMeshBridgeReceiptOutcome.Sent>(sentOutcome)
    assertEquals(receipt.ackText, sent.single().first)
    assertEquals(18L, sent.single().second)
    assertEquals(18L to listOf(71L), cleaned.single())
  }

  private data class BlindLegCleanup(
    val fullLink: String,
    val shortLink: String?,
    val connectionId: Long?,
    val contactId: Long?,
  )

  private class FakeBlindRelayBackend : PopopxBlindRelayHostBackend {
    val invitations = ArrayDeque<PopopxBlindRelayInvitation>()
    var connectConnectionId: Long? = 811L
    var awaitContactId: Long? = 912L
    var awaitDelayMillis: Long = 0L
    var sendItems: List<Long> = listOf(1201L, 1202L)
    var sendError: Throwable? = null
    var publishError: Throwable? = null
    var internalCleanupResult: Boolean = true
    var deleteContactResult: Boolean = true
    var deleteConnectionResult: Boolean = true
    var cleanupLegResult: Boolean = true
    var onPublish: suspend (Long) -> Unit = {}
    var onAwait: suspend (Long, String, Long) -> Unit = { _, _, _ -> }
    var onAwaitPrepared: suspend (Long, Long) -> Unit = { _, _ -> }
    var onSend: suspend (Long, String) -> Unit = { _, _ -> }
    var onDeleteInternal: suspend (Long, List<Long>) -> Unit = { _, _ -> }
    val calls = CopyOnWriteArrayList<String>()
    val connectedLinks = CopyOnWriteArrayList<String>()
    val published = CopyOnWriteArrayList<Long>()
    val sent = CopyOnWriteArrayList<Pair<Long, String>>()
    val deletedInternal = CopyOnWriteArrayList<Pair<Long, List<Long>>>()
    val deletedContacts = CopyOnWriteArrayList<Long>()
    val deletedConnections = CopyOnWriteArrayList<Long>()
    val cleanedLegs = CopyOnWriteArrayList<BlindLegCleanup>()
    var createInvitationCalls: Int = 0
    var preparedRoute: PopopxBlindRelayDeliveryRoute? = null
    var awaitPreparedContactId: Long? = 912L
    var rejectContactRequestsResult: Boolean = true
    val prepareCalls = CopyOnWriteArrayList<Pair<String, String>>()
    val awaitPreparedCalls = CopyOnWriteArrayList<Pair<Long, Long>>()
    val rejectedRequests = CopyOnWriteArrayList<Set<Long>>()

    override suspend fun prepareDelivery(
      recipientLink: String,
      text: String,
    ): PopopxBlindRelayDeliveryRoute? {
      prepareCalls += recipientLink to text
      return preparedRoute
    }

    override suspend fun awaitPreparedContact(contactId: Long, timeoutMillis: Long): Long? {
      awaitPreparedCalls += contactId to timeoutMillis
      onAwaitPrepared(contactId, timeoutMillis)
      return awaitPreparedContactId
    }

    override suspend fun rejectContactRequests(requestIds: Set<Long>): Boolean {
      rejectedRequests += requestIds.toSet()
      return rejectContactRequestsResult
    }

    override suspend fun createInvitation(): PopopxBlindRelayInvitation? {
      createInvitationCalls += 1
      calls += "createInvitation"
      return invitations.removeFirstOrNull()
    }

    override suspend fun connect(fullInvitationLink: String): Long? {
      calls += "connect"
      connectedLinks += fullInvitationLink
      return connectConnectionId
    }

    override suspend fun publishPendingConnection(connectionId: Long) {
      calls += "publish:$connectionId"
      published += connectionId
      onPublish(connectionId)
      publishError?.let { throw it }
    }

    override suspend fun awaitTemporaryContact(
      connectionId: Long,
      fullInvitationLink: String,
      timeoutMillis: Long,
    ): Long? {
      calls += "await:$connectionId"
      onAwait(connectionId, fullInvitationLink, timeoutMillis)
      if (awaitDelayMillis > 0L) delay(awaitDelayMillis)
      return awaitContactId
    }

    override suspend fun sendText(contactId: Long, text: String): List<Long> {
      calls += "send:$contactId"
      sent += contactId to text
      onSend(contactId, text)
      sendError?.let { throw it }
      return sendItems
    }

    override suspend fun deleteInternalItems(contactId: Long, itemIds: List<Long>): Boolean {
      calls += "deleteInternal:$contactId"
      deletedInternal += contactId to itemIds.toList()
      onDeleteInternal(contactId, itemIds)
      return internalCleanupResult
    }

    override suspend fun deleteContact(contactId: Long): Boolean {
      calls += "deleteContact:$contactId"
      deletedContacts += contactId
      return deleteContactResult
    }

    override suspend fun deleteConnection(connectionId: Long): Boolean {
      calls += "deleteConnection:$connectionId"
      deletedConnections += connectionId
      return deleteConnectionResult
    }

    override suspend fun cleanupTemporaryLeg(
      fullInvitationLink: String,
      shortInvitationLink: String?,
      connectionId: Long?,
      contactId: Long?,
    ): Boolean {
      calls += "cleanupLeg:$connectionId:$contactId"
      cleanedLegs += BlindLegCleanup(fullInvitationLink, shortInvitationLink, connectionId, contactId)
      return cleanupLegResult
    }
  }

  private fun relayFullLink(slot: String): String =
    "https://relay.example/contact#/?smp=smp%3A%2F%2Fpeer-$slot%40relay.example%2Freply-$slot"

  private fun envelopeFor(
    header: PopopxMeshSMPDeliveryHeader,
    messageId: String,
  ): PopopxMeshBridgeEnvelope =
    PopopxMeshBridgeEnvelope(
      messageId = messageId,
      packetId = messageId,
      smpHeader = header,
      ciphertext = byteArrayOf(9, 8, 7, 6),
      payloadKind = PopopxMeshBridgePayloadKind.TEXT,
      localMeshOnly = false,
      hopTTL = PopopxMeshHopPolicy.defaultHopTTL,
      recipientMeshFingerprint = null,
    )

  private suspend fun registerWithMint(
    frameText: String,
    senderHex: String,
    now: Long,
    mint: suspend (String, Long) -> PopopxBlindRelayMintedQueue?,
  ): Pair<Boolean, List<String>> {
    val released = CopyOnWriteArrayList<String>()
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { true }, nowMillis = { now }),
      nowMillis = { now },
      engineProvider = { null },
      mintReplyQueue = mint,
      releaseReplyQueue = { id ->
        released += id
        true
      },
    )
    val accepted = runtime.onReverseRegistration(senderHex, frameText, 1)
    return accepted to released.toList()
  }

  @Test
  fun replyBeaconFullLinkWireRoundTripsAndRejectsMalformedLinks() {
    val now = 1_800_000_000_000L
    val island = identitySeed(301)
    val fullLink = relayFullLink("a")
    val header = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(fullLink))
    assertEquals("smp://peer-a@relay.example/reply-a", header.relayAddress)
    assertEquals("reply-a", header.queueID)
    val beacon = replyBeacon(
      beaconId = "beacon-full-0001",
      islandPub = island.publicKey,
      expiresAt = now + 60_000L,
      relayAddress = header.relayAddress,
      queueId = "reply-a",
      fullInvitationLink = fullLink,
    )
    assertTrue(beacon.isStructurallyValid)
    assertTrue(beacon.isValid(now))
    assertEquals(header, beacon.deliveryHeader)
    val json = assertNotNull(PopopxReverseMeshBridgeCodec.encodeReplyBeacon(beacon))
    assertTrue(json.contains("\"full_link\""))
    val positions = listOf(
      "\"beacon_id\"",
      "\"expires_at\"",
      "\"full_link\"",
      "\"island_pub\"",
      "\"queue_id\"",
      "\"relay_address\"",
      "\"v\"",
    ).map { json.indexOf(it) }
    assertTrue(positions.all { it >= 0 })
    assertEquals(positions.sorted(), positions, "reply beacon JSON keys must stay sorted")

    val payload = PopopxReverseBridgePayload(text = "hello", replyBeacon = beacon)
    val encodedPayload = assertNotNull(PopopxReverseMeshBridgeCodec.encodeBridgePayload(payload))
    val decodedPayload = assertNotNull(PopopxReverseMeshBridgeCodec.decodeBridgePayload(encodedPayload))
    assertEquals("hello", decodedPayload.text)
    assertEquals(beacon, decodedPayload.replyBeacon)
    assertEquals(fullLink, decodedPayload.replyBeacon?.fullInvitationLink)

    val legacy = replyBeacon(
      beaconId = "beacon-legacy-0001",
      islandPub = island.publicKey,
      expiresAt = now + 60_000L,
      relayAddress = "smp://relay.example/queue-legacy",
      queueId = "queue-legacy",
    )
    assertTrue(legacy.isStructurallyValid)
    val legacyHeader = assertNotNull(legacy.deliveryHeader)
    assertEquals("queue-legacy", legacyHeader.recipientKey)
    assertEquals("queue-legacy", legacyHeader.queueID)
    val legacyJson = assertNotNull(PopopxReverseMeshBridgeCodec.encodeReplyBeacon(legacy))
    assertFalse(legacyJson.contains("\"full_link\""))
    val legacyDecoded = assertNotNull(
      PopopxReverseMeshBridgeCodec.decodeBridgePayload(
        assertNotNull(
          PopopxReverseMeshBridgeCodec.encodeBridgePayload(
            PopopxReverseBridgePayload(text = "old", replyBeacon = legacy),
          ),
        ),
      ),
    )
    assertEquals(legacy, legacyDecoded.replyBeacon)
    assertNull(legacyDecoded.replyBeacon?.fullInvitationLink)
    assertTrue(PopopxReverseMeshBridgeCodec.isValidFullInvitationLink(null, legacy.relayAddress, legacy.queueId))

    val grant = assertNotNull(
      PopopxMeshReverseBeaconGrant.of(beacon.beaconId, island.publicKey, beacon, now),
    )
    val grantText = assertNotNull(grant.encodedText())
    val parsedGrant = assertNotNull(PopopxMeshReverseBeaconGrant.parse(grantText).getOrNull())
    assertEquals(beacon, parsedGrant.replyBeacon)
    assertEquals(fullLink, parsedGrant.replyBeacon.fullInvitationLink)
    val bridgeRegistry = PopopxReverseBridgeRegistry(allowPeer = { true }, nowMillis = { now })
    val bridge = PopopxMeshBlindRelayBridge(bridgeRegistry, nowMillis = { now })
    val registration = registrationFrame(
      beaconId = beacon.beaconId,
      issuedAt = now,
      nonce = nonce(51),
      ttlSec = 60,
      islandPub = island.publicKey,
    )
    val registeredGrant = assertNotNull(
      bridge.registerIsland(
        registration,
        island.meshPublicKeyHex,
        header,
        now,
        fullInvitationLink = fullLink,
      ).getOrNull(),
    )
    assertEquals(beacon, registeredGrant.replyBeacon)
    assertEquals(fullLink, assertNotNull(bridge.issuedGrant(beacon.beaconId, now + 100L)).replyBeacon.fullInvitationLink)

    val badLinks = listOf(
      "",
      "   ",
      "https://relay.example/contact",
      fullLink.replace("reply-a", "other-q"),
      "https://relay.example/contact#/?smp=smp%3A%2F%2Fpeer-a%40relay.example%2Freply-a&x=" + "A".repeat(600),
    )
    for (bad in badLinks) {
      val broken = beacon.copy(fullInvitationLink = bad)
      assertFalse(broken.isStructurallyValid, "full_link must reject: $bad")
      assertNull(PopopxReverseMeshBridgeCodec.encodeReplyBeacon(broken))
      assertNull(
        PopopxReverseMeshBridgeCodec.encodeBridgePayload(
          PopopxReverseBridgePayload(text = "hello", replyBeacon = broken),
        ),
      )
    }
    assertFalse(beacon.copy(relayAddress = "smp://peer-a@relay.example/other-relay").isStructurallyValid)
    assertFalse(beacon.copy(queueId = "other-queue").isStructurallyValid)

    val islandB64 = b64url(island.publicKey)
    val beaconJson = """{"beacon_id":"beacon-empty-0001","expires_at":${now + 60_000L},"full_link":"","island_pub":"$islandB64","queue_id":"reply-a","relay_address":"${header.relayAddress}","v":1}"""
    assertNull(
      PopopxReverseMeshBridgeCodec.decodeBridgePayload("""{"reply_beacon":$beaconJson,"text":"hello"}"""),
    )
    val nullLinkJson = beaconJson.replace("\"full_link\":\"\"", "\"full_link\":null")
    val nullLinkDecoded = assertNotNull(
      PopopxReverseMeshBridgeCodec.decodeBridgePayload("""{"reply_beacon":$nullLinkJson,"text":"hello"}"""),
    )
    assertEquals("reply-a", nullLinkDecoded.replyBeacon?.queueId)
    assertNull(nullLinkDecoded.replyBeacon?.fullInvitationLink)
  }

  @Test
  fun blindRelayHostMasksRoutesAndChatSurfacesSilently() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val fullLink = "popopx:/contact#/?smp=smp%3A%2F%2Fpeer-p%40relay.example%2Freply-pop"
      val shortLink = "https://relay.example/c#${"A".repeat(43)}"
      val otherLink = relayFullLink("o")
      val backend = FakeBlindRelayBackend()
      backend.invitations.add(PopopxBlindRelayInvitation(fullLink, shortLink, 701L))
      val host = PopopxBlindRelayProductionHost(
        backend = backend,
        nowMillis = { now },
        deliveryTtlMillis = 1_000L,
        contactReadyTimeoutMillis = 500L,
      )
      val minted = assertNotNull(host.mintReplyQueue("beacon-mask-0001", now + 600_000L))
      assertFalse(minted.reused)
      assertEquals(fullLink, minted.fullInvitationLink)
      assertEquals("reply-pop", minted.deliveryHeader.queueID)
      assertTrue(PopopxSilentChatMask.hidesConnection(701L))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(popopxChatLink(fullLink)))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute("smp://peer-p@relay.example/reply-pop"))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute("reply-pop"))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(shortLink))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute("smp://relay.example"))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(otherLink))

      val direct = ChatInfo.Direct(
        Contact.sampleData.copy(
          contactId = 55L,
          profile = LocalProfile.sampleData.copy(contactLink = fullLink),
        ),
      )
      assertTrue(popopxHidesSilentChat(direct))
      val otherDirect = ChatInfo.Direct(
        Contact.sampleData.copy(
          contactId = 56L,
          profile = LocalProfile.sampleData.copy(contactLink = otherLink),
        ),
      )
      assertFalse(popopxHidesSilentChat(otherDirect))
      val pending = PendingContactConnection(
        pccConnId = 701L,
        pccAgentConnId = "agent-701",
        pccConnStatus = ConnStatus.Prepared,
        viaContactUri = false,
        connLinkInv = CreatedConnLink(fullLink, shortLink),
        localAlias = "",
        createdAt = Instant.fromEpochMilliseconds(now),
        updatedAt = Instant.fromEpochMilliseconds(now),
      )
      assertTrue(popopxHidesSilentChat(ChatInfo.ContactConnection(pending)))
      val otherPending = PendingContactConnection(
        pccConnId = 799L,
        pccAgentConnId = "agent-799",
        pccConnStatus = ConnStatus.Prepared,
        viaContactUri = false,
        connLinkInv = CreatedConnLink(otherLink, null),
        localAlias = "",
        createdAt = Instant.fromEpochMilliseconds(now),
        updatedAt = Instant.fromEpochMilliseconds(now),
      )
      assertFalse(popopxHidesSilentChat(ChatInfo.ContactConnection(otherPending)))
      val request = ChatInfo.ContactRequest(
        UserContactRequest(
          contactRequestId = 88L,
          cReqChatVRange = VersionRange(1, 1),
          localDisplayName = "request",
          profile = LocalProfile.sampleData.copy(contactLink = fullLink),
          createdAt = Instant.fromEpochMilliseconds(now),
          updatedAt = Instant.fromEpochMilliseconds(now),
        ),
      )
      assertTrue(popopxHidesSilentChat(request))
      val otherRequest = ChatInfo.ContactRequest(
        UserContactRequest(
          contactRequestId = 89L,
          cReqChatVRange = VersionRange(1, 1),
          localDisplayName = "request",
          profile = LocalProfile.sampleData.copy(contactLink = otherLink),
          createdAt = Instant.fromEpochMilliseconds(now),
          updatedAt = Instant.fromEpochMilliseconds(now),
        ),
      )
      assertFalse(popopxHidesSilentChat(otherRequest))

      assertTrue(host.releaseReplyQueue("beacon-mask-0001"))
      assertEquals(0, host.activeReplyQueueCount())
      assertFalse(PopopxSilentChatMask.hidesConnection(701L))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute("smp://peer-p@relay.example/reply-pop"))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute("reply-pop"))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(shortLink))
      assertFalse(popopxHidesSilentChat(direct))
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun blindRelayMintPersistsAnonymousTombstonesAcrossColdRestartAndCleansBackendIds() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val settings = PropertiesSettings(Properties()) { }
      val transport = RecordingTransport()
      val gate = ScriptedGate()
      val router = PopopxSilentSignalingRouter(transport, gate, settings, nowMs = { now })
      val fullLink = relayFullLink("persist")
      val backend = FakeBlindRelayBackend()
      backend.invitations.add(PopopxBlindRelayInvitation(fullLink, null, 731L))
      val host = PopopxBlindRelayProductionHost(
        backend = backend,
        nowMillis = { now },
        deliveryTtlMillis = 1_000L,
        contactReadyTimeoutMillis = 500L,
        onAnonymousRelayIds = { contactId, connectionId ->
          router.retireAnonymousRelayIds(contactId, connectionId)
        },
      )
      val minted = assertNotNull(host.mintReplyQueue("beacon-persist-0001", now + 600_000L))
      assertEquals("reply-persist", minted.deliveryHeader.queueID)
      assertTrue(PopopxSilentChatMask.hidesConnection(731L))
      assertEquals(listOf(731L), PopopxSignalTombstoneStore(settings).loadConnectionIds())

      // Cold restart before any contact id is learned: only the persisted tombstone can hide conn=731.
      PopopxSilentChatMask.clear()
      assertFalse(PopopxSilentChatMask.hidesConnection(731L))
      val coldRestart = PopopxSilentSignalingRouter(transport, gate, settings, nowMs = { now })
      coldRestart.loadIfNeeded()
      assertTrue(PopopxSilentChatMask.hidesConnection(731L))
      assertFalse(PopopxSilentChatMask.hidesContact(913L))

      assertTrue(host.onInboundContact(731L, 913L, fullLink, ready = true, requestId = 887L))
      assertTrue(PopopxSilentChatMask.hidesConnection(731L))
      assertTrue(PopopxSilentChatMask.hidesContact(913L))
      assertTrue(PopopxSilentChatMask.hidesRequest(887L))

      PopopxSilentChatMask.clear()
      val secondColdRestart = PopopxSilentSignalingRouter(transport, gate, settings, nowMs = { now })
      secondColdRestart.loadIfNeeded()
      assertTrue(PopopxSilentChatMask.hidesConnection(731L))
      assertTrue(PopopxSilentChatMask.hidesContact(913L))
      val tombstones = PopopxSignalTombstoneStore(settings)
      assertEquals(listOf(913L), tombstones.loadContactIds())
      assertEquals(listOf(731L), tombstones.loadConnectionIds())

      assertEquals(1, host.prune(now + 600_000L))
      assertEquals(0, host.activeReplyQueueCount())
      assertEquals(listOf(913L), backend.deletedContacts.toList())
      assertEquals(listOf(731L), backend.deletedConnections.toList())
      assertEquals(
        listOf(BlindLegCleanup(fullLink, null, 731L, 913L)),
        backend.cleanedLegs.toList(),
      )
      assertTrue(PopopxSilentChatMask.hidesConnection(731L))
      assertTrue(PopopxSilentChatMask.hidesContact(913L))

      PopopxSilentChatMask.clear()
      val thirdColdRestart = PopopxSilentSignalingRouter(transport, gate, settings, nowMs = { now })
      thirdColdRestart.loadIfNeeded()
      assertTrue(PopopxSilentChatMask.hidesConnection(731L))
      assertTrue(PopopxSilentChatMask.hidesContact(913L))
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun productionAnonymousTransportDeliversViaTemporaryLegAndDestroysIt() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val fullLink = relayFullLink("a")
      val header = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(fullLink))
      val backend = FakeBlindRelayBackend()
      lateinit var host: PopopxBlindRelayProductionHost
      backend.onPublish = { connectionId ->
        assertTrue(PopopxSilentChatMask.hidesConnection(connectionId))
        assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))
        assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute("reply-a"))
      }
      backend.onAwait = { connectionId, link, timeoutMillis ->
        assertEquals(fullLink, link)
        assertTrue(timeoutMillis > 0L)
        assertTrue(PopopxSilentChatMask.hidesConnection(connectionId))
        assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))
      }
      backend.onSend = { contactId, _ ->
        assertEquals(912L, contactId)
        assertTrue(PopopxSilentChatMask.hidesContact(contactId))
        assertTrue(PopopxSilentChatMask.hidesConnection(811L))
        assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))
      }
      backend.onDeleteInternal = { contactId, _ ->
        assertEquals(912L, contactId)
        assertEquals(
          1,
          host.awaitingAckDeliveryCount(),
          "silent delivery must settle before cleaning the temporary carrier rows",
        )
        assertTrue(PopopxSilentChatMask.hidesConnection(811L))
        assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))
      }
      host = PopopxBlindRelayProductionHost(
        backend = backend,
        nowMillis = { now },
        deliveryTtlMillis = 5_000L,
        contactReadyTimeoutMillis = 1_000L,
      )
      val transport = PopopxAnonymousSMPTransport()
      assertNull(transport.currentHandler())
      PopopxMeshBridgeProduction.installAnonymousHandler(transport = transport, host = host)
      assertNotNull(transport.currentHandler())
      val delivery = PopopxMeshBridgeProductionDelivery(
        enabled = { true },
        online = { true },
        contacts = { emptyList() },
        sendCarrier = { _, _ -> emptyList() },
        deleteInternal = { _, _ -> false },
        nowMillis = { now },
        anonymousTransport = transport,
      )
      val envelope = envelopeFor(header, "anon-delivery-0001")
      val expectedCarrierText = assertNotNull(
        assertNotNull(PopopxMeshBridgeCarrier.of(envelope)).encodedText(),
      )
      val receipt = assertNotNull(delivery.deliverBridgeEnvelope(envelope).getOrNull())
      assertEquals("smp-anon-912-1202", receipt.relayReference)
      assertEquals(now, receipt.acceptedAtMillis)
      assertEquals(1, backend.connectedLinks.size)
      assertEquals(fullLink, backend.connectedLinks.single())
      assertEquals(912L to expectedCarrierText, backend.sent.single())
      assertEquals(listOf(912L to listOf(1201L, 1202L)), backend.deletedInternal.toList())
      assertEquals(
        listOf(
          "connect",
          "publish:811",
          "await:811",
          "send:912",
          "deleteInternal:912",
        ),
        backend.calls.toList(),
      )
      assertTrue(backend.deletedContacts.isEmpty())
      assertTrue(backend.cleanedLegs.isEmpty())
      val decoded = assertNotNull(PopopxMeshBridgeCarrier.decode(backend.sent.single().second))
      assertEquals(header, decoded.recipientDeliveryRoute)
      assertEquals(1, host.activeDeliveryCount())
      assertEquals(1, host.awaitingAckDeliveryCount())
      assertTrue(PopopxSilentChatMask.hidesConnection(811L))
      assertTrue(PopopxSilentChatMask.hidesContact(912L))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute("reply-a"))

      assertTrue(host.cleanupInboundContact(912L, "bridge_ack_forwarded"))
      assertEquals(
        listOf(
          "connect",
          "publish:811",
          "await:811",
          "send:912",
          "deleteInternal:912",
          "deleteContact:912",
          "deleteConnection:811",
          "cleanupLeg:811:912",
        ),
        backend.calls.toList(),
      )
      assertEquals(listOf(912L), backend.deletedContacts.toList())
      assertEquals(listOf(811L), backend.deletedConnections.toList())
      assertEquals(listOf(BlindLegCleanup(fullLink, null, 811L, 912L)), backend.cleanedLegs.toList())
      assertEquals(0, host.activeDeliveryCount())
      assertFalse(PopopxSilentChatMask.hidesConnection(811L))
      assertFalse(PopopxSilentChatMask.hidesContact(912L))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute("reply-a"))
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun staleHiddenRelayContactReplansToFreshTemporaryLegInsteadOfDirectSend() = runBlocking<Unit> {
    PopopxSilentChatMask.clear()
    PopopxSilentChatMask.setRetired(setOf(13L), setOf(157L))
    try {
      val stale = Contact.sampleData.copy(
        contactId = 13L,
        activeConn = Contact.sampleData.activeConn?.copy(connId = 157L),
      )
      assertTrue(
        popopxIsStaleAnonymousRelayTarget(
          contactId = 13L,
          activeAnonymousLeg = false,
          hiddenContact = PopopxSilentChatMask.hidesContactWithoutPremask(13L),
          premaskedRelay = false,
          relayContact = false,
        ),
      )
      assertTrue(popopxIsStaleAnonymousRelayTarget(13L, false, false, true, false))
      assertTrue(popopxIsStaleAnonymousRelayTarget(13L, false, false, false, true))
      assertFalse(popopxIsStaleAnonymousRelayTarget(13L, true, true, true, true))
      assertFalse(popopxIsStaleAnonymousRelayTarget(20L, false, false, false, false))
      assertFalse(popopxIsStaleAnonymousRelayTarget(0L, false, true, false, false))

      fun staleTarget(contactId: Long): Boolean =
        popopxIsStaleAnonymousRelayTarget(
          contactId = contactId,
          activeAnonymousLeg = false,
          hiddenContact = PopopxSilentChatMask.hidesContactWithoutPremask(contactId),
          premaskedRelay = false,
          relayContact = false,
        )

      var cleanupCalls = 0
      var replanCalls = 0
      var directSends = 0
      val route = popopxRouteKnownRelayTarget(
        contact = stale,
        branch = "address_known",
        allowRetry = true,
        isStaleTarget = ::staleTarget,
        cleanupStaleTarget = { target ->
          cleanupCalls += 1
          assertEquals(13L, target.contactId)
          assertEquals(157L, target.activeConn?.connId)
          true
        },
        replan = {
          replanCalls += 1
          PopopxBlindRelayDeliveryRoute.Temporary(23L, 160L)
        },
        sendDirect = {
          directSends += 1
          PopopxBlindRelayDeliveryRoute.DirectSent(it.contactId, listOf(999L))
        },
      )
      assertEquals(PopopxBlindRelayDeliveryRoute.Temporary(23L, 160L), route)
      assertEquals(1, cleanupCalls)
      assertEquals(1, replanCalls)
      assertEquals(0, directSends)

      val retryDelays = mutableListOf<Long>()
      var retryCleanups = 0
      var retryReplans = 0
      val transientRoutes = mutableListOf(
        PopopxBlindRelayDeliveryRoute.Failed("unresolved"),
        PopopxBlindRelayDeliveryRoute.Failed("plan_error"),
        PopopxBlindRelayDeliveryRoute.Temporary(24L, 161L),
      )
      val retried = popopxRouteKnownRelayTarget(
        contact = stale,
        branch = "address_known",
        allowRetry = true,
        isStaleTarget = ::staleTarget,
        cleanupStaleTarget = {
          retryCleanups += 1
          true
        },
        replan = {
          retryReplans += 1
          transientRoutes.removeAt(0)
        },
        sendDirect = { error("transient replan must not fall back to direct send") },
        replanSleep = { retryDelays += it },
      )
      assertEquals(PopopxBlindRelayDeliveryRoute.Temporary(24L, 161L), retried)
      assertEquals(1, retryCleanups)
      assertEquals(3, retryReplans)
      assertEquals(listOf(2_000L, 4_000L), retryDelays)

      var exhaustedReplans = 0
      val exhaustedDelays = mutableListOf<Long>()
      val exhausted = popopxRouteKnownRelayTarget(
        contact = stale,
        branch = "address_known",
        allowRetry = true,
        isStaleTarget = ::staleTarget,
        cleanupStaleTarget = { true },
        replan = {
          exhaustedReplans += 1
          PopopxBlindRelayDeliveryRoute.Failed("unresolved")
        },
        sendDirect = { error("exhausted replan must not fall back to direct send") },
        replanSleep = { exhaustedDelays += it },
      )
      assertEquals(PopopxBlindRelayDeliveryRoute.Failed("unresolved"), exhausted)
      assertEquals(3, exhaustedReplans)
      assertEquals(listOf(2_000L, 4_000L), exhaustedDelays)

      var definitiveReplans = 0
      val definitiveDelays = mutableListOf<Long>()
      val definitive = popopxRouteKnownRelayTarget(
        contact = stale,
        branch = "address_known",
        allowRetry = true,
        isStaleTarget = ::staleTarget,
        cleanupStaleTarget = { true },
        replan = {
          definitiveReplans += 1
          PopopxBlindRelayDeliveryRoute.Failed("stale_relay_contact")
        },
        sendDirect = { error("definitive replan failure must not fall back to direct send") },
        replanSleep = { definitiveDelays += it },
      )
      assertEquals(PopopxBlindRelayDeliveryRoute.Failed("stale_relay_contact"), definitive)
      assertEquals(1, definitiveReplans)
      assertTrue(definitiveDelays.isEmpty())

      val blocked = popopxRouteKnownRelayTarget(
        contact = stale,
        branch = "address_known",
        allowRetry = false,
        isStaleTarget = ::staleTarget,
        cleanupStaleTarget = { error("retry-disabled path must not clean up again") },
        replan = { error("retry-disabled path must not replan") },
        sendDirect = { error("retry-disabled path must not send direct") },
      )
      assertEquals(PopopxBlindRelayDeliveryRoute.Failed("stale_relay_contact"), blocked)

      val visible = stale.copy(
        contactId = 20L,
        activeConn = Contact.sampleData.activeConn?.copy(connId = 170L),
      )
      val direct = popopxRouteKnownRelayTarget(
        contact = visible,
        branch = "address_known",
        allowRetry = true,
        isStaleTarget = ::staleTarget,
        cleanupStaleTarget = { error("visible friend must not be cleaned up") },
        replan = { error("visible friend must not be replanned") },
        sendDirect = { target ->
          directSends += 1
          PopopxBlindRelayDeliveryRoute.DirectSent(target.contactId, listOf(42L))
        },
      )
      assertEquals(PopopxBlindRelayDeliveryRoute.DirectSent(20L, listOf(42L)), direct)
      assertEquals(1, directSends)
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun replyQueueRetainsAnonymousDeliveryAcrossTtlAndCleansOnRelease() = runBlocking<Unit> {
    val base = 1_800_000_000_000L
    var now = base
    PopopxSilentChatMask.clear()
    try {
      val fullLink = relayFullLink("a")
      val header = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(fullLink))
      val backend = FakeBlindRelayBackend()
      backend.invitations.add(PopopxBlindRelayInvitation(fullLink, null, 721L))
      val host = PopopxBlindRelayProductionHost(
        backend = backend,
        nowMillis = { now },
        deliveryTtlMillis = 5_000L,
        contactReadyTimeoutMillis = 1_000L,
      )
      val transport = PopopxAnonymousSMPTransport()
      PopopxMeshBridgeProduction.installAnonymousHandler(transport = transport, host = host)
      val delivery = PopopxMeshBridgeProductionDelivery(
        enabled = { true },
        online = { true },
        contacts = { emptyList() },
        sendCarrier = { _, _ -> emptyList() },
        deleteInternal = { _, _ -> false },
        nowMillis = { now },
        anonymousTransport = transport,
      )
      val beaconId = "beacon-retain-0001"
      assertNotNull(host.mintReplyQueue(beaconId, base + 60_000L))
      assertNotNull(delivery.deliverBridgeEnvelope(envelopeFor(header, "anon-retain-0001")).getOrNull())
      assertEquals(1, host.activeDeliveryCount())
      assertEquals(1, host.awaitingAckDeliveryCount())
      assertEquals(1, host.activeReplyQueueCount())

      assertFalse(host.cleanupBridgeControlContact(912L, "bridge_ack_forwarded"))
      assertTrue(backend.deletedContacts.isEmpty())
      assertTrue(backend.cleanedLegs.isEmpty())
      assertTrue(PopopxSilentChatMask.hidesContact(912L))
      assertTrue(PopopxSilentChatMask.hidesConnection(811L))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))

      now = base + 5_000L
      assertEquals(0, host.prune(now))
      assertEquals(1, host.activeDeliveryCount())
      assertEquals(1, host.activeReplyQueueCount())
      assertTrue(PopopxSilentChatMask.hidesContact(912L))

      val renewed = assertNotNull(host.mintReplyQueue(beaconId, base + 120_000L))
      assertTrue(renewed.reused)
      assertEquals(base + 120_000L, renewed.expiresAtMillis)
      now = base + 60_000L
      assertEquals(0, host.prune(now))
      assertEquals(1, host.activeDeliveryCount())
      assertEquals(1, host.activeReplyQueueCount())

      assertTrue(host.releaseReplyQueue(beaconId))
      assertEquals(0, host.activeDeliveryCount())
      assertEquals(0, host.awaitingAckDeliveryCount())
      assertEquals(0, host.activeReplyQueueCount())
      assertEquals(listOf(912L), backend.deletedContacts.toList())
      assertEquals(listOf(721L, 811L), backend.deletedConnections.toList())
      assertEquals(
        listOf(
          BlindLegCleanup(fullLink, null, 721L, null),
          BlindLegCleanup(fullLink, null, 811L, 912L),
        ),
        backend.cleanedLegs.toList(),
      )
      assertFalse(PopopxSilentChatMask.hidesConnection(811L))
      assertFalse(PopopxSilentChatMask.hidesContact(912L))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))
      assertFalse(host.releaseReplyQueue(beaconId))
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun reverseSmpBridgeAckCleanupKeepsRetainedDeliveryUntilReplyReleased() = runBlocking<Unit> {
    val base = 1_800_000_000_000L
    var now = base
    PopopxSilentChatMask.clear()
    try {
      val fullLink = relayFullLink("a")
      val header = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(fullLink))
      val backend = FakeBlindRelayBackend()
      backend.invitations.add(PopopxBlindRelayInvitation(fullLink, null, 721L))
      val host = PopopxBlindRelayProductionHost(
        backend = backend,
        nowMillis = { now },
        deliveryTtlMillis = 5_000L,
        contactReadyTimeoutMillis = 1_000L,
      )
      val transport = PopopxAnonymousSMPTransport()
      PopopxMeshBridgeProduction.installAnonymousHandler(transport = transport, host = host)
      val delivery = PopopxMeshBridgeProductionDelivery(
        enabled = { true },
        online = { true },
        contacts = { emptyList() },
        sendCarrier = { _, _ -> emptyList() },
        deleteInternal = { _, _ -> false },
        nowMillis = { now },
        anonymousTransport = transport,
      )
      val beaconId = "beacon-reverse-ack-0001"
      assertNotNull(host.mintReplyQueue(beaconId, base + 60_000L))
      assertNotNull(delivery.deliverBridgeEnvelope(envelopeFor(header, "anon-reverse-ack-0001")).getOrNull())
      assertFalse(host.cleanupBridgeControlContact(912L, "bridge_ack_forwarded"))
      assertFalse(host.cleanupInboundContact(912L, "reverse_smp_bridge_ack"))
      assertFalse(host.cleanupBridgeControlContact(912L, "reverse_smp_bridge_ack"))
      assertEquals(1, host.activeDeliveryCount())
      assertEquals(1, host.awaitingAckDeliveryCount())
      assertEquals(1, host.activeReplyQueueCount())
      assertTrue(backend.deletedContacts.isEmpty())
      assertTrue(backend.cleanedLegs.isEmpty())
      assertTrue(PopopxSilentChatMask.hidesContact(912L))
      assertTrue(PopopxSilentChatMask.hidesConnection(811L))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))

      assertTrue(host.releaseReplyQueue(beaconId))
      assertEquals(0, host.activeDeliveryCount())
      assertEquals(0, host.awaitingAckDeliveryCount())
      assertEquals(0, host.activeReplyQueueCount())
      assertEquals(listOf(912L), backend.deletedContacts.toList())
      assertFalse(PopopxSilentChatMask.hidesContact(912L))
      assertFalse(PopopxSilentChatMask.hidesConnection(811L))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun bridgeAckCleanupRemovesAnonymousDeliveryWithoutReplyQueue() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val fullLink = relayFullLink("a")
      val header = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(fullLink))
      val backend = FakeBlindRelayBackend()
      val host = PopopxBlindRelayProductionHost(
        backend = backend,
        nowMillis = { now },
        deliveryTtlMillis = 5_000L,
        contactReadyTimeoutMillis = 1_000L,
      )
      val transport = PopopxAnonymousSMPTransport()
      PopopxMeshBridgeProduction.installAnonymousHandler(transport = transport, host = host)
      val delivery = PopopxMeshBridgeProductionDelivery(
        enabled = { true },
        online = { true },
        contacts = { emptyList() },
        sendCarrier = { _, _ -> emptyList() },
        deleteInternal = { _, _ -> false },
        nowMillis = { now },
        anonymousTransport = transport,
      )
      assertNotNull(delivery.deliverBridgeEnvelope(envelopeFor(header, "anon-no-reply-0001")).getOrNull())
      assertEquals(0, host.activeReplyQueueCount())
      assertTrue(host.cleanupBridgeControlContact(912L, "bridge_ack_forwarded"))
      assertEquals(0, host.activeDeliveryCount())
      assertEquals(listOf(912L), backend.deletedContacts.toList())
      assertEquals(listOf(811L), backend.deletedConnections.toList())
      assertFalse(PopopxSilentChatMask.hidesConnection(811L))
      assertFalse(PopopxSilentChatMask.hidesContact(912L))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun retainedDeliveryFollowsBoundReplyBeaconAndPruneSweepsBoth() = runBlocking<Unit> {
    val base = 1_800_000_000_000L
    var now = base
    PopopxSilentChatMask.clear()
    try {
      val deliveryLink = relayFullLink("a")
      val replyLinkA = relayFullLink("b")
      val replyLinkB = relayFullLink("c")
      val header = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(deliveryLink))
      val backend = FakeBlindRelayBackend()
      backend.invitations.add(PopopxBlindRelayInvitation(replyLinkA, null, 721L))
      backend.invitations.add(PopopxBlindRelayInvitation(replyLinkB, null, 722L))
      val host = PopopxBlindRelayProductionHost(
        backend = backend,
        nowMillis = { now },
        deliveryTtlMillis = 5_000L,
        contactReadyTimeoutMillis = 1_000L,
      )
      val transport = PopopxAnonymousSMPTransport()
      PopopxMeshBridgeProduction.installAnonymousHandler(transport = transport, host = host)
      val delivery = PopopxMeshBridgeProductionDelivery(
        enabled = { true },
        online = { true },
        contacts = { emptyList() },
        sendCarrier = { _, _ -> emptyList() },
        deleteInternal = { _, _ -> false },
        nowMillis = { now },
        anonymousTransport = transport,
      )
      val beaconA = "beacon-bound-0001"
      val beaconB = "beacon-bound-0002"
      assertNotNull(host.mintReplyQueue(beaconA, base + 40_000L))
      assertNotNull(host.mintReplyQueue(beaconB, base + 90_000L))
      assertNotNull(delivery.deliverBridgeEnvelope(envelopeFor(header, "anon-retain-multi-0001")).getOrNull())
      assertEquals(2, host.activeReplyQueueCount())
      assertFalse(host.cleanupBridgeControlContact(912L, "bridge_ack_forwarded"))
      assertTrue(backend.deletedContacts.isEmpty())

      host.bindInboundReply(912L, beaconB)
      assertTrue(host.isActiveReplyContact(912L))
      assertTrue(host.releaseReplyQueue(beaconA))
      assertEquals(1, host.activeReplyQueueCount())
      assertEquals(1, host.activeDeliveryCount())
      assertTrue(backend.cleanedLegs.any { it.fullLink == replyLinkA })
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(replyLinkA))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(replyLinkB))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(deliveryLink))
      assertTrue(PopopxSilentChatMask.hidesContact(912L))
      assertTrue(PopopxSilentChatMask.hidesConnection(811L))

      now = base + 90_000L
      assertEquals(2, host.prune(now))
      assertEquals(0, host.activeReplyQueueCount())
      assertEquals(0, host.activeDeliveryCount())
      assertEquals(0, host.awaitingAckDeliveryCount())
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(replyLinkA))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(replyLinkB))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(deliveryLink))
      assertFalse(PopopxSilentChatMask.hidesContact(912L))
      assertFalse(PopopxSilentChatMask.hidesConnection(811L))
      assertFalse(PopopxSilentChatMask.hidesConnection(722L))
      assertTrue(
        backend.cleanedLegs.any {
          it.fullLink == deliveryLink && it.connectionId == 811L && it.contactId == 912L
        },
      )
      assertTrue(
        backend.cleanedLegs.any {
          it.fullLink == replyLinkB && it.connectionId == 722L && it.contactId == 912L
        },
      )
      assertTrue(backend.deletedConnections.containsAll(listOf(721L, 811L, 722L)))
      assertTrue(backend.deletedContacts.contains(912L))
      assertEquals(0, host.prune(now + 1_000L))
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun productionAnonymousTransportDeliversViaShortInvitationLinkAndCleansUp() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val shortLink = "https://relay.example/i#bGluay1pZA/${"A".repeat(43)}"
      val shortHeader = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(shortLink))
      assertNull(shortHeader.queueID)
      val to = PopopxMeshSMPDeliveryHeader(
        relayAddress = shortHeader.relayAddress,
        recipientKey = shortLink,
        queueID = shortLink,
      )
      assertTrue(to.isValid)
      val backend = FakeBlindRelayBackend()
      lateinit var shortHost: PopopxBlindRelayProductionHost
      backend.onPublish = { connectionId ->
        assertTrue(PopopxSilentChatMask.hidesConnection(connectionId))
        assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(shortLink))
        assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute("smp://relay.example"))
      }
      backend.onAwait = { connectionId, link, timeoutMillis ->
        assertEquals(shortLink, link)
        assertTrue(timeoutMillis > 0L)
        assertTrue(PopopxSilentChatMask.hidesConnection(connectionId))
        assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(shortLink))
      }
      backend.onSend = { contactId, _ ->
        assertEquals(912L, contactId)
        assertTrue(PopopxSilentChatMask.hidesContact(contactId))
        assertTrue(PopopxSilentChatMask.hidesConnection(811L))
        assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(shortLink))
      }
      backend.onDeleteInternal = { _, _ ->
        assertEquals(1, shortHost.awaitingAckDeliveryCount())
      }
      val host = PopopxBlindRelayProductionHost(
        backend = backend,
        nowMillis = { now },
        deliveryTtlMillis = 5_000L,
        contactReadyTimeoutMillis = 1_000L,
      )
      shortHost = host
      val transport = PopopxAnonymousSMPTransport()
      PopopxMeshBridgeProduction.installAnonymousHandler(transport = transport, host = host)
      val delivery = PopopxMeshBridgeProductionDelivery(
        enabled = { true },
        online = { true },
        contacts = { emptyList() },
        sendCarrier = { _, _ -> emptyList() },
        deleteInternal = { _, _ -> false },
        nowMillis = { now },
        anonymousTransport = transport,
      )
      val envelope = envelopeFor(to, "anon-short-delivery-0001")
      val expectedCarrierText = assertNotNull(
        assertNotNull(PopopxMeshBridgeCarrier.of(envelope)).encodedText(),
      )
      val receipt = assertNotNull(delivery.deliverBridgeEnvelope(envelope).getOrNull())
      assertEquals("smp-anon-912-1202", receipt.relayReference)
      assertEquals(listOf(shortLink), backend.connectedLinks.toList())
      assertEquals(912L to expectedCarrierText, backend.sent.single())
      val decoded = assertNotNull(PopopxMeshBridgeCarrier.decode(backend.sent.single().second))
      assertEquals(to, decoded.recipientDeliveryRoute)
      assertEquals(1, host.activeDeliveryCount())
      assertEquals(1, host.awaitingAckDeliveryCount())
      assertTrue(backend.cleanedLegs.isEmpty())
      assertTrue(PopopxSilentChatMask.hidesConnection(811L))
      assertTrue(PopopxSilentChatMask.hidesContact(912L))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(shortLink))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute("smp://relay.example"))

      assertTrue(host.cleanupInboundContact(912L, "bridge_ack_forwarded"))
      assertEquals(
        listOf(BlindLegCleanup(shortLink, null, 811L, 912L)),
        backend.cleanedLegs.toList(),
      )
      assertEquals(listOf(811L), backend.deletedConnections.toList())
      assertEquals(0, host.activeDeliveryCount())
      assertFalse(PopopxSilentChatMask.hidesConnection(811L))
      assertFalse(PopopxSilentChatMask.hidesContact(912L))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(shortLink))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute("smp://relay.example"))
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun productionAnonymousRetainedRouteSweepsOnTtlAndAcceptsGoneConnectionCleanup() = runBlocking<Unit> {
    val base = 1_800_000_000_000L
    var now = base
    PopopxSilentChatMask.clear()
    try {
      val fullLink = relayFullLink("a")
      val header = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(fullLink))
      val backend = FakeBlindRelayBackend()
      backend.preparedRoute = PopopxBlindRelayDeliveryRoute.Temporary(912L, 811L)
      backend.deleteConnectionResult = true
      val host = PopopxBlindRelayProductionHost(
        backend = backend,
        nowMillis = { now },
        deliveryTtlMillis = 5_000L,
        contactReadyTimeoutMillis = 1_000L,
      )
      val transport = PopopxAnonymousSMPTransport()
      PopopxMeshBridgeProduction.installAnonymousHandler(transport = transport, host = host)
      val delivery = PopopxMeshBridgeProductionDelivery(
        enabled = { true },
        online = { true },
        contacts = { emptyList() },
        sendCarrier = { _, _ -> emptyList() },
        deleteInternal = { _, _ -> false },
        nowMillis = { now },
        anonymousTransport = transport,
      )
      assertNotNull(delivery.deliverBridgeEnvelope(envelopeFor(header, "ttl-retained-0001")).getOrNull())
      assertEquals(1, host.awaitingAckDeliveryCount())
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))
      assertEquals(0, host.prune(base + 4_999L))
      assertEquals(1, host.activeDeliveryCount())
      now = base + 5_000L
      assertEquals(1, host.prune(now))
      assertEquals(0, host.activeDeliveryCount())
      assertEquals(0, host.awaitingAckDeliveryCount())
      assertEquals(
        listOf(
          "send:912",
          "deleteInternal:912",
          "deleteContact:912",
          "deleteConnection:811",
          "cleanupLeg:811:912",
        ),
        backend.calls.toList(),
      )
      assertFalse(PopopxSilentChatMask.hidesConnection(811L))
      assertFalse(PopopxSilentChatMask.hidesContact(912L))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))
      assertFalse(host.cleanupInboundContact(912L, "bridge_ack_forwarded"))
      assertEquals(1, backend.deletedConnections.count { it == 811L })
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun productionAnonymousTransportFailsClosedAndCleansUpOnErrorsAndTtl() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val fullLink = relayFullLink("a")
      val header = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(fullLink))
      val transport = PopopxAnonymousSMPTransport()
      val host = PopopxBlindRelayProductionHost(
        backend = FakeBlindRelayBackend(),
        nowMillis = { now },
        deliveryTtlMillis = 100L,
        contactReadyTimeoutMillis = 50L,
      )
      PopopxMeshBridgeProduction.installAnonymousHandler(transport = transport, host = host)
      fun delivery(transportArg: PopopxAnonymousSMPTransport = transport): PopopxMeshBridgeProductionDelivery =
        PopopxMeshBridgeProductionDelivery(
          enabled = { true },
          online = { true },
          contacts = { emptyList() },
          sendCarrier = { _, _ -> emptyList() },
          deleteInternal = { _, _ -> false },
          nowMillis = { now },
          anonymousTransport = transportArg,
        )

      val invalidHeader = PopopxMeshSMPDeliveryHeader("https://not-smp.invalid", "key", null)
      assertEquals(
        PopopxMeshBridgeError.InvalidDeliveryHeader,
        delivery().deliverBridgeEnvelope(envelopeFor(invalidHeader, "anon-invalid-0001")).exceptionOrNull(),
      )
      val malformedShort = "https://relay.example/c#${"A".repeat(42)}"
      val malformedShortHeader = PopopxMeshSMPDeliveryHeader("smp://relay.example", malformedShort, null)
      assertTrue(malformedShortHeader.isValid)
      assertEquals(
        PopopxMeshBridgeError.DeliveryUnavailable,
        delivery().deliverBridgeEnvelope(envelopeFor(malformedShortHeader, "anon-short-0001")).exceptionOrNull(),
      )
      val shortLink = "https://relay.example/i#bGluay1pZA/${"A".repeat(43)}"
      val shortHeader = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(shortLink))
      assertNull(shortHeader.queueID)
      val mismatchedShortHeader = shortHeader.copy(relayAddress = "smp://other.example", queueID = shortLink)
      assertEquals(
        PopopxMeshBridgeError.DeliveryUnavailable,
        delivery().deliverBridgeEnvelope(envelopeFor(mismatchedShortHeader, "anon-short-0002")).exceptionOrNull(),
      )
      val mismatchedHeader = header.copy(
        relayAddress = "smp://peer-a@relay.example/other-queue",
        queueID = "other-queue",
      )
      assertEquals(
        PopopxMeshBridgeError.DeliveryUnavailable,
        delivery().deliverBridgeEnvelope(envelopeFor(mismatchedHeader, "anon-mismatch-0001")).exceptionOrNull(),
      )
      assertTrue(host.activeDeliveryCount() == 0)
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun productionAnonymousTransportCleansTemporaryLegOnBackendFailuresAndTtlTimeout() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val fullLink = relayFullLink("a")
      val header = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(fullLink))

      val connectBackend = FakeBlindRelayBackend()
      connectBackend.connectConnectionId = null
      val connectHost = PopopxBlindRelayProductionHost(
        backend = connectBackend,
        nowMillis = { now },
        deliveryTtlMillis = 500L,
        contactReadyTimeoutMillis = 100L,
      )
      val connectTransport = PopopxAnonymousSMPTransport()
      PopopxMeshBridgeProduction.installAnonymousHandler(transport = connectTransport, host = connectHost)
      val connectDelivery = PopopxMeshBridgeProductionDelivery(
        enabled = { true },
        online = { true },
        contacts = { emptyList() },
        sendCarrier = { _, _ -> emptyList() },
        deleteInternal = { _, _ -> false },
        nowMillis = { now },
        anonymousTransport = connectTransport,
      )
      assertEquals(
        PopopxMeshBridgeError.DeliveryUnavailable,
        connectDelivery.deliverBridgeEnvelope(envelopeFor(header, "anon-connect-0001")).exceptionOrNull(),
      )
      assertEquals(0, connectHost.activeDeliveryCount())
      assertEquals(listOf("connect", "cleanupLeg:null:null"), connectBackend.calls.toList())
      assertEquals(defaultLeg(fullLink), connectBackend.cleanedLegs.single())
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))

      val emptySendBackend = FakeBlindRelayBackend()
      emptySendBackend.sendItems = emptyList()
      val emptySendHost = PopopxBlindRelayProductionHost(
        backend = emptySendBackend,
        nowMillis = { now },
        deliveryTtlMillis = 500L,
        contactReadyTimeoutMillis = 100L,
      )
      val emptySendTransport = PopopxAnonymousSMPTransport()
      PopopxMeshBridgeProduction.installAnonymousHandler(transport = emptySendTransport, host = emptySendHost)
      val emptySendDelivery = PopopxMeshBridgeProductionDelivery(
        enabled = { true },
        online = { true },
        contacts = { emptyList() },
        sendCarrier = { _, _ -> emptyList() },
        deleteInternal = { _, _ -> false },
        nowMillis = { now },
        anonymousTransport = emptySendTransport,
      )
      assertEquals(
        PopopxMeshBridgeError.DeliveryUnavailable,
        emptySendDelivery.deliverBridgeEnvelope(envelopeFor(header, "anon-empty-send-0001")).exceptionOrNull(),
      )
      assertEquals(0, emptySendHost.activeDeliveryCount())
      assertEquals(
        listOf(
          "connect",
          "publish:811",
          "await:811",
          "send:912",
          "deleteContact:912",
          "deleteConnection:811",
          "cleanupLeg:811:912",
        ),
        emptySendBackend.calls.toList(),
      )
      assertFalse(PopopxSilentChatMask.hidesConnection(811L))
      assertFalse(PopopxSilentChatMask.hidesContact(912L))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))

      val throwingBackend = FakeBlindRelayBackend()
      throwingBackend.sendError = IllegalStateException("send failed")
      val throwingHost = PopopxBlindRelayProductionHost(
        backend = throwingBackend,
        nowMillis = { now },
        deliveryTtlMillis = 500L,
        contactReadyTimeoutMillis = 100L,
      )
      val throwingTransport = PopopxAnonymousSMPTransport()
      PopopxMeshBridgeProduction.installAnonymousHandler(transport = throwingTransport, host = throwingHost)
      val throwingDelivery = PopopxMeshBridgeProductionDelivery(
        enabled = { true },
        online = { true },
        contacts = { emptyList() },
        sendCarrier = { _, _ -> emptyList() },
        deleteInternal = { _, _ -> false },
        nowMillis = { now },
        anonymousTransport = throwingTransport,
      )
      assertEquals(
        PopopxMeshBridgeError.DeliveryUnavailable,
        throwingDelivery.deliverBridgeEnvelope(envelopeFor(header, "anon-throw-0001")).exceptionOrNull(),
      )
      assertEquals(0, throwingHost.activeDeliveryCount())
      assertEquals(listOf(912L), throwingBackend.deletedContacts.toList())
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))

      val slowBackend = FakeBlindRelayBackend()
      slowBackend.awaitDelayMillis = 5_000L
      val slowHost = PopopxBlindRelayProductionHost(
        backend = slowBackend,
        nowMillis = { now },
        deliveryTtlMillis = 100L,
        contactReadyTimeoutMillis = 1_000L,
      )
      val slowTransport = PopopxAnonymousSMPTransport()
      PopopxMeshBridgeProduction.installAnonymousHandler(transport = slowTransport, host = slowHost)
      val slowDelivery = PopopxMeshBridgeProductionDelivery(
        enabled = { true },
        online = { true },
        contacts = { emptyList() },
        sendCarrier = { _, _ -> emptyList() },
        deleteInternal = { _, _ -> false },
        nowMillis = { now },
        anonymousTransport = slowTransport,
      )
      assertEquals(
        PopopxMeshBridgeError.DeliveryUnavailable,
        slowDelivery.deliverBridgeEnvelope(envelopeFor(header, "anon-timeout-0001")).exceptionOrNull(),
      )
      assertEquals(0, slowHost.activeDeliveryCount())
      assertTrue(slowBackend.calls.contains("deleteConnection:811"))
      assertEquals(BlindLegCleanup(fullLink, null, 811L, null), slowBackend.cleanedLegs.single())
      assertFalse(PopopxSilentChatMask.hidesConnection(811L))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))

      val manualBackend = FakeBlindRelayBackend()
      val manualHost = PopopxBlindRelayProductionHost(backend = manualBackend, nowMillis = { now })
      val manualTransport = PopopxAnonymousSMPTransport()
      val manualHandler = PopopxAnonymousSMPHandler { _, _ -> Result.success("manual-ref") }
      manualTransport.register(manualHandler)
      PopopxMeshBridgeProduction.installAnonymousHandler(transport = manualTransport, host = manualHost)
      assertTrue(manualTransport.currentHandler() === manualHandler)
      val manualDelivery = PopopxMeshBridgeProductionDelivery(
        enabled = { true },
        online = { true },
        contacts = { emptyList() },
        sendCarrier = { _, _ -> emptyList() },
        deleteInternal = { _, _ -> false },
        nowMillis = { now },
        anonymousTransport = manualTransport,
      )
      val manualReceipt = assertNotNull(
        manualDelivery.deliverBridgeEnvelope(envelopeFor(header, "anon-manual-0001")).getOrNull(),
      )
      assertEquals("manual-ref", manualReceipt.relayReference)
      assertTrue(manualBackend.calls.isEmpty())
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  private fun defaultLeg(fullLink: String): BlindLegCleanup =
    BlindLegCleanup(fullLink, null, null, null)

  @Test
  fun blindRelayHostMintsIsolatesReleasesAndPrunesReplyQueues() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val linkA = relayFullLink("a")
      val linkB = relayFullLink("b")
      val linkC = relayFullLink("c")
      val backend = FakeBlindRelayBackend()
      backend.invitations.add(PopopxBlindRelayInvitation(linkA, null, 701L))
      backend.invitations.add(PopopxBlindRelayInvitation(linkB, null, 702L))
      backend.invitations.add(PopopxBlindRelayInvitation(linkC, null, 703L))
      val host = PopopxBlindRelayProductionHost(backend = backend, nowMillis = { now })
      val beaconA = "beacon-reply-0001"
      val beaconB = "beacon-reply-0002"
      val beaconC = "beacon-reply-0003"
      val first = assertNotNull(host.mintReplyQueue(beaconA, now + 600_000L))
      assertFalse(first.reused)
      assertEquals(linkA, first.fullInvitationLink)
      assertEquals("reply-a", first.deliveryHeader.queueID)
      assertEquals(now + 600_000L, first.expiresAtMillis)
      assertEquals(1, host.activeReplyQueueCount())
      assertEquals(1, backend.createInvitationCalls)
      assertEquals(listOf(701L), backend.published.toList())
      assertTrue(PopopxSilentChatMask.hidesConnection(701L))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(linkA))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute("smp://peer-a@relay.example/reply-a"))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute("reply-a"))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(linkB))

      val reused = assertNotNull(host.mintReplyQueue(beaconA, now + 900_000L))
      assertTrue(reused.reused)
      assertEquals(linkA, reused.fullInvitationLink)
      assertEquals(now + 900_000L, reused.expiresAtMillis)
      assertEquals(1, backend.createInvitationCalls)
      assertEquals(listOf(701L), backend.published.toList())
      val reusedEarlier = assertNotNull(host.mintReplyQueue(beaconA, now + 500_000L))
      assertTrue(reusedEarlier.reused)
      assertEquals(now + 900_000L, reusedEarlier.expiresAtMillis)

      val second = assertNotNull(host.mintReplyQueue(beaconB, now + 600_000L))
      assertFalse(second.reused)
      assertEquals(linkB, second.fullInvitationLink)
      assertEquals("reply-b", second.deliveryHeader.queueID)
      assertEquals(2, host.activeReplyQueueCount())
      assertEquals(2, backend.createInvitationCalls)
      assertEquals(listOf(701L, 702L), backend.published.toList())
      assertTrue(PopopxSilentChatMask.hidesConnection(702L))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(linkA))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(linkB))

      host.bindInboundReply(919L, beaconA)
      assertTrue(PopopxSilentChatMask.hidesContact(919L))
      assertTrue(host.onInboundContact(null, 921L, linkB))
      assertTrue(PopopxSilentChatMask.hidesContact(921L))
      assertTrue(host.onInboundContact(701L, 919L, null))
      assertFalse(host.onInboundContact(9999L, 923L, relayFullLink("z")))
      assertFalse(PopopxSilentChatMask.hidesContact(923L))

      assertTrue(host.releaseReplyQueue(beaconA))
      assertFalse(host.releaseReplyQueue(beaconA))
      assertEquals(1, host.activeReplyQueueCount())
      assertEquals(listOf(919L), backend.deletedContacts.toList())
      assertEquals(BlindLegCleanup(linkA, null, 701L, 919L), backend.cleanedLegs.first())
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(linkA))
      assertFalse(PopopxSilentChatMask.hidesConnection(701L))
      assertFalse(PopopxSilentChatMask.hidesContact(919L))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(linkB))
      assertTrue(PopopxSilentChatMask.hidesContact(921L))

      backend.deleteContactResult = false
      assertFalse(host.releaseReplyQueue(beaconB))
      assertEquals(1, host.activeReplyQueueCount())
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(linkB))
      assertTrue(PopopxSilentChatMask.hidesContact(921L))
      backend.deleteContactResult = true
      assertEquals(1, host.prune(now))
      assertEquals(0, host.activeReplyQueueCount())
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(linkB))
      assertFalse(PopopxSilentChatMask.hidesConnection(702L))
      assertFalse(PopopxSilentChatMask.hidesContact(921L))

      val third = assertNotNull(host.mintReplyQueue(beaconC, now + 1_000L))
      assertFalse(third.reused)
      assertEquals(1, host.activeReplyQueueCount())
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(linkC))
      assertEquals(0, host.prune(now + 999L))
      assertEquals(1, host.activeReplyQueueCount())
      assertEquals(1, host.prune(now + 1_000L))
      assertEquals(0, host.activeReplyQueueCount())
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(linkC))
      assertFalse(PopopxSilentChatMask.hidesConnection(703L))
      assertTrue(backend.deletedConnections.contains(703L))
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun blindRelayHostRejectsInvalidMintsAndClearsLeases() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val shortOnly = "https://relay.example/c#${"A".repeat(43)}"
      val linkD = relayFullLink("d")
      val linkE = relayFullLink("e")
      val linkF = relayFullLink("f")
      val backend = FakeBlindRelayBackend()
      val host = PopopxBlindRelayProductionHost(backend = backend, nowMillis = { now })
      assertNull(host.mintReplyQueue("bad", now + 60_000L))
      assertNull(host.mintReplyQueue("beacon-invalid-0001", now))
      assertEquals(0, backend.createInvitationCalls)
      assertNull(host.mintReplyQueue("beacon-invalid-0002", now + 60_000L))
      assertEquals(1, backend.createInvitationCalls)

      backend.invitations.add(PopopxBlindRelayInvitation(shortOnly, null, 705L))
      assertNull(host.mintReplyQueue("beacon-invalid-0003", now + 60_000L))
      assertEquals(0, host.activeReplyQueueCount())
      assertEquals(listOf(705L), backend.deletedConnections.toList())
      assertEquals(BlindLegCleanup(shortOnly, null, 705L, null), backend.cleanedLegs.single())
      assertFalse(PopopxSilentChatMask.hidesConnection(705L))

      backend.publishError = IllegalStateException("publish failed")
      backend.invitations.add(PopopxBlindRelayInvitation(linkD, null, 706L))
      assertNull(host.mintReplyQueue("beacon-invalid-0004", now + 60_000L))
      assertEquals(0, host.activeReplyQueueCount())
      assertTrue(backend.published.contains(706L))
      assertTrue(backend.deletedConnections.contains(706L))
      assertTrue(backend.cleanedLegs.any { it.fullLink == linkD && it.connectionId == 706L })
      assertFalse(PopopxSilentChatMask.hidesConnection(706L))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(linkD))

      backend.publishError = null
      backend.invitations.add(PopopxBlindRelayInvitation(linkE, null, 707L))
      assertNotNull(host.mintReplyQueue("beacon-clear-0001", now + 60_000L))
      host.bindInboundReply(930L, "beacon-clear-0001")
      assertTrue(PopopxSilentChatMask.hidesConnection(707L))
      assertTrue(PopopxSilentChatMask.hidesContact(930L))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(linkE))
      host.clearAndCleanup()
      assertEquals(0, host.activeReplyQueueCount())
      assertFalse(PopopxSilentChatMask.hidesConnection(707L))
      assertFalse(PopopxSilentChatMask.hidesContact(930L))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(linkE))
      assertTrue(backend.deletedContacts.contains(930L))
      assertTrue(
        backend.cleanedLegs.any {
          it.fullLink == linkE && it.connectionId == 707L && it.contactId == 930L
        },
      )

      val asyncScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      try {
        val asyncBackend = FakeBlindRelayBackend()
        asyncBackend.invitations.add(PopopxBlindRelayInvitation(linkF, null, 708L))
        val asyncHost = PopopxBlindRelayProductionHost(
          backend = asyncBackend,
          nowMillis = { now },
          scope = asyncScope,
        )
        assertNotNull(asyncHost.mintReplyQueue("beacon-clear-0002", now + 60_000L))
        asyncHost.bindInboundReply(931L, "beacon-clear-0002")
        asyncHost.clear()
        assertEquals(0, asyncHost.activeReplyQueueCount())
        assertFalse(PopopxSilentChatMask.hidesConnection(708L))
        assertFalse(PopopxSilentChatMask.hidesContact(931L))
        assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(linkF))
        withTimeout(5_000) {
          while (!asyncBackend.deletedContacts.contains(931L)) delay(10)
        }
        assertEquals(BlindLegCleanup(linkF, null, 708L, 931L), asyncBackend.cleanedLegs.single())
      } finally {
        asyncScope.cancel()
      }
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun reverseRuntimeMintsIsolatesBindsAndReleasesDynamicReplyQueues() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    val islandIdentity = identitySeed(101)
    val bridgeIdentity = identitySeed(201)
    val islandSeed = ByteArray(32) { ((101 + it) and 0xFF).toByte() }
    val bridgeSeed = ByteArray(32) { ((201 + it) and 0xFF).toByte() }
    val islandHex = islandIdentity.meshPublicKeyHex
    val fullLink = relayFullLink("a")
    val mintedHeader = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(fullLink))
    val wireBridge = DuplexMeshWire(mtu = 4096)
    val wireIsland = DuplexMeshWire(mtu = 4096)
    wireBridge.peer = wireIsland
    wireIsland.peer = wireBridge
    val bridgeEngine = newEngine(fixedSecrets(hexEncode(bridgeSeed)), wireBridge, { now })
    val islandEngine = newEngine(fixedSecrets(hexEncode(islandSeed)), wireIsland, { now })
    assertEquals(bridgeIdentity.meshPublicKeyHex, bridgeEngine.localMeshPublicKeyHex)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val mintCalls = CopyOnWriteArrayList<Pair<String, Long>>()
    val released = CopyOnWriteArrayList<String>()
    val prunedAt = CopyOnWriteArrayList<Long>()
    val binds = CopyOnWriteArrayList<Pair<Long, String>>()
    val cleanedTemps = CopyOnWriteArrayList<Pair<Long, String>>()
    var clears = 0
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { true }, nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      engineProvider = { bridgeEngine },
      scope = scope,
      mintReplyQueue = { beaconId, expiresAtMillis ->
        mintCalls += beaconId to expiresAtMillis
        PopopxBlindRelayMintedQueue(
          beaconId = beaconId,
          fullInvitationLink = fullLink,
          deliveryHeader = mintedHeader,
          expiresAtMillis = expiresAtMillis + 1_000L,
          reused = false,
        )
      },
      releaseReplyQueue = { beaconId ->
        released += beaconId
        true
      },
      pruneBlindReplyQueues = { prunedAt += it },
      clearBlindReplyQueues = { clears += 1 },
      bindBlindReplyContact = { contactId, beaconId -> binds += contactId to beaconId },
      cleanupBridgeTempContact = { contactId, reason ->
        cleanedTemps += contactId to reason
        true
      },
    )
    try {
      runtime.attach(bridgeEngine)
      islandEngine.start("Island")
      bridgeEngine.start("Bridge")
      bridgeEngine.beginHandshake(islandEngine.localMeshPublicKeyHex)
      withTimeout(5_000) {
        while (
          bridgeEngine.meshPublicKeyHexForFingerprint(islandEngine.localMeshFingerprintHex) == null ||
          islandEngine.meshPublicKeyHexForFingerprint(bridgeEngine.localMeshFingerprintHex) == null
        ) {
          delay(10)
        }
      }
      val beaconId = "beacon-minted-0001"
      val frame = registrationFrame(beaconId, now, nonce(11), ttlSec = 600, islandPub = islandIdentity.publicKey)
      assertTrue(runtime.onReverseRegistration(islandHex, frame, 1))
      assertEquals(listOf(beaconId to (now + 600_000L)), mintCalls.toList())
      assertTrue(released.isEmpty())
      val grant = assertNotNull(runtime.blindBridge.issuedGrant(beaconId, now + 100L))
      assertEquals(fullLink, grant.replyBeacon.fullInvitationLink)
      assertEquals(mintedHeader.relayAddress, grant.replyBeacon.relayAddress)
      assertEquals("reply-a", grant.replyBeacon.queueId)

      val firstCarrierMessage = "reply-carrier-0001"
      assertTrue(
        runtime.handleInboundSmpCarrier(
          55L,
          carrierText(beaconId, firstCarrierMessage, ciphertext = byteArrayOf(5, 6, 7)),
        ),
      )
      assertEquals(listOf(55L to beaconId), binds.toList())
      runtime.onReverseDeliveryAck(islandHex, firstCarrierMessage)
      withTimeout(5_000) {
        while (released.isEmpty() || cleanedTemps.isEmpty()) delay(10)
      }
      assertEquals(listOf(beaconId), released.toList())
      assertEquals(listOf(55L to "reverse_delivery_ack"), cleanedTemps.toList())

      val secondBeacon = "beacon-minted-0002"
      val secondFrame = registrationFrame(secondBeacon, now, nonce(12), ttlSec = 600, islandPub = islandIdentity.publicKey)
      assertTrue(runtime.onReverseRegistration(islandHex, secondFrame, 1))
      assertEquals(2, mintCalls.size)
      val secondMessage = "reply-carrier-0002"
      assertTrue(
        runtime.handleInboundSmpCarrier(
          0L,
          carrierText(secondBeacon, secondMessage, ciphertext = byteArrayOf(4, 5)),
        ),
      )
      assertEquals(listOf(55L to beaconId, 0L to secondBeacon), binds.toList())
      runtime.onReverseDeliveryAck(islandHex, secondMessage)
      withTimeout(5_000) {
        while (secondBeacon !in released) delay(10)
      }
      delay(50)
      assertEquals(listOf(beaconId, secondBeacon), released.toList())
      assertEquals(listOf(55L to "reverse_delivery_ack"), cleanedTemps.toList())

      assertEquals(0, runtime.tickIsland())
      assertEquals(listOf(now), prunedAt.toList())
      runtime.clearTransient()
      assertEquals(1, clears)
    } finally {
      PopopxSilentChatMask.clear()
      runCatching { bridgeEngine.stop() }
      runCatching { islandEngine.stop() }
      bridgeEngine.shutdown()
      islandEngine.shutdown()
      scope.cancel()
    }
  }

  @Test
  fun reverseRuntimeShortMintedQueueGrantStaysUnderTransportLimitWithoutFullLink() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    val islandIdentity = identitySeed(103)
    val bridgeIdentity = identitySeed(203)
    val islandSeed = ByteArray(32) { ((103 + it) and 0xFF).toByte() }
    val bridgeSeed = ByteArray(32) { ((203 + it) and 0xFF).toByte() }
    val islandHex = islandIdentity.meshPublicKeyHex
    val fullLink = coreAnonymousInvitationLink()
    val fullHeader = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(fullLink))
    val shortLink = "https://relay.example/i#bGluay1pZA/${"A".repeat(43)}"
    val shortHeader = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(shortLink))
    assertNull(shortHeader.queueID)
    val wireBridge = DuplexMeshWire(mtu = 4096)
    val wireIsland = DuplexMeshWire(mtu = 4096)
    wireBridge.peer = wireIsland
    wireIsland.peer = wireBridge
    val bridgeEngine = newEngine(fixedSecrets(hexEncode(bridgeSeed)), wireBridge, { now })
    val islandEngine = newEngine(fixedSecrets(hexEncode(islandSeed)), wireIsland, { now })
    assertEquals(bridgeIdentity.meshPublicKeyHex, bridgeEngine.localMeshPublicKeyHex)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { true }, nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      engineProvider = { bridgeEngine },
      scope = scope,
      mintReplyQueue = { beaconId, expiresAtMillis ->
        PopopxBlindRelayMintedQueue(
          beaconId = beaconId,
          fullInvitationLink = fullLink,
          deliveryHeader = fullHeader,
          expiresAtMillis = expiresAtMillis + 1_000L,
          reused = false,
          shortInvitationLink = shortLink,
        )
      },
      releaseReplyQueue = { true },
    )
    try {
      runtime.attach(bridgeEngine)
      islandEngine.start("Island")
      bridgeEngine.start("Bridge")
      bridgeEngine.beginHandshake(islandEngine.localMeshPublicKeyHex)
      withTimeout(5_000) {
        while (
          bridgeEngine.meshPublicKeyHexForFingerprint(islandEngine.localMeshFingerprintHex) == null ||
          islandEngine.meshPublicKeyHexForFingerprint(bridgeEngine.localMeshFingerprintHex) == null
        ) {
          delay(10)
        }
      }
      val beaconId = "beacon-short-0001"
      val frame = registrationFrame(beaconId, now, nonce(13), ttlSec = 600, islandPub = islandIdentity.publicKey)
      assertTrue(runtime.onReverseRegistration(islandHex, frame, 1))
      val record = assertNotNull(runtime.blindBridge.issuedGrant(beaconId, now + 100L))
      val beacon = record.replyBeacon
      assertNull(beacon.fullInvitationLink)
      assertEquals(shortHeader.relayAddress, beacon.relayAddress)
      assertEquals(shortLink, beacon.queueId)
      assertTrue(beacon.isStructurallyValid)
      val deliveryHeader = assertNotNull(beacon.deliveryHeader)
      assertTrue(deliveryHeader.isValid)
      assertEquals(PopopxMeshSMPDeliveryHeader(shortHeader.relayAddress, shortLink, shortLink), deliveryHeader)
      val grant = assertNotNull(
        PopopxMeshReverseBeaconGrant.of(record.beaconId, islandIdentity.publicKey, beacon, record.issuedAtMs),
      )
      val grantText = assertNotNull(grant.encodedText())
      val wireBytes = grantText.encodeToByteArray().size
      assertTrue(wireBytes < 2048, "anonymous grant must fit under 2048 bytes, got $wireBytes")
      assertTrue(wireBytes < 600, "anonymous short-link grant should stay slim, got $wireBytes")
      val payload = assertNotNull(grant.encodedPayload())
      assertTrue(payload.encodeToByteArray().size < 2048)
      val rawJson = Base64.getUrlDecoder().decode(payload).decodeToString()
      assertFalse(rawJson.contains("\"full_link\""))
      assertFalse(rawJson.contains("kem_key"))
      assertTrue(rawJson.replace("\\/", "/").contains(shortLink))
      val parsed = assertNotNull(PopopxMeshReverseBeaconGrant.parse(grantText).getOrNull())
      assertEquals(grant, parsed)
      assertEquals(beacon, parsed.replyBeacon)
      assertNull(parsed.replyBeacon.fullInvitationLink)
    } finally {
      PopopxSilentChatMask.clear()
      runCatching { bridgeEngine.stop() }
      runCatching { islandEngine.stop() }
      bridgeEngine.shutdown()
      islandEngine.shutdown()
      scope.cancel()
    }
  }

  @Test
  fun reverseRuntimeRejectsInvalidShortMintedQueueWithoutFullLinkFallback() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    val island = identitySeed(104)
    val islandHex = island.meshPublicKeyHex
    val beaconId = "beacon-bad-short-0001"
    val frame = registrationFrame(beaconId, now, nonce(14), ttlSec = 600, islandPub = island.publicKey)
    val fullLink = coreAnonymousInvitationLink()
    val fullHeader = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(fullLink))
    val malformedShort = "https://relay.example/i#bGluay1pZA/${"A".repeat(42)}"
    val released = CopyOnWriteArrayList<String>()
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { true }, nowMillis = { now }),
      nowMillis = { now },
      networkOnline = { true },
      engineProvider = { null },
      mintReplyQueue = { id, expiresAtMillis ->
        PopopxBlindRelayMintedQueue(
          beaconId = id,
          fullInvitationLink = fullLink,
          deliveryHeader = fullHeader,
          expiresAtMillis = expiresAtMillis + 1_000L,
          reused = false,
          shortInvitationLink = malformedShort,
        )
      },
      releaseReplyQueue = { id ->
        released += id
        true
      },
    )
    assertFalse(runtime.onReverseRegistration(islandHex, frame, 1))
    assertEquals(listOf(beaconId), released.toList())
    assertNull(runtime.blindBridge.issuedGrant(beaconId, now + 100L))
  }

  @Test
  fun reverseRuntimeRejectsInvalidMintedQueuesAndReleasesOwnedOnes() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    val island = identitySeed(102)
    val islandHex = island.meshPublicKeyHex
    val beaconId = "beacon-mint-fail-0001"
    val frame = registrationFrame(beaconId, now, nonce(31), ttlSec = 60, islandPub = island.publicKey)
    val fullLink = relayFullLink("a")
    val header = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(fullLink))
    val shortOnly = "https://relay.example/c#${"A".repeat(43)}"
    fun minted(
      beacon: String = beaconId,
      link: String = fullLink,
      deliveryHeader: PopopxMeshSMPDeliveryHeader = header,
      expiresAtMillis: Long = now + 60_000L,
      reused: Boolean = false,
    ): PopopxBlindRelayMintedQueue =
      PopopxBlindRelayMintedQueue(
        beaconId = beacon,
        fullInvitationLink = link,
        deliveryHeader = deliveryHeader,
        expiresAtMillis = expiresAtMillis,
        reused = reused,
      )

    var mintCalls = 0
    val (nullMintOk, nullMintReleased) = registerWithMint(frame, islandHex, now) { _, _ ->
      mintCalls += 1
      null
    }
    assertFalse(nullMintOk)
    assertTrue(nullMintReleased.isEmpty())
    assertEquals(1, mintCalls)

    mintCalls = 0
    val (throwingMintOk, throwingMintReleased) = registerWithMint(frame, islandHex, now) { _, _ ->
      mintCalls += 1
      throw IllegalStateException("mint failed")
    }
    assertFalse(throwingMintOk)
    assertTrue(throwingMintReleased.isEmpty())
    assertEquals(1, mintCalls)

    mintCalls = 0
    val staleFrame = registrationFrame(
      beaconId,
      now - PopopxReverseMeshBridgeLimits.CLOCK_SKEW_MS - 1_000L,
      nonce(32),
      ttlSec = 60,
      islandPub = island.publicKey,
    )
    val (staleOk, staleReleased) = registerWithMint(staleFrame, islandHex, now) { _, _ ->
      mintCalls += 1
      minted()
    }
    assertFalse(staleOk)
    assertTrue(staleReleased.isEmpty())
    assertEquals(0, mintCalls)

    mintCalls = 0
    val (badSenderOk, badSenderReleased) = registerWithMint(frame, "zz", now) { _, _ ->
      mintCalls += 1
      minted()
    }
    assertFalse(badSenderOk)
    assertTrue(badSenderReleased.isEmpty())
    assertEquals(0, mintCalls)

    val (badFrameOk, badFrameReleased) = registerWithMint("nope", islandHex, now) { _, _ ->
      mintCalls += 1
      minted()
    }
    assertFalse(badFrameOk)
    assertTrue(badFrameReleased.isEmpty())
    assertEquals(0, mintCalls)

    val (engineNullOk, engineNullReleased) = registerWithMint(frame, islandHex, now) { _, _ -> minted() }
    assertFalse(engineNullOk)
    assertEquals(listOf(beaconId), engineNullReleased)

    val (mismatchOk, mismatchReleased) = registerWithMint(frame, islandHex, now) { _, _ ->
      minted(beacon = "other-beacon-0001")
    }
    assertFalse(mismatchOk)
    assertEquals(listOf(beaconId), mismatchReleased)

    val (badLinkOk, badLinkReleased) = registerWithMint(frame, islandHex, now) { _, _ -> minted(link = shortOnly) }
    assertFalse(badLinkOk)
    assertEquals(listOf(beaconId), badLinkReleased)

    val (expiredOk, expiredReleased) = registerWithMint(frame, islandHex, now) { _, _ ->
      minted(expiresAtMillis = now + 59_000L)
    }
    assertFalse(expiredOk)
    assertEquals(listOf(beaconId), expiredReleased)

    val (reusedOk, reusedReleased) = registerWithMint(frame, islandHex, now) { _, _ ->
      minted(link = shortOnly, reused = true)
    }
    assertFalse(reusedOk)
    assertTrue(reusedReleased.isEmpty())

    val seamPruned = CopyOnWriteArrayList<Long>()
    var seamClears = 0
    val seamRuntime = PopopxReverseMeshRuntime(
      nowMillis = { now },
      networkOnline = { true },
      engineProvider = { null },
      pruneBlindReplyQueues = { seamPruned += it },
      clearBlindReplyQueues = { seamClears += 1 },
    )
    assertEquals(0, seamRuntime.tickIsland())
    assertEquals(listOf(now), seamPruned.toList())
    seamRuntime.clearTransient()
    assertEquals(1, seamClears)
  }


  @Test
  fun blindRelayHostMintsReplyQueueFromCoreAnonymousInvitationLink() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val fullLink = coreAnonymousInvitationLink()
      assertTrue(fullLink.encodeToByteArray().size > 512)
      val shortLink = "https://relay.example/i#bGluay1pZA/${"A".repeat(43)}"
      val otherLink = relayFullLink("o")
      val backend = FakeBlindRelayBackend()
      backend.invitations.add(PopopxBlindRelayInvitation(fullLink, shortLink, 83L))
      val host = PopopxBlindRelayProductionHost(
        backend = backend,
        nowMillis = { now },
        deliveryTtlMillis = 1_000L,
        contactReadyTimeoutMillis = 500L,
      )
      val minted = assertNotNull(host.mintReplyQueue("beacon-core-link-0001", now + 600_000L))
      assertFalse(minted.reused)
      assertEquals("beacon-core-link-0001", minted.beaconId)
      assertEquals(fullLink, minted.fullInvitationLink)
      assertEquals(shortLink, minted.shortInvitationLink)
      assertEquals(now + 600_000L, minted.expiresAtMillis)
      val reused = assertNotNull(host.mintReplyQueue("beacon-core-link-0001", now + 900_000L))
      assertTrue(reused.reused)
      assertEquals(fullLink, reused.fullInvitationLink)
      assertEquals(shortLink, reused.shortInvitationLink)
      assertEquals(now + 900_000L, reused.expiresAtMillis)
      val expectedHeader = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(fullLink))
      assertEquals(expectedHeader, minted.deliveryHeader)
      assertEquals("3456-w==", minted.deliveryHeader.queueID)
      assertTrue(minted.deliveryHeader.isValid)
      assertEquals(1, backend.createInvitationCalls)
      assertEquals(listOf(83L), backend.published.toList())
      assertTrue(backend.deletedConnections.isEmpty())
      assertTrue(PopopxSilentChatMask.hidesConnection(83L))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(popopxChatLink(fullLink)))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(minted.deliveryHeader.relayAddress))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute("3456-w=="))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(shortLink))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(otherLink))
      val direct = ChatInfo.Direct(
        Contact.sampleData.copy(
          contactId = 83L,
          profile = LocalProfile.sampleData.copy(contactLink = fullLink),
        ),
      )
      assertTrue(popopxHidesSilentChat(direct))
      val pending = PendingContactConnection(
        pccConnId = 83L,
        pccAgentConnId = "agent-83",
        pccConnStatus = ConnStatus.Prepared,
        viaContactUri = false,
        connLinkInv = CreatedConnLink(fullLink, shortLink),
        localAlias = "",
        createdAt = Instant.fromEpochMilliseconds(now),
        updatedAt = Instant.fromEpochMilliseconds(now),
      )
      assertTrue(popopxHidesSilentChat(ChatInfo.ContactConnection(pending)))
      val otherDirect = ChatInfo.Direct(
        Contact.sampleData.copy(
          contactId = 84L,
          profile = LocalProfile.sampleData.copy(contactLink = otherLink),
        ),
      )
      assertFalse(popopxHidesSilentChat(otherDirect))

      assertTrue(host.releaseReplyQueue("beacon-core-link-0001"))
      assertEquals(0, host.activeReplyQueueCount())
      assertEquals(listOf(83L), backend.deletedConnections.toList())
      assertEquals(BlindLegCleanup(fullLink, shortLink, 83L, null), backend.cleanedLegs.single())
      assertFalse(PopopxSilentChatMask.hidesConnection(83L))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(popopxChatLink(fullLink)))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(minted.deliveryHeader.relayAddress))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute("3456-w=="))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(shortLink))
      assertFalse(popopxHidesSilentChat(direct))
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun reverseBeaconNackCodecControlFrameAndIslandLedgerAreStrict() {
    val nack = assertNotNull(PopopxReverseMeshBeaconNack.of("beacon-nack-0001", "mint_unavailable"))
    assertTrue(nack.isStructurallyValid)
    assertEquals(1, nack.v)
    assertEquals("beacon-nack-0001", nack.beaconId)
    assertEquals("mint_unavailable", nack.reason)
    val payload = assertNotNull(nack.encodedPayload())
    val text = assertNotNull(nack.encodedText())
    assertEquals("PPXREV1_REG_NACK:", PopopxReverseMeshBeaconNack.WIRE_PREFIX)
    assertEquals(PopopxReverseMeshBeaconNack.WIRE_PREFIX + payload, text)
    assertTrue(text.encodeToByteArray().size <= PopopxReverseMeshBridgeLimits.MAX_NACK_TEXT_BYTES)
    val rawJson = Base64.getUrlDecoder().decode(payload).decodeToString()
    val positions = listOf("\"beacon_id\"", "\"reason\"", "\"v\"").map { rawJson.indexOf(it) }
    assertTrue(positions.all { it >= 0 })
    assertEquals(positions.sorted(), positions, "nack JSON keys must stay sorted")
    assertEquals(nack, PopopxReverseMeshBeaconNack.parse(text).getOrNull())
    assertEquals(nack, PopopxReverseMeshBeaconNack.decode(text))
    val frame = PopopxMeshControlFrame.ReverseBeaconNack(payload)
    assertEquals(text, frame.text)
    assertEquals(frame, PopopxMeshControlFrame.of(text))
    assertEquals(PopopxMeshMessageType.REVERSE_BEACON_NACK, frame.messageType)
    assertTrue(PopopxSysMarker.isSignalText(text))
    assertTrue(PopopxSysMarker.isSignalText(" \t$text\r\n"))
    assertNull(PopopxMeshControlFrame.of(PopopxMeshControlFrame.REVERSE_BEACON_NACK_PREFIX))
    assertNull(
      PopopxMeshControlFrame.of(
        PopopxMeshControlFrame.REVERSE_BEACON_NACK_PREFIX +
          "A".repeat(PopopxMeshControlFrame.MAX_REVERSE_NACK_ARGUMENT_LENGTH + 1),
      ),
    )

    assertNull(PopopxReverseMeshBeaconNack.of("short", "mint_unavailable"))
    assertNull(PopopxReverseMeshBeaconNack.of("beacon-nack-0001", "Bad Reason"))
    assertNull(PopopxReverseMeshBeaconNack.of("beacon-nack-0001", "x".repeat(65)))
    assertNull(PopopxReverseMeshBeaconNack.of("beacon-nack-0001", ""))
    assertEquals(
      PopopxMeshReverseError.INVALID_PAYLOAD,
      reverseErrorOf(PopopxReverseMeshBeaconNack.parse("nope")),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_PAYLOAD,
      reverseErrorOf(PopopxReverseMeshBeaconNack.parse(PopopxReverseMeshBeaconNack.WIRE_PREFIX + "!!not-base64!!")),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_PAYLOAD,
      reverseErrorOf(
        PopopxReverseMeshBeaconNack.parse(
          PopopxReverseMeshBeaconNack.WIRE_PREFIX + "A".repeat(PopopxReverseMeshBridgeLimits.MAX_NACK_TEXT_BYTES),
        ),
      ),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_PAYLOAD,
      reverseErrorOf(PopopxReverseMeshBeaconNack.parse(text + "=")),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_PAYLOAD,
      reverseErrorOf(
        PopopxReverseMeshBeaconNack.parse(
          PopopxReverseMeshBeaconNack.WIRE_PREFIX +
            b64url("""{"beacon_id":"beacon-nack-0001","reason":"mint_unavailable","v":1,"x":1}"""),
        ),
      ),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_PAYLOAD,
      reverseErrorOf(
        PopopxReverseMeshBeaconNack.parse(
          PopopxReverseMeshBeaconNack.WIRE_PREFIX +
            b64url("""{"beacon_id":"beacon-nack-0001","reason":"mint_unavailable","v":1,"v":1}"""),
        ),
      ),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_VERSION,
      reverseErrorOf(
        PopopxReverseMeshBeaconNack.parse(
          PopopxReverseMeshBeaconNack.WIRE_PREFIX +
            b64url("""{"beacon_id":"beacon-nack-0001","reason":"mint_unavailable","v":2}"""),
        ),
      ),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_BEACON_ID,
      reverseErrorOf(
        PopopxReverseMeshBeaconNack.parse(
          PopopxReverseMeshBeaconNack.WIRE_PREFIX +
            b64url("""{"beacon_id":"short","reason":"mint_unavailable","v":1}"""),
        ),
      ),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_PAYLOAD,
      reverseErrorOf(
        PopopxReverseMeshBeaconNack.parse(
          PopopxReverseMeshBeaconNack.WIRE_PREFIX +
            b64url("""{"beacon_id":"beacon-nack-0001","reason":"Bad Reason","v":1}"""),
        ),
      ),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_PAYLOAD,
      reverseErrorOf(
        PopopxReverseMeshBeaconNack.parse(
          PopopxReverseMeshBeaconNack.WIRE_PREFIX +
            b64url("""{"beacon_id":"beacon-nack-0001","reason":"mint_unavailable"}"""),
        ),
      ),
    )

    val now = 1_800_000_000_000L
    val island = identitySeed(101)
    val bridge = identitySeed(201)
    val otherBridge = identitySeed(251)
    val beaconIds = ArrayDeque(listOf("beacon-nack-0001", "beacon-nack-0002"))
    var nonceCounter = 77
    val ledger = PopopxMeshBlindRelayIsland(
      admissionProvider = { true },
      nowMillis = { now },
      beaconIDProvider = { beaconIds.removeFirst() },
      nonceProvider = { nonce(nonceCounter++) },
      ttlSeconds = 600,
    )
    val first = assertNotNull(
      ledger.prepareAnonymousRegistration(bridge.meshPublicKeyHex, island, now = now).getOrNull(),
    )
    val second = assertNotNull(
      ledger.prepareAnonymousRegistration(bridge.meshPublicKeyHex, island, now = now + 1_000L).getOrNull(),
    )
    assertEquals(2, ledger.count(now + 1_000L))
    val firstNack = assertNotNull(
      assertNotNull(PopopxReverseMeshBeaconNack.of(first.beaconId, "mint_unavailable")).encodedText(),
    )
    val secondNack = assertNotNull(
      assertNotNull(PopopxReverseMeshBeaconNack.of(second.beaconId, "mint_unavailable")).encodedText(),
    )
    val unknownNack = assertNotNull(
      assertNotNull(PopopxReverseMeshBeaconNack.of("beacon-nack-9999", "mint_unavailable")).encodedText(),
    )
    assertEquals(
      PopopxMeshReverseError.UNAUTHORIZED_SENDER,
      reverseErrorOf(ledger.acceptNack(firstNack, "zz", now + 2_000L)),
    )
    assertEquals(
      PopopxMeshReverseError.BEACON_OWNED_BY_OTHER_PEER,
      reverseErrorOf(ledger.acceptNack(firstNack, otherBridge.meshPublicKeyHex, now + 2_000L)),
    )
    assertEquals(2, ledger.count(now + 2_000L))
    assertEquals(
      PopopxMeshReverseError.UNKNOWN_BEACON,
      reverseErrorOf(ledger.acceptNack(unknownNack, bridge.meshPublicKeyHex, now + 2_000L)),
    )
    assertEquals(
      PopopxMeshReverseError.INVALID_PAYLOAD,
      reverseErrorOf(ledger.acceptNack("PPXREV1_REG_NACK:!!", bridge.meshPublicKeyHex, now + 2_000L)),
    )
    val acceptedSecond = assertNotNull(
      ledger.acceptNack(secondNack, bridge.meshPublicKeyHex.uppercase(), now + 2_000L).getOrNull(),
    )
    assertEquals(second.beaconId, acceptedSecond.beaconId)
    assertEquals("mint_unavailable", acceptedSecond.reason)
    assertEquals(1, ledger.count(now + 2_000L))
    assertFalse(ledger.shouldRegisterOrRefresh(bridge.meshPublicKeyHex, now + 2_000L))
    assertNotNull(ledger.acceptNack(firstNack, bridge.meshPublicKeyHex, now + 3_000L).getOrNull())
    assertEquals(0, ledger.count(now + 3_000L))
    assertTrue(ledger.shouldRegisterOrRefresh(bridge.meshPublicKeyHex, now + 3_000L))
  }

  @Test
  fun reverseRuntimeSendsTypedNackWhenMintUnavailable() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    val islandIdentity = identitySeed(101)
    val bridgeIdentity = identitySeed(201)
    val islandSeed = ByteArray(32) { ((101 + it) and 0xFF).toByte() }
    val bridgeSeed = ByteArray(32) { ((201 + it) and 0xFF).toByte() }
    val islandHex = islandIdentity.meshPublicKeyHex
    val bridgeHex = bridgeIdentity.meshPublicKeyHex
    val wireBridge = DuplexMeshWire(mtu = 4096)
    val wireIsland = DuplexMeshWire(mtu = 4096)
    wireBridge.peer = wireIsland
    wireIsland.peer = wireBridge
    val bridgeEngine = newEngine(fixedSecrets(hexEncode(bridgeSeed)), wireBridge, { now })
    val islandEngine = newEngine(fixedSecrets(hexEncode(islandSeed)), wireIsland, { now })
    assertEquals(bridgeHex, bridgeEngine.localMeshPublicKeyHex)
    assertEquals(islandHex, islandEngine.localMeshPublicKeyHex)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val islandAdvanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties()))
    islandAdvanced.setAllowAnonymousBridge(true)
    val islandLedger = PopopxMeshBlindRelayIsland(
      admissionProvider = { true },
      nowMillis = { now },
      beaconIDProvider = { "beacon-nack-e2e-0001" },
      nonceProvider = { nonce(91) },
      ttlSeconds = 600,
    )
    val islandRuntime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      advanced = islandAdvanced,
      nowMillis = { now },
      engineProvider = { islandEngine },
      scope = scope,
      blindIsland = islandLedger,
    )
    val bridgeRuntime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { true }, nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      engineProvider = { bridgeEngine },
      scope = scope,
      mintReplyQueue = { _, _ -> null },
    )
    val receivedNacks = CopyOnWriteArrayList<Triple<String, String, Boolean>>()
    val listener = object : PopopxReverseMeshEngineListener {
      override suspend fun onReverseRegistration(
        senderMeshPublicKeyHex: String,
        frameText: String,
        hopCount: Int,
      ): Boolean = islandRuntime.onReverseRegistration(senderMeshPublicKeyHex, frameText, hopCount)

      override suspend fun onReverseCarrier(
        senderMeshPublicKeyHex: String,
        envelopeId: String,
        carrierText: String,
        hopCount: Int,
      ): Boolean = islandRuntime.onReverseCarrier(senderMeshPublicKeyHex, envelopeId, carrierText, hopCount)

      override suspend fun onReverseDeliveryAck(senderMeshPublicKeyHex: String, messageId: String) {
        islandRuntime.onReverseDeliveryAck(senderMeshPublicKeyHex, messageId)
      }

      override suspend fun onReverseBeaconNack(
        senderMeshPublicKeyHex: String,
        frameText: String,
        hopCount: Int,
      ): Boolean {
        val accepted = islandRuntime.onReverseBeaconNack(senderMeshPublicKeyHex, frameText, hopCount)
        receivedNacks += Triple(senderMeshPublicKeyHex, frameText, accepted)
        return accepted
      }
    }
    try {
      bridgeRuntime.attach(bridgeEngine)
      islandEngine.setReverseBridgeListener(listener)
      islandEngine.start("Island")
      bridgeEngine.start("Bridge")
      bridgeEngine.beginHandshake(islandEngine.localMeshPublicKeyHex)
      withTimeout(5_000) {
        while (
          bridgeEngine.meshPublicKeyHexForFingerprint(islandEngine.localMeshFingerprintHex) == null ||
          islandEngine.meshPublicKeyHexForFingerprint(bridgeEngine.localMeshFingerprintHex) == null
        ) {
          delay(10)
        }
      }
      val bundle = assertNotNull(
        islandLedger.prepareAnonymousRegistration(
          bridgeMeshPublicKeyHex = bridgeHex,
          islandIdentity = islandIdentity,
          ttlSec = 600,
          now = now,
        ).getOrNull(),
      )
      assertEquals(1, islandLedger.count(now))
      assertFalse(bridgeRuntime.onReverseRegistration(islandHex, bundle.registrationText, 1))
      withTimeout(5_000) {
        while (receivedNacks.isEmpty()) delay(10)
      }
      val (sender, frameText, accepted) = receivedNacks.single()
      assertEquals(bridgeHex, sender)
      assertTrue(frameText.startsWith(PopopxReverseMeshBeaconNack.WIRE_PREFIX))
      assertTrue(accepted)
      val decoded = assertNotNull(PopopxReverseMeshBeaconNack.parse(frameText).getOrNull())
      assertEquals("beacon-nack-e2e-0001", decoded.beaconId)
      assertEquals("mint_unavailable", decoded.reason)
      assertEquals(0, islandLedger.count(now))
      assertTrue(islandLedger.shouldRegisterOrRefresh(bridgeHex, now))
      assertTrue(PopopxSysMarker.isSignalText(frameText))
    } finally {
      runCatching { bridgeEngine.stop() }
      runCatching { islandEngine.stop() }
      bridgeEngine.shutdown()
      islandEngine.shutdown()
      scope.cancel()
    }
  }


  @Test
  fun relayContactStoreHidesDirectChatUntilCleared() {
    val relayContactId = 987_654_322L
    val relayStore = PopopxMeshRelayContactsStore.shared
    val wasMarked = relayStore.isRelayContact(relayContactId)
    PopopxSilentChatMask.clear()
    val direct = ChatInfo.Direct(
      Contact.sampleData.copy(
        contactId = relayContactId,
        profile = LocalProfile.sampleData.copy(
          profileId = relayContactId,
          displayName = "ZestyRelay",
          fullName = "ZestyRelay",
        ),
      ),
    )
    try {
      if (!wasMarked) assertTrue(relayStore.mark(relayContactId))
      assertTrue(popopxHidesSilentChat(direct))
      assertTrue(PopopxMeshRelayContactsStore.shared.isRelayContact(relayContactId))
    } finally {
      if (!wasMarked) relayStore.remove(relayContactId)
    }
    assertFalse(popopxHidesSilentChat(direct))
    assertFalse(PopopxSilentChatMask.hidesContact(relayContactId))
  }

  @Test
  fun bridgeCarrierFromEstablishedFriendDoesNotHideFriendAsRelayContact() = runBlocking<Unit> {
    val vector = loadVector()
    val now = 1_800_000_000_000L
    val targetContactId = 10L
    val friendRelayContactId = 5L
    val anonymousRelayContactId = 12L
    val islandIdentity = assertNotNull(PopopxMeshIdentity.of(hexDecode(vector.getValue("island_priv_hex"))))
    val islandHex = islandIdentity.meshPublicKeyHex
    val relayStore = PopopxMeshRelayContactsStore.inMemory()
    val inbox = PopopxSyntheticInboxStore.inMemory()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val runtime = PopopxReverseMeshRuntime(
      registry = PopopxReverseBridgeRegistry(allowPeer = { false }, nowMillis = { now }),
      islandBeacons = PopopxReverseIslandBeacons(nowMillis = { now }),
      responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now }),
      advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
      nowMillis = { now },
      networkOnline = { true },
      directContactIds = { setOf(friendRelayContactId, targetContactId) },
      sendSmpText = { _, _ -> listOf(9201L) },
      deleteInternal = { _, _ -> true },
      deliverInbound = { _, _ -> true },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      scope = scope,
      resolveBridgeSender = { sender -> if (sender == islandHex) targetContactId else null },
      syntheticInbox = inbox,
      offlineQueue = PopopxOfflineQueue.inMemory(),
      relayContactsStore = relayStore,
      isAnonymousRelayContact = { it == anonymousRelayContactId },
    )
    PopopxBridgeIncomingChats.reset()
    try {
      val opened = PopopxMeshBridgeOpened(
        text = "relay routed",
        senderPublicKey = islandIdentity.publicKey,
      )
      val liveBeacon = replyBeacon(
        beaconId = "beacon-relay-friend-0001",
        islandPub = islandIdentity.publicKey,
        expiresAt = now + 10_000L,
        relayAddress = "smp://relay.popopx.test",
        queueId = "queue-relay-friend",
      )
      assertTrue(relayStore.mark(friendRelayContactId))
      val friendOutcome = assertNotNull(
        runtime.receiveBridgeMessage(
          relayContactId = friendRelayContactId,
          messageId = "bridge-relay-friend-0001",
          opened = opened,
          payload = PopopxReverseBridgePayload("relay routed", liveBeacon),
          now = now,
        )
      )
      assertTrue(friendOutcome.delivered)
      assertEquals(targetContactId, friendOutcome.targetContactId)
      assertFalse(
        relayStore.isRelayContact(friendRelayContactId),
        "established friend must not stay hidden as a relay contact",
      )
      assertEquals(friendRelayContactId, PopopxBridgeIncomingChats.relayContact(targetContactId))

      val anonOutcome = assertNotNull(
        runtime.receiveBridgeMessage(
          relayContactId = anonymousRelayContactId,
          messageId = "bridge-relay-anon-0001",
          opened = opened,
          payload = PopopxReverseBridgePayload("relay routed", liveBeacon),
          now = now + 1,
        )
      )
      assertTrue(anonOutcome.delivered)
      assertEquals(targetContactId, anonOutcome.targetContactId)
      assertTrue(
        relayStore.isRelayContact(anonymousRelayContactId),
        "anonymous relay leg must stay hidden as a relay contact",
      )
    } finally {
      PopopxBridgeIncomingChats.reset()
      scope.cancel()
    }
  }

  @Test
  fun blindRelayHostAnonymousLegPredicateOnlyTracksTemporaryRelays() = runBlocking<Unit> {
    PopopxSilentChatMask.clear()
    try {
      val backend = FakeBlindRelayBackend()
      val host = PopopxBlindRelayProductionHost(backend = backend, nowMillis = { 1_800_000_000_000L })
      val baseConn = assertNotNull(Contact.sampleData.activeConn)
      val request = Contact.sampleData.copy(
        contactId = 941L,
        activeConn = baseConn.copy(connId = 301L, connStatus = ConnStatus.Prepared),
        contactRequestId = 561L,
      )
      val normal = Contact.sampleData.copy(contactId = 949L)
      assertFalse(host.isAnonymousRelayLeg(0L))
      assertFalse(host.isAnonymousRelayLeg(-1L))
      assertFalse(host.isAnonymousRelayLeg(normal.contactId))

      assertTrue(host.premaskInboundContact(request))
      assertTrue(host.isAnonymousRelayLeg(request.contactId))
      assertTrue(host.cleanupInboundContact(request.contactId, "bridge_carrier_routed"))
      assertFalse(host.isAnonymousRelayLeg(request.contactId))

      assertTrue(host.markInboundTemporaryContact(request))
      assertTrue(host.isAnonymousRelayLeg(request.contactId))
      assertTrue(host.cleanupInboundContact(request.contactId, "bridge_carrier_routed"))
      assertFalse(host.isAnonymousRelayLeg(request.contactId))
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun preparedLeaseMarksReadyOnInboundContactWhileInternalIdentityIsSkipped() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val fullLink = relayFullLink("a")
      val header = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(fullLink))
      val gate = CompletableDeferred<Unit>()
      val backend = FakeBlindRelayBackend()
      backend.preparedRoute = PopopxBlindRelayDeliveryRoute.Temporary(912L, 811L)
      backend.awaitPreparedContactId = 912L
      backend.onAwaitPrepared = { _, _ -> gate.await() }
      val host = PopopxBlindRelayProductionHost(
        backend = backend,
        nowMillis = { now },
        deliveryTtlMillis = 5_000L,
        contactReadyTimeoutMillis = 1_234L,
      )
      val transport = PopopxAnonymousSMPTransport()
      PopopxMeshBridgeProduction.installAnonymousHandler(transport = transport, host = host)
      val delivery = PopopxMeshBridgeProductionDelivery(
        enabled = { true },
        online = { true },
        contacts = { emptyList() },
        sendCarrier = { _, _ -> emptyList() },
        deleteInternal = { _, _ -> false },
        nowMillis = { now },
        anonymousTransport = transport,
      )
      val job = async {
        delivery.deliverBridgeEnvelope(envelopeFor(header, "prepared-identity-0001"))
      }
      withTimeout(1_000L) {
        while (backend.awaitPreparedCalls.isEmpty()) delay(5L)
      }
      assertEquals(1, host.activeDeliveryCount())
      assertTrue(PopopxSilentChatMask.hidesContact(912L))
      assertFalse(PopopxSilentChatMask.isContactReady(912L))

      val baseConn = assertNotNull(Contact.sampleData.activeConn)
      val leaseContact = Contact.sampleData.copy(
        contactId = 912L,
        activeConn = baseConn.copy(connId = 811L, connStatus = ConnStatus.SndReady),
        profile = LocalProfile.sampleData.copy(
          profileId = 912L,
          displayName = "RelayLease",
          fullName = "RelayLease",
        ),
      )
      assertTrue(host.markInboundTemporaryContact(leaseContact))
      assertEquals(0, host.activeInboundTempCount())
      val peer = PopopxMeshIdentity.generate()
      assertNull(
        PopopxMeshIdentityExchange.adoptFromSmp(
          contactId = 912L,
          rawText = "PPXID1:${peer.meshPublicKeyHex}",
          store = PopopxMeshContactLinkStore(FakeMeshSecrets()),
        )
      )
      assertTrue(host.onInboundContact(811L, 912L, leaseContact.contactLink, ready = true))
      assertTrue(PopopxSilentChatMask.isContactReady(912L))
      assertEquals(1, host.activeDeliveryCount())

      gate.complete(Unit)
      val receipt = assertNotNull(job.await().getOrNull())
      assertEquals("smp-anon-912-1202", receipt.relayReference)
      assertEquals(listOf(912L to 1_234L), backend.awaitPreparedCalls.toList())
      assertTrue(backend.sent.isNotEmpty())
      assertEquals(1, host.awaitingAckDeliveryCount())
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun identityFrameMasksPreparedLeaseWithoutMarkingReadyUntilCoreSndReady() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val link = relayFullLink("b")
      val backend = FakeBlindRelayBackend()
      backend.invitations.add(PopopxBlindRelayInvitation(link, null, 705L))
      val host = PopopxBlindRelayProductionHost(backend = backend, nowMillis = { now })
      assertNotNull(host.mintReplyQueue("beacon-identity-0001", now + 60_000L))

      val baseConn = assertNotNull(Contact.sampleData.activeConn)
      val prepared = Contact.sampleData.copy(
        contactId = 919L,
        localDisplayName = "PreparedLease",
        profile = LocalProfile.sampleData.copy(
          profileId = 919L,
          displayName = "PreparedLease",
          fullName = "PreparedLease",
        ),
        activeConn = baseConn.copy(connId = 705L, connStatus = ConnStatus.Prepared),
        contactRequestId = 554L,
      )
      assertFalse(prepared.sndReady)
      assertTrue(host.markInboundTemporaryContact(prepared))
      val peer = PopopxMeshIdentity.generate()
      assertNull(
        PopopxMeshIdentityExchange.adoptFromSmp(
          contactId = 919L,
          rawText = "PPXID1:${peer.meshPublicKeyHex}",
          store = PopopxMeshContactLinkStore(FakeMeshSecrets()),
        )
      )
      assertTrue(host.onInboundIdentity(prepared))
      assertTrue(PopopxSilentChatMask.hidesContact(919L))
      assertFalse(PopopxSilentChatMask.isContactReady(919L))
      assertEquals(1, host.activeReplyQueueCount())

      val sendReady = prepared.copy(
        activeConn = baseConn.copy(connId = 705L, connStatus = ConnStatus.SndReady),
      )
      assertTrue(sendReady.sndReady)
      assertTrue(host.onInboundIdentity(sendReady))
      assertTrue(PopopxSilentChatMask.isContactReady(919L))
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun preparedAnonymousRouteWaitsForReadinessThenDeliversAndCleansTemporaryContact() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val fullLink = relayFullLink("a")
      val header = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(fullLink))
      val backend = FakeBlindRelayBackend()
      backend.preparedRoute = PopopxBlindRelayDeliveryRoute.Temporary(912L, 811L)
      backend.awaitContactId = null
      backend.awaitPreparedContactId = 912L
      val host = PopopxBlindRelayProductionHost(
        backend = backend,
        nowMillis = { now },
        deliveryTtlMillis = 5_000L,
        contactReadyTimeoutMillis = 1_234L,
      )
      val transport = PopopxAnonymousSMPTransport()
      PopopxMeshBridgeProduction.installAnonymousHandler(transport = transport, host = host)
      val delivery = PopopxMeshBridgeProductionDelivery(
        enabled = { true },
        online = { true },
        contacts = { emptyList() },
        sendCarrier = { _, _ -> emptyList() },
        deleteInternal = { _, _ -> false },
        nowMillis = { now },
        anonymousTransport = transport,
      )
      val envelope = envelopeFor(header, "prepared-temp-0001")
      val expectedCarrierText = assertNotNull(
        assertNotNull(PopopxMeshBridgeCarrier.of(envelope)).encodedText(),
      )
      val receipt = assertNotNull(delivery.deliverBridgeEnvelope(envelope).getOrNull())
      assertEquals("smp-anon-912-1202", receipt.relayReference)
      assertEquals(listOf(fullLink to expectedCarrierText), backend.prepareCalls.toList())
      assertEquals(listOf(912L to 1_234L), backend.awaitPreparedCalls.toList())
      assertEquals(listOf(912L to expectedCarrierText), backend.sent.toList())
      assertEquals(listOf(912L to listOf(1201L, 1202L)), backend.deletedInternal.toList())
      assertTrue(backend.connectedLinks.isEmpty())
      assertTrue(backend.published.isEmpty())
      assertEquals(
        listOf("send:912", "deleteInternal:912"),
        backend.calls.toList(),
      )
      assertEquals(1, host.activeDeliveryCount())
      assertEquals(1, host.awaitingAckDeliveryCount())
      assertTrue(backend.deletedContacts.isEmpty())
      assertTrue(backend.deletedConnections.isEmpty())
      assertTrue(backend.cleanedLegs.isEmpty())
      assertTrue(PopopxSilentChatMask.hidesConnection(811L))
      assertTrue(PopopxSilentChatMask.hidesContact(912L))
      assertTrue(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))

      assertTrue(host.cleanupInboundContact(912L, "bridge_ack_forwarded"))
      assertEquals(
        listOf(
          "send:912",
          "deleteInternal:912",
          "deleteContact:912",
          "deleteConnection:811",
          "cleanupLeg:811:912",
        ),
        backend.calls.toList(),
      )
      assertEquals(listOf(811L), backend.deletedConnections.toList())
      assertEquals(0, host.activeDeliveryCount())
      assertFalse(PopopxSilentChatMask.hidesConnection(811L))
      assertFalse(PopopxSilentChatMask.hidesContact(912L))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun preparedAnonymousRouteFailsClosedWhenContactNotReadyOrPlanRejected() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val fullLink = relayFullLink("a")
      val header = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(fullLink))
      fun deliveryFor(
        backend: FakeBlindRelayBackend,
        host: PopopxBlindRelayProductionHost,
      ): PopopxMeshBridgeProductionDelivery {
        val transport = PopopxAnonymousSMPTransport()
        PopopxMeshBridgeProduction.installAnonymousHandler(transport = transport, host = host)
        return PopopxMeshBridgeProductionDelivery(
          enabled = { true },
          online = { true },
          contacts = { emptyList() },
          sendCarrier = { _, _ -> emptyList() },
          deleteInternal = { _, _ -> false },
          nowMillis = { now },
          anonymousTransport = transport,
        )
      }

      val notReadyBackend = FakeBlindRelayBackend()
      notReadyBackend.preparedRoute = PopopxBlindRelayDeliveryRoute.Temporary(912L, 811L)
      notReadyBackend.awaitPreparedContactId = null
      val notReadyHost = PopopxBlindRelayProductionHost(
        backend = notReadyBackend,
        nowMillis = { now },
        deliveryTtlMillis = 5_000L,
        contactReadyTimeoutMillis = 321L,
      )
      assertEquals(
        PopopxMeshBridgeError.DeliveryUnavailable,
        deliveryFor(notReadyBackend, notReadyHost)
          .deliverBridgeEnvelope(envelopeFor(header, "prepared-not-ready-0001")).exceptionOrNull(),
      )
      assertEquals(listOf(912L to 321L), notReadyBackend.awaitPreparedCalls.toList())
      assertTrue(notReadyBackend.sent.isEmpty())
      assertEquals(
        listOf("deleteContact:912", "deleteConnection:811", "cleanupLeg:811:912"),
        notReadyBackend.calls.toList(),
      )
      assertEquals(0, notReadyHost.activeDeliveryCount())
      assertFalse(PopopxSilentChatMask.hidesConnection(811L))
      assertFalse(PopopxSilentChatMask.hidesContact(912L))
      assertFalse(PopopxSilentChatMask.hidesBlindRelayRoute(fullLink))

      val directBackend = FakeBlindRelayBackend()
      directBackend.preparedRoute = PopopxBlindRelayDeliveryRoute.DirectSent(920L, listOf(1401L, 1402L))
      val directHost = PopopxBlindRelayProductionHost(
        backend = directBackend,
        nowMillis = { now },
        deliveryTtlMillis = 5_000L,
        contactReadyTimeoutMillis = 321L,
      )
      val directReceipt = assertNotNull(
        deliveryFor(directBackend, directHost)
          .deliverBridgeEnvelope(envelopeFor(header, "prepared-direct-0001")).getOrNull(),
      )
      assertEquals("smp-anon-920-1402", directReceipt.relayReference)
      assertTrue(directBackend.awaitPreparedCalls.isEmpty())
      assertEquals(listOf("deleteInternal:920"), directBackend.calls.toList())
      assertTrue(directBackend.deletedContacts.isEmpty())
      assertTrue(directBackend.cleanedLegs.isEmpty())
      assertEquals(0, directHost.activeDeliveryCount())

      val failedBackend = FakeBlindRelayBackend()
      failedBackend.preparedRoute = PopopxBlindRelayDeliveryRoute.Failed("plan_rejected")
      val failedHost = PopopxBlindRelayProductionHost(
        backend = failedBackend,
        nowMillis = { now },
        deliveryTtlMillis = 5_000L,
        contactReadyTimeoutMillis = 321L,
      )
      assertEquals(
        PopopxMeshBridgeError.DeliveryUnavailable,
        deliveryFor(failedBackend, failedHost)
          .deliverBridgeEnvelope(envelopeFor(header, "prepared-failed-0001")).exceptionOrNull(),
      )
      assertTrue(failedBackend.sent.isEmpty())
      assertEquals(listOf("cleanupLeg:null:null"), failedBackend.calls.toList())
      assertEquals(listOf(defaultLeg(fullLink)), failedBackend.cleanedLegs.toList())
      assertEquals(0, failedHost.activeDeliveryCount())
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun blindRelayHostTracksInboundAnonymousRequestAndCleansItAcrossRetries() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val backend = FakeBlindRelayBackend()
      val host = PopopxBlindRelayProductionHost(backend = backend, nowMillis = { now })
      val baseConn = assertNotNull(Contact.sampleData.activeConn)
      fun requestContact(contactId: Long, connId: Long, requestId: Long): Contact =
        Contact.sampleData.copy(
          contactId = contactId,
          localDisplayName = "ZanyLegislator",
          profile = LocalProfile.sampleData.copy(
            profileId = contactId,
            displayName = "ZanyLegislator",
            fullName = "ZanyLegislator",
          ),
          activeConn = baseConn.copy(connId = connId, connStatus = ConnStatus.Prepared),
          contactRequestId = requestId,
        )

      val contact = requestContact(940L, 301L, 551L)
      assertTrue(host.isInboundTemporaryRequest(contact))
      assertTrue(host.markInboundTemporaryContact(contact))
      assertTrue(host.isInboundTemporaryContact(940L))
      assertEquals(1, host.activeInboundTempCount())
      assertTrue(PopopxSilentChatMask.hidesContact(940L))
      assertTrue(PopopxSilentChatMask.hidesConnection(301L))
      assertTrue(PopopxSilentChatMask.hidesRequest(551L))
      assertFalse(PopopxSilentChatMask.isContactReady(940L))

      assertTrue(host.onInboundContact(301L, 940L, null, ready = false, requestId = 551L))
      assertFalse(PopopxSilentChatMask.isContactReady(940L))
      assertTrue(host.markInboundTemporaryContact(requestContact(940L, 301L, 552L)))
      assertEquals(1, host.activeInboundTempCount())
      assertTrue(PopopxSilentChatMask.hidesRequest(552L))
      assertTrue(host.onInboundContact(null, 940L, null, ready = true, requestId = 553L))
      assertTrue(PopopxSilentChatMask.isContactReady(940L))
      assertTrue(PopopxSilentChatMask.hidesRequest(553L))

      backend.deleteContactResult = false
      assertFalse(host.cleanupInboundContact(940L, "test_deferred"))
      assertTrue(host.isInboundTemporaryContact(940L))
      assertEquals(1, host.activeInboundTempCount())
      assertTrue(PopopxSilentChatMask.hidesContact(940L))
      assertTrue(PopopxSilentChatMask.hidesConnection(301L))
      assertTrue(PopopxSilentChatMask.hidesRequest(551L))
      assertTrue(PopopxSilentChatMask.hidesRequest(552L))
      assertTrue(PopopxSilentChatMask.hidesRequest(553L))
      assertTrue(backend.deletedConnections.contains(301L))

      backend.deleteContactResult = true
      assertEquals(1, host.prune(now))
      assertEquals(0, host.activeInboundTempCount())
      assertFalse(host.isInboundTemporaryContact(940L))
      assertFalse(PopopxSilentChatMask.hidesContact(940L))
      assertFalse(PopopxSilentChatMask.hidesConnection(301L))
      assertFalse(PopopxSilentChatMask.hidesRequest(551L))
      assertFalse(PopopxSilentChatMask.hidesRequest(552L))
      assertFalse(PopopxSilentChatMask.hidesRequest(553L))
      assertEquals(3, backend.deletedContacts.count { it == 940L })
      assertTrue(backend.rejectedRequests.all { it == setOf(551L, 552L, 553L) })
      assertFalse(backend.rejectedRequests.isEmpty())
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun blindRelayHostCleansPremaskedInboundContactWhenCarrierRoutesElsewhereOrFails() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val backend = FakeBlindRelayBackend()
      val host = PopopxBlindRelayProductionHost(backend = backend, nowMillis = { now })
      val baseConn = assertNotNull(Contact.sampleData.activeConn)
      fun requestContact(contactId: Long, connId: Long, requestId: Long): Contact =
        Contact.sampleData.copy(
          contactId = contactId,
          localDisplayName = "ZanyPremask",
          profile = LocalProfile.sampleData.copy(
            profileId = contactId,
            displayName = "ZanyPremask",
            fullName = "ZanyPremask",
          ),
          activeConn = baseConn.copy(connId = connId, connStatus = ConnStatus.Prepared),
          contactRequestId = requestId,
        )

      val premasked = requestContact(946L, 306L, 586L)
      assertTrue(host.premaskInboundContact(premasked))
      assertFalse(host.isInboundTemporaryContact(946L))
      assertTrue(host.isPremaskedInboundContact(946L))
      assertTrue(PopopxSilentChatMask.hidesContact(946L))
      assertTrue(PopopxSilentChatMask.hidesConnection(306L))
      assertTrue(PopopxSilentChatMask.hidesRequest(586L))

      backend.deleteContactResult = false
      assertFalse(host.cleanupPremaskedInboundContact(946L, 306L, 586L, "bridge_carrier_routed"))
      assertTrue(host.isPremaskedInboundContact(946L))
      assertTrue(host.isInboundTemporaryContact(946L))
      assertTrue(PopopxSilentChatMask.hidesContact(946L))
      assertTrue(PopopxSilentChatMask.hidesConnection(306L))
      assertTrue(backend.deletedConnections.contains(306L))
      assertTrue(backend.rejectedRequests.contains(setOf(586L)))

      backend.deleteContactResult = true
      assertEquals(1, host.prune(now))
      assertFalse(host.isPremaskedInboundContact(946L))
      assertFalse(host.isInboundTemporaryContact(946L))
      assertFalse(PopopxSilentChatMask.hidesContact(946L))
      assertFalse(PopopxSilentChatMask.hidesConnection(306L))
      assertFalse(PopopxSilentChatMask.hidesRequest(586L))

      val routedAway = requestContact(947L, 307L, 587L)
      assertTrue(host.premaskInboundContact(routedAway))
      assertFalse(host.markInboundTemporaryContact(routedAway))
      assertTrue(host.cleanupPremaskedInboundContact(947L, 307L, 587L, "bridge_carrier_routed"))
      assertEquals(listOf(946L, 946L, 946L, 947L), backend.deletedContacts.toList())
      assertTrue(backend.rejectedRequests.contains(setOf(587L)))
      assertFalse(host.isPremaskedInboundContact(947L))
      assertFalse(host.isInboundTemporaryContact(947L))
      assertFalse(PopopxSilentChatMask.hidesContact(947L))
      assertFalse(PopopxSilentChatMask.hidesConnection(307L))
      assertFalse(PopopxSilentChatMask.hidesRequest(587L))

      assertFalse(host.cleanupPremaskedInboundContact(948L, 308L, 588L, "bridge_carrier_routed"))
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun blindRelayHostRoutesBoundReplyContactThroughLeaseCleanupInsteadOfInboundTemp() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val link = relayFullLink("b")
      val backend = FakeBlindRelayBackend()
      backend.invitations.add(PopopxBlindRelayInvitation(link, null, 705L))
      val host = PopopxBlindRelayProductionHost(backend = backend, nowMillis = { now })
      assertNotNull(host.mintReplyQueue("beacon-lease-0001", now + 60_000L))
      host.bindInboundReply(919L, "beacon-lease-0001")
      assertTrue(PopopxSilentChatMask.hidesContact(919L))
      assertTrue(PopopxSilentChatMask.hidesConnection(705L))

      val baseConn = assertNotNull(Contact.sampleData.activeConn)
      val contact = Contact.sampleData.copy(
        contactId = 919L,
        localDisplayName = "BrillOffspring",
        profile = LocalProfile.sampleData.copy(
          profileId = 919L,
          displayName = "BrillOffspring",
          fullName = "BrillOffspring",
        ),
        activeConn = baseConn.copy(connId = 705L, connStatus = ConnStatus.Prepared),
        contactRequestId = 554L,
      )
      assertTrue(host.markInboundTemporaryContact(contact))
      assertEquals(0, host.activeInboundTempCount())
      assertTrue(PopopxSilentChatMask.hidesRequest(554L))
      assertTrue(host.cleanupInboundContact(919L, "bridge_carrier_routed"))
      assertEquals(0, host.activeReplyQueueCount())
      assertEquals(listOf(919L), backend.deletedContacts.toList())
      assertEquals(listOf(setOf(554L)), backend.rejectedRequests.toList())
      assertEquals(listOf(BlindLegCleanup(link, null, 705L, 919L)), backend.cleanedLegs.toList())
      assertFalse(PopopxSilentChatMask.hidesContact(919L))
      assertFalse(PopopxSilentChatMask.hidesConnection(705L))
      assertFalse(PopopxSilentChatMask.hidesRequest(554L))
      assertEquals(0, host.activeInboundTempCount())

      val normal = Contact.sampleData.copy(contactId = 950L)
      assertFalse(host.isInboundTemporaryRequest(normal))
      assertFalse(host.markInboundTemporaryContact(normal))
      assertFalse(host.isInboundTemporaryContact(950L))
      assertFalse(PopopxSilentChatMask.hidesContact(950L))
      assertFalse(PopopxSilentChatMask.hidesConnection(1L))
      assertFalse(PopopxSilentChatMask.hidesRequest(0L))
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun blindRelayControlAckCleanupKeepsActiveReplyQueueUntilReplyCompletes() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val link = relayFullLink("b")
      val backend = FakeBlindRelayBackend()
      backend.invitations.add(PopopxBlindRelayInvitation(link, null, 706L))
      val host = PopopxBlindRelayProductionHost(backend = backend, nowMillis = { now })
      assertNotNull(host.mintReplyQueue("beacon-keep-0001", now + 60_000L))
      host.bindInboundReply(941L, "beacon-keep-0001")
      assertTrue(host.isActiveReplyContact(941L))
      assertFalse(host.isActiveReplyContact(942L))
      assertTrue(PopopxSilentChatMask.hidesContact(941L))
      assertTrue(PopopxSilentChatMask.hidesConnection(706L))

      val baseConn = assertNotNull(Contact.sampleData.activeConn)
      val contact = Contact.sampleData.copy(
        contactId = 941L,
        localDisplayName = "BrillOffspring",
        profile = LocalProfile.sampleData.copy(
          profileId = 941L,
          displayName = "BrillOffspring",
          fullName = "BrillOffspring",
        ),
        activeConn = baseConn.copy(connId = 706L, connStatus = ConnStatus.Prepared),
        contactRequestId = 556L,
      )
      assertTrue(host.markInboundTemporaryContact(contact))

      assertFalse(host.cleanupBridgeControlContact(941L, "bridge_ack_forwarded"))
      assertEquals(1, host.activeReplyQueueCount())
      assertTrue(host.isActiveReplyContact(941L))
      assertTrue(PopopxSilentChatMask.hidesContact(941L))
      assertTrue(PopopxSilentChatMask.hidesConnection(706L))
      assertTrue(PopopxSilentChatMask.hidesRequest(556L))
      assertTrue(backend.cleanedLegs.isEmpty())

      assertTrue(host.cleanupBridgeControlContact(941L, "bridge_carrier_routed"))
      assertEquals(0, host.activeReplyQueueCount())
      assertFalse(host.isActiveReplyContact(941L))
      assertFalse(host.isInboundTemporaryContact(941L))
      assertEquals(listOf(941L), backend.deletedContacts.toList())
      assertEquals(listOf(BlindLegCleanup(link, null, 706L, 941L)), backend.cleanedLegs.toList())
      assertFalse(PopopxSilentChatMask.hidesContact(941L))
      assertFalse(PopopxSilentChatMask.hidesConnection(706L))
      assertFalse(PopopxSilentChatMask.hidesRequest(556L))
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun carrierSendWaitsForAnonymousContactReadinessBeforeSending() = runBlocking<Unit> {
    PopopxSilentChatMask.clear()
    try {
      val neverReadyId = 961L
      assertFalse(PopopxSilentChatMask.isContactReady(neverReadyId))
      assertFalse(
        PopopxMeshBridgeProductionDelivery.awaitCarrierReady(
          neverReadyId,
          timeoutMillis = 20L,
          pollMillis = 5L,
        ),
      )
      assertTrue(
        PopopxMeshBridgeProductionDelivery.sendTextToContact(
          neverReadyId,
          "carrier text",
          readyTimeoutMillis = 0L,
        ).isEmpty(),
        "not_ready=1 must skip the carrier send instead of sending blindly",
      )
      PopopxSilentChatMask.markContactReady(neverReadyId, true)
      assertTrue(PopopxMeshBridgeProductionDelivery.awaitCarrierReady(neverReadyId, timeoutMillis = 0L))

      val lateReadyId = 962L
      val job = launch {
        delay(20L)
        PopopxSilentChatMask.markContactReady(lateReadyId, true)
      }
      assertTrue(
        PopopxMeshBridgeProductionDelivery.awaitCarrierReady(
          lateReadyId,
          timeoutMillis = 1_000L,
          pollMillis = 5L,
        ),
      )
      job.join()
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun bridgeIncomingSyntheticChatListRestoresOnColdLoadAndRefreshesActiveHistory() = runBlocking<Unit> {
    val tempDir = Files.createTempDirectory("popopx-bridge-incoming-restore").toFile()
    val file = File(tempDir, PopopxSyntheticInboxStore.FILE_NAME)
    val previousChatId = ChatModel.chatId.value
    try {
      val peerHex = identitySeed(197).meshPublicKeyHex
      val contactId = assertNotNull(PopopxMeshBridgeInboundRouting.bridgeIncomingContactId(peerHex))
      val store = PopopxSyntheticInboxStore(fileURL = file)
      val inbound = PopopxSyntheticInboxMessage(
        localItemId = -1_850_000_000_010L,
        sharedMsgId = "restore-bridge-inbound-0001",
        text = "cold hello",
        routedContactId = contactId,
        receivedAtMs = 1_850_000_000_000L,
        senderMeshPublicKeyHex = peerHex,
      )
      val outbound = assertNotNull(
        PopopxSyntheticInboxMessage.outbound(
          contactId = contactId,
          senderMeshPublicKeyHex = peerHex,
          localItemId = 1_850_000_000_250L,
          messageId = "restore-bridge-outbound-0001",
          text = "cold reply",
          sentAtMs = 1_850_000_000_250L,
        ),
      )
      assertTrue(store.append(inbound))
      assertTrue(store.append(outbound))

      val chatsCtx = ChatModel.ChatsContext(null)
      val restored = PopopxMeshBridgeProductionDelivery.restoreBridgeIncomingChatRows(
        store = PopopxSyntheticInboxStore(fileURL = file),
        chatsCtx = chatsCtx,
      )
      assertEquals(1, restored)
      val chat = chatsCtx.chats.value.singleOrNull { candidate ->
        (candidate.chatInfo as? ChatInfo.Direct)?.apiId == contactId
      }
      val restoredChat = assertNotNull(chat)
      val direct = assertIs<ChatInfo.Direct>(restoredChat.chatInfo)
      assertEquals(contactId, direct.contact.contactId)
      assertEquals(peerHex.take(8), direct.contact.localDisplayName)
      assertEquals("cold reply", restoredChat.chatItems.single().meta.itemText)
      val memory = PopopxBridgeIncomingChats.items(contactId)
      assertEquals(listOf("cold hello", "cold reply"), memory.map { it.meta.itemText })
      assertIs<CIStatus.RcvRead>(memory[0].meta.itemStatus)
      assertIs<CIStatus.SndSent>(memory[1].meta.itemStatus)

      assertEquals(
        0,
        PopopxMeshBridgeProductionDelivery.restoreBridgeIncomingChatRows(
          store = PopopxSyntheticInboxStore(fileURL = file),
          chatsCtx = chatsCtx,
        ),
      )
      assertEquals(
        1,
        chatsCtx.chats.value.count { candidate ->
          (candidate.chatInfo as? ChatInfo.Direct)?.apiId == contactId
        },
      )

      val inbound2 = PopopxSyntheticInboxMessage(
        localItemId = -1_850_000_000_510L,
        sharedMsgId = "restore-bridge-inbound-0002",
        text = "second cold hello",
        routedContactId = contactId,
        receivedAtMs = 1_850_000_000_500L,
        senderMeshPublicKeyHex = peerHex,
      )
      assertTrue(store.append(inbound2))
      withContext(Dispatchers.Main) {
        ChatModel.chatId.value = restoredChat.chatInfo.id
      }
      assertEquals(
        0,
        PopopxMeshBridgeProductionDelivery.restoreBridgeIncomingChatRows(
          store = PopopxSyntheticInboxStore(fileURL = file),
          chatsCtx = chatsCtx,
        ),
      )
      val refreshed = chatsCtx.chats.value.first { candidate ->
        (candidate.chatInfo as? ChatInfo.Direct)?.apiId == contactId
      }
      assertEquals("second cold hello", refreshed.chatItems.single().meta.itemText)
      val activeItems = chatsCtx.chatItems.value
      assertEquals(
        listOf("cold hello", "cold reply", "second cold hello"),
        activeItems.map { it.meta.itemText },
      )
      assertEquals(3, PopopxBridgeIncomingChats.items(contactId).size)
    } finally {
      withContext(Dispatchers.Main) {
        ChatModel.chatId.value = previousChatId
      }
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun ackBoundaryNormalizerStripsFallbackMarkersOnlyAtBoundary() {
    val bridgeAck = assertNotNull(PopopxMeshBridgeAck.of("bridge-fallback-msg-0001")?.encodedText())
    val bridgeFallback = assertNotNull(
      PopopxAckBoundaryNormalizer.normalizeBridgeAck("  $bridgeAck ; fallback=1  "),
    )
    assertEquals(bridgeAck, bridgeFallback.canonicalText)
    assertTrue(bridgeFallback.fallback)
    assertNull(PopopxMeshBridgeAck.decode("$bridgeAck ; fallback=1"))
    assertNull(PopopxMeshBridgeAck.decode(" $bridgeAck"))
    for (variant in listOf(
      "$bridgeAck|fallback=1",
      "$bridgeAck,fallback=1",
      "$bridgeAck; fallback=0 fallback=1",
    )) {
      val normalized = assertNotNull(PopopxAckBoundaryNormalizer.normalizeBridgeAck(variant))
      assertEquals(bridgeAck, normalized.canonicalText)
      assertTrue(normalized.fallback, "variant must report fallback=1: $variant")
    }
    val bridgeClean = assertNotNull(PopopxAckBoundaryNormalizer.normalizeBridgeAck("  $bridgeAck  "))
    assertEquals(bridgeAck, bridgeClean.canonicalText)
    assertFalse(bridgeClean.fallback)
    val bridgeZero = assertNotNull(PopopxAckBoundaryNormalizer.normalizeBridgeAck("$bridgeAck; fallback=0"))
    assertEquals(bridgeAck, bridgeZero.canonicalText)
    assertFalse(bridgeZero.fallback)
    assertNull(PopopxAckBoundaryNormalizer.normalizeBridgeAck("$bridgeAck; fallback=2"))
    assertNull(PopopxAckBoundaryNormalizer.normalizeBridgeAck("PPXBRG1_ACK:not-base64; fallback=1"))
    assertNull(PopopxMeshBridgeAck.decode("PPXBRG1_ACK:"))

    val beaconId = "beacon-ack-boundary-0001"
    val reverseAck = assertNotNull(
      PopopxReverseMeshBridgeCodec.encodeAck(
        PopopxReverseAck(
          beaconId = beaconId,
          messageId = "reverse-fallback-msg-0001",
          delivered = true,
        ),
      ),
    )
    val reverseFallback = assertNotNull(
      PopopxAckBoundaryNormalizer.normalizeReverseAck("  $reverseAck ; fallback=1  "),
    )
    assertEquals(reverseAck, reverseFallback.canonicalText)
    assertTrue(reverseFallback.fallback)
    assertNull(PopopxReverseMeshBridgeCodec.decodeAck("$reverseAck ; fallback=1"))
    val reverseZero = assertNotNull(
      PopopxAckBoundaryNormalizer.normalizeReverseAck("$reverseAck|fallback=0"),
    )
    assertEquals(reverseAck, reverseZero.canonicalText)
    assertFalse(reverseZero.fallback)
    assertNull(PopopxAckBoundaryNormalizer.normalizeReverseAck("$reverseAck; fallback=2"))
    assertNull(PopopxAckBoundaryNormalizer.normalizeReverseAck("PPXREV1_ACK:not-base64; fallback=1"))
  }

  private fun ledgerCoreItem(
    id: Long,
    tsMs: Long,
    text: String,
    sharedId: String? = null,
  ): ChatItem =
    ChatItem(
      chatDir = CIDirection.DirectRcv(),
      meta = CIMeta.getSample(
        id = id,
        ts = Instant.fromEpochMilliseconds(tsMs),
        text = text,
        status = CIStatus.RcvRead(),
        msgUuid = sharedId,
        itemSharedMsgId = sharedId,
      ),
      content = CIContent.RcvMsgContent(msgContent = MsgContent.MCText(text)),
      quotedItem = null,
      reactions = emptyList(),
      file = null,
    )

  private fun ledgerDirectChat(
    contactId: Long,
    items: List<ChatItem> = emptyList(),
    chatTsMs: Long? = null,
  ): Chat {
    val contact = Contact.sampleData.copy(
      contactId = contactId,
      localDisplayName = "peer$contactId",
      profile = LocalProfile.sampleData.copy(
        profileId = contactId,
        displayName = "peer$contactId",
        fullName = "peer$contactId",
      ),
      chatTs = chatTsMs?.let { Instant.fromEpochMilliseconds(it) },
    )
    return Chat(
      remoteHostId = null,
      chatInfo = ChatInfo.Direct(contact),
      chatItems = items,
    )
  }

  private suspend fun deliverAnonymousForTest(
    header: PopopxMeshSMPDeliveryHeader,
    messageId: String,
    now: Long,
    backend: FakeBlindRelayBackend,
    onAnonymousSent: (Long) -> Unit = {},
  ): Pair<Result<PopopxSMPBridgeReceipt>, PopopxBlindRelayProductionHost> {
    val host = PopopxBlindRelayProductionHost(
      backend = backend,
      nowMillis = { now },
      deliveryTtlMillis = 5_000L,
      contactReadyTimeoutMillis = 1_000L,
      onAnonymousSent = onAnonymousSent,
    )
    val transport = PopopxAnonymousSMPTransport()
    PopopxMeshBridgeProduction.installAnonymousHandler(transport = transport, host = host)
    val delivery = PopopxMeshBridgeProductionDelivery(
      enabled = { true },
      online = { true },
      contacts = { emptyList() },
      sendCarrier = { _, _ -> emptyList() },
      deleteInternal = { _, _ -> false },
      nowMillis = { now },
      anonymousTransport = transport,
    )
    return delivery.deliverBridgeEnvelope(envelopeFor(header, messageId)) to host
  }

  @Test
  fun silentChatMaskPremasksRelayIdsUntilCleared() {
    PopopxSilentChatMask.clear()
    try {
      PopopxSilentChatMask.premaskRelayIds(contactId = 701L, connectionId = 702L, requestId = 703L)
      val snapshot = PopopxSilentChatMask.preMaskedRelayIdsSnapshot()
      assertEquals(setOf(701L), snapshot.contactIds)
      assertEquals(setOf(702L), snapshot.connectionIds)
      assertEquals(setOf(703L), snapshot.requestIds)
      assertTrue(PopopxSilentChatMask.isPremaskedRelayContact(701L))
      assertTrue(PopopxSilentChatMask.isPremaskedRelayConnection(702L))
      assertTrue(PopopxSilentChatMask.hidesContact(701L))
      assertTrue(PopopxSilentChatMask.hidesConnection(702L))
      assertTrue(PopopxSilentChatMask.hidesRequest(703L))
      assertFalse(PopopxSilentChatMask.isPremaskedRelayContact(0L))
      assertFalse(PopopxSilentChatMask.hidesRequest(0L))
      val direct = ChatInfo.Direct(Contact.sampleData.copy(contactId = 701L))
      assertTrue(popopxHidesSilentChat(direct))

      PopopxSilentChatMask.premaskRelayIds(contactId = 0L, connectionId = -1L, requestId = null)
      assertEquals(snapshot, PopopxSilentChatMask.preMaskedRelayIdsSnapshot())

      PopopxSilentChatMask.clearPremaskedRelayIds(connectionId = 702L)
      assertFalse(PopopxSilentChatMask.hidesConnection(702L))
      assertTrue(PopopxSilentChatMask.hidesContact(701L))
      assertTrue(PopopxSilentChatMask.hidesRequest(703L))
      PopopxSilentChatMask.clearPremaskedRelayIds(contactId = 701L)
      assertFalse(PopopxSilentChatMask.hidesContact(701L))
      assertTrue(PopopxSilentChatMask.hidesRequest(703L))
      PopopxSilentChatMask.clearPremaskedRelayIds(requestId = 703L)
      assertFalse(PopopxSilentChatMask.hidesRequest(703L))
      assertFalse(PopopxSilentChatMask.hidesContact(701L))
      assertFalse(PopopxSilentChatMask.hidesConnection(702L))

      PopopxSilentChatMask.premaskRelayIds(contactId = 711L, connectionId = 712L, requestId = 713L)
      PopopxSilentChatMask.clear()
      val cleared = PopopxSilentChatMask.preMaskedRelayIdsSnapshot()
      assertTrue(cleared.contactIds.isEmpty())
      assertTrue(cleared.connectionIds.isEmpty())
      assertTrue(cleared.requestIds.isEmpty())
      assertFalse(PopopxSilentChatMask.hidesContact(711L))
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun blindRelayHostPremasksInboundRelayUntilCarrierRouteOrTtl() = runBlocking<Unit> {
    val base = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val backend = FakeBlindRelayBackend()
      val host = PopopxBlindRelayProductionHost(backend = backend, nowMillis = { base })
      val baseConn = assertNotNull(Contact.sampleData.activeConn)
      fun requestContact(contactId: Long, connId: Long, requestId: Long): Contact =
        Contact.sampleData.copy(
          contactId = contactId,
          localDisplayName = "ZanyPremask",
          profile = LocalProfile.sampleData.copy(
            profileId = contactId,
            displayName = "ZanyPremask",
            fullName = "ZanyPremask",
          ),
          activeConn = baseConn.copy(connId = connId, connStatus = ConnStatus.Prepared),
          contactRequestId = requestId,
        )

      val premask = requestContact(940L, 301L, 551L)
      assertTrue(host.isInboundTemporaryRequest(premask))
      assertTrue(host.premaskInboundContact(premask))
      assertTrue(host.isPremaskedInboundContact(940L))
      assertFalse(host.isInboundTemporaryContact(940L))
      assertEquals(0, host.activeInboundTempCount())
      assertTrue(PopopxSilentChatMask.isPremaskedRelayContact(940L))
      assertTrue(PopopxSilentChatMask.isPremaskedRelayConnection(301L))
      assertTrue(PopopxSilentChatMask.hidesContact(940L))
      assertTrue(PopopxSilentChatMask.hidesConnection(301L))
      assertTrue(PopopxSilentChatMask.hidesRequest(551L))
      assertTrue(popopxHidesSilentChat(ChatInfo.Direct(premask)))
      assertFalse(PopopxSilentChatMask.isContactReady(940L))
      assertFalse(PopopxSilentChatMask.isBlindRelayContact(940L))
      assertTrue(backend.calls.isEmpty())

      assertTrue(host.onInboundContact(301L, 940L, null, ready = true, requestId = 552L))
      assertTrue(PopopxSilentChatMask.hidesRequest(552L))
      assertFalse(PopopxSilentChatMask.isContactReady(940L))
      assertFalse(PopopxSilentChatMask.isBlindRelayContact(940L))
      assertEquals(0, host.activeInboundTempCount())
      assertTrue(host.onInboundContact(301L, 0L, null, requestId = 553L))
      assertTrue(PopopxSilentChatMask.hidesRequest(553L))
      assertFalse(host.onInboundContact(9999L, 0L, null, ready = true, requestId = 554L))
      assertFalse(PopopxSilentChatMask.hidesRequest(554L))
      assertFalse(host.markInboundTemporaryContact(requestContact(940L, 301L, 555L)))
      assertTrue(PopopxSilentChatMask.hidesRequest(555L))
      assertEquals(0, host.activeInboundTempCount())
      assertFalse(host.isInboundTemporaryContact(940L))

      assertTrue(host.releasePremaskedInboundContact(940L, "bridge_carrier_routed"))
      assertFalse(host.isPremaskedInboundContact(940L))
      assertFalse(PopopxSilentChatMask.hidesContact(940L))
      assertFalse(PopopxSilentChatMask.hidesConnection(301L))
      for (requestId in listOf(551L, 552L, 553L, 555L)) {
        assertFalse(PopopxSilentChatMask.hidesRequest(requestId))
      }
      assertFalse(host.releasePremaskedInboundContact(940L, "already_released"))
      assertTrue(backend.calls.isEmpty())

      assertTrue(host.premaskInboundContact(requestContact(941L, 302L, 561L)))
      assertTrue(host.cleanupInboundContact(941L, "bridge_carrier_routed"))
      assertFalse(host.isPremaskedInboundContact(941L))
      assertFalse(PopopxSilentChatMask.hidesContact(941L))
      assertFalse(PopopxSilentChatMask.hidesConnection(302L))
      assertFalse(PopopxSilentChatMask.hidesRequest(561L))
      assertTrue(backend.calls.isEmpty())

      assertTrue(host.premaskInboundContact(requestContact(942L, 303L, 571L)))
      assertEquals(0, host.prune(base + 599_999L))
      assertTrue(host.isPremaskedInboundContact(942L))
      assertTrue(PopopxSilentChatMask.hidesContact(942L))
      assertEquals(1, host.prune(base + 600_000L))
      assertFalse(host.isPremaskedInboundContact(942L))
      assertFalse(PopopxSilentChatMask.hidesContact(942L))
      assertFalse(PopopxSilentChatMask.hidesConnection(303L))
      assertFalse(PopopxSilentChatMask.hidesRequest(571L))
      assertTrue(backend.calls.isEmpty())

      assertTrue(host.premaskInboundContact(requestContact(943L, 304L, 581L)))
      host.clearAndCleanup()
      assertFalse(host.isPremaskedInboundContact(943L))
      assertFalse(PopopxSilentChatMask.hidesContact(943L))
      assertFalse(PopopxSilentChatMask.hidesConnection(304L))
      assertFalse(PopopxSilentChatMask.hidesRequest(581L))
      assertTrue(backend.calls.isEmpty())
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun blindRelayHostPremaskRejectsMarkedRelayAndNonRequestContacts() {
    PopopxSilentChatMask.clear()
    val relayContactId = 987_654_323L
    val relayStore = PopopxMeshRelayContactsStore.shared
    val wasMarked = relayStore.isRelayContact(relayContactId)
    try {
      if (!wasMarked) assertTrue(relayStore.mark(relayContactId))
      val backend = FakeBlindRelayBackend()
      val host = PopopxBlindRelayProductionHost(backend = backend, nowMillis = { 1_800_000_000_000L })
      val baseConn = assertNotNull(Contact.sampleData.activeConn)
      val markedRequest = Contact.sampleData.copy(
        contactId = relayContactId,
        activeConn = baseConn.copy(connId = 311L, connStatus = ConnStatus.Prepared),
        contactRequestId = 591L,
      )
      assertTrue(host.isInboundTemporaryRequest(markedRequest))
      assertFalse(host.premaskInboundContact(markedRequest))
      assertFalse(host.isPremaskedInboundContact(relayContactId))
      assertFalse(PopopxSilentChatMask.hidesContact(relayContactId))
      assertFalse(PopopxSilentChatMask.hidesConnection(311L))
      assertFalse(PopopxSilentChatMask.hidesRequest(591L))

      val normal = Contact.sampleData.copy(contactId = 949L)
      assertFalse(host.isInboundTemporaryRequest(normal))
      assertFalse(host.premaskInboundContact(normal))
      assertFalse(host.isPremaskedInboundContact(949L))
      assertFalse(host.premaskInboundContact(normal.copy(contactId = 0L)))
      assertFalse(host.premaskInboundContact(normal.copy(contactId = -5L)))
      val snapshot = PopopxSilentChatMask.preMaskedRelayIdsSnapshot()
      assertTrue(snapshot.contactIds.isEmpty())
      assertTrue(snapshot.connectionIds.isEmpty())
      assertTrue(snapshot.requestIds.isEmpty())
      assertTrue(backend.calls.isEmpty())
    } finally {
      if (!wasMarked) relayStore.remove(relayContactId)
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun chatListLedgerPrefersNewerSyntheticInboundAndMatchesDetailTimeline() {
    val base = 1_800_000_000_000L
    val contactId = 4_101L
    val peerHex = identitySeed(301).meshPublicKeyHex
    val coreItem = ledgerCoreItem(
      id = 401L,
      tsMs = base - 10_000L,
      text = "core last",
      sharedId = "core-shared-0001",
    )
    val chat = ledgerDirectChat(contactId, listOf(coreItem))
    val sharedId = "ledger-inbound-0001"
    val inbound = PopopxSyntheticInboxMessage(
      localItemId = PopopxSyntheticInboxStore.itemIdFor(sharedId),
      sharedMsgId = sharedId,
      text = "local inbound newest",
      routedContactId = contactId,
      receivedAtMs = base + 2_000L,
      senderMeshPublicKeyHex = peerHex,
      messageId = sharedId,
    )
    val snapshot = PopopxChatListLedgerSnapshot(syntheticMessages = listOf(inbound))
    val preview = PopopxChatListLedger.effectivePreview(chat, snapshot)
    assertTrue(preview.fromLocalLedger)
    val previewItem = assertNotNull(preview.item)
    assertEquals(inbound.localItemId, previewItem.id)
    assertEquals(sharedId, previewItem.meta.itemSharedMsgId)
    assertEquals("local inbound newest", previewItem.meta.itemText)
    assertEquals(base + 2_000L, preview.timestampMs)
    assertEquals(base + 2_000L, previewItem.meta.itemTs.toEpochMilliseconds())
    assertIs<CIStatus.RcvRead>(previewItem.meta.itemStatus)

    val store = PopopxSyntheticInboxStore.inMemory()
    assertTrue(store.append(inbound))
    val restored = PopopxSyntheticInboxReconciler.restoreChatItems(
      store = store,
      contactId = contactId,
      existingItems = chat.chatItems,
      pruneExisting = false,
    )
    val merged = PopopxSyntheticInboxReconciler.mergeChronological(chat.chatItems, restored)
    assertEquals(listOf(coreItem.id, inbound.localItemId), merged.map { it.id })
    assertEquals(previewItem.id, merged.last().id)
    assertEquals(previewItem.meta.itemText, merged.last().meta.itemText)
    assertEquals(preview.timestampMs, merged.last().meta.itemTs.toEpochMilliseconds())
  }

  @Test
  fun chatListLedgerAppliesOutboundSyntheticOnlyToBridgeIncomingChats() {
    val base = 1_800_000_000_000L
    val peerHex = identitySeed(302).meshPublicKeyHex
    val bridgeContactId = assertNotNull(PopopxMeshBridgeInboundRouting.bridgeIncomingContactId(peerHex))
    val coreItem = ledgerCoreItem(402L, base - 5_000L, "bridge core last")
    val outbound = assertNotNull(
      PopopxSyntheticInboxMessage.outbound(
        contactId = bridgeContactId,
        senderMeshPublicKeyHex = peerHex,
        localItemId = 1_800_000_000_402L,
        messageId = "ledger-outbound-0001",
        text = "standalone outbound newest",
        sentAtMs = base + 4_000L,
        status = PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED,
      ),
    )
    val outboundItemId = PopopxSyntheticInboxStore.itemIdFor(requireNotNull(outbound.primaryKey))
    val snapshot = PopopxChatListLedgerSnapshot(syntheticMessages = listOf(outbound))
    val bridgeChat = ledgerDirectChat(bridgeContactId, listOf(coreItem))
    val preview = PopopxChatListLedger.effectivePreview(bridgeChat, snapshot)
    assertTrue(preview.fromLocalLedger)
    val previewItem = assertNotNull(preview.item)
    assertEquals(outboundItemId, previewItem.id)
    assertEquals("standalone outbound newest", previewItem.meta.itemText)
    assertIs<CIStatus.SndRcvd>(previewItem.meta.itemStatus)
    assertEquals(base + 4_000L, preview.timestampMs)

    val store = PopopxSyntheticInboxStore.inMemory()
    assertTrue(store.append(outbound))
    val restored = PopopxSyntheticInboxReconciler.restoreChatItems(
      store = store,
      contactId = bridgeContactId,
      existingItems = bridgeChat.chatItems,
      pruneExisting = false,
    )
    val merged = PopopxSyntheticInboxReconciler.mergeChronological(bridgeChat.chatItems, restored)
    assertEquals(listOf(coreItem.id, outboundItemId), merged.map { it.id })
    assertEquals(previewItem.id, merged.last().id)

    val regularContactId = 4_102L
    val regularChat = ledgerDirectChat(regularContactId, listOf(coreItem))
    val regularMessage = outbound.copy(routedContactId = regularContactId)
    val regularPreview = PopopxChatListLedger.effectivePreview(
      regularChat,
      PopopxChatListLedgerSnapshot(syntheticMessages = listOf(regularMessage)),
    )
    assertFalse(regularPreview.fromLocalLedger)
    assertEquals(coreItem.id, regularPreview.item?.id)
    assertEquals(base - 5_000L, regularPreview.timestampMs)
    val regularStore = PopopxSyntheticInboxStore.inMemory()
    assertTrue(regularStore.append(regularMessage))
    assertTrue(
      PopopxSyntheticInboxReconciler.restoreChatItems(
        store = regularStore,
        contactId = regularContactId,
        existingItems = regularChat.chatItems,
        pruneExisting = false,
      ).isEmpty(),
    )
  }

  @Test
  fun chatListLedgerColdRestoresOfflineAndSyntheticRowsForPreview() {
    val tempDir = Files.createTempDirectory("popopx-chat-list-ledger").toFile()
    val base = 1_800_000_000_000L
    try {
      val syntheticFile = File(tempDir, PopopxSyntheticInboxStore.FILE_NAME)
      val queueFile = File(tempDir, PopopxOfflineQueue.FILE_NAME)
      val contactId = 4_103L
      val peerHex = identitySeed(303).meshPublicKeyHex
      val inboundId = "ledger-cold-inbound-0001"
      val inbound = PopopxSyntheticInboxMessage(
        localItemId = PopopxSyntheticInboxStore.itemIdFor(inboundId),
        sharedMsgId = inboundId,
        text = "cold inbound",
        routedContactId = contactId,
        receivedAtMs = base + 3_000L,
        senderMeshPublicKeyHex = peerHex,
        messageId = inboundId,
      )
      assertTrue(PopopxSyntheticInboxStore(fileURL = syntheticFile).append(inbound))
      val offlineMessageId = "ledger-cold-queue-0001"
      val offline = PopopxOfflineQueueEntry(
        messageId = offlineMessageId,
        contactId = contactId,
        text = "cold queued newest",
        localItemId = PopopxOfflineQueue.localItemIdFor(offlineMessageId),
        createdAtMs = base + 5_000L,
        updatedAtMs = base + 90_000L,
        phase = PopopxOfflinePhase.SENT,
      )
      assertTrue(PopopxOfflineQueue(fileURL = queueFile).append(offline, base + 5_000L))

      val reopenedSynthetic = PopopxSyntheticInboxStore(fileURL = syntheticFile)
      val reopenedQueue = PopopxOfflineQueue(fileURL = queueFile)
      val snapshot = PopopxChatListLedgerSnapshot.load(
        synthetic = reopenedSynthetic,
        queue = reopenedQueue,
        nowMs = base + 100_000L,
      )
      assertEquals(listOf(inboundId), snapshot.syntheticMessages.map { it.sharedMsgId })
      assertEquals(listOf(offlineMessageId), snapshot.offlineEntries.map { it.messageId })

      val coreItem = ledgerCoreItem(403L, base - 10_000L, "cold core")
      val chat = ledgerDirectChat(contactId, listOf(coreItem))
      val preview = PopopxChatListLedger.effectivePreview(chat, snapshot)
      assertTrue(preview.fromLocalLedger)
      val previewItem = assertNotNull(preview.item)
      assertEquals(offline.localItemId, previewItem.id)
      assertEquals("cold queued newest", previewItem.meta.itemText)
      assertEquals(base + 5_000L, preview.timestampMs)
      assertEquals(base + 5_000L, previewItem.meta.itemTs.toEpochMilliseconds())

      val restoredSynthetic = PopopxSyntheticInboxReconciler.restoreChatItems(
        store = reopenedSynthetic,
        contactId = contactId,
        existingItems = chat.chatItems,
        pruneExisting = false,
      )
      val restoredOffline = PopopxOfflineQueueReconciler.restoreChatItems(
        store = reopenedQueue,
        contactId = contactId,
        existingItems = chat.chatItems,
        pruneExisting = false,
        nowMs = base + 100_000L,
      )
      val merged = PopopxOfflineQueueReconciler.mergeChronological(
        PopopxSyntheticInboxReconciler.mergeChronological(chat.chatItems, restoredSynthetic),
        restoredOffline,
      )
      assertEquals(listOf(coreItem.id, inbound.localItemId, offline.localItemId), merged.map { it.id })
      assertEquals(previewItem.id, merged.last().id)
      assertEquals(preview.timestampMs, merged.last().meta.itemTs.toEpochMilliseconds())
    } finally {
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun chatListLedgerKeepsCoreOnOlderEqualDuplicateAndFallbackRows() {
    val base = 1_800_000_000_000L
    val contactId = 4_104L
    val peerHex = identitySeed(304).meshPublicKeyHex
    val coreItem = ledgerCoreItem(
      id = 404L,
      tsMs = base,
      text = "core newest",
      sharedId = "core-shared-0001",
    )
    val chat = ledgerDirectChat(contactId, listOf(coreItem))
    fun inbound(
      messageId: String,
      sharedId: String,
      ts: Long,
      text: String = "local",
    ): PopopxSyntheticInboxMessage =
      PopopxSyntheticInboxMessage(
        localItemId = PopopxSyntheticInboxStore.itemIdFor(messageId),
        sharedMsgId = sharedId,
        text = text,
        routedContactId = contactId,
        receivedAtMs = ts,
        senderMeshPublicKeyHex = peerHex,
        messageId = messageId,
      )

    val olderPreview = PopopxChatListLedger.effectivePreview(
      chat,
      PopopxChatListLedgerSnapshot(
        syntheticMessages = listOf(inbound("ledger-old-0001", "ledger-old-0001", base - 1L)),
      ),
    )
    assertFalse(olderPreview.fromLocalLedger)
    assertEquals(coreItem.id, olderPreview.item?.id)
    assertEquals(base, olderPreview.timestampMs)

    val tiePreview = PopopxChatListLedger.effectivePreview(
      chat,
      PopopxChatListLedgerSnapshot(
        syntheticMessages = listOf(inbound("ledger-tie-0001", "ledger-tie-0001", base)),
      ),
    )
    assertFalse(tiePreview.fromLocalLedger)
    assertEquals(coreItem.id, tiePreview.item?.id)
    assertEquals(base, tiePreview.timestampMs)

    val duplicatePreview = PopopxChatListLedger.effectivePreview(
      chat,
      PopopxChatListLedgerSnapshot(
        syntheticMessages = listOf(
          inbound("different-router-id", "  CORE-SHARED-0001  ", base + 10_000L),
        ),
      ),
    )
    assertFalse(duplicatePreview.fromLocalLedger)
    assertEquals(coreItem.id, duplicatePreview.item?.id)

    val offlineDuplicatePreview = PopopxChatListLedger.effectivePreview(
      chat,
      PopopxChatListLedgerSnapshot(
        offlineEntries = listOf(
          PopopxOfflineQueueEntry(
            messageId = "CORE-SHARED-0001",
            contactId = contactId,
            text = "duplicate offline",
            localItemId = PopopxOfflineQueue.localItemIdFor("CORE-SHARED-0001"),
            createdAtMs = base + 20_000L,
          ),
        ),
      ),
    )
    assertFalse(offlineDuplicatePreview.fromLocalLedger)
    assertEquals(coreItem.id, offlineDuplicatePreview.item?.id)

    val emptySnapshotPreview = PopopxChatListLedger.effectivePreview(chat, PopopxChatListLedgerSnapshot.Empty)
    assertFalse(emptySnapshotPreview.fromLocalLedger)
    assertEquals(coreItem.id, emptySnapshotPreview.item?.id)
    assertEquals(base, emptySnapshotPreview.timestampMs)

    val localNewer = PopopxChatListLedgerSnapshot(
      syntheticMessages = listOf(inbound("ledger-empty-core-0001", "ledger-empty-core-0001", base + 1_000L)),
    )
    val emptyCoreChat = ledgerDirectChat(contactId, emptyList(), chatTsMs = base)
    val newerOverChatTs = PopopxChatListLedger.effectivePreview(emptyCoreChat, localNewer)
    assertTrue(newerOverChatTs.fromLocalLedger)
    assertEquals(base + 1_000L, newerOverChatTs.timestampMs)
    val olderThanChatTs = PopopxChatListLedger.effectivePreview(
      emptyCoreChat,
      PopopxChatListLedgerSnapshot(
        syntheticMessages = listOf(inbound("ledger-empty-old-0001", "ledger-empty-old-0001", base - 1L)),
      ),
    )
    assertFalse(olderThanChatTs.fromLocalLedger)
    assertNull(olderThanChatTs.item)
    assertEquals(base, olderThanChatTs.timestampMs)

    val invalidContactChat = ledgerDirectChat(0L, listOf(coreItem))
    val invalidContactPreview = PopopxChatListLedger.effectivePreview(
      invalidContactChat,
      PopopxChatListLedgerSnapshot(
        syntheticMessages = localNewer.syntheticMessages.map { it.copy(routedContactId = 0L) },
      ),
    )
    assertFalse(invalidContactPreview.fromLocalLedger)
    assertEquals(coreItem.id, invalidContactPreview.item?.id)
  }

  @Test
  fun chatListLedgerSortsByEffectiveTimestampAndKeepsStableTies() {
    val base = 1_800_000_000_000L
    val peerHex = identitySeed(305).meshPublicKeyHex
    val chatA = ledgerDirectChat(4_111L, listOf(ledgerCoreItem(411L, base - 1_000L, "a core")))
    val chatB = ledgerDirectChat(4_112L, listOf(ledgerCoreItem(412L, base + 1_000L, "b core")))
    val chatC = ledgerDirectChat(4_113L, listOf(ledgerCoreItem(413L, base + 5_000L, "c core")))
    val chatD = ledgerDirectChat(4_114L, listOf(ledgerCoreItem(414L, base + 2_000L, "d core")))
    val snapshot = PopopxChatListLedgerSnapshot(
      syntheticMessages = listOf(
        PopopxSyntheticInboxMessage(
          localItemId = PopopxSyntheticInboxStore.itemIdFor("ledger-sort-a-0001"),
          sharedMsgId = "ledger-sort-a-0001",
          text = "a local newest",
          routedContactId = 4_111L,
          receivedAtMs = base + 5_000L,
          senderMeshPublicKeyHex = peerHex,
          messageId = "ledger-sort-a-0001",
        ),
      ),
      offlineEntries = listOf(
        PopopxOfflineQueueEntry(
          messageId = "ledger-sort-d-0001",
          contactId = 4_114L,
          text = "d local newest",
          localItemId = PopopxOfflineQueue.localItemIdFor("ledger-sort-d-0001"),
          createdAtMs = base + 6_000L,
          updatedAtMs = base + 30_000L,
          phase = PopopxOfflinePhase.SENT,
        ),
      ),
    )
    val input = listOf(chatB, chatA, chatC, chatD)
    val sorted = PopopxChatListLedger.sortByEffectiveTimestamp(input, snapshot)
    assertEquals(
      listOf(chatD.chatInfo.id, chatA.chatInfo.id, chatC.chatInfo.id, chatB.chatInfo.id),
      sorted.map { it.chatInfo.id },
    )
    assertEquals(
      listOf(chatB.chatInfo.id, chatA.chatInfo.id, chatC.chatInfo.id, chatD.chatInfo.id),
      PopopxChatListLedger.sortByEffectiveTimestamp(input, PopopxChatListLedgerSnapshot.Empty)
        .map { it.chatInfo.id },
    )
    assertEquals(
      listOf(chatB.chatInfo.id),
      PopopxChatListLedger.sortByEffectiveTimestamp(listOf(chatB), snapshot).map { it.chatInfo.id },
    )
  }

  @Test
  fun blindRelayHostNotifiesAnonymousSentOncePerSuccessfulPath() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val header = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(relayFullLink("a")))

      val legacyBackend = FakeBlindRelayBackend()
      val legacySent = CopyOnWriteArrayList<Long>()
      val (legacyResult, _) = deliverAnonymousForTest(
        header = header,
        messageId = "wake-legacy-0001",
        now = now,
        backend = legacyBackend,
        onAnonymousSent = { legacySent += it },
      )
      val legacyReceipt = assertNotNull(legacyResult.getOrNull())
      assertEquals("smp-anon-912-1202", legacyReceipt.relayReference)
      assertEquals(listOf(912L), legacySent.toList())
      assertEquals(
        listOf("connect", "publish:811", "await:811", "send:912", "deleteInternal:912"),
        legacyBackend.calls.toList(),
      )

      val preparedBackend = FakeBlindRelayBackend()
      preparedBackend.preparedRoute = PopopxBlindRelayDeliveryRoute.Temporary(912L, 811L)
      preparedBackend.awaitContactId = null
      preparedBackend.awaitPreparedContactId = 912L
      val preparedSent = CopyOnWriteArrayList<Long>()
      val (preparedResult, _) = deliverAnonymousForTest(
        header = header,
        messageId = "wake-prepared-0001",
        now = now,
        backend = preparedBackend,
        onAnonymousSent = { preparedSent += it },
      )
      val preparedReceipt = assertNotNull(preparedResult.getOrNull())
      assertEquals("smp-anon-912-1202", preparedReceipt.relayReference)
      assertEquals(listOf(912L), preparedSent.toList())
      assertEquals(listOf("send:912", "deleteInternal:912"), preparedBackend.calls.toList())

      val directBackend = FakeBlindRelayBackend()
      directBackend.preparedRoute = PopopxBlindRelayDeliveryRoute.DirectSent(920L, listOf(1401L, 1402L))
      val directSent = CopyOnWriteArrayList<Long>()
      val (directResult, _) = deliverAnonymousForTest(
        header = header,
        messageId = "wake-direct-0001",
        now = now,
        backend = directBackend,
        onAnonymousSent = { directSent += it },
      )
      val directReceipt = assertNotNull(directResult.getOrNull())
      assertEquals("smp-anon-920-1402", directReceipt.relayReference)
      assertEquals(listOf(920L), directSent.toList())
      assertEquals(listOf("deleteInternal:920"), directBackend.calls.toList())
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun blindRelayHostSkipsAnonymousSentWakeOnFailuresAndIsolatesCallbackErrors() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val header = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(relayFullLink("a")))
      var failureCounter = 0
      suspend fun assertFailureNoWake(setup: (FakeBlindRelayBackend) -> Unit) {
        failureCounter += 1
        val backend = FakeBlindRelayBackend().also(setup)
        val sent = CopyOnWriteArrayList<Long>()
        val (result, _) = deliverAnonymousForTest(
          header = header,
          messageId = "wake-fail-$failureCounter",
          now = now,
          backend = backend,
          onAnonymousSent = { sent += it },
        )
        assertEquals(PopopxMeshBridgeError.DeliveryUnavailable, result.exceptionOrNull())
        assertTrue(sent.isEmpty())
      }
      assertFailureNoWake { backend -> backend.connectConnectionId = null }
      assertFailureNoWake { backend -> backend.publishError = IllegalStateException("publish") }
      assertFailureNoWake { backend -> backend.awaitContactId = null }
      assertFailureNoWake { backend -> backend.sendError = IllegalStateException("send") }
      assertFailureNoWake { backend -> backend.sendItems = emptyList() }
      assertFailureNoWake { backend ->
        backend.preparedRoute = PopopxBlindRelayDeliveryRoute.Temporary(912L, 811L)
        backend.awaitPreparedContactId = null
      }
      assertFailureNoWake { backend ->
        backend.preparedRoute = PopopxBlindRelayDeliveryRoute.Failed("plan_rejected")
      }
      assertFailureNoWake { backend ->
        backend.preparedRoute = PopopxBlindRelayDeliveryRoute.DirectSent(0L, listOf(1201L))
      }

      val throwingSent = CopyOnWriteArrayList<Long>()
      val throwingBackend = FakeBlindRelayBackend()
      val (throwingResult, _) = deliverAnonymousForTest(
        header = header,
        messageId = "wake-throwing-0001",
        now = now,
        backend = throwingBackend,
        onAnonymousSent = { contactId ->
          throwingSent += contactId
          throw IllegalStateException("wake failed")
        },
      )
      val throwingReceipt = assertNotNull(throwingResult.getOrNull())
      assertEquals("smp-anon-912-1202", throwingReceipt.relayReference)
      assertEquals(listOf(912L), throwingSent.toList())
      assertEquals(
        listOf("connect", "publish:811", "await:811", "send:912", "deleteInternal:912"),
        throwingBackend.calls.toList(),
      )
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun offlineReadSyntheticInboundInheritsReadOnMainCopyPromotionWithoutNotification() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    val tempDir = Files.createTempDirectory("popopx-synthetic-read-promotion").toFile()
    val ledgerFile = File(tempDir, PopopxSyntheticInboxStore.FILE_NAME)
    val contactId = 4_242L
    val sharedMsgId = "read-promotion-shared-1"
    val messageId = "read-promotion-router-1"
    val body = "read offline before reconnect"
    val previousChatId = chatModel.chatId.value
    val previousCurrentUser = chatModel.currentUser.value
    val previousUsers = chatModel.users.toList()
    try {
      val store = PopopxSyntheticInboxStore(fileURL = ledgerFile)
      val message = PopopxSyntheticInboxMessage(
        localItemId = PopopxSyntheticInboxStore.itemIdFor(messageId),
        sharedMsgId = sharedMsgId,
        text = body,
        routedContactId = contactId,
        receivedAtMs = now,
        senderMeshPublicKeyHex = identitySeed(311).meshPublicKeyHex,
        messageId = messageId,
      )
      assertTrue(store.append(message))
      val user = User.sampleData.copy(userId = 77L, remoteHostId = null)
      val contact = Contact.sampleData.copy(
        contactId = contactId,
        localDisplayName = "buddy",
        profile = LocalProfile.sampleData.copy(
          profileId = contactId,
          displayName = "buddy",
          fullName = "Buddy",
        ),
      )
      val chatInfo = ChatInfo.Direct(contact)
      val chatsCtx = ChatModel.ChatsContext(null, store)
      val chat = Chat(remoteHostId = null, chatInfo = chatInfo, chatItems = emptyList())
      withContext(Dispatchers.Main) {
        chatModel.chatId.value = chatInfo.id
        chatModel.currentUser.value = user
        chatModel.users.clear()
        chatModel.users.add(UserInfo(user, 0))
        chatsCtx.chats.value.clear()
        chatsCtx.chats.value.add(chat)
        chatsCtx.chatItems.value.clear()
      }
      val syntheticItem = message.toChatItem()
      assertTrue(syntheticItem.isRcvNew)
      withContext(Dispatchers.Main) {
        chatsCtx.addChatItem(null, chatInfo, syntheticItem)
      }
      assertEquals(1, chatsCtx.chats.value.first { it.id == chatInfo.id }.chatStats.unreadCount)
      assertEquals(1, chatModel.users.first { it.user.userId == 77L }.unreadCount)

      withContext(Dispatchers.Main) {
        chatsCtx.markChatItemsRead(null, chatInfo.id, listOf(syntheticItem.id))
      }
      assertEquals(0, chatsCtx.chats.value.first { it.id == chatInfo.id }.chatStats.unreadCount)
      assertEquals(0, chatModel.users.first { it.user.userId == 77L }.unreadCount)
      assertIs<CIStatus.RcvRead>(
        assertNotNull(chatsCtx.chatItems.value.firstOrNull { it.id == syntheticItem.id }).meta.itemStatus
      )
      val reopened = PopopxSyntheticInboxStore(fileURL = ledgerFile)
      assertTrue(assertNotNull(reopened.message(messageId = messageId)).read)

      withContext(Dispatchers.Main) {
        PopopxSyntheticInboxReconciler.removeSyntheticChatItems(chatsCtx, sharedMsgId, messageId)
      }
      val promoted = PopopxSyntheticInboxReconciler.reconcileInboundSmpSharedId(
        sharedMsgId = sharedMsgId,
        inboundContactId = contactId,
        dedup = PopopxSharedMessageDeduplicator.inMemory(),
        store = reopened,
      )
      assertTrue(promoted.accept)
      assertTrue(promoted.synthetic)
      assertTrue(promoted.shouldRemoveSyntheticRows)
      assertTrue(promoted.inheritedRead)
      assertFalse(PopopxSyntheticInboxStore(fileURL = ledgerFile).contains(messageId))

      val realItem = ChatItem(
        chatDir = CIDirection.DirectRcv(),
        meta = CIMeta.getSample(
          id = 202L,
          ts = Instant.fromEpochMilliseconds(now),
          text = body,
          status = CIStatus.RcvNew(),
          msgUuid = messageId,
          itemSharedMsgId = sharedMsgId,
        ),
        content = CIContent.RcvMsgContent(msgContent = MsgContent.MCText(body)),
        quotedItem = null,
        reactions = emptyList(),
        file = null,
      )
      assertTrue(realItem.isRcvNew)
      val promotedItem = PopopxSyntheticInboxReconciler.promotedMainCopyItem(realItem, promoted.inheritedRead)
      assertFalse(promotedItem.isRcvNew)
      assertIs<CIStatus.RcvRead>(promotedItem.meta.itemStatus)
      withContext(Dispatchers.Main) {
        chatsCtx.addChatItem(null, chatInfo, promotedItem)
      }
      assertEquals(0, chatsCtx.chats.value.first { it.id == chatInfo.id }.chatStats.unreadCount)
      assertEquals(0, chatModel.users.first { it.user.userId == 77L }.unreadCount)

      var notifications = 0
      assertFalse(
        PopopxSyntheticInboxReconciler.dispatchMainCopyNotification(promoted.inheritedRead) {
          notifications++
        }
      )
      assertEquals(0, notifications)

      val unreadItem = ChatItem(
        chatDir = CIDirection.DirectRcv(),
        meta = CIMeta.getSample(
          id = 203L,
          ts = Instant.fromEpochMilliseconds(now + 1_000L),
          text = "fresh unread",
          status = CIStatus.RcvNew(),
          msgUuid = "fresh-unread-1",
          itemSharedMsgId = "fresh-unread-1",
        ),
        content = CIContent.RcvMsgContent(msgContent = MsgContent.MCText("fresh unread")),
        quotedItem = null,
        reactions = emptyList(),
        file = null,
      )
      assertTrue(PopopxSyntheticInboxReconciler.promotedMainCopyItem(unreadItem, false).isRcvNew)
      assertTrue(
        PopopxSyntheticInboxReconciler.dispatchMainCopyNotification(false) {
          notifications++
        }
      )
      assertEquals(1, notifications)
      withContext(Dispatchers.Main) {
        chatsCtx.addChatItem(null, chatInfo, unreadItem)
      }
      assertEquals(1, chatsCtx.chats.value.first { it.id == chatInfo.id }.chatStats.unreadCount)
      assertEquals(1, chatModel.users.first { it.user.userId == 77L }.unreadCount)
    } finally {
      withContext(Dispatchers.Main) {
        chatModel.chatId.value = previousChatId
        chatModel.currentUser.value = previousCurrentUser
        chatModel.users.clear()
        chatModel.users.addAll(previousUsers)
      }
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun positiveMainItemReadSyncsBridgedUplinkSyntheticInboxRead() {
    val now = 1_800_000_000_000L
    val tempDir = Files.createTempDirectory("popopx-synthetic-positive-read").toFile()
    val ledgerFile = File(tempDir, PopopxSyntheticInboxStore.FILE_NAME)
    val contactId = 4_242L
    val otherContactId = 4_243L
    val messageId = "uplink-bridge-read-1"
    val otherMessageId = "uplink-bridge-read-2"
    try {
      val store = PopopxSyntheticInboxStore(fileURL = ledgerFile)
      assertTrue(
        store.append(
          PopopxSyntheticInboxMessage(
            localItemId = PopopxSyntheticInboxStore.itemIdFor(messageId),
            sharedMsgId = messageId,
            text = "bridged uplink read by main copy",
            routedContactId = contactId,
            receivedAtMs = now,
            senderMeshPublicKeyHex = identitySeed(312).meshPublicKeyHex,
            messageId = messageId,
          ),
        )
      )
      assertTrue(
        store.append(
          PopopxSyntheticInboxMessage(
            localItemId = PopopxSyntheticInboxStore.itemIdFor(otherMessageId),
            sharedMsgId = otherMessageId,
            text = "other contact stays unread",
            routedContactId = otherContactId,
            receivedAtMs = now,
            senderMeshPublicKeyHex = identitySeed(313).meshPublicKeyHex,
            messageId = otherMessageId,
          ),
        )
      )
      assertFalse(assertNotNull(store.message(messageId = messageId)).read)

      ChatController.persistSyntheticRead(ChatType.Direct, contactId, listOf(202L), store)

      val reopened = PopopxSyntheticInboxStore(fileURL = ledgerFile)
      assertTrue(assertNotNull(reopened.message(messageId = messageId)).read)
      assertFalse(assertNotNull(reopened.message(messageId = otherMessageId)).read)
    } finally {
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun identityAdoptReleasesPremaskOnlyForNewFriendWhileKeepingHardMasks() {
    val base = 1_800_000_000_000L
    PopopxSilentChatMask.clear()
    try {
      val backend = FakeBlindRelayBackend()
      val host = PopopxBlindRelayProductionHost(backend = backend, nowMillis = { base })
      val baseConn = assertNotNull(Contact.sampleData.activeConn)
      fun requestContact(contactId: Long, connId: Long, requestId: Long): Contact =
        Contact.sampleData.copy(
          contactId = contactId,
          localDisplayName = "ZanyPremask",
          profile = LocalProfile.sampleData.copy(
            profileId = contactId,
            displayName = "ZanyPremask",
            fullName = "ZanyPremask",
          ),
          activeConn = baseConn.copy(connId = connId, connStatus = ConnStatus.Prepared),
          contactRequestId = requestId,
        )
      val friend = PopopxMeshIdentity.generate()
      val linkStore = PopopxMeshContactLinkStore(FakeMeshSecrets())
      val friendId = 4_301L
      assertNotNull(
        linkStore.bind(
          contactId = friendId,
          meshFingerprint = friend.meshFingerprintHex,
          smpIdentity = null,
          nowMillis = base,
          meshPublicKeyHex = friend.meshPublicKeyHex,
        )
      )
      val premasked = requestContact(940L, 301L, 551L)
      assertTrue(host.premaskInboundContact(premasked))
      assertTrue(PopopxSilentChatMask.isPremaskedRelayContact(940L))
      assertTrue(PopopxSilentChatMask.hidesContact(940L))
      val adoptedIds = mutableListOf<Long>()
      val announced = mutableListOf<Pair<Long, String>>()
      val adopted = PopopxMeshIdentityExchange.adoptFromSmp(
        contactId = 940L,
        rawText = "PPXID1:${friend.meshPublicKeyHex}",
        store = linkStore,
        nowMillis = base + 1_000L,
        isLiveContact = { it == friendId },
        onAdopted = { adoptedIds += it },
        releasePremasked = { host.releasePremaskedInboundContact(it, "mesh_identity") },
        announce = { id, reason -> announced += id to reason },
      )
      assertEquals(friendId, assertNotNull(adopted).contactId)
      assertEquals(listOf(friendId), adoptedIds)
      assertEquals(listOf(friendId to "mesh_identity_adopted"), announced)
      assertFalse(host.isPremaskedInboundContact(940L))
      assertFalse(PopopxSilentChatMask.isPremaskedRelayContact(940L))
      assertFalse(PopopxSilentChatMask.hidesContact(940L))
      assertFalse(PopopxSilentChatMask.hidesConnection(301L))
      assertFalse(PopopxSilentChatMask.hidesRequest(551L))

      assertTrue(host.premaskInboundContact(requestContact(941L, 302L, 561L)))
      val newcomer = PopopxMeshIdentity.generate()
      val newcomerAdopted = PopopxMeshIdentityExchange.adoptFromSmp(
        contactId = 941L,
        rawText = "PPXID1:${newcomer.meshPublicKeyHex}",
        store = linkStore,
        nowMillis = base + 2_000L,
        isLiveContact = { it == friendId },
        onAdopted = { adoptedIds += it },
        releasePremasked = { host.releasePremaskedInboundContact(it, "mesh_identity") },
        announce = { id, reason -> announced += id to reason },
      )
      assertEquals(941L, assertNotNull(newcomerAdopted).contactId)
      assertEquals(listOf(friendId, 941L), adoptedIds)
      assertEquals(
        listOf(friendId to "mesh_identity_adopted", 941L to "mesh_identity_adopted"),
        announced,
      )
      assertEquals(
        newcomer.meshFingerprintHex,
        assertNotNull(linkStore.forContact(941L).singleOrNull()).meshFingerprint,
      )
      assertFalse(host.isPremaskedInboundContact(941L))
      assertFalse(PopopxSilentChatMask.isPremaskedRelayContact(941L))
      assertFalse(PopopxSilentChatMask.hidesContact(941L))
      assertFalse(PopopxSilentChatMask.hidesConnection(302L))
      assertFalse(PopopxSilentChatMask.hidesRequest(561L))

      PopopxSilentChatMask.premaskRelayIds(contactId = 4_944L)
      val fallbackAdopted = PopopxMeshIdentityExchange.adoptFromSmp(
        contactId = 4_944L,
        rawText = "PPXID1:${friend.meshPublicKeyHex}",
        store = linkStore,
        nowMillis = base + 3_000L,
        isLiveContact = { it == friendId },
        onAdopted = { adoptedIds += it },
        announce = { id, reason -> announced += id to reason },
      )
      assertEquals(friendId, assertNotNull(fallbackAdopted).contactId)
      assertFalse(PopopxSilentChatMask.isPremaskedRelayContact(4_944L))
      assertFalse(PopopxSilentChatMask.hidesContact(4_944L))

      PopopxSilentChatMask.premaskRelayIds(contactId = 945L)
      PopopxSilentChatMask.maskContact(945L)
      val hardMaskedAdopted = PopopxMeshIdentityExchange.adoptFromSmp(
        contactId = 945L,
        rawText = "PPXID1:${friend.meshPublicKeyHex}",
        store = linkStore,
        nowMillis = base + 4_000L,
        isLiveContact = { it == friendId },
        onAdopted = { adoptedIds += it },
        releasePremasked = { host.releasePremaskedInboundContact(it, "mesh_identity") },
        announce = { id, reason -> announced += id to reason },
      )
      assertNull(hardMaskedAdopted)
      assertTrue(PopopxSilentChatMask.hidesContact(945L))
      assertTrue(host.isPremaskedInboundContact(945L) || PopopxSilentChatMask.isPremaskedRelayContact(945L))
      assertEquals(listOf(friendId, 941L, friendId), adoptedIds)
      assertEquals(
        listOf(
          friendId to "mesh_identity_adopted",
          941L to "mesh_identity_adopted",
          friendId to "mesh_identity_adopted",
        ),
        announced,
      )
      assertTrue(backend.calls.isEmpty())
    } finally {
      PopopxSilentChatMask.clear()
    }
  }

  @Test
  fun offlineQueuePurgesOrphanedEntriesForDeletedContactWithoutSending() = runBlocking<Unit> {
    val now = 1_800_000_000_000L
    fun queued(messageId: String, contactId: Long): PopopxOfflineQueueEntry =
      PopopxOfflineQueueEntry(
        messageId = messageId,
        contactId = contactId,
        text = "queued $messageId",
        localItemId = PopopxOfflineQueue.localItemIdFor(messageId),
        createdAtMs = now,
        updatedAtMs = now,
        phase = PopopxOfflinePhase.QUEUED,
        bleDelivered = false,
        pendingSmp = true,
      )
    val previousChatId = chatModel.chatId.value
    try {
      val queue = PopopxOfflineQueue.inMemory()
      assertTrue(queue.append(queued("orphan-restore", 5L), now))
      assertTrue(queue.append(queued("live-restore", 6L), now + 1))
      val ctx = ChatModel.ChatsContext(null, PopopxSyntheticInboxStore.inMemory())
      assertFalse(ctx.isContactDeleted(5L))
      val liveContact = Contact.sampleData.copy(
        contactId = 6L,
        localDisplayName = "live",
        profile = LocalProfile.sampleData.copy(
          profileId = 6L,
          displayName = "live",
          fullName = "Live",
        ),
      )
      val liveChat = Chat(
        remoteHostId = null,
        chatInfo = ChatInfo.Direct(liveContact),
        chatItems = emptyList(),
      )
      ctx.updateChats(listOf(liveChat))
      assertTrue(ctx.isContactDeleted(5L))
      assertFalse(ctx.isContactDeleted(6L))
      val syntheticId = assertNotNull(
        PopopxMeshBridgeInboundRouting.bridgeIncomingContactId(identitySeed(306).meshPublicKeyHex)
      )
      assertFalse(ctx.isContactDeleted(syntheticId))

      val smpCalls = CopyOnWriteArrayList<String>()
      val flushed = CopyOnWriteArrayList<String>()
      val router = PopopxMessageRouter(
        queue = queue,
        online = { true },
        nowMillis = { now + 10 },
        membershipAllows = { true },
        sendSmp = { entry ->
          smpCalls += entry.messageId
          true
        },
        onFlushed = { flushed += it.messageId },
        contactDeleted = { ctx.isContactDeleted(it) },
      )
      assertEquals(1, router.flushPendingMessagesOnNetworkRestore(now + 10))
      assertEquals(listOf("live-restore"), smpCalls.toList())
      assertEquals(listOf("live-restore"), flushed.toList())
      assertNull(queue.entry("orphan-restore"))
      assertNull(queue.entry("live-restore"))
      assertTrue(queue.queuedEntries(now + 10).isEmpty())

      assertTrue(queue.append(queued("orphan-contact", 5L), now + 15))
      assertTrue(queue.append(queued("live-contact", 6L), now + 16))
      assertEquals(0, router.flushQueuedForContact(5L, "contact_connected", now + 20))
      assertEquals(listOf("live-restore"), smpCalls.toList())
      assertNull(queue.entry("orphan-contact"))
      assertEquals(1, router.flushQueuedForContact(6L, "contact_connected", now + 20))
      assertEquals(listOf("live-restore", "live-contact"), smpCalls.toList())
      assertEquals(listOf("live-restore", "live-contact"), flushed.toList())
      assertNull(queue.entry("live-contact"))
      assertTrue(queue.queuedEntries(now + 20).isEmpty())
    } finally {
      chatModel.chatId.value = previousChatId
    }
  }
}
