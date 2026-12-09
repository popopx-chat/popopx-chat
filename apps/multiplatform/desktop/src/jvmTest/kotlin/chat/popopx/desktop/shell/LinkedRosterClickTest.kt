package chat.popopx.desktop.shell

import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.Contact
import chat.popopx.common.model.GroupInfo
import chat.popopx.common.model.GroupProfile
import chat.popopx.common.model.GroupType
import chat.popopx.common.model.PublicGroupProfile
import chat.popopx.desktop.pairing.PopopxDeviceSync
import chat.popopx.desktop.pairing.PopopxLinkedRosterRow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LinkedRosterClickTest {
  private fun rosterRow(kind: PopopxDeviceSync.Kind, id: String): PopopxLinkedRosterRow =
    PopopxLinkedRosterRow(kind, id, "row", null, active = true, deleted = false, updatedAtMs = 0)

  private fun directChat(apiId: Long, contactCard: Boolean = false): Chat {
    val contact = Contact.sampleData.copy(contactId = apiId)
    val info = if (contactCard) {
      // A contact card reaches the contact branch, then must still be refused by the card check.
      ChatInfo.Direct(contact.copy(activeConn = null, profile = contact.profile.copy(contactLink = "simplex:/contact#x")))
    } else {
      ChatInfo.Direct(contact)
    }
    return Chat.sampleData.copy(chatInfo = info)
  }

  private fun groupChat(apiId: Long, channel: Boolean): Chat = Chat.sampleData.copy(
    chatInfo = ChatInfo.Group(
      GroupInfo.sampleData.copy(
        groupId = apiId,
        groupProfile = GroupProfile.sampleData.copy(
          publicGroup = if (channel) PublicGroupProfile(GroupType.Channel, "", "public") else null,
        ),
      ),
      groupChatScope = null,
    ),
  )

  @Test
  fun contactsRowOpensTheDirectChatWithTheSameApiId() {
    val chat = directChat(7)
    assertEquals(chat, linkedRosterChatFor(rosterRow(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, "7"), listOf(chat)))
  }

  @Test
  fun kindFamiliesNeverCrossOpen() {
    val direct = directChat(7)
    val group = groupChat(7, channel = false)
    assertNull(linkedRosterChatFor(rosterRow(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, "7"), listOf(group)))
    assertNull(linkedRosterChatFor(rosterRow(PopopxDeviceSync.Kind.GROUPS_SNAPSHOT, "7"), listOf(direct)))
  }

  @Test
  fun groupsAndChannelsOnlyOpenTheirOwnChannelNess() {
    val group = groupChat(9, channel = false)
    val channel = groupChat(9, channel = true)
    assertEquals(group, linkedRosterChatFor(rosterRow(PopopxDeviceSync.Kind.GROUPS_SNAPSHOT, "9"), listOf(channel, group)))
    assertEquals(channel, linkedRosterChatFor(rosterRow(PopopxDeviceSync.Kind.CHANNELS_SNAPSHOT, "9"), listOf(group, channel)))
    assertNull(linkedRosterChatFor(rosterRow(PopopxDeviceSync.Kind.GROUPS_SNAPSHOT, "9"), listOf(channel)))
    assertNull(linkedRosterChatFor(rosterRow(PopopxDeviceSync.Kind.CHANNELS_SNAPSHOT, "9"), listOf(group)))
  }

  @Test
  fun contactCardsAndUnmatchedRowsStayUnopened() {
    assertNull(linkedRosterChatFor(rosterRow(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, "3"), listOf(directChat(3, contactCard = true))))
    assertNull(linkedRosterChatFor(rosterRow(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, "4"), listOf(directChat(7))))
    assertNull(linkedRosterChatFor(rosterRow(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, "history-1"), listOf(directChat(7))))
  }
}
