package chat.popopx.meshtastic.hardware

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.math.BigInteger
import java.security.SecureRandom

object PopopxPairErrors {
  const val OK = 0
  const val ARG = -1
  const val BUFFER = -2
  const val FORMAT = -3
  const val AUTH = -4
  const val EXPIRED = -5
  const val CODE = -6
  const val NOT_FOUND = -7
  const val FULL = -8
  const val STORAGE = -9
  const val CRYPTO = -10
  const val STATE = -11
  const val UNPAIRED = -12
}

class PopopxPairException(val code: Int, message: String) : Exception(message)

object PopopxPairLimits {
  const val MAX_ID = 64
  const val MAX_FRIENDS = 8
  const val NONCE_LEN = 16
  const val CODE_MOD = 1_000_000
  const val CODE_LEN = 6
  const val CAP_BLE = 0x01
  const val CAP_SMP = 0x02
  const val CAP_LORA = 0x04
  const val CAP_ALL = 0x07
  const val URI_PREFIX = "popopx://pair?v=1&p="
  const val URI_MAX = 512
  const val PACKET_MAX = 320
  const val CHANNEL_VERSION = 0x01
  const val CHANNEL_OVERHEAD = 61
  const val CHANNEL_MAX_PLAINTEXT = 4096
  const val PROVISION_MAX = 2400
  const val SMP_HOST_MAX = 128
  const val RELAY_MAX = 512
  const val QUEUE_MAX = 512
  const val RECIPIENT_FP_MAX = 64
  const val STORE_RECORD_MAX = 138
  const val STORE_MAX = 5 + MAX_FRIENDS * STORE_RECORD_MAX + 4
}

private const val QR_MAGIC = "PXQ1"
private const val HELLO_MAGIC = "PXH1"
private const val ACK_MAGIC = "PXA1"
private const val STORE_MAGIC = "PPFS"
private const val PROVISION_MAGIC = "PPV1"
private const val QR_DOMAIN = "popopx.pair.qr.v1"
private const val HELLO_DOMAIN = "popopx.pair.hello.v1"
private const val ACK_DOMAIN = "popopx.pair.ack.v1"
private const val CHANNEL_DOMAIN = "popopx.pair.channel.v1"
private const val ED_SEED_DOMAIN = "popopx.pair.ed25519.seed.v1"

private const val B64URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

private val LITTLE_ENDIAN_L = byteArrayOf(
  0xed.toByte(), 0xd3.toByte(), 0xf5.toByte(), 0x5c, 0x1a, 0x63, 0x12, 0x58,
  0xd6.toByte(), 0x9c.toByte(), 0xf7.toByte(), 0xa2.toByte(), 0xde.toByte(), 0xf9.toByte(), 0xde.toByte(), 0x14,
  0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
  0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x10,
)

internal fun popopxPairFail(code: Int, message: String): Nothing = throw PopopxPairException(code, message)

internal fun popopxPairIsZero(bytes: ByteArray): Boolean {
  var acc = 0
  for (b in bytes) acc = acc or (b.toInt() and 0xff)
  return acc == 0
}

internal object PopopxPairBytes {
  fun hmacedSha256(key: ByteArray, message: ByteArray): ByteArray {
    val mac = HMac(SHA256Digest())
    mac.init(KeyParameter(key))
    mac.update(message, 0, message.size)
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

  fun x25519Public(privateKey: ByteArray): ByteArray =
    X25519PrivateKeyParameters(privateKey, 0).generatePublicKey().encoded

  fun x25519Shared(privateKey: ByteArray, publicKey: ByteArray): ByteArray? {
    return try {
      val agreement = X25519Agreement()
      agreement.init(X25519PrivateKeyParameters(privateKey, 0))
      val shared = ByteArray(agreement.agreementSize)
      agreement.calculateAgreement(X25519PublicKeyParameters(publicKey, 0), shared, 0)
      if (popopxPairIsZero(shared)) null else shared
    } catch (_: Exception) {
      null
    }
  }
}

class PopopxPairRandom(private val random: SecureRandom = SecureRandom()) {
  fun nextBytes(count: Int): ByteArray = ByteArray(count).also { random.nextBytes(it) }
}

object PopopxPairEd25519 {
  private val p = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
  private val d = BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(p)).mod(p)
  private val two = BigInteger.valueOf(2)
  private val sqrtM1 = two.modPow(p.subtract(BigInteger.ONE).shiftRight(2), p)
  private val sqrtExp = p.add(BigInteger.valueOf(3)).shiftRight(3)
  private val l = littleEndianToBigInteger(LITTLE_ENDIAN_L)

  private data class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

  private val identity = Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

  private fun littleEndianToBigInteger(bytes: ByteArray): BigInteger =
    BigInteger(1, bytes.reversedArray())

  private fun mod(bytes: ByteArray, clearTopBit: Boolean): BigInteger {
    val copy = bytes.copyOf()
    if (clearTopBit) copy[copy.lastIndex] = (copy[copy.lastIndex].toInt() and 0x7f).toByte()
    return littleEndianToBigInteger(copy)
  }

  private fun add(a: Point, b: Point): Point {
    val aa = (a.y.subtract(a.x)).multiply(b.y.subtract(b.x)).mod(p)
    val bb = (a.y.add(a.x)).multiply(b.y.add(b.x)).mod(p)
    val cc = a.t.multiply(two).multiply(d).multiply(b.t).mod(p)
    val dd = a.z.multiply(two).multiply(b.z).mod(p)
    val e = bb.subtract(aa).mod(p)
    val f = dd.subtract(cc).mod(p)
    val g = dd.add(cc).mod(p)
    val h = bb.add(aa).mod(p)
    return Point(e.multiply(f).mod(p), g.multiply(h).mod(p), f.multiply(g).mod(p), e.multiply(h).mod(p))
  }

  private fun scalarMultiply(base: Point, scalar: BigInteger): Point {
    var result = identity
    var addend = base
    var k = scalar
    while (k.signum() > 0) {
      if (k.testBit(0)) result = add(result, addend)
      addend = add(addend, addend)
      k = k.shiftRight(1)
    }
    return result
  }

  private fun isIdentity(point: Point): Boolean =
    point.x.mod(p).signum() == 0 && point.y.subtract(point.z).mod(p).signum() == 0

  private fun unpackCurvePoint(pk: ByteArray): Point? {
    if (pk.size != 32) return null
    val sign = (pk[31].toInt() and 0xff) ushr 7
    val y = mod(pk, clearTopBit = true)
    val y2 = y.multiply(y).mod(p)
    val num = y2.subtract(BigInteger.ONE).mod(p)
    val den = d.multiply(y2).add(BigInteger.ONE).mod(p)
    if (den.signum() == 0) return null
    val ratio = num.multiply(den.modInverse(p)).mod(p)
    var x = ratio.modPow(sqrtExp, p)
    if (x.multiply(x).mod(p).multiply(den).mod(p) != num) {
      x = x.multiply(sqrtM1).mod(p)
      if (x.multiply(x).mod(p).multiply(den).mod(p) != num) return null
    }
    val parity = if (x.testBit(0)) 1 else 0
    if (parity == sign) {
      if (x.signum() != 0) x = p.subtract(x)
    }
    return Point(x, y, BigInteger.ONE, x.multiply(y).mod(p))
  }

  fun isEligiblePublicKey(pk: ByteArray): Boolean {
    if (pk.size != 32) return false
    if ((pk[31].toInt() and 0xff and 0x7f) == 0x7f &&
      (1..30).all { (pk[it].toInt() and 0xff) == 0xff } &&
      (pk[0].toInt() and 0xff) >= 0xed
    ) {
      return false
    }
    if ((pk[0].toInt() and 0xff) == 1 && ((pk[31].toInt() and 0xff) and 0x7f) == 0 &&
      (1..30).all { (pk[it].toInt() and 0xff) == 0 }
    ) {
      return false
    }
    val point = unpackCurvePoint(pk) ?: return false
    var eight = point
    repeat(3) { eight = add(eight, eight) }
    if (isIdentity(eight)) return false
    val primeOrder = scalarMultiply(point, l)
    return isIdentity(primeOrder)
  }

  fun isCanonicalScalar(signature: ByteArray): Boolean {
    if (signature.size != 64) return false
    val offset = 32
    for (i in 31 downTo 0) {
      val a = signature[offset + i].toInt() and 0xff
      val b = LITTLE_ENDIAN_L[i].toInt() and 0xff
      if (a < b) return true
      if (a > b) return false
    }
    return false
  }

  fun sign(seed: ByteArray, message: ByteArray): ByteArray {
    return try {
      val signer = Ed25519Signer()
      signer.init(true, Ed25519PrivateKeyParameters(seed, 0))
      signer.update(message, 0, message.size)
      signer.generateSignature()
    } catch (_: Exception) {
      popopxPairFail(PopopxPairErrors.CRYPTO, "ed25519 sign failed")
    }
  }

  fun publicKey(seed: ByteArray): ByteArray =
    Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().encoded

  fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
    if (publicKey.size != 32 || signature.size != 64) return false
    if (popopxPairIsZero(publicKey) || popopxPairIsZero(signature)) return false
    if (!isCanonicalScalar(signature)) return false
    if (!isEligiblePublicKey(publicKey)) return false
    return try {
      val verifier = Ed25519Signer()
      verifier.init(false, org.bouncycastle.crypto.params.Ed25519PublicKeyParameters(publicKey, 0))
      verifier.update(message, 0, message.size)
      verifier.verifySignature(signature)
    } catch (_: Exception) {
      false
    }
  }
}

data class PopopxPairIdentity(
  val id: String,
  val x25519Private: ByteArray,
  val x25519Public: ByteArray,
  val ed25519Seed: ByteArray,
  val ed25519Public: ByteArray,
) {
  fun isValid(): Boolean =
    PopopxPairProtocol.isValidId(id) &&
      x25519Private.size == 32 && x25519Public.size == 32 &&
      ed25519Seed.size == 32 && ed25519Public.size == 32 &&
      !popopxPairIsZero(x25519Private) && !popopxPairIsZero(x25519Public) &&
      !popopxPairIsZero(ed25519Seed) && !popopxPairIsZero(ed25519Public)
}

data class PopopxPairQr(
  val version: Int,
  val caps: Int,
  val nodeId: String,
  val issuedMs: ULong,
  val expiresMs: ULong,
  val code: Long,
  val nodeX25519: ByteArray,
  val nodeEd25519: ByteArray,
  val nonce: ByteArray,
  val signature: ByteArray,
)

data class PopopxPairHello(
  val version: Int,
  val phoneId: String,
  val code: Long,
  val timestampMs: ULong,
  val nodeNonce: ByteArray,
  val phoneNonce: ByteArray,
  val phoneX25519: ByteArray,
  val phoneEd25519: ByteArray,
  val signature: ByteArray,
)

data class PopopxPairFriend(
  val friendId: String,
  val x25519Pub: ByteArray,
  val ed25519Pub: ByteArray,
  val caps: Int,
  val pairedAtMs: ULong,
)

data class PopopxPairSmpConfig(
  val host: String,
  val port: Int,
  val relayAddress: String,
  val queueId: String,
  val recipientFp: String,
  val recipientKey: ByteArray,
)

data class PopopxPairXftpConfig(
  val relayAddress: String,
  val queueId: String,
  val recipientKey: ByteArray,
)

data class PopopxPairProvision(
  val smp: PopopxPairSmpConfig? = null,
  val xftp: PopopxPairXftpConfig? = null,
)

class PopopxPairWriter(private val capacity: Int = Int.MAX_VALUE) {
  private var buffer = ByteArray(minOf(capacity, 512).coerceAtLeast(16))
  private var size = 0
  var overflowed: Boolean = false
    private set

  private fun ensure(extra: Int) {
    if (overflowed) return
    if (size + extra > capacity) {
      overflowed = true
      return
    }
    if (size + extra > buffer.size) {
      var next = buffer.size
      while (next < size + extra) next = next * 2
      buffer = buffer.copyOf(next)
    }
  }

  fun u8(value: Int) {
    ensure(1)
    if (overflowed) return
    buffer[size++] = (value and 0xff).toByte()
  }

  fun u16(value: Int) {
    u8(value ushr 8)
    u8(value)
  }

  fun u32(value: Long) {
    u8((value ushr 24).toInt())
    u8((value ushr 16).toInt())
    u8((value ushr 8).toInt())
    u8(value.toInt())
  }

  fun u64(value: ULong) {
    u8((value shr 56).toInt())
    u8((value shr 48).toInt())
    u8((value shr 40).toInt())
    u8((value shr 32).toInt())
    u8((value shr 24).toInt())
    u8((value shr 16).toInt())
    u8((value shr 8).toInt())
    u8(value.toInt())
  }

  fun bytes(data: ByteArray) {
    ensure(data.size)
    if (overflowed) return
    data.copyInto(buffer, size)
    size += data.size
  }

  fun toByteArray(): ByteArray = buffer.copyOf(size)
}

class PopopxPairReader(private val data: ByteArray, private val length: Int = data.size) {
  var position: Int = 0
    private set
  var failed: Boolean = false
    private set

  private fun take(count: Int): Int {
    if (failed) return 0
    if (count < 0 || count > length - position) {
      failed = true
      return 0
    }
    val start = position
    position += count
    return start
  }

  fun u8(): Int {
    val start = take(1)
    if (failed) return 0
    return data[start].toInt() and 0xff
  }

  fun u16(): Int {
    val hi = u8()
    val lo = u8()
    return (hi shl 8) or lo
  }

  fun u32(): Long {
    val a = u8().toLong()
    val b = u8().toLong()
    val c = u8().toLong()
    val d = u8().toLong()
    return (a shl 24) or (b shl 16) or (c shl 8) or d
  }

  fun u64(): ULong {
    var value = 0UL
    repeat(8) { value = (value shl 8) or u8().toULong() }
    return value
  }

  fun bytes(count: Int): ByteArray {
    val start = take(count)
    if (failed) return ByteArray(count)
    return data.copyOfRange(start, start + count)
  }

  fun skip(count: Int) {
    take(count)
  }
}

object PopopxPairProtocol {
  private val random = PopopxPairRandom()

  fun isValidId(id: String): Boolean {
    if (id.isEmpty() || id.length > PopopxPairLimits.MAX_ID) return false
    return id.all { it.code in 0x21..0x7e }
  }

  private fun isValidCaps(caps: Int): Boolean {
    val masked = caps and 0xff
    return masked != 0 && (masked and PopopxPairLimits.CAP_ALL.inv()) == 0 && caps == masked
  }

  fun identityInit(id: String, x25519Private: ByteArray, random: PopopxPairRandom = this.random): PopopxPairIdentity {
    if (!isValidId(id)) popopxPairFail(PopopxPairErrors.FORMAT, "invalid pair id")
    if (x25519Private.size != 32 || popopxPairIsZero(x25519Private)) {
      popopxPairFail(PopopxPairErrors.FORMAT, "invalid x25519 private key")
    }
    val public = PopopxPairBytes.x25519Public(x25519Private)
    val seed = PopopxPairBytes.hmacedSha256(x25519Private, ED_SEED_DOMAIN.encodeToByteArray())
    val edPublic = PopopxPairEd25519.publicKey(seed)
    if (!PopopxPairEd25519.isEligiblePublicKey(edPublic) || popopxPairIsZero(public)) {
      popopxPairFail(PopopxPairErrors.CRYPTO, "derived identity not eligible")
    }
    return PopopxPairIdentity(id, x25519Private.copyOf(), public, seed, edPublic)
  }

  fun identityGenerate(id: String, random: PopopxPairRandom = this.random): PopopxPairIdentity {
    if (!isValidId(id)) popopxPairFail(PopopxPairErrors.FORMAT, "invalid pair id")
    for (attempt in 0 until 4) {
      val priv = random.nextBytes(32)
      if (popopxPairIsZero(priv)) continue
      return identityInit(id, priv, random)
    }
    popopxPairFail(PopopxPairErrors.CRYPTO, "identity generation failed")
  }

  fun codeGenerate(random: PopopxPairRandom = this.random): Long {
    var value = 0L
    repeat(8) {
      val bytes = random.nextBytes(4)
      value = ((bytes[0].toLong() and 0xff) shl 24) or
        ((bytes[1].toLong() and 0xff) shl 16) or
        ((bytes[2].toLong() and 0xff) shl 8) or
        (bytes[3].toLong() and 0xff)
      if (value < 4_294_000_000L) return value % PopopxPairLimits.CODE_MOD
    }
    return value % PopopxPairLimits.CODE_MOD
  }

  fun formatCode(code: Long): String {
    if (code < 0 || code >= PopopxPairLimits.CODE_MOD) {
      popopxPairFail(PopopxPairErrors.FORMAT, "code out of range")
    }
    return code.toString().padStart(PopopxPairLimits.CODE_LEN, '0')
  }

  private fun b64urlEncode(input: ByteArray): String {
    val need = (input.size / 3) * 4 + when (input.size % 3) {
      0 -> 0
      1 -> 2
      else -> 3
    }
    val out = StringBuilder(need)
    var i = 0
    while (i + 3 <= input.size) {
      val v = ((input[i].toInt() and 0xff) shl 16) or
        ((input[i + 1].toInt() and 0xff) shl 8) or
        (input[i + 2].toInt() and 0xff)
      out.append(B64URL_ALPHABET[(v ushr 18) and 0x3f])
      out.append(B64URL_ALPHABET[(v ushr 12) and 0x3f])
      out.append(B64URL_ALPHABET[(v ushr 6) and 0x3f])
      out.append(B64URL_ALPHABET[v and 0x3f])
      i += 3
    }
    when (input.size - i) {
      1 -> {
        val v = (input[i].toInt() and 0xff) shl 16
        out.append(B64URL_ALPHABET[(v ushr 18) and 0x3f])
        out.append(B64URL_ALPHABET[(v ushr 12) and 0x3f])
      }
      2 -> {
        val v = ((input[i].toInt() and 0xff) shl 16) or ((input[i + 1].toInt() and 0xff) shl 8)
        out.append(B64URL_ALPHABET[(v ushr 18) and 0x3f])
        out.append(B64URL_ALPHABET[(v ushr 12) and 0x3f])
        out.append(B64URL_ALPHABET[(v ushr 6) and 0x3f])
      }
    }
    return out.toString()
  }

  private fun b64urlValue(c: Char): Int = when (c) {
    in 'A'..'Z' -> c.code - 'A'.code
    in 'a'..'z' -> c.code - 'a'.code + 26
    in '0'..'9' -> c.code - '0'.code + 52
    '-' -> 62
    '_' -> 63
    else -> -1
  }

  private fun b64urlDecode(input: String, capacity: Int): ByteArray {
    val len = input.length
    if (len == 0 || len % 4 == 1) popopxPairFail(PopopxPairErrors.FORMAT, "bad base64url length")
    val out = ByteArray(capacity)
    var o = 0
    var i = 0
    while (i + 4 <= len) {
      val a = b64urlValue(input[i])
      val b = b64urlValue(input[i + 1])
      val c = b64urlValue(input[i + 2])
      val d = b64urlValue(input[i + 3])
      if (a < 0 || b < 0 || c < 0 || d < 0) popopxPairFail(PopopxPairErrors.FORMAT, "bad base64url alphabet")
      val v = (a shl 18) or (b shl 12) or (c shl 6) or d
      if (o + 3 > capacity) popopxPairFail(PopopxPairErrors.BUFFER, "base64url too large")
      out[o++] = (v ushr 16).toByte()
      out[o++] = ((v ushr 8) and 0xff).toByte()
      out[o++] = (v and 0xff).toByte()
      i += 4
    }
    if (i < len) {
      val rem = len - i
      val a = b64urlValue(input[i])
      val b = b64urlValue(input[i + 1])
      if (a < 0 || b < 0) popopxPairFail(PopopxPairErrors.FORMAT, "bad base64url tail")
      if (rem == 2) {
        val v = (a shl 18) or (b shl 12)
        if ((v and 0xffff) != 0) popopxPairFail(PopopxPairErrors.FORMAT, "non-canonical base64url bits")
        if (o + 1 > capacity) popopxPairFail(PopopxPairErrors.BUFFER, "base64url too large")
        out[o++] = (v ushr 16).toByte()
      } else if (rem == 3) {
        val c = b64urlValue(input[i + 2])
        if (c < 0) popopxPairFail(PopopxPairErrors.FORMAT, "bad base64url tail")
        val v = (a shl 18) or (b shl 12) or (c shl 6)
        if ((v and 0xff) != 0) popopxPairFail(PopopxPairErrors.FORMAT, "non-canonical base64url bits")
        if (o + 2 > capacity) popopxPairFail(PopopxPairErrors.BUFFER, "base64url too large")
        out[o++] = (v ushr 16).toByte()
        out[o++] = ((v ushr 8) and 0xff).toByte()
      } else {
        popopxPairFail(PopopxPairErrors.FORMAT, "bad base64url tail")
      }
    }
    return out.copyOf(o)
  }

  private fun signDomain(identity: PopopxPairIdentity, domain: String, body: ByteArray): ByteArray {
    val domainBytes = domain.encodeToByteArray()
    val message = ByteArray(domainBytes.size + 1 + body.size)
    domainBytes.copyInto(message)
    message[domainBytes.size] = 0
    body.copyInto(message, domainBytes.size + 1)
    return PopopxPairEd25519.sign(identity.ed25519Seed, message)
  }

  private fun verifyDomain(publicKey: ByteArray, domain: String, body: ByteArray, signature: ByteArray): Boolean {
    if (popopxPairIsZero(publicKey)) return false
    if (!PopopxPairEd25519.isEligiblePublicKey(publicKey)) return false
    val domainBytes = domain.encodeToByteArray()
    val message = ByteArray(domainBytes.size + 1 + body.size)
    domainBytes.copyInto(message)
    message[domainBytes.size] = 0
    body.copyInto(message, domainBytes.size + 1)
    return PopopxPairEd25519.verify(publicKey, message, signature)
  }

  private fun qrBody(qr: PopopxPairQr): ByteArray {
    if (qr.version != 1 || !isValidCaps(qr.caps) ||
      qr.code < 0 || qr.code >= PopopxPairLimits.CODE_MOD ||
      !isValidId(qr.nodeId) ||
      qr.nodeX25519.size != 32 || qr.nodeEd25519.size != 32 || qr.nonce.size != PopopxPairLimits.NONCE_LEN
    ) {
      popopxPairFail(PopopxPairErrors.FORMAT, "invalid qr body")
    }
    val writer = PopopxPairWriter(109 + qr.nodeId.length)
    writer.bytes(QR_MAGIC.encodeToByteArray())
    writer.u8(qr.version)
    writer.u8(qr.caps)
    writer.u16(0)
    writer.u8(qr.nodeId.length)
    writer.u32(qr.code)
    writer.u64(qr.issuedMs)
    writer.u64(qr.expiresMs)
    writer.bytes(qr.nodeX25519)
    writer.bytes(qr.nodeEd25519)
    writer.bytes(qr.nonce)
    writer.bytes(qr.nodeId.encodeToByteArray())
    if (writer.overflowed) popopxPairFail(PopopxPairErrors.BUFFER, "qr body overflow")
    return writer.toByteArray()
  }

  private fun qrUnpack(packet: ByteArray): PopopxPairQr {
    val len = packet.size
    if (len < 109 + 1 + 64 || len > PopopxPairLimits.PACKET_MAX) {
      popopxPairFail(PopopxPairErrors.FORMAT, "qr packet length")
    }
    val reader = PopopxPairReader(packet)
    val magic = reader.bytes(4)
    val version = reader.u8()
    val caps = reader.u8()
    val reserved = reader.u16()
    val nodeIdLen = reader.u8()
    val code = reader.u32()
    val issued = reader.u64()
    val expires = reader.u64()
    val nodeX25519 = reader.bytes(32)
    val nodeEd25519 = reader.bytes(32)
    val nonce = reader.bytes(PopopxPairLimits.NONCE_LEN)
    if (reader.failed || nodeIdLen == 0 || nodeIdLen > PopopxPairLimits.MAX_ID) {
      popopxPairFail(PopopxPairErrors.FORMAT, "qr header")
    }
    val nodeIdBytes = reader.bytes(nodeIdLen)
    if (reader.failed || len != reader.position + 64) {
      popopxPairFail(PopopxPairErrors.FORMAT, "qr size")
    }
    val signature = reader.bytes(64)
    if (reader.failed || reader.position != len) popopxPairFail(PopopxPairErrors.FORMAT, "qr tail")
    val nodeId = decodeAsciiId(nodeIdBytes) ?: popopxPairFail(PopopxPairErrors.FORMAT, "qr id")
    if (!magic.contentEquals(QR_MAGIC.encodeToByteArray()) || version != 1 || reserved != 0 ||
      !isValidCaps(caps) || code >= PopopxPairLimits.CODE_MOD || !isValidId(nodeId)
    ) {
      popopxPairFail(PopopxPairErrors.FORMAT, "qr fields")
    }
    return PopopxPairQr(version, caps, nodeId, issued, expires, code, nodeX25519, nodeEd25519, nonce, signature)
  }

  private fun decodeAsciiId(bytes: ByteArray): String? {
    if (bytes.isEmpty() || bytes.size > PopopxPairLimits.MAX_ID) return null
    for (b in bytes) {
      val v = b.toInt() and 0xff
      if (v == 0 || v < 0x21 || v > 0x7e) return null
    }
    return bytes.toString(Charsets.US_ASCII)
  }

  fun qrCreate(
    identity: PopopxPairIdentity,
    caps: Int,
    code: Long,
    issuedMs: ULong,
    ttlMs: ULong,
    random: PopopxPairRandom = this.random,
  ): PopopxPairQr {
    if (!identity.isValid() || !isValidCaps(caps) || code < 0 || code >= PopopxPairLimits.CODE_MOD ||
      ttlMs == 0UL || issuedMs > ULong.MAX_VALUE - ttlMs
    ) {
      popopxPairFail(PopopxPairErrors.FORMAT, "invalid qr arguments")
    }
    val qr = PopopxPairQr(
      version = 1,
      caps = caps,
      nodeId = identity.id,
      issuedMs = issuedMs,
      expiresMs = issuedMs + ttlMs,
      code = code,
      nodeX25519 = identity.x25519Public.copyOf(),
      nodeEd25519 = identity.ed25519Public.copyOf(),
      nonce = random.nextBytes(PopopxPairLimits.NONCE_LEN),
      signature = ByteArray(64),
    )
    val body = qrBody(qr)
    val sig = try {
      signDomain(identity, QR_DOMAIN, body)
    } catch (e: PopopxPairException) {
      popopxPairFail(e.code, e.message ?: "qr sign failed")
    }
    return qr.copy(signature = sig)
  }

  fun qrUri(qr: PopopxPairQr): String {
    val body = qrBody(qr)
    val packet = body + qr.signature
    if (packet.size > PopopxPairLimits.PACKET_MAX) popopxPairFail(PopopxPairErrors.BUFFER, "qr packet too large")
    return PopopxPairLimits.URI_PREFIX + b64urlEncode(packet)
  }

  fun qrParse(uri: String): PopopxPairQr {
    if (!uri.startsWith(PopopxPairLimits.URI_PREFIX)) {
      popopxPairFail(PopopxPairErrors.FORMAT, "qr uri prefix")
    }
    val payload = uri.substring(PopopxPairLimits.URI_PREFIX.length)
    if (payload.isEmpty()) popopxPairFail(PopopxPairErrors.FORMAT, "qr uri payload")
    val packet = try {
      b64urlDecode(payload, PopopxPairLimits.PACKET_MAX)
    } catch (_: PopopxPairException) {
      popopxPairFail(PopopxPairErrors.FORMAT, "qr uri base64url")
    }
    return qrUnpack(packet)
  }

  fun qrVerify(qr: PopopxPairQr, nowMs: ULong) {
    val body = qrBody(qr)
    if (qr.expiresMs <= qr.issuedMs || nowMs < qr.issuedMs || nowMs > qr.expiresMs) {
      popopxPairFail(PopopxPairErrors.EXPIRED, "qr expired")
    }
    if (!verifyDomain(qr.nodeEd25519, QR_DOMAIN, body, qr.signature)) {
      popopxPairFail(PopopxPairErrors.AUTH, "qr signature")
    }
    if (popopxPairIsZero(qr.nodeX25519)) {
      popopxPairFail(PopopxPairErrors.AUTH, "qr node key")
    }
  }

  private fun helloBody(hello: PopopxPairHello): ByteArray {
    if (hello.version != 1 || hello.code < 0 || hello.code >= PopopxPairLimits.CODE_MOD ||
      !isValidId(hello.phoneId) ||
      hello.nodeNonce.size != PopopxPairLimits.NONCE_LEN ||
      hello.phoneNonce.size != PopopxPairLimits.NONCE_LEN ||
      hello.phoneX25519.size != 32 || hello.phoneEd25519.size != 32
    ) {
      popopxPairFail(PopopxPairErrors.FORMAT, "invalid hello body")
    }
    val writer = PopopxPairWriter(114 + hello.phoneId.length)
    writer.bytes(HELLO_MAGIC.encodeToByteArray())
    writer.u8(hello.version)
    writer.u8(hello.phoneId.length)
    writer.u32(hello.code)
    writer.u64(hello.timestampMs)
    writer.bytes(hello.nodeNonce)
    writer.bytes(hello.phoneNonce)
    writer.bytes(hello.phoneX25519)
    writer.bytes(hello.phoneEd25519)
    writer.bytes(hello.phoneId.encodeToByteArray())
    if (writer.overflowed) popopxPairFail(PopopxPairErrors.BUFFER, "hello overflow")
    return writer.toByteArray()
  }

  fun helloCreate(
    phoneIdentity: PopopxPairIdentity,
    qr: PopopxPairQr,
    code: Long,
    timestampMs: ULong,
    random: PopopxPairRandom = this.random,
  ): ByteArray {
    if (!phoneIdentity.isValid() || code < 0 || code >= PopopxPairLimits.CODE_MOD) {
      popopxPairFail(PopopxPairErrors.FORMAT, "invalid hello arguments")
    }
    qrVerify(qr, timestampMs)
    val hello = PopopxPairHello(
      version = 1,
      phoneId = phoneIdentity.id,
      code = code,
      timestampMs = timestampMs,
      nodeNonce = qr.nonce.copyOf(),
      phoneNonce = random.nextBytes(PopopxPairLimits.NONCE_LEN),
      phoneX25519 = phoneIdentity.x25519Public.copyOf(),
      phoneEd25519 = phoneIdentity.ed25519Public.copyOf(),
      signature = ByteArray(64),
    )
    val body = helloBody(hello)
    val sig = signDomain(phoneIdentity, HELLO_DOMAIN, body)
    return body + sig
  }

  fun helloParse(packet: ByteArray): PopopxPairHello {
    val len = packet.size
    if (len < 114 + 1 + 64 || len > PopopxPairLimits.PACKET_MAX) {
      popopxPairFail(PopopxPairErrors.FORMAT, "hello packet length")
    }
    val reader = PopopxPairReader(packet)
    val magic = reader.bytes(4)
    val version = reader.u8()
    val phoneIdLen = reader.u8()
    val code = reader.u32()
    val timestamp = reader.u64()
    val nodeNonce = reader.bytes(PopopxPairLimits.NONCE_LEN)
    val phoneNonce = reader.bytes(PopopxPairLimits.NONCE_LEN)
    val phoneX25519 = reader.bytes(32)
    val phoneEd25519 = reader.bytes(32)
    if (reader.failed || phoneIdLen == 0 || phoneIdLen > PopopxPairLimits.MAX_ID) {
      popopxPairFail(PopopxPairErrors.FORMAT, "hello header")
    }
    val phoneIdBytes = reader.bytes(phoneIdLen)
    if (reader.failed || len != reader.position + 64) popopxPairFail(PopopxPairErrors.FORMAT, "hello size")
    val signature = reader.bytes(64)
    if (reader.failed || reader.position != len) popopxPairFail(PopopxPairErrors.FORMAT, "hello tail")
    val phoneId = decodeAsciiId(phoneIdBytes) ?: popopxPairFail(PopopxPairErrors.FORMAT, "hello id")
    if (!magic.contentEquals(HELLO_MAGIC.encodeToByteArray()) || version != 1 ||
      code >= PopopxPairLimits.CODE_MOD || !isValidId(phoneId)
    ) {
      popopxPairFail(PopopxPairErrors.FORMAT, "hello fields")
    }
    return PopopxPairHello(version, phoneId, code, timestamp, nodeNonce, phoneNonce, phoneX25519, phoneEd25519, signature)
  }

  fun helloVerify(hello: PopopxPairHello, qr: PopopxPairQr, nowMs: ULong) {
    val body = helloBody(hello)
    if (popopxPairIsZero(hello.phoneX25519) || popopxPairIsZero(hello.phoneEd25519)) {
      popopxPairFail(PopopxPairErrors.AUTH, "hello phone keys")
    }
    if (!verifyDomain(hello.phoneEd25519, HELLO_DOMAIN, body, hello.signature)) {
      popopxPairFail(PopopxPairErrors.AUTH, "hello signature")
    }
    if (!hello.nodeNonce.contentEquals(qr.nonce)) {
      popopxPairFail(PopopxPairErrors.AUTH, "hello node nonce")
    }
    if (hello.code != qr.code) {
      popopxPairFail(PopopxPairErrors.CODE, "hello code mismatch")
    }
    if (nowMs < qr.issuedMs || nowMs > qr.expiresMs ||
      hello.timestampMs < qr.issuedMs || hello.timestampMs > qr.expiresMs
    ) {
      popopxPairFail(PopopxPairErrors.EXPIRED, "hello expired")
    }
  }

  fun ackBuild(
    identity: PopopxPairIdentity,
    caps: Int,
    nodeNonce: ByteArray,
    phoneNonce: ByteArray,
    timestampMs: ULong,
  ): ByteArray {
    if (nodeNonce.size != PopopxPairLimits.NONCE_LEN || phoneNonce.size != PopopxPairLimits.NONCE_LEN) {
      popopxPairFail(PopopxPairErrors.ARG, "ack nonce length")
    }
    if (!identity.isValid() || !isValidCaps(caps)) {
      popopxPairFail(PopopxPairErrors.FORMAT, "invalid ack arguments")
    }
    val writer = PopopxPairWriter(111 + identity.id.length)
    writer.bytes(ACK_MAGIC.encodeToByteArray())
    writer.u8(1)
    writer.u8(caps)
    writer.u8(identity.id.length)
    writer.u64(timestampMs)
    writer.bytes(nodeNonce)
    writer.bytes(phoneNonce)
    writer.bytes(identity.x25519Public)
    writer.bytes(identity.ed25519Public)
    writer.bytes(identity.id.encodeToByteArray())
    if (writer.overflowed) popopxPairFail(PopopxPairErrors.BUFFER, "ack overflow")
    val body = writer.toByteArray()
    val sig = signDomain(identity, ACK_DOMAIN, body)
    return body + sig
  }

  fun ackVerify(packet: ByteArray, qr: PopopxPairQr, hello: PopopxPairHello, nowMs: ULong) {
    val len = packet.size
    if (len < 111 + 1 + 64 || len > PopopxPairLimits.PACKET_MAX) {
      popopxPairFail(PopopxPairErrors.FORMAT, "ack packet length")
    }
    val bodyLen = len - 64
    val reader = PopopxPairReader(packet, bodyLen)
    val magic = reader.bytes(4)
    val version = reader.u8()
    val caps = reader.u8()
    val nodeIdLen = reader.u8()
    val timestamp = reader.u64()
    val nodeNonce = reader.bytes(PopopxPairLimits.NONCE_LEN)
    val phoneNonce = reader.bytes(PopopxPairLimits.NONCE_LEN)
    val nodeX25519 = reader.bytes(32)
    val nodeEd25519 = reader.bytes(32)
    if (reader.failed || nodeIdLen == 0 || nodeIdLen > PopopxPairLimits.MAX_ID) {
      popopxPairFail(PopopxPairErrors.FORMAT, "ack header")
    }
    val nodeIdBytes = reader.bytes(nodeIdLen)
    if (reader.failed || reader.position != bodyLen) popopxPairFail(PopopxPairErrors.FORMAT, "ack body size")
    val nodeId = decodeAsciiId(nodeIdBytes) ?: popopxPairFail(PopopxPairErrors.FORMAT, "ack id")
    if (!magic.contentEquals(ACK_MAGIC.encodeToByteArray()) || version != 1 || !isValidId(nodeId)) {
      popopxPairFail(PopopxPairErrors.FORMAT, "ack fields")
    }
    val body = packet.copyOfRange(0, bodyLen)
    val signature = packet.copyOfRange(bodyLen, len)
    if (!verifyDomain(qr.nodeEd25519, ACK_DOMAIN, body, signature)) {
      popopxPairFail(PopopxPairErrors.AUTH, "ack signature")
    }
    if (caps != qr.caps || nodeIdLen != qr.nodeId.length ||
      nodeId != qr.nodeId ||
      !nodeX25519.contentEquals(qr.nodeX25519) ||
      !nodeEd25519.contentEquals(qr.nodeEd25519)
    ) {
      popopxPairFail(PopopxPairErrors.AUTH, "ack identity mismatch")
    }
    if (!nodeNonce.contentEquals(qr.nonce) || !phoneNonce.contentEquals(hello.phoneNonce)) {
      popopxPairFail(PopopxPairErrors.AUTH, "ack nonces")
    }
    if (nowMs < qr.issuedMs || nowMs > qr.expiresMs ||
      timestamp < qr.issuedMs || timestamp > qr.expiresMs
    ) {
      popopxPairFail(PopopxPairErrors.EXPIRED, "ack expired")
    }
  }

  private fun crc32(data: ByteArray, length: Int = data.size): Long {
    var crc = 0xffffffffL
    for (i in 0 until length) {
      crc = crc xor (data[i].toLong() and 0xff)
      repeat(8) {
        crc = if ((crc and 1L) != 0L) (crc ushr 1) xor 0xedb88320L else crc ushr 1
      }
    }
    return crc xor 0xffffffffL
  }

  fun encodeFriendStore(friends: List<PopopxPairFriend>): ByteArray {
    if (friends.size > PopopxPairLimits.MAX_FRIENDS) {
      popopxPairFail(PopopxPairErrors.BUFFER, "too many friends")
    }
    val seenIds = HashSet<String>()
    for (friend in friends) {
      if (!isValidId(friend.friendId) || !isValidCaps(friend.caps) ||
        friend.x25519Pub.size != 32 || friend.ed25519Pub.size != 32 ||
        popopxPairIsZero(friend.x25519Pub) || popopxPairIsZero(friend.ed25519Pub) ||
        !seenIds.add(friend.friendId)
      ) {
        popopxPairFail(PopopxPairErrors.FORMAT, "invalid friend record")
      }
    }
    val writer = PopopxPairWriter(PopopxPairLimits.STORE_MAX - 4)
    writer.bytes(STORE_MAGIC.encodeToByteArray())
    writer.u8(1)
    writer.u8(friends.size)
    for (friend in friends) {
      val idBytes = friend.friendId.encodeToByteArray()
      writer.u8(idBytes.size)
      writer.bytes(idBytes)
      writer.bytes(friend.x25519Pub)
      writer.bytes(friend.ed25519Pub)
      writer.u8(friend.caps)
      writer.u64(friend.pairedAtMs)
    }
    if (writer.overflowed) popopxPairFail(PopopxPairErrors.BUFFER, "friend store overflow")
    val body = writer.toByteArray()
    val crc = crc32(body)
    val out = ByteArray(body.size + 4)
    body.copyInto(out)
    out[body.size] = (crc ushr 24).toByte()
    out[body.size + 1] = (crc ushr 16).toByte()
    out[body.size + 2] = (crc ushr 8).toByte()
    out[body.size + 3] = crc.toByte()
    if (out.size > PopopxPairLimits.STORE_MAX) popopxPairFail(PopopxPairErrors.BUFFER, "friend store too large")
    return out
  }

  fun decodeFriendStore(data: ByteArray): List<PopopxPairFriend> {
    val len = data.size
    if (len < 10 || len > PopopxPairLimits.STORE_MAX) {
      popopxPairFail(PopopxPairErrors.FORMAT, "friend store length")
    }
    val storedCrc = ((data[len - 4].toLong() and 0xff) shl 24) or
      ((data[len - 3].toLong() and 0xff) shl 16) or
      ((data[len - 2].toLong() and 0xff) shl 8) or
      (data[len - 1].toLong() and 0xff)
    if (storedCrc != crc32(data, len - 4)) popopxPairFail(PopopxPairErrors.FORMAT, "friend store crc")
    val reader = PopopxPairReader(data, len - 4)
    val magic = reader.bytes(4)
    val version = reader.u8()
    val count = reader.u8()
    if (reader.failed || !magic.contentEquals(STORE_MAGIC.encodeToByteArray()) ||
      version != 1 || count > PopopxPairLimits.MAX_FRIENDS
    ) {
      popopxPairFail(PopopxPairErrors.FORMAT, "friend store header")
    }
    val friends = ArrayList<PopopxPairFriend>(count)
    val seen = HashSet<String>()
    for (i in 0 until count) {
      val idLen = reader.u8()
      if (reader.failed || idLen == 0 || idLen > PopopxPairLimits.MAX_ID) {
        popopxPairFail(PopopxPairErrors.FORMAT, "friend id length")
      }
      val idBytes = reader.bytes(idLen)
      val x25519 = reader.bytes(32)
      val ed25519 = reader.bytes(32)
      val caps = reader.u8()
      val pairedAt = reader.u64()
      if (reader.failed) popopxPairFail(PopopxPairErrors.FORMAT, "friend record truncated")
      val id = decodeAsciiId(idBytes) ?: popopxPairFail(PopopxPairErrors.FORMAT, "friend id")
      if (!isValidId(id) || !isValidCaps(caps) ||
        popopxPairIsZero(x25519) || popopxPairIsZero(ed25519)
      ) {
        popopxPairFail(PopopxPairErrors.FORMAT, "friend record fields")
      }
      if (!seen.add(id)) popopxPairFail(PopopxPairErrors.FORMAT, "duplicate friend id")
      friends.add(PopopxPairFriend(id, x25519, ed25519, caps, pairedAt))
    }
    if (reader.failed || reader.position != len - 4) {
      popopxPairFail(PopopxPairErrors.FORMAT, "friend store trailing bytes")
    }
    return friends
  }

  private fun channelAad(kind: Int, senderPub: ByteArray, recipientPub: ByteArray): ByteArray {
    val domain = CHANNEL_DOMAIN.encodeToByteArray()
    val out = ByteArray(domain.size + 1 + 1 + 32 + 32)
    domain.copyInto(out)
    out[domain.size] = 0
    out[domain.size + 1] = (kind and 0xff).toByte()
    senderPub.copyInto(out, domain.size + 2)
    recipientPub.copyInto(out, domain.size + 2 + 32)
    return out
  }

  private fun channelKey(shared: ByteArray, aad: ByteArray): ByteArray {
    val prk = PopopxPairBytes.hmacedSha256(ByteArray(32), shared)
    val info = ByteArray(aad.size + 1)
    aad.copyInto(info)
    info[aad.size] = 1
    return PopopxPairBytes.hmacedSha256(prk, info)
  }

  private fun chachaSeal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray? {
    if (nonce.size != 12) return null
    return try {
      val cipher = ChaCha20Poly1305()
      cipher.init(true, AEADParameters(KeyParameter(key), 128, nonce, aad))
      val out = ByteArray(cipher.getOutputSize(plaintext.size))
      val written = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
      val total = written + cipher.doFinal(out, written)
      if (total == out.size) out else out.copyOf(total)
    } catch (_: Exception) {
      null
    }
  }

  private fun chachaOpen(key: ByteArray, nonce: ByteArray, sealed: ByteArray, aad: ByteArray): ByteArray? {
    if (nonce.size != 12 || sealed.size < 16) return null
    return try {
      val cipher = ChaCha20Poly1305()
      cipher.init(false, AEADParameters(KeyParameter(key), 128, nonce, aad))
      val out = ByteArray(cipher.getOutputSize(sealed.size))
      val written = cipher.processBytes(sealed, 0, sealed.size, out, 0)
      val total = written + cipher.doFinal(out, written)
      out.copyOf(total)
    } catch (_: Exception) {
      null
    }
  }

  fun channelSeal(
    senderPrivate: ByteArray,
    recipientPublic: ByteArray,
    kind: Int,
    plaintext: ByteArray,
    random: PopopxPairRandom = this.random,
  ): ByteArray {
    if (senderPrivate.size != 32 || recipientPublic.size != 32) {
      popopxPairFail(PopopxPairErrors.ARG, "channel key size")
    }
    if (kind == 0) popopxPairFail(PopopxPairErrors.FORMAT, "channel kind")
    if (plaintext.size > PopopxPairLimits.CHANNEL_MAX_PLAINTEXT) {
      popopxPairFail(PopopxPairErrors.BUFFER, "channel plaintext too large")
    }
    if (popopxPairIsZero(senderPrivate) || popopxPairIsZero(recipientPublic)) {
      popopxPairFail(PopopxPairErrors.ARG, "zero channel key")
    }
    val senderPub = PopopxPairBytes.x25519Public(senderPrivate)
    val shared = PopopxPairBytes.x25519Shared(senderPrivate, recipientPublic)
      ?: popopxPairFail(PopopxPairErrors.AUTH, "channel agreement failed")
    val aad = channelAad(kind, senderPub, recipientPublic)
    val key = channelKey(shared, aad)
    val nonce = random.nextBytes(12)
    val sealed = chachaSeal(key, nonce, plaintext, aad)
      ?: popopxPairFail(PopopxPairErrors.CRYPTO, "channel seal failed")
    val total = PopopxPairLimits.CHANNEL_OVERHEAD + plaintext.size
    if (sealed.size != plaintext.size + 16) popopxPairFail(PopopxPairErrors.CRYPTO, "channel seal length")
    val out = ByteArray(total)
    out[0] = PopopxPairLimits.CHANNEL_VERSION.toByte()
    senderPub.copyInto(out, 1)
    nonce.copyInto(out, 33)
    sealed.copyInto(out, 45)
    return out
  }

  data class PopopxPairChannelOpened(val senderPublic: ByteArray, val plaintext: ByteArray)

  fun channelOpen(recipientPrivate: ByteArray, kind: Int, blob: ByteArray): PopopxPairChannelOpened {
    if (recipientPrivate.size != 32) popopxPairFail(PopopxPairErrors.ARG, "recipient key size")
    if (kind == 0 || blob.size < PopopxPairLimits.CHANNEL_OVERHEAD ||
      blob.size > PopopxPairLimits.CHANNEL_OVERHEAD + PopopxPairLimits.CHANNEL_MAX_PLAINTEXT
    ) {
      popopxPairFail(PopopxPairErrors.FORMAT, "channel blob format")
    }
    if ((blob[0].toInt() and 0xff) != PopopxPairLimits.CHANNEL_VERSION ||
      popopxPairIsZero(recipientPrivate)
    ) {
      popopxPairFail(PopopxPairErrors.FORMAT, "channel header")
    }
    val senderPub = blob.copyOfRange(1, 33)
    if (popopxPairIsZero(senderPub)) popopxPairFail(PopopxPairErrors.FORMAT, "channel sender key")
    val cipherLen = blob.size - PopopxPairLimits.CHANNEL_OVERHEAD
    val nonce = blob.copyOfRange(33, 45)
    val cipherAndTag = blob.copyOfRange(45, blob.size)
    val recipientPub = PopopxPairBytes.x25519Public(recipientPrivate)
    val shared = PopopxPairBytes.x25519Shared(recipientPrivate, senderPub)
      ?: popopxPairFail(PopopxPairErrors.AUTH, "channel agreement failed")
    val aad = channelAad(kind, senderPub, recipientPub)
    val key = channelKey(shared, aad)
    val plaintext = chachaOpen(key, nonce, cipherAndTag, aad)
      ?: popopxPairFail(PopopxPairErrors.AUTH, "channel auth failed")
    if (plaintext.size != cipherLen) popopxPairFail(PopopxPairErrors.CRYPTO, "channel open length")
    return PopopxPairChannelOpened(senderPub, plaintext)
  }

  fun channelOpenForNode(
    nodeIdentity: PopopxPairIdentity,
    friends: List<PopopxPairFriend>,
    kind: Int,
    blob: ByteArray,
  ): Pair<PopopxPairFriend, ByteArray> {
    if (blob.size < PopopxPairLimits.CHANNEL_OVERHEAD ||
      blob.size > PopopxPairLimits.CHANNEL_OVERHEAD + PopopxPairLimits.CHANNEL_MAX_PLAINTEXT
    ) {
      popopxPairFail(PopopxPairErrors.FORMAT, "channel blob format")
    }
    if ((blob[0].toInt() and 0xff) != PopopxPairLimits.CHANNEL_VERSION ||
      popopxPairIsZero(blob.copyOfRange(1, 33))
    ) {
      popopxPairFail(PopopxPairErrors.FORMAT, "channel header")
    }
    val senderPub = blob.copyOfRange(1, 33)
    val friend = friends.firstOrNull { it.x25519Pub.contentEquals(senderPub) }
      ?: popopxPairFail(PopopxPairErrors.UNPAIRED, "sender is not a paired friend")
    val opened = channelOpen(nodeIdentity.x25519Private, kind, blob)
    return friend to opened.plaintext
  }

  fun channelSealNode(
    nodeIdentity: PopopxPairIdentity,
    friends: List<PopopxPairFriend>,
    friendId: String,
    kind: Int,
    plaintext: ByteArray,
    random: PopopxPairRandom = this.random,
  ): ByteArray {
    val friend = friends.firstOrNull { it.friendId == friendId }
      ?: popopxPairFail(PopopxPairErrors.NOT_FOUND, "friend not found")
    return channelSeal(nodeIdentity.x25519Private, friend.x25519Pub, kind, plaintext, random)
  }

  private fun cstrBytes(value: String, maxLen: Int): ByteArray {
    if ('\u0000' in value) popopxPairFail(PopopxPairErrors.FORMAT, "embedded NUL")
    val bytes = value.encodeToByteArray()
    if (bytes.size > maxLen) popopxPairFail(PopopxPairErrors.FORMAT, "field too long")
    return bytes
  }

  fun provisionEncode(provision: PopopxPairProvision): ByteArray {
    val smp = provision.smp
    val xftp = provision.xftp
    if (smp == null && xftp == null) popopxPairFail(PopopxPairErrors.FORMAT, "empty provision")
    var flags = 0
    val smpHost = smp?.let { cstrBytes(it.host, PopopxPairLimits.SMP_HOST_MAX) }
    val smpRelay = smp?.let { cstrBytes(it.relayAddress, PopopxPairLimits.RELAY_MAX) }
    val smpQueue = smp?.let { cstrBytes(it.queueId, PopopxPairLimits.QUEUE_MAX) }
    val smpFp = smp?.let { cstrBytes(it.recipientFp, PopopxPairLimits.RECIPIENT_FP_MAX) }
    val xftpRelay = xftp?.let { cstrBytes(it.relayAddress, PopopxPairLimits.RELAY_MAX) }
    val xftpQueue = xftp?.let { cstrBytes(it.queueId, PopopxPairLimits.QUEUE_MAX) }
    if (smp != null) {
      if (smp.recipientKey.size != 32 || popopxPairIsZero(smp.recipientKey) ||
        smpHost!!.isEmpty() || smpRelay!!.isEmpty() || smp.port !in 0..0xffff
      ) {
        popopxPairFail(PopopxPairErrors.FORMAT, "invalid smp config")
      }
      flags = flags or 0x01
    }
    if (xftp != null) {
      if (xftp.recipientKey.size != 32 || popopxPairIsZero(xftp.recipientKey) ||
        xftpRelay!!.isEmpty()
      ) {
        popopxPairFail(PopopxPairErrors.FORMAT, "invalid xftp config")
      }
      flags = flags or 0x02
    }
    val writer = PopopxPairWriter(PopopxPairLimits.PROVISION_MAX)
    writer.bytes(PROVISION_MAGIC.encodeToByteArray())
    writer.u8(1)
    writer.u8(flags)
    if (smp != null) {
      writer.u16(smp.port)
      writer.u16(smpHost!!.size)
      writer.bytes(smpHost)
      writer.u16(smpRelay!!.size)
      writer.bytes(smpRelay)
      writer.u16(smpQueue!!.size)
      writer.bytes(smpQueue)
      writer.u16(smpFp!!.size)
      writer.bytes(smpFp)
      writer.bytes(smp.recipientKey)
    }
    if (xftp != null) {
      writer.u16(xftpRelay!!.size)
      writer.bytes(xftpRelay)
      writer.u16(xftpQueue!!.size)
      writer.bytes(xftpQueue)
      writer.bytes(xftp.recipientKey)
    }
    if (writer.overflowed) popopxPairFail(PopopxPairErrors.BUFFER, "provision too large")
    val out = writer.toByteArray()
    if (out.size > PopopxPairLimits.PROVISION_MAX) popopxPairFail(PopopxPairErrors.BUFFER, "provision too large")
    return out
  }

  private fun readCstr(reader: PopopxPairReader, maxLen: Int): String {
    val encodedLen = reader.u16()
    if (reader.failed || encodedLen > maxLen) {
      popopxPairFail(PopopxPairErrors.FORMAT, "provision string")
    }
    val bytes = reader.bytes(encodedLen)
    if (reader.failed || bytes.any { it == 0.toByte() }) {
      popopxPairFail(PopopxPairErrors.FORMAT, "provision string content")
    }
    return bytes.toString(Charsets.UTF_8)
  }

  fun provisionDecode(data: ByteArray): PopopxPairProvision {
    if (data.size < 6 || data.size > PopopxPairLimits.PROVISION_MAX) {
      popopxPairFail(PopopxPairErrors.FORMAT, "provision length")
    }
    val reader = PopopxPairReader(data)
    val magic = reader.bytes(4)
    val version = reader.u8()
    val flags = reader.u8()
    if (reader.failed || !magic.contentEquals(PROVISION_MAGIC.encodeToByteArray()) ||
      version != 1 || flags == 0 || (flags and 0x03.inv()) != 0
    ) {
      popopxPairFail(PopopxPairErrors.FORMAT, "provision header")
    }
    var smp: PopopxPairSmpConfig? = null
    var xftp: PopopxPairXftpConfig? = null
    if ((flags and 0x01) != 0) {
      val port = reader.u16()
      val host = readCstr(reader, PopopxPairLimits.SMP_HOST_MAX)
      val relay = readCstr(reader, PopopxPairLimits.RELAY_MAX)
      val queue = readCstr(reader, PopopxPairLimits.QUEUE_MAX)
      val fp = readCstr(reader, PopopxPairLimits.RECIPIENT_FP_MAX)
      val key = reader.bytes(32)
      if (reader.failed || host.isEmpty() || relay.isEmpty() || popopxPairIsZero(key)) {
        popopxPairFail(PopopxPairErrors.FORMAT, "provision smp fields")
      }
      smp = PopopxPairSmpConfig(host, port, relay, queue, fp, key)
    }
    if ((flags and 0x02) != 0) {
      val relay = readCstr(reader, PopopxPairLimits.RELAY_MAX)
      val queue = readCstr(reader, PopopxPairLimits.QUEUE_MAX)
      val key = reader.bytes(32)
      if (reader.failed || relay.isEmpty() || popopxPairIsZero(key)) {
        popopxPairFail(PopopxPairErrors.FORMAT, "provision xftp fields")
      }
      xftp = PopopxPairXftpConfig(relay, queue, key)
    }
    if (reader.failed || reader.position != data.size) {
      popopxPairFail(PopopxPairErrors.FORMAT, "provision trailing bytes")
    }
    return PopopxPairProvision(smp, xftp)
  }
}
