package chat.popopx.common.mesh

import chat.popopx.common.crypto.chacha20Poly1305Open
import chat.popopx.common.crypto.chacha20Poly1305Seal
import chat.popopx.common.crypto.hexDecode
import chat.popopx.common.crypto.hmacSha256
import chat.popopx.common.crypto.randomBytes
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Base64
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters

data class PopopxMeshBridgeOpened(
  val text: String,
  val senderPublicKey: ByteArray,
) {
  val senderMeshPublicKeyHex: String get() = senderPublicKey.meshHex()

  override fun equals(other: Any?): Boolean {
    if (this === other) return true
    if (other !is PopopxMeshBridgeOpened) return false
    return text == other.text && senderPublicKey.contentEquals(other.senderPublicKey)
  }

  override fun hashCode(): Int = 31 * text.hashCode() + senderPublicKey.contentHashCode()
}

class PopopxMeshBridgeOpenedPayload(
  val text: String,
  val replyBeacon: PopopxReverseReplyBeacon? = null,
  val senderPublicKey: ByteArray? = null,
) {
  val senderMeshPublicKeyHex: String?
    get() {
      val key = senderPublicKey ?: return null
      if (key.size != PopopxMeshIdentity.KEY_BYTE_COUNT) return null
      return key.meshHex()
    }

  override fun equals(other: Any?): Boolean =
    other is PopopxMeshBridgeOpenedPayload &&
      other.text == text &&
      other.replyBeacon == replyBeacon &&
      ((other.senderPublicKey == null && senderPublicKey == null) ||
        (other.senderPublicKey != null && senderPublicKey != null &&
          other.senderPublicKey.contentEquals(senderPublicKey)))

  override fun hashCode(): Int {
    var result = text.hashCode()
    result = 31 * result + (replyBeacon?.hashCode() ?: 0)
    result = 31 * result + (senderPublicKey?.contentHashCode() ?: 0)
    return result
  }

  override fun toString(): String =
    "PopopxMeshBridgeOpenedPayload(text=$text, replyBeacon=${replyBeacon?.beaconId}, keyBytes=${senderPublicKey?.size ?: 0})"
}

/**
 * X25519 + HKDF-SHA256 + ChaCha20-Poly1305 as iOS `PopopxMeshBridgeCrypto` writes it:
 * `0x01 || senderPub(32) || nonce(12) || ciphertext || tag(16)`, AAD
 * `"popopx.mesh.bridge.v1" || 0x00 || messageId || 0x00 || senderPub || recipientPub`.
 */
object PopopxMeshBridgeCrypto {
  const val VERSION: Int = 1
  const val SENDER_KEY_BYTES: Int = 32
  const val NONCE_BYTES: Int = 12
  const val TAG_BYTES: Int = 16
  const val HEADER_BYTES: Int = 1 + SENDER_KEY_BYTES
  const val OVERHEAD_BYTES: Int = HEADER_BYTES + NONCE_BYTES + TAG_BYTES
  private const val DOMAIN: String = "popopx.mesh.bridge.v1"

  fun seal(
    messageId: String,
    text: String,
    sender: PopopxMeshIdentity,
    recipientMeshPublicKeyHex: String,
  ): ByteArray? =
    sealWithNonce(messageId, text, sender, recipientMeshPublicKeyHex, randomBytes(NONCE_BYTES))

  internal fun sealWithNonce(
    messageId: String,
    text: String,
    sender: PopopxMeshIdentity,
    recipientMeshPublicKeyHex: String,
    nonce: ByteArray,
  ): ByteArray? {
    if (nonce.size != NONCE_BYTES) return null
    val trimmedId = messageId.trim()
    if (trimmedId.isEmpty()) return null
    val idBytes = trimmedId.encodeToByteArray()
    if (idBytes.size > PopopxMeshBridgeLimits.maxMessageIdBytes) return null
    val recipientRaw = hexDecode(recipientMeshPublicKeyHex, SENDER_KEY_BYTES) ?: return null
    if (recipientRaw.size != SENDER_KEY_BYTES) return null
    val recipientKey = validatedBridgePublicKey(recipientRaw) ?: return null
    val senderPrivate = sender.keyAgreementPrivateKey() ?: return null
    val senderPublic = sender.publicKey
    if (senderPublic.size != SENDER_KEY_BYTES) return null
    val shared = bridgeSharedSecret(senderPrivate, recipientKey) ?: return null
    val plaintext = text.encodeToByteArray()
    if (plaintext.size + OVERHEAD_BYTES > PopopxMeshBridgeLimits.maxCiphertextBytes) return null
    val aad = associatedData(idBytes, senderPublic, recipientRaw)
    val key = deriveKey(shared, aad) ?: return null
    val sealed = chacha20Poly1305Seal(key, nonce, plaintext, aad) ?: return null
    val output = ByteArray(HEADER_BYTES + NONCE_BYTES + sealed.size)
    output[0] = VERSION.toByte()
    senderPublic.copyInto(output, 1)
    nonce.copyInto(output, HEADER_BYTES)
    sealed.copyInto(output, HEADER_BYTES + NONCE_BYTES)
    return if (output.size <= PopopxMeshBridgeLimits.maxCiphertextBytes) output else null
  }

  fun open(
    ciphertext: ByteArray,
    messageId: String,
    recipient: PopopxMeshIdentity,
  ): String? = openEnvelope(ciphertext, messageId, recipient)?.text

  /** Reads the sealed sender key out of the authenticated header without opening the box. */
  fun senderPublicKeyHex(ciphertext: ByteArray): String? {
    if (ciphertext.size < OVERHEAD_BYTES) return null
    if ((ciphertext[0].toInt() and 0xFF) != VERSION) return null
    return ciphertext.copyOfRange(1, 1 + SENDER_KEY_BYTES).meshHex()
  }

  fun encodeInnerPayload(text: String, replyBeacon: PopopxReverseReplyBeacon?): String? {
    val beacon = replyBeacon ?: return text
    if (!beacon.isStructurallyValid) return null
    val beaconJson = PopopxReverseMeshBridgeCodec.encodeReplyBeacon(beacon) ?: return null
    val json = buildString {
      append("{\"reply_beacon\":")
      append(beaconJson)
      append(",\"text\":")
      append(PopopxMeshEnvelope.jsonString(text))
      append('}')
    }.encodeToByteArray()
    if (json.size > PopopxReverseMeshBridgeLimits.MAX_PLAINTEXT_BYTES) return null
    return json.decodeToString()
  }

  fun parseInnerPayload(raw: String): PopopxMeshBridgeOpenedPayload? {
    val fields = JsonFlatReader(raw).readObject()
    if (fields == null || !fields.containsKey("reply_beacon")) {
      return PopopxMeshBridgeOpenedPayload(text = raw)
    }
    val text = (fields["text"] as? JsonValue.Str)?.text ?: return null
    val beacon = PopopxReverseMeshBridgeCodec.decodeReplyBeacon(fields["reply_beacon"]) ?: return null
    return PopopxMeshBridgeOpenedPayload(text = text, replyBeacon = beacon)
  }

  fun sealPayload(
    messageId: String,
    text: String,
    replyBeacon: PopopxReverseReplyBeacon?,
    sender: PopopxMeshIdentity,
    recipientMeshPublicKeyHex: String,
  ): ByteArray? {
    val inner = encodeInnerPayload(text, replyBeacon) ?: return null
    return seal(messageId, inner, sender, recipientMeshPublicKeyHex)
  }

  fun openPayload(
    ciphertext: ByteArray,
    messageId: String,
    recipient: PopopxMeshIdentity,
  ): PopopxMeshBridgeOpenedPayload? {
    val opened = openEnvelope(ciphertext, messageId, recipient) ?: return null
    val payload = parseInnerPayload(opened.text) ?: return null
    return PopopxMeshBridgeOpenedPayload(
      text = payload.text,
      replyBeacon = payload.replyBeacon,
      senderPublicKey = opened.senderPublicKey,
    )
  }

  /**
   * Same open as [open], plus the AEAD-authenticated original sender key from the sealed header.
   * The bridge node never re-seals, so this key is the island's own mesh identity.
   */
  fun openEnvelope(
    ciphertext: ByteArray,
    messageId: String,
    recipient: PopopxMeshIdentity,
  ): PopopxMeshBridgeOpened? {
    val trimmedId = messageId.trim()
    if (trimmedId.isEmpty()) return null
    val idBytes = trimmedId.encodeToByteArray()
    if (idBytes.size > PopopxMeshBridgeLimits.maxMessageIdBytes) return null
    if (ciphertext.size > PopopxMeshBridgeLimits.maxCiphertextBytes) return null
    if (ciphertext.size < OVERHEAD_BYTES) return null
    if ((ciphertext[0].toInt() and 0xFF) != VERSION) return null
    val senderRaw = ciphertext.copyOfRange(1, 1 + SENDER_KEY_BYTES)
    val senderKey = validatedBridgePublicKey(senderRaw) ?: return null
    val nonce = ciphertext.copyOfRange(HEADER_BYTES, HEADER_BYTES + NONCE_BYTES)
    val sealed = ciphertext.copyOfRange(HEADER_BYTES + NONCE_BYTES, ciphertext.size)
    val recipientPrivate = recipient.keyAgreementPrivateKey() ?: return null
    val recipientPublic = recipient.publicKey
    if (recipientPublic.size != SENDER_KEY_BYTES) return null
    val shared = bridgeSharedSecret(recipientPrivate, senderKey) ?: return null
    val aad = associatedData(idBytes, senderRaw, recipientPublic)
    val key = deriveKey(shared, aad) ?: return null
    val plaintext = chacha20Poly1305Open(key, nonce, sealed, aad) ?: return null
    val text = decodeBridgeUtf8Strict(plaintext) ?: return null
    return PopopxMeshBridgeOpened(text = text, senderPublicKey = senderRaw)
  }

  /**
   * iOS CryptoKit refuses the all-zero public encoding and a degenerate shared secret; BouncyCastle
   * accepts them quietly, so both refusals live here, matching PopopxNoiseXX's key agreement rule.
   */
  private fun validatedBridgePublicKey(bytes: ByteArray): X25519PublicKeyParameters? {
    if (bytes.size != SENDER_KEY_BYTES) return null
    var accumulator = 0
    for (byte in bytes) accumulator = accumulator or (byte.toInt() and 0xFF)
    if (accumulator == 0) return null
    return runCatching { X25519PublicKeyParameters(bytes, 0) }.getOrNull()
  }

  private fun bridgeSharedSecret(
    privateKey: X25519PrivateKeyParameters,
    remote: X25519PublicKeyParameters,
  ): ByteArray? {
    val secret = ByteArray(SENDER_KEY_BYTES)
    runCatching { privateKey.generateSecret(remote, secret, 0) }.getOrElse { return null }
    var accumulator = 0
    for (byte in secret) accumulator = accumulator or (byte.toInt() and 0xFF)
    if (accumulator == 0) return null
    return secret
  }

  internal fun sharedSecret(
    sender: PopopxMeshIdentity,
    recipientMeshPublicKeyHex: String,
  ): ByteArray? {
    val recipientRaw = hexDecode(recipientMeshPublicKeyHex, SENDER_KEY_BYTES) ?: return null
    if (recipientRaw.size != SENDER_KEY_BYTES) return null
    val recipientKey = validatedBridgePublicKey(recipientRaw) ?: return null
    val senderPrivate = sender.keyAgreementPrivateKey() ?: return null
    return bridgeSharedSecret(senderPrivate, recipientKey)
  }

  /** HKDF-SHA256, empty salt (32 zero bytes), info = AAD, one 32-byte block. */
  internal fun deriveKey(shared: ByteArray, aad: ByteArray): ByteArray? {
    val prk = hmacSha256(ByteArray(32), shared) ?: return null
    val info = ByteArray(aad.size + 1)
    aad.copyInto(info)
    info[aad.size] = 1
    return hmacSha256(prk, info)
  }

  internal fun associatedData(
    messageIdBytes: ByteArray,
    senderPublicKey: ByteArray,
    recipientPublicKey: ByteArray,
  ): ByteArray {
    val domain = DOMAIN.encodeToByteArray()
    val out = ByteArray(domain.size + 1 + messageIdBytes.size + 1 + senderPublicKey.size + recipientPublicKey.size)
    var cursor = 0
    domain.copyInto(out, cursor)
    cursor += domain.size
    out[cursor++] = 0
    messageIdBytes.copyInto(out, cursor)
    cursor += messageIdBytes.size
    out[cursor++] = 0
    senderPublicKey.copyInto(out, cursor)
    cursor += senderPublicKey.size
    recipientPublicKey.copyInto(out, cursor)
    return out
  }
}

internal fun decodeBridgeUtf8Strict(bytes: ByteArray): String? = try {
  Charsets.UTF_8.newDecoder()
    .onMalformedInput(CodingErrorAction.REPORT)
    .onUnmappableCharacter(CodingErrorAction.REPORT)
    .decode(ByteBuffer.wrap(bytes))
    .toString()
} catch (e: CharacterCodingException) {
  null
}

/** Parses a contact link into the minimal SMP delivery header iOS' `PopopxMeshBridgeHeaderBuilder` builds. */
object PopopxMeshBridgeHeaderBuilder {
  private const val SHORT_LINK_KEY_LENGTH: Int = 43
  private val shortLinkTypes: Set<Char> = setOf('a', 'c', 'g', 'r')

  fun header(forContactLink: String?): PopopxMeshSMPDeliveryHeader? {
    val link = forContactLink?.trim().orEmpty()
    if (link.isEmpty() || link.encodeToByteArray().size > PopopxMeshBridgeLimits.maxHeaderFieldBytes) return null
    smpRelayAddress(link)?.let { relay ->
      val header = PopopxMeshSMPDeliveryHeader(
        relayAddress = relay,
        recipientKey = link,
        queueID = queueID(relay),
      )
      if (header.isValid) return header
    }
    val relay = shortLinkRelayAddress(link) ?: return null
    val header = PopopxMeshSMPDeliveryHeader(
      relayAddress = relay,
      recipientKey = link,
      queueID = null,
    )
    return header.takeIf { it.isValid }
  }

  /**
   * Profile `contactLink` values prefer shortened links without `smp=`. Mirror iOS
   * `PopopxMeshBridgeHeaderBuilder.shortLinkRelayAddress`: validate the short-link shape and return
   * a host-only placeholder relay; the raw short link stays as `recipientKey` so prefix matches work.
   */
  fun shortLinkRelayAddress(forContactLink: String?): String? {
    val link = forContactLink?.trim().orEmpty()
    if (link.isEmpty() || link.encodeToByteArray().size > PopopxMeshBridgeLimits.maxHeaderFieldBytes) return null
    if (link.startsWith("https://")) {
      val afterScheme = link.removePrefix("https://")
      val slash = afterScheme.indexOf('/')
      if (slash < 0) return null
      val host = afterScheme.substring(0, slash)
      if (!isValidShortLinkHost(host)) return null
      val body = afterScheme.substring(slash + 1)
      if (parseShortLinkBody(body) == null) return null
      return "smp://$host"
    }
    if (link.startsWith("popopx:/")) {
      val body = link.removePrefix("popopx:/")
      val parsed = parseShortLinkBody(body) ?: return null
      val query = parsed.query ?: return null
      val host = popopxQueryHost(query) ?: return null
      if (!isValidShortLinkHost(host)) return null
      return "smp://$host"
    }
    return null
  }

  private data class ShortLinkBody(val query: String?)

  private fun parseShortLinkBody(body: String): ShortLinkBody? {
    val hash = body.indexOf('#')
    if (hash < 0) return null
    val typePart = body.substring(0, hash)
    if (typePart.length != 1 || typePart[0] !in shortLinkTypes) return null
    val afterHash = body.substring(hash + 1)
    val question = afterHash.indexOf('?')
    val key = if (question < 0) afterHash else afterHash.substring(0, question)
    val query = if (question < 0) null else afterHash.substring(question + 1)
    if (key.length != SHORT_LINK_KEY_LENGTH || key.any { !isBase64UrlChar(it) }) return null
    return ShortLinkBody(query)
  }

  private fun popopxQueryHost(rawQuery: String): String? {
    for (pair in rawQuery.split('&')) {
      val equals = pair.indexOf('=')
      if (equals < 0 || pair.substring(0, equals) != "h") continue
      val decoded = percentDecodeStrict(pair.substring(equals + 1)) ?: return null
      val comma = decoded.indexOf(',')
      return if (comma < 0) decoded else decoded.substring(0, comma)
    }
    return null
  }

  private fun isValidShortLinkHost(host: String): Boolean {
    if (host.isEmpty() || host.encodeToByteArray().size > 255) return false
    return host.all { char ->
      char in '0'..'9' || char in 'A'..'Z' || char in 'a'..'z' ||
        char == '-' || char == '.' || char == ':' || char == '[' || char == ']' || char == '_'
    }
  }

  private fun isBase64UrlChar(char: Char): Boolean =
    char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' || char == '-' || char == '_'

  fun smpRelayAddress(forContactLink: String?): String? {
    val link = forContactLink?.trim().orEmpty()
    val marker = link.indexOf("smp=")
    if (marker < 0) return null
    val start = marker + 4
    var end = link.length
    for (index in start until link.length) {
      if (link[index] == '&' || link[index] == '#') {
        end = index
        break
      }
    }
    val encoded = link.substring(start, end)
    val decoded = percentDecodeStrict(encoded)?.trim().orEmpty()
    if (!decoded.startsWith("smp://")) return null
    if (decoded.encodeToByteArray().size > PopopxMeshBridgeLimits.maxHeaderFieldBytes) return null
    return decoded
  }

  fun queueID(fromRelayAddress: String?): String? {
    val relay = fromRelayAddress?.trim().orEmpty()
    if (!relay.startsWith("smp://")) return null
    val base = relay.substringBefore('#')
    val noQuery = base.substringBefore('?')
    val rest = noQuery.removePrefix("smp://")
    val slash = rest.indexOf('/')
    if (slash < 0) return null
    val path = rest.substring(slash + 1)
    val last = path.split('/').lastOrNull { it.isNotEmpty() } ?: return null
    val decoded = percentDecodeStrict(last)?.trim().orEmpty()
    if (decoded.isEmpty() || decoded.encodeToByteArray().size > PopopxMeshBridgeLimits.maxHeaderFieldBytes) return null
    return decoded
  }

  /** Swift's `removingPercentEncoding`: `+` stays `+`, malformed escapes or UTF-8 return nil. */
  private fun percentDecodeStrict(value: String): String? {
    if ('%' !in value) return value
    val out = java.io.ByteArrayOutputStream(value.length)
    var index = 0
    while (index < value.length) {
      val char = value[index]
      if (char == '%') {
        if (index + 2 >= value.length) return null
        val high = hexDigit(value[index + 1]) ?: return null
        val low = hexDigit(value[index + 2]) ?: return null
        out.write((high shl 4) or low)
        index += 3
      } else {
        val codePoint = value.codePointAt(index)
        out.write(String(Character.toChars(codePoint)).encodeToByteArray())
        index += Character.charCount(codePoint)
      }
    }
    return decodeBridgeUtf8Strict(out.toByteArray())
  }

  private fun hexDigit(char: Char): Int? = when (char) {
    in '0'..'9' -> char - '0'
    in 'a'..'f' -> char - 'a' + 10
    in 'A'..'F' -> char - 'A' + 10
    else -> null
  }
}

/**
 * `PPXBRG1:` + unpadded base64url of the sorted-key JSON
 * `{"ciphertext":"<base64>","message_id":...,"packet_id":...,"v":1}`, byte-identical to iOS'
 * `PopopxMeshBridgeCarrier.encodedText()`.
 */
class PopopxMeshBridgeCarrier private constructor(
  val v: Int,
  val messageId: String,
  val packetId: String,
  val ciphertext: ByteArray,
  val recipientMeshFingerprint: String? = null,
  val recipientDeliveryRoute: PopopxMeshSMPDeliveryHeader? = null,
) {
  fun encodedText(): String? {
    val json = buildString {
      append("{\"ciphertext\":")
      append(PopopxMeshEnvelope.jsonString(Base64.getEncoder().encodeToString(ciphertext)))
      append(",\"message_id\":")
      append(PopopxMeshEnvelope.jsonString(messageId))
      append(",\"packet_id\":")
      append(PopopxMeshEnvelope.jsonString(packetId))
      recipientDeliveryRoute?.let { route ->
        append(",\"recipient_delivery_route\":{")
        route.queueID?.let {
          append("\"queue_id\":")
          append(PopopxMeshEnvelope.jsonString(it))
          append(',')
        }
        append("\"recipient_key\":")
        append(PopopxMeshEnvelope.jsonString(route.recipientKey))
        append(",\"relay_address\":")
        append(PopopxMeshEnvelope.jsonString(route.relayAddress))
        append('}')
      }
      recipientMeshFingerprint?.let {
        append(",\"recipient_mesh_fp\":")
        append(PopopxMeshEnvelope.jsonString(it))
      }
      append(",\"v\":")
      append(SCHEMA_VERSION)
      append('}')
    }.encodeToByteArray()
    val text = WIRE_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(json)
    return if (text.encodeToByteArray().size <= MAX_ENCODED_TEXT_BYTES) text else null
  }

  override fun equals(other: Any?): Boolean =
    other is PopopxMeshBridgeCarrier &&
      other.v == v &&
      other.messageId == messageId &&
      other.packetId == packetId &&
      other.ciphertext.contentEquals(ciphertext) &&
      other.recipientMeshFingerprint == recipientMeshFingerprint &&
      other.recipientDeliveryRoute == recipientDeliveryRoute

  override fun hashCode(): Int {
    var result = v
    result = 31 * result + messageId.hashCode()
    result = 31 * result + packetId.hashCode()
    result = 31 * result + ciphertext.contentHashCode()
    result = 31 * result + (recipientMeshFingerprint?.hashCode() ?: 0)
    result = 31 * result + (recipientDeliveryRoute?.hashCode() ?: 0)
    return result
  }

  override fun toString(): String =
    "PopopxMeshBridgeCarrier(v=$v, messageId=$messageId, packetId=$packetId, ciphertext=${ciphertext.size}B)"

  companion object {
    const val WIRE_PREFIX: String = "PPXBRG1:"
    const val SCHEMA_VERSION: Int = 1
    const val MAX_ENCODED_TEXT_BYTES: Int = 8192

    fun of(
      messageId: String,
      packetId: String? = null,
      ciphertext: ByteArray,
      recipientMeshFingerprint: String? = null,
      recipientDeliveryRoute: PopopxMeshSMPDeliveryHeader? = null,
    ): PopopxMeshBridgeCarrier? {
      val trimmedMessage = messageId.trim()
      val trimmedPacket = (packetId ?: messageId).trim()
      val fingerprint = recipientMeshFingerprint?.let {
        PopopxReverseMeshBridgeCodec.canonicalMeshPublicKeyHex(it) ?: return null
      }
      if (recipientDeliveryRoute != null && !recipientDeliveryRoute.isValid) return null
      if (trimmedMessage.isEmpty() ||
        trimmedMessage.encodeToByteArray().size > PopopxMeshBridgeLimits.maxMessageIdBytes
      ) return null
      if (trimmedPacket.isEmpty() ||
        trimmedPacket.encodeToByteArray().size > PopopxMeshBridgeLimits.maxPacketIdBytes
      ) return null
      if (ciphertext.isEmpty() || ciphertext.size > PopopxMeshBridgeLimits.maxCiphertextBytes) return null
      return PopopxMeshBridgeCarrier(
        SCHEMA_VERSION,
        trimmedMessage,
        trimmedPacket,
        ciphertext.copyOf(),
        fingerprint,
        recipientDeliveryRoute,
      )
    }

    fun of(envelope: PopopxMeshBridgeEnvelope): PopopxMeshBridgeCarrier? =
      of(
        envelope.messageId,
        envelope.packetId,
        envelope.ciphertext,
        recipientMeshFingerprint = envelope.recipientMeshFingerprint,
        recipientDeliveryRoute = envelope.smpHeader,
      )

    fun decode(text: String): PopopxMeshBridgeCarrier? {
      if (text.encodeToByteArray().size > MAX_ENCODED_TEXT_BYTES) return null
      if (!text.startsWith(WIRE_PREFIX)) return null
      val encoded = text.substring(WIRE_PREFIX.length)
      val data = decodeBase64UrlStrict(encoded) ?: return null
      val json = decodeBridgeUtf8Strict(data) ?: return null
      val fields = JsonFlatReader(json, rejectDuplicateKeys = true).readObject() ?: return null
      val version = when (val value = fields["v"]) {
        null, is JsonValue.Null -> 0
        is JsonValue.Num -> PopopxMeshEnvelope.signedInt(value.literal) ?: return null
        else -> return null
      }
      if (version != SCHEMA_VERSION) return null
      val messageId = (fields["message_id"] as? JsonValue.Str)?.text ?: return null
      val packetId = when (val value = fields["packet_id"]) {
        null, is JsonValue.Null -> messageId
        is JsonValue.Str -> value.text
        else -> return null
      }
      val ciphertextRaw = (fields["ciphertext"] as? JsonValue.Str)?.text ?: return null
      val ciphertext = decodeBase64Strict(ciphertextRaw) ?: return null
      val fingerprint = when (val value = fields["recipient_mesh_fp"]) {
        null, is JsonValue.Null -> null
        is JsonValue.Str -> value.text
        else -> return null
      }
      val route = when (val value = fields["recipient_delivery_route"]) {
        null, is JsonValue.Null -> null
        is JsonValue.Obj -> decodeDeliveryRoute(value.fields) ?: return null
        else -> return null
      }
      return of(
        messageId,
        packetId,
        ciphertext,
        recipientMeshFingerprint = fingerprint,
        recipientDeliveryRoute = route,
      )
    }

    private fun decodeDeliveryRoute(fields: Map<String, JsonValue>): PopopxMeshSMPDeliveryHeader? {
      val relay = (fields["relay_address"] as? JsonValue.Str)?.text ?: return null
      val recipient = (fields["recipient_key"] as? JsonValue.Str)?.text ?: return null
      val queue = when (val q = fields["queue_id"]) {
        null, is JsonValue.Null -> null
        is JsonValue.Str -> q.text
        else -> return null
      }
      val header = PopopxMeshSMPDeliveryHeader(relay, recipient, queue)
      return header.takeIf { it.isValid }
    }

    private fun decodeBase64UrlStrict(text: String): ByteArray? {
      if (text.isEmpty()) return null
      for (char in text) {
        val valid = char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' || char == '-' || char == '_'
        if (!valid) return null
      }
      var base64 = text.replace('-', '+').replace('_', '/')
      val remainder = base64.length % 4
      if (remainder == 1) return null
      if (remainder > 0) base64 += "=".repeat(4 - remainder)
      return runCatching { Base64.getDecoder().decode(base64) }.getOrNull()
    }

    private fun decodeBase64Strict(text: String): ByteArray? {
      if (text.isEmpty() || text.length % 4 != 0) return null
      var padding = 0
      for (char in text) {
        val isBase64 = char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' || char == '+' || char == '/'
        if (char == '=') {
          padding += 1
          if (padding > 2) return null
        } else if (!isBase64) {
          return null
        } else if (padding > 0) {
          return null
        }
      }
      return runCatching { Base64.getDecoder().decode(text) }.getOrNull()
    }
  }
}

/**
 * `PPXBRG1_ACK:` + unpadded base64url of the sorted-key JSON
 * `{"acked_message_id":"<id>","v":1}` (and decodes iOS' raw UTF-8 JSON payload form).
 * The remote receiver sends it back through the carrier's `reply_beacon`; the relay hands it to
 * the island over Bluetooth.
 */
class PopopxMeshBridgeAck private constructor(
  val v: Int,
  val ackedMessageId: String,
) {
  fun encodedText(): String? {
    val json = buildString {
      append("{\"acked_message_id\":")
      append(PopopxMeshEnvelope.jsonString(ackedMessageId))
      append(",\"v\":")
      append(SCHEMA_VERSION)
      append('}')
    }.encodeToByteArray()
    val text = WIRE_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(json)
    return if (text.encodeToByteArray().size <= MAX_ENCODED_TEXT_BYTES) text else null
  }

  override fun equals(other: Any?): Boolean =
    other is PopopxMeshBridgeAck &&
      other.v == v &&
      other.ackedMessageId == ackedMessageId

  override fun hashCode(): Int = 31 * v + ackedMessageId.hashCode()

  override fun toString(): String =
    "PopopxMeshBridgeAck(v=$v, ackedMessageId=$ackedMessageId)"

  companion object {
    const val WIRE_PREFIX: String = "PPXBRG1_ACK:"
    const val SCHEMA_VERSION: Int = 1
    const val MAX_ENCODED_TEXT_BYTES: Int = PopopxReverseMeshBridgeLimits.MAX_ACK_TEXT_BYTES

    fun of(ackedMessageId: String): PopopxMeshBridgeAck? {
      val trimmedMessage = ackedMessageId.trim()
      if (!PopopxReverseMeshBridgeCodec.isValidMessageId(trimmedMessage)) return null
      return PopopxMeshBridgeAck(SCHEMA_VERSION, trimmedMessage)
    }

    fun decode(text: String): PopopxMeshBridgeAck? {
      if (text.encodeToByteArray().size > MAX_ENCODED_TEXT_BYTES) return null
      if (!text.startsWith(WIRE_PREFIX)) return null
      val payload = text.substring(WIRE_PREFIX.length)
      val json = if (payload.startsWith("{")) {
        payload
      } else {
        val data = PopopxReverseMeshBridgeCodec.decodeBase64UrlStrict(payload) ?: return null
        if (Base64.getUrlEncoder().withoutPadding().encodeToString(data) != payload) return null
        decodeBridgeUtf8Strict(data) ?: return null
      }
      val fields = JsonFlatReader(json, rejectDuplicateKeys = true).readObject() ?: return null
      val version = when (val value = fields["v"]) {
        null, is JsonValue.Null -> 0
        is JsonValue.Num -> PopopxMeshEnvelope.signedInt(value.literal) ?: return null
        else -> return null
      }
      if (version != SCHEMA_VERSION) return null
      val ackedMessageId = (fields["acked_message_id"] as? JsonValue.Str)?.text ?: return null
      return of(ackedMessageId)
    }
  }
}
