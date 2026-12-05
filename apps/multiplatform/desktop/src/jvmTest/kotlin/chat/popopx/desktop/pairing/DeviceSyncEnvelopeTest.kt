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
  fun allNineKindsRoundTripWithHostileValues() {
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
  fun snapshotKeyIsSha256OfToken() {
    // NIST vector: SHA-256("abc") is a fixed, published value.
    val key = PopopxDeviceSync.snapshotKey("abc")
    val hex = key.encoded.joinToString("") { "%02x".format(it) }
    assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hex)
  }
}
