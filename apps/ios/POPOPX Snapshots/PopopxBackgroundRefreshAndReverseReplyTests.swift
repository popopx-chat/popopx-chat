//
//  PopopxBackgroundRefreshAndReverseReplyTests.swift
//  POPOPX Snapshot
//
//  Pins the 3-phone blind-relay round fixes (report 2026-12-22): a background refresh that fires
//  before the chat controller exists must skip instead of trapping in `getChatCtrl()`, and a friend
//  chat replying to a bridged message has no local relay contact so it must ride the anonymous
//  return link named by the reply beacon.
//

import XCTest
@testable import POPOPXChat
import PopopxMeshKit
@testable import POPOPX

final class PopopxBackgroundRefreshAndReverseReplyTests: XCTestCase {
    func testResolveChatCtrlPrefersExplicitAndFallsBackToLive() {
        let first = UnsafeMutableRawPointer(bitPattern: 0x1001)!
        let second = UnsafeMutableRawPointer(bitPattern: 0x1002)!
        XCTAssertNil(resolveChatCtrl(nil, live: nil), "no controller anywhere must resolve to nil instead of trapping")
        XCTAssertEqual(resolveChatCtrl(nil, live: second), second)
        XCTAssertEqual(resolveChatCtrl(first, live: nil), first)
        XCTAssertEqual(resolveChatCtrl(first, live: second), first)
    }

    func testBackgroundRefreshRequiresBootedChatController() {
        XCTAssertFalse(BGManager.canStartBackgroundRefresh(chatInitialized: false, hasController: false))
        XCTAssertFalse(
            BGManager.canStartBackgroundRefresh(chatInitialized: true, hasController: false),
            "a cold-launch background task before chatMigrateInit must be skipped, never crash"
        )
        XCTAssertFalse(BGManager.canStartBackgroundRefresh(chatInitialized: false, hasController: true))
        XCTAssertTrue(BGManager.canStartBackgroundRefresh(chatInitialized: true, hasController: true))
    }

    func testReverseReplyRouteTakesOnlyTheHeaderResolvedOwnerNeverTheDeliveringRelay() {
        XCTAssertNil(
            PopopxReverseReplyRoute.localContactId(incomingRelay: nil, resolved: nil),
            "a friend chat has no local relay contact and must use the beacon's anonymous return link"
        )
        XCTAssertNil(
            PopopxReverseReplyRoute.localContactId(incomingRelay: 42, resolved: nil),
            "the relay contact that delivered the carrier may not own the beacon: the sealed reply must ride the anonymous return link"
        )
        XCTAssertEqual(PopopxReverseReplyRoute.localContactId(incomingRelay: nil, resolved: 43), 43)
        XCTAssertEqual(
            PopopxReverseReplyRoute.localContactId(incomingRelay: 42, resolved: 43),
            43,
            "the header-resolved owner wins over the delivering relay"
        )
        XCTAssertNil(PopopxReverseReplyRoute.localContactId(incomingRelay: 0, resolved: nil))
        XCTAssertNil(PopopxReverseReplyRoute.localContactId(incomingRelay: 42, resolved: 0))
        XCTAssertNil(PopopxReverseReplyRoute.localContactId(incomingRelay: nil, resolved: -1))
    }

    func testRelaySentLedgerNotificationNameAndDelivery() {
        XCTAssertEqual(
            Notification.Name.popopxRelaySentLedgerChanged.rawValue,
            "chat.popopx.relaySentLedgerChanged"
        )
        let fired = expectation(forNotification: .popopxRelaySentLedgerChanged, object: nil, handler: nil)
        DispatchQueue.main.async {
            NotificationCenter.default.post(name: .popopxRelaySentLedgerChanged, object: nil)
        }
        wait(for: [fired], timeout: 1)
    }

    @MainActor
    func testRelaySentLedgerPromotesFailedBubbleToSingleTick() {
        let ledger = PopopxMeshRelaySentLedger()
        let markedId = "wire-fix4-\(UUID().uuidString)"
        let unmarkedId = "wire-fix4-\(UUID().uuidString)"
        defer { ledger.remove(messageId: markedId) }

        func failedItem(sharedId: String) -> ChatItem {
            var meta = CIMeta.getSample(
                9_004,
                Date(timeIntervalSince1970: 1_800_000_000),
                "reply",
                .sndError(agentError: .expired)
            )
            meta.itemSharedMsgId = sharedId
            return ChatItem(
                chatDir: .directSnd,
                meta: meta,
                content: .sndMsgContent(msgContent: .text("reply"))
            )
        }

        let markedItem = failedItem(sharedId: markedId)
        let unmarkedItem = failedItem(sharedId: unmarkedId)
        XCTAssertEqual(PopopxBubbleMount.receipt(of: markedItem), .failed(nil))
        XCTAssertFalse(ledger.contains(messageId: markedId))

        XCTAssertTrue(ledger.mark(messageId: markedId))
        XCTAssertEqual(
            PopopxBubbleMount.receipt(of: markedItem),
            .delivered,
            "a relay-sent reply whose core normal-send leg flipped to error must show single-tick sent"
        )
        XCTAssertEqual(PopopxBubbleMount.receipt(of: unmarkedItem), .failed(nil))
    }

    // MARK: - Round-7: optimistic single tick for the anonymous relay reply

    @MainActor
    func testOptimisticRelayMarkPromotesBubbleToSingleTickAndRevertsOnFailure() {
        let ledger = PopopxMeshRelaySentLedger()
        let messageId = "wire-r7-\(UUID().uuidString)"
        defer { ledger.remove(messageId: messageId) }

        var meta = CIMeta.getSample(9_005, Date(timeIntervalSince1970: 1_800_000_000), "reply", .sndNew)
        meta.itemSharedMsgId = messageId
        let sending = ChatItem(
            chatDir: .directSnd,
            meta: meta,
            content: .sndMsgContent(msgContent: .text("reply"))
        )
        XCTAssertEqual(PopopxBubbleMount.receipt(of: sending), .inFlight)
        XCTAssertFalse(ledger.contains(messageId: messageId))

        let optimistic = PopopxReverseReplyOptimisticMark.advance(messageId: messageId)
        XCTAssertTrue(optimistic.marked)
        XCTAssertTrue(ledger.contains(messageId: messageId))
        XCTAssertEqual(
            PopopxBubbleMount.receipt(of: sending),
            .delivered,
            "the enqueue-time mark draws single-tick sent while the core row is still sndNew"
        )

        XCTAssertTrue(optimistic.revert())
        XCTAssertFalse(ledger.contains(messageId: messageId))
        XCTAssertEqual(
            PopopxBubbleMount.receipt(of: sending),
            .inFlight,
            "a failed background delivery reverts the tick"
        )
    }

    @MainActor
    func testOptimisticRelayMarkCoversQueuedAndPartialButLeavesReadAndInbound() {
        let ledger = PopopxMeshRelaySentLedger()
        let messageId = "wire-r7-\(UUID().uuidString)"
        defer { ledger.remove(messageId: messageId) }

        func bubble(_ status: CIStatus, dir: CIDirection) -> ChatItem {
            var meta = CIMeta.getSample(9_006, Date(timeIntervalSince1970: 1_800_000_000), "reply", status)
            meta.itemSharedMsgId = messageId
            return ChatItem(
                chatDir: dir,
                meta: meta,
                content: dir.sent
                    ? .sndMsgContent(msgContent: .text("reply"))
                    : .rcvMsgContent(msgContent: .text("reply"))
            )
        }

        let queued = bubble(.sndQueued, dir: .directSnd)
        let partial = bubble(.sndSent(sndProgress: .partial), dir: .directSnd)
        let read = bubble(.sndRcvd(msgRcptStatus: .ok, sndProgress: .complete), dir: .directSnd)
        let inbound = bubble(.rcvNew, dir: .directRcv)
        XCTAssertEqual(PopopxBubbleMount.receipt(of: queued), .queued)
        XCTAssertEqual(PopopxBubbleMount.receipt(of: partial), .inFlight)
        XCTAssertEqual(PopopxBubbleMount.receipt(of: read), .read)
        XCTAssertEqual(PopopxBubbleMount.receipt(of: inbound), .received)

        let optimistic = PopopxReverseReplyOptimisticMark.advance(messageId: messageId)
        XCTAssertTrue(optimistic.marked)
        XCTAssertEqual(PopopxBubbleMount.receipt(of: queued), .delivered)
        XCTAssertEqual(PopopxBubbleMount.receipt(of: partial), .delivered)
        XCTAssertEqual(PopopxBubbleMount.receipt(of: read), .read, "a far-end receipt stays double tick")
        XCTAssertEqual(PopopxBubbleMount.receipt(of: inbound), .received, "inbound rows are never advanced")
        XCTAssertTrue(optimistic.revert())
    }

    @MainActor
    func testOptimisticRelayMarkLeavesAnEarlierMarkAloneAndIgnoresBlankIds() {
        let ledger = PopopxMeshRelaySentLedger()
        let messageId = "wire-r7-\(UUID().uuidString)"
        defer { ledger.remove(messageId: messageId) }

        XCTAssertTrue(ledger.mark(messageId: messageId))
        let repeated = PopopxReverseReplyOptimisticMark.advance(messageId: messageId)
        XCTAssertFalse(repeated.marked, "an id already in the ledger is not marked twice")
        XCTAssertFalse(repeated.revert(), "a failed repeat never rolls back the earlier success")
        XCTAssertTrue(ledger.contains(messageId: messageId))

        let blank = PopopxReverseReplyOptimisticMark.advance(messageId: "  \n")
        XCTAssertFalse(blank.marked)
        XCTAssertFalse(blank.revert())
    }

    // MARK: - Round-6 fixes (ROUND5_REPORT §9)

    func testRelayDirectSendTransientClassification() {
        XCTAssertTrue(PopopxRelayDirectSend.isTransient(.error(errorType: .contactNotReady(contact: .sampleData))))
        XCTAssertTrue(PopopxRelayDirectSend.isTransient(.error(errorType: .contactNotActive(contact: .sampleData))))
        XCTAssertTrue(PopopxRelayDirectSend.isTransient(.error(errorType: .contactDisabled(contact: .sampleData))))
        XCTAssertTrue(PopopxRelayDirectSend.isTransient(.errorStore(storeError: .contactNotFound(contactId: 1))))
        XCTAssertTrue(PopopxRelayDirectSend.isTransient(.errorStore(storeError: .contactNotReady(contactName: "alice"))))
        XCTAssertTrue(PopopxRelayDirectSend.isTransient(.errorStore(storeError: .contactRequestNotFound(contactRequestId: 1))))
        XCTAssertTrue(PopopxRelayDirectSend.isTransient(.errorStore(storeError: .pendingConnectionNotFound(connId: 1))))
        XCTAssertTrue(PopopxRelayDirectSend.isTransient(.invalidJSON(json: nil)))
        XCTAssertTrue(PopopxRelayDirectSend.isTransient(.unexpectedResult(type: "x")))
        XCTAssertFalse(PopopxRelayDirectSend.isTransient(.error(errorType: .commandError(message: "no"))))
        XCTAssertFalse(PopopxRelayDirectSend.isTransient(.errorAgent(agentError: .INACTIVE)))
    }

    func testRelayDirectSendRetriesTransientErrorsAndAcceptsAnyResult() async {
        var sendCalls = 0
        var readyCalls = 0
        let outcome = await PopopxRelayDirectSend.sendText(
            "carrier",
            contactId: 5,
            logPrefix: "TEST",
            retryDelaysMs: [0, 0, 0],
            ensureChat: { _ in true },
            ensureSendReady: { _ in
                readyCalls += 1
                return true
            },
            sendOnce: { _, _ in
                sendCalls += 1
                if sendCalls < 3 {
                    return .error(.error(errorType: .contactNotReady(contact: .sampleData)))
                }
                // A non-`.newChatItems` result still confirms delivery (no item ids to clean up).
                return .result(.chatMsgContent(
                    user: UserRef(userId: 1, localDisplayName: "alice"),
                    msgContent: .text("ok")
                ))
            }
        )
        XCTAssertEqual(sendCalls, 3, "transient contactNotReady is retried")
        XCTAssertEqual(readyCalls, 3)
        XCTAssertEqual(outcome?.sentItemIds, [])
        XCTAssertEqual(outcome?.responseType, "chatMsgContent")
    }

    func testRelayDirectSendFailsFastOnHardErrorAndRecoversFromMissingChat() async {
        var hardCalls = 0
        let hard = await PopopxRelayDirectSend.sendText(
            "carrier",
            contactId: 5,
            logPrefix: "TEST",
            retryDelaysMs: [0, 0, 0],
            ensureChat: { _ in true },
            ensureSendReady: { _ in true },
            sendOnce: { _, _ in
                hardCalls += 1
                return .error(.error(errorType: .commandError(message: "no")))
            }
        )
        XCTAssertNil(hard)
        XCTAssertEqual(hardCalls, 1, "a non-transient error is not retried")

        var chatCalls = 0
        var sendCalls = 0
        let recovered = await PopopxRelayDirectSend.sendText(
            "carrier",
            contactId: 5,
            logPrefix: "TEST",
            retryDelaysMs: [0, 0, 0],
            ensureChat: { _ in
                chatCalls += 1
                return chatCalls >= 2
            },
            ensureSendReady: { _ in true },
            sendOnce: { _, _ in
                sendCalls += 1
                return .result(.chatMsgContent(
                    user: UserRef(userId: 1, localDisplayName: "alice"),
                    msgContent: .text("ok")
                ))
            }
        )
        XCTAssertNotNil(recovered, "chat_not_found is transient and recovers on the next attempt")
        XCTAssertEqual(chatCalls, 2)
        XCTAssertEqual(sendCalls, 1)

        var exhaustedCalls = 0
        let exhausted = await PopopxRelayDirectSend.sendText(
            "carrier",
            contactId: 5,
            logPrefix: "TEST",
            retryDelaysMs: [0, 0],
            ensureChat: { _ in true },
            ensureSendReady: { _ in true },
            sendOnce: { _, _ in
                exhaustedCalls += 1
                return .invalid(type: "x", json: Data())
            }
        )
        XCTAssertNil(exhausted)
        XCTAssertEqual(exhaustedCalls, 3, "invalid responses are retried and give up after the budget")
    }

    func testRelayMarkedContactAndMintedConnectionAreHiddenByTheListGate() {
        let contacts = PopopxMeshRelayContactsStore()
        let connections = PopopxMeshRelayConnectionsStore()
        let contactId: Int64 = 9_876_501
        let connId: Int64 = 9_876_502
        defer {
            contacts.remove(contactId: contactId)
            connections.remove(connectionId: connId)
        }

        var contact = Contact.sampleData
        contact.contactId = contactId
        contact.activeConn = nil
        let direct = ChatInfo.direct(contact: contact)
        XCTAssertFalse(PopopxSystemChatFilter.hides(direct, refs: []), "control: plain contact visible")

        var pcc = PendingContactConnection.getSampleData(.requested, viaContactUri: false)
        pcc.pccConnId = connId
        let connection = ChatInfo.contactConnection(contactConnection: pcc)
        XCTAssertFalse(PopopxSystemChatFilter.hides(connection, refs: []), "control: plain pending connection visible")

        XCTAssertTrue(contacts.mark(contactId: contactId))
        XCTAssertTrue(connections.mark(connectionId: connId))
        XCTAssertTrue(PopopxSystemChatFilter.hides(direct, refs: []), "marked relay contact stays hidden")
        XCTAssertTrue(PopopxSystemChatFilter.hides(connection, refs: []), "marked minted connection stays hidden")

        // A fresh instance (cold launch) reads the same mask from disk.
        XCTAssertTrue(PopopxMeshRelayContactsStore().isRelayContact(contactId))
        XCTAssertTrue(PopopxMeshRelayConnectionsStore().isRelayConnection(connId))

        var other = Contact.sampleData
        other.contactId = contactId + 1
        other.activeConn = nil
        XCTAssertFalse(PopopxSystemChatFilter.hides(.direct(contact: other), refs: []))

        contacts.remove(contactId: contactId)
        connections.remove(connectionId: connId)
        XCTAssertFalse(PopopxSystemChatFilter.hides(direct, refs: []))
        XCTAssertFalse(PopopxSystemChatFilter.hides(connection, refs: []))
    }

    func testRelayLegContactOnMintedConnectionIsHiddenBeforeAnyDurableMark() {
        let contacts = PopopxMeshRelayContactsStore()
        let connections = PopopxMeshRelayConnectionsStore()
        let contactId: Int64 = 9_876_511
        let connId: Int64 = 9_876_512
        defer {
            contacts.remove(contactId: contactId)
            connections.remove(connectionId: connId)
        }

        var conn = Connection.sampleData
        conn.connId = connId
        // A one-time return-link connection is incognito: the direct contact built on it is an
        // anonymous relay leg by construction.
        conn.customUserProfileId = 1
        var leg = Contact.sampleData
        leg.contactId = contactId
        leg.activeConn = conn
        let direct = ChatInfo.direct(contact: leg)
        XCTAssertFalse(contacts.isRelayContact(contactId))
        XCTAssertFalse(PopopxSystemChatFilter.hides(direct, refs: []), "control: a plain contact on its own connection is visible")

        // The connection was minted for a one-time return link: the direct row built on it is a
        // relay leg by construction, even before any contact-level mark exists (legacy residue).
        XCTAssertTrue(connections.mark(connectionId: connId))
        XCTAssertTrue(PopopxSystemChatFilter.hides(direct, refs: []), "a direct contact on a minted relay connection is hidden")
        var other = leg
        other.contactId = contactId + 1
        other.activeConn = nil
        XCTAssertFalse(PopopxSystemChatFilter.hides(.direct(contact: other), refs: []), "the rule is scoped to the minted connection id")

        connections.remove(connectionId: connId)
        XCTAssertFalse(PopopxSystemChatFilter.hides(direct, refs: []))
    }

    // MARK: - F5: established friend chats are never hidden by relay marks

    func testEstablishedFriendChatStaysVisibleDespiteRelayMarks() {
        let contacts = PopopxMeshRelayContactsStore()
        let connections = PopopxMeshRelayConnectionsStore()
        let contactId: Int64 = 9_876_521
        let connId: Int64 = 9_876_522
        defer {
            contacts.remove(contactId: contactId)
            connections.remove(connectionId: connId)
        }

        var conn = Connection.sampleData
        conn.connId = connId
        var friend = Contact.sampleData
        friend.contactId = contactId
        friend.activeConn = conn
        let friendChat = ChatInfo.direct(contact: friend)
        XCTAssertTrue(PopopxSystemChatFilter.isEstablishedFriendContact(friend))
        XCTAssertFalse(PopopxSystemChatFilter.hides(friendChat, refs: []), "control: plain friend chat visible")

        // Every relay marker names the friend's contact/connection: neither may hide the chat.
        XCTAssertTrue(contacts.mark(contactId: contactId))
        XCTAssertTrue(connections.mark(connectionId: connId))
        XCTAssertFalse(
            PopopxSystemChatFilter.hides(friendChat, refs: []),
            "F5: a stale relay mark must not hide an established friend chat"
        )
        XCTAssertFalse(
            PopopxSystemChatFilter.hides(friendChat, refs: []),
            "F5: a relay connection marker must not hide an established friend chat"
        )

        // Controls: anonymous relay legs stay hideable — an incognito connection...
        var incognitoConn = Connection.sampleData
        incognitoConn.customUserProfileId = 7
        var leg = Contact.sampleData
        leg.contactId = contactId + 10
        leg.activeConn = incognitoConn
        XCTAssertFalse(PopopxSystemChatFilter.isEstablishedFriendContact(leg), "incognito connection is not a friend")
        XCTAssertTrue(contacts.mark(contactId: leg.contactId))
        XCTAssertTrue(PopopxSystemChatFilter.hides(.direct(contact: leg), refs: []), "a marked incognito relay leg stays hidden")
        contacts.remove(contactId: leg.contactId)

        // ...and connection-less residue (co-born request sibling / prepared transport contact)...
        var residue = Contact.sampleData
        residue.contactId = contactId + 20
        residue.activeConn = nil
        XCTAssertFalse(PopopxSystemChatFilter.isEstablishedFriendContact(residue), "no connection is not a friend")
        XCTAssertTrue(contacts.mark(contactId: residue.contactId))
        XCTAssertTrue(PopopxSystemChatFilter.hides(.direct(contact: residue), refs: []), "a marked connection-less residue stays hidden")
        contacts.remove(contactId: residue.contactId)
    }

    func testSkipRelayMarkForEstablishedFriendHealsStaleMarkOnlyForFriends() {
        let contacts = PopopxMeshRelayContactsStore()
        let friendId: Int64 = 9_876_531
        let legId: Int64 = 9_876_532
        defer {
            contacts.remove(contactId: friendId)
            contacts.remove(contactId: legId)
        }

        var friend = Contact.sampleData
        friend.contactId = friendId
        friend.activeConn = Connection.sampleData
        XCTAssertTrue(
            PopopxMeshBridgeProductionDelivery.skipRelayMarkForEstablishedFriend(contact: friend, trigger: "test"),
            "a friend skips the relay mark"
        )
        XCTAssertFalse(contacts.isRelayContact(friendId))

        // A stale mark written by an earlier build is healed.
        XCTAssertTrue(contacts.mark(contactId: friendId))
        XCTAssertTrue(PopopxMeshBridgeProductionDelivery.skipRelayMarkForEstablishedFriend(contact: friend, trigger: "test"))
        XCTAssertFalse(contacts.isRelayContact(friendId), "the stale mark on a friend is removed")

        // An incognito relay leg is not exempt and keeps its mark.
        var conn = Connection.sampleData
        conn.customUserProfileId = 3
        var leg = Contact.sampleData
        leg.contactId = legId
        leg.activeConn = conn
        XCTAssertFalse(PopopxMeshBridgeProductionDelivery.skipRelayMarkForEstablishedFriend(contact: leg, trigger: "test"))
        XCTAssertTrue(contacts.mark(contactId: legId))
        XCTAssertFalse(PopopxMeshBridgeProductionDelivery.skipRelayMarkForEstablishedFriend(contact: leg, trigger: "test"))
        XCTAssertTrue(contacts.isRelayContact(legId), "the relay leg keeps its mark")
        contacts.remove(contactId: legId)

        // Connection-less residue is not exempt either.
        var residue = Contact.sampleData
        residue.contactId = legId
        residue.activeConn = nil
        XCTAssertFalse(PopopxMeshBridgeProductionDelivery.skipRelayMarkForEstablishedFriend(contact: residue, trigger: "test"))
    }

    func testDirectInboundDedupGateLeavesSlotFreeWhenNoBoundContact() async {
        let ledger = PopopxSharedMessageDeduplicator.inMemory()
        let droppedId = "f3-direct-no-bound-contact"

        // F3: the direct BLE frame resolved no bound contact, so validation dropped it before the
        // shared dedup claim: the id must stay out of the ledger.
        let verdict = await PopopxDirectInboundDedupGate.claim(
            messageId: droppedId,
            boundContactId: nil,
            ledger: ledger
        )
        XCTAssertEqual(verdict, .droppedUnbound)
        let claimedAfterDrop = await ledger.contains(id: droppedId)
        XCTAssertFalse(claimedAfterDrop, "a no_bound_contact drop must not claim the dedup slot")

        // The SMP bridge copy of the same message arrives later and claims the slot normally.
        let bridgeClaim = await ledger.claim(id: droppedId)
        XCTAssertTrue(bridgeClaim, "the bridge copy must still claim the id and render")

        // A zero contact id is the same unbound case.
        let zeroVerdict = await PopopxDirectInboundDedupGate.claim(
            messageId: "f3-direct-zero-contact",
            boundContactId: 0,
            ledger: ledger
        )
        XCTAssertEqual(zeroVerdict, .droppedUnbound)

        // Control: a validated direct frame claims its own id once; a retransmit is a duplicate,
        // and the later bridge copy of that id is intercepted.
        let boundId = "f3-direct-bound"
        let accepted = await PopopxDirectInboundDedupGate.claim(
            messageId: boundId,
            boundContactId: 42,
            ledger: ledger
        )
        XCTAssertEqual(accepted, .claimed)
        let storedAfterClaim = await ledger.contains(id: boundId)
        XCTAssertTrue(storedAfterClaim)
        let retransmit = await PopopxDirectInboundDedupGate.claim(
            messageId: boundId,
            boundContactId: 42,
            ledger: ledger
        )
        XCTAssertEqual(retransmit, .duplicate)
        let laterBridgeCopy = await ledger.claim(id: boundId)
        XCTAssertFalse(laterBridgeCopy, "the bridge copy is intercepted once a direct frame claimed the id")
        let count = await ledger.count()
        XCTAssertEqual(count, 2)
    }

    func testRelaySiblingHygieneRecognisesCoBornTransportSibling() {
        func contact(_ id: Int64, requestId: Int64?) -> Contact {
            var c = Contact.sampleData
            c.contactId = id
            c.activeConn = nil
            c.contactRequestId = requestId
            c.preparedContact = nil
            c.viaGroup = nil
            c.groupDirectInv = nil
            c.contactGroupMemberId = nil
            c.profile.contactLink = nil
            return c
        }
        let ts = Date(timeIntervalSince1970: 1_800_000_000)
        func transportItem(_ id: Int64) -> ChatItem {
            ChatItem(
                chatDir: .directRcv,
                meta: CIMeta.getSample(id, ts, "", .rcvRead),
                content: .rcvChatFeature(
                    feature: .calls,
                    enabled: FeatureEnabled(forUser: true, forContact: true),
                    param: nil
                )
            )
        }
        let relay = contact(40, requestId: 7)
        let sibling = contact(41, requestId: 6)
        let transportItems = [transportItem(1), transportItem(2)]
        XCTAssertTrue(PopopxRelaySiblingHygiene.isCoBornTransportSibling(sibling, chatItems: transportItems, of: relay))
        // The core allocates a small contiguous request-id block for the one incoming connection and
        // the transport row can sit at either end of it: both neighbours within the block are siblings.
        XCTAssertTrue(PopopxRelaySiblingHygiene.isCoBornTransportSibling(contact(42, requestId: 8), chatItems: transportItems, of: relay))
        XCTAssertTrue(PopopxRelaySiblingHygiene.isCoBornTransportSibling(contact(43, requestId: 9), chatItems: transportItems, of: relay))
        XCTAssertTrue(PopopxRelaySiblingHygiene.isTransportOnly(transportItems[0].content))
        XCTAssertTrue(PopopxRelaySiblingHygiene.isTransportOnly(CIContent.sndChatFeature(
            feature: .files,
            enabled: FeatureEnabled(forUser: true, forContact: true),
            param: nil
        )))
        XCTAssertTrue(PopopxRelaySiblingHygiene.isTransportOnly(CIContent.rcvConnEvent(rcvConnEvent: .verificationCodeReset)))

        // Negative controls
        XCTAssertFalse(PopopxRelaySiblingHygiene.isCoBornTransportSibling(relay, chatItems: transportItems, of: relay))
        XCTAssertFalse(PopopxRelaySiblingHygiene.isCoBornTransportSibling(contact(41, requestId: 4), chatItems: transportItems, of: relay))
        XCTAssertFalse(PopopxRelaySiblingHygiene.isCoBornTransportSibling(contact(41, requestId: 10), chatItems: transportItems, of: relay))
        XCTAssertFalse(PopopxRelaySiblingHygiene.isCoBornTransportSibling(contact(41, requestId: 7), chatItems: transportItems, of: relay))
        XCTAssertFalse(PopopxRelaySiblingHygiene.isCoBornTransportSibling(contact(41, requestId: nil), chatItems: transportItems, of: relay))
        var withConn = sibling
        withConn.activeConn = Connection.sampleData
        XCTAssertFalse(PopopxRelaySiblingHygiene.isCoBornTransportSibling(withConn, chatItems: transportItems, of: relay))
        var withLink = sibling
        withLink.profile.contactLink = "not-nil"
        XCTAssertFalse(PopopxRelaySiblingHygiene.isCoBornTransportSibling(withLink, chatItems: transportItems, of: relay))
        var withViaGroup = sibling
        withViaGroup.viaGroup = 9
        XCTAssertFalse(PopopxRelaySiblingHygiene.isCoBornTransportSibling(withViaGroup, chatItems: transportItems, of: relay))
        var withGroupMember = sibling
        withGroupMember.contactGroupMemberId = 12
        XCTAssertFalse(PopopxRelaySiblingHygiene.isCoBornTransportSibling(withGroupMember, chatItems: transportItems, of: relay))

        // A sibling with any real message is not transport-only residue.
        let messageItem = ChatItem(
            chatDir: .directRcv,
            meta: CIMeta.getSample(3, ts, "hi", .rcvRead),
            content: .rcvMsgContent(msgContent: .text("hi"))
        )
        XCTAssertFalse(PopopxRelaySiblingHygiene.isTransportOnly(messageItem.content))
        XCTAssertFalse(PopopxRelaySiblingHygiene.isCoBornTransportSibling(sibling, chatItems: transportItems + [messageItem], of: relay))
    }

    // MARK: - Round-8 closeout (O-R8-1): cold-start list preview follows the synthetic ledger

    @MainActor
    func testSyntheticLedgerNewestEntryDrivesColdStartListPreviewAndSortClock() {
        func contact(_ id: Int64) -> Contact {
            var c = Contact.sampleData
            c.contactId = id
            c.activeConn = nil
            return c
        }
        func coreItem(_ id: Int64, _ ts: Date, _ text: String) -> ChatItem {
            ChatItem(
                chatDir: .directRcv,
                meta: CIMeta.getSample(id, ts, text, .rcvRead),
                content: .rcvMsgContent(msgContent: .text(text))
            )
        }
        func ms(_ date: Date) -> Int64 { Int64(date.timeIntervalSince1970 * 1_000) }

        let model = ChatModel()
        let a = contact(9_877_101)
        let b = contact(9_877_102)
        let c = contact(9_877_103)
        let base = Date(timeIntervalSince1970: 1_800_000_000)
        let ts = { (offset: TimeInterval) in base.addingTimeInterval(offset) }

        // Core list order after a cold restart: B (15:00) > C (14:00) > A (12:32).
        model.addChat_(Chat(chatInfo: .direct(contact: b), chatItems: [coreItem(1, ts(0), "B-core")]), at: 0)
        model.addChat_(Chat(chatInfo: .direct(contact: c), chatItems: [coreItem(2, ts(-3_600), "C-core")]), at: 1)
        model.addChat_(Chat(chatInfo: .direct(contact: a), chatItems: [coreItem(3, ts(-8_880), "R8R-UP3-A2C-1223")]), at: 2)
        let aId = model.chats[2].id
        let bId = model.chats[0].id
        let cId = model.chats[1].id

        let legacyKey = Data(repeating: 0xAB, count: 32)
        let legacyHex = legacyKey.map { String(format: "%02x", $0) }.joined()
        let synthetic: [PopopxMeshSyntheticInboxMessage] = [
            PopopxMeshSyntheticInboxMessage(
                localItemId: -9_877_001,
                messageId: "older-\(UUID().uuidString)",
                text: "R8R-OLDER",
                senderPublicKey: legacyKey,
                receivedAtMs: ms(ts(-4_000)),
                targetContactId: nil
            ),
            PopopxMeshSyntheticInboxMessage(
                localItemId: -9_877_002,
                messageId: "down4-\(UUID().uuidString)",
                text: "R8R-DOWN4-C2A-1223",
                senderPublicKey: Data(repeating: 0x11, count: 32),
                receivedAtMs: ms(ts(1_140)),
                targetContactId: a.contactId
            ),
            PopopxMeshSyntheticInboxMessage(
                localItemId: -9_877_003,
                messageId: "stale-\(UUID().uuidString)",
                text: "C-stale-ledger",
                senderPublicKey: Data(repeating: 0x22, count: 32),
                receivedAtMs: ms(ts(-5_000)),
                targetContactId: c.contactId
            ),
        ]
        let outbound = PopopxMeshOptimisticEntry(
            messageId: "up5-\(UUID().uuidString)",
            contactId: b.contactId,
            text: "R8R-UP5-A2C-1223",
            localItemId: PopopxMeshOptimisticEntry.localItemId(createdAtMs: ms(ts(1_020)), tail: 7),
            createdAtMs: ms(ts(1_020)),
            updatedAtMs: ms(ts(1_020))
        )

        let previews = popopxSyntheticListPreviews(
            chats: model.chats,
            syntheticMessages: synthetic,
            resolveSenderContactId: { hex in hex == legacyHex ? a.contactId : nil },
            optimisticEntries: [outbound]
        )
        XCTAssertEqual(Set(previews.keys), Set([aId, bId]), "only chats with a newer ledger row get an overlay")
        XCTAssertNil(previews[cId], "a ledger row older than the core row never overrides it")

        model.applySyntheticListPreviews(previews)

        let chatA = model.getContactChat(a.contactId)
        XCTAssertEqual(chatA?.chatItems.last?.text, "R8R-DOWN4-C2A-1223", "cold list preview shows the newest offline reply")
        XCTAssertEqual(chatA?.chatItems.last?.meta.itemTs, ts(1_140))
        XCTAssertEqual(chatA?.chatItems.count, 2, "the core preview row stays in place under the appended synthetic row")

        let chatB = model.getContactChat(b.contactId)
        XCTAssertEqual(chatB?.chatItems.last?.text, "R8R-UP5-A2C-1223", "an unsettled optimistic send drives the preview too")
        XCTAssertEqual(chatB?.chatItems.last?.meta.itemTs, ts(1_020))
        XCTAssertEqual(chatB?.chatItems.last?.chatDir.sent, true)
        XCTAssertEqual(chatB?.chatItems.last?.meta.itemStatus, .sndQueued)

        let chatC = model.getContactChat(c.contactId)
        XCTAssertEqual(chatC?.chatItems.last?.text, "C-core")
        XCTAssertEqual(chatC?.chatItems.count, 1)

        XCTAssertEqual(model.chats.map(\.id), [aId, bId, cId], "rows move to the order of their newest preview clock")

        // A second apply with the same previews is a no-op: the row is not appended twice.
        model.applySyntheticListPreviews(previews)
        XCTAssertEqual(chatA?.chatItems.count, 2)
        XCTAssertEqual(model.chats.map(\.id), [aId, bId, cId])
    }

    // MARK: - 6-node round (F7): a flushed SMP row keeps the original send time

    func testFlushedSMPRowKeepsQueueTimeAsItsDisplayTimestamp() {
        let core = PopopxMeshChatCore()
        let queuedAt = Date(timeIntervalSince1970: 1_800_000_000)
        let flushAt = queuedAt.addingTimeInterval(47 * 60 + 12)
        XCTAssertNotEqual(
            formatTimestampMeta(queuedAt),
            formatTimestampMeta(flushAt),
            "the fixture spans two displayed minutes, so the time label can tell them apart"
        )
        // The restore lands ~47 minutes after the tap: the replayed bubble must show the queue
        // minute, or all four backlog rows share the flush minute and only the newest gets a label.
        let preserved = core.popopxPreservedFlushedTimestamp(requestSentAt: queuedAt, coreItemTs: flushAt)
        XCTAssertEqual(preserved, queuedAt)
        XCTAssertEqual(formatTimestampMeta(preserved), formatTimestampMeta(queuedAt))
        // A clock that already equals the core time stays put, and a later request time never moves
        // the row's clock forward.
        XCTAssertEqual(
            core.popopxPreservedFlushedTimestamp(requestSentAt: flushAt, coreItemTs: flushAt),
            flushAt
        )
        XCTAssertEqual(
            core.popopxPreservedFlushedTimestamp(requestSentAt: flushAt, coreItemTs: queuedAt),
            queuedAt
        )
    }

    // MARK: - 6-node round (F15): opening the chat clears the synthetic unread badge

    @MainActor
    private func makeSyntheticUnreadChat(
        contactId: Int64,
        sharedId: String
    ) -> (ChatModel, ChatInfo, ChatItem) {
        let model = ChatModel()
        model.currentUser = User.sampleData
        var c = Contact.sampleData
        c.contactId = contactId
        let chatInfo: ChatInfo = .direct(contact: c)
        model.addChat_(Chat(chatInfo: chatInfo, chatItems: []), at: 0)
        var meta = CIMeta.getSample(
            -contactId,
            Date(timeIntervalSince1970: 1_800_000_000),
            "F15-\(sharedId)",
            .rcvNew,
            deletable: false,
            editable: false
        )
        meta.itemSharedMsgId = sharedId
        let item = ChatItem(
            chatDir: .directRcv,
            meta: meta,
            content: .rcvMsgContent(msgContent: .text("F15-\(sharedId)"))
        )
        return (model, chatInfo, item)
    }

    @MainActor
    func testSyntheticUnreadIncrementIsCancelledBeforeDebounceLands() async throws {
        let sharedId = "f15-pending-\(UUID().uuidString)"
        let (model, chatInfo, item) = makeSyntheticUnreadChat(contactId: 9_884_001, sharedId: sharedId)
        model.addChatItem(chatInfo, item)
        XCTAssertEqual(model.chats[0].chatStats.unreadCount, 0, "the +1 is still debounced, not in the list yet")

        // Opening the chat right away takes the pending +1 back before the collector lands it.
        XCTAssertEqual(model.clearSyntheticUnread(chatInfo, sharedMessageIds: [sharedId]), 1)
        try await Task.sleep(nanoseconds: 1_300_000_000)
        XCTAssertEqual(model.chats[0].chatStats.unreadCount, 0, "the cancelled +1 never reaches the list snapshot")
        XCTAssertEqual(model.clearSyntheticUnread(chatInfo, sharedMessageIds: [sharedId]), 0, "idempotent: the key left the ledger")
    }

    @MainActor
    func testSyntheticUnreadIncrementIsReleasedImmediatelyAfterItLanded() async throws {
        let sharedId = "f15-applied-\(UUID().uuidString)"
        let (model, chatInfo, item) = makeSyntheticUnreadChat(contactId: 9_884_002, sharedId: sharedId)
        model.addChatItem(chatInfo, item)
        try await Task.sleep(nanoseconds: 1_300_000_000)
        XCTAssertEqual(model.chats[0].chatStats.unreadCount, 1, "the debounced +1 is now in the list snapshot")

        // A reload renders the row as read, so the id is no longer `.rcvNew`; the shared id still
        // names the tracked increment and the clear lands on the list immediately (no debounce).
        let cleared = model.clearSyntheticUnread(chatInfo, sharedMessageIds: [sharedId.uppercased()])
        XCTAssertEqual(cleared, 1, "the shared id matches case-insensitively")
        XCTAssertEqual(model.chats[0].chatStats.unreadCount, 0, "the list badge clears as soon as the chat is opened")
        XCTAssertEqual(model.clearSyntheticUnread(chatInfo, sharedMessageIds: [sharedId]), 0)
        XCTAssertEqual(model.chats[0].chatStats.unreadCount, 0, "a second clear never subtracts twice")
    }

    @MainActor
    func testOpeningChatMarksNegativeSyntheticRowReadAndClearsUnreadOnce() async throws {
        let sharedId = "f15-open-\(UUID().uuidString)"
        let (model, chatInfo, item) = makeSyntheticUnreadChat(contactId: 9_884_003, sharedId: sharedId)
        model.addChatItem(chatInfo, item)
        try await Task.sleep(nanoseconds: 1_300_000_000)
        XCTAssertEqual(model.chats[0].chatStats.unreadCount, 1)

        let im = ItemsModel(secondaryIMFilter: nil)
        im.reversedChatItems = [item]
        model.chatId = model.chats[0].id
        model.markChatItemsRead(im, chatInfo, [item.id], 0)
        XCTAssertFalse(im.reversedChatItems[0].isRcvNew, "the synthetic row is marked read in the timeline")
        XCTAssertEqual(model.chats[0].chatStats.unreadCount, 0, "the negative id releases its tracked +1 exactly once")
        // The old blanket `-itemIds.count` would have queued a second -1 here; it must not.
        try await Task.sleep(nanoseconds: 1_300_000_000)
        XCTAssertEqual(model.chats[0].chatStats.unreadCount, 0, "no debounced decrement lands on top of the clear")
    }

    @MainActor
    func testStatusUpdateWithLaterCoreTimestampKeepsTheEarlierDisplayClock() {
        let model = ChatModel()
        model.currentUser = User.sampleData
        var c = Contact.sampleData
        c.contactId = 9_884_010
        let chatInfo: ChatInfo = .direct(contact: c)
        model.addChat_(Chat(chatInfo: chatInfo, chatItems: []), at: 0)
        model.chatId = chatInfo.id

        let itemId: Int64 = 9_884_010_001
        let queuedAt = Date(timeIntervalSince1970: 1_800_000_000)
        let flushAt = queuedAt.addingTimeInterval(47 * 60 + 12)
        func makeItem(ts: Date, status: CIStatus) -> ChatItem {
            ChatItem(
                chatDir: .directSnd,
                meta: CIMeta.getSample(itemId, ts, "F7-update", status, deletable: false, editable: false),
                content: .sndMsgContent(msgContent: .text("F7-update"))
            )
        }
        defer { model.im.reversedChatItems.removeAll { $0.id == itemId } }

        // The flushed row was stamped with the queue time when it was added.
        model.addChatItem(chatInfo, makeItem(ts: queuedAt, status: .sndNew))
        guard let addedIndex = model.im.reversedChatItems.firstIndex(where: { $0.id == itemId }) else {
            return XCTFail("the flushed row should be in the open timeline")
        }
        XCTAssertEqual(model.im.reversedChatItems[addedIndex].meta.itemTs, queuedAt)

        // The status push replaces the row with the core copy whose itemTs is the flush minute;
        // the earlier display clock must survive so the bubble keeps its original time label.
        model.updateChatItem(chatInfo, makeItem(ts: flushAt, status: .sndRcvd(msgRcptStatus: .ok, sndProgress: .complete)))
        let updated = model.im.reversedChatItems[addedIndex]
        XCTAssertEqual(updated.meta.itemStatus, .sndRcvd(msgRcptStatus: .ok, sndProgress: .complete))
        XCTAssertEqual(updated.meta.itemTs, queuedAt, "an update never moves the bubble's display clock forward")

        // A core row that is already earlier than the update stays on its own earlier clock.
        let coreEarlier = queuedAt.addingTimeInterval(-60)
        model.updateChatItem(chatInfo, makeItem(ts: coreEarlier, status: .sndRcvd(msgRcptStatus: .ok, sndProgress: .complete)))
        XCTAssertEqual(model.im.reversedChatItems[addedIndex].meta.itemTs, coreEarlier)
    }
}
