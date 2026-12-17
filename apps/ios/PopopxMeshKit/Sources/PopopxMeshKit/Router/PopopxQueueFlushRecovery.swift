//
//  PopopxQueueFlushRecovery.swift
//  PopopxMeshKit
//
//  Copyright © 2026 POPOPX Chat. All rights reserved.
//  SPDX-License-Identifier: AGPL-3.0-only
//
//  The silent/alert decision for a failed send. A network-restore queue flush is not a send the
//  user initiated, so the failures it is expected to recover from — the store closed under it,
//  the chat or contact not ready, a transient broker transport failure — are requeued and logged
//  instead of popping "Error sending message". Everything else, and every ordinary user-initiated
//  send, still alerts.
//
//  The failure shape is reduced from the app's `ChatError` by the send path, so the decision table
//  lives here and is unit-testable without the chat-core bindings.
//

import Foundation

/// The shape of a failed send, reduced from the app's `ChatError`.
public enum PopopxQueueFlushFailure: Sendable, Equatable {
    public enum Broker: Sendable, Equatable {
        case network
        case timeout
        case rejected
    }

    /// `errorStore(.dBException(message))` — recoverable only when the message says the store closed.
    case databaseException(String)
    /// `error(.chatNotStarted)`
    case chatNotStarted
    /// `error(.contactNotReady)` / `errorStore(.contactNotReady)`
    case contactNotReady
    /// `errorAgent(.BROKER(_, error))`
    case broker(Broker)
    /// `errorAgent(.SMP(_, .PROXY(.BROKER(error))))`
    case smpProxyBroker(Broker)
    /// `errorAgent(.PROXY(_, _, .protocolError(.PROXY(.BROKER(error)))))`
    case proxyProtocolProxyBroker(Broker)
    /// A non-network protocol refusal (SMP protocol errors, proxy client errors).
    case protocolRejection
    /// Anything else.
    case other
}

public enum PopopxQueueFlushRecovery {
    /// Errors a network-restore queue flush is expected to hit and recover from on the next restore:
    /// the store closed under it (the flush raced the app going to the background), the chat is not
    /// started yet, the contact has no usable connection yet, or the transport failed transiently.
    /// The router requeues the message on any failure, so these stay silent instead of popping
    /// "Error sending message" for a send the user did not initiate.
    public static func isRecoverable(_ failure: PopopxQueueFlushFailure) -> Bool {
        switch failure {
        case let .databaseException(message):
            return message.localizedCaseInsensitiveContains("database closed")
        case .chatNotStarted, .contactNotReady:
            return true
        case .broker(.network), .broker(.timeout),
             .smpProxyBroker(.network), .smpProxyBroker(.timeout),
             .proxyProtocolProxyBroker(.network), .proxyProtocolProxyBroker(.timeout):
            return true
        case .broker(.rejected), .smpProxyBroker(.rejected), .proxyProtocolProxyBroker(.rejected),
             .protocolRejection, .other:
            return false
        }
    }

    /// The decision the send path makes on failure: silence only a queue flush
    /// (`silentRecoverableErrors`) and only for a recoverable failure; a user-initiated send or any
    /// other failure still alerts.
    public static func shouldSilenceSendFailure(
        silentRecoverableErrors: Bool,
        failure: PopopxQueueFlushFailure
    ) -> Bool {
        silentRecoverableErrors && isRecoverable(failure)
    }
}
