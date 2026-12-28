//
//  NewChatView.swift
//  POPOPX (iOS)
//
//  Created by spaced4ndy on 28.11.2023.
//  Copyright © 2023 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//
// Spec: spec/client/navigation.md

import SwiftUI
import POPOPXChat
import CodeScanner
import AVFoundation
import POPOPXChat
import PopopxMeshKit

struct SomeAlert: Identifiable {
    var alert: Alert
    var id: String
}

struct SomeActionSheet: Identifiable {
    var actionSheet: ActionSheet
    var id: String
}

struct SomeSheet<Content: View>: Identifiable {
    @ViewBuilder var content: Content
    var id: String
    var fraction = 0.4
}

private enum NewChatViewAlert: Identifiable {
    case newChatSomeAlert(alert: SomeAlert)
    var id: String {
        switch self {
        case let .newChatSomeAlert(alert): return "newChatSomeAlert \(alert.id)"
        }
    }
}

enum NewChatOption: Identifiable {
    case invite
    case connect

    var id: Self { self }
}

func showKeepInvitationAlert() {
    if let showingInvitation = ChatModel.shared.showingInvitation,
       !showingInvitation.connChatUsed {
        showAlert(
            NSLocalizedString("Keep unused invitation?", comment: "alert title"),
            message: NSLocalizedString("You can view invitation link again in connection details.", comment: "alert message"),
            actions: {[
                UIAlertAction(
                    title: NSLocalizedString("Keep", comment: "alert action"),
                    style: .default
                ),
                UIAlertAction(
                    title: NSLocalizedString("Delete", comment: "alert action"),
                    style: .destructive,
                    handler: { _ in
                        Task {
                            await deleteChat(Chat(
                                chatInfo: .contactConnection(contactConnection: showingInvitation.pcc),
                                chatItems: []
                            ))
                        }
                    }
                )
            ]}
        )
    }
    ChatModel.shared.showingInvitation = nil
}

// Spec: spec/client/navigation.md#NewChatView
struct NewChatView: View {
    @EnvironmentObject var m: ChatModel
    @EnvironmentObject var theme: AppTheme
    @State var selection: NewChatOption
    @State var showQRCodeScanner = false
    var onboarding: Bool = false
    /// A code handed over by another scanner host (the desktop pairing page): classified and
    /// routed once on first appearance, the same way a live scan would be.
    var initialScanText: String? = nil
    var onInitialScanConsumed: (() -> Void)? = nil
    @State private var invitationUsed: Bool = false
    @State private var connLinkInvitation: CreatedConnLink = CreatedConnLink(connFullLink: "", connShortLink: nil)
    @State private var showShortLink = true
    @State private var creatingConnReq = false
    @State var choosingProfile = false
    @State private var pastedLink: String = ""
    @State private var alert: NewChatViewAlert?
    @State private var contactConnection: PendingContactConnection? = nil

    var body: some View {
        VStack(alignment: .leading) {
            if !onboarding {
                Picker("New chat", selection: $selection) {
                    Label("1-time link", systemImage: "link")
                        .tag(NewChatOption.invite)
                    Label("Connect via link", systemImage: "qrcode")
                        .tag(NewChatOption.connect)
                }
                .pickerStyle(.segmented)
                .padding()
                .onChange(of: $selection.wrappedValue) { _, opt in
                    if opt == NewChatOption.connect {
                        showQRCodeScanner = true
                    }
                }
            }

            VStack {
                // it seems there's a bug in iOS 15 if several views in switch (or if-else) statement have different transitions
                // https://developer.apple.com/forums/thread/714977?answerId=731615022#731615022
                if case .invite = selection {
                    prepareAndInviteView()
                        .transition(.move(edge: .leading))
                        .onAppear {
                            createInvitation()
                        }
                }
                if case .connect = selection {
                    ConnectView(showQRCodeScanner: $showQRCodeScanner, pastedLink: $pastedLink, alert: $alert, onboarding: onboarding,
                                initialScanText: initialScanText, onInitialScanConsumed: onInitialScanConsumed)
                        .transition(.move(edge: .trailing))
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .modifier(ThemedBackground(grouped: true))
            .background(
                // Rectangle is needed for swipe gesture to work on mostly empty views (creatingLinkProgressView and retryButton)
                Rectangle()
                    .fill(theme.base == DefaultTheme.LIGHT ? theme.colors.background.asGroupedBackground(theme.base.mode) : theme.colors.background)
            )
            .animation(.easeInOut(duration: 0.3333), value: selection)
            .gesture(DragGesture(minimumDistance: 20.0, coordinateSpace: .local)
                .onChanged { value in
                    switch(value.translation.width, value.translation.height) {
                    case (...0, -30...30): // left swipe
                        if selection == .invite {
                            selection = .connect
                        }
                    case (0..., -30...30): // right swipe
                        if selection == .connect {
                            selection = .invite
                        }
                    default: ()
                    }
                },
                including: onboarding ? .subviews : .all
            )
        }
        .if(onboarding) { $0.navigationBarTitleDisplayMode(.inline) }
        .modifier(ThemedBackground(grouped: true))
        .onChange(of: invitationUsed) { _, used in
            if used && !(m.showingInvitation?.connChatUsed ?? true) {
                m.markShowingInvitationUsed()
            }
        }
        .onDisappear {
            if !choosingProfile {
                showKeepInvitationAlert()
                contactConnection = nil
            }
        }
        .alert(item: $alert) { a in
            switch(a) {
            case let .newChatSomeAlert(a):
                return a.alert
            }
        }
    }

    private func prepareAndInviteView() -> some View {
        ZStack { // ZStack is needed for views to not make transitions between each other
            if connLinkInvitation.connFullLink != "" {
                InviteView(
                    invitationUsed: $invitationUsed,
                    contactConnection: $contactConnection,
                    connLinkInvitation: $connLinkInvitation,
                    showShortLink: $showShortLink,
                    choosingProfile: $choosingProfile,
                    onboarding: onboarding
                )
            } else if creatingConnReq {
                creatingLinkProgressView()
            } else {
                retryButton()
            }
        }
    }

    private func createInvitation() {
        if connLinkInvitation.connFullLink == "" && contactConnection == nil && !creatingConnReq {
            creatingConnReq = true
            Task {
                _ = try? await Task.sleep(nanoseconds: 250_000000)
                // The creation fence covers the whole failover chain: a native mint measured
                // about 29 s, so a 15 s ceiling replaced a healthy request with Retry while the
                // core went on to create a duplicate pending row. Reuse a still-pending link too.
                let created = await PopopxAsyncActionGate.raceValue(
                    { await apiAddContact(incognito: incognitoGroupDefault.get(), reusePending: true) },
                    timeout: PopopxTimeouts.contactLinkCreateFence
                ) ?? nil
                if let (connLink, pcc) = created {
                    await MainActor.run {
                        m.updateContactConnection(pcc)
                        m.showingInvitation = ShowingInvitation(pcc: pcc, connChatUsed: false)
                        connLinkInvitation = connLink
                        contactConnection = pcc
                    }
                } else {
                    await MainActor.run {
                        creatingConnReq = false
                    }
                }
            }
        }
    }

    // Rectangle here and in retryButton are needed for gesture to work
    private func creatingLinkProgressView() -> some View {
        ProgressView("Creating link…")
            .progressViewStyle(.circular)
    }

    private func retryButton() -> some View {
        Button(action: createInvitation) {
            VStack(spacing: 6) {
                Image(systemName: "arrow.counterclockwise")
                Text("Retry")
            }
        }
    }
}

private func incognitoProfileImage() -> some View {
    Image(systemName: "theatermasks.fill")
        .resizable()
        .scaledToFit()
        .frame(width: 30)
        .foregroundColor(.indigo)
}

private struct InviteView: View {
    @Environment(\.colorScheme) var colorScheme
    @EnvironmentObject var chatModel: ChatModel
    @EnvironmentObject var theme: AppTheme
    @Binding var invitationUsed: Bool
    @Binding var contactConnection: PendingContactConnection?
    @Binding var connLinkInvitation: CreatedConnLink
    @Binding var showShortLink: Bool
    @Binding var choosingProfile: Bool
    var onboarding: Bool = false

    @AppStorage(GROUP_DEFAULT_INCOGNITO, store: groupDefaults) private var incognitoDefault = false

    var body: some View {
        List {
            Section(header: sectionHeader) {
                shareLinkView()
            }
            .listRowInsets(EdgeInsets(top: 0, leading: 20, bottom: 0, trailing: 10))

            qrCodeView()
            if !onboarding, let selectedProfile = chatModel.currentUser {
                Section {
                    NavigationLink {
                        ActiveProfilePicker(
                            contactConnection: $contactConnection,
                            connLinkInvitation: $connLinkInvitation,
                            incognitoEnabled: $incognitoDefault,
                            choosingProfile: $choosingProfile,
                            selectedProfile: selectedProfile
                        )
                    } label: {
                        HStack {
                            if incognitoDefault {
                                incognitoProfileImage()
                                Text("Incognito")
                            } else {
                                ProfileImage(imageStr: chatModel.currentUser?.image, size: 30)
                                Text(chatModel.currentUser?.chatViewName ?? "")
                            }
                        }
                    }
                } header: {
                    Text("Share profile").foregroundColor(theme.colors.secondary)
                } footer: {
                    if incognitoDefault {
                        Text("A new random profile will be shared.")
                    }
                }
            }
        }
        .onChange(of: incognitoDefault) { _, incognito in
            setInvitationUsed()
        }
        .onChange(of: chatModel.currentUser) { _, u in
            setInvitationUsed()
        }
    }

    private var sectionHeader: some View {
        #if POPOPX_ASSETS || SIMPLEX_ASSETS
        VStack(alignment: .leading, spacing: 0) {
            Image(colorScheme == .light
                ? (onboarding ? "one-time-link" : "one-time-link-small")
                : (onboarding ? "one-time-link-light" : "one-time-link-small-light"))
                .resizable()
                .scaledToFit()
                .frame(maxWidth: .infinity)
            sectionHeaderText
        }
        .padding(.bottom, 6)
        #else
        sectionHeaderText
            .if(onboarding) { $0.padding(.bottom, 6) }
        #endif
    }

    @ViewBuilder private var sectionHeaderText: some View {
        if onboarding {
            Text("Send the link via any messenger - it's secure. Ask to paste into POPOPX.")
                .font(.body).foregroundColor(theme.colors.onBackground).textCase(nil)
        } else {
            Text("Share this 1-time invite link").foregroundColor(theme.colors.secondary)
        }
    }

    /// The link the user is shown, shares and prints as a QR: the `/i/v1/` code when the address can be
    /// sealed. Cached by address, so the three of them agree.
    private var shareForm: PopopxInviteShareForm {
        PopopxInviteShareForm.make(from: connLinkInvitation, short: showShortLink)
    }

    private func shareLinkView() -> some View {
        let link = shareForm.display
        return VStack(spacing: 8) {
            linkTextView(link)
            Button {
                showShareSheet(items: [popopxInviteShareText(link)])
                setInvitationUsed()
            } label: {
                Label("Share invite", systemImage: "square.and.arrow.up")
                    .font(.body.weight(.semibold))
                    .frame(maxWidth: .infinity, minHeight: 44)
            }
            .buttonStyle(.borderedProminent)
            .tint(theme.colors.primary)
        }
        .frame(maxWidth: .infinity)
    }

    private func qrCodeView() -> some View {
        Section {
            POPOPXCreatedLinkQRCode(link: connLinkInvitation, short: $showShortLink, encodedURI: shareForm.display, onShare: setInvitationUsed)
                .id("popopx-qrcode-view-for-\(shareForm.display)")
                .padding()
                .background(
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .fill(Color(uiColor: .secondarySystemGroupedBackground))
                )
                .padding(.horizontal)
                .listRowBackground(Color.clear)
                .listRowSeparator(.hidden)
                .listRowInsets(EdgeInsets(top: 0, leading: 0, bottom: 0, trailing: 0))
        } header: {
            if onboarding {
                Text("Or show QR in person or via video call.").font(.body).foregroundColor(theme.colors.onBackground).textCase(nil)
            } else {
                ToggleShortLinkHeader(text: Text("Or show this code"), link: connLinkInvitation, short: $showShortLink)
            }
        }
    }

    private func setInvitationUsed() {
        if !invitationUsed {
            invitationUsed = true
        }
    }
}

private enum ProfileSwitchStatus {
    case switchingUser
    case switchingIncognito
    case idle
}

private struct ActiveProfilePicker: View {
    @Environment(\.dismiss) var dismiss
    @EnvironmentObject var chatModel: ChatModel
    @EnvironmentObject var theme: AppTheme
    @Binding var contactConnection: PendingContactConnection?
    @Binding var connLinkInvitation: CreatedConnLink
    @Binding var incognitoEnabled: Bool
    @Binding var choosingProfile: Bool
    @State private var alert: SomeAlert?
    @State private var profileSwitchStatus: ProfileSwitchStatus = .idle
    @State private var switchingProfileByTimeout = false
    @State private var lastSwitchingProfileByTimeoutCall: Double?
    @State private var profiles: [User] = []
    @State private var searchTextOrPassword = ""
    @State private var showIncognitoSheet = false
    @State private var incognitoFirst: Bool = false
    @State var selectedProfile: User
    var trimmedSearchTextOrPassword: String { searchTextOrPassword.trimmingCharacters(in: .whitespaces)}

    var body: some View {
        viewBody()
            .navigationTitle("Select chat profile")
            .searchable(text: $searchTextOrPassword, placement: .navigationBarDrawer(displayMode: .always))
            .autocorrectionDisabled(true)
            .navigationBarTitleDisplayMode(.large)
            .onAppear {
                profiles = chatModel.users
                    .map { $0.user }
            }
            .onChange(of: incognitoEnabled) { _, incognito in
                if profileSwitchStatus != .switchingIncognito {
                    return
                }

                Task {
                    do {
                        if let contactConn = contactConnection,
                           let conn = try await apiSetConnectionIncognito(connId: contactConn.pccConnId, incognito: incognito) {
                            await MainActor.run {
                                contactConnection = conn
                                chatModel.updateContactConnection(conn)
                                profileSwitchStatus = .idle
                                dismiss()
                            }
                        }
                    } catch {
                        profileSwitchStatus = .idle
                        incognitoEnabled = !incognito
                        logger.error("apiSetConnectionIncognito error: \(responseError(error))")
                        await MainActor.run {
                            showErrorAlert(error, NSLocalizedString("Error changing to incognito!", comment: ""))
                        }
                    }
                }
            }
            .onChange(of: profileSwitchStatus) { _, sp in
                if sp != .idle {
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
                        switchingProfileByTimeout = profileSwitchStatus != .idle
                    }
                } else {
                    switchingProfileByTimeout = false
                }
            }
            .onChange(of: selectedProfile) { _, profile in
                if (profileSwitchStatus != .switchingUser) {
                    return
                }
                Task {
                    do {
                        if let contactConn = contactConnection,
                           let conn = try await apiChangeConnectionUser(connId: contactConn.pccConnId, userId: profile.userId) {
                            await MainActor.run {
                                contactConnection = conn
                                connLinkInvitation = conn.connLinkInv ?? CreatedConnLink(connFullLink: "", connShortLink: nil)
                                incognitoEnabled = false
                                chatModel.updateContactConnection(conn)
                            }
                            do {
                                try await changeActiveUserAsync_(profile.userId, viewPwd: profile.hidden ? trimmedSearchTextOrPassword : nil)
                                await MainActor.run {
                                    profileSwitchStatus = .idle
                                    dismiss()
                                }
                            } catch {
                                await MainActor.run {
                                    profileSwitchStatus = .idle
                                    alert = SomeAlert(
                                        alert: Alert(
                                            title: Text("Error switching profile"),
                                            message: Text("Your connection was moved to \(profile.chatViewName) but an error happened when switching profile.")
                                        ),
                                        id: "switchingProfileError"
                                    )
                                }
                            }
                        }
                    } catch {
                        await MainActor.run {
                            profileSwitchStatus = .idle
                            if let currentUser = chatModel.currentUser {
                                selectedProfile = currentUser
                            }
                            showErrorAlert(error, NSLocalizedString("Error changing connection profile", comment: ""))
                        }
                    }
                }
            }
            .alert(item: $alert) { a in
                a.alert
            }
            .onAppear {
                incognitoFirst = incognitoEnabled
                choosingProfile = true
            }
            .onDisappear {
                choosingProfile = false
            }
            .sheet(isPresented: $showIncognitoSheet) {
                IncognitoHelp()
            }
    }


    @ViewBuilder private func viewBody() -> some View {
        profilePicker()
            .allowsHitTesting(!switchingProfileByTimeout)
            .modifier(ThemedBackground(grouped: true))
            .overlay {
                if switchingProfileByTimeout {
                    ProgressView()
                        .scaleEffect(2)
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            }
    }

    private func filteredProfiles() -> [User] {
        let s = trimmedSearchTextOrPassword
        let lower = s.localizedLowercase

        return profiles.filter { u in
            if (u.activeUser || !u.hidden) && (s == "" || u.chatViewName.localizedLowercase.contains(lower)) {
                return true
            }
            return correctPassword(u, s)
        }
    }

    private func profilerPickerUserOption(_ user: User) -> some View {
        Button {
            if selectedProfile == user && incognitoEnabled {
                incognitoEnabled = false
                profileSwitchStatus = .switchingIncognito
            } else if selectedProfile != user {
                selectedProfile = user
                profileSwitchStatus = .switchingUser
            }
        } label: {
            HStack {
                ProfileImage(imageStr: user.image, size: 30)
                    .padding(.trailing, 2)
                NameWithBadge(
                    Text(user.chatViewName).foregroundColor(theme.colors.onBackground),
                    user.profile.localBadge
                )
                .lineLimit(1)
                Spacer()
                if selectedProfile == user, !incognitoEnabled {
                    Image(systemName: "checkmark")
                        .resizable().scaledToFit().frame(width: 16)
                        .foregroundColor(theme.colors.primary)
                }
            }
        }
    }

    @ViewBuilder private func profilePicker() -> some View {
        let incognitoOption = Button {
            if !incognitoEnabled {
                incognitoEnabled = true
                profileSwitchStatus = .switchingIncognito
            }
        } label : {
            HStack {
                incognitoProfileImage()
                Text("Incognito")
                    .foregroundColor(theme.colors.onBackground)
                Image(systemName: "info.circle")
                    .foregroundColor(theme.colors.primary)
                    .font(PopopxType.meta)
                    .onTapGesture {
                        showIncognitoSheet = true
                    }
                Spacer()
                if incognitoEnabled {
                    Image(systemName: "checkmark")
                        .resizable().scaledToFit().frame(width: 16)
                        .foregroundColor(theme.colors.primary)
                }
            }
        }

        List {
            let filteredProfiles = filteredProfiles()
            let activeProfile = filteredProfiles.first { u in u.activeUser }

            if let selectedProfile = activeProfile {
                let otherProfiles = filteredProfiles
                    .filter { u in u.userId != activeProfile?.userId }
                    .sorted(using: KeyPathComparator<User>(\.activeOrder, order: .reverse))

                if incognitoFirst {
                    incognitoOption
                    profilerPickerUserOption(selectedProfile)
                } else {
                    profilerPickerUserOption(selectedProfile)
                    incognitoOption
                }

                ForEach(otherProfiles) { p in
                    profilerPickerUserOption(p)
                }
            } else {
                incognitoOption
                ForEach(filteredProfiles) { p in
                    profilerPickerUserOption(p)
                }
            }
        }
        .opacity(switchingProfileByTimeout ? 0.4 : 1)
    }
}

private enum PopopxConnectScannerFollowUp {
    case connect(PopopxScannerConnectOutcome, originalLink: String)
    case invalidCode
    case failure(String)
}

private struct ConnectView: View {
    @Environment(\.colorScheme) var colorScheme
    @StateObject private var connectProgressManager = ConnectProgressManager.shared
    @Environment(\.dismiss) var dismiss: DismissAction
    @EnvironmentObject var theme: AppTheme
    @Binding var showQRCodeScanner: Bool
    @Binding var pastedLink: String
    @Binding var alert: NewChatViewAlert?
    var onboarding: Bool = false
    var initialScanText: String? = nil
    var onInitialScanConsumed: (() -> Void)? = nil
    @State var scannerPaused: Bool = false
    @State private var isProcessingScan = false
    @State private var scannerRestartToken = 0
    @State private var pendingScannerFollowUp: PopopxConnectScannerFollowUp?
    @State private var initialScanConsumed = false
    /// The desktop pairing page scanned into this page: presented in a sheet, and any code that
    /// belongs to a different flow is handed back through `desktopHandoffText` for re-routing.
    @State private var showsDesktopPairing = false
    @State private var scannedDesktopAddress = ""
    @State private var desktopHandoffText: String?
    @State private var pasteboardHasStrings = UIPasteboard.general.hasStrings
    @ObservedObject private var deviceSync = PopopxDeviceSyncManager.shared
    @ObservedObject private var pecsInbox = PopopxPECSPairInbox.shared
    @ObservedObject private var hardwareInbox = PopopxHardwarePairInbox.shared

    var body: some View {
        List {
            Section(header: connectSectionHeader) {
                pasteLinkView()
            }
            .listRowInsets(EdgeInsets(top: 0, leading: 20, bottom: 0, trailing: 20))

            Section(header: Text("Or scan QR code").foregroundColor(theme.colors.secondary)) {
                ScannerInView(
                    showQRCodeScanner: $showQRCodeScanner,
                    isProcessingScan: $isProcessingScan,
                    scannerPaused: $scannerPaused,
                    scannerRestartToken: $scannerRestartToken,
                    externalAlertPresented: Binding(
                        get: { alert != nil },
                        set: { _ in }
                    ),
                    processQRCode: processQRCode,
                    processQRCodeAsync: processScannedQRCodeAsync,
                    onScannerHidden: handleScannerHidden
                )
                PopopxScanFromPhotoButton { text in handleScannedText(text) }
                    .listRowBackground(Color.clear)
                    .listRowSeparator(.hidden)
            }
        }
        .onAppear {
            // The pasteboard can change while this page sits in a tab or returns from the scanner,
            // so the "paste" affordance is re-read every time the page appears.
            pasteboardHasStrings = UIPasteboard.general.hasStrings
            // A handover from another scanner host runs once, through the same router a live scan uses.
            if !initialScanConsumed, let text = initialScanText {
                initialScanConsumed = true
                onInitialScanConsumed?()
                handleScannedText(text)
            }
        }
        .onDisappear {
            scannerPaused = false
            releaseScannerLock()
            connectProgressManager.cancelConnectProgress()
        }
        .onChange(of: alert?.id) { _, alertId in
            if alertId == nil {
                scannerPaused = false
                releaseScannerLock()
                scannerRestartToken += 1
            }
        }
        // The authorize card lives on this page because ConnectView is already inside the NewChat
        // sheet: a nested sheet is the one presentation UIKit will grant while it is up.
        .sheet(item: Binding(
            get: { deviceSync.pending?.attach == .scanner ? deviceSync.pending : nil },
            set: { deviceSync.pending = $0 }
        )) { pending in
            PopopxLinkDeviceCard(pending: pending)
                .onDisappear {
                    scannerPaused = false
                    releaseScannerLock()
                }
        }
        // The PECS authorize sheet rides the same nested-sheet slot as the device-link card:
        // `ConnectView` sits inside the NewChat sheet, so a nested sheet is the one presentation
        // UIKit will grant while it is up.
        .sheet(item: Binding(
            get: { pecsInbox.pending?.attach == .scanner ? pecsInbox.pending : nil },
            set: { pecsInbox.pending = $0 }
        )) { pending in
            PopopxDeviceAuthorizeSheet(request: pending.request)
                .onDisappear {
                    scannerPaused = false
                    releaseScannerLock()
                }
        }
        .sheet(item: Binding(
            get: { hardwareInbox.pending?.attach == .scanner ? hardwareInbox.pending : nil },
            set: { hardwareInbox.pending = $0 }
        )) { pending in
            PopopxHardwarePairSheet(qr: pending.qr)
                .onDisappear {
                    scannerPaused = false
                    releaseScannerLock()
                }
        }
        // A desktop pairing invitation scanned here opens the same pairing page the "+" menu
        // opens, already pointed at the address. Codes that belong to another flow are handed
        // back after the sheet is gone, so the authorize cards have a free presentation slot.
        .sheet(isPresented: $showsDesktopPairing, onDismiss: {
            if let text = desktopHandoffText {
                desktopHandoffText = nil
                handleScannedText(text)
            }
        }) {
            NavigationStack {
                ConnectDesktopView(
                    initialAddress: scannedDesktopAddress,
                    onScannedNonDesktopPayload: { payload in
                        desktopHandoffText = payload.text
                        showsDesktopPairing = false
                    }
                )
                .modifier(ThemedBackground(grouped: true))
            }
        }
    }

    @ViewBuilder private func pasteLinkView() -> some View {
        if pastedLink == "" {
            ZStack(alignment: .trailing) {
                Button {
                    if let str = UIPasteboard.general.string {
                        // A paste is the same hand-off the camera makes: release the scanner first
                        // — a rejected code must leave no camera running — then let the one router
                        // decide. A desktop invitation opens the pairing page, a device-link offer
                        // its authorize card, and only plain POPOPX links/names reach `connect`.
                        showQRCodeScanner = false
                        handleScannedText(str)
                    }
                } label: {
                    Text("Tap to paste link").foregroundColor(theme.colors.primary)
                }
                .disabled(!pasteboardHasStrings)
                .frame(maxWidth: .infinity, alignment: .center)
                if connectProgressManager.showConnectProgress != nil {
                    ProgressView()
                }
            }
        } else {
            HStack {
                linkTextView(pastedLink)
                if connectProgressManager.showConnectProgress != nil {
                    ProgressView()
                }
            }
        }
    }

    /// One routing entry for text from the live camera, from a picked photo, and from another
    /// scanner host. `PopopxScanRouter` decides the flow: a desktop pairing invitation opens the
    /// pairing page already pointed at its address (the page sends it to `connectRemoteCtrl`), a
    /// device-link offer or PECS code opens its authorize card, and the rest takes the ordinary
    /// link classifier, which also accepts plain names.
    private func handleScannedText(_ text: String) {
        switch PopopxScanRouter.classify(text) {
        case let .desktopPairing(address):
            scannerPaused = true
            showQRCodeScanner = false
            releaseScannerLock()
            scannedDesktopAddress = address
            showsDesktopPairing = true
        case .deviceLinkOffer:
            // A PECS-style race only: the offer's expiry is re-read with a fresh clock here.
            if PopopxDeviceSyncManager.shared.handleScanned(text: text) {
                scannerPaused = true
                releaseScannerLock()
            } else {
                invalidCodeAlert()
            }
        case .pecsPairing:
            if PopopxPECSPairInbox.shared.handleScanned(text: text) {
                scannerPaused = true
                releaseScannerLock()
            } else {
                invalidCodeAlert()
            }
        case .hardwareNodePairing:
            if PopopxHardwarePairInbox.shared.handleScanned(text: text) {
                scannerPaused = true
                releaseScannerLock()
            } else {
                invalidCodeAlert()
            }
        case let .healthSync(link):
            // A Shortcut's one-shot trigger, not a chat connection: the router runs the read and
            // reports through this page's own alert, which sits above the live scanner.
            if let url = URL(string: link) {
                let consumed = PopopxHealthSyncLinkRouter.shared.handleURLOpen(url) { message in
                    alert = .newChatSomeAlert(alert: SomeAlert(
                        alert: Alert(
                            title: Text("Apple Watch morning brief"),
                            message: Text(message)
                        ),
                        id: "healthSyncLink: \(message)"
                    ))
                }
                if consumed {
                    scannerPaused = true
                    releaseScannerLock()
                } else {
                    invalidCodeAlert()
                }
            } else {
                invalidCodeAlert()
            }
        case let .businessService(link):
            // The business router owns this grammar outright; it shows the join sheet (or its own
            // malformed-link alert), and the scanner pauses behind the presentation either way.
            if PopopxBusinessRouter.shared.handleScanned(text: link) {
                scannerPaused = true
                showQRCodeScanner = false
                releaseScannerLock()
            } else {
                invalidCodeAlert()
            }
        case .chatLink, .opaqueChatLink:
            connect(text)
        case let .contactName(name):
            connect(name)
        case .unknown:
            invalidCodeAlert()
        }
    }

    private func invalidCodeAlert() {
        alert = .newChatSomeAlert(alert: SomeAlert(
            alert: mkAlert(
                title: LocalizedStringKey(PopopxScannerCopy.invalidTitle),
                message: LocalizedStringKey(NSLocalizedString("The code you scanned is not a POPOPX link QR code.", comment: "scanner invalid code message"))
            ),
            id: "processQRCode: code is not a POPOPX link"
        ))
    }

    private func releaseScannerLock() {
        if isProcessingScan {
            isProcessingScan = false
        }
    }

    private func processQRCode(_ resp: Result<ScanResult, ScanError>) {
        switch resp {
        case let .success(r):
            handleScannedText(r.string)
        case let .failure(e):
            logger.error("processQRCode QR code error: \(e.localizedDescription)")
            alert = .newChatSomeAlert(alert: SomeAlert(
                alert: mkAlert(
                    title: LocalizedStringKey(PopopxScannerCopy.invalidTitle),
                    message: LocalizedStringKey(PopopxScannerCopy.failureMessage(e.localizedDescription))
                ),
                id: "processQRCode: failure"
            ))
        }
    }

    /// Live-scanner path: keeps the scanner and its processing overlay up until the connection
    /// plan resolves or the 15 s scanner deadline fires, then hides the scanner and reports the
    /// result from `onScannerHidden`.
    @MainActor private func processScannedQRCodeAsync(_ resp: Result<ScanResult, ScanError>) async {
        switch resp {
        case let .success(r):
            await handleScannedTextFromScanner(r.string)
        case let .failure(e):
            logger.error("processQRCode QR code error: \(e.localizedDescription)")
            pendingScannerFollowUp = .failure(PopopxScannerCopy.failureMessage(e.localizedDescription))
            scannerPaused = true
            showQRCodeScanner = false
        }
    }

    @MainActor private func handleScannedTextFromScanner(_ text: String) async {
        switch PopopxScanRouter.classify(text) {
        case .chatLink, .opaqueChatLink, .contactName:
            guard !ConnectProgressManager.shared.isInProgress else {
                scannerPaused = false
                showQRCodeScanner = false
                releaseScannerLock()
                return
            }
            let outcome = await resolvePopopxScannerConnect(text)
            pendingScannerFollowUp = .connect(outcome, originalLink: text)
            scannerPaused = true
            showQRCodeScanner = false
        case .unknown:
            pendingScannerFollowUp = .invalidCode
            scannerPaused = true
            showQRCodeScanner = false
        default:
            handleScannedText(text)
        }
    }

    @MainActor private func handleScannerHidden() {
        guard let followUp = pendingScannerFollowUp else { return }
        pendingScannerFollowUp = nil
        switch followUp {
        case .invalidCode:
            scannerPaused = false
            invalidCodeAlert()
        case let .failure(message):
            scannerPaused = false
            alert = .newChatSomeAlert(alert: SomeAlert(
                alert: mkAlert(
                    title: LocalizedStringKey(PopopxScannerCopy.errorTitle),
                    message: LocalizedStringKey(message)
                ),
                id: "processQRCode: failure"
            ))
        case let .connect(outcome, link):
            handlePopopxScannerConnectOutcome(
                outcome,
                originalLink: link,
                theme: theme,
                dismiss: true,
                cleanup: {
                    pastedLink = ""
                    scannerPaused = false
                }
            )
        }
    }

    private var connectSectionHeader: some View {
        #if POPOPX_ASSETS || SIMPLEX_ASSETS
        VStack(alignment: .leading, spacing: 0) {
            Image(colorScheme == .light
                ? (onboarding ? "connect-via-link" : "connect-via-link-small")
                : (onboarding ? "connect-via-link-light" : "connect-via-link-small-light"))
                .resizable()
                .scaledToFit()
                .frame(maxWidth: .infinity)
            Text("Paste the link you received").foregroundColor(theme.colors.secondary)
        }
        .padding(.bottom, 4)
        #else
        Text("Paste the link you received").foregroundColor(theme.colors.secondary)
        #endif
    }

    private func connect(_ link: String) {
        // Paste, scan and link tap all land here. The progress manager is the screen's own
        // in-flight flag, so a second delivery is dropped synchronously rather than opening
        // a second connect plan under the first.
        guard !ConnectProgressManager.shared.isInProgress else { return }
        scannerPaused = true
        // Once a code is in hand the camera has done its job: dropping the scanner view releases
        // the capture session instead of decoding the same QR for the whole connect attempt.
        showQRCodeScanner = false
        releaseScannerLock()
        planAndConnect(
            link,
            theme: theme,
            dismiss: true,
            cleanup: {
                pastedLink = ""
                scannerPaused = false
            }
        )
    }
}

struct ScannerInView: View {
    @Binding var showQRCodeScanner: Bool
    @Binding var isProcessingScan: Bool
    var scannerPaused: Binding<Bool>? = nil
    var scannerRestartToken: Binding<Int>? = nil
    var externalAlertPresented: Binding<Bool>? = nil
    let processQRCode: (_ resp: Result<ScanResult, ScanError>) -> Void
    let processQRCodeAsync: ((_ resp: Result<ScanResult, ScanError>) async -> Void)?
    let onScannerHidden: (() -> Void)?
    @State private var cameraAuthorizationStatus: AVAuthorizationStatus?
    @State private var scanLatch = PopopxScanLatch()
    @State private var scanAttempt = 0
    @State private var scanGeneration: UInt = 0
    @State private var scannerAlert: PopopxScannerErrorAlert?
    var scanMode: ScanMode = .continuous
    var placeholderBackground = Color(uiColor: .secondarySystemGroupedBackground)

    init(
        showQRCodeScanner: Binding<Bool>,
        isProcessingScan: Binding<Bool>,
        scannerPaused: Binding<Bool>? = nil,
        scannerRestartToken: Binding<Int>? = nil,
        externalAlertPresented: Binding<Bool>? = nil,
        processQRCode: @escaping (_ resp: Result<ScanResult, ScanError>) -> Void,
        processQRCodeAsync: ((_ resp: Result<ScanResult, ScanError>) async -> Void)? = nil,
        onScannerHidden: (() -> Void)? = nil,
        scanMode: ScanMode = .continuous,
        placeholderBackground: Color = Color(uiColor: .secondarySystemGroupedBackground)
    ) {
        _showQRCodeScanner = showQRCodeScanner
        _isProcessingScan = isProcessingScan
        self.scannerPaused = scannerPaused
        self.scannerRestartToken = scannerRestartToken
        self.externalAlertPresented = externalAlertPresented
        self.processQRCode = processQRCode
        self.processQRCodeAsync = processQRCodeAsync
        self.onScannerHidden = onScannerHidden
        self.scanMode = scanMode
        self.placeholderBackground = placeholderBackground
    }

    private var isScannerPaused: Bool {
        (scannerPaused?.wrappedValue ?? false) || isProcessingScan || scannerAlert != nil
            || (externalAlertPresented?.wrappedValue ?? false)
    }

    var body: some View {
        Group {
            if showQRCodeScanner, case .authorized = cameraAuthorizationStatus {
                ZStack {
                    CodeScannerView(
                        codeTypes: [.qr],
                        scanMode: scanMode,
                        isPaused: isScannerPaused,
                        completion: handleScan
                    )
                    if isProcessingScan {
                        PopopxScannerProcessingOverlay()
                    }
                }
                .aspectRatio(1, contentMode: .fit)
                .cornerRadius(12)
                .id(scanAttempt)
                .listRowBackground(Color.clear)
                .listRowSeparator(.hidden)
                .listRowInsets(EdgeInsets(top: 0, leading: 0, bottom: 0, trailing: 0))
                .padding(.horizontal)
            } else {
                Button {
                    switch cameraAuthorizationStatus {
                    case .notDetermined: askCameraAuthorization { showQRCodeScanner = true }
                    case .restricted: ()
                    case .denied: UIApplication.shared.open(appSettingsURL)
                    case .authorized: showQRCodeScanner = true
                    default: askCameraAuthorization { showQRCodeScanner = true }
                    }
                } label: {
                    ZStack {
                        Rectangle()
                            .aspectRatio(contentMode: .fill)
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                            .foregroundColor(Color.clear)
                        switch cameraAuthorizationStatus {
                        case .authorized, nil: EmptyView()
                        case .restricted: Text("Camera not available")
                        case .denied:  Label("Enable camera access", systemImage: "camera")
                        default: Label("Tap to scan", systemImage: "qrcode")
                        }
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .center)
                .padding()
                .background(
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .fill(placeholderBackground)
                )
                .padding(.horizontal)
                .listRowBackground(Color.clear)
                .listRowSeparator(.hidden)
                .listRowInsets(EdgeInsets(top: 0, leading: 0, bottom: 0, trailing: 0))
                .disabled(cameraAuthorizationStatus == .restricted)
            }
        }
        .task {
            let status = AVCaptureDevice.authorizationStatus(for: .video)
            cameraAuthorizationStatus = status
            if showQRCodeScanner {
                switch status {
                case .notDetermined: await askCameraAuthorizationAsync()
                case .restricted: showQRCodeScanner = false
                case .denied: showQRCodeScanner = false
                case .authorized: ()
                @unknown default: await askCameraAuthorizationAsync()
                }
            }
        }
        .alert(item: $scannerAlert) { alert in
            Alert(
                title: Text(verbatim: alert.title),
                message: alert.message.map { Text(verbatim: $0) },
                dismissButton: .default(Text(NSLocalizedString("Ok", comment: "alert button"))) {
                    resetScannerLock()
                }
            )
        }
        .onChange(of: scannerAlert?.id) { _, newId in
            if newId == nil {
                resetScannerLock()
            }
        }
        .onChange(of: isProcessingScan) { _, processing in
            guard !processing else { return }
            scanGeneration &+= 1
            scannerAlert = nil
            scanLatch = PopopxScanLatch()
        }
        .onChange(of: scannerRestartToken?.wrappedValue) { _, _ in
            restartScanner()
        }
        .onChange(of: showQRCodeScanner) { _, show in
            scanGeneration &+= 1
            scannerAlert = nil
            scanLatch = PopopxScanLatch()
            if isProcessingScan {
                isProcessingScan = false
            }
            scanAttempt += 1
            if !show {
                DispatchQueue.main.async {
                    onScannerHidden?()
                }
            }
        }
        .onDisappear {
            scanGeneration &+= 1
            scannerAlert = nil
            scanLatch = PopopxScanLatch()
            if isProcessingScan {
                isProcessingScan = false
            }
        }
    }

    private func handleScan(_ resp: Result<ScanResult, ScanError>) {
        switch resp {
        case let .success(result):
            guard !isScannerPaused, scanLatch.take() else { return }
            scanGeneration &+= 1
            let generation = scanGeneration
            isProcessingScan = true
            if let processQRCodeAsync {
                // The async host owns the 15 s deadline and hides the scanner itself; if it
                // returns without hiding (or after a stale generation), re-arm below.
                Task { @MainActor in
                    await processQRCodeAsync(.success(result))
                    guard isProcessingScan, scanGeneration == generation else { return }
                    resetScannerLock()
                }
            } else {
                processQRCode(.success(result))
                PopopxScannerTimeout.schedule {
                    guard isProcessingScan, scanGeneration == generation, scannerAlert == nil,
                          externalAlertPresented?.wrappedValue != true else { return }
                    scanGeneration &+= 1
                    scannerAlert = .timeout
                }
            }
        case let .failure(error):
            guard !isProcessingScan, scannerAlert == nil,
                  externalAlertPresented?.wrappedValue != true else { return }
            scanGeneration &+= 1
            let generation = scanGeneration
            isProcessingScan = true
            logger.error("QR code scanner error: \(error.localizedDescription)")
            if let processQRCodeAsync {
                Task { @MainActor in
                    await processQRCodeAsync(.failure(error))
                    guard isProcessingScan, scanGeneration == generation else { return }
                    resetScannerLock()
                }
            } else {
                scannerAlert = .failure(error)
            }
        }
    }

    private func resetScannerLock() {
        guard isProcessingScan || scannerAlert != nil else { return }
        scanGeneration &+= 1
        scannerAlert = nil
        scanLatch = PopopxScanLatch()
        scanAttempt += 1
        isProcessingScan = false
    }

    private func restartScanner() {
        scanGeneration &+= 1
        scannerAlert = nil
        scanLatch = PopopxScanLatch()
        scanAttempt += 1
    }

    func askCameraAuthorizationAsync() async {
        await AVCaptureDevice.requestAccess(for: .video)
        cameraAuthorizationStatus = AVCaptureDevice.authorizationStatus(for: .video)
    }

    func askCameraAuthorization(_ cb: (() -> Void)? = nil) {
        AVCaptureDevice.requestAccess(for: .video) { allowed in
            cameraAuthorizationStatus = AVCaptureDevice.authorizationStatus(for: .video)
            if allowed { cb?() }
        }
    }
}


func linkTextView(_ link: String) -> some View {
    Text(link)
        .lineLimit(1)
        .font(.caption)
        .truncationMode(.middle)
}

// MARK: - Opaque invite share form

/// The app-side face of the kit's share formatter (`PopopxMeshKit/Invite/PopopxInviteShare.swift`,
/// where the sealing rule and its tests live). This module contributes the two things the kit cannot
/// know: the core's `CreatedConnLink` and the memoising seal cache.
typealias PopopxInviteShareForm = PopopxInviteShare

extension PopopxInviteShare {
    static func make(from link: CreatedConnLink, short: Bool) -> PopopxInviteShare {
        make(
            fullLink: link.connFullLink,
            shortLink: link.connShortLink,
            short: short,
            meshFingerprintHex: PopopxMeshEngine.localMeshFingerprintHex(),
            seal: PopopxInviteSealCache.link(forURI:)
        )
    }
}

/// Memoised seals, keyed by the address they carry.
///
/// Each code embeds a fresh nonce, so sealing on every render would hand the text, the QR and the
/// share sheet three different links for one invitation — and the QR would change underneath a user
/// who is midway through screenshotting it. A cache keyed on the URI is what makes "one invitation,
/// one code" true without storing anything on the view.
///
/// Locked rather than `@MainActor`: the mint that needs a seal happens in async code that is not
/// main-actor isolated, and annotating the cache to the main actor would push that isolation through
/// every caller for no safety the lock does not already give.
enum PopopxInviteSealCache {
    private static let lock = NSLock()
    nonisolated(unsafe) private static var seals: [String: String?] = [:]

    static func link(forURI uri: String) -> String? {
        lock.lock()
        defer { lock.unlock() }
        if let cached = seals[uri] { return cached }
        // Bounded on purpose: an app session mints few links, but the cache is keyed by URI and lives
        // as long as the process does.
        if seals.count > 50 { seals.removeAll() }
        let sealed = PopopxOpaqueInviteCodec.link(forURI: uri)
        seals[uri] = sealed
        return sealed
    }
}

func strIsPopopxLink(_ str: String) -> Bool {
    if let parsedMd = parsePOPOPXMarkdown(str),
       parsedMd.count == 1,
       case .popopxLink = parsedMd[0].format {
        return true
    } else {
        return false
    }
}

enum ConnectTarget {
    case link(text: String, linkType: PopopxLinkType, linkText: String)
    case name(text: String, nameInfo: PopopxNameInfo)
}

func strConnectTarget(_ str: String) -> ConnectTarget? {
    let parsedMd = parsePOPOPXMarkdown(str)
    let links = parsedMd?.filter { $0.format?.isPopopxLink ?? false } ?? []
    return if links.count == 1, case let .popopxLink(showText, linkType, popopxUri, smpHosts) = links[0].format {
        .link(text: showText != nil ? popopxUri : links[0].text, linkType: linkType, linkText: popopxLinkText(linkType, smpHosts))
    } else if links.isEmpty,
              let nameFt = parsedMd?.first(where: { if case .popopxName = $0.format { true } else { false } }),
              case let .popopxName(nameInfo) = nameFt.format {
        .name(text: nameFt.text, nameInfo: nameInfo)
    } else {
        nil
    }
}

struct IncognitoToggle: View {
    @EnvironmentObject var theme: AppTheme
    @Binding var incognitoEnabled: Bool
    @State private var showIncognitoSheet = false

    var body: some View {
        ZStack(alignment: .leading) {
            Image(systemName: incognitoEnabled ? "theatermasks.fill" : "theatermasks")
                .frame(maxWidth: 24, maxHeight: 24, alignment: .center)
                .foregroundColor(incognitoEnabled ? Color.indigo : theme.colors.secondary)
                .font(PopopxType.meta)
            Toggle(isOn: $incognitoEnabled) {
                HStack(spacing: 6) {
                    Text("Incognito")
                    Image(systemName: "info.circle")
                        .foregroundColor(theme.colors.primary)
                        .font(PopopxType.meta)
                }
                .onTapGesture {
                    showIncognitoSheet = true
                }
            }
            .padding(.leading, 36)
        }
        .sheet(isPresented: $showIncognitoSheet) {
            IncognitoHelp()
        }
    }
}

func sharedProfileInfo(_ incognito: Bool) -> Text {
    let name = ChatModel.shared.currentUser?.displayName ?? ""
    return Text(
        incognito
        ? "A new random profile will be shared."
        : "Your profile **\(name)** will be shared."
    )
}

private func showInvitationLinkConnectingAlert(cleanup: (() -> Void)?) {
    showAlert(
        NSLocalizedString("Already connecting!", comment: "new chat sheet title"),
        message: NSLocalizedString("You are already connecting via this one-time link!", comment: "new chat sheet message"),
        actions: {[
            okCleanupAlertAction(cleanup: cleanup)
        ]}
    )
}

private func showGroupLinkConnectingAlert(groupInfo: GroupInfo?, cleanup: (() -> Void)?) {
    if let groupInfo = groupInfo {
        if groupInfo.businessChat == nil {
            showAlert(
                NSLocalizedString("Group already exists!", comment: "new chat sheet title"),
                message:
                    String.localizedStringWithFormat(
                        NSLocalizedString("You are already joining the group %@.", comment: "new chat sheet message"),
                        groupInfo.displayName
                    ),
                actions: {[
                    okCleanupAlertAction(cleanup: cleanup)
                ]}
            )
        } else {
            showAlert(
                NSLocalizedString("Chat already exists!", comment: "new chat sheet title"),
                message:
                    String.localizedStringWithFormat(
                        NSLocalizedString("You are already connecting to %@.", comment: "new chat sheet message"),
                        groupInfo.displayName
                    ),
                actions: {[
                    okCleanupAlertAction(cleanup: cleanup)
                ]}
            )
        }
    } else {
        showAlert(
            NSLocalizedString("Already joining the group!", comment: "new chat sheet title"),
            message: NSLocalizedString("You are already joining the group via this link.", comment: "new chat sheet message"),
            actions: {[
                okCleanupAlertAction(cleanup: cleanup)
            ]}
        )
    }
}

private func okCleanupAlertAction(cleanup: (() -> Void)?) -> UIAlertAction {
    UIAlertAction(
        title: NSLocalizedString("Ok", comment: "new chat action"),
        style: .default,
        handler: { _ in
            cleanup?()
        }
    )
}

private func showAskCurrentOrIncognitoProfileSheet(
    title: String,
    actionStyle: UIAlertAction.Style = .default,
    connectionLink: CreatedConnLink,
    connectionPlan: ConnectionPlan?,
    ownerVerification: OwnerVerification? = nil,
    dismiss: Bool,
    cleanup: (() -> Void)?
) {
    showSheet(
        title,
        message: ownerVerificationMessage(ownerVerification),
        actions: {[
            UIAlertAction(
                title: NSLocalizedString("Use current profile", comment: "new chat action"),
                style: actionStyle,
                handler: { _ in
                    connectViaLink(connectionLink, connectionPlan: connectionPlan, dismiss: dismiss, incognito: false, cleanup: cleanup)
                }
            ),
            UIAlertAction(
                title: NSLocalizedString("Use new incognito profile", comment: "new chat action"),
                style: actionStyle,
                handler: { _ in
                    connectViaLink(connectionLink, connectionPlan: connectionPlan, dismiss: dismiss, incognito: true, cleanup: cleanup)
                }
            ),
            UIAlertAction(
                title: NSLocalizedString("Cancel", comment: "new chat action"),
                style: .default,
                handler: { _ in
                    cleanup?()
                }
            )
        ]}
    )
}

private func showAskCurrentOrIncognitoProfileConnectContactViaAddressSheet(
    contact: Contact,
    dismiss: Bool,
    cleanup: (() -> Void)?
) {
    showSheet(
        String.localizedStringWithFormat(
            NSLocalizedString("Connect with %@", comment: "new chat action"),
            contact.chatViewName
        ),
        actions: {[
            UIAlertAction(
                title: NSLocalizedString("Use current profile", comment: "new chat action"),
                style: .default,
                handler: { _ in
                    connectContactViaAddress_(contact, dismiss: dismiss, incognito: false, cleanup: cleanup)
                }
            ),
            UIAlertAction(
                title: NSLocalizedString("Use new incognito profile", comment: "new chat action"),
                style: .default,
                handler: { _ in
                    connectContactViaAddress_(contact, dismiss: dismiss, incognito: true, cleanup: cleanup)
                }
            ),
            UIAlertAction(
                title: NSLocalizedString("Cancel", comment: "new chat action"),
                style: .default,
                handler: { _ in
                    cleanup?()
                }
            )
        ]}
    )
}

private func showOwnGroupLinkConfirmConnectSheet(
    groupInfo: GroupInfo,
    connectionLink: CreatedConnLink,
    connectionPlan: ConnectionPlan?,
    dismiss: Bool,
    cleanup: (() -> Void)?
) {
    if groupInfo.useRelays {
        showSheet(
            String.localizedStringWithFormat(
                NSLocalizedString("This is your link for channel %@!", comment: "new chat action"),
                groupInfo.displayName
            ),
            actions: {[
                UIAlertAction(
                    title: NSLocalizedString("Open channel", comment: "new chat action"),
                    style: .default,
                    handler: { _ in
                        openKnownGroup(groupInfo, dismiss: dismiss, cleanup: cleanup)
                    }
                ),
                UIAlertAction(
                    title: NSLocalizedString("Cancel", comment: "new chat action"),
                    style: .default,
                    handler: { _ in
                        cleanup?()
                    }
                )
            ]}
        )
    } else {
        showSheet(
            String.localizedStringWithFormat(
                NSLocalizedString("Join your group?\nThis is your link for group %@!", comment: "new chat action"),
                groupInfo.displayName
            ),
            actions: {[
                UIAlertAction(
                    title: NSLocalizedString("Open group", comment: "new chat action"),
                    style: .default,
                    handler: { _ in
                        openKnownGroup(groupInfo, dismiss: dismiss, cleanup: cleanup)
                    }
                ),
                UIAlertAction(
                    title: NSLocalizedString("Use current profile", comment: "new chat action"),
                    style: .destructive,
                    handler: { _ in
                        connectViaLink(connectionLink, connectionPlan: connectionPlan, dismiss: dismiss, incognito: false, cleanup: cleanup)
                    }
                ),
                UIAlertAction(
                    title: NSLocalizedString("Use new incognito profile", comment: "new chat action"),
                    style: .destructive,
                    handler: { _ in
                        connectViaLink(connectionLink, connectionPlan: connectionPlan, dismiss: dismiss, incognito: true, cleanup: cleanup)
                    }
                ),
                UIAlertAction(
                    title: NSLocalizedString("Cancel", comment: "new chat action"),
                    style: .default,
                    handler: { _ in
                        cleanup?()
                    }
                )
            ]}
        )
    }
}

private func showPrepareContactAlert(
    connectionLink: CreatedConnLink,
    contactShortLinkData: ContactShortLinkData,
    ownerVerification: OwnerVerification? = nil,
    verifiedDomain: PopopxDomain? = nil,
    connectOtherButton: String? = nil,
    connectOtherLink: String? = nil,
    theme: AppTheme,
    dismiss: Bool,
    cleanup: (() -> Void)?
) {
    showOpenChatAlert(
        profileName: contactShortLinkData.profile.displayName,
        profileFullName: contactShortLinkData.profile.fullName,
        profileImage:
            ProfileImage(
                imageStr: contactShortLinkData.profile.image,
                icon: contactShortLinkData.business
                            ? Image(systemName: "briefcase.circle.fill")
                            : peerTypeIcon(contactShortLinkData.profile.peerType),
                size: alertProfileImageSize
            ),
        profileBadge: contactShortLinkData.localBadge,
        theme: theme,
        information: ownerVerificationMessage(ownerVerification),
        cancelTitle: NSLocalizedString("Cancel", comment: "new chat action"),
        confirmTitle: NSLocalizedString("Open new chat", comment: "new chat action"),
        secondTitle: connectOtherButton,
        onCancel: { cleanup?() },
        onConfirm: {
            Task {
                do {
                    let chat = try await apiPrepareContact(connLink: connectionLink, contactShortLinkData: contactShortLinkData, verifiedDomain: verifiedDomain)
                    if case let .direct(contact) = chat.chatInfo {
                        await PopopxMeshInviteFingerprintBinder.shared.bindPending(
                            contactId: contact.contactId,
                            connId: contact.activeConn?.connId,
                            links: [connectionLink.connFullLink, connectionLink.connShortLink, contact.contactLink].compactMap { $0 },
                            nickname: contact.profile.displayName
                        )
                    }
                    await MainActor.run {
                        ChatModel.shared.addChat(Chat(chat))
                        openKnownChat(chat.id, dismiss: dismiss, cleanup: cleanup)
                    }
                } catch let error {
                    logger.error("showPrepareContactAlert apiPrepareContact error: \(error.localizedDescription)")
                    showAlert(NSLocalizedString("Error opening chat", comment: ""), message: responseError(error))
                    await MainActor.run {
                        cleanup?()
                    }
                }
            }
        },
        onSecond: connectOtherLink.map { link in
            { planAndConnect(link, theme: theme, dismiss: dismiss, cleanup: cleanup) }
        }
    )
}

private func showPrepareGroupAlert(
    connectionLink: CreatedConnLink,
    groupShortLinkInfo: GroupShortLinkInfo?,
    groupShortLinkData: GroupShortLinkData,
    ownerVerification: OwnerVerification? = nil,
    verifiedDomain: PopopxDomain? = nil,
    connectOtherButton: String? = nil,
    connectOtherLink: String? = nil,
    theme: AppTheme,
    dismiss: Bool,
    cleanup: (() -> Void)?
) {
    let isChannel = !(groupShortLinkInfo?.direct ?? true)
    let subscriberCount = groupShortLinkData.publicGroupData.map { subscriberCountStr($0.publicMemberCount) }
    showOpenChatAlert(
        profileName: groupShortLinkData.groupProfile.displayName,
        profileFullName: groupShortLinkData.groupProfile.fullName,
        profileImage:
            ProfileImage(
                imageStr: groupShortLinkData.groupProfile.image,
                icon: Image(systemName: isChannel
                            ? "antenna.radiowaves.left.and.right.circle.fill"
                            : "person.2.circle.fill"),
                size: alertProfileImageSize
            ),
        theme: theme,
        subtitle: isChannel ? subscriberCount : nil,
        information: ownerVerificationMessage(ownerVerification),
        cancelTitle: NSLocalizedString("Cancel", comment: "new chat action"),
        confirmTitle: isChannel
            ? NSLocalizedString("Open channel", comment: "new chat action")
            : NSLocalizedString("Open group", comment: "new chat action"),
        secondTitle: connectOtherButton,
        onCancel: { cleanup?() },
        onConfirm: {
            Task {
                do {
                    let chat = try await apiPrepareGroup(connLink: connectionLink, directLink: groupShortLinkInfo?.direct ?? true, groupShortLinkData: groupShortLinkData, verifiedDomain: verifiedDomain)
                    await MainActor.run {
                        if let relays = groupShortLinkInfo?.groupRelays, !relays.isEmpty,
                           case let .group(gInfo, _) = chat.chatInfo {
                            ChatModel.shared.channelRelayHostnames[gInfo.groupId] = relays
                        }
                        ChatModel.shared.addChat(Chat(chat))
                        openKnownChat(chat.id, dismiss: dismiss, cleanup: cleanup)
                    }
                } catch let error {
                    logger.error("showPrepareGroupAlert apiPrepareGroup error: \(error.localizedDescription)")
                    showAlert(NSLocalizedString(isChannel ? "Error opening channel" : "Error opening group", comment: "alert title"), message: responseError(error))
                    await MainActor.run {
                        cleanup?()
                    }
                }
            }
        },
        onSecond: connectOtherLink.map { link in
            { planAndConnect(link, theme: theme, dismiss: dismiss, cleanup: cleanup) }
        }
    )
}

private func showOpenKnownContactAlert(
    _ contact: Contact,
    theme: AppTheme,
    dismiss: Bool,
    connectOtherButton: String? = nil,
    connectOtherLink: String? = nil
) {
    showOpenChatAlert(
        profileName: contact.profile.displayName,
        profileFullName: contact.profile.fullName,
        profileImage:
            ProfileImage(
                imageStr: contact.profile.image,
                icon: contact.chatIcon,
                size: alertProfileImageSize
            ),
        profileBadge: contact.active ? contact.profile.localBadge : nil,
        theme: theme,
        cancelTitle: NSLocalizedString("Cancel", comment: "new chat action"),
        confirmTitle:
            contact.nextConnectPrepared
            ? NSLocalizedString("Open new chat", comment: "new chat action")
            : NSLocalizedString("Open chat", comment: "new chat action"),
        secondTitle: connectOtherButton,
        onConfirm: {
            openKnownContact(contact, dismiss: dismiss, cleanup: nil)
        },
        onSecond: connectOtherLink.map { link in
            { planAndConnect(link, theme: theme, dismiss: dismiss) }
        }
    )
}

private func memberRoleInformation(_ role: GroupMemberRole, isChannel: Bool) -> String {
    switch role {
    case .observer: isChannel
        ? NSLocalizedString("You are a subscriber", comment: "new chat alert")
        : NSLocalizedString("You are an observer", comment: "new chat alert")
    case .moderator: NSLocalizedString("You are a moderator", comment: "new chat alert")
    case .admin: NSLocalizedString("You are an admin", comment: "new chat alert")
    case .owner: NSLocalizedString("You are an owner", comment: "new chat alert")
    default: isChannel
        ? NSLocalizedString("You are a contributor", comment: "new chat alert")
        : NSLocalizedString("You are a member", comment: "new chat alert")
    }
}

private func showOpenKnownGroupAlert(
    _ groupInfo: GroupInfo,
    theme: AppTheme,
    dismiss: Bool,
    connectOtherButton: String? = nil,
    connectOtherLink: String? = nil
) {
    let subscriberCount = groupInfo.groupSummary.publicMemberCount.map { subscriberCountStr($0) }
    showOpenChatAlert(
        profileName: groupInfo.groupProfile.displayName,
        profileFullName: groupInfo.groupProfile.fullName,
        profileImage:
            ProfileImage(
                imageStr: groupInfo.groupProfile.image,
                icon: Image(systemName: groupInfo.chatIconName),
                size: alertProfileImageSize
            ),
        theme: theme,
        subtitle: groupInfo.useRelays ? subscriberCount : nil,
        information: groupInfo.nextConnectPrepared || groupInfo.businessChat != nil
            ? nil
            : memberRoleInformation(groupInfo.membership.memberRole, isChannel: groupInfo.useRelays),
        secondaryInformation: true,
        cancelTitle: NSLocalizedString("Cancel", comment: "new chat action"),
        confirmTitle:
            groupInfo.useRelays
            ? NSLocalizedString("Open channel", comment: "new chat action")
            : groupInfo.businessChat == nil
            ? NSLocalizedString("Open group", comment: "new chat action")
            : ( groupInfo.nextConnectPrepared
                ? NSLocalizedString("Open new chat", comment: "new chat action")
                : NSLocalizedString("Open chat", comment: "new chat action")
              ),
        secondTitle: connectOtherButton,
        onConfirm: {
            openKnownGroup(groupInfo, dismiss: dismiss, cleanup: nil)
        },
        onSecond: connectOtherLink.map { link in
            { planAndConnect(link, theme: theme, dismiss: dismiss) }
        }
    )
}

// Spec: spec/client/navigation.md#planAndConnect
struct PopopxScannerResolvedConnectPlan {
    let result: ConnectionPlanResult
    let scannedMeshFingerprint: String?
}

enum PopopxScannerConnectOutcome {
    case plan(PopopxScannerResolvedConnectPlan)
    case apiError(APIResult<ChatResponse1>)
    case timeout
    case invalidOpaqueLink
    case relayAddress
    case blocked
}

private enum PopopxConnectLinkPreparation {
    case ready(plainLink: String, scannedMeshFingerprint: String?)
    case invalidOpaqueLink
    case relayAddress
}

/// The one link-preparation path shared by `planAndConnect` and the scanner's awaited plan
/// resolution: opaque invite unwrapping, binding the mesh fingerprint and the relay-address gate.
private func preparePopopxConnectLink(_ shortOrFullLink: String) -> PopopxConnectLinkPreparation {
    // A `/i/v1/` share carries its connection address sealed inside the link, so the envelope has to
    // be opened before anything below looks at it: the classifier, the plan request and the core all
    // speak the plain address. Unwrapped here rather than at each entry point on purpose — pasted,
    // scanned, tapped and universal-link invites then behave identically, instead of one route working
    // and another reporting the same link as invalid.
    let plainLink: String
    let scannedMeshFingerprint: String?
    if PopopxOpaqueInviteCodec.looksLikeOpaqueLink(shortOrFullLink) {
        guard let opened = PopopxOpaqueInviteCodec.uriIfOpaqueLink(shortOrFullLink),
              PopopxOpaqueInviteCodec.isConnectableOpened(opened) else {
            return .invalidOpaqueLink
        }
        let extracted = PopopxInviteMeshFingerprint.extract(from: opened)
        plainLink = extracted.cleanURI
        scannedMeshFingerprint = extracted.meshFingerprintHex
    } else {
        let extracted = PopopxInviteMeshFingerprint.extract(from: shortOrFullLink)
        plainLink = extracted.cleanURI
        scannedMeshFingerprint = extracted.meshFingerprintHex
    }
    PopopxMeshInviteFingerprintBinder.shared.register(
        links: [shortOrFullLink, plainLink],
        fingerprint: scannedMeshFingerprint
    )
    switch strConnectTarget(plainLink) {
    case let .link(_, linkType, _):
        if linkType == .relay {
            return .relayAddress
        }
    // A PopopxName falls through to apiConnectPlan, which resolves it on the
    // core (the /_connect plan command accepts a name target, not only a link).
    case .name, .none: break
    }
    return .ready(plainLink: plainLink, scannedMeshFingerprint: scannedMeshFingerprint)
}

private enum PopopxRawScannerConnectOutcome {
    case plan(ConnectionPlanResult)
    case apiError(APIResult<ChatResponse1>)
    case unresolved
}

private func resolvePopopxRawScannerConnect(
    plainLink: String,
    linkOwnerSig: LinkOwnerSig?,
    inProgress: BoxedValue<Bool>
) async -> PopopxRawScannerConnectOutcome {
    let r = await apiConnectPlanRaw(
        connLink: plainLink,
        linkOwnerSig: linkOwnerSig,
        inProgress: inProgress,
        interactiveRetry: false
    )
    if case let .result(.connectionPlan(_, connLink, planPopopxName, otherPopopxName, connPlan)) = r {
        return .plan(ConnectionPlanResult(
            connLink: connLink,
            planPopopxName: planPopopxName,
            otherPopopxName: otherPopopxName,
            connectionPlan: connPlan
        ))
    }
    // A .never (typing) search that matches nothing locally — or a network failure — must hold the
    // scanner open until the shared 15 s deadline, not close it early with a network alert.
    if case .error(.error(.notResolvedLocally)) = r { return .unresolved }
    if let r {
        if case let .error(e) = r,
           retryableNetworkErrorAlert(e) != nil || getNetworkErrorAlert(e) != nil {
            return .unresolved
        }
        return .apiError(r)
    }
    return .unresolved
}

/// Scanner-side connect plan resolution: validation and membership gate first, then the raw plan
/// request raced against the 15 s scanner deadline. Network failures deliberately never return
/// early: the unresolved branch sleeps until the deadline wins the race, so weak/offline network
/// surfaces the same timeout alert as a hung request.
func resolvePopopxScannerConnect(
    _ shortOrFullLink: String,
    linkOwnerSig: LinkOwnerSig? = nil
) async -> PopopxScannerConnectOutcome {
    let plainLink: String
    let scannedMeshFingerprint: String?
    switch preparePopopxConnectLink(shortOrFullLink) {
    case .invalidOpaqueLink:
        return .invalidOpaqueLink
    case .relayAddress:
        return .relayAddress
    case let .ready(link, fingerprint):
        plainLink = link
        scannedMeshFingerprint = fingerprint
    }
    if !PopopxMembershipGate.shared.allows(.connect) { return .blocked }
    let inProgress = BoxedValue(true)
    let resolved = await PopopxAsyncActionGate.raceValue({
        let raw = await resolvePopopxRawScannerConnect(
            plainLink: plainLink,
            linkOwnerSig: linkOwnerSig,
            inProgress: inProgress
        )
        if case .unresolved = raw {
            try? await Task.sleep(for: PopopxScannerTimeout.duration)
        }
        return raw
    }, timeout: PopopxScannerTimeout.duration)
    guard let resolved else {
        inProgress.boxedValue = false
        return .timeout
    }
    switch resolved {
    case let .plan(result):
        return .plan(PopopxScannerResolvedConnectPlan(result: result, scannedMeshFingerprint: scannedMeshFingerprint))
    case let .apiError(r):
        return .apiError(r)
    case .unresolved:
        inProgress.boxedValue = false
        return .timeout
    }
}

/// Presents the result of a scanner plan resolution after the scanner page has been dismissed.
@MainActor
func handlePopopxScannerConnectOutcome(
    _ outcome: PopopxScannerConnectOutcome,
    originalLink: String,
    theme: AppTheme,
    dismiss: Bool,
    cleanup: (() -> Void)? = nil
) {
    switch outcome {
    case let .plan(resolved):
        planAndConnect(
            originalLink,
            theme: theme,
            dismiss: dismiss,
            cleanup: cleanup,
            preResolved: resolved
        )
    case let .apiError(r):
        Task {
            await apiConnectResponseAlert(r)
            await MainActor.run { cleanup?() }
        }
    case .timeout:
        showAlert(PopopxScannerCopy.errorTitle, message: PopopxScannerCopy.timeoutMessage)
        cleanup?()
    case .invalidOpaqueLink:
        showAlert(
            NSLocalizedString("Invite link", comment: "alert title"),
            message: NSLocalizedString("This invite link could not be read — it may have been damaged when it was copied or sent. Ask for a new one.", comment: "alert message")
        )
        cleanup?()
    case .relayAddress:
        showAlert(
            NSLocalizedString("Relay address", comment: "alert title"),
            message: NSLocalizedString("This is a chat relay address, it cannot be used to connect.", comment: "alert message")
        )
        cleanup?()
    case .blocked:
        cleanup?()
    }
}

func planAndConnect(
    _ shortOrFullLink: String,
    linkOwnerSig: LinkOwnerSig? = nil,
    theme: AppTheme,
    dismiss: Bool,
    cleanup: (() -> Void)? = nil,
    filterKnownContact: ((Contact) -> Void)? = nil,
    filterKnownGroup: ((GroupInfo) -> Void)? = nil,
    preResolved: PopopxScannerResolvedConnectPlan? = nil
) {
    let plainLink: String
    let scannedMeshFingerprint: String?
    if let preResolved {
        plainLink = ""
        scannedMeshFingerprint = preResolved.scannedMeshFingerprint
    } else {
        switch preparePopopxConnectLink(shortOrFullLink) {
        case .invalidOpaqueLink:
            cleanup?()
            showAlert(
                NSLocalizedString("Invite link", comment: "alert title"),
                message: NSLocalizedString("This invite link could not be read — it may have been damaged when it was copied or sent. Ask for a new one.", comment: "alert message")
            )
            return
        case .relayAddress:
            showAlert(
                NSLocalizedString("Relay address", comment: "alert title"),
                message: NSLocalizedString("This is a chat relay address, it cannot be used to connect.", comment: "alert message")
            )
            cleanup?()
            return
        case let .ready(link, fingerprint):
            plainLink = link
            scannedMeshFingerprint = fingerprint
        }
        // The membership gate, after the two alert-only branches above (a relay address is not a
        // connection, and it must keep saying so). Everything below — the plan request, the contact
        // request, the group join, the channel — is server communication, so a lapsed member stops here,
        // before any progress bar is shown. `cleanup` is deliberately not called: the paywall presents
        // over the caller's sheet, and when it is dismissed the user is back where they started.
        if !PopopxMembershipGate.shared.allows(.connect) { return }
    }
    let inProgress = BoxedValue(true)
    if preResolved == nil {
        ConnectProgressManager.shared.cancelConnectProgress()
    }
    connectTask(inProgress)
    if preResolved == nil {
        ConnectProgressManager.shared.startConnectProgress(NSLocalizedString("Loading profile…", comment: "in progress text")) {
            inProgress.boxedValue = false
            cleanup?()
        }
    }

    func connectTask(_ inProgress: BoxedValue<Bool>) {
        Task {
            let result: ConnectionPlanResult?
            if let preResolved {
                result = preResolved.result
            } else {
                result = await apiConnectPlan(connLink: plainLink, linkOwnerSig: linkOwnerSig, inProgress: inProgress)
                await MainActor.run {
                    ConnectProgressManager.shared.stopConnectProgress()
                }
            }
            if !inProgress.boxedValue { return }
            if let result {
                let connectionLink = result.connLink
                let connectionPlan = result.connectionPlan
                PopopxMeshInviteFingerprintBinder.shared.register(
                    links: [connectionLink.connFullLink, connectionLink.connShortLink].compactMap { $0 },
                    fingerprint: scannedMeshFingerprint
                )
                let planPopopxName = result.planPopopxName
                // the name can also resolve to the other kind; its type picks the verb, its short form the label and target
                let connectOtherLink = result.otherPopopxName?.shortStr
                let connectOtherButton: String? = result.otherPopopxName.map { info in
                    String.localizedStringWithFormat(
                        info.nameType == .publicGroup
                            ? NSLocalizedString("Join channel %@", comment: "new chat action")
                            : NSLocalizedString("Connect to %@", comment: "new chat action"),
                        info.shortStr
                    )
                }
                switch connectionPlan {
                case let .invitationLink(ilp):
                    switch ilp {
                    case let .ok(contactSLinkData_, ownerVerification):
                        if let contactSLinkData = contactSLinkData_ {
                            logger.debug("planAndConnect, .invitationLink, .ok, short link data present")
                            await MainActor.run {
                                showPrepareContactAlert(
                                    connectionLink: connectionLink,
                                    contactShortLinkData: contactSLinkData,
                                    ownerVerification: ownerVerification,
                                    theme: theme,
                                    dismiss: dismiss,
                                    cleanup: cleanup
                                )
                            }
                        } else {
                            logger.debug("planAndConnect, .invitationLink, .ok, no short link data")
                            await MainActor.run {
                                showAskCurrentOrIncognitoProfileSheet(
                                    title: NSLocalizedString("Connect via one-time link", comment: "new chat sheet title"),
                                    connectionLink: connectionLink,
                                    connectionPlan: connectionPlan,
                                    ownerVerification: ownerVerification,
                                    dismiss: dismiss,
                                    cleanup: cleanup
                                )
                            }
                        }
                    case .ownLink:
                        logger.debug("planAndConnect, .invitationLink, .ownLink")
                        await MainActor.run {
                            showAskCurrentOrIncognitoProfileSheet(
                                title: NSLocalizedString("Connect to yourself?\nThis is your own one-time link!", comment: "new chat sheet title"),
                                actionStyle: .destructive,
                                connectionLink: connectionLink,
                                connectionPlan: connectionPlan,
                                dismiss: dismiss,
                                cleanup: cleanup
                            )
                        }
                    case let .connecting(contact_):
                        logger.debug("planAndConnect, .invitationLink, .connecting")
                        await MainActor.run {
                            if let contact = contact_ {
                                if let f = filterKnownContact {
                                    f(contact)
                                } else {
                                    showOpenKnownContactAlert(contact, theme: theme, dismiss: dismiss)
                                }
                            } else {
                                showInvitationLinkConnectingAlert(cleanup: cleanup)
                            }
                        }
                    case let .known(contact):
                        logger.debug("planAndConnect, .invitationLink, .known")
                        await MainActor.run {
                            if let f = filterKnownContact {
                                f(contact)
                            } else {
                                showOpenKnownContactAlert(contact, theme: theme, dismiss: dismiss)
                            }
                        }
                    }
                case let .contactAddress(cap):
                    switch cap {
                    case let .ok(contactSLinkData_, ownerVerification):
                        if let contactSLinkData = contactSLinkData_ {
                            logger.debug("planAndConnect, .contactAddress, .ok, short link data present")
                            await MainActor.run {
                                showPrepareContactAlert(
                                    connectionLink: connectionLink,
                                    contactShortLinkData: contactSLinkData,
                                    ownerVerification: ownerVerification,
                                    verifiedDomain: planPopopxName?.nameDomain,
                                    connectOtherButton: connectOtherButton,
                                    connectOtherLink: connectOtherLink,
                                    theme: theme,
                                    dismiss: dismiss,
                                    cleanup: cleanup
                                )
                            }
                        } else {
                            logger.debug("planAndConnect, .contactAddress, .ok, no short link data")
                            await MainActor.run {
                                showAskCurrentOrIncognitoProfileSheet(
                                    title: NSLocalizedString("Connect via contact address", comment: "new chat sheet title"),
                                    connectionLink: connectionLink,
                                    connectionPlan: connectionPlan,
                                    ownerVerification: ownerVerification,
                                    dismiss: dismiss,
                                    cleanup: cleanup
                                )
                            }
                        }
                    case .ownLink:
                        logger.debug("planAndConnect, .contactAddress, .ownLink")
                        await MainActor.run {
                            showAskCurrentOrIncognitoProfileSheet(
                                title: NSLocalizedString("Connect to yourself?\nThis is your own POPOPX address!", comment: "new chat sheet title"),
                                actionStyle: .destructive,
                                connectionLink: connectionLink,
                                connectionPlan: connectionPlan,
                                dismiss: dismiss,
                                cleanup: cleanup
                            )
                        }
                    case .connectingConfirmReconnect:
                        logger.debug("planAndConnect, .contactAddress, .connectingConfirmReconnect")
                        await MainActor.run {
                            showAskCurrentOrIncognitoProfileSheet(
                                title: NSLocalizedString("You have already requested connection!\nRepeat connection request?", comment: "new chat sheet title"),
                                actionStyle: .destructive,
                                connectionLink: connectionLink,
                                connectionPlan: connectionPlan,
                                dismiss: dismiss,
                                cleanup: cleanup
                            )
                        }
                    case let .connectingProhibit(contact):
                        logger.debug("planAndConnect, .contactAddress, .connectingProhibit")
                        await MainActor.run {
                            if let f = filterKnownContact {
                                f(contact)
                            } else {
                                showOpenKnownContactAlert(contact, theme: theme, dismiss: dismiss, connectOtherButton: connectOtherButton, connectOtherLink: connectOtherLink)
                            }
                        }
                    case let .known(contact):
                        logger.debug("planAndConnect, .contactAddress, .known")
                        await MainActor.run {
                            if ChatModel.shared.getContactChat(contact.contactId) == nil {
                                ChatModel.shared.addChat(Chat(chatInfo: .direct(contact: contact)))
                            }
                            if let f = filterKnownContact {
                                f(contact)
                            } else {
                                showOpenKnownContactAlert(contact, theme: theme, dismiss: dismiss, connectOtherButton: connectOtherButton, connectOtherLink: connectOtherLink)
                            }
                        }
                    case let .contactViaAddress(contact):
                        logger.debug("planAndConnect, .contactAddress, .contactViaAddress")
                        await MainActor.run {
                            showAskCurrentOrIncognitoProfileConnectContactViaAddressSheet(
                                contact: contact,
                                dismiss: dismiss,
                                cleanup: cleanup
                            )
                        }
                    }
                case let .groupLink(glp):
                    switch glp {
                    case let .ok(groupShortLinkInfo_, groupSLinkData_, ownerVerification):
                        if let groupSLinkData = groupSLinkData_ {
                            logger.debug("planAndConnect, .groupLink, .ok, short link data present")
                            await MainActor.run {
                                showPrepareGroupAlert(
                                    connectionLink: connectionLink,
                                    groupShortLinkInfo: groupShortLinkInfo_,
                                    groupShortLinkData: groupSLinkData,
                                    ownerVerification: ownerVerification,
                                    verifiedDomain: planPopopxName?.nameDomain,
                                    connectOtherButton: connectOtherButton,
                                    connectOtherLink: connectOtherLink,
                                    theme: theme,
                                    dismiss: dismiss,
                                    cleanup: cleanup
                                )
                            }
                        } else {
                            logger.debug("planAndConnect, .groupLink, .ok, no short link data")
                            await MainActor.run {
                                showAskCurrentOrIncognitoProfileSheet(
                                    title: NSLocalizedString("Join group", comment: "new chat sheet title"),
                                    connectionLink: connectionLink,
                                    connectionPlan: connectionPlan,
                                    ownerVerification: ownerVerification,
                                    dismiss: dismiss,
                                    cleanup: cleanup
                                )
                            }
                        }
                    case let .ownLink(groupInfo):
                        logger.debug("planAndConnect, .groupLink, .ownLink")
                        await MainActor.run {
                            if let f = filterKnownGroup {
                                f(groupInfo)
                            }
                            showOwnGroupLinkConfirmConnectSheet(
                                groupInfo: groupInfo,
                                connectionLink: connectionLink,
                                connectionPlan: connectionPlan,
                                dismiss: dismiss,
                                cleanup: cleanup
                            )
                        }
                    case .connectingConfirmReconnect:
                        logger.debug("planAndConnect, .groupLink, .connectingConfirmReconnect")
                        await MainActor.run {
                            showAskCurrentOrIncognitoProfileSheet(
                                title: NSLocalizedString("You are already joining the group!\nRepeat join request?", comment: "new chat sheet title"),
                                actionStyle: .destructive,
                                connectionLink: connectionLink,
                                connectionPlan: connectionPlan,
                                dismiss: dismiss,
                                cleanup: cleanup
                            )
                        }
                    case let .connectingProhibit(groupInfo_):
                        logger.debug("planAndConnect, .groupLink, .connectingProhibit")
                        await MainActor.run {
                            showGroupLinkConnectingAlert(groupInfo: groupInfo_, cleanup: cleanup)
                        }
                    case let .known(groupInfo):
                        logger.debug("planAndConnect, .groupLink, .known")
                        await MainActor.run {
                            if ChatModel.shared.getGroupChat(groupInfo.groupId) == nil {
                                ChatModel.shared.addChat(Chat(chatInfo: .group(groupInfo: groupInfo, groupChatScope: nil)))
                            }
                            if let f = filterKnownGroup {
                                f(groupInfo)
                            } else {
                                showOpenKnownGroupAlert(groupInfo, theme: theme, dismiss: dismiss, connectOtherButton: connectOtherButton, connectOtherLink: connectOtherLink)
                            }
                        }
                    case let .noRelays(groupSLinkData_):
                        logger.debug("planAndConnect, .groupLink, .noRelays")
                        await MainActor.run {
                            if let groupSLinkData = groupSLinkData_ {
                                showOpenChatAlert(
                                    profileName: groupSLinkData.groupProfile.displayName,
                                    profileFullName: groupSLinkData.groupProfile.fullName,
                                    profileImage:
                                        ProfileImage(
                                            imageStr: groupSLinkData.groupProfile.image,
                                            icon: Image(systemName: "antenna.radiowaves.left.and.right.circle.fill"),
                                            size: alertProfileImageSize
                                        ),
                                    theme: theme,
                                    subtitle: NSLocalizedString("Channel has no active relays. Please try to join later.", comment: "alert subtitle"),
                                    cancelTitle: NSLocalizedString("OK", comment: "alert button"),
                                    confirmTitle: nil,
                                    onCancel: { cleanup?() }
                                )
                            } else {
                                showAlert(
                                    NSLocalizedString("Channel temporarily unavailable", comment: "alert title"),
                                    message: NSLocalizedString("Channel has no active relays. Please try to join later.", comment: "alert message")
                                )
                                cleanup?()
                            }
                        }
                    case let .updateRequired(groupSLinkData_):
                        logger.debug("planAndConnect, .groupLink, .updateRequired")
                        await MainActor.run {
                            if let groupSLinkData = groupSLinkData_ {
                                showOpenChatAlert(
                                    profileName: groupSLinkData.groupProfile.displayName,
                                    profileFullName: groupSLinkData.groupProfile.fullName,
                                    profileImage:
                                        ProfileImage(
                                            imageStr: groupSLinkData.groupProfile.image,
                                            icon: Image(systemName: "person.2.circle.fill"),
                                            size: alertProfileImageSize
                                        ),
                                    theme: theme,
                                    subtitle: NSLocalizedString("This group requires a newer version of the app. Please update the app to join.", comment: "alert subtitle"),
                                    cancelTitle: NSLocalizedString("OK", comment: "alert button"),
                                    confirmTitle: nil,
                                    onCancel: { cleanup?() }
                                )
                            } else {
                                showAlert(
                                    NSLocalizedString("App update required", comment: "alert title"),
                                    message: NSLocalizedString("This group requires a newer version of the app. Please update the app to join.", comment: "alert message")
                                )
                                cleanup?()
                            }
                        }
                    }
                case let .error(chatError):
                    logger.debug("planAndConnect, .error \(chatErrorString(chatError))")
                    showAskCurrentOrIncognitoProfileSheet(
                        title: NSLocalizedString("Connect via link", comment: "new chat sheet title"),
                        connectionLink: connectionLink,
                        connectionPlan: nil,
                        dismiss: dismiss,
                        cleanup: cleanup
                    )
                }
            } else if let cleanup {
                await MainActor.run { cleanup() }
            }
        }
    }
}

private func connectContactViaAddress_(_ contact: Contact, dismiss: Bool, incognito: Bool, cleanup: (() -> Void)? = nil) {
    Task {
        if dismiss {
            DispatchQueue.main.async {
                dismissAllSheets(animated: true)
            }
        }
        // The confirm sheet is gone by the time the handshake starts, so without this banner the
        // user stares at an unchanged list for the whole `apiConnect` round trip (real-device
        // first-launch round). The text names the peer, which for the guide flow is the
        // "POPOPX Guide & Support" contact itself.
        await MainActor.run {
            ConnectProgressManager.shared.startConnectProgress(
                String.localizedStringWithFormat(
                    NSLocalizedString("Connecting to %@…", comment: "connection progress"),
                    contact.chatViewName
                )
            )
        }
        let ok = await connectContactViaAddress(contact.contactId, incognito, showAlert: { AlertManager.shared.showAlert($0) })
        await MainActor.run {
            ConnectProgressManager.shared.stopConnectProgress()
        }
        if ok {
            AlertManager.shared.showAlert(connReqSentAlert(.contact))
        }
        cleanup?()
    }
}

private func connectViaLink(
    _ connectionLink: CreatedConnLink,
    connectionPlan: ConnectionPlan?,
    dismiss: Bool,
    incognito: Bool,
    cleanup: (() -> Void)?
) {
    Task {
        // Same blank-wait fix as `connectContactViaAddress_`: link / one-time / group joins all
        // funnel through `apiConnect`, and the "Loading profile…" bar stops when the plan returns.
        await MainActor.run {
            ConnectProgressManager.shared.startConnectProgress(NSLocalizedString("Connecting", comment: "connection progress"))
        }
        let connectResult = await apiConnect(incognito: incognito, connLink: connectionLink)
        await MainActor.run {
            ConnectProgressManager.shared.stopConnectProgress()
        }
        if let (connReqType, pcc) = connectResult {
            let pendingFingerprint = PopopxMeshInviteFingerprintBinder.shared.lookup(
                links: [connectionLink.connFullLink, connectionLink.connShortLink].compactMap { $0 }
            )
            PopopxMeshInviteFingerprintBinder.shared.register(connId: pcc.pccConnId, fingerprint: pendingFingerprint)
            await MainActor.run {
                ChatModel.shared.updateContactConnection(pcc)
            }
            let crt: ConnReqType
            crt = if let plan = connectionPlan {
                planToConnReqType(plan) ?? connReqType
            } else {
                connReqType
            }
            DispatchQueue.main.async {
                if dismiss {
                    dismissAllSheets(animated: true) {
                        AlertManager.shared.showAlert(connReqSentAlert(crt))
                    }
                } else {
                    AlertManager.shared.showAlert(connReqSentAlert(crt))
                }
            }
        } else {
            if dismiss {
                DispatchQueue.main.async {
                    dismissAllSheets(animated: true)
                }
            }
        }
        cleanup?()
    }
}

func openKnownContact(_ contact: Contact, dismiss: Bool, cleanup: (() -> Void)?) {
    if let c = ChatModel.shared.getContactChat(contact.contactId) {
        openKnownChat(c.id, dismiss: dismiss, cleanup: cleanup)
    }
}

func openKnownGroup(_ groupInfo: GroupInfo, dismiss: Bool, cleanup: (() -> Void)?) {
    if let g = ChatModel.shared.getGroupChat(groupInfo.groupId) {
        openKnownChat(g.id, dismiss: dismiss, cleanup: cleanup)
    }
}

func openKnownChat(_ chatId: ChatId, dismiss: Bool, cleanup: (() -> Void)?) {
    if dismiss {
        dismissAllSheets(animated: true) {
            ItemsModel.shared.loadOpenChat(chatId) {
                cleanup?()
            }
        }
    } else {
        ItemsModel.shared.loadOpenChat(chatId) {
            cleanup?()
        }
    }
}

func contactAlreadyConnectingAlert(_ contact: Contact) -> Alert {
    mkAlert(
        title: "Contact already exists",
        message: "You are already connecting to \(contact.displayName)."
    )
}

func groupAlreadyExistsAlert(_ groupInfo: GroupInfo) -> Alert {
    groupInfo.businessChat == nil
    ? mkAlert(
        title: "Group already exists",
        message: "You are already in group \(groupInfo.displayName)."
    )
    : mkAlert(
        title: "Chat already exists",
        message: "You are already connected with \(groupInfo.displayName)."
    )
}

enum ConnReqType: Equatable {
    case invitation
    case contact
    case groupLink

    var connReqSentText: LocalizedStringKey {
        switch self {
        case .invitation: return "You will be connected when your contact's device is online, please wait or check later!"
        case .contact: return "You will be connected when your connection request is accepted, please wait or check later!"
        case .groupLink: return "You will be connected when group link host's device is online, please wait or check later!"
        }
    }
}

private func planToConnReqType(_ connectionPlan: ConnectionPlan) -> ConnReqType? {
    switch connectionPlan {
    case .invitationLink: .invitation
    case .contactAddress: .contact
    case .groupLink: .groupLink
    case .error: nil
    }
}

private func ownerVerificationMessage(_ ov: OwnerVerification?) -> String? {
    switch ov {
    case .verified: NSLocalizedString("Link signature verified.", comment: "owner verification")
    case let .failed(reason): String.localizedStringWithFormat(NSLocalizedString("⚠️ Signature verification failed: %@.", comment: "owner verification"), reason)
    case .none: nil
    }
}

func connReqSentAlert(_ type: ConnReqType) -> Alert {
    return mkAlert(
        title: "Connection request sent!",
        message: type.connReqSentText
    )
}

struct NewChatView_Previews: PreviewProvider {
    static var previews: some View {
        @State var parentAlert: SomeAlert?
        @State var contactConnection: PendingContactConnection? = nil

        NewChatView(
            selection: .invite
        )
    }
}
