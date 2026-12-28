//
//  ChatAPI.swift
//  POPOPX
//
//  Created by Evgeny Poberezkin on 27/01/2022.
//  Copyright © 2022 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//
// Spec: spec/api.md | spec/architecture.md

import Foundation
import UIKit
import Dispatch
import BackgroundTasks
import SwiftUI
import StoreKit
import Combine
import PopopxMeshKit
import PopopxMeshUI
@preconcurrency import POPOPXChat

private var chatController: chat_ctrl?

enum TerminalItem: Identifiable {
    case cmd(Date, ChatCommand)
    case res(Date, ChatAPIResult)
    case err(Date, ChatError)
    case bad(Date, String, Data?)

    var id: Date {
        switch self {
        case let .cmd(d, _): d
        case let .res(d, _): d
        case let .err(d, _): d
        case let .bad(d, _, _): d
        }
    }

    var label: String {
        switch self {
        case let .cmd(_, cmd): "> \(cmd.cmdString.prefix(30))"
        case let .res(_, res): "< \(res.responseType)"
        case let .err(_, err): "< error \(err.errorType)"
        case let .bad(_, type, _): "< * \(type)"
        }
    }

    var details: String {
        switch self {
        case let .cmd(_, cmd): cmd.cmdString
        case let .res(_, res): res.details
        case let .err(_, err): String(describing: err)
        case let .bad(_, _, json): dataToString(json)
        }
    }
}

extension TerminalItem {
    // The conformance of a generic result type can only be used where it is provably not
    // isolated, so the APIResult is erased to a TerminalItem before it reaches the actor.
    static func resultItem<R: ChatAPIResult>(_ res: APIResult<R>) -> TerminalItem {
        switch res {
        case let .result(r): .res(.now, r)
        case let .error(e): .err(.now, e)
        case let .invalid(type, json): .bad(.now, type, json)
        }
    }
}

// Spec: spec/architecture.md#beginBGTask
func beginBGTask(_ handler: (() -> Void)? = nil) -> (() -> Void) {
    var id: UIBackgroundTaskIdentifier!
    var running = true
    let endTask = {
//        logger.debug("beginBGTask: endTask \(id.rawValue)")
        if running {
            running = false
            if let h = handler {
//                logger.debug("beginBGTask: user handler")
                h()
            }
            if id != .invalid {
                UIApplication.shared.endBackgroundTask(id)
                id = .invalid
            }
        }
    }
    id = UIApplication.shared.beginBackgroundTask(expirationHandler: endTask)
//    logger.debug("beginBGTask: \(id.rawValue)")
    return endTask
}

let msgDelay: Double = 7.5
let maxTaskDuration: Double = 15

func withBGTask<T>(bgDelay: Double? = nil, f: @escaping () -> T) -> T {
    let endTask = beginBGTask()
    DispatchQueue.global().asyncAfter(deadline: .now() + maxTaskDuration, execute: endTask)
    let r = f()
    if let d = bgDelay {
        DispatchQueue.global().asyncAfter(deadline: .now() + d, execute: endTask)
    } else {
        endTask()
    }
    return r
}

// Spec: spec/api.md#chatSendCmdSync
@inline(__always)
func chatSendCmdSync<R: ChatAPIResult>(_ cmd: ChatCommand, bgTask: Bool = true, bgDelay: Double? = nil, ctrl: chat_ctrl? = nil, log: Bool = true) throws -> R {
    let res: APIResult<R> = chatApiSendCmdSync(cmd, bgTask: bgTask, bgDelay: bgDelay, ctrl: ctrl, log: log)
    return try apiResult(res)
}

// Spec: spec/api.md#chatApiSendCmdSync
func chatApiSendCmdSync<R: ChatAPIResult>(_ cmd: ChatCommand, bgTask: Bool = true, bgDelay: Double? = nil, ctrl: chat_ctrl? = nil, retryNum: Int32 = 0, log: Bool = true) -> APIResult<R> {
    // Startup no longer blocks the launch path on the runtime, so every synchronous entry point
    // carries the readiness barrier itself (a no-op once initialised).
    HaskellFFIExecutor.shared.ensureInitializedSync()
    guard ctrl != nil || hasChatCtrl() else {
        logger.error("chatSendCmd \(cmd.cmdType, privacy: .public) skipped: chat controller not initialized")
        return .error(.unexpectedResult(type: "chat_controller_uninitialized"))
    }
    if log {
        logger.debug("chatSendCmd \(cmd.cmdType, privacy: .public)")
    }
    let start = Date.now
    let resp: APIResult<R> = bgTask
                ? withBGTask(bgDelay: bgDelay) { sendPOPOPXCmd(cmd, ctrl, retryNum: retryNum) }
                : sendPOPOPXCmd(cmd, ctrl, retryNum: retryNum)
    if log {
        logger.debug("chatSendCmd \(cmd.cmdType, privacy: .public): \(resp.responseType, privacy: .public)")
        if case let .invalid(_, json) = resp {
            logger.debug("chatSendCmd \(cmd.cmdType) response: \(dataToString(json))")
        }
        let items = [TerminalItem.cmd(start, cmd.obfuscated), TerminalItem.resultItem(resp)]
        Task {
            for item in items { await TerminalItems.shared.add(item) }
        }
    }
    return resp
}

// Spec: spec/api.md#chatSendCmd
@inline(__always)
func chatSendCmd<R: ChatAPIResult>(_ cmd: ChatCommand, bgTask: Bool = true, bgDelay: Double? = nil, ctrl: chat_ctrl? = nil, log: Bool = true) async throws -> R {
    let res: APIResult<R> = await chatApiSendCmd(cmd, bgTask: bgTask, bgDelay: bgDelay, ctrl: ctrl, log: log)
    return try apiResult(res)
}

// Spec: spec/api.md#chatApiSendCmdWithRetry
/// `silentRetries` re-issues a retryable network error that many extra times after a short backoff
/// before the Cancel/Retry alert, so a command can fail over without a dialog per attempt.
func chatApiSendCmdWithRetry<R: ChatAPIResult>(_ cmd: ChatCommand, bgTask: Bool = true, bgDelay: Double? = nil, inProgress: BoxedValue<Bool>? = nil, retryNum: Int32 = 0, log: Bool = true, silentRetries: Int = 0, interactiveRetry: Bool = true) async -> APIResult<R>? {
    let (r, attemptRetryNum): (APIResult<R>, Int32) = await PopopxConnectFailover.run(
        retries: silentRetries,
        retryNum: retryNum,
        shouldContinue: { inProgress == nil || inProgress?.boxedValue == true },
        isRetryable: { (r: APIResult<R>) -> Bool in
            if case let .error(e) = r { return retryableNetworkErrorAlert(e) != nil }
            return false
        },
        send: { (n: Int32) -> APIResult<R> in
            await chatApiSendCmd(cmd, bgTask: bgTask, bgDelay: bgDelay, retryNum: n, log: log)
        }
    )
    if interactiveRetry,
       inProgress == nil || inProgress?.boxedValue == true,
       case let .error(e) = r, let alert = retryableNetworkErrorAlert(e) {
        logger.error("chatApiSendCmdWithRetry retryable error code=\(String(describing: e), privacy: .private)")
        return await withCheckedContinuation { cont in
            showRetryAlert(
                alert,
                onCancel: { _ in
                    cont.resume(returning: nil)
                },
                onRetry: {
                    let r1: APIResult<R>? = await chatApiSendCmdWithRetry(cmd, bgTask: bgTask, bgDelay: bgDelay, inProgress: inProgress, retryNum: attemptRetryNum + 1, log: log, silentRetries: silentRetries, interactiveRetry: interactiveRetry)
                    cont.resume(returning: r1)
                }
            )
        }
    } else {
        return r
    }
}

@inline(__always)
func showRetryAlert(_ alert: (title: String, message: String), onCancel: @escaping (UIAlertAction) -> Void, onRetry: @escaping () async -> Void) {
    DispatchQueue.main.async {
        showAlert(
            alert.title,
            message: alert.message,
            actions: {[
                UIAlertAction(
                    title: NSLocalizedString("Cancel", comment: "alert action"),
                    style: .cancel,
                    handler: onCancel
                ),
                UIAlertAction(
                    title: NSLocalizedString("Retry", comment: "alert action"),
                    style: .default,
                    handler: { _ in Task(operation: onRetry) }
                )
            ]}
        )
    }
}

func retryableNetworkErrorAlert(_ e: ChatError) -> (title: String, message: String)? {
    let alert = (title: popopxConnectionFailureTitle, message: popopxConnectionFailureMessage)
    switch e {
    case .errorAgent(.BROKER(_, let brokerErr)):
        switch brokerErr {
        case .TIMEOUT: return alert
        case .NETWORK(let networkError):
            if case .unknownCAError = networkError { return nil }
            return alert
        default: return nil
        }
    case .errorAgent(.SMP(_, .PROXY(.BROKER(let brokerErr)))):
        switch brokerErr {
        case .TIMEOUT: return alert
        case .NETWORK(let networkError):
            if case .unknownCAError = networkError { return nil }
            return alert
        default: return nil
        }
    case .errorAgent(.PROXY(_, _, .protocolError(.PROXY(.BROKER(let brokerErr))))):
        switch brokerErr {
        case .TIMEOUT: return alert
        case .NETWORK(let networkError):
            if case .unknownCAError = networkError { return nil }
            return alert
        default: return nil
        }
    case .errorAgent(.PROXY(_, _, .protocolError(.PROXY(.NO_SESSION)))):
        return alert
    case .errorAgent(.AGENT(.A_SERVICE(.timeout))):
        return alert
    default:
        return nil
    }
}

/// Address and 1-time link creation fail over between relays without a per-attempt dialog.
///
/// `chatApiSendCmdWithRetry` asks the user after *every* retryable network error and its copy names
/// the server that failed, which is both noise and an infrastructure leak when the user only asked
/// for a link. These flows run the command silently instead, re-issue it while the error stays a
/// retryable network error, and surface one generic sentence once every attempt has failed.
enum PopopxCreationFailover {
    /// Three attempts covers a transient single-relay failure without keeping the spinner up for long.
    static let maximumAttempts = 3

    /// The one sentence every creation failure shows. Deliberately free of any host, domain, onion
    /// address, IP or port — those belong in the log, not in a dialog.
    static var failureMessage: String {
        NSLocalizedString("Unable to create link right now. Please check your network connection and try again.", comment: "alert message")
    }

    /// The attempt policy, separated from the chat core so a test can drive it with a fake error.
    static func run<R>(
        attempts: Int = PopopxCreationFailover.maximumAttempts,
        backoff: PopopxBackoff = .creationFailover,
        isRetryable: (Error) -> Bool,
        operation: () async -> Result<R, Error>
    ) async -> Result<R, Error> {
        var attempt = 0
        while true {
            attempt += 1
            let result = await operation()
            if case let .failure(error) = result,
               attempt < max(1, attempts),
               isRetryable(error) {
                try? await Task.sleep(for: backoff.delay(beforeAttempt: attempt + 1))
                continue
            }
            return result
        }
    }

    /// Production wrapper over the chat core: no dialog per attempt, one final answer.
    static func runCommand<R: ChatAPIResult>(_ cmd: ChatCommand, bgTask: Bool = true) async -> APIResult<R> {
        var attempt = 0
        while true {
            attempt += 1
            let r: APIResult<R> = await chatApiSendCmd(cmd, bgTask: bgTask)
            if case let .error(e) = r, attempt < maximumAttempts, retryableNetworkErrorAlert(e) != nil {
                try? await Task.sleep(for: PopopxBackoff.creationFailover.delay(beforeAttempt: attempt + 1))
                continue
            }
            return r
        }
    }
}

/// Connection handshakes fail over without a per-attempt dialog.
///
/// `chatApiSendCmdWithRetry` asks the user after *every* retryable network error, so a first
/// Connect tap that meets a late relay answer strands the chat on "Tap Connect to chat" behind a
/// Cancel/Retry alert the user has to answer by hand. The connect commands pass
/// `silentRetries: PopopxConnectFailover.maximumRetries` instead: a retryable network error
/// re-issues up to that many extra times after a short backoff while the caller's connecting state
/// stays on screen, and only a run that exhausts every attempt reaches the alert.
enum PopopxConnectFailover {
    /// The first tap plus two silent re-issues.
    static let maximumRetries = 2

    /// The attempt loop, separated from the chat core so a test can drive it with fake outcomes.
    /// `send` receives the attempt's `retryNum`; `shouldContinue` is asked before each re-issue and
    /// after the backoff (false stops the loop — the caller's progress was cancelled).
    static func run<R>(
        retries: Int = PopopxConnectFailover.maximumRetries,
        retryNum: Int32 = 0,
        backoff: PopopxBackoff = .connectFailover,
        sleep: (Duration) async -> Void = { _ = try? await Task.sleep(for: $0) },
        shouldContinue: () -> Bool = { true },
        isRetryable: (R) -> Bool,
        send: (Int32) async -> R
    ) async -> (result: R, retryNum: Int32) {
        var currentRetryNum = retryNum
        var attempt = 0
        while true {
            attempt += 1
            let result = await send(currentRetryNum)
            guard attempt <= max(0, retries), shouldContinue(), isRetryable(result) else {
                return (result, currentRetryNum)
            }
            await sleep(backoff.delay(beforeAttempt: attempt + 1))
            if !shouldContinue() { return (result, currentRetryNum) }
            currentRetryNum += 1
        }
    }
}

/// The fence for one command-lane job. The connect family and channel creation make the link
/// and relay round trips the link names before the core answers, so they run under
/// `PopopxTimeouts.connectFence` and `PopopxTimeouts.channelCreateCommandFence`; onboarding's
/// local profile/conditions commands sit under `PopopxTimeouts.onboardingCommandFence` so the
/// 30 s onboarding watchdog is the outer bound; every other command is one core wait and keeps
/// `PopopxTimeouts.ffiFence`.
func commandFence(_ cmd: ChatCommand) -> Duration {
    switch cmd {
    case .apiConnectPlan, .apiConnect, .apiConnectPreparedContact, .apiConnectPreparedGroup,
         .apiConnectContactViaAddress:
        return PopopxTimeouts.connectFence
    case .apiNewPublicGroup:
        return PopopxTimeouts.channelCreateCommandFence
    case .apiAddContact:
        return PopopxTimeouts.contactLinkCreateCommandFence
    case .createActiveUser, .apiAcceptConditions, .apiSetServerOperators:
        return PopopxTimeouts.onboardingCommandFence
    default:
        return PopopxTimeouts.ffiFence
    }
}

// Spec: spec/api.md#chatApiSendCmd
@inline(__always)
func chatApiSendCmd<R: ChatAPIResult>(_ cmd: ChatCommand, bgTask: Bool = true, bgDelay: Double? = nil, ctrl: chat_ctrl? = nil, retryNum: Int32 = 0, log: Bool = true) async -> APIResult<R> {
    guard ctrl != nil || hasChatCtrl() else {
        logger.error("chatSendCmd \(cmd.cmdType, privacy: .public) skipped: chat controller not initialized")
        return .error(.unexpectedResult(type: "chat_controller_uninitialized"))
    }
    // The core call blocks its thread for up to its own 15 s receive wait; it runs on the serial
    // command lane instead of whichever cooperative-pool thread picked the task up.
    do {
        return try await HaskellFFIExecutor.shared.runCommand("chat_send_cmd", fence: commandFence(cmd)) {
            chatApiSendCmdSync(cmd, bgTask: bgTask, bgDelay: bgDelay, ctrl: ctrl, retryNum: retryNum, log: log)
        }
    } catch {
        logger.error("chatSendCmd \(cmd.cmdType, privacy: .public) abandoned at the fence: \(String(describing: error), privacy: .public)")
        return .error(.unexpectedResult(type: "timeout"))
    }
}

@inline(__always)
func apiResult<R: ChatAPIResult>(_ res: APIResult<R>) throws -> R {
    switch res {
    case let .result(r): return r
    case let .error(e): throw e
    case let .invalid(type, _): throw ChatError.unexpectedResult(type: type)
    }
}

// Spec: spec/api.md#chatRecvMsg
//
// Left for the migration flows only (the app's message loop reads the receive lane). The
// blocking wait runs on the dedicated waiter queue so a 15 s receive cannot park a
// cooperative-pool thread or delay commands; a fence timeout reads as "no message yet" and the
// migration loop simply asks again.
func chatRecvMsg(_ ctrl: chat_ctrl? = nil) async -> APIResult<ChatEvent>? {
    try? await HaskellFFIExecutor.shared.runWaiter("chat_recv_msg") {
        withBGTask(bgDelay: msgDelay) { () -> APIResult<ChatEvent>? in
            recvPOPOPXMsg(ctrl)
        }
    }
}

func apiGetActiveUser(ctrl: chat_ctrl? = nil) throws -> User? {
    let r: APIResult<ChatResponse0> = chatApiSendCmdSync(.showActiveUser, ctrl: ctrl)
    switch r {
    case let .result(.activeUser(user)): return user
    case .error(.error(.noActiveUser)): return nil
    default: throw r.unexpected
    }
}

func apiCreateActiveUser(_ p: Profile?, pastTimestamp: Bool = false, ctrl: chat_ctrl? = nil) throws -> User {
    let r: ChatResponse0 = try chatSendCmdSync(.createActiveUser(profile: p, pastTimestamp: pastTimestamp), ctrl: ctrl)
    if case let .activeUser(user) = r { return user }
    throw r.unexpected
}

func apiGetActiveUserAsync(ctrl: chat_ctrl? = nil) async throws -> User? {
    let r: APIResult<ChatResponse0> = await chatApiSendCmd(.showActiveUser, ctrl: ctrl)
    switch r {
    case let .result(.activeUser(user)): return user
    case .error(.error(.noActiveUser)): return nil
    default: throw r.unexpected
    }
}

func apiCreateActiveUserAsync(_ p: Profile?, pastTimestamp: Bool = false, ctrl: chat_ctrl? = nil) async throws -> User {
    let r: APIResult<ChatResponse0> = await chatApiSendCmd(.createActiveUser(profile: p, pastTimestamp: pastTimestamp), ctrl: ctrl)
    switch r {
    case let .result(.activeUser(user)): return user
    default: throw r.unexpected
    }
}

func listUsers() throws -> [UserInfo] {
    return try listUsersResponse(chatSendCmdSync(.listUsers))
}

func listUsersAsync() async throws -> [UserInfo] {
    return try listUsersResponse(await chatSendCmd(.listUsers))
}

private func listUsersResponse(_ r: ChatResponse0) throws -> [UserInfo] {
    if case let .usersList(users) = r {
        return users.sorted { $0.user.chatViewName.compare($1.user.chatViewName) == .orderedAscending }
    }
    throw r.unexpected
}

func apiSetActiveUser(_ userId: Int64, viewPwd: String?) throws -> User {
    let r: ChatResponse0 = try chatSendCmdSync(.apiSetActiveUser(userId: userId, viewPwd: viewPwd))
    if case let .activeUser(user) = r { return user }
    throw r.unexpected
}

func apiSetActiveUserAsync(_ userId: Int64, viewPwd: String?) async throws -> User {
    let r: ChatResponse0 = try await chatSendCmd(.apiSetActiveUser(userId: userId, viewPwd: viewPwd))
    if case let .activeUser(user) = r { return user }
    throw r.unexpected
}

func apiSetAllContactReceipts(enable: Bool) async throws {
    try await sendCommandOkResp(.setAllContactReceipts(enable: enable))
}

func apiSetUserContactReceipts(_ userId: Int64, userMsgReceiptSettings: UserMsgReceiptSettings) async throws {
    try await sendCommandOkResp(.apiSetUserContactReceipts(userId: userId, userMsgReceiptSettings: userMsgReceiptSettings))
}

func apiSetUserGroupReceipts(_ userId: Int64, userMsgReceiptSettings: UserMsgReceiptSettings) async throws {
    try await sendCommandOkResp(.apiSetUserGroupReceipts(userId: userId, userMsgReceiptSettings: userMsgReceiptSettings))
}

func apiSetUserAutoAcceptMemberContacts(_ userId: Int64, enable: Bool) async throws {
    try await sendCommandOkResp(.apiSetUserAutoAcceptMemberContacts(userId: userId, enable: enable))
}

func apiSetUserAutoAcceptGroupInvitations(_ userId: Int64, enable: Bool) async throws {
    try await sendCommandOkResp(.apiSetUserAutoAcceptGroupInvitations(userId: userId, enable: enable))
}

func apiHideUser(_ userId: Int64, viewPwd: String) async throws -> User {
    try await setUserPrivacy_(.apiHideUser(userId: userId, viewPwd: viewPwd))
}

func apiUnhideUser(_ userId: Int64, viewPwd: String) async throws -> User {
    try await setUserPrivacy_(.apiUnhideUser(userId: userId, viewPwd: viewPwd))
}

func apiMuteUser(_ userId: Int64) async throws -> User {
    try await setUserPrivacy_(.apiMuteUser(userId: userId))
}

func apiUnmuteUser(_ userId: Int64) async throws -> User {
    try await setUserPrivacy_(.apiUnmuteUser(userId: userId))
}

func setUserPrivacy_(_ cmd: ChatCommand) async throws -> User {
    let r: ChatResponse1 = try await chatSendCmd(cmd)
    if case let .userPrivacy(_, updatedUser) = r { return updatedUser }
    throw r.unexpected
}

func apiDeleteUser(_ userId: Int64, _ delSMPQueues: Bool, viewPwd: String?) async throws {
    try await sendCommandOkResp(.apiDeleteUser(userId: userId, delSMPQueues: delSMPQueues, viewPwd: viewPwd))
}

func apiStartChat(ctrl: chat_ctrl? = nil) throws -> Bool {
    let r: ChatResponse0 = try chatSendCmdSync(.startChat(mainApp: true, enableSndFiles: true), ctrl: ctrl)
    switch r {
    case .chatStarted: return true
    case .chatRunning: return false
    default: throw r.unexpected
    }
}

func apiCheckChatRunning() throws -> Bool {
    let r: ChatResponse0 = try chatSendCmdSync(.checkChatRunning)
    switch r {
    case .chatRunning: return true
    case .chatStopped: return false
    default: throw r.unexpected
    }
}

func apiStartChatAsync(ctrl: chat_ctrl? = nil) async throws -> Bool {
    let r: ChatResponse0 = try await chatSendCmd(.startChat(mainApp: true, enableSndFiles: true), ctrl: ctrl)
    switch r {
    case .chatStarted: return true
    case .chatRunning: return false
    default: throw r.unexpected
    }
}

func apiCheckChatRunningAsync() async throws -> Bool {
    let r: ChatResponse0 = try await chatSendCmd(.checkChatRunning)
    switch r {
    case .chatRunning: return true
    case .chatStopped: return false
    default: throw r.unexpected
    }
}

func apiStopChat() async throws {
    let r: ChatResponse0 = try await chatSendCmd(.apiStopChat)
    switch r {
    case .chatStopped: return
    default: throw r.unexpected
    }
}

// Spec: spec/architecture.md#apiActivateChat
func apiActivateChat() {
    guard hasChatCtrl() else {
        logger.error("apiActivateChat: chat controller not initialized")
        return
    }
    chatReopenStore()
    do {
        try sendCommandOkRespSync(.apiActivateChat(restoreChat: true))
        // The store is open again and the chat is active: the restore edge that fired while the app
        // was suspended only deferred its queue flush (`needsResumeFlush`) — hand the queue back now.
        PopopxChatFlushGate.shared.storeOpened()
        popopxResumeOutboundQueueFlushIfNeeded()
    } catch {
        logger.error("apiActivateChat error: \(responseError(error))")
    }
}

// Spec: spec/architecture.md#apiSuspendChat
func apiSuspendChat(timeoutMicroseconds: Int) {
    guard ChatModel.shared.currentUser != nil else {
        pendingProfileRestoreGroupDefault.set(true)
        PopopxMeshLog.route.notice("apiSuspendChat skipped before profile creation")
        return
    }
    guard hasChatCtrl() else {
        logger.error("apiSuspendChat: chat controller not initialized")
        return
    }
    do {
        try sendCommandOkRespSync(.apiSuspendChat(timeoutMicroseconds: timeoutMicroseconds))
    } catch {
        logger.error("apiSuspendChat error: \(responseError(error))")
    }
}

// Spec: spec/services/files.md#apiSetAppFilePaths
func apiSetAppFilePaths(filesFolder: String, tempFolder: String, assetsFolder: String, ctrl: chat_ctrl? = nil) throws {
    let r: ChatResponse2 = try chatSendCmdSync(.apiSetAppFilePaths(filesFolder: filesFolder, tempFolder: tempFolder, assetsFolder: assetsFolder), ctrl: ctrl)
    if case .cmdOk = r { return }
    throw r.unexpected
}

// Spec: spec/services/files.md#apiSetEncryptLocalFiles
func apiSetEncryptLocalFiles(_ enable: Bool) throws {
    try sendCommandOkRespSync(.apiSetEncryptLocalFiles(enable: enable))
}

func apiSaveAppSettings(settings: AppSettings) throws {
    try sendCommandOkRespSync(.apiSaveSettings(settings: settings))
}

func apiGetAppSettings(settings: AppSettings) throws -> AppSettings {
    let r: ChatResponse2 = try chatSendCmdSync(.apiGetSettings(settings: settings))
    if case let .appSettings(settings) = r { return settings }
    throw r.unexpected
}

func apiExportArchive(config: ArchiveConfig) async throws -> [ArchiveError] {
    let r: ChatResponse2 = try await chatSendCmd(.apiExportArchive(config: config))
    if case let .archiveExported(archiveErrors) = r { return archiveErrors }
    throw r.unexpected
}

func apiImportArchive(config: ArchiveConfig) async throws -> [ArchiveError] {
    let r: ChatResponse2 = try await chatSendCmd(.apiImportArchive(config: config))
    if case let .archiveImported(archiveErrors) = r { return archiveErrors }
    throw r.unexpected
}

func apiDeleteStorage() async throws {
    try await sendCommandOkResp(.apiDeleteStorage)
}

func apiStorageEncryption(currentKey: String = "", newKey: String = "") async throws {
    try await sendCommandOkResp(.apiStorageEncryption(config: DBEncryptionConfig(currentKey: currentKey, newKey: newKey)))
}

func testStorageEncryption(key: String, ctrl: chat_ctrl? = nil) async throws {
    try await sendCommandOkResp(.testStorageEncryption(key: key), ctrl: ctrl)
}

func apiGetChats() throws -> [ChatData] {
    let userId = try currentUserId("apiGetChats")
    return try apiChatsResponse(chatSendCmdSync(.apiGetChats(userId: userId)))
}

func apiGetChatsAsync() async throws -> [ChatData] {
    let userId = try currentUserId("apiGetChats")
    return try apiChatsResponse(await chatSendCmd(.apiGetChats(userId: userId)))
}

private func apiChatsResponse(_ r: ChatResponse0) throws -> [ChatData] {
    if case let .apiChats(_, chats) = r { return chats }
    throw r.unexpected
}

func apiGetChatTags() throws -> [ChatTag] {
    let userId = try currentUserId("apiGetChatTags")
    let r: ChatResponse0 = try chatSendCmdSync(.apiGetChatTags(userId: userId))
    if case let .chatTags(_, tags) = r { return tags }
    throw r.unexpected
}

func apiGetChatTagsAsync() async throws -> [ChatTag] {
    let userId = try currentUserId("apiGetChatTags")
    let r: ChatResponse0 = try await chatSendCmd(.apiGetChatTags(userId: userId))
    if case let .chatTags(_, tags) = r { return tags }
    throw r.unexpected
}

let loadItemsPerPage = 50

func apiGetChat(chatId: ChatId, scope: GroupChatScope?, contentTag: MsgContentTag? = nil, pagination: ChatPagination, search: String = "") async throws -> (Chat, NavigationInfo) {
    let r: ChatResponse0 = try await chatSendCmd(.apiGetChat(chatId: chatId, scope: scope, contentTag: contentTag, pagination: pagination, search: search))
    if case let .apiChat(_, chat, navInfo) = r { return (Chat.init(chat), navInfo ?? NavigationInfo()) }
    throw r.unexpected
}

func apiGetChatContentTypes(chatId: ChatId, scope: GroupChatScope? = nil) async throws -> [MsgContentTag] {
    let r: ChatResponse0 = try await chatSendCmd(.apiGetChatContentTypes(chatId: chatId, scope: scope))
    if case let .chatContentTypes(types) = r { return types.filter { if case .unknown = $0 { return false }; return true } }
    throw r.unexpected
}

func loadChat(chat: Chat, im: ItemsModel, contentTag: MsgContentTag? = nil, search: String = "", clearItems: Bool = true) async {
    await loadChat(chatId: chat.chatInfo.id, im: im, contentTag: contentTag, search: search, clearItems: clearItems)
}

func loadChat(chatId: ChatId, im: ItemsModel, contentTag: MsgContentTag? = nil, search: String = "", openAroundItemId: ChatItem.ID? = nil, clearItems: Bool = true) async {
    // The takeover point of the POPOPX anti-theft module four (the simulated smoke bomb). It must sit before the clearing below:
    // `apiLoadMessages` first empties `reversedChatItems` and then fetches from the database, and the fake messages are not in the database at all,
    // so fetching once levels this layer flat on the spot. When it returns false (not loaded, the switch is off, this chatId is not one it created)
    // this line is nothing at all, and the normal path does not change by a single byte.
    if await PopopxDecoyProfileGenerator.hostTakeover(
        chatId: chatId,
        im: im,
        contentTag: contentTag,
        search: search,
        openAroundItemId: openAroundItemId
    ) { return }
    await MainActor.run {
        if clearItems {
            im.reversedChatItems = []
            im.chatState.clear()
        }
    }
    await apiLoadMessages(
        chatId,
        im,
        ( // pagination
            openAroundItemId != nil
            ? .around(chatItemId: openAroundItemId!, count: loadItemsPerPage)
            : (
                contentTag == nil && search == ""
                ? .initial(count: loadItemsPerPage) : .last(count: loadItemsPerPage)
            )
        ),
        contentTag,
        search,
        openAroundItemId,
        { 0...0 }
    )
}

func apiGetChatItemInfo(type: ChatType, id: Int64, scope: GroupChatScope?, itemId: Int64) async throws -> (AChatItem, ChatItemInfo) {
    let r: ChatResponse0 = try await chatSendCmd(.apiGetChatItemInfo(type: type, id: id, scope: scope, itemId: itemId))
    if case let .chatItemInfo(_, aci, chatItemInfo) = r { return (aci, chatItemInfo) }
    throw r.unexpected
}

func apiPlanForwardChatItems(type: ChatType, id: Int64, scope: GroupChatScope?, itemIds: [Int64]) async throws -> ([Int64], ForwardConfirmation?) {
    let r: ChatResponse1 = try await chatSendCmd(.apiPlanForwardChatItems(fromChatType: type, fromChatId: id, fromScope: scope, itemIds: itemIds))
    if case let .forwardPlan(_, chatItemIds, forwardConfimation) = r { return (chatItemIds, forwardConfimation) }
    throw r.unexpected
}

func apiShareChatMsgContent(shareChatType: ChatType, shareChatId: Int64, toChatType: ChatType, toChatId: Int64, toScope: GroupChatScope?, sendAsGroup: Bool) async throws -> MsgContent {
    let r: ChatResponse1 = try await chatSendCmd(.apiShareChatMsgContent(shareChatType: shareChatType, shareChatId: shareChatId, toChatType: toChatType, toChatId: toChatId, toScope: toScope, sendAsGroup: sendAsGroup))
    if case let .chatMsgContent(_, mc) = r { return mc }
    throw r.unexpected
}

func apiShareMyAddress(toChatType: ChatType, toChatId: Int64, toScope: GroupChatScope?, sendAsGroup: Bool) async throws -> MsgContent {
    let r: ChatResponse1 = try await chatSendCmd(.apiShareMyAddress(toChatType: toChatType, toChatId: toChatId, toScope: toScope, sendAsGroup: sendAsGroup))
    if case let .chatMsgContent(_, mc) = r { return mc }
    throw r.unexpected
}

func apiForwardChatItems(toChatType: ChatType, toChatId: Int64, toScope: GroupChatScope?, sendAsGroup: Bool = false, fromChatType: ChatType, fromChatId: Int64, fromScope: GroupChatScope?, itemIds: [Int64], ttl: Int?) async -> [ChatItem]? {
    let cmd: ChatCommand = .apiForwardChatItems(toChatType: toChatType, toChatId: toChatId, toScope: toScope, sendAsGroup: sendAsGroup, fromChatType: fromChatType, fromChatId: fromChatId, fromScope: fromScope, itemIds: itemIds, ttl: ttl)
    return await processSendMessageCmd(toChatType: toChatType, cmd: cmd)
}

func apiCreateChatTag(tag: ChatTagData) async throws -> [ChatTag] {
    let r: ChatResponse0 = try await chatSendCmd(.apiCreateChatTag(tag: tag))
    if case let .chatTags(_, userTags) = r {
        return userTags
    }
    throw r.unexpected
}

func apiSetChatTags(type: ChatType, id: Int64, tagIds: [Int64]) async throws -> ([ChatTag], [Int64]) {
    let r: ChatResponse0 = try await chatSendCmd(.apiSetChatTags(type: type, id: id, tagIds: tagIds))
    if case let .tagsUpdated(_, userTags, chatTags) = r {
        return (userTags, chatTags)
    }
    throw r.unexpected
}

func apiDeleteChatTag(tagId: Int64) async throws  {
    try await sendCommandOkResp(.apiDeleteChatTag(tagId: tagId))
}

func apiUpdateChatTag(tagId: Int64, tag: ChatTagData) async throws  {
    try await sendCommandOkResp(.apiUpdateChatTag(tagId: tagId, tagData: tag))
}

func apiReorderChatTags(tagIds: [Int64]) async throws {
    try await sendCommandOkResp(.apiReorderChatTags(tagIds: tagIds))
}

func apiSendMessages(type: ChatType, id: Int64, scope: GroupChatScope?, sendAsGroup: Bool = false, live: Bool = false, ttl: Int? = nil, sign: Bool = false, composedMessages: [ComposedMessage], silentRecoverableErrors: Bool = false) async -> [ChatItem]? {
    let cmd: ChatCommand = .apiSendMessages(type: type, id: id, scope: scope, sendAsGroup: sendAsGroup, live: live, ttl: ttl, sign: sign, composedMessages: composedMessages)
    return await processSendMessageCmd(toChatType: type, cmd: cmd, silentRecoverableErrors: silentRecoverableErrors)
}

private func processSendMessageCmd(toChatType: ChatType, cmd: ChatCommand, silentRecoverableErrors: Bool = false) async -> [ChatItem]? {
    if toChatType == .direct,
       case let .apiSendMessages(type: _, id: contactId, scope: _, sendAsGroup: _, live: _, ttl: _, sign: _, composedMessages: composedMessages) = cmd,
       PopopxMeshBridgeIncomingChats.shared.isBridgeIncoming(contactId),
       let text = composedMessages.first?.msgContent.text {
        return await popopxBridgeIncomingSendText(contactId: contactId, text: text)
    }
    if toChatType == .direct,
       case let .apiSendMessages(type: _, id: contactId, scope: _, sendAsGroup: _, live: _, ttl: _, sign: _, composedMessages: composedMessages) = cmd,
       PopopxHardwareContactDirectory.contains(contactId) {
        return await popopxHardwareSendText(contactId: contactId, text: composedMessages.first?.msgContent.text ?? "")
    }
    let chatModel = ChatModel.shared
    let r: APIResult<ChatResponse1>
    if toChatType == .direct {
        let traceStarted = Date()
        let traceContactId: Int64
        if case let .apiSendMessages(type: _, id: contactId, scope: _, sendAsGroup: _, live: _, ttl: _, sign: _, composedMessages: _) = cmd {
            traceContactId = contactId
        } else {
            traceContactId = 0
        }
        let traceNet: String = await MainActor.run {
            let info = ChatModel.shared.networkInfo
            return "\(info.networkType.rawValue)/\(info.online ? 1 : 0)"
        }
        var cItem: ChatItem? = nil
        let endTask = beginBGTask({
            if let cItem = cItem {
                // looked up on the main queue instead of capturing chatModel: this handler is @Sendable
                DispatchQueue.main.async {
                    ChatModel.shared.messageDelivery.removeValue(forKey: cItem.id)
                }
            }
        })
        r = await chatApiSendCmd(cmd, bgTask: false)
        if case let .result(.newChatItems(_, aChatItems)) = r {
            let cItems = aChatItems.map { $0.chatItem }
            PopopxMeshLog.route.notice(
                "📡 SMP send ok contact=\(traceContactId, privacy: .public) items=\(cItems.count, privacy: .public) item=\(cItems.last?.id ?? -1, privacy: .public) ms=\(Int(Date().timeIntervalSince(traceStarted) * 1000), privacy: .public) net=\(traceNet, privacy: .public) status=\(String(describing: cItems.last?.meta.itemStatus), privacy: .public)"
            )
            if let cItemLast = cItems.last {
                cItem = cItemLast
                chatModel.messageDelivery[cItemLast.id] = endTask
                if case let .apiSendMessages(type: _, id: contactId, scope: _, sendAsGroup: _, live: _, ttl: _, sign: _, composedMessages: composedMessages) = cmd,
                   let text = composedMessages.first?.msgContent.text,
                   let rawSharedMsgId = cItemLast.meta.itemSharedMsgId?
                    .trimmingCharacters(in: .whitespacesAndNewlines),
                   !rawSharedMsgId.isEmpty {
                    Task {
                        await PopopxMeshReverseHost.shared.handleRemoteDirectReply(
                            contactId: contactId,
                            text: text,
                            messageId: rawSharedMsgId
                        )
                    }
                }
            }
            return cItems
        }
        PopopxMeshLog.route.error(
            "📡 SMP send failed contact=\(traceContactId, privacy: .public) ms=\(Int(Date().timeIntervalSince(traceStarted) * 1000), privacy: .public) net=\(traceNet, privacy: .public) response=\(r.responseType, privacy: .public)"
        )
        if PopopxQueueFlushRecovery.shouldSilenceSendFailure(
            silentRecoverableErrors: silentRecoverableErrors,
            failure: popopxQueueFlushFailure(r.unexpected)
        ) {
            logger.error("send message deferred (queue flush): \(String(describing: r.unexpected))")
        } else if let networkErrorAlert = networkErrorAlert(r) {
            await MainActor.run { showAlert(networkErrorAlert) }
        } else {
            sendMessageErrorAlert(r.unexpected)
        }
        endTask()
        return nil
    } else {
        r = await chatApiSendCmd(cmd, bgDelay: msgDelay)
        if case let .result(.newChatItems(_, aChatItems)) = r {
            return aChatItems.map { $0.chatItem }
        }
        if PopopxQueueFlushRecovery.shouldSilenceSendFailure(
            silentRecoverableErrors: silentRecoverableErrors,
            failure: popopxQueueFlushFailure(r.unexpected)
        ) {
            logger.error("send message deferred (queue flush): \(String(describing: r.unexpected))")
        } else {
            sendMessageErrorAlert(r.unexpected)
        }
        return nil
    }
}

func apiCreateChatItems(noteFolderId: Int64, composedMessages: [ComposedMessage]) async -> [ChatItem]? {
    let r: APIResult<ChatResponse1> = await chatApiSendCmd(.apiCreateChatItems(noteFolderId: noteFolderId, composedMessages: composedMessages))
    if case let .result(.newChatItems(_, aChatItems)) = r { return aChatItems.map { $0.chatItem } }
    createChatItemsErrorAlert(r.unexpected)
    return nil
}

func apiReportMessage(groupId: Int64, chatItemId: Int64, reportReason: ReportReason, reportText: String) async -> [ChatItem]? {
    let r: APIResult<ChatResponse1> = await chatApiSendCmd(.apiReportMessage(groupId: groupId, chatItemId: chatItemId, reportReason: reportReason, reportText: reportText))
    if case let .result(.newChatItems(_, aChatItems)) = r { return aChatItems.map { $0.chatItem } }

    logger.error("apiReportMessage error: \(String(describing: r), privacy: .private)")
    AlertManager.shared.showAlertMsg(
        title: "Error creating report",
        message: "Error: \(responseError(r.unexpected))"
    )
    return nil
}

private func sendMessageErrorAlert(_ r: ChatError) {
    logger.error("send message error: \(String(describing: r), privacy: .private)")
    AlertManager.shared.showAlertMsg(
        title: "Error sending message",
        message: "Error: \(responseError(r))"
    )
}

/// Reduces the chat core's `ChatError` to the shape `PopopxQueueFlushRecovery` classifies. Only the
/// errors a network-restore queue flush is expected to recover from keep a case; protocol refusals
/// and everything else still alert.
private func popopxQueueFlushFailure(_ e: ChatError) -> PopopxQueueFlushFailure {
    switch e {
    case let .errorStore(.dBException(message)):
        return .databaseException(message)
    case .error(.chatNotStarted):
        return .chatNotStarted
    case .error(.contactNotReady), .errorStore(.contactNotReady):
        return .contactNotReady
    case let .errorAgent(.BROKER(_, brokerErr)):
        return .broker(.init(brokerErr))
    case let .errorAgent(.SMP(_, .PROXY(.BROKER(brokerErr)))):
        return .smpProxyBroker(.init(brokerErr))
    case .errorAgent(.SMP(_, _)):
        return .protocolRejection
    case let .errorAgent(.PROXY(_, _, .protocolError(.PROXY(.BROKER(brokerErr))))):
        return .proxyProtocolProxyBroker(.init(brokerErr))
    case .errorAgent(.PROXY(_, _, _)):
        return .protocolRejection
    default:
        return .other
    }
}

private extension PopopxQueueFlushFailure.Broker {
    init(_ error: BrokerErrorType) {
        switch error {
        case .NETWORK: self = .network
        case .TIMEOUT: self = .timeout
        default: self = .rejected
        }
    }
}

private func createChatItemsErrorAlert(_ r: ChatError) {
    logger.error("apiCreateChatItems error: \(String(describing: r), privacy: .private)")
    AlertManager.shared.showAlertMsg(
        title: "Error creating message",
        message: "Error: \(responseError(r))"
    )
}

func apiUpdateChatItem(type: ChatType, id: Int64, scope: GroupChatScope?, itemId: Int64, updatedMessage: UpdatedMessage, live: Bool = false) async throws -> ChatItem {
    let r: ChatResponse1 = try await chatSendCmd(.apiUpdateChatItem(type: type, id: id, scope: scope, itemId: itemId, updatedMessage: updatedMessage, live: live), bgDelay: msgDelay)
    switch r {
    case let .chatItemUpdated(_, aChatItem): return aChatItem.chatItem
    case let .chatItemNotChanged(_, aChatItem): return aChatItem.chatItem
    default: throw r.unexpected
    }
}

func apiChatItemReaction(type: ChatType, id: Int64, scope: GroupChatScope?, itemId: Int64, add: Bool, reaction: MsgReaction) async throws -> ChatItem {
    let r: ChatResponse1 = try await chatSendCmd(.apiChatItemReaction(type: type, id: id, scope: scope, itemId: itemId, add: add, reaction: reaction), bgDelay: msgDelay)
    if case let .chatItemReaction(_, _, reaction) = r { return reaction.chatReaction.chatItem }
    throw r.unexpected
}

func apiGetReactionMembers(groupId: Int64, itemId: Int64, reaction: MsgReaction) async throws -> [MemberReaction] {
    let userId = try currentUserId("apiGetReactionMemebers")
    let r: ChatResponse1 = try await chatSendCmd(.apiGetReactionMembers(userId: userId, groupId: groupId, itemId: itemId, reaction: reaction ))
    if case let .reactionMembers(_, memberReactions) = r { return memberReactions }
    throw r.unexpected
}

func apiDeleteChatItems(type: ChatType, id: Int64, scope: GroupChatScope?, itemIds: [Int64], mode: CIDeleteMode) async throws -> [ChatItemDeletion] {
    let r: ChatResponse1 = try await chatSendCmd(.apiDeleteChatItem(type: type, id: id, scope: scope, itemIds: itemIds, mode: mode), bgDelay: msgDelay)
    if case let .chatItemsDeleted(_, items, _) = r { return items }
    throw r.unexpected
}

func apiDeleteMemberChatItems(groupId: Int64, itemIds: [Int64]) async throws -> [ChatItemDeletion] {
    let r: ChatResponse1 = try await chatSendCmd(.apiDeleteMemberChatItem(groupId: groupId, itemIds: itemIds), bgDelay: msgDelay)
    if case let .chatItemsDeleted(_, items, _) = r { return items }
    throw r.unexpected
}

func apiArchiveReceivedReports(groupId: Int64) async throws -> ChatResponse1 {
    let r: ChatResponse1 = try await chatSendCmd(.apiArchiveReceivedReports(groupId: groupId), bgDelay: msgDelay)
    if case .groupChatItemsDeleted = r { return r }
    throw r.unexpected
}

func apiDeleteReceivedReports(groupId: Int64, itemIds: [Int64], mode: CIDeleteMode) async throws -> [ChatItemDeletion] {
    let r: ChatResponse1 = try await chatSendCmd(.apiDeleteReceivedReports(groupId: groupId, itemIds: itemIds, mode: mode), bgDelay: msgDelay)
    if case let .chatItemsDeleted(_, chatItemDeletions, _) = r { return chatItemDeletions }
    throw r.unexpected
}

func apiGetNtfToken() -> (DeviceToken?, NtfTknStatus?, NotificationsMode, String?) {
    let r: APIResult<ChatResponse2> = chatApiSendCmdSync(.apiGetNtfToken)
    switch r {
    case let .result(.ntfToken(token, status, ntfMode, ntfServer)): return (token, status, ntfMode, ntfServer)
    case .error(.errorAgent(.CMD(.PROHIBITED, _))): return (nil, nil, .off, nil)
    default:
        logger.debug("apiGetNtfToken response: \(String(describing: r))")
        return (nil, nil, .off, nil)
    }
}

func apiGetNtfTokenAsync() async -> (DeviceToken?, NtfTknStatus?, NotificationsMode, String?) {
    do {
        let r: ChatResponse2 = try await chatSendCmd(.apiGetNtfToken)
        if case let .ntfToken(token, status, ntfMode, ntfServer) = r {
            return (token, status, ntfMode, ntfServer)
        }
        logger.debug("apiGetNtfTokenAsync response: \(String(describing: r))")
        return (nil, nil, .off, nil)
    } catch let error as ChatError {
        if case .errorAgent(.CMD(.PROHIBITED, _)) = error { return (nil, nil, .off, nil) }
        logger.debug("apiGetNtfTokenAsync error: \(String(describing: error))")
        return (nil, nil, .off, nil)
    } catch {
        logger.debug("apiGetNtfTokenAsync error: \(String(describing: error))")
        return (nil, nil, .off, nil)
    }
}

func apiRegisterToken(token: DeviceToken, notificationMode: NotificationsMode) async throws -> NtfTknStatus {
    let r: ChatResponse2 = try await chatSendCmd(.apiRegisterToken(token: token, notificationMode: notificationMode))
    if case let .ntfTokenStatus(status) = r { return status }
    throw r.unexpected
}

func registerToken(token: DeviceToken) {
    let m = ChatModel.shared
    let mode = m.notificationMode
    if mode != .off && !m.tokenRegistered {
        m.tokenRegistered = true
        logger.debug("registerToken \(mode.rawValue)")
        Task {
            do {
                let status = try await apiRegisterToken(token: token, notificationMode: mode)
                await MainActor.run {
                    m.tokenStatus = status
                    if !status.workingToken {
                        m.reRegisterTknStatus = status
                    }
                }
            } catch let error {
                logger.error("registerToken apiRegisterToken error: \(responseError(error))")
            }
        }
    }
}

func tokenStatusInfo(_ status: NtfTknStatus, register: Bool) -> String {
    String.localizedStringWithFormat(NSLocalizedString("Token status: %@.", comment: "token status"), status.text)
    + "\n" + status.info(register: register)
}

func reRegisterToken(token: DeviceToken) {
    let m = ChatModel.shared
    let mode = m.notificationMode
    logger.debug("reRegisterToken \(mode.rawValue)")
    Task {
        do {
            let status = try await apiRegisterToken(token: token, notificationMode: mode)
            await MainActor.run {
                m.tokenStatus = status
                showAlert(
                    status.workingToken
                    ? NSLocalizedString("Notifications status", comment: "alert title")
                    : NSLocalizedString("Notifications error", comment: "alert title"),
                    message: tokenStatusInfo(status, register: false)
                )
            }
        } catch let error {
            logger.error("reRegisterToken apiRegisterToken error: \(responseError(error))")
            await MainActor.run {
                showAlert(
                    NSLocalizedString("Error registering for notifications", comment: "alert title"),
                    message: responseError(error)
                )
            }
        }
    }
}

func apiVerifyToken(token: DeviceToken, nonce: String, code: String) async throws {
    try await sendCommandOkResp(.apiVerifyToken(token: token, nonce: nonce, code: code))
}

func apiCheckToken(token: DeviceToken) async throws -> NtfTknStatus {
    let r: ChatResponse2 = try await chatSendCmd(.apiCheckToken(token: token))
    if case let .ntfTokenStatus(status) = r { return status }
    throw r.unexpected
}

func apiDeleteToken(token: DeviceToken) async throws {
    try await sendCommandOkResp(.apiDeleteToken(token: token))
}

func testProtoServer(server: String) async throws -> Result<(), ProtocolTestFailure> {
    let userId = try currentUserId("testProtoServer")
    let r: ChatResponse0 = try await chatSendCmd(.apiTestProtoServer(userId: userId, server: server))
    if case let .serverTestResult(_, _, testFailure) = r {
        if let t = testFailure {
            return .failure(t)
        }
        return .success(())
    }
    throw r.unexpected
}

func testChatRelay(address: String) async throws -> (RelayProfile?, RelayTestFailure?) {
    let userId = try currentUserId("testChatRelay")
    let r: ChatResponse0 = try await chatSendCmd(.apiTestChatRelay(userId: userId, address: address))
    if case let .chatRelayTestResult(_, relayProfile, relayTestFailure) = r {
        return (relayProfile, relayTestFailure)
    }
    throw r.unexpected
}

func getServerOperators() async throws -> ServerOperatorConditions {
    let r: ChatResponse0 = try await chatSendCmd(.apiGetServerOperators)
    if case let .serverOperatorConditions(conditions) = r { return conditions }
    logger.error("getServerOperators error: \(String(describing: r))")
    throw r.unexpected
}

func getServerOperatorsSync() throws -> ServerOperatorConditions {
    let r: ChatResponse0 = try chatSendCmdSync(.apiGetServerOperators)
    if case let .serverOperatorConditions(conditions) = r { return conditions }
    logger.error("getServerOperators error: \(String(describing: r))")
    throw r.unexpected
}

func setServerOperators(operators: [ServerOperator]) async throws -> ServerOperatorConditions {
    let r: ChatResponse0 = try await chatSendCmd(.apiSetServerOperators(operators: operators))
    if case let .serverOperatorConditions(conditions) = r { return conditions }
    logger.error("setServerOperators error: \(String(describing: r))")
    throw r.unexpected
}

func getUserServers() async throws -> [UserOperatorServers] {
    let userId = try currentUserId("getUserServers")
    let r: ChatResponse0 = try await chatSendCmd(.apiGetUserServers(userId: userId))
    if case let .userServers(_, userServers) = r { return userServers }
    logger.error("getUserServers error: \(String(describing: r))")
    throw r.unexpected
}

func setUserServers(userServers: [UserOperatorServers]) async throws {
    let userId = try currentUserId("setUserServers")
    let r: ChatResponse2 = try await chatSendCmd(.apiSetUserServers(userId: userId, userServers: userServers))
    if case .cmdOk = r { return }
    logger.error("setUserServers error: \(String(describing: r))")
    throw r.unexpected
}

func validateServers(userServers: [UserOperatorServers]) async throws -> ([UserServersError], [UserServersWarning]) {
    let userId = try currentUserId("validateServers")
    let r: ChatResponse0 = try await chatSendCmd(.apiValidateServers(userId: userId, userServers: userServers))
    if case let .userServersValidation(_, serverErrors, serverWarnings) = r { return (serverErrors, serverWarnings) }
    logger.error("validateServers error: \(String(describing: r))")
    throw r.unexpected
}

func getUsageConditions() async throws -> (UsageConditions, String?, UsageConditions?) {
    let r: ChatResponse0 = try await chatSendCmd(.apiGetUsageConditions)
    if case let .usageConditions(usageConditions, conditionsText, acceptedConditions) = r { return (usageConditions, conditionsText, acceptedConditions) }
    logger.error("getUsageConditions error: \(String(describing: r))")
    throw r.unexpected
}

func setConditionsNotified(conditionsId: Int64) async throws {
    let r: ChatResponse2 = try await chatSendCmd(.apiSetConditionsNotified(conditionsId: conditionsId))
    if case .cmdOk = r { return }
    logger.error("setConditionsNotified error: \(String(describing: r))")
    throw r.unexpected
}

func acceptConditions(conditionsId: Int64, operatorIds: [Int64]) async throws -> ServerOperatorConditions {
    let r: ChatResponse0 = try await chatSendCmd(.apiAcceptConditions(conditionsId: conditionsId, operatorIds: operatorIds))
    if case let .serverOperatorConditions(conditions) = r { return conditions }
    logger.error("acceptConditions error: \(String(describing: r))")
    throw r.unexpected
}

func getChatItemTTL() throws -> ChatItemTTL {
    let userId = try currentUserId("getChatItemTTL")
    return try chatItemTTLResponse(chatSendCmdSync(.apiGetChatItemTTL(userId: userId)))
}

func getChatItemTTLAsync() async throws -> ChatItemTTL {
    let userId = try currentUserId("getChatItemTTLAsync")
    return try chatItemTTLResponse(await chatSendCmd(.apiGetChatItemTTL(userId: userId)))
}

private func chatItemTTLResponse(_ r: ChatResponse0) throws -> ChatItemTTL {
    if case let .chatItemTTL(_, chatItemTTL) = r {
        if let ttl = chatItemTTL {
            return ChatItemTTL(ttl)
        } else {
            throw RuntimeError("chatItemTTLResponse: invalid ttl")
        }
    }
    throw r.unexpected
}

func setChatItemTTL(_ chatItemTTL: ChatItemTTL) async throws {
    let userId = try currentUserId("setChatItemTTL")
    try await sendCommandOkResp(.apiSetChatItemTTL(userId: userId, seconds: chatItemTTL.seconds))
}

func setChatTTL(chatType: ChatType, id: Int64, _ chatItemTTL: ChatTTL) async throws {
    let userId = try currentUserId("setChatItemTTL")
    try await sendCommandOkResp(.apiSetChatTTL(userId: userId, type: chatType, id: id, seconds: chatItemTTL.value))
}

func getNetworkConfig() async throws -> NetCfg? {
    let r: ChatResponse0 = try await chatSendCmd(.apiGetNetworkConfig)
    if case let .networkConfig(cfg) = r { return cfg }
    throw r.unexpected
}

func setNetworkConfig(_ cfg: NetCfg, ctrl: chat_ctrl? = nil) throws {
    let r: ChatResponse2 = try chatSendCmdSync(.apiSetNetworkConfig(networkConfig: cfg), ctrl: ctrl)
    if case .cmdOk = r { return }
    throw r.unexpected
}

func apiSetNetworkInfo(_ networkInfo: UserNetworkInfo) throws {
    let r: ChatResponse2 = try chatSendCmdSync(.apiSetNetworkInfo(networkInfo: networkInfo))
    if case .cmdOk = r { return }
    throw r.unexpected
}

func reconnectAllServers() async throws {
    try await sendCommandOkResp(.reconnectAllServers)
}

func reconnectServer(smpServer: String) async throws {
    let userId = try currentUserId("reconnectServer")
    try await sendCommandOkResp(.reconnectServer(userId: userId, smpServer: smpServer))
}

func apiSetChatSettings(type: ChatType, id: Int64, chatSettings: ChatSettings) async throws {
    try await sendCommandOkResp(.apiSetChatSettings(type: type, id: id, chatSettings: chatSettings))
}

func apiSetMemberSettings(_ groupId: Int64, _ groupMemberId: Int64, _ memberSettings: GroupMemberSettings) async throws {
    try await sendCommandOkResp(.apiSetMemberSettings(groupId: groupId, groupMemberId: groupMemberId, memberSettings: memberSettings))
}

func apiGetUpdatedGroupLinkData(_ groupId: Int64) async -> GroupInfo? {
    let r: APIResult<ChatResponse0> = await chatApiSendCmd(.apiGetUpdatedGroupLinkData(groupId: groupId))
    if case let .result(.groupInfo(_, groupInfo)) = r { return groupInfo }
    return nil
}

func apiContactInfo(_ contactId: Int64) async throws -> (ConnectionStats?, Profile?) {
    let r: ChatResponse0 = try await chatSendCmd(.apiContactInfo(contactId: contactId))
    if case let .contactInfo(_, _, connStats, customUserProfile) = r { return (connStats, customUserProfile) }
    throw r.unexpected
}

func apiGroupMemberInfoSync(_ groupId: Int64, _ groupMemberId: Int64) throws -> (GroupMember, ConnectionStats?) {
    let r: ChatResponse0 = try chatSendCmdSync(.apiGroupMemberInfo(groupId: groupId, groupMemberId: groupMemberId))
    if case let .groupMemberInfo(_, _, member, connStats_) = r { return (member, connStats_) }
    throw r.unexpected
}

func apiGroupMemberInfo(_ groupId: Int64, _ groupMemberId: Int64) async throws -> (GroupMember, ConnectionStats?) {
    let r: ChatResponse0 = try await chatSendCmd(.apiGroupMemberInfo(groupId: groupId, groupMemberId: groupMemberId))
    if case let .groupMemberInfo(_, _, member, connStats_) = r { return (member, connStats_) }
    throw r.unexpected
}

func apiContactQueueInfo(_ contactId: Int64) async throws -> (RcvMsgInfo?, ServerQueueInfo)? {
    let r: APIResult<ChatResponse0>? = await chatApiSendCmdWithRetry(.apiContactQueueInfo(contactId: contactId))
    if case let .result(.queueInfo(_, rcvMsgInfo, queueInfo)) = r { return (rcvMsgInfo, queueInfo) }
    if let r { throw r.unexpected } else { return nil }
}

func apiGroupMemberQueueInfo(_ groupId: Int64, _ groupMemberId: Int64) async throws -> (RcvMsgInfo?, ServerQueueInfo)? {
    let r: APIResult<ChatResponse0>? = await chatApiSendCmdWithRetry(.apiGroupMemberQueueInfo(groupId: groupId, groupMemberId: groupMemberId))
    if case let .result(.queueInfo(_, rcvMsgInfo, queueInfo)) = r { return (rcvMsgInfo, queueInfo) }
    if let r { throw r.unexpected } else { return nil }
}

func apiSwitchContact(contactId: Int64) throws -> ConnectionStats {
    let r: ChatResponse0 = try chatSendCmdSync(.apiSwitchContact(contactId: contactId))
    if case let .contactSwitchStarted(_, _, connectionStats) = r { return connectionStats }
    throw r.unexpected
}

func apiSwitchGroupMember(_ groupId: Int64, _ groupMemberId: Int64) throws -> ConnectionStats {
    let r: ChatResponse0 = try chatSendCmdSync(.apiSwitchGroupMember(groupId: groupId, groupMemberId: groupMemberId))
    if case let .groupMemberSwitchStarted(_, _, _, connectionStats) = r { return connectionStats }
    throw r.unexpected
}

func apiAbortSwitchContact(_ contactId: Int64) throws -> ConnectionStats {
    let r: ChatResponse0 = try chatSendCmdSync(.apiAbortSwitchContact(contactId: contactId))
    if case let .contactSwitchAborted(_, _, connectionStats) = r { return connectionStats }
    throw r.unexpected
}

func apiAbortSwitchGroupMember(_ groupId: Int64, _ groupMemberId: Int64) throws -> ConnectionStats {
    let r: ChatResponse0 = try chatSendCmdSync(.apiAbortSwitchGroupMember(groupId: groupId, groupMemberId: groupMemberId))
    if case let .groupMemberSwitchAborted(_, _, _, connectionStats) = r { return connectionStats }
    throw r.unexpected
}

func apiSyncContactRatchet(_ contactId: Int64, _ force: Bool) throws -> ConnectionStats {
    let r: ChatResponse0 = try chatSendCmdSync(.apiSyncContactRatchet(contactId: contactId, force: force))
    if case let .contactRatchetSyncStarted(_, _, connectionStats) = r { return connectionStats }
    throw r.unexpected
}

func apiSyncGroupMemberRatchet(_ groupId: Int64, _ groupMemberId: Int64, _ force: Bool) throws -> (GroupMember, ConnectionStats) {
    let r: ChatResponse0 = try chatSendCmdSync(.apiSyncGroupMemberRatchet(groupId: groupId, groupMemberId: groupMemberId, force: force))
    if case let .groupMemberRatchetSyncStarted(_, _, member, connectionStats) = r { return (member, connectionStats) }
    throw r.unexpected
}

func apiGetContactCode(_ contactId: Int64) async throws -> (Contact, String) {
    let r: ChatResponse0 = try await chatSendCmd(.apiGetContactCode(contactId: contactId))
    if case let .contactCode(_, contact, connectionCode) = r { return (contact, connectionCode) }
    throw r.unexpected
}

func apiGetGroupMemberCode(_ groupId: Int64, _ groupMemberId: Int64) async throws -> (GroupMember, String) {
    let r: ChatResponse0 = try await chatSendCmd(.apiGetGroupMemberCode(groupId: groupId, groupMemberId: groupMemberId))
    if case let .groupMemberCode(_, _, member, connectionCode) = r { return (member, connectionCode) }
    throw r.unexpected
}

func apiVerifyContact(_ contactId: Int64, connectionCode: String?) -> (Bool, String)? {
    let r: APIResult<ChatResponse0> = chatApiSendCmdSync(.apiVerifyContact(contactId: contactId, connectionCode: connectionCode))
    if case let .result(.connectionVerified(_, verified, expectedCode)) = r { return (verified, expectedCode) }
    logger.error("apiVerifyContact error: \(String(describing: r))")
    return nil
}

func apiVerifyGroupMember(_ groupId: Int64, _ groupMemberId: Int64, connectionCode: String?) -> (Bool, String)? {
    let r: APIResult<ChatResponse0> = chatApiSendCmdSync(.apiVerifyGroupMember(groupId: groupId, groupMemberId: groupMemberId, connectionCode: connectionCode))
    if case let .result(.connectionVerified(_, verified, expectedCode)) = r { return (verified, expectedCode) }
    logger.error("apiVerifyGroupMember error: \(String(describing: r))")
    return nil
}

struct PopopxContactLinkCreationOutcome {
    let pair: (CreatedConnLink, PendingContactConnection)?
    let didRun: Bool
}

/// Single-flight + current-session reuse for one-time contact links.
///
/// A double tap, a retried screen, or a sheet reopened while a link is still in flight waits for
/// the one command instead of minting another pending connection row. A flow that opts into
/// `reusePending` keeps the link only while its pending row still exists in the chat model; an
/// explicit "New code" bypasses the cached link and replaces it on success. Flows that must mint
/// a fresh link for every code (voucher redemption, blind-relay return links) leave
/// `reusePending` false, so they never share or overwrite the cached pending link.
@MainActor
final class PopopxContactLinkCreationGate {
    static let shared = PopopxContactLinkCreationGate()

    private struct Cached {
        let link: CreatedConnLink
        let connection: PendingContactConnection
    }

    private struct Lane: Hashable {
        let incognito: Bool
        let reusePending: Bool
        let forceNew: Bool
    }

    private struct Tail {
        let id: UUID
        let task: Task<Void, Never>
    }

    private var inFlight: [Lane: Task<(CreatedConnLink, PendingContactConnection)?, Never>] = [:]
    private var freshTail: [Lane: Tail] = [:]
    private var cached: [Bool: Cached] = [:]

    func create(
        incognito: Bool,
        forceNew: Bool = false,
        reusePending: Bool = false,
        existingPending: (() -> (CreatedConnLink, PendingContactConnection)?)? = nil,
        pendingExists: (PendingContactConnection) -> Bool,
        operation: @escaping () async -> (CreatedConnLink, PendingContactConnection)?
    ) async -> PopopxContactLinkCreationOutcome {
        if reusePending, !forceNew, let entry = cached[incognito], pendingExists(entry.connection) {
            return PopopxContactLinkCreationOutcome(pair: (entry.link, entry.connection), didRun: false)
        }
        let lane = Lane(incognito: incognito, reusePending: reusePending, forceNew: forceNew)
        if reusePending {
            if let task = inFlight[lane] {
                let pair = await task.value
                return PopopxContactLinkCreationOutcome(pair: pair, didRun: false)
            }
            if !forceNew, let existing = existingPending?() {
                cached[incognito] = Cached(link: existing.0, connection: existing.1)
                return PopopxContactLinkCreationOutcome(pair: existing, didRun: false)
            }
            let previousCached = cached[incognito]
            let task = Task { await operation() }
            inFlight[lane] = task
            let pair = await task.value
            inFlight[lane] = nil
            if let pair {
                cached[incognito] = Cached(link: pair.0, connection: pair.1)
            } else if forceNew, cached[incognito]?.link.connFullLink == previousCached?.link.connFullLink {
                cached[incognito] = nil
            }
            return PopopxContactLinkCreationOutcome(pair: pair, didRun: true)
        }
        // Fresh-link callers (voucher codes, offline pairing, blind relay) must each mint their
        // own link. They serialize behind the previous fresh call instead of sharing its result:
        // two vouchers sharing one one-time link would reopen the double-spend window.
        let previous = freshTail[lane]?.task
        let sequence = UUID()
        let task = Task { () -> (CreatedConnLink, PendingContactConnection)? in
            if let previous { _ = await previous.value }
            return await operation()
        }
        let tail = Tail(id: sequence, task: Task { _ = await task.value })
        freshTail[lane] = tail
        let pair = await task.value
        if freshTail[lane]?.id == sequence {
            freshTail[lane] = nil
        }
        return PopopxContactLinkCreationOutcome(pair: pair, didRun: true)
    }
}

struct PopopxProfileCardPendingCleanupPlan: Equatable {
    let deleteIds: [Int64]
    let retainedTrackedIds: Set<Int64>
}

/// Chooses which previously tracked profile-card placeholder rows to remove when a card mints
/// a fresh code. Only ids this device recorded as profile-card rows are eligible, and only while
/// they are still pending one-time invitations; direct contacts and ordinary external invites are
/// absent from `trackedIds` (or not pending one-time rows) and are never touched.
enum PopopxProfileCardPendingCleanup {
    static func plan(
        trackedIds: Set<Int64>,
        pendingConnections: [PendingContactConnection],
        newConnectionId: Int64,
        adoptNew: Bool
    ) -> PopopxProfileCardPendingCleanupPlan {
        var tracked = trackedIds
        if adoptNew {
            tracked.insert(newConnectionId)
        }
        let deletableIds = Set(
            pendingConnections
                .filter { $0.initiated && $0.groupLinkId == nil }
                .map(\.pccConnId)
        )
        let staleIds = tracked.subtracting([newConnectionId])
        let deleteIds = staleIds.intersection(deletableIds).sorted()
        // Stale tracked ids that are no longer pending one-time rows (connected, deleted or a
        // different chat type) are forgotten; the current row stays tracked when this card owns it.
        let retained = tracked.intersection([newConnectionId])
        return PopopxProfileCardPendingCleanupPlan(deleteIds: deleteIds, retainedTrackedIds: retained)
    }
}

/// The ids of pending connection rows created by "My Contact QR" and still owned by that card.
/// The persisted set lets a later `New code` clean rows minted in an earlier sheet opening or
/// app launch without ever touching ordinary external invites.
@MainActor
enum PopopxProfileCardPendingTracker {
    static let defaultsKey = "POPOPXProfileCardPendingConnectionIds"

    static func trackedIds(defaults: UserDefaults = .standard) -> Set<Int64> {
        Set((defaults.array(forKey: defaultsKey) as? [NSNumber] ?? []).map(\.int64Value))
    }

    static func save(_ ids: Set<Int64>, defaults: UserDefaults = .standard) {
        defaults.set(ids.sorted().map { NSNumber(value: $0) }, forKey: defaultsKey)
    }

    static func handleMintedConnection(
        _ connection: PendingContactConnection,
        forceNew: Bool,
        didRun: Bool,
        defaults: UserDefaults = .standard
    ) async {
        let tracked = trackedIds(defaults: defaults)
        let pending = ChatModel.shared.chats.compactMap { chat -> PendingContactConnection? in
            if case let .contactConnection(conn) = chat.chatInfo { return conn }
            return nil
        }
        let adoptNew = forceNew || didRun
        let plan = PopopxProfileCardPendingCleanup.plan(
            trackedIds: tracked,
            pendingConnections: pending,
            newConnectionId: connection.pccConnId,
            adoptNew: adoptNew
        )
        var retained = plan.retainedTrackedIds
        for id in plan.deleteIds {
            do {
                try await apiDeleteChat(type: .contactConnection, id: id, chatDeleteMode: .full(notify: false))
                ChatModel.shared.removeChat(":\(id)")
                logger.debug("POPOPX profile QR: removed stale pending connection :\(id)")
            } catch {
                logger.error("POPOPX profile QR: removing stale pending connection :\(id) failed: \(responseError(error))")
                retained.insert(id)
            }
        }
        if retained != tracked {
            save(retained, defaults: defaults)
        }
    }
}

func popopxReusablePendingInvite(incognito: Bool) -> (CreatedConnLink, PendingContactConnection)? {
    let refs = ChatModel.shared.systemConfigChatRefs()
    for chat in ChatModel.shared.chats {
        guard !PopopxSystemChatFilter.hides(chat.chatInfo, refs: refs) else { continue }
        if case let .contactConnection(connection) = chat.chatInfo,
           connection.initiated,
           connection.incognito == incognito,
           let link = connection.connLinkInv {
            return (link, connection)
        }
    }
    return nil
}

func apiAddContact(
    incognito: Bool,
    forceNew: Bool = false,
    reusePending: Bool = false,
    profileCard: Bool = false
) async -> (CreatedConnLink, PendingContactConnection)? {
    guard let userId = ChatModel.shared.currentUser?.userId else {
        logger.error("apiAddContact: no current user")
        return nil
    }
    let outcome = await PopopxContactLinkCreationGate.shared.create(
        incognito: incognito,
        forceNew: forceNew,
        reusePending: reusePending,
        existingPending: reusePending ? { popopxReusablePendingInvite(incognito: incognito) } : nil,
        pendingExists: { connection in ChatModel.shared.hasChat(connection.id) },
        operation: {
            // Silent relay failover; the per-attempt retry dialog is deliberately not used here.
            let r: APIResult<ChatResponse1> = await PopopxCreationFailover.runCommand(
                .apiAddContact(userId: userId, incognito: incognito),
                bgTask: false
            )
            if case let .result(.invitation(_, connLinkInv, connection)) = r {
                if reusePending {
                    await MainActor.run {
                        ChatModel.shared.updateContactConnection(connection)
                    }
                }
                return (connLinkInv, connection)
            }
            return nil
        }
    )
    if let pair = outcome.pair {
        if profileCard {
            await PopopxProfileCardPendingTracker.handleMintedConnection(
                pair.1,
                forceNew: forceNew,
                didRun: outcome.didRun
            )
        }
        return pair
    }
    // One popup from the command owner, after every attempt failed, with copy that names no server.
    if outcome.didRun {
        await MainActor.run {
            showAlert(
                NSLocalizedString("Connection error", comment: "alert title"),
                message: PopopxCreationFailover.failureMessage
            )
        }
    }
    return nil
}

func apiSetConnectionIncognito(connId: Int64, incognito: Bool) async throws -> PendingContactConnection? {
    let r: ChatResponse1 = try await chatSendCmd(.apiSetConnectionIncognito(connId: connId, incognito: incognito))
    if case let .connectionIncognitoUpdated(_, toConnection) = r { return toConnection }
    throw r.unexpected
}

func apiChangeConnectionUser(connId: Int64, userId: Int64) async throws -> PendingContactConnection? {
    let r: APIResult<ChatResponse1>? = await chatApiSendCmdWithRetry(.apiChangeConnectionUser(connId: connId, userId: userId))
    if case let .result(.connectionUserChanged(_, _, toConnection, _)) = r {return toConnection}
    if let r { throw r.unexpected } else { return nil }
}

func apiConnectPlanRaw(connLink: String, resolveMode: PlanResolveMode = .unknown, linkOwnerSig: LinkOwnerSig? = nil, inProgress: BoxedValue<Bool>, interactiveRetry: Bool) async -> APIResult<ChatResponse1>? {
    guard let userId = ChatModel.shared.currentUser?.userId else {
        logger.error("apiConnectPlan: no current user")
        return nil
    }
    return await chatApiSendCmdWithRetry(.apiConnectPlan(userId: userId, connLink: connLink, resolveMode: resolveMode, linkOwnerSig: linkOwnerSig), inProgress: inProgress, silentRetries: PopopxConnectFailover.maximumRetries, interactiveRetry: interactiveRetry)
}

func apiConnectPlan(connLink: String, resolveMode: PlanResolveMode = .unknown, linkOwnerSig: LinkOwnerSig? = nil, inProgress: BoxedValue<Bool>) async -> ConnectionPlanResult? {
    let r = await apiConnectPlanRaw(connLink: connLink, resolveMode: resolveMode, linkOwnerSig: linkOwnerSig, inProgress: inProgress, interactiveRetry: true)
    if case let .result(.connectionPlan(_, connLink, planPopopxName, otherPopopxName, connPlan)) = r {
        return ConnectionPlanResult(connLink: connLink, planPopopxName: planPopopxName, otherPopopxName: otherPopopxName, connectionPlan: connPlan)
    }
    // a .never (typing) search that matches nothing locally is not an error to surface
    if case .error(.error(.notResolvedLocally)) = r { return nil }
    if let r { await apiConnectResponseAlert(r) }
    return nil
}

func apiConnect(incognito: Bool, connLink: CreatedConnLink) async -> (ConnReqType, PendingContactConnection)? {
    guard let userId = ChatModel.shared.currentUser?.userId else {
        logger.error("apiConnect: no current user")
        return nil
    }
    let r: APIResult<ChatResponse1>? = await chatApiSendCmdWithRetry(.apiConnect(userId: userId, incognito: incognito, connLink: connLink), silentRetries: PopopxConnectFailover.maximumRetries)
    let m = ChatModel.shared
    switch r {
    case let .result(.sentConfirmation(_, connection)):
        return (.invitation, connection)
    case let .result(.sentInvitation(_, connection)):
        return (.contact, connection)
    case let .result(.contactAlreadyExists(_, contact)):
        if let c = m.getContactChat(contact.contactId) {
            ItemsModel.shared.loadOpenChat(c.id)
        }
        await contactAlreadyExistsAlert(contact)
        return nil
    default: ()
    }
    if let r { await apiConnectResponseAlert(r) }
    return nil
}

func apiConnectResponseAlert<R>(_ r: APIResult<R>) async {
    await MainActor.run {
        logger.error("apiConnectResponseAlert code=\(String(describing: r.unexpected), privacy: .private)")
        switch r.unexpected {
        case .error(.invalidConnReq):
            showAlert(
                NSLocalizedString("Invalid connection link", comment: ""),
                message: NSLocalizedString("Please check that you used the correct link or ask your contact to send you another one.", comment: "")
            )
        case .error(.unsupportedConnReq):
            showAlert(
                NSLocalizedString("Unsupported connection link", comment: ""),
                message: NSLocalizedString("This link requires a newer app version. Please upgrade the app or ask your contact to send a compatible link.", comment: "")
            )
        case let .error(.popopxDomainNotReady(domain, err)):
            switch err {
            case .noValidLink:
                showAlert(
                    NSLocalizedString("No valid link", comment: ""),
                    message: String.localizedStringWithFormat(NSLocalizedString("The POPOPX name %@ is registered, but it has no valid link.", comment: ""), domain.fullDomainName)
                )
            case .unknownDomain:
                showAlert(
                    NSLocalizedString("Unconfirmed name", comment: ""),
                    message: String.localizedStringWithFormat(NSLocalizedString("The POPOPX name %@ is registered, but not added to profile. Please add it to your address or channel profile, if you are the owner.", comment: ""), domain.fullDomainName)
                )
            }
        case .errorAgent(.NO_NAME_SERVERS):
            showAlert(
                NSLocalizedString("POPOPX name error", comment: ""),
                message: NSLocalizedString("None of your servers are set to resolve POPOPX names. Configure servers, or use a connection link.", comment: "")
            )
        case .errorAgent(.SMP(_, .AUTH)):
            showAlert(
                NSLocalizedString("Connection link removed", comment: ""),
                message: NSLocalizedString("Your contact removed this link, or it was a one-time link that was already used.\nTo connect, ask your contact to create a new link.", comment: "")
            )
        case .errorAgent(.CONN(.DUPLICATE, _)):
            showAlert(
                NSLocalizedString("Already connected?", comment: ""),
                message: String.localizedStringWithFormat(NSLocalizedString("It seems like you are already connected via this link. If it is not the case, there was an error (%@).", comment: ""), "CONN DUPLICATE")
            )
        case let .errorAgent(.SMP(_, .BLOCKED(info))):
            showAlert(
                NSLocalizedString("Connection blocked", comment: ""),
                message: String.localizedStringWithFormat(NSLocalizedString("Connection is blocked by server operator:\n%@", comment: ""), info.reason.text),
                actions: {[
                    okAlertAction,
                    UIAlertAction(title: NSLocalizedString("How it works", comment: ""), style: .default) { _ in
                        DispatchQueue.main.async {
                            UIApplication.shared.open(contentModerationPostLink)
                        }
                    }
                ]}
            )
        case .errorAgent(.SMP(_, .QUOTA)):
            showAlert(
                NSLocalizedString("Undelivered messages", comment: ""),
                message: NSLocalizedString("The connection reached the limit of undelivered messages, your contact may be offline.", comment: "")
            )
        case let .errorAgent(.INTERNAL(internalErr)):
            if internalErr == "SEUniqueID" {
                showAlert(
                    NSLocalizedString("Already connected?", comment: ""),
                    message: String.localizedStringWithFormat(NSLocalizedString("It seems like you are already connected via this link. If it is not the case, there was an error (%@).", comment: ""), popopxSanitizeUserErrorText(internalErr))
                )
            } else {
                showAlert(connectionErrorAlert(r))
            }
        case let .errorAgent(.SMP(_, .NAME(nameErr))):
            switch nameErr {
            case .NOT_FOUND:
                showAlert(
                    NSLocalizedString("Name not found", comment: ""),
                    message: NSLocalizedString("This POPOPX name is not registered. Please check the name.", comment: "")
                )
            case .NO_RESOLVER:
                showAlert(
                    NSLocalizedString("POPOPX name error", comment: ""),
                    message: NSLocalizedString("None of your servers are set to resolve POPOPX names. Configure servers, or use a connection link.", comment: "")
                )
            case let .RESOLVER(resolverErr):
                showAlert(
                    NSLocalizedString("POPOPX name error", comment: ""),
                    message: String.localizedStringWithFormat(NSLocalizedString("Resolver error: %@", comment: ""), popopxSanitizeUserErrorText(resolverErr))
                )
            }
        default: showAlert(connectionErrorAlert(r))
        }
    }
}

func connErrorText(_ e: ChatError) -> String {
    switch e {
    case .error(.invalidConnReq):
        NSLocalizedString("Invalid connection link", comment: "conn error description")
    case .error(.unsupportedConnReq):
        NSLocalizedString("Unsupported connection link", comment: "conn error description")
    case .errorAgent(.SMP(_, .AUTH)):
        NSLocalizedString("Connection link removed", comment: "conn error description")
    case let .errorAgent(.SMP(_, .BLOCKED(info))):
        String.localizedStringWithFormat(NSLocalizedString("Connection blocked: %@", comment: "conn error description"), info.reason.text)
    case .errorAgent(.SMP(_, .QUOTA)):
        NSLocalizedString("The connection reached the limit of undelivered messages", comment: "conn error description")
    default:
        if getNetworkErrorAlert(e) != nil {
            NSLocalizedString("Network error", comment: "conn error description")
        } else {
            popopxConnectionFailureMessage
        }
    }
}

func contactAlreadyExistsAlert(_ contact: Contact) async {
    await MainActor.run {
        showAlert(
            NSLocalizedString("Contact already exists", comment: ""),
            message: String.localizedStringWithFormat(NSLocalizedString("You are already connected to %@.", comment: ""), contact.displayName)
        )
    }
}

private func connectionErrorAlert<R>(_ r: APIResult<R>) -> (title: String, message: String?) {
    logger.error("connectionErrorAlert code=\(String(describing: r.unexpected), privacy: .private)")
    if case .error(.unexpectedResult(type: "timeout")) = r {
        return (
            title: NSLocalizedString("Connection timeout", comment: "alert title"),
            message: NSLocalizedString("The service did not respond. Please try again.", comment: "alert message")
        )
    }
    if case .errorStore(.dBException) = r.unexpected {
        return (
            title: NSLocalizedString("Connection error", comment: ""),
            message: NSLocalizedString("The service did not respond. Please try again.", comment: "alert message")
        )
    }
    if let alert = networkErrorAlert(r) { return alert }
    return (
        title: popopxConnectionFailureTitle,
        message: popopxConnectionFailureMessage
    )
}

func apiPrepareContact(connLink: CreatedConnLink, contactShortLinkData: ContactShortLinkData, verifiedDomain: PopopxDomain? = nil) async throws -> ChatData {
    let userId = try currentUserId("apiPrepareContact")
    let r: ChatResponse1 = try await chatSendCmd(.apiPrepareContact(userId: userId, connLink: connLink, contactShortLinkData: contactShortLinkData, verifiedDomain: verifiedDomain))
    if case let .newPreparedChat(_, chat) = r { return chat }
    throw r.unexpected
}

func apiPrepareGroup(connLink: CreatedConnLink, directLink: Bool, groupShortLinkData: GroupShortLinkData, verifiedDomain: PopopxDomain? = nil) async throws -> ChatData {
    let userId = try currentUserId("apiPrepareGroup")
    let r: ChatResponse1 = try await chatSendCmd(.apiPrepareGroup(userId: userId, connLink: connLink, directLink: directLink, groupShortLinkData: groupShortLinkData, verifiedDomain: verifiedDomain))
    if case let .newPreparedChat(_, chat) = r { return chat }
    throw r.unexpected
}

func apiChangePreparedContactUser(contactId: Int64, newUserId: Int64) async throws -> Contact {
    let r: ChatResponse1 = try await chatSendCmd(.apiChangePreparedContactUser(contactId: contactId, newUserId: newUserId))
    if case let .contactUserChanged(_, _, _, toContact) = r {return toContact}
    throw r.unexpected
}

func apiChangePreparedGroupUser(groupId: Int64, newUserId: Int64) async throws -> GroupInfo {
    let r: ChatResponse1 = try await chatSendCmd(.apiChangePreparedGroupUser(groupId: groupId, newUserId: newUserId))
    if case let .groupUserChanged(_, _, _, toGroup) = r {return toGroup}
    throw r.unexpected
}

func popopxIsUniqueConnectionConstraintMessage(_ message: String) -> Bool {
    let lower = message.lowercased()
    return lower.contains("unique constraint failed") && lower.contains("connections.contact_id")
}

func popopxConnectionAlreadyExistsError<R>(_ r: APIResult<R>?) -> Bool {
    guard case let .error(.errorStore(.dBException(message)))? = r else { return false }
    return popopxIsUniqueConnectionConstraintMessage(message)
}

func popopxContactIsAlreadyConnected(_ contact: Contact) -> Bool {
    guard contact.active, let conn = contact.activeConn else { return false }
    switch conn.connStatus {
    case .joined, .requested, .accepted, .sndReady, .ready:
        return true
    case .new, .prepared, .deleted, .failed:
        return false
    }
}

private func popopxLookupDirectContact(_ contactId: Int64) -> Contact? {
    if case let .direct(contact) = ChatModel.shared.getContactChat(contactId)?.chatInfo {
        return contact
    }
    return nil
}

/// The contact a prepared-contact connect adopts in the model, or nil for any non-outcome response.
/// A retry that reaches the core after a late answer gets `contactAlreadyExists` (core
/// `connectViaContact` answers it whenever the contact's activeConn exists in any status other than
/// ConnPrepared): the request already went out, and the chat must leave "Tap Connect to send request".
/// A connection row that already exists can also surface as the store's UNIQUE constraint on
/// `connections.contact_id`; that means connected too, so the existing direct contact is adopted
/// instead of showing the raw database error.
func connectPreparedContactResult(
    _ r: APIResult<ChatResponse1>?,
    contactId: Int64? = nil,
    lookupContact: ((Int64) -> Contact?)? = nil
) -> Contact? {
    if case let .result(.startedConnectionToContact(_, contact)) = r { return contact }
    if case let .result(.contactAlreadyExists(_, contact)) = r { return contact }
    if popopxConnectionAlreadyExistsError(r), let contactId, let contact = lookupContact?(contactId) {
        return contact
    }
    return nil
}

func apiConnectPreparedContact(contactId: Int64, incognito: Bool, msg: MsgContent?) async -> Contact? {
    let r: APIResult<ChatResponse1>? = await chatApiSendCmdWithRetry(.apiConnectPreparedContact(contactId: contactId, incognito: incognito, msg: msg), silentRetries: PopopxConnectFailover.maximumRetries)
    if let contact = connectPreparedContactResult(r, contactId: contactId, lookupContact: popopxLookupDirectContact) {
        return contact
    }
    if popopxConnectionAlreadyExistsError(r) {
        logger.warning("apiConnectPreparedContact: connection already exists for contact \(contactId, privacy: .public); refreshing")
        await MainActor.run {
            NotificationCenter.default.post(name: .popopxContactConnected, object: nil)
        }
        return nil
    }
    if let r { await apiConnectResponseAlert(r) }
    return nil
}

func apiConnectPreparedGroup(groupId: Int64, incognito: Bool, msg: MsgContent?) async -> (GroupInfo, [RelayConnectionResult])? {
    let r: APIResult<ChatResponse1>? = await chatApiSendCmdWithRetry(.apiConnectPreparedGroup(groupId: groupId, incognito: incognito, msg: msg), silentRetries: PopopxConnectFailover.maximumRetries)
    if case let .result(.startedConnectionToGroup(_, groupInfo, relayResults)) = r { return (groupInfo, relayResults) }
    if let r { await apiConnectResponseAlert(r) }
    return nil
}

func apiConnectContactViaAddress(incognito: Bool, contactId: Int64) async -> Contact? {
    guard let userId = ChatModel.shared.currentUser?.userId else {
        logger.error("apiConnectContactViaAddress: no current user")
        return nil
    }
    let r: APIResult<ChatResponse1>? = await chatApiSendCmdWithRetry(.apiConnectContactViaAddress(userId: userId, incognito: incognito, contactId: contactId), silentRetries: PopopxConnectFailover.maximumRetries)
    if case let .result(.sentInvitationToContact(_, contact, _)) = r { return contact }
    if let r {
        logger.error("apiConnectContactViaAddress error: \(String(describing: r.unexpected), privacy: .private)")
        await MainActor.run { showAlert(connectionErrorAlert(r)) }
    }
    return nil
}

func apiDeleteChat(type: ChatType, id: Int64, chatDeleteMode: ChatDeleteMode = .full(notify: true)) async throws {
    let chatId = type.rawValue + id.description
    DispatchQueue.main.async { ChatModel.shared.deletedChats.insert(chatId) }
    defer { DispatchQueue.main.async { ChatModel.shared.deletedChats.remove(chatId) } }
    let r: ChatResponse1 = try await chatSendCmd(.apiDeleteChat(type: type, id: id, chatDeleteMode: chatDeleteMode), bgTask: false)
    if case .direct = type, case .contactDeleted = r { return }
    if case .contactConnection = type, case .contactConnectionDeleted = r { return }
    if case .group = type, case .groupDeletedUser = r { return }
    throw r.unexpected
}

func apiDeleteContact(id: Int64, chatDeleteMode: ChatDeleteMode = .full(notify: true)) async throws -> Contact {
    let type: ChatType = .direct
    let chatId = type.rawValue + id.description
    if case .full = chatDeleteMode {
        DispatchQueue.main.async { ChatModel.shared.deletedChats.insert(chatId) }
    }
    defer {
        if case .full = chatDeleteMode {
            DispatchQueue.main.async { ChatModel.shared.deletedChats.remove(chatId) }
        }
    }
    let r: ChatResponse1 = try await chatSendCmd(.apiDeleteChat(type: type, id: id, chatDeleteMode: chatDeleteMode), bgTask: false)
    if case let .contactDeleted(_, contact) = r { return contact }
    throw r.unexpected
}

func deleteChat(_ chat: Chat, chatDeleteMode: ChatDeleteMode = .full(notify: true)) async {
    if case let .direct(contact) = chat.chatInfo, PopopxHardwareContactDirectory.contains(contact.contactId) {
        await MainActor.run { PopopxHardwareNodeManager.shared.unpair(contactId: contact.contactId) }
        return
    }
    do {
        let cInfo = chat.chatInfo
        try await apiDeleteChat(type: cInfo.chatType, id: cInfo.apiId, chatDeleteMode: chatDeleteMode)
        await MainActor.run { ChatModel.shared.removeChat(cInfo.id) }
    } catch let error {
        logger.error("deleteChat apiDeleteChat error: \(responseError(error))")
        AlertManager.shared.showAlertMsg(
            title: "Error deleting chat!",
            message: "Error: \(responseError(error))"
        )
    }
}

func deleteContactChat(_ chat: Chat, chatDeleteMode: ChatDeleteMode = .full(notify: true)) async -> Alert? {
    if case let .direct(contact) = chat.chatInfo, PopopxHardwareContactDirectory.contains(contact.contactId) {
        await MainActor.run { PopopxHardwareNodeManager.shared.unpair(contactId: contact.contactId) }
        return nil
    }
    do {
        let cInfo = chat.chatInfo
        let ct = try await apiDeleteContact(id: cInfo.apiId, chatDeleteMode: chatDeleteMode)
        await MainActor.run {
            switch chatDeleteMode {
            case .full:
                ChatModel.shared.removeChat(cInfo.id)
            case .entity:
                ChatModel.shared.removeChat(cInfo.id)
                ChatModel.shared.addChat(Chat(
                    chatInfo: .direct(contact: ct),
                    chatItems: chat.chatItems
                ))
            case .messages:
                ChatModel.shared.removeChat(cInfo.id)
                ChatModel.shared.addChat(Chat(
                    chatInfo: .direct(contact: ct),
                    chatItems: []
                ))
            }
        }
    } catch let error {
        logger.error("deleteContactChat apiDeleteContact error: \(responseError(error))")
        return mkAlert(
            title: "Error deleting chat!",
            message: "Error: \(responseError(error))"
        )
    }
    return nil
}


func apiClearChat(type: ChatType, id: Int64) async throws -> ChatInfo {
    let r: ChatResponse1 = try await chatSendCmd(.apiClearChat(type: type, id: id), bgTask: false)
    if case let .chatCleared(_, updatedChatInfo) = r { return updatedChatInfo }
    throw r.unexpected
}

func clearChat(_ chat: Chat) async {
    if case let .direct(contact) = chat.chatInfo, PopopxHardwareContactDirectory.contains(contact.contactId) {
        await MainActor.run {
            PopopxHardwareNodeManager.shared.clearHistory(contactId: contact.contactId)
            ChatModel.shared.clearChat(chat.chatInfo)
        }
        return
    }
    do {
        let cInfo = chat.chatInfo
        let updatedChatInfo = try await apiClearChat(type: cInfo.chatType, id: cInfo.apiId)
        DispatchQueue.main.async { ChatModel.shared.clearChat(updatedChatInfo) }
    } catch {
        logger.error("clearChat apiClearChat error: \(responseError(error))")
    }
}

func apiListContacts() throws -> [Contact] {
    let userId = try currentUserId("apiListContacts")
    let r: ChatResponse1 = try chatSendCmdSync(.apiListContacts(userId: userId))
    if case let .contactsList(_, contacts) = r { return contacts }
    throw r.unexpected
}

func apiUpdateProfile(profile: Profile, reportError: Bool = true) async throws -> (Profile, [Contact])? {
    let userId = try currentUserId("apiUpdateProfile")
    let r: APIResult<ChatResponse1> = await chatApiSendCmd(.apiUpdateProfile(userId: userId, profile: profile))
    switch r {
    case .result(.userProfileNoChange): return (profile, [])
    case let .result(.userProfileUpdated(_, _, toProfile, updateSummary)): return (toProfile, updateSummary.changedContacts)
    case .error(.errorStore(.duplicateName)), .error(.error(.userExists)): return nil;
    default:
        if reportError {
            await MainActor.run {
                showErrorAlert(r.unexpected, NSLocalizedString("Error saving profile", comment: "alert title"))
            }
        }
        throw r.unexpected
    }
}

func apiSetProfileAddress(on: Bool) async throws -> User? {
    let userId = try currentUserId("apiSetProfileAddress")
    let r: ChatResponse1 = try await chatSendCmd(.apiSetProfileAddress(userId: userId, on: on))
    switch r {
    case .userProfileNoChange: return nil
    case let .userProfileUpdated(user, _, _, _): return user
    default: throw r.unexpected
    }
}

func showSetPopopxNameError<R>(_ r: APIResult<R>, isChannel: Bool) async {
    if case let .error(.popopxDomainNotReady(domain, .noValidLink)) = r.unexpected {
        let format = isChannel
            ? NSLocalizedString("The POPOPX name #%@ is registered without channel link. Add channel link to the name via the registration page.", comment: "alert message")
            : NSLocalizedString("The POPOPX name @%@ is registered without POPOPX address. Add your POPOPX address to the name via the registration page.", comment: "alert message")
        await MainActor.run {
            showAlert(NSLocalizedString("Error saving name", comment: "alert title"), message: String.localizedStringWithFormat(format, domain.fullDomainName))
        }
    } else {
        await apiConnectResponseAlert(r)
    }
}

func apiSetUserDomain(_ popopxDomain: String?) async throws -> User {
    let userId = try currentUserId("apiSetUserDomain")
    let r: APIResult<ChatResponse1> = await chatApiSendCmd(.apiSetUserDomain(userId: userId, popopxDomain: popopxDomain))
    switch r {
    case let .result(.userProfileUpdated(user, _, _, _)): return user
    case let .result(.userProfileNoChange(user)): return user
    default:
        await showSetPopopxNameError(r, isChannel: false)
        throw r.unexpected
    }
}

func apiVerifyContactDomain(_ contactId: Int64) async throws -> (Contact, String?) {
    let r: ChatResponse2 = try await chatSendCmd(.apiVerifyContactDomain(contactId: contactId))
    if case let .contactDomainVerified(_, contact, verificationFailure) = r { return (contact, verificationFailure) }
    throw r.unexpected
}

func apiVerifyGroupDomain(_ groupId: Int64) async throws -> (GroupInfo, String?) {
    let r: ChatResponse2 = try await chatSendCmd(.apiVerifyGroupDomain(groupId: groupId))
    if case let .groupDomainVerified(_, groupInfo, verificationFailure) = r { return (groupInfo, verificationFailure) }
    throw r.unexpected
}

func apiSetContactPrefs(contactId: Int64, preferences: Preferences) async throws -> Contact? {
    let r: ChatResponse1 = try await chatSendCmd(.apiSetContactPrefs(contactId: contactId, preferences: preferences))
    if case let .contactPrefsUpdated(_, _, toContact) = r { return toContact }
    throw r.unexpected
}

func apiSetContactAlias(contactId: Int64, localAlias: String) async throws -> Contact? {
    let r: ChatResponse1 = try await chatSendCmd(.apiSetContactAlias(contactId: contactId, localAlias: localAlias))
    if case let .contactAliasUpdated(_, toContact) = r { return toContact }
    throw r.unexpected
}

func apiSetGroupAlias(groupId: Int64, localAlias: String) async throws -> GroupInfo? {
    let r: ChatResponse1 = try await chatSendCmd(.apiSetGroupAlias(groupId: groupId, localAlias: localAlias))
    if case let .groupAliasUpdated(_, toGroup) = r { return toGroup }
    throw r.unexpected
}

func apiSetConnectionAlias(connId: Int64, localAlias: String) async throws -> PendingContactConnection? {
    let r: ChatResponse1 = try await chatSendCmd(.apiSetConnectionAlias(connId: connId, localAlias: localAlias))
    if case let .connectionAliasUpdated(_, toConnection) = r { return toConnection }
    throw r.unexpected
}

func apiSetUserUIThemes(userId: Int64, themes: ThemeModeOverrides?) async -> Bool {
    do {
        try await sendCommandOkResp(.apiSetUserUIThemes(userId: userId, themes: themes))
        return true
    } catch {
        logger.error("apiSetUserUIThemes bad response: \(responseError(error))")
        return false
    }
}

func apiSetChatUIThemes(chatId: ChatId, themes: ThemeModeOverrides?) async -> Bool {
    do {
        try await sendCommandOkResp(.apiSetChatUIThemes(chatId: chatId, themes: themes))
        return true
    } catch {
        logger.error("apiSetChatUIThemes bad response: \(responseError(error))")
        return false
    }
}


func apiCreateUserAddress() async throws -> CreatedConnLink? {
    let userId = try currentUserId("apiCreateUserAddress")
    // Silent relay failover; the per-attempt retry dialog is deliberately not used here.
    let r: APIResult<ChatResponse1> = await PopopxCreationFailover.runCommand(.apiCreateMyAddress(userId: userId))
    if case let .result(.userContactLinkCreated(_, connLink)) = r { return connLink }
    if case let .error(.errorAgent(.NOTICE(server, preset, expires))) = r {
        showClientNotice(server, preset, expires)
        return nil
    }
    throw r.unexpected
}

func apiDeleteUserAddress() async throws -> User? {
    let userId = try currentUserId("apiDeleteUserAddress")
    let r: APIResult<ChatResponse1>? = await chatApiSendCmdWithRetry(.apiDeleteMyAddress(userId: userId))
    if case let .result(.userContactLinkDeleted(user)) = r { return user }
    if let r { throw r.unexpected } else { return nil }
}

func apiGetUserAddress() throws -> UserContactLink? {
    let userId = try currentUserId("apiGetUserAddress")
    return try userAddressResponse(chatApiSendCmdSync(.apiShowMyAddress(userId: userId)))
}

func apiGetUserAddressAsync() async throws -> UserContactLink? {
    let userId = try currentUserId("apiGetUserAddressAsync")
    return try userAddressResponse(await chatApiSendCmd(.apiShowMyAddress(userId: userId)))
}

private func userAddressResponse(_ r: APIResult<ChatResponse1>) throws -> UserContactLink? {
    switch r {
    case let .result(.userContactLink(_, contactLink)): return contactLink
    case .error(.errorStore(storeError: .userContactLinkNotFound)): return nil
    default: throw r.unexpected
    }
}

func apiAddMyAddressShortLink() async throws -> UserContactLink? {
    let userId = try currentUserId("apiAddMyAddressShortLink")
    // Silent relay failover; the per-attempt retry dialog is deliberately not used here.
    let r: APIResult<ChatResponse1> = await PopopxCreationFailover.runCommand(.apiAddMyAddressShortLink(userId: userId))
    if case let .result(.userContactLink(_, contactLink)) = r { return contactLink }
    throw r.unexpected
}

func apiSetUserAddressSettings(_ settings: AddressSettings) async throws -> UserContactLink? {
    let userId = try currentUserId("apiSetUserAddressSettings")
    let r: APIResult<ChatResponse1>? = await chatApiSendCmdWithRetry(.apiSetAddressSettings(userId: userId, addressSettings: settings))
    switch r {
    case let .result(.userContactLinkUpdated(_, contactLink)): return contactLink
    case .error(.errorStore(storeError: .userContactLinkNotFound)): return nil
    default: if let r { throw r.unexpected } else { return nil }
    }
}

func apiAcceptContactRequest(incognito: Bool, contactReqId: Int64) async -> Contact? {
    let r: APIResult<ChatResponse1>? = await chatApiSendCmdWithRetry(.apiAcceptContact(incognito: incognito, contactReqId: contactReqId))

    if case let .result(.acceptingContactRequest(_, contact)) = r { return contact }
    if case .error(.errorAgent(.SMP(_, .AUTH))) = r {
        await MainActor.run { showAlert(
            NSLocalizedString("Connection link removed", comment: ""),
            message: NSLocalizedString("The sender deleted the connection request.", comment: "")
        ) }
    } else if let r {
        if let networkErrorAlert = networkErrorAlert(r) {
            await MainActor.run { showAlert(networkErrorAlert) }
        } else {
            logger.error("apiAcceptContactRequest error: \(String(describing: r))")
            await MainActor.run { showAlert(
                NSLocalizedString("Error accepting contact request", comment: ""),
                message: String.localizedStringWithFormat(NSLocalizedString("Error: %@", comment: ""), responseError(r.unexpected))
            ) }
        }
    }
    return nil
}

func apiRejectContactRequest(contactReqId: Int64) async throws -> Contact? {
    let r: ChatResponse1 = try await chatSendCmd(.apiRejectContact(contactReqId: contactReqId))
    if case let .contactRequestRejected(_, _, contact_) = r { return contact_ }
    throw r.unexpected
}

func apiChatRead(type: ChatType, id: Int64) async throws {
    try await sendCommandOkResp(.apiChatRead(type: type, id: id, scope: nil))
}

func apiSupportChatRead(type: ChatType, id: Int64, scope: GroupChatScope) async throws -> (GroupInfo, GroupMember) {
    let r: ChatResponse2 = try await chatSendCmd(.apiChatRead(type: type, id: id, scope: scope))
    if case let .memberSupportChatRead(_, groupInfo, member) = r { return (groupInfo, member) }
    throw r.unexpected
}

func apiChatItemsRead(type: ChatType, id: Int64, scope: GroupChatScope?, itemIds: [Int64]) async throws -> ChatInfo {
    let r: ChatResponse1 = try await chatSendCmd(.apiChatItemsRead(type: type, id: id, scope: scope, itemIds: itemIds))
    if case let .itemsReadForChat(_, updatedChatInfo) = r { return updatedChatInfo }
    throw r.unexpected
}

func apiChatUnread(type: ChatType, id: Int64, unreadChat: Bool) async throws {
    try await sendCommandOkResp(.apiChatUnread(type: type, id: id, unreadChat: unreadChat))
}

func uploadStandaloneFile(user: any UserLike, file: CryptoFile, ctrl: chat_ctrl? = nil) async -> (FileTransferMeta?, String?) {
    let r: APIResult<ChatResponse2> = await chatApiSendCmd(.apiUploadStandaloneFile(userId: user.userId, file: file), ctrl: ctrl)
    if case let .result(.sndStandaloneFileCreated(_, fileTransferMeta)) = r {
        return (fileTransferMeta, nil)
    } else {
        let err = responseError(r.unexpected)
        logger.error("uploadStandaloneFile error: \(err)")
        return (nil, err)
    }
}

func downloadStandaloneFile(user: any UserLike, url: String, file: CryptoFile, ctrl: chat_ctrl? = nil) async -> (RcvFileTransfer?, String?) {
    let r: APIResult<ChatResponse2> = await chatApiSendCmd(.apiDownloadStandaloneFile(userId: user.userId, url: url, file: file), ctrl: ctrl)
    if case let .result(.rcvStandaloneFileCreated(_, rcvFileTransfer)) = r {
        return (rcvFileTransfer, nil)
    } else {
        let err = responseError(r.unexpected)
        logger.error("downloadStandaloneFile error: \(err)")
        return (nil, err)
    }
}

func standaloneFileInfo(url: String, ctrl: chat_ctrl? = nil) async -> MigrationFileLinkData? {
    let r: APIResult<ChatResponse2> = await chatApiSendCmd(.apiStandaloneFileInfo(url: url), ctrl: ctrl)
    if case let .result(.standaloneFileInfo(fileMeta)) = r {
        return fileMeta
    } else {
        logger.error("standaloneFileInfo error: \(responseError(r.unexpected))")
        return nil
    }
}

// Relays on the operator's own infrastructure are trusted by default: the
// "unknown server" warning exists to flag third-party relays that can see the
// user's IP, not our own file relays. The suffix list is the module's single
// source for official hosts (`PopopxServerConfigLimits.admittedHostnameSuffixes`):
// `.popopx.chat` in every build, plus whatever the git-ignored `Local.xcconfig`
// injects through `POPOPX_ADMITTED_HOSTNAME_SUFFIXES` for a production build.
// The production-only suffix is deliberately not spelled here — the
// no-prod-servers gate keeps that domain out of tracked files.
enum PopopxRelayPrivacy {
    static var trustedHostnameSuffixes: [String] { PopopxServerConfigLimits.admittedHostnameSuffixes }

    /// Extracts the hostname from an XFTP server entry (`xftp://KEY@host:port`,
    /// `KEY@host:port` or `host:port`). Unparseable entries return nil and are
    /// treated as untrusted.
    static func host(of server: String) -> String? {
        var s = server.trimmingCharacters(in: .whitespacesAndNewlines)
        if let schemeEnd = s.range(of: "://") {
            s = String(s[schemeEnd.upperBound...])
        }
        if let boundary = s.firstIndex(where: { $0 == "/" || $0 == "#" || $0 == "?" }) {
            s = String(s[..<boundary])
        }
        if let at = s.lastIndex(of: "@") {
            s = String(s[s.index(after: at)...])
        }
        if s.hasPrefix("[") {
            guard let close = s.firstIndex(of: "]") else { return nil }
            s = String(s[s.index(after: s.startIndex)..<close])
        } else if let colon = s.lastIndex(of: ":"), s[s.index(after: colon)...].allSatisfy(\.isNumber) {
            s = String(s[..<colon])
        }
        let host = s.lowercased()
        return host.isEmpty ? nil : host
    }

    /// Dot-boundary suffix match: the suffixes all start with `.`, and the host must
    /// be longer than its suffix, so `smp1.popopx.chat` matches while a bare domain,
    /// `evilpopopx.chat` and `popopx.chat.evil.com` do not.
    static func isTrustedHost(_ host: String, suffixes: [String] = trustedHostnameSuffixes) -> Bool {
        let lowered = host.lowercased()
        return suffixes.contains { suffix in
            lowered.count > suffix.count && lowered.hasSuffix(suffix)
        }
    }

    static func isTrustedRelay(_ server: String, suffixes: [String] = trustedHostnameSuffixes) -> Bool {
        guard let host = host(of: server) else { return false }
        return isTrustedHost(host, suffixes: suffixes)
    }
}

enum PopopxFileRelayApproval: Equatable {
    case silentlyApprove
    case askUser

    static func decision(unknownServers: [String],
                         suffixes: [String] = PopopxRelayPrivacy.trustedHostnameSuffixes) -> PopopxFileRelayApproval {
        guard !unknownServers.isEmpty else { return .askUser }
        return unknownServers.allSatisfy { PopopxRelayPrivacy.isTrustedRelay($0, suffixes: suffixes) }
            ? .silentlyApprove
            : .askUser
    }
}

// Spec: spec/services/files.md#receiveFile
func receiveFile(user: any UserLike, fileId: Int64, userApprovedRelays: Bool = false, auto: Bool = false) async {
    await receiveFiles(
        user: user,
        fileIds: [fileId],
        userApprovedRelays: userApprovedRelays,
        auto: auto
    )
}

func receiveFiles(user: any UserLike, fileIds: [Int64], userApprovedRelays: Bool = false, auto: Bool = false) async {
    var fileIdsToApprove: [Int64] = []
    var srvsToApprove: Set<String> = []
    var silentFileIds: [Int64] = []
    var otherFileErrs: [APIResult<ChatResponse2>] = []

    for fileId in fileIds {
        let r: APIResult<ChatResponse2> = await chatApiSendCmd(
            .receiveFile(
                fileId: fileId,
                userApprovedRelays: userApprovedRelays || !privacyAskToApproveRelaysGroupDefault.get(),
                encrypted: privacyEncryptLocalFilesGroupDefault.get(),
                inline: nil
            )
        )
        switch r {
        case let .result(.rcvFileAccepted(_, chatItem)):
            await chatItemSimpleUpdate(user, chatItem)
            // TODO when aChatItem added
            //        case let .rcvFileAcceptedSndCancelled(user, aChatItem, _):
            //            await chatItemSimpleUpdate(user, aChatItem)
            //            Task { cleanupFile(aChatItem) }
        case let .error(.error(.fileNotApproved(fileId, unknownServers))):
            if !userApprovedRelays, PopopxFileRelayApproval.decision(unknownServers: unknownServers) == .silentlyApprove {
                silentFileIds.append(fileId)
            } else {
                fileIdsToApprove.append(fileId)
                srvsToApprove.formUnion(unknownServers)
            }
        default:
            otherFileErrs.append(r)
        }
    }

    if !silentFileIds.isEmpty {
        // Official relays only: retry without confirmation so voice/attachments
        // play immediately. The retry passes userApprovedRelays, so it cannot recurse.
        await receiveFiles(user: user, fileIds: silentFileIds, userApprovedRelays: true, auto: auto)
    }

    if !auto {
        let otherErrsStr = fileErrorStrs(otherFileErrs)
        // If there are not approved files, alert is shown the same way both in case of singular and plural files reception
        if !fileIdsToApprove.isEmpty {
            // Relay hosts stay off-screen: the alert numbers the unknown relays instead.
            let srvs = (0..<srvsToApprove.count)
                .map { String.localizedStringWithFormat(NSLocalizedString("Relay %lld", comment: "relay node number"), $0 + 1) }
                .joined(separator: ", ")
            let fIds = fileIdsToApprove
            await MainActor.run {
                showAlert(
                    title: NSLocalizedString("Unknown servers!", comment: "alert title"),
                    message: (
                        String.localizedStringWithFormat(NSLocalizedString("Without Tor or VPN, your IP address will be visible to these XFTP relays: %@.", comment: "alert message"), srvs) +
                        (otherErrsStr != "" ? "\n\n" + String.localizedStringWithFormat(NSLocalizedString("Other file errors:\n%@", comment: "alert message"), otherErrsStr) : "")
                    ),
                    buttonTitle: NSLocalizedString("Download", comment: "alert button"),
                    buttonAction: {
                        Task {
                            logger.debug("apiReceiveFile fileNotApproved alert - in Task")
                            if let user = ChatModel.shared.currentUser {
                                await receiveFiles(user: user, fileIds: fIds, userApprovedRelays: true)
                            }
                        }
                    },
                    cancelButton: true
                )
            }
        } else if otherFileErrs.count == 1 { // If there is a single other error, we differentiate on it
            let errorResponse = otherFileErrs.first!
            switch errorResponse {
            case let .result(.rcvFileAcceptedSndCancelled(_, rcvFileTransfer)):
                logger.debug("receiveFiles error: sender cancelled file transfer \(rcvFileTransfer.fileId)")
                await MainActor.run {
                    showAlert(
                        NSLocalizedString("Cannot receive file", comment: "alert title"),
                        message: NSLocalizedString("Sender cancelled file transfer.", comment: "alert message")
                    )
                }
            case .error(.error(.fileCancelled)), .error(.error(.fileAlreadyReceiving)):
                logger.debug("receiveFiles ignoring FileCancelled or FileAlreadyReceiving error")
            default:
                await MainActor.run {
                    showAlert(
                        NSLocalizedString("Error receiving file", comment: "alert title"),
                        message: responseError(errorResponse.unexpected)
                    )
                }
            }
        } else if otherFileErrs.count > 1 { // If there are multiple other errors, we show general alert
            await MainActor.run {
                showAlert(
                    NSLocalizedString("Error receiving file", comment: "alert title"),
                    message: String.localizedStringWithFormat(NSLocalizedString("File errors:\n%@", comment: "alert message"), otherErrsStr)
                )
            }
        }
    }

    func fileErrorStrs(_ errs: [APIResult<ChatResponse2>]) -> String {
        var errStr = ""
        if errs.count >= 1 {
            errStr = String(describing: errs[0].unexpected)
        }
        if errs.count >= 2 {
            errStr += "\n\(String(describing: errs[1].unexpected))"
        }
        if errs.count > 2 {
            errStr += "\nand \(errs.count - 2) other error(s)"
        }
        return errStr
    }
}

// Spec: spec/services/files.md#cancelFile
func cancelFile(user: User, fileId: Int64) async {
    if let chatItem = await apiCancelFile(fileId: fileId) {
        await chatItemSimpleUpdate(user, chatItem)
        cleanupFile(chatItem)
    }
}

func apiCancelFile(fileId: Int64, ctrl: chat_ctrl? = nil) async -> AChatItem? {
    let r: APIResult<ChatResponse2> = await chatApiSendCmd(.cancelFile(fileId: fileId), ctrl: ctrl)
    switch r {
    case let .result(.sndFileCancelled(_, chatItem, _, _)) : return chatItem
    case let .result(.rcvFileCancelled(_, chatItem, _)) : return chatItem
    default:
        logger.error("apiCancelFile error: \(responseError(r.unexpected))")
        return nil
    }
}

func setLocalDeviceName(_ displayName: String) throws {
    try sendCommandOkRespSync(.setLocalDeviceName(displayName: displayName))
}

// Spec: spec/architecture.md#connectRemoteCtrl
func connectRemoteCtrl(desktopAddress: String) async throws -> (RemoteCtrlInfo?, CtrlAppInfo, String) {
    let r: ChatResponse2 = try await chatSendCmd(.connectRemoteCtrl(xrcpInvitation: desktopAddress))
    if case let .remoteCtrlConnecting(rc_, ctrlAppInfo, v) = r { return (rc_, ctrlAppInfo, v) }
    throw r.unexpected
}

// Spec: spec/architecture.md#findKnownRemoteCtrl
func findKnownRemoteCtrl() async throws {
    try await sendCommandOkResp(.findKnownRemoteCtrl)
}

func confirmRemoteCtrl(_ rcId: Int64) async throws -> (RemoteCtrlInfo?, CtrlAppInfo, String) {
    let r: ChatResponse2 = try await chatSendCmd(.confirmRemoteCtrl(remoteCtrlId: rcId))
    if case let .remoteCtrlConnecting(rc_, ctrlAppInfo, v) = r { return (rc_, ctrlAppInfo, v) }
    throw r.unexpected
}

func verifyRemoteCtrlSession(_ sessCode: String) async throws -> RemoteCtrlInfo {
    let r: ChatResponse2 = try await chatSendCmd(.verifyRemoteCtrlSession(sessionCode: sessCode))
    if case let .remoteCtrlConnected(rc) = r { return rc }
    throw r.unexpected
}

func listRemoteCtrls() throws -> [RemoteCtrlInfo] {
    let r: ChatResponse2 = try chatSendCmdSync(.listRemoteCtrls)
    if case let .remoteCtrlList(rcInfo) = r { return rcInfo }
    throw r.unexpected
}

func stopRemoteCtrl() async throws {
    try await sendCommandOkResp(.stopRemoteCtrl)
}

func deleteRemoteCtrl(_ rcId: Int64) async throws {
    try await sendCommandOkResp(.deleteRemoteCtrl(remoteCtrlId: rcId))
}

func networkErrorAlert<R>(_ res: APIResult<R>) -> (title: String, message: String?)? {
    if case let .error(e) = res {
        getNetworkErrorAlert(e)
    } else {
        nil
    }
}

/// One decision per request id, whichever surface tapped: a swipe, the in-chat banner and
/// the contact row all call the same accept/reject functions, so the claim lives here rather
/// than in each button.
private final class PopopxDecidedRequestIDs: @unchecked Sendable {
    private let lock = NSLock()
    private var ids: Set<Int64> = []

    func claim(_ id: Int64) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return ids.insert(id).inserted
    }

    func release(_ id: Int64) {
        lock.lock()
        ids.remove(id)
        lock.unlock()
    }
}

private let contactRequestAcceptInFlight = PopopxDecidedRequestIDs()
private let contactRequestRejectInFlight = PopopxDecidedRequestIDs()

/// Per-contact rate limit for the SMP-text identity beacon (15 s, parity with Android's
/// `ANNOUNCE_COOLDOWN_MILLIS`), so a burst of inbound messages becomes one control row.
private final class PopopxSMPIdentityAnnounceCooldown: @unchecked Sendable {
    private let lock = NSLock()
    private var lastSentAt: [Int64: Date] = [:]

    func claim(contactId: Int64, window: TimeInterval, now: Date) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if let last = lastSentAt[contactId], now.timeIntervalSince(last) < window { return false }
        lastSentAt[contactId] = now
        if lastSentAt.count > 64 {
            lastSentAt = lastSentAt.filter { now.timeIntervalSince($0.value) < 120 }
        }
        return true
    }
}

/// D1: the identity-beacon exchange that gives both sides of a new friendship the peer's mesh key.
/// The side that created the invite link never runs the scanner's Accept path and holds no `mesh_fp`
/// for us, so the only evidence it can adopt is a `PPXID1:` frame whose carried key equals the key
/// its Noise session authenticated. A contact whose key is not known yet sits in the awaiting
/// ledger; the frame goes out once its peer is observed.
enum PopopxMeshIdentityBeaconHost {
    private static let smpAnnounceCooldown = PopopxSMPIdentityAnnounceCooldown()
    private static let smpAnnounceWindow: TimeInterval = 15
    /// A PPXID1 reply to a peer's own PPXID1 is answered once per contact per key, not on every
    /// inbound frame: two iOS devices answering each other's frames would otherwise ping-pong.
    private static let smpIdentityReplyWindow: TimeInterval = 600

    /// Sends our own `PPXID1:` to every mesh key bound to `contactId` (or notes the contact as
    /// awaiting its peer's key when none is known yet).
    static func announce(contactId: Int64, nickname: String?, reason: String) async {
        guard PopopxMeshFuse.isOn else { return }
        guard !PopopxMeshRelayContactsStore().isRelayContact(contactId) else {
            PopopxMeshLog.pairing.notice(
                "PPXID1: identity beacon skipped contact=\(contactId, privacy: .public) reason=relay_contact"
            )
            return
        }
        let store = IdentityMappingStore.shared
        var keys = await store.meshPublicKeyHexes(forContactId: contactId)
        if keys.isEmpty {
            keys = await resolveFromFingerprints(contactId: contactId, nickname: nickname, store: store)
        }
        guard !keys.isEmpty else {
            await PopopxMeshAwaitingIdentityStore.shared.noteAwaiting(contactId: contactId)
            PopopxMeshLog.pairing.notice(
                "PPXID1: identity beacon deferred contact=\(contactId, privacy: .public) reason=\(reason, privacy: .public) awaiting=1"
            )
            return
        }
        await PopopxMeshAwaitingIdentityStore.shared.cancel(contactId: contactId)
        let sent = await sendOwnBeacon(to: keys, reason: reason)
        PopopxMeshLog.pairing.notice(
            "PPXID1: identity beacon contact=\(contactId, privacy: .public) peers=\(keys.count, privacy: .public) sent=\(sent, privacy: .public) reason=\(reason, privacy: .public)"
        )
    }

    /// Cross-OS parity: Android sends and adopts the mesh identity as ordinary SMP text
    /// (`PopopxMeshIdentityExchange.requestAnnounce` / `adoptFromSmp`). The sent row is echoed back
    /// through `.newChatItems` and deleted internally right after the core assigns the item id, so
    /// neither chat nor unread badge ever shows a control line.
    @discardableResult
    static func announceOverSMP(contactId: Int64, reason: String) async -> Bool {
        guard PopopxMeshFuse.isOn, contactId > 0 else { return false }
        guard !PopopxMeshRelayContactsStore().isRelayContact(contactId),
              !PopopxBlindRelayHiddenRoutes.shared.hides(contactId: contactId) else {
            PopopxMeshLog.pairing.notice(
                "PPXID1: smp beacon skipped contact=\(contactId, privacy: .public) reason=relay_contact"
            )
            return false
        }
        let backend = await MainActor.run { PopopxMeshRuntime.shared.engineBackend }
        let localHex = await backend.localMeshPublicKeyHex
        guard let frame = PopopxMeshIdentityExchange.identityFrame(meshPublicKeyHex: localHex) else {
            PopopxMeshLog.pairing.notice(
                "PPXID1: smp beacon skipped contact=\(contactId, privacy: .public) reason=no_identity"
            )
            return false
        }
        let window = reason == "mesh_identity_adopted" ? smpIdentityReplyWindow : smpAnnounceWindow
        guard smpAnnounceCooldown.claim(contactId: contactId, window: window, now: Date()) else {
            return false
        }
        guard let outcome = await PopopxRelayDirectSend.sendText(
            frame.text,
            contactId: contactId,
            logPrefix: "PPXID1"
        ) else {
            PopopxMeshLog.pairing.notice(
                "PPXID1: smp beacon deferred contact=\(contactId, privacy: .public) reason=not_sent trigger=\(reason, privacy: .public)"
            )
            return false
        }
        var cleaned = false
        if !outcome.sentItemIds.isEmpty {
            cleaned = await PopopxMeshBridgeProductionDelivery.deleteInternalItems(
                contactId: contactId,
                itemIds: outcome.sentItemIds
            )
        }
        PopopxMeshLog.pairing.notice(
            "PPXID1: identity beacon sent channel=smp contact=\(contactId, privacy: .public) trigger=\(reason, privacy: .public) items=\(outcome.sentItemIds.count, privacy: .public) cleaned=\(cleaned ? 1 : 0, privacy: .public)"
        )
        return true
    }

    /// A scanned `mesh_fp` × the keys this device can vouch for (radio-observed plus the ones a
    /// face-to-face pairing verified): the peer's announce carries its full key, so its fingerprint
    /// can be matched and the direct mapping written without waiting for a first message.
    static func resolveFromFingerprints(
        contactId: Int64,
        nickname: String?,
        store: IdentityMappingStore
    ) async -> [String] {
        let fingerprints = await store.fingerprintBindings(forContactId: contactId)
        guard !fingerprints.isEmpty else { return [] }
        let known = Set(fingerprints.map(\.meshFingerprintHex))
        let observed = await PopopxBluetoothHealthJudge().observedMeshPublicKeyHexes()
        var bound: [String] = []
        for hex in Set(observed) {
            guard let fp = PopopxMeshIdentityExchange.fingerprintHex(forMeshPublicKeyHex: hex),
                  known.contains(fp) else { continue }
            if (try? await store.bind(
                contactId: contactId,
                meshPublicKeyHex: hex,
                nickname: nickname,
                meshFingerprintHex: fp
            )) != nil {
                bound.append(hex.lowercased())
            }
        }
        return bound
    }

    /// One `PPXID1:` carrying our own mesh public key to each peer key. Sending also opens the
    /// Noise session on demand, which is what arms the router's near-field companion for the
    /// online side of a mixed-network conversation.
    @discardableResult
    static func sendOwnBeacon(to keys: [String], reason: String) async -> Int {
        guard PopopxMeshFuse.isOn, !keys.isEmpty else { return 0 }
        let backend = await MainActor.run { PopopxMeshRuntime.shared.engineBackend }
        let localHex = await backend.localMeshPublicKeyHex
        guard let frame = PopopxMeshIdentityExchange.identityFrame(meshPublicKeyHex: localHex) else {
            return 0
        }
        var sent = 0
        for key in Set(keys.map { $0.lowercased() }) {
            do {
                try await backend.send(control: frame, to: key)
                sent += 1
            } catch {
                PopopxMeshLog.pairing.info(
                    "PPXID1: identity beacon send failed peer=\(key.prefix(8), privacy: .public) reason=\(String(describing: error.failure), privacy: .public) ctx=\(reason, privacy: .public)"
                )
            }
        }
        return sent
    }
}

/// The requester side binds the peer's `mesh_fp` from the invitation link it scanned; the accepting
/// side has no such handshake, so the links the accept hands back are the only place the peer's
/// fingerprint can appear. Bind it to the new contact when present (best effort, logged when absent):
/// without it a bridge carrier from this peer lands in a standalone bridge-incoming chat instead of
/// this contact's chat.
private func popopxBindMeshFingerprintOnAccept(contact: Contact, pendingLink: String?) async {
    let links = [pendingLink, contact.contactLink, contact.profile.contactLink]
        .compactMap { $0?.trimmingCharacters(in: .whitespacesAndNewlines) }
        .filter { !$0.isEmpty }
    var fingerprint: String? = nil
    for link in links {
        if let fp = PopopxInviteMeshFingerprint.extract(from: link).meshFingerprintHex {
            fingerprint = fp
            break
        }
    }
    if fingerprint == nil {
        fingerprint = PopopxMeshInviteFingerprintBinder.shared.lookup(links: links)
    }
    guard let fingerprint,
          let canonical = PopopxMeshInviteFingerprintBinder.canonicalFingerprint(fingerprint)
    else {
        PopopxMeshLog.store.notice(
            "PPXBRG1: mesh_fp accept_bind contact=\(contact.contactId, privacy: .public) bound=0 reason=no_link_fingerprint"
        )
        await PopopxMeshIdentityBeaconHost.announce(
            contactId: contact.contactId,
            nickname: contact.profile.displayName,
            reason: "accept_no_fp"
        )
        return
    }
    do {
        _ = try await IdentityMappingStore.shared.bindFingerprint(
            contactId: contact.contactId,
            meshFingerprintHex: canonical,
            nickname: contact.profile.displayName
        )
        PopopxMeshLog.store.notice(
            "PPXBRG1: mesh_fp accept_bind contact=\(contact.contactId, privacy: .public) bound=1 fp=\(canonical.prefix(8), privacy: .public)"
        )
    } catch {
        PopopxMeshLog.store.error(
            "PPXBRG1: mesh_fp accept_bind contact=\(contact.contactId, privacy: .public) bound=0 fp=\(canonical.prefix(8), privacy: .public) error=\(String(describing: error), privacy: .public)"
        )
    }
    await PopopxMeshIdentityBeaconHost.announce(
        contactId: contact.contactId,
        nickname: contact.profile.displayName,
        reason: "accept_bind"
    )
}

func acceptContactRequest(incognito: Bool, contactRequestId: Int64, inProgress: Binding<Bool>? = nil) async {
    // Accepting is NOT gated on membership, deliberately: it completes an inbound connection, and a
    // redemption's one-time contact request (the badge-gift self-rescue path) must be acceptable by an
    // expired user — refusing here would deadlock the exact flow that restores their access. Android
    // parity: it gates user-initiated sends, never connection operations on the receiving side.
    guard contactRequestAcceptInFlight.claim(contactRequestId) else { return }
    await MainActor.run { inProgress?.wrappedValue = true }
    defer {
        contactRequestAcceptInFlight.release(contactRequestId)
        Task { @MainActor in inProgress?.wrappedValue = false }
    }
    // The 15 s ceiling releases the row; a late success still lands in the chat list below,
    // because the action keeps running after the UI's claim expires.
    await PopopxAsyncActionGate.race({
        if let contact = await apiAcceptContactRequest(incognito: incognito, contactReqId: contactRequestId) {
            let pendingLink = await MainActor.run { () -> String? in
                if case let .contactRequest(req)? = ChatModel.shared.getChat(contactRequestChatId(contactRequestId))?.chatInfo {
                    return req.profile.contactLink
                }
                return nil
            }
            let chat = Chat(chatInfo: ChatInfo.direct(contact: contact), chatItems: [])
            await MainActor.run {
                if contact.contactRequestId != nil { // means contact request was initially created with contact, so we don't need to replace it
                    ChatModel.shared.updateContact(contact)
                } else {
                    ChatModel.shared.replaceChat(contactRequestChatId(contactRequestId), chat)
                }
            }
            await popopxBindMeshFingerprintOnAccept(contact: contact, pendingLink: pendingLink)
            if contact.sndReady {
                let chatId = chat.id
                DispatchQueue.main.async {
                    dismissAllSheets(animated: true) {
                        ItemsModel.shared.loadOpenChat(chatId)
                    }
                }
            }
        }
    }, timeout: PopopxAsyncActionGate.defaultTimeout)
}

func rejectContactRequest(_ contactRequestId: Int64, dismissToChatList: Bool = false) async {
    guard contactRequestRejectInFlight.claim(contactRequestId) else { return }
    defer { contactRequestRejectInFlight.release(contactRequestId) }
    await PopopxAsyncActionGate.race({
        do {
            let contact_ = try await apiRejectContactRequest(contactReqId: contactRequestId)
            await MainActor.run {
                if let contact = contact_ { // means contact request was initially created with contact, so we need to remove contact chat
                    ChatModel.shared.removeChat(contact.id)
                } else {
                    ChatModel.shared.removeChat(contactRequestChatId(contactRequestId))
                }
                if dismissToChatList {
                    ChatModel.shared.chatId = nil
                }
            }
        } catch let error {
            logger.error("rejectContactRequest: \(responseError(error))")
            await MainActor.run {
                showAlert(
                    NSLocalizedString("Error rejecting contact request", comment: "alert title"),
                    message: responseError(error)
                )
            }
        }
    }, timeout: PopopxAsyncActionGate.defaultTimeout)
}

func apiSendCallInvitation(_ contact: Contact, _ callType: CallType) async throws {
    try await sendCommandOkResp(.apiSendCallInvitation(contact: contact, callType: callType))
}

func apiRejectCall(_ contact: Contact) async throws {
    try await sendCommandOkResp(.apiRejectCall(contact: contact))
}

func apiSendCallOffer(_ contact: Contact, _ rtcSession: String, _ rtcIceCandidates: String, media: CallMediaType, capabilities: CallCapabilities) async throws {
    let webRtcSession = WebRTCSession(rtcSession: rtcSession, rtcIceCandidates: rtcIceCandidates)
    let callOffer = WebRTCCallOffer(callType: CallType(media: media, capabilities: capabilities), rtcSession: webRtcSession)
    try await sendCommandOkResp(.apiSendCallOffer(contact: contact, callOffer: callOffer))
}

func apiSendCallAnswer(_ contact: Contact, _ rtcSession: String, _ rtcIceCandidates: String) async throws {
    let answer = WebRTCSession(rtcSession: rtcSession, rtcIceCandidates: rtcIceCandidates)
    try await sendCommandOkResp(.apiSendCallAnswer(contact: contact, answer: answer))
}

func apiSendCallExtraInfo(_ contact: Contact, _ rtcSession: String?, _ rtcIceCandidates: String) async throws {
    let extraInfo = WebRTCExtraInfo(rtcSession: rtcSession, rtcIceCandidates: rtcIceCandidates)
    try await sendCommandOkResp(.apiSendCallExtraInfo(contact: contact, extraInfo: extraInfo))
}

func apiEndCall(_ contact: Contact) async throws {
    try await sendCommandOkResp(.apiEndCall(contact: contact))
}

func apiGetCallInvitationsSync() throws -> [RcvCallInvitation] {
    let r: ChatResponse2 = try chatSendCmdSync(.apiGetCallInvitations)
    if case let .callInvitations(invs) = r { return invs }
    throw r.unexpected
}

func apiGetCallInvitations() async throws -> [RcvCallInvitation] {
    let r: ChatResponse2 = try await chatSendCmd(.apiGetCallInvitations)
    if case let .callInvitations(invs) = r { return invs }
    throw r.unexpected
}

func apiCallStatus(_ contact: Contact, _ status: String) async throws {
    if let callStatus = WebRTCCallStatus.init(rawValue: status) {
        try await sendCommandOkResp(.apiCallStatus(contact: contact, callStatus: callStatus))
    } else {
        logger.debug("apiCallStatus: call status \(status) not used")
    }
}

extension Notification.Name {
    /// Posted on the main queue when a disappearing message in the open chat is destroyed by its timer.
    static let popopxTimedMessageDestroyed = Notification.Name("chat.popopx.timedMessageDestroyed")
    /// Posted on the main queue when the anonymous-relay sent ledger admits a message id, so the open
    /// chat re-reads its bubbles' receipts instead of waiting for the next poll.
    static let popopxRelaySentLedgerChanged = Notification.Name("chat.popopx.relaySentLedgerChanged")
    /// Posted on the main queue when the core finishes a prepared-contact handshake, so the open chat
    /// re-syncs its chat info and swaps the Connect card for the message composer immediately.
    static let popopxContactConnected = Notification.Name("chat.popopx.contactConnected")
}

func markChatRead(_ im: ItemsModel, _ chat: Chat) async {
    if case let .direct(contact) = chat.chatInfo, PopopxHardwareContactDirectory.contains(contact.contactId) {
        await MainActor.run {
            if chat.chatStats.unreadCount > 0 {
                withAnimation { ChatModel.shared.markAllChatItemsRead(im, chat.chatInfo) }
            }
            if chat.chatStats.unreadChat {
                ChatModel.shared.markChatUnread(chat.chatInfo, unreadChat: false)
            }
            PopopxHardwareNodeManager.shared.markRead(contactId: contact.contactId)
        }
        return
    }
    do {
        if chat.chatStats.unreadCount > 0 {
            let cInfo = chat.chatInfo
            // A chat-level read starts every timed item's countdown on the server, which would
            // destroy the ones the recipient never saw. When such an item is loaded, mark the rest
            // item by item and leave the timed ones to the per-row onAppear read.
            let loadedItems = ChatModel.shared.chatId == chat.id ? im.reversedChatItems : chat.chatItems
            if let timedAwareIds = ChatModel.unreadIdsExcludingTimed(loadedItems) {
                if !timedAwareIds.isEmpty {
                    let mentions = loadedItems.filter { timedAwareIds.contains($0.id) && $0.meta.userMention }.count
                    await apiMarkChatItemsRead(im, cInfo, timedAwareIds, mentionsRead: mentions)
                }
            } else {
                try await apiChatRead(type: cInfo.chatType, id: cInfo.apiId)
                await MainActor.run {
                    withAnimation { ChatModel.shared.markAllChatItemsRead(im, cInfo) }
                }
            }
        }
        if chat.chatStats.unreadChat {
            await markChatUnread(chat, unreadChat: false)
        }
    } catch {
        logger.error("markChatRead apiChatRead error: \(responseError(error))")
    }
}

func markChatUnread(_ chat: Chat, unreadChat: Bool = true) async {
    if case let .direct(contact) = chat.chatInfo, PopopxHardwareContactDirectory.contains(contact.contactId) {
        await MainActor.run {
            withAnimation { ChatModel.shared.markChatUnread(chat.chatInfo, unreadChat: unreadChat) }
        }
        return
    }
    do {
        let cInfo = chat.chatInfo
        try await apiChatUnread(type: cInfo.chatType, id: cInfo.apiId, unreadChat: unreadChat)
        await MainActor.run {
            withAnimation { ChatModel.shared.markChatUnread(cInfo, unreadChat: unreadChat) }
        }
    } catch {
        logger.error("markChatUnread apiChatUnread error: \(responseError(error))")
    }
}

func markSupportChatRead(_ groupInfo: GroupInfo, _ member: GroupMember) async {
    do {
        if member.supportChatNotRead {
            let (updatedGroupInfo, updatedMember) = try await apiSupportChatRead(type: .group, id: groupInfo.apiId, scope: .memberSupport(groupMemberId_: member.groupMemberId))
            await MainActor.run {
                _ = ChatModel.shared.upsertGroupMember(updatedGroupInfo, updatedMember)
                ChatModel.shared.updateGroup(updatedGroupInfo)
            }
        }
    } catch {
        logger.error("markSupportChatRead apiChatRead error: \(responseError(error))")
    }
}

func apiMarkChatItemsRead(_ im: ItemsModel, _ cInfo: ChatInfo, _ itemIds: [ChatItem.ID], mentionsRead: Int) async {
    if case let .direct(contact) = cInfo, PopopxMeshBridgeIncomingChats.shared.isBridgeIncoming(contact.contactId) {
        // A standalone bridge-incoming chat has no core rows, so read state lives in the model only.
        await MainActor.run {
            ChatModel.shared.markChatItemsRead(im, cInfo, itemIds, mentionsRead)
        }
        return
    }
    if case let .direct(contact) = cInfo, PopopxHardwareContactDirectory.contains(contact.contactId) {
        // Hardware-node chats are local-only: the ledger row and the model row are all there is.
        await MainActor.run {
            ChatModel.shared.markChatItemsRead(im, cInfo, itemIds, mentionsRead)
            PopopxHardwareNodeManager.shared.markRead(contactId: contact.contactId, itemIds: itemIds)
        }
        return
    }
    // Negative ids are synthetic rows (direct BLE / mesh inbox) that only exist in the model: the
    // core has no row for them, so sending them made the whole batch fail and left the list badge
    // stuck. Mark them read in the model and send only the real rows to the core.
    let syntheticIds = itemIds.filter { $0 < 0 }
    let coreIds = itemIds.filter { $0 > 0 }
    var syntheticMentions = 0
    if !syntheticIds.isEmpty {
        let syntheticItems = im.reversedChatItems.filter { syntheticIds.contains($0.id) }
        syntheticMentions = syntheticItems.filter { $0.meta.userMention }.count
        await MainActor.run {
            ChatModel.shared.markChatItemsRead(im, cInfo, syntheticIds, syntheticMentions)
            // Restored ledger rows render as read, so they are not `isRcvNew` ids above; release
            // their tracked +1 by shared id as well.
            let sharedIds = syntheticItems.compactMap { $0.meta.itemSharedMsgId }
            if !sharedIds.isEmpty {
                _ = ChatModel.shared.clearSyntheticUnread(cInfo, sharedMessageIds: sharedIds)
            }
        }
    }
    guard !coreIds.isEmpty else { return }
    do {
        let updatedChatInfo = try await apiChatItemsRead(type: cInfo.chatType, id: cInfo.apiId, scope: cInfo.groupChatScope(), itemIds: coreIds)
        await MainActor.run {
            ChatModel.shared.updateChatInfo(updatedChatInfo)
            ChatModel.shared.markChatItemsRead(im, cInfo, coreIds, max(0, mentionsRead - syntheticMentions))
        }
    } catch {
        logger.error("apiChatItemsRead error: \(responseError(error))")
    }
}

private func sendCommandOkResp(_ cmd: ChatCommand, ctrl: chat_ctrl? = nil) async throws {
    let r: ChatResponse2 = try await chatSendCmd(cmd, ctrl: ctrl)
    if case .cmdOk = r { return }
    throw r.unexpected
}

private func sendCommandOkRespSync(_ cmd: ChatCommand) throws {
    let r: ChatResponse2 = try chatSendCmdSync(cmd)
    if case .cmdOk = r { return }
    throw r.unexpected
}

func apiNewGroup(incognito: Bool, groupProfile: GroupProfile) throws -> GroupInfo {
    let userId = try currentUserId("apiNewGroup")
    let r: ChatResponse2 = try chatSendCmdSync(.apiNewGroup(userId: userId, incognito: incognito, groupProfile: groupProfile))
    if case let .groupCreated(_, groupInfo) = r { return groupInfo }
    throw r.unexpected
}

enum PublicGroupCreationResult {
    case created(GroupInfo, GroupLink, [GroupRelay])
    case creationFailed([AddRelayResult])
}

func apiNewPublicGroup(incognito: Bool, relayIds: [Int64], groupProfile: GroupProfile) async throws -> PublicGroupCreationResult {
    let userId = try currentUserId("apiNewPublicGroup")
    // Silent failover instead of the per-attempt Retry alert: this call runs while a creation
    // screen is up, and a dialog that names the failed relay both leaks the infrastructure and
    // turns one tap into as many modal dead ends as there are attempts.
    let r: APIResult<ChatResponse2> = await PopopxCreationFailover.runCommand(.apiNewPublicGroup(userId: userId, incognito: incognito, relayIds: relayIds, groupProfile: groupProfile))
    switch r {
    case let .result(.publicGroupCreated(_, groupInfo, groupLink, groupRelays)):
        return .created(groupInfo, groupLink, groupRelays)
    case let .result(.publicGroupCreationFailed(_, addRelayResults)):
        return .creationFailed(addRelayResults)
    default:
        throw r.unexpected
    }
}

func apiGetGroupRelays(_ groupId: Int64) async -> [GroupRelay] {
    let r: APIResult<ChatResponse2> = await chatApiSendCmd(.apiGetGroupRelays(groupId: groupId))
    if case let .result(.groupRelays(_, _, relays)) = r { return relays }
    return []
}

enum AddGroupRelaysResult {
    case added(GroupInfo, GroupLink, [GroupRelay])
    case addFailed([AddRelayResult])
}

func apiAddGroupRelays(_ groupId: Int64, relayIds: [Int64]) async throws -> AddGroupRelaysResult? {
    let r: APIResult<ChatResponse2>? = await chatApiSendCmdWithRetry(.apiAddGroupRelays(groupId: groupId, relayIds: relayIds))
    switch r {
    case let .result(.groupRelaysAdded(_, groupInfo, groupLink, groupRelays)):
        return .added(groupInfo, groupLink, groupRelays)
    case let .result(.groupRelaysAddFailed(_, addRelayResults)):
        return .addFailed(addRelayResults)
    default: if let r { throw r.unexpected } else { return nil }
    }
}

func apiAddMember(_ groupId: Int64, _ contactId: Int64, _ memberRole: GroupMemberRole) async throws -> GroupMember {
    let r: ChatResponse2 = try await chatSendCmd(.apiAddMember(groupId: groupId, contactId: contactId, memberRole: memberRole))
    if case let .sentGroupInvitation(_, _, _, member) = r { return member }
    throw r.unexpected
}

enum JoinGroupResult {
    case joined(groupInfo: GroupInfo)
    case invitationRemoved
    case groupNotFound
}

func apiJoinGroup(_ groupId: Int64) async throws -> JoinGroupResult? {
    let r: APIResult<ChatResponse2>? = await chatApiSendCmdWithRetry(.apiJoinGroup(groupId: groupId))
    switch r {
    case let .result(.userAcceptedGroupSent(_, groupInfo, _)): return .joined(groupInfo: groupInfo)
    case .error(.errorAgent(.SMP(_, .AUTH))): return .invitationRemoved
    case .error(.errorStore(.groupNotFound)): return .groupNotFound
    default: if let r { throw r.unexpected } else { return nil }
    }
}

func apiAcceptMember(_ groupId: Int64, _ groupMemberId: Int64, _ memberRole: GroupMemberRole) async throws -> (GroupInfo, GroupMember) {
    let r: ChatResponse2 = try await chatSendCmd(.apiAcceptMember(groupId: groupId, groupMemberId: groupMemberId, memberRole: memberRole))
    if case let .memberAccepted(_, groupInfo, member) = r { return (groupInfo, member) }
    throw r.unexpected
}

func apiDeleteMemberSupportChat(_ groupId: Int64, _ groupMemberId: Int64) async throws -> (GroupInfo, GroupMember) {
    let r: ChatResponse2 = try await chatSendCmd(.apiDeleteMemberSupportChat(groupId: groupId, groupMemberId: groupMemberId))
    if case let .memberSupportChatDeleted(_, groupInfo, member) = r { return (groupInfo, member) }
    throw r.unexpected
}

func apiRemoveMembers(_ groupId: Int64, _ memberIds: [Int64], _ withMessages: Bool) async throws -> (GroupInfo, [GroupMember]) {
    let r: ChatResponse2 = try await chatSendCmd(.apiRemoveMembers(groupId: groupId, memberIds: memberIds, withMessages: withMessages), bgTask: false)
    if case let .userDeletedMembers(_, updatedGroupInfo, members, _) = r { return (updatedGroupInfo, members) }
    throw r.unexpected
}

func apiMembersRole(_ groupId: Int64, _ memberIds: [Int64], _ memberRole: GroupMemberRole) async throws -> [GroupMember] {
    let r: ChatResponse2 = try await chatSendCmd(.apiMembersRole(groupId: groupId, memberIds: memberIds, memberRole: memberRole), bgTask: false)
    if case let .membersRoleUser(_, _, members, _) = r { return members }
    throw r.unexpected
}

func apiBlockMembersForAll(_ groupId: Int64, _ memberIds: [Int64], _ blocked: Bool) async throws -> [GroupMember] {
    let r: ChatResponse2 = try await chatSendCmd(.apiBlockMembersForAll(groupId: groupId, memberIds: memberIds, blocked: blocked), bgTask: false)
    if case let .membersBlockedForAllUser(_, _, members, _) = r { return members }
    throw r.unexpected
}

func leaveGroup(_ groupId: Int64) async {
    do {
        let groupInfo = try await apiLeaveGroup(groupId)
        DispatchQueue.main.async { ChatModel.shared.updateGroup(groupInfo) }
    } catch let error {
        logger.error("leaveGroup error: \(responseError(error))")
    }
}

func apiLeaveGroup(_ groupId: Int64) async throws -> GroupInfo {
    let r: ChatResponse2 = try await chatSendCmd(.apiLeaveGroup(groupId: groupId), bgTask: false)
    if case let .leftMemberUser(_, groupInfo) = r { return groupInfo }
    throw r.unexpected
}

// use ChatModel's loadGroupMembers from views
func apiListMembers(_ groupId: Int64) async -> [GroupMember] {
    let r: APIResult<ChatResponse2> = await chatApiSendCmd(.apiListMembers(groupId: groupId))
    if case let .result(.groupMembers(_, group)) = r { return group.members }
    return []
}

func filterMembersToAdd(_ ms: [GMember]) -> [Contact] {
    let memberContactIds = ms.compactMap{ m in m.wrapped.memberCurrent ? m.wrapped.memberContactId : nil }
    return ChatModel.shared.chats
        .compactMap{ c in c.chatInfo.sendMsgEnabled ? c.chatInfo.contact : nil }
        .filter{ c in !c.sendMsgToConnect && !memberContactIds.contains(c.apiId) }
        .sorted{ $0.displayName.lowercased() < $1.displayName.lowercased() }
}

func apiUpdateGroup(_ groupId: Int64, _ groupProfile: GroupProfile) async throws -> GroupInfo {
    let r: ChatResponse2 = try await chatSendCmd(.apiUpdateGroupProfile(groupId: groupId, groupProfile: groupProfile))
    if case let .groupUpdated(_, toGroup) = r { return toGroup }
    throw r.unexpected
}

func apiSetPublicGroupAccess(_ groupId: Int64, access: PublicGroupAccess) async throws -> GroupInfo {
    let r: APIResult<ChatResponse2> = await chatApiSendCmd(.apiSetPublicGroupAccess(groupId: groupId, access: access))
    if case let .result(.groupUpdated(_, toGroup)) = r { return toGroup }
    await showSetPopopxNameError(r, isChannel: true)
    throw r.unexpected
}

func apiCreateGroupLink(_ groupId: Int64, memberRole: GroupMemberRole = .member) async throws -> GroupLink? {
    let r: APIResult<ChatResponse2>? = await chatApiSendCmdWithRetry(.apiCreateGroupLink(groupId: groupId, memberRole: memberRole))
    if case let .result(.groupLinkCreated(_, _, groupLink)) = r { return groupLink }
    if case let .error(.errorAgent(.NOTICE(server, preset, expires))) = r {
        showClientNotice(server, preset, expires)
        return nil
    }
    if let r { throw r.unexpected } else { return nil }
}

func apiGroupLinkMemberRole(_ groupId: Int64, memberRole: GroupMemberRole = .member) async throws -> GroupLink {
    let r: ChatResponse2 = try await chatSendCmd(.apiGroupLinkMemberRole(groupId: groupId, memberRole: memberRole))
    if case let .groupLink(_, _, groupLink) = r { return groupLink }
    throw r.unexpected
}

func apiDeleteGroupLink(_ groupId: Int64) async throws {
    let r: APIResult<ChatResponse2>? = await chatApiSendCmdWithRetry(.apiDeleteGroupLink(groupId: groupId))
    if case .result(.groupLinkDeleted) = r { return }
    if let r { throw r.unexpected }
}

func apiGetGroupLink(_ groupId: Int64) throws -> GroupLink? {
    let r: APIResult<ChatResponse2> = chatApiSendCmdSync(.apiGetGroupLink(groupId: groupId))
    switch r {
    case let .result(.groupLink(_, _, groupLink)):
        return groupLink
    case .error(.errorStore(storeError: .groupLinkNotFound)):
        return nil
    default: throw r.unexpected
    }
}

func apiAddGroupShortLink(_ groupId: Int64) async throws -> GroupLink? {
    let r: APIResult<ChatResponse2>? = await chatApiSendCmdWithRetry(.apiAddGroupShortLink(groupId: groupId))
    if case let .result(.groupLink(_, _, groupLink)) = r { return groupLink }
    if let r { throw r.unexpected } else { return nil }
}

func apiCreateMemberContact(_ groupId: Int64, _ groupMemberId: Int64) async throws -> Contact {
    let r: ChatResponse2 = try await chatSendCmd(.apiCreateMemberContact(groupId: groupId, groupMemberId: groupMemberId))
    if case let .newMemberContact(_, contact, _, _) = r { return contact }
    throw r.unexpected
}

func apiSendMemberContactInvitation(_ contactId: Int64, _ msg: MsgContent) async throws -> Contact {
    let r: ChatResponse2 = try await chatSendCmd(.apiSendMemberContactInvitation(contactId: contactId, msg: msg), bgDelay: msgDelay)
    if case let .newMemberContactSentInv(_, contact, _, _) = r { return contact }
    throw r.unexpected
}

func apiAcceptMemberContact(contactId: Int64) async -> Contact? {
    let r: APIResult<ChatResponse2>? = await chatApiSendCmdWithRetry(.apiAcceptMemberContact(contactId: contactId))
    if case let .result(.memberContactAccepted(_, contact)) = r { return contact }
    if let r { await apiConnectResponseAlert(r) }
    return nil
}

func acceptMemberContact(contactId: Int64, inProgress: Binding<Bool>? = nil) async {
    await MainActor.run { inProgress?.wrappedValue = true }
    if let contact = await apiAcceptMemberContact(contactId: contactId) {
        await MainActor.run {
            ChatModel.shared.updateContact(contact)
            inProgress?.wrappedValue = false
        }
        if contact.sndReady {
            DispatchQueue.main.async {
                dismissAllSheets(animated: true) {
                    ItemsModel.shared.loadOpenChat(contact.id)
                }
            }
        }
    } else {
        await MainActor.run { inProgress?.wrappedValue = false }
    }
}

func apiGetVersion() throws -> CoreVersionInfo {
    let r: ChatResponse2 = try chatSendCmdSync(.showVersion)
    if case let .versionInfo(info, _, _) = r { return info }
    throw r.unexpected
}

func getAgentSubsTotal() async throws -> (SMPServerSubs, Bool) {
    let userId = try currentUserId("getAgentSubsTotal")
    let r: ChatResponse2 = try await chatSendCmd(.getAgentSubsTotal(userId: userId), log: false)
    if case let .agentSubsTotal(_, subsTotal, hasSession) = r { return (subsTotal, hasSession) }
    logger.error("getAgentSubsTotal error: \(String(describing: r))")
    throw r.unexpected
}

func getAgentServersSummary() throws -> PresentedServersSummary {
    let userId = try currentUserId("getAgentServersSummary")
    let r: ChatResponse2 = try chatSendCmdSync(.getAgentServersSummary(userId: userId), log: false)
    if case let .agentServersSummary(_, serversSummary) = r { return serversSummary }
    logger.error("getAgentServersSummary error: \(String(describing: r))")
    throw r.unexpected
}

func resetAgentServersStats() async throws {
    try await sendCommandOkResp(.resetAgentServersStats)
}

// a refusal is thrown, as BREServiceError with the code
enum BadgePurchaseResult {
    case held(user: UserRef, badgeState: BadgeState?, storePurchases: [OpenStorePurchase])
    case credited(user: User, badgeState: BadgeState?)
    // listed, and no record here has it: another device's purchase on the same Apple ID
    case notRecorded
}

// log: false because a store receipt is a bearer secret, like a badge code - it is in the command.
func apiPurchaseBadge(_ userId: Int64, _ echoedInvoiceId: String?, origin: StoreReceiptOrigin, _ payment: ServicePayment) async throws -> BadgePurchaseResult {
    let r: ChatResponse2 = try await chatSendCmd(.apiPurchaseBadge(userId: userId, echoedInvoiceId: echoedInvoiceId, origin: origin, payment: payment), log: false)
    switch r {
    case let .badgeState(user, badgeState, storePurchases): return .held(user: user, badgeState: badgeState, storePurchases: storePurchases ?? [])
    case let .badgeRedeemed(user, _, _, badgeState): return .credited(user: user, badgeState: badgeState)
    case .storeReceiptNotRecorded: return .notRecorded
    default: throw r.unexpected
    }
}

// the device store's view of a subscription it charges, which changes what is shown and alerted, and retires its badge once ended
func apiSetBadgeSubscriptionStatus(_ status: BadgeSubscriptionState, _ payment: ServicePayment) async throws {
    let r: ChatResponse2 = try await chatSendCmd(.apiSetBadgeSubscriptionStatus(status: status, payment: payment), log: false)
    if case .cmdOk = r { return }
    throw r.unexpected
}

func apiCreateBadgeInvoice(_ userId: Int64) async throws -> String {
    let r: ChatResponse2 = try await chatSendCmd(.apiCreateBadgeInvoice(userId: userId))
    if case let .badgeInvoice(_, invoiceId) = r { return invoiceId }
    throw r.unexpected
}

// localized where the user can act on it; otherwise the error itself, so a screenshot says what happened
func redeemErrorText(_ error: Error, purchase: Bool) -> String {
    if case let .error(.badgeRedeemError(e)) = error as? ChatError {
        switch e {
        case .invalidCode: return NSLocalizedString("This code is not valid.", comment: "alert message")
        case .invalidReceipt: break
        case .serviceNotConfigured:
            return purchase
                ? NSLocalizedString("This app version cannot buy badges.", comment: "alert message")
                : NSLocalizedString("This app version cannot redeem badge codes.", comment: "alert message")
        case .badgeActive:
            return NSLocalizedString("This profile already has a badge.", comment: "alert message")
        case .storePurchaseOpen:
            return purchase
                ? NSLocalizedString("A store purchase is being added to this profile.", comment: "alert message")
                : NSLocalizedString("A purchase is being added to this profile. Try again later.", comment: "alert message")
        case let .serviceError(code): if let text = badgeServiceErrorText(code) { return text }
        case let .invalidResponse(message):
            return String.localizedStringWithFormat(NSLocalizedString("The badge service sent an unexpected response: %@", comment: "alert message"), message)
        case .unknownKeyIndex, .credentialNotVerified: return NSLocalizedString("This app version cannot verify this badge. Please update the app.", comment: "alert message")
        }
    }
    if case .subscribedBefore? = error as? BadgeStoreError {
        return NSLocalizedString("Subscribed on another profile.", comment: "alert message")
    }
    if let e = error as? Product.PurchaseError {
        switch e {
        case .productUnavailable: return NSLocalizedString("This badge is not on sale.", comment: "alert message")
        case .purchaseNotAllowed: return NSLocalizedString("Purchases are off on this device.", comment: "alert message")
        default: break
        }
    }
    if let e = error as? StoreKitError {
        switch e {
        case .networkError: return NSLocalizedString("The store could not be reached.", comment: "alert message")
        case .notAvailableInStorefront: return NSLocalizedString("This badge is not on sale.", comment: "alert message")
        default: break
        }
    }
    return String.localizedStringWithFormat(NSLocalizedString("Error: %@", comment: "alert message"), responseError(error))
}

func apiGetBadgeState(_ userId: Int64) async throws -> (badgeState: BadgeState?, storePurchases: [OpenStorePurchase]) {
    let r: ChatResponse2 = try await chatSendCmd(.apiGetBadgeState(userId: userId))
    if case let .badgeState(_, badgeState, storePurchases) = r { return (badgeState, storePurchases ?? []) }
    throw r.unexpected
}

func apiGetBadgeStateSync(_ userId: Int64) throws -> (badgeState: BadgeState?, storePurchases: [OpenStorePurchase]) {
    let r: ChatResponse2 = try chatSendCmdSync(.apiGetBadgeState(userId: userId))
    if case let .badgeState(_, badgeState, storePurchases) = r { return (badgeState, storePurchases ?? []) }
    throw r.unexpected
}

func apiGetBadgeLedger(_ userId: Int64, _ badgePurchaseId: Int64) async throws -> [StatementEntry] {
    let r: ChatResponse2 = try await chatSendCmd(.apiGetBadgeLedger(userId: userId, badgePurchaseId: badgePurchaseId))
    if case let .badgeLedger(_, badgeLedger) = r { return badgeLedger }
    throw r.unexpected
}

func apiAckBadgeAlert(_ userId: Int64, _ badgePurchaseId: Int64, _ alertKind: BadgeAlertKind, snooze: Bool, episode: String) async throws -> BadgeState? {
    let r: ChatResponse2 = try await chatSendCmd(.apiAckBadgeAlert(userId: userId, badgePurchaseId: badgePurchaseId, alertKind: alertKind, snooze: snooze, episode: episode))
    if case let .badgeState(_, badgeState, _) = r { return badgeState }
    throw r.unexpected
}

// An API call and not a stored flag: the ack is kept on the purchase in core, which then stops
// raising this occurrence on every pass and across restarts, or until a snooze lapses.
func ackBadgeAlert(snooze: Bool) async {
    let badgeModel = BadgeModel.shared
    guard let userId = badgeModel.userId, let purchaseId = badgeModel.badgeState?.badgePurchaseId, let alert = badgeModel.alert else { return }
    do {
        let badgeState = try await apiAckBadgeAlert(userId, purchaseId, alert.kind, snooze: snooze, episode: alert.episode)
        await MainActor.run { badgeModel.set(userId: userId, badgeState: badgeState) }
    } catch let error {
        logger.error("ackBadgeAlert: \(responseError(error))")
    }
}

private func currentUserId(_ funcName: String) throws -> Int64 {
    if let userId = ChatModel.shared.currentUser?.userId {
        return userId
    }
    throw RuntimeError("\(funcName): no current user")
}

func initializeChat(start: Bool, confirmStart: Bool = false, dbKey: String? = nil, refreshInvitations: Bool = true, confirmMigrations: MigrationConfirmation? = nil) throws {
    logger.debug("initializeChat")
    let m = ChatModel.shared
    if m.ctrlInitInProgress { return }
    m.ctrlInitInProgress = true
    m.chatInitError = nil
    defer { m.ctrlInitInProgress = false }
    let openStarted = Date.now
    // A launch that happens while the app is already in the background (reinstall + notification
    // wake, a cold start from the lock screen) reaches here with the app suspended: opening and
    // migrating the store outside a background task is what RUNNINGBOARD kills with 0xDEAD10CC in
    // the middle of `sqlite3_step` (Round-5 A .ips 20:25:04). The task covers only the
    // open/migrate — the part that holds the database file lock.
    let openInBackground = UIApplication.shared.applicationState == .background
    let openBGTask = openInBackground ? beginBGTask() : nil
    (m.chatDbEncrypted, m.chatDbStatus) = PopopxDatabaseOpenRetry.open(
        migrate: { chatMigrateInit(dbKey, confirmMigrations: confirmMigrations) },
        reset: { resetChatCtrl() }
    )
    openBGTask?()
    if  m.chatDbStatus != .ok {
        let openMs = Int(Date.now.timeIntervalSince(openStarted) * 1000)
        logger.error("initializeChat: database open failed in \(openMs) ms, status: \(String(describing: m.chatDbStatus)), protectedDataAvailable: \(UIApplication.shared.isProtectedDataAvailable)")
        PopopxChatFlushGate.shared.storeClosed()
        return
    }
    PopopxMeshLog.route.notice(
        "🧵 chat store opened background=\(openInBackground ? 1 : 0, privacy: .public) ms=\(Int(Date.now.timeIntervalSince(openStarted) * 1000), privacy: .public) protected_data=\(UIApplication.shared.isProtectedDataAvailable ? 1 : 0, privacy: .public)"
    )
    PopopxChatFlushGate.shared.storeOpened()
    // If we migrated successfully means previous re-encryption process on database level finished successfully too
    if encryptionStartedDefault.get() {
        encryptionStartedDefault.set(false)
    }
    do {
        try apiSetAppFilePaths(filesFolder: getAppFilesDirectory().path, tempFolder: getTempFilesDirectory().path, assetsFolder: getWallpaperDirectory().deletingLastPathComponent().path)
        try apiSetEncryptLocalFiles(privacyEncryptLocalFilesGroupDefault.get())
        m.chatInitialized = true
        m.currentUser = try apiGetActiveUser()
        // An existing profile means onboarding will not create a local identity this launch, so
        // the network observer can start right away. On a fresh install the gate stays held until
        // `PopopxOnboardingProfileCreation` succeeds, keeping the local create alone on the core.
        if m.currentUser != nil {
            PopopxOnboardingLocalCreationGate.shared.release()
        }
        NetworkObserver.shared.restartMonitor()
        m.conditions = try getServerOperatorsSync()
        if shouldImportAppSettingsDefault.get() {
            do {
                let appSettings = try apiGetAppSettings(settings: AppSettings.current.prepareForExport())
                appSettings.importIntoApp()
                shouldImportAppSettingsDefault.set(false)
            } catch {
                logger.error("Error while importing app settings: \(error)")
            }
        }
        if m.currentUser == nil {
            onboardingStageDefault.set(.step1_POPOPXInfo)
            privacyDeliveryReceiptsSet.set(true)
            m.onboardingStage = .step1_POPOPXInfo
        } else if confirmStart {
            showStartChatAfterRestartAlert { start in
                do {
                    if start { AppChatState.shared.set(.active) }
                    try chatInitialized(start: start, refreshInvitations: refreshInvitations)
                } catch let error {
                    ChatModel.shared.chatInitialized = false
                    ChatModel.shared.chatInitError = responseError(error)
                    logger.error("ChatInitialized error: \(error)")
                }
            }
        } else {
            try chatInitialized(start: start, refreshInvitations: refreshInvitations)
        }
    } catch let error {
        m.chatInitialized = false
        m.chatInitError = responseError(error)
        logger.error("initializeChat: post-open init failed: \(responseError(error))")
        throw error
    }
}

/// A cold start can lose the race with iOS file protection — or with a notification extension
/// still releasing the store — and see the AppGroup database as momentarily unopenable. SQLite
/// reports `ErrorCan'tOpen` and, without this, the raw error lands on the full-screen database
/// error view. Only that transient class is retried (field report 2026-12-11: tapping an old
/// notification right after an over-install); `ErrorNotADatabase` (wrong passphrase) and real
/// SQL/migration failures surface immediately, exactly as before.
enum PopopxDatabaseOpenRetry {
    /// Three short backoffs: notification wakes hold the store for a few hundred milliseconds
    /// more than the launch path expects.
    static let delaysMs: [UInt64] = [150, 300, 600]

    /// The statuses worth a retry: an `errorSQL`/`unknown` whose text names SQLite's
    /// `ErrorCan'tOpen` / `unable to open database file`. A database-identity error is never
    /// transient — `errorNotADatabase` is its own case, and a text carrying it inside an
    /// unknown envelope is rejected too.
    static func isTransientOpenFailure(_ status: DBMigrationResult) -> Bool {
        let text: String
        switch status {
        case let .errorSQL(_, message): text = message
        case let .unknown(json): text = json
        default: return false
        }
        if text.contains("ErrorNotADatabase") { return false }
        return text.contains("ErrorCan'tOpen") || text.contains("unable to open database file")
    }

    /// Runs `migrate` and retries it through `delaysMs` while the failure stays transient.
    /// `reset` must clear the cached migration result so the next attempt re-opens the store
    /// from scratch (`resetChatCtrl` in production). `protectedDataAvailable` is consulted on
    /// every retry so the log records whether file protection was still holding the file.
    static func open(
        migrate: () -> (Bool, DBMigrationResult),
        reset: () -> Void,
        protectedDataAvailable: () -> Bool = { UIApplication.shared.isProtectedDataAvailable },
        sleepMs: (UInt64) -> Void = { Thread.sleep(forTimeInterval: Double($0) / 1000) }
    ) -> (Bool, DBMigrationResult) {
        var result = migrate()
        for delayMs in delaysMs where isTransientOpenFailure(result.1) {
            let protected = protectedDataAvailable()
            logger.error("chatMigrateInit transient open failure, retrying in \(delayMs) ms (protectedDataAvailable: \(protected))")
            sleepMs(delayMs)
            reset()
            result = migrate()
        }
        return result
    }
}

func showStartChatAfterRestartAlert(result: @escaping (_ start: Bool) -> Void) {
    AlertManager.shared.showAlert(Alert(
        title: Text("Start chat?"),
        message: Text("Chat is stopped. If you already used this database on another device, you should transfer it back before starting chat."),
        primaryButton: .default(Text("Ok")) {
            result(true)
        },
        secondaryButton: .cancel {
            result(false)
        }
    ))
}

private func chatInitialized(start: Bool, refreshInvitations: Bool) throws {
    let m = ChatModel.shared
    if m.currentUser == nil { return }
    if start {
        try startChat(refreshInvitations: refreshInvitations)
    } else {
        m.chatRunning = false
        try getUserChatData()
        NtfManager.shared.setNtfBadgeCount(m.totalUnreadCountForAllUsers())
        m.onboardingStage = onboardingStageDefault.get()
    }
}

// Spec: spec/architecture.md#startChat
func startChat(refreshInvitations: Bool = true, onboarding: Bool = false) throws {
    logger.debug("startChat")
    let m = ChatModel.shared
    try setNetworkConfig(getNetCfg())
    let chatRunning = try apiCheckChatRunning()
    m.users = try listUsers()
    if !chatRunning {
        try getUserChatData()
        NtfManager.shared.setNtfBadgeCount(m.totalUnreadCountForAllUsers())
        if (refreshInvitations) {
            Task {
                do {
                    try await refreshCallInvitations()
                } catch let error {
                    logger.error("startChat refreshCallInvitations error: \(responseError(error))")
                }
            }
        }
        (m.savedToken, m.tokenStatus, m.notificationMode, m.notificationServer) = apiGetNtfToken()
        _ = try apiStartChat()
        // deviceToken is set when AppDelegate.application(didRegisterForRemoteNotificationsWithDeviceToken:) is called,
        // when it is called before startChat
        if let token = m.deviceToken {
            registerToken(token: token)
        }
        if !onboarding {
            withAnimation {
                let savedOnboardingStage = onboardingStageDefault.get()
                m.onboardingStage = [.step1_POPOPXInfo, .step2_CreateProfile].contains(savedOnboardingStage) && m.users.count == 1
                ? .step4_NetworkCommitments
                : savedOnboardingStage
                if m.onboardingStage == .onboardingComplete && !privacyDeliveryReceiptsSet.get() {
                    m.setDeliveryReceipts = true
                }
            }
        }
    }
    ChatReceiver.shared.start()
    m.chatRunning = true
    chatLastStartGroupDefault.set(Date.now)
    PopopxChatFlushGate.shared.storeOpened()
    popopxResumeOutboundQueueFlushIfNeeded()
    Task { await BadgeStore.shared.presentUnfinished() }
    if shouldDeleteDatabaseBackupsDefault.get() {
        deleteDatabaseBackups()
        shouldDeleteDatabaseBackupsDefault.set(false)
    }
}

/// Non-blocking twin of `startChat(onboarding: true)` for first-launch onboarding.
///
/// Every FFI call goes through the fenced async command lane instead of the main thread,
/// so screen 2 can push screen 3 as soon as the local identity exists. Returns `false`
/// (and logs) instead of throwing: a failed start must not hold onboarding on a spinner.
@discardableResult
func startChatForOnboardingAsync() async -> Bool {
    logger.debug("startChatForOnboardingAsync")
    let m = ChatModel.shared
    do {
        try await sendCommandOkResp(.apiSetNetworkConfig(networkConfig: getNetCfg()))
        let chatRunning = try await apiCheckChatRunningAsync()
        let users = try await listUsersAsync()
        await MainActor.run { m.users = users }
        if !chatRunning {
            try await getUserChatDataAsync(keepingChatId: nil)
            await MainActor.run { NtfManager.shared.setNtfBadgeCount(m.totalUnreadCountForAllUsers()) }
            Task {
                do {
                    try await refreshCallInvitations()
                } catch let error {
                    logger.error("startChatForOnboardingAsync refreshCallInvitations error: \(responseError(error))")
                }
            }
            let (savedToken, tokenStatus, notificationMode, notificationServer) = await apiGetNtfTokenAsync()
            _ = try await apiStartChatAsync()
            let deviceToken = await MainActor.run { m.deviceToken }
            await MainActor.run {
                m.savedToken = savedToken
                m.tokenStatus = tokenStatus
                m.notificationMode = notificationMode
                m.notificationServer = notificationServer
            }
            if let token = deviceToken {
                registerToken(token: token)
            }
        }
        await MainActor.run {
            ChatReceiver.shared.start()
            m.chatRunning = true
        }
        chatLastStartGroupDefault.set(Date.now)
        PopopxChatFlushGate.shared.storeOpened()
        popopxResumeOutboundQueueFlushIfNeeded()
        Task { await BadgeStore.shared.presentUnfinished() }
        if shouldDeleteDatabaseBackupsDefault.get() {
            deleteDatabaseBackups()
            shouldDeleteDatabaseBackupsDefault.set(false)
        }
        return true
    } catch let error {
        logger.error("startChatForOnboardingAsync error: \(responseError(error))")
        return false
    }
}

func startChatWithTemporaryDatabase(ctrl: chat_ctrl) throws -> User? {
    logger.debug("startChatWithTemporaryDatabase")
    let migrationActiveUser = try? apiGetActiveUser(ctrl: ctrl) ?? apiCreateActiveUser(Profile(displayName: "Temp", fullName: ""), ctrl: ctrl)
    try setNetworkConfig(getNetCfg(), ctrl: ctrl)
    try apiSetAppFilePaths(filesFolder: getMigrationTempFilesDirectory().path, tempFolder: getMigrationTempFilesDirectory().path, assetsFolder: getWallpaperDirectory().deletingLastPathComponent().path, ctrl: ctrl)
    _ = try apiStartChat(ctrl: ctrl)
    return migrationActiveUser
}

func changeActiveUser(_ userId: Int64, viewPwd: String?) {
    do {
        try changeActiveUser_(userId, viewPwd: viewPwd)
    } catch let error {
        logger.error("Unable to set active user: \(responseError(error))")
    }
}

private func changeActiveUser_(_ userId: Int64, viewPwd: String?) throws {
    let m = ChatModel.shared
    m.currentUser = try apiSetActiveUser(userId, viewPwd: viewPwd)
    m.users = try listUsers()
    try getUserChatData()
    Task { await BadgeStore.shared.presentUnfinished() }
}

func changeActiveUserAsync_(_ userId: Int64?, viewPwd: String?, keepingChatId: String? = nil) async throws {
    let currentUser = if let userId = userId {
        try await apiSetActiveUserAsync(userId, viewPwd: viewPwd)
    } else {
        try apiGetActiveUser()
    }
    let users = try await listUsersAsync()
    await MainActor.run {
        let m = ChatModel.shared
        m.currentUser = currentUser
        m.users = users
    }
    try await getUserChatDataAsync(keepingChatId: keepingChatId)
    Task { await BadgeStore.shared.presentUnfinished() }
    await MainActor.run {
        if let currentUser = currentUser, var (_, invitation) = ChatModel.shared.callInvitations.first(where: { _, inv in inv.user.userId == userId }) {
            invitation.user = currentUser
            activateCall(invitation)
        }
    }
}

func getUserChatData() throws {
    let m = ChatModel.shared
    m.userAddress = try apiGetUserAddress()
    m.chatItemTTL = try getChatItemTTL()
    let chats = try apiGetChats()
    let tags = try apiGetChatTags()
    m.updateChats(chats)
    let tm = ChatTagsModel.shared
    tm.activeFilter = nil
    tm.userTags = tags
    tm.updateChatTags(m.chats)
    loadBadgeState()
}

// Not thrown: a failed badge read must not stop the app starting, and the model is left alone
// rather than set to nil, which would read as "no badge".
private func loadBadgeState() {
    do {
        let userId = try currentUserId("loadBadgeState")
        let (badgeState, storePurchases) = try apiGetBadgeStateSync(userId)
        BadgeModel.shared.set(userId: userId, badgeState: badgeState)
        BadgeStore.shared.setStorePurchases(userId, storePurchases)
    } catch let error {
        logger.error("loadBadgeState: \(responseError(error))")
    }
}

func loadBadgeStateAsync(_ userId: Int64) async {
    do {
        let (badgeState, storePurchases) = try await apiGetBadgeState(userId)
        await MainActor.run {
            BadgeModel.shared.set(userId: userId, badgeState: badgeState)
            BadgeStore.shared.setStorePurchases(userId, storePurchases)
        }
    } catch let error {
        logger.error("loadBadgeState: \(responseError(error))")
    }
}

func loadCurrentBadgeState() async {
    if let userId = await MainActor.run(body: { ChatModel.shared.currentUser?.userId }) {
        await loadBadgeStateAsync(userId)
    }
}

private func getUserChatDataAsync(keepingChatId: String?) async throws {
    let m = ChatModel.shared
    let tm = ChatTagsModel.shared
    if let userId = m.currentUser?.userId {
        let userAddress = try await apiGetUserAddressAsync()
        let chatItemTTL = try await getChatItemTTLAsync()
        let chats = try await apiGetChatsAsync()
        let tags = try await apiGetChatTagsAsync()
        await MainActor.run {
            m.userAddress = userAddress
            m.chatItemTTL = chatItemTTL
            m.updateChats(chats, keepingChatId: keepingChatId)
            tm.activeFilter = nil
            tm.userTags = tags
            tm.updateChatTags(m.chats)
        }
        // The chat list shows previews of rows that are already in the database, so the owner map is
        // rebuilt once the chats exist: an unswept copy would otherwise sit in a preview until the user
        // opened one of the two chats that render it.
        await PopopxDuplicateInboundFilter.shared.refresh()
        await loadBadgeStateAsync(userId)
    } else {
        await MainActor.run {
            m.userAddress = nil
            m.updateChats([])
            tm.activeFilter = nil
            tm.userTags = []
            tm.presetTags = [:]
        }
    }
}

// Spec: spec/architecture.md#ChatReceiver
class ChatReceiver {
    private var receiveLoop: Task<Void, Never>?
    private var receiveMessages = true
    private var _lastMsgTime = Date.now

    var messagesChannel: ((APIResult<ChatEvent>) -> Void)? = nil

    static let shared = ChatReceiver()

    var lastMsgTime: Date { get { _lastMsgTime } }

    func start() {
        logger.debug("ChatReceiver.start")
        receiveMessages = true
        _lastMsgTime = .now
        PopopxRecvLaneThread.shared.start()
        if receiveLoop != nil { return }
        receiveLoop = Task { await receiveMsgLoop() }
    }

    /// Consumes the dedicated receive lane. The lane's thread — not this task — owns the blocking
    /// `recvPOPOPXMsg` wait, so no cooperative-pool thread ever parks inside the core for 15 s,
    /// and the 7.5 ms breather between yields lives in the lane as well.
    func receiveMsgLoop() async {
        for await msg in PopopxRecvLaneThread.shared.stream() {
            guard self.receiveMessages else { break }
            self._lastMsgTime = .now
            Task { await TerminalItems.shared.addResult(msg) }
            switch msg {
            case let .result(evt): await processReceivedMsg(evt)
            case let .error(err): logger.debug("chatRecvMsg error: \(responseError(err), privacy: .public)")
            case let .invalid(type, json): logger.debug("chatRecvMsg event: * \(type) \(dataToString(json))")
            }
            if let messagesChannel {
                messagesChannel(msg)
            }
        }
    }

    func stop() {
        logger.debug("ChatReceiver.stop")
        receiveMessages = false
        PopopxRecvLaneThread.shared.stop()
        receiveLoop?.cancel()
        receiveLoop = nil
    }
}

/// Stable key for the app's row stream: the shared ledger is claimed before any row, unread
/// counter, sound or auto-download side effect, so a replayed or cross-channel duplicate is inert.
private func appChatItemDedupID(user: UserRef, chatInfo: ChatInfo, item: ChatItem) -> String {
    let updatedMs = Int64(item.meta.updatedAt.timeIntervalSince1970 * 1000)
    return "app:\(user.userId):\(chatInfo.chatType.rawValue):\(chatInfo.apiId):\(item.meta.itemId):\(updatedMs)"
}

// Spec: spec/api.md#processReceivedMsg
func processReceivedMsg(_ res: ChatEvent) async {
    let m = ChatModel.shared
    logger.debug("processReceivedMsg: \(res.responseType, privacy: .public)")
    switch res {
    case let .contactDeletedByContact(user, contact):
        if active(user) && contact.directOrUsed {
            await MainActor.run {
                m.updateContact(contact)
            }
        }
    case let .contactConnected(user, contact, _):
        // A blind-relay temporary route or a minted one-time return connection: the core still
        // creates the contact, but everything that would surface it, bind it to discovery or start
        // background traffic for it stays off; the chat row is hidden by `PopopxSystemChatFilter`.
        let hidden = contact.directOrUsed && PopopxBlindRelaySilentHostDriver.claimsHidden(contact)
        if active(user) && contact.directOrUsed {
            if !hidden {
                await PopopxMeshInviteFingerprintBinder.shared.bindPending(
                    contactId: contact.contactId,
                    connId: contact.activeConn?.connId,
                    links: [contact.contactLink].compactMap { $0 },
                    nickname: contact.profile.displayName
                )
                await PopopxMeshIdentityBeaconHost.announce(
                    contactId: contact.contactId,
                    nickname: contact.profile.displayName,
                    reason: "contact_connected"
                )
                let smpIdentityContactId = contact.contactId
                Task {
                    await PopopxMeshIdentityBeaconHost.announceOverSMP(
                        contactId: smpIdentityContactId,
                        reason: "contact_connected"
                    )
                }
            }
            await MainActor.run {
                // A redemption's one-time connection: register the temporary contact BEFORE `updateContact`
                // inserts its chat row, so the row is hidden from birth (`PopopxSystemChatFilter` consults the
                // registry). The pending REQ is what marks the connection as ephemeral; once consumed here it
                // no longer does, hence the same guard also reads true during `.contactConnecting` below.
                if !hidden,
                   let connId = contact.activeConn?.connId,
                   PopopxSilentSignalingRouter.shared.claimsEphemeralConnection(connId) {
                    PopopxEphemeralChatRegistry.register(contactId: contact.contactId)
                }
                m.updateContact(contact)
                if let conn = contact.activeConn {
                    m.replaceConnReqView(conn.id, contact.id)
                    m.removeChat(conn.id)
                }
                if !hidden, contact.id == m.chatId, let conn = contact.activeConn {
                    m.chatAgentConnId = conn.agentConnId
                    m.chatSubStatus = .active
                }
                NotificationCenter.default.post(name: .popopxContactConnected, object: nil)
            }
            if !hidden {
                // The read-only bypass of module 6: it changes nothing, delays nothing, reorders nothing, swallows none of the lines above it -- while the fuse is off it does not even produce a single
                // `Task` (`PopopxMeshRuntime.feedSessionEvent`).
                PopopxMeshRuntime.feedSessionEvent(kind: .contactConnected, user: user, contact: contact)
                // Trigger source A of the encrypted personal profile (the automatic push after a QR scan builds the connection). Also a bypass: the hop to the main thread is handed to a Task,
                // and the message loop does not wait for it. Only `contactId` is carried across, not the whole `contact` (`Contact` is not Sendable,
                // and capturing it in a closure would run into the strict concurrency warning). When unarmed it returns on its first line, reading no disk and sending nothing,
                // so an ordinary add-friend flow cannot pick up a profile page as a side effect of this business card's QR code.
                let autoProfileContactId = contact.contactId
                Task { await ProfileAutoSender.shared.handleContactConnected(contactId: autoProfileContactId) }
                // Mount point 1 of the badge redemption signaling: only once that one-time link has built a connection is the accumulating `EXT_REDEEM_REQ` sent out.
                // Likewise a bypass, carrying only two scalars. The identity of the key is proven by the live code itself: the line above, `replaceConnReqView(conn.id, ...)`,
                // takes `Connection.id` (`":\(connId)"`) to compare against `pcc.id` (`":\(pccConnId)"`), and only when the two are equal is there any question of "replacing that screen"
                // (ChatModel.swift:1303-1310), so the `connId` passed here is exactly the one `startExternalRedeem` stored.
                // When there is no queued REQ it looks the table up on its first line and returns, reading no disk and sending nothing.
                if let connectionId = contact.activeConn?.connId {
                    Task { @MainActor in
                        PopopxSilentSignalingRouter.shared.contactConnected(connectionId: connectionId,
                                                                            contactId: autoProfileContactId)
                    }
                }
            }
        }
        if contact.directOrUsed && !hidden {
            NtfManager.shared.notifyContactConnected(user, contact)
        }
    case let .contactConnecting(user, contact):
        let hidden = contact.directOrUsed && PopopxBlindRelaySilentHostDriver.claimsHidden(contact)
        if active(user) && contact.directOrUsed {
            await MainActor.run {
                // The same birth-time registration as `.contactConnected`: a redemption connection usually
                // announces itself while still connecting, and whichever branch inserts the row first must
                // find the id already in the registry (consumption happens only in the router's Task).
                if !hidden,
                   let connId = contact.activeConn?.connId,
                   PopopxSilentSignalingRouter.shared.claimsEphemeralConnection(connId) {
                    PopopxEphemeralChatRegistry.register(contactId: contact.contactId)
                }
                m.updateContact(contact)
                if let conn = contact.activeConn {
                    m.replaceConnReqView(conn.id, contact.id)
                    m.removeChat(conn.id)
                }
            }
        }
    case let .contactSndReady(user, contact):
        let hidden = contact.directOrUsed && PopopxBlindRelaySilentHostDriver.claimsHidden(contact)
        if active(user) && contact.directOrUsed {
            if !hidden {
                await PopopxMeshInviteFingerprintBinder.shared.bindPending(
                    contactId: contact.contactId,
                    connId: contact.activeConn?.connId,
                    links: [contact.contactLink].compactMap { $0 },
                    nickname: contact.profile.displayName
                )
                await PopopxMeshIdentityBeaconHost.announce(
                    contactId: contact.contactId,
                    nickname: contact.profile.displayName,
                    reason: "contact_snd_ready"
                )
                let smpIdentityContactId = contact.contactId
                Task {
                    await PopopxMeshIdentityBeaconHost.announceOverSMP(
                        contactId: smpIdentityContactId,
                        reason: "contact_snd_ready"
                    )
                }
            }
            await MainActor.run {
                m.updateContact(contact)
                if let conn = contact.activeConn {
                    m.replaceConnReqView(conn.id, contact.id)
                    m.removeChat(conn.id)
                }
            }
            if !hidden {
                // The bond just became able to carry a message: node-directed lines queued while it
                // could not leave now (the QA D3 fix — nothing used to flush them, on either side).
                let readyContactId = contact.contactId
                Task { @MainActor in
                    PopopxSilentSignalingRouter.shared.flushQueuedNodeWires(contactId: readyContactId)
                }
                // The second edge of module 6: the first message landing on the public network = this offline pairing is already a real contact.
                PopopxMeshRuntime.feedSessionEvent(kind: .contactSndReady, user: user, contact: contact)
            }
        }
    case let .receivedContactRequest(user, contactRequest, chat_):
        if active(user) {
            await MainActor.run {
                if let chat = chat_ { // means contact request was created with contact, so we need to add/update contact chat
                    if !m.hasChat(chat.id) {
                        m.addChat(Chat(chat))
                    } else if m.chatId == chat.id {
                        m.updateChatInfo(chat.chatInfo)
                    } else {
                        m.replaceChat(chat.id, Chat(chat))
                    }
                } else {
                    let cInfo = ChatInfo.contactRequest(contactRequest: contactRequest)
                    if m.hasChat(contactRequest.id) {
                        m.updateChatInfo(cInfo)
                    } else {
                        m.addChat(Chat(
                            chatInfo: cInfo,
                            chatItems: []
                        ))
                    }
                }
            }
        }
        NtfManager.shared.notifyContactRequest(user, contactRequest)
    case let .contactUpdated(user, toContact):
        if active(user) && m.hasChat(toContact.id) {
            await MainActor.run {
                let cInfo = ChatInfo.direct(contact: toContact)
                m.updateChatInfo(cInfo)
            }
        }
    case let .groupMemberUpdated(user, groupInfo, _, toMember):
        if active(user) {
            await MainActor.run {
                _ = m.upsertGroupMember(groupInfo, toMember)
            }
        }
    case let .subscriptionStatus(status, connections):
        if let chatAgentConnId = m.chatAgentConnId, connections.contains(chatAgentConnId) {
            await MainActor.run {
                m.chatSubStatus = status
            }
        }
    case let .chatInfoUpdated(user, chatInfo):
        if active(user) {
            await MainActor.run {
                m.updateChatInfo(chatInfo)
            }
        }
    case let .newChatItems(user, chatItems):
        for chatItem in chatItems {
            let cInfo = chatItem.chatInfo
            var cItem = chatItem.chatItem
            // Set when the main copy supersedes a synthetic bubble the user had already read: the
            // row keeps the read state and its status is synced to the core below.
            var popopxSyntheticRead = false
            if cInfo.chatType == .direct, cItem.chatDir.sent,
               PopopxBlindRelayHiddenRoutes.shared.hides(contactId: cInfo.apiId) {
                // The echo of our own carrier send on a hidden temporary route: it is the only
                // event that names the sent item id, so the silent-delivery watch takes it before
                // the row is dropped from the model (the route's contact is deleted on settle).
                PopopxBlindRelaySilentHostDriver.shared.noteHiddenSentItem(
                    contactId: cInfo.apiId,
                    itemId: cItem.id
                )
                // The sent echo may already carry the server's `sndSent` (the core skips the separate
                // status event when the stored row reaches that status atomically), so settle here.
                PopopxBlindRelaySilentHostDriver.shared.noteStatus(
                    contactId: cInfo.apiId,
                    itemId: cItem.id,
                    status: cItem.meta.itemStatus
                )
                continue
            }
            if cInfo.chatType == .direct,
               let rawText = cItem.content.msgContent?.text,
               rawText.hasPrefix(PopopxMeshControlFrame.meshIdentityPrefix) {
                // Cross-OS PPXID1: Android sends and adopts the mesh identity as ordinary SMP text
                // (`PopopxMeshIdentityExchange.adoptFromSmp`). The row is control traffic in both
                // directions, so it never renders, never counts as unread and never claims a dedup
                // slot: inbound is adopted for the SMP contact that carried it, our own sent echo
                // is deleted right away.
                if cItem.chatDir.sent {
                    let cleaned = await PopopxMeshBridgeProductionDelivery.deleteInternalItem(
                        contactId: cInfo.apiId,
                        itemId: cItem.id
                    )
                    PopopxMeshLog.pairing.notice(
                        "PPXID1: smp sent echo dropped contact=\(cInfo.apiId, privacy: .public) item=\(cItem.id, privacy: .public) cleaned=\(cleaned ? 1 : 0, privacy: .public)"
                    )
                } else {
                    let contactId = cInfo.apiId
                    let outcome = await PopopxMeshIdentityExchange.adoptFromSMP(
                        contactId: contactId,
                        rawText: rawText,
                        store: IdentityMappingStore.shared,
                        isRelayContact: { PopopxMeshRelayContactsStore().isRelayContact($0) }
                    )
                    switch outcome {
                    case let .adopted(_, keyHex, newlyBound):
                        PopopxMeshLog.pairing.notice(
                            "PPXID1: identity beacon adopted channel=smp contact=\(contactId, privacy: .public) key=\(keyHex.prefix(8), privacy: .public) newly_bound=\(newlyBound ? 1 : 0, privacy: .public) item=\(cItem.id, privacy: .public)"
                        )
                    case .invalidPayload:
                        PopopxMeshLog.pairing.notice(
                            "PPXID1: smp inbound rejected contact=\(contactId, privacy: .public) reason=invalid_payload item=\(cItem.id, privacy: .public)"
                        )
                    case .rejectedRelayContact:
                        PopopxMeshLog.pairing.notice(
                            "PPXID1: smp inbound rejected contact=\(contactId, privacy: .public) reason=relay_contact item=\(cItem.id, privacy: .public)"
                        )
                    case .rejectedContactMismatch:
                        PopopxMeshLog.pairing.notice(
                            "PPXID1: smp inbound rejected contact=\(contactId, privacy: .public) reason=contact_mismatch item=\(cItem.id, privacy: .public)"
                        )
                    case let .mappingStoreFailed(reason):
                        PopopxMeshLog.pairing.notice(
                            "PPXID1: smp inbound rejected contact=\(contactId, privacy: .public) reason=mapping_store_failed detail=\(reason, privacy: .public) item=\(cItem.id, privacy: .public)"
                        )
                    }
                    let cleaned = await PopopxMeshBridgeProductionDelivery.deleteInternalItem(
                        contactId: contactId,
                        itemId: cItem.id
                    )
                    PopopxMeshLog.pairing.notice(
                        "PPXID1: smp inbound dropped contact=\(contactId, privacy: .public) item=\(cItem.id, privacy: .public) cleaned=\(cleaned ? 1 : 0, privacy: .public)"
                    )
                    if case .adopted = outcome {
                        Task {
                            await PopopxMeshIdentityBeaconHost.announceOverSMP(
                                contactId: contactId,
                                reason: "mesh_identity_adopted"
                            )
                        }
                    }
                }
                continue
            }
            if cInfo.chatType == .direct,
               let rawText = cItem.content.msgContent?.text,
               rawText.hasPrefix(PopopxMeshReverseBeaconRegistration.wirePrefix) {
                // Beacon registration is BLE control traffic between an island and its trusted bridge.
                // Reaching an SMP queue makes it neither a message nor a dedup candidate, so the row
                // goes away before the timeline or the shared ledger can see it.
                let cleaned = await PopopxMeshBridgeProductionDelivery.deleteInternalItem(
                    contactId: cInfo.apiId,
                    itemId: cItem.id
                )
                PopopxMeshLog.bridge.notice(
                    "PPXREV1_REG: registration frame over SMP dropped item=\(cItem.id, privacy: .public) cleaned=\(cleaned ? 1 : 0, privacy: .public)"
                )
                continue
            }
            if cInfo.chatType == .direct,
               let rawText = cItem.content.msgContent?.text,
               rawText.hasPrefix(PopopxMeshReverseCarrier.wirePrefix) {
                let outcome = await PopopxMeshReverseHost.shared.handleBridgeNodeCarrier(
                    text: rawText,
                    contactId: cInfo.apiId,
                    itemId: cItem.id
                )
                switch outcome {
                case let .success(plan):
                    PopopxMeshLog.bridge.notice(
                        "PPXREV1: bridge node accepted msg_uuid=\(plan.messageId.prefix(8), privacy: .public) beacon=\(plan.beaconId.prefix(8), privacy: .public) item=\(cItem.id, privacy: .public)"
                    )
                case let .failure(error):
                    PopopxMeshLog.bridge.warning(
                        "PPXREV1: bridge node rejected item=\(cItem.id, privacy: .public) reason=\(error.code, privacy: .public)"
                    )
                }
                continue
            }
            if cInfo.chatType == .direct,
               let rawText = cItem.content.msgContent?.text,
               rawText.hasPrefix(PopopxMeshReverseAck.wirePrefix) {
                var acked = false
                if let ack = PopopxMeshReverseAck.decode(rawText) {
                    acked = await PopopxMeshReverseHost.shared.handleRemoteAck(ack)
                }
                let cleaned = await PopopxMeshBridgeProductionDelivery.deleteInternalItem(
                    contactId: cInfo.apiId,
                    itemId: cItem.id
                )
                PopopxMeshLog.bridge.notice(
                    "PPXREV1_ACK: remote ack item=\(cItem.id, privacy: .public) matched=\(acked ? 1 : 0, privacy: .public) cleaned=\(cleaned ? 1 : 0, privacy: .public)"
                )
                continue
            }
            if cInfo.chatType == .direct,
               let rawText = cItem.content.msgContent?.text,
               rawText.hasPrefix(PopopxMeshBridgeDeliveryAck.wirePrefix) {
                // The far end's end-to-end receipt for a bridge-uplifted send. A relay that holds the
                // sender island's reverse beacon registration internalizes this row and hands the
                // receipt back over Bluetooth; when this device was the original sender the same row
                // lands here and the bubble moves from single to double tick. Either way it is internal.
                let relayed = await PopopxMeshReverseHost.shared.handleBridgeDeliveryAck(
                    text: rawText,
                    contactId: cInfo.apiId,
                    itemId: cItem.id
                )
                var ackedId = ""
                var advanced = false
                var bridged = false
                if let ack = PopopxMeshBridgeDeliveryAck.decode(rawText) {
                    ackedId = ack.ackedMessageId
                    let router = await MainActor.run { PopopxMeshRuntime.shared.router }
                    advanced = await router.recordRemoteDeliveryReceipt(messageId: ack.ackedMessageId)
                    bridged = await MainActor.run {
                        PopopxBridgeIncomingChatStore.shared.markDelivered(messageId: ack.ackedMessageId)
                    }
                }
                PopopxMeshLog.bridge.notice(
                    "PPXBRG1_ACK: remote receipt item=\(cItem.id, privacy: .public) acked_msg_uuid=\(ackedId.prefix(8), privacy: .public) advanced=\(advanced ? 1 : 0, privacy: .public) bridge_incoming_advanced=\(bridged ? 1 : 0, privacy: .public) cleaned=\(relayed.cleaned ? 1 : 0, privacy: .public)"
                )
                // A receipt that arrives on a minted one-time return link settles that hidden route:
                // the anonymous connection has delivered everything it was opened for.
                await PopopxBlindRelaySilentHostDriver.shared.retireHiddenRoute(
                    contactId: cInfo.apiId,
                    connectionId: cInfo.contact?.activeConn?.connId
                )
                continue
            }
            if cInfo.chatType == .direct,
               let rawText = cItem.content.msgContent?.text,
               rawText.hasPrefix(PopopxMeshWireBinding.wirePrefix) {
                // The sender's wire id for a bridge-uplifted message, sent as a separate control row
                // once the local SMP copy is accepted. Stamping it onto the synthetic ledger entry
                // lets the main SMP copy of the same message match by either key and drop itself.
                var stamped = false
                var dropped = false
                if let binding = PopopxMeshWireBinding.decode(rawText) {
                    let syntheticStore = PopopxMeshSyntheticInboxStore()
                    let reverseStore = PopopxMeshReverseInboxStore()
                    let s1 = (try? syntheticStore.setSharedMsgId(
                        messageId: binding.messageId,
                        sharedMsgId: binding.sharedMsgId
                    )) ?? false
                    let s2 = (try? reverseStore.setSharedMsgId(
                        messageId: binding.messageId,
                        sharedMsgId: binding.sharedMsgId
                    )) ?? false
                    stamped = s1 || s2
                    let entry = syntheticStore.message(matchingId: binding.messageId)
                        ?? reverseStore.message(matchingId: binding.messageId)
                            .map(PopopxMeshSyntheticInboxMessage.init)
                    if let entry {
                        await MainActor.run {
                            PopopxDuplicateInboundFilter.shared.note(
                                owner: entry.targetContactId ?? cInfo.apiId,
                                messageId: binding.sharedMsgId,
                                also: binding.messageId
                            )
                        }
                    }
                    let mainSeen = await PopopxSharedMessageDeduplicator.shared.contains(id: binding.sharedMsgId)
                    if mainSeen, let entry {
                        // The main copy already landed and rendered; the synthetic copy is the stale
                        // one. Retire it so the chat shows exactly one bubble for the message.
                        _ = try? syntheticStore.remove(messageId: entry.messageId)
                        _ = try? reverseStore.remove(messageId: entry.messageId)
                        await MainActor.run {
                            m.removeSyntheticChatItems(sharedMessageId: binding.sharedMsgId)
                            m.removeSyntheticChatItems(sharedMessageId: entry.messageId)
                        }
                        dropped = true
                    }
                }
                let cleaned = await PopopxMeshBridgeProductionDelivery.deleteInternalItem(
                    contactId: cInfo.apiId,
                    itemId: cItem.id
                )
                PopopxMeshLog.bridge.notice(
                    "PPXBRG1_BIND: wire binding item=\(cItem.id, privacy: .public) stamped=\(stamped ? 1 : 0, privacy: .public) dropped=\(dropped ? 1 : 0, privacy: .public) cleaned=\(cleaned ? 1 : 0, privacy: .public)"
                )
                continue
            }
            if cInfo.chatType == .direct,
               let rawText = cItem.content.msgContent?.text,
               rawText.hasPrefix(PopopxMeshBridgeCarrier.wirePrefix) {
                guard let carrier = PopopxMeshBridgeCarrier.decode(rawText),
                      let opened = await PopopxMeshBridgeProductionDelivery.openCarrierPayload(carrier)
                else {
                    PopopxMeshLog.bridge.error(
                        "PPXBRG1: mesh bridge carrier rejected item=\(cItem.id, privacy: .public)"
                    )
                    PopopxMeshBridgeProductionDelivery.discardInboundCarrier(cInfo, itemId: cItem.id)
                    continue
                }
                // A later identity-beacon takeover can leave this sender's key mapped to a
                // random-name duplicate row; re-point it at the real friend chat before routing,
                // so the carrier merges into the main conversation instead of a new split chat.
                if let senderHex = opened.senderMeshPublicKeyHex {
                    await popopxRebindStaleBridgeSender(senderMeshPublicKeyHex: senderHex)
                }
                let relayContactId = cInfo.apiId
                let target = await PopopxMeshBridgeInboundRouting.target(
                    opened: opened,
                    relayContactId: relayContactId,
                    resolveSenderContactId: { hex in
                        await IdentityMappingStore.shared.resolveContactId(forMeshPublicKeyHex: hex)
                    }
                )
                let attributedContactId = target.contactId
                if relayContactId != attributedContactId {
                    let establishedFriend = cInfo.contact.map {
                        PopopxMeshBridgeProductionDelivery.skipRelayMarkForEstablishedFriend(
                            contact: $0,
                            trigger: "bridge_attribution"
                        )
                    } ?? false
                    if establishedFriend {
                        // F5: a friend chat that merely relayed a carrier for someone else is not a
                        // relay leg; marking it here is what hid real conversations.
                        PopopxMeshLog.bridge.notice(
                            "PPXBRG1: relay contact not marked contact=\(relayContactId, privacy: .public) attributed=\(attributedContactId, privacy: .public) reason=established_friend"
                        )
                    } else {
                        let marked = PopopxMeshRelayContactsStore().mark(contactId: relayContactId)
                        await PopopxMeshAwaitingIdentityStore.shared.cancel(contactId: relayContactId)
                        PopopxMeshLog.bridge.notice(
                            "PPXBRG1: relay contact marked contact=\(relayContactId, privacy: .public) attributed=\(attributedContactId, privacy: .public) new=\(marked ? 1 : 0, privacy: .public)"
                        )
                        await MainActor.run {
                            PopopxMeshBridgeProductionDelivery.hideCoBornRelaySiblings(of: relayContactId)
                        }
                    }
                }
                if let replyBeacon = opened.replyBeacon {
                    let cached = await PopopxMeshReverseHost.shared.cacheReplyBeacon(
                        replyBeacon,
                        contactId: attributedContactId,
                        senderMeshPublicKeyHex: opened.senderMeshPublicKeyHex
                    )
                    PopopxMeshLog.bridge.notice(
                        "PPXBRG1: reply_beacon beacon=\(replyBeacon.beaconId.prefix(8), privacy: .public) contact=\(attributedContactId, privacy: .public) relay_contact=\(relayContactId, privacy: .public) sender=\(opened.senderMeshPublicKeyHex?.prefix(8) ?? "-", privacy: .public) cached=\(cached ? 1 : 0, privacy: .public)"
                    )
                }
                guard await PopopxSharedMessageDeduplicator.shared.claim(id: carrier.messageId) else {
                    PopopxMeshLog.bridge.notice(
                        "PPXBRG1: duplicate dropped msg_uuid=\(carrier.messageId, privacy: .public) by PopopxSharedMessageDeduplicator"
                    )
                    PopopxMeshBridgeProductionDelivery.discardInboundCarrier(cInfo, itemId: cItem.id)
                    continue
                }
                if target.isBridgeIncoming {
                    // The sealed sender key has no bound friend here (not added, or the pairing never
                    // carried a mesh_fp): the carrier gets its own standalone chat so the relay contact's
                    // window keeps only traffic that is actually theirs. The relay contact that carried
                    // it is remembered for replies and for the PPXBRG1_ACK: fallback.
                    let senderHex = opened.senderMeshPublicKeyHex ?? ""
                    if let replyBeacon = opened.replyBeacon {
                        PopopxMeshBridgeIncomingChats.shared.recordReplyBeacon(
                            contactId: attributedContactId,
                            expiresAtMs: replyBeacon.expiresAt
                        )
                    }
                    PopopxMeshBridgeIncomingChats.shared.recordRelayContact(
                        contactId: attributedContactId,
                        relayContactId: relayContactId,
                        beaconId: opened.replyBeacon?.beaconId
                    )
                    let targetChatInfo = await MainActor.run {
                        PopopxBridgeIncomingChatStore.shared.ensureChat(senderMeshPublicKeyHex: senderHex)
                    }
                    guard let senderPublicKey = opened.senderPublicKey, let targetChatInfo else {
                        PopopxMeshLog.bridge.warning(
                            "PPXBRG1: bridge-incoming chat unavailable msg_uuid=\(carrier.messageId.prefix(8), privacy: .public) sender=\(senderHex.prefix(8), privacy: .public) relay_contact=\(relayContactId, privacy: .public)"
                        )
                        PopopxMeshBridgeProductionDelivery.discardInboundCarrier(cInfo, itemId: cItem.id)
                        continue
                    }
                    let receivedAtMs = Int64(Date().timeIntervalSince1970 * 1_000)
                    let localItemId = receivedAtMs * -1_000 - Int64.random(in: 0..<1_000)
                    let entry = PopopxMeshSyntheticInboxMessage(
                        localItemId: localItemId,
                        messageId: carrier.messageId,
                        text: opened.text,
                        senderPublicKey: senderPublicKey,
                        receivedAtMs: receivedAtMs,
                        targetContactId: attributedContactId,
                        sharedMsgId: carrier.sharedMsgId
                    )
                    // Ledger before row: an entry-less bubble would vanish on reload while the relay
                    // chat's carrier is already gone. Without the entry the carrier is discarded whole,
                    // never shown as plaintext in the relay chat.
                    guard PopopxMeshSyntheticInboxJournal.journalled(entry, in: PopopxMeshSyntheticInboxStore()) else {
                        PopopxMeshLog.bridge.warning(
                            "PPXBRG1: bridge-incoming ledger write failed msg_uuid=\(carrier.messageId.prefix(8), privacy: .public) — carrier discarded from relay chat contact=\(relayContactId, privacy: .public)"
                        )
                        PopopxMeshBridgeProductionDelivery.discardInboundCarrier(cInfo, itemId: cItem.id)
                        continue
                    }
                    await MainActor.run {
                        PopopxDuplicateInboundFilter.shared.note(
                            owner: attributedContactId,
                            messageId: carrier.messageId,
                            also: carrier.sharedMsgId
                        )
                    }
                    // The arriving event already carries the relay chat's `ChatInfo`: the core's new
                    // chats may not have reached `ChatModel` yet, so the contact-id lookup would
                    // skip the cleanup and leave the carrier row in the database.
                    let cleaned = await PopopxMeshBridgeProductionDelivery.deleteInternalItems(
                        cInfo,
                        itemIds: [cItem.id]
                    )
                    let routed = await MainActor.run { () -> ChatItem in
                        let createdAt = Date(timeIntervalSince1970: Double(receivedAtMs) / 1_000)
                        var meta = CIMeta.getSample(
                            localItemId,
                            createdAt,
                            opened.text,
                            .rcvNew,
                            deletable: false,
                            editable: false
                        )
                        meta.itemSharedMsgId = carrier.messageId
                        let item = ChatItem(
                            chatDir: .directRcv,
                            meta: meta,
                            content: .rcvMsgContent(msgContent: .text(opened.text))
                        )
                        PopopxBridgeRelaySource.shared.mark(messageId: carrier.messageId)
                        if active(user) {
                            ChatModel.shared.addChatItem(targetChatInfo, item)
                        }
                        return item
                    }
                    if routed.showNotification {
                        await NtfManager.shared.notifyMessageReceived(user, targetChatInfo, routed)
                    }
                    PopopxMeshLog.bridge.notice(
                        "PPXBRG1: routed msg_uuid=\(carrier.messageId.prefix(8), privacy: .public) sender_contact=\(attributedContactId, privacy: .public) relay_contact=\(relayContactId, privacy: .public) item=\(cItem.id, privacy: .public) cleaned=\(cleaned ? 1 : 0, privacy: .public) standalone=1 plaintext_bytes=\(opened.text.utf8.count, privacy: .public)"
                    )
                    if let replyBeacon = opened.replyBeacon {
                        await PopopxMeshReverseHost.shared.sendBridgeDeliveryReceipt(
                            carrier: carrier,
                            replyBeacon: replyBeacon,
                            fallbackRelayContactId: relayContactId
                        )
                    }
                    continue
                }
                if target.isOriginalSender,
                   let senderPublicKey = opened.senderPublicKey,
                   let targetChat = await MainActor.run(body: {
                       ChatModel.shared.getContactChat(attributedContactId)
                   }) {
                    let targetChatInfo = targetChat.chatInfo
                    let receivedAtMs = Int64(Date().timeIntervalSince1970 * 1_000)
                    let localItemId = receivedAtMs * -1_000 - Int64.random(in: 0..<1_000)
                    let entry = PopopxMeshSyntheticInboxMessage(
                        localItemId: localItemId,
                        messageId: carrier.messageId,
                        text: opened.text,
                        senderPublicKey: senderPublicKey,
                        receivedAtMs: receivedAtMs,
                        targetContactId: attributedContactId,
                        sharedMsgId: carrier.sharedMsgId
                    )
                    // The ledger is drawn before the row: an entry-less bubble is the one state that
                    // loses twice, because the reload has nothing left to rebuild it from and the main
                    // copy of the same message, arriving later in the duplicate contact, no longer
                    // recognises it as a copy. Without the entry the carrier stays where it landed —
                    // the wrong chat is a worse conversation, a vanished reply is a worse app.
                    if PopopxMeshSyntheticInboxJournal.journalled(entry, in: PopopxMeshSyntheticInboxStore()) {
                        await MainActor.run {
                            PopopxDuplicateInboundFilter.shared.note(
                                owner: attributedContactId,
                                messageId: carrier.messageId,
                                also: carrier.sharedMsgId
                            )
                        }
                        PopopxMeshBridgeIncomingChats.shared.recordRelayContact(
                            contactId: attributedContactId,
                            relayContactId: relayContactId,
                            beaconId: opened.replyBeacon?.beaconId
                        )
                        // Same reason as the standalone branch: clean up through the event's own
                        // `ChatInfo`, which does not depend on the chat list having caught up.
                        let cleaned = await PopopxMeshBridgeProductionDelivery.deleteInternalItems(
                            cInfo,
                            itemIds: [cItem.id]
                        )
                        let routed = await MainActor.run { () -> ChatItem in
                            let createdAt = Date(timeIntervalSince1970: Double(receivedAtMs) / 1_000)
                            var meta = CIMeta.getSample(
                                localItemId,
                                createdAt,
                                opened.text,
                                .rcvNew,
                                deletable: false,
                                editable: false
                            )
                            meta.itemSharedMsgId = carrier.messageId
                            let item = ChatItem(
                                chatDir: .directRcv,
                                meta: meta,
                                content: .rcvMsgContent(msgContent: .text(opened.text))
                            )
                            if active(user) {
                                ChatModel.shared.addChatItem(targetChatInfo, item)
                            }
                            return item
                        }
                        if routed.showNotification {
                            await NtfManager.shared.notifyMessageReceived(user, targetChatInfo, routed)
                        }
                        PopopxMeshLog.bridge.notice(
                            "PPXBRG1: routed msg_uuid=\(carrier.messageId.prefix(8), privacy: .public) sender_contact=\(attributedContactId, privacy: .public) relay_contact=\(relayContactId, privacy: .public) item=\(cItem.id, privacy: .public) cleaned=\(cleaned ? 1 : 0, privacy: .public) plaintext_bytes=\(opened.text.utf8.count, privacy: .public)"
                        )
                        if let replyBeacon = opened.replyBeacon {
                            await PopopxMeshReverseHost.shared.sendBridgeDeliveryReceipt(
                                carrier: carrier,
                                replyBeacon: replyBeacon,
                                fallbackRelayContactId: relayContactId
                            )
                        }
                        continue
                    }
                    PopopxMeshLog.bridge.warning(
                        "PPXBRG1: synthetic inbox write failed msg_uuid=\(carrier.messageId.prefix(8), privacy: .public) — carrier kept in relay chat contact=\(relayContactId, privacy: .public)"
                    )
                }
                // The carrier stays visible in the relay chat as plaintext from here on: that chat is
                // the conversation now, so it must not remain marked as an anonymous transport leg.
                if relayContactId != attributedContactId {
                    let unmarked = PopopxMeshRelayContactsStore().remove(contactId: relayContactId)
                    if unmarked {
                        PopopxMeshLog.bridge.notice(
                            "PPXBRG1: relay contact unmarked contact=\(relayContactId, privacy: .public) attributed=\(attributedContactId, privacy: .public) reason=carrier_visible"
                        )
                    }
                }
                let openedText = opened.text
                PopopxMeshLog.bridge.notice(
                    "PPXBRG1: opened msg_uuid=\(carrier.messageId.prefix(8), privacy: .public) item=\(cItem.id, privacy: .public) plaintext_bytes=\(openedText.utf8.count, privacy: .public)"
                )
                if case .rcvMsgContent = cItem.content {
                    cItem.content = .rcvMsgContent(msgContent: .text(openedText))
                } else if case .sndMsgContent = cItem.content {
                    cItem.content = .sndMsgContent(msgContent: .text(openedText))
                }
                if let replyBeacon = opened.replyBeacon {
                    await PopopxMeshReverseHost.shared.sendBridgeDeliveryReceipt(
                        carrier: carrier,
                        replyBeacon: replyBeacon,
                        fallbackRelayContactId: relayContactId
                    )
                }
            }
            if cInfo.chatType == .direct,
               PopopxBlindRelayHiddenRoutes.shared.hides(contactId: cInfo.apiId) {
                // A blind-relay temporary route (outbound) or a minted one-time return connection
                // (inbound) never renders: the protocol branches above already consumed the carriers
                // they know, and anything left is dropped from the timeline and the database.
                let cleaned = await PopopxMeshBridgeProductionDelivery.deleteInternalItems(cInfo, itemIds: [cItem.id])
                PopopxMeshLog.bridge.notice(
                    "PopopxBlindRelay: hidden row dropped contact=\(cInfo.apiId, privacy: .public) item=\(cItem.id, privacy: .public) cleaned=\(cleaned ? 1 : 0, privacy: .public)"
                )
                continue
            }
            if !cItem.chatDir.sent {
                let rawSharedMsgId = cItem.meta.itemSharedMsgId?
                    .trimmingCharacters(in: .whitespacesAndNewlines)
                if let sharedMsgId = rawSharedMsgId, !sharedMsgId.isEmpty {
                    let claimed = await PopopxSharedMessageDeduplicator.shared.claim(id: sharedMsgId)
                    let syntheticStore = PopopxMeshSyntheticInboxStore()
                    let reverseStore = PopopxMeshReverseInboxStore()
                    let merge = PopopxMeshSyntheticInboxReconciler.mergeMainCopy(
                        messageId: sharedMsgId,
                        inboundContactId: cInfo.apiId,
                        syntheticStore: syntheticStore,
                        reverseStore: reverseStore,
                        resolveOwner: await popopxLedgerOwnerResolver(
                            messageId: sharedMsgId,
                            syntheticStore: syntheticStore,
                            reverseStore: reverseStore
                        )
                    )
                    let synthetic = merge.matched
                    if merge.shouldRemoveSyntheticRows {
                        await MainActor.run {
                            m.removeSyntheticChatItems(sharedMessageId: sharedMsgId)
                            if let matched = merge.matchedMessageId, matched != sharedMsgId {
                                m.removeSyntheticChatItems(sharedMessageId: matched)
                            }
                        }
                    }
                    PopopxMeshLog.route.notice(
                        "PopopxMessageRouter 🔗 SMP inbound shared_msg_id=\(sharedMsgId.prefix(8), privacy: .public) matched_id=\(merge.matchedMessageId?.prefix(8) ?? "-", privacy: .public) item=\(cItem.id, privacy: .public) duplicate=\(claimed ? 0 : 1, privacy: .public) synthetic=\(synthetic ? 1 : 0, privacy: .public) synthetic_cross_contact_retained=\(merge.crossContactRetained ? 1 : 0, privacy: .public) synthetic_duplicate_suppressed=\(merge.suppressDuplicateInbound ? 1 : 0, privacy: .public) target_contact=\(merge.targetContactId ?? 0, privacy: .public) inbound_contact=\(cInfo.apiId, privacy: .public) by PopopxSharedMessageDeduplicator"
                    )
                    guard claimed || synthetic else { continue }
                    if merge.suppressDuplicateInbound {
                        // The reply already renders in the chat the bridge routed it to, and its
                        // ledger entries stay. This copy is the same person under a duplicate
                        // contact: deleting it locally (the sender is not notified) is what keeps it
                        // out of the timeline, the list preview, the unread badge and the
                        // notification — `continue` skips all four, the delete skips the reload.
                        await PopopxMeshBridgeProductionDelivery.deleteInternalItems(
                            cInfo, itemIds: [cItem.id]
                        )
                        continue
                    }
                    if merge.shouldRemoveSyntheticRows && merge.matchedRead {
                        // The synthetic bubble was already read before the main copy landed (the
                        // user opened the chat while the island reply was on screen). Carry the read
                        // state over: the row replaces an already-read row, so it must not add an
                        // unread count; the core is told right after the row is added.
                        popopxSyntheticRead = true
                        cItem.meta.itemStatus = .rcvRead
                        PopopxMeshLog.route.notice(
                            "PopopxMessageRouter 🔗 SMP inbound synthetic read carried over shared_msg_id=\(sharedMsgId.prefix(8), privacy: .public) item=\(cItem.id, privacy: .public) contact=\(cInfo.apiId, privacy: .public)"
                        )
                    }
                }
            }
            let dedupID = appChatItemDedupID(user: user, chatInfo: cInfo, item: cItem)
            guard await PopopxSharedMessageDeduplicator.shared.claim(id: dedupID) else {
                PopopxMeshLog.bridge.debug(
                    "newChatItems duplicate dropped id=\(dedupID, privacy: .public) by PopopxSharedMessageDeduplicator"
                )
                continue
            }
            if cInfo.chatType == .direct, !cItem.chatDir.sent,
               let text = cItem.content.msgContent?.text,
               !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
               !PopopxMeshWireText.isCarrierText(text) {
                // An ordinary inbound text from a direct contact is Android's cue to resend its
                // PPXID1 over SMP (`requestAnnounce` on inbound_message); mirror it with our own so
                // a contact bound before the SMP exchange existed learns our mesh key too.
                let identityContactId = cInfo.apiId
                Task {
                    await PopopxMeshIdentityBeaconHost.announceOverSMP(
                        contactId: identityContactId,
                        reason: "inbound_message"
                    )
                }
            }
            await MainActor.run {
                if active(user) {
                    m.addChatItem(cInfo, cItem)
                    if cItem.isActiveReport {
                        m.increaseGroupReportsCounter(cInfo.id)
                    }
                } else if cItem.isRcvNew && cInfo.ntfsEnabled(chatItem: cItem)
                            && !PopopxSystemChatFilter.hides(cInfo, refs: m.systemConfigChatRefs()) {
                    m.increaseUnreadCounter(user: user)
                }
            }
            if popopxSyntheticRead {
                // Sync the carried-over read state to the core so a later reload does not bring the
                // unread badge back for the row that replaced the already-read synthetic bubble.
                do {
                    let updatedChatInfo = try await apiChatItemsRead(
                        type: cInfo.chatType,
                        id: cInfo.apiId,
                        scope: cInfo.groupChatScope(),
                        itemIds: [cItem.id]
                    )
                    await MainActor.run {
                        m.updateChatInfo(updatedChatInfo)
                    }
                } catch {
                    logger.error("apiChatItemsRead error: \(responseError(error))")
                }
            }
            if let file = cItem.autoReceiveFile() {
                Task {
                    await receiveFile(user: user, fileId: file.fileId, auto: true)
                }
            }
            // The signed content the bonded Mac publishes (`popopx.discover.feed.v1`, delivered as a
            // `feed.json` file beside its readable card). Nothing else in this app downloads a file
            // the user did not ask for, and this stays inside that exception only because the sender
            // is one conversation this device deliberately attached and the payload is signed:
            // `popopxNodeFeedArtifact` is the whole predicate, and it is deliberately not merged into
            // `autoReceiveFile()` above, which is the *media* privacy switch
            // (`privacyAcceptImagesGroupDefault`) and must keep answering to that switch alone.
            if let artifact = popopxNodeFeedArtifact(cInfo, cItem) {
                let fileId = artifact.fileId
                let chatId = cInfo.apiId
                Task { @MainActor in
                    // The second half of the predicate, on the actor that owns the binding. Checking
                    // it here rather than trusting the value test means an unattached or unpaired
                    // contact costs this Task and nothing else — the file stays an ordinary attachment
                    // the user can still tap.
                    guard DiscoverSubscriptionManager.shared.nodeFeedSenderBound(contactId: chatId) else { return }
                    await receiveFile(user: user, fileId: fileId, auto: true)
                }
            }
            // `channels.json` / `manifest.json` ride the same lane as `feed.json`, under the same
            // bond gate: each snapshot verifies against the creator's Ed25519 key before it is
            // stored, so the download exception is the sender, exactly as above.
            if let artifact = popopxChannelsArtifact(cInfo, cItem) {
                let fileId = artifact.fileId
                let chatId = cInfo.apiId
                Task { @MainActor in
                    guard DiscoverSubscriptionManager.shared.nodeFeedSenderBound(contactId: chatId) else { return }
                    await receiveFile(user: user, fileId: fileId, auto: true)
                }
            }
            // Mount point 2 of the badge redemption signaling: whether this line is a `::popopx_sys::` payload.
            // The bypass is the same as the previous one, and there is only one test (`PopopxSysMarker.parse` requires whole-string equality, see
            // the section at `Shared/Features/BadgeCredits/PopopxBadgeCreditsModels.swift:830`),
            // so an ordinary message only costs one extra prefix comparison here before returning. `apiId` is the same number used on the side that sends the signaling
            // (`getContactChat`/`getGroupChat` locate the session by it), and `chatDir.groupMemberId`
            // is non-empty only for group messages, used to attribute "who claimed this red packet" to a person (ChatTypes.swift:4440).
            if active(user), let text = cItem.content.msgContent?.text, !text.isEmpty {
                let signalChatType = cInfo.chatType
                let signalChatId = cInfo.apiId
                let signalItemId = cItem.id
                let signalMemberId = cItem.chatDir.groupMemberId
                let signalIncoming = !cItem.chatDir.sent
                Task { @MainActor in
                    PopopxSilentSignalingRouter.shared.observeIncoming(
                        chatType: signalChatType, chatId: signalChatId, itemId: signalItemId,
                        memberId: signalMemberId, text: text
                    )
                    // Mount point of the service-account ecosystem (`::POPOPX_ECO::`), hung **beside** the call above rather than as a
                    // second subscription anywhere: one site still owns the `msgContent?.text` read and the hop onto the main actor, so
                    // the two routers cannot disagree about the order they saw the same message in. They answer different markers, so a
                    // given line is handled by at most one of them.
                    PopopxEcoRouter.shared.observeIncoming(
                        chatType: signalChatType, chatId: signalChatId, itemId: signalItemId, text: text
                    )
                    PopopxBusinessRouter.shared.observeIncoming(
                        chatType: signalChatType, chatId: signalChatId, itemId: signalItemId, text: text
                    )
                    // Mount point of the signed server-cluster update (`::popopx_sys::SERVER_CFG_V1`). Third in the same block, for the
                    // same reason as the one above: one site owns the text read and the hop onto the main actor, so the three handlers
                    // cannot disagree about the order they saw the same line in. It answers a kind the commerce router does not register,
                    // because that router refuses any payload longer than 1 024 characters and a cluster frame is bigger than that.
                    await PopopxServerConfigSignalHandler.shared.observeIncoming(
                        chatType: signalChatType, chatId: signalChatId, itemId: signalItemId, text: text
                    )
                    // Mount point of broadcast channels (`PPXBC1|…`). Fourth in the same block, for the
                    // same reason as the three above: one site owns the text read and the hop onto the
                    // main actor. `sent` goes along because the sender's own copy was appended at send
                    // time — the echo still has to be opened and its carrier row deleted, or the sender
                    // would keep a bubble of their own ciphertext in the group timeline.
                    await PopopxBroadcastStore.shared.observeIncoming(
                        chatType: signalChatType, chatId: signalChatId, itemId: signalItemId, text: text,
                        sent: !signalIncoming
                    )
                    // The Mac node's result receipts (unmarked `✅ <engine> · <headline> · <ms>` lines)
                    // land in the room's result list exactly once, here at arrival — the bubble tier
                    // only ever *detects* the shape, so a re-render can never duplicate a row. The bond
                    // gate lives inside the manager: a stranger sending the same shape is refused there.
                    if signalIncoming && signalChatType == .direct {
                        DiscoverSubscriptionManager.shared.observeIncomingReceipt(contactId: signalChatId, text: text)
                    }
                    // Mount point of the on-device auto-reply (drafts, and whitelisted direct sends).
                    // Fifth in the same block, same reason as the four above: one site owns the text
                    // read and the main-actor hop. Only an incoming direct line can be answered — sent
                    // echoes and group traffic never reach the coordinator; it re-checks the gates.
                    if signalIncoming && signalChatType == .direct {
                        PopopxAutoReplyCoordinator.shared.observeIncoming(contactId: signalChatId, text: text)
                    }
                    // Mount point of Channels (v2 channel receipts `popopx://btcpay?kind=receipt&v=2`
                    // from the payment bot, bridged to the Mac Node). Sixth in the same block,
                    // same reason as the five above: one site owns the text read and the main-actor
                    // hop. `sent` rides along so the sender's own echo can be suppressed without
                    // deleting the bubble it just appended.
                    PopopxChannelsInbox.shared.observeIncoming(
                        chatType: signalChatType, chatId: signalChatId, itemId: signalItemId,
                        text: text, sent: !signalIncoming
                    )
                }
            }
            if cItem.showNotification {
                await NtfManager.shared.notifyMessageReceived(user, cInfo, cItem)
            }
        }
    case let .chatItemsStatusesUpdated(user, chatItems):
        for chatItem in chatItems {
            let cInfo = chatItem.chatInfo
            let cItem = chatItem.chatItem
            if cInfo.chatType == .direct {
                PopopxBlindRelaySilentHostDriver.shared.noteStatus(
                    contactId: cInfo.apiId,
                    itemId: cItem.id,
                    status: cItem.meta.itemStatus
                )
                if PopopxBlindRelayHiddenRoutes.shared.hides(contactId: cInfo.apiId) { continue }
            }
            if !cItem.isDeletedContent && active(user) {
                _ = await MainActor.run { m.upsertChatItem(cInfo, cItem) }
            }
            if let endTask = m.messageDelivery[cItem.id] {
                switch cItem.meta.itemStatus {
                case .sndNew: ()
                case .sndQueued: ()
                case .sndSent: endTask()
                case .sndRcvd: endTask()
                case .sndErrorAuth: endTask()
                case .sndError: endTask()
                case .sndWarning: endTask()
                case .rcvNew: ()
                case .rcvRead: ()
                case .invalid: ()
                }
            }
            if cItem.chatDir == .directSnd {
                switch cItem.meta.itemStatus {
                case .sndSent, .sndRcvd:
                    let sharedMessageId = cItem.meta.itemSharedMsgId
                    let statusItemId = cItem.id
                    let observedAt = Date()
                    Task { @MainActor in
                        await PopopxMeshRuntime.shared.router.recordRemoteServerAck(
                            wireId: sharedMessageId,
                            appChatItemId: statusItemId,
                            at: observedAt
                        )
                    }
                default:
                    break
                }
            }
            // The node-delivery lane (`sendTrackedNodeWire`) watches its own rows through this
            // event: `sndSent`/`sndRcvd` resolves the attempt as delivered, a transport error
            // resolves it as failed (which the lane retries exactly once), and everything else
            // leaves it to the 8 s deadline. `CIStatus` is not Sendable, so only the Sendable
            // phase crosses the hop.
            let nodePhase: PopopxNodeWirePhase?
            switch cItem.meta.itemStatus {
            case .sndSent, .sndRcvd, .sndWarning: nodePhase = .delivered
            case .sndError, .sndErrorAuth, .invalid: nodePhase = .failed
            default: nodePhase = nil
            }
            if let nodePhase {
                let statusItemId = cItem.id
                Task { @MainActor in
                    PopopxSilentSignalingRouter.shared.noteNodeDelivery(itemId: statusItemId, phase: nodePhase)
                }
            }
        }
    case let .chatItemUpdated(user, aChatItem):
        await chatItemSimpleUpdate(user, aChatItem)
    case let .chatItemReaction(user, _, r):
        if active(user) {
            await MainActor.run {
                m.updateChatItem(r.chatInfo, r.chatReaction.chatItem)
            }
        }
    case let .chatItemsDeleted(user, items, byUser):
        if !active(user) {
            for item in items {
                let d = item.deletedChatItem
                if item.toChatItem == nil && d.chatItem.isRcvNew && d.chatInfo.ntfsEnabled(chatItem: d.chatItem) {
                    await MainActor.run {
                        m.decreaseUnreadCounter(user: user)
                    }
                }
            }
            return
        }

        await MainActor.run {
            var timedDestroyed = false
            for item in items {
                let deleted = item.deletedChatItem
                if item.toChatItem == nil, !byUser, deleted.chatItem.meta.itemTimed != nil,
                   ChatModel.shared.chatId == deleted.chatInfo.id {
                    // The timer ran out while this chat is open - say so, otherwise the message
                    // vanishing on its own looks like a glitch.
                    timedDestroyed = true
                }
                if let toChatItem = item.toChatItem {
                    _ = m.upsertChatItem(toChatItem.chatInfo, toChatItem.chatItem)
                } else {
                    m.removeChatItem(item.deletedChatItem.chatInfo, item.deletedChatItem.chatItem)
                }
                if item.deletedChatItem.chatItem.isActiveReport {
                    m.decreaseGroupReportsCounter(item.deletedChatItem.chatInfo.id)
                }
            }
            if let updatedChatInfo = items.last?.deletedChatItem.chatInfo {
                m.updateChatInfo(updatedChatInfo)
            }
            if timedDestroyed {
                NotificationCenter.default.post(name: .popopxTimedMessageDestroyed, object: nil)
            }
        }
    case let .groupChatItemsDeleted(user, groupInfo, chatItemIDs, _, member_):
        await groupChatItemsDeleted(user, groupInfo, chatItemIDs, member_)
    case let .receivedGroupInvitation(user, groupInfo, _, _),
         let .receivedGroupInvitationViaGroup(user, groupInfo, _, _, _):
        if active(user) {
            await MainActor.run {
                m.updateGroup(groupInfo) // update so that repeat group invitations are not duplicated
                // NtfManager.shared.notifyContactRequest(contactRequest) // TODO notifyGroupInvitation?
            }
        }
    case let .userAcceptedGroupSent(user, groupInfo, hostContact):
        if !active(user) { return }

        await MainActor.run {
            m.updateGroup(groupInfo)
            if let conn = hostContact?.activeConn {
                m.replaceConnReqView(conn.id, groupInfo.id)
                m.removeChat(conn.id)
            }
        }
    case let .groupLinkConnecting(user, groupInfo, hostMember):
        if !active(user) { return }
        await MainActor.run {
            m.updateGroup(groupInfo)
            _ = m.upsertGroupMember(groupInfo, hostMember)
            if let hostConn = hostMember.activeConn {
                m.replaceConnReqView(hostConn.id, groupInfo.id)
                m.removeChat(hostConn.id)
            }
        }
    case let .businessLinkConnecting(user, groupInfo, _, fromContact):
        if !active(user) { return }

        await MainActor.run {
            m.updateGroup(groupInfo)
        }
        if m.chatId == fromContact.id {
            ItemsModel.shared.loadOpenChat(groupInfo.id)
        }
        await MainActor.run {
            m.removeChat(fromContact.id)
        }
    case let .joinedGroupMemberConnecting(user, groupInfo, _, member):
        if active(user) {
            await MainActor.run {
                _ = m.upsertGroupMember(groupInfo, member)
            }
        }
    case let .memberAcceptedByOther(user, groupInfo, _, member):
        if active(user) {
            await MainActor.run {
                _ = m.upsertGroupMember(groupInfo, member)
                m.updateGroup(groupInfo)
            }
        }
    case let .deletedMemberUser(user, groupInfo, member, withMessages): // TODO update user member
        if active(user) {
            await MainActor.run {
                m.updateGroup(groupInfo)
                if withMessages {
                    m.removeMemberItems(groupInfo.membership, byMember: member, groupInfo)
                }
            }
        }
    case let .deletedMember(user, groupInfo, byMember, deletedMember, withMessages):
        if active(user) {
            await MainActor.run {
                m.updateGroup(groupInfo)
                _ = m.upsertGroupMember(groupInfo, deletedMember)
                if withMessages {
                    m.removeMemberItems(deletedMember, byMember: byMember, groupInfo)
                }
            }
        }
    case let .leftMember(user, groupInfo, member):
        if active(user) {
            await MainActor.run {
                m.updateGroup(groupInfo)
                _ = m.upsertGroupMember(groupInfo, member)
            }
        }
    case let .groupDeleted(user, groupInfo, _): // TODO update user member
        if active(user) {
            await MainActor.run {
                m.updateGroup(groupInfo)
            }
        }
    case let .userJoinedGroup(user, groupInfo, hostMember):
        if active(user) {
            await MainActor.run {
                m.updateGroup(groupInfo)
                _ = m.upsertGroupMember(groupInfo, hostMember)
            }
            if m.chatId == groupInfo.id {
                if groupInfo.membership.memberPending {
                    await MainActor.run {
                        m.secondaryPendingInviteeChatOpened = true
                    }
                } else if case .memberSupport(nil) = m.secondaryIM?.groupScopeInfo {
                    await MainActor.run {
                        m.secondaryPendingInviteeChatOpened = false
                    }
                }
            }
        }
    case let .joinedGroupMember(user, groupInfo, member):
        if active(user) {
            await MainActor.run {
                _ = m.upsertGroupMember(groupInfo, member)
            }
        }
    case let .connectedToGroupMember(user, groupInfo, member, _):
        if active(user) {
            await MainActor.run {
                _ = m.upsertGroupMember(groupInfo, member)
            }
        }
    case let .groupUpdated(user, toGroup):
        if active(user) {
            await MainActor.run {
                m.updateGroup(toGroup)
            }
        }
    case let .groupLinkDataUpdated(user, groupInfo, _, groupRelays, _):
        if active(user) {
            await MainActor.run {
                m.updateGroup(groupInfo)
                let relaysModel = ChannelRelaysModel.shared
                if relaysModel.groupId == groupInfo.groupId {
                    relaysModel.set(groupId: groupInfo.groupId, groupRelays: groupRelays)
                }
            }
        }
    case let .groupRelayUpdated(user, groupInfo, member, groupRelay):
        if active(user) {
            await MainActor.run {
                _ = m.upsertGroupMember(groupInfo, member)
                ChannelRelaysModel.shared.updateRelay(groupInfo, groupRelay)
            }
        }
    case let .memberRole(user, groupInfo, byMember: _, member: member, fromRole: _, toRole: _):
        if active(user) {
            await MainActor.run {
                m.updateGroup(groupInfo)
                _ = m.upsertGroupMember(groupInfo, member)
            }
        }
    case let .memberBlockedForAll(user, groupInfo, byMember: _, member: member, blocked: _):
        if active(user) {
            await MainActor.run {
                m.updateGroup(groupInfo)
                _ = m.upsertGroupMember(groupInfo, member)
            }
        }
    case let .newMemberContactReceivedInv(user, contact, _, _):
        if active(user) {
            await MainActor.run {
                m.updateContact(contact)
            }
        }
    case let .rcvFileAccepted(user, aChatItem): // usually rcvFileAccepted is a response, but it's also an event for XFTP files auto-accepted from NSE
        await chatItemSimpleUpdate(user, aChatItem)
// TODO when aChatItem added
//    case let .rcvFileAcceptedSndCancelled(user, aChatItem, _): // usually rcvFileAcceptedSndCancelled is a response, but it's also an event for legacy files auto-accepted from NSE.
//        await chatItemSimpleUpdate(user, aChatItem)
//        Task { cleanupFile(aChatItem) }
    case let .rcvFileStart(user, aChatItem):
        await chatItemSimpleUpdate(user, aChatItem)
    case let .rcvFileComplete(user, aChatItem):
        await chatItemSimpleUpdate(user, aChatItem)
        if active(user), let file = aChatItem.chatItem.file, m.receivedFileToOpen(file) {
            await MainActor.run { m.openReceivedFile(file) }
        }
        // The feed the auto-receive above asked for. `receivedFileToOpen` cannot fire here anyway —
        // that switch is media-only — but the predicate is written apart on purpose: nothing may
        // present a node artifact in a share sheet, and this call is the only thing that reads it.
        if active(user), popopxNodeFeedArtifact(aChatItem) != nil {
            await MainActor.run { ingestPopopxNodeFeed(aChatItem) }
        }
        // The channel manifests the same Mac pushes beside the feed. Separate predicate, separate
        // ingest: a `feed.json` never becomes a channel update, and vice versa.
        if active(user), popopxChannelsArtifact(aChatItem) != nil {
            await MainActor.run { ingestPopopxChannels(aChatItem) }
        }
    case let .rcvFileSndCancelled(user, aChatItem, _):
        await chatItemSimpleUpdate(user, aChatItem)
        Task { cleanupFile(aChatItem) }
    case let .rcvFileProgressXFTP(user, aChatItem, _, _, _):
        if let aChatItem = aChatItem {
            await chatItemSimpleUpdate(user, aChatItem)
        }
    case let .rcvFileError(user, aChatItem, _, _):
        if let aChatItem = aChatItem {
            await chatItemSimpleUpdate(user, aChatItem)
            Task { cleanupFile(aChatItem) }
        }
    case let .rcvFileWarning(user, aChatItem, _, _):
        if let aChatItem = aChatItem {
            await chatItemSimpleUpdate(user, aChatItem)
        }
    case let .sndFileStart(user, aChatItem, _):
        await chatItemSimpleUpdate(user, aChatItem)
    case let .sndFileComplete(user, aChatItem, _):
        await chatItemSimpleUpdate(user, aChatItem)
        Task { cleanupDirectFile(aChatItem) }
    case let .sndFileRcvCancelled(user, aChatItem, _):
        if let aChatItem = aChatItem {
            await chatItemSimpleUpdate(user, aChatItem)
            Task { cleanupDirectFile(aChatItem) }
        }
    case let .sndFileProgressXFTP(user, aChatItem, _, _, _):
        if let aChatItem = aChatItem {
            await chatItemSimpleUpdate(user, aChatItem)
        }
    case let .sndFileCompleteXFTP(user, aChatItem, _):
        await chatItemSimpleUpdate(user, aChatItem)
    case let .sndFileError(user, aChatItem, _, _):
        if let aChatItem = aChatItem {
            await chatItemSimpleUpdate(user, aChatItem)
            Task { cleanupFile(aChatItem) }
        }
    case let .sndFileWarning(user, aChatItem, _, _):
        if let aChatItem = aChatItem {
            await chatItemSimpleUpdate(user, aChatItem)
        }
    case let .callInvitation(invitation):
        await MainActor.run {
            m.callInvitations[invitation.contact.id] = invitation
        }
        activateCall(invitation)
    case let .callOffer(_, contact, callType, offer, sharedKey, askConfirmation):
        await withCall(contact) { call in
            await MainActor.run {
                call.callState = .offerReceived
                call.sharedKey = sharedKey
            }
            if askConfirmation {
                showUnencryptedCallAlert(call) {
                    Task { await processCallOffer(callType, offer, sharedKey) }
                }
            } else {
                await processCallOffer(callType, offer, sharedKey)
            }
        }
    case let .callAnswer(_, contact, answer):
        await withCall(contact) { call in
            await MainActor.run {
                call.callState = .answerReceived
            }
            await m.callCommand.processCommand(.answer(answer: answer.rtcSession, iceCandidates: answer.rtcIceCandidates))
        }
    case let .callExtraInfo(_, contact, extraInfo):
        await withCall(contact) { _ in
            await m.callCommand.processCommand(.ice(iceCandidates: extraInfo.rtcIceCandidates, session: extraInfo.rtcSession))
        }
    case let .callEnded(_, contact):
        if let invitation = await MainActor.run(body: { m.callInvitations.removeValue(forKey: contact.id) }) {
            CallController.shared.reportCallRemoteEnded(invitation: invitation)
        }
        await withCall(contact) { call in
            await m.callCommand.processCommand(.end)
            CallController.shared.reportCallRemoteEnded(call: call)
        }
    case .chatSuspended:
        chatSuspended()
    case let .contactSwitch(user, contact, switchProgress):
        if active(user) {
            await MainActor.run {
                m.updateContactConnectionStats(contact, switchProgress.connectionStats)
            }
        }
    case let .groupMemberSwitch(user, groupInfo, member, switchProgress):
        if active(user) {
            await MainActor.run {
                m.updateGroupMemberConnectionStats(groupInfo, member, switchProgress.connectionStats)
            }
        }
    case let .contactRatchetSync(user, contact, ratchetSyncProgress):
        if active(user) {
            await MainActor.run {
                m.updateContactConnectionStats(contact, ratchetSyncProgress.connectionStats)
            }
        }
    case let .groupMemberRatchetSync(user, groupInfo, member, ratchetSyncProgress):
        if active(user) {
            await MainActor.run {
                m.updateGroupMemberConnectionStats(groupInfo, member, ratchetSyncProgress.connectionStats)
            }
        }
    case let .contactDisabled(user, contact):
        if active(user) {
            await MainActor.run {
                m.updateContact(contact)
            }
        }
    case let .remoteCtrlFound(remoteCtrl, ctrlAppInfo_, appVersion, compatible):
        await MainActor.run {
            if let sess = m.remoteCtrlSession, case .searching = sess.sessionState {
                let state = UIRemoteCtrlSessionState.found(remoteCtrl: remoteCtrl, compatible: compatible)
                m.remoteCtrlSession = RemoteCtrlSession(
                    ctrlAppInfo: ctrlAppInfo_,
                    appVersion: appVersion,
                    sessionState: state
                )
            }
        }
    case let .remoteCtrlSessionCode(remoteCtrl_, sessionCode):
        await MainActor.run {
            let state = UIRemoteCtrlSessionState.pendingConfirmation(remoteCtrl_: remoteCtrl_, sessionCode: sessionCode)
            m.remoteCtrlSession = m.remoteCtrlSession?.updateState(state)
        }
    case let .remoteCtrlConnected(remoteCtrl):
        // TODO currently it is returned in response to command, so it is redundant
        await MainActor.run {
            let state = UIRemoteCtrlSessionState.connected(remoteCtrl: remoteCtrl, sessionCode: m.remoteCtrlSession?.sessionCode ?? "")
            m.remoteCtrlSession = m.remoteCtrlSession?.updateState(state)
        }
    case let .remoteCtrlStopped(_, rcStopReason):
        // This delay is needed to cancel the session that fails on network failure,
        // e.g. when user did not grant permission to access local network yet.
        if let sess = m.remoteCtrlSession {
            await MainActor.run {
                m.remoteCtrlSession = nil
                dismissAllSheets() {
                    switch rcStopReason {
                    case .disconnected:
                        // A connected session the user did not stop ended by itself: the Mac
                        // went away. Say so — the takeover lock disappearing must be explained.
                        if PopopxDesktopStoppedNotice.isDesktopHangup(sess) {
                            AlertManager.shared.showAlertMsg(
                                title: "Desktop disconnected",
                                message: "The Mac ended the remote session. POPOPX on this iPhone is unlocked again."
                            )
                        }
                    case .connectionFailed(.errorAgent(.RCP(.identity))):
                        AlertManager.shared.showAlertMsg(
                            title: "Connection with desktop stopped",
                            message: "This link was used with another mobile device, please create a new link on the desktop."
                        )
                    default:
                        AlertManager.shared.showAlert(Alert(
                            title: Text("Connection with desktop stopped"),
                            message: Text("Please check that mobile and desktop are connected to the same local network, and that desktop firewall allows the connection.\nPlease share any other issues with the developers."),
                            primaryButton: .default(Text("Ok")),
                            secondaryButton: .default(Text("Copy error")) { UIPasteboard.general.string = String(describing: rcStopReason) }
                        ))
                    }
                }
            }
            if case .connected = sess.sessionState {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) {
                    switchToLocalSession()
                }
            }
        }
    case let .contactPQEnabled(user, contact, _):
        if active(user) {
            await MainActor.run {
                m.updateContact(contact)
            }
        }
    case let .badgeChanged(user, badgeState):
        await MainActor.run {
            // read by core after retiring or presenting, so it carries the profile badge as changed
            m.updateUser(user)
            if active(user) {
                BadgeModel.shared.set(userId: user.userId, badgeState: badgeState)
            }
        }
    case let .badgeAlert(user, badgeAlert):
        if active(user) {
            await MainActor.run {
                BadgeModel.shared.setAlert(userId: user.userId, alert: badgeAlert)
            }
        }
    case let .storePurchaseCredited(user, invoiceId):
        Task { await BadgeStore.shared.storePurchaseCredited(user, invoiceId) }
    case let .storePurchaseRefused(user, invoiceId, refusal):
        Task { await BadgeStore.shared.storePurchaseRefused(user, invoiceId, refusal) }
    default:
        logger.debug("unsupported event: \(res.responseType)")
    }

    func withCall(_ contact: Contact, _ perform: (Call) async -> Void) async {
        if let call = m.activeCall, call.contact.apiId == contact.apiId {
            await perform(call)
        } else {
            logger.debug("processReceivedMsg: ignoring \(res.responseType, privacy: .public), not in call with the contact \(contact.id)")
        }
    }

    func processCallOffer(_ callType: CallType, _ offer: WebRTCSession, _ sharedKey: String?) async {
        let useRelay = UserDefaults.standard.bool(forKey: DEFAULT_WEBRTC_POLICY_RELAY)
        let iceServers = getIceServers()
        logger.debug(".callOffer useRelay \(useRelay)")
        logger.debug(".callOffer iceServers \(String(describing: iceServers))")
        await m.callCommand.processCommand(.offer(
            offer: offer.rtcSession,
            iceCandidates: offer.rtcIceCandidates,
            media: callType.media, aesKey: sharedKey,
            iceServers: iceServers,
            relay: useRelay
        ))
    }

    func showUnencryptedCallAlert(_ call: Call, onContinue: @escaping () -> Void) {
        // only values cross the @Sendable hop: the call is matched by object identity, the model is re-read on the main queue
        let contactName = call.contact.displayName
        let callIdentity = ObjectIdentifier(call)
        DispatchQueue.main.async {
            showAlert(
                NSLocalizedString("Call is not encrypted", comment: "alert title"),
                message: String.localizedStringWithFormat(NSLocalizedString("%@ accepted the call without end-to-end encryption.", comment: "alert message"), contactName),
                actions: {[
                    UIAlertAction(title: NSLocalizedString("End call", comment: "alert action"), style: .destructive) { _ in
                        // the call may have ended, or a new one started with the same contact, while the alert was shown
                        guard let currentCall = ChatModel.shared.activeCall, ObjectIdentifier(currentCall) == callIdentity else { return }
                        if let uuid = currentCall.callUUID {
                            CallController.shared.endCall(callUUID: uuid)
                        } else {
                            CallController.shared.endCall(call: currentCall) {}
                        }
                    },
                    UIAlertAction(title: NSLocalizedString("Continue", comment: "alert action"), style: .default) { _ in
                        if let currentCall = ChatModel.shared.activeCall, ObjectIdentifier(currentCall) == callIdentity { onContinue() }
                    }
                ]}
            )
        }
    }
}

func switchToLocalSession() {
    let m = ChatModel.shared
    m.remoteCtrlSession = nil
    do {
        m.users = try listUsers()
        try getUserChatData()
    } catch let error {
        logger.debug("error updating chat data: \(responseError(error))")
    }
}

func active(_ user: any UserLike) -> Bool {
    user.userId == ChatModel.shared.currentUser?.id
}

func chatItemSimpleUpdate(_ user: any UserLike, _ aChatItem: AChatItem) async {
    let m = ChatModel.shared
    let cInfo = aChatItem.chatInfo
    let cItem = aChatItem.chatItem
    if cInfo.chatType == .direct {
        PopopxBlindRelaySilentHostDriver.shared.noteStatus(
            contactId: cInfo.apiId,
            itemId: cItem.id,
            status: cItem.meta.itemStatus
        )
        if PopopxBlindRelayHiddenRoutes.shared.hides(contactId: cInfo.apiId) { return }
    }
    if active(user) {
        if await MainActor.run(body: { m.upsertChatItem(cInfo, cItem) }) {
            if cItem.showNotification {
                await NtfManager.shared.notifyMessageReceived(user, cInfo, cItem)
            }
        }
    }
}

func groupChatItemsDeleted(_ user: UserRef, _ groupInfo: GroupInfo, _ chatItemIDs: Set<Int64>, _ member_: GroupMember?) async {
    let m = ChatModel.shared
    if !active(user) {
        do {
            let users = try listUsers()
            await MainActor.run {
                m.users = users
            }
        } catch {
            logger.error("Error loading users: \(error)")
        }
        return
    }
    let im = ItemsModel.shared
    let cInfo = ChatInfo.group(groupInfo: groupInfo, groupChatScope: nil)
    await MainActor.run {
        m.decreaseGroupReportsCounter(cInfo.id, by: chatItemIDs.count)
    }
    var notFound = chatItemIDs.count
    for ci in im.reversedChatItems {
        if chatItemIDs.contains(ci.id) {
            let deleted = if case let .groupRcv(groupMember) = ci.chatDir, let member_, groupMember.groupMemberId != member_.groupMemberId {
                CIDeleted.moderated(deletedTs: Date.now, byGroupMember: member_)
            } else {
                CIDeleted.deleted(deletedTs: Date.now)
            }
            await MainActor.run {
                var newItem = ci
                newItem.meta.itemDeleted = deleted
                _ = m.upsertChatItem(cInfo, newItem)
            }
            notFound -= 1
            if notFound == 0 { break }
        }
    }
}

func refreshCallInvitations() async throws {
    let m = ChatModel.shared
    let callInvitations = try await apiGetCallInvitations()
    await MainActor.run {
        m.callInvitations = callsByChat(callInvitations)
        if let (chatId, ntfAction) = m.ntfCallInvitationAction,
           let invitation = m.callInvitations.removeValue(forKey: chatId) {
            m.ntfCallInvitationAction = nil
            CallController.shared.callAction(invitation: invitation, action: ntfAction)
        } else if let invitation = callInvitations.last(where: { $0.user.showNotifications }) {
            activateCall(invitation)
        }
    }
}

func justRefreshCallInvitations() async throws {
    let callInvitations = try apiGetCallInvitationsSync()
    await MainActor.run {
        ChatModel.shared.callInvitations = callsByChat(callInvitations)
    }
}

private func callsByChat(_ callInvitations: [RcvCallInvitation]) -> [ChatId: RcvCallInvitation] {
    callInvitations.reduce(into: [ChatId: RcvCallInvitation]()) {
        result, inv in result[inv.contact.id] = inv
    }
}

func activateCall(_ callInvitation: RcvCallInvitation) {
    let m = ChatModel.shared
    logger.debug("reportNewIncomingCall activeCallUUID \(String(describing: m.activeCall?.callUUID)) invitationUUID \(String(describing: callInvitation.callUUID))")
    if !callInvitation.user.showNotifications || m.activeCall?.callUUID == callInvitation.callUUID { return }
    CallController.shared.reportNewIncomingCall(invitation: callInvitation) { error in
        if let error = error {
            DispatchQueue.main.async {
                m.callInvitations[callInvitation.contact.id]?.callUUID = nil
            }
            logger.error("reportNewIncomingCall error: \(error.localizedDescription)")
        } else {
            logger.debug("reportNewIncomingCall success")
        }
    }
}

private struct UserResponse: Decodable {
    var user: User?
    var error: String?
}

private func showClientNotice(_ server: String, _ preset: Bool, _ expiresAt: Date?) {
    DispatchQueue.main.async {
        var message = "Server: \(server).\nConditions of use violation notice received from \(preset ? "preset" : "this") server.\nNo IDs shared, see How it works."
        if let expiresAt {
            message += "\n\nNew addresses can be created after \(expiresAt.formatted(date: .abbreviated, time: .shortened))."
        }
        showAlert("Not allowed", message: message) {
            let howItWorks = UIAlertAction(title: NSLocalizedString("How it works", comment: "alert button"), style: .default, handler: { _ in
                UIApplication.shared.open(contentModerationPostLink)
            })
            return preset
                    ? [
                        okAlertAction,
                        UIAlertAction(title: NSLocalizedString("Conditions of use", comment: "alert button"), style: .default, handler: { _ in
                            UIApplication.shared.open(conditionsURL)
                        }),
                        howItWorks
                    ]
                    : [okAlertAction, howItWorks]
        }
    }
}

// MARK: - Phase two app-side integration layer: the app-target integration for the offline Bluetooth mesh

//  This is the glue between the finished `PopopxMeshKit` / `PopopxMeshUI` package and this target:
//  the coordinator that owns module 1-7's host-side objects, the chat-core adapters the package's seams
//  ask for, the backend that keeps `PopopxMeshEngine.shared` from ever existing while the fuse is off,
//  module 6's read-only bypass, and the three mount points the views call.
//
//  Why it is appended here instead of in a new file: this wave may not edit `POPOPX.xcodeproj`
//  (scripting the .pbxproj is strictly forbidden), and a file that is not in a PBXSourcesBuildPhase is never compiled -- a
//  brand-new file would simply not exist to the build. `POPOPXAPI.swift` is compiled by the
//  "POPOPX (iOS)" target (the only target that compiles it — the NSE, the SE, the framework and both
//  test targets have their own file lists), and it is the file that already owns the three chat-core
//  calls the adapters below forward to: `apiAddContact` (:1036), `apiConnect` (:1074) and
//  `apiSendMessages` (:574). That is the point of module 2's seam -- the package says "use the functions
//  that already exist", so no FFI call is added here and no C symbol is invented.

/// The global kill switch (the fuse) as the app sees it: the one persisted key of the whole feature.
enum PopopxMeshFuse {
    /// The key, written by `IdentityMappingStore.meshEnabled` and read by the package's
    /// `PopopxMeshKillSwitch.enabledDefaultsKey` — the same string, which is
    /// `chat.popopx.mesh.enabled`. Off by default, because `UserDefaults.bool` on an absent key is
    /// false and a fuse must not be on just because nobody decided yet.
    ///
    /// The literal is the app's own copy on purpose: the receive pump reads this switch
    /// *synchronously* on every `contactConnected` (see `PopopxMeshRuntime.feedSessionEvent`), and the
    /// package's constant lives behind a `@MainActor` type, so reaching for it there would be an
    /// actor hop in the middle of the chat core's event loop. `bootstrap()` compares the two at launch
    /// and logs loudly if the package ever renames it.
    static let defaultsKey = "chat.popopx.mesh.enabled"

    /// Thread-safe, non-isolated, and cheap: `UserDefaults` is documented for exactly this.
    static var isOn: Bool {
        UserDefaults.standard.bool(forKey: defaultsKey)
    }
}

// MARK: The chat core, seen from the mesh

/// Why the app-side chat core refused a mesh request. The package's own `throws(PopopxOfflineBridgeError)`
/// is produced by module 2; these are only the failures this layer can see, and they are wrapped by the
/// bridge as `.coreFailed`.
enum PopopxMeshChatCoreError: Error, Hashable, Sendable {
    /// `apiAddContact` returned nothing: no active user, or the core answered an error the app
    /// already alerted about.
    case inviteUnavailable(reason: String)
    /// `apiConnect` returned nothing for a link that passed module 2's prefix rules.
    case acceptanceUnavailable(reason: String)
    /// `apiSendMessages` came back empty — the SMP queue refused the item, or there is no contact.
    case smpSendFailed(messageId: String, contactId: Int64)
}

/// Module 2's `PopopxOfflineChatCore` and module 5's `PopopxSMPChatCore`, implemented on top of the chat
/// core functions this file already exports.
///
/// It is a struct with no stored properties, so `Sendable` is free and there is no state to leak
/// between the mesh's actors and the app's.
struct PopopxMeshChatCore: PopopxSMPChatCore {
    /// The first step of offline pairing: create the contact invitation. `apiAddContact(incognito:)` is the app's own path -- the
    /// same one "Add contact" uses -- so the link it returns carries the real `popopx:/` prefix module 2
    /// validates, the pending connection is a real `PendingContactConnection`, and the incognito flag
    /// means what it means everywhere else in the app.
    func createOfflineInvite(incognito: Bool) async throws -> PopopxOfflineInvite {
        // `/_connect` needs a live agent, so with the public path explicitly down it cannot mint a
        // real pending connection. The mesh pairing handshake still has to work in airplane mode:
        // mint a command-line-safe token that peers can accept over Bluetooth, and give it a
        // negative id so it can never collide with a core-issued pending connection.
        let path = await NetworkStateMonitor.shared.currentPath()
        let hasPublicPath = path?.isConnected == true && {
            switch path?.interface {
            case .wifi, .cellular, .wiredEthernet: return true
            default: return false
            }
        }()
        if !hasPublicPath {
            let token = "popopx:/contact#offline-" + UUID().uuidString.lowercased()
            let tempConnId = -Int64.random(in: 1...Int64.max)
            PopopxMeshLog.offline.notice(
                "📨 offline invite minted without network for pending :\(tempConnId, privacy: .public)"
            )
            return PopopxOfflineInvite(inviteLink: token, tempConnId: tempConnId)
        }
        guard let (link, connection) = await apiAddContact(incognito: incognito) else {
            throw PopopxMeshChatCoreError.inviteUnavailable(reason: "apiAddContact returned no invitation")
        }
        return PopopxOfflineInvite(inviteLink: link.connFullLink, tempConnId: connection.pccConnId)
    }

    /// The second step of offline pairing: consume the other side's link. `apiConnect(incognito:connLink:)` is the app's existing
    /// `/_connect` call, so consuming a mesh-carried invite does what consuming a pasted one does.
    ///
    /// The two enums name the same exchange from opposite ends, and the mapping is the package's, not
    /// a guess: the app's `ConnReqType` describes the *peer's* link (`sentConfirmation` ⇒ we answered
    /// an invitation ⇒ `.invitation`), while `PopopxOfflineAcceptance.Kind` describes *what we sent*
    /// (`sentConfirmation` ⇒ `.confirmation`).
    func acceptOfflineInvite(_ inviteLink: String, incognito: Bool) async throws -> PopopxOfflineAcceptance {
        let connLink = CreatedConnLink(connFullLink: inviteLink, connShortLink: nil)
        guard let (connReqType, connection) = await apiConnect(incognito: incognito, connLink: connLink) else {
            throw PopopxMeshChatCoreError.acceptanceUnavailable(reason: "apiConnect returned no pending connection")
        }
        // `apiConnect` only ever answers `.invitation` (we sent a confirmation) or `.contact` (we sent an
        // invitation) — `.groupLink` is what `apiJoinGroup` produces, not this call. Named anyway so a
        // future widening here fails loudly instead of silently calling a group link a contact invite.
        let kind: PopopxOfflineAcceptance.Kind
        switch connReqType {
        case .invitation: kind = .confirmation
        case .contact: kind = .invitation
        case .groupLink:
            throw PopopxMeshChatCoreError.acceptanceUnavailable(reason: "a group link is not an offline pairing")
        }
        return PopopxOfflineAcceptance(tempConnId: connection.pccConnId, kind: kind)
    }

    /// Deletes the pending connection `/_connect` opened for a pairing that never finished: the
    /// core's own delete removes the `contactConnection` row, so the chat list cannot keep an
    /// `invited to connect` entry nobody can resolve. A negative id is the synthetic offline token
    /// (no core row exists) and the package already filters those out.
    func discardPendingConnection(tempConnId: Int64) async {
        guard tempConnId > 0 else { return }
        do {
            try await apiDeleteChat(type: .contactConnection, id: tempConnId, chatDeleteMode: .full(notify: false))
        } catch {
            PopopxMeshLog.offline.error(
                "🧹 pending :\(tempConnId, privacy: .public) delete failed: \(String(describing: error), privacy: .public)"
            )
        }
    }

    /// The timestamp a flushed SMP row is shown with. The core row is created when the flush lands
    /// (`coreItemTs`), while the message was really sent at `requestSentAt` (the queue time). Keep
    /// the earlier clock so a replayed bubble stays at its original minute instead of joining the
    /// flush minute's group, where only the newest bubble gets a time label.
    func popopxPreservedFlushedTimestamp(requestSentAt: Date, coreItemTs: Date) -> Date {
        requestSentAt < coreItemTs ? requestSentAt : coreItemTs
    }

    /// Public-network fallback path: module 5 asks for a text send when the radio could not deliver. This is the app's
    /// normal direct-message send (`apiSendMessages`, which never throws and alerts on failure itself),
    /// and the row is inserted into the open conversation exactly the way `ComposeView` inserts it after
    /// a send of its own — a fallback that silently disappears from the timeline is worse than one that
    /// visibly failed.
    func sendTextOverSMP(
        _ request: PopopxSMPSendRequest,
        onSharedMessageId: @escaping @Sendable (String) -> Void
    ) async throws -> PopopxSMPAck {
        try await sendOverSMP(request, onSharedMessageId: onSharedMessageId, queueFlush: false)
    }

    /// The restore-flush door (`PopopxMessageRouter.flushBacklog`): the same send, but a failure the
    /// flush is expected to hit — the store closed under it, the chat is not started yet, or the
    /// transport failed transiently — stays silent. The router requeues the message and the next
    /// restore replays it; without this, turning Airplane Mode off in the background popped "Error
    /// sending message" for a queue the user never touched.
    func flushTextOverSMP(
        _ request: PopopxSMPSendRequest,
        onSharedMessageId: @escaping @Sendable (String) -> Void
    ) async throws -> PopopxSMPAck {
        try await sendOverSMP(request, onSharedMessageId: onSharedMessageId, queueFlush: true)
    }

    private func sendOverSMP(
        _ request: PopopxSMPSendRequest,
        onSharedMessageId: @escaping @Sendable (String) -> Void,
        queueFlush: Bool
    ) async throws -> PopopxSMPAck {
        let composed = ComposedMessage(msgContent: .text(request.text))
        guard let items = await apiSendMessages(
            type: .direct,
            id: request.contactId,
            scope: nil,
            composedMessages: [composed],
            silentRecoverableErrors: queueFlush
        ), !items.isEmpty else {
            throw PopopxMeshChatCoreError.smpSendFailed(messageId: request.messageId, contactId: request.contactId)
        }
        // The core-generated `itemSharedMsgId` is the one id the SMP wire actually carries. Hand it to
        // the router immediately, before UI insertion and before returning the ACK, so the near-field
        // BLE companion is dispatched in parallel with the still-open SMP send.
        let rawSharedMsgId = items.first?.meta.itemSharedMsgId?
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let sharedMsgId = (rawSharedMsgId?.isEmpty == false) ? rawSharedMsgId : nil
        if let sharedMsgId { onSharedMessageId(sharedMsgId) }
        await MainActor.run {
            let m = ChatModel.shared
            guard let chat = m.getContactChat(request.contactId) else { return }
            // The tap-time bubble is retired here rather than after this block, so the conversation
            // never holds the optimistic row and the database row for one message at the same time.
            m.removeSyntheticChatItems(sharedMessageId: request.messageId)
            for var item in items {
                item.meta.itemTs = popopxPreservedFlushedTimestamp(
                    requestSentAt: request.sentAt,
                    coreItemTs: item.meta.itemTs
                )
                m.addChatItem(chat.chatInfo, item)
            }
        }
        // The ack carries both names of the same message: module 5's `messageId`, which is what the mesh
        // knows (the id never travels in the SMP payload — `ComposedMessage` carries only the content),
        // and the local row this send just created, which is what the app's own list knows. module 5 keeps
        // the pair and module 7's merger collapses the offline copy against this row when the fallback
        // lands, so the recovered message is one bubble, not a bubble plus a strip row (ruling 1).
        // `acknowledgedAt` is the local send return (`smp_local_settle_at`) — explicitly not a remote
        // server acknowledgement. The core row's later `.sndSent` / `.sndRcvd` status is reported
        // through `.chatItemsStatusesUpdated` as `remote_server_ack_at`.
        PopopxMeshLog.route.notice(
            "PopopxMessageRouter 🔗 SMP send router_id=\(request.messageId.prefix(8), privacy: .public) app_item=\(items.first.map { String($0.id) } ?? "nil", privacy: .public) shared_msg_id=\(sharedMsgId.map { String($0.prefix(8)) } ?? "nil", privacy: .public)"
        )
        return PopopxSMPAck(
            messageId: request.messageId,
            contactId: request.contactId,
            acknowledgedAt: .now,
            appChatItemId: items.first?.id,
            sharedMsgId: sharedMsgId
        )
    }

    /// Tells the far end which SMP wire id the core minted for a message whose bridge carrier was
    /// sealed under `routerId` before that id existed. Sent on the same SMP chat as a small internal
    /// control row that the receiver consumes and deletes; it bypasses `processSendMessageCmd` so it
    /// can never be mistaken for a user message or reach the reverse-reply hook.
    func sendRouterWireBinding(routerId: String, wireId: String, contactId: Int64) async -> Bool {
        guard let binding = PopopxMeshWireBinding(messageId: routerId, sharedMsgId: wireId),
              let text = binding.encodedText()
        else { return false }
        guard let outcome = await PopopxRelayDirectSend.sendText(
            text,
            contactId: contactId,
            logPrefix: "PPXBRG1_BIND"
        ) else {
            PopopxMeshLog.bridge.warning(
                "PPXBRG1_BIND: send failed router_id=\(routerId.prefix(8), privacy: .public) contact=\(contactId, privacy: .public)"
            )
            return false
        }
        let itemIds = outcome.sentItemIds
        let cleaned = await PopopxMeshBridgeProductionDelivery.deleteInternalItems(
            contactId: contactId,
            itemIds: itemIds
        )
        PopopxMeshLog.bridge.notice(
            "PPXBRG1_BIND: sent router_id=\(routerId.prefix(8), privacy: .public) wire_id=\(wireId.prefix(8), privacy: .public) contact=\(contactId, privacy: .public) cleaned=\(cleaned ? 1 : 0, privacy: .public)"
        )
        return true
    }

    func bridgeDeliveryHeader(forContactId contactId: Int64) async -> PopopxMeshSMPDeliveryHeader? {
        await MainActor.run {
            guard let chat = ChatModel.shared.getContactChat(contactId),
                  case let .direct(contact) = chat.chatInfo,
                  let link = contact.contactLink
            else { return nil }
            return PopopxMeshBridgeHeaderBuilder.header(forContactLink: link)
        }
    }

    func isLocalMeshOnly(contactId: Int64) async -> Bool {
        PopopxMeshAdvancedSettings.localMeshOnly(contactId: contactId)
    }

    func isAnonymousBridgeAllowed() async -> Bool {
        PopopxMeshAdvancedSettings.allowAnonymousBridge()
    }
}

/// Module 6's event feed, app side. `PopopxEventObserver` takes a *fresh* subscription per
/// `startObserving()` and reads it on its own task, so mounting it can never take events away from the
/// app's pump — and it is the pump's own protection that this class only ever `yield`s into an
/// unbounded buffer, which cannot suspend the caller.
final class PopopxMeshChatEventFeed: PopopxChatEventFeeding, @unchecked Sendable {
    /// One mailbox, lock-confined: the same shape module 7 uses for its own fan-out, and `@unchecked
    /// Sendable` there means the same thing it means here — every mutation happens under the lock.
    private let lock = NSLock()
    private var subscriptions: [UUID: AsyncStream<PopopxChatSessionEvent>.Continuation] = [:]

    /// A fresh subscription. Called once per `startObserving()`, so the observer's own cancellation is
    /// what removes it, through `onTermination`.
    func sessionEvents() async -> AsyncStream<PopopxChatSessionEvent> {
        let id = UUID()
        let (stream, continuation) = AsyncStream<PopopxChatSessionEvent>.makeStream()
        continuation.onTermination = { [weak self] _ in self?.removeSubscription(id) }
        insert(continuation, id: id)
        return stream
    }

    /// Drops an event on the floor here, and only here, if nobody is listening: with the fuse off the
    /// observer never subscribed, and this returns without touching anything.
    func publish(_ event: PopopxChatSessionEvent) {
        lock.lock()
        let targets = Array(subscriptions.values)
        lock.unlock()
        for continuation in targets { continuation.yield(event) }
    }

    /// How many bypasses are mounted. Non-zero with the fuse off would be a leaked subscription.
    var subscriptionCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return subscriptions.count
    }

    private func insert(_ continuation: AsyncStream<PopopxChatSessionEvent>.Continuation, id: UUID) {
        lock.lock()
        defer { lock.unlock() }
        subscriptions[id] = continuation
    }

    private func removeSubscription(_ id: UUID) {
        lock.lock()
        defer { lock.unlock() }
        subscriptions[id] = nil
    }
}

/// The only object in the app that is allowed to make `PopopxMeshEngine.shared` exist.
///
/// The engine is a singleton whose `init` does two things the fuse's red line forbids in the off
/// state: it writes the mesh's static key to the Keychain (`loadOrMakeIdentity`), and its default
/// `transport:` argument builds a `CBCentralManager` and a `CBPeripheralManager`. So nothing here
/// references `.shared` directly -- the fuse's `engine:` component, module 3's `outbound:`, module 5's
/// `outbound:`, the plaza's `outbound:` and the panic wipe's `keys:` all get this instead, and the
/// singleton is only brought up on the path that the fuse has already switched on.
///
/// Once it exists, forwarding is unconditional: the engine's own `start`/`stop` are idempotent, and a
/// stopped-but-alive engine answers a send with its own `radioUnavailable`, which is the honest answer
/// rather than this class's opinion.
final class PopopxMeshEngineBackend: PopopxMeshSwitchable, PopopxMeshOutbound, PopopxMeshKeyBurning, PopopxMeshGroupOutbound, @unchecked Sendable {
    private let lock = NSLock()
    private var engineExists = false

    func meshSwitchDidTurnOn(nickname: String?) async {
        markExisted()
        await PopopxMeshEngine.shared.setBridgeOnlineProvider {
            await NetworkStateMonitor.shared.isConnectedNow()
        }
        await PopopxMeshEngine.shared.setBridgeDeliverer(PopopxMeshAppBridgeDeliverer.shared)
        await PopopxMeshEngine.shared.start(nickname: nickname)
    }

    /// "Stop the engine" must never turn into "create the engine": a fuse that was never on has no
    /// radio to shut down.
    func meshSwitchDidTurnOff() async {
        guard hasExisted() else { return }
        await PopopxMeshEngine.shared.stop()
    }

    var localMeshPublicKeyHex: String {
        get async {
            guard hasExisted() else { return "" }
            // explicit `return`: an implicit single-expression return is not accepted in a
            // `get async` under the app target's Swift 5 language mode.
            return await PopopxMeshEngine.shared.localMeshPublicKeyHex
        }
    }

    func send(envelope: PopopxMeshEnvelope, to meshPublicKeyHex: String) async throws(PopopxMeshSendError) {
        guard hasExisted() else {
            throw PopopxMeshSendError(messageId: envelope.id, failure: .radioUnavailable(.unknown))
        }
        try await PopopxMeshEngine.shared.send(envelope: envelope, to: meshPublicKeyHex)
    }

    func sendBroadcast(text: String) async throws(PopopxMeshSendError) {
        guard hasExisted() else {
            throw PopopxMeshSendError(
                messageId: PopopxOutboundMessage.newMessageId(),
                failure: .radioUnavailable(.unknown)
            )
        }
        try await PopopxMeshEngine.shared.sendBroadcast(text: text)
    }

    func bridgeCiphertext(
        messageId: String,
        text: String,
        peerMeshPublicKeyHex: String
    ) async -> Data? {
        guard hasExisted() else {
            PopopxMeshLog.bridge.warning(
                "PopopxMeshAppBridgeDeliverer bridgeCiphertext unavailable msg=\(messageId.prefix(8), privacy: .public) reason=mesh_engine_not_mounted"
            )
            return nil
        }
        let identity = await PopopxMeshEngine.shared.identity
        return PopopxMeshBridgeCrypto.seal(
            messageId: messageId,
            text: text,
            sender: identity,
            recipientMeshPublicKeyHex: peerMeshPublicKeyHex
        )
    }

    func bridgeCiphertext(
        messageId: String,
        text: String,
        replyBeacon: PopopxMeshReplyBeacon?,
        peerMeshPublicKeyHex: String
    ) async -> Data? {
        guard hasExisted() else {
            PopopxMeshLog.bridge.warning(
                "PopopxMeshAppBridgeDeliverer bridgeCiphertext unavailable msg=\(messageId.prefix(8), privacy: .public) reason=mesh_engine_not_mounted"
            )
            return nil
        }
        let identity = await PopopxMeshEngine.shared.identity
        return PopopxMeshBridgeCrypto.sealPayload(
            messageId: messageId,
            text: text,
            replyBeacon: replyBeacon,
            sender: identity,
            recipientMeshPublicKeyHex: peerMeshPublicKeyHex
        )
    }

    func reverseReplyBeacon(
        forMessageId messageId: String,
        peerMeshPublicKeyHex: String
    ) async -> PopopxMeshReplyBeacon? {
        guard hasExisted() else { return nil }
        return await PopopxMeshReverseHost.shared.outboundReplyBeacon(peerMeshPublicKeyHex: peerMeshPublicKeyHex)
    }

    func hasActiveReverseBridge(peerMeshPublicKeyHex: String) async -> Bool {
        guard hasExisted() else { return false }
        return await PopopxMeshReverseHost.shared.outboundReplyBeacon(peerMeshPublicKeyHex: peerMeshPublicKeyHex) != nil
    }

    func bridgeHopTTL() async -> Int {
        PopopxMeshAdvancedSettings.defaultHopTTL()
    }

    func hasActiveNoiseSession(peerMeshPublicKeyHex: String) async -> Bool {
        guard hasExisted() else { return false }
        return await PopopxMeshEngine.shared.hasActiveNoiseSession(peerMeshPublicKeyHex: peerMeshPublicKeyHex)
    }

    /// Host-driven cold-start rebuild for a persisted relay grant: drop half state for the bridge
    /// and send a fresh msg1. Never creates the engine — without the fuse there is no radio.
    func forceRehandshake(with meshPublicKeyHex: String) async {
        guard hasExisted() else { return }
        await PopopxMeshEngine.shared.forceRehandshake(with: meshPublicKeyHex)
    }

    func bridgeCandidatePeers() async -> [PopopxMeshPeer] {
        guard hasExisted() else { return [] }
        return await PopopxMeshEngine.shared.bridgeCandidatePeers()
    }

    func bridgeUplinkDiagnostics() async -> PopopxMeshBridgeUplinkDiagnostics {
        guard hasExisted() else { return .init() }
        let peers = await PopopxMeshEngine.shared.peers()
        let beacons = await PopopxMeshReverseHost.shared.blindRelayBeaconCounts()
        return PopopxMeshBridgeUplinkDiagnostics.summarize(
            engineMounted: true,
            fuseOn: PopopxMeshFuse.isOn,
            networkOnline: await NetworkStateMonitor.shared.isConnectedNow(),
            peers: peers,
            anonymousBeaconsCount: beacons.anonymous,
            anonymousGrantsCount: beacons.granted,
            friendBeaconsCount: beacons.friend
        )
    }

    func broadcastBridge(envelope: PopopxMeshEnvelope) async -> Bool {
        guard hasExisted() else {
            PopopxMeshLog.bridge.warning(
                "PopopxMeshAppBridgeDeliverer .meshBridge uplift refused id=\(envelope.id.prefix(8), privacy: .public) reason=mesh_engine_not_mounted"
            )
            return false
        }
        return await PopopxMeshEngine.shared.broadcastBridge(envelope: envelope)
    }

    func openBridgeCiphertext(_ ciphertext: Data, messageId: String) async -> String? {
        guard hasExisted() else {
            PopopxMeshLog.bridge.warning(
                "PopopxMeshAppBridgeDeliverer openBridgeCiphertext unavailable msg=\(messageId.prefix(8), privacy: .public) reason=mesh_engine_not_mounted"
            )
            return nil
        }
        let identity = await PopopxMeshEngine.shared.identity
        return PopopxMeshBridgeCrypto.open(
            ciphertext: ciphertext,
            messageId: messageId,
            recipient: identity
        )
    }

    func openBridgeCiphertextPayload(
        _ ciphertext: Data,
        messageId: String
    ) async -> PopopxMeshBridgeOpenedPayload? {
        guard hasExisted() else {
            PopopxMeshLog.bridge.warning(
                "PopopxMeshAppBridgeDeliverer openBridgeCiphertext unavailable msg=\(messageId.prefix(8), privacy: .public) reason=mesh_engine_not_mounted"
            )
            return nil
        }
        let identity = await PopopxMeshEngine.shared.identity
        return PopopxMeshBridgeCrypto.openPayload(
            ciphertext: ciphertext,
            messageId: messageId,
            recipient: identity
        )
    }

    func meshIdentityIfMounted() async -> PopopxMeshIdentity? {
        guard hasExisted() else { return nil }
        return await PopopxMeshEngine.shared.identity
    }

    func meshPeersIfMounted() async -> [PopopxMeshPeer] {
        guard hasExisted() else { return [] }
        return await PopopxMeshEngine.shared.peers()
    }

    @discardableResult
    func sendReverseCarrier(text: String, to meshPublicKeyHex: String) async -> Bool {
        guard hasExisted() else { return false }
        do {
            _ = try await PopopxMeshEngine.shared.sendReverseCarrier(text: text, to: meshPublicKeyHex)
            return true
        } catch {
            PopopxMeshLog.bridge.warning(
                "PopopxMeshReverseBridge carrier forward failed beacon_peer=\(meshPublicKeyHex.prefix(8), privacy: .public) reason=\(String(describing: error.failure), privacy: .public)"
            )
            return false
        }
    }

    func acknowledgeReverseMessage(messageId: String, to meshPublicKeyHex: String) async {
        guard hasExisted() else { return }
        await PopopxMeshEngine.shared.acknowledgeReverseMessage(messageId: messageId, to: meshPublicKeyHex)
    }

    func burnMeshKeys() async {
        guard hasExisted() else { return }
        await PopopxMeshEngine.shared.burnMeshKeys()
    }

    // Group traffic rides the same rule as the rest of this class: the engine is never created by a
    // read or a send, only by the fuse. A group whose engine was never brought up has no signing key
    // and no roster to name, which is what the two `nil`/empty answers and `.signingIdentityUnavailable`
    // say; nothing here invents a local fallback group, because a group that cannot be signed cannot
    // ever be joined by a neighbour.

    func createGroup(named name: String) async throws(PopopxMeshGroupError) -> PopopxMeshGroup {
        guard hasExisted() else { throw .signingIdentityUnavailable }
        return try await PopopxMeshEngine.shared.createGroup(named: name)
    }

    func meshGroups() async -> [PopopxMeshGroup] {
        guard hasExisted() else { return [] }
        return await PopopxMeshEngine.shared.meshGroups()
    }

    func meshGroupMembers(of groupID: Data) async -> [PopopxMeshGroupMember] {
        guard hasExisted() else { return [] }
        return await PopopxMeshEngine.shared.meshGroupMembers(of: groupID)
    }

    func invite(
        peerMeshPublicKeyHex: String,
        toGroupID groupID: Data
    ) async throws(PopopxMeshGroupError) -> PopopxGroupDistribution {
        guard hasExisted() else { throw .deliveryFailed(peerMeshPublicKeyHexes: [], failure: .radioUnavailable(.unknown)) }
        return try await PopopxMeshEngine.shared.invite(
            peerMeshPublicKeyHex: peerMeshPublicKeyHex,
            toGroupID: groupID
        )
    }

    func removeMeshGroupMember(
        _ peerMeshPublicKeyHex: String,
        fromGroupID groupID: Data
    ) async throws(PopopxMeshGroupError) -> PopopxGroupDistribution {
        guard hasExisted() else { throw .deliveryFailed(peerMeshPublicKeyHexes: [], failure: .radioUnavailable(.unknown)) }
        return try await PopopxMeshEngine.shared.removeMeshGroupMember(
            peerMeshPublicKeyHex,
            fromGroupID: groupID
        )
    }

    func sendGroupMessage(_ text: String, toGroupID groupID: Data) async throws(PopopxMeshGroupError) {
        guard hasExisted() else { throw .deliveryFailed(peerMeshPublicKeyHexes: [], failure: .radioUnavailable(.unknown)) }
        try await PopopxMeshEngine.shared.sendGroupMessage(text, toGroupID: groupID)
    }

    var localSigningPublicKeyHex: String? {
        get async {
            guard hasExisted() else { return nil }
            return await PopopxMeshEngine.shared.localSigningPublicKeyHex
        }
    }

    func invitableMeshPeers() async -> [String] {
        guard hasExisted() else { return [] }
        return await PopopxMeshEngine.shared.invitableMeshPeers()
    }

    private func markExisted() {
        lock.lock()
        defer { lock.unlock() }
        engineExists = true
    }

    private func hasExisted() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return engineExists
    }
}

// MARK: - The coordinator

/// The app-side coordinator: one object that owns the engine backend, the offline bridge, module 3's
/// pairing manager, module 5's router, module 6's observer, the fuse, and the two UI models the views mount
/// against. `start`/`stop` are not its API -- the fuse is, and the global kill switch is the only thing that drives
/// them.
///
/// Every object it holds is built in `init` and every one of them is inert: no Bluetooth object, no
/// started monitor, no mounted notification observer, no running timer, until the persisted key says
/// on. That is what lets `ChatView`, the settings page and the app root mount against a stable
/// reference (one line each) instead of branching on the fuse and rebuilding their own view trees.
/// Carries the optional `mesh_fp` from a scanned invitation into the first connect handshake so the
/// contact's SMP identity and Bluetooth mesh fingerprint are persisted together. Pending entries are
/// bounded process memory only; the durable binding lives in `IdentityMappingStore`.
final class PopopxMeshInviteFingerprintBinder: @unchecked Sendable {
    static let shared = PopopxMeshInviteFingerprintBinder()

    private let lock = NSLock()
    private var pendingByLink: [String: String] = [:]
    private var pendingByConnId: [Int64: String] = [:]
    private var pendingByContactId: [Int64: String] = [:]
    private static let maxEntries = 256

    private init() {}

    static func canonicalFingerprint(_ raw: String?) -> String? {
        guard let fp = raw?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(),
              fp.count == 64,
              fp.unicodeScalars.allSatisfy({ (0x30...0x39).contains($0.value) || (0x61...0x66).contains($0.value) })
        else { return nil }
        return fp
    }

    private static func keyVariants(_ uri: String) -> [String] {
        let trimmed = uri.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return [] }
        var keys = [trimmed]
        let tappable = PopopxInviteShare.tappable(trimmed)
        if tappable != trimmed { keys.append(tappable) }
        return keys
    }

    func register(links: [String], fingerprint: String?) {
        guard let fp = Self.canonicalFingerprint(fingerprint) else { return }
        lock.lock()
        defer { lock.unlock() }
        if pendingByLink.count > Self.maxEntries { pendingByLink.removeAll() }
        for link in links {
            for key in Self.keyVariants(link) { pendingByLink[key] = fp }
        }
    }

    func register(connId: Int64, fingerprint: String?) {
        guard let fp = Self.canonicalFingerprint(fingerprint) else { return }
        lock.lock()
        defer { lock.unlock() }
        if pendingByConnId.count > Self.maxEntries { pendingByConnId.removeAll() }
        pendingByConnId[connId] = fp
    }

    func lookup(links: [String]) -> String? {
        lock.lock()
        defer { lock.unlock() }
        for link in links {
            for key in Self.keyVariants(link) {
                if let fp = pendingByLink[key] { return fp }
            }
        }
        return nil
    }

    func lookup(contactId: Int64?, connId: Int64?, links: [String]) -> String? {
        lock.lock()
        if let contactId, let fp = pendingByContactId[contactId] {
            lock.unlock()
            return fp
        }
        if let connId, let fp = pendingByConnId[connId] {
            lock.unlock()
            return fp
        }
        lock.unlock()
        return lookup(links: links)
    }

    @discardableResult
    func bindPending(
        contactId: Int64,
        connId: Int64?,
        links: [String],
        nickname: String?
    ) async -> Bool {
        guard let fp = lookup(contactId: contactId, connId: connId, links: links) else { return false }
        do {
            _ = try await IdentityMappingStore.shared.bindFingerprint(
                contactId: contactId,
                meshFingerprintHex: fp,
                nickname: nickname
            )
        } catch {
            PopopxMeshLog.store.error(
                "mesh_fp bind failed contact=\(contactId, privacy: .public): \(String(describing: error), privacy: .public)"
            )
            return false
        }
        lock.lock()
        if pendingByContactId.count > Self.maxEntries { pendingByContactId.removeAll() }
        pendingByContactId[contactId] = fp
        lock.unlock()
        return true
    }
}

/// Production adapter behind `PopopxMeshAppBridgeDeliverer`. The chat core has no raw SMP queue
/// enqueue command in its Swift/Haskell FFI, so the opaque bridge ciphertext rides the existing SMP
/// relay send path as a `PPXBRG1:` carrier addressed to the local contact whose SMP link matches the
/// envelope header. The carrier text is unreadable to the bridge node; only the target contact can
/// open it. The bridge node's own carrier echo is deleted internally.
enum PopopxMeshBridgeProductionDelivery {
    private static let limiter = PopopxMeshBridgeDeliveryLimiter()

    static func deliver(
        _ envelope: PopopxMeshBridgeEnvelope
    ) async -> Result<PopopxSMPBridgeReceipt, PopopxMeshBridgeError> {
        PopopxMeshLog.bridge.notice(
            "PopopxMeshAppBridgeDeliverer deliver start msg=\(envelope.messageId.prefix(8), privacy: .public) hop_ttl=\(envelope.hopTTL, privacy: .public) ciphertext_bytes=\(envelope.ciphertext.count, privacy: .public) local_mesh_only=\(envelope.localMeshOnly ? 1 : 0, privacy: .public)"
        )
        guard PopopxMeshFuse.isOn,
              PopopxMeshAdvancedSettings.allowAnonymousBridge()
        else { return rejected(.disabled, messageId: envelope.messageId) }
        guard await NetworkStateMonitor.shared.isConnectedNow() else {
            return rejected(.offline, messageId: envelope.messageId)
        }
        guard !envelope.localMeshOnly else {
            return rejected(.localMeshOnly, messageId: envelope.messageId)
        }
        guard envelope.payloadKind.isSmallPayload else {
            return rejected(.unsupportedPayload, messageId: envelope.messageId)
        }
        let messageId = envelope.messageId.trimmingCharacters(in: .whitespacesAndNewlines)
        let packetId = envelope.packetId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !messageId.isEmpty,
              messageId.utf8.count <= PopopxMeshBridgeLimits.maxMessageIdBytes,
              !packetId.isEmpty,
              packetId.utf8.count <= PopopxMeshBridgeLimits.maxPacketIdBytes,
              PopopxMeshHopPolicy.isValid(envelope.hopTTL)
        else { return rejected(.invalidEnvelope, messageId: envelope.messageId) }
        guard envelope.smpHeader.isValid else {
            return rejected(.invalidDeliveryHeader, messageId: envelope.messageId)
        }
        guard !envelope.ciphertext.isEmpty else {
            return rejected(.invalidEnvelope, messageId: envelope.messageId)
        }
        guard envelope.ciphertext.count <= PopopxMeshBridgeLimits.maxCiphertextBytes else {
            return rejected(
                .oversizedCiphertext(limit: PopopxMeshBridgeLimits.maxCiphertextBytes),
                messageId: envelope.messageId
            )
        }
        guard await limiter.allow() else {
            return rejected(.rateLimited, messageId: envelope.messageId)
        }
        guard let carrier = PopopxMeshBridgeCarrier(envelope: envelope),
              let carrierText = carrier.encodedText()
        else { return rejected(.invalidEnvelope, messageId: envelope.messageId) }
        guard let contactId = await resolveContactId(for: envelope.smpHeader) else {
            return await deliverAnonymous(
                envelope: envelope,
                messageId: messageId,
                carrierText: carrierText
            )
        }
        PopopxMeshLog.bridge.notice(
            "PopopxMeshAppBridgeDeliverer PPXBRG1: carrier send msg=\(messageId.prefix(8), privacy: .public) contact=\(contactId, privacy: .public) text_bytes=\(carrierText.utf8.count, privacy: .public)"
        )
        guard let outcome = await PopopxRelayDirectSend.sendText(
            carrierText,
            contactId: contactId,
            logPrefix: "PPXBRG1"
        ) else {
            return rejected(.deliveryRejected(code: "smp_send_failed"), messageId: messageId)
        }
        let itemIds = outcome.sentItemIds
        let receipt = PopopxSMPBridgeReceipt(
            relayReference: "smp-\(contactId)-\(itemIds.last.map(String.init) ?? "ok")",
            acceptedAt: .now
        )
        if let islandKey = PopopxMeshBridgeCrypto.senderPublicKeyHex(in: envelope.ciphertext) {
            let noted = await PopopxMeshReverseHost.shared.noteForwardedBridgeUplift(
                messageId: messageId,
                islandMeshPublicKeyHex: islandKey
            )
            if noted {
                PopopxMeshLog.bridge.notice(
                    "PPXBRG1: uplift mapped msg=\(messageId.prefix(8), privacy: .public) island=\(islandKey.prefix(8), privacy: .public)"
                )
            }
        }
        guard let chat = await MainActor.run(body: { ChatModel.shared.getContactChat(contactId) }) else {
            PopopxMeshLog.bridge.notice(
                "PopopxMeshAppBridgeDeliverer delivered msg=\(messageId.prefix(8), privacy: .public) contact=\(contactId, privacy: .public) relay_ref=\(receipt.relayReference, privacy: .public)"
            )
            return .success(receipt)
        }
        let chatInfo = chat.chatInfo
        if let deletions = try? await apiDeleteChatItems(
            type: chatInfo.chatType,
            id: chatInfo.apiId,
            scope: chatInfo.groupChatScope(),
            itemIds: itemIds,
            mode: .cidmInternal
        ) {
            PopopxMeshLog.bridge.notice(
                "PopopxMeshAppBridgeDeliverer local carrier cleaned mode=cidmInternal items=\(itemIds.count, privacy: .public)"
            )
            await MainActor.run {
                let model = ChatModel.shared
                for deletion in deletions {
                    if let toItem = deletion.toChatItem {
                        _ = model.upsertChatItem(toItem.chatInfo, toItem.chatItem)
                    } else {
                        model.removeChatItem(deletion.deletedChatItem.chatInfo, deletion.deletedChatItem.chatItem)
                    }
                    model.updateChatInfo(deletion.deletedChatItem.chatInfo)
                }
            }
        } else {
            PopopxMeshLog.bridge.warning(
                "PopopxMeshAppBridgeDeliverer local carrier cleanup failed mode=cidmInternal items=\(itemIds.count, privacy: .public)"
            )
        }
        PopopxMeshLog.bridge.notice(
            "PopopxMeshAppBridgeDeliverer delivered msg=\(messageId.prefix(8), privacy: .public) contact=\(contactId, privacy: .public) bridged_ack=true relay_ref=\(receipt.relayReference, privacy: .public)"
        )
        return .success(receipt)
    }

    /// Stranger recipient: no local friend contact owns the header's SMP link. The carrier text goes
    /// straight to the anonymous SMP transport seam, which writes it to the target queue without
    /// creating a contact, chat or DB row on the bridge. The receipt and uplift mapping match the
    /// friend path so the island still moves to a single tick and a later `PPXBRG1_ACK:` receipt
    /// routes back over BLE.
    private static func deliverAnonymous(
        envelope: PopopxMeshBridgeEnvelope,
        messageId: String,
        carrierText: String
    ) async -> Result<PopopxSMPBridgeReceipt, PopopxMeshBridgeError> {
        switch await PopopxAnonymousSMPTransport.shared.deliver(carrierText, to: envelope.smpHeader) {
        case let .failure(error):
            PopopxMeshLog.bridge.warning(
                "PopopxMeshAppBridgeDeliverer anonymous rejected msg=\(messageId.prefix(8), privacy: .public) reason=\(error.code, privacy: .public)"
            )
            return .failure(error)
        case let .success(relayReference):
            let receipt = PopopxSMPBridgeReceipt(relayReference: relayReference, acceptedAt: .now)
            if let islandKey = PopopxMeshBridgeCrypto.senderPublicKeyHex(in: envelope.ciphertext) {
                let noted = await PopopxMeshReverseHost.shared.noteForwardedBridgeUplift(
                    messageId: messageId,
                    islandMeshPublicKeyHex: islandKey
                )
                if noted {
                    PopopxMeshLog.bridge.notice(
                        "PPXBRG1: uplift mapped msg=\(messageId.prefix(8), privacy: .public) island=\(islandKey.prefix(8), privacy: .public)"
                    )
                }
            }
            PopopxMeshLog.bridge.notice(
                "PopopxMeshAppBridgeDeliverer delivered msg=\(messageId.prefix(8), privacy: .public) anonymous=1 bridged_ack=true relay_ref=\(relayReference, privacy: .public)"
            )
            return .success(receipt)
        }
    }

    private static func rejected(
        _ error: PopopxMeshBridgeError,
        messageId: String
    ) -> Result<PopopxSMPBridgeReceipt, PopopxMeshBridgeError> {
        PopopxMeshLog.bridge.warning(
            "PopopxMeshAppBridgeDeliverer rejected msg=\(messageId.prefix(8), privacy: .public) reason=\(error.code, privacy: .public)"
        )
        return .failure(error)
    }

    static func openCarrier(_ carrier: PopopxMeshBridgeCarrier) async -> String? {
        await openCarrierPayload(carrier)?.text
    }

    static func openCarrierPayload(
        _ carrier: PopopxMeshBridgeCarrier
    ) async -> PopopxMeshBridgeOpenedPayload? {
        let backend = await MainActor.run { PopopxMeshRuntime.shared.engineBackend }
        let opened = await backend.openBridgeCiphertextPayload(
            carrier.ciphertext,
            messageId: carrier.messageId
        )
        if opened == nil {
            PopopxMeshLog.bridge.warning(
                "PopopxMeshAppBridgeDeliverer openBridgeCiphertext failed msg=\(carrier.messageId.prefix(8), privacy: .public)"
            )
        }
        return opened
    }

    static func discardInboundCarrier(_ chatInfo: ChatInfo, itemId: Int64) {
        Task {
            _ = try? await apiDeleteChatItems(
                type: chatInfo.chatType,
                id: chatInfo.apiId,
                scope: chatInfo.groupChatScope(),
                itemIds: [itemId],
                mode: .cidmInternal
            )
        }
    }

    @discardableResult
    static func deleteInternalItem(contactId: Int64, itemId: Int64) async -> Bool {
        await deleteInternalItems(contactId: contactId, itemIds: [itemId])
    }

    @discardableResult
    static func deleteInternalItems(contactId: Int64, itemIds: [Int64]) async -> Bool {
        guard !itemIds.isEmpty else { return true }
        guard let chat = await MainActor.run(body: { ChatModel.shared.getContactChat(contactId) }) else {
            PopopxMeshLog.bridge.notice(
                "PopopxMeshReverseBridge local carrier cleanup skipped mode=cidmInternal contact=\(contactId, privacy: .public) reason=chat_not_found"
            )
            return true
        }
        return await deleteInternalItems(chat.chatInfo, itemIds: itemIds)
    }

    /// Same cleanup for a caller that already holds the `ChatInfo` — a row suppressed before it was ever
    /// rendered is not in `ChatModel`, so the contact lookup above would refuse the repair.
    @discardableResult
    static func deleteInternalItems(_ chatInfo: ChatInfo, itemIds: [Int64]) async -> Bool {
        guard !itemIds.isEmpty else { return true }
        do {
            let deletions = try await apiDeleteChatItems(
                type: chatInfo.chatType,
                id: chatInfo.apiId,
                scope: chatInfo.groupChatScope(),
                itemIds: itemIds,
                mode: .cidmInternal
            )
            await MainActor.run {
                let model = ChatModel.shared
                for deletion in deletions {
                    if let toItem = deletion.toChatItem {
                        _ = model.upsertChatItem(toItem.chatInfo, toItem.chatItem)
                    } else {
                        model.removeChatItem(deletion.deletedChatItem.chatInfo, deletion.deletedChatItem.chatItem)
                    }
                    model.updateChatInfo(deletion.deletedChatItem.chatInfo)
                }
            }
            PopopxMeshLog.bridge.notice(
                "PopopxMeshReverseBridge local carrier cleaned mode=cidmInternal contact=\(chatInfo.apiId, privacy: .public) items=\(itemIds.count, privacy: .public)"
            )
            return true
        } catch {
            PopopxMeshLog.bridge.warning(
                "PopopxMeshReverseBridge local carrier cleanup failed mode=cidmInternal contact=\(chatInfo.apiId, privacy: .public) items=\(itemIds.count, privacy: .public)"
            )
            return false
        }
    }

    @MainActor
    static func resolveContactId(for header: PopopxMeshSMPDeliveryHeader) -> Int64? {
        for chat in ChatModel.shared.chats {
            guard case let .direct(contact) = chat.chatInfo,
                  let rawLink = contact.contactLink,
                  PopopxMeshBridgeHeaderBuilder.contactLinkMatchesHeader(
                      contactLink: rawLink,
                      header: header
                  )
            else { continue }
            if PopopxBlindRelayHiddenRoutes.shared.hides(contactId: contact.contactId) { continue }
            if let connId = contact.activeConn?.connId,
               PopopxBlindRelayHiddenRoutes.shared.hides(connectionId: connId) { continue }
            return contact.contactId
        }
        return nil
    }

    /// A bridged delivery makes the core create a block of direct contacts: the transport row that
    /// holds the carrier and co-born contact-request siblings that only ever exchange transport
    /// feature noise. At attribution the core's new chats may not have reached `ChatModel` yet, so
    /// the same sweep is also driven from the list refresh (`PopopxDuplicateInboundFilter.refresh`)
    /// once the rows are visible. Every co-born sibling is marked with the same durable relay mark
    /// as the transport row (every list hides it), is deleted once idle by
    /// `sweepRelayContactResidues`, and the chat list is repainted so the rows vanish at once.
    @MainActor
    @discardableResult
    static func hideCoBornRelaySiblings(of relayContactId: Int64? = nil) -> Bool {
        let model = ChatModel.shared
        let store = PopopxMeshRelayContactsStore()
        let alreadyMarked = Set(store.all())
        var relays: [Contact] = []
        var candidates: [(contact: Contact, chatItems: [ChatItem])] = []
        for chat in model.chats {
            guard case let .direct(contact) = chat.chatInfo else { continue }
            if alreadyMarked.contains(contact.contactId) {
                if relayContactId == nil || contact.contactId == relayContactId {
                    relays.append(contact)
                }
            } else {
                candidates.append((contact, chat.chatItems))
            }
        }
        guard !relays.isEmpty, !candidates.isEmpty else { return false }
        var markedAny = false
        var fresh: Set<Int64> = []
        for relay in relays {
            for candidate in candidates where !fresh.contains(candidate.contact.contactId) {
                guard PopopxRelaySiblingHygiene.isCoBornTransportSibling(
                    candidate.contact,
                    chatItems: candidate.chatItems,
                    of: relay
                ) else { continue }
                let marked = store.mark(contactId: candidate.contact.contactId)
                markedAny = markedAny || marked
                if marked { fresh.insert(candidate.contact.contactId) }
                PopopxMeshLog.bridge.notice(
                    "PPXBRG1: relay sibling hidden contact=\(candidate.contact.contactId, privacy: .public) relay_contact=\(relay.contactId, privacy: .public) request=\(candidate.contact.contactRequestId ?? 0, privacy: .public) relay_request=\(relay.contactRequestId ?? 0, privacy: .public) new=\(marked ? 1 : 0, privacy: .public)"
                )
            }
        }
        if markedAny {
            model.objectWillChange.send()
        }
        return markedAny
    }

    /// F5: a relay mark belongs to an anonymous relay leg only — an established friend chat that
    /// carried a carrier for someone else must stay visible. Clears a stale mark (logging only when
    /// one was actually removed) and answers true so the caller skips its mark.
    static func skipRelayMarkForEstablishedFriend(contact: Contact, trigger: String) -> Bool {
        guard PopopxSystemChatFilter.isEstablishedFriendContact(contact) else { return false }
        if PopopxMeshRelayContactsStore().remove(contactId: contact.contactId) {
            PopopxMeshLog.bridge.notice(
                "PPXBRG1: relay contact unmarked contact=\(contact.contactId, privacy: .public) reason=established_friend trigger=\(trigger, privacy: .public)"
            )
        }
        return true
    }

    /// F5: earlier builds marked the contact a carrier arrived on before dedup, so a duplicate copy
    /// delivered into a friend chat poisoned that friend's row into `relay_contacts.json` and hid it.
    /// On every list refresh, clear the mark from any contact that is an established friend.
    @MainActor
    @discardableResult
    static func reconcileRelayContactMarks() -> Bool {
        let model = ChatModel.shared
        let store = PopopxMeshRelayContactsStore()
        let marked = Set(store.all())
        guard !marked.isEmpty else { return false }
        var unmarkedAny = false
        for chat in model.chats {
            guard case let .direct(contact) = chat.chatInfo,
                  marked.contains(contact.contactId),
                  PopopxSystemChatFilter.isEstablishedFriendContact(contact)
            else { continue }
            let unmarked = store.remove(contactId: contact.contactId)
            unmarkedAny = unmarkedAny || unmarked
            PopopxMeshLog.bridge.notice(
                "PPXBRG1: relay contact unmarked contact=\(contact.contactId, privacy: .public) reason=established_friend trigger=list_refresh new=\(unmarked ? 1 : 0, privacy: .public)"
            )
        }
        if unmarkedAny {
            model.objectWillChange.send()
        }
        return unmarkedAny
    }
}

/// A carrier delivered to an anonymous relay link arrives on a contact the core auto-creates
/// together with co-born contact-request sibling rows: the core allocates a small contiguous block
/// of request ids for the one incoming connection, and only the transport row ever carries a
/// message — the siblings only have the transport feature exchange. This predicate recognises that
/// residue so the relay mark can hide it too.
enum PopopxRelaySiblingHygiene {
    static func isCoBornTransportSibling(
        _ candidate: Contact,
        chatItems: [ChatItem],
        of relay: Contact
    ) -> Bool {
        guard candidate.contactId != relay.contactId,
              let candidateReq = candidate.contactRequestId,
              let relayReq = relay.contactRequestId,
              candidateReq != relayReq,
              abs(candidateReq - relayReq) <= 2,
              candidate.activeConn == nil,
              candidate.profile.contactLink == nil,
              candidate.preparedContact == nil,
              candidate.viaGroup == nil,
              candidate.groupDirectInv == nil,
              candidate.contactGroupMemberId == nil,
              chatItems.allSatisfy({ isTransportOnly($0.content) })
        else { return false }
        return true
    }

    static func isTransportOnly(_ content: CIContent) -> Bool {
        switch content {
        case .rcvChatFeature, .sndChatFeature, .rcvChatPreference, .sndChatPreference,
             .rcvConnEvent, .sndConnEvent, .rcvDirectEvent:
            return true
        default:
            return false
        }
    }
}

/// The one direct-send seam shared by the relay seams (bridge uplink, blind-relay silent delivery,
/// reverse-reply beacon). A relay contact is either a freshly prepared contact whose chat row has
/// not reached `ChatModel` yet or an inbound pending contact-request contact that core refuses to
/// send to until it is accepted (`contactNotReady`). Both are transient: refresh the chat list,
/// accept the pending request silently (incognito first, plain second — a short-link address
/// rejects incognito), and retry the send. Any `.result` response counts as delivered; only a
/// `.chatCmdError`-class error (or `.invalid`) is a failure.
enum PopopxRelayDirectSend {
    struct Outcome: Equatable {
        let sentItemIds: [Int64]
        let responseType: String
    }

    private static let retryDelaysMs: [UInt64] = [200, 500, 1000]

    static func sendText(
        _ text: String,
        contactId: Int64,
        logPrefix: String
    ) async -> Outcome? {
        await sendText(
            text,
            contactId: contactId,
            logPrefix: logPrefix,
            retryDelaysMs: retryDelaysMs,
            ensureChat: { await ensureChat(contactId: $0) },
            ensureSendReady: { await ensureSendReady(contactId: $0, logPrefix: logPrefix) },
            sendOnce: { text, contactId in await sendOnce(text, contactId: contactId) }
        )
    }

    /// The retry loop with its three core calls injected, so a test can pin the transient-retry and
    /// any-`.result` rules without the chat controller.
    static func sendText(
        _ text: String,
        contactId: Int64,
        logPrefix: String,
        retryDelaysMs: [UInt64],
        ensureChat: (Int64) async -> Bool,
        ensureSendReady: (Int64) async -> Bool,
        sendOnce: (String, Int64) async -> APIResult<ChatResponse1>
    ) async -> Outcome? {
        let attempts = retryDelaysMs.count + 1
        var lastReason = "no_attempt"
        for attempt in 0..<attempts {
            if attempt > 0 {
                try? await Task.sleep(nanoseconds: retryDelaysMs[attempt - 1] * 1_000_000)
            }
            if !(await ensureChat(contactId)) {
                lastReason = "chat_not_found"
            } else {
                _ = await ensureSendReady(contactId)
                let response: APIResult<ChatResponse1> = await sendOnce(text, contactId)
                switch response {
                case let .result(result):
                    let itemIds: [Int64]
                    if case let .newChatItems(_, sentItems) = result {
                        itemIds = sentItems.map(\.chatItem.id)
                    } else {
                        itemIds = []
                    }
                    return Outcome(sentItemIds: itemIds, responseType: result.responseType)
                case let .error(error):
                    lastReason = "error_\(error.errorType)"
                    guard isTransient(error) else {
                        PopopxMeshLog.bridge.warning(
                            "\(logPrefix, privacy: .public): send failed contact=\(contactId, privacy: .public) attempt=\(attempt + 1, privacy: .public) reason=\(lastReason, privacy: .public)"
                        )
                        return nil
                    }
                case let .invalid(type, _):
                    lastReason = "invalid_\(type)"
                }
            }
            if attempt + 1 < attempts {
                PopopxMeshLog.bridge.notice(
                    "\(logPrefix, privacy: .public): send retry contact=\(contactId, privacy: .public) attempt=\(attempt + 1, privacy: .public) reason=\(lastReason, privacy: .public)"
                )
            }
        }
        PopopxMeshLog.bridge.warning(
            "\(logPrefix, privacy: .public): send failed contact=\(contactId, privacy: .public) attempts=\(attempts, privacy: .public) reason=\(lastReason, privacy: .public)"
        )
        return nil
    }

    private static func ensureChat(contactId: Int64) async -> Bool {
        if await MainActor.run(body: { ChatModel.shared.getContactChat(contactId) }) != nil { return true }
        try? await Task.sleep(nanoseconds: 150_000_000)
        if await MainActor.run(body: { ChatModel.shared.getContactChat(contactId) }) != nil { return true }
        if let chats = try? await apiGetChatsAsync() {
            await MainActor.run { ChatModel.shared.updateChats(chats) }
        }
        return await MainActor.run(body: { ChatModel.shared.getContactChat(contactId) }) != nil
    }

    /// Accepts a pending contact-request contact without any dialog so the core admits
    /// `sendDirectContactMessage` (`contactNotReady` until the request is accepted).
    private static func ensureSendReady(contactId: Int64, logPrefix: String) async -> Bool {
        let pending: (ready: Bool, requestId: Int64?)? = await MainActor.run {
            guard let chat = ChatModel.shared.getContactChat(contactId),
                  case let .direct(contact) = chat.chatInfo
            else { return nil }
            return (contact.sndReady, contact.contactRequestId)
        }
        guard let pending else { return false }
        if pending.ready { return true }
        guard let requestId = pending.requestId else { return false }
        for incognito in [true, false] {
            let response: APIResult<ChatResponse1> = await chatApiSendCmd(
                .apiAcceptContact(incognito: incognito, contactReqId: requestId),
                bgTask: false,
                log: false
            )
            if case let .result(.acceptingContactRequest(_, contact)) = response {
                await MainActor.run {
                    if contact.contactRequestId != nil {
                        ChatModel.shared.updateContact(contact)
                    } else {
                        ChatModel.shared.replaceChat(
                            contactRequestChatId(requestId),
                            Chat(chatInfo: ChatInfo.direct(contact: contact), chatItems: [])
                        )
                    }
                }
                PopopxMeshLog.bridge.notice(
                    "\(logPrefix, privacy: .public): accepted pending request contact=\(contactId, privacy: .public) request=\(requestId, privacy: .public) incognito=\(incognito ? 1 : 0, privacy: .public) snd_ready=\(contact.sndReady ? 1 : 0, privacy: .public)"
                )
                if contact.sndReady { return true }
            } else {
                PopopxMeshLog.bridge.notice(
                    "\(logPrefix, privacy: .public): accept pending request failed contact=\(contactId, privacy: .public) request=\(requestId, privacy: .public) incognito=\(incognito ? 1 : 0, privacy: .public) response=\(response.responseType, privacy: .public)"
                )
            }
        }
        return false
    }

    private static func sendOnce(_ text: String, contactId: Int64) async -> APIResult<ChatResponse1> {
        let command: ChatCommand = .apiSendMessages(
            type: .direct,
            id: contactId,
            scope: nil,
            sendAsGroup: false,
            live: false,
            ttl: nil,
            sign: false,
            composedMessages: [ComposedMessage(msgContent: .text(text))]
        )
        return await chatApiSendCmd(command, bgTask: false)
    }

    static func isTransient(_ error: ChatError) -> Bool {
        switch error {
        case let .error(errorType):
            switch errorType {
            case .contactNotReady, .contactNotActive, .contactDisabled:
                return true
            default:
                return false
            }
        case let .errorStore(storeError):
            switch storeError {
            case .contactNotFound, .contactNotReady, .contactRequestNotFound, .pendingConnectionNotFound:
                return true
            default:
                return false
            }
        case .invalidJSON, .unexpectedResult:
            return true
        default:
            return false
        }
    }
}

// MARK: - Blind relay silent host driver

/// The app side of `PopopxBlindRelayProductionHandler`: it reuses the ordinary connect/send/delete
/// API calls without a dialog, a sheet or a chat-list entry. A stranger's delivery header names a
/// contact-address or invitation link; the driver plans it silently, creates the contact and sends
/// the carrier through it (or sends straight to an already-known contact), and the handler destroys
/// the temporary contact/connection the moment the delivery settles. An island's beacon
/// registration mints a fresh one-time invitation connection whose link becomes its return header.
final class PopopxBlindRelaySilentHostDriver: PopopxBlindRelaySilentHost, @unchecked Sendable {
    static let shared = PopopxBlindRelaySilentHostDriver()

    private enum WatchOutcome {
        case acked
        case failed
        case timedOut
    }

    private let routes = PopopxBlindRelayHiddenRoutes.shared
    private let lock = NSLock()
    private var watchItems: [Int64: Set<Int64>] = [:]
    private var ackedContacts: Set<Int64> = []
    private var failedContacts: Set<Int64> = []
    private let pollInterval: TimeInterval = 0.025

    private init() {}

    // MARK: Event-side hooks

    /// Called from `.contactConnecting`/`.contactConnected`/`.contactSndReady`: claims the temporary
    /// contact for the route that owns its connection. A tombstoned connection still answers true so
    /// a late duplicate event never escapes the hidden set.
    static func claimsHidden(_ contact: Contact) -> Bool {
        // F5: an established friend chat is never a relay leg: heal a stale mark and let it surface.
        if PopopxMeshBridgeProductionDelivery.skipRelayMarkForEstablishedFriend(contact: contact, trigger: "claims_hidden") {
            return false
        }
        let routes = PopopxBlindRelayHiddenRoutes.shared
        let connId = contact.activeConn?.connId
        let hidden: Bool
        if routes.hides(contactId: contact.contactId) {
            hidden = true
        } else if let connId {
            hidden = routes.claimConnection(connId, contactId: contact.contactId)
                || PopopxMeshRelayConnectionsStore().isRelayConnection(connId)
        } else {
            hidden = false
        }
        if hidden {
            // The route ledger is time-limited (route TTL + tombstone TTL); the relay contact store
            // is not. A claimed temporary contact is marked durably the moment it is claimed so it
            // can never resurface in a list once the route record ages out.
            let marked = PopopxMeshRelayContactsStore().mark(contactId: contact.contactId)
            PopopxMeshLog.bridge.notice(
                "PopopxBlindRelay: relay contact marked contact=\(contact.contactId, privacy: .public) connection=\(connId ?? 0, privacy: .public) new=\(marked ? 1 : 0, privacy: .public)"
            )
        }
        return hidden
    }

    /// Called from `.newChatItems` for the sent echo on a hidden contact: records the item id the
    /// core assigned so status updates for it can settle the silent delivery.
    func noteHiddenSentItem(contactId: Int64, itemId: Int64) {
        lock.lock()
        if watchItems[contactId] != nil {
            watchItems[contactId, default: []].insert(itemId)
        }
        lock.unlock()
    }

    /// Called from `.chatItemsStatusesUpdated` and `chatItemSimpleUpdate`: `.sndSent`/`.sndRcvd`
    /// settle the watch as delivered, transport errors as failed; anything else is still in flight.
    func noteStatus(contactId: Int64, itemId: Int64, status: CIStatus) {
        let signal: WatchOutcome?
        switch status {
        case .sndSent, .sndRcvd: signal = .acked
        case .sndError, .sndErrorAuth, .invalid: signal = .failed
        default: signal = nil
        }
        guard let signal else { return }
        lock.lock()
        defer { lock.unlock() }
        guard let items = watchItems[contactId] else { return }
        if !items.isEmpty && !items.contains(itemId) { return }
        switch signal {
        case .acked: ackedContacts.insert(contactId)
        case .failed: failedContacts.insert(contactId)
        case .timedOut: ()
        }
    }

    /// Called when the core accepted the send and the connection is live: the silent delivery is
    /// settled as acked before any status update, because the local carrier echo for a hidden
    /// contact is cleaned up without a status hook ever firing for it.
    func noteSendCommitted(contactId: Int64) {
        lock.lock()
        if watchItems[contactId] != nil {
            ackedContacts.insert(contactId)
        }
        lock.unlock()
    }

    private func isConnectionAlreadyGone(_ error: Error) -> Bool {
        guard let chatError = error as? ChatError else { return false }
        if case .errorStore(.pendingConnectionNotFound) = chatError { return true }
        return false
    }

    // MARK: PopopxBlindRelaySilentHost

    func deliverSilently(
        _ text: String,
        to link: String,
        routeId: String,
        timeout: TimeInterval
    ) async -> Result<PopopxBlindRelayDelivery, PopopxBlindRelaySilentError> {
        let trimmedLink = link.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedLink.isEmpty else {
            PopopxMeshLog.bridge.warning(
                "PopopxBlindRelay: silent delivery refused route=\(routeId, privacy: .public) reason=no_link"
            )
            return .failure(.connectFailed)
        }
        guard let userId = ChatModel.shared.currentUser?.userId else {
            PopopxMeshLog.bridge.warning(
                "PopopxBlindRelay: silent delivery refused route=\(routeId, privacy: .public) reason=no_active_user"
            )
            return .failure(.connectFailed)
        }
        let response: ChatResponse1
        do {
            response = try await chatSendCmd(
                .apiConnectPlan(userId: userId, connLink: trimmedLink, resolveMode: .unknown, linkOwnerSig: nil),
                bgTask: false
            )
        } catch {
            PopopxMeshLog.bridge.warning(
                "PopopxBlindRelay: connect plan failed route=\(routeId, privacy: .public) reason=\(String(describing: error), privacy: .public)"
            )
            return .failure(.connectFailed)
        }
        guard case let .connectionPlan(_, connLink, _, _, plan) = response else {
            PopopxMeshLog.bridge.warning(
                "PopopxBlindRelay: connect plan unexpected route=\(routeId, privacy: .public) response=\(response.responseType, privacy: .public)"
            )
            return .failure(.connectFailed)
        }
        switch plan {
        case let .invitationLink(invitationLinkPlan):
            switch invitationLinkPlan {
            case let .ok(contactSLinkData_, _):
                guard let data = contactSLinkData_ else {
                    PopopxMeshLog.bridge.warning(
                        "PopopxBlindRelay: connect plan route=\(routeId, privacy: .public) outcome=invitation_no_data"
                    )
                    return .failure(.connectFailed)
                }
                return await deliverTemporarily(
                    text,
                    connLink: connLink,
                    linkData: data,
                    routeId: routeId,
                    timeout: timeout
                )
            case let .known(contact):
                return await sendDirectly(text, contact: contact, routeId: routeId)
            case .ownLink, .connecting:
                PopopxMeshLog.bridge.warning(
                    "PopopxBlindRelay: connect plan route=\(routeId, privacy: .public) outcome=invitation_not_connectable"
                )
                return .failure(.connectFailed)
            }
        case let .contactAddress(contactAddressPlan):
            switch contactAddressPlan {
            case let .ok(contactSLinkData_, _):
                guard let data = contactSLinkData_ else {
                    PopopxMeshLog.bridge.warning(
                        "PopopxBlindRelay: connect plan route=\(routeId, privacy: .public) outcome=address_no_data"
                    )
                    return .failure(.connectFailed)
                }
                return await deliverTemporarily(
                    text,
                    connLink: connLink,
                    linkData: data,
                    routeId: routeId,
                    timeout: timeout
                )
            case let .known(contact):
                return await sendDirectly(text, contact: contact, routeId: routeId)
            case let .contactViaAddress(contact):
                return await sendDirectly(text, contact: contact, routeId: routeId)
            case .ownLink, .connectingConfirmReconnect, .connectingProhibit:
                PopopxMeshLog.bridge.warning(
                    "PopopxBlindRelay: connect plan route=\(routeId, privacy: .public) outcome=address_not_connectable"
                )
                return .failure(.connectFailed)
            }
        case .groupLink, .error:
            PopopxMeshLog.bridge.warning(
                "PopopxBlindRelay: connect plan route=\(routeId, privacy: .public) outcome=not_a_contact_link"
            )
            return .failure(.connectFailed)
        }
    }

    func destroySilently(_ route: PopopxBlindRelayHiddenRoute) async {
        // The contact behind a hidden route is not always bound by id: an anonymous peer that
        // answered a minted return link surfaces as a direct contact whose connection is the
        // route's connection. Collect both so the temporary contact is deleted either way.
        var contactIds: [Int64] = []
        if let contactId = route.contactId {
            contactIds.append(contactId)
        }
        if let connectionId = route.connectionId {
            let bound = await MainActor.run {
                ChatModel.shared.chats.compactMap { chat -> Int64? in
                    guard case let .direct(contact) = chat.chatInfo,
                          contact.activeConn?.connId == connectionId,
                          !contactIds.contains(contact.contactId)
                    else { return nil }
                    return contact.contactId
                }
            }
            contactIds.append(contentsOf: bound)
        }
        for contactId in contactIds {
            endWatch(contactId: contactId)
            // Durable mark before the delete: a delete that fails leaves the contact hidden and
            // sweepable instead of resurfacing the row.
            _ = PopopxMeshRelayContactsStore().mark(contactId: contactId)
        }
        var deleted = false
        for contactId in contactIds {
            do {
                _ = try await apiDeleteContact(id: contactId, chatDeleteMode: .full(notify: false))
                deleted = true
            } catch {
                PopopxMeshLog.bridge.warning(
                    "PopopxBlindRelay: hidden contact delete failed route=\(route.routeId, privacy: .public) contact=\(contactId, privacy: .public) reason=\(String(describing: error), privacy: .public)"
                )
            }
            await MainActor.run { ChatModel.shared.removeChat("@\(contactId)") }
        }
        // The one-time anonymous connection must go regardless of the contact delete outcome: a
        // successful contact delete leaves the minted pending connection behind as a list row.
        if let connectionId = route.connectionId {
            do {
                try await apiDeleteChat(type: .contactConnection, id: connectionId, chatDeleteMode: .full(notify: false))
            } catch {
                if !isConnectionAlreadyGone(error) {
                    PopopxMeshLog.bridge.warning(
                        "PopopxBlindRelay: hidden connection delete failed route=\(route.routeId, privacy: .public) connection=\(connectionId, privacy: .public) reason=\(String(describing: error), privacy: .public)"
                    )
                }
            }
            await MainActor.run { ChatModel.shared.removeChat(":\(connectionId)") }
        }
        PopopxMeshLog.bridge.notice(
            "PopopxBlindRelay: hidden route destroyed route=\(route.routeId, privacy: .public) contact=\(route.contactId ?? contactIds.first ?? 0, privacy: .public) connection=\(route.connectionId ?? 0, privacy: .public) deleted=\(deleted ? 1 : 0, privacy: .public) contacts=\(contactIds.count, privacy: .public)"
        )
    }

    // MARK: Return-leg retirement

    /// The anonymous peer came back over a minted one-time return link and its internal receipt has
    /// been consumed: the temporary contact/connection behind that route has no further purpose, so
    /// the route settles and the core objects are deleted silently. A contact or connection with no
    /// hidden route is left alone.
    @discardableResult
    func retireHiddenRoute(contactId: Int64, connectionId: Int64?) async -> Bool {
        var route = routes.route(forContactId: contactId)
        if route == nil, let connectionId {
            route = routes.route(forConnectionId: connectionId)
        }
        guard let route,
              let retired = routes.finish(
                  routeId: route.routeId,
                  contactId: contactId,
                  connectionId: connectionId
              )
        else { return false }
        await destroySilently(retired)
        PopopxMeshLog.bridge.notice(
            "PopopxBlindRelay: hidden route retired route=\(route.routeId, privacy: .public) contact=\(retired.contactId ?? 0, privacy: .public) connection=\(retired.connectionId ?? 0, privacy: .public)"
        )
        return true
    }

    /// Sweeps routes whose one-time return link outlived its TTL without a peer ever answering.
    /// Runs on the reverse-bridge tick, at launch, and before the fuse guard so a route persisted
    /// before the relaunch is cleaned even when the mesh switch is off.
    func sweepExpiredRoutes() async {
        for route in routes.pruneExpired() {
            await destroySilently(route)
            PopopxMeshLog.bridge.notice(
                "PopopxBlindRelay: swept expired route=\(route.routeId, privacy: .public) contact=\(route.contactId ?? 0, privacy: .public) connection=\(route.connectionId ?? 0, privacy: .public)"
            )
        }
        await sweepMintedConnectionResidues()
        await sweepRelayContactResidues()
    }

    /// Deletes relay-linked pending connections that are no longer owned by a live route: durably
    /// remembered minted connections (the store outlives the one-hour tombstone, so a delete that
    /// timed out on the fence cannot resurrect the row), tombstoned connections, and incognito
    /// pending connections that surfaced inside a return-link mint window without any route record
    /// naming them (the late row a timed-out mint leaves behind).
    private func sweepMintedConnectionResidues() async {
        let candidates: [(connectionId: Int64, updatedAtMs: Int64, incognitoInitiated: Bool)] =
            await MainActor.run {
                ChatModel.shared.chats.compactMap { chat in
                    guard case let .contactConnection(pcc) = chat.chatInfo else { return nil }
                    return (
                        pcc.pccConnId,
                        Int64(pcc.updatedAt.timeIntervalSince1970 * 1_000),
                        pcc.incognito && pcc.initiated && !pcc.viaContactUri
                    )
                }
            }
        let relayConnections = PopopxMeshRelayConnectionsStore()
        for candidate in candidates {
            guard routes.route(forConnectionId: candidate.connectionId) == nil else { continue }
            let knownRelay = relayConnections.isRelayConnection(candidate.connectionId)
            let tombstoned = routes.hides(connectionId: candidate.connectionId)
            let mintResidue = candidate.incognitoInitiated
                && routes.hidesMintedResidue(updatedAtMs: candidate.updatedAtMs)
            guard knownRelay || tombstoned || mintResidue else { continue }
            do {
                try await apiDeleteChat(
                    type: .contactConnection,
                    id: candidate.connectionId,
                    chatDeleteMode: .full(notify: false)
                )
            } catch {
                if !isConnectionAlreadyGone(error) {
                    PopopxMeshLog.bridge.warning(
                        "PopopxBlindRelay: minted residue delete failed connection=\(candidate.connectionId, privacy: .public) reason=\(String(describing: error), privacy: .public)"
                    )
                    continue
                }
            }
            await MainActor.run { ChatModel.shared.removeChat(":\(candidate.connectionId)") }
            _ = routes.hideConnection(connectionId: candidate.connectionId)
            PopopxMeshLog.bridge.notice(
                "PopopxBlindRelay: swept minted connection residue connection=\(candidate.connectionId, privacy: .public) known=\(knownRelay ? 1 : 0, privacy: .public) tombstoned=\(tombstoned ? 1 : 0, privacy: .public)"
            )
        }
    }

    /// Silently deletes relay-marked direct contacts that are no longer needed: no active
    /// connection, no live hidden route, not the reply fallback of any bridge-incoming chat, and
    /// settled (not a delivery still in flight). Covers both the transport contact and the
    /// co-born request sibling marked at attribution. The durable relay mark stays behind, so a
    /// delete that times out can never bring the row back into a list.
    private func sweepRelayContactResidues() async {
        let store = PopopxMeshRelayContactsStore()
        let relayConnections = PopopxMeshRelayConnectionsStore()
        let now = Date()
        let candidates: [(contactId: Int64, connectionId: Int64?, legacy: Bool)] = await MainActor.run {
            ChatModel.shared.chats.compactMap { chat in
                guard case let .direct(contact) = chat.chatInfo else { return nil }
                let connId = contact.activeConn?.connId
                let marked = store.isRelayContact(contact.contactId)
                // A direct contact on a connection this device minted for a one-time return link or
                // a temporary silent delivery is a relay leg by construction (connection ids are
                // never reused). Builds before the durable mark left such legs unmarked once the
                // route and its tombstone aged out; recognise and mark them here so they can
                // never resurface in a list.
                let relayLeg = connId.map {
                    relayConnections.isRelayConnection($0) || routes.hides(connectionId: $0)
                } ?? false
                guard marked || relayLeg else { return nil }
                // F5: an established friend chat is never relay residue — a stale mark must not
                // delete it.
                guard !PopopxSystemChatFilter.isEstablishedFriendContact(contact) else { return nil }
                guard contact.activeConn == nil || relayLeg else { return nil }
                guard now.timeIntervalSince(chat.created) >= 120 else { return nil }
                return (contact.contactId, connId, relayLeg && !marked)
            }
        }
        for candidate in candidates {
            let contactId = candidate.contactId
            if candidate.legacy {
                let marked = store.mark(contactId: contactId)
                PopopxMeshLog.bridge.notice(
                    "PopopxBlindRelay: legacy relay contact marked contact=\(contactId, privacy: .public) connection=\(candidate.connectionId ?? 0, privacy: .public) new=\(marked ? 1 : 0, privacy: .public)"
                )
            }
            guard routes.route(forContactId: contactId) == nil else { continue }
            if let connectionId = candidate.connectionId,
               routes.route(forConnectionId: connectionId) != nil { continue }
            guard !PopopxMeshBridgeIncomingChats.shared.isRelayContactInUse(contactId) else { continue }
            do {
                _ = try await apiDeleteContact(id: contactId, chatDeleteMode: .full(notify: false))
            } catch {
                PopopxMeshLog.bridge.warning(
                    "PopopxBlindRelay: idle relay contact delete failed contact=\(contactId, privacy: .public) reason=\(String(describing: error), privacy: .public)"
                )
                continue
            }
            await MainActor.run { ChatModel.shared.removeChat("@\(contactId)") }
            PopopxMeshLog.bridge.notice(
                "PopopxBlindRelay: swept idle relay contact contact=\(contactId, privacy: .public)"
            )
        }
    }

    func mintReturnLink(routeId: String) async -> Result<PopopxBlindRelayMintedLink, PopopxBlindRelaySilentError> {
        guard let userId = ChatModel.shared.currentUser?.userId else {
            PopopxMeshLog.bridge.warning(
                "PopopxBlindRelay: return link mint refused route=\(routeId, privacy: .public) reason=no_active_user"
            )
            return .failure(.mintFailed)
        }
        routes.noteMintAttempt(routeId: routeId)
        let r: APIResult<ChatResponse1> = await PopopxCreationFailover.runCommand(
            .apiAddContact(userId: userId, incognito: true),
            bgTask: false
        )
        guard case let .result(.invitation(_, connLinkInvitation, connection)) = r else {
            PopopxMeshLog.bridge.warning(
                "PopopxBlindRelay: return link mint failed route=\(routeId, privacy: .public) response=\(r.responseType, privacy: .public)"
            )
            return .failure(.mintFailed)
        }
        // The pending connection exists in the core from this point on, whether or not the link
        // turns out usable: remember it durably and tombstone it before any failable step, so a
        // delete that times out on the fence can never resurrect the "invited to connect" row
        // after the one-hour route tombstone ages out.
        PopopxMeshRelayConnectionsStore().mark(connectionId: connection.pccConnId)
        _ = routes.hideConnection(connectionId: connection.pccConnId)
        let candidates: [String] = [connLinkInvitation.connShortLink, connLinkInvitation.connFullLink]
            .compactMap { $0 }
        guard let chosen = candidates.compactMap({ raw -> (String, PopopxMeshSMPDeliveryHeader)? in
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            guard let header = PopopxBlindRelayReturnHeader.header(forMintedLink: trimmed) else { return nil }
            return (trimmed, header)
        }).first else {
            PopopxMeshLog.bridge.warning(
                "PopopxBlindRelay: minted link not connectable route=\(routeId, privacy: .public) connection=\(connection.pccConnId, privacy: .public)"
            )
            await discardMintedConnection(connection.pccConnId, routeId: routeId)
            return .failure(.mintFailed)
        }
        let expiresAtMs = PopopxMeshReverseClock.millis(Date())
            + Int64(PopopxMeshReverseLimits.defaultTTLSeconds) * 1_000
        guard routes.register(
            routeId: routeId,
            link: chosen.0,
            connectionId: connection.pccConnId,
            expiresAtMs: expiresAtMs
        ) != nil else {
            PopopxMeshLog.bridge.warning(
                "PopopxBlindRelay: return link route register failed route=\(routeId, privacy: .public)"
            )
            await discardMintedConnection(connection.pccConnId, routeId: routeId)
            return .failure(.mintFailed)
        }
        PopopxMeshLog.bridge.notice(
            "PopopxBlindRelay: minted one-time return link route=\(routeId, privacy: .public) connection=\(connection.pccConnId, privacy: .public)"
        )
        routes.clearMintAttempt(routeId: routeId)
        return .success(PopopxBlindRelayMintedLink(
            routeId: routeId,
            link: chosen.0,
            header: chosen.1,
            connectionId: connection.pccConnId
        ))
    }

    // MARK: Silent delivery paths

    private func deliverTemporarily(
        _ text: String,
        connLink: CreatedConnLink,
        linkData: ContactShortLinkData,
        routeId: String,
        timeout: TimeInterval
    ) async -> Result<PopopxBlindRelayDelivery, PopopxBlindRelaySilentError> {
        let chat: ChatData
        do {
            chat = try await apiPrepareContact(connLink: connLink, contactShortLinkData: linkData)
        } catch {
            PopopxMeshLog.bridge.warning(
                "PopopxBlindRelay: prepare contact failed route=\(routeId, privacy: .public) reason=\(String(describing: error), privacy: .public)"
            )
            return .failure(.connectFailed)
        }
        let contactId = chat.chatInfo.apiId
        // The temporary transport contact is a relay object from birth: mark it durably before any
        // failable step so it stays hidden and sweepable even if the bind or the send fails below.
        if PopopxMeshRelayContactsStore().mark(contactId: contactId) {
            PopopxMeshLog.bridge.notice(
                "PopopxBlindRelay: relay contact marked contact=\(contactId, privacy: .public) connection=0 new=1 route=\(routeId, privacy: .public)"
            )
        }
        guard routes.bindContact(routeId: routeId, contactId: contactId) else {
            PopopxMeshLog.bridge.warning(
                "PopopxBlindRelay: hidden route bind contact failed route=\(routeId, privacy: .public) contact=\(contactId, privacy: .public)"
            )
            return .failure(.connectFailed)
        }
        beginWatch(contactId: contactId)
        let response: ChatResponse1
        do {
            response = try await chatSendCmd(
                .apiConnectPreparedContact(contactId: contactId, incognito: true, msg: .text(text)),
                bgTask: false
            )
        } catch {
            endWatch(contactId: contactId)
            PopopxMeshLog.bridge.warning(
                "PopopxBlindRelay: prepared connect failed route=\(routeId, privacy: .public) contact=\(contactId, privacy: .public) reason=\(String(describing: error), privacy: .public)"
            )
            return .failure(.sendFailed)
        }
        guard case let .startedConnectionToContact(_, contact) = response,
              contact.contactId == contactId else {
            endWatch(contactId: contactId)
            PopopxMeshLog.bridge.warning(
                "PopopxBlindRelay: prepared connect unexpected route=\(routeId, privacy: .public) contact=\(contactId, privacy: .public) response=\(response.responseType, privacy: .public)"
            )
            return .failure(.connectFailed)
        }
        let connectionId = contact.activeConn?.connId
        if let connectionId, !routes.bindConnection(routeId: routeId, connectionId: connectionId) {
            PopopxMeshLog.bridge.warning(
                "PopopxBlindRelay: hidden route bind connection failed route=\(routeId, privacy: .public) connection=\(connectionId, privacy: .public)"
            )
        }
        // The transport contact and its pending connection are relay objects for as long as they
        // exist: the durable marks outlive the route tombstone, so a delete that loses its fence
        // (timeout) can never bring either row back into a list.
        if let connectionId {
            PopopxMeshRelayConnectionsStore().mark(connectionId: connectionId)
            _ = routes.hideConnection(connectionId: connectionId)
        }
        // The core accepted the send and the connection is live: settle the watch now. The sent
        // echo for a hidden contact is cleaned up locally and never reports a `.sndSent` status.
        noteSendCommitted(contactId: contactId)
        let outcome = await waitForTerminalStatus(contactId: contactId, timeout: timeout)
        endWatch(contactId: contactId)
        switch outcome {
        case .acked:
            PopopxMeshLog.bridge.notice(
                "PopopxBlindRelay: silent delivery acked route=\(routeId, privacy: .public) contact=\(contactId, privacy: .public) connection=\(connectionId ?? 0, privacy: .public)"
            )
            return .success(PopopxBlindRelayDelivery(
                contactId: contactId,
                connectionId: connectionId,
                temporary: true,
                sentItemIds: []
            ))
        case .failed:
            PopopxMeshLog.bridge.warning(
                "PopopxBlindRelay: silent delivery failed route=\(routeId, privacy: .public) contact=\(contactId, privacy: .public)"
            )
            return .failure(.sendFailed)
        case .timedOut:
            PopopxMeshLog.bridge.warning(
                "PopopxBlindRelay: silent delivery timed out route=\(routeId, privacy: .public) contact=\(contactId, privacy: .public)"
            )
            return .failure(.sendTimedOut)
        }
    }

    private func sendDirectly(
        _ text: String,
        contact: Contact,
        routeId: String
    ) async -> Result<PopopxBlindRelayDelivery, PopopxBlindRelaySilentError> {
        // The contact a return-link send resolves to is an anonymous relay leg: mark it before the
        // send so a failed delivery can never leave the row visible. An established friend chat is
        // never marked.
        if !PopopxMeshBridgeProductionDelivery.skipRelayMarkForEstablishedFriend(contact: contact, trigger: "send_directly"),
           PopopxMeshRelayContactsStore().mark(contactId: contact.contactId) {
            PopopxMeshLog.bridge.notice(
                "PopopxBlindRelay: relay contact marked contact=\(contact.contactId, privacy: .public) connection=\(contact.activeConn?.connId ?? 0, privacy: .public) new=1 route=\(routeId, privacy: .public)"
            )
        }
        guard let outcome = await PopopxRelayDirectSend.sendText(
            text,
            contactId: contact.contactId,
            logPrefix: "PopopxBlindRelay"
        ) else {
            PopopxMeshLog.bridge.warning(
                "PopopxBlindRelay: direct send failed route=\(routeId, privacy: .public) contact=\(contact.contactId, privacy: .public)"
            )
            return .failure(.sendFailed)
        }
        let itemIds = outcome.sentItemIds
        _ = await PopopxMeshBridgeProductionDelivery.deleteInternalItems(
            contactId: contact.contactId,
            itemIds: itemIds
        )
        PopopxMeshLog.bridge.notice(
            "PopopxBlindRelay: direct send delivered route=\(routeId, privacy: .public) contact=\(contact.contactId, privacy: .public) items=\(itemIds.count, privacy: .public)"
        )
        return .success(PopopxBlindRelayDelivery(
            contactId: contact.contactId,
            connectionId: contact.activeConn?.connId,
            temporary: false,
            sentItemIds: itemIds
        ))
    }

    private func discardMintedConnection(_ connectionId: Int64, routeId: String) async {
        PopopxMeshRelayConnectionsStore().mark(connectionId: connectionId)
        _ = routes.hideConnection(connectionId: connectionId)
        do {
            try await apiDeleteChat(type: .contactConnection, id: connectionId, chatDeleteMode: .full(notify: false))
        } catch {
            if !isConnectionAlreadyGone(error) {
                PopopxMeshLog.bridge.warning(
                    "PopopxBlindRelay: minted connection delete failed route=\(routeId, privacy: .public) connection=\(connectionId, privacy: .public) reason=\(String(describing: error), privacy: .public)"
                )
            }
        }
        await MainActor.run { ChatModel.shared.removeChat(":\(connectionId)") }
    }

    // MARK: Status watch

    private func beginWatch(contactId: Int64) {
        lock.lock()
        watchItems[contactId] = []
        ackedContacts.remove(contactId)
        failedContacts.remove(contactId)
        lock.unlock()
    }

    private func endWatch(contactId: Int64) {
        lock.lock()
        watchItems.removeValue(forKey: contactId)
        ackedContacts.remove(contactId)
        failedContacts.remove(contactId)
        lock.unlock()
    }

    private func waitForTerminalStatus(contactId: Int64, timeout: TimeInterval) async -> WatchOutcome {
        let deadline = Date().addingTimeInterval(timeout)
        while true {
            lock.lock()
            let failed = failedContacts.contains(contactId)
            let acked = ackedContacts.contains(contactId)
            let watching = watchItems[contactId] != nil
            lock.unlock()
            if failed { return .failed }
            if acked { return .acked }
            // The route was torn down underneath the wait (host stop / sweep): stop waiting.
            if !watching { return .failed }
            if Task.isCancelled || Date() >= deadline { return .timedOut }
            try? await Task.sleep(nanoseconds: UInt64(pollInterval * 1_000_000_000))
        }
    }
}

// MARK: - Duplicate inbound copy filter

/// `ChatModel.updateChats` runs on several actors and on the app's start path, so the hook it calls is
/// deliberately nonisolated and hands the work to the main actor itself.
func popopxRefreshDuplicateInboundFilter() {
    Task { await PopopxDuplicateInboundFilter.shared.refresh() }
}

/// The redundant copies of a mesh-routed reply are dropped where they arrive (`.newChatItems`), but a
/// row stored before that gate exists keeps rendering: nothing revisits a database row once it is in,
/// which is how the same reply ended up in `QA-AND2` and in the duplicate contact at once. This publishes
/// the same ledger criterion to the places rows are shown, so the timeline, the chat-list preview and the
/// banner hide a copy that belongs to another contact whether or not the cleanup delete ever lands.
@MainActor
final class PopopxDuplicateInboundFilter: ObservableObject {
    static let shared = PopopxDuplicateInboundFilter()

    /// normalized shared message id -> the chat the ledgers say renders that row
    @Published private(set) var owners: [String: Int64] = [:]

    private init() {}

    func publish(_ owners: [String: Int64]) {
        if owners != self.owners { self.owners = owners }
    }

    /// Rebuilds the map for the rows that render without a chat being opened: the chat list on start,
    /// where an unswept copy would sit in the preview until the user scrolls into one of the chats.
    func refresh() async {
        let snapshot = await popopxSyntheticInboxSnapshot()
        let live = await MainActor.run { popopxDirectContactIds() }
        publish(
            popopxDuplicateOwners(
                snapshot.entries,
                resolveOwner: popopxLedgerOwnerResolver(resolved: snapshot.resolved, liveContactIds: live)
            )
        )
        // F5: heal stale relay marks on established friend chats before the sibling sweep, so a real
        // conversation hidden by an earlier build's mark reappears on the next list paint.
        PopopxMeshBridgeProductionDelivery.reconcileRelayContactMarks()
        // A carrier's co-born request siblings reach `ChatModel` only after the carrier was already
        // attributed (the immediate sweep finds no relay chat yet); re-run it here, where the new
        // rows are finally in the list, and repaint when a sibling was marked.
        PopopxMeshBridgeProductionDelivery.hideCoBornRelaySiblings()
        PopopxMeshLog.route.info(
            "🧹 owner map refreshed keys=\(self.owners.count, privacy: .public) ledger=\(snapshot.entries.count, privacy: .public) live=\(live.count, privacy: .public)"
        )
    }

    /// Adds one journalled row to the map without re-reading the ledgers, so a reply that arrives while
    /// the user is in the other conversation is already suppressed there when the list repaints.
    /// `also` carries the second key a bridge-uplifted row can be recognised by (wire id vs router id).
    func note(owner: Int64, messageId: String, also: String? = nil) {
        let keys = [messageId, also ?? ""]
            .map { PopopxMeshSyntheticInboxStore.key($0) }
            .filter { !$0.isEmpty }
        guard !keys.isEmpty else { return }
        var next = owners
        for key in keys where next[key] != owner { next[key] = owner }
        guard next != owners else { return }
        owners = next
    }

    func hides(_ chatInfo: ChatInfo, _ item: ChatItem) -> Bool {
        guard chatInfo.chatType == .direct, !item.chatDir.sent else { return false }
        let key = PopopxMeshSyntheticInboxStore.key(item.meta.itemSharedMsgId ?? "")
        guard !key.isEmpty, let owner = owners[key], owner != chatInfo.apiId else { return false }
        return true
    }
}

/// The contact ids the user currently has a direct chat with.
@MainActor
private func popopxDirectContactIds() -> Set<Int64> {
    var ids: Set<Int64> = []
    for chat in ChatModel.shared.chats {
        guard case let .direct(contact) = chat.chatInfo else { continue }
        ids.insert(contact.contactId)
    }
    return ids
}

/// One direct chat's facts for the bridge-sender rebind decision, read on the main actor.
private struct PopopxBridgeFriendChatFact: Sendable {
    let contactId: Int64
    let isActiveFriend: Bool
    let displayName: String
    let alternativeNames: [String]
    let linkMeshFingerprints: [String]
}

/// F7: re-points a stale `mesh_fp` mapping before a `PPXBRG1:` carrier is routed. An identity
/// beacon takeover can move a friend's mesh key onto a random-name duplicate contact row; left
/// as-is, the carrier lands in yet another split chat instead of the friend's main conversation.
/// The key is re-bound to the active friend chat that owns this sender (same nickname, invite
/// `mesh_fp`, or the chat that first received the sender's bridged messages).
private func popopxRebindStaleBridgeSender(senderMeshPublicKeyHex rawHex: String) async {
    let trimmed = rawHex.trimmingCharacters(in: .whitespacesAndNewlines)
    guard let senderHex = IdentityMappingStore.canonicalMeshPublicKeyHex(trimmed) else { return }
    let store = IdentityMappingStore.shared
    let currentMapping = await store.mapping(forMeshPublicKeyHex: senderHex)
    let currentContactId: Int64?
    if let mapped = currentMapping?.contactId {
        currentContactId = mapped
    } else {
        currentContactId = await store.resolveContactId(forMeshPublicKeyHex: senderHex)
    }
    let facts = await MainActor.run { () -> [PopopxBridgeFriendChatFact] in
        var facts: [PopopxBridgeFriendChatFact] = []
        for chat in ChatModel.shared.chats {
            guard case let .direct(contact) = chat.chatInfo else { continue }
            let contactId = contact.contactId
            let excluded = PopopxMeshRelayContactsStore().isRelayContact(contactId)
                || PopopxBlindRelayHiddenRoutes.shared.hides(contactId: contactId)
                || PopopxMeshBridgeIncomingChats.shared.isBridgeIncoming(contactId)
                || PopopxHardwareContactDirectory.contains(contactId)
            let isActiveFriend = contact.active && contact.ready && !contact.chatDeleted && !excluded
            var linkFingerprints: [String] = []
            for link in [contact.contactLink, contact.profile.contactLink].compactMap({ $0 }) {
                if let fp = PopopxInviteMeshFingerprint.extract(from: link).meshFingerprintHex {
                    linkFingerprints.append(fp)
                }
            }
            facts.append(PopopxBridgeFriendChatFact(
                contactId: contactId,
                isActiveFriend: isActiveFriend,
                displayName: chat.chatInfo.localDisplayName,
                alternativeNames: [
                    contact.profile.displayName,
                    contact.fullName,
                    contact.profile.localAlias,
                    contact.displayName,
                ],
                linkMeshFingerprints: linkFingerprints
            ))
        }
        return facts
    }
    let history = (try? PopopxMeshSyntheticInboxStore().messages()) ?? []
    let historyTarget = PopopxMeshBridgeFriendRebind.earliestBridgeTargetContactId(
        senderMeshPublicKeyHex: senderHex,
        messages: history
    )
    var candidates: [PopopxMeshBridgeFriendCandidate] = []
    for fact in facts {
        let keyHexes = await store.meshPublicKeyHexes(forContactId: fact.contactId)
        let fingerprints = await store.fingerprintBindings(forContactId: fact.contactId)
            .map(\.meshFingerprintHex)
        candidates.append(PopopxMeshBridgeFriendCandidate(
            contactId: fact.contactId,
            isActiveFriend: fact.isActiveFriend,
            displayName: fact.displayName,
            alternativeNames: fact.alternativeNames,
            meshPublicKeyHexes: keyHexes,
            meshFingerprints: fingerprints,
            linkMeshFingerprints: fact.linkMeshFingerprints,
            wasBridgeTarget: fact.contactId == historyTarget
        ))
    }
    let decision = PopopxMeshBridgeFriendRebind.decide(
        senderMeshPublicKeyHex: senderHex,
        currentContactId: currentContactId,
        nickname: currentMapping?.nickname,
        candidates: candidates
    )
    guard case let .rebind(from, to) = decision else { return }
    let fingerprint = PopopxMeshIdentityExchange.fingerprintHex(forMeshPublicKeyHex: senderHex)
    let fromLabel = from.map(String.init) ?? "none"
    do {
        _ = try await store.bind(
            contactId: to,
            meshPublicKeyHex: senderHex,
            nickname: currentMapping?.nickname,
            meshFingerprintHex: fingerprint
        )
        PopopxMeshLog.bridge.notice(
            "PPXBRG1: mesh_fp rebound key=\(senderHex.prefix(8), privacy: .public) from=\(fromLabel, privacy: .public) to=\(to, privacy: .public) bound=1"
        )
    } catch {
        PopopxMeshLog.bridge.warning(
            "PPXBRG1: mesh_fp rebound key=\(senderHex.prefix(8), privacy: .public) from=\(fromLabel, privacy: .public) to=\(to, privacy: .public) bound=0 error=\(String(describing: error), privacy: .public)"
        )
    }
}

/// The app's owner rule: what the ledger says, limited to the chats the user still has.
///
/// An entry whose chat was deleted suppresses nothing, because after that deletion the duplicate contact
/// holds the only rendering the message has left.
private func popopxLedgerOwnerResolver(
    resolved: [String: Int64],
    liveContactIds: Set<Int64>
) -> (PopopxMeshSyntheticInboxMessage) -> Int64? {
    { entry in
        guard let owner = PopopxMeshSyntheticInboxReconciler.owner(
            of: entry,
            resolveSenderContactId: { resolved[$0] }
        ) else { return nil }
        return liveContactIds.contains(owner) ? owner : nil
    }
}

/// The same rule for one message, on the inbound path, where reading every ledger entry and resolving
/// every sender key per message would cost more than the message itself. Only an entry written before
/// `targetContactId` existed needs the binding, so the lookup is bounded to those.
private func popopxLedgerOwnerResolver(
    messageId: String,
    syntheticStore: PopopxMeshSyntheticInboxStore,
    reverseStore: PopopxMeshReverseInboxStore
) async -> (PopopxMeshSyntheticInboxMessage) -> Int64? {
    let entries = [
        syntheticStore.message(matchingId: messageId),
        reverseStore.message(matchingId: messageId).map(PopopxMeshSyntheticInboxMessage.init)
    ].compactMap { $0 }
    var resolved: [String: Int64] = [:]
    for entry in entries where entry.targetContactId == nil {
        guard let hex = entry.senderMeshPublicKeyHex, resolved[hex] == nil else { continue }
        if let contactId = await IdentityMappingStore.shared.resolveContactId(forMeshPublicKeyHex: hex) {
            resolved[hex] = contactId
        }
    }
    let live = await MainActor.run { popopxDirectContactIds() }
    return popopxLedgerOwnerResolver(resolved: resolved, liveContactIds: live)
}

/// The published map form of the owner rule: normalized shared message id -> the chat that renders the row.
private func popopxDuplicateOwners(
    _ entries: [PopopxMeshSyntheticInboxMessage],
    resolveOwner: (PopopxMeshSyntheticInboxMessage) -> Int64?
) -> [String: Int64] {
    var owners: [String: Int64] = [:]
    for entry in entries {
        let keys = [entry.messageId, entry.sharedMsgId ?? ""]
            .map { PopopxMeshSyntheticInboxStore.key($0) }
            .filter { !$0.isEmpty }
        guard !keys.isEmpty, let owner = resolveOwner(entry) else { continue }
        for key in keys { owners[key] = owner }
    }
    return owners
}

private struct PopopxSyntheticInboxSnapshot: Sendable {
    let reverseStore: PopopxMeshReverseInboxStore
    let bridgeStore: PopopxMeshSyntheticInboxStore
    let reverseMessages: [PopopxMeshReverseReceivedMessage]
    let bridgeMessages: [PopopxMeshSyntheticInboxMessage]
    /// mesh public key hex -> contact bound to it, for the legacy entries that predate `targetContactId`
    let resolved: [String: Int64]

    var entries: [PopopxMeshSyntheticInboxMessage] {
        reverseMessages.map(PopopxMeshSyntheticInboxMessage.init) + bridgeMessages
    }
}

/// Reads both ledgers and resolves the sender keys they need, once, so the reload overlay and the
/// duplicate sweep never disagree by reading two different versions of the same file.
private func popopxSyntheticInboxSnapshot() async -> PopopxSyntheticInboxSnapshot {
    let reverseStore = PopopxMeshReverseInboxStore()
    let bridgeStore = PopopxMeshSyntheticInboxStore()
    let reverseMessages = (try? reverseStore.messages()) ?? []
    let bridgeMessages = (try? bridgeStore.messages()) ?? []
    var resolved: [String: Int64] = [:]
    var attempted: Set<String> = []
    // `owner(of:)` consults the binding only when no target was recorded, so current entries cost nothing.
    for entry in reverseMessages.map(PopopxMeshSyntheticInboxMessage.init) + bridgeMessages
    where entry.targetContactId == nil {
        guard let hex = entry.senderMeshPublicKeyHex, attempted.insert(hex).inserted else { continue }
        if let contactId = await IdentityMappingStore.shared.resolveContactId(forMeshPublicKeyHex: hex) {
            resolved[hex] = contactId
        }
    }
    return PopopxSyntheticInboxSnapshot(
        reverseStore: reverseStore,
        bridgeStore: bridgeStore,
        reverseMessages: reverseMessages,
        bridgeMessages: bridgeMessages,
        resolved: resolved
    )
}

func normalizedSharedMessageId(_ messageId: String?) -> String? {
    let key = PopopxMeshSyntheticInboxStore.key(messageId ?? "")
    return key.isEmpty ? nil : key
}

/// Records that the user has seen the persisted synthetic entry behind a displayed row, so a main
/// SMP copy superseding it later keeps the read state instead of landing as unread.
func popopxMarkSyntheticInboxRead(sharedMessageId: String) async {
    let key = PopopxMeshSyntheticInboxStore.key(sharedMessageId)
    guard !key.isEmpty else { return }
    _ = try? PopopxMeshReverseInboxStore().setRead(matchingId: key, read: true)
    _ = try? PopopxMeshSyntheticInboxStore().setRead(matchingId: key, read: true)
}

/// Marks every synthetic ledger entry owned by `contactId` as read (the chat was marked read as a
/// whole, e.g. from the chat list without opening it).
func popopxMarkSyntheticInboxRead(contactId: Int64) async {
    let snapshot = await popopxSyntheticInboxSnapshot()
    let live = await MainActor.run { popopxDirectContactIds() }
    let resolveOwner = popopxLedgerOwnerResolver(resolved: snapshot.resolved, liveContactIds: live)
    for entry in snapshot.entries where resolveOwner(entry) == contactId && !entry.read {
        _ = try? snapshot.reverseStore.setRead(matchingId: entry.messageId, read: true)
        _ = try? snapshot.bridgeStore.setRead(matchingId: entry.messageId, read: true)
    }
}

struct PopopxDirectChatReload {
    /// synthetic rows the ledgers still owe this chat
    var restored: [ChatItem] = []
    /// rows this chat loaded that another contact's ledger owns: hidden from the timeline here, and
    /// deleted so the list preview and the unread badge follow
    var duplicates: [ChatItem] = []
    /// the owner map to publish for the preview and notification gates
    var ledgerOwners: [String: Int64] = [:]
}

/// Rebuilds synthetic rows persisted in the reverse/synthetic inbox ledgers for `contactId` whose
/// shared message id is not present in the loaded main-database items, and reports the loaded rows that
/// those ledgers assign to a different contact. Called after a `.initial` or `.around` reload replaces
/// the in-memory timeline.
func popopxReloadSyntheticInbox(
    contactId: Int64,
    existingItems: [ChatItem]
) async -> PopopxDirectChatReload {
    let snapshot = await popopxSyntheticInboxSnapshot()
    let existingSet = Set(existingItems.compactMap { normalizedSharedMessageId($0.meta.itemSharedMsgId) })
    let live = await MainActor.run { popopxDirectContactIds() }
    let resolveOwner = popopxLedgerOwnerResolver(resolved: snapshot.resolved, liveContactIds: live)
    let owners = popopxDuplicateOwners(snapshot.entries, resolveOwner: resolveOwner)
    let copies = PopopxMeshSyntheticInboxReconciler.crossContactCopies(
        messages: snapshot.entries,
        contactId: contactId,
        resolveOwner: resolveOwner,
        loadedSharedMessageIds: existingSet
    )
    let duplicates: [ChatItem] = copies.isEmpty ? [] : existingItems.filter { item in
        guard let key = normalizedSharedMessageId(item.meta.itemSharedMsgId) else { return false }
        return copies.contains(key)
    }
    // A copy loaded from the main database takes over from the ledger entry with the same shared id,
    // but only in the chat that originally owned the synthetic row. A main copy landing in a
    // duplicate contact must not delete the original chat's bubble or ledger entry.
    for message in snapshot.reverseMessages {
        let keys = [message.messageId, message.sharedMsgId ?? ""].compactMap { normalizedSharedMessageId($0) }
        guard keys.contains(where: { existingSet.contains($0) }),
              resolveOwner(PopopxMeshSyntheticInboxMessage(message)) == contactId
        else { continue }
        _ = try? snapshot.reverseStore.remove(messageId: message.messageId)
    }
    for message in snapshot.bridgeMessages {
        let keys = [message.messageId, message.sharedMsgId ?? ""].compactMap { normalizedSharedMessageId($0) }
        guard keys.contains(where: { existingSet.contains($0) }),
              resolveOwner(message) == contactId
        else { continue }
        _ = try? snapshot.bridgeStore.remove(messageId: message.messageId)
    }
    let pending = PopopxMeshSyntheticInboxReconciler.pendingRestore(
        messages: snapshot.entries,
        contactId: contactId,
        resolveSenderContactId: { snapshot.resolved[$0] },
        existingSharedMessageIds: existingSet
    )
    // Opening the chat renders every pending synthetic row as read (the timeline shows no unread
    // badge for them), so record it in the ledger: a main SMP copy superseding the entry later must
    // not land as a fresh unread message.
    for entry in pending {
        _ = try? snapshot.reverseStore.setRead(matchingId: entry.messageId, read: true)
        _ = try? snapshot.bridgeStore.setRead(matchingId: entry.messageId, read: true)
    }
    let restored = pending.map { popopxSyntheticInboxRow($0) }
    return PopopxDirectChatReload(restored: restored, duplicates: duplicates, ledgerOwners: owners)
}

/// Inserts restored synthetic rows into a newest-first timeline at their timestamp position,
/// skipping ids and shared message ids already present.
func popopxMergeRestoredChatItems(_ restored: [ChatItem], into reversedItems: [ChatItem]) -> [ChatItem] {
    guard !restored.isEmpty else { return reversedItems }
    var merged = reversedItems
    var existingIds = Set(merged.map(\.id))
    var existingSharedIds = Set(merged.compactMap { normalizedSharedMessageId($0.meta.itemSharedMsgId) })
    for item in restored.sorted(by: { $0.meta.itemTs < $1.meta.itemTs }) {
        let sharedKey = normalizedSharedMessageId(item.meta.itemSharedMsgId)
        guard !existingIds.contains(item.id) else { continue }
        if let sharedKey, existingSharedIds.contains(sharedKey) { continue }
        let index = merged.firstIndex(where: { $0.meta.itemTs <= item.meta.itemTs }) ?? merged.count
        merged.insert(item, at: index)
        existingIds.insert(item.id)
        if let sharedKey { existingSharedIds.insert(sharedKey) }
    }
    return merged
}

/// The row a synthetic inbox ledger entry renders as, shared by the timeline reload and the list
/// preview overlay so both show the same bubble.
private func popopxSyntheticInboxRow(_ entry: PopopxMeshSyntheticInboxMessage) -> ChatItem {
    let createdAt = Date(timeIntervalSince1970: Double(entry.receivedAtMs) / 1_000)
    var meta = CIMeta.getSample(
        entry.localItemId,
        createdAt,
        entry.text,
        .rcvRead,
        deletable: false,
        editable: false
    )
    meta.itemSharedMsgId = entry.messageId
    return ChatItem(
        chatDir: .directRcv,
        meta: meta,
        content: .rcvMsgContent(msgContent: .text(entry.text))
    )
}

// MARK: - Synthetic list previews

/// `ChatModel.updateChats` rebuilds every list row from the core store, which has no rows for the
/// synthetic ledgers (offline replies and unsettled optimistic sends). After a cold restart the
/// row therefore showed the last core row — its text and its clock — until the chat was opened.
/// Recompute the newest ledger row that is newer than the core preview row and overlay it.
func popopxApplySyntheticListPreviews() {
    Task { @MainActor in
        let snapshot = await popopxSyntheticInboxSnapshot()
        let nowMs = Int64(Date().timeIntervalSince1970 * 1_000)
        let optimistic = (try? PopopxMeshRuntime.shared.optimisticOutbox.entries(nowMs: nowMs)) ?? []
        let previews = popopxSyntheticListPreviews(
            chats: ChatModel.shared.chats,
            syntheticMessages: snapshot.entries,
            resolveSenderContactId: { snapshot.resolved[$0] },
            optimisticEntries: optimistic
        )
        ChatModel.shared.applySyntheticListPreviews(previews)
    }
}

/// Per direct chat, the newest synthetic ledger row (inbound reply or unsettled optimistic send)
/// when its timestamp is newer than the core preview row's (`max(coreLastTs, syntheticLastTs)`).
/// A chat whose newest ledger row is older or equal keeps its core preview.
func popopxSyntheticListPreviews(
    chats: [Chat],
    syntheticMessages: [PopopxMeshSyntheticInboxMessage],
    resolveSenderContactId: (String) -> Int64?,
    optimisticEntries: [PopopxMeshOptimisticEntry]
) -> [ChatId: ChatItem] {
    var previews: [ChatId: ChatItem] = [:]
    for chat in chats {
        guard case let .direct(contact) = chat.chatInfo else { continue }
        let existing = Set(chat.chatItems.compactMap { normalizedSharedMessageId($0.meta.itemSharedMsgId) })
        var winnerTs = chat.chatItems.last?.meta.itemTs ?? chat.chatInfo.chatTs
        var winner: ChatItem?
        let pendingInbound = PopopxMeshSyntheticInboxReconciler.pendingRestore(
            messages: syntheticMessages,
            contactId: contact.contactId,
            resolveSenderContactId: resolveSenderContactId,
            existingSharedMessageIds: existing
        )
        if let entry = pendingInbound.last {
            let ts = Date(timeIntervalSince1970: Double(entry.receivedAtMs) / 1_000)
            if ts > winnerTs {
                winnerTs = ts
                winner = popopxSyntheticInboxRow(entry)
            }
        }
        let pendingOutbound = PopopxMeshOptimisticOutboxReconciler.pendingRestore(
            entries: optimisticEntries,
            contactId: contact.contactId,
            existingSharedMessageIds: existing
        )
        if let entry = pendingOutbound.last {
            let ts = Date(timeIntervalSince1970: Double(entry.createdAtMs) / 1_000)
            if ts > winnerTs {
                winnerTs = ts
                winner = PopopxOptimisticOutbound.restoredItem(entry)
            }
        }
        if let winner { previews[chat.chatInfo.id] = winner }
    }
    return previews
}

// MARK: - Bridge-incoming standalone chats

/// The synthetic contact id behind a bridge-incoming chat id (`"@<id>"`), or nil for any other chat.
func popopxBridgeIncomingContactId(fromChatId chatId: ChatId) -> Int64? {
    guard chatId.hasPrefix("@"),
          let contactId = Int64(chatId.dropFirst()),
          PopopxMeshBridgeIncomingChats.shared.isBridgeIncoming(contactId)
    else { return nil }
    return contactId
}

/// `ChatModel.updateChats` rebuilds the chat list from the core store, which has no rows for
/// synthetic contacts; re-add them after the rebuild, like the duplicate-copy owner map.
func popopxReattachBridgeIncomingChats() {
    Task { @MainActor in await PopopxBridgeIncomingChatStore.shared.reattach() }
}

/// Memory-only registry behind the standalone bridge-incoming chats: which synthetic contact each
/// authenticated bridge sender key owns, the rows those chats sent (the core store has no contact to
/// persist them against), and the double-tick advance when the far end's receipt comes back. The
/// synthetic ledger stays the persistence for inbound rows; `reattach` rebuilds this registry from it.
@MainActor
final class PopopxBridgeIncomingChatStore {
    static let shared = PopopxBridgeIncomingChatStore()

    private var displayNames: [Int64: String] = [:]
    private var sentByContact: [Int64: [ChatItem]] = [:]
    private var restoredFromLedger = false

    private init() {}

    /// Registers the sender key and returns the chat for it, creating the synthetic direct chat on
    /// first sight. Returns nil when the sender key cannot own a synthetic chat id.
    func ensureChat(senderMeshPublicKeyHex rawHex: String) -> ChatInfo? {
        guard let contactId = PopopxMeshBridgeIncomingChats.shared.register(
            senderMeshPublicKeyHex: rawHex
        ) else { return nil }
        let hex = rawHex.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let displayName = displayNames[contactId] ?? String(hex.prefix(8))
        displayNames[contactId] = displayName
        if let chat = ChatModel.shared.getContactChat(contactId) {
            return chat.chatInfo
        }
        let contact = Contact.popopxBridgeIncoming(contactId: contactId, displayName: displayName)
        let chatInfo = ChatInfo.direct(contact: contact)
        ChatModel.shared.addChat(Chat(chatInfo: chatInfo, chatItems: []))
        PopopxMeshLog.bridge.notice(
            "PPXBRG1: bridge_incoming_chat_created contact=\(contactId, privacy: .public) sender=\(hex.prefix(8), privacy: .public)"
        )
        return chatInfo
    }

    /// Re-adds the synthetic chats a `ChatModel.updateChats` rebuild dropped. The first call in a
    /// process also rebuilds the registry, the relayed-id set and the sent replies from the synthetic
    /// ledger, so a cold launch shows the chat, its provenance and its outbound bubbles again.
    func reattach() async {
        if !restoredFromLedger {
            restoredFromLedger = true
            let snapshot = await popopxSyntheticInboxSnapshot()
            let plan = PopopxMeshBridgeIncomingChatRestore.plan(messages: snapshot.entries)
            var names = displayNames
            for contact in plan.contacts {
                _ = PopopxMeshBridgeIncomingChats.shared.register(
                    senderMeshPublicKeyHex: contact.senderMeshPublicKeyHex
                )
                if names[contact.contactId] == nil {
                    names[contact.contactId] = String(contact.senderMeshPublicKeyHex.prefix(8))
                }
                for entry in contact.inbound {
                    PopopxBridgeRelaySource.shared.mark(messageId: entry.messageId)
                }
                var items = sentByContact[contact.contactId] ?? []
                var ids = Set(items.map(\.id))
                var sharedKeys = Set(items.compactMap { normalizedSharedMessageId($0.meta.itemSharedMsgId) })
                for entry in contact.outbound {
                    let key = PopopxMeshSyntheticInboxStore.key(entry.messageId)
                    guard !key.isEmpty, !ids.contains(entry.localItemId), !sharedKeys.contains(key) else { continue }
                    items.append(Self.sentItem(entry))
                    ids.insert(entry.localItemId)
                    sharedKeys.insert(key)
                }
                sentByContact[contact.contactId] = items
            }
            displayNames = names
        }
        for (contactId, displayName) in displayNames.sorted(by: { $0.key < $1.key })
        where ChatModel.shared.getContactChat(contactId) == nil {
            let contact = Contact.popopxBridgeIncoming(contactId: contactId, displayName: displayName)
            ChatModel.shared.addChat(Chat(chatInfo: .direct(contact: contact), chatItems: []))
            PopopxMeshLog.bridge.notice(
                "PPXBRG1: bridge_incoming_chat_reattached contact=\(contactId, privacy: .public)"
            )
        }
    }

    private static func sentItem(_ entry: PopopxMeshSyntheticInboxMessage) -> ChatItem {
        let createdAt = Date(timeIntervalSince1970: Double(entry.receivedAtMs) / 1_000)
        let status: CIStatus = entry.outboundStatus == .delivered
            ? .sndRcvd(msgRcptStatus: .ok, sndProgress: .complete)
            : .sndSent(sndProgress: .complete)
        var meta = CIMeta.getSample(
            entry.localItemId,
            createdAt,
            entry.text,
            status,
            deletable: false,
            editable: false
        )
        meta.itemSharedMsgId = entry.messageId
        return ChatItem(
            chatDir: .directSnd,
            meta: meta,
            content: .sndMsgContent(msgContent: .text(entry.text))
        )
    }

    func appendSentItem(_ item: ChatItem, contactId: Int64) {
        var items = sentByContact[contactId] ?? []
        if !items.contains(where: { $0.id == item.id }) {
            items.append(item)
            sentByContact[contactId] = items
        }
        guard let hex = PopopxMeshBridgeIncomingChats.shared.senderHex(for: contactId),
              let messageId = item.meta.itemSharedMsgId,
              let entry = PopopxMeshSyntheticInboxMessage.outbound(
                  contactId: contactId,
                  senderMeshPublicKeyHex: hex,
                  localItemId: item.id,
                  messageId: messageId,
                  text: item.content.text,
                  sentAtMs: Int64(item.meta.itemTs.timeIntervalSince1970 * 1_000)
              )
        else {
            PopopxMeshLog.bridge.warning(
                "PPXBRG1: bridge_incoming_reply journal skipped contact=\(contactId, privacy: .public) reason=no_sender_key"
            )
            return
        }
        guard PopopxMeshSyntheticInboxJournal.journalled(entry, in: PopopxMeshSyntheticInboxStore()) else {
            PopopxMeshLog.bridge.warning(
                "PPXBRG1: bridge_incoming_reply journal failed contact=\(contactId, privacy: .public) msg_uuid=\(messageId.prefix(8), privacy: .public)"
            )
            return
        }
        PopopxMeshLog.bridge.notice(
            "PPXBRG1: bridge_incoming_reply persisted contact=\(contactId, privacy: .public) msg_uuid=\(messageId.prefix(8), privacy: .public) direction=outbound"
        )
    }

    func sentItems(for contactId: Int64) -> [ChatItem] {
        sentByContact[contactId] ?? []
    }

    /// Advances the relayed outbound row to the double tick when the far end's receipt arrives over
    /// either carrier (`PPXBRG1_ACK:` from the receiver, `PPXREV1_ACK:` for a relayed reply). The
    /// delivered state is written back to the synthetic ledger so a cold launch restores the double
    /// tick with the bubble.
    @discardableResult
    func markDelivered(messageId: String) -> Bool {
        let key = PopopxMeshSyntheticInboxStore.key(messageId)
        guard !key.isEmpty else { return false }
        var ledgerPersisted = false
        do {
            ledgerPersisted = try PopopxMeshSyntheticInboxStore()
                .setOutboundStatus(messageId: key, status: .delivered)
        } catch {
            PopopxMeshLog.bridge.warning(
                "PPXBRG1: bridge_incoming_reply status persist failed msg_uuid=\(key.prefix(8), privacy: .public)"
            )
        }
        for (contactId, items) in sentByContact {
            guard let index = items.firstIndex(where: {
                PopopxMeshSyntheticInboxStore.key($0.meta.itemSharedMsgId ?? "") == key
            }) else { continue }
            var item = items[index]
            if case .sndSent = item.meta.itemStatus {} else { return ledgerPersisted }
            item.meta.itemStatus = .sndRcvd(msgRcptStatus: .ok, sndProgress: .complete)
            sentByContact[contactId]?[index] = item
            if let chat = ChatModel.shared.getContactChat(contactId) {
                ChatModel.shared.updateChatItem(chat.chatInfo, item)
                if chat.chatItems.first?.id == item.id {
                    chat.chatItems = [item]
                }
            }
            PopopxMeshLog.bridge.notice(
                "PPXREV1_ACK: reverse_ack_ui_refresh target=\(contactId, privacy: .public) message=\(key.prefix(8), privacy: .public) status=delivered bridge_incoming=1 ledger=\(ledgerPersisted ? 1 : 0, privacy: .public)"
            )
            return true
        }
        if ledgerPersisted {
            PopopxMeshLog.bridge.notice(
                "PPXBRG1: bridge_incoming_reply status persisted msg_uuid=\(key.prefix(8), privacy: .public) status=delivered restored=false"
            )
        }
        return ledgerPersisted
    }
}

/// Published view of the relayed-id set so a bubble's provenance label appears the moment the row
/// is drawn and stays after a reload from the synthetic ledger.
@MainActor
final class PopopxBridgeRelaySource: ObservableObject {
    static let shared = PopopxBridgeRelaySource()

    @Published private(set) var relayedIds: Set<String> = PopopxMeshBridgeIncomingChats.shared.relayedMessageIds()

    private init() {}

    func mark(messageId: String) {
        let key = PopopxMeshSyntheticInboxStore.key(messageId)
        guard !key.isEmpty else { return }
        PopopxMeshBridgeIncomingChats.shared.markRelayed(messageId: key)
        if !relayedIds.contains(key) {
            relayedIds.insert(key)
        }
    }

    func isRelayed(messageId: String?) -> Bool {
        guard let raw = messageId else { return false }
        let key = PopopxMeshSyntheticInboxStore.key(raw)
        return !key.isEmpty && relayedIds.contains(key)
    }
}

/// Sends a text from a standalone bridge-incoming chat: the chat has no SMP connection of its own,
/// so the row is drawn locally and the reply rides the cached `reply_beacon` of the relay contact
/// that delivered the original carrier (see `PopopxMeshReverseHost.handleRemoteDirectReply`).
@MainActor
func popopxBridgeIncomingSendText(contactId: Int64, text: String) async -> [ChatItem]? {
    guard let chat = ChatModel.shared.getContactChat(contactId) else { return nil }
    let sentAt = Date()
    let sentAtMs = Int64(sentAt.timeIntervalSince1970 * 1_000)
    let messageId = PopopxOutboundMessage.newMessageId()
    let localItemId = PopopxMeshOptimisticEntry.localItemId(
        createdAtMs: sentAtMs,
        tail: Int.random(in: 0..<1_000)
    )
    var meta = CIMeta.getSample(
        localItemId,
        sentAt,
        text,
        .sndSent(sndProgress: .complete),
        deletable: false,
        editable: false
    )
    meta.itemSharedMsgId = messageId
    let item = ChatItem(
        chatDir: .directSnd,
        meta: meta,
        content: .sndMsgContent(msgContent: .text(text))
    )
    PopopxBridgeIncomingChatStore.shared.appendSentItem(item, contactId: contactId)
    ChatModel.shared.addChatItem(chat.chatInfo, item)
    PopopxMeshLog.bridge.notice(
        "PPXBRG1: bridge_incoming_reply contact=\(contactId, privacy: .public) msg_uuid=\(messageId.prefix(8), privacy: .public) relay_contact=\(PopopxMeshBridgeIncomingChats.shared.relayContact(for: contactId) ?? 0, privacy: .public) text_bytes=\(text.utf8.count, privacy: .public)"
    )
    Task {
        await PopopxMeshReverseHost.shared.handleRemoteDirectReply(
            contactId: contactId,
            text: text,
            messageId: messageId
        )
    }
    return [item]
}

/// Loads a standalone bridge-incoming chat: the core database has no rows for a synthetic contact,
/// so the timeline is rebuilt from the synthetic ledger (inbound rows) plus the in-memory sent rows.
@MainActor
func popopxLoadBridgeIncomingChat(syntheticId: Int64, im: ItemsModel) async {
    await PopopxBridgeIncomingChatStore.shared.reattach()
    if let hex = PopopxMeshBridgeIncomingChats.shared.senderHex(for: syntheticId) {
        _ = PopopxBridgeIncomingChatStore.shared.ensureChat(senderMeshPublicKeyHex: hex)
    }
    guard let chat = ChatModel.shared.getContactChat(syntheticId) else { return }
    let reload = await popopxReloadSyntheticInbox(contactId: syntheticId, existingItems: [])
    for item in reload.restored {
        if let sharedId = item.meta.itemSharedMsgId {
            PopopxBridgeRelaySource.shared.mark(messageId: sharedId)
        }
    }
    let sent = PopopxBridgeIncomingChatStore.shared.sentItems(for: syntheticId)
    let merged = popopxMergeRestoredChatItems(reload.restored + sent, into: [])
    im.reversedChatItems = merged
    PopopxDuplicateInboundFilter.shared.publish(reload.ledgerOwners)
    ChatModel.shared.updateChatInfo(chat.chatInfo)
    im.chatState.splits = []
    im.chatState.totalAfter = merged.count
    im.chatState.unreadTotal = 0
    im.chatState.unreadAfter = 0
    im.chatState.unreadAfterNewestLoaded = 0
    im.preloadState.clear()
    PopopxMeshLog.bridge.notice(
        "PPXBRG1: bridge_incoming_chat_loaded contact=\(syntheticId, privacy: .public) items=\(merged.count, privacy: .public)"
    )
}

// MARK: - Optimistic outbound send

/// An offline send used to be invisible: module 5 queued it and the bubble only appeared when a later
/// restore flushed it into the chat database, so the user pressed send, saw an empty conversation, and
/// pressed it again.
///
/// This helper writes the row on the main actor the instant the send is tapped — before routing is even
/// awaited — and records the same entry in module 5's optimistic outbox so a reload can still show it.
/// The row is keyed by the router's `messageId` in `itemSharedMsgId`, which is the one name both the
/// ledger and the real send agree on: `sendOverSMP` retires it exactly when the database row lands, so
/// the conversation holds one bubble that changes state instead of two that arrive late.
@MainActor
enum PopopxOptimisticOutbound {
    /// The single entry point a `.routeViaMesh` send should use instead of `router.send` directly.
    @discardableResult
    static func send(_ message: PopopxOutboundMessage) async -> PopopxRoutedMessage {
        present(message)
        let routed = await PopopxMeshRuntime.shared.router.send(message)
        settle(routed)
        return routed
    }

    /// Insert the bubble. Idempotent on the send id: a retry of the same message keeps the row already
    /// on screen instead of stacking a second one under a new id.
    private static func present(_ message: PopopxOutboundMessage) {
        guard let contactId = message.target.contactId,
              let chat = ChatModel.shared.getContactChat(contactId)
        else { return }
        let outbox = PopopxMeshRuntime.shared.optimisticOutbox
        guard !outbox.contains(messageId: message.messageId) else { return }
        let createdAtMs = Int64(message.sentAt.timeIntervalSince1970 * 1_000)
        let localItemId = PopopxMeshOptimisticEntry.localItemId(
            createdAtMs: createdAtMs,
            tail: Int.random(in: 0 ..< 1_000)
        )
        _ = try? outbox.append(
            PopopxMeshOptimisticEntry(
                messageId: message.messageId,
                contactId: contactId,
                text: message.text,
                localItemId: localItemId,
                createdAtMs: createdAtMs,
                updatedAtMs: Int64(Date().timeIntervalSince1970 * 1_000)
            ),
            nowMs: Int64(Date().timeIntervalSince1970 * 1_000)
        )
        var meta = CIMeta.getSample(
            localItemId,
            message.sentAt,
            message.text,
            .sndQueued,
            deletable: false,
            editable: false
        )
        meta.itemSharedMsgId = message.messageId
        ChatModel.shared.addChatItem(
            chat.chatInfo,
            ChatItem(
                chatDir: .directSnd,
                meta: meta,
                content: .sndMsgContent(msgContent: .text(message.text))
            )
        )
        PopopxMeshLog.route.notice(
            "🫧 optimistic send contact=\(contactId, privacy: .public) router_id=\(message.messageId.prefix(8), privacy: .public) item=\(localItemId, privacy: .public) chars=\(message.text.count, privacy: .public)"
        )
    }

    /// Move the row to the state the routing verdict actually left it in: a channel took it, or nothing
    /// ever will.
    private static func settle(_ routed: PopopxRoutedMessage) {
        switch routed.outcome {
        case .refusedUnboundStranger, .nothingToReroute:
            retire(messageId: routed.messageId, contactId: routed.target.contactId)
        case .queuedOffline, .meshBridgeUplifted, .smpUnacknowledgedNoMesh:
            // Nothing has carried it yet, which is what the clock row already says. A bridge uplink
            // also waits here until the relay's `bridged_ack` confirms the handoff over the event hub.
            break
        case .meshSent, .smpUnacknowledgedMeshParallel:
            applyRouterPhase(messageId: routed.messageId, phase: .sent)
        case .smpAcknowledged:
            // `sendOverSMP` replaced the row with the database one as it was written.
            break
        case .duplicate:
            // The first send of this id owns the bubble; a second must not touch it.
            break
        }
    }

    /// The router moved the ledger entry forward (direct Bluetooth send, accepted `bridged_ack`, a
    /// `BLE_ACK` or a relayed end-to-end receipt). Repaint the matching optimistic row in place.
    @MainActor
    static func applyRouterPhase(messageId: String, phase: PopopxMeshOptimisticPhase) {
        let nowMs = Int64(Date().timeIntervalSince1970 * 1_000)
        let key = PopopxMeshSyntheticInboxStore.key(messageId)
        guard let entry = (try? PopopxMeshRuntime.shared.optimisticOutbox.entries(nowMs: nowMs))?
            .first(where: { $0.messageKey == key })
        else { return }
        apply(phase: phase, messageId: messageId, contactId: entry.contactId)
    }

    private static func apply(
        phase: PopopxMeshOptimisticPhase,
        messageId: String,
        contactId: Int64?
    ) {
        guard let contactId, let chat = ChatModel.shared.getContactChat(contactId) else { return }
        let m = ChatModel.shared
        let status = status(for: phase)
        var changed = false
        for item in carriedRows(messageId: messageId, in: m.im.reversedChatItems)
        where item.meta.itemStatus != status {
            var updated = item
            updated.meta.itemStatus = status
            // `updateChatItem` rather than `upsertChatItem` on purpose — the row already exists under
            // the same negative id, and upserting would feed the paired-desktop mirror a row that has
            // no database backing and disappears locally as soon as the real send is written.
            m.updateChatItem(chat.chatInfo, updated)
            changed = true
        }
        if changed {
            PopopxMeshLog.route.notice(
                "🫧 optimistic phase router_id=\(messageId.prefix(8), privacy: .public) phase=\(phase.rawValue, privacy: .public) contact=\(contactId, privacy: .public)"
            )
        }
    }

    private nonisolated static func status(for phase: PopopxMeshOptimisticPhase) -> CIStatus {
        switch phase {
        case .queued: return .sndQueued
        case .sent: return .sndSent(sndProgress: .complete)
        case .delivered: return .sndRcvd(msgRcptStatus: .ok, sndProgress: .complete)
        }
    }

    private static func retire(messageId: String, contactId: Int64?) {
        _ = try? PopopxMeshRuntime.shared.optimisticOutbox.remove(messageId: messageId)
        guard let contactId, let chat = ChatModel.shared.getContactChat(contactId) else { return }
        let m = ChatModel.shared
        for item in carriedRows(messageId: messageId, in: m.im.reversedChatItems) {
            m.removeChatItem(chat.chatInfo, item)
        }
        m.removeSyntheticChatItems(sharedMessageId: messageId)
    }

    /// The host's own optimistic rows for one send, oldest first. Positive ids belong to the database,
    /// and a second ledger row with the same id would be a duplicate of a message that was never sent.
    private static func carriedRows(messageId: String, in items: [ChatItem]) -> [ChatItem] {
        let key = messageId.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !key.isEmpty else { return [] }
        return items.filter {
            $0.id < 0 && $0.meta.itemSharedMsgId?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() == key
        }
    }

    /// Rebuilds the outbound bubbles that still owe the conversation a database row, so a send made
    /// while offline is on screen after a reload as well as at the moment it was tapped. A reload
    /// replaces the in-memory timeline, and without this the bubble the user was shown at tap time
    /// would vanish until the queue flushed.
    static func restoredRows(contactId: Int64, existingItems: [ChatItem]) -> [ChatItem] {
        func normalizedKey(_ id: String?) -> String? {
            let trimmed = id?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            return trimmed.isEmpty ? nil : trimmed.lowercased()
        }
        let existing = Set(existingItems.compactMap { normalizedKey($0.meta.itemSharedMsgId) })
        let nowMs = Int64(Date().timeIntervalSince1970 * 1_000)
        let entries = (try? PopopxMeshRuntime.shared.optimisticOutbox.entries(nowMs: nowMs)) ?? []
        let pending = PopopxMeshOptimisticOutboxReconciler.pendingRestore(
            entries: entries,
            contactId: contactId,
            existingSharedMessageIds: existing
        )
        return pending.map { restoredItem($0) }
    }

    /// The bubble an unsettled optimistic outbox entry renders as, shared by the timeline reload
    /// and the list preview overlay.
    nonisolated static func restoredItem(_ entry: PopopxMeshOptimisticEntry) -> ChatItem {
        let createdAt = Date(timeIntervalSince1970: Double(entry.createdAtMs) / 1_000)
        var meta = CIMeta.getSample(
            entry.localItemId,
            createdAt,
            entry.text,
            status(for: entry.phase),
            deletable: false,
            editable: false
        )
        meta.itemSharedMsgId = entry.messageId
        return ChatItem(
            chatDir: .directSnd,
            meta: meta,
            content: .sndMsgContent(msgContent: .text(entry.text))
        )
    }
}

// MARK: - Reverse Mesh Bridge host

/// Decides where a reply's reverse carrier travels: only a local contact whose link matches the
/// beacon's return header (`resolved`) may carry the sealed carrier over SMP. The relay contact
/// that delivered the carrier here is never a target: it may be a stranger bridge that does not
/// own the beacon, and only the bridge that minted the beacon accepts the carrier. With no
/// resolved owner the reply rides the beacon's anonymous return link. The chat the reply was typed
/// in is never a valid target — sending the sealed carrier as a plain message in a friend chat (the
/// old `plan.contactId` fallback) put it in the wrong queue and the offline peer never saw it.
enum PopopxReverseReplyRoute {
    static func localContactId(incomingRelay: Int64?, resolved: Int64?) -> Int64? {
        // Parity with Android's reply route (`includeDeliveringRelay = false`): the delivering relay
        // stays a diagnostic only, never a candidate.
        _ = incomingRelay
        if let resolved, resolved > 0 { return resolved }
        return nil
    }
}

/// Optimistic single-tick for a reply that rides the anonymous return link. The one-time
/// connection setup + SMP carrier send behind a `reply_beacon` takes seconds, so the relay-sent
/// mark (`relay_sent_marked`, the ledger `PopopxBubbleMount.receipt(of:)` reads) is taken at
/// enqueue time and the background delivery reverts it when the carrier never leaves.
struct PopopxReverseReplyOptimisticMark: Equatable {
    let messageId: String
    /// True when this call added the mark: only then does `revert` own removing it.
    let marked: Bool

    static func advance(
        messageId: String,
        ledger: PopopxMeshRelaySentLedger = PopopxMeshRelaySentLedger()
    ) -> PopopxReverseReplyOptimisticMark {
        PopopxReverseReplyOptimisticMark(messageId: messageId, marked: ledger.mark(messageId: messageId))
    }

    /// Removes only the mark this advance added; a mark that was already there is left alone.
    /// True when the ledger changed, so the caller refreshes the bubble.
    @discardableResult
    func revert(ledger: PopopxMeshRelaySentLedger = PopopxMeshRelaySentLedger()) -> Bool {
        guard marked else { return false }
        return ledger.remove(messageId: messageId)
    }
}

/// F3: the shared dedup gate for a direct BLE text frame. The wire id enters the ledger only
/// once bound-contact validation resolved a contact (`no_bound_contact` drops never claim it),
/// so the SMP bridge copy of the same message still claims the id and renders. The engine no
/// longer claims direct text ids on arrival.
enum PopopxDirectInboundDedupGate {
    enum Verdict: Equatable {
        case claimed
        case droppedUnbound
        case duplicate
    }

    static func claim(
        messageId: String,
        boundContactId: Int64?,
        ledger: PopopxSharedMessageDeduplicator
    ) async -> Verdict {
        guard let boundContactId, boundContactId != 0 else { return .droppedUnbound }
        guard await ledger.claim(id: messageId) else { return .duplicate }
        return .claimed
    }
}

/// App-side owner of the reverse bridge roles: island beacon registry/receiver, remote reply beacon
/// cache and dual-send planner, and trusted bridge-node beacon table/carrier forwarder. Built lazily
/// with the fuse off; the component starts subscriptions only when the fuse turns on.
actor PopopxMeshReverseHost {
    static let shared = PopopxMeshReverseHost()

    /// Keeps a relayed `PPXBRG1_ACK:` reverse carrier alive when the island's BLE ack deadline
    /// expires during a radio reset: same wire id, up to three timed retries, plus an immediate
    /// re-send when the island's session comes back on `.peerAppeared`.
    static let bridgeAckRetrier = PopopxMeshBridgeAckRetrier { carrierText, islandMeshPublicKeyHex in
        let backend = await PopopxMeshReverseHost.mountedBackend()
        return await backend.sendReverseCarrier(text: carrierText, to: islandMeshPublicKeyHex)
    }

    private let islandRegistry: PopopxMeshReverseIslandRegistry
    private let bridgeTable: PopopxMeshReverseBeaconTable
    private let bridgeService: PopopxMeshReverseBridgeService
    private let deliveryTracker: PopopxMeshReverseDeliveryTracker
    private let remoteResponder: PopopxMeshReverseRemoteResponder
    private let bridgeNode: PopopxMeshReverseBridgeNode
    private let islandReceiver: PopopxMeshReverseIslandReceiver
    private let blindIsland: PopopxMeshBlindRelayIsland
    private let blindBridge: PopopxMeshBlindRelayBridge
    private let blindReceiver: PopopxMeshBlindRelayIslandReceiver
    private var eventTask: Task<Void, Never>?
    private var registrationTask: Task<Void, Never>?
    private var identityBeaconSentAt: [String: Date] = [:]

    private init() {
        let registry = PopopxMeshReverseIslandRegistry()
        let table = PopopxMeshReverseBeaconTable(trustedProvider: { source in
            PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant(source)
        })
        let service = PopopxMeshReverseBridgeService(table: table)
        let tracker = PopopxMeshReverseDeliveryTracker()
        let replyBeaconCache = PopopxMeshReverseReplyBeaconCache(
            fileURL: PopopxMeshPaths.meshDirectory()
                .appendingPathComponent(PopopxMeshReverseReplyBeaconCache.fileName)
        )
        let responder = PopopxMeshReverseRemoteResponder(
            identityProvider: { await PopopxMeshReverseHost.mountedIdentity() },
            cache: replyBeaconCache,
            tracker: tracker
        )
        let node = PopopxMeshReverseBridgeNode(
            service: service,
            tracker: tracker,
            cleanup: { row, mode in
                await PopopxMeshReverseHost.cleanupInternalRow(row, mode: mode)
            },
            forward: { plan in
                await PopopxMeshReverseHost.forwardToIsland(plan)
            },
            forwardBridgeAck: { plan in
                await PopopxMeshReverseHost.forwardBridgeAckToIsland(plan)
            },
            identityProvider: {
                await PopopxMeshReverseHost.mountedIdentity()
            }
        )
        let receiver = PopopxMeshReverseIslandReceiver(
            registry: registry,
            deduplicator: .shared,
            identityProvider: { await PopopxMeshReverseHost.mountedIdentity() },
            deliver: { message in
                await PopopxMeshReverseHost.persistAndRender(message)
            }
        )
        let blindIsland = PopopxMeshBlindRelayIsland(
            fileURL: PopopxMeshPaths.meshDirectory()
                .appendingPathComponent(PopopxMeshBlindRelayIsland.fileName)
        )
        let blindBridge = PopopxMeshBlindRelayBridge(table: table)
        let blindReceiver = PopopxMeshBlindRelayIslandReceiver(
            island: blindIsland,
            deduplicator: .shared,
            identityProvider: { await PopopxMeshReverseHost.mountedIdentity() },
            deliver: { message in
                await PopopxMeshReverseHost.persistAndRender(message)
            }
        )
        self.islandRegistry = registry
        self.bridgeTable = table
        self.bridgeService = service
        self.deliveryTracker = tracker
        self.remoteResponder = responder
        self.bridgeNode = node
        self.islandReceiver = receiver
        self.blindIsland = blindIsland
        self.blindBridge = blindBridge
        self.blindReceiver = blindReceiver
    }

    func start() async {
        if eventTask == nil {
            await restorePersistedHiddenRoutes()
            eventTask = Task { [weak self] in
                let stream = await PopopxMeshEventHub.shared.subscribe()
                for await event in stream {
                    if Task.isCancelled { break }
                    await self?.handleEvent(event)
                }
            }
        }
        if registrationTask == nil {
            registrationTask = Task { [weak self] in
                while !Task.isCancelled {
                    await self?.registrationTick()
                    do {
                        try await Task.sleep(nanoseconds: 5_000_000_000)
                    } catch {
                        break
                    }
                }
            }
        }
    }

    /// Rebuilds the beacon table and the forwarded-uplift routing from the persisted hidden routes.
    /// The launch path stops and starts the mesh layer on every boot, so without this a bridge that
    /// restarted mid-relay could no longer map a returning `PPXBRG1_ACK` to its island beacon.
    private func restorePersistedHiddenRoutes() async {
        let routes = PopopxBlindRelayHiddenRoutes.shared.activeRoutes()
        var beacons = 0
        var uplifts = 0
        for route in routes {
            guard let beaconId = route.beaconId,
                  let islandKey = route.islandMeshPublicKeyHex,
                  let islandPublicKey = route.islandPublicKey
            else { continue }
            let restored = await bridgeTable.restore(
                beaconId: beaconId,
                islandMeshPublicKeyHex: islandKey,
                islandPublicKey: islandPublicKey,
                expiresAtMs: route.expiresAtMs
            )
            guard restored else { continue }
            beacons += 1
            for messageId in route.forwardedMessageIds {
                if await bridgeNode.noteForwardedBridgeUplift(
                    messageId: messageId,
                    islandMeshPublicKeyHex: islandKey
                ) {
                    uplifts += 1
                }
            }
        }
        guard !routes.isEmpty else { return }
        PopopxMeshLog.bridge.notice(
            "PPXREV1: restored hidden routes active=\(routes.count, privacy: .public) beacons=\(beacons, privacy: .public) uplifts=\(uplifts, privacy: .public)"
        )
    }

    func stop() async {
        eventTask?.cancel()
        eventTask = nil
        registrationTask?.cancel()
        registrationTask = nil
        await islandRegistry.reset()
        await bridgeTable.reset()
        await bridgeService.reset()
        await deliveryTracker.clear()
        await blindBridge.reset()
        // Hidden routes survive a stop: the launch path runs stop-then-start on every boot and the
        // persisted routes are what lets a restarted bridge finish the receipts it already promised.
        // Expired routes are still swept by `PopopxBlindRelaySilentHostDriver.sweepExpiredRoutes()`.
        // The anonymous island beacon ledger is persisted too (`PopopxMeshBlindRelayIsland.fileName`):
        // a relaunch must still validate a carrier answering a grant it handed out before the restart.
    }

    func outboundReplyBeacon(peerMeshPublicKeyHex: String) async -> PopopxMeshReplyBeacon? {
        guard PopopxMeshFuse.isOn else { return nil }
        guard !(await NetworkStateMonitor.shared.isConnectedNow()) else { return nil }
        if let friend = await islandRegistry.replyBeaconForOutbound(bridgeMeshPublicKeyHex: peerMeshPublicKeyHex) {
            return friend
        }
        return await blindIsland.replyBeacon(forBridgeMeshPublicKeyHex: peerMeshPublicKeyHex)
    }

    /// The reverse-beacon ledgers as counts, for the router's uplink diagnostics: anonymous beacons
    /// this island registered, how many of them were answered with a live grant, and the friend-bridge
    /// beacons in the island registry.
    func blindRelayBeaconCounts() async -> (anonymous: Int, granted: Int, friend: Int) {
        let anonymous = await blindIsland.count()
        let granted = await blindIsland.grantedCount()
        let friend = await islandRegistry.count()
        return (anonymous: anonymous, granted: granted, friend: friend)
    }

    @discardableResult
    func cacheReplyBeacon(
        _ beacon: PopopxMeshReplyBeacon,
        contactId: Int64,
        senderMeshPublicKeyHex: String? = nil
    ) async -> Bool {
        await remoteResponder.cacheBeacon(
            beacon,
            contactId: contactId,
            senderMeshPublicKeyHex: senderMeshPublicKeyHex
        )
    }

    func handleRemoteDirectReply(contactId: Int64, text: String, messageId: String) async {
        guard PopopxMeshFuse.isOn else { return }
        guard let plan = await remoteResponder.prepareReply(
            contactId: contactId,
            messageId: messageId,
            text: text
        ) else {
            // Expected while online: direct sends are not bridged, so there is deliberately no reply
            // beacon to attach. Debug keeps the branch visible without warning on every sent message.
            PopopxMeshLog.bridge.debug(
                "PPXREV1: remote reply skipped msg_uuid=\(messageId.prefix(8), privacy: .public) contact=\(contactId, privacy: .public) reason=no_active_reply_beacon"
            )
            return
        }
        let resolved = await MainActor.run {
            PopopxMeshBridgeProductionDelivery.resolveContactId(for: plan.reverseHeader)
        }
        // Diagnostic only: the relay contact that delivered the carrier may be a stranger bridge
        // that does not own the beacon, so it is never a target for the sealed reply. The route is
        // the header-resolved owner contact or the beacon's anonymous return link, nothing else.
        let incomingRelay = PopopxMeshBridgeIncomingChats.shared.relayContact(for: contactId)
            ?? PopopxMeshBridgeIncomingChats.shared.relayContact(forBeaconId: plan.beaconId)
        let localContactId = PopopxReverseReplyRoute.localContactId(
            incomingRelay: incomingRelay,
            resolved: resolved
        )
        if let targetContactId = localContactId {
            guard let sentIds = await PopopxMeshReverseHost.sendSMPText(
                plan.reverseCarrierText,
                contactId: targetContactId
            ) else {
                await remoteResponder.cancelOutbound(messageId: plan.messageId, beaconId: plan.beaconId)
                PopopxMeshLog.bridge.warning(
                    "PPXREV1: remote dual-send failed msg_uuid=\(plan.messageId.prefix(8), privacy: .public) beacon=\(plan.beaconId.prefix(8), privacy: .public) contact=\(targetContactId, privacy: .public)"
                )
                return
            }
            _ = await PopopxMeshBridgeProductionDelivery.deleteInternalItems(
                contactId: targetContactId,
                itemIds: sentIds
            )
            let marked = PopopxMeshRelaySentLedger().mark(messageId: plan.messageId)
            if marked {
                await MainActor.run {
                    NotificationCenter.default.post(name: .popopxRelaySentLedgerChanged, object: nil)
                }
            }
            PopopxMeshLog.bridge.notice(
                "PPXREV1: remote dual-send msg_uuid=\(plan.messageId.prefix(8), privacy: .public) beacon=\(plan.beaconId.prefix(8), privacy: .public) contact=\(targetContactId, privacy: .public) header_resolved=\(resolved == nil ? 0 : 1, privacy: .public) incoming_relay=\(incomingRelay == nil ? 0 : 1, privacy: .public) normal_sent=true reverse_sent=true relay_sent_marked=\(marked ? 1 : 0, privacy: .public)"
            )
            return
        }
        // No local relay contact backs the reply beacon (a friend reply to a bridged message, or a
        // stranger bridge): the sealed carrier goes straight to the beacon's anonymous return link.
        // No chat, contact or temporary row is created on this side.
        //
        // The one-time connection setup + carrier send takes seconds, so the bubble advances to
        // single-tick "sent" the moment the carrier is enqueued (`relay_sent_marked`) and the
        // delivery runs in the background; a failed delivery reverts the mark.
        let optimistic = PopopxReverseReplyOptimisticMark.advance(messageId: plan.messageId)
        if optimistic.marked {
            await MainActor.run {
                NotificationCenter.default.post(name: .popopxRelaySentLedgerChanged, object: nil)
            }
        }
        PopopxMeshLog.bridge.notice(
            "PPXREV1: remote dual-send queued msg_uuid=\(plan.messageId.prefix(8), privacy: .public) beacon=\(plan.beaconId.prefix(8), privacy: .public) anonymous=1 owner_unmatched=1 incoming_relay=\(incomingRelay == nil ? 0 : 1, privacy: .public) relay_sent_marked=\(optimistic.marked ? 1 : 0, privacy: .public)"
        )
        Task {
            switch await PopopxAnonymousSMPTransport.shared.deliver(
                plan.reverseCarrierText,
                to: plan.reverseHeader
            ) {
            case let .success(relayReference):
                let marked = PopopxMeshRelaySentLedger().contains(messageId: plan.messageId)
                PopopxMeshLog.bridge.notice(
                    "PPXREV1: remote dual-send msg_uuid=\(plan.messageId.prefix(8), privacy: .public) beacon=\(plan.beaconId.prefix(8), privacy: .public) anonymous=1 relay_ref=\(relayReference, privacy: .public) normal_sent=false reverse_sent=true relay_sent_marked=\(marked ? 1 : 0, privacy: .public)"
                )
            case let .failure(error):
                await remoteResponder.cancelOutbound(messageId: plan.messageId, beaconId: plan.beaconId)
                let reverted = optimistic.revert()
                if reverted {
                    await MainActor.run {
                        NotificationCenter.default.post(name: .popopxRelaySentLedgerChanged, object: nil)
                    }
                }
                PopopxMeshLog.bridge.warning(
                    "PPXREV1: remote dual-send failed msg_uuid=\(plan.messageId.prefix(8), privacy: .public) beacon=\(plan.beaconId.prefix(8), privacy: .public) anonymous=1 reason=\(error.code, privacy: .public) reverted=\(reverted ? 1 : 0, privacy: .public)"
                )
            }
        }
    }

    @discardableResult
    func handleRemoteAck(_ ack: PopopxMeshReverseAck) async -> Bool {
        let matched = await remoteResponder.markAckDelivered(ack)
        let router = await MainActor.run { PopopxMeshRuntime.shared.router }
        let advanced = await router.recordRemoteDeliveryReceipt(messageId: ack.messageId)
        let bridged = await MainActor.run {
            PopopxBridgeIncomingChatStore.shared.markDelivered(messageId: ack.messageId)
        }
        PopopxMeshLog.bridge.notice(
            "PPXREV1_ACK: delivered receipt msg_uuid=\(ack.messageId.prefix(8), privacy: .public) beacon=\(ack.beaconId.prefix(8), privacy: .public) matched=\(matched ? 1 : 0, privacy: .public) optimistic_advanced=\(advanced ? 1 : 0, privacy: .public) bridge_incoming_advanced=\(bridged ? 1 : 0, privacy: .public)"
        )
        return matched
    }

    /// The far end's end-to-end receipt for a bridge-uplifted message this side opened and stored:
    /// answer through the `reply_beacon` the carrier carried. The beacon's delivery header names the
    /// bridge queue; the ack lands there as a `PPXBRG1_ACK:` row the bridge node hands to the island.
    /// When the header cannot be matched to a stored link (a short-link beacon against a locally
    /// stored full link), the inbound relay contact that delivered the carrier is the fallback.
    @discardableResult
    func sendBridgeDeliveryReceipt(
        carrier: PopopxMeshBridgeCarrier,
        replyBeacon: PopopxMeshReplyBeacon?,
        fallbackRelayContactId: Int64? = nil
    ) async -> Bool {
        let outcome = await PopopxMeshBridgeReceiptSender.send(
            carrier: carrier,
            replyBeacon: replyBeacon,
            fallbackRelayContactId: fallbackRelayContactId,
            resolveContactId: { header in
                await MainActor.run {
                    PopopxMeshBridgeProductionDelivery.resolveContactId(for: header)
                }
            },
            send: { text, contactId in
                await PopopxMeshReverseHost.sendSMPText(text, contactId: contactId)
            },
            cleanup: { contactId, itemIds in
                _ = await PopopxMeshBridgeProductionDelivery.deleteInternalItems(
                    contactId: contactId,
                    itemIds: itemIds
                )
            }
        )
        if case .sent = outcome { return true }
        guard case .noRelayContact = outcome,
              let receipt = PopopxMeshBridgeDeliveryReceipt(
                  carrier: carrier,
                  replyBeacon: replyBeacon
              )
        else { return false }
        // Stranger bridge: the reply beacon names a one-time return queue this device has no contact
        // for, so the receipt goes out over the anonymous SMP transport instead of a chat row.
        switch await PopopxAnonymousSMPTransport.shared.deliver(
            receipt.ackText,
            to: receipt.deliveryHeader
        ) {
        case let .success(relayReference):
            PopopxMeshLog.bridge.notice(
                "PPXBRG1_ACK: sent acked_msg_uuid=\(receipt.ack.ackedMessageId.prefix(8), privacy: .public) beacon=\(receipt.beacon.beaconId.prefix(8), privacy: .public) text_bytes=\(receipt.ackText.utf8.count, privacy: .public) anonymous=1 relay_ref=\(relayReference, privacy: .public)"
            )
            return true
        case let .failure(error):
            PopopxMeshLog.bridge.warning(
                "PPXBRG1_ACK: anonymous send failed acked_msg_uuid=\(receipt.ack.ackedMessageId.prefix(8), privacy: .public) beacon=\(receipt.beacon.beaconId.prefix(8), privacy: .public) reason=\(error.code, privacy: .public)"
            )
            return false
        }
    }

    func handleBridgeNodeCarrier(
        text: String,
        contactId: Int64,
        itemId: Int64
    ) async -> Result<PopopxMeshReverseForwardPlan, PopopxMeshReverseError> {
        let row = PopopxMeshReverseSMPRow(contactId: contactId, itemId: itemId)
        let result = await bridgeNode.processInboundCarrier(text: text, smpRow: row)
        switch result {
        case let .success(plan):
            PopopxMeshLog.bridge.notice(
                "PPXREV1: bridge node forwarded msg_uuid=\(plan.messageId.prefix(8), privacy: .public) beacon=\(plan.beaconId.prefix(8), privacy: .public) island=\(plan.islandMeshPublicKeyHex.prefix(8), privacy: .public) hop_ttl=\(plan.hopTTL, privacy: .public)"
            )
        case let .failure(error):
            if error != .cleanupFailed && error != .deliveryFailed {
                let cleaned = await PopopxMeshReverseHost.cleanupInternalRow(row, mode: .cidmInternal)
                PopopxMeshLog.bridge.notice(
                    "PPXREV1: cleanup after rejected carrier item=\(itemId, privacy: .public) cleaned=\(cleaned ? 1 : 0, privacy: .public)"
                )
            }
            PopopxMeshLog.bridge.warning(
                "PPXREV1: bridge node rejected item=\(itemId, privacy: .public) reason=\(error.code, privacy: .public)"
            )
        }
        return result
    }

    /// Entry points for anonymous inbound bridge traffic where the bridge node has no local contact
    /// (no chat row to clean up): the sentinel row `contactId: 0` makes the node's cleanup a no-op.
    func handleAnonymousBridgeNodeCarrier(
        text: String
    ) async -> Result<PopopxMeshReverseForwardPlan, PopopxMeshReverseError> {
        await handleBridgeNodeCarrier(text: text, contactId: 0, itemId: 0)
    }

    func handleAnonymousBridgeDeliveryAck(
        text: String
    ) async -> Result<PopopxMeshBridgeAckForwardPlan, PopopxMeshReverseError> {
        let outcome = await handleBridgeDeliveryAck(text: text, contactId: 0, itemId: 0)
        return outcome.result
    }

    @discardableResult
    func noteForwardedBridgeUplift(messageId: String, islandMeshPublicKeyHex: String) async -> Bool {
        let noted = await bridgeNode.noteForwardedBridgeUplift(
            messageId: messageId,
            islandMeshPublicKeyHex: islandMeshPublicKeyHex
        )
        if noted {
            _ = PopopxBlindRelayHiddenRoutes.shared.noteForwardedUplift(
                messageId: messageId,
                islandMeshPublicKeyHex: islandMeshPublicKeyHex
            )
        }
        return noted
    }

    func handleBridgeDeliveryAck(
        text: String,
        contactId: Int64,
        itemId: Int64
    ) async -> (result: Result<PopopxMeshBridgeAckForwardPlan, PopopxMeshReverseError>, cleaned: Bool) {
        let row = PopopxMeshReverseSMPRow(contactId: contactId, itemId: itemId)
        let result = await bridgeNode.processInboundBridgeAck(text: text, smpRow: row)
        switch result {
        case let .success(plan):
            _ = PopopxBlindRelayHiddenRoutes.shared.clearForwardedUplift(messageId: plan.ackedMessageId)
            PopopxMeshLog.bridge.notice(
                "🛰 bridge_ack_forwarded beacon=\(plan.beaconId.prefix(8), privacy: .public) acked_message_id=\(plan.ackedMessageId.prefix(8), privacy: .public) island=\(plan.islandMeshPublicKeyHex.prefix(8), privacy: .public) hop_ttl=\(plan.hopTTL, privacy: .public)"
            )
            return (result, true)
        case let .failure(error):
            let cleaned: Bool
            if error == .cleanupFailed {
                cleaned = false
            } else if error == .deliveryFailed {
                cleaned = true
            } else {
                cleaned = await PopopxMeshReverseHost.cleanupInternalRow(row, mode: .cidmInternal)
                PopopxMeshLog.bridge.notice(
                    "PPXBRG1_ACK: cleanup after rejected forward item=\(itemId, privacy: .public) cleaned=\(cleaned ? 1 : 0, privacy: .public)"
                )
            }
            PopopxMeshLog.bridge.notice(
                "PPXBRG1_ACK: relay forward skipped item=\(itemId, privacy: .public) reason=\(error.code, privacy: .public)"
            )
            return (result, cleaned)
        }
    }

    private func handleEvent(_ event: PopopxMeshEvent) async {
        switch event {
        case let .peerAppeared(peer):
            if let hex = peer.meshPublicKey?.popopxHex {
                await PopopxMeshReverseHost.bridgeAckRetrier.peerAppeared(meshPublicKeyHex: hex)
            }
            await handlePeerAppeared(peer)
        case let .inbound(inbound):
            guard let senderHex = inbound.senderMeshPublicKey?.popopxHex else { return }
            await handleInbound(inbound, senderHex: senderHex)
        default:
            return
        }
    }

    private func handleInbound(_ inbound: PopopxMeshInbound, senderHex: String) async {
        switch inbound.body {
        case let .control(frame):
            switch frame {
            case let .reverseBeaconRegistration(payload):
                _ = payload
                await handleAnonymousRegistration(
                    frameText: frame.text,
                    islandMeshPublicKeyHex: senderHex
                )
            case let .reverseBeaconGrant(payload):
                _ = payload
                let accepted = await blindIsland.acceptGrant(
                    frame.text,
                    fromBridgeMeshPublicKeyHex: senderHex
                )
                switch accepted {
                case let .success(beacon):
                    PopopxMeshLog.bridge.notice(
                        "PPXREV1_REG: anonymous grant accepted beacon=\(beacon.beaconId.prefix(8), privacy: .public) bridge=\(senderHex.prefix(8), privacy: .public) expires_at=\(beacon.expiresAt, privacy: .public)"
                    )
                case let .failure(error):
                    PopopxMeshLog.bridge.warning(
                        "PPXREV1_REG: anonymous grant rejected bridge=\(senderHex.prefix(8), privacy: .public) reason=\(error.code, privacy: .public)"
                    )
                }
            case let .reverseBeaconNack(payload):
                _ = payload
                let refused = await blindIsland.acceptNack(
                    frame.text,
                    fromBridgeMeshPublicKeyHex: senderHex
                )
                switch refused {
                case let .success(nack):
                    PopopxMeshLog.bridge.notice(
                        "PPXREV1_REG_NACK: anonymous registration refused beacon=\(nack.beaconId.prefix(8), privacy: .public) bridge=\(senderHex.prefix(8), privacy: .public) reason=\(nack.reason, privacy: .public)"
                    )
                case let .failure(error):
                    PopopxMeshLog.bridge.warning(
                        "PPXREV1_REG_NACK: anonymous refusal rejected bridge=\(senderHex.prefix(8), privacy: .public) reason=\(error.code, privacy: .public)"
                    )
                }
            case let .deliveryAck(messageId):
                await handleIslandDeliveryAck(messageId: messageId, islandMeshPublicKeyHex: senderHex)
            case let .meshIdentity(meshPublicKey):
                await handleIdentityBeacon(carriedMeshPublicKeyHex: meshPublicKey, senderHex: senderHex)
            default:
                break
            }
        case let .text(text):
            if text.hasPrefix(PopopxMeshReverseCarrier.wirePrefix) {
                await handleIslandReverseCarrier(text: text, senderMeshPublicKeyHex: senderHex)
                return
            }
            await handleDirectInboundText(text, inbound: inbound, senderHex: senderHex)
        default:
            break
        }
    }

    /// D1: when a peer our table can resolve (direct key or a `mesh_fp` learned from an invite)
    /// announces itself, write the direct mapping and send it our `PPXID1:`. Sending opens the
    /// Noise session on demand, which is also what arms the router's near-field companion while
    /// this device is online. Rate-limited per peer: an announce repeats every few seconds.
    private func handlePeerAppeared(_ peer: PopopxMeshPeer) async {
        guard PopopxMeshFuse.isOn, let keyData = peer.meshPublicKey else { return }
        let peerHex = keyData.popopxHex
        // A cold start keeps the persisted anonymous grant but not the Noise tunnel to the bridge:
        // the bridge may still hold the old session and never hear from us again. The first time
        // this bridge neighbour shows up, rebuild the tunnel; once a session exists, renew the
        // registration under the same beaconId. The bridge is anonymous (no contact), so this
        // runs before the contact-resolution guard below.
        await reconnectRestoredBlindGrantIfNeeded(peerHex: peerHex, hopCount: peer.hopCount)
        let store = IdentityMappingStore.shared
        guard let contactId = await store.resolveContactId(forMeshPublicKeyHex: peerHex) else { return }
        if await store.mapping(forMeshPublicKeyHex: peerHex)?.contactId != contactId {
            let fp = PopopxMeshIdentityExchange.fingerprintHex(forMeshPublicKeyHex: peerHex)
            do {
                _ = try await store.bind(
                    contactId: contactId,
                    meshPublicKeyHex: peerHex,
                    nickname: peer.nickname,
                    meshFingerprintHex: fp
                )
                PopopxMeshLog.pairing.notice(
                    "PPXID1: resolved mesh_fp peer=\(peerHex.prefix(8), privacy: .public) contact=\(contactId, privacy: .public)"
                )
            } catch {
                PopopxMeshLog.pairing.warning(
                    "PPXID1: resolve bind failed peer=\(peerHex.prefix(8), privacy: .public) contact=\(contactId, privacy: .public) error=\(String(describing: error), privacy: .public)"
                )
                return
            }
        }
        await PopopxMeshAwaitingIdentityStore.shared.cancel(contactId: contactId)
        if PopopxBlindRelayHiddenRoutes.shared.hides(contactId: contactId) { return }
        let now = Date()
        if let sentAt = identityBeaconSentAt[peerHex], now.timeIntervalSince(sentAt) < 15 { return }
        identityBeaconSentAt[peerHex] = now
        if identityBeaconSentAt.count > 64 {
            identityBeaconSentAt = identityBeaconSentAt.filter { now.timeIntervalSince($0.value) < 60 }
        }
        let sent = await PopopxMeshIdentityBeaconHost.sendOwnBeacon(to: [peerHex], reason: "peer_appeared")
        PopopxMeshLog.pairing.notice(
            "PPXID1: identity beacon on peer appeared contact=\(contactId, privacy: .public) peer=\(peerHex.prefix(8), privacy: .public) sent=\(sent, privacy: .public)"
        )
    }

    /// D-R7-1: a cold start leaves a live persisted anonymous grant for a bridge while the Noise
    /// tunnel that grant was handed out over is gone. When that bridge shows up on BLE without a
    /// session in this process, reset its half state and send msg1; when the session exists, renew
    /// the registration under the same beaconId (fresh nonce, fresh issuedAt — the bridge's table
    /// keys its record by beaconId, so a renewal replaces the expiry instead of minting a second
    /// identity). Nothing else re-registers a live grant: `shouldRegisterOrRefresh` is false until
    /// the refresh lead elapses, which is how the bridge ended up holding a stale session.
    private func reconnectRestoredBlindGrantIfNeeded(peerHex: String, hopCount: Int) async {
        guard PopopxMeshAdvancedSettings.allowAnonymousBlindRelay(),
              PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant(peerHex)
        else { return }
        guard let beaconId = await blindIsland.restoredGrantBeaconId(
            forBridgeMeshPublicKeyHex: peerHex
        ) else { return }
        let backend = await PopopxMeshReverseHost.mountedBackend()
        if await backend.hasActiveNoiseSession(peerMeshPublicKeyHex: peerHex) {
            guard let identity = await backend.meshIdentityIfMounted() else { return }
            switch await blindIsland.prepareRenewal(beaconId: beaconId, islandIdentity: identity) {
            case let .failure(error):
                if case .unknownBeacon = error {
                    await blindIsland.clearRestoredGrant(beaconId: beaconId)
                }
                PopopxMeshLog.bridge.warning(
                    "PPXREV1_REG: anonymous renewal issue failed beacon=\(beaconId.prefix(8), privacy: .public) bridge=\(peerHex.prefix(8), privacy: .public) reason=\(error.code, privacy: .public)"
                )
            case let .success(bundle):
                let frame = PopopxMeshControlFrame.reverseBeaconRegistration(
                    payload: bundle.registrationPayload
                )
                do {
                    try await backend.send(control: frame, to: peerHex)
                    await blindIsland.clearRestoredGrant(beaconId: beaconId)
                    PopopxMeshLog.bridge.notice(
                        "PPXREV1_REG: sent anonymous renewal beacon=\(bundle.beaconId.prefix(8), privacy: .public) bridge=\(peerHex.prefix(8), privacy: .public) hops=\(hopCount, privacy: .public) expires_at=\(bundle.expiresAtMs, privacy: .public) restored=1"
                    )
                } catch {
                    PopopxMeshLog.bridge.warning(
                        "PPXREV1_REG: anonymous renewal send failed beacon=\(beaconId.prefix(8), privacy: .public) bridge=\(peerHex.prefix(8), privacy: .public) reason=\(String(describing: error.failure), privacy: .public)"
                    )
                }
            }
            return
        }
        PopopxMeshLog.bridge.notice(
            "PPXREV1_REG: restored grant bridge=\(peerHex.prefix(8), privacy: .public) beacon=\(beaconId.prefix(8), privacy: .public) hops=\(hopCount, privacy: .public) session=0 rehandshake=1"
        )
        await backend.forceRehandshake(with: peerHex)
    }

    private func handleIdentityBeacon(carriedMeshPublicKeyHex: String, senderHex: String) async {
        let outcome = await PopopxMeshIdentityExchange.adopt(
            carriedMeshPublicKeyHex: carriedMeshPublicKeyHex,
            senderMeshPublicKeyHex: senderHex,
            awaiting: PopopxMeshAwaitingIdentityStore.shared,
            store: IdentityMappingStore.shared,
            isRelayContact: { PopopxMeshRelayContactsStore().isRelayContact($0) }
        )
        switch outcome {
        case let .adopted(contactId, meshPublicKeyHex, newlyBound):
            PopopxMeshLog.pairing.notice(
                "PPXID1: adopted contact=\(contactId, privacy: .public) key=\(meshPublicKeyHex.prefix(8), privacy: .public) newly_bound=\(newlyBound ? 1 : 0, privacy: .public)"
            )
        case .unverifiedSender:
            PopopxMeshLog.pairing.warning(
                "PPXID1: rejected carried=\(carriedMeshPublicKeyHex.prefix(8), privacy: .public) sender=\(senderHex.prefix(8), privacy: .public) reason=unverified_sender"
            )
        case .noAwaitingContact:
            PopopxMeshLog.pairing.info(
                "PPXID1: ignored sender=\(senderHex.prefix(8), privacy: .public) reason=no_awaiting_contact"
            )
        case let .mappingStoreFailed(reason):
            PopopxMeshLog.pairing.error(
                "PPXID1: adopt failed sender=\(senderHex.prefix(8), privacy: .public) error=\(reason, privacy: .public)"
            )
        }
    }

    /// D2: a direct BLE message from a bound friend must outlive the process. Only here, after the
    /// bound-contact checks proved the frame can be stored, is the wire id claimed through
    /// `PopopxSharedMessageDeduplicator` — a frame dropped for `no_bound_contact` must leave the
    /// slot free so the SMP bridge copy of the same id still decodes and renders. The row is then
    /// journalled to the persistent synthetic inbox under the shared id the SMP copy later
    /// carries and rendered like any other inbound row. The merged timeline strip skips ids the
    /// chat stream carries, and the SMP merge collapses the two copies into one.
    private func handleDirectInboundText(
        _ text: String,
        inbound: PopopxMeshInbound,
        senderHex: String
    ) async {
        guard PopopxMeshFuse.isOn else { return }
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !PopopxMeshWireText.isCarrierText(text) else { return }
        let store = IdentityMappingStore.shared
        var contactId = await store.resolveContactId(forMeshPublicKeyHex: senderHex)
        if contactId == nil {
            // The peer's first authenticated frame after a link-created friendship is also the
            // evidence its key is adopted on, so the message is not dropped while D1 is pending.
            _ = await PopopxMeshIdentityExchange.adopt(
                carriedMeshPublicKeyHex: senderHex,
                senderMeshPublicKeyHex: senderHex,
                awaiting: PopopxMeshAwaitingIdentityStore.shared,
                store: store,
                isRelayContact: { PopopxMeshRelayContactsStore().isRelayContact($0) }
            )
            contactId = await store.resolveContactId(forMeshPublicKeyHex: senderHex)
        }
        guard let contactId else {
            PopopxMeshLog.pairing.warning(
                "PPXBLE1: direct inbound dropped msg_uuid=\(inbound.messageId.prefix(8), privacy: .public) sender=\(senderHex.prefix(8), privacy: .public) reason=no_bound_contact"
            )
            return
        }
        guard !PopopxBlindRelayHiddenRoutes.shared.hides(contactId: contactId) else { return }
        guard let senderKey = Data(popopxHex: senderHex),
              senderKey.count == PopopxMeshIdentity.keyByteCount else { return }
        let chat = await MainActor.run { ChatModel.shared.getContactChat(contactId) }
        guard let chat else {
            PopopxMeshLog.pairing.warning(
                "PPXBLE1: direct inbound dropped msg_uuid=\(inbound.messageId.prefix(8), privacy: .public) contact=\(contactId, privacy: .public) reason=chat_missing"
            )
            return
        }
        // F3: claim the shared dedup slot only after the bound-contact validation above — a frame
        // dropped there must not poison the id, or the SMP bridge copy of the same message is
        // discarded as a duplicate and the message is lost.
        switch await PopopxDirectInboundDedupGate.claim(
            messageId: inbound.messageId,
            boundContactId: contactId,
            ledger: .shared
        ) {
        case .claimed:
            break
        case .duplicate:
            PopopxMeshLog.pairing.notice(
                "PPXBLE1: direct inbound duplicate dropped msg_uuid=\(inbound.messageId.prefix(8), privacy: .public) contact=\(contactId, privacy: .public) by PopopxSharedMessageDeduplicator"
            )
            return
        case .droppedUnbound:
            return
        }
        let receivedAtMs = Int64((inbound.receivedAt.timeIntervalSince1970 * 1_000).rounded())
        let localItemId = receivedAtMs * -1_000 - Int64.random(in: 0..<1_000)
        let entry = PopopxMeshSyntheticInboxMessage(
            localItemId: localItemId,
            messageId: inbound.messageId,
            text: text,
            senderPublicKey: senderKey,
            receivedAtMs: receivedAtMs,
            targetContactId: contactId
        )
        guard PopopxMeshSyntheticInboxJournal.journalled(entry, in: PopopxMeshSyntheticInboxStore()) else {
            PopopxMeshLog.pairing.error(
                "PPXBLE1: direct inbound ledger write failed msg_uuid=\(inbound.messageId.prefix(8), privacy: .public) contact=\(contactId, privacy: .public)"
            )
            await PopopxSharedMessageDeduplicator.shared.release(id: inbound.messageId)
            return
        }
        await MainActor.run {
            PopopxDuplicateInboundFilter.shared.note(owner: contactId, messageId: inbound.messageId)
        }
        let routed = await MainActor.run { () -> ChatItem in
            let createdAt = Date(timeIntervalSince1970: Double(receivedAtMs) / 1_000)
            var meta = CIMeta.getSample(
                localItemId,
                createdAt,
                text,
                .rcvNew,
                deletable: false,
                editable: false
            )
            meta.itemSharedMsgId = inbound.messageId
            let item = ChatItem(
                chatDir: .directRcv,
                meta: meta,
                content: .rcvMsgContent(msgContent: .text(text))
            )
            if let user = ChatModel.shared.currentUser, active(user) {
                ChatModel.shared.addChatItem(chat.chatInfo, item)
            }
            return item
        }
        if routed.showNotification, let user = await MainActor.run(body: { ChatModel.shared.currentUser }) {
            await NtfManager.shared.notifyMessageReceived(user, chat.chatInfo, routed)
        }
        PopopxMeshLog.pairing.notice(
            "PPXBLE1: direct inbound persisted and rendered msg_uuid=\(inbound.messageId.prefix(8), privacy: .public) contact=\(contactId, privacy: .public) item=\(localItemId, privacy: .public)"
        )
    }

    private func handleIslandDeliveryAck(
        messageId: String,
        islandMeshPublicKeyHex: String
    ) async {
        guard let pending = await bridgeNode.takeForwardForDeliveryAck(
            messageId: messageId,
            islandMeshPublicKeyHex: islandMeshPublicKeyHex
        ) else { return }
        guard pending.remoteContactId > 0 else {
            PopopxMeshLog.bridge.notice(
                "PPXREV1_ACK: forwarding skipped msg_uuid=\(pending.messageId.prefix(8), privacy: .public) reason=anonymous_remote"
            )
            return
        }
        guard let ack = PopopxMeshReverseAck(
            messageId: pending.messageId,
            beaconId: pending.beaconId
        ), let text = ack.encodedText() else {
            PopopxMeshLog.bridge.warning(
                "PPXREV1_ACK: could not encode receipt msg_uuid=\(pending.messageId.prefix(8), privacy: .public)"
            )
            return
        }
        guard let sentIds = await PopopxMeshReverseHost.sendSMPText(
            text,
            contactId: pending.remoteContactId
        ) else {
            PopopxMeshLog.bridge.warning(
                "PPXREV1_ACK: forwarding failed msg_uuid=\(pending.messageId.prefix(8), privacy: .public) contact=\(pending.remoteContactId, privacy: .public)"
            )
            return
        }
        _ = await PopopxMeshBridgeProductionDelivery.deleteInternalItems(
            contactId: pending.remoteContactId,
            itemIds: sentIds
        )
        PopopxMeshLog.bridge.notice(
            "PPXREV1_ACK: forwarded delivered receipt msg_uuid=\(pending.messageId.prefix(8), privacy: .public) beacon=\(pending.beaconId.prefix(8), privacy: .public) contact=\(pending.remoteContactId, privacy: .public)"
        )
    }

    /// An island without a friend link registers to this device as a blind relay candidate: the
    /// bounded beacon table accepts it (when anonymous bridging and the blind relay are enabled),
    /// and the answer is a `PPXREV1_REG_ACK:` grant whose return header is a freshly minted
    /// one-time invitation link — every beacon gets its own physically isolated return queue. A
    /// link that cannot be minted fails closed (no grant, the island retries on a later tick) and
    /// any route or pending connection half-made along the way is discarded.
    private func handleAnonymousRegistration(
        frameText: String,
        islandMeshPublicKeyHex: String
    ) async {
        let routeId = UUID().uuidString.lowercased()
        let minted: PopopxBlindRelayMintedLink
        switch await PopopxBlindRelaySilentHostDriver.shared.mintReturnLink(routeId: routeId) {
        case let .failure(error):
            PopopxMeshLog.bridge.warning(
                "PPXREV1_REG: return link mint failed island=\(islandMeshPublicKeyHex.prefix(8), privacy: .public) reason=\(error.code, privacy: .public)"
            )
            return
        case let .success(link):
            minted = link
        }
        switch await blindBridge.registerIsland(
            frameText: frameText,
            sourceMeshPublicKeyHex: islandMeshPublicKeyHex,
            returnHeader: minted.header
        ) {
        case let .failure(error):
            PopopxMeshLog.bridge.warning(
                "PPXREV1_REG: rejected island=\(islandMeshPublicKeyHex.prefix(8), privacy: .public) reason=\(error.code, privacy: .public)"
            )
            await abandonMintedReturnLink(routeId: minted.routeId)
        case let .success(grant):
            guard let payload = grant.encodedPayload() else {
                PopopxMeshLog.bridge.warning(
                    "PPXREV1_REG: grant encode failed beacon=\(grant.beaconId.prefix(8), privacy: .public)"
                )
                await abandonMintedReturnLink(routeId: minted.routeId)
                return
            }
            guard PopopxBlindRelayHiddenRoutes.shared.bindBeacon(
                routeId: minted.routeId,
                beaconId: grant.beaconId,
                expiresAtMs: grant.replyBeacon.expiresAt
            ) else {
                PopopxMeshLog.bridge.warning(
                    "PPXREV1_REG: return route bind failed route=\(minted.routeId.prefix(8), privacy: .public)"
                )
                await abandonMintedReturnLink(routeId: minted.routeId)
                return
            }
            guard let islandPublicKey = grant.replyBeacon.islandPublicKey,
                  PopopxBlindRelayHiddenRoutes.shared.bindIsland(
                      routeId: minted.routeId,
                      islandMeshPublicKeyHex: islandMeshPublicKeyHex,
                      islandPublicKey: islandPublicKey,
                      expiresAtMs: grant.replyBeacon.expiresAt
                  )
            else {
                PopopxMeshLog.bridge.warning(
                    "PPXREV1_REG: return route island bind failed route=\(minted.routeId.prefix(8), privacy: .public)"
                )
                await abandonMintedReturnLink(routeId: minted.routeId)
                return
            }
            let backend = await PopopxMeshReverseHost.mountedBackend()
            do {
                try await backend.send(
                    control: PopopxMeshControlFrame.reverseBeaconGrant(payload: payload),
                    to: islandMeshPublicKeyHex
                )
                PopopxMeshLog.bridge.notice(
                    "PPXREV1_REG: anonymous grant beacon=\(grant.beaconId.prefix(8), privacy: .public) island=\(islandMeshPublicKeyHex.prefix(8), privacy: .public) expires_at=\(grant.replyBeacon.expiresAt, privacy: .public) route=\(minted.routeId.prefix(8), privacy: .public) connection=\(minted.connectionId, privacy: .public)"
                )
            } catch {
                PopopxMeshLog.bridge.warning(
                    "PPXREV1_REG: grant send failed beacon=\(grant.beaconId.prefix(8), privacy: .public) island=\(islandMeshPublicKeyHex.prefix(8), privacy: .public) reason=\(String(describing: error.failure), privacy: .public)"
                )
                await abandonMintedReturnLink(routeId: minted.routeId)
            }
        }
    }

    private func abandonMintedReturnLink(routeId: String) async {
        guard let retired = PopopxBlindRelayHiddenRoutes.shared.abandon(routeId: routeId) else { return }
        await PopopxBlindRelaySilentHostDriver.shared.destroySilently(retired)
    }

    private func handleIslandReverseCarrier(
        text: String,
        senderMeshPublicKeyHex: String
    ) async {
        var result = await islandReceiver.receive(
            carrierText: text,
            senderMeshPublicKeyHex: senderMeshPublicKeyHex
        )
        if case let .failure(friendError) = result {
            let blindResult = await blindReceiver.receive(
                carrierText: text,
                senderMeshPublicKeyHex: senderMeshPublicKeyHex
            )
            switch blindResult {
            case .success:
                result = blindResult
            case .failure:
                if friendError == .unknownBeacon || friendError == .expiredBeacon {
                    result = blindResult
                }
            }
        }
        switch result {
        case let .success(.delivered(message)):
            await sendIslandAck(messageId: message.messageId, to: senderMeshPublicKeyHex)
            if !message.text.hasPrefix(PopopxMeshBridgeDeliveryAck.wirePrefix) {
                await advanceOptimisticDelivery(forReply: message)
            }
            PopopxMeshLog.bridge.notice(
                "PPXREV1: island delivered msg_uuid=\(message.messageId.prefix(8), privacy: .public) beacon=\(message.beaconId.prefix(8), privacy: .public) local_item=\(message.localItemId, privacy: .public) text_bytes=\(message.text.utf8.count, privacy: .public)"
            )
        case let .success(.duplicate(messageId, beaconId)):
            await sendIslandAck(messageId: messageId, to: senderMeshPublicKeyHex)
            PopopxMeshLog.bridge.notice(
                "PPXREV1: island duplicate msg_uuid=\(messageId.prefix(8), privacy: .public) beacon=\(beaconId.prefix(8), privacy: .public) ack_resent=true"
            )
        case let .failure(error):
            PopopxMeshLog.bridge.warning(
                "PPXREV1: island rejected carrier from=\(senderMeshPublicKeyHex.prefix(8), privacy: .public) reason=\(error.code, privacy: .public)"
            )
        }
    }

    private func sendIslandAck(messageId: String, to meshPublicKeyHex: String) async {
        let backend = await PopopxMeshReverseHost.mountedBackend()
        await backend.acknowledgeReverseMessage(messageId: messageId, to: meshPublicKeyHex)
    }

    /// A reply that came all the way back proves the conversation is live end to end: every earlier
    /// outbound send for that friend still on the single tick was received before the reply was
    /// written, so it moves to `delivered` (double tick) as well.
    private func advanceOptimisticDelivery(forReply message: PopopxMeshReverseReceivedMessage) async {
        let senderHex = message.senderMeshPublicKeyHex
        guard let contactId = await IdentityMappingStore.shared.resolveContactId(
            forMeshPublicKeyHex: senderHex
        ) else {
            PopopxMeshLog.bridge.notice(
                "PPXREV1: implicit delivered reply_msg_uuid=\(message.messageId.prefix(8), privacy: .public) contact=0 sender=\(senderHex.prefix(8), privacy: .public) advanced=0 reason=unresolved_sender"
            )
            return
        }
        let router = await MainActor.run { PopopxMeshRuntime.shared.router }
        let advanced = await router.recordReverseReplyDelivery(
            contactId: contactId,
            upToMs: message.receivedAtMs
        )
        PopopxMeshLog.bridge.notice(
            "PPXREV1: implicit delivered contact=\(contactId, privacy: .public) reply_msg_uuid=\(message.messageId.prefix(8), privacy: .public) advanced=\(advanced, privacy: .public)"
        )
    }

    private func registrationTick() async {
        await PopopxBlindRelaySilentHostDriver.shared.sweepExpiredRoutes()
        guard PopopxMeshFuse.isOn else { return }
        guard !(await NetworkStateMonitor.shared.isConnectedNow()) else { return }
        let backend = await PopopxMeshReverseHost.mountedBackend()
        guard let identity = await backend.meshIdentityIfMounted() else { return }
        let peers = await backend.meshPeersIfMounted()
        for peer in peers {
            guard peer.hopCount >= 0,
                  peer.hopCount <= PopopxMeshReverseLimits.reverseHopTTL,
                  let keyData = peer.meshPublicKey
            else { continue }
            let bridgeHex = keyData.popopxHex
            guard PopopxMeshAdvancedSettings.isTrustedReverseBridge(bridgeHex) else {
                await registerAnonymousIfNeeded(
                    peer: peer,
                    bridgeHex: bridgeHex,
                    identity: identity,
                    backend: backend
                )
                continue
            }
            guard await islandRegistry.shouldRegisterOrRefresh(bridgeMeshPublicKeyHex: bridgeHex) else { continue }
            guard let contactId = await IdentityMappingStore.shared.resolveContactId(
                forMeshPublicKeyHex: bridgeHex
            ) else {
                PopopxMeshLog.bridge.debug(
                    "PPXREV1_REG: no bound contact for trusted bridge=\(bridgeHex.prefix(8), privacy: .public) hops=\(peer.hopCount, privacy: .public)"
                )
                continue
            }
            guard let header = await PopopxMeshChatCore().bridgeDeliveryHeader(forContactId: contactId) else {
                PopopxMeshLog.bridge.debug(
                    "PPXREV1_REG: no SMP header for bridge contact=\(contactId, privacy: .public)"
                )
                continue
            }
            switch await islandRegistry.registerBeacon(
                bridgeMeshPublicKeyHex: bridgeHex,
                header: header,
                islandIdentity: identity
            ) {
            case let .failure(error):
                PopopxMeshLog.bridge.warning(
                    "PPXREV1_REG: beacon issue failed bridge=\(bridgeHex.prefix(8), privacy: .public) reason=\(error.code, privacy: .public)"
                )
            case let .success(bundle):
                let frame = PopopxMeshControlFrame.reverseBeaconRegistration(
                    payload: bundle.registrationPayload
                )
                do {
                    try await backend.send(control: frame, to: bridgeHex)
                    PopopxMeshLog.bridge.notice(
                        "PPXREV1_REG: sent beacon=\(bundle.replyBeacon.beaconId.prefix(8), privacy: .public) bridge=\(bridgeHex.prefix(8), privacy: .public) hops=\(peer.hopCount, privacy: .public) expires_at=\(bundle.expiresAtMs, privacy: .public)"
                    )
                } catch {
                    await islandRegistry.discardBeacon(beaconId: bundle.replyBeacon.beaconId)
                    PopopxMeshLog.bridge.warning(
                        "PPXREV1_REG: send failed bridge=\(bridgeHex.prefix(8), privacy: .public) reason=\(String(describing: error.failure), privacy: .public)"
                    )
                }
            }
        }
    }

    private func registerAnonymousIfNeeded(
        peer: PopopxMeshPeer,
        bridgeHex: String,
        identity: PopopxMeshIdentity,
        backend: PopopxMeshEngineBackend
    ) async {
        guard PopopxMeshAdvancedSettings.allowAnonymousBlindRelay(),
              PopopxMeshAdvancedSettings.admitsReverseBeaconRegistrant(bridgeHex)
        else { return }
        guard await blindIsland.shouldRegisterOrRefresh(bridgeMeshPublicKeyHex: bridgeHex) else { return }
        switch await blindIsland.prepareAnonymousRegistration(
            bridgeMeshPublicKeyHex: bridgeHex,
            islandIdentity: identity
        ) {
        case let .failure(error):
            PopopxMeshLog.bridge.warning(
                "PPXREV1_REG: anonymous beacon issue failed bridge=\(bridgeHex.prefix(8), privacy: .public) reason=\(error.code, privacy: .public)"
            )
        case let .success(bundle):
            let frame = PopopxMeshControlFrame.reverseBeaconRegistration(
                payload: bundle.registrationPayload
            )
            do {
                try await backend.send(control: frame, to: bridgeHex)
                PopopxMeshLog.bridge.notice(
                    "PPXREV1_REG: sent anonymous beacon=\(bundle.beaconId.prefix(8), privacy: .public) bridge=\(bridgeHex.prefix(8), privacy: .public) hops=\(peer.hopCount, privacy: .public) expires_at=\(bundle.expiresAtMs, privacy: .public)"
                )
            } catch {
                await blindIsland.discardBeacon(beaconId: bundle.beaconId)
                PopopxMeshLog.bridge.warning(
                    "PPXREV1_REG: anonymous send failed bridge=\(bridgeHex.prefix(8), privacy: .public) reason=\(String(describing: error.failure), privacy: .public)"
                )
            }
        }
    }

    private static func mountedBackend() async -> PopopxMeshEngineBackend {
        await MainActor.run { PopopxMeshRuntime.shared.engineBackend }
    }

    private static func mountedIdentity() async -> PopopxMeshIdentity? {
        let backend = await mountedBackend()
        return await backend.meshIdentityIfMounted()
    }

    private static func forwardToIsland(_ plan: PopopxMeshReverseForwardPlan) async -> Bool {
        let backend = await mountedBackend()
        return await backend.sendReverseCarrier(
            text: plan.carrierText,
            to: plan.islandMeshPublicKeyHex
        )
    }

    private static func forwardBridgeAckToIsland(
        _ plan: PopopxMeshBridgeAckForwardPlan
    ) async -> Bool {
        let backend = await mountedBackend()
        let sent = await backend.sendReverseCarrier(
            text: plan.carrierText,
            to: plan.islandMeshPublicKeyHex
        )
        if sent {
            await bridgeAckRetrier.track(
                carrierText: plan.carrierText,
                islandMeshPublicKeyHex: plan.islandMeshPublicKeyHex
            )
        }
        return sent
    }

    private static func cleanupInternalRow(
        _ row: PopopxMeshReverseSMPRow,
        mode: PopopxMeshReverseCleanupMode
    ) async -> Bool {
        guard mode == .cidmInternal else { return false }
        guard row.contactId > 0 else { return true }
        return await PopopxMeshBridgeProductionDelivery.deleteInternalItem(
            contactId: row.contactId,
            itemId: row.itemId
        )
    }

    private static func sendSMPText(_ text: String, contactId: Int64) async -> [Int64]? {
        guard let outcome = await PopopxRelayDirectSend.sendText(
            text,
            contactId: contactId,
            logPrefix: "PPXBRG1"
        ) else { return nil }
        return outcome.sentItemIds
    }

    private static func persistAndRender(_ message: PopopxMeshReverseReceivedMessage) async -> Bool {
        if message.text.hasPrefix(PopopxMeshBridgeDeliveryAck.wirePrefix) {
            // A receipt that came back inside a reverse carrier: advance the sender's ledger through
            // the router's own receipt path and never store or render the frame as a chat message.
            let router = await MainActor.run { PopopxMeshRuntime.shared.router }
            let advanced = await router.recordBridgeDeliveryReceipt(text: message.text)
            PopopxMeshLog.bridge.notice(
                "PPXBRG1_ACK: island reverse receipt msg_uuid=\(message.messageId.prefix(8), privacy: .public) beacon=\(message.beaconId.prefix(8), privacy: .public) advanced=\(advanced ? 1 : 0, privacy: .public)"
            )
            return true
        }
        let senderHex = message.senderMeshPublicKeyHex
        let contactId = await IdentityMappingStore.shared.resolveContactId(
            forMeshPublicKeyHex: senderHex
        )
        let ledgerMessage = contactId.map { message.withTargetContactId($0) } ?? message
        do {
            let inserted = try PopopxMeshReverseInboxStore().append(ledgerMessage)
            if !inserted {
                PopopxMeshLog.bridge.notice(
                    "PPXREV1: inbox already has msg_uuid=\(message.messageId.prefix(8), privacy: .public)"
                )
                return true
            }
        } catch {
            PopopxMeshLog.bridge.error(
                "PPXREV1: inbox persist failed msg_uuid=\(message.messageId.prefix(8), privacy: .public)"
            )
            return false
        }
        guard let contactId else {
            PopopxMeshLog.bridge.warning(
                "PPXREV1: inbox stored msg_uuid=\(message.messageId.prefix(8), privacy: .public) but no bound contact for sender=\(senderHex.prefix(8), privacy: .public)"
            )
            return true
        }
        await MainActor.run {
            let model = ChatModel.shared
            guard let chat = model.getContactChat(contactId) else {
                PopopxMeshLog.bridge.warning(
                    "PPXREV1: inbox stored msg_uuid=\(message.messageId.prefix(8), privacy: .public) but chat missing contact=\(contactId, privacy: .public)"
                )
                return
            }
            if chat.chatItems.contains(where: { $0.id == message.localItemId }) { return }
            let createdAt = Date(timeIntervalSince1970: Double(message.receivedAtMs) / 1_000)
            var meta = CIMeta.getSample(
                message.localItemId,
                createdAt,
                message.text,
                .rcvRead,
                deletable: false,
                editable: false
            )
            meta.itemSharedMsgId = message.messageId
            let item = ChatItem(
                chatDir: .directRcv,
                meta: meta,
                content: .rcvMsgContent(msgContent: .text(message.text))
            )
            model.addChatItem(chat.chatInfo, item)
        }
        PopopxMeshLog.bridge.notice(
            "PPXREV1: inbox stored and rendered msg_uuid=\(message.messageId.prefix(8), privacy: .public) contact=\(contactId, privacy: .public)"
        )
        return true
    }
}

final class PopopxMeshReverseBridgeComponent: PopopxMeshSwitchable, @unchecked Sendable {
    func meshSwitchDidTurnOn(nickname: String?) async {
        await PopopxMeshReverseHost.shared.start()
    }

    func meshSwitchDidTurnOff() async {
        await PopopxMeshReverseHost.shared.stop()
    }
}

private actor PopopxMeshBridgeDeliveryLimiter {
    private var stamps: [Date] = []

    func allow(now: Date = .now) -> Bool {
        let windowStart = now.addingTimeInterval(-PopopxMeshBridgeLimits.rateWindow)
        stamps = stamps.filter { $0 >= windowStart }
        guard stamps.count < PopopxMeshBridgeLimits.maxDeliveriesPerWindow else { return false }
        stamps.append(now)
        return true
    }
}

/// Host seam for the Mesh-to-Internet bridge. The production adapter is registered at app launch;
/// when absent (tests, or before bootstrap) delivery fails closed with `delivery_unavailable`.
final class PopopxMeshAppBridgeDeliverer: PopopxSMPBridgeDelivering, @unchecked Sendable {
    static let shared = PopopxMeshAppBridgeDeliverer()

    private let lock = NSLock()
    private var handler: (@Sendable (PopopxMeshBridgeEnvelope) async -> Result<PopopxSMPBridgeReceipt, PopopxMeshBridgeError>)?

    private init() {}

    func register(
        _ handler: (@Sendable (PopopxMeshBridgeEnvelope) async -> Result<PopopxSMPBridgeReceipt, PopopxMeshBridgeError>)?
    ) {
        lock.lock()
        self.handler = handler
        lock.unlock()
    }

    func deliverBridgeEnvelope(
        _ envelope: PopopxMeshBridgeEnvelope
    ) async -> Result<PopopxSMPBridgeReceipt, PopopxMeshBridgeError> {
        lock.lock()
        let handler = self.handler
        lock.unlock()
        guard let handler else { return .failure(.deliveryUnavailable) }
        return await handler(envelope)
    }
}

/// Called by the lifecycle after the chat store reopened (`apiActivateChat`, `startChat`): hands
/// the router the restore flush it deferred while the store was closed. Safe to call from any
/// thread, including inside a `suspendLockQueue` block — the runtime hop is async. With the mesh
/// fuse off the router is not observing and the call is a no-op.
func popopxResumeOutboundQueueFlushIfNeeded() {
    guard PopopxMeshFuse.isOn else { return }
    Task { @MainActor in
        await PopopxMeshRuntime.shared.resumeOutboundQueueFlush()
    }
}

@MainActor
final class PopopxMeshRuntime: ObservableObject {
    static let shared = PopopxMeshRuntime()

    /// The file module 5 keeps its offline fallback records in. The name is this layer's choice: the package only gives
    /// `PopopxMeshPaths.unacknowledgedQueueURL()`, no URL helper for offline-records, and when `recordsURL`
    /// is nil those records live only in memory. See the API gap item in the delivery notes.
    static let offlineRecordsFileName = "offline_mesh_records.json"

    /// What the fuse says, mirrored from the kill switch so the app's views have one object to observe.
    @Published private(set) var isFuseOn = false

    /// The observable mirror of the pairing policy. The truth is in `IdentityMappingStore` (the
    /// `chat.popopx.mesh.pairingPolicy` in UserDefaults); this only lets the Picker in `SettingsView` observe the change.
    @Published private(set) var pairingPolicy: MeshPairingPolicy = .manualConfirm

    let core: PopopxMeshChatCore
    let eventFeed: PopopxMeshChatEventFeed
    let engineBackend: PopopxMeshEngineBackend
    let mappingStore: IdentityMappingStore
    let bridge: PopopxOfflineBridge
    let pairing: ManualPairingManager
    let router: PopopxMessageRouter
    let eventObserver: PopopxEventObserver
    let stateSource: PopopxMeshStateSource
    let healthMonitor: BluetoothHealthMonitor
    let killSwitch: PopopxMeshKillSwitch
    let bannerModel: PopopxMeshBannerModel
    let timelineModel: PopopxMeshTimelineModel
    /// The app's one group mirror. Both group mount sites take this; a second instance would be a
    /// second hub subscription and a second copy of a list that only the store can answer for.
    let groupsModel: PopopxMeshGroupsModel
    /// The app's one plaza mirror, for the same reason as `groupsModel`: the pushed plaza pages mount
    /// inside a destination builder, and a model built there is rebuilt — empty and never started — on
    /// every recompute of the hosting body.
    let plazaModel: PopopxMeshPlazaModel
    let reverseBridge: PopopxMeshReverseBridgeComponent
    let panicWipe: PopopxPanicWipeManager
    /// Module 5's ledger of sends that have no chat database row yet. The runtime owns the instance so
    /// the router, the composer and the reload path all read and write one file instead of three.
    let optimisticOutbox: PopopxMeshOptimisticOutbox

    private var fuseMirror: AnyCancellable?
    private var profileMirror: AnyCancellable?
    private var foregroundMirror: NSObjectProtocol?
    private var bootstrapped = false

    private init() {
        // Module 1 cannot know this app's container, so it leaves the Documents directory to the host --
        // and the injection has to happen before anything below computes a URL from it. The
        // FileManager form (rather than `URL.documentsDirectory`, which is iOS 16) is the same
        // directory and keeps this file's iOS 15 floor.
        if let documents = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first {
            PopopxMeshPaths.setDocumentsDirectory(documents)
        }

        let core = PopopxMeshChatCore()
        let feed = PopopxMeshChatEventFeed()
        let backend = PopopxMeshEngineBackend()
        let store = IdentityMappingStore.shared
        let bridge = PopopxOfflineBridge(core: core, store: store)
        let pairing = ManualPairingManager(outbound: backend, bridge: bridge, store: store)
        let optimisticOutbox = PopopxMeshOptimisticOutbox()
        let router = PopopxMessageRouter(
            core: core,
            outbound: backend,
            store: store,
            queueURL: PopopxMeshPaths.unacknowledgedQueueURL(),
            recordsURL: PopopxMeshPaths.meshDirectory().appendingPathComponent(Self.offlineRecordsFileName),
            optimisticOutbox: optimisticOutbox,
            eventHub: .shared,
            onOptimisticPhase: { messageId, phase in
                Task { @MainActor in
                    PopopxOptimisticOutbound.applyRouterPhase(messageId: messageId, phase: phase)
                }
            },
            canFlushOutboundQueue: { PopopxChatFlushGate.shared.canFlush },
            bridgeAckRetrier: PopopxMeshReverseHost.bridgeAckRetrier
        )
        let observer = PopopxEventObserver(feed: feed, store: store, router: router)
        let stateSource = PopopxMeshStateSource.shared
        let healthMonitor = BluetoothHealthMonitor.shared
        // While the user has not saved a Cabin name of their own, the mesh advertises the Messages
        // profile's display name and follows it live (the Android build's semantics). Injected as a
        // provider because the profile loads after this object is built and can change at any time.
        let profileName: @MainActor () -> String? = {
            ChatModel.shared.currentUser?.profile.displayName
        }
        let killSwitch = PopopxMeshKillSwitch(
            engine: backend,
            healthMonitor: healthMonitor,
            pairing: pairing,
            interface: stateSource,
            profileName: profileName
        )
        let bannerModel = PopopxMeshBannerModel(
            pairing: pairing,
            binding: store,
            routing: router,
            source: stateSource
        )
        let timelineModel = PopopxMeshTimelineModel(source: stateSource, routing: router)
        // The one group mirror, held here rather than built by the view. `MeshGroupsView` used to take
        // `outbound`/`source`/`hub` and construct its own model inside the mount site, which is a
        // `navigationDestination` builder: the Cabin recomputes its body every 2 seconds, so every
        // recompute swapped in a model with an empty list and no subscription, and `.onAppear` never
        // re-fired to start it. A created group therefore flashed on screen and vanished.
        let groupsModel = PopopxMeshGroupsModel(outbound: backend, source: stateSource, hub: .shared)
        // The one plaza mirror, for exactly the reason above: the two pushed entries (`PopopxCabinRoute.plaza`
        // and `PopopxAddFriendRoute.meshPlaza`) mount `MeshPlazaView` inside a `navigationDestination`
        // builder through the convenience init, so every recompute of the hosting body — the Cabin's own
        // 2-second tick, or a keystroke in the Add Friend link field — replaced the model with a fresh one
        // that `.onAppear` never started again. That page then showed an empty square it could never
        // fill, while the same screen on Tab 3 (held by `@StateObject`) worked.
        let plazaModel = PopopxMeshPlazaModel(
            outbound: backend,
            source: stateSource,
            nicknameApplier: killSwitch,
            profileName: profileName
        )
        // The promise of the red line "zero database modifications" (POPOPX_MESH_PROMPT.md clause I.5) is visible here: `applicationDatabaseURL` is left nil,
        // so the SQLCipher chat database path is never handed to this manager, and not even its size is ever read.
        let panicWipe = PopopxPanicWipeManager(
            radio: [backend, healthMonitor, pairing],
            keys: backend,
            mapping: store,
            inMemoryMirrors: [stateSource, bannerModel, timelineModel, groupsModel, plazaModel],
            meshDirectory: PopopxMeshPaths.meshDirectory(),
            applicationDatabaseURL: nil,
            termination: PopopxPanicWipeManager.processExit,
            // The recorder is not only an observer: it purges the two plaintext media caches
            // (`<tmp>/popopx/popopx_media` and `…/popopx_unpacked`) on every callback, so the confirm
            // sentence has to say so. `PopopxMediaWipeRecorder.panicWipeDidStart` is where that runs.
            recorder: PopopxMediaWipeRecorder(),
            hostDisclosedEffects: [
                "clear the app's temporary media copies",
                "erase saved personal memories",
                "erase downloaded on-device AI models and their decryption key"
            ],
            hostPurges: [PopopxPersonalMemoryStore.shared, PopopxMNNModelManager.shared]
        )

        self.core = core
        self.eventFeed = feed
        self.engineBackend = backend
        self.mappingStore = store
        self.bridge = bridge
        self.pairing = pairing
        self.router = router
        self.eventObserver = observer
        self.stateSource = stateSource
        self.healthMonitor = healthMonitor
        self.killSwitch = killSwitch
        self.bannerModel = bannerModel
        self.timelineModel = timelineModel
        self.groupsModel = groupsModel
        self.plazaModel = plazaModel
        self.optimisticOutbox = optimisticOutbox
        self.reverseBridge = PopopxMeshReverseBridgeComponent()
        self.panicWipe = panicWipe
        self.isFuseOn = killSwitch.persistedIsEnabled

        // Mirrors the fuse. Any path that flips this switch -- the Toggle on this page, `MeshPrivacySettingsView`'s own
        // @AppStorage + `setFuseEnabled`, the plaza's nickname restart -- all update one and the same truth.
        self.fuseMirror = killSwitch.$isEnabled.removeDuplicates().sink { [weak self] enabled in
            Task { @MainActor in
                self?.isFuseOn = enabled
                // OFF withdraws the gate, so an armed confirmation would leave the Me row saying
                // "Waiting for confirmation" with nothing left to answer it.
                if !enabled { self?.panicWipe.cancelConfirmation() }
            }
        }

        // A profile rename (or an account switch) while no Cabin override is saved reaches the
        // mesh without a screen being open: the advertised name is read only at `start`, so this
        // restarts the fuse, and the plaza composer follows the new value.
        self.profileMirror = ChatModel.shared.$currentUser
            .map { $0?.profile.displayName ?? "" }
            .removeDuplicates()
            .sink { [weak self] _ in
                Task { @MainActor in
                    guard let self else { return }
                    self.plazaModel.followProfileName()
                    await self.killSwitch.followProfileName()
                }
            }
    }

    // MARK: Launch

    /// Called once, at app launch, from the root view's `.task`.
    ///
    /// OFF is off: `restoreOnLaunch()` stops every component first (idempotent, and the point is that a
    /// switch left on by a crashed session cannot keep a half-initialized radio) and then returns
    /// without starting anything. Nothing here opens a socket, a Keychain item or a CB object either —
    /// the objects above were built, not started.
    func bootstrap() async {
        guard !bootstrapped else { return }
        bootstrapped = true

        // Connectivity is a fact the mesh needs before any of its own views exist: an island is built
        // from Settings, and the router's channel choice, the reverse bridge's registration tick and the
        // status banner all read the same shared monitor. Booting it here rather than from whichever
        // view happened to ask first is what keeps "offline" a measurement instead of a default.
        let localCreationGate = PopopxOnboardingLocalCreationGate.shared
        if localCreationGate.isDeferred {
            // A fresh install has no active user yet: hold the mesh state monitor until the local
            // profile is persisted so its path monitor cannot contend with `createActiveUser`.
            localCreationGate.whenReleased {
                Task { await NetworkStateMonitor.shared.startIfNeeded() }
            }
        } else {
            await NetworkStateMonitor.shared.start()
        }
        // A radio change made in Settings — the Airplane Mode flip that creates an island — happens while
        // this process is suspended, and a path monitor can carry the reading it made before that.
        // Coming back to the foreground is the moment to ask the system again. The same argument is
        // stronger for Bluetooth: CoreBluetooth only reports changes, so a transport that cached
        // `.poweredOff` while its delegates were detached keeps saying 蓝牙已关闭 after the user turns
        // the radio on from Control Center, with no event left to correct it.
        foregroundMirror = NotificationCenter.default.addObserver(
            forName: UIApplication.didBecomeActiveNotification,
            object: nil,
            queue: .main
        ) { _ in
            Task { await NetworkStateMonitor.shared.refresh() }
            Task {
                guard PopopxMeshFuse.isOn else { return }
                await PopopxMeshEngine.shared.reprobeRadio()
            }
        }

        PopopxMeshAppBridgeDeliverer.shared.register { envelope in
            await PopopxMeshBridgeProductionDelivery.deliver(envelope)
        }
        // Stranger SMP delivery seam: the registered production handler derives the connectable
        // link from the delivery header, hides the temporary contact/connection it opens and
        // destroys it once the delivery settles (`PopopxBlindRelaySilentHostDriver`).
        PopopxAnonymousSMPTransport.shared.register(
            PopopxBlindRelayProductionHandler(
                host: PopopxBlindRelaySilentHostDriver.shared,
                routes: PopopxBlindRelayHiddenRoutes.shared
            )
        )
        PopopxMeshLog.bridge.notice("PopopxAnonymousSMPTransport blind relay handler registered")

        if PopopxMeshKillSwitch.enabledDefaultsKey != PopopxMeshFuse.defaultsKey {
            PopopxMeshLog.store.error(
                "❌ fuse key drift: package says \(PopopxMeshKillSwitch.enabledDefaultsKey, privacy: .public), the app's copy says \(PopopxMeshFuse.defaultsKey, privacy: .public)"
            )
        }

        // The host-built components join the fuse. `register` does NOT start them — the kill
        // switch only starts a newcomer when the switch is already on, which is the case that would
        // otherwise leave them running behind an off switch.
        await killSwitch.register(PopopxMeshSwitchedComponent(name: "meshRouter", role: .radio, component: router))
        await killSwitch.register(PopopxMeshSwitchedComponent(name: "chatEventObserver", role: .interface, component: eventObserver))
        await killSwitch.register(PopopxMeshSwitchedComponent(name: "pairingBanner", role: .interface, component: bannerModel))
        await killSwitch.register(PopopxMeshSwitchedComponent(name: "meshTimeline", role: .interface, component: timelineModel))
        // The groups mirror is on the fuse for the same reason the plaza is: the store can only be read
        // while the engine exists, so a mirror mounted while the switch was off must be re-read when it
        // moves, not left showing an empty list until the pane is reopened.
        await killSwitch.register(PopopxMeshSwitchedComponent(name: "meshGroups", role: .interface, component: groupsModel))
        // Same treatment for the plaza mirror now that one instance serves all three mount sites: with the
        // switch off there is no flood to read, and a timeline that keeps the neighbours it heard before
        // the switch moved is claiming a reach this device no longer has.
        await killSwitch.register(PopopxMeshSwitchedComponent(name: "meshPlaza", role: .interface, component: plazaModel))
        await killSwitch.register(PopopxMeshSwitchedComponent(name: "reverseMeshBridge", role: .interface, component: reverseBridge))

        pairingPolicy = await mappingStore.pairingPolicy
        await killSwitch.restoreOnLaunch()
        isFuseOn = killSwitch.isEnabled
        if isFuseOn {
            // The mesh was already on when this launch restored it: keep the anonymous blind relay
            // linked on with it unless the owner explicitly switched the relay off.
            PopopxMeshAdvancedSettings.enableAnonymousRelayWhenMeshTurnsOn()
        }
        // A hidden blind-relay route persisted before a relaunch may already be past its TTL; sweep
        // it before anything else so the temporary contact it opened is deleted, not only hidden.
        await PopopxBlindRelaySilentHostDriver.shared.sweepExpiredRoutes()
        let mounted = killSwitch.componentNames.joined(separator: " ")
        PopopxMeshLog.route.notice(
            "🧵 mesh glue ready: fuse=\(self.isFuseOn, privacy: .public), components=\(mounted, privacy: .public)"
        )
    }

    // MARK: The switch

    /// The settings page's Toggle writes through this. It is synchronous because a SwiftUI `Binding`
    /// setter cannot await; the transition it schedules is the kill switch's own, which is where this
    /// app-side layer persists the key (the package's `MeshPrivacySettingsView` lands on the same switch with an `@AppStorage` of the same name).
    func requestFuse(_ enabled: Bool) {
        guard enabled != killSwitch.isEnabled else { return }
        Task { await self.setFuse(enabled) }
    }

    /// Turn it on or off directly. ON takes a clean start; OFF takes a complete stop, and it can be done over again.
    /// Turning it on also links the anonymous blind relay on, unless the owner already switched it off.
    func setFuse(_ enabled: Bool) async {
        if enabled {
            PopopxMeshAdvancedSettings.enableAnonymousRelayWhenMeshTurnsOn()
        }
        await killSwitch.setEnabled(enabled)
        isFuseOn = killSwitch.isEnabled
    }

    /// The pairing policy. Writes go through module 1's own setter (it updates UserDefaults and the log together), and the mirror updates first, so
    /// the Picker does not bounce back because of one actor hop.
    func setPairingPolicy(_ policy: MeshPairingPolicy) {
        pairingPolicy = policy
        Task { await self.mappingStore.updatePairingPolicy(policy) }
    }

    // MARK: Deferred queue flush

    /// Replays the offline queue the network-restore edge had to defer while the chat store was
    /// closed (`PopopxChatFlushGate`). Called once the store is open and the app is active again.
    func resumeOutboundQueueFlush() async {
        let flushed = await router.resumeQueueFlushIfNeeded()
        if flushed > 0 {
            PopopxMeshLog.route.notice(
                "📤 resumed queue flush: \(flushed, privacy: .public) message(s) sent"
            )
        }
    }

    // MARK: The read-only bypass of module 6

    /// The only mesh entry into `processReceivedMsg`: called once each by `.contactConnected` and `.contactSndReady`.
    ///
    /// **Nonisolated, and synchronous on purpose.** It runs on the chat core's receive pump, so it must
    /// not await the observer (that would let a slow store stall message delivery for the whole app) and
    /// must not change, delay, reorder or swallow anything the pump already does. It therefore: reads
    /// the fuse key synchronously (with the fuse off it does not even create a `Task`), reduces the
    /// event to the four facts module 6 needs, and hops into its own `Task`. The observer consumes them
    /// from its own subscription, in the order the core sent them.
    nonisolated static func feedSessionEvent(kind: PopopxChatSessionEventKind, user: UserRef, contact: Contact) {
        guard PopopxMeshFuse.isOn else { return }
        // `tempConnId` is deliberately nil. At this moment the app's `contact.activeConn` is the
        // *finished* connection, and in the SMP id space that number can collide with a pending
        // connection's; handing it over would let the observer upgrade somebody else's pairing. The
        // observer's own tie-break — mesh key, then the sole pending row, refuse when there is more
        // than one -- is the safe path, and it is module 6's documented one.
        let event = PopopxChatSessionEvent(
            kind: kind,
            contactId: contact.contactId,
            tempConnId: nil,
            peerMeshPublicKeyHex: nil,
            userRef: user.localDisplayName,
            nickname: contact.profile.displayName
        )
        Task { await PopopxMeshRuntime.shared.publish(event) }
    }

    /// Hands one event to the bypass. Nothing in here awaits the observer: `publish` only yields into an
    /// unbounded buffer, and the observer does its actor work on its own task.
    func publish(_ event: PopopxChatSessionEvent) {
        eventFeed.publish(event)
    }
}

// MARK: - The host-built components as fuse components

// The package wrote the bindings of `PopopxMeshSwitchable` onto its own singletons (module 1/3/4/7). The three the host creates -- module 5's
// router, module 6's observer and the banner's model -- are not in the package, so the bindings live in this layer; they only call the lifecycle methods each one already has
// and add no state. The banner model is @MainActor while all the protocol's requirements are `async`, so the isolation can be skipped here
// -- the very same pattern as the one `PopopxMeshStateSource` itself uses in the package.

extension PopopxMessageRouter: @retroactive PopopxMeshSwitchable {
    public func meshSwitchDidTurnOn(nickname: String?) async {
        await start()
    }

    public func meshSwitchDidTurnOff() async {
        await stop()
    }
}

extension PopopxEventObserver: @retroactive PopopxMeshSwitchable {
    public func meshSwitchDidTurnOn(nickname: String?) async {
        await startObserving()
    }

    public func meshSwitchDidTurnOff() async {
        stopObserving()
    }
}

extension PopopxMeshBannerModel: @retroactive PopopxMeshSwitchable {
    public func meshSwitchDidTurnOn(nickname: String?) async {
        start()
    }

    public func meshSwitchDidTurnOff() async {
        stop()
    }
}

extension PopopxMeshTimelineModel: @retroactive PopopxMeshSwitchable {
    public func meshSwitchDidTurnOn(nickname: String?) async {
        start()
    }

    public func meshSwitchDidTurnOff() async {
        stop()
    }
}

/// The three routing facts module 7 needs. The package says the host "can satisfy it in an extension", but module 5 left both `network`/`store`
/// as private lets, so this can only be an implementation rather than a forward. The objects used are the same singletons the router was constructed with,
/// so the answers will not fork away from its own judgement.
extension PopopxMessageRouter: @retroactive PopopxMeshRoutingObserving {
    public func isPublicNetworkAvailable() async -> Bool {
        await NetworkStateMonitor.shared.isConnectedNow()
    }

    public func pendingRelayMessageIDs() async -> Set<String> {
        Set(pendingMessages().map(\.messageId))
    }

    public func isContactBound(forMeshPublicKeyHex meshPublicKeyHex: String) async -> Bool {
        await IdentityMappingStore.shared.mapping(forMeshPublicKeyHex: meshPublicKeyHex)?.contactId != nil
    }

    /// Ruling 1's read side: the pairs the flushes left behind, so module 7 can collapse an offline copy
    /// against the row the app stored. The router's accessor is named `recorded…` for exactly this
    /// call: written as `flushedAppChatItemIDs()` it resolves to the requirement this function is, and
    /// the compile of the harness copy caught the recursion before any device could.
    public func flushedAppChatItemIDs() async -> [String: Int64] {
        recordedFlushedAppChatItemIDs()
    }
}

/// The app's own rendered rows, in the shape module 7's merge takes (ruling 1).
///
/// The strip deduplicates against this: a mesh row whose pair points at one of these ids is the same
/// message the list already draws, so it is not drawn again. Without it the app stream is empty, every
/// mesh row looks offline-only, and a recovered message shows as a bubble *and* a strip row.
///
/// Fed from `ItemsModel.reversedChatItems` rather than from `mergedItems`: the merged list groups and
/// hides rows behind the reveal state, and an item the user has collapsed is still an item the app has,
/// which is the only property the merge cares about.
///
/// Lives here rather than in a new file because the red line "scripts are strictly forbidden from modifying the .pbxproj project file directly" means a file
/// the package does not own only compiles if the project already lists it.
@MainActor enum PopopxMeshApplicationStream {
    /// How many of a chat's newest rows it contributes. The strip draws three mesh-only rows and the
    /// pairs it collapses are the messages that just went out, so the window covers everything that can
    /// collide; `PopopxMeshStateSource.defaultCapacity` is the same idea on the mesh side. Older rows
    /// would only make every list change cost a longer map.
    static let maxRowsPerChat = 128

    static func rows(from items: [ChatItem]) -> [PopopxMeshTimelineMessage] {
        var rows: [PopopxMeshTimelineMessage] = []
        rows.reserveCapacity(maxRowsPerChat)
        // Newest-first, and filled until the cap: `reversedChatItems` puts the newest message at index
        // 0, which is the order the app's own scroll view renders in.
        for item in items {
            if rows.count >= maxRowsPerChat { break }
            // Incoming SMP rows carry the core-generated shared id on the wire; map them onto it so
            // the merged timeline collapses them with an offline BLE row that used the same id.
            let rawSharedMsgId = item.chatDir.sent ? nil : item.meta.itemSharedMsgId?
                .trimmingCharacters(in: .whitespacesAndNewlines)
            let messageID = (rawSharedMsgId?.isEmpty == false) ? rawSharedMsgId! : String(item.id)
            rows.append(
                PopopxMeshTimelineMessage.application(
                    messageID: messageID,
                    timestamp: item.meta.itemTs,
                    text: item.text,
                    direction: item.chatDir.sent ? .outgoing : .incoming
                )
            )
        }
        return rows
    }
}

// MARK: - The mounts

/// The hidden path required by the red line "zero-disruption UI mounting" (POPOPX_MESH_PROMPT.md clause I.5), mounted once on the app's root view.
///
/// The package's own `popopxPanicWipeTrigger(_:)` would be the one-line mount, and it is not used here
/// for one reason: it has to be either present or absent, and branching on the fuse *outside* the
/// content would change the root view's structural identity every time the switch flips — which throws
/// away every `@State` in the app. So the modifier is always attached. While the fuse is on the gate
/// is mounted, because the confirmation card has to be able to present on any screen -- including
/// the Me page, whose tab bar is visible and whose red row is one of the two documented ways to arm
/// the wipe. What yields to other controls is only the invisible 44 pt trigger: with the fuse off
/// nothing is drawn, and with a control under the corner the trigger is left out, so it is never a
/// hit target. The package's `PopopxPanicWipeGate` still owns the gesture, the
/// 1-second triple-tap test, the confirmation sheet and the wipe order -- here only its existence is decided.
///
/// The overlay is the frontmost view of the whole app and the trigger's `Color.clear` + a tap gesture
/// CLAIMS its square, so the condition that decides whether the trigger exists is load-bearing. It is
/// the one rule "never take over a tap a control of the app can use", and three bottom-trailing
/// occupants are measured against it (iPhone 17 Pro, iOS 26.4; trigger square at (349,787,45,45) in
/// full-app coordinates, i.e. the 44 pt corner plus its 8 pt inset):
///
/// - The keyboard (`PopopxKeyboardObserver.isVisible`): when it rises the corner rises with it and
///   lands on the composer's send key (the "Launch" of `PopopxCabinView` and the send key of the chat
///   room are both in that one cell). With the fuse on, the first tap of every send was eaten by the
///   wipe counter -- the real-device reports "Cabin: tapping Launch does nothing" and "private note:
///   tapping send does nothing" were this one root cause, neither composer was broken.
/// - An open conversation (`ChatModel.chatId != nil`): the composer owns that cell with or without
///   the keyboard. Measured 2026-11-28: the idle composer's live-message button reports
///   (361,801,21,21) and a staged attachment's send button (356,797,29,29) -- both entirely inside
///   the square, and with the keyboard down neither tap did anything, which is how a staged photo
///   could not be sent at all. The keyboard guard alone never covered this state.
/// - The tab bar (`PopopxTabBarPresence.isVisible`): its Me cell reports (324,792,76,48) and its
///   right half lies under the square; a tap there reached neither the tab nor anything else (the
///   left half of the same cell navigates, which is the control that proved the corner swallowed it).
///
/// With all three yielded to, the corner still arms the fuse wherever a pushed screen leaves it
/// empty, and the fuse's two documented entry points -- the brand-mark triple-tap (top bar and Me
/// page) and the red row on the Me page -- are unaffected at any moment.
@MainActor
struct PopopxMeshPanicWipeMount: ViewModifier {
    @ObservedObject private var runtime = PopopxMeshRuntime.shared
    @ObservedObject private var keyboard = PopopxKeyboardObserver.shared
    @ObservedObject private var chatModel = ChatModel.shared
    @ObservedObject private var tabBar = PopopxTabBarPresence.shared

    func body(content: Content) -> some View {
        content
            .background { PopopxTabBarProbe().frame(width: 0, height: 0) }
            .overlay(alignment: .bottomTrailing) {
                if runtime.isFuseOn {
                    PopopxPanicWipeGate(
                        runtime.panicWipe,
                        title: NSLocalizedString("Erase offline mesh data now", comment: "Me: panic wipe row"),
                        cancelTitle: NSLocalizedString("Cancel", comment: "panic wipe confirmation"),
                        slideTitle: NSLocalizedString("Slide to erase", comment: "panic wipe slide"),
                        slideConfirmedTitle: NSLocalizedString("Release to erase", comment: "panic wipe slide"),
                        slideHint: NSLocalizedString("Slide all the way to erase. Releasing early cancels.", comment: "panic wipe slide hint"),
                        // The card must be able to present anywhere -- the Me row that arms the wipe
                        // sits on a screen whose tab bar is visible. Only the invisible corner
                        // target yields to controls that already own that corner.
                        showsTrigger: !keyboard.isVisible && chatModel.chatId == nil && !tabBar.isVisible
                    ) {
                        // Full-window and untouchable: the gate's confirmation card is proposed the
                        // screen size and centres there. A 44 pt placeholder sized the whole gate,
                        // which laid the card out past the right edge; this canvas passes taps
                        // through, so the only hit target the gate adds is its own 44 pt trigger.
                        Color.clear
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                            .allowsHitTesting(false)
                    }
                }
            }
    }
}

/// Whether the app's tab bar is on screen, so the mount above can yield the corner to it.
///
/// Read from the live `UITabBar` instead of a flag each screen would have to maintain: screens hide
/// the bar with `.toolbar(.hidden, for: .tabBar)`, declared per destination (ChatsListView.swift:334,
/// 341, 351, `PopopxCabinView.swift:617, 1964`, ...), and a screen that forgot to report itself would
/// be exactly the dead corner this exists to prevent. KVO on `isHidden` follows the system's own
/// show/hide, whichever line declared it.
@MainActor
final class PopopxTabBarPresence: ObservableObject {
    static let shared = PopopxTabBarPresence()

    @Published private(set) var isVisible = false

    private var observation: NSKeyValueObservation?
    private weak var observedBar: UITabBar?

    /// True when no bar has been found yet, so the probe can keep retrying the first frames.
    var needsAttach: Bool { observedBar == nil }

    private init() {}

    func attach(to window: UIWindow?) {
        guard let window else { return }
        guard let bar = Self.firstTabBar(in: window) else { return }
        if bar === observedBar {
            update(bar)
            return
        }
        observedBar = bar
        observation = bar.observe(\.isHidden, options: [.initial, .new]) { [weak self] bar, _ in
            let visible = !bar.isHidden && bar.window != nil
            DispatchQueue.main.async { self?.isVisible = visible }
        }
    }

    private func update(_ bar: UITabBar) {
        let visible = !bar.isHidden && bar.window != nil
        if isVisible != visible { isVisible = visible }
    }

    private static func firstTabBar(in window: UIWindow) -> UITabBar? {
        var found: UITabBar?
        func walk(_ view: UIView) {
            if found != nil { return }
            if let bar = view as? UITabBar {
                found = bar
                return
            }
            for sub in view.subviews { walk(sub) }
        }
        walk(window)
        return found
    }
}

/// Zero-sized carrier that hands the mount's window to `PopopxTabBarPresence`. A representable rather
/// than UIKit introspection from the modifier because `didMoveToWindow` is the one callback that both
/// guarantees a window and repeats when the scene's window changes. The first layout pass can beat the
/// tab bar's creation, so a missing bar is retried for a few seconds before giving up (the mount then
/// behaves exactly as before this probe existed).
private struct PopopxTabBarProbe: UIViewRepresentable {
    func makeUIView(context: Context) -> UIView {
        let view = ProbeView()
        view.isUserInteractionEnabled = false
        return view
    }

    func updateUIView(_ uiView: UIView, context: Context) {
        (uiView as? ProbeView)?.attach()
    }

    final class ProbeView: UIView {
        private var attempts = 0

        override func didMoveToWindow() {
            super.didMoveToWindow()
            attempts = 0
            attach()
        }

        func attach() {
            PopopxTabBarPresence.shared.attach(to: window)
            guard PopopxTabBarPresence.shared.needsAttach, attempts < 10 else { return }
            attempts += 1
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self] in
                self?.attach()
            }
        }
    }
}

/// Whether the keyboard is present, answered with an in-process observer; SwiftUI has no such environment value, and it must be able to flip within one layout pass.
/// Only the three will-show/will-hide/did-hide notifications are observed -- all we need is the boolean "currently occupied by the keyboard",
/// not the height, and no synchronisation with any view's animation.
@MainActor
final class PopopxKeyboardObserver: ObservableObject {
    static let shared = PopopxKeyboardObserver()

    @Published private(set) var isVisible = false

    private init() {
        let center = NotificationCenter.default
        center.addObserver(self, selector: #selector(shown), name: UIResponder.keyboardWillShowNotification, object: nil)
        center.addObserver(self, selector: #selector(hidden), name: UIResponder.keyboardWillHideNotification, object: nil)
        center.addObserver(self, selector: #selector(hidden), name: UIResponder.keyboardDidHideNotification, object: nil)
    }

    @objc private func shown() { isVisible = true }

    @objc private func hidden() { isVisible = false }
}

// MARK: - Mac node artifact intake
//
// The three functions that turn a delivered `feed.json` into Discover content. They live here, in the
// file that owns the event stream, rather than in the Discover module, because the decisions they make
// are about *this chat item*: which conversation it came from, whether its bytes are on this device
// yet, and where they are once they are. What the bytes mean is entirely the wire layer's business.

/// The value-only half of the auto-receive gate, answered before anything is asked of the main actor:
/// a direct chat, an XFTP file still waiting for its bytes, and the name and size a node publishes.
///
/// Deliberately not folded into `ChatItem.autoReceiveFile()`: that function *is* the media privacy
/// switch (`privacyAcceptImagesGroupDefault`) and has to keep answering to it alone. A node artifact is
/// not media, and asking the user to allow automatic image receipt in order to see the content their
/// own Mac publishes would be the wrong consent in both directions.
///
/// `fromBoundNode` is fixed to true here because this function cannot read the binding: the sender's
/// identity is the other half of the question, checked on the main actor by
/// `DiscoverSubscriptionManager.nodeFeedSenderBound`, and the call site requires both.
private func popopxNodeFeedArtifact(_ cInfo: ChatInfo, _ cItem: ChatItem) -> CIFile? {
    guard cInfo.chatType == .direct, let file = cItem.file,
          file.fileStatus == .rcvInvitation, file.fileProtocol == .xftp else { return nil }
    return PopopxNodeFeedWire.shouldAutoReceive(
        fileName: file.fileName, byteCount: file.fileSize, alreadyReceived: false, fromBoundNode: true
    ) ? file : nil
}

/// The same question after XFTP wrote the bytes. Asked again rather than trusted from the first
/// answer, because a completion can also belong to a file the user opened themselves, and this is the
/// only place that decides whether *these* bytes go into the Discover data source.
private func popopxNodeFeedArtifact(_ aChatItem: AChatItem) -> CIFile? {
    guard aChatItem.chatInfo.chatType == .direct, let file = aChatItem.chatItem.file,
          file.fileProtocol == .xftp, file.fileStatus == .rcvComplete,
          file.loaded,
          PopopxNodeFeedWire.isArtifact(fileName: file.fileName, byteCount: file.fileSize)
    else { return nil }
    return file
}

/// Reads, verifies and stores one delivered feed, then deletes every byte of it this device kept.
///
/// The path is built the way the rest of the app builds it — from the file source the core recorded,
/// not from a name this function invented — and the plaintext, if the transport encrypted it, lands in
/// the temp directory and is removed on **every** exit, including the early ones. Nothing here
/// presents the file to the user: a share sheet for a document nobody asked to open is exactly what
/// the silent path is supposed to avoid, so the only outcome is what Discover shows afterwards.
@MainActor
private func ingestPopopxNodeFeed(_ aChatItem: AChatItem) {
    guard let file = popopxNodeFeedArtifact(aChatItem), let stored = file.fileSource else { return }
    let sourceURL = getAppFilePath(stored.filePath)
    let tempURL = getTempFilesDirectory().appendingPathComponent(stored.filePath)
    let encrypted = stored.cryptoArgs != nil
    defer {
        // The decrypted copy first, then the encrypted one: an artifact this device fetched for itself
        // has no reason to sit on disk afterwards, the signed content is now in the data source, and
        // the chat row keeps its file source so a later re-sync can still deliver it again.
        if encrypted { removeFile(tempURL) }
        cleanupFile(aChatItem)
    }
    let plainURL: URL
    if let cryptoArgs = stored.cryptoArgs {
        do {
            try decryptCryptoFile(fromPath: sourceURL.path, cryptoArgs: cryptoArgs, toPath: tempURL.path)
        } catch {
            logger.error("node feed: the delivered file could not be decrypted")
            return
        }
        plainURL = tempURL
    } else {
        plainURL = sourceURL
    }
    guard let data = try? Data(contentsOf: plainURL, options: [.uncached]) else {
        logger.error("node feed: the delivered file could not be read")
        return
    }
    _ = DiscoverSubscriptionManager.shared.ingest(feedData: data)
}

// MARK: - Channels artifact intake
//
// `channels.json` is delivered exactly like `feed.json` — same conversation, same XFTP lane —
// but it carries signed channel manifests instead of a Discover feed. The two predicates stay
// apart so neither file can ever be interpreted by the other module's parser.

private func popopxChannelsArtifact(_ cInfo: ChatInfo, _ cItem: ChatItem) -> CIFile? {
    guard cInfo.chatType == .direct, let file = cItem.file,
          file.fileStatus == .rcvInvitation, file.fileProtocol == .xftp else { return nil }
    return PopopxChannelsInbox.isArtifact(fileName: file.fileName, byteCount: file.fileSize)
        ? file : nil
}

private func popopxChannelsArtifact(_ aChatItem: AChatItem) -> CIFile? {
    guard aChatItem.chatInfo.chatType == .direct, let file = aChatItem.chatItem.file,
          file.fileProtocol == .xftp, file.fileStatus == .rcvComplete,
          file.loaded,
          PopopxChannelsInbox.isArtifact(fileName: file.fileName, byteCount: file.fileSize)
    else { return nil }
    return file
}

/// Reads and ingests one delivered artifact, then removes every byte of it this device kept —
/// the same decrypt-read-cleanup path as `ingestPopopxNodeFeed`. Verification happens inside
/// `PopopxChannelsInbox.ingestArtifact` (schema picks the channels or tips wire); this function
/// never decides whether an artifact is authentic.
@MainActor
private func ingestPopopxChannels(_ aChatItem: AChatItem) {
    guard let file = popopxChannelsArtifact(aChatItem), let stored = file.fileSource else { return }
    let sourceURL = getAppFilePath(stored.filePath)
    let tempURL = getTempFilesDirectory().appendingPathComponent(stored.filePath)
    let encrypted = stored.cryptoArgs != nil
    defer {
        if encrypted { removeFile(tempURL) }
        cleanupFile(aChatItem)
    }
    let plainURL: URL
    if let cryptoArgs = stored.cryptoArgs {
        do {
            try decryptCryptoFile(fromPath: sourceURL.path, cryptoArgs: cryptoArgs, toPath: tempURL.path)
        } catch {
            logger.error("channels: the delivered update could not be decrypted")
            return
        }
        plainURL = tempURL
    } else {
        plainURL = sourceURL
    }
    guard let data = try? Data(contentsOf: plainURL, options: [.uncached]) else {
        logger.error("channels: the delivered update could not be read")
        return
    }
    _ = PopopxChannelsInbox.shared.ingestArtifact(
        data: data, senderContactId: aChatItem.chatInfo.apiId
    )
}
