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
}
