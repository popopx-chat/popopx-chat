//
//  PopopxBluetoothAwaitingPermissionTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  While the system Bluetooth permission alert is on screen CoreBluetooth reports `.unsupported`
//  (or `.unknown` on iOS 27.3) to a fresh manager (`CBManager.authorization == .notDetermined`),
//  and the banner and the Cabin row used to present that as "this device has no Bluetooth" or
//  "Bluetooth unavailable". These cases pin the one predicate that separates the waiting tier from
//  a settled unsupported / unknown radio.
//

import Testing
@testable import PopopxMeshKit

@Suite("Bluetooth awaiting permission")
struct PopopxBluetoothAwaitingPermissionTests {
    @Test func unsupportedWhileThePromptIsUnansweredIsAwaitingPermission() {
        #expect(PopopxBluetoothState.unsupported.isAwaitingPermission(permissionNotDetermined: true))
    }

    @Test func unknownWhileThePromptIsUnansweredIsAwaitingPermission() {
        #expect(PopopxBluetoothState.unknown.isAwaitingPermission(permissionNotDetermined: true))
    }

    @Test func settledUnsupportedStaysUnsupported() {
        #expect(!PopopxBluetoothState.unsupported.isAwaitingPermission(permissionNotDetermined: false))
        #expect(!PopopxBluetoothState.unknown.isAwaitingPermission(permissionNotDetermined: false))
    }

    @Test func everyOtherTierNeverReadsAsAwaitingPermission() {
        let others: [PopopxBluetoothState] = [.resetting, .unauthorized, .poweredOff, .poweredOn]
        for state in others {
            #expect(!state.isAwaitingPermission(permissionNotDetermined: true))
            #expect(!state.isAwaitingPermission(permissionNotDetermined: false))
        }
    }
}
