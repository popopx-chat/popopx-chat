//
//  PopopxChatFlushGate.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The one answer to "may the router flush its offline queue into the chat store right now?".
//
//  The router's restore flush is driven by `NWPathMonitor`: turning Airplane Mode off in Control
//  Center brings the path up while the app is suspended and the chat store is already closed
//  (`chatCloseStore()` in `_chatSuspended`). A send then failed with
//  `withTransaction: database closed` and popped "Error sending message" over a chat the user was
//  not even looking at. The router asks this gate first — closed means it only sets
//  `needsResumeFlush`, and the reopen side (`apiActivateChat` / `startChat`) hands the queue back
//  to the router once the store is open and the app is active again.
//
//  The gate lives in the package rather than in the app's `SuspendChat.swift` so its state
//  transitions are unit-testable without the chat-core bindings: the app drives it from
//  `AppChatState` (mapped onto `PopopxFlushAppState`) and from the store open/close sites.
//

import Foundation

/// The lifecycle states that decide whether an outbound queue flush is allowed — a mirror of the
/// app's `AppState`, so the gate can be driven by the app's `AppChatState` transitions.
public enum PopopxFlushAppState: Sendable, Equatable {
    case active
    case activating
    case bgRefresh
    case suspending
    case suspended
    case stopped
}

public final class PopopxChatFlushGate: @unchecked Sendable {
    public static let shared = PopopxChatFlushGate()

    private let lock = NSLock()
    private var storeOpen: Bool
    private var appState: PopopxFlushAppState

    /// A standalone gate for tests; the app uses `shared`, seeded by `AppChatState`.
    public init(storeOpen: Bool = false, appState: PopopxFlushAppState = .stopped) {
        self.storeOpen = storeOpen
        self.appState = appState
    }

    /// Read from the router's own actor, so it is lock-confined rather than actor-confined.
    /// True only while the app is in the foreground (`.active`) and the chat store is open — not
    /// `_suspendChat` (`.suspending`), `.activating`, `.bgRefresh` or `.stopped`.
    public var canFlush: Bool {
        lock.lock()
        defer { lock.unlock() }
        return storeOpen && appState == .active
    }

    /// The chat store finished opening: `initializeChat` with `.ok`, `startChat`, and
    /// `apiActivateChat` after `chatReopenStore()`.
    public func storeOpened() {
        lock.lock()
        storeOpen = true
        lock.unlock()
    }

    /// The store is closing or closed: `_suspendChat`, `_chatSuspended`, `terminateChat`, the
    /// duress wipe. A restore edge from here on is deferred, not sent.
    public func storeClosed() {
        lock.lock()
        storeOpen = false
        lock.unlock()
    }

    public func appStateChanged(_ state: PopopxFlushAppState) {
        lock.lock()
        appState = state
        lock.unlock()
    }
}
