package chat.popopx.app.chatlist

import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.Contact
import chat.popopx.common.model.LocalProfile
import chat.popopx.common.views.chatlist.popopxChatHasUnread
import chat.popopx.common.views.chatlist.popopxChatRowLazyIndex
import chat.popopx.common.views.chatlist.popopxNextUnreadChatIndex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PopopxChatsUnreadScrollTest {
  private fun chat(id: Long, stats: Chat.ChatStats = Chat.ChatStats()): Chat {
    val name = "contact-$id"
    val profile = LocalProfile.sampleData.copy(profileId = id, displayName = name, fullName = name)
    val contact = Contact.sampleData.copy(contactId = id, localDisplayName = name, profile = profile)
    return Chat(remoteHostId = null, chatInfo = ChatInfo.Direct(contact), chatItems = emptyList(), chatStats = stats)
  }

  @Test
  fun nextUnreadChatIndexCyclesThroughUnreadRowsAndFallsBackToTopWithoutUnread() {
    val chats = listOf(
      chat(1, Chat.ChatStats(unreadCount = 2, unreadChat = true)),
      chat(2),
      chat(3, Chat.ChatStats(unreadCount = 1)),
      chat(4, Chat.ChatStats(unreadChat = true)),
    )
    assertEquals(0, popopxNextUnreadChatIndex(chats, null))
    assertEquals(2, popopxNextUnreadChatIndex(chats, chats[0].id))
    assertEquals(3, popopxNextUnreadChatIndex(chats, chats[2].id))
    assertEquals(0, popopxNextUnreadChatIndex(chats, chats[3].id))
    assertEquals(0, popopxNextUnreadChatIndex(chats, "missing"))

    val readOnly = listOf(chat(5), chat(6))
    assertNull(popopxNextUnreadChatIndex(readOnly, null))
    assertNull(popopxNextUnreadChatIndex(emptyList(), null))
  }

  @Test
  fun unreadPredicateCoversUnreadCountAndUnreadChatFlag() {
    assertTrue(popopxChatHasUnread(chat(1, Chat.ChatStats(unreadCount = 1))))
    assertTrue(popopxChatHasUnread(chat(2, Chat.ChatStats(unreadCount = 0, unreadChat = true))))
    assertFalse(popopxChatHasUnread(chat(3)))
  }

  @Test
  fun chatRowLazyIndexOffsetsForLeadingHeaderAndOptionalListItems() {
    assertEquals(4, popopxChatRowLazyIndex(2, membershipExpiredBannerVisible = false, hasAgentBar = false, showsIcebreaker = false))
    assertEquals(5, popopxChatRowLazyIndex(2, membershipExpiredBannerVisible = true, hasAgentBar = false, showsIcebreaker = false))
    assertEquals(6, popopxChatRowLazyIndex(2, membershipExpiredBannerVisible = true, hasAgentBar = true, showsIcebreaker = false))
    assertEquals(7, popopxChatRowLazyIndex(2, membershipExpiredBannerVisible = true, hasAgentBar = true, showsIcebreaker = true))
  }
}
