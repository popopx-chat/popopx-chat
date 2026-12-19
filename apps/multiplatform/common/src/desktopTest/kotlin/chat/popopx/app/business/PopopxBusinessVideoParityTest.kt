package chat.popopx.app.business

import chat.popopx.common.business.PopopxBusinessActionReply
import chat.popopx.common.business.PopopxBusinessCard
import chat.popopx.common.business.PopopxBusinessCardSet
import chat.popopx.common.business.PopopxBusinessCardStatusPolicy
import chat.popopx.common.business.PopopxBusinessClient
import chat.popopx.common.business.PopopxBusinessConnection
import chat.popopx.common.business.PopopxBusinessDecode
import chat.popopx.common.business.PopopxBusinessJson
import chat.popopx.common.business.PopopxBusinessOutcome
import chat.popopx.common.business.PopopxBusinessSchema
import chat.popopx.common.business.PopopxJsonValue
import chat.popopx.common.business.PopopxTicketUrlResolver
import chat.popopx.common.business.bizActionPayload
import chat.popopx.common.business.bizCardKey
import chat.popopx.common.business.bizDurationText
import chat.popopx.common.business.upsertBusinessCard
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519PublicKey
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.crypto.sha256Hex
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

// Android parity tests for the video channel + suite mall port: the eighth card type (`video_content`),
// the signed `/h5/video/...?ticket=` resolver, the status policy that clears stale local replies, and the
// loopback gateway shapes (`cards` + `video_cards`, perform reply with `player_url`, disconnect reason).

private const val TEST_SEED_BASE = 1

private fun mintedProfile(serviceId: String = "biz.video", displayName: String = "Video Merchant"): MintedMerchantProfile {
  val seed = ByteArray(32) { (it + TEST_SEED_BASE).toByte() }
  val publicKey = checkNotNull(ed25519PublicKey(seed))
  val fingerprint = sha256Hex(publicKey)
  return MintedMerchantProfile(
    cardJson = "",
    publicKeyB64Url = base64UrlEncode(publicKey),
    fingerprintHex = fingerprint,
    serviceId = serviceId,
    displayName = displayName,
  )
}

private fun mintedCard(
  profile: MintedMerchantProfile,
  cardType: String,
  fieldsJson: String,
  actionsJson: String = "[]",
  cardId: String = "bcard_${cardType}_fixture",
  issuedAtMs: Long = 1700000000000L,
): String {
  val seed = ByteArray(32) { (it + TEST_SEED_BASE).toByte() }
  val body =
    "{\"schema\":\"popopx.business.card.v1\",\"card_id\":\"$cardId\",\"card_type\":\"$cardType\"," +
      "\"merchant\":{\"service_id\":\"${profile.serviceId}\",\"display_name\":\"${profile.displayName}\"," +
      "\"fingerprint\":\"${profile.fingerprintHex}\"},\"fields\":$fieldsJson," +
      "\"actions\":$actionsJson,\"issued_at_ms\":$issuedAtMs}"
  val canonical = PopopxBusinessJson.canonicalBytes(PopopxBusinessJson.parse(body))
  val signature = checkNotNull(ed25519Sign(seed, canonical))
  return body.dropLast(1) + ",\"signature\":\"" + base64UrlEncode(signature) + "\"}"
}

private fun decodeVerified(
  cardJson: String,
  profile: MintedMerchantProfile,
): PopopxBusinessCard = assertIs<PopopxBusinessDecode.Verified>(
  PopopxBusinessCard.decode(cardJson, profile.publicKeyB64Url, profile.fingerprintHex),
).card

private fun connectionFor(origin: String, profile: MintedMerchantProfile) = PopopxBusinessConnection(
  serviceId = profile.serviceId,
  origin = origin,
  fingerprint = profile.fingerprintHex,
  servicePublicKey = profile.publicKeyB64Url,
  displayName = profile.displayName,
  pairwiseId = "pair_abcdef01",
  clientNonce = "nonce_0123456789",
  scopes = listOf("profile:read", "catalog:read", "order:write"),
  connectedAtMs = 1700000000000L,
  lastOkAtMs = 1700000000000L,
)

private const val LOCKED_VIDEO_FIELDS =
  "{\"video_id\":\"vid_paid\",\"title\":\"Spring preview\",\"description\":\"Paid episode\"," +
    "\"cover_url\":\"http://127.0.0.1:8080/cover.png\",\"duration_ms\":90000," +
    "\"requires_entitlement\":true,\"required_item_id\":\"itm_membership\",\"locked\":true," +
    "\"media_access_ref\":\"\",\"player_url\":\"\"}"

private const val VIDEO_BUY_ACTION =
  "[{\"action_id\":\"add_to_cart\",\"label\":\"Buy to unlock\",\"endpoint\":\"/api/v1/business/cart\"," +
    "\"payload_schema\":{\"type\":\"object\",\"properties\":{\"items\":{\"type\":\"array\"}}}," +
    "\"requires_confirmation\":true}]"

private const val UNLOCKED_VIDEO_FIELDS =
  "{\"video_id\":\"vid_free\",\"title\":\"Free episode\",\"description\":\"Free preview\"," +
    "\"cover_url\":\"http://127.0.0.1:8080/free.png\",\"duration_ms\":75400," +
    "\"requires_entitlement\":false,\"required_item_id\":\"\",\"locked\":false," +
    "\"media_access_ref\":\"vref_free\",\"player_url\":\"/h5/video/vid_free?ticket=vht1.abc.def\"}"

private const val VIDEO_WATCH_ACTION =
  "[{\"action_id\":\"watch_video\",\"label\":\"Watch now\",\"endpoint\":\"/api/v1/business/videos/vid_free\"," +
    "\"payload_schema\":{\"type\":\"object\",\"properties\":{}},\"requires_confirmation\":false}]"

class PopopxBusinessVideoParityTest {

  @Test
  fun videoContentIsTheEighthCardTypeInBothLockedAndUnlockedShapes() {
    assertEquals(8, PopopxBusinessCard.CARD_TYPES.size)
    assertTrue("video_content" in PopopxBusinessCard.CARD_TYPES)
    assertEquals(8, PopopxBusinessSchema.CARD_TYPES_SUPPORTED)

    val profile = mintedProfile()
    val locked = decodeVerified(
      mintedCard(profile, "video_content", LOCKED_VIDEO_FIELDS, VIDEO_BUY_ACTION, cardId = "bcard_video_locked"),
      profile,
    )
    assertEquals("video_content", locked.cardType)
    assertEquals(true, locked.bool("locked"))
    assertEquals("vid_paid", locked.text("video_id"))
    assertEquals("itm_membership", locked.text("required_item_id"))
    assertEquals(90000L, locked.long("duration_ms"))
    assertEquals("add_to_cart", locked.actions.single().actionId)
    assertTrue(locked.actions.single().requiresConfirmation)

    val unlocked = decodeVerified(
      mintedCard(profile, "video_content", UNLOCKED_VIDEO_FIELDS, VIDEO_WATCH_ACTION, cardId = "bcard_video_unlocked"),
      profile,
    )
    assertEquals(false, unlocked.bool("locked"))
    assertEquals("watch_video", unlocked.actions.single().actionId)
    assertEquals("/h5/video/vid_free?ticket=vht1.abc.def", unlocked.text("player_url"))

    // A video card may never carry an external payment key, even when genuinely signed.
    val external = mintedCard(
      profile,
      "video_content",
      LOCKED_VIDEO_FIELDS.replace("}", ",\"checkout_url\":\"https://shop.example.invalid/pay\"}"),
      VIDEO_BUY_ACTION,
      cardId = "bcard_video_external",
    )
    val refused = assertIs<PopopxBusinessDecode.Refused>(
      PopopxBusinessCard.decode(external, profile.publicKeyB64Url, profile.fingerprintHex)
    )
    assertEquals("compliance_external_payment", refused.code)

    // Control: a type outside the eight stays refused.
    val unknown = mintedCard(profile, "receipt", LOCKED_VIDEO_FIELDS, "[]", cardId = "bcard_receipt")
    val unknownRefused = assertIs<PopopxBusinessDecode.Refused>(
      PopopxBusinessCard.decode(unknown, profile.publicKeyB64Url, profile.fingerprintHex)
    )
    assertEquals("card_type_unknown", unknownRefused.code)
  }

  @Test
  fun ticketUrlResolverAcceptsOnlySameOriginGatewayH5Pages() {
    val relative = "/h5/video/vid_free?ticket=vht1.abc.def"
    assertEquals(
      "http://127.0.0.1:8080/h5/video/vid_free?ticket=vht1.abc.def",
      PopopxTicketUrlResolver.resolve(relative, "http://127.0.0.1:8080"),
    )
    assertEquals(
      "http://127.0.0.1:8080/h5/video/vid_free?ticket=vht1.abc.def",
      PopopxTicketUrlResolver.resolve(relative, "http://127.0.0.1:8080/", "vid_free"),
    )
    assertEquals(
      "https://shop.example.invalid/h5/video/v1?ticket=t",
      PopopxTicketUrlResolver.resolve(
        "https://shop.example.invalid/h5/video/v1?ticket=t",
        "https://shop.example.invalid:443",
        "v1",
      ),
    )
    // Percent-encoding stays as sent (the URL is handed to the WebView verbatim); the ticket only
    // has to decode to a non-empty value and the encoded video id matches its decoded form.
    assertEquals(
      "http://127.0.0.1:8080/h5/video/vid%201?ticket=vht1%2Eabc",
      PopopxTicketUrlResolver.resolve("/h5/video/vid%201?ticket=vht1%2Eabc", "http://127.0.0.1:8080", "vid 1"),
    )

    val gateway = "http://127.0.0.1:8080"
    val refused = listOf(
      "https://evil.example.invalid/h5/video/v1?ticket=t" to gateway,
      "http://127.0.0.1:8081/h5/video/v1?ticket=t" to gateway,
      "https://127.0.0.1:8080/h5/video/v1?ticket=t" to gateway,
      "//evil.example.invalid/h5/video/v1?ticket=t" to gateway,
      "http://u:p@127.0.0.1:8080/h5/video/v1?ticket=t" to gateway,
      "/api/v1/business/mine?ticket=t" to gateway,
      "/h5/../api?ticket=t" to gateway,
      "/h5/video/../x?ticket=t" to gateway,
      "/h5/video/v1?ticket=t#frag" to gateway,
      "javascript:alert(1)?ticket=t" to gateway,
      "popopx://service/x?ticket=t" to gateway,
      "file:///h5/video/x?ticket=t" to gateway,
      "http://127.0.0.1:8080/h5\\video\\v1?ticket=t" to gateway,
      "http://127.0.0.1:8080/h5/video/v1?ticket=t ticket" to gateway,
      "http://127.0.0.1:8080/h5/video/v1" to gateway,
      "http://127.0.0.1:8080/h5/video/v1?ticket=" to gateway,
      "http://127.0.0.1:8080/h5/video/v1?ticket" to gateway,
      (relative + "&x=" + "a".repeat(2100)) to gateway,
      relative to "https://user@127.0.0.1:8080",
      relative to "ftp://127.0.0.1:8080",
      relative to "not a gateway",
    )
    refused.forEachIndexed { index, (url, base) ->
      assertNull(PopopxTicketUrlResolver.resolve(url, base), "case $index: $url @ $base")
    }
    assertNull(PopopxTicketUrlResolver.resolve(relative, gateway, "vid_other"))
  }

  @Test
  fun statusPolicyKeepsOnResignKeepsWhileBusyAndClearsOnRealChange() {
    val profile = mintedProfile()
    val orderFields = "{\"order_id\":\"ord_1\",\"state\":\"fulfilled\",\"total_minor\":2999,\"currency\":\"USD\"}"
    val original = decodeVerified(
      mintedCard(profile, "order_summary", orderFields, cardId = "bcard_order_a", issuedAtMs = 1700000000000L),
      profile,
    )
    val reSigned = decodeVerified(
      mintedCard(profile, "order_summary", orderFields, cardId = "bcard_order_b", issuedAtMs = 1700000005000L),
      profile,
    )
    val processing = decodeVerified(
      mintedCard(
        profile,
        "order_summary",
        "{\"order_id\":\"ord_1\",\"state\":\"processing\",\"total_minor\":2999,\"currency\":\"USD\"}",
        cardId = "bcard_order_c",
      ),
      profile,
    )
    assertFalse(PopopxBusinessCardStatusPolicy.clearsStatusOnRemoteCardChange(original, reSigned, busy = false))
    assertTrue(PopopxBusinessCardStatusPolicy.clearsStatusOnRemoteCardChange(original, processing, busy = false))
    assertFalse(PopopxBusinessCardStatusPolicy.clearsStatusOnRemoteCardChange(original, processing, busy = true))
    assertFalse(PopopxBusinessCardStatusPolicy.clearsStatusOnRemoteCardChange(null, processing, busy = false))

    val lockedVideo = decodeVerified(
      mintedCard(profile, "video_content", LOCKED_VIDEO_FIELDS, VIDEO_BUY_ACTION, cardId = "bcard_v1"),
      profile,
    )
    val sameVideo = decodeVerified(
      mintedCard(profile, "video_content", LOCKED_VIDEO_FIELDS, VIDEO_BUY_ACTION, cardId = "bcard_v2"),
      profile,
    )
    assertFalse(PopopxBusinessCardStatusPolicy.clearsStatusOnRemoteCardChange(lockedVideo, sameVideo, busy = false))
    val unlockedVideo = decodeVerified(
      mintedCard(
        profile,
        "video_content",
        LOCKED_VIDEO_FIELDS.replace("\"locked\":true", "\"locked\":false"),
        VIDEO_WATCH_ACTION,
        cardId = "bcard_v3",
      ),
      profile,
    )
    assertTrue(PopopxBusinessCardStatusPolicy.clearsStatusOnRemoteCardChange(lockedVideo, unlockedVideo, busy = false))
  }

  @Test
  fun actionPayloadFallsBackToRequiredItemForVideoCards() {
    val profile = mintedProfile()
    val lockedVideo = decodeVerified(
      mintedCard(profile, "video_content", LOCKED_VIDEO_FIELDS, VIDEO_BUY_ACTION, cardId = "bcard_pay_1"),
      profile,
    )
    val buy = lockedVideo.actions.single()
    val payload = assertNotNull(bizActionPayload(buy, lockedVideo, ""))
    assertEquals("{\"items\":[{\"item_id\":\"itm_membership\",\"quantity\":1}]}", payload.toString())

    val noRequired = decodeVerified(
      mintedCard(
        profile,
        "video_content",
        LOCKED_VIDEO_FIELDS.replace("\"required_item_id\":\"itm_membership\"", "\"required_item_id\":\"\""),
        VIDEO_BUY_ACTION,
        cardId = "bcard_pay_2",
      ),
      profile,
    )
    assertNull(bizActionPayload(buy, noRequired, ""))

    // Control: a catalog card still reads its own item_id, not required_item_id.
    val catalog = decodeVerified(
      mintedCard(
        profile,
        "catalog_item",
        "{\"item_id\":\"itm_tea_01\",\"title\":\"Tea\",\"fulfillment_type\":\"physical_goods\",\"price_minor\":12800}",
        "[{\"action_id\":\"add_to_cart\",\"label\":\"Add to cart\",\"endpoint\":\"/api/v1/business/cart\"," +
          "\"payload_schema\":{\"type\":\"object\",\"properties\":{}},\"requires_confirmation\":false}]",
        cardId = "bcard_cat_1",
      ),
      profile,
    )
    val catalogPayload = assertNotNull(bizActionPayload(catalog.actions.single(), catalog, ""))
    assertTrue(catalogPayload.toString().contains("\"item_id\":\"itm_tea_01\""))

    assertEquals("1:30", bizDurationText(90_000L))
    assertEquals("1:02", bizDurationText(61_500L))
    assertEquals("1:00:00", bizDurationText(3_600_000L))
    assertEquals("0:00", bizDurationText(-5L))
  }

  @Test
  fun cardKeysMatchByIdentityAndUpsertReplacesInPlace() {
    val profile = mintedProfile()
    val locked = decodeVerified(
      mintedCard(profile, "video_content", LOCKED_VIDEO_FIELDS, VIDEO_BUY_ACTION, cardId = "bcard_k1"),
      profile,
    )
    val unlocked = decodeVerified(
      mintedCard(
        profile,
        "video_content",
        LOCKED_VIDEO_FIELDS.replace("\"locked\":true", "\"locked\":false"),
        VIDEO_WATCH_ACTION,
        cardId = "bcard_k2",
      ),
      profile,
    )
    val otherVideo = decodeVerified(
      mintedCard(
        profile,
        "video_content",
        LOCKED_VIDEO_FIELDS.replace("\"vid_paid\"", "\"vid_other\""),
        VIDEO_BUY_ACTION,
        cardId = "bcard_k3",
      ),
      profile,
    )
    assertEquals("video_content:vid_paid", bizCardKey(locked))
    assertEquals(bizCardKey(locked), bizCardKey(unlocked))

    val merged = upsertBusinessCard(listOf(locked), unlocked)
    assertEquals(1, merged.size)
    assertEquals("bcard_k2", merged.single().cardId)
    assertEquals(2, upsertBusinessCard(merged, otherVideo).size)
  }

  @Test
  fun fetchPerformAndDisconnectOverLoopback() = runBlocking<Unit> {
    val profile = mintedProfile()
    val catalogCard = mintedCard(
      profile,
      "catalog_item",
      "{\"item_id\":\"itm_guide\",\"title\":\"City guide\",\"fulfillment_type\":\"local_service\",\"price_minor\":5000}",
      "[]",
      cardId = "bcard_catalog_1",
    )
    val freeCard = mintedCard(profile, "video_content", UNLOCKED_VIDEO_FIELDS, VIDEO_WATCH_ACTION, cardId = "bcard_free_1")
    val paidCard = mintedCard(profile, "video_content", LOCKED_VIDEO_FIELDS, VIDEO_BUY_ACTION, cardId = "bcard_paid_1")
    val tamperedCard = paidCard.replace("Spring preview", "Tampered preview")

    val catalogHits = AtomicInteger()
    val videoHits = AtomicInteger()
    val disconnectHits = AtomicInteger()
    val requestMethod = AtomicReference("")
    val lastDisconnectBody = AtomicReference("")
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/api/v1/business/catalog") { exchange ->
      catalogHits.incrementAndGet()
      val bytes = (
        "{\"ok\":true,\"merchant\":{\"service_id\":\"${profile.serviceId}\"}," +
          "\"cards\":[$catalogCard],\"videos\":[],\"video_cards\":[$freeCard,$paidCard,$tamperedCard]," +
          "\"unlocked_video_ids\":[\"vid_free\"]}"
        ).toByteArray()
      exchange.responseHeaders.add("Content-Type", "application/json")
      exchange.sendResponseHeaders(200, bytes.size.toLong())
      exchange.responseBody.use { it.write(bytes) }
    }
    server.createContext("/api/v1/business/videos/vid_free") { exchange ->
      videoHits.incrementAndGet()
      requestMethod.set(exchange.requestMethod)
      val bytes = (
        "{\"ok\":true,\"video\":{\"video_id\":\"vid_free\"},\"card\":$freeCard," +
          "\"media_access_ref\":\"vref_free\",\"player_url\":\"/h5/video/vid_free?ticket=vht1.ticket\"," +
          "\"ticket_expires_at_ms\":1700000005000,\"cards\":[$catalogCard],\"video_cards\":[$freeCard]}"
        ).toByteArray()
      exchange.responseHeaders.add("Content-Type", "application/json")
      exchange.sendResponseHeaders(200, bytes.size.toLong())
      exchange.responseBody.use { it.write(bytes) }
    }
    server.createContext("/api/v1/business/connect/disconnect") { exchange ->
      disconnectHits.incrementAndGet()
      lastDisconnectBody.set(exchange.requestBody.use { it.readBytes().decodeToString() })
      val bytes = (
        "{\"ok\":true,\"status\":\"revoked\",\"pairwise_connection_id\":\"pair_abcdef01\"," +
          "\"revoked_at\":1700000000000}"
        ).toByteArray()
      exchange.responseHeaders.add("Content-Type", "application/json")
      exchange.sendResponseHeaders(200, bytes.size.toLong())
      exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
    try {
      val origin = "http://127.0.0.1:${server.address.port}"
      val connection = connectionFor(origin, profile)

      val fetched = assertIs<PopopxBusinessOutcome.Ok<*>>(
        PopopxBusinessClient.fetchCards(connection, "bcs_token", "/api/v1/business/catalog"),
      )
      assertEquals(1, catalogHits.get())
      val set = fetched.value as PopopxBusinessCardSet
      assertEquals(1, set.cards.size)
      assertEquals(2, set.videoCards.size)
      assertEquals(1, set.refused)
      assertEquals(setOf("vid_free", "vid_paid"), set.videoCards.mapNotNull { it.text("video_id") }.toSet())

      val watch = assertIs<PopopxBusinessOutcome.Ok<*>>(
        PopopxBusinessClient.perform(connection, "bcs_token", "/api/v1/business/videos/vid_free"),
      )
      assertEquals(1, videoHits.get())
      assertEquals("GET", requestMethod.get())
      val reply = watch.value as PopopxBusinessActionReply
      assertEquals("vid_free", reply.card?.text("video_id"))
      assertEquals(1, reply.cards.size)
      assertEquals(1, reply.videoCards.size)
      val playerUrl = PopopxBusinessJson.textAt((reply.tree as? PopopxJsonValue.Obj)?.find("player_url"))
      assertEquals("/h5/video/vid_free?ticket=vht1.ticket", playerUrl)
      assertNotNull(PopopxTicketUrlResolver.resolve(playerUrl ?: "", origin, "vid_free"))

      val disconnect = PopopxBusinessClient.disconnectBestEffort(connection, "bcs_token")
      assertIs<PopopxBusinessOutcome.Ok<Unit>>(disconnect)
      assertEquals(1, disconnectHits.get())
      assertTrue(lastDisconnectBody.get().contains("\"reason\":\"user_initiated\""))
    } finally {
      server.stop(0)
    }
  }

  @Test
  fun disconnectOnOlderGatewayReportsRevokeNotSupported() = runBlocking<Unit> {
    val profile = mintedProfile()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/api/v1/business/connect/disconnect") { exchange ->
      exchange.requestBody.use { it.readBytes() }
      val bytes = "{\"ok\":false,\"error\":\"not_found\"}".toByteArray()
      exchange.responseHeaders.add("Content-Type", "application/json")
      exchange.sendResponseHeaders(404, bytes.size.toLong())
      exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
    try {
      val connection = connectionFor("http://127.0.0.1:${server.address.port}", profile)
      val outcome = assertIs<PopopxBusinessOutcome.Failure>(
        PopopxBusinessClient.disconnectBestEffort(connection, "bcs_token"),
      )
      assertEquals("revoke_not_supported", outcome.code)
    } finally {
      server.stop(0)
    }
  }

  @Test
  fun errorCodesForLockedAndMissingVideosExistInEveryLocale() {
    // Static contract: the two video refusal codes map to localised strings in all five biz locales.
    val locales = listOf("base", "zh-rCN", "ar", "ko", "pt-rBR")
    val keys = listOf("biz_error_video_locked", "biz_error_video_not_found")
    val resourcesDir = findMokoResourcesDir()
    locales.forEach { locale ->
      val xml = java.io.File(resourcesDir, "$locale/strings.xml").readText()
      keys.forEach { key ->
        assertTrue(xml.contains("name=\"$key\""), "missing $key in $locale")
      }
    }
  }

  private fun findMokoResourcesDir(): java.io.File {
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(
        java.io.File(dir, "apps/multiplatform/common/src/commonMain/moko-resources"),
        java.io.File(dir, "common/src/commonMain/moko-resources"),
        java.io.File(dir, "src/commonMain/moko-resources"),
      )) {
        if (java.io.File(candidate, "base/strings.xml").isFile) return candidate
      }
      dir = dir.parentFile
    }
    error("cannot locate moko-resources from ${System.getProperty("user.dir")}")
  }
}
