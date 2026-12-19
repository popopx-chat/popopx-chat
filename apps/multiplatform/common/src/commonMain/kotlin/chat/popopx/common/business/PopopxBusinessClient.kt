package chat.popopx.common.business

import chat.popopx.common.crypto.hexEncode
import chat.popopx.common.net.PopopxHttpPolicy
import chat.popopx.common.crypto.randomBytes
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The HTTPS half of the business engine — plain `HttpURLConnection`, the same commonMain-visible client
 * the MNN downloader uses. The gateway is HTTP-first: cards are fetched JSON, nothing rides SMP.
 *
 * Every request after redeem carries the three business headers; every card that comes back is
 * re-authenticated against the identity stored at connect time before a renderer sees it. Origin is the
 * connect sheet's field — prefilled from the link's `gateway` hint when one parses, otherwise typed by
 * the user (https by default). Plain `http://` is accepted only for loopback/RFC1918 LAN gateways via
 * [PopopxHttpPolicy] (e.g. a local `popopx-mac-node`); public hosts must be HTTPS. Card authenticity never
 * depends on transport, it depends on the Ed25519 chain.
 */
sealed class PopopxBusinessOutcome<out T> {
  data class Ok<T>(val value: T) : PopopxBusinessOutcome<T>()

  /** [code] is a machine code (`network`, `gateway_error`, `card_untrusted`, …); [detail] is server text. */
  data class Failure(val code: String, val detail: String = "", val httpStatus: Int = 0) : PopopxBusinessOutcome<Nothing>()
}

data class PopopxBusinessRedeemed(
  val pairwiseId: String,
  val sessionToken: String,
  val scopes: List<String>,
  val servicePublicKey: String,
  val identityCard: PopopxBusinessCard,
)

data class PopopxBusinessActionReply(
  val message: String?,
  val card: PopopxBusinessCard?,
  val tree: PopopxJsonValue?,
  val cards: List<PopopxBusinessCard> = emptyList(),
  val videoCards: List<PopopxBusinessCard> = emptyList(),
)

/** A card stream (`/catalog`, `/orders`, `/bookings/slots`): verified cards plus how many were refused. */
data class PopopxBusinessCardSet(
  val cards: List<PopopxBusinessCard>,
  val refused: Int,
  val videoCards: List<PopopxBusinessCard> = emptyList(),
)

object PopopxBusinessClient {
  private const val CONNECT_TIMEOUT_MS = 10_000
  private const val READ_TIMEOUT_MS = 20_000

  /** Trailing-slash-trimmed origin on public HTTPS or private-LAN HTTP with no query/fragment; else null. */
  fun normalizeOrigin(raw: String): String? {
    val trimmed = raw.trim().trimEnd('/')
    if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
    val url = try {
      URL(trimmed)
    } catch (e: Exception) {
      return null
    }
    if (url.host.isNullOrEmpty() || !PopopxHttpPolicy.urlAllowed(url.protocol, url.host)) return null
    // Credentials in a base URL are never legitimate here, and a port outside the wire range would only
    // fail later as a transport error — refuse both at the grammar.
    if (!url.userInfo.isNullOrEmpty()) return null
    if (url.port != -1 && url.port !in 1..65_535) return null
    if (!url.query.isNullOrEmpty() || !url.ref.isNullOrEmpty()) return null
    return trimmed
  }

  fun freshClientNonce(): String = hexEncode(randomBytes(16))

  suspend fun redeem(
    origin: String,
    token: String,
    clientNonce: String,
    expectedServiceId: String,
    expectedFingerprintHex: String,
  ): PopopxBusinessOutcome<PopopxBusinessRedeemed> = withContext(Dispatchers.IO) {
    val body = buildJsonObject {
      put("token", token)
      put("client_nonce", clientNonce)
    }.toString()
    val response = request("POST", "$origin/api/v1/business/connect/redeem", body, emptyMap())
      ?: return@withContext PopopxBusinessOutcome.Failure("network")
    if (response.status !in 200..299) {
      return@withContext PopopxBusinessOutcome.Failure(response.errorCode(), response.errorDetail(), response.status)
    }
    verifyRedeemResponse(response.tree(), expectedServiceId, expectedFingerprintHex)
  }

  /**
   * The whole redeem binding chain over an already-parsed response — no I/O, so every tamper case is
   * testable offline. The response binds the session to the link only if the merchant echoes the same
   * service id (when it echoes a fingerprint, that must agree too), the key it names hashes back to the
   * link's fingerprint, and the identity card authenticates under that key. Nothing is stored unless
   * every step passes.
   */
  internal fun verifyRedeemResponse(
    root: PopopxJsonValue?,
    expectedServiceId: String,
    expectedFingerprintHex: String,
  ): PopopxBusinessOutcome<PopopxBusinessRedeemed> {
    val obj = root as? PopopxJsonValue.Obj ?: return PopopxBusinessOutcome.Failure("gateway_error")
    if (PopopxBusinessJson.boolAt(obj.find("ok")) != true) return PopopxBusinessOutcome.Failure("gateway_error")

    val pairwise = PopopxBusinessJson.textAt(obj.find("pairwise_connection_id")) ?: ""
    if (!isPairwise(pairwise)) return PopopxBusinessOutcome.Failure("gateway_error")
    val session = PopopxBusinessJson.textAt(obj.find("session_token")) ?: ""
    if (session.isEmpty() || session.length > 512) return PopopxBusinessOutcome.Failure("gateway_error")

    val merchantObj = PopopxBusinessJson.objAt(obj.find("merchant"))
      ?: return PopopxBusinessOutcome.Failure("gateway_error")
    val serviceId = PopopxBusinessJson.textAt(merchantObj.find("service_id")) ?: ""
    if (serviceId != expectedServiceId) return PopopxBusinessOutcome.Failure("card_service_mismatch")
    val echoedFingerprint = PopopxBusinessJson.textAt(merchantObj.find("fingerprint"))
    if (echoedFingerprint != null && echoedFingerprint.lowercase() != expectedFingerprintHex) {
      return PopopxBusinessOutcome.Failure("card_fingerprint_mismatch")
    }
    val publicKey = PopopxBusinessJson.textAt(merchantObj.find("service_public_key")) ?: ""
    if (publicKey.isEmpty() || publicKey.length > 88) {
      return PopopxBusinessOutcome.Failure("card_public_key_invalid")
    }

    val scopes = consentScopes(obj.find("consent"))
    val cardElement = obj.find("card") ?: return PopopxBusinessOutcome.Failure("gateway_error")
    val cardText = PopopxBusinessJson.decodeText(cardElement)
    val card = when (val decoded = PopopxBusinessCard.decode(cardText, publicKey, expectedFingerprintHex)) {
      is PopopxBusinessDecode.Verified -> decoded.card
      is PopopxBusinessDecode.Refused -> return PopopxBusinessOutcome.Failure(decoded.code)
    }
    return PopopxBusinessOutcome.Ok(
      PopopxBusinessRedeemed(
        pairwiseId = pairwise,
        sessionToken = session,
        scopes = scopes,
        servicePublicKey = publicKey,
        identityCard = card,
      )
    )
  }

  suspend fun mine(connection: PopopxBusinessConnection, sessionToken: String): PopopxBusinessOutcome<PopopxJsonValue> =
    withContext(Dispatchers.IO) {
      val response = request(
        "GET", "${connection.origin}/api/v1/business/mine", null, authHeaders(connection, sessionToken)
      ) ?: return@withContext PopopxBusinessOutcome.Failure("network")
      if (response.status !in 200..299) {
        return@withContext PopopxBusinessOutcome.Failure(response.errorCode(), response.errorDetail(), response.status)
      }
      val tree = response.tree() ?: return@withContext PopopxBusinessOutcome.Failure("gateway_error")
      PopopxBusinessOutcome.Ok(tree)
    }

  /** GETs a card stream and verifies every element; refusals are counted, never rendered. */
  suspend fun fetchCards(
    connection: PopopxBusinessConnection,
    sessionToken: String,
    endpoint: String,
    query: Map<String, String> = emptyMap(),
  ): PopopxBusinessOutcome<PopopxBusinessCardSet> = withContext(Dispatchers.IO) {
    if (!PopopxBusinessCard.endpointAllowed(endpoint)) {
      return@withContext PopopxBusinessOutcome.Failure("endpoint_refused")
    }
    val queryString = if (query.isEmpty()) "" else "?" + query.entries.joinToString("&") { (name, value) ->
      URLEncoder.encode(name, "UTF-8") + "=" + URLEncoder.encode(value, "UTF-8")
    }
    val response = request(
      "GET", connection.origin + endpoint + queryString, null, authHeaders(connection, sessionToken)
    ) ?: return@withContext PopopxBusinessOutcome.Failure("network")
    if (response.status !in 200..299) {
      return@withContext PopopxBusinessOutcome.Failure(response.errorCode(), response.errorDetail(), response.status)
    }
    val root = response.tree() as? PopopxJsonValue.Obj
      ?: return@withContext PopopxBusinessOutcome.Failure("gateway_error")
    val cards = decodeCardArray(root, "cards", connection)
    val videoCards = decodeCardArray(root, "video_cards", connection)
    PopopxBusinessOutcome.Ok(
      PopopxBusinessCardSet(
        cards = cards.cards,
        refused = cards.refused + videoCards.refused,
        videoCards = videoCards.cards,
      )
    )
  }

  private class DecodedCards(val cards: List<PopopxBusinessCard>, val refused: Int)

  private fun decodeCardArray(
    root: PopopxJsonValue.Obj,
    key: String,
    connection: PopopxBusinessConnection,
  ): DecodedCards {
    val elements = PopopxBusinessJson.arrAt(root.find(key))?.items.orEmpty()
    val cards = ArrayList<PopopxBusinessCard>(elements.size)
    var refused = 0
    for (element in elements) {
      val text = try {
        PopopxBusinessJson.decodeText(element)
      } catch (e: PopopxJsonException) {
        refused++
        continue
      }
      when (val decoded = PopopxBusinessCard.decode(text, connection.servicePublicKey, connection.fingerprint)) {
        is PopopxBusinessDecode.Verified -> cards.add(decoded.card)
        is PopopxBusinessDecode.Refused -> refused++
      }
    }
    return DecodedCards(cards, refused)
  }

  /**
   * Performs one card action. [endpoint] must be the gateway-relative path the signed card declared;
   * it is re-checked here because this is the last point before bytes leave the phone.
   */
  suspend fun perform(
    connection: PopopxBusinessConnection,
    sessionToken: String,
    endpoint: String,
    payload: JsonObject? = null,
    query: Map<String, String> = emptyMap(),
  ): PopopxBusinessOutcome<PopopxBusinessActionReply> = withContext(Dispatchers.IO) {
    if (!PopopxBusinessCard.endpointAllowed(endpoint)) {
      return@withContext PopopxBusinessOutcome.Failure("endpoint_refused")
    }
    val method = if (payload == null) "GET" else "POST"
    val queryString = if (query.isEmpty()) "" else "?" + query.entries.joinToString("&") { (name, value) ->
      URLEncoder.encode(name, "UTF-8") + "=" + URLEncoder.encode(value, "UTF-8")
    }
    val response = request(
      method, connection.origin + endpoint + queryString, payload?.toString(),
      authHeaders(connection, sessionToken)
    ) ?: return@withContext PopopxBusinessOutcome.Failure("network")
    if (response.status !in 200..299) {
      return@withContext PopopxBusinessOutcome.Failure(response.errorCode(), response.errorDetail(), response.status)
    }
    val tree = response.tree()
    val replyCard = PopopxBusinessJson.objAt((tree as? PopopxJsonValue.Obj)?.find("card"))?.let { element ->
      val text = try {
        PopopxBusinessJson.decodeText(element)
      } catch (e: PopopxJsonException) {
        null
      } ?: return@withContext PopopxBusinessOutcome.Failure("card_unparseable")
      when (val decoded = PopopxBusinessCard.decode(text, connection.servicePublicKey, connection.fingerprint)) {
        is PopopxBusinessDecode.Verified -> decoded.card
        is PopopxBusinessDecode.Refused -> return@withContext PopopxBusinessOutcome.Failure(decoded.code)
      }
    }
    val message = (tree as? PopopxJsonValue.Obj)?.let { PopopxBusinessJson.textAt(it.find("message")) }
    val treeObj = tree as? PopopxJsonValue.Obj
    val cards = treeObj?.let { decodeCardArray(it, "cards", connection).cards }.orEmpty()
    val videoCards = treeObj?.let { decodeCardArray(it, "video_cards", connection).cards }.orEmpty()
    PopopxBusinessOutcome.Ok(
      PopopxBusinessActionReply(
        message = message,
        card = replyCard,
        tree = tree,
        cards = cards,
        videoCards = videoCards,
      )
    )
  }

  /**
   * Best-effort server-side revocation at disconnect. A 2xx receipt (the suite gateway answers
   * `{ok:true, status:"revoked", revoked_at}`) is the revoked confirmation; a 404/405 from an older
   * gateway is reported as [Failure.code] = `revoke_not_supported` and the caller keeps the local
   * destroy as the part that always happened — the UI says so instead of pretending.
   */
  suspend fun disconnectBestEffort(
    connection: PopopxBusinessConnection,
    sessionToken: String,
  ): PopopxBusinessOutcome<Unit> = withContext(Dispatchers.IO) {
    val body = buildJsonObject { put("reason", "user_initiated") }.toString()
    val response = request(
      "POST", "${connection.origin}/api/v1/business/connect/disconnect", body,
      authHeaders(connection, sessionToken)
    ) ?: return@withContext PopopxBusinessOutcome.Failure("network")
    when {
      response.status in 200..299 -> PopopxBusinessOutcome.Ok(Unit)
      response.status == 404 || response.status == 405 ->
        PopopxBusinessOutcome.Failure("revoke_not_supported", response.errorDetail(), response.status)
      else -> PopopxBusinessOutcome.Failure(response.errorCode(), response.errorDetail(), response.status)
    }
  }

  private fun authHeaders(connection: PopopxBusinessConnection, sessionToken: String): Map<String, String> =
    mapOf(
      "X-Business-Pairwise" to connection.pairwiseId,
      "X-Business-Session" to sessionToken,
      "X-Business-Merchant" to connection.serviceId,
    )

  private fun consentScopes(element: PopopxJsonValue?): List<String> {
    val consent = element as? PopopxJsonValue.Obj ?: return emptyList()
    val scopes = PopopxBusinessJson.arrAt(consent.find("scopes"))?.items ?: return emptyList()
    return scopes.mapNotNull { PopopxBusinessJson.textAt(it) }
      .filter { it.isNotEmpty() }
      .distinct()
      .take(PopopxBusinessLimits.MAXIMUM_SCOPE_ITEMS)
  }

  private fun isPairwise(value: String): Boolean =
    value.length in 8..128 && value.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '.' || it == ':' || it == '-' }

  private class Response(val status: Int, val body: String?) {
    fun tree(): PopopxJsonValue? = try {
      body?.let { PopopxBusinessJson.parse(it, PopopxBusinessLimits.MAXIMUM_RESPONSE_CHARACTERS) }
    } catch (e: PopopxJsonException) {
      null
    }

    fun errorCode(): String {
      val root = tree() as? PopopxJsonValue.Obj ?: return "gateway_error"
      val code = PopopxBusinessJson.textAt(root.find("error")).orEmpty()
      return if (code.isNotEmpty() && code.length <= 64) code else "gateway_error"
    }

    fun errorDetail(): String {
      val root = tree() as? PopopxJsonValue.Obj ?: return ""
      return PopopxBusinessJson.textAt(root.find("detail")).orEmpty().take(300)
    }
  }

  private fun request(method: String, url: String, body: String?, headers: Map<String, String>): Response? =
    try {
      val parsed = URL(url)
      if (!PopopxHttpPolicy.urlAllowed(parsed.protocol, parsed.host)) {
        null
      } else {
        val connection = (parsed.openConnection() as HttpURLConnection).run {
          requestMethod = method
          connectTimeout = CONNECT_TIMEOUT_MS
          readTimeout = READ_TIMEOUT_MS
          setRequestProperty("Accept", "application/json")
          headers.forEach { (name, value) -> setRequestProperty(name, value) }
          if (body != null) {
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
          }
          this
        }
        try {
          if (body != null) connection.outputStream.use { it.write(body.encodeToByteArray()) }
          val status = connection.responseCode
          val stream: InputStream? = if (status in 200..299) connection.inputStream else connection.errorStream
          Response(status, stream?.use { readBounded(it) })
        } finally {
          connection.disconnect()
        }
      }
    } catch (e: Exception) {
      null
    }

  private fun readBounded(stream: InputStream): String? {
    val limit = PopopxBusinessLimits.MAXIMUM_RESPONSE_CHARACTERS
    val bytes = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
      val read = stream.read(buffer)
      if (read < 0) break
      bytes.write(buffer, 0, read)
      if (bytes.size() > limit) return null
    }
    return bytes.toString("UTF-8")
  }
}
