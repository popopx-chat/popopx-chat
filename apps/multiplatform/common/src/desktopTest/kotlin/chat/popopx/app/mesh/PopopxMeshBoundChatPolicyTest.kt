package chat.popopx.app.mesh

import chat.popopx.common.mesh.PopopxMeshBoundChatPolicy
import chat.popopx.common.mesh.PopopxMeshContactLink
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.CreatedConnLink
import chat.popopx.common.model.ConnectionMode
import chat.popopx.common.model.Contact
import chat.popopx.common.model.ContactStatus
import chat.popopx.common.model.PreparedContact
import chat.popopx.common.mesh.PopopxChatTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxMeshBoundChatPolicyTest {
  private val fingerprintA = "11".repeat(32)
  private val fingerprintB = "22".repeat(32)

  private fun link(
    contactId: Long = 7L,
    fingerprint: String = fingerprintA,
    updatedAtMillis: Long = 1_000L,
  ) = PopopxMeshContactLink(
    contactId = contactId,
    meshFingerprint = fingerprint,
    smpIdentity = "smp://bound",
    createdAtMillis = updatedAtMillis,
    updatedAtMillis = updatedAtMillis,
  )

  private fun chat(
    contact: Contact =
      Contact.sampleData.copy(
        contactId = 7L,
        activeConn = null,
        contactStatus = ContactStatus.Active,
      ),
  ) = ChatInfo.Direct(contact)

  @Test
  fun validBindingWithMeshOnKeepsComposerUsableWithoutSmpLink() {
    val state =
      PopopxMeshBoundChatPolicy.stateFor(
        chatInfo = chat(),
        meshEnabled = true,
        links = listOf(link()),
        route = PopopxChatTransport.OFFLINE,
      )
    assertTrue(state.meshBound)
    assertTrue(state.composerVisible, "a valid mesh binding must not hide the composer when the SMP link is gone")
    assertTrue(state.composerEnabled)
    assertTrue(state.preferMeshTransport)
    assertTrue(state.showBleStatus, "the bound offline chat must show the BLE direct status hint")
    assertTrue(state.suppressConnectPrompt, "the old connect prompt must not block the bound chat")
  }

  @Test
  fun preparedOrAcceptingContactKeepsConnectFlowEvenWithMeshBinding() {
    val prepared =
      Contact.sampleData.copy(
        contactId = 7L,
        activeConn = null,
        contactStatus = ContactStatus.Active,
        preparedContact = PreparedContact(
          connLinkToConnect = CreatedConnLink("smp://prepared", null),
          uiConnLinkType = ConnectionMode.Con,
        ),
      )
    val preparedState =
      PopopxMeshBoundChatPolicy.stateFor(
        chatInfo = chat(prepared),
        meshEnabled = true,
        links = listOf(link()),
        route = PopopxChatTransport.ONLINE,
      )
    assertFalse(preparedState.meshBound, "a prepared contact must surface the SMP connect flow, not mesh")
    assertFalse(preparedState.composerVisible)
    assertFalse(preparedState.composerEnabled)
    assertFalse(preparedState.preferMeshTransport)
    assertFalse(preparedState.showBleStatus)
    assertFalse(preparedState.suppressConnectPrompt)

    val accepting =
      Contact.sampleData.copy(
        contactId = 7L,
        activeConn = null,
        contactStatus = ContactStatus.Active,
        contactRequestId = 42L,
      )
    val acceptingState =
      PopopxMeshBoundChatPolicy.stateFor(
        chatInfo = chat(accepting),
        meshEnabled = true,
        links = listOf(link()),
        route = PopopxChatTransport.ONLINE,
      )
    assertFalse(acceptingState.meshBound, "a pending incoming request must surface the accept flow, not mesh")
    assertFalse(acceptingState.composerVisible)
    assertFalse(acceptingState.preferMeshTransport)
    assertFalse(acceptingState.suppressConnectPrompt)
  }

  @Test
  fun deletedSmpLinkWithMeshBindingStillShowsBoundComposer() {
    val deleted =
      Contact.sampleData.copy(
        contactId = 7L,
        activeConn = null,
        contactStatus = ContactStatus.Deleted,
      )
    val deletedState =
      PopopxMeshBoundChatPolicy.stateFor(
        chatInfo = chat(deleted),
        meshEnabled = true,
        links = listOf(link()),
        route = PopopxChatTransport.ONLINE,
      )
    assertTrue(deletedState.meshBound)
    assertTrue(deletedState.composerVisible)
    assertTrue(deletedState.composerEnabled)
    assertTrue(deletedState.preferMeshTransport)
  }

  @Test
  fun meshOffOrMissingOrInvalidBindingIsNegativeControl() {
    val chat = chat()
    val off =
      PopopxMeshBoundChatPolicy.stateFor(
        chatInfo = chat,
        meshEnabled = false,
        links = listOf(link()),
        route = PopopxChatTransport.ONLINE,
      )
    assertFalse(off.meshBound)
    assertFalse(off.composerEnabled, "mesh master switch off keeps the SMP-only gate")
    assertFalse(off.preferMeshTransport)
    assertFalse(off.showBleStatus)

    val missing =
      PopopxMeshBoundChatPolicy.stateFor(
        chatInfo = chat,
        meshEnabled = true,
        links = emptyList(),
        route = PopopxChatTransport.ONLINE,
      )
    assertFalse(missing.meshBound)
    assertFalse(missing.composerEnabled)

    val otherContact = link(contactId = 99L)
    val notBound =
      PopopxMeshBoundChatPolicy.stateFor(
        chatInfo = chat,
        meshEnabled = true,
        links = listOf(otherContact),
        route = PopopxChatTransport.ONLINE,
      )
    assertFalse(notBound.meshBound)
    assertFalse(notBound.composerEnabled)

    val invalid =
      PopopxMeshBoundChatPolicy.stateFor(
        chatInfo = chat,
        meshEnabled = true,
        links = listOf(link(fingerprint = "not-hex")),
        route = PopopxChatTransport.ONLINE,
      )
    assertFalse(invalid.meshBound)
    assertFalse(invalid.composerEnabled)
  }

  @Test
  fun onlineSmpReadyBoundChatPrefersSmpUntilPeerIsInRangeOrLinkDegrades() {
    val ready = Contact.sampleData.copy(contactId = 7L)
    val online =
      PopopxMeshBoundChatPolicy.stateFor(
        chatInfo = chat(ready),
        meshEnabled = true,
        links = listOf(link()),
        route = PopopxChatTransport.ONLINE,
        peerInRange = false,
      )
    assertTrue(online.meshBound)
    assertTrue(online.composerVisible)
    assertTrue(online.composerEnabled)
    assertFalse(online.preferMeshTransport, "online SMP with no observed BLE peer stays on the online path")
    assertFalse(online.showBleStatus)
    assertTrue(online.suppressConnectPrompt)

    val nearby =
      PopopxMeshBoundChatPolicy.stateFor(
        chatInfo = chat(ready),
        meshEnabled = true,
        links = listOf(link()),
        route = PopopxChatTransport.ONLINE,
        peerInRange = true,
      )
    assertTrue(nearby.preferMeshTransport)
    assertTrue(nearby.showBleStatus)

    val relayDown =
      PopopxMeshBoundChatPolicy.stateFor(
        chatInfo = chat(ready),
        meshEnabled = true,
        links = listOf(link()),
        route = PopopxChatTransport.MESH_NEARBY,
      )
    assertTrue(relayDown.preferMeshTransport)
    assertTrue(relayDown.showBleStatus)

    val offlineIsland =
      PopopxMeshBoundChatPolicy.stateFor(
        chatInfo = chat(ready),
        meshEnabled = true,
        links = listOf(link()),
        route = PopopxChatTransport.OFFLINE,
        peerInRange = false,
      )
    assertTrue(offlineIsland.meshBound)
    assertTrue(offlineIsland.composerVisible)
    assertTrue(offlineIsland.composerEnabled)
    assertTrue(offlineIsland.preferMeshTransport, "offline island with a durable mesh binding must still send over mesh")
    assertTrue(offlineIsland.showBleStatus)
  }

  @Test
  fun newestValidLinkPicksLatestAndIgnoresInvalidFingerprints() {
    val newest = link(updatedAtMillis = 2_000L)
    val older = link(fingerprint = fingerprintB, updatedAtMillis = 500L)
    val invalid = link(fingerprint = "zz", updatedAtMillis = 9_000L)
    val picked = PopopxMeshBoundChatPolicy.newestValidLink(7L, listOf(older, invalid, newest))
    assertNotNull(picked)
    assertEquals(newest, picked)
    assertFalse(PopopxMeshBoundChatPolicy.isMeshBound(true, 7L, listOf(invalid)))
    assertTrue(PopopxMeshBoundChatPolicy.isMeshBound(true, 7L, listOf(older, newest)))
  }

  @Test
  fun groupChatIsNeverTreatedAsMeshBoundDirectChat() {
    val state =
      PopopxMeshBoundChatPolicy.stateFor(
        chatInfo = ChatInfo.Group.sampleData,
        meshEnabled = true,
        links = listOf(link()),
        route = PopopxChatTransport.MESH_NEARBY,
      )
    assertFalse(state.meshBound)
    assertFalse(state.preferMeshTransport)
    assertFalse(state.showBleStatus)
  }

  @Test
  fun meshLinkSmpIdentityPrefersAParsableHeaderAndFallsBackToPlanLink() {
    val planLink =
      "https://relay.example.invalid/contact#/?v=2-7&smp=smp%3A%2F%2Fid%40relay.example.invalid%2Fq"
    val shortLink = "https://relay.example.invalid/a#${"A".repeat(43)}"
    assertEquals(planLink, PopopxMeshBoundChatPolicy.meshLinkSmpIdentity(null, planLink))
    assertEquals(planLink, PopopxMeshBoundChatPolicy.meshLinkSmpIdentity("", planLink))
    assertEquals(shortLink, PopopxMeshBoundChatPolicy.meshLinkSmpIdentity(" $shortLink ", planLink))
    assertEquals(
      planLink,
      PopopxMeshBoundChatPolicy.meshLinkSmpIdentity("smp://live", planLink),
      "a raw smp URI cannot build a bridge header, so the parsable plan link wins",
    )
    assertEquals(
      planLink,
      PopopxMeshBoundChatPolicy.meshLinkSmpIdentity("https://popopx.chat/i/v1/opaque", planLink),
      "an unparseable live link cannot build a bridge header, so the plan link wins",
    )
    assertNull(PopopxMeshBoundChatPolicy.meshLinkSmpIdentity(null, "  "))
    assertEquals("raw", PopopxMeshBoundChatPolicy.meshLinkSmpIdentity(" raw ", null))
  }

  @Test
  fun meshLinkSmpIdentityPrefersPlanShortLinkOverFullLink() {
    val fullLink =
      "https://relay.example.invalid/contact#/?v=2-7&smp=smp%3A%2F%2Fid%40relay.example.invalid%2Fq"
    val shortLink = "https://relay.example.invalid/c#${"A".repeat(43)}"
    assertEquals(
      shortLink,
      PopopxMeshBoundChatPolicy.meshLinkSmpIdentity(null, fullLink, shortLink),
      "a blank contactLink must bind the plan short link so the bridge can resolve short-link data",
    )
    assertEquals(
      shortLink,
      PopopxMeshBoundChatPolicy.meshLinkSmpIdentity("smp://live", fullLink, shortLink),
      "an unparsable live link cannot beat the parsable short plan link",
    )
    assertEquals(
      shortLink,
      PopopxMeshBoundChatPolicy.meshLinkSmpIdentity(fullLink, fullLink, shortLink),
      "a full live contact link cannot open anonymous short-link data",
    )
    assertEquals(fullLink, PopopxMeshBoundChatPolicy.meshLinkSmpIdentity(null, fullLink, null))
    assertEquals(fullLink, PopopxMeshBoundChatPolicy.meshLinkSmpIdentity(null, fullLink, "not-a-link"))
  }
}
