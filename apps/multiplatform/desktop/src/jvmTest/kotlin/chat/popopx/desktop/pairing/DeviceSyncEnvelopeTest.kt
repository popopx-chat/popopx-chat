package chat.popopx.desktop.pairing

import chat.popopx.desktop.pairing.PopopxDeviceSync.Envelope
import chat.popopx.desktop.pairing.PopopxDeviceSync.Kind
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class DeviceSyncEnvelopeTest {
  @Test
  fun allKindsRoundTripWithHostileValues() {
    val payload = mapOf(
      "id" to "42",
      "name" to "端到端 & = | 加密 🚀",
      "active" to "true",
      "empty" to "",
    )
    Kind.entries.forEach { kind ->
      val text = PopopxDeviceSync.encode(Envelope(kind, "id-${kind.name}-&", payload))
      val back = PopopxDeviceSync.decode(text)
      assertEquals(kind, back?.kind)
      assertEquals("id-${kind.name}-&", back?.id)
      assertEquals(payload, back?.payload)
    }
  }

  @Test
  fun wireShapeIsStable() {
    val text = PopopxDeviceSync.encode(Envelope(Kind.MESSAGE, "m1", mapOf("chat" to "7", "msg" to "9")))
    assertEquals("PPXSYNC1|MESSAGE|m1|chat=7&msg=9", text)
  }

  @Test
  fun malformedInputIsRejected() {
    assertNull(PopopxDeviceSync.decode(""))
    assertNull(PopopxDeviceSync.decode("PPXSYNC2|MESSAGE|x|a=1"))
    assertNull(PopopxDeviceSync.decode("PPXSYNC1|NOT_A_KIND|x|a=1"))
    assertNull(PopopxDeviceSync.decode("PPXSYNC1|MESSAGE|onlythree"))
    assertNull(PopopxDeviceSync.decode("PPXSYNC1|MESSAGE|bad%zz|a=1"))
  }

  @Test
  fun malformedPairsAreDroppedNotFatal() {
    val back = PopopxDeviceSync.decode("PPXSYNC1|MESSAGE|x|a=1&bad&b=2&c=%zz")
    assertEquals(mapOf("a" to "1", "b" to "2"), back?.payload)
  }

  @Test
  fun snapshotSealRoundTrips() {
    val plain = """{"messages":[{"chat":1,"msg":2,"text":"你好"}]}""".toByteArray(StandardCharsets.UTF_8)
    val (sealed, iv) = PopopxDeviceSync.sealSnapshot(plain, "one-time-token")
    assertNotEquals(0, iv.size)
    val opened = PopopxDeviceSync.openSnapshot(sealed, iv, "one-time-token")
    assertContentEquals(plain, opened)
  }

  @Test
  fun entitlementSnapshotFrameMatchesThePhoneSender() {
    // The phone's tenth envelope (`PopopxDeviceSyncOps.swift:370-409`): five sorted keys sealed with the pairing
    // token, `alg`/`iv`/`data` carried in the payload, id `ent-<updatedAtMs>`. This test locks the wire spellings
    // the desktop parser reads; a rename on either side must fail here before it fails silently at runtime.
    val token = "pair-token-ent"
    val json = """{"creditsBalance":4500,"expiresAtMs":1712000000000,"phase":"active","tier":"y","updatedAtMs":1700000000000}"""
    val (sealed, iv) = PopopxDeviceSync.sealSnapshot(json.toByteArray(StandardCharsets.UTF_8), token)
    val b64 = java.util.Base64.getUrlEncoder().withoutPadding()
    val text = PopopxDeviceSync.encode(
      Envelope(
        Kind.ENTITLEMENT_SNAPSHOT,
        "ent-1700000000000",
        mapOf("alg" to "A256GCM", "iv" to b64.encodeToString(iv), "data" to b64.encodeToString(sealed)),
      )
    )
    val back = PopopxDeviceSync.decode(text)!!
    assertEquals(Kind.ENTITLEMENT_SNAPSHOT, back.kind)
    assertEquals("ent-1700000000000", back.id)

    val data = java.util.Base64.getUrlDecoder().decode(back.payload["data"]!!)
    val nonce = java.util.Base64.getUrlDecoder().decode(back.payload["iv"]!!)
    val opened = PopopxDeviceSync.openSnapshot(data, nonce, token)!!
    val obj = kotlinx.serialization.json.Json.parseToJsonElement(String(opened, StandardCharsets.UTF_8))
      .let { it as kotlinx.serialization.json.JsonObject }
    assertEquals(setOf("phase", "tier", "expiresAtMs", "creditsBalance", "updatedAtMs"), obj.keys)
    assertEquals("active", (obj["phase"] as kotlinx.serialization.json.JsonPrimitive).content)
    // The same key as the history snapshot: another token opens nothing.
    assertNull(PopopxDeviceSync.openSnapshot(data, nonce, "another-token"))
  }

  @Test
  fun snapshotRejectsWrongTokenAndTampering() {
    val plain = "secret".toByteArray(StandardCharsets.UTF_8)
    val (sealed, iv) = PopopxDeviceSync.sealSnapshot(plain, "right-token")
    assertNull(PopopxDeviceSync.openSnapshot(sealed, iv, "wrong-token"))
    val tampered = sealed.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
    assertNull(PopopxDeviceSync.openSnapshot(tampered, iv, "right-token"))
  }

  @Test
  fun snapshotIvIsFreshPerSeal() {
    val plain = "same".toByteArray(StandardCharsets.UTF_8)
    val first = PopopxDeviceSync.sealSnapshot(plain, "tok")
    val second = PopopxDeviceSync.sealSnapshot(plain, "tok")
    assertFalse(first.second.contentEquals(second.second))
    assertFalse(first.first.contentEquals(second.first))
  }

  @Test
  fun healthSnapshotFrameMatchesThePhoneSender() {
    // The eleventh envelope: the same seal as ENTITLEMENT_SNAPSHOT, carrying the morning brief
    // (day / steps / restingHeartRate / sleepMinutes / updatedAtMs). A rename on the phone side
    // must fail here before it fails silently at runtime.
    val token = "pair-token-health"
    val json = """{"day":"2026-12-07","restingHeartRate":58,"sleepMinutes":420,"steps":8000,"updatedAtMs":1700000000000}"""
    val (sealed, iv) = PopopxDeviceSync.sealSnapshot(json.toByteArray(StandardCharsets.UTF_8), token)
    val b64 = java.util.Base64.getUrlEncoder().withoutPadding()
    val text = PopopxDeviceSync.encode(
      Envelope(
        Kind.HEALTH_SNAPSHOT,
        "health-1700000000000",
        mapOf("alg" to "A256GCM", "iv" to b64.encodeToString(iv), "data" to b64.encodeToString(sealed)),
      )
    )
    val back = PopopxDeviceSync.decode(text)!!
    assertEquals(Kind.HEALTH_SNAPSHOT, back.kind)

    val data = java.util.Base64.getUrlDecoder().decode(back.payload["data"]!!)
    val nonce = java.util.Base64.getUrlDecoder().decode(back.payload["iv"]!!)
    val opened = PopopxDeviceSync.openSnapshot(data, nonce, token)!!
    val snapshot = chat.popopx.common.localai.PopopxHealthSnapshot.fromJson(String(opened, StandardCharsets.UTF_8))!!
    assertEquals("2026-12-07", snapshot.day)
    assertEquals(8_000, snapshot.steps)
    assertEquals(58, snapshot.restingHeartRate)
    assertEquals(420, snapshot.sleepMinutes)
    assertEquals(1700000000000L, snapshot.updatedAtMs)
    assertNull(PopopxDeviceSync.openSnapshot(data, nonce, "another-token"))
  }

  @Test
  fun snapshotKeyIsSha256OfToken() {
    // NIST vector: SHA-256("abc") is a fixed, published value.
    val key = PopopxDeviceSync.snapshotKey("abc")
    val hex = key.encoded.joinToString("") { "%02x".format(it) }
    assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hex)
  }
}
