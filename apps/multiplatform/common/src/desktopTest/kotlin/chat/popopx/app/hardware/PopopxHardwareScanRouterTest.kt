package chat.popopx.app.hardware

import chat.popopx.common.model.PopopxLinkKind
import chat.popopx.common.model.PopopxScanRouter
import chat.popopx.common.model.PopopxScannedPayload
import chat.popopx.meshtastic.hardware.PopopxPairProtocol
import chat.popopx.meshtastic.hardware.PopopxPairRandom
import java.security.SecureRandom
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PopopxHardwareScanRouterTest {
  private val anyLink = PopopxScanRouter.ConnectionShape.Link

  private fun key(seed: Int): ByteArray = ByteArray(32) { index ->
    val value = (index * 29 + seed * 13 + 3) and 0xff
    if (value == 0) 1 else value.toByte()
  }

  private fun pairingUri(nodeId: String = "node-router"): String {
    val identity = PopopxPairProtocol.identityInit(nodeId, key(1), PopopxPairRandom(SecureRandom()))
    val qr = PopopxPairProtocol.qrCreate(identity, 0x07, 123456, 1_700_000_000_000UL, 300_000UL)
    return PopopxPairProtocol.qrUri(qr)
  }

  @Test
  fun hardwarePairingUrisRouteToHardware() {
    val uri = pairingUri()
    assertTrue(uri.startsWith("popopx://pair?v=1&p="))
    val payload = assertIs<PopopxScannedPayload.HardwarePairing>(PopopxScanRouter.classify(uri) { anyLink })
    assertEquals(PopopxLinkKind.Hardware, payload.kind)
    assertEquals(uri, payload.text)
    assertIs<PopopxScannedPayload.HardwarePairing>(PopopxScanRouter.classify("  \uFEFF$uri\n\t") { anyLink })
    // A claimed prefix with a malformed payload stays a hardware route so the sheet can report an invalid QR.
    assertIs<PopopxScannedPayload.HardwarePairing>(PopopxScanRouter.classify("popopx://pair?v=1&p=") { anyLink })
    assertIs<PopopxScannedPayload.HardwarePairing>(PopopxScanRouter.classify("popopx://pair?v=1&p=@@@") { anyLink })
    assertTrue(PopopxScanRouter.isHardwarePairingLink("popopx://pair?v=1&p=abc"))
    assertTrue(PopopxScanRouter.isHardwarePairingLink("  popopx://pair?v=1&p=abc"))
    assertFalse(PopopxScanRouter.isHardwarePairingLink("popopx://pair?v=1&p"))
    assertFalse(PopopxScanRouter.isHardwarePairingLink("POPOPX://pair?v=1&p=abc"))
    assertFalse(PopopxScanRouter.isHardwarePairingLink("popopx://pair?v=2&p=abc"))
  }

  @Test
  fun hardwareRoutingNeverStealsExistingPairingOrInviteRoutes() {
    val pecsCode =
      "popopx://device-pair?v=1&id=POPX-A1B2-C3D4&pk=Kay64UG8yvCyLhqU000LxzYeUm0L_hLIl5S8kyKWbdc" +
        "&n=0011223344556677&scopes=gpio.control&caps=wifi&name=Green%20Node%201&chip=ESP32-S3" +
        "&lan=192.168.1.9&port=47820&exp=4102444800000"
    val deviceLinkOffer =
      "popopx://link-device?v=1&token=${"A".repeat(32)}&lan=192.168.1.5&port=47820&exp=4102444800000"
    val desktopInvitation =
      "xrcp:/AbCdEf0123456789@127.0.0.1:5223#/?v=1-1&app=2.3.0.10&skey=abc&idkey=def&dh=ghi"

    assertIs<PopopxScannedPayload.PecsPairing>(PopopxScanRouter.classify(pecsCode) { anyLink })
    assertIs<PopopxScannedPayload.DeviceLink>(PopopxScanRouter.classify(deviceLinkOffer) { anyLink })
    assertIs<PopopxScannedPayload.RemoteCtrl>(PopopxScanRouter.classify(desktopInvitation) { anyLink })
    assertIs<PopopxScannedPayload.HealthSync>(PopopxScanRouter.classify("popopx://health/sync") { anyLink })
    assertEquals(
      PopopxLinkKind.Business,
      PopopxScanRouter.classify("popopx://service/biz.teahouse?fp=${"ab".repeat(32)}&channel=bct_abc") { anyLink }.kind,
    )
    // Wrong-case hardware-looking strings must not become a hardware route either.
    val wrongCase = pairingUri().replace("popopx://pair?v=1&p=", "POPOPX://pair?v=1&p=")
    assertNotEquals(PopopxLinkKind.Hardware, PopopxScanRouter.classify(wrongCase) { anyLink }.kind)
    assertNotEquals(PopopxLinkKind.Hardware, PopopxScanRouter.classify(wrongCase) { null }.kind)
  }
}
