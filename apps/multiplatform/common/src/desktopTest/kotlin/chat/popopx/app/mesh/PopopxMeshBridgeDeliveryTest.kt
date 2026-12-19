package chat.popopx.app.mesh

import chat.popopx.common.crypto.hexDecode
import chat.popopx.common.crypto.hexEncode
import chat.popopx.common.mesh.PopopxMeshAdvancedSettings
import chat.popopx.common.mesh.PopopxMeshBridgeAck
import chat.popopx.common.mesh.PopopxMeshBridgeCarrier
import chat.popopx.common.mesh.PopopxMeshBridgeCrypto
import chat.popopx.common.mesh.PopopxMeshBridgeEnvelope
import chat.popopx.common.mesh.PopopxMeshBridgeError
import chat.popopx.common.mesh.PopopxMeshBridgeHeaderBuilder
import chat.popopx.common.mesh.PopopxMeshBridgeLimits
import chat.popopx.common.mesh.PopopxMeshFullInvitationLink
import chat.popopx.common.mesh.PopopxMeshBridgePayloadKind
import chat.popopx.common.mesh.PopopxMeshBridgeProductionDelivery
import chat.popopx.common.mesh.PopopxMeshBridgeContact
import chat.popopx.common.mesh.PopopxMeshIdentity
import chat.popopx.common.mesh.PopopxReverseMeshBridgeCodec
import chat.popopx.common.mesh.PopopxMeshSMPDeliveryHeader
import chat.popopx.common.mesh.decodeBridgeUtf8Strict
import chat.popopx.common.model.ChatType
import chat.popopx.common.model.popopxAppChatItemDedupId
import com.russhwolf.settings.PropertiesSettings
import java.util.Base64
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class PopopxMeshBridgeDeliveryTest {
  private val senderSeedHex = "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20"
  private val senderPubHex = "07a37cbc142093c8b755dc1b10e86cb426374ad16aa853ed0bdfc0b2b86d1c7c"
  private val recipientSeedHex = "808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f"
  private val recipientPubHex = "493e82fc74464a59268817623d2053c5eb8e2cc4a988b4fee179ec6b010d531d"
  private val katText = "bridge KAT 你好 / slash"
  private val katCiphertextHex =
    "0107a37cbc142093c8b755dc1b10e86cb426374ad16aa853ed0bdfc0b2b86d1c7c" +
      "000102030405060708090a0b" +
      "436f345cc1ff3ce28790d4539578748fd76de267fda538430ae2f5c7778e58590bead05aa2aa2980e6"
  private val katCarrierText =
    "PPXBRG1:eyJjaXBoZXJ0ZXh0Ijoib0tHaW82U2xwcWM9IiwibWVzc2FnZV9pZCI6Im1zZy1jYXJyaWVyLWthdCIs" +
      "InBhY2tldF9pZCI6Im1zZy1jYXJyaWVyLWthdCIsInYiOjF9"
  private val iosContactLink =
    "popopx:/contact#/?v=2&smp=smp%3A%2F%2FtargetKey%40relay.example.invalid%2Fqueue-target%23%2F%3Fv%3D1"
  private val encodedSmpField =
    "smp%3A%2F%2FtargetKey%40relay.example.invalid%2Fqueue-target%23%2F%3Fv%3D1"

  private fun hex(value: String): ByteArray = assertNotNull(hexDecode(value, value.length / 2))

  private val sender: PopopxMeshIdentity
    get() = assertNotNull(PopopxMeshIdentity.of(hex(senderSeedHex)))

  private val recipient: PopopxMeshIdentity
    get() = assertNotNull(PopopxMeshIdentity.of(hex(recipientSeedHex)))

  private fun base64UrlNoPad(text: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(text.encodeToByteArray())

  private fun envelope(
    messageId: String = "msg-1",
    packetId: String? = null,
    text: String = "hello via bridge",
    hopTTL: Int = 5,
    localMeshOnly: Boolean = false,
    payloadKind: PopopxMeshBridgePayloadKind = PopopxMeshBridgePayloadKind.TEXT,
    header: PopopxMeshSMPDeliveryHeader = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(iosContactLink)),
  ): PopopxMeshBridgeEnvelope {
    val ciphertext = assertNotNull(
      PopopxMeshBridgeCrypto.seal(messageId, text, sender, recipient.meshPublicKeyHex)
    )
    return PopopxMeshBridgeEnvelope(
      messageId = messageId,
      packetId = packetId ?: messageId,
      smpHeader = header,
      ciphertext = ciphertext,
      payloadKind = payloadKind,
      localMeshOnly = localMeshOnly,
      hopTTL = hopTTL,
    )
  }

  @Test
  fun bridgeCryptoMatchesIosVectorOutByteForByte() {
    // Fixed Swift CryptoKit vector from contract/vector.out (iOS 43e8f5aed).
    val vectorSenderPrivHex = "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20"
    val vectorRecipientPrivHex = "65666768696a6b6c6d6e6f707172737475767778797a7b7c7d7e7f8081828384"
    val vectorSenderPubHex = "07a37cbc142093c8b755dc1b10e86cb426374ad16aa853ed0bdfc0b2b86d1c7c"
    val vectorRecipientPubHex = "5714769d116bf76436ae74bc793d2c30ad1903c59ac5273805c7e2698b410c36"
    val vectorSharedHex = "c9ea6a3f79a000b60b076d4afc990b272f3f0b5aaa3f0b8713c209273e363863"
    val vectorAadHex =
      "706f706f70782e6d6573682e6272696467652e763100766563746f722d6d73672d30303031" +
        "0007a37cbc142093c8b755dc1b10e86cb426374ad16aa853ed0bdfc0b2b86d1c7c" +
        "5714769d116bf76436ae74bc793d2c30ad1903c59ac5273805c7e2698b410c36"
    val vectorKeyHex = "cc68ef15bb53b5c38d1a495f9f5124b3d48a9f2a79ac85337b573cf8e4de2a9c"
    val vectorNonceHex = "a0a1a2a3a4a5a6a7a8a9aaab"
    val vectorCiphertextHex =
      "0107a37cbc142093c8b755dc1b10e86cb426374ad16aa853ed0bdfc0b2b86d1c7c" +
        "a0a1a2a3a4a5a6a7a8a9aaab" +
        "6d53a47fb5cb9ca78a20989ca66345983dc458582550d60742b38a3aacfa304cc5" +
        "af9f97324b62124c08c2df"
    val vectorCiphertextB64 =
      "AQejfLwUIJPIt1XcGxDobLQmN0rRaqhT7QvfwLK4bRx8oKGio6SlpqeoqaqrbVOkf7XLnKeKIJicpmNFmD3EWFglUNYHQrOKOqz6MEzFr5+XMktiEkwIwt8="
    val vectorCarrierText =
      "PPXBRG1:eyJjaXBoZXJ0ZXh0IjoiQVFlamZMd1VJSlBJdDFYY0d4RG9iTFFtTjByUmFxaFQ3UXZmd0xLNGJSeDhvS0dpbzZTbHBxZW9xYXFyYlZPa2Y3WExuS2VLSUppY3BtTkZtRDNFV0ZnbFVOWUhRck9LT3F6Nk1FekZyNStYTWt0aUVrd0l3dDg9IiwibWVzc2FnZV9pZCI6InZlY3Rvci1tc2ctMDAwMSIsInBhY2tldF9pZCI6InZlY3Rvci1tc2ctMDAwMSIsInYiOjF9"
    val vectorMessageId = "vector-msg-0001"
    val vectorPlaintext = "hello from iOS bridge vector"

    val vectorSender = assertNotNull(PopopxMeshIdentity.of(hex(vectorSenderPrivHex)))
    val vectorRecipient = assertNotNull(PopopxMeshIdentity.of(hex(vectorRecipientPrivHex)))
    assertEquals(vectorSenderPubHex, vectorSender.meshPublicKeyHex)
    assertEquals(vectorRecipientPubHex, vectorRecipient.meshPublicKeyHex)

    val shared = assertNotNull(PopopxMeshBridgeCrypto.sharedSecret(vectorSender, vectorRecipientPubHex))
    assertEquals(vectorSharedHex, hexEncode(shared))
    val aad = PopopxMeshBridgeCrypto.associatedData(
      vectorMessageId.encodeToByteArray(),
      hex(vectorSenderPubHex),
      hex(vectorRecipientPubHex),
    )
    assertEquals(vectorAadHex, hexEncode(aad))
    val key = assertNotNull(PopopxMeshBridgeCrypto.deriveKey(shared, aad))
    assertEquals(vectorKeyHex, hexEncode(key))

    val sealed = assertNotNull(
      PopopxMeshBridgeCrypto.sealWithNonce(
        vectorMessageId,
        vectorPlaintext,
        vectorSender,
        vectorRecipientPubHex,
        hex(vectorNonceHex),
      )
    )
    assertEquals(89, sealed.size)
    assertEquals(vectorCiphertextHex, hexEncode(sealed))
    assertEquals(vectorCiphertextB64, Base64.getEncoder().encodeToString(sealed))
    assertEquals(vectorPlaintext, PopopxMeshBridgeCrypto.open(sealed, vectorMessageId, vectorRecipient))
    val tampered = sealed.copyOf().also { it[40] = (it[40].toInt() xor 1).toByte() }
    assertNull(PopopxMeshBridgeCrypto.open(tampered, vectorMessageId, vectorRecipient))

    val carrier = assertNotNull(PopopxMeshBridgeCarrier.of(vectorMessageId, null, sealed))
    assertEquals(vectorCarrierText, carrier.encodedText())
    val decoded = assertNotNull(PopopxMeshBridgeCarrier.decode(vectorCarrierText))
    assertEquals(1, decoded.v)
    assertEquals(vectorMessageId, decoded.messageId)
    assertEquals(vectorMessageId, decoded.packetId)
    assertContentEquals(sealed, decoded.ciphertext)
    assertEquals(carrier, decoded)
  }

  @Test
  fun bridgeCryptoMatchesIosKatAndOpensOnlyForItsMessageAndRecipient() {
    assertEquals(senderPubHex, sender.meshPublicKeyHex)
    assertEquals(recipientPubHex, recipient.meshPublicKeyHex)
    val nonce = hex("000102030405060708090a0b")
    val sealed = assertNotNull(
      PopopxMeshBridgeCrypto.sealWithNonce("msg-kat-1", katText, sender, recipient.meshPublicKeyHex, nonce)
    )
    assertEquals(katCiphertextHex, hexEncode(sealed))
    assertEquals(61, PopopxMeshBridgeCrypto.OVERHEAD_BYTES)
    assertEquals(katText, PopopxMeshBridgeCrypto.open(sealed, "msg-kat-1", recipient))
    assertNull(PopopxMeshBridgeCrypto.open(sealed, "msg-kat-2", recipient))
    assertNull(PopopxMeshBridgeCrypto.open(sealed, "msg-kat-1", sender))
    val tampered = sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
    assertNull(PopopxMeshBridgeCrypto.open(tampered, "msg-kat-1", recipient))
    // Nonce is copied between header and ciphertext, and the version byte gates opening.
    assertContentEquals(nonce, sealed.copyOfRange(33, 45))
    val wrongVersion = sealed.copyOf().also { it[0] = 2 }
    assertNull(PopopxMeshBridgeCrypto.open(wrongVersion, "msg-kat-1", recipient))
  }

  @Test
  fun bridgeCryptoEnforcesSizeIdAndKeyBoundaries() {
    val nonce = ByteArray(12)
    val maxPlaintext = PopopxMeshBridgeLimits.maxCiphertextBytes - PopopxMeshBridgeCrypto.OVERHEAD_BYTES
    val exact = assertNotNull(
      PopopxMeshBridgeCrypto.sealWithNonce("id", "a".repeat(maxPlaintext), sender, recipient.meshPublicKeyHex, nonce)
    )
    assertEquals(2048, exact.size)
    assertNull(
      PopopxMeshBridgeCrypto.sealWithNonce("id", "a".repeat(maxPlaintext + 1), sender, recipient.meshPublicKeyHex, nonce)
    )
    assertNull(PopopxMeshBridgeCrypto.sealWithNonce("   ", "x", sender, recipient.meshPublicKeyHex, nonce))
    assertNull(PopopxMeshBridgeCrypto.sealWithNonce("i".repeat(129), "x", sender, recipient.meshPublicKeyHex, nonce))
    assertNull(PopopxMeshBridgeCrypto.sealWithNonce("id", "x", sender, "00".repeat(32), nonce))
    assertNull(PopopxMeshBridgeCrypto.sealWithNonce("id", "x", sender, "not-hex", nonce))
    assertNull(PopopxMeshBridgeCrypto.sealWithNonce("id", "x", sender, recipient.meshPublicKeyHex, ByteArray(11)))

    val good = assertNotNull(PopopxMeshBridgeCrypto.sealWithNonce("id", "x", sender, recipient.meshPublicKeyHex, nonce))
    assertNull(PopopxMeshBridgeCrypto.open(good.copyOf(60), "id", recipient))
    val oversized = ByteArray(2049).also { it[0] = 1 }
    assertNull(PopopxMeshBridgeCrypto.open(oversized, "id", recipient))
    val zeroSender = ByteArray(PopopxMeshBridgeCrypto.OVERHEAD_BYTES).also { it[0] = 1 }
    assertNull(PopopxMeshBridgeCrypto.open(zeroSender, "id", recipient))
    assertNull(PopopxMeshBridgeCrypto.open(good, " ", recipient))
    assertNull(PopopxMeshBridgeCrypto.open(good, "i".repeat(129), recipient))

    assertNull(decodeBridgeUtf8Strict(byteArrayOf(0xC3.toByte())))
    assertNull(decodeBridgeUtf8Strict(byteArrayOf(0xFF.toByte())))
    assertEquals("ok 你好", decodeBridgeUtf8Strict("ok 你好".encodeToByteArray()))
  }

  @Test
  fun bridgeHeaderBuilderMatchesIosContactLinkVector() {
    val header = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(iosContactLink))
    assertEquals("smp://targetKey@relay.example.invalid/queue-target#/?v=1", header.relayAddress)
    assertEquals(iosContactLink, header.recipientKey)
    assertEquals("queue-target", header.queueID)
    assertTrue(header.isValid)
    assertEquals("queue-target", PopopxMeshBridgeHeaderBuilder.queueID(header.relayAddress))
    assertEquals(
      "smp://targetKey@relay.example.invalid/queue-target#/?v=1",
      PopopxMeshBridgeHeaderBuilder.smpRelayAddress("  $iosContactLink  "),
    )
    // `+` is not a space in Swift's removingPercentEncoding.
    val plus = assertNotNull(
      PopopxMeshBridgeHeaderBuilder.header("x?smp=smp%3A%2F%2Fid%40relay.invalid%2Fq%2B1")
    )
    assertEquals("smp://id@relay.invalid/q+1", plus.relayAddress)
    assertEquals("q+1", plus.queueID)

    assertNull(PopopxMeshBridgeHeaderBuilder.header("https://not-smp.example.invalid/queue"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("smp=not-smp"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("x?smp=smp%3A%2F%2Fid%40relay.invalid%2F%ZZ"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header(""))
    assertNull(PopopxMeshBridgeHeaderBuilder.header(null))
    assertNull(PopopxMeshBridgeHeaderBuilder.queueID("https://relay.invalid/q"))
    assertNull(PopopxMeshBridgeHeaderBuilder.queueID("smp://relay.invalid"))
  }

  @Test
  fun bridgeHeaderBuilderAcceptsShortProfileLinks() {
    val key = "A".repeat(43)
    val httpsLink = "https://relay.example.invalid/a#$key"
    val httpsHeader = assertNotNull(PopopxMeshBridgeHeaderBuilder.header("  $httpsLink  "))
    assertEquals("smp://relay.example.invalid", httpsHeader.relayAddress)
    assertEquals(httpsLink, httpsHeader.recipientKey)
    assertNull(httpsHeader.queueID)
    assertTrue(httpsHeader.isValid)
    assertEquals(
      "smp://relay.example.invalid",
      PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(httpsLink),
    )

    val queryLink = "https://relay.example.invalid:5225/g#$key?v=1"
    val queryHeader = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(queryLink))
    assertEquals("smp://relay.example.invalid:5225", queryHeader.relayAddress)
    assertEquals(queryLink, queryHeader.recipientKey)
    assertNull(queryHeader.queueID)

    val schemeLink = "popopx:/c#$key?x=1&h=relay.example.invalid,backup.example.invalid"
    val schemeHeader = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(schemeLink))
    assertEquals("smp://relay.example.invalid", schemeHeader.relayAddress)
    assertEquals(schemeLink, schemeHeader.recipientKey)
    assertNull(schemeHeader.queueID)

    val encodedHostLink = "popopx:/r#$key?h=relay.example.invalid%3A5225"
    assertEquals(
      "smp://relay.example.invalid:5225",
      assertNotNull(PopopxMeshBridgeHeaderBuilder.header(encodedHostLink)).relayAddress,
    )

    val linkId = "bGluay1pZA"
    val invitationLink = "https://relay.example.invalid/i#$linkId/$key"
    val invitationHeader = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(invitationLink))
    assertEquals("smp://relay.example.invalid", invitationHeader.relayAddress)
    assertEquals(invitationLink, invitationHeader.recipientKey)
    assertNull(invitationHeader.queueID)
    assertTrue(invitationHeader.isValid)
    assertEquals(
      "smp://relay.example.invalid",
      PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress(invitationLink),
    )
    val schemeInvitationLink = "popopx:/i#$linkId/$key?h=relay.example.invalid,backup.example.invalid"
    val schemeInvitationHeader = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(schemeInvitationLink))
    assertEquals("smp://relay.example.invalid", schemeInvitationHeader.relayAddress)
    assertEquals(schemeInvitationLink, schemeInvitationHeader.recipientKey)
    assertNull(schemeInvitationHeader.queueID)

    assertNull(PopopxMeshBridgeHeaderBuilder.header("https://relay.example.invalid"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("https://relay.example.invalid/contact#$key"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("https://relay.example.invalid/A#$key"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("https://relay.example.invalid/a#${"A".repeat(42)}"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("https://relay.example.invalid/a#${"A".repeat(43)}="))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("https://relay.example.invalid/a#${"A".repeat(42)}+"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("https://relay.example.invalid/i#$key"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("https://relay.example.invalid/i#/$key"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("https://relay.example.invalid/i#$linkId/"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("https://relay.example.invalid/i#$linkId/${"A".repeat(42)}"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("https://relay.example.invalid/i#$linkId/$key/more"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("https://relay.example.invalid/i#${linkId}=/$key"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("https://relay.example.invalid/i#$linkId/${"A".repeat(42)}+"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("popopx:/i#$linkId/$key"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("popopx:/i#$linkId/$key?h="))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("https://user@relay.example.invalid/a#$key"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("popopx:/a#$key"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("popopx:/a#$key?x=1"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("popopx:/a#$key?h="))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("popopx:/a#$key?h=relay.example.invalid%ZZ"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("popopx:/a#$key?h=user@relay.example.invalid"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header("http://relay.example.invalid/a#$key"))
    assertNull(PopopxMeshBridgeHeaderBuilder.header(null))
  }

  @Test
  fun bridgeCarrierMatchesIosJsonAndStrictDecoderRules() {
    val decoded = assertNotNull(PopopxMeshBridgeCarrier.decode(katCarrierText))
    assertEquals(1, decoded.v)
    assertEquals("msg-carrier-kat", decoded.messageId)
    assertEquals("msg-carrier-kat", decoded.packetId)
    assertContentEquals(hex("a0a1a2a3a4a5a6a7"), decoded.ciphertext)
    val rebuilt = assertNotNull(
      PopopxMeshBridgeCarrier.of("msg-carrier-kat", null, hex("a0a1a2a3a4a5a6a7"))
    )
    assertEquals(katCarrierText, rebuilt.encodedText())

    val slashCiphertext = byteArrayOf(0xfb.toByte(), 0xff.toByte(), 0xbf.toByte())
    val slashCarrier = assertNotNull(PopopxMeshBridgeCarrier.of(" msg/with/slash ", null, slashCiphertext))
    assertEquals("msg/with/slash", slashCarrier.messageId)
    assertEquals("msg/with/slash", slashCarrier.packetId)
    val slashText = assertNotNull(slashCarrier.encodedText())
    val slashJson = String(Base64.getUrlDecoder().decode(slashText.removePrefix(PopopxMeshBridgeCarrier.WIRE_PREFIX)))
    assertTrue(slashJson.contains("\\/"), "Swift JSONEncoder escapes the solidus: $slashJson")
    assertEquals(slashCarrier, PopopxMeshBridgeCarrier.decode(slashText))

    val withPacket = assertNotNull(PopopxMeshBridgeCarrier.of("m1", "p1", slashCiphertext))
    val withPacketDecoded = assertNotNull(PopopxMeshBridgeCarrier.decode(assertNotNull(withPacket.encodedText())))
    assertEquals("m1", withPacketDecoded.messageId)
    assertEquals("p1", withPacketDecoded.packetId)
    assertContentEquals(slashCiphertext, withPacketDecoded.ciphertext)

    // Standard base64 with two padding chars (`==`) round-trips.
    val twoPadCarrier = assertNotNull(PopopxMeshBridgeCarrier.of("two-pad", null, byteArrayOf(0x01)))
    val twoPadText = assertNotNull(twoPadCarrier.encodedText())
    assertEquals(twoPadCarrier, PopopxMeshBridgeCarrier.decode(twoPadText))

    assertNull(PopopxMeshBridgeCarrier.of("", null, byteArrayOf(1)))
    assertNull(PopopxMeshBridgeCarrier.of("i".repeat(129), null, byteArrayOf(1)))
    assertNull(PopopxMeshBridgeCarrier.of("m", "p".repeat(129), byteArrayOf(1)))
    assertNull(PopopxMeshBridgeCarrier.of("m", null, ByteArray(0)))
    assertNull(PopopxMeshBridgeCarrier.of("m", null, ByteArray(2049)))

    assertNull(PopopxMeshBridgeCarrier.decode("not-a-carrier"))
    assertNull(PopopxMeshBridgeCarrier.decode("PPXBRG1:" + katCarrierText.removePrefix("PPXBRG1:").dropLast(1) + "="))
    assertNull(PopopxMeshBridgeCarrier.decode("PPXBRG1:!"))
    val jsonWith = { body: String -> "PPXBRG1:" + base64UrlNoPad(body) }
    val ctBase64 = "oKGio6Slpqc="
    assertNull(
      PopopxMeshBridgeCarrier.decode(
        jsonWith("{\"ciphertext\":\"$ctBase64\",\"message_id\":\"m\",\"packet_id\":\"m\",\"v\":2}")
      )
    )
    assertNull(
      PopopxMeshBridgeCarrier.decode(
        jsonWith("{\"ciphertext\":\"$ctBase64\",\"message_id\":\"m\",\"packet_id\":\"m\"}")
      )
    )
    assertNull(
      PopopxMeshBridgeCarrier.decode(
        jsonWith("{\"ciphertext\":\"$ctBase64\",\"packet_id\":\"m\",\"v\":1}")
      )
    )
    assertNull(
      PopopxMeshBridgeCarrier.decode(
        jsonWith("{\"ciphertext\":\"oKGio6Slpqc\",\"message_id\":\"m\",\"packet_id\":\"m\",\"v\":1}")
      )
    )
    assertNull(
      PopopxMeshBridgeCarrier.decode(
        jsonWith("{\"ciphertext\":\"$ctBase64\",\"message_id\":\"m\",\"packet_id\":\"m\",\"v\":1} trailing")
      )
    )
    // Contract §3: duplicate keys are rejected; unknown keys are ignored.
    assertNull(
      PopopxMeshBridgeCarrier.decode(
        jsonWith("{\"ciphertext\":\"$ctBase64\",\"message_id\":\"m\",\"message_id\":\"n\",\"packet_id\":\"m\",\"v\":1}")
      )
    )
    assertNull(
      PopopxMeshBridgeCarrier.decode(
        jsonWith("{\"ciphertext\":\"$ctBase64\",\"message_id\":\"m\",\"packet_id\":\"m\",\"v\":1,\"v\":1}")
      )
    )
    val withUnknown = assertNotNull(
      PopopxMeshBridgeCarrier.decode(
        jsonWith("{\"ciphertext\":\"$ctBase64\",\"extra\":true,\"message_id\":\"m\",\"packet_id\":\"m\",\"v\":1}")
      )
    )
    assertEquals("m", withUnknown.messageId)
    val nullPacket = assertNotNull(
      PopopxMeshBridgeCarrier.decode(
        jsonWith("{\"ciphertext\":\"$ctBase64\",\"message_id\":\"m\",\"packet_id\":null,\"v\":1}")
      )
    )
    assertEquals("m", nullPacket.packetId)
    assertNull(PopopxMeshBridgeCarrier.decode("PPXBRG1:" + "A".repeat(9000)))
  }

  @Test
  fun bridgeAckMatchesIosJsonAndStrictDecoderRules() {
    assertEquals("PPXBRG1_ACK:", PopopxMeshBridgeAck.WIRE_PREFIX)
    assertEquals(1, PopopxMeshBridgeAck.SCHEMA_VERSION)
    assertEquals(1024, PopopxMeshBridgeAck.MAX_ENCODED_TEXT_BYTES)
    val katText =
      "PPXBRG1_ACK:eyJhY2tlZF9tZXNzYWdlX2lkIjoiYnJpZGdlLWFjay1tc2ctMDAwMSIsInYiOjF9"
    val ack = assertNotNull(PopopxMeshBridgeAck.of(" bridge-ack-msg-0001 "))
    assertEquals(1, ack.v)
    assertEquals("bridge-ack-msg-0001", ack.ackedMessageId)
    assertEquals(katText, ack.encodedText())
    assertEquals(ack, PopopxMeshBridgeAck.decode(katText))
    assertEquals(
      "{\"acked_message_id\":\"bridge-ack-msg-0001\",\"v\":1}",
      String(Base64.getUrlDecoder().decode(katText.removePrefix(PopopxMeshBridgeAck.WIRE_PREFIX))),
    )

    val slashAck = assertNotNull(PopopxMeshBridgeAck.of(" msg/with/slash "))
    val slashText = assertNotNull(slashAck.encodedText())
    assertEquals(
      "PPXBRG1_ACK:eyJhY2tlZF9tZXNzYWdlX2lkIjoibXNnXC93aXRoXC9zbGFzaCIsInYiOjF9",
      slashText,
    )
    val slashJson = String(Base64.getUrlDecoder().decode(slashText.removePrefix(PopopxMeshBridgeAck.WIRE_PREFIX)))
    assertEquals("{\"acked_message_id\":\"msg\\/with\\/slash\",\"v\":1}", slashJson)
    assertEquals(slashAck, PopopxMeshBridgeAck.decode(slashText))

    assertNull(PopopxMeshBridgeAck.of(""))
    assertNull(PopopxMeshBridgeAck.of("   "))
    assertNull(PopopxMeshBridgeAck.of("i".repeat(129)))
    val maxId = "i".repeat(128)
    val maxAck = assertNotNull(PopopxMeshBridgeAck.of(maxId))
    assertNotNull(maxAck.encodedText())
    assertEquals(maxId, PopopxMeshBridgeAck.decode(assertNotNull(maxAck.encodedText()))?.ackedMessageId)

    val frame = { json: String -> PopopxMeshBridgeAck.WIRE_PREFIX + base64UrlNoPad(json) }
    // iOS validates the decoded struct through the same trimming init as the encoder.
    val paddedId = assertNotNull(
      PopopxMeshBridgeAck.decode(frame("{\"acked_message_id\":\"  msg-trim  \",\"v\":1}"))
    )
    assertEquals("msg-trim", paddedId.ackedMessageId)
    // Unknown keys are ignored; missing/null/non-numeric versions are rejected.
    assertEquals(
      "msg-extra",
      PopopxMeshBridgeAck.decode(frame("{\"acked_message_id\":\"msg-extra\",\"extra\":true,\"v\":1}"))?.ackedMessageId,
    )
    assertNull(PopopxMeshBridgeAck.decode(frame("{\"acked_message_id\":\"msg\"}")))
    assertNull(PopopxMeshBridgeAck.decode(frame("{\"acked_message_id\":\"msg\",\"v\":null}")))
    assertNull(PopopxMeshBridgeAck.decode(frame("{\"acked_message_id\":\"msg\",\"v\":2}")))
    assertNull(PopopxMeshBridgeAck.decode(frame("{\"acked_message_id\":\"msg\",\"v\":\"1\"}")))
    assertNull(PopopxMeshBridgeAck.decode(frame("{\"acked_message_id\":1,\"v\":1}")))
    assertNull(PopopxMeshBridgeAck.decode(frame("{\"acked_message_id\":\"\",\"v\":1}")))
    assertNull(PopopxMeshBridgeAck.decode(frame("{\"acked_message_id\":\"${"i".repeat(129)}\",\"v\":1}")))
    assertNull(PopopxMeshBridgeAck.decode(frame("{\"v\":1}")))
    assertNull(PopopxMeshBridgeAck.decode(frame("{\"acked_message_id\":\"msg\",\"v\":1} trailing")))
    assertNull(PopopxMeshBridgeAck.decode(frame("[]")))
    // Android's strict contract rejects duplicate keys (the carrier does the same).
    assertNull(
      PopopxMeshBridgeAck.decode(frame("{\"acked_message_id\":\"a\",\"acked_message_id\":\"b\",\"v\":1}"))
    )
    assertNull(PopopxMeshBridgeAck.decode(frame("{\"acked_message_id\":\"a\",\"v\":1,\"v\":1}")))

    assertNull(PopopxMeshBridgeAck.decode(""))
    assertNull(PopopxMeshBridgeAck.decode("PPXBRG1_ACK:"))
    assertNull(PopopxMeshBridgeAck.decode("PPXBRG1:" + katText.removePrefix(PopopxMeshBridgeAck.WIRE_PREFIX)))
    assertNull(PopopxMeshBridgeAck.decode(" $katText"))
    assertNull(PopopxMeshBridgeAck.decode("$katText\n"))
    assertNull(PopopxMeshBridgeAck.decode("PPXBRG1_ACK:!"))
    assertNull(
      PopopxMeshBridgeAck.decode(
        "PPXBRG1_ACK:" + katText.removePrefix(PopopxMeshBridgeAck.WIRE_PREFIX) + "="
      )
    )
    assertNull(
      PopopxMeshBridgeAck.decode(
        PopopxMeshBridgeAck.WIRE_PREFIX +
          Base64.getUrlEncoder().withoutPadding().encodeToString(byteArrayOf(0xC3.toByte()))
      )
    )
    assertNull(PopopxMeshBridgeAck.decode(PopopxMeshBridgeAck.WIRE_PREFIX + "A".repeat(9000)))
    assertNull(PopopxMeshBridgeAck.decode(katText + " ".repeat(PopopxMeshBridgeAck.MAX_ENCODED_TEXT_BYTES)))
  }

  @Test
  fun bridgeAckDecodesRawUtf8JsonPayloadFromIos() {
    val ack = assertNotNull(PopopxMeshBridgeAck.of("raw-json-msg-0001"))
    val raw = PopopxMeshBridgeAck.WIRE_PREFIX + "{\"acked_message_id\":\"raw-json-msg-0001\",\"v\":1}"
    assertEquals(ack, PopopxMeshBridgeAck.decode(raw))
    assertEquals(
      "slash/msg",
      PopopxMeshBridgeAck.decode(
        PopopxMeshBridgeAck.WIRE_PREFIX + "{\"acked_message_id\":\"slash\\/msg\",\"v\":1}"
      )?.ackedMessageId,
    )
    assertNull(PopopxMeshBridgeAck.decode(PopopxMeshBridgeAck.WIRE_PREFIX + "{\"acked_message_id\":\"m\",\"v\":2}"))
    assertNull(PopopxMeshBridgeAck.decode(PopopxMeshBridgeAck.WIRE_PREFIX + "{\"acked_message_id\":\"m\",\"v\":1} trailing"))
    assertNull(PopopxMeshBridgeAck.decode(PopopxMeshBridgeAck.WIRE_PREFIX + "{\"acked_message_id\":\"m\"}"))
    assertNull(PopopxMeshBridgeAck.decode(PopopxMeshBridgeAck.WIRE_PREFIX + "{\"acked_message_id\":\"m\"," + "\"x\":\"${"i".repeat(1024)}\",\"v\":1}"))
  }

  @Test
  fun productionDeliveryMatchesContactSendsOpaqueCarrierAndCleansUpLocalRow() = runBlocking {
    val sent = mutableListOf<Pair<Long, String>>()
    val deleted = mutableListOf<Pair<Long, List<Long>>>()
    val delivery = PopopxMeshBridgeProductionDelivery(
      enabled = { true },
      online = { true },
      contacts = {
        listOf(
          // Same relay and queue reached through a different contact link: iOS matches on relay+queue.
          PopopxMeshBridgeContact(7L, "popopx:/contact#/?v=9&smp=$encodedSmpField"),
        )
      },
      sendCarrier = { contactId, text ->
        sent.add(contactId to text)
        listOf(101L, 102L)
      },
      deleteInternal = { contactId, ids ->
        deleted.add(contactId to ids)
        true
      },
      nowMillis = { 5_000L },
    )
    val env = envelope(messageId = "msg-prod-1", packetId = "pkt-prod-1", text = "hello via bridge")
    val receipt = assertNotNull(delivery.deliverBridgeEnvelope(env).getOrNull())
    assertEquals("smp-7-102", receipt.relayReference)
    assertEquals(listOf(7L to sent.single().second), sent.map { 7L to it.second }.take(1))
    assertEquals(7L, sent.single().first)
    val carrier = assertNotNull(PopopxMeshBridgeCarrier.decode(sent.single().second))
    assertEquals("msg-prod-1", carrier.messageId)
    assertEquals("pkt-prod-1", carrier.packetId)
    assertContentEquals(env.ciphertext, carrier.ciphertext)
    assertEquals(
      "hello via bridge",
      PopopxMeshBridgeCrypto.open(carrier.ciphertext, carrier.messageId, recipient),
    )
    assertEquals(listOf(7L to listOf(101L, 102L)), deleted)
  }

  @Test
  fun productionDeliveryResolvesExactContactLinkAndHonorsEveryGate() = runBlocking {
    val header = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(iosContactLink))
    val sent = mutableListOf<Long>()
    val deleted = mutableListOf<List<Long>>()
    var enabled = true
    var online = true
    var sendResult: List<Long> = listOf(55L)
    var contacts = listOf(PopopxMeshBridgeContact(9L, header.recipientKey))
    val delivery = PopopxMeshBridgeProductionDelivery(
      enabled = { enabled },
      online = { online },
      contacts = { contacts },
      sendCarrier = { contactId, _ ->
        sent.add(contactId)
        sendResult
      },
      deleteInternal = { _, ids ->
        deleted.add(ids)
        true
      },
      nowMillis = { 100L },
    )
    fun code(result: Result<*>): String? = (result.exceptionOrNull() as? PopopxMeshBridgeError)?.code

    assertEquals("smp-9-55", delivery.deliverBridgeEnvelope(envelope("ok-1")).getOrNull()?.relayReference)
    assertEquals(9L, sent.single())

    // Exact recipientKey match (no relay/queue comparison needed).
    assertEquals("smp-9-55", delivery.deliverBridgeEnvelope(envelope("ok-2")).getOrNull()?.relayReference)

    enabled = false
    assertEquals("bridge_disabled", code(delivery.deliverBridgeEnvelope(envelope("gate-1"))))
    enabled = true
    online = false
    assertEquals("bridge_offline", code(delivery.deliverBridgeEnvelope(envelope("gate-2"))))
    online = true
    assertEquals("local_mesh_only", code(delivery.deliverBridgeEnvelope(envelope("gate-3", localMeshOnly = true))))
    assertEquals(
      "unsupported_payload",
      code(delivery.deliverBridgeEnvelope(envelope("gate-4", payloadKind = PopopxMeshBridgePayloadKind.BINARY))),
    )
    assertEquals("invalid_bridge_envelope", code(delivery.deliverBridgeEnvelope(envelope("gate-5", hopTTL = 0))))
    assertEquals("invalid_bridge_envelope", code(delivery.deliverBridgeEnvelope(envelope("gate-6", hopTTL = 8))))
    val validCiphertext = assertNotNull(
      PopopxMeshBridgeCrypto.seal("valid-id", "x", sender, recipient.meshPublicKeyHex)
    )
    val blankIdEnvelope = PopopxMeshBridgeEnvelope(
      "   ", "   ", header, validCiphertext, payloadKind = PopopxMeshBridgePayloadKind.TEXT, hopTTL = 5,
    )
    assertEquals("invalid_bridge_envelope", code(delivery.deliverBridgeEnvelope(blankIdEnvelope)))
    val longId = "i".repeat(129)
    val longIdEnvelope = PopopxMeshBridgeEnvelope(
      longId, longId, header, validCiphertext, payloadKind = PopopxMeshBridgePayloadKind.TEXT, hopTTL = 5,
    )
    assertEquals("invalid_bridge_envelope", code(delivery.deliverBridgeEnvelope(longIdEnvelope)))
    assertEquals(
      "invalid_delivery_header",
      code(delivery.deliverBridgeEnvelope(envelope("gate-7", header = header.copy(queueID = "   ")))),
    )
    assertEquals(
      "invalid_delivery_header",
      code(
        delivery.deliverBridgeEnvelope(
          envelope("gate-8", header = PopopxMeshSMPDeliveryHeader("https://relay.invalid", "k", null))
        )
      ),
    )
    val emptyCiphertext = PopopxMeshBridgeEnvelope(
      "gate-9", "gate-9", header, ByteArray(0),
      payloadKind = PopopxMeshBridgePayloadKind.TEXT, hopTTL = 5,
    )
    assertEquals("invalid_bridge_envelope", code(delivery.deliverBridgeEnvelope(emptyCiphertext)))
    val oversized = PopopxMeshBridgeEnvelope(
      "gate-10", "gate-10", header, ByteArray(PopopxMeshBridgeLimits.maxCiphertextBytes + 1),
      payloadKind = PopopxMeshBridgePayloadKind.TEXT, hopTTL = 5,
    )
    assertEquals("oversized_ciphertext", code(delivery.deliverBridgeEnvelope(oversized)))

    contacts = emptyList()
    assertEquals("delivery_unavailable", code(delivery.deliverBridgeEnvelope(envelope("gate-11"))))
    contacts = listOf(PopopxMeshBridgeContact(9L, header.recipientKey))
    sendResult = emptyList()
    assertEquals("smp_send_failed", code(delivery.deliverBridgeEnvelope(envelope("gate-12"))))

    // Only the two successful deliveries and the empty-send attempt reached the sender; only the
    // successful sends have a local row to clean up.
    assertEquals(listOf(9L, 9L, 9L), sent)
    assertEquals(2, deleted.size)
  }

  @Test
  fun productionDeliveryPrefersExactShortLinkOverEarlierSameHostContacts() = runBlocking {
    val linkA = "https://relay.example.invalid/a#${"A".repeat(43)}"
    val linkB = "https://relay.example.invalid/g#${"B".repeat(43)}"
    val sent = mutableListOf<Long>()
    val deleted = mutableListOf<List<Long>>()
    val delivery = PopopxMeshBridgeProductionDelivery(
      enabled = { true },
      online = { true },
      contacts = {
        listOf(
          PopopxMeshBridgeContact(1L, linkA),
          PopopxMeshBridgeContact(2L, linkB),
        )
      },
      sendCarrier = { contactId, _ ->
        sent.add(contactId)
        listOf(77L)
      },
      deleteInternal = { _, ids ->
        deleted.add(ids)
        true
      },
      nowMillis = { 1_000L },
    )
    val headerB = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(linkB))
    val receipt = delivery.deliverBridgeEnvelope(envelope("short-exact", header = headerB)).getOrNull()
    assertEquals("smp-2-77", receipt?.relayReference)
    assertEquals(listOf(2L), sent)
    assertEquals(listOf(listOf(77L)), deleted)

    // A short-link header carries no queue identity: without an exact raw-link match it must not fall back
    // to an unrelated contact that happens to share the same host.
    val linkC = "https://relay.example.invalid/r#${"C".repeat(43)}"
    val headerC = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(linkC))
    val missing = delivery.deliverBridgeEnvelope(envelope("short-missing", header = headerC))
    assertEquals("delivery_unavailable", (missing.exceptionOrNull() as? PopopxMeshBridgeError)?.code)
    assertEquals(listOf(2L), sent)
  }

  @Test
  fun productionDeliveryRateLimitsGloballyAtTwentyPerSixtySeconds() = runBlocking {
    var now = 10_000L
    val delivery = PopopxMeshBridgeProductionDelivery(
      enabled = { true },
      online = { true },
      contacts = { listOf(PopopxMeshBridgeContact(7L, iosContactLink)) },
      sendCarrier = { _, _ -> listOf(5L) },
      deleteInternal = { _, _ -> true },
      nowMillis = { now },
    )
    repeat(PopopxMeshBridgeLimits.maxDeliveriesPerWindow) { index ->
      val result = delivery.deliverBridgeEnvelope(envelope("rate-$index"))
      assertTrue(result.isSuccess, "delivery $index should pass: ${result.exceptionOrNull()}")
    }
    val rejected = delivery.deliverBridgeEnvelope(envelope("rate-over"))
    assertEquals("bridge_rate_limited", (rejected.exceptionOrNull() as? PopopxMeshBridgeError)?.code)
    now += PopopxMeshBridgeLimits.rateWindowMillis + 1
    assertTrue(delivery.deliverBridgeEnvelope(envelope("rate-resumed")).isSuccess)
  }

  @Test
  fun appChatItemDedupIdMatchesIosFormulaAndChatTypeRawValues() {
    assertEquals("app:42:@:7:11:1700000000000", popopxAppChatItemDedupId(42L, ChatType.Direct, 7L, 11L, 1_700_000_000_000L))
    assertEquals("app:42:#:7:11:1700000000000", popopxAppChatItemDedupId(42L, ChatType.Group, 7L, 11L, 1_700_000_000_000L))
    assertEquals("app:42:*:7:11:1700000000000", popopxAppChatItemDedupId(42L, ChatType.Local, 7L, 11L, 1_700_000_000_000L))
    assertEquals("app:42:<@:7:11:1700000000000", popopxAppChatItemDedupId(42L, ChatType.ContactRequest, 7L, 11L, 1_700_000_000_000L))
    assertEquals("app:42:::7:11:1700000000000", popopxAppChatItemDedupId(42L, ChatType.ContactConnection, 7L, 11L, 1_700_000_000_000L))
  }

  @Test
  fun advancedSettingsPersistPerContactLocalMeshOnly() {
    val defaults = PropertiesSettings(Properties())
    val advanced = PopopxMeshAdvancedSettings(defaults)
    assertFalse(advanced.localMeshOnly(42L))
    assertFalse(advanced.localMeshOnly(43L))
    advanced.setLocalMeshOnly(true, 42L)
    assertTrue(advanced.localMeshOnly(42L))
    assertFalse(advanced.localMeshOnly(43L))
    val key = PopopxMeshAdvancedSettings.LOCAL_MESH_ONLY_KEY_PREFIX + "42"
    assertEquals("chat.popopx.mesh.advanced.localOnly.contact.42", key)
    assertTrue(defaults.getBoolean(key, false))
    advanced.setLocalMeshOnly(false, 42L)
    assertFalse(advanced.localMeshOnly(42L))
    assertFalse(defaults.hasKey(key))
    advanced.setLocalMeshOnly(true, 0L)
    assertFalse(advanced.localMeshOnly(0L))
    PopopxMeshAdvancedSettings.setLocalMeshOnly(true, 44L, defaults)
    assertTrue(PopopxMeshAdvancedSettings.localMeshOnly(44L, defaults))
  }

  @Test
  fun bridgeHeaderBuilderAcceptsCoreFullInvitationLinks() {
    val link = coreAnonymousInvitationLink()
    val linkBytes = link.encodeToByteArray().size
    assertTrue(linkBytes > PopopxMeshBridgeLimits.maxHeaderFieldBytes)
    assertTrue(linkBytes <= PopopxMeshBridgeLimits.maxFullInvitationLinkBytes)
    assertTrue(PopopxMeshFullInvitationLink.looksLikeLink(link))
    val parsed = assertNotNull(PopopxMeshFullInvitationLink.parse(link))
    assertTrue(parsed.relayAddress.startsWith("smp://1234-w==@smp.example.invalid:5223/3456-w==#/?"))
    assertTrue(parsed.relayAddress.contains("dh="))
    assertEquals("3456-w==", parsed.queueId)
    val header = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(link))
    assertEquals(link, header.recipientKey)
    assertEquals(parsed.relayAddress, header.relayAddress)
    assertEquals("3456-w==", header.queueID)
    assertTrue(header.isValid)
    assertEquals(parsed.relayAddress, PopopxMeshBridgeHeaderBuilder.smpRelayAddress(link))
    assertEquals("3456-w==", PopopxMeshBridgeHeaderBuilder.queueID(parsed.relayAddress))
    assertTrue(
      PopopxReverseMeshBridgeCodec.isValidFullInvitationLink(
        link,
        header.relayAddress,
        assertNotNull(header.queueID),
      ),
    )

    val httpsLink = coreAnonymousInvitationLink(base = "https://popopx.chat/")
    assertTrue(PopopxMeshFullInvitationLink.looksLikeLink(httpsLink))
    val httpsHeader = assertNotNull(PopopxMeshBridgeHeaderBuilder.header(httpsLink))
    assertEquals(httpsLink, httpsHeader.recipientKey)
    assertEquals(parsed.relayAddress, httpsHeader.relayAddress)
    assertEquals("3456-w==", httpsHeader.queueID)
    assertTrue(httpsHeader.isValid)

    val contactHeader = assertNotNull(
      PopopxMeshBridgeHeaderBuilder.header(coreAnonymousInvitationLink(mode = "contact")),
    )
    assertEquals(parsed.relayAddress, contactHeader.relayAddress)
    assertEquals("3456-w==", contactHeader.queueID)
    assertTrue(contactHeader.isValid)

    val direct = PopopxMeshSMPDeliveryHeader(parsed.relayAddress, link, parsed.queueId)
    assertTrue(direct.isValid)
    assertFalse(
      direct.copy(
        recipientKey = link + "A".repeat(PopopxMeshBridgeLimits.maxFullInvitationLinkBytes),
      ).isValid,
    )

    val malformed = listOf(
      link.substringBefore("&e2e="),
      link + "&x=1",
      link + "&v=2",
      link + "&rk=%ZZ",
      coreAnonymousInvitationLink(kemKey = ""),
      link.replace("%26kem_key%3D", "%26kem_ct%3D"),
      coreAnonymousInvitationLink(mode = "bogus"),
      coreAnonymousInvitationLink(base = "http://popopx.chat/"),
      link + "&data=" + "A".repeat(500),
    )
    for (bad in malformed) {
      assertNull(PopopxMeshFullInvitationLink.parse(bad), "full link parser must reject: $bad")
      assertNull(PopopxMeshBridgeHeaderBuilder.header(bad), "header builder must reject: $bad")
    }
  }

}
