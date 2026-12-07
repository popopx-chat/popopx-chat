package chat.popopx.app.embedded

import chat.popopx.common.crypto.sha256
import chat.popopx.common.embedded.POPOPX_PECS_CRL_MAX_ENTRIES
import chat.popopx.common.embedded.POPOPX_PECS_CRL_MAX_SIZE
import chat.popopx.common.embedded.POPOPX_PECS_CRL_MIN_SIZE
import chat.popopx.common.embedded.PopopxPecsAuthState
import chat.popopx.common.embedded.PopopxPecsAuthStatus
import chat.popopx.common.embedded.PopopxPecsCrlFragmenter
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Mobile Profile v0.3 wire formats: the CRL fragment protocol behind 5ec50006 and the binary status
// header behind 5ec50005. Both are pinned against the profile's own worked examples — the 17/17/4
// BEGIN slices at a 20-byte write capacity, CHUNK seq/offset ordering, and the six state bytes.

private fun fakeCrl(bytes: Int): ByteArray = ByteArray(bytes) { (it * 7).toByte() }.also { it[0] = 'P'.code.toByte() }

private fun le16(frame: ByteArray, offset: Int): Int =
  (frame[offset].toInt() and 0xFF) or ((frame[offset + 1].toInt() and 0xFF) shl 8)

private fun le32(frame: ByteArray, offset: Int): Long =
  (frame[offset].toLong() and 0xFF) or
    ((frame[offset + 1].toLong() and 0xFF) shl 8) or
    ((frame[offset + 2].toLong() and 0xFF) shl 16) or
    ((frame[offset + 3].toLong() and 0xFF) shl 24)

/** `state | reason | UTF-8 text`, the exact read shape of characteristic 5ec50005. */
private fun authStatus(state: Int, reason: Int, text: String): ByteArray =
  byteArrayOf(state.toByte(), reason.toByte()) + text.encodeToByteArray()

class PopopxPecsProvisioningTest {
  // MARK: auth status (5ec50005)

  @Test
  fun authStatusDecodesEveryProfileState() {
    val idle = assertNotNull(PopopxPecsAuthStatus.decode(authStatus(0, 0, "awaiting credential")))
    assertEquals(PopopxPecsAuthState.IDLE, idle.state)
    assertEquals(0, idle.stateByte)
    assertEquals(0, idle.reason)
    assertEquals("awaiting credential", idle.text)
    assertFalse(idle.isTerminal)

    assertEquals(PopopxPecsAuthState.RECEIVED, assertNotNull(PopopxPecsAuthStatus.decode(authStatus(1, 0, ""))).state)
    assertEquals(PopopxPecsAuthState.VERIFYING, assertNotNull(PopopxPecsAuthStatus.decode(authStatus(2, 0, ""))).state)

    val stored = assertNotNull(PopopxPecsAuthStatus.decode(authStatus(3, 0, "credential stored")))
    assertEquals(PopopxPecsAuthState.STORED, stored.state)
    assertFalse(stored.isTerminal, "STORED still waits for the handle reload")

    val applied = assertNotNull(PopopxPecsAuthStatus.decode(authStatus(4, 0, "credential stored")))
    assertEquals(PopopxPecsAuthState.APPLIED, applied.state)
    assertTrue(applied.isTerminal)

    val rejected = assertNotNull(PopopxPecsAuthStatus.decode(authStatus(5, -12, "credential rejected (-12)")))
    assertEquals(PopopxPecsAuthState.FAILED, rejected.state)
    assertTrue(rejected.isTerminal)
    assertEquals(-12, rejected.reason, "reason is the signed low byte of POPOPX_ERR_CREDENTIAL")
    assertEquals("credential rejected (-12)", rejected.text)

    val initFailed = assertNotNull(PopopxPecsAuthStatus.decode(authStatus(5, -3, "credential stored; init failed")))
    assertEquals(PopopxPecsAuthState.FAILED, initFailed.state)
    assertEquals(-3, initFailed.reason, "POPOPX_ERR_AUTH as the applying code")
  }

  @Test
  fun authStatusReasonIsTheSignedLowByteOfTheErrorCode() {
    // The wire byte -> the value the C core stores (int8_t). Wire 0x80..0xFF are negative.
    val table = listOf(0x00 to 0, 0x01 to 1, 0x7F to 127, 0x80 to -128, 0xFF to -1)
    for ((wire, signed) in table) {
      val status = assertNotNull(
        PopopxPecsAuthStatus.decode(byteArrayOf(5, wire.toByte())),
        "wire $wire must decode",
      )
      assertEquals(signed, status.reason, "reason wire byte 0x%02X".format(wire))
    }

    // Negative never surfaces as 128..255 anywhere on the byte range.
    for (wire in 0x80..0xFF) {
      val reason = assertNotNull(PopopxPecsAuthStatus.decode(byteArrayOf(5, wire.toByte()))).reason
      assertTrue(reason in -128..-1, "wire 0x%02X decoded to %d".format(wire, reason))
    }

    // A reason byte this client has no code for decodes factually, without throwing.
    assertEquals(66, assertNotNull(PopopxPecsAuthStatus.decode(byteArrayOf(5, 0x42))).reason)

    // The six wire states are unchanged, and only APPLIED/FAILED stay terminal; success remains an
    // APPLIED-only decision at the call sites, so a signed reason changes no verdict.
    assertEquals(listOf(0, 1, 2, 3, 4, 5), PopopxPecsAuthState.entries.map { it.wire })
    assertTrue(assertNotNull(PopopxPecsAuthStatus.decode(byteArrayOf(4, 0))).isTerminal)
    assertTrue(assertNotNull(PopopxPecsAuthStatus.decode(byteArrayOf(5, 0xF4.toByte()))).isTerminal)
    assertFalse(assertNotNull(PopopxPecsAuthStatus.decode(byteArrayOf(3, 0))).isTerminal)
  }

  @Test
  fun authStatusStaysFactualOnUnknownOrTruncatedValues() {
    // A newer firmware may define more states; the raw byte is kept and the state stays null.
    val future = assertNotNull(PopopxPecsAuthStatus.decode(authStatus(9, 0, "?")))
    assertNull(future.state)
    assertEquals(9, future.stateByte)
    assertFalse(future.isTerminal)

    // Fewer than the two fixed bytes is not a status at all.
    assertNull(PopopxPecsAuthStatus.decode(ByteArray(0)))
    assertNull(PopopxPecsAuthStatus.decode(byteArrayOf(4)))

    // The text is raw UTF-8; a malformed tail is replaced, never thrown on.
    assertEquals("授权已写入", assertNotNull(PopopxPecsAuthStatus.decode(authStatus(4, 0, "授权已写入"))).text)
    val lossy = assertNotNull(PopopxPecsAuthStatus.decode(byteArrayOf(4, 0, 0xFF.toByte())))
    assertTrue(lossy.text.contains('\uFFFD'))
  }

  // MARK: CRL fragmentation (5ec50006)

  @Test
  fun shortCrlsTakeTheLegacyWholeWriteForm() {
    val encoded = fakeCrl(POPOPX_PECS_CRL_MIN_SIZE)
    val single = assertNotNull(PopopxPecsCrlFragmenter.frames(encoded, epoch = 7L, txId = 0x2A, capacity = 120))
    assertEquals(1, single.size)
    assertContentEquals(encoded, single.single())
    assertEquals('P'.code.toByte(), single.single()[0], "legacy form starts with the CRL magic")

    // One byte over the write capacity must fragment instead of relying on a GATT long write.
    val fragmented = assertNotNull(PopopxPecsCrlFragmenter.frames(encoded, 7L, 0x2A, capacity = 119))
    assertEquals('B'.code.toByte(), fragmented.first()[0])
    assertEquals('E'.code.toByte(), fragmented.last()[0])
  }

  @Test
  fun aFullCrlFragmentsAtTheLowestMtu() {
    val encoded = fakeCrl(POPOPX_PECS_CRL_MAX_SIZE) // 760 bytes = the profile's 16 entries
    val txId = 0x5C.toByte()
    val frames = assertNotNull(PopopxPecsCrlFragmenter.frames(encoded, epoch = 9L, txId = txId, capacity = 20))

    // BEGIN: the 38-byte payload in parts 0..2, sliced 17 / 17 / 4 at a 20-byte write capacity.
    val begins = frames.take(3)
    assertEquals(listOf(20, 20, 7), begins.map { it.size })
    begins.forEachIndexed { part, frame ->
      assertEquals('B'.code.toByte(), frame[0])
      assertEquals(txId, frame[1])
      assertEquals(part.toByte(), frame[2])
    }
    val beginPayload = begins.fold(ByteArray(0)) { acc, frame -> acc + frame.copyOfRange(3, frame.size) }
    assertEquals(PopopxPecsCrlFragmenter.BEGIN_PAYLOAD_BYTES, beginPayload.size)
    assertEquals(POPOPX_PECS_CRL_MAX_SIZE, le16(beginPayload, 0))
    assertEquals(9L, le32(beginPayload, 2))
    assertContentEquals(sha256(encoded), beginPayload.copyOfRange(6, 38))

    // CHUNKs: seq 0.., absolute offsets, at most 14 data bytes each, whole CRL covered in order.
    val chunks = frames.subList(3, frames.size - 1)
    assertEquals((POPOPX_PECS_CRL_MAX_SIZE + 13) / 14, chunks.size)
    var offset = 0
    chunks.forEachIndexed { seq, frame ->
      assertEquals('K'.code.toByte(), frame[0])
      assertEquals(txId, frame[1])
      assertEquals(seq, le16(frame, 2), "seq counts from 0 without gaps")
      assertEquals(offset, le16(frame, 4), "offsets are absolute byte positions")
      val data = frame.copyOfRange(6, frame.size)
      assertTrue(data.size in 1..14)
      offset += data.size
    }
    assertEquals(encoded.size, offset)
    assertContentEquals(encoded, chunks.fold(ByteArray(0)) { acc, frame -> acc + frame.copyOfRange(6, frame.size) })

    // COMPLETE closes the transaction under the same tx_id.
    val complete = frames.last()
    assertEquals(2, complete.size)
    assertEquals('E'.code.toByte(), complete[0])
    assertEquals(txId, complete[1])
  }

  @Test
  fun oneBeginPartWhenTheWriteCarriesTheWholeHeader() {
    val encoded = fakeCrl(200)
    val frames = assertNotNull(PopopxPecsCrlFragmenter.frames(encoded, epoch = 1L, txId = 0x11, capacity = 41))
    val begin = frames.first()
    assertEquals(41, begin.size, "3-byte BEGIN header plus the whole 38-byte payload")
    assertEquals(0.toByte(), begin[2])
    assertEquals(0, le16(frames[1], 4), "the first CHUNK starts at offset 0")
    assertEquals(41, frames[1].size, "6-byte CHUNK header plus 35 data bytes")
    assertEquals(6, frames.size - 2, "six CHUNKs of 35 bytes between one BEGIN and one COMPLETE")
  }

  @Test
  fun fragmenterRefusesOutOfProfileDocuments() {
    val txId = 1.toByte()
    assertNull(PopopxPecsCrlFragmenter.frames(ByteArray(119), 1L, txId, 20), "fewer bytes than header+signature")
    assertNull(PopopxPecsCrlFragmenter.frames(ByteArray(761), 1L, txId, 20), "past the profile ceiling")
    assertNull(PopopxPecsCrlFragmenter.frames(fakeCrl(120), -1L, txId, 20), "negative epoch")
    assertNull(PopopxPecsCrlFragmenter.frames(fakeCrl(120), 0x1_0000_0000L, txId, 20), "epoch past u32")
    assertNull(
      PopopxPecsCrlFragmenter.frames(fakeCrl(760), 1L, txId, 15),
      "capacity too narrow for BEGIN in three parts",
    )
    assertNotNull(
      PopopxPecsCrlFragmenter.frames(fakeCrl(760), 1L, txId, 16),
      "the narrowest workable capacity",
    )
    assertEquals(16, POPOPX_PECS_CRL_MAX_ENTRIES)
  }
}
