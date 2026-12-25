package chat.popopx.app.embedded

import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519PublicKey
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.crypto.hexDecode
import chat.popopx.common.crypto.hexEncode
import chat.popopx.common.embedded.POPOPX_PECS_AUTH_PREFIX
import chat.popopx.common.embedded.POPOPX_PECS_CRL_TYPE
import chat.popopx.common.embedded.POPOPX_PECS_GRANT_TYPE
import chat.popopx.common.embedded.PopopxDevicePairOffer
import chat.popopx.common.embedded.PopopxEmbeddedDeviceRecord
import chat.popopx.common.embedded.PopopxEmbeddedDeviceStore
import chat.popopx.common.embedded.PopopxEmbeddedLedger
import chat.popopx.common.embedded.PopopxPecsCrlEntry
import chat.popopx.common.embedded.PopopxPecsCrlFragmenter
import chat.popopx.common.embedded.PopopxPecsOwnerKey
import chat.popopx.common.embedded.PopopxPecsRevocationList
import chat.popopx.common.embedded.PopopxPecsScopes
import chat.popopx.common.embedded.PopopxPecsTransports
import chat.popopx.common.embedded.PopopxPecsValidity
import chat.popopx.common.embedded.buildPopopxAuthorizationGrant
import chat.popopx.common.embedded.buildPopopxCrl
import chat.popopx.common.embedded.embeddedBinaryCrlEntries
import chat.popopx.common.embedded.embeddedCrlEntries
import chat.popopx.common.embedded.popopxPecsBleWriteCapacity
import chat.popopx.common.embedded.popopxPecsDatagram
import chat.popopx.common.embedded.popopxPecsEnvelopeType
import chat.popopx.common.embedded.popopxPecsIsoSecond
import chat.popopx.common.embedded.popopxPecsOwnerId
import chat.popopx.common.embedded.popopxPecsSignRevocationList
import chat.popopx.common.embedded.revokeEmbeddedDevice
import chat.popopx.common.embedded.verifyPopopxSignedEnvelope
import com.popopxchat.popopx.withTempDir
import com.russhwolf.settings.PropertiesSettings
import java.time.Instant
import java.util.Properties
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Byte-exact pins for the PECS v1.0 owner side. The grant and CRL vectors were computed with an
 * independent Ed25519 implementation (Python `cryptography`, RFC 8032 deterministic sign) over the
 * same canonical bytes the web provisioning demo signs, so a drift in key order, escaping, base64url
 * or the `ed25519:` envelope spelling fails here instead of failing against a real device.
 */
class PopopxPecsTest {
  private val ownerSeed: ByteArray = ByteArray(32) { it.toByte() }
  private val ownerPublic: ByteArray = requireNotNull(ed25519PublicKey(ownerSeed))
  private val deviceSeed: ByteArray = ByteArray(32) { (0x20 + it).toByte() }
  private val devicePublic: ByteArray = requireNotNull(ed25519PublicKey(deviceSeed))

  private val issueMs = Instant.parse("2026-12-06T12:00:00Z").toEpochMilli()
  private val revokeMs = Instant.parse("2026-12-06T12:05:00Z").toEpochMilli()

  private val pinnedGrantCanonical =
    "{\"crl_epoch\":0,\"device_public_key\":\"ed25519:Kay64UG8yvCyLhqU000LxzYeUm0L_hLIl5S8kyKWbdc\"," +
      "\"expires_at\":\"2026-12-13T12:00:00Z\",\"issued_at\":\"2026-12-06T12:00:00Z\",\"issuer\":\"popx:owner:56475aa7\"," +
      "\"nonce\":\"7c2b91d0a4e8\",\"scopes\":[\"sensor.read\",\"gpio.control\",\"d2d.relay\",\"ota.verify\"]," +
      "\"subject\":\"popx:device:POPX-7F2C-9A31-B4E8-D05C\",\"transports\":[\"wifi\",\"ble\",\"can\"]," +
      "\"type\":\"POPOPX_AUTHORIZATION\",\"v\":1}"

  private val pinnedGrantSignature =
    "MFefV-7JFjLVS-zzYDK561f5uVTssUoy6lx-4MMec9Hb8BH1OHsxyBSZNIcLdMiL9gpxCtrF4EBZ08ylgQaYAw"

  private val pinnedCrlCanonical =
    "{\"entries\":[{\"id\":\"POPX-7F2C-9A31-B4E8-D05C\"," +
      "\"key_sha256\":\"24f6ed6acbfe1009c030d7ca567c33ca4830911498236b5561a6c82abec5de28\"," +
      "\"reason\":\"owner-revoked\",\"revoked_at\":\"2026-12-06T12:05:00Z\"}]," +
      "\"epoch\":1,\"issued_at\":\"2026-12-06T12:05:00Z\",\"type\":\"POPOPX_CRL\",\"v\":1}"

  private val pinnedCrlSignature =
    "2jBQvEAm8p0fwvKNIhIf7czN8GaSPW-oEAtfGmcoHe_GwQp-WmjrdUCLi6o9PhBuR-yTg9KDrKAeGQB7k9XBAg"

  private fun pinnedGrant() = requireNotNull(
    buildPopopxAuthorizationGrant(
      ownerSeed = ownerSeed,
      ownerPublicKey = ownerPublic,
      deviceId = "POPX-7F2C-9A31-B4E8-D05C",
      devicePublicKey = devicePublic,
      scopes = PopopxPecsScopes.ALL,
      transports = PopopxPecsTransports.ALL,
      nonceHex = "7c2b91d0a4e8",
      issuedAtMs = issueMs,
      expiresAtMs = issueMs + PopopxPecsValidity.DAYS_7.millis,
      crlEpoch = 0,
    )
  )

  private fun pinnedCrl() = requireNotNull(
    buildPopopxCrl(
      ownerSeed = ownerSeed,
      ownerPublicKey = ownerPublic,
      epoch = 1,
      issuedAtMs = revokeMs,
      entries = listOf(
        PopopxPecsCrlEntry(
          id = "POPX-7F2C-9A31-B4E8-D05C",
          keySha256Hex = "24f6ed6acbfe1009c030d7ca567c33ca4830911498236b5561a6c82abec5de28",
          revokedAt = "2026-12-06T12:05:00Z",
          reason = "owner-revoked",
        )
      ),
    )
  )

  private fun record(id: String, revokedAtMs: Long? = null, expiresAtMs: Long = issueMs + PopopxPecsValidity.DAYS_7.millis) =
    PopopxEmbeddedDeviceRecord(
      deviceId = id,
      devicePublicKeyB64 = base64UrlEncode(devicePublic),
      displayName = "Green Node",
      chip = "ESP32-S3",
      scopes = PopopxPecsScopes.ALL,
      transports = listOf("wifi", "ble"),
      nonceHex = "7c2b91d0a4e8",
      issuedAtMs = issueMs,
      expiresAtMs = expiresAtMs,
      issuedCrlEpoch = 0,
      grantJson = pinnedGrant().envelopeJson,
      lanAddress = "192.168.1.50",
      port = 47821,
      revokedAtMs = revokedAtMs,
    )

  // MARK: - primitives and key derivation

  @Test
  fun rfc8032VectorOneStillHolds() {
    val seed = requireNotNull(hexDecode("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60", 32))
    val publicKey = requireNotNull(ed25519PublicKey(seed))
    assertEquals("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", hexEncode(publicKey))
    val signature = requireNotNull(ed25519Sign(seed, ByteArray(0)))
    assertEquals(
      "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd" +
        "25bf5f0595bbe24655141438e7a100b",
      hexEncode(signature),
    )
  }

  @Test
  fun ownerSeedDerivesThePinnedIdentity() {
    assertEquals("A6EHv_POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg", base64UrlEncode(ownerPublic))
    assertEquals("popx:owner:56475aa7", popopxPecsOwnerId(ownerPublic))
  }

  @Test
  fun ownerSeedMintsOnceAndReadsBack() {
    // The desktop global settings writes to the developer's real preferences, so this fixture
    // injects an in-memory store like the commerce/eco tests do.
    val defaults = PropertiesSettings(Properties()) { }
    val first = requireNotNull(PopopxPecsOwnerKey.seed(defaults))
    assertEquals(32, first.size)
    assertNotNull(ed25519PublicKey(first))
    val second = requireNotNull(PopopxPecsOwnerKey.seed(defaults))
    assertArrayEquals(first, second)
  }

  // MARK: - grant

  @Test
  fun grantCanonicalBytesAndSignatureArePinned() {
    val grant = pinnedGrant()
    assertEquals(pinnedGrantCanonical, grant.canonicalBody)
    assertEquals(pinnedGrantSignature, grant.signatureB64u)
    assertEquals("ed25519:" + base64UrlEncode(ownerPublic), "ed25519:" + grant.ownerPublicKeyB64u)
  }

  @Test
  fun grantEnvelopeVerifiesAndCarriesItsType() {
    val grant = pinnedGrant()
    assertTrue(verifyPopopxSignedEnvelope(grant.envelopeJson))
    assertEquals(POPOPX_PECS_GRANT_TYPE, popopxPecsEnvelopeType(grant.envelopeJson))
    // The envelope is the body plus the two transport members, in canonical key order.
    assertTrue(grant.envelopeJson.startsWith("{\"crl_epoch\":0,"))
    assertTrue(grant.envelopeJson.contains("\"owner_public_key\":\"ed25519:"))
    assertTrue(grant.envelopeJson.contains("\"signature\":\"ed25519:"))
  }

  @Test
  fun tamperedGrantIsRejected() {
    val grant = pinnedGrant()
    val tampered = grant.envelopeJson.replace("sensor.read", "sensor.reaD")
    assertFalse(tampered == grant.envelopeJson)
    assertFalse(verifyPopopxSignedEnvelope(tampered))
  }

  @Test
  fun scopesCanonicalizeToTheFixedOrder() {
    val grant = requireNotNull(
      buildPopopxAuthorizationGrant(
        ownerSeed = ownerSeed,
        ownerPublicKey = ownerPublic,
        deviceId = "POPX-7F2C-9A31-B4E8-D05C",
        devicePublicKey = devicePublic,
        scopes = listOf("ota.verify", "sensor.read", "unknown.scope"),
        transports = listOf("ble", "wifi"),
        nonceHex = "7c2b91d0a4e8",
        issuedAtMs = issueMs,
        expiresAtMs = issueMs + PopopxPecsValidity.DAYS_7.millis,
        crlEpoch = 0,
      )
    )
    assertEquals(listOf("sensor.read", "ota.verify"), grant.body.scopes)
    assertEquals(listOf("wifi", "ble"), grant.body.transports)
  }

  @Test
  fun grantBuilderRefusesInvalidInputs() {
    val otherOwner = requireNotNull(ed25519PublicKey(ByteArray(32) { (0x40 + it).toByte() }))
    fun build(
      ownerPublicKey: ByteArray = ownerPublic,
      scopes: Collection<String> = PopopxPecsScopes.ALL,
      nonceHex: String = "7c2b91d0a4e8",
      issuedAtMs: Long = issueMs,
      expiresAtMs: Long = issueMs + PopopxPecsValidity.DAYS_7.millis,
    ) = buildPopopxAuthorizationGrant(
      ownerSeed = ownerSeed,
      ownerPublicKey = ownerPublicKey,
      deviceId = "POPX-7F2C-9A31-B4E8-D05C",
      devicePublicKey = devicePublic,
      scopes = scopes,
      transports = PopopxPecsTransports.ALL,
      nonceHex = nonceHex,
      issuedAtMs = issuedAtMs,
      expiresAtMs = expiresAtMs,
      crlEpoch = 0,
    )

    assertNull("owner key that does not derive must refuse", build(ownerPublicKey = otherOwner))
    assertNull("no scope must refuse", build(scopes = emptyList()))
    assertNull("short nonce must refuse", build(nonceHex = "abcd"))
    assertNull("non-hex nonce must refuse", build(nonceHex = "zzzzzzzz"))
    assertNull("expiry before issue must refuse", build(expiresAtMs = issueMs))
    assertNotNull(build())
  }

  // MARK: - CRL

  @Test
  fun crlCanonicalBytesAndSignatureArePinned() {
    val crl = pinnedCrl()
    assertEquals(pinnedCrlCanonical, crl.canonicalBody)
    assertEquals(pinnedCrlSignature, crl.signatureB64u)
  }

  @Test
  fun crlEnvelopeVerifiesAndRefusesTampering() {
    val crl = pinnedCrl()
    assertTrue(verifyPopopxSignedEnvelope(crl.envelopeJson))
    assertEquals(POPOPX_PECS_CRL_TYPE, popopxPecsEnvelopeType(crl.envelopeJson))
    val tampered = crl.envelopeJson.replace("\"epoch\":1", "\"epoch\":0")
    assertFalse(tampered == crl.envelopeJson)
    assertFalse(verifyPopopxSignedEnvelope(tampered))
  }

  @Test
  fun crlBuilderRefusesDegenerateDocuments() {
    fun entry(id: String = "POPX-7F2C-9A31-B4E8-D05C", keyHash: String = "00".repeat(32)) =
      PopopxPecsCrlEntry(id = id, keySha256Hex = keyHash, revokedAt = "2026-12-06T12:05:00Z", reason = "owner-revoked")
    assertNull("empty entry list", buildPopopxCrl(ownerSeed, ownerPublic, 1, revokeMs, emptyList()))
    assertNull("epoch below one", buildPopopxCrl(ownerSeed, ownerPublic, 0, revokeMs, listOf(entry())))
    assertNull("bad key hash", buildPopopxCrl(ownerSeed, ownerPublic, 1, revokeMs, listOf(entry(keyHash = "abc"))))
    assertNull("bad device id", buildPopopxCrl(ownerSeed, ownerPublic, 1, revokeMs, listOf(entry(id = "bad id!"))))
    assertNotNull(buildPopopxCrl(ownerSeed, ownerPublic, 1, revokeMs, listOf(entry())))
  }

  // MARK: - pairing offer

  private fun pairUri(
    host: String = "device-pair",
    query: String = "v=1&id=POPX-7F2C-9A31-B4E8-D05C&pk=${base64UrlEncode(devicePublic)}" +
      "&n=7c2b91d0a4e8&scopes=sensor.read,ota.verify&caps=ble,wifi&name=Green%20Node&chip=ESP32-S3" +
      "&lan=192.168.1.50&port=47821&exp=${issueMs + 300_000}",
  ) = "popopx://$host?$query"

  @Test
  fun theDocumentedPairingShapeParses() {
    val offer = requireNotNull(PopopxDevicePairOffer.parse(pairUri()))
    assertEquals("POPX-7F2C-9A31-B4E8-D05C", offer.deviceId)
    assertArrayEquals(devicePublic, offer.devicePublicKey)
    assertEquals("7c2b91d0a4e8", offer.nonceHex)
    assertEquals(listOf("sensor.read", "ota.verify"), offer.scopes)
    assertEquals(listOf("wifi", "ble"), offer.transports)
    assertEquals("Green Node", offer.displayName)
    assertEquals("ESP32-S3", offer.chip)
    assertEquals("192.168.1.50:47821", offer.endpoint)
    assertTrue(offer.isLive(issueMs))
    assertFalse(offer.isLive(issueMs + 300_000))
  }

  @Test
  fun theDocsPairHostAndHexOrPrefixedKeysAlsoParse() {
    val hexKey = hexEncode(devicePublic)
    val byHex = requireNotNull(
      PopopxDevicePairOffer.parse(pairUri(host = "pair", query = "v=1&id=NODE-1&pk=$hexKey&n=00ff00ff"))
    )
    assertArrayEquals(devicePublic, byHex.devicePublicKey)
    assertEquals(listOf("wifi"), byHex.transports) // caps absent: documented default
    val prefixed = requireNotNull(
      PopopxDevicePairOffer.parse(pairUri(query = "v=1&id=NODE-1&pk=ed25519:${base64UrlEncode(devicePublic)}&n=00ff00ff"))
    )
    assertArrayEquals(devicePublic, prefixed.devicePublicKey)
    assertNull(prefixed.endpoint)
    assertEquals(null, prefixed.expiresAtMs)
  }

  @Test
  fun aBomPrefixedCodeStillParses() {
    assertNotNull(PopopxDevicePairOffer.parse("\uFEFF \u200B" + pairUri()))
  }

  @Test
  fun unknownScopesAreDroppedButTheRestSurvives() {
    val offer = requireNotNull(PopopxDevicePairOffer.parse(pairUri(query = "v=1&id=NODE-1&pk=${base64UrlEncode(devicePublic)}&n=00ff00ff&scopes=actuate:door,gpio.control")))
    assertEquals(listOf("gpio.control"), offer.scopes)
  }

  @Test
  fun hostileOrTruncatedCodesAreRefusedWhole() {
    val pk = base64UrlEncode(devicePublic)
    fun q(extra: String) = "v=1&id=NODE-1&pk=$pk&n=00ff00ff&$extra"
    fun mustReject(uri: String, why: String) = assertNull(why, PopopxDevicePairOffer.parse(uri))

    mustReject("https://device-pair?v=1&id=NODE-1&pk=$pk&n=00ff00ff", "https scheme")
    mustReject("POPOPX://device-pair?v=1&id=NODE-1&pk=$pk&n=00ff00ff", "uppercase scheme")
    mustReject("popopx://device-pairevil?v=1&id=NODE-1&pk=$pk&n=00ff00ff", "host prefix extension")
    mustReject("popopx://device-pair@evil.example?v=1&id=NODE-1&pk=$pk&n=00ff00ff", "host spoof")
    mustReject("popopx://device-pair?${q("v=2")}", "duplicate v (last wins)")
    mustReject("popopx://device-pair?v=1&id=NODE-1&pk=$pk", "missing nonce")
    mustReject("popopx://device-pair?v=1&id=NODE-1&pk=$pk&n=abcd", "2-byte nonce")
    mustReject("popopx://device-pair?v=1&id=NODE-1&pk=$pk&n=zzzzzzzz", "non-hex nonce")
    mustReject("popopx://device-pair?v=1&id=NODE-1&pk=${base64UrlEncode(ByteArray(31))}&n=00ff00ff", "30-byte key")
    mustReject("popopx://device-pair?${q("port=47821")}", "port without lan")
    mustReject("popopx://device-pair?${q("lan=192.168.1.50")}", "lan without port")
    mustReject("popopx://device-pair?${q("lan=1.2.3.4.5&port=1")}", "five-octet IPv4")
    mustReject("popopx://device-pair?${q("lan=192.168.1.50&port=99999")}", "out-of-range port")
    mustReject("popopx://device-pair?${q("exp=soon")}", "unreadable expiry")
    mustReject("popopx://device-pair?v=1&id=bad%20id&pk=$pk&n=00ff00ff", "id with a space")
    mustReject("popopx://device-pair?v=1&id=&pk=$pk&n=00ff00ff", "empty id")
  }

  @Test
  fun controlCharactersInLabelsBecomeSpaces() {
    val offer = requireNotNull(PopopxDevicePairOffer.parse(pairUri(query = "v=1&id=NODE-1&pk=${base64UrlEncode(devicePublic)}&n=00ff00ff&name=Green%00Node%0A1")))
    assertEquals("Green Node 1", offer.displayName)
  }

  // MARK: - datagrams

  @Test
  fun theAuthDatagramIsThePrefixedEnvelope() {
    val grant = pinnedGrant()
    val datagram = requireNotNull(popopxPecsDatagram(POPOPX_PECS_AUTH_PREFIX, grant.envelopeJson))
    assertTrue(datagram.startsWith(POPOPX_PECS_AUTH_PREFIX))
    val encoded = datagram.removePrefix(POPOPX_PECS_AUTH_PREFIX)
    assertEquals(grant.envelopeJson, base64UrlDecode(encoded)?.decodeToString())
  }

  @Test
  fun oversizeEnvelopesAreRefused() {
    val huge = "{\"a\":\"" + "x".repeat(5000) + "\"}"
    assertNull(popopxPecsDatagram(POPOPX_PECS_AUTH_PREFIX, huge))
  }

  @Test
  fun isoSecondsMatchTheDocsExamples() {
    assertEquals("2026-12-06T12:00:00Z", popopxPecsIsoSecond(issueMs))
    assertEquals("2026-12-06T12:00:00Z", popopxPecsIsoSecond(issueMs + 999))
    assertEquals("2026-12-06T12:05:00Z", popopxPecsIsoSecond(revokeMs))
  }

  // MARK: - ledger and revocation

  @Test
  fun ledgerRoundTripsThroughItsFile() {
    withTempDir { dir ->
      val file = dir.resolve("popopx-embedded-devices.json").toFile()
      val ledger = PopopxEmbeddedLedger(epoch = 2, devices = listOf(record("POPX-A"), record("POPX-B", revokedAtMs = revokeMs)), crlJson = "{\"v\":1}")
      PopopxEmbeddedDeviceStore.writeTo(file, ledger)
      val back = PopopxEmbeddedDeviceStore.loadFrom(file)
      assertEquals(2L, back.epoch)
      assertEquals(listOf("POPX-A", "POPX-B"), back.devices.map { it.deviceId })
      assertEquals("Green Node", back.devices[0].displayName)
      assertEquals(47821, back.devices[0].port)
      assertEquals(revokeMs, back.devices[1].revokedAtMs)
      assertEquals("{\"v\":1}", back.crlJson)
      assertEquals(ledger.devices[0].grantJson, back.devices[0].grantJson)
    }
  }

  @Test
  fun unreadableLedgersFallBackToEmpty() {
    withTempDir { dir ->
      val file = dir.resolve("popopx-embedded-devices.json").toFile()
      file.writeText("{not json")
      assertEquals(PopopxEmbeddedLedger.EMPTY, PopopxEmbeddedDeviceStore.loadFrom(file))
      assertEquals(PopopxEmbeddedLedger.EMPTY, PopopxEmbeddedDeviceStore.loadFrom(dir.resolve("absent.json").toFile()))
    }
  }

  @Test
  fun revokeBumpsTheEpochExactlyOnce() {
    val ledger = PopopxEmbeddedLedger(epoch = 3, devices = listOf(record("POPX-A")), crlJson = null)
    val once = revokeEmbeddedDevice(ledger, "POPX-A", revokeMs)
    assertEquals(4L, once.epoch)
    assertEquals(revokeMs, once.devices[0].revokedAtMs)
    val twice = revokeEmbeddedDevice(once, "POPX-A", revokeMs + 1)
    assertEquals(4L, twice.epoch)
    assertEquals(revokeMs, twice.devices[0].revokedAtMs)
    val unknown = revokeEmbeddedDevice(ledger, "POPX-NOPE", revokeMs)
    assertEquals(3L, unknown.epoch)
  }

  @Test
  fun twoRevocationsRaiseTheEpochStrictlyAndTheBeginHeaderCarriesIt() {
    // The device rejects a CRL whose epoch does not strictly increase, so each distinct revocation
    // must move the ledger epoch exactly one step: 0 -> 1 -> 2.
    val base = PopopxEmbeddedLedger(epoch = 0, devices = listOf(record("POPX-A"), record("POPX-B")), crlJson = null)
    val first = revokeEmbeddedDevice(base, "POPX-A", revokeMs)
    assertEquals(1L, first.epoch)
    val second = revokeEmbeddedDevice(first, "POPX-B", revokeMs + 1_000)
    assertEquals(2L, second.epoch)

    // The mint signs whatever epoch the ledger holds (same wiring as popopxMintEmbeddedBinaryCrl,
    // exercised with the test's pinned owner key instead of the machine's global owner seed).
    val crl1 = requireNotNull(
      popopxPecsSignRevocationList(
        ownerSeed, ownerPublic, first.epoch, revokeMs / 1000, 0, embeddedBinaryCrlEntries(first.devices),
      ),
    )
    val crl2 = requireNotNull(
      popopxPecsSignRevocationList(
        ownerSeed, ownerPublic, second.epoch, (revokeMs + 1_000) / 1000, 0, embeddedBinaryCrlEntries(second.devices),
      ),
    )
    assertEquals(1L, crl1.epoch)
    assertEquals(2L, crl2.epoch)
    assertTrue(crl2.epoch > crl1.epoch)
    assertEquals(1L, requireNotNull(PopopxPecsRevocationList.decode(crl1.encoded)).epoch)
    assertEquals(2L, requireNotNull(PopopxPecsRevocationList.decode(crl2.encoded)).epoch)

    // At the 20-byte floor the BEGIN payload (total u16LE | epoch u32LE | SHA-256) splits 17/17/4;
    // the reassembled epoch field is the ledger's, so a device sees the strictly larger value.
    val frames = requireNotNull(
      PopopxPecsCrlFragmenter.frames(
        crl2.encoded, crl2.epoch, 0x5A, popopxPecsBleWriteCapacity(23),
      ),
    )
    val beginPayload = java.io.ByteArrayOutputStream()
    var beginParts = 0
    for (frame in frames) {
      if (frame[0] != PopopxPecsCrlFragmenter.OPCODE_BEGIN) break
      beginPayload.write(frame, 3, frame.size - 3)
      beginParts++
    }
    assertEquals(3, beginParts)
    val begin = beginPayload.toByteArray()
    assertEquals(38, begin.size)
    assertEquals(crl2.encoded.size, (begin[0].toInt() and 0xFF) or ((begin[1].toInt() and 0xFF) shl 8))
    val epochOnWire = (0 until 4).fold(0L) { acc, i -> acc or ((begin[2 + i].toLong() and 0xFF) shl (8 * i)) }
    assertEquals(2L, epochOnWire)
  }

  @Test
  fun revokedEntriesCarryTheKeyHashOfThePinnedKey() {
    val ledger = PopopxEmbeddedLedger(epoch = 1, devices = listOf(record("POPX-7F2C-9A31-B4E8-D05C", revokedAtMs = revokeMs)), crlJson = null)
    val entries = embeddedCrlEntries(ledger.devices)
    assertEquals(1, entries.size)
    assertEquals("24f6ed6acbfe1009c030d7ca567c33ca4830911498236b5561a6c82abec5de28", entries[0].keySha256Hex)
    assertEquals("2026-12-06T12:05:00Z", entries[0].revokedAt)
    assertEquals("owner-revoked", entries[0].reason)
  }

  @Test
  fun anExpiredRecordSaysSo() {
    val expired = record("POPX-A", expiresAtMs = issueMs + 1000)
    assertTrue(expired.isExpired(issueMs + 1000))
    assertFalse(expired.isExpired(issueMs + 999))
  }
}
