//
//  AddChannelView.swift
//  POPOPX (iOS)
//
//  Created by spaced4ndy on 23.02.2026.
//  Copyright © 2026 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//

import SwiftUI
import POPOPXChat
import PopopxMeshKit

struct AddChannelView: View {
    @Environment(\.colorScheme) var colorScheme
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject var m: ChatModel
    @EnvironmentObject var theme: AppTheme
    @StateObject private var channelRelaysModel = ChannelRelaysModel.shared
    @State private var profile = GroupProfile(displayName: "", fullName: "")
    @FocusState private var focusDisplayName: Bool
    @State private var showChooseSource = false
    @State private var showImagePicker = false
    @State private var showTakePhoto = false
    @State private var chosenImage: UIImage? = nil
    @State private var hasRelays = true
    @State private var groupInfo: GroupInfo? = nil
    @State private var groupLink: GroupLink? = nil
    @State private var groupRelays: [GroupRelay] = []
    @State private var creation = PopopxChannelCreationState()
    @State private var showLinkStep = false
    @State private var relayListExpanded = false
    @State private var relaysStalled = false
    @State private var relayProgressEpoch = 0
    @State private var relayRetryInFlight = false
    @State private var graceEntryTask: Task<Void, Never>? = nil

    private var isCreatingChannel: Bool { creation.status == .creating }
    private var creationFailed: Bool { creation.status == .failed }

    var body: some View {
        Group {
            if showLinkStep, let gInfo = groupInfo {
                linkStepView(gInfo)
            } else if let gInfo = groupInfo {
                progressStepView(gInfo)
            } else {
                profileStepView()
            }
        }
    }

    // MARK: - Step 1: Profile

    private func profileStepView() -> some View {
        List {
            Group {
                HStack(spacing: 0) {
                    Spacer(minLength: 0)
                    ZStack(alignment: .center) {
                        ZStack(alignment: .topTrailing) {
                            ProfileImage(imageStr: profile.image, icon: Image(systemName: "antenna.radiowaves.left.and.right.circle.fill"), size: 128)
                            if profile.image != nil {
                                Button {
                                    profile.image = nil
                                } label: {
                                    Image(systemName: "multiply")
                                        .resizable()
                                        .aspectRatio(contentMode: .fit)
                                        .frame(width: 12)
                                }
                            }
                        }
                        editImageButton { showChooseSource = true }
                            .buttonStyle(BorderlessButtonStyle())
                    }
                    .padding(.horizontal, 10) // Offsets transparent space built into 3D asset
                    #if POPOPX_ASSETS || SIMPLEX_ASSETS
                    Spacer(minLength: 0)
                    Image(colorScheme == .light ? "create-channel" : "create-channel-light")
                        .resizable()
                        .scaledToFit()
                        .frame(height: 140)
                    #endif
                    Spacer(minLength: 0)
                }
            }
            .listRowBackground(Color.clear)
            .listRowSeparator(.hidden)
            .listRowInsets(EdgeInsets(top: 8, leading: 0, bottom: 0, trailing: 0))

            Section {
                channelNameTextField()
                NavigationLink(value: ServersDestination.networkAndServers) {
                    let color: Color = hasRelays ? .accentColor : .orange
                    settingsRow("externaldrive.connected.to.line.below", color: color) {
                        Text("Configure relays").foregroundColor(color)
                    }
                }
                let canCreate = canCreateProfile() && hasRelays && !isCreatingChannel
                Button(action: createChannel) {
                    settingsRow("checkmark", color: canCreate ? theme.colors.primary : theme.colors.secondary) { Text("Create public channel") }
                }
                .disabled(!canCreate)
                if isCreatingChannel {
                    HStack(spacing: 8) {
                        ProgressView()
                        Text("Creating channel")
                            .foregroundColor(theme.colors.secondary)
                    }
                    Button("Cancel", role: .cancel) {
                        cancelCreateRequest()
                    }
                }
            } footer: {
                if !hasRelays {
                    ServersWarningView(warnStr: NSLocalizedString("Enable at least one chat relay in Network & Servers.", comment: "channel creation warning"))
                } else {
                    let name = ChatModel.shared.currentUser?.displayName ?? ""
                    Text("Your profile **\(name)** will be shared with channel relays and subscribers.\nRelays can access channel messages.")
                        .foregroundColor(theme.colors.secondary)
                }
            }
            .compactSectionSpacing()

            if creationFailed {
                Section {
                    // One redacted sentence: no relay name, host, port or raw error code reaches
                    // this screen. The retry is the only action that names the next step.
                    Text(Self.channelCreationFailureMessage)
                        .foregroundColor(theme.colors.secondary)
                    Button {
                        createChannel()
                    } label: {
                        Label("Retry", systemImage: "arrow.clockwise")
                    }
                }
            }
        }
        .onAppear {
            Task { hasRelays = await checkHasRelays() }
            DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
                focusDisplayName = true
            }
        }
        .confirmationDialog("Channel image", isPresented: $showChooseSource, titleVisibility: .visible) {
            Button("Take picture") { showTakePhoto = true }
            Button("Choose from library") { showImagePicker = true }
        }
        .fullScreenCover(isPresented: $showTakePhoto) {
            ZStack {
                Color.black.edgesIgnoringSafeArea(.all)
                CameraImagePicker(image: $chosenImage)
            }
        }
        .sheet(isPresented: $showImagePicker) {
            LibraryImagePicker(image: $chosenImage) { _ in
                await MainActor.run { showImagePicker = false }
            }
        }
        .onChange(of: chosenImage) { _, image in
            Task {
                let resized: String? = if let image {
                    await resizeImageToStrSize(cropToSquare(image), maxDataSize: 12500)
                } else {
                    nil
                }
                await MainActor.run { profile.image = resized }
            }
        }
        .onDisappear {
            // Leaving the screen makes every in-flight attempt stale: a late success is deleted
            // instead of attaching a channel to a page the user has already left.
            creation.cancel()
        }
        .modifier(ThemedBackground(grouped: true))
    }

    private func channelNameTextField() -> some View {
        ZStack(alignment: .leading) {
            let name = profile.displayName.trimmingCharacters(in: .whitespaces)
            if name != mkValidName(name) {
                Button {
                    showInvalidChannelNameAlert()
                } label: {
                    Image(systemName: "exclamationmark.circle").foregroundColor(.red)
                }
            } else {
                Image(systemName: "pencil").foregroundColor(theme.colors.secondary)
            }
            TextField("Enter channel name…", text: $profile.displayName)
                .padding(.leading, 36)
                .focused($focusDisplayName)
                .submitLabel(.continue)
                .onSubmit {
                    if canCreateProfile() && hasRelays { createChannel() }
                }
        }
    }

    private func canCreateProfile() -> Bool {
        let name = profile.displayName.trimmingCharacters(in: .whitespaces)
        return name != "" && validDisplayName(name)
    }

    private static let channelCreationFailureMessage = NSLocalizedString(
        "Unable to create the channel right now. Please check your network connection and try again.",
        comment: "channel creation failure"
    )

    private func createChannel() {
        guard !isCreatingChannel else { return }
        guard PopopxMembershipGate.shared.allows(.createChannel) else { return }
        focusDisplayName = false
        profile.displayName = profile.displayName.trimmingCharacters(in: .whitespaces)
        profile.groupPreferences = GroupPreferences(
            history: GroupPreference(enable: .on),
            support: GroupPreference(enable: .off)
        )
        let attempt = creation.begin()
        let profile = self.profile
        Task { @MainActor in
            // The whole core chain (server read, TLS probes, group creation) is a blocking FFI,
            // so it runs in a utility task: the screen keeps drawing and Cancel stays tappable
            // even when a relay never answers.
            let outcome = await Task.detached(priority: .utility) {
                await Self.createChannelCore(profile: profile)
            }.value
            guard creation.accepts(attempt) else {
                Self.discardLateChannel(outcome)
                return
            }
            switch outcome {
            case let .created(gInfo, gLink, gRelays):
                guard creation.settle(attempt) else {
                    Self.discardLateChannel(outcome)
                    return
                }
                applyCreatedChannel(gInfo, gLink, gRelays)
            case .failed:
                // A failure that lands after the deadline or after Cancel stays silent: the
                // screen has already left the creating state and the user got its answer.
                _ = creation.fail(attempt)
            case .noRelays:
                if creation.settle(attempt) { hasRelays = false }
            }
        }
        Task { @MainActor in
            // The 15 s fallback is the cancel affordance's guarantee: a core call that never
            // converges puts the retry surface up instead of leaving "Creating channel" forever.
            try? await Task.sleep(for: PopopxAsyncActionGate.defaultTimeout)
            creation.expire(attempt)
        }
    }

    /// The heavy half, away from every actor: pure FFI and network, no view state to mutate.
    private nonisolated static func createChannelCore(profile: GroupProfile) async -> ChannelCreationOutcome {
        do {
            let relays = try await chooseRelays()
            let relayIds = relays.compactMap { $0.chatRelayId }
            guard !relayIds.isEmpty else { return .noRelays }
            // `apiNewPublicGroup` retries transient network failures silently; it shows no
            // per-relay dialog and names no server, so a slow relay cannot block the UI.
            switch try await apiNewPublicGroup(incognito: false, relayIds: relayIds, groupProfile: profile) {
            case let .created(gInfo, gLink, gRelays):
                return .created(gInfo, gLink, gRelays)
            case .creationFailed:
                return .failed
            }
        } catch {
            logger.error("createChannelCore: \(responseError(error))")
            return .failed
        }
    }

    /// A channel created by an attempt the screen has already abandoned must not linger in the
    /// chat list: the user never saw it and would otherwise have two after retrying.
    private nonisolated static func discardLateChannel(_ outcome: ChannelCreationOutcome) {
        guard case let .created(gInfo, _, _) = outcome else { return }
        Task.detached(priority: .utility) {
            do {
                try await apiDeleteChat(type: .group, id: gInfo.apiId)
                // The delete is persistent, but the chat list only drops the row when the
                // model is told: without this the abandoned channel stays visible until relaunch.
                await MainActor.run { ChatModel.shared.removeChat(gInfo.id) }
            } catch {
                logger.error("createChannel late cleanup: \(responseError(error))")
            }
        }
    }

    private func applyCreatedChannel(_ gInfo: GroupInfo, _ gLink: GroupLink, _ gRelays: [GroupRelay]) {
        m.updateGroup(gInfo)
        m.creatingChannelId = gInfo.id
        groupInfo = gInfo
        groupLink = gLink
        groupRelays = gRelays.sorted { relayDisplayName($0) < relayDisplayName($1) }
        channelRelaysModel.set(groupId: gInfo.groupId, groupRelays: gRelays)
    }

    private func cancelCreateRequest() {
        creation.cancel()
    }

    private enum ChannelCreationOutcome {
        case created(GroupInfo, GroupLink, [GroupRelay])
        case failed
        case noRelays
    }

    private nonisolated static let maxRelays = 3

    /// The candidate order inside one operator: a fresh TLS probe first, then the app's last
    /// "Test relay" verdict, then untested, then known-bad, then measured-unreachable. The
    /// caller's shuffle is kept inside every tier, so health breaks ties without turning the
    /// choice deterministic.
    private nonisolated static func chooseRelays() async throws -> [UserChatRelay] {
        let servers = try await getUserServers()
        // Operator relays are grouped per operator; custom relays (nil operator)
        // are treated independently to maximize trust distribution.
        var operatorGroups: [[UserChatRelay]] = []
        var customRelays: [UserChatRelay] = []
        for op in servers {
            guard op.operator?.enabled ?? true else { continue }
            let relays = op.chatRelays.filter { $0.enabled && !$0.deleted && $0.chatRelayId != nil }
            guard !relays.isEmpty else { continue }
            if op.operator != nil {
                operatorGroups.append(relays.shuffled())
            } else {
                customRelays = relays.shuffled()
            }
        }
        let allowed = relayProbingAllowed()
        let probedHosts = Set((operatorGroups.flatMap { $0 } + customRelays)
            .map { hostFromRelayLink($0.address) }
            .filter { !$0.isEmpty && !$0.contains("/") && !$0.contains(":") })
        let probes = await PopopxRelayLatency.shared.refresh(hosts: Array(probedHosts), probingAllowed: allowed)
        let now = PopopxRelaySelector.nowMs()
        func byHealth(_ relays: [UserChatRelay]) -> [UserChatRelay] {
            PopopxChannelRelayOrder.ordered(relays, probes: probes, nowMs: now, probingAllowed: allowed)
        }
        operatorGroups = operatorGroups.map(byHealth)
        customRelays = byHealth(customRelays)
        var selected: [UserChatRelay] = []
        // Prefer at least one custom relay when available -
        // user's own infrastructure for trust distribution.
        if let relay = customRelays.first {
            selected.append(relay)
            customRelays.removeFirst()
            if selected.count >= maxRelays { return selected }
        }
        // Round-robin across the ordered groups to distribute relays across operators.
        var groups = operatorGroups + customRelays.map { [$0] }
        groups.shuffle()
        let maxDepth = groups.map(\.count).max() ?? 0
        for depth in 0..<maxDepth {
            for group in groups {
                if depth < group.count {
                    selected.append(group[depth])
                    if selected.count >= maxRelays { return selected }
                }
            }
        }
        return selected
    }

    private func checkHasRelays() async -> Bool {
        guard let servers = try? await getUserServers() else { return false }
        return servers.contains { op in
            (op.operator?.enabled ?? true) &&
            op.chatRelays.contains { $0.enabled && !$0.deleted && $0.chatRelayId != nil }
        }
    }

    // MARK: - Step 2: Progress

    private func progressStepView(_ gInfo: GroupInfo) -> some View {
        let failedCount = groupRelays.filter { relayMemberConnFailed($0) != nil }.count
        let activeCount = groupRelays.filter { $0.relayStatus == .active && relayMemberConnFailed($0) == nil }.count
        let total = groupRelays.count
        return List {
            Group {
                ProfileImage(imageStr: gInfo.groupProfile.image, icon: Image(systemName: "antenna.radiowaves.left.and.right.circle.fill"), size: 128)
                    .frame(maxWidth: .infinity, alignment: .center)

                Text(gInfo.groupProfile.displayName)
                    .font(.headline)
                    .frame(maxWidth: .infinity, alignment: .center)
            }
            .listRowBackground(Color.clear)
            .listRowSeparator(.hidden)
            .listRowInsets(EdgeInsets(top: 8, leading: 0, bottom: 8, trailing: 0))

            Section {
                Button {
                    withAnimation { relayListExpanded.toggle() }
                } label: {
                    HStack(spacing: 8) {
                        if activeCount + failedCount < total {
                            // A continuously spinning indicator while any relay is still being waited on:
                            // the partial ring only moves when a relay reports, so between reports it
                            // reads as a frozen screen exactly when the wait is longest.
                            ProgressView()
                                .frame(width: 20, height: 20)
                        }
                        VStack(alignment: .leading, spacing: 2) {
                            if activeCount + failedCount < total {
                                Text("Connecting to relay nodes…")
                                    .font(.caption)
                                    .foregroundColor(theme.colors.secondary)
                            }
                            if failedCount > 0 {
                                Text(String.localizedStringWithFormat(NSLocalizedString("%d/%d relays active, %d failed", comment: "channel creation progress with errors"), activeCount, total, failedCount))
                            } else {
                                Text(String.localizedStringWithFormat(NSLocalizedString("%d/%d relays active", comment: "channel creation progress"), activeCount, total))
                            }
                        }
                        Spacer()
                        Image(systemName: relayListExpanded ? "chevron.up" : "chevron.down")
                            .foregroundColor(theme.colors.secondary)
                    }
                }
                .foregroundColor(theme.colors.onBackground)

                if relayListExpanded {
                    ForEach(groupRelays) { relay in
                        let failed = relayMemberConnFailed(relay)
                        if let err = failed {
                            Button {
                                showAlert(
                                    NSLocalizedString("Relay connection failed", comment: "alert title"),
                                    message: err
                                )
                            } label: {
                                relayRow(relay, connFailed: true)
                            }
                            .buttonStyle(.plain)
                        } else {
                            relayRow(relay, connFailed: false)
                        }
                    }
                }
            }
            .compactSectionSpacing()

            if relaysStalled {
                Section {
                    Text("Relays are taking longer than usual to connect. You can wait, retry, or cancel.")
                        .foregroundColor(theme.colors.secondary)
                    Button {
                        retryRelayProgress(gInfo)
                    } label: {
                        Label("Retry", systemImage: "arrow.clockwise")
                    }
                    .disabled(relayRetryInFlight)
                }
            }

            Section {
                Button("Cancel and delete channel", role: .destructive) {
                    showCancelChannelAlert(gInfo)
                }
                Button("Continue") {
                    if activeCount >= total {
                        showLinkStep = true
                    } else if activeCount > 0 {
                        let actions: [UIAlertAction] = if activeCount + failedCount < total {
                            [
                                UIAlertAction(title: NSLocalizedString("Continue", comment: "alert action"), style: .default) { _ in showLinkStep = true },
                                UIAlertAction(title: NSLocalizedString("Wait", comment: "alert action"), style: .cancel) { _ in }
                            ]
                        } else {
                            [
                                UIAlertAction(title: NSLocalizedString("Continue", comment: "alert action"), style: .default) { _ in showLinkStep = true },
                                cancelAlertAction
                            ]
                        }
                        showAlert(
                            NSLocalizedString("Not all relays connected", comment: "alert title"),
                            message: String.localizedStringWithFormat(NSLocalizedString("Channel will start working with %d of %d relays. Continue?", comment: "alert message"), activeCount, total),
                            actions: { actions }
                        )
                    }
                }
                .disabled(activeCount == 0)
            }
        }
        .navigationTitle("Creating channel")
        .navigationBarBackButtonHidden(true)
        .toolbar {
            // The navigation bar keeps a Cancel for the whole step, so leaving never depends on
            // scrolling to the destructive row at the bottom of the list.
            ToolbarItem(placement: .cancellationAction) {
                Button("Cancel", role: .cancel) { showCancelChannelAlert(gInfo) }
            }
        }
        .task(id: relayProgressEpoch) {
            // The progress page must not become a dead end when no relay ever reports in: after
            // 15 s with nothing connected it names the state and offers Retry beside Cancel.
            maybeEnterChat(gInfo)
            relaysStalled = false
            try? await Task.sleep(for: PopopxAsyncActionGate.defaultTimeout)
            guard !Task.isCancelled else { return }
            let connected = groupRelays.contains { $0.relayStatus == .active && relayMemberConnFailed($0) == nil }
            if !connected { relaysStalled = true }
        }
        .onChange(of: groupRelays) { _, _ in
            relayProgressEpoch &+= 1
            maybeEnterChat(gInfo)
        }
        .onDisappear {
            graceEntryTask?.cancel()
            graceEntryTask = nil
            if !showLinkStep && m.creatingChannelId == gInfo.id {
                showCancelChannelAlert(gInfo)
            }
        }
        .onChange(of: channelRelaysModel.groupRelays) { _, relays in
            guard channelRelaysModel.groupId == gInfo.groupId else { return }
            groupRelays = relays.sorted { relayDisplayName($0) < relayDisplayName($1) }
        }
    }

    private func relayMemberConnFailed(_ relay: GroupRelay) -> String? {
        m.groupMembers.first(where: { $0.wrapped.groupMemberId == relay.groupMemberId })?
            .wrapped.activeConn?.connFailedErr
    }

    // MARK: - Automatic entry

    /// Enters the new channel's chat without a manual Continue: a majority of relays is enough for the
    /// channel to work, and waiting for the last one leaves the page stuck on exactly the network that
    /// is slow. Releasing `creatingChannelId` first is also what keeps `onDisappear` from treating this
    /// as the user walking out of a half-created channel, and it makes the entry idempotent.
    private func maybeEnterChat(_ gInfo: GroupInfo) {
        guard !showLinkStep, m.creatingChannelId == gInfo.id else { return }
        let total = groupRelays.count
        guard total > 0 else { return }
        let active = groupRelays.filter { $0.relayStatus == .active && relayMemberConnFailed($0) == nil }.count
        if active >= min(2, total) {
            enterChannelChat(gInfo)
        } else if active >= 1 {
            scheduleGraceEntry(gInfo)
        }
    }

    /// One usable relay is enough for the channel to start, but not at once: the short grace lets the
    /// remaining relays report first, so the common case still lands on the majority path above.
    private func scheduleGraceEntry(_ gInfo: GroupInfo) {
        guard graceEntryTask == nil else { return }
        graceEntryTask = Task { @MainActor in
            try? await Task.sleep(for: .seconds(4))
            graceEntryTask = nil
            guard !Task.isCancelled, !showLinkStep, m.creatingChannelId == gInfo.id else { return }
            let active = groupRelays.filter { $0.relayStatus == .active && relayMemberConnFailed($0) == nil }.count
            if active >= 1 { enterChannelChat(gInfo) }
        }
    }

    private func enterChannelChat(_ gInfo: GroupInfo) {
        m.creatingChannelId = nil
        channelRelaysModel.reset()
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
            dismissAllSheets(animated: true) {
                ItemsModel.shared.loadOpenChat(gInfo.id)
            }
        }
    }

    private func retryRelayProgress(_ gInfo: GroupInfo) {
        guard !relayRetryInFlight else { return }
        relayRetryInFlight = true
        relaysStalled = false
        Task { @MainActor in
            // The relay read is a blocking FFI; it runs off the main actor like every other
            // core call this screen makes.
            let relays = await Self.fetchGroupRelays(gInfo.groupId)
            relayRetryInFlight = false
            if !relays.isEmpty {
                groupRelays = relays.sorted { relayDisplayName($0) < relayDisplayName($1) }
            }
            relayProgressEpoch &+= 1
        }
    }

    private nonisolated static func fetchGroupRelays(_ groupId: Int64) async -> [GroupRelay] {
        await apiGetGroupRelays(groupId)
    }

    private func relayRow(_ relay: GroupRelay, connFailed: Bool) -> some View {
        HStack {
            Text(relayDisplayName(relay))
            Spacer()
            relayStatusIndicator(relay.relayStatus, connFailed: connFailed)
        }
    }

    // MARK: - Step 3: Link

    private func linkStepView(_ gInfo: GroupInfo) -> some View {
        GroupLinkView(
            groupId: gInfo.groupId,
            groupLink: $groupLink,
            groupLinkMemberRole: Binding.constant(.observer), // TODO [relays] starting role should be communicated in protocol from owner to relays
            showTitle: false,
            creatingGroup: true,
            isChannel: true,
            groupInfo: gInfo
        ) {
            m.creatingChannelId = nil
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
                dismissAllSheets(animated: true) {
                    ItemsModel.shared.loadOpenChat(gInfo.id)
                }
            }
        }
        .navigationBarTitle("Channel link")
    }

    private func cancelChannelCreation(_ gInfo: GroupInfo) {
        m.creatingChannelId = nil
        channelRelaysModel.reset()
        dismissAllSheets(animated: true)
        // This screen is pushed with `navigationDestination`, which `dismissAllSheets` does not
        // pop: without the reset + dismiss the cancelled channel leaves the user on a ghost page.
        groupInfo = nil
        groupLink = nil
        groupRelays = []
        showLinkStep = false
        dismiss()
        Task {
            do {
                try await apiDeleteChat(type: .group, id: gInfo.apiId)
                await MainActor.run { m.removeChat(gInfo.id) }
            } catch {
                logger.error("cancelChannelCreation error: \(responseError(error))")
            }
        }
    }

    private func showCancelChannelAlert(_ gInfo: GroupInfo) {
        let activeCount = groupRelays.filter { $0.relayStatus == .active && relayMemberConnFailed($0) == nil }.count
        let total = groupRelays.count
        showAlert(
            NSLocalizedString("Cancel creating channel?", comment: "alert title"),
            message: String.localizedStringWithFormat(
                NSLocalizedString("Your new channel %@ is connected to %d of %d relays.\nIf you cancel, the channel will be deleted - you can create it again.", comment: "alert message"),
                gInfo.groupProfile.displayName, activeCount, total
            ),
            actions: {[
                UIAlertAction(title: NSLocalizedString("Wait", comment: "alert action"), style: .cancel) { _ in },
                UIAlertAction(title: NSLocalizedString("Cancel", comment: "alert action"), style: .destructive) { _ in
                    cancelChannelCreation(gInfo)
                }
            ]}
        )
    }

    // MARK: - Helpers

    private func showInvalidChannelNameAlert() {
        let validName = mkValidName(profile.displayName)
        if validName == "" {
            showAlert(NSLocalizedString("Invalid name!", comment: "alert title"))
        } else {
            showAlert(
                NSLocalizedString("Invalid name!", comment: "alert title"),
                message: String.localizedStringWithFormat(NSLocalizedString("Correct name to %@?", comment: "alert message"), validName),
                actions: {[
                    UIAlertAction(title: NSLocalizedString("Ok", comment: "alert action"), style: .default) { _ in
                        profile.displayName = validName
                    },
                    cancelAlertAction
                ]}
            )
        }
    }

}

/// The create-channel screen's state machine, kept apart from the view so the 15 s deadline,
/// the cancel path and late answers are provable without a UI.
///
/// Every attempt gets a generation. `expire` only ends the attempt that is still current, and
/// `settle`/`fail` only accept an answer for that same attempt — so a core call that finishes
/// after the deadline (or after Cancel) can neither resurrect the spinner nor navigate a page
/// the user has already left.
struct PopopxChannelCreationState: Equatable {
    enum Status: Equatable {
        case idle
        case creating
        case failed
    }

    private(set) var status: Status = .idle
    private(set) var generation: UInt = 0

    mutating func begin() -> UInt {
        generation &+= 1
        status = .creating
        return generation
    }

    /// The 15 s fallback: the loading state ends even when the core never answers.
    mutating func expire(_ attempt: UInt) {
        guard attempt == generation, status == .creating else { return }
        status = .failed
    }

    /// Cancel or leaving the screen: every in-flight attempt becomes stale.
    mutating func cancel() {
        generation &+= 1
        status = .idle
    }

    /// An answer is actionable only while its attempt is current and still loading. A late
    /// success after the deadline is rejected here, so the screen the user already saw fail
    /// stays exactly as it is.
    func accepts(_ attempt: UInt) -> Bool { attempt == generation && status == .creating }

    /// An answer that arrived while the attempt was still the current one.
    mutating func settle(_ attempt: UInt) -> Bool {
        guard attempt == generation, status == .creating else { return false }
        status = .idle
        return true
    }

    /// A failure that finished before the deadline keeps the failure surface up.
    mutating func fail(_ attempt: UInt) -> Bool {
        guard attempt == generation, status == .creating else { return false }
        status = .failed
        return true
    }
}

/// Orders one operator's relays by measured health, preserving the caller's shuffle inside a
/// tier. The probe is the same zero-metadata TLS handshake the settings badge uses; the
/// `tested` flag is the app's last "Test relay" verdict, used when no fresh probe exists.
enum PopopxChannelRelayOrder {
    static func ordered(
        _ relays: [UserChatRelay],
        probes: [String: PopopxRelayProbe],
        nowMs: Int64,
        probingAllowed: Bool
    ) -> [UserChatRelay] {
        let fresh = probingAllowed ? PopopxRelaySelector.fresh(probes, nowMs: nowMs) : [:]
        func probe(_ relay: UserChatRelay) -> PopopxRelayProbe? {
            fresh[hostFromRelayLink(relay.address)]
        }
        func latency(_ relay: UserChatRelay) -> Int? { probe(relay)?.latencyMs }
        func tier(_ relay: UserChatRelay) -> Int {
            if latency(relay) != nil { return 0 }
            if relay.tested == true { return 1 }
            if relay.tested == nil { return 2 }
            if relay.tested == false { return 3 }
            return 3
        }
        // A fresh probe that came back empty-handed is direct evidence, so it sinks last even
        // when the stale `tested` flag still says true.
        func knownUnreachable(_ relay: UserChatRelay) -> Bool {
            guard let probe = probe(relay) else { return false }
            return probe.latencyMs == nil
        }
        return relays.enumerated().sorted { a, b in
            let unreachableA = knownUnreachable(a.element)
            let unreachableB = knownUnreachable(b.element)
            if unreachableA != unreachableB { return unreachableB }
            let ta = tier(a.element)
            let tb = tier(b.element)
            if ta != tb { return ta < tb }
            if ta == 0 {
                let la = latency(a.element) ?? Int.max
                let lb = latency(b.element) ?? Int.max
                if la != lb { return la < lb }
            }
            return a.offset < b.offset
        }.map(\.element)
    }
}

func relayDisplayName(_ relay: GroupRelay) -> String {
    if !relay.userChatRelay.displayName.isEmpty { return relay.userChatRelay.displayName }
    // Domains, relay links and raw addresses name their server hosts, so the fallback is a
    // node number instead of infrastructure detail.
    return String.localizedStringWithFormat(NSLocalizedString("Relay %lld", comment: "relay node number"), relay.groupRelayId)
}

func chatRelayDisplayName(_ relay: UserChatRelay) -> String {
    if !relay.displayName.isEmpty { return relay.displayName }
    if let id = relay.chatRelayId {
        return String.localizedStringWithFormat(NSLocalizedString("Relay %lld", comment: "relay node number"), id)
    }
    return NSLocalizedString("Relay", comment: "relay display name fallback")
}

func relayStatusIndicator(_ status: RelayStatus, connFailed: Bool = false, memberStatus: GroupMemberStatus? = nil) -> some View {
    let removed = memberStatus.map { [.memLeft, .memRemoved, .memGroupDeleted].contains($0) } ?? false
    let isRejected = status == .rejected
    let color: Color = connFailed || removed || isRejected ? .red : (status == .active ? .green : .yellow)
    let text: LocalizedStringKey =
        connFailed ? "failed"
        : isRejected ? "rejected"
        : memberStatus == .memLeft ? "removed by operator"
        : removed ? "removed"
        : status.text
    return HStack(spacing: 4) {
        Circle()
            .fill(color)
            .frame(width: 8, height: 8)
        Text(text)
            .font(.caption)
            .foregroundStyle(.secondary)
        if connFailed {
            Image(systemName: "exclamationmark.circle")
                .foregroundColor(.accentColor)
                .font(.caption)
        }
    }
}

struct RelayProgressIndicator: View {
    var active: Int
    var total: Int

    var body: some View {
        if active == 0 {
            ProgressView()
                .frame(width: 20, height: 20)
        } else {
            ZStack {
                Circle()
                    .stroke(Color(uiColor: .tertiaryLabel), style: StrokeStyle(lineWidth: 2.5))
                Circle()
                    .trim(from: 0, to: Double(active) / Double(max(total, 1)))
                    .stroke(Color.accentColor, style: StrokeStyle(lineWidth: 2.5, lineCap: .round))
                    .rotationEffect(.degrees(-90))
            }
            .frame(width: 20, height: 20)
        }
    }
}

struct AddChannelView_Previews: PreviewProvider {
    static var previews: some View {
        AddChannelView()
    }
}
