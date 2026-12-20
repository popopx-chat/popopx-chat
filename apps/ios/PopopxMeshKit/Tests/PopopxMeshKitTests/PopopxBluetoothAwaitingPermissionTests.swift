//
//  PopopxBluetoothAwaitingPermissionTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  While the system Bluetooth permission alert is on screen CoreBluetooth reports `.unsupported`
//  to a fresh manager (`CBManager.authorization == .notDetermined`), and the banner and the Cabin
//  row used to present that as "this device has no Bluetooth". These cases pin the one predicate
//  that separates the waiting tier from a settled unsupported radio.
//

import Testing
@testable import PopopxMeshKit

@Suite("Bluetooth awaiting permission")
struct PopopxBluetoothAwaitingPermissionTests {
    @Test func unsupportedWhileThePromptIsUnansweredIsAwaitingPermission() {
        #expect(PopopxBluetoothState.unsupported.isAwaitingPermission(permissionNotDetermined: true))
    }

    @Test func settledUnsupportedStaysUnsupported() {
        #expect(!PopopxBluetoothState.unsupported.isAwaitingPermission(permissionNotDetermined: false))
    }

    @Test func everyOtherTierNeverReadsAsAwaitingPermission() {
        let others: [PopopxBluetoothState] = [.unknown, .resetting, .unauthorized, .poweredOff, .poweredOn]
        for state in others {
            #expect(!state.isAwaitingPermission(permissionNotDetermined: true))
            #expect(!state.isAwaitingPermission(permissionNotDetermined: false))
        }
    }
}
