//
//  ChatModel.swift
//  POPOPX
//
//  Created by Evgeny Poberezkin on 22/01/2022.
//  Copyright © 2022 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//
// Spec: spec/state.md

import Foundation
import Combine
import SwiftUI
import POPOPXChat

actor TerminalItems {
    private var terminalItems: [TerminalItem] = []

    static let shared = TerminalItems()

    func items() -> [TerminalItem] {
        terminalItems
    }

    func add(_ item: TerminalItem) async {
        addTermItem(&terminalItems, item)
        let m = ChatModel.shared
        if m.showingTerminal {
            await MainActor.run {
                addTermItem(&m.terminalItems, item)
            }
        }
    }

    func addCommand<R: ChatAPIResult>(_ start: Date, _ cmd: ChatCommand, _ res: APIResult<R>) async {
        await add(.cmd(start, cmd))
        await addResult(res)
    }

    func addResult<R: ChatAPIResult>(_ res: APIResult<R>) async {
        await add(TerminalItem.resultItem(res))
    }
}

private func addTermItem(_ items: inout [TerminalItem], _ item: TerminalItem) {
    if items.count >= 200 {
        items.removeFirst()
    }
    items.append(item)
}

// analogue for SecondaryContextFilter in Kotlin
// Spec: spec/state.md#SecondaryItemsModelFilter
enum SecondaryItemsModelFilter {
    case groupChatScopeContext(groupScopeInfo: GroupChatScopeInfo)
    case msgContentTagContext(contentTag: MsgContentTag)

    func descr() -> String {
        switch self {
        case let .groupChatScopeContext(groupScopeInfo):
            return "groupChatScopeContext \(groupScopeInfo.toChatScope())"
        case let .msgContentTagContext(contentTag):
            return "msgContentTagContext \(contentTag.rawValue)"
        }
    }
}

// analogue for ChatsContext in Kotlin
// Spec: spec/state.md#ItemsModel
class ItemsModel: ObservableObject {
    static let shared = ItemsModel(secondaryIMFilter: nil)
    public var secondaryIMFilter: SecondaryItemsModelFilter?
    public var preloadState = PreloadState()
    private let publisher = ObservableObjectPublisher()
    private var bag = Set<AnyCancellable>()
    var reversedChatItems: [ChatItem] = [] {
        willSet { publisher.send() }
    }
    var itemAdded = false {
        willSet { publisher.send() }
    }

    let chatState = ActiveChatState()

    // Publishes directly to `objectWillChange` publisher,
    // this will cause reversedChatItems to be rendered without throttling
    @Published var isLoading = false
    @Published var showLoadingProgress: ChatId? = nil

    private var navigationTimeoutTask: Task<Void, Never>? = nil
    private var loadChatTask: Task<Void, Never>? = nil

    var lastItemsLoaded: Bool {
        chatState.splits.isEmpty || chatState.splits.first != reversedChatItems.first?.id
    }

    init(secondaryIMFilter: SecondaryItemsModelFilter? = nil) {
        self.secondaryIMFilter = secondaryIMFilter
        publisher
            .throttle(for: 0.2, scheduler: DispatchQueue.main, latest: true)
            .sink { self.objectWillChange.send() }
            .store(in: &bag)
    }

    // Spec: spec/state.md#loadSecondaryChat
    static func loadSecondaryChat(_ chatId: ChatId, chatFilter: SecondaryItemsModelFilter, willNavigate: @escaping () -> Void = {}) {
        let im = ItemsModel(secondaryIMFilter: chatFilter)
        ChatModel.shared.secondaryIM = im
        im.loadOpenChat(chatId, willNavigate: willNavigate)
    }

    // Spec: spec/state.md#loadOpenChat
    func loadOpenChat(_ chatId: ChatId, willNavigate: @escaping () -> Void = {}) {
        navigationTimeoutTask?.cancel()
        loadChatTask?.cancel()
        navigationTimeoutTask = Task {
            do {
                try await Task.sleep(nanoseconds: 250_000000)
                await MainActor.run {
                    ChatModel.shared.chatId = chatId
                    willNavigate()
                }
            } catch {}
        }
        loadChatTask = Task {
            await MainActor.run { self.isLoading = true }
//            try? await Task.sleep(nanoseconds: 1000_000000)
            await loadChat(chatId: chatId, im: self)
            if !Task.isCancelled {
                await MainActor.run {
                    self.isLoading = false
                    self.showLoadingProgress = nil
                }
            }
        }
    }

    // Spec: spec/state.md#loadOpenChatNoWait
    func loadOpenChatNoWait(_ chatId: ChatId, _ openAroundItemId: ChatItem.ID? = nil) {
        navigationTimeoutTask?.cancel()
        loadChatTask?.cancel()
        loadChatTask = Task {
            //            try? await Task.sleep(nanoseconds: 1000_000000)
            await loadChat(chatId: chatId, im: self, openAroundItemId: openAroundItemId, clearItems: openAroundItemId == nil)
            if !Task.isCancelled {
                await MainActor.run {
                    if openAroundItemId == nil {
                        ChatModel.shared.chatId = chatId
                    }
                }
            }
        }
    }

    public var contentTag: MsgContentTag? {
        switch secondaryIMFilter {
        case nil: nil
        case .groupChatScopeContext: nil
        case let .msgContentTagContext(contentTag): contentTag
        }
    }

    public var groupScopeInfo: GroupChatScopeInfo? {
        switch secondaryIMFilter {
        case nil: nil
        case let .groupChatScopeContext(scopeInfo): scopeInfo
        case .msgContentTagContext: nil
        }
    }
}

class PreloadState {
    var prevFirstVisible: Int64 = Int64.min
    var prevItemsCount: Int = 0
    var preloading: Bool = false

    func clear() {
        prevFirstVisible = Int64.min
        prevItemsCount = 0
        preloading = false
    }
}

// Spec: spec/state.md#ChatTagsModel
class ChatTagsModel: ObservableObject {
    static let shared = ChatTagsModel()

    @Published var userTags: [ChatTag] = []
    @Published var activeFilter: ActiveFilter? = nil
    @Published var presetTags: [PresetTag:Int] = [:]
    @Published var unreadTags: [Int64:Int] = [:]

    func updateChatTags(_ chats: [Chat]) {
        var newPresetTags: [PresetTag:Int] = [:]
        var newUnreadTags: [Int64:Int] = [:]
        for chat in chats {
            for tag in PresetTag.allCases {
                if presetTagMatchesChat(tag, chat.chatInfo, chat.chatStats) {
                    newPresetTags[tag] = (newPresetTags[tag] ?? 0) + 1
                }
            }
            if chat.unreadTag, let tags = chat.chatInfo.chatTags {
                for tag in tags {
                    newUnreadTags[tag] = (newUnreadTags[tag] ?? 0) + 1
                }
            }
        }
        presetTags = newPresetTags
        unreadTags = newUnreadTags
        clearActiveChatFilterIfNeeded()
    }

    func updateChatFavorite(favorite: Bool, wasFavorite: Bool) {
        let count = presetTags[.favorites]
        if favorite && !wasFavorite {
            presetTags[.favorites] = (count ?? 0) + 1
        } else if !favorite && wasFavorite, let count {
            presetTags[.favorites] = max(0, count - 1)
            clearActiveChatFilterIfNeeded()
        }
    }

    func addPresetChatTags(_ chatInfo: ChatInfo, _ chatStats: ChatStats) {
        for tag in PresetTag.allCases {
            if presetTagMatchesChat(tag, chatInfo, chatStats) {
                presetTags[tag] = (presetTags[tag] ?? 0) + 1
            }
        }
    }

    func removePresetChatTags(_ chatInfo: ChatInfo, _ chatStats: ChatStats) {
        for tag in PresetTag.allCases {
            if presetTagMatchesChat(tag, chatInfo, chatStats) {
                if let count = presetTags[tag] {
                    if count > 1 {
                        presetTags[tag] = count - 1
                    } else {
                        presetTags.removeValue(forKey: tag)
                    }
                }
            }
        }
        clearActiveChatFilterIfNeeded()
    }

    func markChatTagRead(_ chat: Chat) -> Void {
        if chat.unreadTag, let tags = chat.chatInfo.chatTags {
            decTagsReadCount(tags)
        }
    }

    func updateChatTagRead(_ chat: Chat, wasUnread: Bool) -> Void {
        guard let tags = chat.chatInfo.chatTags else { return }
        let nowUnread = chat.unreadTag
        if nowUnread && !wasUnread {
            for tag in tags {
                unreadTags[tag] = (unreadTags[tag] ?? 0) + 1
            }
        } else if !nowUnread && wasUnread {
            decTagsReadCount(tags)
        }
    }

    func decTagsReadCount(_ tags: [Int64]) -> Void {
        for tag in tags {
            if let count = unreadTags[tag] {
                unreadTags[tag] = max(0, count - 1)
            }
        }
    }

    func changeGroupReportsTag(_ by: Int = 0) {
        if by == 0 { return }
        presetTags[.groupReports] = max(0, (presetTags[.groupReports] ?? 0) + by)
        clearActiveChatFilterIfNeeded()
    }

    func clearActiveChatFilterIfNeeded() {
        let clear = switch activeFilter {
        case let .presetTag(tag): (presetTags[tag] ?? 0) == 0
        case let .userTag(tag): !userTags.contains(tag)
        case .unread, nil: false
        }
        if clear { activeFilter = nil }
    }
}

/// ChatItemWithMenu can depend on previous or next item for it's appearance
/// This dummy model is used to force an update of all chat items,
/// when they might have changed appearance.
class ChatItemDummyModel: ObservableObject {
    static let shared = ChatItemDummyModel()
    func sendUpdate() { objectWillChange.send() }
}

class ConnectProgressManager: ObservableObject {
    @Published private var connectInProgress: String? = nil
    @Published private var connectProgressByTimeout: Bool = false
    private var onCancel: (() -> Void)?

    static let shared = ConnectProgressManager()

    func startConnectProgress(_ text: String, onCancel: (() -> Void)? = nil) {
        connectInProgress = text
        self.onCancel = onCancel
        DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
            self.connectProgressByTimeout = self.connectInProgress != nil
        }
    }

    func stopConnectProgress() {
        connectInProgress = nil
        onCancel = nil
        connectProgressByTimeout = false
    }

    func cancelConnectProgress() {
        onCancel?()
        stopConnectProgress()
    }

    var showConnectProgress: String? {
        connectProgressByTimeout ? connectInProgress : nil
    }

    var isInProgress: Bool {
        connectInProgress != nil
    }
}

class ChannelRelaysModel: ObservableObject {
    static let shared = ChannelRelaysModel()
    @Published var groupId: Int64? = nil
    @Published var groupRelays: [GroupRelay] = []

    func set(groupId: Int64, groupRelays: [GroupRelay]) {
        self.groupId = groupId
        self.groupRelays = groupRelays
    }

    func updateRelay(_ groupInfo: GroupInfo, _ relay: GroupRelay) {
        if groupId == groupInfo.groupId {
            if let i = groupRelays.firstIndex(where: { $0.groupRelayId == relay.groupRelayId }) {
                groupRelays[i] = relay
            } else {
                groupRelays.append(relay)
            }
        }
    }

    func reset() {
        groupId = nil
        groupRelays = []
    }
}

// The badge of whichever profile it was last loaded for, kept current by the badgeChanged event so
// that a screen already open shows what the renewal worker did with no command behind it.
class BadgeModel: ObservableObject {
    static let shared = BadgeModel()
    @Published private(set) var userId: Int64?
    @Published private(set) var badgeState: BadgeState?
    @Published private(set) var alert: BadgeAlert?

    // alert follows the state: getUserBadgeState derives it on every read, so a badgeChanged is
    // never staler than the alert it carries - the invariant a new alert kind must keep
    func set(userId: Int64, badgeState: BadgeState?) {
        self.userId = userId
        self.badgeState = badgeState
        alert = badgeState?.alert
    }

    func setAlert(userId: Int64, alert: BadgeAlert) {
        if self.userId == userId {
            self.alert = alert
            badgeState?.alert = alert
        }
    }
}

enum ChatListBanner {
    case badgeAlert
    case badgePitch
}

// Spec: spec/state.md#ChatModel
final class ChatModel: ObservableObject {
    @Published var onboardingStage: OnboardingStage?
    @Published var setDeliveryReceipts = false
    @Published var v3DBMigration: V3DBMigrationState = v3DBMigrationDefault.get()
    @Published var currentUser: User? {
        didSet {
            ThemeManager.applyTheme(currentThemeDefault.get())
        }
    }
    @Published var users: [UserInfo] = []
    @Published var chatInitialized = false
    @Published var chatRunning: Bool?
    @Published var chatDbChanged = false
    @Published var chatDbEncrypted: Bool?
    @Published var chatDbStatus: DBMigrationResult?
    @Published var ctrlInitInProgress: Bool = false
    @Published var chatInitError: String? = nil
    @Published var notificationResponse: UNNotificationResponse?
    // local authentication
    @Published var contentViewAccessAuthenticated: Bool = false
    @Published var laRequest: LocalAuthRequest?
    // list of chat "previews"
    @Published private(set) var chats: [Chat] = []
    @Published var deletedChats: Set<String> = []
    // current chat
    @Published var chatId: String?
    @Published var chatAgentConnId: String?
    @Published var chatSubStatus: SubscriptionStatus?
    @Published var openAroundItemId: ChatItem.ID? = nil
    @Published var chatToTop: String?
    @Published var creatingChannelId: String?
    @Published var groupMembers: [GMember] = []
    @Published var groupMembersIndexes: Dictionary<Int64, Int> = [:] // groupMemberId to index in groupMembers list
    @Published var membersLoaded = false
    // Runtime-only relay hostnames for pre-join channel display, not persisted — lost on app restart.
    // APIConnectPreparedGroup re-fetches fresh relays at connect time, so stale data doesn't affect join.
    @Published var channelRelayHostnames: [Int64: [String]] = [:]
    // items in the terminal view
    @Published var showingTerminal = false
    @Published var terminalItems: [TerminalItem] = []
    @Published var userAddress: UserContactLink?
    @Published var chatItemTTL: ChatItemTTL = .none
    @Published var appOpenUrl: URL?
    @Published var appOpenUrlLater: URL?
    @Published var deviceToken: DeviceToken?
    @Published var savedToken: DeviceToken?
    @Published var tokenRegistered = false
    @Published var reRegisterTknStatus: NtfTknStatus? = nil
    @Published var tokenStatus: NtfTknStatus?
    @Published var notificationMode = NotificationsMode.off
    @Published var notificationServer: String?
    @Published var notificationPreview: NotificationPreviewMode = ntfPreviewModeGroupDefault.get()
    // pending notification actions
    @Published var ntfContactRequest: NTFContactRequest?
    @Published var ntfCallInvitationAction: (ChatId, NtfCallAction)?
    // current WebRTC call
    @Published var callInvitations: Dictionary<ChatId, RcvCallInvitation> = [:]
    @Published var activeCall: Call?
    let callCommand: WebRTCCommandProcessor = WebRTCCommandProcessor()
    @Published var showCallView = false
    @Published var activeCallViewIsCollapsed = false
    // remote desktop
    // Spec: spec/architecture.md#remoteCtrlSession
    @Published var remoteCtrlSession: RemoteCtrlSession?
    // currently showing invitation
    @Published var showingInvitation: ShowingInvitation?
    @Published var migrationState: MigrationToState? = MigrationToDeviceState.makeMigrationState()
    // audio recording and playback
    @Published var stopPreviousRecPlay: URL? = nil // coordinates currently playing source
    @Published var draft: ComposeState?
    // chat id with chat scope, see draftChatId() - group chat and its support chats have the same chat id
    @Published var draftChatId: String?
    @Published var networkInfo = UserNetworkInfo(networkType: .other, online: true)
    // usage conditions
    @Published var conditions: ServerOperatorConditions = .empty

    var messageDelivery: Dictionary<Int64, () -> Void> = [:]

    var filesToDelete: Set<URL> = []

    // the banner kind the chat list showed this app session: it keeps the slot until restart, so dismissing it never puts
    // another in its place; only the badge alert shows regardless. Set while rendering, so not published.
    var chatListBanner: ChatListBanner?

    var fileToOpen: (fileId: Int64, chatId: String?, open: (CIFile) -> Void)?

    func bannerSlotFree(for banner: ChatListBanner) -> Bool {
        chatListBanner == nil || chatListBanner == banner
    }

    func openWhenReceived(_ file: CIFile, open: @escaping (CIFile) -> Void) {
        fileToOpen = (fileId: file.fileId, chatId: chatId, open: open)
    }

    func receivedFileToOpen(_ file: CIFile) -> Bool {
        if let f = fileToOpen { f.fileId == file.fileId && f.chatId == chatId } else { false }
    }

    func openReceivedFile(_ file: CIFile) {
        if let f = fileToOpen, receivedFileToOpen(file) {
            fileToOpen = nil
            f.open(file)
        }
    }

    static let shared = ChatModel()

    init() {
        unreadCollector.model = self
    }

    let im = ItemsModel.shared

    // ItemsModel for secondary chat view (such as support scope chat), as opposed to ItemsModel.shared used for primary chat
    @Published var secondaryIM: ItemsModel? = nil
    @Published var secondaryPendingInviteeChatOpened = false

    static var ok: Bool { ChatModel.shared.chatDbStatus == .ok }

    let ntfEnableLocal = true

    var ntfEnablePeriodic: Bool {
        notificationMode != .off
    }

    var activeRemoteCtrl: Bool {
        remoteCtrlSession?.active ?? false
    }

    var addressShortLinkDataSet: Bool {
        userAddress?.shortLinkDataSet ?? true
    }

    // Spec: spec/state.md#getUser
    func getUser(_ userId: Int64) -> User? {
        currentUser?.userId == userId
        ? currentUser
        : users.first { $0.user.userId == userId }?.user
    }

    func getUserIndex(_ user: User) -> Int? {
        users.firstIndex { $0.user.userId == user.userId }
    }

    // Spec: spec/state.md#updateUser
    func updateUser(_ user: User) {
        if let i = getUserIndex(user) {
            users[i].user = user
        }
        if currentUser?.userId == user.userId {
            currentUser = user
        }
    }

    // Spec: spec/state.md#removeUser
    func removeUser(_ user: User) {
        if let i = getUserIndex(user) {
            users.remove(at: i)
        }
    }

    func hasChat(_ id: String) -> Bool {
        chats.first(where: { $0.id == id }) != nil
    }

    // Spec: spec/state.md#getChat
    func getChat(_ id: String) -> Chat? {
        chats.first(where: { $0.id == id })
    }

    func getContactChat(_ contactId: Int64) -> Chat? {
        chats.first { chat in
            if case let .direct(contact) = chat.chatInfo {
                return contact.contactId == contactId
            } else {
                return false
            }
        }
    }

    func getGroupChat(_ groupId: Int64) -> Chat? {
        chats.first { chat in
            if case let .group(groupInfo, _) = chat.chatInfo {
                return groupInfo.groupId == groupId
            } else {
                return false
            }
        }
    }

    func populateGroupMembersIndexes() {
        groupMembersIndexes.removeAll()
        for (i, member) in groupMembers.enumerated() {
            groupMembersIndexes[member.groupMemberId] = i
        }
    }

    func getGroupMember(_ groupMemberId: Int64) -> GMember? {
        if let i = groupMembersIndexes[groupMemberId] {
            return groupMembers[i]
        }
        return nil
    }

    func loadGroupMembers(_ groupInfo: GroupInfo, updateView: @escaping () -> Void = {}) async {
        let groupMembers = await apiListMembers(groupInfo.groupId)
        await MainActor.run {
            if chatId == groupInfo.id {
                self.groupMembers = groupMembers.map { GMember.init($0) }
                self.populateGroupMembersIndexes()
                self.membersLoaded = true
                updateView()
            }
        }
    }

    private func getChatIndex(_ id: String) -> Int? {
        chats.firstIndex(where: { $0.id == id })
    }

    // Spec: spec/state.md#addChat
    func addChat(_ chat: Chat) {
        if chatId == nil {
            withAnimation { addChat_(chat, at: 0) }
        } else {
            addChat_(chat, at: 0)
        }
        popChatCollector.throttlePopChat(chat.chatInfo.id, currentPosition: 0)
    }

    func addChat_(_ chat: Chat, at position: Int = 0) {
        chats.insert(chat, at: position)
    }

    // Spec: spec/state.md#updateChatInfo
    func updateChatInfo(_ cInfo: ChatInfo) {
        if let i = getChatIndex(cInfo.id) {
            if case let .group(groupInfo, groupChatScope) = cInfo, groupChatScope != nil {
                chats[i].chatInfo = .group(groupInfo: groupInfo, groupChatScope: nil)
            } else {
                chats[i].chatInfo = cInfo
            }
            chats[i].created = Date.now
        }
    }

    func updateContactConnection(_ contactConnection: PendingContactConnection) {
        updateChat(.contactConnection(contactConnection: contactConnection))
    }

    func updateContact(_ contact: Contact) {
        updateChat(.direct(contact: contact), addMissing: contact.directOrUsed)
    }

    func updateContactConnectionStats(_ contact: Contact, _ connectionStats: ConnectionStats) {
        var updatedConn = contact.activeConn
        updatedConn?.connectionStats = connectionStats
        var updatedContact = contact
        updatedContact.activeConn = updatedConn
        updateContact(updatedContact)
    }

    func updateGroup(_ groupInfo: GroupInfo) {
        updateChat(.group(groupInfo: groupInfo, groupChatScope: nil))
    }

    private func updateChat(_ cInfo: ChatInfo, addMissing: Bool = true) {
        if hasChat(cInfo.id) {
            updateChatInfo(cInfo)
        } else if addMissing {
            addChat(Chat(chatInfo: cInfo, chatItems: []))
            ChatTagsModel.shared.addPresetChatTags(cInfo, ChatStats())
        }
    }

    private func _updateChat(_ id: ChatId, _ update: @escaping (Chat) -> Void) {
        if let i = getChatIndex(id) {
            // we need to separately update the chat object, as it is ObservedObject,
            // and chat in the list so the list view is updated...
            // simply updating chats[i] replaces the object without updating the current object in the list
            let chat = chats[i]
            update(chat)
            chats[i] = chat
        }
    }

    // Spec: spec/state.md#replaceChat
    func replaceChat(_ id: String, _ chat: Chat) {
        if let i = getChatIndex(id) {
            chats[i] = chat
        } else {
            // invalid state, correcting
            chats.insert(chat, at: 0)
        }
    }

    func updateChats(_ newChats: [ChatData], keepingChatId: String? = nil) {
        if let keepingChatId,
           let chatToKeep = getChat(keepingChatId),
           let i = newChats.firstIndex(where: { $0.id == keepingChatId }) {
            let remainingNewChats = Array(newChats[..<i] + newChats[(i + 1)...])
            chats = [chatToKeep] + remainingNewChats.map { Chat($0) }
        } else {
            chats = newChats.map { Chat($0) }
        }
        NtfManager.shared.setNtfBadgeCount(totalUnreadCountForAllUsers())
        popChatCollector.clear()
        // POPOPX anti-theft module four: this core step has just refreshed the chat list into the look of "this account has no chats at all",
        // and the simulated chats are added back here. It starts a Task to the main actor inside itself and returns on the spot when not loaded,
        // so on a device that has not switched this feature on it is one idle spin; it cannot be called synchronously -- the callers of `updateChats` span several actors.
        PopopxDecoyProfileGenerator.hostChatListRefreshed()
        // The preview is a second reader of the same ledger criterion: the per-chat sweep only runs when
        // a conversation is opened, so an already-stored duplicate copy would keep its preview — and its
        // banner weight — until then. Rebuilding the owner map here is what makes the chat list agree
        // with the conversation on the very first frame.
        popopxRefreshDuplicateInboundFilter()
        // The same rebuild drops the standalone bridge-incoming chats: the core store has no rows for
        // them, so they are re-added from the synthetic ledger right after the list is replaced.
        popopxReattachBridgeIncomingChats()
        // Paired hardware-node chats live in the same synthetic ledger and are dropped by the same rebuild.
        popopxReattachHardwareChats()
        // And it drops the preview rows the synthetic ledgers own (offline replies and unsettled
        // optimistic sends), leaving the row on the last core item until the chat is opened.
        popopxApplySyntheticListPreviews()
        syntheticUnreadKeys.removeAll()
    }

    /// Overlays the newest synthetic-ledger row of each chat onto the list model's preview item and
    /// moves the chat to its timestamp position, so the list agrees with the conversation timeline.
    /// The row is appended rather than replacing the core preview item, which stays in place for
    /// `unreadIdsExcludingTimed`.
    func applySyntheticListPreviews(_ previews: [ChatId: ChatItem]) {
        var moved: [ChatId: ChatItem] = [:]
        for (chatId, item) in previews {
            guard let chat = getChat(chatId),
                  item.meta.itemTs > Self.previewTs(chat)
            else { continue }
            chat.chatItems.append(item)
            moved[chatId] = item
        }
        guard !moved.isEmpty else { return }
        let winners = chats.enumerated()
            .filter { moved[$0.element.id] != nil }
            .sorted { lhs, rhs in
                let left = Self.previewTs(lhs.element)
                let right = Self.previewTs(rhs.element)
                return left != right ? left > right : lhs.offset < rhs.offset
            }
            .map(\.element)
        var ordered = chats.filter { moved[$0.id] == nil }
        for winner in winners {
            let ts = Self.previewTs(winner)
            let at = ordered.firstIndex(where: { Self.previewTs($0) < ts }) ?? ordered.endIndex
            ordered.insert(winner, at: at)
        }
        chats = ordered
    }

    private static func previewTs(_ chat: Chat) -> Date {
        chat.chatItems.last?.meta.itemTs ?? chat.chatInfo.chatTs
    }

//    func addGroup(_ group: POPOPXChat.Group) {
//        groups[group.groupInfo.id] = group
//    }

    func addChatItem(_ chatInfo: ChatInfo, _ cItem: ChatItem) {
        // updates membersRequireAttention
        let cInfo: ChatInfo
        if case let .direct(contact) = chatInfo, contact.chatDeleted {
            // mark chat non deleted
            var updatedContact = contact
            updatedContact.chatDeleted = false
            cInfo = .direct(contact: updatedContact)
        } else {
            cInfo = chatInfo
        }
        updateChatInfo(cInfo)
        // update chat list
        if let i = getChatIndex(cInfo.id) {
            // update preview
            if cInfo.groupChatScope() == nil || cInfo.groupInfo?.membership.memberPending ?? false {
                chats[i].chatItems = switch cInfo {
                case .group:
                    if let currentPreviewItem = chats[i].chatItems.first {
                        if cItem.meta.itemTs >= currentPreviewItem.meta.itemTs {
                            [cItem]
                        } else {
                            [currentPreviewItem]
                        }
                    } else {
                        [cItem]
                    }
                default:
                    [cItem]
                }
                if case .rcvNew = cItem.meta.itemStatus {
                    unreadCollector.changeUnreadCounter(cInfo.id, by: 1, unreadMentions: cItem.meta.userMention ? 1 : 0)
                    if cItem.id < 0, let key = Self.syntheticUnreadKey(cItem) {
                        syntheticUnreadKeys[cInfo.id, default: []].insert(key)
                    }
                }
            }
            // pop chat
            popChatCollector.throttlePopChat(cInfo.id, currentPosition: i)
        } else {
            if cInfo.groupChatScope() == nil {
                addChat(Chat(chatInfo: cInfo, chatItems: [cItem]))
            } else {
                addChat(Chat(chatInfo: cInfo, chatItems: []))
            }
        }
        // add to current scope
        if let ciIM = getCIItemsModel(cInfo, cItem) {
            _ = _upsertChatItem(ciIM, cInfo, cItem)
        }
        mirrorToDeviceSync(cInfo, cItem)
    }

    /// Feeds the desktop mirror (「已关联设备」). The extractor runs synchronously because
    /// `ChatItem`/`ChatInfo` are not Sendable; only a `Sendable` slice crosses the hop to the
    /// manager's main-actor isolation. This is the iOS substitute for the Android port's 1.5 s
    /// model poll — see `PopopxDeviceSyncManager` for why polling cannot work here.
    private func mirrorToDeviceSync(_ cInfo: ChatInfo, _ cItem: ChatItem) {
        guard let event = deviceSyncEvent(cInfo, cItem) else { return }
        Task { @MainActor in PopopxDeviceSyncManager.shared.noteModelEvent(event) }
    }

    private func deviceSyncEvent(_ cInfo: ChatInfo, _ cItem: ChatItem) -> PopopxDeviceSyncItemEvent? {
        // An optimistic outbound row is a display promise, not a database row: it disappears locally
        // the moment the real send is written, so mirroring it would leave the paired desktop holding a
        // message it can never load back. The same goes for every negative-id synthetic row, including
        // the ones that have advanced to single or double ticks.
        if cItem.id < 0 { return nil }
        if case .sndQueued = cItem.meta.itemStatus { return nil }
        let text: String
        switch cItem.content {
        case let .sndMsgContent(mc), let .rcvMsgContent(mc):
            text = mc.text
        default:
            return nil
        }
        let author: String?
        if case let .groupRcv(member) = cItem.chatDir { author = member.memberId } else { author = nil }
        var isSndRcvd = false
        if case .sndRcvd = cItem.meta.itemStatus { isSndRcvd = true }
        return PopopxDeviceSyncItemEvent(
            apiId: cInfo.apiId,
            isGroup: cInfo.groupInfo != nil,
            isChannel: cInfo.groupInfo?.isChannel ?? false,
            itemId: cItem.id,
            tsMs: Int64(cItem.meta.itemTs.timeIntervalSince1970 * 1000),
            text: text,
            sent: cItem.chatDir.sent,
            authorMemberId: author,
            isDeleted: cItem.meta.itemDeleted != nil || cItem.isDeletedContent,
            isSndRcvd: isSndRcvd
        )
    }

    func getCIItemsModel(_ cInfo: ChatInfo, _ ci: ChatItem) -> ItemsModel? {
        let cInfoScope = cInfo.groupChatScope()
        return if let cInfoScope = cInfoScope {
            switch (cInfoScope, secondaryIM?.secondaryIMFilter) {
            case let (.memberSupport, .some(.groupChatScopeContext(groupScopeInfo))):
                // Chat with member or Chat with admins opened (secondaryIM has .groupChatScopeContext filter), cInfo has matching scope
                (cInfo.id == chatId && sameChatScope(cInfoScope, groupScopeInfo.toChatScope())) ? secondaryIM : nil

            case let (.memberSupport, .some(.msgContentTagContext(contentTag))):
                // Reports view opened (secondaryIM has .msgContentTagContext(.report) filter), we process event (cInfo has proper .memberSupport scope)
                (cInfo.id == chatId && ci.isReport && contentTag == .report) ? secondaryIM : nil

            case let (.reports, .some(.msgContentTagContext(contentTag))):
                // Reports view opened (secondaryIM has .msgContentTagContext(.report) filter), we process user action (cInfo has surrogate .reports scope)
                (cInfo.id == chatId && ci.isReport && contentTag == .report) ? secondaryIM : nil
            default:
                nil
            }
        } else {
            cInfo.id == chatId ? im : nil
        }
    }

    func upsertChatItem(_ cInfo: ChatInfo, _ cItem: ChatItem) -> Bool {
        // update chat list
        var itemAdded: Bool = false
        if cInfo.groupChatScope() == nil {
            if let chat = getChat(cInfo.id) {
                if let pItem = chat.chatItems.last {
                    if pItem.id == cItem.id || (chatId == cInfo.id && im.reversedChatItems.first(where: { $0.id == cItem.id }) == nil) {
                        chat.chatItems = [cItem]
                    }
                } else {
                    chat.chatItems = [cItem]
                }
            } else {
                addChat(Chat(chatInfo: cInfo, chatItems: [cItem]))
                itemAdded = true
            }
            if cItem.isDeletedContent || cItem.meta.itemDeleted != nil {
                VoiceItemState.stopVoiceInChatView(cInfo, cItem)
            }
        }
        // update current scope
        if let ciIM = getCIItemsModel(cInfo, cItem) {
            itemAdded = _upsertChatItem(ciIM, cInfo, cItem)
        }
        mirrorToDeviceSync(cInfo, cItem)
        return itemAdded
    }

    private func _upsertChatItem(_ ciIM: ItemsModel, _ cInfo: ChatInfo, _ cItem: ChatItem) -> Bool {
        if let i = getChatItemIndex(ciIM, cItem) {
            let oldStatus = ciIM.reversedChatItems[i].meta.itemStatus
            let newStatus = cItem.meta.itemStatus
            var ci = cItem
            if shouldKeepOldSndCIStatus(oldStatus: oldStatus, newStatus: newStatus) {
                ci.meta.itemStatus = oldStatus
            }
            _updateChatItem(ciIM: ciIM, at: i, with: ci)
            ChatItemDummyModel.shared.sendUpdate() // TODO [knocking] review what's this
            return false
        } else {
            ciIM.reversedChatItems.insert(cItem, at: hasLiveDummy ? 1 : 0)
            ciIM.chatState.itemAdded((cItem.id, cItem.isRcvNew), hasLiveDummy ? 1 : 0)
            ciIM.itemAdded = true
            ChatItemDummyModel.shared.sendUpdate()
            return true
        }

        func itemAnimation() -> Animation? {
            switch cItem.chatDir {
            case .directSnd, .groupSnd: return cItem.meta.isLive ? nil : .default
            default: return .default
            }
        }
    }

    func updateChatItem(_ cInfo: ChatInfo, _ cItem: ChatItem, status: CIStatus? = nil) {
        if let ciIM = getCIItemsModel(cInfo, cItem),
           let i = getChatItemIndex(ciIM, cItem) {
            withConditionalAnimation {
                _updateChatItem(ciIM: ciIM, at: i, with: cItem)
            }
        }
    }

    private func _updateChatItem(ciIM: ItemsModel, at i: Int, with cItem: ChatItem) {
        var ci = cItem
        // A status/reaction update replaces the whole row with the core copy, whose itemTs is the
        // flush time for a backlog message; never let an update move an earlier display clock forward,
        // or the re-rendered bubble loses its original minute label (the same-minute group only labels
        // the newest row).
        if ciIM.reversedChatItems[i].meta.itemTs < ci.meta.itemTs {
            ci.meta.itemTs = ciIM.reversedChatItems[i].meta.itemTs
        }
        ciIM.reversedChatItems[i] = ci
        ciIM.reversedChatItems[i].viewTimestamp = .now
    }

    func getChatItemIndex(_ ciIM: ItemsModel, _ cItem: ChatItem) -> Int? {
        ciIM.reversedChatItems.firstIndex(where: { $0.id == cItem.id })
    }

    /// Drops the in-memory rows synthesized from the persisted inbox ledger once the main SMP copy
    /// with the same shared message id lands (the database row replaces them).
    func removeSyntheticChatItems(sharedMessageId: String) {
        let key = sharedMessageId.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !key.isEmpty else { return }
        var models: [ItemsModel] = [im]
        if let secondaryIM { models.append(secondaryIM) }
        for itemsModel in models {
            itemsModel.reversedChatItems.removeAll { item in
                item.id < 0 &&
                    item.meta.itemSharedMsgId?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() == key
            }
        }
        // A synthetic row counted +1 unread when it was rendered; the main copy that supersedes it
        // carries its own +1, so the stale increment has to leave with the row.
        for chatId in Array(syntheticUnreadKeys.keys) where syntheticUnreadKeys[chatId]?.contains(key) == true {
            syntheticUnreadKeys[chatId]?.remove(key)
            if syntheticUnreadKeys[chatId]?.isEmpty == true {
                syntheticUnreadKeys.removeValue(forKey: chatId)
            }
            unreadCollector.changeUnreadCounter(chatId, by: -1, unreadMentions: 0)
        }
    }

    func removeChatItem(_ cInfo: ChatInfo, _ cItem: ChatItem) {
        // update chat list
        if cInfo.groupChatScope() == nil {
            if cItem.isRcvNew {
                unreadCollector.changeUnreadCounter(cInfo.id, by: -1, unreadMentions: cItem.meta.userMention ? -1 : 0)
            }
            if cItem.id < 0, let key = Self.syntheticUnreadKey(cItem) {
                syntheticUnreadKeys[cInfo.id]?.remove(key)
                if syntheticUnreadKeys[cInfo.id]?.isEmpty == true {
                    syntheticUnreadKeys.removeValue(forKey: cInfo.id)
                }
            }
            // update previews
            if let chat = getChat(cInfo.id) {
                if let pItem = chat.chatItems.last, pItem.id == cItem.id {
                    chat.chatItems = [ChatItem.deletedItemDummy()]
                }
            }
        }
        // remove from current scope
        if let ciIM = getCIItemsModel(cInfo, cItem) {
            if let i = getChatItemIndex(ciIM, cItem) {
                withAnimation {
                    let item = ciIM.reversedChatItems.remove(at: i)
                    ciIM.chatState.itemsRemoved([(item.id, i, item.isRcvNew)], im.reversedChatItems.reversed())
                }
            }
        }
        VoiceItemState.stopVoiceInChatView(cInfo, cItem)
    }

    func removeMemberItems(_ removedMember: GroupMember, byMember: GroupMember, _ groupInfo: GroupInfo) {
        // Mirrors backend groupFeatureMemberAllowed: fullDelete may be role-gated in business groups.
        let fullDeletePref = groupInfo.fullGroupPreferences.fullDelete
        let fullDelete = fullDeletePref.on
            && byMember.memberRole >= (fullDeletePref.role ?? .observer)
        if chatId == groupInfo.id {
            if fullDelete {
                var removed: [(Int64, Int, Bool)] = []
                let cInfo = ChatInfo.group(groupInfo: groupInfo, groupChatScope: nil)
                var i = im.reversedChatItems.count - 1
                while i >= 0 {
                    let item = im.reversedChatItems[i]
                    if isRemovedMemberItem(item) {
                        if item.isRcvNew {
                            unreadCollector.changeUnreadCounter(groupInfo.id, by: -1, unreadMentions: item.meta.userMention ? -1 : 0)
                        }
                        if item.isActiveReport {
                            decreaseGroupReportsCounter(groupInfo.id)
                        }
                        VoiceItemState.stopVoiceInChatView(cInfo, item)
                        removed.append((item.id, i, item.isRcvNew))
                        im.reversedChatItems.remove(at: i)
                    }
                    i -= 1
                }
                if !removed.isEmpty {
                    im.chatState.itemsRemoved(removed.reversed(), im.reversedChatItems.reversed())
                }
            } else {
                for i in 0..<im.reversedChatItems.count {
                    if let updatedItem = markedUpdatedItem(im.reversedChatItems[i]) {
                        _updateChatItem(ciIM: im, at: i, with: updatedItem) // TODO [knocking] review: use getCIItemsModel?
                    }
                }
            }
        } else if let chat = getChat(groupInfo.id), chat.chatItems.count > 0 {
            let preview = chat.chatItems[0]
            if isRemovedMemberItem(preview) {
                if fullDelete {
                    chat.chatItems = [ChatItem.deletedItemDummy()]
                } else if let updatedItem = markedUpdatedItem(preview) {
                    chat.chatItems = [updatedItem]
                }
            }
        }

        func isRemovedMemberItem(_ item: ChatItem) -> Bool {
            switch item.chatDir {
            case .groupSnd: return removedMember.groupMemberId == groupInfo.membership.groupMemberId
            case let .groupRcv(groupMember): return groupMember.groupMemberId == removedMember.groupMemberId
            default: return false
            }
        }

        func markedUpdatedItem(_ item: ChatItem) -> ChatItem? {
            guard isRemovedMemberItem(item) else { return nil }
            var updatedItem = item
            updatedItem.meta.itemDeleted = .moderated(deletedTs: Date.now, byGroupMember: byMember)
            if item.isActiveReport {
                decreaseGroupReportsCounter(groupInfo.id)
            }
            return updatedItem
        }
    }

    func nextChatItemData<T>(_ chatItemId: Int64, previous: Bool, map: @escaping (ChatItem) -> T?) -> T? {
        guard var i = im.reversedChatItems.firstIndex(where: { $0.id == chatItemId }) else { return nil }
        if previous {
            while i < im.reversedChatItems.count - 1 {
                i += 1
                if let res = map(im.reversedChatItems[i]) { return res }
            }
        } else {
            while i > 0 {
                i -= 1
                if let res = map(im.reversedChatItems[i]) { return res }
            }
        }
        return nil
    }

    func updateCurrentUser(_ newProfile: Profile, _ preferences: FullPreferences? = nil) {
        if let current = currentUser {
            currentUser?.profile = toLocalProfile(current.profile.profileId, newProfile, "")
            currentUser?.profile.localBadge = current.profile.localBadge
            currentUser?.profile.contactDomainVerified = current.profile.contactDomainVerified
            if let preferences = preferences {
                currentUser?.fullPreferences = preferences
            }
            if let current = currentUser, let i = users.firstIndex(where: { $0.user.userId == current.userId }) {
                users[i].user = current
            }
        }
    }

    func updateCurrentUserUiThemes(uiThemes: ThemeModeOverrides?) {
        guard var current = currentUser, current.uiThemes != uiThemes else { return }
        current.uiThemes = uiThemes
        let i = users.firstIndex(where: { $0.user.userId == current.userId })
        if let i {
            users[i].user = current
        }
        currentUser = current
    }

    func addLiveDummy(_ chatInfo: ChatInfo) -> ChatItem {
        let cItem = ChatItem.liveDummy(chatInfo.chatType)
        withAnimation {
            im.reversedChatItems.insert(cItem, at: 0)
            im.chatState.itemAdded((cItem.id, cItem.isRcvNew), 0)
            im.itemAdded = true
        }
        return cItem
    }

    func removeLiveDummy(animated: Bool = true) {
        if hasLiveDummy {
            if animated {
                withAnimation { _ = im.reversedChatItems.removeFirst() }
            } else {
                _ = im.reversedChatItems.removeFirst()
            }
        }
    }

    private var hasLiveDummy: Bool {
        im.reversedChatItems.first?.isLiveDummy == true
    }

    func markAllChatItemsRead(_ chatIM: ItemsModel, _ cInfo: ChatInfo) {
        syntheticUnreadKeys.removeValue(forKey: cInfo.id)
        // update preview
        _updateChat(cInfo.id) { chat in
            self.decreaseUnreadCounter(user: self.currentUser!, chat: chat)
            ChatTagsModel.shared.markChatTagRead(chat)
            chat.chatStats = ChatStats()
        }
        // update current chat
        if chatId == cInfo.id {
            var i = 0
            while i < im.reversedChatItems.count {
                markChatItemRead_(chatIM, i)
                i += 1
            }
            im.chatState.itemsRead(nil, im.reversedChatItems.reversed())
        }
        // The whole chat was marked read, so every synthetic ledger entry it owns is read too; a
        // main SMP copy superseding one later must not bring an unread badge back.
        if cInfo.chatType == .direct {
            let contactId = cInfo.apiId
            Task { await popopxMarkSyntheticInboxRead(contactId: contactId) }
        }
    }

    /// When a loaded unread timed item exists, the ids an explicit "mark chat read" may send for
    /// bulk marking - the timed one keeps waiting for its row. nil when the chat-level read is safe.
    static func unreadIdsExcludingTimed(_ items: [ChatItem]) -> [ChatItem.ID]? {
        var anyTimed = false
        var ids: [ChatItem.ID] = []
        for item in items where item.isRcvNew {
            if item.isUnreadTimed {
                anyTimed = true
            } else {
                ids.append(item.id)
            }
        }
        return anyTimed ? ids : nil
    }
    func markChatUnread(_ cInfo: ChatInfo, unreadChat: Bool = true) {
        _updateChat(cInfo.id) { chat in
            let wasUnread = chat.unreadTag
            chat.chatStats.unreadChat = unreadChat
            ChatTagsModel.shared.updateChatTagRead(chat, wasUnread: wasUnread)
        }
    }

    func clearChat(_ cInfo: ChatInfo) {
        syntheticUnreadKeys.removeValue(forKey: cInfo.id)
        // clear preview
        if let chat = getChat(cInfo.id) {
            self.decreaseUnreadCounter(user: self.currentUser!, chat: chat)
            chat.chatItems = []
            ChatTagsModel.shared.markChatTagRead(chat)
            chat.chatStats = ChatStats()
            chat.chatInfo = cInfo
        }
        // clear current chat
        if chatId == cInfo.id {
            im.reversedChatItems = []
            im.chatState.clear()
        }
    }

    func markChatItemsRead(_ chatIM: ItemsModel, _ cInfo: ChatInfo, _ itemIds: [ChatItem.ID], _ mentionsRead: Int) {
        var syntheticReadKeys: Set<String> = []
        if self.chatId == cInfo.id {
            var unreadItemIds: Set<ChatItem.ID> = []
            var i = 0
            var ids = Set(itemIds)
            while i < chatIM.reversedChatItems.count && !ids.isEmpty {
                let item = chatIM.reversedChatItems[i]
                if ids.contains(item.id) && item.isRcvNew {
                    markChatItemRead_(chatIM, i)
                    unreadItemIds.insert(item.id)
                    ids.remove(item.id)
                    if item.id < 0, let key = Self.syntheticUnreadKey(item) {
                        syntheticReadKeys.insert(key)
                    }
                }
                i += 1
            }
            chatIM.chatState.itemsRead(unreadItemIds, chatIM.reversedChatItems.reversed())
        } else {
            // A list-row mark-read passes preview ids: a synthetic preview row is not in an open
            // timeline, so its shared id has to come from the preview itself.
            for item in getChat(cInfo.id)?.chatItems ?? [] where item.id < 0 && itemIds.contains(item.id) {
                if let key = Self.syntheticUnreadKey(item) { syntheticReadKeys.insert(key) }
            }
        }
        if !syntheticReadKeys.isEmpty {
            let keys = syntheticReadKeys
            _ = clearSyntheticUnread(cInfo, sharedMessageIds: Array(keys))
            Task {
                for key in keys {
                    await popopxMarkSyntheticInboxRead(sharedMessageId: key)
                }
            }
        }
        // Synthetic rows were accounted for by `clearSyntheticUnread` against the ledger keys; only
        // core rows go through the debounced collector, otherwise a negative id would subtract a
        // second time (or, for a row that never existed in the item table, subtract nothing real).
        let coreCount = itemIds.filter { $0 > 0 }.count
        if coreCount > 0 {
            self.unreadCollector.changeUnreadCounter(cInfo.id, by: -coreCount, unreadMentions: -mentionsRead)
        }
    }

    /// Releases the +1 unread increments a chat still carries for synthetic rows whose shared ids
    /// are now read (the timeline marked them read, or the ledger reload rendered them as read).
    /// Pending increments are cancelled before the debounced write lands; already-applied ones are
    /// subtracted from the list snapshot right away. Idempotent: a key leaves the ledger on first
    /// clear, so a second call for the same ids changes nothing and returns 0.
    @discardableResult
    func clearSyntheticUnread(_ cInfo: ChatInfo, sharedMessageIds: [String]) -> Int {
        let keys = Set(sharedMessageIds.compactMap { Self.normalizedSyntheticKey($0) })
        guard !keys.isEmpty, var tracked = syntheticUnreadKeys[cInfo.id] else { return 0 }
        let cleared = tracked.intersection(keys)
        guard !cleared.isEmpty else { return 0 }
        tracked.subtract(cleared)
        if tracked.isEmpty {
            syntheticUnreadKeys.removeValue(forKey: cInfo.id)
        } else {
            syntheticUnreadKeys[cInfo.id] = tracked
        }
        let taken = unreadCollector.takeBackPending(cInfo.id, unread: cleared.count, mentions: 0)
        let applied = cleared.count - taken.unread
        if applied > 0, let i = getChatIndex(cInfo.id) {
            changeUnreadCounter(i, by: -applied, unreadMentions: 0)
        }
        return cleared.count
    }

    private let unreadCollector = UnreadCollector()

    /// Shared message ids of negative-id synthetic rows that currently contribute +1 to their
    /// chat's unread counter. Dropping such a row (the main SMP copy supersedes it, the user reads
    /// or deletes it, the chat clears or the list reloads from core) takes the increment with it.
    private var syntheticUnreadKeys: [ChatId: Set<String>] = [:]

    private static func normalizedSyntheticKey(_ raw: String?) -> String? {
        guard let raw else { return nil }
        let key = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return key.isEmpty ? nil : key
    }

    private static func syntheticUnreadKey(_ item: ChatItem) -> String? {
        normalizedSyntheticKey(item.meta.itemSharedMsgId)
    }

    class UnreadCollector {
        private let subject = PassthroughSubject<Void, Never>()
        private var bag = Set<AnyCancellable>()
        private var unreadCounts: [ChatId: (unread: Int, mentions: Int)] = [:]
        /// The model whose snapshot the debounced write lands on. A `ChatModel()` that is not
        /// `shared` (unit tests) then gets its own counter instead of writing into the global one.
        weak var model: ChatModel?

        init() {
            subject
                .debounce(for: 1, scheduler: DispatchQueue.main)
                .sink { [weak self] in
                    guard let self, let m = self.model else { return }
                    for (chatId, (unread, mentions)) in self.unreadCounts {
                        if unread != 0 || mentions != 0, let i = m.getChatIndex(chatId) {
                            m.changeUnreadCounter(i, by: unread, unreadMentions: mentions)
                        }
                    }
                    self.unreadCounts = [:]
                }
                .store(in: &bag)
        }

        func changeUnreadCounter(_ chatId: ChatId, by count: Int, unreadMentions: Int) {
            let (unread, mentions) = self.unreadCounts[chatId] ?? (0, 0)
            self.unreadCounts[chatId] = (unread + count, mentions + unreadMentions)
            subject.send()
        }

        /// Cancels pending (not yet debounced) increments for a chat and reports how much was taken
        /// back. A counter that was already applied is not here; the caller subtracts that part.
        func takeBackPending(_ chatId: ChatId, unread count: Int, mentions: Int) -> (unread: Int, mentions: Int) {
            guard let (unread, mentions0) = unreadCounts[chatId] else { return (0, 0) }
            let takenUnread = min(max(0, count), max(0, unread))
            let takenMentions = min(max(0, mentions), max(0, mentions0))
            let remainingUnread = unread - takenUnread
            let remainingMentions = mentions0 - takenMentions
            if remainingUnread == 0 && remainingMentions == 0 {
                unreadCounts.removeValue(forKey: chatId)
            } else {
                unreadCounts[chatId] = (remainingUnread, remainingMentions)
            }
            return (takenUnread, takenMentions)
        }
    }

    let popChatCollector = PopChatCollector()

    class PopChatCollector {
        private let subject = PassthroughSubject<Void, Never>()
        private var bag = Set<AnyCancellable>()
        private var chatsToPop: [ChatId: Date] = [:]
        private let popTsComparator = KeyPathComparator<Chat>(\.popTs, order: .reverse)

        init() {
            subject
                .throttle(for: 2, scheduler: DispatchQueue.main, latest: true)
                .sink { self.popCollectedChats() }
                .store(in: &bag)
        }

        func throttlePopChat(_ chatId: ChatId, currentPosition: Int) {
            let m = ChatModel.shared
            if currentPosition > 0 && m.chatId == chatId {
                m.chatToTop = chatId
            }
            if currentPosition > 0 || !chatsToPop.isEmpty {
                chatsToPop[chatId] = Date.now
                subject.send()
            }
        }

        func clear() {
            chatsToPop = [:]
        }

        func popCollectedChats() {
            let m = ChatModel.shared
            var ixs: IndexSet = []
            var chs: [Chat] = []
            // collect chats that received updates
            for (chatId, popTs) in self.chatsToPop {
                // Currently opened chat is excluded, removing it from the list would navigate out of it
                // It will be popped to top later when user exits from the list.
                if m.chatId != chatId, let i = m.getChatIndex(chatId) {
                    ixs.insert(i)
                    let ch = m.chats[i]
                    ch.popTs = popTs
                    chs.append(ch)
                }
            }

            let removeInsert = {
                m.chats.remove(atOffsets: ixs)
                // sort chats by pop timestamp in descending order
                m.chats.insert(contentsOf: chs.sorted(using: self.popTsComparator), at: 0)
            }

            if m.chatId == nil {
                withAnimation { removeInsert() }
            } else {
                removeInsert()
            }

            self.chatsToPop = [:]
        }
    }

    private func markChatItemRead_(_ chatIM: ItemsModel, _ i: Int) {
        let meta = chatIM.reversedChatItems[i].meta
        if case .rcvNew = meta.itemStatus {
            chatIM.reversedChatItems[i].meta.itemStatus = .rcvRead
            chatIM.reversedChatItems[i].viewTimestamp = .now
            if meta.itemLive != true, let ttl = meta.itemTimed?.ttl {
                chatIM.reversedChatItems[i].meta.itemTimed?.deleteAt = .now + TimeInterval(ttl)
            }
        }
    }

    func changeUnreadCounter(_ chatIndex: Int, by count: Int, unreadMentions: Int) {
        // The hidden operator channel never raises a red dot: every list filters it, so an increment
        // here would surface only as an app-icon badge nobody can explain. The recomputed total
        // (`totalUnreadCountForAllUsers`) already skips the same chats; this gate is the incremental half.
        if PopopxSystemChatFilter.hides(chats[chatIndex].chatInfo, refs: systemConfigChatRefs()) { return }
        let wasUnread = chats[chatIndex].unreadTag
        let stats = chats[chatIndex].chatStats
        chats[chatIndex].chatStats.unreadCount = stats.unreadCount + count
        chats[chatIndex].chatStats.unreadMentions = stats.unreadMentions + unreadMentions
        ChatTagsModel.shared.updateChatTagRead(chats[chatIndex], wasUnread: wasUnread)
        changeUnreadCounter(user: currentUser!, by: count)
    }

    func increaseUnreadCounter(user: any UserLike) {
        changeUnreadCounter(user: user, by: 1)
    }

    func decreaseUnreadCounter(user: any UserLike, chat: Chat) {
        let by = chat.chatInfo.chatSettings?.enableNtfs == .mentions
                ? chat.chatStats.unreadMentions
                : chat.chatStats.unreadCount
        decreaseUnreadCounter(user: user, by: by)
    }

    func decreaseUnreadCounter(user: any UserLike, by: Int = 1) {
        changeUnreadCounter(user: user, by: -by)
    }

    private func changeUnreadCounter(user: any UserLike, by: Int) {
        if let i = users.firstIndex(where: { $0.user.userId == user.userId }) {
            users[i].unreadCount += by
        }
        NtfManager.shared.changeNtfBadgeCount(by: by)
    }

    // Spec: spec/state.md#totalUnreadCountForAllUsers
    func totalUnreadCountForAllUsers() -> Int {
        var unread: Int = 0
        // System config chats for the current user, to be excluded from badge count.
        let systemConfigRefs = systemConfigChatRefs()
        for chat in chats {
            // Skip system config chats — the shared gate also catches the channel's name marker,
            // so an unsilenced or re-joined channel never counts toward the badge.
            if PopopxSystemChatFilter.hides(chat.chatInfo, refs: systemConfigRefs) { continue }
            switch chat.chatInfo.chatSettings?.enableNtfs {
            case .all: unread += chat.chatStats.unreadCount
            case .mentions: unread += chat.chatStats.unreadMentions
            default: ()
            }
        }
        for u in users {
            if !u.user.activeUser {
                unread += u.unreadCount
            }
        }
        return unread
    }

    /// The typed system config conversations for the current profile.
    ///
    /// Reading the store is also where the legacy untyped entry migrates: each bare id is resolved
    /// against the chats loaded so far, so an id whose chat is not loaded yet simply stays pending
    /// and is retried on the next read. The silenced flag is the signature of the conversation this
    /// mechanism joined — it is silenced on join — and the migration resolves a legacy id only when
    /// exactly one chat of that number is silenced. Two silenced chats of the same number, or none,
    /// resolve to nothing: hiding the wrong conversation would hide a user's own chat, so that
    /// direction is never taken.
    ///
    /// A stored ref additionally hides a chat only while that chat still carries the silenced flag.
    /// Refs can outlive the chats they named — a re-created profile restarts the id sequences while
    /// the App Group defaults survive — and a number alone is what used to hide a user's own group;
    /// the flag check makes such a stale ref inert instead of hiding an unrelated conversation.
    func systemConfigChatRefs() -> Set<PopopxSystemChatRef> {
        guard let userId = currentUser?.userId else { return [] }
        let stored = PopopxServerConfigStore.systemConfigChatRefs(for: userId) { [weak self] id in
            self?.resolveLegacySystemConfigRef(id)
        }
        return stored.filter { ref in
            chats.contains { chat in
                // `MsgFilter.none` spelled out: a bare `.none` here would resolve to `Optional.none`,
                // turning the test into "settings are nil" and passing a chat that is not silenced.
                PopopxSystemChatRef(chatType: chat.chatInfo.chatType, apiId: chat.chatInfo.apiId) == ref
                    && chat.chatInfo.chatSettings?.enableNtfs == MsgFilter.none
            }
        }
    }

    private func resolveLegacySystemConfigRef(_ id: Int64) -> PopopxSystemChatRef? {
        let directSilenced = chats.first {
            $0.chatInfo.chatType == .direct && $0.chatInfo.apiId == id
        }?.chatInfo.chatSettings?.enableNtfs == MsgFilter.none
        let groupSilenced = chats.first {
            $0.chatInfo.chatType == .group && $0.chatInfo.apiId == id
        }?.chatInfo.chatSettings?.enableNtfs == MsgFilter.none
        guard directSilenced != groupSilenced else { return nil }
        return directSilenced ? .contact(id) : .group(id)
    }

    func increaseGroupReportsCounter(_ chatId: ChatId) {
        changeGroupReportsCounter(chatId, 1)
    }

    func decreaseGroupReportsCounter(_ chatId: ChatId, by: Int = 1) {
        changeGroupReportsCounter(chatId, -by)
    }

    private func changeGroupReportsCounter(_ chatId: ChatId, _ by: Int = 0) {
        if by == 0 { return }

        if let i = getChatIndex(chatId) {
            let chat = chats[i]
            let wasReportsCount = chat.chatStats.reportsCount
            chat.chatStats.reportsCount = max(0, chat.chatStats.reportsCount + by)
            let nowReportsCount = chat.chatStats.reportsCount
            let by = wasReportsCount == 0 && nowReportsCount > 0 ? 1 : (wasReportsCount > 0 && nowReportsCount == 0) ? -1 : 0
            ChatTagsModel.shared.changeGroupReportsTag(by)
        }
    }

    // this function analyses "connected" events and assumes that each member will be there only once
    func getConnectedMemberNames(_ chatItem: ChatItem) -> (Int, [String]) {
        var count = 0
        var ns: [String] = []
        if let ciCategory = chatItem.mergeCategory,
           var i = getChatItemIndex(im, chatItem) { // TODO [knocking] review: use getCIItemsModel?
            while i < im.reversedChatItems.count {
                let ci = im.reversedChatItems[i]
                if ci.mergeCategory != ciCategory { break }
                if let m = ci.memberConnected {
                    ns.append(m.displayName)
                }
                count += 1
                i += 1
            }
        }
        return (count, ns)
    }

    // returns the index of the passed item and the next item (it has smaller index)
    func getNextChatItem(_ ci: ChatItem) -> (Int?, ChatItem?) {
        if let i = getChatItemIndex(im, ci) { // TODO [knocking] review: use getCIItemsModel?
            (i, i > 0 ? im.reversedChatItems[i - 1] : nil)
        } else {
            (nil, nil)
        }
    }

    // returns the index of the first item in the same merged group (the first hidden item)
    // and the previous visible item with another merge category
    func getPrevShownChatItem(_ ciIndex: Int?, _ ciCategory: CIMergeCategory?) -> (Int?, ChatItem?) {
        guard var i = ciIndex else { return (nil, nil) }
        let fst = im.reversedChatItems.count - 1
        while i < fst {
            i = i + 1
            let ci = im.reversedChatItems[i]
            if ciCategory == nil || ciCategory != ci.mergeCategory {
                return (i - 1, ci)
            }
        }
        return (i, nil)
    }

    // returns the previous member in the same merge group and the count of members in this group
    func getPrevHiddenMember(_ member: GroupMember, _ range: ClosedRange<Int>) -> (GroupMember?, Int) {
        let items = im.reversedChatItems
        var prevMember: GroupMember? = nil
        var memberIds: Set<Int64> = []
        for i in range {
            if i < items.count {
                if case let .groupRcv(m) = items[i].chatDir {
                    if prevMember == nil && m.groupMemberId != member.groupMemberId { prevMember = m }
                    memberIds.insert(m.groupMemberId)
                }
            } else {
                logger.error("getPrevHiddenMember: index >= count of reversed items: \(i) vs \(items.count), range: \(String(describing: range))")
            }
        }
        return (prevMember, memberIds.count)
    }

    // Spec: spec/state.md#popChat
    func popChat(_ id: String) {
        if let i = getChatIndex(id) {
            // no animation here, for it not to look like it just moved when leaving the chat
            popChat_(i)
        }
    }

    private func popChat_(_ i: Int, to position: Int = 0) {
        let chat = chats.remove(at: i)
        chats.insert(chat, at: position)
    }

    func replaceConnReqView(_ id: String, _ withId: ChatId) {
        if id == showingInvitation?.pcc.id {
            markShowingInvitationUsed()
            dismissAllSheets(animated: true) {
                ItemsModel.shared.loadOpenChat(withId)
            }
        }
    }

    func dismissConnReqView(_ id: String) {
        if id == showingInvitation?.pcc.id {
            markShowingInvitationUsed()
            dismissAllSheets()
        }
    }

    func markShowingInvitationUsed() {
        showingInvitation?.connChatUsed = true
    }

    // Spec: spec/state.md#removeChat
    func removeChat(_ id: String) {
        var groupId: Int64?
        withAnimation {
            if let i = getChatIndex(id) {
                let removed = chats.remove(at: i)
                groupId = removed.chatInfo.groupInfo?.groupId
                ChatTagsModel.shared.removePresetChatTags(removed.chatInfo, removed.chatStats)
                removeWallpaperFilesFromChat(removed)
            }
        }
        if chatId == id {
            groupMembers = []
            groupMembersIndexes.removeAll()
            // Remove channelRelayHostnames for this channel only, preserving other prepared channels
            if let gId = groupId {
                channelRelayHostnames.removeValue(forKey: gId)
            }
            membersLoaded = false
        }
    }

    func upsertGroupMember(_ groupInfo: GroupInfo, _ member: GroupMember) -> Bool {
        // user member was updated
        if groupInfo.membership.groupMemberId == member.groupMemberId {
            updateGroup(groupInfo)
            return false
        }
        // update current chat or channel being created
        if chatId == groupInfo.id || creatingChannelId == groupInfo.id {
            if let i = groupMembersIndexes[member.groupMemberId] {
                let connStatusChanged = self.groupMembers[i].wrapped.activeConn?.connStatus != member.activeConn?.connStatus
                withAnimation(.default) {
                    self.groupMembers[i].wrapped = member
                    self.groupMembers[i].created = Date.now
                }
                // Updating wrapped on a reference-type GMember doesn't mutate the groupMembers array,
                // so ChatModel.objectWillChange doesn't fire automatically — notify views explicitly.
                if connStatusChanged {
                    objectWillChange.send()
                }
                return false
            } else {
                withAnimation {
                    groupMembers.append(GMember(member))
                    groupMembersIndexes[member.groupMemberId] = groupMembers.count - 1
                }
                return true
            }
        } else {
            return false
        }
    }

    func updateGroupMemberConnectionStats(_ groupInfo: GroupInfo, _ member: GroupMember, _ connectionStats: ConnectionStats) {
        if var conn = member.activeConn {
            conn.connectionStats = connectionStats
            var updatedMember = member
            updatedMember.activeConn = conn
            _ = upsertGroupMember(groupInfo, updatedMember)
        }
    }

    func removeWallpaperFilesFromChat(_ chat: Chat) {
        if case let .direct(contact) = chat.chatInfo {
            removeWallpaperFilesFromTheme(contact.uiThemes)
        } else if case let .group(groupInfo, _) = chat.chatInfo {
            removeWallpaperFilesFromTheme(groupInfo.uiThemes)
        }
    }

    func removeWallpaperFilesFromAllChats(_ user: User) {
        // Currently, only removing everything from currently active user is supported. Inactive users are TODO
        if user.userId == currentUser?.userId {
            chats.forEach {
                removeWallpaperFilesFromChat($0)
            }
        }
    }
}

struct ShowingInvitation {
    var pcc: PendingContactConnection
    var connChatUsed: Bool
}

struct NTFContactRequest {
    var chatId: String
}

// Spec: spec/state.md#Chat
final class Chat: ObservableObject, Identifiable, ChatLike {
    @Published var chatInfo: ChatInfo
    @Published var chatItems: [ChatItem]
    @Published var chatStats: ChatStats
    var created = Date.now
    fileprivate var popTs: Date?

    init(_ cData: ChatData) {
        self.chatInfo = cData.chatInfo
        self.chatItems = cData.chatItems
        self.chatStats = cData.chatStats
    }

    init(chatInfo: ChatInfo, chatItems: [ChatItem] = [], chatStats: ChatStats = ChatStats()) {
        self.chatInfo = chatInfo
        self.chatItems = chatItems
        self.chatStats = chatStats
    }

    func copy(chatInfo: ChatInfo? = nil, chatItems: [ChatItem]? = nil, chatStats: ChatStats? = nil) -> Chat {
        Chat(
            chatInfo: chatInfo ?? self.chatInfo,
            chatItems: chatItems ?? self.chatItems,
            chatStats: chatStats ?? self.chatStats
        )
    }

    var unreadTag: Bool {
        switch chatInfo.chatSettings?.enableNtfs {
        case .all: chatStats.unreadChat || chatStats.unreadCount > 0
        case .mentions: chatStats.unreadChat || chatStats.unreadMentions > 0
        default: chatStats.unreadChat
        }
    }

    var id: ChatId { get { chatInfo.id } }

    var viewId: String { get { "\(chatInfo.id) \(created.timeIntervalSince1970)" } }

    var supportUnreadCount: Int {
        switch chatInfo {
        case let .group(groupInfo, _):
            if groupInfo.canModerate {
                return groupInfo.membersRequireAttention
            } else {
                return groupInfo.membership.supportChat?.unread ?? 0
            }
        default: return 0
        }
    }

    public static var sampleData: Chat = Chat(chatInfo: ChatInfo.sampleData.direct, chatItems: [])
}

func profileChatLayout(_ user: User?, _ appLayout: ChatLayout = chatLayoutDefault.get()) -> ChatLayout {
    user?.uiThemes?.chatLayout?.known ?? appLayout.known ?? .classic
}

final class GMember: ObservableObject, Identifiable {
    @Published var wrapped: GroupMember
    var created = Date.now

    init(_ member: GroupMember) {
        self.wrapped = member
    }

    var id: String { wrapped.id }
    var groupId: Int64 { wrapped.groupId }
    var groupMemberId: Int64 { wrapped.groupMemberId }
    var displayName: String { wrapped.displayName }
    var viewId: String { get { "\(wrapped.id) \(created.timeIntervalSince1970)" } }
    static let sampleData = GMember(GroupMember.sampleData)
}

struct RemoteCtrlSession {
    var ctrlAppInfo: CtrlAppInfo?
    var appVersion: String
    var sessionState: UIRemoteCtrlSessionState
    /// The Mac's `lan:port`, captured from the scanned invitation, for the takeover lock's
    /// address row. nil on the multicast discovery path, where no address was ever scanned.
    var desktopEndpoint: String? = nil
    /// Set by a user-initiated stop before `stopRemoteCtrl()`, so a racing
    /// `remoteCtrlStopped(.disconnected)` event is not reported as the desktop hanging up.
    var userRequestedStop: Bool = false

    func updateState(_ state: UIRemoteCtrlSessionState) -> RemoteCtrlSession {
        RemoteCtrlSession(
            ctrlAppInfo: ctrlAppInfo,
            appVersion: appVersion,
            sessionState: state,
            desktopEndpoint: desktopEndpoint,
            userRequestedStop: userRequestedStop
        )
    }

    var active: Bool {
        if case .connected = sessionState { true } else { false }
    }

    var discovery: Bool {
        if case .searching = sessionState { true } else { false }
    }

    var sessionCode: String? {
        switch sessionState {
        case let .pendingConfirmation(_, sessionCode): sessionCode
        case let .connected(_, sessionCode): sessionCode
        default: nil
        }
    }
}

enum UIRemoteCtrlSessionState {
    case starting
    case searching
    case found(remoteCtrl: RemoteCtrlInfo, compatible: Bool)
    case connecting(remoteCtrl_: RemoteCtrlInfo?)
    case pendingConfirmation(remoteCtrl_: RemoteCtrlInfo?, sessionCode: String)
    case connected(remoteCtrl: RemoteCtrlInfo, sessionCode: String)
}

extension ChatModel {
    /// Archived-contacts reachability: `true` while at least one contact has its chat archived via
    /// "Only delete conversation". Gates the "Archived contacts" entries so neither the "+" menu nor
    /// the Contacts page grows a dead row on an empty archive.
    var hasArchivedContacts: Bool { chats.contains { $0.chatInfo.contact?.chatDeleted == true } }
}
