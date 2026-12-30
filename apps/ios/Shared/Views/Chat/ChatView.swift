//
//  ChatView.swift
//  POPOPX
//
//  Created by Evgeny Poberezkin on 27/01/2022.
//  Copyright © 2022 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//
// Spec: spec/client/chat-view.md

import SwiftUI
import POPOPXChat
import SwiftyGif
import Combine
import PopopxMeshKit
import PopopxMeshUI

private let memberImageBaseSize: CGFloat = 34

func scaledMemberImageSize(_ font: DynamicTypeSize) -> CGFloat {
    memberImageBaseSize * dynamicSize(font).profileImageSize / dynamicSize(.large).profileImageSize
}

private func shouldShowAvatar(_ current: ChatItem, _ older: ChatItem?) -> Bool {
    let oldIsGroupRcv = switch older?.chatDir {
    case .groupRcv: true
    case .channelRcv: true
    default: false
    }
    let sameMember = switch (older?.chatDir, current.chatDir) {
    case (.groupRcv(let oldMember), .groupRcv(let member)):
        oldMember.memberId == member.memberId
    case (.channelRcv, .channelRcv):
        true
    default:
        false
    }
    if case .groupRcv = current.chatDir, (older == nil || (!oldIsGroupRcv || !sameMember)) {
        return true
    } else if case .channelRcv = current.chatDir, (older == nil || (!oldIsGroupRcv || !sameMember)) {
        return true
    } else {
        return false
    }
}

// [B5] The trigger value for recomputing the bubble channel table. It must be `Equatable` to serve as the key of `.task(id:)` -- a labelled tuple
// does not synthesise `==`, hence an explicit struct. All four members are `Hashable`, and the comparison cost is of the same order as
// the `.onChange(of: im.reversedChatItems)` the live code already has.
private struct PopopxBubbleTableKey: Equatable {
    var items: [ChatItem]
    var fuse: Bool
    var timeline: PopopxMeshTimelineMergeResult
    var radio: PopopxMeshStreamState
}

/// Mounts the destruction receipt: the timer may end while the chat is open, and the message
/// vanishing on its own must say why. It must be a `View` extension because the call sites chain
/// it onto the body; an instance method on `ChatView` does not resolve on a `some View` receiver.
private extension View {
    func popopxTimedDestroyedToast(_ model: PopopxToastModel) -> some View {
        self
            .popopxToast(model)
            .onReceive(NotificationCenter.default.publisher(for: .popopxTimedMessageDestroyed)) { _ in
                model.show(NSLocalizedString("Disappearing message destroyed", comment: "chat toast"), kind: .danger)
            }
    }
}

/// The composer's keyboard rule for an arriving message. Pure so it can be tested without a view:
/// only a *new* received item, an empty draft and an already-raised keyboard dismiss it. A non-empty
/// draft is never interrupted - the user is typing, and taking the keyboard away would eat the message.
/// The identity comparison (`after != before`) keeps re-renders and status flips (rcvNew -> rcvRead)
/// from counting as arrivals.
enum PopopxComposerKeyboardPolicy {
    static func dismissesForInbound(
        newestItemIdBefore: Int64?,
        newestItemIdAfter: Int64?,
        newestItemIsRcvNew: Bool,
        draft: String,
        keyboardVisible: Bool
    ) -> Bool {
        guard keyboardVisible,
              draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              newestItemIsRcvNew,
              let after = newestItemIdAfter,
              after != newestItemIdBefore
        else { return false }
        return true
    }
}

/// What the list does when a new item reaches index 0 of `reversedChatItems` (0 is the newest).
/// Sending from this device always follows the newest message; an incoming message only moves the
/// list when the reader is near the bottom, or when the empty-draft keyboard dismissal just cleared
/// the view anyway. While the reader is up in the history the position wins and the floating capsule
/// offers the way back - the arrival must not yank a half-read conversation.
enum PopopxChatAutoscrollPolicy {
    enum Action: Equatable {
        /// Animated scroll to the newest message.
        case scrollToLatest
        /// Keep the reading position; `scroll(by:)` only compensates the inserted height.
        case keepReading
    }

    static func action(
        newestItemIsSent: Bool,
        isNearBottom: Bool,
        keyboardJustDismissed: Bool
    ) -> Action {
        newestItemIsSent || isNearBottom || keyboardJustDismissed ? .scrollToLatest : .keepReading
    }
}

// Spec: spec/client/chat-view.md#ChatView
struct ChatView: View {
    @EnvironmentObject var chatModel: ChatModel
    @StateObject private var connectProgressManager = ConnectProgressManager.shared
    @State var revealedItems: Set<Int64> = Set()
    @State var theme: AppTheme = buildTheme()
    @Environment(\.dismiss) var dismiss
    @Environment(\.colorScheme) var colorScheme
    @Environment(\.dynamicTypeSize) private var userFont
    @Environment(\.presentationMode) var presentationMode
    @Environment(\.scenePhase) var scenePhase
    @State var chat: Chat
    @ObservedObject var im: ItemsModel
    @State var mergedItems: BoxedValue<MergedItems>
    @State var floatingButtonModel: FloatingButtonModel
    @Binding var scrollToItemId: ChatItem.ID?
    @State private var showChatInfoSheet: Bool = false
    @State private var showReportGroupSheet = false
    @State private var showAddMembersSheet: Bool = false
    @State private var scheduleDraft: PopopxCalendarDraft?
    @State private var showScheduleNoTime = false
    @State private var composeState = ComposeState()
    @State private var selectedRange = NSRange()
    @State private var keyboardVisible = false
    @State private var keyboardHiddenDate = Date.now
    /// One-shot dismiss requests from the host page (blank-area tap) to the composer's focus, which
    /// lives in `ComposeView`. A counter rather than a flag so every tap is seen, and both composer
    /// paths answer it: the binding switch un-focuses the legacy editor, the token the reshaped bar.
    @State private var keyboardDismissToken = 0
    /// Set once the first load of this chat has placed the scroll position; without it, every later
    /// `updateWithInitiallyLoadedItems` (e.g. returning from a pushed screen) would shove a reader who
    /// is up in the history back to the newest message.
    @State private var appliedInitialScrollPosition = false
    @State private var connectionStats: ConnectionStats?
    @State private var customUserProfile: Profile?
    @State private var connectionCode: String?
    @State private var loadingMoreItems = false
    @State private var loadingTopItems = false
    @State private var requestedTopScroll = false
    @State private var loadingBottomItems = false
    @State private var requestedBottomScroll = false
    @State private var showSearch = false
    @State private var searchText: String = ""
    @FocusState private var searchFocussed
    @State private var contentFilter: ContentFilter? = nil
    @State private var availableContent: [ContentFilter] = [.images, .files, .links]
    // opening GroupMemberInfoView on member icon
    @State private var selectedMember: GMember? = nil
    // opening GroupLinkView on link button (incognito)
    @State private var showGroupLinkSheet: Bool = false
    @State private var groupLink: GroupLink?
    @State private var groupLinkMemberRole: GroupMemberRole = .member
    @State private var forwardedChatItems: [ChatItem] = []
    @State private var selectedChatItems: Set<Int64>? = nil
    @State private var showDeleteSelectedMessages: Bool = false
    @State private var showArchiveSelectedReports: Bool = false
    @State private var allowToDeleteSelectedMessagesForAll: Bool = false
    @State private var allowLoadMoreItems: Bool = false
    @State private var ignoreLoadingRequests: Int64? = nil
    @State private var animatedScrollingInProgress: Bool = false
    @State private var showUserSupportChatSheet = false
    @State private var showCommandsMenu = false
    @State private var supportChatMemberInfoLinkActive = false
    @State private var scrollView: EndlessScrollView<MergedItem> = EndlessScrollView(frame: .zero)

    // [B5] The channel table of the bubbles. Read once, then look up row by row: the three actor hops in `PopopxBubbleTransportResolver`
    // must be issued as one batch, and one await per row is the drawing that component explicitly forbids (PopopxMessageBubble.swift:22).
    @ObservedObject private var popopxMeshRuntime = PopopxMeshRuntime.shared
    @ObservedObject private var popopxMeshStateSource = PopopxMeshStateSource.shared
    @ObservedObject private var popopxMeshTimelineModel = PopopxMeshRuntime.shared.timelineModel
    @State private var popopxBubbleTable = PopopxBubbleChannelTable(channels: [:])
    @State private var popopxTimedToast = PopopxToastModel()

    @AppStorage(DEFAULT_TOOLBAR_MATERIAL) private var toolbarMaterial = ToolbarMaterial.defaultMaterial

    let userSupportScopeInfo: GroupChatScopeInfo = .memberSupport(groupMember_: nil)

    private var terminal: Bool {
        chat.chatInfo.activeChatLayout(profileChatLayout(ChatModel.shared.currentUser)) == .terminal
    }

    /// All the trigger values that recompute the channel table: messages changing, the fuse switching, the timeline being qualified, the radio tier.
    private var popopxBubbleTableKey: PopopxBubbleTableKey {
        PopopxBubbleTableKey(
            items: im.reversedChatItems,
            fuse: popopxMeshRuntime.isFuseOn,
            timeline: popopxMeshTimelineModel.result,
            radio: popopxMeshStateSource.state
        )
    }

    @MainActor
    private func refreshPopopxBubbleTable() async {
        let key = popopxBubbleTableKey
        let addresses = PopopxBubbleMount.addresses(for: key.items, chat: chat)
        guard !addresses.isEmpty else {
            popopxBubbleTable = PopopxBubbleChannelTable(channels: [:])
            return
        }
        let sources = await PopopxBubbleTransportResolver.loadSources(
            fuseOn: key.fuse,
            state: key.radio,
            timelineRows: key.timeline.rows,
            mappingStore: popopxMeshRuntime.mappingStore,
            router: popopxMeshRuntime.router
        )
        // If the page moved again while reading, this version is not stored: the next `.task(id:)` starts over with a newer answer.
        guard popopxBubbleTableKey == key else { return }
        popopxBubbleTable = PopopxBubbleTransportResolver.table(sources, rows: addresses)
    }

    // Spec: spec/client/chat-view.md#body
    var body: some View {
        if #available(iOS 16.0, *) {
            viewBody
                .scrollDismissesKeyboard(.immediately)
                .toolbarBackground(.hidden, for: .navigationBar)
                .popopxMergedTimeline(
                    PopopxMeshRuntime.shared.timelineModel,
                    chatID: chat.chatInfo.id,
                    messages: PopopxMeshApplicationStream.rows(from: im.reversedChatItems)
                )
                .popopxMeshBanner(PopopxMeshRuntime.shared.bannerModel)
                .task(id: popopxBubbleTableKey) {
                    await refreshPopopxBubbleTable()
                }
                .popopxTimedDestroyedToast(popopxTimedToast)
        } else {
            viewBody
                .popopxMergedTimeline(
                    PopopxMeshRuntime.shared.timelineModel,
                    chatID: chat.chatInfo.id,
                    messages: PopopxMeshApplicationStream.rows(from: im.reversedChatItems)
                )
                .popopxMeshBanner(PopopxMeshRuntime.shared.bannerModel)
                .task(id: popopxBubbleTableKey) {
                    await refreshPopopxBubbleTable()
                }
                .popopxTimedDestroyedToast(popopxTimedToast)
        }
    }

    private var viewBody: some View {
        let cInfo = chat.chatInfo
        let memberSupportChat: (groupInfo: GroupInfo, member: GroupMember?)? =
                if case let .group(groupInfo, .memberSupport(member)) = cInfo {
                    (groupInfo, member)
                } else {
                    nil
                }
        let userMemberKnockingChat = memberSupportChat?.groupInfo.membership.memberPending == true
        return ZStack {
            let wallpaperImage = theme.wallpaper.type.image
            let wallpaperType = theme.wallpaper.type
            let backgroundColor = theme.wallpaper.background ?? wallpaperType.defaultBackgroundColor(theme.base, theme.colors.background)
            let tintColor = theme.wallpaper.tint ?? wallpaperType.defaultTintColor(theme.base)
            Color.clear.ignoresSafeArea(.all)
                .if(!terminal && wallpaperImage != nil && im.secondaryIMFilter == nil) { view in
                    view.modifier(
                        ChatViewBackground(image: wallpaperImage!, imageType: wallpaperType, background: backgroundColor, tint: tintColor)
                    )
            }
                .if(terminal && im.secondaryIMFilter == nil) { $0.background(backgroundColor) }
            VStack(spacing: 0) {
                ZStack(alignment: .bottomTrailing) {
                    if userMemberKnockingChat {
                        ZStack(alignment: .top) {
                            chatItemsList()
                            userMemberKnockingTitleBar()
                        }
                    } else {
                        chatItemsList()
                    }
                    if let groupInfo = chat.chatInfo.groupInfo, !composeState.message.isEmpty {
                        GroupMentionsView(im: im, groupInfo: groupInfo, composeState: $composeState, selectedRange: $selectedRange, keyboardVisible: $keyboardVisible)
                    }
                    if !chat.chatInfo.menuCommands.isEmpty {
                        CommandsMenuView(chat: chat, composeState: $composeState, selectedRange: $selectedRange, showCommandsMenu: $showCommandsMenu)
                    }
                    FloatingButtons(im: im, theme: theme, scrollView: scrollView, chat: chat, loadingMoreItems: $loadingMoreItems, loadingTopItems: $loadingTopItems, requestedTopScroll: $requestedTopScroll, loadingBottomItems: $loadingBottomItems, requestedBottomScroll: $requestedBottomScroll, animatedScrollingInProgress: $animatedScrollingInProgress, listState: scrollView.listState, model: floatingButtonModel, reloadItems: {
                            mergedItems.boxedValue = MergedItems.create(im, revealedItems)
                            scrollView.updateItems(mergedItems.boxedValue.items)
                        }
                    )
                }
                if let connectInProgressText = connectProgressManager.showConnectProgress {
                    connectInProgressView(connectInProgressText)
                }
                if let connectingText {
                    Text(connectingText)
                        .font(.caption)
                        .foregroundColor(theme.colors.secondary)
                        .padding(.top)
                }
                if selectedChatItems == nil {
                    ComposeView(
                        chat: chat,
                        im: im,
                        composeState: $composeState,
                        showCommandsMenu: $showCommandsMenu,
                        keyboardVisible: $keyboardVisible,
                        keyboardHiddenDate: $keyboardHiddenDate,
                        keyboardDismissToken: $keyboardDismissToken,
                        selectedRange: $selectedRange,
                        scrollToItemId: $scrollToItemId
                    )
                } else {
                    SelectedItemsBottomToolbar(
                        im: im,
                        selectedChatItems: $selectedChatItems,
                        chatInfo: chat.chatInfo,
                        deleteItems: { forAll in
                            allowToDeleteSelectedMessagesForAll = forAll
                            showDeleteSelectedMessages = true
                        },
                        archiveItems: {
                            showArchiveSelectedReports = true
                        },
                        moderateItems: {
                            if case let .group(groupInfo, _) = chat.chatInfo {
                                showModerateSelectedMessagesAlert(groupInfo)
                            }
                        },
                        forwardItems: forwardSelectedMessages
                    )
                }
            }
            // Wide windows read in a centred 760pt column: messages, task cards and the composer
            // keep that measure, while the wallpaper stays full-bleed behind them. The cap never
            // grows a phone-sized window.
            .frame(maxWidth: PopopxAdaptiveLayout.readingColumnWidth)
            if im.showLoadingProgress == chat.id {
                ProgressView().scaleEffect(2)
            }
        }
        .safeAreaInset(edge: .top) {
            VStack(spacing: .zero) {
                // Fixed vertical gap from the navigation bar above. The bar's background is hidden and
                // its principal can be two lines tall, so the strip keeps a reserved band of empty space
                // at its top: the contact name has somewhere to end, and "Encrypted" can never touch it.
                PopopxChatConnectivityStrip()
                    .padding(.top, PopopxMetrics.space2XS)
                if showSearch { searchToolbar() }
                Divider()
            }
            .background(ToolbarMaterial.material(toolbarMaterial))
        }
        .navigationTitle(
            memberSupportChat == nil
            ? cInfo.chatViewName
            : memberSupportChat?.member?.chatViewName ?? NSLocalizedString("Chat with admins", comment: "chat toolbar")
        )
        .background(theme.colors.background)
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(isPresented: $supportChatMemberInfoLinkActive) {
            memberSupportChatInfoView()
        }
        .environmentObject(theme)
        .confirmationDialog(selectedChatItems?.count == 1 ? "Delete message?" : "Delete \((selectedChatItems?.count ?? 0)) messages?", isPresented: $showDeleteSelectedMessages, titleVisibility: .visible) {
            Button("Delete for me", role: .destructive) {
                if let selected = selectedChatItems {
                    deleteMessages(chat, selected.sorted(), .cidmInternal, moderate: false, deletedSelectedMessages)                }
            }
            if allowToDeleteSelectedMessagesForAll {
                Button(broadcastDeleteButtonText(chat), role: .destructive) {
                    if let selected = selectedChatItems {
                        allowToDeleteSelectedMessagesForAll = false
                        deleteMessages(chat, selected.sorted(), .cidmBroadcast, moderate: false, deletedSelectedMessages)
                    }
                }
            }
        }
        .confirmationDialog(selectedChatItems?.count == 1 ? "Archive report?" : "Archive \((selectedChatItems?.count ?? 0)) reports?", isPresented: $showArchiveSelectedReports, titleVisibility: .visible) {
            Button("For me", role: .destructive) {
                if let selected = selectedChatItems {
                    archiveReports(chat, selected.sorted(), false, deletedSelectedMessages)
                }
            }
            if case let ChatInfo.group(groupInfo, _) = chat.chatInfo, groupInfo.membership.memberActive {
                Button("For all moderators", role: .destructive) {
                    if let selected = selectedChatItems {
                        archiveReports(chat, selected.sorted(), true, deletedSelectedMessages)
                    }
                }
            }
        }
        .appSheet(item: $selectedMember, onDismiss: {
            chatModel.secondaryIM = nil
        }) { member in
            if case let .group(groupInfo, _) = chat.chatInfo {
                GroupMemberInfoView(
                    groupInfo: groupInfo,
                    chat: chat,
                    groupMember: member,
                    scrollToItemId: $scrollToItemId,
                    navigation: true
                )
            }
        }
        // it should be presented on top level in order to prevent a bug in SwiftUI on iOS 16 related to .focused() modifier in AddGroupMembersView's search field
        .appSheet(isPresented: $showAddMembersSheet) {
            if case let .group(groupInfo, _) = cInfo {
                AddGroupMembersView(chat: chat, groupInfo: groupInfo)
            }
        }
        .appSheet(isPresented: $showGroupLinkSheet) {
            if case let .group(groupInfo, _) = cInfo {
                GroupLinkView(
                    groupId: groupInfo.groupId,
                    groupLink: $groupLink,
                    groupLinkMemberRole: $groupLinkMemberRole,
                    showTitle: true,
                    creatingGroup: false,
                    isChannel: groupInfo.useRelays,
                    groupInfo: groupInfo,
                    composeState: $composeState
                )
            }
        }
        .sheet(isPresented: forwardingItemsSheet) {
            if #available(iOS 16.0, *) {
                ChatItemForwardingView(chatItems: forwardedChatItems, fromChatInfo: chat.chatInfo, composeState: $composeState)
                    .presentationDetents([.fraction(0.8)])
            } else {
                ChatItemForwardingView(chatItems: forwardedChatItems, fromChatInfo: chat.chatInfo, composeState: $composeState)
            }
        }
        .sheet(isPresented: $showReportGroupSheet) {
            if case let .group(groupInfo, _) = chat.chatInfo {
                PopopxReportSheet(target: .group(groupInfo)) {
                    Task { await leaveGroup(groupInfo.apiId) }
                }
            }
        }
        .sheet(item: $scheduleDraft) { draft in
            PopopxCalendarDraftSheet(draft: draft)
        }
        .alert(PopopxCalendarAssistantCopy.noTime, isPresented: $showScheduleNoTime) {
            Button(PopopxCalendarAssistantCopy.cancel, role: .cancel) {}
        }
        .appSheet(
            isPresented: $showUserSupportChatSheet,
            onDismiss: {
                if chat.chatInfo.groupInfo?.membership.memberPending ?? false {
                    chatModel.chatId = nil
                }
            }
        ) {
            if let groupInfo = cInfo.groupInfo {
                SecondaryChatView(
                    chat: Chat(chatInfo: .group(groupInfo: groupInfo, groupChatScope: userSupportScopeInfo), chatItems: [], chatStats: ChatStats()),
                    scrollToItemId: $scrollToItemId
                )
            }
        }
        .onAppear {
            ConnectProgressManager.shared.cancelConnectProgress()
            scrollView.listState.onUpdateListener = onChatItemsUpdated
            selectedChatItems = nil
            revealedItems = Set()
            initChatView()
            if im.isLoading {
                Task {
                    try? await Task.sleep(nanoseconds: 500_000000)
                    await MainActor.run {
                        if im.isLoading {
                            im.showLoadingProgress = chat.id
                        }
                    }
                }
            }
            // if this is the main chat of the group with the pending member (knocking)
            if case let .group(groupInfo, nil) = chat.chatInfo,
               groupInfo.membership.memberPending {
                ItemsModel.loadSecondaryChat(chat.id, chatFilter: .groupChatScopeContext(groupScopeInfo: userSupportScopeInfo)) {
                    showUserSupportChatSheet = true
                    chatModel.secondaryPendingInviteeChatOpened = true
                }
            }
        }
        .onChange(of: chatModel.secondaryPendingInviteeChatOpened) { _, secondaryChatOpened in
            if secondaryChatOpened {
                ItemsModel.loadSecondaryChat(chat.id, chatFilter: .groupChatScopeContext(groupScopeInfo: userSupportScopeInfo)) {
                    showUserSupportChatSheet = true
                }
            }
        }
        .onChange(of: chatModel.chatId) { _, cId in
            // One turn later: the handler writes @State, the environment `theme`, and @Published
            // `chatModel.openAroundItemId` — in the update pass that is the device-measured SwiftUICore fault.
            Task { handleChatIdChange(cId) }
        }
        .onReceive(chatModel.$chats) { _ in
            popopxSyncChatFromModel()
        }
        .onReceive(NotificationCenter.default.publisher(for: .popopxContactConnected)) { _ in
            popopxSyncChatFromModel()
        }
        .onChange(of: chatModel.secondaryPendingInviteeChatOpened) { _, opened in
            if im.secondaryIMFilter != nil && !opened {
                Task {
                    try? await Task.sleep(nanoseconds: 650_000000)
                    dismiss()
                }
            }
        }
        .onChange(of: chatModel.openAroundItemId) { _, openAround in
            guard let openAround else { return }
            // The whole body moves one turn later. Written in the update pass it hits @Published twice
            // (`openAroundItemId`, `allowLoadMoreItems`) - the measured SwiftUICore fault - and since the
            // chatId handler above is deferred too, running this synchronously would merge onto and paint the
            // previous chat's rows for a frame. A single Task keeps the statement order below unchanged, and
            // the two Tasks drain in handler order, exactly as the two handlers used to run.
            Task {
                closeSearch()
                mergedItems.boxedValue = MergedItems.create(im, revealedItems)
                scrollView.updateItems(mergedItems.boxedValue.items)
                chatModel.openAroundItemId = nil

                if let index = mergedItems.boxedValue.indexInParentItems[openAround] {
                    scrollView.scrollToItem(index)
                }

                // this may already being loading because of changed chat id (see .onChange(of: chat.id)
                if !loadingBottomItems {
                    allowLoadMoreItems = false
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
                        allowLoadMoreItems = true
                    }
                }
            }
        }
        .onDisappear {
            handleChatDisappear()
        }
        .onChange(of: colorScheme) { _, _ in
            Task { theme = buildTheme() }
        }
        .toolbar {
            ToolbarItem(placement: .principal) {
                if im.secondaryIMFilter == nil {
                    primaryPrincipalToolbarContent()
                } else if !userMemberKnockingChat { // no toolbar while knocking chat, it's unstable on sheet
                    secondaryPrincipalToolbarContent()
                }
            }
            ToolbarItem(placement: .navigationBarTrailing) {
                if im.secondaryIMFilter == nil {
                    primaryTrailingToolbarContent()
                } else if !userMemberKnockingChat {
                    secondaryTrailingToolbarContent()
                }
            }
        }
        .if(im.secondaryIMFilter == nil) { v in
            v.onChange(of: scrollToItemId) { _, itemId in
                if let itemId = itemId {
                    dismissAllSheets(animated: false) {
                        scrollToItem(itemId)
                        scrollToItemId = nil
                    }
                }
            }
        }
    }

    private func connectInProgressView(_ s: String) -> some View {
        VStack(spacing: 0) {
            Divider()

            HStack(spacing: 12) {
                ProgressView()
                Text(s)

                Spacer()

                Button {
                    ConnectProgressManager.shared.cancelConnectProgress()
                } label: {
                    Image(systemName: "multiply")
                }
                .tint(theme.colors.primary)
            }
            .padding(12)
            .frame(minHeight: 54)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(ToolbarMaterial.material(toolbarMaterial))
        }
    }

    // The destination re-derives the member-support scope, because the toolbar button
    // that sets the flag is the only thing that can reach this state.
    @ViewBuilder private func memberSupportChatInfoView() -> some View {
        if case let .group(groupInfo, _) = chat.chatInfo,
           case let .groupChatScopeContext(groupScopeInfo) = im.secondaryIMFilter,
           case let .memberSupport(groupMember_) = groupScopeInfo,
           let groupMember = groupMember_ {
            GroupMemberInfoView(
                groupInfo: groupInfo,
                chat: chat,
                groupMember: GMember(groupMember),
                scrollToItemId: $scrollToItemId,
                openedFromSupportChat: true
            )
            .navigationBarHidden(false)
            .modifier(BackButton(disabled: Binding.constant(false)) {
                supportChatMemberInfoLinkActive = false
            })
        }
    }

    @inline(__always)
    @ViewBuilder private func primaryPrincipalToolbarContent() -> some View {
        let cInfo = chat.chatInfo
        if selectedChatItems != nil {
            SelectedItemsTopToolbar(selectedChatItems: $selectedChatItems)
        } else if case let .direct(contact) = cInfo {
            Button {
                Task {
                    showChatInfoSheet = true
                }
            } label: {
                ChatInfoToolbar(chat: chat)
            }
            .appSheet(isPresented: $showChatInfoSheet, onDismiss: { theme = buildTheme() }) {
                if PopopxHardwareContactDirectory.contains(contact.contactId) {
                    PopopxHardwareNodeInfoView(contact: contact)
                } else {
                    PopopxChatInfoView(
                        chat: chat,
                        contact: contact,
                        localAlias: chat.chatInfo.localAlias,
                        featuresAllowed: contactUserPrefsToFeaturesAllowed(contact.mergedPreferences),
                        currentFeaturesAllowed: contactUserPrefsToFeaturesAllowed(contact.mergedPreferences),
                        onSearch: { focusSearch() }
                    )
                }
            }
        } else if case let .group(groupInfo, _) = cInfo {
            Button {
                Task { await chatModel.loadGroupMembers(groupInfo) { showChatInfoSheet = true } }
            } label: {
                ChatInfoToolbar(chat: chat)
                    .tint(theme.colors.primary)
            }
            .appSheet(isPresented: $showChatInfoSheet, onDismiss: {
                chatModel.secondaryIM = nil
                theme = buildTheme()
            }) {
                PopopxGroupChatInfoView(
                    chat: chat,
                    groupInfo: Binding(
                        get: { groupInfo },
                        set: { gInfo in
                            chat.chatInfo = .group(groupInfo: gInfo, groupChatScope: nil)
                            chat.created = Date.now
                        }
                    ),
                    scrollToItemId: $scrollToItemId,
                    composeState: $composeState,
                    onSearch: { focusSearch() },
                    localAlias: groupInfo.localAlias
                )
            }
        } else if case .local = cInfo {
            ChatInfoToolbar(chat: chat)
        }
    }

    @inline(__always)
    @ViewBuilder private func primaryTrailingToolbarContent() -> some View {
        let cInfo = chat.chatInfo
        if selectedChatItems != nil {
            Button {
                withAnimation {
                    selectedChatItems = nil
                }
            } label: {
                Text("Cancel")
            }
        } else {
            switch cInfo {
            case let .direct(contact):
                HStack {
                    let callsPrefEnabled = contact.mergedPreferences.calls.enabled.forUser
                    let canStartCall = callsPrefEnabled && contact.ready && contact.active && chatModel.activeCall == nil
                    if let call = chatModel.activeCall, call.contact.id == cInfo.id {
                        endCallButton(call)
                    } else if canStartCall {
                        // Call button always in toolbar; tap opens Audio/Video submenu
                        Menu {
                            Button {
                                CallController.shared.startCall(contact, .audio)
                            } label: {
                                Label("Audio call", systemImage: "phone")
                            }
                            Button {
                                CallController.shared.startCall(contact, .video)
                            } label: {
                                Label("Video call", systemImage: "video")
                            }
                        } label: {
                            Image(systemName: "phone")
                        }
                    } else if chatModel.activeCall == nil {
                        // Calls unavailable: show filter button in place of call button
                        contentFilterMenu(withLabel: false)
                    }
                    Menu {
                        searchButton()
                        ToggleNtfsButton(chat: chat)
                            .disabled(!contact.ready || !contact.active)
                        // Filter options in menu when call button is shown (or during any active call)
                        if !availableContent.isEmpty && (canStartCall || chatModel.activeCall != nil) {
                            Divider()
                            ForEach(availableContent, id: \.self) { type in
                                Button {
                                    setContentFilter(type)
                                } label: {
                                    Label(type.label, systemImage: contentFilter == type ? type.iconFilled : type.icon)
                                }
                            }
                            if contentFilter != nil {
                                Button {
                                    closeSearch()
                                } label: {
                                    Label("All messages", systemImage: "bubble.left.and.text.bubble.right")
                                }
                            }
                        }
                    } label: {
                        Image(systemName: "ellipsis")
                    }
                }
            case let .group(groupInfo, _):
                HStack {
                    contentFilterMenu(withLabel: false)
                    Menu {
                        if groupInfo.canAddMembers {
                            if chat.chatInfo.incognito || groupInfo.useRelays {
                                groupLinkButton()
                            } else {
                                addMembersButton()
                            }
                        }
                        searchButton()
                        ToggleNtfsButton(chat: chat)
                        Divider()
                        Button(role: .destructive) {
                            showReportGroupSheet = true
                        } label: {
                            Label(NSLocalizedString("Report group", comment: "chat menu"), systemImage: "flag")
                        }
                    } label: {
                        Image(systemName: "ellipsis")
                    }
                }
            case .local:
                HStack {
                    if !availableContent.isEmpty {
                        Menu {
                            ForEach(availableContent, id: \.self) { type in
                                Button {
                                    setContentFilter(type)
                                } label: {
                                    Label(type.label, systemImage: contentFilter == type ? type.iconFilled : type.icon)
                                }
                            }
                            if contentFilter != nil {
                                Button {
                                    closeSearch()
                                } label: {
                                    Label("All messages", systemImage: "bubble.left.and.text.bubble.right")
                                }
                            }
                        } label: {
                            Image(systemName: "ellipsis")
                        }
                    }
                    searchButton()
                }
            default:
                EmptyView()
            }
        }
    }

    @inline(__always)
    @ViewBuilder private func secondaryPrincipalToolbarContent() -> some View {
        if selectedChatItems != nil {
            SelectedItemsTopToolbar(selectedChatItems: $selectedChatItems)
        } else {
            switch im.secondaryIMFilter {
            case let .groupChatScopeContext(groupScopeInfo):
                switch groupScopeInfo {
                case let .memberSupport(groupMember_):
                    if let groupMember = groupMember_ {
                        Button {
                            supportChatMemberInfoLinkActive = true
                        } label: {
                            MemberSupportChatToolbar(groupMember: groupMember)
                        }
                    } else {
                        textChatToolbar("Chat with admins")
                    }
                case .reports:
                    textChatToolbar("Member reports")
                }
            case let .msgContentTagContext(contentTag):
                switch contentTag {
                case .report:
                    textChatToolbar("Member reports")
                default:
                    EmptyView()
                }
            case .none:
                EmptyView()
            }
        }
    }

    @inline(__always)
    @ViewBuilder private func secondaryTrailingToolbarContent() -> some View {
        if selectedChatItems != nil {
            Button {
                withAnimation {
                    selectedChatItems = nil
                }
            } label: {
                Text("Cancel")
            }
        } else {
            searchButton()
        }
    }

    @inline(__always)
    private func userMemberKnockingTitleBar() -> some View {
         VStack(spacing: 0) {
             Text("Chat with admins")
                 .font(.headline)
                 .foregroundColor(theme.colors.onBackground)
                 .padding(.top, 8)
                 .padding(.bottom, 14)
                 .frame(maxWidth: .infinity)
                 .background(ToolbarMaterial.material(toolbarMaterial))
             Divider()
         }
    }

    func textChatToolbar(_ text: LocalizedStringKey) -> some View {
        Text(text)
        .font(.headline)
        .lineLimit(1)
        .foregroundColor(theme.colors.onBackground)
        .frame(width: 220)
    }

    /// The merged row below `index` in display order (older), nil at the top of the list. A concrete
    /// function so the row builder does not have to type-check this lookup inline.
    private func mergedItemAfter(_ index: Int) -> MergedItem? {
        let next = index + 1
        let items = mergedItems.boxedValue.items
        return next < items.count ? items[next] : nil
    }

    /// New items reaching the list: re-merge, then decide where the list goes. A method rather than a
    /// closure on the builder chain - inline, its body alone blew the type-checker's expression budget.
    private func chatItemsChanged(_ oldItems: [ChatItem], _ items: [ChatItem]) {
        mergedItems.boxedValue = MergedItems.create(im, revealedItems)
        scrollView.updateItems(mergedItems.boxedValue.items)
        guard im.itemAdded else { return }
        im.itemAdded = false
        let keyboardDismissed = PopopxComposerKeyboardPolicy.dismissesForInbound(
            newestItemIdBefore: oldItems.first?.id,
            newestItemIdAfter: items.first?.id,
            newestItemIsRcvNew: items.first?.isRcvNew ?? false,
            draft: composeState.message,
            keyboardVisible: keyboardVisible
        )
        if keyboardDismissed {
            // An inbound message while nothing is being typed: get the keyboard out of the way so the
            // message is visible. Both composer paths listen - the legacy editor through the binding,
            // the reshaped bar through the dismiss token.
            keyboardVisible = false
            keyboardDismissToken += 1
        }
        // `sent` covers both directions of "my message": one composed here and one synced from another
        // of my devices - both follow to the bottom. An arrival while the reader is up in the history
        // is not allowed to pull the list away.
        let newestItemIsSent = items.first?.chatDir.sent ?? false
        switch PopopxChatAutoscrollPolicy.action(
            newestItemIsSent: newestItemIsSent,
            isNearBottom: scrollView.listState.firstVisibleItemIndex < 2,
            keyboardJustDismissed: keyboardDismissed
        ) {
        case .scrollToLatest:
            scrollView.scrollToBottomAnimated()
        case .keepReading:
            scrollView.scroll(by: 34)
        }
    }

    private func popopxSyncChatFromModel() {
        // `updateChats` replaces every `Chat` instance, and `contactConnected` mutates a chat nested
        // inside the array without republishing the array itself. Re-point `chat` after the current
        // update pass so the composer sees the connected contact instead of a stale Connect card.
        DispatchQueue.main.async {
            let chatId = chatModel.chatId ?? chat.id
            if let current = chatModel.getChat(chatId), current !== chat {
                chat = current
            }
        }
    }

    private func handleChatIdChange(_ cId: ChatId?) {
        ConnectProgressManager.shared.cancelConnectProgress()
        showChatInfoSheet = false
        selectedChatItems = nil
        revealedItems = Set()
        stopAudioPlayer()
        if let cId {
            if let c = chatModel.getChat(cId) {
                chat = c
            }
            scrollView.listState.onUpdateListener = onChatItemsUpdated
            initChatView()
            theme = buildTheme()
            closeSearch()
            appliedInitialScrollPosition = false
            mergedItems.boxedValue = MergedItems.create(im, revealedItems)
            scrollView.updateItems(mergedItems.boxedValue.items)

            if let openAround = chatModel.openAroundItemId, let index = mergedItems.boxedValue.indexInParentItems[openAround] {
                scrollView.scrollToItem(index)
            } else if let viewedIdx = mergedItems.boxedValue.items.firstIndex(where: { !$0.hasUnread() }) {
                // scroll to first unread after last viewed item (items reversed: 0 = newest)
                if viewedIdx > 0 {
                    scrollView.scrollToItem(viewedIdx - 1)
                } else {
                    scrollView.scrollToBottom()
                }
            } else if let unreadIndex = mergedItems.boxedValue.items.lastIndex(where: { $0.hasUnread() }) {
                scrollView.scrollToItem(unreadIndex)
            } else {
                scrollView.scrollToBottom()
            }
            if chatModel.openAroundItemId != nil {
                chatModel.openAroundItemId = nil
            }
        } else {
            dismiss()
        }
    }

    private var forwardingItemsSheet: Binding<Bool> {
        Binding(
            get: { !forwardedChatItems.isEmpty },
            set: { isPresented in
                if !isPresented {
                    forwardedChatItems = []
                    selectedChatItems = nil
                }
            }
        )
    }

    private func handleChatDisappear() {
        ConnectProgressManager.shared.cancelConnectProgress()
        VideoPlayerView.players.removeAll()
        stopAudioPlayer()
        if chatModel.chatId == chat.chatInfo.id && !presentationMode.wrappedValue.isPresented {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) {
                if chatModel.chatId == nil {
                    chatModel.chatAgentConnId = nil
                    chatModel.chatSubStatus = nil
                    im.reversedChatItems = []
                    im.chatState.clear()
                    chatModel.groupMembers = []
                    chatModel.groupMembersIndexes.removeAll()
                    chatModel.membersLoaded = false
                    ChannelRelaysModel.shared.reset()
                }
            }
        }
    }

    // Spec: spec/client/chat-view.md#initChatView
    private func initChatView() {
        let cInfo = chat.chatInfo
        // This check prevents the call to apiContactInfo after the app is suspended, and the database is closed.
        if case .active = scenePhase {
            if case let .direct(contact) = cInfo {
                if PopopxMeshBridgeIncomingChats.shared.isBridgeIncoming(contact.contactId)
                    || PopopxHardwareContactDirectory.contains(contact.contactId) {
                    // A standalone bridge-incoming or hardware-node chat has no SMP connection to poll.
                    Task {
                        await MainActor.run {
                            chatModel.chatAgentConnId = nil
                            chatModel.chatSubStatus = nil
                        }
                    }
                } else {
                    Task {
                        do {
                            let (stats, _) = try await apiContactInfo(chat.chatInfo.apiId)
                            await MainActor.run {
                                if let s = stats {
                                    chatModel.updateContactConnectionStats(contact, s)
                                    if let conn = contact.activeConn {
                                        chatModel.chatAgentConnId = conn.agentConnId
                                        chatModel.chatSubStatus = s.subStatus
                                    }
                                }
                            }
                        } catch let error {
                            logger.error("apiContactInfo error: \(responseError(error))")
                        }
                    }
                }
            } else {
                Task {
                    await MainActor.run {
                        chatModel.chatAgentConnId = nil
                        chatModel.chatSubStatus = nil
                    }
                }
            }
            if case let .group(groupInfo, _) = cInfo, groupInfo.useRelays {
                Task { await chatModel.loadGroupMembers(groupInfo) }
                if groupInfo.membership.memberRole == .owner {
                    Task {
                        let relays = await apiGetGroupRelays(groupInfo.groupId)
                        await MainActor.run {
                            ChannelRelaysModel.shared.set(groupId: groupInfo.groupId, groupRelays: relays)
                        }
                    }
                } else if groupInfo.membership.memberCurrent {
                    Task {
                        if let gInfo = await apiGetUpdatedGroupLinkData(groupInfo.groupId) {
                            await MainActor.run {
                                chatModel.updateGroup(gInfo)
                            }
                        }
                    }
                }
            }
            updateAvailableContent()
        }
        if let draft = PopopxComposerDraftCache.restore(
            chatKey: draftChatId(cInfo.id, cInfo.groupChatScope()),
            forwarding: composeState.forwarding,
            from: chatModel
        ) {
            composeState = draft
        }
        if chat.chatStats.unreadChat {
            Task {
                await markChatUnread(chat, unreadChat: false)
            }
        }
        floatingButtonModel.updateOnListChange(scrollView.listState)
    }

    private func updateAvailableContent() {
        if case let .direct(contact) = chat.chatInfo,
           PopopxMeshBridgeIncomingChats.shared.isBridgeIncoming(contact.contactId)
            || PopopxHardwareContactDirectory.contains(contact.contactId) {
            availableContent = ContentFilter.allCases
            return
        }
        Task {
            let content: [ContentFilter]
            do {
                let contentTags = Set(try await apiGetChatContentTypes(chatId: chat.chatInfo.id)).union(ContentFilter.alwaysShow)
                content = ContentFilter.allCases.filter { contentTags.contains($0.contentTag) }
            } catch let error {
                logger.error("apiGetChatContentTypes error: \(responseError(error))")
                content = ContentFilter.allCases
            }
            await MainActor.run {
                availableContent = content
            }
        }
    }
    
    // Spec: spec/client/chat-view.md#scrollToItem
    private func scrollToItem(_ itemId: ChatItem.ID) {
        Task {
            do {
                var index = mergedItems.boxedValue.indexInParentItems[itemId]
                if index == nil {
                    let pagination = ChatPagination.around(chatItemId: itemId, count: ChatPagination.PRELOAD_COUNT * 2)
                    let oldSize = im.reversedChatItems.count
                    let triedToLoad = await loadChatItems(chat, pagination)
                    if !triedToLoad {
                        return
                    }
                    var repeatsLeft = 50
                    while oldSize == im.reversedChatItems.count && repeatsLeft > 0 {
                        try await Task.sleep(nanoseconds: 20_000000)
                        repeatsLeft -= 1
                    }
                    index = mergedItems.boxedValue.indexInParentItems[itemId]
                }
                if let index {
                    closeKeyboardAndRun {
                        Task {
                            await MainActor.run { animatedScrollingInProgress = true }
                            await scrollView.scrollToItemAnimated(min(im.reversedChatItems.count - 1, index))
                            await MainActor.run { animatedScrollingInProgress = false }
                        }
                    }
                }
            } catch {
                logger.error("Error scrolling to item: \(error)")
            }
        }
    }

    // Spec: spec/client/chat-view.md#searchToolbar
    private func searchToolbar() -> some View {
        let placeholder: LocalizedStringKey = contentFilter?.searchPlaceholder ?? "Search"
        return HStack(spacing: 12) {
            HStack(spacing: 4) {
                Image(systemName: "magnifyingglass")
                if let contentFilter {
                    Image(systemName: contentFilter.icon)
                }
                TextField(placeholder, text: $searchText)
                    .focused($searchFocussed)
                    .foregroundColor(theme.colors.onBackground)
                    .frame(maxWidth: .infinity)

                Button {
                    searchText = ""
                } label: {
                    Image(systemName: "xmark.circle.fill").opacity(searchText == "" ? 0 : 1)
                }
            }
            .padding(EdgeInsets(top: 7, leading: 7, bottom: 7, trailing: 7))
            .foregroundColor(theme.colors.secondary)
            .background(Color(.tertiarySystemFill))
            .cornerRadius(10.0)

            Button ("Cancel") {
                closeSearch()
                searchTextChanged("")
            }
        }
        .padding(.horizontal)
        .padding(.vertical, 8)
    }

    private func voiceWithoutFrame(_ ci: ChatItem) -> Bool {
        ci.content.msgContent?.isVoice == true && ci.content.text.count == 0 && ci.quotedItem == nil && ci.meta.itemForwarded == nil
    }

    // Spec: spec/client/chat-view.md#filtered
    private func filtered(_ reversedChatItems: Array<ChatItem>) -> Array<ChatItem> {
        reversedChatItems
            .enumerated()
            .filter { (index, chatItem) in
                if let mergeCategory = chatItem.mergeCategory, index > 0 {
                    mergeCategory != reversedChatItems[index - 1].mergeCategory
                } else {
                    true
                }
            }
            .map { $0.element }
    }

    /// One row of the message list. Extracted from `ScrollRepresentable`'s closure: inline, the row
    /// outgrew the type-checker's expression budget - the timeout wandered between neighbouring lines
    /// as pieces were pulled out one at a time, so the whole row now lives in its own method.
    private func chatItemsListRow(_ index: Int, _ mergedItem: MergedItem, listWidth: CGFloat) -> some View {
        let cInfo = chat.chatInfo
        let ci: ChatItem = switch mergedItem {
        case let .single(item, _, _): item.item
        case let .grouped(items, _, _, _, _, _, _, _): items.boxedValue.last!.item
        }
        let voiceNoFrame = voiceWithoutFrame(ci)
        let channelReceived = !ci.chatDir.sent && cInfo.isChannel
        // consecutive (no-avatar) received messages in channels drop the avatar-sized
        // left padding (see .leading padding below), so they get the full row width here
        // too — otherwise the reserved avatar inset would leave a gap on the right
        let channelReceivedNoAvatar = channelReceived && !shouldShowAvatar(mergedItem.newest().item, mergedItem.oldest().nextItem)
        let avatarColumn = scaledMemberImageSize(userFont) + 8
        // The percentage stays row-relative; the hard ceiling is what keeps bubbles and
        // every task card drawn inside one (progress / approval / choice / result) from
        // stretching without bound once the window stops being a phone.
        let rowWidth: CGFloat = cInfo.chatType == .group
            ? channelReceivedNoAvatar
                ? listWidth - 26
                : voiceNoFrame || channelReceived
                    ? (listWidth - 28) - avatarColumn
                    : (listWidth - 28) * 0.84 - avatarColumn
            : voiceNoFrame
                ? (listWidth - 32)
                : (listWidth - 32) * 0.84
        let maxWidth = min(rowWidth, PopopxAdaptiveLayout.maxMessageWidth)
        let isLastItem: Bool = index == mergedItems.boxedValue.items.count - 1
        return Group {
            if case .chatBanner = ci.content {
                VStack {
                    ChatBannerView(chat: chat)
                        .padding(.bottom, 90)
                        .padding(.top, 8)

                    let listItem = mergedItem.newest()
                    if let prevItem = listItem.prevItem {
                        DateSeparator(date: prevItem.meta.itemTs).padding(8)
                    }
                }
            } else {
                ChatItemWithMenu(
                    im: im,
                    chat: chat,
                    index: index,
                    isLastItem: isLastItem,
                    chatItem: ci,
                    scrollToItem: scrollToItem,
                    scrollToItemId: $scrollToItemId,
                    merged: mergedItem,
                    olderRow: mergedItemAfter(index),
                    listWidth: listWidth,
                    maxWidth: maxWidth,
                    channelTable: popopxBubbleTable,
                    composeState: $composeState,
                    selectedMember: $selectedMember,
                    showChatInfoSheet: $showChatInfoSheet,
                    revealedItems: $revealedItems,
                    selectedChatItems: $selectedChatItems,
                    forwardedChatItems: $forwardedChatItems,
                    searchText: $searchText,
                    contentFilter: $contentFilter,
                    closeKeyboardAndRun: closeKeyboardAndRun,
                    recognizeSchedule: beginRecognizeSchedule
                )
            }
        }
        // The modifier stack stays exactly as it was inline: the two environment lines each prevent a
        // measured crash, and `.id` is what re-fires `onAppear` per cell on iOS 15.
        .environmentObject(ChatModel.shared) // crashes on Cell size calculation without this line
        .environmentObject(theme) // crashes without this line when scrolling to the first unread in EndlessScrollVIew
        .environment(\.terminalLayout, terminal)
        .id(ci.id) // Required to trigger `onAppear` on iOS15
    }

    // Spec: spec/client/chat-view.md#chatItemsList
    private func chatItemsList() -> some View {
        return GeometryReader { g in
            //let _ = logger.debug("Reloading chatItemsList with number of itmes: \(im.reversedChatItems.count)")
            ScrollRepresentable(scrollView: scrollView) { (index: Int, mergedItem: MergedItem) in
                chatItemsListRow(index, mergedItem, listWidth: g.size.width)
            }
            .onAppear {
                if !im.isLoading {
                    updateWithInitiallyLoadedItems()
                }
            }
            .onChange(of: im.isLoading) { _, loading in
                if !loading {
                    updateWithInitiallyLoadedItems()
                }
            }
            .onChange(of: im.reversedChatItems, initial: false, chatItemsChanged)
            .onChange(of: revealedItems) { _, revealed in
                mergedItems.boxedValue = MergedItems.create(im, revealed)
                scrollView.updateItems(mergedItems.boxedValue.items)
            }
            .onReceive(NotificationCenter.default.publisher(for: .popopxRelaySentLedgerChanged)) { _ in
                // The anonymous-relay sent ledger is not a chat item, so a failed row that just became
                // "sent" would keep its old receipt until the next poll. Force-reload visible rows so
                // `receipt(of:)` re-reads the ledger at once.
                scrollView.updateItems(mergedItems.boxedValue.items, true)
            }
            .onChange(of: terminal) { _, _ in
                scrollView.updateItems(mergedItems.boxedValue.items, true)
            }
            .onChange(of: chat.id) { _, _ in
                allowLoadMoreItems = false
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
                    allowLoadMoreItems = true
                }
            }
            .padding(.vertical, -100)
            .onTapGesture {
                // Blank-area tap: un-focus without the freeze-prone `hideKeyboard()` (see its warning at
                // `AddGroupView` - it must not run on the main thread next to `.focused`). The binding
                // stops the legacy editor; the token stops the reshaped composer.
                keyboardVisible = false
                keyboardDismissToken += 1
            }
            .onChange(of: searchText) { _, s in
                if showSearch {
                    searchTextChanged(s)
                }
            }
        }
    }

    struct ChatBannerView: View {
        @EnvironmentObject var theme: AppTheme
        @AppStorage(DEFAULT_CHAT_ITEM_ROUNDNESS) private var roundness = defaultChatItemRoundness
        @ObservedObject var chat: Chat

        var body: some View {
            let v = VStack(spacing: 8) {
                ChatInfoImage(chat: chat, size: alertProfileImageSize)

                let badge = chat.chatInfo.nameBadge
                NameWithBadge(Text(chat.chatInfo.displayName).font(.title3), badge, .title3) { if let badge { showBadgeInfoAlert(chat.chatInfo.displayName, badge) } }
                    .multilineTextAlignment(.center)
                    .lineLimit(2)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: 240)

                let fullName = chat.chatInfo.fullName.trimmingCharacters(in: .whitespacesAndNewlines)
                if fullName != "" && fullName != chat.chatInfo.displayName && fullName != chat.chatInfo.displayName.trimmingCharacters(in: .whitespacesAndNewlines) {
                    Text(chat.chatInfo.fullName)
                        .font(.subheadline)
                        .multilineTextAlignment(.center)
                        .lineLimit(3)
                        .fixedSize(horizontal: false, vertical: true)
                        .frame(maxWidth: 260)
                }

                ProfileDescriptionView(shortDescr: chat.chatInfo.shortDescr, description: chat.chatInfo.profileDescription)
                    .padding(.horizontal)

                switch chat.chatInfo {
                case let .direct(contact):
                    contactPopopxNameView(contact, verifiable: false)
                case let .group(groupInfo, _):
                    groupPopopxNameView(groupInfo, verifiable: false)
                default:
                    EmptyView()
                }

                if let chatContext {
                    Text(chatContext)
                        .font(.callout)
                        .foregroundColor(theme.colors.secondary)
                        .padding(.top, 8)
                }
            }
            .frame(maxWidth: .infinity)
            .padding()
            .background(theme.appColors.receivedMessage)
            .clipShape(RoundedRectangle(cornerRadius: msgRectMaxRadius * roundness))
            if let (label, connLink) = chatAddress() {
                v.contextMenu {
                    Button {
                        // The prepared/contact address names its SMP host; the share carries the
                        // sealed code, matching the invitation screens.
                        let shareItems: [Any] = [popopxSharedLink(connLink)]
                        showShareSheet(items: shareItems)
                    } label: {
                        Label(label, systemImage: "square.and.arrow.up")
                    }
                }
                .padding(.horizontal)
            } else {
                v.padding(.horizontal)
            }

        }

        func chatAddress() -> (label: LocalizedStringKey, connLink: String)? {
            switch chat.chatInfo {
            case let .direct(contact):
                if !contact.nextConnectPrepared && !contact.nextAcceptContactRequest {
                    let connLink: String? = if let pct = contact.preparedContact, case .con = pct.uiConnLinkType {
                        pct.connLinkToConnect.popopxChatUri()
                    } else {
                        contact.profile.contactLink
                    }
                    if let connLink {
                        return ("POPOPX address", connLink)
                    }
                }
            case let .group(groupInfo, _):
                if !groupInfo.nextConnectPrepared {
                    if let pg = groupInfo.preparedGroup {
                        let connLink = pg.connLinkToConnect.popopxChatUri()
                        switch groupInfo.businessChat?.chatType {
                        case .none: return ("Group link", connLink)
                        case .business: return ("Business address", connLink)
                        default: ()
                        }
                    }
                }
            default: ()
            }
            return nil
        }

        var chatContext: LocalizedStringKey? {
            switch chat.chatInfo {
            case let .direct(contact):
                if contact.nextConnectPrepared, let linkType = contact.preparedContact?.uiConnLinkType {
                    switch linkType {
                    case .inv:
                        "Tap Connect to chat"
                    case .con:
                        contact.isBot ? "Tap Connect to use bot" : "Tap Connect to send request"
                    }
                } else if contact.nextAcceptContactRequest {
                    "Accept contact request"
                } else if case .bot = contact.profile.peerType {
                    "Bot"
                } else {
                    "Your contact"
                }
            case let .group(groupInfo, _):
                switch groupInfo.businessChat?.chatType {
                case .none:
                    if groupInfo.nextConnectPrepared {
                        groupInfo.useRelays ? "Tap Join channel" : "Tap Join group"
                    } else {
                        switch (groupInfo.membership.memberStatus) {
                        case .memInvited: groupInfo.useRelays ? "Join channel" : "Join group"
                        case .memCreator: groupInfo.useRelays ? "Your channel" : "Your group"
                        default: groupInfo.useRelays ? "Channel" : "Group"
                        }
                    }
                case .business:
                    if groupInfo.nextConnectPrepared {
                        "Tap Connect to chat"
                    } else {
                        "Business connection"
                    }
                case .customer:
                    "Your business contact"
                }
            default: nil
            }
        }
    }

    private var connectingText: LocalizedStringKey? {
        switch (chat.chatInfo) {
        case let .direct(contact):
            if !contact.sndReady && contact.active && !contact.sendMsgToConnect && !contact.nextAcceptContactRequest {
                (contact.preparedContact?.uiConnLinkType == .con && !contact.isBot) || contact.contactGroupMemberId != nil
                ? "contact should accept…"
                : "connecting…"
            } else {
                nil
            }
        case let .group(groupInfo, _):
            if groupInfo.useRelays {
                nil
            } else {
                switch (groupInfo.membership.memberStatus) {
                case .memUnknown: groupInfo.preparedGroup?.connLinkStartedConnection == true ? "connecting…" : nil
                case .memAccepted: "connecting…"
                default: nil
                }
            }
        default: nil
        }
    }

    private func updateWithInitiallyLoadedItems() {
        if mergedItems.boxedValue.items.isEmpty {
            mergedItems.boxedValue = MergedItems.create(im, revealedItems)
        }
        let unreadIndex = mergedItems.boxedValue.items.lastIndex(where: { $0.hasUnread() })
        let unreadItemId: Int64? = if let unreadIndex { mergedItems.boxedValue.items[unreadIndex].newest().item.id } else { nil }
        // this helps to speed up initial process of setting scroll position and reduce time needed
        // to layout items on screen
        let forcePosition = !appliedInitialScrollPosition
        if forcePosition {
            appliedInitialScrollPosition = true
        }
        if let unreadIndex, let unreadItemId {
            scrollView.setScrollPosition(unreadIndex, unreadItemId)
        }
        scrollView.updateItems(mergedItems.boxedValue.items)
        if let unreadIndex {
            scrollView.scrollToItem(unreadIndex)
        } else if forcePosition {
            // First load with nothing unread: land deterministically on the newest message. The layout
            // default would usually end there anyway, but the explicit placement is what makes the
            // landing independent of when the items and the bounds happen to meet.
            scrollView.scrollToBottom()
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
            allowLoadMoreItems = true
        }
    }

    // Spec: spec/client/chat-view.md#searchTextChanged
    private func searchTextChanged(_ s: String) {
        Task {
            await loadChat(chat: chat, im: im, contentTag: contentFilter?.contentTag, search: s)
            mergedItems.boxedValue = MergedItems.create(im, revealedItems)
            await MainActor.run {
                scrollView.updateItems(mergedItems.boxedValue.items)
            }
            if !s.isEmpty {
                scrollView.scrollToBottom()
            } else if let index = scrollView.listState.items.lastIndex(where: { $0.hasUnread() }) {
                // scroll to the top unread item
                scrollView.scrollToItem(index)
            } else {
                scrollView.scrollToBottom()
            }
        }
    }

    private struct FloatingButtons: View {
        @Environment(\.accessibilityReduceMotion) private var reduceMotion
        @ObservedObject var im: ItemsModel
        let theme: AppTheme
        let scrollView: EndlessScrollView<MergedItem>
        let chat: Chat
        @Binding var loadingMoreItems: Bool
        @Binding var loadingTopItems: Bool
        @Binding var requestedTopScroll: Bool
        @Binding var loadingBottomItems: Bool
        @Binding var requestedBottomScroll: Bool
        @Binding var animatedScrollingInProgress: Bool
        let listState: EndlessScrollView<MergedItem>.ListState
        @ObservedObject var model: FloatingButtonModel
        let reloadItems: () -> Void

        var body: some View {
            ZStack(alignment: .top) {
                if let date = model.date, date.timeIntervalSince1970 > 0 {
                     DateSeparator(date: date)
                         .padding(.vertical, 4).padding(.horizontal, 8)
                         .background(.thinMaterial)
                         .clipShape(Capsule())
                         .opacity(model.isDateVisible ? 1 : 0)
                         .padding(.vertical, 4)
                }
                VStack {
                    if model.unreadAbove > 0 && !animatedScrollingInProgress {
                        if loadingTopItems && requestedTopScroll {
                            circleButton { ProgressView() }
                        } else {
                            circleButton {
                                unreadCountText(model.unreadAbove)
                                    .font(.callout)
                                    .foregroundColor(theme.colors.primary)
                            }
                            .onTapGesture {
                                if loadingTopItems {
                                    requestedTopScroll = true
                                    requestedBottomScroll = false
                                } else {
                                    scrollToTopUnread()
                                }
                            }
                            .contextMenu {
                                Button {
                                    Task {
                                        await markChatRead(im, chat)
                                    }
                                } label: {
                                    Label("Mark read", systemImage: "checkmark")
                                }
                            }
                        }
                    }
                    Spacer()
                    if listState.firstVisibleItemIndex != 0 && !animatedScrollingInProgress {
                        if loadingBottomItems && requestedBottomScroll {
                            bottomCapsule { ProgressView() }
                        } else {
                            bottomCapsule {
                                if model.unreadBelow > 0 {
                                    Text(String(model.unreadBelow))
                                        .font(.callout.monospacedDigit())
                                        .foregroundColor(theme.colors.primary)
                                        .accessibilityLabel(Text(String(format: NSLocalizedString("New messages: %lld", comment: "unread below count"), model.unreadBelow)))
                                    Image(systemName: "chevron.down")
                                        .font(.caption.weight(.semibold))
                                        .foregroundColor(theme.colors.primary)
                                } else {
                                    Image(systemName: "chevron.down")
                                        .foregroundColor(theme.colors.primary)
                                }
                            }
                            .accessibilityLabel(Text(model.unreadBelow > 0 ? String(format: NSLocalizedString("New messages: %lld", comment: "unread below count"), model.unreadBelow) : NSLocalizedString("Back to latest", comment: "scroll to latest")))
                            .onTapGesture {
                                if loadingBottomItems || !im.lastItemsLoaded {
                                    requestedTopScroll = false
                                    requestedBottomScroll = true
                                } else {
                                    scrollToBottom()
                                }
                            }
                        }
                    }
                }
                .padding()
                .frame(maxWidth: .infinity, alignment: .trailing)
            }
            .onChange(of: loadingTopItems) { _, loading in
                if !loading && requestedTopScroll {
                    requestedTopScroll = false
                    scrollToTopUnread()
                }
            }
            .onChange(of: loadingBottomItems) { _, loading in
                if !loading && requestedBottomScroll && im.lastItemsLoaded {
                    requestedBottomScroll = false
                    scrollToBottom()
                }
            }
            .onDisappear(perform: model.resetDate)
        }

        private func scrollToTopUnread() {
            Task {
                if !im.chatState.splits.isEmpty {
                    await MainActor.run { loadingMoreItems = true }
                    await loadChat(chatId: chat.id, im: im, openAroundItemId: nil, clearItems: false)
                    await MainActor.run { reloadItems() }
                    if let index = listState.items.lastIndex(where: { $0.hasUnread() }) {
                        await MainActor.run { animatedScrollingInProgress = true }
                        await scrollView.scrollToItemAnimated(index)
                        await MainActor.run { animatedScrollingInProgress = false }
                    }
                    await MainActor.run { loadingMoreItems = false }
                } else if let index = listState.items.lastIndex(where: { $0.hasUnread() }) {
                    await MainActor.run { animatedScrollingInProgress = true }
                    // scroll to the top unread item
                    await scrollView.scrollToItemAnimated(index)
                    await MainActor.run { animatedScrollingInProgress = false }
                } else {
                    logger.debug("No more unread items, total: \(listState.items.count)")
                }
            }
        }

        private func scrollToBottom() {
            if reduceMotion {
                scrollView.scrollToItem(0, top: false)
                return
            }
            animatedScrollingInProgress = true
            Task {
                await scrollView.scrollToItemAnimated(0, top: false)
                await MainActor.run { animatedScrollingInProgress = false }
            }
        }

        /// A glass capsule rather than a floating circle: it can hold a count without growing a
        /// second badge, and the hairline keeps it legible on both the list and the composer edge.
        private func bottomCapsule<Content: View>(@ViewBuilder _ content: @escaping () -> Content) -> some View {
            HStack(spacing: PopopxMetrics.space2XS) { content() }
                .padding(.horizontal, PopopxMetrics.spaceM)
                .frame(minWidth: 52, minHeight: 40)
                .background(.ultraThinMaterial, in: Capsule())
                .overlay(
                    Capsule().strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
                )
                .shadow(color: .black.opacity(0.12), radius: 8, y: 3)
                .contentShape(Capsule())
        }

        private func circleButton<Content: View>(_ content: @escaping () -> Content) -> some View {
            ZStack {
                Circle()
                    .foregroundColor(Color(uiColor: .tertiarySystemGroupedBackground))
                    .frame(width: 44, height: 44)
                content()
            }
        }
    }

    private struct DateSeparator: View {
        let date: Date

        var body: some View {
            Text(String.localizedStringWithFormat(
                NSLocalizedString("%@, %@", comment: "format for date separator in chat"),
                date.formatted(.dateTime.weekday(.abbreviated)),
                date.formatted(
                    Calendar.current.isDate(date, equalTo: .now, toGranularity: .year)
                    ? .dateTime.day().month(.abbreviated)
                    : .dateTime.day().month(.abbreviated).year()
                )
            ))
            .font(.callout)
            .fontWeight(.medium)
            .foregroundStyle(.secondary)
        }
    }

    // Spec: spec/client/chat-view.md#callButton
    private func callButton(_ contact: Contact, _ media: CallMediaType, imageName: String) -> some View {
        Button {
            CallController.shared.startCall(contact, media)
        } label: {
            Image(systemName: imageName)
        }
    }

    private func endCallButton(_ call: Call) -> some View {
        Button {
            if CallController.useCallKit(), let callUUID = call.callUUID {
                CallController.shared.endCall(callUUID: callUUID)
            } else {
                CallController.shared.endCall(call: call) {}
            }
        } label: {
            Image(systemName: "phone.down.fill").tint(.red)
        }
    }

    private func searchButton() -> some View {
        Button {
            focusSearch()
        } label: {
            Label("Search", systemImage: "magnifyingglass")
        }
    }

    private func contentFilterMenu(withLabel: Bool) -> some View {
        Menu {
            ForEach(availableContent, id: \.self) { type in
                Button {
                    setContentFilter(type)
                } label: {
                    Label(type.label, systemImage: contentFilter == type ? type.iconFilled : type.icon)
                }
            }
            if contentFilter != nil {
                Button {
                    closeSearch()
                } label: {
                    Label("All messages", systemImage: "bubble.left.and.text.bubble.right")
                }
            }
        } label: {
            let icon = contentFilter == nil ? "photo.on.rectangle" : "photo.on.rectangle.fill"
            if withLabel {
                Label("Filter", systemImage: icon)
            } else {
                Image(systemName: icon)
            }
        }
    }

    private func focusSearch() {
        showSearch = true
        searchFocussed = true
        searchText = ""
    }

    private func setContentFilter(_ type: ContentFilter) {
        if (contentFilter == type) { return }
        contentFilter = type
        showSearch = true
        searchText = ""
        searchTextChanged("")
    }

    private func closeSearch() {
        showSearch = false
        searchText = ""
        searchFocussed = false
        contentFilter = nil
        updateAvailableContent()
    }

    private func closeKeyboardAndRun(_ action: @escaping () -> Void) {
        var delay: TimeInterval = 0
        if keyboardVisible || keyboardHiddenDate.timeIntervalSinceNow >= -1 || showSearch {
            delay = 0.5
            closeSearch()
            hideKeyboard()
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + delay) {
            action()
        }
    }

    private func addMembersButton() -> some View {
        Button {
            if case let .group(gInfo, _) = chat.chatInfo {
                Task { await chatModel.loadGroupMembers(gInfo) { showAddMembersSheet = true } }
            }
        } label: {
            Label("Invite member", systemImage: "person.crop.circle.badge.plus")
        }
    }

    private func groupLinkButton() -> some View {
        Button {
            if case let .group(gInfo, _) = chat.chatInfo {
                Task {
                    do {
                        if let gLink = try apiGetGroupLink(gInfo.groupId) {
                            groupLink = gLink
                            groupLinkMemberRole = gLink.acceptMemberRole
                        }
                    } catch let error {
                        logger.error("ChatView apiGetGroupLink: \(responseError(error))")
                    }
                    showGroupLinkSheet = true
                }
            }
        } label: {
            if case let .group(gInfo, _) = chat.chatInfo, gInfo.useRelays {
                Label("Channel link", systemImage: "link")
            } else {
                Label("Group link", systemImage: "link.badge.plus")
            }
        }
    }

    private func showModerateSelectedMessagesAlert(_ groupInfo: GroupInfo) {
        guard let count = selectedChatItems?.count, count > 0 else { return }

        AlertManager.shared.showAlert(Alert(
            title: Text(count == 1 ? "Delete member message?" : "Delete \(count) messages of members?"),
            message: Text(
                groupInfo.fullGroupPreferences.fullDelete.on
                ? (count == 1 ? "The message will be deleted for all members." : "The messages will be deleted for all members.")
                : (count == 1 ? "The message will be marked as moderated for all members." : "The messages will be marked as moderated for all members.")
            ),
            primaryButton: .destructive(Text("Delete")) {
                if let selected = selectedChatItems {
                    deleteMessages(chat, selected.sorted(), .cidmBroadcast, moderate: true, deletedSelectedMessages)
                }
            },
            secondaryButton: .cancel()
        ))
    }

    // Spec: spec/client/chat-view.md#deletedSelectedMessages
    private func deletedSelectedMessages() async {
        await MainActor.run {
            withAnimation {
                selectedChatItems = nil
            }
        }
    }

    // Spec: spec/client/chat-view.md#forwardSelectedMessages
    private func forwardSelectedMessages() {
        Task {
            do {
                if let selectedChatItems {
                    let (validItems, confirmation) = try await apiPlanForwardChatItems(
                        type: chat.chatInfo.chatType,
                        id: chat.chatInfo.apiId,
                        scope: chat.chatInfo.groupChatScope(),
                        itemIds: Array(selectedChatItems)
                    )
                    if let confirmation {
                        if validItems.count > 0 {
                            showAlert(
                                String.localizedStringWithFormat(
                                    NSLocalizedString("Forward %d message(s)?", comment: "alert title"),
                                    validItems.count
                                ),
                                message: forwardConfirmationText(confirmation) + "\n" +
                                    NSLocalizedString("Forward messages without files?", comment: "alert message")
                            ) {
                                switch confirmation {
                                case let .filesNotAccepted(fileIds):
                                    [forwardAction(validItems), downloadAction(fileIds), cancelAlertAction]
                                default:
                                    [forwardAction(validItems), cancelAlertAction]
                                }
                            }
                        } else {
                            showAlert(
                                NSLocalizedString("Nothing to forward!", comment: "alert title"),
                                message: forwardConfirmationText(confirmation)
                            ) {
                                switch confirmation {
                                case let .filesNotAccepted(fileIds):
                                    [downloadAction(fileIds), cancelAlertAction]
                                default:
                                    [okAlertAction]
                                }
                            }
                        }
                    } else {
                        await openForwardingSheet(validItems)
                    }
                }
            } catch {
                logger.error("Plan forward chat items failed: \(error.localizedDescription)")
            }
        }

        func forwardConfirmationText(_ fc: ForwardConfirmation) -> String {
            switch fc {
            case let .filesNotAccepted(fileIds):
                String.localizedStringWithFormat(
                    NSLocalizedString("%d file(s) were not downloaded.", comment: "forward confirmation reason"),
                    fileIds.count
                )
            case let .filesInProgress(filesCount):
                String.localizedStringWithFormat(
                    NSLocalizedString("%d file(s) are still being downloaded.", comment: "forward confirmation reason"),
                    filesCount
                )
            case let .filesMissing(filesCount):
                String.localizedStringWithFormat(
                    NSLocalizedString("%d file(s) were deleted.", comment: "forward confirmation reason"),
                    filesCount
                )
            case let .filesFailed(filesCount):
                String.localizedStringWithFormat(
                    NSLocalizedString("%d file(s) failed to download.", comment: "forward confirmation reason"),
                    filesCount
                )
            }
        }

        func forwardAction(_ items: [Int64]) -> UIAlertAction {
            UIAlertAction(
                title: NSLocalizedString("Forward messages", comment: "alert action"),
                style: .default,
                handler: { _ in Task { await openForwardingSheet(items) } }
            )
        }

        func downloadAction(_ fileIds: [Int64]) -> UIAlertAction {
            UIAlertAction(
                title: NSLocalizedString("Download files", comment: "alert action"),
                style: .default,
                handler: { _ in
                    Task {
                        if let user = ChatModel.shared.currentUser {
                            await receiveFiles(user: user, fileIds: fileIds)
                        }
                    }
                }
            )
        }

        func openForwardingSheet(_ items: [Int64]) async {
            var items = Set(items)
            var fci = [ChatItem]()
            for reversedChatItem in im.reversedChatItems {
                if items.contains(reversedChatItem.id) {
                    items.remove(reversedChatItem.id)
                    fci.insert(reversedChatItem, at: 0)
                }
                if items.isEmpty { break }
            }
            await MainActor.run { forwardedChatItems = fci }
        }
    }

    // The on-device model (rules when no model answers) turns one message into a calendar
    // draft on this phone; the sheet asks the person to confirm every field before a write.
    private func beginRecognizeSchedule(_ ci: ChatItem) {
        let text = ci.content.text
        Task {
            let draft = await PopopxCalendarDraftExtractor.extract(from: text)
            await MainActor.run {
                if let draft {
                    scheduleDraft = draft
                } else {
                    showScheduleNoTime = true
                }
            }
        }
    }

    // Spec: spec/client/chat-view.md#loadChatItems
    private func loadChatItems(_ chat: Chat, _ pagination: ChatPagination) async -> Bool {
        if loadingMoreItems { return false }
        await MainActor.run {
            loadingMoreItems = true
            if case .before = pagination {
                loadingTopItems = true
            } else if case .after = pagination {
                loadingBottomItems = true
            }
        }
        let triedToLoad = await loadChatItemsUnchecked(chat, pagination)
        await MainActor.run {
            loadingMoreItems = false
            if case .before = pagination {
                loadingTopItems = false
            } else if case .after = pagination {
                loadingBottomItems = false
            }
        }
        return triedToLoad
    }

    private func loadChatItemsUnchecked(_ chat: Chat, _ pagination: ChatPagination) async -> Bool {
        await apiLoadMessages(
            chat.chatInfo.id,
            im,
            pagination,
            contentFilter?.contentTag,
            searchText,
            nil,
            { visibleItemIndexesNonReversed(im, scrollView.listState, mergedItems.boxedValue) }
        )
        return true
    }

    func stopAudioPlayer() {
        VoiceItemState.chatView.values.forEach { $0.audioPlayer?.stop() }
        VoiceItemState.chatView = [:]
    }

    // Spec: spec/client/chat-view.md#onChatItemsUpdated
    func onChatItemsUpdated() {
        if !mergedItems.boxedValue.isActualState() {
            //logger.debug("Items are not actual, waiting for the next update: \(String(describing: mergedItems.boxedValue.splits))  \(im.chatState.splits), \(mergedItems.boxedValue.indexInParentItems.count) vs \(im.reversedChatItems.count)")
            return
        }
        floatingButtonModel.updateOnListChange(scrollView.listState)
        preloadIfNeeded(
            im,
            $allowLoadMoreItems,
            $ignoreLoadingRequests,
            scrollView.listState,
            mergedItems,
            loadItems: { unchecked, pagination in
                if unchecked {
                    await loadChatItemsUnchecked(chat, pagination)
                } else {
                    await loadChatItems(chat, pagination)
                }
            },
            loadLastItems: {
                if !loadingMoreItems {
                    await loadLastItems($loadingMoreItems, loadingBottomItems: $loadingBottomItems, chat, im)
                }
            }
        )
    }

    // Spec: spec/client/chat-view.md#ChatItemWithMenu
    struct ChatItemWithMenu: View {
        @ObservedObject var im: ItemsModel
        @EnvironmentObject var m: ChatModel
        @EnvironmentObject var theme: AppTheme
        @Environment(\.terminalLayout) private var terminal
        @Environment(\.dynamicTypeSize) private var userFont
        @Environment(\.layoutDirection) private var layoutDirection
        @AppStorage(DEFAULT_PROFILE_IMAGE_CORNER_RADIUS) private var profileRadius = defaultProfileImageCorner
        @ObservedObject var chat: Chat
        @ObservedObject var dummyModel: ChatItemDummyModel = .shared
        /// Redundant SMP copies of a mesh-routed reply: the row is hidden here rather than only deleted,
        /// so the timeline is correct even when the cleanup delete has not run yet.
        @ObservedObject private var duplicateFilter = PopopxDuplicateInboundFilter.shared
        let index: Int
        let isLastItem: Bool
        let chatItem: ChatItem
        let scrollToItem: (ChatItem.ID) -> Void
        @Binding var scrollToItemId: ChatItem.ID?
        let merged: MergedItem
        let olderRow: MergedItem?
        let listWidth: CGFloat
        let maxWidth: CGFloat
        /// [B5] The whole table is computed once in ChatView and row rendering only consults the dictionary (per-row await is the pattern the bubble forbids,
        /// PopopxMessageBubble.swift:22). The declaration position decides the argument order of the memberwise init, so do not move it up.
        let channelTable: PopopxBubbleChannelTable
        @Binding var composeState: ComposeState
        @Binding var selectedMember: GMember?
        @Binding var showChatInfoSheet: Bool
        @Binding var revealedItems: Set<Int64>

        @State private var deletingItem: ChatItem? = nil
        @State private var showDeleteMessage = false
        @State private var deletingItems: [Int64] = []
        @State private var showDeleteMessages = false
        @State private var archivingReports: Set<Int64>? = nil
        @State private var showArchivingReports = false
        @State private var showChatItemInfoSheet: Bool = false
        @State private var chatItemInfo: ChatItemInfo?
        @State private var chatItemInfoItem: ChatItem?
        @State private var msgWidth: CGFloat = 0
        @State private var touchInProgress: Bool = false

        @Binding var selectedChatItems: Set<Int64>?
        @Binding var forwardedChatItems: [ChatItem]

        @Binding var searchText: String
        @Binding var contentFilter: ContentFilter?
        var closeKeyboardAndRun: (@escaping () -> Void) -> Void
        var recognizeSchedule: (ChatItem) -> Void

        @State private var allowMenu: Bool = true
        @State private var markedRead = false
        @State private var markReadTask: Task<Void, Never>? = nil
        @State private var actionSheet: SomeActionSheet? = nil
        @State private var swipeOffset: CGFloat = 0
        @State private var swipeExclusionFrames: [CGRect] = []

        var revealed: Bool { revealedItems.contains(chatItem.id) }

        private var memberImageSize: CGFloat {
            scaledMemberImageSize(userFont)
        }

        typealias ItemSeparation = (timestamp: Bool, largeGap: Bool, date: Date?)

        private func reveal(_ yes: Bool) -> Void {
            merged.revealItems(yes, $revealedItems)
        }

        func getItemSeparation(_ chatItem: ChatItem, _ prevItem: ChatItem?) -> ItemSeparation {
            guard let prevItem else {
                return ItemSeparation(timestamp: true, largeGap: true, date: nil)
            }

            let sameMemberAndDirection = if case .groupRcv(let prevGroupMember) = prevItem.chatDir, case .groupRcv(let groupMember) = chatItem.chatDir {
                groupMember.groupMemberId == prevGroupMember.groupMemberId
            } else if case .channelRcv = chatItem.chatDir, case .channelRcv = prevItem.chatDir {
                true
            } else {
                chatItem.chatDir.sent == prevItem.chatDir.sent
            }
            let largeGap = !sameMemberAndDirection || prevItem.meta.itemTs.timeIntervalSince(chatItem.meta.itemTs) > 120

            return ItemSeparation(
                timestamp: largeGap || formatTimestampMeta(chatItem.meta.itemTs) != formatTimestampMeta(prevItem.meta.itemTs),
                largeGap: largeGap,
                date: Calendar.current.isDate(chatItem.meta.itemTs, inSameDayAs: prevItem.meta.itemTs) ? nil : prevItem.meta.itemTs
            )
        }

        /// The bottom of a run, not its top: a collapsed group is drawn as one bubble and always
        /// owns its outer bottom corner; a revealed row owns it only when the older neighbour
        /// belongs to another run. This is the same 120 s / same-sender test as above, read
        /// toward the older side.
        private var tailOnOldest: Bool {
            if case .single = merged { return true }
            if !merged.revealed { return true }
            guard let older = merged.oldest().nextItem else { return true }
            return getItemSeparation(older, merged.oldest().item).largeGap
        }

        var body: some View {
            let last = isLastItem ? im.reversedChatItems.last : nil
            let listItem = merged.newest()
            let item = listItem.item
            let range: ClosedRange<Int>? = if case let .grouped(_, _, _, rangeInReversed, _, _, _, _) = merged {
                rangeInReversed.boxedValue
            } else {
                nil
            }
            let showAvatar = terminal ? terminalItemShowsSender(item, merged.oldest().nextItem) : shouldShowAvatar(item, merged.oldest().nextItem)
            let single = switch merged {
            case .single: true
            default: false
            }
            let itemSeparation = getItemSeparation(item, single || revealed ? listItem.prevItem: nil)
            return VStack(spacing: 0) {
                if let last {
                    DateSeparator(date: last.meta.itemTs).padding(8)
                }
                chatItemListView(range, showAvatar, item, itemSeparation)
                    .overlay {
                        if let selected = selectedChatItems, chatItem.canBeDeletedForSelf {
                            Color.clear
                                .contentShape(Rectangle())
                                .simultaneousGesture(TapGesture().onEnded {
                                    let checked = selected.contains(chatItem.id)
                                    selectUnselectChatItem(select: !checked, chatItem)
                                })
                        }
                    }
                if let date = itemSeparation.date {
                    DateSeparator(date: date).padding(8)
                }
            }
            .onAppear {
                if markedRead {
                    return
                } else {
                    markedRead = true
                }
                if let range {
                    let (itemIds, unreadMentions) = unreadItemIds(range)
                    let syntheticIds = syntheticLedgerIds(range)
                    if !itemIds.isEmpty || !syntheticIds.isEmpty {
                        waitToMarkRead {
                            if !itemIds.isEmpty {
                                await apiMarkChatItemsRead(im, chat.chatInfo, itemIds, mentionsRead: unreadMentions)
                            }
                            if !syntheticIds.isEmpty {
                                // The rows are shown as read now; release the unread increment
                                // their arrival added so the list badge clears as soon as the
                                // chat is opened, including rows the ledger reload rendered as read.
                                await MainActor.run {
                                    _ = ChatModel.shared.clearSyntheticUnread(
                                        chat.chatInfo,
                                        sharedMessageIds: syntheticIds
                                    )
                                }
                            }
                            for shared in syntheticIds {
                                await popopxMarkSyntheticInboxRead(sharedMessageId: shared)
                            }
                        }
                    }
                } else if chatItem.isRcvNew  {
                    waitToMarkRead {
                        await apiMarkChatItemsRead(im, chat.chatInfo, [chatItem.id], mentionsRead: chatItem.meta.userMention ? 1 : 0)
                    }
                } else if chatItem.id < 0, let shared = chatItem.meta.itemSharedMsgId {
                    waitToMarkRead {
                        await MainActor.run {
                            _ = ChatModel.shared.clearSyntheticUnread(chat.chatInfo, sharedMessageIds: [shared])
                        }
                        await popopxMarkSyntheticInboxRead(sharedMessageId: shared)
                    }
                }
            }
            .onDisappear {
                markReadTask?.cancel()
                markedRead = false
            }
            .actionSheet(item: $actionSheet) { $0.actionSheet }
            // skip updating struct on touch if no need to show GoTo button
            .if(touchInProgress || searchIsNotBlank || (chatItem.meta.itemForwarded != nil && chatItem.meta.itemForwarded != .unknown)) {
                // long press listener steals taps from top-level listener, so repeating it's logic here as well
                $0.onTapGesture {
                    hideKeyboard()
                }
                .onLongPressGesture(minimumDuration: .infinity, perform: {}, onPressingChanged: { pressing in
                    touchInProgress = pressing
                })
            }
        }

        private func unreadItemIds(_ range: ClosedRange<Int>) -> ([ChatItem.ID], Int) {
            var unreadItems: [ChatItem.ID] = []
            var unreadMentions: Int = 0

            for i in range {
                if i < 0 || i >= im.reversedChatItems.count {
                    break
                }
                let ci = im.reversedChatItems[i]
                if ci.isRcvNew {
                    unreadItems.append(ci.id)
                    if ci.meta.userMention {
                        unreadMentions += 1
                    }
                }
            }

            return (unreadItems, unreadMentions)
        }

        /// Shared ids carried by the negative-id synthetic rows in a displayed group: the ledgers
        /// behind them are marked read when the rows appear.
        private func syntheticLedgerIds(_ range: ClosedRange<Int>) -> [String] {
            var keys: [String] = []
            for i in range {
                if i < 0 || i >= im.reversedChatItems.count {
                    break
                }
                let ci = im.reversedChatItems[i]
                if ci.id < 0, let shared = ci.meta.itemSharedMsgId, !shared.isEmpty {
                    keys.append(shared)
                }
            }
            return keys
        }

        private func waitToMarkRead(_ op: @Sendable @escaping () async -> Void) {
            markReadTask = Task {
                do {
                    _ = try await Task.sleep(nanoseconds: 600_000000)
                    if m.chatId == chat.chatInfo.id {
                        await op()
                    }
                } catch {
                    // task was cancelled
                }
            }
        }

        private var searchIsNotBlank: Bool {
            get {
                (searchText.count > 0 && !searchText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty) || contentFilter != nil
            }
        }

        @available(iOS 16.0, *)
        struct MemberLayout: Layout {
            let spacing: Double
            let msgWidth: Double

            private func sizes(subviews: Subviews, proposal: ProposedViewSize) -> (CGSize, CGSize) {
                assert(subviews.count == 2, "member layout must contain exactly two subviews")
                let roleSize = subviews[1].sizeThatFits(proposal)
                let memberSize = subviews[0].sizeThatFits(
                    ProposedViewSize(
                        width: (proposal.width ?? msgWidth) - roleSize.width,
                        height: proposal.height
                    )
                )
                return (memberSize, roleSize)
            }

            func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout Void) -> CGSize {
                let (memberSize, roleSize) = sizes(subviews: subviews, proposal: proposal)
                return CGSize(
                    width: min(
                        proposal.width ?? msgWidth,
                        max(msgWidth, roleSize.width + spacing + memberSize.width)
                    ),
                    height: max(memberSize.height, roleSize.height)
                )
            }

            func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout Void) {
                let (memberSize, roleSize) = sizes(subviews: subviews, proposal: proposal)
                subviews[0].place(
                    at: CGPoint(x: bounds.minX, y: bounds.midY - memberSize.height / 2),
                    proposal: ProposedViewSize(memberSize)
                )
                subviews[1].place(
                    at: CGPoint(
                        x: bounds.minX + max(memberSize.width + spacing, msgWidth - roleSize.width),
                        y: bounds.midY - roleSize.height / 2
                    ),
                    proposal: ProposedViewSize(roleSize)
                )
            }
        }

        @ViewBuilder func chatItemListView(
            _ range: ClosedRange<Int>?,
            _ showAvatar: Bool,
            _ ci: ChatItem,
            _ itemSeparation: ItemSeparation
        ) -> some View {
            let bottomPadding: Double = itemSeparation.largeGap ? 10 : 2
            if terminal {
                terminalItemRow(range, showAvatar, ci, itemSeparation)
            } else if case .channelRcv = ci.chatDir,
               case let .group(groupInfo, _) = chat.chatInfo {
                if showAvatar {
                    VStack(alignment: .leading, spacing: 4) {
                        if ci.content.showMemberName {
                            Group {
                                Group {
                                    MemberLayout(spacing: 16, msgWidth: msgWidth) {
                                        Text(groupInfo.chatViewName)
                                            .lineLimit(1)
                                        Text(NSLocalizedString("channel", comment: "shown as sender role for channel messages"))
                                            .fontWeight(.semibold)
                                            .lineLimit(1)
                                            .padding(.trailing, 8)
                                    }
                                }
                                .frame(
                                    maxWidth: maxWidth,
                                    alignment: chatItem.chatDir.sent ? .trailing : .leading
                                )
                            }
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .padding(.leading, memberImageSize + 10 + (selectedChatItems != nil && ci.canBeDeletedForSelf ? 12 + 24 : 0))
                            .padding(.top, 3)
                        }
                        HStack(alignment: .center, spacing: 0) {
                            if selectedChatItems != nil && ci.canBeDeletedForSelf {
                                SelectedChatItem(ciId: ci.id, selectedChatItems: $selectedChatItems)
                                    .padding(.trailing, 12)
                            }
                            HStack(alignment: .top, spacing: 10) {
                                ProfileImage(imageStr: groupInfo.image, icon: Image(systemName: groupInfo.chatIconName), size: memberImageSize, backgroundColor: theme.colors.background)
                                    .simultaneousGesture(TapGesture().onEnded {
                                        showChatInfoSheet = true
                                    })
                                chatItemWithMenu(ci, range, maxWidth, itemSeparation)
                                    .onPreferenceChange(DetermineWidth.Key.self) { msgWidth = $0 }
                            }
                        }
                    }
                    .padding(.bottom, bottomPadding)
                    .padding(.trailing)
                    .padding(.leading, 12)
                } else {
                    HStack(alignment: .center, spacing: 0) {
                        if selectedChatItems != nil && ci.canBeDeletedForSelf {
                            SelectedChatItem(ciId: ci.id, selectedChatItems: $selectedChatItems)
                                .padding(.leading, 12)
                        }
                        chatItemWithMenu(ci, range, maxWidth, itemSeparation)
                            .padding(.trailing)
                            .padding(.leading, chat.chatInfo.isChannel ? nil : 10 + memberImageSize + 12)
                    }
                    .padding(.bottom, bottomPadding)
                }
            } else if case let .groupRcv(member) = ci.chatDir,
               case let .group(groupInfo, _) = chat.chatInfo {
                if showAvatar {
                    VStack(alignment: .leading, spacing: 4) {
                        if ci.content.showMemberName {
                            Group {
                                let (prevMember, memCount): (GroupMember?, Int) =
                                if let range = range {
                                    m.getPrevHiddenMember(member, range)
                                } else {
                                    (nil, 1)
                                }
                                if memCount == 1 && (member.memberRole > .member || ci.meta.showGroupAsSender) {
                                    let (name, role) = if ci.meta.showGroupAsSender {
                                        (groupInfo.chatViewName, NSLocalizedString("group", comment: "shown on group welcome message"))
                                    } else {
                                        (member.chatViewName, member.memberRole.text(isChannel: groupInfo.isChannel))
                                    }
                                    Group {
                                        MemberLayout(spacing: 16, msgWidth: msgWidth) {
                                            NameWithBadge(Text(name), ci.meta.showGroupAsSender ? nil : member.nameBadge, .caption1)
                                                .lineLimit(1)
                                            Text(role)
                                                .fontWeight(.semibold)
                                                .lineLimit(1)
                                                .padding(.trailing, 8)
                                        }
                                    }
                                    .frame(
                                        maxWidth: maxWidth,
                                        alignment: chatItem.chatDir.sent ? .trailing : .leading
                                    )
                                } else {
                                    NameWithBadge(Text(memberNames(member, prevMember, memCount)), memCount == 1 ? member.nameBadge : nil, .caption1)
                                        .lineLimit(2)
                                }
                            }
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .padding(.leading, memberImageSize + 10 + (selectedChatItems != nil && ci.canBeDeletedForSelf ? 12 + 24 : 0))
                                .padding(.top, 3) // this is in addition to message sequence gap
                        }
                        HStack(alignment: .center, spacing: 0) {
                            if selectedChatItems != nil && ci.canBeDeletedForSelf {
                                SelectedChatItem(ciId: ci.id, selectedChatItems: $selectedChatItems)
                                    .padding(.trailing, 12)
                            }
                            HStack(alignment: .top, spacing: 10) {
                                if ci.meta.showGroupAsSender {
                                    ProfileImage(imageStr: groupInfo.image, icon: Image(systemName: groupInfo.chatIconName), size: memberImageSize, backgroundColor: theme.colors.background)
                                        .simultaneousGesture(TapGesture().onEnded {
                                            showChatInfoSheet = true
                                        })
                                } else {
                                    MemberProfileImage(member, size: memberImageSize, backgroundColor: theme.colors.background)
                                        .simultaneousGesture(TapGesture().onEnded {
                                            if let mem = m.getGroupMember(member.groupMemberId) {
                                                selectedMember = mem
                                            } else {
                                                let mem = GMember.init(member)
                                                m.groupMembers.append(mem)
                                                m.groupMembersIndexes[member.groupMemberId] = m.groupMembers.count - 1
                                                selectedMember = mem
                                            }
                                        })
                                }
                                chatItemWithMenu(ci, range, maxWidth, itemSeparation)
                                    .onPreferenceChange(DetermineWidth.Key.self) { msgWidth = $0 }
                            }
                        }
                    }
                    .padding(.bottom, bottomPadding)
                    .padding(.trailing)
                    .padding(.leading, 12)
                } else {
                    HStack(alignment: .center, spacing: 0) {
                        if selectedChatItems != nil && ci.canBeDeletedForSelf {
                            SelectedChatItem(ciId: ci.id, selectedChatItems: $selectedChatItems)
                                .padding(.leading, 12)
                        }
                        chatItemWithMenu(ci, range, maxWidth, itemSeparation)
                            .padding(.trailing)
                            .padding(.leading, chat.chatInfo.isChannel ? nil : 10 + memberImageSize + 12)
                    }
                    .padding(.bottom, bottomPadding)
                }
            } else {
                HStack(alignment: .center, spacing: 0) {
                    if selectedChatItems != nil && ci.canBeDeletedForSelf {
                        if chat.chatInfo.chatType == .group {
                            SelectedChatItem(ciId: ci.id, selectedChatItems: $selectedChatItems)
                                .padding(.leading, 12)
                        } else {
                            SelectedChatItem(ciId: ci.id, selectedChatItems: $selectedChatItems)
                                .padding(.leading)
                        }
                    }
                    chatItemWithMenu(ci, range, maxWidth, itemSeparation)
                        .padding(.horizontal)
                }
                .padding(.bottom, bottomPadding)
            }
        }

        private func memberNames(_ member: GroupMember, _ prevMember: GroupMember?, _ memCount: Int) -> LocalizedStringKey {
            let name = member.displayName
            return if let prevName = prevMember?.displayName {
                memCount > 2
                ? "\(name), \(prevName) and \(memCount - 2) members"
                : "\(name) and \(prevName)"
            } else {
                "\(name)"
            }
        }

        private func terminalItemRow(_ range: ClosedRange<Int>?, _ showSender: Bool, _ ci: ChatItem, _ itemSeparation: ItemSeparation) -> some View {
            let selecting = selectedChatItems != nil && ci.canBeDeletedForSelf
            let leading: CGFloat = selecting ? 4 + 24 : 0
            let gutter = chat.chatInfo.chatType == .group ? memberImageSize + chatItemTextPadding : 0
            let older = merged.oldest().nextItem
            let topGap = terminalRowGap(
                ci,
                older,
                separated: terminalRowsSeparated(olderRow),
                largeGap: older.map { getItemSeparation($0, merged.oldest().item).largeGap } ?? false,
                hasSenderRow: showSender
            )
            return ZStack(alignment: .leading) {
                if selecting {
                    SelectedChatItem(ciId: ci.id, selectedChatItems: $selectedChatItems)
                        .padding(.leading, 8)
                }
                TerminalChatItemRow(
                    sender: showSender ? chatItemSender(ci, range) : nil,
                    gutter: gutter,
                    topGap: topGap,
                    contentStartsWithCard: terminalItemStartsWithCard(ci, revealed: revealed)
                ) {
                    chatItemWithMenu(ci, range, min(maxWidth, listWidth - leading - gutter - 2 * chatItemTextPadding), itemSeparation)
                }
                .padding(.leading, leading)
            }
            .padding(.bottom, index == 0 && itemSeparation.largeGap ? 8 : itemSeparation.date == nil ? 0 : terminalLevelStep)
            .background(selectedChatItems?.contains(ci.id) == true ? theme.colors.primary.opacity(0.1) : Color.clear)
        }

        private func terminalRowsSeparated(_ olderRow: MergedItem?) -> Bool {
            guard let olderRow else { return false }
            let newest = olderRow.newest()
            if case .chatBanner = newest.item.content { return true }
            return getItemSeparation(newest.item, olderRow.revealed ? newest.prevItem : nil).date != nil
        }

        private func chatItemSender(_ ci: ChatItem, _ range: ClosedRange<Int>?) -> ChatItemSender {
            let cInfo = chat.chatInfo
            switch (ci.chatDir, cInfo) {
            case let (_, .group(groupInfo, _)) where ci.channelIsSender:
                return ChatItemSender(name: Text(groupInfo.chatViewName), role: NSLocalizedString("channel", comment: "shown as sender role for channel messages"), own: ci.chatDir.sent, image: groupSenderImage(groupInfo))
            case (.directRcv, _):
                return ChatItemSender(name: Text(cInfo.displayName), badge: cInfo.nameBadge, own: false)
            case let (.groupRcv(member), .group(groupInfo, _)):
                if ci.meta.showGroupAsSender {
                    return ChatItemSender(name: Text(groupInfo.chatViewName), role: NSLocalizedString("group", comment: "shown on group welcome message"), own: false, image: groupSenderImage(groupInfo))
                }
                let (prevMember, memCount): (GroupMember?, Int) = if let range { m.getPrevHiddenMember(member, range) } else { (nil, 1) }
                return ChatItemSender(
                    name: Text(memberNames(member, prevMember, memCount)),
                    badge: prevMember == nil && memCount == 1 ? member.nameBadge : nil,
                    role: memCount == 1 ? senderRole(member, groupInfo) : nil,
                    own: false,
                    image: AnyView(
                        MemberProfileImage(member, size: memberImageSize, backgroundColor: theme.colors.background)
                            .simultaneousGesture(TapGesture().onEnded {
                                if let mem = m.getGroupMember(member.groupMemberId) {
                                    selectedMember = mem
                                } else {
                                    let mem = GMember.init(member)
                                    m.groupMembers.append(mem)
                                    m.groupMembersIndexes[member.groupMemberId] = m.groupMembers.count - 1
                                    selectedMember = mem
                                }
                            })
                    )
                )
            case let (.groupSnd, .group(groupInfo, _)):
                let membership = groupInfo.membership
                return ChatItemSender(
                    name: Text(membership.displayName),
                    badge: membership.nameBadge,
                    role: senderRole(membership, groupInfo),
                    own: true,
                    image: AnyView(MemberProfileImage(membership, size: memberImageSize, backgroundColor: theme.colors.background))
                )
            default:
                return cInfo.incognito
                ? ChatItemSender(name: Text("Incognito"), own: true)
                : ChatItemSender(name: Text(m.currentUser?.displayName ?? ""), badge: m.currentUser?.profile.localBadge, own: true)
            }
        }

        private func groupSenderImage(_ groupInfo: GroupInfo) -> AnyView {
            AnyView(
                ProfileImage(imageStr: groupInfo.image, icon: Image(systemName: groupInfo.chatIconName), size: memberImageSize, backgroundColor: theme.colors.background)
                    .simultaneousGesture(TapGesture().onEnded { showChatInfoSheet = true })
            )
        }

        private func senderRole(_ member: GroupMember, _ groupInfo: GroupInfo) -> String? {
            member.memberRole > .member ? member.memberRole.text(isChannel: groupInfo.isChannel) : nil
        }

        /// One row's entry point: the silent-signaling row draws nothing at all locally.
        ///
        /// Text starting with `::popopx_sys::` is a payload the compute-credit ecosystem itself sent out (redemption request / receipt / write-off notice),
        /// the user neither needs to see it nor should be able to long-press it. `PopopxSilentSignalingRouter.handle` already deletes the row on both sides,
        /// and what this layer guards is two things: the instant before the deletion lands, and the row left behind when the deletion fails.
        /// The test and the parsing share `PopopxSysMarker.parse` -- it requires **whole-string equality**, so a sentence like "look at this
        /// ::popopx_sys:: screenshot" is not treated as signaling (PopopxBadgeCreditsModels.swift:830-851).
        ///
        /// Why it mounts at the row layer rather than the bubble layer: the bubble is only asked when `!terminal` and not a group/channel,
        /// so terminal layout and signaling rows in groups bypass it, and the live `ChatItemView` reads the signature out loud directly.
        ///
        /// The second test hides the signed `feed.json` the bonded Mac delivers. Unlike a signal it is **not** deleted: the row still
        /// carries the transfer, and deleting a file row while `/freceive` is in flight is how you turn a recoverable download into a
        /// dangling transfer. The bytes are removed once the feed verifies (`ingestPopopxNodeFeed` -> `cleanupFile`); the row stays in
        /// the database and out of the user's way.
        @ViewBuilder
        func chatItemWithMenu(_ ci: ChatItem, _ range: ClosedRange<Int>?, _ maxWidth: CGFloat, _ itemSeparation: ItemSeparation) -> some View {
            if duplicateFilter.hides(chat.chatInfo, ci) {
                Color.clear.frame(height: 0)
            } else if PopopxSysMarker.isSignalText(ci.content.msgContent?.text ?? "")
                || DiscoverSubscriptionManager.shared.nodeArtifactRow(chat.chatInfo, ci) {
                // One hidden-family payload is not thrown away: a signed schedule receipt is the
                // half that turns "you agreed" into "both sides confirmed", so the row filter hands
                // it to the journal before dropping the row. Incoming only — this device's own
                // receipt was recorded when it was sent. The journal is idempotent per frame.
                if !ci.chatDir.sent, let text = ci.content.msgContent?.text {
                    let _ = PopopxScheduleReceiptJournal.absorbPeer(text: text)
                }
                Color.clear.frame(height: 0)
            } else {
                chatItemBody(ci, range, maxWidth, itemSeparation)
            }
        }

        func chatItemBody(_ ci: ChatItem, _ range: ClosedRange<Int>?, _ maxWidth: CGFloat, _ itemSeparation: ItemSeparation) -> some View {
            let bubbleContent = PopopxBubbleMount.body(of: ci, chat: chat)
            let usesBubble = bubbleContent.map { !terminal || $0.isCommerce } ?? false
            let alignEnd = ci.chatDir.sent && (!terminal || usesBubble)
            let alignment: Alignment = alignEnd ? .trailing : .leading
            let markedDeleted = ci.meta.itemDeleted != nil && (!revealed || ci.isDeletedContent)
            let live = composeState.liveMessage != nil
            let canReply = ci.meta.itemDeleted == nil && !ci.isLiveDummy && !live && !ci.localNote && selectedChatItems == nil && chat.chatInfo.sendMsgEnabled
            // Inward is toward the middle of the screen: right for a received bubble in LTR,
            // left for a sent one, and both mirrored when the interface is RTL.
            let inwardSign: CGFloat = (ci.chatDir.sent ? -1 : 1) * (layoutDirection == .rightToLeft ? -1 : 1)
            return ZStack(alignment: alignment) {
                Image(systemName: "arrowshape.turn.up.left")
                    .font(PopopxType.body)
                    .foregroundColor(.secondary)
                    .scaleEffect(x: inwardSign < 0 ? -1 : 1)
                    .opacity(min(1, abs(swipeOffset) / 30))
                    .offset(x: swipeOffset - inwardSign * 40)
                VStack(alignment: alignment.horizontal, spacing: terminal ? 0 : 3) {
                    HStack {
                        if alignEnd {
                            goToItemButton(true)
                        }
                        if usesBubble, let bubbleContent {
                            // The bubble draws its own background with `UnevenRoundedRectangle` (PopopxMessageBubble.swift:163-174),
                            // so this branch **does not wrap** `ChatItemClipped` and **does not erase** the accessibility label (it carries its own merged full sentence).
                            PopopxMessageBubble(
                                PopopxBubbleMount.item(
                                    ci,
                                    content: bubbleContent,
                                    chat: chat,
                                    maxWidth: maxWidth,
                                    timestamp: itemSeparation.timestamp,
                                    tailVisible: tailOnOldest && (ci.meta.itemDeleted == nil || revealed),
                                    table: channelTable
                                )
                            )
                            .contextMenu { menu(ci, range, live: live) }
                        } else {
                            ChatItemView(
                                chat: chat,
                                im: im,
                                chatItem: ci,
                                scrollToItem: scrollToItem,
                                scrollToItemId: $scrollToItemId,
                                maxWidth: maxWidth,
                                allowMenu: $allowMenu,
                                endButton: terminal && !searchIsNotBlank && ci.meta.itemForwarded?.chatTypeApiIdMsgId != nil ? AnyView(goToItemButton(false)) : nil
                            )
                            .environment(\.revealed, revealed)
                            .environment(\.showTimestamp, itemSeparation.timestamp)
                            .if(!terminal) { $0.modifier(ChatItemClipped(ci, tailVisible: tailOnOldest && (ci.meta.itemDeleted == nil || revealed))) }
                            .contextMenu { menu(ci, range, live: live) }
                            .accessibilityLabel("")
                        }
                        if !alignEnd && (!terminal || searchIsNotBlank || markedDeleted) {
                            goToItemButton(false)
                        }
                    }
                    if ci.content.msgContent != nil && (ci.meta.itemDeleted == nil || revealed) && ci.reactions.count > 0 {
                        chatItemReactions(ci)
                            .padding(.leading, terminal ? chatItemTextPadding - 6 : 0)
                            .padding(.bottom, terminal ? 0 : 4)
                    }
                }
                .coordinateSpace(name: swipeExclusionSpace)
                .onPreferenceChange(SwipeExclusionFrames.self) { swipeExclusionFrames = $0 }
                .offset(x: swipeOffset)
                .contentShape(Rectangle())
                .simultaneousGesture(
                    DragGesture(minimumDistance: 10, coordinateSpace: .named(swipeExclusionSpace))
                        .onChanged { value in
                            guard canReply, !swipeExclusionFrames.contains(where: { $0.contains(value.startLocation) }) else { return }
                            let inward = value.translation.width * inwardSign
                            if inward > 0 {
                                swipeOffset = min(inward * 0.63, 56) * inwardSign
                            }
                        }
                        .onEnded { _ in
                            if swipeOffset * inwardSign > 42 {
                                withAnimation {
                                    if composeState.editing {
                                        composeState = ComposeState(contextItem: .quotedItem(chatItem: ci))
                                    } else {
                                        composeState = composeState.copy(contextItem: .quotedItem(chatItem: ci))
                                    }
                                }
                                UIImpactFeedbackGenerator(style: .medium).impactOccurred()
                            }
                            withAnimation(.spring(response: 0.25)) {
                                swipeOffset = 0
                            }
                        }
                )
            }
                .confirmationDialog("Delete message?", isPresented: $showDeleteMessage, titleVisibility: .visible) {
                    if publicGroupEditor(chat) {
                        Button("Delete from history", role: .destructive) {
                            deleteMessage(.cidmHistory, moderate: false)
                        }
                    } else {
                        Button("Delete for me", role: .destructive) {
                            deleteMessage(.cidmInternal, moderate: false)
                        }
                    }
                    if let di = deletingItem, di.meta.deletable && !di.localNote && !di.isReport {
                        Button(broadcastDeleteButtonText(chat), role: .destructive) {
                            deleteMessage(.cidmBroadcast, moderate: false)
                        }
                    }
                }
                .confirmationDialog(deleteMessagesTitle, isPresented: $showDeleteMessages, titleVisibility: .visible) {
                    if publicGroupEditor(chat) {
                        Button("Delete from history", role: .destructive) {
                            deleteMessages(chat, deletingItems, .cidmHistory, moderate: false)
                        }
                    } else {
                        Button("Delete for me", role: .destructive) {
                            deleteMessages(chat, deletingItems, moderate: false)
                        }
                    }
                }
                .confirmationDialog(archivingReports?.count == 1 ? "Archive report?" : "Archive \(archivingReports?.count ?? 0) reports?", isPresented: $showArchivingReports, titleVisibility: .visible) {
                    Button("For me", role: .destructive) {
                        if let reports = self.archivingReports {
                            archiveReports(chat, reports.sorted(), false)
                            self.archivingReports = []
                        }
                    }
                    if case let ChatInfo.group(groupInfo, _) = chat.chatInfo, groupInfo.membership.memberActive {
                        Button("For all moderators", role: .destructive) {
                            if let reports = self.archivingReports {
                                archiveReports(chat, reports.sorted(), true)
                                self.archivingReports = []
                            }
                        }
                    }
                }
                .frame(maxWidth: terminal ? .infinity : maxWidth, maxHeight: .infinity, alignment: alignment)
                .frame(minWidth: 0, maxWidth: .infinity, alignment: alignment)
                .sheet(isPresented: $showChatItemInfoSheet, onDismiss: {
                    chatItemInfo = nil
                    chatItemInfoItem = nil
                }) {
                    ChatItemInfoView(ci: chatItemInfoItem ?? ci, userMemberId: chat.chatInfo.groupInfo?.membership.memberId, chatItemInfo: $chatItemInfo)
                }
        }

        private func showMemberImage(_ member: GroupMember, _ prevItem: ChatItem?) -> Bool {
            switch (prevItem?.chatDir) {
            case .groupSnd: return true
            case let .groupRcv(prevMember): return prevMember.groupMemberId != member.groupMemberId
            case .channelRcv: return true
            default: return false
            }
        }

        private func chatItemReactions(_ ci: ChatItem) -> some View {
            HStack(spacing: 4) {
                ForEach(ci.reactions, id: \.reaction) { r in
                    let v = HStack(spacing: 4) {
                        switch r.reaction {
                        case let .emoji(emoji): Text(emoji.rawValue).font(.caption)
                        case .unknown: EmptyView()
                        }
                        if r.totalReacted > 1 {
                            Text("\(r.totalReacted)")
                                .font(.caption)
                                .fontWeight(r.userReacted ? .bold : .light)
                                .foregroundColor(r.userReacted ? theme.colors.primary : theme.colors.secondary)
                        }
                    }
                    .padding(.horizontal, 6)
                    .padding(.vertical, 4)
                    .if(chat.chatInfo.featureEnabled(.reactions) && (ci.allowAddReaction || r.userReacted)) { v in
                        v.simultaneousGesture(TapGesture().onEnded {
                            setReaction(ci, add: !r.userReacted, reaction: r.reaction)
                        })
                    }
                    switch chat.chatInfo {
                    case let .group(groupInfo, _):
                        v.contextMenu {
                            ReactionContextMenu(
                                groupInfo: groupInfo,
                                itemId: ci.id,
                                reactionCount: r,
                                selectedMember: $selectedMember,
                                profileRadius: profileRadius
                            )
                        }
                    case let .direct(contact):
                        v.contextMenu {
                            contactReactionMenu(contact, r)
                        }
                    default:
                        v
                    }
                }
            }
        }

        @ViewBuilder
        private func menu(_ ci: ChatItem, _ range: ClosedRange<Int>?, live: Bool) -> some View {
            if case let .group(gInfo, _) = chat.chatInfo, ci.isReport, ci.meta.itemDeleted == nil {
                if ci.chatDir != .groupSnd, gInfo.membership.memberRole >= .moderator {
                    archiveReportButton(ci)
                }
                deleteButton(ci, label: "Delete report")
            } else if let mc = ci.content.msgContent, !ci.isReport, ci.meta.itemDeleted == nil || revealed {
                if chat.chatInfo.featureEnabled(.reactions) && ci.allowAddReaction,
                   availableReactions.count > 0 {
                    reactionsGroup
                }
                if ci.meta.itemDeleted == nil && !ci.isLiveDummy && !live && !ci.localNote && chat.chatInfo.sendMsgEnabled {
                    replyButton
                }
                if !ci.content.text.isEmpty, PopopxLocalCalendarBridge.shared.isEnabled {
                    recognizeScheduleButton(ci)
                }
                let fileSource = getLoadedFileSource(ci.file)
                let fileExists = if let fs = fileSource, FileManager.default.fileExists(atPath: getAppFilePath(fs.filePath).path) { true } else { false }
                let copyAndShareAllowed = !ci.content.text.isEmpty || (ci.content.msgContent?.isImage == true && fileExists)
                if copyAndShareAllowed {
                    shareButton(ci)
                    copyButton(ci)
                }
                if let fileSource = fileSource, fileExists {
                    if case .image = ci.content.msgContent, let image = getLoadedImage(ci.file) {
                        if image.imageData != nil {
                            saveButton(file: fileSource)
                        } else {
                            saveButton(image: image)
                        }
                    } else {
                        saveButton(file: fileSource)
                    }
                } else if let file = ci.file, case .rcvInvitation = file.fileStatus, fileSizeValid(file) {
                    downloadButton(file: file)
                }
                if ci.meta.editable && !mc.isVoice && !live {
                    editButton(chatItem)
                }
                if ci.meta.itemDeleted == nil
                    && (ci.file == nil || (fileSource != nil && fileExists))
                    && !ci.isLiveDummy && !live {
                    forwardButton
                }
                if !ci.isLiveDummy {
                    viewInfoButton(ci)
                }
                if revealed {
                   hideButton()
                }
                if ci.meta.itemDeleted == nil && !ci.localNote,
                   let file = ci.file,
                   let cancelAction = file.cancelAction {
                    cancelFileButton(file.fileId, cancelAction)
                }
                if !live || !ci.meta.isLive {
                    deleteButton(ci)
                }
                if ci.chatDir != .groupSnd {
                    if let (groupInfo, _) = ci.memberToModerate(chat.chatInfo) {
                        moderateButton(ci, groupInfo)
                    } else if ci.meta.itemDeleted == nil && chat.groupFeatureEnabled(.reports),
                              case let .group(gInfo, _) = chat.chatInfo,
                              gInfo.membership.memberRole == .member
                                && !live
                                && composeState.voiceMessageRecordingState == .noRecording {
                        reportButton(ci)
                    }
                }
            } else if ci.meta.itemDeleted != nil {
                if revealed {
                    hideButton()
                } else if !ci.isDeletedContent {
                    revealButton(ci)
                } else if range != nil {
                    expandButton()
                }
                viewInfoButton(ci)
                deleteButton(ci)
            } else if ci.isDeletedContent {
                viewInfoButton(ci)
                deleteButton(ci)
            } else if ci.mergeCategory != nil && ((range?.count ?? 0) > 1 || revealed) {
                if revealed { shrinkButton() } else { expandButton() }
                deleteButton(ci)
            } else if ci.showLocalDelete {
                deleteButton(ci)
            } else {
                EmptyView()
            }
            if selectedChatItems == nil && ci.canBeDeletedForSelf {
                Divider()
                selectButton(ci)
            }
        }

        var replyButton: Button<some View> {
            Button {
                withAnimation {
                    if composeState.editing {
                        composeState = ComposeState(contextItem: .quotedItem(chatItem: chatItem))
                    } else {
                        composeState = composeState.copy(contextItem: .quotedItem(chatItem: chatItem))
                    }
                }
            } label: {
                Label(
                    NSLocalizedString("Reply", comment: "chat item action"),
                    systemImage: "arrowshape.turn.up.left"
                )
            }
        }

        /// The message text becomes a calendar draft on this phone: the on-device model (rules
        /// when no model answers) fills the fields, and the person confirms every one of them in
        /// the sheet before anything is written.
        func recognizeScheduleButton(_ ci: ChatItem) -> some View {
            Button {
                recognizeSchedule(ci)
            } label: {
                Label(
                    PopopxCalendarAssistantCopy.recognize,
                    systemImage: "calendar.badge.plus"
                )
            }
        }

        var forwardButton: Button<some View> {
            Button {
                forwardedChatItems = [chatItem]
            } label: {
                Label(
                    NSLocalizedString("Forward", comment: "chat item action"),
                    systemImage: "arrowshape.turn.up.forward"
                )
            }
        }

        private var reactionsGroup: some View {
            if #available(iOS 16.4, *) {
                return ControlGroup {
                    if availableReactions.count > 4 {
                        reactions(till: 3)
                        Menu {
                            reactions(from: 3)
                        } label: {
                            Image(systemName: "ellipsis")
                        }
                    } else { reactions() }
                }.controlGroupStyle(.compactMenu)
            } else {
                return Menu {
                    reactions()
                } label: {
                    Label(
                        NSLocalizedString("React…", comment: "chat item menu"),
                        systemImage: "face.smiling"
                    )
                }
            }
        }

        func reactions(from: Int? = nil, till: Int? = nil) -> some View {
            ForEach(availableReactions[(from ?? 0)..<(till ?? availableReactions.count)]) { reaction in
                Button(reaction.text) {
                    setReaction(chatItem, add: true, reaction: reaction)
                }
            }
        }

        /// Reactions, which has not been used yet
        private var availableReactions: Array<MsgReaction> {
            MsgReaction.values
                .filter { reaction in
                    !chatItem.reactions.contains {
                        $0.userReacted && $0.reaction == reaction
                    }
                }
        }

        private func setReaction(_ ci: ChatItem, add: Bool, reaction: MsgReaction) {
            Task {
                do {
                    let cInfo = chat.chatInfo
                    let chatItem = try await apiChatItemReaction(
                        type: cInfo.chatType,
                        id: cInfo.apiId,
                        scope: cInfo.groupChatScope(),
                        itemId: ci.id,
                        add: add,
                        reaction: reaction
                    )
                    await MainActor.run {
                        m.updateChatItem(chat.chatInfo, chatItem)
                    }
                } catch let error {
                    logger.error("apiChatItemReaction error: \(responseError(error))")
                }
            }
        }

        private func shareButton(_ ci: ChatItem) -> Button<some View> {
            Button {
                var shareItems: [Any] = [ci.content.text]
                if case .image = ci.content.msgContent, let image = getLoadedImage(ci.file) {
                    shareItems.append(image)
                }
                showShareSheet(items: shareItems)
            } label: {
                Label(
                    NSLocalizedString("Share", comment: "chat item action"),
                    systemImage: "square.and.arrow.up"
                )
            }
        }

        private func copyButton(_ ci: ChatItem) -> Button<some View> {
            Button {
                if case let .image(text, _) = ci.content.msgContent,
                   text == "",
                   let image = getLoadedImage(ci.file) {
                    UIPasteboard.general.image = image
                } else {
                    UIPasteboard.general.string = ci.content.text
                }
            } label: {
                Label("Copy", systemImage: "doc.on.doc")
            }
        }

        func saveButton(image: UIImage) -> Button<some View> {
            Button {
                UIImageWriteToSavedPhotosAlbum(image, nil, nil, nil)
            } label: {
                Label(
                    NSLocalizedString("Save", comment: "chat item action"),
                    systemImage: "square.and.arrow.down"
                )
            }
        }

        func saveButton(file: CryptoFile) -> Button<some View> {
            Button {
                saveCryptoFile(file)
            } label: {
                Label(
                    NSLocalizedString("Save", comment: "chat item action"),
                    systemImage: "square.and.arrow.down"
                )
            }
        }

        func downloadButton(file: CIFile) -> Button<some View> {
            Button {
                Task {
                    logger.debug("ChatView downloadFileAction, in Task")
                    if let user = m.currentUser {
                        await receiveFile(user: user, fileId: file.fileId)
                    }
                }
            } label: {
                Label(
                    NSLocalizedString("Download", comment: "chat item action"),
                    systemImage: "arrow.down.doc"
                )
            }
        }

        private func editButton(_ ci: ChatItem) -> Button<some View> {
            Button {
                withAnimation {
                    composeState = ComposeState(editingItem: ci)
                }
            } label: {
                Label(
                    NSLocalizedString("Edit", comment: "chat item action"),
                    systemImage: "square.and.pencil"
                )
            }
        }

        private func selectButton(_ ci: ChatItem) -> Button<some View> {
            Button {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
                    withAnimation {
                        selectUnselectChatItem(select: true, ci)
                    }
                }
            } label: {
                Label(
                    NSLocalizedString("Select", comment: "chat item action"),
                    systemImage: "checkmark.circle"
                )
            }
        }

        private func viewInfoButton(_ ci: ChatItem) -> Button<some View> {
            Button {
                Task {
                    do {
                        let cInfo = chat.chatInfo
                        let (aci, ciInfo) = try await apiGetChatItemInfo(type: cInfo.chatType, id: cInfo.apiId, scope: cInfo.groupChatScope(), itemId: ci.id)
                        await MainActor.run {
                            chatItemInfoItem = aci.chatItem
                            chatItemInfo = ciInfo
                        }
                        if case let .group(gInfo, _) = chat.chatInfo {
                            await m.loadGroupMembers(gInfo)
                        }
                    } catch let error {
                        logger.error("apiGetChatItemInfo error: \(responseError(error))")
                    }
                    await MainActor.run { showChatItemInfoSheet = true }
                }
            } label: {
                Label(
                    NSLocalizedString("Info", comment: "chat item action"),
                    systemImage: "info.circle"
                )
            }
        }

        private func cancelFileButton(_ fileId: Int64, _ cancelAction: CancelAction) -> Button<some View> {
            Button {
                AlertManager.shared.showAlert(Alert(
                    title: Text(cancelAction.alert.title),
                    message: Text(cancelAction.alert.message),
                    primaryButton: .destructive(Text(cancelAction.alert.confirm)) {
                        Task {
                            if let user = m.currentUser {
                                await cancelFile(user: user, fileId: fileId)
                            }
                        }
                    },
                    secondaryButton: .cancel()
                ))
            } label: {
                Label(
                    cancelAction.uiAction,
                    systemImage: "xmark"
                )
            }
        }

        private func hideButton() -> Button<some View> {
            Button {
                withConditionalAnimation {
                    reveal(false)
                }
            } label: {
                Label(
                    NSLocalizedString("Hide", comment: "chat item action"),
                    systemImage: "eye.slash"
                )
            }
        }

        private func deleteButton(_ ci: ChatItem, label: LocalizedStringKey = "Delete") -> Button<some View> {
            Button(role: .destructive) {
                if !revealed,
                   let currIndex = m.getChatItemIndex(im, ci),
                   let ciCategory = ci.mergeCategory {
                    let (prevHidden, _) = m.getPrevShownChatItem(currIndex, ciCategory)
                    if let range = itemsRange(currIndex, prevHidden) {
                        var itemIds: [Int64] = []
                        for i in range {
                            itemIds.append(im.reversedChatItems[i].id)
                        }
                        showDeleteMessages = true
                        deletingItems = itemIds
                    } else {
                        showDeleteMessage = true
                        deletingItem = ci
                    }
                } else {
                    showDeleteMessage = true
                    deletingItem = ci
                }
            } label: {
                Label(label, systemImage: "trash")
            }
        }

        private func itemsRange(_ currIndex: Int?, _ prevHidden: Int?) -> ClosedRange<Int>? {
            if let currIndex = currIndex,
               let prevHidden = prevHidden,
               prevHidden > currIndex {
                currIndex...prevHidden
            } else {
                nil
            }
        }

        private func moderateButton(_ ci: ChatItem, _ groupInfo: GroupInfo) -> Button<some View> {
            Button(role: .destructive) {
                AlertManager.shared.showAlert(Alert(
                    title: Text("Delete member message?"),
                    message: Text(
                        groupInfo.fullGroupPreferences.fullDelete.on
                        ? "The message will be deleted for all members."
                        : "The message will be marked as moderated for all members."
                    ),
                    primaryButton: .destructive(Text("Delete")) {
                        deletingItem = ci
                        deleteMessage(.cidmBroadcast, moderate: true)
                    },
                    secondaryButton: .cancel()
                ))
            } label: {
                Label(
                    NSLocalizedString("Moderate", comment: "chat item action"),
                    systemImage: "flag"
                )
            }
        }

        private func archiveReportButton(_ cItem: ChatItem) -> Button<some View> {
            Button {
                archivingReports = [cItem.id]
                showArchivingReports = true
            } label: {
                Label("Archive report", systemImage: "archivebox")
            }
        }

        private func revealButton(_ ci: ChatItem) -> Button<some View> {
            Button {
                withConditionalAnimation {
                    reveal(true)
                }
            } label: {
                Label(
                    NSLocalizedString("Reveal", comment: "chat item action"),
                    systemImage: "eye"
                )
            }
        }

        private func expandButton() -> Button<some View> {
            Button {
                withConditionalAnimation {
                    reveal(true)
                }
            } label: {
                Label(
                    NSLocalizedString("Expand", comment: "chat item action"),
                    systemImage: "arrow.up.and.line.horizontal.and.arrow.down"
                )
            }
        }

        private func shrinkButton() -> Button<some View> {
            Button {
                withConditionalAnimation {
                    reveal(false)
                }
            } label: {
                Label (
                    NSLocalizedString("Hide", comment: "chat item action"),
                    systemImage: "arrow.down.and.line.horizontal.and.arrow.up"
                )
            }
        }

        private func reportButton(_ ci: ChatItem) -> Button<some View> {
            Button(role: .destructive) {
                var buttons: [ActionSheet.Button] = ReportReason.supportedReasons.map { reason in
                    .default(Text(reason.text)) {
                        withAnimation {
                            if composeState.editing {
                                composeState = ComposeState(preview: .noPreview, contextItem: .reportedItem(chatItem: chatItem, reason: reason))
                            } else {
                                composeState = composeState.copy(preview: .noPreview, contextItem: .reportedItem(chatItem: chatItem, reason: reason))
                            }
                        }
                    }
                }

                buttons.append(.cancel())

                actionSheet = SomeActionSheet(
                    actionSheet: ActionSheet(
                        title: Text("Report reason?"),
                        buttons: buttons
                    ),
                    id: "reportChatMessage"
                )
            } label: {
                Label (
                    NSLocalizedString("Report", comment: "chat item action"),
                    systemImage: "flag"
                )
            }
        }

        var deleteMessagesTitle: LocalizedStringKey {
            let n = deletingItems.count
            return n == 1 ? "Delete message?" : "Delete \(n) messages?"
        }

        private func selectUnselectChatItem(select: Bool, _ ci: ChatItem) {
            selectedChatItems = selectedChatItems ?? []
            var itemIds: [Int64] = []
            if !revealed,
               let currIndex = m.getChatItemIndex(im, ci),
               let ciCategory = ci.mergeCategory {
                let (prevHidden, _) = m.getPrevShownChatItem(currIndex, ciCategory)
                if let range = itemsRange(currIndex, prevHidden) {
                    for i in range {
                        itemIds.append(im.reversedChatItems[i].id)
                    }
                } else {
                    itemIds.append(ci.id)
                }
            } else {
                itemIds.append(ci.id)
            }
            if select {
                if let sel = selectedChatItems {
                    selectedChatItems = sel.union(itemIds)
                }
            } else {
                itemIds.forEach { selectedChatItems?.remove($0) }
            }
        }

        private func deleteMessage(_ mode: CIDeleteMode, moderate: Bool) {
            logger.debug("ChatView deleteMessage")
            Task {
                logger.debug("ChatView deleteMessage: in Task")
                do {
                    if let di = deletingItem {
                        let r = if case .cidmBroadcast = mode,
                           moderate,
                           let (groupInfo, _) = di.memberToModerate(chat.chatInfo) {
                            try await apiDeleteMemberChatItems(
                                groupId: groupInfo.apiId,
                                itemIds: [di.id]
                            )
                        } else {
                            try await apiDeleteChatItems(
                                type: chat.chatInfo.chatType,
                                id: chat.chatInfo.apiId,
                                scope: chat.chatInfo.groupChatScope(),
                                itemIds: [di.id],
                                mode: mode
                            )
                        }
                        if let itemDeletion = r.first {
                            await MainActor.run {
                                deletingItem = nil
                                if let toItem = itemDeletion.toChatItem {
                                    _ = m.upsertChatItem(chat.chatInfo, toItem.chatItem)
                                } else {
                                    m.removeChatItem(chat.chatInfo, itemDeletion.deletedChatItem.chatItem)
                                }
                                let deletedItem = itemDeletion.deletedChatItem.chatItem
                                if deletedItem.isActiveReport {
                                    m.decreaseGroupReportsCounter(chat.chatInfo.id)
                                }
                                m.updateChatInfo(itemDeletion.deletedChatItem.chatInfo)
                            }
                        }
                    }
                } catch {
                    logger.error("ChatView.deleteMessage error: \(error)")
                    await MainActor.run {
                        showAlert(NSLocalizedString("Error deleting message", comment: "alert title"), message: responseError(error))
                    }
                }
            }
        }

        @ViewBuilder private func contactReactionMenu(_ contact: Contact, _ r: CIReactionCount) -> some View {
            if !r.userReacted || r.totalReacted > 1 {
                Button { showChatInfoSheet = true } label: {
                    profileMenuItem(Text(contact.displayName), contact.image, radius: profileRadius)
                }
            }
            if r.userReacted {
                Button {} label: {
                    profileMenuItem(Text("you"), m.currentUser?.profile.image, radius: profileRadius)
                }
                .disabled(true)
            }
        }

        func goToItemInnerButton(_ alignStart: Bool, _ image: String, touchInProgress: Bool, _ onClick: @escaping () -> Void) -> some View {
            Image(systemName: image)
                .resizable()
                .frame(width: 13, height: 13)
                .padding([alignStart ? .trailing : .leading], 10)
                .tint(theme.colors.secondary.opacity(touchInProgress ? 1.0 : 0.4))
                .simultaneousGesture(TapGesture().onEnded(onClick))
        }

        @ViewBuilder
        func goToItemButton(_ alignStart: Bool) -> some View {
            let chatTypeApiIdMsgId = chatItem.meta.itemForwarded?.chatTypeApiIdMsgId
            if searchIsNotBlank {
                goToItemInnerButton(alignStart, "magnifyingglass", touchInProgress: touchInProgress) {
                    closeKeyboardAndRun {
                        im.loadOpenChatNoWait(chat.id, chatItem.id)
                    }
                }
            } else if let chatTypeApiIdMsgId {
                goToItemInnerButton(alignStart, "arrow.right", touchInProgress: touchInProgress) {
                    closeKeyboardAndRun {
                        let (chatType, apiId, msgId) = chatTypeApiIdMsgId
                        im.loadOpenChatNoWait("\(chatType.rawValue)\(apiId)", msgId)
                    }
                }
            }
        }

        private struct SelectedChatItem: View {
            @EnvironmentObject var theme: AppTheme
            var ciId: Int64
            @Binding var selectedChatItems: Set<Int64>?
            @State var checked: Bool = false
            var body: some View {
                Image(systemName: checked ? "checkmark.circle.fill" : "circle")
                    .resizable()
                    .foregroundColor(checked ? theme.colors.primary : Color(uiColor: .tertiaryLabel))
                    .frame(width: 24, height: 24)
                    .onAppear {
                        checked = selectedChatItems?.contains(ciId) == true
                    }
                    .onChange(of: selectedChatItems) { _, selected in
                        checked = selected?.contains(ciId) == true
                    }
            }
        }
    }
}

// Spec: spec/client/chat-view.md#FloatingButtonModel
class FloatingButtonModel: ObservableObject {
    @ObservedObject var im: ItemsModel

    public init(im: ItemsModel) {
        self.im = im
    }

    @Published var unreadAbove: Int = 0
    @Published var unreadBelow: Int = 0
    @Published var isNearBottom: Bool = true
    @Published var date: Date? = nil
    @Published var isDateVisible: Bool = false
    var hideDateWorkItem: DispatchWorkItem? = nil

    func updateOnListChange(_ listState: EndlessScrollView<MergedItem>.ListState) {
        let lastVisibleItem = oldestPartiallyVisibleListItemInListStateOrNull(listState)
        let unreadBelow = if let lastVisibleItem {
            max(0, im.chatState.unreadTotal - lastVisibleItem.unreadBefore)
        } else {
            0
        }
        let unreadAbove = im.chatState.unreadTotal - unreadBelow
        let date: Date? =
        if let lastVisible = listState.visibleItems.last {
            Calendar.current.startOfDay(for: lastVisible.item.oldest().item.meta.itemTs)
            } else {
                nil
            }

        // set the counters and date indicator
        DispatchQueue.main.async { [weak self] in
            guard let it = self else { return }
            it.setDate(visibility: true)
            it.unreadAbove = unreadAbove
            it.unreadBelow = unreadBelow
            it.date = date
        }

        // set floating button indication mode
        let nearBottom = listState.firstVisibleItemIndex < 1
        if nearBottom != self.isNearBottom {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { [weak self] in
                self?.isNearBottom = nearBottom
            }
        }

        // hide Date indicator after 1 second of no scrolling
        hideDateWorkItem?.cancel()
        let workItem = DispatchWorkItem { [weak self] in
            guard let it = self else { return }
            it.setDate(visibility: false)
            it.hideDateWorkItem = nil
        }
        DispatchQueue.main.async { [weak self] in
            self?.hideDateWorkItem = workItem
            DispatchQueue.main.asyncAfter(deadline: .now() + 1, execute: workItem)
        }
    }

    func resetDate() {
        date = nil
        isDateVisible = false
    }

    private func setDate(visibility isVisible: Bool) {
        if isVisible {
            if !isNearBottom,
               !isDateVisible,
               let date, !Calendar.current.isDateInToday(date) {
                withAnimation { self.isDateVisible = true }
            }
        } else if isDateVisible {
            withAnimation { self.isDateVisible = false }
        }
    }

}

private func publicGroupEditor(_ chat: Chat) -> Bool {
    if case let .group(groupInfo, _) = chat.chatInfo {
        groupInfo.useRelays && groupInfo.membership.memberRole >= .moderator
    } else {
        false
    }
}

private func broadcastDeleteButtonText(_ chat: Chat) -> LocalizedStringKey {
    chat.chatInfo.featureEnabled(.fullDelete) ? "Delete for everyone" : "Mark deleted for everyone"
}

// Spec: spec/client/chat-view.md#deleteMessages
private func deleteMessages(_ chat: Chat, _ deletingItems: [Int64], _ mode: CIDeleteMode = .cidmInternal, moderate: Bool, _ onSuccess: @escaping () async -> Void = {}) {
    let itemIds = deletingItems
    if itemIds.count > 0 {
        let chatInfo = chat.chatInfo
        Task {
            do {
                let deletedItems = if case .cidmBroadcast = mode,
                    moderate,
                    case .group = chat.chatInfo {
                    try await apiDeleteMemberChatItems(
                        groupId: chatInfo.apiId,
                        itemIds: itemIds
                    )
                } else {
                    try await apiDeleteChatItems(
                        type: chatInfo.chatType,
                        id: chatInfo.apiId,
                        scope: chatInfo.groupChatScope(),
                        itemIds: itemIds,
                        mode: mode
                    )
                }

                await MainActor.run {
                    for di in deletedItems {
                        if let toItem = di.toChatItem {
                            _ = ChatModel.shared.upsertChatItem(chatInfo, toItem.chatItem)
                        } else {
                            ChatModel.shared.removeChatItem(chatInfo, di.deletedChatItem.chatItem)
                        }
                        let deletedItem = di.deletedChatItem.chatItem
                        if deletedItem.isActiveReport {
                            ChatModel.shared.decreaseGroupReportsCounter(chatInfo.id)
                        }
                    }
                    if let updatedChatInfo = deletedItems.last?.deletedChatItem.chatInfo {
                        ChatModel.shared.updateChatInfo(updatedChatInfo)
                    }
                }
                await onSuccess()
            } catch {
                logger.error("ChatView.deleteMessages error: \(error.localizedDescription)")
                await MainActor.run {
                    showAlert(NSLocalizedString("Error deleting message", comment: "alert title"), message: responseError(error))
                }
            }
        }
    }
}

func archiveReports(_ chat: Chat, _ itemIds: [Int64], _ forAll: Bool, _ onSuccess: @escaping () async -> Void = {}) {
    if itemIds.count > 0 {
        let chatInfo = chat.chatInfo
        Task {
            do {
                let deleted = try await apiDeleteReceivedReports(
                    groupId: chatInfo.apiId,
                    itemIds: itemIds,
                    mode: forAll ? CIDeleteMode.cidmBroadcast : CIDeleteMode.cidmInternalMark
                )

                await MainActor.run {
                    for di in deleted {
                        if let toItem = di.toChatItem {
                            _ = ChatModel.shared.upsertChatItem(chatInfo, toItem.chatItem)
                        } else {
                            ChatModel.shared.removeChatItem(chatInfo, di.deletedChatItem.chatItem)
                        }
                        let deletedItem = di.deletedChatItem.chatItem
                        if deletedItem.isActiveReport {
                            ChatModel.shared.decreaseGroupReportsCounter(chatInfo.id)
                        }
                    }
                    if let updatedChatInfo = deleted.last?.deletedChatItem.chatInfo {
                        ChatModel.shared.updateChatInfo(updatedChatInfo)
                    }
                }
                await onSuccess()
            } catch {
                logger.error("ChatView.archiveReports error: \(error.localizedDescription)")
            }
        }
    }
}

private func buildTheme() -> AppTheme {
    if let cId = ChatModel.shared.chatId, let chat = ChatModel.shared.getChat(cId) {
        let perChatTheme = if case let .direct(contact) = chat.chatInfo {
            contact.uiThemes?.preferredMode(!AppTheme.shared.colors.isLight)
        } else if case let .group(groupInfo, _) = chat.chatInfo {
            groupInfo.uiThemes?.preferredMode(!AppTheme.shared.colors.isLight)
        } else {
            nil as ThemeModeOverride?
        }
        let overrides = if perChatTheme != nil {
            ThemeManager.currentColors(nil, perChatTheme, ChatModel.shared.currentUser?.uiThemes, themeOverridesDefault.get())
        } else {
            nil as ThemeManager.ActiveTheme?
        }
        let theme = overrides ?? CurrentColors
        return AppTheme(name: theme.name, base: theme.base, colors: theme.colors, appColors: theme.appColors, wallpaper: theme.wallpaper)
    } else {
        return AppTheme.shared
    }
}

// Spec: spec/client/chat-view.md#ReactionContextMenu
struct ReactionContextMenu: View {
    @EnvironmentObject var m: ChatModel
    let groupInfo: GroupInfo
    var itemId: Int64
    var reactionCount: CIReactionCount
    @Binding var selectedMember: GMember?
    var profileRadius: CGFloat
    @State private var memberReactions: [MemberReaction] = []

    var body: some View {
        groupMemberReactionList()
            .task {
                await loadChatItemReaction()
            }
    }

    @ViewBuilder private func groupMemberReactionList() -> some View {
        if memberReactions.isEmpty {
            ForEach(Array(repeating: 0, count: reactionCount.totalReacted), id: \.self) { _ in
                textSpace
            }
        } else {
            ForEach(memberReactions, id: \.groupMember.groupMemberId) { mr in
                let mem = mr.groupMember
                let userMember = mem.groupMemberId == groupInfo.membership.groupMemberId
                Button {
                    if let member = m.getGroupMember(mem.groupMemberId) {
                        selectedMember = member
                    } else {
                        let member = GMember.init(mem)
                        m.groupMembers.append(member)
                        m.groupMembersIndexes[member.groupMemberId] = m.groupMembers.count - 1
                        selectedMember = member
                    }
                } label: {
                    profileMenuItem(Text(mem.displayName), mem.image, radius: profileRadius)
                }
                .disabled(userMember)
            }
        }
    }

    private func loadChatItemReaction() async {
        do {
            let memberReactions = try await apiGetReactionMembers(
                groupId: groupInfo.groupId,
                itemId: itemId,
                reaction: reactionCount.reaction
            )
            await MainActor.run {
                self.memberReactions = memberReactions
            }
        } catch let error {
            logger.error("apiGetReactionMembers error: \(responseError(error))")
        }
    }
}

func profileMenuItem(_ nameText: Text, _ image: String?, radius: CGFloat) -> some View {
    HStack {
        nameText
        if let image, let img = imageFromBase64(image) {
            Image(uiImage: maskToCustomShape(img, size: 30, radius: radius))
        } else {
            Image(systemName: "person.crop.circle")
        }
    }
}

func maskToCustomShape(_ image: UIImage, size: CGFloat, radius: CGFloat) -> UIImage {
    let path = Path { path in
        if radius >= 50 {
            path.addEllipse(in: CGRect(x: 0, y: 0, width: size, height: size))
        } else if radius <= 0 {
            path.addRect(CGRect(x: 0, y: 0, width: size, height: size))
        } else {
            let cornerRadius = size * CGFloat(radius) / 100
            path.addRoundedRect(
                in: CGRect(x: 0, y: 0, width: size, height: size),
                cornerSize: CGSize(width: cornerRadius, height: cornerRadius),
                style: .continuous
            )
        }
    }

    return UIGraphicsImageRenderer(size: CGSize(width: size, height: size)).image { context in
        context.cgContext.addPath(path.cgPath)
        context.cgContext.clip()
        let scale = size / max(image.size.width, image.size.height)
        let imageSize = CGSize(width: image.size.width * scale, height: image.size.height * scale)
        let imageOrigin = CGPoint(
            x: (size - imageSize.width) / 2,
            y: (size - imageSize.height) / 2
        )
        image.draw(in: CGRect(origin: imageOrigin, size: imageSize))
    }
}

struct ToggleNtfsButton: View {
    @ObservedObject var chat: Chat

    var body: some View {
        if let nextMode = chat.chatInfo.nextNtfMode {
            Button {
                toggleNotifications(chat, enableNtfs: nextMode)
            } label: {
                Label(nextMode.text(mentions: chat.chatInfo.hasMentions), systemImage: nextMode.icon)
            }
        }
    }
}

func toggleNotifications(_ chat: Chat, enableNtfs: MsgFilter) {
    var chatSettings = chat.chatInfo.chatSettings ?? ChatSettings.defaults
    chatSettings.enableNtfs = enableNtfs
    updateChatSettings(chat, chatSettings: chatSettings)
}

func toggleChatFavorite(_ chat: Chat, favorite: Bool) {
    var chatSettings = chat.chatInfo.chatSettings ?? ChatSettings.defaults
    chatSettings.favorite = favorite
    updateChatSettings(chat, chatSettings: chatSettings)
}

func updateChatSettings(_ chat: Chat, chatSettings: ChatSettings) {
    Task {
        do {
            try await apiSetChatSettings(type: chat.chatInfo.chatType, id: chat.chatInfo.apiId, chatSettings: chatSettings)
            await MainActor.run {
                let wasFavorite = chat.chatInfo.chatSettings?.favorite ?? false
                ChatTagsModel.shared.updateChatFavorite(favorite: chatSettings.favorite, wasFavorite: wasFavorite)
                let wasUnread = chat.unreadTag
                switch chat.chatInfo {
                case var .direct(contact):
                    contact.chatSettings = chatSettings
                    ChatModel.shared.updateContact(contact)
                case var .group(groupInfo, _):
                    groupInfo.chatSettings = chatSettings
                    ChatModel.shared.updateGroup(groupInfo)
                default: ()
                }
                ChatTagsModel.shared.updateChatTagRead(chat, wasUnread: wasUnread)
            }
        } catch let error {
            logger.error("apiSetChatSettings error \(responseError(error))")
        }
    }
}

// Spec: spec/client/chat-view.md#ContentFilter
enum ContentFilter: CaseIterable {
    case images
    case videos
    case voice
    case files
    case links

    static let alwaysShow: Set<MsgContentTag> = [.image, .link]

    var contentTag: MsgContentTag {
        switch self {
        case .images: .image
        case .videos: .video
        case .voice: .voice
        case .files: .file
        case .links: .link
        }
    }

    var label: LocalizedStringKey {
        switch self {
        case .images: "Images"
        case .videos: "Videos"
        case .voice: "Voice messages"
        case .files: "Files"
        case .links: "Links"
        }
    }

    var searchPlaceholder: LocalizedStringKey {
        switch self {
        case .images: "Search images"
        case .videos: "Search videos"
        case .voice: "Search voice messages"
        case .files: "Search files"
        case .links: "Search links"
        }
    }
    
    var icon: String {
        switch self {
        case .images: "photo"
        case .videos: "video"
        case .voice: "mic"
        case .files: "doc"
        case .links: "link"
        }
    }

    var iconFilled: String {
        switch self {
        case .images: "photo.fill"
        case .videos: "video.fill"
        case .voice: "mic.fill"
        case .files: "doc.fill"
        case .links: "link.circle.fill"
        }
    }
}

struct ChatView_Previews: PreviewProvider {
    static var previews: some View {
        let chatModel = ChatModel()
        chatModel.chatId = "@1"
        let im = ItemsModel.shared
        im.reversedChatItems = [
            ChatItem.getSample(1, .directSnd, previewDate, "hello"),
            ChatItem.getSample(2, .directRcv, previewDate, "hi"),
            ChatItem.getSample(3, .directRcv, previewDate, "hi there"),
            ChatItem.getDeletedContentSample(4, previewDate),
            ChatItem.getSample(5, .directRcv, previewDate, "hello again"),
            ChatItem.getSample(6, .directSnd, previewDate, "hi there!!!"),
            ChatItem.getSample(7, .directSnd, previewDate, "how are you?"),
            ChatItem.getSample(8, .directSnd, previewDate, "👍👍👍👍"),
            ChatItem.getSample(9, .directSnd, previewDate, "Lorem ipsum dolor sit amet, consectetur adipiscing elit, sed do eiusmod tempor incididunt ut labore et dolore magna aliqua. Ut enim ad minim veniam, quis nostrud exercitation ullamco laboris nisi ut aliquip ex ea commodo consequat. Duis aute irure dolor in reprehenderit in voluptate velit esse cillum dolore eu fugiat nulla pariatur. Excepteur sint occaecat cupidatat non proident, sunt in culpa qui officia deserunt mollit anim id est laborum.")
        ]
        @State var showChatInfo = false
        return ChatView(
            chat: Chat(chatInfo: ChatInfo.sampleData.direct, chatItems: []),
            im: im,
            mergedItems: BoxedValue(MergedItems.create(im, [])),
            floatingButtonModel: FloatingButtonModel(im: im),
            scrollToItemId: Binding.constant(nil)
        )
        .environmentObject(chatModel)
    }
}
