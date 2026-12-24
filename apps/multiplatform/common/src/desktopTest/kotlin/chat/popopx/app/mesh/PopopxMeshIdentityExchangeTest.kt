package chat.popopx.app.mesh

import chat.popopx.common.mesh.PopopxMeshContactLinkStore
import chat.popopx.common.mesh.PopopxMeshControlFrame
import chat.popopx.common.mesh.PopopxMeshIdentity
import chat.popopx.common.mesh.PopopxMeshIdentityExchange
import chat.popopx.common.mesh.PopopxMeshMessageType
import chat.popopx.common.mesh.PopopxMeshRelayContactsStore
import chat.popopx.common.mesh.PopopxMeshSecretStore
import chat.popopx.common.signal.PopopxSilentChatMask
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxMeshIdentityExchangeTest {
  @Test
  fun meshIdentityFrameParsesCanonicalLowercaseAndRejectsMalformedKeys() {
    val identity = PopopxMeshIdentity.generate()
    val key = identity.meshPublicKeyHex
    val frame = PopopxMeshControlFrame.MeshIdentity(key.uppercase())
    assertEquals("PPXID1:$key", frame.text)
    assertEquals(key, frame.meshPublicKey)
    assertEquals(PopopxMeshMessageType.MESH_IDENTITY, frame.messageType)
    assertEquals(frame.text, frame.payload.decodeToString())

    val parsed = assertNotNull(
      PopopxMeshControlFrame.of("PPXID1:${key.uppercase()}") as? PopopxMeshControlFrame.MeshIdentity
    )
    assertEquals("PPXID1:$key", parsed.text)
    assertEquals(PopopxMeshMessageType.MESH_IDENTITY, parsed.messageType)
    assertEquals(parsed, PopopxMeshIdentityExchange.parseIdentity(" \n PPXID1:$key \t"))

    for (bad in listOf(
      "PPXID1:",
      "PPXID1:abc",
      "PPXID1:${key.dropLast(2)}",
      "PPXID1:${key}00",
      "PPXID1:${"zz".repeat(32)}",
      "PPXID2:$key",
      "prefix PPXID1:$key",
    )) {
      assertNull(PopopxMeshIdentityExchange.parseIdentity(bad), "must reject $bad")
    }
  }

  @Test
  fun localPublicKeyReadsStoredIdentityWithoutGeneratingOne() {
    val identity = PopopxMeshIdentity.generate()
    val secrets = FakeMeshSecrets()
    secrets.items[
      "${PopopxMeshSecretStore.IDENTITY_SERVICE}/${PopopxMeshSecretStore.IDENTITY_ACCOUNT}"
    ] = identity.privateSeed
    assertEquals(
      identity.meshPublicKeyHex,
      PopopxMeshIdentityExchange.localPublicKeyHex(secrets, mountedEngine = null),
    )
    assertNull(PopopxMeshIdentityExchange.localPublicKeyHex(FakeMeshSecrets(), mountedEngine = null))
  }

  @Test
  fun announceSendsCanonicalKeyOnlyPayloadAndDeletesInternalItems() = runBlocking<Unit> {
    val identity = PopopxMeshIdentity.generate()
    val sent = mutableListOf<Pair<Long, String>>()
    val deleted = mutableListOf<Pair<Long, List<Long>>>()
    val sentOk = PopopxMeshIdentityExchange.announceNow(
      contactId = 4242L,
      keyHex = identity.meshPublicKeyHex.uppercase(),
      reason = "test",
      nowMillis = 1_000L,
      sendText = { contactId, text ->
        sent += contactId to text
        listOf(71L, 72L)
      },
      deleteItems = { contactId, itemIds ->
        deleted += contactId to itemIds
        true
      },
    )
    assertTrue(sentOk)
    assertEquals(4242L to "PPXID1:${identity.meshPublicKeyHex}", sent.single())
    assertEquals(4242L to listOf(71L, 72L), deleted.single())

    sent.clear()
    deleted.clear()
    var deleteCalled = false
    val emptySend = PopopxMeshIdentityExchange.announceNow(
      contactId = 4243L,
      keyHex = identity.meshPublicKeyHex,
      sendText = { _, _ ->
        sent += 4243L to "sent"
        emptyList()
      },
      deleteItems = { _, _ ->
        deleteCalled = true
        true
      },
    )
    assertFalse(emptySend)
    assertTrue(sent.isNotEmpty())
    assertFalse(deleteCalled)
    assertFalse(
      PopopxMeshIdentityExchange.announceNow(
        contactId = 4244L,
        keyHex = "not-a-key",
        sendText = { _, _ -> error("invalid key must not be sent") },
        deleteItems = { _, _ -> true },
      )
    )
    assertFalse(
      PopopxMeshIdentityExchange.announceNow(
        contactId = 0L,
        keyHex = identity.meshPublicKeyHex,
        sendText = { _, _ -> error("invalid contact must not be sent") },
        deleteItems = { _, _ -> true },
      )
    )
  }

  @Test
  fun adoptFromSmpValidatesFingerprintPersistsAndRebindsPreferredOrNewestContact() {
    val peer = PopopxMeshIdentity.generate()
    val key = peer.meshPublicKeyHex
    val fp = peer.meshFingerprintHex
    val secrets = FakeMeshSecrets()
    val store = PopopxMeshContactLinkStore(secrets)
    assertNotNull(store.bind(51L, fp, "smp://peer-old@relay.example/q", nowMillis = 100L))
    assertNotNull(store.bind(52L, fp, "smp://peer-new@relay.example/q", nowMillis = 200L))

    val callbacks = mutableListOf<Long>()
    val preferred = assertNotNull(
      PopopxMeshIdentityExchange.adoptFromSmp(
        contactId = 51L,
        rawText = " \nPPXID1:${key.uppercase()}\t",
        store = store,
        nowMillis = 300L,
        isLiveContact = { true },
        onAdopted = { callbacks += it },
      )
    )
    assertEquals(51L, preferred.contactId)
    assertEquals(key, preferred.meshPublicKeyHex)
    assertEquals(300L, preferred.updatedAtMillis)
    assertEquals(listOf(51L), callbacks)

    val reloaded = PopopxMeshContactLinkStore(secrets)
    assertEquals(listOf(key, key), reloaded.forFingerprint(fp).map { it.meshPublicKeyHex })
    assertEquals(200L, reloaded.forContact(52L).single().updatedAtMillis)

    assertNotNull(
      reloaded.bind(52L, fp, "smp://peer-new@relay.example/q", nowMillis = 350L)
    )
    val rebound = assertNotNull(
      PopopxMeshIdentityExchange.adoptFromSmp(
        contactId = 99L,
        rawText = "PPXID1:$key",
        store = reloaded,
        nowMillis = 400L,
        isLiveContact = { it == 51L || it == 52L },
        onAdopted = { callbacks += it },
      )
    )
    assertEquals(52L, rebound.contactId)
    assertEquals(400L, rebound.updatedAtMillis)
    assertEquals(listOf(51L, 52L), callbacks)
  }

  @Test
  fun adoptFromSmpForksLiveSenderPastStaleDeletedContactBinding() {
    val peer = PopopxMeshIdentity.generate()
    val secrets = FakeMeshSecrets()
    val store = PopopxMeshContactLinkStore(secrets)
    assertNotNull(store.bind(51L, peer.meshFingerprintHex, "smp://deleted@relay.example/q", nowMillis = 100L))
    val callbacks = mutableListOf<Long>()

    val adopted = assertNotNull(
      PopopxMeshIdentityExchange.adoptFromSmp(
        contactId = 52L,
        rawText = "PPXID1:${peer.meshPublicKeyHex}",
        store = store,
        nowMillis = 500L,
        isLiveContact = { it == 52L },
        onAdopted = { callbacks += it },
      )
    )
    assertEquals(52L, adopted.contactId)
    assertEquals(peer.meshFingerprintHex, adopted.meshFingerprint)
    assertEquals(peer.meshPublicKeyHex, adopted.meshPublicKeyHex)
    assertEquals(500L, adopted.updatedAtMillis)
    assertEquals(listOf(52L), callbacks)
    assertEquals(1, store.forFingerprint(peer.meshFingerprintHex).count { it.contactId == 52L })

    val reloaded = PopopxMeshContactLinkStore(secrets)
    val persisted = reloaded.forContact(52L).single()
    assertEquals(peer.meshFingerprintHex, persisted.meshFingerprint)
    assertEquals(peer.meshPublicKeyHex, persisted.meshPublicKeyHex)
    assertEquals(1, reloaded.forFingerprint(peer.meshFingerprintHex).count { it.contactId == 52L })
  }

  @Test
  fun adoptFromSmpForksLiveSenderPastOtherLiveContactSharingFingerprint() {
    val peer = PopopxMeshIdentity.generate()
    val secrets = FakeMeshSecrets()
    val store = PopopxMeshContactLinkStore(secrets)
    assertNotNull(store.bind(4L, peer.meshFingerprintHex, "smp://old@relay.example/q", nowMillis = 100L))
    val callbacks = mutableListOf<Long>()

    val adopted = assertNotNull(
      PopopxMeshIdentityExchange.adoptFromSmp(
        contactId = 11L,
        rawText = "PPXID1:${peer.meshPublicKeyHex}",
        store = store,
        nowMillis = 500L,
        isLiveContact = { it == 4L || it == 11L },
        onAdopted = { callbacks += it },
      )
    )
    assertEquals(11L, adopted.contactId)
    assertEquals(peer.meshFingerprintHex, adopted.meshFingerprint)
    assertEquals(peer.meshPublicKeyHex, adopted.meshPublicKeyHex)
    assertEquals(500L, adopted.updatedAtMillis)
    assertEquals(listOf(11L), callbacks)
    assertEquals(100L, store.forContact(4L).single().updatedAtMillis)
    assertEquals(2, store.forFingerprint(peer.meshFingerprintHex).size)

    val again = assertNotNull(
      PopopxMeshIdentityExchange.adoptFromSmp(
        contactId = 11L,
        rawText = "PPXID1:${peer.meshPublicKeyHex}",
        store = store,
        nowMillis = 600L,
        isLiveContact = { it == 4L || it == 11L },
        onAdopted = { callbacks += it },
      )
    )
    assertEquals(11L, again.contactId)
    assertEquals(600L, again.updatedAtMillis)
    assertEquals(100L, store.forContact(4L).single().updatedAtMillis)
    assertEquals(listOf(11L, 11L), callbacks)
  }

  @Test
  fun staleStoreSnapshotDoesNotClobberRowsBoundByAnotherInstance() {
    val peer = PopopxMeshIdentity.generate()
    val secrets = FakeMeshSecrets()
    val engineStore = PopopxMeshContactLinkStore(secrets)
    assertNotNull(engineStore.bind(4L, peer.meshFingerprintHex, "smp://old@relay.example/q", nowMillis = 100L))
    assertEquals(1, engineStore.all().size)

    val exchangeStore = PopopxMeshContactLinkStore(secrets)
    assertNotNull(
      exchangeStore.bind(
        11L,
        peer.meshFingerprintHex,
        "smp://fresh@relay.example/q",
        nowMillis = 500L,
        meshPublicKeyHex = peer.meshPublicKeyHex,
      )
    )

    val adopted = assertNotNull(
      engineStore.adoptPublicKey(
        meshPublicKeyHex = peer.meshPublicKeyHex,
        expectedFingerprint = peer.meshFingerprintHex,
        nowMillis = 900L,
      )
    )
    assertEquals(11L, adopted.contactId)
    assertEquals(900L, adopted.updatedAtMillis)
    val reloaded = PopopxMeshContactLinkStore(secrets)
    assertEquals(2, reloaded.forFingerprint(peer.meshFingerprintHex).size)
    assertEquals(900L, reloaded.forContact(11L).single().updatedAtMillis)
    assertEquals(100L, reloaded.forContact(4L).single().updatedAtMillis)
  }

  @Test
  fun adoptFromSmpRejectsLiveSenderPinnedToDifferentFingerprintEvenWithStaleRow() {
    val peer = PopopxMeshIdentity.generate()
    val other = PopopxMeshIdentity.generate()
    val secrets = FakeMeshSecrets()
    val store = PopopxMeshContactLinkStore(secrets)
    assertNotNull(store.bind(51L, peer.meshFingerprintHex, "smp://deleted@relay.example/q", nowMillis = 100L))
    assertNotNull(store.bind(52L, other.meshFingerprintHex, "smp://live@relay.example/q", nowMillis = 200L))
    val callbacks = mutableListOf<Long>()

    assertNull(
      PopopxMeshIdentityExchange.adoptFromSmp(
        contactId = 52L,
        rawText = "PPXID1:${peer.meshPublicKeyHex}",
        store = store,
        nowMillis = 500L,
        isLiveContact = { it == 52L },
        onAdopted = { callbacks += it },
      )
    )
    assertTrue(callbacks.isEmpty())
    assertEquals(listOf(other.meshFingerprintHex), store.forContact(52L).map { it.meshFingerprint })
    assertNull(store.forContact(52L).single().meshPublicKeyHex)
  }

  @Test
  fun adoptFromSmpBindsUnboundPeerToAuthenticatedSmpSenderAndKeepsPinnedFingerprintClosed() {
    val peer = PopopxMeshIdentity.generate()
    val other = PopopxMeshIdentity.generate()
    val secrets = FakeMeshSecrets()
    val store = PopopxMeshContactLinkStore(secrets)
    val callbacks = mutableListOf<Long>()

    val bound = assertNotNull(
      PopopxMeshIdentityExchange.adoptFromSmp(
        contactId = 77L,
        rawText = "PPXID1:${peer.meshPublicKeyHex}",
        store = store,
        nowMillis = 500L,
        onAdopted = { callbacks += it },
      )
    )
    assertEquals(77L, bound.contactId)
    assertEquals(peer.meshFingerprintHex, bound.meshFingerprint)
    assertEquals(peer.meshPublicKeyHex, bound.meshPublicKeyHex)
    assertEquals(listOf(77L), callbacks)

    val reloaded = PopopxMeshContactLinkStore(secrets)
    val persisted = reloaded.forContact(77L).single()
    assertEquals(peer.meshFingerprintHex, persisted.meshFingerprint)
    assertEquals(peer.meshPublicKeyHex, persisted.meshPublicKeyHex)

    assertNull(
      PopopxMeshIdentityExchange.adoptFromSmp(
        contactId = 77L,
        rawText = "PPXID1:${other.meshPublicKeyHex}",
        store = reloaded,
        nowMillis = 600L,
        onAdopted = { callbacks += it },
      )
    )
    assertEquals(listOf(77L), callbacks)
    assertEquals(
      listOf(peer.meshFingerprintHex),
      reloaded.forContact(77L).map { it.meshFingerprint },
    )
    assertEquals(peer.meshPublicKeyHex, reloaded.forContact(77L).single().meshPublicKeyHex)
  }

  @Test
  fun adoptFromSmpRejectsUnknownFingerprintMalformedPayloadAndInvalidContact() {
    val peer = PopopxMeshIdentity.generate()
    val other = PopopxMeshIdentity.generate()
    val store = PopopxMeshContactLinkStore(FakeMeshSecrets())
    assertNotNull(store.bind(61L, peer.meshFingerprintHex, "smp://peer@relay.example/q", nowMillis = 10L))
    val callbacks = mutableListOf<Long>()

    assertNull(
      PopopxMeshIdentityExchange.adoptFromSmp(
        contactId = 61L,
        rawText = "PPXID1:${other.meshPublicKeyHex}",
        store = store,
        onAdopted = { callbacks += it },
      )
    )
    for (bad in listOf(
      "PPXID1:",
      "PPXID1:abc",
      "PPXID1:${peer.meshPublicKeyHex}00",
      "PPXID2:${peer.meshPublicKeyHex}",
      "not an identity",
    )) {
      assertNull(
        PopopxMeshIdentityExchange.adoptFromSmp(
          contactId = 61L,
          rawText = bad,
          store = store,
          onAdopted = { callbacks += it },
        ),
        "must reject $bad",
      )
    }
    assertNull(
      PopopxMeshIdentityExchange.adoptFromSmp(
        contactId = 0L,
        rawText = "PPXID1:${peer.meshPublicKeyHex}",
        store = store,
        onAdopted = { callbacks += it },
      )
    )
    assertTrue(callbacks.isEmpty())
    assertNull(store.forContact(61L).single().meshPublicKeyHex)
  }

  @Test
  fun adoptFromSmpSkipsHiddenAndRelayContactsWithoutBinding() {
    val peer = PopopxMeshIdentity.generate()
    val store = PopopxMeshContactLinkStore(FakeMeshSecrets())
    val callbacks = mutableListOf<Long>()
    val hiddenId = 987_654_311L
    val relayId = 987_654_312L
    val normalId = 987_654_313L
    val relayStore = PopopxMeshRelayContactsStore.shared
    PopopxSilentChatMask.clear()
    relayStore.remove(relayId)
    try {
      PopopxSilentChatMask.maskContact(hiddenId)
      assertNull(
        PopopxMeshIdentityExchange.adoptFromSmp(
          contactId = hiddenId,
          rawText = "PPXID1:${peer.meshPublicKeyHex}",
          store = store,
          onAdopted = { callbacks += it },
        )
      )
      assertTrue(relayStore.mark(relayId))
      assertFalse(PopopxSilentChatMask.hidesContact(relayId))
      assertNull(
        PopopxMeshIdentityExchange.adoptFromSmp(
          contactId = relayId,
          rawText = "PPXID1:${peer.meshPublicKeyHex}",
          store = store,
          onAdopted = { callbacks += it },
        )
      )
      assertTrue(callbacks.isEmpty())
      assertTrue(store.forContact(hiddenId).isEmpty())
      assertTrue(store.forContact(relayId).isEmpty())
      val bound = assertNotNull(
        PopopxMeshIdentityExchange.adoptFromSmp(
          contactId = normalId,
          rawText = "PPXID1:${peer.meshPublicKeyHex}",
          store = store,
          onAdopted = { callbacks += it },
        )
      )
      assertEquals(normalId, bound.contactId)
      assertEquals(listOf(normalId), callbacks)
    } finally {
      relayStore.remove(relayId)
      PopopxSilentChatMask.clear()
    }
  }
}
