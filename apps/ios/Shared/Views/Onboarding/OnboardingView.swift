//
//  OnboardingStepsView.swift
//  POPOPX (iOS)
//
//  Created by Evgeny on 07/05/2022.
//  Copyright © 2022 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//
// Spec: spec/client/navigation.md

import SwiftUI

// Spec: spec/client/navigation.md#OnboardingView
struct OnboardingView: View {
    var onboarding: OnboardingStage

    var body: some View {
        NavigationStack {
            switch onboarding {
            case .step1_POPOPXInfo:
                POPOPXInfo(onboarding: true)
                    .modifier(ThemedBackground())
            case .step2_CreateProfile:
                CreateFirstProfile()
                    .modifier(ThemedBackground())
            case .step3_CreatePOPOPXAddress: // deprecated
                CreatePOPOPXAddress()
            case .step3_ChooseServerOperators,
                .step4_SetNotificationsMode: // deprecated
                YourNetworkView()
                    .navigationBarBackButtonHidden(true)
                    .modifier(ThemedBackground())
            case .step4_NetworkCommitments:
                OnboardingConditionsView(selectedOperatorIds: Set(ChatModel.shared.conditions.serverOperators.filter { $0.enabled }.map { $0.operatorId }))
                    .navigationBarBackButtonHidden(true)
                    .modifier(ThemedBackground())
            case .onboardingComplete: EmptyView()
            }
        }
    }
}

func onboardingButtonPlaceholder() -> some View {
    Spacer().frame(height: 40)
}

// Spec: spec/client/navigation.md#onboardingStage
enum OnboardingStage: String, Identifiable {
    case step1_POPOPXInfo
    case step2_CreateProfile
    case step3_CreatePOPOPXAddress // deprecated
    case step3_ChooseServerOperators
    case step4_SetNotificationsMode // deprecated
    case step4_NetworkCommitments
    case onboardingComplete

    public var id: Self { self }
}

// MARK: - Brand claim (locale-free by design)

/// The core claim is the one line that is deliberately **not** a localization key: every POPOPX portal renders the same
/// English sentence in every locale (a translated slogan stops being the slogan), and views take it through
/// `Text(verbatim:)` so no catalog can drift away from the portals. The four layers are specified in README.md.
/// It lives here rather than in its own file because the app target lists sources explicitly in `project.pbxproj`.
enum PopopxBrandCopy {
    static let claim = "Connect Everything."
}

// MARK: - Shared onboarding copy (the localization Keys entered in the first phase)

/// All user-visible copy of the four screens resolves here: the atomic controls such as `PopopxButton` / `PopopxSectionCard` /
/// `PopopxToggleRow` take a `String` and cannot get a `LocalizedStringKey`,
/// so each Key is looked up once here and the four pages and the reader share that same copy; a bare Key never escapes.
enum PopopxOnboardingCopy {
    private static func key(_ value: String) -> String {
        NSLocalizedString(value, comment: "POPOPX onboarding v2")
    }

    // Stage labels of the top-bar progress capsule
    static let stageIdentity = key("Identity isolation")
    static let stageRouting = key("Routing & notifications")
    static let stageCommitments = key("Commitments & launch")

    // Screen 1 · manifesto page
    static let heroTitle = key("Own your network.")
    static let heroNote = key("Private messaging with no account and no user IDs.")
    static let pillSMP = key("End-to-end encrypted")
    static let pillMesh = key("Cabin Bluetooth Mesh relay")
    static let givesYou = key("What POPOPX gives you")
    static let brandPositioning = key("Privacy-First Intelligent Connection Platform")
    static let brandSlogan = key("Connect Freely · Communicate Privately · Collaborate Intelligently")
    static let brandMission = key(
        "POPOPX does not merely provide connection tools — it builds an open ecosystem where people, AI, agents, devices, and services connect securely and collaborate freely."
    )
    static let noUserIDsTitle = key("No user IDs")
    static let noUserIDsNote = key(
        "No phone number, no email, no global public key. Nothing links your contacts to each other, and each anonymous identity stays separate."
    )
    static let relaysTitle = key("Dynamic relays and near-field")
    static let relaysNote = key(
        "Online you use the dynamic SMP relay node cluster. Offline, Cabin switches to a 1–7 hop Bluetooth Mesh and pairs face to face over UWB or a tap."
    )
    static let shieldTitle = key("Anti-peeping and local-only cards")
    static let shieldNote = key(
        "Screenshots and recordings are blocked, top-secret messages burn after reading, location stays encrypted in both modes, and your encrypted profile card never leaves this device."
    )
    static let trialBadgeNote = key("Complete this setup to receive the 3-Day Pioneer Node Trial Badge.")
    static let createIdentity = key("Create encrypted identity")
    static let restoreBackup = key("Restore from encrypted backup")
    /// Shown inside the first CTA while the encrypted database / chat core is still cold-starting
    /// (`chatDbStatus != .ok`) or while the profile page is being pushed - so the first tap never
    /// looks like a dead button.
    static let initializingEngine = key("Initializing the encrypted engine…")

    // Screen 2 · create the anonymous identity
    static let identityTitle = key("Create your first anonymous identity")
    static let identityNote = key(
        "Identity, keys, POPOPX Compute Credits and your profile card are encrypted on this device only. Servers cannot see them."
    )
    static let profilePhoto = key("Profile photo")
    static let tapToChoosePhoto = key("Tap to choose a photo")
    static let newAvatar = key("New avatar")
    static let anonymousName = key("Anonymous name")
    static let anonymousNamePrompt = key("How you appear to contacts")
    static let noteForFriends = key("Note for friends")
    static let noteForFriendsPrompt = key("Optional full name, visible only to contacts you choose")
    static let nameRequired = key("Enter an anonymous name to continue.")
    static let nameInvalidHint = key("This name contains characters POPOPX cannot use.")
    // Short captions of the animated pointer guide (`OnboardingPointerGuide`).
    static let tapToEnterName = key("Tap to enter a name")
    static let tapToContinue = key("Tap to continue")
    static let privacyBoost = key("Privacy boost")
    static let incognitoRow = key("Incognito mode by default")
    static let incognitoNote = key(
        "Every new connection gets a fresh random nickname, so one name never links two chats."
    )
    static let next = key("Next")
    static let preparingPhoto = key("Preparing your photo…")
    static let creatingProfile = key("Creating your profile…")

    // Screen 3 · dual-mode routing and notifications
    static let modesTitle = key("Choose how POPOPX connects and wakes")
    static let onlineChannel = key("Online encrypted channel")
    // The three tier titles reuse the Keys already in AppAPITypes.swift:1701 `NotificationsMode.label`; no separate entries are created.
    static let modeInstant = key("Instant")
    static let modePeriodic = key("Periodic")
    static let modeNoPush = key("No push server")
    static let instantNote = key("Low latency · minor metadata exposure")
    static let periodicNote = key("Higher privacy · balanced battery")
    static let noPushNote = key("Maximum discretion · nothing pushed")
    /// The trailing chip for a tier's selected state: a small dot alone does not read as "this tier is selected" on a real device.
    static let modeSelected = key("Selected")
    static let pushFootnote = key(
        "Apple's push service carries only the signal that new data is waiting, never the content."
    )
    static let offlineMesh = key("Cabin offline mesh")
    static let offlineMeshNote = key(
        "When the internet is down, messages hop over nearby devices, up to 7 hops, with no server. Pair face to face with UWB or a tap."
    )
    static let bluetoothPermissionNote = key("Bluetooth permission is requested the first time the mesh starts.")
    static let relayDefaultNote = key(
        "When Bluetooth mesh is on, encrypted blind relay is enabled by default to help nearby offline devices communicate. Relay nodes cannot decrypt any message content."
    )
    static let relayNodes = key("Dynamic SMP relay nodes")
    /// When there is only 1 available operator (or none yet), a "1 / 1" picker makes people think they must go and choose one,
    /// so at that count the card on screen 3 turns into a status display while the entry to the detail sheet is kept.
    static let relayReadyTitle = key("Default cluster is ready")
    /// The status card names the cluster, never a host: the operator's concrete domain is deployment
    /// detail and must not be shown on first launch.
    static let relayCluster = key("POPOPX cluster")
    static let relayAutoRouting = key("Automatic routing")
    // The "relay operator" sheet: its Keys all reuse existing upstream sentences and are only resolved by this enum now,
    // so every word in the sheet goes through the same localization channel as the other three screens.
    static let operatorsTitle = key("Server operators")
    static let operatorsNote = key("You can configure servers via settings.")
    // The entry opens the network operator page directly: for the single default cluster there is nothing
    // to choose, so the old two-level "how it helps privacy → About operators → operator page" chain is
    // one hop too deep. `networkOperator` resolves the same Key the operator page always shows as its title.
    static let operatorsAboutOperator = key("About the operator")
    static let operatorsAbout = key("About operators")
    static let networkOperator = key("Network operator")
    static let operatorsOK = key("OK")
    static let back = key("Back")
    static let continueButton = key("Continue")
    static let swipeUpToSeeMore = key("Swipe up to see more")

    // Screen 4 · security promises, launch protection and legal
    static let commitmentsTitle = key("Security commitments and local protection")
    static let commitmentsCard = key("Network and security commitments")
    // The three promises must each take one row on 393×852: the original sentence crammed three clauses into one, which needs more than 3 rows in any language,
    // so screen 4 would inevitably require scrolling. Only the actionable core assertions stay here; the full statement is still carried by the offline reader's body text
    // (the English sentence is the Key, so the matching lines in the 16 language directories are whole-line rewrites, not additions).
    static let commitmentRelay = key("Asynchronous SMP relaying; POPOPX has no cloud account backup; keep your local encrypted backup safe — deleting or wiping is irreversible.")
    static let commitmentRouting = key("Private routing hides your IP; finishing grants the 3-day trial badge.")
    static let commitmentWipe = key("Three taps on the logo erase local data; screenshots are blocked.")
    static let launchProtection = key("Launch protection")
    static let biometricRow = key("Face ID / Touch ID lock")
    static let biometricNote = key("POPOPX asks for biometrics before it opens. The database stays locked until then.")
    static let biometricUnavailable = key("Biometrics are not available on this device.")
    static let legalCard = key("Privacy policy and terms of use")
    /// Source constants: the English sentence is also the NSLocalizedString key, and
    /// `PopopxLegalDocumentSheet(english: true)` must render it without going through the locale.
    static let privacyPolicySource = "POPOPX Privacy Policy"
    static let privacyPolicy = key(privacyPolicySource)
    static let termsOfUseSource = "POPOPX Terms of Use"
    static let termsOfUse = key(termsOfUseSource)
    static let legalReadableOffline = key("Read offline, any time")
    static let legalAgreement = key(
        "I have read and agree to the POPOPX Privacy Policy and the POPOPX Terms of Use."
    )
    /// The linkable version of the agreement sentence: the two document titles are injected via `%1$@` / `%2$@`, and the inline hot spots use exactly
    /// the translations of `privacyPolicy` / `termsOfUse`, verbatim identical to the reader's titles.
    /// The original sentence cannot be split by substring search: of the 16 translations, the 7 in bg cs fi hu pl ru uk add case inflection or
    /// articles, so verbatim containment fails and the link silently drops back to plain text; the remaining 9 translations were built by replacing the titles into
    /// the original sentence. `legalAgreement` is kept as the accessibility label.
    static let legalAgreementLinks = key("I have read and agree to %1$@ and %2$@.")
    static let readAndCloseSource = "I have read it"
    static let readAndClose = key(readAndCloseSource)
    static let agreeAndEnter = key("Agree and enter POPOPX")
    /// The primary button carries the commitment gate itself: while any of the three is unchecked its
    /// title is this instruction (the old caption-sized hint was easy to miss on a 393×852 screen), and
    /// only after all three are checked does it return to `agreeAndEnter`.
    static let commitmentsPrompt = key("Please check all 3 commitments above")
    static let legalRequired = key("Agree to the privacy policy and terms of use to continue.")
    static let tapHighlightedItem = key("Tap the highlighted item to continue")
    static let readyToast = key("Encrypted queue, Bluetooth Mesh and the privacy shield are ready.")
    static let badgeToast = key("The 3-Day Pioneer Node Trial Badge is active.")

    // Shared by the reader
    static let legalEffectiveSource = "Effective: November 2026"
    static let legalEffective = key(legalEffectiveSource)
    /// The scheme is part of the sentence now: an https:// string left to the automatic link detector
    /// is not reliably tappable inside a sheet, so the reader highlights these exact substrings and
    /// attaches the URL itself (see `PopopxLegalDocumentSheet.publishedLine`).
    static let legalPublishedPrivacySource = "The full published statement is at https://popopx.chat/privacy."
    static let legalPublishedTermsSource = "The full published statement is at https://popopx.chat/terms."

    // Privacy policy body text. Stored as the English source, not the resolved translation: the
    // reader localizes at render time (`PopopxLegalDocumentSheet`), so the same array can also be
    // shown in English on demand — the paywall's legal links always open the English original.
    static let privacySections: [(String, String)] = [
        ("No account, no collection",
         "POPOPX creates no accounts. Your profiles, contacts, groups, messages and settings exist only in the encrypted database on this device, and nothing here links who talks to whom."),
        ("Encrypted relay queues",
         "Online messages travel through the dynamic SMP relay node cluster. Queues are encrypted end to end, so a relay node sees neither message content nor both ends of a conversation, and it keeps no history of delivered messages."),
        ("No analytics in this build",
         "This build bundles no analytics or crash-reporting SDK and no telemetry collector. The status you see in the header describes the nodes your own device is talking to, not you."),
        ("Credentials stay on device",
         "Identity keys, the POPOPX Compute Credits balance and privacy node badges are kept in this device's Keychain and local encrypted store. They are never uploaded, only you can move them, and a reinstall without a backup loses them."),
        ("Push token and replay protection",
         "Push delivery uses an Apple device token bound to the notification mode you chose. The token carries no message content, is reissued when you change server or mode, and is used once so a captured token cannot be replayed."),
        ("The camera guard stays local",
         "The anti-peeping guard switches the front camera on only while a top-secret sheet is open, at the lowest resolution, processes every frame on this device and stops the stream when the sheet closes. Nothing is written to disk and nothing is uploaded."),
        ("Screenshots, recordings and offline hops",
         "Protected screens are blocked from screenshots and screen recording by the system itself. In Cabin mode messages hop over Bluetooth between nearby devices and never reach the public internet."),
        ("Your controls",
         "You can export or delete any identity, erase the local database or trigger Panic Wipe at any time. Deletion is irreversible because no server holds a copy.")
    ]

    // Terms of use body text. Same convention as `privacySections`: English source, localized on render.
    static let termsSections: [(String, String)] = [
        ("Acceptable use",
         "Use POPOPX within the laws of the country you are in. We have zero tolerance for objectionable content and abusive behavior: public groups and Cabin broadcasts must carry no unlawful content, no spam and no harassment of other users. Reports are acted on within 24 hours by removing the offending content and ejecting the user who posted it."),
        ("Your keys, your responsibility",
         "Your mnemonic phrase, identity keys, badges and POPOPX Compute Credits exist only on this device. If the device or the phrase is lost, they cannot be recovered, frozen or reissued by anyone."),
        ("No guarantee of availability",
         "Relay nodes, push queues and Bluetooth Mesh hops are provided as they are. Offline delivery depends on nearby devices being present and switched on, so it cannot be guaranteed."),
        ("Panic Wipe disclaimer",
         "Tapping the logo three times erases local data irreversibly to protect you under coercion. Messages already waiting in a relay queue cannot be erased from this device and are not recovered for you."),
        ("Operator conditions",
         "Relay operators set their own conditions for the servers they run. When an operator requires acceptance, the app shows that operator's conditions and records your acceptance before using them."),
        ("Names and changes",
         "POPOPX and the POPOPX logo are the names of this build. These terms and the privacy statement may change; the app always shows the version you agreed to, and continuing to use POPOPX means you accept the change.")
    ]
}

// MARK: - Shared onboarding visual atoms

/// A 0.5pt hairline divider. The identically named divider in `PopopxControls` sits inside `#if DEBUG` and is private,
///  so a Release build cannot reach it; onboarding therefore ships its own, with colour and stroke width both taken from the palette tokens.
struct PopopxOnboardingHairline: View {
    var body: some View {
        Rectangle()
            .fill(PopopxPalette.separator)
            .frame(height: PopopxMetrics.hairline)
            .padding(.vertical, PopopxMetrics.spaceXS)
            .accessibilityHidden(true)
    }
}

/// The rounded coloured SF Symbol badge at the head of a row: `PopopxIconBadge` is private as well,
/// so this uses the public `PopopxIconTint` to combine the same pair of fill/ink, which makes a colour mismatch impossible.
struct PopopxOnboardingIconBadge: View {
    let systemName: String
    let tint: PopopxIconTint

    var body: some View {
        Image(systemName: systemName)
            .font(PopopxType.microTag)
            .imageScale(.medium)
            .foregroundStyle(tint.ink)
            .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
            .background(tint.fill, in: .rect(cornerRadius: PopopxMetrics.radiusChip))
            .accessibilityHidden(true)
    }
}

/// The trailing status chip ("Selected" / "Automatic routing"): light brand background + brand text,
/// a visual confirmation only; the reading is left to the row it sits in, so the whole chip is hidden from accessibility.
struct PopopxOnboardingChip: View {
    private let text: String

    init(_ text: String) {
        self.text = text
    }

    var body: some View {
        Text(text)
            .font(PopopxType.microTag)
            .foregroundStyle(PopopxPalette.brand)
            .padding(.horizontal, PopopxMetrics.space2XS)
            .padding(.vertical, PopopxMetrics.space2XS)
            .background(
                PopopxPalette.brand.opacity(0.14),
                in: .rect(cornerRadius: PopopxMetrics.radiusChip, style: .continuous)
            )
            .accessibilityHidden(true)
    }
}

// MARK: - Unified top-bar progress capsule
/// The page header shared by the four screens: a `1 / 3` counter + stage label capsule, main and sub title, and a three-segment progress track.
/// Screen 1 (the manifesto page) does not carry it; there the composition is the Logo glow.
struct PopopxOnboardingHeader: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    let step: Int
    let steps: Int
    let stage: String
    let title: String
    let note: String?

    init(step: Int, steps: Int, stage: String, title: String, note: String? = nil) {
        self.step = step
        self.steps = steps
        self.stage = stage
        self.title = title
        self.note = note
    }

    var body: some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
            HStack(spacing: PopopxMetrics.spaceXS) {
                Text(verbatim: "\(step) / \(steps)")
                    .font(PopopxType.metricSmall)
                    .foregroundStyle(PopopxPalette.brand)
                Rectangle()
                    .fill(PopopxPalette.separator)
                    .frame(width: PopopxMetrics.hairline, height: PopopxMetrics.spaceS)
                Text(stage)
                    .font(PopopxType.microTag)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .lineLimit(1)
            }
            .padding(.vertical, PopopxMetrics.space2XS)
            .padding(.horizontal, PopopxMetrics.spaceXS)
            .background(PopopxMaterial.chip, in: .rect(cornerRadius: PopopxMetrics.radiusChip))
            .overlay(
                RoundedRectangle(cornerRadius: PopopxMetrics.radiusChip)
                    .strokeBorder(PopopxPalette.hairlineInner, lineWidth: PopopxMetrics.hairline)
            )

            Text(title)
                .font(PopopxType.title)
                .foregroundStyle(PopopxPalette.label)
                .fixedSize(horizontal: false, vertical: true)

            if let note {
                Text(note)
                    .font(PopopxType.secondary)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }

            track
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .combine)
    }

    private var track: some View {
        HStack(spacing: PopopxMetrics.space2XS) {
            ForEach(0..<steps, id: \.self) { index in
                Capsule()
                    .fill(index < step ? PopopxPalette.brand : PopopxPalette.separator)
                    .frame(height: PopopxMetrics.space2XS)
            }
        }
        .popopxAnimation(PopopxSpring.fluid, value: step, reduceMotion: reduceMotion)
        .accessibilityHidden(true)
    }
}

// MARK: - Privacy policy / terms of use offline reader

/// The built-in legal documents of screen 4: the body text comes entirely from `PopopxOnboardingCopy`, with no network access and nothing loaded from
/// `https://popopx.chat/privacy`; the footer sentence carries that full URL as a tappable link to the published statement in Safari.
struct PopopxLegalDocumentSheet: View {
    enum Document: Identifiable, Hashable {
        case privacy, terms

        var id: Self { self }

        var title: String {
            self == .privacy ? PopopxOnboardingCopy.privacyPolicy : PopopxOnboardingCopy.termsOfUse
        }

        var sections: [(String, String)] {
            self == .privacy ? PopopxOnboardingCopy.privacySections : PopopxOnboardingCopy.termsSections
        }

        /// The outward-facing statement for this document, with its scheme so a tap can open Safari.
        var publishedURL: URL {
            switch self {
            case .privacy: return URL(string: "https://popopx.chat/privacy")!
            case .terms: return URL(string: "https://popopx.chat/terms")!
            }
        }

        var publishedSource: String {
            switch self {
            case .privacy: return PopopxOnboardingCopy.legalPublishedPrivacySource
            case .terms: return PopopxOnboardingCopy.legalPublishedTermsSource
            }
        }

        /// The English source of `title`. `title` is already resolved for the current locale, so an
        /// English-only reader cannot start from it; these are the same NSLocalizedString keys verbatim.
        var sourceTitle: String {
            self == .privacy ? PopopxOnboardingCopy.privacyPolicySource : PopopxOnboardingCopy.termsOfUseSource
        }
    }

    @Environment(\.dismiss) private var dismiss

    let document: Document
    /// The purchase sheet's legal links open the English original on every device: the marketing
    /// site has no English variant, and its Chinese page is not what a purchase screen should cite.
    var english: Bool = false

    private func t(_ value: String) -> String {
        english ? value : NSLocalizedString(value, comment: "POPOPX legal document")
    }

    var body: some View {
        PopopxSheetContainer(t(document.sourceTitle), subtitle: t(PopopxOnboardingCopy.legalEffectiveSource)) {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceM) {
                ForEach(Array(document.sections.enumerated()), id: \.offset) { _, section in
                    VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                        Text(t(section.0))
                            .font(PopopxType.sectionHeader)
                            .foregroundStyle(PopopxPalette.label)
                            .fixedSize(horizontal: false, vertical: true)
                        Text(t(section.1))
                            .font(PopopxType.body)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }

                PopopxOnboardingHairline()

                publishedLine
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        } footer: {
            PopopxButton(t(PopopxOnboardingCopy.readAndCloseSource), systemImage: "checkmark", role: .secondary) {
                dismiss()
            }
            .padding(PopopxMetrics.spaceM)
        }
        .presentationDragIndicator(.visible)
    }

    /// The sentence keeps its localized wording and only the URL substring is given the link
    /// attribute, so a tap opens the published page in Safari even when a translation moves the
    /// URL to the end of the line.
    private var publishedLine: Text {
        let source = t(document.publishedSource)
        let url = document.publishedURL
        var attributed = AttributedString(source)
        if let range = attributed.range(of: url.absoluteString) {
            attributed[range].link = url
            attributed[range].foregroundColor = PopopxPalette.brand
        }
        return Text(attributed)
    }
}

// MARK: - Animated pointer guide

/// A reusable animated finger cue for the onboarding pages: a breathing halo around a tapping
/// finger (`.tap`) or a finger dragging upward inside a track (`.swipeUp`), optionally captioned
/// with a short localized hint. It is decorative only — touches pass straight through to the
/// control underneath and accessibility / UI automation never see it. With Reduce Motion the
/// glyph stays static instead of pulsing.
struct OnboardingPointerGuide: View {
    enum Motion: Equatable {
        /// Tap here: the halo breathes around the finger.
        case tap
        /// Drag to bring the content below into view: the finger slides up its track.
        case swipeUp
    }

    let motion: Motion
    var hint: String? = nil
    var compact: Bool = false
    var tint: Color = PopopxPalette.brand

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var pulsing = false

    private var glyphSize: CGFloat {
        compact
            ? PopopxMetrics.spaceXL + PopopxMetrics.spaceXS
            : PopopxMetrics.space2XL + PopopxMetrics.spaceXS
    }

    var body: some View {
        VStack(spacing: PopopxMetrics.space2XS) {
            glyph
            if let hint {
                Text(hint)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.onBrand)
                    .multilineTextAlignment(.center)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, PopopxMetrics.spaceXS)
                    .padding(.vertical, PopopxMetrics.space2XS)
                    .background(tint, in: .capsule)
            }
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
        .onAppear { startPulseIfNeeded() }
        .onChange(of: reduceMotion) { _, reduced in
            if reduced {
                withAnimation(nil) { pulsing = false }
            } else {
                startPulseIfNeeded()
            }
        }
    }

    private func startPulseIfNeeded() {
        guard !reduceMotion, !pulsing else { return }
        withAnimation(.easeInOut(duration: 1.15).repeatForever(autoreverses: true)) {
            pulsing = true
        }
    }

    @ViewBuilder private var glyph: some View {
        switch motion {
        case .tap: tapGlyph
        case .swipeUp: swipeGlyph
        }
    }

    /// Breathing halo: the ring fades outward while the finger gives a small press.
    private var tapGlyph: some View {
        ZStack {
            Circle()
                .strokeBorder(tint.opacity(0.55), lineWidth: PopopxMetrics.divider)
                .frame(width: glyphSize, height: glyphSize)
                .scaleEffect(pulsing ? 1.0 : 0.7)
                .opacity(pulsing ? 0.12 : 0.9)
            Image(systemName: "hand.point.up.left.fill")
                .font(.system(size: compact ? 16 : 21, weight: .semibold))
                .foregroundStyle(tint)
                .scaleEffect(pulsing ? 0.86 : 1.0)
        }
        .frame(width: glyphSize, height: glyphSize)
    }

    /// A finger travelling up a capsule track — the gesture that scrolls the page down.
    private var swipeGlyph: some View {
        ZStack {
            Capsule()
                .fill(tint.opacity(0.12))
                .frame(width: PopopxMetrics.spaceL, height: glyphSize)
            Capsule()
                .strokeBorder(tint.opacity(0.35), lineWidth: PopopxMetrics.hairline)
                .frame(width: PopopxMetrics.spaceL, height: glyphSize)
            Image(systemName: "hand.point.up.left.fill")
                .font(.system(size: compact ? 15 : 19, weight: .semibold))
                .foregroundStyle(tint)
                .offset(y: pulsing ? -glyphSize * 0.2 : glyphSize * 0.16)
                .opacity(pulsing ? 0.45 : 1)
        }
        .frame(width: glyphSize, height: glyphSize)
    }
}

/// Pure state machine behind the third onboarding page's step guide: the pointer walks the three
/// commitment rows in order, the one-shot scroll-to-bottom fires the first time all three are
/// checked, and the pointer then rests on the agreement row and finally on the enter button.
struct PopopxCommitmentsGuideState: Equatable {
    enum Focus: Equatable {
        case commitment(Int)
        case agreement
        case confirm
    }

    private(set) var focus: Focus = .commitment(0)
    private(set) var didAutoScroll = false

    /// Advances the guide from the checkbox states. Returns `true` exactly once per screen: on
    /// the update that completes the third commitment, which is when the page scrolls to bottom.
    mutating func update(relay: Bool, routing: Bool, wipe: Bool, agreed: Bool) -> Bool {
        focus = Self.focus(relay: relay, routing: routing, wipe: wipe, agreed: agreed)
        guard relay && routing && wipe, !didAutoScroll else { return false }
        didAutoScroll = true
        return true
    }

    static func focus(relay: Bool, routing: Bool, wipe: Bool, agreed: Bool) -> Focus {
        if !relay { return .commitment(0) }
        if !routing { return .commitment(1) }
        if !wipe { return .commitment(2) }
        if !agreed { return .agreement }
        return .confirm
    }
}

struct OnboardingStepsView_Previews: PreviewProvider {
    static var previews: some View {
        OnboardingView(onboarding: .step1_POPOPXInfo)
    }
}
