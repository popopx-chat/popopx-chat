package chat.popopx.app.mesh

import androidx.compose.ui.graphics.Color
import chat.popopx.common.mesh.PopopxMessageRouter
import chat.popopx.common.mesh.PopopxOfflinePhase
import chat.popopx.common.mesh.PopopxOfflineQueue
import chat.popopx.common.mesh.PopopxOfflineQueueEntry
import chat.popopx.common.mesh.PopopxOfflineQueueReconciler
import chat.popopx.common.model.CIContent
import chat.popopx.common.model.CIDirection
import chat.popopx.common.model.CIMeta
import chat.popopx.common.model.CIStatus
import chat.popopx.common.model.ChatItem
import chat.popopx.common.model.MsgContent
import chat.popopx.common.model.MsgReceiptStatus
import chat.popopx.common.model.SndCIStatusProgress
import chat.popopx.common.model.shouldKeepOldSndCIStatus
import chat.popopx.res.MR
import chat.popopx.res.ic_check_filled
import chat.popopx.res.ic_double_check
import chat.popopx.res.ic_schedule
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxOfflineQueueTest {
  private fun entry(
    messageId: String,
    contactId: Long = 7L,
    text: String = "hello $messageId",
    createdAtMs: Long = 1_800_000_000_000L,
    pendingSmp: Boolean = true,
  ): PopopxOfflineQueueEntry =
    PopopxOfflineQueueEntry(
      messageId = messageId,
      contactId = contactId,
      text = text,
      localItemId = PopopxOfflineQueue.localItemIdFor(messageId),
      createdAtMs = createdAtMs,
      updatedAtMs = createdAtMs,
      phase = PopopxOfflinePhase.QUEUED,
      bleDelivered = false,
      pendingSmp = pendingSmp,
    )

  @Test
  fun queuedSentDeliveredPersistAcrossReopenAndLegacyCarriedDecodesAsSent() {
    val tempDir = Files.createTempDirectory("popopx-offline-queue").toFile()
    val file = File(tempDir, PopopxOfflineQueue.FILE_NAME)
    try {
      val now = 1_800_000_000_000L
      val store = PopopxOfflineQueue(fileURL = file)
      val queued = entry("msg-1", createdAtMs = now)
      assertTrue(store.append(queued, now))
      assertFalse(store.append(queued.copy(text = "duplicate"), now))
      val queuedStatus = queued.status()
      assertIs<CIStatus.SndQueued>(queuedStatus)
      val queuedIcon = assertNotNull(queuedStatus.statusIcon(Color.Black, Color.Gray, Color.LightGray)).first
      assertEquals(MR.images.ic_schedule, queuedIcon)

      val reopenedQueued = PopopxOfflineQueue(fileURL = file)
      val initial = assertNotNull(reopenedQueued.entry("msg-1"))
      assertEquals(PopopxOfflinePhase.QUEUED, initial.phase)
      assertFalse(initial.bleDelivered)
      assertTrue(initial.pendingSmp)
      assertEquals(listOf("msg-1"), reopenedQueued.pendingSmpEntries(now).map { it.messageId })

      assertTrue(reopenedQueued.markBleSent("msg-1", now + 10))
      val sent = assertNotNull(PopopxOfflineQueue(fileURL = file).entry("msg-1"))
      assertEquals(PopopxOfflinePhase.SENT, sent.phase)
      assertTrue(sent.bleDelivered)
      assertFalse(sent.pendingSmp)
      assertTrue(reopenedQueued.pendingSmpEntries(now + 10).isEmpty())
      val sentStatus = assertIs<CIStatus.SndSent>(sent.status())
      assertEquals(SndCIStatusProgress.Complete, sentStatus.sndProgress)
      val sentIcon = assertNotNull(sentStatus.statusIcon(Color.Black, Color.Gray, Color.LightGray)).first
      assertEquals(MR.images.ic_check_filled, sentIcon)
      assertFalse(reopenedQueued.note(PopopxOfflinePhase.QUEUED, "msg-1", now + 20), "phase never moves backward")

      assertTrue(reopenedQueued.markDelivered("msg-1", now + 30))
      assertFalse(reopenedQueued.markDelivered("msg-1", now + 40), "second delivery ack is idempotent")
      val delivered = assertNotNull(PopopxOfflineQueue(fileURL = file).entry("msg-1"))
      assertEquals(PopopxOfflinePhase.DELIVERED, delivered.phase)
      assertTrue(delivered.bleDelivered)
      assertFalse(delivered.pendingSmp)
      val deliveredStatus = assertIs<CIStatus.SndRcvd>(delivered.status())
      assertEquals(MsgReceiptStatus.Ok, deliveredStatus.msgRcptStatus)
      assertEquals(SndCIStatusProgress.Complete, deliveredStatus.sndProgress)
      val deliveredIcon = assertNotNull(deliveredStatus.statusIcon(Color.Black, Color.Gray, Color.LightGray)).first
      assertEquals(MR.images.ic_double_check, deliveredIcon)

      val legacyFile = File(tempDir, "legacy.json")
      legacyFile.writeText(
        """
        {"schemaVersion":1,"entries":[{"message_id":"legacy-1","contact_id":7,"text":"carried",
        "local_item_id":-5,"created_at_ms":100,"updated_at_ms":100,"phase":"carried",
        "ble_delivered":false,"pending_smp":true}]}
        """.trimIndent(),
      )
      val legacy = PopopxOfflineQueue(fileURL = legacyFile)
      val migrated = assertNotNull(legacy.entry("legacy-1"))
      assertEquals(PopopxOfflinePhase.SENT, migrated.phase)
      assertTrue(migrated.bleDelivered)
      assertFalse(migrated.pendingSmp)
      assertTrue(legacy.pendingSmpEntries(nowMs = 1_000L).isEmpty())
    } finally {
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun markPriorSentDeliveredAdvancesOnlyEarlierSentEntriesForSameContact() {
    val now = 1_800_000_000_000L
    val tempDir = Files.createTempDirectory("popopx-offline-prior-sent").toFile()
    val file = File(tempDir, PopopxOfflineQueue.FILE_NAME)
    try {
      val store = PopopxOfflineQueue(fileURL = file)
      assertTrue(store.append(entry("earlier-sent", contactId = 7L, createdAtMs = now - 10), now))
      assertTrue(store.append(entry("same-time-sent", contactId = 7L, createdAtMs = now), now))
      assertTrue(store.append(entry("later-sent", contactId = 7L, createdAtMs = now + 10), now))
      assertTrue(store.append(entry("earlier-queued", contactId = 7L, createdAtMs = now - 20), now))
      assertTrue(store.append(entry("other-contact", contactId = 8L, createdAtMs = now - 30), now))
      assertTrue(store.append(entry("earlier-delivered", contactId = 7L, createdAtMs = now - 40), now))
      assertTrue(store.markBleSent("earlier-sent", now - 5))
      assertTrue(store.markBleSent("same-time-sent", now))
      assertTrue(store.markBleSent("later-sent", now + 11))
      assertTrue(store.markBleSent("other-contact", now - 25))
      assertTrue(store.markDelivered("earlier-delivered", now - 35))

      val changed = store.markPriorSentDelivered(contactId = 7L, throughMs = now, nowMs = now + 1)
      assertEquals(listOf("earlier-sent"), changed.map { it.messageId })
      assertEquals(PopopxOfflinePhase.DELIVERED, changed.single().phase)

      val reopened = PopopxOfflineQueue(fileURL = file)
      assertEquals(PopopxOfflinePhase.DELIVERED, assertNotNull(reopened.entry("earlier-sent")).phase)
      assertEquals(PopopxOfflinePhase.SENT, assertNotNull(reopened.entry("same-time-sent")).phase)
      assertEquals(PopopxOfflinePhase.SENT, assertNotNull(reopened.entry("later-sent")).phase)
      assertEquals(PopopxOfflinePhase.QUEUED, assertNotNull(reopened.entry("earlier-queued")).phase)
      assertTrue(assertNotNull(reopened.entry("earlier-queued")).pendingSmp)
      assertEquals(PopopxOfflinePhase.SENT, assertNotNull(reopened.entry("other-contact")).phase)
      assertEquals(PopopxOfflinePhase.DELIVERED, assertNotNull(reopened.entry("earlier-delivered")).phase)
      assertTrue(reopened.markPriorSentDelivered(contactId = 7L, throughMs = now, nowMs = now + 2).isEmpty())
      assertTrue(reopened.markPriorSentDelivered(contactId = 0L, throughMs = now + 100, nowMs = now + 2).isEmpty())
    } finally {
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun statusAdvancementReplacesClockWithSentAndDoubleCheck() {
    assertTrue(shouldKeepOldSndCIStatus(CIStatus.SndSent(SndCIStatusProgress.Complete), CIStatus.SndQueued()))
    assertTrue(shouldKeepOldSndCIStatus(CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete), CIStatus.SndQueued()))
    assertTrue(shouldKeepOldSndCIStatus(CIStatus.SndQueued(), CIStatus.SndNew()))
    assertTrue(shouldKeepOldSndCIStatus(CIStatus.SndSent(SndCIStatusProgress.Complete), CIStatus.SndNew()))
    assertFalse(shouldKeepOldSndCIStatus(CIStatus.SndQueued(), CIStatus.SndSent(SndCIStatusProgress.Complete)))
    assertFalse(shouldKeepOldSndCIStatus(CIStatus.SndSent(SndCIStatusProgress.Complete), CIStatus.SndRcvd(MsgReceiptStatus.Ok, SndCIStatusProgress.Complete)))
  }

  @Test
  fun restoreRetiresRealRowsAndKeepsUnsentOptimisticRow() {
    val now = 1_800_000_000_000L
    val store = PopopxOfflineQueue.inMemory()
    assertTrue(store.append(entry("real-1", createdAtMs = now), now))
    assertTrue(store.append(entry("pending-2", createdAtMs = now), now))
    assertTrue(store.markBleSent("pending-2", now + 1))
    val realItem = ChatItem(
      chatDir = CIDirection.DirectSnd(),
      meta = CIMeta.getSample(
        id = 101L,
        ts = Instant.fromEpochMilliseconds(now),
        text = "hello real-1",
        status = CIStatus.SndNew(),
        msgUuid = "real-1",
        itemSharedMsgId = "real-1",
      ),
      content = CIContent.SndMsgContent(MsgContent.MCText("hello real-1")),
      quotedItem = null,
      reactions = emptyList(),
      file = null,
    )
    val restored = PopopxOfflineQueueReconciler.restoreChatItems(
      store = store,
      contactId = 7L,
      existingItems = listOf(realItem),
      nowMs = now + 2,
    )
    assertEquals(listOf(PopopxOfflineQueue.localItemIdFor("pending-2")), restored.map { it.id })
    val restoredStatus = assertIs<CIStatus.SndSent>(restored.single().meta.itemStatus)
    assertEquals(SndCIStatusProgress.Complete, restoredStatus.sndProgress)
    assertNull(store.entry("real-1"))
    assertEquals(PopopxOfflinePhase.SENT, assertNotNull(store.entry("pending-2")).phase)
    assertTrue(
      PopopxOfflineQueueReconciler.isOptimisticRowFor(restored.single(), "pending-2"),
      "restored row is an outbound optimistic row",
    )
    assertFalse(PopopxOfflineQueueReconciler.isOptimisticRowFor(realItem, "real-1"))
  }

  @Test
  fun routerFlushesOnlyNeverSentQueuedMessagesAfterNetworkRestore() = runBlocking {
    val now = 1_800_000_000_000L
    val store = PopopxOfflineQueue.inMemory()
    assertTrue(store.append(entry("ble-sent", createdAtMs = now), now))
    assertTrue(store.append(entry("bridge-sent", createdAtMs = now), now))
    assertTrue(store.append(entry("delivered", createdAtMs = now), now))
    assertTrue(store.append(entry("pure-queued", createdAtMs = now), now))
    assertTrue(store.markBleSent("ble-sent", now + 1))
    assertTrue(store.markBleSent("bridge-sent", now + 2))
    assertTrue(store.markDelivered("delivered", now + 3))

    val smpCalls = CopyOnWriteArrayList<String>()
    val flushedEntries = CopyOnWriteArrayList<String>()
    val router = PopopxMessageRouter(
      queue = store,
      online = { true },
      nowMillis = { now + 10 },
      membershipAllows = { true },
      sendSmp = { entry ->
        smpCalls += entry.messageId
        true
      },
      onFlushed = { flushedEntries += it.messageId },
    )
    assertEquals(1, router.pendingCount(now + 10))
    assertEquals(1, router.flushPendingMessagesOnNetworkRestore(now + 10))
    assertEquals(listOf("pure-queued"), smpCalls.toList())
    assertEquals(listOf("pure-queued"), flushedEntries.toList())
    assertNull(store.entry("pure-queued"))
    assertEquals(PopopxOfflinePhase.SENT, assertNotNull(store.entry("ble-sent")).phase)
    assertEquals(PopopxOfflinePhase.SENT, assertNotNull(store.entry("bridge-sent")).phase)
    assertEquals(PopopxOfflinePhase.DELIVERED, assertNotNull(store.entry("delivered")).phase)
    assertTrue(store.pendingSmpEntries(now + 10).isEmpty())

    assertEquals(0, router.flushPendingMessagesOnNetworkRestore(now + 20))
    assertEquals(listOf("pure-queued"), smpCalls.toList(), "network restore never re-sends flushed or BLE-sent messages")
  }

  @Test
  fun routerHonorsOfflineAndMembershipAndKeepsFailedQueuedForRetry() = runBlocking {
    val now = 1_800_000_000_000L
    val store = PopopxOfflineQueue.inMemory()
    assertTrue(store.append(entry("retry-1", createdAtMs = now), now))
    val smpCalls = CopyOnWriteArrayList<String>()
    var online = false
    var membership = true
    var succeed = false
    val router = PopopxMessageRouter(
      queue = store,
      online = { online },
      nowMillis = { now + 10 },
      membershipAllows = { membership },
      sendSmp = { entry ->
        smpCalls += entry.messageId
        succeed
      },
      onFlushed = {},
    )
    assertEquals(0, router.flushPendingMessagesOnNetworkRestore(now + 10))
    assertTrue(smpCalls.isEmpty())
    assertNotNull(store.entry("retry-1"))

    online = true
    membership = false
    assertEquals(0, router.flushPendingMessagesOnNetworkRestore(now + 10))
    assertTrue(smpCalls.isEmpty())
    assertNotNull(store.entry("retry-1"))

    membership = true
    assertEquals(0, router.flushPendingMessagesOnNetworkRestore(now + 10))
    assertEquals(listOf("retry-1"), smpCalls.toList())
    assertNotNull(store.entry("retry-1"), "failed SMP send stays queued")

    succeed = true
    assertEquals(1, router.flushPendingMessagesOnNetworkRestore(now + 20))
    assertEquals(listOf("retry-1", "retry-1"), smpCalls.toList())
    assertNull(store.entry("retry-1"))
  }

  @Test
  fun routerRechecksLedgerBeforeSendingSnapshotEntry() = runBlocking {
    val now = 1_800_000_000_000L
    val store = PopopxOfflineQueue.inMemory()
    assertTrue(store.append(entry("first", createdAtMs = now), now))
    assertTrue(store.append(entry("second", createdAtMs = now + 1), now + 1))
    val smpCalls = CopyOnWriteArrayList<String>()
    val router = PopopxMessageRouter(
      queue = store,
      online = { true },
      nowMillis = { now + 10 },
      membershipAllows = { true },
      sendSmp = { entry ->
        smpCalls += entry.messageId
        if (entry.messageId == "first") {
          store.markBleSent("second", now + 5)
        }
        true
      },
      onFlushed = {},
    )
    assertEquals(1, router.flushPendingMessagesOnNetworkRestore(now + 10))
    assertEquals(listOf("first"), smpCalls.toList())
    assertNull(store.entry("first"))
    assertEquals(PopopxOfflinePhase.SENT, assertNotNull(store.entry("second")).phase)
  }

  @Test
  fun queuedEntriesIncludesPreConnectRowsWithPendingSmpFalse() {
    val now = 1_800_000_000_000L
    val store = PopopxOfflineQueue.inMemory()
    assertTrue(store.append(entry("setup-a2c", contactId = 7L, createdAtMs = now, pendingSmp = false), now))
    assertTrue(store.append(entry("other-contact", contactId = 8L, createdAtMs = now + 1, pendingSmp = true), now + 1))

    assertEquals(listOf("setup-a2c", "other-contact"), store.queuedEntries(now + 10).map { it.messageId })
    assertEquals(listOf("setup-a2c"), store.queuedEntries(7L, now + 10).map { it.messageId })
    assertEquals(listOf("other-contact"), store.pendingSmpEntries(now + 10).map { it.messageId })
  }

  @Test
  fun routerFlushesPreConnectPendingSmpFalseRowsForContactAndHonorsGates() = runBlocking {
    val now = 1_800_000_000_000L
    val store = PopopxOfflineQueue.inMemory()
    assertTrue(
      store.append(
        entry("setup-a2c", contactId = 7L, createdAtMs = now, pendingSmp = false),
        now,
      )
    )
    assertTrue(
      store.append(
        entry("setup-other", contactId = 8L, createdAtMs = now + 1, pendingSmp = false),
        now + 1,
      )
    )
    val smpCalls = CopyOnWriteArrayList<String>()
    val flushed = CopyOnWriteArrayList<PopopxOfflineQueueEntry>()
    var online = false
    var membership = true
    var succeed = false
    val router = PopopxMessageRouter(
      queue = store,
      online = { online },
      nowMillis = { now + 10 },
      membershipAllows = { membership },
      sendSmp = { entry ->
        smpCalls += entry.messageId
        succeed
      },
      onFlushed = { flushed += it },
    )

    assertEquals(0, router.flushQueuedForContact(7L, "contact_connected", now + 10))
    online = true
    membership = false
    assertEquals(0, router.flushQueuedForContact(7L, "contact_connected", now + 10))
    membership = true
    assertEquals(0, router.flushQueuedForContact(7L, "contact_connected", now + 10))
    assertEquals(listOf("setup-a2c"), smpCalls.toList())
    assertEquals(PopopxOfflinePhase.QUEUED, assertNotNull(store.entry("setup-a2c")).phase)
    assertTrue(flushed.isEmpty())
    assertNotNull(store.entry("setup-other"), "contact-scoped flush must not touch another contact")

    succeed = true
    assertEquals(1, router.flushQueuedForContact(7L, "contact_connected", now + 20))
    assertEquals(listOf("setup-a2c", "setup-a2c"), smpCalls.toList())
    assertNull(store.entry("setup-a2c"))
    assertEquals("setup-a2c", flushed.single().messageId)
    assertFalse(flushed.single().pendingSmp)
    assertEquals(listOf("setup-other"), store.queuedEntries(8L, now + 20).map { it.messageId })

    assertEquals(1, router.flushQueuedForContact(8L, "contact_snd_ready", now + 30))
    assertNull(store.entry("setup-other"))
    assertEquals(0, router.pendingCount(now + 30))
  }

  @Test
  fun networkRestoreFlushesQueuedRowsThatStartedWithPendingSmpFalse() = runBlocking {
    val now = 1_800_000_000_000L
    val store = PopopxOfflineQueue.inMemory()
    assertTrue(
      store.append(
        entry("pre-connect", contactId = 7L, createdAtMs = now, pendingSmp = false),
        now,
      )
    )
    val smpCalls = CopyOnWriteArrayList<String>()
    val flushed = CopyOnWriteArrayList<String>()
    val router = PopopxMessageRouter(
      queue = store,
      online = { true },
      nowMillis = { now + 10 },
      membershipAllows = { true },
      sendSmp = { entry ->
        smpCalls += entry.messageId
        true
      },
      onFlushed = { flushed += it.messageId },
    )
    assertEquals(1, router.flushPendingMessagesOnNetworkRestore(now + 10))
    assertEquals(listOf("pre-connect"), smpCalls.toList())
    assertEquals(listOf("pre-connect"), flushed.toList())
    assertNull(store.entry("pre-connect"))
  }

  @Test
  fun directMeshOfflineQueueEntryUsesStableOptimisticIdentity() {
    val id = PopopxOfflineQueue.localItemIdFor("  MSG-Abc  ")
    assertEquals(id, PopopxOfflineQueue.localItemIdFor("msg-abc"))
    assertTrue(id < 0L)
    assertFalse(id == 0L)
    assertFalse(id == PopopxOfflineQueue.localItemIdFor("msg-other"))
    assertFalse(
      id == chat.popopx.common.mesh.PopopxSyntheticInboxStore.itemIdFor("msg-abc"),
      "outbound optimistic rows must not collide with inbound synthetic rows",
    )
  }
}
