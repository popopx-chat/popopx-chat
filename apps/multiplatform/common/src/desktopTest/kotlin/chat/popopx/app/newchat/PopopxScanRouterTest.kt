package chat.popopx.app.newchat

import chat.popopx.common.linking.PopopxLinkOffer
import chat.popopx.common.model.PopopxLinkKind
import chat.popopx.common.model.PopopxScanRouter
import chat.popopx.common.model.PopopxScannedPayload
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The one classifier behind every entry that reads attacker-controlled text: the generic scan page,
// its paste row, and the `Use from desktop` pairing page. The four routes must stay apart — the sheets
// behind RemoteCtrl/DeviceSync authorize far more than a chat link does — and the desktop JVM lane has
// no native markdown parser, so connection shapes are injected while every other stage stays real.

class PopopxScanRouterTest {
  private val token = "A".repeat(32) // unpadded base64url, decodes to 24 bytes

  // The pinned 32-byte ed25519 device key from the PECS fixtures, and an 8-byte hex nonce.
  private val devicePk = "Kay64UG8yvCyLhqU000LxzYeUm0L_hLIl5S8kyKWbdc"

  // Loopback only: fixtures in this lane must never name a production host.
  private val desktopInvitation =
    "xrcp:/AbCdEf0123456789@127.0.0.1:5223#/?v=1-1&app=2.3.0.10&skey=abc&idkey=def&dh=ghi"

  // The shape the Mac gate actually emits (field QR, 2026-12-12): URL-encoded `app` JSON, epoch
  // `ts`, and the base64url key set. Values are synthetic; only the host is loopback, per this lane.
  private val liveShapedInvitation =
    "xrcp:/Zy9Qm4rT7vX2kLpN@127.0.0.1:54938#/?v=1" +
      "&app=%7B%22appVersionRange%22%3A%7B%22min%22%3A%221.0.0%22%2C%22max%22%3A%222.0.0%22%7D" +
      "%2C%22compression%22%3Afalse%2C%22deviceName%22%3A%22Test%20Mac%22%7D" +
      "&ts=1799999999&skey=${"s".repeat(43)}&idkey=${"i".repeat(43)}" +
      "&dh=${"d".repeat(43)}&ssig=${"g".repeat(86)}&idsig=${"h".repeat(86)}"

  private val deviceLinkOffer =
    "popopx://link-device?v=1&token=$token&lan=192.168.1.5&port=47820&exp=4102444800000"

  private val pecsCode =
    "popopx://device-pair?v=1&id=POPX-A1B2-C3D4&pk=$devicePk&n=0011223344556677" +
      "&scopes=gpio.control,sensor.read&caps=wifi&name=Green%20Node%201&chip=ESP32-S3" +
      "&lan=192.168.1.9&port=47820&exp=4102444800000"

  // The codec's alternate `popopx:/i/v1/` spelling keeps the fixture off any production host.
  private val sealedInvite = "popopx:/i/v1/AAECAwQFBgcICQoL"

  private val plainChatLink = "https://smp8.example.invalid/a#lrdvu2d8A1GumSmoKb2krQmtKhWXq-tyGpHuM7aMwsw"

  private fun classify(raw: String, shape: PopopxScanRouter.ConnectionShape? = null): PopopxScannedPayload =
    PopopxScanRouter.classify(raw) { shape }

  private val anyLink = PopopxScanRouter.ConnectionShape.Link

  @Test
  fun eachCategoryRoutesToItsKind() {
    assertEquals(PopopxLinkKind.RemoteCtrl, classify(desktopInvitation).kind)
    assertEquals(PopopxLinkKind.DeviceSync, classify(deviceLinkOffer).kind)
    assertEquals(PopopxLinkKind.DeviceSync, classify(pecsCode).kind)
    assertEquals(PopopxLinkKind.Connection, classify(sealedInvite).kind)
    assertEquals(PopopxLinkKind.Connection, classify(plainChatLink, anyLink).kind)
    assertEquals(PopopxLinkKind.Connection, classify("@alice", PopopxScanRouter.ConnectionShape.Name).kind)
    assertEquals(PopopxLinkKind.Invalid, classify("hello there").kind)
  }

  @Test
  fun theRealShapesStillParse() {
    val desktop = assertIs<PopopxScannedPayload.RemoteCtrl>(classify(desktopInvitation))
    assertEquals(desktopInvitation, desktop.text)
    // The parsed offers travel with the route, so hosts never re-parse.
    val device = assertIs<PopopxScannedPayload.DeviceLink>(classify(deviceLinkOffer))
    assertEquals(47820, device.offer.port)
    val pecs = assertIs<PopopxScannedPayload.PecsPairing>(classify(pecsCode))
    assertEquals("POPX-A1B2-C3D4", pecs.offer.deviceId)
  }

  @Test
  fun desktopInvitationShapeIsCheckedNotTrusted() {
    assertTrue(PopopxScanRouter.isDesktopPairingInvitation(desktopInvitation))
    val negatives = listOf(
      "xrcp:/only-a-prefix",
      "xrcp:/AbCdEf0123456789@127.0.0.1:5223?v=1-1", // no `#/?` marker
      "xrcp:/AbCdEf0123456789@127.0.0.1:5223#/?app=1-1", // no `v=` query segment
      "xrcp:/AbCdEf0123456789@127.0.0.1#/?v=1-1", // no port in the authority
      "xrcp:/127.0.0.1:5223#/?v=1-1", // no invitation id
      "popopx:/AbCdEf0123456789@127.0.0.1:5223#/?v=1-1", // wrong scheme
      "xrcp:/AbCdEf0123456789@127.0.0.1:5223#/?xv=1-1", // `v=` must start a segment
    )
    for (raw in negatives) {
      assertFalse(PopopxScanRouter.isDesktopPairingInvitation(raw), raw)
      // A resolver that claims everything as a chat link still must not land on RemoteCtrl.
      assertEquals(PopopxLinkKind.Connection, classify(raw, anyLink).kind, raw)
    }
  }

  @Test
  fun pairingCodesCannotBeStolenByTheConnectionClassifier() {
    // Sub-protocols are recognised before the plain-link classifier; prove it by injecting a resolver
    // that would call everything a chat link.
    assertIs<PopopxScannedPayload.RemoteCtrl>(classify(desktopInvitation, anyLink))
    assertIs<PopopxScannedPayload.DeviceLink>(classify(deviceLinkOffer, anyLink))
    assertIs<PopopxScannedPayload.PecsPairing>(classify(pecsCode, anyLink))
    assertIs<PopopxScannedPayload.ChatLink>(classify(sealedInvite, anyLink))
  }

  @Test
  fun theFourShapesStayClassifiedApart() {
    // A PECS code never becomes a device-link offer and vice versa; sibling hosts and wrong case are
    // no pairing code at all.
    assertIs<PopopxScannedPayload.DeviceLink>(classify(deviceLinkOffer))
    assertIs<PopopxScannedPayload.PecsPairing>(classify(pecsCode))
    for (raw in listOf(
      deviceLinkOffer.replace("popopx://link-device", "POPOPX://link-device"),
      pecsCode.replace("popopx://device-pair", "popopx://device-pairX"),
      "https://smp8.example.invalid/device-pair?$pecsCode",
      "popopx://link-device?$pecsCode",
    )) {
      assertEquals(PopopxLinkKind.Invalid, classify(raw).kind, raw)
    }
  }

  @Test
  fun sealedInvitesAreConnectionNotInvalid() {
    assertIs<PopopxScannedPayload.ChatLink>(classify(sealedInvite))
    // Damaged sealed links keep the plain-link refusal: no envelope, no invitation claim.
    assertEquals(PopopxLinkKind.Invalid, classify("popopx:/i/v1/", null).kind)
    assertEquals(PopopxLinkKind.Invalid, classify("popopx:/i/v1/%%%", null).kind)
  }

  @Test
  fun surroundingNoiseIsTrimmedBeforeRouting() {
    val padded = "  \n$desktopInvitation\n\t "
    val payload = assertIs<PopopxScannedPayload.RemoteCtrl>(classify(padded))
    assertEquals(desktopInvitation, payload.text)
    val bom = assertIs<PopopxScannedPayload.DeviceLink>(classify("\uFEFF$deviceLinkOffer"))
    assertEquals(deviceLinkOffer, bom.text)
    assertEquals(PopopxLinkKind.Invalid, classify("   \n\t ").kind)
    assertEquals(PopopxLinkKind.Invalid, classify("").kind)
  }

  @Test
  fun contactNamesAndLinksRouteAsConnection() {
    val name = assertIs<PopopxScannedPayload.ContactName>(classify("  @alice\n", PopopxScanRouter.ConnectionShape.Name))
    assertEquals("@alice", name.text)
    val link = assertIs<PopopxScannedPayload.ChatLink>(classify(plainChatLink, anyLink))
    assertEquals(plainChatLink, link.text)
    // The resolver's refusal is the Invalid route, never a guessed connection.
    assertEquals(PopopxLinkKind.Invalid, classify(plainChatLink, null).kind)
  }

  @Test
  fun theHealthSyncRouteIsRecognisedAndNeverLeaksIntoAnotherFlow() {
    // A scanned or pasted popopx://health/sync is the user's own sync request: its own route,
    // never Invalid, and borrowed by neither the pairings nor the connection planner.
    val payload = assertIs<PopopxScannedPayload.HealthSync>(classify("popopx://health/sync"))
    assertEquals(PopopxLinkKind.Health, payload.kind)
    assertEquals("popopx://health/sync", payload.text)
    assertIs<PopopxScannedPayload.HealthSync>(classify("popopx://health/sync", anyLink))
    assertIs<PopopxScannedPayload.HealthSync>(classify("  popopx://health/sync?from=shortcut\n"))
    // Neighbours stay off the route; the pairing codes stay theirs.
    for (raw in listOf(
      "popopx://health",
      "popopx://health/sync/",
      "popopx://health/syncx",
      "popopx://healths/sync",
      "POPOPX://health/sync",
      "https://health/sync",
    )) {
      assertFalse(classify(raw, null) is PopopxScannedPayload.HealthSync, raw)
    }
    assertIs<PopopxScannedPayload.DeviceLink>(classify(deviceLinkOffer))
    assertIs<PopopxScannedPayload.PecsPairing>(classify(pecsCode))
  }

  @Test
  fun stepOneDeviceOffersAndStepThreeSessionInvitationsNeverCrossRoutes() {
    // The Mac's three-step gate uses two different codes: Step 1 binds the device (link-device
    // offer), Step 3 releases the payload (the remote-control `xrcp:` invitation shown after the
    // account is picked). Their parsers are disjoint — an offer can never drive the session, an
    // invitation can never bind a device, and neither is borrowable as the other's route.
    assertIs<PopopxScannedPayload.DeviceLink>(classify(deviceLinkOffer))
    assertIs<PopopxScannedPayload.RemoteCtrl>(classify(desktopInvitation))
    assertFalse(PopopxScanRouter.isDesktopPairingInvitation(deviceLinkOffer))
    assertFalse(PopopxScanRouter.isDesktopPairingInvitation(pecsCode))
    assertNull(PopopxLinkOffer.parse(desktopInvitation))
    assertNull(PopopxLinkOffer.parse(pecsCode))
    assertNull(PopopxLinkOffer.parse(sealedInvite))
    // A link-device body smuggled into the remote-control scheme is refused, not reinterpreted.
    val smuggled = "xrcp:/" + deviceLinkOffer.substringAfter("popopx://link-device?")
    assertEquals(PopopxLinkKind.Invalid, classify(smuggled, null).kind)
    // A resolver that claims everything as a chat link still cannot turn it into a pairing code.
    assertFalse(classify(smuggled, anyLink) is PopopxScannedPayload.DeviceLink)
    assertFalse(classify(smuggled, anyLink) is PopopxScannedPayload.RemoteCtrl)
    // The invitation stays its own route even when a resolver claims everything as a chat link.
    assertIs<PopopxScannedPayload.RemoteCtrl>(classify(desktopInvitation, anyLink))
    assertNull(PopopxLinkOffer.parse(desktopInvitation.replace("xrcp:/", "popopx://link-device?")))
  }

  @Test
  fun businessJoinLinksAreTheirOwnRoute() {
    // `popopx://service/<id>?fp=…&channel=…` is a merchant join link: its own kind, parsed fields
    // travelling with the route, and not borrowable by the connection planner.
    val businessUri = "popopx://service/biz.teahouse?fp=${"ab".repeat(32)}&channel=bct_abc123"
    val payload = assertIs<PopopxScannedPayload.BusinessLink>(classify(businessUri))
    assertEquals(PopopxLinkKind.Business, payload.kind)
    assertEquals(businessUri, payload.text)
    assertEquals("biz.teahouse", payload.link?.serviceId)
    assertEquals("bct_abc123", payload.link?.channel)
    assertIs<PopopxScannedPayload.BusinessLink>(classify(businessUri, anyLink))
    // v1.2.0 vendor form: `token` and the `gateway` hint resolve at parse time and travel with the route.
    val tokenUri = "popopx://service/biz.teahouse?fp=${"ab".repeat(32)}&token=bct_tok9" +
      "&gateway=https%3A%2F%2Fmerchant.example.invalid%2F"
    val tokenPayload = assertIs<PopopxScannedPayload.BusinessLink>(classify(tokenUri, anyLink))
    assertEquals("bct_tok9", tokenPayload.link?.channel)
    assertEquals("https://merchant.example.invalid", tokenPayload.link?.gateway)
    // An explicit token without its prefix claims the route but has no usable payload.
    val bareToken = assertIs<PopopxScannedPayload.BusinessLink>(
      classify("popopx://service/biz.teahouse?fp=${"ab".repeat(32)}&token=no-prefix", anyLink)
    )
    assertNull(bareToken.link)
    // The prefix claims the route even when the payload is damaged: the sheet must be able to say
    // "invalid join link" — never fall through to Invalid or the chat planner.
    val damaged = assertIs<PopopxScannedPayload.BusinessLink>(classify("popopx://service/biz.teahouse"))
    assertNull(damaged.link)
    // The ecosystem's payload form has no path segment: it stays a plain connection link.
    val eco = "popopx://service?uri=https%3A%2F%2Fsmp8.example.invalid%2Fa&ref=r1"
    assertEquals(PopopxLinkKind.Connection, classify(eco, anyLink).kind)
    // Wrong case and other schemes are no business link at all.
    for (raw in listOf(
      businessUri.replace("popopx://service/", "POPOPX://service/"),
      businessUri.replace("popopx://", "https://"),
    )) {
      assertFalse(classify(raw, anyLink) is PopopxScannedPayload.BusinessLink, raw)
    }
    // The pairing codes stay theirs.
    assertIs<PopopxScannedPayload.DeviceLink>(classify(deviceLinkOffer))
    assertIs<PopopxScannedPayload.PecsPairing>(classify(pecsCode))
  }

  @Test
  fun theLiveDesktopInvitationShapeRoutesAndNamesItsEndpoint() {
    // Regression for the 2026-12-12 field report: the QR the Mac shows after step 3 carries the
    // full query (encoded app JSON, ts, four keys) and must route to the desktop page — and the
    // page's failure dialog must be able to name the endpoint the phone actually tried.
    val payload = assertIs<PopopxScannedPayload.RemoteCtrl>(classify(liveShapedInvitation))
    assertEquals(liveShapedInvitation, payload.text)
    assertIs<PopopxScannedPayload.RemoteCtrl>(classify(liveShapedInvitation, anyLink))
    assertEquals("127.0.0.1:54938", PopopxScanRouter.desktopEndpoint(liveShapedInvitation))
  }

  @Test
  fun desktopEndpointIsGatedOnTheInvitationShape() {
    assertEquals("127.0.0.1:5223", PopopxScanRouter.desktopEndpoint(desktopInvitation))
    assertEquals("127.0.0.1:5223", PopopxScanRouter.desktopEndpoint("  \n$desktopInvitation\t"))
    for (raw in listOf(
      deviceLinkOffer,
      pecsCode,
      sealedInvite,
      "xrcp:/AbCdEf0123456789@127.0.0.1:5223?v=1-1", // no `#/?` marker
      "xrcp:/AbCdEf0123456789@127.0.0.1#/?v=1-1", // no port in the authority
      "xrcp:/AbCdEf0123456789@127.0.0.1:5223#/?xv=1-1", // `v=` must start a segment
    )) {
      assertNull(PopopxScanRouter.desktopEndpoint(raw), raw)
    }
  }

  @Test
  fun hostileTextNeverThrows() {
    for (raw in listOf(
      "\u0000$desktopInvitation",
      "\u0000popopx://link-device?$deviceLinkOffer",
      "popopx:/i/v1/\u0000",
      "xrcp:/" + "a".repeat(8192),
      "popopx://link-device?v=1&token=$token&lan=1.2.3.4%00",
      "popopx://service/" + "s".repeat(4096),
      "popopx://service/\u0000biz?fp=${"ab".repeat(32)}&channel=bct_abc123",
    )) {
      // Any route is acceptable; crashing is not (a crash here kills the app on a scanned QR).
      classify(raw)
    }
  }
}
