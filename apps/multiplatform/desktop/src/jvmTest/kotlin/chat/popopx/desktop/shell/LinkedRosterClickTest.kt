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
import kotlin.test.assertNotEquals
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

  @Test
  fun aBindingOpensTheLocalChatEvenWhenItsApiIdDiffersFromThePhoneId() {
    // The auto-link bound phone row "7" to the local chat it connected (apiId 42); the phone's
    // database ids and this Mac's are two namespaces, so the binding must win over the id match.
    val bound = directChat(42)
    val samePhoneId = directChat(7)
    val row = rosterRow(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, "7").copy(localChatId = 42)
    assertEquals(bound, linkedRosterChatFor(row, listOf(samePhoneId, bound)))
  }

  @Test
  fun aStaleBindingFallsBackToTheSameApiIdMatch() {
    // The bound local chat is gone (deleted on this Mac): the shared-vault fallback still opens
    // a chat whose apiId equals the phone row id.
    val samePhoneId = directChat(7)
    val row = rosterRow(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, "7").copy(localChatId = 99)
    assertEquals(samePhoneId, linkedRosterChatFor(row, listOf(samePhoneId)))
  }

  @Test
  fun aBindingResolvesGroupRowsTheSameWay() {
    val bound = groupChat(77, channel = true)
    val row = rosterRow(PopopxDeviceSync.Kind.CHANNELS_SNAPSHOT, "9").copy(localChatId = 77)
    assertEquals(bound, linkedRosterChatFor(row, listOf(groupChat(9, channel = false), bound)))
  }

  @Test
  fun rosterIdentityLeadsWithAFullNameAndAlwaysCarriesThePhoneId() {
    val row = rosterRow(PopopxDeviceSync.Kind.CONTACTS_SNAPSHOT, "7")
    assertEquals("#7", linkedRosterIdentity(row))
    assertEquals(
      "Alice Doe · #7",
      linkedRosterIdentity(row.copy(name = "Alice", fullName = "Alice Doe")),
    )
    assertEquals(
      "#7",
      linkedRosterIdentity(row.copy(name = "Alice", fullName = "Alice")),
      "a full name that repeats the name adds nothing",
    )
    val twinA = row.copy(id = "7", name = "QA-Droid")
    val twinB = row.copy(id = "8", name = "QA-Droid")
    assertNotEquals(
      linkedRosterIdentity(twinA),
      linkedRosterIdentity(twinB),
      "rows that share a display name stay distinguishable by their phone id",
    )
  }
}
