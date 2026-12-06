package chat.popopx.common.cfgsec

import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatType
import chat.popopx.common.model.MsgFilter
import chat.popopx.common.platform.chatModel

// The identity of the internal configuration conversations, ported from
// `PopopxServerConfigStore.swift:170-263` (typed refs, name marker) and `ChatModel.swift:1246-1270`
// (which stored refs still count). Two independent witnesses decide whether a chat must stay hidden:
//
//   - the typed ref this device wrote when it joined and silenced the chat itself, and
//   - the channel's deployed name marker, which also covers a join whose settings write failed or a
//     conversation reached by another route.
//
// The typed ref keys the kind of id (`c:` contact, `g:` group) because the two id sequences are
// independent: hiding by a bare number once let the service account's contact id hide a user group
// that happened to carry the same number.

/** A system config conversation, typed. Nil for chat kinds this mechanism never joins. */
sealed class PopopxSystemChatRef {
  abstract val rawValue: String

  data class Contact(val id: Long) : PopopxSystemChatRef() {
    override val rawValue: String get() = "c:$id"
  }

  data class Group(val id: Long) : PopopxSystemChatRef() {
    override val rawValue: String get() = "g:$id"
  }

  companion object {
    fun of(chatType: ChatType, apiId: Long?): PopopxSystemChatRef? = when (chatType) {
      ChatType.Direct -> apiId?.let { Contact(it) }
      ChatType.Group -> apiId?.let { Group(it) }
      else -> null
    }

    fun fromRaw(raw: String): PopopxSystemChatRef? {
      val parts = raw.split(":", limit = 2)
      if (parts.size != 2) return null
      val id = parts[1].toLongOrNull() ?: return null
      return when (parts[0]) {
        "c" -> Contact(id)
        "g" -> Group(id)
        else -> null
      }
    }
  }
}

/**
 * The internal configuration channel's identity, as deployed. Matching is deliberately narrow (the
 * exact identifier, the identifier as a substring for decorated variants, and the deployed display
 * names; case- and whitespace-insensitive) so a user's own "System Config" conversation is not swept
 * in while a decorated official name still is.
 */
object PopopxSystemConfigChannel {
  const val IDENTIFIER = "popopx-sys-cfg"
  const val DISPLAY_NAME = "POPOPX System Config"
  const val SERVICE_DISPLAY_NAME = "POPOPX Config Service"

  fun matchesName(name: String?): Boolean {
    val normalized = name?.trim()?.lowercase().orEmpty()
    if (normalized.isEmpty()) return false
    return normalized == IDENTIFIER ||
      normalized.contains(IDENTIFIER) ||
      normalized == DISPLAY_NAME.lowercase() ||
      normalized.contains(SERVICE_DISPLAY_NAME.lowercase())
  }

  /** Every name a conversation can present: visible name, local alias and the profile names underneath. */
  fun matches(info: ChatInfo?): Boolean {
    if (info == null) return false
    if (matchesName(info.localDisplayName) || matchesName(info.displayName) || matchesName(info.fullName)) return true
    return when (info) {
      is ChatInfo.Direct -> matchesName(info.contact.profile.displayName) || matchesName(info.contact.profile.fullName)
      is ChatInfo.Group -> matchesName(info.groupInfo.groupProfile.displayName) || matchesName(info.groupInfo.groupProfile.fullName)
      else -> false
    }
  }
}

/**
 * The one gate every user-facing list and counter asks before showing a conversation. Hiding by the
 * channel's name as well is the product rule — the configuration channel is infrastructure and must
 * never surface, not even while its ref is unwritten (a failed settings write) or was lost.
 */
object PopopxSystemChatFilter {
  fun hides(info: ChatInfo?, refs: Set<PopopxSystemChatRef>): Boolean {
    if (info == null) return false
    if (PopopxSystemConfigChannel.matches(info)) return true
    val ref = PopopxSystemChatRef.of(info.chatType, info.apiId) ?: return false
    return refs.contains(ref)
  }
}

/**
 * The stored refs that still name a live, silenced chat. A ref can outlive the chat it named (a
 * re-created profile restarts the id sequences while the defaults survive), and a stale number alone
 * is what used to hide a user's own group; requiring the silenced flag makes such a ref inert.
 */
fun popopxSystemConfigRefs(): Set<PopopxSystemChatRef> {
  val userId = chatModel.currentUser.value?.userId ?: return emptySet()
  val stored = PopopxServerConfigStore.shared.systemConfigChatRefs(userId) { legacyId ->
    val directSilenced = chatModel.chats.value
      .firstOrNull { it.chatInfo.chatType == ChatType.Direct && it.chatInfo.apiId == legacyId }
      ?.chatInfo?.chatSettings?.enableNtfs == MsgFilter.None
    val groupSilenced = chatModel.chats.value
      .firstOrNull { it.chatInfo.chatType == ChatType.Group && it.chatInfo.apiId == legacyId }
      ?.chatInfo?.chatSettings?.enableNtfs == MsgFilter.None
    when {
      directSilenced == groupSilenced -> null
      directSilenced -> PopopxSystemChatRef.Contact(legacyId)
      else -> PopopxSystemChatRef.Group(legacyId)
    }
  }
  return stored.filter { ref ->
    chatModel.chats.value.any { chat ->
      PopopxSystemChatRef.of(chat.chatInfo.chatType, chat.chatInfo.apiId) == ref &&
        chat.chatInfo.chatSettings?.enableNtfs == MsgFilter.None
    }
  }.toSet()
}

/** Whether one conversation is infrastructure and must never be drawn. Both platforms. */
fun popopxServerConfigHiddenInfo(info: ChatInfo?): Boolean =
  info != null && PopopxSystemChatFilter.hides(info, popopxSystemConfigRefs())
