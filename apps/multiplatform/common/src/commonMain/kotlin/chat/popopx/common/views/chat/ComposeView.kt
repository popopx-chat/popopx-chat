@file:UseSerializers(UriSerializer::class, ComposeMessageSerializer::class)
package chat.popopx.common.views.chat

import chat.popopx.common.transport.PopopxChannelPhonePublisher
import SectionItemView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import dev.icerock.moko.resources.compose.painterResource
import dev.icerock.moko.resources.compose.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.*
import chat.popopx.common.agent.PopopxAgentReceiptWire
import chat.popopx.common.agent.PopopxAgentTask
import chat.popopx.common.commerce.PopopxMembershipAction
import chat.popopx.common.commerce.PopopxMembershipGate
import chat.popopx.common.commerce.popopxComposeSendLocked
import chat.popopx.common.copilot.PopopxEcoAssistantState
import chat.popopx.common.copilot.PopopxEcoWhisperBar
import chat.popopx.common.location.PopopxLocationPayload
import chat.popopx.common.profile.PopopxProfileMediaKind
import chat.popopx.common.profile.PopopxProfilePayload
import chat.popopx.common.profile.PopopxProfileStore
import chat.popopx.common.profile.mediaItem
import chat.popopx.common.media.*
import chat.popopx.common.media.edit.*
import chat.popopx.common.invite.PopopxMeshFingerprint
import chat.popopx.common.mesh.PopopxChatTransport
import chat.popopx.common.mesh.PopopxBridgeIncomingChats
import chat.popopx.common.mesh.PopopxDirectMeshChat
import chat.popopx.common.mesh.PopopxDualPathPolicy
import chat.popopx.common.mesh.PopopxMeshAdvancedSettings
import chat.popopx.common.mesh.PopopxMeshBoundChatPolicy
import chat.popopx.common.mesh.PopopxMeshContactLinkStore
import chat.popopx.common.mesh.PopopxMeshKillSwitch
import chat.popopx.common.mesh.PopopxMeshSecretStore
import chat.popopx.common.mesh.PopopxOfflineMessaging
import chat.popopx.common.mesh.PopopxOfflineQueue
import chat.popopx.common.mesh.PopopxReverseMeshRuntime
import chat.popopx.common.mesh.PopopxSendRoute
import chat.popopx.common.meshtastic.PopopxMeshtasticRuntime
import chat.popopx.common.hardware.PopopxHardwareRuntime
import chat.popopx.common.views.hardware.rememberPopopxHardwareChatState
import chat.popopx.common.platform.Log
import chat.popopx.common.live.*
import chat.popopx.common.model.*
import chat.popopx.common.model.ChatModel.controller
import chat.popopx.common.model.ChatModel.filesToDelete
import chat.popopx.common.platform.*
import chat.popopx.common.schedule.PopopxScheduleWire
import chat.popopx.common.secure.PopopxSecurePayload
import chat.popopx.common.signal.PopopxSilentSendOutcome
import chat.popopx.common.ui.theme.*
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassInput
import chat.popopx.common.ui.theme.liquidglass.LiquidGlassMaterial
import chat.popopx.common.ui.theme.liquidglass.LocalLiquidGlassBackdrop
import chat.popopx.common.ui.theme.liquidglass.liquidGlassRealtimeSupported
import chat.popopx.common.views.agent.PopopxAgentReceiptJournal
import chat.popopx.common.views.agent.PopopxAgentReceiptResponder
import chat.popopx.common.views.agent.PopopxAgentTaskScan
import chat.popopx.common.views.badges.openBadgesView
import chat.popopx.common.views.chat.group.hostFromRelayLink
import chat.popopx.common.views.chat.group.relayConnStatus
import chat.popopx.common.views.chat.item.*
import chat.popopx.common.views.helpers.*
import chat.popopx.common.views.schedule.PopopxScheduleComposerView
import chat.popopx.common.views.commerce.PopopxBotPay
import chat.popopx.common.views.commerce.PopopxGiftBadgeCardSheet
import chat.popopx.common.views.commerce.PopopxSendRedPacketSheet
import chat.popopx.common.views.commerce.PopopxMembershipExpiredComposeLock
import chat.popopx.common.views.commerce.rememberPopopxMembershipPhase
import chat.popopx.common.views.commerce.showPopopxBadgePaywall
import chat.popopx.common.views.newchat.RelayProgressIndicator
import chat.popopx.common.views.newchat.RelayStatusIndicator
import chat.popopx.common.views.newchat.noShownBadge
import chat.popopx.common.views.newchat.relayDisplayName
import chat.popopx.meshtastic.MeshtasticLimits
import chat.popopx.res.*
import dev.icerock.moko.resources.ImageResource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.serialization.*
import kotlinx.serialization.descriptors.*
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.min

const val MAX_NUMBER_OF_MENTIONS = 3

// Spec: spec/client/compose.md#ComposePreview
@Serializable
sealed class ComposePreview {
  @Serializable object NoPreview: ComposePreview()
  @Serializable class CLinkPreview(val linkPreview: LinkPreview?): ComposePreview()
  @Serializable class ChatLinkPreview(val chatLink: MsgChatLink, val ownerSig: LinkOwnerSig? = null): ComposePreview()
  @Serializable class MediaPreview(val images: List<String>, val content: List<UploadContent>): ComposePreview()
  @Serializable data class VoicePreview(val voice: String, val durationMs: Int, val finished: Boolean): ComposePreview()
  @Serializable class FilePreview(val fileName: String, val uri: URI): ComposePreview()
}

@Serializable
sealed class ComposeContextItem {
  @Serializable object NoContextItem: ComposeContextItem()
  @Serializable class QuotedItem(val chatItem: ChatItem): ComposeContextItem()
  @Serializable class EditingItem(val chatItem: ChatItem): ComposeContextItem()
  @Serializable class ForwardingItems(val chatItems: List<ChatItem>, val fromChatInfo: ChatInfo): ComposeContextItem()
  @Serializable class ReportedItem(val chatItem: ChatItem, val reason: ReportReason): ComposeContextItem()
}

@Serializable
data class LiveMessage(
  val chatItem: ChatItem,
  val typedMsg: String,
  val sentMsg: String,
  val sent: Boolean
)

typealias MentionedMembers = Map<String, CIMention>

@Serializable
data class ComposeMessage(
  val text: String = "",
  val selection: TextRange = TextRange.Zero
) {
  constructor(text: String): this(text, TextRange(text.length))
}

@Serializer(forClass = TextRange::class)
object ComposeMessageSerializer : KSerializer<TextRange> {
  override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("TextRange", PrimitiveKind.LONG)
  override fun serialize(encoder: Encoder, value: TextRange) =
    encoder.encodeLong(packInts(value.start, value.end))
  override fun deserialize(decoder: Decoder): TextRange =
    decoder.decodeLong().let { value ->  TextRange(unpackInt1(value), unpackInt2(value)) }
}

// Spec: spec/client/compose.md#ComposeState
@Serializable
data class ComposeState(
  val message: ComposeMessage = ComposeMessage(),
  val parsedMessage: List<FormattedText> = emptyList(),
  val liveMessage: LiveMessage? = null,
  val preview: ComposePreview = ComposePreview.NoPreview,
  val contextItem: ComposeContextItem = ComposeContextItem.NoContextItem,
  val inProgress: Boolean = false,
  val progressByTimeout: Boolean = false,
  val useLinkPreviews: Boolean,
  val mentions: MentionedMembers = emptyMap(),
  // the max file size the user may attach, raised by their active badge unless the chat is incognito; kept in sync on chat switch
  val maxFileSize: Long = getMaxFileSize(FileProtocol.XFTP),
  val sendIncognito: Boolean = false
) {
  constructor(editingItem: ChatItem, liveMessage: LiveMessage? = null, useLinkPreviews: Boolean): this(
    ComposeMessage(
      when (val mc = editingItem.content.msgContent) {
        is MsgContent.MCChat -> stripTextLink(mc.text, mc.chatLink.connLinkStr)
        else -> editingItem.content.text
      }
    ),
    editingItem.formattedText ?: FormattedText.plain(editingItem.content.text),
    liveMessage,
    chatItemPreview(editingItem),
    ComposeContextItem.EditingItem(editingItem),
    useLinkPreviews = useLinkPreviews,
    mentions = editingItem.mentions ?: emptyMap()
  )

  val memberMentions: Map<String, Long>
    get() = parsedMessage
      .mapNotNull { (it.format as? Format.Mention)?.memberName }
      .distinct()
      .mapNotNull { name -> mentions[name]?.memberRef?.groupMemberId?.let { name to it } }
      .take(MAX_NUMBER_OF_MENTIONS)
      .toMap()

  val editing: Boolean
    get() =
      when (contextItem) {
        is ComposeContextItem.EditingItem -> true
        else -> false
      }
  val forwarding: Boolean
    get() = when (contextItem) {
      is ComposeContextItem.ForwardingItems -> true
      else -> false
    }
  val reporting: Boolean
    get() = when (contextItem) {
      is ComposeContextItem.ReportedItem -> true
      else -> false
    }
  val submittingValidReport: Boolean
    get() = when (contextItem) {
      is ComposeContextItem.ReportedItem -> {
        when (contextItem.reason) {
          is ReportReason.Other -> message.text.isNotEmpty()
          else -> true
        }
      }
      else -> false
    }
  val sendEnabled: () -> Boolean
    get() = {
      val hasContent = when (preview) {
        is ComposePreview.MediaPreview -> true
        is ComposePreview.VoicePreview -> true
        is ComposePreview.ChatLinkPreview -> true
        is ComposePreview.FilePreview -> true
        else -> !whitespaceOnly || forwarding || liveMessage != null || submittingValidReport
      }
      hasContent && !inProgress
    }
  val endLiveDisabled: Boolean
    get() = liveMessage != null && message.text.isEmpty() && preview is ComposePreview.NoPreview && contextItem is ComposeContextItem.NoContextItem

  val linkPreviewAllowed: Boolean
    get() =
      when (preview) {
        is ComposePreview.ChatLinkPreview -> false
        is ComposePreview.MediaPreview -> false
        is ComposePreview.VoicePreview -> false
        is ComposePreview.FilePreview -> false
        else -> useLinkPreviews
      }
  val linkPreview: LinkPreview?
    get() =
      when (preview) {
        is ComposePreview.CLinkPreview -> preview.linkPreview
        else -> null
      }

  val attachmentDisabled: Boolean
    get() {
      if (editing || forwarding || liveMessage != null || inProgress || reporting) return true
      return when (preview) {
        ComposePreview.NoPreview -> false
        is ComposePreview.CLinkPreview -> false
        else -> true
      }
    }

  val attachmentPreview: Boolean
    get() = when (preview) {
      ComposePreview.NoPreview -> false
      is ComposePreview.CLinkPreview -> false
      is ComposePreview.ChatLinkPreview -> false
      is ComposePreview.MediaPreview -> preview.content.isNotEmpty()
      is ComposePreview.VoicePreview -> false
      is ComposePreview.FilePreview -> true
    }

  val placeholder: String
    get() = when (contextItem) {
      is ComposeContextItem.ReportedItem -> contextItem.reason.text
      else -> generalGetString(MR.strings.compose_message_placeholder)
    }

  val empty: Boolean
    get() = whitespaceOnly && preview is ComposePreview.NoPreview && contextItem is ComposeContextItem.NoContextItem

  val whitespaceOnly: Boolean
    get() = message.text.all { it.isWhitespace() }

  companion object {
    fun saver(): Saver<MutableState<ComposeState>, *> = Saver(
      save = { json.encodeToString(serializer(), it.value) },
      restore = {
        mutableStateOf(json.decodeFromString(it))
      }
    )
  }

  fun mentionMemberName(name: String): String {
    var n = 0
    var tryName = name

    while (mentions.containsKey(tryName)) {
      n++
      tryName = "${name}_$n"
    }

    return tryName
  }
}

sealed class RecordingState {
  object NotStarted: RecordingState()
  class Started(val filePath: String, val progressMs: Int = 0, val cancelArmed: Boolean = false): RecordingState()
  class Finished(val filePath: String, val durationMs: Int): RecordingState()

  val filePathNullable: String?
    get() = (this as? Started)?.filePath
}

fun chatItemPreview(chatItem: ChatItem): ComposePreview {
  val fileName = chatItem.file?.fileName ?: ""
  return when (val mc = chatItem.content.msgContent) {
    is MsgContent.MCText -> ComposePreview.NoPreview
    is MsgContent.MCLink -> ComposePreview.CLinkPreview(linkPreview = mc.preview)
    is MsgContent.MCImage -> ComposePreview.MediaPreview(images = listOf(mc.image), listOf(UploadContent.SimpleImage(getAppFileUri(fileName))))
    is MsgContent.MCVideo -> ComposePreview.MediaPreview(images = listOf(mc.image), listOf(UploadContent.SimpleImage(getAppFileUri(fileName))))
    is MsgContent.MCVoice -> ComposePreview.VoicePreview(voice = fileName, mc.duration / 1000, true)
    is MsgContent.MCFile -> ComposePreview.FilePreview(fileName, getAppFileUri(fileName))
    is MsgContent.MCReport -> ComposePreview.NoPreview
    is MsgContent.MCChat -> ComposePreview.NoPreview
    is MsgContent.MCUnknown, null -> ComposePreview.NoPreview
  }
}

// Spec: spec/client/compose.md#AttachmentSelection
@Composable
expect fun AttachmentSelection(
  composeState: MutableState<ComposeState>,
  attachmentOption: MutableState<AttachmentOption?>,
  processPickedFile: (URI?, String?) -> Unit,
  processPickedMedia: (List<URI>, String?) -> Unit,
  sendMsgEnabled: Boolean,
  filesProhibited: Boolean,
  filesProhibitedMessage: String?,
  sendLocation: (PopopxLocationPayload) -> Unit,
  sendProfile: (PopopxProfilePayload) -> Unit,
)

fun MutableState<ComposeState>.onFilesAttached(uris: List<URI>) {
  // The extension is enough to classify every format except .webm, which is just as commonly an
  // audio-only container as a video one. An audio-only file has no frame to embed and is sent as a file,
  // but that can only be told from the content, so reading it is deferred to a background thread.
  // Only done here, where files arrive without the user saying how to send them (drag & drop, paste) -
  // an explicitly picked video is still sent as one.
  if (uris.none { isWebmUri(it) }) {
    attachFiles(uris, emptySet())
  } else {
    CoroutineScope(Dispatchers.IO).launch {
      attachFiles(uris, uris.filter { isWebmUri(it) && hasVideoTrack(it) }.toSet())
    }
  }
}

private fun MutableState<ComposeState>.attachFiles(uris: List<URI>, webmVideos: Set<URI>) {
  val groups = uris.groupBy { isImage(it) || (isVideoUri(it) && (!isWebmUri(it) || it in webmVideos)) }
  val media = groups[true] ?: emptyList()
  val files = groups[false] ?: emptyList()
  if (media.isNotEmpty()) {
    popopxOpenMediaPreview(media, null)
  } else if (files.isNotEmpty()) {
    processPickedFile(uris.first(), null)
  }
}

private fun isVideoUri(uri: URI): Boolean {
  val name = getFileName(uri)?.lowercase() ?: return false
  return name.endsWith(".mov") || name.endsWith(".avi") || name.endsWith(".mp4") ||
      name.endsWith(".mpg") || name.endsWith(".mpeg") || name.endsWith(".mkv") ||
      name.endsWith(".webm")
}

private fun isWebmUri(uri: URI): Boolean = getFileName(uri)?.lowercase()?.endsWith(".webm") == true

// A badge only helps below the largest badge's limit, and not in incognito chats, so outside that
// the alert is informational as before.
fun showLargeFileAlert(fileSize: Long, incognito: Boolean, senderProfile: LocalProfile?) {
  val title = generalGetString(MR.strings.large_file)
  val text = largeFileMessage(fileSize, incognito, expiredBadgeReason(fileSize, senderProfile))
  if (!incognito && fileSize <= MAX_FILE_SIZE_XFTP_LEGEND && noShownBadge()) {
    AlertManager.shared.showAlertDialog(
      title = title,
      text = text,
      confirmText = generalGetString(MR.strings.ok),
      dismissText = generalGetString(MR.strings.badges_support_popopx_title),
      onDismiss = { if (!appPlatform.isDesktop || !ModalManager.end.hasModalOpen(ModalViewId.BADGES)) openBadgesView() }
    )
  } else {
    AlertManager.shared.showAlertMsg(title, text)
  }
}

fun MutableState<ComposeState>.processPickedFile(uri: URI?, text: String?) {
  if (uri != null) {
    val maxFileSize = value.maxFileSize
    val fileSize = getFileSize(uri)
    if (fileSize != null && fileSize <= maxFileSize) {
      val fileName = getFileName(uri)
      if (fileName != null) {
        value = value.copy(message = if (text != null) ComposeMessage(text) else value.message, preview = ComposePreview.FilePreview(fileName, uri))
      }
    } else if (fileSize != null) {
      showLargeFileAlert(fileSize, value.sendIncognito, chatModel.currentUser.value?.profile)
    } else {
      showWrongUriAlert()
    }
  }
}


// Spec: spec/client/compose.md#ComposeView
@Composable
fun ComposeView(
  rhId: Long?,
  chatModel: ChatModel,
  chatsCtx: ChatModel.ChatsContext,
  chat: Chat,
  composeState: MutableState<ComposeState>,
  showCommandsMenu: MutableState<Boolean>,
  attachmentOption: MutableState<AttachmentOption?>,
  popopxBurnSeconds: MutableState<Int?>,
  popopxSecureSeconds: MutableState<Int?> = remember { mutableStateOf<Int?>(null) },
  showChooseAttachment: () -> Unit,
  focusRequester: FocusRequester?,
  popopxMeshBinding: PopopxMeshChatBinding? = null,
  onSentItem: (Long?) -> Unit = {},
) {
  val cancelledLinks = rememberSaveable { mutableSetOf<String>() }
  val chatScope = remember(chatsCtx) { chatsCtx.groupScopeInfo?.toChatScope() }
  val scopeChatId = remember { chat.id }
  fun isPopopxLink(link: String): Boolean =
    link.startsWith("https://popopx.chat", true) || link.startsWith("http://popopx.chat", true)

  fun getMessageLinks(parsedMsg: List<FormattedText>?): Pair<String?, Boolean> {
    if (parsedMsg == null) return null to false
    val popopxLink = parsedMsg.any { ft -> ft.format is Format.PopopxLink }
    for (ft in parsedMsg) {
      val link = ft.linkUri
      if (link != null && !cancelledLinks.contains(link) && !isPopopxLink(link)) {
        return link to popopxLink
      }
    }
    return null to popopxLink
  }

  val linkUrl = rememberSaveable { mutableStateOf<String?>(null) }
  // default value parsed because of draft
  val hasPopopxLink = rememberSaveable { mutableStateOf(getMessageLinks(parseToMarkdown(composeState.value.message.text)).second) }
  val prevLinkUrl = rememberSaveable { mutableStateOf<String?>(null) }
  val pendingLinkUrl = rememberSaveable { mutableStateOf<String?>(null) }
  val useLinkPreviews = true
  val saveLastDraft = chatModel.controller.appPrefs.privacySaveLastDraft.get()
  val smallFont = MaterialTheme.typography.body1.copy(color = MaterialTheme.colors.onBackground)
  val textStyle = remember(MaterialTheme.colors.isLight) { mutableStateOf(smallFont) }
  val recState: MutableState<RecordingState> = remember { mutableStateOf(RecordingState.NotStarted) }
  // The toolbar's burn key owns one value, and every send without an explicit duration reads it.
  // The state object is handed in because the "+" panel draws the same switch (iOS
  // `PopopxInputBar.disappearingBlock`), and two switch drawings must read one value.
  // The task whose signed stop was just delivered. The receipt message lands in the list at once,
  // so without this window the stop key would vanish before its checkmark could be seen.
  var popopxStopAckTaskId by remember { mutableStateOf<String?>(null) }
  LaunchedEffect(popopxStopAckTaskId) {
    val id = popopxStopAckTaskId ?: return@LaunchedEffect
    delay(1200)
    if (popopxStopAckTaskId == id) popopxStopAckTaskId = null
  }
  val popopxRunningAgentTask by remember {
    derivedStateOf {
      val items = chatsCtx.chatItems.value
      if (items.isEmpty()) return@derivedStateOf null
      val task = PopopxAgentTaskScan.latestTask(Chat(chat.remoteHostId, chat.chatInfo, items)) ?: return@derivedStateOf null
      task.takeIf {
        it.status == PopopxAgentTask.Status.RUNNING &&
          (PopopxAgentReceiptJournal.record(it.taskId) != "cancel" || it.taskId == popopxStopAckTaskId)
      }
    }
  }
  val popopxAgentContactId = (chat.chatInfo as? ChatInfo.Direct)?.contact?.contactId
  val popopxActiveMeshBinding =
    popopxMeshBinding ?: rememberPopopxMeshChatBinding(chat.chatInfo, chatModel)
  val popopxMeshState = popopxActiveMeshBinding.stateFor(chat.chatInfo)
  val popopxMeshtasticChat = rememberPopopxMeshtasticChatState(chat.chatInfo)
  val popopxHardwareChat = rememberPopopxHardwareChatState(chat.chatInfo)
  val popopxHardwareActive = popopxHardwareChat.active
  val popopxMeshtasticActive = popopxMeshtasticChat.active && !popopxHardwareActive
  val popopxShortTextActive = popopxMeshtasticActive || popopxHardwareActive
  val popopxCrossBridgeActive = popopxMeshtasticChat.crossBridgeActive && !popopxHardwareActive
  val popopxMeshtasticDraft = composeState.value.message.text
  val popopxMeshtasticBytes = remember(popopxMeshtasticDraft) { popopxMeshtasticDraft.encodeToByteArray().size }
  val popopxMeshtasticRadioSummary =
    if (popopxMeshtasticActive) popopxMeshtasticRadioSummary(popopxMeshtasticChat.radio) else ""
  val popopxHardwareStatus = if (popopxHardwareActive) {
    stringResource(
      if (popopxHardwareChat.connected) MR.strings.popopx_hardware_status_connected
      else MR.strings.popopx_hardware_status_disconnected
    )
  } else ""
  val emojiPickerShown = rememberSaveable { mutableStateOf(false) }
  LaunchedEffect(popopxShortTextActive) {
    if (popopxShortTextActive) {
      popopxBurnSeconds.value = null
      popopxSecureSeconds.value = null
    }
  }

  suspend fun fetchAndUpdateLinkPreview(url: String) {
    composeState.value = composeState.value.copy(preview = ComposePreview.CLinkPreview(null))
    val lp = getLinkPreview(url)
    if (lp != null && pendingLinkUrl.value == url) {
      composeState.value = composeState.value.copy(preview = ComposePreview.CLinkPreview(lp))
      pendingLinkUrl.value = null
    } else if (pendingLinkUrl.value == url) {
      composeState.value = composeState.value.copy(preview = ComposePreview.NoPreview)
      pendingLinkUrl.value = null
    }
  }

  fun loadLinkPreview(url: String, wait: Long? = null) {
    if (pendingLinkUrl.value == url) {
      withLongRunningApi(slow = 60_000) {
        if (wait != null) delay(wait)
        if (pendingLinkUrl.value != url) return@withLongRunningApi
        if (chatModel.controller.appPrefs.privacyLinkPreviewsShowAlert.get()) {
          val socksEnabled = chatModel.controller.appPrefs.networkUseSocksProxy.get()
          showLinkPreviewsConfirmAlert(socksEnabled) { enable ->
            if (enable != null) {
              chatModel.controller.appPrefs.privacyLinkPreviewsShowAlert.set(false)
              chatModel.controller.appPrefs.privacyLinkPreviews.set(enable)
              if (enable) {
                withLongRunningApi(slow = 60_000) { fetchAndUpdateLinkPreview(url) }
              } else if (pendingLinkUrl.value == url) {
                composeState.value = composeState.value.copy(preview = ComposePreview.NoPreview)
                pendingLinkUrl.value = null
              }
            } else {
              cancelledLinks.add(url)
              if (pendingLinkUrl.value == url) {
                composeState.value = composeState.value.copy(preview = ComposePreview.NoPreview)
                pendingLinkUrl.value = null
              }
            }
          }
          return@withLongRunningApi
        }
        fetchAndUpdateLinkPreview(url)
      }
    }
  }

  fun showLinkPreview(parsedMessage: List<FormattedText>?) {
    prevLinkUrl.value = linkUrl.value
    val linkParsed = getMessageLinks(parsedMessage)
    linkUrl.value = linkParsed.first
    hasPopopxLink.value = linkParsed.second
    val url = linkUrl.value
    if (url != null) {
      if (url != composeState.value.linkPreview?.uri && url != pendingLinkUrl.value) {
        pendingLinkUrl.value = url
        loadLinkPreview(url, wait = if (prevLinkUrl.value == url) null else 1500L)
      }
    } else {
      composeState.value = composeState.value.copy(preview = ComposePreview.NoPreview)
    }
  }

  fun resetLinkPreview() {
    linkUrl.value = null
    prevLinkUrl.value = null
    pendingLinkUrl.value = null
    cancelledLinks.clear()
  }

  fun clearPrevDraft(prevChatId: String?) {
    if (chatModel.draftChatId.value == draftChatId(prevChatId, chatScope)) {
      chatModel.draft.value = null
      chatModel.draftChatId.value = null
    }
  }

  fun clearCurrentDraft(forChat: Chat = chat) {
    if (chatModel.draftChatId.value == draftChatId(forChat.id, chatScope)) {
      chatModel.draft.value = null
      chatModel.draftChatId.value = null
    }
  }

  fun clearState(live: Boolean = false) {
    if (live) {
      composeState.value = composeState.value.copy(inProgress = false, progressByTimeout = false)
    } else {
      composeState.value = ComposeState(useLinkPreviews = useLinkPreviews, maxFileSize = composeState.value.maxFileSize)
      resetLinkPreview()
    }
    recState.value = RecordingState.NotStarted
    textStyle.value = smallFont
    chatModel.removeLiveDummy()
  }

  fun deleteUnusedFiles() {
    val shared = chatModel.sharedContent.value
    if (shared == null) {
      chatModel.filesToDelete.forEach { it.delete() }
      chatModel.filesToDelete.clear()
    } else {
      val sharedPaths = when (shared) {
        is SharedContent.Media -> shared.uris.map { it.toString() }
        is SharedContent.File -> listOf(shared.uri.toString())
        is SharedContent.Text -> emptyList()
        is SharedContent.Forward -> emptyList()
        is SharedContent.ChatLink -> emptyList()
        is SharedContent.MyAddress -> emptyList()
      }
      // When sharing a file and pasting it in POPOPX itself, the file shouldn't be deleted before sending or before leaving the chat after sharing
      chatModel.filesToDelete.removeAll { file ->
        if (sharedPaths.any { it.endsWith(file.name) }) {
          false
        } else {
          file.delete()
          true
        }
      }
    }
  }

  suspend fun sendOfflineDirectText(chat: Chat, cInfo: ChatInfo.Direct, text: String): ChatItem? {
    if (!PopopxMembershipGate.shared.allows(PopopxMembershipAction.SEND_MESSAGE)) return null
    val contactId = cInfo.contact.contactId
    val messageId = PopopxDirectMeshChat.newMessageId()
    val timestampMillis = System.currentTimeMillis()
    val itemId = PopopxOfflineQueue.localItemIdFor(messageId)
    val meshEnabled = PopopxMeshKillSwitch.shared.isEnabled.value
    val freshLinks = try {
      PopopxMeshContactLinkStore(PopopxMeshSecretStore()).forContact(contactId)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "mesh_links_load_failed contact=$contactId reason=${e::class.simpleName}")
      popopxActiveMeshBinding.links
    }
    val engine = PopopxMeshKillSwitch.shared.engine()
    val link = PopopxMeshBoundChatPolicy.newestValidLink(contactId, freshLinks)
    val meshBound = PopopxMeshBoundChatPolicy.isMeshBound(meshEnabled, contactId, freshLinks)
    val localMeshOnly = PopopxMeshAdvancedSettings().localMeshOnly(contactId)
    val optimistic = PopopxOfflineMessaging.presentQueued(
      chat = chat,
      chatInfo = cInfo,
      text = text,
      messageId = messageId,
      localItemId = itemId,
      timestampMillis = timestampMillis,
      pendingSmp = !localMeshOnly,
    )
    if (!meshBound || link == null || engine == null) {
      Log.i(
        "POPOPX_MESH",
        "offline_send_queued_only contact=$contactId message=$messageId mesh_bound=${if (meshBound) 1 else 0}",
      )
      return optimistic
    }
    val fingerprint = link.meshFingerprint?.let { PopopxMeshFingerprint.normalize(it) }
    val activeMeshRoute = fingerprint != null && engine.isFingerprintInRange(fingerprint)
    val activeReverseBridge =
      !localMeshOnly && !activeMeshRoute && try {
        PopopxReverseMeshRuntime.shared.hasActiveReverseBridge()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        false
      }
    val meshNeighbour =
      !localMeshOnly && !activeMeshRoute && !activeReverseBridge && try {
        engine.hasMeshNeighbour()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        false
      }
    val allowAnonymousBridge = PopopxMeshAdvancedSettings().allowAnonymousBridge()
    val bridgeUplink =
      PopopxDualPathPolicy.offlineBridgeUplink(
        smpOnline = false,
        localMeshOnly = localMeshOnly,
        meshBound = meshBound,
        activeMeshRoute = activeMeshRoute,
        hasActiveReverseBridge = activeReverseBridge,
        hasMeshNeighbour = meshNeighbour,
        allowAnonymousBridge = allowAnonymousBridge,
      )
    if (bridgeUplink) {
      PopopxOfflineMessaging.markBridgedUplift(messageId)
      Log.i(
        "POPOPX_MESH",
        "offline_bridge_uplink contact=$contactId reverse_bridge=${if (activeReverseBridge) 1 else 0} " +
          "neighbour=${if (meshNeighbour) 1 else 0} reply_beacon=${if (activeReverseBridge) 1 else 0}",
      )
    }
    val sent = try {
      PopopxDirectMeshChat.sendOverMesh(
        engine = engine,
        link = link,
        text = text,
        messageId = messageId,
        itemId = itemId,
        timestampMillis = timestampMillis,
        localMeshOnly = localMeshOnly,
        allowAnonymousBridge = allowAnonymousBridge,
        contactLink = cInfo.contact.contactLink,
        replyBeacon = PopopxReverseMeshRuntime.shared.outboundReplyBeacon(),
        markSentOnTransportSuccess = !bridgeUplink,
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      Log.w("POPOPX_MESH", "mesh_send_failed route=MESH_ONLY reason=${e::class.simpleName}")
      return optimistic
    }
    val latest = withContext(Dispatchers.IO) {
      PopopxOfflineQueue.shared.entry(messageId)?.toChatItem()
    } ?: sent
    withContext(Dispatchers.Main) {
      if (PopopxBridgeIncomingChats.isBridgeIncoming(contactId)) {
        PopopxBridgeIncomingChats.recordItem(contactId, latest)
        PopopxBridgeIncomingChats.journalOutbound(contactId, latest)
      }
      if (latest.meta.itemStatus != optimistic.meta.itemStatus) {
        chatModel.chatsContext.upsertChatItem(chat.remoteHostId, cInfo, latest)
      }
    }
    return latest
  }

  suspend fun send(chat: Chat, mc: MsgContent, quoted: Long?, file: CryptoFile? = null, live: Boolean = false, ttl: Int?, mentions: Map<String, Long>, sign: Boolean = false): ChatItem? {
    val cInfo = chat.chatInfo
    val replyText = when (mc) {
      is MsgContent.MCText -> mc.text
      is MsgContent.MCLink -> mc.text
      else -> null
    }
    if (mc is MsgContent.MCVideo && file != null && cInfo is ChatInfo.Group && cInfo.groupInfo.isChannel) {
      if (!PopopxMembershipGate.shared.allows(PopopxMembershipAction.SEND_MESSAGE)) {
        removeFile(file.filePath)
        return null
      }
      val published = PopopxChannelPhonePublisher.publishChannelVideo(chat, file, mc)
      removeFile(file.filePath)
      if (published == null) return null
      withContext(Dispatchers.Main) {
        chatModel.addSentChatItem(chatsCtx, chat.remoteHostId, published.chatInfo, published.chatItem)
      }
      return published.chatItem
    }
    if (popopxHardwareActive && cInfo is ChatInfo.Direct) {
      val textOnly = replyText != null && file == null && !live && ttl == null &&
        quoted == null && mentions.isEmpty() && !sign
      if (!textOnly) return null
      if (!PopopxMembershipGate.shared.allows(PopopxMembershipAction.SEND_MESSAGE)) return null
      return PopopxHardwareRuntime.shared.sendDirectText(chat, cInfo, replyText!!)
    }
    if (popopxMeshtasticActive && cInfo is ChatInfo.Direct) {
      val textOnly = replyText != null && file == null && !live && ttl == null &&
        quoted == null && mentions.isEmpty() && !sign
      if (!textOnly) return null
      if (!PopopxMembershipGate.shared.allows(PopopxMembershipAction.SEND_MESSAGE)) return null
      if (popopxCrossBridgeActive) {
        return PopopxMeshtasticRuntime.shared.sendCrossTransportText(chat, cInfo, replyText!!)
      }
      return PopopxMeshtasticRuntime.shared.sendDirectText(chat, cInfo, replyText!!)
    }
    // With a live reply beacon cached for a direct contact, a failed primary send must not abort the
    // reverse leg: the responder peer may be reachable only through the trusted bridge queue.
    val reverseBeaconActive =
      cInfo is ChatInfo.Direct && file == null && !live && ttl == null && !replyText.isNullOrBlank() &&
        try {
          PopopxReverseMeshRuntime.shared.hasActiveReplyBeacon(cInfo.contact.contactId)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          false
        }
    val meshFallbackText = PopopxDirectMeshChat.directFallbackText(cInfo, mc, quoted, file, live, ttl, mentions, sign)
    if (meshFallbackText != null && cInfo is ChatInfo.Direct) {
      if (!PopopxDirectMeshChat.networkOnline(chatModel.networkInfo.value)) {
        return sendOfflineDirectText(chat, cInfo, meshFallbackText)
      }
      val contactId = cInfo.contact.contactId
      val meshEnabled = PopopxMeshKillSwitch.shared.isEnabled.value
      val freshLinks = try {
        PopopxMeshContactLinkStore(PopopxMeshSecretStore()).forContact(contactId)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        Log.w("POPOPX_MESH", "mesh_links_load_failed contact=$contactId reason=${e::class.simpleName}")
        popopxActiveMeshBinding.links
      }
      val engine = PopopxMeshKillSwitch.shared.engine()
      val link = PopopxMeshBoundChatPolicy.newestValidLink(contactId, freshLinks)
      val fingerprint = link?.meshFingerprint?.let { PopopxMeshFingerprint.normalize(it) }
      val activeMeshRoute = fingerprint != null && engine?.isFingerprintInRange(fingerprint) == true
      val localMeshOnly = PopopxMeshAdvancedSettings().localMeshOnly(contactId)
      val smpOnline =
        PopopxDirectMeshChat.networkOnline(chatModel.networkInfo.value) &&
          PopopxMeshBoundChatPolicy.smpSendable(cInfo)
      val activeReverseBridge =
        !smpOnline && !localMeshOnly && !activeMeshRoute && try {
          PopopxReverseMeshRuntime.shared.hasActiveReverseBridge()
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          false
        }
      val meshNeighbour =
        !smpOnline && !localMeshOnly && !activeMeshRoute && !activeReverseBridge && try {
          engine?.hasMeshNeighbour() == true
        } catch (e: CancellationException) {
          throw e
        } catch (e: Throwable) {
          false
        }
      val bridgeUplink =
        PopopxDualPathPolicy.offlineBridgeUplink(
          smpOnline = smpOnline,
          localMeshOnly = localMeshOnly,
          meshBound = PopopxMeshBoundChatPolicy.isMeshBound(meshEnabled, contactId, freshLinks),
          activeMeshRoute = activeMeshRoute,
          hasActiveReverseBridge = activeReverseBridge,
          hasMeshNeighbour = meshNeighbour,
          allowAnonymousBridge = PopopxMeshAdvancedSettings().allowAnonymousBridge(),
        )
      val peerInRange = activeMeshRoute || popopxActiveMeshBinding.peerInRange
      val route =
        if (peerInRange || bridgeUplink) PopopxChatTransport.MESH_NEARBY else popopxActiveMeshBinding.route
      val meshState =
        PopopxMeshBoundChatPolicy.stateFor(
          chatInfo = cInfo,
          meshEnabled = meshEnabled,
          links = freshLinks,
          route = route,
          peerInRange = peerInRange,
        )
      if (meshState.meshBound) {
        if (bridgeUplink) {
          Log.i(
            "POPOPX_MESH",
            "offline_bridge_uplink contact=$contactId reverse_bridge=${if (activeReverseBridge) 1 else 0} " +
              "neighbour=${if (meshNeighbour) 1 else 0} reply_beacon=${if (activeReverseBridge) 1 else 0}",
          )
        }
        val smpLinkAvailable =
          !cInfo.contact.contactLink.isNullOrBlank() || !link?.smpIdentity.isNullOrBlank()
        val sendRoute =
          PopopxDualPathPolicy.choose(
            smpOnline = smpOnline,
            localMeshOnly = localMeshOnly,
            meshBound = meshState.meshBound,
            activeMeshRoute = activeMeshRoute,
            smpLinkAvailable = smpLinkAvailable,
          )
        if (sendRoute != PopopxSendRoute.SMP_ONLY) {
          if (!PopopxMembershipGate.shared.allows(PopopxMembershipAction.SEND_MESSAGE)) return null
          val messageId = PopopxDirectMeshChat.newMessageId()
          val timestampMillis = System.currentTimeMillis()
          val localItemId = PopopxOfflineQueue.localItemIdFor(messageId)
          if (link != null && engine != null) {
            val sent = try {
              when (sendRoute) {
                PopopxSendRoute.DUAL_PATH -> PopopxDirectMeshChat.sendDualPath(
                  engine = engine,
                  link = link,
                  text = meshFallbackText,
                  messageId = messageId,
                  itemId = localItemId,
                  timestampMillis = timestampMillis,
                  contactLink = cInfo.contact.contactLink,
                )
                PopopxSendRoute.MESH_ONLY -> PopopxDirectMeshChat.sendOverMesh(
                  engine = engine,
                  link = link,
                  text = meshFallbackText,
                  messageId = messageId,
                  itemId = localItemId,
                  timestampMillis = timestampMillis,
                  localMeshOnly = localMeshOnly,
                  allowAnonymousBridge = PopopxMeshAdvancedSettings().allowAnonymousBridge(),
                  contactLink = cInfo.contact.contactLink,
                  replyBeacon = PopopxReverseMeshRuntime.shared.outboundReplyBeacon(),
                )
                PopopxSendRoute.SMP_ONLY -> null
              }
            } catch (e: CancellationException) {
              throw e
            } catch (e: Throwable) {
              Log.w("POPOPX_MESH", "mesh_send_failed route=$sendRoute reason=${e::class.simpleName}")
              null
            }
            if (sent != null) {
              withContext(Dispatchers.Main) {
                chatModel.addSentChatItem(chatsCtx, chat.remoteHostId, cInfo, sent)
              }
              return sent
            }
          }
          // A mesh-only send failure must never fall through to the normal SMP path; only an active
          // reverse reply beacon may carry the same text over the trusted bridge leg.
          if (!reverseBeaconActive) {
            return PopopxOfflineMessaging.presentQueued(
              chat = chat,
              chatInfo = cInfo,
              text = meshFallbackText,
              messageId = messageId,
              localItemId = localItemId,
              timestampMillis = timestampMillis,
              pendingSmp = !localMeshOnly && smpLinkAvailable,
              bridgedUplift = bridgeUplink,
            )
          }
        }
      }
    }
    if (reverseBeaconActive && cInfo is ChatInfo.Direct && replyText != null) {
      if (!PopopxMembershipGate.shared.allows(PopopxMembershipAction.SEND_MESSAGE)) {
        if (file != null) removeFile(file.filePath)
        return null
      }
      val contactId = cInfo.contact.contactId
      val outcome = chatModel.controller.apiSendMessagesQuiet(
        rh = chat.remoteHostId,
        type = cInfo.chatType,
        id = cInfo.apiId,
        scope = cInfo.groupChatScope(),
        sendAsGroup = cInfo.sendAsGroup,
        live = live,
        ttl = ttl,
        sign = sign,
        composedMessages = listOf(ComposedMessage(file, quoted, mc, mentions)),
      )
      when (outcome) {
        is PopopxSendOutcome.Sent -> {
          val chatItems = outcome.chatItems
          chatItems.forEach { aChatItem ->
            withContext(Dispatchers.Main) {
              chatModel.addSentChatItem(chatsCtx, chat.remoteHostId, aChatItem.chatInfo, aChatItem.chatItem)
              if (PopopxBridgeIncomingChats.isBridgeIncoming(contactId)) {
                PopopxBridgeIncomingChats.journalOutbound(contactId, aChatItem.chatItem)
              }
            }
          }
          val sharedMsgId = chatItems.firstOrNull()?.chatItem?.meta?.itemSharedMsgId?.trim()
          if (!sharedMsgId.isNullOrEmpty()) {
            try {
              PopopxReverseMeshRuntime.shared.onNormalReplySent(
                contactId = contactId,
                messageId = sharedMsgId,
                text = replyText,
                sharedMsgId = sharedMsgId,
              )
            } catch (e: CancellationException) {
              throw e
            } catch (e: Throwable) {
              Log.w("POPOPX_MESH", "reverse_reply_trigger_failed reason=${e::class.simpleName}")
            }
          }
          return chatItems.first().chatItem
        }
        is PopopxSendOutcome.Failed -> {
          if (outcome.membershipRefused) {
            if (file != null) removeFile(file.filePath)
            return null
          }
          Log.i(
            "POPOPX_MESH",
            "reverse_primary_failed contact=$contactId not_ready=${if (outcome.contactNotReady) 1 else 0} " +
              "response=${outcome.responseType}",
          )
          val messageId = PopopxDirectMeshChat.newMessageId()
          val timestampMillis = System.currentTimeMillis()
          val optimistic = PopopxOfflineMessaging.presentQueued(
            chat = chat,
            chatInfo = cInfo,
            text = replyText,
            messageId = messageId,
            localItemId = PopopxOfflineQueue.localItemIdFor(messageId),
            timestampMillis = timestampMillis,
            pendingSmp = true,
          )
          val carrierSent = try {
            PopopxReverseMeshRuntime.shared.deliverReverseReply(
              contactId = contactId,
              messageId = messageId,
              text = replyText,
              sharedMsgId = messageId,
            )
          } catch (e: CancellationException) {
            throw e
          } catch (e: Throwable) {
            Log.w("POPOPX_MESH", "reverse_reply_failed reason=${e::class.simpleName}")
            false
          }
          if (!carrierSent) {
            if (file != null) removeFile(file.filePath)
            Log.i(
              "POPOPX_MESH",
              "reverse_carrier_fallback_queued contact=$contactId message=$messageId primary=${outcome.responseType}",
            )
            return optimistic
          }
          val sent = withContext(Dispatchers.IO) {
            PopopxOfflineQueue.shared.entry(messageId)?.toChatItem()
          } ?: optimistic
          withContext(Dispatchers.Main) {
            PopopxBridgeIncomingChats.recordItem(contactId, sent)
            if (PopopxBridgeIncomingChats.isBridgeIncoming(contactId)) {
              PopopxBridgeIncomingChats.journalOutbound(contactId, sent)
            }
            chatModel.chatsContext.upsertChatItem(chat.remoteHostId, cInfo, sent)
          }
          Log.i(
            "POPOPX_MESH",
            "reverse_carrier_fallback_sent contact=$contactId message=$messageId primary=${outcome.responseType}",
          )
          return sent
        }
      }
    }
    val chatItems = if (chat.chatInfo.chatType == ChatType.Local)
      chatModel.controller.apiCreateChatItems(
        rh = chat.remoteHostId,
        noteFolderId = chat.chatInfo.apiId,
        composedMessages = listOf(ComposedMessage(file, null, mc, mentions))
      )
    else if (!PopopxMembershipGate.shared.allows(PopopxMembershipAction.SEND_MESSAGE)) {
      if (file != null) removeFile(file.filePath)
      return null
    } else
      chatModel.controller.apiSendMessages(
        rh = chat.remoteHostId,
        type = cInfo.chatType,
        id = cInfo.apiId,
        scope = cInfo.groupChatScope(),
        sendAsGroup = cInfo.sendAsGroup,
        live = live,
        ttl = ttl,
        sign = sign,
        composedMessages = listOf(ComposedMessage(file, quoted, mc, mentions))
      )
    if (!chatItems.isNullOrEmpty()) {
      chatItems.forEach { aChatItem ->
        withContext(Dispatchers.Main) {
          chatModel.addSentChatItem(chatsCtx, chat.remoteHostId, aChatItem.chatInfo, aChatItem.chatItem)
        }
      }
      if (cInfo is ChatInfo.Direct && file == null && !live && ttl == null) {
        val sharedMsgId = chatItems.first().chatItem.meta.itemSharedMsgId?.trim()
        if (!replyText.isNullOrBlank() && !sharedMsgId.isNullOrEmpty()) {
          try {
            PopopxReverseMeshRuntime.shared.onNormalReplySent(
              contactId = cInfo.contact.contactId,
              messageId = sharedMsgId,
              text = replyText,
              sharedMsgId = sharedMsgId,
            )
          } catch (e: CancellationException) {
            throw e
          } catch (e: Throwable) {
            Log.w("POPOPX_MESH", "reverse_reply_trigger_failed reason=${e::class.simpleName}")
          }
        }
      }
      return chatItems.first().chatItem
    }
    if (file != null) removeFile(file.filePath)
    return null
  }

  // the state is passed in by a send that must not read the current one - see sendMessageAsync
  fun checkLinkPreview(cs: ComposeState = composeState.value): MsgContent {
    val msgText = cs.message.text
    return when (val composePreview = cs.preview) {
      is ComposePreview.CLinkPreview -> {
        val parsedMsg = parseToMarkdown(msgText)
        val url = getMessageLinks(parsedMsg).first
        val lp = composePreview.linkPreview
        if (lp != null && url == lp.uri) {
          MsgContent.MCLink(msgText, preview = lp)
        } else {
          MsgContent.MCText(msgText)
        }
      }

      else -> MsgContent.MCText(msgText)
    }
  }

  fun sending() {
    composeState.value = composeState.value.copy(inProgress = true)
  }

  // composeState and its inProgress flag are shared between the chats opened in this view, and sending is not cancelled
  // when the chat is switched - a send may only clear or reset the state while it still holds the message that was sent
  fun composeHasSentMessage(): Boolean = chatModel.chatId.value == chat.id && composeState.value.inProgress

  suspend fun sendMemberContactInvitation() {
    val mc = checkLinkPreview()
    sending()
    val contact = chatModel.controller.apiSendMemberContactInvitation(chat.remoteHostId, chat.chatInfo.apiId, mc)
    if (contact != null) {
      withContext(Dispatchers.Main) {
        chatsCtx.updateContact(chat.remoteHostId, contact)
        if (composeHasSentMessage()) clearState()
      }
    } else withContext(Dispatchers.Main) {
      if (composeHasSentMessage()) composeState.value = composeState.value.copy(inProgress = false)
    }
  }

  suspend fun sendConnectPreparedContact() {
    val mc = checkLinkPreview()
    sending()
    val incognito = if (chat.chatInfo.profileChangeProhibited) chat.chatInfo.incognito else chatModel.controller.appPrefs.incognito.get()
    val contact = chatModel.controller.apiConnectPreparedContact(
      rh = chat.remoteHostId,
      contactId = chat.chatInfo.apiId,
      incognito = incognito,
      msg = mc
    )
    if (contact != null) {
      withContext(Dispatchers.Main) {
        chatsCtx.updateContact(chat.remoteHostId, contact)
        if (composeHasSentMessage()) clearState()
      }
    } else withContext(Dispatchers.Main) {
      if (composeHasSentMessage()) composeState.value = composeState.value.copy(inProgress = false)
    }
  }

  fun showSendConnectPreparedContactAlert() {
    val empty = composeState.value.whitespaceOnly
    AlertManager.shared.showAlertDialogStacked(
      title = generalGetString(MR.strings.compose_view_send_contact_request_alert_question),
      text = generalGetString(MR.strings.compose_view_send_contact_request_alert_text),
      confirmText = (
          if (empty)
            generalGetString(MR.strings.compose_view_send_request_without_message)
          else
            generalGetString(MR.strings.compose_view_send_request)
          ),
      onConfirm = { withApi { sendConnectPreparedContact() } },
      dismissText = (
          if (empty)
            generalGetString(MR.strings.compose_view_add_message)
          else
            generalGetString(MR.strings.cancel_verb)
          )
    )
  }

  suspend fun connectPreparedGroup() {
    val mc = checkLinkPreview()
    sending()
    val incognito = if (chat.chatInfo.profileChangeProhibited) chat.chatInfo.incognito else chatModel.controller.appPrefs.incognito.get()
    val result = chatModel.controller.apiConnectPreparedGroup(
      rh = chat.remoteHostId,
      groupId = chat.chatInfo.apiId,
      incognito = incognito,
      msg = mc
    )
    if (result != null) {
      val (groupInfo, relayResults) = result
      withContext(Dispatchers.Main) {
        chatsCtx.updateGroup(chat.remoteHostId, groupInfo)
        chatModel.channelRelayHostnames.remove(groupInfo.groupId)
        chatModel.groupMembers.value = relayResults.map { it.relayMember }
        chatModel.populateGroupMembersIndexes()
        if (composeHasSentMessage()) clearState()
      }
    } else withContext(Dispatchers.Main) {
      if (composeHasSentMessage()) composeState.value = composeState.value.copy(inProgress = false)
    }
  }

  // toChat is the chat the message was composed in - it differs from the one this view shows only for the live message
  // committed by a chat switch, which has no context item, so the forwarding, editing and reporting branches below
  // cannot run with a different chat. cs is that send's state, captured before the switch replaced it.
  suspend fun sendMessageAsync(text: String?, live: Boolean, ttl: Int?, sign: Boolean = false, toChat: Chat = chat, cs: ComposeState = composeState.value): List<ChatItem>? {
    // a send for another chat may not write to composeState, even after that chat is opened again - it was handed over
    fun composeIsForSend(): Boolean = toChat.id == chat.id
    var sent: List<ChatItem>?
    var lastMessageFailedToSend: ComposeState? = null
    val msgText = text ?: cs.message.text

    suspend fun forwardItem(rhId: Long?, forwardedItem: List<ChatItem>, fromChatInfo: ChatInfo, ttl: Int?): List<ChatItem>? {
      val chatItems = controller.apiForwardChatItems(
        rh = rhId,
        toChatType = chat.chatInfo.chatType,
        toChatId = chat.chatInfo.apiId,
        toScope = chat.chatInfo.groupChatScope(),
        sendAsGroup = chat.chatInfo.sendAsGroup,
        fromChatType = fromChatInfo.chatType,
        fromChatId = fromChatInfo.apiId,
        fromScope = fromChatInfo.groupChatScope(),
        itemIds = forwardedItem.map { it.id },
        ttl = ttl
      )

      withContext(Dispatchers.Main) {
        chatItems?.forEach { chatItem ->
          chatModel.addSentChatItem(chatsCtx, rhId, chat.chatInfo, chatItem)
        }
      }

      if (chatItems != null && chatItems.count() < forwardedItem.count()) {
        AlertManager.shared.showAlertMsg(
          title = String.format(generalGetString(MR.strings.forward_files_messages_deleted_after_selection_title), forwardedItem.count() - chatItems.count()),
          text = generalGetString(MR.strings.forward_files_messages_deleted_after_selection_desc)
        )
      }

      return chatItems
    }

    fun constructFailedMessage(cs: ComposeState): ComposeState {
      val preview = when (cs.preview) {
        is ComposePreview.MediaPreview -> {
          ComposePreview.MediaPreview(
            if (cs.preview.images.isNotEmpty()) listOf(cs.preview.images.last()) else emptyList(),
            if (cs.preview.content.isNotEmpty()) listOf(cs.preview.content.last()) else emptyList()
          )
        }
        else -> cs.preview
      }
      return cs.copy(inProgress = false, preview = preview)
    }

    fun showMediaTooLargeAlert(maxBytes: Long) {
      AlertManager.shared.showAlertMsg(
        title = generalGetString(MR.strings.large_file),
        text = String.format(generalGetString(MR.strings.maximum_supported_file_size), formatBytes(maxBytes))
      )
    }

    fun showMediaProcessingFailedAlert() {
      AlertManager.shared.showAlertMsg(
        title = generalGetString(MR.strings.error),
        text = generalGetString(MR.strings.media_preview_processing_failed)
      )
    }

    fun updateMsgContent(msgContent: MsgContent): MsgContent {
      return when (msgContent) {
        is MsgContent.MCText -> checkLinkPreview(cs)
        is MsgContent.MCLink -> checkLinkPreview(cs)
        is MsgContent.MCImage -> MsgContent.MCImage(msgText, image = msgContent.image)
        is MsgContent.MCVideo -> MsgContent.MCVideo(msgText, image = msgContent.image, duration = msgContent.duration)
        is MsgContent.MCVoice -> MsgContent.MCVoice(msgText, duration = msgContent.duration)
        is MsgContent.MCFile -> MsgContent.MCFile(msgText)
        is MsgContent.MCReport -> MsgContent.MCReport(msgText, reason = msgContent.reason)
        is MsgContent.MCChat -> {
          val linkStr = msgContent.chatLink.connLinkStr
          val text = if (msgText.isEmpty()) linkStr else "$msgText\n$linkStr"
          MsgContent.MCChat(text, chatLink = msgContent.chatLink, ownerSig = msgContent.ownerSig)
        }
        is MsgContent.MCUnknown -> MsgContent.MCUnknown(type = msgContent.type, text = msgText, json = msgContent.json)
      }
    }

    fun showReportsInSupportChatAlert() {
      AlertManager.shared.showAlertDialog(
        title = generalGetString(MR.strings.report_sent_alert_title),
        text = generalGetString(MR.strings.report_sent_alert_msg_view_in_support_chat),
        confirmText = generalGetString(MR.strings.ok),
        dismissText = generalGetString(MR.strings.dont_show_again),
        onDismiss = {
          chatModel.controller.appPrefs.showReportsInSupportChatAlert.set(false)
        },
      )
    }

    suspend fun sendReport(reportReason: ReportReason, chatItemId: Long): List<ChatItem>? {
      val cItems = chatModel.controller.apiReportMessage(chat.remoteHostId, chat.chatInfo.apiId, chatItemId, reportReason, msgText)
      if (chatModel.controller.appPrefs.showReportsInSupportChatAlert.get()) showReportsInSupportChatAlert()
      return cItems?.map { it.chatItem }
    }

    suspend fun updateMessage(ei: ChatItem, chat: Chat, live: Boolean): ChatItem? {
      val cInfo = chat.chatInfo
      val oldMsgContent = ei.content.msgContent
      if (oldMsgContent != null) {
        val updatedItem = chatModel.controller.apiUpdateChatItem(
          rh = chat.remoteHostId,
          type = cInfo.chatType,
          id = cInfo.apiId,
          scope = cInfo.groupChatScope(),
          itemId = ei.meta.itemId,
          updatedMessage = UpdatedMessage(updateMsgContent(oldMsgContent), cs.memberMentions),
          live = live
        )
        if (updatedItem != null) {
          withContext(Dispatchers.Main) {
            chatsCtx.upsertChatItem(chat.remoteHostId, cInfo, updatedItem.chatItem)
          }
        }
        return updatedItem?.chatItem
      }
      return null
    }

    val liveMessage = cs.liveMessage
    if (!live && composeIsForSend()) {
      if (liveMessage != null) composeState.value = cs.copy(liveMessage = null)
      sending()
    }
    if (!cs.forwarding || chatModel.draft.value?.forwarding == true) {
      clearCurrentDraft(toChat)
    }

    if (cs.contextItem is ComposeContextItem.ForwardingItems) {
      sent = forwardItem(chat.remoteHostId, cs.contextItem.chatItems, cs.contextItem.fromChatInfo, ttl = ttl)
      if (sent == null) {
        lastMessageFailedToSend = constructFailedMessage(cs)
      }
      if (cs.message.text.isNotEmpty()) {
        sent?.mapIndexed { index, message ->
          if (index == sent!!.lastIndex) {
            // the current state, not cs: forwarding is never reached from the chat switch, and keeps what was typed
            // while it was in flight
            send(chat, checkLinkPreview(), quoted = message.id, live = false, ttl = ttl, mentions = cs.memberMentions, sign = sign)
          } else {
            message
          }
        }
      }
    }
    else if (cs.contextItem is ComposeContextItem.EditingItem) {
      val ei = cs.contextItem.chatItem
      val updatedMessage = updateMessage(ei, chat, live)
      sent = if (updatedMessage != null) listOf(updatedMessage) else null
      lastMessageFailedToSend = if (updatedMessage == null) constructFailedMessage(cs) else null
    } else if (liveMessage != null && liveMessage.sent) {
      val updatedMessage = updateMessage(liveMessage.chatItem, toChat, live)
      sent = if (updatedMessage != null) listOf(updatedMessage) else null
    } else if (cs.contextItem is ComposeContextItem.ReportedItem) {
      sent = sendReport(cs.contextItem.reason, cs.contextItem.chatItem.id)
    } else {
      val msgs: ArrayList<MsgContent> = ArrayList()
      val files: ArrayList<CryptoFile> = ArrayList()
      val popopxMediaSourceUris: ArrayList<URI?> = ArrayList()
      val popopxDeferredTemps = HashMap<String, File>()
      val remoteHost = chatModel.currentRemoteHost.value
      when (val preview = cs.preview) {
        ComposePreview.NoPreview -> msgs.add(MsgContent.MCText(msgText))
        is ComposePreview.CLinkPreview -> msgs.add(checkLinkPreview(cs))
        is ComposePreview.ChatLinkPreview -> {
          val linkStr = preview.chatLink.connLinkStr
          val text = if (msgText.isEmpty()) linkStr else "$msgText\n$linkStr"
          msgs.add(MsgContent.MCChat(text, preview.chatLink, preview.ownerSig))
        }
        is ComposePreview.MediaPreview -> {
          // The ceiling is a property of the conversation the bytes are going to, which for an inline reply is
          // `toChat` rather than the chat the composer is attached to.
          val members = popopxGroupMemberCount(toChat)
          preview.content.forEachIndexed { index, upload ->
            val gated = upload.isFullImage || upload.isEdited
            val file: CryptoFile? = when (upload) {
              is UploadContent.SimpleImage -> {
                if (gated) {
                  val clean = withContext(Dispatchers.IO) {
                    runCatching { popopxSanitizeImageFile(upload.uri) }.getOrNull()
                  }
                  if (clean == null) {
                    showMediaProcessingFailedAlert()
                    null
                  } else if (remoteHost == null) {
                    try {
                      withContext(Dispatchers.IO) {
                        popopxSavePreparedMediaFile(clean, "IMG", cs.maxFileSize)
                      }
                    } catch (e: FileTooLargeException) {
                      showMediaTooLargeAlert(cs.maxFileSize)
                      null
                    } catch (e: Exception) {
                      Log.e(TAG, "Unable to save sanitized image: ${e.stackTraceToString()}")
                      showMediaProcessingFailedAlert()
                      null
                    } finally {
                      clean.delete()
                    }
                  } else if (clean.length() > cs.maxFileSize) {
                    clean.delete()
                    showMediaTooLargeAlert(cs.maxFileSize)
                    null
                  } else {
                    popopxDeferredTemps[clean.absolutePath] = clean
                    CryptoFile.plain(clean.absolutePath)
                  }
                } else if (remoteHost == null) {
                  popopxOutgoingFile(upload.uri, cs.maxFileSize, members, "IMG") { saveImage(upload.uri) }
                } else {
                  desktopSaveImageInTmp(upload.uri)
                }
              }
              is UploadContent.AnimatedImage -> {
                // Never re-encoded: an animated file is passed through whole by the engine, exactly as on iOS, so
                // there is nothing for this branch to gain and a GIF would lose its frames.
                if (remoteHost == null) {
                  saveAnimImage(upload.uri, cs.maxFileSize)
                } else {
                  val clean = withContext(Dispatchers.IO) {
                    runCatching { popopxSanitizeImageFile(upload.uri) }.getOrNull()
                  }
                  if (clean == null) {
                    showMediaProcessingFailedAlert()
                    null
                  } else if (clean.length() > cs.maxFileSize) {
                    clean.delete()
                    showMediaTooLargeAlert(cs.maxFileSize)
                    null
                  } else {
                    popopxDeferredTemps[clean.absolutePath] = clean
                    CryptoFile.plain(clean.absolutePath)
                  }
                }
              }
              is UploadContent.Video -> {
                val durationMs = upload.duration.toLong().coerceAtLeast(0L) * 1000L
                if (gated) {
                  val clean = withContext(Dispatchers.IO) {
                    runCatching { popopxSanitizeVideoFile(upload.uri, durationMs) }.getOrNull()
                  }
                  if (clean == null) {
                    showMediaProcessingFailedAlert()
                    null
                  } else if (remoteHost == null) {
                    try {
                      withContext(Dispatchers.IO) {
                        popopxSavePreparedMediaFile(clean, "video", cs.maxFileSize)
                      }
                    } catch (e: FileTooLargeException) {
                      showMediaTooLargeAlert(cs.maxFileSize)
                      null
                    } catch (e: Exception) {
                      Log.e(TAG, "Unable to save sanitized video: ${e.stackTraceToString()}")
                      showMediaProcessingFailedAlert()
                      null
                    } finally {
                      clean.delete()
                    }
                  } else if (clean.length() > cs.maxFileSize) {
                    clean.delete()
                    showMediaTooLargeAlert(cs.maxFileSize)
                    null
                  } else {
                    popopxDeferredTemps[clean.absolutePath] = clean
                    CryptoFile.plain(clean.absolutePath)
                  }
                } else if (remoteHost == null) {
                  popopxOutgoingFile(upload.uri, cs.maxFileSize, members, "video") {
                    saveFileFromUri(upload.uri, cs.maxFileSize, hiddenFileNamePrefix = "video")
                  }
                } else {
                  CryptoFile.desktopPlain(upload.uri)
                }
              }
            }
            if (file != null) {
              files.add(file)
              popopxMediaSourceUris.add(upload.uri)
              if (upload is UploadContent.Video) {
                msgs.add(MsgContent.MCVideo(
                  if (preview.content.lastIndex == index) msgText else "",
                  preview.images[index],
                  upload.duration,
                  isLooping = upload.isLooping,
                  requiredPoints = upload.requiredPoints,
                  accessPolicy = upload.accessPolicy,
                  qualityPreset = upload.qualityPreset,
                ))
              } else {
                msgs.add(MsgContent.MCImage(if (preview.content.lastIndex == index) msgText else "", preview.images[index]))
              }
            }
          }
        }
        is ComposePreview.VoicePreview -> {
          val tmpFile = File(preview.voice)
          AudioPlayer.stop(tmpFile.absolutePath)
          if (remoteHost == null) {
            val actualFile = File(getAppFilePath(tmpFile.name.replaceAfter(RecorderInterface.extension, "")))
            val file = withContext(Dispatchers.IO) {
              if (chatController.appPrefs.privacyEncryptLocalFiles.get()) {
                val args = try {
                  encryptCryptoFile(tmpFile.absolutePath, actualFile.absolutePath)
                } catch (e: Exception) {
                  Log.e(TAG, "Unable to encrypt plain file: " + e.stackTraceToString())
                  AlertManager.shared.showAlertMsg(title = generalGetString(MR.strings.error), text = e.stackTraceToString())
                  return@withContext null
                } finally {
                  tmpFile.delete()
                }
                CryptoFile(actualFile.name, args)
              } else {
                Files.move(tmpFile.toPath(), actualFile.toPath())
                CryptoFile.plain(actualFile.name)
              }
            }
            if (file != null) {
              files.add(file)
              msgs.add(MsgContent.MCVoice(if (msgs.isEmpty()) msgText else "", preview.durationMs / 1000))
            }
            deleteUnusedFiles()
          } else {
            files.add(CryptoFile.plain(tmpFile.absolutePath))
            // It will be deleted on JVM shutdown or next start (if the app crashes unexpectedly)
            filesToDelete.remove(tmpFile)
            msgs.add(MsgContent.MCVoice(if (msgs.isEmpty()) msgText else "", preview.durationMs / 1000))
          }
        }
        is ComposePreview.FilePreview -> {
          val file = if (remoteHost == null) {
            popopxOutgoingFile(preview.uri, cs.maxFileSize, popopxGroupMemberCount(toChat), null) {
              saveFileFromUri(preview.uri, cs.maxFileSize)
            }
          } else {
            CryptoFile.desktopPlain(preview.uri)
          }
          if (file != null) {
            files.add((file))
            msgs.add(MsgContent.MCFile(if (msgs.isEmpty()) msgText else ""))
          }
        }
      }
      if (msgs.isEmpty()) {
        lastMessageFailedToSend = constructFailedMessage(cs)
      }
      val quotedItemId: Long? = when (cs.contextItem) {
        is ComposeContextItem.QuotedItem -> cs.contextItem.chatItem.id
        else -> null
      }
      sent = null
      try {
        msgs.forEachIndexed { index, content ->
          if (index > 0) delay(100)
          var file = files.getOrNull(index)
          if (remoteHost != null && file != null) {
            val localPath = file.filePath
            file = controller.storeRemoteFile(
              rhId = remoteHost.remoteHostId,
              storeEncrypted = if (content is MsgContent.MCVideo) false else null,
              localPath = localPath
            )
            popopxDeferredTemps.remove(localPath)?.delete()
          }
          val sendResult = send(toChat, content, if (index == 0) quotedItemId else null, file,
            live = if (content !is MsgContent.MCVoice && index == msgs.lastIndex) live else false,
            ttl = ttl,
            mentions = cs.memberMentions,
            sign = sign
          )
          sent = if (sendResult != null) listOf(sendResult) else null
          if (sendResult != null) {
            val sourceUri = popopxMediaSourceUris.getOrNull(index)
            if (sourceUri != null) {
              popopxDeleteMediaEditTemp(sourceUri)
              PopopxOutgoingMediaCache.discard(sourceUri)
            }
          }
          if (sent == null && index == msgs.lastIndex && cs.liveMessage == null) {
            constructFailedMessage(cs)
            // it's the last message in the series so if it fails, restore it in ComposeView for editing
            lastMessageFailedToSend = constructFailedMessage(cs)
          }
        }
      } finally {
        popopxDeferredTemps.values.forEach { it.delete() }
      }
    }
    val wasForwarding = cs.forwarding
    val forwardingFromChatId = (cs.contextItem as? ComposeContextItem.ForwardingItems)?.fromChatInfo?.id
    val lastFailed = lastMessageFailedToSend
    // composeState is shared between the chats opened in this view, and this runs after the send API call, so the user
    // could have switched chats or typed another message in the meantime - only the message that was sent may be
    // cleared or restored. On Main, so that these checks and changes are not interleaved with the user switching
    // chats or typing.
    withContext(Dispatchers.Main) {
      val chatIsOpen = composeIsForSend() && chatModel.chatId.value == chat.id
      // a live message is held in the compose state of the chat it is sent to, but only while that chat is the one open
      val liveSend = live || cs.liveMessage != null
      val sentMessageInCompose = chatIsOpen && (liveSend || composeState.value.inProgress)
      if (sentMessageInCompose) {
        if (lastFailed == null) {
          clearState(live)
        } else {
          composeState.value = lastFailed
        }
      }
      val draft = chatModel.draft.value
      if (wasForwarding && chatModel.draftChatId.value == draftChatId(chat.chatInfo.id, chatScope) && forwardingFromChatId != chat.chatInfo.id && draft != null) {
        if (sentMessageInCompose) composeState.value = draft
      } else {
        clearCurrentDraft(toChat)
        // liveSend excluded: a failing keystroke send would otherwise write a draft on every attempt
        if (!sentMessageInCompose && !liveSend && lastFailed != null) {
          // the message was not sent, so it is restored in the chat it was composed in, or kept as its draft if another chat is open
          if (chatIsOpen && composeState.value.empty) {
            composeState.value = lastFailed
          } else if (saveLastDraft) {
            chatModel.draft.value = lastFailed
            chatModel.draftChatId.value = draftChatId(chat.id, chatScope)
          }
        }
      }
    }
    return sent
  }

  // The `Live broadcast` / `Group conference` entries: open encrypted live/stage pre-start settings.
  LaunchedEffect(attachmentOption.value) {
    if (attachmentOption.value != AttachmentOption.LiveBroadcast &&
      attachmentOption.value != AttachmentOption.GroupConference
    ) return@LaunchedEffect
    val conference = attachmentOption.value == AttachmentOption.GroupConference
    attachmentOption.value = null
    val info = chat.chatInfo
    val kind = when (info) {
      is ChatInfo.Direct -> "direct"
      is ChatInfo.Group -> if (info.groupInfo.groupProfile?.isChannel == true) "channel" else "group"
      else -> "chat"
    }
    val groupId = if (kind == "group") (info as? ChatInfo.Group)?.groupInfo?.groupId ?: 0L else 0L
    val targetId = info.id
    ModalManager.fullscreen.showCustomModal { close ->
      LiveBroadcastView(
        targetKind = kind,
        targetId = targetId,
        groupId = groupId,
        defaultStageMode = if (kind == "group") PopopxStageMode.MEETING else PopopxStageMode.MULTI_SPEAKER_LIVE,
        close = close,
      )
    }
  }

  // The `Schedule` entry in the attachment panel. The platform pickers deliberately do not consume
  // this option, so this is the only effect that clears it. The finished card travels as one ordinary
  // non-live message through the same gate as every other send. The alerts below are iOS's own order
  // (`popopxPlusAction(.schedule)`, ComposeView.swift:1831-1840); the cell is already filtered to a
  // direct chat that can send, so they back the narrow window where the chat changed while the
  // panel was open.
  LaunchedEffect(attachmentOption.value) {
    if (attachmentOption.value != AttachmentOption.Schedule) return@LaunchedEffect
    attachmentOption.value = null
    if (popopxShortTextActive) return@LaunchedEffect
    when {
      composeState.value.attachmentDisabled -> AlertManager.shared.showAlertMsg(
        title = generalGetString(MR.strings.schedule_send_blocked_title),
        text = generalGetString(MR.strings.schedule_send_blocked_message),
      )
      !chat.chatInfo.sendMsgEnabled -> AlertManager.shared.showAlertMsg(
        title = generalGetString(MR.strings.chat_not_ready_title),
        text = generalGetString(MR.strings.chat_not_ready_send_msg),
      )
      else -> {
        val contactId = (chat.chatInfo as? ChatInfo.Direct)?.contact?.contactId
        if (contactId == null || contactId <= 0) return@LaunchedEffect
        ModalManager.center.showCustomModal { close ->
          PopopxScheduleComposerView(close = close, counterOf = null) { proposal ->
            close()
            if (PopopxScheduleWire.isValid(proposal)) {
              withLongRunningApi(slow = 60_000) {
                sendMessageAsync(PopopxScheduleWire.wireText(proposal), live = false, ttl = null)
              }
            }
          }
        }
      }
    }
  }

  // Red packet and gift-card wires are standalone messages: like a location they go through `send`
  // directly, never `sendMessageAsync`, so the composer draft, mentions and link preview stay exactly
  // as the user left them. The returned item id lets the sheet close and land on the new bubble.
  suspend fun popopxSendStandaloneText(text: String): PopopxSilentSendOutcome? {
    if (!PopopxMembershipGate.shared.allows(PopopxMembershipAction.SEND_MESSAGE)) return null
    return withContext(Dispatchers.Default) {
      send(
        chat, MsgContent.MCText(text),
        quoted = null, file = null, live = false, ttl = null, mentions = emptyMap(), sign = false
      )?.let { PopopxSilentSendOutcome(it.id) }
    }
  }

  // The `Red packet` entry: the sheet owns the debit, the signature and the delivery, and it
  // re-delivers its own text unchanged on retry. Like Schedule, no platform picker consumes this
  // option, so this effect is the only one that clears it. The wire line is an ordinary non-live
  // message, exactly the shape iOS sends.
  LaunchedEffect(attachmentOption.value) {
    if (attachmentOption.value != AttachmentOption.RedPacket) return@LaunchedEffect
    attachmentOption.value = null
    if (popopxShortTextActive) return@LaunchedEffect
    val direct = chat.chatInfo as? ChatInfo.Direct ?: return@LaunchedEffect
    if (direct.contact.contactId <= 0) return@LaunchedEffect
    ModalManager.center.showCustomModal { close ->
      PopopxSendRedPacketSheet(
        close = close,
        destinationName = direct.contact.profile.displayName,
        onSendText = { text -> popopxSendStandaloneText(text) },
        onSentItem = onSentItem,
      )
    }
  }

  // The `Gift card` / `Compute Credits gift card` entries. iOS opens the gift sheet for `.giftCard`
  // and `PopopxCreditsStoreView(contactId:)` (the store page's gift segment) for `.creditsGiftCard`
  // (`ComposeView.swift:1825-1832`); this build's one gift surface now carries both families as a
  // segment, so the credit cell opens it on the compute-point family (mint face value → PPXC1- card).
  // The cells only exist in a direct chat that can send (the plus panel gates them on
  // `directChat && sendMsgEnabled`), and iOS keeps a `guard let contactId` above the sheet — that
  // guard is the `return` below, for the window where the chat changed under the panel. Like
  // Schedule, no platform picker consumes these options, so this effect is the only one that clears
  // them.
  LaunchedEffect(attachmentOption.value) {
    if (attachmentOption.value != AttachmentOption.GiftCard &&
      attachmentOption.value != AttachmentOption.CreditsGiftCard
    ) {
      return@LaunchedEffect
    }
    val creditsGift = attachmentOption.value == AttachmentOption.CreditsGiftCard
    attachmentOption.value = null
    if (popopxShortTextActive) return@LaunchedEffect
    val direct = chat.chatInfo as? ChatInfo.Direct ?: return@LaunchedEffect
    if (direct.contact.contactId <= 0) return@LaunchedEffect
    ModalManager.center.showCustomModal { close ->
      PopopxGiftBadgeCardSheet(
        close = close,
        contactId = direct.contact.contactId,
        startWithCredits = creditsGift,
        onSentItem = onSentItem,
      )
    }
  }

  // toChat and composed are for the chat switch, which hands the compose state over to the chat it opened; passing
  // toChat without doing that leaves the sent message in the input
  fun sendMessage(ttl: Int?, sign: Boolean = false, toChat: Chat = chat, composed: ComposeState? = null) {
    // Composer taps claim the state synchronously, before the coroutine is scheduled:
    // `sending()` inside sendMessageAsync runs only once its coroutine starts, so a second tap
    // in that window would send the same draft twice. composeState is shared with the chat
    // switch (which always passes `composed`), so only taps for the open chat claim here; every
    // exit path of sendMessageAsync releases the flag again (clearState or the failed draft).
    if (composed == null && toChat.id == chat.id) {
      if (composeState.value.inProgress) return
      composeState.value = composeState.value.copy(inProgress = true)
    }
    withLongRunningApi(slow = 120_000) {
      sendMessageAsync(null, false, ttl, sign, toChat, composed ?: composeState.value)
    }
  }

  // The top-secret tier's send path, ported from iOS `popopxComposerSend` + `popopxSendSecure*`
  // (ComposeView.swift:1618-1670, :1976-2135). The route table is read at the gesture and read
  // again at send time, so the decision always sees the draft that is really going out.
  fun popopxSecureFlags(cs: ComposeState = composeState.value) = cs.popopxSecureFlags()

  fun popopxSecureBlocked(refusal: PopopxSecureRouteRefusal) {
    AlertManager.shared.showAlertMsg(
      title = generalGetString(MR.strings.secure_send_refused_title),
      text = popopxSecureRefusalSentence(refusal)
    )
  }

  fun popopxSecureNotSent(sentence: String) {
    AlertManager.shared.showAlertMsg(
      title = generalGetString(MR.strings.secure_not_sent_title),
      text = sentence
    )
  }

  // The destination of "Send location" (iOS `popopxSendLocation`, ComposeView.swift:1869-1900). On the
  // wire a location is one plain text line, so it shares the ordinary text decision table. It
  // deliberately bypasses `sendMessageAsync`: that chain drags the draft along (the six branches of
  // `composeState.preview`) and clears it at the end - a location is a standalone message, and the box
  // and its link preview must stay exactly as they are. It also never enters the compose-link path:
  // `popopx://loc` and one-time invite links share the same scheme, and being treated as a connection
  // link would turn one location message into one add-a-contact.
  fun popopxSendLocation(payload: PopopxLocationPayload) {
    // This chain carries no `sendMessageAsync`, so it carries the membership gate itself; `send` would
    // check it again, but the paywall should replace the picker's action before anything is claimed.
    if (!PopopxMembershipGate.shared.allows(PopopxMembershipAction.SEND_MESSAGE)) return
    withLongRunningApi {
      // The tier is one-shot, exactly as on the ordinary path: it goes back to nil after sending, and
      // the next message returns to "not view-once".
      val ttl = popopxBurnSeconds.value
      popopxBurnSeconds.value = null
      send(
        chat, MsgContent.MCText(payload.messageContent),
        quoted = null, file = null, live = false, ttl = ttl, mentions = emptyMap(), sign = false
      )
    }
  }

  // The destination of the profile sheet's Send (iOS `popopxSendProfile`): the two-line card goes first as one
  // plain text message, then each archived image/video follows as its own attachment message. The file name
  // carries the profile id and the media id (`popopx-profile-<profile>-<media>.<jpg|mp4>`) so a receiver can
  // pair the arrived bytes with the manifest slots; the caption line repeats the same two ids. Like a location
  // this is standalone: the draft in the box and its link preview are left exactly as they are.
  fun popopxSendProfile(payload: PopopxProfilePayload) {
    if (!PopopxMembershipGate.shared.allows(PopopxMembershipAction.SEND_MESSAGE)) return
    withLongRunningApi {
      val manifest = payload.manifest
      send(
        chat, MsgContent.MCText(payload.messageContent),
        quoted = null, file = null, live = false, ttl = null, mentions = emptyMap(), sign = false
      ) ?: return@withLongRunningApi
      for (block in manifest.blocks) {
        val media = block.mediaItem ?: continue
        val archived = PopopxProfileStore.shared.mediaFile(manifest.profileId, media.mediaId, media.kind)
        if (!archived.isFile) continue
        val uri = archived.toURI()
        val wireName = "popopx-profile-${manifest.profileId}-${media.mediaId}.${media.kind.fileExtension}"
        val actualFile = File(getAppFilePath(wireName))
        val cryptoFile = withContext(Dispatchers.IO) {
          if (chatController.appPrefs.privacyEncryptLocalFiles.get()) {
            val args = try {
              encryptCryptoFile(archived.absolutePath, actualFile.absolutePath)
            } catch (e: Exception) {
              Log.e(TAG, "Unable to encrypt profile media: ${e.stackTraceToString()}")
              null
            }
            args?.let { CryptoFile(actualFile.name, it) }
          } else {
            try {
              Files.copy(archived.toPath(), actualFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
              CryptoFile.plain(actualFile.name)
            } catch (e: Exception) {
              Log.e(TAG, "Unable to stage profile media: ${e.stackTraceToString()}")
              null
            }
          }
        } ?: continue
        val preview = withContext(Dispatchers.IO) {
          when (media.kind) {
            PopopxProfileMediaKind.IMAGE -> getBitmapFromUri(uri, withAlertOnException = false)
            PopopxProfileMediaKind.VIDEO ->
              getBitmapFromVideo(uri, timestamp = 0L, random = false, withAlertOnException = false).preview
          }
        } ?: continue
        val caption = "👤 " + generalGetString(MR.strings.profile_attach_line_tag) +
          " profile=" + manifest.profileId + " media=" + media.mediaId
        val mc = when (media.kind) {
          PopopxProfileMediaKind.IMAGE -> MsgContent.MCImage(caption, resizeImageToStrSize(preview, 14_000L))
          PopopxProfileMediaKind.VIDEO -> MsgContent.MCVideo(
            caption, resizeImageToStrSize(preview, 14_000L), (media.durationSeconds ?: 1) * 1_000
          )
        }
        send(
          chat, mc,
          quoted = null, file = cryptoFile, live = false, ttl = null, mentions = emptyMap(), sign = false
        )
      }
    }
  }

  // The attachment pickers live down here only because `popopxSendLocation` above is a local function
  // and Kotlin has no forward references; the iOS mount (`ComposeView.swift:853-856`) sits at the same
  // level - the chat view, where the picker's confirmation gate also lives.
  AttachmentSelection(
    composeState,
    attachmentOption,
    composeState::processPickedFile,
    { uris, text -> composeState.popopxOpenMediaPreview(uris, text) },
    sendMsgEnabled = chat.chatInfo.sendMsgEnabled,
    filesProhibited = chatsCtx.secondaryContextFilter == null && !chat.chatInfo.featureEnabled(ChatFeature.Files),
    filesProhibitedMessage = if (chat.chatInfo is ChatInfo.Group) generalGetString(MR.strings.only_owners_can_enable_files_and_media) else null,
    sendLocation = { payload -> popopxSendLocation(payload) },
    sendProfile = { payload -> popopxSendProfile(payload) },
  )

  // The wrap-up after a successful top-secret send: the plaintext in the box, the link preview
  // (a second copy of that same draft) and both tiers go back to empty - one send, one choice.
  // Not clearing the text would leave this message on the sender's own screen permanently.
  fun popopxAfterSecureSend() {
    composeState.value = composeState.value.copy(
      message = ComposeMessage(""),
      parsedMessage = emptyList(),
      mentions = emptyMap(),
    )
    resetLinkPreview()
    popopxSecureSeconds.value = null
    popopxBurnSeconds.value = null
    chatModel.removeLiveDummy()
  }

  fun popopxSendSecureText(plaintext: String, smpTTL: Int?, secureTTL: Int) {
    withLongRunningApi(slow = 120_000) {
      try {
        // The caller's synchronous claim set `isSending`; dropping exactly that bit keeps this
        // re-read from refusing the send as a competing draft (iOS `ignoringOwnSendClaim`).
        val route = PopopxSecureRoute.route(
          composeState.value.preview, secureTTL, popopxSecureFlags().ignoringOwnSendClaim(true)
        )
        if (route !is PopopxSecureRoute.SecureText) {
          // The photo branch is picked by the caller; sealing text over it would send something
          // other than what is on screen. A refusal here is the alert.
          if (route is PopopxSecureRoute.Refused) popopxSecureBlocked(route.refusal)
          return@withLongRunningApi
        }
        if (!chat.chatInfo.sendMsgEnabled) {
          AlertManager.shared.showAlertMsg(
            generalGetString(MR.strings.chat_not_ready_title),
            generalGetString(MR.strings.chat_not_ready_send_msg)
          )
          return@withLongRunningApi
        }
        val utf8 = plaintext.encodeToByteArray()
        if (utf8.isEmpty()) {
          popopxSecureNotSent(generalGetString(MR.strings.secure_not_sent_empty))
          return@withLongRunningApi
        }
        if (utf8.size > PopopxSecurePayload.MAXIMUM_PLAIN_BYTES) {
          popopxSecureNotSent(
            String.format(
              generalGetString(MR.strings.secure_not_sent_too_long),
              PopopxSecurePayload.MAXIMUM_PLAIN_BYTES / 1024,
              utf8.size
            )
          )
          return@withLongRunningApi
        }
        val payload = PopopxSecurePayload.make(plaintext, secureTTL)
        if (payload == null) {
          popopxSecureNotSent(generalGetString(MR.strings.secure_not_sent_sealing))
          return@withLongRunningApi
        }
        // No quote, no mentions and no signature: the wire carries nothing but the ciphertext
        // line. The SMP tier (`smpTTL`) still applies beside the top-secret dwell.
        val sentItem = send(
          chat, MsgContent.MCText(payload.messageContent),
          quoted = null, file = null, live = false, ttl = smpTTL, mentions = emptyMap(), sign = false
        )
        // Only a real send clears the draft: when `send` returns null it has popped its own
        // notice, and clearing the plaintext then would lose a message for nothing.
        if (sentItem != null) popopxAfterSecureSend()
      } finally {
        composeState.value = composeState.value.copy(inProgress = false)
      }
    }
  }

  // The photo branch of an armed top-secret send: the ordinary photo chain with the tier's own
  // duration as the burn timer (the shorter of the two armed tiers wins), so the photo also
  // leaves the server after it. Both tier choices clear only after a message really went out.
  fun popopxSendSecureImage(smpTTL: Int?, secureTTL: Int) {
    if (composeState.value.inProgress) return
    if (!PopopxMembershipGate.shared.allows(PopopxMembershipAction.SEND_MESSAGE)) return
    composeState.value = composeState.value.copy(inProgress = true)
    withLongRunningApi(slow = 120_000) {
      val sent = sendMessageAsync(null, false, PopopxSecureRoute.imageTTLSeconds(smpTTL, secureTTL))
      if (sent != null) {
        popopxSecureSeconds.value = null
        popopxBurnSeconds.value = null
      }
    }
  }

  // The composer's send gesture with the top-secret tier considered first. `smpTTL` is the same
  // one-send-one-choice burn value the ordinary path takes (explicit dropdown timer, or the
  // toolbar key unless editing/forwarding). Unarmed = false means the caller runs the ordinary
  // send instead.
  fun popopxSecureComposerSend(cs: ComposeState, smpTTL: Int?): Boolean {
    val secureTTL = popopxSecureSeconds.value ?: return false
    when (val route = PopopxSecureRoute.route(cs.preview, secureTTL, popopxSecureFlags(cs))) {
      PopopxSecureRoute.SecureText -> {
        // This branch never enters `sendMessageAsync`, so nothing else claims the composer for
        // it; the claim is synchronous, and the coroutine releases it on every exit.
        if (composeState.value.inProgress) return true
        // Membership gate before the claim: a blocked send must not leave the composer claimed,
        // and the paywall page (raised by `allows`) replaces the send entirely.
        if (!PopopxMembershipGate.shared.allows(PopopxMembershipAction.SEND_MESSAGE)) return true
        composeState.value = composeState.value.copy(inProgress = true)
        popopxSendSecureText(cs.message.text, smpTTL, secureTTL)
      }
      PopopxSecureRoute.SecureImage -> popopxSendSecureImage(smpTTL, secureTTL)
      is PopopxSecureRoute.Refused -> popopxSecureBlocked(route.refusal)
    }
    return true
  }

  fun sanitizeMessage(parsedMsg: List<FormattedText>): Triple<String, List<FormattedText>, Int?> {
    var pos = 0
    var updatedMsg = ""
    var sanitizedPos: Int? = null
    val updatedParsedMsg = parsedMsg.map { ft ->
      var updated = ft
      when(ft.format) {
        is Format.Uri -> {
          val sanitized = parseSanitizeUri(ft.text, safe = true)?.uriInfo?.sanitized
          if (sanitized != null) {
            updated = FormattedText(text = sanitized, format = Format.Uri())
            pos += updated.text.count()
            sanitizedPos = pos
          }
        }
        is Format.HyperLink -> {
          val sanitized = parseSanitizeUri(ft.format.linkUri, safe = true)?.uriInfo?.sanitized
          if (sanitized != null) {
            val updatedText = if (ft.format.showText == null) sanitized else "[${ft.format.showText}]($sanitized)"
            updated = FormattedText(text = updatedText, format = Format.HyperLink(showText = ft.format.showText, linkUri = sanitized))
            pos += updated.text.count()
            sanitizedPos = pos
          }
        }
        else ->
          pos += ft.text.count()
      }
      updatedMsg += updated.text
      updated
    }
    return Triple(updatedMsg, updatedParsedMsg, sanitizedPos)
  }

  fun onMessageChange(s: ComposeMessage) {
    var parsedMessage = parseToMarkdown(s.text)
    if (chatModel.controller.appPrefs.privacySanitizeLinks.get() && parsedMessage != null) {
      val (updatedMsg, updatedParsedMsg, sanitizedPos) = sanitizeMessage(parsedMessage)
      if (sanitizedPos == null) {
        composeState.value = composeState.value.copy(message = s, parsedMessage = parsedMessage)
      } else {
        val pos = min(updatedMsg.count(), if (sanitizedPos < s.selection.start) s.selection.start else sanitizedPos)
        val message = s.copy(text = updatedMsg, selection = TextRange(pos))
        composeState.value = composeState.value.copy(message = message, parsedMessage = updatedParsedMsg)
        parsedMessage = updatedParsedMsg
      }
    } else {
      composeState.value = composeState.value.copy(message = s, parsedMessage = parsedMessage ?: FormattedText.plain(s.text))
    }
    if (isShortEmoji(s.text)) {
      textStyle.value = if (s.text.codePoints().count() < 4) largeEmojiFont else mediumEmojiFont
    } else {
      textStyle.value = smallFont
      if (composeState.value.linkPreviewAllowed && chatModel.controller.appPrefs.privacyLinkPreviews.get()) {
        if (s.text.isNotEmpty()) {
          showLinkPreview(parsedMessage)
        } else {
          resetLinkPreview()
          hasPopopxLink.value = false
          composeState.value = composeState.value.copy(preview = ComposePreview.NoPreview)
        }
      } else {
        resetLinkPreview()
        hasPopopxLink.value = s.text.isNotEmpty() && !chat.groupFeatureEnabled(GroupFeature.PopopxLinks) && getMessageLinks(parsedMessage).second
        if (composeState.value.linkPreviewAllowed) composeState.value = composeState.value.copy(preview = ComposePreview.NoPreview)
      }
    }
  }

  fun onAudioAdded(filePath: String, durationMs: Int, finished: Boolean) {
    val file = File(filePath)
    chatModel.filesToDelete.add(file)
    composeState.value = composeState.value.copy(preview = ComposePreview.VoicePreview(filePath, durationMs, finished))
  }

  fun allowVoiceToContact() {
    val contact = (chat.chatInfo as ChatInfo.Direct?)?.contact ?: return
    withBGApi {
      chatModel.controller.allowFeatureToContact(chat.remoteHostId, contact, ChatFeature.Voice)
    }
  }

  fun cancelLinkPreview() {
    val pendingLink = pendingLinkUrl.value
    if (pendingLink != null) {
      cancelledLinks.add(pendingLink)
    }
    val uri = composeState.value.linkPreview?.uri
    if (uri != null) {
      cancelledLinks.add(uri)
    }
    pendingLinkUrl.value = null
    composeState.value = composeState.value.copy(preview = ComposePreview.NoPreview)
  }

  fun removeImage(index: Int) {
    val preview = composeState.value.preview as? ComposePreview.MediaPreview ?: return
    if (index !in preview.images.indices || index !in preview.content.indices) return
    val content = preview.content[index]
    val images = preview.images.toMutableList().also { it.removeAt(index) }
    val contentList = preview.content.toMutableList().also { it.removeAt(index) }
    // A dismissed thumbnail's pick-time preparation (staged copy + engine output) has no future.
    PopopxOutgoingMediaCache.discard(content.uri)
    popopxDeleteMediaEditTemp(content.uri)
    composeState.value = composeState.value.copy(
      preview = if (images.isEmpty()) ComposePreview.NoPreview else ComposePreview.MediaPreview(images, contentList)
    )
  }

  fun cancelVoice() {
    val filePath = recState.value.filePathNullable
    recState.value = RecordingState.NotStarted
    composeState.value = composeState.value.copy(preview = ComposePreview.NoPreview)
    withBGApi {
      RecorderInterface.stopRecording?.invoke()
      AudioPlayer.stop(filePath)
      filePath?.let { File(it).delete() }
    }
  }

  fun cancelFile() {
    composeState.value = composeState.value.copy(preview = ComposePreview.NoPreview)
  }

  fun truncateToWords(s: String): String {
    var acc = ""
    val word = StringBuilder()
    for (c in s) {
      if (c.isLetter() || c.isDigit()) {
        word.append(c)
      } else {
        acc = acc + word.toString() + c
        word.clear()
      }
    }
    return acc
  }

  suspend fun sendLiveMessage() {
    val cs = composeState.value
    val typedMsg = cs.message.text
    if ((cs.sendEnabled() || cs.contextItem is ComposeContextItem.QuotedItem) && (cs.liveMessage == null || !cs.liveMessage.sent)) {
      val ci = sendMessageAsync(typedMsg, live = true, ttl = null)
      if (!ci.isNullOrEmpty()) {
        composeState.value = composeState.value.copy(liveMessage = LiveMessage(ci.last(), typedMsg = typedMsg, sentMsg = typedMsg, sent = true))
      }
    } else if (cs.liveMessage == null) {
      val cItem = chatModel.addLiveDummy(chat.chatInfo)
      composeState.value = composeState.value.copy(liveMessage = LiveMessage(cItem, typedMsg = typedMsg, sentMsg = typedMsg, sent = false))
    }
  }

  fun liveMessageToSend(lm: LiveMessage, t: String): String? {
    val s = if (t != lm.typedMsg) truncateToWords(t) else t
    return if (s != lm.sentMsg) s else null
  }

  suspend fun updateLiveMessage() {
    val typedMsg = composeState.value.message
    val liveMessage = composeState.value.liveMessage
    if (liveMessage != null) {
      val sentMsg = liveMessageToSend(liveMessage, typedMsg.text)
      if (sentMsg != null) {
        val ci = sendMessageAsync(sentMsg, live = true, ttl = null)
        if (!ci.isNullOrEmpty()) {
          composeState.value = composeState.value.copy(liveMessage = LiveMessage(ci.last(), typedMsg = typedMsg.text, sentMsg = sentMsg, sent = true))
        }
      } else if (liveMessage.typedMsg != typedMsg.text) {
        composeState.value = composeState.value.copy(liveMessage = liveMessage.copy(typedMsg = typedMsg.text))
      }
    }
  }

  fun editPrevMessage() {
    if (composeState.value.contextItem != ComposeContextItem.NoContextItem || composeState.value.preview != ComposePreview.NoPreview) return
    val lastEditable = chatsCtx.chatItems.value.findLast { it.meta.editable }
    if (lastEditable != null) {
      composeState.value = ComposeState(editingItem = lastEditable, useLinkPreviews = useLinkPreviews).copy(maxFileSize = composeState.value.maxFileSize)
    }
  }

  @Composable
  fun previewView() {
    // Android only: the engine runs inside the send, just before the bytes are handed to the core, so without this
    // the user taps send and nothing appears to happen for the length of a re-encode.
    if (appPlatform.isAndroid && PopopxOutgoingMediaInterceptor.shared.isProcessing) {
      PopopxMediaProcessingCapsule(PopopxOutgoingMediaInterceptor.shared.statusText)
    }
    when (val preview = composeState.value.preview) {
      ComposePreview.NoPreview -> {}
      is ComposePreview.CLinkPreview -> ComposeLinkView(
        preview.linkPreview,
        ::cancelLinkPreview,
        cancelEnabled = !composeState.value.inProgress
      )
      is ComposePreview.ChatLinkPreview -> ComposeChatLinkView(
        chatLink = preview.chatLink,
        cancelEnabled = !composeState.value.inProgress,
        cancelPreview = { composeState.value = composeState.value.copy(preview = ComposePreview.NoPreview) }
      )
      is ComposePreview.MediaPreview -> ComposeImageView(
        preview,
        ::removeImage,
        cancelEnabled = !composeState.value.editing && !composeState.value.inProgress
      )
      is ComposePreview.VoicePreview -> ComposeVoiceView(
        preview.voice,
        preview.durationMs,
        preview.finished,
        cancelArmed = (recState.value as? RecordingState.Started)?.cancelArmed == true,
        cancelEnabled = !composeState.value.editing && !composeState.value.inProgress,
        ::cancelVoice
      )
      is ComposePreview.FilePreview -> ComposeFileView(
        preview.fileName,
        ::cancelFile,
        cancelEnabled = !composeState.value.editing && !composeState.value.inProgress
      )
    }
  }

  @Composable
  fun MsgNotAllowedView(reason: String, icon: Painter) {
    val color = MaterialTheme.appColors.receivedQuote
    Row(Modifier.fillMaxWidth().background(color).padding(horizontal = DEFAULT_PADDING_HALF, vertical = DEFAULT_PADDING_HALF * 1.5f), verticalAlignment = Alignment.CenterVertically) {
      Icon(icon, null, tint = MaterialTheme.colors.secondary)
      Spacer(Modifier.width(DEFAULT_PADDING_HALF))
      Text(reason, fontStyle = FontStyle.Italic)
    }
  }

  @Composable
  fun ReportReasonView(reason: ReportReason) {
    val reportText = when (reason) {
      is ReportReason.Spam -> generalGetString(MR.strings.report_compose_reason_header_spam)
      is ReportReason.Illegal -> generalGetString(MR.strings.report_compose_reason_header_illegal)
      is ReportReason.Profile -> generalGetString(MR.strings.report_compose_reason_header_profile)
      is ReportReason.Community -> generalGetString(MR.strings.report_compose_reason_header_community)
      is ReportReason.Other -> generalGetString(MR.strings.report_compose_reason_header_other)
      is ReportReason.Unknown -> null // should never happen
    }

    if (reportText != null) {
      val color = MaterialTheme.appColors.receivedQuote
      Row(Modifier.fillMaxWidth().background(color).padding(horizontal = DEFAULT_PADDING_HALF, vertical = DEFAULT_PADDING_HALF * 1.5f), verticalAlignment = Alignment.CenterVertically) {
        Text(reportText, fontStyle = FontStyle.Italic, fontSize = 12.sp)
      }
    }
  }

  @Composable
  fun contextItemView() {
    when (val contextItem = composeState.value.contextItem) {
      ComposeContextItem.NoContextItem -> {}
      is ComposeContextItem.QuotedItem -> ContextItemView(listOf(contextItem.chatItem), painterResource(MR.images.ic_reply), chatInfo = chat.chatInfo) {
        composeState.value = composeState.value.copy(contextItem = ComposeContextItem.NoContextItem)
      }
      is ComposeContextItem.EditingItem -> ContextItemView(listOf(contextItem.chatItem), painterResource(MR.images.ic_edit_filled),  chatInfo = chat.chatInfo) {
        clearState()
      }
      is ComposeContextItem.ForwardingItems -> ContextItemView(contextItem.chatItems, painterResource(MR.images.ic_forward), showSender = false,  chatInfo = chat.chatInfo) {
        composeState.value = composeState.value.copy(contextItem = ComposeContextItem.NoContextItem)
      }
      is ComposeContextItem.ReportedItem -> ContextItemView(listOf(contextItem.chatItem), painterResource(MR.images.ic_flag), chatInfo = chat.chatInfo, contextIconColor = Color.Red) {
        composeState.value = composeState.value.copy(contextItem = ComposeContextItem.NoContextItem)
      }
    }
  }

  val ownerRelayState = ownerRelayState(chat, chatModel)
  val subscriberRelayState = subscriberRelayState(chat, chatModel)

  val bridgeIncomingSendable =
    (chat.chatInfo as? ChatInfo.Direct)?.let { direct ->
      PopopxBridgeIncomingChats.isBridgeIncoming(direct.contact.contactId) &&
        runCatching { PopopxReverseMeshRuntime.shared.hasActiveReplyBeacon(direct.contact.contactId) }
          .getOrDefault(false)
    } == true
  val userCantSendReason = rememberUpdatedState(
    if (popopxMeshState.meshBound || bridgeIncomingSendable || popopxShortTextActive) null
    else chat.chatInfo.userCantSendReason((ownerRelayState?.noActiveRelays ?: subscriberRelayState?.noActiveRelays) == true)
  )
  val sendMsgEnabled = rememberUpdatedState(userCantSendReason.value == null)
  val popopxEffectiveSendMsgEnabled =
    rememberUpdatedState(chat.chatInfo.sendMsgEnabled || popopxMeshState.meshBound || bridgeIncomingSendable || popopxShortTextActive)
  val nextSendGrpInv = rememberUpdatedState(chat.nextSendGrpInv && !popopxMeshState.meshBound && !popopxShortTextActive)
  val emojiEnabled = sendMsgEnabled.value && composeState.value.preview !is ComposePreview.VoicePreview
  LaunchedEffect(emojiEnabled) {
    if (!emojiEnabled) emojiPickerShown.value = false
  }
  KeyChangeEffect(emojiPickerShown.value) {
    if (!emojiPickerShown.value && emojiEnabled) focusRequester?.requestFocus()
  }

  fun onEmoji(emoji: String) {
    if (!composeState.value.inProgress) onMessageChange(composeState.value.message.insertingEmoji(emoji))
  }

  @Composable
  fun CommandsButton() {
    val commandsEnabled = !popopxShortTextActive && chat.chatInfo.sendMsgEnabled && chat.chatInfo.menuCommands.isNotEmpty()
    IconButton(
      onClick = { showCommandsMenu.value = !showCommandsMenu.value },
      enabled = commandsEnabled
    ) {
      Box(
        modifier = Modifier.size(28.dp).clip(CircleShape),
        contentAlignment = Alignment.Center
      ) {
        Text("//", style = MaterialTheme.typography.h3.copy(fontStyle = FontStyle.Italic, color = if (commandsEnabled) MaterialTheme.colors.primary else MaterialTheme.colors.secondary))
      }
    }
  }

  @Composable
  fun AttachmentButton() {
    val isGroupAndProhibitedFiles =
      chatsCtx.secondaryContextFilter == null
          && chat.chatInfo is ChatInfo.Group
          && !chat.chatInfo.groupInfo.fullGroupPreferences.files.on(chat.chatInfo.groupInfo.membership)
    val attachmentClicked = if (isGroupAndProhibitedFiles) {
      {
        AlertManager.shared.showAlertMsg(
          title = generalGetString(MR.strings.files_and_media_prohibited),
          text = generalGetString(MR.strings.only_owners_can_enable_files_and_media)
        )
      }
    } else {
      showChooseAttachment
    }
    val attachmentEnabled =
      !popopxShortTextActive
          && !composeState.value.attachmentDisabled
          && sendMsgEnabled.value
          && !isGroupAndProhibitedFiles
          && !nextSendGrpInv.value
    IconButton(
      attachmentClicked,
      enabled = attachmentEnabled
    ) {
      Icon(
        painterResource(MR.images.ic_attach_file_filled_500),
        contentDescription = stringResource(MR.strings.attach),
        tint = if (attachmentEnabled) MaterialTheme.colors.primary else MaterialTheme.colors.secondary,
        modifier = Modifier
          .size(28.dp)
          .clip(CircleShape)
      )
    }
  }

  @Composable
  fun ComposeActionButtons() {
    val cInfo = chat.chatInfo
    Row(
      Modifier.padding(start = 3.dp, end = 1.dp, bottom = if (appPlatform.isAndroid) 2.sp.toDp() else 5.sp.toDp() * fontSizeSqrtMultiplier),
      horizontalArrangement = Arrangement.spacedBy((-8).dp)
    ) {
      val msg = composeState.value.message.text.trim()
      val showAttachment = cInfo !is ChatInfo.Direct || cInfo.contact.profile.peerType != ChatPeerType.Bot || cInfo.featureEnabled(ChatFeature.Files)
      if (cInfo.useCommands && (!showAttachment || msg.isEmpty() || msg.startsWith("/"))) {
        CommandsButton()
      }
      if (showAttachment) {
        AttachmentButton()
      }
      ComposeEmojiButton(emojiPickerShown, emojiEnabled, ::onEmoji)
    }
  }

  fun filesProhibitedHere(): Boolean =
    chatsCtx.secondaryContextFilter == null
      && chat.chatInfo is ChatInfo.Group
      && !chat.chatInfo.groupInfo.fullGroupPreferences.files.on(chat.chatInfo.groupInfo.membership)

  fun attachmentsEnabledHere(): Boolean =
    !popopxShortTextActive && !composeState.value.attachmentDisabled && sendMsgEnabled.value && !filesProhibitedHere() && !nextSendGrpInv.value

  fun chooseQuickGallery() {
    if (filesProhibitedHere()) {
      AlertManager.shared.showAlertMsg(
        title = generalGetString(MR.strings.files_and_media_prohibited),
        text = generalGetString(MR.strings.only_owners_can_enable_files_and_media)
      )
    } else {
      attachmentOption.value = AttachmentOption.GalleryImage
    }
  }

  fun setIncognito(on: Boolean) {
    if (chat.chatInfo.profileChangeProhibited) return
    chatModel.controller.appPrefs.incognito.set(on)
    composeState.value = composeState.value.copy(
      sendIncognito = on,
      maxFileSize = getMaxFileSize(FileProtocol.XFTP, if (on) null else chatModel.currentUser.value?.profile)
    )
  }

  @Composable
  fun ComposeToolbarActions() {
    val cInfo = chat.chatInfo
    val msg = composeState.value.message.text.trim()
    val showAttachment = cInfo !is ChatInfo.Direct || cInfo.contact.profile.peerType != ChatPeerType.Bot || cInfo.featureEnabled(ChatFeature.Files)
    // Same left-to-right order as the iOS bar: emoji, the `+` panel, then the switches.
    ComposeEmojiButton(emojiPickerShown, emojiEnabled, ::onEmoji)
    if (showAttachment) {
      AttachmentButton()
    }
    if (cInfo.useCommands && (!showAttachment || msg.isEmpty() || msg.startsWith("/"))) {
      CommandsButton()
    }

    val burnAllowed = remember(cInfo, popopxShortTextActive) {
      cInfo.featureEnabled(ChatFeature.TimedMessages) && !popopxShortTextActive
    }
    IconButton(
      onClick = {
        popopxBurnSeconds.value = if (popopxBurnSeconds.value == null) {
          chatModel.controller.appPrefs.customDisappearingMessageTime.get()
        } else {
          null
        }
      },
      enabled = burnAllowed && !composeState.value.editing
    ) {
      Icon(
        painterResource(if (popopxBurnSeconds.value != null) MR.images.ic_timer_filled else MR.images.ic_timer),
        stringResource(if (popopxBurnSeconds.value != null) MR.strings.burn_after_reading_on else MR.strings.burn_after_reading),
        tint = if (popopxBurnSeconds.value != null) MaterialTheme.colors.primary else MaterialTheme.colors.secondary,
        modifier = Modifier.size(24.dp)
      )
    }

    val incognito = if (cInfo.profileChangeProhibited) cInfo.incognito else chatModel.controller.appPrefs.incognito.get()
    IconButton(
      onClick = { setIncognito(!incognito) },
      enabled = !cInfo.profileChangeProhibited
    ) {
      Icon(
        painterResource(if (incognito) MR.images.ic_lock_filled else MR.images.ic_lock),
        stringResource(if (incognito) MR.strings.incognito_send_on else MR.strings.incognito_send),
        tint = if (incognito) MaterialTheme.colors.primary else MaterialTheme.colors.secondary,
        modifier = Modifier.size(24.dp)
      )
    }

    val quickEnabled = attachmentsEnabledHere()
    IconButton(
      onClick = { chooseQuickGallery() },
      enabled = quickEnabled
    ) {
      Icon(
        painterResource(MR.images.ic_photo_library),
        stringResource(MR.strings.quick_attachment),
        tint = if (quickEnabled) MaterialTheme.colors.primary else MaterialTheme.colors.secondary,
        modifier = Modifier.size(24.dp)
      )
    }
  }

  @Composable
  fun StopAgentKey(task: PopopxAgentTask, onStopSent: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var acknowledged by remember(task.taskId) { mutableStateOf(false) }
    LaunchedEffect(acknowledged) {
      if (acknowledged) {
        // The host releases its key a touch before this local flag does, so the checkmark stays readable.
        delay(1500)
        acknowledged = false
      }
    }
    IconButton(
      onClick = {
        val contactId = popopxAgentContactId
        if (acknowledged || contactId == null || contactId <= 0) return@IconButton
        scope.launch {
          val delivered = PopopxAgentReceiptResponder.send(task.taskId, PopopxAgentReceiptWire.Decision.CANCEL, "", contactId)
          if (delivered) {
            PopopxAgentReceiptJournal.put(PopopxAgentReceiptJournal.line(PopopxAgentReceiptWire.Decision.CANCEL, ""), task.taskId)
            acknowledged = true
            onStopSent(task.taskId)
          }
        }
      },
      enabled = popopxAgentContactId != null
    ) {
      Box(
        Modifier.size(36.dp).clip(CircleShape).background(MaterialTheme.colors.error),
        contentAlignment = Alignment.Center
      ) {
        Icon(
          painterResource(if (acknowledged) MR.images.ic_check_filled else MR.images.ic_stop_filled),
          stringResource(if (acknowledged) MR.strings.agent_task_stop_sent else MR.strings.agent_task_stop),
          tint = Color.White,
          modifier = Modifier.size(18.dp)
        )
      }
    }
  }

  val allowedVoiceByPrefs = remember(chat.chatInfo, popopxShortTextActive) {
    chat.chatInfo.featureEnabled(ChatFeature.Voice) && !popopxShortTextActive
  }
  LaunchedEffect(allowedVoiceByPrefs) {
    if (!allowedVoiceByPrefs && composeState.value.preview is ComposePreview.VoicePreview) {
      // Voice was disabled right when this user records it, just cancel it
      cancelVoice()
    }
  }
  val needToAllowVoiceToContact = remember(chat.chatInfo) {
    chat.chatInfo is ChatInfo.Direct && with(chat.chatInfo.contact.mergedPreferences.voice) {
      ((userPreference as? ContactUserPref.User)?.preference?.allow == FeatureAllowed.NO || (userPreference as? ContactUserPref.Contact)?.preference?.allow == FeatureAllowed.NO) &&
          contactPreference.allow == FeatureAllowed.YES
    }
  }
  LaunchedEffect(Unit) {
    snapshotFlow { recState.value }
      .distinctUntilChanged()
      .collect {
        when (it) {
          is RecordingState.Started -> onAudioAdded(it.filePath, it.progressMs, false)
          is RecordingState.Finished -> if (it.durationMs > 300) {
            onAudioAdded(it.filePath, it.durationMs, true)
            // Releasing the hold sends the note; the preview exists only to carry the upload.
            sendMessage(ttl = popopxBurnSeconds.value)
          } else {
            cancelVoice()
          }
          is RecordingState.NotStarted -> {}
        }
      }
  }

  KeyChangeEffect(chatModel.chatId.value) { prevChatId ->
    val cs = composeState.value
    if (cs.liveMessage != null && (cs.message.text.isNotEmpty() || cs.liveMessage.sent)) {
      // the chat is already switched, so the live message goes to the chat with the id it had before the switch
      val liveMessageChat = if (prevChatId == null || prevChatId == chat.id) chat else chatsCtx.getChat(prevChatId)
      // if that chat is gone there is nowhere to send it, and it must not be sent to the chat opened instead
      // cs is captured on this thread, before the compose state is replaced below
      if (liveMessageChat != null) sendMessage(null, toChat = liveMessageChat, composed = cs) else clearState()
      resetLinkPreview()
      clearPrevDraft(prevChatId)
      deleteUnusedFiles()
      // the sent message belongs to the chat it was composed in; the chat opened next shows its own draft
      val draft = chatModel.draft.value
      composeState.value = if (draft != null && chatModel.draftChatId.value == draftChatId(chatModel.chatId.value, chatScope)) draft
        else ComposeState(useLinkPreviews = useLinkPreviews)
    } else if (cs.inProgress) {
      clearPrevDraft(prevChatId)
      // the message being sent must not be kept in the compose state, it is shared with the chat opened next;
      // if it fails to send it is restored in this chat or saved as its draft
      clearState()
      // clearState() does not load the draft of the chat opened next, and without this it is never shown and is
      // dropped when that chat is left
      val draft = chatModel.draft.value
      if (draft != null && chatModel.draftChatId.value == draftChatId(chatModel.chatId.value, chatScope)) {
        composeState.value = draft
      }
    } else if (!cs.empty) {
      if (cs.preview is ComposePreview.VoicePreview && !cs.preview.finished) {
        recState.value = RecordingState.NotStarted
        RecorderInterface.stopRecording?.invoke()
        composeState.value = cs.copy(preview = cs.preview.copy(finished = true))
      }
      if (saveLastDraft) {
        chatModel.draft.value = composeState.value
        chatModel.draftChatId.value = draftChatId(prevChatId, chatScope)
      }
      composeState.value = ComposeState(useLinkPreviews = useLinkPreviews)
    } else if (chatModel.draftChatId.value == draftChatId(chatModel.chatId.value, chatScope) && chatModel.draft.value != null) {
      composeState.value = chatModel.draft.value ?: ComposeState(useLinkPreviews = useLinkPreviews)
    } else {
      clearPrevDraft(prevChatId)
      deleteUnusedFiles()
    }
    chatModel.removeLiveDummy()
    CIFile.cachedRemoteFileRequests.clear()
  }
  // Must be composed after KeyChangeEffect above (effects run in composition order),
  // so that on chat switch the previous chat's draft is saved before it is cleared here.
  LaunchedEffect(popopxEffectiveSendMsgEnabled.value) {
    if (!popopxEffectiveSendMsgEnabled.value) {
      clearCurrentDraft()
      clearState()
    }
  }
  // keep the attach size limit in sync with the chat: the user's active badge raises it, but not in incognito chats where no badge is presented
  LaunchedEffect(chat.chatInfo) {
    val incognito = if (chat.chatInfo.profileChangeProhibited) chat.chatInfo.incognito else chatModel.controller.appPrefs.incognito.get()
    composeState.value = composeState.value.copy(
      maxFileSize = getMaxFileSize(FileProtocol.XFTP, if (incognito) null else chatModel.currentUser.value?.profile),
      sendIncognito = incognito
    )
  }
  if (appPlatform.isDesktop) {
    // the same ComposeView is reused when switching chats, so `chat` captured by onDispose would be the chat opened first, not the current one
    val currentChatId = rememberUpdatedState(chat.id)
    // Don't enable this on Android, it breaks it, This method only works on desktop. For Android there is a `KeyChangeEffect(chatModel.chatId.value)`
    DisposableEffect(Unit) {
      onDispose {
        if (chatModel.sharedContent.value is SharedContent.Forward && saveLastDraft && !composeState.value.empty) {
          chatModel.draft.value = composeState.value
          chatModel.draftChatId.value = draftChatId(currentChatId.value, chatScope)
        }
      }
    }
  }
  // support chat is closed without changing chat id, and then `KeyChangeEffect(chatModel.chatId.value)` doesn't save the draft
  DisposableEffect(Unit) {
    onDispose {
      val cs = composeState.value
      // chat change is handled by KeyChangeEffect, unfinished voice recording should not replace the saved draft
      if (chatScope == null || chatModel.chatId.value != scopeChatId || (cs.preview is ComposePreview.VoicePreview && !cs.preview.finished)) return@onDispose
      if (saveLastDraft && !cs.empty) {
        chatModel.draft.value = cs
        chatModel.draftChatId.value = draftChatId(scopeChatId, chatScope)
      } else clearPrevDraft(scopeChatId)
    }
  }

  @Composable
  fun SendMsgView_(
    disableSendButton: Boolean,
    placeholder: String? = null,
    sendToConnect: (() -> Unit)? = null,
    twoRowLayout: Boolean = false,
    toolbarActions: @Composable RowScope.() -> Unit = {},
    primaryOverride: (@Composable () -> Unit)? = null,
    transportCapsule: String? = null,
    onMessageFieldFocused: () -> Unit = {},
  ) {
    val timedMessageAllowed = remember(chat.chatInfo, popopxShortTextActive) {
      chat.chatInfo.featureEnabled(ChatFeature.TimedMessages) && !popopxShortTextActive
    }
    val popopxMeshtasticPreviewAllowed =
      composeState.value.preview is ComposePreview.NoPreview || composeState.value.preview is ComposePreview.CLinkPreview
    val popopxMeshtasticSendAllowed = popopxMeshtasticActive &&
      (popopxCrossBridgeActive || popopxMeshtasticChat.connected) &&
      popopxMeshtasticChat.binding != null &&
      popopxMeshtasticPreviewAllowed &&
      composeState.value.contextItem is ComposeContextItem.NoContextItem &&
      composeState.value.liveMessage == null &&
      composeState.value.mentions.isEmpty()
    val popopxHardwareSendAllowed = popopxHardwareActive &&
      popopxMeshtasticPreviewAllowed &&
      composeState.value.contextItem is ComposeContextItem.NoContextItem &&
      composeState.value.liveMessage == null &&
      composeState.value.mentions.isEmpty()
    val sendButtonColor =
      if (chat.chatInfo.incognito)
        if (isInDarkTheme()) Indigo else Indigo.copy(alpha = 0.7F)
      else MaterialTheme.colors.primary
    SendMsgView(
      composeState,
      showVoiceRecordIcon = true,
      recState,
      chat.chatInfo is ChatInfo.Direct,
      liveMessageAlertShown = chatModel.controller.appPrefs.liveMessageAlertShown,
      sendMsgEnabled = sendMsgEnabled.value,
      userCantSendReason = userCantSendReason.value,
      sendButtonEnabled = sendMsgEnabled.value && !disableSendButton,
      sendToConnect = sendToConnect,
      hideSendButton = !popopxMeshState.meshBound && !popopxShortTextActive && chat.chatInfo.nextConnect && !nextSendGrpInv.value && composeState.value.whitespaceOnly,
      nextConnect = if (popopxMeshState.meshBound || popopxShortTextActive) false else chat.chatInfo.nextConnect,
      needToAllowVoiceToContact = needToAllowVoiceToContact,
      allowedVoiceByPrefs = allowedVoiceByPrefs,
      allowVoiceToContact = ::allowVoiceToContact,
      sendButtonColor = sendButtonColor,
      timedMessageAllowed = timedMessageAllowed,
      showSign = (chat.chatInfo as? ChatInfo.Group)?.groupInfo?.useRelays == true,
      signMessageAlertShown = chatModel.controller.appPrefs.signMessageAlertShown,
      customDisappearingMessageTimePref = chatModel.controller.appPrefs.customDisappearingMessageTime,
      placeholder = if (userCantSendReason.value != null) "" else placeholder ?: composeState.value.placeholder,
      sendMessage = { ttl ->
        val cs = composeState.value
        // An armed burn key applies to the next ordinary send; an explicit timer chosen from the
        // dropdown, an edit and a forward all carry their own meaning and keep it.
        val smpTTL = ttl ?: popopxBurnSeconds.value.takeIf { !cs.editing && !cs.forwarding }
        // An armed top-secret tier takes the draft down its own route; the ordinary send pipeline
        // (link preview, quote, mentions) never sees the plaintext.
        if (popopxSecureComposerSend(cs, smpTTL)) {
          return@SendMsgView
        }
        sendMessage(smpTTL)
        // One send, one choice: the burn tier never leaks onto the next message (iOS clears its
        // `popopxTTLSeconds` on every host send).
        popopxBurnSeconds.value = null
        resetLinkPreview()
      },
      sendSignedMessage = {
        sendMessage(null, sign = true)
        resetLinkPreview()
      },
      sendLiveMessage = if (chat.chatInfo.chatType != ChatType.Local && !popopxShortTextActive) ::sendLiveMessage else null,
      updateLiveMessage = ::updateLiveMessage,
      cancelLiveMessage = {
        composeState.value = composeState.value.copy(liveMessage = null)
        chatModel.removeLiveDummy()
      },
      editPrevMessage = ::editPrevMessage,
      onFilesPasted = { composeState.onFilesAttached(it) },
      onMessageChange = ::onMessageChange,
      textStyle = textStyle,
      focusRequester = focusRequester,
      onMessageFieldFocused = onMessageFieldFocused,
      twoRowLayout = twoRowLayout,
      toolbarActions = toolbarActions,
      primaryOverride = primaryOverride,
      transportCapsule = transportCapsule,
      popopxMeshtasticMode = popopxMeshtasticActive,
      popopxMeshtasticCrossBridge = popopxMeshtasticActive && popopxCrossBridgeActive,
      popopxMeshtasticBytes = if (popopxMeshtasticActive) popopxMeshtasticBytes else 0,
      popopxMeshtasticByteLimit = popopxMeshtasticChat.byteLimit,
      popopxMeshtasticSendAllowed = if (popopxMeshtasticActive) popopxMeshtasticSendAllowed else true,
      popopxMeshtasticRadioSummary = popopxMeshtasticRadioSummary,
      popopxHardwareMode = popopxHardwareActive,
      popopxHardwareBytes = if (popopxHardwareActive) popopxMeshtasticBytes else 0,
      popopxHardwareByteLimit = popopxHardwareChat.byteLimit,
      popopxHardwareSendAllowed = if (popopxHardwareActive) popopxHardwareSendAllowed else true,
      popopxHardwareStatus = popopxHardwareStatus,
    )
  }

  @Composable
  fun SendContactRequestView(
    disableSendButton: Boolean,
    icon: ImageResource,
    sendRequest: () -> Unit
  ) {
    Row(
      Modifier.padding(horizontal = DEFAULT_PADDING_HALF),
      verticalAlignment = Alignment.CenterVertically
    ) {
      Box(
        Modifier.weight(1f)
      ) {
        SendMsgView_(
          disableSendButton = disableSendButton,
          placeholder = generalGetString(MR.strings.compose_view_add_message),
          sendToConnect = sendRequest
        )
      }
      if (composeState.value.whitespaceOnly) {
        SimpleButtonIconEnded(
          text = stringResource(MR.strings.compose_view_connect),
          icon = painterResource(icon),
          style = MaterialTheme.typography.body2,
          color = if (composeState.value.inProgress) MaterialTheme.colors.secondary else MaterialTheme.colors.primary,
          disabled = composeState.value.inProgress,
          mirrorIcon = true,
          click = { withApi { sendRequest() } }
        )
      }
    }
  }

  @Composable
  fun ConnectButtonView(
    text: String,
    icon: ImageResource,
    connect: () -> Unit
  ) {
    var modifier = Modifier.height(57.dp).fillMaxWidth()
    modifier = if (composeState.value.inProgress) modifier else modifier.clickable(onClick = { connect() })
    Box(
      modifier,
      contentAlignment = Alignment.Center
    ) {
      Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        Icon(
          painterResource(icon),
          contentDescription = null,
          tint = if (composeState.value.inProgress) MaterialTheme.colors.secondary else MaterialTheme.colors.primary
        )
        Text(
          text,
          style = MaterialTheme.typography.body2,
          color = if (composeState.value.inProgress) MaterialTheme.colors.secondary else MaterialTheme.colors.primary
        )
      }
      if (composeState.value.progressByTimeout && chat.chatInfo.groupInfo_?.useRelays != true) {
        Box(
          Modifier.fillMaxWidth().padding(end = DEFAULT_PADDING_HALF),
          contentAlignment = Alignment.CenterEnd
        ) {
          ComposeProgressIndicator()
        }
      }
    }
  }

  @Composable
  fun ContextSendMessageToConnect(s: String) {
    Row(
      Modifier
        .height(60.dp)
        .fillMaxWidth()
        .padding(horizontal = DEFAULT_PADDING),
      verticalAlignment = Alignment.CenterVertically
    ) {
      Icon(
        painterResource(MR.images.ic_chat),
        contentDescription = null,
        modifier = Modifier
          .padding(end = 8.dp)
          .height(20.dp)
          .width(20.dp),
        tint = MaterialTheme.colors.secondary
      )
      Text(s)
    }
  }

  // In case a user sent something, state is in progress, the user rotates a screen to different orientation.
  // Without clearing the state the user will be unable to send anything until re-enters ChatView
  LaunchedEffect(Unit) {
    if (composeState.value.inProgress) {
      clearState()
    }
  }

  LaunchedEffect(chatModel.sharedContent.value) {
    // Important. If it's null, don't do anything, chat is not closed yet but will be after a moment
    if (chatModel.chatId.value == null) return@LaunchedEffect

    when (val shared = chatModel.sharedContent.value) {
      is SharedContent.Text -> onMessageChange(ComposeMessage(shared.text))
      is SharedContent.Media -> composeState.popopxOpenMediaPreview(shared.uris, shared.text)
      is SharedContent.File -> composeState.processPickedFile(shared.uri, shared.text)
      is SharedContent.Forward -> composeState.value = composeState.value.copy(
        contextItem = ComposeContextItem.ForwardingItems(shared.chatItems, shared.fromChatInfo),
        preview = if (composeState.value.preview is ComposePreview.CLinkPreview) composeState.value.preview else ComposePreview.NoPreview
      )
      is SharedContent.ChatLink -> {
        val cInfo = chat.chatInfo
        val sendAsGroup = cInfo.sendAsGroup
        withBGApi {
          val mc = chatModel.controller.apiShareChatMsgContent(
            chat.remoteHostId, ChatType.Group, shared.groupInfo.groupId,
            cInfo.chatType, cInfo.apiId,
            cInfo.groupChatScope(), sendAsGroup
          )
          if (mc is MsgContent.MCChat) {
            composeState.value = composeState.value.copy(
              preview = ComposePreview.ChatLinkPreview(mc.chatLink, mc.ownerSig)
            )
          }
        }
      }
      is SharedContent.MyAddress -> {
        val cInfo = chat.chatInfo
        val sendAsGroup = cInfo.sendAsGroup
        withBGApi {
          val mc = chatModel.controller.apiShareMyAddress(
            chat.remoteHostId,
            cInfo.chatType, cInfo.apiId,
            cInfo.groupChatScope(), sendAsGroup
          )
          if (mc is MsgContent.MCChat) {
            composeState.value = composeState.value.copy(
              preview = ComposePreview.ChatLinkPreview(mc.chatLink, mc.ownerSig)
            )
          }
        }
      }
      null -> {}
    }
    chatModel.sharedContent.value = null
  }

  LaunchedEffect(composeState.value.inProgress) {
    val newProgressByTimeout = if (composeState.value.inProgress) {
      delay(1000)
      composeState.value.inProgress
    } else {
      false
    }
    composeState.value = composeState.value.copy(progressByTimeout = newProgressByTimeout)
  }

  val relayListExpanded = remember { mutableStateOf(false) }

  popopxPendingMediaPreview.value?.let { (pendingItems, pendingText) ->
    PopopxMediaPreviewDialog(
      initialItems = pendingItems,
      channelPublish = (chat.chatInfo as? ChatInfo.Group)?.groupInfo?.groupProfile?.isChannel == true,
      onCancel = { popopxPendingMediaPreview.value = null },
      onSend = { chosen ->
        popopxPendingMediaPreview.value = null
        val previousPreview = composeState.value.preview
        if (previousPreview is ComposePreview.MediaPreview && !composeState.value.inProgress) {
          popopxDeleteMediaEditTemps(previousPreview.content.map { it.uri })
        }
        chosen.forEach { item ->
          if (item.isEdited || item.fullImage) PopopxOutgoingMediaCache.discard(item.originalUri)
        }
        PopopxOutgoingMediaCache.retainOnly(
          chosen.filterNot { it.isEdited || it.fullImage }.map { it.originalUri }
        )
        composeState.value = composeState.value.copy(
          message = if (pendingText != null) ComposeMessage(pendingText) else composeState.value.message,
          preview = ComposePreview.MediaPreview(
            chosen.map { it.currentPreview },
            chosen.map { it.currentUploadContent() },
          ),
        )
        val cs = composeState.value
        val smpTTL = popopxBurnSeconds.value.takeIf { !cs.editing && !cs.forwarding }
        if (!popopxSecureComposerSend(cs, smpTTL)) {
          sendMessage(smpTTL)
          popopxBurnSeconds.value = null
          resetLinkPreview()
        }
      },
    )
  }

  Column {
    val currentUser = chatModel.currentUser.value
    if (!popopxMeshState.meshBound && chat.chatInfo.nextConnectPrepared && !composeState.value.inProgress && currentUser != null) {
      ComposeContextProfilePickerView(
        rhId = rhId,
        chat = chat,
        currentUser = currentUser
      )
    }

    val gInfo = (chat.chatInfo as? ChatInfo.Group)?.groupInfo
    if (gInfo != null && gInfo.useRelays
      && gInfo.membership.memberStatus !in listOf(GroupMemberStatus.MemRejected, GroupMemberStatus.MemLeft, GroupMemberStatus.MemRemoved, GroupMemberStatus.MemGroupDeleted)
    ) {
      if (gInfo.membership.memberRole == GroupMemberRole.Owner) {
        ownerRelayState?.let { s ->
          if (s.relays.isEmpty() || s.activeCount < s.relays.size) {
            OwnerChannelRelayBar(chatModel, s.relays, s.activeCount, s.failedCount, s.removedCount, relayListExpanded)
          }
        }
      } else {
        subscriberRelayState?.let { s ->
          val showProgress = !gInfo.nextConnectPrepared || composeState.value.inProgress
          val resolvedCount = s.connectedCount + s.removedCount + s.failedCount
          if (s.total == 0 || s.removedCount + s.failedCount > 0 || resolvedCount < s.total) {
            SubscriberChannelRelayBar(s.hostnames, s.relayMembers, s.connectedCount, s.removedCount, s.failedCount, s.total, showProgress, relayListExpanded)
          }
        }
      }
    }

    if (
      chat.chatInfo is ChatInfo.Group
      && chatsCtx.secondaryContextFilter is SecondaryContextFilter.GroupChatScopeContext
      && chatsCtx.secondaryContextFilter.groupScopeInfo is GroupChatScopeInfo.MemberSupport
      && chatsCtx.secondaryContextFilter.groupScopeInfo.groupMember_ != null
      && chatsCtx.secondaryContextFilter.groupScopeInfo.groupMember_.memberPending
      && composeState.value.contextItem == ComposeContextItem.NoContextItem
      && composeState.value.preview == ComposePreview.NoPreview
    ) {
      ComposeContextPendingMemberActionsView(
        rhId = rhId,
        groupInfo = chat.chatInfo.groupInfo,
        member = chatsCtx.secondaryContextFilter.groupScopeInfo.groupMember_
      )
    }

    val ctx = composeState.value.contextItem
    if (ctx is ComposeContextItem.ReportedItem) {
      ReportReasonView(ctx.reason)
    }

    val popopxLinkProhibited = chatsCtx.secondaryContextFilter == null && hasPopopxLink.value && !chat.groupFeatureEnabled(GroupFeature.PopopxLinks)
    val fileProhibited = chatsCtx.secondaryContextFilter == null && composeState.value.attachmentPreview && !chat.groupFeatureEnabled(GroupFeature.Files)
    val voiceProhibited = composeState.value.preview is ComposePreview.VoicePreview && !chat.chatInfo.featureEnabled(ChatFeature.Voice)
    val disableSendButton = popopxLinkProhibited || fileProhibited || voiceProhibited
    // The expired-membership lock replaces the whole composer surface — previews, context, input
    // field, attachment/voice keys and the send button alike. The message list above stays readable;
    // the bottom layer's send guard (apiSendMessages) is the backstop for every non-UI path. The
    // lock's words follow the phase (trial expired vs subscription expired).
    val membershipPhase = rememberPopopxMembershipPhase()
    val membershipSendLocked = popopxComposeSendLocked(chat.chatInfo.chatType, membershipPhase)
    if (membershipSendLocked) {
      ComposerSurface {
        PopopxMembershipExpiredComposeLock(membershipPhase, onActivate = { showPopopxBadgePaywall(notice = true) })
      }
    } else {
    if (composeState.value.preview !is ComposePreview.VoicePreview || composeState.value.editing) {
      if (popopxLinkProhibited) {
        MsgNotAllowedView(generalGetString(MR.strings.popopx_links_not_allowed), icon = painterResource(MR.images.ic_link))
      } else if (fileProhibited) {
        MsgNotAllowedView(generalGetString(MR.strings.files_and_media_not_allowed), icon = painterResource(MR.images.ic_draft))
      } else if (voiceProhibited) {
        MsgNotAllowedView(generalGetString(MR.strings.voice_messages_not_allowed), icon = painterResource(MR.images.ic_mic))
      }
      contextItemView()
      when {
        composeState.value.editing && composeState.value.preview is ComposePreview.VoicePreview -> {}
        composeState.value.editing && composeState.value.preview is ComposePreview.FilePreview -> {}
        else -> previewView()
      }
    } else {
      Box {
        Box(Modifier.align(Alignment.TopStart).padding(bottom = 69.dp)) {
          contextItemView()
        }
        Box(Modifier.align(Alignment.BottomStart)) {
          previewView()
        }
      }
    }

    ComposerSurface {
      if (chat.chatInfo is ChatInfo.Group && chat.chatInfo.groupInfo.nextConnectPrepared) {
        if (chat.chatInfo.groupInfo.businessChat == null) {
          val isChannel = chat.chatInfo.groupInfo.useRelays
          ConnectButtonView(
            text = stringResource(if (isChannel) MR.strings.compose_view_join_channel else MR.strings.compose_view_join_group),
            icon = if (isChannel) MR.images.ic_bigtop_updates else MR.images.ic_group_filled,
            connect = { withApi { connectPreparedGroup() } }
          )
        } else {
          SendContactRequestView(
            disableSendButton = disableSendButton,
            icon = MR.images.ic_work_filled,
            sendRequest = { withApi { connectPreparedGroup() } }
          )
        }
      } else if (nextSendGrpInv.value) {
        Column {
          ContextSendMessageToConnect(generalGetString(MR.strings.compose_send_direct_message_to_connect))
          Divider()
          Row(Modifier.padding(end = 8.dp), verticalAlignment = Alignment.Bottom) {
            ComposeActionButtons()
            SendMsgView_(
              disableSendButton = disableSendButton,
              sendToConnect = { withApi { sendMemberContactInvitation() } }
            )
          }
        }
      } else if (
        !popopxMeshState.meshBound
        && !popopxShortTextActive
        && chat.chatInfo is ChatInfo.Direct
        && chat.chatInfo.contact.nextConnectPrepared
        && chat.chatInfo.contact.preparedContact != null
      ) {
        when (chat.chatInfo.contact.preparedContact.uiConnLinkType) {
          ConnectionMode.Inv ->
            ConnectButtonView(
              text = stringResource(MR.strings.compose_view_connect),
              icon = MR.images.ic_person_add_filled,
              connect = { withApi { sendConnectPreparedContact() } }
            )
          ConnectionMode.Con ->
            if (chat.chatInfo.contact.isBot) {
              ConnectButtonView(
                text = stringResource(MR.strings.compose_view_connect),
                icon = MR.images.ic_bolt_filled,
                connect = { withApi { sendConnectPreparedContact() } }
              )
            } else {
              SendContactRequestView(
                disableSendButton = disableSendButton,
                icon = MR.images.ic_person_add_filled,
                sendRequest = { showSendConnectPreparedContactAlert() }
              )
            }
        }
      } else if (
        !popopxMeshState.meshBound
        && !popopxShortTextActive
        && chat.chatInfo is ChatInfo.Direct
        && chat.chatInfo.contact.nextAcceptContactRequest
        && chat.chatInfo.contact.contactRequestId != null
      ) {
        ComposeContextContactRequestActionsView(
          rhId = rhId,
          contactRequestId = chat.chatInfo.contact.contactRequestId
        )
      } else if (
        !popopxMeshState.meshBound
        && !popopxShortTextActive
        && chat.chatInfo is ChatInfo.Direct
        && chat.chatInfo.contact.nextAcceptContactRequest
        && chat.chatInfo.contact.groupDirectInv != null
      ) {
        ComposeContextMemberContactActionsView(
          rhId = rhId,
          contact = chat.chatInfo.contact,
          groupDirectInv = chat.chatInfo.contact.groupDirectInv
        )
      } else {
        // The composer and the whisper bar sit below the message list, outside its tap detector; on
        // a phone with the keyboard up they cover most of the screen, so taps on their blank parts
        // must close the keyboard too. Every control here consumes its own tap, so this detector
        // only sees the blanks.
        val dismissIme = rememberPopopxChatImeDismiss()
        var composerFocusSignal by remember { mutableStateOf(0) }
        Column(Modifier.fillMaxWidth().popopxChatImeDismissOnTap(dismissIme, enabled = appPlatform.isAndroid)) {
          // The payment bot's chat counts money, it does not converse: the assistant bar (and with it
          // the @-summon and the per-chat auto-reply controls) is not shown there. Same identity rule
          // as the order lane — the chat was created from the sealed bot address.
          val payBotChat = PopopxBotPay.hidesAssistant((chat.chatInfo as? ChatInfo.Direct)?.contact?.contactLink)
          val broadcastPlaceholder = (chat.chatInfo as? ChatInfo.Group)?.groupInfo?.let { gi ->
            if (gi.useRelays && gi.membership.memberRole >= GroupMemberRole.Owner && chat.chatInfo.groupChatScope() == null) generalGetString(MR.strings.compose_view_broadcast)
            else null
          }
          if (appPlatform.isAndroid) {
            // Two rows on the phones: the field owns the full width, the keys below it. The primary
            // key is the stop square while an agent task runs, and the legacy voice/send key otherwise.
            val runningTask = popopxRunningAgentTask
            val stopSlot: (@Composable () -> Unit)? = if (runningTask != null) ({ StopAgentKey(runningTask) { taskId -> popopxStopAckTaskId = taskId } }) else null
            val transportCapsule = if (popopxMeshState.showBleStatus) {
              stringResource(MR.strings.embedded_transport_ble)
            } else null
            SendMsgView_(
              disableSendButton = disableSendButton,
              placeholder = broadcastPlaceholder,
              twoRowLayout = true,
              toolbarActions = { ComposeToolbarActions() },
              primaryOverride = stopSlot,
              transportCapsule = transportCapsule,
              onMessageFieldFocused = { composerFocusSignal++ }
            )
          } else {
            Row(Modifier.padding(end = 8.dp), verticalAlignment = Alignment.Bottom) {
              ComposeActionButtons()
              SendMsgView_(
                disableSendButton = disableSendButton,
                placeholder = broadcastPlaceholder,
                onMessageFieldFocused = { composerFocusSignal++ }
              )
            }
          }
          if (!payBotChat) {
            Divider()
            // The Private Whisper Bar sits beneath the input, matching the iOS input stack. It is given
            // a local state key, the draft as a value and a reader for recent text — no chat, no
            // recipient, nothing it could send with. On a platform that installed no copilot glue it
            // renders nothing, so this line is inert everywhere but Android.
            PopopxEcoWhisperBar(
              sessionKey = if (rhId == null) chat.id else "$rhId:${chat.id}",
              draftText = composeState.value.message.text,
              history = { chatsCtx.chatItems.value.takeLast(PopopxEcoAssistantState.CONTEXT_WINDOW).map { it.text } },
              autoReplyContactId = (chat.chatInfo as? ChatInfo.Direct)?.contact?.contactId,
              composerFocusSignal = composerFocusSignal,
            )
          }
        }
      }
    }
    }
  }
}

@Composable
private fun ComposerSurface(content: @Composable () -> Unit) {
  if (!appPlatform.isAndroid) {
    Surface(color = MaterialTheme.colors.background, contentColor = MaterialTheme.colors.onBackground) {
      Divider()
      content()
    }
    return
  }
  val backdrop = LocalLiquidGlassBackdrop.current
  LiquidGlassInput(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 8.dp, vertical = 4.dp),
    material = LiquidGlassMaterial.Frosted,
    cornerRadius = 28.dp,
    backdrop = if (liquidGlassRealtimeSupported()) backdrop else null,
    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
  ) {
    Column(Modifier.fillMaxWidth()) {
      content()
    }
  }
}

private fun showLinkPreviewsConfirmAlert(socksEnabled: Boolean, onChoice: (Boolean?) -> Unit) {
  AlertManager.shared.showAlertDialogButtonsColumn(
    title = generalGetString(MR.strings.link_previews_alert_title),
    text = AnnotatedString(
      if (socksEnabled)
        generalGetString(MR.strings.link_previews_alert_desc) + "\n\n" + generalGetString(MR.strings.link_previews_alert_desc_socks)
      else
        generalGetString(MR.strings.link_previews_alert_desc)
    ),
    onDismissRequest = { onChoice(null) },
    buttons = {
      Column {
        SectionItemView({
          AlertManager.shared.hideAlert()
          onChoice(false)
        }) {
          Text(stringResource(MR.strings.link_previews_alert_disable), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.primary)
        }
        SectionItemView({
          AlertManager.shared.hideAlert()
          onChoice(true)
        }) {
          Text(stringResource(MR.strings.link_previews_alert_enable), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = if (socksEnabled) MaterialTheme.colors.primary else Color.Red)
        }
//        SectionItemView({
//          AlertManager.shared.hideAlert()
//          onChoice(null)
//        }) {
//          Text(stringResource(MR.strings.cancel_verb), Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = MaterialTheme.colors.onBackground)
//        }
      }
    }
  )
}

@Composable
private fun OwnerChannelRelayBar(
  chatModel: ChatModel,
  relays: List<GroupRelay>,
  activeCount: Int,
  failedCount: Int,
  removedCount: Int,
  relayListExpanded: MutableState<Boolean>
) {
  val total = relays.size
  val allBroken = activeCount == 0 && (failedCount + removedCount) == total
  val members = chatModel.groupMembers.value.associateBy { it.groupMemberId }
  val sorted = relays.map { relay -> relay to members[relay.groupMemberId] }.sortedBy { relayDisplayName(it.first) }
  Column(Modifier.background(MaterialTheme.colors.surface)) {
    RelayBarHeader(relayListExpanded) {
      if (!allBroken && activeCount + failedCount + removedCount < total) {
        RelayProgressIndicator(active = activeCount, total = total)
      }
      if (total == 0) {
        Text(generalGetString(MR.strings.relay_bar_no_relays), color = MaterialTheme.colors.secondary)
        Icon(
          painterResource(MR.images.ic_warning),
          contentDescription = null,
          tint = WarningOrange,
          modifier = Modifier.size(18.dp)
        )
      } else if (allBroken) {
        val statusText = if (removedCount == total) {
          generalGetString(MR.strings.relay_bar_all_relays_removed)
        } else if (failedCount == total) {
          generalGetString(MR.strings.relay_bar_all_relays_failed)
        } else {
          generalGetString(MR.strings.relay_bar_no_active_relays)
        }
        Text(statusText, color = MaterialTheme.colors.secondary)
        Icon(
          painterResource(MR.images.ic_warning),
          contentDescription = null,
          tint = WarningOrange,
          modifier = Modifier.size(18.dp)
        )
      } else if (activeCount + failedCount + removedCount >= total) {
        val statusText = if (failedCount > 0 && removedCount > 0) {
          String.format(generalGetString(MR.strings.relay_bar_relays_not_active), failedCount + removedCount)
        } else if (failedCount > 0) {
          String.format(generalGetString(MR.strings.relay_bar_relays_failed), failedCount)
        } else {
          String.format(generalGetString(MR.strings.relay_bar_relays_removed), removedCount)
        }
        Text(statusText, color = MaterialTheme.colors.secondary)
      } else {
        val statusText = if (failedCount > 0 && removedCount > 0) {
          String.format(generalGetString(MR.strings.relay_bar_active_with_errors), activeCount, total, failedCount + removedCount)
        } else if (failedCount > 0) {
          String.format(generalGetString(MR.strings.relay_bar_active_with_failures), activeCount, total, failedCount)
        } else if (removedCount > 0) {
          String.format(generalGetString(MR.strings.relay_bar_active_with_removed), activeCount, total, removedCount)
        } else {
          String.format(generalGetString(MR.strings.relay_bar_active), activeCount, total)
        }
        Text(statusText, color = MaterialTheme.colors.secondary)
      }
    }
    if (relayListExpanded.value) {
      if (allBroken) {
        Text(
          generalGetString(MR.strings.relay_bar_owner_no_delivery),
          modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = DEFAULT_PADDING, bottom = 4.dp),
          color = MaterialTheme.colors.secondary,
          fontSize = 12.sp
        )
      }
      sorted.forEach { (relay, m) ->
        val failedErr = m?.activeConn?.connFailedErr
        RelayBarDetailRow(
          onClick = if (failedErr != null) {
            {
              AlertManager.shared.showAlertMsg(
                title = generalGetString(MR.strings.relay_connection_failed),
                text = popopxSanitizeUserFacingText(failedErr)
              )
            }
          } else null
        ) {
          Text(
            relayDisplayName(relay),
            color = MaterialTheme.colors.secondary,
            fontSize = 12.sp
          )
          Spacer(Modifier.weight(1f))
          RelayStatusIndicator(relay.relayStatus, connFailed = failedErr != null, memberStatus = m?.memberStatus)
        }
      }
    }
  }
}

@Composable
private fun SubscriberChannelRelayBar(
  hostnames: List<String>,
  relayMembers: List<GroupMember>,
  connectedCount: Int,
  removedCount: Int,
  failedCount: Int,
  total: Int,
  showProgress: Boolean,
  relayListExpanded: MutableState<Boolean>
) {
  val errorCount = removedCount + failedCount
  val allBroken = connectedCount == 0 && errorCount == total
  Column(Modifier.background(MaterialTheme.colors.surface)) {
    RelayBarHeader(relayListExpanded) {
      if (total == 0) {
        Text(generalGetString(MR.strings.relay_bar_no_relays), color = MaterialTheme.colors.secondary)
        Icon(
          painterResource(MR.images.ic_warning),
          contentDescription = null,
          tint = WarningOrange,
          modifier = Modifier.size(18.dp)
        )
      } else if (allBroken) {
        val statusText = if (removedCount == total) {
          generalGetString(MR.strings.relay_bar_all_relays_removed)
        } else if (failedCount == total) {
          generalGetString(MR.strings.relay_bar_all_relays_failed)
        } else {
          generalGetString(MR.strings.relay_bar_no_active_relays)
        }
        Text(statusText, color = MaterialTheme.colors.secondary)
        Icon(
          painterResource(MR.images.ic_warning),
          contentDescription = null,
          tint = WarningOrange,
          modifier = Modifier.size(18.dp)
        )
      } else if (connectedCount + removedCount + failedCount >= total && errorCount > 0) {
        val statusText = if (failedCount > 0 && removedCount > 0) {
          String.format(generalGetString(MR.strings.relay_bar_relays_not_active), failedCount + removedCount)
        } else if (failedCount > 0) {
          String.format(generalGetString(MR.strings.relay_bar_relays_failed), failedCount)
        } else {
          String.format(generalGetString(MR.strings.relay_bar_relays_removed), removedCount)
        }
        Text(statusText, color = MaterialTheme.colors.secondary)
      } else {
        if (showProgress && connectedCount + errorCount < total) {
          RelayProgressIndicator(active = connectedCount, total = total)
        }
        val statusText = if (failedCount > 0 && removedCount > 0) {
          String.format(generalGetString(MR.strings.relay_bar_connected_with_errors), connectedCount, total, errorCount)
        } else if (failedCount > 0) {
          String.format(generalGetString(MR.strings.relay_bar_connected_with_failures), connectedCount, total, failedCount)
        } else if (removedCount > 0) {
          String.format(generalGetString(MR.strings.relay_bar_connected_with_removed), connectedCount, total, removedCount)
        } else {
          String.format(generalGetString(MR.strings.relay_bar_connected), connectedCount, total)
        }
        Text(statusText, color = MaterialTheme.colors.secondary)
      }
    }
    if (relayListExpanded.value) {
      if (allBroken) {
        Text(
          generalGetString(MR.strings.relay_bar_subscriber_waiting),
          modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = DEFAULT_PADDING, bottom = 4.dp),
          color = MaterialTheme.colors.secondary,
          fontSize = 12.sp
        )
      }
      if (relayMembers.isEmpty()) {
        hostnames.forEach { relay ->
          RelayBarDetailRow {
            Text(
              String.format(generalGetString(MR.strings.via_relay_hostname), popopxDisplayServerHost(hostFromRelayLink(relay))),
              color = MaterialTheme.colors.secondary,
              fontSize = 12.sp
            )
            Spacer(Modifier.weight(1f))
          }
        }
      } else {
        relayMembers.forEach { m ->
          val host = m.relayLink?.let { hostFromRelayLink(it) }
          val failedErr = m.activeConn?.connFailedErr
          RelayBarDetailRow(
            onClick = if (failedErr != null) {
              {
                AlertManager.shared.showAlertMsg(
                  title = generalGetString(MR.strings.relay_connection_failed),
                  text = popopxSanitizeUserFacingText(failedErr)
                )
              }
            } else null
          ) {
            Text(
              String.format(
                generalGetString(MR.strings.via_relay_hostname),
                host?.let { popopxDisplayServerHost(it) } ?: popopxSanitizeUserFacingText(m.chatViewName)
              ),
              color = MaterialTheme.colors.secondary,
              fontSize = 12.sp
            )
            Spacer(Modifier.weight(1f))
            val (statusText, statusColor) = relayConnStatus(m)
            androidx.compose.foundation.Canvas(Modifier.size(8.dp)) {
              drawCircle(color = statusColor)
            }
            Spacer(Modifier.width(4.dp))
            Text(statusText, color = MaterialTheme.colors.secondary, fontSize = 12.sp)
            if (failedErr != null) {
              Spacer(Modifier.width(4.dp))
              Icon(
                painterResource(MR.images.ic_error),
                contentDescription = null,
                tint = MaterialTheme.colors.primary,
                modifier = Modifier.size(14.dp)
              )
            }
          }
        }
      }
    }
  }
}

@Composable
private fun RelayBarHeader(
  expanded: MutableState<Boolean>,
  content: @Composable RowScope.() -> Unit
) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .clickable { expanded.value = !expanded.value }
      .padding(start = 12.dp, end = DEFAULT_PADDING_HALF, top = 8.dp, bottom = if (expanded.value) 4.dp else 8.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    content()
    Spacer(Modifier.weight(1f))
    Icon(
      painterResource(if (expanded.value) MR.images.ic_chevron_down else MR.images.ic_chevron_up),
      contentDescription = null,
      tint = MaterialTheme.colors.secondary,
      modifier = Modifier.size(20.dp)
    )
  }
}

@Composable
private fun RelayBarDetailRow(
  onClick: (() -> Unit)? = null,
  content: @Composable RowScope.() -> Unit
) {
  val modifier = Modifier
    .fillMaxWidth()
    .padding(horizontal = 12.dp, vertical = 2.dp)
  Row(
    modifier = if (onClick != null) modifier.clickable(onClick = onClick) else modifier,
    verticalAlignment = Alignment.CenterVertically
  ) {
    content()
  }
}

private fun ownerRelayState(chat: Chat, chatModel: ChatModel): OwnerRelayState? {
  val gInfo = (chat.chatInfo as? ChatInfo.Group)?.groupInfo ?: return null
  if (!gInfo.useRelays || gInfo.membership.memberRole != GroupMemberRole.Owner ||
    gInfo.membership.memberStatus in listOf(GroupMemberStatus.MemLeft, GroupMemberStatus.MemRemoved, GroupMemberStatus.MemGroupDeleted)
  ) return null
  if (ChannelRelaysModel.groupId.value != gInfo.groupId) return null
  val relays = ChannelRelaysModel.groupRelays.toList()
  if (relays.isEmpty()) return OwnerRelayState(emptyList(), 0, 0, 0, true)
  val relayMembers = relays.map { relay ->
    relay to chatModel.groupMembers.value.firstOrNull { it.groupMemberId == relay.groupMemberId }
  }
  val removedCount = relayMembers.count { (_, m) -> relayMemberRemoved(m?.memberStatus) }
  val activeCount = relayMembers.count { (relay, m) -> !relayMemberRemoved(m?.memberStatus) && relay.relayStatus == RelayStatus.Active && m?.activeConn?.connFailedErr == null }
  val failedCount = relayMembers.count { (_, m) -> !relayMemberRemoved(m?.memberStatus) && m?.activeConn?.connFailedErr != null }
  val noActiveRelays = activeCount == 0 && (failedCount + removedCount) == relays.size
  return OwnerRelayState(relays, activeCount, failedCount, removedCount, noActiveRelays)
}

private data class OwnerRelayState(
  val relays: List<GroupRelay>,
  val activeCount: Int,
  val failedCount: Int,
  val removedCount: Int,
  val noActiveRelays: Boolean
)

private fun subscriberRelayState(chat: Chat, chatModel: ChatModel): SubscriberRelayState? {
  val gInfo = (chat.chatInfo as? ChatInfo.Group)?.groupInfo ?: return null
  if (!gInfo.useRelays || gInfo.membership.memberRole == GroupMemberRole.Owner ||
    gInfo.membership.memberStatus in listOf(GroupMemberStatus.MemRejected, GroupMemberStatus.MemLeft, GroupMemberStatus.MemRemoved, GroupMemberStatus.MemGroupDeleted)
  ) return null
  val hostnames = (chatModel.channelRelayHostnames[gInfo.groupId] ?: emptyList()).sorted()
  val relayMembers = chatModel.groupMembers.value
    .filter { it.memberRole == GroupMemberRole.Relay && it.memberStatus !in listOf(GroupMemberStatus.MemRemoved, GroupMemberStatus.MemGroupDeleted) }
    .sortedBy { hostFromRelayLink(it.relayLink ?: "") }
  val removedCount = relayMembers.count { relayMemberRemoved(it.memberStatus) }
  val connectedCount = relayMembers.count { !relayMemberRemoved(it.memberStatus) && it.activeConn?.connStatus == ConnStatus.Ready && it.activeConn?.connFailedErr == null }
  val failedCount = relayMembers.count { !relayMemberRemoved(it.memberStatus) && it.activeConn?.connFailedErr != null }
  val total = if (relayMembers.isNotEmpty()) relayMembers.size else hostnames.size
  if (total == 0 && !chatModel.membersLoaded.value) return null
  val noActiveRelays = connectedCount == 0 && (removedCount + failedCount) == total
  return SubscriberRelayState(hostnames, relayMembers, connectedCount, removedCount, failedCount, total, noActiveRelays)
}

private data class SubscriberRelayState(
  val hostnames: List<String>,
  val relayMembers: List<GroupMember>,
  val connectedCount: Int,
  val removedCount: Int,
  val failedCount: Int,
  val total: Int,
  val noActiveRelays: Boolean
)

private fun relayMemberRemoved(status: GroupMemberStatus?): Boolean =
  status in listOf(GroupMemberStatus.MemLeft, GroupMemberStatus.MemRemoved, GroupMemberStatus.MemGroupDeleted)

