package chat.popopx.common.embedded

import chat.popopx.common.crypto.ED25519_PUBLIC_BYTES
import chat.popopx.common.crypto.ED25519_SIGNATURE_BYTES
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.crypto.sha512
import java.math.BigInteger
import org.bouncycastle.math.ec.rfc7748.X25519

/**
 * The compact artifacts `popopx-embedded` actually verifies, byte-identical to `credential.c` and
 * `revocation.c`:
 *
 * - an authorization credential `PC` (v1.1): issuer-signed fixed header + label, Ed25519 over the
 *   whole prefix;
 * - a revocation list `PR` (v1.1): issuer-signed `(subject, serial)` entries with a strictly
 *   monotonic epoch.
 *
 * The JSON `POPOPX_AUTHORIZATION` / `POPOPX_CRL` envelopes stay the wallet/desktop artifacts; these
 * binaries are what a device's BLE adapter and session verify.
 */

object PopopxPecsCaps {
  const val MESSAGE = 1
  const val ROUTE = 2
  const val RELAY = 4
  const val PAIR = 8

  /** Wallet scopes → device capability bits. A relay grant also accepts multi-hop traffic. */
  fun of(scopes: Collection<String>): Int {
    var caps = MESSAGE
    if (PopopxPecsScopes.D2D_RELAY in scopes) caps = caps or ROUTE or RELAY
    return caps
  }
}

// MARK: - Ed25519 → X25519 (the pair `session.c` runs Noise with)

private val P25519 = BigInteger.TWO.pow(255).subtract(BigInteger.valueOf(19))

/**
 * `popopx_identity_to_x25519()` private half: the clamped first half of SHA-512(seed). BouncyCastle
 * clamps again on use, which is idempotent.
 */
fun popopxPecsEd25519ToX25519Seed(seed: ByteArray): ByteArray? {
  if (seed.size != ED25519_PUBLIC_BYTES) return null
  val az = sha512(seed)
  val out = az.copyOfRange(0, 32)
  out[0] = (out[0].toInt() and 248).toByte()
  out[31] = ((out[31].toInt() and 127) or 64).toByte()
  return out
}

/**
 * `px_ed_to_mont_pub()`: the birational map of the Ed25519 public key's y coordinate to a
 * Montgomery u coordinate, `u = (1 + y) / (1 - y) mod p`. Null when the point is degenerate.
 */
fun popopxPecsEd25519ToX25519Public(edPublicKey: ByteArray): ByteArray? {
  if (edPublicKey.size != ED25519_PUBLIC_BYTES) return null
  val le = edPublicKey.copyOf()
  le[31] = (le[31].toInt() and 0x7F).toByte()
  val y = BigInteger(1, le.reversedArray())
  if (y >= P25519) return null
  val denominator = BigInteger.ONE.subtract(y).mod(P25519)
  if (denominator == BigInteger.ZERO) return null
  val u = BigInteger.ONE.add(y).mod(P25519).multiply(denominator.modInverse(P25519)).mod(P25519)
  val be = u.toByteArray()
  val out = ByteArray(32)
  var i = 0
  while (i < be.size && i < 32) {
    out[i] = be[be.size - 1 - i]
    i++
  }
  return out
}

/** X25519 public key of a clamped scalar, the form `popopx_identity_to_x25519()` emits. */
fun popopxPecsX25519PublicFromScalar(scalar: ByteArray): ByteArray {
  require(scalar.size == 32)
  val out = ByteArray(32)
  X25519.scalarMultBase(scalar, 0, out, 0)
  return out
}

// MARK: - PC credential

class PopopxPecsCredential(
  val flags: Int,
  val capabilities: Int,
  val serial: Long,
  val notBeforeSeconds: Long,
  /** `0` = never, the schema's no-expiry. */
  val notAfterSeconds: Long,
  val issuer: ByteArray,
  val subject: ByteArray,
  val label: ByteArray,
  val signature: ByteArray,
) {
  val isSelfIssued: Boolean get() = flags and 0x01 != 0
  val encodedPrefix: ByteArray get() = encodePrefix(flags, capabilities, serial, notBeforeSeconds, notAfterSeconds, issuer, subject, label)
  val encoded: ByteArray get() = encodedPrefix + signature

  companion object {
    const val MAGIC0 = 'P'.code.toByte()
    const val MAGIC1 = 'C'.code.toByte()
    const val VERSION = 1
    const val HEADER_SIZE = 97
    const val MAX_LABEL = 32
    private const val FLAG_SELF_ISSUED = 0x01

    fun encodePrefix(
      flags: Int,
      capabilities: Int,
      serial: Long,
      notBeforeSeconds: Long,
      notAfterSeconds: Long,
      issuer: ByteArray,
      subject: ByteArray,
      label: ByteArray,
    ): ByteArray {
      require(issuer.size == 32 && subject.size == 32 && label.size <= MAX_LABEL)
      val out = ByteArray(HEADER_SIZE + label.size)
      out[0] = MAGIC0
      out[1] = MAGIC1
      out[2] = VERSION.toByte()
      out[3] = flags.toByte()
      out[4] = (capabilities and 0xFF).toByte()
      out[5] = ((capabilities ushr 8) and 0xFF).toByte()
      putLe64(out, 8, serial)
      putLe64(out, 16, notBeforeSeconds)
      putLe64(out, 24, notAfterSeconds)
      issuer.copyInto(out, 32)
      subject.copyInto(out, 64)
      out[96] = label.size.toByte()
      label.copyInto(out, HEADER_SIZE)
      return out
    }

    /** Structural parse only, exactly like `popopx_credential_decode()`. */
    fun decode(bytes: ByteArray): PopopxPecsCredential? {
      if (bytes.size < HEADER_SIZE + ED25519_SIGNATURE_BYTES) return null
      if (bytes[0] != MAGIC0 || bytes[1] != MAGIC1 || bytes[2].toInt() != VERSION) return null
      val labelLength = bytes[96].toInt() and 0xFF
      if (labelLength > MAX_LABEL) return null
      val prefix = HEADER_SIZE + labelLength
      if (bytes.size != prefix + ED25519_SIGNATURE_BYTES) return null
      return PopopxPecsCredential(
        flags = bytes[3].toInt() and 0xFF,
        capabilities = (bytes[4].toInt() and 0xFF) or ((bytes[5].toInt() and 0xFF) shl 8),
        serial = readLe64(bytes, 8),
        notBeforeSeconds = readLe64(bytes, 16),
        notAfterSeconds = readLe64(bytes, 24),
        issuer = bytes.copyOfRange(32, 64),
        subject = bytes.copyOfRange(64, 96),
        label = bytes.copyOfRange(HEADER_SIZE, prefix),
        signature = bytes.copyOfRange(prefix, bytes.size),
      )
    }

    internal fun putLe64(out: ByteArray, offset: Int, value: Long) {
      for (i in 0 until 8) out[offset + i] = (value ushr (8 * i)).toByte()
    }

    internal fun readLe64(bytes: ByteArray, offset: Int): Long {
      var value = 0L
      for (i in 0 until 8) value = value or ((bytes[offset + i].toLong() and 0xFF) shl (8 * i))
      return value
    }
  }
}

/** Why a credential or CRL did not verify; the UI shows one line per reason. */
enum class PopopxPecsArtifactFailure {
  MALFORMED,
  ISSUER_MISMATCH,
  IDENTITY_INELIGIBLE,
  IDENTITY_CORE_UNAVAILABLE,
  SIGNATURE,
  SIGNATURE_CORE_UNAVAILABLE,
  TIME,
}

/** `popopx_credential_issue_signed()`: derive the issuer from the seed, sign the encoded prefix. */
fun popopxPecsIssueCredential(
  issuerSeed: ByteArray,
  issuerPublicKey: ByteArray,
  subjectPublicKey: ByteArray,
  capabilities: Int,
  serial: Long,
  notBeforeSeconds: Long,
  notAfterSeconds: Long,
  label: ByteArray,
): PopopxPecsCredential? {
  if (issuerSeed.size != 32 || issuerPublicKey.size != ED25519_PUBLIC_BYTES) return null
  if (subjectPublicKey.size != ED25519_PUBLIC_BYTES) return null
  if (label.size > PopopxPecsCredential.MAX_LABEL) return null
  val selfIssued = issuerPublicKey.contentEquals(subjectPublicKey)
  val flags = if (selfIssued) 0x01 else 0
  val prefix = PopopxPecsCredential.encodePrefix(
    flags = flags,
    capabilities = capabilities,
    serial = serial,
    notBeforeSeconds = notBeforeSeconds,
    notAfterSeconds = notAfterSeconds,
    issuer = issuerPublicKey,
    subject = subjectPublicKey,
    label = label,
  )
  val signature = ed25519Sign(issuerSeed, prefix) ?: return null
  return PopopxPecsCredential(
    flags = flags,
    capabilities = capabilities,
    serial = serial,
    notBeforeSeconds = notBeforeSeconds,
    notAfterSeconds = notAfterSeconds,
    issuer = issuerPublicKey.copyOf(),
    subject = subjectPublicKey.copyOf(),
    label = label.copyOf(),
    signature = signature,
  )
}

/**
 * `popopx_credential_verify()`: anchor match, self-issued rule, Ed25519 over the prefix, and the
 * validity window at [nowSeconds]. A windowed credential fails at `nowSeconds == 0` just as the C
 * verifier does (`0 < not_before`).
 */
fun popopxPecsVerifyCredential(
  credential: PopopxPecsCredential,
  trustAnchor: ByteArray,
  nowSeconds: Long,
): PopopxPecsArtifactFailure? {
  if (trustAnchor.size != 32) return PopopxPecsArtifactFailure.MALFORMED
  if (!credential.issuer.contentEquals(trustAnchor)) return PopopxPecsArtifactFailure.ISSUER_MISMATCH
  val issuerEqualsSubject = credential.issuer.contentEquals(credential.subject)
  if (credential.isSelfIssued) {
    if (!issuerEqualsSubject) return PopopxPecsArtifactFailure.ISSUER_MISMATCH
  } else if (issuerEqualsSubject) {
    return PopopxPecsArtifactFailure.ISSUER_MISMATCH
  }
  // Strategy 2, both device identities, before any signature work — same predicate and order
  // as `popopx_credential_verify()` in the shared C core.
  for (key in listOf(credential.issuer, credential.subject)) {
    when (val verdict = popopxPecsIdentityEligible(key)) {
      is PopopxPecsIdentityVerdict.Eligible -> {}
      is PopopxPecsIdentityVerdict.Ineligible -> return PopopxPecsArtifactFailure.IDENTITY_INELIGIBLE
      is PopopxPecsIdentityVerdict.Unavailable -> return PopopxPecsArtifactFailure.IDENTITY_CORE_UNAVAILABLE
    }
  }
  when (popopxPecsEd25519Verify(trustAnchor, credential.encodedPrefix, credential.signature)) {
    PopopxPecsVerifyVerdict.Valid -> {}
    PopopxPecsVerifyVerdict.Invalid -> return PopopxPecsArtifactFailure.SIGNATURE
    is PopopxPecsVerifyVerdict.Unavailable -> return PopopxPecsArtifactFailure.SIGNATURE_CORE_UNAVAILABLE
  }
  if (nowSeconds < credential.notBeforeSeconds) return PopopxPecsArtifactFailure.TIME
  if (credential.notAfterSeconds != 0L && nowSeconds > credential.notAfterSeconds) {
    return PopopxPecsArtifactFailure.TIME
  }
  return null
}

// MARK: - PR revocation list

class PopopxPecsRevocationList(
  val epoch: Long,
  val issuedAtSeconds: Long,
  val ttlSeconds: Long,
  val issuer: ByteArray,
  /** `subject(32) || serial(u64)` pairs, serial `0` revokes every serial of that subject. */
  val entries: List<Pair<ByteArray, Long>>,
  val signature: ByteArray,
) {
  val encodedPrefix: ByteArray
    get() {
      val out = ByteArray(56 + entries.size * 40)
      out[0] = 'P'.code.toByte()
      out[1] = 'R'.code.toByte()
      out[2] = 1
      out[3] = 0
      out[4] = (epoch and 0xFF).toByte()
      out[5] = ((epoch ushr 8) and 0xFF).toByte()
      out[6] = ((epoch ushr 16) and 0xFF).toByte()
      out[7] = ((epoch ushr 24) and 0xFF).toByte()
      PopopxPecsCredential.putLe64(out, 8, issuedAtSeconds)
      out[16] = (ttlSeconds and 0xFF).toByte()
      out[17] = ((ttlSeconds ushr 8) and 0xFF).toByte()
      out[18] = ((ttlSeconds ushr 16) and 0xFF).toByte()
      out[19] = ((ttlSeconds ushr 24) and 0xFF).toByte()
      val count = entries.size
      out[20] = (count and 0xFF).toByte()
      out[21] = ((count ushr 8) and 0xFF).toByte()
      out[22] = ((count ushr 16) and 0xFF).toByte()
      out[23] = ((count ushr 24) and 0xFF).toByte()
      issuer.copyInto(out, 24)
      var offset = 56
      for ((subject, serial) in entries) {
        subject.copyInto(out, offset)
        PopopxPecsCredential.putLe64(out, offset + 32, serial)
        offset += 40
      }
      return out
    }

  val encoded: ByteArray get() = encodedPrefix + signature

  companion object {
    const val MAX_ENTRIES = 64

    /** Structural parse only, exactly like `popopx_crl_decode()`. */
    fun decode(bytes: ByteArray): PopopxPecsRevocationList? {
      if (bytes.size < 56 + ED25519_SIGNATURE_BYTES) return null
      if (bytes[0] != 'P'.code.toByte() || bytes[1] != 'R'.code.toByte() || bytes[2].toInt() != 1) {
        return null
      }
      val count = ((bytes[20].toInt() and 0xFF) or
        ((bytes[21].toInt() and 0xFF) shl 8) or
        ((bytes[22].toInt() and 0xFF) shl 16) or
        ((bytes[23].toInt() and 0xFF) shl 24))
      if (count > MAX_ENTRIES) return null
      val prefix = 56 + count * 40
      if (bytes.size != prefix + ED25519_SIGNATURE_BYTES) return null
      val entries = ArrayList<Pair<ByteArray, Long>>(count)
      for (i in 0 until count) {
        val offset = 56 + i * 40
        entries.add(bytes.copyOfRange(offset, offset + 32) to PopopxPecsCredential.readLe64(bytes, offset + 32))
      }
      return PopopxPecsRevocationList(
        epoch = ((bytes[4].toLong() and 0xFF) or
          ((bytes[5].toLong() and 0xFF) shl 8) or
          ((bytes[6].toLong() and 0xFF) shl 16) or
          ((bytes[7].toLong() and 0xFF) shl 24)),
        issuedAtSeconds = PopopxPecsCredential.readLe64(bytes, 8),
        ttlSeconds = ((bytes[16].toLong() and 0xFF) or
          ((bytes[17].toLong() and 0xFF) shl 8) or
          ((bytes[18].toLong() and 0xFF) shl 16) or
          ((bytes[19].toLong() and 0xFF) shl 24)),
        issuer = bytes.copyOfRange(24, 56),
        entries = entries,
        signature = bytes.copyOfRange(prefix, bytes.size),
      )
    }
  }
}

/** `popopx_crl_sign()`: fill the issuer from the signer, sign `[0, 56 + 40n)`. */
fun popopxPecsSignRevocationList(
  issuerSeed: ByteArray,
  issuerPublicKey: ByteArray,
  epoch: Long,
  issuedAtSeconds: Long,
  ttlSeconds: Long,
  entries: List<Pair<ByteArray, Long>>,
): PopopxPecsRevocationList? {
  if (issuerSeed.size != 32 || issuerPublicKey.size != ED25519_PUBLIC_BYTES) return null
  if (entries.isEmpty() || entries.size > PopopxPecsRevocationList.MAX_ENTRIES) return null
  if (entries.any { it.first.size != 32 }) return null
  if (epoch !in 1..0xFFFFFFFFL) return null
  val list = PopopxPecsRevocationList(
    epoch = epoch,
    issuedAtSeconds = issuedAtSeconds,
    ttlSeconds = ttlSeconds,
    issuer = issuerPublicKey.copyOf(),
    entries = entries.map { it.first.copyOf() to it.second },
    signature = ByteArray(0),
  )
  val signature = ed25519Sign(issuerSeed, list.encodedPrefix) ?: return null
  return PopopxPecsRevocationList(
    epoch = list.epoch,
    issuedAtSeconds = list.issuedAtSeconds,
    ttlSeconds = list.ttlSeconds,
    issuer = list.issuer,
    entries = list.entries,
    signature = signature,
  )
}

/** `popopx_crl_verify()` without the staleness gate; `nowSeconds == 0` disables the time policy. */
fun popopxPecsVerifyRevocationList(
  list: PopopxPecsRevocationList,
  trustAnchor: ByteArray,
  nowSeconds: Long,
): PopopxPecsArtifactFailure? {
  if (trustAnchor.size != 32) return PopopxPecsArtifactFailure.MALFORMED
  if (!list.issuer.contentEquals(trustAnchor)) return PopopxPecsArtifactFailure.ISSUER_MISMATCH
  // Strategy 2 on the signing anchor before any signature work — `popopx_crl_verify()` order.
  when (val verdict = popopxPecsIdentityEligible(trustAnchor)) {
    is PopopxPecsIdentityVerdict.Eligible -> {}
    is PopopxPecsIdentityVerdict.Ineligible -> return PopopxPecsArtifactFailure.IDENTITY_INELIGIBLE
    is PopopxPecsIdentityVerdict.Unavailable -> return PopopxPecsArtifactFailure.IDENTITY_CORE_UNAVAILABLE
  }
  when (popopxPecsEd25519Verify(trustAnchor, list.encodedPrefix, list.signature)) {
    PopopxPecsVerifyVerdict.Valid -> {}
    PopopxPecsVerifyVerdict.Invalid -> return PopopxPecsArtifactFailure.SIGNATURE
    is PopopxPecsVerifyVerdict.Unavailable -> return PopopxPecsArtifactFailure.SIGNATURE_CORE_UNAVAILABLE
  }
  if (nowSeconds != 0L) {
    if (nowSeconds < list.issuedAtSeconds) return PopopxPecsArtifactFailure.TIME
    if (list.ttlSeconds != 0L && nowSeconds - list.issuedAtSeconds > list.ttlSeconds) {
      return PopopxPecsArtifactFailure.TIME
    }
  }
  return null
}
