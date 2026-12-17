//
//  PopopxChatFlushGateTests.swift
//  PopopxMeshKitTests
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The app-side lifecycle contracts of the revA14 fix, tested without the app target:
//    1. closed by default — `storeOpen == false` or `appState != .active` means `canFlush == false`;
//    2. `initializeChat(.ok)` / `startChat` / `apiActivateChat` open the gate via `storeOpened()`, and
//       with the app active the router may flush;
//    3. `_suspendChat` / `terminateChat` / the duress wipe close it via `storeClosed()`;
//    4. the queue-flush failure classifier silences only recoverable failures on a queue flush —
//       `database closed`, `chatNotStarted`, `contactNotReady`, BROKER NETWORK/TIMEOUT — while a
//       user-initiated send or a non-network protocol refusal still alerts.
//

import Foundation
import Testing
import PopopxMeshKit

@Suite("PopopxChatFlushGate")
struct PopopxChatFlushGateTests {
    @Test func initialGateRefusesFlush() {
        #expect(!PopopxChatFlushGate().canFlush, "a fresh gate has no open store")
        #expect(!PopopxChatFlushGate.shared.canFlush, "the app's shared gate is closed until the lifecycle opens it")
        #expect(!PopopxChatFlushGate(storeOpen: true).canFlush, "an open store is not enough while the app state is not active")
        #expect(!PopopxChatFlushGate(storeOpen: false, appState: .active).canFlush, "active state is not enough while the store is closed")
        // positive control: only store-open + active flushes.
        #expect(PopopxChatFlushGate(storeOpen: true, appState: .active).canFlush)
    }

    @Test func nonActiveAppStatesNeverFlush() {
        let nonActive: [PopopxFlushAppState] = [.activating, .bgRefresh, .suspending, .suspended, .stopped]
        for state in nonActive {
            let gate = PopopxChatFlushGate(storeOpen: true, appState: state)
            #expect(!gate.canFlush, "storeOpen with appState=\(state) must not flush")
        }
        #expect(PopopxChatFlushGate(storeOpen: true, appState: .active).canFlush)
    }

    @Test func eachStoreOpenPathAllowsFlushWhileAppIsActive() {
        // initializeChat(.ok) → storeOpened()
        let afterInitialize = PopopxChatFlushGate(appState: .active)
        #expect(!afterInitialize.canFlush)
        afterInitialize.storeOpened()
        #expect(afterInitialize.canFlush)

        // startChat → storeOpened()
        let afterStart = PopopxChatFlushGate(appState: .active)
        afterStart.storeOpened()
        #expect(afterStart.canFlush)

        // apiActivateChat (after chatReopenStore) → storeOpened()
        let afterActivate = PopopxChatFlushGate(appState: .active)
        afterActivate.storeOpened()
        #expect(afterActivate.canFlush)
    }

    @Test func storeOpenedOutsideTheForegroundWaitsForActivation() {
        // A background refresh opens the store while the app is not active; the gate must stay shut
        // until AppChatState moves it back to .active.
        let gate = PopopxChatFlushGate(appState: .bgRefresh)
        gate.storeOpened()
        #expect(!gate.canFlush)
        gate.appStateChanged(.active)
        #expect(gate.canFlush)
    }

    @Test func suspendTerminateAndDuressWipeCloseTheGate() {
        func openGate() -> PopopxChatFlushGate {
            let gate = PopopxChatFlushGate(appState: .active)
            gate.storeOpened()
            #expect(gate.canFlush)
            return gate
        }

        // _suspendChat: .suspending state plus storeClosed() before apiSuspendChat/chatCloseStore.
        let suspending = openGate()
        suspending.appStateChanged(.suspending)
        suspending.storeClosed()
        #expect(!suspending.canFlush)
        // Returning to .active alone must not reopen: the store bit stays closed until storeOpened().
        suspending.appStateChanged(.active)
        #expect(!suspending.canFlush)

        // terminateChat: .suspending → _chatSuspended closes the store; .suspended/.stopped close it directly.
        let terminalStates: [PopopxFlushAppState] = [.suspending, .suspended, .stopped]
        for state in terminalStates {
            let gate = openGate()
            gate.storeClosed()
            gate.appStateChanged(state)
            #expect(!gate.canFlush)
        }

        // duress wipe: storeClosed() before chatCloseStore(); the rebuild reopens the store
        // (initializeChat(.ok) → storeOpened()) and the app is active again by the time it does.
        let wiped = openGate()
        wiped.storeClosed()
        #expect(!wiped.canFlush)
        wiped.storeOpened()
        #expect(wiped.canFlush)
    }
}

@Suite("PopopxQueueFlushRecovery")
struct PopopxQueueFlushRecoveryTests {
    @Test func recoverableQueueFlushFailuresAreSilent() {
        let recoverable: [PopopxQueueFlushFailure] = [
            .databaseException("user error (withTransaction: database closed)"),
            .databaseException("Database Closed"),
            .chatNotStarted,
            .contactNotReady,
            .broker(.network),
            .broker(.timeout),
            .smpProxyBroker(.network),
            .smpProxyBroker(.timeout),
            .proxyProtocolProxyBroker(.network),
            .proxyProtocolProxyBroker(.timeout),
        ]
        for failure in recoverable {
            #expect(PopopxQueueFlushRecovery.isRecoverable(failure), "\(failure) is recoverable")
            #expect(
                PopopxQueueFlushRecovery.shouldSilenceSendFailure(
                    silentRecoverableErrors: true,
                    failure: failure
                ),
                "\(failure) must stay silent on a queue flush"
            )
        }
    }

    @Test func databaseExceptionRequiresTheClosedMessage() {
        #expect(!PopopxQueueFlushRecovery.isRecoverable(.databaseException("SQLITE_BUSY: database is locked")))
        #expect(!PopopxQueueFlushRecovery.isRecoverable(.databaseException("database disk image is malformed")))
        #expect(PopopxQueueFlushRecovery.isRecoverable(.databaseException("user error (withTransaction: database closed)")))
    }

    @Test func userInitiatedSendsAlwaysAlert() {
        // Ordinary sends pass silentRecoverableErrors=false, even for the recoverable shapes.
        let recoverable: [PopopxQueueFlushFailure] = [
            .databaseException("user error (withTransaction: database closed)"),
            .chatNotStarted,
            .contactNotReady,
            .broker(.network),
        ]
        for failure in recoverable {
            #expect(
                !PopopxQueueFlushRecovery.shouldSilenceSendFailure(
                    silentRecoverableErrors: false,
                    failure: failure
                )
            )
        }
    }

    @Test func unrecoverableFailuresStillAlertOnQueueFlush() {
        let unrecoverable: [PopopxQueueFlushFailure] = [
            .databaseException("SQLITE_CORRUPT: database disk image is malformed"),
            .broker(.rejected),
            .smpProxyBroker(.rejected),
            .proxyProtocolProxyBroker(.rejected),
            .protocolRejection,
            .other,
        ]
        for failure in unrecoverable {
            #expect(!PopopxQueueFlushRecovery.isRecoverable(failure), "\(failure) must not be recoverable")
            #expect(
                !PopopxQueueFlushRecovery.shouldSilenceSendFailure(
                    silentRecoverableErrors: true,
                    failure: failure
                ),
                "\(failure) must still alert on a queue flush"
            )
        }
    }
}
