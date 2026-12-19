package chat.popopx.app.chatlist

import chat.popopx.common.model.*
import chat.popopx.common.views.chatlist.popopxDismissIcebreaker
import chat.popopx.common.views.chatlist.popopxHasConversationChats
import chat.popopx.common.views.chatlist.popopxIcebreakerDismissedFor
import chat.popopx.common.views.chatlist.popopxShowsIcebreaker
import kotlinx.datetime.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// The first-run guide and the Private notes row must coexist on a fresh account, and a dismissed guide
// must stay dismissed for that profile only. This pins the gate the Messages list feeds — the reported
// regression was a device-global dismissal boolean hiding the guide for brand-new profiles, which no
// account-scoped store can reproduce: an id the store has never recorded is never dismissed.
class PopopxIcebreakerGateTest {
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

  private fun directChat(id: Long, items: List<ChatItem> = emptyList()): Chat {
    val name = "contact-$id"
    val profile = LocalProfile.sampleData.copy(profileId = id, displayName = name, fullName = name)
    val contact = Contact.sampleData.copy(contactId = id, localDisplayName = name, profile = profile)
    return Chat(remoteHostId = null, chatInfo = ChatInfo.Direct(contact), chatItems = items)
  }

  private fun messageItem(seed: Long): ChatItem =
    ChatItem(
      CIDirection.DirectRcv(),
      CIMeta.getSample(seed, Clock.System.now(), "", CIStatus.RcvRead()),
      CIContent.RcvDirectE2EEInfo(E2EEInfo(pqEnabled = false)),
      reactions = listOf()
    )

  @Test
  fun aFreshAccountShowsTheGuideNextToThePrivateNotesRow() {
    // What the Messages list holds on a fresh account once the hidden machine chats are filtered out:
    // the seeded Local notes folder alone. Nothing in it may flip the guide off.
    val visible = listOf(notesChat())
    assertFalse(popopxHasConversationChats(visible))
    assertTrue(
      popopxShowsIcebreaker(
        isAndroid = true, searching = false, hasConversationChats = false, filtered = false,
        dismissed = popopxIcebreakerDismissedFor(stored = null, userId = 1L),
      )
    )
  }

  @Test
  fun onlyRealConversationsSuppressTheGuide() {
    // A contact with an actual message is a conversation …
    assertTrue(popopxHasConversationChats(listOf(notesChat(), directChat(7, listOf(messageItem(1))))))
    assertFalse(
      popopxShowsIcebreaker(
        isAndroid = true, searching = false, hasConversationChats = true, filtered = false, dismissed = false,
      )
    )
    // … a seeded contact with no messages is not (control: same fixture, guide stays reachable).
    assertFalse(popopxHasConversationChats(listOf(notesChat(), directChat(7))))
  }

  @Test
  fun everyOtherGateStillClosesTheGuide() {
    assertFalse(popopxShowsIcebreaker(isAndroid = false, searching = false, hasConversationChats = false, filtered = false, dismissed = false))
    assertFalse(popopxShowsIcebreaker(isAndroid = true, searching = true, hasConversationChats = false, filtered = false, dismissed = false))
    assertFalse(popopxShowsIcebreaker(isAndroid = true, searching = false, hasConversationChats = false, filtered = true, dismissed = false))
    assertFalse(popopxShowsIcebreaker(isAndroid = true, searching = false, hasConversationChats = false, filtered = false, dismissed = true))
  }

  @Test
  fun dismissalIsScopedToTheProfileThatMadeIt() {
    val stored = popopxDismissIcebreaker(null, 7L)
    assertEquals("7", stored)
    assertTrue(popopxIcebreakerDismissedFor(stored, 7L))
    // The new profile on the same install shares the preference but not the dismissal.
    assertFalse(popopxIcebreakerDismissedFor(stored, 8L))
    assertFalse(popopxIcebreakerDismissedFor(null, 8L))
    assertFalse(popopxIcebreakerDismissedFor("", 8L))
    // While the active user is unresolved the stored list is not consulted either way.
    assertFalse(popopxIcebreakerDismissedFor(stored, userId = null))
  }

  @Test
  fun dismissalPersistsIdempotentlyAndToleratesForeignFragments() {
    assertEquals("7", popopxDismissIcebreaker("7", 7L))
    assertEquals("7,9", popopxDismissIcebreaker("7", 9L))
    assertEquals("3,5,7,9", popopxDismissIcebreaker("9,x,7,-1,3", 5L))
    assertEquals("9,x,7,-1,3", popopxDismissIcebreaker("9,x,7,-1,3", 9L))
    assertEquals("", popopxDismissIcebreaker(null, userId = null))
  }
}
