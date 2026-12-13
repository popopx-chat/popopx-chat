package chat.popopx.common.business

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.popopx.common.eco.PopopxEcoSecrets
import chat.popopx.common.platform.preferencesDir
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * One live anonymous connection to a merchant service: the pairwise id the gateway derived from this
 * device's nonce, the identity that must verify every card, and the scopes the user consented to.
 *
 * Nothing in this record is personal data: the protocol has no phone/e-mail/global-id field, and the
 * pairwise id is an opaque HMAC pseudonym. The session token is NOT here — it is sealed in the keystore
 * through [PopopxBusinessSessionVault] and dies with the alias.
 */
data class PopopxBusinessConnection(
  val serviceId: String,
  val origin: String,
  val fingerprint: String,
  val servicePublicKey: String,
  val displayName: String,
  val pairwiseId: String,
  val clientNonce: String,
  val scopes: List<String>,
  val connectedAtMs: Long,
  val lastOkAtMs: Long,
)

internal object PopopxBusinessSessionVault {
  fun account(serviceId: String): String = "business.session.$serviceId"

  fun store(serviceId: String, token: String): Boolean =
    PopopxEcoSecrets.write(token.encodeToByteArray(), account(serviceId))

  fun read(serviceId: String): String? =
    PopopxEcoSecrets.read(account(serviceId))?.decodeToString()?.takeIf { it.isNotEmpty() }

  fun remove(serviceId: String) {
    PopopxEcoSecrets.remove(account(serviceId))
  }
}

/** The bare typing scaffold the origin field starts from on a fresh install — a prefix to complete,
 *  never a usable gateway address. */
internal const val BUSINESS_ORIGIN_SCAFFOLD = "https://"

/** Connections and the last-used gateway origin, persisted so「我的商业服务」survives a restart. */
object PopopxBusinessStore {
  private val json = Json { ignoreUnknownKeys = true }
  private val file = File(preferencesDir, "popopx-business-connections.json")

  var connections by mutableStateOf(load().connections)
    private set
  var lastOrigin by mutableStateOf(load().lastOrigin)

  fun find(serviceId: String): PopopxBusinessConnection? = connections.firstOrNull { it.serviceId == serviceId }

  fun rememberOrigin(origin: String) {
    val trimmed = origin.trim().trimEnd('/')
    if (trimmed.isEmpty() || trimmed == lastOrigin) return
    lastOrigin = trimmed
    write()
  }

  fun upsert(connection: PopopxBusinessConnection) {
    connections = (connections.filterNot { it.serviceId == connection.serviceId } + connection)
      .sortedByDescending { it.connectedAtMs }
    write()
  }

  fun touch(serviceId: String, atMs: Long = System.currentTimeMillis()) {
    val current = find(serviceId) ?: return
    if (atMs <= current.lastOkAtMs) return
    upsert(current.copy(lastOkAtMs = atMs))
  }

  /** Local destroy: the record goes, and the sealed session token's keystore alias is deleted with it. */
  fun remove(serviceId: String) {
    PopopxBusinessSessionVault.remove(serviceId)
    connections = connections.filterNot { it.serviceId == serviceId }
    write()
  }

  private fun write() {
    runCatching {
      preferencesDir.mkdirs()
      val obj = buildJsonObject {
        put("lastOrigin", JsonPrimitive(lastOrigin))
        put("connections", buildJsonArray {
          connections.forEach { connection ->
            add(buildJsonObject {
              put("serviceId", JsonPrimitive(connection.serviceId))
              put("origin", JsonPrimitive(connection.origin))
              put("fingerprint", JsonPrimitive(connection.fingerprint))
              put("servicePublicKey", JsonPrimitive(connection.servicePublicKey))
              put("displayName", JsonPrimitive(connection.displayName))
              put("pairwiseId", JsonPrimitive(connection.pairwiseId))
              put("clientNonce", JsonPrimitive(connection.clientNonce))
              put("scopes", buildJsonArray { connection.scopes.forEach { add(JsonPrimitive(it)) } })
              put("connectedAtMs", JsonPrimitive(connection.connectedAtMs))
              put("lastOkAtMs", JsonPrimitive(connection.lastOkAtMs))
            })
          }
        })
      }
      file.writeText(obj.toString())
    }
  }

  private data class Snapshot(val connections: List<PopopxBusinessConnection>, val lastOrigin: String)

  private fun load(): Snapshot = runCatching {
    if (!file.exists()) return@runCatching Snapshot(emptyList(), BUSINESS_ORIGIN_SCAFFOLD)
    val root = json.parseToJsonElement(file.readText()) as? JsonObject
      ?: return@runCatching Snapshot(emptyList(), BUSINESS_ORIGIN_SCAFFOLD)
    val lastOrigin = root["lastOrigin"]?.primitiveContent()?.takeIf { it.isNotEmpty() } ?: BUSINESS_ORIGIN_SCAFFOLD
    val list = root["connections"]?.jsonArray?.mapNotNull { element ->
      val obj = element as? JsonObject ?: return@mapNotNull null
      val serviceId = obj["serviceId"]?.primitiveContent() ?: return@mapNotNull null
      val origin = obj["origin"]?.primitiveContent() ?: return@mapNotNull null
      val fingerprint = obj["fingerprint"]?.primitiveContent() ?: return@mapNotNull null
      val servicePublicKey = obj["servicePublicKey"]?.primitiveContent() ?: return@mapNotNull null
      val pairwiseId = obj["pairwiseId"]?.primitiveContent() ?: return@mapNotNull null
      PopopxBusinessConnection(
        serviceId = serviceId,
        origin = origin,
        fingerprint = fingerprint,
        servicePublicKey = servicePublicKey,
        displayName = obj["displayName"]?.primitiveContent() ?: serviceId,
        pairwiseId = pairwiseId,
        clientNonce = obj["clientNonce"]?.primitiveContent() ?: pairwiseId,
        scopes = obj["scopes"]?.jsonArray?.mapNotNull { it.primitiveContent() } ?: emptyList(),
        connectedAtMs = obj["connectedAtMs"]?.jsonPrimitive?.longOrNull ?: 0L,
        lastOkAtMs = obj["lastOkAtMs"]?.jsonPrimitive?.longOrNull ?: 0L,
      )
    } ?: emptyList()
    Snapshot(list, lastOrigin)
  }.getOrElse { Snapshot(emptyList(), "https://") }

  private fun kotlinx.serialization.json.JsonElement?.primitiveContent(): String? =
    (this as? JsonPrimitive)?.content
}
