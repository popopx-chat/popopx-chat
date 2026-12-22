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
import POPOPXChat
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

    func testReverseReplyRouteUsesOnlyRelayContactsNeverTheTypedInChat() {
        XCTAssertNil(
            PopopxReverseReplyRoute.localContactId(incomingRelay: nil, resolved: nil),
            "a friend chat has no local relay contact and must use the beacon's anonymous return link"
        )
        XCTAssertEqual(PopopxReverseReplyRoute.localContactId(incomingRelay: 42, resolved: nil), 42)
        XCTAssertEqual(PopopxReverseReplyRoute.localContactId(incomingRelay: nil, resolved: 43), 43)
        XCTAssertEqual(PopopxReverseReplyRoute.localContactId(incomingRelay: 42, resolved: 43), 42)
        XCTAssertNil(PopopxReverseReplyRoute.localContactId(incomingRelay: 0, resolved: nil))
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
}
