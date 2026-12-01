package chat.popopx.app

import chat.popopx.common.model.*
import kotlinx.datetime.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The disappearing-message contract the recipient sees: a timed item that was never opened has no
 * countdown (`deleteAt == null`) and is excluded from every bulk read, so its timer can only start
 * from the per-row read that fires when the item actually appears. Bulk reads still carry the plain
 * unread ids, and fall back to the chat-level read when no timed item is waiting.
 */
class PopopxTTLReadTest {
  private fun item(
    id: Long,
    status: CIStatus,
    timed: CITimed? = null,
    live: Boolean = false,
  ): ChatItem =
    ChatItem(
      CIDirection.DirectRcv(),
      CIMeta.getSample(id, Clock.System.now(), "m$id", status = status, itemTimed = timed, itemLive = live),
      CIContent.RcvMsgContent(MsgContent.MCText("m$id")),
      reactions = emptyList()
    )

  @Test
  fun unopenedTimedItemHasNoCountdown() {
    val unread = item(1, CIStatus.RcvNew(), CITimed(ttl = 60, deleteAt = null))
    assertTrue(unread.meta.ttlNotStarted)
    assertFalse(unread.meta.disappearing)
    assertTrue(unread.isUnreadTimed)
  }

  @Test
  fun openedTimedItemStartsItsCountdown() {
    val read = item(2, CIStatus.RcvRead(), CITimed(ttl = 60, deleteAt = Clock.System.now()))
    assertFalse(read.meta.ttlNotStarted)
    assertTrue(read.meta.disappearing)
    assertFalse(read.isUnreadTimed)
  }

  @Test
  fun bulkReadIdsSkipUnopenedTimedItems() {
    val items = listOf(
      item(1, CIStatus.RcvNew()),
      item(2, CIStatus.RcvNew(), CITimed(ttl = 60, deleteAt = null)),
      item(3, CIStatus.RcvRead(), CITimed(ttl = 60, deleteAt = Clock.System.now())),
      item(4, CIStatus.RcvNew()),
    )
    assertEquals(listOf(1L, 4L), unreadIdsExcludingTimed(items))
  }

  @Test
  fun plainUnreadItemsKeepTheChatLevelRead() {
    val items = listOf(item(1, CIStatus.RcvNew()), item(2, CIStatus.RcvRead()))
    assertNull(unreadIdsExcludingTimed(items))
  }

  @Test
  fun onlyTimedUnreadLeavesNothingToBulkMark() {
    val items = listOf(item(1, CIStatus.RcvNew(), CITimed(ttl = 60, deleteAt = null)))
    assertEquals(emptyList<Long>(), unreadIdsExcludingTimed(items))
  }
}
