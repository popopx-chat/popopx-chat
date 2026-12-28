package chat.popopx.app.hardware

import chat.popopx.common.hardware.PopopxHardwareActiveRelayConfig
import chat.popopx.common.hardware.PopopxHardwareCodec
import chat.popopx.common.hardware.PopopxHardwareOneTapProvisioning
import chat.popopx.common.hardware.PopopxHardwareProvisionMapping
import chat.popopx.common.hardware.PopopxHardwareRelayKind
import chat.popopx.meshtastic.hardware.PopopxPairErrors
import chat.popopx.meshtastic.hardware.PopopxPairException
import chat.popopx.meshtastic.hardware.PopopxPairProtocol
import chat.popopx.meshtastic.hardware.PopopxPairProvision
import chat.popopx.meshtastic.hardware.PopopxPairRandom
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxHardwareProvisionMappingTest {
  private fun key(seed: Int): ByteArray = ByteArray(32) { index ->
    val value = (index * 23 + seed * 11 + 1) and 0xff
    if (value == 0) 1 else value.toByte()
  }

  private fun assertFormat(block: () -> Unit) {
    val error = assertFailsWith<PopopxPairException> { block() }
    assertEquals(PopopxPairErrors.FORMAT, error.code, error.message)
  }

  @Test
  fun parsesSmpAndXftpEndpointsWithCredentialsIpv6AndQueueDecoding() {
    val smp = assertNotNull(
      PopopxHardwareProvisionMapping.parseEndpoint(
        " smp://user:pass@relay.example.com:5223/queues/q%2Fone?x=1#frag ",
        PopopxHardwareRelayKind.SMP,
      ),
    )
    assertEquals(PopopxHardwareRelayKind.SMP, smp.kind)
    assertEquals("smp://user:pass@relay.example.com:5223/queues/q%2Fone?x=1#frag", smp.relayAddress)
    assertEquals("relay.example.com", smp.host)
    assertEquals(5223, smp.port)
    assertEquals("q/one", smp.queueId)
    assertEquals("smp|${smp.relayAddress}|q/one", smp.id)

    val defaultPort = assertNotNull(PopopxHardwareProvisionMapping.parseEndpoint("smp://relay.example/app/queueA/"))
    assertEquals(PopopxHardwareProvisionMapping.DEFAULT_PORT, defaultPort.port)
    assertEquals("queueA", defaultPort.queueId)

    val ipv6 = assertNotNull(PopopxHardwareProvisionMapping.parseEndpoint("smp://[2001:db8::1]:8443/q6"))
    assertEquals("2001:db8::1", ipv6.host)
    assertEquals(8443, ipv6.port)
    assertEquals("q6", ipv6.queueId)
    val ipv6Default = assertNotNull(PopopxHardwareProvisionMapping.parseEndpoint("xftp://[2001:db8::2]"))
    assertEquals("2001:db8::2", ipv6Default.host)
    assertEquals(443, ipv6Default.port)
    assertEquals("", ipv6Default.queueId)

    val xftp = assertNotNull(PopopxHardwareProvisionMapping.parseEndpoint("xftp://files.example:7443/box%20one"))
    assertEquals(PopopxHardwareRelayKind.XFTP, xftp.kind)
    assertEquals("files.example", xftp.host)
    assertEquals(7443, xftp.port)
    assertEquals("box one", xftp.queueId)
    val xftpNoQueue = assertNotNull(PopopxHardwareProvisionMapping.parseEndpoint("xftp://files.example", PopopxHardwareRelayKind.XFTP))
    assertEquals("", xftpNoQueue.queueId)
    assertEquals("xftp|${xftpNoQueue.relayAddress}|", xftpNoQueue.id)

    assertNull(PopopxHardwareProvisionMapping.parseEndpoint("smp://relay.example/q", PopopxHardwareRelayKind.XFTP))
    assertNull(PopopxHardwareProvisionMapping.parseEndpoint("xftp://relay.example/q", PopopxHardwareRelayKind.SMP))
  }

  @Test
  fun rejectsMalformedOrOversizedEndpoints() {
    val invalid = listOf(
      "",
      "   ",
      "https://relay.example/q",
      "smp://",
      "smp:///q",
      "smp://relay.example",
      "smp://relay.example/",
      "smp://relay.example/%ZZ",
      "smp://relay.example:0/q",
      "smp://relay.example:65536/q",
      "smp://relay.example:abc/q",
      "smp://relay.example:/q",
      "smp://[2001:db8::1/q",
      "smp://[::1]x/q",
      "smp://ho st/q",
      "smp://@/q",
      "smp://relay.example/q\u0000x",
      "smp://${"h".repeat(129)}/q",
      "smp://relay.example/${"q".repeat(513)}",
      "smp://relay.example/" + "a".repeat(500),
    )
    for (address in invalid) {
      assertNull(PopopxHardwareProvisionMapping.parseEndpoint(address), "expected invalid: $address")
    }
    val huge = "smp://relay.example/" + "a".repeat(600)
    assertNull(PopopxHardwareProvisionMapping.parseEndpoint(huge))
    assertNotNull(PopopxHardwareProvisionMapping.parseEndpoint("xftp://relay.example/%ZZ"))
  }

  @Test
  fun extractsPercentDecodedAddressParametersFromContactLinks() {
    val link =
      "popopx://contact?v=1&smp=${java.net.URLEncoder.encode("smp://relay.example:5223/queues/q/one", "UTF-8")}" +
        "&xftp=${java.net.URLEncoder.encode("xftp://files.example/box", "UTF-8")}#ignored"
    assertEquals("smp://relay.example:5223/queues/q/one", PopopxHardwareProvisionMapping.addressParameter("smp", link))
    assertEquals("xftp://files.example/box", PopopxHardwareProvisionMapping.addressParameter("xftp", link))
    assertNull(PopopxHardwareProvisionMapping.addressParameter("missing", link))
    assertNull(PopopxHardwareProvisionMapping.addressParameter("smp", "smp="))
    assertNull(PopopxHardwareProvisionMapping.addressParameter("smp", "smp=%ZZ"))
    assertNull(PopopxHardwareProvisionMapping.addressParameter("smp", "smp=%2"))
    assertEquals("smp://relay/q", PopopxHardwareProvisionMapping.addressParameter("smp", "smp=smp%3A%2F%2Frelay%2Fq&other=1"))
  }

  @Test
  fun fingerprintsShortQueuesVerbatimAndHashesLongQueues() {
    assertEquals("short-queue", PopopxHardwareProvisionMapping.fingerprint("short-queue"))
    val sixtyFour = "q".repeat(64)
    assertEquals(sixtyFour, PopopxHardwareProvisionMapping.fingerprint(sixtyFour))
    val sixtyFive = "q".repeat(65)
    val expected = MessageDigest.getInstance("SHA-256").digest(sixtyFive.encodeToByteArray()).copyOfRange(0, 16)
    assertEquals(PopopxHardwareCodec.hex(expected), PopopxHardwareProvisionMapping.fingerprint(sixtyFive))
    assertEquals(32, PopopxHardwareProvisionMapping.fingerprint(sixtyFive).length)
    val emptyFp = MessageDigest.getInstance("SHA-256").digest(ByteArray(0)).copyOfRange(0, 16)
    assertEquals(PopopxHardwareCodec.hex(emptyFp), PopopxHardwareProvisionMapping.fingerprint(""))
  }

  @Test
  fun buildsSmpXftpAndCombinedProvisionPayloadsForPpv1() {
    val recipient = key(1)
    val smpEndpoint = assertNotNull(PopopxHardwareProvisionMapping.parseEndpoint("smp://relay.example:5223/queueA"))
    val xftpEndpoint = assertNotNull(PopopxHardwareProvisionMapping.parseEndpoint("xftp://files.example/box"))
    val smp = PopopxHardwareProvisionMapping.smpConfig(smpEndpoint, recipient)
    assertEquals("relay.example", smp.host)
    assertEquals(5223, smp.port)
    assertEquals(smpEndpoint.relayAddress, smp.relayAddress)
    assertEquals("queueA", smp.queueId)
    assertEquals("queueA", smp.recipientFp)
    assertContentEquals(recipient, smp.recipientKey)
    val xftp = PopopxHardwareProvisionMapping.xftpConfig(xftpEndpoint, recipient)
    assertEquals(xftpEndpoint.relayAddress, xftp.relayAddress)
    assertEquals("box", xftp.queueId)
    assertContentEquals(recipient, xftp.recipientKey)

    val combined = PopopxHardwareProvisionMapping.buildProvision(smp, xftp)
    val decoded = PopopxPairProtocol.provisionDecode(PopopxPairProtocol.provisionEncode(combined))
    assertEquals(smp.host, decoded.smp?.host)
    assertEquals(smp.port, decoded.smp?.port)
    assertEquals(smp.queueId, decoded.smp?.queueId)
    assertEquals(smp.recipientFp, decoded.smp?.recipientFp)
    assertContentEquals(recipient, decoded.smp?.recipientKey)
    assertEquals(xftp.relayAddress, decoded.xftp?.relayAddress)
    assertEquals(xftp.queueId, decoded.xftp?.queueId)
    assertContentEquals(recipient, decoded.xftp?.recipientKey)

    val link =
      "popopx://contact?smp=${java.net.URLEncoder.encode("smp://relay.example:5223/queueA", "UTF-8")}" +
        "&xftp=${java.net.URLEncoder.encode("xftp://files.example/box", "UTF-8")}"
    val fromLink = assertNotNull(PopopxHardwareProvisionMapping.provision(link, recipient))
    assertEquals("relay.example", fromLink.smp?.host)
    assertEquals("files.example", fromLink.xftp?.relayAddress?.substringAfter("xftp://")?.substringBefore("/"))
    val onlySmp = assertNotNull(PopopxHardwareProvisionMapping.provision("popopx://contact?smp=smp%3A%2F%2Frelay%2Fq", recipient))
    assertNotNull(onlySmp.smp)
    assertNull(onlySmp.xftp)
    val onlyXftp = assertNotNull(PopopxHardwareProvisionMapping.provision("popopx://contact?xftp=xftp%3A%2F%2Ffiles", recipient))
    assertNull(onlyXftp.smp)
    assertNotNull(onlyXftp.xftp)
    assertNull(PopopxHardwareProvisionMapping.provision("popopx://contact?other=1", recipient))
    assertNull(PopopxHardwareProvisionMapping.provision("popopx://contact?smp=smp%3A%2F%2Frelay", recipient))
    assertNotNull(PopopxHardwareProvisionMapping.smpConfig(link, recipient))
    assertNotNull(PopopxHardwareProvisionMapping.xftpConfig(link, recipient))
    assertNull(PopopxHardwareProvisionMapping.smpConfig("popopx://contact?xftp=xftp%3A%2F%2Ffiles", recipient))
    assertNull(PopopxHardwareProvisionMapping.xftpConfig("popopx://contact?smp=smp%3A%2F%2Frelay%2Fq", recipient))
  }

  @Test
  fun parseBaseEndpointAllowsQueueLessSmpHostRowsWhileParseEndpointStaysStrict() {
    val smpBase = assertNotNull(PopopxHardwareProvisionMapping.parseBaseEndpoint("smp://relay.example:5223"))
    assertEquals(PopopxHardwareRelayKind.SMP, smpBase.kind)
    assertEquals("relay.example", smpBase.host)
    assertEquals(5223, smpBase.port)
    assertEquals("", smpBase.queueId)
    assertNull(PopopxHardwareProvisionMapping.parseEndpoint("smp://relay.example:5223"))
    assertNull(PopopxHardwareProvisionMapping.parseBaseEndpoint("smp://relay.example", PopopxHardwareRelayKind.XFTP))
    assertNull(PopopxHardwareProvisionMapping.parseBaseEndpoint("https://relay.example"))
    assertNull(PopopxHardwareProvisionMapping.parseBaseEndpoint("smp://"))
    assertNotNull(PopopxHardwareProvisionMapping.parseBaseEndpoint("xftp://files.example"))
  }

  @Test
  fun oneTapProvisioningGeneratesPerNodeQueuesValidPpv1AndWipesKeys() {
    val random = PopopxPairRandom(SecureRandom())
    val active = PopopxHardwareActiveRelayConfig(
      smpServers = listOf("https://ignored.example", "smp://relay.example:5223"),
      xftpServers = listOf("xftp://files.example"),
    )
    val first = assertNotNull(PopopxHardwareOneTapProvisioning.generate("node-esp32-01", active, random))
    val second = assertNotNull(PopopxHardwareOneTapProvisioning.generate("node-esp32-02", active, random))
    val firstSmp = assertNotNull(first.smp)
    val firstXftp = assertNotNull(first.xftp)
    val secondSmp = assertNotNull(second.smp)
    val secondXftp = assertNotNull(second.xftp)
    assertEquals("relay.example", firstSmp.host)
    assertEquals(5223, firstSmp.port)
    assertTrue(firstSmp.queueId.startsWith("hw-node-esp32-01-"), firstSmp.queueId)
    assertEquals(firstSmp.queueId, firstSmp.recipientFp)
    assertEquals("smp://relay.example:5223/${firstSmp.queueId}", firstSmp.relayAddress)
    assertEquals("xftp://files.example/${firstXftp.queueId}", firstXftp.relayAddress)
    assertTrue(firstXftp.queueId.startsWith("hw-node-esp32-01-"), firstXftp.queueId)
    assertTrue(firstSmp.queueId != firstXftp.queueId)
    assertTrue(firstSmp.queueId != secondSmp.queueId)
    assertTrue(firstXftp.queueId != secondXftp.queueId)
    assertEquals(32, firstSmp.recipientKey.size)
    assertFalse(firstSmp.recipientKey.all { it == 0.toByte() })
    assertContentEquals(firstSmp.recipientKey, firstXftp.recipientKey)
    assertContentEquals(secondSmp.recipientKey, secondXftp.recipientKey)
    assertFalse(firstSmp.recipientKey.contentEquals(secondSmp.recipientKey))

    val encoded = PopopxPairProtocol.provisionEncode(first)
    assertTrue(encoded.decodeToString().startsWith("PPV1"))
    val decoded = PopopxPairProtocol.provisionDecode(encoded)
    assertEquals(firstSmp.host, decoded.smp?.host)
    assertEquals(firstSmp.port, decoded.smp?.port)
    assertEquals(firstSmp.queueId, decoded.smp?.queueId)
    assertEquals(firstXftp.relayAddress, decoded.xftp?.relayAddress)
    assertEquals(firstXftp.queueId, decoded.xftp?.queueId)
    assertContentEquals(firstSmp.recipientKey, decoded.smp?.recipientKey)

    PopopxHardwareOneTapProvisioning.wipe(first)
    PopopxHardwareOneTapProvisioning.wipe(second)
    assertTrue(firstSmp.recipientKey.all { it == 0.toByte() })
    assertTrue(firstXftp.recipientKey.all { it == 0.toByte() })
    assertTrue(secondSmp.recipientKey.all { it == 0.toByte() })
    assertTrue(secondXftp.recipientKey.all { it == 0.toByte() })
  }

  @Test
  fun oneTapProvisioningHandlesSingleRelayKindAndRejectsEmptyConfiguration() {
    val random = PopopxPairRandom(SecureRandom())
    val smpOnly = assertNotNull(
      PopopxHardwareOneTapProvisioning.generate(
        nodeId = "node-smp",
        active = PopopxHardwareActiveRelayConfig(smpServers = listOf("smp://relay.example"), xftpServers = emptyList()),
        random = random,
      )
    )
    assertNotNull(smpOnly.smp)
    assertNull(smpOnly.xftp)
    PopopxHardwareOneTapProvisioning.wipe(smpOnly)

    val xftpOnly = assertNotNull(
      PopopxHardwareOneTapProvisioning.generate(
        nodeId = "node-xftp",
        active = PopopxHardwareActiveRelayConfig(smpServers = emptyList(), xftpServers = listOf("xftp://files.example")),
        random = random,
      )
    )
    assertNull(xftpOnly.smp)
    assertNotNull(xftpOnly.xftp)
    PopopxHardwareOneTapProvisioning.wipe(xftpOnly)

    assertNull(
      PopopxHardwareOneTapProvisioning.generate(
        nodeId = "node-empty",
        active = PopopxHardwareActiveRelayConfig(smpServers = emptyList(), xftpServers = emptyList()),
        random = random,
      )
    )
    assertNull(
      PopopxHardwareOneTapProvisioning.generate(
        nodeId = "",
        active = PopopxHardwareActiveRelayConfig(smpServers = listOf("not-a-relay"), xftpServers = listOf("https://files.example")),
        random = random,
      )
    )
  }

  @Test
  fun rejectsWrongKindsBadKeysAndEmptyProvisions() {
    val recipient = key(2)
    val smpEndpoint = assertNotNull(PopopxHardwareProvisionMapping.parseEndpoint("smp://relay.example/q"))
    val xftpEndpoint = assertNotNull(PopopxHardwareProvisionMapping.parseEndpoint("xftp://files.example"))
    assertFormat { PopopxHardwareProvisionMapping.smpConfig(xftpEndpoint, recipient) }
    assertFormat { PopopxHardwareProvisionMapping.xftpConfig(smpEndpoint, recipient) }
    assertFormat { PopopxHardwareProvisionMapping.smpConfig(smpEndpoint, ByteArray(31)) }
    assertFormat { PopopxHardwareProvisionMapping.smpConfig(smpEndpoint, ByteArray(32)) }
    assertFormat { PopopxHardwareProvisionMapping.xftpConfig(xftpEndpoint, ByteArray(16)) }
    assertFormat { PopopxHardwareProvisionMapping.xftpConfig(xftpEndpoint, ByteArray(32)) }
    assertFormat { PopopxHardwareProvisionMapping.buildProvision(null, null) }
    assertTrue(PopopxHardwareProvisionMapping.parseEndpoint("smp://relay.example/q")?.let { endpoint ->
      PopopxPairProtocol.provisionEncode(PopopxPairProvision(smp = PopopxHardwareProvisionMapping.smpConfig(endpoint, recipient))).size > 4
    } == true)
    // A queueId that is only valid after percent decoding still survives config validation.
    val decodedQueue = assertNotNull(PopopxHardwareProvisionMapping.parseEndpoint("smp://relay.example/q%31"))
    assertEquals("q1", PopopxHardwareProvisionMapping.smpConfig(decodedQueue, recipient).queueId)
    // parseKey accepts 32-byte base64 or hex and rejects zeros and wrong shapes.
    val keyText = PopopxHardwareCodec.hex(recipient)
    assertContentEquals(recipient, PopopxHardwareCodec.parseKey(keyText))
    assertContentEquals(recipient, PopopxHardwareCodec.parseKey(PopopxHardwareCodec.base64(recipient)))
    assertNull(PopopxHardwareCodec.parseKey(""))
    assertNull(PopopxHardwareCodec.parseKey("00".repeat(32)))
    assertNull(PopopxHardwareCodec.parseKey(PopopxHardwareCodec.base64(ByteArray(32))))
    assertNull(PopopxHardwareCodec.parseKey("abcd"))
  }
}
