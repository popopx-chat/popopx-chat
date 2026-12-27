//
//  ErrorAlert.swift
//  POPOPXChat
//
//  Created by Levitating Pineapple on 20/07/2024.
//  Copyright © 2024 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//

import SwiftUI
import os

private let errorAlertLogger = Logger(subsystem: "com.popopxchat.popopx", category: "error-alert")

public let popopxConnectionFailureTitle = NSLocalizedString("Connection failed", comment: "alert title")
public let popopxConnectionFailureMessage = NSLocalizedString("Unable to connect right now. Please try again later.", comment: "alert message")

public struct ErrorAlert: Error {
    public let title: LocalizedStringKey
    public let message: LocalizedStringKey?

    public init(
        title: LocalizedStringKey,
        message: LocalizedStringKey? = nil
    ) {
        self.title = title
        self.message = message
    }

    public init<A: View>(
        title: LocalizedStringKey,
        message: LocalizedStringKey? = nil,
        @ViewBuilder actions: @escaping () -> A
    ) {
        self.title = title
        self.message = message
    }

    public init(_ title: LocalizedStringKey) {
        self = ErrorAlert(title: title)
    }

    public init(_ error: any Error) {
        errorAlertLogger.error("ErrorAlert code=\(String(describing: error), privacy: .private)")
        self = if let chatError = error as? ChatError {
            if let a = getNetworkErrorAlert(chatError) {
                ErrorAlert(title: "\(a.title)", message: a.message.map { "\($0)" })
            } else {
                ErrorAlert("\(chatErrorString(chatError))")
            }
        } else {
            ErrorAlert("\(popopxSanitizeUserErrorText(error.localizedDescription))")
        }
    }
}

extension LocalizedStringKey: @retroactive @unchecked Sendable { }

extension View {
    /// Bridges ``ErrorAlert`` to the generic alert API.
    /// - Parameters:
    ///   - errorAlert: Binding to the Error, which is rendered in the alert
    ///   - actions: View Builder containing action buttons.
    ///   System defaults to `Ok` dismiss error action, when no actions are provided.
    ///   System implicitly adds `Cancel` action, if a destructive action is present
    ///
    /// - Returns: View, which displays ErrorAlert?, when set.
    @ViewBuilder public func alert<A: View>(
        _ errorAlert: Binding<ErrorAlert?>,
        @ViewBuilder actions: (ErrorAlert) -> A = { _ in EmptyView() }
    ) -> some View {
        alert(
            errorAlert.wrappedValue?.title ?? "",
            isPresented: Binding<Bool>(
                get: { errorAlert.wrappedValue != nil },
                set: { if !$0 { errorAlert.wrappedValue = nil } }
            ),
            actions: {
                if let alert = errorAlert.wrappedValue { actions(alert) }
            },
            message: {
                if let message = errorAlert.wrappedValue?.message {
                    Text(message)
                }
            }
        )
    }
}

public func getNetworkErrorAlert(_ e: ChatError) -> (title: String, message: String?)? {
    switch e {
    case .errorAgent(.BROKER(_, .TIMEOUT)),
         .errorAgent(.BROKER(_, .NETWORK)),
         .errorAgent(.BROKER(_, .HOST)),
         .errorAgent(.BROKER(_, .TRANSPORT(.version))):
        return connectionFailureAlert(e)
    case let .errorAgent(.SMP(serverAddress, .PROXY(proxyErr))):
        errorAlertLogger.error("private routing error code=\(String(describing: e), privacy: .private) destination=\(serverAddress, privacy: .private)")
        return smpProxyErrorAlert(proxyErr)
    case let .errorAgent(.PROXY(proxyServer, relayServer, .protocolError(.PROXY(proxyErr)))):
        errorAlertLogger.error("private routing error code=\(String(describing: e), privacy: .private) proxy=\(proxyServer, privacy: .private) destination=\(relayServer, privacy: .private)")
        return proxyDestinationErrorAlert(proxyErr)
    default:
        return nil
    }
}

private func connectionFailureAlert(_ error: ChatError) -> (title: String, message: String)? {
    errorAlertLogger.error("connection failure code=\(String(describing: error), privacy: .private)")
    return (title: popopxConnectionFailureTitle, message: popopxConnectionFailureMessage)
}

private func smpProxyErrorAlert(_ proxyErr: ProxyError) -> (title: String, message: String?)? {
    switch proxyErr {
    case .BROKER(brokerErr: .TIMEOUT),
         .BROKER(brokerErr: .NETWORK),
         .BROKER(brokerErr: .HOST),
         .BROKER(brokerErr: .TRANSPORT(.version)):
        errorAlertLogger.error("forwarding server error code=\(String(describing: proxyErr), privacy: .private)")
        return (title: popopxConnectionFailureTitle, message: popopxConnectionFailureMessage)
    default:
        return nil
    }
}

private func proxyDestinationErrorAlert(_ proxyErr: ProxyError) -> (title: String, message: String?)? {
    switch proxyErr {
    case .BROKER(brokerErr: .TIMEOUT),
         .BROKER(brokerErr: .NETWORK),
         .BROKER(brokerErr: .HOST),
         .BROKER(brokerErr: .TRANSPORT(.version)),
         .NO_SESSION:
        errorAlertLogger.error("destination server error code=\(String(describing: proxyErr), privacy: .private)")
        return (title: popopxConnectionFailureTitle, message: popopxConnectionFailureMessage)
    default:
        return nil
    }
}

public func serverHostname(_ srv: String) -> String {
    parseServerAddress(srv)?.hostnames.first ?? srv
}

public func mtrErrorDescription(_ err: MTRError) -> LocalizedStringKey {
    switch err {
    case let .noDown(dbMigrations):
        "database version is newer than the app, but no down migration for: \(dbMigrations.joined(separator: ", "))"
    case let .different(appMigration, dbMigration):
        "different migration in the app/database: \(appMigration) / \(dbMigration)"
    }
}
