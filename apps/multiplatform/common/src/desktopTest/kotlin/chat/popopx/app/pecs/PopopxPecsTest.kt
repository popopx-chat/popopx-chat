package chat.popopx.app.pecs

import chat.popopx.common.crypto.base64UrlDecode
import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519PublicKey
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.pecs.PecsLinkError
import chat.popopx.common.pecs.PecsValidity
import chat.popopx.common.pecs.PopopxPecs
import chat.popopx.common.pecs.buildPecsCrlBody
import chat.popopx.common.pecs.buildPecsGrant
import chat.popopx.common.pecs.canonicalJson
import chat.popopx.common.pecs.crlEntriesFromEnvelope
import chat.popopx.common.pecs.crlEpochFromEnvelope
import chat.popopx.common.pecs.isoInstantUtc
import chat.popopx.common.pecs.parsePecsDeviceLink
import chat.popopx.common.pecs.pecsCredentialJson
import chat.popopx.common.pecs.pecsKeySha256Hex
import chat.popopx.common.pecs.randomPecsNonce
import chat.popopx.common.pecs.signPecsCrlEnvelope
import chat.popopx.common.pecs.signPecsGrant
import chat.popopx.common.pecs.validityDurationMs
import chat.popopx.common.pecs.verifyPecsCredential
import chat.popopx.common.pecs.verifyPecsCrlEnvelope
import chat.popopx.common.pecs.PecsCrlEntry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// PECS v1.0 wire vectors, pinned against the executable reference in popopx-embedded-web
// (`ProvisioningDemo.tsx`): the `popopx://pair` link grammar, RFC-8785-style sorted-key
// canonicalization, the POPOPX_AUTHORIZATION grant bytes and signature encoding (raw base64url,
// no prefix), and the POPOPX_CRL envelope whose signature covers the body only.

private const val NOW_MS = 1_796_544_843_000L // 2026-12-06T08:14:03Z, the docs example instant
private const val WEEK_MS = 7L * 86_400_000L
private const val PK_B64 = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8" // bytes 0x00..0x1f
private const val DEVICE_ID = "POPX-AB12-CD34-EF56-GH78"

private fun fixtureLink(host: String = "pair"): String =
  "popopx://$host?v=1&id=$DEVICE_ID&pk=$PK_B64&x=$PK_B64&n=a1b2c3d4e5f6&caps=wifi,ble"

private fun seed(): ByteArray = ByteArray(32) { (it + 1).toByte() }

private fun signer(): Pair<(ByteArray) -> String?, ByteArray> {
  val private = seed()
  val public = ed25519PublicKey(private)!!
  return ({ message: ByteArray -> ed25519Sign(private, message)?.let(::base64UrlEncode) }) to public
}

class PopopxPecsTest {
  // MARK: - pair link parsing

  @Test
  fun parsesTheCanonicalPairLink() {
    val result = parsePecsDeviceLink(fixtureLink())
    assertNull(result.error)
    val link = assertNotNull(result.link)
    assertEquals(DEVICE_ID, link.id)
    assertEquals(PK_B64, link.publicKeyBase64URL)
    assertEquals(PK_B64, link.noisePublicKeyBase64URL)
    assertEquals("a1b2c3d4e5f6", link.nonce)
    assertEquals(listOf("wifi", "ble"), link.caps)
  }

  @Test
  fun acceptsTheDevicePairHostSpelling() {
    val result = parsePecsDeviceLink(fixtureLink(host = "device-pair"))
    assertNull(result.error)
    assertEquals(DEVICE_ID, assertNotNull(result.link).id)
  }

  @Test
  fun capsAreOptionalAndNonceUppercaseHexIsAccepted() {
    val bare = parsePecsDeviceLink("popopx://pair?v=1&id=$DEVICE_ID&pk=$PK_B64&n=A1B2C3D4")
    assertEquals(emptyList(), assertNotNull(bare.link).caps)
    assertEquals("A1B2C3D4", bare.link?.nonce)
  }

  @Test
  fun rejectsLinksWithTheirSpecificErrorCodes() {
    assertEquals(PecsLinkError.SCHEME, parsePecsDeviceLink("").error)
    assertEquals(PecsLinkError.SCHEME, parsePecsDeviceLink("https://pair?v=1&id=$DEVICE_ID&pk=$PK_B64").error)
    assertEquals(PecsLinkError.SCHEME, parsePecsDeviceLink("popopx://other?v=1&id=$DEVICE_ID&pk=$PK_B64").error)
    assertEquals(PecsLinkError.SCHEME, parsePecsDeviceLink("popopx://pair").error)
    assertEquals(PecsLinkError.LENGTH, parsePecsDeviceLink("popopx://pair?" + "a".repeat(5000)).error)
    assertEquals(PecsLinkError.VERSION, parsePecsDeviceLink("popopx://pair?v=2&id=$DEVICE_ID&pk=$PK_B64").error)
    assertEquals(PecsLinkError.DEVICE_ID, parsePecsDeviceLink("popopx://pair?v=1&id=popx-ab12-cd34-ef56-gh78&pk=$PK_B64").error)
    assertEquals(PecsLinkError.DEVICE_ID, parsePecsDeviceLink("popopx://pair?v=1&id=POPX-AB12-CD34-EF56-GH7I&pk=$PK_B64").error)
    assertEquals(PecsLinkError.PUBLIC_KEY, parsePecsDeviceLink("popopx://pair?v=1&id=$DEVICE_ID&pk=$PK_B64=").error)
    assertEquals(PecsLinkError.PUBLIC_KEY, parsePecsDeviceLink("popopx://pair?v=1&id=$DEVICE_ID&pk=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwd").error)
    assertEquals(PecsLinkError.NOISE_KEY, parsePecsDeviceLink("popopx://pair?v=1&id=$DEVICE_ID&pk=$PK_B64&x=nope").error)
    assertEquals(PecsLinkError.NONCE, parsePecsDeviceLink("popopx://pair?v=1&id=$DEVICE_ID&pk=$PK_B64&n=abc").error)
    assertEquals(PecsLinkError.CAPS, parsePecsDeviceLink("popopx://pair?v=1&id=$DEVICE_ID&pk=$PK_B64&caps=WiFi").error)
    assertEquals(PecsLinkError.CAPS, parsePecsDeviceLink("popopx://pair?v=1&id=$DEVICE_ID&pk=$PK_B64&caps=wifi,wifi").error)
    assertEquals(PecsLinkError.CAPS, parsePecsDeviceLink("popopx://pair?v=1&id=$DEVICE_ID&pk=$PK_B64&caps=a,b,c,d,e,f,g,h,i").error)
    assertEquals(PecsLinkError.DUPLICATE_PARAM, parsePecsDeviceLink("popopx://pair?v=1&v=1&id=$DEVICE_ID&pk=$PK_B64").error)
    assertEquals(PecsLinkError.SCHEME, parsePecsDeviceLink("popopx://pair?v=1&id=$DEVICE_ID&pk=$PK_B64&n=%61").error)
  }

  // MARK: - canonical JSON

  @Test
  fun canonicalJsonSortsKeysAndKeepsArrayOrder() {
    val element = buildJsonObject {
      put("b", 2)
      put("a", buildJsonArray {
        add(1)
        add(true)
        add(kotlinx.serialization.json.JsonNull)
        add("x")
      })
      put("c", buildJsonObject {
        put("z", -2)
        put("inner", "q\"\n")
      })
    }
    assertEquals(
      "{\"a\":[1,true,null,\"x\"],\"b\":2,\"c\":{\"inner\":\"q\\\"\\n\",\"z\":-2}}",
      canonicalJson(element),
    )
  }

  @Test
  fun canonicalJsonEscapesControlCharacters() {
    val element = buildJsonObject { put("k", "a\u0001b") }
    assertEquals("{\"k\":\"a\\u0001b\"}", canonicalJson(element))
  }

  // MARK: - grant and credential

  private fun grantJson(validity: PecsValidity = PecsValidity.DAYS_7) = buildPecsGrant(
    link = assertNotNull(parsePecsDeviceLink(fixtureLink()).link),
    ownerId = "owner7",
    scopes = listOf(PopopxPecs.SCOPE_SENSOR_READ, PopopxPecs.SCOPE_GPIO_CONTROL),
    validity = validity,
    nowMs = NOW_MS,
    crlEpoch = PopopxPecs.INITIAL_CRL_EPOCH,
    nonce = "a1b2c3d4e5f6",
  )

  @Test
  fun grantCanonicalBytesArePinned() {
    assertEquals(
      "{\"crl_epoch\":41," +
        "\"device_public_key\":\"ed25519:$PK_B64\"," +
        "\"expires_at\":\"2026-12-13T08:14:03Z\"," +
        "\"issued_at\":\"2026-12-06T08:14:03Z\"," +
        "\"issuer\":\"popx:owner:owner7\"," +
        "\"nonce\":\"a1b2c3d4e5f6\"," +
        "\"scopes\":[\"sensor.read\",\"gpio.control\"]," +
        "\"subject\":\"popx:device:$DEVICE_ID\"," +
        "\"transports\":[\"wifi\",\"ble\"]," +
        "\"type\":\"POPOPX_AUTHORIZATION\"," +
        "\"v\":1}",
      canonicalJson(grantJson()),
    )
  }

  @Test
  fun permanentValiditySerializesExpiresAtAsNull() {
    assertTrue(canonicalJson(grantJson(PecsValidity.PERMANENT)).contains("\"expires_at\":null"))
    assertNull(validityDurationMs(PecsValidity.PERMANENT))
    assertEquals(WEEK_MS, validityDurationMs(PecsValidity.DAYS_7))
    assertEquals(30L * 86_400_000L, validityDurationMs(PecsValidity.DAYS_30))
    assertEquals(365L * 86_400_000L, validityDurationMs(PecsValidity.YEAR_1))
  }

  @Test
  fun credentialSignatureIsRawBase64UrlAndVerifies() {
    val (sign, public) = signer()
    val grant = grantJson()
    val signature = assertNotNull(signPecsGrant(grant, sign))
    assertFalse(signature.startsWith("ed25519:"))
    assertEquals(64, assertNotNull(base64UrlDecode(signature)).size)

    val credential = pecsCredentialJson(grant, signature, pretty = true)
    assertTrue(verifyPecsCredential(credential, public))
    // The shipped file is exactly the grant plus the signature field.
    val parsed = Json.parseToJsonElement(credential).jsonObject
    assertEquals(signature, parsed["signature"]!!.jsonPrimitive.content)
    assertEquals("POPOPX_AUTHORIZATION", parsed["type"]!!.jsonPrimitive.content)
  }

  @Test
  fun tamperedCredentialFailsVerification() {
    val (sign, public) = signer()
    val credential = pecsCredentialJson(grantJson(), assertNotNull(signPecsGrant(grantJson(), sign)), pretty = true)
    val tampered = credential.replace("\"gpio.control\"", "\"ota.verify\"")
    assertFalse(tampered == credential)
    assertFalse(verifyPecsCredential(tampered, public))
    // A different key must not verify either.
    val (_, otherPublic) = signer().let { seed() to ed25519PublicKey(ByteArray(32) { (it + 9).toByte() })!! }
    assertFalse(verifyPecsCredential(credential, otherPublic))
  }

  // MARK: - CRL

  @Test
  fun crlEnvelopeSignatureCoversTheBodyOnly() {
    val (sign, public) = signer()
    val keySha = assertNotNull(pecsKeySha256Hex(PK_B64))
    assertEquals(64, keySha.length)
    val body = buildPecsCrlBody(
      epoch = PopopxPecs.INITIAL_CRL_EPOCH + 1,
      issuedAtIso = isoInstantUtc(NOW_MS),
      entries = listOf(PecsCrlEntry(DEVICE_ID, keySha, isoInstantUtc(NOW_MS), "device-lost")),
    )
    val envelope = assertNotNull(signPecsCrlEnvelope(body, PK_B64, sign))
    assertTrue(verifyPecsCrlEnvelope(envelope, public))
    assertEquals(42, crlEpochFromEnvelope(envelope))
    val entries = assertNotNull(crlEntriesFromEnvelope(envelope))
    assertEquals(1, entries.size)
    assertEquals(DEVICE_ID, entries.single().id)
    assertEquals(keySha, entries.single().keySha256Hex)
    assertEquals("device-lost", entries.single().reason)

    // Epoch is inside the signed body: flipping it must invalidate the signature.
    assertFalse(verifyPecsCrlEnvelope(envelope.replace("\"epoch\": 42", "\"epoch\": 41"), public))
    // owner_public_key is envelope metadata, not signed bytes (docs example shape).
    val rekeyed = envelope.replace("ed25519:$PK_B64", "ed25519:${PK_B64.reversed()}")
    assertTrue(rekeyed != envelope)
    assertTrue(verifyPecsCrlEnvelope(rekeyed, public))
  }

  // MARK: - utilities

  @Test
  fun isoInstantIsUtcSecondPrecision() {
    assertEquals("2026-12-06T08:14:03Z", isoInstantUtc(NOW_MS))
    assertEquals("2026-12-13T08:14:03Z", isoInstantUtc(NOW_MS + WEEK_MS))
  }

  @Test
  fun randomNonceIsTwelveLowercaseHexChars() {
    val nonce = randomPecsNonce()
    assertEquals(12, nonce.length)
    assertTrue(nonce.all { it in "0123456789abcdef" })
  }
}
