package chat.popopx.app.embedded

import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519PublicKey
import chat.popopx.common.crypto.hexDecode
import chat.popopx.common.crypto.hexEncode
import chat.popopx.common.embedded.POPOPX_PECS_BLE_SESSION_TIMEOUT_MS
import chat.popopx.common.embedded.POPOPX_PECS_PAIR_NONCE_BYTES
import chat.popopx.common.embedded.POPOPX_PECS_PAIR_OFFER_BYTES
import chat.popopx.common.embedded.PopopxDevicePairOffer
import chat.popopx.common.embedded.PopopxEmbeddedDeviceRecord
import chat.popopx.common.embedded.PopopxEmbeddedDeviceStore
import chat.popopx.common.embedded.PopopxEmbeddedLedger
import chat.popopx.common.embedded.PopopxPecsArtifactFailure
import chat.popopx.common.embedded.PopopxPecsBleFraming
import chat.popopx.common.embedded.PopopxPecsCaps
import chat.popopx.common.embedded.PopopxPecsChallengeBinding
import chat.popopx.common.embedded.PopopxPecsCredential
import chat.popopx.common.embedded.popopxPecsEd25519ToX25519Seed
import chat.popopx.common.embedded.popopxPecsEd25519ToX25519Public
import chat.popopx.common.embedded.PopopxPecsPairOffer
import chat.popopx.common.embedded.PopopxPecsPairUsedRing
import chat.popopx.common.embedded.PopopxPecsRevocationList
import chat.popopx.common.embedded.PopopxPecsScopes
import chat.popopx.common.embedded.popopxPecsX25519PublicFromScalar
import chat.popopx.common.embedded.popopxPecsIssueCredential
import chat.popopx.common.embedded.popopxPecsSignRevocationList
import chat.popopx.common.embedded.popopxPecsVerifyCredential
import chat.popopx.common.embedded.popopxPecsVerifyRevocationList
import chat.popopx.common.embedded.popopxEmbeddedSessionOffer
import chat.popopx.common.embedded.popopxPecsDeviceId
import chat.popopx.common.embedded.popopxPecsNodeId
import chat.popopx.common.embedded.popopxPecsPairUri
import com.popopxchat.popopx.withTempDir
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Byte-exact pins for the PECS v1.2.1 binary wire, produced by the embedded SDK itself
 * (`popopx_pairing_begin`, `popopx_credential_issue_signed`, `popopx_crl_sign` compiled from the
 * `popopx-embedded` tree and run through an independent C harness). Ed25519 is deterministic, so
 * any drift in the offer layout, the binding digests, the `PC`/`PR` encodings or the Ed→X map
 * fails here instead of failing against a real device.
 */
class PopopxPecsBinaryTest {
  private val ownerSeed: ByteArray = ByteArray(32) { it.toByte() }
  private val ownerPublic: ByteArray = requireNotNull(ed25519PublicKey(ownerSeed))
  private val deviceSeed: ByteArray = ByteArray(32) { (0x20 + it).toByte() }
  private val devicePublic: ByteArray = requireNotNull(ed25519PublicKey(deviceSeed))
  private val offerNonce: ByteArray = ByteArray(16) { it.toByte() }

  // MARK: - C oracle pins (seeds owner=0x00.., device=0x20.., nonce=0x00..0x0f)

  private val pinnedOwnerEd = "03a107bff3ce10be1d70dd18e74bc09967e4d6309ba50d5f1ddc8664125531b8"
  private val pinnedDeviceEd = "29acbae141bccaf0b22e1a94d34d0bc7361e526d0bfe12c89794bc9322966dd7"
  private val pinnedOwnerX = "4701d08488451f545a409fb58ae3e58581ca40ac3f7f114698cd71deac73ca01"
  private val pinnedOwnerNode = 5496471085465093974L
  private val pinnedPairUri =
    "popopx://pair?v=1&d=uCmsuuFBvMrwsi4alNNNC8c2HlJtC_4SyJeUvJMilm3XAAECAwQFBgcICQoLDA0ODw" +
      "C5VWkAAAAAcxG3L3YK_RAPWYBxEVtFnCQgTyfYjHoXn2QvFfDMSvunbZW0scBsVq4tTkGI4l3nnieykOORrVxrP7vpYPVkBw"
  private val pinnedPairingId = "78dea4ded0e2e0819c7e63084b2b33f934537e2dfa67be15ff16505d8b825954"
  private val pinnedOfferNonceHash = "a5e5d096cfcd37ff800998496c12483b5b94dd2f6fbaaac27646b7d36ae626a4"
  private val pinnedNotAfter = 1767225600L

  private val pinnedCredential =
    "50430100010000002a0000000000000000b955690000000000467d690000000003a107bff3ce10be1d70dd18e74bc099" +
      "67e4d6309ba50d5f1ddc8664125531b829acbae141bccaf0b22e1a94d34d0bc7361e526d0bfe12c89794bc9322966dd7" +
      "0c6f776e65722d646576696365554812237087d3c3af227fe63d6dd689792df24ea7de232548359b6a8476a1d6de3adb" +
      "ab52254c60b3dda85754fcb00ef760af16e863e6c6d25dd3660f024105"
  private val pinnedSelfCredential =
    "504301010100000007000000000000000000000000000000000000000000000003a107bff3ce10be1d70dd18e74bc099" +
      "67e4d6309ba50d5f1ddc8664125531b803a107bff3ce10be1d70dd18e74bc09967e4d6309ba50d5f1ddc8664125531b8" +
      "056f776e6572b9603b95b146a7c707dacad4ff588bf8342f4a38f240e9e518b3917da0ccd0a9927059a41b2bcb76649f" +
      "13c4fee12e8e38b14f39487fb3023fbdb44184c5b905"
  private val pinnedCrl =
    "505201000300000000b9556900000000000000000100000003a107bff3ce10be1d70dd18e74bc09967e4d6309ba50d5f" +
      "1ddc8664125531b829acbae141bccaf0b22e1a94d34d0bc7361e526d0bfe12c89794bc9322966dd72a000000000000007f" +
      "ca2a56ff8490f48d1e94e967e0ce58d7eea3e5e44c5d61d735847e4b4721af342cd8e3f62ecbd7dc9884a208c6c59a9a4f" +
      "755d9bb2e630dfeb1e8fd0291203"

  // MARK: - Ed25519 → X25519 (the pair `session.c` runs Noise with)

  @Test
  fun edToXMapMatchesTheCIdentityConversion() {
    assertEquals(pinnedOwnerEd, hexEncode(ownerPublic))
    assertEquals(pinnedDeviceEd, hexEncode(devicePublic))
    val mapped = requireNotNull(popopxPecsEd25519ToX25519Public(ownerPublic))
    assertEquals(pinnedOwnerX, hexEncode(mapped))
    // The clamped SHA-512(seed) scalar must produce the same u coordinate; the bind check in the
    // session relies on exactly this agreement.
    val scalar = requireNotNull(popopxPecsEd25519ToX25519Seed(ownerSeed))
    assertEquals(pinnedOwnerX, hexEncode(popopxPecsX25519PublicFromScalar(scalar)))
    assertEquals(pinnedOwnerNode, popopxPecsNodeId(ownerPublic))
  }

  @Test
  fun degenerateEdKeysAreRefused() {
    assertNull(popopxPecsEd25519ToX25519Public(ByteArray(31)))
    assertNull(popopxPecsEd25519ToX25519Seed(ByteArray(31)))
    // y >= p: little-endian all-ones with the sign bit masked is 2^255 - 1, above the field prime.
    assertNull(popopxPecsEd25519ToX25519Public(ByteArray(32) { 0xFF.toByte() }))
    // The node id is an unvalidated SHA-256 truncation (`popopx_peers.c`), not a key check: any
    // length hashes. Pin it with an independent JCA digest instead of assuming a refusal.
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(ByteArray(31))
    var expectedNode = 0L
    for (i in 0 until 8) expectedNode = expectedNode or ((digest[i].toLong() and 0xFF) shl (8 * i))
    assertEquals(expectedNode, popopxPecsNodeId(ByteArray(31)))
  }

  // MARK: - the 121-byte offer and its two binding digests

  @Test
  fun theCOfferDecodesAndItsBindingIsPinned() {
    val bytes = requireNotNull(base64UrlDecode(pinnedPairUri.substringAfter("&d=")))
    assertEquals(POPOPX_PECS_PAIR_OFFER_BYTES, bytes.size)
    val offer = requireNotNull(PopopxPecsPairOffer.decode(bytes))
    assertArrayEquals(devicePublic, offer.devicePublicKey)
    assertArrayEquals(offerNonce, offer.nonce)
    assertEquals(pinnedNotAfter, offer.notAfterSeconds)
    assertEquals(hexEncode(offerNonce), offer.nonceHex)
    assertEquals(popopxPecsDeviceId(devicePublic), offer.deviceId)
    assertEquals(pinnedPairingId, offer.binding.pairingIdHex)
    assertEquals(pinnedOfferNonceHash, offer.binding.offerNonceHashHex)
    // Re-encoding the decoded offer reproduces the C URI byte for byte (the carried signature is
    // part of the wire form).
    assertEquals(pinnedPairUri, popopxPecsPairUri(offer))
  }

  @Test
  fun theBindingFactoryAgreesWithTheDecodedOffer() {
    val byFields = requireNotNull(PopopxPecsChallengeBinding.create(devicePublic, offerNonce, pinnedNotAfter))
    assertEquals(pinnedPairingId, byFields.pairingIdHex)
    assertEquals(pinnedOfferNonceHash, byFields.offerNonceHashHex)
    val byRecord = requireNotNull(
      PopopxPecsPairOffer.fromRecord(devicePublic, offerNonce, pinnedNotAfter)
    )
    assertEquals(byFields, byRecord.binding)
    // Different bytes, different digests: the signed not_after is inside pairing_id.
    val other = requireNotNull(PopopxPecsChallengeBinding.create(devicePublic, offerNonce, pinnedNotAfter + 1))
    assertFalse(other.pairingIdHex == byFields.pairingIdHex)
    assertEquals(byFields.offerNonceHashHex, other.offerNonceHashHex)
    assertNull(PopopxPecsChallengeBinding.create(ByteArray(31), offerNonce, 0))
    assertNull(PopopxPecsChallengeBinding.create(devicePublic, ByteArray(15), 0))
    assertNull(PopopxPecsPairOffer.fromRecord(ByteArray(31), offerNonce, 0))
    assertNull(PopopxPecsPairOffer.fromRecord(devicePublic, ByteArray(17), 0))
  }

  @Test
  fun tamperedOffersAreRefusedWhole() {
    val bytes = requireNotNull(base64UrlDecode(pinnedPairUri.substringAfter("&d=")))
    fun flipped(index: Int, mask: Int) = bytes.copyOf().also { it[index] = (it[index].toInt() xor mask).toByte() }
    assertNull("magic", PopopxPecsPairOffer.decode(flipped(0, 0x01)))
    assertNull("public key", PopopxPecsPairOffer.decode(flipped(1, 0x01)))
    assertNull("nonce", PopopxPecsPairOffer.decode(flipped(33, 0x01)))
    assertNull("not_after", PopopxPecsPairOffer.decode(flipped(49, 0x01)))
    assertNull("signature", PopopxPecsPairOffer.decode(flipped(120, 0x01)))
    assertNull("truncated", PopopxPecsPairOffer.decode(bytes.copyOfRange(0, 120)))
    assertNull("padded", PopopxPecsPairOffer.decode(bytes + byteArrayOf(0)))
    assertNull("empty", PopopxPecsPairOffer.decode(ByteArray(0)))
  }

  @Test
  fun theOfferUriParserIsTheStrictContractNow() {
    assertEquals(pinnedPairUri, popopxPecsPairUri(requireNotNull(PopopxPecsPairOffer.decode(
      requireNotNull(base64UrlDecode(pinnedPairUri.substringAfter("&d=")))
    ))))
    assertNotNull(PopopxPecsPairOffer.fromUri(pinnedPairUri))

    // The v0.3 contract admits exactly one spelling: `popopx://pair?v=1&d=` in that byte order.
    // The old leniencies (sibling host, trimming, parameter reorder) are rejections now.
    val payload = pinnedPairUri.substringAfter("&d=")
    fun mustReject(uri: String?, why: String) = assertNull(why, PopopxPecsPairOffer.fromUri(uri ?: "null"))
    mustReject(pinnedPairUri.replace("popopx://pair?", "popopx://device-pair?"), "sibling host alias")
    mustReject(" \uFEFF\u200B" + pinnedPairUri + " ", "invisible prefix / trailing space")
    mustReject("popopx://pair?d=$payload&v=1", "parameter reorder")
    mustReject("https://pair?v=1&d=$payload", "https scheme")
    mustReject("POPOPX://pair?v=1&d=$payload", "uppercase scheme")
    mustReject("popopx://pairevil?v=1&d=$payload", "host prefix extension")
    mustReject("popopx://pair@evil.example?v=1&d=$payload", "host spoof")
    mustReject("popopx://pair?v=2&d=$payload", "version 2")
    mustReject("popopx://pair?d=$payload", "missing version")
    mustReject("popopx://pair?v=1&v=1&d=$payload", "duplicate version")
    mustReject("popopx://pair?v=1&d=$payload&d=$payload", "duplicate payload")
    mustReject("popopx://pair?v=1&d=$payload&x=1", "unknown parameter")
    mustReject("popopx://pair?v=1&d=$payload#frag", "fragment")
    mustReject("popopx://pair/sub?v=1&d=$payload", "path")
    mustReject("popopx://pair?v=1&d=!!!", "non-base64 payload")
    mustReject("popopx://pair?v=1&d=" + base64UrlEncode(ByteArray(120)), "short offer")
    mustReject(null, "null")
  }

  // MARK: - the binary PC credential (what the device adapter verifies)

  @Test
  fun theCCredentialBytesAreReproducedExactly() {
    val credential = requireNotNull(
      popopxPecsIssueCredential(
        issuerSeed = ownerSeed,
        issuerPublicKey = ownerPublic,
        subjectPublicKey = devicePublic,
        capabilities = PopopxPecsCaps.MESSAGE,
        serial = 42L,
        notBeforeSeconds = 1767225600L,
        notAfterSeconds = 1769817600L,
        label = "owner-device".encodeToByteArray(),
      )
    )
    assertEquals(173, credential.encoded.size)
    assertEquals(pinnedCredential, hexEncode(credential.encoded))
    assertFalse(credential.isSelfIssued)
    assertNull(popopxPecsVerifyCredential(credential, ownerPublic, 1767225700L))
    assertEquals(
      PopopxPecsArtifactFailure.TIME,
      popopxPecsVerifyCredential(credential, ownerPublic, 1767225599L),
    )
    assertEquals(
      PopopxPecsArtifactFailure.TIME,
      popopxPecsVerifyCredential(credential, ownerPublic, 1769817601L),
    )
    assertEquals(
      PopopxPecsArtifactFailure.ISSUER_MISMATCH,
      popopxPecsVerifyCredential(credential, devicePublic, 1767225700L),
    )
  }

  @Test
  fun theSelfIssuedCCredentialIsPinnedAndVerified() {
    val credential = requireNotNull(
      popopxPecsIssueCredential(
        issuerSeed = ownerSeed,
        issuerPublicKey = ownerPublic,
        subjectPublicKey = ownerPublic,
        capabilities = PopopxPecsCaps.MESSAGE,
        serial = 7L,
        notBeforeSeconds = 0L,
        notAfterSeconds = 0L,
        label = "owner".encodeToByteArray(),
      )
    )
    assertEquals(166, credential.encoded.size)
    assertEquals(pinnedSelfCredential, hexEncode(credential.encoded))
    assertTrue(credential.isSelfIssued)
    assertNull(popopxPecsVerifyCredential(credential, ownerPublic, 0L))
    assertNull(popopxPecsVerifyCredential(credential, ownerPublic, 2_000_000_000L))
    // A windowed credential is unusable at now == 0, exactly like the C verifier (`0 < not_before`).
    val windowed = PopopxPecsCredential.decode(requireNotNull(hexDecode(pinnedCredential, 173)))
    requireNotNull(windowed)
    assertEquals(
      PopopxPecsArtifactFailure.TIME,
      popopxPecsVerifyCredential(windowed, ownerPublic, 0L),
    )
  }

  @Test
  fun credentialDecodePinsAndRefusals() {
    val bytes = requireNotNull(hexDecode(pinnedCredential, 173))
    val decoded = requireNotNull(PopopxPecsCredential.decode(bytes))
    assertEquals(0, decoded.flags)
    assertEquals(PopopxPecsCaps.MESSAGE, decoded.capabilities)
    assertEquals(42L, decoded.serial)
    assertEquals(1767225600L, decoded.notBeforeSeconds)
    assertEquals(1769817600L, decoded.notAfterSeconds)
    assertArrayEquals(ownerPublic, decoded.issuer)
    assertArrayEquals(devicePublic, decoded.subject)
    assertEquals("owner-device", decoded.label.decodeToString())
    assertArrayEquals(bytes, decoded.encoded)

    assertNull("short", PopopxPecsCredential.decode(bytes.copyOfRange(0, 172)))
    assertNull("magic", PopopxPecsCredential.decode(bytes.copyOf().also { it[0] = 'X'.code.toByte() }))
    assertNull("version", PopopxPecsCredential.decode(bytes.copyOf().also { it[2] = 2.toByte() }))
    assertNull("label too long", PopopxPecsCredential.decode(bytes.copyOf().also { it[96] = 33 }))

    // A header byte flip keeps the structure but breaks the signature.
    val tampered = requireNotNull(PopopxPecsCredential.decode(bytes.copyOf().also { it[4] = (it[4] + 1).toByte() }))
    assertEquals(
      PopopxPecsArtifactFailure.SIGNATURE,
      popopxPecsVerifyCredential(tampered, ownerPublic, 1767225700L),
    )
  }

  @Test
  fun credentialIssueRefusesInvalidInputs() {
    fun issue(
      subject: ByteArray = devicePublic,
      capabilities: Int = PopopxPecsCaps.MESSAGE,
      label: ByteArray = "device".encodeToByteArray(),
      seed: ByteArray = ownerSeed,
      publicKey: ByteArray = ownerPublic,
    ) = popopxPecsIssueCredential(seed, publicKey, subject, capabilities, 1L, 0L, 0L, label)

    assertNull("short subject", issue(subject = ByteArray(31)))
    assertNull("33-byte label", issue(label = ByteArray(33)))
    assertNull("short seed", issue(seed = ByteArray(31)))
    assertNull("short issuer public", issue(publicKey = ByteArray(31)))
    assertNotNull(issue())
    assertNotNull("32-byte label fits", issue(label = ByteArray(32) { 'a'.code.toByte() }))
  }

  @Test
  fun crossIssuedAndSelfFlagsMustAgree() {
    val issuerEqualsSubject = PopopxPecsCredential.decode(
      PopopxPecsCredential.encodePrefix(
        flags = 0,
        capabilities = PopopxPecsCaps.MESSAGE,
        serial = 1,
        notBeforeSeconds = 0,
        notAfterSeconds = 0,
        issuer = ownerPublic,
        subject = ownerPublic,
        label = ByteArray(0),
      ) + ByteArray(64)
    )
    assertEquals(
      PopopxPecsArtifactFailure.ISSUER_MISMATCH,
      popopxPecsVerifyCredential(requireNotNull(issuerEqualsSubject), ownerPublic, 1L),
    )
    val selfFlagWithForeignSubject = PopopxPecsCredential.decode(
      PopopxPecsCredential.encodePrefix(
        flags = 0x01,
        capabilities = PopopxPecsCaps.MESSAGE,
        serial = 1,
        notBeforeSeconds = 0,
        notAfterSeconds = 0,
        issuer = ownerPublic,
        subject = devicePublic,
        label = ByteArray(0),
      ) + ByteArray(64)
    )
    assertEquals(
      PopopxPecsArtifactFailure.ISSUER_MISMATCH,
      popopxPecsVerifyCredential(requireNotNull(selfFlagWithForeignSubject), ownerPublic, 1L),
    )
  }

  @Test
  fun capsFollowTheWalletScopes() {
    assertEquals(PopopxPecsCaps.MESSAGE, PopopxPecsCaps.of(emptyList()))
    assertEquals(PopopxPecsCaps.MESSAGE, PopopxPecsCaps.of(listOf(PopopxPecsScopes.SENSOR_READ)))
    val relay = PopopxPecsCaps.of(listOf(PopopxPecsScopes.D2D_RELAY))
    assertTrue(relay and PopopxPecsCaps.MESSAGE != 0)
    assertTrue(relay and PopopxPecsCaps.ROUTE != 0)
    assertTrue(relay and PopopxPecsCaps.RELAY != 0)
    assertTrue(relay and PopopxPecsCaps.PAIR == 0)
  }

  // MARK: - the binary PR revocation list

  @Test
  fun theCCrlBytesAreReproducedExactly() {
    val crl = requireNotNull(
      popopxPecsSignRevocationList(
        issuerSeed = ownerSeed,
        issuerPublicKey = ownerPublic,
        epoch = 3L,
        issuedAtSeconds = 1767225600L,
        ttlSeconds = 0L,
        entries = listOf(devicePublic to 42L),
      )
    )
    assertEquals(160, crl.encoded.size)
    assertEquals(pinnedCrl, hexEncode(crl.encoded))
    assertNull(popopxPecsVerifyRevocationList(crl, ownerPublic, 1767225700L))
    assertNull("now == 0 disables the time policy", popopxPecsVerifyRevocationList(crl, ownerPublic, 0L))
    assertEquals(
      PopopxPecsArtifactFailure.TIME,
      popopxPecsVerifyRevocationList(crl, ownerPublic, 1767225599L),
    )
    assertEquals(
      PopopxPecsArtifactFailure.ISSUER_MISMATCH,
      popopxPecsVerifyRevocationList(crl, devicePublic, 1767225700L),
    )
  }

  @Test
  fun crlDecodePinsAndRefusals() {
    val bytes = requireNotNull(hexDecode(pinnedCrl, 160))
    val decoded = requireNotNull(PopopxPecsRevocationList.decode(bytes))
    assertEquals(3L, decoded.epoch)
    assertEquals(1767225600L, decoded.issuedAtSeconds)
    assertEquals(0L, decoded.ttlSeconds)
    assertArrayEquals(ownerPublic, decoded.issuer)
    assertEquals(1, decoded.entries.size)
    assertArrayEquals(devicePublic, decoded.entries[0].first)
    assertEquals(42L, decoded.entries[0].second)
    assertArrayEquals(bytes, decoded.encoded)

    assertNull("short", PopopxPecsRevocationList.decode(bytes.copyOfRange(0, 159)))
    assertNull("magic", PopopxPecsRevocationList.decode(bytes.copyOf().also { it[0] = 'Q'.code.toByte() }))
    assertNull("version", PopopxPecsRevocationList.decode(bytes.copyOf().also { it[2] = 2.toByte() }))
    val overCount = bytes.copyOf().also { it[20] = 65.toByte() } // count=65 with a 1-entry body
    assertNull("count disagrees with length", PopopxPecsRevocationList.decode(overCount))

    val tampered = requireNotNull(PopopxPecsRevocationList.decode(bytes.copyOf().also { it[8] = (it[8] + 1).toByte() }))
    assertEquals(
      PopopxPecsArtifactFailure.SIGNATURE,
      popopxPecsVerifyRevocationList(tampered, ownerPublic, 1767225700L),
    )
  }

  @Test
  fun crlSignerRefusesDegenerateDocuments() {
    fun sign(
      epoch: Long = 1L,
      ttl: Long = 0L,
      entries: List<Pair<ByteArray, Long>> = listOf(devicePublic to 1L),
    ) = popopxPecsSignRevocationList(ownerSeed, ownerPublic, epoch, 1767225600L, ttl, entries)

    assertNull("epoch 0", sign(epoch = 0L))
    assertNull("epoch over u32", sign(epoch = 0x1_0000_0000L))
    assertNull("empty", sign(entries = emptyList()))
    assertNull("short subject", sign(entries = listOf(ByteArray(31) to 1L)))
    assertNull(
      "65 entries",
      sign(entries = (0 until 65).map { ByteArray(32) { b -> (it + b).toByte() } to it.toLong() }),
    )
    val full = sign(entries = (0 until 64).map { ByteArray(32) { b -> (it + b).toByte() } to it.toLong() })
    assertNotNull("64 entries", full)
    assertEquals(56 + 64 * 40 + 64, full!!.encoded.size)
  }

  @Test
  fun aFreshTtlWindowIsEnforced() {
    val crl = requireNotNull(
      popopxPecsSignRevocationList(ownerSeed, ownerPublic, 1L, 1767225600L, 3600L, listOf(devicePublic to 1L))
    )
    assertNull(popopxPecsVerifyRevocationList(crl, ownerPublic, 1767229200L))
    assertEquals(
      PopopxPecsArtifactFailure.TIME,
      popopxPecsVerifyRevocationList(crl, ownerPublic, 1767229201L),
    )
  }

  // MARK: - BLE profile boundaries

  @Test
  fun theProfileCrlCeilingIsSixteenEntries() {
    // v0.3: any CRL at or below 760 bytes can be pushed — the 'P' whole-CRL form when it fits one
    // write, BEGIN/CHUNK/COMPLETE fragments otherwise; the in-memory 64-entry cap is not the wire cap.
    assertEquals(760, chat.popopx.common.embedded.POPOPX_PECS_CRL_MAX_SIZE)
    assertEquals(120, chat.popopx.common.embedded.POPOPX_PECS_CRL_MIN_SIZE)
    assertEquals(16, chat.popopx.common.embedded.POPOPX_PECS_CRL_MAX_ENTRIES)
    assertEquals(30_000L, POPOPX_PECS_BLE_SESSION_TIMEOUT_MS)
  }

  @Test
  fun framingEncodesTheLengthPrefixWithinTheProfileWindow() {
    assertNull(PopopxPecsBleFraming.encode(ByteArray(33)))
    assertNull(PopopxPecsBleFraming.encode(ByteArray(1025)))
    val min = requireNotNull(PopopxPecsBleFraming.encode(ByteArray(34)))
    assertEquals(36, min.size)
    assertEquals(34, min[0].toInt() and 0xFF)
    assertEquals(0, min[1].toInt() and 0xFF)
    val max = requireNotNull(PopopxPecsBleFraming.encode(ByteArray(1024)))
    assertEquals(0x00, max[0].toInt())
    assertEquals(0x04, max[1].toInt())
  }

  @Test
  fun splittingChunksEveryBoundary() {
    val unit = ByteArray(5) { it.toByte() }
    assertEquals(0, requireNotNull(PopopxPecsBleFraming.split(ByteArray(0), 4)).size)
    assertNull(PopopxPecsBleFraming.split(unit, 0))
    val single = requireNotNull(PopopxPecsBleFraming.split(unit, 5))
    assertEquals(1, single.size)
    assertArrayEquals(unit, single[0])
    assertArrayEquals(unit, requireNotNull(PopopxPecsBleFraming.split(unit, 6)).single())
    val chunks = requireNotNull(PopopxPecsBleFraming.split(unit, 2))
    assertEquals(listOf(2, 2, 1), chunks.map { it.size })
    assertArrayEquals(unit, chunks.fold(ByteArray(0)) { acc, chunk -> acc + chunk })
  }

  @Test
  fun reassemblyHandlesFragmentsResyncAndBatching() {
    val first = ByteArray(40) { (it * 3).toByte() }
    val second = ByteArray(34) { (0xFF - it).toByte() }
    val stream = requireNotNull(PopopxPecsBleFraming.encode(first)) + requireNotNull(PopopxPecsBleFraming.encode(second))

    // One byte at a time: exactly two frames out, in order.
    val bytewise = PopopxPecsBleFraming.Reassembler()
    val bytewiseFrames = ArrayList<ByteArray>()
    for (byte in stream) bytewiseFrames += bytewise.offer(byteArrayOf(byte))
    assertEquals(2, bytewiseFrames.size)
    assertArrayEquals(first, bytewiseFrames[0])
    assertArrayEquals(second, bytewiseFrames[1])

    // Both frames in one notification.
    assertEquals(2, PopopxPecsBleFraming.Reassembler().offer(stream).size)

    // An invalid prefix resets the stream and the next valid unit still parses.
    val resync = PopopxPecsBleFraming.Reassembler()
    assertTrue(resync.offer(byteArrayOf(0x21, 0x00)).isEmpty())
    val after = resync.offer(requireNotNull(PopopxPecsBleFraming.encode(first)))
    assertEquals(1, after.size)
    assertArrayEquals(first, after[0])

    // A completed frame followed by a partial one: the first is delivered now, the rest later.
    val trailing = PopopxPecsBleFraming.Reassembler()
    val encodedSecond = requireNotNull(PopopxPecsBleFraming.encode(second))
    val split = trailing.offer(requireNotNull(PopopxPecsBleFraming.encode(first)) + encodedSecond.copyOfRange(0, 10))
    assertEquals(1, split.size)
    assertArrayEquals(first, split[0])
    val rest = trailing.offer(encodedSecond.copyOfRange(10, encodedSecond.size))
    assertEquals(1, rest.size)
    assertArrayEquals(second, rest[0])
    // Nothing is pending any more.
    assertTrue(trailing.offer(ByteArray(0)).isEmpty())
  }

  // MARK: - the consumed-challenge ring the store persists

  @Test
  fun theReplayRingMatchesEitherDigestAndEvictsOldest() {
    val a = requireNotNull(PopopxPecsChallengeBinding.create(devicePublic, ByteArray(16) { 1 }, 0))
    val b = requireNotNull(PopopxPecsChallengeBinding.create(devicePublic, ByteArray(16) { 2 }, 0))
    var ring = PopopxPecsPairUsedRing.EMPTY
    assertFalse(ring.contains(a))
    ring = ring.consume(a)
    assertTrue(ring.contains(a))
    assertFalse(ring.contains(b))
    // OR-match: an entry whose nonce hash matches counts even with a different pairing id.
    val nonceTwin = PopopxPecsPairUsedRing(
      listOf(PopopxPecsPairUsedRing.Entry("00".repeat(32), a.offerNonceHashHex))
    )
    assertTrue(nonceTwin.contains(a))
    val idTwin = PopopxPecsPairUsedRing(
      listOf(PopopxPecsPairUsedRing.Entry(a.pairingIdHex, "00".repeat(32)))
    )
    assertTrue(idTwin.contains(a))

    for (i in 0 until 6) {
      ring = ring.consume(requireNotNull(PopopxPecsChallengeBinding.create(devicePublic, ByteArray(16) { (10 + i).toByte() }, 0)))
    }
    assertEquals(PopopxPecsPairUsedRing.CAPACITY, ring.toList().size)
    assertFalse("evicted after eight consumes", ring.contains(a))
  }

  @Test
  fun theReplayRingSurvivesTheLedgerCodec() {
    withTempDir { dir ->
      val file = dir.resolve("popopx-embedded-devices.json").toFile()
      val binding = requireNotNull(PopopxPecsChallengeBinding.create(devicePublic, offerNonce, pinnedNotAfter))
      val ledger = PopopxEmbeddedLedger(epoch = 0, devices = emptyList(), crlJson = null)
        .let { it.copy(pairUsed = it.pairUsed.consume(binding)) }
      PopopxEmbeddedDeviceStore.writeTo(file, ledger)
      val back = PopopxEmbeddedDeviceStore.loadFrom(file)
      assertTrue(back.pairUsed.contains(binding))
      assertEquals(binding.pairingIdHex, back.pairUsed.toList().single().pairingIdHex)

      // A corrupt ring entry is dropped without taking the ledger down.
      file.writeText(
        "{\"epoch\":1,\"devices\":[],\"pairUsed\":[{\"pairingId\":\"zz\",\"offerNonceHash\":\"00\"}]}"
      )
      val salvaged = PopopxEmbeddedDeviceStore.loadFrom(file)
      assertEquals(1L, salvaged.epoch)
      assertTrue(salvaged.pairUsed.toList().isEmpty())
    }
  }

  @Test
  fun theSessionOfferRebuildsTheStoredChallenge() {
    val record = PopopxEmbeddedDeviceRecord(
      deviceId = popopxPecsDeviceId(devicePublic),
      devicePublicKeyB64 = base64UrlEncode(devicePublic),
      displayName = "Green Node",
      chip = "ESP32-S3",
      scopes = PopopxPecsScopes.ALL,
      transports = listOf("wifi", "ble"),
      nonceHex = hexEncode(offerNonce),
      issuedAtMs = pinnedNotAfter * 1000L,
      expiresAtMs = pinnedNotAfter * 1000L,
      issuedCrlEpoch = 0,
      grantJson = "{}",
      lanAddress = null,
      port = null,
      revokedAtMs = null,
      pairingIdHex = pinnedPairingId,
      offerNonceHashHex = pinnedOfferNonceHash,
    )
    val offer = requireNotNull(popopxEmbeddedSessionOffer(record))
    assertArrayEquals(devicePublic, offer.devicePublicKey)
    assertArrayEquals(offerNonce, offer.nonce)
    assertEquals(pinnedNotAfter, offer.notAfterSeconds)
    assertEquals(pinnedPairingId, offer.binding.pairingIdHex)
    assertEquals(pinnedOfferNonceHash, offer.binding.offerNonceHashHex)

    assertNull(popopxEmbeddedSessionOffer(record.copy(nonceHex = "abcd")))
    assertNull(popopxEmbeddedSessionOffer(record.copy(devicePublicKeyB64 = "not-base64!")))
  }

  @Test
  fun theDeviceIdAndNonceConstantsAreWhatTheWireUses() {
    assertEquals(16, POPOPX_PECS_PAIR_NONCE_BYTES)
    val id = popopxPecsDeviceId(devicePublic)
    assertTrue(id.matches(Regex("POPX-[0-9A-HJKMNP-TV-Z]{4}(-[0-9A-HJKMNP-TV-Z]{4}){3}")))
    assertEquals(id, popopxPecsDeviceId(devicePublic))
    assertFalse(id == popopxPecsDeviceId(ownerPublic))
  }
}
