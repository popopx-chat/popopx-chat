package chat.popopx.meshtastic

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.ParametersWithIV
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.security.SecureRandom
import java.util.UUID

class MeshtasticLocalIdentity(
  val privateKey: ByteArray,
  val publicKey: ByteArray,
) {
  init {
    require(privateKey.size == 32) { "X25519 private key must be 32 bytes" }
    require(publicKey.size == 32) { "X25519 public key must be 32 bytes" }
  }

  val publicKeyHex: String get() = MeshtasticBytes.bytesToHex(publicKey)
  val privateKeyHex: String get() = MeshtasticBytes.bytesToHex(privateKey)

  companion object {
    fun generate(random: SecureRandom = SecureRandom()): MeshtasticLocalIdentity {
      val privateKey = X25519PrivateKeyParameters(random)
      return MeshtasticLocalIdentity(privateKey.encoded, privateKey.generatePublicKey().encoded)
    }

    fun fromPrivateKeyHex(hex: String): MeshtasticLocalIdentity? {
      val private = MeshtasticBytes.hexToBytesOrNull(hex) ?: return null
      if (private.size != 32) return null
      return try {
        val key = X25519PrivateKeyParameters(private, 0)
        MeshtasticLocalIdentity(private, key.generatePublicKey().encoded)
      } catch (_: Exception) {
        null
      }
    }
  }
}

object MeshtasticCrypto {
  private const val KEY_BYTES = 32
  private const val NONCE_BYTES = 12
  private const val TAG_BITS = 128
  private val INFO_SALT = "popopx-meshtastic-e2e-v1".encodeToByteArray()
  private val INFO_PREFIX = "popopx-meshtastic-direct-key".encodeToByteArray()
  private val CROSS_TRANSPORT_INFO_PREFIX = "popopx-cross-transport-e2e-key".encodeToByteArray()

  fun deriveSessionKey(local: MeshtasticLocalIdentity, peerPublicKey: ByteArray): ByteArray? =
    deriveSessionKey(local, peerPublicKey, INFO_PREFIX)

  fun deriveCrossTransportSessionKey(
    local: MeshtasticLocalIdentity,
    peerPublicKey: ByteArray,
  ): ByteArray? = deriveSessionKey(local, peerPublicKey, CROSS_TRANSPORT_INFO_PREFIX)

  private fun deriveSessionKey(
    local: MeshtasticLocalIdentity,
    peerPublicKey: ByteArray,
    infoPrefix: ByteArray,
  ): ByteArray? {
    if (peerPublicKey.size != 32) return null
    if (peerPublicKey.all { it == 0.toByte() }) return null
    return try {
      val peer = X25519PublicKeyParameters(peerPublicKey, 0)
      val agreement = X25519Agreement()
      agreement.init(X25519PrivateKeyParameters(local.privateKey, 0))
      val shared = ByteArray(agreement.agreementSize)
      agreement.calculateAgreement(peer, shared, 0)
      if (shared.all { it == 0.toByte() }) return null
      val low = if (compareBytes(local.publicKey, peerPublicKey) <= 0) local.publicKey else peerPublicKey
      val high = if (low === local.publicKey) peerPublicKey else local.publicKey
      val info = infoPrefix + low + high
      hkdfSha256(ikm = shared, salt = INFO_SALT, info = info, outputLength = KEY_BYTES)
    } catch (_: Exception) {
      null
    }
  }

  fun seal(
    local: MeshtasticLocalIdentity,
    peerPublicKey: ByteArray,
    uuid16: ByteArray,
    aad: ByteArray,
    plaintext: ByteArray,
  ): ByteArray? {
    val key = deriveSessionKey(local, peerPublicKey) ?: return null
    return sealWithKey(key, uuid16, aad, plaintext)
  }

  fun open(
    local: MeshtasticLocalIdentity,
    peerPublicKey: ByteArray,
    uuid16: ByteArray,
    aad: ByteArray,
    ciphertext: ByteArray,
  ): ByteArray? {
    val key = deriveSessionKey(local, peerPublicKey) ?: return null
    return openWithKey(key, uuid16, aad, ciphertext)
  }

  fun sealCrossTransport(
    local: MeshtasticLocalIdentity,
    peerPublicKey: ByteArray,
    uuid16: ByteArray,
    aad: ByteArray,
    plaintext: ByteArray,
  ): ByteArray? {
    val key = deriveCrossTransportSessionKey(local, peerPublicKey) ?: return null
    return sealWithKey(key, uuid16, aad, plaintext)
  }

  fun openCrossTransport(
    local: MeshtasticLocalIdentity,
    peerPublicKey: ByteArray,
    uuid16: ByteArray,
    aad: ByteArray,
    ciphertext: ByteArray,
  ): ByteArray? {
    val key = deriveCrossTransportSessionKey(local, peerPublicKey) ?: return null
    return openWithKey(key, uuid16, aad, ciphertext)
  }

  private fun sealWithKey(
    key: ByteArray,
    uuid16: ByteArray,
    aad: ByteArray,
    plaintext: ByteArray,
  ): ByteArray? {
    if (uuid16.size != 16) {
      key.fill(0)
      return null
    }
    return try {
      val cipher = ChaCha20Poly1305()
      cipher.init(true, AEADParameters(KeyParameter(key), TAG_BITS, nonceFromUuid(uuid16), aad))
      val out = ByteArray(cipher.getOutputSize(plaintext.size))
      var offset = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
      offset += cipher.doFinal(out, offset)
      out.copyOf(offset)
    } catch (_: Exception) {
      null
    } finally {
      key.fill(0)
    }
  }

  private fun openWithKey(
    key: ByteArray,
    uuid16: ByteArray,
    aad: ByteArray,
    ciphertext: ByteArray,
  ): ByteArray? {
    if (uuid16.size != 16) {
      key.fill(0)
      return null
    }
    return try {
      val cipher = ChaCha20Poly1305()
      cipher.init(false, AEADParameters(KeyParameter(key), TAG_BITS, nonceFromUuid(uuid16), aad))
      val out = ByteArray(cipher.getOutputSize(ciphertext.size))
      var offset = cipher.processBytes(ciphertext, 0, ciphertext.size, out, 0)
      offset += cipher.doFinal(out, offset)
      out.copyOf(offset)
    } catch (_: Exception) {
      null
    } finally {
      key.fill(0)
    }
  }

  fun nonceFromUuid(uuid16: ByteArray): ByteArray {
    require(uuid16.size >= NONCE_BYTES)
    return uuid16.copyOfRange(0, NONCE_BYTES)
  }

  private fun compareBytes(a: ByteArray, b: ByteArray): Int {
    val n = minOf(a.size, b.size)
    for (i in 0 until n) {
      val ai = a[i].toInt() and 0xFF
      val bi = b[i].toInt() and 0xFF
      if (ai != bi) return ai - bi
    }
    return a.size - b.size
  }

  private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, outputLength: Int): ByteArray {
    val prk = hmacSha256(salt, ikm)
    val okm = ByteArray(outputLength)
    var t = ByteArray(0)
    var counter = 1
    var offset = 0
    while (offset < outputLength) {
      val mac = org.bouncycastle.crypto.macs.HMac(SHA256Digest())
      mac.init(KeyParameter(prk))
      mac.update(t, 0, t.size)
      mac.update(info, 0, info.size)
      mac.update(counter.toByte())
      val next = ByteArray(mac.macSize)
      mac.doFinal(next, 0)
      t = next
      val copyLen = minOf(next.size, outputLength - offset)
      next.copyInto(okm, offset, 0, copyLen)
      offset += copyLen
      counter++
    }
    prk.fill(0)
    t.fill(0)
    return okm
  }

  private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
    val mac = HMac(SHA256Digest())
    mac.init(KeyParameter(key))
    mac.update(data, 0, data.size)
    val out = ByteArray(mac.macSize)
    mac.doFinal(out, 0)
    return out
  }

  fun sha256(data: ByteArray): ByteArray {
    val digest = SHA256Digest()
    digest.update(data, 0, data.size)
    val out = ByteArray(digest.digestSize)
    digest.doFinal(out, 0)
    return out
  }
}

object MeshtasticBytes {
  private val HEX = "0123456789abcdef".toCharArray()

  fun bytesToHex(bytes: ByteArray): String {
    val chars = CharArray(bytes.size * 2)
    for (i in bytes.indices) {
      val v = bytes[i].toInt() and 0xFF
      chars[i * 2] = HEX[v ushr 4]
      chars[i * 2 + 1] = HEX[v and 0x0F]
    }
    return String(chars)
  }

  fun hexToBytesOrNull(hex: String): ByteArray? {
    val clean = hex.trim()
    if (clean.length % 2 != 0) return null
    val out = ByteArray(clean.length / 2)
    for (i in out.indices) {
      val hi = Character.digit(clean[i * 2], 16)
      val lo = Character.digit(clean[i * 2 + 1], 16)
      if (hi < 0 || lo < 0) return null
      out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
  }

  fun uuid16FromMessageId(messageId: String): ByteArray {
    return try {
      val uuid = UUID.fromString(messageId.trim())
      val buf = java.nio.ByteBuffer.allocate(16)
      buf.putLong(uuid.mostSignificantBits)
      buf.putLong(uuid.leastSignificantBits)
      buf.array()
    } catch (_: Exception) {
      MeshtasticCrypto.sha256(messageId.encodeToByteArray()).copyOf(16)
    }
  }

  fun uuid16ToHex(uuid: ByteArray): String = bytesToHex(uuid)

  fun uuidStringFromBytes16(uuid: ByteArray): String? {
    if (uuid.size != 16) return null
    val buffer = java.nio.ByteBuffer.wrap(uuid)
    return UUID(buffer.long, buffer.long).toString().lowercase()
  }

  fun putUInt32BE(out: ByteArray, offset: Int, value: Long) {
    out[offset] = ((value ushr 24) and 0xFF).toByte()
    out[offset + 1] = ((value ushr 16) and 0xFF).toByte()
    out[offset + 2] = ((value ushr 8) and 0xFF).toByte()
    out[offset + 3] = (value and 0xFF).toByte()
  }

  fun readUInt32BE(data: ByteArray, offset: Int): Long {
    return ((data[offset].toLong() and 0xFF) shl 24) or
      ((data[offset + 1].toLong() and 0xFF) shl 16) or
      ((data[offset + 2].toLong() and 0xFF) shl 8) or
      (data[offset + 3].toLong() and 0xFF)
  }

  fun putUInt64BE(out: ByteArray, offset: Int, value: Long) {
    for (i in 0 until 8) {
      out[offset + i] = ((value ushr ((7 - i) * 8)) and 0xFF).toByte()
    }
  }

  fun readUInt64BE(data: ByteArray, offset: Int): Long {
    var value = 0L
    for (i in 0 until 8) {
      value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
    }
    return value
  }
}

data class MeshtasticDecodedDirectMessage(
  val msgUuid: ByteArray,
  val sourceNodeId: Long,
  val targetNodeId: Long,
  val plaintext: String,
  val rawEnvelope: ByteArray,
) {
  override fun equals(other: Any?): Boolean =
    other is MeshtasticDecodedDirectMessage && msgUuid.contentEquals(other.msgUuid) &&
      sourceNodeId == other.sourceNodeId && targetNodeId == other.targetNodeId &&
      plaintext == other.plaintext && rawEnvelope.contentEquals(other.rawEnvelope)

  override fun hashCode(): Int {
    var result = msgUuid.contentHashCode()
    result = 31 * result + sourceNodeId.hashCode()
    result = 31 * result + targetNodeId.hashCode()
    result = 31 * result + plaintext.hashCode()
    result = 31 * result + rawEnvelope.contentHashCode()
    return result
  }
}

object MeshtasticDirectMessageCodec {
  const val MAGIC: Int = 0x51
  const val HEADER_BYTES: Int = 25
  private const val OVERHEAD_BYTES = HEADER_BYTES + 16

  fun encode(
    identity: MeshtasticLocalIdentity,
    peerPublicKey: ByteArray,
    msgUuid: ByteArray,
    sourceNodeId: Long,
    targetNodeId: Long,
    text: String,
  ): ByteArray? {
    if (msgUuid.size != 16) return null
    val plaintext = text.encodeToByteArray()
    if (plaintext.isEmpty() || plaintext.size > MeshtasticLimits.MAX_TEXT_UTF8_BYTES) return null
    if (HEADER_BYTES + plaintext.size + 16 > MeshtasticLimits.MAX_LORA_SINGLE_PACKET_BYTES) return null
    val header = ByteArray(HEADER_BYTES)
    header[0] = MAGIC.toByte()
    msgUuid.copyInto(header, 1, 0, 16)
    MeshtasticBytes.putUInt32BE(header, 17, sourceNodeId)
    MeshtasticBytes.putUInt32BE(header, 21, targetNodeId)
    val sealed = MeshtasticCrypto.seal(identity, peerPublicKey, msgUuid, header, plaintext) ?: return null
    val envelope = header + sealed
    if (envelope.size > MeshtasticLimits.MAX_LORA_SINGLE_PACKET_BYTES) return null
    return envelope
  }

  fun decode(
    identity: MeshtasticLocalIdentity,
    peerPublicKey: ByteArray,
    envelope: ByteArray,
  ): MeshtasticDecodedDirectMessage? {
    if (envelope.size < OVERHEAD_BYTES) return null
    if (envelope.size > MeshtasticLimits.MAX_LORA_SINGLE_PACKET_BYTES) return null
    if ((envelope[0].toInt() and 0xFF) != MAGIC) return null
    val uuid = envelope.copyOfRange(1, 17)
    val source = MeshtasticBytes.readUInt32BE(envelope, 17)
    val target = MeshtasticBytes.readUInt32BE(envelope, 21)
    val header = envelope.copyOfRange(0, HEADER_BYTES)
    val sealed = envelope.copyOfRange(HEADER_BYTES, envelope.size)
    val plaintext = MeshtasticCrypto.open(identity, peerPublicKey, uuid, header, sealed) ?: return null
    if (plaintext.isEmpty() || plaintext.size > MeshtasticLimits.MAX_TEXT_UTF8_BYTES) return null
    val text = try {
      plaintext.decodeToString(throwOnInvalidSequence = true)
    } catch (_: Exception) {
      return null
    }
    return MeshtasticDecodedDirectMessage(uuid, source, target, text, envelope)
  }

  fun encryptedSizeForPlaintext(plaintextBytes: Int): Int = HEADER_BYTES + plaintextBytes + 16
}
