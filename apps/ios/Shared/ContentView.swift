//
//  ContentView.swift
//  Shared
//
//  Created by Evgeny Poberezkin on 17/01/2022.
//
// Spec: spec/client/navigation.md

import SwiftUI
import Intents
import POPOPXChat

private enum NoticesSheet: Identifiable {
    case whatsNew(updatedConditions: Bool)
    case updatedConditions

    var id: String {
        switch self {
        case .whatsNew: return "whatsNew"
        case .updatedConditions: return "updatedConditions"
        }
    }
}

// Spec: spec/client/navigation.md#2-root-view
struct ContentView: View {
    @EnvironmentObject var chatModel: ChatModel
    @ObservedObject var alertManager = AlertManager.shared
    @ObservedObject var callController = CallController.shared
    // Spec: spec/client/navigation.md#4-sheet-presentation
    @ObservedObject var appSheetState = AppSheetState.shared
    @Environment(\.colorScheme) var colorScheme
    @EnvironmentObject var theme: AppTheme
    @EnvironmentObject var sceneDelegate: SceneDelegate

    // Spec: spec/client/navigation.md#2-root-view
    var contentAccessAuthenticationExtended: Bool

    @Environment(\.scenePhase) var scenePhase
    @State private var automaticAuthenticationAttempted = false
    @State private var canConnectViewCall = false
    @State private var lastSuccessfulUnlock: TimeInterval? = nil

    @AppStorage(DEFAULT_SHOW_LA_NOTICE) private var prefShowLANotice = false
    @AppStorage(DEFAULT_LA_NOTICE_SHOWN) private var prefLANoticeShown = false
    @AppStorage(DEFAULT_PERFORM_LA) private var prefPerformLA = false
    @AppStorage(DEFAULT_PRIVACY_PROTECT_SCREEN) private var protectScreen = false
    @AppStorage(DEFAULT_NOTIFICATION_ALERT_SHOWN) private var notificationAlertShown = false
    @State private var noticesShown = false
    @State private var noticesSheetItem: NoticesSheet? = nil
    @State private var showChooseLAMode = false
    @State private var showSetPasscode = false
    @State private var waitingForOrPassedAuth = true
    /// Raised by the initialization watchdog when the "Opening app…" state outlives its deadline,
    /// so the spinner is replaced by an explanatory Retry button instead of spinning forever.
    @State private var initStalled = false
    @State private var chatListUserPickerSheet: UserPickerSheet? = nil
    /// Held so this view re-renders when the eco router asks for a page; the router is a singleton, not owned here.
    /// For the same reason `BotMenuBarView.swift:81` holds `PopopxEcoStore.shared`.
    @State private var ecoRouter = PopopxEcoRouter.shared
    /// The business router is held for the same reason: its `joinRequest` is written from the scan and
    /// deep-link entries, and only holding the singleton makes that write present the join sheet here.
    @State private var businessRouter = PopopxBusinessRouter.shared
    /// The membership gate is held for the same `@Observable` reason: `paywallPresented` is written from outside
    /// SwiftUI (a compose button, a call, a deep link), and only holding the singleton makes those writes redraw this view.
    @State private var membershipGate = PopopxMembershipGate.shared

    private let callTopPadding: CGFloat = 40

    private var accessAuthenticated: Bool {
        chatModel.contentViewAccessAuthenticated || contentAccessAuthenticationExtended
    }

    /// The desktop-takeover lock is up exactly while the remote-control session is connected;
    /// the derivation lives in `PopopxDesktopLockState` so the state machine is unit-testable.
    private var desktopTakeoverActive: Bool {
        if case .locked = PopopxDesktopLockState.state(of: chatModel.remoteCtrlSession) { true } else { false }
    }

    var body: some View {
        if #available(iOS 16.0, *) {
            allViews()
                .scrollContentBackground(.hidden)
        } else {
            // on iOS 15 scroll view background disabled in SceneDelegate
            allViews()
        }
    }

    func allViews() -> some View {
        ZStack {
            let showCallArea = chatModel.activeCall != nil && chatModel.activeCall?.callState != .waitCapabilities && chatModel.activeCall?.callState != .invitationAccepted
            // contentView() has to be in a single branch, so that enabling authentication doesn't trigger re-rendering and close settings.
            // i.e. with separate branches like this settings are closed: `if prefPerformLA { ... contentView() ... } else { contentView() }
            if !prefPerformLA || accessAuthenticated {
                contentView()
                    .padding(.top, showCallArea ? callTopPadding : 0)
            } else {
                lockButton()
                    .padding(.top, showCallArea ? callTopPadding : 0)
            }

            if showCallArea, let call = chatModel.activeCall {
                VStack {
                    activeCallInteractiveArea(call)
                    Spacer()
                }
            }

            if chatModel.showCallView, let call = chatModel.activeCall {
                callView(call)
            }

            if chatListUserPickerSheet == nil, let la = chatModel.laRequest {
                LocalAuthView(authRequest: la)
                    .onDisappear {
                        // this flag is separate from accessAuthenticated to show initializationView while we wait for authentication
                        waitingForOrPassedAuth = accessAuthenticated
                    }
            } else if showSetPasscode {
                SetAppPasscodeView {
                    chatModel.contentViewAccessAuthenticated = true
                    prefPerformLA = true
                    showSetPasscode = false
                    privacyLocalAuthModeDefault.set(.passcode)
                    alertManager.showAlert(laTurnedOnAlert())
                } cancel: {
                    prefPerformLA = false
                    showSetPasscode = false
                    alertManager.showAlert(laPasscodeNotSetAlert())
                }
            } else if chatModel.chatDbStatus == nil && chatModel.chatInitError == nil && AppChatState.shared.value != .stopped && waitingForOrPassedAuth {
                initializationView()
            }

            // The desktop-takeover lock sits above every surface this ZStack owns — tabs, calls,
            // the app-lock gate — and is the only interactive layer while shown. It is a plain
            // layer, not a sheet, so it appears synchronously with the state change and cannot
            // be swiped away; Disconnect is the only way out (or the Mac hanging up).
            if case let .locked(deviceName, endpoint) = PopopxDesktopLockState.state(of: chatModel.remoteCtrlSession) {
                PopopxDesktopSessionLockView(deviceName: deviceName, endpoint: endpoint) {
                    Task {
                        if let error = await PopopxDesktopTakeover.disconnect() {
                            showErrorAlert(error, NSLocalizedString("Error", comment: "desktop takeover lock: disconnect failure alert title"))
                        }
                    }
                }
            }
        }
        .alert(isPresented: $alertManager.presentAlert) { alertManager.alertView! }
        .confirmationDialog("POPOPX Lock mode", isPresented: $showChooseLAMode, titleVisibility: .visible) {
            Button("System authentication") { initialEnableLA() }
            Button("Passcode entry") { showSetPasscode = true }
        }
        // The membership paywall attaches here, not inside `mainView()`: that ZStack already carries the notices sheet and the
        // eco channel sheet, and two `.sheet` modifiers on one view keep only one presentation. This ZStack is its own
        // presentation context, and it exists even before onboarding completes, so a link-triggered gate can present on any stage.
        // The lock condition is deliberate: the page sells before the user has unlocked, so it is deferred until after
        // authentication — the flag stays raised, and the sheet presents the moment `accessAuthenticated` turns true.
        .sheet(isPresented: Binding(
            get: { (!prefPerformLA || accessAuthenticated) && membershipGate.paywallPresented },
            set: { membershipGate.paywallPresented = $0 }
        ), onDismiss: {
            // A purchase, a restore, or nothing — all three end with the same question: does an entitlement exist *now*?
            Task { await membershipGate.refresh() }
        }) {
            PopopxBadgePaywallView(showsMembershipNotice: true)
        }
        .onChange(of: scenePhase) { oldPhase, phase in
            logger.debug("scenePhase was \(String(describing: oldPhase)), now \(String(describing: phase))")
            switch (phase) {
            case .background:
                // also see .onChange(of: scenePhase) in POPOPXApp: on entering background
                // it remembers enteredBackgroundAuthenticated and sets chatModel.contentViewAccessAuthenticated to false
                automaticAuthenticationAttempted = false
                canConnectViewCall = false
            case .active:
                canConnectViewCall = !prefPerformLA || contentAccessAuthenticationExtended || unlockedRecently()

                // The subscription may have changed while the app was away (renewal, revocation, or an Apple billing
                // "problem" resolving), so the gate's cached answer is refreshed on every foreground, not only at launch.
                Task { await membershipGate.refresh() }
                
                // condition `!chatModel.contentViewAccessAuthenticated` is required for when authentication is enabled in settings or on initial notice
                if prefPerformLA && !chatModel.contentViewAccessAuthenticated {
                    if AppChatState.shared.value != .stopped {
                        if contentAccessAuthenticationExtended {
                            chatModel.contentViewAccessAuthenticated = true
                        } else {
                            if !automaticAuthenticationAttempted {
                                automaticAuthenticationAttempted = true
                                // authenticate if call kit call is not in progress
                                if !(CallController.useCallKit() && chatModel.showCallView && chatModel.activeCall != nil) {
                                    authenticateContentViewAccess()
                                }
                            }
                        }
                    } else {
                        // when app is stopped automatic authentication is not attempted
                        chatModel.contentViewAccessAuthenticated = contentAccessAuthenticationExtended
                    }
                }
            default:
                break
            }
        }
        .onAppear {
            reactOnDarkThemeChanges(systemInDarkThemeCurrently)
        }
        .onChange(of: colorScheme) { _, scheme in
            // It's needed to update UI colors when iOS wants to make screenshot after going to background,
            // so when a user changes his global theme from dark to light or back, the app will adapt to it
            reactOnDarkThemeChanges(scheme == .dark)
        }
        .onChange(of: theme.name) {
            ThemeManager.adjustWindowStyle()
        }
        .onChange(of: desktopTakeoverActive) { _, locked in
            if locked {
                // A sheet is a separate presentation window and would float above the lock:
                // the pairing page that just connected, a scanner or the paywall must all go.
                dismissAllSheets(animated: false)
            }
            PopopxDesktopTakeover.setInteractivePop(!locked)
            AppDelegate.keepScreenOn(locked)
        }
    }

    // Spec: spec/client/navigation.md#2-root-view
    @ViewBuilder private func contentView() -> some View {
        if let status = chatModel.chatDbStatus, status != .ok {
            DatabaseErrorView(status: status)
        } else if let error = chatModel.chatInitError {
            chatInitRecoveryView(error)
        } else if !chatModel.v3DBMigration.startChat {
            MigrateToAppGroupView()
        } else if let step = chatModel.onboardingStage {
            if case .onboardingComplete = step,
               chatModel.currentUser != nil {
                mainView()
            } else {
                OnboardingView(onboarding: step)
            }
        }
    }

    // Spec: spec/client/navigation.md#6-call-overlay
    @ViewBuilder private func callView(_ call: Call) -> some View {
        if CallController.useCallKit() {
            ActiveCallView(call: call, canConnectCall: Binding.constant(true))
                .onDisappear {
                    if prefPerformLA && !accessAuthenticated { authenticateContentViewAccess() }
                }
        } else {
            ActiveCallView(call: call, canConnectCall: $canConnectViewCall)
            if prefPerformLA && !accessAuthenticated {
                Rectangle()
                    .fill(colorScheme == .dark ? .black : .white)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                lockButton()
            }
        }
    }

    // Spec: spec/client/navigation.md#6-call-overlay
    private func activeCallInteractiveArea(_ call: Call) -> some View {
        HStack {
            Text(call.contact.displayName).font(PopopxType.body).foregroundStyle(PopopxPalette.onSuccess)
            Spacer()
            CallDuration(call: call)
        }
        .padding(.horizontal)
        .frame(height: callTopPadding)
        .background(PopopxPalette.success)
        .onTapGesture {
            chatModel.activeCallViewIsCollapsed = false
        }
    }

    struct CallDuration: View {
        let call: Call
        @State var text: String = ""
        @State var timer: Timer? = nil

        var body: some View {
            Text(text).frame(minWidth: text.count <= 5 ? 52 : 77, alignment: .leading).offset(x: 4).font(PopopxType.body).foregroundStyle(PopopxPalette.onSuccess)
            .onAppear {
                timer = Timer.scheduledTimer(withTimeInterval: 0.3, repeats: true) { timer in
                    if let connectedAt = call.connectedAt {
                        text = durationText(Int(Date.now.timeIntervalSince1970 - connectedAt.timeIntervalSince1970))
                    }
                }
            }
            .onDisappear {
                _ = timer?.invalidate()
            }
        }
    }

    // Spec: spec/client/navigation.md#7-authentication-gate
    private func lockButton() -> some View {
        Button(action: authenticateContentViewAccess) { Label("Unlock", systemImage: "lock") }
    }

    private func initializationView() -> some View {
        VStack(spacing: 16) {
            ProgressView().scaleEffect(2)
            Text("Opening app…")
                .padding()
            if initStalled {
                Button("Retry") {
                    initStalled = false
                    chatModel.chatInitError = nil
                    initChatAndMigrate()
                }
                .buttonStyle(OnboardingButtonStyle(isDisabled: false))
                .padding(.horizontal, 24)
                .padding(.top, 8)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity )
        .background(
            Rectangle()
                .fill(PopopxPalette.base)
        )
        // Hard deadline for the "Opening app…" spinner: if the database status is still unknown
        // when the watchdog fires, surface Retry instead of loading forever. A slow-but-healthy
        // open returns early on the first poll and never trips this.
        .task(id: initStalled) {
            guard !initStalled else { return }
            let started = ContinuousClock.now
            while !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(200))
                if Task.isCancelled { return }
                if chatModel.chatDbStatus != nil || chatModel.chatInitError != nil { return }
                if ContinuousClock.now - started >= PopopxOnboardingWatchdog.stepTimeout {
                    let state = AppChatState.shared.value
                    let stage = chatModel.onboardingStage.map { "\($0)" } ?? "nil"
                    let seconds = Int(PopopxOnboardingWatchdog.stepTimeout.components.seconds)
                    logger.error("initializationView: still waiting after \(seconds) s — appState=\(state.rawValue), protectedDataAvailable=\(UIApplication.shared.isProtectedDataAvailable), appPasswordSet=\(kcAppPassword.get() != nil), selfDestructPasswordSet=\(kcSelfDestructPassword.get() != nil), chatInitialized=\(chatModel.chatInitialized), ctrlInitInProgress=\(chatModel.ctrlInitInProgress), onboardingStage=\(stage)")
                    initStalled = true
                    return
                }
            }
        }
    }

    private func chatInitRecoveryView(_ error: String) -> some View {
        VStack(spacing: 16) {
            Image(systemName: "exclamationmark.triangle")
                .font(.system(size: 44, weight: .semibold))
                .foregroundStyle(PopopxPalette.warningInk)
            Text("Error opening chat")
                .font(PopopxType.title)
                .foregroundStyle(PopopxPalette.label)
            Text(error)
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .multilineTextAlignment(.center)
            Button("Retry") {
                chatModel.chatInitError = nil
                initChatAndMigrate()
            }
            .buttonStyle(OnboardingButtonStyle(isDisabled: false))
            .padding(.horizontal, 24)
            .padding(.top, 8)
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(PopopxPalette.base)
    }

    private func mainView() -> some View {
        ZStack(alignment: .top) {
            MainTabView()
                .redacted(reason: appSheetState.redactionReasons(protectScreen))
            .onAppear {
                // Onboarding's start chain runs off the navigation path; if it failed or was
                // skipped, retry it once the main UI is on screen instead of leaving chat stopped.
                // Only when this session already attempted an onboarding start: a chat the user
                // explicitly left stopped must not be started behind their back.
                if chatModel.chatRunning != true && PopopxOnboardingRuntime.shared.hasAttempted {
                    PopopxOnboardingRuntime.shared.startIfNeeded()
                }
                // Connect only after the notifications prompt is resolved: the system prompt suspends
                // the app (scene .inactive), which kills an in-flight connect and makes
                // getTopViewController() nil. Deferring keeps the URL until the app is active again.
                let openingViaLink = pendingConnectUrl != nil
                requestNtfAuthorization(showDeniedAlert: !openingViaLink) {
                    connectViaUrl()
                }
                if !openingViaLink {
                    // Local Authentication notice is to be shown on next start after onboarding is complete
                    if (!prefLANoticeShown && prefShowLANotice && chatModel.chats.count > 2) {
                        prefLANoticeShown = true
                        alertManager.showAlert(laNoticeAlert())
                    } else if !chatModel.showCallView && CallController.shared.activeCallInvitation == nil {
                        DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
                            if !noticesShown {
                                let showWhatsNew = shouldShowWhatsNew()
                                let showUpdatedConditions = if case .review = chatModel.conditions.conditionsAction { true } else { false }
                                noticesShown = showWhatsNew || showUpdatedConditions
                                if showWhatsNew {
                                    noticesSheetItem = .whatsNew(updatedConditions: showUpdatedConditions)
                                } else if showUpdatedConditions {
                                    noticesSheetItem = .updatedConditions
                                }
                            }
                        }
                    }
                    showReRegisterTokenAlert()
                }
                prefShowLANotice = true
            }
            .onChange(of: chatModel.appOpenUrl) { connectViaUrl() }
            .onChange(of: chatModel.reRegisterTknStatus) { showReRegisterTokenAlert() }
            .sheet(item: $noticesSheetItem) { item in
                switch item {
                case let .whatsNew(updatedConditions):
                    WhatsNewView(updatedConditions: updatedConditions)
                        .modifier(ThemedBackground())
                        .if(updatedConditions) { v in
                            v.task { await setConditionsNotified_() }
                        }
                case .updatedConditions:
                    UsageConditionsView(currUserServers: Binding.constant([]), userServers: Binding.constant([]))
                        .modifier(ThemedBackground(grouped: true))
                        .task { if chatModel.conditions.conditionsAction?.showNotice ?? false { await setConditionsNotified_() } }
                }
            }
            if chatModel.setDeliveryReceipts {
                SetDeliveryReceiptsView()
            }
            IncomingCallView()
            // The business join sheet needs a host whose body is a real view at all times: `IncomingCallView`
            // renders nothing while no call is up, and a sheet anchored to a body-less view can go uninstalled.
            // This invisible sibling never leaves the hierarchy, and being a presentation child of its own it
            // cannot displace the notices sheet (`MainTabView`), the eco channel sheet (this ZStack chain) or
            // the paywall — two `.sheet` modifiers on one view keep only one presentation.
            Color.clear
                .frame(width: 0, height: 0)
                .accessibilityHidden(true)
                .sheet(item: $businessRouter.joinRequest) { request in
                    PopopxBusinessJoinSheet(request: request)
                }
        }
        .onContinueUserActivity("INStartCallIntent", perform: processUserActivity)
        .onContinueUserActivity(NSUserActivityTypeBrowsingWeb) { userActivity in
            if let url = userActivity.webpageURL {
                logger.debug("onContinueUserActivity.NSUserActivityTypeBrowsingWeb: \(url)")
                chatModel.appOpenUrl = url
            }
        }
        // The encrypted-channel page deliberately does NOT sit in the chain above, on `MainTabView()`, where a second `.sheet`
        // already presents the whats-new / usage-conditions notices. Two `.sheet` modifiers on the same view are not two
        // presentations: SwiftUI keeps one, so `open_channel` from a card or the menu bar was silently dropped whenever a notice
        // happened to be up on a cold launch. Attaching it to the enclosing `ZStack` gives it its own presentation context, so the
        // only remaining exclusion is UIKit's, which is the honest one: a page already on screen is not stacked under a notice.
        .sheet(item: $ecoRouter.channelPageRequest) { request in
            // `sheet(item:)` clears the binding when the page is dismissed, so the router never holds a stale request that would
            // re-present on the next render.
            ChannelKeyManagementView(channelId: request.channelId, initialURI: request.importURI)
        }
    }

    private func setConditionsNotified_() async {
        do {
            let conditionsId = ChatModel.shared.conditions.currentConditions.conditionsId
            try await setConditionsNotified(conditionsId: conditionsId)
        } catch let error {
            logger.error("setConditionsNotified error: \(responseError(error))")
        }
    }

    private func processUserActivity(_ activity: NSUserActivity) {
        if let intent = activity.interaction?.intent as? INStartCallIntent {
            callToRecentContact(intent.contacts, intent.callCapability == .videoCall ? .video : .audio)
        }
    }

    private func callToRecentContact(_ contacts: [INPerson]?, _ mediaType: CallMediaType) {
        logger.debug("callToRecentContact")
        if let contactId = contacts?.first?.personHandle?.value,
           let chat = chatModel.getChat(contactId),
           case let .direct(contact) = chat.chatInfo {
            let activeCall = chatModel.activeCall
            // This line works when a user clicks on a video button in CallKit UI while in call.
            // The app tries to make another call to the same contact and overwite activeCall instance making its state broken
            if let activeCall, contactId == activeCall.contact.id, mediaType == .video, !activeCall.hasVideo {
                Task {
                    await chatModel.callCommand.processCommand(.media(source: .camera, enable: true))
                }
            } else if activeCall == nil {
                logger.debug("callToRecentContact: schedule call")
                DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
                    CallController.shared.startCall(contact, mediaType)
                }
            }
        }
    }

    // Spec: spec/client/navigation.md#7-authentication-gate
    private func unlockedRecently() -> Bool {
        if let lastSuccessfulUnlock = lastSuccessfulUnlock {
            return ProcessInfo.processInfo.systemUptime - lastSuccessfulUnlock < 2
        } else {
            return false
        }
    }

    private func authenticateContentViewAccess() {
        logger.debug("DEBUGGING: authenticateContentViewAccess")
        dismissAllSheets(animated: false) {
            logger.debug("DEBUGGING: authenticateContentViewAccess, in dismissAllSheets callback")
            chatModel.chatId = nil

            authenticate(reason: NSLocalizedString("Unlock app", comment: "authentication reason"), selfDestruct: true) { laResult in
                logger.debug("DEBUGGING: authenticate callback: \(String(describing: laResult))")
                switch (laResult) {
                case .success:
                    chatModel.contentViewAccessAuthenticated = true
                    canConnectViewCall = true
                    lastSuccessfulUnlock = ProcessInfo.processInfo.systemUptime
                case .failed:
                    chatModel.contentViewAccessAuthenticated = false
                    if privacyLocalAuthModeDefault.get() == .passcode {
                        AlertManager.shared.showAlert(laFailedAlert())
                    }
                case .unavailable:
                    prefPerformLA = false
                    canConnectViewCall = true
                    AlertManager.shared.showAlert(laUnavailableTurningOffAlert())
                }
            }
        }
    }

    func requestNtfAuthorization(showDeniedAlert: Bool = true, whenDone: (() -> Void)? = nil) {
        NtfManager.shared.requestAuthorization(
            onDeny: {
                if showDeniedAlert, !notificationAlertShown {
                    notificationAlertShown = true
                    alertManager.showAlert(notificationAlert())
                }
            },
            onAuthorized: { notificationAlertShown = false },
            whenDone: { if let whenDone { DispatchQueue.main.async(execute: whenDone) } }
        )
    }

    func laNoticeAlert() -> Alert {
        Alert(
            title: Text("POPOPX Lock"),
            message: Text("To protect your information, turn on POPOPX Lock.\nYou will be prompted to complete authentication before this feature is enabled."),
            primaryButton: .default(Text("Turn on")) { showChooseLAMode = true },
            secondaryButton: .cancel()
         )
    }

    private func initialEnableLA () {
        privacyLocalAuthModeDefault.set(.system)
        authenticate(reason: NSLocalizedString("Enable POPOPX Lock", comment: "authentication reason")) { laResult in
            switch laResult {
            case .success:
                chatModel.contentViewAccessAuthenticated = true
                prefPerformLA = true
                alertManager.showAlert(laTurnedOnAlert())
            case .failed:
                prefPerformLA = false
                alertManager.showAlert(laFailedAlert())
            case .unavailable:
                prefPerformLA = false
                alertManager.showAlert(laUnavailableInstructionAlert())
            }
        }
    }

    func notificationAlert() -> Alert {
        Alert(
            title: Text("Notifications are disabled!"),
            message: Text("The app can notify you when you receive messages or contact requests - please open settings to enable."),
            primaryButton: .default(Text("Open Settings")) {
                DispatchQueue.main.async {
                    UIApplication.shared.open(URL(string: UIApplication.openSettingsURLString)!, options: [:], completionHandler: nil)
                }
            },
            secondaryButton: .cancel()
        )
    }

    // Spec: spec/client/navigation.md#5-deep-linking
    // a URL opened via link that is ready to be connected now (appOpenUrl immediately, or
    // appOpenUrlLater once the app is active — see .onChange(of: scenePhase) in POPOPXApp)
    private var pendingConnectUrl: URL? {
        let m = ChatModel.shared
        if let url = m.appOpenUrl { return url }
        if let url = m.appOpenUrlLater, AppChatState.shared.value == .active, scenePhase == .active { return url }
        return nil
    }

    func connectViaUrl() {
        let m = ChatModel.shared
        guard let url = pendingConnectUrl else { return }
        if m.appOpenUrl != nil { m.appOpenUrl = nil } else { m.appOpenUrlLater = nil }
        connectViaUrl_(url)
    }

    func connectViaUrl_(_ url: URL) {
        // A `popopx://link-device` offer is its own handshake and never reaches the connection
        // classifier — it is asked before the eco handler for the same reason that handler precedes
        // the scheme branch: an unmatched host would otherwise fall into "URL is invalid".
        if PopopxDeviceSyncManager.shared.handleURLOpen(url) { return }
        // A PECS device-pairing code is a signed-grant flow, never a chat connection: it is asked
        // here for the same reason the device-link offer is — an unmatched `popopx://` host would
        // otherwise fall into "URL is invalid".
        if PopopxPECSPairInbox.shared.handleURLOpen(url) { return }
        // An ESP32 hardware node pairing code (`PXQ1`) is its own PXH1/PXA1 handshake: the root view
        // presents the pairing sheet, so an unmatched `popopx://` host never falls to "URL is invalid".
        if PopopxHardwarePairInbox.shared.handleURLOpen(url) { return }
        // A health brief link is a local import, not a chat connection: parsed and sealed here so
        // an unmatched host never falls into "URL is invalid"; a malformed one deliberately does.
        if PopopxHealthBriefLinkRouter.shared.handleURLOpen(url) { return }
        // A `popopx://health/sync` link is the Shortcuts one-shot trigger: the router performs the
        // single read and reports through the shared alert, so it never reaches the classifier.
        if PopopxHealthSyncLinkRouter.shared.handleURLOpen(url) { return }
        // A broadcast invite is redeemed before any join: the channel keys must land on this phone
        // even if the group join itself is interrupted, and a failed redemption gets its own alert
        // rather than the generic "URL is invalid".
        if url.scheme?.lowercased() == "popopx", url.host?.lowercased() == "bc-invite" {
            let store = PopopxBroadcastStore.shared
            if store.handleIncomingURL(url),
               let groupLink = store.lastRedeemedInvite?.groupLink,
               !groupLink.isEmpty {
                dismissAllSheets() {
                    planAndConnect(groupLink, theme: theme, dismiss: false)
                }
            } else {
                AlertManager.shared.showAlert(Alert(
                    title: Text(NSLocalizedString("Broadcast invite", comment: "alert title")),
                    message: Text(NSLocalizedString("This broadcast invite is expired or has already been used on this phone.", comment: "alert message"))
                ))
            }
            return
        }
        // The business join link (`popopx://service/<service_id>?fp=…&channel=…`) shares the `service`
        // host with the eco form but is disjoint by its mandatory path segment; it is asked before the
        // eco handler so the router's strict grammar — never the eco frame parser — owns it. A
        // malformed business link gets the router's specific "invalid service code" alert.
        if PopopxBusinessRouter.shared.handleURLOpen(url) { return }
        // The eco service/sso links are asked first, before the scheme branch below: an unmatched `popopx://` host has an empty
        // `url.path`, so it would reach the "URL is invalid" alert, and a matched one must not also start the ordinary connection
        // dispatch. Returning here also skips `dismissAllSheets`, because the handler reaches the app's own dismissing paths
        // (`planAndConnect(dismiss:)` / `openKnownChat(dismiss:)`) instead. See `PopopxEcoDeepLinkHandler` for why the mount is here
        // rather than on `.onOpenURL`.
        if PopopxEcoDeepLinkHandler.handle(url: url) { return }
        dismissAllSheets() {
            var path = url.path
            if isAppLink(url) {
                // branched on the scheme before the connection dispatch, which an app link must never reach
                openAppLink(url)
            } else if path == "/r" {
                showAlert(
                    NSLocalizedString("Relay address", comment: "alert title"),
                    message: NSLocalizedString("This is a chat relay address, it cannot be used to connect.", comment: "alert message")
                )
            } else if path.hasPrefix("/i/v1/") {
                // The published share form. Handed on as a URL: `planAndConnect` is the one place that
                // opens the envelope, so a universal link and a pasted code cannot drift apart. The
                // exact-equality branch below cannot cover it — the code is variable-length.
                planAndConnect(
                    url.absoluteString,
                    theme: theme,
                    dismiss: false
                )
            } else if (path == "/contact" || path == "/invitation" || path == "/a" || path == "/c" || path == "/g" || path == "/i") {
                path.removeFirst()
                let link = url.absoluteString.replacingOccurrences(of: "///\(path)", with: "/\(path)")
                planAndConnect(
                    link,
                    theme: theme,
                    dismiss: false
                )
            } else {
                AlertManager.shared.showAlert(Alert(title: Text("Error: URL is invalid")))
            }
        }
    }

    func showReRegisterTokenAlert() {
        dismissAllSheets() {
            let m = ChatModel.shared
            if let errorTknStatus = m.reRegisterTknStatus, let token = chatModel.deviceToken {
                chatModel.reRegisterTknStatus = nil
                AlertManager.shared.showAlert(Alert(
                    title: Text("Notifications error"),
                    message: Text(tokenStatusInfo(errorTknStatus, register: true)),
                    primaryButton: .default(Text("Register")) { reRegisterToken(token: token) },
                    secondaryButton: .cancel()
                ))
            }
        }
    }
}

// the app's own scheme, for every link that is not a connection link, which stays on popopx:
// simplexchat: stays accepted, and stays registered, for the links issued before the move
private let appLinkSchemes = ["popopxchat", "simplexchat"]
func isAppLink(_ url: URL) -> Bool {
    guard let scheme = url.scheme?.lowercased() else { return false }
    return appLinkSchemes.contains(scheme)
}

// a link type added in a later version reaches this build too, so an unknown path asks for an update
private func openAppLink(_ url: URL) {
    AlertManager.shared.showAlert(Alert(title: Text("Update the app to open this link.")))
}

final class AlertManager: ObservableObject {
    static let shared = AlertManager()
    @Published var presentAlert = false
    @Published var alertView: Alert?

    private let alertLock = NSLock()
    private var alertGeneration: UInt64 = 0

    func showAlert(_ alert: Alert) {
        logger.debug("AlertManager.showAlert")
        alertLock.lock()
        alertGeneration &+= 1
        let generation = alertGeneration
        alertLock.unlock()
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) { [weak self] in
            guard let self else { return }
            self.alertLock.lock()
            let isCurrent = self.alertGeneration == generation
            self.alertLock.unlock()
            guard isCurrent else { return }
            self.alertView = alert
            self.presentAlert = true
        }
    }

    /// Cancels both a still-pending delayed alert and one already on screen. Used when a late
    /// profile-creation success arrives after the timeout alert was scheduled or presented.
    func dismissAlert() {
        alertLock.lock()
        alertGeneration &+= 1
        alertLock.unlock()
        let apply: () -> Void = { [weak self] in self?.presentAlert = false }
        if Thread.isMainThread {
            apply()
        } else {
            DispatchQueue.main.async(execute: apply)
        }
    }

    func showAlertMsg(title: LocalizedStringKey, message: LocalizedStringKey? = nil) {
        showAlert(mkAlert(title: title, message: message))
    }
}

func mkAlert(title: LocalizedStringKey, message: LocalizedStringKey? = nil) -> Alert {
    if let message = message {
        return Alert(title: Text(title), message: Text(message))
    } else {
        return Alert(title: Text(title))
    }
}

//struct ContentView_Previews: PreviewProvider {
//    static var previews: some View {
//        ContentView(text: "Hello!")
//    }
//}
