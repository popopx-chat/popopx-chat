//
//  PopopxDesktopSessionLockTests.swift
//  POPOPX Snapshots
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//

import XCTest
@testable import POPOPX

/// Pins the desktop-takeover lock state machine: only a `connected` remote-control session locks
/// the phone, the lock names the Mac and the scanned LAN address, a user-initiated stop is never
/// reported as the desktop hanging up, and the connect → lock → disconnect loop always ends on a
/// usable phone. The "operations are blocked" half of the contract is the overlay covering every
/// surface — a view-layer fact exercised on the device, not assertable here.
final class PopopxDesktopSessionLockTests: XCTestCase {

    private let mac = RemoteCtrlInfo(remoteCtrlId: 7, ctrlDeviceName: "Elliot's Mac", sessionState: nil)

    private func session(
        _ state: UIRemoteCtrlSessionState,
        endpoint: String? = nil,
        userStopped: Bool = false
    ) -> RemoteCtrlSession {
        RemoteCtrlSession(
            ctrlAppInfo: CtrlAppInfo(
                appVersionRange: AppVersionRange(minVersion: "1.2.0", maxVersion: "1.2.0"),
                deviceName: "Pairing name"
            ),
            appVersion: "1.2.0",
            sessionState: state,
            desktopEndpoint: endpoint,
            userRequestedStop: userStopped
        )
    }

    private var connected: RemoteCtrlSession {
        session(.connected(remoteCtrl: mac, sessionCode: "123456"), endpoint: "192.168.3.161:54938")
    }

    // MARK: - Lock derivation

    func testOnlyAConnectedSessionLocksThePhone() {
        XCTAssertEqual(PopopxDesktopLockState.state(of: nil), .unlocked)
        let preConnected: [UIRemoteCtrlSessionState] = [
            .starting,
            .searching,
            .found(remoteCtrl: mac, compatible: true),
            .connecting(remoteCtrl_: nil),
            .pendingConfirmation(remoteCtrl_: nil, sessionCode: "123456"),
        ]
        for state in preConnected {
            XCTAssertEqual(
                PopopxDesktopLockState.state(of: session(state)),
                .unlocked,
                "\(state) must keep the phone usable"
            )
        }
        // Control: the same fixture does lock once the session is connected.
        XCTAssertEqual(
            PopopxDesktopLockState.state(of: connected),
            .locked(deviceName: "Elliot's Mac", endpoint: "192.168.3.161:54938")
        )
    }

    func testLockFallsBackToThePairingNameWhenTheCoreNameIsEmpty() {
        let anonymous = RemoteCtrlInfo(remoteCtrlId: 9, ctrlDeviceName: "", sessionState: nil)
        let locked = PopopxDesktopLockState.state(of: session(.connected(remoteCtrl: anonymous, sessionCode: "s")))
        XCTAssertEqual(
            locked,
            .locked(deviceName: "Pairing name", endpoint: nil),
            "an unnamed Mac shows the pairing-reported name, never the numeric id"
        )
    }

    // MARK: - User-initiated stop vs desktop hang-up

    func testUserStopIsNotReportedAsDesktopHangup() {
        XCTAssertTrue(
            PopopxDesktopStoppedNotice.isDesktopHangup(connected),
            "an unflagged connected stop is the Mac going away"
        )
        var flagged = connected
        flagged.userRequestedStop = true
        XCTAssertFalse(
            PopopxDesktopStoppedNotice.isDesktopHangup(flagged),
            "the user's own Disconnect must not raise the hang-up notice"
        )
        XCTAssertFalse(
            PopopxDesktopStoppedNotice.isDesktopHangup(session(.pendingConfirmation(remoteCtrl_: nil, sessionCode: "s"))),
            "a pairing that never connected is not a hang-up"
        )
        XCTAssertFalse(PopopxDesktopStoppedNotice.isDesktopHangup(nil))
    }

    // MARK: - The loop

    /// 桌面连接成功 → 手机进入锁定态 → 点击断开连接 → 恢复正常操作.
    func testConnectDisconnectLoopReturnsToAUsablePhone() {
        var current: RemoteCtrlSession? = connected
        XCTAssertEqual(
            PopopxDesktopLockState.state(of: current),
            .locked(deviceName: "Elliot's Mac", endpoint: "192.168.3.161:54938"),
            "a connected desktop must lock the phone"
        )

        // The Disconnect button flags the session before the stop command goes out.
        current?.userRequestedStop = true
        XCTAssertFalse(PopopxDesktopStoppedNotice.isDesktopHangup(current))

        // The stop clears the session (takeover's switchToLocalSession, or the late core event).
        current = nil
        XCTAssertEqual(PopopxDesktopLockState.state(of: current), .unlocked, "the phone must be usable again")
    }

    func testUpdateStatePreservesEndpointAndStopFlag() {
        let connecting = session(.connecting(remoteCtrl_: nil), endpoint: "192.168.3.161:54938", userStopped: true)
        let advanced = connecting.updateState(.connected(remoteCtrl: mac, sessionCode: "s"))
        XCTAssertEqual(
            advanced.desktopEndpoint,
            "192.168.3.161:54938",
            "the connected event must keep the scanned address"
        )
        XCTAssertTrue(advanced.userRequestedStop, "the flag survives the state advance")
    }
}
