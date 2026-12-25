package chat.popopx.app.tips

//
//  PopopxTipsWireTest.kt
//  desktopTest
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  Android drafts `popopx.tips.v1` (same ruling as the channels wire: no iOS producer exists), so the
//  canonical bodies pinned here by hand ARE the artifact the Mac Node will align to. The ingest chain is
//  self-consistency (TOFU pin, rotation stamp, shape gates), and the compute gate is a pure truth table.
//

import chat.popopx.common.crypto.base64UrlEncode
import chat.popopx.common.crypto.ed25519KeyPair
import chat.popopx.common.crypto.ed25519Sign
import chat.popopx.common.tips.PopopxComputeTipBlocker
import chat.popopx.common.tips.PopopxComputeTipDecision
import chat.popopx.common.tips.PopopxComputeTipDeviceStatus
import chat.popopx.common.tips.PopopxCreatorManifest
import chat.popopx.common.tips.PopopxTipScheme
import chat.popopx.common.tips.PopopxTipsApply
import chat.popopx.common.tips.PopopxTipsRefusal
import chat.popopx.common.tips.PopopxTipsVerdict
import chat.popopx.common.tips.PopopxTipsWire
import chat.popopx.common.tips.popopxComputeTipDecision
import chat.popopx.common.tips.popopxRelaySizeText
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxTipsWireTest {

  private val nodeKeys = ed25519KeyPair()
  private val privateKey: ByteArray = nodeKeys.first
  private val publicKey: ByteArray = nodeKeys.second
  private val publicKeyB64 = base64UrlEncode(publicKey)

  // MARK: The canonical form, pinned by hand

  @Test
  fun canonicalBodiesAreTheSpec() {
    val manifest = mintManifest()
    assertEquals(
      "{\"btc\":\"bc1qexampleaddress0000000000000000000000000\"," +
        "\"btcpay\":\"https://pay.example.org/apps/1/pos\"," +
        "\"generatedAt\":\"2026-12-14T09:00:00Z\"," +
        "\"lightning\":\"creator@example.org\",\"nodeId\":\"node-1\",\"publicKey\":\"$publicKeyB64\"," +
        "\"schema\":\"popopx.tips.manifest.v1\"}",
      PopopxTipsWire.canonicalManifestBody(manifest).decodeToString(),
    )

    val receipt = PopopxTipsWire.receipt(
      reference = "4E4F2EA3",
      scheme = PopopxTipScheme.LIGHTNING,
      amountSats = 5_000L,
      videoId = "video-abc",
      claimedAtMs = 1_766_000_000_000L,
    )
    assertEquals(
      "{\"amountSats\":5000,\"claimedAtMs\":1766000000000,\"reference\":\"4E4F2EA3\"," +
        "\"schema\":\"popopx.tips.receipt.v1\",\"scheme\":\"lightning\",\"videoId\":\"video-abc\"}",
      PopopxTipsWire.canonicalReceiptBody(receipt).decodeToString(),
    )

    val ticket = assertNotNull(PopopxTipsWire.relayTicket(2_097_152L, 600L, 1_766_000_000_000L))
    assertEquals(
      "{\"bytes\":2097152,\"endedAtMs\":1766000000000,\"kind\":\"relay\"," +
        "\"schema\":\"popopx.tips.compute.v1\",\"startedAtMs\":1765999400000}",
      PopopxTipsWire.canonicalTicketBody(ticket).decodeToString(),
    )
  }

  @Test
  fun bip21AmountsReadLikeWalletText() {
    assertEquals("0.00001", PopopxTipsWire.bip21AmountText(1_000L))
    assertEquals("0.00005", PopopxTipsWire.bip21AmountText(5_000L))
    assertEquals("0.0001", PopopxTipsWire.bip21AmountText(10_000L))
    assertEquals("1", PopopxTipsWire.bip21AmountText(100_000_000L))
    assertEquals("1.5", PopopxTipsWire.bip21AmountText(150_000_000L))
    assertEquals("0.00000001", PopopxTipsWire.bip21AmountText(1L))
  }

  // MARK: Ingest

  @Test
  fun honestManifestIngestsAndPins() {
    val stored = assertIs<PopopxTipsApply.Stored>(
      PopopxTipsWire.ingest(manifestJson(mintManifest()), null, 1_000L),
    )
    assertEquals(publicKeyB64, stored.snapshot.manifest.publicKey)
    assertEquals(
      listOf(PopopxTipScheme.BTC, PopopxTipScheme.LIGHTNING, PopopxTipScheme.BTCPAY),
      stored.snapshot.manifest.routes,
    )

    // Same bytes again: still fine (no recency gate for a payment profile).
    val again = assertIs<PopopxTipsApply.Stored>(
      PopopxTipsWire.ingest(manifestJson(mintManifest()), stored.snapshot, 2_000L),
    )
    assertEquals(publicKeyB64, again.snapshot.manifest.publicKey)
  }

  @Test
  fun keyRotationIsRefusedAndStamped() {
    val stored = assertIs<PopopxTipsApply.Stored>(
      PopopxTipsWire.ingest(manifestJson(mintManifest()), null, 1_000L),
    ).snapshot

    val (otherPrivate, otherPublic) = ed25519KeyPair()
    val rotated = assertIs<PopopxTipsApply.Refused>(
      PopopxTipsWire.ingest(
        manifestJson(mintManifest(privateKey = otherPrivate, publicKeyB64 = base64UrlEncode(otherPublic))),
        stored,
        2_000L,
      ),
    )
    assertEquals(PopopxTipsRefusal.KEY_MISMATCH, rotated.reason)
    assertEquals(2_000L, rotated.state?.keyChangedAtMs)
  }

  @Test
  fun tamperedAddressIsRefusedByTheSignature() {
    val manifest = mintManifest()
    val tampered = manifest.copy(btc = "bc1qattackeraddress00000000000000000000")
    val verdict = assertIs<PopopxTipsVerdict.Refused>(
      PopopxTipsWire.verify(manifestJson(tampered), null),
    )
    assertEquals(PopopxTipsRefusal.SIGNATURE, verdict.reason)
  }

  @Test
  fun routeShapeRefusalsFireBeforeAnySignature() {
    val base = mintManifest()
    fun reasonOf(candidate: PopopxCreatorManifest): PopopxTipsRefusal {
      val verdict = PopopxTipsWire.parse(manifestJson(candidate))
      return (verdict as PopopxTipsVerdict.Refused).reason
    }

    // No route at all: a manifest that pays nobody is not a manifest.
    assertEquals(PopopxTipsRefusal.SHAPE, reasonOf(base.copy(btc = "", lightning = "", btcpay = "")))
    // Plain http is not a payment page.
    assertEquals(PopopxTipsRefusal.SHAPE, reasonOf(base.copy(btcpay = "http://pay.example.org/apps/1")))
    // lud16 without the domain.
    assertEquals(PopopxTipsRefusal.SHAPE, reasonOf(base.copy(lightning = "creator")))
    // An on-chain address is alphanumeric; a space is not.
    assertEquals(PopopxTipsRefusal.SHAPE, reasonOf(base.copy(btc = "bc1q not an address")))
    // Wrong schema.
    assertEquals(PopopxTipsRefusal.SCHEMA, reasonOf(base.copy(schema = "popopx.tips.manifest.v0")))

    // Extra keys are not silently tolerated: the signed body has a fixed key set.
    val withExtra = manifestJson(base).decodeToString()
      .replace("{\"btc\":", "{\"bonus\":\"x\",\"btc\":")
    assertEquals(
      PopopxTipsRefusal.SHAPE,
      (PopopxTipsWire.parse(withExtra.encodeToByteArray()) as PopopxTipsVerdict.Refused).reason,
    )
  }

  // MARK: Compute gate

  @Test
  fun computeGateTruthTable() {
    fun gate(onWifi: Boolean, charging: Boolean, percent: Int?, confirmed: Boolean = false) =
      popopxComputeTipDecision(PopopxComputeTipDeviceStatus(onWifi, charging, percent), confirmed)

    // No Wi-Fi: closed regardless of power.
    assertEquals(PopopxComputeTipDecision.INELIGIBLE, gate(false, true, 90).decision)
    assertEquals(PopopxComputeTipBlocker.NOT_ON_WIFI, gate(false, false, 90).blocker)
    // Wi-Fi + charging: eligible without any confirmation.
    assertEquals(PopopxComputeTipDecision.ELIGIBLE, gate(true, true, 12).decision)
    // Wi-Fi + above half + explicit confirmation: eligible.
    assertEquals(PopopxComputeTipDecision.NEEDS_CONFIRMATION, gate(true, false, 51).decision)
    assertEquals(PopopxComputeTipDecision.ELIGIBLE, gate(true, false, 51, confirmed = true).decision)
    // Exactly half is NOT above half.
    assertEquals(PopopxComputeTipBlocker.NOT_CHARGING, gate(true, false, 50, confirmed = true).blocker)
    assertEquals(PopopxComputeTipDecision.INELIGIBLE, gate(true, false, 50, confirmed = true).decision)
    // Unknown battery cannot take the confirmation path.
    assertEquals(PopopxComputeTipDecision.INELIGIBLE, gate(true, false, null, confirmed = true).decision)
  }

  @Test
  fun relayTicketsRequireRealWork() {
    val minimum = PopopxTipsWire.MINIMUM_TICKET_BYTES
    assertNull(PopopxTipsWire.relayTicket(minimum - 1, 600L, 1_766_000_000_000L))
    assertNotNull(PopopxTipsWire.relayTicket(minimum, 600L, 1_766_000_000_000L))
    assertNull(PopopxTipsWire.relayTicket(8_000_000L, 0L, 1_766_000_000_000L))
    assertNull(PopopxTipsWire.relayTicket(8_000_000L, -5L, 1_766_000_000_000L))
    // A window that would start before 1970 is a clock fault, not work.
    assertNull(PopopxTipsWire.relayTicket(8_000_000L, 600L, 60_000L))

    assertEquals("812 KB", popopxRelaySizeText(831_488L))
    assertEquals("2.0 MB", popopxRelaySizeText(2_097_152L))
    assertEquals("900 B", popopxRelaySizeText(900L))
  }

  @Test
  fun referenceIsEightUppercaseHex() {
    val reference = PopopxTipsWire.newReceiptReference()
    assertEquals(8, reference.length)
    assertTrue(reference.all { it in '0'..'9' || it in 'A'..'F' })
  }

  // MARK: Shape refusals

  @Test
  fun artifactPredicateKeepsTheByteCeiling() {
    val name = PopopxTipsWire.MANIFEST_ARTIFACT_FILE_NAME
    assertTrue(PopopxTipsWire.isArtifact(name, PopopxTipsWire.MAXIMUM_MANIFEST_BYTES))
    assertTrue(!PopopxTipsWire.isArtifact(name, PopopxTipsWire.MAXIMUM_MANIFEST_BYTES + 1))
    assertTrue(!PopopxTipsWire.isArtifact(name, 0L))
    assertTrue(!PopopxTipsWire.isArtifact("Manifest.json", 1L))
    assertTrue(!PopopxTipsWire.isArtifact("channels.json", 1L))
  }

  // MARK: Builders

  private fun mintManifest(
    privateKey: ByteArray = this.privateKey,
    publicKeyB64: String = this.publicKeyB64,
  ): PopopxCreatorManifest {
    val unsigned = PopopxCreatorManifest(
      schema = PopopxTipsWire.MANIFEST_SCHEMA_IDENTIFIER,
      generatedAt = "2026-12-14T09:00:00Z",
      nodeId = "node-1",
      publicKey = publicKeyB64,
      btc = "bc1qexampleaddress0000000000000000000000000",
      lightning = "creator@example.org",
      btcpay = "https://pay.example.org/apps/1/pos",
      signature = "",
    )
    return unsigned.copy(
      signature = base64UrlEncode(
        assertNotNull(ed25519Sign(privateKey, PopopxTipsWire.canonicalManifestBody(unsigned))),
      ),
    )
  }

  private fun manifestJson(manifest: PopopxCreatorManifest): ByteArray {
    val members = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
    for (key in PopopxTipsWire.MANIFEST_KEYS) {
      val value = when (key) {
        "btc" -> manifest.btc
        "btcpay" -> manifest.btcpay
        "generatedAt" -> manifest.generatedAt
        "lightning" -> manifest.lightning
        "nodeId" -> manifest.nodeId
        "publicKey" -> manifest.publicKey
        "schema" -> manifest.schema
        "signature" -> manifest.signature
        else -> ""
      }
      members[key] = JsonPrimitive(value)
    }
    return JsonObject(members).toString().encodeToByteArray()
  }
}
