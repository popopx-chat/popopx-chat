//
//  SuspendChat.swift
//  POPOPX (iOS)
//
//  Created by Evgeny on 26/06/2022.
//  Copyright © 2022 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//

import Foundation
import UIKit
import POPOPXChat
import PopopxMeshKit
import SwiftUI

private let suspendLockQueue = DispatchQueue(label: "com.popopxchat.popopx.suspend.lock")

let bgSuspendTimeout: Int = 5 // seconds

let terminationTimeout: Int = 3 // seconds

let activationDelay: TimeInterval = 1.5

let nseSuspendTimeout: TimeInterval = 5

enum PopopxSuspendGuard {
    static func shouldSuspend(hasActiveUser: Bool, state: AppState) -> Bool {
        hasActiveUser && state.canSuspend
    }

    static func needsRestoreBeforeProfile(hasActiveUser: Bool, state: AppState, pendingRestore: Bool) -> Bool {
        guard !hasActiveUser else { return false }
        return pendingRestore || state != .active
    }
}

@MainActor
func popopxRestoreChatBeforeProfileCreation() {
    let hasActiveUser = ChatModel.shared.currentUser != nil
    let state = AppChatState.shared.value
    let pending = pendingProfileRestoreGroupDefault.get()
    guard PopopxSuspendGuard.needsRestoreBeforeProfile(hasActiveUser: hasActiveUser, state: state, pendingRestore: pending) else {
        if pending { pendingProfileRestoreGroupDefault.set(false) }
        return
    }
    pendingProfileRestoreGroupDefault.set(false)
    PopopxMeshLog.route.notice(
        "💤 restoring chat before profile creation pending=\(pending, privacy: .public) state=\(state.rawValue, privacy: .public)"
    )
    activateChat()
}

private func _suspendChat(timeout: Int) {
    // this is a redundant check to prevent logical errors, like the one fixed in this PR
    let state = AppChatState.shared.value
    let hasActiveUser = ChatModel.shared.currentUser != nil
    guard PopopxSuspendGuard.shouldSuspend(hasActiveUser: hasActiveUser, state: state) else {
        if !hasActiveUser {
            // Before the first profile exists the agent has nothing to suspend, and suspending it
            // here wedges CreateActiveUser behind a closed store. Remember the request so profile
            // creation explicitly restores the agent before writing the user.
            pendingProfileRestoreGroupDefault.set(true)
            PopopxMeshLog.route.notice(
                "💤 chat suspend skipped before profile creation timeout=\(timeout, privacy: .public)s state=\(state.rawValue, privacy: .public)"
            )
        } else {
            logger.error("_suspendChat called, current state: \(state.rawValue)")
        }
        return
    }
    if ChatModel.ok {
        AppChatState.shared.set(.suspending)
        PopopxChatFlushGate.shared.storeClosed()
        // The background task has to exist before `apiSuspendChat` starts the timeout: the core
        // persists the store inside it, and `chatSuspended` (the flush-and-close that releases the
        // database file lock) must run while the process is still allowed to run.
        let endTask = beginBGTask(chatSuspended)
        PopopxMeshLog.route.notice(
            "💤 chat suspend requested timeout=\(timeout, privacy: .public)s app=\(UIApplication.shared.applicationState == .background ? "background" : "foreground", privacy: .public)"
        )
        apiSuspendChat(timeoutMicroseconds: timeout * 1000000)
        DispatchQueue.global().asyncAfter(deadline: .now() + Double(timeout) + 1, execute: endTask)
    } else {
        AppChatState.shared.set(.suspended)
        PopopxChatFlushGate.shared.storeClosed()
    }
}

let seSubscriber = seMessageSubscriber {
    switch $0 {
    case let .state(state):
        switch state {
        case .inactive:
            if AppChatState.shared.value.inactive { activateChat() }
        case .sendingMessage:
            if AppChatState.shared.value.canSuspend { suspendChat() }
        }
    }
}

func suspendChat() {
    suspendLockQueue.sync {
        _suspendChat(timeout: appSuspendTimeout)
    }
}

func suspendBgRefresh() {
    suspendLockQueue.sync {
        if case .bgRefresh = AppChatState.shared.value  {
            _suspendChat(timeout: bgSuspendTimeout)
        }
    }
}

func terminateChat() {
    logger.debug("terminateChat")
    suspendLockQueue.sync {
        switch AppChatState.shared.value {
        case .suspending:
            // suspend instantly if already suspending
            if ChatModel.shared.currentUser == nil {
                pendingProfileRestoreGroupDefault.set(true)
                PopopxMeshLog.route.notice("💤 chat suspend skipped at termination before profile creation")
            } else {
                _chatSuspended()
                // when apiSuspendChat is called with timeout 0, it won't send any events on suspension
                if ChatModel.ok { apiSuspendChat(timeoutMicroseconds: 0) }
                chatCloseStore()
            }
        case .suspended:
            PopopxChatFlushGate.shared.storeClosed()
            chatCloseStore()
        case .stopped:
            PopopxChatFlushGate.shared.storeClosed()
            chatCloseStore()
        default:
            // the store will be closed in _chatSuspended when event is received
            _suspendChat(timeout: terminationTimeout)
        }
    }
}

func chatSuspended() {
    suspendLockQueue.sync {
        if case .suspending = AppChatState.shared.value {
            _chatSuspended()
        }
    }
}

private func _chatSuspended() {
    logger.debug("_chatSuspended")
    PopopxChatFlushGate.shared.storeClosed()
    AppChatState.shared.set(.suspended)
    if ChatModel.shared.chatRunning == true {
        ChatReceiver.shared.stop()
    }
    chatCloseStore()
    PopopxMeshLog.route.notice("💤 chat suspended — store closed")
}

func setAppState(_ appState: AppState) {
    suspendLockQueue.sync {
        AppChatState.shared.set(appState)
    }
}

func activateChat(appState: AppState = .active) {
    logger.debug("DEBUGGING: activateChat")
    suspendLockQueue.sync {
        AppChatState.shared.set(appState)
        if ChatModel.ok && hasChatCtrl() { apiActivateChat() }
        logger.debug("DEBUGGING: activateChat: after apiActivateChat")
    }
}

func initChatAndMigrate(refreshInvitations: Bool = true) {
    let m = ChatModel.shared
    if m.ctrlInitInProgress || m.chatInitError != nil { return }
    if (!m.chatInitialized) {
        m.v3DBMigration = v3DBMigrationDefault.get()
        if AppChatState.shared.value == .stopped && storeDBPassphraseGroupDefault.get() && kcDatabasePassword.get() != nil {
            initialize(start: true, confirmStart: true)
        } else {
            initialize(start: true)
        }
    }

    func initialize(start: Bool, confirmStart: Bool = false) {
        do {
            try initializeChat(start: m.v3DBMigration.startChat && start, confirmStart: m.v3DBMigration.startChat && confirmStart, refreshInvitations: refreshInvitations)
        } catch let error {
            logger.error("initChatAndMigrate: \(start ? "Error starting chat" : "Error opening chat"): \(responseError(error))")
            if m.chatInitError == nil {
                m.chatInitError = responseError(error)
            }
        }
    }
}

func startChatForCall() {
    logger.debug("DEBUGGING: startChatForCall")
    if ChatModel.shared.chatRunning == true {
        ChatReceiver.shared.start()
        logger.debug("DEBUGGING: startChatForCall: after ChatReceiver.shared.start")
    }
    if .active != AppChatState.shared.value {
        logger.debug("DEBUGGING: startChatForCall: before activateChat")
        activateChat()
        logger.debug("DEBUGGING: startChatForCall: after activateChat")
    }
}

func startChatAndActivate(_ completion: @escaping () -> Void) {
    logger.debug("DEBUGGING: startChatAndActivate")
    if ChatModel.shared.chatRunning == true {
        ChatReceiver.shared.start()
        logger.debug("DEBUGGING: startChatAndActivate: after ChatReceiver.shared.start")
    }
    if case .active = AppChatState.shared.value {
        completion()
    } else if nseStateGroupDefault.get().inactive {
        activate()
    } else {
        // setting app state to "activating" to notify NSE that it should suspend
        setAppState(.activating)
        waitNSESuspended(timeout: nseSuspendTimeout) { ok in
            if !ok {
                // if for some reason NSE failed to suspend,
                // e.g., it crashed previously without setting its state to "suspended",
                // set it to "suspended" state anyway, so that next time app
                // does not have to wait when activating.
                nseStateGroupDefault.set(.suspended)
            }
            if AppChatState.shared.value == .activating {
                activate()
            }
        }
    }

    func activate() {
        logger.debug("DEBUGGING: startChatAndActivate: before activateChat")
        activateChat()
        completion()
        logger.debug("DEBUGGING: startChatAndActivate: after activateChat")
    }
}

// appStateGroupDefault must not be used in the app directly, only via this singleton
class AppChatState {
    static let shared = AppChatState()
    private var value_ = appStateGroupDefault.get()

    private init() {
        // The flush gate starts closed; seed its app state from the persisted value and keep it in
        // step with every transition below. The store bit stays closed until a store-open site
        // reports it (`PopopxChatFlushGate.shared.storeOpened()`).
        PopopxChatFlushGate.shared.appStateChanged(PopopxFlushAppState(value_))
    }

    var value: AppState {
        value_
    }

    func set(_ state: AppState) {
        appStateGroupDefault.set(state)
        sendAppState(state)
        value_ = state
        PopopxChatFlushGate.shared.appStateChanged(PopopxFlushAppState(state))
    }
}

private extension PopopxFlushAppState {
    init(_ state: AppState) {
        switch state {
        case .active: self = .active
        case .activating: self = .activating
        case .bgRefresh: self = .bgRefresh
        case .suspending: self = .suspending
        case .suspended: self = .suspended
        case .stopped: self = .stopped
        }
    }
}
