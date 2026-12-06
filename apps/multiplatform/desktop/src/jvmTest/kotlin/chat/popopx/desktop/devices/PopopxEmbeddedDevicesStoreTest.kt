package chat.popopx.desktop.devices

import boofcv.alg.fiducial.qrcode.QrCode
import boofcv.alg.fiducial.qrcode.QrCodeEncoder
import boofcv.alg.fiducial.qrcode.QrCodeGeneratorImage
import boofcv.io.image.ConvertBufferedImage
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.pecs.PecsValidity
import chat.popopx.common.pecs.PopopxPecs
import chat.popopx.common.pecs.crlEntriesFromEnvelope
import chat.popopx.common.pecs.crlEpochFromEnvelope
import chat.popopx.common.pecs.parsePecsDeviceLink
import chat.popopx.common.pecs.verifyPecsCredential
import chat.popopx.common.pecs.verifyPecsCrlEnvelope
import chat.popopx.desktop.pairing.DesktopDeviceIdentity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.awt.image.BufferedImage
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.file.Files
import java.security.KeyPairGenerator
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The desktop half of PECS v1.0: the persisted ledger (issue → verify → reload), revocation epoch
// monotonicity with cumulative entries, the UDP `IP:Port` push, and the QR image decode the
// "upload a device QR" button depends on. All state lives in per-test temp directories; the real
// `~/.config/popopx/embedded-devices.json` is never touched.

private const val NOW_MS = 1_796_544_843_000L

private val DEVICE_KEY = ByteArray(32) { it.toByte() }
private val SECOND_KEY = ByteArray(32) { (it + 40).toByte() }

private fun link(id: String, key: ByteArray = DEVICE_KEY, withNonce: Boolean = true) =
  assertNotNull(
    parsePecsDeviceLink(
      "popopx://pair?v=1&id=$id&pk=${base64UrlEncode(key)}" +
        (if (withNonce) "&n=a1b2c3d4e5f6" else "") +
        "&caps=wifi,ble"
    ).link
  )

private fun testIdentity(): Pair<DesktopDeviceIdentity, ByteArray> {
  val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
  val rawPublic = pair.public.encoded.takeLast(32).toByteArray()
  val identity = DesktopDeviceIdentity("owner-under-test", base64UrlEncode(rawPublic), pair.private, null)
  return identity to rawPublic
}

private fun <T> withTempDir(block: (File) -> T): T {
  val dir = Files.createTempDirectory("popopx-pecs-test").toFile()
  return try {
    block(dir)
  } finally {
    dir.deleteRecursively()
  }
}

class PopopxEmbeddedDevicesStoreTest {
  @Test
  fun issueSignsVerifiesAndReloadsFromDisk() = withTempDir { dir ->
    val (identity, public) = testIdentity()
    val start = PopopxEmbeddedDevicesStore.load(dir)
    assertEquals(PopopxPecs.INITIAL_CRL_EPOCH, start.crlEpoch)
    assertNull(start.crlJson)
    assertEquals(0, start.grants.size)

    val issued = assertNotNull(
      PopopxEmbeddedDevicesStore.recordIssue(
        snapshot = start,
        link = link("POPX-AB12-CD34-EF56-GH78"),
        scopes = listOf(PopopxPecs.SCOPE_SENSOR_READ, PopopxPecs.SCOPE_GPIO_CONTROL),
        validity = PecsValidity.DAYS_30,
        identity = identity,
        nowMs = NOW_MS,
        dir = dir,
      )
    )
    val (next, record) = issued
    assertEquals(1, next.grants.size)
    assertEquals(NOW_MS + 30L * 86_400_000L, record.expiresAtMs)
    assertEquals(listOf("wifi", "ble"), record.transports)
    assertFalse(record.revoked)

    // The stored credential is a real POPOPX_AUTHORIZATION signed by this identity.
    assertTrue(verifyPecsCredential(record.credentialJson, public))
    val credential = Json.parseToJsonElement(record.credentialJson).jsonObject
    assertEquals("ed25519:${base64UrlEncode(DEVICE_KEY)}", credential["device_public_key"]!!.jsonPrimitive.content)
    assertEquals("POPOPX_AUTHORIZATION", credential["type"]!!.jsonPrimitive.content)

    // Reloading the file reproduces the in-memory snapshot field for field.
    assertEquals(next, PopopxEmbeddedDevicesStore.load(dir))
  }

  @Test
  fun permanentGrantsCarryNoExpiry() = withTempDir { dir ->
    val (identity, _) = testIdentity()
    val (next, record) = assertNotNull(
      PopopxEmbeddedDevicesStore.recordIssue(
        snapshot = PopopxEmbeddedDevicesStore.load(dir),
        link = link("POPX-AB12-CD34-EF56-GH78"),
        scopes = listOf(PopopxPecs.SCOPE_OTA_VERIFY),
        validity = PecsValidity.PERMANENT,
        identity = identity,
        nowMs = NOW_MS,
        dir = dir,
      )
    )
    assertNull(record.expiresAtMs)
    assertNull(record.expiresAtIso)
    assertTrue(next.grants.single().credentialJson.contains("\"expires_at\": null"))
    assertEquals(next, PopopxEmbeddedDevicesStore.load(dir))
  }

  @Test
  fun revokeBumpsEpochAndAccumulatesEntries() = withTempDir { dir ->
    val (identity, public) = testIdentity()
    val first = link("POPX-AB12-CD34-EF56-GH78")
    val second = link("POPX-ZZ99-YY88-XX77-WW66", key = SECOND_KEY, withNonce = false)

    var snapshot = PopopxEmbeddedDevicesStore.load(dir)
    snapshot = assertNotNull(
      PopopxEmbeddedDevicesStore.recordIssue(snapshot, first, listOf(PopopxPecs.SCOPE_SENSOR_READ), PecsValidity.DAYS_7, identity, NOW_MS, dir)
    ).first
    snapshot = assertNotNull(
      PopopxEmbeddedDevicesStore.recordIssue(snapshot, second, listOf(PopopxPecs.SCOPE_D2D_RELAY), PecsValidity.YEAR_1, identity, NOW_MS + 1_000, dir)
    ).first

    snapshot = assertNotNull(PopopxEmbeddedDevicesStore.recordRevoke(snapshot, first.id, identity, NOW_MS + 2_000, dir))
    assertEquals(PopopxPecs.INITIAL_CRL_EPOCH + 1, snapshot.crlEpoch)
    val envelope = assertNotNull(snapshot.crlJson)
    assertTrue(verifyPecsCrlEnvelope(envelope, public))
    assertEquals(42, crlEpochFromEnvelope(envelope))
    assertEquals(listOf(first.id), assertNotNull(crlEntriesFromEnvelope(envelope)).map { it.id })
    assertTrue(snapshot.grants.first { it.id == first.id }.revoked)

    // Revoking the same device again is a no-op, not a second epoch bump.
    assertEquals(42, assertNotNull(PopopxEmbeddedDevicesStore.recordRevoke(snapshot, first.id, identity, NOW_MS + 3_000, dir)).crlEpoch)

    // Revoking the second device re-signs with epoch 43 and keeps both entries (cumulative CRL).
    snapshot = assertNotNull(PopopxEmbeddedDevicesStore.recordRevoke(snapshot, second.id, identity, NOW_MS + 4_000, dir))
    assertEquals(43, snapshot.crlEpoch)
    assertEquals(setOf(first.id, second.id), assertNotNull(crlEntriesFromEnvelope(snapshot.crlJson!!)).map { it.id }.toSet())

    assertEquals(snapshot, PopopxEmbeddedDevicesStore.load(dir))
    assertNull(PopopxEmbeddedDevicesStore.recordRevoke(snapshot, "POPX-0000-0000-0000-0000", identity, NOW_MS, dir))
  }

  @Test
  fun udpPushDeliversThePayloadToLoopback() {
    DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { receiver ->
      receiver.soTimeout = 5_000
      val payload = "{\"v\":1,\"type\":\"POPOPX_AUTHORIZATION\"}"
      val sent = pushPecsUdp("127.0.0.1:${receiver.localPort}", payload).getOrThrow()
      assertEquals(payload.toByteArray(Charsets.UTF_8).size, sent)
      val buffer = ByteArray(2048)
      val packet = DatagramPacket(buffer, buffer.size)
      receiver.receive(packet)
      assertEquals(payload, String(packet.data, 0, packet.length, Charsets.UTF_8))
    }
  }

  @Test
  fun udpTargetContractIsALiteralIpAndPort() {
    assertEquals("192.168.3.9" to 8000, parsePecsUdpTarget("192.168.3.9:8000"))
    assertEquals("10.0.0.5" to 65535, parsePecsUdpTarget(" 10.0.0.5:65535 "))
    assertEquals("::1" to 9, parsePecsUdpTarget("[::1]:9"))
    assertNull(parsePecsUdpTarget("localhost:8000"))
    assertNull(parsePecsUdpTarget("192.168.3.9"))
    assertNull(parsePecsUdpTarget("192.168.3.9:0"))
    assertNull(parsePecsUdpTarget("192.168.3.9:70000"))
    assertNull(parsePecsUdpTarget("300.1.1.1:80"))
    assertNull(parsePecsUdpTarget("1.2.3.4:"))
    assertNull(parsePecsUdpTarget("[::1]"))
    assertTrue(pushPecsUdp("localhost:8000", "x").isFailure)
  }

  @Test
  fun qrImageRoundTripRecoversThePairLink() = withTempDir { dir ->
    val payload =
      "popopx://pair?v=1&id=POPX-AB12-CD34-EF56-GH78&pk=${base64UrlEncode(DEVICE_KEY)}&caps=wifi,ble"
    val qr = QrCodeEncoder().addAutomatic(payload).setError(QrCode.ErrorLevel.M).fixate()
    val renderer = QrCodeGeneratorImage(6)
    renderer.render(qr)
    val image = ConvertBufferedImage.convertTo(renderer.gray, null)
    val qrFile = File(dir, "pair-qr.png")
    ImageIO.write(image, "png", qrFile)
    assertEquals(payload, PecsQrImage.decode(qrFile))

    // An image with no QR code decodes to null rather than throwing.
    val blankFile = File(dir, "blank.png")
    ImageIO.write(BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB), "png", blankFile)
    assertNull(PecsQrImage.decode(blankFile))
    assertNull(PecsQrImage.decode(File(dir, "missing.png")))
  }
}
