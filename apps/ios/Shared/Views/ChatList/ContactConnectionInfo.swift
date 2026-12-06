//
//  ContactConnectionInfo.swift
//  POPOPX (iOS)
//
//  Created by Evgeny on 06/10/2022.
//  Copyright © 2022 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//

import SwiftUI
import POPOPXChat

struct ContactConnectionInfo: View {
    @EnvironmentObject var m: ChatModel
    @EnvironmentObject var theme: AppTheme
    @Environment(\.dismiss) var dismiss: DismissAction
    @State var contactConnection: PendingContactConnection
    @State private var showShortLink: Bool = true
    @State private var alert: CCInfoAlert?
    @State private var localAlias = ""
    @State private var showIncognitoSheet = false
    @State private var toast = PopopxToastModel()
    @FocusState private var aliasTextFieldFocused: Bool

    enum CCInfoAlert: Identifiable {
        case deleteInvitationAlert
        case error(title: LocalizedStringKey, error: LocalizedStringKey?)

        var id: String {
            switch self {
            case .deleteInvitationAlert: return "deleteInvitationAlert"
            case let .error(title, _): return "error \(title)"
            }
        }
    }

    var body: some View {
        NavigationStack {
            let v = List {
                Group {
                    Text(contactConnection.initiated ? "You invited a contact" : "You accepted connection")
                        .font(.largeTitle)
                        .bold()
                        .padding(.bottom)

                    Text(contactConnectionText(contactConnection))
                }
                .listRowBackground(Color.clear)
                .listRowSeparator(.hidden)
                .listRowInsets(EdgeInsets(top: 0, leading: 0, bottom: 0, trailing: 0))
                .onTapGesture { aliasTextFieldFocused = false }

                Section {
                    if contactConnection.groupLinkId == nil {
                        settingsRow("pencil", color: theme.colors.secondary) {
                            TextField("Set contact name…", text: $localAlias)
                                .autocapitalization(.none)
                                .autocorrectionDisabled(true)
                                .focused($aliasTextFieldFocused)
                                .submitLabel(.done)
                                .onSubmit(setConnectionAlias)
                        }
                        .onTapGesture { aliasTextFieldFocused = true }
                    }

                    if contactConnection.initiated,
                       let connLinkInv = contactConnection.connLinkInv {
                        // A one-time invitation: the code is spent once it is accepted, so a link that
                        // only lives as long as the invitation costs nothing to rotate and gains the
                        // server address staying off the QR.
                        let form = PopopxInviteShareForm.make(from: connLinkInv, short: showShortLink)
                        POPOPXCreatedLinkQRCode(link: connLinkInv, short: $showShortLink, encodedURI: form.display)
                            .id("popopx-invitation-qrcode-\(form.display)")
                        incognitoEnabled()
                        shareLinkButton(form)
                        CopyLinkButton(link: form.display, toast: toast)
                    } else {
                        incognitoEnabled()
                    }
                } header: {
                    if let connLinkInv = contactConnection.connLinkInv, connLinkInv.connShortLink != nil {
                        ToggleShortLinkHeader(text: Text(""), link: connLinkInv, short: $showShortLink)
                    }
                } footer: {
                    sharedProfileInfo(contactConnection.incognito)
                        .foregroundColor(theme.colors.secondary)
                }

                Section {
                    Button(role: .destructive) {
                        alert = .deleteInvitationAlert
                    } label: {
                        Label("Delete connection", systemImage: "trash")
                            .foregroundColor(Color.red)
                    }
                }
            }
            .modifier(ThemedBackground(grouped: true))
            if #available(iOS 16, *) {
                v
            } else {
                // navigationBarHidden is added conditionally,
                // because the view jumps in iOS 17 if this is added,
                // and on iOS 16+ it is hidden without it.
                v.navigationBarHidden(true)
            }
        }
        .popopxToast(toast)
        .alert(item: $alert) { _alert in
            switch _alert {
            case .deleteInvitationAlert:
                return deleteContactConnectionAlert(contactConnection, success: { dismiss() })
            case let .error(title, error): return mkAlert(title: title, message: error)
            }
        }
        .onAppear {
            localAlias = contactConnection.localAlias
        }
        .onDisappear(perform: setConnectionAlias)
    }

    private func setConnectionAlias() {
        if localAlias == contactConnection.localAlias {
            aliasTextFieldFocused = false
            return
        }
        Task {
            let prevAlias = contactConnection.localAlias
            contactConnection.localAlias = localAlias
            do {
                if let conn = try await apiSetConnectionAlias(connId: contactConnection.pccConnId, localAlias: localAlias) {
                    await MainActor.run {
                        contactConnection = conn
                        m.updateContactConnection(conn)
                        dismiss()
                    }
                }
            } catch {
                logger.error("setContactAlias error: \(responseError(error))")
                contactConnection.localAlias = prevAlias
            }
        }
    }

    private func contactConnectionText(_ contactConnection: PendingContactConnection) -> LocalizedStringKey {
        contactConnection.viaContactUri
        ? (contactConnection.groupLinkId != nil
           ? "You will be connected to group when the group host's device is online, please wait or check later!"
           : "You will be connected when your connection request is accepted, please wait or check later!"
        )
        : "You will be connected when your contact's device is online, please wait or check later!"
    }

    @ViewBuilder private func incognitoEnabled() -> some View {
        if contactConnection.incognito {
            ZStack(alignment: .leading) {
                Image(systemName: "theatermasks.fill")
                    .frame(maxWidth: 24, maxHeight: 24, alignment: .center)
                    .foregroundColor(Color.indigo)
                    .font(.system(size: 14))
                HStack(spacing: 6) {
                    Text("Incognito")
                    Image(systemName: "info.circle")
                        .foregroundColor(theme.colors.primary)
                        .font(.system(size: 14))
                }
                .onTapGesture {
                    showIncognitoSheet = true
                }
                .padding(.leading, 36)
            }
            .sheet(isPresented: $showIncognitoSheet) {
                IncognitoHelp()
            }
        }
    }
}

private func shareLinkButton(_ form: PopopxInviteShareForm) -> some View {
    Button {
        showShareSheet(items: [form.display])
    } label: {
        Label("Share 1-time link", systemImage: "square.and.arrow.up")
    }
}

/// One tap puts the same code the QR encodes on the pasteboard (Android's `ShareLinkButton` copies
/// the identical `shareForm.display`, ContactConnectionInfoView.kt:168-180). The receipt is triple:
/// the row flips to a checkmark + "Copied" for two seconds, a light impact lands with the tap, and
/// the standard top capsule confirms what the pasteboard holds.
private struct CopyLinkButton: View {
    let link: String
    let toast: PopopxToastModel

    @State private var copied = false
    @State private var restoreTask: Task<Void, Never>?

    private static let copyLinkText = NSLocalizedString("Copy link", comment: "invite link copy button")
    private static let copiedText = NSLocalizedString("Copied", comment: "invite link copied toast")

    var body: some View {
        Button {
            UIPasteboard.general.string = link
            PopopxHaptics.impact(.light)
            toast.show(Self.copiedText, kind: .success)
            withAnimation(.easeOut(duration: 0.15)) { copied = true }
            restoreTask?.cancel()
            restoreTask = Task { @MainActor in
                try? await Task.sleep(for: .seconds(2))
                guard !Task.isCancelled else { return }
                withAnimation(.easeInOut(duration: 0.25)) { copied = false }
            }
        } label: {
            Label(copied ? Self.copiedText : Self.copyLinkText, systemImage: copied ? "checkmark" : "doc.on.doc")
                .contentTransition(.opacity)
        }
        .onDisappear { restoreTask?.cancel() }
    }
}

struct ContactConnectionInfo_Previews: PreviewProvider {
    static var previews: some View {
        ContactConnectionInfo(contactConnection: PendingContactConnection.getSampleData())
    }
}
