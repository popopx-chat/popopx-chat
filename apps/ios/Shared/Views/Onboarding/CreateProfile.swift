//
//  CreateProfile.swift
//  POPOPX (iOS)
//
//  Created by Evgeny on 07/05/2022.
//  Copyright © 2022 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//
// Spec: spec/client/navigation.md

import SwiftUI
import POPOPXChat

enum UserProfileAlert: Identifiable {
    case duplicateUserError
    case invalidDisplayNameError
    case createUserError(error: LocalizedStringKey)
    case invalidNameError(validName: String)

    var id: String {
        switch self {
        case .duplicateUserError: return "duplicateUserError"
        case .invalidDisplayNameError: return "invalidDisplayNameError"
        case .createUserError: return "createUserError"
        case let .invalidNameError(validName): return "invalidNameError \(validName)"
        }
    }
}

let MAX_BIO_LENGTH_BYTES = 160

enum PopopxExistingProfileAdvance: Equatable {
    case unchanged
    case update

    nonisolated static func plan(current: User, requested: Profile, incognitoChanged: Bool) -> PopopxExistingProfileAdvance {
        if incognitoChanged || !PopopxOnboardingProfileCreation.profileMatches(current, requested) {
            return .update
        }
        return .unchanged
    }
}

enum PopopxOnboardingNextButton {
    nonisolated static func isEnabled(
        nameIsUsable: Bool,
        noteFitsLimit: Bool,
        isLoading: Bool,
        avatarProcessing: Bool,
        didComplete: Bool
    ) -> Bool {
        nameIsUsable && noteFitsLimit && !isLoading && !avatarProcessing && !didComplete
    }
}

struct CreateProfile: View {
    @Environment(\.colorScheme) var colorScheme
    @Environment(\.dismiss) var dismiss
    @EnvironmentObject var theme: AppTheme
    @State private var displayName: String = ""
    @State private var profileBio: String = ""
    @FocusState private var focusDisplayName
    @State private var alert: UserProfileAlert?
    @State private var isCreatingProfile = false
    @State private var showChooseSource = false
    @State private var showImagePicker = false
    @State private var showTakePhoto = false
    @State private var chosenImage: UIImage? = nil
    @State private var profileImage: String? = nil
    @State private var preparedAvatar: PopopxPreparedAvatar? = nil
    @State private var avatarProcessing = false
    @State private var avatarGeneration = 0

    var body: some View {
        List {
            Group {
                HStack(spacing: 0) {
                    Spacer(minLength: 0)
                    ZStack(alignment: .center) {
                        ZStack(alignment: .topTrailing) {
                            ProfileImage(imageStr: profileImage, size: 128)
                            if profileImage != nil {
                                Button {
                                    avatarGeneration &+= 1
                                    preparedAvatar = nil
                                    profileImage = nil
                                    chosenImage = nil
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
                    Spacer(minLength: 0)
                    #if POPOPX_ASSETS || SIMPLEX_ASSETS
                    Image(colorScheme == .light ? "create-profile" : "create-profile-light")
                        .resizable()
                        .scaledToFit()
                        .frame(height: 140)
                    // No trailing spacer — asset image has empty space on the right
                    #endif
                }
            }
            .listRowBackground(Color.clear)
            .listRowSeparator(.hidden)
            .listRowInsets(EdgeInsets(top: 8, leading: 0, bottom: 0, trailing: 0))

            Section {
                ZStack(alignment: .leading) {
                    let name = displayName.trimmingCharacters(in: .whitespaces)
                    if name != mkValidName(name) {
                        Button {
                            alert = .invalidNameError(validName: mkValidName(name))
                        } label: {
                            Image(systemName: "exclamationmark.circle").foregroundColor(.red)
                        }
                    } else {
                        Image(systemName: "pencil").foregroundColor(theme.colors.secondary)
                    }
                    TextField("Enter your name…", text: $displayName)
                        .padding(.leading, 36)
                        .focused($focusDisplayName)
                }
                ZStack(alignment: .leading) {
                    Image(systemName: "pencil").foregroundColor(theme.colors.secondary)
                    TextField("Bio", text: $profileBio)
                        .padding(.leading, 36)
                }
                Button {
                    Task { await createProfile() }
                } label: {
                    settingsRow("checkmark", color: theme.colors.primary) { Text("Create profile") }
                }
                .disabled(!canCreateProfile(displayName) || !bioFitsLimit() || isCreatingProfile || avatarProcessing)
            } footer: {
                VStack(alignment: .leading, spacing: 8) {
                    Text("Your profile is stored on your device and only shared with your contacts.")
                }
                .foregroundColor(theme.colors.secondary)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .compactSectionSpacing()
        }
        .navigationTitle("Create your profile")
        .modifier(ThemedBackground(grouped: true))
        .alert(item: $alert) { a in userProfileAlert(a, $displayName) }
        .confirmationDialog("Profile image", isPresented: $showChooseSource, titleVisibility: .visible) {
            Button("Take picture") {
                showTakePhoto = true
            }
            Button("Choose from library") {
                showImagePicker = true
            }
        }
        .fullScreenCover(isPresented: $showTakePhoto) {
            ZStack {
                Color.black.edgesIgnoringSafeArea(.all)
                CameraImagePicker(image: $chosenImage)
            }
        }
        .sheet(isPresented: $showImagePicker) {
            LibraryImagePicker(image: $chosenImage) { _ in
                await MainActor.run {
                    showImagePicker = false
                }
            }
        }
        .onChange(of: chosenImage) { _, image in
            avatarGeneration &+= 1
            let generation = avatarGeneration
            preparedAvatar = nil
            guard let image else {
                avatarProcessing = false
                profileImage = nil
                return
            }
            profileImage = nil
            avatarProcessing = true
            Task {
                let prepared = await prepareAvatarImage(image)
                await MainActor.run {
                    guard generation == avatarGeneration else { return }
                    preparedAvatar = prepared
                    profileImage = prepared?.imageURI
                    avatarProcessing = false
                    if prepared == nil {
                        logger.error("createProfile: avatar preparation failed; continuing without image")
                    }
                }
            }
        }
        .onAppear() {
            DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
                focusDisplayName = true
            }
        }
    }

    private func bioFitsLimit() -> Bool {
        chatJsonLength(profileBio) <= MAX_BIO_LENGTH_BYTES
    }

    // A-1 (device 0x8BADF00D watchdog): `chatSendCmdSync` is a synchronous FFI, and when the server does not answer the main thread hangs the whole time,
    // until the system declares the process unresponsive and kills it. Here only the two calls that "take the return value" are moved to the background,
    // while `startChat` / `getUserChatData` publish ChatModel, ChatTagsModel and NtfManager state and must stay on the main thread,
    // so the whole function is marked `@MainActor`: the resumed continuation always returns to the main thread, so no model is ever mutated in the background.
    @MainActor
    private func createProfile() async {
        guard !isCreatingProfile else { return }
        isCreatingProfile = true
        defer { isCreatingProfile = false }
        hideKeyboard()
        let shortDescr: String? = if profileBio.isEmpty { nil } else { profileBio }
        let profile = Profile(
            displayName: displayName.trimmingCharacters(in: .whitespaces),
            fullName: "",
            shortDescr: shortDescr,
            image: preparedAvatar?.imageURI
        )
        let m = ChatModel.shared
        do {
            popopxRestoreChatBeforeProfileCreation()
            let created = await Task.detached(priority: .userInitiated) { () -> Result<User, Error> in
                Result { try apiCreateActiveUser(profile) }
            }.value
            m.currentUser = try created.get()
            PopopxOnboardingLocalCreationGate.shared.release()
            // .isEmpty check is redundant here, but it makes it clearer what is going on
            if m.users.isEmpty || m.users.allSatisfy({ $0.user.hidden }) {
                try startChat()
                withAnimation {
                    onboardingStageDefault.set(.step3_ChooseServerOperators)
                    m.onboardingStage = .step3_ChooseServerOperators
                }
            } else {
                onboardingStageDefault.set(.onboardingComplete)
                m.onboardingStage = .onboardingComplete
                dismiss()
                let users = await Task.detached(priority: .userInitiated) { () -> Result<[UserInfo], Error> in
                    Result { try listUsers() }
                }.value
                m.users = try users.get()
                try getUserChatData()
            }
        } catch let error {
            showCreateProfileAlert(showAlert: { alert = $0 }, error)
        }
    }
}

struct CreateFirstProfile: View {
    @EnvironmentObject var m: ChatModel
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    @AppStorage(GROUP_DEFAULT_INCOGNITO, store: groupDefaults) private var incognitoDefault = false

    @State private var displayName: String = ""
    @State private var note: String = ""
    @State private var profileImage: String? = nil
    @State private var chosenImage: UIImage? = nil
    @State private var avatarProcessing = false
    @State private var avatarGeneration = 0
    @State private var avatarTintIndex = 0
    @State private var showChooseSource = false
    @State private var showImagePicker = false
    @State private var showTakePhoto = false
    @State private var nextStepNavLinkActive = false
    @State private var showMigrateSheet = false
    @State private var preparedAvatar: PopopxPreparedAvatar? = nil
    @State private var didCompleteProfileCreation = false
    @State private var isAdvancingExistingProfile = false
    @State private var savedIncognitoDefault = false
    @State private var scrollResetToken = 0
    @StateObject private var creation: PopopxOnboardingProfileCreation

    @MainActor
    init() {
        _creation = StateObject(wrappedValue: PopopxOnboardingProfileCreation())
        _savedIncognitoDefault = State(initialValue: incognitoGroupDefault.get())
    }

    // Onboarding screen 2: create the first anonymous identity.
    private static let avatarSize: CGFloat = 112
    private static let topAnchorId = "onboarding-identity-top"
    private static let nextButtonId = "onboarding-identity-next"
    private static let avatarTints: [Color] = [
        PopopxPalette.brand,
        PopopxPalette.mesh,
        PopopxPalette.success,
        PopopxPalette.danger,
        PopopxPalette.labelSecondary
    ]

    var body: some View {
        GeometryReader { g in
            let compact = g.size.height < 800
            ScrollViewReader { proxy in
                ScrollView {
                    VStack(alignment: .leading, spacing: compact ? PopopxMetrics.spaceM : PopopxMetrics.spaceL) {
                        PopopxOnboardingHeader(
                            step: 1,
                            steps: 3,
                            stage: PopopxOnboardingCopy.stageIdentity,
                            title: PopopxOnboardingCopy.identityTitle,
                            note: PopopxOnboardingCopy.identityNote
                        )
                        .padding(.horizontal, PopopxMetrics.gutter)

                        avatarRow
                            .padding(.horizontal, PopopxMetrics.gutter)

                        fieldsCard

                        privacyCard

                        // The button and its guide share one scroll target so that, with the keyboard
                        // up, the scroll-to-bottom keeps the pointer visible above the keyboard too.
                        VStack(spacing: PopopxMetrics.spaceXS) {
                            nextButton
                                .padding(.horizontal, PopopxMetrics.gutter)
                                .padding(.top, PopopxMetrics.space2XS)

                            if nameIsUsable && noteFitsLimit {
                                OnboardingPointerGuide(
                                    motion: .tap,
                                    hint: PopopxOnboardingCopy.tapToContinue,
                                    compact: compact
                                )
                                .frame(maxWidth: .infinity)
                                .transition(.opacity)
                            }
                        }
                        .id(Self.nextButtonId)
                    }
                    .padding(.top, compact ? PopopxMetrics.spaceS : PopopxMetrics.spaceM)
                    .padding(.bottom, PopopxMetrics.space2XL)
                    .frame(maxWidth: .infinity, minHeight: g.size.height)
                    .background(alignment: .top) {
                        Color.clear
                            .frame(height: 1)
                            .id(Self.topAnchorId)
                    }
                    .popopxAnimation(PopopxSpring.snappy, value: nameIsUsable, reduceMotion: reduceMotion)
                }
                .scrollBounceBehavior(.basedOnSize)
                .onTapGesture { hideKeyboard() }
                .onChange(of: scrollResetToken) { _, _ in
                    hideKeyboard()
                    proxy.scrollTo(Self.topAnchorId, anchor: .top)
                }
                .toolbar {
                    ToolbarItem(placement: .navigationBarTrailing) {
                        Button {
                            if m.migrationState == nil {
                                m.migrationState = .pasteOrScanLink
                            }
                            showMigrateSheet = true
                        } label: {
                            Image(systemName: "tray.and.arrow.down.fill")
                        }
                        .accessibilityLabel(Text(PopopxOnboardingCopy.restoreBackup))
                    }
                }
                .sheet(isPresented: $showMigrateSheet, onDismiss: { m.migrationState = nil }) {
                    NavigationStack {
                        MigrateToDevice(migrationState: $m.migrationState)
                            .navigationTitle("Migrate here")
                            .modifier(ThemedBackground(grouped: true))
                    }
                }
                .onChange(of: nameIsUsable) { _, usable in
                    guard usable else { return }
                    withAnimation(PopopxMotion.animation(PopopxSpring.fluid, reduceMotion: reduceMotion)) {
                        proxy.scrollTo(Self.nextButtonId, anchor: .bottom)
                    }
                }
            }
        }
        .background(PopopxPalette.base, ignoresSafeAreaEdges: .all)
        .navigationBarBackButtonHidden(true)
        .onChange(of: nextStepNavLinkActive) { _, active in
            if !active {
                resetAfterReturnFromNetworkStep()
            }
        }
        .confirmationDialog(PopopxOnboardingCopy.profilePhoto, isPresented: $showChooseSource, titleVisibility: .visible) {
            Button("Take picture") {
                showTakePhoto = true
            }
            Button("Choose from library") {
                showImagePicker = true
            }
        }
        .fullScreenCover(isPresented: $showTakePhoto) {
            ZStack {
                Color.black.edgesIgnoringSafeArea(.all)
                CameraImagePicker(image: $chosenImage)
            }
        }
        .sheet(isPresented: $showImagePicker) {
            LibraryImagePicker(image: $chosenImage) { _ in
                await MainActor.run {
                    showImagePicker = false
                }
            }
        }
        .onChange(of: chosenImage) { _, image in
            avatarGeneration &+= 1
            let generation = avatarGeneration
            preparedAvatar = nil
            guard let image else {
                avatarProcessing = false
                profileImage = nil
                return
            }
            profileImage = nil
            avatarProcessing = true
            Task {
                let prepared = await prepareAvatarImage(image)
                await MainActor.run {
                    guard generation == avatarGeneration else { return }
                    preparedAvatar = prepared
                    profileImage = prepared?.imageURI
                    avatarProcessing = false
                    if prepared == nil {
                        logger.error("createProfile: avatar preparation failed; continuing without image")
                    }
                }
            }
        }
        .frame(maxHeight: .infinity)
    }

    // MARK: - Avatar

    private var avatarTint: Color { Self.avatarTints[avatarTintIndex % Self.avatarTints.count] }

    private var avatarRow: some View {
        HStack(alignment: .center, spacing: PopopxMetrics.spaceM) {
            Button {
                PopopxHaptics.impact(.light)
                showChooseSource = true
            } label: {
                ZStack(alignment: .bottomTrailing) {
                    ProfileImage(
                        imageStr: profileImage,
                        size: Self.avatarSize,
                        color: avatarTint,
                        backgroundColor: avatarTint.opacity(0.16)
                    )
                    .frame(width: Self.avatarSize, height: Self.avatarSize)
                    .clipShape(Circle())

                    Image(systemName: "camera.fill")
                        .font(PopopxType.microTag)
                        .foregroundStyle(PopopxPalette.onBrand)
                        .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
                        .background(PopopxPalette.brand, in: Circle())
                        .overlay(Circle().strokeBorder(PopopxPalette.base, lineWidth: PopopxMetrics.divider))
                }
            }
            .buttonStyle(.plain)
            .accessibilityLabel(Text(PopopxOnboardingCopy.profilePhoto))
            .accessibilityHint(Text(PopopxOnboardingCopy.tapToChoosePhoto))

            VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                Text(PopopxOnboardingCopy.profilePhoto)
                    .font(PopopxType.emphasis)
                    .foregroundStyle(PopopxPalette.label)
                HStack(spacing: PopopxMetrics.spaceXS) {
                    if avatarProcessing {
                        ProgressView()
                            .controlSize(.small)
                            .tint(PopopxPalette.labelSecondary)
                    }
                    Text(avatarProcessing ? PopopxOnboardingCopy.preparingPhoto : PopopxOnboardingCopy.tapToChoosePhoto)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                PopopxButton(
                    PopopxOnboardingCopy.newAvatar,
                    systemImage: "paintpalette.fill",
                    role: .secondary,
                    fullWidth: false
                ) {
                    withAnimation(PopopxSpring.snappy) {
                        avatarTintIndex += 1
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .accessibilityElement(children: .contain)
    }

    // MARK: - Fields

    private var trimmedName: String { displayName.trimmingCharacters(in: .whitespaces) }

    private var suggestedName: String { mkValidName(trimmedName) }

    private var nameIsUsable: Bool { canCreateProfile(displayName) }

    private var noteFitsLimit: Bool { chatJsonLength(note) <= MAX_BIO_LENGTH_BYTES }

    private var fieldsCard: some View {
        PopopxSectionCard {
            PopopxTextField(
                PopopxOnboardingCopy.anonymousName,
                prompt: PopopxOnboardingCopy.anonymousNamePrompt,
                text: $displayName,
                systemImage: "person.crop.circle.badge.plus",
                onSubmit: { _ in hideKeyboard() }
            )
            .overlay(alignment: .trailing) {
                if trimmedName.isEmpty {
                    OnboardingPointerGuide(motion: .tap, compact: true)
                        .padding(.trailing, PopopxMetrics.spaceXS)
                        .transition(.opacity)
                }
            }

            if !trimmedName.isEmpty && trimmedName != suggestedName {
                HStack(alignment: .center, spacing: PopopxMetrics.spaceS) {
                    PopopxOnboardingIconBadge(systemName: "exclamationmark.circle.fill", tint: .danger)
                    Text(PopopxOnboardingCopy.nameInvalidHint)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.dangerInk)
                        .fixedSize(horizontal: false, vertical: true)
                    Spacer(minLength: 0)
                }
                .transition(.opacity)
            } else if trimmedName.isEmpty {
                HStack(alignment: .center, spacing: PopopxMetrics.spaceS) {
                    Text(PopopxOnboardingCopy.nameRequired)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                    Spacer(minLength: 0)
                    Text(PopopxOnboardingCopy.tapToEnterName)
                        .font(PopopxType.caption.weight(.semibold))
                        .foregroundStyle(PopopxPalette.brand)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }

            PopopxOnboardingHairline()

            PopopxTextField(
                PopopxOnboardingCopy.noteForFriends,
                prompt: PopopxOnboardingCopy.noteForFriendsPrompt,
                text: $note,
                systemImage: "text.alignleft",
                onSubmit: { _ in hideKeyboard() }
            )

            if !note.isEmpty {
                HStack(alignment: .center, spacing: PopopxMetrics.spaceXS) {
                    Spacer(minLength: 0)
                    Text(verbatim: "\(chatJsonLength(note)) / \(MAX_BIO_LENGTH_BYTES)")
                        .font(PopopxType.metricSmall)
                        .foregroundStyle(noteFitsLimit ? PopopxPalette.labelHint : PopopxPalette.dangerInk)
                }
            }
        }
        .popopxAnimation(PopopxSpring.snappy, value: trimmedName, reduceMotion: reduceMotion)
    }

    private var privacyCard: some View {
        PopopxSectionCard(PopopxOnboardingCopy.privacyBoost) {
            PopopxToggleRow(
                PopopxOnboardingCopy.incognitoRow,
                note: PopopxOnboardingCopy.incognitoNote,
                systemImage: "person.crop.circle.badge.questionmark",
                tint: .brand,
                isOn: $incognitoDefault
            )
        }
    }

    // MARK: - Next step

    private var nextButton: some View {
        let loading = creation.isLoading || isAdvancingExistingProfile
        return PopopxButton(PopopxOnboardingCopy.next, systemImage: "arrow.right",
                     isLoading: loading,
                     loadingTitle: PopopxOnboardingCopy.creatingProfile) {
            await createProfile()
        }
        .disabled(!PopopxOnboardingNextButton.isEnabled(
            nameIsUsable: nameIsUsable,
            noteFitsLimit: noteFitsLimit,
            isLoading: loading,
            avatarProcessing: avatarProcessing,
            didComplete: didCompleteProfileCreation
        ))
        .navigationDestination(isPresented: $nextStepNavLinkActive) {
            nextStepDestinationView()
        }
    }

    private func showAlert(_ alert: UserProfileAlert) {
        AlertManager.shared.showAlert(userProfileAlert(alert, $displayName))
    }

    private func nextStepDestinationView() -> some View {
        YourNetworkView()
            .navigationBarBackButtonHidden(true)
            .modifier(ThemedBackground())
    }

    // Identity creation is local: the user row is written to the local database and the screen
    // advances immediately. Chat start (network config, server connections, notification token)
    // runs afterwards off the navigation path via PopopxOnboardingRuntime. The state machine
    // (`PopopxOnboardingProfileCreation`) bounds the wait with the 30 s watchdog, silently polls
    // the persisted active user every 0.5 s, leaves the create task alive on timeout and calls
    // `onLateSuccess` when it lands later, and degrades a retried avatar profile to a fast local
    // identity whose avatar is backfilled asynchronously.
    @MainActor
    private func resetAfterReturnFromNetworkStep() {
        guard !nextStepNavLinkActive else { return }
        didCompleteProfileCreation = false
        isAdvancingExistingProfile = false
        savedIncognitoDefault = incognitoDefault
        hideKeyboard()
        scrollResetToken &+= 1
    }

    @MainActor
    private func saveIncognitoDefault() {
        groupDefaults.set(incognitoDefault, forKey: GROUP_DEFAULT_INCOGNITO)
        savedIncognitoDefault = incognitoDefault
    }

    @MainActor
    private func advanceToNetworkStep() {
        guard !didCompleteProfileCreation else { return }
        didCompleteProfileCreation = true
        AlertManager.shared.dismissAlert()
        onboardingStageDefault.set(.step3_ChooseServerOperators)
        nextStepNavLinkActive = true
        PopopxOnboardingLocalCreationGate.shared.release()
        PopopxOnboardingRuntime.shared.startIfNeeded()
    }

    @MainActor
    private func advanceExistingProfile(existing: User, profile: Profile) async {
        isAdvancingExistingProfile = true
        defer { isAdvancingExistingProfile = false }
        let incognitoChanged = incognitoDefault != savedIncognitoDefault
        switch PopopxExistingProfileAdvance.plan(current: existing, requested: profile, incognitoChanged: incognitoChanged) {
        case .unchanged:
            saveIncognitoDefault()
            logger.debug("createProfile: existing profile unchanged; advancing")
            advanceToNetworkStep()
        case .update:
            do {
                if let (updatedProfile, _) = try await apiUpdateProfile(profile: profile, reportError: false) {
                    ChatModel.shared.updateCurrentUser(updatedProfile)
                    saveIncognitoDefault()
                    logger.debug("createProfile: existing profile updated; advancing")
                    advanceToNetworkStep()
                } else {
                    showAlert(.duplicateUserError)
                }
            } catch {
                showCreateProfileAlert(showAlert: showAlert, error)
            }
        }
    }

    @MainActor
    private func createProfile() async {
        guard !creation.isLoading, !isAdvancingExistingProfile, !didCompleteProfileCreation else { return }
        hideKeyboard()
        let existingImage = m.currentUser?.image
        let requestedImage = preparedAvatar?.imageURI ?? (chosenImage == nil ? existingImage : nil)
        let profile = Profile(
            displayName: trimmedName,
            fullName: "",
            shortDescr: note.isEmpty ? nil : note,
            image: requestedImage
        )
        if let existing = m.currentUser {
            await advanceExistingProfile(existing: existing, profile: profile)
            return
        }
        popopxRestoreChatBeforeProfileCreation()
        logger.debug("createProfile: start image=\(profile.image != nil ? 1 : 0)")
        let outcome = await creation.runProfileCreation(
            profile: profile,
            create: { try await apiCreateActiveUserAsync($0) },
            activeUser: { try await apiGetActiveUserAsync() },
            onLateSuccess: { user, usedFastFallback in
                completeProfileCreation(user: user, profile: profile, usedFastFallback: usedFastFallback)
            },
            onAttempt: { attempt, attemptOutcome in
                switch attemptOutcome {
                case .success: logger.debug("createProfile: attempt \(attempt) succeeded")
                case let .failed(error): logger.error("createProfile: attempt \(attempt) failed: \(responseError(error))")
                case .timedOut: logger.error("createProfile: attempt \(attempt) timed out after \(Int(PopopxOnboardingWatchdog.stepTimeout.components.seconds)) s")
                }
            }
        )
        // nil means another run is already in flight; the loading latch belongs to that run.
        guard let outcome else { return }
        switch outcome {
        case let .success(user):
            completeProfileCreation(
                user: user,
                profile: profile,
                usedFastFallback: creation.lastRunUsedFastFallback
            )
        case let .failed(error):
            guard !didCompleteProfileCreation else { return }
            showCreateProfileAlert(showAlert: showAlert, error)
        case .timedOut:
            guard !didCompleteProfileCreation else { return }
            let timeout = PopopxOnboardingTimeoutError(
                step: "createProfile",
                seconds: Int(PopopxOnboardingWatchdog.stepTimeout.components.seconds)
            )
            showCreateProfileAlert(showAlert: showAlert, timeout)
        }
    }

    /// One completion path for immediate success, a late (post-timeout) success and the recovered
    /// pre-check. It dismisses a timeout alert that may still be scheduled or on screen, releases
    /// the network gate exactly once, advances the navigation, and backfills an avatar if the
    /// retry used the fast local fallback.
    @MainActor
    private func completeProfileCreation(user: User, profile: Profile, usedFastFallback: Bool) {
        guard !didCompleteProfileCreation else { return }
        logger.debug("createProfile: completed image=\(user.image != nil ? 1 : 0) fastFallback=\(usedFastFallback ? 1 : 0)")
        ChatModel.shared.currentUser = user
        // new users don't need the local file encryption indicator (all files are encrypted); existing users keep it on
        UserDefaults.standard.set(false, forKey: DEFAULT_PRIVACY_SHOW_FILE_ENCRYPTION)
        advanceToNetworkStep()
        if usedFastFallback, let avatar = profile.image, user.image != avatar {
            backfillProfileAvatar(profile: profile)
        }
    }

    /// The fast-fallback identity was created with `image = nil` on purpose; once the runtime is
    /// up (or after a bounded wait) upload the already-prepared avatar through the normal profile
    /// update path, silently so a transient network failure never interrupts onboarding.
    @MainActor
    private func backfillProfileAvatar(profile: Profile) {
        Task { @MainActor in
            _ = await PopopxOnboardingRuntime.shared.waitStarted(timeout: .seconds(10))
            do {
                if let (newProfile, _) = try await apiUpdateProfile(profile: profile, reportError: false) {
                    ChatModel.shared.updateCurrentUser(newProfile)
                    logger.debug("createProfile: backfilled avatar on fast-fallback profile")
                }
            } catch {
                logger.error("createProfile: avatar backfill failed: \(responseError(error))")
            }
        }
    }
}

private func showCreateProfileAlert(
    showAlert: (UserProfileAlert) -> Void,
    _ error: Error
) {
    let m = ChatModel.shared
    if let timeout = error as? PopopxOnboardingTimeoutError {
        let message = timeout.errorDescription ?? NSLocalizedString(
            "This step is taking longer than expected. Please try again.",
            comment: "onboarding step timeout"
        )
        let key = LocalizedStringKey(message)
        if m.currentUser == nil {
            AlertManager.shared.showAlert(creatUserErrorAlert(key))
        } else {
            showAlert(.createUserError(error: key))
        }
        logger.error("Failed to create user or start chat: \(String(describing: timeout))")
        return
    }
    switch error as? ChatError {
    case .errorStore(.duplicateName),
         .error(.userExists):
        if m.currentUser == nil {
            AlertManager.shared.showAlert(duplicateUserAlert)
        } else {
            showAlert(.duplicateUserError)
        }
    case .error(.invalidDisplayName):
        if m.currentUser == nil {
            AlertManager.shared.showAlert(invalidDisplayNameAlert)
        } else {
            showAlert(.invalidDisplayNameError)
        }
    default:
        let err: LocalizedStringKey = "Error: \(responseError(error))"
        if m.currentUser == nil {
            AlertManager.shared.showAlert(creatUserErrorAlert(err))
        } else {
            showAlert(.createUserError(error: err))
        }
    }
    logger.error("Failed to create user or start chat: \(responseError(error))")
}

private func canCreateProfile(_ displayName: String) -> Bool {
    let name = displayName.trimmingCharacters(in: .whitespaces)
    return name != "" && mkValidName(name) == name
}

func userProfileAlert(_ alert: UserProfileAlert, _ displayName: Binding<String>) -> Alert {
    switch alert {
    case .duplicateUserError: return duplicateUserAlert
    case .invalidDisplayNameError: return invalidDisplayNameAlert
    case let .createUserError(err): return creatUserErrorAlert(err)
    case let .invalidNameError(name): return createInvalidNameAlert(name, displayName)
    }
}

private var duplicateUserAlert: Alert {
    Alert(
        title: Text("Duplicate display name!"),
        message: Text("You already have a chat profile with the same display name. Please choose another name.")
    )
}

private var invalidDisplayNameAlert: Alert {
    Alert(
        title: Text("Invalid display name!"),
        message: Text("This display name is invalid. Please choose another name.")
    )
}

private func creatUserErrorAlert(_ err: LocalizedStringKey) -> Alert {
    Alert(
        title: Text("Error creating profile!"),
        message: Text(err)
    )
}

func createInvalidNameAlert(_ name: String, _ displayName: Binding<String>) -> Alert {
    name == ""
    ? Alert(title: Text("Invalid name!"))
    : Alert(
        title: Text("Invalid name!"),
        message: Text("Correct name to \(name)?"),
        primaryButton: .default(
            Text("Ok"),
            action: { displayName.wrappedValue = name }
        ),
        secondaryButton: .cancel()
    )
}

func validDisplayName(_ name: String) -> Bool {
    mkValidName(name.trimmingCharacters(in: .whitespaces)) == name
}

func mkValidName(_ s: String) -> String {
    HaskellFFIExecutor.shared.ensureInitializedSync()
    var c = s.cString(using: .utf8)!
    return fromCString(chat_valid_name(&c)!)
}

struct CreateProfile_Previews: PreviewProvider {
    static var previews: some View {
        CreateProfile()
    }
}
