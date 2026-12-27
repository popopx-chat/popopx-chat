//
//  PopopxSettingsViews.swift
//  POPOPX (iOS)
//
//  [fourth phase] the popopx version of the settings tree: replaces Shared/Views/UserSettings/SettingsView.swift:305.
//  Its input surface is aligned with it verbatim (`showProgress`, `versionText`, `colorScheme`/`dismiss`/`ChatModel`/
//  `SceneDelegate` environments), so each of the two call sites only needs one word changed to mount it:
//  Shared/Features/Me/PopopxMeView.swift:418 and Shared/Views/ChatList/ChatListView.swift:112.
//
//  Four structural decisions:
//
//  1. This page uses no List, but a ScrollView + grouped cards (`PopopxSectionCard`). The sub-pages pushed into it (the two privacy toggles,
//     notifications, calls, servers, data, migration) are all outside this round's scope; this page is only responsible for the entries: every row is a real init, a real environment object,
//     a real Binding, with no placeholder rows.
//     From 2026-11-20 on, this page no longer has the 'Cabin offline meshing' and 'Badges and usage' cards: the first was folded whole into the top-right
//     `PopopxCabinMeshSettingsSheet` of the Cabin page, and the second is carried by the dynamic badge row at the top of the 'Me' page and the compute-point wallet.
//     Device walkthrough III.1/III.4 removed two more cards: this page keeps only entries, never a second route to the same destination:
//       · the whole 'Appearance' group moved up to the 'Me' tab's frequent group in 2026-11, and device round 6 II.1 brought it back to this page
//         (`appearanceCard`; the card name and the two row phrasings use the English source sentence as Key); the theme name at the row end has always lived in this file's
//         `PopopxSettingsValues.themeName`, and both sides read the same `currentThemeDefault` -- no second set of readings.
//       · 'Help and about' was upgraded from a card into a real page `PopopxHelpView` (likewise entered only from the 'Me' tab), and gained
//         the open-source address and privacy policy rows; `PopopxDisplayLanguageView` is the 'display language' page brought out by that same upgrade.
//       · `privacyCard` whole card deleted on 2026-11-20 (device round 6 II.2): the screen-protection and link-de-tracking toggles that were left on that card
//         share the same batch of state as `PrivacySettings.swift:75`/`:88`, and now sit directly on the 'Me' tab's defence card.
//     · Device round 8, task six (hierarchy rearrangement): the 'Network and servers' card went from one entry to three entries at the same level.
//         'Advanced network settings' and 'Network connection' were originally buried inside that 'Relays and servers' page (`NetworkAndServers`);
//         they are now raised to this level and deleted where they were; one level fewer, and both phrasings plus the rows left on that page are unchanged (see `networkCard` for the details).
//  2. Colour, font size, corner radius and spacing come only from the tokens in Shared/Theme/PopopxTheme.swift; the row controls are
//     assembled per the Shared/Components atom-library conventions, and the hit area is held at 44pt by `PopopxMetrics.minHitTarget`.
//     This page therefore does not read the whole-app theme object -- the sub-pages still carry their own background modifiers, and that convergence is a separate cut.
//  3. The 'Relays and servers' row is **not** a value-based link but a plain `Button`: the tap performs exactly one
//     `settingsTrack.path.append(ServersDestination.networkAndServers)`. Device walkthrough round 2 (2026-11-20)
//     concluded that the registration position is not that lever -- registration written on this page (before `8dea049d3`) versus raised to the stack root (`8dea049d3`)
//     had verbatim identical symptoms (tapping only redraws this page; pressing Back is what pushes), and ProtocolServersView.swift:295-298 states
//     that for a given type only the registration closest to the stack root is kept, so the stack root is the correct position; what is broken is the `NavigationLink(value:)`
//     activation of this hop. The path is held by `PopopxSettingsNavTrack` (Shared/Navigation/MainTabView.swift),
//     and the two hosts each hold a copy and inject it: MainTabView.swift:174's 'Me' tab and ChatListView.swift:98's
//     UserPickerSheetView. The three pages' own registrations stay at their respective stack roots (ServersDestination / ProtocolServerSelection /
//     ChatRelaySelection); this page writes no registration any more and leaves no comment to mislead the next person.
//  4. The three `@AppStorage` toggles write the very same key as the sub-pages, not a second set of state: screen protection, link de-tracking,
//     call forced relay. `@AppStorage` follows UserDefaults changes on its own, so the two sides are always in sync.
//
//  ⚠️ Xcode project integration: this file must be dragged into the POPOPX (iOS) target by hand -- the iron rule forbids scripts from changing project.pbxproj.
//

import SwiftUI
import UIKit
import StoreKit
import POPOPXChat

// MARK: - Root page

@MainActor
struct PopopxSettingsView: View {
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.dismiss) private var dismiss
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @EnvironmentObject private var chatModel: ChatModel

    /// The host stack's path. Used only for the deterministic push of the 'Relays and servers' hop; see decision 3 in the file header.
    @Environment(PopopxSettingsNavTrack.self) private var settingsTrack

    /// `MigrateFromDevice` reports the migration's progress back to this page through it and covers the whole screen (old SettingsView.swift:312/318).
    @State private var showProgress: Bool = false

    var versionText: String? = appVersion

    /// After device round 6 II.2 this tree keeps only the call toggle: the screen-blur and de-tracking toggles, together with that 'Privacy and security' card,
    /// were merged into the 'Me' tab's privacy and security defence (`securityEntries` in `PopopxMeView.swift`; the two keys themselves are unchanged).
    /// The same batch of keys as CallSettings.swift:15/31.
    @AppStorage(DEFAULT_WEBRTC_POLICY_RELAY) private var webrtcPolicyRelay = false // matches the registered default in SettingsView.swift:111

    /// Externally only two forms are recognised: `PopopxSettingsView()` and `PopopxSettingsView(versionText:)`.
    /// The explicit init is written so that the `@State`/wrapped properties can stay private.
    init(versionText: String? = appVersion) {
        self.versionText = versionText
    }

    var body: some View {
        ZStack {
            settingsTree
            if showProgress {
                progressOverlay
            }
        }
        .background(PopopxPalette.base)
        .navigationTitle(Copy.pageTitle)
        .toolbarBackground(PopopxMaterial.bar, for: .navigationBar)
    }

    private var settingsTree: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: PopopxMetrics.spaceL) {
                headerCard
                appearanceCard
                callsAndNtfsCard
                localAICard
                networkCard
                dataCard

                PopopxMediaCompressionSettingsSection()
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.top, PopopxMetrics.spaceS)
            .padding(.bottom, PopopxMetrics.space2XL)
        }
    }

    // MARK: Top: version and the two-colour language

    private var headerCard: some View {
        PopopxSectionCard {
            HStack(alignment: .center, spacing: PopopxMetrics.spaceS) {
                // the wordmark has separate light and dark image sets, and this row is the only place in the whole page that must read colorScheme;
                // a resizable image must be given a frame upper bound, or it will stretch the entire card open.
                Image(PopopxBrandAsset.wordmark(for: colorScheme))
                    .resizable()
                    .interpolation(.high)
                    .scaledToFit()
                    .frame(
                        maxWidth: PopopxMetrics.space2XL * 3,
                        maxHeight: PopopxMetrics.spaceL,
                        alignment: .leading
                    )
                    .accessibilityHidden(true)
                Spacer(minLength: PopopxMetrics.spaceXS)
                Text(verbatim: "v\(versionText ?? "?") (\(appBuild ?? "?"))")
                    .font(PopopxType.metric)
                    .foregroundStyle(PopopxPalette.labelSecondary)
            }
            .frame(maxWidth: .infinity, alignment: .leading)

            PopopxSettingsDivider()

            VStack(alignment: .leading, spacing: PopopxMetrics.spaceXS) {
                legendChip(
                    systemImage: "lock.shield.fill",
                    title: Copy.legendOnline,
                    fill: PopopxPalette.brand,
                    ink: PopopxPalette.onBrand
                )
                legendChip(
                    systemImage: "antenna.radiowaves.left.and.right",
                    title: Copy.legendMesh,
                    fill: PopopxPalette.mesh,
                    ink: PopopxPalette.onMesh
                )
                Text(Copy.legendNote)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func legendChip(systemImage: String, title: String, fill: Color, ink: Color) -> some View {
        HStack(spacing: PopopxMetrics.space2XS) {
            Image(systemName: systemImage)
                .font(PopopxType.microTag)
                .imageScale(.medium)
                .foregroundStyle(ink)
                .frame(width: PopopxMetrics.spaceL, height: PopopxMetrics.spaceL)
                .background(fill, in: .rect(cornerRadius: PopopxMetrics.radiusChip))
                .accessibilityHidden(true)
            Text(title)
                .font(PopopxType.meta)
                .foregroundStyle(PopopxPalette.label)
            Spacer(minLength: PopopxMetrics.spaceXS)
        }
    }

    // MARK: Appearance and language

    /// Device round 6 II.1: this group was raised whole to the 'Me' tab's frequent group in 2026-11 and now comes back down to the settings tree, in the position
    /// right after the top card -- which is where it was to begin with. The destination, `ThemedBackground`, the availability gate (`AppearanceSettings`
    /// still requiring a running session) and the row-end reading are copied verbatim; `PopopxSettingsValues.themeName`/`languageName`
    /// those two readings are back in the same file as their provider, so there is one fewer cross-file reference.
    private var appearanceCard: some View {
        PopopxSectionCard(PopopxGeneralCopy.groupAppearance) {
            PopopxSettingsRowLink(
                PopopxGeneralCopy.appearanceRow,
                value: PopopxSettingsValues.themeName,
                systemImage: "sun.max",
                enabled: chatModel.chatRunning == true,
                hint: PopopxGeneralCopy.openHint
            ) {
                AppearanceSettings()
                    .navigationTitle(PopopxGeneralCopy.appearanceRow)
                    .modifier(ThemedBackground(grouped: true))
            }
            PopopxSettingsDivider()
            // the language page needs no running session: it opens this app's page inside the system settings, so this row neither gates nor disables.
            PopopxSettingsRowLink(
                PopopxGeneralCopy.languageRow,
                systemImage: "character.bubble",
                hint: PopopxGeneralCopy.openHint
            ) {
                PopopxDisplayLanguageView()
                    .navigationTitle(PopopxGeneralCopy.languageRow)
            }
        }
    }

    // MARK: Notifications and calls

    private var callsAndNtfsCard: some View {
        PopopxSectionCard(Copy.groupCalls) {
            // device round 6 II.1: the profile's chat preferences come back down here from the 'Me' tab's frequent group, right next to the two things they govern
            // -- notifications and calls. The destination and the three entries are as before, given verbatim per the existing mount point at `ChatListView.swift:100-103`.
            if let user = chatModel.currentUser {
                PopopxSettingsRowLink(
                    PopopxGeneralCopy.chatPreferences,
                    value: user.showNtfs ? PopopxGeneralCopy.notifyOn : PopopxGeneralCopy.notifyOff,
                    systemImage: "slider.horizontal.3",
                    hint: PopopxGeneralCopy.openHint
                ) {
                    PreferencesView(
                        profile: user.profile,
                        preferences: user.fullPreferences,
                        currentPreferences: user.fullPreferences
                    )
                    .navigationTitle(PopopxGeneralCopy.chatPreferences)
                    .modifier(ThemedBackground(grouped: true))
                }
                PopopxSettingsDivider()
            }
            PopopxSettingsRowLink(
                Copy.notificationsRow,
                value: notificationValue,
                systemImage: notificationIcon,
                enabled: chatModel.chatRunning == true
            ) {
                NotificationsView()
                    .navigationTitle(Copy.notificationsRow)
            }
            PopopxSettingsDivider()
            PopopxSettingsRowLink(
                Copy.callsRow,
                systemImage: "video",
                enabled: chatModel.chatRunning == true
            ) {
                CallSettings()
                    .navigationTitle(Copy.callsRow)
            }
            PopopxSettingsDivider()
            PopopxToggleRow(
                Copy.relayCallsRow,
                note: webrtcPolicyRelay ? Copy.relayCallsNoteOn : Copy.relayCallsNoteOff,
                systemImage: "network",
                tint: .neutral,
                isOn: $webrtcPolicyRelay
            )
        }
    }

    /// The notification mode comes from `chatModel.notificationMode` (ChatModel.swift:435), covering all three cases.
    private var notificationValue: String {
        switch chatModel.notificationMode {
        case .off: return Copy.ntfsOff
        case .periodic: return Copy.ntfsPeriodic
        case .instant: return Copy.ntfsInstant
        }
    }

    /// The icon changes with the mode, but no second colour scheme is introduced: the old page's three system yellow/green spots (SettingsView.swift:606-610)
    /// are not tokens, so here they fall back to the neutral colour uniformly.
    private var notificationIcon: String {
        switch chatModel.notificationMode {
        case .off: return "bell.slash"
        case .periodic: return "timer"
        case .instant: return "bolt.fill"
        }
    }

    // MARK: Local AI

    /// 「设置 → 端侧 AI 引擎」: the same page the Discover shelf mounts through
    /// `PopopxLocalAIEnginesEntry`, and the full Auto-Reply settings sit one level further in.
    private var localAICard: some View {
        PopopxSectionCard {
            PopopxSettingsRowLink(
                NSLocalizedString("Local AI engines", comment: "settings tree"),
                systemImage: "cpu"
            ) {
                PopopxLocalAIEnginesView()
                    .navigationTitle(NSLocalizedString("Local AI engines", comment: "settings tree"))
                    .modifier(ThemedBackground(grouped: true))
            }
        }
    }

    // MARK: Network and advanced

    /// UX streamline round: this card is deliberately one row again. The three rows of device round 8
    /// (relays / advanced network settings / connection reading) plus the WebRTC ICE page moved one level
    /// down into `PopopxNetworkAdvancedView`, so the Settings home keeps only the entries people touch
    /// often, and this card's footnote fits on a single plain-language line.
    private var networkCard: some View {
        PopopxSectionCard {
            PopopxSettingsRowLink(
                PopopxNetworkAdvancedCopy.title,
                note: PopopxNetworkAdvancedCopy.footnote,
                systemImage: "network",
                tint: .brand
            ) {
                PopopxNetworkAdvancedView()
            }
        }
    }

    // MARK: Data and migration

    private var dataCard: some View {
        PopopxSectionCard(Copy.groupData, footnote: Copy.dataFootnote) {
            PopopxSettingsRowLink(
                Copy.chatDataRow,
                systemImage: chatModel.chatDbEncrypted == false ? "exclamationmark.triangle.fill" : "internaldrive",
                tint: chatModel.chatDbEncrypted == false ? .danger : .neutral
            ) {
                DatabaseView(dismissSettingsSheet: dismiss, chatItemTTL: chatModel.chatItemTTL)
                    .navigationTitle(Copy.chatDataRow)
            }
            PopopxSettingsDivider()
            PopopxSettingsRowLink(
                Copy.migrateRow,
                note: showProgress ? Copy.migrateRunning : nil,
                systemImage: "tray.and.arrow.up"
            ) {
                MigrateFromDevice(showProgressOnSettings: $showProgress)
                    .navigationTitle(Copy.migrateRow)
                    .navigationBarTitleDisplayMode(.inline)
            }
            PopopxSettingsDivider()
            PopopxSettingsRowLink(
                Copy.linkedDevicesRow,
                systemImage: "laptopcomputer.and.iphone"
            ) {
                PopopxLinkedDevicesView()
                    .navigationTitle(Copy.linkedDevicesRow)
                    .navigationBarTitleDisplayMode(.inline)
            }
        }
    }

    // MARK: Migration progress overlay

    private var progressOverlay: some View {
        ZStack {
            PopopxPalette.base
                .opacity(0.72)
            ProgressView()
                .controlSize(.large)
                .tint(PopopxPalette.brand)
                .padding(PopopxMetrics.spaceL)
                .background(PopopxPalette.cardHigh, in: .rect(cornerRadius: PopopxMetrics.radiusCard))
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: Copy.migrateRunning))
    }
}

// MARK: - The two shared row-end readings

/// The 'Me' tab's frequent group and this page both have to write the same true value at the row end, so only this one reading is kept, not two sets of state.
/// The words themselves still come from this file's `Copy`: those are phrasings already in the settings tree, and read from another page they are still the same sentence,
/// so the same thing never ends up written two different ways in two places.
enum PopopxSettingsValues {
    /// The row end writes exactly the true value inside `currentThemeDefault` (that `StringDefault` in old SettingsView.swift:239),
    /// not some boolean that one page memorised.
    @MainActor static var themeName: String {
        switch currentThemeDefault.get() {
        case DefaultTheme.SYSTEM_THEME_NAME: return Copy.themeSystem
        case DefaultTheme.LIGHT.themeName: return Copy.themeLight
        case DefaultTheme.DARK.themeName: return Copy.themeDark
        case DefaultTheme.POPOPX.themeName: return Copy.themePopopx
        case DefaultTheme.BLACK.themeName: return Copy.themeBlack
        default: return Copy.themeCustom
        }
    }

    /// Which language this app currently uses. The derivation is verbatim the same as `AppearanceSettings`' original line
    /// (the first localization the system chose for this app + its readable language name), but here it is computed on its own
    /// instead of reading that page's private computed property.
    @MainActor static var languageName: String {
        let lang = Bundle.main.preferredLocalizations.first ?? "en"
        return Locale.current.localizedString(forIdentifier: lang)?.localizedCapitalized ?? lang
    }
}

// MARK: - Row

/// The content body of a row: it is not a Button; the link and the button each decide who owns the tap.
@MainActor
struct PopopxSettingsRowLabel: View {
    let title: String
    var value: String?
    var note: String?
    var systemImage: String?
    var assetImage: String?
    var tint: PopopxIconTint = .neutral
    var showsChevron: Bool = true

    var body: some View {
        HStack(spacing: PopopxMetrics.spaceS) {
            artwork
            VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
                Text(title)
                    .font(PopopxType.sectionHeader)
                    .foregroundStyle(PopopxPalette.label)
                    .fixedSize(horizontal: false, vertical: true)
                if let note {
                    Text(note)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            Spacer(minLength: PopopxMetrics.spaceXS)
            if let value {
                Text(value)
                    .font(PopopxType.meta)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .multilineTextAlignment(.trailing)
                    .lineLimit(2)
            }
            if showsChevron {
                Image(systemName: "chevron.right")
                    .font(PopopxType.microTag)
                    .imageScale(.medium)
                    .foregroundStyle(PopopxPalette.labelHint)
                    .accessibilityHidden(true)
            }
        }
    }

    /// The two shapes share one `spaceXL` frame (PopopxTheme.swift:162) and are the same size as the atom library's
    /// `PopopxIconBadge` (PopopxControls.swift:315-327): changing the icon does not make the row height jump.
    @ViewBuilder private var artwork: some View {
        if let assetImage {
            Image(assetImage)
                .resizable()
                .interpolation(.high)
                .scaledToFit()
                .frame(width: PopopxMetrics.spaceL, height: PopopxMetrics.spaceL)
                .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
                .background(PopopxPalette.separator, in: .rect(cornerRadius: PopopxMetrics.radiusChip))
                .accessibilityHidden(true)
        } else if let systemImage {
            Image(systemName: systemImage)
                .font(PopopxType.microTag)
                .imageScale(.medium)
                .foregroundStyle(tint.ink)
                .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
                .background(tint.fill, in: .rect(cornerRadius: PopopxMetrics.radiusChip))
                .accessibilityHidden(true)
        }
    }
}

/// Pushes an existing page.
@MainActor
private struct PopopxSettingsRowLink<Destination: View>: View {
    private let label: PopopxSettingsRowLabel
    private let enabled: Bool
    private let hint: String
    private let destination: () -> Destination

    /// `hint` is the VoiceOver line "Open": the settings tree keeps using this file's Chinese constants, while the upgraded
    /// `PopopxHelpView` goes by Keys, so it comes from the caller rather than this place deciding the wording for both pages.
    init(
        _ title: String,
        value: String? = nil,
        note: String? = nil,
        systemImage: String?,
        assetImage: String? = nil,
        tint: PopopxIconTint = .neutral,
        enabled: Bool = true,
        hint: String = Copy.openHint,
        @ViewBuilder destination: @escaping () -> Destination
    ) {
        self.label = PopopxSettingsRowLabel(
            title: title,
            value: value,
            note: note,
            systemImage: systemImage,
            assetImage: assetImage,
            tint: tint
        )
        self.enabled = enabled
        self.hint = hint
        self.destination = destination
    }

    var body: some View {
        NavigationLink {
            destination()
        } label: {
            label
                .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget, alignment: .leading)
                .contentShape(Rectangle())
        }
        .buttonStyle(PopopxPressButtonStyle())
        .accessibilityHint(Text(verbatim: hint))
        .disabled(!enabled)
        .opacity(enabled ? 1 : 0.45)
    }
}

/// A row that does not navigate and only does something (rating, open-source address, contacting the team, presenting a document).
/// It has no `hint` parameter: this row does not navigate in the first place, and `note` makes the destination clear by itself.
@MainActor
private struct PopopxSettingsActionButton: View {
    private let label: PopopxSettingsRowLabel
    private let enabled: Bool
    private let action: () -> Void

    init(
        _ title: String,
        value: String? = nil,
        note: String? = nil,
        systemImage: String,
        tint: PopopxIconTint = .neutral,
        enabled: Bool = true,
        action: @escaping () -> Void
    ) {
        self.label = PopopxSettingsRowLabel(
            title: title,
            value: value,
            note: note,
            systemImage: systemImage,
            tint: tint,
            showsChevron: false
        )
        self.enabled = enabled
        self.action = action
    }

    var body: some View {
        Button(action: action) {
            label
                .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget, alignment: .leading)
                .contentShape(Rectangle())
        }
        .buttonStyle(PopopxPressButtonStyle())
        .disabled(!enabled)
        .opacity(enabled ? 1 : 0.45)
    }
}

/// A read-only row: no navigation, no button; the row end writes one true reading plus a status dot.
/// What brought it out this round is 'Network connection' -- that row was never an entry in `NetworkAndServers` but a stretch of reading
/// (type + online dot), and raising it here does not invent a destination that does not exist for it.
/// The whole row composes into a single VoiceOver element: the reading and the state go to `accessibilityValue` and to the title, not into a pile of fragments.
@MainActor
private struct PopopxNetworkStatusRow: View {
    let type: UserNetworkType
    let online: Bool

    var body: some View {
        HStack(spacing: PopopxMetrics.spaceS) {
            Image(systemName: symbol)
                .font(PopopxType.microTag)
                .imageScale(.medium)
                .foregroundStyle(PopopxIconTint.neutral.ink)
                .frame(width: PopopxMetrics.spaceXL, height: PopopxMetrics.spaceXL)
                .background(PopopxIconTint.neutral.fill, in: .rect(cornerRadius: PopopxMetrics.radiusChip))
                .accessibilityHidden(true)
            Text(PopopxNetworkCopy.connectionRow)
                .font(PopopxType.sectionHeader)
                .foregroundStyle(PopopxPalette.label)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: PopopxMetrics.spaceXS)
            Text(type.text)
                .font(PopopxType.meta)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .multilineTextAlignment(.trailing)
                .lineLimit(2)
            Circle()
                .fill(online ? PopopxIconTint.success.fill : PopopxIconTint.danger.fill)
                .frame(width: PopopxMetrics.spaceXS, height: PopopxMetrics.spaceXS)
                .accessibilityHidden(true)
        }
        .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget, alignment: .leading)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(PopopxNetworkCopy.connectionRow))
        .accessibilityValue(
            Text(type.text)
                + Text(verbatim: " · ")
                + Text(verbatim: online ? PopopxNetworkCopy.online : PopopxNetworkCopy.offline)
        )
    }

    /// The icon changes with the real link type: that type comes from the interface determination in `NetworkObserver.swift:44`,
    /// and so does the status dot -- no second "is there a network" calculation here.
    private var symbol: String {
        switch type {
        case .wifi: "wifi"
        case .cellular: "antenna.radiowaves.left.and.right"
        case .ethernet: "cable.connector"
        case .other: "network"
        case .none: "wifi.slash"
        }
    }
}

// MARK: - Network and advanced (secondary page)

/// The low-frequency network controls that left the Settings home this round: relays, WebRTC ICE
/// servers, the advanced network page and the read-only connection reading. It is pushed through
/// the same `NavigationStack` the settings sheet already lives in, so Back is the system one.
///
/// The relays row keeps the plain-Button + `settingsTrack.path.append` mechanism (decision 3 in the
/// file header): `NavigationLink(value:)` on a real device only redraws the page it is on.
/// Availability follows the original pages: all three write network configuration and disable when
/// no session is running (same rule as the settings root's call card).
@MainActor
struct PopopxNetworkAdvancedView: View {
    @Environment(PopopxSettingsNavTrack.self) private var settingsTrack
    @EnvironmentObject private var chatModel: ChatModel

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceL) {
                PopopxSectionCard {
                    Button {
                        settingsTrack.path.append(ServersDestination.networkAndServers)
                    } label: {
                        PopopxSettingsRowLabel(
                            title: Copy.serversRow,
                            systemImage: "externaldrive.connected.to.line.below",
                            tint: .brand
                        )
                        .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget, alignment: .leading)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(PopopxPressButtonStyle())
                    .accessibilityHint(Text(verbatim: Copy.openHint))
                    .disabled(chatModel.chatRunning != true)
                    .opacity(chatModel.chatRunning == true ? 1 : 0.45)
                    PopopxSettingsDivider()
                    PopopxSettingsRowLink(
                        PopopxNetworkAdvancedCopy.iceRow,
                        systemImage: "phone.connection",
                        tint: .brand,
                        enabled: chatModel.chatRunning == true,
                        hint: PopopxGeneralCopy.openHint
                    ) {
                        RTCServers()
                            .navigationTitle(PopopxNetworkAdvancedCopy.iceTitle)
                            .modifier(ThemedBackground(grouped: true))
                    }
                    PopopxSettingsDivider()
                    PopopxSettingsRowLink(
                        PopopxNetworkCopy.advancedRow,
                        systemImage: "wrench.and.screwdriver",
                        tint: .brand,
                        enabled: chatModel.chatRunning == true,
                        hint: PopopxGeneralCopy.openHint
                    ) {
                        AdvancedNetworkSettings()
                            .navigationTitle(PopopxNetworkCopy.advancedTitle)
                            .modifier(ThemedBackground(grouped: true))
                    }
                    PopopxSettingsDivider()
                    PopopxNetworkStatusRow(
                        type: chatModel.networkInfo.networkType,
                        online: chatModel.networkInfo.online
                    )
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.top, PopopxMetrics.spaceS)
            .padding(.bottom, PopopxMetrics.space2XL)
        }
        .background(PopopxPalette.base)
        .navigationTitle(PopopxNetworkAdvancedCopy.title)
        .toolbarBackground(PopopxMaterial.bar, for: .navigationBar)
    }
}

/// The divider inside a card: a hairline `PopopxMetrics.divider` high, with `spaceXS` left above and below.
/// Internal (not private) so other settings-style pages —「已关联设备」in `PopopxDeviceSyncViews` — draw the
/// same hairline instead of copying its metrics.
struct PopopxSettingsDivider: View {
    var body: some View {
        Rectangle()
            .fill(PopopxPalette.separator)
            .frame(height: PopopxMetrics.divider)
            .padding(.vertical, PopopxMetrics.spaceXS)
    }
}

// MARK: - Help and about (III.4: upgraded from a card in the settings tree into a real page)

/// The three destinations of the original helpCard are moved over exactly as they were, plus two more rows for the open-source address and the privacy policy.
/// The page is entered only from the 'Me' tab's frequent group and the settings tree no longer holds a second copy -- this page carries no `navigationTitle` of its own,
/// the title is given by the row that pushes it, which avoids writing the same wording in two places.
@MainActor
struct PopopxHelpView: View {
    @EnvironmentObject private var chatModel: ChatModel
    @Environment(\.dismiss) private var dismiss

    @State private var toast = PopopxToastModel()
    /// The switch for the full privacy policy. Its type, Sheet, body text and onboarding screen 4 are verbatim the same one: `PopopxLegalDocumentSheet`
    /// is an offline built-in document; no web page is loaded here and no second copy of the body text is made.
    @State private var document: PopopxLegalDocumentSheet.Document?
    /// Which of the two App Store guideline 1.2 sheets is open. One item covers both, so the page
    /// never runs two boolean `.sheet`s that could race each other.
    @State private var helpSheet: PopopxHelpSheet?

    /// The repository address is a fact, not copy: this string enters no translation, and both places use the same constant.
    private static let repositoryURLString = "https://github.com/popopx-chat/popopx-chat"
    private static let repositoryURL = URL(string: PopopxHelpView.repositoryURLString)!

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: PopopxMetrics.spaceL) {
                PopopxSectionCard {
                    PopopxSettingsRowLink(
                        PopopxHelpCopy.aboutRow,
                        systemImage: "info.circle",
                        hint: PopopxHelpCopy.openHint
                    ) {
                        POPOPXInfo(onboarding: false)
                            .navigationBarTitle(PopopxHelpCopy.aboutRow, displayMode: .inline)
                    }
                    PopopxSettingsDivider()
                    // A read-only reading, not an entry: the installed version is a fact this page can
                    // state in place, and pushing `VersionView` only to repeat it added a chevron and a
                    // page whose only content was this same line. No NavigationLink, no openURL.
                    PopopxSettingsRowLabel(
                        title: PopopxHelpCopy.versionRow,
                        value: appVersion.map { "v\($0)" },
                        systemImage: "number",
                        showsChevron: false
                    )
                    .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget, alignment: .leading)
                    PopopxSettingsDivider()
                    // 'How to use' and 'Recently updated' were deleted as rows on 2026-11-20: what the former pushes, `ChatHelp`, and what the latter pushes,
                    // `WhatsNewView`, are both still mounted on the old track (the message tab and the first-launch flow); this copy in the settings tree was a second entry,
                    // saying the same thing but with one level less context than the original page. The about/version/rate rows stay.
                    // Ruling 4: the 'Ask a question and make a suggestion' entry is hidden for now (popopxTeamURL currently points at the upstream default relay, not a POPOPX-owned server).
                    // It will be reopened once the official popopx channel is connected. The askTeam() function is kept; the button is commented out.
                    // PopopxSettingsActionButton(
                    //     Copy.askTeamRow,
                    //     note: Copy.askTeamNote,
                    //     systemImage: "envelope",
                    //     enabled: chatModel.chatRunning == true
                    // ) {
                    //     askTeam()
                    // }
                    // PopopxSettingsDivider()
                    PopopxSettingsActionButton(
                        PopopxHelpCopy.rateRow,
                        note: PopopxHelpCopy.rateNote,
                        systemImage: "star"
                    ) {
                        requestReview()
                    }
                    PopopxSettingsDivider()
                    repositoryRow
                    PopopxSettingsDivider()
                    // Guideline 1.2 asks for support and a complaints route inside the app, at the same level
                    // as the source code and privacy rows: both open native sheets, so neither draws a chevron.
                    PopopxSettingsActionButton(
                        PopopxHelpCopy.supportRow,
                        note: PopopxHelpCopy.supportNote,
                        systemImage: "questionmark.bubble"
                    ) {
                        PopopxHaptics.selection()
                        helpSheet = .support
                    }
                    PopopxSettingsDivider()
                    PopopxSettingsActionButton(
                        PopopxHelpCopy.appealsRow,
                        note: PopopxHelpCopy.appealsNote,
                        systemImage: "exclamationmark.bubble"
                    ) {
                        PopopxHaptics.selection()
                        helpSheet = .appeals
                    }
                    PopopxSettingsDivider()
                    // The privacy policy is a document, not a page, so this row draws no chevron: opening it shows a Sheet.
                    PopopxSettingsActionButton(
                        PopopxOnboardingCopy.privacyPolicy,
                        note: PopopxHelpCopy.privacyNote,
                        systemImage: "doc.text.fill"
                    ) {
                        PopopxHaptics.selection()
                        document = .privacy
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.top, PopopxMetrics.spaceS)
            .padding(.bottom, PopopxMetrics.space2XL)
        }
        .background(PopopxPalette.base)
        .toolbarBackground(PopopxMaterial.bar, for: .navigationBar)
        .sheet(item: $document) { doc in
            PopopxLegalDocumentSheet(document: doc)
                .presentationDetents([.medium, .large])
        }
        .sheet(item: $helpSheet) { sheet in
            switch sheet {
            case .support:
                PopopxHelpSupportSheet()
                    .presentationDetents([.medium, .large])
            case .appeals:
                PopopxHelpAppealsSheet()
                    .presentationDetents([.large])
            }
        }
        .popopxToast(toast)
    }

    /// Open-source address: the whole row opens the system browser, and a copy key at the right end puts that same address string on the clipboard with a one-line receipt.
    /// The two actions are side-by-side siblings rather than hidden gestures (long-press/swipe gestures carry no hint at all in this family of rows).
    /// The slot at the row end is the address itself; the value of `PopopxSettingsRowLabel` takes at most two lines, so in a narrow language it may
    /// get truncated, and the copy key backs up the full value -- even if you cannot read it all, you can still take it.
    private var repositoryRow: some View {
        HStack(spacing: PopopxMetrics.space2XS) {
            Button(action: openRepository) {
                PopopxSettingsRowLabel(
                    title: PopopxHelpCopy.repositoryRow,
                    value: Self.repositoryURLString,
                    systemImage: "chevron.left.forwardslash.chevron.right",
                    showsChevron: false
                )
                .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget, alignment: .leading)
                .contentShape(Rectangle())
            }
            .buttonStyle(PopopxPressButtonStyle())
            .accessibilityHint(Text(verbatim: PopopxHelpCopy.openInBrowserHint))

            Button(action: copyRepository) {
                Image(systemName: "doc.on.doc")
                    .font(PopopxType.microTag)
                    .imageScale(.medium)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .frame(width: PopopxMetrics.minHitTarget, height: PopopxMetrics.minHitTarget)
                    .contentShape(Rectangle())
            }
            .buttonStyle(PopopxPressButtonStyle())
            .accessibilityLabel(Text(verbatim: PopopxHelpCopy.copyAddress))
        }
    }

    /// External links are the system browser's business (same convention as `UIApplication.shared.open` in PopopxCabinView.swift:2318 and
    /// `UIApplication.shared.open` in PopopxLocationPickerSheet.swift:763).
    private func openRepository() {
        PopopxHaptics.impact(.light)
        UIApplication.shared.open(Self.repositoryURL)
    }

    private func copyRepository() {
        UIPasteboard.general.string = Self.repositoryURLString
        PopopxHaptics.impact(.light)
        toast.show(PopopxHelpCopy.copiedAddress, kind: .success)
    }

    /// The rating is submitted by the system dialog; if no windowScene can be obtained it exits quietly instead of presenting a second hand-made sheet.
    /// This does not read `@EnvironmentObject var sceneDelegate` (the way old SettingsView.swift:309 and the HEAD line did):
    /// nowhere in the whole app is `SceneDelegate` injected into the environment (the only `.environmentObject(SceneDelegate())`
    /// is in this file's preview), and an unreadable environment object means a crash -- so the risk this row carried for a long time is not moved over with this page.
    /// It reads the existing static window handle instead (same convention as ThemeManager.swift:130-144 and POPOPXApp.swift:162).
    private func requestReview() {
        guard let scene = SceneDelegate.windowStatic?.windowScene else { return }
        SKStoreReviewController.requestReview(in: scene)
    }

    /// The team contact is the app's own link: a foreground `UIApplication.open` gets dropped by the system, so it still goes through the in-app connection flow
    /// (same convention as old SettingsView.swift:516-523; `popopxTeamURL` is at SettingsView.swift:23).
    /// It moved here along with the parked row above; this page is pushed onto the stack, so `dismiss()` now pops this page.
    private func askTeam() {
        guard let url = PopopxOfficialLinks.teamURL else {
            PopopxOfficialLinks.showUnavailableAlert()
            return
        }
        dismiss()
        DispatchQueue.main.async {
            chatModel.appOpenUrl = url
        }
    }
}

// MARK: - Support and appeals (App Store guideline 1.2: reachable inside the app)

/// The two sheets the help page can present. One enum rather than two booleans: the page has a
/// single `.sheet(item:)`, so a rapid tap cannot queue two presentations.
private enum PopopxHelpSheet: String, Identifiable {
    case support
    case appeals

    var id: String { rawValue }
}

/// Support: answers first, then the website and one address. Nothing loads a web view inside the
/// app; the site opens in the system browser, the same convention as the source-code row above.
struct PopopxHelpSupportSheet: View {
    @Environment(\.dismiss) private var dismiss

    @State private var toast = PopopxToastModel()

    private static let siteURL = URL(string: "https://popopx.chat")!
    private static let address = "chat@popopx.chat"

    var body: some View {
        PopopxSheetContainer(PopopxHelpSupportCopy.title, subtitle: PopopxHelpSupportCopy.subtitle) {
            ScrollView {
                VStack(alignment: .leading, spacing: PopopxMetrics.spaceM) {
                    PopopxSectionCard(PopopxHelpSupportCopy.questionsTitle) {
                        VStack(alignment: .leading, spacing: PopopxMetrics.spaceM) {
                            question(PopopxHelpSupportCopy.q1, PopopxHelpSupportCopy.a1)
                            question(PopopxHelpSupportCopy.q2, PopopxHelpSupportCopy.a2)
                            question(PopopxHelpSupportCopy.q3, PopopxHelpSupportCopy.a3)
                        }
                    }
                    PopopxSectionCard(PopopxHelpSupportCopy.writeTitle) {
                        VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                            Text(verbatim: Self.address)
                                .font(PopopxType.emphasis)
                                .foregroundStyle(PopopxPalette.brand)
                                .textSelection(.enabled)
                            PopopxButton(PopopxHelpSupportCopy.copyAddress, systemImage: "doc.on.doc", role: .secondary) {
                                copyAddress()
                            }
                            PopopxButton(PopopxHelpSupportCopy.openSite, systemImage: "safari", role: .secondary) {
                                openSite()
                            }
                        }
                    }
                }
                .padding(.bottom, PopopxMetrics.spaceL)
            }
        } footer: {
            PopopxButton(PopopxHelpSupportCopy.close, role: .ghost) { dismiss() }
                .padding(PopopxMetrics.spaceM)
        }
        .popopxToast(toast)
    }

    private func question(_ title: String, _ answer: String) -> some View {
        VStack(alignment: .leading, spacing: PopopxMetrics.space2XS) {
            Text(title)
                .font(PopopxType.emphasis)
                .foregroundStyle(PopopxPalette.label)
                .fixedSize(horizontal: false, vertical: true)
            Text(answer)
                .font(PopopxType.caption)
                .foregroundStyle(PopopxPalette.labelSecondary)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    private func copyAddress() {
        UIPasteboard.general.string = Self.address
        PopopxHaptics.impact(.light)
        toast.show(PopopxHelpSupportCopy.copiedAddress, kind: .success)
    }

    private func openSite() {
        PopopxHaptics.impact(.light)
        UIApplication.shared.open(Self.siteURL)
    }
}

/// The four request kinds, in page order. The English titles are the Keys.
private enum PopopxAppealKind: String, CaseIterable, Identifiable {
    case content, restriction, abuse, privacy

    var id: String { rawValue }

    var title: String {
        switch self {
        case .content: PopopxHelpAppealsCopy.typeContent
        case .restriction: PopopxHelpAppealsCopy.typeRestriction
        case .abuse: PopopxHelpAppealsCopy.typeAbuse
        case .privacy: PopopxHelpAppealsCopy.typePrivacy
        }
    }
}

/// Appeals & complaints, guideline 1.2's structured complaints route. The ticket reference is
/// minted on this device (date + random suffix) because there is no central account to mint one;
/// the submit step sends the reference, category and details to the official support bot over the
/// encrypted chat, after an explicit confirmation. Email stays as the fallback route, and the
/// receipt says plainly what will happen.
struct PopopxHelpAppealsSheet: View {
    @Environment(\.dismiss) private var dismiss

    @State private var toast = PopopxToastModel()
    @State private var kind: PopopxAppealKind?
    @State private var details = ""
    @State private var reference = ""
    @State private var ticket: String?
    @State private var delivery: TicketDelivery = .idle
    @State private var confirmation = PopopxExplicitConfirmation<PopopxAppealKind>()

    private enum TicketDelivery: Equatable {
        case idle, sending, sent, failed
    }

    /// One inbox for both sheets, as ruled on 2026-12-01: the second address is gone, so a
    /// complaint and a support question queue the same way and the receipt names one target.
    private static let address = "chat@popopx.chat"

    private var canSubmit: Bool {
        kind != nil && !details.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    var body: some View {
        PopopxSheetContainer(PopopxHelpAppealsCopy.title, subtitle: PopopxHelpAppealsCopy.subtitle) {
            ScrollView {
                VStack(alignment: .leading, spacing: PopopxMetrics.spaceM) {
                    if let ticket {
                        receiptCard(ticket)
                    } else {
                        kindCard
                        detailsCard
                        referenceCard
                        Text(PopopxHelpAppealsCopy.localNote)
                            .font(PopopxType.caption)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    Text(PopopxHelpAppealsCopy.followUpNote)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                .padding(.bottom, PopopxMetrics.spaceL)
            }
        } footer: {
            footer
        }
        .popopxToast(toast)
        .alert(
            PopopxHelpAppealsCopy.confirmTitle,
            isPresented: Binding(
                get: { confirmation.isPresented },
                set: { if !$0 { confirmation.cancel() } }
            )
        ) {
            Button(NSLocalizedString("Send", comment: "appeals confirmation: reuses the existing all-catalog term")) {
                confirmation.confirm { _ in
                    Task { await submitAppeal() }
                }
            }
            Button(NSLocalizedString("Cancel", comment: "appeals confirmation: reuses the existing all-catalog term"), role: .cancel) {
                confirmation.cancel()
            }
        } message: {
            Text(PopopxHelpAppealsCopy.confirmMessage)
        }
    }

    private var kindCard: some View {
        PopopxSectionCard(PopopxHelpAppealsCopy.kindTitle) {
            VStack(spacing: PopopxMetrics.spaceXS) {
                ForEach(Array(PopopxAppealKind.allCases.enumerated()), id: \.element.id) { _, option in
                    PopopxRadioRow(option.title, selected: kind == option) {
                        PopopxHaptics.selection()
                        kind = option
                    }
                }
            }
        }
    }

    private var detailsCard: some View {
        PopopxSectionCard(PopopxHelpAppealsCopy.detailsTitle) {
            PopopxTextArea(
                PopopxHelpAppealsCopy.detailsTitle,
                prompt: PopopxHelpAppealsCopy.detailsPrompt,
                text: $details
            )
        }
    }

    private var referenceCard: some View {
        PopopxSectionCard(PopopxHelpAppealsCopy.referenceTitle) {
            PopopxTextField(
                PopopxHelpAppealsCopy.referenceTitle,
                prompt: PopopxHelpAppealsCopy.referencePrompt,
                text: $reference
            )
        }
    }

    private func receiptCard(_ ticket: String) -> some View {
        PopopxSectionCard {
            VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                HStack(alignment: .firstTextBaseline, spacing: PopopxMetrics.spaceXS) {
                    Image(systemName: "checkmark.seal")
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.successInk)
                    Text(String(format: PopopxHelpAppealsCopy.ticketCreatedFormat, ticket))
                        .font(PopopxType.emphasis)
                        .foregroundStyle(PopopxPalette.label)
                        .fixedSize(horizontal: false, vertical: true)
                }
                switch delivery {
                case .sending:
                    HStack(spacing: PopopxMetrics.spaceXS) {
                        ProgressView()
                        Text(PopopxHelpAppealsCopy.sendingNote)
                            .font(PopopxType.caption)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                case .sent:
                    Text(PopopxHelpAppealsCopy.sentNote(supportName))
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                case .failed:
                    Text(PopopxHelpAppealsCopy.deliveryFailedNote)
                        .font(PopopxType.caption)
                        .foregroundStyle(PopopxPalette.labelSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                case .idle:
                    EmptyView()
                }
                Text(PopopxHelpAppealsCopy.receiptNote)
                    .font(PopopxType.caption)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                Text(verbatim: Self.address)
                    .font(PopopxType.meta)
                    .foregroundStyle(PopopxPalette.labelSecondary)
                    .textSelection(.enabled)
            }
        }
    }

    /// The chat the appeal goes to, named as the user will see it in their list.
    private var supportName: String {
        PopopxReport.supportChatName() ?? "Official Support"
    }

    @ViewBuilder private var footer: some View {
        VStack(spacing: PopopxMetrics.spaceXS) {
            if ticket == nil {
                // The tap only opens the confirmation; the ticket is minted and sent only after
                // the user confirms, so nothing leaves the device before an explicit decision.
                PopopxButton(
                    PopopxHelpAppealsCopy.submit,
                    systemImage: "paperplane",
                    role: .primary,
                    isLoading: delivery == .sending
                ) {
                    if let kind { confirmation.request(kind) }
                }
                .disabled(!canSubmit)
            } else {
                if delivery == .sending {
                    PopopxButton(
                        PopopxHelpAppealsCopy.sendingNote,
                        systemImage: "paperplane",
                        role: .primary,
                        isLoading: true
                    ) {}
                } else {
                    PopopxButton(PopopxHelpAppealsCopy.copyAndEmail, systemImage: "envelope", role: .primary) {
                        copyAndEmail()
                    }
                }
                if delivery == .failed {
                    PopopxButton(PopopxHelpAppealsCopy.retrySend, systemImage: "arrow.2.circlepath", role: .secondary) {
                        await sendTicket()
                    }
                }
            }
            PopopxButton(PopopxHelpAppealsCopy.close, role: .ghost) { dismiss() }
        }
        .padding(PopopxMetrics.spaceM)
    }

    @MainActor private func submitAppeal() async {
        guard canSubmit, ticket == nil else { return }
        ticket = Self.makeTicket()
        PopopxHaptics.notice(.success)
        await sendTicket()
    }

    @MainActor private func sendTicket() async {
        guard let ticket, delivery != .sending else { return }
        delivery = .sending
        let ok = await PopopxReport.deliver(
            Self.wireMessage(ticket: ticket, kind: kind, details: details, reference: reference)
        )
        delivery = ok ? .sent : .failed
        if ok { PopopxHaptics.notice(.success) }
    }

    /// The operator side reads fixed English, independent of the device language, the same
    /// convention as the conversation report wire text.
    private static func wireMessage(ticket: String, kind: PopopxAppealKind?, details: String, reference: String) -> String {
        let trimmedRef = reference.trimmingCharacters(in: .whitespacesAndNewlines)
        return """
        POPOPX appeal ticket
        Ticket: \(ticket)
        Kind: \(wireKind(kind))
        Time: \(ISO8601DateFormatter().string(from: Date()))
        Reference: \(trimmedRef.isEmpty ? "None" : trimmedRef)
        Details: \(details.trimmingCharacters(in: .whitespacesAndNewlines))
        App: POPOPX \(appVersion ?? "unknown") (\(appBuild ?? "unknown"))
        """
    }

    private static func wireKind(_ kind: PopopxAppealKind?) -> String {
        switch kind {
        case .content: "Content or behaviour report"
        case .restriction: "Restriction appeal"
        case .abuse: "Service account abuse"
        case .privacy: "Privacy or security issue"
        case nil: "Unspecified"
        }
    }

    private static func makeTicket() -> String {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = "yyyyMMdd"
        // No 0/O/1/I: the reference is read aloud and retyped.
        let alphabet = Array("ABCDEFGHJKLMNPQRSTUVWXYZ23456789")
        let suffix = String((0..<6).compactMap { _ in alphabet.randomElement() })
        return "PX-\(formatter.string(from: Date()))-\(suffix)"
    }

    private func composeEmail() -> String {
        var lines = [
            "To: \(Self.address)",
            "Ticket: \(ticket ?? "-")",
            "Kind: \(kind?.title ?? "-")",
            "",
            details.trimmingCharacters(in: .whitespacesAndNewlines),
        ]
        let linked = reference.trimmingCharacters(in: .whitespacesAndNewlines)
        if !linked.isEmpty {
            lines.append("")
            lines.append("Reference: \(linked)")
        }
        return lines.joined(separator: "\n")
    }

    private func copyAndEmail() {
        guard let ticket else { return }
        UIPasteboard.general.string = composeEmail()
        PopopxHaptics.impact(.light)
        toast.show(PopopxHelpAppealsCopy.copiedTicket, kind: .success)
        let subject = "POPOPX \(ticket)".addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? "POPOPX"
        if let url = URL(string: "mailto:\(Self.address)?subject=\(subject)") {
            UIApplication.shared.open(url)
        }
    }
}

// MARK: - Display language (III.4: the only entry for the app's language)

/// iOS stores 'which language this one app uses' in the system settings; the app cannot change it itself and should not build its own language picker either.
/// So this page says only three things: which one is in use now, where to change it, and when it takes effect.
@MainActor
struct PopopxDisplayLanguageView: View {
    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: PopopxMetrics.spaceL) {
                PopopxSectionCard {
                    PopopxSettingsRowLabel(
                        title: PopopxLanguageCopy.currentRow,
                        value: PopopxSettingsValues.languageName,
                        systemImage: "character.bubble",
                        showsChevron: false
                    )
                    .frame(maxWidth: .infinity, minHeight: PopopxMetrics.minHitTarget, alignment: .leading)
                    PopopxSettingsDivider()
                    // rows and rows inside a card have 0 spacing between them (`PopopxSectionCard`'s convention); the three body sentences and that one
                    // button need breathing room, so they form their own VStack rather than being scattered through the card.
                    VStack(alignment: .leading, spacing: PopopxMetrics.spaceS) {
                        Text(PopopxLanguageCopy.systemNote)
                            .font(PopopxType.caption)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                            .fixedSize(horizontal: false, vertical: true)
                        PopopxButton(PopopxLanguageCopy.openSettings, systemImage: "gearshape") {
                            UIApplication.shared.open(appSettingsURL)
                        }
                        Text(PopopxLanguageCopy.relaunchNote)
                            .font(PopopxType.caption)
                            .foregroundStyle(PopopxPalette.labelSecondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.top, PopopxMetrics.spaceS)
            .padding(.bottom, PopopxMetrics.space2XL)
        }
        .background(PopopxPalette.base)
        .toolbarBackground(PopopxMaterial.bar, for: .navigationBar)
    }
}

// MARK: - Copy

/// Every Chinese sentence on the page appears only once, here.
private enum Copy {
    static let pageTitle = NSLocalizedString("Settings", comment: "POPOPX settings tree")
    static let openHint = NSLocalizedString("Open", comment: "POPOPX settings tree")

    // Top
    static let legendOnline = NSLocalizedString("Online: through an encrypted relay", comment: "POPOPX settings tree")
    static let legendMesh = NSLocalizedString("Offline: direct Bluetooth between phones", comment: "POPOPX settings tree")
    static let legendNote = NSLocalizedString("Only one colour is used per row: you must be able to see at a glance which lane carried it.", comment: "POPOPX settings tree")

    // Appearance -- this group's card name and its two row phrasings came back to this page from the 'Me' tab on 2026-11-20 and switched to the English source sentence as Key
    // (see `PopopxGeneralCopy` below; the 16 directories already have translations). Only the six Chinese names of the themes themselves are kept here,
    // and `PopopxSettingsValues.themeName` reads exactly those at the row end -- they are values, not translatable UI wording.
    static let themeSystem = NSLocalizedString("Follow system", comment: "POPOPX settings tree")
    static let themeLight = NSLocalizedString("Light", comment: "POPOPX settings tree")
    static let themeDark = NSLocalizedString("Dark", comment: "POPOPX settings tree")
    static let themePopopx = "popopx"
    static let themeBlack = NSLocalizedString("Pure black", comment: "POPOPX settings tree")
    static let themeCustom = NSLocalizedString("Customize theme", comment: "POPOPX settings tree")

    // Privacy and security -- the whole card deleted 2026-11-20 (device round 6 II.2): these two toggles and
    // `PrivacySettings.swift:75`, `:88` are the same batch of state, and now sit directly on the 'Me' tab's defence card,
    // so their wording moved to the English Keys shared by those two pages (see `protectScreenRow` and the rest in `PopopxMeView.swift`).
    // No unmounted Chinese constant is left here at all.

    // Notifications and calls
    static let groupCalls = NSLocalizedString("Notifications and calls", comment: "POPOPX settings tree")
    static let notificationsRow = NSLocalizedString("Notifications", comment: "POPOPX settings tree")
    static let ntfsOff = NSLocalizedString("No server", comment: "POPOPX settings tree")
    static let ntfsPeriodic = NSLocalizedString("Periodic checks", comment: "POPOPX settings tree")
    static let ntfsInstant = NSLocalizedString("Instant notifications", comment: "POPOPX settings tree")
    static let callsRow = NSLocalizedString("Audio and video calls", comment: "POPOPX settings tree")
    static let relayCallsRow = NSLocalizedString("Force calls through a relay", comment: "POPOPX settings tree")
    static let relayCallsNoteOn = NSLocalizedString("A relay protects your IP address, but it can see how long a call lasts.", comment: "POPOPX settings tree")
    static let relayCallsNoteOff = NSLocalizedString("The relay is used only when it is necessary; the other side may see your IP address.", comment: "POPOPX settings tree")

    // Network and advanced -- `groupNetwork` and the old long `networkFootnote` left this table in the
    // UX streamline round: the card is now a single row named by `PopopxNetworkAdvancedCopy` below.
    static let serversRow = NSLocalizedString("Message relays", comment: "POPOPX settings tree")

    // Data and migration
    static let groupData = NSLocalizedString("Data and migration", comment: "POPOPX settings tree")
    static let chatDataRow = NSLocalizedString("Chat data", comment: "POPOPX settings tree")
    static let dataFootnote = NSLocalizedString("Retention, export and encryption are all here; a migration hands your entire device identity to another device, so do not quit midway.", comment: "POPOPX settings tree")
    static let migrateRow = NSLocalizedString("Migrate to another device", comment: "POPOPX settings tree")
    static let linkedDevicesRow = NSLocalizedString("Linked devices", comment: "POPOPX settings tree")
    static let migrateRunning = NSLocalizedString("Migration in progress", comment: "POPOPX settings tree")

    // Help and about -- the whole card was upgraded into `PopopxHelpView` in 2026-11, and the title and description moved to that page's `PopopxHelpCopy`
    // English source sentences as Keys. Only the two strings of the row that ruling 4 has not ruled on remain here, so for now nothing mounts them (see
    // the row commented out in `PopopxHelpView`); the reopening step must first turn these two sentences into Keys,
    // and the Chinese constants are of no further use on that page.
    static let askTeamRow = NSLocalizedString("Questions and feedback", comment: "POPOPX settings tree")
    static let askTeamNote = NSLocalizedString("Connect to this account inside the app: no browser, no email.", comment: "POPOPX settings tree")
}

/// The three row phrasings that came back down to the settings tree from the 'Me' tab's frequent group in device round 6 II.1. Same convention as that page: **the English source sentence is the Key**.
/// Six of the seven are ready-made entries -- the whole block was moved over verbatim from `Copy` in `PopopxMeView.swift` without changing a word of the source,
/// so not a single translation had to change; the only addition is this group's card name. `en.lproj` is not written (an entry that cannot be read falls back to the Key itself, which is English).
private enum PopopxGeneralCopy {
    private static func key(_ value: String) -> String {
        NSLocalizedString(value, comment: "POPOPX settings tree")
    }

    /// Only this one is a Key added this round; all the rest are reused.
    static let groupAppearance = key("Appearance and language")
    static let appearanceRow = key("Appearance and icons")
    static let languageRow = key("Display language")
    /// Deliberately not named `"Chat preferences"`: that Key already belongs to another page in the 16 directories, and its Chinese value is
    /// 'chat preferences'. Reusing it would let somebody else decide this row's wording, so the source text is made unique (the same convention as the compute-point ecosystem).
    static let chatPreferences = key("Chat preferences for this identity")
    static let notifyOn = key("Notifications on")
    static let notifyOff = key("This identity is muted")
    /// The row-end VoiceOver hint: its Chinese value is 'Open', the same as the Chinese `Copy.openHint` above, so the wording is not split two ways.
    static let openHint = key("Open")
}

// MARK: - Copy for the 'Network and advanced' card (the English source sentence is the Key)

/// The card that replaced the three-row network section in the UX streamline round. All three
/// entries were appended to the 20 localized directories (and to `zh-Hans`, so the i18n gate keeps
/// them in its expected set); the two row titles below are new keys, while `serversRow` and the ICE
/// page title reuse existing translations.
private enum PopopxNetworkAdvancedCopy {
    private static func key(_ value: String) -> String {
        NSLocalizedString(value, comment: "POPOPX settings tree")
    }

    static let title = key("Network and advanced")
    static let footnote = key("Relays, calls and diagnostics.")
    /// The row wording of `CallSettings`'s existing entry, so the page keeps one name everywhere.
    static let iceRow = NSLocalizedString("Call connection servers", comment: "POPOPX settings tree")
    static let iceTitle = NSLocalizedString("Your call connection servers", comment: "POPOPX settings tree")
}

// MARK: - New copy for the 'Network and servers' card (the English source sentence is the Key)

/// The two rows raised up here in device round 8, task six. Same convention as `PopopxGeneralCopy`: **the English source sentence is the Key**,
/// and all five references here are ready-made entries -- they were originally the very words of those two sections in `NetworkAndServers.swift`, and moving the whole block up
/// changed not a word of the source, so not one of the 16 directories needs touching (`en.lproj` is not written; an entry that cannot be read falls back to the Key itself).
private enum PopopxNetworkCopy {
    /// Row title: the wording of the original row `Text("Advanced network settings")` (Chinese value 'Advanced network settings').
    static let advancedRow = NSLocalizedString("Advanced network settings", comment: "POPOPX settings tree")
    /// The pushed page's title: the `.navigationTitle("Advanced settings")` originally given to `AdvancedNetworkSettings`
    /// (Chinese value 'Advanced settings') -- the row and the page each keep their own sentence, verbatim the same as before the raise.
    static let advancedTitle = NSLocalizedString("Advanced settings", comment: "POPOPX settings tree")
    /// Status row title: the Section header `Text("Network connection")` of that original section (Chinese value 'Network connection').
    static let connectionRow = NSLocalizedString("Network connection", comment: "POPOPX settings tree")
    /// The status dot's VoiceOver reading: the link-type half is already a ready-made entry (`UserNetworkType.text`:
    /// "WiFi"/"Cellular"/"Wired ethernet"/"Other"/"No network connection"), so only online or not is added here
    /// (the Chinese values are exactly 'Online' and 'Offline', the same wording as those two rows of the top legend).
    static let online = NSLocalizedString("Online", comment: "POPOPX settings tree")
    static let offline = NSLocalizedString("Offline", comment: "POPOPX settings tree")
}

// MARK: - New copy for the two pages (the English source sentence is the Key)

/// The copy of `PopopxHelpView`. Same convention as the 'Me' tab: the English source sentence is the Key, and new entries are written into
/// `bg/cs/de/es/fi/fr/hu/it/ja/nl/pl/ru/th/tr/uk/zh-Hans`, all 16 directories; `en.lproj` is not written.
/// The `Copy` above is the settings tree's Chinese constant table, and this page no longer adds English sentences to it.
private enum PopopxHelpCopy {
    private static func key(_ value: String) -> String {
        NSLocalizedString(value, comment: "POPOPX help")
    }

    static let aboutRow = key("About popopx")
    /// Reuses an existing entry: this Key already has a translation in all 16 directories, and its Chinese value is exactly 'Version'.
    static let versionRow = key("Version and updates")
    /// The navigation row's VoiceOver hint: again reusing an existing entry (its Chinese value is exactly 'Open'),
    /// because this page, unlike the settings tree, has no Chinese constants in this file to borrow.
    static let openHint = NSLocalizedString("Open", comment: "Help: reuses the existing all-catalog term")
    static let rateRow = key("Rate the app")
    static let rateNote = key("The system shows this dialog only a few times a year. If nothing appears, nothing is broken.")
    static let repositoryRow = key("Source code")
    /// The privacy policy row's title takes `PopopxOnboardingCopy.privacyPolicy` directly: row and document title must be one and the same sentence verbatim.
    static let privacyNote = key("The full text is bundled with the app and opened here, offline.")
    static let openInBrowserHint = key("Opens in your browser")
    static let copyAddress = key("Copy address")
    static let copiedAddress = key("Repository address copied")
    /// Guideline 1.2's two entries. Both present sheets, so they use the action row and no chevron.
    static let supportRow = key("Support")
    static let supportNote = key("Answers, the support site, and one address to write to.")
    static let appealsRow = key("Appeals and complaints")
    static let appealsNote = key("Report content or appeal a decision. The reference is made on this device.")
}

/// The copy of the Support sheet, on the same Key convention. The two addresses and the site URL
/// are facts, not copy: they live in the view as literals and never enter a translation.
private enum PopopxHelpSupportCopy {
    private static func key(_ value: String) -> String {
        NSLocalizedString(value, comment: "POPOPX support")
    }

    static let title = key("Support")
    static let subtitle = key("Quick answers, the website, and a person to write to.")
    static let questionsTitle = key("Common questions")
    static let q1 = key("Can anyone at POPOPX read my messages?")
    static let a1 = key("No. Chats are end-to-end encrypted between the two devices; the relays only carry ciphertext.")
    static let q2 = key("Is there a cloud backup?")
    static let a2 = key("No. Your identity and chats live on this device, so keep your own encrypted backup: a lost device without one cannot be restored.")
    static let q3 = key("Where do I write?")
    static let a3 = key("chat@popopx.chat — include the version shown in About popopx; we reply within 7 days.")
    static let writeTitle = key("Write to us")
    static let copyAddress = key("Copy the support address")
    static let copiedAddress = key("Support address copied")
    static let openSite = key("Open the support site")
    static let close = NSLocalizedString("Close", comment: "Support: reuses the existing all-catalog term")
}

/// The copy of the Appeals sheet, on the same Key convention. The copied email keeps English
/// scaffolding (`To:`/`Ticket:`/`Reference:`) on purpose: the mailbox on the other end is read in English.
private enum PopopxHelpAppealsCopy {
    private static func key(_ value: String) -> String {
        NSLocalizedString(value, comment: "POPOPX appeals")
    }

    static let title = key("Appeals and complaints")
    static let subtitle = key("Report content, appeal a decision, or raise a privacy concern.")
    static let kindTitle = key("What is this about?")
    static let typeContent = key("Report content or behaviour")
    static let typeRestriction = key("Appeal a restriction")
    static let typeAbuse = key("Report service account abuse")
    static let typePrivacy = key("Privacy or security issue")
    static let detailsTitle = key("What happened?")
    static let detailsPrompt = key("Dates, who was involved, and what you have already tried.")
    static let referenceTitle = key("Related reference (optional)")
    static let referencePrompt = key("A contact, group or message reference")
    static let submit = key("Submit appeal")
    static let confirmTitle = key("Send this appeal?")
    static let confirmMessage = key("The ticket, its category and what you wrote will be sent over the encrypted chat to official support. No account is involved.")
    static let sendingNote = key("Sending the ticket over the encrypted chat…")
    static func sentNote(_ name: String) -> String {
        String(format: NSLocalizedString("The ticket was sent to %@ over the encrypted chat. Follow its progress there.", comment: "POPOPX appeals"), name)
    }
    static let deliveryFailedNote = key("The ticket could not be sent right now. Copy it and email chat@popopx.chat instead, or try again.")
    static let retrySend = key("Try sending again")
    static let ticketCreatedFormat = key("Ticket %@ created")
    static let receiptNote = key("Keep this reference: support replies within 7 days.")
    static let copyAndEmail = key("Copy the ticket and open email")
    static let copiedTicket = key("Ticket copied. Send the email to finish.")
    static let localNote = key("The ticket is made on this device and sent to official support over the encrypted chat; no account is involved.")
    /// The follow-up route, said once at the page bottom in both states: quoting the ticket number is
    /// what lets the support conversation (or the inbox) match a later message to the complaint.
    static let followUpNote = key("Once the ticket is sent, follow up in the official support chat, quoting the Ticket ID.")
    static let close = NSLocalizedString("Close", comment: "Appeals: reuses the existing all-catalog term")
}

/// The copy of `PopopxDisplayLanguageView`, on the same Key convention.
private enum PopopxLanguageCopy {
    private static func key(_ value: String) -> String {
        NSLocalizedString(value, comment: "POPOPX display language")
    }

    static let currentRow = key("Current language")
    static let systemNote = key("iOS keeps the language of each app separately, in the system settings; POPOPX does not store it.")
    /// Reuses an existing entry: this Key already has a translation in all 16 directories.
    static let openSettings = NSLocalizedString("Open Settings", comment: "Display language: reuses the existing all-catalog term")
    static let relaunchNote = key("Close POPOPX and open it again for the new language to take effect.")
}

// MARK: - Previews

#if DEBUG
/// The canvas presents only this page's root view: those are the only two environments it reads itself. The sub-pages pushed into it additionally want the whole-app theme object,
/// which is a name that red-line list forbids on this page, and a fake one should not be made in the preview either -- so the preview does not cover the sub-pages.
struct PopopxSettingsView_Previews: PreviewProvider {
    static var previews: some View {
        NavigationStack {
            PopopxSettingsView(versionText: "7.1")
        }
        .environment(PopopxSettingsNavTrack())
        .environmentObject(ChatModel.shared)
    }
}

/// The two pages brought out by the upgrade. They need only `ChatModel` (the one injected at the app root): the rating row reads
/// `SceneDelegate.windowStatic`, not an environment object, so the canvas does not have to make a fake delegate.
struct PopopxHelpView_Previews: PreviewProvider {
    static var previews: some View {
        NavigationStack {
            PopopxHelpView()
                .navigationTitle("Help and about")
        }
        .environmentObject(ChatModel.shared)
    }
}

struct PopopxDisplayLanguageView_Previews: PreviewProvider {
    static var previews: some View {
        NavigationStack {
            PopopxDisplayLanguageView()
                .navigationTitle("Display language")
        }
    }
}
#endif
