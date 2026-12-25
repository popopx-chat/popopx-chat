package chat.popopx.common.mesh

import chat.popopx.common.platform.Log
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

object PopopxMeshBridgeLimits {
  const val maxCiphertextBytes: Int = 2_048
  const val maxMessageIdBytes: Int = 128
  const val maxPacketIdBytes: Int = 128
  const val maxHeaderFieldBytes: Int = 512
  const val maxFullInvitationLinkBytes: Int = 2_400
  const val maxDeliveriesPerWindow: Int = 20
  const val rateWindowMillis: Long = 60_000L
  const val maxRememberedDeliveries: Int = 512
}

enum class PopopxMeshBridgePayloadKind(val wire: String) {
  TEXT("text"),
  CONTROL("control"),
  BINARY("binary"),
  FILE("file"),
  MEDIA("media");

  val isSmallPayload: Boolean get() = this == TEXT || this == CONTROL

  companion object {
    fun of(wire: String): PopopxMeshBridgePayloadKind? = entries.firstOrNull { it.wire == wire }
  }
}

sealed class PopopxMeshBridgeError(message: String) : Exception(message) {
  abstract val code: String

  object Disabled : PopopxMeshBridgeError("bridge disabled") {
    override val code: String = "bridge_disabled"
  }

  object Offline : PopopxMeshBridgeError("bridge offline") {
    override val code: String = "bridge_offline"
  }

  object LocalMeshOnly : PopopxMeshBridgeError("local mesh only") {
    override val code: String = "local_mesh_only"
  }

  object InvalidEnvelope : PopopxMeshBridgeError("invalid bridge envelope") {
    override val code: String = "invalid_bridge_envelope"
  }

  object InvalidDeliveryHeader : PopopxMeshBridgeError("invalid delivery header") {
    override val code: String = "invalid_delivery_header"
  }

  object UnsupportedPayload : PopopxMeshBridgeError("unsupported payload") {
    override val code: String = "unsupported_payload"
  }

  data class OversizedCiphertext(val limit: Int) : PopopxMeshBridgeError("oversized ciphertext") {
    override val code: String = "oversized_ciphertext"
  }

  object RateLimited : PopopxMeshBridgeError("bridge rate limited") {
    override val code: String = "bridge_rate_limited"
  }

  object DeliveryUnavailable : PopopxMeshBridgeError("delivery unavailable") {
    override val code: String = "delivery_unavailable"
  }

  data class DeliveryRejected(val reasonCode: String? = null) :
    PopopxMeshBridgeError("delivery rejected") {
    override val code: String = reasonCode ?: "delivery_rejected"
  }
}

data class PopopxMeshSMPDeliveryHeader(
  val relayAddress: String,
  val recipientKey: String,
  val queueID: String? = null,
) {
  val isValid: Boolean
    get() {
      val relay = relayAddress.trim()
      if (!relay.startsWith("smp://")) return false
      val relayBytes = relay.encodeToByteArray().size
      if (relayBytes > PopopxMeshBridgeLimits.maxHeaderFieldBytes || relayBytes <= "smp://".length) return false
      val key = recipientKey.trim()
      if (key.isEmpty()) return false
      if (PopopxMeshFullInvitationLink.looksLikeLink(key)) {
        if (key.encodeToByteArray().size > PopopxMeshBridgeLimits.maxFullInvitationLinkBytes) return false
        if (PopopxMeshFullInvitationLink.parse(key) == null) return false
      } else if (key.encodeToByteArray().size > PopopxMeshBridgeLimits.maxHeaderFieldBytes) {
        return false
      }
      if (queueID != null) {
        val trimmed = queueID.trim()
        if (trimmed.isEmpty() || trimmed.encodeToByteArray().size > PopopxMeshBridgeLimits.maxHeaderFieldBytes) {
          return false
        }
      }
      return true
    }
}

data class PopopxMeshBridgeEnvelope(
  val messageId: String,
  val packetId: String = messageId,
  val smpHeader: PopopxMeshSMPDeliveryHeader,
  val ciphertext: ByteArray,
  val payloadKind: PopopxMeshBridgePayloadKind = PopopxMeshBridgePayloadKind.TEXT,
  val localMeshOnly: Boolean = false,
  val hopTTL: Int = PopopxMeshHopPolicy.defaultHopTTL,
  val recipientMeshFingerprint: String? = null,
  val sharedMsgId: String? = null,
) {
  override fun equals(other: Any?): Boolean =
    other is PopopxMeshBridgeEnvelope &&
      other.messageId == messageId &&
      other.packetId == packetId &&
      other.smpHeader == smpHeader &&
      other.ciphertext.contentEquals(ciphertext) &&
      other.payloadKind == payloadKind &&
      other.localMeshOnly == localMeshOnly &&
      other.hopTTL == hopTTL &&
      other.recipientMeshFingerprint == recipientMeshFingerprint &&
      other.sharedMsgId == sharedMsgId

  override fun hashCode(): Int {
    var result = messageId.hashCode()
    result = 31 * result + packetId.hashCode()
    result = 31 * result + smpHeader.hashCode()
    result = 31 * result + ciphertext.contentHashCode()
    result = 31 * result + payloadKind.hashCode()
    result = 31 * result + localMeshOnly.hashCode()
    result = 31 * result + hopTTL.hashCode()
    result = 31 * result + (recipientMeshFingerprint?.hashCode() ?: 0)
    result = 31 * result + (sharedMsgId?.hashCode() ?: 0)
    return result
  }
}

data class PopopxMeshBridgedAck(
  val messageId: String,
  val packetId: String? = null,
  val accepted: Boolean,
  val relayReference: String? = null,
  val reason: String? = null,
)

data class PopopxSMPBridgeReceipt(
  val relayReference: String,
  val acceptedAtMillis: Long = System.currentTimeMillis(),
)

interface PopopxSMPBridgeDelivering {
  suspend fun deliverBridgeEnvelope(envelope: PopopxMeshBridgeEnvelope): Result<PopopxSMPBridgeReceipt>
}

object PopopxMeshBridgeCodec {
  fun encode(envelope: PopopxMeshBridgeEnvelope): ByteArray? = try {
    buildString {
      append('{')
      append("\"ciphertext\":")
      append(PopopxMeshEnvelope.jsonString(Base64.getEncoder().encodeToString(envelope.ciphertext)))
      append(",\"hop_ttl\":")
      append(envelope.hopTTL)
      append(",\"local_mesh_only\":")
      append(if (envelope.localMeshOnly) "true" else "false")
      append(",\"message_id\":")
      append(PopopxMeshEnvelope.jsonString(envelope.messageId))
      append(",\"packet_id\":")
      append(PopopxMeshEnvelope.jsonString(envelope.packetId))
      append(",\"payload_kind\":")
      append(PopopxMeshEnvelope.jsonString(envelope.payloadKind.wire))
      envelope.recipientMeshFingerprint?.let {
        append(",\"recipient_mesh_fp\":")
        append(PopopxMeshEnvelope.jsonString(it))
      }
      envelope.sharedMsgId?.let {
        append(",\"shared_msg_id\":")
        append(PopopxMeshEnvelope.jsonString(it))
      }
      append(",\"smp_header\":")
      append(
        buildString {
          append('{')
          envelope.smpHeader.queueID?.let {
            append("\"queue_id\":")
            append(PopopxMeshEnvelope.jsonString(it))
            append(',')
          }
          append("\"recipient_key\":")
          append(PopopxMeshEnvelope.jsonString(envelope.smpHeader.recipientKey))
          append(",\"relay_address\":")
          append(PopopxMeshEnvelope.jsonString(envelope.smpHeader.relayAddress))
          append('}')
        }
      )
      append('}')
    }.encodeToByteArray()
  } catch (e: Throwable) {
    null
  }

  fun encodeAck(ack: PopopxMeshBridgedAck): ByteArray = buildString {
    append('{')
    append("\"accepted\":")
    append(if (ack.accepted) "true" else "false")
    append(",\"message_id\":")
    append(PopopxMeshEnvelope.jsonString(ack.messageId))
    ack.packetId?.let {
      append(",\"packet_id\":")
      append(PopopxMeshEnvelope.jsonString(it))
    }
    ack.reason?.let {
      append(",\"reason\":")
      append(PopopxMeshEnvelope.jsonString(it))
    }
    ack.relayReference?.let {
      append(",\"relay_reference\":")
      append(PopopxMeshEnvelope.jsonString(it))
    }
    append('}')
  }.encodeToByteArray()

  fun decode(data: ByteArray): PopopxMeshBridgeEnvelope? {
    if (data.size > 64 * 1024) return null
    return try {
      val root = Json.parseToJsonElement(data.decodeToString()) as? JsonObject ?: return null
      val messageId = root.string("message_id") ?: return null
      val packetId = when (val value = root["packet_id"]) {
        null -> messageId
        is JsonPrimitive -> if (value.isString) value.content else return null
        else -> return null
      }
      val headerElement = root["smp_header"] as? JsonObject ?: return null
      val relay = headerElement.string("relay_address") ?: return null
      val recipient = headerElement.string("recipient_key") ?: return null
      val queue = when (val value = headerElement["queue_id"]) {
        null, JsonNull -> null
        is JsonPrimitive -> if (value.isString) value.content else return null
        else -> return null
      }
      val ciphertextRaw = root.string("ciphertext") ?: return null
      val ciphertext = try {
        Base64.getDecoder().decode(ciphertextRaw)
      } catch (e: Throwable) {
        return null
      }
      val payloadKind = when (val value = root["payload_kind"]) {
        null -> PopopxMeshBridgePayloadKind.TEXT
        is JsonPrimitive -> if (value.isString) {
          PopopxMeshBridgePayloadKind.of(value.content) ?: return null
        } else return null
        else -> return null
      }
      val localMeshOnly = when (val value = root["local_mesh_only"]) {
        null -> false
        is JsonPrimitive -> if (!value.isString) value.booleanOrNull ?: return null else return null
        else -> return null
      }
      val hopTTL = when (val value = root["hop_ttl"]) {
        null -> PopopxMeshHopPolicy.defaultHopTTL
        is JsonPrimitive -> if (!value.isString) {
          val long = value.longOrNull ?: return null
          if (long < Int.MIN_VALUE || long > Int.MAX_VALUE) return null
          long.toInt()
        } else return null
        else -> return null
      }
      val recipientMeshFingerprint = when (val value = root["recipient_mesh_fp"]) {
        null, JsonNull -> null
        is JsonPrimitive -> if (value.isString) value.content else return null
        else -> return null
      }
      val sharedMsgId = when (val value = root["shared_msg_id"]) {
        null, JsonNull -> null
        is JsonPrimitive -> if (value.isString) value.content else return null
        else -> return null
      }
      PopopxMeshBridgeEnvelope(
        messageId = messageId,
        packetId = packetId,
        smpHeader = PopopxMeshSMPDeliveryHeader(relay, recipient, queue),
        ciphertext = ciphertext,
        payloadKind = payloadKind,
        localMeshOnly = localMeshOnly,
        hopTTL = hopTTL,
        recipientMeshFingerprint = recipientMeshFingerprint,
        sharedMsgId = sharedMsgId,
      )
    } catch (e: Throwable) {
      null
    }
  }

  private fun JsonObject.string(key: String): String? {
    val value = this[key] as? JsonPrimitive ?: return null
    return if (value.isString) value.content else null
  }
}

class PopopxMeshBridgeService(
  enabledProvider: () -> Boolean = { PopopxMeshAdvancedSettings().allowAnonymousBridge() },
  onlineProvider: suspend () -> Boolean,
  deliverer: PopopxSMPBridgeDelivering? = null,
  private val nowMillis: () -> Long = { System.currentTimeMillis() },
  private val riskCounters: PopopxMeshSecurityRiskCounters = PopopxMeshSecurityRiskCounters.shared,
) {
  private val lock = Any()
  @Volatile private var enabledProvider: () -> Boolean = enabledProvider
  @Volatile private var onlineProvider: suspend () -> Boolean = onlineProvider
  @Volatile private var deliverer: PopopxSMPBridgeDelivering? = deliverer

  fun setEnabledProvider(provider: () -> Boolean) {
    enabledProvider = provider
  }

  fun isEnabled(): Boolean = enabledProvider()
  private val deliveryTimestamps = LinkedHashMap<String, MutableList<Long>>()
  private val deliveredAcks = LinkedHashMap<String, PopopxMeshBridgedAck>()
  private val deliveredOrder = ArrayDeque<String>()

  fun setDeliverer(value: PopopxSMPBridgeDelivering?) {
    deliverer = value
  }

  fun setOnlineProvider(provider: suspend () -> Boolean) {
    onlineProvider = provider
  }

  fun currentDeliverer(): PopopxSMPBridgeDelivering? = deliverer

  fun resetRateLimits() = synchronized(lock) { deliveryTimestamps.clear() }

  suspend fun handle(
    envelope: PopopxMeshBridgeEnvelope,
    sourceMeshPublicKeyHex: String?,
    explicitNowMillis: Long? = null,
  ): Result<PopopxMeshBridgedAck> {
    val now = explicitNowMillis ?: nowMillis()
    if (!enabledProvider()) return failure(PopopxMeshBridgeError.Disabled)
    if (!onlineProvider()) return failure(PopopxMeshBridgeError.Offline)
    if (envelope.localMeshOnly) return failure(PopopxMeshBridgeError.LocalMeshOnly)
    if (!envelope.payloadKind.isSmallPayload) return failure(PopopxMeshBridgeError.UnsupportedPayload)
    if (!validId(envelope.messageId, PopopxMeshBridgeLimits.maxMessageIdBytes) ||
      !validId(envelope.packetId, PopopxMeshBridgeLimits.maxPacketIdBytes) ||
      !PopopxMeshHopPolicy.isValid(envelope.hopTTL)
    ) {
      return failure(PopopxMeshBridgeError.InvalidEnvelope)
    }
    val sharedMsgId = envelope.sharedMsgId
    if (sharedMsgId != null &&
      (!validId(sharedMsgId, PopopxMeshBridgeLimits.maxMessageIdBytes) || sharedMsgId != sharedMsgId.trim())
    ) {
      return failure(PopopxMeshBridgeError.InvalidEnvelope)
    }
    if (!envelope.smpHeader.isValid) return failure(PopopxMeshBridgeError.InvalidDeliveryHeader)
    if (envelope.ciphertext.isEmpty()) return failure(PopopxMeshBridgeError.InvalidEnvelope)
    if (envelope.ciphertext.size > PopopxMeshBridgeLimits.maxCiphertextBytes) {
      riskCounters.recordBridgeSizeRejected()
      return failure(PopopxMeshBridgeError.OversizedCiphertext(PopopxMeshBridgeLimits.maxCiphertextBytes))
    }
    synchronized(lock) {
      deliveredAcks[envelope.packetId]?.let { return Result.success(it) }
    }
    val source = sourceMeshPublicKeyHex?.trim()?.lowercase() ?: "unknown"
    if (!allowDelivery(source, now)) {
      riskCounters.recordBridgeRateRejected()
      return failure(PopopxMeshBridgeError.RateLimited)
    }
    val current = deliverer ?: return failure(PopopxMeshBridgeError.DeliveryUnavailable)
    val delivered = current.deliverBridgeEnvelope(envelope)
    return delivered.fold(
      onSuccess = { receipt ->
        val ack = PopopxMeshBridgedAck(
          messageId = envelope.messageId,
          packetId = envelope.packetId,
          accepted = true,
          relayReference = receipt.relayReference,
        )
        remember(ack, envelope.packetId)
        riskCounters.recordBridgeAccepted()
        Result.success(ack)
      },
      onFailure = { error ->
        riskCounters.recordBridgeRejected()
        val bridgeError = error as? PopopxMeshBridgeError
          ?: PopopxMeshBridgeError.DeliveryRejected(error.message)
        Result.failure(bridgeError)
      },
    )
  }

  private fun failure(error: PopopxMeshBridgeError): Result<PopopxMeshBridgedAck> {
    riskCounters.recordBridgeRejected()
    return Result.failure(error)
  }

  private fun allowDelivery(source: String, now: Long): Boolean {
    val windowStart = now - PopopxMeshBridgeLimits.rateWindowMillis
    synchronized(lock) {
      val stamps = (deliveryTimestamps[source] ?: mutableListOf()).filter { it >= windowStart }.toMutableList()
      if (stamps.size >= PopopxMeshBridgeLimits.maxDeliveriesPerWindow) {
        deliveryTimestamps[source] = stamps
        return false
      }
      stamps.add(now)
      deliveryTimestamps[source] = stamps
      return true
    }
  }

  private fun remember(ack: PopopxMeshBridgedAck, packetId: String) {
    synchronized(lock) {
      deliveredAcks[packetId] = ack
      deliveredOrder.addLast(packetId)
      while (deliveredOrder.size > PopopxMeshBridgeLimits.maxRememberedDeliveries) {
        val oldest = deliveredOrder.removeFirst()
        deliveredAcks.remove(oldest)
      }
    }
  }

  private fun validId(id: String, limit: Int): Boolean {
    val trimmed = id.trim()
    return trimmed.isNotEmpty() && trimmed.encodeToByteArray().size <= limit
  }
}

/**
 * Host seam for the Mesh-to-Internet bridge (`PopopxMeshAppBridgeDeliverer` on iOS). The chat core
 * exposes no raw SMP queue SEND command, so the default adapter refuses with `delivery_unavailable`;
 * a host or test registers the transport that places the opaque ciphertext into the target queue.
 */
class PopopxMeshAppBridgeDeliverer : PopopxSMPBridgeDelivering {
  private val lock = Any()
  private var handler: (suspend (PopopxMeshBridgeEnvelope) -> Result<PopopxSMPBridgeReceipt>)? = null

  fun register(handler: (suspend (PopopxMeshBridgeEnvelope) -> Result<PopopxSMPBridgeReceipt>)?) {
    synchronized(lock) { this.handler = handler }
  }

  fun registerIfAbsent(handler: suspend (PopopxMeshBridgeEnvelope) -> Result<PopopxSMPBridgeReceipt>) {
    synchronized(lock) { if (this.handler == null) this.handler = handler }
  }

  fun clear() = register(null)

  override suspend fun deliverBridgeEnvelope(envelope: PopopxMeshBridgeEnvelope): Result<PopopxSMPBridgeReceipt> {
    val current = synchronized(lock) { handler }
      ?: return Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
    return current(envelope)
  }

  companion object {
    val shared: PopopxMeshAppBridgeDeliverer = PopopxMeshAppBridgeDeliverer()
  }
}

/**
 * Production registration path for the bridge queue sender. App startup calls [install]; a host that
 * owns an SMP queue transport registers it through [registerQueueSender]. Without one, delivery fails
 * honestly with `delivery_unavailable` — the same refusal iOS' default adapter returns.
 */
object PopopxMeshBridgeProduction {
  private val lock = Any()
  private var sender: PopopxSMPBridgeDelivering? = null
  @Volatile private var installed = false

  fun registerQueueSender(value: PopopxSMPBridgeDelivering?) {
    synchronized(lock) { sender = value }
    install()
  }

  fun install() {
    installed = true
    PopopxMeshAppBridgeDeliverer.shared.registerIfAbsent { envelope ->
      val current = synchronized(lock) { sender }
        ?: return@registerIfAbsent Result.failure(PopopxMeshBridgeError.DeliveryUnavailable)
      current.deliverBridgeEnvelope(envelope)
    }
  }

  /** Registers the silent blind-relay deliverer unless a manual/test handler already owns the seam. */
  fun installAnonymousHandler(
    transport: PopopxAnonymousSMPTransport = PopopxAnonymousSMPTransport.shared,
    host: PopopxBlindRelayProductionHost = PopopxBlindRelayProductionHost.shared,
  ) {
    if (transport.currentHandler() == null) {
      transport.register(host.handler())
    }
  }

  /** Registers the real `PPXBRG1:` SMP carrier deliverer used in production. */
  fun installProduction() {
    registerQueueSender(PopopxMeshBridgeProductionDelivery.shared)
    installAnonymousHandler()
  }

  fun isInstalled(): Boolean = installed
}

/** Resolves an SMP delivery header from a bound contact's `smpIdentity` link or raw queue target. */
object PopopxMeshSMPDeliveryTarget {
  private const val MAX_TARGET_BYTES = 2_048

  fun rawTarget(smpIdentity: String?): String? {
    val trimmed = smpIdentity?.trim() ?: return null
    if (trimmed.isEmpty() || trimmed.encodeToByteArray().size > MAX_TARGET_BYTES) return null
    val whole = percentDecode(trimmed).trim()
    if (whole.startsWith("smp://")) return whole.takeIf { isValidRaw(it) }
    val queryStart = trimmed.indexOf('?')
    if (queryStart >= 0) {
      val query = trimmed.substring(queryStart + 1).substringBefore('#')
      for (part in query.split('&')) {
        if (part.substringBefore('=') != "smp") continue
        val candidate = percentDecode(part.substringAfter('=', "")).trim()
        if (candidate.startsWith("smp://")) return candidate.takeIf { isValidRaw(it) }
      }
    }
    return null
  }

  fun header(smpIdentity: String?): PopopxMeshSMPDeliveryHeader? {
    val raw = rawTarget(smpIdentity) ?: return null
    val body = raw.removePrefix("smp://")
    val authority = body.substringBefore('/').substringBefore('?')
    val path = if ('/' in body) body.substringAfter('/').substringBefore('?').trim('/') else ""
    val user = authority.substringBefore('@')
      .takeIf { '@' in authority }
      .orEmpty()
    val host = authority.substringAfter('@')
    val recipient = user.ifEmpty { host }.ifEmpty { path }
    if (recipient.isEmpty() || recipient.encodeToByteArray().size > PopopxMeshBridgeLimits.maxHeaderFieldBytes) return null
    val queue = path.takeIf { it.isNotEmpty() }
    if (queue != null && queue.encodeToByteArray().size > PopopxMeshBridgeLimits.maxHeaderFieldBytes) return null
    val header = PopopxMeshSMPDeliveryHeader(relayAddress = raw, recipientKey = recipient, queueID = queue)
    return header.takeIf { it.isValid }
  }

  private fun isValidRaw(raw: String): Boolean {
    if (!raw.startsWith("smp://")) return false
    if (raw.encodeToByteArray().size > PopopxMeshBridgeLimits.maxHeaderFieldBytes) return false
    val body = raw.removePrefix("smp://")
    if (body.isEmpty() || body.endsWith(":")) return false
    if (body.any { it.code < 0x20 || it == '\u007f' || it.isWhitespace() }) return false
    val authority = body.substringBefore('/').substringBefore('?')
    if (authority.isEmpty() || authority.endsWith(":")) return false
    val host = authority.substringAfter('@')
    if (host.isEmpty() || host.startsWith(":") || host.endsWith(":")) return false
    return true
  }

  private fun percentDecode(value: String): String {
    if ('%' !in value) return value
    return runCatching { java.net.URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
  }
}
