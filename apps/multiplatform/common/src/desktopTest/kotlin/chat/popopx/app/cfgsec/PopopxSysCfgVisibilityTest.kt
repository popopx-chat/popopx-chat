package chat.popopx.app.cfgsec

import androidx.compose.runtime.mutableStateOf
import chat.popopx.common.cfgsec.PopopxOfficialConfigLinks
import chat.popopx.common.cfgsec.PopopxServerConfigStore
import chat.popopx.common.cfgsec.popopxOfficialConfigContactHides
import chat.popopx.common.cfgsec.popopxOfficialConfigNameHides
import chat.popopx.common.cfgsec.popopxSystemConfigChatHides
import chat.popopx.common.model.*
import chat.popopx.common.views.chat.group.popopxContactsToAdd
import chat.popopx.common.views.chatlist.ActiveFilter
import chat.popopx.common.views.chatlist.PresetTagKind
import chat.popopx.common.views.chatlist.filteredChats
import chat.popopx.common.views.contacts.popopxArchivedContactChat
import chat.popopx.common.views.contacts.popopxChannelChat
import chat.popopx.common.views.contacts.popopxContactChat
import chat.popopx.common.views.contacts.popopxContactRequestChats
import chat.popopx.common.views.contacts.popopxRecentContacts
import chat.popopx.common.views.contacts.popopxServiceAccountChat
import chat.popopx.common.views.newchat.ContactType
import chat.popopx.common.views.newchat.filterContactTypes
import chat.popopx.common.views.newchat.hasConversations
import chat.popopx.common.views.tabs.popopxChatsUnread
import kotlinx.datetime.Clock
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// The official configuration channel is invisible by construction: this suite pins every list, picker
// and badge the hidden-chat predicate feeds. The predicate is supplied explicitly because the real one
// is store-backed and Android-only — it answers false on desktop by design, so a desktopTest can hold
// the exclusion only through a supplied lambda. Every hidden case carries a control on the same fixture
// with a predicate that hides nothing, so a failure of the fixture itself cannot pass as a green gate.
class PopopxSysCfgVisibilityTest {
  private val hiddenIds = setOf(900L, 901L, 902L, 903L, 904L)
  private val hidden: (Chat) -> Boolean = { it.chatInfo.apiId in hiddenIds }

  @BeforeTest
  fun resetOpenChat() {
    ChatModel.chatId.value = null
  }

  private fun directChat(
    id: Long,
    name: String = "contact-$id",
    settings: ChatSettings = ChatSettings.defaults,
    stats: Chat.ChatStats = Chat.ChatStats(),
    chatDeleted: Boolean = false,
    contactLink: String? = null,
  ): Chat {
    val profile = LocalProfile.sampleData.copy(profileId = id, displayName = name, fullName = name, contactLink = contactLink)
    val contact = Contact.sampleData.copy(
      contactId = id,
      localDisplayName = name,
      profile = profile,
      chatSettings = settings,
      chatDeleted = chatDeleted,
    )
    return Chat(remoteHostId = null, chatInfo = ChatInfo.Direct(contact), chatItems = emptyList(), chatStats = stats)
  }

  private fun groupChat(
    id: Long,
    name: String = "group-$id",
    settings: ChatSettings = ChatSettings.defaults,
    stats: Chat.ChatStats = Chat.ChatStats(),
  ): Chat {
    val info = GroupInfo.sampleData.copy(groupId = id, localDisplayName = name, chatSettings = settings)
    return Chat(remoteHostId = null, chatInfo = ChatInfo.Group(info, groupChatScope = null), chatItems = emptyList(), chatStats = stats)
  }

  private fun channelChat(id: Long, name: String = "channel-$id"): Chat {
    val info = GroupInfo.sampleData.copy(groupId = id, useRelays = true, localDisplayName = name)
    return Chat(remoteHostId = null, chatInfo = ChatInfo.Group(info, groupChatScope = null), chatItems = emptyList())
  }

  /** The channel row as the device drew it: "popopx-sys-cfg / POPOPX System Config". */
  private fun namedChannelChat(
    id: Long,
    displayName: String = "popopx-sys-cfg",
    fullName: String = "POPOPX System Config",
  ): Chat {
    val info = GroupInfo.sampleData.copy(
      groupId = id,
      useRelays = true,
      localDisplayName = displayName,
      localAlias = "",
      groupProfile = GroupProfile.sampleData.copy(displayName = displayName, fullName = fullName),
    )
    return Chat(remoteHostId = null, chatInfo = ChatInfo.Group(info, groupChatScope = null), chatItems = emptyList())
  }

  private fun notesChat(id: Long = 1): Chat {
    val now = Clock.System.now()
    return Chat(
      remoteHostId = null,
      chatInfo = ChatInfo.Local(
        NoteFolder(noteFolderId = id, favorite = false, unread = false, createdAt = now, updatedAt = now, chatTs = now)
      ),
      chatItems = emptyList(),
    )
  }

  private fun requestChat(id: Long, name: String = "request-$id"): Chat {
    val request = UserContactRequest(
      contactRequestId = id,
      cReqChatVRange = VersionRange(1, 1),
      localDisplayName = name,
      profile = LocalProfile.sampleData.copy(profileId = id, displayName = name, fullName = name),
      createdAt = Clock.System.now(),
      updatedAt = Clock.System.now(),
    )
    return Chat(remoteHostId = null, chatInfo = ChatInfo.ContactRequest(request), chatItems = emptyList())
  }

  private fun ids(chats: List<Chat>): List<String> = chats.map { it.id }

  private fun filtered(
    chats: List<Chat>,
    searchText: String = "",
    activeFilter: ActiveFilter? = null,
    linkIds: Set<String> = emptySet(),
    hidden: (Chat) -> Boolean = this.hidden,
  ): List<Chat> = filteredChats(
    searchShowingPopopxLink = mutableStateOf(false),
    searchChatFilteredByPopopxLink = mutableStateOf(linkIds),
    searchText = searchText,
    chats = chats,
    activeFilter = activeFilter,
    hidden = hidden,
  )

  @Test
  fun messagesListHidesSysCfgInEveryBranch() {
    val visible = directChat(11, "alice")
    val hiddenDirect = directChat(900, "sys-cfg-bot")
    val hiddenGroup = groupChat(901, "sys-cfg-group")
    val all = listOf(visible, hiddenDirect, hiddenGroup)

    // 全部: base list, including after the preset predicates pass.
    assertEquals(listOf(visible.id), ids(filtered(all)))
    assertEquals(listOf(visible.id), ids(filtered(all, activeFilter = ActiveFilter.PresetTag(PresetTagKind.CONTACTS))))

    // 搜索浮层: a query that matches the hidden chat's own name still returns nothing.
    assertEquals(listOf(visible.id), ids(filtered(all, searchText = "alice")))
    assertTrue(ids(filtered(all, searchText = "sys-cfg")).isEmpty())

    // Link-driven search: even an exact id set naming the hidden chats resolves to no rows.
    assertTrue(ids(filtered(all, linkIds = setOf(hiddenDirect.id, hiddenGroup.id))).isEmpty())
    assertEquals(listOf(visible.id), ids(filtered(all, linkIds = setOf(visible.id, hiddenDirect.id))))

    // 未读筛选: a hidden chat with unread messages never matches.
    val visibleUnread = directChat(12, "bob", stats = Chat.ChatStats(unreadCount = 1))
    val hiddenUnread = directChat(900, "sys-cfg-bot", stats = Chat.ChatStats(unreadCount = 4))
    val unreadFiltered = filtered(listOf(visibleUnread, hiddenUnread), activeFilter = ActiveFilter.Unread)
    assertEquals(listOf(visibleUnread.id), ids(unreadFiltered))
  }

  @Test
  fun contactsCategoriesHideSysCfg() {
    val visible = directChat(21, "alice")
    val hiddenDirect = directChat(900, "sys-cfg-bot")

    // 新连接 / 联系人分类
    assertTrue(popopxContactChat(visible, hidden, { false }))
    assertFalse(popopxContactChat(hiddenDirect, hidden, { false }))
    assertTrue(popopxContactChat(hiddenDirect, { false }, { false })) // control: same fixture, nothing hidden

    // 群组
    val group = groupChat(22, "team")
    val hiddenGroup = groupChat(901, "sys-cfg-group")
    assertTrue(popopxContactChat(group, hidden, { false }))
    assertFalse(popopxContactChat(hiddenGroup, hidden, { false }))
    assertTrue(popopxContactChat(hiddenGroup, { false }, { false })) // control

    // 频道
    val channel = channelChat(23)
    val hiddenChannel = channelChat(902)
    assertTrue(popopxChannelChat(channel, hidden))
    assertFalse(popopxChannelChat(hiddenChannel, hidden))
    assertTrue(popopxChannelChat(hiddenChannel, { false })) // control

    // 服务号 (the eco session is injected so the test does not depend on keychain state)
    val hiddenService = directChat(900, "sys-cfg-bot")
    assertTrue(popopxServiceAccountChat(visible, hidden, { true }))
    assertFalse(popopxServiceAccountChat(hiddenService, hidden, { true }))
    assertTrue(popopxServiceAccountChat(hiddenService, { false }, { true })) // control

    // 已归档
    val deleted = directChat(24, "gone", chatDeleted = true)
    val hiddenDeleted = directChat(903, "sys-cfg-bot", chatDeleted = true)
    assertTrue(popopxArchivedContactChat(deleted, hidden))
    assertFalse(popopxArchivedContactChat(hiddenDeleted, hidden))
    assertTrue(popopxArchivedContactChat(hiddenDeleted, { false })) // control

    // Pending requests category (feeds the list and its search alike).
    val request = requestChat(25)
    val hiddenRequest = requestChat(904)
    assertEquals(listOf(request.id), ids(popopxContactRequestChats(listOf(request, hiddenRequest), hidden)))
    assertEquals(2, popopxContactRequestChats(listOf(request, hiddenRequest), { false }).size) // control

    // 最近联系人
    assertEquals(
      listOf(visible.id),
      ids(popopxRecentContacts(listOf(visible, hiddenDirect), hidden = hidden, hasEcoSession = { false })),
    )
    assertEquals(2, popopxRecentContacts(listOf(visible, hiddenDirect), hidden = { false }, hasEcoSession = { false }).size) // control
  }

  @Test
  fun newChatPickersNeverOfferSysCfg() {
    val visible = directChat(31, "alice")
    val hiddenDirect = directChat(900, "sys-cfg-bot")
    val baseTypes = listOf(ContactType.CARD, ContactType.CONTACT_WITH_REQUEST, ContactType.REQUEST, ContactType.RECENT)

    assertEquals(listOf(visible.id), ids(filterContactTypes(listOf(visible, hiddenDirect), baseTypes, hidden)))
    assertEquals(2, filterContactTypes(listOf(visible, hiddenDirect), baseTypes, { false }).size) // control

    // The archive picker goes through the same builder with CHAT_DELETED.
    val deleted = directChat(32, "gone", chatDeleted = true)
    val hiddenDeleted = directChat(903, "sys-cfg-bot", chatDeleted = true)
    assertEquals(listOf(deleted.id), ids(filterContactTypes(listOf(deleted, hiddenDeleted), listOf(ContactType.CHAT_DELETED), hidden)))

    // The add-group-members picker must not offer the hidden chat's contact either.
    assertEquals(
      listOf(visible.chatInfo.apiId),
      popopxContactsToAdd(listOf(visible, hiddenDirect), emptySet(), "", hidden).map { it.contactId },
    )
    assertEquals(2, popopxContactsToAdd(listOf(visible, hiddenDirect), emptySet(), "", { false }).size) // control
  }

  @Test
  fun badgesNeverCountSysCfgUnread() {
    val all = directChat(41, "alice", stats = Chat.ChatStats(unreadCount = 3))
    val mentions = directChat(
      42, "bob",
      settings = ChatSettings(enableNtfs = MsgFilter.Mentions, sendRcpts = null, favorite = false),
      stats = Chat.ChatStats(unreadCount = 5, unreadMentions = 2),
    )
    val muted = directChat(
      43, "muted",
      settings = ChatSettings(enableNtfs = MsgFilter.None, sendRcpts = null, favorite = false),
      stats = Chat.ChatStats(unreadCount = 9),
    )
    val hiddenAll = directChat(900, "sys-cfg-bot", stats = Chat.ChatStats(unreadCount = 40))
    val hiddenMentions = groupChat(
      901, "sys-cfg-group",
      settings = ChatSettings(enableNtfs = MsgFilter.Mentions, sendRcpts = null, favorite = false),
      stats = Chat.ChatStats(unreadCount = 30, unreadMentions = 6),
    )
    val chats = listOf(all, mentions, muted, hiddenAll, hiddenMentions)

    assertEquals(3 + 2, popopxChatsUnread(chats, hidden))
    // Control: without the predicate the badge would read the hidden chats' counters (40 + 6).
    assertEquals(3 + 2 + 40 + 6, popopxChatsUnread(chats, { false }))
  }

  @Test
  fun onboardingEmptyStateTreatsOnlySysCfgAsEmpty() {
    val hiddenDirect = directChat(900, "sys-cfg-bot")
    assertFalse(hasConversations(listOf(hiddenDirect), hidden))
    assertTrue(hasConversations(listOf(hiddenDirect), { false })) // control
    assertTrue(hasConversations(listOf(hiddenDirect, directChat(51, "alice")), hidden))
  }

  @Test
  fun thePrivateNotesRowSurvivesTheSeededIdCollision() {
    // The value a fresh profile carries once its first seeding pass completes, in the bare shape earlier
    // builds wrote: the official channel's group 1 and the service account's contact 3. The seeded note
    // folder is id 1 in its own namespace — the collision that removed the notes row from Messages.
    val defaults = cfgSettings()
    defaults.putString(PopopxServerConfigStore.SYSTEM_CONFIG_CHAT_IDS, """{"1":[1,3]}""")
    val stored = PopopxServerConfigStore(defaults).systemConfigChatIds(1L)
    val collision: (Chat) -> Boolean = { popopxSystemConfigChatHides(stored, it.chatInfo.chatType, it.chatInfo.apiId) }

    val notes = notesChat(1)
    val channel = groupChat(1, "official-channel")
    val bot = directChat(3, "official-bot")
    val alice = directChat(11, "alice")
    val all = listOf(notes, channel, bot, alice)

    // Messages: the notes row is drawn and the two seeded rows are not. Control: without the predicate all
    // four fixture rows are drawn, so a fixture that hides everything cannot pass as this being green.
    assertEquals(listOf(notes.id, alice.id), ids(filtered(all, hidden = collision)))
    assertEquals(4, filtered(all, hidden = { false }).size)

    // The notes category chip reads the same predicate, so it keeps the row and only the row.
    assertEquals(
      listOf(notes.id),
      ids(filtered(all, activeFilter = ActiveFilter.PresetTag(PresetTagKind.NOTES), hidden = collision)),
    )

    // Click routing: noteFolderChatAction feeds exactly these two values into openChat — the notes chat
    // type and the folder id — which is what opens the local encrypted notes screen.
    assertEquals(ChatType.Local, notes.chatInfo.chatType)
    assertEquals(1L, notes.chatInfo.apiId)
  }

  @Test
  fun theConfigServiceContactIsRecognisedByItsAddressAlone() {
    val botUri = PopopxOfficialConfigLinks.BOT_URI
    val bare = botUri.substringBefore("?")
    fun config(link: String?) = directChat(905, "POPOPX Config Service", contactLink = link).chatInfo

    // The address the seeding pass dialled is the identity, with and without its `?c=` server key: the
    // keyhash names the server's key, not the account, so a re-keyed form of the same address is the same
    // account. Names are served by the peer and can change, so nothing here reads a display name.
    assertTrue(botUri != bare, "the shipped form carries the ?c= query, making the bare-form case meaningful")
    assertTrue(popopxOfficialConfigContactHides(config(botUri)), "keyed form")
    assertTrue(popopxOfficialConfigContactHides(config(bare)), "bare form")
    assertTrue(popopxOfficialConfigContactHides(config("$bare?c=" + "A".repeat(43))), "re-keyed form of the same address")

    // Nothing else matches: a different account on the same server, the same fragment on another server,
    // no link at all, and a group row — the channel has no contact link to recognise.
    val fragment = botUri.substringAfter("#").substringBefore("?")
    assertFalse(popopxOfficialConfigContactHides(config(botUri.substringBefore("#") + "#SomeOtherAccount?c=x")))
    assertFalse(popopxOfficialConfigContactHides(config("https://smp1.example.invalid/a#$fragment?c=x")))
    assertFalse(popopxOfficialConfigContactHides(config(null)))
    assertFalse(popopxOfficialConfigContactHides(groupChat(906, "sys-cfg-group").chatInfo))

    // The other deployed address shape: a `/contact#/` link has no per-account fragment, so the whole
    // string (query included) is the identity, mirroring the payment bot's contact match.
    val contactForm = "https://smp4.example.invalid/contact#/AbCdEf?c=k"
    assertTrue(popopxOfficialConfigContactHides(config(contactForm), botUri = contactForm))
  }

  @Test
  fun theDeployedConfigNamesAreRecognisedAndTheNeighboursAreNot() {
    // The exact rows Round 7 drew on the device: the service account's contact name, and the channel's
    // "displayName / fullName" composite. Matched case-insensitively per name part, and nothing else — the
    // payment bot and lookalikes stay visible, because this test can only hide a row and never may more.
    assertEquals(
      listOf("POPOPX Config Service", "popopx-sys-cfg", "POPOPX System Config"),
      PopopxOfficialConfigLinks.OFFICIAL_DISPLAY_NAMES,
    )
    assertTrue(popopxOfficialConfigNameHides(listOf("POPOPX Config Service")))
    assertTrue(popopxOfficialConfigNameHides(listOf(" popopx config service ")), "trimmed and case-folded")
    assertTrue(popopxOfficialConfigNameHides(listOf("popopx-sys-cfg", "POPOPX System Config")))
    assertFalse(popopxOfficialConfigNameHides(listOf("POPOPX Payment Bot")))
    assertFalse(popopxOfficialConfigNameHides(listOf("POPOPX Config", "POPOPX Config Service Extra")))
    assertFalse(popopxOfficialConfigNameHides(emptyList()))

    // The ChatInfo form reads the drawn label — including the composite the channel row carries.
    val channel = namedChannelChat(921)
    assertEquals("popopx-sys-cfg / POPOPX System Config", channel.chatInfo.chatViewName, "the drawn label is what is read")
    assertTrue(popopxOfficialConfigNameHides(directChat(920, "POPOPX Config Service").chatInfo))
    assertTrue(popopxOfficialConfigNameHides(channel.chatInfo))
    assertFalse(popopxOfficialConfigNameHides(directChat(922, "POPOPX Payment Bot").chatInfo))
  }

  @Test
  fun thePreRecordConfigRowsAreHiddenByNameAcrossMessagesAndContacts() {
    // Round 7's device state: both conversations exist and no id is recorded; the bot's contact row carries no
    // address (the device's contact info page has no 联系人地址 row), so names are the only local identity
    // left. The name term is a display predicate like the two before it, so it feeds every surface the earlier
    // tests pin — and the payment bot and ordinary contacts survive it.
    val hidden: (Chat) -> Boolean = { popopxOfficialConfigNameHides(it.chatInfo) }
    val bot = directChat(900, "POPOPX Config Service")
    val channel = namedChannelChat(901)
    val payment = directChat(15, "POPOPX Payment Bot")
    val alice = directChat(11, "alice")
    val all = listOf(bot, channel, payment, alice)

    // Messages: the base list and the search overlay.
    assertEquals(listOf(payment.id, alice.id), ids(filtered(all, hidden = hidden)))
    assertEquals(emptyList(), ids(filtered(all, searchText = "Config", hidden = hidden)))
    assertEquals(listOf(bot.id, channel.id), ids(filtered(all, searchText = "Config", hidden = { false }))) // control

    // Contacts: the A–Z categories, the channel category and the 最近 strip.
    assertTrue(popopxContactChat(alice, hidden))
    assertFalse(popopxContactChat(bot, hidden))
    assertTrue(popopxContactChat(bot, { false })) // control
    assertFalse(popopxChannelChat(channel, hidden))
    assertTrue(popopxChannelChat(channel, { false })) // control
    assertFalse(popopxServiceAccountChat(bot, hidden, { false }))
    assertEquals(
      listOf(payment.id, alice.id),
      ids(popopxRecentContacts(all, hidden = hidden, hasEcoSession = { false })),
    )
    assertEquals(3, popopxRecentContacts(all, hidden = { false }, hasEcoSession = { false }).size) // control

    // Pickers: the new-chat contact list and the group-member candidates.
    assertEquals(listOf(payment.id, alice.id), ids(filterContactTypes(all, listOf(ContactType.RECENT), hidden = hidden)))
    assertEquals(3, filterContactTypes(all, listOf(ContactType.RECENT), hidden = { false }).size) // control
    assertEquals(
      // The picker sorts by lowercase display name before returning, so alice precedes the payment bot.
      listOf(alice.chatInfo.apiId, payment.chatInfo.apiId),
      popopxContactsToAdd(all, emptySet(), "", hidden).map { it.contactId },
    )
    assertEquals(3, popopxContactsToAdd(all, emptySet(), "", { false }).size) // control

    // Badges: a hidden chat's unread counter never reaches the total.
    val unread = listOf(
      directChat(41, "bob", stats = Chat.ChatStats(unreadCount = 1)),
      bot.copy(chatStats = Chat.ChatStats(unreadCount = 2)),
    )
    assertEquals(1, popopxChatsUnread(unread, hidden))
    assertEquals(3, popopxChatsUnread(unread, { false })) // control
  }

  @Test
  fun aSilentlyJoinedConfigContactIsStoredButInvisibleInContactsAndPickers() {
    // The state a real install leaves behind: the conversations are in the model and the service account's
    // id is recorded in the store. One direct row also carries the official address — a join from a build
    // that never recorded ids leaves exactly this row, and it is the row the device drew in Contacts — so
    // both terms of the production predicate are exercised on one fixture set.
    val defaults = cfgSettings()
    defaults.putString(PopopxServerConfigStore.SYSTEM_CONFIG_CHAT_IDS, """{"1":["direct:900","group:901"]}""")
    val stored = PopopxServerConfigStore(defaults).systemConfigChatIds(1L)
    val hidden: (Chat) -> Boolean = {
      popopxSystemConfigChatHides(stored, it.chatInfo.chatType, it.chatInfo.apiId) ||
        popopxOfficialConfigContactHides(it.chatInfo)
    }

    val storedBot = directChat(900, "POPOPX Config Service", contactLink = PopopxOfficialConfigLinks.BOT_URI)
    val unrecordedBot = directChat(907, "popopx-sys-cfg", contactLink = PopopxOfficialConfigLinks.BOT_URI)
    val channelById = groupChat(901, "official-channel")
    val alice = directChat(11, "alice")
    val all = listOf(storedBot, unrecordedBot, channelById, alice)

    // Silently connected and stored: every row is in the model, and computing the visibility answer leaves
    // the store record byte-identical — hiding is a display predicate, never a deletion, so the handler
    // still receives, verifies and applies frames from these conversations.
    assertEquals(4, all.size)
    assertEquals(stored, PopopxServerConfigStore(defaults).systemConfigChatIds(1L))

    // Contacts tab: main list, recents strip and search all draw only the ordinary contact.
    assertEquals(listOf(alice.id), ids(all.filter { popopxContactChat(it, hidden) }))
    assertEquals(listOf(alice.id), ids(popopxRecentContacts(all, hidden = hidden)))
    assertEquals(emptyList(), ids(filtered(all, searchText = "POPOPX", hidden = hidden)))
    assertEquals(emptyList(), ids(filtered(all, searchText = "sys-cfg", hidden = hidden)))

    // Pickers: the new-chat contact list, the group-member candidates and the forward/share list.
    assertEquals(listOf(alice.id), ids(filterContactTypes(all, listOf(ContactType.RECENT), hidden = hidden)))
    assertEquals(listOf(alice.chatInfo.apiId), popopxContactsToAdd(all, emptySet(), "", hidden = hidden).map { it.contactId })
    assertEquals(listOf(alice.id), ids(filtered(all, hidden = hidden)))

    // Controls on the same fixtures: with a predicate that hides nothing every row is present, so a
    // fixture that vanished for an unrelated reason cannot pass as this being green.
    assertEquals(4, all.filter { popopxContactChat(it, hidden = { false }) }.size)
    assertEquals(3, popopxRecentContacts(all, hidden = { false }).size)
    assertEquals(3, filterContactTypes(all, listOf(ContactType.RECENT), hidden = { false }).size)
    assertEquals(3, popopxContactsToAdd(all, emptySet(), "", hidden = { false }).size)
    assertEquals(4, filtered(all, hidden = { false }).size)
  }
}
