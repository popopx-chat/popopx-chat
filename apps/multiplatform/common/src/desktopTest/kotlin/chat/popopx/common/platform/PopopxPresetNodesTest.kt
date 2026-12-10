package chat.popopx.common.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Kotlin half of the preset-node seam: the payload splitter, the never-throw fallback, and the
 * actual [PopopxPresetNodes] entry points as they behave without the native library loaded (the
 * test JVM never loads `libapp-lib`; the native roundtrip itself is driven by the C harness in
 * scripts/preset-nodes/test_decoder.py).
 */
class PopopxPresetNodesTest {

  @Test
  fun aMissingOrBlankPayloadDecodesToNothing() {
    assertEquals(emptyList(), popopxPresetNodeLines(null))
    assertEquals(emptyList(), popopxPresetNodeLines(ByteArray(0)))
    assertEquals(emptyList(), popopxPresetNodeLines("\n \n\t\r\n".encodeToByteArray()))
  }

  @Test
  fun linesAreTrimmedAndKeepTheirCompiledOrder() {
    val bytes = "smp1.example.invalid\r\nsmp2.example.invalid\n".encodeToByteArray()
    assertEquals(
      listOf("smp1.example.invalid", "smp2.example.invalid"),
      popopxPresetNodeLines(bytes),
    )
  }

  @Test
  fun theJniPayloadIsZeroedOnceDecoded() {
    val payload = "smp1.example.invalid\n".encodeToByteArray()
    assertEquals(listOf("smp1.example.invalid"), popopxPresetNodeLines(payload))
    assertTrue(payload.all { it == 0.toByte() }, "the JNI byte array must be wiped after decoding")
  }

  @Test
  fun aNativeFailureYieldsNothingInsteadOfThrowing() {
    assertEquals(emptyList(), popopxPresetNodesRead("smp") { throw UnsatisfiedLinkError("no library") })
  }

  @Test
  fun theActualSeamNeverThrowsBeforeTheNativeLibraryLoads() {
    // With libapp-lib unloaded both calls hit the UnsatisfiedLinkError branch and return empty;
    // if this module ever starts loading the library, the values must be bare hostnames.
    assertTrue(PopopxPresetNodes.smp().all { it.isNotBlank() && !it.contains("://") && it.none(Char::isWhitespace) })
    assertTrue(PopopxPresetNodes.xftp().all { it.isNotBlank() && !it.contains("://") && it.none(Char::isWhitespace) })
    assertEquals(emptyMap(), PopopxPresetNodes.smpPins())
  }

  @Test
  fun pinRowsSplitOnTheUnitSeparatorAndOnlyKeepPinnedHosts() {
    val bytes = "smp1.example.invalid\u001FpinOne\nsmp2.example.invalid\nsmp3.example.invalid\u001F\n".encodeToByteArray()
    assertEquals(
      mapOf("smp1.example.invalid" to "pinOne"),
      popopxPresetNodePinRows(bytes),
    )
    assertTrue(bytes.all { it == 0.toByte() }, "the JNI byte array must be wiped after decoding")
    assertEquals(emptyMap(), popopxPresetNodePinRows(null))
    assertEquals(emptyMap(), popopxPresetNodePinsRead("smp") { throw UnsatisfiedLinkError("no library") })
  }
}
