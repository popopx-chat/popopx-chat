package chat.popopx.desktop.pairing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

// Contract of the address printed inside the pairing QR: only a physical, on-link IPv4 that a
// phone on the same network can route to may be selected — never loopback, link-local, or a
// VPN / container / bridge interface that exists only inside this machine.

class LanAddressSelectionTest {
  private fun cand(name: String, address: String, up: Boolean = true, loopback: Boolean = false) =
    LanCandidate(name, up, loopback, address)

  @Test
  fun prefersEn0AmongRealAndVirtualInterfaces() {
    assertEquals(
      "192.168.3.161",
      selectLanAddress(
        listOf(
          cand("utun3", "10.8.0.2"),
          cand("bridge100", "192.168.64.1"),
          cand("docker0", "172.17.0.1"),
          cand("en5", "192.168.1.9"),
          cand("en0", "192.168.3.161"),
        )
      ),
    )
  }

  @Test
  fun fallsBackToAnotherPhysicalInterface() {
    assertEquals("10.0.0.5", selectLanAddress(listOf(cand("en7", "10.0.0.5"))))
  }

  @Test
  fun skipsDownInterfaces() {
    assertEquals(
      "10.0.0.5",
      selectLanAddress(listOf(cand("en0", "192.168.3.161", up = false), cand("en7", "10.0.0.5"))),
    )
  }

  @Test
  fun rejectsLoopbackLinkLocalAndMalformed() {
    assertNull(selectLanAddress(listOf(cand("lo0", "127.0.0.1", loopback = true))))
    assertNull(selectLanAddress(listOf(cand("en0", "169.254.10.2"))))
    assertNull(selectLanAddress(listOf(cand("en0", "192.168.3"))))
    assertNull(selectLanAddress(listOf(cand("en0", "not-an-ip"))))
  }

  @Test
  fun rejectsVirtualInterfacesEvenWhenTheyAreTheOnlySiteLocalOnes() {
    assertNull(
      selectLanAddress(
        listOf(
          cand("utun0", "192.168.99.1"),
          cand("bridge0", "192.168.2.1"),
          cand("docker0", "172.17.0.1"),
          cand("ap1", "172.20.10.1"),
        )
      ),
    )
  }

  @Test
  fun siteLocalWinsOverPublicEvenOnAnotherPhysicalInterface() {
    assertEquals(
      "192.168.1.9",
      selectLanAddress(listOf(cand("en0", "203.0.113.7"), cand("en7", "192.168.1.9"))),
    )
  }
}
