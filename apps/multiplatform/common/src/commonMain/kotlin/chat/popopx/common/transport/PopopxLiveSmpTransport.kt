package chat.popopx.common.transport

import chat.popopx.common.channels.PopopxChannelPublishCarrier
import chat.popopx.common.channels.PopopxChannelPhoneWire
import chat.popopx.common.channels.PopopxChannelsCatalog
import chat.popopx.common.live.PopopxDeterministicSegmentTransport
import chat.popopx.common.live.PopopxLiveLocalIdentity
import chat.popopx.common.live.PopopxLivePeerTransport
import chat.popopx.common.live.PopopxLiveRoomHub
import chat.popopx.common.live.PopopxLiveTransport
import chat.popopx.common.live.PopopxLiveTransportFrame
import chat.popopx.common.live.PopopxLiveTransportWire
import chat.popopx.common.mesh.PopopxMeshBridgeProductionDelivery
import chat.popopx.common.model.AChatItem
import chat.popopx.common.model.Chat
import chat.popopx.common.model.ChatController
import chat.popopx.common.model.ChatInfo
import chat.popopx.common.model.ChatItem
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
object PopopxLivePlatformTransport : PopopxLiveTransport, PopopxDeterministicSegmentTransport, PopopxLivePeerTransport, chat.popopx.common.live.PopopxDeterministicLocatorSink {
  private const val TAG = "POPOPX_LIVE"
  private val sendExecutor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "popopx-live-send").apply { isDaemon = true }
  }
  private val scope = CoroutineScope(SupervisorJob() + sendExecutor.asCoroutineDispatcher())

  private val core by lazy {
    PopopxLivePlatformTransportCore(
      sender = { text, targetKind, targetId, attempts ->
        broadcastCarrier(text, targetKind, targetId, attempts).first > 0
      },
      localPeerId = { PopopxLiveLocalIdentity.origin() },
      batchP2pResponses = true,
      scope = scope,
    )
  }

  override fun sendFrame(frame: PopopxLiveTransportFrame, targetKind: String, targetId: String) =
    core.sendFrame(frame, targetKind, targetId)

  override suspend fun uploadSegment(segmentId: String, ciphertext: ByteArray): String? =
    core.uploadSegment(segmentId, ciphertext)

  override suspend fun downloadSegment(locator: String): ByteArray? = core.downloadSegment(locator)

  override suspend fun uploadSegmentAt(address: String, ciphertext: ByteArray): String? =
    core.uploadSegmentAt(address, ciphertext)

  override suspend fun downloadSegmentAt(address: String): ByteArray? = core.downloadSegmentAt(address)

  override fun hasSegmentAt(address: String): Boolean = core.hasSegmentAt(address)

  override suspend fun fetchSegment(peerId: String, sessionId: String, seq: Int, address: String): ByteArray? =
    core.fetchSegment(peerId, sessionId, seq, address)

  override fun registerDeterministicLocator(address: String, locator: String) =
    core.registerDeterministicLocator(address, locator)

  override suspend fun fetchStageSegment(
    peerId: String,
    sessionId: String,
    speakerId: String,
    seq: Int,
    address: String,
  ): ByteArray? = core.fetchStageSegment(peerId, sessionId, speakerId, seq, address)

  suspend fun handlePeerFrame(frame: PopopxLiveTransportFrame): Boolean = core.handlePeerFrame(frame)

  suspend fun sendChannelCarrier(text: String, channelChat: Chat?): AChatItem? {
    if (channelChat != null) return sendToChat(channelChat, text, 8)
    return broadcastCarrier(text, targetKind = "channel-direct", targetId = "", attempts = 8, includeGroupTarget = false).second
  }

  private data class SendTarget(val chat: Chat)

  private fun groupMatchesTarget(info: ChatInfo.Group, targetId: String): Boolean {
    if (targetId.isBlank()) return false
    val groupId = info.groupInfo.groupId
    return info.id == targetId ||
      info.apiId.toString() == targetId ||
      groupId.toString() == targetId ||
      "#$groupId" == targetId ||
      "#${info.apiId}" == targetId
  }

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
    val scopedGroup = includeGroupTarget && (targetKind == "group" || targetKind == "channel")
    if (scopedGroup) {
      chats.firstOrNull { chat ->
        val info = chat.chatInfo
        info is ChatInfo.Group &&
          groupMatchesTarget(info, targetId) &&
          (targetKind == "channel" || !info.groupInfo.isChannel)
      }?.let { targets[it.id] = SendTarget(it) }
    } else {
      for (chat in chats) {
        when (val info = chat.chatInfo) {
          is ChatInfo.Direct -> {
            if (info.contact.sndReady && info.contact.contactId > 0L) {
              targets[chat.id] = SendTarget(chat)
            }
          }
          is ChatInfo.Group -> {
            val matchesTarget = includeGroupTarget && groupMatchesTarget(info, targetId)
            if (matchesTarget && !info.groupInfo.isChannel) {
              targets[chat.id] = SendTarget(chat)
            }
          }
          else -> Unit
        }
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
        is PopopxSendOutcome.Sent -> {
          for (sentItem in outcome.chatItems) {
            val discarded = PopopxMeshBridgeProductionDelivery.discardInternalItem(
              chat.remoteHostId,
              sentItem.chatInfo,
              sentItem.chatItem.id,
            )
            Log.i(
              TAG,
              "carrier_outgoing_discarded chat=${chat.id} item=${sentItem.chatItem.id} " +
                "discarded=${if (discarded) 1 else 0}",
            )
          }
          return outcome.chatItems.firstOrNull()
        }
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
  private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

  fun isCarrier(text: String): Boolean =
    PopopxLiveTransportWire.isCarrier(text) || PopopxChannelPhoneWire.isCarrier(text)

  /** Splits durable history into visible rows and transient live/channel carrier rows to scrub. */
  fun partitionLoadedItems(items: List<ChatItem>): Pair<List<ChatItem>, List<Long>> {
    val visible = ArrayList<ChatItem>(items.size)
    val carriers = ArrayList<Long>()
    for (item in items) {
      val raw = (item.content.msgContent as? MsgContent.MCText)?.text
      if (raw != null && isCarrier(raw)) {
        carriers.add(item.id)
      } else {
        visible.add(item)
      }
    }
    return visible to carriers
  }

  fun scrubLoadedCarriers(rhId: Long?, chatInfo: ChatInfo, itemIds: List<Long>) {
    if (itemIds.isEmpty()) return
    cleanupScope.launch {
      val discarded = PopopxMeshBridgeProductionDelivery.discardInternalItems(rhId, chatInfo, itemIds)
      Log.i(
        TAG,
        "carrier_history_scrubbed chat=${chatInfo.apiId} items=${itemIds.size} discarded=$discarded",
      )
    }
  }

  suspend fun handleInbound(
    rhId: Long?,
    chatInfo: ChatInfo,
    itemId: Long,
    rawText: String,
    sent: Boolean,
  ): Boolean {
    val text = rawText.trim()
    if (PopopxLiveTransportWire.isCarrier(text)) {
      val frames = PopopxLiveTransportWire.decodeFrames(text)
      if (frames.isEmpty()) {
        if (!sent) Log.w(TAG, "live_frame_rejected chat=${chatInfo.apiId} item=$itemId")
      } else {
        val local = PopopxLiveLocalIdentity.origin()
        if (frames.size > 1) {
          Log.i(
            TAG,
            "carrier_batch_seen chat=${chatInfo.apiId} item=$itemId sent=${if (sent) 1 else 0} frames=${frames.size}",
          )
        }
        for (frame in frames) {
          Log.i(
            TAG,
            "carrier_row_seen chat=${chatInfo.apiId} item=$itemId sent=${if (sent) 1 else 0} " +
              "op=${frame.op} same=${if (frame.origin == local) 1 else 0} frame=${frame.frameId}",
          )
          PopopxLiveRoomHub.shared.noteSessionChat(frame.sessionId, chatInfo.id)
          if (!sent && frame.origin != local) {
            try {
              if (PopopxLivePlatformTransport.handlePeerFrame(frame)) {
                // Peer segment request/response frames are consumed by the transport data plane.
              } else {
                PopopxLiveRoomHub.shared.onTransportFrame(frame)
              }
            } catch (e: CancellationException) {
              throw e
            } catch (e: Throwable) {
              Log.w(TAG, "live_frame_ingest_error op=${frame.op} reason=${e::class.simpleName}")
            }
          }
        }
      }
    } else if (!sent && PopopxChannelPhoneWire.isCarrier(text)) {
      val decoded = PopopxChannelPhoneWire.decodeCarrier(text)
      if (decoded != null) {
        val added = PopopxChannelsCatalog.addPhoneVideo(decoded.first, decoded.second.publisherPublicKey)
        Log.i(TAG, "phone_channel_item video=${decoded.first.id} accepted=${if (added) 1 else 0}")
      } else {
        Log.w(TAG, "phone_channel_item_rejected chat=${chatInfo.apiId} item=$itemId")
      }
    }
    val discarded = PopopxMeshBridgeProductionDelivery.discardInternalItem(rhId, chatInfo, itemId)
    Log.i(TAG, "carrier_row_discarded chat=${chatInfo.apiId} item=$itemId discarded=${if (discarded) 1 else 0}")
    return discarded
  }
}
