package chat.popopx.app.mesh

import chat.popopx.common.mesh.PopopxMeshBindingStore
import chat.popopx.common.mesh.PopopxMeshContactBinding
import chat.popopx.common.mesh.PopopxMeshEngine
import chat.popopx.common.mesh.PopopxMeshEvent
import chat.popopx.common.mesh.PopopxMeshEventHub
import chat.popopx.common.mesh.PopopxMeshGroupCoordinator
import chat.popopx.common.mesh.PopopxMeshGroupEvent
import chat.popopx.common.mesh.PopopxMeshGroupEventHub
import chat.popopx.common.mesh.PopopxMeshGroupProtocol
import chat.popopx.common.mesh.PopopxMeshGroupStatePayload
import chat.popopx.common.mesh.PopopxMeshIdentity
import chat.popopx.common.mesh.PopopxMeshPairingCoordinator
import chat.popopx.common.mesh.PopopxMeshPairingEvent
import chat.popopx.common.mesh.PopopxMeshPairingEventHub
import chat.popopx.common.mesh.PopopxMeshPairingPolicy
import chat.popopx.common.mesh.PopopxMeshPairingPolicyStore
import chat.popopx.common.mesh.PopopxMeshSecretStore
import chat.popopx.common.mesh.meshHex
import com.popopxchat.popopx.withTempDir
import com.russhwolf.settings.PropertiesSettings
import java.io.File
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Offline encrypted groups, the persisted pairing policy / binding table, and the pending-forward
 * management surfaces. These are the data-plane halves of the Cabin UI ports; each case drives the
 * coordinator or engine directly and asserts both the protocol outcome and the durable side effect.
 */
class PopopxMeshOfflineParityTest {

  private class GroupHarness(
    val meshKeyHex: String,
    val secrets: FakeMeshSecrets,
    val hub: PopopxMeshGroupEventHub,
    val sent: MutableList<Triple<ByteArray, String, String>>,
  ) {
    lateinit var coordinator: PopopxMeshGroupCoordinator
  }

  private fun groupHarness(
    root: File,
    identity: PopopxMeshIdentity,
    secrets: FakeMeshSecrets,
    nickname: String,
    now: () -> Long = { 1_700_000_000_000L },
  ): GroupHarness {
    val hub = PopopxMeshGroupEventHub()
    val sent = mutableListOf<Triple<ByteArray, String, String>>()
    val harness = GroupHarness(identity.meshPublicKeyHex, secrets, hub, sent)
    harness.coordinator = PopopxMeshGroupCoordinator(
      secrets = secrets,
      directory = File(root, "groups"),
      hub = hub,
      nowMillis = now,
      localMeshPublicKeyHex = { identity.meshPublicKeyHex },
      localNickname = { nickname },
      sendState = { payload, target, id -> sent += Triple(payload, target, id) },
    )
    return harness
  }

  @Test
  fun groupCreateInviteMessageCredentialRemovalAndPersistence() = withTempDir { tmp ->
    val root = tmp.toFile()
    val alice = PopopxMeshIdentity.generate()
    val bob = PopopxMeshIdentity.generate()
    val carol = PopopxMeshIdentity.generate()
    val secretsA = FakeMeshSecrets()
    val secretsB = FakeMeshSecrets()
    val secretsC = FakeMeshSecrets()
    val a = groupHarness(root, alice, secretsA, "Alice")
    val b = groupHarness(root, bob, secretsB, "Bob")
    val c = groupHarness(root, carol, secretsC, "Carol")
    val bEvents = b.hub.subscribe()
    val cEvents = c.hub.subscribe()

    a.coordinator.recordPeer(bob.meshPublicKeyHex, b.coordinator.localSigningPublicKeyHex, "Bob")
    b.coordinator.recordPeer(alice.meshPublicKeyHex, a.coordinator.localSigningPublicKeyHex, "Alice")

    val created = a.coordinator.createGroup("  Squad  ")
    assertEquals("Squad", created.name)
    assertEquals(1L, created.epoch)
    assertEquals(1, created.memberCount)
    assertTrue(created.isCreator(alice.meshPublicKeyHex))
    assertTrue(PopopxMeshGroupStatePayload.decode(created.signedState!!)!!.verify())

    // Invitation rotates the key (epoch 2), adds Bob's announced signing key, and sends the signed state.
    val invited = runBlocking { a.coordinator.invite(created.idHex, bob.meshPublicKeyHex) }
    assertEquals(2L, invited.epoch)
    assertEquals(2, invited.memberCount)
    assertEquals(1, a.sent.size)
    assertEquals(bob.meshPublicKeyHex, a.sent.single().second)
    assertTrue(a.coordinator.invitablePeers(created.idHex).isEmpty(), "a member is no longer an invite candidate")

    // A state signed by the wrong sender or tampered with is refused.
    val sentState = a.sent.single().first
    assertEquals(false, b.coordinator.applyState(sentState, carol.meshPublicKeyHex))
    val flipped = sentState.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
    assertEquals(false, b.coordinator.applyState(flipped, alice.meshPublicKeyHex))
    // Bob accepts the genuine blob from its creator.
    assertEquals(true, b.coordinator.applyState(sentState, alice.meshPublicKeyHex))
    val bGroup = assertNotNull(b.coordinator.group(created.idHex))
    assertEquals(2L, bGroup.epoch)
    assertEquals(setOf(alice.meshPublicKeyHex, bob.meshPublicKeyHex), bGroup.members.map { it.meshPublicKeyHex }.toSet())
    var sawChanged = false
    while (true) {
      val event = bEvents.tryReceive().getOrNull() ?: break
      if (event is PopopxMeshGroupEvent.Changed) sawChanged = true
    }
    assertTrue(sawChanged, "accepting a state publishes Changed")

    // Sealed messages decrypt only under the current epoch/key and are deduplicated.
    val (message, envelope) = a.coordinator.sealMessage("hello group", created.idHex)
    assertEquals("hello group", message.text)
    val received = assertNotNull(b.coordinator.receiveMessage(envelope, hopCount = 2))
    assertEquals("hello group", received.text)
    assertEquals(alice.meshPublicKeyHex, received.senderMeshPublicKeyHex)
    assertEquals("Alice", received.senderNickname)
    assertEquals(2, received.hopCount)
    assertFalse(received.isLocal)
    assertNull(b.coordinator.receiveMessage(envelope, hopCount = 2), "same message id is deduplicated")
    val tampered = envelope.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
    assertNull(b.coordinator.receiveMessage(tampered, hopCount = 1))
    // A reply from Bob signs with Bob's roster signing key and decrypts on Alice.
    val (_, replyEnvelope) = b.coordinator.sealMessage("reply", created.idHex)
    val reply = assertNotNull(a.coordinator.receiveMessage(replyEnvelope, hopCount = 1))
    assertEquals("reply", reply.text)
    assertEquals(bob.meshPublicKeyHex, reply.senderMeshPublicKeyHex)

    // Credentials round-trip; a stranger outside the signed roster is refused.
    val credential = assertNotNull(a.coordinator.credential(created.idHex))
    assertTrue(credential.startsWith(PopopxMeshGroupProtocol.CREDENTIAL_PREFIX))
    assertTrue(b.coordinator.importCredential(credential))
    assertFalse(c.coordinator.importCredential(credential))
    assertTrue(cEvents.tryReceive().getOrNull() is PopopxMeshGroupEvent.StateRefused)

    // Persistence: a fresh coordinator over the same secrets and directory sees the group and its key.
    val reopened = groupHarness(root, alice, secretsA, "Alice")
    val persisted = assertNotNull(reopened.coordinator.group(created.idHex))
    assertEquals(2, persisted.memberCount)
    assertNotNull(reopened.coordinator.keyFor(created.idHex))
    val (persistedMessage, persistedEnvelope) = reopened.coordinator.sealMessage("after reopen", created.idHex)
    assertNotNull(b.coordinator.receiveMessage(persistedEnvelope, hopCount = 1))
    assertEquals("after reopen", persistedMessage.text)

    // Removing Bob rotates to epoch 3, tells both old roster members, and Bob drops group + key.
    val remaining = runBlocking { a.coordinator.removeMember(created.idHex, bob.meshPublicKeyHex) }
    assertEquals(3L, remaining.epoch)
    assertEquals(1, remaining.memberCount)
    assertEquals(2, a.sent.count { it.second == bob.meshPublicKeyHex }, "invite and removal both went to Bob")
    val removalState = a.sent.last().first
    assertEquals(true, b.coordinator.applyState(removalState, alice.meshPublicKeyHex))
    assertNull(b.coordinator.group(created.idHex))
    assertNull(b.coordinator.keyFor(created.idHex))
    var sawRemoved = false
    while (true) {
      val event = bEvents.tryReceive().getOrNull() ?: break
      if (event is PopopxMeshGroupEvent.Removed) sawRemoved = true
    }
    assertTrue(sawRemoved, "removal publishes Removed")
    // An old-epoch envelope can no longer be read by Bob, whose key is gone.
    assertNull(b.coordinator.receiveMessage(persistedEnvelope, hopCount = 1))
    // Removing yourself is refused.
    assertFailsWith<IllegalArgumentException> { runBlocking { a.coordinator.removeMember(created.idHex, alice.meshPublicKeyHex) } }

    // destroyAll erases the signing service and group file and mints a fresh signing identity.
    val oldSigning = a.coordinator.localSigningPublicKeyHex
    a.coordinator.destroyAll()
    assertEquals(emptyList(), a.coordinator.groups())
    assertTrue(secretsA.items.keys.none { it.contains("/groupKey-") }, "group epoch keys are erased")
    assertEquals(
      listOf("${PopopxMeshGroupProtocol.SIGNING_SERVICE}/${PopopxMeshGroupProtocol.SIGNING_ACCOUNT}"),
      secretsA.items.keys.filter { it.startsWith(PopopxMeshGroupProtocol.SIGNING_SERVICE) },
      "only the freshly minted signing key remains in the signing service",
    )
    assertFalse(File(root, "groups/groups.json").exists())
    assertNotEquals(oldSigning, a.coordinator.localSigningPublicKeyHex)
  }

  @Test
  fun groupProtocolEnforcesCapsAndTlvRoundTrip() {
    assertEquals(40, PopopxMeshGroupProtocol.trimName("a".repeat(40)).length)
    assertFailsWith<IllegalArgumentException> { PopopxMeshGroupProtocol.trimName("   ") }
    assertFailsWith<IllegalArgumentException> { PopopxMeshGroupProtocol.trimName("a".repeat(41)) }
    assertEquals(64, PopopxMeshGroupProtocol.trimNickname("n".repeat(64)).length)
    assertFailsWith<IllegalArgumentException> { PopopxMeshGroupProtocol.trimNickname("n".repeat(65)) }
    assertEquals(2, PopopxMeshGroupProtocol.codePoints("你好"))
    val tlv = PopopxMeshGroupProtocol.encodeTlv(listOf(1 to byteArrayOf(1, 2), 2 to ByteArray(300) { 7 }))
    val decoded = assertNotNull(PopopxMeshGroupProtocol.decodeTlv(tlv))
    assertEquals(listOf(1, 2), decoded.map { it.first })
    assertTrue(decoded[1].second.contentEquals(ByteArray(300) { 7 }))
    assertNull(PopopxMeshGroupProtocol.decodeTlv(byteArrayOf(1, 0, 5, 9)))
    assertEquals(0x01020304L, PopopxMeshGroupProtocol.readU32(PopopxMeshGroupProtocol.u32(0x01020304L)))
    assertEquals(1_700_000_000_123L, PopopxMeshGroupProtocol.readU64(PopopxMeshGroupProtocol.u64(1_700_000_000_123L)))
  }

  private class PairingHarness(
    var now: Long = 1_700_000_000_000L,
    val secrets: FakeMeshSecrets = FakeMeshSecrets(),
    val defaults: PropertiesSettings = PropertiesSettings(Properties()),
    val identity: PopopxMeshIdentity = PopopxMeshIdentity.generate(),
  ) {
    val hub = PopopxMeshPairingEventHub()
    val policyStore = PopopxMeshPairingPolicyStore(defaults)
    val bindings = PopopxMeshBindingStore(secrets)
    val coordinator = PopopxMeshPairingCoordinator(
      bindings = bindings,
      policyStore = policyStore,
      hub = hub,
      nowMillis = { now },
      localMeshPublicKeyHex = { identity.meshPublicKeyHex },
    )
  }

  @Test
  fun pairingPolicyPersistsAndDefaultsToManualConfirmation() {
    val properties = Properties()
    val store = PopopxMeshPairingPolicyStore(PropertiesSettings(properties))
    assertEquals(PopopxMeshPairingPolicy.MANUAL_CONFIRM, store.load())
    properties.setProperty(PopopxMeshSecretStore.PAIRING_POLICY_KEY, "bogus")
    assertEquals(PopopxMeshPairingPolicy.MANUAL_CONFIRM, store.load())
    assertTrue(store.save(PopopxMeshPairingPolicy.AUTO_SILENT))
    assertEquals("autoSilent", properties.getProperty(PopopxMeshSecretStore.PAIRING_POLICY_KEY))
    assertEquals(PopopxMeshPairingPolicy.AUTO_SILENT, PopopxMeshPairingPolicyStore(PropertiesSettings(properties)).load())
    assertEquals(PopopxMeshPairingPolicy.MANUAL_CONFIRM, PopopxMeshPairingPolicy.from(null))
    assertEquals(PopopxMeshPairingPolicy.AUTO_SILENT, PopopxMeshPairingPolicy.from("autoSilent"))
  }

  @Test
  fun manualPolicyQueuesPendingApprovalAndApprovePersistsARenameableBinding() {
    val h = PairingHarness()
    val events = h.hub.subscribe()
    val peer = PopopxMeshIdentity.generate().meshPublicKeyHex
    assertEquals(PopopxMeshPairingPolicy.MANUAL_CONFIRM, h.coordinator.policy)
    assertEquals(
      PopopxMeshPairingCoordinator.HandshakeAdmission.PendingConfirmation,
      h.coordinator.onHandshakeCompleted(peer, "Peer"),
    )
    assertEquals(1, h.coordinator.pendingRequests().size)
    assertEquals("handshake", h.coordinator.pendingRequests().single().source)
    assertEquals("Peer", h.coordinator.pendingRequests().single().nickname)
    assertNull(h.bindings.get(peer))
    assertTrue(events.tryReceive().getOrNull() is PopopxMeshPairingEvent.PendingChanged)

    // A PairingRequest frame under manual adds a request row but does not auto-ack.
    val requester = PopopxMeshIdentity.generate().meshPublicKeyHex
    assertFalse(h.coordinator.onPairingRequest(requester, "Requester", "popopx://invite/x"))
    assertEquals(2, h.coordinator.pendingRequests().size)
    val requestRow = h.coordinator.pendingRequests().first { it.meshPublicKeyHex == requester }
    assertEquals("request", requestRow.source)
    assertEquals("popopx://invite/x", requestRow.inviteLink)

    val bound = assertNotNull(h.coordinator.approve(peer))
    assertEquals("verified", bound.trustState)
    assertEquals(1, h.coordinator.pendingRequests().size)
    // Binding table survives a new store instance over the same encrypted secret store.
    val reloaded = PopopxMeshBindingStore(h.secrets)
    assertEquals("Peer", reloaded.get(peer)?.nickname)
    assertEquals(peer.take(12), reloaded.get(peer)?.fingerprint)
    // Rename and last-seen updates persist.
    h.now += 5_000
    assertTrue(h.coordinator.rename(peer, "Renamed Peer"))
    assertEquals("Renamed Peer", PopopxMeshBindingStore(h.secrets).get(peer)?.nickname)
    assertFalse(h.coordinator.rename(peer, "   "))
    // Later handshakes with a bound peer are admitted and update last-seen.
    h.now += 5_000
    assertEquals(
      PopopxMeshPairingCoordinator.HandshakeAdmission.Admitted,
      h.coordinator.onHandshakeCompleted(peer, "Renamed Peer"),
    )
    assertEquals(h.now, h.bindings.get(peer)?.lastSeenAtMillis)
    // Unbind removes the durable row.
    assertTrue(h.coordinator.unbind(peer))
    assertNull(PopopxMeshBindingStore(h.secrets).get(peer))
    // PairingAck binds only when addressed to this node.
    val acker = PopopxMeshIdentity.generate().meshPublicKeyHex
    val other = PopopxMeshIdentity.generate().meshPublicKeyHex
    assertFalse(h.coordinator.onPairingAck(acker, other, "wrong target"))
    assertTrue(h.coordinator.onPairingAck(acker, h.identity.meshPublicKeyHex, "Acker"))
    assertEquals("Acker", h.coordinator.bindings.get(acker)?.nickname)
  }

  @Test
  fun autoSilentBindsOnHandshakeAndPairingRequestWhileDeclineEnforcesCooldown() {
    val h = PairingHarness()
    assertTrue(h.coordinator.setPolicy(PopopxMeshPairingPolicy.AUTO_SILENT))
    assertEquals(PopopxMeshPairingPolicy.AUTO_SILENT, h.policyStore.load())
    val peer = PopopxMeshIdentity.generate().meshPublicKeyHex
    assertEquals(
      PopopxMeshPairingCoordinator.HandshakeAdmission.Admitted,
      h.coordinator.onHandshakeCompleted(peer, "Silent"),
    )
    assertEquals("Silent", h.coordinator.bindings.get(peer)?.nickname)
    val requester = PopopxMeshIdentity.generate().meshPublicKeyHex
    assertTrue(h.coordinator.onPairingRequest(requester, "Req", "invite"))
    assertEquals("Req", h.coordinator.bindings.get(requester)?.nickname)
    assertEquals(emptyList(), h.coordinator.pendingRequests())

    // Decline drops a pending request and refuses that key for the 60 s cooldown.
    assertTrue(h.coordinator.setPolicy(PopopxMeshPairingPolicy.MANUAL_CONFIRM))
    val declined = PopopxMeshIdentity.generate().meshPublicKeyHex
    assertFalse(h.coordinator.onPairingRequest(declined, "Bad", "invite"))
    assertTrue(h.coordinator.decline(declined))
    assertTrue(h.coordinator.isDeclined(declined))
    assertEquals(
      PopopxMeshPairingCoordinator.HandshakeAdmission.Denied,
      h.coordinator.onHandshakeCompleted(declined, "Bad"),
    )
    assertFalse(h.coordinator.onPairingRequest(declined, "Bad", "invite"))
    assertTrue(h.coordinator.pendingRequests().isEmpty())
    h.now += PopopxMeshPairingCoordinator.DECLINE_COOLDOWN_MILLIS
    assertFalse(h.coordinator.isDeclined(declined))
    assertEquals(
      PopopxMeshPairingCoordinator.HandshakeAdmission.PendingConfirmation,
      h.coordinator.onHandshakeCompleted(declined, "Pardoned"),
    )
  }

  @Test
  fun corruptBindingSnapshotIsKeptAndRefusesWritesUntilWipe() {
    val secrets = FakeMeshSecrets()
    secrets.set("{not-json".encodeToByteArray(), PopopxMeshSecretStore.IDENTITY_MAP_SERVICE, PopopxMeshSecretStore.IDENTITY_MAP_ACCOUNT)
    val store = PopopxMeshBindingStore(secrets)
    assertTrue(store.isCorrupt())
    assertEquals(emptyList(), store.all())
    val peer = PopopxMeshIdentity.generate().meshPublicKeyHex
    assertNull(store.bind(peer, "N", 1_000L))
    assertTrue(store.isCorrupt(), "a refused write leaves the corrupt snapshot untouched")
    assertTrue(store.removeAll())
    assertFalse(store.isCorrupt())
    assertNotNull(store.bind(peer, "N", 1_000L))
    assertEquals("N", PopopxMeshBindingStore(secrets).get(peer)?.nickname)
  }

  @Test
  fun enginePersistsPolicyAndManagesPendingForwardEntries() = withTempDir { tmp ->
    val store = PopopxMeshPairingPolicyStore(PropertiesSettings(Properties()))
    val groupHub = PopopxMeshGroupEventHub()
    val pairingHub = PopopxMeshPairingEventHub()
    val transport = FakeMeshTransport(linkList = mutableListOf(meshLink("a", writable = false)))
    val engine = PopopxMeshEngine(
      transport = transport,
      hub = PopopxMeshEventHub(),
      secrets = FakeMeshSecrets(),
      nowMillis = { 1_700_000_000_000L },
      relayDelay = { 0.0 },
      groupDirectory = File(tmp.toFile(), "mesh"),
      pairingPolicyStore = store,
      groupHub = groupHub,
      pairingHub = pairingHub,
    )
    try {
      runBlocking {
        engine.start("Tester")
        assertEquals(PopopxMeshPairingPolicy.MANUAL_CONFIRM, engine.pairingPolicy())
        assertTrue(engine.setPairingPolicy(PopopxMeshPairingPolicy.AUTO_SILENT))
        assertEquals(PopopxMeshPairingPolicy.AUTO_SILENT, engine.pairingPolicyValue())
        assertEquals(PopopxMeshPairingPolicy.AUTO_SILENT, store.load())

        val group = engine.createMeshGroup("Offline Team")
        assertEquals(1, engine.meshGroups().size)
        assertTrue(assertNotNull(engine.meshGroupCredential(group.idHex)).startsWith(PopopxMeshGroupProtocol.CREDENTIAL_PREFIX))

        // Two held broadcasts plus a group message fill the queue with typed entries.
        assertFailsWith<chat.popopx.common.mesh.PopopxMeshSendError> { engine.sendBroadcast("one") }
        assertFailsWith<chat.popopx.common.mesh.PopopxMeshSendError> { engine.sendBroadcast("two") }
        engine.sendMeshGroupMessage(group.idHex, "group hello")
        val queued = engine.pendingForwardEntries()
        assertEquals(3, queued.size)
        assertEquals(listOf("broadcast", "broadcast", "group"), queued.map { it.kind })
        assertEquals("one".encodeToByteArray().size, queued[0].payloadBytes)
        assertEquals(group.idHex, queued[2].groupIDHex)
        assertEquals("Offline Team", queued[2].groupName)
        assertEquals(1_700_000_000_000L, queued[0].queuedAtMillis)
        assertEquals(0, queued[0].attempts)
        assertEquals(1, queued[2].payloadBytes.let { if (it > 0) 1 else 0 })

        // Single discard removes only that entry and reports the live depth.
        assertTrue(engine.discardPendingForward(queued[1].messageId))
        assertEquals(listOf("broadcast", "group"), engine.pendingForwardEntries().map { it.kind })
        assertFalse(engine.discardPendingForward("missing-id"))
        // Flush now drains everything once a writable link is available.
        transport.linkList[0] = meshLink("a", writable = true)
        engine.flushPendingForwardsNow()
        assertEquals(2, transport.sent.size)
        assertTrue(engine.pendingForwardEntries().isEmpty())

        // A fresh held entry is removed by discard-all (returns count).
        transport.linkList[0] = meshLink("a", writable = false)
        assertFailsWith<chat.popopx.common.mesh.PopopxMeshSendError> { engine.sendBroadcast("third") }
        assertEquals(1, engine.discardAllPendingForwards())
        assertTrue(engine.pendingForwardEntries().isEmpty())

        // The offline wipe clears groups and bindings but leaves the engine mounted.
        assertTrue(engine.wipeOfflineGroupsAndBindings())
        assertTrue(engine.meshGroups().isEmpty())
        assertTrue(engine.boundOfflineContacts().isEmpty())
      }
    } finally {
      runBlocking { engine.stop() }
      engine.shutdown()
    }
  }
}
