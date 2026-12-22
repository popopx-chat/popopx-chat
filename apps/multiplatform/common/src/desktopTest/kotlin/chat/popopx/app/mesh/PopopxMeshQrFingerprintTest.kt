package chat.popopx.app.mesh

import chat.popopx.common.invite.PopopxInviteMeshAttachment
import chat.popopx.common.invite.PopopxInviteShareForm
import chat.popopx.common.invite.PopopxMeshFingerprint
import chat.popopx.common.invite.PopopxOpaqueInviteCodec
import chat.popopx.common.invite.PopopxReceivedLink
import chat.popopx.common.invite.classifyReceivedLink
import chat.popopx.common.invite.popopxInviteLinkURI
import chat.popopx.common.invite.popopxSharedLink
import chat.popopx.common.mesh.PopopxMeshContactLinkStore
import chat.popopx.common.mesh.PopopxMeshIdentity
import chat.popopx.common.mesh.PopopxMeshSecretStore
import chat.popopx.common.mesh.PopopxMeshWipe
import chat.popopx.common.model.CreatedConnLink
import com.russhwolf.settings.PropertiesSettings
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxMeshQrFingerprintTest {
  private val fp = "ab".repeat(32)
  private val fpUpper = "AB".repeat(32)
  private val fp2 = "cd".repeat(32)

  private val shortLink = "https://popopx.chat/i#A1b2C3d4E5f6G7h8I9j0"
  private val fullLink =
    "https://popopx.chat/invitation#/?v=2&smp=smp%3A%2F%2F8yH7w55jipblnSA3Fk5l2T3BHFXTzZFvbX1CrsiDhBc%40smp7.example.invalid%2FAbCdEfGh0123456789IJKL&x3dh=MDEyMzQ1Njc4OQ%3D%3D"

  @Test
  fun meshFingerprintNormalizesAndOnlyAcceptsA64HexKey() {
    assertEquals(fp, PopopxMeshFingerprint.normalize(fpUpper))
    assertEquals(fp, PopopxMeshFingerprint.normalize("  $fp  "))
    assertNull(PopopxMeshFingerprint.normalize(null))
    assertNull(PopopxMeshFingerprint.normalize(""))
    assertNull(PopopxMeshFingerprint.normalize(fp.dropLast(1)))
    assertNull(PopopxMeshFingerprint.normalize(fp + "a"))
    assertNull(PopopxMeshFingerprint.normalize("zz".repeat(32)))
  }

  @Test
  fun attachExtractAndStripRoundTripWithoutTouchingTheLegacyLink() {
    val noQuery = "popopx:/contact#A1b2C3"
    val withQuery = "https://popopx.chat/invitation#/?v=2&smp=smp%3A%2F%2Fabc%40smp.example%2Fq&x3dh=Zm9v"

    val attachedNoQuery = PopopxMeshFingerprint.attach(noQuery, fpUpper)
    assertEquals("$noQuery?mesh_fp=$fp", attachedNoQuery)
    assertEquals(fp, PopopxMeshFingerprint.extract(attachedNoQuery))
    assertEquals(noQuery to fp, PopopxMeshFingerprint.strip(attachedNoQuery))

    val attachedWithQuery = PopopxMeshFingerprint.attach(withQuery, fp)
    assertEquals("$withQuery&mesh_fp=$fp", attachedWithQuery)
    assertEquals(fp, PopopxMeshFingerprint.extract(attachedWithQuery))
    assertEquals(withQuery to fp, PopopxMeshFingerprint.strip(attachedWithQuery))

    // Attaching again replaces the extension rather than duplicating it.
    val replaced = PopopxMeshFingerprint.attach(attachedWithQuery, fp2)
    assertEquals("$withQuery&mesh_fp=$fp2", replaced)
    assertEquals(fp2, PopopxMeshFingerprint.extract(replaced))

    // Legacy links stay byte-identical when no valid fingerprint is supplied.
    assertEquals(noQuery, PopopxMeshFingerprint.attach(noQuery, null))
    assertEquals(noQuery, PopopxMeshFingerprint.attach(noQuery, "not-a-key"))
    assertEquals(withQuery to null, PopopxMeshFingerprint.strip(withQuery))
  }

  @Test
  fun stripRemovesLeadingMiddleAndTrailingExtensions() {
    assertEquals(
      "https://popopx.chat/i#abc?x=1" to fp,
      PopopxMeshFingerprint.strip("https://popopx.chat/i#abc?mesh_fp=$fp&x=1"),
    )
    assertEquals(
      "https://popopx.chat/i#abc?v=2&x=1" to fp,
      PopopxMeshFingerprint.strip("https://popopx.chat/i#abc?v=2&mesh_fp=$fp&x=1"),
    )
    assertEquals(
      "https://popopx.chat/i#abc?v=2&x=1" to fp,
      PopopxMeshFingerprint.strip("https://popopx.chat/i#abc?v=2&x=1&mesh_fp=$fp"),
    )
    // A malformed extension is stripped so the legacy parser never sees it, but yields no fingerprint.
    val malformed = "https://popopx.chat/i#abc?v=2&mesh_fp=beef"
    assertEquals("https://popopx.chat/i#abc?v=2" to null, PopopxMeshFingerprint.strip(malformed))
  }

  @Test
  fun sealedQrEmbedsMeshFingerprintAndStillOpensToTheLegacyAddress() {
    val saved = PopopxInviteMeshAttachment.local
    try {
      PopopxInviteMeshAttachment.local = { fpUpper }
      val form = PopopxInviteShareForm.make(CreatedConnLink(fullLink, shortLink), short = true)
      val sealed = assertNotNull(form.opaque)
      val opened = assertNotNull(PopopxOpaqueInviteCodec.uriIfOpaqueLink(sealed))
      assertEquals(PopopxMeshFingerprint.attach(shortLink, fp), opened)
      assertEquals(fp, PopopxMeshFingerprint.extract(opened))

      val received = classifyReceivedLink(sealed)
      assertTrue(received is PopopxReceivedLink.Opened)
      assertEquals(shortLink, received.opened)
      assertEquals(fp, received.meshFingerprint)
      assertEquals(shortLink, popopxInviteLinkURI(sealed))

      val shared = popopxSharedLink(fullLink)
      val sharedOpened = assertNotNull(PopopxOpaqueInviteCodec.uriIfOpaqueLink(shared))
      assertEquals(PopopxMeshFingerprint.attach(fullLink, fp), sharedOpened)
      val sharedReceived = classifyReceivedLink(shared)
      assertTrue(sharedReceived is PopopxReceivedLink.Opened)
      assertEquals(fullLink, sharedReceived.opened)
      assertEquals(fp, sharedReceived.meshFingerprint)
    } finally {
      PopopxInviteMeshAttachment.local = saved
    }
  }

  @Test
  fun legacyQrWithoutMeshFingerprintDecodesExactlyAsBefore() {
    val saved = PopopxInviteMeshAttachment.local
    try {
      PopopxInviteMeshAttachment.local = { null }
      val form = PopopxInviteShareForm.make(CreatedConnLink(fullLink, shortLink), short = true)
      val sealed = assertNotNull(form.opaque)
      val opened = assertNotNull(PopopxOpaqueInviteCodec.uriIfOpaqueLink(sealed))
      assertEquals(shortLink, opened)
      assertNull(PopopxMeshFingerprint.extract(opened))

      val received = classifyReceivedLink(sealed)
      assertTrue(received is PopopxReceivedLink.Opened)
      assertEquals(shortLink, received.opened)
      assertNull(received.meshFingerprint)
      assertEquals(shortLink, popopxInviteLinkURI(sealed))
    } finally {
      PopopxInviteMeshAttachment.local = saved
    }
  }

  @Test
  fun contactLinkBindsSmpIdentityAndMeshFingerprintAndPersists() {
    val secrets = FakeMeshSecrets()
    val store = PopopxMeshContactLinkStore(secrets)
    val first = assertNotNull(store.bind(7L, fpUpper, "smp://peer@relay.example/queue", nowMillis = 100L))
    assertEquals(7L, first.contactId)
    assertEquals(fp, first.meshFingerprint)
    assertEquals("smp://peer@relay.example/queue", first.smpIdentity)
    assertEquals(100L, first.createdAtMillis)
    assertEquals(100L, first.updatedAtMillis)

    val updated = assertNotNull(store.bind(7L, fp, "smp://peer@relay.example/queue2", nowMillis = 200L))
    assertEquals(100L, updated.createdAtMillis)
    assertEquals(200L, updated.updatedAtMillis)
    assertEquals("smp://peer@relay.example/queue2", updated.smpIdentity)
    assertEquals(1, store.all().size)

    assertNotNull(store.bind(7L, fp2, "smp://other@relay.example/q", nowMillis = 300L))
    assertEquals(listOf(fp2, fp), store.forContact(7L).map { it.meshFingerprint })
    assertEquals(listOf(fp), store.forFingerprint(fpUpper).map { it.meshFingerprint })

    // A brand-new store over the same secret storage reads the binding back.
    val reloaded = PopopxMeshContactLinkStore(secrets)
    assertFalse(reloaded.isCorrupt())
    assertEquals(listOf(fp2, fp), reloaded.forContact(7L).map { it.meshFingerprint })

    // Invalid inputs are refused rather than persisted.
    assertNull(store.bind(0L, fp, "smp://x", nowMillis = 400L))
    assertNull(store.bind(7L, "bad", "smp://x", nowMillis = 400L))
    assertNull(
      store.bind(
        7L,
        fp2,
        "x".repeat(PopopxMeshContactLinkStore.MAX_SMP_IDENTITY_LENGTH + 1),
        nowMillis = 400L,
      ),
    )
    assertEquals(2, store.all().size)

    assertTrue(store.removeContact(7L))
    assertEquals(emptyList(), store.all())
    assertEquals(emptyList(), PopopxMeshContactLinkStore(secrets).all())
  }

  @Test
  fun adoptPublicKeyPersistsValidatedKeyAndFailsClosed() {
    val identity = PopopxMeshIdentity.generate()
    val other = PopopxMeshIdentity.generate()
    val key = identity.meshPublicKeyHex
    val keyFp = identity.meshFingerprintHex
    val secrets = FakeMeshSecrets()
    val store = PopopxMeshContactLinkStore(secrets)
    assertNotNull(store.bind(71L, keyFp, "smp://peer-a@relay.example/q", nowMillis = 100L))
    assertNotNull(store.bind(72L, keyFp, "smp://peer-b@relay.example/q", nowMillis = 200L))

    assertNull(store.adoptPublicKey(key, expectedFingerprint = fp, nowMillis = 300L))
    assertNull(store.adoptPublicKey(key, expectedFingerprint = keyFp, authenticatedPublicKeyHex = other.meshPublicKeyHex))
    assertNull(store.adoptPublicKey(key, expectedFingerprint = "bad"))
    assertNull(store.adoptPublicKey("not-a-key", expectedFingerprint = keyFp))
    assertNull(store.adoptPublicKey(key.dropLast(2), expectedFingerprint = keyFp))
    assertNull(store.adoptPublicKey("$key" + "00", expectedFingerprint = keyFp))
    assertNull(store.adoptPublicKey(other.meshPublicKeyHex))
    assertNull(store.adoptPublicKey(key, authenticatedPublicKeyHex = other.meshPublicKeyHex))
    assertTrue(store.forContact(71L).single().meshPublicKeyHex == null)
    assertTrue(store.forContact(72L).single().meshPublicKeyHex == null)

    val newest = assertNotNull(
      store.adoptPublicKey(
        key.uppercase(),
        expectedFingerprint = keyFp.uppercase(),
        authenticatedPublicKeyHex = key.uppercase(),
        nowMillis = 300L,
      )
    )
    assertEquals(72L, newest.contactId)
    assertEquals(key, newest.meshPublicKeyHex)
    assertEquals(300L, newest.updatedAtMillis)
    val promotedA = store.forContact(71L).single()
    assertEquals(key, promotedA.meshPublicKeyHex)
    assertEquals(100L, promotedA.updatedAtMillis)

    val preferred = assertNotNull(
      store.adoptPublicKey(
        key,
        expectedFingerprint = keyFp,
        preferredContactId = 71L,
        nowMillis = 400L,
      )
    )
    assertEquals(71L, preferred.contactId)
    assertEquals(400L, preferred.updatedAtMillis)
    val reloaded = PopopxMeshContactLinkStore(secrets)
    assertEquals(listOf(key, key), reloaded.forFingerprint(keyFp).map { it.meshPublicKeyHex })
    assertEquals(key, reloaded.forFingerprint(keyFp).first { it.contactId == 71L }.meshPublicKeyHex)
    assertEquals(300L, reloaded.forFingerprint(keyFp).first { it.contactId == 72L }.updatedAtMillis)
  }

  @Test
  fun corruptContactLinkTableFailsClosedAndClearRecovers() {
    val secrets = FakeMeshSecrets()
    secrets.items[
      "${PopopxMeshSecretStore.CONTACT_LINK_SERVICE}/${PopopxMeshSecretStore.CONTACT_LINK_ACCOUNT}"
    ] = "{not-json".encodeToByteArray()
    val store = PopopxMeshContactLinkStore(secrets)
    assertTrue(store.isCorrupt())
    assertEquals(emptyList(), store.all())
    assertNull(store.bind(7L, fp, "smp://peer", nowMillis = 1L))

    assertTrue(store.clear())
    assertFalse(store.isCorrupt())
    assertNull(secrets.data(PopopxMeshSecretStore.CONTACT_LINK_SERVICE, PopopxMeshSecretStore.CONTACT_LINK_ACCOUNT))
    assertNotNull(store.bind(7L, fp, "smp://peer", nowMillis = 2L))
  }

  @Test
  fun panicWipeRemovesTheContactLinkTableAndAdvancedSettings() {
    val secrets = FakeMeshSecrets()
    val defaults = PropertiesSettings(Properties())
    val store = PopopxMeshContactLinkStore(secrets)
    assertNotNull(store.bind(7L, fp, "smp://peer", nowMillis = 1L))
    defaults.putInt(PopopxMeshSecretStore.HOP_TTL_KEY, 4)
    defaults.putString(PopopxMeshSecretStore.BRIDGE_ENABLED_KEY, "false")

    val reasons = PopopxMeshWipe.eraseMappings(secrets, defaults)
    assertEquals(emptyList(), reasons)
    assertNull(secrets.data(PopopxMeshSecretStore.CONTACT_LINK_SERVICE, PopopxMeshSecretStore.CONTACT_LINK_ACCOUNT))
    assertFalse(defaults.hasKey(PopopxMeshSecretStore.HOP_TTL_KEY))
    assertFalse(defaults.hasKey(PopopxMeshSecretStore.BRIDGE_ENABLED_KEY))
    assertEquals(emptyList(), PopopxMeshContactLinkStore(secrets).all())
  }
}
