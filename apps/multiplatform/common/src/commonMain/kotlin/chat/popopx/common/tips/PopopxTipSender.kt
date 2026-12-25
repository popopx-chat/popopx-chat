package chat.popopx.common.tips

import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.ComposedMessage
import chat.popopx.common.model.MsgContent

// The receipt goes out as a plain DM through the existing E2E session — authenticity is the messaging
// layer's job, the frame is not signed. Same spelling of the FFI call as PopopxEcoHostSender: the returned
// items must be pushed into the model by hand or the row exists on the server but not in the open chat.

object PopopxTipSender {
  suspend fun deliver(contactId: Long, text: String): Boolean {
    val chat = ChatModel.getContactChat(contactId) ?: return false
    val cInfo = chat.chatInfo
    val rhId = chat.remoteHostId
    val items = ChatModel.controller.apiSendMessages(
      rh = rhId,
      type = cInfo.chatType,
      id = cInfo.apiId,
      scope = cInfo.groupChatScope(),
      sendAsGroup = cInfo.sendAsGroup,
      live = false,
      ttl = null,
      sign = false,
      composedMessages = listOf(ComposedMessage(null, null, MsgContent.MCText(text), mapOf()))
    )
    if (items.isNullOrEmpty()) return false
    for (item in items) ChatModel.chatsContext.addChatItem(rhId, item.chatInfo, item.chatItem)
    return true
  }
}
