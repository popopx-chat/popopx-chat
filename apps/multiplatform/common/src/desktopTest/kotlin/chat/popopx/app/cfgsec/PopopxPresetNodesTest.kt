package chat.popopx.app.cfgsec

import chat.popopx.common.cfgsec.PopopxPresetNodes
import chat.popopx.common.cfgsec.PopopxPresetNodes.Kind
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The Kotlin read surface of the preset-node contract exercises the growth loop through its decode seam:
 * the committed C table itself is pinned by the host-side ctest (`popopx_preset_nodes_test`), which calls
 * `popopx_preset_nodes_copy` against `PopopxPresetNodesData.generated.c` (byte-identical to the iOS lane's
 * committed table).
 */
class PopopxPresetNodesTest {
  private val smpFallback =
    (1..8).map { "smp$it.example.invalid" } + (1..5).map { "s$it.example.invalid" }
  private val xftpFallback =
    listOf("xftp1.example.invalid", "xftp6.example.invalid", "xftp8.example.invalid") +
      listOf("x1.example.invalid", "x2.example.invalid")

  @Test
  fun theFallbackPayloadDecodesToTheThirteenAndFivePlaceholders() {
    val calls = mutableListOf<Int>()
    val smp = PopopxPresetNodes.hosts(Kind.SMP.raw) { _, capacity ->
      calls += capacity
      smpFallback.joinToString("\n")
    }
    assertEquals(smpFallback, smp)
    assertEquals(listOf(8192), calls)

    val xftp = PopopxPresetNodes.hosts(Kind.XFTP.raw) { _, _ -> xftpFallback.joinToString("\n") }
    assertEquals(xftpFallback, xftp)
  }

  @Test
  fun theBufferProbeGrowsTheCapacityUntilTheDecoderFits() {
    val calls = mutableListOf<Pair<Int, Int>>()
    val payload = "smp9.example.invalid\nsmp10.example.invalid"
    val hosts = PopopxPresetNodes.hosts(Kind.SMP.raw) { kind, capacity ->
      calls += kind to capacity
      if (capacity < 100_000) null else payload
    }
    assertEquals(listOf("smp9.example.invalid", "smp10.example.invalid"), hosts)
    assertEquals(listOf(0 to 8192, 0 to 65_536, 0 to 524_288), calls)
  }

  @Test
  fun decodeFailuresAndUnknownKindsYieldAnEmptyListWithoutThrowing() {
    // "" is the bridge's failure sentinel (-1 unknown kind, -3 malformed, -4 allocation).
    assertEquals(emptyList(), PopopxPresetNodes.hosts(2) { _, _ -> "" })
    // A missing native library must degrade, not crash.
    assertEquals(emptyList(), PopopxPresetNodes.hosts(Kind.SMP.raw) { _, _ ->
      throw UnsatisfiedLinkError("no app-lib in this JVM")
    })
    // A decoder that never fits exhausts the bounded loop and gives up.
    val calls = mutableListOf<Int>()
    assertEquals(emptyList(), PopopxPresetNodes.hosts(Kind.SMP.raw) { _, capacity ->
      calls += capacity
      null
    })
    assertEquals(listOf(8192, 65_536, 524_288), calls)
  }
}
