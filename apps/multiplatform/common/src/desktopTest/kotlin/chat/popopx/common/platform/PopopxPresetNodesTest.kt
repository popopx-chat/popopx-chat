package chat.popopx.common.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Kotlin half of the preset-node seam: the payload splitter, the never-throw fallback, and the
 * actual [PopopxPresetNodes] entry points as they behave without the native library loaded (the
 * test JVM never loads `libapp-lib`; the JNI roundtrip itself is driven by the C harness in
 * scripts/presets/test_gen_preset_blob.py).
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
    val bytes = "smp://a@smp1.example.invalid:443\r\nsmp://b@smp2.example.invalid:443\n".encodeToByteArray()
    assertEquals(
      listOf("smp://a@smp1.example.invalid:443", "smp://b@smp2.example.invalid:443"),
      popopxPresetNodeLines(bytes),
    )
  }

  @Test
  fun theJniPayloadIsZeroedOnceDecoded() {
    val payload = "smp://a@smp1.example.invalid:443\n".encodeToByteArray()
    assertEquals(listOf("smp://a@smp1.example.invalid:443"), popopxPresetNodeLines(payload))
    assertTrue(payload.all { it == 0.toByte() }, "the JNI byte array must be wiped after decoding")
  }

  @Test
  fun aNativeFailureYieldsNothingInsteadOfThrowing() {
    assertEquals(emptyList(), popopxPresetNodesRead("smp") { throw UnsatisfiedLinkError("no library") })
  }

  @Test
  fun theActualSeamNeverThrowsBeforeTheNativeLibraryLoads() {
    // With libapp-lib unloaded both calls hit the UnsatisfiedLinkError branch and return empty;
    // if this module ever starts loading the library, the values must still be well-formed URIs.
    assertTrue(PopopxPresetNodes.smp().all { it.startsWith("smp://") })
    assertTrue(PopopxPresetNodes.xftp().all { it.startsWith("xftp://") })
  }
}
