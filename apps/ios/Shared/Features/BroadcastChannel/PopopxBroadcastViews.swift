//
//  PopopxBroadcastViews.swift
//  POPOPX (iOS)
//
//  The three surfaces of a broadcast channel: its card on the group's info page, the invite
//  sheet the admin hands out, and the decrypted feed itself.
//
//  The card is mounted from `PopopxGroupChatInfoView` when the group is a channel
//  (`groupInfo.isChannel`). Everything it shows is read through `PopopxBroadcastStore`; no
//  view touches a key, a wire string or a feed entry directly.
//

import SwiftUI
import UIKit
import POPOPXChat

// MARK: - Section

/// The channel card on the group info page.
struct PopopxBroadcastSection: View {
    let chatId: Int64
    let chatName: String

    @State private var store = PopopxBroadcastStore.shared
    @State private var toast = PopopxToastModel()
    @State private var showsInvite = false
    @State private var showsFeed = false
    @State private var confirmsDelete = false

    private var channel: PopopxBroadcastChannel? { store.channel(forChatId: chatId) }
    private var groupInfo: GroupInfo? { ChatModel.shared.getGroupChat(chatId)?.chatInfo.groupInfo }
    /// Enabling and inviting are admin acts. `canAddMembers` is the model's own definition of
    /// "admin and active" (`GroupInfo.canAddMembers`, ChatTypes.swift:3083), which is also the
    /// role a channel admin holds.
    private var isGroupAdmin: Bool { groupInfo?.canAddMembers ?? false }

    var body: some View {
        PopopxSectionCard(Copy.sectionTitle, footnote: Copy.sectionFootnote) {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceM) {
                if let channel {
                    activeContent(channel)
                } else {
                    inactiveContent
                }
            }
        }
        .popopxToast(toast)
        .task { store.loadIfNeeded() }
        .sheet(isPresented: $showsInvite) {
            PopopxBroadcastInviteSheet(channelId: channel?.id ?? "")
        }
        .sheet(isPresented: $showsFeed) {
            PopopxBroadcastFeedSheet(channelId: channel?.id ?? "")
        }
        .alert(Copy.deleteTitle, isPresented: $confirmsDelete) {
            Button(Copy.deleteAction, role: .destructive) {
                if let channel { store.deleteChannel(channelId: channel.id) }
            }
            Button(Copy.cancel, role: .cancel) {}
        } message: {
            Text(Copy.deleteMessage)
        }
    }

    // MARK: Inactive

    private var inactiveContent: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            if isGroupAdmin {
                PopopxButton(Copy.enable, systemImage: "lock.shield.fill") {
                    await enable()
                }
            } else {
                Text(Copy.adminOnly)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    // MARK: Active

    private func activeContent(_ channel: PopopxBroadcastChannel) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceM) {
            statusBanner(channel)
            counters(channel)
            if channel.role == .admin {
                PopopxToggleRow(
                    Copy.allowReplies,
                    note: Copy.allowRepliesNote,
                    systemImage: "bubble.left.and.bubble.right.fill",
                    isOn: Binding(
                        get: { store.allowsReplies(channelId: channel.id) },
                        set: { allows in Task { @MainActor in await setReplies(allows, channelId: channel.id) } }
                    )
                )
            } else if !store.allowsReplies(channelId: channel.id) {
                Text(Copy.repliesOff)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            actionRow(channel)
        }
    }

    private func statusBanner(_ channel: PopopxBroadcastChannel) -> some View {
        HStack(alignment: .top, spacing: PopopxMetrics.spaceS) {
            Image(systemName: "lock.shield.fill")
                .font(PopopxType.emphasis)
                .foregroundStyle(PopopxPalette.brand)
            VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                HStack(spacing: PopopxMetrics.spaceXS) {
                    Text(channel.name)
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                        .lineLimit(2)
                    Text(channel.role == .admin ? Copy.adminRole : Copy.subscriberRole)
                        .font(PopopxType.microTag)
                        .foregroundStyle(PopopxPalette.onBrand)
                        .padding(.horizontal, PopopxMetrics.spaceXS)
                        .padding(.vertical, PopopxMetrics.space2XS)
                        .background(PopopxPalette.brand, in: Capsule())
                }
                Text(String(format: Copy.adminKey, PopopxBroadcastChannel.fingerprint(of: channel.adminPublicKeyBase64URL)))
                    .font(PopopxType.metric)
                    .foregroundStyle(PopopxPalette.labelSecondary)
            }
            Spacer(minLength: 0)
        }
        .padding(PopopxMetrics.spaceS)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background {
            Color.clear.popopxGlass(
                .frost,
                in: RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous),
                wash: PopopxPalette.brand
            )
        }
    }

    private func counters(_ channel: PopopxBroadcastChannel) -> some View {
        HStack(spacing: PopopxMetrics.spaceM) {
            Text(String(format: Copy.postCount, store.postCount(channelId: channel.id)))
            Text(String(format: Copy.participantCount, store.participantCount(channelId: channel.id)))
            Spacer(minLength: 0)
        }
        .font(PopopxType.metric)
        .foregroundStyle(PopopxPalette.labelSecondary)
    }

    private func actionRow(_ channel: PopopxBroadcastChannel) -> some View {
        VStack(spacing: PopopxMetrics.spaceS) {
            HStack(spacing: PopopxMetrics.spaceS) {
                if channel.role == .admin {
                    PopopxButton(Copy.createInvite, systemImage: "qrcode", role: .secondary) {
                        showsInvite = true
                    }
                }
                PopopxButton(Copy.openFeed, systemImage: "text.bubble.fill", role: .primary) {
                    showsFeed = true
                }
            }
            if channel.role == .admin {
                PopopxButton(Copy.deleteAction, systemImage: "trash", role: .destructive) {
                    confirmsDelete = true
                }
            }
        }
    }

    // MARK: Actions

    private func enable() async {
        guard isGroupAdmin else {
            toast.show(Copy.adminOnly, kind: .danger)
            return
        }
        let senderName = ChatModel.shared.currentUser?.displayName ?? ""
        let created = store.enableEncryption(chatId: chatId, channelName: chatName, senderName: senderName)
        if created == nil {
            toast.show(Copy.enableFailed, kind: .danger)
        }
    }

    private func setReplies(_ allows: Bool, channelId: String) async {
        let delivered = await store.setAllowsReplies(channelId: channelId, allows: allows)
        if !delivered {
            toast.show(Copy.repliesNotDelivered, kind: .danger)
        }
    }
}

// MARK: - Invite sheet

/// The admin's handover: paste the group's short link, mint a single-use invite, show its QR.
struct PopopxBroadcastInviteSheet: View {
    let channelId: String

    @Environment(\.dismiss) private var dismiss
    @State private var store = PopopxBroadcastStore.shared
    @State private var toast = PopopxToastModel()
    @State private var groupLink = ""
    @State private var invite: PopopxBroadcastInvite?
    @State private var didPrefill = false

    var body: some View {
        PopopxSheetContainer(Copy.inviteTitle, subtitle: Copy.inviteSubtitle) {
            closeButton
            if let invite {
                readyContent(invite)
            } else {
                composeContent
            }
        } footer: {
            footerContent
        }
        .popopxToast(toast)
        .task {
            store.loadIfNeeded()
            guard !didPrefill else { return }
            didPrefill = true
            groupLink = store.channel(id: channelId)?.groupLink ?? ""
        }
    }

    private var closeButton: some View {
        HStack(spacing: PopopxMetrics.spaceXS) {
            Spacer(minLength: PopopxMetrics.spaceXS)
            PopopxButton(Copy.close, systemImage: "xmark", role: .secondary, fullWidth: false) {
                dismiss()
            }
        }
        .padding(.horizontal, PopopxMetrics.gutter)
    }

    private var composeContent: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceM) {
            PopopxTextField(
                Copy.groupLink,
                prompt: Copy.groupLinkPrompt,
                text: $groupLink,
                systemImage: "link",
                keyboard: .URL
            )
            Text(Copy.groupLinkNote)
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)
            PopopxButton(Copy.createLink, systemImage: "qrcode") {
                create()
            }
        }
        .padding(.horizontal, PopopxMetrics.gutter)
    }

    private func readyContent(_ invite: PopopxBroadcastInvite) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceM) {
            VStack(spacing: PopopxMetrics.spaceS) {
                POPOPXLinkQRCode(uri: invite.uri, withLogo: true, tintColor: UIColor(PopopxPalette.label))
                    .aspectRatio(1, contentMode: .fit)
                    .padding(PopopxMetrics.spaceS)
                    .background(PopopxPalette.card, in: .rect(cornerRadius: PopopxMetrics.radiusControl))
                    .accessibilityLabel(Copy.qrAccessibilityLabel)
                Text(Copy.scanNote)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                Text(String(format: Copy.expiresFormat, expiryText(invite)))
                    .font(PopopxType.metric)
                    .foregroundStyle(PopopxPalette.labelSecondary)
            }
            .frame(maxWidth: .infinity)
            .padding(PopopxMetrics.spaceM)
            .background {
                Color.clear.popopxGlass(
                    .frost,
                    in: RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous),
                    wash: PopopxPalette.brand
                )
            }
        }
        .padding(.horizontal, PopopxMetrics.gutter)
    }

    @ViewBuilder private var footerContent: some View {
        if let invite {
            HStack(spacing: PopopxMetrics.spaceS) {
                PopopxButton(Copy.copyLink, systemImage: "doc.on.doc", role: .primary) {
                    UIPasteboard.general.string = invite.uri
                    toast.show(Copy.copied, kind: .success)
                }
                PopopxButton(Copy.newLink, systemImage: "arrow.clockwise", role: .secondary) {
                    self.invite = nil
                }
            }
            .padding(PopopxMetrics.spaceM)
        } else {
            EmptyView()
        }
    }

    private func create() {
        guard let made = store.makeInvite(channelId: channelId, groupLink: groupLink) else {
            toast.show(Copy.createFailed, kind: .danger)
            return
        }
        invite = made
    }

    private func expiryText(_ invite: PopopxBroadcastInvite) -> String {
        let date = Date(timeIntervalSince1970: TimeInterval(invite.expiresAtMs) / 1000)
        return date.formatted(date: .abbreviated, time: .shortened)
    }
}

// MARK: - Feed sheet

/// The feed: decrypted posts newest first, a reply target, and a composer that exists only
/// when the channel's permissions give this phone a voice.
struct PopopxBroadcastFeedSheet: View {
    let channelId: String

    private enum MediaKind: String, CaseIterable, Hashable {
        case text, image, file

        var label: String {
            switch self {
            case .text: return Copy.mediaText
            case .image: return Copy.mediaImage
            case .file: return Copy.mediaFile
            }
        }

        func model(fileName: String) -> PopopxBroadcastMedia? {
            switch self {
            case .text: return nil
            case .image: return .image
            case .file: return .file(name: fileName)
            }
        }
    }

    @Environment(\.dismiss) private var dismiss
    @State private var store = PopopxBroadcastStore.shared
    @State private var toast = PopopxToastModel()
    @State private var draft = ""
    @State private var replyTo: String?
    @State private var media: MediaKind = .text
    @State private var fileName = ""
    @State private var isSending = false

    private var channel: PopopxBroadcastChannel? { store.channel(id: channelId) }
    private var isAdmin: Bool { channel?.role == .admin }
    private var canCompose: Bool { store.canCompose(channelId: channelId) }
    private var postsNewestFirst: [PopopxBroadcastPost] { Array(store.posts(channelId: channelId).reversed()) }

    var body: some View {
        PopopxSheetContainer(Copy.feedTitle, subtitle: Copy.feedSubtitle) {
            closeButton
            if postsNewestFirst.isEmpty {
                emptyState
            } else {
                feedRows
            }
        } footer: {
            composer
        }
        .popopxToast(toast)
        .task { store.loadIfNeeded() }
    }

    private var closeButton: some View {
        HStack(spacing: PopopxMetrics.spaceXS) {
            Spacer(minLength: PopopxMetrics.spaceXS)
            PopopxButton(Copy.close, systemImage: "xmark", role: .secondary, fullWidth: false) {
                dismiss()
            }
        }
        .padding(.horizontal, PopopxMetrics.gutter)
    }

    private var emptyState: some View {
        Text(Copy.emptyFeed)
            .font(PopopxType.body)
            .foregroundStyle(PopopxPalette.labelSecondary)
            .frame(maxWidth: .infinity, alignment: .center)
            .padding(PopopxMetrics.spaceL)
    }

    private var feedRows: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            ForEach(postsNewestFirst) { post in
                postRow(post)
            }
        }
        .padding(.horizontal, PopopxMetrics.gutter)
    }

    private func postRow(_ post: PopopxBroadcastPost) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
            HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
                Text(post.isAdmin ? Copy.adminRole : post.senderFingerprint)
                    .font(PopopxType.microTag)
                    .foregroundStyle(post.isAdmin ? PopopxPalette.onBrand : PopopxPalette.labelSecondary)
                    .padding(.horizontal, post.isAdmin ? PopopxMetrics.spaceXS : 0)
                    .padding(.vertical, post.isAdmin ? PopopxMetrics.space2XS : 0)
                    .background(post.isAdmin ? PopopxPalette.brand : Color.clear, in: Capsule())
                Spacer(minLength: PopopxMetrics.spaceXS)
                Text(postTime(post))
                    .font(PopopxType.metric)
                    .foregroundStyle(PopopxPalette.labelSecondary)
            }
            if let repliedTo = replyTarget(for: post) {
                Text(String(format: Copy.replyingTo, repliedTo))
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.labelSecondary)
            }
            Text(post.text)
                .font(PopopxType.body)
                .foregroundStyle(PopopxPalette.label)
                .fixedSize(horizontal: false, vertical: true)
            if canCompose {
                HStack {
                    Button {
                        replyTo = post.id
                    } label: {
                        Text(Copy.reply)
                            .font(PopopxType.microTag)
                            .foregroundStyle(PopopxPalette.brand)
                    }
                    .buttonStyle(.plain)
                    Spacer(minLength: 0)
                }
            }
        }
        .padding(PopopxMetrics.spaceS)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background {
            Color.clear.popopxGlass(
                .frost,
                in: RoundedRectangle(cornerRadius: PopopxMetrics.radiusCard, style: .continuous),
                wash: PopopxPalette.brand
            )
        }
    }

    @ViewBuilder private var composer: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
            if !canCompose {
                Text(isAdmin ? Copy.subscriberReadOnly : Copy.repliesOff)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            } else {
                if !isAdmin {
                    Text(Copy.subscriberReadOnly)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                if let replyTo, let target = replyTargetName(replyTo) {
                    HStack(spacing: PopopxMetrics.spaceXS) {
                        Text(String(format: Copy.replyingTo, target))
                            .font(PopopxType.microTag)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                            .lineLimit(1)
                        Spacer(minLength: 0)
                        Button(Copy.cancel) { self.replyTo = nil }
                            .font(PopopxType.microTag)
                            .buttonStyle(.plain)
                            .foregroundStyle(PopopxPalette.brand)
                    }
                }
                if isAdmin && replyTo == nil {
                    PopopxSegmentedControl(
                        MediaKind.allCases.map { PopopxSegmentedControl<MediaKind>.Option(selection: $0, title: $0.label) },
                        title: { $0.label },
                        selection: $media
                    )
                    if media == .file {
                        PopopxTextField(Copy.fileName, prompt: Copy.fileNamePrompt, text: $fileName, systemImage: "doc")
                    }
                }
                PopopxTextArea(
                    replyTo == nil ? Copy.writePost : Copy.writeReply,
                    prompt: Copy.composerPrompt,
                    text: $draft
                )
                PopopxButton(Copy.send, systemImage: "paperplane.fill", isLoading: isSending) {
                    await send()
                }
            }
        }
        .padding(PopopxMetrics.spaceM)
    }

    // MARK: Names and times

    private var postIndex: [String: PopopxBroadcastPost] {
        Dictionary(store.posts(channelId: channelId).map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
    }

    private func replyTargetName(_ id: String) -> String? {
        guard let target = postIndex[id] else { return nil }
        return target.isAdmin ? Copy.adminRole : target.senderFingerprint
    }

    private func replyTarget(for post: PopopxBroadcastPost) -> String? {
        guard let id = post.replyTo else { return nil }
        return replyTargetName(id)
    }

    private func postTime(_ post: PopopxBroadcastPost) -> String {
        Date(timeIntervalSince1970: TimeInterval(post.createdAtMs) / 1000)
            .formatted(date: .omitted, time: .shortened)
    }

    // MARK: Send

    private func send() async {
        let text = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty || media != .text else { return }
        isSending = true
        defer { isSending = false }
        let sent: Bool
        if isAdmin {
            if let replyTo {
                sent = await store.publishPost(channelId: channelId, text: text, replyTo: replyTo)
            } else {
                sent = await store.publishPost(channelId: channelId, text: text, media: media.model(fileName: fileName))
            }
        } else {
            guard let replyTo else {
                toast.show(Copy.choosePost, kind: .danger)
                return
            }
            sent = await store.publishReply(channelId: channelId, text: text, replyTo: replyTo)
        }
        if sent {
            draft = ""
            replyTo = nil
            media = .text
            fileName = ""
        } else {
            toast.show(Copy.sendFailed, kind: .danger)
        }
    }
}

// MARK: - Copy

private enum Copy {
    // Section
    static let sectionTitle = NSLocalizedString("Broadcast channel", comment: "broadcast channel info card title")
    static let sectionFootnote = NSLocalizedString(
        "Posts are sealed on this phone and opened on your subscribers' phones. The group only carries ciphertext.",
        comment: "broadcast channel info card footnote"
    )
    static let enable = NSLocalizedString("Turn on encryption", comment: "broadcast channel enable button")
    static let enableFailed = NSLocalizedString("The channel could not be turned on.", comment: "broadcast channel enable failure")
    static let adminOnly = NSLocalizedString("Only a channel admin can turn on encryption.", comment: "broadcast channel non-admin note")
    static let adminKey = NSLocalizedString("Admin key %@", comment: "broadcast channel admin key fingerprint")
    static let allowReplies = NSLocalizedString("Allow subscriber replies", comment: "broadcast channel reply switch title")
    static let allowRepliesNote = NSLocalizedString("When off, subscribers can read but cannot reply.", comment: "broadcast channel reply switch note")
    static let repliesOff = NSLocalizedString("The admin has turned replies off.", comment: "broadcast channel replies disabled note")
    static let repliesNotDelivered = NSLocalizedString("Replies saved here, but subscribers were not notified.", comment: "broadcast channel meta send failure")
    static let createInvite = NSLocalizedString("Create invite", comment: "broadcast channel invite button")
    static let openFeed = NSLocalizedString("Open feed", comment: "broadcast channel feed button")
    static let postCount = NSLocalizedString("%lld posts", comment: "broadcast channel post count")
    static let participantCount = NSLocalizedString("%lld participants", comment: "broadcast channel participant count")
    static let deleteAction = NSLocalizedString("Delete channel", comment: "broadcast channel delete button")
    static let deleteTitle = NSLocalizedString("Delete channel?", comment: "broadcast channel delete confirmation title")
    static let deleteMessage = NSLocalizedString(
        "The keys on this phone are destroyed. Encrypted posts stay in the group and cannot be opened here again.",
        comment: "broadcast channel delete confirmation message"
    )

    // Roles
    static let adminRole = NSLocalizedString("Admin", comment: "broadcast channel admin badge")
    static let subscriberRole = NSLocalizedString("Subscriber", comment: "broadcast channel subscriber badge")
    static let subscriberReadOnly = NSLocalizedString("Only the admin can post.", comment: "broadcast channel subscriber read-only note")

    // Invite sheet
    static let inviteTitle = NSLocalizedString("Invite subscribers", comment: "broadcast invite sheet title")
    static let inviteSubtitle = NSLocalizedString(
        "The invite carries the channel key. It can be redeemed once on one phone and expires in 72 hours.",
        comment: "broadcast invite sheet subtitle"
    )
    static let groupLink = NSLocalizedString("Group link", comment: "broadcast invite group link field label")
    static let groupLinkPrompt = NSLocalizedString("Paste the group's short link", comment: "broadcast invite group link field prompt")
    static let groupLinkNote = NSLocalizedString(
        "Paste the group link so a subscriber can join the group.",
        comment: "broadcast invite group link field note"
    )
    static let createLink = NSLocalizedString("Create link", comment: "broadcast invite create link button")
    static let createFailed = NSLocalizedString("The link could not be created.", comment: "broadcast invite creation failure")
    static let scanNote = NSLocalizedString("Scan with POPOPX to subscribe.", comment: "broadcast invite QR note")
    static let expiresFormat = NSLocalizedString("Expires %@", comment: "broadcast invite expiry line")
    static let copyLink = NSLocalizedString("Copy link", comment: "broadcast invite copy link button")
    static let newLink = NSLocalizedString("New link", comment: "broadcast invite replace link button")
    static let copied = NSLocalizedString("Copied", comment: "broadcast invite copied toast")
    static let qrAccessibilityLabel = NSLocalizedString("Invite QR code", comment: "broadcast invite QR accessibility label")
    static let close = NSLocalizedString("Close", comment: "broadcast sheet close button")

    // Feed
    static let feedTitle = NSLocalizedString("Broadcast feed", comment: "broadcast feed sheet title")
    static let feedSubtitle = NSLocalizedString(
        "Newest first. Posts are decrypted on this phone only.",
        comment: "broadcast feed sheet subtitle"
    )
    static let emptyFeed = NSLocalizedString("Nothing posted yet.", comment: "broadcast feed empty state")
    static let reply = NSLocalizedString("Reply", comment: "broadcast feed reply button")
    static let replyingTo = NSLocalizedString("Replying to %@", comment: "broadcast feed reply target line")
    static let writePost = NSLocalizedString("Write a post", comment: "broadcast feed composer label for posts")
    static let writeReply = NSLocalizedString("Write a reply", comment: "broadcast feed composer label for replies")
    static let composerPrompt = NSLocalizedString("Say something", comment: "broadcast feed composer prompt")
    static let mediaText = NSLocalizedString("Text", comment: "broadcast feed media option text")
    static let mediaImage = NSLocalizedString("Image", comment: "broadcast feed media option image")
    static let mediaFile = NSLocalizedString("File", comment: "broadcast feed media option file")
    static let fileName = NSLocalizedString("File name", comment: "broadcast feed file name field label")
    static let fileNamePrompt = NSLocalizedString("e.g. notes.pdf", comment: "broadcast feed file name field prompt")
    static let send = NSLocalizedString("Send", comment: "broadcast feed send button")
    static let sendFailed = NSLocalizedString("Could not send. Try again.", comment: "broadcast feed send failure")
    static let choosePost = NSLocalizedString("Choose a post to reply to.", comment: "broadcast feed missing reply target")
    static let cancel = NSLocalizedString("Cancel", comment: "broadcast feed cancel reply target")
}
