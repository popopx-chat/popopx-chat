//
//  PopopxDeviceSyncOps.swift
//  POPOPX (iOS)
//
//  Everything between the model and the wire: roster/history export and inbound apply. No sockets
//  here — `PopopxDeviceSyncManager` owns the channel — so each piece is direct to test against a
//  synthetic envelope string.
//
//  One measured difference from the Android port this mirrors: on iOS `ChatData.chatItems` is the
//  chat-list preview (a single newest row), not the whole cached conversation — the loaded timeline
//  lives in `ItemsModel.reversedChatItems` and only for the currently open chat. The history export
//  therefore unions the active chat's loaded window with every chat's preview row; a chat that was
//  never opened on this phone contributes its newest message only. Named as a deviation in the
//  delivery report, not hidden here.
//

import Foundation
import POPOPXChat

/// The sendable slice of a chat-item event the mirror needs. `ChatInfo`/`ChatItem` are not
/// Sendable, so the ChatModel funnel extracts these primitives before hopping to the main actor —
/// the same rule the node-delivery lane follows in POPOPXAPI.swift.
struct PopopxDeviceSyncItemEvent: Sendable {
    let apiId: Int64
    let isGroup: Bool
    let isChannel: Bool
    let itemId: Int64
    let tsMs: Int64
    let text: String
    let sent: Bool
    let authorMemberId: String?
    let isDeleted: Bool
    let isSndRcvd: Bool
}

enum PopopxDeviceSyncOps {
    // MARK: Echo suppression

    /// One-shot suppression of echo-back: every item this phone applies from the desktop is in the
    /// model like any local change, and the mirror would otherwise ship it straight back (applied
    /// rcv message → MESSAGE, applied receipt flip → READ_RECEIPT, applied tombstone → RECALL).
    /// Each entry is consumed by the first matching event, so a genuine later change to the same
    /// item still mirrors. Nothing survives a restart — after a restart every pre-existing item is
    /// older than the mirror's start and is gated out anyway.
    @MainActor private static var appliedRemote: [String: String] = [:]
    private static let appliedRemoteCap = 4096

    @MainActor
    static func markAppliedRemote(apiId: Int64, msgId: Int64, kind: PopopxSyncKind) {
        let key = "\(apiId):\(msgId)"
        appliedRemote[key] = kind.rawValue
        if appliedRemote.count > appliedRemoteCap {
            let overflow = appliedRemote.count - appliedRemoteCap
            for key in appliedRemote.keys.prefix(overflow) {
                appliedRemote.removeValue(forKey: key)
            }
        }
    }

    @MainActor
    static func consumeAppliedRemote(apiId: Int64, msgId: Int64, kind: PopopxSyncKind) -> Bool {
        let key = "\(apiId):\(msgId)"
        guard appliedRemote[key] == kind.rawValue else { return false }
        appliedRemote.removeValue(forKey: key)
        return true
    }

    // MARK: Roster export

    /// Real roster rows from the live model: contacts, groups, channels and service accounts.
    @MainActor
    static func exportRoster(chats: [Chat]) -> [PopopxSyncEnvelope] {
        var out: [PopopxSyncEnvelope] = []
        for chat in chats {
            switch chat.chatInfo {
            case let .direct(contact):
                if contact.isContactCard { continue }
                let kind: PopopxSyncKind = PopopxEcoSessionStore.hasSession(for: contact.contactId)
                    ? .serviceAccountsSnapshot : .contactsSnapshot
                out.append(PopopxSyncEnvelope(kind: kind, id: "c\(contact.contactId)", payload: [
                    ("id", "\(contact.contactId)"),
                    ("name", contact.displayName),
                    ("full", contact.profile.fullName),
                    ("active", "\(contact.active)"),
                    ("deleted", "\(contact.chatDeleted)"),
                ]))
            case let .group(groupInfo, _):
                let kind: PopopxSyncKind = groupInfo.isChannel ? .channelsSnapshot : .groupsSnapshot
                out.append(PopopxSyncEnvelope(kind: kind, id: "g\(groupInfo.groupId)", payload: [
                    ("id", "\(groupInfo.groupId)"),
                    ("name", groupInfo.localDisplayName),
                    ("business", "\(groupInfo.businessChat != nil)"),
                    ("deleted", "\(chat.chatInfo.chatDeleted)"),
                ]))
            default:
                continue
            }
        }
        return out
    }

    // MARK: Roster routing (phase two)

    /// One member's routing slice for a group/channel row. `id` is the `memberId` the MESSAGE
    /// frames carry as `author`, so the desktop can bind imported frames to real members.
    struct PopopxMemberRoute: Codable, Equatable, Sendable {
        let id: String
        let name: String
        let full: String
        let role: String
        let status: String
        let link: String?
        let agent: String?
        let connid: Int64?
        let connstatus: String?
    }

    /// Everything a desktop needs to create or attach a real session for one roster row:
    /// the peer's connection link, the local session identifiers, and — for groups — the group
    /// link plus the member routing table. It travels sealed under the pairing token inside the
    /// row's `route` field, and only after the phase-two remote-control session became active.
    struct PopopxRosterRoute: Codable, Equatable, Sendable {
        let link: String?
        let agent: String?
        let connid: Int64?
        let connstatus: String?
        let glink: String?
        let members: [PopopxMemberRoute]?
    }

    /// Far end of the gate that keeps addresses off the LAN until the desktop session is live.
    static let rosterRouteMemberCap = 200

    static func connStatusText(_ status: ConnStatus?) -> String? {
        guard let status else { return nil }
        switch status {
        case .new: return "new"
        case .prepared: return "prepared"
        case .joined: return "joined"
        case .requested: return "requested"
        case .accepted: return "accepted"
        case .sndReady: return "snd-ready"
        case .ready: return "ready"
        case .deleted: return "deleted"
        case .failed: return "failed"
        }
    }

    /// Routing JSON per roster envelope id, built once when the desktop session arms the gate.
    /// The caller seals each blob at send time, so the AES-GCM nonce never repeats within one row.
    @MainActor
    static func buildRoutingJSON(chats: [Chat]) async -> [String: Data] {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        var out: [String: Data] = [:]
        for chat in chats {
            switch chat.chatInfo {
            case let .direct(contact):
                if contact.isContactCard { continue }
                let conn = contact.activeConn
                let route = PopopxRosterRoute(
                    link: contact.profile.contactLink,
                    agent: conn?.agentConnId,
                    connid: conn?.connId,
                    connstatus: connStatusText(conn?.connStatus),
                    glink: nil, members: nil
                )
                guard route.link != nil || route.agent != nil else { continue }
                if let data = try? encoder.encode(route) {
                    out["c\(contact.contactId)"] = data
                }
            case let .group(groupInfo, _):
                let conn = groupInfo.membership.activeConn
                let groupLink = (try? apiGetGroupLink(groupInfo.groupId))?.connLinkContact.connFullLink
                let members = await apiListMembers(groupInfo.groupId)
                    .filter { member in
                        switch member.memberStatus {
                        case .memRejected, .memRemoved, .memLeft, .memGroupDeleted, .memUnknown: return false
                        default: return true
                        }
                    }
                    .prefix(rosterRouteMemberCap)
                    .map { (m: GroupMember) in
                        PopopxMemberRoute(
                            id: m.memberId,
                            name: m.displayName,
                            full: m.fullName,
                            role: m.memberRole.rawValue,
                            status: m.memberStatus.rawValue,
                            link: m.memberProfile.contactLink,
                            agent: m.activeConn?.agentConnId,
                            connid: m.activeConn?.connId,
                            connstatus: connStatusText(m.activeConn?.connStatus)
                        )
                    }
                guard conn?.agentConnId != nil || groupLink != nil || !members.isEmpty else { continue }
                let route = PopopxRosterRoute(
                    link: nil,
                    agent: conn?.agentConnId,
                    connid: conn?.connId,
                    connstatus: connStatusText(conn?.connStatus),
                    glink: groupLink,
                    members: members
                )
                if let data = try? encoder.encode(route) {
                    out["g\(groupInfo.groupId)"] = data
                }
            default:
                continue
            }
        }
        return out
    }

    /// The base roster row plus its sealed routing blob as one extra payload pair. The Mac opens
    /// it with the pairing token it already stores — the same `alg`/`iv`/`data` layout as the
    /// history snapshot. The base keys are untouched, so a receiver that predates routing still
    /// merges the row exactly as before.
    static func routeEnvelope(_ base: PopopxSyncEnvelope, routeJSON: Data, token: String) -> PopopxSyncEnvelope? {
        guard let sealed = PopopxSyncCrypto.sealSnapshot(routeJSON, token: token) else { return nil }
        let inner: [String: String] = [
            "alg": "AES-GCM",
            "iv": sealed.iv.popopxBase64URL,
            "data": sealed.data.popopxBase64URL,
        ]
        guard let json = try? JSONSerialization.data(withJSONObject: inner, options: [.sortedKeys]),
              let text = String(data: json, encoding: .utf8)
        else { return nil }
        let payload = base.payload.filter { $0.key != "route" } + [(key: "route", value: text)]
        return PopopxSyncEnvelope(kind: base.kind, id: base.id, payload: payload)
    }

    /// Counterpart of `routeEnvelope` for the receiving side (and the tests): nil on a wrong
    /// token, a malformed wrapper, or a tampered ciphertext.
    static func openRoute(_ value: String, token: String) -> Data? {
        guard let wrapper = value.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: wrapper) as? [String: String],
              obj["alg"] == "AES-GCM",
              let iv = obj["iv"].flatMap({ Data(popopxBase64URL: $0) }),
              let data = obj["data"].flatMap({ Data(popopxBase64URL: $0) })
        else { return nil }
        return PopopxSyncCrypto.openSnapshot(data: data, iv: iv, token: token)
    }

    // MARK: History export

    struct PopopxHistoryQuote: Codable, Equatable, Sendable {
        let msg: Int64?
        let ts: Int64
        let text: String
    }

    /// The XFTP pointer plus file metadata, verbatim from `CIFile`: the desktop that holds the
    /// pairing token can decrypt the file exactly like this phone does. Content never travels
    /// here — only the pointer and its key material, inside the sealed snapshot.
    struct PopopxHistoryFile: Codable, Equatable, Sendable {
        let name: String
        let size: Int64
        let proto: String
        let source: String?
        let key: String?
        let nonce: String?
        let status: String
        let expiresMs: Int64?
    }

    /// One history row. The first five keys are the original v1 row the Mac already imports;
    /// everything else is additive and ignored by older receivers.
    struct PopopxHistoryRow: Codable, Equatable, Sendable {
        let chat: Int64
        let msg: Int64
        let ts: Int64
        let text: String
        let dir: String
        var type: String? = nil
        var status: String? = nil
        var author: String? = nil
        var thumb: String? = nil
        var file: PopopxHistoryFile? = nil
        var quote: PopopxHistoryQuote? = nil
        /// Recall tombstone: the deletion instant. A row carrying `del` must be imported as a
        /// tombstone, never re-created from `text` (which is empty for these rows).
        var del: Int64? = nil
    }

    struct PopopxHistoryPayload: Codable, Equatable, Sendable {
        let messages: [PopopxHistoryRow]
    }

    /// Inline previews are capped so one media row cannot eat the single-datagram budget; a
    /// larger preview is dropped and the row keeps its file pointer for the desktop to fetch.
    static let historyThumbLimit = 8_192

    static func historyStatusText(_ status: CIStatus) -> String {
        switch status {
        case .sndNew: return "snd-new"
        case .sndQueued: return "snd-queued"
        case .sndSent: return "snd-sent"
        case .sndRcvd: return "snd-rcvd"
        case .sndErrorAuth, .sndError: return "snd-error"
        case .sndWarning: return "snd-warning"
        case .rcvNew: return "rcv-new"
        case .rcvRead: return "rcv-read"
        case .invalid: return "invalid"
        }
    }

    static func historyFileStatusText(_ status: CIFileStatus) -> String {
        switch status {
        case .sndStored: return "stored"
        case .sndTransfer, .rcvTransfer: return "transfer"
        case .sndComplete, .rcvComplete: return "complete"
        case .sndCancelled, .rcvCancelled: return "cancelled"
        case .rcvInvitation: return "invitation"
        case .rcvAccepted: return "accepted"
        case .rcvAborted: return "aborted"
        case .sndError, .rcvError: return "error"
        case .sndWarning, .rcvWarning: return "warning"
        case .invalid: return "invalid"
        }
    }

    private static func deletedTsMs(_ deleted: CIDeleted) -> Int64? {
        let date: Date?
        switch deleted {
        case let .deleted(ts), let .blocked(ts), let .blockedByAdmin(ts): date = ts
        case let .moderated(ts, _): date = ts
        }
        return date.map { Int64(($0.timeIntervalSince1970 * 1000).rounded()) }
    }

    static func historyContentInfo(_ content: CIContent) -> (type: String, text: String)? {
        guard let mc = content.msgContent else { return nil }
        switch mc {
        case .text: return ("text", mc.text)
        case .link: return ("link", mc.text)
        case .image: return ("image", mc.text)
        case .video: return ("video", mc.text)
        case .voice: return ("voice", mc.text)
        case .file: return ("file", mc.text)
        case .report: return ("report", mc.text)
        case .chat: return ("chat", mc.text)
        case .unknown: return ("unknown", mc.text)
        }
    }

    /// One row, rich enough that an importing desktop neither loses media nor resurrects a
    /// recalled message. A deleted item is exported as a tombstone with no text, no file pointer
    /// and no preview — the original content must not outlive the recall inside a snapshot.
    static func historyRow(apiId: Int64, item: ChatItem) -> PopopxHistoryRow? {
        let ts = Int64((item.meta.itemTs.timeIntervalSince1970 * 1000).rounded())
        let dir = item.chatDir.sent ? "snd" : "rcv"
        let author: String? = {
            if case let .groupRcv(member) = item.chatDir { return member.memberId }
            return nil
        }()
        let status = historyStatusText(item.meta.itemStatus)
        if let deleted = item.meta.itemDeleted {
            return PopopxHistoryRow(
                chat: apiId, msg: item.id, ts: ts, text: "", dir: dir,
                type: "deleted", status: status, author: author, del: deletedTsMs(deleted) ?? ts
            )
        }
        guard let (type, text) = historyContentInfo(item.content) else { return nil }
        let file = item.file.map { (f: CIFile) in
            PopopxHistoryFile(
                name: f.fileName,
                size: f.fileSize,
                proto: f.fileProtocol.rawValue,
                source: f.fileSource?.filePath,
                key: f.fileSource?.cryptoArgs?.fileKey,
                nonce: f.fileSource?.cryptoArgs?.fileNonce,
                status: historyFileStatusText(f.fileStatus),
                expiresMs: f.fileExpires.map { Int64(($0.timeIntervalSince1970 * 1000).rounded()) }
            )
        }
        let thumb: String? = {
            switch item.content.msgContent {
            case let .image(_, image)?, let .video(_, image, _)?:
                return image.count <= historyThumbLimit ? image : nil
            default:
                return nil
            }
        }()
        let quote = item.quotedItem.map { (q: CIQuote) in
            PopopxHistoryQuote(
                msg: q.itemId,
                ts: Int64((q.sentAt.timeIntervalSince1970 * 1000).rounded()),
                text: q.text
            )
        }
        return PopopxHistoryRow(
            chat: apiId, msg: item.id, ts: ts, text: text, dir: dir,
            type: type, status: status, author: author, thumb: thumb, file: file, quote: quote
        )
    }

    /// Sealed snapshot with every row's media pointer, quote, status and tombstone included.
    /// Only rows already in memory are exported (see the file header for the preview-vs-timeline
    /// note). A single UDP datagram must carry the envelope, so the caller retries with a smaller
    /// limit; the largest fit wins.
    @MainActor
    static func exportHistory(chats: [Chat], token: String, perChatLimit: Int) -> PopopxSyncEnvelope? {
        let model = ChatModel.shared
        var rows: [PopopxHistoryRow] = []
        var seen = Set<String>()
        for chat in chats {
            let apiId = chat.chatInfo.apiId
            var items = chat.chatItems
            if let activeId = model.chatId, activeId == chat.chatInfo.id {
                let reversed = model.im.reversedChatItems
                if !reversed.isEmpty { items = reversed.reversed() + items }
            }
            var exported = 0
            for item in items {
                guard exported < perChatLimit else { break }
                guard let row = historyRow(apiId: apiId, item: item) else { continue }
                let key = "\(apiId):\(item.id)"
                guard seen.insert(key).inserted else { continue }
                exported += 1
                rows.append(row)
            }
        }
        guard !rows.isEmpty else { return nil }
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        guard let plain = try? encoder.encode(PopopxHistoryPayload(messages: rows)),
              let sealed = PopopxSyncCrypto.sealSnapshot(plain, token: token)
        else { return nil }
        return PopopxSyncEnvelope(kind: .historySnapshot, id: "history-\(nowMs())", payload: [
            ("alg", "AES-GCM"),
            ("count", "\(rows.count)"),
            ("iv", sealed.iv.popopxBase64URL),
            ("data", sealed.data.popopxBase64URL),
        ])
    }

    // MARK: Inbound apply

    /// Entry point for inbound datagrams. Returns a short note for the journal.
    @MainActor
    static func apply(text: String, token: String?) async -> String {
        guard let envelope = PopopxSyncWire.decode(text) else { return "envelope unparsable" }
        guard PopopxLinkedDeviceStore.record != nil else { return "not linked, envelope ignored" }
        switch envelope.kind {
        case .contactsSnapshot, .groupsSnapshot, .channelsSnapshot, .serviceAccountsSnapshot:
            PopopxSyncJournal.shared.bumpRemoteRoster()
            return "desktop roster row: \(envelope.value("name") ?? envelope.id)"
        case .message:
            return await applyMessage(envelope)
        case .readReceipt:
            return applyReceipt(envelope)
        case .recall:
            return applyRecall(envelope)
        case .historySnapshot:
            return applyHistory(envelope, token: token)
        case .entitlementSnapshot:
            return "entitlement snapshot is phone-to-desktop only"
        case .profileSnapshot:
            return "profile snapshot is phone-to-desktop only"
        case .giftCardsSnapshot:
            return "gift cards snapshot is phone-to-desktop only"
        case .channelManifest:
            return PopopxChannelsInbox.shared.applySyncManifest(envelope)
        case .revoke:
            return "revoke envelope is not expected on the phone"
        }
    }

    @MainActor
    private static func applyMessage(_ envelope: PopopxSyncEnvelope) async -> String {
        guard let chatId = Int64(envelope.value("chat") ?? "") else { return "message missing chat" }
        guard let msgId = Int64(envelope.value("msg") ?? "") else { return "message missing msg" }
        guard let chat = chatData(apiId: chatId) else { return "no local chat, message ignored" }
        if chatItemKnown(chat, msgId: msgId) { return "message already known" }
        let sent = envelope.value("dir") == "snd"
        let ts = Int64(envelope.value("ts") ?? "") ?? nowMs()
        let text = envelope.value("text") ?? ""
        let direction: CIDirection
        switch chat.chatInfo {
        case .direct:
            direction = sent ? .directSnd : .directRcv
        case let .group(groupInfo, _):
            if groupInfo.isChannel {
                direction = sent ? .groupSnd : .channelRcv
            } else if sent {
                direction = .groupSnd
            } else {
                guard let author = envelope.value("author"),
                      let member = await resolveMember(groupInfo: groupInfo, memberId: author)
                else { return "group member unknown, message ignored" }
                direction = .groupRcv(groupMember: member)
            }
        default:
            return "unsupported chat kind"
        }
        // The mark lands before the model mutation: the mirror is fed from the model funnel and
        // must never observe a fresh remote item without its suppression already in place.
        markAppliedRemote(apiId: chatId, msgId: msgId, kind: .message)
        insertChatItem(chat.chatInfo, direction: direction, msgId: msgId, tsMs: ts, text: text, sent: sent)
        return "mirrored message in \(chat.chatInfo.chatViewName)"
    }

    @MainActor
    private static func applyReceipt(_ envelope: PopopxSyncEnvelope) -> String {
        guard let chatId = Int64(envelope.value("chat") ?? "") else { return "receipt missing chat" }
        guard let msgId = Int64(envelope.value("msg") ?? "") else { return "receipt missing msg" }
        guard let chat = chatData(apiId: chatId) else { return "no local chat, receipt ignored" }
        guard var item = findItem(chat, msgId: msgId) else { return "receipt target not cached" }
        item.meta.itemStatus = item.chatDir.sent
            ? .sndRcvd(msgRcptStatus: .ok, sndProgress: .complete)
            : .rcvRead
        markAppliedRemote(apiId: chatId, msgId: msgId, kind: .readReceipt)
        _ = ChatModel.shared.upsertChatItem(chat.chatInfo, item)
        return "read receipt in \(chat.chatInfo.chatViewName)"
    }

    @MainActor
    private static func applyRecall(_ envelope: PopopxSyncEnvelope) -> String {
        guard let chatId = Int64(envelope.value("chat") ?? "") else { return "recall missing chat" }
        guard let msgId = Int64(envelope.value("msg") ?? "") else { return "recall missing msg" }
        guard let chat = chatData(apiId: chatId) else { return "no local chat, recall ignored" }
        guard var item = findItem(chat, msgId: msgId) else { return "recall target not cached" }
        let ts = Int64(envelope.value("ts") ?? "") ?? nowMs()
        item.meta.itemDeleted = .deleted(deletedTs: Date(timeIntervalSince1970: Double(ts) / 1000))
        markAppliedRemote(apiId: chatId, msgId: msgId, kind: .recall)
        _ = ChatModel.shared.upsertChatItem(chat.chatInfo, item)
        return "recall in \(chat.chatInfo.chatViewName)"
    }

    @MainActor
    private static func applyHistory(_ envelope: PopopxSyncEnvelope, token: String?) -> String {
        guard let token, !token.isEmpty else { return "no pairing key for history snapshot" }
        guard let dataText = envelope.value("data"), let data = Data(popopxBase64URL: dataText) else {
            return "history snapshot missing data"
        }
        guard let ivText = envelope.value("iv"), let iv = Data(popopxBase64URL: ivText) else {
            return "history snapshot missing IV"
        }
        guard let plain = PopopxSyncCrypto.openSnapshot(data: data, iv: iv, token: token) else {
            return "history snapshot failed to open"
        }
        guard let payload = try? JSONDecoder().decode(PopopxHistoryPayload.self, from: plain) else {
            return "history snapshot JSON invalid"
        }
        var applied = 0
        for row in payload.messages {
            guard let chat = chatData(apiId: row.chat) else { continue }
            if chatItemKnown(chat, msgId: row.msg) { continue }
            // Tombstones need the original item to attach to; a desktop does not send history
            // today, and creating a text row from one would resurrect a recalled message.
            if row.del != nil { continue }
            // Never let an old history row replace a newer chat-list preview.
            if let previewTs = chat.chatItems.first?.meta.itemTs,
               row.ts < Int64(previewTs.timeIntervalSince1970 * 1000) { continue }
            let sent = row.dir == "snd"
            let direction: CIDirection
            switch chat.chatInfo {
            case .direct:
                direction = sent ? .directSnd : .directRcv
            case let .group(groupInfo, _):
                if groupInfo.isChannel {
                    direction = sent ? .groupSnd : .channelRcv
                } else if sent {
                    direction = .groupSnd
                } else {
                    continue
                }
            default:
                continue
            }
            markAppliedRemote(apiId: row.chat, msgId: row.msg, kind: .message)
            insertChatItem(chat.chatInfo, direction: direction, msgId: row.msg, tsMs: row.ts, text: row.text, sent: sent)
            applied += 1
        }
        return "history snapshot imported \(applied) rows"
    }

    // MARK: Model helpers

    @MainActor
    private static func chatData(apiId: Int64) -> Chat? {
        ChatModel.shared.chats.first { $0.chatInfo.apiId == apiId }
    }

    @MainActor
    private static func insertChatItem(_ info: ChatInfo, direction: CIDirection, msgId: Int64, tsMs: Int64, text: String, sent: Bool) {
        let status: CIStatus = sent ? .sndSent(sndProgress: .complete) : .rcvRead
        let meta = CIMeta.getSample(msgId, Date(timeIntervalSince1970: Double(tsMs) / 1000), text, status, deletable: false, editable: false)
        let item = ChatItem(
            chatDir: direction,
            meta: meta,
            content: sent ? .sndMsgContent(msgContent: .text(text)) : .rcvMsgContent(msgContent: .text(text))
        )
        ChatModel.shared.addChatItem(info, item)
    }

    @MainActor
    private static func chatItemKnown(_ chat: Chat, msgId: Int64) -> Bool {
        if chat.chatItems.contains(where: { $0.id == msgId }) { return true }
        let model = ChatModel.shared
        if model.chatId == chat.chatInfo.id {
            return model.im.reversedChatItems.contains(where: { $0.id == msgId })
        }
        return false
    }

    @MainActor
    private static func findItem(_ chat: Chat, msgId: Int64) -> ChatItem? {
        let model = ChatModel.shared
        if model.chatId == chat.chatInfo.id,
           let item = model.im.reversedChatItems.first(where: { $0.id == msgId }) {
            return item
        }
        return chat.chatItems.first(where: { $0.id == msgId })
    }

    @MainActor private static var memberCache: [Int64: [GroupMember]] = [:]

    @MainActor
    private static func resolveMember(groupInfo: GroupInfo, memberId: String) async -> GroupMember? {
        if let cached = memberCache[groupInfo.groupId]?.first(where: { $0.memberId == memberId }) {
            return cached
        }
        let members = await apiListMembers(groupInfo.groupId)
        if !members.isEmpty { memberCache[groupInfo.groupId] = members }
        return members.first { $0.memberId == memberId }
    }

    private static func nowMs() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
}

// MARK: - Entitlement snapshot

/// What the linked desktop mirrors about this phone's paid state: the badge phase, the tier it
/// rides on, its expiry, how many whole days it has left, and the compute-credits balance. Sealed
/// under the pairing token exactly like the history snapshot — none of it travels as plaintext.
struct PopopxEntitlementSnapshot: Codable, Equatable, Sendable {
    let phase: String
    let tier: String
    let expiresAtMs: Int64
    /// Whole badge days left, rounded up (12 h left reads as 1). Dormant carries 0, never a
    /// countdown. `expiresAtMs` is the instant; this is the number the desktop renders.
    let remainingDays: Int
    let creditsBalance: Int
    let updatedAtMs: Int64
}

extension PopopxDeviceSyncOps {
    /// The wire's four state fields, derived from the one phase source of truth. Dormant carries no
    /// tier and no expiry (0 is "no deadline", never 1970 — the desktop must not render a countdown
    /// from it); trial/active carry the expiry of the phase and the badge period they ride on.
    static func entitlementFields(
        for phase: PopopxBadgePhase, tier: PopopxNodeBadgePeriod?
    ) -> (phase: String, tier: String, expiresAtMs: Int64) {
        switch phase {
        case .dormant:
            return ("dormant", "", 0)
        case let .trial(expiresAt):
            return ("trial", tier?.rawValue ?? "", msOf(expiresAt))
        case let .active(_, expiresAt):
            return ("active", tier?.rawValue ?? "", msOf(expiresAt))
        }
    }

    /// Rounding, not truncation: phase expiries round-trip through `Date(ms/1000)`, and a truncating
    /// conversion can land one millisecond short of the stored instant.
    private static func msOf(_ date: Date) -> Int64 {
        Int64((date.timeIntervalSince1970 * 1000).rounded())
    }

    /// Whole days until `untilMs`, rounded up so any live remainder still reads as a day;
    /// 0 when the deadline is absent (dormant's `0`) or already past.
    static func remainingDays(untilMs: Int64, nowMs: Int64) -> Int {
        guard untilMs > nowMs else { return 0 }
        return Int((untilMs - nowMs + 86_399_999) / 86_400_000)
    }

    /// The change detector the mirror tick compares: every field that can move without the user
    /// touching the link. `updatedAtMs` is deliberately absent — it changes on every snapshot.
    static func entitlementSignature(_ snapshot: PopopxEntitlementSnapshot) -> String {
        "\(snapshot.phase)|\(snapshot.tier)|\(snapshot.expiresAtMs)|\(snapshot.remainingDays)|\(snapshot.creditsBalance)"
    }

    /// Seals one snapshot under the pairing token (AES-GCM, `SHA-256(token)` key, `ciphertext||tag`
    /// plus the 12-byte nonce beside it — the Kotlin layout). Same envelope shape as the history
    /// snapshot: `alg` / `iv` / `data`, everything else inside the ciphertext.
    static func entitlementEnvelope(_ snapshot: PopopxEntitlementSnapshot, token: String) -> PopopxSyncEnvelope? {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        guard let plain = try? encoder.encode(snapshot),
              let sealed = PopopxSyncCrypto.sealSnapshot(plain, token: token)
        else { return nil }
        return PopopxSyncEnvelope(kind: .entitlementSnapshot, id: "ent-\(snapshot.updatedAtMs)", payload: [
            ("alg", "AES-GCM"),
            ("iv", sealed.iv.popopxBase64URL),
            ("data", sealed.data.popopxBase64URL),
        ])
    }

    /// The live state: badge phase (subscription priority already folded in), the period the
    /// entitlement rides on, and the credits wallet. Reads only published values, so the desktop
    /// always sees what this phone displays.
    @MainActor
    static func currentEntitlementSnapshot(nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) -> PopopxEntitlementSnapshot {
        let badge = PopopxBadgeManager.shared
        PopopxCreditsManager.shared.loadIfNeeded()
        let tier: PopopxNodeBadgePeriod?
        switch badge.phase {
        case .dormant:
            tier = nil
        case .trial:
            tier = badge.record?.period
        case .active:
            // A valid subscription outranks the record (the phase priority already says so); the
            // tier must come from the same source that decided the phase.
            tier = badge.subscriptionEntitlement?.period ?? badge.record?.period
        }
        let fields = entitlementFields(for: badge.phase, tier: tier)
        return PopopxEntitlementSnapshot(
            phase: fields.phase,
            tier: fields.tier,
            expiresAtMs: fields.expiresAtMs,
            remainingDays: remainingDays(untilMs: fields.expiresAtMs, nowMs: nowMs),
            creditsBalance: PopopxCreditsManager.shared.balance,
            updatedAtMs: nowMs
        )
    }

    @MainActor
    static func currentEntitlementSignature() -> String {
        entitlementSignature(currentEntitlementSnapshot())
    }
}

// MARK: - Profile snapshot

/// The phone's identity, in exactly the four keys the Mac's `PhoneProfileSnapshot.fromPayload`
/// reads. `displayName` must be non-blank or the Mac rejects the frame; the rest are optional
/// and simply absent when empty.
struct PopopxProfileSnapshot: Codable, Equatable, Sendable {
    let displayName: String
    let fullName: String
    let shortDescr: String?
    let image: String?
}

extension PopopxDeviceSyncOps {
    private static func trimmedOrNil(_ text: String?) -> String? {
        guard let trimmed = text?.trimmingCharacters(in: .whitespacesAndNewlines), !trimmed.isEmpty else { return nil }
        return trimmed
    }

    static func profileSnapshot(from profile: LocalProfile) -> PopopxProfileSnapshot? {
        guard let name = trimmedOrNil(profile.displayName) else { return nil }
        return PopopxProfileSnapshot(
            displayName: name,
            fullName: profile.fullName,
            shortDescr: trimmedOrNil(profile.shortDescr),
            image: trimmedOrNil(profile.image)
        )
    }

    @MainActor
    static func currentProfileSnapshot() -> PopopxProfileSnapshot? {
        ChatModel.shared.currentUser.flatMap { profileSnapshot(from: $0.profile) }
    }

    /// Plaintext by contract: the Mac applies PROFILE_SNAPSHOT on the phase-one live path and
    /// reads `displayName`/`fullName`/`shortDescr`/`image` from the payload map directly.
    static func profileEnvelope(_ snapshot: PopopxProfileSnapshot) -> PopopxSyncEnvelope {
        var payload: [(key: String, value: String)] = [
            ("displayName", snapshot.displayName),
            ("fullName", snapshot.fullName),
        ]
        if let shortDescr = snapshot.shortDescr { payload.append(("shortDescr", shortDescr)) }
        if let image = snapshot.image { payload.append(("image", image)) }
        return PopopxSyncEnvelope(kind: .profileSnapshot, id: "profile-\(Int64(Date().timeIntervalSince1970 * 1000))", payload: payload)
    }

    static func profileSignature(_ snapshot: PopopxProfileSnapshot) -> String {
        "\(snapshot.displayName)|\(snapshot.fullName)|\(snapshot.shortDescr ?? "")|\(snapshot.image ?? "")"
    }
}

// MARK: - Gift cards snapshot

/// The voucher wallet as the desktop mirrors it: one record per voucher this phone minted —
/// badge gifts and compute-credit gift cards alike — with its lifecycle state and the two
/// timestamps the vault keeps. The Apple-receipt digest, redemption-code digest and grant
/// envelope stay on the phone; the desktop needs holdings, not the material behind them.
struct PopopxGiftCardRecord: Codable, Equatable, Sendable {
    let id: String
    /// `badge` or `credits`.
    let kind: String
    /// `unused` / `redeemed` / `consumed`.
    let state: String
    let period: String?
    let credits: Int?
    let mintedAtMs: Int64
    let redeemedAtMs: Int64?
}

struct PopopxGiftCardsSnapshot: Codable, Equatable, Sendable {
    let vouchers: [PopopxGiftCardRecord]
    /// The newest mint/redemption instant across the wallet; 0 for an empty wallet.
    let watermarkMs: Int64
    let updatedAtMs: Int64
}

extension PopopxDeviceSyncOps {
    static func giftCardsSnapshot(vouchers: [PopopxNodeVoucher], nowMs: Int64) -> PopopxGiftCardsSnapshot {
        let records = vouchers
            .sorted { $0.mintedAtMs > $1.mintedAtMs }
            .map { (v: PopopxNodeVoucher) in
                PopopxGiftCardRecord(
                    id: v.voucherId,
                    kind: v.isCreditVoucher ? "credits" : "badge",
                    state: v.state.rawValue,
                    period: v.period?.rawValue,
                    credits: v.creditsAmount,
                    mintedAtMs: v.mintedAtMs,
                    redeemedAtMs: v.redeemedAtMs
                )
            }
        let watermark = records.reduce(Int64(0)) { max($0, $1.mintedAtMs, $1.redeemedAtMs ?? 0) }
        return PopopxGiftCardsSnapshot(vouchers: records, watermarkMs: watermark, updatedAtMs: nowMs)
    }

    @MainActor
    static func currentGiftCardsSnapshot(nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) async -> PopopxGiftCardsSnapshot {
        let vouchers = await PopopxP2PVoucherVault.shared.vouchers()
        return giftCardsSnapshot(vouchers: vouchers, nowMs: nowMs)
    }

    static func giftCardsSignature(_ snapshot: PopopxGiftCardsSnapshot) -> String {
        let rows = snapshot.vouchers.map { "\($0.id)|\($0.state)|\($0.mintedAtMs)|\($0.redeemedAtMs ?? 0)" }
        return rows.joined(separator: ",") + "|wm\(snapshot.watermarkMs)"
    }

    /// Sealed under the pairing token, same `alg`/`iv`/`data` envelope shape as the entitlement
    /// and history snapshots — holdings never travel as plaintext on the LAN.
    static func giftCardsEnvelope(_ snapshot: PopopxGiftCardsSnapshot, token: String) -> PopopxSyncEnvelope? {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        guard let plain = try? encoder.encode(snapshot),
              let sealed = PopopxSyncCrypto.sealSnapshot(plain, token: token)
        else { return nil }
        return PopopxSyncEnvelope(kind: .giftCardsSnapshot, id: "gift-\(snapshot.updatedAtMs)", payload: [
            ("alg", "AES-GCM"),
            ("iv", sealed.iv.popopxBase64URL),
            ("data", sealed.data.popopxBase64URL),
        ])
    }
}
