//
//  PopopxBroadcastStore.swift
//  POPOPX (iOS)
//
//  The one place that knows a broadcast channel exists.
//
//  A channel is a group chat plus a local record. The record owns the trust root (the
//  pinned Ed25519 admin key), the epoch keys (Keychain), the invite ledger and the feed.
//  The relay only ever carries one line of ciphertext per post, and that line is deleted
//  from this device as soon as it is opened — the carrier row is bookkeeping, not content.
//
//  Mounted beside the other silent handlers in the receive path (`POPOPXAPI.swift`, the
//  `.newChatItems` block): a marker test is all a normal message costs.
//

import CryptoKit
import Foundation
import Observation
import os
import POPOPXChat

enum PopopxBroadcastLog {
    static let log = Logger(subsystem: "com.popopxchat.popopx", category: "broadcast")
}

@MainActor
@Observable
final class PopopxBroadcastStore {
    static let shared = PopopxBroadcastStore()

    // MARK: Persisted state

    private enum DefaultsKey {
        static let channels = "popopx.broadcast.channels.v1"
        static let feeds = "popopx.broadcast.feeds.v1"
        static let ledger = "popopx.broadcast.redeemed.v1"
    }

    private let defaults: UserDefaults

    /// Every channel known to this device, admin and subscriber alike.
    private(set) var channels: [PopopxBroadcastChannel] = []
    /// Sealed feed per channel. Values are ciphertext; nothing here can be read without
    /// the Keychain key that sealed it.
    private(set) var feeds: [String: [PopopxBroadcastFeedEntry]] = [:]
    private(set) var ledger = PopopxBroadcastInviteLedger()
    /// The invite this device accepted most recently. The group link in it is what the
    /// caller (the URL routing owner) forwards to the join flow.
    private(set) var lastRedeemedInvite: PopopxBroadcastInvite?
    /// The reason the last `handleIncomingURL` refused, for the one screen that reports it.
    private(set) var lastInviteError: PopopxBroadcastError?

    /// Decrypted posts by channel and id. Ignored by observation on purpose: `posts(…)` primes
    /// it while a view body is being evaluated, and a tracked write there would invalidate the
    /// very view that asked. Feed changes are already observable through `feeds`.
    @ObservationIgnored private var postCache: [String: [String: PopopxBroadcastPost]] = [:]
    @ObservationIgnored private var loaded = false

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
    }

    // MARK: Load and save

    func loadIfNeeded() {
        guard !loaded else { return }
        loaded = true
        let decoder = JSONDecoder()
        if let data = defaults.data(forKey: DefaultsKey.channels),
           let decoded = try? decoder.decode([PopopxBroadcastChannel].self, from: data) {
            channels = decoded.filter { PopopxBroadcastEnvelope.isSaneChannelId($0.id) }
        }
        if let data = defaults.data(forKey: DefaultsKey.feeds),
           let decoded = try? decoder.decode([String: [PopopxBroadcastFeedEntry]].self, from: data) {
            feeds = decoded
        }
        if let data = defaults.data(forKey: DefaultsKey.ledger),
           let decoded = try? decoder.decode(PopopxBroadcastInviteLedger.self, from: data) {
            ledger = decoded
        }
        for (channelId, entries) in feeds {
            if entries.count > PopopxBroadcastLimits.maximumFeedEntries {
                feeds[channelId] = Array(entries.suffix(PopopxBroadcastLimits.maximumFeedEntries))
            }
        }
    }

    private func saveChannels() {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        guard let data = try? encoder.encode(channels) else { return }
        defaults.set(data, forKey: DefaultsKey.channels)
    }

    private func saveFeeds() {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        guard let data = try? encoder.encode(feeds) else { return }
        defaults.set(data, forKey: DefaultsKey.feeds)
    }

    private func saveLedger() {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        guard let data = try? encoder.encode(ledger) else { return }
        defaults.set(data, forKey: DefaultsKey.ledger)
    }

    // MARK: Lookup

    func channel(id: String) -> PopopxBroadcastChannel? {
        loadIfNeeded()
        return channels.first { $0.id == id }
    }

    func channel(forChatId chatId: Int64) -> PopopxBroadcastChannel? {
        loadIfNeeded()
        guard chatId != 0 else { return nil }
        return channels.first { $0.chatId == chatId }
    }

    func isEnabled(chatId: Int64) -> Bool {
        channel(forChatId: chatId) != nil
    }

    func isUnboundInviteChannel(_ channelId: String) -> Bool {
        guard let channel = channel(id: channelId) else { return false }
        return channel.role == .subscriber && !channel.isBound
    }

    // MARK: Admin: enable, invite, delete

    /// Turns a group this phone administers into a broadcast channel: the record plus its
    /// admin Ed25519 key and the epoch-1 key.
    ///
    /// Returns nil when the chat already has a channel, when one of the two keys cannot be
    /// stored, or when this phone is not an admin of the group — a subscriber must not be
    /// able to mint a trust root for a channel they do not own.
    @discardableResult
    func enableEncryption(chatId: Int64, channelName: String, senderName: String, now: Date = Date()) -> PopopxBroadcastChannel? {
        loadIfNeeded()
        guard chatId != 0, channel(forChatId: chatId) == nil else { return nil }
        guard let group = ChatModel.shared.getGroupChat(chatId)?.chatInfo.groupInfo,
              group.canAddMembers // memberRole >= admin && memberActive
        else {
            PopopxBroadcastLog.log.error("broadcast: enable refused, this member is not an admin of the group")
            return nil
        }
        let channelId = Self.makeChannelId()
        let epochKey = PopopxBroadcastRandom.bytes(PopopxBroadcastLimits.keyBytes)
        guard epochKey.count == PopopxBroadcastLimits.keyBytes,
              let adminKey = try? Curve25519.Signing.PrivateKey(),
              PopopxBroadcastSecretStore.storeAdminSigningKey(adminKey, channelId: channelId),
              PopopxBroadcastSecretStore.storeEpochKey(epochKey, channelId: channelId, epoch: PopopxBroadcastLimits.minimumEpoch)
        else {
            PopopxBroadcastLog.log.error("broadcast: enable failed, keys could not be stored")
            PopopxBroadcastSecretStore.wipe(channelId: channelId, epochs: [PopopxBroadcastLimits.minimumEpoch])
            return nil
        }
        let name = channelName.trimmingCharacters(in: .whitespacesAndNewlines)
        let channel = PopopxBroadcastChannel(
            id: channelId,
            name: name.isEmpty ? group.displayName : String(name.prefix(PopopxBroadcastLimits.maximumChannelNameCharacters)),
            chatId: chatId,
            role: .admin,
            epoch: PopopxBroadcastLimits.minimumEpoch,
            epochs: [PopopxBroadcastLimits.minimumEpoch],
            adminPublicKeyBase64URL: adminKey.publicKey.rawRepresentation.popopxBase64URL,
            allowsReplies: true,
            createdAtMs: Int64(now.timeIntervalSince1970 * 1000),
            groupLink: nil,
            senderName: String(senderName.trimmingCharacters(in: .whitespacesAndNewlines).prefix(PopopxBroadcastLimits.maximumNameCharacters))
        )
        channels.append(channel)
        feeds[channelId] = []
        saveChannels()
        PopopxBroadcastLog.log.info("broadcast: channel enabled")
        return channel
    }

    /// A one-time subscription invite. The group link is the admin's v1 handover of "where
    /// the channel lives"; it is required because a subscriber cannot fake a join.
    func makeInvite(channelId: String, groupLink: String, ttl: TimeInterval = PopopxBroadcastInvite.defaultTTL, now: Date = Date()) -> PopopxBroadcastInvite? {
        loadIfNeeded()
        guard var channel = channel(id: channelId), channel.role == .admin else { return nil }
        let link = groupLink.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !link.isEmpty, link.count <= PopopxBroadcastLimits.maximumGroupLinkCharacters,
              let epochKey = PopopxBroadcastSecretStore.epochKey(channelId: channelId, epoch: channel.epoch)
        else { return nil }
        let nowMs = Int64(now.timeIntervalSince1970 * 1000)
        let invite = PopopxBroadcastInvite(
            token: PopopxBroadcastRandom.bytes(PopopxBroadcastLimits.inviteTokenBytes).popopxBase64URL,
            expiresAtMs: nowMs + Int64(max(ttl, 60) * 1000),
            channelId: channel.id,
            epoch: channel.epoch,
            epochKeyBase64URL: epochKey.popopxBase64URL,
            adminPublicKeyBase64URL: channel.adminPublicKeyBase64URL,
            channelName: channel.name,
            groupLink: link
        )
        guard invite.isSane else { return nil }
        channel.groupLink = link
        update(channel)
        return invite
    }

    /// Forgets the channel and destroys its keys. The ciphertext that stays behind in the
    /// group is unreadable to this phone afterwards; that is the point of a local delete.
    func deleteChannel(channelId: String) {
        loadIfNeeded()
        guard let channel = channel(id: channelId) else { return }
        PopopxBroadcastSecretStore.wipe(channelId: channelId, epochs: channel.epochs + [channel.epoch])
        channels.removeAll { $0.id == channelId }
        feeds[channelId] = nil
        postCache[channelId] = nil
        saveChannels()
        saveFeeds()
        PopopxBroadcastLog.log.info("broadcast: channel deleted locally")
    }

    // MARK: Subscriber: redeem and bind

    /// `true` when the URL was a broadcast invite this device just accepted. Any other URL
    /// — including a valid invite that is expired or has already been spent here — is `false`,
    /// so the routing owner can keep its behaviour for every other link.
    func handleIncomingURL(_ url: URL) -> Bool {
        guard url.scheme?.lowercased() == PopopxBroadcastInvite.uriScheme,
              url.host?.lowercased() == PopopxBroadcastInvite.uriHost
        else { return false }
        guard let invite = PopopxBroadcastInvite.parse(url) else {
            lastInviteError = .inviteInvalid
            return false
        }
        return redeemInvite(invite)
    }

    /// Redeems an invite on this device: expiry, single use, then the keys and the record.
    ///
    /// The record starts unbound (`chatId == 0`). It binds to whichever group chat later
    /// delivers a post that opens under its key — proof by decryption rather than by
    /// trusting the invite's `group` field, which the link's forwarder could have edited.
    func redeemInvite(_ invite: PopopxBroadcastInvite, now: Date = Date()) -> Bool {
        loadIfNeeded()
        let nowMs = Int64(now.timeIntervalSince1970 * 1000)
        guard invite.isSane else {
            lastInviteError = .inviteInvalid
            return false
        }
        guard !invite.isExpired(nowMs: nowMs) else {
            lastInviteError = .inviteExpired
            return false
        }
        guard let epochKey = Data(popopxBase64URL: invite.epochKeyBase64URL) else {
            lastInviteError = .inviteInvalid
            return false
        }
        if channels.contains(where: { $0.id == invite.channelId }) {
            lastInviteError = .inviteAlreadyRedeemed
            return false
        }
        guard ledger.canRedeem(token: invite.token) else {
            lastInviteError = .inviteAlreadyRedeemed
            return false
        }
        guard PopopxBroadcastSecretStore.storeEpochKey(epochKey, channelId: invite.channelId, epoch: invite.epoch),
              let replyKey = try? Curve25519.Signing.PrivateKey(),
              PopopxBroadcastSecretStore.storeReplySigningKey(replyKey, channelId: invite.channelId)
        else {
            lastInviteError = .keyUnavailable
            PopopxBroadcastSecretStore.wipe(channelId: invite.channelId, epochs: [invite.epoch])
            return false
        }
        guard ledger.redeem(token: invite.token, atMs: nowMs) else {
            lastInviteError = .inviteAlreadyRedeemed
            return false
        }
        let channel = PopopxBroadcastChannel(
            id: invite.channelId,
            name: invite.channelName,
            chatId: 0,
            role: .subscriber,
            epoch: invite.epoch,
            epochs: [invite.epoch],
            adminPublicKeyBase64URL: invite.adminPublicKeyBase64URL,
            allowsReplies: true,
            createdAtMs: nowMs,
            groupLink: invite.groupLink,
            senderName: ""
        )
        channels.append(channel)
        feeds[channel.id] = []
        lastRedeemedInvite = invite
        lastInviteError = nil
        saveChannels()
        saveFeeds()
        saveLedger()
        PopopxBroadcastLog.log.info("broadcast: invite redeemed for channel")
        return true
    }

    /// Binds an unbound subscriber channel to the group chat it actually lives in. Called by
    /// the store itself when a post opens, and exposed for the join flow to call once the
    /// group is joined.
    @discardableResult
    func attachToChat(channelId: String, chatId: Int64) -> Bool {
        loadIfNeeded()
        guard chatId != 0, var channel = channel(id: channelId), !channel.isBound else { return false }
        channel.chatId = chatId
        update(channel)
        return true
    }

    // MARK: Permissions

    /// The admin's reply switch. Persisted first, then carried to subscribers as a signed
    /// `meta` envelope. False when the meta line did not go out (the local switch still did),
    /// so a caller can say "saved here, not delivered".
    @discardableResult
    func setAllowsReplies(channelId: String, allows: Bool) async -> Bool {
        loadIfNeeded()
        guard var channel = channel(id: channelId), channel.role == .admin else { return false }
        channel.allowsReplies = allows
        update(channel)
        guard channel.isBound else { return true }
        return await send(channelId: channelId, kind: .meta, text: PopopxBroadcastMeta.allowsRepliesText(allows), replyTo: nil)
    }

    func allowsReplies(channelId: String) -> Bool {
        channel(id: channelId)?.allowsReplies ?? false
    }

    func canCompose(channelId: String) -> Bool {
        guard let channel = channel(id: channelId) else { return false }
        return PopopxBroadcastPermissions.canCompose(role: channel.role, allowsReplies: channel.allowsReplies)
    }

    // MARK: Publishing

    /// Admin only: a new post in the feed. `media` folds the v1 caption convention into the
    /// sealed text; the attachment itself is sent through the group's normal pipeline.
    @discardableResult
    func publishPost(channelId: String, text: String, replyTo: String? = nil, media: PopopxBroadcastMedia? = nil) async -> Bool {
        loadIfNeeded()
        guard let channel = channel(id: channelId),
              PopopxBroadcastPermissions.canPublishPost(role: channel.role)
        else {
            PopopxBroadcastLog.log.info("broadcast: post refused, this role cannot publish")
            return false
        }
        let sealedText = media.map { $0.sealedText(caption: text) } ?? text
        let kind: PopopxBroadcastKind = replyTo == nil ? .post : .reply
        return await send(channelId: channelId, kind: kind, text: sealedText, replyTo: replyTo)
    }

    /// A subscriber reply, allowed only to a known post while the admin's switch is on.
    @discardableResult
    func publishReply(channelId: String, text: String, replyTo: String) async -> Bool {
        loadIfNeeded()
        guard let channel = channel(id: channelId),
              channel.role == .subscriber,
              PopopxBroadcastPermissions.canReply(role: channel.role, allowsReplies: channel.allowsReplies),
              PopopxBroadcastPost.isSaneIdentifier(replyTo),
              post(channelId: channelId, id: replyTo) != nil
        else {
            PopopxBroadcastLog.log.info("broadcast: reply refused by the channel's permissions")
            return false
        }
        return await send(channelId: channelId, kind: .reply, text: text, replyTo: replyTo)
    }

    /// Build, seal, send, then keep the sealed copy locally. One path for posts, replies and
    /// meta lines so the local copy and the wire can never disagree.
    private func send(channelId: String, kind: PopopxBroadcastKind, text: String, replyTo: String?) async -> Bool {
        guard var channel = channel(id: channelId), channel.isBound else { return false }
        guard text.count <= PopopxBroadcastLimits.maximumTextCharacters, !text.isEmpty else { return false }
        guard let epochKey = PopopxBroadcastSecretStore.epochKey(channelId: channelId, epoch: channel.epoch),
              let signingKey = PopopxBroadcastSecretStore.sendingSigningKey(channelId: channelId, role: channel.role)
        else {
            PopopxBroadcastLog.log.error("broadcast: send failed, this device has no key for the channel")
            return false
        }
        let senderName = Self.resolvedSenderName(channel.senderName)
        if senderName != channel.senderName {
            channel.senderName = senderName
            update(channel)
        }
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        guard let sealed = PopopxBroadcastEnvelope.seal(
            kind: kind,
            channelId: channelId,
            epoch: channel.epoch,
            epochKey: epochKey,
            senderKey: signingKey,
            senderName: senderName,
            timestampMs: nowMs,
            replyTo: replyTo,
            text: text
        ) else {
            PopopxBroadcastLog.log.error("broadcast: envelope could not be sealed")
            return false
        }
        guard let chat = ChatModel.shared.getGroupChat(channel.chatId) else { return false }
        let items = await apiSendMessages(
            type: .group,
            id: channel.chatId,
            scope: nil,
            sendAsGroup: false,
            live: false,
            ttl: nil,
            sign: false,
            composedMessages: [ComposedMessage(msgContent: .text(sealed.wire))]
        )
        guard let items, !items.isEmpty else {
            PopopxBroadcastLog.log.error("broadcast: the marker was not delivered")
            return false
        }
        for item in items {
            ChatModel.shared.addChatItem(chat.chatInfo, item)
        }
        // A meta line is channel bookkeeping, not feed content: it is carried and honoured,
        // but never stored as an entry a reader would have to filter out again.
        if kind != .meta {
            appendLocal(channel: channel, sealed: sealed)
        }
        return true
    }

    private static func resolvedSenderName(_ stored: String) -> String {
        let trimmed = stored.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed.isEmpty { return trimmed }
        let current = ChatModel.shared.currentUser?.displayName.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return String(current.prefix(PopopxBroadcastLimits.maximumNameCharacters))
    }

    // MARK: Receiving

    /// Handles one text message if it is a broadcast marker in a channel this device holds.
    ///
    /// The carrier row is deleted on every path that opened the envelope — including the
    /// sender's own echo, whose local copy was appended at send time. A marker that no
    /// channel can open is left alone: it is somebody else's channel, not this feature's
    /// business.
    func observeIncoming(chatType: ChatType, chatId: Int64, itemId: Int64, text: String, sent: Bool) async {
        guard chatType == .group, PopopxBroadcastWire.isMarker(text) else { return }
        loadIfNeeded()
        guard let decoded = PopopxBroadcastWire.decode(text) else { return }

        let candidates = receiveCandidates(chatId: chatId)
        guard !candidates.isEmpty else { return }

        for channel in candidates {
            guard let opened = Self.open(decoded: decoded, channel: channel) else { continue }
            // A subscriber channel that has never been bound binds to the chat that proved
            // it holds the key.
            if !channel.isBound {
                attachToChat(channelId: channel.id, chatId: chatId)
            }
            switch opened.envelope.k {
            case .meta:
                applyMeta(opened.envelope, channel: channel)
            case .post, .reply:
                if !sent {
                    appendLocal(channel: channel, sealed: opened)
                }
            }
            await deleteRow(chatId: chatId, itemId: itemId)
            return
        }
    }

    /// Channels that could own a marker arriving in `chatId`: the bound one, plus every
    /// unbound subscriber record (its invite carried the key, the group came later).
    private func receiveCandidates(chatId: Int64) -> [PopopxBroadcastChannel] {
        let bound = channels.filter { $0.chatId == chatId }
        let unbound = channels.filter { $0.role == .subscriber && !$0.isBound }
        return bound + unbound
    }

    private static func open(decoded: (kind: PopopxBroadcastKind, sealed: Data), channel: PopopxBroadcastChannel) -> PopopxBroadcastSealed? {
        // The current epoch first, then the rest newest first: a channel that rotated still
        // opens its older posts.
        var epochs = [channel.epoch]
        epochs.append(contentsOf: channel.epochs.filter { $0 != channel.epoch }.sorted(by: >))
        for epoch in epochs {
            guard let key = PopopxBroadcastSecretStore.epochKey(channelId: channel.id, epoch: epoch),
                  let envelope = PopopxBroadcastEnvelope.open(sealed: decoded.sealed, channelId: channel.id, epoch: epoch, epochKey: key)
            else { continue }
            // A meta line can only be a post/reply's sibling: refusing a mismatch keeps the
            // outer and inner kinds from being used to smuggle one past the other.
            guard envelope.k == decoded.kind else { return nil }
            return PopopxBroadcastSealed(envelope: envelope, wire: PopopxBroadcastWire.encode(kind: decoded.kind, sealed: decoded.sealed))
        }
        return nil
    }

    private func applyMeta(_ envelope: PopopxBroadcastEnvelope, channel: PopopxBroadcastChannel) {
        guard channel.role == .subscriber,
              envelope.ik == channel.adminPublicKeyBase64URL,
              var mutable = self.channel(id: channel.id),
              let allows = PopopxBroadcastMeta.parseAllowsReplies(envelope.text)
        else { return }
        mutable.allowsReplies = allows
        update(mutable)
        PopopxBroadcastLog.log.info("broadcast: reply switch applied from the admin's meta line")
    }

    private func appendLocal(channel: PopopxBroadcastChannel, sealed: PopopxBroadcastSealed) {
        let id = PopopxBroadcastPost.identifier(timestampMs: sealed.envelope.ts, signatureBase64URL: sealed.envelope.sig)
        var entries = feeds[channel.id] ?? []
        guard !entries.contains(where: { $0.id == id }) else { return }
        entries.append(PopopxBroadcastFeedEntry(id: id, epoch: sealed.envelope.e, wire: sealed.wire, addedAtMs: Int64(Date().timeIntervalSince1970 * 1000)))
        if entries.count > PopopxBroadcastLimits.maximumFeedEntries {
            let dropped = entries.prefix(entries.count - PopopxBroadcastLimits.maximumFeedEntries).map(\.id)
            entries.removeFirst(entries.count - PopopxBroadcastLimits.maximumFeedEntries)
            for droppedId in dropped { postCache[channel.id]?[droppedId] = nil }
        }
        feeds[channel.id] = entries
        postCache[channel.id, default: [:]][id] = PopopxBroadcastPost(id: id, channel: channel, envelope: sealed.envelope)
        saveFeeds()
    }

    // MARK: Reading the feed

    /// Decrypted posts, oldest first. Decryption happens here and only here; the cache holds
    /// plaintext for the lifetime of the process and is never written anywhere.
    func posts(channelId: String) -> [PopopxBroadcastPost] {
        loadIfNeeded()
        guard let channel = channel(id: channelId) else { return [] }
        var cache = postCache[channelId] ?? [:]
        for entry in feeds[channelId] ?? [] where cache[entry.id] == nil {
            guard let decoded = PopopxBroadcastWire.decode(entry.wire),
                  let epochKey = PopopxBroadcastSecretStore.epochKey(channelId: channelId, epoch: entry.epoch),
                  let envelope = PopopxBroadcastEnvelope.open(sealed: decoded.sealed, channelId: channelId, epoch: entry.epoch, epochKey: epochKey)
            else { continue }
            cache[entry.id] = PopopxBroadcastPost(id: entry.id, channel: channel, envelope: envelope)
        }
        postCache[channelId] = cache
        return (feeds[channelId] ?? [])
            .compactMap { cache[$0.id] }
            .filter { $0.kind != .meta }
            .sorted { $0.createdAtMs < $1.createdAtMs }
    }

    func post(channelId: String, id: String) -> PopopxBroadcastPost? {
        posts(channelId: channelId).first { $0.id == id }
    }

    /// Distinct signing keys in the feed, the admin's included even before it posts.
    func participantCount(channelId: String) -> Int {
        guard let channel = channel(id: channelId) else { return 0 }
        var keys: Set<String> = [channel.adminPublicKeyBase64URL]
        for post in posts(channelId: channelId) { keys.insert(post.senderKeyBase64URL) }
        return keys.count
    }

    func postCount(channelId: String) -> Int {
        posts(channelId: channelId).count
    }

    // MARK: Row deletion

    /// Removes this device's carrier row. `.cidmInternal` so the sender is not told that a
    /// subscriber opened the post — the same choice, and for the same reason, as
    /// `PopopxServerConfigSignalHandler.deleteRow` (PopopxServerConfigSignalHandler.swift:1008).
    private func deleteRow(chatId: Int64, itemId: Int64) async {
        let model = ChatModel.shared
        guard let chat = model.chats.first(where: { $0.chatInfo.apiId == chatId }) else { return }
        guard let deletions = try? await apiDeleteChatItems(
            type: chat.chatInfo.chatType,
            id: chat.chatInfo.apiId,
            scope: chat.chatInfo.groupChatScope(),
            itemIds: [itemId],
            mode: .cidmInternal
        ) else {
            PopopxBroadcastLog.log.error("broadcast: carrier row could not be deleted")
            return
        }
        for deletion in deletions {
            if let toItem = deletion.toChatItem {
                _ = model.upsertChatItem(toItem.chatInfo, toItem.chatItem)
            } else {
                model.removeChatItem(deletion.deletedChatItem.chatInfo, deletion.deletedChatItem.chatItem)
            }
            model.updateChatInfo(deletion.deletedChatItem.chatInfo)
        }
    }

    // MARK: Record updates

    private func update(_ channel: PopopxBroadcastChannel) {
        guard let index = channels.firstIndex(where: { $0.id == channel.id }) else { return }
        channels[index] = channel
        saveChannels()
    }

    // MARK: Identifiers

    /// `bc_` + 16 random bytes, base64url and padding-free.
    static func makeChannelId() -> String {
        "bc_" + PopopxBroadcastRandom.bytes(16).popopxBase64URL
    }
}
