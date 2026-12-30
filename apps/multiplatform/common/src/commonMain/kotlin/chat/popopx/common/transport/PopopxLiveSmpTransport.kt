package chat.popopx.common.transport

import chat.popopx.common.channels.PopopxChannelPublishCarrier
import chat.popopx.common.channels.PopopxChannelPhoneWire
import chat.popopx.common.channels.PopopxChannelsCatalog
import chat.popopx.common.live.PopopxLiveLocalIdentity
import chat.popopx.common.live.PopopxLiveRoomHub
import chat.popopx.common.live.PopopxLiveTransport
import chat.popopx.common.live.PopopxLiveTransportFrame
import chat.popopx.common.live.PopopxLiveTransportWire
import chat.popopx.common.mesh.PopopxMeshBridgeProductionDelivery
import chat.popopx.common.model.AChatItem
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatController
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatModel
import chat.popopx.common.model.ChatType
import chat.popopx.common.model.ComposedMessage
import chat.popopx.common.model.MsgContent
import chat.popopx.common.model.PopopxSendOutcome
import chat.popopx.common.platform.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

/** SMP + XFTP transport for live rooms and phone channel catalogs. */
object PopopxLivePlatformTransport : PopopxLiveTransport {
  private const val TAG = "POPOPX_LIVE"
  private val sendExecutor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "popopx-live-send").apply { isDaemon = true }
  }
  private val scope = CoroutineScope(SupervisorJob() + sendExecutor.asCoroutineDispatcher())

  override fun sendFrame(frame: PopopxLiveTransportFrame, targetKind: String, targetId: String) {
    if (!ChatController.hasChatCtrl()) return
    scope.launch {
      try {
        val origin = frame.origin.ifBlank { PopopxLiveLocalIdentity.origin() }
        val outgoing = frame.copy(origin = origin, frameId = frame.frameId.ifBlank { "f.${System.currentTimeMillis()}" })
        val text = PopopxLiveTransportWire.encodeFrame(outgoing)
        val attempts = if (frame.op == "announce" || frame.op == "state") 2 else 6
        val sent = broadcastCarrier(text, targetKind, targetId, attempts)
        if (sent.first == 0) {
          Log.w(TAG, "live_frame_send_failed op=${frame.op} session=${frame.sessionId}")
        } else {
          Log.i(TAG, "live_frame_sent op=${frame.op} session=${frame.sessionId} targets=${sent.first} sent=${if (sent.second != null) 1 else 0}")
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w(TAG, "live_frame_send_error op=${frame.op} reason=${e::class.simpleName}")
      }
    }
  }

  override suspend fun uploadSegment(segmentId: String, ciphertext: ByteArray): String? =
    PopopxXftpTransferRuntime.uploadBytes(ciphertext, "seg").first

  override suspend fun downloadSegment(locator: String): ByteArray? =
    PopopxXftpTransferRuntime.downloadBytes(locator)

  suspend fun sendChannelCarrier(text: String, channelChat: Chat?): AChatItem? =
    broadcastCarrier(text, targetKind = "channel-direct", targetId = "", attempts = 8, includeGroupTarget = false).second

  private data class SendTarget(val chat: Chat)

  private suspend fun broadcastCarrier(
    text: String,
    targetKind: String,
    targetId: String,
    attempts: Int = 4,
    includeGroupTarget: Boolean = true,
  ): Pair<Int, AChatItem?> {
    if (!ChatController.hasChatCtrl()) return 0 to null
    val chats = ChatModel.chats.value
    val targets = LinkedHashMap<String, SendTarget>()
    if (includeGroupTarget && (targetKind == "group" || targetKind == "channel")) {
      chats.firstOrNull { it.chatInfo.id == targetId }?.let { targets[it.id] = SendTarget(it) }
    }
    for (chat in chats) {
      when (val info = chat.chatInfo) {
        is ChatInfo.Direct -> {
          if (info.contact.sndReady && info.contact.contactId > 0L) {
            targets[chat.id] = SendTarget(chat)
          }
        }
        is ChatInfo.Group -> {
          val matchesTarget = targetId.isNotBlank() && info.id == targetId
          if (includeGroupTarget && matchesTarget && !info.groupInfo.isChannel) {
            targets[chat.id] = SendTarget(chat)
          }
        }
        else -> Unit
      }
    }
    var sentCount = 0
    var firstItem: AChatItem? = null
    for (target in targets.values) {
      val item = sendToChat(target.chat, text, attempts)
      if (item != null) {
        sentCount += 1
        if (firstItem == null) firstItem = item
      }
    }
    return sentCount to firstItem
  }

  private suspend fun sendToChat(chat: Chat, text: String, attempts: Int): AChatItem? {
    val info = chat.chatInfo
    val composed = listOf(ComposedMessage(null, null, MsgContent.MCText(text), emptyMap()))
    var lastFailure: PopopxSendOutcome.Failed? = null
    val totalAttempts = attempts.coerceAtLeast(1)
    var attempt = 0
    while (attempt < totalAttempts) {
      val currentAttempt = attempt
      attempt += 1
      val outcome = try {
        when (info) {
          is ChatInfo.Direct -> ChatController.apiSendMessagesQuiet(
            rh = chat.remoteHostId,
            type = ChatType.Direct,
            id = info.apiId,
            scope = null,
            sendAsGroup = false,
            live = false,
            ttl = null,
            sign = false,
            composedMessages = composed,
          )
          is ChatInfo.Group -> ChatController.apiSendMessagesQuiet(
            rh = chat.remoteHostId,
            type = ChatType.Group,
            id = info.apiId,
            scope = info.groupChatScope(),
            sendAsGroup = info.sendAsGroup,
            live = false,
            ttl = null,
            sign = false,
            composedMessages = composed,
          )
          else -> null
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w(TAG, "carrier_send_error chat=${chat.id} reason=${e::class.simpleName}")
        null
      }
      when (outcome) {
        is PopopxSendOutcome.Sent -> return outcome.chatItems.firstOrNull()
        is PopopxSendOutcome.Failed -> {
          lastFailure = outcome
          if (outcome.contactNotReady && currentAttempt < totalAttempts - 1) {
            delay(400L)
          } else {
            break
          }
        }
        null -> {
          if (currentAttempt < totalAttempts - 1) delay(400L) else break
        }
      }
    }
    lastFailure?.let { outcome ->
      val direct = chat.chatInfo as? ChatInfo.Direct
      val contact = direct?.contact
      Log.w(
        TAG,
        "carrier_send_failed chat=${chat.id} not_ready=${if (outcome.contactNotReady) 1 else 0} " +
          "refused=${if (outcome.membershipRefused) 1 else 0} snd_ready=${if (contact?.sndReady == true) 1 else 0} " +
          "conn=${contact?.activeConn?.connStatus?.let { it::class.simpleName } ?: "none"} response=${outcome.responseType}",
      )
    }
    return null
  }
}

/** Entry point for the API receiver: decode a live/channel carrier, apply it, then delete the transient row. */
object PopopxLiveChannelInbound {
  private const val TAG = "POPOPX_LIVE"

  fun isCarrier(text: String): Boolean =
    PopopxLiveTransportWire.isCarrier(text) || PopopxChannelPhoneWire.isCarrier(text)

  suspend fun handleInbound(
    rhId: Long?,
    chatInfo: ChatInfo,
    itemId: Long,
    rawText: String,
    sent: Boolean,
  ): Boolean {
    val text = rawText.trim()
    if (!sent) {
      if (PopopxLiveTransportWire.isCarrier(text)) {
        val frame = PopopxLiveTransportWire.decodeFrame(text)
        if (frame != null) {
          val local = PopopxLiveLocalIdentity.origin()
          if (frame.origin != local) {
            try {
              PopopxLiveRoomHub.shared.onTransportFrame(frame)
            } catch (e: CancellationException) {
              throw e
            } catch (e: Throwable) {
              Log.w(TAG, "live_frame_ingest_error op=${frame.op} reason=${e::class.simpleName}")
            }
          }
        } else {
          Log.w(TAG, "live_frame_rejected chat=${chatInfo.apiId} item=$itemId")
        }
      } else if (PopopxChannelPhoneWire.isCarrier(text)) {
        val decoded = PopopxChannelPhoneWire.decodeCarrier(text)
        if (decoded != null) {
          val added = PopopxChannelsCatalog.addPhoneVideo(decoded.first, decoded.second.publisherPublicKey)
          Log.i(TAG, "phone_channel_item video=${decoded.first.id} accepted=${if (added) 1 else 0}")
        } else {
          Log.w(TAG, "phone_channel_item_rejected chat=${chatInfo.apiId} item=$itemId")
        }
      }
    }
    val discarded = PopopxMeshBridgeProductionDelivery.discardInternalItem(rhId, chatInfo, itemId)
    Log.i(TAG, "carrier_row_discarded chat=${chatInfo.apiId} item=$itemId discarded=${if (discarded) 1 else 0}")
    return discarded
  }
}
