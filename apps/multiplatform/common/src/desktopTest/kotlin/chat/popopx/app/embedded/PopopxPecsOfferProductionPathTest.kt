package chat.popopx.app.embedded

import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519PublicKey
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.embedded.PopopxDevicePairOffer
import chat.popopx.common.embedded.PopopxPecsAuthStatus
import chat.popopx.common.embedded.PopopxPecsBleLink
import chat.popopx.common.embedded.PopopxPecsBleSession
import chat.popopx.common.embedded.PopopxPecsCredential
import chat.popopx.common.embedded.PopopxPecsMessage
import chat.popopx.common.embedded.PopopxPecsOfferError
import chat.popopx.common.embedded.PopopxPecsOfferInputLayer
import chat.popopx.common.embedded.PopopxPecsOfferResult
import chat.popopx.common.embedded.PopopxPecsPairOffer
import chat.popopx.common.embedded.PopopxPecsRevocationList
import chat.popopx.common.embedded.PopopxPecsSessionHandle
import chat.popopx.common.embedded.popopxPecsOfferValidate
import kotlinx.coroutines.CoroutineScope
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The exact chain `PopopxEmbeddedDevicesView.connectPeripheral` runs for a GATT pairing:
// link.readOfferValue() → popopxPecsOfferValidate(GATT_CHARACTERISTIC_BYTES, now, pinnedKey) →
// PopopxDevicePairOffer.fromBinary(validated offer) → the sheet's fields. A rejected offer never
// reaches the sheet, and the sheet-only millisecond expiry cannot overflow into "expired".

private val SEED = ByteArray(32) { (0x30 + it).toByte() }
private val KEY = requireNotNull(ed25519PublicKey(SEED))
private val NONCE = ByteArray(16) { (0x80 + it).toByte() }

private fun label32(label: String): ByteArray {
  val out = ByteArray(32)
  label.encodeToByteArray().copyInto(out, endIndex = minOf(label.encodeToByteArray().size, 32))
  return out
}

private fun i64le(value: Long): ByteArray = ByteArray(8) { (value ushr (8 * it)).toByte() }

private fun offerUri(seed: ByteArray = SEED, notAfter: Long = 0L, nonce: ByteArray = NONCE): String {
  val body = byteArrayOf(0xB8.toByte()) + requireNotNull(ed25519PublicKey(seed)) + nonce + i64le(notAfter)
  val signature = requireNotNull(ed25519Sign(seed, label32("POPOPX-PECS-PAIR-v1") + body))
  return "popopx://pair?v=1&d=" + base64UrlEncode(body + signature)
}

private class FakeOfferLink(private val value: ByteArray) : PopopxPecsBleLink {
  var offerReads = 0
  override val address = "AA:BB:CC:DD:EE:FF"
  override suspend fun readOfferValue(): ByteArray {
    offerReads++
    return value.copyOf()
  }
  override suspend fun writeAuthorization(credential: PopopxPecsCredential) = error("unused")
  override suspend fun readAuthorizationStatus(): PopopxPecsAuthStatus = error("unused")
  override suspend fun writeRevocationList(list: PopopxPecsRevocationList) = error("unused")
  override fun openSession(
    scope: CoroutineScope,
    session: PopopxPecsBleSession,
    timeoutMs: Long,
    onActive: () -> Unit,
    onMessage: (PopopxPecsMessage) -> Unit,
    onEnded: (Throwable?) -> Unit,
  ): PopopxPecsSessionHandle = error("unused")
  override fun close() {}
}

private fun connectPeripheralOnce(
  link: PopopxPecsBleLink,
  pinnedKey: ByteArray?,
  nowSeconds: Long,
): Pair<PopopxPecsOfferResult, PopopxDevicePairOffer?> {
  // Mirrors the view: read the raw characteristic value, run the strict pipeline at the GATT
  // layer, and only a Valid result is converted for the pairing sheet.
  val value = kotlinx.coroutines.runBlocking { link.readOfferValue() }
  val result = popopxPecsOfferValidate(value, PopopxPecsOfferInputLayer.GATT_CHARACTERISTIC_BYTES, nowSeconds, pinnedKey)
  val sheetOffer = (result as? PopopxPecsOfferResult.Valid)?.let { PopopxDevicePairOffer.fromBinary(it.offer) }
  return result to sheetOffer
}

class PopopxPecsOfferProductionPathTest {
  @Test
  fun aValidCharacteristicValueReachesTheSheetWithItsBindingIntact() {
    val value = offerUri(notAfter = 1_900_000_000L).encodeToByteArray()
    val link = FakeOfferLink(value)
    val (result, sheetOffer) = connectPeripheralOnce(link, pinnedKey = null, nowSeconds = 1_800_000_000L)
    val valid = assertIs<PopopxPecsOfferResult.Valid>(result)
    assertEquals(1, link.offerReads, "exactly one characteristic read per connect")
    assertContentEquals(value, valid.parsed.rawInput, "the sheet came from the exact bytes read")

    val offer = assertNotNull(sheetOffer)
    assertContentEquals(KEY, offer.devicePublicKey)
    assertEquals(valid.offer.deviceId, offer.deviceId)
    assertEquals(valid.offer.nonceHex, offer.nonceHex)
    assertEquals(1_900_000_000L, offer.notAfterSeconds)
    assertEquals(1_900_000_000_000L, offer.expiresAtMs)
    assertEquals("", offer.rawUri, "a GATT offer has no URI to echo")
    val binding = assertNotNull(offer.challengeBinding, "the sheet can mint the 13-field bound grant")
    assertEquals(valid.offer.binding.pairingIdHex, binding.pairingIdHex)
    assertEquals(valid.offer.binding.offerNonceHashHex, binding.offerNonceHashHex)
    assertTrue(offer.isLive(1_800_000_000_000L))
  }

  @Test
  fun aNotAfterInt64MaxOfferStaysLiveInsteadOfOverflowing() {
    val value = offerUri(notAfter = Long.MAX_VALUE).encodeToByteArray()
    val (result, sheetOffer) = connectPeripheralOnce(FakeOfferLink(value), pinnedKey = null, nowSeconds = 1_800_000_000L)
    assertIs<PopopxPecsOfferResult.Valid>(result)
    val offer = assertNotNull(sheetOffer)
    assertEquals(Long.MAX_VALUE, offer.expiresAtMs, "millisecond conversion saturates, never wraps negative")
    assertTrue(offer.isLive(System.currentTimeMillis()), "INT64_MAX seconds is no practical expiry")
    assertEquals(Long.MAX_VALUE, offer.notAfterSeconds)
  }

  @Test
  fun aNoExpiryOfferCarriesNoMillisecondDeadline() {
    val (result, sheetOffer) = connectPeripheralOnce(FakeOfferLink(offerUri().encodeToByteArray()), null, 0)
    assertIs<PopopxPecsOfferResult.Valid>(result)
    assertNull(assertNotNull(sheetOffer).expiresAtMs)
  }

  @Test
  fun anEmptyCharacteristicNeverReachesTheSheet() {
    val (result, sheetOffer) = connectPeripheralOnce(FakeOfferLink(ByteArray(0)), null, 0)
    val rejected = assertIs<PopopxPecsOfferResult.Rejected>(result)
    assertEquals(PopopxPecsOfferError.OFFER_URI_INVALID, rejected.error)
    assertNull(sheetOffer, "an unpublished offer is not a pairing candidate")
  }

  @Test
  fun aTamperedCharacteristicValueNeverReachesTheSheet() {
    val value = offerUri(notAfter = 1_900_000_000L).encodeToByteArray()
    value[40] = (value[40].toInt() xor 1).toByte()
    val (result, sheetOffer) = connectPeripheralOnce(FakeOfferLink(value), null, 1_800_000_000L)
    val rejected = assertIs<PopopxPecsOfferResult.Rejected>(result)
    // Round I-B1: URI char 40 lands inside the peer-key field, so the flipped encoding is refused
    // by the Strategy 2 identity intake when it is no longer an eligible identity, and by the
    // signature gate otherwise — either way the tampered value never reaches the sheet.
    assertTrue(
      rejected.error == PopopxPecsOfferError.OFFER_SIGNATURE_INVALID ||
        rejected.error == PopopxPecsOfferError.OFFER_IDENTITY_INELIGIBLE,
      "unexpected refusal class: ${rejected.error}",
    )
    assertEquals(-12, rejected.error.coreRc)
    assertNull(sheetOffer)
  }

  @Test
  fun anExpiredCharacteristicValueNeverReachesTheSheet() {
    val value = offerUri(notAfter = 1_700_000_000L).encodeToByteArray()
    val (result, sheetOffer) = connectPeripheralOnce(FakeOfferLink(value), null, 1_700_000_001L)
    assertEquals(PopopxPecsOfferError.OFFER_EXPIRED, assertIs<PopopxPecsOfferResult.Rejected>(result).error)
    assertNull(sheetOffer)
  }

  @Test
  fun aDeviceSwapUnderAKnownAddressIsRefusedByPinning() {
    val strangerUri = offerUri(seed = ByteArray(32) { (0x50 + it).toByte() }, notAfter = 1_900_000_000L)
    val (result, sheetOffer) = connectPeripheralOnce(
      FakeOfferLink(strangerUri.encodeToByteArray()),
      pinnedKey = KEY,
      nowSeconds = 1_800_000_000L,
    )
    assertEquals(PopopxPecsOfferError.OFFER_IDENTITY_MISMATCH, assertIs<PopopxPecsOfferResult.Rejected>(result).error)
    assertNull(sheetOffer, "a different device answering the remembered address is not a pairing")
  }

  @Test
  fun theQrLaneStillParsesBinaryOffersThroughItsOwnTolerance() {
    // `PopopxDevicePairOffer.parse` is the QR/scanner entry (its BOM trim lives there); the strict
    // parser underneath still decides validity, so the two lanes cannot disagree on the bytes.
    val uri = offerUri(notAfter = 1_900_000_000L)
    val parsed = assertNotNull(PopopxDevicePairOffer.parse("\uFEFF$uri"), "QR lane trims the invisible BOM")
    assertEquals(1_900_000_000L, parsed.notAfterSeconds)
    assertContentEquals(KEY, parsed.devicePublicKey)
    assertNull(PopopxDevicePairOffer.parse(uri.replace("popopx://pair?v=1&d=", "popopx://device-pair?v=1&d=")))
    assertNull(PopopxPecsPairOffer.fromUri("\uFEFF$uri"), "the strict layer itself never trims")
  }
}
