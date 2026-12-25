package chat.popopx.app.mesh

import chat.popopx.common.mesh.PopopxDirectMeshIngress
import chat.popopx.common.mesh.PopopxMeshAdvancedSettings
import chat.popopx.common.mesh.PopopxMeshBody
import chat.popopx.common.mesh.PopopxMeshContactLinkStore
import chat.popopx.common.mesh.PopopxMeshEvent
import chat.popopx.common.mesh.PopopxMeshEventHub
import chat.popopx.common.mesh.PopopxMeshIdentity
import chat.popopx.common.mesh.PopopxMeshInbound
import chat.popopx.common.mesh.PopopxMeshPeerID
import chat.popopx.common.mesh.PopopxMeshSecretStore
import chat.popopx.common.mesh.PopopxMeshWipe
import chat.popopx.common.mesh.PopopxSharedMessageDeduplicator
import chat.popopx.common.mesh.PopopxSmpInboundDedup
import chat.popopx.common.mesh.meshHexToBytes
import chat.popopx.common.model.CIMeta
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.json
import com.russhwolf.settings.PropertiesSettings
import java.io.File
import java.nio.file.Files
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxCrossChannelDedupTest {
  private fun tempFile(): File =
    File.createTempFile("popopx-dedup-test", ".json").also { it.delete() }

  @Test
  fun firstChannelWinsDuplicatesAreRejectedAndTheTablePersists() {
    val file = tempFile()
    try {
      val store = PopopxSharedMessageDeduplicator(
        fileURL = file,
        maxAgeSeconds = 10_000,
        maxCount = 8,
        nowMillis = { 111L },
      )
      assertTrue(store.claim("msg-1"))
      assertFalse(store.claim("msg-1"))
      assertFalse(store.claim("  MSG-1  "))
      assertTrue(store.contains("msg-1"))
      assertFalse(store.contains("msg-2"))
      assertEquals(2, store.duplicateHits())
      assertEquals(1, store.count())

      // Blank and overlong ids are normalized away and can never poison the table.
      assertNull(PopopxSharedMessageDeduplicator.normalize("   "))
      assertNull(PopopxSharedMessageDeduplicator.normalize("x".repeat(129)))
      assertTrue(store.claim("   "))
      assertFalse(store.contains(" "))
      assertEquals(1, store.count())

      // A new store over the same file reads the persisted row back.
      val reloaded = PopopxSharedMessageDeduplicator(
        fileURL = file,
        maxAgeSeconds = 10_000,
        maxCount = 8,
        nowMillis = { 111L },
      )
      assertTrue(reloaded.contains("msg-1"))
      assertFalse(reloaded.claim("msg-1"))
      assertEquals(1, reloaded.count())

      // A recorded id claimed by a different channel is dropped without changing ownership.
      reloaded.record("smp-first")
      assertTrue(reloaded.contains("smp-first"))
      assertFalse(reloaded.claim("smp-first"))
      assertEquals(2, reloaded.count())

      // Releasing a failed local delivery lets a retry or the other channel claim it again, including after reload.
      assertTrue(reloaded.claim("released-id"))
      reloaded.release("released-id")
      assertFalse(reloaded.contains("released-id"))
      val afterRelease = PopopxSharedMessageDeduplicator(
        fileURL = file,
        maxAgeSeconds = 10_000,
        maxCount = 8,
        nowMillis = { 111L },
      )
      assertFalse(afterRelease.contains("released-id"))
      assertTrue(afterRelease.claim("released-id"))
    } finally {
      file.delete()
    }
  }

  @Test
  fun tableCapsEntriesByDroppingTheOldestIdsAndExpiresByAge() {
    val store = PopopxSharedMessageDeduplicator(
      fileURL = null,
      persists = false,
      maxAgeSeconds = 1_000,
      maxCount = 3,
    )
    assertTrue(store.claim("a", nowMillis = 1L))
    assertTrue(store.claim("b", nowMillis = 2L))
    assertTrue(store.claim("c", nowMillis = 3L))
    assertTrue(store.claim("d", nowMillis = 4L))
    assertEquals(3, store.count(nowMillis = 4L))
    assertFalse(store.contains("a", nowMillis = 4L))
    assertTrue(store.contains("d", nowMillis = 4L))
    // An evicted id is claimable again.
    assertTrue(store.claim("a", nowMillis = 5L))
    assertFalse(store.contains("b", nowMillis = 5L))
    assertTrue(store.contains("c", nowMillis = 5L))
    assertTrue(store.contains("d", nowMillis = 5L))
    assertTrue(store.contains("a", nowMillis = 5L))

    // Entries older than the max age are pruned before a new claim.
    val fresh = PopopxSharedMessageDeduplicator(
      fileURL = null,
      persists = false,
      maxAgeSeconds = 10,
      maxCount = 8,
    )
    assertTrue(fresh.claim("old", nowMillis = 1_000L))
    assertEquals(1, fresh.count(nowMillis = 10_999L))
    assertEquals(0, fresh.count(nowMillis = 11_001L))
    assertTrue(fresh.claim("old", nowMillis = 11_001L))
  }

  @Test
  fun resetClearsMemoryAndPersistedFileAndInMemoryInstanceNeverTouchesDisk() {
    val file = tempFile()
    try {
      val store = PopopxSharedMessageDeduplicator(
        fileURL = file,
        maxAgeSeconds = 10_000,
        maxCount = 8,
        nowMillis = { 1_000L },
      )
      assertTrue(store.claim("msg-1"))
      assertTrue(file.exists())
      store.reset()
      assertEquals(0, store.count())
      assertFalse(file.exists())
      assertTrue(store.claim("msg-1"))

      val memory = PopopxSharedMessageDeduplicator.inMemory()
      assertTrue(memory.claim("mem-1"))
      assertFalse(memory.claim("mem-1"))
      assertEquals(1, memory.count())
      memory.reset()
      assertEquals(0, memory.count())
    } finally {
      file.delete()
    }
  }

  @Test
  fun meshIngressAndSmpShareTheSamePersistentDeduplicator() = runBlocking {
    val file = tempFile()
    try {
      val peer = PopopxMeshIdentity.generate()
      val store = PopopxMeshContactLinkStore(FakeMeshSecrets())
      assertNotNull(store.bind(7L, peer.meshFingerprintHex, "smp://peer@relay.example/q", nowMillis = 10L))
      val dedup = PopopxSharedMessageDeduplicator(
        fileURL = file,
        maxAgeSeconds = 10_000,
        maxCount = 64,
        nowMillis = { 5_000L },
      )
      val delivered = CopyOnWriteArrayList<Pair<Long, ChatItem>>()
      val ingress = PopopxDirectMeshIngress(
        hub = PopopxMeshEventHub(),
        links = { store },
        dedup = dedup,
        deliver = { contactId, item ->
          delivered.add(contactId to item)
          true
        },
      )
      val keyBytes = requireNotNull(peer.meshPublicKeyHex.meshHexToBytes())
      fun inbound(id: String, text: String) = PopopxMeshEvent.Inbound(
        PopopxMeshInbound(
          messageId = id,
          sender = PopopxMeshPeerID.fromPublicKey(keyBytes),
          senderMeshPublicKey = keyBytes,
          recipient = null,
          hopCount = 0,
          isBroadcast = false,
          receivedAtMillis = 5_000L,
          body = PopopxMeshBody.Text(text),
        )
      )

      assertTrue(ingress.ingest(inbound("cross-1", "from mesh")))
      assertEquals(1, delivered.size)
      assertTrue(dedup.contains("cross-1"))
      // The SMP path normalizes msgUuid the same way and refuses the copy BLE already showed.
      assertEquals(
        "cross-1",
        PopopxSharedMessageDeduplicator.normalize(" CROSS-1 "),
      )
      assertFalse(dedup.claim("cross-1"))
      assertFalse(ingress.ingest(inbound("cross-1", "duplicate")))

      // SMP wins first: the BLE copy is dropped before delivery.
      assertTrue(dedup.claim("cross-smp"))
      assertFalse(ingress.ingest(inbound("cross-smp", "from smp")))
      assertEquals(1, delivered.size)

      // A fresh instance over the same file treats the mesh-delivered id as already seen.
      val reloaded = PopopxSharedMessageDeduplicator(
        fileURL = file,
        maxAgeSeconds = 10_000,
        maxCount = 64,
        nowMillis = { 5_000L },
      )
      assertTrue(reloaded.contains("cross-1"))
      assertFalse(reloaded.claim("cross-1"))
    } finally {
      file.delete()
    }
  }

  @Test
  fun meshIngressClaimsEnvelopeBeforePublishingAndReleasesFailedDelivery() = runBlocking {
    val peer = PopopxMeshIdentity.generate()
    val keyBytes = requireNotNull(peer.meshPublicKeyHex.meshHexToBytes())
    val store = PopopxMeshContactLinkStore(FakeMeshSecrets())
    assertNotNull(
      store.bind(7L, peer.meshFingerprintHex, "https://relay.example.invalid/a#${"A".repeat(43)}", nowMillis = 10L)
    )
    val dedup = PopopxSharedMessageDeduplicator.inMemory()
    val otherChannelClaims = CopyOnWriteArrayList<Boolean>()
    val delivered = CopyOnWriteArrayList<String>()
    var accept = true
    val ingress = PopopxDirectMeshIngress(
      hub = PopopxMeshEventHub(),
      links = { store },
      dedup = dedup,
      deliver = { _, item ->
        if (accept) {
          // The SMP carrier path calls the same ledger while BLE delivery is still in flight.
          otherChannelClaims.add(dedup.claim(requireNotNull(item.meta.msgUuid)))
          delivered.add(item.meta.itemText.orEmpty())
        }
        accept
      },
    )
    fun inbound(id: String, text: String) = PopopxMeshEvent.Inbound(
      PopopxMeshInbound(
        messageId = id,
        sender = PopopxMeshPeerID.fromPublicKey(keyBytes),
        senderMeshPublicKey = keyBytes,
        recipient = null,
        hopCount = 0,
        isBroadcast = false,
        receivedAtMillis = 5_000L,
        body = PopopxMeshBody.Text(text),
      )
    )

    assertTrue(ingress.ingest(inbound("race-mesh-1", "mesh wins")))
    assertEquals(listOf(false), otherChannelClaims, "the sender id must already be claimed while BLE publishes")
    assertEquals(listOf("mesh wins"), delivered)
    assertFalse(dedup.claim("race-mesh-1"))
    assertFalse(ingress.ingest(inbound("race-mesh-1", "duplicate")))

    accept = false
    assertFalse(ingress.ingest(inbound("race-retry-1", "retry")))
    assertFalse(dedup.contains("race-retry-1"), "a failed local delivery must release the claim")
    accept = true
    assertTrue(ingress.ingest(inbound("race-retry-1", "retry")))
    assertTrue(dedup.contains("race-retry-1"))
    assertEquals(listOf("mesh wins", "retry"), delivered)
  }

  @Test
  fun meshIngressRoutesSharedFingerprintToNewestUpdatedLinkRow() = runBlocking {
    val peer = PopopxMeshIdentity.generate()
    val keyBytes = requireNotNull(peer.meshPublicKeyHex.meshHexToBytes())
    val store = PopopxMeshContactLinkStore(FakeMeshSecrets())
    assertNotNull(
      store.bind(
        4L,
        peer.meshFingerprintHex,
        "smp://old@relay.example.invalid/q",
        nowMillis = 100L,
        meshPublicKeyHex = peer.meshPublicKeyHex,
      )
    )
    assertNotNull(
      store.bind(
        11L,
        peer.meshFingerprintHex,
        "smp://fresh@relay.example.invalid/q",
        nowMillis = 500L,
        meshPublicKeyHex = peer.meshPublicKeyHex,
      )
    )
    val delivered = CopyOnWriteArrayList<Pair<Long, String>>()
    val ingress = PopopxDirectMeshIngress(
      hub = PopopxMeshEventHub(),
      links = { store },
      dedup = PopopxSharedMessageDeduplicator.inMemory(),
      deliver = { contactId, item ->
        delivered.add(contactId to item.meta.itemText.orEmpty())
        true
      },
    )
    fun inbound(id: String, text: String) = PopopxMeshEvent.Inbound(
      PopopxMeshInbound(
        messageId = id,
        sender = PopopxMeshPeerID.fromPublicKey(keyBytes),
        senderMeshPublicKey = keyBytes,
        recipient = null,
        hopCount = 0,
        isBroadcast = false,
        receivedAtMillis = 5_000L,
        body = PopopxMeshBody.Text(text),
      )
    )

    assertTrue(ingress.ingest(inbound("rebind-1", "fresh sender")))
    assertEquals(listOf(11L to "fresh sender"), delivered)

    assertNotNull(
      store.bind(
        4L,
        peer.meshFingerprintHex,
        "smp://old@relay.example.invalid/q",
        nowMillis = 900L,
        meshPublicKeyHex = peer.meshPublicKeyHex,
      )
    )
    assertTrue(ingress.ingest(inbound("rebind-2", "old sender")))
    assertEquals(listOf(11L to "fresh sender", 4L to "old sender"), delivered)
  }

  @Test
  fun ordinarySmpSharedMsgIdAndBleShareLedgerInBothArrivalOrders() = runBlocking {
    val peer = PopopxMeshIdentity.generate()
    val keyBytes = requireNotNull(peer.meshPublicKeyHex.meshHexToBytes())
    val store = PopopxMeshContactLinkStore(FakeMeshSecrets())
    assertNotNull(
      store.bind(
        7L,
        peer.meshFingerprintHex,
        "smp://peer@relay.example.invalid/q#${"A".repeat(43)}",
        nowMillis = 10L,
      )
    )
    val dedup = PopopxSharedMessageDeduplicator.inMemory()
    val delivered = CopyOnWriteArrayList<String>()
    val ingress = PopopxDirectMeshIngress(
      hub = PopopxMeshEventHub(),
      links = { store },
      dedup = dedup,
      deliver = { _, item ->
        delivered.add(requireNotNull(item.meta.msgUuid))
        true
      },
    )
    fun inbound(id: String, text: String) = PopopxMeshEvent.Inbound(
      PopopxMeshInbound(
        messageId = id,
        sender = PopopxMeshPeerID.fromPublicKey(keyBytes),
        senderMeshPublicKey = keyBytes,
        recipient = null,
        hopCount = 0,
        isBroadcast = false,
        receivedAtMillis = 5_000L,
        body = PopopxMeshBody.Text(text),
      )
    )

    // BLE direct copy arrives first: the later ordinary SMP row carrying the same itemSharedMsgId
    // is dropped silently before any UI row or notification.
    assertTrue(ingress.ingest(inbound("shared-ble-first", "from ble first")))
    assertTrue(dedup.contains("shared-ble-first"))
    assertFalse(PopopxSmpInboundDedup.claimSharedMsgId("  SHARED-BLE-FIRST  ", dedup))
    assertEquals(listOf("shared-ble-first"), delivered)

    // SMP arrives first with the sender's itemSharedMsgId: it claims the id, so the BLE copy is
    // intercepted by ingress before delivery.
    assertTrue(PopopxSmpInboundDedup.claimSharedMsgId("shared-smp-first", dedup))
    assertFalse(ingress.ingest(inbound("shared-smp-first", "late ble copy")))
    assertEquals(listOf("shared-ble-first"), delivered)
    assertTrue(dedup.contains("shared-smp-first"))

    // Rows without a shared id are untouched and never poison the ledger.
    assertTrue(PopopxSmpInboundDedup.claimSharedMsgId("   ", dedup))
    assertTrue(PopopxSmpInboundDedup.claimSharedMsgId(null, dedup))
    assertEquals(2, dedup.count())
  }

  @Test
  fun cimetaCarriesCoreItemSharedMsgIdThroughSerialization() {
    val meta = CIMeta.getSample(
      1L,
      Clock.System.now(),
      "hello",
      CIStatus.RcvNew(),
      itemSharedMsgId = "shared-msg-1",
    )
    assertEquals("shared-msg-1", meta.itemSharedMsgId)
    val encoded = json.encodeToString(CIMeta.serializer(), meta)
    assertTrue(encoded.contains("\"itemSharedMsgId\""))
    val decoded = json.decodeFromString(CIMeta.serializer(), encoded)
    assertEquals("shared-msg-1", decoded.itemSharedMsgId)
  }

  @Test
  fun coldStartAfterTmpDirCleanupReloadsFilesDirLedgerAndDropsLateSmpAndBleCopies() = runBlocking {
    val root = Files.createTempDirectory("popopx-dedup-cold").toFile()
    val filesRoot = File(root, "files").apply { mkdirs() }
    val tmpRoot = File(root, "temp").apply { mkdirs() }
    val ledgerFile = PopopxSharedMessageDeduplicator.defaultFileURL(filesRoot)
    try {
      val first = PopopxSharedMessageDeduplicator(
        filesRoot = { filesRoot },
        tmpRoot = { tmpRoot },
        maxAgeSeconds = 10_000,
        maxCount = 64,
        nowMillis = { 100_000L },
      )
      val messageId = "cold-start-msg-1"
      assertTrue(first.claim(messageId))
      assertTrue(ledgerFile.isFile)
      assertEquals(listOf(PopopxSharedMessageDeduplicator.FILE_NAME), ledgerFile.parentFile?.listFiles()?.map { it.name })
      assertTrue(ledgerFile.readText(Charsets.UTF_8).contains("\"id\":\"$messageId\""))

      val legacyFile = PopopxSharedMessageDeduplicator.defaultLegacyFileURL(tmpRoot)
      legacyFile.parentFile?.mkdirs()
      legacyFile.writeText(
        """{"entries":[{"id":"legacy-only","seenAtMs":100000}],"schemaVersion":1}""",
        Charsets.UTF_8,
      )
      assertTrue(tmpRoot.deleteRecursively())
      assertTrue(tmpRoot.mkdir())
      assertFalse(legacyFile.exists())

      val cold = PopopxSharedMessageDeduplicator(
        filesRoot = { filesRoot },
        tmpRoot = { tmpRoot },
        maxAgeSeconds = 10_000,
        maxCount = 64,
        nowMillis = { 100_500L },
      )
      assertEquals(1, cold.preload())
      assertTrue(cold.contains(messageId))
      assertFalse(cold.contains("legacy-only"))
      assertEquals(0, cold.duplicateHits())

      assertFalse(PopopxSmpInboundDedup.claimSharedMsgId("  ${messageId.uppercase()}  ", cold))
      assertEquals(1, cold.duplicateHits())

      val peer = PopopxMeshIdentity.generate()
      val keyBytes = requireNotNull(peer.meshPublicKeyHex.meshHexToBytes())
      val store = PopopxMeshContactLinkStore(FakeMeshSecrets())
      assertNotNull(store.bind(7L, peer.meshFingerprintHex, "smp://peer@relay.example/q", nowMillis = 10L))
      val delivered = CopyOnWriteArrayList<String>()
      val ingress = PopopxDirectMeshIngress(
        hub = PopopxMeshEventHub(),
        links = { store },
        dedup = cold,
        deliver = { _, item ->
          delivered.add(item.meta.msgUuid.orEmpty())
          true
        },
      )
      fun inbound(id: String, text: String) = PopopxMeshEvent.Inbound(
        PopopxMeshInbound(
          messageId = id,
          sender = PopopxMeshPeerID.fromPublicKey(keyBytes),
          senderMeshPublicKey = keyBytes,
          recipient = null,
          hopCount = 0,
          isBroadcast = false,
          receivedAtMillis = 100_500L,
          body = PopopxMeshBody.Text(text),
        )
      )
      assertFalse(ingress.ingest(inbound(messageId, "late ble copy")))
      assertEquals(emptyList(), delivered)
      assertEquals(2, cold.duplicateHits())
      assertEquals(1, cold.count(nowMillis = 100_500L))
      assertEquals(listOf(PopopxSharedMessageDeduplicator.FILE_NAME), ledgerFile.parentFile?.listFiles()?.map { it.name })

      val restartedAgain = PopopxSharedMessageDeduplicator(
        filesRoot = { filesRoot },
        tmpRoot = { tmpRoot },
        maxAgeSeconds = 10_000,
        maxCount = 64,
        nowMillis = { 100_500L },
      )
      assertEquals(1, restartedAgain.preload())
      assertFalse(restartedAgain.claim(messageId))
    } finally {
      root.deleteRecursively()
    }
  }

  @Test
  fun legacyTmpLedgerMigratesToFilesDirAndSurvivesTmpDirCleanup() {
    val root = Files.createTempDirectory("popopx-dedup-legacy").toFile()
    val filesRoot = File(root, "files").apply { mkdirs() }
    val tmpRoot = File(root, "temp").apply { mkdirs() }
    val ledgerFile = PopopxSharedMessageDeduplicator.defaultFileURL(filesRoot)
    val legacyFile = PopopxSharedMessageDeduplicator.defaultLegacyFileURL(tmpRoot)
    try {
      legacyFile.parentFile?.mkdirs()
      legacyFile.writeText(
        """{"entries":[{"id":"legacy-msg-1","seenAtMs":1000}],"schemaVersion":1}""",
        Charsets.UTF_8,
      )
      val migrated = PopopxSharedMessageDeduplicator(
        filesRoot = { filesRoot },
        tmpRoot = { tmpRoot },
        maxAgeSeconds = 10_000,
        maxCount = 64,
        nowMillis = { 5_000L },
      )
      assertEquals(1, migrated.preload())
      assertTrue(ledgerFile.isFile)
      assertFalse(legacyFile.exists())

      assertTrue(tmpRoot.deleteRecursively())
      assertTrue(tmpRoot.mkdir())
      val cold = PopopxSharedMessageDeduplicator(
        filesRoot = { filesRoot },
        tmpRoot = { tmpRoot },
        maxAgeSeconds = 10_000,
        maxCount = 64,
        nowMillis = { 5_000L },
      )
      assertEquals(1, cold.preload())
      assertTrue(cold.contains("legacy-msg-1"))
      assertFalse(cold.claim("legacy-msg-1"))
    } finally {
      root.deleteRecursively()
    }
  }

  @Test
  fun defaultLedgerLimitsAreSevenDaysAnd4096Entries() {
    assertEquals(7L * 24 * 60 * 60, PopopxSharedMessageDeduplicator.DEFAULT_MAX_AGE_SECONDS)
    assertEquals(4_096, PopopxSharedMessageDeduplicator.DEFAULT_MAX_COUNT)
  }

  @Test
  fun panicWipeErasesCanonicalAndLegacyAdvancedKeys() {
    val secrets = FakeMeshSecrets()
    val defaults = PropertiesSettings(Properties())
    defaults.putInt(PopopxMeshSecretStore.HOP_TTL_KEY, 4)
    defaults.putString(PopopxMeshSecretStore.BRIDGE_ENABLED_KEY, "false")
    defaults.putInt(PopopxMeshAdvancedSettings.DEFAULT_HOP_TTL_KEY, 6)
    defaults.putBoolean(PopopxMeshAdvancedSettings.ALLOW_ANONYMOUS_BRIDGE_KEY, true)

    val reasons = PopopxMeshWipe.eraseMappings(secrets, defaults)
    assertEquals(emptyList(), reasons)
    assertFalse(defaults.hasKey(PopopxMeshSecretStore.HOP_TTL_KEY))
    assertFalse(defaults.hasKey(PopopxMeshSecretStore.BRIDGE_ENABLED_KEY))
    assertFalse(defaults.hasKey(PopopxMeshAdvancedSettings.DEFAULT_HOP_TTL_KEY))
    assertFalse(defaults.hasKey(PopopxMeshAdvancedSettings.ALLOW_ANONYMOUS_BRIDGE_KEY))
  }
}
