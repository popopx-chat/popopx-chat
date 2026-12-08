package chat.popopx.app.embedded

import chat.popopx.common.embedded.POPOPX_PECS_BLE_MAX_CHARACTERISTIC_VALUE
import chat.popopx.common.embedded.POPOPX_PECS_CRL_MAX_SIZE
import chat.popopx.common.embedded.PopopxPecsCrlFragmenter
import chat.popopx.common.embedded.PopopxPecsBleFraming
import chat.popopx.common.embedded.popopxPecsBleSessionMtuError
import chat.popopx.common.embedded.popopxPecsBleWriteCapacity
import chat.popopx.common.embedded.popopxPecsCredentialWriteError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The profile's three size layers, pinned apart: the ATT write capacity is min(negotiated MTU - 3,
// 512) — never the requested MTU, never 514 — the PECS unit the framing carries is up to 1024
// bytes, and the CRL document behind 5ec50006 is up to 760 bytes, fragmented into B/K/E writes.

class PopopxBleWriteCapacityTest {
  @Test
  fun writeCapacityLadderMatchesTheProfile() {
    assertEquals(20, popopxPecsBleWriteCapacity(null), "no negotiation result falls back to the BLE floor 23")
    assertEquals(20, popopxPecsBleWriteCapacity(23))
    assertEquals(38, popopxPecsBleWriteCapacity(41))
    assertEquals(244, popopxPecsBleWriteCapacity(247))
    assertEquals(512, popopxPecsBleWriteCapacity(517), "one attribute value cannot exceed 512 bytes")
    assertEquals(512, popopxPecsBleWriteCapacity(515), "first MTU past the value cap")
    assertEquals(509, popopxPecsBleWriteCapacity(512), "below the cap the full MTU-3 applies")
    assertEquals(20, popopxPecsBleWriteCapacity(10), "never below the write floor")
    assertEquals(512, POPOPX_PECS_BLE_MAX_CHARACTERISTIC_VALUE)
  }

  @Test
  fun theRequestedMtuNeverBecomesAWriteCapacity() {
    // A link that requested 517 but negotiated nothing stays at the floor; a 517 negotiation caps
    // at 512. 514 (517 - 3) must never be produced: it is decoder-only arithmetic.
    val atFloor = popopxPecsBleWriteCapacity(null)
    val atCap = popopxPecsBleWriteCapacity(517)
    assertEquals(20, atFloor)
    assertEquals(512, atCap)

    // Worst real case: the largest PECS unit (1024-byte frame + 2-byte prefix) splits without a
    // single 514-byte write and without exceeding the ATT value cap.
    val unit = ByteArray(1026) { (it * 13).toByte() }
    val chunks = assertNotNull(PopopxPecsBleFraming.split(unit, atCap))
    assertEquals(listOf(512, 512, 2), chunks.map { it.size })
    assertTrue(chunks.all { it.size <= POPOPX_PECS_BLE_MAX_CHARACTERISTIC_VALUE })
    assertTrue(chunks.none { it.size == 514 })
    assertEquals(unit.size, chunks.sumOf { it.size })
  }

  @Test
  fun theCrlDocumentCeilingExceedsOneWriteAndStillFragments() {
    // 760-byte CRL document vs 512-byte ATT write: the fragmenter bridges the gap; every frame
    // stays one plain write and the sequence ends with COMPLETE.
    val crl = ByteArray(POPOPX_PECS_CRL_MAX_SIZE) { (it * 7).toByte() }.also { it[0] = 'P'.code.toByte() }
    val frames = assertNotNull(PopopxPecsCrlFragmenter.frames(crl, epoch = 4L, txId = 0x33, capacity = popopxPecsBleWriteCapacity(517)))
    assertTrue(frames.all { it.size <= 512 })
    assertEquals('B'.code.toByte(), frames.first()[0])
    assertEquals(2, frames.last().size)
    assertEquals('E'.code.toByte(), frames.last()[0])

    // A CRL that fits one write keeps the legacy whole-CRL form.
    val legacy = assertNotNull(PopopxPecsCrlFragmenter.frames(ByteArray(512) { 1 }, 4L, 0x33, 512))
    assertEquals(1, legacy.size)
    assertEquals(512, legacy.single().size)
  }

  @Test
  fun credentialsAreRefusedNotFragmentedPastOneAuthWrite() {
    // 193 bytes is the profile's largest encoded credential; it fits every real capacity.
    assertNull(popopxPecsCredentialWriteError(193, 244))
    assertNull(popopxPecsCredentialWriteError(193, 512))
    assertNull(popopxPecsCredentialWriteError(193, 193), "equal size still fits one complete write")

    // Below the credential size the profile defines no split for 5ec50005, so the call fails with
    // both sizes named; it must never borrow the CRL fragmenter's B/K/E form.
    val refusal = assertNotNull(popopxPecsCredentialWriteError(193, 20))
    assertTrue(refusal.contains("193"), "names the credential size: $refusal")
    assertTrue(refusal.contains("20"), "names the write capacity: $refusal")
    assertTrue(refusal.contains("no split"), "states the profile gap: $refusal")
  }

  @Test
  fun theSessionIsNeverArmedAtTheUnnegotiatedBleFloor() {
    // The 69-byte first handshake unit (2 framing + 34 header + kind + 32 ephemeral) cannot cross
    // a 20-byte floor window, so arming the session at MTU 23 (or no negotiation result at all)
    // is refused outright; every negotiated window above the floor arms.
    val atFloor = assertNotNull(popopxPecsBleSessionMtuError(23), "MTU 23 must refuse")
    assertTrue(atFloor.contains("MTU 23"), "names the floor: $atFloor")
    assertTrue(atFloor.contains("69"), "names the handshake unit that cannot fit: $atFloor")
    val unnegotiated = assertNotNull(popopxPecsBleSessionMtuError(null), "no negotiation result must refuse")
    assertTrue(unnegotiated.contains("MTU 23"), "treats an unnegotiated link as the floor: $unnegotiated")

    assertNull(popopxPecsBleSessionMtuError(41), "38-byte capacity arms the session")
    assertNull(popopxPecsBleSessionMtuError(247))
    assertNull(popopxPecsBleSessionMtuError(517))
    // The credential and CRL characteristics keep their floor slicing: this rule judges only the
    // session handshake, so the capacity ladder is unchanged by it.
    assertEquals(20, popopxPecsBleWriteCapacity(23))
    assertEquals(244, popopxPecsBleWriteCapacity(247))
    assertEquals(512, popopxPecsBleWriteCapacity(517))
  }
}
