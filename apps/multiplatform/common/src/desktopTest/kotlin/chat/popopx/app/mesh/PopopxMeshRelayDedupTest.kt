package chat.popopx.app.mesh

import chat.popopx.common.mesh.PopopxAnonymousSMPHandler
import chat.popopx.common.mesh.PopopxAnonymousSMPTransport
import chat.popopx.common.mesh.PopopxBridgeIncomingChats
import chat.popopx.common.mesh.PopopxBridgeIncomingStatus
import chat.popopx.common.mesh.PopopxBridgeRelaySource
import chat.popopx.common.mesh.PopopxDirectMeshBridgeAck
import chat.popopx.common.mesh.PopopxDirectMeshChat
import chat.popopx.common.mesh.PopopxMeshAdvancedSettings
import chat.popopx.common.mesh.PopopxMeshBridgeAck
import chat.popopx.common.mesh.PopopxMeshBridgeCarrier
import chat.popopx.common.mesh.PopopxMeshBridgeCodec
import chat.popopx.common.mesh.PopopxMeshBridgeEnvelope
import chat.popopx.common.mesh.PopopxMeshBridgeError
import chat.popopx.common.mesh.PopopxMeshBridgeOpened
import chat.popopx.common.mesh.PopopxMeshBridgeProductionDelivery
import chat.popopx.common.mesh.PopopxMeshConfig
import chat.popopx.common.mesh.PopopxMeshEngine
import chat.popopx.common.mesh.PopopxMeshEventHub
import chat.popopx.common.mesh.PopopxMeshIdentity
import chat.popopx.common.mesh.PopopxMeshRelayContactsStore
import chat.popopx.common.mesh.PopopxMeshRelaySentLedger
import chat.popopx.common.mesh.PopopxMeshSMPDeliveryHeader
import chat.popopx.common.mesh.PopopxMeshSecretStore
import chat.popopx.common.mesh.PopopxMeshWireBinding
import chat.popopx.common.mesh.PopopxOfflineMessaging
import chat.popopx.common.mesh.PopopxOfflinePhase
import chat.popopx.common.mesh.PopopxOfflineQueue
import chat.popopx.common.mesh.PopopxOfflineQueueEntry
import chat.popopx.common.mesh.PopopxReverseBridgePayload
import chat.popopx.common.mesh.PopopxReverseCarrier
import chat.popopx.common.mesh.PopopxReverseMeshBridgeCodec
import chat.popopx.common.mesh.PopopxReverseMeshBridgeWire
import chat.popopx.common.mesh.PopopxReverseMeshRuntime
import chat.popopx.common.mesh.PopopxReverseReplyBeacon
import chat.popopx.common.mesh.PopopxReverseResponderBeacons
import chat.popopx.common.mesh.PopopxSharedMessageDeduplicator
import chat.popopx.common.mesh.PopopxSmpInboundDedup
import chat.popopx.common.mesh.PopopxSyntheticInboxMessage
import chat.popopx.common.mesh.PopopxSyntheticInboxReconciler
import chat.popopx.common.mesh.PopopxSyntheticInboxStore
import chat.popopx.common.model.CIDirection
import chat.popopx.common.model.CIMeta
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.Contact
import chat.popopx.common.model.LocalProfile
import chat.popopx.common.model.MsgReceiptStatus
import chat.popopx.common.model.SndCIStatusProgress
import chat.popopx.common.model.SndError
import chat.popopx.common.model.User
import chat.popopx.common.model.UserInfo
import chat.popopx.common.platform.chatModel
import chat.popopx.common.views.chat.item.popopxEffectiveStatus
import chat.popopx.common.views.chat.item.popopxIsBridged
import chat.popopx.common.views.chat.item.popopxIsRelayed
import chat.popopx.common.views.chat.item.popopxMessageKeys
import com.russhwolf.settings.PropertiesSettings
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.Properties
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.datetime.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxMeshRelayDedupTest {
  private fun identitySeed(first: Int): PopopxMeshIdentity =
    assertNotNull(PopopxMeshIdentity.of(ByteArray(32) { ((first + it) and 0xFF).toByte() }))

  private fun b64Url(text: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(text.encodeToByteArray())

  private fun padUrl(text: String): String = text + "=".repeat((4 - text.length % 4) % 4)

  @Test
  fun sharedMessageDedupClaimsBindingKeysAndMergesAliases() {
    val now = System.currentTimeMillis()
    val dedup = PopopxSharedMessageDeduplicator.inMemory()
    assertTrue(dedup.claim("Router-A", now, alsoId = "Wire-A"))
    assertFalse(dedup.claim("wire-a", now))
    assertEquals(1, dedup.duplicateHits())
    assertTrue(dedup.contains("Router-A", now))
    assertTrue(dedup.contains("WIRE-A", now))
    assertFalse(dedup.containsIndependent("Wire-A", "Router-A", now))
    assertTrue(dedup.containsIndependent("Router-A", null, now))
    assertTrue(dedup.containsIndependent("Router-A", "Unrelated", now))
    assertFalse(dedup.contains("   ", now))
    assertFalse(dedup.contains("x".repeat(129), now))

    val attach = PopopxSharedMessageDeduplicator.inMemory()
    assertTrue(attach.claim("Base-1", now))
    assertFalse(attach.claim("base-1", now, alsoId = "Extra-1"))
    assertEquals(1, attach.duplicateHits())
    assertTrue(attach.contains("Extra-1", now))
    assertFalse(attach.containsIndependent("Extra-1", "Base-1", now))
    assertTrue(attach.containsIndependent("Extra-1", null, now))

    val aliasCreate = PopopxSharedMessageDeduplicator.inMemory()
    assertTrue(aliasCreate.claim("Only-One", now))
    assertTrue(aliasCreate.bindAlias("Only-One", "Alias-Two", now))
    assertFalse(aliasCreate.bindAlias("Only-One", "Alias-Two", now))
    assertFalse(aliasCreate.bindAlias("Only-One", "Only-One", now))
    assertFalse(aliasCreate.bindAlias("Only-One", "   ", now))
    assertTrue(aliasCreate.contains("Alias-Two", now))
    assertFalse(aliasCreate.containsIndependent("Only-One", "Alias-Two", now))
    assertEquals(1, aliasCreate.count(now))

    val aliasMerge = PopopxSharedMessageDeduplicator.inMemory()
    assertTrue(aliasMerge.claim("Entry-A", now))
    assertTrue(aliasMerge.claim("Entry-B", now))
    assertEquals(2, aliasMerge.count(now))
    assertTrue(aliasMerge.bindAlias("Entry-A", "Entry-B", now))
    assertEquals(1, aliasMerge.count(now))
    assertTrue(aliasMerge.contains("Entry-A", now))
    assertTrue(aliasMerge.contains("Entry-B", now))
    assertFalse(aliasMerge.containsIndependent("Entry-A", "Entry-B", now))
    assertFalse(aliasMerge.claim("Entry-B", now))
    assertEquals(1, aliasMerge.duplicateHits())
    assertFalse(aliasMerge.bindAlias("Entry-B", "Entry-A", now))

    val invalid = PopopxSharedMessageDeduplicator.inMemory()
    assertTrue(invalid.claim("   ", now))
    assertTrue(invalid.claim("x".repeat(129), now))
    assertEquals(0, invalid.count(now))
    assertEquals(0, invalid.duplicateHits())

    val release = PopopxSharedMessageDeduplicator.inMemory()
    assertTrue(release.claim("Router-Rel", now, alsoId = "Wire-Rel"))
    release.release("wire-rel")
    assertFalse(release.contains("Router-Rel", now))
    assertFalse(release.contains("Wire-Rel", now))
    assertEquals(0, release.count(now))
    assertTrue(release.claim("Wire-Rel", now))

    val evict = PopopxSharedMessageDeduplicator.inMemory(maxCount = 2)
    assertTrue(evict.claim("Evict-1", now))
    assertTrue(evict.claim("Evict-2", now))
    assertTrue(evict.claim("Evict-3", now))
    assertEquals(2, evict.count(now))
    assertFalse(evict.contains("Evict-1", now))
    assertTrue(evict.contains("Evict-2", now))
    assertTrue(evict.contains("Evict-3", now))

    val smp = PopopxSharedMessageDeduplicator.inMemory()
    assertTrue(PopopxSmpInboundDedup.claimSharedMsgId(null, smp))
    assertTrue(PopopxSmpInboundDedup.claimSharedMsgId("", smp))
    assertTrue(PopopxSmpInboundDedup.claimSharedMsgId("   ", smp))
    assertEquals(0, smp.count(now))
    assertTrue(PopopxSmpInboundDedup.claimSharedMsgId(" Wire-Smp-1 ", smp, alsoMessageId = " Router-Smp-1 "))
    assertFalse(PopopxSmpInboundDedup.claimSharedMsgId("wire-smp-1", smp, alsoMessageId = "router-smp-1"))
    assertTrue(smp.contains("Router-Smp-1", now))
    assertTrue(smp.contains("Wire-Smp-1", now))

    assertEquals("received_message_ids.json", PopopxSharedMessageDeduplicator.FILE_NAME)
    val tempDir = Files.createTempDirectory("popopx-relay-dedup").toFile()
    try {
      val file = File(tempDir, PopopxSharedMessageDeduplicator.FILE_NAME)
      val persisted = PopopxSharedMessageDeduplicator(fileURL = file, persists = true, nowMillis = { now })
      assertTrue(persisted.claim("Router-Persist-1", now))
      assertTrue(persisted.bindAlias("Router-Persist-1", "Wire-Persist-1", now))
      val raw = file.readText()
      assertTrue(raw.contains("\"schemaVersion\":1"))
      assertTrue(raw.contains("\"aliases\""))
      assertTrue(raw.contains("\"wire-persist-1\""))

      val reopened = PopopxSharedMessageDeduplicator(fileURL = file, persists = true, nowMillis = { now })
      assertTrue(reopened.contains("Router-Persist-1", now))
      assertTrue(reopened.contains("Wire-Persist-1", now))
      assertEquals(1, reopened.count(now))
      assertFalse(reopened.claim("wire-persist-1", now))
      assertFalse(reopened.containsIndependent("Router-Persist-1", "Wire-Persist-1", now))
    } finally {
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun syntheticInboxStoresDualKeysAndRejectsEitherKey() {
    val hex = identitySeed(121).meshPublicKeyHex
    val store = PopopxSyntheticInboxStore.inMemory()
    val inbound = PopopxSyntheticInboxMessage(
      localItemId = -42L,
      sharedMsgId = "Wire-A",
      text = "dual key",
      routedContactId = 5L,
      receivedAtMs = 1_000L,
      senderMeshPublicKeyHex = hex,
      messageId = "Router-A",
    )
    assertTrue(store.append(inbound))
    assertFalse(store.append(inbound.copy(text = "duplicate")))
    assertEquals(1, store.messages().size)
    assertNotNull(store.message("Router-A"))
    assertNotNull(store.message("router-a"))
    assertNull(store.message("Wire-A"))
    assertFalse(store.contains("Wire-A"))
    assertTrue(store.contains("Router-A"))
    assertNotNull(store.messageMatching("Wire-A"))
    assertTrue(store.containsMatching("wire-a"))

    val item = inbound.toChatItem()
    assertEquals(PopopxSyntheticInboxStore.itemIdFor("router-a"), item.id)
    assertTrue(item.id < 0L)
    assertEquals("router-a", item.meta.msgUuid)
    assertEquals("wire-a", item.meta.itemSharedMsgId)
    assertFalse(item.meta.deletable)
    assertFalse(item.meta.editable)
    assertIs<CIStatus.RcvNew>(item.meta.itemStatus)
    assertIs<CIDirection.DirectRcv>(item.chatDir)
    assertEquals("dual key", item.meta.itemText)

    assertFalse(store.setSharedMsgId("Router-A", "Wire-A"))
    assertFalse(store.setSharedMsgId("Router-A", " Wire-A "))
    assertTrue(store.setSharedMsgId("Router-A", "wire-a"))
    assertFalse(store.setSharedMsgId("Router-A", "wire-a"))
    assertFalse(store.setSharedMsgId("Missing", "Wire-A"))
    assertFalse(store.setSharedMsgId("Router-A", "   "))
    assertFalse(store.setSharedMsgId("   ", "Wire-A"))
    assertFalse(store.setSharedMsgId("Missing", "Wire-B"))

    assertNull(
      PopopxSyntheticInboxMessage.outbound(
        contactId = 5L,
        senderMeshPublicKeyHex = "not-hex",
        localItemId = -50L,
        messageId = "Router-Out-0",
        text = "invalid sender",
        sentAtMs = 1_500L,
      )
    )
    assertNull(
      PopopxSyntheticInboxMessage.outbound(
        contactId = 5L,
        senderMeshPublicKeyHex = hex,
        localItemId = -50L,
        messageId = "   ",
        text = "invalid id",
        sentAtMs = 1_500L,
      )
    )
    val outbound = assertNotNull(
      PopopxSyntheticInboxMessage.outbound(
        contactId = 5L,
        senderMeshPublicKeyHex = hex,
        localItemId = -51L,
        messageId = " Router-Out-1 ",
        text = "outbound hello",
        sentAtMs = 2_000L,
      )
    )
    assertEquals("router-out-1", outbound.messageId)
    assertEquals("router-out-1", outbound.sharedMsgId)
    assertTrue(outbound.isOutbound)
    assertEquals(PopopxSyntheticInboxMessage.OUTBOUND_SENT, outbound.outboundStatus)
    val outboundItem = outbound.toChatItem()
    assertIs<CIDirection.DirectSnd>(outboundItem.chatDir)
    val outboundStatus = assertIs<CIStatus.SndSent>(outboundItem.meta.itemStatus)
    assertEquals(SndCIStatusProgress.Complete, outboundStatus.sndProgress)
    val deliveredOutbound = assertNotNull(
      PopopxSyntheticInboxMessage.outbound(
        contactId = 5L,
        senderMeshPublicKeyHex = hex,
        localItemId = -52L,
        messageId = "Router-Out-2",
        text = "delivered hello",
        sentAtMs = 2_100L,
        status = PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED,
        sharedMsgId = "Wire-Out-2",
      )
    )
    val deliveredStatus = assertIs<CIStatus.SndRcvd>(deliveredOutbound.toChatItem().meta.itemStatus)
    assertEquals(MsgReceiptStatus.Ok, deliveredStatus.msgRcptStatus)
    assertEquals(SndCIStatusProgress.Complete, deliveredStatus.sndProgress)

    val tempDir = Files.createTempDirectory("popopx-synthetic-inbox-dual").toFile()
    try {
      val file = File(tempDir, PopopxSyntheticInboxStore.FILE_NAME)
      val persisted = PopopxSyntheticInboxStore(fileURL = file, persists = true)
      assertTrue(
        persisted.append(
          PopopxSyntheticInboxMessage(
            localItemId = -60L,
            text = "persisted inbound",
            routedContactId = 7L,
            receivedAtMs = 3_000L,
            senderMeshPublicKeyHex = hex,
            messageId = "Router-Persist-1",
          )
        )
      )
      assertTrue(persisted.setSharedMsgId("Router-Persist-1", "Wire-Persist-1"))
      assertTrue(persisted.setSharedMsgId("Router-Persist-1", "wire-persist-1"))
      assertTrue(
        persisted.append(
          assertNotNull(
            PopopxSyntheticInboxMessage.outbound(
              contactId = 7L,
              senderMeshPublicKeyHex = hex,
              localItemId = -61L,
              messageId = "Router-Persist-Out-1",
              text = "persisted outbound",
              sentAtMs = 3_100L,
              sharedMsgId = "Wire-Persist-Out-1",
            )
          )
        )
      )
      assertTrue(persisted.setOutboundStatus("Wire-Persist-Out-1", PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED))
      assertFalse(persisted.setOutboundStatus("Wire-Persist-Out-1", PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED))
      assertFalse(persisted.setOutboundStatus("Router-Persist-1", PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED))
      assertFalse(persisted.setOutboundStatus("Missing", PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED))
      val raw = file.readText()
      assertTrue(raw.contains("\"schemaVersion\":1"))
      assertTrue(raw.contains("\"message_id\":\"Router-Persist-1\""))
      assertTrue(raw.contains("\"shared_msg_id\":\"wire-persist-1\""))
      assertTrue(raw.contains("\"shared_msg_id\":\"Wire-Persist-Out-1\""))
      assertTrue(raw.contains("\"outbound_status\":\"delivered\""))

      val reopened = PopopxSyntheticInboxStore(fileURL = file, persists = true)
      val storedInbound = assertNotNull(reopened.message("Router-Persist-1"))
      assertEquals("Router-Persist-1", storedInbound.messageId)
      assertEquals("wire-persist-1", storedInbound.sharedMsgId)
      assertNull(reopened.message("Wire-Persist-1"))
      assertNotNull(reopened.messageMatching("Wire-Persist-1"))
      val storedOutbound = assertNotNull(reopened.message("Router-Persist-Out-1"))
      assertEquals(PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED, storedOutbound.outboundStatus)
      val storedOutboundStatus = assertIs<CIStatus.SndRcvd>(storedOutbound.toChatItem().meta.itemStatus)
      assertEquals(MsgReceiptStatus.Ok, storedOutboundStatus.msgRcptStatus)
      assertEquals(SndCIStatusProgress.Complete, storedOutboundStatus.sndProgress)

      val legacyFile = File(tempDir, "legacy_inbox.json")
      legacyFile.writeText(
        """{"schemaVersion":1,"messages":[{"local_item_id":-77,"shared_msg_id":"Router-Legacy","text":"legacy row","routed_contact":5,"received_at_ms":1000,"sender_mesh_pub_key":"$hex"}]}"""
      )
      val legacy = PopopxSyntheticInboxStore(fileURL = legacyFile, persists = true)
      val legacyEntry = assertNotNull(legacy.messages().singleOrNull())
      assertEquals("router-legacy", legacyEntry.messageId)
      assertEquals("Router-Legacy", legacyEntry.sharedMsgId)
      assertEquals("router-legacy", legacyEntry.primaryKey)
      assertEquals("router-legacy", legacyEntry.wireKey)
      assertNotNull(legacy.message("Router-Legacy"))
      assertNotNull(legacy.messageMatching("router-legacy"))
      assertFalse(
        legacy.append(
          PopopxSyntheticInboxMessage(
            localItemId = -78L,
            sharedMsgId = " router-legacy ",
            text = "duplicate legacy",
            routedContactId = 5L,
            receivedAtMs = 1_100L,
            senderMeshPublicKeyHex = hex,
            messageId = "",
          )
        )
      )
    } finally {
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun wireBindingReconcilerHandlesModernLegacyAndMainFirstOrdering() {
    val now = System.currentTimeMillis()
    val hex = identitySeed(122).meshPublicKeyHex
    fun inbound(messageId: String, sharedMsgId: String?, contactId: Long = 10L): PopopxSyntheticInboxMessage =
      PopopxSyntheticInboxMessage(
        localItemId = -1L,
        sharedMsgId = sharedMsgId,
        text = "row $messageId",
        routedContactId = contactId,
        receivedAtMs = now,
        senderMeshPublicKeyHex = hex,
        messageId = messageId,
      )

    val dedup = PopopxSharedMessageDeduplicator.inMemory()
    val store = PopopxSyntheticInboxStore.inMemory()
    assertTrue(store.append(inbound("Router-Modern-1", null)))
    val first = PopopxSyntheticInboxReconciler.applyWireBinding("Router-Modern-1", "Wire-Modern-1", dedup, store)
    assertTrue(first.valid)
    assertTrue(first.stamped)
    assertFalse(first.mainSeen)
    assertEquals("Router-Modern-1", first.entryId)
    assertFalse(first.dropped)
    assertEquals("Wire-Modern-1", store.message("Router-Modern-1")?.sharedMsgId)
    assertTrue(dedup.contains("Router-Modern-1", now))
    assertTrue(dedup.contains("Wire-Modern-1", now))
    assertFalse(dedup.containsIndependent("Wire-Modern-1", "Router-Modern-1", now))
    assertEquals(1, dedup.count(now))
    val second = PopopxSyntheticInboxReconciler.applyWireBinding("Router-Modern-1", "Wire-Modern-1", dedup, store)
    assertTrue(second.valid)
    assertFalse(second.stamped)
    assertFalse(second.mainSeen)
    assertEquals("Router-Modern-1", second.entryId)
    assertFalse(second.dropped)
    assertNotNull(store.messageMatching("Wire-Modern-1"))
    assertEquals(1, dedup.count(now))

    val legacyDedup = PopopxSharedMessageDeduplicator.inMemory()
    val legacyStore = PopopxSyntheticInboxStore.inMemory()
    assertTrue(legacyStore.append(inbound("", "Router-Legacy-1")))
    assertEquals("router-legacy-1", legacyStore.message("Router-Legacy-1")?.messageId)
    val legacy = PopopxSyntheticInboxReconciler.applyWireBinding(
      "router-legacy-1",
      "Wire-Legacy-1",
      legacyDedup,
      legacyStore,
    )
    assertTrue(legacy.valid)
    assertTrue(legacy.stamped)
    assertFalse(legacy.mainSeen)
    assertEquals("router-legacy-1", legacy.entryId)
    assertFalse(legacy.dropped)
    assertEquals("Wire-Legacy-1", legacyStore.message("router-legacy-1")?.sharedMsgId)
    assertTrue(legacyDedup.contains("Wire-Legacy-1", now))

    val dropDedup = PopopxSharedMessageDeduplicator.inMemory()
    val dropStore = PopopxSyntheticInboxStore.inMemory()
    assertTrue(dropStore.append(inbound("Router-Drop-1", null)))
    assertTrue(dropDedup.claim("Wire-Drop-1", now))
    val drop = PopopxSyntheticInboxReconciler.applyWireBinding("Router-Drop-1", "Wire-Drop-1", dropDedup, dropStore)
    assertTrue(drop.valid)
    assertTrue(drop.stamped)
    assertTrue(drop.mainSeen)
    assertEquals("Router-Drop-1", drop.entryId)
    assertTrue(drop.dropped)
    assertTrue(dropStore.messages().isEmpty())
    assertEquals(1, dropDedup.count(now))
    assertTrue(dropDedup.contains("Router-Drop-1", now))
    assertTrue(dropDedup.contains("Wire-Drop-1", now))
    assertFalse(dropDedup.containsIndependent("Wire-Drop-1", "Router-Drop-1", now))

    val mainFirstDedup = PopopxSharedMessageDeduplicator.inMemory()
    val mainFirstStore = PopopxSyntheticInboxStore.inMemory()
    assertTrue(mainFirstDedup.claim("Wire-MainFirst-1", now))
    val mainFirst = PopopxSyntheticInboxReconciler.applyWireBinding(
      "Router-MainFirst-1",
      "Wire-MainFirst-1",
      mainFirstDedup,
      mainFirstStore,
    )
    assertTrue(mainFirst.valid)
    assertFalse(mainFirst.stamped)
    assertTrue(mainFirst.mainSeen)
    assertNull(mainFirst.entryId)
    assertFalse(mainFirst.dropped)
    assertEquals(1, mainFirstDedup.count(now))
    assertFalse(mainFirstDedup.contains("Router-MainFirst-1", now))
    assertFalse(mainFirstDedup.claim("Router-MainFirst-1", now, alsoId = "Wire-MainFirst-1"))
    assertEquals(1, mainFirstDedup.count(now))
    assertTrue(mainFirstDedup.contains("Router-MainFirst-1", now))
    assertFalse(mainFirstDedup.containsIndependent("Wire-MainFirst-1", "Router-MainFirst-1", now))

    val emptyDedup = PopopxSharedMessageDeduplicator.inMemory()
    val emptyStore = PopopxSyntheticInboxStore.inMemory()
    val absent = PopopxSyntheticInboxReconciler.applyWireBinding("Router-Only-1", "Wire-Only-1", emptyDedup, emptyStore)
    assertTrue(absent.valid)
    assertFalse(absent.stamped)
    assertFalse(absent.mainSeen)
    assertNull(absent.entryId)
    assertFalse(absent.dropped)
    assertEquals(0, emptyDedup.count(now))

    val invalidBlank = PopopxSyntheticInboxReconciler.applyWireBinding("   ", "Wire-X", emptyDedup, emptyStore)
    assertFalse(invalidBlank.valid)
    assertFalse(invalidBlank.stamped)
    assertFalse(invalidBlank.mainSeen)
    assertNull(invalidBlank.entryId)
    assertFalse(invalidBlank.dropped)
    val invalidRouter = PopopxSyntheticInboxReconciler.applyWireBinding("Router-X", "   ", emptyDedup, emptyStore)
    assertFalse(invalidRouter.valid)
    assertFalse(invalidRouter.stamped)
    assertFalse(invalidRouter.mainSeen)
    assertNull(invalidRouter.entryId)
    assertFalse(invalidRouter.dropped)

    val crossStore = PopopxSyntheticInboxStore.inMemory()
    assertTrue(crossStore.append(inbound("Router-Cross-1", "Wire-Cross-1", contactId = 10L)))
    val crossMerge = PopopxSyntheticInboxReconciler.mergeMainCopy("Wire-Cross-1", 21L, crossStore)
    assertTrue(crossMerge.matched)
    assertFalse(crossMerge.shouldRemoveSyntheticRows)
    assertTrue(crossMerge.crossContactRetained)
    assertEquals(10L, crossMerge.targetContactId)
    assertTrue(crossMerge.suppressDuplicateInbound)
    assertEquals("Router-Cross-1", crossMerge.matchedMessageId)
    assertNotNull(crossStore.messageMatching("Wire-Cross-1"))

    val crossDedup = PopopxSharedMessageDeduplicator.inMemory()
    val reconciledCross = PopopxSyntheticInboxReconciler.reconcileInboundSmpSharedId(
      "Wire-Cross-1",
      21L,
      crossDedup,
      crossStore,
    )
    assertFalse(reconciledCross.claimed)
    assertTrue(reconciledCross.synthetic)
    assertFalse(reconciledCross.shouldRemoveSyntheticRows)
    assertTrue(reconciledCross.crossContactRetained)
    assertTrue(reconciledCross.suppressDuplicateInbound)
    assertFalse(reconciledCross.accept)
    assertEquals("Router-Cross-1", reconciledCross.matchedMessageId)
    assertEquals(10L, reconciledCross.merge.targetContactId)
    assertEquals(1, crossStore.messages().size)

    val sameStore = PopopxSyntheticInboxStore.inMemory()
    assertTrue(sameStore.append(inbound("Router-Same-1", "Wire-Same-1", contactId = 21L)))
    val sameDedup = PopopxSharedMessageDeduplicator.inMemory()
    val reconciledSame = PopopxSyntheticInboxReconciler.reconcileInboundSmpSharedId(
      "Wire-Same-1",
      21L,
      sameDedup,
      sameStore,
    )
    assertFalse(reconciledSame.claimed)
    assertTrue(reconciledSame.synthetic)
    assertTrue(reconciledSame.shouldRemoveSyntheticRows)
    assertFalse(reconciledSame.crossContactRetained)
    assertFalse(reconciledSame.suppressDuplicateInbound)
    assertTrue(reconciledSame.accept)
    assertEquals("Router-Same-1", reconciledSame.matchedMessageId)
    assertEquals(21L, reconciledSame.merge.targetContactId)
    assertTrue(sameStore.messages().isEmpty())

    val outboundStore = PopopxSyntheticInboxStore.inMemory()
    assertTrue(
      outboundStore.append(
        assertNotNull(
          PopopxSyntheticInboxMessage.outbound(
            contactId = 21L,
            senderMeshPublicKeyHex = hex,
            localItemId = -2L,
            messageId = "Router-OutMerge-1",
            text = "outbound",
            sentAtMs = now,
            sharedMsgId = "Wire-OutMerge-1",
          )
        )
      )
    )
    val outboundMerge = PopopxSyntheticInboxReconciler.mergeMainCopy("Router-OutMerge-1", 21L, outboundStore)
    assertFalse(outboundMerge.matched)
    assertFalse(outboundMerge.shouldRemoveSyntheticRows)
    assertFalse(outboundMerge.crossContactRetained)
    assertNull(outboundMerge.targetContactId)
    assertFalse(PopopxSyntheticInboxReconciler.mergeMainCopy("   ", 21L, outboundStore).matched)
    assertFalse(PopopxSyntheticInboxReconciler.mergeMainCopy("Missing-1", 21L, outboundStore).matched)
  }

  @Test
  fun bridgeCodecsBindAckAndCarrierCoverDualKeysAndRejectMalformed() = runBlocking {
    assertEquals("PPXBRG1_BIND:", PopopxMeshWireBinding.WIRE_PREFIX)
    val binding = assertNotNull(PopopxMeshWireBinding.of("  Router-B  ", " Wire-B "))
    assertEquals(1, binding.v)
    assertEquals("Router-B", binding.messageId)
    assertEquals("Wire-B", binding.sharedMsgId)
    val bindingText = assertNotNull(binding.encodedText())
    assertEquals("PPXBRG1_BIND:" + b64Url("""{"message_id":"Router-B","shared_msg_id":"Wire-B","v":1}"""), bindingText)
    assertEquals(binding, PopopxMeshWireBinding.decode(bindingText))
    assertEquals(
      PopopxMeshWireBinding.of("Router-Raw", "Wire-Raw"),
      PopopxMeshWireBinding.decode("PPXBRG1_BIND:" + """{"message_id":"Router-Raw","shared_msg_id":"Wire-Raw","v":1}"""),
    )
    assertNull(PopopxMeshWireBinding.of("   ", "Wire-B"))
    assertNull(PopopxMeshWireBinding.of("Router-B", "   "))
    assertNull(PopopxMeshWireBinding.of("x".repeat(129), "Wire-B"))
    assertNull(PopopxMeshWireBinding.decode("PPXBRG1_ACK:" + b64Url("""{"message_id":"Router-B","shared_msg_id":"Wire-B","v":1}""")))
    assertNull(PopopxMeshWireBinding.decode("PPXBRG1_BIND:" + b64Url("""{"message_id":"Router-B","message_id":"Router-C","shared_msg_id":"Wire-B","v":1}""")))
    assertNull(PopopxMeshWireBinding.decode("PPXBRG1_BIND:" + b64Url("""{"message_id":"Router-B","shared_msg_id":"Wire-B","v":2}""")))
    assertNull(PopopxMeshWireBinding.decode("PPXBRG1_BIND:" + b64Url("""{"message_id":"Router-B","v":1}""")))
    assertNull(PopopxMeshWireBinding.decode("PPXBRG1_BIND:" + b64Url("""{"message_id":"   ","shared_msg_id":"Wire-B","v":1}""")))
    assertNull(PopopxMeshWireBinding.decode("PPXBRG1_BIND:" + b64Url("""{"message_id":"Router-B","shared_msg_id":"Wire-B","v":1}""" + "=")))
    assertNull(PopopxMeshWireBinding.decode("PPXBRG1_BIND:" + "A".repeat(2000)))

    assertEquals("PPXBRG1_ACK:", PopopxMeshBridgeAck.WIRE_PREFIX)
    val ack = assertNotNull(PopopxMeshBridgeAck.of(" Msg-Ack-1 "))
    assertEquals("Msg-Ack-1", ack.ackedMessageId)
    val ackJson = """{"acked_message_id":"Msg-Ack-1","v":1}"""
    val ackText = assertNotNull(ack.encodedText())
    assertEquals("PPXBRG1_ACK:" + b64Url(ackJson), ackText)
    assertEquals(ack, PopopxMeshBridgeAck.decode(ackText))
    assertEquals(ack, PopopxMeshBridgeAck.decode("PPXBRG1_ACK:$ackJson"))
    assertNull(PopopxMeshBridgeAck.of("   "))
    assertNull(PopopxMeshBridgeAck.of("x".repeat(129)))
    assertNull(PopopxMeshBridgeAck.decode("PPXBRG1:" + b64Url(ackJson)))
    assertNull(PopopxMeshBridgeAck.decode("PPXBRG1_ACK:" + b64Url("""{"acked_message_id":"Msg-Ack-1","acked_message_id":"Msg-Ack-2","v":1}""")))
    assertNull(PopopxMeshBridgeAck.decode("PPXBRG1_ACK:" + b64Url("""{"acked_message_id":"Msg-Ack-1","v":2}""")))
    assertNull(PopopxMeshBridgeAck.decode("PPXBRG1_ACK:" + b64Url("""{"v":1}""")))
    assertNull(PopopxMeshBridgeAck.decode("PPXBRG1_ACK:" + b64Url("""{"acked_message_id":"   ","v":1}""")))
    assertNull(PopopxMeshBridgeAck.decode("PPXBRG1_ACK:$ackText"))
    assertNull(PopopxMeshBridgeAck.decode("PPXBRG1_ACK:" + "A".repeat(2000)))
    val canonicalPayload = b64Url(ackJson)
    val canonicalBytes = Base64.getUrlDecoder().decode(padUrl(canonicalPayload))
    val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    var nonCanonical: String? = null
    for (char in alphabet) {
      val candidate = canonicalPayload.dropLast(1) + char
      if (candidate == canonicalPayload) continue
      val decoded = runCatching { Base64.getUrlDecoder().decode(padUrl(candidate)) }.getOrNull() ?: continue
      if (decoded.contentEquals(canonicalBytes) &&
        Base64.getUrlEncoder().withoutPadding().encodeToString(decoded) != candidate
      ) {
        nonCanonical = candidate
        break
      }
    }
    assertNotNull(nonCanonical)
    assertNull(PopopxMeshBridgeAck.decode("PPXBRG1_ACK:$nonCanonical"))

    assertEquals("PPXBRG1:", PopopxMeshBridgeCarrier.WIRE_PREFIX)
    val route = PopopxMeshSMPDeliveryHeader(
      relayAddress = "smp://relay.example/q",
      recipientKey = "queue-p",
      queueID = "queue-p",
    )
    assertTrue(route.isValid)
    val fingerprint = identitySeed(120).meshPublicKeyHex
    val carrier = assertNotNull(
      PopopxMeshBridgeCarrier.of(
        messageId = "  Msg-Carrier-1  ",
        packetId = null,
        ciphertext = byteArrayOf(1, 2, 3),
        recipientMeshFingerprint = "  ${fingerprint.uppercase()}  ",
        recipientDeliveryRoute = route,
        sharedMsgId = " Wire-Shared-1 ",
      )
    )
    assertEquals("Msg-Carrier-1", carrier.messageId)
    assertEquals("Msg-Carrier-1", carrier.packetId)
    assertEquals(fingerprint, carrier.recipientMeshFingerprint)
    assertEquals(route, carrier.recipientDeliveryRoute)
    assertEquals("Wire-Shared-1", carrier.sharedMsgId)
    val carrierJson =
      """{"ciphertext":"AQID","message_id":"Msg-Carrier-1","packet_id":"Msg-Carrier-1","recipient_delivery_route":{"queue_id":"queue-p","recipient_key":"queue-p","relay_address":"smp:\/\/relay.example\/q"},"recipient_mesh_fp":"$fingerprint","shared_msg_id":"Wire-Shared-1","v":1}"""
    val carrierText = assertNotNull(carrier.encodedText())
    assertEquals("PPXBRG1:" + b64Url(carrierJson), carrierText)
    val decodedCarrier = assertNotNull(PopopxMeshBridgeCarrier.decode(carrierText))
    assertEquals(carrier, decodedCarrier)
    assertContentEquals(byteArrayOf(1, 2, 3), decodedCarrier.ciphertext)
    val noShared = assertNotNull(
      PopopxMeshBridgeCarrier.of(messageId = "Msg-NoShared", ciphertext = byteArrayOf(1))
    )
    assertNull(noShared.sharedMsgId)
    val noSharedDecoded = assertNotNull(PopopxMeshBridgeCarrier.decode(assertNotNull(noShared.encodedText())))
    assertEquals(noShared, noSharedDecoded)
    assertNull(PopopxMeshBridgeCarrier.of(messageId = "m", ciphertext = byteArrayOf(1), sharedMsgId = "   "))
    assertNull(PopopxMeshBridgeCarrier.of(messageId = "   ", ciphertext = byteArrayOf(1)))
    assertNull(PopopxMeshBridgeCarrier.of(messageId = "x".repeat(129), ciphertext = byteArrayOf(1)))
    assertNull(PopopxMeshBridgeCarrier.of(messageId = "m", ciphertext = ByteArray(0)))
    assertNotNull(PopopxMeshBridgeCarrier.of(messageId = "m", ciphertext = ByteArray(2048) { 1 }))
    assertNull(PopopxMeshBridgeCarrier.of(messageId = "m", ciphertext = ByteArray(2049) { 1 }))
    assertNull(PopopxMeshBridgeCarrier.of(messageId = "m", ciphertext = byteArrayOf(1), recipientMeshFingerprint = "zz"))
    val invalidRoute = PopopxMeshSMPDeliveryHeader(relayAddress = "not-smp", recipientKey = "key")
    assertNull(PopopxMeshBridgeCarrier.of(messageId = "m", ciphertext = byteArrayOf(1), recipientDeliveryRoute = invalidRoute))
    val noPacketJson = """{"ciphertext":"AQID","message_id":"Msg-NoPacket","v":1}"""
    val noPacket = assertNotNull(PopopxMeshBridgeCarrier.decode("PPXBRG1:" + b64Url(noPacketJson)))
    assertEquals("Msg-NoPacket", noPacket.messageId)
    assertEquals("Msg-NoPacket", noPacket.packetId)
    assertNull(noPacket.sharedMsgId)
    assertNull(noPacket.recipientMeshFingerprint)
    assertNull(noPacket.recipientDeliveryRoute)
    assertNull(PopopxMeshBridgeCarrier.decode(carrierJson))
    assertNull(PopopxMeshBridgeCarrier.decode("PPXBRG1:" + carrierJson))
    assertNull(PopopxMeshBridgeCarrier.decode("PPXBRG1:" + b64Url(noPacketJson) + "="))
    assertNull(PopopxMeshBridgeCarrier.decode("PPXBRG1:" + b64Url("""{"ciphertext":"AQID","message_id":"Msg-A","message_id":"Msg-B","v":1}""")))
    assertNull(PopopxMeshBridgeCarrier.decode("PPXBRG1:" + b64Url("""{"ciphertext":"AQID","message_id":"Msg-A","v":2}""")))
    assertNull(PopopxMeshBridgeCarrier.decode("PPXBRG1:" + b64Url("""{"message_id":"Msg-A","v":1}""")))
    assertNull(PopopxMeshBridgeCarrier.decode("PPXBRG1:" + b64Url("""{"ciphertext":"","message_id":"Msg-A","v":1}""")))
    assertNull(PopopxMeshBridgeCarrier.decode("PPXBRG1:" + b64Url("""{"ciphertext":"AQI","message_id":"Msg-A","v":1}""")))
    assertNull(PopopxMeshBridgeCarrier.decode("PPXBRG1:" + b64Url("""{"ciphertext":"AQID","message_id":"Msg-A","shared_msg_id":"   ","v":1}""")))
    assertNull(PopopxMeshBridgeCarrier.decode("PPXBRG1:" + b64Url("""{"ciphertext":"${Base64.getEncoder().encodeToString(ByteArray(2049) { 1 })}","message_id":"Msg-A","v":1}""")))
    assertNull(PopopxMeshBridgeCarrier.decode("PPXBRG1:" + b64Url("""{"ciphertext":"AQID","message_id":"Msg-A","recipient_delivery_route":{"recipient_key":"k","relay_address":"not-smp"},"v":1}""")))
    assertNull(PopopxMeshBridgeCarrier.decode("PPXBRG1:" + b64Url("""{"ciphertext":"AQID","message_id":"Msg-A","recipient_mesh_fp":"zz","v":1}""")))
    assertNull(PopopxMeshBridgeCarrier.decode("PPXBRG1:" + "A".repeat(9000)))

    val envelope = PopopxMeshBridgeEnvelope(
      messageId = "Envelope-1",
      smpHeader = route,
      ciphertext = byteArrayOf(9, 8, 7),
      recipientMeshFingerprint = fingerprint,
      sharedMsgId = "Wire-Env-1",
    )
    val encodedEnvelope = assertNotNull(PopopxMeshBridgeCodec.encode(envelope))
    val decodedEnvelope = assertNotNull(PopopxMeshBridgeCodec.decode(encodedEnvelope))
    assertEquals(envelope, decodedEnvelope)
    assertEquals("Wire-Env-1", decodedEnvelope.sharedMsgId)
    val carrierFromEnvelope = assertNotNull(PopopxMeshBridgeCarrier.of(decodedEnvelope))
    assertEquals("Wire-Env-1", carrierFromEnvelope.sharedMsgId)
    assertEquals(envelope.messageId, carrierFromEnvelope.messageId)

    assertEquals("PPXREV1:", PopopxReverseMeshBridgeWire.CARRIER_PREFIX)
    val reverse = PopopxReverseCarrier(
      beaconId = "beacon-carrier-1",
      messageId = "Msg-Reverse-1",
      packetId = "Pkt-Reverse-1",
      ciphertext = byteArrayOf(4, 5, 6),
      sharedMsgId = "Wire-Reverse-1",
    )
    val reverseJson =
      """{"beacon_id":"beacon-carrier-1","ciphertext":"BAUG","message_id":"Msg-Reverse-1","packet_id":"Pkt-Reverse-1","shared_msg_id":"Wire-Reverse-1","v":1}"""
    val reverseText = assertNotNull(PopopxReverseMeshBridgeCodec.encodeCarrier(reverse))
    assertEquals(PopopxReverseMeshBridgeWire.CARRIER_PREFIX + b64Url(reverseJson), reverseText)
    assertEquals(reverse, PopopxReverseMeshBridgeCodec.decodeCarrier(reverseText))
    val reverseNoShared = PopopxReverseCarrier(
      beaconId = "beacon-carrier-2",
      messageId = "Msg-Reverse-2",
      packetId = "Msg-Reverse-2",
      ciphertext = byteArrayOf(7),
    )
    val reverseNoSharedDecoded = assertNotNull(
      PopopxReverseMeshBridgeCodec.decodeCarrier(assertNotNull(PopopxReverseMeshBridgeCodec.encodeCarrier(reverseNoShared)))
    )
    assertEquals(reverseNoShared, reverseNoSharedDecoded)
    assertNull(reverseNoSharedDecoded.sharedMsgId)
    val rawReverseJson = """{"beacon_id":"beacon-raw-1","ciphertext":"AQ==","message_id":"Msg-Reverse-Raw-1","v":1}"""
    val rawReverse = assertNotNull(
      PopopxReverseMeshBridgeCodec.decodeCarrier(PopopxReverseMeshBridgeWire.CARRIER_PREFIX + b64Url(rawReverseJson))
    )
    assertEquals("beacon-raw-1", rawReverse.beaconId)
    assertEquals("Msg-Reverse-Raw-1", rawReverse.messageId)
    assertEquals("Msg-Reverse-Raw-1", rawReverse.packetId)
    assertNull(rawReverse.sharedMsgId)
    assertContentEquals(byteArrayOf(1), rawReverse.ciphertext)
    fun reverseCarrier(
      beaconId: String = "beacon-carrier-1",
      messageId: String = "Msg-Reverse-1",
      ciphertext: ByteArray = byteArrayOf(1),
      sharedMsgId: String? = null,
      v: Int = 1,
    ): PopopxReverseCarrier =
      PopopxReverseCarrier(
        v = v,
        beaconId = beaconId,
        messageId = messageId,
        packetId = messageId,
        ciphertext = ciphertext,
        sharedMsgId = sharedMsgId,
      )
    assertNull(PopopxReverseMeshBridgeCodec.encodeCarrier(reverseCarrier(sharedMsgId = "   ")))
    assertNull(PopopxReverseMeshBridgeCodec.encodeCarrier(reverseCarrier(ciphertext = ByteArray(0))))
    assertNull(PopopxReverseMeshBridgeCodec.encodeCarrier(reverseCarrier(ciphertext = ByteArray(4097) { 1 })))
    assertNull(PopopxReverseMeshBridgeCodec.encodeCarrier(reverseCarrier(v = 2)))
    assertNull(PopopxReverseMeshBridgeCodec.encodeCarrier(reverseCarrier(beaconId = "short")))
    assertNull(PopopxReverseMeshBridgeCodec.encodeCarrier(reverseCarrier(messageId = "")))
    assertNull(PopopxReverseMeshBridgeCodec.decodeCarrier("PPXBRG1:" + b64Url(reverseJson)))
    assertNull(PopopxReverseMeshBridgeCodec.decodeCarrier(reverseJson))
    assertNull(PopopxReverseMeshBridgeCodec.decodeCarrier(reverseText + "="))
    assertNull(PopopxReverseMeshBridgeCodec.decodeCarrier(PopopxReverseMeshBridgeWire.CARRIER_PREFIX + "e30"))
    assertNull(PopopxReverseMeshBridgeCodec.decodeCarrier(
      PopopxReverseMeshBridgeWire.CARRIER_PREFIX + b64Url(
        """{"beacon_id":"beacon-carrier-1","beacon_id":"beacon-carrier-2","ciphertext":"AQID","message_id":"Msg-Reverse-1","v":1}"""
      )
    ))
    assertNull(PopopxReverseMeshBridgeCodec.decodeCarrier(
      PopopxReverseMeshBridgeWire.CARRIER_PREFIX + b64Url(
        """{"beacon_id":"beacon-carrier-1","ciphertext":"AQID","message_id":"Msg-Reverse-1","v":2}"""
      )
    ))
    assertNull(PopopxReverseMeshBridgeCodec.decodeCarrier(
      PopopxReverseMeshBridgeWire.CARRIER_PREFIX + b64Url(
        """{"beacon_id":"short","ciphertext":"AQID","message_id":"Msg-Reverse-1","v":1}"""
      )
    ))
    assertNull(PopopxReverseMeshBridgeCodec.decodeCarrier(
      PopopxReverseMeshBridgeWire.CARRIER_PREFIX + b64Url(
        """{"beacon_id":"beacon-carrier-1","ciphertext":"BAU","message_id":"Msg-Reverse-1","v":1}"""
      )
    ))
    assertNull(PopopxReverseMeshBridgeCodec.decodeCarrier(
      PopopxReverseMeshBridgeWire.CARRIER_PREFIX + b64Url(
        """{"beacon_id":"beacon-carrier-1","ciphertext":"AQID","message_id":"Msg-Reverse-1","shared_msg_id":"   ","v":1}"""
      )
    ))

    val sends = mutableListOf<Pair<Long, String>>()
    val deletes = mutableListOf<Pair<Long, List<Long>>>()
    val delivery = PopopxMeshBridgeProductionDelivery(
      enabled = { false },
      online = { false },
      contacts = { emptyList() },
      sendCarrier = { contactId, text ->
        sends += contactId to text
        listOf(501L)
      },
      deleteInternal = { contactId, ids ->
        deletes += contactId to ids
        true
      },
    )
    assertTrue(delivery.sendRouterWireBinding("Router-Bind-1", "Wire-Bind-1", 500L))
    val (sentContact, sentText) = sends.single()
    assertEquals(500L, sentContact)
    assertTrue(sentText.startsWith(PopopxMeshWireBinding.WIRE_PREFIX))
    val sentBinding = assertNotNull(PopopxMeshWireBinding.decode(sentText))
    assertEquals("Router-Bind-1", sentBinding.messageId)
    assertEquals("Wire-Bind-1", sentBinding.sharedMsgId)
    assertEquals(500L to listOf(501L), deletes.single())
    sends.clear()
    deletes.clear()
    assertFalse(delivery.sendRouterWireBinding("Router-Bind-2", "Wire-Bind-2", 0L))
    assertFalse(delivery.sendRouterWireBinding("   ", "Wire-Bind-2", 500L))
    assertFalse(delivery.sendRouterWireBinding("Router-Bind-2", "   ", 500L))
    assertFalse(delivery.sendRouterWireBinding("x".repeat(129), "Wire-Bind-2", 500L))
    assertTrue(sends.isEmpty())
    assertTrue(deletes.isEmpty())

    val failingSend = PopopxMeshBridgeProductionDelivery(
      enabled = { true },
      online = { true },
      contacts = { emptyList() },
      sendCarrier = { _, _ -> error("send boom") },
      deleteInternal = { _, _ -> true },
    )
    assertFalse(failingSend.sendRouterWireBinding("Router-Bind-3", "Wire-Bind-3", 500L))
    val emptySend = PopopxMeshBridgeProductionDelivery(
      enabled = { true },
      online = { true },
      contacts = { emptyList() },
      sendCarrier = { _, _ -> emptyList() },
      deleteInternal = { _, _ -> true },
    )
    assertFalse(emptySend.sendRouterWireBinding("Router-Bind-3", "Wire-Bind-3", 500L))
    var deleteCalls = 0
    val deleteFalse = PopopxMeshBridgeProductionDelivery(
      enabled = { false },
      online = { false },
      contacts = { emptyList() },
      sendCarrier = { _, _ -> listOf(88L) },
      deleteInternal = { _, _ ->
        deleteCalls += 1
        false
      },
    )
    assertTrue(deleteFalse.sendRouterWireBinding("Router-Bind-4", "Wire-Bind-4", 500L))
    assertEquals(1, deleteCalls)
    val deleteThrows = PopopxMeshBridgeProductionDelivery(
      enabled = { true },
      online = { true },
      contacts = { emptyList() },
      sendCarrier = { _, _ -> listOf(88L) },
      deleteInternal = { _, _ -> error("delete boom") },
    )
    assertTrue(deleteThrows.sendRouterWireBinding("Router-Bind-5", "Wire-Bind-5", 500L))

    var sendCancelled = false
    val cancellingSend = PopopxMeshBridgeProductionDelivery(
      enabled = { true },
      online = { true },
      contacts = { emptyList() },
      sendCarrier = { _, _ -> throw kotlinx.coroutines.CancellationException("send cancel") },
      deleteInternal = { _, _ -> true },
    )
    try {
      cancellingSend.sendRouterWireBinding("Router-Bind-6", "Wire-Bind-6", 500L)
    } catch (e: kotlinx.coroutines.CancellationException) {
      sendCancelled = true
    }
    assertTrue(sendCancelled)
    var deleteCancelled = false
    val cancellingDelete = PopopxMeshBridgeProductionDelivery(
      enabled = { true },
      online = { true },
      contacts = { emptyList() },
      sendCarrier = { _, _ -> listOf(99L) },
      deleteInternal = { _, _ -> throw kotlinx.coroutines.CancellationException("delete cancel") },
    )
    try {
      cancellingDelete.sendRouterWireBinding("Router-Bind-7", "Wire-Bind-7", 500L)
    } catch (e: kotlinx.coroutines.CancellationException) {
      deleteCancelled = true
    }
    assertTrue(deleteCancelled)
  }

  @Test
  fun relayLedgersPersistNormalizeEvictAndReset() {
    assertEquals("relay_sent_ids.json", PopopxMeshRelaySentLedger.FILE_NAME)
    assertEquals("relay_contacts.json", PopopxMeshRelayContactsStore.FILE_NAME)
    val tempDir = Files.createTempDirectory("popopx-relay-ledgers").toFile()
    try {
      val sentFile = File(tempDir, PopopxMeshRelaySentLedger.FILE_NAME)
      val sent = PopopxMeshRelaySentLedger(fileURL = sentFile, persists = true, maxCount = 2)
      assertTrue(sent.mark("  Relay-Sent-1 "))
      assertTrue(sent.contains("relay-sent-1"))
      assertTrue(sent.contains("RELAY-SENT-1"))
      assertFalse(sent.mark("RELAY-SENT-1"))
      assertTrue(sent.mark("Relay-Sent-2"))
      assertFalse(sent.mark("   "))
      assertFalse(sent.contains("   "))
      assertEquals(2, sent.count())
      val rawSent = sentFile.readText()
      assertTrue(rawSent.contains("\"schemaVersion\":1"))
      assertTrue(rawSent.contains("\"messageIds\""))
      assertTrue(rawSent.contains("\"relay-sent-1\""))
      assertTrue(sent.mark("Relay-Sent-3"))
      assertEquals(2, sent.count())
      assertFalse(sent.contains("relay-sent-1"))
      assertTrue(sent.contains("relay-sent-2"))
      assertTrue(sent.contains("relay-sent-3"))
      assertEquals(listOf("relay-sent-2", "relay-sent-3"), sent.all())
      val reopenedSent = PopopxMeshRelaySentLedger(fileURL = sentFile, persists = true, maxCount = 2)
      assertEquals(listOf("relay-sent-2", "relay-sent-3"), reopenedSent.all())
      assertTrue(reopenedSent.remove(" RELAY-SENT-2 "))
      assertFalse(reopenedSent.remove("RELAY-SENT-2"))
      assertFalse(reopenedSent.contains("relay-sent-2"))
      assertTrue(reopenedSent.clear())
      assertEquals(0, reopenedSent.count())
      val clearedSent = PopopxMeshRelaySentLedger(fileURL = sentFile, persists = true)
      assertEquals(0, clearedSent.count())
      assertTrue(clearedSent.mark("Relay-Sent-4"))
      assertTrue(clearedSent.reset())
      assertFalse(sentFile.exists())
      assertEquals(0, clearedSent.count())
      assertFalse(clearedSent.contains("relay-sent-4"))
      val memSent = PopopxMeshRelaySentLedger.inMemory(maxCount = 2)
      assertTrue(memSent.mark("Mem-1"))
      assertFalse(memSent.mark("mem-1"))
      assertTrue(memSent.mark("Mem-2"))
      assertTrue(memSent.mark("Mem-3"))
      assertEquals(listOf("mem-2", "mem-3"), memSent.all())

      val contactsFile = File(tempDir, PopopxMeshRelayContactsStore.FILE_NAME)
      val contacts = PopopxMeshRelayContactsStore(fileURL = contactsFile, persists = true, maxCount = 1)
      assertFalse(contacts.mark(0L))
      assertFalse(contacts.mark(-1L))
      assertTrue(contacts.mark(501L))
      assertFalse(contacts.mark(501L))
      assertTrue(contacts.isRelayContact(501L))
      assertTrue(contacts.mark(502L))
      assertFalse(contacts.isRelayContact(501L))
      assertTrue(contacts.isRelayContact(502L))
      assertEquals(listOf(502L), contacts.all())
      val rawContacts = contactsFile.readText()
      assertTrue(rawContacts.contains("\"schemaVersion\":1"))
      assertTrue(rawContacts.contains("\"contactIds\""))
      assertTrue(rawContacts.contains("502"))
      val reopenedContacts = PopopxMeshRelayContactsStore(fileURL = contactsFile, persists = true, maxCount = 1)
      assertEquals(listOf(502L), reopenedContacts.all())
      assertTrue(reopenedContacts.remove(502L))
      assertFalse(reopenedContacts.remove(502L))
      assertFalse(reopenedContacts.isRelayContact(502L))
      assertTrue(reopenedContacts.mark(503L))
      assertTrue(reopenedContacts.clear())
      assertEquals(0, reopenedContacts.count())
      val clearedContacts = PopopxMeshRelayContactsStore(fileURL = contactsFile, persists = true)
      assertEquals(0, clearedContacts.count())
      assertTrue(clearedContacts.mark(504L))
      assertTrue(clearedContacts.reset())
      assertFalse(contactsFile.exists())
      assertEquals(0, clearedContacts.count())
      val memContacts = PopopxMeshRelayContactsStore.inMemory()
      assertTrue(memContacts.mark(601L))
      assertFalse(memContacts.mark(601L))
      assertTrue(memContacts.isRelayContact(601L))
      assertTrue(memContacts.remove(601L))
      assertFalse(memContacts.isRelayContact(601L))
    } finally {
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun incomingChatsJournalAndStatusCoverDualKeysAndBeaconExpiry() {
    PopopxBridgeIncomingChats.reset()
    try {
      val now = 1_800_000_000_000L
      val hex = identitySeed(157).meshPublicKeyHex
      val contactId = PopopxBridgeIncomingChats.contactIdFor(hex)
      val registered = assertNotNull(PopopxBridgeIncomingChats.register(hex.uppercase()))
      assertEquals(contactId, registered)
      assertEquals(hex, PopopxBridgeIncomingChats.senderHex(contactId))
      assertTrue(PopopxBridgeIncomingChats.isBridgeIncoming(contactId))
      assertFalse(PopopxBridgeIncomingChats.isBridgeIncoming(0L))
      assertNull(PopopxBridgeIncomingChats.register("not-hex"))
      assertNull(PopopxBridgeIncomingChats.status(0L, now))
      assertNull(PopopxBridgeIncomingChats.status(77_777L, now))
      assertEquals(PopopxBridgeIncomingStatus.AwaitingBeacon, PopopxBridgeIncomingChats.status(contactId, now))
      PopopxBridgeIncomingChats.recordReplyBeacon(contactId, 0L)
      PopopxBridgeIncomingChats.recordReplyBeacon(0L, 5_000L)
      assertNull(PopopxBridgeIncomingChats.replyBeaconExpiresAt(contactId))
      PopopxBridgeIncomingChats.recordReplyBeacon(contactId, 5_000L)
      assertEquals(5_000L, PopopxBridgeIncomingChats.replyBeaconExpiresAt(contactId))
      PopopxBridgeIncomingChats.recordReplyBeacon(contactId, 4_000L)
      assertEquals(5_000L, PopopxBridgeIncomingChats.replyBeaconExpiresAt(contactId))
      assertEquals(PopopxBridgeIncomingStatus.RelayReachable, PopopxBridgeIncomingChats.status(contactId, 4_999L))
      assertEquals(PopopxBridgeIncomingStatus.BeaconExpired, PopopxBridgeIncomingChats.status(contactId, 5_000L))
      PopopxBridgeIncomingChats.recordReplyBeacon(contactId, 6_000L)
      assertEquals(PopopxBridgeIncomingStatus.RelayReachable, PopopxBridgeIncomingChats.status(contactId, 5_000L))

      PopopxBridgeIncomingChats.recordRelayContact(300L, 0L)
      assertNull(PopopxBridgeIncomingChats.relayContact(300L))
      PopopxBridgeIncomingChats.recordRelayContact(300L, 20L, "beacon-rel-1")
      assertEquals(20L, PopopxBridgeIncomingChats.relayContact(300L))
      assertEquals(20L, PopopxBridgeIncomingChats.relayContactForBeacon("beacon-rel-1"))
      PopopxBridgeIncomingChats.recordRelayContact(300L, 21L, "beacon-rel-2")
      assertEquals(21L, PopopxBridgeIncomingChats.relayContact(300L))
      assertEquals(21L, PopopxBridgeIncomingChats.relayContactForBeacon("beacon-rel-1"))
      assertNull(PopopxBridgeIncomingChats.relayContactForBeacon("missing"))

      val item1 = PopopxDirectMeshChat.receivedItem(
        "first",
        "Router-Item-1",
        itemId = 9301L,
        timestampMillis = 1_000L,
      )
      PopopxBridgeIncomingChats.recordItem(0L, item1)
      assertTrue(PopopxBridgeIncomingChats.items(0L).isEmpty())
      PopopxBridgeIncomingChats.recordItem(400L, item1)
      PopopxBridgeIncomingChats.recordItem(400L, item1.copy(meta = item1.meta.copy(itemText = "updated")))
      assertEquals(1, PopopxBridgeIncomingChats.items(400L).size)
      assertEquals("updated", PopopxBridgeIncomingChats.items(400L).single().meta.itemText)

      val sent1 = PopopxDirectMeshChat.sentItem(
        text = "hello",
        messageId = "Router-Upd-1",
        itemId = 9401L,
        timestampMillis = 1_000L,
        status = CIStatus.SndSent(SndCIStatusProgress.Complete),
      ).let { item -> item.copy(meta = item.meta.copy(itemSharedMsgId = "Wire-Upd-1")) }
      val sent2 = PopopxDirectMeshChat.sentItem(
        text = "second",
        messageId = "Router-Upd-2",
        itemId = 9402L,
        timestampMillis = 1_100L,
        status = CIStatus.SndSent(SndCIStatusProgress.Complete),
      ).let { item -> item.copy(meta = item.meta.copy(itemSharedMsgId = "Wire-Upd-2")) }
      val inbound3 = PopopxDirectMeshChat.receivedItem(
        text = "inbound",
        messageId = "Router-Upd-3",
        itemId = 9403L,
        timestampMillis = 1_200L,
      ).let { item -> item.copy(meta = item.meta.copy(itemSharedMsgId = "Wire-Upd-3")) }
      PopopxBridgeIncomingChats.recordItem(500L, sent1)
      PopopxBridgeIncomingChats.recordItem(500L, sent2)
      PopopxBridgeIncomingChats.recordItem(500L, inbound3)
      val updated1 = assertNotNull(
        PopopxBridgeIncomingChats.updateSentMessageStatus(
          500L,
          " wire-upd-1 ",
          CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete),
        )
      )
      assertEquals(MsgReceiptStatus.Ok, assertIs<CIStatus.SndRcvd>(updated1.meta.itemStatus).msgRcptStatus)
      assertEquals(
        updated1,
        PopopxBridgeIncomingChats.items(500L).first { it.id == 9401L },
      )
      val updated2 = assertNotNull(
        PopopxBridgeIncomingChats.updateSentMessageStatus(
          500L,
          "ROUTER-UPD-2",
          CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete),
        )
      )
      assertIs<CIStatus.SndRcvd>(updated2.meta.itemStatus)
      assertNull(PopopxBridgeIncomingChats.updateSentMessageStatus(0L, "Router-Upd-1", CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete)))
      assertNull(PopopxBridgeIncomingChats.updateSentMessageStatus(501L, "Router-Upd-1", CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete)))
      assertNull(PopopxBridgeIncomingChats.updateSentMessageStatus(500L, "   ", CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete)))
      assertNull(PopopxBridgeIncomingChats.updateSentMessageStatus(500L, "Wire-Upd-3", CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete)))
      assertNull(PopopxBridgeIncomingChats.updateSentMessageStatus(500L, "missing", CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete)))

      val store = PopopxSyntheticInboxStore.inMemory()
      val outbound = PopopxDirectMeshChat.sentItem(
        text = "reply hello",
        messageId = "Router-Out-1",
        itemId = 9201L,
        timestampMillis = 1_800L,
        status = CIStatus.SndSent(SndCIStatusProgress.Complete),
      ).let { item -> item.copy(meta = item.meta.copy(itemSharedMsgId = "Wire-Out-1")) }
      assertTrue(PopopxBridgeIncomingChats.journalOutbound(contactId, outbound, store))
      val stored = assertNotNull(store.message("Router-Out-1"))
      assertEquals("router-out-1", stored.messageId)
      assertEquals("Wire-Out-1", stored.sharedMsgId)
      assertEquals(contactId, stored.routedContactId)
      assertEquals("reply hello", stored.text)
      assertEquals(1_800L, stored.receivedAtMs)
      assertEquals(hex, stored.senderMeshPublicKeyHex)
      assertEquals(9201L, stored.localItemId)
      assertTrue(stored.isOutbound)
      assertEquals(PopopxSyntheticInboxMessage.OUTBOUND_SENT, stored.outboundStatus)
      assertNotNull(store.messageMatching("Wire-Out-1"))
      assertNull(store.message("Wire-Out-1"))
      val storedItem = stored.toChatItem()
      assertIs<CIDirection.DirectSnd>(storedItem.chatDir)
      val storedStatus = assertIs<CIStatus.SndSent>(storedItem.meta.itemStatus)
      assertEquals(SndCIStatusProgress.Complete, storedStatus.sndProgress)
      assertTrue(PopopxBridgeIncomingChats.journalOutbound(contactId, outbound, store))
      assertEquals(1, store.messages().size)

      val delivered = PopopxDirectMeshChat.sentItem(
        text = "delivered reply",
        messageId = "Router-Out-2",
        itemId = 9202L,
        timestampMillis = 1_900L,
        status = CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete),
      ).let { item -> item.copy(meta = item.meta.copy(itemSharedMsgId = "Wire-Out-2")) }
      assertTrue(PopopxBridgeIncomingChats.journalOutbound(contactId, delivered, store))
      val deliveredEntry = assertNotNull(store.message("Router-Out-2"))
      assertEquals(PopopxSyntheticInboxMessage.OUTBOUND_DELIVERED, deliveredEntry.outboundStatus)
      val deliveredItemStatus = assertIs<CIStatus.SndRcvd>(deliveredEntry.toChatItem().meta.itemStatus)
      assertEquals(MsgReceiptStatus.Ok, deliveredItemStatus.msgRcptStatus)
      val inbound = PopopxDirectMeshChat.receivedItem(
        text = "not outbound",
        messageId = "Router-Out-3",
        itemId = 9203L,
        timestampMillis = 1_950L,
      ).let { item -> item.copy(meta = item.meta.copy(itemSharedMsgId = "Wire-Out-3")) }
      assertFalse(PopopxBridgeIncomingChats.journalOutbound(contactId, inbound, store))
      assertFalse(PopopxBridgeIncomingChats.journalOutbound(0L, outbound, store))
      assertFalse(PopopxBridgeIncomingChats.journalOutbound(999L, outbound, store))
      val noIds = PopopxDirectMeshChat.sentItem(
        text = "no ids",
        messageId = "Router-Out-4",
        itemId = 9204L,
        timestampMillis = 2_000L,
      ).let { item -> item.copy(meta = item.meta.copy(msgUuid = null, itemSharedMsgId = null)) }
      assertFalse(PopopxBridgeIncomingChats.journalOutbound(contactId, noIds, store))

      PopopxBridgeIncomingChats.reset()
      PopopxBridgeIncomingChats.markRelayed(" Relay-Dup-1 ")
      assertTrue(PopopxBridgeIncomingChats.isRelayed("RELAY-DUP-1"))
      assertFalse(PopopxBridgeIncomingChats.isRelayed(null))
      assertFalse(PopopxBridgeIncomingChats.isRelayed("   "))
      PopopxBridgeIncomingChats.markRelayed("RELAY-DUP-1")
      assertEquals(setOf("relay-dup-1"), PopopxBridgeIncomingChats.relayedMessageIds())
      for (i in 0 until 1024) {
        PopopxBridgeIncomingChats.markRelayed("relay-$i")
      }
      PopopxBridgeIncomingChats.markRelayed("EVICT-0")
      assertEquals(1024, PopopxBridgeIncomingChats.relayedMessageIds().size)
      assertFalse(PopopxBridgeIncomingChats.isRelayed("relay-0"))
      assertTrue(PopopxBridgeIncomingChats.isRelayed("relay-1"))
      assertTrue(PopopxBridgeIncomingChats.isRelayed("relay-1023"))
      assertTrue(PopopxBridgeIncomingChats.isRelayed("evict-0"))
    } finally {
      PopopxBridgeIncomingChats.reset()
    }
  }

  @Test
  fun offlineQueueBridgedUpliftRetainedAcrossMarkBleSentAndPersist() {
    val baseNow = 1_800_000_000_000L
    val tempDir = Files.createTempDirectory("popopx-offline-uplift").toFile()
    try {
      val file = File(tempDir, PopopxOfflineQueue.FILE_NAME)
      val queue = PopopxOfflineQueue(fileURL = file)
      val upgraded = PopopxOfflineQueueEntry(
        messageId = "Router-Queue-1",
        contactId = 12L,
        text = "upgraded bridged",
        localItemId = -801L,
        createdAtMs = baseNow,
        phase = PopopxOfflinePhase.QUEUED,
        bleDelivered = false,
        pendingSmp = true,
        bridgedUplift = true,
      )
      assertTrue(queue.append(upgraded, baseNow))
      assertTrue(queue.pendingSmpEntries(baseNow).any { it.messageId == "Router-Queue-1" })
      assertTrue(queue.markBleSent("Router-Queue-1", nowMs = baseNow + 10L))
      val afterSend = assertNotNull(queue.entry("Router-Queue-1"))
      assertEquals(PopopxOfflinePhase.SENT, afterSend.phase)
      assertTrue(afterSend.bleDelivered)
      assertFalse(afterSend.pendingSmp)
      assertTrue(afterSend.bridgedUplift)
      assertEquals(baseNow + 10L, afterSend.updatedAtMs)
      assertFalse(queue.markBleSent("Router-Queue-1", nowMs = baseNow + 20L))
      assertTrue(queue.pendingSmpEntries(baseNow + 60_000L).isEmpty())

      val plain = PopopxOfflineQueueEntry(
        messageId = "Router-Queue-2",
        contactId = 12L,
        text = "plain",
        localItemId = -802L,
        createdAtMs = baseNow,
        bridgedUplift = false,
      )
      assertTrue(queue.append(plain, baseNow))
      assertTrue(queue.markBridgedUplift("Router-Queue-2", nowMs = baseNow + 30L))
      assertFalse(queue.markBridgedUplift("Router-Queue-2", nowMs = baseNow + 40L))
      val afterUplift = assertNotNull(queue.entry("Router-Queue-2"))
      assertTrue(afterUplift.bridgedUplift)
      assertEquals(PopopxOfflinePhase.QUEUED, afterUplift.phase)
      assertEquals(baseNow + 30L, afterUplift.updatedAtMs)

      val reopened = PopopxOfflineQueue(fileURL = file)
      val reopenedUpgraded = assertNotNull(reopened.entry("Router-Queue-1"))
      assertEquals(PopopxOfflinePhase.SENT, reopenedUpgraded.phase)
      assertTrue(reopenedUpgraded.bleDelivered)
      assertFalse(reopenedUpgraded.pendingSmp)
      assertTrue(reopenedUpgraded.bridgedUplift)
      val reopenedPlain = assertNotNull(reopened.entry("Router-Queue-2"))
      assertEquals(PopopxOfflinePhase.QUEUED, reopenedPlain.phase)
      assertTrue(reopenedPlain.pendingSmp)
      assertTrue(reopenedPlain.bridgedUplift)
      assertTrue(reopened.markBleSent("Router-Queue-2", nowMs = baseNow + 50L))
      val afterPlainSend = assertNotNull(reopened.entry("Router-Queue-2"))
      assertEquals(PopopxOfflinePhase.SENT, afterPlainSend.phase)
      assertTrue(afterPlainSend.bleDelivered)
      assertFalse(afterPlainSend.pendingSmp)
      assertTrue(afterPlainSend.bridgedUplift)
    } finally {
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun relayStatusHelpersRescueErrorsOnlyForRelayedIds() {
    PopopxDirectMeshBridgeAck.clear()
    PopopxBridgeRelaySource.clear()
    try {
      PopopxDirectMeshBridgeAck.mark("Bridged-Raw-1")
      val bridgedMeta = CIMeta.getSample(
        id = 1L,
        ts = Instant.fromEpochMilliseconds(1L),
        text = "bridged",
        msgUuid = " Bridged-Raw-1 ",
        itemSharedMsgId = "Dup-Key",
      )
      assertEquals(listOf("Bridged-Raw-1", "Dup-Key"), popopxMessageKeys(bridgedMeta))
      assertTrue(popopxIsBridged(bridgedMeta))
      assertFalse(popopxIsBridged(bridgedMeta, bridgedIds = emptySet()))
      val dupMeta = CIMeta.getSample(
        id = 2L,
        ts = Instant.fromEpochMilliseconds(1L),
        text = "dup",
        msgUuid = "  Dup-1  ",
        itemSharedMsgId = "Dup-1",
      )
      assertEquals(listOf("Dup-1"), popopxMessageKeys(dupMeta))
      val blankMeta = CIMeta.getSample(
        id = 3L,
        ts = Instant.fromEpochMilliseconds(1L),
        text = "blank",
        msgUuid = "   ",
        itemSharedMsgId = "  ",
      )
      assertTrue(popopxMessageKeys(blankMeta).isEmpty())

      PopopxBridgeRelaySource.mark("Relayed-Raw-1")
      val emptyLedger = PopopxMeshRelaySentLedger.inMemory()
      val sourceMeta = CIMeta.getSample(
        id = 4L,
        ts = Instant.fromEpochMilliseconds(1L),
        text = "relayed source",
        msgUuid = "Relayed-Raw-1",
      )
      assertTrue(popopxIsRelayed(sourceMeta, relayedIds = PopopxBridgeRelaySource.state.value, ledger = emptyLedger))
      assertFalse(popopxIsRelayed(sourceMeta, relayedIds = emptySet(), ledger = emptyLedger))
      assertFalse(popopxIsRelayed(sourceMeta, relayedIds = setOf("relayed-raw-1"), ledger = emptyLedger))

      val ledger = PopopxMeshRelaySentLedger.inMemory()
      assertTrue(ledger.mark("Ledger-Msg-1"))
      val ledgerMeta = CIMeta.getSample(
        id = 5L,
        ts = Instant.fromEpochMilliseconds(1L),
        text = "relayed ledger",
        msgUuid = "  Ledger-Msg-1  ",
      )
      assertTrue(popopxIsRelayed(ledgerMeta, relayedIds = emptySet(), ledger = ledger))
      assertFalse(popopxIsRelayed(ledgerMeta, relayedIds = emptySet(), ledger = PopopxMeshRelaySentLedger.inMemory()))

      val errorStatus = CIStatus.CISSndError(SndError.Other("boom"))
      val errorMeta = CIMeta.getSample(
        id = 6L,
        ts = Instant.fromEpochMilliseconds(1L),
        text = "error",
        status = errorStatus,
        msgUuid = "Router-Err-1",
        itemSharedMsgId = "Wire-Err-1",
      )
      val rescued = assertIs<CIStatus.SndSent>(popopxEffectiveStatus(errorMeta, true))
      assertEquals(SndCIStatusProgress.Complete, rescued.sndProgress)
      assertTrue(popopxEffectiveStatus(errorMeta, false) === errorStatus)

      val authStatus = CIStatus.SndErrorAuth()
      val authMeta = errorMeta.copy(itemStatus = authStatus)
      val rescuedAuth = assertIs<CIStatus.SndSent>(popopxEffectiveStatus(authMeta, true))
      assertEquals(SndCIStatusProgress.Complete, rescuedAuth.sndProgress)
      assertTrue(popopxEffectiveStatus(authMeta, false) === authStatus)

      val warningStatus = CIStatus.SndWarning(SndError.Other("warn"))
      assertTrue(popopxEffectiveStatus(errorMeta.copy(itemStatus = warningStatus), true) === warningStatus)
      val partialStatus = CIStatus.SndSent(SndCIStatusProgress.Partial)
      assertTrue(popopxEffectiveStatus(errorMeta.copy(itemStatus = partialStatus), true) === partialStatus)
      val newStatus = CIStatus.SndNew()
      assertTrue(popopxEffectiveStatus(errorMeta.copy(itemStatus = newStatus), true) === newStatus)
      val rcvStatus = CIStatus.RcvNew()
      assertTrue(popopxEffectiveStatus(errorMeta.copy(itemStatus = rcvStatus), true) === rcvStatus)
    } finally {
      PopopxDirectMeshBridgeAck.clear()
      PopopxBridgeRelaySource.clear()
    }
  }

  @Test
  fun syntheticUnreadCleanupDecrementsLocalAndGlobalCounters() = runBlocking {
    val previousChatId = chatModel.chatId.value
    val previousChats = chatModel.chatsContext.chats.value.toList()
    val previousItems = chatModel.chatsContext.chatItems.value.toList()
    val previousCurrentUser = chatModel.currentUser.value
    val previousUsers = chatModel.users.toList()
    try {
      val user = User.sampleData.copy(userId = 77L, remoteHostId = null)
      val contact = Contact.sampleData.copy(
        contactId = 4242L,
        localDisplayName = "buddy",
        profile = LocalProfile.sampleData.copy(
          profileId = 4242L,
          displayName = "buddy",
          fullName = "Buddy",
        ),
      )
      val chatInfo = ChatInfo.Direct(contact)
      val chat = Chat(remoteHostId = null, chatInfo = chatInfo, chatItems = emptyList())
      val positive = PopopxDirectMeshChat.receivedItem(
        text = "positive",
        messageId = "positive-unread-1",
        itemId = 12345L,
        timestampMillis = 2_000L,
        status = CIStatus.RcvRead(),
      )
      val synthetic = PopopxSyntheticInboxMessage(
        localItemId = -9101L,
        sharedMsgId = "Wire-Unread-1",
        text = "synthetic unread",
        routedContactId = 4242L,
        receivedAtMs = 1_000L,
        senderMeshPublicKeyHex = identitySeed(131).meshPublicKeyHex,
        messageId = "Router-Unread-1",
      ).toChatItem()
      withContext(Dispatchers.Main) {
        chatModel.chatId.value = chatInfo.id
        chatModel.currentUser.value = user
        chatModel.users.clear()
        chatModel.users.add(UserInfo(user, 0))
        chatModel.chatsContext.chats.value.clear()
        chatModel.chatsContext.chats.value.add(chat)
        chatModel.chatsContext.chatItems.value.clear()
        chatModel.chatsContext.addChatItem(null, chatInfo, positive)
        chatModel.chatsContext.addChatItem(null, chatInfo, synthetic)
      }
      assertTrue(chatModel.chatsContext.chatItems.value.any { it.id == positive.id })
      assertTrue(chatModel.chatsContext.chatItems.value.any { it.id == synthetic.id })
      assertEquals(1, chatModel.chatsContext.chats.value.first { it.id == chatInfo.id }.chatStats.unreadCount)
      assertEquals(1, chatModel.users.first { it.user.userId == 77L }.unreadCount)

      withContext(Dispatchers.Main) {
        PopopxSyntheticInboxReconciler.removeSyntheticChatItems(
          chatModel.chatsContext,
          "Wire-Unread-1",
          alternateId = "Router-Unread-1",
        )
      }
      assertEquals(listOf(positive.id), chatModel.chatsContext.chatItems.value.map { it.id })
      assertEquals(0, chatModel.chatsContext.chats.value.first { it.id == chatInfo.id }.chatStats.unreadCount)
      assertEquals(0, chatModel.users.first { it.user.userId == 77L }.unreadCount)
      withContext(Dispatchers.Main) {
        PopopxSyntheticInboxReconciler.removeSyntheticChatItems(
          chatModel.chatsContext,
          "Wire-Unread-1",
          alternateId = "Router-Unread-1",
        )
      }
      assertEquals(listOf(positive.id), chatModel.chatsContext.chatItems.value.map { it.id })
      assertEquals(0, chatModel.chatsContext.chats.value.first { it.id == chatInfo.id }.chatStats.unreadCount)
      assertEquals(0, chatModel.users.first { it.user.userId == 77L }.unreadCount)
    } finally {
      withContext(Dispatchers.Main) {
        chatModel.chatId.value = previousChatId
        chatModel.chatsContext.chats.value.clear()
        chatModel.chatsContext.chats.value.addAll(previousChats)
        chatModel.chatsContext.chatItems.value.clear()
        chatModel.chatsContext.chatItems.value.addAll(previousItems)
        chatModel.currentUser.value = previousCurrentUser
        chatModel.users.clear()
        chatModel.users.addAll(previousUsers)
      }
    }
  }

  @Test
  fun bridgeCarrierDualKeyRoutesToKnownFriendAndStoresWireId() = runBlocking {
    val now = 1_800_000_000_000L
    val senderKey = identitySeed(151)
    val senderHex = senderKey.meshPublicKeyHex
    val dedup = PopopxSharedMessageDeduplicator.inMemory()
    val store = PopopxSyntheticInboxStore.inMemory()
    val relayContacts = PopopxMeshRelayContactsStore.inMemory()
    val relayLedger = PopopxMeshRelaySentLedger.inMemory()
    val deliveries = mutableListOf<Pair<Long, ChatItem>>()
    val bindings = mutableListOf<Pair<Long, String>>()
    var ensureCalls = 0
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
      val runtime = PopopxReverseMeshRuntime(
        advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
        nowMillis = { now },
        directContactIds = { setOf(21L, 9L) },
        deliverInbound = { contactId, item ->
          deliveries += contactId to item
          true
        },
        dedup = dedup,
        scope = scope,
        resolveBridgeSender = { hex -> if (hex == senderHex) 21L else null },
        ensureBridgeIncomingChat = { _, _, _ ->
          ensureCalls += 1
          null
        },
        syntheticInbox = store,
        bindBridgeSenderKey = { contactId, hex -> bindings += contactId to hex },
        relaySentLedger = relayLedger,
        relayContactsStore = relayContacts,
      )
      val opened = PopopxMeshBridgeOpened(text = "hello-known", senderPublicKey = senderKey.publicKey)
      val payload = PopopxReverseBridgePayload(
        text = "hello-known",
        senderMeshPubKey = senderHex,
        islandMeshPubKey = senderHex,
      )
      val outcome = assertNotNull(
        runtime.receiveBridgeMessage(
          relayContactId = 9L,
          messageId = "Router-Known-1",
          opened = opened,
          payload = payload,
          now = now,
          sharedMsgId = "Wire-Known-1",
        )
      )
      assertTrue(outcome.delivered)
      assertFalse(outcome.duplicate)
      assertEquals(21L, outcome.targetContactId)
      assertEquals(9L, outcome.relayContactId)
      assertEquals(senderHex, outcome.senderMeshPubKeyHex)
      assertFalse(outcome.standalone)
      assertEquals(0, ensureCalls)
      assertEquals(listOf(21L to senderHex), bindings)
      val delivered = deliveries.single()
      assertEquals(21L, delivered.first)
      val item = delivered.second
      assertEquals(PopopxSyntheticInboxStore.itemIdFor("router-known-1"), item.id)
      assertTrue(item.id < 0L)
      assertEquals("router-known-1", item.meta.msgUuid)
      assertEquals("wire-known-1", item.meta.itemSharedMsgId)
      assertIs<CIDirection.DirectRcv>(item.chatDir)
      assertIs<CIStatus.RcvNew>(item.meta.itemStatus)
      assertEquals("hello-known", item.meta.itemText)
      assertTrue(relayContacts.isRelayContact(9L))
      assertTrue(dedup.contains("Router-Known-1"))
      assertTrue(dedup.contains("Wire-Known-1"))
      val entry = assertNotNull(store.message("Router-Known-1"))
      assertEquals("Router-Known-1", entry.messageId)
      assertEquals("Wire-Known-1", entry.sharedMsgId)
      assertEquals(21L, entry.routedContactId)
      assertEquals("hello-known", entry.text)
      assertEquals(senderHex, entry.senderMeshPublicKeyHex)
      assertNull(store.message("Wire-Known-1"))
      assertFalse(store.contains("Wire-Known-1"))
      assertNotNull(store.messageMatching("Wire-Known-1"))

      val duplicate = assertNotNull(
        runtime.receiveBridgeMessage(
          relayContactId = 9L,
          messageId = "Router-Known-1",
          opened = opened,
          payload = payload,
          now = now,
          sharedMsgId = "Wire-Known-1",
        )
      )
      assertTrue(duplicate.delivered)
      assertTrue(duplicate.duplicate)
      assertEquals(0L, duplicate.targetContactId)
      assertFalse(duplicate.standalone)
      assertEquals(1, deliveries.size)
      assertEquals(1, bindings.size)
      assertEquals(0, ensureCalls)
      assertEquals(1, store.messages().size)
      assertTrue(dedup.duplicateHits() >= 1)
      assertFalse(PopopxSmpInboundDedup.claimSharedMsgId("Wire-Known-1", dedup, alsoMessageId = "Router-Known-1"))

      val reconciled = PopopxSyntheticInboxReconciler.reconcileInboundSmpSharedId(
        "Wire-Known-1",
        21L,
        dedup,
        store,
      )
      assertFalse(reconciled.claimed)
      assertTrue(reconciled.synthetic)
      assertTrue(reconciled.shouldRemoveSyntheticRows)
      assertFalse(reconciled.crossContactRetained)
      assertFalse(reconciled.suppressDuplicateInbound)
      assertTrue(reconciled.accept)
      assertEquals("Router-Known-1", reconciled.matchedMessageId)
      assertEquals(21L, reconciled.merge.targetContactId)
      assertTrue(store.messages().isEmpty())
    } finally {
      scope.cancel()
    }
  }

  @Test
  fun anonymousReverseReplyWithSharedIdMarksSentLedgerAndBubbles() = runBlocking {
    val now = 1_800_000_000_000L
    val secrets = FakeMeshSecrets()
    assertTrue(
      secrets.set(
        ByteArray(32) { ((151 + it) and 0xFF).toByte() },
        PopopxMeshSecretStore.IDENTITY_SERVICE,
        PopopxMeshSecretStore.IDENTITY_ACCOUNT,
      )
    )
    val engine = PopopxMeshEngine(
      config = PopopxMeshConfig(connectTimeout = 1.0),
      transport = DuplexMeshWire(mtu = 1024),
      hub = PopopxMeshEventHub(),
      secrets = secrets,
      nowMillis = { now },
      relayDelay = { 0.0 },
      bridgeService = null,
    )
    val beacon = PopopxReverseReplyBeacon(
      beaconId = "beacon-anon-reply-1",
      islandPub = identitySeed(101).publicKey,
      expiresAt = now + 60_000L,
      relayAddress = "smp://relay.example/queue",
      queueId = "queue-anon-1",
    )
    assertTrue(beacon.isStructurallyValid)
    val expectedHeader = assertNotNull(beacon.deliveryHeader)
    assertEquals("smp://relay.example/queue", expectedHeader.relayAddress)
    assertEquals("queue-anon-1", expectedHeader.recipientKey)
    assertEquals("queue-anon-1", expectedHeader.queueID)
    val anonymous = PopopxAnonymousSMPTransport()
    val deliveries = mutableListOf<Pair<String, PopopxMeshSMPDeliveryHeader>>()
    var attempts = 0
    var failDelivery = false
    anonymous.register(
      PopopxAnonymousSMPHandler { text, header ->
        attempts += 1
        if (failDelivery) {
          Result.failure<String>(PopopxMeshBridgeError.RateLimited)
        } else {
          deliveries += text to header
          Result.success("relay-ref-anon-1")
        }
      }
    )
    val responderBeacons = PopopxReverseResponderBeacons(nowMillis = { now })
    val queue = PopopxOfflineQueue.inMemory()
    val sentLedger = PopopxMeshRelaySentLedger.inMemory()
    val contactsStore = PopopxMeshRelayContactsStore.inMemory()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    PopopxBridgeRelaySource.clear()
    try {
      val runtime = PopopxReverseMeshRuntime(
        advanced = PopopxMeshAdvancedSettings(PropertiesSettings(Properties())),
        responderBeacons = responderBeacons,
        nowMillis = { now },
        networkOnline = { true },
        directContactIds = { setOf(42L) },
        engineProvider = { engine },
        scope = scope,
        sendReverseCarrier = { _, _ -> null },
        offlineQueue = queue,
        anonymousTransport = anonymous,
        relaySentLedger = sentLedger,
        relayContactsStore = contactsStore,
      )
      assertTrue(runtime.observeReplyBeacon(42L, beacon, now))
      val routerId = "Router-Reverse-Reply-1"
      val wireId = "Wire-Reverse-Reply-1"
      val entry = PopopxOfflineQueueEntry(
        messageId = routerId,
        contactId = 42L,
        text = "reply via beacon",
        localItemId = -900L,
        createdAtMs = now,
        phase = PopopxOfflinePhase.QUEUED,
        bleDelivered = false,
        pendingSmp = true,
        bridgedUplift = true,
      )
      assertTrue(queue.append(entry, now))
      assertTrue(queue.pendingSmpEntries(now).any { it.messageId == routerId })
      assertTrue(runtime.deliverReverseReply(42L, routerId, "reply via beacon", sharedMsgId = wireId))
      assertEquals(1, attempts)
      val (carrierText, header) = deliveries.single()
      assertEquals(expectedHeader, header)
      assertTrue(carrierText.startsWith(PopopxReverseMeshBridgeWire.CARRIER_PREFIX))
      val carrier = assertNotNull(PopopxReverseMeshBridgeCodec.decodeCarrier(carrierText))
      assertEquals(beacon.beaconId, carrier.beaconId)
      assertEquals(routerId, carrier.messageId)
      assertEquals(routerId, carrier.packetId)
      assertEquals(wireId, carrier.sharedMsgId)
      assertTrue(carrier.ciphertext.isNotEmpty())
      val stored = assertNotNull(queue.entry(routerId))
      assertEquals(PopopxOfflinePhase.SENT, stored.phase)
      assertTrue(stored.bleDelivered)
      assertFalse(stored.pendingSmp)
      assertTrue(stored.bridgedUplift)
      assertTrue(queue.pendingSmpEntries(now + 60_000L).isEmpty())
      assertTrue(sentLedger.contains(routerId))
      assertTrue(sentLedger.contains(wireId))
      assertTrue(sentLedger.contains("router-reverse-reply-1"))
      assertTrue(PopopxBridgeRelaySource.isRelayed(routerId))
      assertTrue(PopopxBridgeRelaySource.isRelayed(wireId))
      assertTrue(routerId in PopopxBridgeRelaySource.state.value)
      assertTrue(wireId in PopopxBridgeRelaySource.state.value)

      val meta = CIMeta.getSample(
        id = -1L,
        ts = Instant.fromEpochMilliseconds(now),
        text = "reply via beacon",
        status = CIStatus.CISSndError(SndError.Other("boom")),
        msgUuid = routerId,
        itemSharedMsgId = wireId,
      )
      assertEquals(listOf(routerId, wireId), popopxMessageKeys(meta))
      assertFalse(popopxIsBridged(meta, bridgedIds = emptySet()))
      assertTrue(popopxIsRelayed(meta, relayedIds = PopopxBridgeRelaySource.state.value, ledger = sentLedger))
      assertFalse(popopxIsRelayed(meta, relayedIds = emptySet(), ledger = PopopxMeshRelaySentLedger.inMemory()))
      val rescued = assertIs<CIStatus.SndSent>(popopxEffectiveStatus(meta, true))
      assertEquals(SndCIStatusProgress.Complete, rescued.sndProgress)
      assertIs<CIStatus.CISSndError>(popopxEffectiveStatus(meta, false))

      failDelivery = true
      val failRouterId = "Router-Reverse-Reply-Fail-1"
      val failWireId = "Wire-Reverse-Reply-Fail-1"
      val failEntry = PopopxOfflineQueueEntry(
        messageId = failRouterId,
        contactId = 42L,
        text = "reply failure",
        localItemId = -902L,
        createdAtMs = now,
        phase = PopopxOfflinePhase.QUEUED,
        bleDelivered = false,
        pendingSmp = true,
        bridgedUplift = true,
      )
      assertTrue(queue.append(failEntry, now))
      assertFalse(runtime.deliverReverseReply(42L, failRouterId, "reply failure", sharedMsgId = failWireId))
      assertEquals(2, attempts)
      assertEquals(1, deliveries.size)
      assertFalse(sentLedger.contains(failRouterId))
      assertFalse(sentLedger.contains(failWireId))
      assertFalse(PopopxBridgeRelaySource.isRelayed(failRouterId))
      assertFalse(PopopxBridgeRelaySource.isRelayed(failWireId))
      val failedStored = assertNotNull(queue.entry(failRouterId))
      assertEquals(PopopxOfflinePhase.QUEUED, failedStored.phase)
      assertFalse(failedStored.bleDelivered)
      assertTrue(failedStored.pendingSmp)
      assertTrue(failedStored.bridgedUplift)
      assertTrue(queue.pendingSmpEntries(now + 60_000L).any { it.messageId == failRouterId })
    } finally {
      PopopxBridgeRelaySource.clear()
      anonymous.register(null)
      responderBeacons.clear()
      scope.cancel()
      engine.shutdown()
    }
  }
}
