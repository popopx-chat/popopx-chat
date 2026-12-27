//
//  SettingsView.swift
//  POPOPX
//
//  Created by Evgeny Poberezkin on 31/01/2022.
//  Copyright © 2022 SimpleX Chat. All rights reserved.
//  Modifications Copyright © 2026 POPOPX Chat.
//
// Spec: spec/client/navigation.md

import SwiftUI
import StoreKit
import POPOPXChat
import PopopxMeshKit
import PopopxMeshUI

// Task #66 resolved: POPOPX runs its own contact address. The team support link is read from
// `$(POPOPX_TEAM_URL)` in the git-ignored apps/ios/Local.xcconfig, like the ICE endpoints: a local
// production build carries the real contact (the canonical `/contact#/` address of the Official
// Support account), while a clone and CI fall back to the placeholder address below, so the
// operator's support address never enters the public repository. "Send questions and ideas" in this
// view and ChatHelp.swift's "connect to POPOPX Chat developers" both route through this URL.
let popopxTeamURL: URL = {
    if let raw = Bundle.main.object(forInfoDictionaryKey: "POPOPX_TEAM_URL") as? String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed.isEmpty, !trimmed.contains("$("), let url = URL(string: trimmed) {
            return url
        }
    }
    return URL(string: "popopx:/contact#/?v=6-8&smp=smp%3A%2F%2FGYmDvDVmz-XbdSXaILfFj3hQNbwQRB-6jk7fq1hrTJU%3D%40smp1.example.invalid%2FUNfIQJQ_pCa9s8yTm8LWJ-ucuQQlcxik%23%2F%3Fv%3D1-4%26dh%3DMCowBQYDK2VuAyEAGQMtXumfqaXnMAUhM_6hwS6tthZrZwoEQBZTbl4biOs%253D%26q%3Dc")!
}()

let appVersion = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String

let appBuild = Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion")  as? String

let DEFAULT_SHOW_LA_NOTICE = "showLocalAuthenticationNotice"
let DEFAULT_LA_NOTICE_SHOWN = "localAuthenticationNoticeShown"
let DEFAULT_PERFORM_LA = "performLocalAuthentication" // deprecated, moved to app group
let DEFAULT_LA_MODE = "localAuthenticationMode"
let DEFAULT_LA_LOCK_DELAY = "localAuthenticationLockDelay"
let DEFAULT_LA_SELF_DESTRUCT = "localAuthenticationSelfDestruct"
let DEFAULT_LA_SELF_DESTRUCT_DISPLAY_NAME = "localAuthenticationSelfDestructDisplayName"
let DEFAULT_NOTIFICATION_ALERT_SHOWN = "notificationAlertShown"
let DEFAULT_WEBRTC_POLICY_RELAY = "webrtcPolicyRelay"
let DEFAULT_WEBRTC_ICE_SERVERS = "webrtcICEServers"
let DEFAULT_CALL_KIT_CALLS_IN_RECENTS = "callKitCallsInRecents"
let DEFAULT_PRIVACY_ACCEPT_IMAGES = "privacyAcceptImages" // unused. Use GROUP_DEFAULT_PRIVACY_ACCEPT_IMAGES instead
let DEFAULT_PRIVACY_LINK_PREVIEWS = "privacyLinkPreviews" // deprecated, moved to app group
let DEFAULT_PRIVACY_POPOPX_LINK_MODE = "privacyPopopxLinkMode"
let DEFAULT_PRIVACY_SHOW_CHAT_PREVIEWS = "privacyShowChatPreviews"
let DEFAULT_PRIVACY_VERIFY_POPOPX_NAMES = "privacyVerifyPopopxNames"
let DEFAULT_PRIVACY_SHOW_SIGNATURE = "privacyShowSignature"
let DEFAULT_PRIVACY_SHOW_FILE_ENCRYPTION = "privacyShowEncryption"
let DEFAULT_PRIVACY_SAVE_LAST_DRAFT = "privacySaveLastDraft"
let DEFAULT_PRIVACY_PROTECT_SCREEN = "privacyProtectScreen"
/// Off by default: an unread top-secret message survives leaving the app and is reopened through biometrics.
/// On, backgrounding burns it and sends the security receipt. Read at launch by `PopopxApp` to seed
/// `PopopxSecureSettings.destructiveOnBackground`, and live via `PopopxSecureWindowManager.setDestructiveOnBackground(_:)`.
let DEFAULT_PRIVACY_DESTROY_SECRET_ON_BACKGROUND = "privacyDestroySecretOnBackground"
let DEFAULT_PRIVACY_DELIVERY_RECEIPTS_SET = "privacyDeliveryReceiptsSet"
let DEFAULT_PRIVACY_MEDIA_BLUR_RADIUS = "privacyMediaBlurRadius"
let DEFAULT_EXPERIMENTAL_CALLS = "experimentalCalls"
let DEFAULT_CHAT_ARCHIVE_NAME = "chatArchiveName"
let DEFAULT_CHAT_ARCHIVE_TIME = "chatArchiveTime"
let DEFAULT_CHAT_V3_DB_MIGRATION = "chatV3DBMigration"
let DEFAULT_SHOULD_IMPORT_APP_SETTINGS = "shouldImportAppSettings"
let DEFAULT_DEVELOPER_TOOLS = "developerTools"
let DEFAULT_ENCRYPTION_STARTED = "encryptionStarted"
let DEFAULT_ENCRYPTION_STARTED_AT = "encryptionStartedAt"
let DEFAULT_SHOULD_DELETE_DATABASE_BACKUPS = "shouldDeleteDatabaseBackups"
let DEFAULT_ACCENT_COLOR_RED = "accentColorRed" // deprecated, only used for migration
let DEFAULT_ACCENT_COLOR_GREEN = "accentColorGreen" // deprecated, only used for migration
let DEFAULT_ACCENT_COLOR_BLUE = "accentColorBlue" // deprecated, only used for migration
let DEFAULT_USER_INTERFACE_STYLE = "userInterfaceStyle" // deprecated, only used for migration
let DEFAULT_PROFILE_IMAGE_CORNER_RADIUS = "profileImageCornerRadius"
let DEFAULT_CHAT_ITEM_ROUNDNESS = "chatItemRoundness"
let DEFAULT_CHAT_ITEM_TAIL = "chatItemTail"
let DEFAULT_CHAT_LAYOUT = "chatLayout"
let DEFAULT_ONE_HAND_UI_CARD_SHOWN = "oneHandUICardShown"
let DEFAULT_ADDRESS_CREATION_CARD_SHOWN = "addressCreationCardShown"
let DEFAULT_SUPPORTER_BANNER_SHOWN = "supporterBannerShown"
let DEFAULT_SUPPORTER_BANNER_TAPPED = "supporterBannerTapped"
let DEFAULT_TOOLBAR_MATERIAL = "toolbarMaterial"
let DEFAULT_CONNECT_VIA_LINK_TAB = "connectViaLinkTab"
let DEFAULT_LIVE_MESSAGE_ALERT_SHOWN = "liveMessageAlertShown"
let DEFAULT_SIGN_MESSAGE_ALERT_SHOWN = "signMessageAlertShown"
let DEFAULT_SHOW_HIDDEN_PROFILES_NOTICE = "showHiddenProfilesNotice"
let DEFAULT_SHOW_MUTE_PROFILE_ALERT = "showMuteProfileAlert"
let DEFAULT_SHOW_REPORTS_IN_SUPPORT_CHAT_ALERT = "showReportsInSupportChatAlert"
let DEFAULT_WHATS_NEW_VERSION = "defaultWhatsNewVersion"
let DEFAULT_ONBOARDING_STAGE = "onboardingStage"
let DEFAULT_MIGRATION_TO_STAGE = "migrationToStage"
let DEFAULT_MIGRATION_FROM_STAGE = "migrationFromStage"
let DEFAULT_CUSTOM_DISAPPEARING_MESSAGE_TIME = "customDisappearingMessageTime"
let DEFAULT_SHOW_UNREAD_AND_FAVORITES = "showUnreadAndFavorites"
let DEFAULT_DEVICE_NAME_FOR_REMOTE_ACCESS = "deviceNameForRemoteAccess"
let DEFAULT_CONFIRM_REMOTE_SESSIONS = "confirmRemoteSessions"
let DEFAULT_CONNECT_REMOTE_VIA_MULTICAST = "connectRemoteViaMulticast"
let DEFAULT_CONNECT_REMOTE_VIA_MULTICAST_AUTO = "connectRemoteViaMulticastAuto"
let DEFAULT_SHOW_DELETE_CONVERSATION_NOTICE = "showDeleteConversationNotice"
let DEFAULT_SHOW_DELETE_CONTACT_NOTICE = "showDeleteContactNotice"
let DEFAULT_SHOW_SENT_VIA_RPOXY = "showSentViaProxy"
let DEFAULT_SHOW_SUBSCRIPTION_PERCENTAGE = "showSubscriptionPercentage"
let DEFAULT_MARKDOWN_FILE_TEXT_VIEW = "markdownFileTextView"

let DEFAULT_CURRENT_THEME = "currentTheme"
let DEFAULT_SYSTEM_DARK_THEME = "systemDarkTheme"
let DEFAULT_CURRENT_THEME_IDS = "currentThemeIds"
let DEFAULT_THEME_OVERRIDES = "themeOverrides"

let DEFAULT_NETWORK_PROXY = "networkProxy"

let ANDROID_DEFAULT_CALL_ON_LOCK_SCREEN = "androidCallOnLockScreen"

let defaultChatItemRoundness: Double = 0.75

let appDefaults: [String: Any] = [
    DEFAULT_SHOW_LA_NOTICE: false,
    DEFAULT_LA_NOTICE_SHOWN: false,
    DEFAULT_PERFORM_LA: false,
    DEFAULT_LA_MODE: LAMode.system.rawValue,
    DEFAULT_LA_LOCK_DELAY: 30,
    DEFAULT_LA_SELF_DESTRUCT: false,
    DEFAULT_NOTIFICATION_ALERT_SHOWN: false,
    DEFAULT_WEBRTC_POLICY_RELAY: false, // P2P first; relay-only predates this app having TURN credentials. See `Copy.relayCallsNoteOff`.
    DEFAULT_CALL_KIT_CALLS_IN_RECENTS: false,
    DEFAULT_PRIVACY_ACCEPT_IMAGES: true,
    DEFAULT_PRIVACY_LINK_PREVIEWS: true,
    DEFAULT_PRIVACY_POPOPX_LINK_MODE: POPOPXLinkMode.description.rawValue,
    DEFAULT_PRIVACY_SHOW_CHAT_PREVIEWS: true,
    DEFAULT_PRIVACY_VERIFY_POPOPX_NAMES: false,
    DEFAULT_PRIVACY_SAVE_LAST_DRAFT: true,
    DEFAULT_PRIVACY_PROTECT_SCREEN: false,
    DEFAULT_PRIVACY_DESTROY_SECRET_ON_BACKGROUND: false,
    DEFAULT_PRIVACY_DELIVERY_RECEIPTS_SET: false,
    DEFAULT_PRIVACY_MEDIA_BLUR_RADIUS: 0,
    DEFAULT_EXPERIMENTAL_CALLS: false,
    DEFAULT_CHAT_V3_DB_MIGRATION: V3DBMigrationState.offer.rawValue,
    DEFAULT_DEVELOPER_TOOLS: false,
    DEFAULT_ENCRYPTION_STARTED: false,
    DEFAULT_PROFILE_IMAGE_CORNER_RADIUS: defaultProfileImageCorner,
    DEFAULT_CHAT_ITEM_ROUNDNESS: defaultChatItemRoundness,
    DEFAULT_CHAT_ITEM_TAIL: true,
    DEFAULT_CHAT_LAYOUT: ChatLayout.classic.rawValue,
    DEFAULT_ONE_HAND_UI_CARD_SHOWN: false,
    DEFAULT_ADDRESS_CREATION_CARD_SHOWN: false,
    DEFAULT_SUPPORTER_BANNER_SHOWN: false,
    DEFAULT_SUPPORTER_BANNER_TAPPED: false,
    DEFAULT_TOOLBAR_MATERIAL: ToolbarMaterial.defaultMaterial,
    DEFAULT_CONNECT_VIA_LINK_TAB: ConnectViaLinkTab.scan.rawValue,
    DEFAULT_LIVE_MESSAGE_ALERT_SHOWN: false,
    DEFAULT_SIGN_MESSAGE_ALERT_SHOWN: false,
    DEFAULT_SHOW_HIDDEN_PROFILES_NOTICE: true,
    DEFAULT_SHOW_MUTE_PROFILE_ALERT: true,
    DEFAULT_SHOW_REPORTS_IN_SUPPORT_CHAT_ALERT: true,
    DEFAULT_ONBOARDING_STAGE: OnboardingStage.onboardingComplete.rawValue,
    DEFAULT_CUSTOM_DISAPPEARING_MESSAGE_TIME: 300,
    DEFAULT_SHOW_UNREAD_AND_FAVORITES: false,
    DEFAULT_CONFIRM_REMOTE_SESSIONS: false,
    DEFAULT_CONNECT_REMOTE_VIA_MULTICAST: true,
    DEFAULT_CONNECT_REMOTE_VIA_MULTICAST_AUTO: true,
    DEFAULT_SHOW_DELETE_CONVERSATION_NOTICE: true,
    DEFAULT_SHOW_DELETE_CONTACT_NOTICE: true,
    DEFAULT_SHOW_SENT_VIA_RPOXY: false,
    DEFAULT_SHOW_SUBSCRIPTION_PERCENTAGE: false,
    DEFAULT_MARKDOWN_FILE_TEXT_VIEW: false,
    ANDROID_DEFAULT_CALL_ON_LOCK_SCREEN: AppSettingsLockScreenCalls.show.rawValue,

    DEFAULT_THEME_OVERRIDES: "{}",
    DEFAULT_CURRENT_THEME: DefaultTheme.SYSTEM_THEME_NAME,
    DEFAULT_SYSTEM_DARK_THEME: DefaultTheme.DARK.themeName,
    DEFAULT_CURRENT_THEME_IDS: "{}"
]

// only Bool defaults can be used here,
// or hintDefaultsUnchanged and resetHintDefaults need to be changed
let hintDefaults = [
    DEFAULT_LA_NOTICE_SHOWN,
    DEFAULT_ONE_HAND_UI_CARD_SHOWN,
    DEFAULT_ADDRESS_CREATION_CARD_SHOWN,
    DEFAULT_SUPPORTER_BANNER_SHOWN,
    DEFAULT_SUPPORTER_BANNER_TAPPED,
    DEFAULT_LIVE_MESSAGE_ALERT_SHOWN,
    DEFAULT_SIGN_MESSAGE_ALERT_SHOWN,
    DEFAULT_SHOW_HIDDEN_PROFILES_NOTICE,
    DEFAULT_SHOW_MUTE_PROFILE_ALERT,
    DEFAULT_SHOW_REPORTS_IN_SUPPORT_CHAT_ALERT,
    DEFAULT_SHOW_DELETE_CONVERSATION_NOTICE,
    DEFAULT_SHOW_DELETE_CONTACT_NOTICE
]

let hintGroupDefaults = [
    GROUP_DEFAULT_PRIVACY_LINK_PREVIEWS_SHOW_ALERT
]

// not used anymore
enum ConnectViaLinkTab: String {
    case scan
    case paste
}

enum POPOPXLinkMode: String, Identifiable {
    case description
    case full
    case browser

    static var values: [POPOPXLinkMode] = [.description, .full]

    public var id: Self { self }

    var text: LocalizedStringKey {
        switch self {
        case .description: return "Description"
        case .full: return "Full link"
        case .browser: return "Via browser"
        }
    }
}

private var indent: CGFloat = 36

let chatArchiveTimeDefault = DateDefault(defaults: UserDefaults.standard, forKey: DEFAULT_CHAT_ARCHIVE_TIME)

let encryptionStartedDefault = BoolDefault(defaults: UserDefaults.standard, forKey: DEFAULT_ENCRYPTION_STARTED)

let encryptionStartedAtDefault = DateDefault(defaults: UserDefaults.standard, forKey: DEFAULT_ENCRYPTION_STARTED_AT)

let shouldDeleteDatabaseBackupsDefault = BoolDefault(defaults: UserDefaults.standard, forKey: DEFAULT_SHOULD_DELETE_DATABASE_BACKUPS)

let connectViaLinkTabDefault = EnumDefault<ConnectViaLinkTab>(defaults: UserDefaults.standard, forKey: DEFAULT_CONNECT_VIA_LINK_TAB, withDefault: .scan)

let chatLayoutDefault = EnumDefault<ChatLayout>(defaults: UserDefaults.standard, forKey: DEFAULT_CHAT_LAYOUT, withDefault: .classic)

let privacyPopopxLinkModeDefault = EnumDefault<POPOPXLinkMode>(defaults: UserDefaults.standard, forKey: DEFAULT_PRIVACY_POPOPX_LINK_MODE, withDefault: .description)

let privacyLocalAuthModeDefault = EnumDefault<LAMode>(defaults: UserDefaults.standard, forKey: DEFAULT_LA_MODE, withDefault: .system)

let privacyDeliveryReceiptsSet = BoolDefault(defaults: UserDefaults.standard, forKey: DEFAULT_PRIVACY_DELIVERY_RECEIPTS_SET)

let onboardingStageDefault = EnumDefault<OnboardingStage>(defaults: UserDefaults.standard, forKey: DEFAULT_ONBOARDING_STAGE, withDefault: .onboardingComplete)

let customDisappearingMessageTimeDefault = IntDefault(defaults: UserDefaults.standard, forKey: DEFAULT_CUSTOM_DISAPPEARING_MESSAGE_TIME)

let showDeleteConversationNoticeDefault = BoolDefault(defaults: UserDefaults.standard, forKey: DEFAULT_SHOW_DELETE_CONVERSATION_NOTICE)
let showDeleteContactNoticeDefault = BoolDefault(defaults: UserDefaults.standard, forKey: DEFAULT_SHOW_DELETE_CONTACT_NOTICE)

let showReportsInSupportChatAlertDefault = BoolDefault(defaults: UserDefaults.standard, forKey: DEFAULT_SHOW_REPORTS_IN_SUPPORT_CHAT_ALERT)

/// after importing new database, this flag will be set and unset only after importing app settings in `initializeChat` */
let shouldImportAppSettingsDefault = BoolDefault(defaults: UserDefaults.standard, forKey: DEFAULT_SHOULD_IMPORT_APP_SETTINGS)
let currentThemeDefault = StringDefault(defaults: UserDefaults.standard, forKey: DEFAULT_CURRENT_THEME, withDefault: DefaultTheme.SYSTEM_THEME_NAME)
let systemDarkThemeDefault = StringDefault(defaults: UserDefaults.standard, forKey: DEFAULT_SYSTEM_DARK_THEME, withDefault: DefaultTheme.DARK.themeName)
let currentThemeIdsDefault = CodableDefault<[String: String]>(defaults: UserDefaults.standard, forKey: DEFAULT_CURRENT_THEME_IDS, withDefault: [:] )
let themeOverridesDefault: CodableDefault<[ThemeOverrides]> = CodableDefault(defaults: UserDefaults.standard, forKey: DEFAULT_THEME_OVERRIDES, withDefault: [])

func setGroupDefaults() {
    privacyAcceptImagesGroupDefault.set(UserDefaults.standard.bool(forKey: DEFAULT_PRIVACY_ACCEPT_IMAGES))
    appLocalAuthEnabledGroupDefault.set(UserDefaults.standard.bool(forKey: DEFAULT_PERFORM_LA))
    privacyLinkPreviewsGroupDefault.set(UserDefaults.standard.bool(forKey: DEFAULT_PRIVACY_LINK_PREVIEWS))
    profileImageCornerRadiusGroupDefault.set(UserDefaults.standard.double(forKey: DEFAULT_PROFILE_IMAGE_CORNER_RADIUS))
}

public class StringDefault {
    var defaults: UserDefaults
    var key: String
    var defaultValue: String

    public init(defaults: UserDefaults = UserDefaults.standard, forKey: String, withDefault: String) {
        self.defaults = defaults
        self.key = forKey
        self.defaultValue = withDefault
    }

    public func get() -> String {
        defaults.string(forKey: key) ?? defaultValue
    }

    public func set(_ value: String) {
        defaults.set(value, forKey: key)
        defaults.synchronize()
    }
}

public class CodableDefault<T: Codable> {
    var defaults: UserDefaults
    var key: String
    var defaultValue: T

    public init(defaults: UserDefaults = UserDefaults.standard, forKey: String, withDefault: T) {
        self.defaults = defaults
        self.key = forKey
        self.defaultValue = withDefault
    }

    var cache: T? = nil

    public func get() -> T {
        if let cache {
            return cache
        } else if let value = defaults.string(forKey: key) {
            let res = decodeJSON(value) ?? defaultValue
            cache = res
            return res
        }
        return defaultValue
    }

    public func set(_ value: T) {
        defaults.set(encodeJSON(value), forKey: key)
        cache = value
        //defaults.synchronize()
    }
}

let networkProxyDefault: CodableDefault<NetworkProxy> = CodableDefault(defaults: UserDefaults.standard, forKey: DEFAULT_NETWORK_PROXY, withDefault: NetworkProxy.def)

struct SettingsView: View {
    @Environment(\.colorScheme) var colorScheme
    @Environment(\.dismiss) var dismiss
    @EnvironmentObject var chatModel: ChatModel
    @EnvironmentObject var sceneDelegate: SceneDelegate
    @EnvironmentObject var theme: AppTheme
    @ObservedObject private var badgeModel = BadgeModel.shared
    @State private var showProgress: Bool = false
    var versionText: String? = appVersion

    var body: some View {
        ZStack {
            settingsView()
            if showProgress {
                progressView()
            }
        }
    }

    func settingsView() -> some View {
        List {
            Section(header: Text(verbatim: "").foregroundColor(theme.colors.secondary)) {
                if UIApplication.shared.supportsAlternateIcons {
                    NavigationLink {
                        AppearanceSettings()
                            .navigationTitle("Appearance")
                            .modifier(ThemedBackground(grouped: true))
                    } label: {
                        settingsRow("sun.max", color: theme.colors.secondary) { Text("Appearance") }
                    }
                    .disabled(chatModel.chatRunning != true)
                }

                NavigationLink {
                    PrivacySettings()
                        .navigationTitle("Your privacy")
                        .modifier(ThemedBackground(grouped: true))
                } label: {
                    settingsRow("lock", color: theme.colors.secondary) { Text("Your privacy") }
                }
                .disabled(chatModel.chatRunning != true)

                NavigationLink {
                    helpAndSupportView
                } label: {
                    settingsRow("questionmark", color: theme.colors.secondary) { Text("Help & support") }
                }

                chatDatabaseRow()

                NavigationLink {
                    MigrateFromDevice(showProgressOnSettings: $showProgress)
                        .toolbar {
                            // Redaction broken for `.navigationTitle` - using a toolbar item instead.
                            ToolbarItem(placement: .principal) {
                                Text("Migrate device").font(.headline)
                            }
                        }
                        .modifier(ThemedBackground(grouped: true))
                        .navigationBarTitleDisplayMode(.large)
                } label: {
                    settingsRow("tray.and.arrow.up", color: theme.colors.secondary) { Text("Migrate to another device") }
                }
            }

            let badgeRow = badgeRowTexts()
            Section {
                NavigationLink {
                    PopopxBadgePaywallView()
                        .modifier(ThemedBackground())
                } label: {
                    let badgeType = chatModel.currentUser?.profile.localBadge?.badge.badgeType ?? .supporter
                    ZStack(alignment: .leading) {
                        Image(badgeImageName(badgeType))
                            .resizable()
                            .scaledToFit()
                            .frame(width: 24, height: 24)
                        Text(badgeRow.label).padding(.leading, indent)
                    }
                }
            } footer: {
                Text(badgeRow.benefits)
                    .foregroundColor(theme.colors.secondary)
            }

            // The "offline mesh" block mounted on the app side in the second phase was removed wholesale in real-device round 4 (2026-11-20):
            // the master switch, the pairing policy and the pairing records page entry - those three rows - and the `PopopxCabinMeshSettingsSheet` in the Cabin's top-right corner talk about
            // the same set of states and write the same source of truth too, so keeping both would mean two UIs for one switch - what was removed is the duplicate entry,
            // not a feature: the only write entry for the fuse is still `PopopxMeshRuntime.requestFuse(_:)` (the mirror of the kill switch),
            // and `MeshPrivacySettingsView` in the package writes it through the UserDefaults key of the same name, so you never get
            // "the switch is off but Bluetooth is still running", or the reverse. The plaza page is also disconnected from here and still has an entry:
            // the "More ways → Enter the Cabin" row in `PopopxAddFriendView.swift:121` still mounts `MeshPlazaView`.

            Section(header: Text("Advanced settings").foregroundColor(theme.colors.secondary)) {
                NavigationLink(value: ServersDestination.networkAndServers) {
                    settingsRow("externaldrive.connected.to.line.below", color: theme.colors.secondary) { Text("Network & servers") }
                }
                .disabled(chatModel.chatRunning != true)

                NavigationLink {
                    NotificationsView()
                        .navigationTitle("Notifications")
                        .modifier(ThemedBackground(grouped: true))
                } label: {
                    let (icon, color) = notificationsIcon()
                    settingsRow(icon, color: color) { Text("Notifications") }
                }
                .disabled(chatModel.chatRunning != true)

                NavigationLink {
                    CallSettings()
                        .navigationTitle("Your calls")
                        .modifier(ThemedBackground(grouped: true))
                } label: {
                    settingsRow("video", color: theme.colors.secondary) { Text("Audio & video calls") }
                }
                .disabled(chatModel.chatRunning != true)

                NavigationLink {
                    VersionView()
                        .navigationBarTitle("App version")
                        .modifier(ThemedBackground(grouped: true))
                } label: {
                    Text(verbatim: "v\(versionText ?? "?")")
                }
            }

        }
        .navigationTitle("Your settings")
        .modifier(ThemedBackground(grouped: true))
        .onDisappear {
            chatModel.showingTerminal = false
            chatModel.terminalItems = []
        }
    }

    private func badgeRowTexts() -> (label: LocalizedStringKey, benefits: LocalizedStringKey) {
        switch currentShownBadge()?.badgeType {
        case nil: return ("Support POPOPX", "Larger files available for longer.")
        case .legend?: return ("Your legend badge", "Files up to 5 GB, stored for 21 days.")
        default: return ("Your badge", "Files up to 2 GB, stored for 7 days.")
        }
    }

    @ViewBuilder
    private var helpAndSupportView: some View {
        List {
            let user = chatModel.currentUser
            Section(header: Text("Help").foregroundColor(theme.colors.secondary)) {
                if let user = user {
                    NavigationLink {
                        ChatHelp(dismissSettingsSheet: dismiss)
                            .navigationTitle("Welcome \(user.displayName)!")
                            .modifier(ThemedBackground())
                            .frame(maxHeight: .infinity, alignment: .top)
                    } label: {
                        settingsRow("questionmark", color: theme.colors.secondary) { Text("How to use it") }
                    }
                }
                NavigationLink {
                    WhatsNewView(viaSettings: true, updatedConditions: false)
                        .modifier(ThemedBackground())
                        .navigationBarTitleDisplayMode(.inline)
                } label: {
                    settingsRow("plus", color: theme.colors.secondary) { Text("What's new") }
                }

                NavigationLink {
                    POPOPXInfo(onboarding: false)
                        .navigationBarTitle("", displayMode: .inline)
                        .modifier(ThemedBackground())
                        .frame(maxHeight: .infinity, alignment: .top)
                } label: {
                    settingsRow("info", color: theme.colors.secondary) { Text("About POPOPX Chat") }
                }
            }

            Section(header: Text("Contact").foregroundColor(theme.colors.secondary)) {
                settingsRow("number", color: theme.colors.secondary) {
                    Button("Send questions and ideas") {
                        guard let url = PopopxOfficialLinks.teamURL else {
                            PopopxOfficialLinks.showUnavailableAlert()
                            return
                        }
                        dismiss()
                        DispatchQueue.main.async {
                            // popopxTeamURL targets this same app; route to the in-app connect flow
                            // (UIApplication.shared.open is dropped for self-owned URLs in the foreground)
                            ChatModel.shared.appOpenUrl = url
                        }
                    }
                }
                .disabled(chatModel.chatRunning != true)
                settingsRow("envelope", color: theme.colors.secondary) { Text("[Send us email](mailto:chat@popopx.chat)") }
            }

            Section(header: Text("Support the project").foregroundColor(theme.colors.secondary)) {
                settingsRow("keyboard", color: theme.colors.secondary) {
                    ExternalLink("Contribute", destination: URL(string: "https://github.com/popopx-chat/popopx-chat#contribute")!)
                }
                settingsRow("star", color: theme.colors.secondary) {
                    Button("Rate the app") {
                        if let scene = sceneDelegate.windowScene {
                            SKStoreReviewController.requestReview(in: scene)
                        }
                    }
                }
                ExternalLink(destination: URL(string: "https://github.com/popopx-chat/popopx-chat")!) {
                    ZStack(alignment: .leading) {
                        Image(colorScheme == .dark ? "github_light" : "github")
                            .resizable()
                            .frame(width: 24, height: 24)
                            .opacity(0.5)
                            .colorMultiply(theme.colors.secondary)
                        Text("Star on GitHub")
                            .padding(.leading, indent)
                    }
                }
            }
        }
        .navigationTitle("Help & support")
        .modifier(ThemedBackground(grouped: true))
    }

    private func chatDatabaseRow() -> some View {
        NavigationLink {
            DatabaseView(dismissSettingsSheet: dismiss, chatItemTTL: chatModel.chatItemTTL)
                .navigationTitle("Chat data")
                .modifier(ThemedBackground(grouped: true))
        } label: {
            let color: Color = chatModel.chatDbEncrypted == false ? .orange : theme.colors.secondary
            settingsRow("internaldrive", color: color) {
                HStack {
                    Text("Chat data")
                    Spacer()
                    if chatModel.chatRunning == false {
                        Image(systemName: "exclamationmark.octagon.fill").foregroundColor(.red)
                    }
                }
            }
        }
    }

    private func progressView() -> some View {
        VStack {
            ProgressView().scaleEffect(2)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity )
    }

    private enum NotificationAlert {
        case enable
        case error(LocalizedStringKey, String)
    }

    private func notificationsIcon() -> (String, Color) {
        let icon: String
        let color: Color
        switch (chatModel.tokenStatus) {
        case .new:
            icon = "bolt"
            color = theme.colors.secondary
        case .registered:
            icon = "bolt.fill"
            color = theme.colors.secondary
        case .invalid: fallthrough
        case .invalidBad: fallthrough
        case .invalidTopic: fallthrough
        case .invalidExpired: fallthrough
        case .invalidUnregistered:
            icon = "bolt.slash"
            color = theme.colors.secondary
        case .confirmed:
            icon = "bolt.fill"
            color = .yellow
        case .active:
            icon = "bolt.fill"
            color = .green
        case .expired:
            icon = "bolt.slash.fill"
            color = theme.colors.secondary
        case .none:
            icon = "bolt"
            color = theme.colors.secondary
        }
        return (icon, color)
    }

    // The two mesh bindings mounted on the app side in the second phase were removed with the block above (real-device round 4, 2026-11-20):
    // this page no longer holds any mesh state and no longer needs `PopopxMeshRuntime.shared`.
    // The only entry for the master switch and the pairing policy is the sheet in the Cabin's top-right corner (`PopopxCabinMeshSettingsSheet`),
    // and it still writes `requestFuse(_:)` / `setPairingPolicy(_:)` on the same coordinator, so the source of state did not become two.
}

func settingsRow<Content : View>(_ icon: String, color: Color/* = .secondary*/, content: @escaping () -> Content) -> some View {
    ZStack(alignment: .leading) {
        Image(systemName: icon).frame(maxWidth: 24, maxHeight: 24, alignment: .center)
            .symbolRenderingMode(.monochrome)
            .foregroundColor(color)
        content().padding(.leading, indent)
    }
}

struct ProfilePreview: View {
    var profileOf: NamedChat
    var color = Color(uiColor: .tertiarySystemGroupedBackground)
    var badge: LocalBadge? = nil

    var body: some View {
        HStack {
            ProfileImage(imageStr: profileOf.image, size: 44, color: color)
                .padding(.trailing, 6)
            NameWithBadge(profileName(profileOf), badge, .title2)
                .lineLimit(1)
        }
    }
}

func profileName(_ profileOf: NamedChat) -> Text {
    var t = Text(profileOf.displayName).fontWeight(.semibold).font(.title2)
    if profileOf.fullName != "" && profileOf.fullName != profileOf.displayName {
        t = t + Text(verbatim: " (" + profileOf.fullName + ")")
//                        .font(.callout)
        }
    return t
}

struct SettingsView_Previews: PreviewProvider {
    static var previews: some View {
        let chatModel = ChatModel()
        chatModel.currentUser = User.sampleData
        return SettingsView(versionText: "7.1")
            .environmentObject(chatModel)
    }
}
