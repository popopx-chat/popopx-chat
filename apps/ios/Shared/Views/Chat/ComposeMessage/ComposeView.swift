// Spec: spec/client/compose.md

import SwiftUI
import POPOPXChat
import PopopxMeshKit
import SwiftyGif
import PhotosUI

let MAX_NUMBER_OF_MENTIONS = 3

// Spec: spec/client/compose.md#ComposePreview
enum ComposePreview {
    case noPreview
    case linkPreview(linkPreview: LinkPreview?)
    case chatLinkPreview(chatLink: MsgChatLink, ownerSig: LinkOwnerSig?)
    case mediaPreviews(mediaPreviews: [(String, UploadContent?)])
    case voicePreview(recordingFileName: String, duration: Int)
    case filePreview(fileName: String, file: URL)
}

// MARK: - Top-secret draft routing

/// When the top-secret tier is armed, which landing point the draft takes. The table is read twice - by the "+" panel
/// cell that arms the tier and by the send key - so the refusal a user sees before arming and the one enforced at send
/// time cannot disagree.
///
/// The tier carries exactly two shapes: plain text (sealed by `PopopxSecurePayload`, biometrics to open) and photos
/// (the ordinary encrypted media pipeline with the secure duration as the burn timer; opening a photo does **not** ask
/// for biometrics, and `PopopxSecureCopy.imageNote` says so). Everything else is refused by kind, not by accident.
enum PopopxSecureRoute: Equatable {
    /// Plain text; a link preview is part of the text body, so this is still one sealed line.
    case secureText
    /// One or more photos: compression → metadata-free re-encode → encrypted attachment, burn timer = the tier's duration.
    case secureImage
    /// A draft this tier cannot carry, with the sentence the alert shows.
    case refused(PopopxSecureRouteRefusal)

    /// The draft facts the table reads. A snapshot rather than `ComposeState`: the table stays pure and testable
    /// without a view, and the five flags are exactly the ones the old shared `attachmentDisabled` guard folded in.
    struct Flags: Equatable {
        var isEditing = false
        var isForwarding = false
        var isLive = false
        var isSending = false
        var isReporting = false

        var isRewriting: Bool { isEditing || isForwarding || isLive || isSending || isReporting }

        /// The send-time re-read of the table runs **after** `popopxComposerSend` has already claimed
        /// `isSending` for this very send (the synchronous claim that stops a second tap). That claim is
        /// not a competing draft: dropping exactly the one bit it set keeps the send from refusing
        /// itself, while the other four states stay refused, and a genuinely concurrent tap never gets
        /// this far - it is stopped by the claim's own `guard`. Pass `true` only where the claim is the
        /// caller's own.
        func ignoringOwnSendClaim(_ own: Bool) -> Flags {
            guard own else { return self }
            var flags = self
            flags.isSending = false
            return flags
        }
    }

    static func route(preview: ComposePreview, secureTTL: Int?, flags: Flags) -> PopopxSecureRoute {
        guard secureTTL != nil else { return .refused(.notArmed) }
        if flags.isRewriting { return .refused(.draftInProgress) }
        switch preview {
        case .noPreview, .linkPreview:
            return .secureText
        case .chatLinkPreview:
            // A connection link goes out as its own `.chat` message; sealing it as text would break the invite.
            return .refused(.notPlainText)
        case let .mediaPreviews(media):
            if media.isEmpty { return .secureText }
            return media.allSatisfy({ isImage($0.1) }) ? .secureImage : .refused(.notPlainText)
        case .voicePreview, .filePreview:
            return .refused(.notPlainText)
        }
    }

    /// The three `UploadContent` cases that `mediaContent` turns into an `.image` message; anything else - or a
    /// preview still being prepared (`nil`) - cannot be promised a photo story.
    static func isImage(_ content: UploadContent?) -> Bool {
        switch content {
        case .simpleImage, .imageFile, .animatedImage: return true
        default: return false
        }
    }

    /// The one SMP TTL an armed-photo send carries. The two tiers are independent values and a photo draft can
    /// carry both at once (burn after reading and top secret are a legitimate combination): `smpTTL` is the
    /// message-level burn duration the user picked, and `secureTTL` is the top-secret dwell, which for photos is
    /// what makes the image disappear at all - `PopopxSecureCopy.imageNote` promises "disappear after the chosen
    /// time", because a photo is an ordinary encrypted attachment with no sealed payload of its own to expire.
    /// With both armed the shorter one wins: the photo must never outlive either promise (deleting earlier is a
    /// stronger privacy guarantee, deleting later is the bug this rule replaces - the secure dwell used to
    /// overwrite the chosen burn duration). With only the secure tier armed the dwell alone is the burn timer.
    static func imageTTLSeconds(smpTTL: Int?, secureTTL: Int) -> Int {
        smpTTL.map { min($0, secureTTL) } ?? secureTTL
    }
}

/// Why the top-secret tier refused a draft. Split by the sentence the user needs, not by the code path:
/// a rewriting draft is a "not now", unsupported media is a "not this".
enum PopopxSecureRouteRefusal: Equatable {
    /// The table is total; this keeps "not armed" on the same path instead of a separate nil convention.
    case notArmed
    /// Editing / forwarding / live / sending / reporting: the send would run through a chain this tier cannot describe.
    case draftInProgress
    /// Invite links, voice messages, files and videos: no top-secret story of their own.
    case notPlainText

    var message: String {
        switch self {
        case .notArmed:
            return NSLocalizedString("Turn on the top-secret switch first.", comment: "POPOPX secure refusal")
        case .draftInProgress:
            return NSLocalizedString("This draft cannot be marked secure while it is being edited, forwarded, recorded as a live message or sent.", comment: "POPOPX secure refusal")
        case .notPlainText:
            return NSLocalizedString("Top-secret carries text or photos. Invite links, voice messages, files and videos cannot be marked top-secret.", comment: "POPOPX secure refusal")
        }
    }
}

// Spec: spec/client/compose.md#ComposeContextItem
enum ComposeContextItem: Equatable {
    case noContextItem
    case quotedItem(chatItem: ChatItem)
    case editingItem(chatItem: ChatItem)
    case forwardingItems(chatItems: [ChatItem], fromChatInfo: ChatInfo)
    case reportedItem(chatItem: ChatItem, reason: ReportReason)
}

// Spec: spec/client/compose.md#VoiceMessageRecordingState
enum VoiceMessageRecordingState {
    case noRecording
    case recording
    case finished
}

// Spec: spec/client/compose.md#LiveMessage
struct LiveMessage {
    var chatItem: ChatItem
    var typedMsg: String
    var sentMsg: String?
}

typealias MentionedMembers = [String: CIMention]

// Spec: spec/client/compose.md#ComposeState
struct ComposeState {
    var message: String
    var parsedMessage: [FormattedText]
    var liveMessage: LiveMessage? = nil
    var preview: ComposePreview
    var contextItem: ComposeContextItem
    var voiceMessageRecordingState: VoiceMessageRecordingState
    var inProgress = false
    var progressByTimeout = false
    var useLinkPreviews = true
    var mentions: MentionedMembers = [:]

    init(
        message: String = "",
        parsedMessage: [FormattedText] = [],
        liveMessage: LiveMessage? = nil,
        preview: ComposePreview = .noPreview,
        contextItem: ComposeContextItem = .noContextItem,
        voiceMessageRecordingState: VoiceMessageRecordingState = .noRecording,
        mentions: MentionedMembers = [:]
    ) {
        self.message = message
        self.parsedMessage = parsedMessage
        self.liveMessage = liveMessage
        self.preview = preview
        self.contextItem = contextItem
        self.voiceMessageRecordingState = voiceMessageRecordingState
        self.mentions = mentions
    }

    init(editingItem: ChatItem) {
        let text = if case let .chat(t, chatLink, _) = editingItem.content.msgContent {
            stripTextLink(t, chatLink.connLinkStr)
        } else {
            editingItem.content.text
        }
        self.message = text
        self.parsedMessage = editingItem.formattedText ?? FormattedText.plain(text)
        self.preview = chatItemPreview(chatItem: editingItem)
        self.contextItem = .editingItem(chatItem: editingItem)
        if let emc = editingItem.content.msgContent,
           case .voice = emc {
            self.voiceMessageRecordingState = .finished
        } else {
            self.voiceMessageRecordingState = .noRecording
        }
        self.mentions = editingItem.mentions ?? [:]
    }

    init(forwardingItems: [ChatItem], fromChatInfo: ChatInfo) {
        self.message = ""
        self.parsedMessage = []
        self.preview = .noPreview
        self.contextItem = .forwardingItems(chatItems: forwardingItems, fromChatInfo: fromChatInfo)
        self.voiceMessageRecordingState = .noRecording
    }

    func copy(
        message: String? = nil,
        parsedMessage: [FormattedText]? = nil,
        liveMessage: LiveMessage? = nil,
        preview: ComposePreview? = nil,
        contextItem: ComposeContextItem? = nil,
        voiceMessageRecordingState: VoiceMessageRecordingState? = nil,
        mentions: MentionedMembers? = nil
    ) -> ComposeState {
        ComposeState(
            message: message ?? self.message,
            parsedMessage: parsedMessage ?? self.parsedMessage,
            liveMessage: liveMessage ?? self.liveMessage,
            preview: preview ?? self.preview,
            contextItem: contextItem ?? self.contextItem,
            voiceMessageRecordingState: voiceMessageRecordingState ?? self.voiceMessageRecordingState,
            mentions: mentions ?? self.mentions
        )
    }

    func mentionMemberName(_ name: String) -> String {
        var n = 0
        var tryName = name
        while mentions[tryName] != nil {
            n += 1
            tryName = "\(name)_\(n)"
        }
        return tryName
    }

    var memberMentions: [String: Int64] {
        var result: [String: Int64] = [:]
        for ft in parsedMessage {
            if result.count >= MAX_NUMBER_OF_MENTIONS { break }
            if case let .mention(name) = ft.format, let id = mentions[name]?.memberRef?.groupMemberId { result[name] = id }
        }
        return result
    }

    var editing: Bool {
        switch contextItem {
        case .editingItem: return true
        default: return false
        }
    }

    var quoting: Bool {
        switch contextItem {
        case .quotedItem: return true
        default: return false
        }
    }

    var forwarding: Bool {
        switch contextItem {
        case .forwardingItems: return true
        default: return false
        }
    }

    var reporting: Bool {
        switch contextItem {
        case .reportedItem: return true
        default: return false
        }
    }

    var submittingValidReport: Bool {
        switch contextItem {
        case let .reportedItem(_, reason):
            switch reason {
            case .other: return !message.isEmpty
            default: return true
            }
        default: return false
        }
    }

    var sendEnabled: Bool {
        switch preview {
        case let .mediaPreviews(media): return !media.isEmpty
        case .voicePreview: return voiceMessageRecordingState == .finished
        case .chatLinkPreview: return true
        case .filePreview: return true
        default: return !whitespaceOnly || forwarding || liveMessage != nil || submittingValidReport
        }
    }

    var endLiveDisabled: Bool {
        liveMessage != nil && message.isEmpty && noPreview && !quoting
    }

    var linkPreviewAllowed: Bool {
        switch preview {
        case .chatLinkPreview: return false
        case .mediaPreviews: return false
        case .voicePreview: return false
        case .filePreview: return false
        default: return useLinkPreviews
        }
    }

    var linkPreview: LinkPreview? {
        switch preview {
        case let .linkPreview(linkPreview): return linkPreview
        default: return nil
        }
    }

    var voiceMessageRecordingFileName: String? {
        switch preview {
        case let .voicePreview(recordingFileName: recordingFileName, _): return recordingFileName
        default: return nil
        }
    }

    var noPreview: Bool {
        switch preview {
        case .noPreview: return true
        default: return false
        }
    }

    var voicePreview: Bool {
        switch preview {
        case .voicePreview: return true
        default: return false
        }
    }

    var manyMediaPreviews: Bool {
        switch preview {
        case let .mediaPreviews(mediaPreviews): return mediaPreviews.count > 1
        default: return false
        }
    }

    var attachmentDisabled: Bool {
        if editing || forwarding || liveMessage != nil || inProgress || reporting { return true }
        switch preview {
        case .noPreview: return false
        case .linkPreview: return false
        default: return true
        }
    }

    var attachmentPreview: Bool {
        switch preview {
        case .noPreview: false
        case .linkPreview: false
        case .chatLinkPreview: false
        case let .mediaPreviews(mediaPreviews): !mediaPreviews.isEmpty
        case .voicePreview: false
        case .filePreview: true
        }
    }

    var placeholder: String? {
        switch contextItem {
        case let .reportedItem(_, reason):
            return reason.text
        default:
            return nil
        }
    }

    var empty: Bool {
        whitespaceOnly && noPreview
    }

    var whitespaceOnly: Bool {
        message.allSatisfy { $0.isWhitespace }
    }
}

/// Draft-cache transitions for the composer. Keeping them in one place makes the two rules
/// testable without mounting a `ComposeView`: what gets cached is the committed body, and a
/// successful send clears the cached draft for this chat atomically with clearing the composer.
enum PopopxComposerDraftCache {
    static func save(_ state: ComposeState, chatKey: String?, into model: ChatModel) {
        guard let chatKey else { return }
        model.draft = state
        model.draftChatId = chatKey
    }

    static func clear(chatKey: String?, in model: ChatModel) {
        guard let chatKey, model.draftChatId == chatKey else { return }
        model.draft = nil
        model.draftChatId = nil
    }

    static func draft(chatKey: String?, in model: ChatModel) -> ComposeState? {
        guard let chatKey, model.draftChatId == chatKey else { return nil }
        return model.draft
    }

    static func restore(chatKey: String?, forwarding: Bool, from model: ChatModel) -> ComposeState? {
        guard !forwarding else { return nil }
        return draft(chatKey: chatKey, in: model)
    }
}

// Spec: spec/client/compose.md#chatItemPreview
func chatItemPreview(chatItem: ChatItem) -> ComposePreview {
    switch chatItem.content.msgContent {
    case .text:
        return .noPreview
    case let .link(_, preview: preview):
        return .linkPreview(linkPreview: preview)
    case let .image(_, image):
        return .mediaPreviews(mediaPreviews: [(image, nil)])
    case let .video(_, image, _):
        return .mediaPreviews(mediaPreviews: [(image, nil)])
    case let .voice(_, duration):
        return .voicePreview(recordingFileName: chatItem.file?.fileName ?? "", duration: duration)
    case .file:
        let fileName = chatItem.file?.fileName ?? ""
        return .filePreview(fileName: fileName, file: getAppFilePath(fileName))
    default:
        return .noPreview
    }
}

// Spec: spec/client/compose.md#UploadContent
enum UploadContent: Equatable {
    case simpleImage(image: UIImage)
    case imageFile(image: UIImage, url: URL)
    case animatedImage(image: UIImage)
    case video(image: UIImage, url: URL, duration: Int)

    var uiImage: UIImage {
        switch self {
        case let .simpleImage(image): return image
        case let .imageFile(image, _): return image
        case let .animatedImage(image): return image
        case let .video(image, _, _): return image
        }
    }

    func imagePreview() async -> String? {
        if case let .imageFile(_, url) = self, let preview = resizeImageFileToStrSize(url, maxDataSize: 14000) {
            return preview
        }
        return await resizeImageToStrSize(uiImage, maxDataSize: 14000)
    }

    static func loadImageFileFromURL(url: URL) -> UploadContent? {
        let content = loadFromURL(url: url)
        guard case let .simpleImage(image)? = content else { return content }
        let tempUrl = URL(fileURLWithPath: generateNewFileName(getTempFilesDirectory().path + "/" + "image", url.pathExtension, fullPath: true))
        do {
            try FileManager.default.copyItem(at: url, to: tempUrl)
        } catch let err {
            logger.error("UploadContent copyItem error: \(err.localizedDescription)")
            return content
        }
        _ = ChatModel.shared.filesToDelete.insert(tempUrl)
        return .imageFile(image: image, url: tempUrl)
    }

    static func loadFromURL(url: URL) -> UploadContent? {
        do {
            let data = try Data(contentsOf: url)
            if let image = UIImage(data: data) {
                try image.setGifFromData(data, levelOfIntegrity: 1.0)
                logger.log("UploadContent: added animated image")
                return .animatedImage(image: image)
            } else { return nil }
        } catch {
            do {
                if let image = try UIImage(data: Data(contentsOf: url)) {
                    logger.log("UploadContent: added simple image")
                    return .simpleImage(image: image)
                }
            } catch {}
        }
        return nil
    }

    static func loadVideoFromURL(url: URL) async -> UploadContent? {
        let asset = AVAsset(url: url)
        if let (image, duration) = await asset.generatePreview() {
            return .video(image: image, url: url, duration: duration)
        }
        return nil
    }
}

// A badge only helps below the largest badge's limit, and not in incognito chats, so outside that
// the alert is informational as before.
func showLargeFileAlert(_ fileSize: Int64, incognito: Bool, senderProfile: LocalProfile?) {
    let title = NSLocalizedString("Large file!", comment: "file alert title")
    let message = largeFileMessage(fileSize, incognito: incognito, badgeIssue: expiredBadgeReason(fileSize, senderProfile))
    if !incognito && fileSize <= MAX_FILE_SIZE_XFTP_LEGEND && noShownBadge() {
        showAlert(title, message: message) { [supportPOPOPXAlertAction, okAlertAction] }
    } else {
        showAlert(title, message: message)
    }
}

// Spec: spec/client/compose.md#ComposeView
struct ComposeView: View {
    @EnvironmentObject var chatModel: ChatModel
    @EnvironmentObject var theme: AppTheme
    @ObservedObject var chat: Chat
    @ObservedObject var im: ItemsModel
    @Binding var composeState: ComposeState
    @Binding var showCommandsMenu: Bool
    @Binding var keyboardVisible: Bool
    @Binding var keyboardHiddenDate: Date
    /// The host's blank-area tap raises this counter; the reshaped composer's focus is a `FocusState`
    /// that only this view owns, so an outside view has no other way to resign it.
    @Binding var keyboardDismissToken: Int
    @Binding var selectedRange: NSRange
    @Binding var scrollToItemId: ChatItem.ID?

    @State var linkUrl: String? = nil
    @State var hasPopopxLink: Bool = false
    @State var prevLinkUrl: String? = nil
    @State var pendingLinkUrl: String? = nil
    @State var cancelledLinks: Set<String> = []

    @Environment(\.colorScheme) private var colorScheme
    /// Backgrounding must stop a live recording (`popopxVoiceInterrupted`), so
    /// the recorder can never keep running behind a dismissed app.
    @Environment(\.scenePhase) private var scenePhase
    @State private var showChooseSource = false
    @State private var showMediaPicker = false
    @State private var showTakePhoto = false
    @State var chosenMedia: [UploadContent] = []
    @State private var popopxPreviewSession: PopopxMediaPreviewSession?
    @State private var popopxPendingLibraryMedia: [PopopxPickedMedia] = []
    @State private var popopxPendingCameraImage: UIImage?
    @State private var popopxCameraScratchMedia: [UploadContent] = []
    @State private var popopxPendingPreviewTempURLs: [URL] = []
    @State private var showFileImporter = false
    /// The task whose signed stop was just delivered. The receipt message lands in the list right
    /// away, so without this window the stop key would be replaced before its checkmark could be
    /// seen; it also keeps the journal gate from re-drawing the square during that window.
    @State private var popopxStopAckTaskId: String?
    /// The local media engine, observed by the composer so the processing strip
    /// appears while an attachment is being shrunk.
    @State private var popopxMediaInterceptor = PopopxOutgoingMediaInterceptor.shared
    /// What the engine produced for each picked file, keyed by the URL the picker handed over. The
    /// composer reads it twice: once to label the preview, and once at send time so that the bytes
    /// leaving the device are the same ones the label describes.
    @State private var popopxPreparedMedia: [URL: PopopxOutgoingAttachment] = [:]
    /// Sanitized images the preview marked Full Image: saved byte-for-byte instead of through the
    /// legacy 255 KB inline resize, so the original pixel dimensions reach XFTP intact.
    @State private var popopxOriginalImageURLs: Set<URL> = []
    @State private var showLocationPicker = false
    /// The schedule negotiation form shown after pressing "Schedule" in the "+" panel. Direct
    /// chats only: a negotiation needs exactly one counterpart.
    @State private var showScheduleSheet = false
    /// The this-send confirmation form shown after pressing "Personal profile" in the "+" panel (mode + duration apply to this one send only).
    @State private var showProfileSendSheet = false
    // The switches for the red packet and gift card cells in the "+" panel.
    //
    // The destination is snapshotted into `packetDestination` / `giftCardContactId` at the moment of the press, rather than letting the Sheet
    // re-read the current chat on every refresh: "deduct credits -> post visible line -> post machine line" is three steps inside the panel, and reading another chat midway would send the red packet into
    // a place that was never previewed. The empty cell only appears when the Sheet is collapsed.
    @State private var packetDestination: PopopxPacketDestination?
    @State private var showGiftCardSheet = false
    @State private var giftCardContactId: Int64?
    /// The compute-credit gift card cell. It shares `giftCardContactId` with the badge card: both snapshots are taken in the same press
    /// handler, both mean "the contact this draft is addressed to", and sheets cannot overlap, so one value cannot be read by two panels.
    @State private var showCreditsGiftSheet = false
    @State private var pendingCommerceItemId: ChatItem.ID?
    @State private var pendingCommerceTarget: PopopxCommerceTarget?

    /// The store behind the service account menu row. Held as state (the house precedent is `BotMenuBarView.swift:81`) so a
    /// `menu_config` frame re-renders this composer, and read through `menus` rather than `liveMenu(for:)`: that public reader
    /// calls `loadIfNeeded()`, and writing store state during `body` is precisely the fault this app documents at
    /// `BotMenuBarView.swift:27-31`. Nothing here needs that load: `loadIfNeeded()` restores cards only — menus are keyed by a
    /// local row id and are therefore rebuilt from inbound frames and never persisted (`PopopxEcoRouterAndDeepLink.swift:99-102`).
    @State private var ecoStore = PopopxEcoStore.shared
    /// Folded = the row shows only the expand key. One value per composer, and a composer exists per open chat, so folding a
    /// menu in one service account cannot fold another.
    @State private var popopxEcoMenuFolded = false

    @State private var audioRecorder: AudioRecorder?
    @State private var voiceMessageRecordingTime: TimeInterval?
    @State private var voiceRecordingLevels: [CGFloat] = []
    @State private var voiceCancelArmed = false
    @State private var startingRecording: Bool = false
    // for some reason voice message preview playback occasionally
    // fails to stop on ComposeVoiceView.playbackMode().onDisappear,
    // this is a workaround to fire an explicit event in certain cases
    @State private var stopPlayback: Bool = false
    /// The recording state machine (`PopopxVoiceRecordingFlow`): owns the
    /// tap/hold/start races so a release that lands before the async start
    /// never leaves the mic stuck in `.recording`.
    @State private var voiceFlow = PopopxVoiceRecordingFlow()

    @UserDefault(DEFAULT_PRIVACY_SAVE_LAST_DRAFT) private var saveLastDraft = true
    @UserDefault(DEFAULT_TOOLBAR_MATERIAL) private var toolbarMaterial = ToolbarMaterial.defaultMaterial
    @AppStorage(GROUP_DEFAULT_INCOGNITO, store: groupDefaults) private var incognitoDefault = false
    @AppStorage(GROUP_DEFAULT_PRIVACY_SANITIZE_LINKS, store: groupDefaults) private var privacySanitizeLinks = false
    @AppStorage(GROUP_DEFAULT_PRIVACY_LINK_PREVIEWS, store: groupDefaults) private var useLinkPreviews = true
    @AppStorage(GROUP_DEFAULT_PRIVACY_LINK_PREVIEWS_SHOW_ALERT, store: groupDefaults) private var linkPreviewsShowAlert = true
    @State private var updatingCompose = false
    @State private var relayListExpanded = false
    @StateObject private var channelRelaysModel = ChannelRelaysModel.shared

    // [B6] The three below are host state that grew when `PopopxInputBar` was mounted at the bottom of the chat page; all are private + with default values,
    // so the synthesized memberwise init's parameter list is untouched (its only call site at `ChatView.swift:237`-`:245` carries on as usual).
    /// The view-once truth lives in the host: the input bar only reads and reports (`PopopxInputBar.swift:21`). The old `SendMessageView`
    /// hid it in the send key menu's `@State` (`SendMessageView.swift:48`-`:52`), so after the reskin there must be somewhere to catch it.
    @State private var popopxTTLSeconds: Int? = nil
    /// The top-secret tier's truth is likewise in the host, and it is **mutually independent** of the cell above: `ttlSeconds` governs how long it stays on the SMP side,
    /// while this cell governs how long the plaintext stays on the peer's screen. Both being non-nil at once is a legal combination (online view-once plus view-once).
    /// These are also all private + with default values, for the same reason as the three above: do not touch the memberwise init's parameter list.
    @State private var popopxSecureTTLSeconds: Int? = nil
    /// The membership tick that drives the trial-expired composer lock: expiry is a wall-clock
    /// event, and only a state change redraws this view, so the 30 s stamp is what swaps the
    /// input bar for the lock card (and back after a redemption) without a relaunch.
    @State private var popopxMembershipTick = Date()
    @FocusState private var popopxComposerFocused: Bool
    /// Uses the same UserDefaults key as `SendMessageView.swift:51`: the fact that the reminder pops only once should not have two sources of truth.
    @UserDefault(DEFAULT_LIVE_MESSAGE_ALERT_SHOWN) private var liveMessageAlertShown = false

    // Spec: spec/client/compose.md#body
    var body: some View {
        VStack(spacing: 0) {
            Divider()

            if chat.chatInfo.nextConnectPrepared,
               !composeState.inProgress,
               let user = chatModel.currentUser {
                ContextProfilePickerView(
                    chat: chat,
                    selectedUser: user
                )
                Divider()
            }

            let ownerState = ownerRelayState
            let subscriberState = subscriberRelayState
            if let gInfo = chat.chatInfo.groupInfo, gInfo.useRelays,
               ![.memRejected, .memLeft, .memRemoved, .memGroupDeleted].contains(gInfo.membership.memberStatus) {
                if gInfo.membership.memberRole == .owner {
                    if let s = ownerState, s.relays.isEmpty || s.activeCount < s.relays.count {
                        ownerChannelRelayBar(relays: s.relays, activeCount: s.activeCount, failedCount: s.failedCount, removedCount: s.removedCount)
                    }
                } else if let s = subscriberState {
                    let showProgress = !gInfo.nextConnectPrepared || composeState.inProgress
                    let resolvedCount = s.connectedCount + s.removedCount + s.failedCount
                    if s.total == 0 || s.removedCount + s.failedCount > 0 || resolvedCount < s.total {
                        subscriberChannelRelayBar(
                            hostnames: s.hostnames,
                            relayMembers: s.relayMembers,
                            connectedCount: s.connectedCount,
                            removedCount: s.removedCount,
                            failedCount: s.failedCount,
                            total: s.total,
                            showProgress: showProgress
                        )
                    }
                }
            }

            let userCantSendReason = chat.chatInfo.userCantSendReason(allRelaysBroken: (ownerState?.noActiveRelays ?? subscriberState?.noActiveRelays) ?? false)
            let composeEnabled = (
                userCantSendReason == nil ||
                (chat.chatInfo.groupInfo?.nextConnectPrepared ?? false) ||
                (chat.chatInfo.contact?.nextAcceptContactRequest ?? false)
            )
            Group {

                if let groupInfo = chat.chatInfo.groupInfo,
                   case let .groupChatScopeContext(groupScopeInfo) = im.secondaryIMFilter,
                   case let .memberSupport(member) = groupScopeInfo,
                   let member = member,
                   member.memberPending,
                   composeState.contextItem == .noContextItem,
                   composeState.noPreview {
                    ContextPendingMemberActionsView(
                        groupInfo: groupInfo,
                        member: member
                    )
                    Divider()
                }

                if case let .reportedItem(_, reason) = composeState.contextItem {
                    reportReasonView(reason)
                    Divider()
                }
                // preference checks should match checks in forwarding list
                let popopxLinkProhibited = im.secondaryIMFilter == nil && hasPopopxLink && !chat.groupFeatureEnabled(.popopxLinks)
                let fileProhibited = im.secondaryIMFilter == nil && composeState.attachmentPreview && !chat.groupFeatureEnabled(.files)
                let voiceProhibited = composeState.voicePreview && !chat.chatInfo.featureEnabled(.voice)
                let disableSendButton = popopxLinkProhibited || fileProhibited || voiceProhibited
                if popopxLinkProhibited {
                    msgNotAllowedView("POPOPX links not allowed", icon: "link")
                    Divider()
                } else if fileProhibited {
                    msgNotAllowedView("Files and media not allowed", icon: "doc")
                    Divider()
                } else if voiceProhibited {
                    msgNotAllowedView("Voice messages not allowed", icon: "mic")
                    Divider()
                }
                contextItemView()
                switch (composeState.editing, composeState.preview) {
                case (true, .filePreview): EmptyView()
                case (true, .voicePreview): EmptyView() // ? we may allow playback when editing is allowed
                default: previewView()
                }

                let contact = chat.chatInfo.contact

                // The service account's menu row, mounted once for every conversation rather than inside one composer branch: which
                // branch the composer itself takes depends on the chat's state, and `popopxBarEligible` deliberately excludes a contact
                // that still carries SMP commands — while a service account with commands is still a service account. The row renders
                // nothing unless this contact's `menu_config` is in the store, so an ordinary chat pays one dictionary lookup.
                popopxEcoMenuStrip
                    .padding(.horizontal, 12)

                // Above the input bar. The strip is absent rather than hidden when
                // idle, so the composer does not jump while the engine works.
                if popopxMediaInterceptor.isProcessing {
                    PopopxMediaProcessingCapsule(text: popopxMediaInterceptor.statusText)
                        .padding(.horizontal, 12)
                        .padding(.bottom, PopopxMetrics.space2XS)
                        .transition(.opacity)
                }

                if chat.chatInfo.groupInfo?.nextConnectPrepared == true {
                    if chat.chatInfo.groupInfo?.businessChat == nil {
                        let isChannel = chat.chatInfo.groupInfo?.useRelays == true
                        connectButtonView(
                            isChannel ? "Join channel" : "Join group",
                            icon: isChannel ? "antenna.radiowaves.left.and.right.circle.fill" : "person.2.fill",
                            connect: connectPreparedGroup
                        )
                    } else {
                        sendContactRequestView(disableSendButton, icon: "briefcase.fill", sendRequest: connectPreparedGroup)
                    }
                } else if contact?.nextSendGrpInv == true {
                    contextSendMessageToConnect("Send direct message to connect")
                    Divider()
                    HStack (alignment: .center) {
                        attachmentAndCommandsButtons().disabled(true)
                        sendMessageView(disableSendButton, sendToConnect: sendMemberContactInvitation)
                    }
                    .padding(.horizontal, 12)
                } else if let contact,
                          contact.nextConnectPrepared == true,
                          let linkType = contact.preparedContact?.uiConnLinkType {
                    switch linkType {
                    case .inv:
                        connectButtonView("Connect", icon: "person.fill.badge.plus", connect: sendConnectPreparedContact)
                    case .con:
                        if contact.isBot {
                            connectButtonView("Connect", icon: "bolt.fill", connect: sendConnectPreparedContact)
                        } else {
                            sendContactRequestView(disableSendButton, icon: "person.fill.badge.plus", sendRequest: sendConnectPreparedContactRequest)
                        }
                    }
                } else if contact?.nextAcceptContactRequest == true, let crId = contact?.contactRequestId {
                    ContextContactRequestActionsView(contactRequestId: crId)
                } else if let ct = contact, ct.nextAcceptContactRequest, let groupDirectInv = ct.groupDirectInv {
                    ContextMemberContactActionsView(contact: ct, groupDirectInv: groupDirectInv)
                } else if let expiredKind = popopxExpiredKind {
                    // Android `03-compose-send-locked` parity: while the gate denies membership
                    // this card replaces the input bar in every chat except local notes. History
                    // above stays readable, and the accept-request branches above keep their
                    // rows — redemption signaling never passes through this composer.
                    PopopxTrialExpiredComposeLock(kind: expiredKind) {
                        PopopxMembershipGate.shared.paywallPresented = true
                    }
                    .padding(.horizontal, 12)
                } else if popopxBarEligible {
                    // [B6] Bottom input bar reskin: the quote bar (`contextItemView()`) and the attachment preview bar (`previewView()`)
                    // render above exactly as before, and this branch only swaps out the bottom-most strip. For why not every chat is reskinned, see
                    // the comment on `popopxBarEligible`.
                    popopxComposerBar(disableSendButton: disableSendButton)
                        .padding(.horizontal, 12)
                } else {
                    HStack (alignment: .center) {
                        attachmentAndCommandsButtons()
                        sendMessageView(
                            disableSendButton,
                            placeholder: chat.chatInfo.groupInfo.map { gi in
                                gi.useRelays && gi.membership.memberRole >= .owner && chat.chatInfo.groupChatScope() == nil
                                ? NSLocalizedString("Broadcast", comment: "compose placeholder for channel owner")
                                : nil
                            } ?? nil
                        )
                    }
                    .padding(.horizontal, 12)
                }

            } // Group
            .disabled(!composeEnabled)
            .if(!composeEnabled) { v in
                v.onTapGesture {
                    if let reason = userCantSendReason {
                        AlertManager.shared.showAlertMsg(
                            title: "You can't send messages!",
                            message: reason.alertMessage
                        )
                    }
                }
            }
        }
        .background {
            Color.clear
                .overlay(ToolbarMaterial.material(toolbarMaterial))
                .ignoresSafeArea(.all, edges: .bottom)
        }
        .onChange(of: composeState.message) { _, msg in
            if updatingCompose {
                updatingCompose = false
                return
            }
            var parsedMsg = parsePOPOPXMarkdown(msg)
            if privacySanitizeLinks, let parsed = parsedMsg {
                let r = sanitizeMessage(parsed)
                if let sanitizedPos = r.sanitizedPos {
                    updatingCompose = true
                    composeState = composeState.copy(message: r.message, parsedMessage: r.parsedMsg)
                    if sanitizedPos < selectedRange.location {
                        selectedRange = NSRange(location: sanitizedPos, length: 0)
                    }
                    parsedMsg = r.parsedMsg
                } else {
                    composeState = composeState.copy(parsedMessage: parsedMsg)
                }
            } else {
                composeState = composeState.copy(parsedMessage: parsedMsg ?? FormattedText.plain(msg))
            }
            if composeState.linkPreviewAllowed && useLinkPreviews {
                if !msg.isEmpty {
                    showLinkPreview(parsedMsg)
                } else {
                    resetLinkPreview()
                    hasPopopxLink = false
                    composeState = composeState.copy(preview: .noPreview)
                }
            } else {
                resetLinkPreview()
                hasPopopxLink = !msg.isEmpty && !chat.groupFeatureEnabled(.popopxLinks) && getMessageLinks(parsedMsg).hasPopopxLink
                if composeState.linkPreviewAllowed {
                    composeState = composeState.copy(preview: .noPreview)
                }
            }
        }
        .onChange(of: chat.chatInfo.sendMsgEnabled) { _, sendEnabled in
            if !sendEnabled {
                cancelCurrentVoiceRecording()
                clearCurrentDraft()
                clearState()
            }
        }
        .onChange(of: composeState.inProgress) { _, inProgress in
            if inProgress {
                DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
                    composeState.progressByTimeout = composeState.inProgress
                }
            } else {
                composeState.progressByTimeout = false
            }
        }
        // Same 30 s membership tick as the home page: the composer lock appears when the
        // trial lapses mid-session and disappears the moment a redemption raises the gate.
        .popopxMembershipTick($popopxMembershipTick)
        .confirmationDialog("Attach", isPresented: $showChooseSource, titleVisibility: .visible) {
            Button("Take picture") {
                showTakePhoto = true
            }
            Button("Choose from library") {
                showMediaPicker = true
            }
            if UIPasteboard.general.hasImages {
                Button("Paste image") {
                    UIPasteboard.general.itemProviders.forEach { p in
                        if p.hasItemConformingToTypeIdentifier(UTType.data.identifier) {
                            p.loadFileRepresentation(forTypeIdentifier: UTType.data.identifier) { url, error in
                                if let url = url, let image = UploadContent.loadFromURL(url: url) {
                                    chosenMedia.append(image)
                                }
                            }
                        }
                    }
                }
            }
            Button("Choose file") {
                showFileImporter = true
            }
        }
        .fullScreenCover(isPresented: $showTakePhoto, onDismiss: { popopxPresentPendingCameraPreview() }) {
            ZStack {
                Color.black.edgesIgnoringSafeArea(.all)
                CameraImageListPicker(images: $popopxCameraScratchMedia, onCaptured: { image in
                    popopxPendingCameraImage = image
                })
            }
        }
        .fullScreenCover(item: $popopxPreviewSession) { session in
            MediaPreSendPreviewView(
                items: session.items,
                onCancel: { popopxPreviewSession = nil },
                onSend: { prepared in
                    popopxPreviewSession = nil
                    Task { @MainActor in
                        await popopxSendPreparedMedia(prepared)
                    }
                }
            )
        }
        .sheet(isPresented: $showMediaPicker, onDismiss: { popopxPresentPendingLibraryPreview() }) {
            PopopxMediaLibraryPicker(
                selectionLimit: 10,
                onPicked: { picked in
                    popopxPendingLibraryMedia = picked
                    showMediaPicker = false
                },
                onCancel: { showMediaPicker = false }
            )
            .ignoresSafeArea()
        }
        .sheet(isPresented: $showLocationPicker) {
            // The picker only picks coordinates; whether to send and which channel to take belong here: it does not even know `chat`.
            // The host closes the switch, and `onSend` closes first then sends, so the form is not left hanging when the send fails.
            PopopxLocationPickerSheet { payload in
                showLocationPicker = false
                Task { await popopxSendLocation(payload) }
            }
            .presentationDetents([.fraction(0.8)])
        }
        .sheet(isPresented: $showScheduleSheet) {
            // The form only picks numbers; the message it becomes is one plain text frame on the
            // same path every standalone message here takes (`popopxSendPlainViaSMP`), so the draft
            // in the box is never consumed and no link preview is ever built from it.
            PopopxScheduleComposerSheet(counterOf: nil) { proposal in
                showScheduleSheet = false
                Task { await popopxSendPlainViaSMP(PopopxScheduleWire.wireText(for: proposal), ttl: nil) }
            }
            .presentationDetents([.large])
        }
        .sheet(isPresented: $showProfileSendSheet) {
            // The form only decides "how to send this time" (mode + duration); it does not change a single word of the saved profile draft;
            // the timing of the switch-off copies the branch above: close first, then send, so the form is not still hanging when the send fails.
            ProfileSendModeSheet { manifest in
                showProfileSendSheet = false
                Task { await popopxSendProfile(manifest) }
            }
            .presentationDetents([.medium])
        }
        .sheet(item: $packetDestination, onDismiss: { finishCommerceSheetDismiss() }) { destination in
            // Deducting credits, posting the visible line and posting the machine line are all three completed inside the panel (`PopopxSendRedPacketSheet.send()`),
            // and the host here only supplies the destination.
            //
            // Item-based on purpose: with `isPresented` plus a separate `if let packetDestination` the first open
            // after entering a chat rendered a fully blank panel (three times on 2026-11-29) because the sheet content
            // was built before the destination state settled; `item:` builds the content from the destination itself.
            PopopxSendRedPacketSheet(destination: destination, onSent: { itemId, target in
                commerceSent(itemId: itemId, target: target)
            })
                .presentationDetents([.large])
        }
        .sheet(isPresented: $showGiftCardSheet, onDismiss: { finishCommerceSheetDismiss() }) {
            // Minting the code, sending the card and sending the signalling also all happen inside the panel (it holds its own `PopopxSilentSignalingRouter`).
            // `contactId` is optional: the panel uses it to decide whether to draw the "Send to contact" button.
            PopopxGiftBadgeCardSheet(contactId: giftCardContactId, onSent: { itemId, target in
                commerceSent(itemId: itemId, target: target)
            })
                .presentationDetents([.large])
        }
        .sheet(isPresented: $showCreditsGiftSheet, onDismiss: { finishCommerceSheetDismiss() }) {
            // The compute-credit twin of the sheet above, and it reuses the credits page rather than adding a picker: with a `contactId`
            // the page opens on its gift segment, and the card face it presents grows the "send in this conversation" button.
            PopopxCreditsStoreView(contactId: giftCardContactId, onSent: { itemId, target in
                commerceSent(itemId: itemId, target: target)
            })
                .presentationDetents([.large])
        }
        .onChange(of: chosenMedia) { _, selected in
            Task {
                var media: [(String, UploadContent)] = []
                var prepared: [URL: PopopxOutgoingAttachment] = [:]
                let memberCount = popopxAttachmentMemberCount
                for content in selected {
                    // Prepared as it is picked, not when the send button is pressed: the badge under the
                    // preview has to describe the file that will actually go out, and there is no
                    // honest version of a caption written before the engine has run.
                    if let url = popopxAttachmentURL(content) {
                        prepared[url] = await popopxMediaInterceptor.prepareOne(url, groupMemberCount: memberCount)
                    }
                    if let img = await content.imagePreview() {
                        media.append((img, content))
                        await MainActor.run {
                            composeState = composeState.copy(preview: .mediaPreviews(mediaPreviews: media))
                        }
                    }
                }
                if media.count == 0 {
                    await MainActor.run {
                        composeState = composeState.copy(preview: .noPreview)
                    }
                }
                await MainActor.run {
                    popopxDropPreparedMedia(replacing: prepared)
                    popopxPreparedMedia = prepared
                }
            }
        }
        .fileImporter(
            isPresented: $showFileImporter,
            allowedContentTypes: [.data],
            allowsMultipleSelection: false
        ) { result in
            if case let .success(files) = result, let fileURL = files.first {
                do {
                    var fileSize: Int? = nil
                    if fileURL.startAccessingSecurityScopedResource() {
                        let resourceValues = try fileURL.resourceValues(forKeys: [.fileSizeKey])
                        fileSize = resourceValues.fileSize
                    }
                    fileURL.stopAccessingSecurityScopedResource()
                    if let fileSize = fileSize,
                        fileSize <= maxFileSize {
                        composeState = composeState.copy(preview: .filePreview(fileName: fileURL.lastPathComponent, file: fileURL))
                        // Prepared at the moment of picking, in the background, so the file row can say
                        // what was actually done to it before the send is pressed. The send reuses this
                        // result instead of running the engine a second time.
                        Task {
                            let memberCount = popopxAttachmentMemberCount
                            let prepared = await popopxMediaInterceptor.prepareOne(fileURL, groupMemberCount: memberCount)
                            await MainActor.run { popopxPreparedMedia[fileURL] = prepared }
                        }
                    } else {
                        showLargeFileAlert(Int64(fileSize ?? 0), incognito: sendIncognito, senderProfile: sendProfile)
                    }
                } catch {
                    logger.error("ComposeView fileImporter error \(error.localizedDescription)")
                }
            }
        }
        .onDisappear {
            if composeState.liveMessage != nil
                && (!composeState.message.isEmpty || composeState.liveMessage?.sentMsg != nil) {
                cancelCurrentVoiceRecording()
                clearCurrentDraft()
                sendMessage(ttl: nil)
                resetLinkPreview()
            } else if (composeState.inProgress) {
                clearCurrentDraft()
            } else if !composeState.empty  {
                if case .recording = composeState.voiceMessageRecordingState {
                    finishVoiceMessageRecording()
                    if let fileName = composeState.voiceMessageRecordingFileName {
                        chatModel.filesToDelete.insert(getAppFilePath(fileName))
                    }
                }
                if saveLastDraft {
                    saveCurrentDraft()
                }
            } else {
                cancelCurrentVoiceRecording()
                clearCurrentDraft()
                clearState()
            }
            chatModel.removeLiveDummy(animated: false)
        }
        .onChange(of: chatModel.stopPreviousRecPlay) { _, url in
            let fileName = composeState.voiceMessageRecordingFileName ?? voiceFlow.currentFileName
            let ownURL = fileName.map { getAppFilePath($0) }
            if PopopxVoiceRecordingFlow.stopPreviousRecPlayEndsRecording(
                url: url,
                ownFileURL: ownURL,
                recording: composeState.voiceMessageRecordingState == .recording
            ) {
                finishVoiceMessageRecording()
            }
        }
        .onChange(of: chat.chatInfo.featureEnabled(.voice)) { _, vmAllowed in
            if !vmAllowed && composeState.voicePreview,
               let fileName = composeState.voiceMessageRecordingFileName {
                cancelVoiceMessageRecording(fileName)
                clearState()
            }
        }
        .onChange(of: scenePhase) { _, phase in
            // Backgrounding (or an incoming call taking the screen) must not
            // leave the recorder running with no visible gesture.
            if phase != .active, voiceFlow.isRecording || voiceFlow.starting {
                popopxVoiceInterrupted()
            }
        }
        .onAppear {
            if case let .voicePreview(_, duration) = composeState.preview {
                voiceMessageRecordingTime = TimeInterval(duration)
            }
        }
    }

    private var ownerRelayState: (relays: [GroupRelay], activeCount: Int, failedCount: Int, removedCount: Int, noActiveRelays: Bool)? {
        guard let gInfo = chat.chatInfo.groupInfo, gInfo.useRelays,
              gInfo.membership.memberRole == .owner,
              ![.memLeft, .memRemoved, .memGroupDeleted].contains(gInfo.membership.memberStatus)
        else { return nil }
        guard channelRelaysModel.groupId == gInfo.groupId else { return nil }
        let relays = channelRelaysModel.groupRelays
        guard !relays.isEmpty else { return ([], 0, 0, 0, true) }
        let relayMembers = relays.map { relay in
            (relay, chatModel.groupMembers.first(where: { $0.wrapped.groupMemberId == relay.groupMemberId })?.wrapped)
        }
        let removedCount = relayMembers.filter { (_, m) in relayMemberRemoved(m?.memberStatus) }.count
        let activeCount = relayMembers.filter { (relay, m) in !relayMemberRemoved(m?.memberStatus) && relay.relayStatus == .active && m?.activeConn?.connFailedErr == nil }.count
        let failedCount = relayMembers.filter { (_, m) in !relayMemberRemoved(m?.memberStatus) && m?.activeConn?.connFailedErr != nil }.count
        let noActiveRelays = activeCount == 0 && (failedCount + removedCount) == relays.count
        return (relays, activeCount, failedCount, removedCount, noActiveRelays)
    }

    private var subscriberRelayState: (hostnames: [String], relayMembers: [GMember], connectedCount: Int, removedCount: Int, failedCount: Int, total: Int, noActiveRelays: Bool)? {
        guard let gInfo = chat.chatInfo.groupInfo, gInfo.useRelays,
              gInfo.membership.memberRole != .owner,
              ![.memRejected, .memLeft, .memRemoved, .memGroupDeleted].contains(gInfo.membership.memberStatus)
        else { return nil }
        let hostnames = (chatModel.channelRelayHostnames[gInfo.groupId] ?? []).sorted()
        let relayMembers = chatModel.groupMembers
            .filter { $0.wrapped.memberRole == .relay && ![.memRemoved, .memGroupDeleted].contains($0.wrapped.memberStatus) }
            .sorted { hostFromRelayLink($0.wrapped.relayLink ?? "") < hostFromRelayLink($1.wrapped.relayLink ?? "") }
        let removedCount = relayMembers.filter { relayMemberRemoved($0.wrapped.memberStatus) }.count
        let connectedCount = relayMembers.filter { !relayMemberRemoved($0.wrapped.memberStatus) && $0.wrapped.activeConn?.connStatus == .ready && $0.wrapped.activeConn?.connFailedErr == nil }.count
        let failedCount = relayMembers.filter { !relayMemberRemoved($0.wrapped.memberStatus) && $0.wrapped.activeConn?.connFailedErr != nil }.count
        let total = relayMembers.count > 0 ? relayMembers.count : hostnames.count
        guard total > 0 || chatModel.membersLoaded else { return nil }
        let noActiveRelays = connectedCount == 0 && (removedCount + failedCount) == total
        return (hostnames, relayMembers, connectedCount, removedCount, failedCount, total, noActiveRelays)
    }

    private var disabledText: LocalizedStringKey? {
        chat.chatInfo.userCantSendReason(allRelaysBroken: (ownerRelayState?.noActiveRelays ?? subscriberRelayState?.noActiveRelays) ?? false)?.composeLabel
    }

    @ViewBuilder private func ownerChannelRelayBar(relays: [GroupRelay], activeCount: Int, failedCount: Int, removedCount: Int) -> some View {
        let total = relays.count
        let allBroken = activeCount == 0 && (failedCount + removedCount) == total
        let sorted = relays.map { relay in
            (relay, chatModel.groupMembers.first(where: { $0.wrapped.groupMemberId == relay.groupMemberId })?.wrapped)
        }.sorted { relayDisplayName($0.0) < relayDisplayName($1.0) }
        VStack(spacing: 0) {
            relayBarHeader {
                if !allBroken && activeCount + failedCount + removedCount < total {
                    RelayProgressIndicator(active: activeCount, total: total)
                }
                if total == 0 {
                    Text("No relays")
                    Image(systemName: "exclamationmark.triangle")
                        .foregroundColor(.orange)
                } else if allBroken {
                    if removedCount == total {
                        Text("All relays removed")
                    } else if failedCount == total {
                        Text("All relays failed")
                    } else {
                        Text("No active relays")
                    }
                    Image(systemName: "exclamationmark.triangle")
                        .foregroundColor(.orange)
                } else if activeCount + failedCount + removedCount >= total {
                    if failedCount > 0 && removedCount > 0 {
                        Text(String.localizedStringWithFormat(NSLocalizedString("%d relays not active", comment: "channel relay bar"), failedCount + removedCount))
                    } else if failedCount > 0 {
                        Text(String.localizedStringWithFormat(NSLocalizedString("%d relays failed", comment: "channel relay bar"), failedCount))
                    } else {
                        Text(String.localizedStringWithFormat(NSLocalizedString("%d relays removed", comment: "channel relay bar"), removedCount))
                    }
                } else if failedCount > 0 && removedCount > 0 {
                    Text(String.localizedStringWithFormat(NSLocalizedString("%d/%d relays active, %d errors", comment: "channel relay bar"), activeCount, total, failedCount + removedCount))
                } else if failedCount > 0 {
                    Text(String.localizedStringWithFormat(NSLocalizedString("%d/%d relays active, %d failed", comment: "channel relay bar"), activeCount, total, failedCount))
                } else if removedCount > 0 {
                    Text(String.localizedStringWithFormat(NSLocalizedString("%d/%d relays active, %d removed", comment: "channel relay bar"), activeCount, total, removedCount))
                } else {
                    Text(String.localizedStringWithFormat(NSLocalizedString("%d/%d relays active", comment: "channel relay bar progress"), activeCount, total))
                }
            }
            if relayListExpanded {
                if allBroken {
                    Text("Add relays to restore message delivery.")
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .font(.caption)
                        .foregroundColor(theme.colors.secondary)
                        .padding(.leading, 12)
                        .padding(.trailing)
                        .padding(.bottom, 4)
                }
                ForEach(sorted, id: \.0.id) { (relay, m) in
                    if let err = m?.activeConn?.connFailedErr {
                        Button {
                            showAlert(
                                NSLocalizedString("Relay connection failed", comment: "alert title"),
                                message: err
                            )
                        } label: {
                            ownerRelayDetailRow(relay, connFailed: true, memberStatus: m?.memberStatus)
                        }
                        .buttonStyle(.plain)
                    } else {
                        ownerRelayDetailRow(relay, connFailed: false, memberStatus: m?.memberStatus)
                    }
                }
            }
        }
        .padding(.bottom, relayListExpanded ? 4 : 0)
        .animation(nil, value: relayListExpanded)
    }

    private func ownerRelayDetailRow(_ relay: GroupRelay, connFailed: Bool, memberStatus: GroupMemberStatus?) -> some View {
        relayBarDetailRow {
            Text(relayDisplayName(relay)).foregroundColor(theme.colors.secondary)
            Spacer()
            relayStatusIndicator(relay.relayStatus, connFailed: connFailed, memberStatus: memberStatus)
        }
    }

    @ViewBuilder private func subscriberChannelRelayBar(
        hostnames: [String],
        relayMembers: [GMember],
        connectedCount: Int,
        removedCount: Int,
        failedCount: Int,
        total: Int,
        showProgress: Bool
    ) -> some View {
        let errorCount = removedCount + failedCount
        let allBroken = connectedCount == 0 && errorCount == total
        VStack(spacing: 0) {
            relayBarHeader {
                if total == 0 {
                    Text("No relays")
                    Image(systemName: "exclamationmark.triangle")
                        .foregroundColor(.orange)
                } else if allBroken {
                    if removedCount == total {
                        Text("All relays removed")
                    } else if failedCount == total {
                        Text("All relays failed")
                    } else {
                        Text("No active relays")
                    }
                    Image(systemName: "exclamationmark.triangle")
                        .foregroundColor(.orange)
                } else {
                    if showProgress && connectedCount + errorCount < total {
                        RelayProgressIndicator(active: connectedCount, total: total)
                    }
                    if connectedCount + removedCount + failedCount >= total, removedCount + failedCount > 0 {
                        if failedCount > 0 && removedCount > 0 {
                            Text(String.localizedStringWithFormat(NSLocalizedString("%d relays not active", comment: "channel subscriber relay bar"), failedCount + removedCount))
                        } else if failedCount > 0 {
                            Text(String.localizedStringWithFormat(NSLocalizedString("%d relays failed", comment: "channel subscriber relay bar"), failedCount))
                        } else if removedCount > 0 {
                            Text(String.localizedStringWithFormat(NSLocalizedString("%d relays removed", comment: "channel subscriber relay bar"), removedCount))
                        }
                    } else if failedCount > 0 && removedCount > 0 {
                        Text(String.localizedStringWithFormat(NSLocalizedString("%d/%d relays connected, %d errors", comment: "channel subscriber relay bar"), connectedCount, total, errorCount))
                    } else if failedCount > 0 {
                        Text(String.localizedStringWithFormat(NSLocalizedString("%d/%d relays connected, %d failed", comment: "channel subscriber relay bar"), connectedCount, total, failedCount))
                    } else if removedCount > 0 {
                        Text(String.localizedStringWithFormat(NSLocalizedString("%d/%d relays connected, %d removed", comment: "channel subscriber relay bar"), connectedCount, total, removedCount))
                    } else {
                        Text(String.localizedStringWithFormat(NSLocalizedString("%d/%d relays connected", comment: "channel subscriber relay bar progress"), connectedCount, total))
                    }
                }
            }
            if relayListExpanded {
                if allBroken {
                    Text("Waiting for channel owner to add relays.")
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .font(.caption)
                        .foregroundColor(theme.colors.secondary)
                        .padding(.leading, 12)
                        .padding(.trailing)
                        .padding(.bottom, 4)
                }
                if relayMembers.isEmpty {
                    // Node numbers only: the host names in `hostnames` stay unrendered.
                    ForEach(hostnames.indices, id: \.self) { i in
                        relayBarDetailRow {
                            Text(String.localizedStringWithFormat(NSLocalizedString("Relay %lld", comment: "relay node number"), i + 1))
                                .foregroundColor(theme.colors.secondary)
                            Spacer()
                        }
                    }
                } else {
                    ForEach(relayMembers) { member in
                        let m = member.wrapped
                        let failedErr = m.activeConn?.connFailedErr
                        if let err = failedErr {
                            Button {
                                showAlert(
                                    NSLocalizedString("Relay connection failed", comment: "alert title"),
                                    message: err
                                )
                            } label: {
                                subscriberRelayDetailRow(m, connFailed: true)
                            }
                            .buttonStyle(.plain)
                        } else {
                            subscriberRelayDetailRow(m, connFailed: false)
                        }
                    }
                }
            }
        }
        .padding(.bottom, relayListExpanded ? 4 : 0)
        .animation(nil, value: relayListExpanded)
    }

    private func subscriberRelayDetailRow(_ m: GroupMember, connFailed: Bool) -> some View {
        relayBarDetailRow {
            Text(m.chatViewName)
                .foregroundColor(theme.colors.secondary)
            Spacer()
            let status = relayConnStatus(m)
            Circle()
                .fill(status.color)
                .frame(width: 8, height: 8)
            Text(status.text)
                .foregroundColor(theme.colors.secondary)
            if connFailed {
                Image(systemName: "exclamationmark.circle")
                    .foregroundColor(.accentColor)
            }
        }
    }

    private func relayBarHeader<Content: View>(@ViewBuilder content: () -> Content) -> some View {
        Button {
            withAnimation(nil) { relayListExpanded.toggle() }
        } label: {
            HStack(spacing: 8) {
                content()
                Spacer()
                Image(systemName: relayListExpanded ? "chevron.down" : "chevron.up")
                    .font(.caption.weight(.bold))
                    .foregroundColor(theme.colors.secondary)
                    .opacity(0.7)
            }
            .font(.callout)
            .foregroundColor(theme.colors.secondary)
            .padding(.top, 8)
            .padding(.bottom, relayListExpanded ? 4 : 8)
            .padding(.leading, 12)
            .padding(.trailing)
        }
    }

    private func relayBarDetailRow<Content: View>(@ViewBuilder content: () -> Content) -> some View {
        HStack {
            content()
        }
        .font(.caption)
        .padding(.leading, 12)
        .padding(.trailing)
        .padding(.vertical, 2)
    }


    private func relayMemberRemoved(_ status: GroupMemberStatus?) -> Bool {
        status.map { [.memLeft, .memRemoved, .memGroupDeleted].contains($0) } ?? false
    }

    private func connectButtonView(_ label: LocalizedStringKey, icon: String, connect: @escaping () -> Void) -> some View {
        Button(action: connect) {
            ZStack(alignment: .trailing) {
                Label(label, systemImage: icon)
                    .frame(maxWidth: .infinity)
                if (composeState.inProgress || composeState.progressByTimeout) && chat.chatInfo.groupInfo?.useRelays != true {
                    ProgressView()
                        .padding()
                }
            }
        }
        .frame(height: 57)
        .disabled(composeState.inProgress)
    }

    private func sendContactRequestView(_ disableSendButton: Bool, icon: String, sendRequest: @escaping () -> Void) -> some View {
        HStack (alignment: .center) {
            sendMessageView(
                disableSendButton,
                placeholder: NSLocalizedString("Add message", comment: "placeholder for sending contact request"),
                sendToConnect: sendRequest
            )
            if composeState.whitespaceOnly {
                Button(action: sendRequest) {
                    HStack {
                        Text("Connect").fontWeight(.medium)
                        Image(systemName: icon)
                    }
                }
                .padding(.horizontal, 8)
                .disabled(composeState.inProgress)
            }
        }
        .padding(.horizontal, 12)
    }

    // Spec: spec/client/compose.md#sendMessageView
    private func sendMessageView(_ disableSendButton: Bool, placeholder: String? = nil, sendToConnect: (() -> Void)? = nil) -> some View {
        ZStack(alignment: .leading) {
            SendMessageView(
                placeholder: disabledText != nil ? nil : placeholder,
                composeState: $composeState,
                selectedRange: $selectedRange,
                sendMessage: { ttl in
                    sendMessage(ttl: ttl)
                    resetLinkPreview()
                },
                sendSignedMessage: {
                    sendMessage(ttl: nil, sign: true)
                    resetLinkPreview()
                },
                sendLiveMessage: chat.chatInfo.chatType != .local ? sendLiveMessage : nil,
                updateLiveMessage: updateLiveMessage,
                cancelLiveMessage: {
                    composeState.liveMessage = nil
                    chatModel.removeLiveDummy()
                },
                sendToConnect: sendToConnect,
                hideSendButton: chat.chatInfo.nextConnect && chat.chatInfo.contact?.nextSendGrpInv != true && composeState.whitespaceOnly,
                voiceMessageAllowed: chat.chatInfo.featureEnabled(.voice),
                disableSendButton: disableSendButton,
                showEnableVoiceMessagesAlert: chat.chatInfo.showEnableVoiceMessagesAlert,
                startVoiceMessageRecording: {
                    Task {
                        await startVoiceMessageRecording()
                    }
                },
                finishVoiceMessageRecording: finishAndSendVoiceMessageRecording,
                cancelVoiceMessageRecording: {
                    cancelCurrentVoiceRecording()
                    clearState()
                },
                voiceCancelArmed: $voiceCancelArmed,
                allowVoiceMessagesToContact: allowVoiceMessagesToContact,
                timedMessageAllowed: chat.chatInfo.featureEnabled(.timedMessages),
                showSign: chat.chatInfo.groupInfo?.useRelays == true,
                onMediaAdded: { media in if !media.isEmpty { chosenMedia = media }},
                keyboardVisible: $keyboardVisible,
                keyboardHiddenDate: $keyboardHiddenDate,
                sendButtonColor: chat.chatInfo.incognito
                ? .indigo.opacity(colorScheme == .dark ? 1 : 0.7)
                : theme.colors.primary
            )
            .disabled(!chat.chatInfo.sendMsgEnabled)

            if let disabledText {
                Text(disabledText)
                    .italic()
                    .foregroundColor(theme.colors.secondary)
                    .padding(.horizontal, 12)
            }
        }
    }

    @ViewBuilder private func attachmentAndCommandsButtons() -> some View {
        let msg = composeState.message.trimmingCharacters(in: .whitespaces)
        let showAttachment = chat.chatInfo.contact?.profile.peerType != .bot || chat.chatInfo.featureEnabled(.files)
        let showCommands = chat.chatInfo.useCommands && (!showAttachment || msg.isEmpty || msg.starts(with: "/"))
        if showCommands {
            commandsButton()
        }
        if showAttachment {
            attachmentButton()
                .padding(.trailing, 3)
                .if(showCommands) { v in v.padding(.leading, 3) }
        }
        if chat.chatInfo.contact?.profile.peerType != .bot {
            locationButton()
                .padding(.trailing, 3)
        }
    }

    /// The entry for the input bar that did **not** enter the reshaped form (groups, channels, command-menu conversations, contacts awaiting acceptance).
    ///
    /// It only opens the same `PopopxLocationPickerSheet` as the 1:1 `+` panel: the send chain `popopxSendLocation` reads `chat.chatInfo.contact?.contactId`, and
    /// in a group it is nil, which lands in `.outsideDirectContact` and therefore in `.hostShouldSend`, i.e. `popopxSendPlainViaSMP` - that function takes
    /// `chatType` / `apiId` / `groupChatScope()` / `sendAsGroup` itself, so it does not need the 1:1 conditions at all.
    /// **Here it is only the entry that was missing, never the sending capability.**
    ///
    /// Hidden for a bot peer, which is the paperclip's own first condition (`peerType != .bot`): a bot cannot receive a location message, and in another client the card is only one line of plain text.
    private func locationButton() -> some View {
        Button {
            showLocationPicker = true
        } label: {
            Image(systemName: "location.fill")
                .resizable()
        }
        .disabled(!chat.chatInfo.sendMsgEnabled)
        .frame(width: 25, height: 25)
        .tint(theme.colors.primary)
        .accessibilityLabel(Text("Location"))
    }

    private func commandsButton() -> some View {
        Button {
            showCommandsMenu.toggle()
        } label: {
            Text(verbatim: "//")
                .font(.title3)
                .italic()
                .contentShape(Rectangle())
        }
        .disabled(!chat.chatInfo.sendMsgEnabled || chat.chatInfo.menuCommands.isEmpty)
        .frame(width: 25, height: 25)
        .tint(theme.colors.primary)
        .padding(.bottom, 2)
    }

    @ViewBuilder private func attachmentButton() -> some View {
        let b = Button {
            showChooseSource = true
        } label: {
            Image(systemName: "paperclip")
                .resizable()
        }
            .disabled(composeState.attachmentDisabled || !chat.chatInfo.sendMsgEnabled)
            .frame(width: 25, height: 25)
            .tint(theme.colors.primary)
        if im.secondaryIMFilter == nil,
           !chat.chatInfo.featureEnabled(.files) {
            b.disabled(true).onTapGesture {
                AlertManager.shared.showAlertMsg(
                    title: "Files and media prohibited!",
                    message: chat.chatInfo.groupInfo == nil ? nil : "Only group owners can enable files and media."
                )
            }
        } else {
            b
        }
    }

    // MARK: - [B6] `PopopxInputBar` mount (chat page bottom input bar)
    //
    //  The approach matches B5's bubbles exactly: whatever the new component can express fully is reskinned, and what it cannot express stays wholesale in the old view tree,
    //  with both sides sharing the same set of host state (`composeState`, `chosenMedia`, `audioRecorder`, `showCommandsMenu`).
    //  The old chain's `sendMessageView()` is untouched; in `attachmentAndCommandsButtons()` only `locationButton()` was added, and it shares one sheet and one send path with the new bar.
    //  and so are the quote bar `contextItemView()` and the attachment preview bar `previewView()` - they were above the input bar to begin with.

    /// Three boundaries define the reskin scope, and all of them are **functional** boundaries, not aesthetic ones:
    /// - Only active 1:1 contacts: the Cabin routing recognizes only the contactId of `.direct` (`PopopxRouteTarget`),
    ///   and `PopopxComposerContext` also requires active (`Contact.active`). Groups / channels / contacts awaiting acceptance stay in the old tree.
    /// - Chats with a command menu stay in the old tree: the only entry point for commands is `commandsButton()` in the old tree (the "//" key),
    ///   and `CommandsMenuView` still relies on `selectedRange` to insert a command at the cursor, while `TextField` does not write the cursor back.
    /// - Group @mentions are the same: `GroupMentionsView` uses `selectedRange` for string splicing (`insertMention`),
    ///   so as long as groups stay in the old tree that field remains the truth.
    /// The cadence of live messages, the same value as `liveMsgInterval` in `SendMessageView.swift:13`.
    private static let popopxLiveMsgInterval: UInt64 = 3_000_000_000

    private var popopxBarEligible: Bool {
        chat.chatInfo.contact?.active == true && !chat.chatInfo.useCommands
    }

    /// The trial-expired composer lock. Placed after the connect / accept-request branches in
    /// `body` and before every composer variant, so the redemption flows keep their own rows
    /// (an expired user must still accept the one-time contact request that carries a badge
    /// gift — gating that was the round-C deadlock) while text, voice, attachments and
    /// forwarding all lose their entry point. The local notes folder never locks. The kind
    /// picks the words ("trial expired" vs "subscription expired"); the lock itself is the same.
    private var popopxExpiredKind: PopopxMembershipExpiryKind? {
        guard PopopxTrialExpiredSurfaces.locksComposer(chatType: chat.chatInfo.chatType, now: popopxMembershipTick) else {
            return nil
        }
        return PopopxTrialExpiredSurfaces.kind(now: popopxMembershipTick)
    }

    /// `ComposeState` → `PopopxComposerContext`. The input bar deliberately does not know `ComposeState`,
    /// so the host must perform this conversion step, and not one of the nine preconditions may be dropped: dropping one is the "silently loses view-once / quote / attachment" class of accident.
    private var popopxComposerContext: PopopxComposerContext {
        var ctx = PopopxComposerContext.outsideDirectContact
        if case let .direct(contact) = chat.chatInfo, contact.active {
            ctx = .directContact(contact.contactId)
            ctx.isHardwareContact = PopopxHardwareContactDirectory.contains(contact.contactId)
        }
        switch composeState.preview {
        case let .mediaPreviews(media):
            ctx.hasAttachments = !media.isEmpty
            ctx.carriesImage = !media.isEmpty && media.allSatisfy { PopopxSecureRoute.isImage($0.1) }
        case .filePreview, .voicePreview: ctx.hasAttachments = true
        case .linkPreview, .chatLinkPreview: ctx.hasLinkPreview = true
        case .noPreview: break
        }
        ctx.carriesContextItem = composeState.contextItem != .noContextItem
        ctx.hasMentions = !composeState.memberMentions.isEmpty
        ctx.isLiveMessage = composeState.liveMessage != nil
        ctx.requiresSignature = chat.chatInfo.groupInfo?.useRelays == true
        return ctx
    }

    /// Whether the send key lights up copies the condition from `SendMessageView.swift:186`-`:192` (the old send key's `.disabled`).
    /// The "draft is not empty" half is judged by the input bar itself (it also allows sending when an attachment is attached; see `PopopxComposerRouting.dispatch`).
    private func popopxSendEnabled(_ disableSendButton: Bool) -> Bool {
        chat.chatInfo.sendMsgEnabled
        && composeState.sendEnabled
        && !composeState.inProgress
        && !(composeState.voicePreview && !chat.chatInfo.featureEnabled(.voice))
        && !composeState.endLiveDisabled
        && !disableSendButton
    }

    /// A service account whose menu this device actually has: an active 1:1 with a stored `menu_config`.
    ///
    /// An eco session without a menu is deliberately not enough. `BotMenuBarView` would then render its unavailable row and spend a
    /// strip of the composer to say nothing the user can act on, and the store is the one place that knows whether a menu exists.
    /// `menus` is read directly for the reason given on `ecoStore`: not through `liveMenu(for:)`, which loads as a side effect.
    @MainActor private var popopxEcoServiceRoom: (contactId: Int64, menu: PopopxEcoMenu)? {
        guard case let .direct(contact) = chat.chatInfo, contact.active else { return nil }
        guard let menu = ecoStore.menus[contact.contactId] else { return nil }
        return (contact.contactId, menu)
    }

    /// The row above the input line: the service account's own menu, or the key that brings it back.
    ///
    /// The collapse half belongs to `BotMenuBarView` — its trailing keyboard key calls `collapse` — so this host supplies only the
    /// expand half, because a folded row has nothing of its own left on screen to carry a button. `PopopxInputBar` is untouched on
    /// purpose: its "+" cell and its pill width ledger serve the keyboard, while a service account's menu is a second row rather
    /// than a third panel competing for the same slot.
    @MainActor @ViewBuilder private var popopxEcoMenuStrip: some View {
        if let room = popopxEcoServiceRoom {
            if popopxEcoMenuFolded {
                Button {
                    PopopxHaptics.impact(.light)
                    popopxEcoMenuFolded = false
                } label: {
                    HStack(spacing: PopopxMetrics.space2XS) {
                        Image(systemName: "line.3.horizontal")
                            .font(PopopxType.sectionHeader)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                        Text(verbatim: PopopxEcoCopy.menuBarLabel)
                            .font(PopopxType.meta)
                            .foregroundStyle(PopopxPalette.labelHint)
                        Spacer(minLength: PopopxMetrics.spaceXS)
                    }
                    .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget, alignment: .leading)
                    .contentShape(Rectangle())
                }
                .buttonStyle(PopopxPressButtonStyle(feedback: nil))
                .accessibilityLabel(Text(verbatim: PopopxEcoCopy.menuBarLabel))
                .accessibilityIdentifier("popopx.botMenuBar.expand")
            } else {
                BotMenuBarView(
                    menu: room.menu,
                    contactId: room.contactId,
                    // The hop is a `Task` for the same reason the menu bar's own channel fallback hops: `onOpenURL` is a plain
                    // function type, and everything on this side of it is main-actor isolated.
                    onOpenURL: { urlString in
                        let contactId = room.contactId
                        Task { @MainActor in popopxOpenEcoH5(urlString, contactId: contactId) }
                    },
                    collapse: { popopxEcoMenuFolded = true }
                )
            }
        }
    }

    /// The menu's `open_url` path: sign against this contact's pairwise session and hand the page to the launcher. The sheet itself
    /// is mounted once at `MainTabView`'s root rather than here, because this view exists once per open chat and two live mounts
    /// would each try to present the same request. Refusions are logged by the launcher and left unannounced: `.alreadyPresenting`
    /// is a second tap on a page that is already up, and the others mean this device cannot sign at all.
    @MainActor private func popopxOpenEcoH5(_ urlString: String, contactId: Int64) {
        _ = PopopxH5Launcher.shared.open(urlString: urlString, contactId: contactId)
    }

    /// Deliberately a separate function rather than expanded in place: the chat page's `if/else` chain already sits right against Swift type checking's
    /// expression budget (B5 hit `unable to type-check in reasonable time` 5 times in `ChatView` because of it),
    /// and the opaque `some View` return type gives this branch its own budget.
    @ViewBuilder private func popopxComposerBar(disableSendButton: Bool) -> some View {
        let bar = ZStack(alignment: .leading) {
            PopopxInputBar(
                text: $composeState.message,
                focus: $popopxComposerFocused,
                context: popopxComposerContext,
                ttlSeconds: popopxTTLSeconds,
                secureTTLSeconds: popopxSecureTTLSeconds,
                isSendEnabled: popopxSendEnabled(disableSendButton),
                // The placeholder copy passes the Key itself (the English source sentence is the Key): the input bar side treats it as
                // a `LocalizedStringKey` and looks it up, so writing Chinese here again would produce a key missing in all 16 languages.
                placeholder: disabledText == nil ? "Message…" : "",
                onSend: popopxComposerSend,
                onVoiceHoldStart: popopxVoiceHoldStart,
                onVoiceHoldEnd: popopxVoiceHoldEnd,
                onPlusTap: popopxPlusAction,
                onTTLChange: { seconds in popopxTTLSeconds = seconds },
                onSecureTTLChange: { seconds in popopxSecureTTLSeconds = seconds },
                isIncognito: incognitoDefault,
                onIncognitoChange: { incognitoDefault = $0 },
                isAgentTaskRunning: popopxRunningAgentTask != nil,
                onStopAgentTask: popopxStopRunningAgentTask,
                plusActions: popopxPlusActions,
                onLiveMessage: popopxLiveMessageAllowed ? { startPopopxLiveMessage() } : nil
            )
            if let disabledText {
                Text(disabledText)
                    .italic()
                    .foregroundColor(theme.colors.secondary)
                    .padding(.horizontal, 12)
            }
        }
        // The focus now lives on the real text field (passed into `PopopxInputBar`), not on this container:
        // a `@FocusState` attached to a non-focusable `ZStack` never followed the first responder, so
        // `keyboardVisible` used to lag and the assistant could not tell whether the keyboard was up.
        .onChange(of: popopxComposerFocused) { _, focused in
            keyboardVisible = focused
            if !focused { keyboardHiddenDate = Date.now }
        }
        .onChange(of: keyboardDismissToken) { _, _ in
            popopxComposerFocused = false
        }
        bar
    }

    /// The send key's landing point: who owns the send was already decided by `PopopxComposerRouting.dispatch`; here only the two branches' side effects run.
    /// - `.routeViaMesh`: handed to module 5, which decides public network / Bluetooth / fallback queue; the draft is cleared by the input bar itself.
    /// - `.hostShouldSend`: goes through the old chain `sendMessage(ttl:)` as is, with the draft cleared at the end of `sendMessageAsync`;
    ///   view-once is a one-shot send option (the old menu re-picks it on every press), so the tier goes back to nil after sending.
    /// The paired hardware-node contact behind the open chat, if this is a hardware friend.
    private var popopxHardwareChatContactId: Int64? {
        guard let contactId = chat.chatInfo.contact?.contactId,
              PopopxHardwareContactDirectory.contains(contactId)
        else { return nil }
        return contactId
    }

    private func popopxComposerSend(_ send: PopopxComposerSend) {
        if popopxHardwareChatContactId != nil {
            // Hardware-node chats carry plain text sealed to the node over BLE: no preview, quote or tier.
            guard PopopxMembershipGate.shared.allows(.sendMessage) else { return }
            guard !composeState.inProgress else { return }
            composeState.inProgress = true
            let text = send.text
            Task {
                defer { composeState.inProgress = false }
                if await popopxSendPlainViaSMP(text, ttl: nil) {
                    await MainActor.run {
                        clearState()
                        resetLinkPreview()
                    }
                }
            }
            return
        }
        if let secureTTL = send.secureTTLSeconds {
            // The top-secret branch does not go through the switch below: `send.dispatch` is **a conclusion computed from the plaintext**,
            // while what actually has to go out is the ciphertext line, and the decision table must receive the bytes that will finally be on the wire.
            // So here the plaintext is handed to the payload layer to be recast (`PopopxSecurePayload.make`), then the channel is decided again against the ciphertext
            // - the same shape as `popopxSendLocation`: that one also carries its own text and recomputes dispatch itself.
            //
            // The route is read here and not at arming time: a draft can gain or lose its photo after the tier was armed,
            // and the decision table must see the draft that is really being sent, not the one the switch saw.
            switch PopopxSecureRoute.route(
                preview: composeState.preview,
                secureTTL: secureTTL,
                flags: popopxSecureFlags
            ) {
            case .secureText:
                // This branch is the one composer path that never entered `sendMessageAsync`, so
                // nothing claimed the composer for it: two quick taps sealed the same draft twice.
                // The claim is synchronous and the defer releases it on every exit, sealed or not.
                guard !composeState.inProgress else { return }
                // Membership gate before the claim: a blocked send must not leave the composer
                // claimed, and the paywall page (raised by `allows`) replaces the send entirely.
                guard PopopxMembershipGate.shared.allows(.sendMessage) else { return }
                composeState.inProgress = true
                Task {
                    defer { composeState.inProgress = false }
                    // The re-read inside `popopxSendSecure` would otherwise see the claim taken just
                    // above (`isSending`) and refuse every top-secret text send as `.draftInProgress`.
                    // `ownSendClaim` tells it that this one bit is the caller's own, not a competing draft.
                    await popopxSendSecure(
                        plaintext: send.text,
                        smpTTLSeconds: send.ttlSeconds,
                        secureTTLSeconds: secureTTL,
                        ownSendClaim: true
                    )
                }
            case .secureImage:
                popopxSendSecureImage(smpTTLSeconds: send.ttlSeconds, secureTTLSeconds: secureTTL)
            case let .refused(refusal):
                popopxSecureBlocked(refusal)
            }
            return
        }
        switch send.dispatch {
        case let .routeViaMesh(message):
            guard PopopxMembershipGate.shared.allows(.sendMessage) else { return }
            Task {
                await PopopxOptimisticOutbound.send(message)
                await MainActor.run { clearCurrentDraft() }
            }
        case .hostShouldSend:
            guard PopopxMembershipGate.shared.allows(.sendMessage) else { return }
            popopxTTLSeconds = nil
            sendMessage(ttl: send.ttlSeconds)
            resetLinkPreview()
        case .ignoreEmptyDraft:
            break
        }
    }

    /// The bar owns the gesture, the flow owns the recorder. A second press while the permission
    /// sheet is up must not open a second recorder (`startingRecording` / `starting`).
    private func popopxVoiceHoldStart() {
        if popopxHardwareChatContactId != nil { return }
        guard !startingRecording else { return }
        if voiceFlow.isRecording { return }
        Task { await startVoiceMessageRecording() }
    }

    /// A cancel slide throws the take away; a tap leaves the control bar in charge;
    /// any other release sends — including a release that lands before the async
    /// start has finished, which the flow applies once the capture exists.
    private func popopxVoiceHoldEnd(cancelled: Bool, isTap: Bool = false) {
        if cancelled {
            cancelCurrentVoiceRecording()
            clearState()
            return
        }
        if isTap { return }
        voiceFlow.finishAndSend()
    }

    /// The newest live card in this chat, unless the user already signed a stop for it. The
    /// composer only needs the boolean; the id and contact are read again when the stop is sent.
    private var popopxRunningAgentTask: PopopxAgentTask? {
        guard let task = PopopxAgentTaskScan.latestTask(in: chat),
              task.status == .running
        else { return nil }
        let recorded = PopopxAgentReceiptJournal.record(forTaskId: task.taskId)
        if recorded == "cancel" && task.taskId != popopxStopAckTaskId { return nil }
        return task
    }

    /// One signed `cancel` through the same responder as approve/deny. Delivery is best effort:
    /// an old node ignores the unknown decision, and the card's own `cancelled` update is what
    /// finally clears the stop key.
    private func popopxStopRunningAgentTask() {
        guard let task = popopxRunningAgentTask,
              let contactId = chat.chatInfo.contact?.contactId
        else { return }
        Task { @MainActor in
            let delivered = await PopopxAgentReceiptResponder.send(
                taskId: task.taskId, decision: .cancel, choiceId: "", toContactId: contactId
            )
            if delivered {
                PopopxAgentReceiptJournal.record(
                    PopopxAgentReceiptJournal.line(decision: .cancel, choiceId: ""),
                    forTaskId: task.taskId
                )
                popopxStopAckTaskId = task.taskId
                try? await Task.sleep(for: .seconds(1.2))
                if popopxStopAckTaskId == task.taskId { popopxStopAckTaskId = nil }
            }
        }
    }

    /// The cells the "+" panel can really use in the current chat. The criterion has a single source: `popopxPacketDestination`.
    /// The reason for filtering rather than drawing them and blocking afterwards - see the comment on `PopopxInputBar.plusActions`.
    private var popopxPlusActions: [PopopxPlusAction] {
        if popopxHardwareChatContactId != nil { return [] }
        return PopopxPlusAction.allCases.filter { action in
            switch action {
            case .redPacket: popopxPacketDestination != nil && chat.chatInfo.sendMsgEnabled
            // The gift card's redemption receipt has only one destination, `PopopxCommerceTarget.contact` (the router has no group branch),
            // so this cell appears only in one-to-one chats; in a group, if you want the badge, have the peer copy their code over to the other side, or go straight to Me - Redemption code.
            case .giftCard, .creditsGiftCard: chat.chatInfo.contact != nil && chat.chatInfo.sendMsgEnabled
            // A negotiation needs exactly one counterpart to sign with; in a group or channel the
            // receipt would have no single destination, so the cell is not offered there.
            case .schedule: chat.chatInfo.contact != nil && chat.chatInfo.sendMsgEnabled
            case .photo, .camera, .file, .location, .secure, .personalProfile: true
            }
        }
    }

    /// Red packet destination: **1:1 one-to-one chats only**. The criterion has a single source, and the cell in `popopxPlusActions` filters by it.
    ///
    /// Ruling record (2026-11-19): no red packets in groups. One red packet in a group gets "opened" separately by N people,
    /// and this layer has no server-side ledger - de-duplication exists only in **each device's own** transaction log
    /// (`PopopxCreditsManager.claimRedPacket` keeps one copy per packetId, `recordClaim` books per member),
    /// so with concurrent opens more can land at worst. A one-to-one chat has no such shape: only one device can open it, and the receipt only returns its own copy.
    /// Channels, private notes, connecting and requests - these four kinds of chat also return nil (the last three have no counterpart person at all).
    private var popopxPacketDestination: PopopxPacketDestination? {
        if let contact = chat.chatInfo.contact {
            return .contact(id: contact.contactId, name: contact.displayName)
        }
        return nil
    }

    /// Each cell of the "+" panel wires back into an existing chain: album / camera / file are the three switches `showMediaPicker` / `showTakePhoto` /
    /// `showFileImporter`; location and personal profile each open a confirmation Sheet, and the top-secret cell only flips the arm switch.
    /// The disable condition copies `attachmentButton()`: no opening when there is already an attachment or during edit / forward / live / report, and the same notice is given when this chat forbids files.
    /// Red packet and gift card are the last two branches: they do not share that gate - the cells themselves appear only in chats that have a destination (`popopxPlusActions`),
    /// so the `guard` in those two places is slack kept for "the chat changed between filtering the cells and the press": better not to send than to send a red packet into a chat with no destination.
    private func commerceSent(itemId: ChatItem.ID, target: PopopxCommerceTarget) {
        pendingCommerceItemId = itemId
        pendingCommerceTarget = target
        packetDestination = nil
        showGiftCardSheet = false
        showCreditsGiftSheet = false
    }

    private func finishCommerceSheetDismiss() {
        giftCardContactId = nil
        guard let itemId = pendingCommerceItemId, let target = pendingCommerceTarget else { return }
        pendingCommerceItemId = nil
        pendingCommerceTarget = nil
        if commerceTarget(target, matches: chat.chatInfo) {
            scrollToItemId = itemId
        } else {
            switch target {
            case let .contact(contactId):
                if let targetChat = chatModel.getContactChat(contactId) {
                    im.loadOpenChatNoWait(targetChat.id, itemId)
                } else {
                    scrollToItemId = itemId
                }
            case let .group(groupId):
                if let targetChat = chatModel.getGroupChat(groupId) {
                    im.loadOpenChatNoWait(targetChat.id, itemId)
                } else {
                    scrollToItemId = itemId
                }
            }
        }
    }

    private func commerceTarget(_ target: PopopxCommerceTarget, matches info: ChatInfo) -> Bool {
        switch target {
        case let .contact(contactId):
            return info.contact?.contactId == contactId
        case let .group(groupId):
            return info.groupInfo?.groupId == groupId
        }
    }

    private func popopxPlusAction(_ action: PopopxPlusAction) {
        if popopxHardwareChatContactId != nil { return }
        switch action {
        case .location:
            // Location is not one chain with album / camera / file: on the wire it is just one plain text line, so the group's "disable files and media"
            // restriction should not block it; but an edit / forward / live / report draft, or one with an attachment attached, would make this standalone message and the draft
            // say different things (what goes out is the location, what stays in the box is still the draft), so it reuses the ready-made gate from the old chain.
            if composeState.attachmentDisabled {
                AlertManager.shared.showAlertMsg(
                    title: "Cannot send a location right now",
                    message: "A location message cannot be added while the draft is being rewritten, forwarded, recorded as a live message or already has an attachment."
                )
            } else if !chat.chatInfo.sendMsgEnabled {
                AlertManager.shared.showAlertMsg(title: "Chat not ready", message: "This chat does not allow sending messages right now.")
            } else {
                showLocationPicker = true
            }
        case .personalProfile:
            // The same gate as `.location`: on the wire a profile is first one index text line, and the media originals each become their own lines afterwards,
            // so the "disable files and media in groups" restriction (the `.photo/.camera/.file` branch) should not block it -
            // but an edit / forward / live / report draft, or one with an attachment attached, would make the profile and the draft say different things, so it is still blocked.
            if composeState.attachmentDisabled {
                AlertManager.shared.showAlertMsg(
                    title: "Cannot send your profile right now",
                    message: "A separate profile card cannot be sent while the draft is being rewritten, forwarded, recorded as a live message or already has an attachment."
                )
            } else if !chat.chatInfo.sendMsgEnabled {
                AlertManager.shared.showAlertMsg(title: "Chat not ready", message: "This chat does not allow sending messages right now.")
            } else {
                showProfileSendSheet = true
            }
        case .secure:
            // The cell in the "+" panel is an **arm switch**, not a picker: it only flips the host's truth cell, and the input bar keeps no copy.
            // The refusal here just says it in human words up front; the real gate is inside `popopxSendSecure`,
            // because the checkbox on that panel writes through another path, and blocking it here would not hold.
            //
            // The guard is the tier's own table (`PopopxSecureRoute`), not the shared `attachmentDisabled`: that one forbids
            // every attachment because its other callers rely on the stricter meaning, while this tier now carries photos.
            if let refusal = popopxSecureRefusal {
                AlertManager.shared.showAlertMsg(
                    title: "Cannot send a secure message right now",
                    message: "\(refusal.message)"
                )
            } else if !chat.chatInfo.sendMsgEnabled {
                AlertManager.shared.showAlertMsg(title: "Chat not ready", message: "This chat does not allow sending messages right now.")
            } else {
                PopopxHaptics.impact(.light)
                popopxSecureTTLSeconds = popopxSecureTTLSeconds == nil
                    ? PopopxSecureCopy.defaultTTLSeconds
                    : nil
            }
        case .redPacket:
            // The panel already filtered this cell per chat (`popopxPlusActions`), so reaching here means the destination must exist;
            // this branch only backs the extremely narrow window of "the chat turned into one that cannot send messages while the panel was open" - better not to send than to send into a chat with no destination.
            guard let destination = popopxPacketDestination else { return }
            packetDestination = destination
        case .giftCard:
            guard let contactId = chat.chatInfo.contact?.contactId else { return }
            giftCardContactId = contactId
            showGiftCardSheet = true
        case .creditsGiftCard:
            // Same snapshot rule as the badge card above: the credits page opens on its gift segment, and the card face it presents
            // decides whether to draw "send in this conversation" from this id alone.
            guard let contactId = chat.chatInfo.contact?.contactId else { return }
            giftCardContactId = contactId
            showCreditsGiftSheet = true
        case .schedule:
            // The cell is filtered to direct chats already; this branch only backs the narrow
            // window where the chat changed while the panel was open.
            if composeState.attachmentDisabled {
                AlertManager.shared.showAlertMsg(
                    title: "Cannot propose a time right now",
                    message: "A schedule card cannot be sent while the draft is being rewritten, forwarded, recorded as a live message or already has an attachment."
                )
            } else if !chat.chatInfo.sendMsgEnabled {
                AlertManager.shared.showAlertMsg(title: "Chat not ready", message: "This chat does not allow sending messages right now.")
            } else if chat.chatInfo.contact != nil {
                showScheduleSheet = true
            }
        case .photo, .camera, .file:
            if im.secondaryIMFilter == nil, !chat.chatInfo.featureEnabled(.files) {
                AlertManager.shared.showAlertMsg(
                    title: "Files and media prohibited!",
                    message: chat.chatInfo.groupInfo == nil ? nil : "Only group owners can enable files and media."
                )
            } else if !composeState.attachmentDisabled, chat.chatInfo.sendMsgEnabled {
                switch action {
                case .photo: showMediaPicker = true
                case .camera: showTakePhoto = true
                case .file: showFileImporter = true
                // These cells are unreachable in the `.photo/.camera/.file` branch: the outer switch has already split them off.
                // Writing `break` instead of deleting them keeps this switch exhaustive - when a new cell is added
                // this fails to compile, which reminds you that both places need changing.
                case .location, .secure, .personalProfile, .redPacket, .giftCard, .creditsGiftCard, .schedule: break
                }
            }
        }
    }

    /// The destination of "Send location". On the wire a location is just one plain text line, so it shares **the same decision table** with ordinary text in the input bar
    /// (`PopopxComposerRouting.dispatch`): already bound + radio on + a neighbour reachable means hand it to module 5, otherwise it goes back to the host's SMP.
    /// So the decision table needs no new cell for location - what it judges is "does this message carry anything the routing cannot carry", and location has none of that.
    ///
    /// Deliberately bypasses `sendMessageAsync`: that chain sends the draft along with it (the six branches of `composeState.preview`) and at the end also
    /// calls `clearState`, wiping the user's unfinished draft and link preview. A location is a standalone message, so the draft should stay exactly as it is.
    ///
    /// Likewise it does not enter `checkComposeLinksAsync`: `popopx://loc` and one-time invite links share the same scheme,
    /// and being treated as a connection link would turn a location message into adding a friend (`PopopxLocation.swift:17`-`:21`).
    @MainActor private func popopxSendLocation(_ payload: PopopxLocationPayload) async {
        // This chain bypasses `sendMessageAsync`, so it carries the membership gate itself; both
        // branches below (mesh and SMP) are a communication the membership covers.
        guard PopopxMembershipGate.shared.allows(.sendMessage) else { return }
        let contactId = chat.chatInfo.contact?.contactId
        // This message's only precondition is "a direct chat contact": the attachment, quote, @mention and live hanging in the draft do not belong to it,
        // and counting them in would make an already-picked location bypass Bluetooth just because the box holds an image. View-once is a real tier and still takes part in the decision.
        let context: PopopxComposerContext
        if let contactId {
            context = .directContact(contactId)
        } else {
            context = .outsideDirectContact
        }
        let eligibility = await PopopxInputBarModel.resolveFromRuntime(contactId: contactId)
        switch PopopxComposerRouting.dispatch(
            text: payload.messageContent,
            context: context,
            eligibility: eligibility,
            ttlSeconds: popopxTTLSeconds
        ) {
        case let .routeViaMesh(message):
            await PopopxOptimisticOutbound.send(message)
        case .hostShouldSend:
            // The tier is one-shot as in the old chain: it goes back to nil after sending, and the next message returns to "not view-once".
            let ttl = popopxTTLSeconds
            popopxTTLSeconds = nil
            await popopxSendPlainViaSMP(payload.messageContent, ttl: ttl)
        case .ignoreEmptyDraft:
            break
        }
    }

    /// The destination of "Send personal profile". Unlike the two branches above, this one **does not decide the channel in this file**: one profile simultaneously drags along one
    /// index text line and N media originals, the originals can never go over Bluetooth (the decision table's `.richContent`), and downgrading to plain text is a product
    /// requirement too - the ordering of the two things (the index lands on the public network first, the originals queue behind, and offline the whole thing goes through a Cabin projection) belongs to the sender,
    /// and putting it here would make `ComposeView` a second source of truth. So this function only does three things: hand it over, tell the user the conclusion,
    /// and clear that live dummy (the criterion copies `popopxSendPlainViaSMP`, only after genuine public-network delivery).
    ///
    /// It likewise does not enter `checkComposeLinksAsync` and does not go through `sendMessageAsync`: both reasons are exactly the same as the location one's
    /// (`popopx://profile` shares its scheme with one-time invite links; the draft must stay in the box untouched).
    @MainActor private func popopxSendProfile(_ manifest: PopopxProfileManifest) async {
        // Same reason as the location chain above: no `sendMessageAsync`, so the gate is here.
        guard PopopxMembershipGate.shared.allows(.sendMessage) else { return }
        let outcome = await ProfileAutoSender.shared.send(manifest, to: chat)
        switch outcome {
        case let .sentFullMedia(indexSent, mediaQueued):
            if indexSent { chatModel.removeLiveDummy(animated: false) }
            logger.notice("POPOPX profile: manual local send went over the public network (\(mediaQueued, privacy: .public) media items queued)")
        case let .sentMeshTextOnly(omitted):
            logger.notice("POPOPX profile: manual local send went over the offline mesh as text only (\(omitted, privacy: .public) media items omitted)")
        case let .refused(refusal):
            PopopxHaptics.notice(.warning)
            AlertManager.shared.showAlertMsg(
                title: "Cannot send your profile",
                // Interpolation rather than passing it directly: `showAlertMsg` takes a `LocalizedStringKey` (ContentView.swift:559),
                // so a refusal reason only computed at runtime can only land through interpolation.
                message: "\(refusal.explanation ?? refusal.description)"
            )
        case let .failed(reason):
            PopopxHaptics.notice(.error)
            AlertManager.shared.showAlertMsg(title: "Sending failed", message: "\(reason)")
        }
    }

    /// The branch back to the host copies the nested `send(_ msgs:)` inside `sendMessageAsync`: `apiSendMessages` +
    /// `removeLiveDummy` + `addChatItem`, not one more - neither location nor top-secret has a file to reclaim, and the failure notice is also
    /// popped by `apiSendMessages` on its own side (`POPOPXAPI.swift:640`), so no second layer is stacked here.
    ///
    /// The name changed from `...LocationViaSMP` to `...PlainViaSMP`: this chain is responsible for "one plain text line on the wire",
    /// location is its first user and the top-secret payload is the second (those two text lines are completely isomorphic in shape, see
    /// `PopopxSecurePayload.swift:9`-`:14`). Keeping the Location name would make the next person copy it all over again.
    @discardableResult
    private func popopxSendPlainViaSMP(_ text: String, ttl: Int?) async -> Bool {
        guard let chatItems = await apiSendMessages(
            type: chat.chatInfo.chatType,
            id: chat.chatInfo.apiId,
            scope: chat.chatInfo.groupChatScope(),
            sendAsGroup: chat.chatInfo.sendAsGroup,
            live: false,
            ttl: ttl,
            sign: false,
            composedMessages: [ComposedMessage(msgContent: .text(text))]
        ) else { return false }
        await MainActor.run {
            chatModel.removeLiveDummy(animated: false)
            for chatItem in chatItems {
                chatModel.addChatItem(chat.chatInfo, chatItem)
            }
        }
        return true
    }

    /// The destination of "Send top-secret message". Minting the payload comes **before any decision**: the decision table, SMP and the Bluetooth relay queue all receive
    /// nothing but the ciphertext line (`payload.messageContent`). Letting plaintext pass through any one of those stations means "never expose plaintext in the list"
    /// is already broken on the send side.
    ///
    /// As with location it **does not go through** `sendMessageAsync`: that chain would send the draft out together with the link preview and the quote,
    /// and also `clearState` at the end; and `popopx://sec` shares its scheme with one-time invite links, so entering
    /// `checkComposeLinksAsync` means adding a friend by mistake (`PopopxSecurePayload.swift:37`-`:41`).
    ///
    /// But top-secret **must** differ from location in one place: location's content comes from the map picker, while top-secret's plaintext sits right in the input box,
    /// so it must be cleared once the send succeeds - see `popopxAfterSecureSend()`.
    @MainActor private func popopxSendSecure(
        plaintext: String,
        smpTTLSeconds: Int?,
        secureTTLSeconds: Int,
        ownSendClaim: Bool = false
    ) async {
        // The gate is here, not in the "+" panel cell: the checkbox on that panel writes through another path,
        // and blocking only the button would leave the silent failure of "can arm, cannot send, and no reason given".
        // The route is re-read for the same reason it is read at all: between arming and this line the draft can change.
        // `ownSendClaim` drops the single `isSending` bit the caller's synchronous claim set: without it this
        // re-read reads that claim back as a competing draft and refuses every top-secret text send.
        switch PopopxSecureRoute.route(
            preview: composeState.preview,
            secureTTL: secureTTLSeconds,
            flags: popopxSecureFlags.ignoringOwnSendClaim(ownSendClaim)
        ) {
        case .secureText:
            break
        case .secureImage:
            // The caller picks the photo branch; sealing text over a photo draft would send something other than what is on screen.
            return
        case let .refused(refusal):
            popopxSecureBlocked(refusal)
            return
        }
        guard chat.chatInfo.sendMsgEnabled else {
            AlertManager.shared.showAlertMsg(title: "Chat not ready", message: "This chat does not allow sending messages right now.")
            return
        }
        let payload: PopopxSecurePayload
        do {
            payload = try PopopxSecurePayload.make(plaintext: plaintext, ttlSeconds: secureTTLSeconds)
        } catch let error as PopopxSecureError {
            // This sentence goes through `Text(verbatim:)` instead of `showAlertMsg`: the latter's parameter is a `LocalizedStringKey`
            // (ContentView.swift:559), a String assembled at runtime simply cannot convert, and it carries a byte count, so
            // treating it as a format string to look up the localization table hands the wording over to luck.
            AlertManager.shared.showAlert(
                Alert(title: Text(NSLocalizedString("Secure message not sent", comment: "")),
                      message: Text(verbatim: Self.popopxSecureSendReason(error)))
            )
            return
        } catch {
            AlertManager.shared.showAlertMsg(
                title: "Secure message not sent",
                message: "Sealing failed on this device; not one byte of this content left it."
            )
            return
        }

        let contactId = chat.chatInfo.contact?.contactId
        // The same judgement as the location one: this message's only precondition is "a direct chat contact", and the attachment/quote/live hanging in the box do not belong to it.
        // View-once (the SMP tier) is a real tier and still takes part in the decision.
        let context: PopopxComposerContext
        if let contactId {
            context = .directContact(contactId)
        } else {
            context = .outsideDirectContact
        }
        let eligibility = await PopopxInputBarModel.resolveFromRuntime(contactId: contactId)
        switch PopopxComposerRouting.dispatch(
            text: payload.messageContent,
            context: context,
            eligibility: eligibility,
            ttlSeconds: smpTTLSeconds
        ) {
        case let .routeViaMesh(message):
            await PopopxOptimisticOutbound.send(message)
            popopxAfterSecureSend()
        case .hostShouldSend:
            // The draft is cleared only when it really went out: when `apiSendMessages` returns nil it has already popped its own notice,
            // and clearing the plaintext then would make the user lose a message for nothing.
            if await popopxSendPlainViaSMP(payload.messageContent, ttl: smpTTLSeconds) {
                popopxAfterSecureSend()
            }
        case .ignoreEmptyDraft:
            break
        }
    }

    /// The wrap-up after a successful top-secret send. The three things each have their own reason:
    /// 1. **Clear the draft**: the plaintext the user typed is still in `composeState.message`, and not clearing it means this message
    ///    stays on the sender's own screen permanently - the only "send side" plaintext residue in the whole feature.
    /// 2. **Turn off the link preview**: `composeState.preview` is the plaintext's second way of being stored (it copies exactly this draft's text).
    /// 3. **Both tiers back to nil**: top-secret and view-once are both "one send, one choice", the same semantics as the old send key menu;
    ///    leaving a tier set would make the next ordinary message be mislabelled as top-secret, and that is worse than the other way round.
    private func popopxAfterSecureSend() {
        composeState.message = ""
        clearCurrentDraft()
        resetLinkPreview()
        popopxSecureTTLSeconds = nil
        popopxTTLSeconds = nil
    }

    /// The photo branch of an armed top-secret send. It is the ordinary photo chain on purpose: `sendMessageAsync`
    /// → `popopxCompressedUploads` → `PopopxMediaEngine` re-encode (the encode writes no metadata dictionary, so
    /// EXIF/GPS/camera entries never reach the wire) → encrypted attachment, with the tier's own duration as the TTL
    /// so the photo also leaves the server after it. Unlike the text branch this one does clear the draft, because
    /// `clearState` inside `sendMessageAsync` is exactly what releases the picked media; only the two tier choices are
    /// cleared here, and only after a message really went out.
    ///
    /// Both tiers can be armed at once, and the old body dropped `send.ttlSeconds` on this branch: the burn duration
    /// the user chose never reached the wire (the photo left the server on the secure dwell instead), and the burn
    /// toggle was cleared even when the send failed, so a retry went out without the armed burn promise. The TTL on
    /// the wire is now the combination rule `PopopxSecureRoute.imageTTLSeconds`, and both toggles clear only on
    /// success - the same one-send-one-choice rule as `popopxAfterSecureSend`.
    private func popopxSendSecureImage(smpTTLSeconds: Int?, secureTTLSeconds: Int) {
        // Same synchronous claim as `sendMessage`: the photo that goes out is the picker's current
        // media, and a second tap before `sendMessageAsync` runs would seal and send it again.
        guard !composeState.inProgress else { return }
        guard PopopxMembershipGate.shared.allows(.sendMessage) else { return }
        composeState.inProgress = true
        Task {
            let sent = await sendMessageAsync(
                nil,
                live: false,
                ttl: PopopxSecureRoute.imageTTLSeconds(smpTTL: smpTTLSeconds, secureTTL: secureTTLSeconds)
            )
            if sent != nil {
                popopxSecureTTLSeconds = nil
                popopxTTLSeconds = nil
            }
        }
    }

    /// The refusal shown when the tier cannot carry the current draft, from both the arming cell and the send path.
    /// `showAlertMsg` takes a `LocalizedStringKey` (ContentView.swift:559), so a sentence that only exists at runtime
    /// can only land through interpolation - the same reason `popopxSendProfile` interpolates its refusal.
    private func popopxSecureBlocked(_ refusal: PopopxSecureRouteRefusal) {
        AlertManager.shared.showAlertMsg(
            title: "Cannot send a secure message right now",
            message: "\(refusal.message)"
        )
    }

    /// The refusal the arming cell shows, or nil when arming would succeed. The question it asks the table is
    /// "would the tier help this draft at all", so any non-nil duration stands in for the one the toggle will set.
    private var popopxSecureRefusal: PopopxSecureRouteRefusal? {
        if case let .refused(reason) = PopopxSecureRoute.route(
            preview: composeState.preview,
            secureTTL: PopopxSecureCopy.defaultTTLSeconds,
            flags: popopxSecureFlags
        ) { return reason }
        return nil
    }

    /// `ComposeState` → `PopopxSecureRoute.Flags`: the five draft states the old shared guard folded into
    /// `attachmentDisabled`, named once so the arming cell and the send path read the same five.
    private var popopxSecureFlags: PopopxSecureRoute.Flags {
        PopopxSecureRoute.Flags(
            isEditing: composeState.editing,
            isForwarding: composeState.forwarding,
            isLive: composeState.liveMessage != nil,
            isSending: composeState.inProgress,
            isReporting: composeState.reporting
        )
    }

    /// Turns payload-layer errors into a human sentence. This only maps, it adds no new judgement: the length-limit number is taken from the contract side,
    /// so that this notice and `maximumPlainBytes` do not grow into two versions.
    private static func popopxSecureSendReason(_ error: PopopxSecureError) -> String {
        switch error {
        case .emptyPlaintext:
            return NSLocalizedString("The content is empty.", comment: "")
        case let .plaintextTooLong(bytes):
            return String(format: NSLocalizedString("Secure messages are at most %1$lld KiB; this one is %2$lld bytes.", comment: ""), PopopxSecurePayload.maximumPlainBytes / 1024, bytes)
        case .sealingFailed:
            return NSLocalizedString("Sealing failed on this device; not one byte of this content left it.", comment: "")
        case .unusablePlaintext, .wrongKeyLength, .wrongSealedLength, .decryptionFailed:
            // These three can only appear when the receiving side can decode them, and the send side never reaches them; they are written out to keep this switch exhaustive,
            // and so that if someone later calls `open()` on this path, it will not fall into the vague `default` sentence.
            return NSLocalizedString("The payload was not usable, so nothing was sent.", comment: "")
        case .authenticationFailed, .biometricsUnavailable, .screenIsCaptured:
            return NSLocalizedString("This device does not allow opening secure messages right now.", comment: "")
        }
    }

    /// Same reach as the old chain: the send key's long-press menu when there is a draft, and
    /// the bolt key beside the mic when the draft is empty (`SendMessageView.swift:194`-`:241`).
    /// Never a context menu on the whole bar — that stole every long press in the composer
    /// (including the mic's hold-to-record) and popped up over the "+" panel.
    private var popopxLiveMessageAllowed: Bool {
        composeState.liveMessage == nil
        && !composeState.editing
        && composeState.contextItem == .noContextItem
        && !composeState.voicePreview
        && !composeState.manyMediaPreviews
        && chat.chatInfo.chatType != .local
    }

    /// The same chain as `SendMessageView.startLiveMessage`: send one live message first, then `updateLiveMessage` on the same cadence.
    /// The cadence constant `liveMsgInterval` is a file-level `private let` in `SendMessageView.swift:13`, so it cannot be imported,
    /// and the same 3 seconds is hard-coded here; the pop-once-only reminder uses that same UserDefaults key, it is not a second switch.
    /// The old key's pulse animation (`sendButtonSize` / `sendButtonOpacity`) is the old send key's own skin and does not come along.
    private func startPopopxLiveMessage() {
        func start() {
            Task {
                await sendLiveMessage()
                _ = try? await Task.sleep(nanoseconds: Self.popopxLiveMsgInterval)
                while composeState.liveMessage != nil {
                    await updateLiveMessage()
                    _ = try? await Task.sleep(nanoseconds: Self.popopxLiveMsgInterval)
                }
            }
        }
        if liveMessageAlertShown {
            start()
        } else {
            AlertManager.shared.showAlert(Alert(
                title: Text("Live message!"),
                message: Text("Send a live message - it will update for the recipient(s) as you type it"),
                primaryButton: .default(Text("Send")) {
                    liveMessageAlertShown = true
                    start()
                },
                secondaryButton: .cancel()
            ))
        }
    }

    private func sendMemberContactInvitation() {
        guard PopopxMembershipGate.shared.allows(.connect) else { return }
        Task {
            do {
                await MainActor.run { hideKeyboard() }
                if let mc = connectCheckLinkPreview() {
                    await sending()
                    let contact = try await apiSendMemberContactInvitation(chat.chatInfo.apiId, mc)
                    await MainActor.run {
                        self.chatModel.updateContact(contact)
                        clearState()
                    }
                } else {
                    AlertManager.shared.showAlertMsg(title: "Empty message!")
                }
            } catch {
                await MainActor.run { composeState.inProgress = false }
                logger.error("ChatView.sendMemberContactInvitation error: \(error.localizedDescription)")
                AlertManager.shared.showAlertMsg(title: "Error sending member contact invitation", message: "Error: \(responseError(error))")
            }
        }
    }

    private func sendConnectPreparedContactRequest() {
        hideKeyboard()
        let empty = composeState.whitespaceOnly
        AlertManager.shared.showAlert(Alert(
            title: Text("Send contact request?"),
            message: Text("You will be able to send messages **only after your request is accepted**."),
            primaryButton: .default(
                Text(empty ? "Send request without message" : "Send request"),
                action: sendConnectPreparedContact
            ),
            secondaryButton:
                empty
                ? .cancel(Text("Add message"), action: hideKeyboard)
                : .cancel()
        ))
    }

    private func sendConnectPreparedContact() {
        guard PopopxMembershipGate.shared.allows(.connect) else { return }
        // Claim synchronously so a double tap before the Task body runs cannot issue a second connect.
        guard !composeState.inProgress else { return }
        if let contact = chat.chatInfo.contact, popopxContactIsAlreadyConnected(contact) {
            chatModel.updateContact(contact)
            clearState()
            return
        }
        composeState.inProgress = true
        Task {
            await MainActor.run { hideKeyboard() }
            await sending()
            let mc = connectCheckLinkPreview()
            let incognito = chat.chatInfo.profileChangeProhibited ? chat.chatInfo.incognito : incognitoDefault
            if let contact = await apiConnectPreparedContact(contactId: chat.chatInfo.apiId, incognito: incognito, msg: mc) {
                await MainActor.run {
                    self.chatModel.updateContact(contact)
                    clearState()
                }
            } else {
                await MainActor.run { composeState.inProgress = false }
            }
        }
    }

    private func connectPreparedGroup() {
        guard PopopxMembershipGate.shared.allows(.connect) else { return }
        guard !composeState.inProgress else { return }
        composeState.inProgress = true
        Task {
            await MainActor.run { hideKeyboard() }
            await sending()
            let mc = connectCheckLinkPreview()
            let incognito = chat.chatInfo.profileChangeProhibited ? chat.chatInfo.incognito : incognitoDefault
            if let (groupInfo, relayResults) = await apiConnectPreparedGroup(groupId: chat.chatInfo.apiId, incognito: incognito, msg: mc) {
                await MainActor.run {
                    self.chatModel.updateGroup(groupInfo)
                    self.chatModel.channelRelayHostnames.removeValue(forKey: groupInfo.groupId)
                    self.chatModel.groupMembers = relayResults.map { GMember($0.relayMember) }
                    self.chatModel.populateGroupMembersIndexes()
                    clearState()
                }
            } else {
                await MainActor.run { composeState.inProgress = false }
            }
        }
    }

    @inline(__always)
    private func connectCheckLinkPreview() -> MsgContent? {
        let msgText = composeState.message.trimmingCharacters(in: .whitespacesAndNewlines)
        return msgText.isEmpty ? nil : checkLinkPreview_(msgText)
    }

    @inline(__always)
    private func checkLinkPreview() -> MsgContent {
        checkLinkPreview_(composeState.message.trimmingCharacters(in: .whitespacesAndNewlines))
    }

    private func checkLinkPreview_(_ msgText: String) -> MsgContent {
        switch (composeState.preview) {
        case let .linkPreview(linkPreview: linkPreview):
            if let parsedMsg = parsePOPOPXMarkdown(msgText),
               let url = getMessageLinks(parsedMsg).url,
               let linkPreview = linkPreview,
               url == linkPreview.uri {
                return .link(text: msgText, preview: linkPreview)
            } else {
                return .text(msgText)
            }
        default:
            return .text(msgText)
        }
    }

    // Spec: spec/client/compose.md#addMediaContent
    private func addMediaContent(_ content: UploadContent) async {
        if let img = await content.imagePreview() {
            var newMedia: [(String, UploadContent?)] = []
            if case var .mediaPreviews(media) = composeState.preview {
                media.append((img, content))
                newMedia = media
            } else {
                newMedia = [(img, content)]
            }
            await MainActor.run {
                composeState = composeState.copy(preview: .mediaPreviews(mediaPreviews: newMedia))
            }
        }
    }

    // When error occurs while converting video, remove media preview
    private func finishedPreprocessingMediaContent() {
        if case let .mediaPreviews(media) = composeState.preview, media.isEmpty {
            DispatchQueue.main.async {
                composeState = composeState.copy(preview: .noPreview)
            }
        }
    }

    // no badge is presented in incognito chats, so it does not raise the limit there
    private var sendIncognito: Bool {
        chat.chatInfo.profileChangeProhibited ? chat.chatInfo.incognito : incognitoDefault
    }

    private var sendProfile: LocalProfile? { sendIncognito ? nil : chatModel.currentUser?.profile }

    private var maxFileSize: Int64 { getMaxFileSize(.xftp, sendProfile) }

    /// Member count for the large-group flow control: the members held by the
    /// model plus this device's own membership. A chat that is not a group has no
    /// member set, so strict mode never applies to it.
    private var popopxAttachmentMemberCount: Int {
        guard chat.chatInfo.groupInfo != nil else { return 0 }
        return chatModel.groupMembers.count + 1
    }

    /// Rewrites the attachment branches that carry a file URL to the local copy the engine produced,
    /// before the core is asked to encrypt anything. An image that exists only as a `UIImage` keeps its
    /// existing path, and an engine failure leaves the attachment untouched rather than dropping the
    /// send. The results prepared at pick time are reused, not recomputed.
    private func popopxCompressedUploads(_ items: [(String, UploadContent?)]) async -> [(String, UploadContent?)] {
        let memberCount = popopxAttachmentMemberCount
        var prepared: [(String, UploadContent?)] = []
        prepared.reserveCapacity(items.count)
        for item in items {
            guard let content = item.1 else {
                prepared.append(item)
                continue
            }
            switch content {
            case let .imageFile(image, url):
                let result = await popopxPreparedAttachment(url, memberCount: memberCount)
                prepared.append((item.0, .imageFile(image: image, url: result.url)))
            case let .video(image, url, duration):
                let result = await popopxPreparedAttachment(url, memberCount: memberCount)
                prepared.append((item.0, .video(image: image, url: result.url, duration: duration)))
            default:
                prepared.append(item)
            }
        }
        return prepared
    }

    /// The file a picked item carries, for the two kinds the engine can rewrite. A `UIImage`-only
    /// attachment has no file to hand over, and an animated GIF is excluded by the engine itself.
    private func popopxAttachmentURL(_ content: UploadContent) -> URL? {
        switch content {
        case let .imageFile(_, url): url
        case let .video(_, url, _): url
        default: nil
        }
    }

    /// Cache first. The engine already ran over this file when it was picked; running it again would
    /// create a second plaintext copy and let the badge describe a different file from the one sent. A
    /// miss — a draft restored from disk — prepares it here and records the result.
    private func popopxPreparedAttachment(_ url: URL, memberCount: Int) async -> PopopxOutgoingAttachment {
        if let cached = popopxPreparedMedia[url] { return cached }
        let prepared = await popopxMediaInterceptor.prepareOne(url, groupMemberCount: memberCount)
        await MainActor.run { popopxPreparedMedia[url] = prepared }
        return prepared
    }

    /// The caption under the preview. Items the engine has not finished with contribute nothing, so the
    /// row is never ahead of the truth; the processing capsule already covers that moment.
    private func popopxMediaStatus(for content: UploadContent) -> PopopxMediaStatus? {
        switch content {
        case .simpleImage:
            // No file to compress, but `mediaContent` below encodes the image through ImageIO on the
            // way out, which discards the metadata dictionaries.
            .reencoded
        case .animatedImage:
            PopopxMediaStatusResolver.resolve(kind: .animatedImage, engineRan: false, compressed: false, blocked: false)
        case let .imageFile(_, url), let .video(_, url, _):
            popopxPreparedMedia[url]?.popopxStatus
        }
    }

    private func popopxMediaStatus(file url: URL) -> PopopxMediaStatus? {
        popopxPreparedMedia[url]?.popopxStatus
    }

    /// One pill when the batch shares an outcome — four identical pills would read as decoration, not
    /// as evidence — and one per item when it does not, in the order the thumbnails are drawn.
    @ViewBuilder private func popopxMediaStatusRow(_ contents: [UploadContent]) -> some View {
        let statuses = contents.compactMap { popopxMediaStatus(for: $0) }
        if let only = statuses.first, Set(statuses).count == 1 {
            PopopxMediaStatusBadge(status: only)
                .padding(.horizontal, PopopxMetrics.gutter)
                .padding(.bottom, PopopxMetrics.space2XS)
                .frame(maxWidth: .infinity, alignment: .leading)
        } else if statuses.count > 1 {
            HStack(spacing: PopopxMetrics.space2XS) {
                ForEach(Array(statuses.enumerated()), id: \.offset) { _, status in
                    PopopxMediaStatusBadge(status: status)
                }
            }
            .padding(.horizontal, PopopxMetrics.gutter)
            .padding(.bottom, PopopxMetrics.space2XS)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    /// A refusal, if this batch holds one. The composer treats `blocked` as a stop, never as a warning.
    private func popopxBlockedAttachment(in contents: [UploadContent]) -> PopopxOutgoingAttachment? {
        for content in contents {
            guard let url = popopxAttachmentURL(content), let prepared = popopxPreparedMedia[url], prepared.blocked
            else { continue }
            return prepared
        }
        return nil
    }

    /// The engine's copies live in the temporary media directory. Anything prepared and then taken back
    /// by the user is deleted here, because a plaintext duplicate of a file the sender rejected should
    /// not wait for the next panic wipe or the next purge to disappear.
    private func popopxDropPreparedMedia(replacing next: [URL: PopopxOutgoingAttachment]) {
        guard !composeState.inProgress else { return }
        let kept = Set(next.values.map(\.url))
        for attachment in popopxPreparedMedia.values where attachment.compressed && !kept.contains(attachment.url) {
            removeFile(attachment.url)
        }
    }

    private func popopxPresentPendingLibraryPreview() {
        let picked = popopxPendingLibraryMedia
        popopxPendingLibraryMedia = []
        guard !picked.isEmpty else { return }
        let items = picked.map { PopopxMediaPreviewItem(picked: $0) }
        DispatchQueue.main.async {
            popopxPreviewSession = PopopxMediaPreviewSession(items: items)
        }
    }

    private func popopxPresentPendingCameraPreview() {
        guard let image = popopxPendingCameraImage else { return }
        popopxPendingCameraImage = nil
        popopxCameraScratchMedia = []
        let item = PopopxMediaPreviewItem(
            picked: PopopxPickedMedia(content: .simpleImage(image: image), isLivePhoto: false)
        )
        DispatchQueue.main.async {
            popopxPreviewSession = PopopxMediaPreviewSession(items: [item])
        }
    }

    /// Sends the batch prepared in `MediaPreSendPreviewView`. The sanitized/edited files are already in
    /// the temporary edit directory; bypass entries are cached as passthrough so the existing engine
    /// does not recompress them (or undo 原图). Everything else still goes through the response pipeline.
    @MainActor
    private func popopxSendPreparedMedia(_ prepared: [PopopxPreparedSendMedia]) async {
        guard !prepared.isEmpty else { return }
        let tempURLs = Array(Set(prepared.flatMap(\.tempURLs)))
        popopxPendingPreviewTempURLs = tempURLs
        var media: [(String, UploadContent)] = []
        for entry in prepared {
            if let image = await entry.content.imagePreview() {
                media.append((image, entry.content))
            }
        }
        guard media.count == prepared.count else {
            popopxRemovePreviewTempURLs(tempURLs)
            popopxPendingPreviewTempURLs = []
            popopxOriginalImageURLs = []
            return
        }
        let memberCount = popopxAttachmentMemberCount
        let settings = PopopxMediaCompressionSettings.shared
        var cache: [URL: PopopxOutgoingAttachment] = [:]
        var originalImageURLs: Set<URL> = []
        for entry in prepared where entry.bypassCompression {
            guard let url = popopxAttachmentURL(entry.content) else { continue }
            let kind: PopopxAttachmentKind
            switch entry.content {
            case .imageFile:
                kind = .image
                originalImageURLs.insert(url)
            case .video:
                kind = .video
            default:
                continue
            }
            let bytes = PopopxMediaEngineCore.fileSize(of: url)
            let blocked = settings.appliesToGroup(memberCount: memberCount) && bytes > settings.sizeCeiling
            cache[url] = PopopxOutgoingAttachment.passthrough(
                url,
                kind: kind,
                bytes: bytes,
                blocked: blocked,
                engineRan: true
            )
        }
        popopxOriginalImageURLs = originalImageURLs
        popopxDropPreparedMedia(replacing: cache)
        popopxPreparedMedia = cache
        composeState = composeState.copy(preview: .mediaPreviews(mediaPreviews: media))
        _ = await sendMessageAsync(nil, live: false, ttl: nil)
        var stillDrafting = false
        if case let .mediaPreviews(remaining) = composeState.preview, !remaining.isEmpty {
            stillDrafting = true
        }
        if !stillDrafting {
            popopxRemovePreviewTempURLs(tempURLs)
            popopxPendingPreviewTempURLs = []
        }
    }

    private func popopxRemovePreviewTempURLs(_ urls: [URL]) {
        for url in Set(urls) {
            popopxOriginalImageURLs.remove(url)
            PopopxMediaEditStorage.remove(url)
            ChatModel.shared.filesToDelete.remove(url)
        }
    }

    // Spec: spec/client/compose.md#sendLiveMessage
    private func sendLiveMessage() async {
        // Live messages are server traffic too: refused here as well so a blocked start does not
        // even leave a local live placeholder in the list (`addLiveDummy` below).
        guard PopopxMembershipGate.shared.allows(.sendMessage) else { return }
        let typedMsg = composeState.message
        let lm = composeState.liveMessage
        if (composeState.sendEnabled || composeState.quoting)
            && (lm == nil || lm?.sentMsg == nil),
           let ci = await sendMessageAsync(typedMsg, live: true, ttl: nil) {
            await MainActor.run {
                composeState = composeState.copy(liveMessage: LiveMessage(chatItem: ci, typedMsg: typedMsg, sentMsg: typedMsg))
            }
        } else if lm == nil {
            let cItem = chatModel.addLiveDummy(chat.chatInfo)
            await MainActor.run {
                composeState = composeState.copy(liveMessage: LiveMessage(chatItem: cItem, typedMsg: typedMsg, sentMsg: nil))
            }
        }
    }

    // Spec: spec/client/compose.md#updateLiveMessage
    private func updateLiveMessage() async {
        guard PopopxMembershipGate.shared.allows(.sendMessage) else { return }
        let typedMsg = composeState.message
        if let liveMessage = composeState.liveMessage {
            if let sentMsg = liveMessageToSend(liveMessage, typedMsg),
               let ci = await sendMessageAsync(sentMsg, live: true, ttl: nil) {
                await MainActor.run {
                    composeState = composeState.copy(liveMessage: LiveMessage(chatItem: ci, typedMsg: typedMsg, sentMsg: sentMsg))
                }
            } else if liveMessage.typedMsg != typedMsg {
                await MainActor.run {
                    var lm = liveMessage
                    lm.typedMsg = typedMsg
                    composeState = composeState.copy(liveMessage: lm)
                }
            }
        }
    }

    // Spec: spec/client/compose.md#liveMessageToSend
    private func liveMessageToSend(_ lm: LiveMessage, _ t: String) -> String? {
        let s = t != lm.typedMsg ? truncateToWords(t) : t
        return s != lm.sentMsg && (lm.sentMsg != nil || !s.isEmpty) ? s : nil
    }

    private func truncateToWords(_ s: String) -> String {
        var acc = ""
        var word = ""
        for c in s {
            if c.isLetter || c.isNumber {
                word = word + String(c)
            } else {
                acc = acc + word + String(c)
                word = ""
            }
        }
        return acc
    }

    /// Removes one thumbnail without touching the others: the preview's tuple carries the exact
    /// `UploadContent`, so this does not rely on the two arrays staying index-aligned while a
    /// previous batch is still producing previews.
    private func popopxRemoveMediaPreview(_ index: Int) {
        guard case let .mediaPreviews(media) = composeState.preview,
              media.indices.contains(index) else { return }
        let content = media[index].1
        var remaining = media
        remaining.remove(at: index)
        if let content {
            if let chosenIndex = chosenMedia.firstIndex(of: content) {
                chosenMedia.remove(at: chosenIndex)
            }
            if let url = popopxAttachmentURL(content) {
                popopxPreparedMedia[url] = nil
                popopxDropPreparedMedia(replacing: popopxPreparedMedia)
            }
        }
        composeState = composeState.copy(
            preview: remaining.isEmpty ? .noPreview : .mediaPreviews(mediaPreviews: remaining)
        )
        if remaining.isEmpty {
            let pending = popopxPendingPreviewTempURLs
            popopxPendingPreviewTempURLs = []
            popopxRemovePreviewTempURLs(pending)
        }
        PopopxHaptics.impact(.light)
    }

    @ViewBuilder func previewView() -> some View {
        switch composeState.preview {
        case .noPreview:
            EmptyView()
        case let .linkPreview(linkPreview: preview):
            ComposeLinkView(
                linkPreview: preview,
                cancelPreview: cancelLinkPreview,
                cancelEnabled: !composeState.inProgress
            )
            Divider()
        case let .chatLinkPreview(chatLink, _):
            ComposeChatLinkView(
                chatLink: chatLink,
                cancelPreview: {
                    composeState = composeState.copy(preview: .noPreview)
                },
                cancelEnabled: !composeState.inProgress
            )
            Divider()
        case let .mediaPreviews(mediaPreviews: media):
            ComposeImageView(
                images: media.map { (img, _) in img },
                removeImage: popopxRemoveMediaPreview,
                removeEnabled: !composeState.editing && !composeState.inProgress)
            popopxMediaStatusRow(media.compactMap { $0.1 })
            Divider()
        case let .voicePreview(recordingFileName, _):
            ComposeVoiceView(
                recordingFileName: recordingFileName,
                recordingTime: $voiceMessageRecordingTime,
                recordingState: $composeState.voiceMessageRecordingState,
                cancelVoiceMessage: {
                    cancelVoiceMessageRecording($0)
                    clearState()
                },
                cancelEnabled: !composeState.editing && !composeState.inProgress,
                levels: voiceRecordingLevels,
                cancelArmed: voiceCancelArmed,
                cancelHint: NSLocalizedString("Release to cancel", comment: "voice recording slide"),
                finishRecordingAndSend: {
                    // The control bar's send key: stop, package and send.
                    voiceFlow.finishAndSend()
                },
                stopPlayback: $stopPlayback
            )
            Divider()
        case let .filePreview(fileName, file):
            ComposeFileView(
                fileName: fileName,
                cancelFile: {
                    composeState = composeState.copy(preview: .noPreview)
                    popopxDropPreparedMedia(replacing: [:])
                    popopxPreparedMedia = [:]
                },
                cancelEnabled: !composeState.editing && !composeState.inProgress)
            if let status = popopxMediaStatus(file: file) {
                PopopxMediaStatusBadge(status: status)
                    .padding(.horizontal, PopopxMetrics.gutter)
                    .padding(.bottom, PopopxMetrics.space2XS)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            Divider()
        }
    }

    private func msgNotAllowedView(_ reason: LocalizedStringKey, icon: String) -> some View {
        HStack {
            Image(systemName: icon).foregroundColor(theme.colors.secondary)
            Text(reason).italic()
        }
        .padding(12)
        .frame(minHeight: 54)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(.thinMaterial)
    }

    private func contextSendMessageToConnect(_ s: LocalizedStringKey) -> some View {
        HStack {
            Image(systemName: "message")
                .foregroundColor(theme.colors.secondary)
            Text(s)
        }
        .padding(12)
        .frame(minHeight: 54)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(ToolbarMaterial.material(toolbarMaterial))
    }

    private func reportReasonView(_ reason: ReportReason) -> some View {
        let reportText = switch reason {
        case .spam: NSLocalizedString("Report spam: only group moderators will see it.", comment: "report reason")
        case .profile: NSLocalizedString("Report member profile: only group moderators will see it.", comment: "report reason")
        case .community: NSLocalizedString("Report violation: only group moderators will see it.", comment: "report reason")
        case .illegal: NSLocalizedString("Report content: only group moderators will see it.", comment: "report reason")
        case .other: NSLocalizedString("Report other: only group moderators will see it.", comment: "report reason")
        case .unknown: "" // Should never happen
        }

        return Text(reportText)
            .italic()
            .font(.caption)
            .padding(12)
            .frame(minHeight: 44)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(.thinMaterial)
    }


    @ViewBuilder private func contextItemView() -> some View {
        switch composeState.contextItem {
        case .noContextItem:
            EmptyView()
        case let .quotedItem(chatItem: quotedItem):
            ContextItemView(
                chat: chat,
                contextItems: [quotedItem],
                contextIcon: "arrowshape.turn.up.left",
                cancelContextItem: { composeState = composeState.copy(contextItem: .noContextItem) }
            )
            Divider()
        case let .editingItem(chatItem: editingItem):
            ContextItemView(
                chat: chat,
                contextItems: [editingItem],
                contextIcon: "pencil",
                cancelContextItem: { clearState() }
            )
            Divider()
        case let .forwardingItems(chatItems, _):
            ContextItemView(
                chat: chat,
                contextItems: chatItems,
                contextIcon: "arrowshape.turn.up.forward",
                cancelContextItem: { composeState = composeState.copy(contextItem: .noContextItem) }
            )
            Divider()
        case let .reportedItem(chatItem: reportedItem, _):
            ContextItemView(
                chat: chat,
                contextItems: [reportedItem],
                contextIcon: "flag",
                cancelContextItem: { composeState = composeState.copy(contextItem: .noContextItem) },
                contextIconForeground: Color.red
            )
            Divider()
        }
    }

    // Spec: spec/client/compose.md#sendMessage
    private func sendMessage(ttl: Int?, sign: Bool = false) {
        logger.debug("ChatView sendMessage")
        // The claim is synchronous, so a second tap in the same frame cannot start a second send
        // before the Task body runs; `sendMessageAsync` re-asserts the flag and every one of its
        // exit paths (including the refused-attachment ones) releases it.
        guard !composeState.inProgress else { return }
        composeState.inProgress = true
        Task {
            logger.debug("ChatView sendMessage: in Task")
            _ = await sendMessageAsync(nil, live: false, ttl: ttl, sign: sign)
        }
    }

    // Spec: spec/client/compose.md#sendMessageAsync
    private func sendMessageAsync(_ text: String?, live: Bool, ttl: Int?, sign: Bool = false) async -> ChatItem? {
        // The membership gate sits at the top of this function because it is the one place every
        // ordinary send crosses — text, attachments, voice, files, forwarding, editing and live
        // messages alike. It runs before `sending()`, so a blocked send clears nothing: the draft,
        // the picked media and the armed tiers all stay exactly where the user left them.
        guard PopopxMembershipGate.shared.allows(.sendMessage) else {
            if !live {
                await MainActor.run { composeState.inProgress = false }
            }
            return nil
        }
        var sent: ChatItem?
        let msgText = text ?? composeState.message
        let liveMessage = composeState.liveMessage
        let mentions = composeState.memberMentions
        if !live {
            if liveMessage != nil { composeState = composeState.copy(liveMessage: nil) }
            await sending()
        }
        if case let .forwardingItems(chatItems, fromChatInfo) = composeState.contextItem {
            // Composed text is send as a reply to the last forwarded item
            sent = await forwardItems(chatItems, fromChatInfo, ttl).last
            if !composeState.message.isEmpty {
                _ = await send(checkLinkPreview(), quoted: sent?.id, live: false, ttl: ttl, mentions: mentions, sign: sign)
            }
        } else if case let .editingItem(ci) = composeState.contextItem {
            sent = await updateMessage(ci, live: live)
        } else if let liveMessage = liveMessage, liveMessage.sentMsg != nil {
            sent = await updateMessage(liveMessage.chatItem, live: live)
        } else if case let .reportedItem(chatItem, reason) = composeState.contextItem {
            sent = await send(reason, chatItemId: chatItem.id)
        } else {
            var quoted: Int64? = nil
            if case let .quotedItem(chatItem: quotedItem) = composeState.contextItem {
                quoted = quotedItem.id
            }

            switch (composeState.preview) {
            case .noPreview:
                sent = await send(.text(msgText), quoted: quoted, live: live, ttl: ttl, mentions: mentions, sign: sign)
            case .linkPreview:
                sent = await send(checkLinkPreview(), quoted: quoted, live: live, ttl: ttl, mentions: mentions, sign: sign)
            case let .chatLinkPreview(chatLink, ownerSig):
                let linkStr = chatLink.connLinkStr
                let text = msgText.isEmpty ? linkStr : msgText + "\n" + linkStr
                sent = await send(.chat(text: text, chatLink: chatLink, ownerSig: ownerSig), quoted: quoted, live: live, ttl: ttl, mentions: mentions, sign: sign)
            case let .mediaPreviews(media):
                // TODO: CHECK THIS
                // Every attachment is compressed before the first send is issued, so
                // a batch does not start going out while a later item is still being
                // shrunk. The engine hands back the source URL when it cannot help.
                let uploads = await popopxCompressedUploads(media)
                if popopxBlockedAttachment(in: media.compactMap { $0.1 }) != nil {
                    // The large-group ceiling refuses part of the batch, so the whole message stops: a
                    // half-sent album is the one outcome the composer must not produce, and the text and
                    // the picked media stay in place, exactly as they do for a refused file.
                    await MainActor.run {
                        composeState.inProgress = false
                        showAlert(NSLocalizedString("Large file!", comment: "file alert title"),
                                  message: PopopxOutgoingMediaInterceptor.shared.blockedMessage)
                    }
                    return nil
                }
                let last = uploads.count - 1
                var msgs: [ComposedMessage] = []
                if last >= 0 {
                    for i in 0..<last {
                        if i > 0 {
                            // Sleep to allow `progressByTimeout` update be rendered
                            try? await Task.sleep(nanoseconds: 100_000000)
                        }
                        if let (fileSource, msgContent) = mediaContent(uploads[i], text: "") {
                            msgs.append(ComposedMessage(fileSource: fileSource, msgContent: msgContent))
                        }
                    }
                    if let (fileSource, msgContent) = mediaContent(uploads[last], text: msgText) {
                        msgs.append(ComposedMessage(fileSource: fileSource, quotedItemId: quoted, msgContent: msgContent))
                    }
                }
                if msgs.isEmpty {
                    msgs = [ComposedMessage(quotedItemId: quoted, msgContent: .text(msgText))]
                }
                sent = await send(msgs, live: live, ttl: ttl, sign: sign).last

            case let .voicePreview(recordingFileName, duration):
                stopPlayback.toggle()
                let file = voiceCryptoFile(recordingFileName)
                sent = await send(.voice(text: msgText, duration: duration), quoted: quoted, file: file, ttl: ttl, mentions: mentions, sign: sign)
            case let .filePreview(_, file):
                let prepared = await popopxPreparedAttachment(file, memberCount: popopxAttachmentMemberCount)
                if prepared.blocked {
                    // Nothing is sent, so the composer must not be cleared: only the
                    // in-progress flag set by `sending()` is released, which leaves the
                    // text and the picked file in place for another route.
                    await MainActor.run {
                        composeState.inProgress = false
                        showAlert(NSLocalizedString("Large file!", comment: "file alert title"),
                                  message: PopopxOutgoingMediaInterceptor.shared.blockedMessage)
                    }
                    return nil
                }
                if let savedFile = saveFileFromURL(prepared.url) {
                    sent = await send(.file(msgText), quoted: quoted, file: savedFile, live: live, ttl: ttl, mentions: mentions, sign: sign)
                    // `saveFileFromURL` copies into the app's own file store, so the engine's plaintext
                    // intermediate has no reason to outlive this call. A refused or untouched file keeps
                    // its URL — that one is the user's, and the existing cleanup owns it.
                    if prepared.compressed { removeFile(prepared.url) }
                }
            }
        }
        await MainActor.run {
            let wasForwarding = composeState.forwarding
            let forwardingDraft: ComposeState? = wasForwarding
                ? PopopxComposerDraftCache.draft(
                    chatKey: draftChatId(chat.chatInfo.id, chat.chatInfo.groupChatScope()),
                    in: chatModel
                )
                : nil
            clearState(live: live)
            if let forwardingDraft {
                composeState = forwardingDraft
            }
        }
        return sent

        func mediaContent(_ media: (String, UploadContent?), text: String) -> (CryptoFile?, MsgContent)? {
            let (previewImage, uploadContent) = media
            return switch uploadContent {
            case let .simpleImage(image):
                (saveImage(image), .image(text: text, image: previewImage))
            case let .imageFile(image, url):
                (imageCryptoFile(url, image), .image(text: text, image: previewImage))
            case let .animatedImage(image):
                (saveAnimImage(image), .image(text: text, image: previewImage))
            case let .video(_, url, duration):
                (moveTempFileFromURL(url), .video(text: text, image: previewImage, duration: duration))
            case .none:
                nil
            }
        }

        func imageCryptoFile(_ url: URL, _ image: UIImage) -> CryptoFile? {
            let file = (popopxOriginalImageURLs.contains(url) ? saveImageFileAsIs(url) : nil)
                ?? saveImageFile(url)
                ?? saveImage(image)
            removeFile(url)
            ChatModel.shared.filesToDelete.remove(url)
            return file
        }

        func saveImageFileAsIs(_ url: URL) -> CryptoFile? {
            guard let data = try? Data(contentsOf: url), !data.isEmpty else { return nil }
            let ext = data.starts(with: [0x89, 0x50, 0x4E, 0x47]) ? "png" : "jpg"
            return saveFile(data, generateNewFileName("IMG", ext), encrypted: privacyEncryptLocalFilesGroupDefault.get())
        }

        func updateMessage(_ ei: ChatItem, live: Bool) async -> ChatItem? {
            if let oldMsgContent = ei.content.msgContent {
                do {
                    let mc = updateMsgContent(oldMsgContent)
                    if mc != oldMsgContent || (ei.meta.itemLive ?? false) {
                        let chatItem = try await apiUpdateChatItem(
                            type: chat.chatInfo.chatType,
                            id: chat.chatInfo.apiId,
                            scope: chat.chatInfo.groupChatScope(),
                            itemId: ei.id,
                            updatedMessage: UpdatedMessage(msgContent: mc, mentions: composeState.memberMentions),
                            live: live
                        )
                        await MainActor.run {
                            _ = self.chatModel.upsertChatItem(self.chat.chatInfo, chatItem)
                        }
                        return chatItem
                    } else {
                        return nil
                    }
                } catch {
                    logger.error("ChatView.sendMessage error: \(error.localizedDescription)")
                    AlertManager.shared.showAlertMsg(title: "Error updating message", message: "Error: \(responseError(error))")
                }
            }
            return nil
        }

        func updateMsgContent(_ msgContent: MsgContent) -> MsgContent {
            switch msgContent {
            case .text:
                return checkLinkPreview()
            case .link:
                return checkLinkPreview()
            case .image(_, let image):
                return .image(text: msgText, image: image)
            case .video(_, let image, let duration):
                return .video(text: msgText, image: image, duration: duration)
            case .voice(_, let duration):
                return .voice(text: msgText, duration: duration)
            case .file:
                return .file(msgText)
            case .report(_, let reason):
                return .report(text: msgText, reason: reason)
            case let .chat(_, chatLink, ownerSig):
                let text = msgText.isEmpty ? chatLink.connLinkStr : msgText + "\n" + chatLink.connLinkStr
                return .chat(text: text, chatLink: chatLink, ownerSig: ownerSig)
            case .unknown(let type, _):
                return .unknown(type: type, text: msgText)
            }
        }

        func voiceCryptoFile(_ fileName: String) -> CryptoFile? {
            if !privacyEncryptLocalFilesGroupDefault.get() {
                return CryptoFile.plain(fileName)
            }
            let url = getAppFilePath(fileName)
            let toFile = generateNewFileName("voice", "m4a")
            let toUrl = getAppFilePath(toFile)
            if let cfArgs = try? encryptCryptoFile(fromPath: url.path, toPath: toUrl.path) {
                removeFile(url)
                return CryptoFile(filePath: toFile, cryptoArgs: cfArgs)
            } else {
                return nil
            }
        }

        func send(_ reportReason: ReportReason, chatItemId: Int64) async -> ChatItem? {
            if let chatItems = await apiReportMessage(
                groupId: chat.chatInfo.apiId,
                chatItemId: chatItemId,
                reportReason: reportReason,
                reportText: msgText
            ) {
                if showReportsInSupportChatAlertDefault.get() {
                    await MainActor.run {
                        showReportsInSupportChatAlert()
                    }
                }
                return chatItems.first
            }

            return nil
        }

        func showReportsInSupportChatAlert() {
            showAlert(
                NSLocalizedString("Report sent to moderators", comment: "alert title"),
                message: NSLocalizedString("You can view your reports in Chat with admins.", comment: "alert message"),
                actions: {[
                    UIAlertAction(
                        title: NSLocalizedString("Don't show again", comment: "alert action"),
                        style: .default,
                        handler: { _ in
                            showReportsInSupportChatAlertDefault.set(false)
                        }
                    ),
                    UIAlertAction(
                        title: NSLocalizedString("Ok", comment: "alert action"),
                        style: .default
                    )
                ]}
            )
        }

        func send(_ mc: MsgContent, quoted: Int64?, file: CryptoFile? = nil, live: Bool = false, ttl: Int?, mentions: [String: Int64], sign: Bool = false) async -> ChatItem? {
            await send(
                [ComposedMessage(fileSource: file, quotedItemId: quoted, msgContent: mc, mentions: mentions)],
                live: live,
                ttl: ttl,
                sign: sign
            ).first
        }

        func send(_ msgs: [ComposedMessage], live: Bool, ttl: Int?, sign: Bool = false) async -> [ChatItem] {
            if let chatItems = chat.chatInfo.chatType == .local
                ? await apiCreateChatItems(noteFolderId: chat.chatInfo.apiId, composedMessages: msgs)
                : await apiSendMessages(
                    type: chat.chatInfo.chatType,
                    id: chat.chatInfo.apiId,
                    scope: chat.chatInfo.groupChatScope(),
                    sendAsGroup: chat.chatInfo.sendAsGroup,
                    live: live,
                    ttl: ttl,
                    sign: sign,
                    composedMessages: msgs
                ) {
                await MainActor.run {
                    chatModel.removeLiveDummy(animated: false)
                    for chatItem in chatItems {
                        chatModel.addChatItem(chat.chatInfo, chatItem)
                    }
                }
                return chatItems
            }
            for msg in msgs {
                if let file = msg.fileSource {
                    removeFile(file.filePath)
                }
            }
            return []
        }

        func forwardItems(_ forwardedItems: [ChatItem], _ fromChatInfo: ChatInfo, _ ttl: Int?) async -> [ChatItem] {
            if let chatItems = await apiForwardChatItems(
                toChatType: chat.chatInfo.chatType,
                toChatId: chat.chatInfo.apiId,
                toScope: chat.chatInfo.groupChatScope(),
                sendAsGroup: chat.chatInfo.groupInfo.map { $0.useRelays && $0.membership.memberRole >= .owner } ?? false,
                fromChatType: fromChatInfo.chatType,
                fromChatId: fromChatInfo.apiId,
                fromScope: fromChatInfo.groupChatScope(),
                itemIds: forwardedItems.map { $0.id },
                ttl: ttl
            ) {
                await MainActor.run {
                    for chatItem in chatItems {
                        chatModel.addChatItem(chat.chatInfo, chatItem)
                    }
                    if forwardedItems.count != chatItems.count {
                        showAlert(
                            String.localizedStringWithFormat(
                                NSLocalizedString("%d messages not forwarded", comment: "alert title"),
                                forwardedItems.count - chatItems.count
                            ),
                            message: NSLocalizedString("Messages were deleted after you selected them.", comment: "alert message")
                        )
                    }
                }
                return chatItems
            } else {
                return []
            }
        }
    }

    func sending() async {
        await MainActor.run { composeState.inProgress = true }
    }

    // Spec: spec/client/compose.md#startVoiceMessageRecording
    private func startVoiceMessageRecording() async {
        guard !startingRecording else { return }
        startingRecording = true
        voiceRecordingLevels = []
        voiceCancelArmed = false
        popopxInstallVoiceFlow()
        let failure = await voiceFlow.start()
        startingRecording = false
        switch failure {
        case nil:
            // A release or cancel that raced this start was already applied
            // inside `start()`; only a still-live capture enters the control bar.
            if case let .recording(fileName) = voiceFlow.phase {
                composeState = composeState.copy(
                    preview: .voicePreview(recordingFileName: fileName, duration: 0),
                    voiceMessageRecordingState: .recording
                )
            }
        case .permission?:
            AlertManager.shared.showAlert(Alert(
                title: Text("No permission to record voice message"),
                message: Text("To record voice message please grant permission to use Microphone."),
                primaryButton: .default(Text("Open Settings")) {
                    DispatchQueue.main.async {
                        UIApplication.shared.open(URL(string: UIApplication.openSettingsURLString)!, options: [:], completionHandler: nil)
                    }
                },
                secondaryButton: .cancel()
            ))
        case let .error(error)?:
            AlertManager.shared.showAlertMsg(
                title: "Unable to record voice message",
                message: "Error: \(error)"
            )
        }
    }

    /// Bind the state machine to the real recorder, file store and send. Called
    /// right before every start so the closures see the current view value (the
    /// `@State` storage they write is the same one the UI reads).
    private func popopxInstallVoiceFlow() {
        voiceFlow.generateFileName = { generateNewFileName("voice", "m4a") }
        voiceFlow.startCapture = { fileName in await popopxStartVoiceCapture(fileName) }
        voiceFlow.stopCapture = {
            audioRecorder?.stop()
            audioRecorder = nil
            voiceCancelArmed = false
        }
        voiceFlow.discardFile = { fileName in cancelVoiceMessageRecording(fileName) }
        voiceFlow.deliver = { fileName in
            popopxMirrorVoiceFinished(fileName)
            sendMessage(ttl: nil)
        }
    }

    private func popopxStartVoiceCapture(_ fileName: String) async -> PopopxVoiceRecordingFlow.StartFailure? {
        chatModel.stopPreviousRecPlay = getAppFilePath(fileName)
        let recorder = AudioRecorder(
            onTimer: { voiceMessageRecordingTime = $0 },
            onFinishRecording: popopxVoiceRecordingReachedLimit,
            onLevel: { level in
                voiceRecordingLevels.append(CGFloat(level))
                if voiceRecordingLevels.count > 48 {
                    voiceRecordingLevels.removeFirst(voiceRecordingLevels.count - 48)
                }
            },
            onInterruption: popopxVoiceInterrupted
        )
        audioRecorder = recorder
        // The stop seam must reach the instance that is actually recording. A cancel that lands
        // while `recorder.start` still awaits the permission sheet clears the view's `audioRecorder`
        // before the capture exists; the flow's discard-on-arrival then calls this seam, and a nil
        // lookup would leave a live recorder (and its 100 Hz timer) running with the mic
        // indicator on. Capture the concrete recorder instead.
        voiceFlow.stopCapture = {
            recorder.stop()
            audioRecorder = nil
            voiceCancelArmed = false
        }
        if let recStartError = await recorder.start(fileName: fileName) {
            audioRecorder = nil
            switch recStartError {
            case .permission: return .permission
            case let .error(error): return .error(error)
            }
        }
        return nil
    }

    /// The recorder's own five-minute cap fired; leave through the same
    /// stop-and-send path a release uses.
    private func popopxVoiceRecordingReachedLimit() {
        voiceFlow.finishAndSend()
        if let fileName = voiceFlow.currentFileName,
           let fileSize = fileSize(getAppFilePath(fileName)) {
            logger.debug("onFinishRecording recording file size = \(fileSize)")
        }
    }

    /// Incoming call or backgrounding: stop, keep the take, and move the
    /// composer to its finished preview — the recorder never stays live.
    private func popopxVoiceInterrupted() {
        if voiceFlow.isRecording {
            voiceFlow.finish()
            if let fileName = voiceFlow.currentFileName {
                popopxMirrorVoiceFinished(fileName)
            }
        } else if voiceFlow.starting {
            voiceFlow.finish()
        }
    }

    /// Put the composer into the finished voice preview from the flow's file.
    /// Built from the flow rather than from `composeState`, so it also works
    /// when a release raced the start and the preview was never written.
    private func popopxMirrorVoiceFinished(_ fileName: String) {
        let duration = Int((voiceMessageRecordingTime ?? 0).rounded())
        composeState = composeState.copy(
            preview: .voicePreview(recordingFileName: fileName, duration: duration),
            voiceMessageRecordingState: .finished
        )
        if let fileSize = fileSize(getAppFilePath(fileName)) {
            logger.debug("finishVoiceMessageRecording recording file size = \(fileSize)")
        }
    }

    // Spec: spec/client/compose.md#finishVoiceMessageRecording
    /// Releasing the hold sends: the preview step is gone for the gesture path, so the
    /// recording the user just made leaves without a second tap. Draft saving and
    /// `onDisappear` still call `finishVoiceMessageRecording()` and keep their own rules.
    private func finishAndSendVoiceMessageRecording() {
        voiceFlow.finishAndSend()
    }

    private func finishVoiceMessageRecording() {
        voiceFlow.finish()
        if let fileName = voiceFlow.currentFileName ?? composeState.voiceMessageRecordingFileName {
            popopxMirrorVoiceFinished(fileName)
        }
    }

    // Spec: spec/client/compose.md#allowVoiceMessagesToContact
    private func allowVoiceMessagesToContact() {
        if case let .direct(contact) = chat.chatInfo {
            allowFeatureToContact(contact, .voice)
        }
    }

    private func cancelCurrentVoiceRecording() {
        voiceCancelArmed = false
        if voiceFlow.phase != .idle || voiceFlow.starting {
            voiceFlow.cancel()
        } else if let fileName = composeState.voiceMessageRecordingFileName {
            // A preview without a live flow (defensive): still owns its file.
            cancelVoiceMessageRecording(fileName)
        }
    }

    // Spec: spec/client/compose.md#cancelVoiceMessageRecording
    private func cancelVoiceMessageRecording(_ fileName: String) {
        stopPlayback.toggle()
        audioRecorder?.stop()
        removeFile(fileName)
    }

    // Spec: spec/client/compose.md#clearState
    private func clearState(live: Bool = false) {
        if live {
            composeState.inProgress = false
        } else {
            clearCurrentDraft()
            composeState = ComposeState()
            resetLinkPreview()
        }
        chosenMedia = []
        popopxPreparedMedia = [:]
        popopxOriginalImageURLs = []
        let previewTempURLs = popopxPendingPreviewTempURLs
        popopxPendingPreviewTempURLs = []
        popopxRemovePreviewTempURLs(previewTempURLs)
        audioRecorder = nil
        voiceMessageRecordingTime = nil
        startingRecording = false
        voiceFlow.reset()
    }

    // Spec: spec/client/compose.md#saveCurrentDraft
    private func saveCurrentDraft() {
        PopopxComposerDraftCache.save(
            composeState,
            chatKey: draftChatId(chat.id, chat.chatInfo.groupChatScope()),
            into: chatModel
        )
    }

    // Spec: spec/client/compose.md#clearCurrentDraft
    private func clearCurrentDraft() {
        PopopxComposerDraftCache.clear(
            chatKey: draftChatId(chat.id, chat.chatInfo.groupChatScope()),
            in: chatModel
        )
    }

    // Spec: spec/client/compose.md#showLinkPreview
    private func showLinkPreview(_ parsedMsg: [FormattedText]?) {
        prevLinkUrl = linkUrl
        (linkUrl, hasPopopxLink) = getMessageLinks(parsedMsg)
        if let url = linkUrl {
            if url != composeState.linkPreview?.uri && url != pendingLinkUrl {
                pendingLinkUrl = url
                if prevLinkUrl == url {
                    loadLinkPreview(url)
                } else {
                    DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) {
                        loadLinkPreview(url)
                    }
                }
            }
        } else {
            composeState = composeState.copy(preview: .noPreview)
        }
    }

    // Spec: spec/client/compose.md#getMessageLinks
    private func getMessageLinks(_ parsedMsg: [FormattedText]?) -> (url: String?, hasPopopxLink: Bool) {
        guard let parsedMsg else { return (nil, false) }
        let popopxLink = parsedMsgHasPopopxLink(parsedMsg)
        for ft in parsedMsg {
            if let link = ft.linkUri, !cancelledLinks.contains(link) && !isPopopxLink(link) {
                return (link, popopxLink)
            }
        }
        return (nil, popopxLink)
    }

    private func isPopopxLink(_ link: String) -> Bool {
        link.starts(with: "https://popopx.chat") || link.starts(with: "http://popopx.chat") || link.starts(with: "popopx:/")
    }

    private func cancelLinkPreview() {
        if let pendingLink = pendingLinkUrl {
            cancelledLinks.insert(pendingLink)
        }
        if let uri = composeState.linkPreview?.uri {
            cancelledLinks.insert(uri)
        }
        pendingLinkUrl = nil
        composeState = composeState.copy(preview: .noPreview)
    }

    // Spec: spec/client/compose.md#loadLinkPreview
    private func loadLinkPreview(_ urlStr: String) {
        if pendingLinkUrl == urlStr, let url = URL(string: urlStr) {
            if linkPreviewsShowAlert {
                showLinkPreviewsConfirmAlert { enable in
                    if let enable {
                        linkPreviewsShowAlert = false
                        useLinkPreviews = enable
                        UserDefaults.standard.set(enable, forKey: DEFAULT_PRIVACY_LINK_PREVIEWS)
                        if enable {
                            fetchLinkPreview(url, urlStr: urlStr)
                        } else {
                            pendingLinkUrl = nil
                            composeState = composeState.copy(preview: .noPreview)
                        }
                    } else {
                        cancelLinkPreview()
                    }
                }
                return
            }
            fetchLinkPreview(url, urlStr: urlStr)
        }
    }

    private func fetchLinkPreview(_ url: URL, urlStr: String) {
        composeState = composeState.copy(preview: .linkPreview(linkPreview: nil))
        getLinkPreview(url: url) { linkPreview in
            if let linkPreview, pendingLinkUrl == urlStr {
                composeState = composeState.copy(preview: .linkPreview(linkPreview: linkPreview))
            } else {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
                    composeState = composeState.copy(preview: .noPreview)
                }
            }
            pendingLinkUrl = nil
        }
    }

    private func showLinkPreviewsConfirmAlert(onChoice: @escaping (Bool?) -> Void) {
        showAlert(
            NSLocalizedString("Enable link previews?", comment: "alert title"),
            message: NSLocalizedString("Sending a link preview may reveal your IP address to the website. You can change this in Privacy settings later.", comment: "alert message"),
            actions: {
                [
                    UIAlertAction(title: NSLocalizedString("Disable", comment: "alert button"), style: .destructive) { _ in onChoice(false) },
                    UIAlertAction(title: NSLocalizedString("Enable", comment: "alert button"), style: .default) { _ in onChoice(true) }
                ]
            }
        )
    }

    private func resetLinkPreview() {
        linkUrl = nil
        prevLinkUrl = nil
        pendingLinkUrl = nil
        cancelledLinks = []
    }
}

func sanitizeMessage(_ parsedMsg: [FormattedText]) -> (message: String, parsedMsg: [FormattedText], sanitizedPos: Int?) {
    var pos: Int = 0
    var updatedMsg = ""
    var sanitizedPos: Int? = nil
    let updatedParsedMsg = parsedMsg.map { ft in
        var updated = ft
        switch ft.format {
        case .uri:
            if let sanitized = parseSanitizeUri(ft.text, safe: true)?.uriInfo?.sanitized {
                updated = FormattedText(text: sanitized, format: .uri)
                pos += updated.text.count
                sanitizedPos = pos
            }
        case let .hyperLink(text, uri):
            if let sanitized = parseSanitizeUri(uri, safe: true)?.uriInfo?.sanitized {
                let updatedText = if let text { "[\(text)](\(sanitized))" } else { sanitized }
                updated = FormattedText(text: updatedText, format: .hyperLink(showText: text, linkUri: sanitized))
                pos += updated.text.count
                sanitizedPos = pos
            }
        default:
            pos += ft.text.count
        }
        updatedMsg += updated.text
        return updated
    }
    return (message: updatedMsg, parsedMsg: updatedParsedMsg, sanitizedPos: sanitizedPos)
}
